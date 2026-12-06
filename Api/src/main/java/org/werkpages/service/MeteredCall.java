package org.werkpages.service;

import io.vertx.core.Future;

import org.werkpages.repository.AiBudgetRepository;

import java.util.function.Supplier;

/**
 * Reserve, dispatch, call, settle. The one path every metered call takes.
 *
 * <h2>Why this is a class and not four lines at each call site</h2>
 *
 * <p>The sequence is easy to get subtly wrong and the failure is silent and expensive. On
 * 2026-12-02 a job with no reservation at all produced 1,098 verdicts in five hours, roughly 950 of
 * them about rows that were already published, and nothing anywhere said so. Two call sites each
 * doing their own bookkeeping would drift, and the one that drifted would be whichever had no test
 * naming it.
 *
 * <h2>The order, and why each step is where it is</h2>
 *
 * <ol>
 *   <li><b>Reserve</b> a bounded worst case against today's cap, in one conditional UPDATE. No row
 *       returned means no call. An estimate could not do this: a call that runs over its estimate
 *       has already happened.</li>
 *   <li><b>Mark dispatched</b>, committed, immediately BEFORE the request leaves. This is the whole
 *       basis of recovery and it must not be batched with anything.</li>
 *   <li><b>Call.</b></li>
 *   <li><b>Settle at actual</b> on a readable answer, releasing the unused remainder. Settle at
 *       <b>maximum</b> when the outcome is unknown, because the request may have reached the
 *       provider and may be billable whether or not we read the reply.</li>
 * </ol>
 *
 * <p>The asymmetry in step 4 is deliberate. Releasing wrongly spends money that was not budgeted;
 * settling wrongly costs some throughput for a day. Only the second is recoverable.
 */
public final class MeteredCall {

    /**
     * What a metered call produced.
     *
     * @param value   the result, or null when no call was made
     * @param refusal null on success, otherwise why nothing was called
     */
    public record Result<T>(T value, String refusal) {
        public boolean called() { return refusal == null; }
    }

    /** The budget refused: the day's cap is spent. Not an error, and not worth retrying today. */
    public static final String REFUSED_BUDGET = "budget_exhausted";
    /**
     * An operator switched AI processing off. Not an error, and NOT a failure to record against
     * the work: the queue keeps its place and the same operation runs when the switch goes back on.
     */
    public static final String REFUSED_PAUSED = "ai_processing_paused";

    /**
     * The "AI processing" switch, consulted before any budget is reserved.
     *
     * <p>{@link AnthropicClient} is where a paused call is actually refused, because it is the only
     * place a provider request is sent. This second check exists so that a paused platform does not
     * spend its day reserving budget for calls that will not happen: a reservation taken and
     * released leaves rows in the ledger and, worse, the fingerprint index would hold the operation
     * briefly, which is the one thing that could make resuming look like duplicate work.
     *
     * <p>Static and settable because {@code run} is static and is called from several services.
     * Defaults to permitting everything, so an unwired unit test behaves as it always did.
     */
    private static volatile java.util.function.BooleanSupplier paidCallsAllowed = () -> true;

    public static void useProcessingSwitch(java.util.function.BooleanSupplier allowed) {
        if (allowed != null) paidCallsAllowed = allowed;
    }
    /** Another worker holds this exact operation. The fingerprint index said so. */
    public static final String REFUSED_DUPLICATE = AiBudgetRepository.REFUSED_DUPLICATE;

    private MeteredCall() {}

    /**
     * Pricing, in hundredths of a cent per thousand tokens, for the model the reviews use.
     *
     * <p>Deliberately a constant and deliberately generous. A reservation is a bounded MAXIMUM, so
     * an over-estimate costs throughput and an under-estimate costs money: the number here should
     * be at or above the real rate, and it should be updated when the rate changes rather than
     * discovered from a bill.
     *
     * <p>Measured against reality on 2026-12-02: 1,098 verdicts cost about $30, which is roughly
     * 2.7 cents each at about 1,800 input and 120 output tokens plus up to two searches. The
     * figures below reserve about 5 cents for the same shape, which is the intended margin.
     */
    private static final int INPUT_HUNDREDTHS_PER_1K  = 100;   // $0.01 per 1K
    private static final int OUTPUT_HUNDREDTHS_PER_1K = 500;   // $0.05 per 1K
    /** One server-side search, billed on top of the tokens. */
    private static final int SEARCH_HUNDREDTHS_EACH   = 100;   // $0.01 each

    /**
     * The bounded worst case for one call, in whole cents, rounded up.
     *
     * <p>Every term is capped by the request itself - {@code max_tokens} on the response,
     * {@code max_uses} on the tool - so the reservation cannot be exceeded by the call it reserves
     * for. That is what makes the cap hard rather than advisory.
     *
     * <p>Input tokens are the one term the request does not cap, so the caller passes the bound it
     * enforces by construction: at most 40 observations and 12 candidates per call, which is why
     * those limits exist at all.
     */
    public static int boundedCents(int maxInputTokens, int maxOutputTokens, int maxSearches) {
        long hundredths =
              (long) Math.ceil(maxInputTokens  / 1000.0 * INPUT_HUNDREDTHS_PER_1K)
            + (long) Math.ceil(maxOutputTokens / 1000.0 * OUTPUT_HUNDREDTHS_PER_1K)
            + (long) maxSearches * SEARCH_HUNDREDTHS_EACH;
        // Always at least one cent: a reservation of zero would make the cap meaningless, because
        // any number of free calls fits inside any budget.
        return (int) Math.max(1, Math.ceil(hundredths / 100.0));
    }

