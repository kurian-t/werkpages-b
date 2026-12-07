package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;

import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.repository.ManagerCandidateRepository;

import java.util.ArrayList;
import java.util.List;

import static org.werkpages.service.DiscoveryTypes.*;

/**
 * Stage 6: who is this. <b>Metered.</b>
 *
 * <h2>What it is asked, and the two things it is not</h2>
 *
 * <p>Two questions: do these sightings describe one person, and is that person one of the live
 * profiles the directory already holds. That is all. It is not asked whether the person really
 * holds the job - stage 7 asks that, against sources, from its own cap - and it is not allowed to
 * decide an association on its own: a model's "same person" on rows that do not match on name and
 * employer <b>blocks</b> publication and raises the candidate for a person, it does not close it
 * against somebody else's profile.
 *
 * <p>That asymmetry is the whole safety argument. A wrong block costs a candidate a day in a
 * queue. A wrong association attributes a stranger's rating to the wrong human being.
 *
 * <h2>An unresolved identity is a legitimate answer</h2>
 *
 * <p>{@code subject_is_one_person: false} escalates. The requirement is explicit that an ambiguous
 * identity may still need a person after research, so nothing here nudges an unclear answer into a
 * match to make the stage look finished.
 *
 * <h2>Why a call is usually NOT made</h2>
 *
 * <p>The candidate's {@code resolution_fingerprint} is one of the four separate invalidation keys,
 * and it is computed from the membership ids, the normalised fields, the model and the prompt
 * version. If it is unchanged and a verdict is already stored, the stored verdict stands and
 * nothing is spent. A casing correction does not re-ask it, because
 * {@code applyCorrection} leaves the fingerprint alone; an admin editing a value does re-ask it,
 * because the normalised fields are in the key.
 *
 * <h2>What is stored, and where the verdict is allowed to reach</h2>
 *
 * <p>The verdict is written to {@code manager_candidates.confidences}, which
 * {@link DeterministicConfidence#mergeWithResolver} reads as "the resolver's answer". It therefore
 * reaches exactly two fields: {@code identity} and {@code duplicate}. {@code employment} is
 * deliberately out of reach - that is decided by evidence and policy, and letting a model raise it
 * would route round the publication gate rather than pass through it - so this stores LOW for it
 * and the merge ignores the value either way.
 */
public class CandidateIdentityResolver {

    /**
     * The bound that makes the reservation bounded: the system prompt, a subject, at most
     * {@code maxObservationsPerCall} sightings and at most {@code maxCandidatesPerCall} rows.
     *
     * <p>Measured against the prompt: the system block runs about 700 tokens, a sighting about 40
     * and an offered row about 60, so 40 sightings and 12 rows is about 3,000. 4,500 is the
     * ceiling the reservation is computed from rather than whatever a particular call uses.
     */
    private static final int MAX_INPUT_TOKENS  = 4500;
    private static final int MAX_OUTPUT_TOKENS = 2048;

    /** No search tool on this call, so no search cost in the bound. */
    private static final int MAX_SEARCHES = 0;

    private final AnthropicClient anthropic;
    private final ManagerCandidateRepository candidates;
    private final AiBudgetRepository budget;
    private final io.vertx.sqlclient.Pool pool;

    public CandidateIdentityResolver(io.vertx.sqlclient.Pool pool, AnthropicClient anthropic,
                                     ManagerCandidateRepository candidates,
                                     AiBudgetRepository budget) {
        this.pool = pool;
        this.anthropic = anthropic;
        this.candidates = candidates;
        this.budget = budget;
    }

