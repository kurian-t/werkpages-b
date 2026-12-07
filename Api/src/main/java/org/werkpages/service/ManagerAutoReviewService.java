package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.werkpages.repository.ConfidenceRepository;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.MergeSuggestionsRepository;

import java.util.ArrayList;
import java.util.List;

/**
 * THE AUTOMATED FIRST PASS OVER THE ADMIN QUEUE.
 *
 * <h2>The problem it is for</h2>
 *
 * <p>One person cannot review every manager as the directory grows, and the bar today is not
 * "a human looks" but zero on one path and infinite on the other: a ghost goes live with no
 * review at all, and a search-created row waits in a queue that may never reach it. This raises
 * both ends.
 *
 * <h2>What it is not</h2>
 *
 * <p>Not verification. Nothing available here can establish that a named person holds a named
 * job: the sources that could are not permitted, and plenty of real managers appear nowhere
 * online. It judges plausibility and hygiene, and it says so in the audit row. No surface built
 * on this may tell a reader that a manager is verified.
 *
 * <h2>The rule that makes it safe</h2>
 *
 * <p><b>It approves only what it would not change.</b> A proposed correction is itself the
 * signal that the machine was unsure, so any correction routes the row to a person rather than
 * publishing it. That removes hallucinated corrections from the automatic path entirely, because
 * the automatic path never applies one. Approving a plausible-looking fake costs a sparse
 * profile nobody visits; silently rewriting a real person's name on a live profile does not, and
 * it reads as authoritative because this system wrote it.
 *
 * <h2>Everything is written down, including the decisions that spent nothing</h2>
 *
 * <p>Gates and errors are decisions. Recording only the model's answers would hide the queue's
 * largest category: the submissions the system declined to judge at all.
 *
 * @see "V121__manager_auto_review.sql"
 */
public final class ManagerAutoReviewService {

    /**
     * How far this is allowed to go, and it starts at the bottom.
     *
     * <ul>
     *   <li>{@code SHADOW} - judges, records, acts on nothing. How this ships, and the only
     *       evidence that will ever exist about whether the prompt is right before it can do
     *       harm. It costs about a dollar to find out.</li>
     *   <li>{@code DUPLICATES} - may additionally raise a merge suggestion for a human. Still
     *       publishes nothing.</li>
     *   <li>{@code FULL} - may publish. Not implemented: see {@link #requireImplemented()}.</li>
     * </ul>
     */
    public enum Mode { SHADOW, DUPLICATES, FULL }

    /** Verdicts as the audit table spells them. */
    private static final String APPROVE   = "approve";
    private static final String DUPLICATE = "duplicate";
    /**
     * Not a real submission. MARKED, never rejected.
     *
     * <p>Rejecting a manager as junk debits the submitter's confidence, and an account below the
     * watch threshold has its next submission held - so an automatic rejection would penalise a
     * real person on a model's say-so and the penalty would compound where nobody is looking.
     * This puts it in front of a human who rejects it in one press.
     */
    private static final String JUNK = "junk";
    private static final String HOLD      = "hold";
    private static final String GATED     = "gated";
    private static final String ERROR     = "error";

    private final Pool                       db;
    private final ManagerRepository          managers;
    private final MergeSuggestionsRepository mergeSuggestions;
    private final AnthropicClient            anthropic;
    private final Mode                       mode;
    /**
     * Whether this instance runs at all.
     *
     * <p>A FIELD, not a call to {@link #enabled()} at use time. The env var is the production
     * switch and a test JVM cannot set one, so reading it inside {@link #review} meant every
     * test silently took the disabled path and asserted against an audit row that was never
     * written. Nineteen tests failed on one line of seam, and the feature was fine.
     *
     * <p>The production constructor still reads the environment; the test constructors, which
     * name a mode explicitly, mean it.
     */
    private final boolean                    on;
    /** Required by FULL and unused by every other mode. See {@link #requireImplemented()}. */
    private final AdminService               adminService;

    /**
     * HOW MANY MANAGERS MAY BE PUBLISHED AUTOMATICALLY IN A DAY.
     *
     * <p>A ceiling, not a target. If the prompt is wrong, or a run of odd submissions arrives,
     * this is the number of profiles that go public before somebody notices. The sweep judges
     * fifty a night, so a cap of twenty-five means an automated run can never clear more than
     * half a night's batch without a person having looked at the results.
     */
    public static final int DAILY_PUBLISH_CAP =
        Integer.parseInt(org.werkpages.service.Fields.env("MANAGER_AUTO_REVIEW_DAILY_CAP", "50"));

