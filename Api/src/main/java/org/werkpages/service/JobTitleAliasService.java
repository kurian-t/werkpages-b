package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Row;

import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.repository.JobTitleAliasRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Resolving job titles the product does not recognise, and acting on what an admin decides.
 *
 * <h2>The pipeline, and where this sits in it</h2>
 *
 * <pre>
 *   what somebody typed
 *         ↓   canonicalize_job_title   acronyms, department order      (V119)
 *         ↓   comma_department_title   "Manager, Sales" → house form   (V120)
 *         ↓   the catalogue            an exact key match wins          (V116)
 *         ↓   an APPROVED ALIAS        a spelling an admin has ruled on (V138)
 *         ↓   otherwise, stored as written
 * </pre>
 *
 * <p>Everything above the last line is deterministic and lives in the database, so both backends
 * behave identically. This service fills the one gap no rule can close: whether an unrecognised
 * spelling MEANS something the catalogue already has. That is a judgement, it is made once per
 * distinct title, and <b>an admin makes it</b> - the model only proposes.
 *
 * <h2>What the model is and is not trusted with</h2>
 *
 * <p>It is trusted to shortlist and to explain. It is not trusted to change anything: a
 * recommendation is a {@code proposed} row that houses nothing, and only a decision recorded by a
 * person puts a spelling into force. A proposal can be refreshed by a later pass; a decision never
 * is, and the database enforces that rather than this class remembering to.
 *
 * <h2>Cost</h2>
 *
 * <p>One question per DISTINCT title, never per profile. Four hundred managers sharing one
 * misspelling are one question. Every call goes through {@link MeteredCall}, so the AI switch and
 * the daily cap both apply, and two operators pressing the button at once pay once.
 */
public class JobTitleAliasService {

    private final JobTitleAliasRepository aliases;
    private final AiBudgetRepository      budget;
    private final AnthropicClient         anthropic;

    public JobTitleAliasService(JobTitleAliasRepository aliases, AiBudgetRepository budget,
                                AnthropicClient anthropic) {
        this.aliases   = aliases;
        this.budget    = budget;
        this.anthropic = anthropic;
    }

    /**
     * How near a catalogue title has to be to be worth offering as a candidate.
     *
     * <p>Lower than the 0.5 the queue's single suggestion uses. This list is read by something
     * that can reject every item on it, so a weak candidate costs a few input tokens, while
     * leaving the right answer off the list costs a wrong {@code new} title in the catalogue
     * for ever.
     */
    private static final double CANDIDATE_MIN_SCORE = 0.3;

    /** Bounded so the reservation's worst case is real. Twelve is well inside the token bound. */
    private static final int MAX_CANDIDATES = 12;

    /** Titles one pass will ask about. Deliberately small: a pass is cheap to run again. */
    private static final int MAX_PER_PASS = 50;

    /**
     * How many times one question may be PAID for while nothing has come back.
     *
     * <p>A failure writes no alias row, by design, because a failure is not a verdict. Without a
     * bound that means a title whose call keeps failing is asked about on every pass for ever; with
     * no retry at all one transient failure strands it permanently, which is the bug
     * {@link CandidateIdentityResolver} documents having had.
     *
     * <p><b>It bounds the RESOLVE pass only.</b> A refresh is a deliberate re-ask of a question
     * that already has an answer on file, so there is no runaway to bound: the old recommendation
     * is still there and the operator pressed a button. Applying one counter to both would lock a
     * title out of ever being reconsidered after three refreshes at the same prompt version, which
     * is the opposite of what refreshing exists for.
     */
    private static final int MAX_ATTEMPTS = 3;

    /** The states a decision endpoint will accept, so a typo cannot reach the database. */
    private static final List<String> DECISIONS = List.of("approved", "rejected");

    // ── the resolution pass ──────────────────────────────────────────────────

    /**
     * Asks about the titles the product cannot resolve, commonest first.
     *
     * <p>Sequential on purpose. The pass is operator-triggered, the volume is tens of titles, and
     * running them in parallel would make the daily cap a race rather than a limit: the reservation
     * is what enforces the cap, and twelve concurrent reservations can each see room that only one
     * of them has.
     */
    public Future<JsonObject> resolveUnresolved(int limit) {
        int n = Math.max(1, Math.min(limit, MAX_PER_PASS));
        return aliases.findUnresolvedTitles(n).compose(rows -> {
            List<JsonObject> work = new ArrayList<>();
            for (Row r : rows) {
                work.add(new JsonObject()
                    .put("key",     r.getString("title_normalized"))
                    .put("title",   r.getString("display_title"))
                    .put("usage",   r.getLong("usage_count")));
            }
            return runPass(work, "resolve", true);
        });
    }