    /** What one attempt did. */
    public enum Disposition {
        /** The fingerprint is unchanged and a verdict is already stored. No call, no spend. */
        SERVED_FROM_CACHE,
        /** A call was made and a verdict stored. The candidate's revision has moved. */
        RESOLVED,
        /** The sightings describe more than one person. Stored, and the candidate escalates. */
        AMBIGUOUS,
        /** Today's cap for this workstream is spent. The candidate waits. */
        BUDGET_EXHAUSTED,
        /** Another worker holds this exact question. */
        ALREADY_IN_FLIGHT,
        /** An operator switched AI processing off. Not attempted, nothing held, resumes later. */
        PAUSED_BY_ADMIN,
        /** Switched off, or no key is configured. */
        DISABLED,
        /** Nothing to ask about: no name, or nothing that could change the answer. */
        NOT_APPLICABLE,
        /**
         * The call failed, or its answer would not parse. NOTHING is stored and the candidate is
         * untouched, so the question can be asked again. A failure must not read as a verdict of
         * low identity: that would be indistinguishable from the model having looked and been
         * unconvinced.
         */
        FAILED,
        /**
         * This question has had its allowance of PAID attempts and goes to a person.
         *
         * <p>Distinct from {@link #FAILED}, which is one attempt that did not work and is still
         * retryable, and from {@link #BUDGET_EXHAUSTED}, which is the day's cap and resolves
         * itself tomorrow. This one does not resolve itself: the question will keep failing, so
         * retrying it is spending money to learn nothing, and a person has to look.
         *
         * <p>No call is made, so nothing is reserved and nothing is charged.
         */
        ATTEMPTS_EXHAUSTED
    }

    /**
     * @param disposition what happened
     * @param stored      whether the candidate row changed, so the caller must re-read it
     * @param reason      one line for the audit
     * @param namedId     a live manager the resolver called the same person, when there was one
     */
    public record Resolution(Disposition disposition, boolean stored, String reason, Long namedId) {
        static Resolution of(Disposition d, String reason) {
            return new Resolution(d, false, reason, null);
        }
    }

