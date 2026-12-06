package org.werkpages.repository;

import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.SqlClient;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import java.util.ArrayList;
import java.util.List;

/**
 * What research established about a <em>claim</em>, and the cache that stops it being re-paid for.
 *
 * <h2>Keyed on the claim, never on the candidate</h2>
 *
 * <p>"Generac exists, here is its site" is reusable by every candidate at Generac forever. "Searched
 * for this name at this company and found nothing" is reusable for 30 days. That is what makes the
 * system cheaper as the directory grows rather than more expensive: the hundredth candidate at an
 * employer reuses what the first established about it.
 *
 * <h2>A negative result is evidence and is cached</h2>
 *
 * <p>This is the single biggest saving available. The overwhelming majority of the 1,098 verdicts
 * bought on 2026-12-02 said, in effect, "nothing public supports this", and nothing recorded that,
 * so every pass re-paid to rediscover the same absence.
 *
 * <p>A provider error is <b>not</b> a {@code nothing_found}. It populates no cache entry and does
 * not count against the claim, because caching a failure as an absence would make one outage look
 * like thirty days of established negatives.
 *
 * <h2>Freshness by claim kind</h2>
 *
 * <table>
 *   <tr><td>{@code company_exists}</td><td>indefinitely</td>
 *       <td>companies do not stop having existed</td></tr>
 *   <tr><td>{@code person_at_company}</td><td>90 days</td><td>people change jobs</td></tr>
 *   <tr><td>{@code title_at_company}</td><td>90 days</td>
 *       <td>titles change more often than employers</td></tr>
 *   <tr><td>{@code nothing_found}</td><td>30 days</td>
 *       <td>an absence is weaker evidence than a presence and should decay faster</td></tr>
 * </table>
 */
public class CandidateEvidenceRepository {

    public static final String CLAIM_COMPANY_EXISTS    = "company_exists";
    public static final String CLAIM_PERSON_AT_COMPANY = "person_at_company";
    public static final String CLAIM_TITLE_AT_COMPANY  = "title_at_company";

    public static final String OUTCOME_SUPPORTS      = "supports";
    public static final String OUTCOME_CONTRADICTS   = "contradicts";
    public static final String OUTCOME_NOTHING_FOUND = "nothing_found";

    /**
     * A model claimed support and no passage stands behind it. NOT an absence.
     *
     * <p>Kept out of the negative cache deliberately: recording "we could not establish this" as
     * "there is nothing to establish" would stop the claim ever being researched properly, because
     * {@link #hasFreshAnswer} would answer for it. It can never satisfy a publication gate, and it
     * is kept rather than discarded so an operator can see that support was once asserted and did
     * not hold up. See V126.
     */
    public static final String OUTCOME_UNVERIFIED    = "unverified";

    public static final String SOURCE_RESEARCH         = "research";
    public static final String SOURCE_IMPORTED_VERDICT = "imported_verdict";

    /** Indefinite, expressed as a number of days large enough to mean it. */
    public static final int FRESHNESS_INDEFINITE_DAYS = 36500;
    public static final int FRESHNESS_EMPLOYMENT_DAYS = 90;
    public static final int FRESHNESS_ABSENCE_DAYS    = 30;

    private final SqlClient db;

    public CandidateEvidenceRepository(SqlClient db) {
        this.db = db;
    }

    /**
     * How long a finding of this kind may be reused.
     *
     * <p>The absence window wins over the claim window, because an absence of evidence about a
     * company is still an absence and should decay at the absence rate.
     */
    public static int freshnessDays(String claimKind, String outcome) {
        if (OUTCOME_NOTHING_FOUND.equals(outcome)) return FRESHNESS_ABSENCE_DAYS;
        if (CLAIM_COMPANY_EXISTS.equals(claimKind)) return FRESHNESS_INDEFINITE_DAYS;
        return FRESHNESS_EMPLOYMENT_DAYS;
    }

