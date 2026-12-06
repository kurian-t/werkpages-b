package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.Tuple;

/**
 * The hard gates a candidate must pass before anything is spent on it or published from it.
 *
 * <h2>The value checks are shared with {@code firstGate}, in one implementation</h2>
 *
 * <p>They used to be restated here, because {@code firstGate} takes a {@code managers.id} and runs
 * one SQL CASE over that row while a candidate has no manager row - that is the entire
 * architecture. Two expressions of the same four rules is a drift risk no build step could see, so
 * they now live in {@link HardGate} and both callers reach them. What remains here is what is
 * genuinely particular to a candidate: the extra name validation below, and the database gates.
 *
 * <p>The submitter checks in {@code firstGate} - banned, open proof challenge, confidence below the
 * watch threshold - have no counterpart here, and their absence is not an omission. A candidate
 * reconstructed from anonymous searches has no submitter: there is no account to be banned, no
 * challenge to be open and no confidence score to be below anything. The abuse controls that do
 * apply to it are the per-address search cap, the company-creation cap and the repetition signals.
 *
 * <h2>The value checks are deliberately deterministic</h2>
 *
 * <p>An address or a link under somebody's name is a privacy leak rather than a matter of
 * judgement, so it is refused by code before a model is asked anything. The same reasoning covers
 * control characters and names that are mostly not letters.
 */
public final class DiscoveryGate {

    /** A refusal, or null when the candidate passes. */
    public record Refusal(String reason, String detail) {}

    private DiscoveryGate() {}

    /**
     * The checks that need nothing but the values. Pure, so the parity test can drive it directly.
     *
     * <p>The four structural rules come from {@link HardGate}, which is the same code
     * {@code firstGate} now runs, in the same order. The {@link NameValidator} check after them is
     * this path's own.
     */
    public static Refusal checkValues(String name, String title) {
        /*
          THE FOUR SHARED RULES, from the one place that defines them.

          HardGate is a faithful port of firstGate's SQL, which means it measures the RAW name
          length rather than the trimmed one. This path used to trim first and was therefore
          slightly laxer than the submission path about trailing whitespace; it is now identical.
        */
        HardGate.Refusal shared = HardGate.checkValues(name, title);
        if (shared != null) return new Refusal(shared.reason(), shared.detail());

        /*
          AND ONE CHECK THIS PATH ADDS. NameValidator is the product's own answer to "is this a
          person's name", and it is the same one the submission forms use. Called last, because its
          reasons are the most specific and the cheap structural checks above should claim what they
          can first.

          It is deliberately NOT in HardGate. Applying it to firstGate as well would be a new
          refusal on the live submission path, turning submissions that are accepted today into
          rejections, which is a product decision rather than a refactor.

          validatePartial, NOT validate. The strict form requires a company and a country to be
          present and refuses the submission for a field that was not filled in, which for a
          candidate reconstructed from searches means refusing everything: somebody who typed a
          name and an employer but no country has still told us about a person. validatePartial
          holds the NAME to exactly the same standard and checks the optional fields only when they
          are there, which is what it was written for - "for capturing a partial search".

          Using validate here refused every candidate the pipeline built, silently, and it read as
          the pipeline doing nothing at all.
        */
        String n = name == null ? "" : name.trim();
        NameValidator.ValidationResult validation = NameValidator.validatePartial(
            firstWord(n), restOfName(n), title, null, null);
        if (!validation.valid()) {
            return new Refusal("name_validator", validation.reason());
        }
        return null;
    }

    /**
     * The database-backed gates: a high-profile figure, and a suppressed identity.
     *
     * <p>{@code high_profile_figures} is checked BEFORE a candidate is created rather than at
     * publication, which is where {@code firstGate} already applies it: it exists so no token is
     * spent on somebody the product will not publish, and spending the token and then refusing is
     * the thing it was written to avoid.
     *
     * <p>Identity suppression is checked at retrieval for the same reason, one step stronger: a
     * suppressed identity must never become a candidate, because a candidate IS a record of the
     * person. Filtering at publication would leave their name sitting in the admin queue, assembled
     * after they asked to be forgotten.
     */
    public static Future<Refusal> checkDatabase(SqlClient db, String name, String normalizedName,
                                                String normalizedCompany, Long companyId) {
        return db.preparedQuery("""
                SELECT
                  EXISTS (
                    SELECT 1 FROM high_profile_figures h
                     WHERE h.full_name IS NOT NULL
                       AND LOWER(BTRIM(h.full_name)) = LOWER(BTRIM($1))
                       AND (h.company_id IS NULL OR h.company_id = $4)) AS high_profile,
                  EXISTS (
                    SELECT 1 FROM identity_suppressions s
                     WHERE s.normalized_name = $2
                       AND (s.normalized_company IS NULL
                            OR s.normalized_company = COALESCE($3, s.normalized_company)))
                    AS suppressed,
                  (SELECT s.reason FROM identity_suppressions s
                     WHERE s.normalized_name = $2
                       AND (s.normalized_company IS NULL
                            OR s.normalized_company = COALESCE($3, s.normalized_company))
                     ORDER BY s.normalized_company NULLS FIRST LIMIT 1) AS suppression_reason
                """)
            .execute(Tuple.of(name, normalizedName, normalizedCompany, companyId))
            .map(rows -> {
                var r = rows.iterator().next();
                if (Boolean.TRUE.equals(r.getBoolean("high_profile"))) {
                    return new Refusal("high_profile_figure",
                        "a figure on the high-profile list, which this product does not publish "
                      + "from an anonymous search");
                }
                if (Boolean.TRUE.equals(r.getBoolean("suppressed"))) {
                    return new Refusal("identity_suppressed",
                        "suppressed: " + r.getString("suppression_reason")
                      + ". A pipeline that rebuilds people from searches must never recreate "
                      + "somebody who asked to be removed");
                }
                return null;
            });
    }

    private static String firstWord(String name) {
        String[] parts = name.trim().split("\\s+", 2);
        return parts[0];
    }

    private static String restOfName(String name) {
        String[] parts = name.trim().split("\\s+", 2);
        return parts.length > 1 ? parts[1] : "";
    }
}
