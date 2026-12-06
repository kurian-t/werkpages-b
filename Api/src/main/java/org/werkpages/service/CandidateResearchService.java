package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;

import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.repository.CandidateEvidenceRepository;

import java.util.List;

import static org.werkpages.service.DiscoveryTypes.*;

/**
 * Stage 7: whether a claim is supported, with a URL. <b>Metered.</b>
 *
 * <h2>It reuses {@code reviewManager} rather than adding a second prompt</h2>
 *
 * <p>{@code AnthropicClient.reviewManager} already asks exactly this question - does anything
 * public support this person, at this employer, with this title - already runs the search tool with
 * {@code blocked_domains} applied in the request, already returns a corroboration level as its own
 * field, and already returns the pages it looked at. Writing a second prompt for the same question
 * would mean two prompt versions to keep in step and two sets of evidence whose shapes could drift.
 *
 * <p>What this class adds is everything around the call: the cache that stops it being made, the
 * budget that bounds it, and the validation that decides whether its answer may be relied on.
 *
 * <h2>The cache is the saving, and the absence is most of the cache</h2>
 *
 * <p>The overwhelming majority of the 1,098 verdicts bought on 2026-12-02 said, in effect, "nothing
 * public supports this". Nothing recorded that, so every pass re-paid to rediscover the same
 * absence. Here a cached {@code nothing_found} inside its 30-day window means <b>no call at all</b>,
 * and the candidate stays {@code awaiting_evidence} rather than being escalated for a search that
 * was already tried.
 *
 * <h2>A provider error is not an absence</h2>
 *
 * <p>It populates no cache entry and does not count against the claim. Caching a failure as a
 * finding would turn one outage into thirty days of established negatives, which is the kind of
 * mistake that is invisible precisely because it looks like the system working.
 */
public class CandidateResearchService {

    /**
     * The input bound that makes the reservation bounded.
     *
     * <p>One claim, one small profile. Measured: the review prompt runs at about 1,800 input
     * tokens, so 4,000 is a generous ceiling and the reservation is computed from it rather than
     * from what any particular call happens to use.
     */
    private static final int MAX_INPUT_TOKENS  = 4000;
    private static final int MAX_OUTPUT_TOKENS = 2048;
    private static final int MAX_SEARCHES      = 2;

    private final AnthropicClient anthropic;
    private final CandidateEvidenceRepository evidenceRepo;
    private final AiBudgetRepository budget;
    private final SourcePassageVerifier verifier;

    public CandidateResearchService(AnthropicClient anthropic,
                                    CandidateEvidenceRepository evidenceRepo,
                                    AiBudgetRepository budget,
                                    SourcePassageVerifier verifier) {
        this.anthropic = anthropic;
        this.evidenceRepo = evidenceRepo;
        this.budget = budget;
        this.verifier = verifier;
    }

    /** What a research attempt did, for the orchestrator's log and the metrics. */
    public enum Disposition {
        /** A fresh cached answer existed. No call, no spend. */
        SERVED_FROM_CACHE,
        /** A call was made and a finding recorded. */
        RESEARCHED,
        /** The day's budget is spent. The candidate waits rather than failing. */
        BUDGET_EXHAUSTED,
        /** Another worker holds this exact claim. */
        ALREADY_IN_FLIGHT,
        /** Switched off by configuration, at boot. */
        DISABLED,
        /**
         * An operator switched AI processing off while the platform was running.
         *
         * <p>Distinct from DISABLED, which is a deployment state, and from ALREADY_IN_FLIGHT,
         * which this used to be reported as: the operation has not been attempted, nothing holds
         * it, and it runs when the switch goes back on.
         */
        PAUSED_BY_ADMIN,
        /** The call failed. Nothing cached, nothing counted against the claim. */
        FAILED
    }

