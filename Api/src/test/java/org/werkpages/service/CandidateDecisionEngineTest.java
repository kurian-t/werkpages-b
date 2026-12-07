package org.werkpages.service;

import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.werkpages.repository.CandidateDecisionRepository;
import org.werkpages.repository.CandidateEvidenceRepository;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.werkpages.service.DiscoveryTypes.*;

/**
 * The publication policy, as a table of inputs.
 *
 * <p>Every one of these runs free, with no database and no model, which is the point of the
 * decision engine being code rather than a prompt: <i>a confidence is an opinion and a publication
 * is an act</i>, and the rules governing the act have to be testable without spending anything.
 * Changing the policy re-runs this file.
 */
@DisplayName("The decision engine applies policy, and the model never does")
class CandidateDecisionEngineTest {

    // ── the gates, which come before anything is spent ──────────────────────

    @Test
    @DisplayName("a gated candidate is dismissed and never researched")
    void aHardGateClosesTheCandidate() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"), confidences("high", "high", "high",
            "low", "high"), List.of(), List.of(), true,
            new DiscoveryGate.Refusal("identity_suppressed", "removal_request"));

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_DISMISS, out.action());
        assertTrue(out.reason().contains("identity_suppressed"),
            "the reason names the gate, because it is what survives erasure");
    }

    // ── dismissal, on established grounds only ──────────────────────────────

    @Test
    @DisplayName("an explicit search that found nothing is DEFERRED, never dismissed")
    void anExplicitSearchIsARealLead() {
        /*
          An earlier design dismissed on "superseded within the session and never returned to".
          That is not established: somebody may search a real manager, find nothing, and move on.
          Not returning is not evidence of a typing artifact, and dismissing on it would quietly
          discard the leads most likely to be real people.
        */
        CandidateDecisionEngine.Input input = input(
            fields("Priya Raman", "Northwind Logistics", "Dispatch Supervisor"),
            confidences("low", "low", "low", "low", "high"),
            List.of(), List.of(), true, null, /* explicitSearch */ true, false, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER, out.action());
        assertEquals(CandidateState.AWAITING_EVIDENCE, out.nextState());
        assertTrue(out.reason().contains("real lead"));
    }

    @Test
    @DisplayName("a selection resolves THIS subject and says nothing about the others")
    void aSelectionClosesOneSubject() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, false, false, 4242L);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_DISMISS, out.action());
        assertTrue(out.reason().contains("4242"));
        assertTrue(out.reason().contains("Other subjects in the same session are untouched"),
            "the reason has to say so: a rule scoped to the session rather than the subject is "
          + "the bug that recurred twice in this design");
    }

    // ── conflicts and contradictions ────────────────────────────────────────

    @Test
    @DisplayName("a field conflict escalates before anything is spent on it")
    void aConflictIsAHandover() {
        JsonObject fields = fields("Jon Bouchard", "Lasermaxx", "Owner");
        CandidateDecisionEngine.Input input = input(fields,
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, true, false, null, Set.of(F_COMPANY));

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE, out.action());
        assertEquals(CandidateState.NEEDS_ADMIN_REVIEW, out.nextState());
    }

    @Test
    @DisplayName("contradicting evidence BLOCKS publication, rather than being stored and ignored")
    void aContradictionStopsThePublication() {
        /*
          An earlier design recorded contradicting evidence and then never consulted it. Evidence
          that argues against a claim has to be able to stop a publication, or storing it is
          theatre.
        */
        Row contradiction = evidenceRow(9L, CandidateEvidenceRepository.OUTCOME_CONTRADICTS);
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(contradiction), true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE, out.action());
        assertEquals(List.of(9L), out.evidenceIds(),
            "the decision names the evidence it rested on");
    }

    // ── association ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("exactly one live match associates, and never merges")
    void oneUnambiguousMatchAssociates() {
        Row live = liveManager(77L, "alan smith", "acme corp", "Manager");
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "high", "high"),
            List.of(live), List.of(), true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_ASSOCIATE, out.action());
        assertEquals(77L, out.associateTo());
        assertEquals(CandidateState.RESOLVED_AGAINST_EXISTING, out.nextState());
        assertTrue(out.reason().contains("NOT merged"),
            "a candidate holds no ratings, so there is nothing to merge: invoking "
          + "ManagerMergeService would move rows under reviews_claim_is_the_managers for an "
          + "operation that needed no writes to managers at all");
    }

    @Test
    @DisplayName("TWO live managers of one name at one company escalate, never auto-associate")
    void twoMatchesIsAnAmbiguityNotADuplicate() {
        /*
          An earlier design associated on "duplicate confidence high". An exact name and company
          match is a STRONG signal, not an identity guarantee: two people of one name genuinely
          work at one large employer, and that gets likelier as the directory grows
          internationally. Association closes a candidate against a live profile that already
          carries ratings, so a wrong one attributes somebody's rating to the wrong person.
        */
        CandidateDecisionEngine.Input input = input(
            fields("John Smith", "Microsoft", "Engineering Manager"),
            confidences("high", "high", "high", "high", "high"),
            List.of(liveManager(1L, "john smith", "microsoft", "Engineering Manager"),
                    liveManager(2L, "john smith", "microsoft", "Engineering Manager")),
            List.of(), true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE, out.action());
        assertTrue(out.reason().contains("1") && out.reason().contains("2"),
            "both are named, so the admin does not have to go looking for them");
    }

    @Test
    @DisplayName("one match with a different title escalates: that is how two people present")
    void aConflictingEmploymentSignalBlocksAssociation() {
        CandidateDecisionEngine.Input input = input(
            fields("John Smith", "Microsoft", "Engineering Manager"),
            confidences("high", "high", "high", "high", "high"),
            List.of(liveManager(1L, "john smith", "microsoft", "Head of Catering")),
            List.of(), true, null);

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE,
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS).action());
    }

    // ── the policies ────────────────────────────────────────────────────────

    @Test
    @DisplayName("source_backed refuses to publish without corroboration, and says why")
    void theDefaultPolicyWaitsForASource() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, true, true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER, out.action(),
            "no corroboration under the conservative policy means it waits, not that it fails");
    }

    @Test
    @DisplayName("source_backed publishes on evidence that passes validation")
    void theDefaultPolicyPublishesWhatIsFindable() {
        /*
          A FULLY FORMED EVIDENCE ROW, because the engine now validates rather than counts. The
          earlier fixture carried only an id and an outcome of 'supports' and was accepted, which
          is exactly the hole: a row whose claim_key names somebody else, or an imported verdict
          whose excerpt never mentions the subject, would have corroborated this candidate.
        */
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(supports), true, null, true, true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action());
        assertEquals(List.of(5L), out.evidenceIds());
    }

    @Test
    @DisplayName("C+ refuses when the employer does not resolve to a real companies row")
    void cPlusRequiresTheCompanyToExist() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Totally Made Up Ltd", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), /* companyResolved */ false, null, true, true, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS).action());
    }

    @Test
    @DisplayName("C+ refuses employment the pipeline ASSEMBLED rather than somebody asserting it")
    void cPlusRequiresTheFieldsAssertedTogether() {
        /*
          What this row does and does not do. It stops the PIPELINE assembling an employment out of
          unrelated observations in a session, which is a real protection. It does NOT defeat
          somebody who deliberately types a fabricated name, title and employer together - they can
          supply all three in one breath as easily as a genuine contributor can, and an earlier
          revision claimed otherwise.
        */
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, true, /* assertedTogether */ false, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS).action());
    }

    @Test
    @DisplayName("C+ publishes, and the reason admits it is plausibility and not verification")
    void cPlusPublishesAndSaysWhatThatMeans() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, true, true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action());
        assertTrue(out.reason().contains("plausibility-based publication"),
            "the audit must not let this blur: a candidate published under C+ asserts that an "
          + "anonymous visitor claimed this, and that nothing contradicted it");
    }

    @Test
    @DisplayName("manual_only publishes nothing while the pipeline still resolves everything else")
    void manualOnlyStopsPublicationAndNothingElse() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, true, true, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.MANUAL_ONLY).action());

        // And association still happens, which is the difference between this and switching the
        // engine off.
        CandidateDecisionEngine.Input duplicate = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "high", "high"),
            List.of(liveManager(77L, "alan smith", "acme corp", "Manager")),
            List.of(), true, null);
        assertEquals(CandidateDecisionRepository.ACTION_ASSOCIATE,
            CandidateDecisionEngine.decide(duplicate, PublicationPolicy.MANUAL_ONLY).action());
    }

    // ── the sharpest correction of the four reviews ─────────────────────────

    @Test
    @DisplayName("medium identity confidence never publishes, however many sessions agree")
    void repetitionIsNotAPathToPublication() {
        /*
          THE INDIRECT PATH, and the catch the fourth review called the sharpest.

          An earlier revision had repetition across sessions raise identity confidence
          "legitimately", while C+ requires high identity confidence to publish. That leaves a
          route: fabricate an identity, search it ten times with fresh tokens, and the very
          confidence that gates publication rises. The episode token is per-tab, so clearing
          sessionStorage is all it takes.

          So repetition feeds two things and only two: which spelling to prefer among variants, and
          how urgently to research the candidate. It is excluded from the gating confidence, and
          the exclusion is a property of this engine rather than an instruction to a model - which
          is why it can be tested here at all.
        */
        CandidateDecisionEngine.Input input = input(
            fields("Fabricated Person", "Microsoft", "Director"),
            confidences("medium", "high", "high", "low", "high"),
            List.of(), List.of(), true, null, true, true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS);

        assertNotEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action(),
            "ten sessions agreeing on a fabricated name must move nothing toward publishing");
        assertEquals(CandidateDecisionRepository.ACTION_DEFER, out.action());
    }

    @Test
    @DisplayName("high duplicate confidence blocks publication even when everything else holds")
    void aPossibleDuplicateIsNeverPublishedAsNew() {
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "high", "high"),
            List.of(), List.of(), true, null, true, true, null);

        assertNotEquals(CandidateDecisionRepository.ACTION_PUBLISH,
            CandidateDecisionEngine.decide(input, PublicationPolicy.C_PLUS).action(),
            "publishing a second profile for somebody who already has one is the outcome the "
          + "whole duplicate check exists to prevent");
    }

    // ── corrections ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("a casing fix is cosmetic; adding a letter is not")
    void onlyCheckableCorrectionsAreCosmetic() {
        assertTrue(CandidateDecisionEngine.correctionIsCosmetic("jon baker", "Jon Baker"),
            "the same string in different case: nothing for a hallucination to smuggle in");
        assertFalse(CandidateDecisionEngine.correctionIsCosmetic("Jon", "John"),
            "this adds information that was not in the observation, and it has to come from a "
          + "person or from evidence naming its page");
    }

    @Test
    @DisplayName("evidence must quote the subject, and may not come from a blocked source")
    void evidenceIsValidatedAgainstTheExactClaim() {
        /*
          A URL plus a model-generated "supports" is not a fact. An article mentioning a company
          called Generac, a person called Jonathan Smith and a Director of Engineering establishes
          NONE of the three relationships between them.
        */
        Row wrongSubject = mock(Row.class);
        when(wrongSubject.getString("claim_kind")).thenReturn("person_at_company");
        when(wrongSubject.getString("claim_key")).thenReturn("jonathan smith@generac");
        when(wrongSubject.getString("outcome")).thenReturn("supports");
        when(wrongSubject.getString("excerpt")).thenReturn("Generac announced record revenue");
        when(wrongSubject.getString("url")).thenReturn("https://example.com/news");

        assertFalse(CandidateDecisionEngine.evidenceSupportsClaim(wrongSubject,
                "person_at_company", "jonathan smith@generac", "Jonathan Smith"),
            "the excerpt does not mention the person, so it is not evidence about the person");

        Row blocked = mock(Row.class);
        when(blocked.getString("claim_kind")).thenReturn("person_at_company");
        when(blocked.getString("claim_key")).thenReturn("jonathan smith@generac");
        when(blocked.getString("outcome")).thenReturn("supports");
        when(blocked.getString("excerpt")).thenReturn("Jonathan Smith, Director at Generac");
        when(blocked.getString("url")).thenReturn("https://www.linkedin.com/in/jsmith");

        assertFalse(CandidateDecisionEngine.evidenceSupportsClaim(blocked,
                "person_at_company", "jonathan smith@generac", "Jonathan Smith"),
            "a page the search tool was forbidden to read must not become admissible by arriving "
          + "through another route");

        /*
          AND THE FOURTH CHECK, ADDED BY V126: the passage has to have been RETRIEVED.

          Everything else about this row is right - the claim, the subject quoted in the excerpt,
          a permitted host - and before V126 that was enough. It is the exact shape of the
          imported 2026-12-02 verdicts, whose url came from a search result and whose excerpt is
          the model's own prose, so "every structural check passes and nothing was ever read" is
          the case worth asserting beside the three above.
        */
        Row assertedOnly = mock(Row.class);
        when(assertedOnly.getString("claim_kind")).thenReturn("person_at_company");
        when(assertedOnly.getString("claim_key")).thenReturn("jonathan smith@generac");
        when(assertedOnly.getString("outcome")).thenReturn("supports");
        when(assertedOnly.getString("excerpt"))
            .thenReturn("Jonathan Smith, Director of Engineering");
        when(assertedOnly.getString("url")).thenReturn("https://generac.com/leadership");
        when(assertedOnly.getBoolean("passage_verified")).thenReturn(false);

        assertFalse(CandidateDecisionEngine.evidenceSupportsClaim(assertedOnly,
                "person_at_company", "jonathan smith@generac", "Jonathan Smith"),
            "nothing was retrieved from the page, so this is an assertion about a page rather "
          + "than a passage from one");

        Row good = mock(Row.class);
        when(good.getString("claim_kind")).thenReturn("person_at_company");
        when(good.getString("claim_key")).thenReturn("jonathan smith@generac");
        when(good.getString("outcome")).thenReturn("supports");
        when(good.getString("excerpt")).thenReturn("Jonathan Smith, Director of Engineering");
        when(good.getString("url")).thenReturn("https://generac.com/leadership");
        when(good.getBoolean("passage_verified")).thenReturn(true);

        assertTrue(CandidateDecisionEngine.evidenceSupportsClaim(good,
            "person_at_company", "jonathan smith@generac", "Jonathan Smith"));
    }

    @Test
    @DisplayName("the claims a candidate makes are three, and each is separately cacheable")
    void aCandidateMakesThreeDistinctClaims() {
        CandidateAssembly.Reconciled reconciled = reconciled(
            fields("Alan Smith", "Acme Corp", "Manager"), Set.of(), true, true, null);

        Set<String> claims = CandidateDecisionEngine.claimsFor(reconciled);
        assertEquals(3, claims.size());
        assertTrue(claims.contains("company_exists|acme corp"),
            "the employer claim is keyed on the employer alone, so every candidate there reuses it");
        assertTrue(claims.contains("person_at_company|alan smith@acme corp"));
        assertTrue(claims.contains("title_at_company|alan smith@acme corp#manager"));
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    /**
     * A CANDIDATE WITH NO COUNTRY IS NOT PUBLISHABLE, however good its evidence.
     *
     * <p>The direct case for the precondition the shared {@link #fields} helper now satisfies.
     * Same fixture as {@link #theDefaultPolicyPublishesWhatIsFindable} in every other respect -
     * the same validated evidence row, the same confidences - so the only difference under test is
     * the missing field.
     *
     * <p>Country cannot be defaulted the way a title can: there is no country that is true of
     * every manager, and no snippet may supply one, because a snippet may CONFIRM a supplied fact
     * and never supply it. So the only honest outcome is that a person decides.
     */
    @Test
    void aMissingCountryIsNotPublishable() {
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager", null),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(supports), true, null, true, true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER, out.action(),
            "no country means a person decides");

        /*
          AND THE COUNTRY IS WHAT STOPPED IT, proven by supplying one and changing nothing else.

          Asserted this way round rather than by reading the refusal text, because
          considerPublication returns null when a precondition is unmet and the unmet list does
          not reach the deferral's reason - the candidate gets the generic "waits for evidence"
          line. That is a real observability gap, reported separately; what it means here is that
          grepping the reason would assert something this engine does not say.
        */
        CandidateDecisionEngine.Outcome withCountry = CandidateDecisionEngine.decide(
            input(fields("Alan Smith", "Acme Corp", "Manager", "CA"),
                  confidences("high", "high", "high", "low", "high"),
                  List.of(), List.of(supports), true, null, true, true, null),
            PublicationPolicy.SOURCE_BACKED);
        assertEquals(CandidateDecisionRepository.ACTION_PUBLISH, withCountry.action(),
            "the same candidate with the same evidence publishes once a country is supplied, so "
          + "the country was the precondition and not something else");
    }

    /**
     * A MISSING TITLE IS STILL PUBLISHABLE, and displays the fallback.
     *
     * <p>The counterpart, stated beside it because the asymmetry is the point: "Manager" is true
     * of every manager on the site by construction, so a missing title costs nothing a real one
     * would have bought - while there is no country that is true of everybody.
     */
    @Test
    void aMissingTitleIsStillPublishable() {
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith works at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "", "CA"),
            confidences("high", "high", "low", "low", "high"),
            List.of(), List.of(supports), true, null, true, true, null);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action(),
            "a title nobody stated is not a reason to withhold somebody's profile - note the "
          + "title confidence is LOW here, which used to block on its own: plausibility is a "
          + "question about a STATED title and is vacuous when there is none. Reason: "
          + out.reason());
    }

    /**
     * The three fields every fixture names, plus a country.
     *
     * <p>Country was not here, and publication did not require one - so the pipeline could publish
     * a profile with no country while every human path on the site requires one to add a manager.
     * It was holding itself to a lower standard than the add form it feeds. Now that
     * {@code considerPublication} requires it, a fixture without one is not a candidate anybody
     * would have published; these tests are about evidence and policy, and a missing country was
     * never what they were asserting.
     *
     * <p>{@link #aMissingCountryIsNotPublishable} covers the absence directly, so dropping it from
     * the shared helper does not lose the case.
     */
    private static JsonObject fields(String name, String company, String title) {
        return fields(name, company, title, "CA");
    }

    private static JsonObject fields(String name, String company, String title, String country) {
        JsonObject out = new JsonObject()
            .put(F_NAME,    Field.of(name,    "observation:1", "test").toJson())
            .put(F_COMPANY, Field.of(company, "observation:1", "test").toJson())
            .put(F_TITLE,   Field.of(title,   "observation:1", "test").toJson());
        if (country != null) {
            out.put(F_COUNTRY, Field.of(country, "observation:1", "test").toJson());
        }
        return out;
    }

    private static Confidences confidences(String identity, String employment, String title,
                                           String duplicate, String intent) {
        return new Confidences(Confidence.fromWireName(identity),
                               Confidence.fromWireName(employment),
                               Confidence.fromWireName(title),
                               Confidence.fromWireName(duplicate),
                               Confidence.fromWireName(intent));
    }

    private static CandidateAssembly.Reconciled reconciled(JsonObject fields, Set<String> conflicts,
                                                           boolean assertedTogether,
                                                           boolean explicitSearch,
                                                           Long selectedManagerId) {
        return new CandidateAssembly.Reconciled(fields, new LinkedHashSet<>(conflicts),
            assertedTogether, explicitSearch, null, selectedManagerId, 1);
    }

    private static CandidateDecisionEngine.Input input(JsonObject fields, Confidences confidences,
                                                       List<Row> live, List<Row> evidence,
                                                       boolean companyResolved,
                                                       DiscoveryGate.Refusal refusal) {
        return input(fields, confidences, live, evidence, companyResolved, refusal,
                     false, true, null);
    }

    private static CandidateDecisionEngine.Input input(JsonObject fields, Confidences confidences,
                                                       List<Row> live, List<Row> evidence,
                                                       boolean companyResolved,
                                                       DiscoveryGate.Refusal refusal,
                                                       boolean explicitSearch,
                                                       boolean assertedTogether,
                                                       Long selectedManagerId) {
        return input(fields, confidences, live, evidence, companyResolved, refusal, explicitSearch,
                     assertedTogether, selectedManagerId, Set.of());
    }

    private static CandidateDecisionEngine.Input input(JsonObject fields, Confidences confidences,
                                                       List<Row> live, List<Row> evidence,
                                                       boolean companyResolved,
                                                       DiscoveryGate.Refusal refusal,
                                                       boolean explicitSearch,
                                                       boolean assertedTogether,
                                                       Long selectedManagerId,
                                                       Set<String> conflicts) {
        Row candidate = mock(Row.class);
        when(candidate.getLong("id")).thenReturn(1L);
        when(candidate.getInteger("revision")).thenReturn(1);

        CandidateAssembly.Reconciled rec =
            reconciled(fields, conflicts, assertedTogether, explicitSearch, selectedManagerId);
        /*
          A COMPLETE AND CURRENT IDENTITY RESOLUTION, COMPUTED RATHER THAN INVENTED.

          Publication requires an identity something actually resolved, so the shared fixture - the
          one every policy test uses to mean "all preconditions hold" - has to carry one, or those
          tests would be asserting policy behaviour against a candidate nobody had identified.

          The fingerprint is produced by the SAME function the decision site and the resolver use,
          from this fixture's own reconciled values, so it is a real answer to this candidate's own
          question rather than a string chosen to get past a check. `true` beside it is the
          currency comparison, which holds precisely because the fingerprint was computed from
          these inputs.

          Tests that need a missing, stale or ambiguous resolution use inputWithResolution below
          and say so.
        */
        String fingerprint = CandidateAssembly.resolutionFingerprintOf(
            rec, java.util.List.of(1L), AnthropicClient.reviewModel(),
            AnthropicClient.IDENTITY_PROMPT_VERSION);
        when(candidate.getString("resolution_fingerprint")).thenReturn(fingerprint);

        return new CandidateDecisionEngine.Input(candidate, rec,
            confidences, live, evidence, refusal, companyResolved, false, null, true);
    }

    private static Row liveManager(long id, String normalizedName, String normalizedCompany,
                                   String title) {
        Row row = mock(Row.class);
        when(row.getLong("id")).thenReturn(id);
        when(row.getString("n_name")).thenReturn(normalizedName);
        when(row.getString("n_company")).thenReturn(normalizedCompany);
        when(row.getString("title")).thenReturn(title);
        return row;
    }

    /**
     * Everything evidenceSupportsClaim requires: the right claim, a RETRIEVED passage quoting the
     * subject, and a usable host.
     *
     * <p>{@code passage_verified} is part of "valid" since V126. A row without it is a model's
     * assertion that a page supports the claim, which is what the whole evidence rule exists to
     * stop being mistaken for the page itself.
     */
    private static Row validEvidenceRow(long id, String claimKey, String excerpt, String url) {
        Row row = mock(Row.class);
        when(row.getLong("id")).thenReturn(id);
        when(row.getString("claim_kind"))
            .thenReturn(CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY);
        when(row.getString("claim_key")).thenReturn(claimKey);
        when(row.getString("outcome")).thenReturn(CandidateEvidenceRepository.OUTCOME_SUPPORTS);
        when(row.getString("excerpt")).thenReturn(excerpt);
        when(row.getString("url")).thenReturn(url);
        when(row.getBoolean("passage_verified")).thenReturn(true);
        when(row.getString("verification"))
            .thenReturn(SourcePassageVerifier.FETCHED_AND_MATCHED);
        return row;
    }

    /** The same row with nothing retrieved behind it: what an imported verdict looks like. */
    private static Row unretrievedSupportRow(long id, String claimKey, String excerpt, String url) {
        Row row = validEvidenceRow(id, claimKey, excerpt, url);
        when(row.getBoolean("passage_verified")).thenReturn(false);
        when(row.getString("verification")).thenReturn(SourcePassageVerifier.NOT_ATTEMPTED);
        return row;
    }

    /**
     * A COMPANY-LEVEL FINDING. It establishes that the employer exists and nothing whatever about
     * who works there.
     */
    private static Row companyEvidenceRow(long id, String normalizedCompany, String url) {
        Row row = mock(Row.class);
        when(row.getLong("id")).thenReturn(id);
        when(row.getString("claim_kind"))
            .thenReturn(CandidateEvidenceRepository.CLAIM_COMPANY_EXISTS);
        when(row.getString("claim_key")).thenReturn(normalizedCompany);
        when(row.getString("outcome")).thenReturn(CandidateEvidenceRepository.OUTCOME_SUPPORTS);
        when(row.getString("excerpt")).thenReturn("Acme Corp is a logistics company founded 1994.");
        when(row.getString("url")).thenReturn(url);
        when(row.getBoolean("passage_verified")).thenReturn(true);
        return row;
    }

    // ── the evidence rules, after V126 ───────────────────────────────────────

    /**
     * THE GAP V126 CLOSED. The row reads {@code supports}, names the right person, cites a
     * permitted host and quotes the subject. Nothing was ever retrieved from the page.
     *
     * <p>That is the exact shape of the imported 2026-12-02 verdicts: a URL lifted from a search
     * result and the model's own prose as the excerpt. Before V126 this published somebody's
     * employment.
     */
    @Test
    @DisplayName("a 'supports' row with no retrieved passage cannot publish anything")
    void supportWithoutARetrievedPassageDoesNotPublish() {
        Row assertedOnly = unretrievedSupportRow(20L, "alan smith@acme corp",
            "Alan Smith: the article describes him as a manager at Acme Corp, which supports the "
          + "submission.", "https://acme.example/news");

        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(assertedOnly), true, null, true, true, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "a sentence a model wrote about a page is not a passage from it");
        assertFalse(CandidateDecisionEngine.evidenceSupportsClaim(assertedOnly,
                CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY, "alan smith@acme corp",
                "Alan Smith"));
    }

    /**
     * Company evidence is shareable and person evidence is not, and this is the line.
     *
     * <p>"Acme Corp exists, here is its site" is reusable by every candidate at Acme forever. It
     * says nothing about whether Alan Smith works there, so it cannot be the corroboration the
     * source-backed policy requires.
     */
    @Test
    @DisplayName("company-level evidence does not establish anybody's employment")
    void companyEvidenceIsNotEmploymentEvidence() {
        Row companyOnly = companyEvidenceRow(21L, "acme corp", "https://acme.example/about");

        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(companyOnly), true, null, true, true, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "the employer existing is not this person working for it");
    }

    // ── evidence-backed corrections ──────────────────────────────────────────

    /**
     * A correction code can check, applied: the corrected title is the same role, spelled by a
     * passage retrieved from a permitted source.
     */
    @Test
    @DisplayName("an evidence-backed title correction is applied, and does not publish")
    void anEvidenceBackedCorrectionIsApplied() {
        Row passage = validEvidenceRow(22L, "alan smith@acme corp",
            "Acme Corp announced that Alan Smith, Director of Operations, will lead the review.",
            "https://acme.example/news");

        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "Ops Director"),
            confidences("high", "high", "high", "low", "high"),
            List.of(passage), new JsonObject().put("title", "Director of Operations"));

        CandidateDecisionEngine.Outcome outcome =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertEquals(CandidateDecisionRepository.ACTION_CORRECT, outcome.action(), outcome.reason());
        assertEquals("Director of Operations", outcome.correctedFields().getString("title"));
        assertEquals(List.of(22L), outcome.evidenceIds(),
            "the row that justified it is cited, so a person can check it");
        assertEquals(CandidateState.AWAITING_EVIDENCE, outcome.nextState(),
            "a correction is an input change and never a reason to publish");
    }

    /**
     * THE PROMOTION, REFUSED. The passage really does say Senior Analyst. Applying it would erase
     * the analyst role and reattribute every rating filed against it.
     */
    @Test
    @DisplayName("a promotion is escalated, not applied as a correction to the historical title")
    void aPromotionIsNeverACorrection() {
        Row passage = validEvidenceRow(23L, "alan smith@acme corp",
            "Alan Smith, Senior Analyst at Acme Corp, presented the findings.",
            "https://acme.example/news");

        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "Analyst"),
            confidences("high", "high", "high", "low", "high"),
            List.of(passage), new JsonObject().put("title", "Senior Analyst"));

        CandidateDecisionEngine.Outcome outcome =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE, outcome.action(),
            "two real jobs, and rewriting one into the other is not a correction");
        assertEquals(CandidateState.NEEDS_ADMIN_REVIEW, outcome.nextState());
    }

    /**
     * Identity and employer are never corrected automatically, and the evidence is not even
     * consulted: a verified page naming a different person is evidence about a different person.
     */
    @Test
    @DisplayName("a name or employer correction is escalated however good the evidence looks")
    void identityAndEmployerAreNeverCorrectedAutomatically() {
        Row passage = validEvidenceRow(24L, "alan smith@acme corp",
            "Alan Smythe of Acme Corp, the operations manager, said so.",
            "https://acme.example/news");

        for (String field : List.of("name", "company")) {
            CandidateDecisionEngine.Input input = inputWithCorrections(
                fields("Alan Smith", "Acme Corp", "Manager"),
                confidences("high", "high", "high", "low", "high"),
                List.of(passage),
                new JsonObject().put(field, field.equals("name") ? "Alan Smythe" : "Acme Group"));

            assertEquals(CandidateDecisionRepository.ACTION_ESCALATE,
                CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
                field + " must never be rewritten automatically: that is reassigning an identity "
              + "or substituting an employment");
        }
    }

    /**
     * And without a retrieved passage the same correction is substantive, which is the old
     * behaviour and still the right one.
     */
    @Test
    @DisplayName("a title correction with nothing retrieved behind it is escalated")
    void anUnbackedCorrectionIsStillEscalated() {
        Row assertedOnly = unretrievedSupportRow(25L, "alan smith@acme corp",
            "Alan Smith is described as Director of Operations.", "https://acme.example/news");

        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "Ops Director"),
            confidences("high", "high", "high", "low", "high"),
            List.of(assertedOnly), new JsonObject().put("title", "Director of Operations"));

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action());
    }

    /**
     * A VERIFIED PASSAGE DOES NOT MAKE AN ADDED DEPARTMENT A CORRECTION.
     *
     * <p>The page really does say Director of Sales Operations, and that is entirely consistent
     * with this person having been Director of Operations first. A source says what the source
     * says; it cannot say that the earlier title was a mistake. So the title test runs whatever
     * the evidence shows, and this escalates.
     */
    @Test
    @DisplayName("evidence is necessary and not sufficient: an added department still escalates")
    void evidenceDoesNotMakeADifferentRoleACorrection() {
        Row passage = validEvidenceRow(27L, "alan smith@acme corp",
            "Acme Corp named Alan Smith Director of Sales Operations in June.",
            "https://acme.example/news");

        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "Director of Operations"),
            confidences("high", "high", "high", "low", "high"),
            List.of(passage),
            new JsonObject().put("title", "Director of Sales Operations"));

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "a department the source adds is a different job, not a tidier spelling");
    }

    /** An ambiguous abbreviation is left alone rather than expanded on a model's say-so. */
    @Test
    @DisplayName("an ambiguous abbreviation is escalated even with a passage behind it")
    void anAmbiguousAbbreviationIsEscalated() {
        Row passage = validEvidenceRow(28L, "alan smith@acme corp",
            "Alan Smith, Associate Vice President of Sales at Acme Corp, said so.",
            "https://acme.example/news");

        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "AVP Sales"),
            confidences("high", "high", "high", "low", "high"),
            List.of(passage),
            new JsonObject().put("title", "Associate Vice President of Sales"));

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "AVP is Assistant or Associate, and V49 already merged those two by guessing");
    }

    /** A correction whose value the passage does not actually spell is not backed by it. */
    @Test
    @DisplayName("the passage must spell the corrected value, not merely exist")
    void thePassageMustSpellTheCorrection() {
        Row passage = validEvidenceRow(26L, "alan smith@acme corp",
            "Alan Smith works at Acme Corp and spoke at the conference.",
            "https://acme.example/news");

        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "Ops Director"),
            confidences("high", "high", "high", "low", "high"),
            List.of(passage), new JsonObject().put("title", "Director of Operations"));

        assertEquals(CandidateDecisionRepository.ACTION_ESCALATE,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "the page names them at the employer and says nothing about the title");
    }

    /** Case and spacing still need no evidence at all: code can verify them outright. */
    @Test
    @DisplayName("a cosmetic correction still needs no evidence")
    void cosmeticNeedsNoEvidence() {
        CandidateDecisionEngine.Input input = inputWithCorrections(
            fields("Alan Smith", "Acme Corp", "operations  MANAGER"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), new JsonObject().put("title", "Operations Manager"));

        CandidateDecisionEngine.Outcome outcome =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);
        assertEquals(CandidateDecisionRepository.ACTION_CORRECT, outcome.action());
        assertTrue(outcome.evidenceIds().isEmpty(),
            "there is nothing to cite: both sides normalise to the same string");
    }

    // ── publication requires a resolved identity, not a paid call ────────────

    /**
     * NOTHING RESOLVED IT, so there is no established person to publish.
     *
     * <p>Every other precondition of {@code source_backed} holds here: a name, an employer, a
     * title, high identity confidence from the free stages, high intent, low duplicate, and one
     * verified {@code supports} row that passes validation. The single thing missing is an answer
     * to "who is this", and that is enough.
     *
     * <p>The free stages reach HIGH identity by finding no OTHER candidate that looks ambiguous
     * against this one, which says nothing about how many people are inside the candidate itself.
     * Two namesakes at one employer are collapsed into one candidate by the name-plus-company
     * grouping, and the ambiguity scan skips an equal name, so HIGH is what they report in exactly
     * the case where they can see least.
     */
    @Test
    @DisplayName("source_backed refuses to publish an identity nothing has resolved")
    void publicationNeedsAResolvedIdentity() {
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = inputWithResolution(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(supports), null, false);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertNotEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action(),
            "a name and an employer matched by string equality is a candidate for investigation");
    }

    /**
     * A PAID CALL IS NOT A RESOLUTION. What matters is the answer.
     *
     * <p>This demonstrates enforcement that already existed rather than adding any. When the
     * verdict says the sightings are about more than one person, {@code store} writes identity LOW
     * <i>whatever the model claimed about its own certainty</i>, because "I am sure these are two
     * people" is the absence of an identity confidence rather than a high one. The fingerprint is
     * stored and current, so the only thing standing here is the confidence itself.
     *
     * <p>A call that FAILS stores nothing at all, so it lands in the case above instead.
     */
    @Test
    @DisplayName("a resolution that came back ambiguous does not establish an identity")
    void anAmbiguousResolutionDoesNotPublish() {
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = inputWithResolution(
            fields("Alan Smith", "Acme Corp", "Manager"),
            // identity LOW is precisely what store() writes for !oneSubject.
            confidences("low", "high", "high", "low", "high"),
            List.of(), List.of(supports), "identity|m|1|7,|name=alan smith;", true);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertNotEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action(),
            "money was spent and the question was not answered, which is not the same as answered");
    }

    /**
     * THE CANDIDATE MOVED AFTER THE ANSWER, so the answer is about a different question.
     *
     * <p>{@code resolution_fingerprint} covers the model, the prompt version, the sorted
     * observation ids and the normalised field values. Appending an observation or editing a value
     * therefore changes it, and the stored verdict stops being an answer about this candidate.
     *
     * <p>The resolver compares the two itself and re-asks on a mismatch, but only when it runs.
     * With no key configured, no budget left, or a call already in flight, it does not run, and
     * before this check a stale verdict was still read as a resolved identity. The confidences
     * here are a perfectly good answer; they are just an answer about something else.
     */
    @Test
    @DisplayName("a resolution the candidate has moved past does not publish")
    void aStaleResolutionDoesNotPublish() {
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = inputWithResolution(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(supports),
            "identity|m|1|4,|name=alan smith;", false);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertNotEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action(),
            "an answer about an earlier observation set is not an answer about this one");
    }

    /**
     * EVIDENCE THAT FITS A NAMESAKE FITS BOTH OF THEM, AND SO DISTINGUISHES NEITHER.
     *
     * <p>Two live profiles already exist for one name at one employer. A retrieved passage saying
     * that somebody of that name is a manager there is true of both, and its claim key -
     * {@code name@company} - is byte for byte the same for both, so the evidence cannot say which
     * one it concerns, nor whether it concerns a third person of the same name.
     *
     * <p>{@code duplicate()} sees this and returns MEDIUM rather than HIGH, deliberately: "two
     * exact matches is not more certain, it is less", and reporting HIGH would route it to
     * automatic association against one of two profiles that already carry ratings. MEDIUM is the
     * value that means "a person decides". What must not happen is a third profile being published
     * because the evidence looked like corroboration.
     */
    @Test
    @DisplayName("evidence that cannot tell two namesakes apart publishes neither")
    void evidenceThatFitsEitherNamesakePublishesNeither() {
        Row supports = validEvidenceRow(5L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://acme.example/team");
        CandidateDecisionEngine.Input input = inputWithResolution(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high",
                        // what duplicate() returns for two exact live matches
                        "medium", "high"),
            List.of(liveManager(11L, "alan smith", "acme corp", "Manager"),
                    liveManager(12L, "alan smith", "acme corp", "Manager")),
            List.of(supports), "identity|m|1|7,|name=alan smith;", true);

        CandidateDecisionEngine.Outcome out =
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED);

        assertNotEquals(CandidateDecisionRepository.ACTION_PUBLISH, out.action(),
            "two live people already answer to this name at this employer, so a passage naming "
          + "one of them corroborates nothing about which, and publishing makes a third");
    }

    /**
     * THE SHAPE THE MODEL ACTUALLY SENDS, which two readers did not accept.
     *
     * <p>The response schema makes each correction {@code {"from": ..., "to": ...}} and the
     * auto-review service stores it as it arrived. Both readers asked with {@code getString},
     * which casts to {@code CharSequence}, so a real verdict threw {@code ClassCastException},
     * the caller's recover logged one line, and no researched employment was ever proposed.
     *
     * <p>Every test built the flat shape instead, which is the one the model never sends. This
     * pins both, so a fixture can no longer disagree with the wire format unnoticed.
     */
    @Test
    @DisplayName("a proposed correction is read from the nested wire shape and the flat one")
    void proposedValueAcceptsBothShapes() {
        JsonObject wire = new JsonObject().put("title",
            new JsonObject().put("from", "Analyst").put("to", "Senior Analyst"));
        assertEquals("Senior Analyst", DiscoveryTypes.proposedValue(wire, "title"),
            "the nested shape is what the schema produces");

        JsonObject flat = new JsonObject().put("title", "Senior Analyst");
        assertEquals("Senior Analyst", DiscoveryTypes.proposedValue(flat, "title"),
            "and the flat shape is what the admin tools and older stored rows use");

        assertNull(DiscoveryTypes.proposedValue(new JsonObject(), "title"));
        assertNull(DiscoveryTypes.proposedValue(null, "title"));
        assertNull(DiscoveryTypes.proposedValue(
            new JsonObject().put("title", new JsonObject().put("from", "x")), "title"),
            "a change with no proposed value proposes nothing");
        assertNull(DiscoveryTypes.proposedValue(new JsonObject().put("title", "   "), "title"),
            "and blank is not a proposal");
    }

    /**
     * The candidate's stored resolution, supplied as a real one rather than a magic string.
     *
     * <p>{@code storedFingerprint} is what {@code resolution_fingerprint} holds, and
     * {@code current} is the comparison the decision site makes between that and the fingerprint
     * of the candidate's inputs as they are now. Passing them separately is what lets these tests
     * tell "never resolved" from "resolved, then the candidate moved".
     */
    private static CandidateDecisionEngine.Input inputWithResolution(
            JsonObject fields, Confidences confidences, List<Row> live, List<Row> evidence,
            String storedFingerprint, boolean current) {
        Row candidate = mock(Row.class);
        when(candidate.getLong("id")).thenReturn(1L);
        when(candidate.getInteger("revision")).thenReturn(1);
        when(candidate.getString("resolution_fingerprint")).thenReturn(storedFingerprint);
        return new CandidateDecisionEngine.Input(candidate,
            reconciled(fields, Set.of(), true, true, null),
            confidences, live, evidence, null, true, false, null, current);
    }

    private static CandidateDecisionEngine.Input inputWithCorrections(
            JsonObject fields, Confidences confidences, List<Row> evidence,
            JsonObject proposedCorrections) {
        Row candidate = mock(Row.class);
        when(candidate.getLong("id")).thenReturn(1L);
        when(candidate.getInteger("revision")).thenReturn(1);
        CandidateAssembly.Reconciled rec = reconciled(fields, Set.of(), true, true, null);
        // The same complete, computed resolution as the shared fixture: a correction test is about
        // corrections, and should not also be silently exercising an unidentified candidate.
        when(candidate.getString("resolution_fingerprint")).thenReturn(
            CandidateAssembly.resolutionFingerprintOf(rec, java.util.List.of(1L),
                AnthropicClient.reviewModel(), AnthropicClient.IDENTITY_PROMPT_VERSION));
        return new CandidateDecisionEngine.Input(candidate, rec,
            confidences, List.of(), evidence, null, true, false, proposedCorrections, true);
    }

    @Test
    @DisplayName("evidence about a DIFFERENT person does not corroborate this one")
    void supportForSomebodyElseIsNotSupport() {
        Row aboutSomebodyElse = validEvidenceRow(9L, "marcus oyelaran@acme corp",
            "Marcus Oyelaran, Manager at Acme Corp", "https://acme.example/team");

        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(aboutSomebodyElse), true, null, true, true, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "the claim key names another person, so it is not evidence for this one however "
          + "plausible it reads");
    }

    @Test
    @DisplayName("support from a blocked host is refused even when it arrived by import")
    void aBlockedHostCannotBeLaunderedThroughAnImport() {
        Row blocked = validEvidenceRow(10L, "alan smith@acme corp",
            "Alan Smith, Manager at Acme Corp", "https://www.linkedin.com/in/asmith");

        CandidateDecisionEngine.Input input = input(
            fields("Alan Smith", "Acme Corp", "Manager"),
            confidences("high", "high", "high", "low", "high"),
            List.of(), List.of(blocked), true, null, true, true, null);

        assertEquals(CandidateDecisionRepository.ACTION_DEFER,
            CandidateDecisionEngine.decide(input, PublicationPolicy.SOURCE_BACKED).action(),
            "a page the search tool was forbidden to read must not become admissible by arriving "
          + "through an older verdict");
    }

    private static Row evidenceRow(long id, String outcome) {
        Row row = mock(Row.class);
        when(row.getLong("id")).thenReturn(id);
        when(row.getString("outcome")).thenReturn(outcome);
        return row;
    }
}
