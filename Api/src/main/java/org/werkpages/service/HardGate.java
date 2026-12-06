package org.werkpages.service;

/**
 * The value-level hard gates, in ONE implementation, reached by both callers.
 *
 * <h2>What this closes</h2>
 *
 * <p>There were two expressions of the same four rules: {@code ManagerAutoReviewService.firstGate}
 * ran them as a SQL {@code CASE} over a {@code managers} row, and {@link DiscoveryGate} restated
 * them in Java because a candidate has no manager row to pass to that query. Nothing in the build
 * would have noticed the two drifting apart, and the coupling was documentary - a comment naming
 * the branch each case mirrored. A comment is not a mechanism.
 *
 * <p>So the four checks live here, and both callers reach them. {@code firstGate} keeps its SQL for
 * the row-and-submitter gates that genuinely need the database - a high-profile figure, a banned
 * submitter, an open proof challenge, confidence below the watch threshold - and applies these to
 * the name and title the same query returns, in the same order it used to.
 *
 * <h2>A faithful port, which means the SQL's reading of a length and not a tidier one</h2>
 *
 * <p>Both length rules operate on the <b>raw</b> string, exactly as
 * {@code LENGTH(m.name) > 120} and
 * {@code LENGTH(REGEXP_REPLACE(m.name, '[^[:alpha:] ]', '', 'g')) * 2 < LENGTH(m.name)} did, and
 * only the blankness test trims. {@code DiscoveryGate} previously measured the trimmed length,
 * so a name of 118 characters with four trailing spaces passed there and was refused on the
 * submission path. Unifying on the SQL's reading makes the discovery path marginally stricter,
 * which is the safe direction, and leaves the live submission path's behaviour byte for byte what
 * it was.
 *
 * <h2>What is deliberately NOT shared</h2>
 *
 * <p>{@link NameValidator#validatePartial} is applied by {@code DiscoveryGate} and not here.
 * Adding it to the submission path would be a new refusal on a live product, turning submissions
 * that are accepted today into rejections, and that is a product decision rather than a refactor.
 * It stays where it was, named at its call site.
 *
 * <p>The submitter gates have no counterpart for a candidate and never will: a candidate
 * reconstructed from anonymous searches has no account to be banned, no challenge to be open and
 * no confidence score to be below anything.
 */
public final class HardGate {

    /** A refusal reason, matching the string {@code firstGate} has always returned. */
    public static final String NAME_LENGTH        = "name_length";
    public static final String CONTROL_CHARACTERS = "control_characters";
    public static final String CONTACT_DETAILS    = "name_contains_contact_details";
    public static final String MOSTLY_NOT_LETTERS = "name_mostly_not_letters";

    private HardGate() {}

    /** A refusal, or null when the values pass. */
    public record Refusal(String reason, String detail) {}

    /**
     * The first value-level rule that refuses this name and title, or null.
     *
     * <p>Order is load-bearing and is {@code firstGate}'s: a submission that trips several reports
     * the most important one, and the two paths must agree on which that is.
     */
    public static Refusal checkValues(String name, String title) {
        String raw = name == null ? "" : name;

        if (raw.trim().isEmpty() || raw.length() > 120) {
            return new Refusal(NAME_LENGTH,
                "a blank name is nothing to publish and 120 characters is not a name");
        }
        if (hasControlCharacter(raw) || hasControlCharacter(title == null ? "" : title)) {
            return new Refusal(CONTROL_CHARACTERS,
                "control characters in a name or title are machine output, not a person");
        }
        if (raw.contains("@") || containsLink(raw)) {
            return new Refusal(CONTACT_DETAILS,
                "an address or a link under somebody's name is a privacy leak whatever else is "
              + "true of it, so this is refused by code rather than left to judgement");
        }
        if (lettersAndSpaces(raw) * 2 < raw.length()) {
            return new Refusal(MOSTLY_NOT_LETTERS,
                "fewer than half the characters are letters: not a person's name");
        }
        return null;
    }

    /**
     * {@code m.name ~* '(https?://|www\.)'}.
     *
     * <p>A substring search rather than a full-string match: the SQL operator is a search and
     * {@code String.matches} is an anchored match, which is the mistake that would let
     * "Jane www.example.com Smith" through.
     */
    private static boolean containsLink(String s) {
        String lower = s.toLowerCase();
        return lower.contains("http://") || lower.contains("https://") || lower.contains("www.");
    }

    /** {@code [[:alpha:] ]}, Unicode aware on both sides, so accented names pass. */
    private static int lettersAndSpaces(String s) {
        int letters = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c) || c == ' ') letters++;
        }
        return letters;
    }

    private static boolean hasControlCharacter(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isISOControl(s.charAt(i))) return true;
        }
        return false;
    }
}
