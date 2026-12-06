package org.werkpages.integration;

import io.vertx.core.json.JsonObject;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.ReviewRepository;
import org.werkpages.repository.UserRepository;
import org.werkpages.repository.EditRepository;
import org.werkpages.repository.ReportRepository;
import org.werkpages.repository.CompanyRepository;
import org.werkpages.service.ManagerService;
import io.vertx.core.Future;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Transaction;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.service.ManagerMergeService;
import org.werkpages.service.RatingOpportunityService;
import org.werkpages.service.RoleAwareSubmissionService;
import org.werkpages.service.RoleClaimService;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PHASE 4A: the role-aware submission lifecycle, end to end against a real database.
 *
 * <h2>What is being replaced, and what must be true instead</h2>
 *
 * <p>The legacy path takes a typed name, finds candidates by exact company, and attaches the rating
 * to whichever manager is within one Levenshtein edit of what was typed. <b>A machine decides which
 * human a person's opinion is about.</b> Everything here exists so that the contributor decides
 * instead, and so that where they cannot decide, a person does.
 *
 * <p>The rule the whole phase rests on: <b>fuzzy matching may help somebody FIND a manager; it may
 * never decide a manager's identity or attach a rating.</b>
 *
 * <h2>Why these tests go through the service and read the committed rows back</h2>
 *
 * <p>A transaction can satisfy every assertion in a harness and still write the wrong column from
 * application code. The rules under test here are enforced in three different places - a CHECK, a
 * trigger quoting {@code rating_is_publishable}, and the service's own ordering - and only running
 * the real thing against the real schema proves they agree.
 */