    /**
     * Every usable finding for one claim, newest first.
     *
     * <p>Each row is filtered against its OWN freshness window, computed in SQL from its kind and
     * outcome. Doing it here rather than in the caller means a stale row cannot reach a decision by
     * being read through a path that forgot to check, which is how a 30-day absence would otherwise
     * quietly become permanent.
     *
     * <p>A {@code contradicts} row is returned like any other, because the engine has to be able to
     * see it. Evidence that argues against a claim must be able to stop a publication, or storing it
     * is theatre.
     */
    public Future<List<Row>> freshFor(String claimKind, String claimKey) {
        return db.preparedQuery("""
                SELECT id, claim_kind, claim_key, outcome, url, excerpt, retrieved_at,
                       model, prompt_version, source,
                       passage_verified, verification, verified_at, http_status
                  FROM candidate_evidence
                 WHERE claim_kind = $1 AND claim_key = $2
                   /*
                     UNVERIFIED IS NOT AN ANSWER AND MUST NOT SUPPRESS ONE.

                     hasFreshAnswer is "is there a cached answer" and research is skipped when
                     there is. An unverified row means a model asserted support and nothing was
                     retrieved to back it: nothing has been established either way, and letting it
                     sit in the cache would stop the claim ever being researched properly. It is
                     visible to the admin surface through allFor and to nothing else.
                   */
                   AND outcome <> 'unverified'
                   AND retrieved_at >= now() - (
                        CASE
                          WHEN outcome = 'nothing_found'      THEN $3
                          WHEN claim_kind = 'company_exists'  THEN $4
                          ELSE $5
                        END || ' days')::interval
                 ORDER BY
                   -- A contradiction first, so a caller that reads only the head sees the thing
                   -- that blocks rather than the thing that permits.
                   (outcome = 'contradicts') DESC,
                   retrieved_at DESC
                 LIMIT 50
                """)
            .execute(Tuple.of(claimKind, claimKey,
                              String.valueOf(FRESHNESS_ABSENCE_DAYS),
                              String.valueOf(FRESHNESS_INDEFINITE_DAYS),
                              String.valueOf(FRESHNESS_EMPLOYMENT_DAYS)))
            .map(CandidateEvidenceRepository::rowList);
    }

    /**
     * Every fresh {@code title_at_company} finding about this person at this employer, whatever
     * title it names.
     *
     * <p>{@link #freshFor} needs the exact claim key, and a title claim's key is
     * {@code name@company#title} - so asking for one means already knowing the title, which is
     * precisely what a four-field search does not have. Research is what supplies it, and this is
     * how the answer gets back: match on the {@code name@company#} prefix and let the row name the
     * title.
     *
     * <p>{@code starts_with} rather than LIKE, because a normalised employer may legitimately
     * contain {@code %} or {@code _} and a LIKE pattern would read those as wildcards. The same
     * per-row freshness windows as {@link #freshFor}, computed in SQL for the same reason: a stale
     * row must not reach a decision through a path that forgot to check.
     *
     * <p>The prefix is built by the caller with {@code titleAtCompanyKey}'s own prefix,
     * {@code personAtCompanyKey(name, company) + "#"}, so there is one definition of the key
     * shape and it lives with the other claim keys rather than being spelled a second time here.
     */
    public Future<List<Row>> freshTitleClaimsFor(String keyPrefix) {
        String prefix = keyPrefix == null ? "" : keyPrefix;
        return db.preparedQuery("""
                SELECT id, claim_kind, claim_key, outcome, url, excerpt, retrieved_at,
                       model, prompt_version, source,
                       passage_verified, verification, verified_at, http_status
                  FROM candidate_evidence
                 WHERE claim_kind = 'title_at_company'
                   AND starts_with(claim_key, $1)
                   AND outcome <> 'unverified'
                   AND retrieved_at >= now() - (
                        CASE WHEN outcome = 'nothing_found' THEN $2 ELSE $3 END || ' days')::interval
                 ORDER BY (outcome = 'contradicts') DESC, retrieved_at DESC
                 LIMIT 50
                """)
            .execute(Tuple.of(prefix,
                              String.valueOf(FRESHNESS_ABSENCE_DAYS),
                              String.valueOf(FRESHNESS_EMPLOYMENT_DAYS)))
            .map(CandidateEvidenceRepository::rowList);
    }

