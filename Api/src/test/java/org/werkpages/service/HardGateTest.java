package org.werkpages.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The four value-level hard gates, now in one implementation reached by both callers.
 *
 * <h2>What this covers that {@code DiscoveryGateTest} does not</h2>
 *
 * <p>{@code DiscoveryGateTest} drives {@link DiscoveryGate#checkValues}, which adds
 * {@link NameValidator} on top. This drives {@link HardGate} directly, which is what
 * {@code ManagerAutoReviewService.firstGate} now runs on the live submission path, so a change
 * here that would alter whether a real submission is judged fails a test naming that consequence.
 *
 * <p>The journey-level half is in {@code ManagerAutoReviewIntegrationTest}: a unit test proves the
 * rule, and only an integration test proves {@code firstGate} still applies it to a real row,
 * still returns the same reason string, and still spends nothing when it refuses.
 */
class HardGateTest {

    @Test
    @DisplayName("a blank name, however it is spelled blank")
    void blankNames() {
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues(null, null).reason());
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues("", null).reason());
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues("   ", null).reason());
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues("\t\n ", null).reason());
    }

    /**
     * The raw length, which is the SQL's reading and is now both paths'.
     *
     * <p>{@code LENGTH(m.name) > 120} measured the stored string. {@code DiscoveryGate} trimmed
     * first, so a 118-character name with four trailing spaces passed there and was refused on the
     * submission path - the same input, two answers. Unifying on the stricter reading is the safe
     * direction, and this pins it so nobody tidies it back.
     */
    @Test
    @DisplayName("120 characters is measured on the raw string, trailing spaces included")
    void lengthIsRaw() {
        assertNull(HardGate.checkValues("Q".repeat(120), null), "exactly 120 is a name");
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues("Q".repeat(121), null).reason());
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues("Q".repeat(118) + "    ", null)
                                                    .reason(),
            "118 plus four spaces is 122 raw, which is what the SQL counted");
    }

    @Test
    @DisplayName("control characters, in the name or in the title")
    void controlCharacters() {
        assertEquals(HardGate.CONTROL_CHARACTERS,
                     HardGate.checkValues("Dale\u0007Winterbourne", null).reason());
        assertEquals(HardGate.CONTROL_CHARACTERS,
                     HardGate.checkValues("Dale Winterbourne", "Man\u0000ager").reason());
        assertNull(HardGate.checkValues("Dale Winterbourne", "Operations Manager"));
    }

    /**
     * A link ANYWHERE in the name, not only as the whole of it.
     *
     * <p>The SQL operator was {@code ~*}, which searches. The obvious Java translation is
     * {@code String.matches}, which anchors, and the difference is that "Jane www.example.com
     * Smith" passes an anchored match. Pinned because that is the bug a reader would introduce
     * while making this look tidier.
     */
    @Test
    @DisplayName("an address or a link, wherever in the name it sits")
    void contactDetails() {
        assertEquals(HardGate.CONTACT_DETAILS, HardGate.checkValues("dale@acme.com", null).reason());
        assertEquals(HardGate.CONTACT_DETAILS,
                     HardGate.checkValues("Jane www.example.com Smith", null).reason());
        assertEquals(HardGate.CONTACT_DETAILS,
                     HardGate.checkValues("see https://example.com/jane", null).reason());
        assertEquals(HardGate.CONTACT_DETAILS,
                     HardGate.checkValues("HTTP://EXAMPLE.COM Jane", null).reason(),
            "the SQL operator was case-insensitive");
    }

    @Test
    @DisplayName("fewer than half letters is keyboard noise, not a name")
    void mostlyNotLetters() {
        assertEquals(HardGate.MOSTLY_NOT_LETTERS,
                     HardGate.checkValues("4412 ///// 8899", null).reason());
        assertEquals(HardGate.MOSTLY_NOT_LETTERS,
                     HardGate.checkValues("--- ... ---a", null).reason());
    }

    /**
     * THE GUARD ON THE JUNK GATE, and the reason it is a loop rather than one case.
     *
     * <p>A rule reading "mostly letters" is one bad character class away from refusing every name
     * with a diacritic, and the people it would refuse are exactly the ones least able to tell
     * that it happened. Two such faults have already been found in the SQL version: the Unicode
     * property syntax PostgreSQL rejects outright, and a hand-written control-character range that
     * matched any name containing a 'u'.
     */
    @Test
    @DisplayName("ordinary names with apostrophes, hyphens and accents pass every rule")
    void ordinaryNamesPass() {
        for (String name : new String[] {
                "Zoë O'Brien", "José Ñuñez", "Anne-Marie Dubois", "Seán Ó Cléirigh",
                "Łukasz Wiśniewski", "Ayşe Gül", "Nguyễn Thị Hoa", "Björn Åkesson",
                "D'Angelo Russell", "Mary-Jane Watson-Parker" }) {
            assertNull(HardGate.checkValues(name, "Operations Manager"), name + " must pass");
        }
    }

    /**
     * The order, which is part of the contract rather than an implementation detail.
     *
     * <p>A submission tripping several rules has always reported the most important one, and an
     * operator reading a changed reason for an unchanged submission has no way of knowing why.
     */
    @Test
    @DisplayName("the first rule that applies is the one reported")
    void orderIsFixed() {
        // Blank beats everything, including a control character in the title.
        assertEquals(HardGate.NAME_LENGTH, HardGate.checkValues(" ", "a\u0007b").reason());
        // A control character beats an email address.
        assertEquals(HardGate.CONTROL_CHARACTERS,
                     HardGate.checkValues("a\u0007b@acme.com", null).reason());
        // An email address beats mostly-not-letters.
        assertEquals(HardGate.CONTACT_DETAILS, HardGate.checkValues("4@4 ////", null).reason());
    }

    /**
     * NameValidator is NOT part of the shared gate, and that is deliberate.
     *
     * <p>Adding it to {@code firstGate} would be a new refusal on a live product: submissions
     * accepted today would start being rejected. So it stays on the discovery path, where there is
     * no established behaviour to break, and this test pins the boundary so a later tidy-up does
     * not quietly move it.
     */
    @Test
    @DisplayName("a one-token name passes HardGate and is refused by DiscoveryGate")
    void nameValidatorIsNotShared() {
        assertNull(HardGate.checkValues("Madonna", "Singer"),
            "the four structural rules have nothing to say about a single-token name");
        DiscoveryGate.Refusal discovery = DiscoveryGate.checkValues("Madonna", "Singer");
        assertNotNull(discovery, "the discovery path adds NameValidator and refuses it");
        assertEquals("name_validator", discovery.reason());
    }
}