    /**
     * Researches the {@code person_at_company} claim for a candidate, unless it already has an
     * answer.
     *
     * <p>Only that one claim is researched, deliberately. {@code company_exists} is answered for
     * free by whether the employer resolved to a {@code companies} row, and
     * {@code title_at_company} is carried by the same search as the person - splitting it into a
     * second call would double the spend to subdivide one answer.
     */
    public Future<Disposition> researchPersonAtCompany(CandidateAssembly.Reconciled reconciled) {
        if (!DiscoveryFlags.researchEnabled()) {
            return Future.succeededFuture(Disposition.DISABLED);
        }
        String name    = reconciled.normalized(F_NAME);
        String company = reconciled.normalized(F_COMPANY);
        if (name.isEmpty() || company.isEmpty()) {
            return Future.succeededFuture(Disposition.SERVED_FROM_CACHE);
        }

        String claimKind = CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY;
        String claimKey  = personAtCompanyKey(name, company);

        return evidenceRepo.hasFreshAnswer(claimKind, claimKey).compose(cached -> {
            if (cached) return Future.succeededFuture(Disposition.SERVED_FROM_CACHE);

            String fingerprint = CandidateAssembly.researchFingerprint(
                claimKind, claimKey, AnthropicClient.reviewModel(),
                AnthropicClient.REVIEW_PROMPT_VERSION);

            int reserved = MeteredCall.boundedCents(MAX_INPUT_TOKENS, MAX_OUTPUT_TOKENS, MAX_SEARCHES);

            AnthropicClient.ManagerProfile subject = new AnthropicClient.ManagerProfile(
                0L, reconciled.value(F_NAME), reconciled.value(F_COMPANY),
                reconciled.value(F_TITLE), reconciled.value(F_COUNTRY),
                reconciled.value(F_STATE), null, 0);

            return MeteredCall.<AnthropicClient.AutoReviewVerdict>run(
                    budget, AiBudgetRepository.WS_RESEARCH,
                    DiscoveryFlags.researchDailyCapCents(), reserved, fingerprint,
                    AiBudgetRepository.OP_RESEARCH,
                    () -> anthropic.reviewManager(subject, List.of()),
                    verdict -> MeteredCall.actualCents(verdict.inputTokens(),
                                                       verdict.outputTokens(), MAX_SEARCHES))
                .compose(result -> {
                    if (!result.called()) {
                        return Future.succeededFuture(
                            MeteredCall.REFUSED_BUDGET.equals(result.refusal())
                                ? Disposition.BUDGET_EXHAUSTED
                                : MeteredCall.REFUSED_PAUSED.equals(result.refusal())
                                    ? Disposition.PAUSED_BY_ADMIN
                                    : Disposition.ALREADY_IN_FLIGHT);
                    }
                    return recordFindings(claimKind, claimKey, reconciled, result.value())
                        .map(done -> Disposition.RESEARCHED);
                })
                /*
                  THE CALL FAILED AND NOTHING IS CACHED. The budget has already been settled by
                  MeteredCall according to whether the request was dispatched, so the money is
                  accounted for; what must not happen is an absence being written, because that
                  would make one outage look like thirty days of established negatives.
                */
                .recover(failure -> {
                    System.err.println("claim research failed for " + claimKey + ": "
                                     + failure.getMessage());
                    return Future.succeededFuture(Disposition.FAILED);
                });
        });
    }

