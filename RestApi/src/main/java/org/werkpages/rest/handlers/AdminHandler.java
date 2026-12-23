package org.werkpages.rest.handlers;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RoutingContext;

import org.werkpages.service.ManagerDiscoveryService;
import org.werkpages.service.AdminService;
import org.werkpages.service.DeduplicationJob;
import org.werkpages.service.IndustryClassificationJob;
import org.werkpages.service.CompanyStatsRebuilder;
import org.werkpages.service.RoleService;
import org.werkpages.service.JobTitleAliasService;

import java.util.UUID;

/**
 * Thin HTTP adapter for admin endpoints.
 * All business logic lives in {@link AdminService}.
 */
public class AdminHandler {

    private final AdminService              service;
    private final DeduplicationJob          deduplicationJob;
    private final IndustryClassificationJob industryJob;
    private final RoleService               roleService;
    /*
      Held like the other admin-triggered jobs. Optional: when it is absent the endpoints answer
      503 rather than pretending to have run, which is the same shape as the AI jobs above.
    */
    private CompanyStatsRebuilder           companyStats;
    /* Optional, like companyStats. See withJobTitleAliases. */
    private JobTitleAliasService            jobTitleAliases;

    public AdminHandler(AdminService service) {
        this(service, null, null);
    }

    public AdminHandler(AdminService service, DeduplicationJob deduplicationJob) {
        this(service, deduplicationJob, null);
    }

    public AdminHandler(AdminService service, DeduplicationJob deduplicationJob,
                        IndustryClassificationJob industryJob) {
        this(service, deduplicationJob, industryJob, null);
    }

    public AdminHandler(AdminService service, DeduplicationJob deduplicationJob,
                        IndustryClassificationJob industryJob, RoleService roleService) {
        this.service          = service;
        this.deduplicationJob = deduplicationJob;
        this.industryJob      = industryJob;
        this.roleService      = roleService;
    }

    /**
     * Wires the company-statistics maintenance job.
     *
     * <p>A setter rather than another constructor overload, because this class already has four of
     * them and the chain is the reason adding a dependency here is painful.
     */
    public AdminHandler withCompanyStats(CompanyStatsRebuilder companyStats) {
        this.companyStats = companyStats;
        return this;
    }

    /**
     * Wires job title alias resolution.
     *
     * <p>A setter for the same reason as the one above: four constructor overloads is already one
     * too many. Absent, the endpoints answer 503 rather than pretending to have run - which is the
     * state a deployment with no Anthropic key is in, and saying so is better than a silent nothing.
     */
    public AdminHandler withJobTitleAliases(JobTitleAliasService jobTitleAliases) {
        this.jobTitleAliases = jobTitleAliases;
        return this;
    }

    // ── POST /api/admin/company-stats/maintain ───────────────────────────────

    /**
     * "Run maintenance now."
     *
     * <p>The optional recovery tool, not a requirement. The projection is maintained by database
     * triggers on every write and repaired automatically every six hours; this exists for somebody
     * who wants that to happen immediately rather than within six hours.
     *
     * <p>It runs the SAME implementation as both of those - detect, record, repair, verify - and
     * contains no recount or orphan rule of its own. It cannot overlap the scheduled sweep or the
     * other backend's: they share a session advisory lock in the database, and a losing caller is
     * told so rather than queued behind the winner.
     */
    public void handleCompanyStatsMaintain(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (companyStats == null) {
                    ctx.response().setStatusCode(503).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("error", "Company statistics maintenance not configured").encode());
                    return;
                }
                companyStats.maintain()
                    .onSuccess(result -> ok(ctx, new JsonObject()
                        .put("ran", result.ran())
                        .put("driftFound", result.driftFound())
                        .put("companiesRepaired", result.companiesRepaired())
                        .put("stillDrifted", result.stillDrifted())
                        .put("summary", result.toString())))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/company-stats/rebuild ────────────────────────────────

    /**
     * Recompute every company, whether or not it looks wrong.
     *
     * <p>Exposed separately from maintenance on purpose. Maintenance is cheap, bounded and leaves
     * evidence; this walks every company and is the right answer only when the projection is
     * believed wrong in a way detection might share - after a restore, say. Reports how many rows
     * it wrote so the caller gets a definite result rather than a bare 200.
     */
    public void handleCompanyStatsRebuild(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (companyStats == null) {
                    ctx.response().setStatusCode(503).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("error", "Company statistics maintenance not configured").encode());
                    return;
                }
                companyStats.rebuild()
                    .onSuccess(written -> ok(ctx, new JsonObject()
                        .put("companiesWritten", written)))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/captured-drafts ───────────────────────────────────────

