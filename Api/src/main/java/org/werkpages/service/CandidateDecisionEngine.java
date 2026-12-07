package org.werkpages.service;

import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.werkpages.repository.CandidateDecisionRepository;
import org.werkpages.repository.CandidateEvidenceRepository;

import static org.werkpages.service.DiscoveryTypes.*;

/**
 * Stage 8: the outcome, from policy. <b>Code, not the model.</b>
 *
 * <p>Stages 6 and 7 produce findings. This applies policy to them. That boundary is the whole safety
 * argument of the design: <i>a confidence is an opinion and a publication is an act</i>, and the
 * rules governing the act are greppable, versioned, and testable without spending anything.
 *
 * <p>Everything in this class is a pure function over stored values. It takes no database and makes
 * no calls, so every policy in it can be exercised over a table of inputs in a unit test, and
 * changing the publication policy re-runs free code over every candidate and pays for no research.
 *
 * <h2>The six outcomes</h2>
 *
 * <table>
 *   <tr><td><b>publish</b></td><td>every precondition of the active policy holds</td></tr>
 *   <tr><td><b>associate</b></td><td>exactly one live manager matches, unambiguously</td></tr>
 *   <tr><td><b>correct</b></td><td>a field change backed by evidence. Does NOT publish</td></tr>
 *   <tr><td><b>dismiss</b></td><td>established, never inferred</td></tr>
 *   <tr><td><b>defer</b></td><td>not enough information, nothing suspicious</td></tr>
 *   <tr><td><b>escalate</b></td><td>anything else. A handover to a person</td></tr>
 * </table>
 */
public final class CandidateDecisionEngine {

    /**
     * What the engine decided, and why.
     *
     * @param action      one of {@code CandidateDecisionRepository.ACTION_*}
     * @param reason      prose, required, and the thing that survives erasure
     * @param nextState   the state to move to, or null when the action implies it
     * @param associateTo the live manager to associate with, for {@code associate}
     * @param evidenceIds the evidence the decision rested on
     * @param shadow      true when this is an evaluation of an inactive policy and NOT an act
     */
    public record Outcome(String action, String reason, DiscoveryTypes.CandidateState nextState,
                          Long associateTo, List<Long> evidenceIds, boolean shadow,
                          JsonObject correctedFields) {

        public Outcome(String action, String reason, DiscoveryTypes.CandidateState nextState,
                       Long associateTo, List<Long> evidenceIds, boolean shadow) {
            this(action, reason, nextState, associateTo, evidenceIds, shadow, null);
        }

        public boolean isPublish()   { return CandidateDecisionRepository.ACTION_PUBLISH.equals(action); }
        public boolean isAssociate() { return CandidateDecisionRepository.ACTION_ASSOCIATE.equals(action); }
        public boolean isEscalate()  { return CandidateDecisionRepository.ACTION_ESCALATE.equals(action); }

        Outcome asShadow() {
            return new Outcome(action, reason, nextState, associateTo, evidenceIds, true,
                               correctedFields);
        }
    }

    /**
     * Everything stage 8 reads. Assembled by the caller so the engine itself touches no database.
     *
     * @param liveMatches   live managers retrieved as possible duplicates. A SET, for a decision
     * @param evidence      every fresh evidence row for this candidate's claims
     * @param gateRefusal   non-null when a hard gate refused the candidate
     * @param companyResolved whether the employer resolves to a real {@code companies} row
     */
    public record Input(Row candidate, CandidateAssembly.Reconciled reconciled,
                        Confidences confidences, List<Row> liveMatches, List<Row> evidence,
                        DiscoveryGate.Refusal gateRefusal, boolean companyResolved,
                        boolean junkVerdict, JsonObject proposedCorrections,
                        /*
                          WHETHER THE STORED IDENTITY RESOLUTION ANSWERS THIS CANDIDATE AS IT IS
                          NOW, which is not the same as one having been stored at all.

                          resolution_fingerprint covers the model, the prompt version, the sorted
                          observation ids AND the normalised field values, so appending an
                          observation or editing a value makes the stored answer an answer to a
                          different question. The resolver itself compares the two and re-asks on a
                          mismatch, but only when it runs: with no key, no budget, or a call
                          already in flight, a stale verdict would otherwise still be read as a
                          resolved identity.

                          Computed by the caller, which already holds the membership rows, so it
                          costs no extra query. False whenever nothing is stored.
                        */
                        boolean identityResolutionIsCurrent) {

        /** Without the resolution currency, which only the publication gate reads. */
        public Input(Row candidate, CandidateAssembly.Reconciled reconciled,
                     Confidences confidences, List<Row> liveMatches, List<Row> evidence,
                     DiscoveryGate.Refusal gateRefusal, boolean companyResolved,
                     boolean junkVerdict, JsonObject proposedCorrections) {
            this(candidate, reconciled, confidences, liveMatches, evidence, gateRefusal,
                 companyResolved, junkVerdict, proposedCorrections, false);
        }

        /** Without proposed corrections, which is the ordinary case. */
        public Input(Row candidate, CandidateAssembly.Reconciled reconciled,
                     Confidences confidences, List<Row> liveMatches, List<Row> evidence,
                     DiscoveryGate.Refusal gateRefusal, boolean companyResolved,
                     boolean junkVerdict) {
            this(candidate, reconciled, confidences, liveMatches, evidence, gateRefusal,
                 companyResolved, junkVerdict, null, false);
        }
    }

