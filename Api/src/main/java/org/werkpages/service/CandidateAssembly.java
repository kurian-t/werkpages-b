package org.werkpages.service;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.werkpages.service.DiscoveryTypes.*;

/**
 * Stages 2 and 3: normalise a sitting's observations, cut it into sessions, and reconcile each
 * session's fields into a candidate with provenance.
 *
 * <p>All of it is free, deterministic and testable without spending anything, which is the point:
 * nothing reaches a metered stage until the free stages have exhausted what code can establish.
 *
 * <h2>The session window is a gap, not an age</h2>
 *
 * <p>Ten minutes between CONSECUTIVE observations, not ten minutes from the first. Somebody filling
 * a form carefully for twenty minutes with no gap over ten is one sitting; a tab reopened an hour
 * later is not. Measuring from the first observation would cut a long careful session in half and
 * invent a second person out of the back of it.
 *
 * <h2>Variants are counted, not stored</h2>
 *
 * <p>A candidate records that four spellings of a surname were seen and keeps the one it chose. It
 * does not keep the other three. That is a privacy position with a cost, stated rather than glossed:
 * after the 7-day payload expires nobody can reconstruct the rejected alternatives, so a split can
 * separate a candidate going forward but cannot reassign the original searches.
 */
public final class CandidateAssembly {

    private CandidateAssembly() {}

    /**
     * One observation, read out of its row and normalised once.
     *
     * @param assertsTogether true when this single observation carried name, employer AND title and
     *                        was an assertion rather than a keystroke. C+ requires this of at least
     *                        one observation: the pipeline assembling an employment out of a
     *                        session's context is a lead for research, never grounds to publish
     */
    public record Observed(long id, UUID episodeToken, UUID searchAttemptId, ObservationKind kind,
                           String name, String company, String title, String country, String state,
                           Long companyId, Long selectedManagerId, OffsetDateTime observedAt,
                           String nName, String nCompany, String nTitle, boolean assertsTogether) {

        public List<String> fieldsBorne() {
            List<String> out = new ArrayList<>();
            if (notBlank(name))    out.add(F_NAME);
            if (notBlank(company)) out.add(F_COMPANY);
            if (notBlank(title))   out.add(F_TITLE);
            if (notBlank(country)) out.add(F_COUNTRY);
            if (notBlank(state))   out.add(F_STATE);
            return out;
        }
    }

    /**
     * Reads an observation row. Tolerates a missing payload field rather than refusing the row:
     * half an observation still says somebody searched.
     */
    public static Observed read(Row row) {
        JsonObject payload = row.getJsonObject("payload");
        if (payload == null) payload = new JsonObject();

        String name    = trimOrNull(payload.getString("name"));
        String company = trimOrNull(payload.getString("company"));
        String title   = trimOrNull(payload.getString("title"));
        String country = trimOrNull(payload.getString("country"));
        String state   = trimOrNull(payload.getString("state"));

        ObservationKind kind = ObservationKind.fromWireName(row.getString("kind"));
        if (kind == null) kind = ObservationKind.SNAPSHOT;

        boolean assertedTogether = kind.asserts()
            && notBlank(name) && notBlank(company) && notBlank(title);

        return new Observed(
            row.getLong("id"),
            row.getUUID("episode_token"),
            row.getUUID("search_attempt_id"),
            kind, name, company, title, country, state,
            row.getLong("company_id"),
            row.getLong("selected_manager_id"),
            row.get(OffsetDateTime.class, "observed_at"),
            normalize(name), normalize(company), normalize(title),
            assertedTogether);
    }

