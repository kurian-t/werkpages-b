package org.werkpages.service;

/**
 * Every kill switch in the manager-discovery pipeline, in one place, with its default.
 *
 * <h2>ON BY DEFAULT, AND OFF ONLY AS A WAY BACK</h2>
 *
 * <p>Each flag reads {@code !"false".equalsIgnoreCase(getenv)}, so a deployment that sets nothing
 * gets the whole pipeline running. That is deliberate and it was asked for in exactly those words:
 * a finished feature shipped dark behind an unset variable is a feature nobody has, and the last
 * time this was done the operator spent an hour discovering that no AI verdicts appeared because a
 * flag they had been told to leave unset was doing its job.
 *
 * <p>So OFF exists to roll back, not to opt in. The one exception is
 * {@link #publicationPolicyName()}, which is a policy rather than a switch and is explained there.
 *
 * <h2>Why a flag per workstream rather than one for the pipeline</h2>
 *
 * <p>The failure that paid for this class: a single auto-review job walked the pending queue and
 * the four thousand already-published rows from the government-records import under one setting and
 * one budget, so the half of the spend that bought nothing was invisible. Separate switches mean the
 * expensive half can be stopped without stopping the useful half, and separate budgets mean its
 * cost is a number somebody can read.
 */
public final class DiscoveryFlags {

    private DiscoveryFlags() {}

    // ── the workstreams ──────────────────────────────────────────────────────

    /** Recording what visitors typed. Everything downstream is empty without it. */
    public static boolean observationCollectionEnabled() {
        return on("DISCOVERY_OBSERVATIONS_ENABLED");
    }

    /** Grouping a sitting's observations and reconstructing candidates from them. */
    public static boolean sessionAssemblyEnabled() {
        return on("DISCOVERY_SESSION_ASSEMBLY_ENABLED");
    }

    /** Pulling an arriving observation's candidate together with earlier sessions' candidates. */
    public static boolean crossSessionAccumulationEnabled() {
        return on("DISCOVERY_CROSS_SESSION_ENABLED");
    }

    /** Stage 5. Free, and the only resolution that runs when the metered stages are off. */
    public static boolean deterministicResolutionEnabled() {
        return on("DISCOVERY_DETERMINISTIC_RESOLUTION_ENABLED");
    }

    /** Stage 6. METERED. */
    public static boolean identityResolutionEnabled() {
        return on("DISCOVERY_IDENTITY_RESOLUTION_ENABLED");
    }

    /** Stage 7. METERED. Evidence reuse happens whether or not this is on. */
    public static boolean researchEnabled() {
        return on("DISCOVERY_RESEARCH_ENABLED");
    }

    /** Whether the engine may publish at all, as distinct from which policy it applies. */
    public static boolean automaticPublicationEnabled() {
        return on("DISCOVERY_AUTO_PUBLICATION_ENABLED");
    }

    /** Whether the engine may associate a candidate with a live manager, and apply corrections. */
    public static boolean automaticAssociationEnabled() {
        return on("DISCOVERY_AUTO_ASSOCIATION_ENABLED");
    }

    /** Re-evaluating candidates that were deferred or escalated when new information arrives. */
    public static boolean reEvaluationEnabled() {
        return on("DISCOVERY_REEVALUATION_ENABLED");
    }

    /** The existing 132-row pending queue. Its own workstream and its own budget. */
    public static boolean backlogProcessingEnabled() {
        return on("DISCOVERY_BACKLOG_ENABLED");
    }

    /**
     * Reviewing profiles that are ALREADY PUBLISHED.
     *
     * <p>On by default like the rest, and last in the priority order by construction rather than by
     * configuration: {@link #publishedQualityDailyCapCents()} defaults far below the others, because
     * an {@code approve} verdict on a live row cannot change anything and roughly 950 of the first
     * 1,098 purchased verdicts were exactly that.
     */
    public static boolean publishedQualityReviewEnabled() {
        return on("DISCOVERY_PUBLISHED_QUALITY_ENABLED");
    }

    /** Retention sweeps, candidate expiry and reservation recovery. */
    public static boolean maintenanceEnabled() {
        return on("DISCOVERY_MAINTENANCE_ENABLED");
    }

    /**
     * Whether a finding's page is actually fetched before it counts as support.
     *
     * <p>ON by default like the rest. Off, every positive finding is recorded {@code unverified}
     * with {@code not_attempted}, which means nothing publishes under {@code source_backed} and
     * nothing is corrected - the conservative direction, and the correct one: without a retrieved
     * passage there is no evidence, only an assertion about one.
     */
    public static boolean sourceFetchEnabled() {
        return on("DISCOVERY_SOURCE_FETCH_ENABLED");
    }

    /** The dual-write reconciliation alert during the transition. */
    public static boolean dualWriteReconciliationEnabled() {
        return on("DISCOVERY_RECONCILIATION_ENABLED");
    }

    /**
     * Whether the legacy pending-manager write still happens alongside the observation.
     *
     * <p>ON until a stated period at zero drift, proposed at 14 days. Turning it off is the phase-6
     * cutover and it is the one flag whose default must stay ON: removing the legacy write before
     * the observation path is proven would stop recording searches with no symptom at all, because
     * the symptom is an absence.
     */
    public static boolean legacyCaptureWriteEnabled() {
        return on("DISCOVERY_LEGACY_CAPTURE_WRITE_ENABLED");
    }

    // ── the publication policy, which is not a switch ────────────────────────

