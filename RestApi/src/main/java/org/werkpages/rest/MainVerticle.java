package org.werkpages.rest;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.werkpages.config.SecretsConfig;
import org.werkpages.db.Database;
import org.werkpages.repository.CompanyRepository;
import org.werkpages.repository.EditRepository;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.NotificationRepository;
import org.werkpages.repository.ReportRepository;
import org.werkpages.repository.InterviewRepository;
import org.werkpages.repository.RoleAliasRepository;
import org.werkpages.repository.ReviewRepository;
import org.werkpages.repository.ProofChallengeRepository;
import org.werkpages.repository.ConfidenceRepository;
import org.werkpages.repository.UserRepository;
import org.werkpages.rest.handlers.ContributionDraftHandler;
import org.werkpages.rest.handlers.AdminHandler;
import org.werkpages.rest.handlers.ModerationHandler;
import org.werkpages.rest.handlers.AuthHandler;
import org.werkpages.rest.handlers.ManagersHandler;
import org.werkpages.rest.handlers.NotificationsHandler;
import org.werkpages.rest.handlers.RateLimitHandler;
import org.werkpages.rest.handlers.ReportsHandler;
import org.werkpages.rest.handlers.ResumesHandler;
import org.werkpages.rest.handlers.IndustriesHandler;
import org.werkpages.rest.handlers.InterviewsHandler;
import org.werkpages.rest.handlers.CompanyRatingsHandler;
import org.werkpages.rest.handlers.ProofChallengesHandler;
import org.werkpages.service.CompanyStatsRebuilder;
import org.werkpages.service.AdminService;
import org.werkpages.service.ModerationService;
import org.werkpages.service.AnthropicClient;
import org.werkpages.service.AiProcessingSetting;
import org.werkpages.service.MeteredCall;
import org.werkpages.service.CandidateResearchService;
import org.werkpages.service.DiscoveryFlags;
import org.werkpages.service.ManagerDiscoveryService;
import org.werkpages.service.PublicationPolicy;
import org.werkpages.rest.handlers.CompanyLogoUtils;
import org.werkpages.service.DeduplicationJob;
import org.werkpages.service.EncryptionService;
import org.werkpages.service.ManagerService;
import org.werkpages.service.NotificationService;
import org.werkpages.service.ReportService;
import org.werkpages.service.ResumeService;
import org.werkpages.service.IndustryService;
import org.werkpages.service.InterviewService;
import org.werkpages.service.ProofChallengeService;
import org.werkpages.service.RoleService;
import org.werkpages.service.IndustryClassificationJob;
import org.werkpages.service.SitemapService;
import org.werkpages.repository.MergeSuggestionsRepository;
import org.werkpages.repository.ResumeRepository;

import org.werkpages.service.MaintenanceSweep;
import org.werkpages.service.ManagerAutoReviewService;
import org.werkpages.service.BrandfetchClient;
import org.werkpages.service.DomainResolver;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.json.JsonObject;
import java.util.concurrent.atomic.AtomicBoolean;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.auth.jwt.JWTAuthOptions;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.api.contract.openapi3.OpenAPI3RouterFactory;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.CorsHandler;
import io.vertx.ext.web.handler.StaticHandler;

public class MainVerticle extends AbstractVerticle {

    // Loaded once at startup from AWS Secrets Manager
    /**
     * A VALIDATION-ONLY listener reporting what the location search actually did.
     *
     * <h2>Not reachable in production, on any port</h2>
     *
     * <p>It is not a route on {@code router}: the main server never learns of it. It is a separate
     * HTTP server that is only CREATED when {@code LOCAL_CORPUS_DIAGNOSTICS_PORT} is set, so with
     * that variable absent - which is every production deployment - the socket does not exist and
     * there is nothing to reach. Binding is pinned to the loopback address inside the container as
     * a second line of defence, but the real control is that the port is never published: a
     * container started without {@code -p} for it is unreachable from outside regardless.
     *
     * <p>It serves counts and states only. No query text, no user data, nothing from the database.
     *
     * <p>Why it exists: "the pool opened" is not evidence that a single query ran against the
     * index. A release can resolve and then every request still be served remotely, which looks
     * like success with slightly worse latency. See {@code CorpusDiagnostics}.
     */
    private void startCorpusDiagnosticsListener(io.vertx.core.Vertx vertx) {
        String configured = System.getenv("LOCAL_CORPUS_DIAGNOSTICS_PORT");
        if (configured == null || configured.isBlank()) return;   // production: nothing is created

        final int port;
        try {
            port = Integer.parseInt(configured.trim());
        } catch (NumberFormatException bad) {
            System.err.println("LOCAL_CORPUS_DIAGNOSTICS_PORT is not a number, diagnostics not started");
            return;
        }

        vertx.createHttpServer().requestHandler(req -> {
            if (!"/corpus-diagnostics".equals(req.path())) {
                req.response().setStatusCode(404).end();
                return;
            }
            if ("POST".equals(req.method().name())) {   // reset between validation phases
                org.werkpages.repository.CorpusDiagnostics.reset();
                req.response().putHeader("Content-Type", "application/json").end("{\"reset\":true}");
                return;
            }
            req.response().putHeader("Content-Type", "application/json")
               .end(org.werkpages.service.ManagerService.corpusDiagnostics().encode());
        }).listen(port, "127.0.0.1")
          .onSuccess(s -> System.out.println(
              "⚠ corpus diagnostics listening on 127.0.0.1:" + port + " (validation builds only)"))
          .onFailure(err -> System.err.println("corpus diagnostics did not start: " + err.getMessage()));
    }

    private static SecretsConfig secrets;

