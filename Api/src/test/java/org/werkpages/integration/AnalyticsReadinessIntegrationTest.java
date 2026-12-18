package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.AnalyticsReadinessRepository;
import org.werkpages.repository.AnalyticsReadinessRepository.Dimension;
import org.werkpages.service.AnalyticsReadinessService;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V140: the Analytics Readiness surface, against a real database.
 *
 * <h2>Why every one of these needs a database</h2>
 *
 * <p>The behaviour under test is almost entirely a question of which rows a predicate selects:
 * whether a platform example is counted, whether an erased contributor's ratings survive while
 * their identity does not, whether a rating follows the employer it was about rather than the one
 * its manager works for now. A mocked repository would assert that the service calls the
 * repository, which is not the question.
 *
 * <h2>The assertions that were design arguments first</h2>
 *
 * <p>Each of these was a claim made in the design and is a test rather than a paragraph:
 *
 * <ul>
 *   <li><b>Erasure does not cost a rating, and does not leave a contributor.</b> This is the
 *       single most important property of the whole feature. The rating stays published and keeps
 *       counting; the contributor leaves the known count and appears in the unattributed one.</li>
 *   <li><b>Concentration reports indeterminate, never a pass.</b> Where too little of a cohort
 *       carries an identifiable contributor, a concentration figure would understate concentration,
 *       and a criterion that passed on understated evidence is worse than one that declines.</li>
 *   <li><b>Depth is not a populated period.</b> A cohort with an old rating and little volume
 *       inside a window reads unavailable for that window.</li>
 *   <li><b>A comparison needs both of its periods.</b> A sufficient current period against a nearly
 *       empty previous one is not a comparison.</li>
 *   <li><b>Non-additive measures are not obtained by subtraction.</b> The leave-one-out distinct
 *       contributor count is asserted against the value a direct query gives and against the value
 *       subtraction would wrongly have given.</li>
 *   <li><b>A half-written snapshot is invisible.</b> Publication is atomic or it is nothing.</li>
 * </ul>
 */
@Testcontainers
class AnalyticsReadinessIntegrationTest {

    static SharedPostgres.Db postgres =
        SharedPostgres.databaseFor(AnalyticsReadinessIntegrationTest.class);

    static Pool pool;
    static AnalyticsReadinessRepository repo;
    static AnalyticsReadinessService service;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations")
            .load()
            .migrate();

        pool = PgPool.pool(new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(5));

        repo    = new AnalyticsReadinessRepository(pool);
        service = new AnalyticsReadinessService(repo, pool);