    /**
     * Which publication policy the engine applies, and the one setting that is NOT on by default.
     *
     * <p>{@code source_backed} is the default. C+ publishes a named stranger's employment on one
     * anonymous visitor's say-so with no human review, and whether that is acceptable is a product
     * and legal question that no default can answer. The specification settles the design and
     * explicitly leaves activation subject to the privacy and publication approval.
     *
     * <p>So the engine EVALUATES C+ from the first deployment and records what it would have done,
     * as {@code candidate_decisions.shadow = true}. Nothing is published under it until this is set
     * to {@code c_plus}. That evaluation costs nothing extra: it is deterministic code over findings
     * already paid for.
     *
     * <p>Shadow mode says what C+ would have published. It cannot say how often that would have been
     * wrong, which needs ground truth this system cannot produce. Enabling it is a judgement about
     * acceptable risk, not a number.
     */
    public static String publicationPolicyName() {
        String configured = System.getenv("DISCOVERY_PUBLICATION_POLICY");
        return (configured == null || configured.isBlank())
            ? PublicationPolicy.SOURCE_BACKED.wireName()
            : configured.trim().toLowerCase();
    }

    /** Whether C+ is evaluated in shadow when it is not the active policy. */
    public static boolean shadowEvaluationEnabled() {
        return on("DISCOVERY_SHADOW_EVALUATION_ENABLED");
    }

    // ── budgets, in cents per day per workstream ─────────────────────────────

    /**
     * Incoming candidates: the highest priority, because a search that just happened is the one
     * where a fast answer has any chance of being useful to the person who made it.
     */
    public static int newCandidatesDailyCapCents() {
        return cents("DISCOVERY_BUDGET_NEW_CANDIDATES_CENTS", 300);
    }

    /** The existing backlog: bounded, because it is a fixed amount of work and not a stream. */
    public static int pendingBacklogDailyCapCents() {
        return cents("DISCOVERY_BUDGET_BACKLOG_CENTS", 200);
    }

    /**
     * Published-profile quality review: deliberately an order of magnitude smaller.
     *
     * <p>Measured: ~3,000 unjudged published rows remain after the 2026-12-02 run, at roughly 2.7
     * cents a verdict. At 20 cents a day this workstream can never repeat that run, whatever its
     * flag says, which is the point of giving it a separate ledger.
     */
    public static int publishedQualityDailyCapCents() {
        return cents("DISCOVERY_BUDGET_PUBLISHED_QUALITY_CENTS", 20);
    }

    /** Claim research, shared by the three above and cached across all of them. */
    public static int researchDailyCapCents() {
        return cents("DISCOVERY_BUDGET_RESEARCH_CENTS", 200);
    }

    // ── bounds on one metered call ───────────────────────────────────────────

    /**
     * At most this many observations in one identity call.
     *
     * <p>A bounded reservation needs a bounded input: the reservation is a worst case computed from
     * the request's own limits, and an unbounded cluster makes the worst case unbounded too. A
     * larger session is split and processed in parts.
     */
    public static int maxObservationsPerCall() {
        return cents("DISCOVERY_MAX_OBSERVATIONS_PER_CALL", 40);
    }

    /** At most this many retrieved candidates in one identity call. Same reason. */
    public static int maxCandidatesPerCall() {
        return cents("DISCOVERY_MAX_CANDIDATES_PER_CALL", 12);
    }

    /**
     * How many PAID attempts one identity question gets before a person is asked.
     *
     * <p>Bounded because an unbounded retry of a question that keeps failing is a budget leak with
     * extra steps: each attempt is separately reserved and, if dispatched, separately charged.
     * Three is enough to ride out a provider blip and few enough that a systematically broken
     * question costs little before it surfaces.
     *
     * <p>On reaching it the candidate goes to {@code needs_admin_review} - the existing visible
     * state - rather than being retried quietly for ever or dropped quietly for ever.
     */
    public static int identityMaxAttempts() {
        return cents("DISCOVERY_IDENTITY_MAX_ATTEMPTS", 3);
    }

    // ── retention and lifecycle, in days ─────────────────────────────────────

    /** How long {@code search_observations.payload} is kept. A working buffer, not a search log. */
    public static int observationRetentionDays() {
        return cents("DISCOVERY_OBSERVATION_RETENTION_DAYS", 7);
    }

    /** How long an unresolved candidate accumulates before it expires, publishing nothing. */
    public static int candidateExpiryDays() {
        return cents("DISCOVERY_CANDIDATE_EXPIRY_DAYS", 90);
    }

    /** The session window: observations further apart than this are not one sitting. */
    public static int sessionWindowMinutes() {
        return cents("DISCOVERY_SESSION_WINDOW_MINUTES", 10);
    }

    /**
     * How long a dispatched reservation may stay unsettled before recovery acts on it.
     *
     * <p>Recovery does not decide by this timeout - it decides by {@code dispatched_at} - but it
     * needs to know when to look.
     */
    public static int reservationRecoveryMinutes() {
        return cents("DISCOVERY_RESERVATION_RECOVERY_MINUTES", 15);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * ON unless explicitly set to "false".
     *
     * <p>Not {@code "true".equals(...)}: that reading makes an unset variable mean off, which is the
     * shipping-dark behaviour this class exists to prevent. A typo therefore leaves a feature ON,
     * which is the safe direction for a switch whose purpose is rollback.
     */
    private static boolean on(String key) {
        String configured = System.getenv(key);
        return !"false".equalsIgnoreCase(configured == null ? null : configured.trim());
    }

    /** A positive integer from the environment, or the fallback. A typo cannot disable a cap. */
    private static int cents(String key, int fallback) {
        String configured = System.getenv(key);
        if (configured == null || configured.isBlank()) return fallback;
        try {
            int parsed = Integer.parseInt(configured.trim());
            return parsed >= 0 ? parsed : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