    /**
     * Asks again about proposals an older prompt produced.
     *
     * <p>Only {@code proposed} rows from an earlier prompt version, which the repository enforces
     * in SQL: a decision is a person's and is never revisited by an automated pass.
     */
    public Future<JsonObject> refreshProposals(int limit) {
        int n = Math.max(1, Math.min(limit, MAX_PER_PASS));
        return aliases.findProposalsToRefresh(AnthropicClient.TITLE_PROMPT_VERSION, n)
            .compose(rows -> {
                List<JsonObject> work = new ArrayList<>();
                Future<Void> chain = Future.succeededFuture();
                for (Row r : rows) {
                    String key = r.getString("title_normalized");
                    chain = chain.compose(ignored -> aliases.titleUsage(key).map(u -> {
                        /*
                          A refreshed key whose rows have all gone - the managers were rejected or
                          merged away - has nothing left to ask about and no text to ask with. The
                          key alone will not do: a misspelling is only visible in the spelling.
                        */
                        if (u != null && u.getString("display_title") != null) {
                            work.add(new JsonObject()
                                .put("key",   key)
                                .put("title", u.getString("display_title"))
                                .put("usage", u.getLong("usage_count")));
                        }
                        return (Void) null;
                    }));
                }
                return chain.compose(done -> runPass(work, "refresh", false));
            });
    }

    /** One question each, in order, accumulating what happened to every title. */
    private Future<JsonObject> runPass(List<JsonObject> work, String pass,
                                      boolean boundedByAttempts) {
        JsonArray  outcomes = new JsonArray();
        JsonObject summary  = new JsonObject()
            .put("pass", pass).put("asked", 0).put("proposed", 0)
            .put("skipped", 0).put("failed", 0);

        Future<Void> chain = Future.succeededFuture();
        for (JsonObject item : work) {
            chain = chain.compose(ignored -> resolveOne(item, boundedByAttempts)
                .map(outcome -> {
                    outcomes.add(outcome);
                    String status = outcome.getString("status");
                    String bucket = switch (status) {
                        case "proposed" -> "proposed";
                        case "failed"   -> "failed";
                        default         -> "skipped";
                    };
                    summary.put(bucket, summary.getInteger(bucket) + 1);
                    if ("proposed".equals(status)) {
                        summary.put("asked", summary.getInteger("asked") + 1);
                    }
                    return (Void) null;
                }));
        }
        return chain.map(done -> summary.put("titles", outcomes));
    }

