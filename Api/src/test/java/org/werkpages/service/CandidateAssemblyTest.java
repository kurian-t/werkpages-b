package org.werkpages.service;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.werkpages.service.DiscoveryTypes.*;

/**
 * Session assembly and field reconciliation, which is every clustering decision the pipeline makes
 * for free.
 *
 * <p>Every test here is a mistake this design made at some point, or a production case it has to
 * handle. They run as unit tests with no container, because the whole stage is a pure function over
 * rows and the point of it being free is that it can be exercised exhaustively without spending
 * anything.
 */
@DisplayName("Session assembly and field reconciliation")
class CandidateAssemblyTest {

    private static final OffsetDateTime T0 = OffsetDateTime.parse("2026-12-02T10:00:00Z");

    // ── the session window ───────────────────────────────────────────────────

    @Test
    @DisplayName("a twenty-minute session with no long gap is ONE sitting")
    void aLongCarefulSessionIsNotCutInHalf() {
        /*
          THE WINDOW IS A GAP, NOT AN AGE. Measuring ten minutes from the FIRST observation would
          cut this in half and invent a second person out of the back of it. Somebody filling a
          form carefully for twenty minutes, pausing every few minutes, is one person.
        */
        List<CandidateAssembly.Observed> run = new ArrayList<>();
        UUID token = UUID.randomUUID();
        for (int minute = 0; minute <= 20; minute += 4) {
            run.add(observation(minute + 1, token, null, ObservationKind.SNAPSHOT,
                                "Alan Ziemianin", "hob nob", "Food and Beverage Manager",
                                T0.plusMinutes(minute)));
        }

        List<List<CandidateAssembly.Observed>> sessions =
            CandidateAssembly.cutIntoSessions(run, 10);

        assertEquals(1, sessions.size(),
            "the gaps are four minutes, so this is one sitting however long it lasted");
        assertEquals(6, sessions.get(0).size());
    }