    private CandidateDecisionEngine() {}

    /**
     * The decision, under the active policy.
     *
     * <p>Order matters and is not arbitrary. The refusals that cost nothing and can never be
     * overturned by evidence come first, so a gated candidate is never researched; then dismissal,
     * which closes the candidate; then association, which closes it against something that already
     * exists; then publication; then the two non-terminal outcomes.
     */
    public static Outcome decide(Input input, PublicationPolicy policy) {
        // ── 1. hard gates ───────────────────────────────────────────────────
        if (input.gateRefusal() != null) {
            return new Outcome(CandidateDecisionRepository.ACTION_DISMISS,
                "gate " + input.gateRefusal().reason() + ": " + input.gateRefusal().detail(),
                CandidateState.DISMISSED, null, List.of(), false);
        }

        // ── 2. dismissal, on established grounds only ───────────────────────
        //
        // An earlier design dismissed on "intent low: superseded within the session and never
        // returned to". That is not established: somebody may search a real manager, find nothing,
        // and move on. Not returning is not evidence of a typing artifact.
        if (input.junkVerdict()) {
            return new Outcome(CandidateDecisionRepository.ACTION_DISMISS,
                "judged junk at high confidence: keyboard noise, a joke name or a slur",
                CandidateState.DISMISSED, null, List.of(), false);
        }
        if (input.reconciled().selectedManagerId() != null) {
            // THE SELECTION RESOLVES ONE SUBJECT, NOT THE SESSION. It reached this candidate only
            // because the observation carrying it belongs to this subject's own search attempt.
            // A visitor who searched A, then B, then found C told us about three managers and
            // resolved one; every other candidate in that session is untouched.
            return new Outcome(CandidateDecisionRepository.ACTION_DISMISS,
                "resolved by selection: the searcher found manager "
              + input.reconciled().selectedManagerId() + " on this search attempt, so this "
              + "subject is answered. Other subjects in the same session are untouched",
                CandidateState.DISMISSED, null, List.of(), false);
        }

        // ── 3. a conflict is a handover, before anything is spent on it ─────
        if (input.reconciled().hasConflict()) {
            return new Outcome(CandidateDecisionRepository.ACTION_ESCALATE,
                "materially conflicting values for " + input.reconciled().conflicted()
              + ": these are not variants of one another, so a person decides which is right",
                CandidateState.NEEDS_ADMIN_REVIEW, null, List.of(), false);
        }

        // ── 4. contradicted by evidence blocks everything downstream ────────
        List<Long> contradictions = evidenceIdsWithOutcome(
            input.evidence(), CandidateEvidenceRepository.OUTCOME_CONTRADICTS);
        if (!contradictions.isEmpty()) {
            // Evidence that argues against a claim has to be able to stop a publication, or
            // storing it is theatre. An earlier design recorded contradictions and never read them.
            return new Outcome(CandidateDecisionRepository.ACTION_ESCALATE,
                "evidence contradicts a claim about this person, so automatic publication is "
              + "blocked until somebody resolves it",
                CandidateState.NEEDS_ADMIN_REVIEW, null, contradictions, false);
        }

        // ── 4b. a correction code can verify ───────────────────────────────
        //
        // BEFORE association and publication, because a correction changes the inputs both of
        // those read, and after the conflict and contradiction checks, because a candidate a person
        // already has to look at should not be edited underneath them first.
        Outcome correction = considerCorrection(input);
        if (correction != null) return correction;

        // ── 5. association: exactly one, unambiguously ───────────────────────
        Outcome association = considerAssociation(input);
        if (association != null) return association;

        // ── 6. publication, under whichever policy is active ────────────────
        Outcome publication = considerPublication(input, policy);
        if (publication != null) return publication;

        // ── 7. defer or escalate ────────────────────────────────────────────
        //
        // An explicit submitted search that found nothing is a REAL LEAD and is never dismissed,
        // however long it sits. It defers, so new observations and an expiring evidence window can
        // still move it.
        return new Outcome(CandidateDecisionRepository.ACTION_DEFER,
            input.reconciled().explicitSearch()
                ? "a submitted search found nobody and nothing published supports it yet. A real "
                + "lead, so it waits for evidence rather than being dismissed"
                : "not enough information to resolve, and nothing suspicious",
            CandidateState.AWAITING_EVIDENCE, null, List.of(), false);
    }

    /**
     * Also evaluates the inactive C+ policy and records what it WOULD have done.
     *
     * <p>Free: deterministic code over findings already paid for. The result is marked
     * {@code shadow} and can never be applied, which is what makes it safe to run from the first
     * deployment while activation waits on the privacy and publication approval.
     *
     * @return the shadow outcome, or null when there is nothing to shadow
     */
    public static Outcome shadowDecide(Input input) {
        if (!PublicationPolicy.evaluateCPlusInShadow()) return null;
        Outcome under = decide(input, PublicationPolicy.C_PLUS);
        // Only a publication is interesting in shadow. The other outcomes do not differ by policy,
        // so recording them would fill the audit with rows that say nothing.
        return under.isPublish() ? under.asShadow() : null;
    }