    /**
     * One title: retrieve, ask, store.
     *
     * <p>The reply is stored whatever it says, {@code insufficient} included. A recorded "I could
     * not tell" is what stops the same question being paid for on every future pass, and it is an
     * answer an admin can override by hand.
     */
    private Future<JsonObject> resolveOne(JsonObject item, boolean boundedByAttempts) {
        String key   = item.getString("key");
        String title = item.getString("title");
        long   usage = item.getLong("usage", 0L);
        JsonObject out = new JsonObject().put("key", key).put("title", title);

        return aliases.findResolutionCandidates(key, CANDIDATE_MIN_SCORE, MAX_CANDIDATES)
            .compose(rows -> {
                List<AnthropicClient.TitleCandidate> candidates = new ArrayList<>();
                JsonArray offered = new JsonArray();
                for (Row r : rows) {
                    double score = Math.round(r.getFloat("score") * 100) / 100.0;
                    candidates.add(new AnthropicClient.TitleCandidate(
                        r.getString("title"), r.getLong("usage_count"), score));
                    offered.add(new JsonObject()
                        .put("title",      r.getString("title"))
                        .put("usageCount", r.getLong("usage_count"))
                        .put("score",      score));
                }

                /*
                  THE LEDGER KEY, AND WHAT IT CAN AND CANNOT DO.

                  ai_budget_fingerprint is unique on the fingerprint alone, partial on the live
                  states, so a settled reservation holds its key for ever. That makes the key a
                  lock on CONCURRENT duplicate work - two operators pressing the button at once
                  reach the same ordinal and the second is refused before any money is spent - and
                  it deliberately does NOT make it a permanent cache: a question that failed has to
                  be askable again, so the ordinal moves.

                  What stops the same answered question being paid for twice is the ALIAS ROW, not
                  this key. findUnresolvedTitles excludes any key that has one.
                */
                String prefix = "title_alias|" + key
                              + "#p" + AnthropicClient.TITLE_PROMPT_VERSION + "#a";
                return budget.countAttempts(prefix).compose(attempted -> {
                    if (boundedByAttempts && attempted >= MAX_ATTEMPTS) {
                        /*
                          PAID FOR ITS ALLOWANCE AND STILL NO ANSWER. Reported rather than retried:
                          a question that keeps failing is a budget leak with extra steps, and an
                          admin can always rule on the title by hand.
                        */
                        return Future.succeededFuture(out
                            .put("status", "attempts_exhausted")
                            .put("detail", "asked " + attempted + " times without an answer, "
                                         + "which is its allowance"));
                    }
                    int reserved = MeteredCall.boundedCents(
                        AnthropicClient.TITLE_MAX_INPUT_TOKENS, 400,
                        AnthropicClient.TITLE_MAX_SEARCHES);

                    return MeteredCall.<AnthropicClient.TitleRecommendation>run(
                            budget, AiBudgetRepository.WS_TITLE_ALIAS,
                            titleAliasDailyCapCents(), reserved,
                            prefix + (attempted + 1),
                            AiBudgetRepository.OP_TITLE_ALIAS,
                            () -> anthropic.recommendTitle(new AnthropicClient.TitleQuestion(
                                      title, usage, candidates)),
                            answer -> MeteredCall.actualCents(answer.inputTokens(),
                                                              answer.outputTokens(),
                                                              AnthropicClient.TITLE_MAX_SEARCHES))
                        .compose(result -> {
                            if (!result.called()) {
                                return Future.succeededFuture(out
                                    .put("status", refusalStatus(result.refusal()))
                                    .put("detail", "no call was made: " + result.refusal()));
                            }
                            return store(key, result.value(), offered).map(written -> out
                                .put("status", written ? "proposed" : "skipped")
                                .put("recommendation", result.value().recommendation())
                                .put("suggested", result.value().title())
                                .put("reason", result.value().reason())
                                .put("detail", written ? null
                                    : "a decision already exists for this title, so the "
                                    + "recommendation was not stored"));
                        })
                        .recover(failure -> Future.succeededFuture(out
                            .put("status", "failed")
                            .put("detail", failure.getMessage())));
                });
            });
    }

    /** A refusal reported as itself, so the admin reads "paused" rather than "failed". */
    private static String refusalStatus(String refusal) {
        if (MeteredCall.REFUSED_PAUSED.equals(refusal))    return "ai_paused";
        if (MeteredCall.REFUSED_BUDGET.equals(refusal))    return "budget_exhausted";
        if (MeteredCall.REFUSED_DUPLICATE.equals(refusal)) return "already_in_flight";
        return "skipped";
    }

    /**
     * Writes the recommendation, resolving a named catalogue title to its id.
     *
     * <p>The id lookup is by the exact title the client returned, which
     * {@link AnthropicClient#recommendTitle} has already proven was one of the candidates offered.
     * A null id here would be a candidate deleted between the retrieval and the write, which the
     * alias store's own constraint catches.
     */
    private Future<Boolean> store(String key, AnthropicClient.TitleRecommendation answer,
                                  JsonArray offered) {
        JsonObject candidates = new JsonObject().put("offered", offered);
        String model = AnthropicClient.titleModel();
        int version  = AnthropicClient.TITLE_PROMPT_VERSION;

        if ("existing".equals(answer.recommendation())) {
            return aliases.catalogueIdOf(answer.title()).compose(id -> {
                if (id == null) {
                    return aliases.saveProposal(key, null, null, "insufficient", model, version,
                        "the catalogue title the model named no longer exists", candidates);
                }
                return aliases.saveProposal(key, id, null, "existing", model, version,
                                            answer.reason(), candidates);
            });
        }
        if ("new".equals(answer.recommendation())) {
            return aliases.saveProposal(key, null, answer.title(), "new", model, version,
                                        answer.reason(), candidates);
        }
        return aliases.saveProposal(key, null, null, "insufficient", model, version,
                                    answer.reason(), candidates);
    }

