package org.werkpages.service;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Whether two job titles describe the SAME ROLE, or a different one.
 *
 * <h2>The question this answers, and why it has to be code</h2>
 *
 * <p>Research comes back saying somebody's title is "Director of Operations" where the
 * observations said "Ops Director". Applying that is a correction. Research comes back saying
 * "Senior Analyst" where the observations said "Analyst", and applying <em>that</em> would rewrite
 * a promotion as an error in the historical title: two real jobs, one of them erased, and every
 * rating filed against the first silently reattributed to a job the person held later.
 *
 * <h2>The rule: the same words, in any order, after unambiguous expansion</h2>
 *
 * <p>Two titles are the same role when their token multisets are EQUAL once case, punctuation and
 * filler words are removed and unambiguous abbreviations are expanded. Nothing else.
 *
 * <p>So the only automatic equivalences are differences of <b>form</b>: word order, punctuation,
 * case, and an abbreviation with exactly one reading. Those are normalisation. Every difference of
 * <b>content</b> - a department, a qualifier, a seniority word, an acting or interim marker, a
 * region - changes the multiset and is escalated to a person.
 *
 * <h2>What this replaced, and why it was wrong</h2>
 *
 * <p>The previous rule was "same rank words, and every word of the shorter title matches a word of
 * the longer, where a prefix of three or more characters counts as a match". That permits the
 * longer title to carry EXTRA words, and extra words are the job. It called all of these the same
 * role:
 *
 * <table>
 *   <tr><td>Director of Operations</td><td>Director of Sales Operations</td></tr>
 *   <tr><td>Head of Engineering</td><td>Head of Platform Engineering</td></tr>
 *   <tr><td>Marketing Manager</td><td>Product Marketing Manager</td></tr>
 *   <tr><td>Store Manager</td><td>Store Manager, Northeast</td></tr>
 *   <tr><td>Director of Finance</td><td>Director of Finance and Operations</td></tr>
 * </table>
 *
 * <p>Every one is a different job, and the first is the example that was raised against it. The
 * prefix rule is gone with the containment rule: "admin" may be administration, administrative or
 * administrator, and guessing which is the thing this class exists not to do.
 *
 * <p>The seniority rule is no longer a separate check because equality implies it: a rank word is
 * a token like any other, so "Analyst" and "Senior Analyst" differ by a token and differ. Stating
 * it as its own rule would be dead code.
 *
 * <h2>A retrieved source says what the source says</h2>
 *
 * <p>It does not establish that the existing title was a MISTAKE rather than a different or an
 * earlier job. A passage naming somebody as Director of Sales Operations is consistent with their
 * having been Director of Operations first. That is why evidence is necessary and not sufficient:
 * {@code CandidateDecisionEngine.backingFor} requires a verified passage AND this test, and a
 * title the source spells differently in substance is escalated however good the page is.
 *
 * <h2>Why not {@code normalize_role_title}</h2>
 *
 * <p>The database has a normaliser and V120 applies it on every write, which is what makes a
 * house-spelling difference impossible to reach from a manager row. It is the wrong tool here for
 * two reasons: it deliberately expands an acronym only when the catalogue holds exactly one
 * reading, so "AVP" normalises to nothing useful; and it is a SQL function, which would put a
 * database round trip inside a pure decision that is otherwise testable without one.
 */
public final class TitleEquivalence {

    private TitleEquivalence() {}

    /**
     * Expansions applied before comparison, for the abbreviations that reach the forms people
     * actually type. Multi-word expansions are inserted as separate tokens.
     */
    /**
     * Expansions applied before comparison, and every one has EXACTLY ONE reading.
     *
     * <p>Four were removed for having more than one, which is the instruction to leave an
     * ambiguous historical abbreviation alone rather than guess it:
     *
     * <ul>
     *   <li><b>avp</b>: Assistant or Associate Vice President. <b>This product has already made
     *       this exact mistake</b>: V49's normalizer resolved "avp" to "assistant vice president"
     *       and silently merged two different jobs, and the replacement deliberately returns both
     *       readings for a person to choose between. Expanding it here would reintroduce it;</li>
     *   <li><b>pm</b>: project, product or programme manager. Three different jobs;</li>
     *   <li><b>ba</b>: business analyst, business administration, or a degree;</li>
     *   <li><b>eng</b>: engineering or engineer. "Eng Manager" and "Sr Eng" want different ones.</li>
     * </ul>
     *
     * <p>A title carrying one of those is simply not equivalent to anything, so the change is
     * escalated and a person decides. That is the right outcome: the alternative is a guess with a
     * rating attached to it.
     */
    private static final Map<String, String> EXPANSIONS = Map.ofEntries(
        Map.entry("vp",   "vice president"),
        Map.entry("svp",  "senior vice president"),
        Map.entry("evp",  "executive vice president"),
        Map.entry("ceo",  "chief executive officer"),
        Map.entry("cfo",  "chief financial officer"),
        Map.entry("coo",  "chief operating officer"),
        Map.entry("cto",  "chief technology officer"),
        Map.entry("cio",  "chief information officer"),
        Map.entry("cmo",  "chief marketing officer"),
        Map.entry("chro", "chief human resources officer"),
        Map.entry("sr",   "senior"),
        Map.entry("snr",  "senior"),
        Map.entry("jr",   "junior"),
        Map.entry("mgr",  "manager"),
        Map.entry("mgmt", "management"),
        Map.entry("dir",  "director"),
        Map.entry("ops",  "operations"),
        // A CONTRACTION, and unambiguous: no other title word contracts to "comms".
        Map.entry("comms", "communications"),
        Map.entry("hr",   "human resources"),
        Map.entry("it",   "information technology"),
        Map.entry("qa",   "quality assurance"));

    /** Words that carry no meaning for this comparison. */
    private static final Set<String> NOISE = Set.of("of", "the", "and", "for", "a", "an", "to",
                                                    "at", "in", "on", "&");

    /**
     * Whether {@code a} and {@code b} are the same role described differently.
     *
     * <p>Token multisets, sorted and compared. A multiset rather than a set because a repeated
     * word is a difference like any other, and it costs nothing to be exact.
     *
     * <p>Two blank titles are not equivalent: there is nothing to compare, and answering yes would
     * let a correction from nothing to something pass as a spelling fix.
     */
    public static boolean sameRole(String a, String b) {
        List<String> left  = new java.util.ArrayList<>(tokens(a));
        List<String> right = new java.util.ArrayList<>(tokens(b));
        if (left.isEmpty() || right.isEmpty()) return false;
        if (left.size() != right.size()) return false;
        java.util.Collections.sort(left);
        java.util.Collections.sort(right);
        return left.equals(right);
    }

    /** Lower-cased, punctuation to spaces, abbreviations expanded, noise words dropped. */
    static List<String> tokens(String title) {
        if (title == null) return List.of();
        String cleaned = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        if (cleaned.isEmpty()) return List.of();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String word : cleaned.split("\\s+")) {
            String expanded = EXPANSIONS.get(word);
            if (expanded != null) {
                out.addAll(Arrays.asList(expanded.split(" ")));
                continue;
            }
            if (NOISE.contains(word)) continue;
            out.add(word);
        }
        return out;
    }
}