    /**
     * Resolves one candidate's identity, unless the answer is already known.
     *
     * @param candidate the candidate row as read, whose revision guards the write
     * @param input     everything the engine would read, so the sightings and the offered rows come
     *                  from the same assembly the decision will be made from
     */
    public Future<Resolution> resolve(Row candidate, CandidateDecisionEngine.Input input,
                                      List<Row> membership) {
        if (!DiscoveryFlags.identityResolutionEnabled()) {
            return Future.succeededFuture(Resolution.of(Disposition.DISABLED, "switched off"));
        }
        if (anthropic == null) {
            return Future.succeededFuture(Resolution.of(Disposition.DISABLED, "no client"));
        }

        CandidateAssembly.Reconciled reconciled = input.reconciled();
        String name = reconciled.normalized(F_NAME);
        if (name.isEmpty()) {
            return Future.succeededFuture(Resolution.of(Disposition.NOT_APPLICABLE, "no name"));
        }

        /*
          THE GATE IS CHECKED BEFORE THE SPEND, not after. A candidate the product will not publish
          - a figure on the high-profile list, a suppressed identity, a name that is an email
          address - must not have a token spent working out who it is. That is the whole reason
          DiscoveryGate runs at retrieval and again here.
        */
        if (input.gateRefusal() != null) {
            return Future.succeededFuture(Resolution.of(Disposition.NOT_APPLICABLE,
                "refused by a hard gate: " + input.gateRefusal().reason()));
        }

        List<Long> observationIds = new ArrayList<>();
        for (Row m : membership) {
            Long oid = m.getLong("observation_id");
            if (oid != null) observationIds.add(oid);
        }

        /*
          THE OFFERED ROWS ARE PART OF THE QUESTION, so they are part of its key. A live profile of
          the same name appearing at the same employer changes what is being asked, and the stored
          answer was given when there was nobody to confuse this person with.
        */
        String fingerprint = CandidateAssembly.resolutionFingerprintOf(
            reconciled, observationIds, liveMatchIds(input.liveMatches()),
            AnthropicClient.reviewModel(),
            AnthropicClient.IDENTITY_PROMPT_VERSION);

        /*
          THE FINGERPRINT ALONE DECIDES, and not the confidences object beside it.

          `create` writes Confidences.unknown() - all five LOW - so a non-empty confidences object
          is the initial state rather than a verdict, and reading it as one is what made every
          candidate permanently unpublishable before a call had ever been made. The fingerprint is
          written by store() below and by nothing else, so it is the only marker of "this question
          has been answered".
        */
        String stored = candidate.getString("resolution_fingerprint");
        if (fingerprint.equals(stored)) {
            return Future.succeededFuture(Resolution.of(Disposition.SERVED_FROM_CACHE,
                "the question has not changed since it was last answered"));
        }

        /*
          RETRY ELIGIBILITY, DECIDED SEPARATELY FROM WHAT HAS BEEN CHARGED.

          ai_budget_fingerprint is UNIQUE over reserved|dispatched|settled, so a dispatched call
          that then failed holds its key for ever: MeteredCall settles it at the reserved maximum
          because it cannot be known not to have been billed. That accounting is right and is left
          exactly as it is - no charged reservation is released, and 'abandoned' would not mean "no
          charge" either.

          What was missing was any separate notion of whether the QUESTION may be asked again. One
          transient provider failure stranded a candidate permanently, invisibly. So:

            * the attempt ordinal goes into the RESERVATION key, making each retry its own ledger
              row - every attempt separately reserved, separately settled, separately auditable,
              and an identical attempt already in flight still refused as a duplicate;
            * the ordinal is NOT in the candidate's resolution_fingerprint, which stays the pure
              cache key for "has this question been answered";
            * the count is bounded, because retrying a question that keeps failing is a budget leak
              with extra steps;
            * on exhaustion the candidate goes to a person, with no call made.
        */
        int alreadyAttempted = ManagerCandidateRepository.identityAttemptsFor(candidate,
                                                                             fingerprint);
        if (alreadyAttempted >= DiscoveryFlags.identityMaxAttempts()) {
            return Future.succeededFuture(Resolution.of(Disposition.ATTEMPTS_EXHAUSTED,
                "identity resolution failed " + alreadyAttempted + " times for this question, "
              + "which is its allowance, so it needs a person rather than another paid attempt"));
        }
        int attempt = alreadyAttempted + 1;

        List<AnthropicClient.ManagerProfile> offered = offeredRows(input);
        AnthropicClient.IdentityQuestion question = new AnthropicClient.IdentityQuestion(
            reconciled.value(F_NAME), reconciled.value(F_COMPANY), reconciled.value(F_TITLE),
            locationOf(reconciled), sessionsOf(candidate),
            sightings(reconciled, membership), offered);

        int reserved = MeteredCall.boundedCents(MAX_INPUT_TOKENS, MAX_OUTPUT_TOKENS, MAX_SEARCHES);

        return MeteredCall.<AnthropicClient.IdentityVerdict>run(
                budget, AiBudgetRepository.WS_NEW_CANDIDATES,
                DiscoveryFlags.newCandidatesDailyCapCents(), reserved,
                /*
                  THE LEDGER KEY, which is the question AND which attempt at it. The candidate's
                  own resolution_fingerprint - the cache key - deliberately does not carry the
                  ordinal: one is "has this been answered", the other is "has this attempt been
                  paid for", and conflating them is what stranded candidates.
                */
                fingerprint + "#a" + attempt,
                AiBudgetRepository.OP_IDENTITY,
                () -> anthropic.resolveIdentity(question),
                verdict -> MeteredCall.actualCents(verdict.inputTokens(), verdict.outputTokens(),
                                                   MAX_SEARCHES))
            .compose(result -> {
                if (!result.called()) {
                    /*
                      NOTHING LEFT, SO NOTHING COUNTED. A pause, the day's cap or a duplicate in
                      flight all reserved nothing and charged nothing, so none of them is an
                      attempt. The pause case is the one that matters: the switch is a spend
                      control and must be usable at will, which means a pass taken while it is off
                      costs the candidate none of its allowance.
                    */
                    return Future.succeededFuture(Resolution.of(
                        MeteredCall.REFUSED_BUDGET.equals(result.refusal())
                            ? Disposition.BUDGET_EXHAUSTED
                            : MeteredCall.REFUSED_PAUSED.equals(result.refusal())
                                ? Disposition.PAUSED_BY_ADMIN
                                : Disposition.ALREADY_IN_FLIGHT,
                        "no call was made: " + result.refusal()));
                }
                // Dispatched, so it is an attempt whatever the answer turns out to be.
                return candidates.countDispatchedIdentityAttempt(candidate.getLong("id"),
                                                                 fingerprint)
                    .compose(counted -> store(candidate, input, fingerprint, result.value()));
            })
            /*
              A FAILED CALL IS NOT A VERDICT. MeteredCall has already settled the money according
              to whether the request was dispatched, so the spend is accounted for; what must not
              happen is a confidence being written, because a stored LOW identity is read by the
              merge as "the resolver looked and was not convinced" and would gate publication on
              an answer nobody ever gave.
            */
            .recover(failure -> {
                System.err.println("identity resolution failed for candidate "
                                 + candidate.getLong("id") + ": " + failure.getMessage());
                /*
                  AND A FAILURE IS AN ATTEMPT. MeteredCall has already settled this reservation
                  according to whether the request was dispatched, so if it reached the provider it
                  is charged - and it is exactly that case this bound exists to stop repeating for
                  ever. Counted here rather than up front, so the refusals above stay free.

                  The counting is recovered too: failing to write the count must not escalate one
                  failed call into a failed batch.
                */
                return candidates.countDispatchedIdentityAttempt(candidate.getLong("id"),
                                                                 fingerprint)
                    .otherwiseEmpty()
                    .map(counted -> Resolution.of(Disposition.FAILED,
                        "the call failed and nothing was stored: " + failure.getMessage()));
            });
    }