    /**
     * Today's cap for this workstream, in cents.
     *
     * <p>Read from the environment like every other cap, with a default low enough that a runaway
     * pass is a wasted afternoon rather than a bill: at roughly a cent a question, five dollars is
     * some five hundred distinct titles, and the whole unresolved corpus is forty-one.
     */
    public static int titleAliasDailyCapCents() {
        String configured = System.getenv("TITLE_ALIAS_DAILY_CAP_CENTS");
        if (configured == null || configured.isBlank()) return 500;
        try {
            return Math.max(0, Integer.parseInt(configured.trim()));
        } catch (NumberFormatException bad) {
            return 500;
        }
    }

    // ── what an admin sees ───────────────────────────────────────────────────

    /** The alias table, newest first, optionally one state at a time. */
    public Future<JsonObject> list(String state, int limit, int offset) {
        int n = Math.max(1, Math.min(limit, 200));
        return aliases.list(state, n, Math.max(0, offset)).map(rows -> {
            JsonArray out = new JsonArray();
            for (Row r : rows) out.add(describe(r));
            return new JsonObject().put("aliases", out).put("count", out.size());
        });
    }

    /** One alias in full, with the state its decision would act on. */
    public Future<JsonObject> detail(String key) {
        return aliases.byKey(key).compose(row -> {
            if (row == null) return Future.failedFuture(ServiceException.notFound("no alias for that title"));
            return Future.succeededFuture(describe(row));
        });
    }

    private static JsonObject describe(Row r) {
        return new JsonObject()
            .put("key",            r.getString("title_normalized"))
            .put("recommendation", r.getString("recommendation"))
            .put("state",          r.getString("state"))
            .put("source",         r.getString("source"))
            .put("canonicalTitle", r.getString("canonical_title"))
            .put("proposedTitle",  r.getString("proposed_title"))
            .put("rationale",      r.getString("rationale"))
            .put("model",          r.getString("model"))
            .put("promptVersion",  r.getInteger("prompt_version"))
            .put("candidates",     r.getJsonObject("candidates"))
            .put("classificationCarried", r.getBoolean("classification_carried"))
            .put("decidedAt", r.getLocalDateTime("decided_at") == null
                                ? null : r.getLocalDateTime("decided_at").toString())
            .put("createdAt", r.getLocalDateTime("created_at") == null
                                ? null : r.getLocalDateTime("created_at").toString());
    }

    /**
     * What applying this alias would change: how many rows, which ones, and the fingerprint the
     * apply call has to quote back.
     *
     * <p>The fingerprint is the whole point. A count cannot tell that one row left the set while
     * another joined it, and a digest over every affected row's identity AND its current title also
     * catches an edit to a row that never left. An admin approves a set of rows; this is how the
     * apply proves it is still that set.
     */
    public Future<JsonObject> preview(String key) {
        return aliases.byKey(key).compose(row -> {
            if (row == null) return Future.failedFuture(ServiceException.notFound("no alias for that title"));
            String target = targetTitleOf(row);
            if (target == null) {
                return Future.failedFuture(ServiceException.badRequest(
                    "this recommendation names no title to apply"));
            }
            return aliases.preview(key).compose(p ->
                aliases.previewSample(key, 10).compose(sample ->
                    aliases.classificationMove(key, target).map(move -> {
                        JsonArray rows = new JsonArray();
                        for (Row s : sample) {
                            rows.add(new JsonObject()
                                .put("id",      s.getString("row_id"))
                                .put("name",    s.getString("name"))
                                .put("company", s.getString("company"))
                                .put("title",   s.getString("title"))
                                .put("status",  s.getString("approval_status")));
                        }
                        return new JsonObject()
                            .put("key",          key)
                            .put("target",       target)
                            .put("affectedRows", p.getLong("affected_rows"))
                            .put("managers",     p.getLong("managers"))
                            .put("interviews",   p.getLong("interviews"))
                            .put("fingerprint",  p.getString("fingerprint"))
                            .put("sample",       rows)
                            .put("classification", new JsonObject()
                                .put("fromFamily",    move.getString("from_family"))
                                .put("fromSeniority", move.getString("from_seniority"))
                                .put("fromSource",    move.getString("from_source"))
                                .put("toFamily",      move.getString("to_family"))
                                .put("toSeniority",   move.getString("to_seniority"))
                                .put("toSource",      move.getString("to_source")));
                    })));
        });
    }

