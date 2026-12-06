package org.werkpages.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The value-level hard gates, against the inputs they exist for.
 *
 * <p>Each case names the {@code ManagerAutoReviewService.firstGate} branch it mirrors. That
 * coupling is documentary, not mechanical: this file cannot detect a change made in firstGate, and
 * {@link DiscoveryGate}'s own javadoc says so rather than implying a parity it does not have.
 *
 * <p>What it does hold is that the rules here keep doing what they are documented to do, which is
 * the half that changes when somebody edits this class.
 */
@DisplayName("The candidate hard gates")
class DiscoveryGateTest {

    @Test
    @DisplayName("a name with an address or a link is refused by code, not left to judgement")
    void contactDetailsUnderANameAreAPrivacyLeak() {
        // firstGate: name_contains_contact_details
        assertRefused("name_contains_contact_details", "alan@example.com", "Manager");
        assertRefused("name_contains_contact_details", "Alan https://x.test", "Manager");
        assertRefused("name_contains_contact_details", "Alan www.example.com", "Manager");
    }

    @Test
    @DisplayName("a blank or absurdly long name is refused")
    void nameLengthIsBounded() {
        // firstGate: name_length
        assertRefused("name_length", "   ", "Manager");
        assertRefused("name_length", "A".repeat(121), "Manager");
    }

    @Test
    @DisplayName("control characters in a name or a title are machine output")
    void controlCharactersAreRefused() {
        // firstGate: control_characters
        assertRefused("control_characters", "Alan\u0007Smith", "Manager");
        assertRefused("control_characters", "Alan Smith", "Man\u0001ager");
    }

    @Test
    @DisplayName("a name that is mostly not letters is refused, and an accented one is not")
    void lettersAreCountedUnicodeAware() {
        // firstGate: name_mostly_not_letters
        assertRefused("name_mostly_not_letters", "123 456 789 0", "Manager");
        assertNull(DiscoveryGate.checkValues("Zoë Ziemianín", "Manager"),
            "[[:alpha:]] is locale-aware on a UTF-8 database, and Character.isLetter is the Java "
          + "equivalent: accented names pass on both sides");
    }

    @Test
    @DisplayName("an ordinary name and title pass")
    void theCommonCasePasses() {
        assertNull(DiscoveryGate.checkValues("Alan Smith", "Food and Beverage Manager"));
        assertNull(DiscoveryGate.checkValues("Jon Bouchard", "Owner"));
    }

    @Test
    @DisplayName("a missing employer and country do NOT refuse the candidate")
    void thePartialValidatorIsTheRightOne() {
        /*
          NameValidator.validate requires a company and a country and refuses the submission for a
          field that was not filled in. Using it here refused EVERY candidate the pipeline built,
          silently, and read as the pipeline doing nothing at all - ten integration tests reported
          zero candidates where they expected one.

          validatePartial holds the name to exactly the same standard and checks the optional
          fields only when they are present, which is what it was written for.
        */
        assertNull(DiscoveryGate.checkValues("Alan Smith", null),
            "somebody who typed a name but no title has still told us about a person");
    }

    private static void assertRefused(String expectedReason, String name, String title) {
        DiscoveryGate.Refusal refusal = DiscoveryGate.checkValues(name, title);
        assertNotNull(refusal, "expected a refusal for name=\"" + name + "\"");
        assertEquals(expectedReason, refusal.reason());
        assertNotNull(refusal.detail());
        assertFalse(refusal.detail().isBlank(), "a refusal with no stated reason is unreviewable");
    }
}