    /**
     * Writes the verdict against the revision it was computed from.
     *
     * <p>A zero-row update means the candidate moved while the call was in flight - an admin locked
     * it, a later observation arrived - and the verdict is discarded rather than forced on a row it
     * was not about. The money is already settled; a stale verdict costs one re-ask.
     */
    private Future<Resolution> store(Row candidate, CandidateDecisionEngine.Input input,
                                     String fingerprint,
                                     AnthropicClient.IdentityVerdict verdict) {
        long id = candidate.getLong("id");
        int revision = candidate.getInteger("revision");

        Confidence identity = verdict.oneSubject()
            ? Confidence.fromWireName(verdict.identityConfidence())
            /*
              MORE THAN ONE PERSON IN THE SIGHTINGS. Identity is LOW whatever the model said about
              its own certainty, because "I am sure these are two people" is not a high identity
              confidence - it is the absence of one.
            */
            : Confidence.LOW;

        Long firstNamed = null;
        Confidence duplicate = Confidence.LOW;
        List<String> unclear = new ArrayList<>();
        for (AnthropicClient.IdentityMatch m : verdict.matches()) {
            if ("same".equals(m.verdict())) {
                /*
                  DERIVED FROM THE VERDICTS, NEVER READ FROM answer_confidence.

                  Confidences.duplicate means "this duplicates a live profile" and HIGH blocks
                  publication. The model's own answer_confidence means "how sure am I of what I
                  just said", so a model confidently reporting that every offered row is a
                  DIFFERENT person would, if that field were copied across, have blocked the very
                  publication it had cleared.

                  HIGH on any "same" regardless of how sure it claims to be: publishing a second
                  profile for somebody who already has one is the worse error, so a merely
                  possible duplicate still stops it and raises it for a person.
                */
                duplicate = Confidence.HIGH;
                if (firstNamed == null) firstNamed = m.id();
            } else if ("unclear".equals(m.verdict())) {
                unclear.add(String.valueOf(m.id()));
            }
        }

        Confidences toStore = new Confidences(identity, Confidence.LOW, Confidence.LOW,
                                              duplicate, Confidence.LOW);

        String reason = "identity resolved by " + verdict.model() + " prompt v"
            + verdict.promptVersion() + ": "
            + (verdict.oneSubject() ? "one person" : "MORE THAN ONE PERSON in the sightings")
            + ", identity " + identity.wireName()
            + (firstNamed == null ? "" : ", called the same person as live manager " + firstNamed)
            + (unclear.isEmpty() ? "" : ", unclear against " + unclear)
            + ". " + verdict.reason();

        final boolean ambiguous = !verdict.oneSubject();
        final Long named = firstNamed;

        return pool.withTransaction(conn -> candidates.update(conn, id, revision, null,
                    toStore.toJson(),
                    /*
                      AMBIGUOUS GOES TO A PERSON. Everything else stays in the pipeline: the
                      verdict is an input, and the engine decides what it means on the next pass
                      against every precondition from scratch.
                    */
                    ambiguous ? CandidateState.NEEDS_ADMIN_REVIEW.wireName() : null,
                    fingerprint)
                .map(updated -> updated == null
                    ? Resolution.of(Disposition.FAILED,
                        "the candidate moved while the question was in flight, so the verdict is "
                      + "discarded rather than applied to a row it was not about")
                    : new Resolution(ambiguous ? Disposition.AMBIGUOUS : Disposition.RESOLVED,
                                     true, reason, named)));
    }

