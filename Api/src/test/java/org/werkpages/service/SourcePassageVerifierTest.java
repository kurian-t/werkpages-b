package org.werkpages.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What turns a search result into evidence, driven without a network.
 *
 * <h2>The rule being tested</h2>
 *
 * <p>A positive finding must carry a passage <b>retrieved from the page</b> that names the person
 * beside the employer. The example that forced it: an article mentioning a company called Generac,
 * a person called Jonathan Smith and a Director of Engineering establishes <b>none</b> of the three
 * relationships between them, and a model summarising it as "supports the submission" produces a
 * row no later check can tell from a real one.
 *
 * <p>{@code extract} is the whole of that rule, and it is package-private precisely so this can
 * drive it on a fixed document. A rule only reachable through an HTTP call is a rule nobody tests.
 */
class SourcePassageVerifierTest {

    private static final String PAGE = """
        <html><head><title>Acme Logistics</title>
        <style>.x{color:red}</style><script>var who="Jane Okafor";</script></head>
        <body>
        <h1>Leadership</h1>
        <p>Acme Logistics today announced that <b>Jane&nbsp;Okafor</b> has been appointed
        Director of Operations, reporting to the chief executive.</p>
        <p>Separately, Helene Dubois joined the board.</p>
        </body></html>
        """;

    @Test
    @DisplayName("a passage naming the person beside the employer is the evidence")
    void matched() {
        SourcePassageVerifier.Passage p = SourcePassageVerifier.extract(
            SourcePassageVerifier.stripMarkup(PAGE), "Jane Okafor", "Acme Logistics", 200);

        assertTrue(p.verified());
        assertEquals(SourcePassageVerifier.FETCHED_AND_MATCHED, p.how());
        assertTrue(p.passage().contains("Jane Okafor"), p.passage());
        assertTrue(p.passage().contains("Director of Operations"),
            "the window is what makes a title correction checkable: " + p.passage());
    }

    /**
     * The name is joined across markup, which is why {@code stripMarkup} collapses whitespace.
     *
     * <p>"Jane&nbsp;Okafor" inside a {@code <b>} is how a name actually appears in a page, and a
     * verifier that matched only on the literal typed string would report {@code subject_absent}
     * for a page that names them perfectly clearly.
     */
    @Test
    @DisplayName("markup and entities between the words of a name do not hide it")
    void markupDoesNotHideTheName() {
        String text = SourcePassageVerifier.stripMarkup(PAGE);
        assertTrue(text.contains("Jane Okafor"), text);
        assertFalse(text.contains("var who"), "script bodies are not readable text");
        assertFalse(text.contains("color:red"), "nor are style bodies");
        assertFalse(text.contains("<"), "no tags survive");
    }

    @Test
    @DisplayName("a page that does not name the person establishes nothing")
    void subjectAbsent() {
        SourcePassageVerifier.Passage p = SourcePassageVerifier.extract(
            SourcePassageVerifier.stripMarkup(PAGE), "Jonathan Smith", "Acme Logistics", 200);

        assertFalse(p.verified());
        assertNull(p.passage());
        assertEquals(SourcePassageVerifier.SUBJECT_ABSENT, p.how());
    }

    /**
     * THE CASE THE WHOLE CLASS EXISTS FOR.
     *
     * <p>Both names are on the page. They are about different people, in different paragraphs, and
     * the only thing connecting them is that somebody searched for one and found the other. A
     * verifier that asked "do both strings appear" would corroborate this.
     */
    @Test
    @DisplayName("a company's staff list does not corroborate every name on it")
    void relationshipAbsent() {
        StringBuilder staffList = new StringBuilder("Acme Logistics - our people. ");
        for (int i = 0; i < 40; i++) {
            staffList.append("Person Number").append(i).append(", a colleague of ours. ");
        }
        staffList.append("Helene Dubois, who joined recently.");

        SourcePassageVerifier.Passage p = SourcePassageVerifier.extract(
            staffList.toString(), "Helene Dubois", "Acme Logistics", 200);

        assertFalse(p.verified(),
            "the employer is in the header, 900 characters away from the name, and the page says "
          + "nothing about the two together");
        assertEquals(SourcePassageVerifier.RELATIONSHIP_ABSENT, p.how());
    }

    @Test
    @DisplayName("an employer named in the same sentence is near enough")
    void proximityAccepted() {
        SourcePassageVerifier.Passage p = SourcePassageVerifier.extract(
            "In other news, Helene Dubois was named head of research at Acme Logistics in June.",
            "Helene Dubois", "Acme Logistics", 200);

        assertTrue(p.verified());
        assertEquals(SourcePassageVerifier.FETCHED_AND_MATCHED, p.how());
    }

    /**
     * No employer to check against means the name alone decides.
     *
     * <p>This is the {@code person_at_company} claim with a blank employer, which cannot be
     * researched at all - {@code researchPersonAtCompany} returns early - so it is here only to
     * pin that the method does not throw on a null and does not silently refuse everything.
     */
    @Test
    @DisplayName("with no employer given, the name alone is the test")
    void noEmployer() {
        SourcePassageVerifier.Passage p = SourcePassageVerifier.extract(
            "Helene Dubois was appointed last week.", "Helene Dubois", null, 200);
        assertTrue(p.verified());
    }

    @Test
    @DisplayName("a blank subject is not something to look for")
    void blankSubject() {
        SourcePassageVerifier.Passage p = SourcePassageVerifier.extract(
            "anything at all", "   ", "Acme", 200);
        assertFalse(p.verified());
        assertEquals(SourcePassageVerifier.NOT_ATTEMPTED, p.how());
    }

    /**
     * The SSRF guard, on the two cases a reader can check without naming a host.
     *
     * <p>A URL from a search tool is not attacker-chosen, but it is not ours either, and an
     * internal service is not a source. Localhost and a blank host are asserted here; the private
     * ranges and the carrier-grade NAT block are in the method and are not asserted against a
     * live resolver, because a test that depends on DNS is a test that fails on a train.
     */
    @Test
    @DisplayName("loopback and an unresolvable host are refused before any request leaves")
    void addressesRefused() {
        assertFalse(SourcePassageVerifier.publiclyRoutable("localhost"));
        assertFalse(SourcePassageVerifier.publiclyRoutable("127.0.0.1"));
        assertFalse(SourcePassageVerifier.publiclyRoutable("169.254.169.254"),
            "the cloud metadata address, which is the oldest trick there is");
        assertFalse(SourcePassageVerifier.publiclyRoutable("10.0.0.5"));
        assertFalse(SourcePassageVerifier.publiclyRoutable("192.168.1.1"));
        assertFalse(SourcePassageVerifier.publiclyRoutable("100.80.0.1"),
            "carrier-grade NAT, which isSiteLocalAddress does not cover");
        assertFalse(SourcePassageVerifier.publiclyRoutable(""));
        assertFalse(SourcePassageVerifier.publiclyRoutable(null));
    }
}
