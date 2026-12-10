package org.werkpages.service;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The vocabulary of the manager-discovery pipeline: observation kinds, candidate states, the five
 * confidences, the field record and the normalisation every stage shares.
 *
 * <p>One file rather than nine, because these are names and shapes rather than behaviour, and
 * splitting a closed vocabulary across a package makes it harder to see that it is closed.
 *
 * <h2>Normalisation lives here and nowhere else</h2>
 *
 * <p>Retrieval, the suppression check, the evidence claim key and the deterministic resolver must
 * agree exactly on what "the same name" means, or a suppressed identity passes one check and fails
 * another. A single pair of functions is the only way that agreement is enforceable.
 */
public final class DiscoveryTypes {

    private DiscoveryTypes() {}

    // ── observation kinds ────────────────────────────────────────────────────

    /**
     * What kind of event an observation records, which decides what may be concluded from it.
     *
     * <p>The distinction that matters most is between {@link #SNAPSHOT} and
     * {@link #SEARCH_SUBMITTED}. A snapshot is a pause in typing and asserts nothing; a submitted
     * search is somebody saying "find me this person" and is a real lead. An explicit search that
     * found nothing is <b>never dismissed</b>, however long it then sits unresolved, and that rule
     * exists because an early draft dismissed on "superseded within the session and never returned
     * to", which is not established: somebody may search a real manager, find nothing, and move on.
     */
    public enum ObservationKind {
        /** A debounced pause in typing. Asserts nothing. */
        SNAPSHOT("snapshot"),
        /** They pressed search. A real lead and never dismissed. */
        SEARCH_SUBMITTED("search_submitted"),
        /** An employer was chosen from autocomplete, so it resolves to a companies row. */
        COMPANY_SELECTED("company_selected"),
        /** They found somebody and clicked through. Resolves ONE subject, never the session. */
        MANAGER_SELECTED("manager_selected"),
        /** They began writing a rating: the strongest intent short of submitting one. */
        RATING_STARTED("rating_started");

        private final String wireName;

        ObservationKind(String wireName) { this.wireName = wireName; }

        public String wireName() { return wireName; }

        /** Null for anything unrecognised: this path never refuses, it records less. */
        public static ObservationKind fromWireName(String name) {
            if (name == null) return null;
            String wanted = name.trim().toLowerCase(Locale.ROOT);
            for (ObservationKind k : values()) if (k.wireName.equals(wanted)) return k;
            return null;
        }

        /**
         * Whether this event asserts a relationship between the fields it carries.
         *
         * <p>C+ requires the name, employer and title to have been asserted TOGETHER in one
         * observation by somebody claiming a relationship, rather than assembled by the pipeline
         * from a session's context. Assembled employment is a lead for research, never grounds to
         * publish. A snapshot is a keystroke and asserts nothing.
         */
        public boolean asserts() {
            return this == SEARCH_SUBMITTED || this == RATING_STARTED;
        }
    }

    // ── candidate states ─────────────────────────────────────────────────────

    /**
     * The ten candidate states.
     *
     * <p>The three that carry the design's weight are {@link #AWAITING_EVIDENCE},
     * {@link #NEEDS_ADMIN_REVIEW} and {@link #ADMIN_LOCKED}: waiting for information, waiting for a
     * person, and a person having decided. An earlier draft had two and contradicted itself, saying
     * both that new observations return a candidate from {@code needs_admin_review} to
     * {@code awaiting_evidence} and that {@code needs_admin_review} is terminal for the engine.
     *
     * <p>Escalation is a request for judgement and may be withdrawn by better information. An
     * admin's decision may not be.
     */
    public enum CandidateState {
        AWAITING_RESOLUTION("awaiting_resolution"),
        AWAITING_EVIDENCE("awaiting_evidence"),
        ELIGIBLE_FOR_PUBLICATION("eligible_for_publication"),
        NEEDS_ADMIN_REVIEW("needs_admin_review"),
        ADMIN_LOCKED("admin_locked"),
        APPROVED("approved"),
        RESOLVED_AGAINST_EXISTING("resolved_against_existing"),
        COMBINED("combined"),
        DISMISSED("dismissed"),
        EXPIRED("expired");

        private final String wireName;

        CandidateState(String wireName) { this.wireName = wireName; }

        public String wireName() { return wireName; }