    @Test
    @DisplayName("a tab reopened an hour later is a different sitting")
    void aGapLongerThanTheWindowStartsANewSession() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> run = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Alan Ziemianin", "hob nob",
                        "Manager", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Alan Ziemianin", "hob nob",
                        "Manager", T0.plusHours(1)));

        assertEquals(2, CandidateAssembly.cutIntoSessions(run, 10).size());
    }

    // ── the subject split, which is the rule that keeps being got wrong ──────

    @Test
    @DisplayName("Tina John then Sarah John are TWO subjects and Tina survives")
    void aDifferentFirstNameIsADifferentPerson() {
        /*
          THE CASE THE WHOLE DESIGN TURNS ON.

          "Tina John" becoming "Sarah John" is the same six keystrokes as a corrected spelling, and
          no string rule can tell which it was. An earlier implementation rewrote the first row with
          the second, which deletes a real search and destroys the only evidence of which case it
          was. So they are two subjects, both kept, and if they are in fact one person a human says
          so with both still in front of them.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Tina John", "Sunrise Dental",
                        "Office Manager", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Sarah John", "Sunrise Dental",
                        "Office Manager", T0.plusMinutes(2)));

        List<List<CandidateAssembly.Observed>> subjects =
            CandidateAssembly.splitIntoSubjects(session);

        assertEquals(2, subjects.size(), "two first names, two people");
        assertEquals("Tina John",
            CandidateAssembly.reconcile(subjects.get(0)).value(F_NAME),
            "Tina John must survive: overwriting her is the defect this rule exists to stop");
        assertEquals("Sarah John", CandidateAssembly.reconcile(subjects.get(1)).value(F_NAME));
    }

    @Test
    @DisplayName("four spellings of one surname are ONE subject, and the variants are counted")
    void aNameBeingCorrectedIsOneSubject() {
        /*
          THE PRODUCTION CASE, verbatim. The queue held six rows on 2026-12-02, all at one employer
          with one title, each judged separately by the model as though it were a different human:
          Ziemianin, Ziemianin, Ziemainin, Zeimainin, Zaimiani, Zaimiani. Seventy-six of the
          ninety-five held rows were artifacts of this shape.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Alan Ziemianin", "hob nob",
                        "Food and Beverage Manager", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Alan Ziemainin", "hob nob",
                        "Food and Beverage Manager", T0.plusSeconds(30)),
            observation(3, token, null, ObservationKind.SNAPSHOT, "Alan Zeimainin", "hob nob",
                        "Food and Beverage Manager", T0.plusSeconds(60)),
            observation(4, token, null, ObservationKind.SNAPSHOT, "Alan Zaimiani", "hob nob",
                        "Food and Beverage Manager", T0.plusSeconds(90)));

        List<List<CandidateAssembly.Observed>> subjects =
            CandidateAssembly.splitIntoSubjects(session);
        assertEquals(1, subjects.size(), "one person correcting a Polish surname");

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subjects.get(0));
        JsonObject name = reconciled.fields().getJsonObject(F_NAME);
        assertEquals(4, (int) name.getInteger("variants"),
            "four distinct spellings were seen, and the count is what is kept");
        assertFalse(name.containsKey("ziemianin"),
            "the rejected alternatives are NOT stored: variants are counted, not kept");
        assertFalse(reconciled.hasConflict(),
            "a surname within three edits of another is a correction, not a disagreement");
    }

    @Test
    @DisplayName("Jon Bouch then Jon Bouchard is one subject, and the finished name wins")
    void aNameBeingTypedResolvesToItsLongestForm() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Jon Bouch", "Lasermaxx",
                        "Owner", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Jon Bouchard", "Lasermaxx",
                        "Owner", T0.plusMinutes(4)));

        List<List<CandidateAssembly.Observed>> subjects =
            CandidateAssembly.splitIntoSubjects(session);
        assertEquals(1, subjects.size());
        assertEquals("Jon Bouchard", CandidateAssembly.reconcile(subjects.get(0)).value(F_NAME),
            "a finished surname beats a prefix of it: Jon Bouch was on its way to being this");
    }

    @Test
    @DisplayName("a growing prefix chain stays one subject across four steps")
    void aPrefixChainDoesNotDriftApart() {
        /*
          Compared against the LONGEST form seen rather than the previous one. Comparing against
          the previous value alone drifts: by the fourth step the comparison is against something
          that no longer resembles the first, and the chain breaks in the middle for no reason the
          data supports.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Rohini P", "Acme", "Lead", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Rohini Pra", "Acme", "Lead",
                        T0.plusSeconds(20)),
            observation(3, token, null, ObservationKind.SNAPSHOT, "Rohini Prabha", "Acme", "Lead",
                        T0.plusSeconds(40)),
            observation(4, token, null, ObservationKind.SNAPSHOT, "Rohini Prabhakar", "Acme",
                        "Lead", T0.plusSeconds(60)));

        assertEquals(1, CandidateAssembly.splitIntoSubjects(session).size());
    }

    @Test
    @DisplayName("three different managers in twenty seconds are three subjects")
    void speedIsNotAMergeSignal() {
        /*
          An earlier design read closeness in time as evidence that two observations were about one
          person. It is not: somebody comparing three managers types quickly, and collapsing them
          would throw away two real searches.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Priya Raman", "Northwind",
                        "Dispatch Supervisor", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Marcus Oyelaran", "Beacon",
                        "Branch Manager", T0.plusSeconds(8)),
            observation(3, token, null, ObservationKind.SNAPSHOT, "Dana Whitfield", "Avgtest",
                        "Regional Lead", T0.plusSeconds(18)));

        assertEquals(3, CandidateAssembly.splitIntoSubjects(session).size());
    }

    @Test
    @DisplayName("a search attempt id groups a subject on its own, without inferring anything")
    void theSearchAttemptIdIsTheOnlySignalThatIsNotAnInference() {
        UUID token = UUID.randomUUID();
        UUID attemptA = UUID.randomUUID();
        UUID attemptB = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, attemptA, ObservationKind.SNAPSHOT, "Alan Smith", "Acme",
                        "Manager", T0),
            observation(2, token, attemptB, ObservationKind.SNAPSHOT, "Alan Smith", "Acme",
                        "Manager", T0.plusSeconds(5)));

        assertEquals(2, CandidateAssembly.splitIntoSubjects(session).size(),
            "two search operations are two subjects even when the fields are identical: the "
          + "attempt id is a fact about what happened, not a guess about who they meant");
    }

    @Test
    @DisplayName("an observation with no name yet joins the subject being typed")
    void typingTheEmployerFirstIsNotASecondPerson() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, null, "Lumenwerx", null, T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Alan Smith", "Lumenwerx",
                        "Manager", T0.plusSeconds(10)));

        assertEquals(1, CandidateAssembly.splitIntoSubjects(session).size());
    }

    // ── two actual people, which is not the same problem as two spellings ────

    @Test
    @DisplayName("similar names at DIFFERENT employers are two subjects")
    void contextSplitsTwoRealPeople() {
        /*
          THE HOLE THE TRANSITIVE JOIN LEFT. "Dan Miller" and "Dana Millar" are one edit apart in
          the surname with compatible first names, so the NAME rule calls them variants - and from
          "Dana Millar" the chain reaches "Dana Miller", which shares no edit with "Dan Miller" at
          all. Three names, plausibly two people, and nothing in the name rule can see it.

          The employer can. Two people of similar name at different employers no longer meet.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SEARCH_SUBMITTED, "Dan Miller",
                        "Acme Corp", "Manager", T0),
            observation(2, token, null, ObservationKind.SEARCH_SUBMITTED, "Dana Millar",
                        "Beacon Credit Union", "Branch Manager", T0.plusMinutes(1)));

        assertEquals(2, CandidateAssembly.splitIntoSubjects(session).size(),
            "different employers and different roles: two people, whatever the names do");
    }

    @Test
    @DisplayName("similar names at the SAME employer stay one subject but are marked wide")
    void anUnsettleableMergeIsMarkedRatherThanGuessed() {
        /*
          Same employer, same role, similar names. Code genuinely cannot tell a corrected spelling
          from a colleague of a similar name, and splitting on a guess would be as wrong as merging
          on one.

          So the queue still collapses - which is the point of the project - and the subject is
          marked WIDE, which holds identity confidence at MEDIUM and stops anything publishing
          without a person or independent evidence. The ambiguity is recorded instead of resolved.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SEARCH_SUBMITTED, "Dan Miller",
                        "Acme Corp", "Manager", T0),
            observation(2, token, null, ObservationKind.SEARCH_SUBMITTED, "Dana Millar",
                        "Acme Corp", "Manager", T0.plusSeconds(40)),
            observation(3, token, null, ObservationKind.SEARCH_SUBMITTED, "Dana Miller",
                        "Acme Corp", "Manager", T0.plusSeconds(80)));

        List<List<CandidateAssembly.Observed>> subjects =
            CandidateAssembly.splitIntoSubjects(session);
        assertEquals(1, subjects.size());

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subjects.get(0));
        assertTrue(reconciled.nameChainWide(),
            "Dan Miller and Dana Miller are not variants of each other, so the chain had to "
          + "assume something and says so");
        assertEquals(Confidence.MEDIUM,
            DeterministicConfidence.identity(reconciled, List.of()),
            "and that is never published");
    }

    @Test
    @DisplayName("a genuine spelling run is NOT marked wide")
    void aCorrectedSpellingIsStillSettled() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SEARCH_SUBMITTED, "Jon Bouch",
                        "Lasermaxx", "Owner", T0),
            observation(2, token, null, ObservationKind.SEARCH_SUBMITTED, "Jon Bouchard",
                        "Lasermaxx", "Owner", T0.plusSeconds(30)));

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(
            CandidateAssembly.splitIntoSubjects(session).get(0));
        assertFalse(reconciled.nameChainWide(),
            "one name being typed into the other is a pairwise variant, so nothing was assumed");
    }

    @Test
    @DisplayName("a changed employer mid-sitting is a second subject, not a drifting one")
    void aSubjectCannotDriftEmployerOneObservationAtATime() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> session = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Alan Smith", "Acme Corp",
                        "Manager", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Alan Smithe", "Acme Corp",
                        "Manager", T0.plusSeconds(20)),
            observation(3, token, null, ObservationKind.SNAPSHOT, "Alan Smythe",
                        "Beacon Credit Union", "Manager", T0.plusSeconds(40)));

        assertEquals(2, CandidateAssembly.splitIntoSubjects(session).size(),
            "the context is compared against EVERY member, not the latest, so the subject cannot "
          + "walk from one employer to another a step at a time");
    }

    // ── intent is not identity ───────────────────────────────────────────────

    @Test
    @DisplayName("pressing Search does not resolve an identity")
    void aSearchClickRaisesIntentAndNotIdentity() {
        /*
          THE DEFECT. identity() used to return LOW unless the name had been asserted, which made
          one Search click raise identity to HIGH - and intent() returns HIGH on the same click. One
          event satisfied two independent publication preconditions, leaving the employer existing
          as C+'s only remaining check. That is the fifty-managers attack made easier.

          Clicking Search establishes what somebody intended to do. It says nothing about whether
          the named person holds that job.
        */
        CandidateAssembly.Reconciled clicked = reconciledWith(
            "Fabricated Person", "Microsoft", "Director", true, true);
        CandidateAssembly.Reconciled notClicked = reconciledWith(
            "Fabricated Person", "Microsoft", "Director", false, false);

        assertEquals(DeterministicConfidence.identity(notClicked, List.of()),
                     DeterministicConfidence.identity(clicked, List.of()),
            "the click must move identity not at all");
        assertEquals(Confidence.HIGH, DeterministicConfidence.intent(clicked));
        assertEquals(Confidence.MEDIUM, DeterministicConfidence.intent(notClicked),
            "and intent is where it belongs");
    }

    private static CandidateAssembly.Reconciled reconciledWith(String name, String company,
                                                               String title, boolean explicitSearch,
                                                               boolean assertedTogether) {
        UUID token = UUID.randomUUID();
        CandidateAssembly.Observed o = observation(1, token, null,
            explicitSearch ? ObservationKind.SEARCH_SUBMITTED : ObservationKind.SNAPSHOT,
            name, company, title, T0);
        return CandidateAssembly.reconcile(List.of(o));
    }

    // ── field reconciliation and conflicts ──────────────────────────────────

    @Test
    @DisplayName("a submitted search outranks a keystroke for every field")
    void anAssertionBeatsAPause() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> subject = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Alan Smithe", "Acme Corp",
                        "Mgr", T0),
            observation(2, token, null, ObservationKind.SEARCH_SUBMITTED, "Alan Smith", "Acme",
                        "Manager", T0.plusSeconds(10)));

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subject);
        assertEquals("Alan Smith", reconciled.value(F_NAME),
            "they pressed search on this one, which is somebody saying 'this is the person'");
        assertTrue(reconciled.explicitSearch());
        assertTrue(reconciled.assertedTogether(),
            "name, employer and title in one submitted search is an assertion of a relationship");
        assertTrue(reconciled.fields().getJsonObject(F_NAME).getString("because")
                       .contains("submitted search"),
            "the provenance says why this value won, because after seven days it is the only "
          + "remaining explanation");
    }

    @Test
    @DisplayName("two incompatible employers are a CONFLICT, not a correction")
    void materiallyDifferentEmployersConflict() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> subject = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Jon Bouchard", "Lasermaxx",
                        "Owner", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Jon Bouchard", "Mazz",
                        "Owner", T0.plusMinutes(2)));

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subject);
        assertTrue(reconciled.conflicted().contains(F_COMPANY),
            "Lasermaxx and Mazz are not variants of one another, so a person decides");
        assertTrue(reconciled.fields().getJsonObject(F_COMPANY).getString("because")
                       .contains("CONFLICT"));
    }

    @Test
    @DisplayName("a half-typed employer is NOT a conflict")
    void anEmployerBeingTypedIsACorrection() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> subject = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Alan Smith", "Lum", "Manager", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Alan Smith", "Lumenwerx",
                        "Manager", T0.plusSeconds(20)));

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subject);
        assertFalse(reconciled.hasConflict(),
            "this is the case findCapturedByNameAndCompany already treats as one employer");
        assertEquals("Lumenwerx", reconciled.value(F_COMPANY));
    }

    @Test
    @DisplayName("a missing employer is not a conflict with a present one")
    void anAbsentValueDisagreesWithNothing() {
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> subject = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Samer Jeha", null,
                        "Salesman", T0),
            observation(2, token, null, ObservationKind.SNAPSHOT, "Samer Jeha", "City of Calgary",
                        "Salesman", T0.plusSeconds(4)));

        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subject);
        assertFalse(reconciled.conflicted().contains(F_COMPANY),
            "somebody mid-form has not reached the field yet, which is not a disagreement");
        assertEquals("City of Calgary", reconciled.value(F_COMPANY));
    }

    // ── the fingerprints, which decide what is paid for twice ───────────────

    @Test
    @DisplayName("the identity fingerprint ignores everything except the observations and fields")
    void theResolutionFingerprintIsStableAcrossStateAndPolicy() {
        /*
          A COMBINED FINGERPRINT WAS SPECIFIED AND REMOVED. One key over the observation ids, the
          candidate revision, the evidence, the policy version, the prompt version and the model
          would mean an admin state change or a policy edit invalidates a PAID identity call -
          which is the exact cost a fingerprint exists to prevent.

          There is nothing in this signature that a state change or a policy edit can reach, and
          this test is what keeps it that way.
        */
        UUID token = UUID.randomUUID();
        List<CandidateAssembly.Observed> subject = List.of(
            observation(1, token, null, ObservationKind.SNAPSHOT, "Alan Smith", "Acme",
                        "Manager", T0));

        String first  = CandidateAssembly.resolutionFingerprint(subject, "model-x", 5);
        String second = CandidateAssembly.resolutionFingerprint(subject, "model-x", 5);
        assertEquals(first, second, "the same question must hit the cache");

        assertNotEquals(first, CandidateAssembly.resolutionFingerprint(subject, "model-x", 6),
            "a prompt edit must MISS the cache, or it serves the old prompt's conclusion");
        assertNotEquals(first, CandidateAssembly.resolutionFingerprint(subject, "model-y", 5),
            "a model change must miss the cache for the same reason");
    }

    @Test
    @DisplayName("a different observation set is a different identity question")
    void addingAnObservationMissesTheCache() {
        UUID token = UUID.randomUUID();
        CandidateAssembly.Observed one = observation(1, token, null, ObservationKind.SNAPSHOT,
            "Alan Smith", "Acme", "Manager", T0);
        CandidateAssembly.Observed two = observation(2, token, null, ObservationKind.SNAPSHOT,
            "Alan Smithe", "Acme", "Manager", T0.plusSeconds(10));

        assertNotEquals(
            CandidateAssembly.resolutionFingerprint(List.of(one), "m", 5),
            CandidateAssembly.resolutionFingerprint(List.of(one, two), "m", 5));
    }

    @Test
    @DisplayName("the research fingerprint depends on the claim and nothing about the candidate")
    void theResearchFingerprintIsScopedToTheClaim() {
        String a = CandidateAssembly.researchFingerprint("person_at_company",
            "alan smith@acme", "m", 5);
        String b = CandidateAssembly.researchFingerprint("person_at_company",
            "alan smith@acme", "m", 5);
        assertEquals(a, b, "the hundredth candidate making this claim reuses the first one's answer");
        assertNotEquals(a, CandidateAssembly.researchFingerprint("person_at_company",
            "alan smith@beacon", "m", 5));
    }

    // ── normalisation, which every stage has to agree on ────────────────────

    @Test
    @DisplayName("accents are stripped so one spelling is not two identities")
    void normalisationUnaccentsBeforeComparing() {
        assertEquals(normalize("Zieminín"), normalize("Zieminin"),
            "the suppression index is built on the stored normalised value, so the Java check has "
          + "to agree with PostgreSQL's unaccent exactly or a suppressed name passes one and "
          + "fails the other");
        assertEquals("alan smith", normalize("  Alan   SMITH "));
    }

    @Test
    @DisplayName("two different first names are never variants, whatever the surname does")
    void theIdentityGuardIsNotNegotiable() {
        assertFalse(nameVariantCandidate("tina john", "sarah john"));
        assertFalse(nameVariantCandidate("samer jeha", "tina john"));
        assertTrue(nameVariantCandidate("jon bouch", "jon bouchard"));
        assertTrue(nameVariantCandidate("alan ziemianin", "alan zaimiani"));
    }

    // ── helper ───────────────────────────────────────────────────────────────

    private static CandidateAssembly.Observed observation(long id, UUID token, UUID attempt,
                                                          ObservationKind kind, String name,
                                                          String company, String title,
                                                          OffsetDateTime at) {
        boolean asserts = kind.asserts() && name != null && !name.isBlank()
            && company != null && !company.isBlank() && title != null && !title.isBlank();
        return new CandidateAssembly.Observed(id, token, attempt, kind, name, company, title,
            "CA", "ON", null, null, at,
            normalize(name), normalize(company), normalize(title), asserts);
    }
}