    /** The title an approved row houses to, whichever shape the recommendation took. */
    private static String targetTitleOf(Row row) {
        String canonical = row.getString("canonical_title");
        if (canonical != null) return canonical;
        return row.getString("proposed_title");
    }

    // ── the decision ─────────────────────────────────────────────────────────

    /**
     * Records an admin's decision, and does the catalogue work an acceptance implies.
     *
     * <p>Three outcomes, and the difference between the last two is the one worth understanding:
     *
     * <ul>
     *   <li><b>rejected</b> - nothing changes anywhere. The spelling stays as it is and no future
     *       pass asks about it again.</li>
     *   <li><b>approved</b>, for a spelling that MEANS a catalogue title. The alias comes into
     *       force and every later write of that spelling is housed to the catalogue's text.</li>
     *   <li><b>promoted</b>, for a title the catalogue was simply MISSING. It is curated under its
     *       own spelling, so there is nothing to redirect - V138's conflict triggers make an
     *       approved alias for a catalogued key impossible in both directions, deliberately, and
     *       this is the state that case ends in.</li>
     * </ul>
     *
     * <p>Which of the last two happens is decided by the keys, not by the admin: if the title being
     * promoted normalises to the same key as the submitted spelling, there is no alias to make.
     * Deciding it here rather than asking means an admin cannot accidentally request the
     * combination the database refuses.
     *
     * @param chosenTitle the admin's answer, which may differ from what was proposed. For an
     *                    acceptance it is required; for a rejection it is ignored.
     */
    public Future<JsonObject> decide(String key, String decision, String chosenTitle,
                                     UUID adminId) {
        if (!DECISIONS.contains(decision)) {
            return Future.failedFuture(ServiceException.badRequest("decision must be one of " + DECISIONS));
        }
        return aliases.byKey(key).compose(row -> {
            if (row == null) return Future.failedFuture(ServiceException.notFound("no alias for that title"));
            if (!"proposed".equals(row.getString("state"))) {
                return Future.failedFuture(ServiceException.conflict(
                    "this title was already decided (" + row.getString("state") + ")"));
            }
            if ("rejected".equals(decision)) {
                return aliases.inTransaction(tx ->
                        aliases.decide(tx, key, "rejected", null, adminId))
                    .map(done -> new JsonObject().put("key", key).put("state", "rejected"));
            }

            String answer = chosenTitle == null || chosenTitle.isBlank()
                ? targetTitleOf(row) : chosenTitle.trim();
            if (answer == null) {
                return Future.failedFuture(ServiceException.badRequest(
                    "a title is required to approve this recommendation"));
            }
            return accept(key, answer, adminId);
        });
    }

    /**
     * An acceptance, in one transaction: catalogue first, then the decision.
     *
     * <p>Order matters and not for the reason it looks like. Both of V138's conflict triggers take
     * the same advisory lock on the key, so whichever of the two statements runs second sees the
     * first - which is what makes this safe against a concurrent promotion of the same key from
     * anywhere, including psql. Doing the catalogue work first means the decision is written with
     * the id already in hand rather than in a second round trip that could fail on its own.
     */
    private Future<JsonObject> accept(String key, String answer, UUID adminId) {
        return aliases.inTransaction(tx ->
            tx.preparedQuery("SELECT house_job_title($1) AS housed, "
                           + "normalize_role_title(house_job_title($1)) AS housed_key")
              .execute(io.vertx.sqlclient.Tuple.of(answer))
              .compose(rs -> {
                  Row housed      = rs.iterator().next();
                  String title    = housed.getString("housed");
                  String housedKey = housed.getString("housed_key");
                  if (housedKey == null) {
                      return Future.failedFuture(ServiceException.badRequest(
                          "\"" + answer + "\" is not a usable job title"));
                  }
                  /*
                    SAME KEY: the catalogue was missing this very spelling. Promote it and record
                    the decision as 'promoted'. No alias exists or may exist, and the catalogue
                    block in house_job_title does the housing from here on.
                  */
                  boolean sameKey = housedKey.equals(key);
                  return aliases.promoteHoused(tx, title).compose(id -> {
                      if (id == null) {
                          return Future.failedFuture(ServiceException.badRequest(
                              "could not place \"" + title + "\" in the catalogue"));
                      }
                      return aliases.decide(tx, key, sameKey ? "promoted" : "approved",
                                            id, adminId)
                          .map(decided -> new JsonObject()
                              .put("key",   key)
                              .put("state", sameKey ? "promoted" : "approved")
                              .put("title", title)
                              .put("catalogueId", id)
                              .put("housesExistingRows", true));
                  });
              }));
    }