    /**
     * The live profiles the model is allowed to answer about, bounded.
     *
     * <p>Live managers only, never other candidates. Two id spaces in one answer is how a model
     * ends up naming a candidate id where a manager id was expected, and the thing the answer
     * gates - duplicate suspicion - is about published profiles.
     */
    private static List<AnthropicClient.ManagerProfile> offeredRows(
            CandidateDecisionEngine.Input input) {
        List<AnthropicClient.ManagerProfile> out = new ArrayList<>();
        if (input.liveMatches() == null) return out;
        int limit = DiscoveryFlags.maxCandidatesPerCall();
        for (Row m : input.liveMatches()) {
            if (out.size() >= limit) break;
            out.add(new AnthropicClient.ManagerProfile(
                m.getLong("id"), m.getString("name"), m.getString("company"),
                m.getString("title"), m.getString("country"), m.getString("state"),
                m.getString("city"),
                m.getInteger("reviews_count") == null ? 0 : m.getInteger("reviews_count")));
        }
        return out;
    }

    /**
     * What the visitors actually typed, bounded, and honest about what has expired.
     *
     * <p>The payload is kept for seven days. Past that the membership row survives and the strings
     * do not, so the sighting says which fields it bore and when, and the reconciled values below
     * carry what was learned from it. Printing nothing and letting the model infer that no
     * observation existed would be worse than saying the text is gone.
     */
    private static List<String> sightings(CandidateAssembly.Reconciled reconciled,
                                          List<Row> membership) {
        List<String> out = new ArrayList<>();
        int limit = DiscoveryFlags.maxObservationsPerCall();

        for (String field : ALL_FIELDS) {
            String value = reconciled.value(field);
            if (value == null || value.isBlank()) continue;
            int variants = reconciled.variants(field);
            out.add("reconciled " + field + ": \"" + value + "\""
                  + (variants > 1 ? " (" + variants + " different values were seen for this field)"
                                  : "")
                  + (reconciled.conflicted().contains(field) ? " CONFLICT" : ""));
        }

        int expired = 0;
        for (Row m : membership) {
            if (out.size() >= limit) break;
            JsonObject payload = m.getJsonObject("payload");
            if (payload == null) { expired++; continue; }
            StringBuilder line = new StringBuilder(m.getString("observed_kind")).append(": ");
            boolean any = false;
            for (String field : ALL_FIELDS) {
                String v = payload.getString(field);
                if (v == null || v.isBlank()) continue;
                if (any) line.append(", ");
                line.append(field).append("=\"").append(v).append('"');
                any = true;
            }
            if (any) out.add(line.toString());
        }
        if (expired > 0) {
            out.add(expired + " earlier sighting(s) are past the seven-day payload window, so what "
                  + "was typed in them is gone. The reconciled values above are what they taught.");
        }
        return out;
    }

    /** {@code distinct_sessions} is NOT NULL in the schema, but a null reads as one sitting. */
    private static int sessionsOf(Row candidate) {
        Integer sessions = candidate.getInteger("distinct_sessions");
        return sessions == null ? 1 : sessions;
    }

    private static String locationOf(CandidateAssembly.Reconciled reconciled) {
        StringBuilder b = new StringBuilder();
        for (String field : new String[] { F_STATE, F_COUNTRY }) {
            String v = reconciled.value(field);
            if (v == null || v.isBlank()) continue;
            if (b.length() > 0) b.append(", ");
            b.append(v);
        }
        return b.length() == 0 ? "not stated" : b.toString();
    }

    /**
     * The ids of the live rows this candidate is being compared against, for the cache key.
     *
     * <p>Taken from {@code liveMatches} rather than from {@code offeredRows}, so that the decision
     * site can compute the identical value without reproducing the offer's own truncation. Erring
     * towards invalidating a stored answer is the safe direction: the cost is one re-ask.
     */
    static java.util.List<Long> liveMatchIds(java.util.List<Row> liveMatches) {
        java.util.List<Long> out = new java.util.ArrayList<>();
        if (liveMatches == null) return out;
        for (Row m : liveMatches) {
            Long id = m.getLong("id");
            if (id != null) out.add(id);
        }
        return out;
    }
}