        public static CandidateState fromWireName(String name) {
            if (name == null) return null;
            String wanted = name.trim().toLowerCase(Locale.ROOT);
            for (CandidateState s : values()) if (s.wireName.equals(wanted)) return s;
            return null;
        }

        /**
         * Whether the pipeline may change this candidate at all.
         *
         * <p>{@link #ADMIN_LOCKED} is the engine's terminal state. New observations are still
         * recorded against a locked candidate, because losing them would discard real searches, but
         * nothing is re-evaluated and no decision is applied.
         */
        public boolean engineMayWrite() {
            return this == AWAITING_RESOLUTION || this == AWAITING_EVIDENCE
                || this == ELIGIBLE_FOR_PUBLICATION || this == NEEDS_ADMIN_REVIEW;
        }

        /**
         * Whether the engine may take a closing action - publish, dismiss or associate.
         *
         * <p>False for {@link #NEEDS_ADMIN_REVIEW}: the engine may add evidence there and may
         * re-evaluate back to {@link #AWAITING_EVIDENCE} when the conflict is gone, but it may not
         * close the candidate. Escalation is a handover.
         */
        public boolean engineMayClose() {
            return this == AWAITING_RESOLUTION || this == AWAITING_EVIDENCE
                || this == ELIGIBLE_FOR_PUBLICATION;
        }

        /** Whether this candidate is still accumulating and so still retrievable. */
        public boolean open() {
            return engineMayWrite() || this == ADMIN_LOCKED;
        }

        /**
         * Whether a decision has already been made about this candidate.
         *
         * <p>The exact complement of {@link #open()}: {@code approved},
         * {@code resolved_against_existing}, {@code combined}, {@code dismissed} and
         * {@code expired}. A second closing decision on one of these does not change an outcome,
         * it falsifies the record of the first - "aged out" becomes "an admin threw it away", or
         * "published" becomes "dismissed" while the profile it published is still serving.
         *
         * <p>{@code admin_locked} is deliberately NOT closed. It is a handover, not an outcome,
         * and the whole point of holding a candidate is to decide it afterwards.
         */
        public boolean closed() {
            return !open();
        }

        /** The actionable admin queue, which is deliberately NOT every unfinished candidate. */
        public boolean needsAPerson() {
            return this == NEEDS_ADMIN_REVIEW || this == ADMIN_LOCKED;
        }
    }

    // ── confidences ──────────────────────────────────────────────────────────

    /** Three levels, matching {@code manager_auto_reviews.confidence} so the two are comparable. */
    public enum Confidence {
        HIGH("high"), MEDIUM("medium"), LOW("low");

        private final String wireName;

        Confidence(String wireName) { this.wireName = wireName; }

        public String wireName() { return wireName; }

        /**
         * LOW for anything unrecognised or absent.
         *
         * <p>The conservative direction: an unreadable confidence must not satisfy a publication
         * precondition that requires HIGH.
         */
        public static Confidence fromWireName(String name) {
            if (name == null) return LOW;
            String wanted = name.trim().toLowerCase(Locale.ROOT);
            for (Confidence c : values()) if (c.wireName.equals(wanted)) return c;
            return LOW;
        }

        public boolean atLeastHigh() { return this == HIGH; }
    }

    /**
     * The five confidences, which are five rather than one because they gate different things.
     *
     * @param identity   is this one person, and is the search subject resolved
     * @param employment does this person hold this job at this employer
     * @param title      is this title plausible for this kind of organisation
     * @param duplicate  does this duplicate a live profile. HIGH here BLOCKS publication
     * @param intent     was somebody genuinely looking this person up
     */
    public record Confidences(Confidence identity, Confidence employment, Confidence title,
                              Confidence duplicate, Confidence intent) {

        public static Confidences unknown() {
            return new Confidences(Confidence.LOW, Confidence.LOW, Confidence.LOW,
                                   Confidence.LOW, Confidence.LOW);
        }

        public static Confidences fromJson(JsonObject json) {
            if (json == null) return unknown();
            return new Confidences(
                Confidence.fromWireName(json.getString("identity")),
                Confidence.fromWireName(json.getString("employment")),
                Confidence.fromWireName(json.getString("title")),
                Confidence.fromWireName(json.getString("duplicate")),
                Confidence.fromWireName(json.getString("intent")));
        }

        public JsonObject toJson() {
            return new JsonObject()
                .put("identity",   identity.wireName())
                .put("employment", employment.wireName())
                .put("title",      title.wireName())
                .put("duplicate",  duplicate.wireName())
                .put("intent",     intent.wireName());
        }
    }