    /**
     * Cuts a token's observations into sessions on the idle gap.
     *
     * <p>The rows must already be in {@code observed_at} order, which is what the repository's
     * query guarantees. Out-of-order input would cut arbitrarily, so the order is a precondition
     * rather than something re-established here: sorting defensively would hide a repository change
     * that broke it.
     */
    public static List<List<Observed>> cutIntoSessions(List<Observed> inOrder, int windowMinutes) {
        List<List<Observed>> sessions = new ArrayList<>();
        if (inOrder == null || inOrder.isEmpty()) return sessions;

        Duration window = Duration.ofMinutes(windowMinutes);
        List<Observed> current = new ArrayList<>();
        OffsetDateTime previous = null;

        for (Observed o : inOrder) {
            if (previous != null && o.observedAt() != null
                && Duration.between(previous, o.observedAt()).compareTo(window) > 0) {
                sessions.add(current);
                current = new ArrayList<>();
            }
            current.add(o);
            if (o.observedAt() != null) previous = o.observedAt();
        }
        if (!current.isEmpty()) sessions.add(current);
        return sessions;
    }

    /**
     * Splits one session into the subjects it describes, which is the multi-person rule.
     *
     * <p>A visitor who searches A, then B, then finds C has told us about three managers. Grouping a
     * session into one candidate is the bug that recurred twice in the design: once as "a selection
     * dismisses every pending candidate from that session", once as "speed means they are the same
     * person". Any rule scoped to the session rather than the subject is suspect.
     *
     * <p>So the grouping is by SUBJECT, using two signals in order:
     *
     * <ol>
     *   <li>{@code search_attempt_id}, when the client sends one. One search operation is one
     *       subject by construction, and this is the only signal that is not an inference;</li>
     *   <li>otherwise, name compatibility: consecutive observations join the current subject while
     *       {@link DiscoveryTypes#nameVariantCandidate} holds against it. A different first name
     *       starts a new subject, which is what keeps {@code Tina John} alive when
     *       {@code Sarah John} is typed over it.</li>
     * </ol>
     *
     * <p>Observations with no name at all join the current subject: somebody who typed the employer
     * first has not told us about a second person.
     */
    public static List<List<Observed>> splitIntoSubjects(List<Observed> session) {
        List<List<Observed>> subjects = new ArrayList<>();
        if (session == null || session.isEmpty()) return subjects;

        Map<UUID, List<Observed>> byAttempt = new LinkedHashMap<>();
        List<Observed> noAttempt = new ArrayList<>();
        for (Observed o : session) {
            if (o.searchAttemptId() != null) {
                byAttempt.computeIfAbsent(o.searchAttemptId(), k -> new ArrayList<>()).add(o);
            } else {
                noAttempt.add(o);
            }
        }
        subjects.addAll(byAttempt.values());

        List<Observed> current = new ArrayList<>();
        /*
          EVERY NAME SEEN SO FAR IN THIS SUBJECT, and the new observation joins if it is a variant
          of ANY of them. Transitive, and that is not a refinement - it is required.

          The production case proves it. Alan's surname was typed Ziemianin, Ziemainin, Zeimainin,
          Zaimiani. Each consecutive pair is within three edits, but Ziemianin and Zeimainin are
          FOUR apart, so comparing a new observation against a single remembered form - the
          previous one, or the longest one - breaks the chain in the middle and invents a second
          person out of the back of it. An earlier version of this method did exactly that, and the
          test aNameBeingCorrectedIsOneSubject caught it by reading 3 where it should read 1.

          This is the same transitive closure the Phase 0b remediation report computes with a
          recursive CTE over its pair graph, and for the same reason.

          The identity guard is unaffected by making this transitive: nameVariantCandidate refuses
          any pair whose first names are incompatible, and it is applied pairwise, so no chain can
          walk from "Tina John" to "Sarah John" through an intermediate step.
        */
        List<String> namesInCurrent = new ArrayList<>();
        for (Observed o : noAttempt) {
            if (o.nName().isEmpty()) {
                // No name yet: somebody who typed the employer first has not told us about a
                // second person.
                current.add(o);
                continue;
            }
            /*
              THE NAME CHAIN IS NOT ENOUGH ON ITS OWN, AND THAT WAS A REAL HOLE.

              Transitive name matching connects A to C through B, and that can connect two
              different people as readily as two spellings of one. "Dan Miller" and "Dana Millar"
              are a single edit apart in the surname with compatible first names, so they are
              variants by the name rule - and from "Dana Millar" the chain reaches "Dana Miller",
              which shares no edit with "Dan Miller" at all. Three names, plausibly two people,
              silently one subject.

              So the join now also requires the CONTEXT to agree: the employer and the role, each
              compatible or absent. Two people of similar name at different employers no longer
              meet, which is the common shape of the failure and the one a name rule can never see.

              Where the context DOES agree, code genuinely cannot tell a corrected spelling from a
              colleague of a similar name, and splitting on a guess would be as wrong as merging on
              one. Those stay one subject for queue purposes and are marked wide below, which holds
              identity confidence down so nothing publishes without a person or independent
              evidence.
            */
            boolean joins = namesInCurrent.isEmpty();
            if (!joins) {
                for (String seen : namesInCurrent) {
                    if (nameVariantCandidate(seen, o.nName())) { joins = true; break; }
                }
                if (joins) joins = contextAgrees(current, o);
            }
            if (joins) {
                current.add(o);
                if (!namesInCurrent.contains(o.nName())) namesInCurrent.add(o.nName());
            } else {
                subjects.add(current);
                current = new ArrayList<>();
                namesInCurrent = new ArrayList<>();
                current.add(o);
                namesInCurrent.add(o.nName());
            }
        }
        if (!current.isEmpty()) subjects.add(current);
        return subjects;
    }

