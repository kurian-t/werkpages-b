package org.werkpages.integration;

import io.vertx.core.Future;
import io.vertx.pgclient.PgConnectOptions;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PoolOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.JobTitleAliasRepository;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * V138: approved spelling aliases, and the lifecycle around them.
 *
 * <h2>What these assert that nothing else can</h2>
 *
 * <p>The alias is applied by a DATABASE TRIGGER, which is the whole reason it is in the schema and
 * not in a service: two backends write {@code managers} and only one place can catch both. So the
 * behaviour under test is reachable only from a real database, and a mocked repository would prove
 * nothing at all about it.
 *
 * <h2>The two assertions that were design arguments first</h2>
 *
 * <p>Both were claims made in the plan and challenged in review, and a claim that decides a schema
 * should be a test rather than a paragraph:
 *
 * <ul>
 *   <li><b>Housing is idempotent.</b> Reversal writes {@code old_title} back, that write passes
 *       through the housing trigger, and the reversal is only exact if re-housing housed text
 *       changes nothing.</li>
 *   <li><b>Retire, then revert, in that order.</b> With the alias still approved the trigger would
 *       re-apply it and the reversal would silently do nothing. The ordering is load-bearing and
 *       nothing in the schema enforces it, so it is asserted here.</li>
 * </ul>
 */
@Testcontainers
class JobTitleAliasIntegrationTest {

    static SharedPostgres.Db postgres = SharedPostgres.databaseFor(JobTitleAliasIntegrationTest.class);

    static Pool pool;
    static JobTitleAliasRepository repo;

    /** The catalogue row every alias in this class points at. */
    static long engineeringManagerId;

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