    // ── corrections ──────────────────────────────────────────────────────────

    /**
     * A correction the engine may apply on its own, or null.
     *
     * <p>Only the half code can CHECK. The distinction is not whether a model can be trusted with
     * a change, it is whether anything can verify it afterwards:
     *
     * <ul>
     *   <li><b>cosmetic</b> - the same string in different case or spacing, verified by normalising
     *       both sides and comparing. Nothing can be smuggled in, because no information is added,
     *       and the product is better at "McDonald", "O'Brien" and "van der Berg" than a casing rule
     *       would be. {@code house_job_title} already does exactly this for titles on write;</li>
     *   <li><b>substantive</b> - anything else. "Jon" to "John" adds information that was not in the
     *       observation and must come from a person, or from evidence that names its page.</li>
     * </ul>
     *
     * <p><b>A correction never publishes.</b> An earlier draft listed the outcome as "applies, then
     * publishes", which lets a spelling fix authorise the publication of somebody's employment -
     * two decisions wearing one name. The sequence is: apply the change, bump the revision,
     * re-evaluate against EVERY publication precondition, and publish only if all of them now pass.
     * That re-evaluation happens on the next pass because the revision changed, so this returns the
     * correction and nothing else.
     *
     * <p>Where the proposed value is substantive it escalates with the suggestion named, so a person
     * sees what was proposed rather than the pipeline either applying it or discarding it.
     */
    /**
     * The fields an automatic correction may ever touch.
     *
     * <p>{@code name} and {@code company} are absent and that is the point. Changing a name
     * automatically is reassigning an identity, and changing an employer automatically is
     * substituting a different employment; both are escalated however good the evidence looks,
     * because the thing being corrected would no longer be the thing that was observed.
     */
    private static final Set<String> CORRECTABLE = Set.of(F_TITLE, F_COUNTRY, F_STATE);

    private static Outcome considerCorrection(Input input) {
        JsonObject proposed = input.proposedCorrections();
        if (proposed == null || proposed.isEmpty()) return null;

        List<String> cosmetic    = new ArrayList<>();
        List<String> evidenced   = new ArrayList<>();
        List<Long>   citations   = new ArrayList<>();
        List<String> substantive = new ArrayList<>();

        for (String field : proposed.fieldNames()) {
            if (!ALL_FIELDS.contains(field)) continue;
            String to = proposed.getString(field);
            String from = input.reconciled().value(field);
            if (to == null || to.isBlank()) continue;

            /*
              AN ABSENT VALUE IS FILLED IN, NOT CORRECTED, and this read `from == null` and
              skipped.

              That is why a four-field search could never finish. /find asks for a title and does
              not require one, so the ordinary search submits none; research then establishes it;
              and this loop dropped the finding on the floor because there was nothing to correct.
              "No title" is a publication precondition, so the candidate sat for ever.

              Filling an absent field is not the act that this ladder exists to police. The danger
              it guards against is overwriting what somebody OBSERVED - turning a promotion into a
              spelling mistake, or substituting an employment. Nobody stated a title here: there is
              no historical value to rewrite and nothing for the new one to contradict.

              It is still evidence-backed and never cosmetic, because there is no second spelling
              of a value that was never given. With no backing it escalates like any other
              substantive proposal.
            */
            if (from == null || from.isBlank()) {
                if (!CORRECTABLE.contains(field)) { substantive.add(field); continue; }
                /*
                  IDENTITY FIRST, THEN WHAT THE EVIDENCE SUPPORTS. In that order, and the order is
                  the point.

                  Filling in a fact about "this person" presupposes knowing who this person is. A
                  candidate assembled by name-plus-employer may hold two namesakes, and applying
                  research about whichever one a source happens to describe would write that
                  person's job onto a record that is both of them. The passage is perfectly good
                  evidence about somebody; what is missing is which somebody.

                  So an unresolved or stale identity escalates the finding instead of applying it.
                  Nothing is lost: the proposal is recorded for a person to see, the evidence row
                  stays, and once the identity is resolved the next pass applies it.
                */
                if (!identityIsResolvedAndCurrent(input)) { substantive.add(field); continue; }
                Long backing = backingFor(input, field, null, to);
                if (backing != null) { evidenced.add(field); citations.add(backing); }
                else substantive.add(field);
                continue;
            }
            if (from.equals(to)) continue;

            if (correctionIsCosmetic(from, to)) { cosmetic.add(field); continue; }

            /*
              IDENTITY AND EMPLOYER ARE NEVER CORRECTED AUTOMATICALLY, whatever supports them.
              Checked before the evidence is looked at, so no amount of corroboration can reach
              this branch: a verified page naming a different person is evidence about a
              different person.
            */
            if (!CORRECTABLE.contains(field)) { substantive.add(field); continue; }

            Long citation = backingFor(input, field, from, to);
            if (citation != null) { evidenced.add(field); citations.add(citation); }
            else substantive.add(field);
        }

        if (!substantive.isEmpty()) {
            return new Outcome(CandidateDecisionRepository.ACTION_ESCALATE,
                "a substantive correction was proposed for " + substantive
              + ", which adds information that was not in any observation and that no retrieved "
              + "passage establishes. A person decides, and the proposal is recorded rather than "
              + "applied or discarded",
                CandidateState.NEEDS_ADMIN_REVIEW, null, List.of(), false);
        }
        if (cosmetic.isEmpty() && evidenced.isEmpty()) return null;

        JsonObject toApply = new JsonObject();
        for (String field : cosmetic)  toApply.put(field, proposed.getString(field));
        for (String field : evidenced) toApply.put(field, proposed.getString(field));

        StringBuilder why = new StringBuilder();
        if (!cosmetic.isEmpty()) {
            why.append("cosmetic correction to ").append(cosmetic)
               .append(": the same value in different case or spacing, verified by normalising "
                     + "both sides");
        }
        if (!evidenced.isEmpty()) {
            if (why.length() > 0) why.append("; ");
            why.append("evidence-backed change to ").append(evidenced)
               .append(": a passage retrieved from a permitted source names this person at this "
                     + "employer and spells the value. Where a value was already observed, the "
                     + "corrected title is additionally the same role as the observed one rather "
                     + "than a different job; where none was, it is established for the first "
                     + "time and there is no observed value for it to contradict");
        }
        why.append(". This does NOT publish - the revision changes and every publication "
                 + "precondition is re-evaluated from scratch on the next pass");

        return new Outcome(CandidateDecisionRepository.ACTION_CORRECT, why.toString(),
            CandidateState.AWAITING_EVIDENCE, null, citations, false, toApply);
    }