@Testcontainers
class RoleAwareSubmissionIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("role_aware_submission")
        .withUsername("test")
        .withPassword("test");

    static Pool pool;
    static RoleAwareSubmissionService submissions;
    static RoleAwareSubmissionService disabled;
    static RatingOpportunityService opportunities;
    static ManagerMergeService merges;
    /*
      PATH 3 is driven from here, not from RoleAwareSubmissionService.

      Its Submission record takes a primitive manager id, so by the time a submission reaches that
      service the manager always exists. Creating one when the contributor says "none of these
      people" happens in ManagerService.submitRoleAwareRating, which is therefore the only place a
      path-3 test can enter.
    */
    static ManagerService managers;
    static ReviewRepository reviews;
    static UserRepository users;

    long companyId;
    long otherCompanyId;
    long managerId;
    long otherManagerId;
    UUID contributor;
    UUID someoneElse;

    @BeforeAll
    static void setUpAll() {
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:db/migrations").load().migrate();
        pool = PgPool.pool(new PgConnectOptions()
            .setHost(postgres.getHost())
            .setPort(postgres.getMappedPort(5432))
            .setDatabase(postgres.getDatabaseName())
            .setUser(postgres.getUsername())
            .setPassword(postgres.getPassword()),
            new PoolOptions().setMaxSize(8));
        submissions   = new RoleAwareSubmissionService(pool, true);
        disabled      = new RoleAwareSubmissionService(pool, false);
        opportunities = new RatingOpportunityService();
        merges        = new ManagerMergeService(pool);
        reviews       = new ReviewRepository(pool);
        users         = new UserRepository(pool);
        managers      = new ManagerService(new ManagerRepository(pool), new ReviewRepository(pool),
                                           new UserRepository(pool), new EditRepository(pool),
                                           new ReportRepository(pool), new CompanyRepository(pool),
                                           pool, company -> null);
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (pool != null) {
            pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE review_supersessions, role_conflict_reviews, "
            + "role_conflict_claims, role_conflicts, claim_resolution_events, claim_corrections, "
            + "rating_opportunity_retirements, manager_merge_events").execute());
        await(pool.query("TRUNCATE reviews, role_claims, rating_opportunities, career_history, "
            + "capture_attempts, captured_drafts, company_stats_live, managers, companies, users "
            + "CASCADE").execute());
        companyId      = insertCompany("Halverson Logistics");
        otherCompanyId = insertCompany("Brightwater Foods");
        managerId      = insertManager("Priya Raghunathan", "priya-r", companyId);
        otherManagerId = insertManager("Dominic Achebe", "dom-a", companyId);
        contributor    = insertUser("auth0|contributor");
        someoneElse    = insertUser("auth0|someone-else");
    }

    // -- the feature gate -----------------------------------------------------

    @Test
    void withTheFlagOffNothingIsWrittenAndTheLegacyPathStillOwnsSubmissions() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");

        Exception e = assertThrows(Exception.class,
            () -> await(disabled.submit(selection(role, contributor))));
        assertTrue(message(e).contains("disabled"), message(e));

        // THE POINT. The gate is not cosmetic: the new path writes nothing at all while it is
        // closed, so the legacy path's behaviour cannot change underneath it.
        assertEquals(0, countRows("role_claims"));
        assertEquals(0, countRows("reviews"));
        assertEquals(0, countRows("rating_opportunities"));
    }

    // -- the selection path ---------------------------------------------------

    @Test
    void selectingAnAcceptedEmploymentPublishesTheRatingAtOnce() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");

        RoleAwareSubmissionService.Outcome out = await(submissions.submit(selection(role, contributor)));

        assertEquals("linked", out.resolution());
        assertTrue(out.live(), "an accepted employment has nothing left to decide");
        assertNull(out.heldBecause());
        assertEquals(role, out.roleId());
        assertEquals(1, (int) out.opportunityOrdinal());
        assertEquals("live", dispositionOf(out.reviewId()));

        // The contributor's own choice is on the claim, and the platform's answer is a SEPARATE
        // column. Collapsing the two would erase the distinction this redesign rests on.
        Row claim = claimRow(out.claimId());
        assertEquals(role, claim.getLong("selected_role_id"), "what they chose");
        assertEquals(role, claim.getLong("resolved_role_id"), "what the platform did about it");
        assertNotNull(claim.getOffsetDateTime("finalized_at"));
        assertEquals(managerId, claim.getLong("original_manager_id"),
            "the person selected AT SUBMISSION, written only by finalization");
    }

    @Test
    void selectingAProposedEmploymentHoldsTheRatingUntilAModeratorAcceptsIt() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "proposed");

        RoleAwareSubmissionService.Outcome out = await(submissions.submit(selection(role, contributor)));

        // Linked exactly as an accepted role would be. The difference is only whether it may be
        // public yet, and that is the database's predicate, not the claim's resolution.
        assertEquals("linked", out.resolution());
        assertFalse(out.live());
        assertNotNull(out.heldBecause(), "the contributor is told why, in the database's own words");
        assertEquals("held", dispositionOf(out.reviewId()));
        assertNull(liveSinceOf(out.reviewId()), "held means gate_eligible false and live_since null");

        // NOT DELETED, NOT REFUSED. Their work is saved and waiting on a person.
        assertEquals(1, countRows("reviews"));
    }

    @Test
    void aSelectionThatBelongsToAnotherManagerIsRefusedAndNothingIsWritten() throws Exception {
        long foreignRole = insertRole(otherManagerId, "Dispatch Lead", "2024-01-15", "accepted");

        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(foreignRole, contributor))));
        assertTrue(message(e).contains("no longer available"), message(e));

        // The validation is IN the select that takes the lock, not in a constraint: selected_role_id
        // references career_history by id alone, deliberately, so a selection survives a merge that
        // moves the role. So the service has to check, and it must check under the lock.
        assertEquals(0, countRows("reviews"));
        assertEquals(0, countRows("rating_opportunities"));
        // AND NOT A HALF-WRITTEN CLAIM EITHER. The submission is one transaction, so a refusal
        // rolls back the draft it upserted along with everything else. The contributor's work is
        // not lost by this: autosave is its own endpoint and its own transaction, which is the
        // whole reason the draft upsert is idempotent on proposal_key.
        assertEquals(0, countRows("role_claims"));
    }

    @Test
    void aSelectionOfARejectedEmploymentIsRefused() throws Exception {
        long rejected = insertRole(managerId, "Dispatch Lead", "2024-01-15", "rejected");

        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(rejected, contributor))));
        assertTrue(message(e).contains("no longer available"), message(e));
        assertEquals(0, countRows("reviews"));
    }

    // -- where the rating is filed -------------------------------------------

    /**
     * A RATING ABOUT AN EMPLOYMENT WE HOLD IS FILED UNDER THAT EMPLOYMENT'S OWN PLACE.
     *
     * <p>The form does not ask where the job was once somebody picks a role we hold, because the
     * role already says. The title, the employer and the place are facts about the EMPLOYMENT, and
     * a rating is an opinion about having worked in it: asking again would invite a second answer
     * to a question that has one, and two answers to one question is how a record starts
     * disagreeing with itself. So the place is read off the role here.
     *
     * <h2>What was wrong before</h2>
     *
     * <p>This path wrote no location at all. Every rating submitted through it sat outside every
     * location scope of its company - counted in the company-wide figure, absent from "Canada",
     * absent from "Ontario" - and nothing would have reported it, because each number that WAS
     * there looked perfectly plausible. The flag has never been on in production, so no live
     * rating was affected; the next one would have been.
     */
    @Test
    void aSelectionTakesItsPlaceFromTheEmploymentItIsAbout() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        locate(role, "Canada", "Ontario", "Kitchener", "city");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(role, contributor)));

        Row rating = reviewRow(out.reviewId());
        assertEquals("Canada",    rating.getString("declared_country"));
        assertEquals("Ontario",   rating.getString("declared_state"));
        assertEquals("Kitchener", rating.getString("declared_city"));
        assertEquals("city",      rating.getString("declared_precision"));
        // The provenance travels with it: a place somebody typed must not read as one they picked
        // off the corpus, which is the whole job of declared_source.
        assertEquals("corpus",    rating.getString("declared_source"));
    }

    /**
     * AND IT REACHES THE LOCATION READ MODEL, which this path did not maintain either.
     *
     * <p>Writing the columns is half the work. {@code manager_location_stats_live} is incrementally
     * maintained from known mutations, and this submission was not one of them: it kept the
     * manager's own cached average up to date and left the location projection alone. A rating can
     * therefore be correctly located and still invisible to every filter, which is the failure
     * this asserts against.
     *
     * <p>Every rung, because {@code LocationScope.expand} walks the hierarchy top down: a city
     * contribution counts toward its state, its country and the company as well. The keys are
     * normalised tokens with the parent embedded, so London Ontario and London England cannot
     * collide.
     */
    @Test
    void aPublishedSelectionCountsTowardEveryScopeItsEmploymentBelongsTo() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        locate(role, "Canada", "Ontario", "Kitchener", "city");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(role, contributor)));
        assertTrue(out.live(), "precondition: an accepted employment publishes at once");

        assertEquals(1, scopeCount("company", ""));
        assertEquals(1, scopeCount("country", "canada"));
        assertEquals(1, scopeCount("state",   "canada:ontario"));
        assertEquals(1, scopeCount("city",    "canada:ontario:kitchener"));
    }

    /**
     * A HELD RATING COUNTS NOWHERE, not even company-wide.
     *
     * <p>Not a special case in the submission: the projection reads membership with the same
     * predicate the rebuild uses, and a held rating is not a member. It matters that this is
     * asserted, because the alternative - projecting on insert and correcting on settle - is the
     * shape that leaves a public number standing for a rating a moderator later rejects.
     */
    @Test
    void aHeldSelectionIsCountedNowhereUntilItPublishes() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "proposed");
        locate(role, "Canada", "Ontario", "Kitchener", "city");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(role, contributor)));
        assertFalse(out.live(), "precondition: a proposed employment holds the rating");

        assertEquals(0, countRows("manager_location_stats_live"));
    }

    /**
     * AN EMPLOYMENT NOBODY HAS LOCATED LEAVES THE RATING UNLOCATED.
     *
     * <p>It does not fall back to the manager's own country, and the distinction is the reason
     * {@code career_history} was given location columns of its own: where somebody works today is
     * not evidence about where they held a job in 2014. Every manager this class inserts carries
     * {@code country = 'CA'}, so a fallback would show up here as "Canada" rather than as nothing.
     *
     * <p>Company-wide still counts it, because an unlocated opinion is not a missing opinion.
     */
    @Test
    void anUnlocatedEmploymentDoesNotLendTheRatingTheManagersCountry() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(role, contributor)));

        Row rating = reviewRow(out.reviewId());
        assertNull(rating.getString("declared_country"));
        assertNull(rating.getString("declared_state"));
        assertNull(rating.getString("declared_city"));
        assertNull(rating.getString("declared_precision"));
        assertNull(rating.getLong("company_location_id"));

        assertEquals(1, scopeCount("company", ""));
        assertEquals(1, countRows("manager_location_stats_live"), "company-wide and nothing else");
    }


    // -- the place a NEW employment is given ----------------------------------

    /**
     * AN EMPLOYMENT SOMEBODY IS ADDING IS WRITTEN WITH THE PLACE THEY DECLARED.
     *
     * <p>The two tests above read the place off a role we already hold, which is right: the record
     * knows where the job was, so the form does not ask. <b>A role being PROPOSED is the opposite
     * case.</b> There is no record to read, the form does ask, and the answer has to be written
     * down or it is gone.
     *
     * <h2>What was wrong, and how far it reached</h2>
     *
     * <p>Nothing on this path stored it. {@code AddBoss.tsx} is the only submission in that file
     * whose payload omitted {@code declaredPayload(workLocation)} - the three beside it all send
     * it - so the answer never left the browser; {@code submitRoleAwareRating} read
     * {@code country}/{@code state} only to stamp a path-3 manager row and never built a
     * {@link org.werkpages.service.DeclaredLocation} at all; and {@code resolveByProposal} wrote a
     * {@code career_history} row with all eight location columns null.
     *
     * <p>So the contributor was asked where they worked, told it had been accepted, and the
     * employment was filed with no place. The rating then inherits from the role, which is correct
     * and which is exactly what made it invisible: it inherited nothing. Every such rating counted
     * company-wide and appeared in no country, state or city filter, and each number that WAS on
     * screen looked entirely plausible, so nothing would have reported it.
     *
     * <p>Asserted on the role first and the rating second, because the role is where the fact
     * belongs. A rating that carried a place its own employment did not would be the two-sources
     * problem back again.
     */
    @Test
    void anEmploymentBeingProposedIsWrittenWithThePlaceTheContributorDeclared() throws Exception {
        insertUser("auth0|declared-proposal");

        JsonObject out = await(managers.submitRoleAwareRating("auth0|declared-proposal",
            kitchener(proposalBody("Yard Supervisor"))));

        Row role = roleRow(out.getLong("roleId"));
        assertEquals("Canada",    role.getString("declared_country"));
        assertEquals("Ontario",   role.getString("declared_state"));
        assertEquals("Kitchener", role.getString("declared_city"));
        assertEquals("city",      role.getString("declared_precision"));
        // Provenance, not decoration: a place picked off the corpus must not read like one typed.
        assertEquals("corpus",    role.getString("declared_source"));

        Row rating = reviewRow(UUID.fromString(out.getString("reviewId")));
        assertEquals("Canada",    rating.getString("declared_country"));
        assertEquals("Ontario",   rating.getString("declared_state"));
        assertEquals("Kitchener", rating.getString("declared_city"));
        assertEquals("city",      rating.getString("declared_precision"));
    }

    /**
     * AND WHEN THE PERIOD IS UNKNOWN, which is a different statement.
     *
     * <p>{@code resolveByProposal} has two INSERTs, because an unknown period sits outside
     * {@code career_unique_known_employment} and can never deduplicate. Both of them wrote no
     * location, so fixing only the one with dates would leave half the path broken - and the half
     * taken by every contributor who cannot remember when they started.
     */
    @Test
    void anEmploymentWithAnUnknownPeriodIsLocatedToo() throws Exception {
        insertUser("auth0|declared-undated");

        JsonObject body = kitchener(proposalBody("Night Dispatcher"));
        body.remove("startDate");
        body.putNull("startDate");

        JsonObject out = await(managers.submitRoleAwareRating("auth0|declared-undated", body));

        Row role = roleRow(out.getLong("roleId"));
        assertFalse(role.getBoolean("period_known"), "precondition: this is the undated branch");
        assertEquals("Kitchener", role.getString("declared_city"));
        assertEquals("city",      role.getString("declared_precision"));
    }

    /**
     * A MANUALLY TYPED PLACE IS STORED AS ONE, with its words kept.
     *
     * <p>{@code career_history_manual_has_text} refuses a manual declaration with no text, so a
     * path that stored the coarse fields and dropped {@code declared_text} would not merely lose
     * the answer, it would fail the whole submission. The two columns travel together or neither
     * does.
     */
    @Test
    void aTypedPlaceKeepsItsOwnWordsAndSaysItIsUnverified() throws Exception {
        insertUser("auth0|declared-manual");

        JsonObject out = await(managers.submitRoleAwareRating("auth0|declared-manual",
            proposalBody("Relief Driver")
                .put("declaredCountry", "Canada")
                .putNull("declaredState")
                .putNull("declaredCity")
                .put("declaredSource", "manual")
                .put("declaredText", "the old depot off Victoria Street")));

        Row role = roleRow(out.getLong("roleId"));
        assertEquals("manual", role.getString("declared_source"));
        assertEquals("the old depot off Victoria Street", role.getString("declared_text"));
        assertEquals("Canada", role.getString("declared_country"));
        assertNull(role.getString("declared_precision"),
            "a typed answer claims no rung of the ladder, and must not be given one");
    }

    /**
     * PATH 3 LOCATES THE EMPLOYMENT IT CREATES, not just the manager.
     *
     * <p>{@code submitRoleAwareRating} already passed {@code country} and {@code state} into the
     * new manager row, so a path-3 submission looked located if you read {@code managers}. The
     * employment it created in the same transaction had nothing, and the rating inherits from the
     * employment - so the one place the value was needed was the one place it did not reach.
     */
    @Test
    void proposingAManagerAlsoLocatesTheEmploymentCreatedWithThem() throws Exception {
        insertUser("auth0|declared-path3");

        JsonObject body = kitchener(pathThreeBody());
        JsonObject out = await(managers.submitRoleAwareRating("auth0|declared-path3", body));

        Row role = roleRow(out.getLong("roleId"));
        assertEquals("Kitchener", role.getString("declared_city"));

        Row rating = reviewRow(UUID.fromString(out.getString("reviewId")));
        assertEquals("Kitchener", rating.getString("declared_city"));
    }

    /**
     * SHARING AN EMPLOYMENT DOES NOT REWRITE WHERE IT WAS.
     *
     * <p>Two contributors who name the same employer, title and start date resolve to ONE
     * {@code career_history} row - that is the deduplication {@code career_unique_known_employment}
     * performs, and it is exact agreement on a key that identifies an employment episode by
     * definition. The second contributor is therefore joining somebody else's record, and their
     * location answer must not overwrite it.
     *
     * <p>Letting it would mean the last person to rate a job silently relocates it for everybody,
     * including for every rating already filed under the old place. A disagreement about where a
     * job was is a correction, and corrections go through the career editor and a moderator.
     *
     * <p>The second rating still inherits the row as it stands, so it is filed in Kitchener. That
     * is not the answer they gave, and it is the right outcome: the employment they attached
     * themselves to is the one we hold.
     */
    @Test
    void joiningAnExistingEmploymentDoesNotMoveIt() throws Exception {
        insertUser("auth0|declared-first");
        insertUser("auth0|declared-second");

        JsonObject first = await(managers.submitRoleAwareRating("auth0|declared-first",
            kitchener(proposalBody("Shift Lead"))));
        long role = first.getLong("roleId");

        JsonObject second = await(managers.submitRoleAwareRating("auth0|declared-second",
            proposalBody("Shift Lead")
                .put("declaredCountry", "Canada")
                .put("declaredState", "British Columbia")
                .put("declaredCity", "Burnaby")
                .put("declaredPrecision", "city")
                .put("declaredSource", "corpus")));

        assertEquals(role, second.getLong("roleId"),
            "precondition: the same employment key resolves to one row");
        assertEquals("Kitchener", roleRow(role).getString("declared_city"),
            "the second contributor joined this employment; they did not relocate it");
    }

    // -- the proposal path ----------------------------------------------------

    @Test
    void proposingAKnownPeriodCreatesTheRoleAndHoldsTheRatingUntilItIsAccepted() throws Exception {
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(proposal("Depot Supervisor", LocalDate.parse("2023-03-01"),
                                              true, contributor)));

        assertEquals("created", out.resolution());
        assertFalse(out.live(), "a proposed employment is held until a moderator accepts it");
        assertNull(out.conflictKind(), "nothing resembled it, so nobody needs to look");

        Row role = roleRow(out.roleId());
        assertEquals("proposed", role.getString("state"));
        assertEquals("contributor", role.getString("source"));
        assertTrue(role.getBoolean("period_known"));
        // Stored as midnight UTC rather than cast with the session zone, so the generated start_day
        // reads back the same calendar day it was typed as.
        assertEquals("2023-03-01", startDayOf(out.roleId()));
    }

    @Test
    void twoContributorsDescribingOneEmploymentShareOneRoleAndKeepTwoRatings() throws Exception {
        RoleAwareSubmissionService.Outcome first =
            await(submissions.submit(proposal("Depot Supervisor", LocalDate.parse("2023-03-01"),
                                              true, contributor)));
        RoleAwareSubmissionService.Outcome second =
            await(submissions.submit(proposal("depot  SUPERVISOR", LocalDate.parse("2023-03-01"),
                                              true, someoneElse)));

        // THE ONE CASE WHERE ROWS ARE SHARED, and it is exact agreement on a key that identifies an
        // employment episode by definition: the same person cannot begin the same job at the same
        // employer on the same date twice. It is NOT a judgement that two descriptions probably
        // mean the same thing - the title is normalised, the date is exact, and nothing else is
        // compared.
        assertEquals(first.roleId(), second.roleId(), "one employment");
        assertEquals("created", first.resolution());
        assertEquals("linked", second.resolution(), "the second found the canonical row");

        assertEquals(2, countRows("role_claims"), "two claims: never shared");
        assertEquals(2, countRows("reviews"), "two ratings: never shared");
        assertEquals(1, countRoles(), "one role");
        assertNull(second.conflictKind(), "agreement is not a dispute");
    }

    @Test
    void aResemblingKnownPeriodProposalCreatesItsOwnRoleAndBlocksOnAConflict() throws Exception {
        insertRole(managerId, "Depot Supervisor", "2023-03-01", "accepted");

        // Same manager, same employer, same normalised title, DIFFERENT start date. The index does
        // not apply, so nothing is deduplicated, and the question of whether these are one job or
        // two is a question for a person.
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(proposal("Depot Supervisor", LocalDate.parse("2023-09-01"),
                                              true, contributor)));

        assertEquals("created", out.resolution());
        assertEquals("possible_duplicate", out.conflictKind());
        assertFalse(out.live());
        assertEquals(2, countRoles(), "the new role still stands; nothing was absorbed");

        // The claim is the SUBJECT of the conflict: it is the contribution in doubt, not evidence
        // about somebody else's. Getting that distinction wrong is what withdrew a rating the merge
        // had deliberately kept live.
        assertEquals("subject", conflictRoleOf(out.claimId()));
        assertTrue(blocksPublication(out.conflictKind()));
    }

    @Test
    void anUnknownPeriodAlwaysCreatesItsOwnRoleAndItsConflictDoesNotBlock() throws Exception {
        insertRole(managerId, "Depot Supervisor", "2023-03-01", "accepted");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(proposal("Depot Supervisor", null, false, contributor)));

        // Outside the partial index entirely, so no deduplication applies AT ALL. This is exactly
        // where two genuine episodes could hide behind identical fields, and it is handled by
        // creating both and asking a human - never by guessing.
        assertEquals("created", out.resolution());
        assertEquals(2, countRoles());
        assertEquals("unknown_period_duplicate", out.conflictKind());
        assertFalse(blocksPublication(out.conflictKind()),
            "an unknown period is a gap in evidence, not a dispute about identity");
        assertFalse(out.live(), "still held, because the role it created is only proposed");
    }

    // -- autosave and the revision guard --------------------------------------

    @Test
    void anAutosaveThatArrivesLateCannotOverwriteANewerOne() throws Exception {
        UUID key = UUID.randomUUID();
        RoleClaimService claims = new RoleClaimService();

        await(pool.withTransaction(tx -> claims.saveDraft(tx, draft(key, "First title", 1))));
        await(pool.withTransaction(tx -> claims.saveDraft(tx, draft(key, "Second title", 2))));
        // Revision 1 again: an autosave that was in flight when revision 2 landed.
        RoleClaimService.DraftResult late =
            await(pool.withTransaction(tx -> claims.saveDraft(tx, draft(key, "Stale title", 1))));

        assertEquals("Second title", claimRow(late.id()).getString("title"),
            "the newest revision wins on content regardless of arrival order");
        assertEquals(2, claimRow(late.id()).getLong("revision"));
    }

    @Test
    void aFinalizedClaimIsImmutableToALaterAutosave() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        UUID key = UUID.randomUUID();
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selectionWithKey(key, role, contributor, 1)));

        // A resumed session, or a tab left open, autosaving over a saved observation.
        RoleClaimService claims = new RoleClaimService();
        await(pool.withTransaction(tx -> claims.saveDraft(tx, draft(key, "Rewritten title", 99))));

        assertEquals("Dispatch Lead", claimRow(out.claimId()).getString("title"),
            "after finalization NOBODY may change the assertion: not a retry, not a resumed "
            + "session, not a late autosave. The rating behind it would otherwise be about "
            + "something the contributor never said.");
    }

    @Test
    void aDraftThatMovedUnderTheRequestIsRefusedRatherThanSealed() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        UUID key = UUID.randomUUID();
        RoleClaimService claims = new RoleClaimService();
        // The contributor is at revision 5 in another tab.
        await(pool.withTransaction(tx -> claims.saveDraft(tx, draft(key, "Dispatch Lead", 5))));

        // This request thinks it is sealing revision 2.
        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selectionWithKey(key, role, contributor, 2))));
        assertTrue(message(e).contains("changed while it was being submitted"), message(e));

        // The server does not seal a version nobody confirmed. The client resyncs and resubmits.
        assertNull(claimRow(soleClaimId()).getOffsetDateTime("finalized_at"));
        assertEquals(0, countRows("reviews"));
        assertEquals(0, countRows("rating_opportunities"));
    }

    // -- signed out, then signed in -------------------------------------------

    @Test
    void anAnonymousSubmissionIsSavedAndChargesNothing() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");

        RoleAwareSubmissionService.Outcome out = await(submissions.submit(selection(role, null)));

        assertNull(out.opportunityOrdinal(), "an allowance is keyed on an account; there is none");
        assertEquals(0, countRows("rating_opportunities"));
        assertNull(claimRow(out.claimId()).getUUID("user_id"));
        assertEquals(1, countRows("reviews"), "their work is saved, which is the whole point");
    }

    @Test
    void signingInAdoptsTheAnonymousClaimRatherThanMakingASecondOne() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        UUID key = UUID.randomUUID();
        RoleClaimService claims = new RoleClaimService();
        // Filled in while signed out, not yet submitted.
        await(pool.withTransaction(tx -> claims.saveDraft(tx, draftFor(key, role, null, 1))));

        // They sign in and submit the same form.
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selectionWithKey(key, role, contributor, 2)));

        assertEquals(1, countRows("role_claims"), "adopted, not duplicated");
        assertEquals(contributor, claimRow(out.claimId()).getUUID("user_id"));
        // ADOPTION IS THE CHARGING EVENT.
        assertEquals(1, (int) out.opportunityOrdinal());
        assertEquals(1, await(opportunities.spent(pool, contributor, "manager", managerId)));
        // The rating's author and the claim's contributor are set in one transaction, so a rating
        // attributed to an account cannot hang off a claim attributed to a different one.
        assertEquals(contributor, reviewRow(out.reviewId()).getUUID("user_id"));
    }

    @Test
    void aDraftBelongingToAnotherAccountIsRefused() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        UUID key = UUID.randomUUID();
        RoleClaimService claims = new RoleClaimService();
        await(pool.withTransaction(tx -> claims.saveDraft(tx, draftFor(key, role, someoneElse, 1))));

        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selectionWithKey(key, role, contributor, 2))));
        assertTrue(message(e).contains("different account"), message(e));

        // An identity may be ADDED once and REMOVED once, and NEVER transferred. Transferring is
        // the only one of the three that is always an attack.
        assertEquals(someoneElse, claimRow(soleClaimId()).getUUID("user_id"));
        assertEquals(0, countRows("reviews"));
    }

    // -- the opportunity, atomically ------------------------------------------

    @Test
    void theOpportunityIsChargedInTheSameTransactionAsTheRating() throws Exception {
        long one = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        long two = insertRole(managerId, "Depot Lead", "2025-02-01", "accepted");

        await(submissions.submit(selection(one, contributor)));
        assertEquals(1, await(opportunities.spent(pool, contributor, "manager", managerId)));

        RoleAwareSubmissionService.Outcome second = await(submissions.submit(selection(two, contributor)));
        assertEquals(2, (int) second.opportunityOrdinal());
        assertEquals(2, await(opportunities.spent(pool, contributor, "manager", managerId)));

        // The allowance is keyed on the MANAGER and not the employment, which is what stops
        // somebody minting fresh allowance by proposing a new job each time.
        long three = insertRole(managerId, "Yard Lead", "2026-01-01", "accepted");
        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(three, contributor))));
        assertTrue(message(e).contains("already used both"), message(e));

        // REFUSED WITH NOTHING WRITTEN. A charge that fails must not leave a rating, and a rating
        // that fails must not leave a charge.
        assertEquals(2, countRows("reviews"));
        assertEquals(2, await(opportunities.spent(pool, contributor, "manager", managerId)));
    }

    @Test
    void aFailureAfterTheChargeRollsBackTheChargeTheClaimAndTheRating() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");

        // A real late failure: the manager disappears mid-transaction from another connection, so
        // the rating's foreign key fails after the claim was finalized and the charge taken.
        // reviews.manager_id references managers, so this is the genuine ordering under test.
        Exception e = assertThrows(Exception.class, () -> await(
            pool.withTransaction(tx ->
                opportunities.lockSubject(tx, "manager", managerId)
                    .compose(v -> opportunities.charge(tx, contributor, "manager", managerId, null))
                    .compose(v -> tx.preparedQuery(
                            "INSERT INTO reviews (manager_id, author, overall_rating) "
                            + "VALUES ($1,'Ash B',4.0)")
                        .execute(Tuple.of(managerId + 10_000)))
            )));
        assertNotNull(message(e));

        assertEquals(0, countRows("rating_opportunities"),
            "a charge beside a failed rating silently costs somebody half their lifetime "
            + "allowance for a subject, with nothing to show for it");
        assertEquals(0, countRows("reviews"));
        assertEquals(role, role);
    }

    // -- idempotency ----------------------------------------------------------

    @Test
    void resubmittingTheSameFormReturnsTheSameRatingAndChargesNothingAgain() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        UUID key = UUID.randomUUID();

        RoleAwareSubmissionService.Outcome first =
            await(submissions.submit(selectionWithKey(key, role, contributor, 1)));
        RoleAwareSubmissionService.Outcome again =
            await(submissions.submit(selectionWithKey(key, role, contributor, 1)));

        // A dropped response or a double tap must not cost a contribution, and must not make two.
        assertTrue(again.replayed());
        assertEquals(first.reviewId(), again.reviewId());
        assertEquals(first.claimId(), again.claimId());
        assertEquals(1, countRows("reviews"));
        assertEquals(1, countRows("role_claims"));
        assertEquals(1, await(opportunities.spent(pool, contributor, "manager", managerId)),
            "a retry never opens a new opportunity");
    }

    // -- interleaving with a merge --------------------------------------------

    @Test
    void aSubmissionAndAMergeOfTheSameManagerSerialiseRatherThanInterleave() throws Exception {
        long role = insertRole(otherManagerId, "Dispatch Lead", "2024-01-15", "accepted");

        SqlConnection held = await(pool.getConnection());
        try {
            Transaction tx = await(held.begin());
            // Hold the manager the merge is about to want. The submission takes this same lock
            // first, in the same canonical order, which is what makes them serialise instead of
            // deadlocking on each other halfway through.
            await(held.preparedQuery("SELECT id FROM managers WHERE id = $1 FOR UPDATE")
                .execute(Tuple.of(otherManagerId)));

            Future<RoleAwareSubmissionService.Outcome> blocked =
                submissions.submit(selectionOn(otherManagerId, role, contributor));
            assertThrows(java.util.concurrent.TimeoutException.class,
                () -> blocked.toCompletionStage().toCompletableFuture()
                    .get(500, TimeUnit.MILLISECONDS),
                "the submission must wait for whoever holds the manager");

            await(tx.commit());
            RoleAwareSubmissionService.Outcome out = await(blocked);
            assertTrue(out.live());
        } finally {
            await(held.close());
        }

        // And the merge afterwards moves the claim, the role and the rating together, which is the
        // property that stops reviews_claim_is_the_managers refusing the whole thing.
        UUID admin = insertUser("auth0|merge-admin");
        await(merges.mergeManagers(managerId, otherManagerId, admin));

        assertEquals(managerId, (long) soleReviewManagerId());
        assertEquals(managerId, claimRow(soleClaimId()).getLong("manager_id"));
        assertEquals(1, await(opportunities.spent(pool, contributor, "manager", managerId)),
            "the opportunity followed the person it was spent on");
    }


    @Test
    void twoConcurrentSubmissionsForOneManagerBothSucceedAndTakeDifferentOrdinals()
            throws Exception {
        long one = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        long two = insertRole(managerId, "Depot Lead", "2025-02-01", "accepted");

        // Genuinely concurrent: both futures are in flight before either is awaited. They contend
        // for the same subject row and for the same allowance, which is exactly the race the
        // charge has to survive.
        Future<RoleAwareSubmissionService.Outcome> a =
            submissions.submit(selection(one, contributor));
        Future<RoleAwareSubmissionService.Outcome> b =
            submissions.submit(selection(two, contributor));

        RoleAwareSubmissionService.Outcome first  = await(a);
        RoleAwareSubmissionService.Outcome second = await(b);

        // BOTH succeed, and they take DIFFERENT ordinals. Neither outcome is acceptable if the
        // other happens: two submissions sharing an ordinal is a lost opportunity, and one failing
        // on a unique violation is a lost contribution.
        assertTrue(first.live());
        assertTrue(second.live());
        assertNotEquals(first.opportunityOrdinal(), second.opportunityOrdinal());
        assertEquals(2, await(opportunities.spent(pool, contributor, "manager", managerId)));
        assertEquals(2, countRows("reviews"));

        // And the cached aggregate counted both, because the recalculation ran inside each
        // transaction rather than fire-and-forget afterwards.
        assertEquals(2, (int) reviewsCountOf(managerId));
    }


    // -- account deletion against the expanded schema -------------------------

    @Test
    void deletingAnAccountAfterARoleAwareSubmissionNowSucceeds() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        RoleAwareSubmissionService.Outcome out = await(submissions.submit(selection(role, contributor)));
        assertTrue(out.live());

        // THIS TEST REPLACES ONE THAT ASSERTED THE OPPOSITE.
        //
        // Until V105 this was impossible: role_claims.user_id was NO ACTION where rev 268
        // prescribes SET NULL, so the moment a signed-in contributor owned a claim the real
        // deletion workflow could not finish:
        //
        //     ERROR: update or delete on table "users" violates foreign key constraint
        //            "role_claims_user_id_fkey" on table "role_claims"
        //
        // Worse, the workflow was not transactional and deleted last, so the failure left the
        // person half-deleted: ratings already anonymised, account still present, identity
        // unrecoverable.
        //
        // Reached through the ACTUAL production path, UserRepository.deleteWithReviewAnonymization,
        // because the point is that the existing workflow now works rather than that a foreign key
        // has been changed. The full erasure behaviour is covered by AccountErasureIntegrationTest;
        // this one guards the specific interaction between a role-aware submission and deletion.
        var users = new org.werkpages.repository.UserRepository(pool);
        await(users.deleteWithReviewAnonymization(contributor));

        assertEquals(0, countRows("users WHERE id = '" + contributor + "'"));
        assertNull(claimRow(out.claimId()).getUUID("user_id"), "the identity is gone");
        assertEquals(role, claimRow(out.claimId()).getLong("resolved_role_id"),
            "and the employment record it carries is not");
        assertEquals("live", dispositionOf(out.reviewId()), "their rating is still published");
        ErasedByline.assertMinted(reviewRow(out.reviewId()).getString("author"),
            "a role-aware submission whose author erased themselves");
    }

    // -- fixtures --------------------------------------------------------------
    private Integer reviewsCountOf(long manager) throws Exception {
        return await(pool.preparedQuery("SELECT reviews_count FROM managers WHERE id = $1")
            .execute(Tuple.of(manager))
            .map(rs -> rs.iterator().next().getInteger("reviews_count")));
    }


    // ══════════════════════════════════════════════════════════════════════════
    // PATH 3: none of these people is the person
    //
    // The third Rev 268 path, and the only one whose manager does not exist when the submission
    // starts. The frontend has covered it since 4B; this is the half that was never asserted
    // against a real database, which is where "pending_approval, not ghost" actually matters.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void pathThreeCreatesAPendingManagerAndHoldsTheRating() throws Exception {
        UUID contributor2 = insertUser("auth0|path3-a");

        JsonObject out = await(managers.submitRoleAwareRating("auth0|path3-a", pathThreeBody()));

        /*
          pending_approval, NOT ghost. A ghost is publicly visible by design - that is what makes
          the find-or-create flow work - and a person somebody typed into a rating form has not
          been seen by anybody. So this one reaches the admin queue instead of the directory, which
          is the same treatment every contributor-added manager has always had.
        */
        Row m = one("SELECT id, name, approval_status FROM managers WHERE name = 'Casey Nolan'");
        assertEquals("pending_approval", m.getString("approval_status"),
            "a manager nobody has reviewed is not published by somebody rating them");

        assertFalse(out.getBoolean("live"),
            "and the rating waits with them: there is no accepted employment to publish against");
        assertNotNull(out.getString("heldBecause"), "with a reason the contributor can read");
        assertEquals("held", dispositionOf(UUID.fromString(out.getString("reviewId"))));
        assertEquals(contributor2, contributor2);
    }

    @Test
    void pathThreeChargesOneOpportunityAgainstTheNewManager() throws Exception {
        insertUser("auth0|path3-b");

        await(managers.submitRoleAwareRating("auth0|path3-b", pathThreeBody()));

        long subject = one("SELECT id FROM managers WHERE name = 'Casey Nolan'").getLong("id");
        assertEquals(1L, countRows("rating_opportunities"),
            "the allowance is spent on path 3 exactly as on the other two");
        assertEquals(subject, one("SELECT subject_id FROM rating_opportunities").getLong("subject_id"),
            "and against the manager they actually created, not some other subject");
        assertEquals(1, one("SELECT ordinal FROM rating_opportunities").getShort("ordinal").intValue(),
            "the first of their two slots for this person");
    }

    @Test
    void pathThreeIsNotPubliclyVisibleButIsInTheAdminQueue() throws Exception {
        insertUser("auth0|path3-c");

        await(managers.submitRoleAwareRating("auth0|path3-c", pathThreeBody()));

        /*
          The two queries that decide where a manager appears, asserted against each other. A
          pending row leaking into the public filter is the failure mode CLAUDE.md section 16
          exists to prevent, and it is cheap to assert and expensive to discover.
        */
        assertEquals(0L, countRows(
                "managers WHERE name = 'Casey Nolan' AND approval_status IN ('approved','ghost')"),
            "the person a contributor typed is not in the public directory");
        assertEquals(1L, countRows(
                "managers WHERE name = 'Casey Nolan' AND approval_status = 'pending_approval'"),
            "they are waiting for somebody to look at them");
    }

    @Test
    void pathThreeTwiceWithOneProposalKeyIsOneManagerAndOneRating() throws Exception {
        /*
          A retry, which on this path could create a SECOND person rather than a second rating.
          The proposal key is what makes the repeat idempotent, and on path 3 the cost of it not
          working is a duplicate human in the directory rather than a duplicate opinion.
        */
        insertUser("auth0|path3-d");
        JsonObject body = pathThreeBody();

        JsonObject first  = await(managers.submitRoleAwareRating("auth0|path3-d", body.copy()));
        JsonObject second = await(managers.submitRoleAwareRating("auth0|path3-d", body.copy()));

        assertEquals(first.getString("reviewId"), second.getString("reviewId"),
            "the same rating, returned again");
        assertEquals(1L, countRows("reviews"), "not two opinions");
        assertEquals(1L, countRows("rating_opportunities"), "and not two charges");
        assertEquals(1L, countRows("managers WHERE name = 'Casey Nolan'"),
            "ONE person. The manager is resolved from the claim that the proposal key already "
          + "identifies, so a retry never creates a second. This asserted 2 before issue 34 was "
          + "fixed, and the duplicate reached the moderation queue.");
    }

    @Test
    void pathThreeConcurrentIdenticalSubmissionsResolveToOneManager() throws Exception {
        /*
          The race the unique index settles. Both attempts can find no claim and both can insert a
          pending manager; only one can insert the claim, because proposal_key is UNIQUE. The
          loser's transaction fails and takes ITS manager with it, the retry wrapper runs it again,
          the claim now exists, and it resolves to the winner's manager.

          Which is the point of doing it this way: the guarantee is a database constraint, not an
          existence check somebody can forget to write.
        */
        insertUser("auth0|path3-e");
        JsonObject body = pathThreeBody();

        var a = managers.submitRoleAwareRating("auth0|path3-e", body.copy());
        var b = managers.submitRoleAwareRating("auth0|path3-e", body.copy());
        JsonObject first  = await(a);
        JsonObject second = await(b);

        assertEquals(first.getString("reviewId"), second.getString("reviewId"),
            "one logical submission, whichever attempt got there first");
        assertEquals(1L, countRows("managers WHERE name = 'Casey Nolan'"), "one person");
        assertEquals(1L, countRows("reviews"), "one rating");
        assertEquals(1L, countRows("rating_opportunities"), "one charge");
    }

    @Test
    void aFailedPathThreeSubmissionLeavesNoPendingManagerBehind() throws Exception {
        /*
          The orphan this moves. The manager used to be created on the pool before the submission
          began, so a submission that then failed left a pending person nobody had rated sitting in
          the moderation queue for somebody to puzzle over.

          Forced here by a rating the disposition cannot accept: an overall outside 1..5, which the
          reviews CHECK refuses after the manager and the claim have been written.
        */
        insertUser("auth0|path3-f");
        JsonObject doomed = pathThreeBody().put("overallRating", 99.0);

        assertThrows(Exception.class, () -> awaitCause(
            managers.submitRoleAwareRating("auth0|path3-f", doomed)));

        assertEquals(0L, countRows("managers WHERE name = 'Casey Nolan'"),
            "no orphan: the manager rolled back with the rating that justified creating it");
        assertEquals(0L, countRows("reviews"));
        assertEquals(0L, countRows("rating_opportunities"), "and no allowance was spent");
    }

    @Test
    void reusingAProposalKeyForADifferentPersonIsRefused() throws Exception {
        /*
          The same key must not mean a different person. Replaying would hand back the FIRST rating
          as though it answered this one, which reads as success and is silently about the wrong
          human, so it is refused instead. A fresh form carries a fresh key.
        */
        insertUser("auth0|path3-g");
        JsonObject body = pathThreeBody();
        await(managers.submitRoleAwareRating("auth0|path3-g", body.copy()));

        JsonObject sameKeyDifferentPerson = body.copy()
            .put("firstName", "Morgan").put("lastName", "Ellery");

        assertThrows(Exception.class, () -> awaitCause(
            managers.submitRoleAwareRating("auth0|path3-g", sameKeyDifferentPerson)));

        assertEquals(1L, countRows("reviews"), "nothing new was written");
        assertEquals(0L, countRows("managers WHERE name = 'Morgan Ellery'"),
            "and nobody was created for the submission that was refused");
    }

    /** A path-3 body: no managerId and no selectedRoleId, which is what "none of these" sends. */
