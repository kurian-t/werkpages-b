package org.werkpages.service;

import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.SqlConnection;
import io.vertx.sqlclient.Tuple;

import org.werkpages.repository.AiBudgetRepository;
import org.werkpages.repository.CandidateDecisionRepository;
import org.werkpages.repository.CandidateEvidenceRepository;
import org.werkpages.repository.CandidateRoleRepository;
import org.werkpages.repository.IdentitySuppressionRepository;
import org.werkpages.repository.ManagerCandidateRepository;
import org.werkpages.repository.ManagerRepository;
import org.werkpages.repository.SearchObservationRepository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.werkpages.service.DiscoveryTypes.*;

/**
 * The manager-discovery pipeline: observations in, candidates out, decisions recorded.
 *
 * <h2>What it replaces</h2>
 *
 * <p>The anonymous search capture writes a {@code pending_approval} manager row about 1.5 seconds
 * after somebody stops typing. 780 of ~810 manager submissions in the 30 days to 2026-12-02 arrived
 * that way, and 132 were sitting in the moderation queue: about 76 of them keystrokes of one name
 * being corrected, 37 duplicates, and every one of them reading to an operator as a person to
 * review. Nothing could tell them apart, because the four concepts involved had been collapsed into
 * one row.
 *
 * <p>This keeps them separate. An observation is what somebody typed; a session is one sitting; a
 * candidate is a person the observations appear to describe; a manager is a row this product
 * publishes. Only the last of those is public, and only {@code AdminService.applyApproval} creates
 * one.
 *
 * <h2>Seven stages, two of them metered</h2>
 *
 * <p>Nothing reaches a metered stage until the five free ones have exhausted what code can
 * establish. Retrieval is generous and asserts nothing; resolution is strict and decides only what
 * is exactly determinable; everything in between goes to a decision with the whole retrieved set in
 * view. That split is the structural fix for the prefix error, which is why {@code Rohini Pra} and
 * {@code Rohini Prabhakar} are considered together without either being assumed to be the other.
 */
public class ManagerDiscoveryService {

    private final Pool pool;
    private final SearchObservationRepository observations;
    private final ManagerCandidateRepository candidates;
    private final CandidateEvidenceRepository evidence;
    private final CandidateDecisionRepository decisions;
    private final IdentitySuppressionRepository suppressions;
    private final AiBudgetRepository budget;
    private final ManagerRepository managers;
    private final AdminService adminService;
    private final CandidateResearchService research;
    /*
      Constructed here rather than injected, deliberately. Threading another repository through
      the constructor would change every call site and every test that builds this service, to
      reach a table only this class writes.
    */
    private final CandidateRoleRepository roles;

    public ManagerDiscoveryService(Pool pool, SearchObservationRepository observations,
                                   ManagerCandidateRepository candidates,
                                   CandidateEvidenceRepository evidence,
                                   CandidateDecisionRepository decisions,
                                   IdentitySuppressionRepository suppressions,
                                   AiBudgetRepository budget, ManagerRepository managers,
                                   AdminService adminService, CandidateResearchService research) {
        this.pool = pool;
        this.observations = observations;
        this.candidates = candidates;
        this.evidence = evidence;
        this.decisions = decisions;
        this.suppressions = suppressions;
        this.budget = budget;
        this.managers = managers;
        this.adminService = adminService;
        this.research = research;
        this.roles = new CandidateRoleRepository(pool);
    }

    /**
     * The observation repository, for the sweep's "which sittings are unprocessed" query.
     *
     * <p>Exposed rather than wired into the sweep a second time. One reference means one thing to
     * wire, which is how a field does not end up null in one of the two products.
     */
    public SearchObservationRepository observations() {
        return observations;
    }

    // ── stage 1: ingest ──────────────────────────────────────────────────────

    /**
     * Records one observation. Fire and forget, always.
     *
     * <p>Section 10 of the search-flow document: a visitor only knows they are searching, so no
     * challenge or error may appear on this path. A failed observation costs one row of learning; a
     * failed search costs the visitor their search, and they cannot tell the difference between
     * that and the site being broken.
     *
     * @return the observation id, or null when nothing was recorded
     */
    public Future<Long> observe(UUID episodeToken, UUID searchAttemptId, UUID correlationId,
                                ObservationKind kind, JsonObject payload, Long companyId,
                                UUID userId, Long selectedManagerId) {
        if (!DiscoveryFlags.observationCollectionEnabled()) {
            return Future.succeededFuture(null);
        }
        return observations.record(episodeToken, searchAttemptId, correlationId,
                                   kind.wireName(), payload, companyId, userId, selectedManagerId);
    }

    // ── stages 2 to 5: assembly, retrieval, deterministic resolution ─────────

    /**
     * Processes one sitting into candidates.
     *
     * <p>Cut into sessions on the idle gap, each session split into the SUBJECTS it describes, and
     * each subject resolved against what already exists. The subject split is the rule that keeps
     * being got wrong: a visitor who searches A, then B, then finds C has told us about three
     * managers and resolved one, and any rule scoped to the session rather than the subject closes
     * all three.
     *
     * @return how many candidates were created or appended to
     */
    public Future<Integer> processEpisode(UUID episodeToken) {
        if (!DiscoveryFlags.sessionAssemblyEnabled()) return Future.succeededFuture(0);

        return observations.byEpisode(episodeToken, DiscoveryFlags.maxObservationsPerCall() * 4)
            .compose(rows -> {
                if (rows.isEmpty()) return Future.succeededFuture(0);
                List<CandidateAssembly.Observed> observed = new ArrayList<>();
                for (Row r : rows) observed.add(CandidateAssembly.read(r));

                List<List<CandidateAssembly.Observed>> sessions =
                    CandidateAssembly.cutIntoSessions(observed, DiscoveryFlags.sessionWindowMinutes());

                List<List<CandidateAssembly.Observed>> subjects = new ArrayList<>();
                for (List<CandidateAssembly.Observed> session : sessions) {
                    subjects.addAll(CandidateAssembly.splitIntoSubjects(session));
                }
                /*
                  MARKED AFTERWARDS, AND ON EVERY OUTCOME. A sitting whose subjects were all
                  refused by the gate creates no candidate and so no membership row; without the
                  marker it stays unprocessed, sorts to the front of every oldest-first batch, and
                  starves the queue until retention removes it seven days later.
                */
                return resolveSubjects(subjects)
                    .compose(created -> observations.markEpisodeProcessed(episodeToken)
                        .map(marked -> created));
            });
    }

    /** A tokenless observation is its own single-observation session. */
    public Future<Integer> processTokenless(int limit) {
        if (!DiscoveryFlags.sessionAssemblyEnabled()) return Future.succeededFuture(0);
        return observations.unprocessedTokenless(limit).compose(rows -> {
            List<List<CandidateAssembly.Observed>> subjects = new ArrayList<>();
            List<Long> ids = new ArrayList<>();
            for (Row r : rows) {
                subjects.add(List.of(CandidateAssembly.read(r)));
                ids.add(r.getLong("id"));
            }
            return resolveSubjects(subjects)
                .compose(created -> observations.markProcessed(ids).map(marked -> created));
        });
    }

    private Future<Integer> resolveSubjects(List<List<CandidateAssembly.Observed>> subjects) {
        Future<Integer> chain = Future.succeededFuture(0);
        for (List<CandidateAssembly.Observed> subject : subjects) {
            chain = chain.compose(sofar -> resolveSubject(subject).map(done -> sofar + done));
        }
        return chain;
    }

    /**
     * One subject: gate it, look for who it might already be, and either append or create.
     *
     * <p>The gate runs first and the suppression check is part of it. That ordering is the point:
     * a suppressed identity must never become a candidate, because a candidate IS a record of the
     * person - filtering at publication would leave their name in the admin queue, assembled out of
     * searches made after they asked to be forgotten.
     */
    private Future<Integer> resolveSubject(List<CandidateAssembly.Observed> subject) {
        CandidateAssembly.Reconciled reconciled = CandidateAssembly.reconcile(subject);
        String name = reconciled.value(F_NAME);
        if (name == null || name.isBlank()) {
            // Nothing to be about. Marked consumed so the queue does not re-read it forever.
            return markConsumedWithoutCandidate(subject).map(done -> 0);
        }

        String nName    = reconciled.normalized(F_NAME);
        String nCompany = reconciled.normalized(F_COMPANY);
        String nTitle   = reconciled.normalized(F_TITLE);
        String nSurname = lastToken(nName);

        DiscoveryGate.Refusal valueRefusal =
            DiscoveryGate.checkValues(name, reconciled.value(F_TITLE));
        if (valueRefusal != null) {
            return markConsumedWithoutCandidate(subject).map(done -> 0);
        }

        return DiscoveryGate.checkDatabase(pool, name, nName,
                                           nCompany.isEmpty() ? null : nCompany, null)
            .compose(dbRefusal -> {
                if (dbRefusal != null) {
                    /*
                      SUPPRESSED OR HIGH PROFILE: nothing is created and nothing is recorded about
                      the person beyond the observation already written, which the retention sweep
                      removes within 7 days. The membership row that would normally outlive it is
                      not written either, because a membership row naming a suppressed identity's
                      episode is still a trace of them.
                    */
                    return markConsumedWithoutCandidate(subject).map(done -> 0);
                }
                return suppressedByVariant(nName, nSurname, nCompany).compose(variantSuppressed -> {
                    if (variantSuppressed) {
                        return markConsumedWithoutCandidate(subject).map(done -> 0);
                    }
                    return appendOrCreate(subject, reconciled, nName, nSurname, nCompany, nTitle);
                });
            });
    }

    /**
     * Whether a SPELLING VARIANT of this name is suppressed, deciding it the same way the pipeline
     * decides that two observations are one person.
     *
     * <p>This is the part that must not over-reach. A removal request from one person is not a
     * licence to erase everybody who shares their surname, so the surname is only used to fetch
     * candidates for a decision and the decision itself is
     * {@link DiscoveryTypes#nameVariantCandidate} - which requires compatible first names and
     * refuses two different ones outright.
     *
     * <p>The employer is honoured too: a suppression naming an employer suppresses that employment
     * and leaves the person free to appear elsewhere, which is what a narrow request asked for.
     */
    private Future<Boolean> suppressedByVariant(String nName, String nSurname, String nCompany) {
        if (!DiscoveryFlags.crossSessionAccumulationEnabled()) {
            return Future.succeededFuture(false);
        }
        return suppressions.findBySurname(nName, nSurname).map(rows -> {
            for (Row r : rows) {
                String suppressedName = r.getString("normalized_name");
                if (!nameVariantCandidate(nName, suppressedName)) continue;
                String suppressedCompany = r.getString("normalized_company");
                if (suppressedCompany == null) return true;
                if (companyCompatible(nCompany, suppressedCompany)
                    && !nCompany.isEmpty()) return true;
            }
            return false;
        });
    }

    /**
     * Appends to a retrieved candidate, or creates a new one.
     *
     * <p>Stage 4 retrieves generously. Stage 5 appends only on <b>exact determinability</b>: the
     * normalised name and the normalised employer both equal. Everything else - a prefix, a
     * misspelling, a changed employer - produces a separate candidate and leaves the identity
     * decision to stage 6 with the whole retrieved set in view.
     *
     * <p>That is stricter than it looks and it is deliberate. An earlier design appended on any
     * retrieval signal, which fails on exactly the fields most likely to be missing: appending
     * {@code Johnathan Smith, Director, no employer} onto {@code Jonathan Smith at Generac} assumes
     * the answer to the question the pipeline exists to ask.
     */
    private Future<Integer> appendOrCreate(List<CandidateAssembly.Observed> subject,
                                           CandidateAssembly.Reconciled reconciled,
                                           String nName, String nSurname, String nCompany,
                                           String nTitle) {
        /*
          INCLUDING LOCKED CANDIDATES, and that is deliberate.

          The lifecycle for admin_locked is "appended and recorded, nothing re-evaluated". Those
          are two different things and an earlier version of this conflated them by excluding
          locked candidates from retrieval: the observation was then recorded against a NEW
          candidate, which quietly fragmented the subject an admin was in the middle of deciding
          about and lost the fact that a third visitor had searched for the same person.

          So the membership row is appended to the locked candidate, and the state transition
          below is skipped for it. The engine's own work queue - awaitingEngine - still never
          returns it, and every mutating repository method still carries
          state <> 'admin_locked', so nothing re-evaluates it.
        */
        Future<List<Row>> retrieved = DiscoveryFlags.crossSessionAccumulationEnabled()
            ? candidates.retrieveIncludingLocked(nName, nSurname, nCompany, nTitle,
                                                 DiscoveryFlags.maxCandidatesPerCall())
            : Future.succeededFuture(List.of());

        return retrieved.compose(found -> {
            Row exact = null;
            if (DiscoveryFlags.deterministicResolutionEnabled()) {
                for (Row c : found) {
                    if (nName.equals(nz(c.getString("n_name")))
                        && nCompany.equals(nz(c.getString("n_company")))) {
                        exact = c;
                        break;
                    }
                }
            }
            final Row target = exact;

            return pool.withTransaction(conn -> {
                Future<Row> candidate = target != null
                    ? Future.succeededFuture(target)
                    : candidates.create(conn, reconciled.fields(),
                                        Confidences.unknown().toJson(),
                                        null, DiscoveryFlags.candidateExpiryDays());

                return candidate.compose(row -> {
                    long id = row.getLong("id");
                    /*
                      THE MEMBERSHIP IDS, kept, because the ROLE this sighting describes is linked
                      to them. "There may be many searches for each different role", so a role is
                      a group and these are what put a search inside one.
                    */
                    List<Long> memberships = new java.util.ArrayList<>();
                    Future<Void> appends = Future.succeededFuture();
                    for (CandidateAssembly.Observed o : subject) {
                        appends = appends.compose(ignored -> candidates.appendObservation(
                                conn, id, o.id(), o.kind().wireName(), o.fieldsBorne(),
                                o.observedAt(), o.episodeToken(), o.searchAttemptId())
                            .map(membershipId -> {
                                if (membershipId != null) memberships.add(membershipId);
                                return null;
                            }));
                    }
                    return appends
                        /*
                          AND THE ROLE IT DESCRIBED.

                          A candidate held one company and one title, so two employers in the
                          searches became a conflict flag on a single field rather than two jobs,
                          and publication threw the second away: publishAs wrote one manager row
                          and no career history at all. Asked for directly - "what if part of
                          consolidating the manager meant recognizing two separate roles, both of
                          which could belong to the manager... I don't want surprises once I
                          approve."

                          Proposed, never accepted: assembling a role is the pipeline noticing an
                          employer, not a decision that the person held that job.
                        */
                        .compose(done -> roles.upsertFromSighting(conn, id,
                                reconciled.value(F_COMPANY), reconciled.value(F_TITLE)))
                        .compose(role -> role == null
                            ? Future.succeededFuture()
                            : roles.linkObservations(conn, role.getLong("id"), memberships))
                        /*
                          AND THE VALUES IT CARRIED, FOLDED IN.

                          Appending recorded that a sighting happened and ignored what it said, so
                          a candidate's fields were frozen when it was created: a country confirmed
                          on a second search never arrived, and two visitors saying two different
                          things left no record of disagreeing - which is the only signal there is
                          that a candidate holds two people.

                          Nothing is overwritten. An absent field is established, an identical
                          value changes nothing, and a different one marks the field in conflict
                          with both values kept. Skipped for a locked candidate, whose lifecycle is
                          "appended and recorded, nothing re-evaluated".
                        */
                        .compose(done -> {
                            if (target == null) return Future.succeededFuture();
                            JsonObject folded = CandidateAssembly.foldLaterSighting(
                                CandidateDecisionEngine.fieldsOf(row), reconciled);
                            if (folded == null) return Future.succeededFuture();
                            return candidates.replaceFields(conn, id, folded);
                        })
                        .compose(done -> candidates.recountDistinctSessions(conn, id))
                        /*
                          A NEW OBSERVATION MEANS THE CANDIDATE IS STILL LIVE, so its expiry moves
                          out. Without this, cross-session accumulation could not work: a candidate
                          a fourth visitor searched on day 89 would expire on day 90 having just
                          become more interesting rather than less.
                        */
                        .compose(done -> candidates.extendExpiry(conn, id,
                                                                 DiscoveryFlags.candidateExpiryDays()))
                        /*
                          AND IT RETURNS TO awaiting_evidence, from awaiting_resolution,
                          awaiting_evidence or needs_admin_review. A held candidate is reconsidered
                          rather than stranded, which is the defect behind the 95 held rows in
                          production: they have no state that new information can move them out of.

                          NOT from admin_locked. New observations are recorded against a locked
                          candidate and nothing is re-evaluated, because an admin's decision may
                          not be withdrawn by the pipeline.
                        */
                        .compose(done -> {
                            if (target == null) return Future.succeededFuture();
                            CandidateState state = CandidateState.fromWireName(row.getString("state"));
                            if (state == null || !state.engineMayWrite()) {
                                return Future.succeededFuture();
                            }
                            if (!DiscoveryFlags.reEvaluationEnabled()) return Future.succeededFuture();
                            return conn.preparedQuery("""
                                    UPDATE manager_candidates
                                       SET state = 'awaiting_evidence', revision = revision + 1,
                                           updated_at = now()
                                     WHERE id = $1 AND state <> 'admin_locked'
                                    """)
                                .execute(Tuple.of(id))
                                .mapEmpty();
                        })
                        .map(done -> 1);
                });
            });
        });
    }

    /**
     * Records that these observations were looked at and produced nothing.
     *
     * <p>Without it the work queue re-reads them forever, which for a gated or suppressed subject
     * would mean re-running the gate on every pass. The membership row carries no values, only the
     * kind and which fields were present, so it is not a record of the person - with one exception,
     * handled by the caller: for a suppressed identity nothing is written at all.
     */
    private Future<Void> markConsumedWithoutCandidate(List<CandidateAssembly.Observed> subject) {
        /*
          No membership row: there is no candidate to hang one on, and inventing a candidate would
          create the record the gate just refused.

          The sitting is marked processed by the caller, after every subject has been through this,
          which is what keeps a refused search out of the work queue without recording anything
          further about the person.
        */
        return Future.succeededFuture();
    }

    // ── stages 6 to 8: the engine ────────────────────────────────────────────

