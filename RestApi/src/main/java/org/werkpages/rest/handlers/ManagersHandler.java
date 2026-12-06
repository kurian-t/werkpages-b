package org.werkpages.rest.handlers;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.werkpages.service.RoleClaimService;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.web.RoutingContext;
import org.werkpages.service.DiscoveryTypes;
import org.werkpages.service.ManagerDiscoveryService;
import io.vertx.ext.web.client.WebClient;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import org.werkpages.service.ManagerService;
import org.werkpages.service.SubmissionContext;
import org.werkpages.service.ServiceException;

import java.util.UUID;

/**
 * Thin HTTP adapter for manager and review endpoints.
 * All business logic lives in {@link ManagerService}.
 */
public class ManagersHandler {

    private final ManagerService service;
    private final JWTAuth jwtAuth;
    private final WebClient      httpClient;

    public ManagersHandler(ManagerService service, Vertx vertx, JWTAuth jwtAuth) {
        this.jwtAuth = jwtAuth;
        this.service    = service;
        this.httpClient = WebClient.create(vertx);
    }

    // ── GET /api/managers ─────────────────────────────────────────────────────

    public void handleGetManagers(RoutingContext ctx) {
        int limit  = parseIntParam(ctx.queryParam("limit").stream().findFirst().orElse("20"),  20,  1, 100);
        int offset = parseIntParam(ctx.queryParam("offset").stream().findFirst().orElse("0"),  0,  0, Integer.MAX_VALUE);
        String search  = ctx.queryParam("search").stream().findFirst().orElse(null);
        String company = ctx.queryParam("company").stream().findFirst().orElse(null);
        String sortBy  = ctx.queryParam("sortBy").stream().findFirst().orElse(null);

        /*
          firstName + lastName => DISCOVERY THROUGH THE SHARED MATCHER.

          The directory keeps its free-text `search`, which is a substring query and right for
          browsing. But a search FORM knows the given name and the surname separately, and that is
          the question the matching policy answers: who do we already hold by this name, at any
          employer. Routing it here means the anonymous journey and the signed-in one discover
          through one definition of "same person" rather than two that disagree.

          Read-only: nothing is created and no eligibility is spent. Publication decisions still
          belong to find-or-create and the ghost endpoint.
        */
        String firstName = ctx.queryParam("firstName").stream().findFirst().orElse(null);
        String lastName  = ctx.queryParam("lastName").stream().findFirst().orElse(null);
        if (firstName != null && !firstName.isBlank() && lastName != null && !lastName.isBlank()) {
            String title = ctx.queryParam("title").stream().findFirst().orElse(null);
            Long   cid   = null;
            String rawCid = ctx.queryParam("companyId").stream().findFirst().orElse(null);
            if (rawCid != null && !rawCid.isBlank()) {
                try { cid = Long.parseLong(rawCid); } catch (NumberFormatException ignored) {}
            }
            /*
              READ-ONLY, WITHOUT EXCEPTION.

              A completed search resolves-or-creates the company, and that used to be requested
              here through `submitted=true` - a GET that wrote to the database. Anything that
              replays a URL would then create companies: a crawler, a link prefetch, a browser
              retry, somebody refreshing. The completed search is POST /api/managers/search now,
              and this handler no longer reads the flag at all, so an old or hand-made URL that
              still carries it simply gets the read.
            */
            service.discoverByName(firstName, lastName, company, title, cid, limit, offset,
                                   false, RateLimitHandler.clientIpOf(ctx))
                .onSuccess(result -> ctx.response()
                    .putHeader("Content-Type", "application/json")
                    .end(result.encode()))
                .onFailure(err -> handleError(ctx, err));
            return;
        }

        int effectiveLimit  = Math.min(limit, 100);
        int effectiveOffset = Math.max(offset, 0);

        if (search != null && !search.isBlank() && search.trim().length() > 100) {
            respond(ctx, 400, new JsonObject().put("error", "Search query too long"));
            return;
        }
        if (company != null && !company.isBlank() && company.trim().length() > 100) {
            respond(ctx, 400, new JsonObject().put("error", "Company filter too long"));
            return;
        }

        String searchPattern  = (search  != null && !search.isBlank())  ? "%" + search.trim()  + "%" : null;
        String companyPattern = (company != null && !company.isBlank()) ? "%" + company.trim() + "%" : null;

        Future<Long>         totalFuture = service.countManagers(search, company);
        Future<RowSet<Row>>  dataFuture  = service.getManagerRows(effectiveLimit, effectiveOffset, search, company, sortBy);

        Future.all(totalFuture, dataFuture).onComplete(ar -> {
            if (ar.failed()) { handleError(ctx, ar.cause()); return; }

            JsonArray data = new JsonArray();
            for (Row row : dataFuture.result()) {
                String rowCompany = row.getString("company");
                String logoUrl = row.getString("company_logo_url");
                if (logoUrl == null) logoUrl = CompanyLogoUtils.resolveLogoUrl(rowCompany);
                data.add(new JsonObject()
                    .put("id", row.getLong("id"))
                    .put("name", row.getString("name"))
                    .put("company", rowCompany)
                    .put("title", row.getString("title"))
                    .put("image", row.getString("image"))
                    .put("overallRating", row.getBigDecimal("overall_rating"))
                    .put("reviews", row.getInteger("reviews_count"))
                    /*
                      The platform example's own numbers, beside the genuine ones.

                      A ghost holding only an example has overall_rating NULL and reviews_count 0,
                      correctly: an example is outside every statistic by provenance. The tile read
                      only those and drew an empty space where the rating goes. Separate keys, so
                      nothing that ranks or compares managers can pick them up by accident.
                    */
                    .put("exampleRating", exampleNumber(row, "example_rating"))
                    .put("exampleReviews", exampleCount(row, "example_reviews"))
                    .put("bio", row.getString("bio"))
                    .put("status", row.getString("status"))
                    .put("approvalStatus", row.getString("approval_status"))
                    .put("categoryAverages", row.getJsonObject("category_averages"))
                    .put("linkedinUrl", row.getString("linkedin_url"))
                    .put("country", row.getString("country"))
                    // Selected alongside country so an edited location can be shown back.
                    .put("state",   managerLocation(row, "state"))
                    .put("city",    managerLocation(row, "city"))
                    /*
                      The exact place, when one was chosen. country/state/city is the coarse
                      answer; a manager pinned to a real address has one of these too, and
                      without it the profile showed only the city for somebody who had been
                      placed at a specific building.
                    */
                    .put("locationName",       managerLocation(row, "location_name"))
                    .put("locationStreet",     managerLocation(row, "location_street"))
                    .put("locationPostalCode", managerLocation(row, "location_postal_code"))
                    .put("locationCity",       managerLocation(row, "location_city"))
                    .put("locationState",      managerLocation(row, "location_state"))
                    .put("companyLocationId",  managerLocationId(row))
                    .put("companyLogoUrl", logoUrl)
                    .put("companyDomain", companyIdentity(row, "company_domain"))
                    .put("companyBrandfetchIconUrl", companyIdentity(row, "company_brandfetch_icon_url"))
                    .put("createdAt", row.getOffsetDateTime("created_at").toString())
                    .put("careerHistory", row.getJsonArray("career_history"))
                    // Industry of the manager's company — the third line on manager cards.
                    // Null until the AI classifier has run for that company.
                    .put("industry", row.getString("industry"))
                    .put("community", row.getValue("submitted_by") != null && row.getString("external_id") == null)
                );
            }
            ctx.response().putHeader("Content-Type", "application/json")
                .end(new JsonObject()
                    .put("data", data)
                    .put("limit", effectiveLimit)
                    .put("offset", effectiveOffset)
                    .put("total", totalFuture.result())
                    .encode());
        });
    }