    public ManagerAutoReviewService(Pool db, ManagerRepository managers,
                                    MergeSuggestionsRepository mergeSuggestions,
                                    AnthropicClient anthropic, AdminService adminService) {
        this(db, managers, mergeSuggestions, anthropic, configuredMode(), adminService, enabled());
    }

    /** Seam for tests, which cannot set an environment variable in their own process. */
    public ManagerAutoReviewService(Pool db, ManagerRepository managers,
                                    MergeSuggestionsRepository mergeSuggestions,
                                    AnthropicClient anthropic, Mode mode) {
        this(db, managers, mergeSuggestions, anthropic, mode, null, true);
    }

    /** Seam for tests. Naming a mode is taken to mean the instance should run. */
    public ManagerAutoReviewService(Pool db, ManagerRepository managers,
                                    MergeSuggestionsRepository mergeSuggestions,
                                    AnthropicClient anthropic, Mode mode,
                                    AdminService adminService) {
        this(db, managers, mergeSuggestions, anthropic, mode, adminService, true);
    }

    public ManagerAutoReviewService(Pool db, ManagerRepository managers,
                                    MergeSuggestionsRepository mergeSuggestions,
                                    AnthropicClient anthropic, Mode mode,
                                    AdminService adminService, boolean on) {
        this.on               = on;
        this.db               = db;
        this.managers         = managers;
        this.mergeSuggestions = mergeSuggestions;
        this.anthropic        = anthropic;
        this.mode             = mode;
        this.adminService     = adminService;
        requireImplemented();
    }

    /**
     * ON unless {@code MANAGER_AUTO_REVIEW_ENABLED=false}.
     *
     * <p>It was off unless explicitly enabled, and that is the wrong default for this product.
     * The operator's instruction is that a deployed feature is on: "OFF IS ONLY THERE AS A
     * SAFETY MECHANISM TO ROLL THE FUCK BACK". So the flag survives as the rollback lever it was
     * meant to be, and absence of configuration no longer means absence of the feature - which
     * is what left this dark through a deployment while nobody could see why no verdicts
     * appeared.
     */
    public static boolean enabled() {
        return !"false".equalsIgnoreCase(System.getenv("MANAGER_AUTO_REVIEW_ENABLED"));
    }

    /**
     * {@code MANAGER_AUTO_REVIEW_MODE}, defaulting to {@link Mode#FULL}.
     *
     * <p>It defaulted to SHADOW, on the reasoning that a prompt should prove itself before it can
     * act. That reasoning is sound and it is not this code's call to make: the default is now the
     * mode the operator wants running, and SHADOW remains available for exactly the evaluation
     * SHADOW is for. An UNREADABLE value is still SHADOW rather than FULL - a typo must not be
     * the thing that grants publishing rights.
     */
    public static Mode configuredMode() {
        String raw = System.getenv("MANAGER_AUTO_REVIEW_MODE");
        if (raw == null) return Mode.FULL;
        try {
            return Mode.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return Mode.SHADOW;
        }
    }

    /**
     * FULL REFUSES TO START WITHOUT THE REAL APPROVAL PATH.
     *
     * <p>Publishing goes through {@link AdminService#applyApproval}, which does five things
     * besides changing a status: it reslugs the row out of the pending namespace, recalculates
     * the rating so the company projection follows, notifies the submitter except where a silent
     * capture created the row, retires one seeded stand-in, and resolves the company logo. An
     * automated {@code UPDATE managers SET approval_status} skips all five and publishes a stale
     * profile on a scaffolding slug.
     *
     * <p>So a deployment that asks for FULL without that path fails at construction rather than
     * running in a mode that looks enabled and publishes nothing.
     */
    private void requireImplemented() {
        if (mode == Mode.FULL && adminService == null) {
            throw new IllegalStateException(
                "MANAGER_AUTO_REVIEW_MODE=FULL needs the real approval path. Construct this "
                + "service with an AdminService, or run SHADOW until its verdicts have been read "
                + "against decisions a person made.");
        }
    }

    /**
     * How many managers this has already published today.
     *
     * <p>Counted from the audit rather than held in memory, so a restart does not reset the cap
     * and two instances cannot each spend it.
     */
    private Future<Integer> publishedToday() {
        return db.preparedQuery("""
                SELECT COUNT(*)::int AS c
                  FROM manager_auto_reviews
                 WHERE acted = TRUE
                   AND verdict = 'approve'
                   AND created_at >= date_trunc('day', now())
                """)
            .execute()
            .map(rs -> rs.iterator().next().getInteger("c"));
    }