    /**
     * The evidence row that justifies correcting {@code field} from one value to another, or null.
     *
     * <p>Three conditions, every one of them checkable without trusting the model that proposed
     * the correction:
     *
     * <ol>
     *   <li>a row that passes {@link #evidenceSupportsClaim} for THIS candidate's own claim: a
     *       retrieved passage, from a permitted host, naming this person. A company-level finding
     *       cannot reach here, because {@code company_exists} is not one of the two claims asked
     *       about - evidence about an employer establishes no person's employment;</li>
     *   <li>the corrected value appears in that passage. Not in the model's account of it: in the
     *       text taken out of the page;</li>
     *   <li>for a title, {@link TitleEquivalence#sameRole} - the corrected title is the observed
     *       one described differently, not a different job. "Ops Director" to "Director of
     *       Operations" passes; "Analyst" to "Senior Analyst" does not, because rewriting that
     *       would turn a promotion into an error in the historical title.</li>
     * </ol>
     *
     * <p><b>Evidence is necessary and not sufficient, and the order of these checks says so.</b>
     * A retrieved source establishes what the source says. It does not establish that the existing
     * title was a MISTAKE rather than a different or an earlier job: a page naming somebody
     * Director of Sales Operations is entirely consistent with their having been Director of
     * Operations first, and the page cannot tell the two apart. So the title test runs whatever the
     * evidence says, and a title the source spells differently in substance is escalated however
     * good the page is.
     */
    /**
     * Whether something that could see the whole observation set has said who this candidate is,
     * and said it about the candidate as it stands now.
     *
     * <p>The same two facts the publication gate reads, in one place so the two cannot drift: a
     * stored {@code resolution_fingerprint}, written by {@code CandidateIdentityResolver.store}
     * and by nothing else, and the caller's comparison of it against the fingerprint of the
     * candidate's current inputs.
     */
    private static boolean identityIsResolvedAndCurrent(Input input) {
        if (input.candidate() == null) return false;
        return input.candidate().getString("resolution_fingerprint") != null
            && input.identityResolutionIsCurrent();
    }

    private static Long backingFor(Input input, String field, String from, String to) {
        if (input.evidence() == null || input.evidence().isEmpty()) return null;

        String name    = input.reconciled().normalized(F_NAME);
        String company = input.reconciled().normalized(F_COMPANY);
        if (name.isEmpty() || company.isEmpty()) return null;

        /*
          sameRole ONLY WHERE THERE IS AN OBSERVED TITLE TO DISAGREE WITH.

          The check exists so that a page naming somebody Director does not rewrite an observed
          Manager, because that turns a promotion into an error in the historical title. With no
          observed title there is no promotion to misread and nothing to preserve: the value is
          being established for the first time, from a passage that spells it.
        */
        boolean filling = from == null || from.isBlank();
        if (F_TITLE.equals(field) && !filling && !TitleEquivalence.sameRole(from, to)) return null;

        String personKey = personAtCompanyKey(name, company);
        /*
          KEYED ON THE PROPOSED TITLE WHEN FILLING ONE IN. Research records its finding as
          title_at_company for the title it FOUND, so keying this on the observed title - empty, in
          the case that matters - would look for a claim nobody ever recorded.
        */
        String titleKey  = titleAtCompanyKey(name, company,
                                             filling && F_TITLE.equals(field)
                                                 ? normalize(to)
                                                 : input.reconciled().normalized(F_TITLE));
        String subject   = input.reconciled().value(F_NAME);
        String wanted    = normalize(to);
        if (wanted.isEmpty()) return null;

        for (Row e : input.evidence()) {
            boolean usable =
                evidenceSupportsClaim(e, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                                      personKey, subject)
             || evidenceSupportsClaim(e, CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY,
                                      titleKey, subject);
            if (!usable) continue;
            String excerpt = e.getString("excerpt");
            if (excerpt != null && normalize(excerpt).contains(wanted)) return e.getLong("id");
        }
        return null;
    }