    // ── GET /api/managers/:id ─────────────────────────────────────────────────

    public void handleGetManagerById(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        final long finalId = managerId;

        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth)
            .compose(auth0Id -> service.getManagerById(finalId, auth0Id)
                .compose(row -> io.vertx.core.Future.all(
                    service.hasReported(finalId, auth0Id),
                    service.isContributor(auth0Id)
                ).map(cf -> buildManagerResponse(row, cf.resultAt(0), cf.resultAt(1)))))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    /**
     * The example columns, tolerating a projection that omits them.
     *
     * <p>Vert.x throws {@code NoSuchElementException} for an absent column rather than returning
     * null, and not every row reaching these builders comes from a query that selects them.
     */
    private static java.math.BigDecimal exampleNumber(io.vertx.sqlclient.Row row, String column) {
        int index = row.getColumnIndex(column);
        return index < 0 ? null : row.getBigDecimal(index);
    }

    /** See {@link #exampleNumber}. */
    private static Integer exampleCount(io.vertx.sqlclient.Row row, String column) {
        int index = row.getColumnIndex(column);
        return index < 0 ? null : row.getInteger(index);
    }

    private JsonObject buildManagerResponse(Row row, boolean hasReported, boolean contributed) {
        String company = row.getString("company");
        String logoUrl = row.getString("company_logo_url");
        if (logoUrl == null) logoUrl = CompanyLogoUtils.resolveLogoUrl(company);
        JsonObject categoryAverages = contributed
            ? row.getJsonObject("category_averages")
            : new JsonObject();
        return new JsonObject()
            .put("hasReported", hasReported)
            .put("id", row.getLong("id"))
            .put("name", row.getString("name"))
            .put("company", company)
            .put("title", row.getString("title"))
            .put("image", row.getString("image"))
            .put("overallRating", row.getBigDecimal("overall_rating"))
            /*
              The example's own score, so the headline can show it labelled rather than show "-".

              The profile already renders the example REVIEW with its pill, and already counts it
              from the rows it was handed, but the big number beside those pills came from the
              cache - which an example is deliberately absent from - so a ghost's profile read
              "Example score" next to a dash while the card below it showed 3.5.
            */
            .put("exampleRating", exampleNumber(row, "example_rating"))
            .put("exampleReviews", exampleCount(row, "example_reviews"))
            .put("reviews", row.getJsonArray("reviews"))
            .put("bio", row.getString("bio"))
            .put("status", row.getString("status"))
            .put("approvalStatus", row.getString("approval_status"))
            .put("categoryAverages", categoryAverages)
            .put("linkedinUrl", row.getString("linkedin_url"))
            .put("country", row.getString("country"))
                    // Selected alongside country so an edited location can be shown back.
                    .put("state",   managerLocation(row, "state"))
                    .put("city",    managerLocation(row, "city"))
                    /*
                      The exact place, when one was chosen. country/state/city is the coarse
                      answer; a manager pinned to a real address has one of these too, and
                      without it the profile showed only the city for somebody who had been
                      placed at a specific building.
                    */
                    .put("locationName",       managerLocation(row, "location_name"))
                    .put("locationStreet",     managerLocation(row, "location_street"))
                    .put("locationPostalCode", managerLocation(row, "location_postal_code"))
                    .put("locationCity",       managerLocation(row, "location_city"))
                    .put("locationState",      managerLocation(row, "location_state"))
                    .put("companyLocationId",  managerLocationId(row))
            .put("companyLogoUrl", logoUrl)
                    .put("companyDomain", companyIdentity(row, "company_domain"))
                    .put("companyBrandfetchIconUrl", companyIdentity(row, "company_brandfetch_icon_url"))
            .put("createdAt", row.getOffsetDateTime("created_at").toString())
            .put("careerHistory", row.getJsonArray("career_history"))
            .put("slug", row.getString("slug"))
            .put("companySlug", row.getString("company_slug"))
            // Industry of the manager's company. Null until the AI classifier has run for that
            // company; the frontend renders the link only when it is present.
            .put("industry", row.getString("industry"))
            .put("industrySlug", org.werkpages.service.IndustryTaxonomy.slug(row.getString("industry")));
    }

    // ── GET /api/managers/similar ─────────────────────────────────────────────