    /**
     * Turns one verdict into evidence rows.
     *
     * <p>The verdict's own {@code verdict} and {@code confidence} are deliberately NOT recorded
     * here. They are a prior, not a finding: this stage asks what the world says, and stage 8
     * decides what to do about it. Writing a conclusion into the evidence table would let a model's
     * opinion reach a publication gate without passing through the policy that is supposed to
     * govern it.
     */
    private Future<Void> recordFindings(String claimKind, String claimKey,
                                        CandidateAssembly.Reconciled reconciled,
                                        AnthropicClient.AutoReviewVerdict verdict) {
        String corroboration = verdict.corroborationLevel();
        String model = verdict.model();
        int promptVersion = verdict.promptVersion();

        if (corroboration == null || "none".equals(corroboration)) {
            // THE ABSENCE, which is the most valuable row in the table.
            return evidenceRepo.record(null, claimKind, claimKey,
                    CandidateEvidenceRepository.OUTCOME_NOTHING_FOUND, null,
                    "searched and found nothing relevant: "
                  + truncate(verdict.reason(), 1500),
                    model, promptVersion, CandidateEvidenceRepository.SOURCE_RESEARCH)
                .mapEmpty();
        }

        String url = firstUsableUrl(verdict);
        if (url == null) {
            /*
              A CORROBORATION LEVEL WITH NO PAGE BEHIND IT IS AN OPINION.

              Recorded as an absence, and that is the one place where an unbacked claim legitimately
              becomes one: the model ran its searches, reported a level and could name no page, so
              what it has told us is that its searches turned up nothing citable. That is a finding
              about the search, not an unexamined assertion, which is what separates it from the
              imported verdicts that become 'unverified'.
            */
            return evidenceRepo.record(null, claimKind, claimKey,
                    CandidateEvidenceRepository.OUTCOME_NOTHING_FOUND, null,
                    "reported " + corroboration + " with no page named, which is an opinion rather "
                  + "than a finding, so it is recorded as nothing found: "
                  + truncate(verdict.reason(), 1200),
                    model, promptVersion, CandidateEvidenceRepository.SOURCE_RESEARCH)
                .mapEmpty();
        }

        /*
          THE PAGE IS FETCHED AND THE PASSAGE COMES OUT OF IT.

          Everything above this line is the model's account of what it found. What gets stored as
          support is a passage retrieved from the page itself, naming this person beside this
          employer. If the page cannot be fetched, or does not name them, or names them nowhere
          near the employer, the row is 'unverified': it establishes nothing, it cannot publish
          anything, and - the part that matters - it does not suppress the next attempt, because
          unverified rows are excluded from the negative cache.
        */
        String person   = reconciled.value(F_NAME);
        String employer = reconciled.value(F_COMPANY);
        final String evidenceUrl = url;

        return verifier.verify(evidenceUrl, person, employer).compose(passage -> {
            if (passage.verified()) {
                return evidenceRepo.record(null, claimKind, claimKey,
                        CandidateEvidenceRepository.OUTCOME_SUPPORTS, evidenceUrl,
                        withSubject(passage.passage(), person), model, promptVersion,
                        CandidateEvidenceRepository.SOURCE_RESEARCH,
                        true, passage.how(), passage.httpStatus())
                    /*
                      AND THE TITLE IT FOUND, WHICH THIS THREW AWAY.

                      AutoReviewVerdict carries a corrections object and recordFindings read only
                      the corroboration level, the reason and the first URL from it. So research
                      established that somebody works somewhere and discarded WHAT THEY DO - and a
                      title is a publication precondition, which is why a four-field search could
                      never complete however good the sources were. The correction machinery that
                      would have applied it was written, unit-tested and reached by nothing in
                      production.

                      Recorded as its own title_at_company claim rather than parsed back out of
                      the person row's prose later: the claim key carries the title by
                      construction, so the value is structured and exact.

                      THE SAME PASSAGE HAS TO SPELL IT. One fetch, two rows, and the title row is
                      written only when the text retrieved from the page actually contains the
                      title - the model's account of the page is not evidence about the page. A
                      title it asserted and the page does not spell is simply not recorded, which
                      leaves the claim open for a better-sourced pass rather than caching a
                      negative.
                    */
                    .compose(done -> recordResearchedTitle(reconciled, verdict, passage,
                                                           evidenceUrl, model, promptVersion))
                    .mapEmpty();
            }
            return evidenceRepo.record(null, claimKind, claimKey,
                    CandidateEvidenceRepository.OUTCOME_UNVERIFIED, evidenceUrl,
                    "the model reported " + corroboration + " citing this page, and the page "
                  + describe(passage.how()) + ". Its account, kept so a person can judge it: "
                  + truncate(verdict.reason(), 1200),
                    model, promptVersion, CandidateEvidenceRepository.SOURCE_RESEARCH,
                    false, passage.how(), passage.httpStatus())
                .mapEmpty();
        });
    }

    /**
     * The title research proposed, stored as its own claim when the retrieved passage spells it.
     *
     * <p>Nothing is recorded when the verdict proposed no title, when the page's text does not
     * contain it, or when it is the title the candidate already carries. The last of those is not
     * a finding: re-recording what we already knew would make an unchanged value look corroborated
     * by a fresh source every time research ran.
     *
     * @return a future that completes whether or not a row was written
     */
    private Future<Void> recordResearchedTitle(CandidateAssembly.Reconciled reconciled,
                                               AnthropicClient.AutoReviewVerdict verdict,
                                               SourcePassageVerifier.Passage passage,
                                               String url, String model, int promptVersion) {
        JsonObject corrections = verdict.corrections();
        String researched = proposedValue(corrections, F_TITLE);
        if (researched == null || researched.isBlank()) return Future.succeededFuture();

        String normalised = normalize(researched);
        if (normalised.isEmpty()) return Future.succeededFuture();
        if (normalised.equals(reconciled.normalized(F_TITLE))) return Future.succeededFuture();

        // THE PAGE, NOT THE ACCOUNT OF IT.
        String retrieved = passage.passage();
        if (retrieved == null || !normalize(retrieved).contains(normalised)) {
            return Future.succeededFuture();
        }

        String titleKey = titleAtCompanyKey(reconciled.normalized(F_NAME),
                                            reconciled.normalized(F_COMPANY), normalised);
        return evidenceRepo.record(null, CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY,
                titleKey, CandidateEvidenceRepository.OUTCOME_SUPPORTS, url,
                withSubject(retrieved, reconciled.value(F_NAME)), model, promptVersion,
                CandidateEvidenceRepository.SOURCE_RESEARCH,
                true, passage.how(), passage.httpStatus())
            .mapEmpty();
    }

