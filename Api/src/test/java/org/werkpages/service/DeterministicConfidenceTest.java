package org.werkpages.service;

import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.werkpages.service.DiscoveryTypes.*;

/**
 * The free confidence scorer, and the one property that must never be true of it.
 *
 * <p>It exists because without it the pipeline is inert: every candidate starts at LOW on all five,
 * the publication gate requires HIGH identity and intent, and nothing can ever publish however much
 * evidence arrives.
 */
@DisplayName("Confidences derived from what code can establish")
class DeterministicConfidenceTest {

    @Test
    @DisplayName("ten sessions of a fabricated identity score EXACTLY what one does")
    void repetitionIsNowhereInTheIdentityScore() {
        /*
          THE PROPERTY THE WHOLE CLASS IS FOR. The episode token is per-tab, so somebody can clear
          sessionStorage and resubmit a fabricated identity as many times as they like. An earlier
          revision had repetition raise identity confidence "legitimately" while the publication
          gate required high identity confidence, which leaves an indirect path to publication for
          anybody willing to search their own fabrication ten times.

          This asserts the absence of that path by construction: the scorer is not even given a
          session count, so there is nothing for it to read.
        */
        CandidateAssembly.Reconciled once = reconciled("Fabricated Person", "Microsoft",
            "Director", Set.of(), true, true, 1);
        CandidateAssembly.Reconciled tenTimes = reconciled("Fabricated Person", "Microsoft",
            "Director", Set.of(), true, true, 10);

        assertEquals(DeterministicConfidence.identity(once, List.of()),
                     DeterministicConfidence.identity(tenTimes, List.of()),
            "insisting gets you investigated sooner, not published");
    }

    @Test
    @DisplayName("a clean asserted name with nothing near it is HIGH identity")
    void anUnambiguousAssertedSubjectResolves() {
        assertEquals(Confidence.HIGH, DeterministicConfidence.identity(
            reconciled("Alan Smith", "Acme Corp", "Manager", Set.of(), true, true, 1),
            List.of()));
    }

    @Test
    @DisplayName("something near the name that is NOT a variant drops identity to MEDIUM")
    void anAmbiguityIsNotSettledByCode() {
        /*
          John Lee and John Leeman at one employer. Retrieved together, which is correct, and code
          must not then claim to know whether they are one person: that is exactly the question the
          metered resolver is paid to answer, with the whole retrieved set in view.
        */
        Row nearby = mock(Row.class);
        when(nearby.getString("n_name")).thenReturn("john leeman");

        assertEquals(Confidence.MEDIUM, DeterministicConfidence.identity(
            reconciled("John Lee", "Microsoft", "Engineering Manager", Set.of(), true, true, 1),
            List.of(nearby)));
    }

    @Test
    @DisplayName("Rohini Pra beside Rohini Prabhakar is MEDIUM: a prefix is not a conclusion")
    void aPrefixIsTheAmbiguityTheResolverIsFor() {
        Row longer = mock(Row.class);
        when(longer.getString("n_name")).thenReturn("rohini prabhakar");

        assertEquals(Confidence.MEDIUM, DeterministicConfidence.identity(
            reconciled("Rohini Pra", "Acme", "Lead", Set.of(), true, true, 1),
            List.of(longer)),
            "retrieved together, and the identity decision is made by something that can weigh "
          + "how many observations show each form");
    }

    @Test
    @DisplayName("a spelling variant nearby does NOT make it ambiguous")
    void aVariantIsNotAnAmbiguity() {
        Row variant = mock(Row.class);
        when(variant.getString("n_name")).thenReturn("alan zaimiani");

        assertEquals(Confidence.HIGH, DeterministicConfidence.identity(
            reconciled("Alan Ziemianin", "hob nob", "Food and Beverage Manager",
                       Set.of(), true, true, 1),
            List.of(variant)));
    }