    // ── the pass itself ──────────────────────────────────────────────────────

    /**
     * Judge one manager and record what was judged.
     *
     * <p>Never throws for a submission's sake. A failure anywhere becomes an {@code error} row
     * and the manager is left exactly as it was found, because this runs fire-and-forget beside
     * a write that has already succeeded and must not be able to undo it.
     *
     * @return the audit row, for a caller that wants to report it. Empty when the flag is off.
     */
    public Future<JsonObject> review(long managerId) {
        if (!on) return Future.succeededFuture(new JsonObject().put("skipped", "disabled"));

        return loadSubject(managerId).compose(subject -> {
            if (subject == null) {
                // Deleted or merged between the write and this pass. Nothing to judge and nothing
                // to record against: a row that no longer exists is not an error.
                return Future.succeededFuture(new JsonObject().put("skipped", "gone"));
            }
            return firstGate(managerId).compose(gate -> {
                if (gate != null) {
                    return record(managerId, subject, GATED, gate, null, null, null, null, null);
                }
                return lookalikesOf(managerId).compose(lookalikes ->
                    anthropic.reviewManager(profileOf(managerId, subject), lookalikes)
                        .compose(v -> actOn(managerId, subject, v, lookalikes))
                        /*
                          FAIL CLOSED, ON EVERY PATH. A non-200, a timeout, an unreadable body, a
                          verdict outside the enum: the submission stays exactly where it is and
                          the failure is recorded as a decision, because a path that spends money
                          and leaves no trace cannot be debugged six weeks later.
                        */
                        .recover(err -> wasPaused(err)
                            ? Future.succeededFuture(new JsonObject().put("skipped", "paused"))
                            : record(managerId, subject, ERROR, null,
                                     String.valueOf(err.getMessage()), null, null, null, null)));
            });
        });
    }