    public void handleGetCapturedDrafts(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 200);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getCapturedDrafts(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/captured-drafts/:draftId/reviewed ────────────────────

    public void handleMarkDraftReviewed(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long draftId;
        try {
            draftId = Long.parseLong(ctx.pathParam("draftId"));
        } catch (NumberFormatException e) {
            ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
               .end(new JsonObject().put("error", "Invalid draft id").encode());
            return;
        }
        service.markDraftReviewed(auth0Id, draftId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/captured-drafts/:draftId/publish ─────────────────────

    /**
     * Publishes a complete captured draft as a real rating belonging to nobody.
     *
     * <p>Error handling is the shared one, so the service's own message reaches the panel: a
     * refusal here says which answer the form is missing, and replacing that with a generic 400
     * would leave an admin looking at a button that does not work and no way to find out why.
     */
    public void handlePublishDraft(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long draftId;
        try {
            draftId = Long.parseLong(ctx.pathParam("draftId"));
        } catch (NumberFormatException e) {
            ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
               .end(new JsonObject().put("error", "Invalid draft id").encode());
            return;
        }
        service.publishCapturedDraft(auth0Id, draftId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/ghost-managers ────────────────────────────────────────

    /**
     * Whether automatic manager creation is paused, and the numbers behind it.
     *
     * <p>A circuit breaker nobody can see is indistinguishable from the feature quietly not
     * working: when it holds, searches fall back to the pending queue and no user is shown
     * anything unusual. This is where that becomes visible.
     */
    public void handleGhostCreationStatus(RoutingContext ctx) {
        service.ghostCreationStatus(ctx.get("auth0Id"))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── the curated job-title catalogue ──────────────────────────────────────
    //
    // The picker's "Not listed? Add <what you typed>" row keeps the wording and records nothing,
    // so a title nobody catalogued only ever reached the site by being submitted. These two are
    // the review and the write that were missing: job_titles could previously change only by
    // writing a migration, and V116 reserved source = 'promoted' for this.

    public void handleListUnlistedTitles(RoutingContext ctx) {
        int limit = parseIntParam(ctx.request().getParam("limit"), 50, 1, 200);
        service.listUnlistedTitles(ctx.get("auth0Id"), limit)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handlePromoteTitle(RoutingContext ctx) {
        io.vertx.core.json.JsonObject body = ctx.body() == null ? null : ctx.body().asJsonObject();
        if (body == null) { bad(ctx, "A title is required"); return; }
        service.promoteTitle(ctx.get("auth0Id"), body.getString("title"))
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handleGetGhostManagers(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 200);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getGhostManagers(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/ghost-managers/:managerId/mark-reviewed ──────────────

    public void handleMarkGhostReviewed(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        service.markGhostReviewed(auth0Id, managerId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/pending-managers ──────────────────────────────────────

    public void handleGetPendingManagers(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 200);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getPendingManagers(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/pending-managers/:managerId/approve ──────────────────

    /** Live managers on a suffixed slug whose plain name has since become free. */
    public void handleListSlugReclaimCandidates(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit = ctx.queryParam("limit").stream().findFirst()
            .map(v -> { try { return Integer.parseInt(v); } catch (Exception e) { return 50; } })
            .orElse(50);
        service.listSlugReclaimCandidates(auth0Id, Math.min(Math.max(limit, 1), 200))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /** Moves one manager onto the plain name, recording the URL it leaves behind. */
    public void handleReclaimManagerSlug(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        service.reclaimManagerSlug(auth0Id, managerId)
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /**
     * What approving this manager would do to its slug - asked before approving, not after.
     *
     * <p>Pending rows sit in the {@code -pending} namespace so they cannot squat on the name a
     * reader expects. Approval moves them onto it, unless somebody published is already there, in
     * which case it is a decision for an admin rather than something to resolve by appending a
     * company. This is what the panel reads to offer merge-or-rename.
     */
    public void handlePreviewApprovalSlug(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        service.previewApprovalSlug(auth0Id, managerId)
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handleApprovePendingManager(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        // An admin who resolved a slug conflict says which name to publish under; absent, the
        // service takes the clean one when it is free and otherwise leaves the row alone.
        JsonObject approvalBody = ctx.body() != null ? ctx.body().asJsonObject() : null;
        String requestedSlug = approvalBody != null ? approvalBody.getString("slug") : null;
        service.approvePendingManager(auth0Id, managerId, null, requestedSlug)
            .onSuccess(result -> {
                // Backfill logo if needed (resolved here since CompanyLogoUtils is in RestApi)
                if (result.getBoolean("_needsLogo", false)) {
                    String company = result.getString("_company");
                    String logo = CompanyLogoUtils.resolveLogoUrl(company);
                    if (logo != null) {
                        long mgId = result.getLong("_managerId");
                        // fire-and-forget via service is not available without DB access; handler calls repo directly
                        // The service handles this via approveManager which updates logo in ManagerRepository
                    }
                }
                ok(ctx, new JsonObject().put("success", true).put("message", "Manager approved"));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/pending-managers/:managerId/reject ───────────────────

    public void handleRejectPendingManager(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        JsonObject body = ctx.getBodyAsJson();
        // Two different questions. "reason" is free text the submitter reads; "category" is what
        // the backend acts on, and only "junk" costs them any confidence.
        String reason   = body != null ? body.getString("reason")   : null;
        String category = body != null ? body.getString("category") : null;
        service.rejectPendingManager(auth0Id, managerId, reason, category)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/pending-edits ─────────────────────────────────────────

    public void handleGetPendingEdits(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 200);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getPendingEdits(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/pending-edits/:editId/approve ─────────────────────────

    public void handleApproveEdit(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        UUID editId;
        try {
            editId = UUID.fromString(ctx.pathParam("editId"));
        } catch (Exception e) {
            bad(ctx, "Invalid edit ID"); return;
        }
        /*
          The body is OPTIONAL, and absent means "approve exactly what was asked for". An
          administrator correcting one field before approving sends only that field, so the
          contributor's other answers are never silently replaced by a form's defaults.
        */
        JsonObject corrections = ctx.body() != null ? ctx.body().asJsonObject() : null;
        service.approveEdit(auth0Id, editId, corrections)
            .onSuccess(json -> {
                String newCompany = json.getString("newCompany");
                if (newCompany != null) {
                    long managerId = json.getLong("managerId");
                    String storedLogoUrl = json.getString("newCompanyLogoUrl");
                    String logoUrl = storedLogoUrl != null ? storedLogoUrl : CompanyLogoUtils.resolveLogoUrl(newCompany);
                    if (logoUrl != null) service.updateManagerLogo(managerId, logoUrl);
                }
                ok(ctx, json);
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/pending-edits/:editId/reject ──────────────────────────

    public void handleRejectEdit(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        UUID editId;
        try {
            editId = UUID.fromString(ctx.pathParam("editId"));
        } catch (Exception e) {
            bad(ctx, "Invalid edit ID"); return;
        }
        service.rejectEdit(auth0Id, editId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/reviews ────────────────────────────────────────────────

    /** The moderation queue: recent ratings with the context needed to judge one. */
    public void handleGetReviews(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 100);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getRecentReviews(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── DELETE /api/admin/reviews/:reviewId ───────────────────────────────────

    /**
     * Removes a rating, with the reason that decides whether its author is penalised.
     *
     * <p>The reason travels in the body rather than a query parameter: it is part of the decision
     * being recorded, not a way of selecting what to act on.
     */
    public void handleDeleteReview(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        UUID reviewId;
        try {
            reviewId = UUID.fromString(ctx.pathParam("reviewId"));
        } catch (Exception e) {
            bad(ctx, "Invalid review ID"); return;
        }
        JsonObject body = ctx.body() != null ? ctx.body().asJsonObject() : null;
        String reason = body != null ? body.getString("reason") : null;
        service.adminDeleteReview(auth0Id, reviewId, reason)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/users ──────────────────────────────────────────────────

    public void handleGetUsers(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 200);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getUsers(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/banned-users ───────────────────────────────────────────

    public void handleGetBannedUsers(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.request().getParam("limit"),  50, 1, 200);
        int offset = parseIntParam(ctx.request().getParam("offset"), 0,  0, Integer.MAX_VALUE);
        service.getBannedUsers(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/users/:userId/ban ─────────────────────────────────────

    public void handleBanUser(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        UUID targetUserId;
        try {
            targetUserId = UUID.fromString(ctx.pathParam("userId"));
        } catch (Exception e) {
            bad(ctx, "Invalid user ID"); return;
        }
        JsonObject body = ctx.getBodyAsJson();
        String reason = body != null ? body.getString("reason") : null;
        service.banUser(auth0Id, targetUserId, reason)
            .onSuccess(json -> ctx.response().setStatusCode(201).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── DELETE /api/admin/users/:userId/ban ───────────────────────────────────

    public void handleUnbanUser(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        UUID targetUserId;
        try {
            targetUserId = UUID.fromString(ctx.pathParam("userId"));
        } catch (Exception e) {
            bad(ctx, "Invalid user ID"); return;
        }
        service.unbanUser(auth0Id, targetUserId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── DELETE /api/admin/users/:userId/sessions ─────────────────────────────

    /**
     * Ends every session an account holds, without banning it.
     *
     * <p>Separate from the ban because the two are genuinely different decisions: "this person is
     * misusing the product" and "this person's laptop was stolen" call for different actions, and
     * only one of them should stop them contributing. It is also the recovery path when a ban was
     * recorded but its session revocation failed, where a repeated ban would be refused as
     * already banned.
     *
     * <p>Idempotent, so an administrator can press it twice without consequence.
     */
    public void handleRevokeUserSessions(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        UUID targetUserId;
        try {
            targetUserId = UUID.fromString(ctx.pathParam("userId"));
        } catch (Exception e) {
            bad(ctx, "Invalid user ID"); return;
        }
        service.revokeUserSessions(auth0Id, targetUserId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── PUT /api/admin/managers/:managerId ───────────────────────────────────

    public void handleAdminEditManager(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { bad(ctx, "Request body required"); return; }
        String name           = body.getString("name");
        String title          = body.getString("title");
        String company        = body.getString("company");
        String linkedinUrl    = body.getString("linkedinUrl");
        String companyLogoUrl = body.getString("companyLogoUrl");
        // Present when the admin picked the company from the typeahead rather than retyping it.
        Long companyId = body.getLong("companyId");
        /*
          Where the manager works. Settable only on the ADD form until now - no edit surface
          could correct a manager filed against the wrong country, which is what the directory
          filters on. Null means "leave it alone", so editing a title cannot blank a location.
        */
        String country = body.getString("country");
        String state   = body.getString("state");
        String city    = body.getString("city");
        // The exact place. Negative means "clear it"; absent means "leave it alone".
        Long companyLocationId = body.getLong("companyLocationId");

        // companyLogoUrl was read here and then silently dropped - an admin picking a logo saw
        // nothing change. It now reaches the write, and a changed company clears a stale one.
        service.adminEditManager(auth0Id, managerId, name, title, company, linkedinUrl, companyId,
                                 country, state, city, companyLogoUrl, companyLocationId)
            .onSuccess(json -> {
                if (company != null && !company.isBlank()) {
                    String logoUrl = (companyLogoUrl != null && !companyLogoUrl.isBlank())
                        ? companyLogoUrl
                        : CompanyLogoUtils.resolveLogoUrl(company);
                    if (logoUrl != null) service.updateManagerLogo(managerId, logoUrl);
                }
                ok(ctx, json);
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── DELETE /api/admin/managers/:managerId ─────────────────────────────────

    public void handleDeleteManager(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        service.deleteManager(auth0Id, managerId)
            .onSuccess(v -> ctx.response().setStatusCode(204).end())
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/companies ─────────────────────────────────────────────

    public void handleListCompanies(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.adminListCompanies(auth0Id)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/companies/pending ─────────────────────────────────────

    /** Companies a workplace rating created, waiting to be let into the directory. */
    public void handlePendingCompanies(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntOr(ctx.queryParams().get("limit"), 50);
        int offset = parseIntOr(ctx.queryParams().get("offset"), 0);
        service.getPendingCompanies(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/companies/:companyId/decision ────────────────────────

    public void handleDecidePendingCompany(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long companyId;
        try { companyId = Long.parseLong(ctx.pathParam("companyId")); }
        catch (NumberFormatException e) { bad(ctx, "Invalid company ID"); return; }
        JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.getBoolean("approve") == null) {
            bad(ctx, "approve is required"); return;
        }
        service.decidePendingCompany(auth0Id, companyId, body.getBoolean("approve"))
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── PUT /api/admin/companies/:companyId ──────────────────────────────────

    public void handleRenameCompany(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long companyId;
        try { companyId = Long.parseLong(ctx.pathParam("companyId")); }
        catch (NumberFormatException e) { bad(ctx, "Invalid company ID"); return; }
        JsonObject body = ctx.body().asJsonObject();
        if (body == null) { bad(ctx, "Request body required"); return; }
        String newName = body.getString("name");
        // Optional, and null means "leave the brand as it is". See the operation in openapi.yaml.
        String domain  = body.getString("domain");
        String logoUrl = body.getString("logoUrl");
        service.adminRenameCompany(auth0Id, companyId, newName, domain, logoUrl)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/companies/:keepId/merge/:mergeId ────────────────────

    // ── GET /api/admin/companies/:keepId/merge/:mergeId/preview ───────────────

    public void handlePreviewCompanyMerge(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long keepId, mergeId;
        try {
            keepId  = Long.parseLong(ctx.pathParam("keepId"));
            mergeId = Long.parseLong(ctx.pathParam("mergeId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid company ID"); return;
        }
        service.previewCompanyMerge(auth0Id, keepId, mergeId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/company-merges/:mergeRecordId/undo ────────────────────

    public void handleUndoCompanyMerge(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        java.util.UUID mergeRecordId;
        try {
            mergeRecordId = java.util.UUID.fromString(ctx.pathParam("mergeRecordId"));
        } catch (IllegalArgumentException e) {
            bad(ctx, "Invalid merge ID"); return;
        }
        service.undoCompanyMerge(auth0Id, mergeRecordId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── PUT/DELETE /api/admin/companies/:childId/parent ───────────────────────

    public void handleSetCompanyParent(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long childId;
        try {
            childId = Long.parseLong(ctx.pathParam("childId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid company ID"); return;
        }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { bad(ctx, "Request body required"); return; }
        Long parentId = body.getLong("parentId");
        if (parentId == null) { bad(ctx, "parentId is required"); return; }

        service.setCompanyParent(auth0Id, childId, parentId, body.getString("relationshipType"))
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handleRemoveCompanyParent(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long childId;
        try {
            childId = Long.parseLong(ctx.pathParam("childId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid company ID"); return;
        }
        service.removeCompanyParent(auth0Id, childId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handleMergeCompanies(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long keepId, mergeId;
        try {
            keepId  = Long.parseLong(ctx.pathParam("keepId"));
            mergeId = Long.parseLong(ctx.pathParam("mergeId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid company ID"); return;
        }
        service.adminMergeCompanies(auth0Id, keepId, mergeId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/managers/:keepId/merge/:mergeId ───────────────────────

    public void handleMergeManagers(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long keepId, mergeId;
        try {
            keepId  = Long.parseLong(ctx.pathParam("keepId"));
            mergeId = Long.parseLong(ctx.pathParam("mergeId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        /*
          The arrangement, when the dialog sends one. bodyOrEmpty because the body is optional and
          a merge without one is the behaviour this endpoint has always had - a caller that predates
          the arrangement must not start failing.
        */
        service.mergeManagers(auth0Id, keepId, mergeId,
                              bodyOrEmpty(ctx).getJsonArray("roles"))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /**
     * GET /api/admin/managers/:keepId/merge/:mergeId/preview - the roles the merge will produce.
     *
     * <p>What the arrangement dialog is built from. It runs the merge and rolls it back, so it is
     * as privileged and as slow as the merge; see {@code ManagerMergeService.previewMerge}.
     */
    public void handlePreviewManagerMerge(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long keepId, mergeId;
        try {
            keepId  = Long.parseLong(ctx.pathParam("keepId"));
            mergeId = Long.parseLong(ctx.pathParam("mergeId"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        service.previewManagerMerge(auth0Id, keepId, mergeId)
            .onSuccess(roles -> ok(ctx, new JsonObject().put("data", roles)))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── Deduplication job trigger ─────────────────────────────────────────────

    /**
     * GET /api/roles/suggest — title suggestions for the add-manager form.
     *
     * <p>Public, and deliberately not an admin route despite living beside them: it is the part of
     * normalization that stops new spellings being created, so it has to be available wherever a
     * manager is added. Job titles are already public on every manager card.
     */
    public void handleSuggestRoles(RoutingContext ctx) {
        roleService.suggestTitles(ctx.queryParams().get("query"))
            .onSuccess(arr -> ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json").end(arr.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── Role normalization ────────────────────────────────────────────────────

    /**
     * POST /api/admin/roles/nearest — the nearest known title for each title on a queue page.
     *
     * <p>ONE REQUEST FOR THE WHOLE PAGE, which is the only shape this may take. The queue renders
     * up to 50 submissions plus the candidate lists beside them, and asking per row is exactly the
     * fan-out that made RateMyManagers production answer "Too many requests" to an admin page load
     * on 2026-12-06. {@link AdminService#getPendingManagers} carries that scar in its own comment.
     *
     * <p>Admin-gated even though job titles are public and {@link #handleSuggestRoles} is not. This
     * answers a different question - "what is the house spelling of this particular stored title" -
     * and only the approval queue asks it.
     */
    public void handleNearestRoleTitles(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        JsonObject body = ctx.body() != null ? ctx.body().asJsonObject() : null;
        io.vertx.core.json.JsonArray titles = body == null ? null : body.getJsonArray("titles");
        if (titles == null) { bad(ctx, "titles is required"); return; }

        java.util.List<String> wanted = new java.util.ArrayList<>();
        for (Object t : titles) {
            if (t instanceof String s && !s.isBlank()) wanted.add(s);
        }

        service.requireAdminPublic(auth0Id)
            .compose(adminId -> roleService.nearestKnownTitles(wanted))
            .onSuccess(json -> ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /** GET /api/admin/roles — the alias table in frequency order, plus coverage. */
    public void handleListRoleAliases(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntOr(ctx.queryParams().get("limit"), 50);
        int offset = parseIntOr(ctx.queryParams().get("offset"), 0);

        service.requireAdminPublic(auth0Id)
            .compose(adminId -> roleService.listAliases(limit, offset))
            .onSuccess(json -> ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /**
     * POST /api/admin/roles/classify — classify one batch of not-yet-seen titles.
     *
     * <p>Unlike the AI jobs this is synchronous: the rules are pure string work over at most a few
     * hundred titles, so it finishes in well under a request timeout, and returning the resulting
     * coverage is far more useful than a fire-and-forget acknowledgement.
     */
    public void handleClassifyRoles(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        Future<String> authorized = "cron".equals(auth0Id)
            ? Future.succeededFuture(auth0Id)
            : service.requireAdminPublic(auth0Id).map(String::valueOf);

        authorized
            .compose(ignored -> roleService.classifyPending())
            .onSuccess(json -> ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /** PUT /api/admin/roles — correct one mapping by hand; wins over every automated pass. */
    public void handleSetRoleAlias(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        JsonObject body = ctx.body().asJsonObject();
        if (body == null) {
            ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("message", "Missing request body").encode());
            return;
        }

        service.requireAdminPublic(auth0Id)
            .compose(adminId -> roleService.classifyManually(
                body.getString("titleNormalized"),
                body.getString("roleFamily"),
                body.getString("seniority")))
            .onSuccess(v -> ctx.response().setStatusCode(204).end())
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    private static int parseIntOr(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    public void handleTriggerDeduplication(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if ("cron".equals(auth0Id)) {
            fireDeduplicationJob(ctx);
            return;
        }
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> fireDeduplicationJob(ctx))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    private void fireDeduplicationJob(RoutingContext ctx) {
        if (deduplicationJob == null) {
            ctx.response().setStatusCode(503).putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("error", "Deduplication job not configured — ANTHROPIC_API_KEY missing").encode());
            return;
        }
        ctx.response().setStatusCode(202).putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("status", "started").encode());
        deduplicationJob.run();
    }

    // ── POST /api/admin/industries/classify ──────────────────────────────────

    public void handleClassifyIndustries(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if ("cron".equals(auth0Id)) { fireIndustryJob(ctx); return; }
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> fireIndustryJob(ctx))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    private void fireIndustryJob(RoutingContext ctx) {
        if (industryJob == null) {
            ctx.response().setStatusCode(503).putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("error", "Industry classification not configured — ANTHROPIC_API_KEY missing").encode());
            return;
        }
        // Fire-and-forget: back-filling can take minutes for thousands of companies, so we
        // return immediately and log the outcome. Admins can re-check via the industries listing.
        ctx.response().setStatusCode(202).putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("status", "started").encode());
        industryJob.run()
            .onSuccess(summary -> System.out.println("✓ Industry classification: " + summary.encode()))
            .onFailure(err -> System.err.println("⚠ Industry classification failed: " + err.getMessage()));
    }

    // ── Merge suggestions ─────────────────────────────────────────────────────

    public void handleGetMergeSuggestions(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        int limit  = parseIntParam(ctx.queryParam("limit").stream().findFirst().orElse(null), 20, 1, 100);
        int offset = parseIntParam(ctx.queryParam("offset").stream().findFirst().orElse(null), 0, 0, Integer.MAX_VALUE);
        service.getMergeSuggestions(auth0Id, limit, offset)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handleDismissMergeSuggestion(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long suggestionId;
        try {
            suggestionId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            bad(ctx, "Invalid suggestion ID"); return;
        }
        service.dismissMergeSuggestion(auth0Id, suggestionId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── PUT /api/admin/managers/:managerId/career-history/:entryId ───────────

    /** Records a role that has no career_history row yet - see adminCreateCareerEntry. */
    public void handleCreateCareerEntry(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (Exception e) {
            bad(ctx, "Invalid manager ID"); return;
        }
        JsonObject body = ctx.body() != null ? ctx.body().asJsonObject() : null;
        if (body == null) { bad(ctx, "Missing request body"); return; }
        service.adminCreateCareerEntry(auth0Id, managerId,
                body.getString("company"), body.getString("title"),
                body.getString("startDate"), body.getString("endDate"),
                body.getLong("companyId"), body.getString("companyLogoUrl"))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    public void handleUpdateCareerEntry(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId, entryId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
            entryId   = Long.parseLong(ctx.pathParam("entryId"));
        } catch (NumberFormatException e) { bad(ctx, "Invalid ID"); return; }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { bad(ctx, "Body required"); return; }
        service.adminUpdateCareerEntry(auth0Id, managerId, entryId,
                body.getString("company"), body.getString("title"),
                body.getString("startDate"), body.getString("endDate"),
                body.getLong("companyId"), body.getString("companyLogoUrl"))
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── POST /api/admin/managers/:managerId/career-stage ─────────────────────

    /**
     * Deletes or reassigns a whole career stage, including one with no career_history row.
     *
     * <p>The companion to {@link #handleDeleteCareerEntry}, which can only remove a recorded role.
     * See {@code adminResolveCareerStage} for why a stage often has no row behind it.
     */
    public void handleResolveCareerStage(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
        } catch (NumberFormatException e) { bad(ctx, "Invalid ID"); return; }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { bad(ctx, "Request body required"); return; }
        service.adminResolveCareerStage(auth0Id, managerId, body)
            .onSuccess(json -> ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── DELETE /api/admin/managers/:managerId/career-history/:entryId ────────

    public void handleDeleteCareerEntry(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        long managerId, entryId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
            entryId   = Long.parseLong(ctx.pathParam("entryId"));
        } catch (NumberFormatException e) { bad(ctx, "Invalid ID"); return; }
        service.adminDeleteCareerEntry(auth0Id, managerId, entryId)
            .onSuccess(json -> ctx.response().setStatusCode(204).end())
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/country-stats ─────────────────────────────────────────

    public void handleGetCountryStats(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.getCountryStats(auth0Id)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── GET /api/admin/growth ────────────────────────────────────────────────

    /**
     * The growth chart's data. The range is validated against a closed list here, so an unknown
     * one is a 400 rather than a silent fall back to some default an admin did not ask for and
     * would have no way to notice.
     */
    public void handleGetGrowthStats(RoutingContext ctx) {
        AdminService.GrowthRange range = AdminService.GrowthRange.of(ctx.request().getParam("range"));
        if (range == null) { bad(ctx, "Unknown range: use week, month, quarter or year"); return; }
        service.getGrowthStats(ctx.get("auth0Id"), range)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    // ── the manager-discovery admin surface ──────────────────────────────────

    /**
     * Three lists, not one.
     *
     * <p>{@code needs-you} is work. {@code awaiting} is the pipeline still working, which is
     * inspectable and deliberately not presented as a task. {@code resolved} is history. Today's
     * single list of pending managers cannot make that distinction, and it is most of why an
     * operator cannot tell how much work they have.
     */
    public void handleDiscoveryQueue(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (discovery == null) { notConfigured(ctx); return; }
                String queue = ctx.request().getParam("queue");
                int limit  = intParam(ctx, "limit", 50, 200);
                int offset = intParam(ctx, "offset", 0, Integer.MAX_VALUE);
                discovery.adminQueue(queue, limit, offset, adminId)
                    .onSuccess(body -> ok(ctx, body))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /** One candidate: its fields with provenance, what built it, and every decision taken. */
    public void handleDiscoveryCandidate(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (discovery == null) { notConfigured(ctx); return; }
                long id;
                try {
                    id = Long.parseLong(ctx.pathParam("id"));
                } catch (NumberFormatException notANumber) {
                    ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("error", "Invalid candidate id").encode());
                    return;
                }
                discovery.adminCandidate(id)
                    .onSuccess(body -> ok(ctx, body))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /**
     * The numbers that answer "is this working", which are not the ones that answer "is it cheap".
     *
     * <p>Cost per call looked excellent on 2026-12-02 and hid the problem completely: 1,098
     * verdicts, roughly 950 of them about rows already published. Cost per RESOLVED candidate and
     * the escalation rate are the two that would have shown it, so both are here beside the budget.
     */
    public void handleDiscoveryMetrics(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (discovery == null) { notConfigured(ctx); return; }
                discovery.metrics(intParam(ctx, "days", 7, 90))
                    .onSuccess(body -> ok(ctx, body))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /** Holds a candidate. The engine writes nothing to it afterwards. */
    public void handleDiscoveryLock(RoutingContext ctx) {
        discoveryWrite(ctx, true);
    }

    /** Hands it back for re-evaluation, which is not the same as declaring it fine. */
    public void handleDiscoveryUnlock(RoutingContext ctx) {
        discoveryWrite(ctx, false);
    }

    private void discoveryWrite(RoutingContext ctx, boolean lock) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (discovery == null) { notConfigured(ctx); return; }
                long id;
                try {
                    id = Long.parseLong(ctx.pathParam("id"));
                } catch (NumberFormatException notANumber) {
                    ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("error", "Invalid candidate id").encode());
                    return;
                }
                JsonObject body = ctx.body() == null ? null : ctx.body().asJsonObject();
                String note = body == null ? null : body.getString("note");
                (lock ? discovery.adminLock(id, adminId, note) : discovery.adminUnlock(id, adminId))
                    .onSuccess(result -> ok(ctx, result))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }


    // ── the actions that resolve a case ──────────────────────────────────────
    //
    // Every one of them takes the REVISION the operator was looking at, except uncombine and
    // split, which are decisions about lineage rather than about the candidate's content. Two
    // admins on the same screen must not both act on a row one of them has already changed, and a
    // 409 telling the second to look again is the only answer that does not silently discard
    // somebody's judgement.

    public void handleDiscoveryPublish(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            Integer revision = body == null ? null : body.getInteger("revision");
            if (revision == null) return null;
            return discovery.adminPublish(id, revision, adminId, body.getString("note"));
        }, "A revision is required, so that two admins cannot both act on the same row");
    }

    /**
     * An admin corrects the consolidated view by hand: name, company, title, country, state.
     *
     * <p>The one write on a candidate that is not a decision about its fate. It takes the revision
     * for the same reason the others do: two admins on one screen must not both overwrite a row
     * the other has already changed.
     */
    public void handleDiscoveryCorrect(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            Integer revision = body == null ? null : body.getInteger("revision");
            if (revision == null) return null;
            io.vertx.core.json.JsonObject edits = body.copy();
            edits.remove("revision");
            edits.remove("note");
            return discovery.adminCorrect(id, revision, edits, adminId, body.getString("note"));
        }, "A revision is required, so that two admins cannot both act on the same row");
    }

    /**
     * An admin edits one role of a candidate's trajectory: its dates, or whether it is real.
     *
     * <p>The role id is in the path and is checked against the candidate in the service, not
     * trusted: an id from somebody else's card would otherwise edit their trajectory through a
     * URL that looks perfectly ordinary.
     */
    public void handleDiscoveryEditRole(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            long roleId;
            try {
                roleId = Long.parseLong(ctx.pathParam("roleId"));
            } catch (NumberFormatException notANumber) {
                return null;
            }
            java.time.LocalDate start;
            java.time.LocalDate end;
            try {
                start = parseDay(body == null ? null : body.getString("startDate"));
                end   = parseDay(body == null ? null : body.getString("endDate"));
            } catch (java.time.format.DateTimeParseException bad) {
                return null;
            }
            return discovery.adminEditRole(id, roleId,
                body == null ? null : body.getString("state"),
                start, end, adminId, body == null ? null : body.getString("note"));
        }, "A numeric role id is required, and dates must be yyyy-mm-dd");
    }

    /** An admin says which role came before which. Nothing in a search says. */
    public void handleDiscoveryReorderRoles(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            io.vertx.core.json.JsonArray given = body == null ? null : body.getJsonArray("roleIds");
            if (given == null || given.isEmpty()) return null;
            java.util.List<Long> roleIds = new java.util.ArrayList<>();
            for (Object o : given) {
                if (!(o instanceof Number n)) return null;
                roleIds.add(n.longValue());
            }
            return discovery.adminReorderRoles(id, roleIds, adminId);
        }, "roleIds must list every role of this candidate, in order");
    }

    /** An absent or empty date is not an error: a role with no known period is the usual case. */
    private static java.time.LocalDate parseDay(String value) {
        return value == null || value.isBlank() ? null : java.time.LocalDate.parse(value.trim());
    }

    public void handleDiscoveryDismiss(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            Integer revision = body == null ? null : body.getInteger("revision");
            if (revision == null) return null;
            return discovery.adminDismiss(id, revision, adminId,
                                          body.getString("note"), body.getString("category"));
        }, "A revision is required, so that two admins cannot both act on the same row");
    }

    public void handleDiscoveryAssociate(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            Integer revision = body == null ? null : body.getInteger("revision");
            Long managerId   = body == null ? null : body.getLong("managerId");
            if (revision == null || managerId == null) return null;
            return discovery.adminAssociate(id, revision, managerId, adminId,
                                            body.getString("note"));
        }, "A revision and a managerId are both required");
    }

    public void handleDiscoveryCombine(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            Integer revision = body == null ? null : body.getInteger("revision");
            Long survivorId  = body == null ? null : body.getLong("survivorId");
            if (revision == null || survivorId == null) return null;
            return discovery.adminCombine(id, revision, survivorId, adminId,
                                          body.getString("note"));
        }, "A revision and a survivorId are both required");
    }

    public void handleDiscoveryUncombine(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> discovery.adminUncombine(
            id, adminId, body == null ? null : body.getString("note")), null);
    }

    public void handleDiscoverySplit(RoutingContext ctx) {
        discoveryAction(ctx, (id, adminId, body) -> {
            io.vertx.core.json.JsonArray named = body == null
                ? null : body.getJsonArray("observationIds");
            if (named == null || named.isEmpty()) return null;
            java.util.List<Long> ids = new java.util.ArrayList<>();
            for (Object o : named) {
                if (o instanceof Number n) ids.add(n.longValue());
            }
            if (ids.isEmpty()) return null;
            return discovery.adminSplit(id, ids, adminId, body.getString("note"));
        }, "Name the observations to split out: a split that moves nothing is a lock");
    }

    /** One action: admin, a candidate id, a body, and a service call that may refuse the body. */
    private interface DiscoveryAction {
        io.vertx.core.Future<JsonObject> run(long candidateId, java.util.UUID adminId,
                                             JsonObject body);
    }

    /**
     * The shape all six share: admin check, service present, id parses, body usable, call.
     *
     * <p>Written once because six copies of "is the caller an admin" is six places for one of them
     * to be forgotten, and an admin endpoint that forgot is not a bug anybody notices from the
     * outside until it matters.
     */
    private void discoveryAction(RoutingContext ctx, DiscoveryAction action, String bodyRequired) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (discovery == null) { notConfigured(ctx); return; }
                long id;
                try {
                    id = Long.parseLong(ctx.pathParam("id"));
                } catch (NumberFormatException notANumber) {
                    ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("error", "Invalid candidate id").encode());
                    return;
                }
                JsonObject body = ctx.body() == null ? null : ctx.body().asJsonObject();
                io.vertx.core.Future<JsonObject> running = action.run(id, adminId, body);
                if (running == null) {
                    ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("error", bodyRequired).encode());
                    return;
                }
                running
                    .onSuccess(result -> ok(ctx, result))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    /**
     * Honours a removal request: erases the person from the pipeline and suppresses the identity so
     * it cannot be rebuilt.
     *
     * <p>One transaction, because half an erasure is worse than none - it leaves the data and loses
     * the record that removal was asked for. And erasing without suppressing means the next search
     * recreates them, which is the risk novel to a pipeline that reconstructs people from searches.
     */
    public void handleDiscoverySuppress(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .onSuccess(adminId -> {
                if (discovery == null) { notConfigured(ctx); return; }
                JsonObject body = ctx.body() == null ? null : ctx.body().asJsonObject();
                if (body == null || body.getString("name") == null
                    || body.getString("name").isBlank()) {
                    ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
                        .end(new JsonObject()
                            .put("error", "A name is required: a blank one would suppress everybody")
                            .encode());
                    return;
                }
                String reason = body.getString("reason", "removal_request");
                discovery.eraseIdentity(body.getString("name"), body.getString("company"),
                                        reason, adminId, body.getString("note"))
                    .onSuccess(removed -> ok(ctx, new JsonObject()
                        .put("observationsErased", removed[0])
                        .put("candidatesErased", removed[1])
                        .put("evidenceErased", removed[2])
                        .put("suppressed", true)))
                    .onFailure(err -> ManagersHandler.handleError(ctx, err));
            })
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }

    private static void notConfigured(RoutingContext ctx) {
        ctx.response().setStatusCode(503).putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("error", "Manager discovery not configured").encode());
    }

    private static int intParam(RoutingContext ctx, String name, int fallback, int max) {
        String raw = ctx.request().getParam(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed < 0 ? fallback : Math.min(parsed, max);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** Wired after construction, like the company-stats rebuilder. */
    public AdminHandler withDiscovery(ManagerDiscoveryService discovery) {
        this.discovery = discovery;
        return this;
    }

    private ManagerDiscoveryService discovery;

    // ── job title aliases ────────────────────────────────────────────────────
    //
    // An unrecognised spelling is either a variant of a title the catalogue holds or a title the
    // catalogue was missing, and no rule can tell those apart. The model proposes; an ADMIN
    // decides; the database is what makes a decision take effect. Nothing here applies anything
    // on its own.

    /** GET /api/admin/job-titles/aliases */
    public void handleListJobTitleAliases(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        String state   = ctx.queryParams().get("state");
        int limit      = parseIntOr(ctx.queryParams().get("limit"), 100);
        int offset     = parseIntOr(ctx.queryParams().get("offset"), 0);

        withAliases(ctx, adminId -> jobTitleAliases.list(state, limit, offset));
    }

    /** POST /api/admin/job-titles/aliases/resolve */
    public void handleResolveJobTitleAliases(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        int limit = body.getInteger("limit", 25);
        withAliases(ctx, adminId -> jobTitleAliases.resolveUnresolved(limit));
    }

    /** POST /api/admin/job-titles/aliases/refresh */
    public void handleRefreshJobTitleAliases(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        int limit = body.getInteger("limit", 25);
        withAliases(ctx, adminId -> jobTitleAliases.refreshProposals(limit));
    }

    /** GET /api/admin/job-titles/aliases/preview */
    public void handlePreviewJobTitleAlias(RoutingContext ctx) {
        String key = ctx.queryParams().get("key");
        if (key == null || key.isBlank()) { bad(ctx, "key is required"); return; }
        withAliases(ctx, adminId -> jobTitleAliases.preview(key));
    }

    /** POST /api/admin/job-titles/aliases/decision */
    public void handleDecideJobTitleAlias(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        String key      = body.getString("key");
        String decision = body.getString("decision");
        String title    = body.getString("title");
        if (key == null || key.isBlank())           { bad(ctx, "key is required"); return; }
        if (decision == null || decision.isBlank()) { bad(ctx, "decision is required"); return; }
        withAliases(ctx, adminId -> jobTitleAliases.decide(key, decision, title, adminId));
    }

    /** POST /api/admin/job-titles/aliases/apply */
    public void handleApplyJobTitleAlias(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        String key         = body.getString("key");
        String fingerprint = body.getString("fingerprint");
        if (key == null || key.isBlank()) { bad(ctx, "key is required"); return; }
        withAliases(ctx, adminId -> jobTitleAliases.apply(key, fingerprint, adminId));
    }

    /** POST /api/admin/job-titles/aliases/retire */
    public void handleRetireJobTitleAlias(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        String key = body.getString("key");
        if (key == null || key.isBlank()) { bad(ctx, "key is required"); return; }
        withAliases(ctx, adminId -> jobTitleAliases.retire(key, adminId));
    }

    /** GET /api/admin/job-titles/aliases/applications */
    public void handleJobTitleAliasApplications(RoutingContext ctx) {
        String key = ctx.queryParams().get("key");
        int limit  = parseIntOr(ctx.queryParams().get("limit"), 100);
        int offset = parseIntOr(ctx.queryParams().get("offset"), 0);
        if (key == null || key.isBlank()) { bad(ctx, "key is required"); return; }
        withAliases(ctx, adminId -> jobTitleAliases.applications(key, limit, offset));
    }

    /**
     * Admin check, the 503 for an unwired deployment, and the one error mapping, in one place.
     *
     * <p>Eight endpoints with eight copies of this is eight chances for one of them to answer 500
     * where the others answer 404. The service reports its refusals as messages, and the shapes
     * are few enough to map here: a missing row is a 404 and everything the service itself refused
     * is a 400. Anything else is a real failure and keeps its 500.
     */
    private void withAliases(RoutingContext ctx,
                             java.util.function.Function<UUID, Future<JsonObject>> work) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .compose(adminId -> {
                if (jobTitleAliases == null) {
                    return Future.failedFuture(new IllegalStateException("not_configured"));
                }
                return work.apply(adminId);
            })
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> {
                if (err instanceof IllegalStateException
                    && "not_configured".equals(err.getMessage())) {
                    ctx.response().setStatusCode(503)
                        .putHeader("Content-Type", "application/json")
                        .end(new JsonObject()
                            .put("error", "Job title resolution is not configured")
                            .encode());
                    return;
                }
                /*
                  Everything else the service refuses it refuses as a ServiceException carrying its
                  own status - 404 for a title with no alias row, 409 for one already decided, 400
                  for a title that cannot be used - and ManagersHandler.handleError maps that. A
                  database failure has no status and keeps its 500, which is right: it is ours.
                */
                ManagersHandler.handleError(ctx, err);
            });
    }

    // ── analytics readiness ──────────────────────────────────────────────────
    //
    // Whether the platform holds enough genuine employee feedback to support a commercial
    // analytics product. Every figure is computed from the database; nothing here is
    // hardcoded, nothing is AI-generated, and nothing produces a score.
    //
    // Read-only except for three writes: a criterion threshold, a human privacy verdict, and a
    // manual snapshot capture. All of them are admin-gated by withReadiness below.

    private org.werkpages.service.AnalyticsReadinessService analyticsReadiness;

    /** Wired after construction, like the discovery service and the alias service. */
    public AdminHandler withAnalyticsReadiness(
            org.werkpages.service.AnalyticsReadinessService service) {
        this.analyticsReadiness = service;
        return this;
    }

    /** GET /api/admin/analytics-readiness */
    public void handleAnalyticsReadinessOverview(RoutingContext ctx) {
        withReadiness(ctx, adminId -> analyticsReadiness.overview());
    }

    /**
     * GET /api/admin/analytics-readiness/dimension
     *
     * <p>The cohort kind is validated against the enum's closed list here, so an unknown one is a
     * 400 rather than a silent fall back to a dimension the admin did not ask for and would have
     * no way to notice. The same reasoning as the growth endpoint's range.
     */
    public void handleAnalyticsReadinessDimension(RoutingContext ctx) {
        var dim = org.werkpages.repository.AnalyticsReadinessRepository.Dimension
            .of(ctx.request().getParam("type"));
        if (dim == null) {
            bad(ctx, "Unknown dimension: use industry, company, country, role_family, "
                   + "seniority or platform");
            return;
        }
        int limit  = parseIntOr(ctx.queryParams().get("limit"), 50);
        int offset = parseIntOr(ctx.queryParams().get("offset"), 0);
        if (limit < 1 || limit > 500) { bad(ctx, "limit must be between 1 and 500"); return; }
        if (offset < 0)               { bad(ctx, "offset must not be negative");     return; }

        /*
          THE INTERSECTION. Both halves are required together: a filter dimension with no key, or
          a key with no dimension, is a request that cannot mean anything, and answering it with
          the unfiltered figures would show a number that looks like the intersection and is not.
        */
        String filterType = ctx.queryParams().get("filterType");
        String filterKey  = ctx.queryParams().get("filterKey");
        boolean hasType = filterType != null && !filterType.isBlank();
        boolean hasKey  = filterKey  != null && !filterKey.isBlank();
        if (hasType != hasKey) {
            bad(ctx, "filterType and filterKey must be given together");
            return;
        }

        org.werkpages.repository.AnalyticsReadinessRepository.Filter filter = null;
        if (hasType) {
            var filterDim = org.werkpages.repository.AnalyticsReadinessRepository.Dimension
                .of(filterType);
            if (filterDim == null
                || filterDim == org.werkpages.repository.AnalyticsReadinessRepository
                                    .Dimension.PLATFORM) {
                bad(ctx, "Unknown filterType: use industry, company, country, role_family or "
                       + "seniority. Platform narrows nothing.");
                return;
            }
            filter = new org.werkpages.repository.AnalyticsReadinessRepository
                .Filter(filterDim, filterKey);
        }

        final var narrowing = filter;
        withReadiness(ctx, adminId -> analyticsReadiness.dimension(dim, limit, offset, narrowing));
    }

    /** GET /api/admin/analytics-readiness/maturity */
    public void handleAnalyticsReadinessMaturity(RoutingContext ctx) {
        var dim = org.werkpages.repository.AnalyticsReadinessRepository.Dimension
            .of(ctx.request().getParam("type"));
        String key = ctx.request().getParam("key");
        if (dim == null)                 { bad(ctx, "Unknown dimension");            return; }
        if (key == null || key.isBlank()) { bad(ctx, "A cohort key is required");    return; }
        withReadiness(ctx, adminId -> analyticsReadiness.maturity(dim, key));
    }

    /** GET /api/admin/analytics-readiness/history */
    public void handleAnalyticsReadinessHistory(RoutingContext ctx) {
        var dim = org.werkpages.repository.AnalyticsReadinessRepository.Dimension
            .of(ctx.request().getParam("type"));
        String key = ctx.request().getParam("key");
        if (dim == null)                  { bad(ctx, "Unknown dimension");         return; }
        if (key == null || key.isBlank()) { bad(ctx, "A cohort key is required");  return; }
        int window = parseIntOr(ctx.queryParams().get("window"), 0);
        if (window < 0) { bad(ctx, "window must not be negative"); return; }
        withReadiness(ctx, adminId -> analyticsReadiness.history(dim, key, window));
    }

    /** GET /api/admin/analytics-readiness/benchmark */
    public void handleAnalyticsReadinessBenchmark(RoutingContext ctx) {
        long companyId;
        try {
            companyId = Long.parseLong(String.valueOf(ctx.request().getParam("companyId")));
        } catch (NumberFormatException notANumber) {
            bad(ctx, "companyId must be a number");
            return;
        }
        withReadiness(ctx, adminId -> analyticsReadiness.benchmark(companyId));
    }

    /** GET /api/admin/analytics-readiness/criteria */
    public void handleAnalyticsReadinessCriteria(RoutingContext ctx) {
        withReadiness(ctx, adminId -> analyticsReadiness.criteria());
    }

    /**
     * PUT /api/admin/analytics-readiness/criteria
     *
     * <p>Threshold, allowance and enabled only. The metric and the comparison are deliberately not
     * accepted: they decide which code path evaluates the criterion, and accepting them would turn
     * a settings screen into a way to make a criterion measure something other than its label says.
     */
    public void handleAnalyticsReadinessUpdateCriterion(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        Long id = body.getLong("id");
        if (id == null) { bad(ctx, "id is required"); return; }
        java.math.BigDecimal threshold = body.getNumber("threshold") == null ? null
            : new java.math.BigDecimal(body.getNumber("threshold").toString());
        java.math.BigDecimal allowance = body.getNumber("absoluteAllowance") == null ? null
            : new java.math.BigDecimal(body.getNumber("absoluteAllowance").toString());
        Boolean enabled = body.getBoolean("enabled");
        withReadiness(ctx, adminId ->
            analyticsReadiness.updateCriterion(id, threshold, allowance, enabled));
    }

    /**
     * PUT /api/admin/analytics-readiness/privacy
     *
     * <p>A human verdict, recorded against the admin who gave it. Nothing computes this value and
     * no threshold implies it.
     */
    public void handleAnalyticsReadinessPrivacy(RoutingContext ctx) {
        JsonObject body = bodyOrEmpty(ctx);
        withReadiness(ctx, adminId -> analyticsReadiness.setPrivacyStatus(
            body.getString("dimension"),
            body.getString("key"),
            body.getString("status"),
            body.getString("note"),
            adminId));
    }

    /**
     * POST /api/admin/analytics-readiness/snapshot
     *
     * <p>The capture the daily sweep performs, on demand. Idempotent per date, so pressing it
     * twice records one snapshot and reports the second as skipped rather than failing.
     */
    public void handleAnalyticsReadinessSnapshot(RoutingContext ctx) {
        withReadiness(ctx, adminId -> analyticsReadiness.capture(null));
    }

    /**
     * Admin gate and error mapping for the readiness surface.
     *
     * <p>The same shape as {@code withAliases}, and for the same reason: eight endpoints with
     * eight copies of this is eight chances for one of them to answer 500 where the others answer
     * 404.
     */
    private void withReadiness(RoutingContext ctx,
                               java.util.function.Function<UUID, Future<JsonObject>> work) {
        String auth0Id = ctx.get("auth0Id");
        service.requireAdminPublic(auth0Id)
            .compose(adminId -> {
                if (analyticsReadiness == null) {
                    return Future.failedFuture(new IllegalStateException("not_configured"));
                }
                return work.apply(adminId);
            })
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> {
                if (err instanceof IllegalStateException
                    && "not_configured".equals(err.getMessage())) {
                    ctx.response().setStatusCode(503)
                        .putHeader("Content-Type", "application/json")
                        .end(new JsonObject()
                            .put("error", "Analytics readiness is not configured")
                            .encode());
                    return;
                }
                ManagersHandler.handleError(ctx, err);
            });
    }

    /** The request body, or an empty object where the endpoint's body is optional. */
    private static JsonObject bodyOrEmpty(RoutingContext ctx) {
        try {
            JsonObject body = ctx.body() == null ? null : ctx.body().asJsonObject();
            return body == null ? new JsonObject() : body;
        } catch (RuntimeException notJson) {
            return new JsonObject();
        }
    }

    private static void ok(RoutingContext ctx, JsonObject body) {
        ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(body.encode());
    }

    private static void bad(RoutingContext ctx, String msg) {
        ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("error", msg).encode());
    }

    private static int parseIntParam(String raw, int defaultVal, int min, int max) {
        if (raw == null) return defaultVal;
        try { return Math.min(max, Math.max(min, Integer.parseInt(raw))); }
        catch (NumberFormatException e) { return defaultVal; }
    }

    // ── GET /api/admin/edits/:editId/change-set ───────────────────────────────

    /**
     * The complete set of changes behind one edit request.
     *
     * <p>Each position reports what the employment said when the contribution was written, what
     * the contributor proposes, and what it says now, so a moderator can tell a correction from a
     * revert and can see that somebody else has already changed it.
     */
    public void handleEditChangeSet(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        java.util.UUID editId;
        try {
            editId = java.util.UUID.fromString(ctx.pathParam("editId"));
        } catch (IllegalArgumentException e) {
            ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
               .end(new JsonObject().put("error", "Invalid edit id").encode());
            return;
        }
        service.editChangeSet(auth0Id, editId)
            .onSuccess(json -> ok(ctx, json))
            .onFailure(err -> ManagersHandler.handleError(ctx, err));
    }
}