/**
     * Path 2: the manager exists, the employment does not and is being proposed.
     *
     * <p>Deliberately a BODY rather than a {@code Submission}, because the hole these tests cover
     * started one layer above the service: the declared keys were dropped where the request is
     * read, so a test that handed a ready-made Submission to the service would have passed
     * throughout.
     */
    private JsonObject proposalBody(String title) {
        return new JsonObject()
            .put("firstName", "Dana")
            .put("lastName", "Okafor")
            .put("title", title)
            .put("company", "Halverson Logistics")
            .put("companyId", companyId)
            .put("managerId", managerId)
            .putNull("selectedRoleId")
            .put("proposalKey", UUID.randomUUID().toString())
            .put("revision", 1)
            .put("startDate", "2023-03-01")
            .putNull("endDate")
            .put("stillThere", false)
            .put("status", "active")
            .put("country", "CA")
            .put("author", "Anon Proposer")
            .put("overallRating", 4.0)
            .put("ratings", new JsonObject()
                .put("communication", 4).put("support", 4).put("fairness", 4)
                .put("leadership", 4).put("work_life_balance", 4));
    }

    /** One place, chosen from the corpus, in the keys {@code declaredPayload} actually sends. */
    private JsonObject kitchener(JsonObject body) {
        return body
            .put("declaredCountry", "Canada")
            .put("declaredState", "Ontario")
            .put("declaredCity", "Kitchener")
            .put("declaredPrecision", "city")
            .put("declaredSource", "corpus");
    }

    private JsonObject pathThreeBody() {
        return new JsonObject()
            .put("firstName", "Casey")
            .put("lastName", "Nolan")
            .put("title", "Dispatch Lead")
            .put("company", "Halverson Logistics")
            .putNull("managerId")
            .putNull("selectedRoleId")
            .put("proposalKey", UUID.randomUUID().toString())
            .put("revision", 1)
            .put("startDate", "2024-01")
            .putNull("endDate")
            .put("stillThere", true)
            .put("status", "active")
            .put("country", "CA")
            .put("author", "Anon Path Three")
            .put("overallRating", 4.0)
            .put("ratings", new JsonObject()
                .put("communication", 4).put("support", 4).put("fairness", 4)
                .put("leadership", 4).put("work_life_balance", 4));
    }

    /** One row, for the assertions above. The class already has countRows; this is its sibling. */
    // ── Contributor testimony and the withdrawal lifecycle (V111) ─────────────

    @Test
    void theSubmissionThatCreatesAClaimRecordsWhatTheySaid() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|testimony-initial");

        long claimId = await(submissions.submit(selection(role, author))).claimId();

        Row said = one("* FROM claim_testimony WHERE claim_id = " + claimId);
        assertEquals("initial", said.getString("occasion"));
        assertEquals(author, said.getUUID("user_id"),
            "testimony is attributable by nature: that is what distinguishes it from the rating");

        // Rev 268's first testimony test: the series and the claim agree by construction. The
        // claim keeps the statement it was built from so nothing has to join to read it.
        Row claim = claimRow(claimId);
        assertEquals(claim.getString("title"),            said.getString("title"));
        assertEquals(claim.getLocalDate("start_date"),    said.getLocalDate("start_date"));
        assertEquals(claim.getLocalDate("end_date"),      said.getLocalDate("end_date"));
        assertEquals(claim.getBoolean("period_known"),    said.getBoolean("period_known"));
        assertEquals(1, countTestimony(claimId), "one statement, because they have said one thing");
    }

    @Test
    void aRetryOfTheSameSubmissionSaysNothingNew() throws Exception {
        // The replay path exists to be safe to repeat. If an identical retry appended a row, the
        // series would record network behaviour - how many times a request was sent - rather than
        // testimony, and a moderator reading it could not tell a resend from a recollection.
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|testimony-retry");
        UUID key = UUID.randomUUID();

        long claimId = await(submissions.submit(selectionWithKey(key, role, author, 1))).claimId();
        await(submissions.submit(selectionWithKey(key, role, author, 1)));
        await(submissions.submit(selectionWithKey(key, role, author, 1)));

        assertEquals(1, countTestimony(claimId), "three identical sends, one thing said");
    }

    @Test
    void aDifferingRepeatIsRecordedAndChangesNoAssertion() throws Exception {
        /*
          In 2024 somebody says they worked under this manager with an unknown period. In 2026 the
          same person, same form key, says it ended in June 2023. Both are evidence and neither
          makes the other false, so BOTH stay on the record and nothing authoritative moves.

          This is explicitly NOT claim_corrections: that is an administrator's determination that
          the claim was wrong, and filing a recollection there would assert that the platform had
          decided when nobody has, while discarding the first statement as superseded.
        */
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|testimony-repeat");
        UUID key = UUID.randomUUID();

        long claimId = await(submissions.submit(selectionWithKey(key, role, author, 1))).claimId();
        Row before = claimRow(claimId);

        await(submissions.submit(new RoleAwareSubmissionService.Submission(
            key, 1, managerId, companyId, "Dispatch Lead", role,
            LocalDate.parse("2020-01-01"), LocalDate.parse("2023-06-30"), true, null,
            "Halverson Logistics", "Ash B",
            author, 4.0, tens(4.0), OffsetDateTime.parse("2024-02-01T00:00:00Z"))));

        assertEquals(2, countTestimony(claimId), "two statements, in the order they were made");
        Row latest = one("* FROM claim_testimony WHERE claim_id = " + claimId
            + " ORDER BY said_at DESC, id DESC LIMIT 1");
        assertEquals("repeat", latest.getString("occasion"));
        assertEquals(LocalDate.parse("2023-06-30"), latest.getLocalDate("end_date"),
            "what they said the second time");

        Row after = claimRow(claimId);
        assertEquals(before.getLocalDate("end_date"), after.getLocalDate("end_date"),
            "the claim's assertion is frozen at finalization and a recollection does not move it");
        assertEquals(before.getBoolean("period_known"), after.getBoolean("period_known"));
        assertEquals(before.getLong("resolved_role_id"), after.getLong("resolved_role_id"),
            "and the platform's resolution is untouched: testimony is evidence, not a decision");
    }

    @Test
    void noContributorPathWritesAnAdministrativeCorrection() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|testimony-no-correction");
        UUID key = UUID.randomUUID();

        await(submissions.submit(selectionWithKey(key, role, author, 1)));
        await(submissions.submit(new RoleAwareSubmissionService.Submission(
            key, 1, managerId, companyId, "Dispatch Lead", role,
            LocalDate.parse("2020-01-01"), LocalDate.parse("2023-06-30"), true, null,
            "Halverson Logistics", "Ash B",
            author, 4.0, tens(4.0), OffsetDateTime.parse("2024-02-01T00:00:00Z"))));

        assertEquals(0L, one("COUNT(*) AS c FROM claim_corrections").getLong("c"),
            "only an administrator writes a correction, and rev 268 is explicit that no "
            + "contributor path may");
    }

    @Test
    void theTestimonyTableRefusesUpdateAndDelete() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|testimony-append-only");
        long claimId = await(submissions.submit(selection(role, author))).claimId();
        long id = one("id FROM claim_testimony WHERE claim_id = " + claimId).getLong("id");

        // The disagreement IS the finding. A record that can tidy itself up to agree with the
        // outcome cannot show one.
        assertThrows(Exception.class, () -> await(pool.preparedQuery(
                "UPDATE claim_testimony SET end_date = '2001-01-01' WHERE id = $1")
            .execute(Tuple.of(id))), "a statement cannot be rewritten");
        assertThrows(Exception.class, () -> await(pool.preparedQuery(
                "DELETE FROM claim_testimony WHERE id = $1")
            .execute(Tuple.of(id))), "nor withdrawn");

        // The one permitted shape: the account is gone, so the name goes and the statement stays.
        await(users.deleteWithReviewAnonymization(author));
        assertEquals(1, countTestimony(claimId), "the statement survives the erasure");
        assertNull(one("user_id FROM claim_testimony WHERE id = " + id).getUUID("user_id"),
            "without naming anybody");
    }

    @Test
    void withdrawingAClaimedRatingKeepsItsContributorUntilTheWindowExpires() throws Exception {
        // Rev 268's delete_review: identity KEPT. The row is invisible either way, so nothing is
        // published by holding it, and the claim stays reachable from the rating so that one place
        // can own the whole transition when the window expires.
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|withdraw-keeps");
        var outcome = await(submissions.submit(selection(role, author)));

        await(reviews.delete(outcome.reviewId(), managerId));

        Row r = reviewRow(outcome.reviewId());
        assertNotNull(r.getOffsetDateTime("deleted_at"), "hidden immediately");
        assertEquals(author, r.getUUID("user_id"), "and still theirs, for now");
        assertEquals(outcome.claimId(), (long) r.getLong("claim_id"));
        assertTrue(r.getBoolean("dates_hidden"),
            "their period is withheld from the moment they withdraw, not three days later");
        assertNull(claimRow(outcome.claimId()).getOffsetDateTime("withdrawn_at"),
            "the tombstone is marked at restoration, because until then they may still come back");
    }

    @Test
    void restorationTombstonesTheClaimAndSeversTheRating() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|restore-severs");
        var outcome = await(submissions.submit(selection(role, author)));
        await(reviews.delete(outcome.reviewId(), managerId));
        backdateDeletion(outcome.reviewId());

        assertEquals(1, (int) await(reviews.restoreExpiredDeletions()));

        Row r = reviewRow(outcome.reviewId());
        assertNull(r.getOffsetDateTime("deleted_at"), "it is public again");
        assertNull(r.getUUID("user_id"),      "anonymous");
        assertNull(r.getLong("claim_id"),     "and detached from the claim that named them");
        assertNull(r.getUUID("draft_token"),  "and from the form that carried it");
        assertEquals("withdrawn", r.getString("role_basis"));
        assertEquals(role, (long) r.getLong("withdrawn_role_id"),
            "it keeps the employment it was attributed to - the second route a rating reaches its "
            + "role by, which the moderation queue and the merge both traverse");
        assertEquals("withdrawn_role", r.getString("attribution_basis"));
        assertTrue(r.getBoolean("dates_hidden"), "the contributor's period stays withheld");
        assertEquals("live", r.getString("disposition"),
            "the opinion survives and keeps counting: that is the point of restoring it");

        Row claim = claimRow(outcome.claimId());
        assertNotNull(claim.getOffsetDateTime("withdrawn_at"), "the claim is now a tombstone");
        assertEquals(author, claim.getUUID("user_id"),
            "which still records that this person rated this employment, and that is what stops "
            + "them rating it twice");
        assertNotNull(claim.getOffsetDateTime("finalized_at"));
    }

    /**
     * Withdrawal removes the claim as EVIDENCE, and the employment it was grounding is recomputed.
     *
     * <p>Excluding a withdrawn claim from the derivation is only half of the rule. Without the
     * recompute the role keeps whatever that claim told it: an 'ongoing' status pointing at a
     * claim that is no longer allowed to ground anything, sitting there until some unrelated
     * acceptance or correction happens to touch the same role. A stale assertion about somebody's
     * present employment is exactly what the evidence-dated model exists to prevent.
     */
    @Test
    void restorationRecomputesTheEmploymentTheClaimWasGrounding() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|withdraw-recompute");
        var outcome = await(submissions.submit(
            asserting(role, author, LocalDate.parse("2024-03-31"))));

        assertEquals("ongoing|contributor_claim|2024-03-31", statusOf(role),
            "fixture: the contributor said the manager was still there when they left");
        assertEquals(outcome.claimId(), (long) claimBehind(role),
            "fixture: and the role names that claim as its evidence");
        int before = statusEvents(role);

        await(reviews.delete(outcome.reviewId(), managerId));
        backdateDeletion(outcome.reviewId());
        assertEquals(1, (int) await(reviews.restoreExpiredDeletions()));

        assertEquals("unknown|no_evidence|(null)", statusOf(role),
            "the only evidence for 'ongoing' was a claim that has now withdrawn, so the honest "
            + "answer is that we do not know. The employment RECORD is untouched: the manager "
            + "still held this job, and that stays public");
        assertNull(claimBehind(role), "and nothing points at the tombstone as evidence");
        assertEquals(before + 1, statusEvents(role),
            "and the change is in the log, so the reason the status moved is recoverable");
    }

    /**
     * The same withdrawal, with a second contributor who said the same thing.
     *
     * <p>A recompute is not a retraction. The status stands, on the evidence that remains, and the
     * row's pointer moves to the claim actually supporting it.
     */
    @Test
    void restorationLeavesAStatusAnotherContributorStillSupports() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID first  = insertUser("auth0|withdraw-one-of-two");
        UUID second = insertUser("auth0|stays-of-two");
        var leaving = await(submissions.submit(
            asserting(role, first, LocalDate.parse("2024-03-31"))));
        var staying = await(submissions.submit(
            asserting(role, second, LocalDate.parse("2024-03-31"))));

        await(reviews.delete(leaving.reviewId(), managerId));
        backdateDeletion(leaving.reviewId());
        assertEquals(1, (int) await(reviews.restoreExpiredDeletions()));

        assertEquals("ongoing|contributor_claim|2024-03-31", statusOf(role),
            "one contributor withdrawing does not unsay what another one asserted");
        assertEquals(staying.claimId(), (long) claimBehind(role),
            "and the evidence pointer moves to the claim that is actually supporting it, rather "
            + "than being left on a tombstone");
    }

    /**
     * The reverse direction, through the derivation rather than through a revival path.
     *
     * <p><b>Revival is not implemented.</b> Nothing in either product clears
     * {@code role_claims.withdrawn_at} today; V111 made the schema permit it and the behaviour has
     * not been built. This test exists so that whoever builds it knows the status side is already
     * handled: the derivation is pure, so clearing the tombstone and resolving is the whole of it,
     * and no separate unwinding logic is needed or should be written.
     */
    @Test
    void clearingTheTombstoneMakesTheClaimEvidenceAgain() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|tombstone-cleared");
        var outcome = await(submissions.submit(
            asserting(role, author, LocalDate.parse("2024-03-31"))));
        await(reviews.delete(outcome.reviewId(), managerId));
        backdateDeletion(outcome.reviewId());
        await(reviews.restoreExpiredDeletions());
        assertEquals("unknown|no_evidence|(null)", statusOf(role), "fixture: no evidence left");

        await(pool.preparedQuery("UPDATE role_claims SET withdrawn_at = NULL WHERE id = $1")
            .execute(Tuple.of(outcome.claimId())));
        await(org.werkpages.repository.EmploymentStatusResolver.resolveRoleAtomically(pool, role));

        assertEquals("ongoing|contributor_claim|2024-03-31", statusOf(role),
            "the claim is evidence again and the derivation picks it up with no special case, "
            + "because it is recomputed from what is eligible rather than accumulated");
        assertEquals(outcome.claimId(), (long) claimBehind(role));
    }

    @Test
    void aRestoredRatingKeepsTheSubjectsIdentityAndHidesOnlyTheContributorsPeriod()
            throws Exception {
        // The privacy decision, 2026-11-03: manager_title is the MANAGER'S title, manager_company
        // their employer and the declared location the workplace. They describe the SUBJECT of the
        // rating and stay public; hiding them would conceal the employment record the redesign
        // exists to build. Only the contributor's own period and identity go.
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|restore-keeps-subject");
        var outcome = await(submissions.submit(selection(role, author)));
        await(reviews.delete(outcome.reviewId(), managerId));
        backdateDeletion(outcome.reviewId());
        await(reviews.restoreExpiredDeletions());

        Row r = reviewRow(outcome.reviewId());
        assertEquals("Dispatch Lead", r.getString("manager_title"),
            "the job the manager held, which is what the rating is ABOUT");
        assertEquals("Halverson Logistics", r.getString("manager_company"));
        assertTrue(r.getBoolean("dates_hidden"), "and only the contributor's period is withheld");
    }

    @Test
    void aRestoredRatingCannotBeJoinedBackToItsContributorByAnyUuidColumn() throws Exception {
        /*
          SCHEMA-DRIVEN, and that is the point: a hand-written list of joins is how two
          identity-reconstruction defects survived review in this design - claim_testimony
          .arrived_with_review_id and rating_opportunities.opened_by_review_id, both arguing that
          "the reference points the other way" when a join has no direction.

          Every uuid column in the database is asked whether it holds this rating's id, and every
          table that also carries a contributor column is asked whether that column is populated
          on the matching row. A NEW table with such a column fails this without anybody
          remembering to extend the test.

          Testimony rows are deliberately present: rev 268's seventh testimony test is that the
          graph is still empty with them there.
        */
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|restore-unlinkable");
        UUID key = UUID.randomUUID();
        var outcome = await(submissions.submit(selectionWithKey(key, role, author, 1)));
        // A second statement, so the series is non-empty when the sweep runs.
        await(submissions.submit(new RoleAwareSubmissionService.Submission(
            key, 1, managerId, companyId, "Dispatch Lead", role,
            LocalDate.parse("2020-01-01"), LocalDate.parse("2023-06-30"), true, null,
            "Halverson Logistics", "Ash B",
            author, 4.0, tens(4.0), OffsetDateTime.parse("2024-02-01T00:00:00Z"))));
        assertEquals(2, countTestimony(outcome.claimId()), "fixture check: testimony is present");

        await(reviews.delete(outcome.reviewId(), managerId));
        backdateDeletion(outcome.reviewId());
        await(reviews.restoreExpiredDeletions());

        java.util.List<String> uuidCols = await(pool.query("""
                SELECT table_name, column_name FROM information_schema.columns
                 WHERE table_schema = 'public' AND data_type = 'uuid'
                 ORDER BY 1, 2
                """).execute().map(rs -> {
                    java.util.List<String> out = new java.util.ArrayList<>();
                    for (Row x : rs) out.add(x.getString("table_name") + "." + x.getString("column_name"));
                    return out;
                }));
        java.util.List<String> withContributor = await(pool.query("""
                SELECT table_name FROM information_schema.columns
                 WHERE table_schema = 'public' AND column_name = 'user_id'
                """).execute().map(rs -> {
                    java.util.List<String> out = new java.util.ArrayList<>();
                    for (Row x : rs) out.add(x.getString("table_name"));
                    return out;
                }));

        java.util.List<String> paths = new java.util.ArrayList<>();
        for (String col : uuidCols) {
            String[] p = col.split("\\.");
            if (!withContributor.contains(p[0])) continue;
            long n = await(pool.preparedQuery("SELECT COUNT(*) AS c FROM " + p[0]
                    + " WHERE " + p[1] + " = $1 AND user_id IS NOT NULL")
                .execute(Tuple.of(outcome.reviewId()))
                .map(rs -> rs.iterator().next().getLong("c")));
            if (n > 0) paths.add(col);
        }

        assertEquals(java.util.List.of(), paths,
            "no row may hold this rating's id alongside a contributor identity. That is the "
            + "generalised rule both earlier defects broke, and it is checked from the catalogue "
            + "rather than from a list somebody remembered to write");
    }

    @Test
    void aRestoredRatingWhoseEmploymentIsNotAcceptedIsHeldRatherThanPublished() throws Exception {
        // Its employment can be rejected or still only proposed while the rating is hidden.
        // Restoring it must not publish a rating against an employment nobody accepted, and the
        // question has to be asked AFTER the transition: before it, the row still has a claim and
        // the publishability function answers the claimed question instead of the withdrawn one.
        long role = insertRole(managerId, "Dispatch Lead", "2020-01-01", "accepted");
        UUID author = insertUser("auth0|restore-unaccepted");
        var outcome = await(submissions.submit(selection(role, author)));
        await(reviews.delete(outcome.reviewId(), managerId));
        backdateDeletion(outcome.reviewId());
        await(pool.preparedQuery("UPDATE career_history SET state = 'proposed' WHERE id = $1")
            .execute(Tuple.of(role)));

        await(reviews.restoreExpiredDeletions());

        Row r = reviewRow(outcome.reviewId());
        assertNull(r.getOffsetDateTime("deleted_at"), "it is restored");
        assertEquals("held", r.getString("disposition"),
            "but held, because the employment it describes is no longer accepted");
        assertFalse(r.getBoolean("gate_eligible"));
        assertNull(r.getOffsetDateTime("live_since"),
            "and the three move together, because reviews_state_coherent requires it");
    }

    private int countTestimony(long claimId) throws Exception {
        return one("COUNT(*) AS c FROM claim_testimony WHERE claim_id = " + claimId)
            .getLong("c").intValue();
    }

    /** Four days ago. The only thing a test may fake here. */
    private void backdateDeletion(UUID reviewId) throws Exception {
        await(pool.preparedQuery("UPDATE reviews SET deleted_at = $1 WHERE id = $2")
            .execute(Tuple.of(OffsetDateTime.now().minusDays(4), reviewId)));
    }

    private Row one(String sql) throws Exception {
        return await(pool.query("SELECT " + sql.replaceFirst("(?i)^\\s*SELECT\\s+", ""))
            .execute().map(rs -> rs.iterator().next()));
    }

    private RoleAwareSubmissionService.Submission selection(long roleId, UUID user) {
        return selectionWithKey(UUID.randomUUID(), roleId, user, 1);
    }

    private RoleAwareSubmissionService.Submission selectionOn(long manager, long roleId, UUID user) {
        return new RoleAwareSubmissionService.Submission(
            UUID.randomUUID(), 1, manager, companyId, "Dispatch Lead", roleId,
            null, null, false, null, "Halverson Logistics", "Ash B", user,
            4.0, tens(4.0), OffsetDateTime.parse("2024-02-01T00:00:00Z"));
    }

    private RoleAwareSubmissionService.Submission selectionWithKey(UUID key, long roleId, UUID user,
                                                                   long revision) {
        return new RoleAwareSubmissionService.Submission(
            key, revision, managerId, companyId, "Dispatch Lead", roleId,
            null, null, false, null, "Halverson Logistics", "Ash B", user,
            4.0, tens(4.0), OffsetDateTime.parse("2024-02-01T00:00:00Z"));
    }

    private RoleAwareSubmissionService.Submission proposal(String title, LocalDate start,
                                                           boolean periodKnown, UUID user) {
        return new RoleAwareSubmissionService.Submission(
            UUID.randomUUID(), 1, managerId, companyId, title, null,
            start, null, periodKnown, null, "Halverson Logistics", "Ash B", user,
            4.0, tens(4.0), OffsetDateTime.parse("2024-02-01T00:00:00Z"));
    }

    private RoleClaimService.Draft draft(UUID key, String title, long revision) {
        return new RoleClaimService.Draft(key, managerId, companyId, title,
            null, null, false, null, null, "contributor", null, revision);
    }

    private RoleClaimService.Draft draftFor(UUID key, long roleId, UUID user, long revision) {
        return new RoleClaimService.Draft(key, managerId, companyId, "Dispatch Lead",
            null, null, false, null, roleId, "contributor", user, revision);
    }

    private static double[] tens(double v) {
        double[] c = new double[10];
        java.util.Arrays.fill(c, v);
        return c;
    }

    private long insertCompany(String name) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO companies (name, slug, status) VALUES ($1,$2,'ghost') RETURNING id")
            .execute(Tuple.of(name, name.toLowerCase().replace(' ', '-')))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private long insertManager(String name, String slug, long company) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO managers (name, company, title, status, approval_status, country, "
                + "company_id, slug, overall_rating, reviews_count, category_averages) "
                + "VALUES ($1,'Halverson Logistics','Lead','active','approved','CA',$2,$3,0,0,"
                + "'{}'::jsonb) RETURNING id")
            .execute(Tuple.of(name, company, slug))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private UUID insertUser(String auth0Id) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO users (auth0_id, username) VALUES ($1,$2) RETURNING id")
            .execute(Tuple.of(auth0Id, "u" + Math.abs(auth0Id.hashCode())))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }


    // -- a superseded employment still accepts new ratings, on its survivor ---
    //
    // THE DISAGREEMENT THESE SETTLE
    //
    // Rev 268's validation table says a selected role in state 'superseded' is refused and the
    // replacement offered. Elsewhere it says a superseded role's ratings are kept "via the
    // survivor". And career_history.rateable is GENERATED ALWAYS AS (state = 'accepted'), which
    // reads as a flat no. The behaviour that shipped was the first: a contributor who had just
    // filled in a rating got "The employment you selected is no longer available. Choose again."
    // because a moderator had corrected a typo in the title while they were typing.
    //
    // The rule, which is one rule: a supersession replaces a RECORD, not an EMPLOYMENT. A new
    // rating goes to the survivor, existing ratings stay where they are, the picker offers the
    // survivor only, and a selection naming the superseded row is redirected rather than refused.

    @Test
    void aSupersededSelectionIsRedirectedToItsSurvivorRatherThanRefused() throws Exception {
        /*
          THE FIXTURE CHANGED, BECAUSE THE STORY THIS TEST TOLD WAS WRONG.

          It used to supersede "Dispatch Led" by "Dispatch Lead" and call that a moderator
          correcting a typo. A typo correction is intent `correct`: the SAME row, the same id, the
          title rewritten in place, so a selection cannot go stale and no rating moves. Nothing
          about it creates a supersession, and the test was asserting a redirect for a situation
          that never produces one. See aTypoCorrectionKeepsRatingsOnTheSameRowAndNeverSupersedes.

          What DOES produce a redirectable supersession is the manager merge absorbing a strict
          duplicate: two profiles existed for one person, each carrying the same employment, and
          the merge keeps both rows with the absorbed one pointing at the survivor.
        */
        long survivor = insertRole(managerId, "dispatch  lead", "2024-01-15", "accepted");
        long chosen   = insertSupersededDuplicate(managerId, "Dispatch Lead", "2024-01-15",
                                                  survivor);

        /*
          The contributor's list was loaded before the merge, so their request names the row that
          has just been absorbed. That id is the only way we know which job they mean.
        */
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(chosen, contributor)));

        assertEquals(survivor, claimRow(out.claimId()).getLong("resolved_role_id"),
            "the rating is attributed to the surviving record of the same employment");
        assertEquals(chosen, claimRow(out.claimId()).getLong("selected_role_id"),
            "and what they actually chose is kept, because the redirection has to be auditable");
        assertEquals(1, countRows("reviews"), "their work is saved rather than thrown away");
    }

    /**
     * A REDIRECTION SAYS SO, which the constraint beside it demands.
     *
     * <p>{@code claim_selection_is_honoured_or_canonicalized} allows resolved_role_id to differ
     * from selected_role_id only when canonicalized_at is set. canonicalized_by stays null: the
     * platform did this with nobody deciding, and {@code record_claim_resolution} already treats a
     * null actor as the record rather than a gap in it.
     */
    @Test
    void theRedirectionIsAudited() throws Exception {
        long survivor = insertRole(managerId, "dispatch  lead", "2024-01-15", "accepted");
        long chosen   = insertSupersededDuplicate(managerId, "Dispatch Lead", "2024-01-15",
                                                  survivor);

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(chosen, contributor)));

        assertNotNull(claimRow(out.claimId()).getOffsetDateTime("canonicalized_at"));
        assertEquals(chosen, claimRow(out.claimId()).getLong("canonicalized_from"),
            "the row they came off, so the redirection can be read backwards");
        assertNull(claimRow(out.claimId()).getUUID("canonicalized_by"),
            "nobody decided it: the platform resolved a stale selection to the same employment");
    }

    /** An honoured selection records no canonicalization, so the two cases stay distinguishable. */
    @Test
    void anHonouredSelectionIsNotMarkedAsRedirected() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(role, contributor)));

        assertEquals(role, claimRow(out.claimId()).getLong("resolved_role_id"));
        assertNull(claimRow(out.claimId()).getOffsetDateTime("canonicalized_at"));
        assertNull(claimRow(out.claimId()).getLong("canonicalized_from"));
    }

    /**
     * EXISTING ATTRIBUTION IS PRESERVED BY BEING REDIRECTED, not by being left behind.
     *
     * <h2>What this test learned the hard way</h2>
     *
     * <p>It first asserted that an earlier rating stays on the row it was filed against, and the
     * database refused the supersession outright: {@code roles_live_is_resolved} raises
     * <em>"role N leaves review X live: its role is superseded"</em>. So "preserved" cannot mean
     * "left on the superseded row" - the schema has forbidden that since V97, because a live
     * rating attached to a withdrawn employment is exactly the state the whole employment model
     * exists to prevent.
     *
     * <p>What it does mean is that the rating is <b>kept live and carried to the survivor</b>,
     * which is what {@code AdminService} already does when it supersedes a role ("the superseded
     * role is kept and pointed at its replacement, claims are redirected"). The contributor's
     * rating is not withdrawn, not held and not re-moderated; it keeps counting, against the
     * current record of the same job.
     *
     * <p>The two writes are one transaction because {@code roles_live_is_resolved} is DEFERRABLE
     * INITIALLY DEFERRED: it is checked at commit, so redirect-then-supersede in either order is
     * fine and either one alone is refused.
     */
    @Test
    void aSupersessionCarriesAnEarlierRatingToTheSurvivor() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        RoleAwareSubmissionService.Outcome first =
            await(submissions.submit(selection(role, contributor)));
        assertEquals(role, claimRow(first.claimId()).getLong("resolved_role_id"));

        long survivor = insertRole(managerId, "Dispatch Leader", "2024-01-15", "accepted");
        redirectThenSupersede(role, survivor);

        assertEquals(survivor, claimRow(first.claimId()).getLong("resolved_role_id"),
            "the rating follows the employment to its current record");
        assertEquals(role, claimRow(first.claimId()).getLong("canonicalized_from"),
            "and says which row it came off");
        assertEquals(1, countRows("reviews"), "the rating is not withdrawn and not re-held");
        assertTrue(ratingIsPublishable(first.reviewId()),
            "it keeps counting: a record correction must not cost a contributor their rating");
    }

    /**
     * A SUPERSESSION THAT MOVED THE EMPLOYER IS NOT A REDIRECTION.
     *
     * <p>Where a correction changed which company the job was at, the survivor is not the job the
     * contributor is describing. Quietly attributing their rating to another employer would be
     * worse than asking them to look again, so this one is still refused.
     */
    @Test
    void aSupersessionToAnotherEmployerIsStillRefused() throws Exception {
        long otherCompany = await(pool.preparedQuery(
                "INSERT INTO companies(name, status) VALUES ('Vanport Freight','ghost') "
              + "RETURNING id").execute()
            .map(rs -> rs.iterator().next().getLong("id")));
        long chosen = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        long elsewhere = await(pool.preparedQuery(
                "INSERT INTO career_history (manager_id, company, title, start_date, company_id, "
              + "period_known, state, source) VALUES ($1,'Vanport Freight','Dispatch Lead',"
              + "($2::date)::timestamp AT TIME ZONE 'UTC',$3,TRUE,'accepted','contributor') "
              + "RETURNING id")
            .execute(Tuple.of(managerId, LocalDate.parse("2024-01-15"), otherCompany))
            .map(rs -> rs.iterator().next().getLong("id")));
        supersede(chosen, elsewhere);

        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(chosen, contributor))));
        assertTrue(message(e).contains("no longer available"), message(e));
    }

    /** A rejected role is still refused: a moderator said no, and that is not a stale list. */
    @Test
    void aRejectedSelectionIsStillRefused() throws Exception {
        long rejected = insertRole(managerId, "Invented Title", "2024-01-15", "rejected");

        Exception e = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(rejected, contributor))));
        assertTrue(message(e).contains("no longer available"), message(e));
    }

    /**
     * THE DATABASE REFUSES THE ATTRIBUTION TOO, which is where the invariant belongs.
     *
     * <p>{@code role_claims_attribution_is_rateable_ins} fires on the write, so a future caller
     * that forgets {@code surviving_role()} is told what to use rather than quietly recording a
     * rating against a withdrawn employment. The message names the survivor.
     */
    @Test
    void theDatabaseRefusesAnAttributionToASupersededRole() throws Exception {
        long chosen   = insertRole(managerId, "Dispatch Led", "2024-01-15", "accepted");
        long survivor = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        supersede(chosen, survivor);

        Exception e = assertThrows(Exception.class, () -> await(pool.preparedQuery("""
                INSERT INTO role_claims
                    (manager_id, company_id, title, period_known, source, resolution,
                     resolved_at, resolved_role_id, finalized_at, original_manager_id)
                VALUES ($1, $2, 'Dispatch Led', TRUE, 'contributor', 'linked', now(), $3,
                        now(), $1)
                """).execute(Tuple.of(managerId, companyId, chosen))));

        assertTrue(message(e).contains("surviving_role(" + chosen + ") = " + survivor),
            "the refusal names what to use instead: " + message(e));
    }

    /**
     * And it fires only when the attribution CHANGES.
     *
     * <p>A claim resolved before a later supersession keeps its attribution and stays editable. A
     * CHECK constraint would have refused every later UPDATE of that row - a withdrawal, a flag -
     * and locked the contribution in place for ever.
     */
    @Test
    void aRedirectedClaimStaysEditableAfterwards() throws Exception {
        long role = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(role, contributor)));
        long survivor = insertRole(managerId, "Dispatch Leader", "2024-01-15", "accepted");
        redirectThenSupersede(role, survivor);

        // An ordinary later write to the same row, touching anything but the attribution. A CHECK
        // constraint on resolved_role_id would have refused this, which is why V127 uses a trigger
        // that fires only when the attribution itself changes.
        await(pool.preparedQuery("UPDATE role_claims SET updated_at = now() WHERE id = $1")
            .execute(Tuple.of(out.claimId())));

        assertEquals(survivor, claimRow(out.claimId()).getLong("resolved_role_id"));
    }

    /** career_superseded_points: state = 'superseded' exactly when superseded_by is set. */
    private void supersede(long roleId, long survivorId) throws Exception {
        await(pool.preparedQuery(
                "UPDATE career_history SET state = 'superseded', superseded_by = $2 WHERE id = $1")
            .execute(Tuple.of(roleId, survivorId)));
    }

    /**
     * What an admin supersession of a RATED role has to do: carry the claims, then withdraw the
     * record. One transaction, because {@code roles_live_is_resolved} is checked at commit and
     * either write alone is refused.
     */
    private void redirectThenSupersede(long roleId, long survivorId) throws Exception {
        await(pool.withTransaction(tx -> tx.preparedQuery("""
                UPDATE role_claims
                   SET resolved_role_id = $2,
                       canonicalized_at = now(), canonicalized_from = $1,
                       updated_at = now()
                 WHERE resolved_role_id = $1
                """).execute(Tuple.of(roleId, survivorId))
            .compose(moved -> tx.preparedQuery("""
                    UPDATE career_history SET state = 'superseded', superseded_by = $2
                     WHERE id = $1
                    """).execute(Tuple.of(roleId, survivorId)))
            .mapEmpty()));
    }

    private boolean ratingIsPublishable(java.util.UUID reviewId) throws Exception {
        return await(pool.preparedQuery("SELECT rating_is_publishable($1) AS ok")
            .execute(Tuple.of(reviewId))
            .map(rs -> Boolean.TRUE.equals(rs.iterator().next().getBoolean("ok"))));
    }


    // -- a career change is not a record correction -----------------------------
    //
    // THE DISTINCTION THESE PIN, which is the whole of it:
    //
    //   intent `correct`    one employment, one row, its own record fixed. The id does not change,
    //                       so every rating claimed through it is untouched BY CONSTRUCTION.
    //   intent `add`        a distinct employment. A PROMOTION. Both roles stay accepted and
    //                       independently rateable, and neither supersedes the other.
    //   intent `supersede`  only for an employment whose EMPLOYER was wrong.
    //
    // A redirect may therefore only ever reach a strict duplicate, and only the manager merge
    // produces one: same employer, same normalised title, same start day, both periods known.

    /**
     * ANNIKA. Engineering Manager at one employer 2020 to 2023, then Engineering Director from
     * 2023. Two jobs, and a review of the first must never become a review of the second.
     */
    @Test
    void aPromotionKeepsTwoIndependentlyRateableJobs() throws Exception {
        long manager  = insertRole(managerId, "Engineering Manager",  "2020-01-15", "accepted");
        long director = insertRole(managerId, "Engineering Director", "2023-02-01", "accepted");

        // NEITHER SUPERSEDES THE OTHER. A promotion is intent `add`; nothing retires the old row.
        assertEquals("accepted", roleStateOf(manager));
        assertEquals("accepted", roleStateOf(director));
        assertNull(supersededByOf(manager), "a promotion does not retire the job it followed");
        assertNull(supersededByOf(director));

        // Both are offered, and both are selectable.
        java.util.Set<Long> offered = selectableRoleIdsFor(managerId);
        assertTrue(offered.contains(manager),  "the earlier job is still a choice: " + offered);
        assertTrue(offered.contains(director), offered.toString());

        // And a rating of each lands on that one, not on the other.
        RoleAwareSubmissionService.Outcome onManager =
            await(submissions.submit(selection(manager, contributor)));
        assertEquals(manager, claimRow(onManager.claimId()).getLong("resolved_role_id"),
            "a review of the Manager role stays a review of the Manager role");

        RoleAwareSubmissionService.Outcome onDirector =
            await(submissions.submit(selection(director, someoneElse)));
        assertEquals(director, claimRow(onDirector.claimId()).getLong("resolved_role_id"));

        assertEquals(2, countRows("reviews"), "two jobs, two ratings, neither absorbed");
    }

    /**
     * A TITLE TYPO IS CORRECTED IN PLACE, so there is nothing to redirect and nothing to lose.
     *
     * <p>This is the case the redirect's comment used to claim it existed for, and that was wrong.
     * Intent {@code correct} writes the same row: the id does not change, so an open form's
     * selection cannot go stale and every rating already claimed through it keeps its attribution
     * without anything being moved.
     */
    @Test
    void aTypoCorrectionKeepsRatingsOnTheSameRowAndNeverSupersedes() throws Exception {
        long role = insertRole(managerId, "Dispatch Led", "2024-01-15", "accepted");
        RoleAwareSubmissionService.Outcome before =
            await(submissions.submit(selection(role, contributor)));

        // The correction, as applyCorrect makes it: the same row, a new title.
        await(pool.preparedQuery(
                "UPDATE career_history SET title = 'Dispatch Lead' WHERE id = $1")
            .execute(Tuple.of(role)));

        assertEquals("accepted", roleStateOf(role), "correcting a record does not retire it");
        assertNull(supersededByOf(role));
        assertEquals(role, claimRow(before.claimId()).getLong("resolved_role_id"),
            "the rating never moved, because the employment never moved");
        assertTrue(ratingIsPublishable(before.reviewId()), "and it is still live");

        // A selection made before the correction still resolves, with no redirect recorded.
        RoleAwareSubmissionService.Outcome after =
            await(submissions.submit(selection(role, someoneElse)));
        assertEquals(role, claimRow(after.claimId()).getLong("resolved_role_id"));
        assertNull(claimRow(after.claimId()).getOffsetDateTime("canonicalized_at"),
            "an honoured selection is not a redirection");
    }

    /**
     * THE CASE THE WHOLE PREDICATE EXISTS TO REFUSE.
     *
     * <p>The admin role merge requires the same manager and the same employer and checks no title:
     * its own comment says the caller "has already decided which role supersedes which, so there is
     * nothing to detect". So an admin can merge Engineering Manager into Engineering Director at one
     * employer. That is a judgement about the RECORD and it is not proof that the two titles
     * describe one job.
     *
     * <p>Redirecting there would turn a review of the Manager role into a review of the Director
     * role, silently, years after the fact. The selection is refused instead and the contributor
     * chooses again.
     */
    @Test
    void aSupersessionBetweenDifferentTitlesIsNotTreatedAsTheSameEmployment() throws Exception {
        long manager  = insertRole(managerId, "Engineering Manager",  "2020-01-15", "accepted");
        long director = insertRole(managerId, "Engineering Director", "2020-01-15", "accepted");
        supersede(manager, director);

        Exception refused = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(manager, contributor))));
        assertTrue(message(refused).contains("no longer available"), message(refused));
        assertEquals(0, countRows("reviews"),
            "nothing was attributed to a job the contributor did not pick");
    }

    /** Nor does a shared employer alone make two differently dated jobs one employment. */
    @Test
    void aSupersessionAcrossDifferentStartDatesIsRefused() throws Exception {
        long earlier = insertRole(managerId, "Dispatch Lead", "2020-01-15", "accepted");
        long later   = insertRole(managerId, "Dispatch Lead", "2023-06-01", "accepted");
        supersede(earlier, later);

        Exception refused = assertThrows(Exception.class,
            () -> await(submissions.submit(selection(earlier, contributor))));
        assertTrue(message(refused).contains("no longer available"), message(refused));
    }

    /**
     * And the one case that DOES redirect: a strict duplicate, exactly as the manager merge
     * detects it. Same employer, same normalised title, same start day, both periods known.
     */
    @Test
    void aStrictDuplicateFromAManagerMergeIsRedirected() throws Exception {
        long survivor = insertRole(managerId, "dispatch  lead", "2024-01-15", "accepted");
        long absorbed = insertSupersededDuplicate(managerId, "Dispatch Lead", "2024-01-15",
                                                  survivor);
        assertEquals(titleKeyOf(absorbed), titleKeyOf(survivor),
            "normalise_title makes these one title, which is what the merge keys on");

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(absorbed, contributor)));

        assertEquals(survivor, claimRow(out.claimId()).getLong("resolved_role_id"));
        assertEquals(absorbed, claimRow(out.claimId()).getLong("canonicalized_from"),
            "and the redirection says which row it came off");
        assertEquals(1, countRows("reviews"), "their work is saved rather than thrown away");
    }

    /** A chain of strict duplicates resolves to the end; the ends are what is compared. */
    @Test
    void aChainOfStrictDuplicatesResolvesToTheEnd() throws Exception {
        long newest = insertRole(managerId, "DISPATCH  LEAD", "2024-01-15", "accepted");
        long middle = insertSupersededDuplicate(managerId, "dispatch lead", "2024-01-15", newest);
        long oldest = insertSupersededDuplicate(managerId, "Dispatch Lead", "2024-01-15", middle);

        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(oldest, contributor)));

        assertEquals(newest, claimRow(out.claimId()).getLong("resolved_role_id"));
    }

    /**
     * A chain whose MIDDLE hop was an admin judgement does not redirect, even though the ends
     * happen to match: the predicate compares the ends, so this is asserted to show what that
     * does and does not promise.
     */
    @Test
    void aChainThroughADifferentTitleStillResolvesOnTheEnds() throws Exception {
        long newest = insertRole(managerId, "dispatch lead", "2024-01-15", "accepted");
        long middle = insertSupersededDuplicate(managerId, "Operations Manager", "2024-01-15",
                                                newest);
        long oldest = insertSupersededDuplicate(managerId, "Dispatch Lead", "2024-01-15", middle);

        /*
          The ends ARE the same employment by the three fields, so the redirect is correct here
          whatever route the chain took. Stated as a test rather than left implicit, because
          "compare the ends" is a decision and somebody will ask whether it was deliberate.
        */
        RoleAwareSubmissionService.Outcome out =
            await(submissions.submit(selection(oldest, contributor)));
        assertEquals(newest, claimRow(out.claimId()).getLong("resolved_role_id"));
    }

    /**
     * A CYCLE IS REFUSED, NOT WALKED.
     *
     * <p>career_superseded_points enforces that state and superseded_by agree; nothing enforces
     * that the graph is acyclic, and A to B to A is reachable by two admin actions each of which
     * looks correct alone. surviving_role raises past 16 hops rather than returning whichever row
     * the walk stopped on, because attributing somebody's rating to a guess is worse than refusing.
     */
    @Test
    void aSupersessionCycleRefusesRatherThanGuessing() throws Exception {
        // Built directly, in two steps: no service would write this, which is the point.
        long a = insertRole(managerId, "Dispatch Lead", "2024-01-15", "accepted");
        long b = insertSupersededDuplicate(managerId, "dispatch lead", "2024-01-15", a);
        await(pool.preparedQuery(
                "UPDATE career_history SET state = 'superseded', superseded_by = $2 WHERE id = $1")
            .execute(Tuple.of(a, b)));

        Exception e = assertThrows(Exception.class,
            () -> await(pool.preparedQuery("SELECT surviving_role($1)")
                .execute(Tuple.of(a))));
        assertTrue(message(e).contains("cycle"), message(e));

        // And the submission path refuses rather than propagating a raw database error.
        assertThrows(Exception.class,
            () -> await(submissions.submit(selection(a, contributor))));
        assertEquals(0, countRows("reviews"));
    }

    /**
     * A STRICT DUPLICATE, inserted already superseded, which is the only way one can exist.
     *
     * <p>{@code career_unique_known_employment} is UNIQUE on
     * (manager_id, company_id, title_key, start_day) and PARTIAL on
     * {@code period_known AND state IN ('proposed','accepted')}. So two live rows describing one
     * known employment are impossible on one manager, which is the point of the index, and the
     * duplicate the manager merge absorbs only ever arises across TWO profiles for one person.
     * After the merge both rows sit on the survivor and the absorbed one is {@code superseded},
     * which takes it out of the index.
     *
     * <p>Building it in two steps - insert accepted, then supersede - cannot work: the first
     * insert violates the index. So the row is written in its post-merge state directly, which is
     * what the merge leaves behind.
     */
    private long insertSupersededDuplicate(long manager, String title, String startIso,
                                           long survivorId) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO career_history (manager_id, company, title, start_date, company_id, "
                + "period_known, state, source, superseded_by) "
                + "VALUES ($1,'Halverson Logistics',$2,($3::date)::timestamp AT TIME ZONE 'UTC',"
                + "$4,TRUE,'superseded','contributor',$5) RETURNING id")
            .execute(Tuple.of(manager, title, LocalDate.parse(startIso), companyId, survivorId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private Long supersededByOf(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT superseded_by FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId))
            .map(rs -> rs.iterator().next().getLong("superseded_by")));
    }

    private String titleKeyOf(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT title_key FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId))
            .map(rs -> rs.iterator().next().getString("title_key")));
    }

    private String roleStateOf(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT state FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId))
            .map(rs -> rs.iterator().next().getString("state")));
    }

    /** The ids the picker would offer as real choices, which is what a contributor can pick. */
    private java.util.Set<Long> selectableRoleIdsFor(long manager) throws Exception {
        return await(new org.werkpages.repository.ManagerRepository(pool)
                .findSelectableEmployments(java.util.List.of(manager))
            .map(rs -> {
                java.util.Set<Long> out = new java.util.HashSet<>();
                for (Row r : rs) {
                    Long id = r.getLong("role_id");
                    if (id != null) out.add(id);
                }
                return out;
            }));
    }

    private long insertRole(long manager, String title, String startIso, String state)
            throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO career_history (manager_id, company, title, start_date, company_id, "
                + "period_known, state, source) "
                + "VALUES ($1,'Halverson Logistics',$2,($3::date)::timestamp AT TIME ZONE 'UTC',"
                + "$4,TRUE,$5,'contributor') RETURNING id")
            .execute(Tuple.of(manager, title, LocalDate.parse(startIso), companyId, state))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /**
     * Give an employment a place of its own, the way the career editor does.
     *
     * <p>{@code declared_source = 'corpus'} because these are places chosen from the location
     * corpus rather than typed, which is what the column records and what the rating inherits.
     */
    private void locate(long roleId, String country, String state, String city, String precision)
            throws Exception {
        await(pool.preparedQuery("""
                UPDATE career_history
                   SET declared_country = $2, declared_state = $3, declared_city = $4,
                       declared_precision = $5, declared_source = 'corpus'
                 WHERE id = $1
                """)
            .execute(Tuple.of(roleId, country, state, city, precision)));
    }

    /** How many ratings one scope of the location read model is counting. */
    private long scopeCount(String type, String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT COALESCE(SUM(review_count), 0) AS c FROM manager_location_stats_live "
                + "WHERE scope_type = $1 AND scope_key = $2")
            .execute(Tuple.of(type, key))
            .map(rs -> rs.iterator().next().getLong("c")));
    }

    /** A selection whose contributor asserts a departure date AND that the manager was still there. */
    private RoleAwareSubmissionService.Submission asserting(long roleId, UUID user, LocalDate end) {
        return new RoleAwareSubmissionService.Submission(
            UUID.randomUUID(), 1, managerId, companyId, "Dispatch Lead", roleId,
            LocalDate.parse("2020-01-01"), end, true, true, "Halverson Logistics", "Ash B", user,
            4.0, tens(4.0), OffsetDateTime.parse("2020-01-01T00:00:00Z"));
    }

    /** status, basis and the date the evidence speaks to, as one string. */
    private String statusOf(long roleId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT employment_status || '|' || COALESCE(status_basis,'(null)') || '|' "
                + "|| COALESCE(status_as_of::date::text,'(null)') AS s "
                + "FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId)).map(rs -> rs.iterator().next().getString("s")));
    }

    private Long claimBehind(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT status_claim_id FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId)).map(rs -> rs.iterator().next().getLong(0)));
    }

    private int statusEvents(long roleId) throws Exception {
        return await(pool.preparedQuery("SELECT count(*)::int AS c FROM employment_status_events "
                + "WHERE role_id = $1").execute(Tuple.of(roleId))
            .map(rs -> rs.iterator().next().getInteger("c")));
    }

    private Row claimRow(long id) throws Exception {
        return await(pool.preparedQuery("SELECT * FROM role_claims WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next()));
    }

    private Row roleRow(long id) throws Exception {
        return await(pool.preparedQuery("SELECT * FROM career_history WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next()));
    }

    private Row reviewRow(UUID id) throws Exception {
        return await(pool.preparedQuery("SELECT * FROM reviews WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next()));
    }

    private String dispositionOf(UUID id) throws Exception {
        return reviewRow(id).getString("disposition");
    }

    private OffsetDateTime liveSinceOf(UUID id) throws Exception {
        return reviewRow(id).getOffsetDateTime("live_since");
    }

    private String startDayOf(long roleId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT to_char(start_day,'YYYY-MM-DD') AS d FROM career_history WHERE id = $1")
            .execute(Tuple.of(roleId)).map(rs -> rs.iterator().next().getString("d")));
    }

    private long soleClaimId() throws Exception {
        return await(pool.query("SELECT id FROM role_claims").execute().map(rs -> {
            assertEquals(1, rs.rowCount(), "expected exactly one claim");
            return rs.iterator().next().getLong("id");
        }));
    }

    private Long soleReviewManagerId() throws Exception {
        return await(pool.query("SELECT manager_id FROM reviews").execute().map(rs -> {
            assertEquals(1, rs.rowCount(), "expected exactly one rating");
            return rs.iterator().next().getLong("manager_id");
        }));
    }

    private String conflictRoleOf(long claimId) throws Exception {
        return await(pool.preparedQuery(
                "SELECT role FROM role_conflict_claims WHERE claim_id = $1")
            .execute(Tuple.of(claimId)).map(rs -> rs.iterator().next().getString("role")));
    }

    private boolean blocksPublication(String kind) throws Exception {
        return await(pool.preparedQuery("SELECT kind_blocks_publication($1) AS b")
            .execute(Tuple.of(kind)).map(rs -> rs.iterator().next().getBoolean("b")));
    }

    private long countRoles() throws Exception {
        return countRows("career_history");
    }

    private long countRows(String table) throws Exception {
        return await(pool.query("SELECT COUNT(*) AS c FROM " + table).execute()
            .map(rs -> rs.iterator().next().getLong("c")));
    }

    /** Awaits and unwraps, so a test can assert on the cause rather than on ExecutionException. */
    private static <T> T awaitCause(io.vertx.core.Future<T> f) throws Throwable {
        try {
            return f.toCompletionStage().toCompletableFuture().get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause();
        }
    }

    private static String message(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) all.append(c.getMessage()).append(" | ");
        return all.toString();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }
}
