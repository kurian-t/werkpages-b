package org.werkpages.service;

/**
 * What constitutes sufficient grounds to publish a manager reconstructed from anonymous searches.
 *
 * <h2>This is policy, not a threshold</h2>
 *
 * <p>Three things are distinct and were collapsed into one in an early draft:
 *
 * <table>
 *   <tr><td>Plausibility</td><td>Does this read as a real person in a real job?</td>
 *       <td>A model can answer this well</td></tr>
 *   <tr><td>Corroboration</td><td>Does anything outside this system support it?</td>
 *       <td>A model can, subject to {@code BLOCKED_SOURCES}</td></tr>
 *   <tr><td>Eligibility</td><td>May this product publish it?</td>
 *       <td><b>Only the operator.</b> This is policy</td></tr>
 * </table>
 *
 * <p>Eligibility is not a function of corroboration. It is a function of who asserted the facts and
 * what standing that gives them, which is a decision this product already makes elsewhere: a
 * signed-in contributor's submission goes to admin review with no external corroboration required,
 * and the one-per-user ghost slot publishes on one user's search with none at all.
 *
 * <h2>Why the enum is read rather than embedded</h2>
 *
 * <p>Each decision records the {@code policy_version} in force, so changing the policy later does
 * not retroactively relabel why something was published, and an engine that reads a policy can be
 * tested against all four without being rebuilt.
 */
public enum PublicationPolicy {

    /**
     * Only candidates with independent external corroboration publish. Everything else escalates.
     *
     * <p>THE DEFAULT, and the first policy enabled, because its failure mode is a full queue rather
     * than a wrong profile. The cost is honest and was stated plainly: most ordinary managers appear
     * in no press release or leadership page, and {@code BLOCKED_SOURCES} excludes LinkedIn and
     * every B2B directory by their own terms, which are precisely the sources that could corroborate
     * an ordinary manager. So under this policy the queue keeps filling with genuine submissions,
     * and that is the accepted trade until the operator decides otherwise.
     */
    SOURCE_BACKED(1, "source_backed"),

    /**
     * Plausible, at an employer that resolves to a real {@code companies} row, plus the conditions
     * that bear on the person and on the assertion.
     *
     * <p>C on its own was recommended and then found insufficient, by a counterexample that is
     * decisive: <b>somebody can invent fifty managers at Microsoft and the employer check passes
     * every time.</b> A real company establishes that the company is real. It establishes nothing
     * whatever about the person.
     *
     * <p>So C+ adds the asserted-together requirement, high identity confidence, duplicate and
     * contradiction checks, the abuse gates and the suppression check. See
     * {@code CandidateDecisionEngine} for the enforced list.
     *
     * <p><b>C+ is plausibility-based publication and the name should not blur that.</b> A candidate
     * published under it asserts that an anonymous visitor claimed this person holds this job at
     * this real company, and that nothing contradicted it. That is weaker than a contributor's
     * signed submission and weaker still than a corroborated record.
     */
    C_PLUS(2, "c_plus"),

    /**
     * Plausibility alone, which is closest to how the existing ghost path already behaves.
     *
     * <p>Implemented because the specification states the options and implements whichever is
     * chosen rather than choosing. Not recommended and not default.
     */
    PLAUSIBILITY(3, "plausibility"),

    /**
     * Nothing publishes automatically. The engine still resolves, associates, defers and escalates.
     *
     * <p>Distinct from turning {@link DiscoveryFlags#automaticPublicationEnabled()} off, which stops
     * the engine acting at all: this keeps the pipeline working the queue down by every other means
     * while no publication decision is taken.
     */
    MANUAL_ONLY(4, "manual_only");

    /**
     * Repetition across sessions as grounds to publish was offered as option D and rejected.
     *
     * <p>It is gameable with fresh tokens: the episode token is per-tab, so somebody can clear
     * {@code sessionStorage} and resubmit a fabricated identity ten times. It is deliberately not
     * an enum constant, so there is no configuration value that selects it.
     */
    public static final String REJECTED_OPTION_D = "repetition";

    private final int version;
    private final String wireName;

    PublicationPolicy(int version, String wireName) {
        this.version = version;
        this.wireName = wireName;
    }

    /** Recorded on every decision, so a policy change does not rewrite history. */
    public int version() {
        return version;
    }

    public String wireName() {
        return wireName;
    }

    /**
     * The policy named in the environment, or {@link #SOURCE_BACKED}.
     *
     * <p>An unrecognised value falls back to the most conservative policy rather than failing to
     * boot. A typo in a publication policy must not publish more than was intended, and it must not
     * take the site down either.
     */
    public static PublicationPolicy active() {
        return fromWireName(DiscoveryFlags.publicationPolicyName());
    }

    public static PublicationPolicy fromWireName(String name) {
        if (name == null) return SOURCE_BACKED;
        String wanted = name.trim().toLowerCase();
        for (PublicationPolicy p : values()) {
            if (p.wireName.equals(wanted)) return p;
        }
        return SOURCE_BACKED;
    }

    /**
     * Whether C+ should be evaluated in shadow on this pass.
     *
     * <p>True when C+ is not the active policy and shadow evaluation is on, which is the shipping
     * configuration: the engine records what C+ would have published without publishing it.
     */
    public static boolean evaluateCPlusInShadow() {
        return active() != C_PLUS && DiscoveryFlags.shadowEvaluationEnabled();
    }
}