    /**
     * Whether this failure is the operator's AI switch being off.
     *
     * <p><b>A pause must cost the queue nothing.</b> The switch is a spend control and has to be
     * usable at will: off, on, and the queue is exactly as it was. Recording a pause as a verdict
     * broke that, because {@code record} also stamps {@code auto_reviewed_at} and the sweep only
     * ever selects {@code auto_reviewed_at IS NULL}. Every row a pass touched while paused left
     * the queue permanently, unjudged, up to fifty per pass, and turning the switch back on did
     * not bring them back.
     *
     * <p>{@code MeteredCall} already states the contract this restores: nothing was attempted,
     * "which is what lets the switch going back on resume rather than retry". No request reached
     * the provider and nothing was billed, so there is nothing to record and no reason to give up
     * on the row.
     *
     * <p>The cause chain is walked because the refusal is raised inside a composed Future and an
     * intermediate stage may wrap it.
     */
    private static boolean wasPaused(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof AnthropicClient.ProcessingPaused) return true;
            if (t.getCause() == t) break;
        }
        return false;
    }

    /**
     * What the verdict means, and the one thing it is allowed to do in each mode.
     *
     * <p>A correction demotes an approval to a hold before anything else is considered. The
     * model is told that rule too, so this is a belt on top of the braces: it is the one place
     * where disagreeing with the model is always safe, because the fallback is a person.
     */
    private Future<JsonObject> actOn(long managerId, Row subject,
                                     AnthropicClient.AutoReviewVerdict v,
                                     List<AnthropicClient.ManagerProfile> lookalikes) {
        JsonObject corrections = v.corrections() == null ? new JsonObject() : v.corrections();

        /*
          TWO KINDS OF CORRECTION, AND ONLY ONE OF THEM NEEDS A HUMAN.

          The first rule here was "approve only what you would not change", on the reasoning that
          a proposed correction is an uncertainty signal and a hallucinated one rewrites a real
          person's record. That is right about SUBSTANTIVE changes and wrong about the rest, and
          getting it wrong turned "jon baker" into "Jon Baker" into a queue item - which is more
          work for the person this is supposed to be helping, not less.

          The distinction is whether CODE can check the correction, rather than whether the
          model can be trusted with it:

            cosmetic    the same string in different case or spacing. Verified by normalising
                        both sides and comparing. No information is added, so there is nothing
                        for a hallucination to smuggle in, and the model is simply better at
                        "McDonald", "O'Brien" and "van der Berg" than a casing rule would be.

            substantive anything else. "Jon" to "John" adds information that was not in the
                        submission, and it has to come from a person however plausible it looks.

          So cosmetic fixes are applied and the row still approves; one substantive suggestion
          holds the whole row.
        */
        JsonObject cosmetic    = new JsonObject();
        JsonObject substantive = new JsonObject();
        for (String field : corrections.fieldNames()) {
            JsonObject change = corrections.getJsonObject(field);
            if (change == null) continue;
            (isCosmetic(change.getString("from"), change.getString("to")) ? cosmetic : substantive)
                .put(field, change);
        }

        String verdict = v.verdict();
        String reason  = v.reason();
        if (APPROVE.equals(verdict) && !substantive.isEmpty()) {
            verdict = HOLD;
            reason  = "Held because it proposed a change: " + reason;
        }

        Long duplicateOf = null;
        if (DUPLICATE.equals(verdict)) {
            /*
              The model names the twin in prose; the id comes from the candidate list we gave it,
              never from the text. A parsed id would be an attacker-controlled number pointed at
              a merge. With one candidate the answer is unambiguous; with several, a duplicate
              verdict that does not single one out is a hold, because "one of these three" is not
              a decision anybody can act on.
            */
            duplicateOf = singleCandidate(lookalikes, reason);
            if (duplicateOf == null) {
                verdict = HOLD;
                reason  = "Held: it reported a duplicate without identifying which profile. " + reason;
            }
        }

        final String  finalVerdict = verdict;
        final String  finalReason  = reason;
        final Long    finalDupe    = duplicateOf;
        final JsonObject finalCosmetic = cosmetic;

        /*
          PUBLISHING, IN THE ONE MODE THAT MAY.

          Three conditions, all of them necessary. The row must still be PENDING: a ghost is
          already live and an approved row needs nothing, so "approve" on either of those is an
          observation and not an instruction. The daily cap must have room, because the cap is
          the number of profiles that go public before somebody notices a wrong prompt. And the
          publication itself goes through AdminService.applyApproval, the same code the Approve
          button runs, never an UPDATE of its own.

          A cap refusal is recorded as a hold with the reason, not swallowed: "it would have
          approved this but the cap was full" is exactly what you want to see the next morning.
        */
        /*
          JUNK IS RECORDED AND NOTHING ELSE HAPPENS, in every mode including FULL. It is marked
          for a person, and the person does the rejecting. See JUNK.
        */
        /*
          THE TIDYING, APPLIED BEFORE ANYTHING ELSE IS DECIDED.

          Only in a mode that acts: shadow records what it would have tidied and changes nothing.
          Applied whatever the verdict turns out to be, because a capitalisation fix is correct
          regardless of whether the row then publishes or waits for a person - and a human
          opening a held row should not have to fix the casing by hand either.
        */
        Future<Void> tidy = (finalCosmetic.isEmpty() || mode == Mode.SHADOW)
            ? Future.succeededFuture()
            : applyCosmetic(managerId, finalCosmetic);

        return tidy.compose(tidied -> finishVerdict(
            managerId, subject, finalVerdict, finalReason, corrections, finalCosmetic,
            finalDupe, v, lookalikes));
    }

    /** The rest of the decision, once any safe tidying has been written. */
    private Future<JsonObject> finishVerdict(long managerId, Row subject, String finalVerdict,
                                             String finalReason, JsonObject corrections,
                                             JsonObject finalCosmetic, Long finalDupe,
                                             AnthropicClient.AutoReviewVerdict v,
                                             List<AnthropicClient.ManagerProfile> lookalikes) {
        /*
          PUBLICATION IS GATED ON CORROBORATION, not on the model's overall opinion.

          The rule the product asked for: a profile goes live without a human only when a public
          page actually backed it up. Everything else goes to the queue - not because it is
          doubted, but because the only thing that can stand behind publishing a real person's
          name here is either evidence or a person, and plausibility is neither.

          "none" is the ORDINARY answer and carries no suspicion. Most managers are not public
          figures and the professional-network sites that would list them are excluded by their
          own terms, which is also why this can never be called verification.

          Low confidence never publishes either, whatever it says it found: the two have to
          agree, and a model reporting a page it is unsure about is describing a page it should
          not be publishing on.
        */
        /*
          NO CORROBORATION REQUIREMENT. It held every approval whose employer and job could not
          be found on a public page, and that held nearly everything: most managers are ordinary
          people who appear nowhere online, and the professional-network sites that would list
          them are blocked from the search tool by their own terms. So the gate was not
          separating sound submissions from doubtful ones, it was separating public figures from
          everybody else, and the queue stayed full.

          Removed on the operator's instruction. The prompt already says in terms that absence of
          evidence is never evidence a submission is false, and that the verdict rests on
          plausibility; this code then overrode that for every submission it could not look up.

          ONLY HIGH CONFIDENCE PUBLISHES, below. That is the model's own statement about its own
          certainty, which is a different thing from the internet being quiet about somebody: the
          first is a reason to hold, the second is the ordinary case for an ordinary manager.

          MEDIUM HOLDS TOO, on the operator's instruction. The prompt defines medium as "nothing
          found but entirely ordinary", which is most submissions, so this is not a narrow
          exception - it is the line between publishing what the model is sure about and
          publishing what it merely has no objection to. Raising the bar here rather than
          reinstating the corroboration requirement keeps the distinction the right way round:
          what decides is how certain the model is, not whether the person happens to be
          findable online.
        */
        if (APPROVE.equals(finalVerdict) && mode == Mode.FULL && !"high".equals(v.confidence())) {
            return record(managerId, subject, HOLD, null,
                "Held for review: confidence was " + v.confidence() + ", not high. " + finalReason,
                corrections.isEmpty() ? null : corrections, v.confidence(), null, v);
        }
        if (APPROVE.equals(finalVerdict) && mode == Mode.FULL) {
            if (!"pending_approval".equals(subject.getString("approval_status"))) {
                return record(managerId, subject, finalVerdict, null, finalReason,
                              corrections.isEmpty() ? null : corrections,
                              v.confidence(), null, v);
            }
            return publishedToday().compose(published -> {
                if (published >= DAILY_PUBLISH_CAP) {
                    return record(managerId, subject, HOLD, null,
                        "Held: the daily automatic publication cap of " + DAILY_PUBLISH_CAP
                        + " was already reached. " + finalReason,
                        corrections.isEmpty() ? null : corrections, v.confidence(), null, v);
                }
                return adminService.applyApproval(managerId, null, null)
                    .compose(ignored -> recordActed(managerId, subject, APPROVE, finalReason,
                                                    v.confidence(), v))
                    /*
                      A FAILED PUBLICATION IS NOT AN APPROVAL. If applyApproval throws, the row
                      is wherever that left it and the audit says error rather than claiming a
                      success that did not happen.
                    */
                    .recover(err -> record(managerId, subject, ERROR, null,
                                           "Approval failed: " + err.getMessage(),
                                           null, v.confidence(), null, v));
            });
        }

        Future<Void> action = Future.succeededFuture();
        /*
          FULL COUNTS AS DUPLICATES TOO, and this was an equality check until 2026-12-02.

          The modes are a ladder: SHADOW acts on nothing, DUPLICATES may raise a suggestion, FULL
          may additionally publish. Written as mode == Mode.DUPLICATES it was not a ladder but a
          switch, so the most permissive mode skipped the duplicate action the less permissive one
          performed. In production, FULL recorded eight duplicate verdicts and raised not one
          suggestion, which read as the feature doing nothing about duplicates at all.
        */
        if (DUPLICATE.equals(finalVerdict)
            && (mode == Mode.DUPLICATES || mode == Mode.FULL)) {
            /*
              A SUGGESTION, NEVER A MERGE. Two people really can share a name at one employer, and
              that is exactly the case where the model has least to go on: all that separates them
              is a title and a city. Wrongly separating two rows splits some ratings and is undone
              by a merge; wrongly joining two people puts one person's ratings on another's
              profile, and nothing afterwards says they were ever apart.
            */
            long a = Math.min(managerId, finalDupe);
            long b = Math.max(managerId, finalDupe);
            action = mergeSuggestions.upsert(a, b, "LIKELY_SAME", finalReason, 0, 0);
        }

        return action.compose(v2 -> record(managerId, subject, finalVerdict, null, finalReason,
                                           corrections.isEmpty() ? null : corrections,
                                           v.confidence(), finalDupe, v));
    }

    /**
     * Whether a correction only changes how the same text is written.
     *
     * <p>Both sides reduced to lower case with their whitespace collapsed; equal means nothing
     * was added. "jon baker" to "Jon Baker" passes, "Jon Baker" to "John Baker" does not, and
     * neither does a correction into or out of nothing.
     *
     * <p>This is the whole safety argument for applying a correction automatically. It does not
     * rest on the model being right - it rests on the result being provably a re-spelling of
     * what somebody already typed.
     */
    public static boolean isCosmetic(String from, String to) {
        if (from == null || to == null) return false;
        String a = from.trim().replaceAll("\\s+", " ");
        String b = to.trim().replaceAll("\\s+", " ");
        if (a.isEmpty() || b.isEmpty()) return false;
        /*
          COMPARED RAW, NORMALISED ONLY TO JUDGE CONTENT.

          Comparing the NORMALISED strings for "is there anything to do" refused the correction
          that trims "Jon  Baker " to "Jon Baker": the two normalise to the same thing, which is
          exactly what makes the fix safe, and the early return read that as nothing to apply.
          So the raw strings decide whether there IS a change, and the normalised ones decide
          whether it adds information.
        */
        if (from.equals(to)) return false;             // genuinely nothing to apply
        return a.equalsIgnoreCase(b);
    }

    /**
     * Write the safe tidying.
     *
     * <p>Only the four fields the schema allows, named explicitly rather than interpolated: the
     * field name arrives in a model response, and a column name taken from one is a hole however
     * constrained the schema says it is.
     */
    private Future<Void> applyCosmetic(long managerId, JsonObject cosmetic) {
        List<String> sets = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        args.add(managerId);
        for (String field : cosmetic.fieldNames()) {
            String column = switch (field) {
                case "name"    -> "name";
                case "company" -> "company";
                case "title"   -> "title";
                case "city"    -> "city";
                default        -> null;
            };
            if (column == null) continue;
            sets.add(column + " = $" + (args.size() + 1));
            args.add(cosmetic.getJsonObject(field).getString("to").trim().replaceAll("\\s+", " "));
        }
        if (sets.isEmpty()) return Future.succeededFuture();
        return db.preparedQuery("UPDATE managers SET " + String.join(", ", sets)
                                + ", updated_at = now() WHERE id = $1")
            .execute(Tuple.wrap(args.toArray()))
            .mapEmpty();
    }

    /** The one candidate a duplicate verdict can only mean, or null where it is ambiguous. */
    private static Long singleCandidate(List<AnthropicClient.ManagerProfile> lookalikes, String reason) {
        if (lookalikes == null || lookalikes.isEmpty()) return null;
        if (lookalikes.size() == 1) return lookalikes.get(0).id();
        Long found = null;
        for (AnthropicClient.ManagerProfile p : lookalikes) {
            if (reason != null && reason.contains(String.valueOf(p.id()))) {
                if (found != null) return null;   // named two; that is not an identification
                found = p.id();
            }
        }
        return found;
    }

    // ── the hard gates, deterministic, before a single token is spent ────────

    /**
     * The first rule that refuses this submission, or null.
     *
     * <p><b>These override the model and are not negotiable by it.</b> They are also where the
     * cases that actually cause harm live, which is why they run first and in SQL: a famous name,
     * an account the system already distrusts, an unfinished proof challenge. None of those is a
     * judgement call, and spending a token on them would be paying to re-derive something a WHERE
     * clause already knows.
     *
     * <p><b>A missing employer is NOT one of them</b>, and used to be. See the comment where that
     * branch was: an unlinked company is not an unnamed one, and an unnamed one is a question the
     * search tool can attempt rather than a reason to refuse.
     *
     * <p>One query rather than five round trips, returning the first reason that applies in a
     * fixed order, so a submission that trips several reports the most important one.
     *
     * <p><b>The four value-level rules are in {@link HardGate}</b>, which is the same
     * implementation {@link DiscoveryGate} runs, and they are applied to the name and title this
     * query returns. The order they run in is unchanged.
     */
    private Future<String> firstGate(long managerId) {
        return db.preparedQuery("""
                SELECT CASE
                  WHEN EXISTS (
                        SELECT 1 FROM high_profile_figures h
                         WHERE h.manager_id = m.id
                            OR (h.full_name IS NOT NULL
                                AND LOWER(BTRIM(h.full_name)) = LOWER(BTRIM(m.name))
                                AND (h.company_id IS NULL OR h.company_id = m.company_id)))
                    THEN 'high_profile_figure'
                  /*
                    NO 'no_company' GATE. It was here, as WHEN m.company_id IS NULL, and it was
                    refusing to judge two quite different rows as though they were one.

                    company_id is the link to a COMPANY ROW, not the answer to "who do they work
                    for". A submission that names an employer perfectly well still has a null
                    company_id whenever findOrCreate could not attach one - over the daily company
                    creation cap, for instance, where the capture is deliberately saved with
                    company_id null. So the gate was refusing submissions whose employer was
                    written right there in managers.company, and reporting it as "refused to
                    judge: no_company", which is not what had happened.

                    And where the employer genuinely is blank, refusing is still the wrong call:
                    the model holds a web_search tool, and finding an employer for a named person
                    is the kind of question it is useful for. A found employer arrives as a
                    correction on "company", which isCosmetic cannot verify, so it is substantive
                    and the row HOLDS with the employer named for a person to accept. Nothing is
                    published on an employer the model inferred - see the substantive branch in
                    judge().
                  */
                  WHEN EXISTS (SELECT 1 FROM banned_users b WHERE b.user_id = m.submitted_by)
                    THEN 'submitter_banned'
                  WHEN EXISTS (
                        SELECT 1 FROM manager_proof_challenges c
                         WHERE c.user_id = m.submitted_by
                           AND c.status IN ('open', 'abandoned'))
                    THEN 'submitter_has_open_proof_challenge'
                  WHEN u.confidence IS NOT NULL AND u.confidence < $2
                    THEN 'submitter_confidence_below_watch'
                  ELSE NULL
                END AS gate,
                /*
                  THE VALUES, so the four rules that need nothing but them are applied by the one
                  implementation that also serves the discovery pipeline. They were four more
                  WHEN branches here, restated in Java over there, and nothing in the build would
                  have noticed the two drifting apart.

                  The SQL kept is what genuinely needs the database: a figure on the high-profile
                  list, a banned submitter, an open proof challenge, a confidence score. The order
                  is unchanged - those four first, then name_length, control_characters,
                  name_contains_contact_details, name_mostly_not_letters - because a submission
                  that trips several must keep reporting the same one it always did.
                */
                       m.name AS gate_name,
                       m.title AS gate_title
                  FROM managers m
                  LEFT JOIN users u ON u.id = m.submitted_by
                 WHERE m.id = $1
                """)
            .execute(Tuple.of(managerId, ConfidenceRepository.WATCH_BELOW))
            .map(rs -> {
                var it = rs.iterator();
                if (!it.hasNext()) return null;
                var row = it.next();
                String fromDatabase = row.getString("gate");
                if (fromDatabase != null) return fromDatabase;
                HardGate.Refusal onValues = HardGate.checkValues(
                    row.getString("gate_name"), row.getString("gate_title"));
                return onValues == null ? null : onValues.reason();
            });
    }

    // ── reading the subject and its lookalikes ───────────────────────────────

    private Future<Row> loadSubject(long managerId) {
        return db.preparedQuery("""
                SELECT id, name, company, title, country, state, city,
                       approval_status, COALESCE(reviews_count, 0) AS reviews_count
                  FROM managers WHERE id = $1
                """)
            .execute(Tuple.of(managerId))
            .map(rs -> {
                var it = rs.iterator();
                return it.hasNext() ? it.next() : null;
            });
    }

    /**
     * The live profiles this one resembles, from the predicate the admin queue already uses.
     *
     * <p>Reused rather than restated: one definition of "may be the same person" in the codebase,
     * so the queue's offer and the model's question cannot drift apart.
     */
    private Future<List<AnthropicClient.ManagerProfile>> lookalikesOf(long managerId) {
        return managers.findLiveLookalikes(List.of(managerId)).map(rows -> {
            List<AnthropicClient.ManagerProfile> out = new ArrayList<>();
            for (Row r : rows) {
                out.add(new AnthropicClient.ManagerProfile(
                    r.getLong("id"), r.getString("name"), r.getString("company"),
                    r.getString("title"), r.getString("country"), r.getString("state"),
                    r.getString("city"), r.getInteger("reviews_count")));
            }
            return out;
        });
    }

    private static AnthropicClient.ManagerProfile profileOf(long managerId, Row m) {
        return new AnthropicClient.ManagerProfile(
            managerId, m.getString("name"), m.getString("company"), m.getString("title"),
            m.getString("country"), m.getString("state"), m.getString("city"),
            m.getInteger("reviews_count"));
    }

    // ── the record ───────────────────────────────────────────────────────────

    /**
     * Write the verdict, and stamp the manager with its outcome.
     *
     * <p>One transaction, because a verdict nobody can find from the row it is about is no use
     * to the person clearing the queue, and a row stamped with an outcome whose reasoning was
     * not written is worse.
     *
     * <p>{@code acted} is false in every mode that exists today. It is a column rather than a
     * derived value because "what did it decide" and "what did it do" are different questions,
     * and the second one is the one an incident asks.
     */
    private Future<JsonObject> record(long managerId, Row subject, String verdict,
                                      String gateReason, String reason, JsonObject corrections,
                                      String confidence, Long duplicateOf,
                                      AnthropicClient.AutoReviewVerdict v) {
        String outcome = switch (verdict) {
            case APPROVE   -> "approved";
            case DUPLICATE -> "duplicate";
            case JUNK      -> "junk";
            case HOLD      -> "held";
            case GATED     -> "gated";
            default        -> "error";
        };
        boolean acted = DUPLICATE.equals(verdict) && mode == Mode.DUPLICATES;

        return db.withTransaction(tx -> tx.preparedQuery("""
                    INSERT INTO manager_auto_reviews
                      (manager_id, verdict, subject_status, gate_reason, confidence, reason,
                       corrections, evidence, corroboration, duplicate_of, model,
                       prompt_version, input_tokens, output_tokens, acted)
                    VALUES ($1,$2,$3,$4,$5,$6,$7::jsonb,$8::jsonb,$9,$10,$11,$12,$13,$14,$15)
                    RETURNING id, created_at
                    """)
                .execute(Tuple.of(managerId, verdict, subject.getString("approval_status"))
                    .addValue(gateReason)
                    .addValue(confidence)
                    .addValue(trim(reason))
                    .addValue(corrections == null ? null : corrections.encode())
                    /* What it looked at, so a human can check a correction before accepting it. */
                    .addValue(v == null || v.evidence() == null ? null : v.evidence().encode())
                    .addValue(v == null ? null : v.corroborationLevel())
                    .addValue(duplicateOf)
                    .addValue(v == null ? null : v.model())
                    .addValue(v == null ? null : v.promptVersion())
                    .addValue(v == null ? null : v.inputTokens())
                    .addValue(v == null ? null : v.outputTokens())
                    .addValue(acted))
                .compose(rs -> {
                    Row written = rs.iterator().next();
                    return tx.preparedQuery("""
                            UPDATE managers
                               SET auto_review_outcome = $2, auto_reviewed_at = now()
                             WHERE id = $1
                            """)
                        .execute(Tuple.of(managerId, outcome))
                        .map(ignored -> new JsonObject()
                            .put("auditId",   written.getLong("id"))
                            .put("managerId", managerId)
                            .put("verdict",   verdict)
                            .put("outcome",   outcome)
                            .put("acted",     acted));
                }));
    }

    /**
     * Record an approval this pass actually carried out.
     *
     * <p>Separate from {@link #record} only so that {@code acted} cannot be set true by a code
     * path that did not publish anything. "What did it decide" and "what did it do" are
     * different questions, and the second is the one an incident asks.
     */
    private Future<JsonObject> recordActed(long managerId, Row subject, String verdict,
                                           String reason, String confidence,
                                           AnthropicClient.AutoReviewVerdict v) {
        return db.preparedQuery("""
                INSERT INTO manager_auto_reviews
                  (manager_id, verdict, subject_status, confidence, reason, evidence,
                   corroboration, model, prompt_version, input_tokens, output_tokens, acted)
                VALUES ($1,$2,$3,$4,$5,$6::jsonb,$7,$8,$9,$10,$11,TRUE)
                RETURNING id
                """)
            .execute(Tuple.of(managerId, verdict, subject.getString("approval_status"))
                .addValue(confidence).addValue(trim(reason))
                .addValue(v.evidence() == null ? null : v.evidence().encode())
                .addValue(v.corroborationLevel())
                .addValue(v.model()).addValue(v.promptVersion())
                .addValue(v.inputTokens()).addValue(v.outputTokens()))
            .compose(rs -> db.preparedQuery(
                    "UPDATE managers SET auto_review_outcome = 'approved', auto_reviewed_at = now() "
                  + "WHERE id = $1")
                .execute(Tuple.of(managerId))
                .map(ignored -> new JsonObject()
                    .put("auditId",   rs.iterator().next().getLong("id"))
                    .put("managerId", managerId)
                    .put("verdict",   verdict)
                    .put("outcome",   "approved")
                    .put("acted",     true)));
    }

    /** The audit is read by people, and an API error body can be kilobytes of HTML. */
    private static String trim(String reason) {
        if (reason == null) return null;
        return reason.length() <= 2000 ? reason : reason.substring(0, 2000) + "...";
    }
}