    // ── association ──────────────────────────────────────────────────────────

    /**
     * Association requires an unambiguous match, which "duplicate confidence high" is not.
     *
     * <p>An exact name and company match is a <b>strong</b> signal, not an identity guarantee: two
     * people of one name genuinely work at one large employer, and that gets likelier as the
     * directory grows internationally.
     *
     * <p>Why it matters more than tidiness: association closes a candidate against a live profile
     * that already carries ratings, so a wrong association attributes somebody's rating to the
     * wrong person.
     *
     * <p>And it is never a merge. {@code ManagerMergeService} is not called, because a candidate
     * holds no ratings and there is nothing to merge - invoking it would move rows under
     * {@code reviews_claim_is_the_managers}, which is DEFERRABLE INITIALLY IMMEDIATE, for an
     * operation that needed no writes to {@code managers} at all.
     */
    private static Outcome considerAssociation(Input input) {
        List<Row> matches = input.liveMatches();
        if (matches == null || matches.isEmpty()) return null;

        String nName    = input.reconciled().normalized(F_NAME);
        String nCompany = input.reconciled().normalized(F_COMPANY);

        List<Row> exact = new ArrayList<>();
        for (Row m : matches) {
            if (nName.equals(nz(m.getString("n_name")))
                && nCompany.equals(nz(m.getString("n_company")))) {
                exact.add(m);
            }
        }

        if (exact.size() > 1) {
            StringBuilder ids = new StringBuilder();
            for (Row m : exact) ids.append(m.getLong("id")).append(' ');
            return new Outcome(CandidateDecisionRepository.ACTION_ESCALATE,
                "more than one live manager of this name at this employer (" + ids.toString().trim()
              + "): two matches is an ambiguity, not a duplicate, and a wrong association would "
              + "attribute somebody's rating to the wrong person",
                CandidateState.NEEDS_ADMIN_REVIEW, null, List.of(), false);
        }

        if (exact.size() == 1) {
            if (!DiscoveryFlags.automaticAssociationEnabled()) {
                return new Outcome(CandidateDecisionRepository.ACTION_ESCALATE,
                    "one live manager matches exactly, but automatic association is switched off",
                    CandidateState.NEEDS_ADMIN_REVIEW, null, List.of(), false);
            }
            Row only = exact.get(0);
            // A CONFLICTING EMPLOYMENT SIGNAL MEANS IT MAY BE SOMEBODY ELSE. A different title at
            // the same employer is exactly how two people of one name present.
            String theirTitle = normalize(only.getString("title"));
            String ourTitle   = input.reconciled().normalized(F_TITLE);
            boolean titlesDisagree = !ourTitle.isEmpty() && !theirTitle.isEmpty()
                && !ourTitle.equals(theirTitle)
                && !ourTitle.startsWith(theirTitle) && !theirTitle.startsWith(ourTitle);
            if (titlesDisagree) {
                return new Outcome(CandidateDecisionRepository.ACTION_ESCALATE,
                    "one live manager matches on name and employer but holds a different title ("
                  + only.getString("title") + " against " + input.reconciled().value(F_TITLE)
                  + "), which is how two people of one name present. A person decides",
                    CandidateState.NEEDS_ADMIN_REVIEW, null, List.of(), false);
            }
            return new Outcome(CandidateDecisionRepository.ACTION_ASSOCIATE,
                "exactly one live manager matches this name at this employer with no conflicting "
              + "signal, so this candidate is about an existing profile. Associated, NOT merged: a "
              + "candidate holds no ratings, so there is nothing to merge",
                CandidateState.RESOLVED_AGAINST_EXISTING, only.getLong("id"), List.of(), false);
        }

        // Near matches that are not exact. Retrieved for consideration and nothing more, which is
        // the point of stage 4 being generous: a near match is a reason to look, never a decision.
        return null;
    }

    // ── publication ──────────────────────────────────────────────────────────

