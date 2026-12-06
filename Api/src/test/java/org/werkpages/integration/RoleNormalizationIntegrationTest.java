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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.werkpages.repository.RoleAliasRepository;
import org.werkpages.service.RoleService;
import org.werkpages.service.ServiceException;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Role normalization end to end: the database trigger, the rule pass, and the review surface.
 *
 * <p>The string half is tested against the real {@code normalize_role_title()} rather than a Java
 * copy, because the database is the only implementation — managers are written from five code
 * paths across two applications, and a trigger is the one place that catches all of them.
 */
@Testcontainers
class RoleNormalizationIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
        .withDatabaseName("werkpages_test")
        .withUsername("test")
        .withPassword("test");

    static Pool pool;
    static RoleService service;
    static RoleAliasRepository roleAliasRepo;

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

        roleAliasRepo = new RoleAliasRepository(pool);
        service = new RoleService(roleAliasRepo);
    }

    @BeforeEach
    void cleanDb() throws Exception {
        await(pool.query("TRUNCATE role_aliases").execute());
        await(pool.query("TRUNCATE managers, users, companies CASCADE").execute());
        /*
          THE CATALOGUE IS A FIXTURE HERE, NOT A GIVEN.

          V116 ships 405 curated titles, so without this every suggestion test in this class would
          see catalogue rows alongside the ones it inserted, and the assertions on exact result
          counts would fail for a reason that has nothing to do with what they test. Emptying it
          keeps those tests measuring what they were written to measure, and the catalogue tests
          below insert exactly the rows they need.
        */
        await(pool.query("TRUNCATE job_titles").execute());
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        pool.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The normalizing function
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void collapsesTheSpellingsOfOneJobOntoOneString() throws Exception {
        // The whole point of the feature: these are one job typed six ways.
        String expected = normalize("Senior Manager");
        assertEquals("senior manager", expected);
        for (String variant : new String[] {
            "Sr. Manager", "sr manager", "SR MANAGER", "Snr. Mgr", "  Senior   Manager  ", "Sr/Manager",
        }) {
            assertEquals(expected, normalize(variant), variant + " should normalize like Senior Manager");
        }
    }

    @Test
    void expandsAbbreviationsOnWordBoundariesOnly() throws Exception {
        assertEquals("senior engineering manager", normalize("Sr. Eng. Mgr"));
        assertEquals("director of operations",     normalize("Dir. of Ops"));
        assertEquals("vice president of human resources", normalize("VP of HR"));
        assertEquals("chief technology officer",   normalize("CTO"));
        // "sr" inside a word must not become "senior".
        assertEquals("disregard",  normalize("disregard"));
        assertEquals("management", normalize("management"));
    }

    @Test
    void leavesPmAloneBecauseItIsAmbiguous() throws Exception {
        // PM means Product Manager to some people and Project Manager to others. Expanding it
        // either way would silently merge two different populations of managers.
        assertEquals("pm", normalize("PM"));
        assertEquals("senior pm", normalize("Sr. PM"));
    }

    @Test
    void stripsPunctuationAndFoldsCase() throws Exception {
        assertEquals("head of engineering", normalize("Head of Engineering"));
        assertEquals("manager engineering", normalize("Manager (Engineering)"));
        assertEquals("engineering manager", normalize("Engineering — Manager"));
        assertEquals("engineering manager", normalize("engineering/manager"));
    }

    @Test
    void returnsNullForNothingUsable() throws Exception {
        assertNull(normalize(null));
        assertNull(normalize(""));
        assertNull(normalize("   "));
        assertNull(normalize("!!!"), "punctuation alone carries no title");
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The trigger
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void insertingAManagerNormalizesItsTitleWithoutApplicationCode() throws Exception {
        long id = insertManager("Ada L", "Sr. Eng. Mgr", "approved", null);
        assertEquals("senior engineering manager", titleNormalizedOf(id),
            "five insert paths across two apps — only the database catches all of them");
    }

    @Test
    void changingATitleRenormalizesIt() throws Exception {
        long id = insertManager("Grace H", "Sr. Manager", "approved", null);
        assertEquals("senior manager", titleNormalizedOf(id));

        await(pool.preparedQuery("UPDATE managers SET title = $1 WHERE id = $2")
            .execute(Tuple.of("Director of Engineering", id)));

        assertEquals("director of engineering", titleNormalizedOf(id),
            "an edited title must not keep the old normalization");
    }

    @Test
    void changingSomethingOtherThanTheTitleLeavesItAlone() throws Exception {
        long id = insertManager("Alan T", "Sr. Manager", "approved", null);
        await(pool.preparedQuery("UPDATE managers SET company = 'Elsewhere' WHERE id = $1")
            .execute(Tuple.of(id)));
        assertEquals("senior manager", titleNormalizedOf(id));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The rule pass
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void classifiesEveryDistinctTitleOnce() throws Exception {
        insertManager("A", "Sr. Eng. Mgr", "approved", null);
        insertManager("B", "Senior Engineering Manager", "approved", null);
        insertManager("C", "Director of Sales", "approved", null);

        JsonObject result = await(service.classifyPending());

        assertEquals(2, result.getInteger("classified"),
            "two distinct normalized titles behind three managers");
        assertEquals(0, result.getInteger("remaining"));

        Row engineering = alias("senior engineering manager");
        assertEquals("engineering", engineering.getString("role_family"));
        assertEquals("senior_manager", engineering.getString("seniority"));
        assertEquals("rule", engineering.getString("source"));

        Row sales = alias("director of sales");
        assertEquals("sales", sales.getString("role_family"));
        assertEquals("director", sales.getString("seniority"));
    }

    @Test
    void recordsTitlesItCannotReadRatherThanSkippingThem() throws Exception {
        insertManager("A", "Wizard of Light Bulb Moments", "approved", null);

        JsonObject result = await(service.classifyPending());

        assertEquals(1, result.getInteger("classified"));
        assertEquals(1, result.getInteger("unreadable"));

        Row row = alias("wizard of light bulb moments");
        assertNull(row.getString("role_family"));
        assertNull(row.getString("seniority"));
        assertEquals("rule", row.getString("source"),
            "recorded so the next pass does not re-examine it, and so an AI pass has a work list");
    }

    @Test
    void isIdempotent() throws Exception {
        insertManager("A", "Engineering Manager", "approved", null);
        assertEquals(1, await(service.classifyPending()).getInteger("classified"));
        assertEquals(0, await(service.classifyPending()).getInteger("classified"),
            "a second pass has nothing left to do");
    }

    @Test
    void ignoresSeedAndNonPublicManagers() throws Exception {
        insertManager("Seeded", "Seeded Title", "approved", "seed_1");
        insertManager("Pending", "Pending Title", "pending_approval", null);
        insertManager("Real", "Engineering Manager", "approved", null);

        assertEquals(1, await(service.classifyPending()).getInteger("classified"),
            "effort goes to titles that visible managers actually hold");
        assertTrue(aliasOptional("seeded title").isEmpty());
        assertTrue(aliasOptional("pending title").isEmpty());
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Suggestions — the half that stops new spellings being created
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void suggestsTheSpellingOtherPeopleActuallyUsed() throws Exception {
        insertManager("A", "Senior Engineering Manager", "approved", null);
        insertManager("B", "Senior Engineering Manager", "approved", null);
        insertManager("C", "Sr. Engineering Manager", "approved", null);

        JsonArray results = await(service.suggestTitles("engineering"));

        assertEquals(1, results.size(), "three managers, one normalized title");
        JsonObject top = results.getJsonObject(0);
        assertEquals("Senior Engineering Manager", top.getString("title"),
            "the most common real spelling, not the normalized string — nobody picks 'senior engineering manager'");
        assertEquals(3, top.getInteger("usageCount"));
    }

    @Test
    void expandsAbbreviationsInTheQuery() throws Exception {
        insertManager("A", "Senior Manager", "approved", null);
        assertEquals(1, await(service.suggestTitles("sr")).size(),
            "typing an abbreviation must find the expanded spelling");
    }

    @Test
    void matchesPartialWordsThatTheExpanderWouldHaveMangled() throws Exception {
        // "dev" normalizes to "development", which does not match "developer". Matching the
        // case-folded query as well as the normalized one is what keeps prefix search working.
        insertManager("A", "Developer", "approved", null);
        assertEquals(1, await(service.suggestTitles("dev")).size());
        assertEquals(1, await(service.suggestTitles("deve")).size());
    }

    @Test
    void ordersPrefixMatchesAheadOfMerelyContaining() throws Exception {
        insertManager("A", "Engineering Manager", "approved", null);
        insertManager("B", "Senior Engineering Manager", "approved", null);
        insertManager("C", "Senior Engineering Manager", "approved", null);

        JsonArray results = await(service.suggestTitles("engineering"));

        assertEquals("Engineering Manager", results.getJsonObject(0).getString("title"),
            "a prefix match wins even though the other spelling is more common");
    }

    @Test
    void suggestsRolesPeopleInterviewedFor_notJustManagerTitles() throws Exception {
        // A manager's title and the role someone interviewed for are the same vocabulary. If only
        // managers fed suggestions, the two halves of the product would drift into different
        // spellings of the same job.
        long companyId = insertCompanyRow("Suggest Co", "suggest-co");
        insertInterviewRole(companyId, "Staff Designer");

        JsonArray results = await(service.suggestTitles("designer"));

        assertEquals(1, results.size());
        assertEquals("Staff Designer", results.getJsonObject(0).getString("title"));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The curated catalogue (V116) — suggesting a title before anybody has used it
    // ══════════════════════════════════════════════════════════════════════════

    /*
      WHY THE CATALOGUE EXISTS. Suggestions used to come only from titles already attached to a
      live manager, which works for a title 636 managers share and is useless for a sector with no
      rows yet: nobody was offered "Head Nurse" until somebody had already typed "Head Nurse", and
      the second nurse then inherited whatever spelling the first one invented.

      WHAT WAS OBSERVED. Typing a title nobody held produced no dropdown at all, because the list
      opened only when it had something to suggest and the "Not listed? Add ..." row lives inside
      that list. So the one affordance for an unknown title was reachable only when the title was
      already known.
    */

    /** One catalogue row, as V116 writes them: display title, optional acronym, derived key. */
    private void insertCatalogueTitle(String title, String acronym) throws Exception {
        await(pool.preparedQuery(
                "INSERT INTO job_titles (title, acronym, match_key) "
              + "VALUES ($1, $2, normalize_role_title($1))")
            .execute(Tuple.of(title, acronym)));
    }

    @Test
    void offersACatalogueTitleNoManagerHolds() throws Exception {
        insertCatalogueTitle("Head Nurse", null);

        JsonArray results = await(service.suggestTitles("head nur"));

        assertEquals(1, results.size(), "the catalogue must answer for a sector with no rows yet");
        assertEquals("Head Nurse", results.getJsonObject(0).getString("title"));
        assertEquals(0, results.getJsonObject(0).getInteger("usageCount"),
            "nobody holds it, and the count must say so rather than invent usage");
    }

    @Test
    void typingAnAcronymFindsTheTitleItStandsFor() throws Exception {
        insertCatalogueTitle("Chief Executive Officer", "CEO");

        JsonArray results = await(service.suggestTitles("ceo"));

        assertEquals(1, results.size());
        assertEquals("Chief Executive Officer", results.getJsonObject(0).getString("title"),
            "the row carries the extended form, which is what gets stored on selection");
        assertEquals("CEO", results.getJsonObject(0).getString("acronym"),
            "and the short form, which the picker shows as \"CEO (Chief Executive Officer)\"");
    }

    /*
      AN AMBIGUOUS ACRONYM RETURNS EVERY READING, AND THAT IS THE DESIGN.

      V49's normalizer resolves "avp" to "assistant vice president", silently merging Assistant
      and Associate Vice President, which are different jobs. The replacement does not guess: both
      readings come back and the person says which they meant. If this test ever reads 1, something
      has started choosing on their behalf again.
    */
    @Test
    void anAmbiguousAcronymOffersEveryReadingRatherThanPickingOne() throws Exception {
        insertCatalogueTitle("Assistant Vice President", "AVP");
        insertCatalogueTitle("Associate Vice President", "AVP");

        JsonArray results = await(service.suggestTitles("avp"));

        assertEquals(2, results.size(), "two readings, no guess");
        java.util.List<String> titles = new java.util.ArrayList<>();
        for (int i = 0; i < results.size(); i++) titles.add(results.getJsonObject(i).getString("title"));
        assertTrue(titles.contains("Assistant Vice President"), titles.toString());
        assertTrue(titles.contains("Associate Vice President"), titles.toString());
    }

    /**
     * The catalogue entry and the live usage collapse to ONE suggestion, carrying the usage count.
     *
     * <h2>This test asserted the opposite until it was corrected, and V120 is why</h2>
     *
     * <p>It read {@code assertEquals("Store manager", ...)} with the comment "what people here
     * actually wrote wins over the catalogue's spelling". That was the contract when it was
     * written. V120 then moved the house spelling into the database, as a rule on every write:
     * its third step is "if the result's normalised key matches exactly one {@code job_titles}
     * row, store THAT row's text", so a manager inserted as "Store manager" while the catalogue
     * holds "Store Manager" <b>is stored as "Store Manager"</b>.
     *
     * <p>Which means the premise was no longer reachable. There is no way for a manager row to
     * hold a non-house spelling of a catalogued title, so "the live spelling" and "the
     * catalogue's spelling" are the same string and the old assertion could never pass again. The
     * behaviour is right and the test documented a superseded rule.
     *
     * <p>So it now asserts what still matters, and asserts the cause as well rather than leaving
     * the next reader to rediscover V120: the rows really were housed on write, the two sources
     * collapse to one suggestion rather than appearing twice, and the count of real usage comes
     * through. A title the catalogue has never seen is stored exactly as typed - V120 says so
     * explicitly - and {@code aTitleTheCatalogueHasNeverSeenKeepsItsOwnSpelling} below covers
     * that half.
     */
    @Test
    void aCatalogueEntryAndTheLiveSpellingCollapseToOneSuggestion() throws Exception {
        insertCatalogueTitle("Store Manager", null);
        // By id, because insertManager suffixes the name with a UUID to keep rows distinct - a
        // WHERE on 'A' matches nothing, which is how this assertion first came back empty.
        long first  = insertManager("A", "Store manager", "approved", null);
        long second = insertManager("B", "Store manager", "approved", null);

        // THE CAUSE, asserted first. Without this line the assertion below looks like the
        // catalogue outranking live usage, which is not what is happening.
        JsonArray housed = await(pool.preparedQuery(
                "SELECT title FROM managers WHERE id = ANY($1) ORDER BY id")
            .execute(Tuple.of(new Long[] { first, second }))
            .map(rs -> {
                JsonArray titles = new JsonArray();
                for (Row r : rs) titles.add(r.getString("title"));
                return titles;
            }));
        assertEquals(new JsonArray().add("Store Manager").add("Store Manager"), housed,
            "V120 holds every write to the house spelling, so the live rows ARE the catalogue's "
          + "spelling and there is no second spelling for a suggestion to prefer");

        JsonArray results = await(service.suggestTitles("store"));

        assertEquals(1, results.size(),
            "the catalogue entry keys the same as the live spelling, so it must not appear twice");
        assertEquals("Store Manager", results.getJsonObject(0).getString("title"));
        assertEquals(2, results.getJsonObject(0).getInteger("usageCount"),
            "the suggestion is the live one, which is what carries a usage count: a catalogue "
          + "row alone reports zero");
    }

    /**
     * And the other half of V120: a title the catalogue has never seen keeps the typed spelling.
     *
     * <p>This is what makes the test above a statement about the house rule rather than about the
     * catalogue winning. "Nothing can canonicalise wording it has no entry for" - V120's own
     * words - so here the live spelling is the only spelling, and it is what comes back.
     */
    @Test
    void aTitleTheCatalogueHasNeverSeenKeepsItsOwnSpelling() throws Exception {
        insertManager("C", "Yard foreperson", "approved", null);
        insertManager("D", "Yard foreperson", "approved", null);

        JsonArray results = await(service.suggestTitles("yard"));

        assertEquals(1, results.size());
        assertEquals("Yard foreperson", results.getJsonObject(0).getString("title"),
            "no catalogue entry, so nothing rewrote it and the typed spelling is the spelling");
        assertEquals(2, results.getJsonObject(0).getInteger("usageCount"));
    }

    @Test
    void aTitleInNobodysVocabularyReturnsNothingSoTheFormCanOfferToAddIt() throws Exception {
        insertCatalogueTitle("Head Nurse", null);
        insertManager("A", "Store Manager", "approved", null);

        assertEquals(0, await(service.suggestTitles("quantum flux wrangler")).size(),
            "an empty result is what makes the picker show \"Not listed? Add ...\" rather than a list");
    }

    /*
      A TYPO MUST STILL FIND THE TITLE IT MEANT.

      Reported: typing "Managett" offered only "Not listed? Add Managett", so the only route to
      "Manager" was noticing your own mistake. Substring matching cannot answer a misspelling, and
      a picker that cannot answer one is how a one-off typo becomes a permanent entry in the
      vocabulary. Trigram similarity closes it.
    */
    @Test
    void aMisspelledTitleStillFindsTheRealOne() throws Exception {
        insertCatalogueTitle("Manager", null);

        JsonArray results = await(service.suggestTitles("Managett"));

        assertTrue(results.size() >= 1, "a typo must still reach the title it meant");
        assertEquals("Manager", results.getJsonObject(0).getString("title"),
            "and the nearest real spelling must be first, not buried");
    }

    @Test
    void countsOneSpellingAcrossBothSources() throws Exception {
        long companyId = insertCompanyRow("Both Co", "both-co");
        insertManager("A", "Engineering Manager", "approved", null);
        insertInterviewRole(companyId, "Engineering Manager");

        JsonArray results = await(service.suggestTitles("engineering"));

        assertEquals(1, results.size(), "one spelling, two sources, one suggestion");
        assertEquals(2, results.getJsonObject(0).getInteger("usageCount"));
    }

    @Test
    void staysSilentUntilTheQueryMeansSomething() throws Exception {
        insertManager("A", "Developer", "approved", null);
        assertTrue(await(service.suggestTitles("d")).isEmpty(), "one character matches nearly everything");
        assertTrue(await(service.suggestTitles("")).isEmpty());
        assertTrue(await(service.suggestTitles("  ")).isEmpty());
        assertTrue(await(service.suggestTitles(null)).isEmpty());
    }

    @Test
    void suggestsOnlyFromManagersPeopleCanSee() throws Exception {
        insertManager("Seeded", "Developer", "approved", "seed_1");
        insertManager("Pending", "Developer", "pending_approval", null);

        assertTrue(await(service.suggestTitles("developer")).isEmpty(),
            "seed and unapproved rows must not shape what the next person types");
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Manual corrections
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    void aManualCorrectionSurvivesLaterRulePasses() throws Exception {
        insertManager("A", "Engineering Manager", "approved", null);
        await(service.classifyPending());
        assertEquals("engineering", alias("engineering manager").getString("role_family"));

        await(service.classifyManually("engineering manager", "product", "director"));

        // Re-running the rules must not undo a human decision, or correcting anything is pointless.
        insertManager("B", "Some Other Title", "approved", null);
        await(service.classifyPending());

        Row row = alias("engineering manager");
        assertEquals("product", row.getString("role_family"));
        assertEquals("director", row.getString("seniority"));
        assertEquals("manual", row.getString("source"));
    }

    @Test
    void aManualCorrectionCanSetJustOneAxis() throws Exception {
        await(service.classifyManually("some title", "finance", null));
        Row row = alias("some title");
        assertEquals("finance", row.getString("role_family"));
        assertNull(row.getString("seniority"));
    }

    @Test
    void rejectsNonsenseCorrections() {
        assertEquals(400, statusOfFailure(service.classifyManually(null, "finance", null)));
        assertEquals(400, statusOfFailure(service.classifyManually("  ", "finance", null)));
        assertEquals(400, statusOfFailure(service.classifyManually("t", null, null)));
        assertEquals(400, statusOfFailure(service.classifyManually("t", "astrology", null)));
        assertEquals(400, statusOfFailure(service.classifyManually("t", null, "supreme leader")));
    }

    // ══════════════════════════════════════════════════════════════════════════
    // The review surface
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    class ReviewSurface {

        @Test
        void listsTitlesMostCommonFirst() throws Exception {
            insertManager("A", "Engineering Manager", "approved", null);
            insertManager("B", "Engineering Manager", "approved", null);
            insertManager("C", "Engineering Manager", "approved", null);
            insertManager("D", "Director of Sales", "approved", null);
            await(service.classifyPending());

            JsonArray data = await(service.listAliases(50, 0)).getJsonArray("data");

            assertEquals("engineering manager", data.getJsonObject(0).getString("titleNormalized"),
                "a wrong rule on a common title matters far more than one nobody holds");
            assertEquals(3, data.getJsonObject(0).getInteger("managerCount"));
            assertEquals(1, data.getJsonObject(1).getInteger("managerCount"));
        }

        @Test
        void showsARealTitleAlongsideTheNormalizedOne() throws Exception {
            insertManager("A", "Sr. Eng. Mgr", "approved", null);
            await(service.classifyPending());

            JsonObject row = await(service.listAliases(50, 0)).getJsonArray("data").getJsonObject(0);

            assertEquals("senior engineering manager", row.getString("titleNormalized"));
            assertEquals("Sr. Eng. Mgr", row.getString("sampleTitle"),
                "the mapping can only be judged against what someone actually typed");
        }

        @Test
        void paginates() throws Exception {
            for (int i = 0; i < 5; i++) insertManager("M" + i, "Title " + i + " Manager", "approved", null);
            await(service.classifyPending());

            assertEquals(2, await(service.listAliases(2, 0)).getJsonArray("data").size());
            assertEquals(3, await(service.listAliases(10, 2)).getJsonArray("data").size());
        }

        @Test
        void clampsAbsurdPageSizes() throws Exception {
            insertManager("A", "Engineering Manager", "approved", null);
            await(service.classifyPending());

            assertEquals(1, await(service.listAliases(0, 0)).getJsonArray("data").size(),
                "a limit of zero would return an empty page forever");
            assertEquals(1, await(service.listAliases(10_000, -5)).getJsonArray("data").size());
        }

        @Test
        void reportsCoverageByManagerNotByTitle() throws Exception {
            // One well-understood title held by three people, one unreadable title held by one.
            // By title that is 50% coverage; by manager it is 75%, which is the number that
            // actually describes how much of the corpus is usable.
            insertManager("A", "Engineering Manager", "approved", null);
            insertManager("B", "Engineering Manager", "approved", null);
            insertManager("C", "Engineering Manager", "approved", null);
            insertManager("D", "Wizard of Light Bulb Moments", "approved", null);
            await(service.classifyPending());

            JsonObject coverage = await(service.coverage());

            assertEquals(2, coverage.getInteger("distinctTitles"));
            assertEquals(2, coverage.getInteger("classifiedTitles"));
            assertEquals(0, coverage.getInteger("remaining"));
            assertEquals(4, coverage.getInteger("managersTotal"));
            assertEquals(3, coverage.getInteger("managersWithFamily"));
            assertEquals(75, coverage.getInteger("familyCoveragePct"));
        }

        @Test
        void reportsZeroCoverageOnAnEmptyCorpusRatherThanDividingByZero() throws Exception {
            JsonObject coverage = await(service.coverage());
            assertEquals(0, coverage.getInteger("managersTotal"));
            assertEquals(0, coverage.getInteger("familyCoveragePct"));
            assertEquals(0, coverage.getInteger("seniorityCoveragePct"));
        }

        @Test
        void reportsWhatIsStillOutstanding() throws Exception {
            insertManager("A", "Engineering Manager", "approved", null);
            insertManager("B", "Director of Sales", "approved", null);

            assertEquals(2, await(service.coverage()).getInteger("remaining"));
            await(service.classifyPending());
            assertEquals(0, await(service.coverage()).getInteger("remaining"));
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // Helpers
    // ══════════════════════════════════════════════════════════════════════════

    private static String normalize(String title) throws Exception {
        return await(pool.preparedQuery("SELECT normalize_role_title($1) AS n")
            .execute(Tuple.of(title))
            .map(rs -> rs.iterator().next().getString("n")));
    }

    private static String titleNormalizedOf(long managerId) throws Exception {
        return await(pool.preparedQuery("SELECT title_normalized FROM managers WHERE id = $1")
            .execute(Tuple.of(managerId))
            .map(rs -> rs.iterator().next().getString("title_normalized")));
    }

    private static Row alias(String titleNormalized) throws Exception {
        return aliasOptional(titleNormalized)
            .orElseThrow(() -> new AssertionError("no alias row for " + titleNormalized));
    }

    private static Optional<Row> aliasOptional(String titleNormalized) throws Exception {
        return await(roleAliasRepo.findByTitle(titleNormalized));
    }

    private static long insertCompanyRow(String name, String slug) throws Exception {
        return await(pool.preparedQuery(
                "INSERT INTO companies(name, slug, status) VALUES ($1,$2,'approved') RETURNING id")
            .execute(Tuple.of(name, slug))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    /** An interview review carrying a role, which suggestions must also draw on. */
    private static void insertInterviewRole(long companyId, String role) throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        UUID userId = await(pool.preparedQuery("""
                INSERT INTO users(auth0_id, email, username, first_name, last_name)
                VALUES ($1,$2,$3,'Test','User') RETURNING id
                """)
            .execute(Tuple.of("auth0|" + suffix, suffix + "@test.com", "user" + suffix))
            .map(rs -> rs.iterator().next().getUUID("id")));

        await(pool.preparedQuery("""
                INSERT INTO interview_reviews
                    (company_id, user_id, overall_rating, outcome, interview_year, role_category)
                VALUES ($1,$2,4.0,'offer',2025,$3)
                """)
            .execute(Tuple.of(companyId, userId, role)));
    }

    private static long insertManager(String name, String title, String approvalStatus, String externalId)
            throws Exception {
        return await(pool.preparedQuery("""
                INSERT INTO managers(name, company, title, image, status, approval_status,
                                     overall_rating, reviews_count, category_averages, external_id)
                VALUES ($1, 'Co', $2, 'img', 'active', $3, 0, 0, '{}', $4)
                RETURNING id
                """)
            .execute(Tuple.of(name + "-" + UUID.randomUUID().toString().substring(0, 6),
                              title, approvalStatus, externalId))
            .map(rs -> rs.iterator().next().getLong("id")));
    }

    private static int statusOfFailure(Future<?> future) {
        try {
            future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            return fail("expected the call to fail, but it succeeded");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof ServiceException se) return se.getStatusCode();
            return fail("expected a ServiceException but got " + e.getCause());
        } catch (Exception e) {
            return fail(e);
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
