package org.werkpages.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The line between correcting a title and rewriting a different job.
 *
 * <h2>Why this test matters more than its size suggests</h2>
 *
 * <p>Getting it wrong in one direction costs nothing: a change is escalated to a person who
 * applies it in a second. Getting it wrong in the other erases a job. "Analyst" becomes "Senior
 * Analyst", the earlier role disappears, and every rating filed against it is now attributed to a
 * job the person held later, silently, with an audit row calling it a correction.
 *
 * <h2>The rule under test</h2>
 *
 * <p>Token multisets equal, after case, punctuation and filler words are removed and
 * <em>unambiguous</em> abbreviations are expanded. So the only automatic equivalences are
 * differences of form; every difference of content is escalated.
 *
 * <p>The misleading near-matches below are the reason the previous rule was replaced. It allowed
 * "every word of the shorter title matches a word of the longer", which lets the longer carry
 * extra words, and the extra words are the job.
 */
class TitleEquivalenceTest {

    // ── the same role, described differently ─────────────────────────────────

    @Test
    @DisplayName("word order, punctuation and filler words are not a difference")
    void formOnly() {
        assertTrue(TitleEquivalence.sameRole("Director of Operations", "Operations Director"));
        assertTrue(TitleEquivalence.sameRole("Head of Engineering", "Engineering Head"));
        assertTrue(TitleEquivalence.sameRole("Manager, Finance", "Finance Manager"));
        assertTrue(TitleEquivalence.sameRole("Vice-President, Sales", "Vice President of Sales"));
        assertTrue(TitleEquivalence.sameRole("store manager", "Store Manager"));
    }

    @Test
    @DisplayName("an abbreviation with exactly one reading is the thing it abbreviates")
    void unambiguousExpansions() {
        assertTrue(TitleEquivalence.sameRole("Ops Director", "Director of Operations"));
        assertTrue(TitleEquivalence.sameRole("VP Engineering", "Vice President of Engineering"));
        assertTrue(TitleEquivalence.sameRole("Sr Analyst", "Senior Analyst"));
        assertTrue(TitleEquivalence.sameRole("HR Manager", "Human Resources Manager"));
        assertTrue(TitleEquivalence.sameRole("IT Director", "Information Technology Director"));
        assertTrue(TitleEquivalence.sameRole("Comms Director", "Communications Director"));
        assertTrue(TitleEquivalence.sameRole("CTO", "Chief Technology Officer"));
    }

    // ── the misleading near-matches, which are the point ─────────────────────

    /**
     * THE CASE THIS REWRITE WAS RAISED AGAINST. Every pair here was called the same role by the
     * containment rule, and every one is a different job.
     */
    @Test
    @DisplayName("an added department, qualifier or region is a different job")
    void extraWordsAreTheJob() {
        assertFalse(TitleEquivalence.sameRole("Director of Operations",
                                              "Director of Sales Operations"),
            "the example this rule was raised against");
        assertFalse(TitleEquivalence.sameRole("Head of Engineering",
                                              "Head of Platform Engineering"));
        assertFalse(TitleEquivalence.sameRole("Marketing Manager", "Product Marketing Manager"));
        assertFalse(TitleEquivalence.sameRole("Store Manager", "Store Manager, Northeast"));
        assertFalse(TitleEquivalence.sameRole("Director of Finance",
                                              "Director of Finance and Operations"));
    }

    /**
     * THE PROMOTION GUARD, which is now implied by equality rather than a separate rule: a rank
     * word is a token like any other, so a title that gains one differs.
     */
    @Test
    @DisplayName("a seniority word added or removed is a different job")
    void seniorityIsNeverACorrection() {
        assertFalse(TitleEquivalence.sameRole("Analyst", "Senior Analyst"),
            "this is the promotion; correcting it erases the analyst role and its ratings");
        assertFalse(TitleEquivalence.sameRole("Engineer", "Principal Engineer"));
        assertFalse(TitleEquivalence.sameRole("Manager", "Senior Manager"));
        assertFalse(TitleEquivalence.sameRole("Operations Manager", "Operations Director"),
            "manager and director are not two spellings of one job");
        assertFalse(TitleEquivalence.sameRole("Vice President of Sales",
                                              "Senior Vice President of Sales"));
        assertFalse(TitleEquivalence.sameRole("Director of Finance", "Deputy Director of Finance"));
    }