    // ── the field record ─────────────────────────────────────────────────────

    /**
     * One field of a candidate: the chosen value, where it came from, and why that one won.
     *
     * <p>{@code because} is prose and is required. After the 7-day payload expires it is the only
     * remaining explanation of why a published profile says what it says, and a reconciliation
     * nobody can read is a reconciliation nobody can check.
     *
     * @param value    the chosen value
     * @param source   {@code observation:<id>} or {@code evidence:<id>} or {@code admin:<uuid>}
     * @param because  why this value rather than the alternatives
     * @param variants how many distinct values were seen for this field. NOT the values: those are
     *                 deliberately not carried forward, which is what "variants counted, not
     *                 stored" means
     * @param conflict true when two observations asserted materially different values. A conflict
     *                 blocks automatic publication and stays a conflict until somebody resolves it
     */
    public record Field(String value, String source, String because, int variants,
                        boolean conflict) {

        public static Field of(String value, String source, String because) {
            return new Field(value, source, because, 1, false);
        }

        public JsonObject toJson() {
            JsonObject out = new JsonObject()
                .put("value", value)
                .put("source", source)
                .put("because", because)
                .put("variants", variants);
            if (conflict) out.put("conflict", true);
            return out;
        }

        public static Field fromJson(JsonObject json) {
            if (json == null) return null;
            return new Field(
                json.getString("value"),
                json.getString("source"),
                json.getString("because"),
                json.getInteger("variants", 1),
                Boolean.TRUE.equals(json.getBoolean("conflict")));
        }
    }

    /** The field names a candidate carries. Closed, because the publication gate reads them. */
    public static final String F_NAME    = "name";
    public static final String F_COMPANY = "company";
    public static final String F_TITLE   = "title";
    public static final String F_COUNTRY = "country";
    public static final String F_STATE   = "state";

    public static final List<String> ALL_FIELDS =
        List.of(F_NAME, F_COMPANY, F_TITLE, F_COUNTRY, F_STATE);

    // ── normalisation, shared by every stage ─────────────────────────────────