    /** Plain English for the stored reason, so an operator is not reading a vocabulary constant. */
    private static String describe(String how) {
        return switch (how) {
            case SourcePassageVerifier.SUBJECT_ABSENT      -> "does not name them";
            case SourcePassageVerifier.RELATIONSHIP_ABSENT ->
                "names them, but nowhere near the employer, which establishes no relationship "
              + "between the two";
            case SourcePassageVerifier.FETCH_FAILED        -> "could not be retrieved";
            case SourcePassageVerifier.BLOCKED_HOST        ->
                "is on the list of sources this product may not read";
            case SourcePassageVerifier.REFUSED_ADDRESS     ->
                "does not resolve to a public address";
            case SourcePassageVerifier.NOT_ATTEMPTED       -> "was not fetched";
            default                                        -> "could not be confirmed";
        };
    }

    /**
     * The retrieved passage, with the subject prefixed when the window happens not to spell it.
     *
     * <p>The passage is cut around the first occurrence of the name, so it normally contains it;
     * the exception is a name split by markup that {@code stripMarkup} rejoined differently from
     * the way it was typed. {@code evidenceSupportsClaim} checks the excerpt names the subject,
     * and a verified passage failing that check for a whitespace reason would be thrown away.
     */
    private static String withSubject(String passage, String person) {
        String text = passage == null ? "" : passage;
        if (person != null && !person.isBlank()
            && !normalize(text).contains(normalize(person))) {
            return person + ": " + text;
        }
        return text;
    }

    /**
     * The first page whose host this product is permitted to rely on.
     *
     * <p>Checked again here even though {@code blocked_domains} was applied in the request. The
     * list can gain a host between a search and a later read, and an imported verdict may name a
     * page from before a host was added - so a page the tool was forbidden to read must not become
     * admissible by arriving through another route.
     */
    private static String firstUsableUrl(AnthropicClient.AutoReviewVerdict verdict) {
        JsonObject evidence = verdict.evidence();
        if (evidence == null) return null;
        JsonArray pages = evidence.getJsonArray("pages");
        if (pages == null) return null;
        for (Object o : pages) {
            String url = o instanceof JsonObject page ? page.getString("url")
                       : o instanceof String s ? s : null;
            if (url != null && !url.isBlank() && !AnthropicClient.isBlockedSource(url)) return url;
        }
        return null;
    }

    /**
     * The quoted text a human reads to accept or reject the finding.
     *
     * <p>Required and non-empty for a positive finding: "I read a page that supports it" with
     * nothing quoted is not evidence. The subject is appended when the reason does not already
     * contain it, so {@code evidenceSupportsClaim}'s subject check has something to find - an
     * excerpt that does not mention the person is not evidence about the person, and an article
     * mentioning a company, a person and a job title establishes none of the three relationships
     * between them.
     */
    private static String excerptFor(AnthropicClient.AutoReviewVerdict verdict,
                                     CandidateAssembly.Reconciled reconciled) {
        String reason = truncate(verdict.reason(), 1500);
        String name = reconciled.value(F_NAME);
        if (name != null && !name.isBlank() && !normalize(reason).contains(normalize(name))) {
            reason = name + ": " + reason;
        }
        return reason;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * Imports the usable half of the verdicts already paid for, once, at startup.
     *
     * <p>The difference between starting the pipeline with a cold cache and a warm one. Roughly 950
     * of the 1,098 verdicts were absences, and they decay from when they were actually learned
     * rather than from when they were imported - which is why the import carries the original
     * {@code created_at} rather than defaulting it.
     */
    public Future<Integer> importPurchasedVerdicts() {
        return evidenceRepo.importPurchasedVerdicts(5000);
    }
}