    /**
     * Everything ever recorded for these claims, fresh or not, verified or not.
     *
     * <p>For the admin card only. It deliberately does NOT apply the freshness windows and does
     * NOT exclude unverified rows, because an operator asking "what did we find out about this
     * person" needs to see the expired absence and the claim that did not hold up - those are the
     * two rows that explain why a candidate is sitting where it is.
     *
     * @param kindAndKeys entries of the form {@code claimKind|claimKey}
     */
    public Future<List<Row>> allFor(List<String> kindAndKeys) {
        if (kindAndKeys == null || kindAndKeys.isEmpty()) {
            return Future.succeededFuture(List.of());
        }
        List<String> kinds = new ArrayList<>();
        List<String> keys  = new ArrayList<>();
        for (String entry : kindAndKeys) {
            int bar = entry.indexOf('|');
            if (bar <= 0) continue;
            kinds.add(entry.substring(0, bar));
            keys.add(entry.substring(bar + 1));
        }
        if (kinds.isEmpty()) return Future.succeededFuture(List.of());
        return db.preparedQuery("""
                SELECT id, claim_kind, claim_key, outcome, url, excerpt, retrieved_at,
                       model, prompt_version, source,
                       passage_verified, verification, verified_at, http_status
                  FROM candidate_evidence
                 WHERE (claim_kind, claim_key) IN (
                        SELECT * FROM unnest($1::text[], $2::text[]))
                 ORDER BY retrieved_at DESC
                 LIMIT 100
                """)
            /*
              addArrayOfString TWICE, not Tuple.of(array, array).

              Tuple.of has an (Object, Object...) overload, and the compiler picks it for two
              arrays: the second one SPREADS, so a query with two placeholders was handed three
              parameters and the driver refused it. Built explicitly instead, which is also the
              idiom the rest of this codebase uses for array parameters.
            */
            .execute(Tuple.tuple()
                .addArrayOfString(kinds.toArray(new String[0]))
                .addArrayOfString(keys.toArray(new String[0])))
            .map(CandidateEvidenceRepository::rowList);
    }

    /**
     * Whether this claim has a usable cached answer, so no research call is needed.
     *
     * <p>Includes a cached {@code nothing_found} inside its window: the candidate stays
     * {@code awaiting_evidence} rather than being escalated for a search that was already tried and
     * came back empty. Research is re-attempted when the window expires, when a new observation
     * changes the claim - a fuller name, a resolved employer - or when an admin asks.
     */
    public Future<Boolean> hasFreshAnswer(String claimKind, String claimKey) {
        return freshFor(claimKind, claimKey).map(rows -> !rows.isEmpty());
    }

    /** Whether anything fresh CONTRADICTS this claim, which blocks automatic publication. */
    public Future<Boolean> isContradicted(String claimKind, String claimKey) {
        return freshFor(claimKind, claimKey).map(rows -> {
            for (Row r : rows) {
                if (OUTCOME_CONTRADICTS.equals(r.getString("outcome"))) return true;
            }
            return false;
        });
    }

    /**
     * Records a finding.
     *
     * <p>Append-only: a second answer about one claim is a second observation of the world, not a
     * correction of the first. Overwriting would lose the fact that a page said one thing in
     * November and another in December, which is exactly what a 90-day window exists to notice.
     */
    public Future<Long> record(SqlConnection conn, String claimKind, String claimKey, String outcome,
                               String url, String excerpt, String model, Integer promptVersion,
                               String source) {
        return record(conn, claimKind, claimKey, outcome, url, excerpt, model, promptVersion,
                      source, false, null, null);
    }