    public void handleGetSimilarManagers(RoutingContext ctx) {
        String name    = ctx.queryParam("name").stream().findFirst().orElse(null);
        String company = ctx.queryParam("company").stream().findFirst().orElse(null);
        service.getSimilarManagers(name, company)
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/companies/listing ────────────────────────────────────────────

    public void handleGetCompanyListing(RoutingContext ctx) {
        service.getCompanyListing()
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/companies/by-name ────────────────────────────────────────────

    public void handleGetCompanyProfile(RoutingContext ctx) {
        String company = ctx.queryParam("company").stream().findFirst().orElse(null);
        // What the reader clicked in the picker, when they arrived that way. Optional, untrusted,
        // and applied only where it improves the stored identity - see getCompanyProfile.
        String pickedDomain  = ctx.queryParam("pickedDomain").stream().findFirst().orElse(null);
        String pickedLogoUrl = ctx.queryParam("pickedLogoUrl").stream().findFirst().orElse(null);
        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth).compose(auth0Id -> io.vertx.core.Future.all(
            service.getCompanyProfile(company, pickedDomain, pickedLogoUrl),
            service.isContributor(auth0Id)
        )).onSuccess(cf -> {
            JsonObject json = cf.resultAt(0);
            boolean contributed = cf.resultAt(1);
            /*
              THE CONTRIBUTION GATE, and it covers BOTH category panels.

              The employment-attributed averages are the same kind of analytic as the affiliation
              ones beside them and are gated identically. Adding the figures without adding them
              here would have published, to everybody, exactly the breakdown the gate exists to
              withhold - and it would have been invisible, because the frontend hides the panel
              either way. CLAUDE.md section 23: visual hiding is not access enforcement.

              The headline employment count and average stay public, like totalReviews and
              avgRating. It is the per-category breakdown that is contribution-gated.
            */
            if (!contributed) {
                json.put("categoryAverages", new JsonObject());
                json.put("employmentCategoryAverages", new JsonObject());
            }
            ctx.response().putHeader("Content-Type", "application/json").end(json.encode());
        }).onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/companies/by-slug/{companySlug} ──────────────────────────────

    public void handleGetCompanyBySlug(RoutingContext ctx) {
        String slug = ctx.pathParam("companySlug");
        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth).compose(auth0Id -> io.vertx.core.Future.all(
            service.getCompanyBySlug(slug),
            service.isContributor(auth0Id)
        )).onSuccess(cf -> {
            JsonObject json = cf.resultAt(0);
            boolean contributed = cf.resultAt(1);
            /*
              THE CONTRIBUTION GATE, and it covers BOTH category panels.

              The employment-attributed averages are the same kind of analytic as the affiliation
              ones beside them and are gated identically. Adding the figures without adding them
              here would have published, to everybody, exactly the breakdown the gate exists to
              withhold - and it would have been invisible, because the frontend hides the panel
              either way. CLAUDE.md section 23: visual hiding is not access enforcement.

              The headline employment count and average stay public, like totalReviews and
              avgRating. It is the per-category breakdown that is contribution-gated.
            */
            if (!contributed) {
                json.put("categoryAverages", new JsonObject());
                json.put("employmentCategoryAverages", new JsonObject());
            }
            ctx.response().putHeader("Content-Type", "application/json").end(json.encode());
        }).onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/managers/by-slug/{managerSlug} ───────────────────────────────

    public void handleGetManagerBySlug(RoutingContext ctx) {
        String managerSlug         = ctx.pathParam("managerSlug");
        String expectedCompanySlug = ctx.queryParam("expectedCompanySlug").stream().findFirst().orElse(null);

        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth).compose(auth0Id ->
            service.getManagerBySlug(managerSlug, auth0Id)
            .compose(row -> io.vertx.core.Future.all(
                service.hasReported(row.getLong("id"), auth0Id),
                service.isContributor(auth0Id)
            ).map(cf -> {
                JsonObject response = buildManagerResponse(row, cf.resultAt(0), cf.resultAt(1));
                if (expectedCompanySlug != null && !expectedCompanySlug.isBlank()) {
                    String currentCompanySlug = row.getString("company_slug");
                    if (currentCompanySlug != null && !currentCompanySlug.equals(expectedCompanySlug)) {
                        response.put("canonicalPath", "/companies/" + currentCompanySlug + "/managers/" + row.getString("slug"));
                    }
                }
                return response;
            })))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/companies ────────────────────────────────────────────────────

    public void handleGetCompanies(RoutingContext ctx) {
        service.getCompanies()
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/companies/suggest ────────────────────────────────────────────

    /**
     * POST /api/companies - the only route that turns a company name into a company.
     *
     * Exists so that every other write path can take an ID and nothing else. A client that lets
     * someone add a company the picker did not offer calls this first, gets an ID back, and sends
     * the ID onward. That is what makes "the name is display text, the ID is identity" enforceable
     * rather than merely intended.
     */
    public void handleCreateCompany(RoutingContext ctx) {
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { respond(ctx, 400, new JsonObject().put("message", "Request body required")); return; }
        String name = bodyStr(body, "name");

        // Authenticated: creating a company is a write, and an anonymous caller could otherwise
        // fill the directory with names nobody chose.
        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth)
            // The address is passed for the daily cap, hashed before it is stored and never kept
            // in the clear - twelve accounts from one address are still twelve companies.
            .compose(auth0Id -> service.createCompany(name, auth0Id, RateLimitHandler.clientIpOf(ctx)))
            .onSuccess(json -> respond(ctx, 200, json))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/company-locations/suggest ────────────────────────────────────

    /**
     * Places for a company: its buildings, and geography already confirmed for it.
     *
     * <p>Public, because the add and rate forms use it before anybody has signed in — the same
     * reason company suggestions are public.
     */
    public void handleSuggestCompanyLocations(RoutingContext ctx) {
        String q       = ctx.queryParam("q").stream().findFirst().orElse(null);
        String country = ctx.queryParam("country").stream().findFirst().orElse(null);
        String state   = ctx.queryParam("state").stream().findFirst().orElse(null);
        Long companyId = null;
        String rawId   = ctx.queryParam("companyId").stream().findFirst().orElse(null);
        if (rawId != null && !rawId.isBlank()) {
            try { companyId = Long.parseLong(rawId); } catch (NumberFormatException ignored) {}
        }
        String company = ctx.queryParam("company").stream().findFirst().orElse(null);
        service.suggestCompanyLocations(companyId, company, q, country, state)
            .onSuccess(arr -> ctx.response().putHeader("Content-Type", "application/json").end(arr.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    public void handleSuggestCompanies(RoutingContext ctx) {
        String query = ctx.queryParam("query").stream().findFirst().orElse("").trim();
        if (query.isBlank()) {
            ctx.response().putHeader("Content-Type", "application/json").end("[]");
            return;
        }

        // Proxy Clearbit autocomplete server-side to bypass browser CORS restrictions.
        // Returns { name, domain } pairs so the client can render logo.dev logos and
        // show the domain. Falls back to our own DB search if Clearbit is unavailable.
        httpClient.get(443, "autocomplete.clearbit.com", "/v1/companies/suggest")
            .ssl(true)
            .addQueryParam("query", query)
            .timeout(3000)
            .send()
            .compose(res -> {
                if (res.statusCode() == 200) {
                    JsonArray raw = res.bodyAsJsonArray();
                    JsonArray out = new JsonArray();
                    for (Object obj : raw) {
                        JsonObject item = (JsonObject) obj;
                        String name   = item.getString("name");
                        String domain = item.getString("domain");
                        if (name != null && !name.isBlank() && domain != null && !domain.isBlank()) {
                            out.add(new JsonObject().put("name", name).put("domain", domain));
                        }
                        if (out.size() >= 6) break;
                    }
                    /*
                      Attach any Brandfetch icon we have ALREADY resolved for these domains.

                      The picker could only ever render logo.dev, so when its monthly quota ran
                      out the dropdown went blank - including for companies whose logo we already
                      hold. This is one lookup against our own table: no third-party call and
                      nothing metered, so a suggestion we have never seen simply has no icon.
                    */
                    if (!out.isEmpty()) return attachKnownIcons(out);
                }
                return service.suggestCompanies(query);
            })
            .recover(err -> service.suggestCompanies(query))
            .onSuccess(arr -> ctx.response().putHeader("Content-Type", "application/json").end(arr.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/stats ────────────────────────────────────────────────────────

    public void handleGetStats(RoutingContext ctx) {
        service.getStats()
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }


    // ── POST /api/managers/search ────────────────────────────────────────────

    /**
     * A COMPLETED four-field search.
     *
     * <p>The same matching the GET performs, plus the one thing that makes this a write: the
     * company is resolved, and created when we do not hold it. That runs alongside the matcher
     * rather than before it, so the tiles do not queue behind a company insert.
     *
     * <p>Still publishes no manager. Deciding that somebody exists belongs to find-or-create and
     * to the ghost endpoint, and nothing here changes which rows are servable.
     */
    public void handleSearchManagers(RoutingContext ctx) {
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) {
            respond(ctx, 400, new JsonObject().put("error", "Missing request body"));
            return;
        }
        String firstName = body.getString("firstName");
        String lastName  = body.getString("lastName");
        if (firstName == null || firstName.isBlank() || lastName == null || lastName.isBlank()) {
            respond(ctx, 400, new JsonObject().put("error", "firstName and lastName are required"));
            return;
        }
        // Null-safe throughout: the client sends these as null when the person left them empty,
        // and a search must not fail on an absent optional field.
        String company = body.getString("company");
        String title   = body.getString("title");
        Long   cid     = body.getLong("companyId");
        int limit  = body.getInteger("limit", 8);
        int offset = body.getInteger("offset", 0);

        service.discoverByName(firstName, lastName, company, title, cid, limit, offset,
                               true, RateLimitHandler.clientIpOf(ctx))
            .onSuccess(result -> ctx.response()
                .putHeader("Content-Type", "application/json")
                .end(result.encode()))
            .onFailure(err -> handleError(ctx, err));
    }




    // ── POST /api/managers/role-claim-draft ──────────────────────────────────

    /** Revision-guarded autosave of the contributor's selection. Finalizes nothing. */
    public void handleAutosaveRoleClaim(RoutingContext ctx) {
        if (!RoleClaimService.roleAwareSubmissionEnabled()) {
            respond(ctx, 404, new JsonObject().put("error", "Not found"));
            return;
        }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) {
            respond(ctx, 400, new JsonObject().put("error", "Missing request body"));
            return;
        }
        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth)
            .compose(auth0Id -> service.autosaveRoleClaim(auth0Id, body))
            .onSuccess(result -> ctx.response()
                .putHeader("Content-Type", "application/json")
                .end(result.encode()))
            .onFailure(err -> {
                if (err instanceof IllegalArgumentException) {
                    respond(ctx, 400, new JsonObject().put("error", err.getMessage()));
                } else {
                    handleError(ctx, err);
                }
            });
    }

    // ── GET /api/managers/:id/selectable-employments ──────────────────────────

    /**
     * Which jobs a contributor can say they worked under, for a manager they have already opened.
     *
     * <p>The review form on a manager's profile asked the contributor to TYPE the title and the
     * company. Nothing linked the answer to an employment, so the rating carried a remembered
     * string and {@code legacy_rating_employer} was left to match it back to an employer by name.
     * This is the list the form offers instead.
     *
     * <p>Identification cannot serve this. It answers "who do you mean" from a NAME, and here the
     * person is already chosen, so re-asking would mean splitting the name and trusting the
     * matcher to return the profile the reader is already looking at.
     *
     * <p>Read-only and creates nothing. FEATURE GATED on the same flag as its siblings: until the
     * whole role-aware flow is verified, this endpoint does not exist as far as the public is
     * concerned, and the form keeps the typed fields.
     */
    public void handleSelectableEmployments(RoutingContext ctx) {
        if (!RoleClaimService.roleAwareSubmissionEnabled()) {
            respond(ctx, 404, new JsonObject().put("error", "Not found"));
            return;
        }
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        service.employmentsForManager(managerId)
            .onSuccess(result -> ctx.response()
                .putHeader("Content-Type", "application/json")
                .end(result.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── POST /api/managers/rate-with-role ────────────────────────────────────

    /**
     * The role-aware submission. One transaction, and no path back to the matcher.
     *
     * <p><b>Failure returns a failure.</b> There is deliberately no fallback to
     * {@code createManager} or the legacy submission here: those run the fuzzy attachment, so
     * "retry the old way" would quietly attach the rating to whichever manager was within one edit
     * of the typed name - the exact behaviour this phase removes, reached only when something has
     * already gone wrong and nobody is watching.
     *
     * <p>So the client keeps the contributor's answers and shows an error. A submission the person
     * can retry is recoverable; a rating silently filed against the wrong human is not.
     */
    public void handleRateWithRole(RoutingContext ctx) {
        if (!RoleClaimService.roleAwareSubmissionEnabled()) {
            respond(ctx, 404, new JsonObject().put("error", "Not found"));
            return;
        }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) {
            respond(ctx, 400, new JsonObject().put("error", "Missing request body"));
            return;
        }
        /*
          Anonymous is legitimate and resolves to null: a signed-out contributor submits, and the
          claim is adopted when they return and sign in. Absent means anonymous, never an error.

          The endpoint declares no security, so the token is verified HERE rather than trusted. An
          unverified subject would let a caller write a rating under somebody else's account, and
          an unparseable token degrades to anonymous rather than failing: the contribution is worth
          more than the attribution.
        */
        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth)
            .compose(auth0Id -> service.submitRoleAwareRating(auth0Id, body))
            .onSuccess(result -> ctx.response()
                .putHeader("Content-Type", "application/json")
                .end(result.encode()))
            .onFailure(err -> {
                String msg = err.getMessage() == null ? "" : err.getMessage();
                // The cap is a product outcome with its own status, so the client can say "you
                // have already rated this manager twice" rather than showing a generic failure.
                if (msg.contains("already used both")) {
                    respond(ctx, 409, new JsonObject().put("error", msg));
                } else if (msg.contains("role_claims_one_per_contributor_per_role")) {
                    /*
                      ONE RATING PER PERSON PER JOB, SAID AS A PRODUCT OUTCOME.

                      The database enforces this with a unique index, and the index was the only
                      thing enforcing it: nothing checked first, so a contributor rating a job they
                      had already rated got a raw 23505 out of the driver, a 500 from here, and
                      "We couldn't save your rating" on screen - which reads as the platform being
                      broken rather than as the rule it is.

                      409, with words somebody can act on. The rating itself is not lost: their
                      first one still stands, which is the whole point of the rule.
                    */
                    respond(ctx, 409, new JsonObject().put(
                        "error", "You've already rated this job. Pick a different job, or edit your existing rating."));
                } else if (err instanceof IllegalArgumentException
                           || msg.contains("no longer available")
                           || msg.contains("changed while it was being submitted")) {
                    respond(ctx, 400, new JsonObject().put("error", msg));
                } else {
                    handleError(ctx, err);
                }
            });
    }

    // ── POST /api/managers/identify ──────────────────────────────────────────

    /**
     * Candidates and their employments, so the CONTRIBUTOR decides. Creates nothing.
     *
     * <p><b>Feature gated, and it answers 404 rather than 403 when closed.</b> A disabled endpoint
     * should not advertise itself: 403 tells a prober that the route exists and is worth coming
     * back to, while 404 is indistinguishable from a route that was never deployed. The flag is
     * off, so as far as the public is concerned this is not here yet.
     *
     * <p>Null-safe on company, title and companyId throughout. A contributor who knows the name
     * and not the employer must still get candidates, because company and title classify and rank
     * name matches and never filter them out. Omitting {@code nullable: true} from the schema
     * while the handler sends null is how /find was broken before; the schema carries it and a
     * router-level test covers it, because a service-level test cannot see a validation layer it
     * does not go through.
     */
    public void handleIdentifyManager(RoutingContext ctx) {
        if (!RoleClaimService.roleAwareSubmissionEnabled()) {
            respond(ctx, 404, new JsonObject().put("error", "Not found"));
            return;
        }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) {
            respond(ctx, 400, new JsonObject().put("error", "Missing request body"));
            return;
        }
        String firstName = body.getString("firstName");
        String lastName  = body.getString("lastName");
        if (firstName == null || firstName.isBlank() || lastName == null || lastName.isBlank()) {
            respond(ctx, 400, new JsonObject().put("error", "firstName and lastName are required"));
            return;
        }
        /*
          EVERYTHING BUT THE NAME IS OPTIONAL, and always was: company and title never filtered
          this search, they only ranked it. The search screen asks for a name and, if the
          contributor offers it, a country.
        */
        String company = body.getString("company");
        String title   = body.getString("title");
        Long   cid     = body.getLong("companyId");
        String country = body.getString("country");

        service.identifyManager(firstName, lastName, company, title, cid, country)
            .onSuccess(result -> ctx.response()
                .putHeader("Content-Type", "application/json")
                .end(result.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/me/submitted-managers ───────────────────────────────────────

    public void handleGetMySubmittedManagers(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        service.getMySubmittedManagers(auth0Id)
            .onSuccess(rows -> {
                JsonArray data = new JsonArray();
                for (Row row : rows) {
                    String co = row.getString("company");
                    String logo = row.getString("company_logo_url");
                    if (logo == null) logo = CompanyLogoUtils.resolveLogoUrl(co);
                    data.add(new JsonObject()
                        .put("id", row.getLong("id"))
                        .put("name", row.getString("name"))
                        .put("company", co)
                        /*
                          The company row, not just its label. A company page decides which of
                          these tiles belong to it, and deciding that on the name would put a
                          submission filed as "Revvity Inc." on no page at all - or on the wrong
                          one. The identity travels with the tile.
                        */
                        .put("companyId", row.getLong("company_id"))
                        .put("title", row.getString("title"))
                        .put("image", row.getString("image"))
                        .put("overallRating", row.getBigDecimal("overall_rating"))
                        .put("reviews", row.getInteger("reviews_count"))
                        .put("bio", row.getString("bio"))
                        .put("status", row.getString("status"))
                        .put("approvalStatus", row.getString("approval_status"))
                        .put("linkedinUrl", row.getString("linkedin_url"))
                        .put("country", row.getString("country"))
                    // Selected alongside country so an edited location can be shown back.
                    .put("state",   managerLocation(row, "state"))
                    .put("city",    managerLocation(row, "city"))
                    /*
                      The exact place, when one was chosen. country/state/city is the coarse
                      answer; a manager pinned to a real address has one of these too, and
                      without it the profile showed only the city for somebody who had been
                      placed at a specific building.
                    */
                    .put("locationName",       managerLocation(row, "location_name"))
                    .put("locationStreet",     managerLocation(row, "location_street"))
                    .put("locationPostalCode", managerLocation(row, "location_postal_code"))
                    .put("locationCity",       managerLocation(row, "location_city"))
                    .put("locationState",      managerLocation(row, "location_state"))
                    .put("companyLocationId",  managerLocationId(row))
                        .put("companyLogoUrl", logo)
                        // Same identity every other surface gets - see companyIdentity().
                        .put("companyDomain", companyIdentity(row, "company_domain"))
                        .put("companyBrandfetchIconUrl", companyIdentity(row, "company_brandfetch_icon_url"))
                        .put("createdAt", row.getOffsetDateTime("created_at").toString())
                    );
                }
                ctx.response().putHeader("Content-Type", "application/json")
                    .end(new JsonObject().put("data", data).encode());
            })
            .onFailure(err -> handleError(ctx, err));
    }

    // ── POST /api/managers ────────────────────────────────────────────────────


    /**
     * Why this submission has no location, or null when it has one.
     *
     * <p>The form shows the location as required and will not advance without it. That is a good
     * prompt and no kind of guarantee: a client posting to this endpoint directly bypasses every
     * line of it, and the rule that matters - a published manager says where the work happened -
     * has to hold wherever the request came from.
     *
     * <p><b>A manual answer satisfies this.</b> The requirement is that the question was ANSWERED,
     * never that the corpus was able to answer it, so somebody whose workplace is missing from the
     * corpus, or who submitted while it was unreachable, passes here exactly as a picked
     * suggestion does. Requiring a corroborated place would make an unavailable corpus the reason
     * nobody can contribute, which is the failure this whole path was reworked to remove.
     *
     * <p>Checked HERE rather than in the service because the service is also how the search paths
     * build managers, and those legitimately have no location at all. This is the add-manager
     * endpoint, where somebody filled a form in.
     */
    private static String missingLocation(JsonObject body) {
        if (body == null) return "Missing request body";
        String precision = body.getString("declaredPrecision");
        String source    = body.getString("declaredSource");
        String text      = body.getString("declaredText");
        boolean manual   = "manual".equals(source) && text != null && !text.isBlank();
        if (manual) return null;
        // Whitespace is not an answer, and neither is a precision with nothing underneath it.
        if (precision != null && !precision.isBlank()) return null;
        return "A location is required";
    }

    public void handleCreateManager(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        JsonObject body = ctx.getBodyAsJson();
        GeoUtils.stampGeo(ctx, body);
        String missingLocation = missingLocation(body);
        if (missingLocation != null) { respond(ctx, 400, new JsonObject().put("error", missingLocation)); return; }
        String company = body != null ? body.getString("company") : null;
        String logoUrl = pickedLogoOr(body, company);

        service.createManager(auth0Id, body, logoUrl, SubmissionContext.of(GeoUtils.observed(ctx), body))
            .onSuccess(row -> {
                JsonObject response = new JsonObject()
                    .put("id", row.getLong("id"))
                    .put("name", row.getString("name"))
                    .put("company", row.getString("company"))
                    .put("title", row.getString("title"))
                    .put("image", row.getString("image"))
                    .put("overallRating", row.getBigDecimal("overall_rating"))
                    .put("reviews", row.getInteger("reviews_count"))
                    .put("bio", row.getString("bio"))
                    .put("status", row.getString("status"))
                    .put("approvalStatus", row.getString("approval_status"))
                    .put("categoryAverages", row.getJsonObject("category_averages"))
                    .put("linkedinUrl", row.getString("linkedin_url"))
                    .put("country", row.getString("country"))
                    // Selected alongside country so an edited location can be shown back.
                    .put("state",   managerLocation(row, "state"))
                    .put("city",    managerLocation(row, "city"))
                    /*
                      The exact place, when one was chosen. country/state/city is the coarse
                      answer; a manager pinned to a real address has one of these too, and
                      without it the profile showed only the city for somebody who had been
                      placed at a specific building.
                    */
                    .put("locationName",       managerLocation(row, "location_name"))
                    .put("locationStreet",     managerLocation(row, "location_street"))
                    .put("locationPostalCode", managerLocation(row, "location_postal_code"))
                    .put("locationCity",       managerLocation(row, "location_city"))
                    .put("locationState",      managerLocation(row, "location_state"))
                    .put("companyLocationId",  row.getColumnIndex("company_location_id") >= 0
                                                 ? row.getLong("company_location_id") : null)
                    .put("state", row.getString("state"))
                    .put("city", row.getString("city"))
                    .put("createdAt", row.getOffsetDateTime("created_at").toString())
                    .put("careerHistory", new JsonArray())
                    .put("slug", row.getString("slug"));
                ctx.response().setStatusCode(201).putHeader("Content-Type", "application/json").end(response.encode());
            })
            .onFailure(err -> handleError(ctx, err));
    }

    // ── PUT /api/managers/:id ─────────────────────────────────────────────────

    public void handleUpdateManager(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        JsonObject updateBody = ctx.getBodyAsJson();
        if (updateBody != null) {
            String newCompany = updateBody.getString("company");
            if (newCompany != null && !newCompany.isBlank()) {
                String resolvedLogo = CompanyLogoUtils.resolveLogoUrl(newCompany);
                if (resolvedLogo != null) updateBody.put("resolvedLogoUrl", resolvedLogo);
            }
        }
        service.updateManager(auth0Id, managerId, updateBody)
            .onSuccess(json -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── POST /api/managers/:id/reviews ────────────────────────────────────────

    public void handleCreateManagerReview(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID format")); return;
        }
        JsonObject body = ctx.getBodyAsJson();
        String resolvedLogoUrl = CompanyLogoUtils.resolveLogoUrl(body != null ? body.getString("managerCompany") : null);
        service.createReview(auth0Id, managerId, body, resolvedLogoUrl, SubmissionContext.of(GeoUtils.observed(ctx), body))
            .onSuccess(row -> {
                JsonObject ratings = new JsonObject()
                    .put("Communication Style",               row.getBigDecimal("communication_style"))
                    .put("Perceived Approachability",         row.getBigDecimal("perceived_approachability"))
                    .put("Perceived Clarity of Expectations", row.getBigDecimal("perceived_clarity_of_expectations"))
                    .put("Feedback Style",                    row.getBigDecimal("feedback_style"))
                    .put("Perceived Supportiveness",          row.getBigDecimal("perceived_supportiveness"))
                    .put("Decision Making Style",             row.getBigDecimal("decision_making_style"))
                    .put("Organization and Planning Style",   row.getBigDecimal("organization_and_planning_style"))
                    .put("Delegation Style",                  row.getBigDecimal("delegation_style"))
                    .put("Perceived Professional Demeanor",   row.getBigDecimal("perceived_professional_demeanor"))
                    .put("Overall Working Experience",        row.getBigDecimal("overall_working_experience"));
                JsonObject response = new JsonObject()
                    .put("id", row.getUUID("id").toString())
                    .put("managerId", row.getLong("manager_id"))
                    .put("author", row.getString("author"))
                    .put("overallRating", row.getBigDecimal("overall_rating"))
                    .put("ratings", ratings)
                    .put("managerCompany", row.getString("manager_company"))
                    .put("managerTitle", row.getString("manager_title"))
                    .put("text", row.getString("text"))
                    .put("verified", row.getBoolean("verified"))
                    .put("helpfulCount", row.getInteger("helpful_count"))
                    .put("createdAt", row.getOffsetDateTime("created_at").toString())
                    .put("workedFrom", row.getLocalDate("worked_from") != null ? row.getLocalDate("worked_from").toString() : null)
                    .put("workedUntil", row.getLocalDate("worked_until") != null ? row.getLocalDate("worked_until").toString() : null);
                ctx.response().setStatusCode(201).putHeader("Content-Type", "application/json").end(response.encode());
            })
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/managers/:id/reviews ─────────────────────────────────────────

    public void handleGetManagerReviews(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        String sortBy = ctx.queryParam("sortBy").stream().findFirst().orElse("recent");
        int limit  = parseIntParam(ctx.queryParam("limit").stream().findFirst().orElse("50"),  50, 1, 200);
        int offset = parseIntParam(ctx.queryParam("offset").stream().findFirst().orElse("0"),  0,  0, Integer.MAX_VALUE);
        String userIdParam = ctx.queryParam("userId").stream().findFirst().orElse(null);
        UUID userId = null;
        if (userIdParam != null) {
            try { userId = UUID.fromString(userIdParam); }
            catch (IllegalArgumentException e) { respond(ctx, 400, new JsonObject().put("error", "Invalid userId format")); return; }
        }
        // The caller's own identity comes from the token; the userId parameter above is only a
        // display filter and carries no authority.
        service.getManagerReviews(managerId, limit, offset, sortBy, userId, ctx.get("auth0Id"))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/managers/:id/career-segments ─────────────────────────────────

    public void handleGetManagerCareerSegments(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        int limit  = parseIntParam(ctx.queryParam("limit").stream().findFirst().orElse("20"),  20, 1, 50);
        int offset = parseIntParam(ctx.queryParam("offset").stream().findFirst().orElse("0"),   0, 0, Integer.MAX_VALUE);
        service.getManagerCareerSegments(managerId, limit, offset, ctx.get("auth0Id"))
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── PUT /api/managers/:managerId/reviews/:reviewId ────────────────────────

    public void handleUpdateReview(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        UUID reviewId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
            reviewId  = UUID.fromString(ctx.pathParam("reviewId"));
        } catch (Exception e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid managerId or reviewId")); return;
        }
        service.updateReview(auth0Id, managerId, reviewId, ctx.getBodyAsJson())
            .onSuccess(row -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json")
                .end(ManagerService.buildReviewJson(row).encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── DELETE /api/managers/:managerId/reviews/:reviewId ─────────────────────

    /**
     * UNLINK, the contributor-facing replacement for deleting a rating.
     *
     * <p>POST rather than DELETE, on a sub-resource, because nothing is removed: the rating stays
     * published and only the ownership link is severed. Using DELETE would tell every client and
     * every proxy that this removes the thing named in the path, which is the opposite of what it
     * does.
     */
    public void handleUnlinkManagerReview(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        UUID reviewId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
            reviewId  = UUID.fromString(ctx.pathParam("reviewId"));
        } catch (Exception e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid managerId or reviewId")); return;
        }
        service.unlinkReview(auth0Id, managerId, reviewId)
            .onSuccess(json -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    public void handleDeleteManagerReview(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        UUID reviewId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
            reviewId  = UUID.fromString(ctx.pathParam("reviewId"));
        } catch (Exception e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid managerId or reviewId")); return;
        }
        service.deleteReview(auth0Id, managerId, reviewId)
            .onSuccess(json -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── POST /api/managers/:managerId/reviews/:reviewId/replace ──────────────

    public void handleReplaceManagerReview(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        UUID reviewId;
        try {
            managerId = Long.parseLong(ctx.pathParam("managerId"));
            reviewId  = UUID.fromString(ctx.pathParam("reviewId"));
        } catch (Exception e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid managerId or reviewId")); return;
        }
        JsonObject body = ctx.body().asJsonObject();
        String resolvedLogoUrl = CompanyLogoUtils.resolveLogoUrl(body != null ? body.getString("managerCompany") : null);
        service.replaceReview(auth0Id, managerId, reviewId, body, resolvedLogoUrl)
            .onSuccess(row -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("success", true).encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/me/reviews ───────────────────────────────────────────────────

    public void handleGetMyReviews(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        int limit  = parseIntParam(ctx.queryParam("limit").stream().findFirst().orElse("50"),  50, 1, 50);
        int offset = parseIntParam(ctx.queryParam("offset").stream().findFirst().orElse("0"),   0, 0, Integer.MAX_VALUE);
        service.getMyReviews(auth0Id, limit, offset)
            .onSuccess(json -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/users/me/has-contributed ────────────────────────────────────

    public void handleHasContributed(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        service.hasContributed(auth0Id)
            .onSuccess(json -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── POST /api/managers/:id/edit-requests ──────────────────────────────────

    public void handleCreateEditRequest(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        service.createEditRequest(auth0Id, managerId, ctx.getBodyAsJson())
            .onSuccess(json -> ctx.response().setStatusCode(201).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/managers/:id/employments ─────────────────────────────────────

    /**
     * The manager's employments, each with the id the career editor identifies it by.
     *
     * <p>No authentication, deliberately. A logged-out visitor has to be able to open the editor
     * and fill it in - they are asked to sign in at submit and never before - so this read cannot
     * require an account. It publishes nothing the profile does not.
     */
    public void handleGetEmployments(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        service.getEmploymentsForEditing(managerId)
            .onSuccess(list -> respond(ctx, 200, new JsonObject().put("data", list)))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── POST /api/managers/:id/career-edit ────────────────────────────────────

    /**
     * One contribution correcting any number of a manager's employments, plus their name.
     *
     * <p>401 when nobody is signed in, which the form handles by sending them to sign in with a
     * returnTo back to the editor. The fields are never hidden behind that: the person fills the
     * whole thing in first and is asked for an account only when they submit.
     */
    public void handleCareerEdit(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) { respond(ctx, 401, new JsonObject().put("error", "Unauthorized")); return; }
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        service.createCareerEditRequest(auth0Id, managerId, ctx.getBodyAsJson())
            .onSuccess(json -> ctx.response().setStatusCode(201)
                .putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── GET /api/managers/:id/pending-edits ───────────────────────────────────

    public void handleGetPendingEditsForManager(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID")); return;
        }
        final long finalManagerId = managerId;
        AuthTokenUtils.verifiedAuth0Id(ctx, jwtAuth)
            .compose(auth0Id -> service.getPendingEditsForManager(finalManagerId, auth0Id))
            .onSuccess(json -> ctx.response().setStatusCode(200).putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    // ── Ghost capture (no auth) ───────────────────────────────────────────────

    /**
     * The logo the person CHOSE in the picker, falling back to one guessed from the name.
     *
     * <p>The picker builds its logo from a RESOLVED domain; the guess turns "Lime" into lime.com,
     * a real and unrelated company, which is where wrong marks come from. When somebody actually
     * picked, their choice is the better answer - and the domain travels inside the url, so the
     * repository can recover it without every signature growing a parameter.
     *
     * <p>Neither value is trusted here. Both go to CompanyRepository, which validates the pair and
     * writes it only where it improves the stored identity.
     */
    static String pickedLogoOr(JsonObject body, String company) {
        String picked = body == null ? null : body.getString("companyLogoUrl");
        if (picked != null && !picked.isBlank()) return picked;
        return CompanyLogoUtils.resolveLogoUrl(company);
    }

    public void handleCreateGhostManager(RoutingContext ctx) {
        JsonObject body = ctx.getBodyAsJson();
        GeoUtils.stampGeo(ctx, body);
        String company = body != null ? body.getString("company") : null;
        String logoUrl = pickedLogoOr(body, company);
        service.createGhostManager(body, logoUrl,
                                   SubmissionContext.of(GeoUtils.observed(ctx), body,
                                                        RateLimitHandler.clientIpOf(ctx)))
            .onSuccess(json -> {
                int status = Boolean.TRUE.equals(json.getBoolean("created")) ? 201 : 200;
                ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json").end(json.encode());
            })
            .onFailure(err -> handleError(ctx, err));
    }

    // ── Drop-off review for existing manager (no auth) ───────────────────────

    /**
     * The manager-rating form's answers as they stand, while it is still being filled in.
     *
     * <p>Never publishes. The drop-off handler below writes a real review; this one writes an
     * internal draft, and the two are deliberately different endpoints so neither can be mistaken
     * for the other.
     */
    public void handleAutosaveReview(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            ctx.response().setStatusCode(400).putHeader("Content-Type", "application/json")
               .end(new JsonObject().put("error", "Invalid manager id").encode());
            return;
        }
        service.autosaveReviewDraft(managerId, ctx.body().asJsonObject())
            .onSuccess(json -> ctx.response().putHeader("Content-Type", "application/json").end(json.encode()))
            .onFailure(err -> handleError(ctx, err));
    }

    public void handleDropOffReview(RoutingContext ctx) {
        long managerId;
        try {
            managerId = Long.parseLong(ctx.pathParam("id"));
        } catch (NumberFormatException e) {
            respond(ctx, 400, new JsonObject().put("error", "Invalid manager ID format")); return;
        }
        JsonObject body = ctx.getBodyAsJson();
        String resolvedLogoUrl = CompanyLogoUtils.resolveLogoUrl(body != null ? body.getString("managerCompany") : null);
        // The same context the signed-in path builds: without it the location the
        // person chose is dropped on the floor. See createDropOffReview.
        service.createDropOffReview(managerId, body, resolvedLogoUrl,
                                    SubmissionContext.of(GeoUtils.observed(ctx), body))
            .onSuccess(v -> ctx.response().setStatusCode(200).end())
            .onFailure(err -> handleError(ctx, err));
    }

    // ── Drop-off draft (no auth) ─────────────────────────────────────────────

    public void handleDropOffDraft(RoutingContext ctx) {
        JsonObject body = ctx.getBodyAsJson();
        GeoUtils.stampGeo(ctx, body);
        String company = body != null ? body.getString("company") : null;
        String logoUrl = CompanyLogoUtils.resolveLogoUrl(company);
        // The address is carried for the daily company cap. The two-argument overload leaves it
        // null, which would have made the cap on this path quietly do nothing.
        service.createDropOffDraft(body, logoUrl,
            SubmissionContext.of(GeoUtils.observed(ctx), body, RateLimitHandler.clientIpOf(ctx)))
            .onSuccess(json -> {
                int status = Boolean.TRUE.equals(json.getBoolean("created")) ? 201 : 200;
                ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json").end(json.encode());
            })
            .onFailure(err -> handleError(ctx, err));
    }

    // ── Anonymous intent capture (no auth, no review) ───────────────────────

    public void handleAnonymousCapture(RoutingContext ctx) {
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { respond(ctx, 400, new JsonObject().put("message", "Request body required")); return; }
        GeoUtils.stampGeo(ctx, body);
        String company = body.getString("company");
        String logoUrl = CompanyLogoUtils.resolveLogoUrl(company);
        // As above: the address is needed for the company cap, and withoutDeclared() keeps it
        // while dropping the half that must never be published.
        service.captureAnonymousSearch(body, logoUrl,
            SubmissionContext.of(GeoUtils.observed(ctx), body, RateLimitHandler.clientIpOf(ctx))
                .withoutDeclared())
            .onSuccess(v -> ctx.response().setStatusCode(202).end())
            .onFailure(err -> handleError(ctx, err));
    }

    // ── Find-or-create ────────────────────────────────────────────────────────

    /**
     * Null-safe trimmed string from a JSON body. Returns {@code ""} both when the key is
     * absent AND when it is explicitly {@code null}. This matters because Vert.x's
     * {@code getString(key, default)} only applies the default for an ABSENT key — a key
     * present with a JSON null returns {@code null}, so {@code .trim()} would NPE. The
     * frontend sends {@code state:null}/{@code city:null} whenever geolocation can't resolve
     * them, so this guard is required (regression: find-or-create 500'd on null geo fields).
     */
    static String bodyStr(JsonObject body, String key) {
        String v = body.getString(key, "");
        return v == null ? "" : v.trim();
    }

    public void handleFindOrCreate(RoutingContext ctx) {
        String auth0Id = ctx.get("auth0Id");
        if (auth0Id == null) {
            respond(ctx, 401, new JsonObject().put("message", "Unauthorized"));
            return;
        }
        JsonObject body = ctx.getBodyAsJson();
        if (body == null) { respond(ctx, 400, new JsonObject().put("message", "Request body required")); return; }
        GeoUtils.stampGeo(ctx, body);

        String firstName = bodyStr(body, "firstName");
        String lastName  = bodyStr(body, "lastName");
        String title     = bodyStr(body, "title");
        String company   = bodyStr(body, "company");
        String country   = bodyStr(body, "country");
        String state     = bodyStr(body, "state");
        String city      = bodyStr(body, "city");

        String logoUrl = CompanyLogoUtils.resolveLogoUrl(company);
        // Present when the user picked a company from the typeahead rather than typing a name
        // nobody has stored yet. Identity comes from here; `company` is what gets displayed.
        Long companyId = body.getLong("companyId");
        service.findOrCreate(auth0Id, firstName, lastName, title, company, country, state, city, logoUrl, companyId,
                             // A search never declares a location, whatever the body claims.
                             SubmissionContext.of(GeoUtils.observed(ctx), body).withoutDeclared())
            .onSuccess(json -> {
                // Back-fill logo on any rows that don't already have one (existing managers)
                io.vertx.core.json.JsonArray data = json.getJsonArray("data");
                if (data != null) {
                    for (int i = 0; i < data.size(); i++) {
                        JsonObject m = data.getJsonObject(i);
                        if (m.getString("companyLogoUrl") == null) {
                            String resolved = CompanyLogoUtils.resolveLogoUrl(m.getString("company"));
                            if (resolved != null) m.put("companyLogoUrl", resolved);
                        }
                    }
                }
                respond(ctx, 200, json);
            })
            .onFailure(err -> handleError(ctx, err));
    }

    // ── Visitor geo (no auth) ─────────────────────────────────────────────────

    /** Echoes the visitor's {country, state, city} as resolved from Cloudflare headers.
     *  Used by the frontend to pre-fill the Add Manager form. Values are null off Cloudflare. */
    public void handleGetGeo(RoutingContext ctx) {
        ctx.response().putHeader("Content-Type", "application/json").end(GeoUtils.geoJson(ctx).encode());
    }

    // ── Shared helpers ────────────────────────────────────────────────────────

    /**
     * SQLSTATE raised by the S4 enforcement trigger when a claimless rating is refused.
     *
     * <p>A custom class, so this layer can recognise the refusal without matching on a message
     * string - which would break the first time somebody reworded the exception.
     */
    private static final String S4_RETIRED_PATH = "S4010";

    // ── POST /api/managers/observe ───────────────────────────────────────────

    /**
     * Records one search observation, and never refuses.
     *
     * <p>Section 10 of the search-flow document: a visitor only knows they are searching, so no
     * challenge or error may appear on this path. So this answers 202 for everything that reaches
     * it - a body it cannot use, a missing field, a database that is down. A failed observation
     * costs one row of learning; a failed search costs the visitor their search, and they cannot
     * tell that apart from the site being broken.
     *
     * <p>One exception, and it is above this method rather than in it: the OpenAPI router validates
     * {@code kind} against its enum and answers 400 before the handler runs. That is deliberate -
     * the kind set is closed and the router enforcing it is better than this method quietly
     * swallowing a typo in a new caller. No visitor sees it either way: the client's union type
     * cannot produce an invalid kind, and the request is fire-and-forget with an empty catch.
     *
     * <p>Anonymous by design. Requiring a session here would mean the pipeline learned only from
     * people who had already joined, which is the opposite of what it is for.
     */
    public void handleObserve(RoutingContext ctx) {
        if (discovery == null) { accepted(ctx, false); return; }
        JsonObject body = ctx.body() == null ? null : ctx.body().asJsonObject();
        if (body == null) { accepted(ctx, false); return; }

        DiscoveryTypes.ObservationKind kind =
            DiscoveryTypes.ObservationKind.fromWireName(body.getString("kind"));
        if (kind == null) { accepted(ctx, false); return; }

        JsonObject payload = new JsonObject()
            .put("name",    trimmedOrNull(body.getString("name")))
            .put("company", trimmedOrNull(body.getString("company")))
            .put("title",   trimmedOrNull(body.getString("title")))
            .put("country", trimmedOrNull(body.getString("country")))
            .put("state",   trimmedOrNull(body.getString("state")));

        /*
          A SELECTION MUST NAME WHAT WAS SELECTED, or it is not a selection: the database
          constraint refuses it and the write would be wasted. Checked here so the caller gets the
          same 202 either way rather than a surprise.
        */
        Long selected = body.getLong("selectedManagerId");
        if (kind == DiscoveryTypes.ObservationKind.MANAGER_SELECTED && selected == null) {
            accepted(ctx, false);
            return;
        }

        discovery.observe(uuidOrNull(body.getString("captureToken")),
                          uuidOrNull(body.getString("searchAttemptId")),
                          null, kind, payload, body.getLong("companyId"), null, selected)
            .onComplete(ignored -> accepted(ctx, true));
    }

    private static void accepted(RoutingContext ctx, boolean recorded) {
        ctx.response().setStatusCode(202).putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("recorded", recorded).encode());
    }

    private static String trimmedOrNull(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }

    /** Null for anything unparseable: this path records less rather than refusing. */
    private static java.util.UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return java.util.UUID.fromString(raw.trim());
        } catch (IllegalArgumentException notAUuid) {
            return null;
        }
    }

    /** Wired after construction, like the other optional services. */
    public ManagersHandler withDiscovery(ManagerDiscoveryService discovery) {
        this.discovery = discovery;
        return this;
    }

    private ManagerDiscoveryService discovery;

    static void handleError(RoutingContext ctx, Throwable err) {
        /*
          410 GONE, NOT 500, and the design is explicit about it: an old client submitting to the
          retired path must get "a 410 with an explanatory body, not a 500 from a CHECK".

          The difference matters to whoever is holding the old client. A 500 says "this is broken,
          try again"; a 410 says "this way of submitting no longer exists", which is true and is
          actionable. It also keeps a predictable refusal out of the error logs, where it would
          otherwise look like a defect every time an old build submitted.

          Checked before the ServiceException branch because the trigger's error arrives as a
          PgException from deep in the write path, wrapped or not, and the cause chain is walked
          rather than assumed to be one level deep.
        */
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof io.vertx.pgclient.PgException pg
                && S4_RETIRED_PATH.equals(pg.getSqlState())) {
                ctx.response()
                    .setStatusCode(410)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                        .put("error", "role_required")
                        .put("message",
                             "Ratings must now be attached to a job. Please reload the page to "
                           + "get the current version of the form.")
                        .encode());
                return;
            }
            if (t.getCause() == t) break;        // a self-referencing cause would spin for ever
        }

        if (err instanceof ServiceException se) {
            ctx.response()
                .setStatusCode(se.getStatusCode())
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("message", se.getMessage()).encode());
        } else {
            System.err.println("ERROR " + ctx.request().method() + " " + ctx.request().path() + ": " + err);
            ctx.response()
                .setStatusCode(500)
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("message", "Internal server error").encode());
        }
    }

    private static void respond(RoutingContext ctx, int status, JsonObject body) {
        ctx.response().setStatusCode(status).putHeader("Content-Type", "application/json").end(body.encode());
    }

    private static int parseIntParam(String raw, int defaultVal, int min, int max) {
        if (raw == null) return defaultVal;
        try { return Math.min(max, Math.max(min, Integer.parseInt(raw))); }
        catch (NumberFormatException e) { return defaultVal; }
    }


    /**
     * The company's resolved identity, for the logo chain.
     *
     * <p>A logo provider is only ever given a domain somebody established - never one derived
     * from the company name. A guessed domain that happens to resolve renders a DIFFERENT
     * company's logo with full confidence, which is how "Lime" spent months showing lime.com's
     * mark. Absent means the client shows its letter tile, which is the honest answer.
     */
    private static String companyIdentity(io.vertx.sqlclient.Row row, String column) {
        if (row.getColumnIndex(column) < 0) return null;
        String v = row.getString(column);
        return v == null || v.isBlank() ? null : v;
    }

    /** Fills in brandfetchIconUrl on picker suggestions from logos we have already resolved. */
    private io.vertx.core.Future<JsonArray> attachKnownIcons(JsonArray suggestions) {
        java.util.List<String> domains = new java.util.ArrayList<>();
        for (Object o : suggestions) domains.add(((JsonObject) o).getString("domain"));
        return service.iconsByDomain(domains).map(icons -> {
            for (Object o : suggestions) {
                JsonObject s = (JsonObject) o;
                String d = s.getString("domain");
                String icon = d == null ? null : icons.get(d.trim().toLowerCase());
                if (icon != null) s.put("brandfetchIconUrl", icon);
            }
            return suggestions;
        }).otherwise(suggestions);
    }

    /**
     * A manager location column when the query selected it, else null.
     *
     * <p><b>Sub-country detail is published only when somebody confirmed it.</b> {@code country}
     * always is; everything finer depends on {@code location_source}.
     *
     * <p>The distinction is provenance, not approval status. {@code createAutoApproved} stamps the
     * SEARCHER's Cloudflare geography onto the manager they were looking for, so a ghost's city is
     * frequently about a different person in a different place - and the person named has never
     * seen it, let alone agreed to it. But a ghost whose location somebody has since EDITED is a
     * declaration like any other and must be shown, which is exactly what keying this on
     * {@code approval_status} got wrong: the edit saved and could never be displayed.
     *
     * <p>V72 sets the same policy in the data and explains it at length: it revoked V70's state
     * promotion for visitor-inferred rows while deliberately keeping their country, "already
     * displayed on every manager profile today, ghost or not, and already correctable through the
     * edit-request flow - so recording it as declared publishes nothing new".
     */
    private static String managerLocation(io.vertx.sqlclient.Row row, String column) {
        if (row.getColumnIndex(column) < 0) return null;
        if (!"country".equals(column) && !locationConfirmed(row)) return null;
        String v = row.getString(column);
        return v == null || v.isBlank() ? null : v;
    }

    /** The exact workplace id - the most identifying value of all, so it follows the same rule. */
    private static Long managerLocationId(io.vertx.sqlclient.Row row) {
        if (row.getColumnIndex("company_location_id") < 0 || !locationConfirmed(row)) return null;
        return row.getLong("company_location_id");
    }

    /**
     * Whether this row's location is somebody's answer rather than a visitor's headers.
     *
     * <p>A null source means nothing was ever declared - V72 only labelled rows that already had a
     * {@code declared_precision} - so it is treated as unconfirmed. That costs nothing, because a
     * row with no declared location has no sub-country detail to withhold.
     *
     * <p>Fails OPEN when the query did not select the column, rather than silently blanking the
     * location on every endpoint whose projection has not been updated. The three public manager
     * reads do select it.
     */
    private static boolean locationConfirmed(io.vertx.sqlclient.Row row) {
        if (row.getColumnIndex("location_source") < 0) return true;
        String source = row.getString("location_source");
        if (source == null) return false;
        return switch (source) {
            case "contributor_declared", "company_location", "legacy_form_confirmed" -> true;
            // legacy_visitor_inferred, and anything added later that has not been considered here.
            default -> false;
        };
    }

}