    /** What a completed call actually cost, for settlement. */
    public static int actualCents(int inputTokens, int outputTokens, int searches) {
        long hundredths =
              (long) Math.ceil(inputTokens  / 1000.0 * INPUT_HUNDREDTHS_PER_1K)
            + (long) Math.ceil(outputTokens / 1000.0 * OUTPUT_HUNDREDTHS_PER_1K)
            + (long) searches * SEARCH_HUNDREDTHS_EACH;
        return (int) Math.max(0, Math.ceil(hundredths / 100.0));
    }

    /**
     * How much a completed call cost, read off whatever the provider reported.
     *
     * <p>Null when the usage could not be read, which settles at the maximum rather than at zero.
     */
    public interface CostOf<T> {
        Integer cents(T result);
    }

    /**
     * Runs one metered call under the budget.
     *
     * @param budget        the ledger
     * @param workstream    which cap this spends from
     * @param capCents      today's cap for that workstream, written once per day
     * @param reservedCents the bounded worst case from {@link #boundedCents}
     * @param fingerprint   the fingerprint of THIS operation: the identity key or the research key,
     *                      never a combined one over candidate state and policy version
     * @param operation     {@code identity} or {@code research}
     * @param call          the call itself, invoked only after the reservation and the dispatch
     *                      mark are both committed
     * @param costOf        reads the actual cost out of the result, or null if it cannot
     */
    public static <T> Future<Result<T>> run(AiBudgetRepository budget, String workstream,
                                            int capCents, int reservedCents, String fingerprint,
                                            String operation, Supplier<Future<T>> call,
                                            CostOf<T> costOf) {
        /*
          PAUSED BEFORE ANYTHING IS RESERVED. No ledger row, no fingerprint held, no money
          accounted for: the work simply has not been attempted, which is what lets the switch
          going back on resume rather than retry.
        */
        if (!paidCallsAllowed.getAsBoolean()) {
            return Future.succeededFuture(new Result<T>(null, REFUSED_PAUSED));
        }
        return budget.reserve(workstream, capCents, reservedCents, fingerprint, operation)
            .compose(reservation -> {
                if (!reservation.granted()) {
                    return Future.succeededFuture(new Result<T>(null,
                        AiBudgetRepository.REFUSED_CAP.equals(reservation.refusal())
                            ? REFUSED_BUDGET : reservation.refusal()));
                }
                long reservationId = reservation.reservationId();

                /*
                  DISPATCHED IS COMMITTED BEFORE THE REQUEST LEAVES, and the call is chained off
                  the mark completing rather than started beside it. Starting the call first and
                  marking in parallel would leave a window where a request is in flight with no
                  record that it left - which is the exact ambiguity the dispatch state exists to
                  remove.
                */
                return budget.markDispatched(reservationId)
                    .compose(marked -> call.get())
                    .compose(result -> {
                        Integer cents = costOf == null ? null : costOf.cents(result);
                        Future<Void> settle = cents == null
                            ? budget.settleAtMaximum(reservationId,
                                "usage not readable from the response, so settled at the reserved "
                              + "maximum. Overcounting is the safe direction")
                            : budget.settleActual(reservationId, cents);
                        return settle.map(done -> new Result<>(result, null));
                    })
                    .recover(failure -> {
                        /*
                          THE CALL FAILED, AND WHAT THAT COSTS DEPENDS ON WHETHER IT ARRIVED.

                          A request already marked dispatched may have been processed and billed
                          whether or not the reply was read, so it settles at the maximum. The
                          exceptions are failures that ESTABLISH the request never reached the
                          provider - a refused connection, an unresolvable host - and those are
                          released, because releasing on an established non-delivery is not an
                          assumption.
                        */
                        boolean neverArrived = establishedNonDelivery(failure);
                        Future<?> resolution = neverArrived
                            ? budget.release(reservationId,
                                "established non-delivery: " + failure.getClass().getSimpleName()
                              + " - " + failure.getMessage())
                            : budget.settleAtMaximum(reservationId,
                                "dispatched and the outcome is unknown (" + failure.getMessage()
                              + "), so assumed billable");
                        return resolution.compose(done -> Future.<Result<T>>failedFuture(failure));
                    });
            });
    }

    /**
     * Whether a failure establishes that the request never reached the provider.
     *
     * <p>Conservative on purpose: anything not recognised here is treated as possibly delivered.
     * A timeout is NOT in this list, and that is the important case - a request that timed out is
     * the one most likely to have been processed and billed while the reply was lost.
     */
    private static boolean establishedNonDelivery(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException) return true;
            if (t instanceof java.net.ConnectException) return true;
            if (t == t.getCause()) break;
        }
        return false;
    }
}