    /**
     * Lower-cased, unaccented, whitespace-collapsed. The one definition.
     *
     * <p>Unaccent first, so "Zieminín" and "Zieminin" compare as the same letters rather than as a
     * spelling difference. {@link Normalizer} to NFD then stripping combining marks is the same
     * transformation PostgreSQL's {@code unaccent} performs for Latin scripts, which matters because
     * the suppression index is built on the stored normalised value and the check has to agree with
     * it exactly.
     */
    public static String normalize(String raw) {
        if (raw == null) return "";
        String decomposed = Normalizer.normalize(raw.trim(), Normalizer.Form.NFD);
        String unaccented = decomposed.replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return unaccented.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    /** The first token of a normalised name, which is the identity guard in every comparison. */
    public static String firstToken(String normalizedName) {
        if (normalizedName == null || normalizedName.isEmpty()) return "";
        int space = normalizedName.indexOf(' ');
        return space < 0 ? normalizedName : normalizedName.substring(0, space);
    }

    /** The last token of a normalised name. Equals the whole for a single-token name. */
    public static String lastToken(String normalizedName) {
        if (normalizedName == null || normalizedName.isEmpty()) return "";
        int space = normalizedName.lastIndexOf(' ');
        return space < 0 ? normalizedName : normalizedName.substring(space + 1);
    }

    /**
     * Whether two normalised names could be the same person's name being typed or misspelled.
     *
     * <p>Deliberately NOT a conclusion. This is a retrieval signal: it decides what is considered
     * together, and the identity decision is made afterwards with the whole retrieved set in view.
     * {@code Rohini Pra} and {@code Rohini Prabhakar} are retrieved together and may still resolve
     * to two candidates; {@code John Lee} and {@code John Leeman} at one employer are retrieved
     * together and routinely should.
     *
     * <p>The one hard exclusion: two different first names are two different people unless one is a
     * prefix of the other. "Tina John" becoming "Sarah John" is the same keystrokes as a corrected
     * spelling, and no string rule can tell them apart, so they are never treated as variants.
     */
    public static boolean nameVariantCandidate(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;

        String firstA = firstToken(a), firstB = firstToken(b);
        boolean firstCompatible = firstA.equals(firstB)
            || firstA.startsWith(firstB) || firstB.startsWith(firstA);
        if (!firstCompatible) return false;

        if (a.startsWith(b) || b.startsWith(a)) return true;

        String lastA = lastToken(a), lastB = lastToken(b);
        if (lastA.length() < 4 || lastB.length() < 4) return false;
        int distance = LevenshteinUtil.distance(lastA, lastB);
        return distance >= 1 && distance <= 3;
    }

    /**
     * Whether two normalised employers could be the same one, with one of them half-typed.
     *
     * <p>Mirrors what {@code findCapturedByNameAndCompany} already does, which treats "Lum" and
     * "Lumenwerx" as one employer. An empty value is compatible with anything, because somebody
     * mid-form has not reached the field yet - and that waiver belongs in retrieval only. Applying
     * it when deciding whether two people are the same manufactures matches out of missing data.
     */
    public static boolean companyCompatible(String a, String b) {
        String x = a == null ? "" : a, y = b == null ? "" : b;
        if (x.equals(y)) return true;
        if (x.isEmpty() || y.isEmpty()) return true;
        if (x.length() >= 3 && y.startsWith(x)) return true;
        if (y.length() >= 3 && x.startsWith(y)) return true;
        return false;
    }

    /** The claim key formats, fixed here so the cache and the validator cannot disagree. */
    public static String companyExistsKey(String normalizedCompany) {
        return normalizedCompany == null ? "" : normalizedCompany;
    }

    public static String personAtCompanyKey(String normalizedName, String normalizedCompany) {
        return (normalizedName == null ? "" : normalizedName) + "@"
             + (normalizedCompany == null ? "" : normalizedCompany);
    }

    public static String titleAtCompanyKey(String normalizedName, String normalizedCompany,
                                           String normalizedTitle) {
        return personAtCompanyKey(normalizedName, normalizedCompany) + "#"
             + (normalizedTitle == null ? "" : normalizedTitle);
    }

    /**
     * The value a correction PROPOSES, read from the shape the model actually returns.
     *
     * <p>The response schema makes each correction an object, {@code {"from": ..., "to": ...}}, and
     * {@code ManagerAutoReviewService} stores it in {@code manager_auto_reviews.corrections}
     * exactly as it arrived. Two readers then asked for it with {@code getString}, which in Vert.x
     * casts the value to {@code CharSequence} - so on a real verdict they threw
     * {@code ClassCastException}, the caller's {@code recover} logged one line, and <b>no
     * researched employment was ever proposed in production</b>.
     *
     * <p>It was invisible because every test built {@code corrections} the flat way,
     * {@code {"title": "Engineering Director"}}, which is the one shape the code worked with and
     * the one shape the model never sends. A fixture that disagrees with the wire format tests the
     * fixture.
     *
     * <p>Both shapes are accepted here rather than only the real one: the flat form is what the
     * admin tools and the stored older rows use, and refusing it would trade one silent failure
     * for another.
     */
    public static String proposedValue(JsonObject corrections, String field) {
        if (corrections == null) return null;
        Object raw = corrections.getValue(field);
        if (raw == null) return null;
        if (raw instanceof JsonObject change) {
            String to = change.getString("to");
            return to == null || to.isBlank() ? null : to;
        }
        if (raw instanceof CharSequence cs) {
            String value = cs.toString();
            return value.isBlank() ? null : value;
        }
        return null;
    }

    /** The distinct non-empty strings of a list, in first-seen order. Used to count variants. */
    public static List<String> distinctNonEmpty(List<String> values) {
        Set<String> seen = new LinkedHashSet<>();
        for (String v : values) {
            if (v != null && !v.isBlank()) seen.add(v.trim());
        }
        return new ArrayList<>(seen);
    }

    /** A JsonArray of strings as a List, tolerating nulls and non-strings. */
    public static List<String> stringsOf(JsonArray array) {
        List<String> out = new ArrayList<>();
        if (array == null) return out;
        for (Object o : array) if (o instanceof String s) out.add(s);
        return out;
    }
}