    /**
     * Records a finding, with how its passage was established.
     *
     * <p>{@code passageVerified} is the gate on {@link #OUTCOME_SUPPORTS}: the database refuses a
     * {@code supports} row without it (V126, {@code evidence_supports_is_verified}). It is a
     * parameter rather than something inferred from the excerpt, because the only thing that can
     * establish it is a fetch, and a method that guessed would be a method that lies.
     *
     * @param passageVerified a document was retrieved from {@code url} and a passage in it names
     *                        this claim's subject beside its employer
     * @param verification    one of the {@link org.werkpages.service.SourcePassageVerifier}
     *                        vocabulary constants, or null when nothing was attempted
     * @param httpStatus      the status of the fetch, when one was made
     */
    public Future<Long> record(SqlConnection conn, String claimKind, String claimKey, String outcome,
                               String url, String excerpt, String model, Integer promptVersion,
                               String source, boolean passageVerified, String verification,
                               Integer httpStatus) {
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                INSERT INTO candidate_evidence
                  (claim_kind, claim_key, outcome, url, excerpt, model, prompt_version, source,
                   passage_verified, verification, verified_at, http_status)
                VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10,
                        CASE WHEN $10::text IS NULL THEN NULL ELSE now() END, $11)
                RETURNING id
                """)
            .execute(Tuple.of(claimKind, claimKey, outcome,
                              OUTCOME_NOTHING_FOUND.equals(outcome) ? null : url,
                              excerpt, model, promptVersion,
                              source == null ? SOURCE_RESEARCH : source)
                     .addBoolean(passageVerified).addString(verification).addInteger(httpStatus))
            .map(rows -> rows.iterator().next().getLong("id"));
    }

    /**
     * Imports the usable half of the 1,098 verdicts already paid for, as EVIDENCE and never as
     * decisions.
     *
     * <p>{@code manager_auto_reviews} holds, per manager, a verdict, a confidence, a reason, a
     * corroboration level, an evidence blob, the model and the prompt version. Two of those are
     * reusable and two are not:
     *
     * <table>
     *   <tr><td>{@code corroboration = 'none'}</td>
     *       <td><b>Evidence.</b> A search ran and found nothing, which is a real finding</td></tr>
     *   <tr><td>{@code evidence} pages, a claimed corroboration</td>
     *       <td><b>A lead.</b> Imported {@code unverified}: nothing was retrieved</td></tr>
     *   <tr><td>{@code verdict}, {@code confidence}</td>
     *       <td><b>Not a decision.</b> A prior, shown with its prompt version</td></tr>
     * </table>
     *
     * <p>They were produced by prompt versions 3 and 4, on single rows, under no decision policy.
     * Importing them as decisions would carry forward conclusions drawn under rules that no longer
     * exist, which is why every row written here is {@code source = 'imported_verdict'} and the
     * engine weighs it differently.
     *
     * <p>A {@code corroboration = 'none'} verdict becomes a {@code nothing_found} with its original
     * timestamp, so it decays on the absence window from when it was actually learned rather than
     * from when it was imported. That is the whole value of the import: roughly 950 of those
     * verdicts were absences, and reusing them is the difference between starting the pipeline with
     * a cold cache and starting it with a warm one.
     *
     * <p><b>A verdict that CLAIMED corroboration becomes {@code unverified}, never support and
     * never an absence.</b> Its url is a search result and its excerpt is the model's prose, so
     * nothing was ever retrieved from the page: under V126 that cannot be support. Nor may it be
     * folded into {@code nothing_found}, which is the tempting shortcut and the wrong one - an
     * absence suppresses research for thirty days, so recording "we could not establish this" as
     * "there is nothing to establish" would stop the claim ever being researched properly. An
     * unverified row establishes nothing, suppresses nothing, and is visible to an operator as
     * the record that support was once asserted and did not hold up.
     *
     * @return how many evidence rows were created
     */
    public Future<Integer> importPurchasedVerdicts(int limit) {
        return db.preparedQuery("""
                INSERT INTO candidate_evidence
                  (claim_kind, claim_key, outcome, url, excerpt, retrieved_at, model,
                   prompt_version, source, passage_verified, verification)
                SELECT
                  'person_at_company',
                  lower(regexp_replace(trim(m.name), '\\s+', ' ', 'g')) || '@' ||
                  lower(regexp_replace(trim(coalesce(m.company, '')), '\\s+', ' ', 'g')),
                  /*
                    A VERDICT BECOMES SUPPORT ONLY IF ITS OWN TEXT NAMES THE PERSON, and is
                    imported as an absence otherwise.

                    These rows carry a model's prose as their excerpt and a URL lifted from its
                    first search result. "Corroborated" with a reason that never mentions the
                    subject establishes nothing about them - it is the same failure as an article
                    naming a company, a person and a job title and establishing none of the three
                    relationships between them. The engine validates this again at the point of
                    use; refusing it here as well means a row that could never be relied on is not
                    sitting in the table looking like corroboration.
                  */
                  CASE
                    WHEN r.corroboration IN ('corroborated','partly')
                     AND position(lower(regexp_replace(trim(m.name), '\s+', ' ', 'g'))
                                  in lower(coalesce(r.reason, ''))) > 0
                      THEN 'unverified'
                    ELSE 'nothing_found'
                  END,
                  -- A URL only where one was actually recorded. The constraint refuses a
                  -- 'supports' with no page, which is the right refusal: a corroboration level
                  -- with no source behind it is an opinion, and importing it as a finding would
                  -- launder it into one.
                  CASE WHEN r.corroboration IN ('corroborated','partly')
                        AND position(lower(regexp_replace(trim(m.name), '\s+', ' ', 'g'))
                                     in lower(coalesce(r.reason, ''))) > 0
                       THEN r.evidence #>> '{pages,0,url}' END,
                  left(coalesce(r.reason, ''), 2000),
                  -- THE ORIGINAL TIMESTAMP, so an absence decays from when it was learned.
                  r.created_at,
                  r.model,
                  r.prompt_version,
                  'imported_verdict',
                  -- NOTHING WAS RETRIEVED FOR ANY OF THESE. The url is a search result and the
                  -- excerpt is the model's prose, so no imported row can be support.
                  FALSE,
                  CASE WHEN r.corroboration IN ('corroborated','partly')
                       THEN 'not_attempted' END
                  FROM manager_auto_reviews r
                  JOIN managers m ON m.id = r.manager_id
                 WHERE r.verdict <> 'error'
                   AND r.corroboration IS NOT NULL
                   -- Only where a 'supports' can name its page, or it is an absence. Otherwise the
                   -- row would be refused by evidence_supports_has_url and abort the whole import.
                   AND (r.corroboration = 'none'
                        OR r.evidence #>> '{pages,0,url}' IS NOT NULL)
                   AND NOT EXISTS (
                         SELECT 1 FROM candidate_evidence e
                          WHERE e.source = 'imported_verdict'
                            AND e.claim_kind = 'person_at_company'
                            AND e.claim_key =
                                lower(regexp_replace(trim(m.name), '\\s+', ' ', 'g')) || '@' ||
                                lower(regexp_replace(trim(coalesce(m.company, '')),
                                                     '\\s+', ' ', 'g'))
                            AND e.retrieved_at = r.created_at)
                 ORDER BY r.created_at
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .map(RowSet::rowCount);
    }