        /*
          THE SEEDED CRITERIA, KEPT SOMEWHERE THEY CAN BE PUT BACK.

          One test edits a threshold to prove that editing one takes effect, and the edit is a row
          in a table the migration seeded. Without this, that test leaks its new threshold into
          every test that runs after it AND into every later run against the same container, which
          is the kind of order-dependence that produces a suite passing alone and failing together.
        */
        pool.query("CREATE TABLE IF NOT EXISTS _criteria_seed AS SELECT * FROM readiness_criteria")
            .execute().toCompletionStage().toCompletableFuture().join();
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("DELETE FROM analytics_readiness_snapshot_runs").execute());
        /*
          The append-only trigger refuses DELETE, which is the point of it. Disabled for the
          fixture reset only, and re-enabled immediately: a test that left it off would be a test
          that stopped proving the guard exists.
        */
        await(pool.query("ALTER TABLE analytics_readiness_snapshots DISABLE TRIGGER analytics_snapshots_append_only").execute());
        await(pool.query("DELETE FROM analytics_readiness_snapshots").execute());
        await(pool.query("ALTER TABLE analytics_readiness_snapshots ENABLE TRIGGER analytics_snapshots_append_only").execute());
        await(pool.query("DELETE FROM analytics_readiness_privacy_status").execute());
        await(pool.query("TRUNCATE reviews, managers, companies, users, career_history CASCADE").execute());
        await(pool.query("DELETE FROM role_aliases").execute());
        /*
          PUT THE SETTINGS ROW BACK, and the reason is not obvious.

          TRUNCATE ... CASCADE truncates every table carrying a foreign key INTO the named ones,
          and platform_settings.s4_activated_by references users(id). So truncating users empties
          the one-row settings table, every read of it returns nothing, and the whole surface
          fails with NoSuchElementException rather than anything that names the cause.
        */
        await(pool.query(
            "INSERT INTO platform_settings (only_row) VALUES (TRUE) ON CONFLICT DO NOTHING")
            .execute());
        await(pool.query("""
            UPDATE readiness_criteria c
               SET threshold = s.threshold,
                   absolute_allowance = s.absolute_allowance,
                   enabled = s.enabled
              FROM _criteria_seed s
             WHERE s.id = c.id
            """).execute());
        // Back to the seeded defaults, so a test that edits a threshold cannot leak into the next.
        await(pool.query("""
            UPDATE platform_settings
               SET analytics_min_cohort_ratings = 5,
                   analytics_min_cohort_contributors = 3,
                   analytics_attribution_coverage_floor = 0.700,
                   analytics_reporting_timezone = 'UTC'
            """).execute());
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // What counts as genuine employee feedback
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Eligibility {

        @Test
        void aPlatformExampleCountsNowhere() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));
            givenExample(boss, company);

            Row platform = onlyCohort(Dimension.PLATFORM);
            assertEquals(1L, platform.getLong("eligible_ratings"),
                "an example is a demonstration tile, not an employee's opinion. If this is 2 the "
                + "dashboard is selling invented scores as feedback");
        }

        @Test
        void aHeldRatingAndARejectedOneCountNowhere() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"), "live");
            givenRating(boss, company, 1.0, givenUser("b@x.test"), "held");
            givenRating(boss, company, 1.0, givenUser("c@x.test"), "rejected");

            assertEquals(1L, onlyCohort(Dimension.PLATFORM).getLong("eligible_ratings"),
                "a rating awaiting moderation and one refused by it are both not published, so "
                + "neither is evidence of anything saleable");
        }

        @Test
        void aSoftDeletedRatingCountsNowhere() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            UUID id = givenRating(boss, company, 4.0, givenUser("a@x.test"));
            await(pool.preparedQuery("UPDATE reviews SET deleted_at = now() WHERE id = $1")
                .execute(Tuple.of(id)));

            assertEquals(0L, onlyCohort(Dimension.PLATFORM).getLong("eligible_ratings"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Erasure: the property the whole feature is constrained by
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class ErasureAndUnlinking {

        /**
         * THE CENTRAL ASSERTION OF THIS FEATURE.
         *
         * <p>Erasure severs a contributor from their ratings and mints a different handle per row
         * so they cannot be relinked. The rating stays published and keeps counting, because
         * deleting somebody's opinions is not what deleting an account means. So the rating count
         * must not move and the contributor must leave the KNOWN count and appear in the
         * unattributed one.
         *
         * <p>If this test ever reports a falling rating count, a commercial figure is destroying
         * contributions. If it reports an unchanged contributor count, something is reconstructing
         * an identity the erasure removed.
         */
        @Test
        void anErasedContributorsRatingStillCountsButTheirIdentityDoesNot() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            UUID user    = givenUser("gone@x.test");
            givenRating(boss, company, 4.0, user);

            Row before = onlyCohort(Dimension.PLATFORM);
            assertEquals(1L, before.getLong("eligible_ratings"));
            assertEquals(1L, before.getLong("known_contributors"));
            assertEquals(0L, before.getLong("unattributed_ratings"));

            erase(user);

            Row after = onlyCohort(Dimension.PLATFORM);
            assertEquals(1L, after.getLong("eligible_ratings"),
                "the rating survives the erasure: the opinion stays published and keeps counting");
            assertEquals(0L, after.getLong("known_contributors"),
                "the contributor does not survive it, and nothing may reconstruct them");
            assertEquals(1L, after.getLong("unattributed_ratings"));
            assertEquals(1L, after.getLong("unattributed_erased"),
                "author_erased separates an erased contribution from a genuinely anonymous one, "
                + "which is the only reason the breakdown can be offered at all");
            assertEquals(0L, after.getLong("unattributed_anonymous"));
        }

        @Test
        void theContributorFigureIsARangeAndNeverASingleNumber() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            UUID user    = givenUser("gone@x.test");
            givenRating(boss, company, 4.0, user);
            givenAnonymousRating(boss, company, 3.0);
            erase(user);

            JsonObject contributors = await(service.overview())
                .getJsonObject("totals").getJsonObject("contributors");

            assertEquals(0L, contributors.getLong("known"));
            assertEquals(2L, contributors.getLong("atMost"),
                "two unattributed ratings could have come from one person or from two, and "
                + "nothing in the database can say which. The range says so instead of guessing");
            assertNotNull(contributors.getString("note"));
        }

        @Test
        void anUnlinkedRatingStillCountsAsARating() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            UUID user    = givenUser("left@x.test");
            UUID rating  = givenRating(boss, company, 4.0, user);

            // The severance unlinkByOwner performs, in the shape the sweep also leaves behind.
            await(pool.preparedQuery(
                    "UPDATE reviews SET user_id = NULL, unlinked_at = now() WHERE id = $1")
                .execute(Tuple.of(rating)));

            Row after = onlyCohort(Dimension.PLATFORM);
            assertEquals(1L, after.getLong("eligible_ratings"),
                "unlinking severs the author, not the rating. It stays published and keeps counting");
            assertEquals(1L, after.getLong("unattributed_unlinked"));
            assertEquals(0L, after.getLong("unattributed_erased"));
            assertEquals(0L, after.getLong("unattributed_anonymous"),
                "the breakdown is mutually exclusive, so an unlinked rating is not also counted "
                + "as anonymous");
        }

        @Test
        void theUnattributedBreakdownAlwaysSumsToTheTotal() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            UUID erased  = givenUser("erased@x.test");
            UUID left    = givenUser("left@x.test");
            givenRating(boss, company, 4.0, erased);
            UUID unlinked = givenRating(boss, company, 4.0, left);
            givenAnonymousRating(boss, company, 3.0);
            givenRating(boss, company, 5.0, givenUser("stays@x.test"));

            erase(erased);
            await(pool.preparedQuery(
                    "UPDATE reviews SET user_id = NULL, unlinked_at = now() WHERE id = $1")
                .execute(Tuple.of(unlinked)));

            Row row = onlyCohort(Dimension.PLATFORM);
            long total = row.getLong("unattributed_ratings");
            long parts = row.getLong("unattributed_erased")
                       + row.getLong("unattributed_unlinked")
                       + row.getLong("unattributed_anonymous");
            assertEquals(3L, total);
            assertEquals(total, parts,
                "a breakdown that does not add up is a breakdown somebody will quote one line of");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Attribution: a rating belongs to the employment it was about
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Attribution {

        /**
         * The worked example from V101's own header: ten ratings at one employer, then the manager
         * moves. The ratings do not move with them.
         */
        @Test
        void aRatingOnAFormerEmployerStaysWithThatEmployer() throws Exception {
            long oldEmployer = givenCompany("Adobe", "Technology");
            long newEmployer = givenCompany("MSN", "Media");
            long boss = givenManager("Bob", oldEmployer);
            givenRating(boss, oldEmployer, 4.0, givenUser("a@x.test"));

            // Bob changes employer. The directory follows them; the rating must not.
            await(pool.preparedQuery("UPDATE managers SET company_id = $1 WHERE id = $2")
                .execute(Tuple.of(newEmployer, boss)));

            var byCompany = await(repo.cohorts(Dimension.COMPANY));
            assertEquals(1, byCompany.size());
            assertEquals(String.valueOf(oldEmployer), byCompany.get(0).getString("dimension_key"),
                "the rating is about working at Adobe. Attributing it to MSN because Bob works "
                + "there now is the retroactive attribution the redesign exists to prevent");

            var byIndustry = await(repo.cohorts(Dimension.INDUSTRY));
            assertEquals("Technology", byIndustry.get(0).getString("dimension_key"));
        }

        @Test
        void anUnresolvedRatingBelongsToNoEmployerAndIsCountedAsSuch() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            await(pool.preparedQuery("""
                    INSERT INTO reviews (manager_id, author, overall_rating, manager_company,
                                         manager_title, role_basis, attribution_basis, disposition,
                                         attributed_company_id, live_since)
                    VALUES ($1, 'vague', 3.0, 'Unknown Employer', 'Lead', 'legacy', 'unresolved',
                            'live', NULL, now())
                    """).execute(Tuple.of(boss)));

            Row platform = onlyCohort(Dimension.PLATFORM);
            assertEquals(1L, platform.getLong("eligible_ratings"),
                "it still counts toward the manager and toward the platform");
            assertEquals(1L, platform.getLong("unattributable_ratings"),
                "the volume of unattributable feedback is one of the most important numbers on "
                + "this page, so it is surfaced rather than dropped by a join");
            assertTrue(await(repo.cohorts(Dimension.COMPANY)).isEmpty(),
                "and it belongs to no company's employment figure");
        }

        @Test
        void theJobFamilyComesFromTheEmploymentTitleNotTheManagersCurrentOne() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRoleAlias("engineering manager", "engineering", "manager");
            givenRoleAlias("vp of sales",         "sales",       "vp");

            // The rating was written about an engineering manager.
            await(pool.preparedQuery("""
                    INSERT INTO reviews (manager_id, author, overall_rating, manager_company,
                                         manager_title, role_basis, attribution_basis, disposition,
                                         attributed_company_id, live_since)
                    VALUES ($1, 'a', 4.0, 'Acme', 'Engineering Manager', 'legacy', 'submitted',
                            'live', $2, now())
                    """).execute(Tuple.of(boss, company)));

            // Ada has since been promoted into something else entirely.
            await(pool.preparedQuery("UPDATE managers SET title = 'VP of Sales' WHERE id = $1")
                .execute(Tuple.of(boss)));

            var families = await(repo.cohorts(Dimension.ROLE_FAMILY));
            assertEquals(1, families.size());
            assertEquals("engineering", families.get(0).getString("dimension_key"),
                "the rating describes an engineering manager. Reading the manager's CURRENT title "
                + "would file somebody's experience of an engineer under sales");
        }

        @Test
        void anUnclassifiedRatingStaysInThePopulationAsACoverageGap() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));
            // No role_aliases row at all, so the family is unknown.

            Row platform = onlyCohort(Dimension.PLATFORM);
            assertEquals(1L, platform.getLong("eligible_ratings"));
            assertEquals(0L, platform.getLong("classified_role_family"),
                "an inner join here would hide the very rows the coverage figure is about");
            assertTrue(await(repo.cohorts(Dimension.ROLE_FAMILY)).isEmpty(),
                "an unknown family is not a cohort anybody could sell");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Criteria
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class CriteriaEvaluation {

        /**
         * CONCENTRATION REPORTS INDETERMINATE, AND INDETERMINATE IS NOT A PASS.
         *
         * <p>An erased contributor's several ratings look like several different people, so
         * concentration over a poorly attributed cohort understates concentration. A criterion
         * that passed on understated evidence would be worse than one that declines to answer.
         */
        @Test
        void concentrationIsIndeterminateWhenTooLittleOfTheCohortIsAttributed() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            // One identifiable contributor, four anonymous ratings: 20 percent coverage, well
            // under the 70 percent floor.
            givenRating(boss, company, 4.0, givenUser("a@x.test"));
            for (int i = 0; i < 4; i++) givenAnonymousRating(boss, company, 4.0);

            JsonObject verdict = verdictFor(Dimension.COMPANY, String.valueOf(company),
                                            "company_analytics");
            JsonObject criterion = criterion(verdict, "largest_contributor_share");

            assertEquals("indeterminate", criterion.getString("status"),
                "with 20 percent attribution coverage there is nothing to say about "
                + "concentration, and saying 'met' would be a claim resting on a figure that is "
                + "understated by construction");
            assertTrue(verdict.getInteger("indeterminate") >= 1);
            assertNotNull(criterion.getString("note"));
        }

        @Test
        void concentrationIsAssessedOnceEnoughOfTheCohortIsAttributed() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 10; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));

            JsonObject criterion = criterion(
                verdictFor(Dimension.COMPANY, String.valueOf(company), "company_analytics"),
                "largest_contributor_share");

            assertEquals("met", criterion.getString("status"));
            assertEquals(0.1, criterion.getDouble("actual"), 0.0001,
                "ten contributors with one rating each is ten percent, measured against the "
                + "ATTRIBUTED population because a contributor cannot hold a rating that carries "
                + "no contributor");
        }

        /**
         * THE ABSOLUTE ALLOWANCE, and the ordinary contributor it exists to stop penalising.
         *
         * <p>At thirty ratings, ten percent is three. Rev 268 deliberately allows one account two
         * ratings of one manager, so a contributor with two employments under two managers at the
         * same company holds four and is at thirteen percent having done nothing unusual.
         */
        @Test
        void theAbsoluteAllowanceSparesAnOrdinaryContributorAtSmallN() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long bossA   = givenManager("Ada", company);
            long bossB   = givenManager("Ben", company);
            long bossC   = givenManager("Cat", company);
            long bossD   = givenManager("Dan", company);
            UUID busy    = givenUser("busy@x.test");

            // Four ratings from one person across four managers at one employer. Entirely
            // ordinary for somebody who has been there a while, and four of thirty is over the
            // ten percent ceiling, which is the situation the allowance exists for.
            givenRating(bossA, company, 4.0, busy);
            givenRating(bossB, company, 4.0, busy);
            givenRating(bossC, company, 4.0, busy);
            givenRating(bossD, company, 4.0, busy);
            // Plus twenty-six others, taking the cohort to thirty.
            for (int i = 0; i < 26; i++) givenRating(bossA, company, 4.0, givenUser("u" + i + "@x.test"));

            JsonObject criterion = criterion(
                verdictFor(Dimension.COMPANY, String.valueOf(company), "company_analytics"),
                "largest_contributor_share");

            assertTrue(criterion.getDouble("actual") > 0.10,
                "four of thirty is over the ten percent ceiling, which is the situation the "
                + "allowance exists for");
            assertEquals(4.0, criterion.getDouble("absoluteAllowance"), 0.0001,
                "the seeded allowance is two managers' worth of ordinary participation");
            assertEquals(4L, criterion.getLong("actualCount"));
            assertEquals("met", criterion.getString("status"),
                "an ordinary contributor with two legitimate employments must not read as "
                + "somebody dominating a dataset");
        }

        @Test
        void aCohortBelowTheMinimumKeepsItsCountsAndLosesItsAverages() throws Exception {
            long company = givenCompany("Tiny", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));

            JsonObject cohort = cohortJson(Dimension.COMPANY, String.valueOf(company));

            assertEquals(1L, cohort.getLong("eligibleRatings"),
                "a cohort too small to average is not too small to count, and hiding the count "
                + "would make the gap invisible to the person whose job is to close it");
            assertTrue(cohort.getBoolean("belowMinimumCohort"));
            assertTrue(cohort.getBoolean("averagesWithheld"));
            assertNull(cohort.getJsonObject("categoryAverages"));
        }

        @Test
        void editingAThresholdChangesTheVerdictImmediately() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 10; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));

            assertEquals("not_met",
                criterion(verdictFor(Dimension.COMPANY, String.valueOf(company), "company_analytics"),
                          "eligible_ratings").getString("status"),
                "ten ratings against a seeded threshold of thirty");

            long id = criterionId("company_analytics", "eligible_ratings");
            await(service.updateCriterion(id, new java.math.BigDecimal("5"), null, null));

            assertEquals("met",
                criterion(verdictFor(Dimension.COMPANY, String.valueOf(company), "company_analytics"),
                          "eligible_ratings").getString("status"),
                "a criterion is configuration, so changing it must take effect without a deploy");
        }

        @Test
        void aCriterionCannotBeRepointedAtAnotherMetric() throws Exception {
            long id = criterionId("company_analytics", "eligible_ratings");
            await(service.updateCriterion(id, new java.math.BigDecimal("7"), null, null));

            Row row = await(pool.preparedQuery("SELECT metric FROM readiness_criteria WHERE id = $1")
                .execute(Tuple.of(id))).iterator().next();
            assertEquals("eligible_ratings", row.getString("metric"),
                "the metric decides which code path evaluates the criterion. Letting it be edited "
                + "would turn a settings screen into a way to make a criterion measure something "
                + "other than its label says");
        }

        @Test
        void aChangeThatChangesNothingIsRefused() {
            long id = criterionIdUnchecked("company_analytics", "eligible_ratings");
            Throwable err = assertThrows(Throwable.class,
                () -> await(service.updateCriterion(id, null, null, null)));
            assertTrue(String.valueOf(err.getMessage()).contains("Nothing to change")
                    || String.valueOf(err.getCause()).contains("Nothing to change"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Historical maturity
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class HistoricalMaturity {

        /**
         * DEPTH IS NOT A POPULATED PERIOD.
         *
         * <p>The founder's own illustration of this feature shows 18 and 24 months reading "not
         * yet available" while carrying the same rating count as 12 months. A cohort holding one
         * rating from three years ago has three years of depth and nothing worth selling.
         */
        @Test
        void aWindowWithDepthButNotVolumeReadsUnavailable() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            // One rating, forty months old. Plenty of elapsed history, no volume at all.
            givenRatingAgedMonths(boss, company, givenUser("old@x.test"), 40);

            JsonObject maturity = await(service.maturity(Dimension.COMPANY, String.valueOf(company)));
            JsonObject threeMonths = window(maturity, 3);

            assertFalse(threeMonths.getBoolean("available"),
                "one rating does not populate a quarter, however old it is");
            assertTrue(threeMonths.getJsonArray("unmetReasons").size() > 0);
            assertEquals("Preliminary insights", maturity.getString("capability"),
                "no window is available, so the capability stays at the bottom rung rather than "
                + "being inferred from the age of the oldest rating");
        }

        /**
         * A COMPARISON NEEDS BOTH OF ITS PERIODS, EACH ON ITS OWN MERITS.
         *
         * <p>A sufficient current quarter against a nearly empty previous one is not a
         * quarter-over-quarter comparison. Overall maturity never implies a specific comparison.
         */
        @Test
        void aComparisonIsUnavailableWhenThePreviousPeriodIsThin() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            // Comfortably past the 3-month window's thresholds, inside the last three months,
            // spread across them so the consistency test passes too.
            for (int i = 0; i < 40; i++) givenRatingAgedDays(boss, company, givenUser("a" + i + "@x.test"), 10);
            for (int i = 0; i < 40; i++) givenRatingAgedDays(boss, company, givenUser("b" + i + "@x.test"), 45);
            // And one lonely rating in the quarter before that.
            givenRatingAgedDays(boss, company, givenUser("old@x.test"), 120);

            JsonObject threeMonths = window(
                await(service.maturity(Dimension.COMPANY, String.valueOf(company))), 3);
            JsonObject comparison = threeMonths.getJsonObject("comparison");

            assertTrue(threeMonths.getBoolean("available"),
                "the current quarter is comfortably sufficient");
            assertFalse(comparison.getBoolean("previousPeriodSufficient"));
            assertFalse(comparison.getBoolean("available"),
                "there is nothing sound to compare the quarter against, so the comparison is not "
                + "offered even though the current period passes");
            assertNotNull(comparison.getString("reason"));
        }

        @Test
        void aGapInTheMiddleOfTheHistoryIsReported() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRatingAgedMonths(boss, company, givenUser("old@x.test"), 10);
            givenRatingAgedDays(boss, company, givenUser("new@x.test"), 3);

            JsonArray gaps = await(service.maturity(Dimension.COMPANY, String.valueOf(company)))
                .getJsonArray("gaps");
            int longest = gaps.getJsonObject(0).getInteger("longestGapMonths");

            assertTrue(longest >= 8,
                "a buyer sold ten months of data should not discover that eight of them are "
                + "empty, so the gap is measured rather than left to the depth figure to imply");
        }

        @Test
        void aProjectionIsRefusedWhenThereIsNotEnoughHistoryToFitOne() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRatingAgedDays(boss, company, givenUser("a@x.test"), 3);

            JsonObject projections = await(
                service.maturity(Dimension.COMPANY, String.valueOf(company)))
                .getJsonObject("projections");

            assertFalse(projections.getBoolean("available"),
                "a date printed from one month of data reads as a promise and is a guess");
            assertNotNull(projections.getString("reason"));
            assertNotNull(projections.getString("assumptions"),
                "the assumptions travel with the projection, not in a document beside it");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Leave-one-out benchmarking
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Benchmarking {

        /**
         * ADDITIVE BY SUBTRACTION, NON-ADDITIVE BY A DIRECT QUERY.
         *
         * <p>The fixture is built so the two answers differ: one contributor rates managers at
         * both companies, so subtracting the subject's distinct contributor count from the
         * industry's gives the wrong number, and the test asserts against both the right answer
         * and the wrong one.
         */
        @Test
        void distinctCountsAreNotObtainedBySubtraction() throws Exception {
            long subject = givenCompany("Acme",  "Technology");
            long other   = givenCompany("Beta",  "Technology");
            long bossA   = givenManager("Ada", subject);
            long bossB   = givenManager("Ben", other);

            UUID shared = givenUser("shared@x.test");
            givenRating(bossA, subject, 4.0, shared);
            givenRating(bossB, other,   4.0, shared);
            givenRating(bossB, other,   5.0, givenUser("only-beta@x.test"));

            JsonObject benchmark = await(service.benchmark(subject));
            JsonObject nonAdditive = benchmark.getJsonObject("nonAdditive");

            assertEquals(2L, nonAdditive.getLong("knownContributors"),
                "Beta's ratings were written by two distinct people. Subtracting Acme's one "
                + "contributor from the industry's two would give 1, which is wrong rather than "
                + "approximate: the shared contributor appears in both terms");
            assertEquals("direct_query", nonAdditive.getString("method"));
            assertEquals("subtraction_equivalent",
                benchmark.getJsonObject("additive").getString("method"));
        }

        @Test
        void theSubjectIsExcludedFromItsOwnBenchmark() throws Exception {
            long subject = givenCompany("Acme", "Technology");
            long other   = givenCompany("Beta", "Technology");
            long bossA   = givenManager("Ada", subject);
            long bossB   = givenManager("Ben", other);
            givenRating(bossA, subject, 1.0, givenUser("a@x.test"));
            for (int i = 0; i < 5; i++) givenRating(bossB, other, 5.0, givenUser("b" + i + "@x.test"));

            JsonObject benchmark = await(service.benchmark(subject));
            assertTrue(benchmark.getBoolean("benchmarkExcludesSubject"));
            assertEquals(5L, benchmark.getJsonObject("additive").getLong("eligibleRatings"),
                "a company compared against a benchmark containing itself is compared against "
                + "itself, and the worse it is the better it looks");
        }

        @Test
        void aCompanyWithNoIndustryHasNoBenchmark() throws Exception {
            long subject = givenCompany("Acme", null);
            long boss    = givenManager("Ada", subject);
            givenRating(boss, subject, 4.0, givenUser("a@x.test"));

            JsonObject benchmark = await(service.benchmark(subject));
            assertFalse(benchmark.getBoolean("available"));
            assertNotNull(benchmark.getString("reason"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Snapshots
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Snapshots {

        @Test
        void aCaptureWritesAndPublishesTheWholeDate() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 6; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));

            JsonObject result = await(service.capture(null));
            assertEquals("ok", result.getString("outcome"));
            assertTrue(result.getLong("rowsWritten") > 0);

            Long unpublished = await(pool.query(
                    "SELECT count(*) AS n FROM analytics_readiness_snapshots WHERE published_at IS NULL")
                .execute()).iterator().next().getLong("n");
            assertEquals(0L, unpublished,
                "publication covers the whole date in one statement, so nothing is left behind");
        }

        /**
         * A HALF-WRITTEN CAPTURE IS INVISIBLE.
         *
         * <p>Rows are written unpublished and one statement publishes the date. A reader filters
         * on published_at, so a capture that died halfway shows nothing rather than a day on which
         * most cohorts appear to have vanished.
         */
        @Test
        void anUnpublishedSnapshotIsInvisibleToReaders() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 6; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));
            await(service.capture(null));

            // A second date's worth of rows, written but never published: the state a failed
            // capture leaves behind.
            await(pool.query("""
                INSERT INTO analytics_readiness_snapshots
                    (snapshot_date, dimension_type, dimension_key, window_months,
                     eligible_ratings, known_contributors, reporting_timezone)
                VALUES (CURRENT_DATE - 1, 'platform', 'platform', 0, 999, 999, 'UTC')
                """).execute());

            var observed = await(repo.observedHistory(Dimension.PLATFORM, "platform", 0));
            for (Row r : observed) {
                assertNotEquals(999L, r.getLong("eligible_ratings"),
                    "an unpublished row is a capture that did not finish and must not be read");
            }
        }

        /**
         * BELOW THE MINIMUM COHORT, THE CONTRIBUTOR COUNT IS NOT CAPTURED AT ALL.
         *
         * <p>Not captured and expired early: not captured. If a small cohort's contributor count
         * fell by one between two days while its rating count did not move, that difference would
         * disclose that somebody erased their account, and in a cohort of twenty it would narrow
         * which one.
         */
        @Test
        void aSmallCohortsContributorCountIsNeverCaptured() throws Exception {
            long company = givenCompany("Tiny", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));

            await(service.capture(null));

            Row row = await(pool.preparedQuery("""
                    SELECT known_contributors, below_minimum_cohort
                      FROM analytics_readiness_snapshots
                     WHERE dimension_type = 'company' AND dimension_key = $1 AND window_months = 0
                    """).execute(Tuple.of(String.valueOf(company)))).iterator().next();

            assertNull(row.getLong("known_contributors"),
                "NULL means withheld by policy. Zero would be a false fact about the cohort and "
                + "a true disclosure about an erasure the next day");
            assertTrue(row.getBoolean("below_minimum_cohort"),
                "the flag explains the NULL, so a reader can tell withheld from forgotten");
        }

        @Test
        void aSecondCaptureOnAPublishedDateIsSkipped() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));

            assertEquals("ok",      await(service.capture(null)).getString("outcome"));
            assertEquals("skipped", await(service.capture(null)).getString("outcome"),
                "a scheduled job that ran twice is not an error worth making noise about");
        }

        @Test
        void aMissingDateIsDistinguishableFromAQuietOne() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));

            await(service.capture(null));
            var runs = await(repo.snapshotRuns(10));
            assertEquals(1, runs.size());
            assertEquals("ok", runs.get(0).getString("outcome"),
                "a date with no snapshot rows is either a run that failed or a run that never "
                + "happened, and without this record those are the same absence");
        }

        @Test
        void snapshotsAreAppendOnly() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 6; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));
            await(service.capture(null));

            Throwable update = assertThrows(Throwable.class, () -> await(pool.query(
                "UPDATE analytics_readiness_snapshots SET eligible_ratings = 1").execute()));
            assertTrue(String.valueOf(update).contains("append-only"),
                "a record of what was true on a date is worthless if it can be edited afterwards");

            Throwable delete = assertThrows(Throwable.class, () -> await(pool.query(
                "DELETE FROM analytics_readiness_snapshots").execute()));
            assertTrue(String.valueOf(delete).contains("append-only"));
        }

        @Test
        void aSnapshotStoresSumsAndDenominatorsRatherThanAverages() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 6; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));
            await(service.capture(null));

            Row row = await(pool.query("""
                    SELECT category_sums, score_distribution, coverage
                      FROM analytics_readiness_snapshots
                     WHERE dimension_type = 'platform' AND window_months = 0
                    """).execute()).iterator().next();

            JsonObject sums = row.getJsonObject("category_sums");
            assertTrue(sums.containsKey("communication_style"));
            assertTrue(sums.getJsonObject("communication_style").containsKey("sum"));
            assertTrue(sums.getJsonObject("communication_style").containsKey("count"),
                "each category carries its own denominator: a rating may score some and not "
                + "others, and one shared count would be wrong for every category but the fullest");
            assertTrue(row.getJsonObject("coverage").getJsonObject("industry").containsKey("total"),
                "coverage is a numerator and a denominator, because a stored percentage cannot "
                + "say which of them moved");
        }

        @Test
        void everySnapshotRecordsTheTimezoneItWasCapturedIn() throws Exception {
            // A cohort to capture: with no eligible ratings at all there is nothing to group, so
            // the capture correctly writes no rows and there is no row to read a timezone off.
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            givenRating(boss, company, 4.0, givenUser("a@x.test"));

            await(service.capture(null));
            Row row = await(pool.query(
                "SELECT reporting_timezone FROM analytics_readiness_snapshots LIMIT 1")
                .execute()).iterator().next();
            assertEquals("UTC", row.getString("reporting_timezone"),
                "recorded per row as well as in settings, so changing the setting later is "
                + "detectable rather than silently reinterpreting every past row");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Privacy, kept separate from sufficiency
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class PrivacyIsSeparate {

        @Test
        void privacyDefaultsToNotAssessedEvenForACohortThatMeetsEveryCriterion() throws Exception {
            long company = givenCompany("Acme", "Technology");
            long boss    = givenManager("Ada", company);
            for (int i = 0; i < 40; i++) givenRating(boss, company, 4.0, givenUser("u" + i + "@x.test"));

            JsonObject cohort = cohortJson(Dimension.COMPANY, String.valueOf(company));
            assertEquals("not_assessed", cohort.getString("privacyStatus"),
                "meeting a numerical threshold does not mean data is safe or appropriate to "
                + "sell, and nothing computes a privacy verdict from one");
        }

        @Test
        void aPrivacyVerdictIsRecordedAgainstTheAdminWhoGaveIt() throws Exception {
            UUID admin = givenUser("admin@x.test");
            JsonObject result = await(service.setPrivacyStatus(
                "industry", "Technology", "under_review", "Counsel reviewing", admin));

            assertEquals("under_review", result.getString("status"));
            assertNotNull(result.getString("assessedAt"));
            assertNotNull(result.getString("reminder"));

            Row row = await(pool.query("""
                    SELECT assessed_by FROM analytics_readiness_privacy_status
                     WHERE dimension_type = 'industry' AND dimension_key = 'Technology'
                    """).execute()).iterator().next();
            assertEquals(admin, row.getUUID("assessed_by"),
                "a clearance is a decision somebody is accountable for");
        }

        @Test
        void anUnknownPrivacyStatusIsRefused() {
            Throwable err = assertThrows(Throwable.class, () -> await(
                service.setPrivacyStatus("industry", "Technology", "definitely_fine", null, null)));
            assertTrue(String.valueOf(err).contains("Unknown status"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Populations
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class Populations {

        /**
         * BOTH MANAGER POPULATIONS, NEVER MERGED.
         *
         * <p>An imported profile is not employee feedback. A real person RATING an imported
         * profile is. Showing one figure and calling it "managers" would be picking a side
         * silently, and for a commercial readiness assessment it would pick the wrong one.
         */
        @Test
        void importedAndContributedProfilesAreReportedSeparately() throws Exception {
            long company  = givenCompany("Acme", "Technology");
            long imported = givenImportedManager("Gov Official", company);
            long submitted = givenManager("Ada", company);
            givenRating(imported,  company, 4.0, givenUser("a@x.test"));
            givenRating(submitted, company, 4.0, givenUser("b@x.test"));

            JsonObject totals = await(service.overview()).getJsonObject("totals");

            assertEquals(2L, totals.getLong("liveManagers"));
            assertEquals(1L, totals.getLong("importedManagers"));
            assertEquals(1L, totals.getLong("contributedManagers"));
            assertEquals(2L, totals.getLong("ratedManagers"),
                "a real person rating an imported profile is real feedback, so the rated count "
                + "covers both populations");
            assertEquals(1L, totals.getLong("ratedContributedManagers"),
                "and the narrower figure is beside it rather than instead of it");
            assertEquals(2L, totals.getLong("eligibleManagerRatings"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Fixtures
    // ══════════════════════════════════════════════════════════════════════════

    private Row onlyCohort(Dimension dim) throws Exception {
        var rows = await(repo.cohorts(dim));
        if (rows.isEmpty()) {
            // A platform cohort with no ratings returns no row at all, and several tests assert
            // zero rather than absence. One synthetic empty row keeps those readable.
            return await(pool.query("""
                SELECT 0::bigint AS eligible_ratings, 0::bigint AS attributed_ratings,
                       0::bigint AS known_contributors, 0::bigint AS unattributed_ratings,
                       0::bigint AS unattributed_erased, 0::bigint AS unattributed_unlinked,
                       0::bigint AS unattributed_anonymous, 0::bigint AS rated_managers,
                       0::bigint AS distinct_companies, 0::bigint AS unattributable_ratings,
                       0::bigint AS classified_role_family
                """).execute()).iterator().next();
        }
        assertEquals(1, rows.size(), "expected exactly one cohort for " + dim.key);
        return rows.get(0);
    }

    private JsonObject cohortJson(Dimension dim, String key) throws Exception {
        JsonArray cohorts = await(service.dimension(dim, 100, 0)).getJsonArray("cohorts");
        for (int i = 0; i < cohorts.size(); i++) {
            if (key.equals(cohorts.getJsonObject(i).getString("key"))) return cohorts.getJsonObject(i);
        }
        throw new AssertionError("no cohort " + key + " in " + dim.key);
    }

    private JsonObject verdictFor(Dimension dim, String key, String productLine) throws Exception {
        return cohortJson(dim, key).getJsonObject("verdicts").getJsonObject(productLine);
    }

    private static JsonObject criterion(JsonObject verdict, String metric) {
        JsonArray all = verdict.getJsonArray("criteria");
        for (int i = 0; i < all.size(); i++) {
            if (metric.equals(all.getJsonObject(i).getString("metric"))) return all.getJsonObject(i);
        }
        throw new AssertionError("no criterion " + metric + " on " + verdict.getString("productLine"));
    }

    private long criterionId(String productLine, String metric) throws Exception {
        return await(pool.preparedQuery(
                "SELECT id FROM readiness_criteria WHERE product_line = $1 AND metric = $2")
            .execute(Tuple.of(productLine, metric))).iterator().next().getLong("id");
    }

    private long criterionIdUnchecked(String productLine, String metric) {
        try { return criterionId(productLine, metric); }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    private static JsonObject window(JsonObject maturity, int months) {
        JsonArray windows = maturity.getJsonArray("windows");
        for (int i = 0; i < windows.size(); i++) {
            if (windows.getJsonObject(i).getInteger("months") == months) return windows.getJsonObject(i);
        }
        throw new AssertionError("no window of " + months + " months");
    }

    private long givenCompany(String name, String industry) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO companies (name, slug, status, industry)
                VALUES ($1, $2, 'approved', $3) RETURNING id
                """)
            .execute(Tuple.of(name, name.toLowerCase().replace(' ', '-'), industry)))
            .iterator().next().getLong("id");
    }

    private long givenManager(String name, long companyId) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers (name, company, company_id, title, status, approval_status, slug)
                VALUES ($1, 'X', $2, 'Lead', 'active', 'approved', $3) RETURNING id
                """)
            .execute(Tuple.of(name, companyId, slug(name))))
            .iterator().next().getLong("id");
    }

    /** A profile from the one-off government-records import, which carries an external_id. */
    private long givenImportedManager(String name, long companyId) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers (name, company, company_id, title, status, approval_status,
                                      slug, external_id)
                VALUES ($1, 'X', $2, 'Lead', 'active', 'approved', $3, $4) RETURNING id
                """)
            .execute(Tuple.of(name, companyId, slug(name), "gov_" + slug(name))))
            .iterator().next().getLong("id");
    }

    private UUID givenUser(String email) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO users (auth0_id, email, username) VALUES ($1, $2, $3) RETURNING id")
            .execute(Tuple.of("auth0|" + email, email, email.split("@")[0])))
            .iterator().next().getUUID("id");
    }

    private void givenRoleAlias(String normalized, String family, String seniority) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO role_aliases (title_normalized, role_family, seniority, source)
                VALUES ($1, $2, $3, 'manual')
                ON CONFLICT (title_normalized) DO NOTHING
                """).execute(Tuple.of(normalized, family, seniority)));
    }

    private UUID givenRating(long managerId, long companyId, double overall, UUID userId)
            throws Exception {
        return givenRating(managerId, companyId, overall, userId, "live", "Engineering Manager");
    }

    private UUID givenRating(long managerId, long companyId, double overall, UUID userId,
                             String disposition) throws Exception {
        return givenRating(managerId, companyId, overall, userId, disposition, "Engineering Manager");
    }

    /**
     * @param title the employment title the rating is ABOUT. Varied by the tests where one
     *              contributor legitimately holds several ratings, because
     *              {@code idx_reviews_user_manager_role_legacy} refuses two legacy ratings from
     *              one account on one manager under the same title and employer, and that rule is
     *              real duplicate prevention rather than a test inconvenience.
     */
    private UUID givenRating(long managerId, long companyId, double overall, UUID userId,
                             String disposition, String title) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO reviews (manager_id, user_id, author, overall_rating, manager_company,
                                     manager_title, role_basis, attribution_basis, disposition,
                                     attributed_company_id, communication_style, live_since,
                                     gate_eligible)
                VALUES ($1, $2, $6, $3, 'X', $7, 'legacy', 'submitted',
                        $4, $5, $3,
                        -- reviews_state_coherent, both halves: live means live_since is set,
                        -- and anything else means it is not and the gate is not earned.
                        CASE WHEN $4 = 'live' THEN now() ELSE NULL END,
                        ($4 = 'live'))
                RETURNING id
                """)
            .execute(Tuple.of(managerId, userId, overall, disposition, companyId,
                              uniqueAuthor(), title)))
            .iterator().next().getUUID("id");
    }

    /** A drop-off contribution: entirely genuine, and it never had an account behind it. */
    private void givenAnonymousRating(long managerId, long companyId, double overall)
            throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO reviews (manager_id, user_id, author, overall_rating, manager_company,
                                     manager_title, role_basis, attribution_basis, disposition,
                                     attributed_company_id, communication_style, live_since)
                VALUES ($1, NULL, $4, $2, 'X', 'Engineering Manager', 'legacy',
                        'submitted', 'live', $3, $2, now())
                """).execute(Tuple.of(managerId, overall, companyId, uniqueAuthor())));
    }

    /** The shape createSeedReview writes: weighted, authorless, and classified by the V108 trigger. */
    private void givenExample(long managerId, long companyId) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO reviews (manager_id, user_id, author, overall_rating, manager_company,
                                     manager_title, role_basis, attribution_basis, disposition,
                                     attributed_company_id, weight, live_since)
                VALUES ($1, NULL, $3, 4.2, 'X', 'Engineering Manager', 'legacy',
                        'submitted', 'live', $2, TRUE, now())
                """).execute(Tuple.of(managerId, companyId, uniqueAuthor())));
    }

    private void givenRatingAgedDays(long managerId, long companyId, UUID userId, int days)
            throws Exception {
        UUID id = givenRating(managerId, companyId, 4.0, userId);
        await(pool.preparedQuery(
                "UPDATE reviews SET created_at = now() - make_interval(days => $2) WHERE id = $1")
            .execute(Tuple.of(id, days)));
    }

    private void givenRatingAgedMonths(long managerId, long companyId, UUID userId, int months)
            throws Exception {
        UUID id = givenRating(managerId, companyId, 4.0, userId);
        await(pool.preparedQuery(
                "UPDATE reviews SET created_at = now() - make_interval(months => $2) WHERE id = $1")
            .execute(Tuple.of(id, months)));
    }

    /**
     * Account erasure, in the shape {@code UserRepository.deleteWithReviewAnonymization} leaves
     * behind: the byline minted per row, the dates hidden, the flag set, the account gone.
     *
     * <p>Written out rather than calling the repository so this test does not depend on that
     * class's constructor, and so the END STATE being asserted is visible in the test itself.
     */
    private void erase(UUID userId) throws Exception {
        /*
          ONE TRANSACTION, and the schema insists. V97's trigger refuses author_erased unless the
          account is gone by commit: "nothing can erase an identity from history while the account
          it belongs to still exists". Two separate statements fail, which is the guard working.
        */
        await(pool.withTransaction(tx -> tx.preparedQuery("""
                    UPDATE reviews
                       SET author = 'KindPanda' || (10 + floor(random() * 90))::int,
                           user_id = NULL, dates_hidden = TRUE, author_erased = TRUE,
                           updated_at = now()
                     WHERE user_id = $1
                    """).execute(Tuple.of(userId))
                .compose(ignored -> tx.preparedQuery("DELETE FROM users WHERE id = $1")
                    .execute(Tuple.of(userId)))
                .mapEmpty()));
    }

    /**
     * A distinct byline per fixture rating.
     *
     * <p>{@code idx_reviews_author_manager_role_legacy} refuses two ACTIVE legacy ratings sharing
     * an author for the same manager, title and employer, which is a real duplicate-prevention
     * rule and not a test inconvenience. Every rating here is a different person unless the test
     * deliberately says otherwise, so every one gets its own name.
     */
    private static String uniqueAuthor() {
        return "Rater" + AUTHORS.incrementAndGet();
    }

    private static final java.util.concurrent.atomic.AtomicInteger AUTHORS =
        new java.util.concurrent.atomic.AtomicInteger();

    private static String slug(String name) {
        return name.toLowerCase().replace(' ', '-');
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