    @Test
    @DisplayName("an acting or interim marker is a different arrangement")
    void actingAndInterim() {
        assertFalse(TitleEquivalence.sameRole("Head of Legal", "Interim Head of Legal"));
        assertFalse(TitleEquivalence.sameRole("Chief Executive Officer",
                                              "Acting Chief Executive Officer"));
    }

    @Test
    @DisplayName("a different department is a different job")
    void departmentIsNeverACorrection() {
        assertFalse(TitleEquivalence.sameRole("Director of Operations",
                                              "Director of Engineering"));
        assertFalse(TitleEquivalence.sameRole("HR Manager", "Finance Manager"));
        assertFalse(TitleEquivalence.sameRole("CTO", "CEO"));
        assertFalse(TitleEquivalence.sameRole("Chief Financial Officer",
                                              "Chief Operating Officer"));
    }

    // ── ambiguous abbreviations are left alone, not guessed ──────────────────

    /**
     * An abbreviation with more than one reading expands to nothing, so the title is equivalent to
     * nothing and the change goes to a person.
     *
     * <p><b>AVP is the one this product has already got wrong.</b> V49's normalizer resolved it to
     * "assistant vice president" and silently merged Assistant and Associate Vice President, which
     * are different jobs; the replacement returns both readings so a person can say which they
     * meant. Expanding it here would reintroduce exactly that defect with a rating attached.
     */
    @Test
    @DisplayName("an ambiguous abbreviation is left unexpanded rather than guessed")
    void ambiguousAbbreviationsAreNotGuessed() {
        assertFalse(TitleEquivalence.sameRole("AVP Sales",
                                              "Assistant Vice President of Sales"),
            "AVP is Assistant or Associate, and V49 already merged those two by guessing");
        assertFalse(TitleEquivalence.sameRole("AVP Sales",
                                              "Associate Vice President of Sales"));
        assertFalse(TitleEquivalence.sameRole("PM", "Project Manager"),
            "project, product or programme manager");
        assertFalse(TitleEquivalence.sameRole("PM", "Product Manager"));
        assertFalse(TitleEquivalence.sameRole("BA", "Business Analyst"));
        assertFalse(TitleEquivalence.sameRole("Eng Manager", "Engineering Manager"),
            "engineering or engineer: Eng Manager and Sr Eng want different expansions");
        assertFalse(TitleEquivalence.sameRole("Admin Manager", "Administration Manager"),
            "administration, administrative or administrator");
    }

    /**
     * A blank title is not equivalent to anything, including another blank.
     *
     * <p>Answering yes for two blanks would be harmless; answering yes for blank against a value
     * would let a correction from nothing to something pass as a spelling fix, which is how a title
     * a model invented reaches a profile. One rule covers both.
     */
    @Test
    @DisplayName("nothing is equivalent to a blank title")
    void blanksAreNotEquivalent() {
        assertFalse(TitleEquivalence.sameRole(null, "Manager"));
        assertFalse(TitleEquivalence.sameRole("", "Manager"));
        assertFalse(TitleEquivalence.sameRole("Manager", "   "));
        assertFalse(TitleEquivalence.sameRole(null, null));
        assertFalse(TitleEquivalence.sameRole("...", "Manager"),
            "punctuation alone tokenises to nothing, which is a blank");
    }

    /** A repeated word is a difference like any other, which is why this is a multiset. */
    @Test
    @DisplayName("a repeated word counts")
    void multisetNotSet() {
        assertFalse(TitleEquivalence.sameRole("Manager of Managers", "Manager"));
        assertTrue(TitleEquivalence.sameRole("Manager of Managers", "Managers Manager"));
    }
}