    /**
     * Whether an arriving observation's employer and role are compatible with the subject so far.
     *
     * <p>Compared against every member rather than the latest, so a subject cannot drift employer
     * one observation at a time. An absent value agrees with anything, because somebody mid-form
     * has not reached the field yet - that waiver belongs here, in retrieval and grouping, and
     * nowhere that decides whether two people are the same.
     */
    private static boolean contextAgrees(List<Observed> subject, Observed arriving) {
        for (Observed member : subject) {
            if (!companyCompatible(member.nCompany(), arriving.nCompany())) return false;
            String a = member.nTitle(), b = arriving.nTitle();
            boolean titleOk = a.isEmpty() || b.isEmpty() || a.equals(b)
                || a.startsWith(b) || b.startsWith(a);
            if (!titleOk) return false;
        }
        return true;
    }

    /**
     * Whether the subject's names form a WIDE chain: connected, but with extremes that are not
     * variants of one another.
     *
     * <p>This is the honest measure of how much the grouping had to assume. Four spellings of one
     * Polish surname typed in sequence are connected pairwise down the chain and the ends can be
     * four edits apart; so are two genuinely different people of similar name at one employer. Code
     * cannot tell those apart, and this says so instead of pretending either way.
     *
     * <p>{@link DeterministicConfidence#identity} reads it and holds identity at MEDIUM, which
     * never publishes. The queue still collapses, and a person or independent evidence decides.
     */
    private static boolean nameChainIsWide(List<String> distinctNames) {
        for (int i = 0; i < distinctNames.size(); i++) {
            for (int j = i + 1; j < distinctNames.size(); j++) {
                if (!nameVariantCandidate(distinctNames.get(i), distinctNames.get(j))) return true;
            }
        }
        return false;
    }