    /**
     * Erases evidence whose claim key names a person, for a removal request.
     *
     * <p>The claim key formats put the normalised name first - {@code name@company} and
     * {@code name@company#title} - so a prefix match reaches both without reaching a company-exists
     * row, which names no person and must survive.
     *
     * <p>A prefix and not a substring: {@code LIKE '%name%'} would erase a different person whose
     * employer happened to contain the name, and over-erasure in a privacy mechanism is still
     * destroying somebody's data without being asked to.
     */
    public Future<Integer> eraseByNormalizedName(SqlConnection conn, String normalizedName) {
        if (normalizedName == null || normalizedName.isBlank()) {
            return Future.succeededFuture(0);
        }
        SqlClient client = conn == null ? db : conn;
        return client.preparedQuery("""
                DELETE FROM candidate_evidence
                 WHERE claim_kind IN ('person_at_company','title_at_company')
                   AND (claim_key = $1 || '@' OR claim_key LIKE $1 || '@%')
                """)
            .execute(Tuple.of(normalizedName))
            .map(RowSet::rowCount);
    }

    /** How much of the evidence being read was already in the cache: the reuse-rate metric. */
    public Future<Row> reuseStats(int days) {
        return db.preparedQuery("""
                SELECT count(*)                                           AS rows_total,
                       count(*) FILTER (WHERE source = 'imported_verdict') AS imported,
                       count(*) FILTER (WHERE outcome = 'nothing_found')   AS absences,
                       count(*) FILTER (WHERE outcome = 'supports')        AS supports,
                       count(*) FILTER (WHERE outcome = 'contradicts')     AS contradictions,
                       count(DISTINCT claim_key)                           AS distinct_claims
                  FROM candidate_evidence
                 WHERE retrieved_at >= now() - ($1 || ' days')::interval
                """)
            .execute(Tuple.of(String.valueOf(days)))
            .map(rows -> rows.iterator().next());
    }

    private static List<Row> rowList(RowSet<Row> rows) {
        List<Row> out = new ArrayList<>();
        for (Row r : rows) out.add(r);
        return out;
    }
}