    private static Outcome considerPublication(Input input, PublicationPolicy policy) {
        if (policy == PublicationPolicy.MANUAL_ONLY) return null;
        if (!DiscoveryFlags.automaticPublicationEnabled()) return null;

        List<String> unmet = new ArrayList<>();
        /*
          VALIDATED, NOT COUNTED. An earlier version took every row whose outcome read 'supports'
          and treated the count as corroboration, which left evidenceSupportsClaim written,
          unit-tested and never called by the thing that decides.

          Two ways that mattered. A row whose claim_key names a DIFFERENT person would have
          corroborated this one, because nothing compared the key to the candidate. And the
          imported 2026-12-02 verdicts - about 950 of them - carry a model's prose as their excerpt
          and a URL taken from its first search result, so they would have passed as independent
          corroboration without the excerpt ever being checked against the subject or the host
          against BLOCKED_SOURCES.
        */
        List<Long> supporting = validatedSupport(input);

        // ── preconditions every policy shares ───────────────────────────────

        /*
          WHICH MISSING FIELDS BLOCK, AND WHICH ONE DOES NOT.

          NAME, EMPLOYER AND COUNTRY BLOCK. Each is load-bearing for something other than
          presentation: the name is who the profile is about, the employer is what every rating is
          attributed through, and the country is what tells two namesakes apart and decides which
          jurisdiction's rules a record about a named person sits under. None of the three can be
          defaulted to anything true, and none may be filled in from a B2B snippet - a snippet may
          CONFIRM a supplied fact and never supply one. So a candidate missing any of them stays
          with an admin, however good its evidence is.

          COUNTRY WAS NOT CHECKED HERE AT ALL and now is. It is required to add a manager through
          every human path on the site, so a pipeline that could publish without one was holding
          itself to a lower standard than the add form it feeds.

          THE TITLE DOES NOT BLOCK. It used to, and that was the single commonest reason a
          genuine candidate sat in the queue: most people's job titles are not written down
          anywhere this product is allowed to read. "Manager" is true of every manager on the
          site by construction and is the least specific thing that can be said, so publishing
          with it costs nothing a title would have bought - while holding the profile costs the
          person who searched for them the profile entirely.

          It is STORED with title_is_fallback set (V133), because managers.title is NOT NULL and
          so the fallback cannot be left empty for a renderer to fill. Without that flag
          "Manager" the placeholder and "Manager" the statement are the same bytes, and the
          distinction has to survive: a snippet has nothing to confirm about a fallback, and a
          later correction to one is a FILL rather than a disagreement with a human.
        */
        if (blank(input.reconciled().value(F_NAME))) unmet.add("no name");
        if (blank(input.reconciled().value(F_COMPANY))) unmet.add("no employer");
        if (blank(input.reconciled().value(F_COUNTRY))) unmet.add("no country");

        // IDENTITY CONFIDENCE HIGH, and repetition is deliberately excluded from it.
        //
        // This is the sharpest correction the reviews produced. An earlier draft had repetition
        // across sessions raise identity confidence "legitimately", while publication required high
        // identity confidence - which leaves an indirect path: fabricate an identity, search it ten
        // times with fresh tokens, and the very confidence that gates publication rises. The
        // episode token is per-tab, so clearing sessionStorage is all that takes.
        //
        // So repetition feeds two things only: which spelling to prefer among variants, and how
        // urgently to research the candidate. The exclusion is a property of this engine, not an
        // instruction to a model, which is why it is enforced here and nowhere else.
        if (!input.confidences().identity().atLeastHigh()) {
            unmet.add("identity confidence is " + input.confidences().identity().wireName()
                    + ", not high");
        }
        /*
          AND IDENTITY MUST HAVE BEEN RESOLVED BY SOMETHING THAT COULD SEE THE WHOLE SET.

          A high identity confidence is not the same fact as a resolved identity, and this gate
          read the first as though it were the second.

          Candidates are grouped by normalised name plus normalised company, which is the right
          RETRIEVAL rule and settles nothing about how many people are in the group.
          DeterministicConfidence.identity then returns HIGH when no OTHER candidate looks
          ambiguous against this one - and its ambiguity scan skips a candidate whose name is
          EQUAL, because `otherName.equals(name)` continues. So for two namesakes at one employer,
          who are collapsed into this very candidate, the free stages can see nothing at all and
          HIGH is the answer they give. mergeWithResolver then returns that score untouched,
          because `resolver == null` whenever no metered resolution has run.

          Demonstrated end to end rather than reasoned about: two visitors searching two different
          Rohan Mehtas at Halverson Logistics, one verified `supports` row naming somebody of that
          name there, and the pipeline published ONE manager. Every rating either of them ever
          received would have landed on a profile that is both of them and neither.

          resolution_fingerprint is written by CandidateIdentityResolver.store and by nothing
          else, so its absence means nothing that could see the whole observation set has answered
          "is this one person". Name plus employer identifies a candidate for INVESTIGATION;
          publication needs an identity that was established.

          THREE DISTINCT FAILURES, AND EACH BLOCKS:

            - nothing resolved it. No fingerprint.
            - it was resolved, and the candidate has MOVED since. The fingerprint covers the
              observation ids and the normalised values, so a stale one is an answer about a
              different question. identityResolutionIsCurrent is that comparison.
            - it was resolved and the answer did not establish an identity. A failed call stores
              nothing, and an ambiguous one - more than one person in the sightings - stores
              identity LOW however certain the model was of its own answer, so the
              identity-confidence precondition above catches it. A PAID CALL IS NOT A RESOLUTION:
              what matters is the answer, not that money was spent.

          Reuse is unaffected. The resolver serves an unchanged question from cache without a call,
          so requiring a current resolution does not mean paying on every evaluation.

          This does not gate an ADMIN publish, which runs its own path: a person deciding IS the
          resolution.
        */
        String resolution = input.candidate() == null
            ? null : input.candidate().getString("resolution_fingerprint");
        if (resolution == null) {
            unmet.add("identity has not been resolved: a name and an employer matched by string "
                    + "equality is a candidate for investigation, not an established person");
        } else if (!input.identityResolutionIsCurrent()) {
            unmet.add("the identity resolution is stale: this candidate's observations or values "
                    + "changed after it, so the stored answer is about a different question");
        }
        if (input.confidences().duplicate().atLeastHigh()) {
            unmet.add("duplicate confidence is high: this may already be published");
        }
        if (!input.confidences().intent().atLeastHigh()) {
            unmet.add("intent confidence is " + input.confidences().intent().wireName()
                    + ": it is not established that somebody was genuinely looking this person up");
        }
        /*
          TITLE PLAUSIBILITY APPLIES TO A TITLE SOMEBODY STATED, and to nothing else.

          This asks whether the claimed job is a believable one for this kind of organisation - a
          "Chief Investment Officer" at a two-person cafe is the shape it catches. With NO title
          stated there is no claim to find implausible, and the question is vacuous.

          It nevertheless blocked, because an absent title scores LOW like any other unestablished
          field, and LOW is not HIGH. Combined with the removal of the "no title" precondition
          above, that left the fallback unreachable: the engine would stop blocking for want of a
          title and then block for want of confidence in the title it did not have. Caught by
          aMissingTitlePublishesWithTheMarkedFallback, which published nothing until this changed.

          So it is asked only of a stated title. The fallback is not a claim about the
          organisation, and holding it to a standard of plausibility would be assessing a word
          this product chose itself.
        */
        boolean titleWasStated = !blank(input.reconciled().value(F_TITLE));
        if (titleWasStated
            && !input.confidences().title().atLeastHigh()
            && policy != PublicationPolicy.PLAUSIBILITY) {
            unmet.add("the title is not plausible for this kind of organisation at high confidence");
        }

        // ── the policy's own requirement ────────────────────────────────────

        switch (policy) {
            case SOURCE_BACKED -> {
                if (supporting.isEmpty()) {
                    unmet.add("no independent corroboration, which this policy requires. Most "
                            + "ordinary managers appear in no press release or leadership page, and "
                            + "BLOCKED_SOURCES excludes the directories that would list them, so "
                            + "this is the accepted cost of the conservative policy");
                }
            }
            case C_PLUS -> {
                // THE EMPLOYER MUST BE A REAL COMPANY ROW, not a string somebody typed.
                if (!input.companyResolved()) {
                    unmet.add("the employer does not resolve to a companies row, so nothing "
                            + "establishes that it exists");
                }
                // ASSERTED TOGETHER IN ONE OBSERVATION.
                //
                // What this row does and does not do, because an earlier revision claimed more for
                // it than it delivers: it stops the PIPELINE assembling an employment out of
                // unrelated observations in a session. It does nothing against somebody who
                // deliberately types a fabricated name, title and employer together, because they
                // can supply all three in one breath as easily as a genuine contributor can.
                //
                // So assembled employment is never grounds to publish, and what stands against
                // deliberate fabrication is the abuse row above - and, honestly, nothing automatic
                // stops a determined fabricator who looks plausible. That is equally true of the
                // existing contributor path, and it is why C+ is plausibility-based publication
                // rather than verification.
                if (!input.reconciled().assertedTogether()) {
                    unmet.add("the name, employer and title were never asserted together in one "
                            + "observation: employment the pipeline assembled from a session's "
                            + "context is a lead for research, never grounds to publish");
                }
            }
            case PLAUSIBILITY -> {
                // Nothing beyond the shared preconditions. Closest to how the existing ghost path
                // already behaves, which publishes on one user's search with no corroboration.
            }
            case MANUAL_ONLY -> {
                return null;
            }
        }

        if (!unmet.isEmpty()) {
            // NOT a dismissal and not a failure. The candidate waits, and new observations or an
            // expiring evidence window can change the answer.
            return null;
        }

        return new Outcome(CandidateDecisionRepository.ACTION_PUBLISH,
            "every precondition of the " + policy.wireName() + " policy holds"
          + (supporting.isEmpty()
                ? ". No independent corroboration: this is plausibility-based publication, which "
                + "asserts that an anonymous visitor claimed this person holds this job at this "
                + "real company and that nothing contradicted it"
                : ", including independent corroboration"),
            CandidateState.APPROVED, null, supporting, false);
    }