    /**
     * The reconciled fields of one subject, with provenance, plus what the engine needs to know
     * about how they were asserted.
     *
     * @param conflicted       field names that two observations materially disagreed about. Any
     *                         conflict blocks automatic publication
     * @param assertedTogether at least one observation carried name, employer and title together as
     *                         an assertion
     * @param explicitSearch   at least one observation was a submitted search, which is a real lead
     *                         and is never dismissed
     * @param resolvedCompanyId the employer, when it was chosen from autocomplete rather than typed
     * @param selectedManagerId the manager this subject's own search attempt selected, if any
     */
    public record Reconciled(JsonObject fields, Set<String> conflicted, boolean assertedTogether,
                             boolean explicitSearch, Long resolvedCompanyId,
                             Long selectedManagerId, int observationCount,
                             boolean nameChainWide) {

        /** Without the width flag, for callers that have no chain to measure. */
        public Reconciled(JsonObject fields, Set<String> conflicted, boolean assertedTogether,
                          boolean explicitSearch, Long resolvedCompanyId,
                          Long selectedManagerId, int observationCount) {
            this(fields, conflicted, assertedTogether, explicitSearch, resolvedCompanyId,
                 selectedManagerId, observationCount, false);
        }

        public String value(String field) {
            JsonObject f = fields.getJsonObject(field);
            return f == null ? null : f.getString("value");
        }

        public String normalized(String field) {
            return normalize(value(field));
        }

        public boolean hasConflict() { return !conflicted.isEmpty(); }

        /**
         * How many distinct values were seen for this field. Counted, never stored.
         *
         * <p>One, for a field nothing has been seen for, so a caller can print the number without
         * special-casing an absence.
         */
        public int variants(String field) {
            JsonObject f = fields.getJsonObject(field);
            return f == null ? 1 : f.getInteger("variants", 1);
        }
    }

    /**
     * Reconciles one subject's observations into a candidate's fields.
     *
     * <h2>How a value is chosen, in order</h2>
     *
     * <ol>
     *   <li><b>From an asserting observation over a keystroke.</b> Somebody who pressed search has
     *       said "this is the person"; a debounced snapshot has said nothing;</li>
     *   <li><b>the longest form</b>, because a finished surname beats a prefix of it and
     *       {@code Jon Bouchard} is what {@code Jon Bouch} was on its way to being;</li>
     *   <li><b>the most frequent</b>, which is where repetition is allowed to matter: it ranks
     *       spellings and nothing else;</li>
     *   <li><b>the latest</b>, then the lowest observation id, so the answer never wobbles between
     *       runs.</li>
     * </ol>
     *
     * <p>Step 3 is the only place {@code distinct_sessions}-style counting enters a field decision,
     * and it is deliberately confined to choosing between spellings of the same name. It moves
     * nothing toward publication: the publication gate reads identity confidence, and repetition is
     * excluded from that, because the episode token is per-tab and somebody can clear
     * {@code sessionStorage} and resubmit a fabricated identity ten times.
     */
    public static Reconciled reconcile(List<Observed> subject) {
        JsonObject fields = new JsonObject();
        Set<String> conflicted = new LinkedHashSet<>();
        boolean assertedTogether = false;
        boolean explicitSearch = false;
        Long resolvedCompanyId = null;
        Long selectedManagerId = null;

        for (Observed o : subject) {
            if (o.assertsTogether()) assertedTogether = true;
            if (o.kind() == ObservationKind.SEARCH_SUBMITTED) explicitSearch = true;
            // The LAST resolved employer wins: somebody who corrected their autocomplete choice
            // meant the correction.
            if (o.companyId() != null) resolvedCompanyId = o.companyId();
            if (o.selectedManagerId() != null) selectedManagerId = o.selectedManagerId();
        }

        for (String field : ALL_FIELDS) {
            Choice choice = choose(subject, field);
            if (choice == null) continue;
            fields.put(field, choice.field().toJson());
            if (choice.field().conflict()) conflicted.add(field);
        }

        List<String> distinctNames = new ArrayList<>();
        for (Observed o : subject) {
            if (!o.nName().isEmpty() && !distinctNames.contains(o.nName())) {
                distinctNames.add(o.nName());
            }
        }

        return new Reconciled(fields, conflicted, assertedTogether, explicitSearch,
                              resolvedCompanyId, selectedManagerId, subject.size(),
                              nameChainIsWide(distinctNames));
    }