    /**
     * One pass of the decision engine over the candidates awaiting it.
     *
     * <p>Ordered by {@code distinct_sessions} descending, which is the whole of what repetition is
     * permitted to do: rank spelling variants and set research priority. It is excluded from the
     * identity confidence the publication gate reads, because the episode token is per-tab and
     * somebody can clear {@code sessionStorage} and resubmit a fabricated identity ten times.
     * Insisting gets you investigated sooner; it does not get you published.
     *
     * @return how many candidates were decided
     */
    public Future<Integer> runEngineBatch(int limit) {
        return candidates.awaitingEngine(limit).compose(batch -> {
            Future<Integer> chain = Future.succeededFuture(0);
            for (Row candidate : batch) {
                chain = chain.compose(sofar -> decideAndApply(candidate)
                    .map(acted -> sofar + (acted ? 1 : 0))
                    .recover(failure -> {
                        System.err.println("candidate " + candidate.getLong("id")
                                         + " could not be decided: " + failure.getMessage());
                        return Future.succeededFuture(sofar);
                    }));
            }
            return chain;
        });
    }

    /**
     * Re-examines escalated candidates that something has arrived for.
     *
     * <p>{@code needs_admin_review} is not terminal for the engine: it may add evidence, may
     * re-evaluate, and may return a candidate to {@code awaiting_evidence} when a later observation
     * resolves the conflict. It may never publish, dismiss or associate one. Escalation is a
     * request for judgement and may be withdrawn by better information; an admin's decision may
     * not, which is what {@code admin_locked} is for.
     */
    public Future<Integer> reEvaluateEscalated(int limit) {
        if (!DiscoveryFlags.reEvaluationEnabled()) return Future.succeededFuture(0);
        return candidates.escalatedForReEvaluation(limit).compose(batch -> {
            Future<Integer> chain = Future.succeededFuture(0);
            for (Row candidate : batch) {
                chain = chain.compose(sofar -> reEvaluateOne(candidate)
                    .map(moved -> sofar + (moved ? 1 : 0))
                    .recover(failure -> Future.succeededFuture(sofar)));
            }
            return chain;
        });
    }

    private Future<Boolean> reEvaluateOne(Row candidate) {
        return buildInput(candidate).compose(input -> {
            // Only one question is asked here: is the thing that escalated it still true? A
            // conflict that is gone means the candidate goes back to the pipeline. Anything else
            // leaves it where a person can see it.
            if (input.reconciled().hasConflict()) return Future.succeededFuture(false);
            return decisions.recordEngine(null, candidate.getLong("id"),
                    candidate.getInteger("revision"), CandidateDecisionRepository.ACTION_DEFER,
                    PublicationPolicy.active().version(),
                    "re-evaluated: the conflict that escalated this is no longer present, so it "
                  + "returns to the pipeline rather than waiting for a person",
                    List.of(), false)
                .compose(done -> candidates.transition(null, candidate.getLong("id"),
                                                       candidate.getInteger("revision"),
                                                       CandidateState.AWAITING_EVIDENCE.wireName()))
                .map(row -> row != null);
        });
    }

    /**
     * One candidate: stage 6, then the engine.
     *
     * <p>Identity resolution runs first and separately, because it is the only stage that can
     * change the row the decision will be made against. When it stores a verdict the candidate's
     * revision has moved, so the row is re-read and everything downstream - the free confidences,
     * the merge, the gates, the decision - is computed from the new one. Deciding against the row
     * as it was read would apply a verdict to a revision that no longer exists, and the repository
     * would refuse it as a zero-row update that looks like nothing happening.
     */
    private Future<Boolean> decideAndApply(Row candidate) {
        return resolveIdentity(candidate).compose(this::decideAndApplyFrom);
    }

    /**
     * Stage 6, and the row to carry forward afterwards.
     *
     * <p>Returns the candidate unchanged on every outcome but a stored verdict: disabled, cached,
     * out of budget, already in flight, or failed all leave the pipeline exactly where it was, and
     * a failure in particular must not stop the free stages deciding what they can. The one case
     * that re-reads is the one that wrote.
     */
    private Future<Row> resolveIdentity(Row candidate) {
        if (identityResolver == null) return Future.succeededFuture(candidate);
        long id = candidate.getLong("id");
        return candidates.observationsOf(id)
            .compose(membership -> buildInput(candidate)
                .compose(input -> identityResolver.resolve(candidate, input, membership)))
            .compose(resolution -> {
                if (!resolution.stored()) {
                    /*
                      THE ALLOWANCE IS SPENT, SO A PERSON TAKES IT. Not retried quietly for ever
                      and not dropped quietly for ever: needs_admin_review is the existing visible
                      state, already in the admin queue, and the decision row says how many paid
                      attempts were made and why it stopped.

                      The candidate and everything observed about it are untouched - the state
                      move bumps the revision and leaves the fields, the confidences and the
                      resolution fingerprint alone - so an admin can correct a value, which
                      changes the question, which resets the allowance by construction.
                    */
                    if (resolution.disposition()
                            == CandidateIdentityResolver.Disposition.ATTEMPTS_EXHAUSTED) {
                        return candidates.transition(null, id,
                                    candidate.getInteger("revision"),
                                    CandidateState.NEEDS_ADMIN_REVIEW.wireName())
                            .compose(moved -> decisions.recordStageFailure(id,
                                        candidate.getInteger("revision"),
                                        PublicationPolicy.active().version(),
                                        "identity resolution: " + resolution.reason()))
                            .otherwiseEmpty()
                            .map(ignored -> candidate);
                    }
                    /*
                      THE SECOND INVISIBLE CHANNEL, and in production the commoner one.

                      resolve() has its own recover, which turns a failed provider call into a
                      SUCCEEDED future carrying Disposition.FAILED. So it never reaches the recover
                      below - it arrives here, as a resolution that stored nothing, and every
                      not-stored outcome was treated identically and dropped.

                      Most of those outcomes are not faults and must stay silent: DISABLED,
                      SERVED_FROM_CACHE, NOT_APPLICABLE, BUDGET_EXHAUSTED, ALREADY_IN_FLIGHT and
                      PAUSED_BY_ADMIN are all the pipeline working as designed, and recording them
                      would bury the trail in noise - a paused switch would write a row per
                      candidate per pass for as long as it stayed off.

                      FAILED is the exception: a call that was attempted, settled against the
                      budget, and produced nothing. That is money spent with no result, which is
                      exactly what an operator needs to be able to find. Still retryable: nothing
                      about the candidate changes.
                    */
                    if (resolution.disposition() == CandidateIdentityResolver.Disposition.FAILED) {
                        return decisions.recordStageFailure(id, candidate.getInteger("revision"),
                                    PublicationPolicy.active().version(),
                                    "identity resolution: " + resolution.reason())
                            .otherwiseEmpty()
                            .map(ignored -> candidate);
                    }
                    return Future.succeededFuture(candidate);
                }
                /*
                  THE VERDICT IS AUDITED EVEN WHEN IT CHANGES NOTHING ELSE. A paid call whose
                  answer leaves no trace is a call nobody can account for, and "why did this
                  candidate stop being publishable" is answerable only if the resolver's reason is
                  on the record beside the decision it caused.
                */
                String action = resolution.disposition()
                        == CandidateIdentityResolver.Disposition.AMBIGUOUS
                    ? CandidateDecisionRepository.ACTION_ESCALATE
                    : CandidateDecisionRepository.ACTION_DEFER;
                return candidates.byId(id).compose(fresh -> {
                    if (fresh == null) return Future.succeededFuture(candidate);
                    return decisions.recordEngine(null, id, fresh.getInteger("revision"), action,
                            PublicationPolicy.active().version(), resolution.reason(),
                            List.of(), false)
                        .map(done -> fresh);
                });
            })
            .recover(failure -> {
                /*
                  VISIBLE AND STILL RETRYABLE, which are two requirements and not one.

                  RETRYABLE: the candidate is returned exactly as it was read. No fingerprint, no
                  state change, no confidence written - so the next pass asks the question again.
                  A stage that could not answer must never read as having answered, because
                  "the call failed" and "the model was unconvinced" would then be the same row.

                  VISIBLE: and that is what was missing. This recover wrote one line to stderr and
                  nothing else, so `Column city does not exist` failed on every candidate on every
                  pass in production while candidate_decisions, the candidate rows and the budget
                  ledger all read like a quiet week. stderr in a container nobody is tailing is not
                  observability. recordStageFailure puts it on the candidate's own trail, which is
                  both queryable and already rendered on the admin card.

                  Deduplicated per (candidate, revision, message) inside the repository, because
                  this exact failure mode repeats every pass and an audit trail that is a million
                  copies of one line is worse than the stderr it replaced.

                  The recording itself is recovered too. A stage failure must not become a batch
                  failure because the attempt to write it down also failed: that would turn one
                  unresolved candidate into a stalled sweep.
                */
                System.err.println("identity resolution stage failed for candidate "
                                 + candidate.getLong("id") + ": " + failure.getMessage());
                return decisions.recordStageFailure(candidate.getLong("id"),
                            candidate.getInteger("revision"),
                            PublicationPolicy.active().version(),
                            "identity resolution: " + failure.getMessage())
                    .otherwiseEmpty()
                    .map(ignored -> candidate);
            });
    }

    /** The resolver, wired after construction like the auto-review service, for the same reason. */
    public ManagerDiscoveryService withIdentityResolver(CandidateIdentityResolver resolver) {
        this.identityResolver = resolver;
        return this;
    }

    /**
     * What a profile's title says when nobody ever said one.
     *
     * <p>Not configurable, because it is not a preference: it is the one job title that is true of
     * every manager on this site by construction, which is the whole reason it is safe to display
     * for somebody whose actual title nobody has stated.
     */
    static final String TITLE_FALLBACK = "Manager";

    private CandidateIdentityResolver identityResolver;

    private Future<Boolean> decideAndApplyFrom(Row candidate) {
        return buildInput(candidate).compose(input -> {
            PublicationPolicy policy = PublicationPolicy.active();
            CandidateDecisionEngine.Outcome outcome =
                CandidateDecisionEngine.decide(input, policy);

            /*
              RESEARCH IS ATTEMPTED ONLY WHEN IT COULD CHANGE THE ANSWER, which is when the
              candidate is deferring for want of evidence. Researching an escalated or dismissed
              candidate spends money on a question whose answer cannot be acted on, which is the
              exact shape of the 2026-12-02 waste one level up.
            */
            /*
              AND ONLY WHEN THERE IS SOMETHING TO RESEARCH WITH.

              `research` is null whenever no API key is configured - MainVerticle constructs it
              conditionally - and this called it anyway. The NullPointerException was swallowed by
              runEngineBatch's recover into one line of stderr, so with no key the engine decided
              NOTHING, on every candidate, on every pass. The queue filled with candidates in
              awaiting_resolution and no decision rows, which reads exactly like a quiet week.

              MainVerticle's own comment claimed the opposite in as many words: "with no key the
              pipeline still runs... the engine still decides - it simply never has corroboration
              to read". That is what this null check makes true. Found by running the pipeline
              against a local backend with no key, not by any test: the suites construct the
              service with a null research service, but every test that reached runEngineBatch
              produced an outcome other than `defer`, which is the one branch that calls it.
            */
            boolean researchCouldHelp = research != null
                && CandidateDecisionRepository.ACTION_DEFER.equals(outcome.action());

            Future<CandidateDecisionEngine.Input> withEvidence = researchCouldHelp
                ? research.researchPersonAtCompany(input.reconciled())
                    .compose(disposition ->
                        disposition == CandidateResearchService.Disposition.RESEARCHED
                            ? buildInput(candidate)
                            : Future.succeededFuture(input))
                : Future.succeededFuture(input);

            return withEvidence.compose(finalInput -> {
                CandidateDecisionEngine.Outcome finalOutcome =
                    CandidateDecisionEngine.decide(finalInput, policy);
                CandidateDecisionEngine.Outcome shadow =
                    CandidateDecisionEngine.shadowDecide(finalInput);

                Future<Void> shadowRecorded = shadow == null
                    ? Future.succeededFuture()
                    : decisions.recordEngine(null, candidate.getLong("id"),
                            candidate.getInteger("revision"), shadow.action(),
                            PublicationPolicy.C_PLUS.version(),
                            "SHADOW, not an act: " + shadow.reason(), shadow.evidenceIds(), true)
                        .mapEmpty();

                return shadowRecorded.compose(done -> apply(candidate, finalOutcome, policy));
            });
        });
    }

    /**
     * The title a verified title claim names, recovered exactly rather than parsed out of prose.
     *
     * <p>A title claim's key is {@code titleAtCompanyKey(name, company, title)}, which is
     * {@code name@company#title}. The prefix is known exactly here, so what follows it is the
     * normalised title as it was written - no splitting on a separator a company name might
     * contain, and no reading a value back out of an excerpt.
     *
     * <p>A {@code contradicts} row is skipped and so is an unverified one, which the query already
     * excludes. The rows arrive newest first, so the first usable one is the current finding.
     */
    private static String researchedTitleFrom(List<Row> titleRows, String nName, String nCompany) {
        if (titleRows == null || titleRows.isEmpty()) return null;
        String prefix = personAtCompanyKey(nName, nCompany) + "#";
        for (Row r : titleRows) {
            if (!CandidateEvidenceRepository.OUTCOME_SUPPORTS.equals(r.getString("outcome"))) {
                continue;
            }
            if (!Boolean.TRUE.equals(r.getBoolean("passage_verified"))) continue;
            String key = r.getString("claim_key");
            if (key == null || !key.startsWith(prefix)) continue;
            String title = key.substring(prefix.length()).trim();
            if (!title.isEmpty()) return title;
        }
        return null;
    }

    /**
     * Rebuilds everything the engine reads, from rows that survive the 7-day payload.
     *
     * <p>{@code assertedTogether} and {@code explicitSearch} are derived from the membership rows -
     * their {@code observed_kind} and {@code fields_borne} - rather than from the payloads, which is
     * what lets a candidate still be decided after its observations have expired. The reconciled
     * values come from the candidate's own {@code fields}, which is where they were written when
     * the strings still existed.
     */
    private Future<CandidateDecisionEngine.Input> buildInput(Row candidate) {
        JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);
        Confidences confidences = CandidateDecisionEngine.confidencesOf(candidate);