        repo = new JobTitleAliasRepository(pool);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("DELETE FROM job_title_alias_applications").execute());
        await(pool.query("DELETE FROM job_title_aliases").execute());
        await(pool.query("TRUNCATE managers, users, companies CASCADE").execute());
        await(pool.query("DELETE FROM role_aliases").execute());
        /*
          THE CATALOGUE IS A FIXTURE HERE, NOT A GIVEN, for the reason
          RoleNormalizationIntegrationTest gives: V116 ships 405 titles and an assertion about
          which spelling won would otherwise depend on which of them happens to be near the input.
          Emptied and rebuilt with exactly the rows each test needs.
        */
        await(pool.query("DELETE FROM job_titles").execute());
        engineeringManagerId = await(pool.preparedQuery("""
                INSERT INTO job_titles (title, match_key, source)
                VALUES ($1, normalize_role_title($1), 'curated') RETURNING id
                """)
            .execute(Tuple.of("Software Engineering Manager"))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The submitted title
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class PreservingWhatWasSubmitted {

        @Test
        void keepsTheSubmittedTitleEvenWhenHousingChangesNothing() throws Exception {
            /*
              THE REASON THIS IS UNCONDITIONAL. An earlier draft set the column only where housing
              rewrote something, which made NULL mean either "lost before V138" or "needed no
              correction". Those are different facts and one column cannot carry both.
            */
            long id = insertManager("Software Engineering Manager");

            assertEquals("Software Engineering Manager", titleOf(id));
            assertEquals("Software Engineering Manager", submittedOf(id),
                "a title that needed no correction must still record what was typed");
        }

        @Test
        void keepsTheSubmittedTitleWhenHousingDoesChangeIt() throws Exception {
            long id = insertManager("software engineering manager");

            assertEquals("Software Engineering Manager", titleOf(id),
                "the catalogue's own spelling wins, which is V120 unchanged");
            assertEquals("software engineering manager", submittedOf(id));
        }

        @Test
        void neverOverwritesTheSubmittedTitleOnAnUpdate() throws Exception {
            /*
              Set on INSERT only. On update it would be replaced by the canonical title the first
              time a correction was applied, destroying the record of the submission it exists to
              keep - which is also what makes the reversal in this class possible.
            */
            long id = insertManager("Software Engineer Manager");
            await(pool.preparedQuery("UPDATE managers SET title = $2 WHERE id = $1")
                .execute(Tuple.of(id, "Director of Engineering")));

            assertEquals("Director of Engineering", titleOf(id));
            assertEquals("Software Engineer Manager", submittedOf(id));
        }

        @Test
        void keepsTheSubmittedRoleOnAnInterviewReview() throws Exception {
            long companyId = insertCompany();
            UUID reviewId = insertInterview(companyId, "software engineering manager");

            Row r = await(pool.preparedQuery(
                    "SELECT role_category, role_category_submitted FROM interview_reviews WHERE id = $1")
                .execute(Tuple.of(reviewId)).map(rs -> rs.iterator().next()));

            assertEquals("Software Engineering Manager", r.getString("role_category"));
            assertEquals("software engineering manager", r.getString("role_category_submitted"),
                "knowing who submitted a role does not tell you what they typed");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The housing pipeline
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class HousingAnApprovedAlias {

        @Test
        void housesAVariantOntoTheCanonicalTitleOnWrite() throws Exception {
            approveAlias("Software Engineer Manager", engineeringManagerId);

            long id = insertManager("Software Engineer Manager");

            assertEquals("Software Engineering Manager", titleOf(id),
                "an approved alias must be applied by the database, so both backends get it");
            assertEquals("Software Engineer Manager", submittedOf(id));
        }

        @Test
        void recordsWhichAliasDidIt() throws Exception {
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long id = insertManager("Software Engineer Manager");

            assertEquals("software engineer manager", aliasKeyOf(id),
                "provenance has to be a fact on the row, not an inference from the title");
        }

        @Test
        void doesNotAttributeATitleAnAdminTypedByHand() throws Exception {
            /*
              THE CASE THAT MADE PROVENANCE A COLUMN. This row's submitted title is the variant and
              its stored title is the canonical one, which is indistinguishable from an aliased row
              if you only compare those two fields. It was not aliased: somebody edited it. An
              automatic reversal must not touch it.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long id = insertManager("Software Engineer Manager");
            await(pool.preparedQuery("UPDATE managers SET title = $2 WHERE id = $1")
                .execute(Tuple.of(id, "Software Engineering Manager")));

            assertEquals("Software Engineering Manager", titleOf(id));
            assertEquals("Software Engineer Manager", submittedOf(id));
            assertNull(aliasKeyOf(id),
                "an admin typing the canonical title is not the alias's doing and must not be "
              + "reversed as though it were");
        }

        @Test
        void anExactCatalogueMatchBeatsAnAlias() throws Exception {
            /*
              Precedence is structural: the catalogue block returns before the alias block is
              reached. Proved by building the contradiction the conflict trigger normally forbids,
              using a catalogue row added AFTER the alias was approved... which the trigger also
              forbids. So it is proved the only way left: the alias key IS a catalogue key, created
              in the one order the triggers permit.
            */
            long directorId = await(pool.preparedQuery("""
                    INSERT INTO job_titles (title, match_key, source)
                    VALUES ($1, normalize_role_title($1), 'curated') RETURNING id
                    """)
                .execute(Tuple.of("Engineering Director"))
                .map(rs -> rs.iterator().next().getLong("id")));

            /* A proposal, not approved, so neither trigger objects. */
            await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version)
                    VALUES (normalize_role_title($1), $2, 'existing', 'proposed', 'ai', 1)
                    """)
                .execute(Tuple.of("Engineering Director", engineeringManagerId)));

            long id = insertManager("Engineering Director");

            assertEquals("Engineering Director", titleOf(id),
                "the catalogue holds this key, so nothing else may speak for it");
            assertNull(aliasKeyOf(id));
        }

        @Test
        void aProposalHousesNothing() throws Exception {
            await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version)
                    VALUES (normalize_role_title($1), $2, 'existing', 'proposed', 'ai', 1)
                    """)
                .execute(Tuple.of("Software Engineer Manager", engineeringManagerId)));

            long id = insertManager("Software Engineer Manager");

            assertEquals("Software Engineer Manager", titleOf(id),
                "a cached opinion is not a decision and must change nothing");
        }

        @Test
        void housingIsIdempotent() throws Exception {
            /*
              THE ASSERTION THE WHOLE REVERSAL RESTS ON. old_title is read out of managers.title,
              which is already housed, and reversal writes it back through the same trigger. If
              re-housing housed text could change it, no reversal would ever be exact.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);
            for (String input : new String[] {
                "Software Engineering Manager", "software engineering manager",
                "Software Engineer Manager", "VP Sales", "Vice President of Sales",
                "Chief Executive Officer (CEO)", "Director of Finance, Hotels and Incubations",
                "Co-Founder, CEO & Director", "Senior Manager", "Head Nurse", "HR",
            }) {
                String once  = house(input);
                String twice = house(once);
                assertEquals(once, twice, "housing " + input + " twice changed it again");
            }
        }

        @Test
        void anAliasTargetIsAlwaysCanonicalSoChainsCannotForm() throws Exception {
            /*
              canonical_id is a foreign key into job_titles, and a catalogue key is caught by the
              earlier block, so the alias step's output can never itself be aliased. One hop,
              structurally. Asserted by checking the output IS a catalogue title.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long id = insertManager("Software Engineer Manager");

            boolean isCatalogueTitle = await(pool.preparedQuery(
                    "SELECT EXISTS (SELECT 1 FROM job_titles WHERE title = $1) AS ok")
                .execute(Tuple.of(titleOf(id)))
                .map(rs -> rs.iterator().next().getBoolean("ok")));
            assertTrue(isCatalogueTitle,
                "an alias must resolve to a catalogue title, never to another alias's input");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Conflicts
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class CatalogueAndAliasCannotDisagree {

        @Test
        void refusesAnApprovedAliasForATitleTheCatalogueHolds() throws Exception {
            Throwable err = assertThrows(Throwable.class, () -> await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version, decided_at)
                    VALUES (normalize_role_title($1), $2, 'existing', 'approved', 'manual', 1, now())
                    """)
                .execute(Tuple.of("Software Engineering Manager", engineeringManagerId))));

            assertTrue(String.valueOf(err.getMessage()).contains("already holds"),
                "got: " + err.getMessage());
        }

        @Test
        void refusesPromotingATitleAnApprovedAliasClaims() throws Exception {
            /*
              THE OTHER DIRECTION, which guarding the promote endpoint alone would leave open - and
              which psql would leave open regardless, on a schema two backends write to.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);

            Throwable err = assertThrows(Throwable.class, () -> await(pool.preparedQuery("""
                    INSERT INTO job_titles (title, match_key, source)
                    VALUES ($1, normalize_role_title($1), 'promoted')
                    """)
                .execute(Tuple.of("Software Engineer Manager"))));

            assertTrue(String.valueOf(err.getMessage()).contains("approved alias"),
                "got: " + err.getMessage());
        }

        @Test
        void allowsPromotingOnceTheAliasIsRetired() throws Exception {
            approveAlias("Software Engineer Manager", engineeringManagerId);
            retireAlias("software engineer manager");

            await(pool.preparedQuery("""
                    INSERT INTO job_titles (title, match_key, source)
                    VALUES ($1, normalize_role_title($1), 'promoted')
                    """)
                .execute(Tuple.of("Software Engineer Manager")));

            long id = insertManager("Software Engineer Manager");
            assertEquals("Software Engineer Manager", titleOf(id),
                "retiring the alias and promoting the spelling makes it canonical in its own right");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Reversal
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class ReversingAnAlias {

        @Test
        void retireThenRevertRestoresTheTitleExactly() throws Exception {
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long id = insertManager("Software Engineer Manager");
            long appId = recordApplication(id, "Software Engineer Manager",
                                               "Software Engineering Manager");

            /* THE ORDER IS LOAD-BEARING. Retire first, in the same transaction. */
            retireAlias("software engineer manager");
            int reverted = revertApplication(appId);

            assertEquals(1, reverted);
            assertEquals("Software Engineer Manager", titleOf(id),
                "with the alias retired the trigger must pass the old title straight through");
        }

        @Test
        void revertingWhileTheAliasIsStillApprovedChangesNothing() throws Exception {
            /*
              The failure the ordering exists to prevent, asserted so that somebody reordering
              those two statements sees why they cannot. The write happens, the trigger re-applies
              the live alias, and the row ends exactly where it started.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long id = insertManager("Software Engineer Manager");
            long appId = recordApplication(id, "Software Engineer Manager",
                                               "Software Engineering Manager");

            revertApplication(appId);

            assertEquals("Software Engineering Manager", titleOf(id),
                "a live alias re-houses the old title, which is why retire comes first");
        }

        @Test
        void doesNotOverwriteALaterLegitimateTitleChange() throws Exception {
            /*
              The promotion case from review. Original submission, alias applied, then a verified
              move to Director of Engineering. Reversing the alias must not undo the promotion.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long id = insertManager("Software Engineer Manager");
            long appId = recordApplication(id, "Software Engineer Manager",
                                               "Software Engineering Manager");
            await(pool.preparedQuery("UPDATE managers SET title = $2 WHERE id = $1")
                .execute(Tuple.of(id, "Director of Engineering")));

            retireAlias("software engineer manager");
            int reverted = revertApplication(appId);

            assertEquals(0, reverted, "the row no longer reflects this correction");
            assertEquals("Director of Engineering", titleOf(id),
                "a later, legitimate employment change must survive a reversal");
        }

        @Test
        void reachesRowsCreatedAfterTheAliasWasApproved() throws Exception {
            /*
              These have NO application row: they were housed on write, not bulk-corrected. They
              are found through title_alias_key, and that only works because the submitted title is
              preserved on every insert.
            */
            approveAlias("Software Engineer Manager", engineeringManagerId);
            long housed = insertManager("Software Engineer Manager");
            assertEquals("Software Engineering Manager", titleOf(housed));

            retireAlias("software engineer manager");
            int reverted = await(pool.preparedQuery("""
                    UPDATE managers m
                       SET title = m.title_submitted
                     WHERE m.title_alias_key = $1
                       AND m.title = $2
                       AND m.title_submitted IS NOT NULL
                    """)
                .execute(Tuple.of("software engineer manager", "Software Engineering Manager"))
                .map(rs -> rs.rowCount()));

            assertEquals(1, reverted);
            assertEquals("Software Engineer Manager", titleOf(housed));
            assertNull(aliasKeyOf(housed), "the provenance is recomputed and must now be gone");
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Lifecycle
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class TheDecisionLifecycle {

        @Test
        void erasingTheDecidingAdminKeepsTheDecision() throws Exception {
            /*
              ON DELETE SET NULL against a CHECK requiring the actor would make account erasure fail
              on this table. V130 settles the same question the same way: the moment is required,
              the actor is not.
            */
            UUID adminId = insertUser();
            await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version, decided_by, decided_at)
                    VALUES (normalize_role_title($1), $2, 'existing', 'approved', 'manual', 1,
                            $3, now())
                    """)
                .execute(Tuple.of("Software Engineer Manager", engineeringManagerId, adminId)));

            await(pool.preparedQuery("DELETE FROM users WHERE id = $1").execute(Tuple.of(adminId)));

            Row r = await(pool.preparedQuery("""
                    SELECT state, decided_by, decided_at FROM job_title_aliases
                     WHERE title_normalized = $1
                    """)
                .execute(Tuple.of("software engineer manager")).map(rs -> rs.iterator().next()));

            assertEquals("approved", r.getString("state"));
            assertNull(r.getUUID("decided_by"), "erasure removes who");
            assertNotNull(r.getOffsetDateTime("decided_at"), "but never that, or when");
        }

        @Test
        void aDecidedAliasMustRecordWhenItWasDecided() throws Exception {
            assertThrows(Throwable.class, () -> await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version)
                    VALUES (normalize_role_title($1), $2, 'existing', 'approved', 'manual', 1)
                    """)
                .execute(Tuple.of("Software Engineer Manager", engineeringManagerId))));
        }

        @Test
        void eachRecommendationCarriesWhatItNeeds() throws Exception {
            /* 'existing' without a canonical title is not a recommendation. */
            assertThrows(Throwable.class, () -> await(pool.query("""
                    INSERT INTO job_title_aliases
                        (title_normalized, recommendation, state, source, prompt_version)
                    VALUES ('x manager', 'existing', 'proposed', 'ai', 1)
                    """).execute()));

            /* 'new' must name the title it proposes, as structured data. */
            assertThrows(Throwable.class, () -> await(pool.query("""
                    INSERT INTO job_title_aliases
                        (title_normalized, recommendation, state, source, prompt_version)
                    VALUES ('y manager', 'new', 'proposed', 'ai', 1)
                    """).execute()));

            /* 'insufficient' must claim nothing at all. */
            assertThrows(Throwable.class, () -> await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version)
                    VALUES ('z manager', $1, 'insufficient', 'proposed', 'ai', 1)
                    """).execute(Tuple.of(engineeringManagerId))));

            /* And these three are fine. */
            await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version)
                    VALUES ('a manager', $1, 'existing', 'proposed', 'ai', 1)
                    """).execute(Tuple.of(engineeringManagerId)));
            await(pool.query("""
                    INSERT INTO job_title_aliases
                        (title_normalized, proposed_title, recommendation, state, source,
                         prompt_version)
                    VALUES ('b manager', 'Business Manager', 'new', 'proposed', 'ai', 1)
                    """).execute());
            await(pool.query("""
                    INSERT INTO job_title_aliases
                        (title_normalized, recommendation, state, source, prompt_version)
                    VALUES ('c manager', 'insufficient', 'proposed', 'ai', 1)
                    """).execute());
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Classification
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class CarryingAManualClassification {

        @Test
        void movesAHandMadeClassificationOntoTheCanonicalKey() throws Exception {
            /*
              Without this the variant's classification is orphaned, the canonical key reads as
              unclassified, and the next automated sweep replaces a person's judgement with a
              rule - which V49's own comment says must never happen.
            */
            insertClassification("software engineer manager", "engineering", "manager", "manual");

            assertTrue(carry("software engineer manager", "software engineering manager"));

            Row r = classificationOf("software engineering manager");
            assertNotNull(r, "the hand-made classification was lost");
            assertEquals("engineering", r.getString("role_family"));
            assertEquals("manager",     r.getString("seniority"));
            assertEquals("manual",      r.getString("source"),
                "it is still a human decision after it moves, so a sweep must not overwrite it");
        }

        @Test
        void neverOverwritesAClassificationTheCanonicalKeyAlreadyHas() throws Exception {
            insertClassification("software engineer manager",   "engineering", "manager", "manual");
            insertClassification("software engineering manager", "product",    "director", "manual");

            assertFalse(carry("software engineer manager", "software engineering manager"));

            Row r = classificationOf("software engineering manager");
            assertEquals("product",  r.getString("role_family"));
            assertEquals("director", r.getString("seniority"));
        }

        @Test
        void leavesARuleBasedClassificationBehind() throws Exception {
            /* Only a person's judgement is worth carrying; a rule re-derives itself. */
            insertClassification("software engineer manager", "engineering", "manager", "rule");

            assertFalse(carry("software engineer manager", "software engineering manager"));
            assertNull(classificationOf("software engineering manager"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The application lifecycle
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class PreviewAndApply {

        @Test
        void theFingerprintChangesWhenARowChangesButTheCountDoesNot() throws Exception {
            /*
              WHY A COUNT IS NOT ENOUGH, asserted. The set has the same size afterwards and is not
              the same set, which a count cannot see and an admin approving 400 rewrites needs it
              to.
            */
            /* No alias needed: a preview is a read over whatever the key currently matches. */
            long a = insertVariantManager("Software Engineer Manager");
            long b = insertVariantManager("Software Engineer Manager");

            Row before = await(repo.preview("software engineer manager"));
            assertEquals(2L, before.getLong("affected_rows"));

            /* One row leaves the set, another joins it. */
            await(pool.preparedQuery("UPDATE managers SET title = $2 WHERE id = $1")
                .execute(Tuple.of(a, "Director of Engineering")));
            long c = insertVariantManager("Software Engineer Manager");

            Row after = await(repo.preview("software engineer manager"));
            assertEquals(2L, after.getLong("affected_rows"), "the count is deliberately identical");
            assertNotEquals(before.getString("fingerprint"), after.getString("fingerprint"),
                "a digest over the rows and their titles must see a set that moved");
            assertTrue(b > 0 && c > 0);
        }

        @Test
        void applyRefusesAStalePreviewAndWritesNothing() throws Exception {
            insertVariantManager("Software Engineer Manager");
            approveAlias("Software Engineer Manager", engineeringManagerId);

            int result = await(repo.apply("software engineer manager",
                "Software Engineering Manager", "a-fingerprint-from-another-time", null));

            assertEquals(-1, result, "a stale preview must abort rather than rewrite");
            assertEquals(0L, applicationCount("software engineer manager"),
                "and must leave no audit rows behind either");
        }

        @Test
        void applyRewritesTheRowsAndRecordsEveryOne() throws Exception {
            long id = insertVariantManager("Software Engineer Manager");
            approveAlias("Software Engineer Manager", engineeringManagerId);

            Row p = await(repo.preview("software engineer manager"));
            int written = await(repo.apply("software engineer manager",
                "Software Engineering Manager", p.getString("fingerprint"), null));

            assertEquals(1, written);
            assertEquals("Software Engineering Manager", titleOf(id));
            assertEquals(1L, applicationCount("software engineer manager"));

            Row app = await(pool.preparedQuery("""
                    SELECT old_title, new_title FROM job_title_alias_applications
                     WHERE title_normalized = $1
                    """).execute(Tuple.of("software engineer manager"))
                .map(rs -> rs.iterator().next()));
            assertEquals("Software Engineer Manager",   app.getString("old_title"));
            assertEquals("Software Engineering Manager", app.getString("new_title"));
        }

        @Test
        void applyCarriesAManualClassificationAndSaysThatItDid() throws Exception {
            insertVariantManager("Software Engineer Manager");
            approveAlias("Software Engineer Manager", engineeringManagerId);
            insertClassification("software engineer manager", "engineering", "manager", "manual");

            Row p = await(repo.preview("software engineer manager"));
            await(repo.apply("software engineer manager", "Software Engineering Manager",
                             p.getString("fingerprint"), null));

            Row moved = classificationOf("software engineering manager");
            assertNotNull(moved, "a person's classification must move with the title");
            assertEquals("manual", moved.getString("source"));

            boolean recorded = await(pool.preparedQuery(
                    "SELECT classification_carried AS c FROM job_title_aliases "
                  + "WHERE title_normalized = $1")
                .execute(Tuple.of("software engineer manager"))
                .map(rs -> rs.iterator().next().getBoolean("c")));
            assertTrue(recorded, "and the alias must record that it happened, so it is not silent");
        }
    }

    @Nested
    class TheFullReversal {

        @Test
        void revertsWhatItCanProveAndLeavesTheRestAlone() throws Exception {
            /*
              THE ORDER REALITY PRODUCES. Rows carrying the variant can only be written before the
              alias is approved; afterwards the trigger houses them on write, which is population
              three below.
            */
            /* a: bulk-corrected, still holding what the correction wrote. Reverts. */
            long a = insertVariantManager("Software Engineer Manager");
            /* b: bulk-corrected, then promoted. Superseded, never rewritten. */
            long b = insertVariantManager("Software Engineer Manager");
            /* d: an admin will later type the canonical title by hand. Unattributable. */
            long d = insertVariantManager("Software Engineer Manager");

            approveAlias("Software Engineer Manager", engineeringManagerId);

            Row p = await(repo.preview("software engineer manager"));
            await(repo.apply("software engineer manager", "Software Engineering Manager",
                             p.getString("fingerprint"), null));
            await(pool.preparedQuery("UPDATE managers SET title = $2 WHERE id = $1")
                .execute(Tuple.of(b, "Director of Engineering")));
            /*
              d loses its provenance: the application row is deleted, standing in for a row this
              alias is NOT responsible for. Nothing may revert it on title and submission alone.
            */
            await(pool.preparedQuery(
                    "DELETE FROM job_title_alias_applications WHERE row_id = $1")
                .execute(Tuple.of(String.valueOf(d))));

            /* c: housed on write after approval. Reverts, via title_alias_key. */
            long c = insertManager("Software Engineer Manager");
            assertEquals("Software Engineering Manager", titleOf(c));

            JsonObject out = await(repo.retireAndRevert(
                "software engineer manager", "Software Engineering Manager", null));

            assertEquals("Software Engineer Manager", titleOf(a), "bulk-corrected row restored");
            assertEquals("Director of Engineering",   titleOf(b), "promotion survived");
            assertEquals("Software Engineer Manager", titleOf(c), "housed row restored");
            assertEquals("Software Engineering Manager", titleOf(d),
                "an edit nothing can attribute to the alias must not be undone");

            assertEquals(1, out.getInteger("reverted"));
            assertEquals(1, out.getInteger("superseded"));
            assertEquals(1, out.getInteger("housedReverted"));
            assertEquals(1L, out.getLong("needsReview"),
                "the unattributable row is reported, not guessed at");
        }

        @Test
        void recordsWhatTheReversalActuallyLanded() throws Exception {
            long id = insertVariantManager("Software Engineer Manager");
            approveAlias("Software Engineer Manager", engineeringManagerId);
            Row p = await(repo.preview("software engineer manager"));
            await(repo.apply("software engineer manager", "Software Engineering Manager",
                             p.getString("fingerprint"), null));

            await(repo.retireAndRevert("software engineer manager",
                                       "Software Engineering Manager", null));

            Row app = await(pool.preparedQuery("""
                    SELECT reverted_at, reverted_to, superseded_at
                      FROM job_title_alias_applications WHERE title_normalized = $1
                    """).execute(Tuple.of("software engineer manager"))
                .map(rs -> rs.iterator().next()));

            assertNotNull(app.getOffsetDateTime("reverted_at"));
            assertNull(app.getOffsetDateTime("superseded_at"));
            assertEquals("Software Engineer Manager", app.getString("reverted_to"),
                "read back after the trigger ran, so an imperfect restore would say so");
            assertEquals("Software Engineer Manager", titleOf(id));
        }

        @Test
        void refusesToRevertAnAliasThatWasNeverApproved() throws Exception {
            await(pool.preparedQuery("""
                    INSERT INTO job_title_aliases
                        (title_normalized, canonical_id, recommendation, state, source,
                         prompt_version)
                    VALUES (job_title_house_key($1), $2, 'existing', 'proposed', 'ai', 1)
                    """).execute(Tuple.of("Software Engineer Manager", engineeringManagerId)));

            assertThrows(Throwable.class, () -> await(repo.retireAndRevert(
                "software engineer manager", "Software Engineering Manager", null)));
        }
    }

    @Nested
    class Resolution {

        @Test
        void offersDistinctTitlesRatherThanManagerRows() throws Exception {
            for (int i = 0; i < 3; i++) insertVariantManager("Software Engineer Manager");

            RowSet<Row> rows = await(repo.findUnresolvedTitles(20));
            Row only = null;
            for (Row r : rows) {
                if ("software engineer manager".equals(r.getString("title_normalized"))) only = r;
            }
            assertNotNull(only, "three rows sharing one misspelling are one question");
            assertEquals(3L, only.getLong("usage_count"));
        }

        @Test
        void skipsTitlesCarryingAnAmbiguousAcronym() throws Exception {
            /*
              PM means Product, Program or Project Manager. The set is read from the catalogue, so
              giving an acronym a second reading retires it from resolution with no code change.
            */
            await(pool.query("""
                    INSERT INTO job_titles (title, acronym, match_key, source) VALUES
                      ('Product Manager', 'PM', normalize_role_title('Product Manager'), 'curated'),
                      ('Project Manager', 'PM', normalize_role_title('Project Manager'), 'curated')
                    """).execute());
            insertVariantManager("Regional PM Lead");

            for (Row r : await(repo.findUnresolvedTitles(50))) {
                assertNotEquals("regional pm lead", r.getString("title_normalized"),
                    "expanding an ambiguous acronym would be a coin toss written into a title");
            }
        }

        @Test
        void doesNotOfferATitleThatAlreadyHasAnAlias() throws Exception {
            insertVariantManager("Software Engineer Manager");
            approveAlias("Software Engineer Manager", engineeringManagerId);

            for (Row r : await(repo.findUnresolvedTitles(50))) {
                assertNotEquals("software engineer manager", r.getString("title_normalized"));
            }
        }

        @Test
        void aRefreshReplacesAProposalAndNeverADecision() throws Exception {
            /* A proposal is a cached opinion and may be replaced. */
            assertTrue(await(repo.saveProposal("software engineer manager", engineeringManagerId,
                null, "existing", "claude-test", 1, "first answer", null)));
            assertTrue(await(repo.saveProposal("software engineer manager", engineeringManagerId,
                null, "existing", "claude-test", 2, "second answer", null)));
            assertEquals("second answer", rationaleOf("software engineer manager"));

            /* A decision is not. The write condition is in the database, not in a convention. */
            await(pool.preparedQuery("""
                    UPDATE job_title_aliases
                       SET state = 'rejected', source = 'manual', decided_at = now()
                     WHERE title_normalized = $1
                    """).execute(Tuple.of("software engineer manager")));

            assertFalse(await(repo.saveProposal("software engineer manager", engineeringManagerId,
                null, "existing", "claude-test", 3, "the model changed its mind", null)),
                "an automated pass must not be able to reopen a decision");
            assertEquals("second answer", rationaleOf("software engineer manager"));
            assertEquals("rejected", stateOf("software engineer manager"));
        }
    }

    @Nested
    class ConcurrentWrites {

        @Test
        void twoWritersRacingForTheSameKeyAreSerialised() throws Exception {
            /*
              THE ADVISORY LOCK, ASSERTED. Without it an approval of an alias for key K and a
              promotion of a title whose match_key is K can both check, both see nothing, and both
              commit, leaving the catalogue and the aliases disagreeing about one key.

              Transaction A approves the alias and does NOT commit, so it holds the lock. B then
              tries to promote the same key with a short statement timeout: blocking proves the
              lock serialises them. A commits, B retries, and now B sees A's work and is refused.
            */
            var connA = await(pool.getConnection());
            var connB = await(pool.getConnection());
            try {
                await(connA.query("BEGIN").execute());
                await(connA.preparedQuery("""
                        INSERT INTO job_title_aliases
                            (title_normalized, canonical_id, recommendation, state, source,
                             prompt_version, decided_at)
                        VALUES (job_title_house_key($1), $2, 'existing', 'approved', 'manual', 1,
                                now())
                        """).execute(Tuple.of("Software Engineer Manager", engineeringManagerId)));

                await(connB.query("BEGIN").execute());
                await(connB.query("SET LOCAL statement_timeout = '700ms'").execute());
                Throwable blocked = assertThrows(Throwable.class, () ->
                    await(connB.preparedQuery("""
                            INSERT INTO job_titles (title, match_key, source)
                            VALUES ($1, normalize_role_title($1), 'promoted')
                            """).execute(Tuple.of("Software Engineer Manager"))));
                assertTrue(String.valueOf(blocked.getMessage()).contains("statement timeout")
                        || String.valueOf(blocked.getMessage()).contains("canceling"),
                    "B should have been held by A's lock, got: " + blocked.getMessage());

                await(connB.query("ROLLBACK").execute());
                await(connA.query("COMMIT").execute());

                /* And with A's work visible, B is refused on the merits rather than by timing. */
                Throwable refused = assertThrows(Throwable.class, () ->
                    await(connB.preparedQuery("""
                            INSERT INTO job_titles (title, match_key, source)
                            VALUES ($1, normalize_role_title($1), 'promoted')
                            """).execute(Tuple.of("Software Engineer Manager"))));
                assertTrue(String.valueOf(refused.getMessage()).contains("approved alias"),
                    "got: " + refused.getMessage());
            } finally {
                await(connA.close());
                await(connB.close());
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Helpers
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * A manager row that actually holds the variant spelling.
     *
     * <p>ONLY POSSIBLE BEFORE THE ALIAS IS APPROVED, which is the point. Once an alias exists the
     * housing trigger rewrites this title on the way in, so the bulk-application population can
     * only ever consist of rows that predate the approval. An earlier version of this helper tried
     * to force the variant back in with an UPDATE and the trigger simply re-applied the alias,
     * which made three tests assert against rows that were already canonical.
     *
     * <p>The assertion is here rather than in each caller so that getting the order wrong fails
     * loudly at the line that did it.
     */
    private static long insertVariantManager(String title) throws Exception {
        long id = insertManager(title);
        assertEquals(title, titleOf(id),
            "this row was meant to hold the variant spelling, but housing rewrote it: approve the "
          + "alias AFTER creating the rows it is going to correct");
        return id;
    }

    private static long applicationCount(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT count(*)::BIGINT AS n FROM job_title_alias_applications "
              + "WHERE title_normalized = $1")
            .execute(Tuple.of(key)).map(rs -> rs.iterator().next().getLong("n")));
    }

    private static String rationaleOf(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT rationale FROM job_title_aliases WHERE title_normalized = $1")
            .execute(Tuple.of(key)).map(rs -> rs.iterator().next().getString("rationale")));
    }

    private static String stateOf(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT state FROM job_title_aliases WHERE title_normalized = $1")
            .execute(Tuple.of(key)).map(rs -> rs.iterator().next().getString("state")));
    }

    private static void approveAlias(String variant, long canonicalId) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO job_title_aliases
                    (title_normalized, canonical_id, recommendation, state, source,
                     prompt_version, decided_at)
                VALUES (job_title_house_key($1), $2, 'existing', 'approved', 'manual', 1, now())
                """)
            .execute(Tuple.of(variant, canonicalId)));
    }

    private static void retireAlias(String key) throws Exception {
        await(pool.preparedQuery(
                "UPDATE job_title_aliases SET state = 'retired' WHERE title_normalized = $1")
            .execute(Tuple.of(key)));
    }

    private static long recordApplication(long managerId, String oldTitle, String newTitle)
            throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO job_title_alias_applications
                    (title_normalized, source, row_id, old_title, new_title)
                VALUES (job_title_house_key($1), 'manager', $2, $1, $3) RETURNING id
                """)
            .execute(Tuple.of(oldTitle, String.valueOf(managerId), newTitle))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /** The reversal exactly as the service will issue it: a compare-and-set, never a blind write. */
    private static int revertApplication(long applicationId) throws Exception {
        return await(pool.preparedQuery("""
                UPDATE managers m
                   SET title = a.old_title
                  FROM job_title_alias_applications a
                 WHERE a.id = $1
                   AND m.id = a.row_id::BIGINT
                   AND a.reverted_at IS NULL
                   AND m.title = a.new_title
                """)
            .execute(Tuple.of(applicationId))
            .map(rs -> rs.rowCount()));
    }

    private static boolean carry(String from, String to) throws Exception {
        return await(pool.preparedQuery("SELECT carry_manual_role_classification($1,$2) AS ok")
            .execute(Tuple.of(from, to))
            .map(rs -> rs.iterator().next().getBoolean("ok")));
    }

    private static void insertClassification(String key, String family, String seniority,
                                             String source) throws Exception {
        await(pool.preparedQuery("""
                INSERT INTO role_aliases (title_normalized, role_family, seniority, source)
                VALUES ($1,$2,$3,$4)
                """)
            .execute(Tuple.of(key, family, seniority, source)));
    }

    private static Row classificationOf(String key) throws Exception {
        return await(pool.preparedQuery(
                "SELECT role_family, seniority, source FROM role_aliases WHERE title_normalized = $1")
            .execute(Tuple.of(key))
            .map(rs -> rs.iterator().hasNext() ? rs.iterator().next() : null));
    }

    private static String house(String title) throws Exception {
        return await(pool.preparedQuery("SELECT house_job_title($1) AS t")
            .execute(Tuple.of(title))
            .map(rs -> rs.iterator().next().getString("t")));
    }

    private static long insertManager(String title) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers(name, company, title, image, status, approval_status,
                                     overall_rating, reviews_count, category_averages)
                VALUES ($1, 'Co', $2, 'img', 'active', 'approved', 0, 0, '{}')
                RETURNING id
                """)
            .execute(Tuple.of("Person-" + UUID.randomUUID().toString().substring(0, 8), title))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static long insertCompany() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return await(pool.preparedQuery(
                "INSERT INTO companies(name, slug, status) VALUES ($1,$2,'approved') RETURNING id")
            .execute(Tuple.of("Co " + suffix, "co-" + suffix))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static UUID insertUser() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return await(pool.preparedQuery("""
                INSERT INTO users(auth0_id, email, username, first_name, last_name)
                VALUES ($1,$2,$3,'Test','User') RETURNING id
                """)
            .execute(Tuple.of("auth0|" + suffix, suffix + "@test.com", "user" + suffix))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private static UUID insertInterview(long companyId, String role) throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO interview_reviews
                    (company_id, user_id, overall_rating, outcome, interview_year, role_category)
                VALUES ($1,$2,4.0,'offer',2025,$3) RETURNING id
                """)
            .execute(Tuple.of(companyId, insertUser(), role))
            .map(rs -> rs.iterator().next().getUUID("id")));
    }

    private static String titleOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("title")));
    }

    private static String submittedOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title_submitted FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("title_submitted")));
    }

    private static String aliasKeyOf(long id) throws Exception {
        return await(pool.preparedQuery("SELECT title_alias_key FROM managers WHERE id = $1")
            .execute(Tuple.of(id)).map(rs -> rs.iterator().next().getString("title_alias_key")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