    /**
     * Folds a LATER sighting's values into a candidate that already exists.
     *
     * <h2>Why this had to exist</h2>
     *
     * <p>{@code reconcile} runs over one session's observations and its result is written when the
     * candidate is CREATED. Appending a later observation recorded the membership row, recounted
     * the sessions and extended the expiry, and never looked at the values it carried. So a
     * candidate's fields were frozen at birth: a country somebody confirmed on a second search
     * never arrived, a title submitted on a third never arrived, and - the part that matters - two
     * visitors who said two different things left no trace of disagreeing.
     *
     * <p>That last one is not a cosmetic gap. Two different countries for one name at one employer
     * is the only signal there is that a candidate holds two people, and it was being discarded.
     *
     * <h2>The rules</h2>
     *
     * <ul>
     *   <li><b>an absent field is established</b>, carrying the later sighting's own provenance;
     *   </li>
     *   <li><b>the same value changes nothing</b>, so repetition does not inflate anything. It is
     *       already excluded from identity confidence and this keeps it that way;</li>
     *   <li><b>a different value never overwrites</b>. The earlier value stands, the field is
     *       marked {@code conflict}, {@code variants} counts both, and {@code alsoSeen} carries
     *       what else was said. Preferring the newer one would let the last visitor decide what a
     *       disputed fact is, and preferring the older one silently would hide the dispute.</li>
     * </ul>
     *
     * @return the merged fields, or null when nothing changed and no write is needed
     */
    public static JsonObject foldLaterSighting(JsonObject existing, Reconciled incoming) {
        if (existing == null || incoming == null) return null;
        JsonObject merged = existing.copy();
        boolean changed = false;

        for (String field : ALL_FIELDS) {
            JsonObject in = incoming.fields().getJsonObject(field);
            if (in == null) continue;
            String incomingValue = in.getString("value");
            if (incomingValue == null || incomingValue.isBlank()) continue;

            JsonObject cur = merged.getJsonObject(field);
            if (cur == null) {
                merged.put(field, in.copy());
                changed = true;
                continue;
            }
            String currentValue = cur.getString("value");
            if (currentValue != null && normalize(currentValue).equals(normalize(incomingValue))) {
                continue;
            }

            JsonArray alsoSeen = cur.getJsonArray("alsoSeen", new JsonArray());
            boolean already = false;
            for (Object o : alsoSeen) {
                if (o != null && normalize(String.valueOf(o)).equals(normalize(incomingValue))) {
                    already = true;
                    break;
                }
            }
            if (already) continue;

            alsoSeen.add(incomingValue);
            merged.put(field, cur.copy()
                .put("conflict", true)
                .put("alsoSeen", alsoSeen)
                .put("variants", cur.getInteger("variants", 1) + in.getInteger("variants", 1))
                .put("because", cur.getString("because", "")
                      + "; a later sighting said \"" + incomingValue + "\" instead, which is "
                      + "recorded rather than applied: the earlier value stands and the field is "
                      + "in conflict"));
            changed = true;
        }
        return changed ? merged : null;
    }

    private record Choice(Field field) {}

    private static Choice choose(List<Observed> subject, String field) {
        List<Observed> bearing = new ArrayList<>();
        for (Observed o : subject) {
            if (notBlank(rawOf(o, field))) bearing.add(o);
        }
        if (bearing.isEmpty()) return null;

        Map<String, Integer> frequency = new LinkedHashMap<>();
        Map<String, Observed> firstFor = new LinkedHashMap<>();
        for (Observed o : bearing) {
            String n = normalizedOf(o, field);
            frequency.merge(n, 1, Integer::sum);
            firstFor.putIfAbsent(n, o);
        }

        Observed best = null;
        for (Observed o : bearing) {
            if (best == null || better(o, best, field, frequency)) best = o;
        }

        int variants = frequency.size();
        boolean conflict = detectConflict(field, frequency.keySet());
        String because = explain(field, best, variants, conflict, frequency);

        return new Choice(new Field(rawOf(best, field), "observation:" + best.id(),
                                    because, variants, conflict));
    }