    @Test
    @DisplayName("a name conflict or a one-token name is LOW identity")
    void theTwoWaysIdentityStaysLow() {
        assertEquals(Confidence.LOW, DeterministicConfidence.identity(
            reconciled("Alan Smith", "Acme", "Manager", Set.of(F_NAME), true, true, 1), List.of()),
            "a conflict means the values are not variants of one another");
        assertEquals(Confidence.LOW, DeterministicConfidence.identity(
            reconciled("Cher", "Acme", "Manager", Set.of(), true, true, 1), List.of()),
            "a single token is not a person this product publishes a profile for");
    }

    @Test
    @DisplayName("a bare keystroke is a resolved subject nobody asked for, so INTENT holds it")
    void aSnapshotIsHeldByIntentRatherThanIdentity() {
        /*
          THIS ASSERTION REVERSED, DELIBERATELY. It used to read LOW identity for a candidate built
          only from snapshots, which is how one Search click came to raise identity to HIGH - the
          two were the same switch.

          A snapshot of an unambiguous two-token name IS a resolved subject: we know who it is
          about. What we do not know is whether anybody meant it, and that is intent, which stays
          MEDIUM and blocks every policy's publication gate on its own.
        */
        CandidateAssembly.Reconciled snapshotOnly =
            reconciled("Alan Smith", "Acme", "Manager", Set.of(), false, false, 1);

        assertEquals(Confidence.HIGH, DeterministicConfidence.identity(snapshotOnly, List.of()),
            "the subject is resolved: identity measures resolution, not deliberateness");
        assertEquals(Confidence.MEDIUM, DeterministicConfidence.intent(snapshotOnly),
            "and intent is what refuses to publish it");
    }

    @Test
    @DisplayName("employment is NEVER high from the free stages")
    void employmentIsTheContestableFact() {
        /*
          The only things code can establish are that an employer was named, that it resolves to a
          real row, and that somebody asserted the relationship. None of those is evidence that the
          person holds the job, which is exactly why C+ is plausibility-based publication rather
          than verification.
        */
        for (boolean companyResolved : new boolean[]{true, false}) {
            assertNotEquals(Confidence.HIGH, DeterministicConfidence.employment(
                reconciled("Alan Smith", "Acme Corp", "Manager", Set.of(), true, true, 9),
                companyResolved));
        }
        assertEquals(Confidence.MEDIUM, DeterministicConfidence.employment(
            reconciled("Alan Smith", "Acme Corp", "Manager", Set.of(), true, true, 1), true));
    }

    @Test
    @DisplayName("exactly one live match is HIGH duplicate; two is MEDIUM, not more certain")
    void twoMatchesIsLessCertainNotMore() {
        Row one = liveManager("alan smith", "acme corp");
        assertEquals(Confidence.HIGH, DeterministicConfidence.duplicate(
            reconciled("Alan Smith", "Acme Corp", "Manager", Set.of(), true, true, 1),
            List.of(one)));

        assertEquals(Confidence.MEDIUM, DeterministicConfidence.duplicate(
            reconciled("John Smith", "Microsoft", "Manager", Set.of(), true, true, 1),
            List.of(liveManager("john smith", "microsoft"),
                    liveManager("john smith", "microsoft"))),
            "HIGH would route this to automatic association, closing the candidate against one of "
          + "two live profiles that already carry ratings");
    }

    @Test
    @DisplayName("a title that is one word repeated is LOW")
    void noiseIsNotATitle() {
        assertEquals(Confidence.LOW, DeterministicConfidence.title(
            reconciled("Alan Smith", "Acme", "Director Director", Set.of(), true, true, 1)));
        assertEquals(Confidence.HIGH, DeterministicConfidence.title(
            reconciled("Alan Smith", "Acme", "Head of Regional Catering Operations",
                       Set.of(), true, true, 1)),
            "free text is accepted, because plenty of real titles are company-specific");
    }

    @Test
    @DisplayName("an abandoned but complete form is MEDIUM intent, not LOW")
    void somebodyWhoChangedTheirMindIsStillAVisitor() {
        assertEquals(Confidence.MEDIUM, DeterministicConfidence.intent(
            reconciled("Alan Smith", "Acme Corp", "Manager", Set.of(), false, false, 1)),
            "they filled it in and pressed nothing, which is a real visitor rather than noise - "
          + "and keeping that is not the same as publishing it");
        assertEquals(Confidence.LOW, DeterministicConfidence.intent(
            reconciled("Alan Smith", null, null, Set.of(), false, false, 1)));
    }