    /**
     * Multiplier applied to every rate limit, from RATE_LIMIT_MULTIPLIER. Defaults to 1 so
     * production is unchanged, and refuses values below 1 so this can only ever loosen limits
     * locally, never tighten them by accident.
     */
    private static int rateLimitMultiplier() {
        String raw = System.getenv("RATE_LIMIT_MULTIPLIER");
        if (raw == null || raw.isBlank()) return 1;
        try {
            return Math.max(1, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            System.err.println("⚠ RATE_LIMIT_MULTIPLIER is not a number: " + raw + " — using 1");
            return 1;
        }
    }

    public static void main(String[] args) {
        // Load secrets BEFORE Vert.x starts — intentionally blocking
        secrets = SecretsConfig.load();

        Vertx vertx = Vertx.vertx();
        vertx.deployVerticle(new MainVerticle());
    }

    @SuppressWarnings("deprecation")
    @Override
    public void start() {
        WebClient client = WebClient.create(vertx);
        String jwksUrl = "https://" + secrets.effectiveAuthDomain() + "/.well-known/jwks.json";

        client.getAbs(jwksUrl).timeout(10_000).send(ar -> {
            if (ar.succeeded()) {
                JsonObject responseBody = ar.result().bodyAsJsonObject();

                List<JsonObject> keys = responseBody.getJsonArray("keys")
                    .stream()
                    .map(obj -> JsonObject.mapFrom(obj))
                    .toList();

                JWTAuth jwtAuth = JwtAuthFactory.create(vertx, keys, secrets.auth0Audience);

                // The ID TOKEN validator, built from the same keys but scoped differently.
                //
                // A session token's `aud` is the API identifier; an ID token's is the CLIENT ID,
                // so the two cannot share an instance without widening both. The issuer IS
                // enforced here, unlike for sessions: JwtAuthFactory leaves it open because the
                // password and social paths historically reached different Auth0 domains, while
                // an ID token on this path always comes from the domain the exchange calls.
                //
                // The trailing slash matters. Auth0 issues `iss` as https://<domain>/ and an
                // exact comparison against a value without it refuses every token.
                String idTokenIssuer = "https://" + secrets.auth0Domain + "/";
                IdTokenValidator idTokenValidator =
                    IdTokenValidator.create(vertx, keys, secrets.auth0ClientId, idTokenIssuer);

                OpenAPI3RouterFactory.create(vertx, "openapi.yaml", routerFactoryAr -> {
                    if (routerFactoryAr.succeeded()) {
                        OpenAPI3RouterFactory routerFactory = routerFactoryAr.result();

                        Database.init(vertx, secrets, () -> {

                        // ── Encryption ────────────────────────────────────────────────────────
                        EncryptionService enc = (secrets.encryptionKey != null && secrets.hmacKey != null)
                            ? EncryptionService.from(secrets.encryptionKey, secrets.hmacKey)
                            : null;

                        // ── Repositories ──────────────────────────────────────────────────────
                        UserRepository         userRepo    = new UserRepository(Database.getClient(), enc);
                        ManagerRepository      managerRepo = new ManagerRepository(Database.getPool());
                        ReviewRepository       reviewRepo  = new ReviewRepository(Database.getClient());
                        NotificationRepository notifRepo   = new NotificationRepository(Database.getClient());
                        ReportRepository       reportRepo  = new ReportRepository(Database.getClient());
                        EditRepository         editRepo    = new EditRepository(Database.getClient());
                        CompanyRepository      companyRepo = new CompanyRepository(Database.getClient());
                        ResumeRepository       resumeRepo  = new ResumeRepository(Database.getClient());
                        InterviewRepository    interviewRepo = new InterviewRepository(Database.getClient());
                        ProofChallengeRepository proofChallengeRepo = new ProofChallengeRepository(Database.getClient());
                        ConfidenceRepository   confidenceRepo = new ConfidenceRepository(Database.getClient());
                        RoleAliasRepository    roleAliasRepo = new RoleAliasRepository(Database.getClient());

                        // ── Services ──────────────────────────────────────────────────────────
                        MergeSuggestionsRepository mergeSuggestionsRepo = new MergeSuggestionsRepository(Database.getClient());
                        // One repository, shared by every path that must clear a private draft
                        // when a submission succeeds. Wired with the chainable setters so no
                        // existing constructor or test had to change.
                        org.werkpages.repository.ContributionDraftRepository contributionDraftRepo =
                            new org.werkpages.repository.ContributionDraftRepository(Database.getPool());
                        ManagerService      managerService = new ManagerService(managerRepo, reviewRepo, userRepo, editRepo, reportRepo, companyRepo, Database.getClient(), CompanyLogoUtils::resolveLogoUrl);
                        managerService.withContributionDrafts(contributionDraftRepo);
                        /*
                          The location corpus starts opening NOW, not on the first keystroke.

                          Lazily, the engine opened on the first query and the worldwide geography
                          file was only asked for after that - while the first request without a
                          country waits for geography BEFORE it issues any query. So the first
                          person to type after a restart waited two seconds for a signal nothing
                          had been started to produce, and was then answered from the configured
                          country shortlist instead of the world. Measured cold: 3.51s and the
                          wrong country.

                          This returns immediately; the work happens on the corpus's own worker. A
                          bucket that cannot be reached logs and disables suggestions, exactly as
                          it does today, and never delays or fails the boot.
                        */
                        managerService.startLocationCorpus();
                        AdminService        adminService   = new AdminService(userRepo, managerRepo, reviewRepo, editRepo, notifRepo, companyRepo, mergeSuggestionsRepo,
                                             // getPool(), not getClient(): approval now opens a
                                             // transaction to accept the submitted employment and
                                             // release the rating that was waiting on it, and
                                             // getClient hides the pool by design. A Pool is a
                                             // SqlClient, so every other query here is unchanged.
                                             Database.getPool());
                        NotificationService notifService   = new NotificationService(userRepo, notifRepo);
                        // adminService, because the report QUEUE is admin-only. Built without it
                        // the submit path still works and every queue call answers 403, which is
                        // a wiring mistake that looks exactly like a permissions bug.
                        ReportService       reportService  = new ReportService(userRepo, reportRepo, adminService);
                        ResumeService       resumeService  = new ResumeService(userRepo, resumeRepo, companyRepo);
                        IndustryService     industryService = new IndustryService(companyRepo, CompanyLogoUtils::resolveLogoUrl);
                        InterviewService    interviewService = new InterviewService(interviewRepo, companyRepo, userRepo);
                        interviewService.withContributionDrafts(contributionDraftRepo);
                        org.werkpages.repository.CompanyReviewRepository companyReviewRepo =
                            new org.werkpages.repository.CompanyReviewRepository(Database.getClient());
                        org.werkpages.service.CompanyReviewService companyReviewService =
                            new org.werkpages.service.CompanyReviewService(companyReviewRepo, companyRepo, userRepo);
                        companyReviewService.withContributionDrafts(contributionDraftRepo);
                        RoleService         roleService      = new RoleService(roleAliasRepo);

                        // ── Sitemap ───────────────────────────────────────────────────────────
                        SitemapService sitemapService = new SitemapService(Database.getClient());

                        /*
                            The daily housekeeping, extracted to MaintenanceSweep.

                            It lived here as an anonymous lambda, which meant the only way to
                            observe it was to boot the verticle and wait a day - so when it turned
                            out to have been dead in production, nothing had ever been able to say
                            so. It is now a callable object with its own tests; this line only
                            decides when it runs.

                            schedule() uses the THREE-argument setPeriodic. The two-argument form
                            defers the first run by a full period, and since every deploy restarts
                            this process, a daily sweep scheduled that way never ran at all.
                        */
                        /*
                          Brandfetch resolves a company's logo server-side, once, and the sweep
                          refreshes it before its signed URL lapses. The client id is
                          publishable - the browser bundle carries the same value - so it comes
                          from the environment rather than the secret store. Absent, the sweep
                          simply skips that step and logos fall through to the letter tile.
                        */
                        String brandfetchClientId = System.getenv("BRANDFETCH_CLIENT_ID");

                        /*
                          ONE CLIENT FOR EVERY AI JOB, BUILT BEFORE THE FIRST OF THEM.

                          It was built further down, beside the two jobs that use it, which meant
                          the maintenance sweep above could not reach it. Hoisted rather than
                          duplicated: a second client would be a second place to configure a
                          timeout and a second thing to forget when the key moves.

                          Null when no key is set, which is every test run and any deployment
                          that has not opted in. Everything downstream treats that as "the AI
                          jobs are off", which is the behaviour it already had.
                        */
                        /*
                          THE "AI PROCESSING" SWITCH, read from platform_settings (V130).

                          Wired into BOTH enforcement points from one object, so there is a single
                          answer rather than two that can disagree: the client refuses a paused
                          call because it is the only place a provider request is sent, and
                          MeteredCall refuses before reserving budget so a paused platform does not
                          churn the ledger. Cached, so no paid call costs a query to find out
                          whether it is allowed, and a write updates the cache at once - which is
                          what lets an operator pause without a restart.
                        */
                        final AiProcessingSetting aiProcessing = new AiProcessingSetting(Database.getPool());
                        MeteredCall.useProcessingSwitch(aiProcessing::enabled);
                        /*
                          READ IT ONCE AT BOOT. Until an authoritative value is known the switch
                          BLOCKS paid calls, which is correct but costs a short window on every
                          start; priming closes it. Not fatal if it fails: the backend serves
                          everything else and simply will not spend money on an assumption.
                        */
                        aiProcessing.prime();

                        final AnthropicClient anthropicClient =
                            (secrets.anthropicApiKey != null && !secrets.anthropicApiKey.isBlank())
                                ? new AnthropicClient(vertx, secrets.anthropicApiKey)
                                      .withProcessingSwitch(aiProcessing::enabled)
                                : null;

                        /*
                          THE AUTOMATED FIRST PASS, off unless MANAGER_AUTO_REVIEW_ENABLED is set.

                          Constructed even when the flag is off, because the constructor is what
                          refuses an unimplemented mode: a deployment that sets FULL should fail
                          at boot rather than run looking enabled and publishing nothing.
                        */
                        final ManagerAutoReviewService autoReviewService = anthropicClient == null
                            ? null
                            : new ManagerAutoReviewService(Database.getPool(), managerRepo,
                                                           mergeSuggestionsRepo, anthropicClient,
                                                           adminService);
                        if (autoReviewService != null) {
                            // Judged as it is written, as well as by the nightly catch-up. The
                            // call is fire-and-forget: a search never waits on it and an outage
                            // at the API cannot fail one.
                            managerService.withAutoReview(autoReviewService);
                        }
                        if (autoReviewService != null && ManagerAutoReviewService.enabled()) {
                            System.out.println("\u2713 manager auto review ready, mode "
                                + ManagerAutoReviewService.configuredMode());
                        }

                        /*
                          THE MANAGER-DISCOVERY PIPELINE, and it is ON unless a flag says otherwise.

                          Every switch in DiscoveryFlags reads !"false".equals(getenv), so a
                          deployment that sets nothing gets the whole pipeline. OFF exists to roll
                          back, not to opt in. The one setting that is NOT on by default is the
                          publication policy, which defaults to source_backed: C+ publishes a named
                          stranger's employment on one anonymous visitor's say-so with no human
                          review, and whether that is acceptable is a product and legal question no
                          default can answer. The engine evaluates C+ in shadow from the first boot
                          and records what it would have done, which costs nothing.

                          IT RUNS IN WERKPAGES ONLY. One scheduler against the shared database, as
                          with every other scheduled job. RateMyManagers gets the on-write
                          observation hook and no timer.
                        */
                        final org.werkpages.repository.SearchObservationRepository observationRepo =
                            new org.werkpages.repository.SearchObservationRepository(Database.getClient());
                        final org.werkpages.repository.ManagerCandidateRepository candidateRepo =
                            new org.werkpages.repository.ManagerCandidateRepository(Database.getClient());
                        final org.werkpages.repository.CandidateEvidenceRepository evidenceRepo =
                            new org.werkpages.repository.CandidateEvidenceRepository(Database.getClient());
                        final org.werkpages.repository.CandidateDecisionRepository candidateDecisionRepo =
                            new org.werkpages.repository.CandidateDecisionRepository(Database.getClient());
                        final org.werkpages.repository.IdentitySuppressionRepository suppressionRepo =
                            new org.werkpages.repository.IdentitySuppressionRepository(Database.getClient());
                        final org.werkpages.repository.AiBudgetRepository aiBudgetRepo =
                            new org.werkpages.repository.AiBudgetRepository(Database.getClient());
                        /*
                          Research needs the API client. With no key the pipeline still runs: the
                          five free stages do all the clustering, the deterministic resolution still
                          resolves, and the engine still decides - it simply never has corroboration
                          to read, so under the default source-backed policy it escalates instead of
                          publishing. That is a working system with a full queue, not a broken one.
                        */
                        /*
                          THE PASSAGE VERIFIER NEEDS NO API KEY, and is constructed whether or not
                          one is configured. It is the thing that turns a search result into
                          evidence - it fetches the page and takes the passage out of it - so it
                          belongs to the evidence rules rather than to the model, and an operator
                          with no key still gets the half of the pipeline that reads sources.
                        */
                        final org.werkpages.service.SourcePassageVerifier passageVerifier =
                            new org.werkpages.service.SourcePassageVerifier(vertx);
                        final CandidateResearchService researchService = anthropicClient == null
                            ? null
                            : new CandidateResearchService(anthropicClient, evidenceRepo,
                                                           aiBudgetRepo, passageVerifier);
                        final org.werkpages.service.CandidateIdentityResolver identityResolver =
                            anthropicClient == null
                            ? null
                            : new org.werkpages.service.CandidateIdentityResolver(
                                Database.getPool(), anthropicClient, candidateRepo, aiBudgetRepo);
                        final ManagerDiscoveryService discoveryService = new ManagerDiscoveryService(
                            Database.getPool(), observationRepo, candidateRepo, evidenceRepo,
                            candidateDecisionRepo, suppressionRepo, aiBudgetRepo, managerRepo,
                            adminService, researchService);
                        discoveryService.withAutoReview(autoReviewService);
                        discoveryService.withIdentityResolver(identityResolver);
                        discoveryService.withPassageVerifier(passageVerifier);
                        managerService.withDiscovery(discoveryService);
                        if (DiscoveryFlags.observationCollectionEnabled()) {
                            System.out.println("\u2713 manager discovery ready, policy "
                                + PublicationPolicy.active().wireName()
                                + (PublicationPolicy.evaluateCPlusInShadow()
                                    ? " (c_plus evaluated in shadow)" : "")
                                + ", research "
                                + (researchService == null ? "unavailable (no API key)"
                                   : DiscoveryFlags.researchEnabled() ? "on" : "off")
                                + ", identity resolution "
                                + (identityResolver == null ? "unavailable (no API key)"
                                   : DiscoveryFlags.identityResolutionEnabled() ? "on" : "off")
                                + ", source fetch "
                                + (DiscoveryFlags.sourceFetchEnabled() ? "on" : "off"));
                        }
                        /*
                          THE PURCHASED VERDICTS, IMPORTED ONCE AT BOOT, as evidence and never as
                          decisions. Roughly 950 of the 1,098 verdicts bought on 2026-12-02 were
                          absences, and reusing them is the difference between starting with a cold
                          cache and a warm one. They decay from when they were learned, not from
                          when they were imported.
                        */
                        if (researchService != null && DiscoveryFlags.researchEnabled()) {
                            researchService.importPurchasedVerdicts()
                                .onSuccess(imported -> {
                                    if (imported > 0) {
                                        System.out.println("\u2713 imported " + imported
                                            + " purchased verdicts as evidence");
                                    }
                                })
                                .onFailure(err -> System.err.println(
                                    "purchased-verdict import skipped: " + err.getMessage()));
                        }

                        /*
                          ANALYTICS READINESS. No AI key needed and no feature flag: every figure
                          it reports is computed from the database, so it is either correct or it
                          is a bug, and there is nothing for a flag to protect. The pool rather
                          than the client, because the daily snapshot capture publishes its whole
                          date in one transaction.
                        */
                        final org.werkpages.service.AnalyticsReadinessService analyticsReadinessService =
                            new org.werkpages.service.AnalyticsReadinessService(
                                new org.werkpages.repository.AnalyticsReadinessRepository(Database.getClient()),
                                Database.getPool());

                        MaintenanceSweep maintenanceSweep = new MaintenanceSweep(reviewRepo, managerRepo, companyRepo,
                                             proofChallengeRepo, confidenceRepo,
                                             new BrandfetchClient(vertx, brandfetchClientId),
                                             // The pool the two held-rating repairs open their
                                             // transactions on. Database.getPool(), not getClient():
                                             // getClient hides the pool by design and a repair that
                                             // publishes a rating has to be one transaction.
                                             Database.getPool())
                            .withResolver(new DomainResolver(vertx,
                                System.getenv("LOGODEV_SECRET_KEY"), brandfetchClientId))
                            // Withdrawn workplace ratings resurface anonymous on the same
                            // schedule as withdrawn manager ratings.
                            .withCompanyReviews(companyReviewRepo)
                            // And withdrawn interview experiences, which until V96 came back never.
                            .withInterviews(interviewRepo)
                            .withCapturedDrafts(new org.werkpages.repository.CapturedDraftRepository(Database.getClient()))
                            // Retention for a signed-in contributor's private drafts, on the same
                            // daily schedule. A second timer would be a second thing to forget.
                            .withContributionDrafts(new org.werkpages.repository.ContributionDraftRepository(Database.getPool()))
                            // The catch-up pass over managers nothing has judged yet. A no-op
                            // when the flag is off, which is the default.
                            .withAutoReview(autoReviewService)
                            // Observation retention, candidate expiry, reservation recovery and the
                            // dual-write drift check, all on the existing daily schedule. A second
                            // timer would be a second thing to forget.
                            .withDiscovery(discoveryService)
                            // The daily Analytics Readiness capture. WerkPages only: it is the
                            // sole executor of shared scheduled jobs, and two processes capturing
                            // the same date would race on one primary key.
                            .withAnalyticsReadiness(analyticsReadinessService)
                            // The nightly job-title classification. WerkPages only, for the same
                            // reason: one executor of shared scheduled work. role_aliases is a
                            // shared table and two processes classifying it would upsert the same
                            // rows against each other to no purpose.
                            .withRoleClassification(roleService);
                        /*
                          TWO TIMERS, deliberately. The daily one is housekeeping over expiries
                          and retention; the five-minute one is the manager review queue, which
                          people wait on. It was a step inside the daily sweep, so the queue only
                          moved when somebody redeployed - a batch a minute after boot, then
                          nothing for 24 hours, and a deploy reset the clock.
                        */
                        maintenanceSweep.schedule(vertx);
                        maintenanceSweep.scheduleAutoReview(vertx);
                        /*
                          A THIRD TIMER, for the discovery pipeline, and separate for the same
                          reason the auto-review one is: it is work people wait on, and it must not
                          move only when somebody redeploys.
                        */
                        maintenanceSweep.scheduleDiscovery(vertx);

                        // ── company_stats_live reconciliation (safety net — primary updates go
                        //    through updateCompanyStatsForManager/Company on each mutation) ──────
                        //
                        // Not a materialized view. The matview this replaced was dropped in V40;
                        // company_stats_live is an ordinary table recomputed from source here, and
                        // calling it a matview in the logs sent more than one person looking for a
                        // database object that has not existed for thirty migrations.
                        final CompanyRepository companyRepoForScheduler = companyRepo;
                        final AtomicBoolean statsRefreshRunning = new AtomicBoolean(false);
                        // ── Ghost quota retention ──────────────────────────────────────────────
                        //
                        // The quota table holds a salted hash of a visitor's address. It is
                        // pseudonymised personal data, not anonymous - IPv4 is small enough to
                        // brute-force with the salt - so it is not kept past its usefulness. The
                        // migration documents a 30-day retention; this is what enforces it.
                        final org.werkpages.repository.AnonymousGhostSlotRepository ghostSlotsForSweep =
                            new org.werkpages.repository.AnonymousGhostSlotRepository(Database.getClient());
                        // Same initial-delay fix as the sweep above.
                        vertx.setPeriodic(180_000L, 24 * 3_600_000L, timerId ->
                            ghostSlotsForSweep.sweepExpired()
                                .onFailure(err -> System.err.println(
                                    "⚠ anonymous_ghost_quota sweep failed: " + err.getMessage())));

                        /*
                          DETECT, RECORD, REPAIR, VERIFY - automatically. Same initial-delay fix;
                          staggered so the two sweeps do not start together.

                          Two earlier shapes of this job were both wrong. Originally it called
                          refreshCompanyStats() every six hours, which made it a second writer of
                          company_stats_live and blindly rewrote every row: a disagreement between
                          the triggers and that query was repaired invisibly and nobody ever learned
                          the triggers were wrong. It then became compare-and-complain, which told
                          somebody there was drift and left the site inaccurate until a human acted.

                          Now it compares, writes down what disagreed, repairs only those companies
                          through the shared database implementation, re-checks them, and records the
                          outcome. No button is required for the site to be accurate.
                        */
                        final CompanyStatsRebuilder companyStatsRebuilder =
                            new CompanyStatsRebuilder(Database.getPool());
                        vertx.setPeriodic(120_000L, 6 * 3_600_000L, timerId -> {
                            if (statsRefreshRunning.compareAndSet(false, true)) {
                                companyStatsRebuilder.maintain()
                                    .onSuccess(result -> {
                                        if (!result.ran()) {
                                            /*
                                              Another sweep holds the lock - the other backend, or
                                              an admin action. Ordinary. Not a heartbeat of WORK
                                              though, which is why the staleness check below counts
                                              only completed runs.
                                            */
                                            System.out.println("· company_stats maintenance skipped: " + result);
                                        } else if (result.repairIncomplete()) {
                                            // Repaired, re-checked, STILL wrong. Something is
                                            // actively writing the table incorrectly and a repeat
                                            // repair will not fix it.
                                            System.err.println("⚠ company_stats_live REPAIR INCOMPLETE: " + result
                                                + " - inspect company_stats_drift_log");
                                        } else if (result.driftRecurring()) {
                                            // Repairs ARE working, and the same companies keep
                                            // breaking. Every individual run looks like a success,
                                            // which is exactly why this needs saying out loud.
                                            System.err.println("⚠ company_stats_live DRIFT RECURRING: " + result
                                                + " - repairs are masking a live bug; see company_stats_recurring_drift(7, 2)");
                                        } else if (result.driftFound() == 0) {
                                            System.out.println("✓ company_stats_live agrees with source");
                                        } else {
                                            System.out.println("✓ company_stats_live repaired: " + result);
                                        }
                                    })
                                    .onFailure(err -> {
                                        /*
                                          A sweep that ERRORS is its own alert condition. The
                                          previous version only shouted about a completed-but-wrong
                                          repair, so a SQL error, a lock timeout or a dropped
                                          connection produced one line and no distinction from
                                          healthy silence. The run is recorded as 'failed' inside
                                          maintain(), after the sweep transaction has rolled back,
                                          so repeated failure is visible in the run log too.
                                        */
                                        System.err.println("⚠ company_stats maintenance FAILED: " + err.getMessage()
                                            + " - repeated failures are visible in company_stats_maintenance_runs");
                                    })
                                    .onComplete(ignored -> statsRefreshRunning.set(false));
                            }
                        });

                        /*
                          Has maintenance been running at all?

                          No process can reliably alert on its own death, so this is the next best
                          thing: on every boot, check when a sweep last COMPLETED. If the timer died
                          in the previous deployment, or the sweep lock was stuck, this is where it
                          becomes visible rather than being inferred from stale numbers weeks later.
                          company_stats_maintenance_age() is there for an external monitor to read
                          on a schedule.
                        */
                        companyStatsRebuilder.timeSinceLastCompletedRun()
                            .onSuccess(age -> {
                                if (age.compareTo(CompanyStatsRebuilder.STALE_AFTER) > 0) {
                                    System.err.println("⚠ company_stats maintenance last completed "
                                        + age.toHours() + "h ago (threshold "
                                        + CompanyStatsRebuilder.STALE_AFTER.toHours()
                                        + "h) - the sweep may have stopped running");
                                } else {
                                    System.out.println("✓ company_stats maintenance last completed "
                                        + age.toHours() + "h ago");
                                }
                            })
                            .onFailure(err -> System.err.println(
                                "⚠ could not read company_stats maintenance age: " + err.getMessage()));

                        // ── AI jobs (deduplication + industry classification) ──────────────────
                        DeduplicationJob          deduplicationJob;
                        IndustryClassificationJob industryJob;
                        if (anthropicClient != null) {
                            deduplicationJob = new DeduplicationJob(mergeSuggestionsRepo, anthropicClient);
                            industryJob      = new IndustryClassificationJob(companyRepo, anthropicClient);
                            companyRepo.setClassifier(anthropicClient); // classify each new company on creation
                            System.out.println("✓ AI jobs ready (dedup: POST /api/admin/deduplication/run, industries: POST /api/admin/industries/classify)");
                        } else {
                            deduplicationJob = null;
                            industryJob      = null;
                            System.out.println("⚠ ANTHROPIC_API_KEY not set — AI dedup + industry classification disabled");
                        }

                        // ── Handlers ──────────────────────────────────────────────────────────
                        ManagersHandler      managersHandler      = new ManagersHandler(managerService, vertx, jwtAuth)
                                                                    .withDiscovery(discoveryService);
                        ReportsHandler       reportsHandler       = new ReportsHandler(reportService);
                        /*
                          JOB TITLE ALIASES. Null when there is no Anthropic key, like every other
                          AI-backed job here, and the endpoints then answer 503 rather than
                          pretending. The alias STORE and the housing trigger are in the database
                          and work regardless: a deployment with no key still houses titles, still
                          honours decisions already made, and simply cannot propose new ones.
                        */
                        final org.werkpages.repository.JobTitleAliasRepository jobTitleAliasRepo =
                            new org.werkpages.repository.JobTitleAliasRepository(Database.getPool());
                        final org.werkpages.service.JobTitleAliasService jobTitleAliasService =
                            anthropicClient == null ? null
                            : new org.werkpages.service.JobTitleAliasService(
                                  jobTitleAliasRepo, aiBudgetRepo, anthropicClient);

                        AdminHandler         adminHandler         = new AdminHandler(adminService, deduplicationJob, industryJob, roleService)
                                                                    .withCompanyStats(companyStatsRebuilder)
                                                                    .withJobTitleAliases(jobTitleAliasService)
                                                                    .withAnalyticsReadiness(analyticsReadinessService)
                                                                    .withDiscovery(discoveryService);
                        NotificationsHandler notificationsHandler = new NotificationsHandler(notifService);
                        ResumesHandler       resumesHandler       = new ResumesHandler(resumeService);
                        IndustriesHandler    industriesHandler    = new IndustriesHandler(industryService);
                        InterviewsHandler    interviewsHandler    = new InterviewsHandler(interviewService, jwtAuth);
                        CompanyRatingsHandler companyRatingsHandler = new CompanyRatingsHandler(companyReviewService);
                        ProofChallengeService proofChallengeService = new ProofChallengeService(proofChallengeRepo, userRepo);
                        ProofChallengesHandler proofChallengesHandler = new ProofChallengesHandler(proofChallengeService, adminService);

                        /*
                          Role-aware moderation (Rev 268 phase 4C).

                          Deliberately NOT behind ROLE_AWARE_SUBMISSION_ENABLED. The manager merge
                          creates role conflicts and holds ratings whether or not public
                          role-aware submission is switched on, so a queue can exist while the flag
                          is off - and a queue nobody can clear is worse than no queue. The
                          authorization is in the service, not here.
                        */
                        ModerationService      moderationService = new ModerationService(Database.getPool(), adminService);
                        ModerationHandler      moderationHandler = new ModerationHandler(moderationService);
                        // The profile endpoint reports the workplace rating beside the manager one.
                        managerService.setCompanyReviewRepo(companyReviewRepo);

                        routerFactory.addHandlerByOperationId("getManagers",           managersHandler::handleGetManagers);
                        routerFactory.addHandlerByOperationId("searchManagers",        managersHandler::handleSearchManagers);
                        routerFactory.addHandlerByOperationId("identifyManager",      managersHandler::handleIdentifyManager);
                        routerFactory.addHandlerByOperationId("getSelectableEmployments", managersHandler::handleSelectableEmployments);
                        routerFactory.addHandlerByOperationId("rateWithRole",         managersHandler::handleRateWithRole);
                        routerFactory.addHandlerByOperationId("autosaveRoleClaim",    managersHandler::handleAutosaveRoleClaim);
                        routerFactory.addHandlerByOperationId("getManagerById",        managersHandler::handleGetManagerById);
                        routerFactory.addHandlerByOperationId("createManager",         managersHandler::handleCreateManager);
                        routerFactory.addHandlerByOperationId("updateManager",         managersHandler::handleUpdateManager);
                        routerFactory.addHandlerByOperationId("createManagerReview",   managersHandler::handleCreateManagerReview);
                        routerFactory.addHandlerByOperationId("getManagerReviews",         managersHandler::handleGetManagerReviews);
                        routerFactory.addHandlerByOperationId("getManagerCareerSegments", managersHandler::handleGetManagerCareerSegments);
                        routerFactory.addHandlerByOperationId("updateManagerReview",   managersHandler::handleUpdateReview);
                        routerFactory.addHandlerByOperationId("deleteManagerReview",   managersHandler::handleDeleteManagerReview);
                        routerFactory.addHandlerByOperationId("unlinkManagerReview",   managersHandler::handleUnlinkManagerReview);
                        routerFactory.addHandlerByOperationId("replaceManagerReview",  managersHandler::handleReplaceManagerReview);
                        routerFactory.addHandlerByOperationId("getMyReviews",          managersHandler::handleGetMyReviews);
                        routerFactory.addHandlerByOperationId("getMySubmittedManagers", managersHandler::handleGetMySubmittedManagers);
                        routerFactory.addHandlerByOperationId("hasContributed",         managersHandler::handleHasContributed);

                        /*
                          The contributor's own unfinished ratings (V110). Private to the account
                          that wrote them: nothing here is reachable by moderation, and no route
                          takes an owner or a draft token.
                        */
                        ContributionDraftHandler draftsHandler = new ContributionDraftHandler(
                            new org.werkpages.service.ContributionDraftService(
                                new org.werkpages.repository.ContributionDraftRepository(
                                    // getPool, not getClient: this repository opens a transaction
                                    // to resolve a write, and getClient hides the pool by design.
                                    Database.getPool()),
                                userRepo));
                        routerFactory.addHandlerByOperationId("listMyDrafts",           draftsHandler::handleListDrafts);
                        routerFactory.addHandlerByOperationId("saveMyDraft",            draftsHandler::handleSaveDraft);
                        routerFactory.addHandlerByOperationId("getMyDraft",             draftsHandler::handleGetDraft);
                        routerFactory.addHandlerByOperationId("discardMyDraft",         draftsHandler::handleDiscardDraft);
                        routerFactory.addHandlerByOperationId("reportManager",         reportsHandler::handleReportManager);
                        routerFactory.addHandlerByOperationId("adminListReports",      reportsHandler::handleListReports);
                        routerFactory.addHandlerByOperationId("adminResolveReport",    reportsHandler::handleResolveReport);
                        routerFactory.addHandlerByOperationId("getStats",               managersHandler::handleGetStats);
                        routerFactory.addHandlerByOperationId("getCompanyListing",      managersHandler::handleGetCompanyListing);
                        routerFactory.addHandlerByOperationId("getCompanyProfile",      managersHandler::handleGetCompanyProfile);
                        routerFactory.addHandlerByOperationId("getCompanyBySlug",       managersHandler::handleGetCompanyBySlug);
                        routerFactory.addHandlerByOperationId("getIndustryListing",     industriesHandler::handleGetIndustryListing);
                        routerFactory.addHandlerByOperationId("getIndustryProfile",     industriesHandler::handleGetIndustryProfile);
                        routerFactory.addHandlerByOperationId("getCompanyInterviews",   interviewsHandler::handleGetCompanyInterviews);
                        routerFactory.addHandlerByOperationId("listCompanyInterviews",  interviewsHandler::handleListCompanyInterviews);
                        routerFactory.addHandlerByOperationId("captureInterviewDraft",  interviewsHandler::handleCaptureInterviewDraft);
                        routerFactory.addHandlerByOperationId("autosaveInterview",  interviewsHandler::handleAutosave);
                        routerFactory.addHandlerByOperationId("createInterviewReview",  interviewsHandler::handleCreateInterviewReview);
                        routerFactory.addHandlerByOperationId("deleteInterviewReview",  interviewsHandler::handleDeleteInterviewReview);
                        routerFactory.addHandlerByOperationId("updateInterviewReview",  interviewsHandler::handleUpdateInterviewReview);
                        routerFactory.addHandlerByOperationId("hasInterviewContributed", interviewsHandler::handleHasInterviewContributed);
                        routerFactory.addHandlerByOperationId("getIndustryInterviewAverages", interviewsHandler::handleGetIndustryInterviewAverages);

                        // Company ratings. Every operationId in the spec must be routed or the
                        // router factory refuses to boot, which is why these three go in together.
                        routerFactory.addHandlerByOperationId("submitCompanyRating", companyRatingsHandler::handleSubmit);
                        routerFactory.addHandlerByOperationId("captureCompanyRatingDraft", companyRatingsHandler::handleCaptureDraft);
                        routerFactory.addHandlerByOperationId("autosaveCompanyRating", companyRatingsHandler::handleAutosave);
                        routerFactory.addHandlerByOperationId("getMyCompanyRating",  companyRatingsHandler::handleGetMine);
                        routerFactory.addHandlerByOperationId("listCompanyRatings",   companyRatingsHandler::handleList);

                        // Proof of work. Every operationId in the spec must be routed here or
                        // OpenAPI3RouterFactory refuses to start, which is the behaviour that
                        // keeps the spec and the server from drifting apart.
                        routerFactory.addHandlerByOperationId("getMyProofChallenge",          proofChallengesHandler::handleGetMine);
                        routerFactory.addHandlerByOperationId("submitProofEvidence",          proofChallengesHandler::handleSubmitEvidence);
                        routerFactory.addHandlerByOperationId("adminGetProofChallenges",      proofChallengesHandler::handleAdminList);
                        routerFactory.addHandlerByOperationId("adminResolveProofChallenge",   proofChallengesHandler::handleAdminResolve);
                        routerFactory.addHandlerByOperationId("adminListHighProfileFigures",  proofChallengesHandler::handleListFigures);
                        routerFactory.addHandlerByOperationId("adminGhostCreationStatus", adminHandler::handleGhostCreationStatus);
                        // ── the manager-discovery admin surface ──────────────
                        routerFactory.addHandlerByOperationId("recordSearchObservation", managersHandler::handleObserve);
                        routerFactory.addHandlerByOperationId("adminDiscoveryQueue", adminHandler::handleDiscoveryQueue);
                        routerFactory.addHandlerByOperationId("adminDiscoveryCandidate", adminHandler::handleDiscoveryCandidate);
                        routerFactory.addHandlerByOperationId("adminDiscoveryMetrics", adminHandler::handleDiscoveryMetrics);
                        routerFactory.addHandlerByOperationId("adminDiscoveryLockCandidate", adminHandler::handleDiscoveryLock);
                        routerFactory.addHandlerByOperationId("adminDiscoveryUnlockCandidate", adminHandler::handleDiscoveryUnlock);
                        routerFactory.addHandlerByOperationId("adminDiscoveryPublishCandidate", adminHandler::handleDiscoveryPublish);
                        routerFactory.addHandlerByOperationId("adminDiscoveryDismissCandidate", adminHandler::handleDiscoveryDismiss);
                        routerFactory.addHandlerByOperationId("adminDiscoveryCorrectCandidate", adminHandler::handleDiscoveryCorrect);
                        routerFactory.addHandlerByOperationId("adminDiscoveryEditCandidateRole", adminHandler::handleDiscoveryEditRole);
                        routerFactory.addHandlerByOperationId("adminDiscoveryReorderCandidateRoles", adminHandler::handleDiscoveryReorderRoles);
                        routerFactory.addHandlerByOperationId("adminDiscoveryAssociateCandidate", adminHandler::handleDiscoveryAssociate);
                        routerFactory.addHandlerByOperationId("adminDiscoveryCombineCandidate", adminHandler::handleDiscoveryCombine);
                        routerFactory.addHandlerByOperationId("adminDiscoveryUncombineCandidate", adminHandler::handleDiscoveryUncombine);
                        routerFactory.addHandlerByOperationId("adminDiscoverySplitCandidate", adminHandler::handleDiscoverySplit);
                        routerFactory.addHandlerByOperationId("adminDiscoverySuppressIdentity", adminHandler::handleDiscoverySuppress);
                        routerFactory.addHandlerByOperationId("adminListUnlistedTitles",  adminHandler::handleListUnlistedTitles);
                        routerFactory.addHandlerByOperationId("adminPromoteTitle",        adminHandler::handlePromoteTitle);
                        routerFactory.addHandlerByOperationId("adminAddHighProfileFigure",    proofChallengesHandler::handleAddFigure);
                        routerFactory.addHandlerByOperationId("adminRemoveHighProfileFigure", proofChallengesHandler::handleRemoveFigure);
                        routerFactory.addHandlerByOperationId("deleteCompanyRating", companyRatingsHandler::handleDelete);
                        routerFactory.addHandlerByOperationId("getManagerBySlug",       managersHandler::handleGetManagerBySlug);
                        routerFactory.addHandlerByOperationId("getCompanies",           managersHandler::handleGetCompanies);
                        routerFactory.addHandlerByOperationId("createCompany",           managersHandler::handleCreateCompany);
                        routerFactory.addHandlerByOperationId("suggestCompanyLocations", managersHandler::handleSuggestCompanyLocations);
                        routerFactory.addHandlerByOperationId("suggestCompanies",       managersHandler::handleSuggestCompanies);
                        routerFactory.addHandlerByOperationId("getGeo",                 managersHandler::handleGetGeo);
                        routerFactory.addHandlerByOperationId("getSimilarManagers",     managersHandler::handleGetSimilarManagers);
                        routerFactory.addHandlerByOperationId("findOrCreateManager",    managersHandler::handleFindOrCreate);
                        routerFactory.addHandlerByOperationId("createGhostManager",     managersHandler::handleCreateGhostManager);
                        routerFactory.addHandlerByOperationId("captureAnonymousSearch", managersHandler::handleAnonymousCapture);
                        routerFactory.addHandlerByOperationId("createDropOffDraft",      managersHandler::handleDropOffDraft);
                        routerFactory.addHandlerByOperationId("createDropOffReview",     managersHandler::handleDropOffReview);
                        routerFactory.addHandlerByOperationId("autosaveManagerReview",     managersHandler::handleAutosaveReview);
                        routerFactory.addHandlerByOperationId("createManagerEditRequest", managersHandler::handleCreateEditRequest);
                        routerFactory.addHandlerByOperationId("getManagerEmployments", managersHandler::handleGetEmployments);
                        routerFactory.addHandlerByOperationId("submitCareerEdit", managersHandler::handleCareerEdit);
                        routerFactory.addHandlerByOperationId("getEditChangeSet", adminHandler::handleEditChangeSet);
                        routerFactory.addHandlerByOperationId("getManagerPendingEdits",   managersHandler::handleGetPendingEditsForManager);
                        routerFactory.addHandlerByOperationId("getAdminPendingEdits",     adminHandler::handleGetPendingEdits);
                        routerFactory.addHandlerByOperationId("adminModerationSummary",             moderationHandler::handleSummary);
                        routerFactory.addHandlerByOperationId("adminModerationPendingEmployments",  moderationHandler::handlePendingEmployments);
                        routerFactory.addHandlerByOperationId("adminModerationEmploymentDetail",    moderationHandler::handleEmploymentDetail);
                        routerFactory.addHandlerByOperationId("adminModerationAcceptEmployment",    moderationHandler::handleAcceptEmployment);
                        routerFactory.addHandlerByOperationId("adminModerationRejectEmployment",    moderationHandler::handleRejectEmployment);
                        routerFactory.addHandlerByOperationId("adminModerationCorrectEmployment",   moderationHandler::handleCorrectEmployment);
                        routerFactory.addHandlerByOperationId("adminModerationReopenEmployment",    moderationHandler::handleReopenEmployment);
                        routerFactory.addHandlerByOperationId("adminModerationEmploymentHistory",   moderationHandler::handleEmploymentHistory);
                        routerFactory.addHandlerByOperationId("adminModerationConflicts",           moderationHandler::handleConflicts);
                        routerFactory.addHandlerByOperationId("adminModerationConflictDetail",      moderationHandler::handleConflictDetail);
                        routerFactory.addHandlerByOperationId("adminModerationResolveConflict",     moderationHandler::handleResolveConflict);
                        routerFactory.addHandlerByOperationId("adminModerationDetermineStatus",     moderationHandler::handleDetermineEmploymentStatus);
                        routerFactory.addHandlerByOperationId("adminModerationLinkClaim",           moderationHandler::handleLinkClaim);
                        routerFactory.addHandlerByOperationId("adminModerationMergeRoles",          moderationHandler::handleMergeRoles);
                        routerFactory.addHandlerByOperationId("adminGetAiProcessing",               moderationHandler::handleGetAiProcessing);
                        routerFactory.addHandlerByOperationId("adminSetAiProcessing",               moderationHandler::handleSetAiProcessing);
                        routerFactory.addHandlerByOperationId("adminModerationHeldRatings",         moderationHandler::handleHeldRatings);
                        routerFactory.addHandlerByOperationId("adminModerationPublishHeldRating",   moderationHandler::handlePublishHeldRating);
                        routerFactory.addHandlerByOperationId("approveManagerEdit",       adminHandler::handleApproveEdit);
                        routerFactory.addHandlerByOperationId("rejectManagerEdit",        adminHandler::handleRejectEdit);
                        routerFactory.addHandlerByOperationId("adminGetReviews",          adminHandler::handleGetReviews);
                        routerFactory.addHandlerByOperationId("adminDeleteReview",        adminHandler::handleDeleteReview);
                        routerFactory.addHandlerByOperationId("getAdminUsers",            adminHandler::handleGetUsers);
                        routerFactory.addHandlerByOperationId("getAdminBannedUsers",      adminHandler::handleGetBannedUsers);
                        routerFactory.addHandlerByOperationId("banUser",                  adminHandler::handleBanUser);
                        routerFactory.addHandlerByOperationId("unbanUser",                adminHandler::handleUnbanUser);
                        routerFactory.addHandlerByOperationId("adminRevokeUserSessions", adminHandler::handleRevokeUserSessions);
                        routerFactory.addHandlerByOperationId("getAdminCapturedDrafts",    adminHandler::handleGetCapturedDrafts);
                        routerFactory.addHandlerByOperationId("markCapturedDraftReviewed", adminHandler::handleMarkDraftReviewed);
                        routerFactory.addHandlerByOperationId("publishCapturedDraft",      adminHandler::handlePublishDraft);
                        routerFactory.addHandlerByOperationId("getAdminGhostManagers",    adminHandler::handleGetGhostManagers);
                        routerFactory.addHandlerByOperationId("markGhostManagerReviewed", adminHandler::handleMarkGhostReviewed);
                        routerFactory.addHandlerByOperationId("getAdminPendingManagers",  adminHandler::handleGetPendingManagers);
                        routerFactory.addHandlerByOperationId("listSlugReclaimCandidates", adminHandler::handleListSlugReclaimCandidates);
                        routerFactory.addHandlerByOperationId("reclaimManagerSlug",        adminHandler::handleReclaimManagerSlug);
                        routerFactory.addHandlerByOperationId("previewApprovalSlug",      adminHandler::handlePreviewApprovalSlug);
                        routerFactory.addHandlerByOperationId("approvePendingManager",    adminHandler::handleApprovePendingManager);
                        routerFactory.addHandlerByOperationId("rejectPendingManager",     adminHandler::handleRejectPendingManager);
                        routerFactory.addHandlerByOperationId("adminEditManager",          adminHandler::handleAdminEditManager);
                        routerFactory.addHandlerByOperationId("adminDeleteManager",       adminHandler::handleDeleteManager);
                        routerFactory.addHandlerByOperationId("mergeManagers",            adminHandler::handleMergeManagers);
                        routerFactory.addHandlerByOperationId("previewManagerMerge",      adminHandler::handlePreviewManagerMerge);
                        routerFactory.addHandlerByOperationId("adminListCompanies",       adminHandler::handleListCompanies);
                        routerFactory.addHandlerByOperationId("adminPendingCompanies",   adminHandler::handlePendingCompanies);
                        routerFactory.addHandlerByOperationId("adminDecidePendingCompany", adminHandler::handleDecidePendingCompany);
                        routerFactory.addHandlerByOperationId("adminRenameCompany",       adminHandler::handleRenameCompany);
                        routerFactory.addHandlerByOperationId("adminMergeCompanies",      adminHandler::handleMergeCompanies);
                        routerFactory.addHandlerByOperationId("previewCompanyMerge",      adminHandler::handlePreviewCompanyMerge);
                        routerFactory.addHandlerByOperationId("undoCompanyMerge",         adminHandler::handleUndoCompanyMerge);
                        routerFactory.addHandlerByOperationId("setCompanyParent",         adminHandler::handleSetCompanyParent);
                        routerFactory.addHandlerByOperationId("removeCompanyParent",      adminHandler::handleRemoveCompanyParent);
                        routerFactory.addHandlerByOperationId("getMergeSuggestions",      adminHandler::handleGetMergeSuggestions);
                        routerFactory.addHandlerByOperationId("dismissMergeSuggestion",   adminHandler::handleDismissMergeSuggestion);
                        routerFactory.addHandlerByOperationId("triggerDeduplication",     adminHandler::handleTriggerDeduplication);
                        routerFactory.addHandlerByOperationId("classifyIndustries",       adminHandler::handleClassifyIndustries);
                        routerFactory.addHandlerByOperationId("suggestRoles",             adminHandler::handleSuggestRoles);
                        routerFactory.addHandlerByOperationId("listRoleAliases",          adminHandler::handleListRoleAliases);
                        routerFactory.addHandlerByOperationId("classifyRoles",            adminHandler::handleClassifyRoles);
                        routerFactory.addHandlerByOperationId("nearestRoleTitles",        adminHandler::handleNearestRoleTitles);

                        // ── job title aliases: the model proposes, an admin decides ──────────
                        routerFactory.addHandlerByOperationId("listJobTitleAliases",      adminHandler::handleListJobTitleAliases);
                        routerFactory.addHandlerByOperationId("resolveJobTitleAliases",   adminHandler::handleResolveJobTitleAliases);
                        routerFactory.addHandlerByOperationId("refreshJobTitleAliases",   adminHandler::handleRefreshJobTitleAliases);
                        routerFactory.addHandlerByOperationId("previewJobTitleAlias",     adminHandler::handlePreviewJobTitleAlias);
                        routerFactory.addHandlerByOperationId("decideJobTitleAlias",      adminHandler::handleDecideJobTitleAlias);
                        routerFactory.addHandlerByOperationId("applyJobTitleAlias",       adminHandler::handleApplyJobTitleAlias);
                        routerFactory.addHandlerByOperationId("retireJobTitleAlias",      adminHandler::handleRetireJobTitleAlias);
                        routerFactory.addHandlerByOperationId("jobTitleAliasApplications", adminHandler::handleJobTitleAliasApplications);
                        routerFactory.addHandlerByOperationId("setRoleAlias",             adminHandler::handleSetRoleAlias);
                        routerFactory.addHandlerByOperationId("adminCreateCareerEntry",   adminHandler::handleCreateCareerEntry);
                        routerFactory.addHandlerByOperationId("adminUpdateCareerEntry",   adminHandler::handleUpdateCareerEntry);
                        routerFactory.addHandlerByOperationId("adminDeleteCareerEntry",   adminHandler::handleDeleteCareerEntry);
                        routerFactory.addHandlerByOperationId("adminResolveCareerStage",  adminHandler::handleResolveCareerStage);
                        routerFactory.addHandlerByOperationId("getAdminCountryStats",     adminHandler::handleGetCountryStats);
                        routerFactory.addHandlerByOperationId("getAdminGrowthStats",      adminHandler::handleGetGrowthStats);

                        // ── analytics readiness: can this data be sold, and to whom ──────────
                        routerFactory.addHandlerByOperationId("analyticsReadinessOverview",
                            adminHandler::handleAnalyticsReadinessOverview);
                        routerFactory.addHandlerByOperationId("analyticsReadinessDimension",
                            adminHandler::handleAnalyticsReadinessDimension);
                        routerFactory.addHandlerByOperationId("analyticsReadinessMaturity",
                            adminHandler::handleAnalyticsReadinessMaturity);
                        routerFactory.addHandlerByOperationId("analyticsReadinessHistory",
                            adminHandler::handleAnalyticsReadinessHistory);
                        routerFactory.addHandlerByOperationId("analyticsReadinessBenchmark",
                            adminHandler::handleAnalyticsReadinessBenchmark);
                        routerFactory.addHandlerByOperationId("analyticsReadinessCriteria",
                            adminHandler::handleAnalyticsReadinessCriteria);
                        routerFactory.addHandlerByOperationId("analyticsReadinessUpdateCriterion",
                            adminHandler::handleAnalyticsReadinessUpdateCriterion);
                        routerFactory.addHandlerByOperationId("analyticsReadinessPrivacy",
                            adminHandler::handleAnalyticsReadinessPrivacy);
                        routerFactory.addHandlerByOperationId("analyticsReadinessSnapshot",
                            adminHandler::handleAnalyticsReadinessSnapshot);
                        // The optional recovery tool. Normal accuracy needs neither of these.
                        routerFactory.addHandlerByOperationId("maintainCompanyStats", adminHandler::handleCompanyStatsMaintain);
                        routerFactory.addHandlerByOperationId("rebuildCompanyStats",  adminHandler::handleCompanyStatsRebuild);
                        routerFactory.addHandlerByOperationId("getMyResume",         resumesHandler::handleGetResume);
                        routerFactory.addHandlerByOperationId("saveMyResume",        resumesHandler::handleSaveResume);
                        routerFactory.addHandlerByOperationId("getResumePrefill",    resumesHandler::handleGetPrefill);
                        routerFactory.addHandlerByOperationId("getNotifications",             notificationsHandler::handleGetNotifications);
                        routerFactory.addHandlerByOperationId("getNotificationsUnreadCount",  notificationsHandler::handleGetUnreadCount);
                        routerFactory.addHandlerByOperationId("markAllNotificationsRead",     notificationsHandler::handleMarkAllAsRead);
                        routerFactory.addHandlerByOperationId("markNotificationRead",         notificationsHandler::handleMarkAsRead);
                        
                        
                        // One instance, shared by the security handler and AuthHandler, so
                        // the lifetimes and the product scope cannot drift between the code that
                        // issues sessions and the code that validates them.
                        org.werkpages.repository.SessionRepository sessionRepo =
                            new org.werkpages.repository.SessionRepository(
                                org.werkpages.db.Database.getPool(),
                                org.werkpages.repository.SessionRepository.Product.WERKPAGES);

                        AuthHandler authHandler = new AuthHandler(
                            userRepo,
                            new org.werkpages.repository.OAuthTransactionRepository(
                                org.werkpages.db.Database.getPool()),
                            secrets.auth0Domain,          // original tenant domain — /dbconnections/signup and /oauth/token must use this, not the custom domain
                            secrets.auth0ClientId,
                            secrets.auth0ClientSecret,
                            secrets.auth0Audience,
                            secrets.turnstileSecretKey,
                            vertx
                        );
                        /*
                          Said out loud, because the previous state of this was silent and wrong: the
                          secret was loaded and never read, so "TURNSTILE_SECRET_KEY is set" and
                          "CAPTCHAs are checked" were different facts and nothing in the logs
                          distinguished them. See TurnstileVerifier for why no endpoint requires a
                          token yet.
                        */
                        System.out.println(authHandler.captchaVerificationEnabled()
                            ? "✓ Turnstile verification configured (no endpoint requires a token yet)"
                            : "• Turnstile verification not configured");
                        routerFactory.addHandlerByOperationId("checkUsername",     authHandler::handleCheckUsername);
                        // Without this the callback refuses rather than falling back to an
                        // unverified decode. Fail closed, deliberately.
                        authHandler.setIdTokenValidator(idTokenValidator);
                        authHandler.setSessionRepository(sessionRepo);
                        /*
                          Recovery, and the only place a mail sender is chosen.

                          MailSenders.fromEnvironment returns the RECORDING sender unless outbound
                          mail is explicitly switched on, so a local run and every test produce a
                          console line instead of a billed Mailgun call to a real person's inbox.

                          Mailgun because it is already the provider: Auth0 sends this product's
                          verification and password-reset mail through a Mailgun SMTP
                          configuration, and a second provider would mean two sending reputations
                          and two sets of DNS records for no benefit.
                        */
                        authHandler.setAccountRecoveryService(
                            new org.werkpages.service.AccountRecoveryService(
                                org.werkpages.db.Database.getPool(),
                                org.werkpages.rest.mail.MailSenders.fromEnvironment(vertx),
                                userRepo,
                                "WerkPages",
                                ApiOrigins.allowedOriginPattern(
                                    org.werkpages.config.AppEnv.current().isProduction())
                                    + "/signin"));
                        // Administrative revocation lives in AdminService; without this the ban
                        // records itself and reports zero sessions ended, which would be a lie by
                        // omission on the one action that is supposed to take effect immediately.
                        adminService.setSessionRepository(sessionRepo);
                        routerFactory.addHandlerByOperationId("socialAuthStart",   authHandler::handleStart);
                        routerFactory.addHandlerByOperationId("socialAuthCallback",authHandler::handleCallback);
                        routerFactory.addHandlerByOperationId("me",                authHandler::handleMe);
                        routerFactory.addHandlerByOperationId("signout",           authHandler::handleSignout);
                        routerFactory.addHandlerByOperationId("listMySessions",    authHandler::handleListMySessions);
                        routerFactory.addHandlerByOperationId("revokeMySessions",  authHandler::handleRevokeMySessions);
                        routerFactory.addHandlerByOperationId("recoverAccount",    authHandler::handleRecoverAccount);
                        routerFactory.addHandlerByOperationId("completeProfile",   authHandler::handleCompleteProfile);
                        routerFactory.addHandlerByOperationId("deleteMe",          authHandler::handleDeleteMe);
                        
                        /*
                          Authentication now lives in RequestAuthenticator, which is a class rather
                          than a lambda for one reason: as a lambda in the middle of this method it
                          was the most security-critical code in the product and the only code no
                          test could construct. It behaves identically, and the cron credential is
                          unchanged and still checked first.
                        */
                        routerFactory.addSecurityHandler("bearerAuth",
                            new RequestAuthenticator(secrets.cronSecret, sessionRepo::touch, jwtAuth));
                        Router apiRouter = routerFactory.getRouter();
                        Router router    = Router.router(vertx);

                        /*
                          ON THE SUB-ROUTER, which is the half that was missing.

                          The security handler runs on apiRouter, so its failures never reached the
                          main router's failure handler below - an anonymous request to an admin
                          endpoint answered 401 correctly and wrote a bare
                          "SEVERE: Unhandled exception in router" every single time, from Vert.x's
                          own logger, with no method, no path and no stack trace.
                        */
                        RouterFailureLogging.install(apiRouter, "api");

                        // 64 KB body size limit — applied before the API sub-router
                        router.route().handler(BodyHandler.create().setBodyLimit(65_536L));

                        Set<String> allowedHeaders = new HashSet<>();
                        allowedHeaders.add("Authorization");
                        allowedHeaders.add("Content-Type");
                        allowedHeaders.add("Accept");
                        allowedHeaders.add("Cookie");

                        Set<HttpMethod> allowedMethods = new HashSet<>();
                        allowedMethods.add(HttpMethod.GET);
                        allowedMethods.add(HttpMethod.POST);
                        allowedMethods.add(HttpMethod.PUT);
                        allowedMethods.add(HttpMethod.DELETE);
                        allowedMethods.add(HttpMethod.OPTIONS);

                        // CORS — updated to production domain
                        // Dev origin is 8081 — it must track the Vite dev server port in
                        // werkpages/vite.config.ts, which moved off 8080 so RateMyManagers'
                        // frontend can run alongside this one.
                        // One definition, tested: see AuthTokenUtils.allowedOriginPattern.
                        String allowedOrigin = ApiOrigins
                            .allowedOriginPattern(org.werkpages.config.AppEnv.current().isProduction());
                        
                        router.route().handler(
                            CorsHandler.create(allowedOrigin)
                                .allowedHeaders(allowedHeaders)
                                .allowedMethods(allowedMethods)
                                .allowCredentials(true)
                        );

                        // Rate limiting — applied in order before the API sub-router
                        // Production values. Locally every browser tab, curl and Playwright run
                        // shares 127.0.0.1, so a test suite alone exhausts the global budget and
                        // the app starts 429ing mid-browse — indistinguishable from a real outage.
                        // RATE_LIMIT_MULTIPLIER scales all three for local dev; unset means 1x.
                        int rateMultiplier = rateLimitMultiplier();
                        RateLimitHandler globalLimiter = new RateLimitHandler(200 * rateMultiplier, 60_000); // 200 req/min per IP
                        RateLimitHandler authLimiter   = new RateLimitHandler(10  * rateMultiplier, 60_000); // 10 req/min  per IP on auth mutations
                        RateLimitHandler writeLimiter  = new RateLimitHandler(30  * rateMultiplier, 60_000); // 30 req/min  per IP on writes

                        router.route().handler(globalLimiter::handle);
                        // Only apply the strict auth limiter to mutation endpoints (signin/signup/signout).
                        // GET /api/auth/me is a lightweight session check — leave it on the global limiter only.
                        router.post("/api/auth/*").handler(authLimiter::handle);
                        router.post("/api/*").handler(writeLimiter::handle);
                        router.put("/api/*").handler(writeLimiter::handle);
                        router.delete("/api/*").handler(writeLimiter::handle);

                        // Security headers
                        router.route().handler(secCtx -> {
                            secCtx.response()
                                .putHeader("X-Content-Type-Options", "nosniff")
                                .putHeader("X-Frame-Options", "DENY")
                                .putHeader("X-XSS-Protection", "0")
                                .putHeader("Referrer-Policy", "strict-origin-when-cross-origin");
                            boolean isProd = org.werkpages.config.AppEnv.current().isProduction();
                            if (isProd) {
                                secCtx.response().putHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
                            }
                            secCtx.next();
                        });

                        /*
                          Log EVERY failure that reaches the router, including the ones errorHandler
                          never sees.

                          router.errorHandler(500, ...) below only runs when the failure can still
                          be turned into a response. An exception raised AFTER the response has
                          ended - the shape that async work following a 202 produces - skips it
                          entirely, and Vert.x logs a bare "Unhandled exception in router" with no
                          method, no path and no stack trace.

                          That happened in production and cost an evening: one SEVERE line, nothing
                          to tie it to a request, nothing to debug. This runs first, logs what is
                          actually needed, and does not interfere with the response handling below.
                        */
                        RouterFailureLogging.install(router, "root");

                        router.errorHandler(500, ctx -> {
                            Throwable t = ctx.failure();
                            if (t != null) {
                                System.err.println("Unhandled 500 on " + ctx.request().method() + " " + ctx.request().path());
                                t.printStackTrace(System.err);
                            }
                            if (!ctx.response().ended()) {
                                ctx.response().setStatusCode(500).putHeader("Content-Type", "application/json")
                                    .end("{\"error\":\"internal_error\",\"message\":\"An unexpected error occurred.\"}");
                            }
                        });

                        /*
                          Optional authentication.

                          Most read endpoints declare `security: []` so anonymous visitors can read
                          the site, which also means the bearerAuth handler never runs on them and
                          nothing knows who is asking - even when a signed-in person is asking.
                          That was fine while every rating was public. It stopped being fine once a
                          rating could be withheld: the author of a held rating saw an empty page
                          where their own contribution should be, and an admin had to moderate by
                          reading the queue and the profile side by side.

                          So: verify a token when one is offered, identify the caller, and never
                          require it. The token is verified, not merely decoded - trusting an
                          unverified subject here would let anyone claim to be an admin by editing
                          a cookie.
                         */
                        router.route("/api/*").handler(routingContext -> {
                            if (routingContext.get("auth0Id") != null) { routingContext.next(); return; }
                            String token = null;
                            String authHeader = routingContext.request().getHeader("Authorization");
                            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                                token = authHeader.substring(7);
                            } else {
                                String cookieHeader = routingContext.request().getHeader("Cookie");
                                if (cookieHeader != null) {
                                    for (String part : cookieHeader.split(";")) {
                                        String trimmed = part.trim();
                                        if (trimmed.startsWith("auth_token=")) {
                                            token = trimmed.substring("auth_token=".length());
                                            break;
                                        }
                                    }
                                }
                            }
                            if (token == null) { routingContext.next(); return; }
                            final String finalToken = token;
                            jwtAuth.authenticate(new JsonObject().put("token", finalToken), res -> {
                                if (res.succeeded()) {
                                    try {
                                        routingContext.put("auth0Id",
                                            com.auth0.jwt.JWT.decode(finalToken).getSubject());
                                    } catch (Exception ignored) {}
                                }
                                // A bad or expired token is not an error on a public route. It just
                                // means we carry on not knowing who this is.
                                routingContext.next();
                            });
                        });

                        router.mountSubRouter("/", apiRouter);

                        boolean isProdEnv = org.werkpages.config.AppEnv.current().isProduction();
                        if (!isProdEnv) {
                            router.route("/swagger/*")
                                .handler(StaticHandler.create().setCachingEnabled(false).setWebRoot("swagger"));
                            router.route("/swagger/webjars/*")
                                .handler(StaticHandler.create().setCachingEnabled(false).setWebRoot("META-INF/resources/webjars"));
                            router.get("/")
                                .handler(ctx -> ctx.response().putHeader("Location", "/swagger/index.html").setStatusCode(302).end());
                            router.get("/openapi.yaml")
                                .handler(ctx -> ctx.response().putHeader("Content-Type", "application/yaml").sendFile("openapi.yaml"));
                        }
                        router.get("/logo.png")
                            .handler(ctx -> ctx.response()
                                .putHeader("Content-Type", "image/png")
                                .putHeader("Cache-Control", "public, max-age=86400")
                                .sendFile("logo.png"));

                        router.get("/sitemap.xml").handler(ctx ->
                            sitemapService.generate()
                                .onSuccess(xml -> ctx.response()
                                    .putHeader("Content-Type", "application/xml; charset=UTF-8")
                                    .putHeader("Cache-Control", "public, max-age=3600")
                                    .end(xml))
                                .onFailure(err -> {
                                    System.err.println("Sitemap generation failed: " + err.getMessage());
                                    ctx.fail(500);
                                })
                        );

                        // Defaults to 8888, unchanged from what production has always used.
                        // HTTP_PORT overrides it wherever the two backends share a host or network
                        // namespace — local dev for certain, and production too if the containers
                        // publish 8888 straight onto the EC2 host rather than remapping it.
                        int httpPort = Integer.parseInt(
                            System.getenv().getOrDefault("HTTP_PORT", "8888"));

                        vertx.createHttpServer()
                            .requestHandler(router)
                            .listen(httpPort)
                            .onSuccess(server -> System.out.println("✓ HTTP server started on port " + httpPort))
                            .onFailure(err -> org.werkpages.db.Database.failFast("Failed to start server", err));

                        startCorpusDiagnosticsListener(vertx);

                        }); // end Database.init onReady
                    } else {
                        org.werkpages.db.Database.failFast("Failed to create RouterFactory",
                                                           routerFactoryAr.cause());
                    }
                });
            } else {
                /*
                  THE SAME SHRUG AS THE MIGRATION ONE, and it had already bitten us: an
                  unreachable JWKS at boot left the process alive with no HTTP server and no
                  retry, so every liveness check lied. Boot failures end the process.
                */
                org.werkpages.db.Database.failFast("Failed to fetch JWKS from Auth0", ar.cause());
            }
        });
    }
}