    // ── corrections ──────────────────────────────────────────────────────────

    /**
     * Whether a correction may be applied without a person.
     *
     * <p>The distinction is whether CODE can check it, not whether a model can be trusted with it -
     * which is the rule {@code ManagerAutoReviewService.isCosmetic} already draws and this reuses
     * the reasoning of:
     *
     * <ul>
     *   <li><b>cosmetic</b>: the same string in different case or spacing. Verified by normalising
     *       both sides and comparing, so there is nothing for a hallucination to smuggle in;</li>
     *   <li><b>substantive</b>: anything else. "Jon" to "John" adds information that was not in the
     *       observation, and it has to come from a person or from evidence naming its page.</li>
     * </ul>
     *
     * <p>And a correction NEVER publishes. An earlier draft had {@code correct} mean "applies, then
     * publishes", which lets a spelling fix authorise the publication of somebody's employment -
     * two decisions wearing one name. The sequence is: apply the change, bump the revision,
     * re-evaluate against every publication precondition, publish only if all of them now pass.
     */
    public static boolean correctionIsCosmetic(String from, String to) {
        return normalize(from).equals(normalize(to));
    }

    /**
     * Whether evidence supports the EXACT claim, which a URL plus a model's "supports" does not.
     *
     * <p>The example that forced this: an article mentioning a company called Generac, a person
     * called Jonathan Smith, and a Director of Engineering establishes <b>none</b> of the three
     * relationships between them.
     *
     * <p>So four checks, all in code:
     *
     * <ol>
     *   <li>the claim key matches this candidate's exact claim. A claim about a different subject
     *       is not evidence for this one, and company-level evidence establishes no person's
     *       employment: {@code company_exists} has its own claim kind and is never one of the two
     *       keys this is asked about;</li>
     *   <li>a passage was actually RETRIEVED from the page. A model's sentence about a search
     *       result is not a passage from it;</li>
     *   <li>an excerpt is present and contains the claim's subject. "I read a page that supports
     *       it" with nothing quoted is not evidence;</li>
     *   <li>the URL's host is not in {@code BLOCKED_SOURCES}. That list is applied in the request
     *       rather than asked for in the prompt, because a prompt instruction would be a request;
     *       validating at the point of use is the same argument one step later;</li>
     *   <li>freshness, by claim kind, which {@code CandidateEvidenceRepository.freshFor} has
     *       already applied.</li>
     * </ol>
     */
    public static boolean evidenceSupportsClaim(Row evidence, String expectedClaimKind,
                                                String expectedClaimKey, String subjectToQuote) {
        if (evidence == null) return false;
        if (!expectedClaimKind.equals(evidence.getString("claim_kind"))) return false;
        if (!expectedClaimKey.equals(evidence.getString("claim_key"))) return false;
        if (!CandidateEvidenceRepository.OUTCOME_SUPPORTS.equals(evidence.getString("outcome"))) {
            return false;
        }
        /*
          A RETRIEVED PASSAGE, NOT AN ASSERTION ABOUT ONE.

          V126 makes this a database constraint as well, so a 'supports' row cannot exist without
          it. Checked here too because this method is also handed rows from older writes and from
          the import, and a publication gate that trusted the outcome column alone would be
          trusting whatever wrote it.
        */
        if (!Boolean.TRUE.equals(evidence.getBoolean("passage_verified"))) return false;
        String excerpt = evidence.getString("excerpt");
        if (excerpt == null || excerpt.isBlank()) return false;
        if (subjectToQuote != null && !subjectToQuote.isBlank()
            && !normalize(excerpt).contains(normalize(subjectToQuote))) {
            return false;
        }
        String url = evidence.getString("url");
        if (url == null || url.isBlank()) return false;
        return !AnthropicClient.isBlockedSource(url);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * The evidence rows that actually establish THIS candidate's employment claim.
     *
     * <p>Every row passes {@link #evidenceSupportsClaim} against the candidate's own claim key and
     * its own subject, so a finding about somebody else cannot corroborate this person however
     * plausible it reads. An imported verdict is held to exactly the same bar as new research:
     * it was produced under prompt versions 3 and 4 with no decision policy, which makes it a
     * weaker prior rather than a stronger one.
     */
    private static List<Long> validatedSupport(Input input) {
        List<Long> out = new ArrayList<>();
        if (input.evidence() == null) return out;

        String name    = input.reconciled().normalized(F_NAME);
        String company = input.reconciled().normalized(F_COMPANY);
        if (name.isEmpty() || company.isEmpty()) return out;

        String personKey = personAtCompanyKey(name, company);
        String titleKey  = titleAtCompanyKey(name, company,
                                             input.reconciled().normalized(F_TITLE));
        String subject   = input.reconciled().value(F_NAME);

        for (Row e : input.evidence()) {
            if (evidenceSupportsClaim(e, CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                                      personKey, subject)
                || evidenceSupportsClaim(e, CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY,
                                         titleKey, subject)) {
                out.add(e.getLong("id"));
            }
        }
        return out;
    }

    private static List<Long> evidenceIdsWithOutcome(List<Row> evidence, String outcome) {
        List<Long> out = new ArrayList<>();
        if (evidence == null) return out;
        for (Row e : evidence) {
            if (outcome.equals(e.getString("outcome"))) out.add(e.getLong("id"));
        }
        return out;
    }

    /** The claims a candidate makes, for the research stage to work through. */
    public static Set<String> claimsFor(CandidateAssembly.Reconciled reconciled) {
        Set<String> out = new LinkedHashSet<>();
        String name = reconciled.normalized(F_NAME);
        String company = reconciled.normalized(F_COMPANY);
        String title = reconciled.normalized(F_TITLE);
        if (!company.isEmpty()) {
            out.add(CandidateEvidenceRepository.CLAIM_COMPANY_EXISTS + "|" + companyExistsKey(company));
        }
        if (!name.isEmpty() && !company.isEmpty()) {
            out.add(CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY + "|"
                  + personAtCompanyKey(name, company));
        }
        if (!name.isEmpty() && !company.isEmpty() && !title.isEmpty()) {
            out.add(CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY + "|"
                  + titleAtCompanyKey(name, company, title));
        }
        return out;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String nz(String s) { return s == null ? "" : s; }

    /** The fields of a candidate row, as a JsonObject, tolerating a null column. */
    public static JsonObject fieldsOf(Row candidate) {
        JsonObject fields = candidate.getJsonObject("fields");
        return fields == null ? new JsonObject() : fields;
    }

    public static Confidences confidencesOf(Row candidate) {
        return Confidences.fromJson(candidate.getJsonObject("confidences"));
    }
}