    private static boolean better(Observed candidate, Observed incumbent, String field,
                                  Map<String, Integer> frequency) {
        if (candidate.assertsTogether() != incumbent.assertsTogether()) {
            return candidate.assertsTogether();
        }
        boolean candidateAsserts = candidate.kind().asserts();
        boolean incumbentAsserts = incumbent.kind().asserts();
        if (candidateAsserts != incumbentAsserts) return candidateAsserts;

        String cv = rawOf(candidate, field), iv = rawOf(incumbent, field);
        if (cv.length() != iv.length()) return cv.length() > iv.length();

        int cf = frequency.getOrDefault(normalizedOf(candidate, field), 0);
        int inf = frequency.getOrDefault(normalizedOf(incumbent, field), 0);
        if (cf != inf) return cf > inf;

        if (candidate.observedAt() != null && incumbent.observedAt() != null
            && !candidate.observedAt().isEqual(incumbent.observedAt())) {
            return candidate.observedAt().isAfter(incumbent.observedAt());
        }
        return candidate.id() < incumbent.id();
    }

    /**
     * Whether two values for one field are a MATERIAL disagreement rather than a correction.
     *
     * <p>The distinction is the field's own compatibility rule, and it is why conflicts stay
     * conflicts: {@code Jon Bouch} and {@code Jon Bouchard} are one name being typed, while
     * {@code Tina John} and {@code Sarah John} are two people and must not be reconciled into one
     * value at all. {@code Lum} and {@code Lumenwerx} are one employer; {@code Lasermaxx} and
     * {@code Mazz} are a disagreement a person has to settle.
     *
     * <p>Country and state are compared for equality: there is no sense in which one country is a
     * prefix of another.
     */
    private static boolean detectConflict(String field, Set<String> normalizedValues) {
        List<String> values = new ArrayList<>();
        for (String v : normalizedValues) if (!v.isEmpty()) values.add(v);
        if (values.size() < 2) return false;

        /*
          A CONFLICT IS A DISCONNECTED GRAPH, NOT AN INCOMPATIBLE PAIR.

          Checking every pair directly and declaring a conflict on the first incompatible one was
          wrong for the same reason the subject grouping was: Alan's surname was typed Ziemianin,
          Ziemainin, Zeimainin, Zaimiani, each consecutive pair within three edits, and the ends
          FOUR apart. Pairwise, that reads as a disagreement. It is one person correcting a
          spelling, and reporting it as a conflict would escalate seventy-six of the ninety-five
          held rows in production to a human for no reason.

          So the values conflict when they do not form ONE connected component under the field's
          own compatibility relation. Union-find over at most a handful of values, which is small
          enough that the obvious implementation is the right one.
        */
        int n = values.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;

        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                String a = values.get(i), b = values.get(j);
                boolean compatible = switch (field) {
                    case F_NAME    -> nameVariantCandidate(a, b);
                    case F_COMPANY -> companyCompatible(a, b);
                    case F_TITLE   -> a.equals(b) || a.startsWith(b) || b.startsWith(a);
                    default        -> a.equals(b);
                };
                if (compatible) union(parent, i, j);
            }
        }

        int root = find(parent, 0);
        for (int i = 1; i < n; i++) {
            if (find(parent, i) != root) return true;
        }
        return false;
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    private static void union(int[] parent, int a, int b) {
        int ra = find(parent, a), rb = find(parent, b);
        if (ra != rb) parent[rb] = ra;
    }

    private static String explain(String field, Observed best, int variants, boolean conflict,
                                  Map<String, Integer> frequency) {
        StringBuilder out = new StringBuilder();
        out.append(best.assertsTogether()
            ? "asserted with the employer and title in one submitted search"
            : best.kind().asserts()
                ? "from a submitted search rather than a pause in typing"
                : "from a debounced snapshot, which asserts nothing on its own");
        if (variants > 1) {
            out.append("; ").append(variants).append(" distinct values were seen for ")
               .append(field)
               .append(" and the longest form was taken (seen ")
               .append(frequency.getOrDefault(normalizedOf(best, field), 1))
               .append(" times)");
        }
        if (conflict) {
            out.append("; CONFLICT: the values are not variants of one another, so this blocks "
                     + "automatic publication until somebody resolves it");
        }
        return out.toString();
    }

    private static String rawOf(Observed o, String field) {
        String v = switch (field) {
            case F_NAME    -> o.name();
            case F_COMPANY -> o.company();
            case F_TITLE   -> o.title();
            case F_COUNTRY -> o.country();
            case F_STATE   -> o.state();
            default        -> null;
        };
        return v == null ? "" : v;
    }

    private static String normalizedOf(Observed o, String field) {
        return switch (field) {
            case F_NAME    -> o.nName();
            case F_COMPANY -> o.nCompany();
            case F_TITLE   -> o.nTitle();
            default        -> normalize(rawOf(o, field));
        };
    }

    /**
     * The identity call's cache key: the observation set and its normalised fields, and nothing
     * else.
     *
     * <p>Deliberately NOT a combined fingerprint over the candidate's state, its policy version or
     * its evidence. A combined key was specified and removed, because an admin state change or a
     * policy edit would then invalidate a paid identity call - which is the exact cost a
     * fingerprint exists to prevent.
     *
     * <p>The prompt version and model are included, because improving the prompt must miss the
     * cache rather than serve a conclusion the old one drew.
     */
    public static String resolutionFingerprint(List<Observed> subject, String model,
                                               int promptVersion) {
        List<Long> ids = new ArrayList<>();
        for (Observed o : subject) ids.add(o.id());
        return resolutionFingerprintOf(reconcile(subject), ids, model, promptVersion);
    }

    /**
     * The same key, computed from a candidate that has already been assembled.
     *
     * <p>Stage 6 works from a candidate row and its membership, not from a list of {@code Observed}
     * - past the seven-day window the payloads are gone and the {@code Observed} objects cannot be
     * rebuilt, while the membership ids and the reconciled fields both survive. One implementation
     * for both callers, because two ways of computing a cache key is two ways of missing it and
     * paying twice.
     */
    public static String resolutionFingerprintOf(Reconciled reconciled, List<Long> observationIds,
                                                 String model, int promptVersion) {
        return resolutionFingerprintOf(reconciled, observationIds, List.of(), model, promptVersion);
    }

    /**
     * The same key, including the LIVE ROWS THE RESOLVER WAS OFFERED.
     *
     * <p>The identity question is not only "who are these sightings about", it is "and is that
     * person one of these". So the offered rows are part of the question, and a new live profile of
     * the same name at the same employer changes it completely: the stored answer was given when
     * there was nobody to confuse this person with.
     *
     * <p>Without this the fingerprint could match while the question had changed underneath it -
     * the observation ids and the values are untouched when somebody else gets published - and a
     * verdict of "one person, and not a duplicate of anything offered" would go on standing after
     * the thing it would have been a duplicate of appeared.
     */
    public static String resolutionFingerprintOf(Reconciled reconciled, List<Long> observationIds,
                                                 List<Long> offeredIds,
                                                 String model, int promptVersion) {
        List<Long> ids = new ArrayList<>(observationIds);
        ids.sort(null);
        List<Long> offered = new ArrayList<>(offeredIds == null ? List.of() : offeredIds);
        offered.sort(null);

        StringBuilder sb = new StringBuilder("identity|").append(model).append('|')
            .append(promptVersion).append('|');
        for (Long id : ids) sb.append(id).append(',');
        sb.append('|');
        for (Long id : offered) sb.append(id).append(',');
        sb.append('|');
        // The normalised fields too, so a replay of the same ids after an admin edited the
        // candidate's values asks a different question rather than reading the old answer.
        for (String field : ALL_FIELDS) {
            sb.append(field).append('=').append(reconciled.normalized(field)).append(';');
        }
        return sha256Hex(sb.toString());
    }

    /** The research call's cache key: the claim and its freshness window, and nothing about the candidate. */
    public static String researchFingerprint(String claimKind, String claimKey, String model,
                                             int promptVersion) {
        return sha256Hex("research|" + claimKind + '|' + claimKey + '|' + model + '|' + promptVersion);
    }

    private static String sha256Hex(String input) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of()
                .formatHex(digest.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the platform", impossible);
        }
    }

    static boolean notBlank(String s) { return s != null && !s.isBlank(); }

    private static String trimOrNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