        return candidates.observationsOf(candidate.getLong("id")).compose(membership -> {
            boolean assertedTogether = false;
            boolean explicitSearch = false;
            Long selected = null;
            Set<String> conflicted = new LinkedHashSet<>();

            List<Long> observationIds = new ArrayList<>();
            for (Row m : membership) {
                Long oid = m.getLong("observation_id");
                if (oid != null) observationIds.add(oid);
                ObservationKind kind = ObservationKind.fromWireName(m.getString("observed_kind"));
                if (kind == null) continue;
                if (kind == ObservationKind.SEARCH_SUBMITTED) explicitSearch = true;
                String[] borne = m.getArrayOfStrings("fields_borne");
                if (kind.asserts() && borne != null) {
                    boolean n = false, c = false, t = false;
                    for (String b : borne) {
                        if (F_NAME.equals(b))    n = true;
                        if (F_COMPANY.equals(b)) c = true;
                        if (F_TITLE.equals(b))   t = true;
                    }
                    if (n && c && t) assertedTogether = true;
                }
            }
            for (String field : ALL_FIELDS) {
                JsonObject f = fields.getJsonObject(field);
                if (f != null && Boolean.TRUE.equals(f.getBoolean("conflict"))) conflicted.add(field);
            }

            CandidateAssembly.Reconciled reconciled = new CandidateAssembly.Reconciled(
                fields, conflicted, assertedTogether, explicitSearch, null, selected,
                membership.size());

            String nName    = reconciled.normalized(F_NAME);
            String nCompany = reconciled.normalized(F_COMPANY);

            /*
              IS THE STORED IDENTITY RESOLUTION AN ANSWER ABOUT THIS CANDIDATE AS IT IS NOW?

              The same call CandidateIdentityResolver makes, deliberately: two ways of computing
              this key is two ways of disagreeing about whether an answer is current. It covers the
              observation ids and the normalised values, so appending an observation or editing a
              field makes the stored verdict an answer to a different question.

              Free here. The membership rows are already loaded for the loop above, which is why
              this is computed at the decision site rather than with another query.
            */
            String storedResolution = candidate.getString("resolution_fingerprint");

            Future<List<Row>> live = candidates.retrieveLiveManagers(nName, nCompany, 10);
            Future<List<Row>> claims = nName.isEmpty() || nCompany.isEmpty()
                ? Future.succeededFuture(List.of())
                : evidence.freshFor(CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY,
                                    personAtCompanyKey(nName, nCompany));
            Future<Boolean> companyResolved = companyExists(nCompany);
            Future<DiscoveryGate.Refusal> gate = DiscoveryGate.checkDatabase(
                pool, reconciled.value(F_NAME), nName, nCompany.isEmpty() ? null : nCompany, null);

            Future<List<Row>> nearby = candidates.retrieve(nName, lastToken(nName), nCompany,
                reconciled.normalized(F_TITLE), DiscoveryFlags.maxCandidatesPerCall());

            /*
              THE TITLE CLAIMS TOO, AND THIS IS WHAT MAKES A FOUR-FIELD SEARCH FINISHABLE.

              `claims` above asks for one exact key, person_at_company. A title claim's key carries
              the title - name@company#title - so asking for one by key means already knowing the
              answer, which a search that submitted no title does not. Research is what supplies
              it, and these rows are how it gets back here.

              Without this the engine never saw a title finding at all: validatedSupport and
              backingFor both look through input.evidence(), and only person rows were ever in it.
            */
            Future<List<Row>> titleClaims = nName.isEmpty() || nCompany.isEmpty()
                ? Future.succeededFuture(List.of())
                : evidence.freshTitleClaimsFor(personAtCompanyKey(nName, nCompany) + "#");

            return Future.all(List.of(live, claims, companyResolved, gate, nearby, titleClaims))
                .map(composite -> {
                    List<Row> liveMatches = composite.resultAt(0);
                    List<Row> personClaims = composite.resultAt(1);
                    boolean resolved = composite.resultAt(2);
                    DiscoveryGate.Refusal refusal = composite.resultAt(3);
                    List<Row> otherCandidates = composite.resultAt(4);
                    List<Row> titleRows = composite.resultAt(5);

                    List<Row> evidenceRows = new ArrayList<>(personClaims);
                    evidenceRows.addAll(titleRows);

                    DiscoveryGate.Refusal valueRefusal = DiscoveryGate.checkValues(
                        reconciled.value(F_NAME), reconciled.value(F_TITLE));

                    /*
                      SCORED FREELY, THEN THE RESOLVER'S ANSWER LAID OVER IT.

                      The stored confidences are whatever a metered resolution concluded last time,
                      or nothing at all. The free score is recomputed on every pass, because it
                      depends on what else has been retrieved since - a candidate that was
                      unambiguous yesterday may have something near it today, and an identity
                      confidence that went stale would gate a publication on a fact that is no
                      longer true.

                      mergeWithResolver decides which wins per field. The resolver owns identity
                      and duplicate; it is deliberately not allowed near employment, which is
                      decided by evidence and policy.
                    */
                    /*
                      IS THE STORED ANSWER AN ANSWER TO THE QUESTION BEING ASKED NOW?

                      Computed here rather than above, because the offered live rows are part of
                      the identity question and are only known at this point. The same call the
                      resolver makes, with the same inputs, so there is one definition of "current"
                      and the two cannot disagree.

                      Free: the membership rows and the live matches are both already loaded.
                    */
                    String currentResolution = CandidateAssembly.resolutionFingerprintOf(
                        reconciled, observationIds,
                        CandidateIdentityResolver.liveMatchIds(liveMatches),
                        AnthropicClient.reviewModel(),
                        AnthropicClient.IDENTITY_PROMPT_VERSION);
                    boolean resolutionIsCurrent = currentResolution.equals(storedResolution);

                    Confidences free = DeterministicConfidence.score(
                        reconciled, liveMatches, otherCandidates, resolved);
                    Confidences merged = DeterministicConfidence.mergeWithResolver(free,
                        hasStoredConfidences(candidate) ? confidences : null);

                    /*
                      WHAT RESEARCH ESTABLISHED, OFFERED AS A CORRECTION.

                      proposedCorrections was always null here, so considerCorrection - the whole
                      cosmetic / evidence-backed / escalate ladder - was reached by nothing in
                      production. A four-field search therefore stayed titleless for ever, and "no
                      title" is a publication precondition.

                      Only the title, and only when the candidate has none. Filling an absent value
                      from a retrieved passage is not the same act as overwriting an observed one:
                      nobody stated a title here, so there is nothing to contradict and no
                      historical value to rewrite. A title that disagrees with an observed one
                      still goes through sameRole and still escalates, which is where a promotion
                      is caught.
                    */
                    JsonObject proposed = null;
                    if (reconciled.normalized(F_TITLE).isEmpty()) {
                        String found = researchedTitleFrom(titleRows, nName, nCompany);
                        if (found != null) proposed = new JsonObject().put(F_TITLE, found);
                    }

                    return new CandidateDecisionEngine.Input(candidate, reconciled, merged,
                        liveMatches, evidenceRows,
                        refusal != null ? refusal : valueRefusal, resolved, false,
                        proposed, resolutionIsCurrent);
                });
        });
    }

    /**
     * Whether a metered resolution has ever run on this candidate.
     *
     * <p>An empty {@code confidences} object is the initial state, and treating it as a resolver
     * verdict of all-LOW would permanently pin identity at LOW: {@code mergeWithResolver} lets the
     * resolver lower identity, so an absent answer read as a negative answer would mean no
     * candidate could ever be published until a metered call had been made about it. That is the
     * inert pipeline this whole free-scoring path exists to avoid.
     */
    private static boolean hasStoredConfidences(Row candidate) {
        /*
          THE FINGERPRINT, NOT THE CONFIDENCES OBJECT, and the difference was a severe bug.

          This read `confidences != null && !confidences.isEmpty()`, and `create` writes
          Confidences.unknown() - all five LOW - so EVERY candidate had a non-empty confidences
          object from the moment it existed. mergeWithResolver reads a LOW identity from the
          resolver as "it looked and was not convinced" and pins identity at LOW, so every
          candidate was permanently unpublishable, from creation, whether or not a metered call
          had ever been made about it. That is precisely the inert pipeline the javadoc above
          says this method exists to prevent, and it was doing the opposite.

          resolution_fingerprint is written by exactly one thing - CandidateIdentityResolver.store,
          after a call that came back - so it is the only honest answer to "has a metered
          resolution ever run on this candidate".
        */
        return candidate.getString("resolution_fingerprint") != null;
    }

    /**
     * Whether the employer resolves to a real {@code companies} row.
     *
     * <p>Queried rather than taken from the observation's {@code company_id}, which is only set
     * when the employer was chosen from autocomplete. C+ requires the company to be independently
     * established, and "somebody typed a name that happens to match a row we already hold" is the
     * same fact however they typed it.
     *
     * <p>Uses the case-insensitive uniqueness index on {@code LOWER(TRIM(name))}, which is the one
     * definition of company-name identity in this schema.
     */
    private Future<Boolean> companyExists(String normalizedCompany) {
        if (normalizedCompany == null || normalizedCompany.isEmpty()) {
            return Future.succeededFuture(false);
        }
        return pool.preparedQuery(
                "SELECT 1 FROM companies WHERE LOWER(TRIM(name)) = $1 LIMIT 1")
            .execute(Tuple.of(normalizedCompany))
            .map(rows -> rows.iterator().hasNext());
    }

    // ── applying an outcome ──────────────────────────────────────────────────

    private Future<Boolean> apply(Row candidate, CandidateDecisionEngine.Outcome outcome,
                                  PublicationPolicy policy) {
        long id = candidate.getLong("id");
        int revision = candidate.getInteger("revision");
        CandidateState state = CandidateState.fromWireName(candidate.getString("state"));

        /*
          THE ENGINE NEVER CLOSES A CANDIDATE IT IS NOT ALLOWED TO.

          needs_admin_review may gain evidence and may be re-evaluated; it may not be published,
          dismissed or associated. admin_locked may not be touched at all. Checked here as well as
          in the repository's WHERE clause, so the refusal is legible at the decision point rather
          than appearing as a mysterious zero-row update.
        */
        if (state == null || !state.engineMayWrite()) return Future.succeededFuture(false);
        boolean closing = outcome.isPublish() || outcome.isAssociate()
            || CandidateDecisionRepository.ACTION_DISMISS.equals(outcome.action());
        if (closing && !state.engineMayClose()) return Future.succeededFuture(false);

        if (outcome.isPublish()) return publish(candidate, outcome, policy);

        if (outcome.isAssociate()) {
            return pool.withTransaction(conn ->
                candidates.markResolvedAgainstExisting(conn, id, revision, outcome.associateTo(),
                                                       policy.version())
                    .compose(updated -> {
                        if (updated == null) return Future.succeededFuture(false);
                        return decisions.record(conn, id, revision, outcome.action(),
                                CandidateDecisionRepository.BY_ENGINE, null, policy.version(),
                                outcome.reason(), outcome.evidenceIds(), false, null)
                            .map(done -> true);
                    }));
        }

        if (CandidateDecisionRepository.ACTION_CORRECT.equals(outcome.action())) {
            return applyCorrection(candidate, outcome, policy);
        }

        /*
          AND IT NEVER TAKES A CANDIDATE BACK OFF SOMEBODY'S DESK.

          `defer` carries nextState = awaiting_evidence, which is right for a candidate the
          pipeline is still working on and wrong for one that has been escalated: it would hand a
          candidate straight back to the pipeline on the very next pass, with nothing having
          changed, and the thing that escalated it still true. An ambiguous identity would stop
          needing a person about a second after the resolver said it did.

          Withdrawing an escalation is reEvaluateOne's job, and only when the conflict that caused
          it is demonstrably gone. Here the decision is still recorded - the engine looked and had
          nothing to add, which is worth knowing - and the state is left where the person can see
          it.

          Found by anAmbiguousIdentityEscalates, which only started failing once the research
          service's null guard let this path be reached at all. Before that the whole pass died on
          a NullPointerException and the escalation survived by accident.
        */
        String nextState = state.needsAPerson() || outcome.nextState() == null
            ? null : outcome.nextState().wireName();
        return pool.withTransaction(conn ->
            candidates.transition(conn, id, revision, nextState)
                .compose(updated -> {
                    if (updated == null) return Future.succeededFuture(false);
                    return decisions.record(conn, id, revision, outcome.action(),
                            CandidateDecisionRepository.BY_ENGINE, null, policy.version(),
                            outcome.reason(), outcome.evidenceIds(), false, null)
                        .map(done -> true);
                }));
    }

    /**
     * Publishes a candidate.
     *
     * <h2>Two steps, and why it is not one transaction</h2>
     *
     * <p>The specification asks for the candidate state change, {@code applyApproval} and the
     * decision row in one transaction. {@code applyApproval} runs on the pool and does five things
     * besides changing a status - it reslugs, recalculates, notifies, retires a stand-in and
     * resolves a logo - two of which reach outside the database. Making it transaction-aware would
     * change the single publication path that the admin endpoint also uses, on a live product, for
     * an atomicity that can be obtained another way. <b>This is a documented deviation.</b>
     *
     * <p>So instead:
     *
     * <ol>
     *   <li><b>One transaction</b> creates the pending manager row, marks the candidate approved
     *       pointing at it, and records the decision. Every constraint holds at the commit:
     *       {@code candidate_approved_has_manager} is satisfied, and the row created is
     *       {@code pending_approval}, which no public surface serves. There is no state visible to
     *       anybody in which a candidate is approved without its manager or the reverse.</li>
     *   <li><b>Then</b> {@code applyApproval}, outside it. If that fails or the process dies, the
     *       manager stays pending and the candidate says approved - which is recoverable, is
     *       detected by {@link #healUnpublishedApprovals}, and is exactly the state the legacy
     *       capture path already produces in volume.</li>
     * </ol>
     *
     * <p>Idempotence comes from two places, neither of them application logic: the revision guard
     * means the loser of a race updates zero rows and abandons, and
     * {@code manager_candidates_one_per_manager} means two candidates cannot become one manager.
     */
    private Future<Boolean> publish(Row candidate, CandidateDecisionEngine.Outcome outcome,
                                    PublicationPolicy policy) {
        long id = candidate.getLong("id");
        int revision = candidate.getInteger("revision");
        JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);

        String name    = valueOf(fields, F_NAME);
        String company = valueOf(fields, F_COMPANY);
        String stated  = valueOf(fields, F_TITLE);
        String country = valueOf(fields, F_COUNTRY);
        String state   = valueOf(fields, F_STATE);

        /*
          THE TITLE FALLBACK, and why it is applied here rather than defaulted in SQL.

          CandidateDecisionEngine no longer blocks publication for want of a title: most ordinary
          people's job titles are not written down anywhere this product may read, and that was the
          commonest reason a genuine candidate sat in the queue for ever. TITLE_FALLBACK is true of
          every manager on the site by construction and is the least specific thing that can be
          said about one.

          managers.title is TEXT NOT NULL, so there is no option to leave it empty and let a
          renderer decide. It is therefore stored, and title_is_fallback (V133) is what keeps
          "Manager" the placeholder distinguishable from "Manager" the statement. A column default
          could not do this job: a default cannot know whether the value handed to it was stated or
          invented.
        */
        boolean titleIsFallback = stated == null || stated.isBlank();
        String title = titleIsFallback ? TITLE_FALLBACK : stated;

        return pool.withTransaction(conn ->
            managers.createPending(conn, name, company, title, "active", country, state,
                                   null, null, null, titleIsFallback)
                .compose(managerRow -> {
                    long managerId = managerRow.getLong("id");
                    return writeAcceptedRoles(conn, id, managerId)
                        .compose(written -> candidates.markApproved(conn, id, revision, managerId,
                                                                    policy.version()))
                        .compose(updated -> {
                            if (updated == null) {
                                /*
                                  THE CANDIDATE MOVED UNDERNEATH THIS DECISION, so the whole
                                  transaction is abandoned and the pending manager row it created
                                  is rolled back with it. That is the loser of a two-worker race,
                                  and it leaves nothing behind.
                                */
                                return Future.failedFuture(new StaleDecision(id, revision));
                            }
                            return decisions.record(conn, id, revision, outcome.action(),
                                    CandidateDecisionRepository.BY_ENGINE, null, policy.version(),
                                    outcome.reason(), outcome.evidenceIds(), false, null)
                                .map(done -> managerId);
                        });
                }))
            /*
              adminService IS NULLABLE, and the career history is already written.

              This service is constructed without an AdminService wherever approval is not needed,
              the integration harness included, and the roles and the manager row are committed by
              the transaction above. Throwing here would lose a successful publication to a
              missing collaborator; leaving the manager pending is what every other failure of
              this step already does, and healUnpublishedApprovals finds it later.
            */
            .compose(managerId -> adminService == null
                ? Future.succeededFuture(false)
                : adminService.applyApproval(managerId, null, null)
                .map(published -> true)
                .recover(failure -> {
                    /*
                      THE PROFILE IS CREATED AND NOT YET PUBLISHED. Reported rather than retried
                      here, because a retry inside a failure path is how a transient fault becomes a
                      loop. healUnpublishedApprovals finds it on the next maintenance pass.
                    */
                    System.err.println("candidate " + id + " created manager " + managerId
                                     + " but applyApproval failed, so it is still pending: "
                                     + failure.getMessage());
                    return Future.succeededFuture(false);
                }))
            .recover(failure -> {
                if (failure instanceof StaleDecision) return Future.succeededFuture(false);
                return Future.failedFuture(failure);
            });
    }

    /**
     * Writes a verified correction, and deliberately stops there.
     *
     * <p>The candidate goes to {@code awaiting_evidence} with a bumped revision, so the next pass
     * re-evaluates every publication precondition against the corrected value from scratch. The
     * correction is an input change, never a reason to publish - and because the resolution
     * fingerprint is left alone, a casing fix costs nothing: it does not re-ask the identity
     * question it did not change.
     */
    private Future<Boolean> applyCorrection(Row candidate, CandidateDecisionEngine.Outcome outcome,
                                            PublicationPolicy policy) {
        long id = candidate.getLong("id");
        int revision = candidate.getInteger("revision");
        JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);
        JsonObject proposed = outcome.correctedFields();
        if (proposed == null || proposed.isEmpty()) return Future.succeededFuture(false);

        /*
          BEFORE AND AFTER, ON THE RECORD, PER FIELD.

          `because` is the only surviving explanation of a value once the seven-day payload has
          gone, so it carries the value that was replaced and the evidence row that justified
          replacing it. A correction whose previous value nobody can read is a correction nobody
          can undo or argue with.
        */
        JsonObject corrected = fields.copy();
        StringBuilder beforeAndAfter = new StringBuilder();
        String citation = outcome.evidenceIds() == null || outcome.evidenceIds().isEmpty()
            ? null : "evidence:" + outcome.evidenceIds().get(0);

        for (String field : proposed.fieldNames()) {
            JsonObject existing = corrected.getJsonObject(field);
            /*
              A FIELD NOBODY OBSERVED IS ESTABLISHED HERE, NOT CORRECTED, and this read
              `if (existing == null) continue`.

              So the engine decided an evidence-backed correction, recorded the decision, wrote
              NOTHING, and did it again on the next pass - the trail read "correct: ... Applied:"
              with the list empty, three passes in a row. For a four-field search that is every
              title research ever establishes, which is why such a search could not finish.

              Its provenance says what actually happened: established from a retrieved passage
              where no observation stated a value. previousValue is deliberately ABSENT rather
              than null-as-a-string, because there was no previous value and recording one would
              put a fact in the audit that never existed.
            */
            if (existing == null) {
                String now = proposed.getString(field);
                if (beforeAndAfter.length() > 0) beforeAndAfter.append("; ");
                beforeAndAfter.append(field).append(": (none) -> \"").append(now).append('"');
                corrected.put(field, new JsonObject()
                    .put("value", now)
                    .put("source", citation == null ? "research:engine" : "research:" + citation)
                    .put("because", "established from a retrieved passage"
                          + (citation == null ? "" : " (" + citation + ")")
                          + ", where no observation stated one")
                    .put("variants", 1));
                continue;
            }
            String was = existing.getString("value");
            String now = proposed.getString(field);
            if (beforeAndAfter.length() > 0) beforeAndAfter.append("; ");
            beforeAndAfter.append(field).append(": \"").append(was).append("\" -> \"")
                          .append(now).append('"');
            corrected.put(field, new JsonObject()
                .put("value", now)
                .put("source", citation == null ? "correction:engine" : "correction:" + citation)
                .put("because", (citation == null
                        ? "cosmetic correction, verified by normalising both sides against the "
                        : "correction backed by a retrieved passage (" + citation + "), against the ")
                      + "observed value \"" + was + "\"")
                .put("previousValue", was)
                .put("variants", existing.getInteger("variants", 1)));
        }

        final String changes = beforeAndAfter.toString();

        /*
          THE PROTECTION RULES ARE RE-CHECKED AT THE MOMENT OF WRITING, not when the batch was
          read. A suppression can arrive between the two, and a correction is still a write about
          a named person: applying one to somebody who asked to be removed would be a worse
          failure than publishing them, because nothing about it looks like a publication.

          The revision guard inside update() covers the other half - an admin locking the
          candidate, or a later observation arriving - by refusing the write outright.
        */
        String name    = CandidateDecisionEngine.fieldsOf(candidate) == null
                         ? null : valueOf(fields, F_NAME);
        String company = valueOf(fields, F_COMPANY);
        return DiscoveryGate.checkDatabase(pool, name, normalize(name),
                    normalize(company).isEmpty() ? null : normalize(company), null)
            .compose(refusal -> {
                if (refusal != null) {
                    System.err.println("correction to candidate " + id + " abandoned: "
                                     + refusal.reason());
                    return Future.succeededFuture(false);
                }
                return pool.withTransaction(conn ->
                    candidates.update(conn, id, revision, corrected, null,
                                      CandidateState.AWAITING_EVIDENCE.wireName(), null)
                        .compose(updated -> {
                            if (updated == null) return Future.succeededFuture(false);
                            return decisions.record(conn, id, revision,
                                    CandidateDecisionRepository.ACTION_CORRECT,
                                    CandidateDecisionRepository.BY_ENGINE, null, policy.version(),
                                    outcome.reason() + ". Applied: " + changes,
                                    outcome.evidenceIds(), false, null)
                                .map(done -> true);
                        }));
            });
    }

    /** The revision guard refused a decision. Not an error: the candidate moved. */
    private static final class StaleDecision extends RuntimeException {
        StaleDecision(long candidateId, int revision) {
            super("candidate " + candidateId + " moved from revision " + revision
                + " while a decision was being applied, so the decision is discarded");
        }
    }

    // ── the published-profile quality workstream ─────────────────────────────

    /**
     * Reviews profiles that are ALREADY PUBLISHED, under its own flag and its own budget.
     *
     * <h2>Why this is a workstream and not part of the sweep</h2>
     *
     * <p>It used to be. {@code findAwaitingAutoReview} selected {@code pending_approval},
     * {@code approved} AND {@code ghost}, so one job with one budget walked the 132-row moderation
     * queue and then the roughly four thousand published rows from the government-records import.
     * The queue cleared in about twenty minutes and the next four hours went on profiles where an
     * {@code approve} verdict changes nothing: 1,098 verdicts, about $30, roughly 950 of that
     * shape. The expensive half was invisible because it shared a budget with the useful half.
     *
     * <p>So it has its own cap, which {@link DiscoveryFlags#publishedQualityDailyCapCents()}
     * defaults to an order of magnitude below the others. At that figure this workstream cannot
     * repeat that run whatever its flag says, which is the point of giving it a separate ledger
     * rather than a separate switch alone.
     *
     * <h2>And its permitted actions are narrower</h2>
     *
     * <p>A correction to a live profile changes what the directory asserts about a real person, so
     * nothing here publishes, rejects or edits. The verdict is recorded in
     * {@code manager_auto_reviews} and raises a flag for somebody to read, which is the only thing
     * a verdict on an already-public row can usefully do.
     *
     * @return how many profiles were judged
     */
    public Future<Integer> runPublishedQualityReview(int limit) {
        if (!DiscoveryFlags.publishedQualityReviewEnabled()) return Future.succeededFuture(0);
        if (autoReview == null) return Future.succeededFuture(0);

        /*
          THE BUDGET IS CHECKED BEFORE THE QUERY, not after. Reading the batch first and then
          discovering there is no budget costs a query for nothing, and more importantly it is the
          shape that invites somebody to "just do a few" when the cap is reached.
        */
        return budget.today(AiBudgetRepository.WS_PUBLISHED_QUALITY).compose(today -> {
            int cap = DiscoveryFlags.publishedQualityDailyCapCents();
            if (today.isPresent()
                && today.get().getInteger("reserved_cents") >= today.get().getInteger("cap_cents")) {
                return Future.succeededFuture(0);
            }
            return managers.findPublishedAwaitingQualityReview(limit).compose(ids -> {
                Future<Integer> chain = Future.succeededFuture(0);
                for (Long managerId : ids) {
                    chain = chain.compose(sofar -> reserveAndReviewPublished(managerId, cap)
                        .map(judged -> sofar + (judged ? 1 : 0)));
                }
                return chain;
            });
        });
    }

    /**
     * One published profile, reserved against this workstream's cap before the call.
     *
     * <p>The reservation wraps {@code ManagerAutoReviewService.review}, which does its own
     * recording. Settled at the maximum rather than the actual, because the token counts are
     * written to {@code manager_auto_reviews} by that service and are not returned here: settling
     * at the maximum over-counts, which is the safe direction, and the alternative - reading the
     * row back to find out - is a query per call to save a fraction of a cent.
     */
    private Future<Boolean> reserveAndReviewPublished(long managerId, int capCents) {
        int reserved = MeteredCall.boundedCents(4000, 2048, 2);
        String fingerprint = "published_quality|" + managerId + "|"
            + AnthropicClient.reviewModel() + "|" + AnthropicClient.REVIEW_PROMPT_VERSION;

        return MeteredCall.<io.vertx.core.json.JsonObject>run(budget,
                AiBudgetRepository.WS_PUBLISHED_QUALITY, capCents, reserved, fingerprint,
                AiBudgetRepository.OP_IDENTITY,
                () -> autoReview.review(managerId),
                verdict -> null)
            .compose(result -> {
                if (!result.called() || result.value() == null) {
                    return Future.succeededFuture(result.called());
                }
                /*
                  A VERDICT ON A LIVE PROFILE MAY PROPOSE AN EMPLOYMENT AND MAY DO NOTHING ELSE.
                  The review itself edits nothing - that is the workstream's whole constraint -
                  and this is the one onward action it is permitted, because adding a proposed row
                  takes nothing away from the profile and goes through the moderation queue like
                  any other unaccepted employment.
                */
                Long auditId = result.value().getLong("auditId");
                if (auditId == null) return Future.succeededFuture(true);
                return proposeResearchedRole(auditId, managerId).map(proposed -> true);
            })
            .otherwise(false);
    }


    /**
     * A role research turned up for a LIVE profile becomes a proposal, never an edit.
     *
     * <h2>What this may and may not do to a published person</h2>
     *
     * <p>Nothing here changes {@code managers.title}, and nothing here touches an existing
     * {@code career_history} row. Both are forbidden for the same reason: a live profile's roles
     * carry ratings, and rewriting the title of a role somebody was rated in reattributes their
     * rating to a job the person held at a different time. The historical record and its
     * attribution are preserved by never being written to.
     *
     * <p>What it does instead is add a {@code career_history} row in state {@code proposed}, at
     * the same employer, which is the product's existing moderation path for an employment nobody
     * has accepted yet: it appears in the moderation queue, it is not rateable until accepted,
     * and a moderator can reject it in one press. {@code source = 'research'} (V128), NOT
     * {@code 'import'}: {@code 'import'} is what {@code materialiseManagerRecordEmployment} writes
     * for the manager record's own employment, which is exactly what somebody rating their current
     * boss needs to pick, so writing this row as {@code 'import'} made the two indistinguishable
     * in the one place the distinction matters. And a rejection is final: the idempotence guard
     * counts a rejected row, so a later pass does not propose this employment again.
     *
     * <h2>And the evidence bar is the publication bar</h2>
     *
     * <p>A proposal is only made when a passage is <b>retrieved</b> from a permitted source and
     * found to name this person beside this employer and to spell the researched title. The
     * verdict's own prose is not evidence, and the row recorded in {@code candidate_evidence} says
     * which it was: {@code supports} with a passage, or {@code unverified} with the reason it did
     * not hold up. An unverified attempt proposes nothing and blocks nothing: the claim stays
     * open for a later, better-sourced pass.
     *
     * @return true when a proposal was written
     */
    private Future<Boolean> proposeResearchedRole(long auditId, long managerId) {
        if (verifier == null) return Future.succeededFuture(false);
        return pool.preparedQuery("""
                SELECT r.corrections, r.evidence, r.model, r.prompt_version,
                       m.name, m.company, m.company_id, m.title
                  FROM manager_auto_reviews r
                  JOIN managers m ON m.id = r.manager_id
                 WHERE r.id = $1 AND r.manager_id = $2
                """)
            .execute(Tuple.of(auditId, managerId))
            .compose(rs -> {
                if (!rs.iterator().hasNext()) return Future.succeededFuture(false);
                Row row = rs.iterator().next();

                JsonObject corrections = row.getJsonObject("corrections");
                String researched = proposedValue(corrections, F_TITLE);
                String name    = row.getString("name");
                String company = row.getString("company");
                Long companyId = row.getLong("company_id");
                String held    = row.getString("title");

                if (researched == null || researched.isBlank() || companyId == null
                    || name == null || company == null || company.isBlank()) {
                    return Future.succeededFuture(false);
                }
                /*
                  NOTHING TO PROPOSE: THE ROLE THEY ALREADY HOLD, DIFFERENTLY SPELLED - unless a
                  page states WHEN, in which case the title is not the whole question.

                  A RETURN to the same employer in the same title is a second, distinct
                  employment: somebody is Depot Lead, leaves, and is hired back as Depot Lead. The
                  title matches and the employment does not, so bailing on the title alone made
                  every return unproposable.

                  With an evidenced period the decision moves to writeProposedRole's guard, which
                  compares start days and is the thing that can actually tell a return from a
                  re-proposal: same start day, or an existing row with no known period, is still
                  refused.
                */
                boolean periodStated = periodIn(row.getJsonObject("evidence")) != null;
                if (!periodStated && TitleEquivalence.sameRole(held, researched)) {
                    return Future.succeededFuture(false);
                }

                String url = firstPageUrl(row.getJsonObject("evidence"));
                if (url == null) return Future.succeededFuture(false);

                String claimKey = titleAtCompanyKey(normalize(name), normalize(company),
                                                    normalize(researched));
                String model = row.getString("model");
                Integer promptVersion = row.getInteger("prompt_version");

                return verifier.verify(url, name, company).compose(passage -> {
                    boolean spellsTheTitle = passage.verified() && passage.passage() != null
                        && normalize(passage.passage()).contains(normalize(researched));

                    if (!spellsTheTitle) {
                        return evidence.record(null,
                                CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY, claimKey,
                                CandidateEvidenceRepository.OUTCOME_UNVERIFIED, url,
                                "a review of the published profile proposed the title \""
                              + researched + "\" citing this page, and " + (passage.verified()
                                    ? "the retrieved passage does not spell that title"
                                    : "no passage naming them could be retrieved from it")
                              + ". No employment is proposed on this.",
                                model, promptVersion,
                                CandidateEvidenceRepository.SOURCE_RESEARCH,
                                false, passage.how(), passage.httpStatus())
                            .map(done -> false);
                    }

                    return evidence.record(null,
                            CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY, claimKey,
                            CandidateEvidenceRepository.OUTCOME_SUPPORTS, url,
                            passage.passage(), model, promptVersion,
                            CandidateEvidenceRepository.SOURCE_RESEARCH,
                            true, passage.how(), passage.httpStatus())
                        .compose(evidenceId -> writeProposedRole(managerId, companyId, company,
                                researched, evidenceId,
                                evidencedPeriod(periodIn(row.getJsonObject("evidence")),
                                                passage.passage(), name)));
                });
            })
            .recover(failure -> {
                System.err.println("role proposal for manager " + managerId + " failed: "
                                 + failure.getMessage());
                return Future.succeededFuture(false);
            });
    }

    /**
     * The proposal itself, idempotent on the employment it describes.
     *
     * <p>{@code NOT EXISTS} on the same employer and the same normalised title in ANY state that
     * records a decision, so a second pass over the same profile does not stack proposals, a role
     * a moderator has already accepted is not proposed again, and - the case the narrower list
     * missed - neither is one a moderator has REJECTED. {@code period_known = FALSE}: research establishes
     * that somebody holds a title, never when they started, and
     * {@code career_period_known_has_a_date} would refuse a claimed period with no date behind it.
     */
    private Future<Boolean> writeProposedRole(long managerId, long companyId, String company,
                                              String title, Long evidenceId, JsonObject period) {
        /*
          REAL TEMPORALS, not ISO strings. The ::timestamptz cast makes the driver infer
          OffsetDateTime for these parameters, and a String is refused at encoding time - which
          surfaced only as "role proposal failed" through the recover below.

          Midnight UTC, because what survived evidencedPeriod is a DAY at best: the column is a
          timestamptz and start_day is the generated date derived from it, which is the value every
          comparison here actually uses.
        */
        java.time.OffsetDateTime start = atStartOfDayUtc(
            period == null ? null : period.getString("start"));
        java.time.OffsetDateTime end = atStartOfDayUtc(
            period == null ? null : period.getString("end"));
        /*
          HOW PRECISE THE SOURCE WAS, recorded beside the date (V129).

          A page very often gives only a year, and start_date is a timestamptz: without this a
          year stored as the first of January is indistinguishable from a stated first of January,
          both to a reader and to the admin merge that compares start_day. Null where no date was
          established, which the V129 constraints require.
        */
        String startPrecision = start == null || period == null
            ? null : period.getString("startPrecision");
        String endPrecision = end == null || period == null
            ? null : period.getString("endPrecision");
        return pool.preparedQuery("""
                INSERT INTO career_history
                    (manager_id, company, company_id, title, start_date, end_date,
                     start_precision, end_precision, period_known, state, source)
                /*
                  source = 'research', NOT 'import' (V128).

                  'import' is what materialiseManagerRecordEmployment writes for the manager
                  record's OWN employment, which is exactly what somebody rating their current boss
                  needs to pick. Writing this row as 'import' made the two indistinguishable in the
                  one place the distinction matters, and five readers of career_history filter on
                  manager_id and not on state - so this row was public career history, and on a
                  manager with no other open role it took over the headline.
                */
                /*
                  THE DATES WHEN A PAGE STATED THEM, and period_known with them.

                  This wrote period_known = FALSE unconditionally, on the reasoning that research
                  establishes that somebody holds a title and never when they started. That was
                  true of research that never asked. It does now, and a period that survived
                  evidencedPeriod came out of a sentence retrieved from the page with the dates in
                  it, which is a better source than most contributor submissions.

                  Still FALSE when nothing stated them: an undated employment is the honest record
                  of a page that gave no dates.
                */
                SELECT $1, $2, $3, $4, $5::timestamptz, $6::timestamptz,
                       $7, $8, ($5 IS NOT NULL), 'proposed', 'research'
                 WHERE NOT EXISTS (
                        SELECT 1 FROM career_history ch
                         WHERE ch.manager_id = $1
                           AND ch.company_id = $3
                           AND ch.title_key = normalise_title($4)
                           /*
                             EVERY STATE, NOT JUST THE LIVE ONES.

                             This read state IN ('proposed','accepted'), which stops a second pass
                             stacking a duplicate proposal and does NOT stop one re-proposing an
                             employment a moderator has REJECTED. That is a moderator's decision
                             quietly undone, which is the reuse CLAUDE.md section 41 names: "a
                             contributor must not be offered an employment a moderator has already
                             refused".

                             Bounded in practice, because findPublishedAwaitingQualityReview takes
                             only managers with auto_reviewed_at IS NULL, so each is reviewed once.
                             Bounded is not prevented: that column can be cleared and a review can
                             be re-triggered, and the cost of relying on it is somebody's rejection
                             coming back.

                             'superseded' is in the list for the same reason one step along: the
                             employment was absorbed into another record, so proposing it again
                             would re-create what a merge had just resolved.
                           */
                           AND ch.state IN ('proposed','accepted','rejected','superseded')
                           /*
                             A DIFFERENT EVIDENCED PERIOD IS A DIFFERENT EMPLOYMENT.

                             This guard stops a second pass stacking duplicates and stops a
                             moderator's rejection being quietly re-proposed. Keyed on (manager,
                             employer, title) alone it ALSO made a RETURN to the same employer in
                             the same title unproposable: leaving and being hired back is a second,
                             distinct employment whose ratings are not the first one's, and nothing
                             could tell it from re-proposing the first.

                             With dates it can be told apart:

                               - no date on this proposal: block on any decided row, as before.
                                 Nothing distinguishes them and the safe answer is the old one;
                               - a date, against a row with the SAME start day: the same claim,
                                 blocked, so a rejection stays rejected;
                               - a date, against a row whose period is UNKNOWN: that row may be
                                 this very employment, so blocked;
                               - a date, against a row with a DIFFERENT known start day: a
                                 different employment, and proposable.
                           */
                           AND ($5::timestamptz IS NULL
                                OR NOT ch.period_known
                                OR ch.start_day IS NOT DISTINCT FROM ($5::timestamptz)::date))
                RETURNING id
                """)
            .execute(Tuple.of(managerId, company, companyId, title, start, end,
                              startPrecision, endPrecision))
            .map(rs -> {
                if (!rs.iterator().hasNext()) return false;
                System.out.println("proposed employment " + rs.iterator().next().getLong("id")
                                 + " for manager " + managerId + " from evidence " + evidenceId
                                 + ": \"" + title + "\", awaiting moderation");
                return true;
            });
    }

    /** Words that bind a date to the BEGINNING or END of an employment. */
    private static final List<String> EMPLOYMENT_DATE_CUES = List.of(
        "since", "joined", "joining", "from", "started", "starting", "began", "beginning",
        "appointed", "became", "promoted", "took up", "took over as", "effective", "as of",
        "until", "till", "left", "leaving", "departed", "stepped down", "steps down",
        "resigned", "retired", "through", "to");

    /** Words that mean the date is when something was SAID, not when the job changed. */
    private static final List<String> ANNOUNCEMENT_CUES = List.of(
        "published", "posted", "updated", "dated", "announced", "announcement", "statement",
        "press release", "reported", "wrote", "said on", "copyright", "last modified");

    /** Constructions that hand the date to somebody OTHER than the subject. */
    private static final List<String> OTHER_PERSON_CUES = List.of(
        "succeed", "replac", "took over from", "stepping into", "vacated by", "formerly held by",
        "who joined", "who left", "who had", "predecessor");

    /** How much of the sentence before the date is read looking for what governs it. */
    private static final int CUE_WINDOW_CHARS = 48;

    /**
     * The employment period a page actually states about THIS person, or null.
     *
     * <h2>The correction this embodies</h2>
     *
     * <p>An earlier version asked only whether the date STRING appeared in the quote, with a
     * fallback that accepted the bare year anywhere in it. That proves textual presence and
     * nothing else: a quote reading <em>"Published 4 March 2026. Lena Fiorentino is the new Depot
     * Director"</em> contains "2026", so a publication date passed as a start date. The test that
     * was supposed to catch it passed only because the quote happened to contain no year at all,
     * which is a weaker reason than the one it claimed.
     *
     * <p><b>A date is an employment date only when the sentence binds it to this person's
     * employment.</b> Five things are required, and any doubt leaves the dates unknown:
     *
     * <ol>
     *   <li>the quote is a substring of the passage RETRIEVED from the page;</li>
     *   <li>the quote names the subject, matched on the surname;</li>
     *   <li>the model classified the basis as {@code stated_employment_date}. An announcement or a
     *       publication date is discarded, so there is nothing to gain by mislabelling one;</li>
     *   <li>{@code start_text} is an exact substring of the quote, and the ISO value agrees with
     *       it to the stated precision. The model's normalised value cannot be checked against a
     *       page; the words it took it from can;</li>
     *   <li>the {@value #CUE_WINDOW_CHARS} characters of the quote before those words contain an
     *       employment cue ("since", "joined", "effective"), contain no announcement cue
     *       ("published", "announced"), and contain no construction handing the date to somebody
     *       else ("succeeding", "who joined").</li>
     * </ol>
     *
     * <p>The cue rules only ever REFUSE. They cannot admit a date the model did not supply with
     * its own words and its own classification, so the failure mode is an undated employment,
     * which is the honest record of a page that did not say.
     *
     * @return {@code {start, startPrecision, end?, endPrecision?, quote}}, or null
     */
    public static JsonObject evidencedPeriod(JsonObject claimed, String retrievedPassage,
                                             String subjectName) {
        if (claimed == null || retrievedPassage == null) return null;
        String quote = claimed.getString("quote");
        if (quote == null || quote.isBlank()) return null;
        if (!normalize(retrievedPassage).contains(normalize(quote))) return null;
        if (!quoteNamesSubject(quote, subjectName)) return null;

        JsonObject out = new JsonObject();
        String start = boundDate(claimed, quote, "start");
        if (start == null) return null;            // an end with no beginning is not a period
        out.put("start", start)
           .put("startPrecision", claimed.getString("start_precision", "day"))
           .put("quote", quote);

        String end = boundDate(claimed, quote, "end");
        if (end != null) {
            out.put("end", end).put("endPrecision", claimed.getString("end_precision", "day"));
        }
        return out;
    }

    /** Whether the sentence is about the person it is being used as evidence for. */
    private static boolean quoteNamesSubject(String quote, String subjectName) {
        if (subjectName == null || subjectName.isBlank()) return false;
        String haystack = normalize(quote);
        String[] parts = normalize(subjectName).split("\\s+");
        String surname = parts[parts.length - 1];
        // A one-letter surname would match almost anything; a real one is the strongest token.
        return surname.length() >= 2 && haystack.contains(surname);
    }

    /**
     * One end of the period, as an ISO day, only where the quote binds it to this employment.
     *
     * @param which {@code "start"} or {@code "end"}
     */
    private static String boundDate(JsonObject claimed, String quote, String which) {
        String iso   = claimed.getString(which);
        String text  = claimed.getString(which + "_text");
        String basis = claimed.getString(which + "_basis");
        String precision = claimed.getString(which + "_precision");
        if (iso == null || iso.isBlank() || text == null || text.isBlank()) return null;
        if (!"stated_employment_date".equals(basis)) return null;

        int at = quote.indexOf(text);
        if (at < 0) return null;                   // the words must be IN the sentence, verbatim

        if (!isoAgreesWithText(iso, text, precision)) return null;

        String before = normalize(quote.substring(Math.max(0, at - CUE_WINDOW_CHARS), at));
        if (containsAny(before, ANNOUNCEMENT_CUES)) return null;
        if (containsAny(before, OTHER_PERSON_CUES)) return null;
        if (!containsAny(before, EMPLOYMENT_DATE_CUES)) return null;

        return isoDayFor(iso, precision);
    }

    /**
     * Whether the normalised value is consistent with the words it was taken from.
     *
     * <p>Only the YEAR is checked against the text, because a page writes a month as a word and
     * the ISO value writes it as a number, and translating month names is a dictionary this does
     * not need: the year is what distinguishes one employment from another, and a wrong year is
     * the error that splits or merges jobs. The precision claim is checked for shape, so a
     * year-only page cannot yield a day.
     */
    private static boolean isoAgreesWithText(String iso, String text, String precision) {
        if (iso.length() < 4) return false;
        String year = iso.substring(0, 4);
        if (!year.matches("\\d{4}") || !text.contains(year)) return false;
        if ("year".equals(precision))  return iso.matches("\\d{4}(-\\d{2}(-\\d{2})?)?");
        if ("month".equals(precision)) return iso.matches("\\d{4}-\\d{2}(-\\d{2})?");
        if ("day".equals(precision))   return iso.matches("\\d{4}-\\d{2}-\\d{2}");
        return false;
    }

    /**
     * The ISO day a stored date uses, TRUNCATED to the precision the page actually gave.
     *
     * <p>A year-only finding becomes the first day of that year and is recorded as
     * {@code start_precision = 'year'}, so nothing downstream reads a day the source never
     * supplied. Truncating rather than trusting the model's extra digits matters: a model that
     * says "2019" and "2019-07-04" in the same breath has invented the day, and storing it would
     * make an invented day indistinguishable from a stated one.
     */
    private static String isoDayFor(String iso, String precision) {
        String year = iso.substring(0, 4);
        if ("year".equals(precision)) return year + "-01-01";
        if ("month".equals(precision)) return iso.substring(0, 7) + "-01";
        return iso;
    }

    private static boolean containsAny(String haystack, List<String> needles) {
        for (String n : needles) if (haystack.contains(n)) return true;
        return false;
    }

    /** An ISO day as midnight UTC, or null. */
    private static java.time.OffsetDateTime atStartOfDayUtc(String isoDay) {
        if (isoDay == null || isoDay.isBlank()) return null;
        try {
            return java.time.LocalDate.parse(isoDay).atStartOfDay()
                       .atOffset(java.time.ZoneOffset.UTC);
        } catch (java.time.format.DateTimeParseException malformed) {
            // evidencedPeriod only emits ISO days, so this is unreachable through that path. A
            // date nobody can parse is treated as a date nobody gave.
            return null;
        }
    }

    /** The claimed employment period inside a stored evidence blob, or null. */
    private static JsonObject periodIn(JsonObject evidenceBlob) {
        return evidenceBlob == null ? null : evidenceBlob.getJsonObject("employmentPeriod");
    }

    /** The first page a verdict's evidence blob names, or null. */
    private static String firstPageUrl(JsonObject evidenceBlob) {
        if (evidenceBlob == null) return null;
        io.vertx.core.json.JsonArray pages = evidenceBlob.getJsonArray("pages");
        if (pages == null) return null;
        for (Object o : pages) {
            String url = o instanceof JsonObject page ? page.getString("url")
                       : o instanceof String str ? str : null;
            if (url != null && !url.isBlank() && !AnthropicClient.isBlockedSource(url)) return url;
        }
        return null;
    }

    /** The passage verifier, wired after construction like the auto-review service. */
    public ManagerDiscoveryService withPassageVerifier(SourcePassageVerifier verifier) {
        this.verifier = verifier;
        return this;
    }

    private SourcePassageVerifier verifier;

    /**
     * Wires in the existing auto-review service, which is what judges a published profile.
     *
     * <p>Reused rather than rebuilt: it already holds the prompt, the gates, the lookalike query
     * and the audit table, and a second implementation of "judge this manager" would be a second
     * prompt version to keep in step.
     */
    public ManagerDiscoveryService withAutoReview(ManagerAutoReviewService service) {
        this.autoReview = service;
        return this;
    }

    private ManagerAutoReviewService autoReview;

    // ── maintenance ──────────────────────────────────────────────────────────

    /**
     * Finishes publications that were interrupted between the two steps.
     *
     * <p>A candidate that says {@code approved} while its manager is still {@code pending_approval}
     * is a publication that got halfway. {@code applyApproval} is the only thing that completes it,
     * and running it again on a row it already published is refused by the repository's own
     * {@code approve}, so this is safe to retry indefinitely.
     */
    public Future<Integer> healUnpublishedApprovals(int limit) {
        if (!DiscoveryFlags.maintenanceEnabled()) return Future.succeededFuture(0);
        /*
          THE KILL SWITCH IS RECHECKED HERE, not only where the decision was taken. An operator who
          turns publication off while a crashed worker's half-finished publication is on disk has
          said stop, and a recovery job that finished it anyway would be the one path the switch
          does not reach.
        */
        if (!DiscoveryFlags.automaticPublicationEnabled()) return Future.succeededFuture(0);

        return pool.preparedQuery("""
                SELECT c.id AS candidate_id, c.revision, c.state,
                       m.id AS manager_id, m.name, m.company,
                       lower(regexp_replace(trim(m.name),    '\s+', ' ', 'g')) AS n_name,
                       lower(regexp_replace(trim(coalesce(m.company, '')),
                                            '\s+', ' ', 'g'))                  AS n_company
                  FROM manager_candidates c
                  JOIN managers m ON m.id = c.manager_id
                 WHERE c.state = 'approved' AND m.approval_status = 'pending_approval'
                 ORDER BY c.updated_at
                 LIMIT $1
                """)
            .execute(Tuple.of(limit))
            .compose(rows -> {
                Future<Integer> chain = Future.succeededFuture(0);
                for (Row r : rows) {
                    chain = chain.compose(sofar -> healOne(r).map(done -> sofar + (done ? 1 : 0)));
                }
                return chain;
            });
    }

    /**
     * Finishes one interrupted publication, or refuses to.
     *
     * <p>"The manager is still pending after a crash" is one failure point out of several, and an
     * earlier version of this method handled only that one: it called {@code applyApproval} on
     * anything it found. Between the two commits an unbounded amount of time can pass, and three
     * things can have changed that must stop the publication rather than be driven over:
     *
     * <ul>
     *   <li><b>the identity became suppressed.</b> Somebody asked to be removed while the
     *       publication was half-done. Finishing it publishes a profile of a person who has asked
     *       not to exist here, which is the worst outcome this whole design is built to prevent. So
     *       the row is dismissed and the manager left pending for a person to delete;</li>
     *   <li><b>an admin locked or reopened the candidate.</b> A person has acted, and the pipeline
     *       does not override that even to tidy up after itself;</li>
     *   <li><b>the candidate is no longer approved at all</b> - unlocked, dismissed, split. The
     *       manager row is then an orphan for a person to resolve, not a profile to publish.</li>
     * </ul>
     *
     * <p>On duplicate side effects: {@code applyApproval} starts from
     * {@code managerRepo.approve}, which matches only a pending row, so a second run finds nothing
     * and fails rather than notifying twice or retiring a second stand-in. The notification itself
     * cannot fire for these rows in any case - a pipeline-created manager has no
     * {@code submitted_by} - but that is a property of the data rather than a guard, so the
     * single-shot approve is what the safety actually rests on.
     */
    private Future<Boolean> healOne(Row row) {
        long candidateId = row.getLong("candidate_id");
        long managerId   = row.getLong("manager_id");

        return suppressions.isSuppressed(row.getString("n_name"), row.getString("n_company"))
            .compose(suppressedExactly -> suppressedExactly
                ? Future.succeededFuture(true)
                : suppressedByVariant(row.getString("n_name"),
                                      lastToken(row.getString("n_name")),
                                      row.getString("n_company")))
            .compose(suppressed -> {
                if (suppressed) {
                    System.err.println("candidate " + candidateId + " was approved and its manager "
                        + managerId + " is still pending, but the identity has since been "
                        + "suppressed. NOT publishing; dismissing the candidate and leaving the "
                        + "pending row for a person to remove.");
                    return pool.withTransaction(conn ->
                        candidates.markDismissed(conn, candidateId, row.getInteger("revision"))
                            .compose(updated -> decisions.record(conn, candidateId,
                                    row.getInteger("revision"),
                                    CandidateDecisionRepository.ACTION_DISMISS,
                                    CandidateDecisionRepository.BY_ENGINE, null,
                                    PublicationPolicy.active().version(),
                                    "recovery refused to finish this publication: the identity was "
                                  + "suppressed between the candidate being marked approved and the "
                                  + "profile being published",
                                    List.of(), false, null))
                            .map(done -> false));
                }
                // Re-read under a lock, so an admin action between the query and now is seen.
                return pool.withTransaction(conn -> candidates.byIdForUpdate(conn, candidateId)
                    .map(fresh -> fresh != null
                        && CandidateState.APPROVED.wireName().equals(fresh.getString("state"))))
                    .compose(stillApproved -> {
                        if (!stillApproved) {
                            System.err.println("candidate " + candidateId + " is no longer approved, "
                                + "so its pending manager " + managerId + " is left for a person");
                            return Future.succeededFuture(false);
                        }
                        return adminService.applyApproval(managerId, null, null)
                            .map(published -> true)
                            .recover(failure -> {
                                System.err.println("recovery could not publish manager " + managerId
                                    + ": " + failure.getMessage());
                                return Future.succeededFuture(false);
                            });
                    });
            });
    }

    /** Deletes observation payloads past the retention window. */
    public Future<Integer> sweepObservationRetention() {
        if (!DiscoveryFlags.maintenanceEnabled()) return Future.succeededFuture(0);
        return observations.deleteExpired(DiscoveryFlags.observationRetentionDays(), 5000);
    }

    /** Expires candidates that never resolved. They publish nothing and merge nothing. */
    public Future<Integer> expireCandidates() {
        if (!DiscoveryFlags.maintenanceEnabled()) return Future.succeededFuture(0);
        return candidates.expireStale(1000);
    }

    /** Releases or settles reservations whose workers never came back. */
    public Future<int[]> recoverReservations() {
        if (!DiscoveryFlags.maintenanceEnabled()) {
            return Future.succeededFuture(new int[]{0, 0});
        }
        return budget.recoverStale(DiscoveryFlags.reservationRecoveryMinutes());
    }

    /**
     * The dual-write check, pairwise, and an alert rather than a log line.
     *
     * <p>The risk being guarded is the one worth being most afraid of in this change: today's bug is
     * noisy, and the new failure mode is <b>silence</b>. If the observation path breaks, the product
     * stops learning what people search for and nothing says so, because the symptom is an absence.
     *
     * @return the drift row, so a caller can alert on it
     */
    public Future<Row> reconcileDualWrite(int windowHours) {
        if (!DiscoveryFlags.dualWriteReconciliationEnabled()) {
            return Future.succeededFuture(null);
        }
        return observations.reconcileDualWrite(windowHours).map(row -> {
            long orphanObservations = row.getLong("observations_without_manager");
            long orphanManagers     = row.getLong("managers_without_observation");
            if (orphanObservations > 0 || orphanManagers > 0) {
                System.err.println("DUAL-WRITE DRIFT: " + orphanObservations
                    + " observations with no paired manager row and " + orphanManagers
                    + " manager rows with no paired observation in the last " + windowHours
                    + "h. The legacy write must not be removed while this is non-zero.");
            }
            return row;
        });
    }

    /**
     * Erases a person from the pipeline, and suppresses them so it cannot rebuild them.
     *
     * <p>One transaction, because half an erasure is worse than none: it leaves the data and loses
     * the record that removal was asked for. The suppression is written in the same breath for the
     * same reason - erasing without suppressing means the next search recreates them.
     *
     * @return how many rows were removed, as {@code [observations, candidates, evidence]}
     */
    public Future<int[]> eraseIdentity(String rawName, String rawCompany, String reason,
                                       UUID adminUserId, String note) {
        String nName = normalize(rawName);
        String nCompany = rawCompany == null || rawCompany.isBlank() ? null : normalize(rawCompany);
        if (nName.isEmpty()) {
            return Future.failedFuture(ServiceException.badRequest(
                "a removal needs a name: a blank one would erase everybody"));
        }
        return pool.withTransaction(conn ->
            suppressions.suppress(conn, nName, nCompany, reason, note, adminUserId)
                .compose(suppressionId -> observations.eraseByNormalizedName(conn, nName)
                    .compose(obs -> candidates.eraseByNormalizedName(conn, nName)
                        .compose(cands -> evidence.eraseByNormalizedName(conn, nName)
                            .map(evid -> new int[]{ obs, cands, evid })))));
    }

    // ── the admin surface ────────────────────────────────────────────────────

    /**
     * One of the three admin lists, and the distinction between them is most of the point.
     *
     * <p>Today's admin page shows one list of pending managers, every row of which reads as work,
     * when about 76 of 132 were keystrokes and 37 were duplicates. A queue that mixes "a person
     * must judge this" with "the system has not finished" cannot tell an operator how much work
     * they actually have.
     *
     * <ul>
     *   <li>{@code needs-you} - {@code needs_admin_review} and {@code admin_locked}. Work to do,
     *       and the number that should trend to single figures;</li>
     *   <li>{@code awaiting} - the pipeline is still on these. Inspectable, NOT a task;</li>
     *   <li>{@code resolved} - history.</li>
     * </ul>
     */
    public Future<JsonObject> adminQueue(String queue, int limit, int offset) {
        return adminQueue(queue, limit, offset, null);
    }

    /**
     * @param adminUserId the admin asking, so a candidate matched to a live profile can show that
     *     profile's ratings exactly as a submission shows its own. Null yields no ratings, which
     *     is the right answer for any caller that is not a signed-in admin.
     */
    public Future<JsonObject> adminQueue(String queue, int limit, int offset, UUID adminUserId) {
        Future<List<Row>> rows = switch (queue == null ? "needs-you" : queue) {
            case "awaiting" -> candidates.awaitingEvidence(limit, offset);
            case "resolved" -> candidates.resolved(limit, offset);
            default         -> candidates.needsAPerson(limit, offset);
        };
        return rows.compose(found -> {
            /*
              WHICH OF THESE IS ALREADY A MANAGER ROW, resolved in ONE set-based query for the
              whole page rather than per card.

              The admin queue is one list now, and a list cannot show the same person twice: a
              candidate that matches a pending manager IS that pending manager's provenance, not a
              second thing to decide about. Annotating here, where the page is already being
              assembled, keeps that decision on the server - the alternative was the browser
              matching names, which would have been a second, weaker copy of a rule that belongs
              in SQL.
            */
            List<Long> ids = new java.util.ArrayList<>();
            for (Row r : found) ids.add(r.getLong("id"));
            return Future.all(List.of(candidates.alreadyAManager(ids),
                                      candidates.observationsOfMany(ids)))
                .compose(both -> {
                java.util.Map<Long, Row> matches = both.resultAt(0);
                /*
                  THE SEARCHES, WITH THE PAGE. The queue draws each candidate's searches as
                  collapsed cards inside its own card, so they have to arrive with the list: a
                  request per card would be fifty round trips to render something nobody has
                  clicked.
                */
                java.util.Map<Long, io.vertx.core.json.JsonArray> searches =
                    new java.util.LinkedHashMap<>();
                for (Row m : (List<Row>) both.resultAt(1)) {
                    searches.computeIfAbsent(m.getLong("candidate_id"),
                                             k -> new io.vertx.core.json.JsonArray())
                            .add(observationJson(m));
                }
                /*
                  THE RATINGS HELD BY THE LIVE PROFILE THIS WAS MATCHED TO.

                  A candidate has no ratings of its own - nothing can have been rated against a
                  row that is not a manager - so the ratings that bear on the decision are the
                  ones the profile it duplicates already carries. One query for the page.
                */
                List<Long> liveIds = new java.util.ArrayList<>();
                for (Row r : found) {
                    Row match = matches.get(r.getLong("id"));
                    Long liveId = match == null ? null : match.getLong("live_manager_id");
                    if (liveId != null) liveIds.add(liveId);
                }
                Future<java.util.Map<Long, io.vertx.core.json.JsonArray>> ratings =
                    /*
                      adminService IS NULLABLE. This service is constructed without one wherever
                      the ratings projection is not needed, the integration harness included, and
                      a queue that throws rather than omitting a decoration is a queue that cannot
                      be drawn at all. Found by the test that asserts a live match: six others
                      passed because they had no live manager to fetch ratings for.
                    */
                    adminUserId == null || liveIds.isEmpty() || adminService == null
                        ? Future.succeededFuture(java.util.Map.of())
                        : adminService.ratingsForManagers(liveIds, adminUserId);
                /*
                  THE TRAJECTORY, WITH THE PAGE. Each card draws every role it knows about, so a
                  query per card would be a round trip per row of the queue to show something
                  nobody has clicked.
                */
                return ratings.compose(byManager -> roles.ofCandidates(ids).compose(roleRows -> {
                List<Long> roleIds = new java.util.ArrayList<>();
                for (Row role : roleRows) roleIds.add(role.getLong("id"));
                return roles.membershipsOfRoles(roleIds).compose(searchesByRole -> {
                java.util.Map<Long, io.vertx.core.json.JsonArray> byCandidate =
                    new java.util.LinkedHashMap<>();
                for (Row role : roleRows) {
                    /*
                      WHICH SEARCHES BEAR ON THIS ROLE. "There may be many searches for each
                      different role", so the card hangs them under the role rather than in one
                      flat list where nothing says which job each one was about.
                    */
                    JsonObject json = roleJson(role);
                    io.vertx.core.json.JsonArray mine = new io.vertx.core.json.JsonArray();
                    for (Long m : searchesByRole.getOrDefault(role.getLong("id"), List.of())) {
                        mine.add(m);
                    }
                    json.put("searchIds", mine);
                    byCandidate.computeIfAbsent(role.getLong("candidate_id"),
                                                k -> new io.vertx.core.json.JsonArray())
                               .add(json);
                }
                return candidates.countsByState().map(counts -> {
            io.vertx.core.json.JsonArray out = new io.vertx.core.json.JsonArray();
            for (Row r : found) {
                JsonObject summary = candidateSummary(r);
                Row match = matches.get(r.getLong("id"));
                summary.put("observations",
                            searches.getOrDefault(r.getLong("id"),
                                                  new io.vertx.core.json.JsonArray()));
                summary.put("roles",
                            byCandidate.getOrDefault(r.getLong("id"),
                                                     new io.vertx.core.json.JsonArray()));
                summary.put("matchedPendingManagerId",
                            match == null ? null : match.getLong("pending_manager_id"));
                summary.put("matchedLiveManagerId",
                            match == null ? null : match.getLong("live_manager_id"));
                /*
                  SAID THE SAME WAY THE SUBMISSIONS QUEUE SAYS IT, deliberately. "If the manager
                  also is already live we should CONTINUE to say that on the consolidated panel
                  the exact same way we do today - no change to that." So this is shaped as the
                  one-element duplicate list that queue's panel already renders, rather than as a
                  second vocabulary for the same fact.
                */
                JsonObject live = match == null ? null : match.getJsonObject("live_manager");
                if (live != null) {
                    summary.put("duplicateCandidates", new io.vertx.core.json.JsonArray().add(
                        new JsonObject()
                            .put("id", live.getLong("id"))
                            .put("name", live.getString("name"))
                            .put("title", live.getString("title"))
                            .put("company", live.getString("company"))
                            .put("slug", live.getString("slug"))
                            .put("city", live.getString("city"))
                            .put("state", live.getString("state"))
                            .put("country", live.getString("country"))
                            .put("reviewsCount", live.getInteger("reviews_count"))
                            .put("approvalStatus", live.getString("approval_status"))
                            /*
                              ZERO BY CONSTRUCTION. alreadyAManager matches on an EXACT normalised
                              name; the fuzzy question is a different one, asked by the duplicate
                              detector. Sending it keeps the panel's existing copy honest rather
                              than letting it print "undefined characters different".
                            */
                            .put("nameDistance", 0)));
                    summary.put("reviews", byManager.getOrDefault(live.getLong("id"),
                                                 new io.vertx.core.json.JsonArray()));
                }
                out.add(summary);
            }
            int needsYou = counts.getOrDefault(CandidateState.NEEDS_ADMIN_REVIEW.wireName(), 0)
                         + counts.getOrDefault(CandidateState.ADMIN_LOCKED.wireName(), 0);
            return new JsonObject()
                .put("queue", queue == null ? "needs-you" : queue)
                .put("candidates", out)
                .put("counts", new JsonObject((java.util.Map) counts))
                /*
                  THE ONE NUMBER WORTH PUTTING BESIDE THE QUEUE. The escalation rate is what the
                  whole project is for, and inferring it from the list's length is exactly the
                  mistake the three lists exist to stop.
                */
                .put("needsYouTotal", needsYou);
            });
            });
            }));
            });
        });
    }

    /**
     * One candidate in full: fields with provenance, what built it, what was found, every decision.
     *
     * <p>The evidence is the part an operator cannot get anywhere else, and it carries
     * {@code validates} per row rather than only the raw outcome. A row that reads
     * {@code supports} and does not validate - wrong claim key, excerpt that never names the
     * person, a host on the blocked list, an imported verdict with nothing retrieved behind it -
     * is exactly the row somebody would otherwise take as corroboration at a glance.
     */
    public Future<JsonObject> adminCandidate(long candidateId) {
        return candidates.byId(candidateId).compose(candidate -> {
            if (candidate == null) {
                return Future.failedFuture(ServiceException.notFound("Candidate not found"));
            }
            JsonObject candidateFields = CandidateDecisionEngine.fieldsOf(candidate);
            String nName    = normalize(valueOf(candidateFields, F_NAME));
            String nCompany = normalize(valueOf(candidateFields, F_COMPANY));
            String nTitle   = normalize(valueOf(candidateFields, F_TITLE));
            Future<List<Row>> evidenceRows = nName.isEmpty() || nCompany.isEmpty()
                ? Future.succeededFuture(List.of())
                : evidence.allFor(List.of(
                      CandidateEvidenceRepository.CLAIM_PERSON_AT_COMPANY + "|"
                          + personAtCompanyKey(nName, nCompany),
                      CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY + "|"
                          + titleAtCompanyKey(nName, nCompany, nTitle)));

            return Future.all(List.of(candidates.observationsOf(candidateId),
                                      decisions.historyOf(candidateId),
                                      evidenceRows,
                                      /* The trajectory, so an edit's response redraws it. */
                                      roles.ofCandidate(candidateId)))
                .map(composite -> {
                    List<Row> membership = composite.resultAt(0);
                    List<Row> history    = composite.resultAt(1);
                    List<Row> found      = composite.resultAt(2);
                    List<Row> roleRows   = composite.resultAt(3);

                    io.vertx.core.json.JsonArray trajectory = new io.vertx.core.json.JsonArray();
                    for (Row role : roleRows) trajectory.add(roleJson(role));

                    io.vertx.core.json.JsonArray observed = new io.vertx.core.json.JsonArray();
                    for (Row m : membership) {
                        /*
                          THE PAYLOAD IS NULL PAST SEVEN DAYS AND THE ROW IS STILL HERE. The card
                          can say how many observations built this, which fields each bore on and
                          when each arrived, and cannot say what any of them said. That is the
                          stated trade and the surface should show it rather than hide the gap.
                        */
                        observed.add(observationJson(m));
                    }

                    io.vertx.core.json.JsonArray decided = new io.vertx.core.json.JsonArray();
                    for (Row d : history) {
                        decided.add(new JsonObject()
                            .put("action", d.getString("action"))
                            .put("decidedBy", d.getString("decided_by"))
                            .put("admin", d.getString("admin_username"))
                            .put("policyVersion", d.getInteger("policy_version"))
                            .put("reason", d.getString("reason"))
                            .put("shadow", d.getBoolean("shadow"))
                            .put("atRevision", d.getInteger("candidate_revision"))
                            .put("decidedAt", String.valueOf(d.getValue("decided_at"))));
                    }

                    io.vertx.core.json.JsonArray evidenced = new io.vertx.core.json.JsonArray();
                    String subject = valueOf(candidateFields, F_NAME);
                    for (Row e : found) {
                        String kind = e.getString("claim_kind");
                        String key = CandidateEvidenceRepository.CLAIM_TITLE_AT_COMPANY.equals(kind)
                            ? titleAtCompanyKey(nName, nCompany, nTitle)
                            : personAtCompanyKey(nName, nCompany);
                        evidenced.add(new JsonObject()
                            .put("id", e.getLong("id"))
                            .put("claimKind", kind)
                            .put("outcome", e.getString("outcome"))
                            .put("url", e.getString("url"))
                            .put("excerpt", e.getString("excerpt"))
                            .put("source", e.getString("source"))
                            .put("model", e.getString("model"))
                            .put("retrievedAt", String.valueOf(e.getValue("retrieved_at")))
                            .put("passageVerified", e.getBoolean("passage_verified"))
                            .put("verification", e.getString("verification"))
                            /*
                              THE ONLY NUMBER ON THIS CARD THAT ANSWERS "may this publish". The
                              raw outcome does not: a 'supports' row about a different person
                              reads identically until the claim key is compared.
                            */
                            .put("validates", CandidateDecisionEngine.evidenceSupportsClaim(
                                e, kind, key, subject)));
                    }

                    return candidateSummary(candidate)
                        .put("observations", observed)
                        .put("evidence", evidenced)
                        .put("roles", trajectory)
                        .put("decisions", decided);
                });
        });
    }

    /**
     * Locks a candidate to an admin, which is the engine's terminal state.
     *
     * <p>No revision guard: a person pressing a button must win over a worker that started first.
     * Making the admin lose a race to the pipeline would be exactly backwards.
     */
    public Future<JsonObject> adminLock(long candidateId, UUID adminUserId, String note) {
        return pool.withTransaction(conn -> candidates.lock(conn, candidateId, adminUserId,
                                                            note == null ? "held" : note)
            .compose(locked -> {
                if (locked == null) {
                    return Future.failedFuture(ServiceException.notFound("Candidate not found"));
                }
                return decisions.recordAdmin(conn, candidateId, locked.getInteger("revision"),
                        CandidateDecisionRepository.ACTION_LOCK, adminUserId,
                        PublicationPolicy.active().version(),
                        note == null ? "locked by an admin" : note, null)
                    .map(done -> candidateSummary(locked));
            }));
    }

    /**
     * Unlocks, returning the candidate to {@code needs_admin_review} rather than to the pipeline's
     * own queue: unlocking hands it back, it does not declare it fine.
     */
    public Future<JsonObject> adminUnlock(long candidateId, UUID adminUserId) {
        return pool.withTransaction(conn -> candidates.unlock(conn, candidateId)
            .compose(unlocked -> {
                if (unlocked == null) {
                    return Future.failedFuture(ServiceException.badRequest(
                        "That candidate is not locked"));
                }
                return decisions.recordAdmin(conn, candidateId, unlocked.getInteger("revision"),
                        CandidateDecisionRepository.ACTION_UNLOCK, adminUserId,
                        PublicationPolicy.active().version(),
                        "unlocked by an admin and handed back for re-evaluation", null)
                    .map(done -> candidateSummary(unlocked));
            }));
    }


    // ── the administrative actions that resolve a case ───────────────────────

    /**
     * ONE DECISION PER CASE. The guard every closing action needs and only one of them had.
     *
     * <p>Reported from the admin page as "why do I need to approve a resolved manager?" The
     * Resolved list is history - {@code approved}, {@code resolved_against_existing},
     * {@code dismissed}, {@code expired}, {@code combined} - and the detail panel offered the
     * full row of decision buttons on every one of them. {@link #adminPublish} refused. Nothing
     * else did.
     *
     * <p>{@code adminDismiss} was the one that mattered: it reaches
     * {@code ManagerCandidateRepository#markDismissed}, which guards the revision and
     * {@code state <> 'admin_locked'} and nothing else, while telling the caller it refuses a
     * candidate that "is already closed". Pressing Dismiss on an approved candidate moved it to
     * {@code dismissed} with {@code manager_id} intact, so the audit said the candidate was
     * thrown away while the profile it created was live, and the row kept that manager's slot in
     * {@code manager_candidates_one_per_manager} so nothing could ever publish as them again.
     * Proven against the schema: the update returned
     * {@code dismissed | still_points_at_a_live_manager = t}.
     *
     * <p>{@code adminCombine} and {@code adminSplit} had the same hole and the same shape of
     * consequence: an approved candidate combined into another keeps {@code manager_id} while
     * its state says it was absorbed.
     *
     * <p>NOT applied to {@code adminUncombine} or {@code adminUnlock}, which exist precisely to
     * act on {@code combined} and {@code admin_locked}, and {@code admin_locked} is a handover
     * rather than an outcome - see {@link CandidateState#closed()}.
     *
     * @return a failed future when the candidate has already been decided, otherwise succeeded
     */
    /**
     * Loads a candidate and refuses if somebody has already finished with it.
     *
     * <p>Proven against the local database in a rolled-back transaction: dismissing an already
     * APPROVED candidate was accepted, the row became {@code dismissed}, and it kept the
     * {@code manager_id} of the live manager it had produced - so a published profile was left
     * owned by a row that says nobody wanted it, holding the single
     * {@code manager_candidates_one_per_manager} slot for that manager.
     *
     * <p>{@code admin_locked} is deliberately NOT closed. A lock is a handover to a person, not an
     * outcome, and the person it was handed to must be able to act.
     */
    private Future<Row> openCandidateOrRefuse(long candidateId) {
        return candidates.byId(candidateId).compose(candidate -> {
            if (candidate == null) {
                return Future.failedFuture(ServiceException.notFound("Candidate not found"));
            }
            return refuseIfClosed(candidate).map(ignored -> candidate);
        });
    }

    /**
     * Writes the accepted roles onto the published manager, in the same transaction.
     *
     * <p>This is the whole of "no surprises once I approve". Before it, publication called
     * {@code createPending} with one title and one company and wrote NO career history at all, so
     * everything the queue had shown about a second employment was discarded the instant anybody
     * pressed Publish. What the card shows is now what approval publishes.
     *
     * <h2>Accepted only</h2>
     *
     * <p>A {@code proposed} role is one nobody has looked at and a {@code removed} one is a role
     * an admin has rejected. Publishing either would be the surprise this exists to remove.
     *
     * <h2>An employer the platform does not hold REFUSES</h2>
     *
     * <p>Not skips. The platform has exactly one company-creation path - {@code
     * companyRepo.findOrCreate}, reached from the manager-creation flows - and inventing a
     * company here would be a second source of truth publishing a company nobody verified
     * (CLAUDE.md section 19). Skipping instead would silently drop the employment, which is the
     * defect {@code adminAssociate} already had and already answers this way. So the admin is
     * told which employer is missing, and because this runs inside the publication transaction,
     * nothing at all is written.
     */
    private Future<Void> writeAcceptedRoles(SqlConnection conn, long candidateId, long managerId) {
        return roles.acceptedOf(candidateId).compose(accepted -> {
            if (accepted.isEmpty()) return Future.succeededFuture();
            Future<Void> chain = Future.succeededFuture();
            for (Row role : accepted) {
                String company = role.getString("company");
                String stated  = role.getString("title");
                String title   = stated == null || stated.isBlank() ? TITLE_FALLBACK : stated;
                java.time.LocalDate start = role.getLocalDate("start_date");
                java.time.LocalDate end   = role.getLocalDate("end_date");
                /*
                  period_known is TRUE only when somebody actually established the period. The
                  dates carry date_source on the candidate's side - 'evidence' where research
                  found a page stating them, 'admin' where a person decided - and an undated
                  employment is the honest record of what is known, not a gap to fill in.
                */
                boolean periodKnown = start != null || end != null;
                chain = chain.compose(ignored -> conn.preparedQuery("""
                        WITH employer AS (
                          SELECT id FROM companies
                           WHERE lower(btrim(name)) = lower(btrim($2))
                           LIMIT 1
                        )
                        INSERT INTO career_history
                            (manager_id, company, company_id, title, start_date, end_date,
                             period_known, state, source)
                        SELECT $1, $2, employer.id, $3, $4, $5, $6, 'accepted', 'discovery'
                          FROM employer
                        RETURNING id
                        """)
                    .execute(Tuple.of(managerId, company, title,
                                      start == null ? null : start.atStartOfDay()
                                            .atOffset(java.time.ZoneOffset.UTC),
                                      end == null ? null : end.atStartOfDay()
                                            .atOffset(java.time.ZoneOffset.UTC),
                                      periodKnown))
                    .compose(rs -> rs.rowCount() == 0
                        ? Future.failedFuture(ServiceException.badRequest(
                            "This cannot be published yet: there is no company on the platform "
                          + "called \"" + company + "\", and one is not invented here. Add that "
                          + "employer first, or remove that role."))
                        : Future.succeededFuture()));
            }
            return chain;
        });
    }

    private static Future<Void> refuseIfClosed(Row candidate) {
        CandidateState state = CandidateState.fromWireName(candidate.getString("state"));
        if (state != null && state.closed()) {
            // Worded the same way adminPublish always worded it: the integration tests read
            // "already approved" out of this message, and an operator reads the state itself.
            return Future.failedFuture(ServiceException.badRequest(
                "That candidate is already " + candidate.getString("state")));
        }
        return Future.succeededFuture();
    }

    /**
     * An admin publishes a candidate, and the hard gates still apply.
     *
     * <p>What an admin overrides and what they do not is the whole of this method. They override
     * the POLICY: no corroboration is needed, no confidence threshold, no asserted-together rule,
     * because a person has looked at the evidence and decided. They do not override the GATES: a
     * suppressed identity, a figure on the high-profile list, an email address in the name. Those
     * are not judgements the product defers to an operator - the first is somebody who asked to be
     * removed, and no admin convenience outranks that.
     *
     * <p>The revision is supplied by the caller and checked, so two admins looking at the same
     * screen cannot both act on a row one of them has already changed.
     */
    public Future<JsonObject> adminPublish(long candidateId, int revision, UUID adminUserId,
                                           String note) {
        return candidates.byId(candidateId).compose(candidate -> {
            if (candidate == null) {
                return Future.failedFuture(ServiceException.notFound("Candidate not found"));
            }
            if (candidate.getInteger("revision") != revision) {
                return Future.failedFuture(ServiceException.conflict(
                    "That candidate has changed since you loaded it. Reload and look again."));
            }
            return refuseIfClosed(candidate)
              .compose(open -> assertGatesPass(candidate)).compose(ignored -> {
                CandidateDecisionEngine.Outcome outcome = new CandidateDecisionEngine.Outcome(
                    CandidateDecisionRepository.ACTION_PUBLISH,
                    "published by an admin" + (note == null || note.isBlank() ? "" : ": " + note),
                    CandidateState.APPROVED, null, List.of(), false);
                return publishAs(candidate, outcome, PublicationPolicy.active(), adminUserId)
                    .compose(done -> adminCandidate(candidateId));
            });
        });
    }

    /** An admin dismisses a candidate: it was nothing, or it is not something to publish. */
    /**
     * An admin corrects the consolidated view by hand.
     *
     * <p>Asked for plainly: "in the consolidated view I should still be able to edit the title,
     * company, first and last name and country just like I do today." Until now there was no way:
     * {@code correct} existed as a decision action but only {@link CandidateDecisionEngine} ever
     * produced one, so the one surface that shows a reconstructed person offered no way to fix a
     * reconstruction that was wrong.
     *
     * <h2>What it writes, and what it leaves alone</h2>
     *
     * <p>Only the fields named, and each one keeps its history: {@code previousValue} records what
     * it said, {@code source} becomes {@code admin}, and {@code because} says so in words, so the
     * provenance table on the card keeps meaning what it says. The searches are untouched - an
     * admin correcting the consolidated view is not a claim about what anybody typed, which is
     * exactly why editing the individual searches was never wanted.
     *
     * <p>{@code variants} is left as it was. It counts how many different values were SEEN, and an
     * admin choosing between them does not unsee the others.
     */
    public Future<JsonObject> adminCorrect(long candidateId, int revision, JsonObject edits,
                                           UUID adminUserId, String note) {
        if (edits == null || edits.isEmpty()) {
            return Future.failedFuture(ServiceException.badRequest("Nothing to change."));
        }
        return openCandidateOrRefuse(candidateId).compose(candidate -> {
            if (candidate.getInteger("revision") != revision) {
                return Future.failedFuture(ServiceException.conflict(
                    "That changed since you loaded it. Reload and look again."));
            }
            JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);
            List<String> changed = new java.util.ArrayList<>();

            for (String key : List.of(F_NAME, F_COMPANY, F_TITLE, F_COUNTRY, F_STATE)) {
                if (!edits.containsKey(key)) continue;
                String typed = edits.getString(key);
                String next = typed == null ? "" : typed.trim();
                if (next.length() > 200) {
                    return Future.failedFuture(ServiceException.badRequest(
                        "That " + key + " is too long."));
                }
                JsonObject field = fields.getJsonObject(key);
                String was = field == null ? null : field.getString("value");
                if (java.util.Objects.equals(was, next)) continue;

                JsonObject updated = field == null ? new JsonObject() : field.copy();
                updated.put("value", next)
                       .put("source", "admin")
                       .put("because", "corrected by an admin")
                       .put("previousValue", was);
                fields.put(key, updated);
                changed.add(key + ": \"" + (was == null ? "" : was) + "\" to \"" + next + "\"");
            }

            /*
              THE NAME IS THE ONE FIELD THAT CANNOT BE EMPTIED. Every other value on a candidate is
              allowed to be unknown - that is the ordinary state of a person reconstructed from a
              half-typed search - but a row with no name cannot be retrieved, cannot be matched
              against a manager, and cannot be published.
            */
            String name = valueOf(fields, F_NAME);
            if (name == null || name.isBlank()) {
                return Future.failedFuture(ServiceException.badRequest(
                    "A candidate needs a name."));
            }
            if (changed.isEmpty()) {
                return Future.succeededFuture(candidateSummary(candidate));
            }

            String reason = (note == null || note.isBlank()
                             ? "corrected by an admin" : note)
                          + " (" + String.join("; ", changed) + ")";
            return pool.withTransaction(conn ->
                candidates.update(conn, candidateId, revision, fields, null, null, null)
                    .compose(updated -> {
                        if (updated == null) {
                            return Future.failedFuture(ServiceException.conflict(
                                "That changed while you were editing it. Reload and look again."));
                        }
                        return decisions.recordAdmin(conn, candidateId, revision,
                                CandidateDecisionRepository.ACTION_CORRECT, adminUserId,
                                PublicationPolicy.active().version(), reason, null)
                            .map(done -> candidateSummary(updated));
                    }));
        });
    }

    /**
     * An admin edits one role of the trajectory: its period, or whether it is real.
     *
     * <p>Asked for in these words: "on the admin panel I would need a way to remove a role", and
     * "the admin should be able to add dates on the roles", because "search does not ever add
     * dates - so AI would need to surface whatever it can within its constraints. But if it
     * can't surface any dates, then a human has to make a call."
     *
     * <p>Removal is a STATE, not a delete. The next search naming that employer would recreate a
     * deleted row, so an admin's "that is not them" would quietly come undone; a kept row is a
     * decision the assembly can see.
     *
     * @param state  accepted, removed, or null to leave it alone
     * @param start  null with {@code end} null clears the period back to unknown
     */
    public Future<JsonObject> adminEditRole(long candidateId, long roleId, String state,
                                            java.time.LocalDate start, java.time.LocalDate end,
                                            UUID adminUserId, String note) {
        if (state != null
            && !CandidateRoleRepository.STATE_ACCEPTED.equals(state)
            && !CandidateRoleRepository.STATE_REMOVED.equals(state)
            && !CandidateRoleRepository.STATE_PROPOSED.equals(state)) {
            return Future.failedFuture(ServiceException.badRequest("Unknown role state."));
        }
        if (start != null && end != null && end.isBefore(start)) {
            return Future.failedFuture(ServiceException.badRequest(
                "That role would end before it started."));
        }
        return openCandidateOrRefuse(candidateId).compose(candidate ->
            roles.ofCandidate(candidateId).compose(existing -> {
                /*
                  THE ROLE MUST BELONG TO THIS CANDIDATE. Checked rather than trusted: the role id
                  comes off the page, and an id from another candidate's card would otherwise
                  edit somebody else's trajectory through a URL that looks right.
                */
                boolean mine = existing.stream().anyMatch(r -> r.getLong("id") == roleId);
                if (!mine) {
                    return Future.failedFuture(ServiceException.badRequest(
                        "That role does not belong to this candidate."));
                }
                String dateSource = start == null && end == null
                    ? CandidateRoleRepository.DATES_UNKNOWN
                    : CandidateRoleRepository.DATES_ADMIN;
                return pool.withTransaction(conn ->
                    roles.setPeriod(conn, roleId, start, end, dateSource)
                        .compose(after -> state == null
                            ? Future.succeededFuture(after)
                            : roles.setState(conn, roleId, state))
                        .compose(after -> decisions.recordAdmin(conn, candidateId,
                                candidate.getInteger("revision"),
                                CandidateDecisionRepository.ACTION_CORRECT, adminUserId,
                                PublicationPolicy.active().version(),
                                (note == null || note.isBlank()
                                    ? "role " + roleId + " edited by an admin" : note)
                                + (state == null ? "" : " (" + state + ")")
                                + (start == null && end == null
                                    ? "" : " [" + start + " to " + end + "]"), null)
                            .map(done -> after)))
                    .compose(after -> adminCandidate(candidateId));
            }));
    }

    /**
     * An admin says which role came before which.
     *
     * <p>"I would need a way to... edit which role came before the last." Nothing in a search says
     * what order somebody held their jobs in, and dates are frequently unknown, so the order is a
     * judgement and this is where it is recorded.
     */
    public Future<JsonObject> adminReorderRoles(long candidateId, List<Long> roleIds,
                                                UUID adminUserId) {
        if (roleIds == null || roleIds.isEmpty()) {
            return Future.failedFuture(ServiceException.badRequest("Name the roles, in order."));
        }
        return openCandidateOrRefuse(candidateId).compose(candidate ->
            roles.ofCandidate(candidateId).compose(existing -> {
                java.util.Set<Long> held = new java.util.HashSet<>();
                for (Row r : existing) held.add(r.getLong("id"));
                if (!held.containsAll(roleIds) || roleIds.size() != held.size()) {
                    /*
                      EVERY ROLE, EXACTLY ONCE. A partial list would leave the roles it omits
                      sharing positions with the ones it moved, and the resulting order would
                      depend on insertion id rather than on anybody's decision.
                    */
                    return Future.failedFuture(ServiceException.badRequest(
                        "Send every role of this candidate exactly once, in the wanted order."));
                }
                return pool.withTransaction(conn -> roles.reorder(conn, candidateId, roleIds)
                        .compose(moved -> decisions.recordAdmin(conn, candidateId,
                            candidate.getInteger("revision"),
                            CandidateDecisionRepository.ACTION_CORRECT, adminUserId,
                            PublicationPolicy.active().version(),
                            "roles reordered by an admin: " + roleIds, null)))
                    .compose(done -> adminCandidate(candidateId));
            }));
    }

    /** Without a category: no reason was chosen, and nothing in the audit trail claims one was. */
    public Future<JsonObject> adminDismiss(long candidateId, int revision, UUID adminUserId,
                                           String note) {
        return adminDismiss(candidateId, revision, adminUserId, note, null);
    }

    /**
     * The vocabulary a moderator picks from when rejecting a candidate.
     *
     * <p>The same four keys as {@code AdminService.MANAGER_REJECT_CATEGORIES} and
     * {@code REVIEW_DELETE_REASONS}, so one moderation screen cannot develop its own idea of why
     * something was taken down. Shared with the browser as MODERATION_REASON_KEYS.
     */
    public static final java.util.Set<String> REJECT_CATEGORIES =
        java.util.Set.of("junk", "duplicate", "correction", "other");

    /**
     * An admin rejects a candidate: it was nothing, or it is not something to publish.
     *
     * <p><b>Why no confidence debit, and why that is not an oversight.</b> Everywhere else a
     * moderator rejects a contribution, {@code junk} costs its author twenty points. Here there is
     * nobody to charge, for two separate reasons, and both are deliberate decisions taken
     * elsewhere in this product:
     *
     * <ul>
     *   <li>{@code manager_search_requests} stores NO searcher identity. V94 says so in the
     *       migration itself: without one, a notification cannot fire even in principle, which is
     *       the same reasoning that governs anonymous captures. A candidate is built from those
     *       rows and from nothing else, so there is no account attached to it to find.</li>
     *   <li>Even with an identity, {@code AdminService.rejectPendingManager} already refuses to
     *       charge for a search: "a ghost manager created by somebody's search on /find is not a
     *       submission: they typed a name into a search box. It is silent, no notification, so a
     *       score they cannot see, appeal, or even know exists must never move on it." A candidate
     *       is further from a submission than that ghost is, not closer.</li>
     * </ul>
     *
     * <p>So the category is RECORDED and acts on nothing. That is worth doing on its own: the
     * decision trail now says whether a rejection was junk, a duplicate or a correction, which is
     * the evidence anybody would need before deciding to attach identity and start charging for
     * it. Writing a penalty here first would be charging accounts for an act we have decided twice
     * over not to charge them for.
     *
     * @param category one of {@link #REJECT_CATEGORIES}, or null when a caller predates it
     */
    public Future<JsonObject> adminDismiss(long candidateId, int revision, UUID adminUserId,
                                           String note, String category) {
        String cleaned = category == null ? "" : category.trim().toLowerCase();
        /*
          Absent is allowed, wrong is not. The browser always sends one, so absent means a caller
          from before this parameter existed; a value that is not in the list is a bug or somebody
          probing, and accepting it quietly would put a word nobody chose into the audit trail.
        */
        if (!cleaned.isEmpty() && !REJECT_CATEGORIES.contains(cleaned)) {
            return Future.failedFuture(ServiceException.badRequest(
                "Unrecognised rejection category: junk, duplicate, correction or other"));
        }
        return openCandidateOrRefuse(candidateId).compose(unused ->
               pool.withTransaction(conn -> candidates.markDismissed(conn, candidateId, revision)
            .compose(dismissed -> {
                if (dismissed == null) {
                    return Future.failedFuture(ServiceException.conflict(
                        "That candidate has changed since you loaded it, or is already closed."));
                }
                /*
                  The category leads the recorded reason, because that is the part a later reader
                  can count. The note is whatever the admin typed and may be absent.
                */
                String trimmedNote = note == null || note.isBlank() ? null : note.trim();
                String recorded;
                if (!cleaned.isEmpty() && trimmedNote != null) recorded = "rejected as " + cleaned + ": " + trimmedNote;
                else if (!cleaned.isEmpty())                   recorded = "rejected as " + cleaned;
                else if (trimmedNote != null)                  recorded = trimmedNote;
                else                                           recorded = "rejected by an admin";

                return decisions.recordAdmin(conn, candidateId, revision,
                        CandidateDecisionRepository.ACTION_DISMISS, adminUserId,
                        PublicationPolicy.active().version(), recorded, null)
                    .map(done -> candidateSummary(dismissed));
            })));
    }

    /**
     * An admin says this candidate is an existing manager.
     *
     * <p>The manager must be one a contributor could reach: {@code approved} or {@code ghost}. A
     * candidate closed against a pending or rejected row would point the audit at something no
     * public surface serves, and an id in a request body is an assertion rather than a fact.
     */
    public Future<JsonObject> adminAssociate(long candidateId, int revision, long managerId,
                                             UUID adminUserId, String note) {
        return openCandidateOrRefuse(candidateId).compose(unused ->
               managers.findPubliclyVisibleId(managerId).compose(visible -> {
            if (!Boolean.TRUE.equals(visible)) {
                return Future.failedFuture(ServiceException.badRequest(
                    "That manager is not one a contributor can reach, so a candidate must not be "
                  + "closed against it."));
            }
            return pool.withTransaction(conn -> candidates.markResolvedAgainstExisting(
                    conn, candidateId, revision, managerId,
                    PublicationPolicy.active().version())
                .compose(updated -> {
                    if (updated == null) {
                        return Future.failedFuture(ServiceException.conflict(
                            "That candidate has changed since you loaded it."));
                    }
                    return reconcileEmploymentOnAssociation(conn, updated, managerId)
                        .compose(added -> decisions.recordAdmin(conn, candidateId, revision,
                            CandidateDecisionRepository.ACTION_ASSOCIATE, adminUserId,
                            PublicationPolicy.active().version(),
                            (note == null || note.isBlank()
                                ? "associated by an admin with manager " + managerId
                                : note + " (manager " + managerId + ")")
                          + (added ? ". The employment it describes was added to that person's "
                                   + "career history, leaving every earlier employment and its "
                                   + "ratings as they were"
                                   : ""), null))
                        .map(done -> candidateSummary(updated));
                }));
        }));
    }

    /**
     * ONE PERSON, TWO EMPLOYERS, AND BOTH OF THEM TRUE.
     *
     * <p>Searches arrive for the same human being at different employers: somebody is looked up at
     * Facebook, and later at McDonald's. Both employments can be correct, and the second is not a
     * correction of the first.
     *
     * <p>What happened before: candidates are grouped by name AND employer, so those are two
     * candidates. {@code considerAssociation} needs an EXACT name and company match, so the second
     * one matched nothing and - with every other precondition met - published a SECOND manager for
     * one person. When the identity resolver did run and called them the same person, duplicate
     * confidence went HIGH and the candidate was handed to an admin instead, which is safe and
     * stops there: {@code adminAssociate} marked the candidate resolved and <b>wrote no career
     * history at all</b>, so the second employment was simply lost.
     *
     * <p>So association now reconciles. The employment the candidate describes becomes a
     * {@code career_history} row on the person it was associated with, and:
     *
     * <ul>
     *   <li><b>nothing is superseded.</b> This only ever INSERTs. A newer employment does not
     *       overwrite or absorb an earlier one, because they are two jobs and not two versions of
     *       one;</li>
     *   <li><b>no rating moves.</b> No {@code role_claims} row and no {@code reviews} row is
     *       touched, so every existing opinion stays attributed to the employment it was about;</li>
     *   <li><b>no dates are invented.</b> Candidate research establishes an employer and a title,
     *       not a period, so the row is written with {@code period_known = FALSE} and ordering
     *       falls to whatever dates are genuinely known. A guessed date would reorder somebody's
     *       career;</li>
     *   <li><b>the evidence is preserved where it already lives.</b> The {@code candidate_evidence}
     *       rows are keyed by claim, {@code name@company}, so they remain findable for this
     *       employment independently of the career row, and the decision row records the link.</li>
     * </ul>
     *
     * <p>Idempotent on (manager, employer, title): associating twice, or associating a candidate
     * whose employment the person already has recorded, adds nothing.
     *
     * @return whether a row was added
     */
    private Future<Boolean> reconcileEmploymentOnAssociation(SqlConnection conn, Row candidate,
                                                             long managerId) {
        JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);
        String company = valueOf(fields, F_COMPANY);
        String title   = valueOf(fields, F_TITLE);
        if (company == null || company.isBlank() || title == null || title.isBlank()) {
            // Without both there is no employment to record, and inventing either is out.
            return Future.succeededFuture(false);
        }
        /*
          AN EMPLOYER THE PLATFORM DOES NOT HOLD REFUSES, RATHER THAN LOSING THE EMPLOYMENT.

          The INSERT below selects FROM employer, so when the name matches no companies row the
          CTE is empty, nothing is inserted, and this returned false. False is also what "already
          on the record" returns, so the caller could not tell the two apart: the association
          succeeded, reported nothing, and the employment the candidate described was gone.

          That is the same defect the admin merge had, and it gets the same answer. The platform
          has one company-creation path, companyRepo.findOrCreate, reached from the
          manager-creation flows; inventing a company here would be a second source of truth and
          would publish a company row nobody verified. So the admin is told which employer is
          missing and what to do, and - because this runs inside adminAssociate's transaction -
          nothing at all is changed.

          Matched on lower(trim(name)), which is companies_name_ci's own key and UNIQUE, so there
          is at most one candidate company and no ambiguity to resolve. No fuzzy matching.
        */
        return conn.preparedQuery("""
                SELECT c.id AS company_id,
                       /*
                         IS THERE ACTUALLY ANYTHING TO LOSE?

                         The live manager's OWN RECORD asserts an employment - managers.company
                         and managers.title - and that row is not going anywhere: association
                         retires no manager, unlike a merge. So when the candidate describes the
                         job the manager record already asserts, that employment is already on the
                         record and nothing is at risk. Refusing then would block an ordinary
                         association over an employment that was never in danger, which is what
                         adminAssociates does: same name, same employer, same title.

                         Compared on normalise_title and the same lower(trim()) key used
                         everywhere else, so a difference in spacing or case is not read as a
                         different job.
                       */
                       EXISTS (SELECT 1 FROM managers m
                                WHERE m.id = $3
                                  AND lower(btrim(coalesce(m.company,''))) = lower(btrim($1))
                                  AND normalise_title(m.title) = normalise_title($2))
                           AS already_on_the_record
                  FROM (SELECT 1) one
                  LEFT JOIN companies c ON lower(btrim(c.name)) = lower(btrim($1))
                """)
            .execute(Tuple.of(company, title, managerId))
            .compose(found -> {
                Row probe = found.iterator().next();
                Long employer = probe.getLong("company_id");
                if (employer == null) {
                    if (Boolean.TRUE.equals(probe.getBoolean("already_on_the_record"))) {
                        // Nothing to write and nothing lost: the manager record says it already.
                        return Future.succeededFuture(false);
                    }
                    return Future.failedFuture(ServiceException.badRequest(
                        "This association would lose an employment. The candidate records its "
                      + "employer as \"" + company + "\", and there is no company by that name on "
                      + "the platform, so that job cannot be written into the career history. Add "
                      + "\"" + company + "\" as a company first, then associate again. Nothing "
                      + "has been changed."));
                }
                long employerId = employer;
                return conn.preparedQuery("""
                        INSERT INTO career_history
                            (manager_id, company, company_id, title, period_known, state, source)
                        SELECT $1, $2, $4, $3, FALSE, 'accepted', 'research'
                         WHERE NOT EXISTS (
                                SELECT 1 FROM career_history ch
                                 WHERE ch.manager_id = $1
                                   AND ch.company_id = $4
                                   AND ch.title_key = normalise_title($3)
                                   AND ch.state IN ('proposed','accepted','rejected','superseded'))
                        RETURNING id
                        """)
                    .execute(Tuple.of(managerId, company, title, employerId))
                    .map(rs -> rs.iterator().hasNext());
            });
    }

    /**
     * Combines one candidate into another: the same person, arrived at twice.
     *
     * <p>The loser is KEPT and points at the survivor, which is the idiom {@code managers.merged_into}
     * already uses, and it is what makes {@link #adminUncombine} a pointer change rather than a
     * resurrection.
     */
    public Future<JsonObject> adminCombine(long loserId, int loserRevision, long survivorId,
                                           UUID adminUserId, String note) {
        if (loserId == survivorId) {
            return Future.failedFuture(ServiceException.badRequest(
                "A candidate cannot be combined into itself."));
        }
        return openCandidateOrRefuse(loserId).compose(unusedLoser ->
               candidates.byId(survivorId).compose(survivor -> {
            if (survivor == null) {
                return Future.failedFuture(ServiceException.notFound("Survivor not found"));
            }
            CandidateState survivorState = CandidateState.fromWireName(survivor.getString("state"));
            if (survivorState == CandidateState.COMBINED) {
                return Future.failedFuture(ServiceException.badRequest(
                    "That survivor has itself been combined into another candidate. Combining "
                  + "into it would build a chain nothing walks."));
            }
            return pool.withTransaction(conn ->
                candidates.combine(conn, loserId, loserRevision, survivorId)
                    .compose(combined -> {
                        if (combined == null) {
                            return Future.failedFuture(ServiceException.conflict(
                                "That candidate has changed since you loaded it."));
                        }
                        return decisions.recordAdmin(conn, loserId, loserRevision,
                                CandidateDecisionRepository.ACTION_COMBINE, adminUserId,
                                PublicationPolicy.active().version(),
                                (note == null || note.isBlank()
                                    ? "combined into candidate " + survivorId : note),
                                survivorId)
                            .compose(done -> candidates.recountDistinctSessions(conn, survivorId))
                            .map(counted -> candidateSummary(combined));
                    }));
        }));
    }

    /** Undoes a combine. The memberships went across, so they come back with it. */
    public Future<JsonObject> adminUncombine(long loserId, UUID adminUserId, String note) {
        return candidates.byId(loserId).compose(loser -> {
            if (loser == null) {
                return Future.failedFuture(ServiceException.notFound("Candidate not found"));
            }
            Long survivorId = loser.getLong("combined_into_candidate_id");
            if (survivorId == null) {
                return Future.failedFuture(ServiceException.badRequest(
                    "That candidate is not combined into anything."));
            }
            return pool.withTransaction(conn -> candidates.uncombine(conn, loserId)
                .compose(undone -> {
                    if (undone == null) {
                        return Future.failedFuture(ServiceException.badRequest(
                            "That candidate is not combined into anything."));
                    }
                    return decisions.recordAdmin(conn, loserId, undone.getInteger("revision"),
                            CandidateDecisionRepository.ACTION_UNDO, adminUserId,
                            PublicationPolicy.active().version(),
                            (note == null || note.isBlank()
                                ? "combine into candidate " + survivorId + " undone" : note),
                            null)
                        .compose(done -> candidates.recountDistinctSessions(conn, survivorId))
                        .map(counted -> candidateSummary(undone));
                }));
        });
    }

    /**
     * Splits named observations out of a candidate into a new one.
     *
     * <p>The original is LOCKED by the split, because splitting is an admin decision about who
     * these observations describe and the pipeline must not then re-fold them.
     *
     * <p>The honest limit, restated because the surface should show it rather than hide it: past
     * the seven-day payload window a split separates the candidate <b>going forward</b> and lets
     * new observations accumulate into whichever fits. The original searches cannot be
     * reconstructed and reassigned, because the strings are gone.
     */
    public Future<JsonObject> adminSplit(long candidateId, List<Long> membershipIds,
                                         UUID adminUserId, String note) {
        if (membershipIds == null || membershipIds.isEmpty()) {
            return Future.failedFuture(ServiceException.badRequest(
                "Name the observations to split out. A split that moves nothing is a lock."));
        }
        return openCandidateOrRefuse(candidateId).compose(candidate ->
               candidates.observationsOf(candidateId).compose(membership -> {
                java.util.Set<Long> held = new java.util.HashSet<>();
                for (Row m : membership) held.add(m.getLong("id"));
                for (Long wanted : membershipIds) {
                    if (!held.contains(wanted)) {
                        return Future.failedFuture(ServiceException.badRequest(
                            "Observation " + wanted + " does not belong to this candidate."));
                    }
                }
                if (membershipIds.size() >= held.size()) {
                    return Future.failedFuture(ServiceException.badRequest(
                        "That would move every observation and leave an empty candidate. Lock it "
                      + "or dismiss it instead."));
                }
                /*
                  THE NEW CANDIDATE STARTS FROM THE ORIGINAL'S FIELDS AND NO CONFIDENCES. Carrying
                  the confidences across would hand a brand-new candidate a resolver verdict about
                  a different set of observations, which is exactly the mistake the split exists to
                  correct.
                */
                return pool.withTransaction(conn -> candidates.split(conn, candidateId, adminUserId,
                        membershipIds, CandidateDecisionEngine.fieldsOf(candidate), null,
                        DiscoveryFlags.candidateExpiryDays())
                    .compose(created -> {
                        long newId = created.getLong("id");
                        return decisions.recordAdmin(conn, candidateId,
                                candidate.getInteger("revision"),
                                CandidateDecisionRepository.ACTION_SPLIT, adminUserId,
                                PublicationPolicy.active().version(),
                                (note == null || note.isBlank()
                                    ? membershipIds.size() + " observation(s) split into candidate "
                                      + newId
                                    : note), newId)
                            .compose(done -> candidates.recountDistinctSessions(conn, candidateId))
                            .compose(done -> candidates.recountDistinctSessions(conn, newId))
                            .map(done -> candidateSummary(created));
                    }));
            }));
    }

    /**
     * The hard gates, re-checked at the moment an admin acts.
     *
     * <p>Not when the queue was drawn. A suppression can arrive between somebody opening the page
     * and pressing the button, and the gate that matters is the one true when the write happens.
     */
    private Future<Void> assertGatesPass(Row candidate) {
        JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);
        String name    = valueOf(fields, F_NAME);
        String company = valueOf(fields, F_COMPANY);

        DiscoveryGate.Refusal onValues = DiscoveryGate.checkValues(name, valueOf(fields, F_TITLE));
        if (onValues != null) {
            return Future.failedFuture(ServiceException.badRequest(
                "This candidate cannot be published: " + onValues.detail()));
        }
        return DiscoveryGate.checkDatabase(pool, name, normalize(name),
                normalize(company).isEmpty() ? null : normalize(company), null)
            .compose(refusal -> refusal == null
                ? Future.succeededFuture()
                : Future.failedFuture(ServiceException.badRequest(
                    "This candidate cannot be published: " + refusal.detail())));
    }

    /**
     * Publication with a named decider, which is the only thing that differs between the engine's
     * publication and an admin's.
     *
     * <p>The transaction, the ordering, the stale-revision abandonment and the two-step recovery
     * are identical and are not restated: a second publication path is a second place for the
     * ordering to be got wrong.
     */
    private Future<Boolean> publishAs(Row candidate, CandidateDecisionEngine.Outcome outcome,
                                      PublicationPolicy policy, UUID adminUserId) {
        long id = candidate.getLong("id");
        int revision = candidate.getInteger("revision");
        JsonObject fields = CandidateDecisionEngine.fieldsOf(candidate);

        String name    = valueOf(fields, F_NAME);
        String company = valueOf(fields, F_COMPANY);
        String stated  = valueOf(fields, F_TITLE);
        String country = valueOf(fields, F_COUNTRY);
        String state   = valueOf(fields, F_STATE);

        /*
          THE TITLE FALLBACK, and why it is applied here rather than defaulted in SQL.

          CandidateDecisionEngine no longer blocks publication for want of a title: most ordinary
          people's job titles are not written down anywhere this product may read, and that was the
          commonest reason a genuine candidate sat in the queue for ever. TITLE_FALLBACK is true of
          every manager on the site by construction and is the least specific thing that can be
          said about one.

          managers.title is TEXT NOT NULL, so there is no option to leave it empty and let a
          renderer decide. It is therefore stored, and title_is_fallback (V133) is what keeps
          "Manager" the placeholder distinguishable from "Manager" the statement. A column default
          could not do this job: a default cannot know whether the value handed to it was stated or
          invented.
        */
        boolean titleIsFallback = stated == null || stated.isBlank();
        String title = titleIsFallback ? TITLE_FALLBACK : stated;

        return pool.withTransaction(conn ->
            managers.createPending(conn, name, company, title, "active", country, state,
                                   null, null, null, titleIsFallback)
                .compose(managerRow -> {
                    long managerId = managerRow.getLong("id");
                    return writeAcceptedRoles(conn, id, managerId)
                        .compose(written -> candidates.markApproved(conn, id, revision, managerId,
                                                                    policy.version()))
                        .compose(updated -> {
                            if (updated == null) {
                                return Future.failedFuture(new StaleDecision(id, revision));
                            }
                            return decisions.record(conn, id, revision, outcome.action(),
                                    adminUserId == null
                                        ? CandidateDecisionRepository.BY_ENGINE
                                        : CandidateDecisionRepository.BY_ADMIN,
                                    adminUserId, policy.version(),
                                    outcome.reason(), outcome.evidenceIds(), false, null)
                                .map(done -> managerId);
                        });
                }))
            /*
              adminService IS NULLABLE, and the career history is already written.

              This service is constructed without an AdminService wherever approval is not needed,
              the integration harness included, and the roles and the manager row are committed by
              the transaction above. Throwing here would lose a successful publication to a
              missing collaborator; leaving the manager pending is what every other failure of
              this step already does, and healUnpublishedApprovals finds it later.
            */
            .compose(managerId -> adminService == null
                ? Future.succeededFuture(false)
                : adminService.applyApproval(managerId, null, null)
                .map(published -> true)
                .recover(failure -> {
                    System.err.println("candidate " + id + " created manager " + managerId
                                     + " but applyApproval failed, so it is still pending: "
                                     + failure.getMessage());
                    return Future.succeededFuture(false);
                }))
            .recover(failure -> {
                if (failure instanceof StaleDecision) return Future.succeededFuture(false);
                return Future.failedFuture(failure);
            });
    }

    /**
     * One contributing search, as the admin surfaces show it.
     *
     * <p>Shared by the list and the detail deliberately: the queue draws these as cards under each
     * candidate and the detail panel draws the same cards, and two projections of one row drift
     * the moment somebody adds a field to only one of them.
     */
    private static JsonObject observationJson(Row m) {
        return new JsonObject()
            /*
              THE MEMBERSHIP ROW'S OWN ID. Its absence made Split unusable: the panel renders a
              checkbox per observation only when it has an id to send, so the list rendered none
              and the button could never leave its disabled state. Nothing failed; the control was
              simply dead.
            */
            .put("id", m.getLong("id"))
            .put("kind", m.getString("observed_kind"))
            .put("fieldsBorne", new io.vertx.core.json.JsonArray(
                java.util.Arrays.asList(m.getArrayOfStrings("fields_borne"))))
            .put("observedAt", String.valueOf(m.getValue("observed_at")))
            /*
              WHAT THE SEARCH ACTUALLY SAID, while it still exists.

              Asked for directly: a list of drop-downs of the searches that comprised the
              consolidated view, so somebody can "piece things together myself if need be".
              Without the payload a card could say that six searches touched the company field and
              never what any of them typed, which answers nothing.

              Null past seven days, and that is the stated trade rather than a fault:
              payloadExpired tells the surface which it is looking at. These are admin-only
              endpoints; the payload is the text a visitor typed into a public search box.
            */
            .put("payload", m.getJsonObject("payload"))
            .put("payloadExpired", m.getJsonObject("payload") == null);
    }

    /**
     * One role as the admin surfaces show it.
     *
     * <p>{@code dateSource} travels with the dates rather than being inferred from their
     * presence, because "nobody knows", "a person decided" and "a page said so" are three
     * different claims about the same two fields, and a trajectory that cannot tell them apart
     * invites an admin to trust a guess.
     */
    private static JsonObject roleJson(Row r) {
        return new JsonObject()
            .put("id", r.getLong("id"))
            .put("company", r.getString("company"))
            .put("title", r.getString("title"))
            .put("startDate", r.getLocalDate("start_date") == null
                              ? null : String.valueOf(r.getLocalDate("start_date")))
            .put("endDate", r.getLocalDate("end_date") == null
                            ? null : String.valueOf(r.getLocalDate("end_date")))
            .put("dateSource", r.getString("date_source"))
            .put("ordinal", r.getInteger("ordinal"))
            .put("state", r.getString("state"))
            .put("searchCount", r.getColumnIndex("search_count") >= 0
                                ? r.getInteger("search_count") : null);
    }

    /** The summary shape every admin list and the detail view share, so they cannot drift. */
    private static JsonObject candidateSummary(Row r) {
        JsonObject fields = CandidateDecisionEngine.fieldsOf(r);
        return new JsonObject()
            .put("id", r.getLong("id"))
            .put("revision", r.getInteger("revision"))
            .put("state", r.getString("state"))
            .put("fields", fields)
            .put("confidences", r.getJsonObject("confidences"))
            .put("distinctSessions", r.getInteger("distinct_sessions"))
            .put("existingManagerId", r.getLong("existing_manager_id"))
            .put("managerId", r.getLong("manager_id"))
            /*
              THE LINEAGE, because a combined or split candidate that cannot say what it came from
              or went into is a dead end on the admin card. Both are null for the ordinary case.
            */
            .put("combinedIntoCandidateId", r.getLong("combined_into_candidate_id"))
            .put("splitFromCandidateId", r.getLong("split_from_candidate_id"))
            .put("lockedBy", r.getUUID("locked_by_user_id") == null
                             ? null : String.valueOf(r.getUUID("locked_by_user_id")))
            .put("lockedAction", r.getString("locked_action"))
            .put("expiresAt", String.valueOf(r.getValue("expires_at")))
            .put("createdAt", String.valueOf(r.getValue("created_at")));
    }

    // ── metrics ──────────────────────────────────────────────────────────────

    /**
     * The numbers that answer "is this working", which are not the numbers that answer "is this
     * cheap".
     *
     * <p>Cost per call looked excellent on 2026-12-02 and hid the problem completely. Cost per
     * RESOLVED candidate is the number that would have shown it, and the escalation rate is the
     * number the whole project is for.
     */
    public Future<JsonObject> metrics(int days) {
        return Future.all(List.of(
                decisions.metrics(days),
                budget.integrityCounts(days),
                evidence.reuseStats(days),
                candidates.countsByState(),
                budget.todayAll()))
            .map(composite -> {
                Row decisionMetrics = composite.resultAt(0);
                Row budgetIntegrity = composite.resultAt(1);
                Row evidenceReuse   = composite.resultAt(2);
                java.util.Map<String, Integer> states = composite.resultAt(3);
                List<Row> caps = composite.resultAt(4);

                long resolved = decisionMetrics.getLong("published")
                              + decisionMetrics.getLong("associated")
                              + decisionMetrics.getLong("dismissed");
                long escalated = decisionMetrics.getLong("escalated");
                long decided = resolved + escalated + decisionMetrics.getLong("deferred");
                int spent = budgetIntegrity.getInteger("spent_cents");

                JsonObject capsJson = new JsonObject();
                for (Row c : caps) {
                    capsJson.put(c.getString("workstream"), new JsonObject()
                        .put("capCents", c.getInteger("cap_cents"))
                        .put("reservedCents", c.getInteger("reserved_cents"))
                        .put("settledCents", c.getInteger("settled_cents")));
                }

                return new JsonObject()
                    .put("windowDays", days)
                    .put("published",   decisionMetrics.getLong("published"))
                    .put("associated",  decisionMetrics.getLong("associated"))
                    .put("dismissed",   decisionMetrics.getLong("dismissed"))
                    .put("deferred",    decisionMetrics.getLong("deferred"))
                    .put("escalated",   escalated)
                    .put("shadowPublishes", decisionMetrics.getLong("shadow_publishes"))
                    .put("corrections", decisionMetrics.getLong("corrections"))
                    // THE NUMBER THE PROJECT IS FOR.
                    .put("escalationRate", decided == 0 ? 0.0 : (double) escalated / decided)
                    // THE NUMBER THAT WOULD HAVE SHOWN THE $30.
                    .put("centsPerResolvedCandidate", resolved == 0 ? null : spent / (double) resolved)
                    .put("spentCents", spent)
                    .put("reservationsSettledAtMaximum", budgetIntegrity.getLong("settled_at_max"))
                    .put("reservationsAbandoned", budgetIntegrity.getLong("abandoned"))
                    .put("evidenceRows", evidenceReuse.getLong("rows_total"))
                    .put("evidenceAbsences", evidenceReuse.getLong("absences"))
                    .put("evidenceImported", evidenceReuse.getLong("imported"))
                    .put("distinctClaims", evidenceReuse.getLong("distinct_claims"))
                    .put("candidatesByState", new JsonObject((java.util.Map) states))
                    .put("budgets", capsJson)
                    .put("policy", PublicationPolicy.active().wireName())
                    .put("policyVersion", PublicationPolicy.active().version());
            });
    }

    private static String valueOf(JsonObject fields, String field) {
        JsonObject f = fields.getJsonObject(field);
        return f == null ? null : f.getString("value");
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