    // ── the merge ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("the resolver may settle a MEDIUM, and may never rescue a LOW")
    void theResolverAnswersTheQuestionItWasAsked() {
        Confidences free = new Confidences(Confidence.MEDIUM, Confidence.MEDIUM, Confidence.HIGH,
                                           Confidence.LOW, Confidence.HIGH);
        Confidences resolverSaysHigh = new Confidences(Confidence.HIGH, Confidence.HIGH,
                                                       Confidence.HIGH, Confidence.LOW,
                                                       Confidence.HIGH);

        assertEquals(Confidence.HIGH,
            DeterministicConfidence.mergeWithResolver(free, resolverSaysHigh).identity(),
            "MEDIUM is precisely the verdict the free stages return when they found an ambiguity "
          + "they cannot settle, and settling it is what the resolver is paid for");

        Confidences lowFree = new Confidences(Confidence.LOW, Confidence.LOW, Confidence.HIGH,
                                              Confidence.LOW, Confidence.HIGH);
        assertEquals(Confidence.LOW,
            DeterministicConfidence.mergeWithResolver(lowFree, resolverSaysHigh).identity(),
            "LOW means a conflict, a one-token name or no assertion, and none of those is a "
          + "question about which of several candidates is meant");
    }

    @Test
    @DisplayName("the resolver cannot raise employment, and cannot lower a duplicate")
    void theResolverIsKeptAwayFromTheTwoThingsItMustNotDecide() {
        Confidences free = new Confidences(Confidence.HIGH, Confidence.LOW, Confidence.HIGH,
                                           Confidence.HIGH, Confidence.HIGH);
        Confidences resolver = new Confidences(Confidence.HIGH, Confidence.HIGH, Confidence.HIGH,
                                               Confidence.LOW, Confidence.HIGH);

        Confidences merged = DeterministicConfidence.mergeWithResolver(free, resolver);
        assertEquals(Confidence.LOW, merged.employment(),
            "employment is decided by evidence and policy: letting a model raise it would route "
          + "round the publication gate rather than passing through it");
        assertEquals(Confidence.HIGH, merged.duplicate(),
            "the free check is a string equality on name and employer, and a model disagreeing "
          + "with it is not a reason to publish a second profile for somebody who already has one");
    }

    @Test
    @DisplayName("no stored resolver answer leaves the free score alone")
    void anAbsentAnswerIsNotANegativeAnswer() {
        Confidences free = new Confidences(Confidence.HIGH, Confidence.MEDIUM, Confidence.HIGH,
                                           Confidence.LOW, Confidence.HIGH);
        assertEquals(Confidence.HIGH,
            DeterministicConfidence.mergeWithResolver(free, null).identity(),
            "reading an empty confidences object as all-LOW would pin identity at LOW forever, "
          + "which is the inert pipeline this class exists to avoid");
    }

    // ── fixtures ────────────────────────────────────────────────────────────

    private static CandidateAssembly.Reconciled reconciled(String name, String company,
                                                           String title, Set<String> conflicts,
                                                           boolean explicitSearch,
                                                           boolean assertedTogether,
                                                           int observationCount) {
        JsonObject fields = new JsonObject();
        if (name != null)    fields.put(F_NAME,    Field.of(name, "observation:1", "t").toJson());
        if (company != null) fields.put(F_COMPANY, Field.of(company, "observation:1", "t").toJson());
        if (title != null)   fields.put(F_TITLE,   Field.of(title, "observation:1", "t").toJson());
        return new CandidateAssembly.Reconciled(fields, new LinkedHashSet<>(conflicts),
            assertedTogether, explicitSearch, null, null, observationCount);
    }

    private static Row liveManager(String normalizedName, String normalizedCompany) {
        Row row = mock(Row.class);
        when(row.getString("n_name")).thenReturn(normalizedName);
        when(row.getString("n_company")).thenReturn(normalizedCompany);
        return row;
    }
}