    // ── applying it to what is already stored ────────────────────────────────

    /**
     * Rewrites the rows already carrying this spelling, once, with an audit row each.
     *
     * <p>Separate from the decision on purpose. The decision governs every FUTURE write and takes
     * effect immediately; this rewrites HISTORY, it can touch thousands of rows, and it is the part
     * an admin should see a preview of first. A decision with no application is a coherent state:
     * new writes are housed and the old rows keep their spelling until somebody says so.
     *
     * @param fingerprint the digest from the preview the admin actually looked at
     */
    public Future<JsonObject> apply(String key, String fingerprint, UUID adminId) {
        if (fingerprint == null || fingerprint.isBlank()) {
            return Future.failedFuture(ServiceException.badRequest("the preview fingerprint is required"));
        }
        return aliases.byKey(key).compose(row -> {
            if (row == null) return Future.failedFuture(ServiceException.notFound("no alias for that title"));
            String state = row.getString("state");
            if (!"approved".equals(state) && !"promoted".equals(state)) {
                return Future.failedFuture(ServiceException.conflict(
                    "only an accepted title can be applied, and this one is " + state));
            }
            String target = targetTitleOf(row);
            if (target == null) return Future.failedFuture(ServiceException.badRequest("this alias names no title to apply"));

            return aliases.apply(key, target, fingerprint, adminId).map(written -> {
                if (written < 0) {
                    /*
                      THE SET MOVED between the preview and this call. Not an error to retry
                      blindly: the admin approved a set of rows and this is no longer that set,
                      so they get a fresh preview and decide again.
                    */
                    return new JsonObject()
                        .put("key", key).put("applied", false).put("reason", "stale_preview");
                }
                return new JsonObject()
                    .put("key", key).put("applied", true).put("rows", written)
                    .put("title", target);
            });
        });
    }

    /**
     * Withdraws an alias and puts back what it can PROVE it changed.
     *
     * <p>Provenance, never inference. A row a bulk application rewrote is matched on its audit row
     * and on the title still being what that application wrote; a row the trigger housed on write
     * is matched on {@code title_alias_key}, which the trigger sets only when the alias actually
     * fired. A row matching neither is counted and reported for a person, because an incorrect
     * automatic reversal is worse than a row somebody has to look at.
     */
    public Future<JsonObject> retire(String key, UUID adminId) {
        return aliases.byKey(key).compose(row -> {
            if (row == null) return Future.failedFuture(ServiceException.notFound("no alias for that title"));
            if (!"approved".equals(row.getString("state"))) {
                return Future.failedFuture(ServiceException.conflict(
                    "only an approved alias can be retired, and this one is "
                  + row.getString("state")));
            }
            String target = targetTitleOf(row);
            return aliases.retireAndRevert(key, target, adminId)
                .map(result -> result.put("key", key).put("state", "retired"));
        });
    }

    /** Everything one alias has ever changed, newest first. */
    public Future<JsonObject> applications(String key, int limit, int offset) {
        int n = Math.max(1, Math.min(limit, 500));
        return aliases.applications(key, n, Math.max(0, offset)).map(rows -> {
            JsonArray out = new JsonArray();
            for (Row r : rows) {
                out.add(new JsonObject()
                    .put("source",    r.getString("source"))
                    .put("rowId",     r.getString("row_id"))
                    .put("oldTitle",  r.getString("old_title"))
                    .put("newTitle",  r.getString("new_title"))
                    .put("outcome",   r.getString("outcome"))
                    .put("revertedTo", r.getString("reverted_to"))
                    .put("appliedAt", r.getLocalDateTime("applied_at") == null
                                        ? null : r.getLocalDateTime("applied_at").toString()));
            }
            return new JsonObject().put("key", key)
                                   .put("applications", out)
                                   .put("count", out.size());
        });
    }

}
