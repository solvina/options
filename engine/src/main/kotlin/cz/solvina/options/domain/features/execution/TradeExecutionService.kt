package cz.solvina.options.domain.features.execution

import cz.solvina.options.domain.features.execution.audit.FillAuditService
import cz.solvina.options.domain.features.execution.audit.FillObservation
import cz.solvina.options.domain.features.execution.model.ExecutionOutcome
import cz.solvina.options.domain.features.execution.model.TradeExecutionRequest
import cz.solvina.options.domain.features.execution.model.TradeExecutionResult
import cz.solvina.options.domain.features.market.MarketTickPort
import cz.solvina.options.domain.features.market.SpreadCreditTick
import cz.solvina.options.domain.features.order.ExecMetrics
import cz.solvina.options.domain.features.order.LegQuotes
import cz.solvina.options.domain.features.order.OrderExecutionPort
import cz.solvina.options.domain.features.order.OrderReplacementUnverifiedException
import cz.solvina.options.domain.features.order.OrderStatus
import cz.solvina.options.domain.features.order.StrandedLongLegException
import cz.solvina.options.domain.features.order.ceilToOptionTick
import cz.solvina.options.domain.features.order.optionTickFor
import cz.solvina.options.domain.features.order.roundToOptionTick
import cz.solvina.options.domain.features.scanner.ScannerConfig
import cz.solvina.options.domain.features.scanner.StrategyParamsRegistry
import cz.solvina.options.domain.features.shadow.ShadowSpreadService
import cz.solvina.options.domain.features.spread.SpreadQueryFacade
import cz.solvina.options.domain.features.spread.model.Spread
import cz.solvina.options.domain.features.spread.model.SpreadStatus
import cz.solvina.options.domain.features.universe.UniversePort
import cz.solvina.options.domain.models.Money
import cz.solvina.options.domain.models.Symbol
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger {}
private val tradeLogger = KotlinLogging.logger("TRADES")

/** "450P/445P" (put spread) or "450C/455C" (call spread) — for log lines. */
private val TradeExecutionRequest.legsLabel: String
    get() = "${soldContract.strike}${soldContract.type.ibkrCode}/${boughtContract.strike}${boughtContract.type.ibkrCode}"

@Service
class TradeExecutionService(
    private val marketTickPort: MarketTickPort,
    private val orderExecutionPort: OrderExecutionPort,
    // Cross-strategy active-spread count for the shared cap (bull puts + bear calls).
    private val spreadQuery: SpreadQueryFacade,
    // Sector lookup for the per-sector open-spread cap.
    private val universePort: UniversePort,
    private val writerRegistry: SpreadEntryWriterRegistry,
    private val validator: PreTradeValidator,
    private val config: ScannerConfig,
    private val strategyParams: StrategyParamsRegistry,
    private val clock: Clock,
    private val scope: CoroutineScope,
    // Would-be spread tracking (paper can't fill near mid; see ShadowSpreadService). Optional so unit
    // tests need not supply it; recording never influences the execution result.
    private val shadowSpreads: ShadowSpreadService? = null,
    // Adverse-selection audit of each fill (observe-only; never influences the order).
    private val fillAudit: FillAuditService? = null,
) : TradeExecutionPort {
    private val inFlightSymbols = ConcurrentHashMap<Symbol, Unit>()
    private val cooldownUntil = ConcurrentHashMap<Symbol, Instant>()

    // Serialises the cap check + slot reservation so concurrent scans can't collectively
    // exceed maxOpenSpreads (C1). Held only for the count+reserve, never across order I/O.
    private val capMutex = Mutex()

    // -------------------------------------------------------------------------
    // Public API
    // -------------------------------------------------------------------------

    override suspend fun execute(request: TradeExecutionRequest): TradeExecutionResult {
        val result = executeOnce(request)
        shadowSpreads?.let { shadows ->
            runCatching { shadows.record(request, result.outcome) }
                .onFailure { e -> logger.warn { "[${request.underlyingSymbol}] shadow spread not recorded: ${e.message}" } }
        }
        return result
    }

    private suspend fun executeOnce(request: TradeExecutionRequest): TradeExecutionResult {
        if (!config.tradingEnabled) {
            logger.info {
                "[${request.underlyingSymbol}] DIAGNOSTIC: would enter " +
                    "${request.legsLabel} " +
                    "exp=${request.soldContract.expiry} " +
                    "credit≈\$${request.targetCredit} ivRank=${"%.1f".format(request.ivRankAtEntry)}%"
            }
            tradeLogger.info {
                "DIAGNOSTIC ${request.underlyingSymbol}  ${request.legsLabel}" +
                    "  exp=${request.soldContract.expiry}  credit=\$${request.targetCredit}  iv_rank=${"%.1f".format(
                        request.ivRankAtEntry,
                    )}%"
            }
            return TradeExecutionResult(ExecutionOutcome.DIAGNOSTIC_SKIPPED)
        }

        // Pre-trade checks
        val preCheck = validator.validate(request, inFlightSymbols.keys)
        if (preCheck != null) return TradeExecutionResult(preCheck)

        // Atomic cap check + slot reservation (C1). Count established positions (OPEN+CLOSING)
        // from the DB plus the live in-flight set — each in-flight entry will become a PENDING
        // row — and reserve the slot under a single mutex so two concurrent scans can't both
        // pass the gate and overshoot maxOpenSpreads. The mutex is released before any order I/O.
        val reservation =
            capMutex.withLock {
                if (inFlightSymbols.containsKey(request.underlyingSymbol)) {
                    ExecutionOutcome.EXPOSURE_REJECTED
                } else {
                    val active = spreadQuery.establishedSpreadCount() + inFlightSymbols.size
                    // Daily correlation throttle: fills, not attempts — one scan day must not be able
                    // to fill the whole book with a single macro bet (2026-07-06 opened 21 correlated
                    // tech bull puts into a vol spike). In-flight entries count as prospective fills.
                    val startOfDay = LocalDate.now(clock).atStartOfDay(clock.zone).toInstant()
                    val filledToday = spreadQuery.filledSpreadCountSince(startOfDay) + inFlightSymbols.size
                    // Per-sector diversification cap: count active spreads (established OPEN/CLOSING +
                    // in-flight) whose symbol shares this candidate's sector. One spread per symbol, so a
                    // symbol set count == a spread count. Unknown sector (null) → fail open, never capped.
                    val candidateSector = universePort.sectorOf(request.underlyingSymbol)
                    val sectorActive = if (candidateSector == null) 0 else sectorActiveCount(candidateSector)
                    if (active >= config.maxOpenSpreads) {
                        ExecutionOutcome.CAP_REACHED
                    } else if (filledToday >= config.maxNewEntriesPerDay) {
                        ExecutionOutcome.DAILY_LIMIT_REACHED
                    } else if (candidateSector != null && sectorActive >= config.maxOpenSpreadsPerSector) {
                        ExecutionOutcome.SECTOR_CAP_REACHED
                    } else {
                        inFlightSymbols[request.underlyingSymbol] = Unit
                        null
                    }
                }
            }
        if (reservation != null) {
            if (reservation == ExecutionOutcome.CAP_REACHED) {
                logger.info {
                    "[${request.underlyingSymbol}] CAP_REACHED — active spreads at maxOpenSpreads=${config.maxOpenSpreads}, skipping entry"
                }
                tradeLogger.info {
                    "REJECT ${request.underlyingSymbol}  ${request.legsLabel}  reason=CAP_REACHED"
                }
            }
            if (reservation == ExecutionOutcome.DAILY_LIMIT_REACHED) {
                logger.info {
                    "[${request.underlyingSymbol}] DAILY_LIMIT_REACHED — " +
                        "already filled maxNewEntriesPerDay=${config.maxNewEntriesPerDay} today, skipping entry"
                }
                tradeLogger.info {
                    "REJECT ${request.underlyingSymbol}  ${request.legsLabel}  reason=DAILY_LIMIT_REACHED"
                }
            }
            if (reservation == ExecutionOutcome.SECTOR_CAP_REACHED) {
                val sector = universePort.sectorOf(request.underlyingSymbol)
                logger.info {
                    "[${request.underlyingSymbol}] SECTOR_CAP_REACHED — sector '$sector' at " +
                        "maxOpenSpreadsPerSector=${config.maxOpenSpreadsPerSector}, skipping entry"
                }
                tradeLogger.info {
                    "REJECT ${request.underlyingSymbol}  ${request.legsLabel}  reason=SECTOR_CAP_REACHED  sector=$sector"
                }
            }
            return TradeExecutionResult(reservation)
        }

        return try {
            executeInternal(request)
        } finally {
            inFlightSymbols.remove(request.underlyingSymbol)
        }
    }

    /** Active spreads (established OPEN/CLOSING + in-flight) whose symbol belongs to [sector]. */
    private suspend fun sectorActiveCount(sector: String): Int {
        val established = spreadQuery.symbolsWithOpenOrClosingSpread().count { universePort.sectorOf(it) == sector }
        val inFlight = inFlightSymbols.keys.count { universePort.sectorOf(it) == sector }
        return established + inFlight
    }

    override fun isInFlight(symbol: Symbol): Boolean = inFlightSymbols.containsKey(symbol)

    override fun isCoolingDown(symbol: Symbol): Boolean = cooldownUntil[symbol]?.let { Instant.now(clock).isBefore(it) } ?: false

    override fun blockEntry(
        symbol: Symbol,
        duration: Duration,
    ) {
        val until = Instant.now(clock).plus(duration)
        cooldownUntil[symbol] = until
        logger.info { "[$symbol] Entry blocked until $until (stop-loss cooldown ${duration.toHours()}h)" }
    }

    // -------------------------------------------------------------------------
    // Execution loop
    // -------------------------------------------------------------------------

    private suspend fun executeInternal(request: TradeExecutionRequest): TradeExecutionResult {
        logger.info {
            "[${request.underlyingSymbol}] Execute: target=\$${request.targetCredit} " +
                "floor=\$${request.floorCredit} " +
                "soldBid/ask=\$${request.soldBid}/\$${request.soldAsk} " +
                "boughtBid/ask=\$${request.boughtBid}/\$${request.boughtAsk}"
        }
        // Strategy-specific persistence (build + status writes) behind the SpreadEntryWriter seam,
        // resolved by request.strategyId — the execution loop itself stays strategy-agnostic.
        val writer = writerRegistry.forStrategy(request.strategyId)
        // Persist PENDING before submitting — survives engine restarts so fill can be recovered
        var pendingSpread: Spread = writer.persistPending(request, request.targetCredit)

        // Fetch fresh quotes immediately before submission and recalculate net credit
        val (freshCredit, stalePriceResult, freshTick) = calculateFreshCredit(request)
        if (stalePriceResult != null) {
            logger.info { "[${request.underlyingSymbol}] ${stalePriceResult.message}" }
            writer.markStatus(pendingSpread, SpreadStatus.CLOSED_TIMEOUT, stalePriceResult.outcome.name.lowercase())
            return TradeExecutionResult(stalePriceResult.outcome)
        }

        // Fair value at submission — persisted with the fill so exit thresholds are computed off
        // it, and used to raise the ladder floor: never rest below entryMinFillPctOfMid × mid.
        // A fill at 50% of mid starts life at (or past) a credit-based stop — see LITE/NBIS.
        val entryMid =
            freshTick?.let {
                ((it.soldBid + it.soldAsk) / 2.0 - (it.boughtBid + it.boughtAsk) / 2.0)
                    .toBigDecimal()
                    .setScale(4, RoundingMode.HALF_UP)
            }
        val qualityFloor =
            entryMid
                ?.multiply(BigDecimal(config.entryMinFillPctOfMid))
                ?.roundToOptionTick()
        val effectiveRequest =
            if (qualityFloor != null && qualityFloor > request.floorCredit) {
                logger.info {
                    "[${request.underlyingSymbol}] Fill-quality floor \$$qualityFloor " +
                        "(${(config.entryMinFillPctOfMid * 100).toInt()}% of mid \$$entryMid) raises scanner floor \$${request.floorCredit}"
                }
                request.copy(floorCredit = qualityFloor)
            } else {
                request
            }

        // Forward fresh per-leg NBBO so leg-by-leg exchanges (EUREX) price each leg off its own book.
        // Atomic-combo (US) exchanges ignore this and price off netCredit.
        val legQuotes =
            freshTick?.let {
                LegQuotes(
                    soldBid = it.soldBid.toBigDecimal(),
                    soldAsk = it.soldAsk.toBigDecimal(),
                    boughtBid = it.boughtBid.toBigDecimal(),
                    boughtAsk = it.boughtAsk.toBigDecimal(),
                )
            }

        var currentOrderId =
            runCatching {
                orderExecutionPort.submitComboLimitOrder(
                    soldContract = request.soldContract,
                    boughtContract = request.boughtContract,
                    netCredit = Money(freshCredit),
                    qty = request.quantity,
                    legQuotes = legQuotes,
                )
            }.getOrElse { e ->
                if (e is StrandedLongLegException) {
                    // Leg-by-leg: protective LONG filled but SHORT did not (auto-unwind off). A bounded
                    // long-debit position is open — never a naked short. Record it as BROKEN_LONG_ONLY
                    // (retaining the long order id) so it is tracked and surfaced for manual handling,
                    // instead of being silently swallowed as a generic rejection.
                    logger.error(e) {
                        "[${request.underlyingSymbol}] STRANDED LONG (longOrderId=${e.longOrderId}) — protective " +
                            "long filled, short did not; recording BROKEN_LONG_ONLY for manual handling"
                    }
                    writer.markBrokenLongOnly(pendingSpread, e.longOrderId, "broken_long_only: ${e.message}")
                    tradeLogger.warn {
                        "BROKEN_LONG_ONLY ${request.underlyingSymbol}  " +
                            "${request.boughtContract.strike}${request.boughtContract.type.ibkrCode}" +
                            "  long_order=${e.longOrderId}  reason=${e.message}"
                    }
                    return TradeExecutionResult(ExecutionOutcome.BROKEN_LONG_ONLY, comboOrderId = e.longOrderId)
                }
                logger.error(e) { "[${request.underlyingSymbol}] Failed to submit order" }
                writer.markStatus(pendingSpread, SpreadStatus.CLOSED_REJECTED, "order_rejected: ${e.message}")
                return TradeExecutionResult(ExecutionOutcome.ORDER_REJECTED)
            }
        // Stamp the real orderId now that we have it
        pendingSpread = writer.stampOrderIds(pendingSpread, currentOrderId, freshCredit)
        var currentCredit = freshCredit
        var ticksSinceAdjust = 0
        // Fill-quality metrics for the EXEC journal line.
        val submittedAt = Instant.now(clock)
        // Last spot / short-leg delta the loop saw — the fill audit's "at fill" values.
        var lastSpot: Double? = null
        var lastSoldDelta: Double? = freshTick?.soldDelta
        var amends = 0
        // Ladder step sized so the timer walk from the start price reaches the floor in
        // entryLadderMinutes (then rests there if entryRestAtFloor). 0 -> one tick per step.
        val ladderStepSize: BigDecimal? =
            if (config.entryLadderMinutes > 0 && config.priceAdjustIntervalSeconds > 0) {
                val steps = (config.entryLadderMinutes * 60 / config.priceAdjustIntervalSeconds).coerceAtLeast(1)
                freshCredit
                    .subtract(effectiveRequest.floorCredit)
                    .max(BigDecimal.ZERO)
                    .divide(BigDecimal(steps), 4, RoundingMode.UP)
            } else {
                null
            }
        // Set once a reprice hits an unverifiable cancel: further laddering is suppressed and the
        // current order is ridden to fill/timeout (see ladderStep).
        var ladderFrozen = false
        var outcome = ExecutionOutcome.TIMED_OUT
        // Broker-reported rejection reason (IBKR code + message), captured on ORDER_REJECTED so it
        // reaches the human-readable execution log and TRADES record instead of only the raw wrapper log.
        var rejectReason: String? = null

        logger.info {
            "[${request.underlyingSymbol}] Combo order submitted: " +
                "orderId=$currentOrderId credit=\$$currentCredit"
        }

        // Event channel — merges all event sources
        val eventChannel = Channel<ExecutionEvent>(Channel.UNLIMITED)

        val underlyingJob: Job =
            scope.launch {
                marketTickPort
                    .streamUnderlyingPrice(request.underlyingSymbol)
                    .catch { e -> logger.warn(e) { "[${request.underlyingSymbol}] Underlying stream error" } }
                    .collect { price -> eventChannel.trySend(ExecutionEvent.Underlying(price)) }
            }

        val creditJob: Job =
            scope.launch {
                marketTickPort
                    .streamSpreadCredit(request.soldContract, request.boughtContract)
                    .catch { e -> logger.warn(e) { "[${request.underlyingSymbol}] Credit stream error" } }
                    .collect { tick -> eventChannel.trySend(ExecutionEvent.Credit(tick)) }
            }

        val fillJobs = ArrayDeque<Job>()

        fun launchFillWatcher(orderId: Int) {
            fillJobs.addLast(
                scope.launch {
                    try {
                        val status = orderExecutionPort.awaitFill(orderId)
                        eventChannel.trySend(ExecutionEvent.Fill(status, orderId))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Exceptional completion (broker error tied to this id, disconnect flush) is
                        // NOT a terminal order state — the order may well still be working. Emit no
                        // event: the entry loop's floor/timeout path cancels-and-checks-fill and is
                        // the authoritative resolver. Crashing here instead orphaned the watch while
                        // the ladder kept amending a healthy order (WDC 5510, 2026-07-09).
                        logger.warn(e) {
                            "[${request.underlyingSymbol}] Fill watcher for order $orderId hit a broker error — " +
                                "riding the order to floor/timeout resolution"
                        }
                    }
                },
            )
        }

        // One ladder step, shared by the Credit and Timer handlers. Returns false when the credit
        // floor was reached (caller breaks out with FLOOR_REACHED). When the ladder discovers the
        // current order filled instead of cancelling, it returns the SAME order id with the credit
        // unchanged — lifecycle tracking remains on the same broker order id.
        suspend fun ladderStep(): Boolean {
            // Once a reprice hit an unverifiable cancel we stop laddering entirely and ride the
            // current working order to its authoritative broker-update resolution or the timeout's
            // cancel-and-await. Re-attempting would just re-hit the same uncertainty.
            if (ladderFrozen) return true
            val stepped =
                try {
                    ladder(effectiveRequest, currentOrderId, currentCredit, ladderStepSize)
                } catch (e: OrderReplacementUnverifiedException) {
                    // The old order could not be confirmed gone, so no replacement was submitted
                    // (double-fill is prevented). Freezing here — instead of letting this escape and
                    // crash the coroutine — is what keeps the spread from being stranded in PENDING
                    // with a live order that later fills as an orphan.
                    logger.warn(e) {
                        "[${request.underlyingSymbol}] Ladder frozen on order $currentOrderId — prior cancel " +
                            "unverifiable; letting fill/timeout resolve instead of crashing the entry"
                    }
                    ladderFrozen = true
                    return true
                } ?: return false
            if (stepped.first.compareTo(currentCredit) != 0) amends++
            currentCredit = stepped.first
            if (stepped.second != currentOrderId) {
                currentOrderId = stepped.second
                launchFillWatcher(currentOrderId)
            }
            return true
        }

        // Time-based ladder: fires every priceAdjustIntervalSeconds regardless of market data stream health.
        // This ensures the order chases toward the bid even when EUREX options data is not subscribed.
        val timerJob: Job =
            scope.launch {
                while (true) {
                    delay(config.priceAdjustIntervalSeconds * 1_000L)
                    eventChannel.trySend(ExecutionEvent.Timer)
                }
            }

        launchFillWatcher(currentOrderId)

        try {
            withTimeout(config.executionTimeoutMinutes * 60_000L) {
                for (event in eventChannel) {
                    when (event) {
                        is ExecutionEvent.Fill -> {
                            if (event.orderId != currentOrderId) {
                                if (event.status == OrderStatus.FILLED) {
                                    // A previously laddered/replaced order actually filled before we
                                    // moved on. Honor it instead of discarding — otherwise a real
                                    // position goes untracked (E4). Credit is recorded at the current
                                    // ladder step (conservative: the older order's credit was >= this).
                                    // The newer replacement order (currentOrderId) is still working at
                                    // IBKR — cancel it now, or it can fill independently later and
                                    // double the position.
                                    logger.warn {
                                        "[${request.underlyingSymbol}] Stale order ${event.orderId} reports FILLED " +
                                            "(current=$currentOrderId) — honoring it as the fill and cancelling the replacement"
                                    }
                                    runCatching { orderExecutionPort.cancelAndAwait(currentOrderId) }
                                        .onSuccess { cancelStatus ->
                                            if (cancelStatus == OrderStatus.FILLED) {
                                                // Worst case: BOTH orders filled. Only the stale one is
                                                // recorded below — the replacement fill is a real extra
                                                // position the orphan reconciliation must surface.
                                                logger.error {
                                                    "[${request.underlyingSymbol}] Replacement order $currentOrderId ALSO " +
                                                        "filled during cancellation — DOUBLE FILL: only the stale order " +
                                                        "${event.orderId} is tracked; flatten the extra position manually"
                                                }
                                            }
                                        }.onFailure { ex ->
                                            logger.warn(ex) {
                                                "[${request.underlyingSymbol}] Failed to cancel replacement order " +
                                                    "$currentOrderId after honoring stale fill ${event.orderId}"
                                            }
                                        }
                                    currentOrderId = event.orderId
                                    outcome = ExecutionOutcome.FILLED
                                    break
                                }
                                // Non-fill terminal state on a replaced order — safe to ignore.
                                logger.debug {
                                    "[${request.underlyingSymbol}] Ignoring stale ${event.status} " +
                                        "for orderId=${event.orderId} (current=$currentOrderId)"
                                }
                                continue
                            }
                            when (event.status) {
                                OrderStatus.FILLED -> {
                                    outcome = ExecutionOutcome.FILLED
                                    break
                                }
                                OrderStatus.CANCELLED,
                                OrderStatus.REJECTED,
                                OrderStatus.INACTIVE,
                                OrderStatus.API_CANCELLED,
                                -> {
                                    if (orderExecutionPort.wasSelfCancelled(currentOrderId)) {
                                        // Our OWN reprice/abort cancel finally landed on the order we
                                        // were riding (e.g. a frozen ladder after an unverifiable
                                        // replacement cancel). It is not a broker rejection — the entry
                                        // simply didn't fill. Record it as a timeout, not ORDER_REJECTED
                                        // (which would mislabel the spread CLOSED_REJECTED and imply a
                                        // broker fault that isn't there).
                                        logger.info {
                                            "[${request.underlyingSymbol}] Order $currentOrderId cancelled by our own " +
                                                "reprice/abort — no fill, recording as timeout (not a broker rejection)"
                                        }
                                        outcome = ExecutionOutcome.TIMED_OUT
                                        break
                                    }
                                    rejectReason = orderExecutionPort.consumeRejectReason(currentOrderId)
                                    logger.info {
                                        "[${request.underlyingSymbol}] ORDER_REJECTED — " +
                                            "orderId=$currentOrderId rejected/cancelled by broker" +
                                            (rejectReason?.let { ": $it" } ?: "")
                                    }
                                    outcome = ExecutionOutcome.ORDER_REJECTED
                                    break
                                }
                                OrderStatus.PENDING -> continue
                            }
                        }

                        is ExecutionEvent.Underlying -> {
                            lastSpot = event.price
                            val entryPrice = request.underlyingPriceAtEntry.toDouble()
                            val drift = abs(event.price - entryPrice) / entryPrice
                            val driftThreshold = strategyParams.forStrategy(request.strategyId).driftProtectionPct
                            if (drift > driftThreshold) {
                                logger.info {
                                    "[${request.underlyingSymbol}] DRIFT_ABORTED — " +
                                        "drift=${"%.2f".format(drift * 100)}% > threshold=${driftThreshold * 100}%"
                                }
                                val cancelStatus = orderExecutionPort.cancelAndAwait(currentOrderId)
                                // The fill can race the abort's cancel — a filled order is a real
                                // position and must be recorded as such, not as a drift abort.
                                outcome =
                                    if (cancelStatus == OrderStatus.FILLED) {
                                        ExecutionOutcome.FILLED
                                    } else {
                                        ExecutionOutcome.DRIFT_ABORTED
                                    }
                                break
                            }
                        }

                        is ExecutionEvent.Credit -> {
                            event.tick.soldDelta?.let { lastSoldDelta = it }
                            if (config.ticksBeforePriceAdjust <= 0) continue
                            ticksSinceAdjust++
                            if (ticksSinceAdjust >= config.ticksBeforePriceAdjust) {
                                ticksSinceAdjust = 0
                                if (!ladderStep()) {
                                    outcome = ExecutionOutcome.FLOOR_REACHED
                                    break
                                }
                            }
                        }

                        is ExecutionEvent.Timer -> {
                            ticksSinceAdjust = 0
                            if (!ladderStep()) {
                                outcome = ExecutionOutcome.FLOOR_REACHED
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            logger.info {
                "[${request.underlyingSymbol}] TIMED_OUT after ${config.executionTimeoutMinutes} min"
            }
            // The fill can race the timeout's cancel — a filled order is a real position and must
            // be recorded as FILLED, never as CLOSED_TIMEOUT (which would leave it untracked).
            val cancelStatus =
                runCatching { orderExecutionPort.cancelAndAwait(currentOrderId) }
                    .onFailure { ex -> logger.warn(ex) { "[${request.underlyingSymbol}] Cancel on timeout failed" } }
                    .getOrNull()
            outcome =
                if (cancelStatus == OrderStatus.FILLED) {
                    ExecutionOutcome.FILLED
                } else {
                    ExecutionOutcome.TIMED_OUT
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Safety net: any unexpected exception in the loop must NOT escape with the spread left
            // in PENDING while an order is still working at the broker (that is exactly how orphans
            // accumulate). Cancel-and-await the current order and fall through to the terminal write —
            // a racing fill is honored as FILLED, otherwise the order is flattened and marked aborted.
            logger.error(e) {
                "[${request.underlyingSymbol}] Entry loop crashed unexpectedly — cancelling order " +
                    "$currentOrderId and resolving to avoid a stranded PENDING spread"
            }
            val cancelStatus =
                runCatching { orderExecutionPort.cancelAndAwait(currentOrderId) }
                    .onFailure { ex -> logger.warn(ex) { "[${request.underlyingSymbol}] Cancel after crash failed" } }
                    .getOrNull()
            outcome =
                if (cancelStatus == OrderStatus.FILLED) {
                    ExecutionOutcome.FILLED
                } else {
                    ExecutionOutcome.TIMED_OUT
                }
        } finally {
            underlyingJob.cancel()
            creditJob.cancel()
            timerJob.cancel()
            fillJobs.forEach { it.cancel() }
            eventChannel.close()
        }

        if (outcome == ExecutionOutcome.FILLED) {
            // Prefer the broker-reported average fill price over the last ladder limit we submitted —
            // price improvement (fills better than the resting limit) otherwise goes unrecorded, which
            // then skews TP/SL thresholds computed off the stored creditPerShare. BAG combo fills report
            // price using IBKR's own sign convention, so normalize with abs() and sanity-gate against
            // the requested range before trusting it; anything outside that range falls back to the
            // ladder limit we know is correct rather than risk persisting a bogus credit.
            val reportedFill = orderExecutionPort.consumeFillPrice(currentOrderId)?.abs()
            // Upper sanity bound: the start price can sit above target when the ladder opens toward the far side.
            val fillCeiling = request.targetCredit.max(freshCredit).add(BigDecimal("0.10"))
            val grossCredit =
                if (reportedFill != null &&
                    reportedFill >= effectiveRequest.floorCredit &&
                    reportedFill <= fillCeiling
                ) {
                    reportedFill
                } else {
                    if (reportedFill != null) {
                        logger.warn {
                            "[${request.underlyingSymbol}] Reported fill price \$$reportedFill outside expected range " +
                                "[\$${effectiveRequest.floorCredit}, \$$fillCeiling] — " +
                                "using last ladder limit \$$currentCredit instead"
                        }
                    }
                    currentCredit
                }
            // Deduct entry fees (2 legs × feePerContract / contractMultiplier = fee per share)
            // Real IBKR commission when reported (2026-11-27), else the per-contract estimate.
            val reportedCommission = runCatching { orderExecutionPort.awaitCommission(currentOrderId) }.getOrNull()
            val feePerShare =
                reportedCommission
                    ?.divide(config.contractMultiplier.multiply(BigDecimal(request.quantity)), 6, RoundingMode.HALF_UP)
                    ?: config.feePerContract
                        .multiply(BigDecimal("2"))
                        .divide(config.contractMultiplier, 6, RoundingMode.HALF_UP)
            val netCredit = grossCredit.subtract(feePerShare).setScale(4, RoundingMode.HALF_UP)
            writer.markFilled(pendingSpread, currentOrderId, netCredit, entryMid)
            logger.info {
                "[${request.underlyingSymbol}] FILLED — " +
                    "gross=\$$grossCredit fees=\$$feePerShare net=\$$netCredit entryMid=\$$entryMid " +
                    "orderId=$currentOrderId spread saved"
            }
            tradeLogger.info {
                "ENTRY  ${request.underlyingSymbol}  ${request.legsLabel}" +
                    "  exp=${request.soldContract.expiry}  credit=\$$netCredit  iv_rank=${"%.1f".format(request.ivRankAtEntry)}%" +
                    "  underlying=${request.underlyingPriceAtEntry}  order=$currentOrderId"
            }
            tradeLogger.info {
                ExecMetrics.line(
                    "ENTRY",
                    request.underlyingSymbol.value,
                    request.legsLabel,
                    "FILLED",
                    entryMid,
                    freshCredit,
                    currentCredit,
                    grossCredit,
                    submittedAt,
                    Instant.now(clock),
                    amends,
                    currentOrderId,
                    creditSide = true,
                )
            }
            fillAudit?.let { audit ->
                val observation =
                    FillObservation(
                        spreadId = pendingSpread.id,
                        orderId = currentOrderId,
                        filledAt = Instant.now(clock),
                        spotAtFill = lastSpot?.toBigDecimal()?.setScale(4, RoundingMode.HALF_UP),
                        shortDeltaAtFill = lastSoldDelta,
                        midAtSubmit = entryMid,
                        fillCredit = grossCredit,
                    )
                scope.launch { audit.recordFill(request, observation) }
            }
            return TradeExecutionResult(ExecutionOutcome.FILLED, netCredit, currentOrderId)
        }

        tradeLogger.info {
            ExecMetrics.line(
                "ENTRY",
                request.underlyingSymbol.value,
                request.legsLabel,
                outcome.name,
                entryMid,
                freshCredit,
                currentCredit,
                null,
                submittedAt,
                Instant.now(clock),
                amends,
                currentOrderId,
                creditSide = true,
            )
        }

        tradeLogger.info {
            "ABORTED ${request.underlyingSymbol}  ${request.legsLabel}  reason=${outcome.name}" +
                (rejectReason?.let { "  ($it)" } ?: "")
        }
        val brokerRejected = outcome == ExecutionOutcome.ORDER_REJECTED
        val abortStatus = if (brokerRejected) SpreadStatus.CLOSED_REJECTED else SpreadStatus.CLOSED_TIMEOUT
        writer.markStatus(pendingSpread, abortStatus, outcome.name.lowercase())
        // A broker rejection and a no-fill are different signals and get different benches. DRIFT/
        // TIMED_OUT/FLOOR_REACHED/MARKET_MOVED_TOO_FAR/NO_MARKET_DATA all mean "not at that price,
        // right then" — conditions that move within minutes, so a short cooldown lets the symbol
        // retry the same session. ORDER_REJECTED means the broker refused the order itself; retrying
        // that on a short cycle just re-submits something that will be refused the same way.
        val cooldownMinutes = if (brokerRejected) config.orderRejectedCooldownMinutes else config.entryCooldownMinutes
        val cooldownExpiry = Instant.now(clock).plusSeconds(cooldownMinutes * 60)
        cooldownUntil[request.underlyingSymbol] = cooldownExpiry
        logger.info {
            "[${request.underlyingSymbol}] Entry cooldown set — won't retry until $cooldownExpiry " +
                "($cooldownMinutes min, outcome=${outcome.name})"
        }
        return TradeExecutionResult(outcome)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /**
     * One price-improvement step. Returns null when the credit floor is reached (order cancelled),
     * or (credit, orderId) to continue. When the current order turns out to have FILLED during the
     * cancel/replace, returns the SAME order id with the credit UNCHANGED — the order rested (and
     * filled) at the current credit, not the decremented one, and the pending Fill event will
     * complete the loop.
     */
    private suspend fun ladder(
        request: TradeExecutionRequest,
        currentOrderId: Int,
        currentCredit: BigDecimal,
        stepSize: BigDecimal? = null,
    ): Pair<BigDecimal, Int>? {
        val tickSize = optionTickFor(currentCredit)
        // Step = sized ladder step rounded UP to whole ticks (never below one tick).
        val step =
            stepSize
                ?.divide(tickSize, 0, RoundingMode.UP)
                ?.multiply(tickSize)
                ?.max(tickSize)
                ?: tickSize
        var newCredit = currentCredit.subtract(step).setScale(2, RoundingMode.HALF_DOWN)
        if (newCredit < request.floorCredit && config.entryRestAtFloor) {
            if (currentCredit <= request.floorCredit) {
                // Already resting at the floor - leave the order alone until fill or timeout.
                return Pair(currentCredit, currentOrderId)
            }
            newCredit = request.floorCredit.ceilToOptionTick().setScale(2, RoundingMode.UP)
            logger.info { "[${request.underlyingSymbol}] Ladder reached floor \$$newCredit - resting there until timeout" }
        }
        if (newCredit < request.floorCredit) {
            logger.info { "[${request.underlyingSymbol}] FLOOR_REACHED — next=\$$newCredit < floor=\$${request.floorCredit}" }
            val cancelStatus = orderExecutionPort.cancelAndAwait(currentOrderId)
            if (cancelStatus == OrderStatus.FILLED) {
                logger.warn {
                    "[${request.underlyingSymbol}] Order $currentOrderId FILLED during the floor cancel — " +
                        "keeping the loop alive to honor the fill"
                }
                return Pair(currentCredit, currentOrderId)
            }
            return null
        }

        // US atomic combos: amend the live order's limit IN PLACE (same orderId, same lifecycle stream).
        // The cancel-and-replace path below races IBKR's PendingCancel latency — a slow cancel is
        // declared "unverifiable", the ladder freezes on the order, then IBKR completes OUR OWN cancel
        // and the executor misreads that terminal CANCELLED as a broker ORDER_REJECTED, false-aborting
        // a perfectly healthy entry (and benching the symbol on a cooldown). An in-place amend issues
        // no cancel, so that whole failure mode disappears. Leg-by-leg (EUREX) has no combo book, so it
        // keeps cancel-replace.
        if (orderExecutionPort.supportsInPlaceComboModify(request.underlyingSymbol)) {
            val amended =
                runCatching {
                    orderExecutionPort.modifyComboPriceInPlace(
                        existingOrderId = currentOrderId,
                        soldContract = request.soldContract,
                        boughtContract = request.boughtContract,
                        newCredit = Money(newCredit),
                        qty = request.quantity,
                    )
                }
            return if (amended.isSuccess) {
                logger.info { "[${request.underlyingSymbol}] Amended order $currentOrderId in place → \$$newCredit" }
                Pair(newCredit, currentOrderId)
            } else {
                // A transient amend failure must not abort the entry: the existing order is still
                // resting and fillable at the current limit. Keep it and let the next tick retry.
                logger.warn(amended.exceptionOrNull()) {
                    "[${request.underlyingSymbol}] In-place amend of order $currentOrderId failed — " +
                        "keeping it resting at \$$currentCredit, will retry next tick"
                }
                Pair(currentCredit, currentOrderId)
            }
        }

        val newOrderId =
            orderExecutionPort.replaceComboWithNewPrice(
                existingOrderId = currentOrderId,
                soldContract = request.soldContract,
                boughtContract = request.boughtContract,
                newCredit = Money(newCredit),
                qty = request.quantity,
            )
        if (newOrderId == currentOrderId) {
            logger.info {
                "[${request.underlyingSymbol}] Order $currentOrderId filled instead of cancelling — " +
                    "no replacement submitted; retaining credit \$$currentCredit"
            }
            return Pair(currentCredit, currentOrderId)
        }
        logger.info { "[${request.underlyingSymbol}] Laddered to \$$newCredit (orderId=$newOrderId)" }
        return Pair(newCredit, newOrderId)
    }

    private suspend fun calculateFreshCredit(request: TradeExecutionRequest): Triple<BigDecimal, QuoteFreshnessResult?, SpreadCreditTick?> {
        val startNanos = System.nanoTime()
        logger.info { "[${request.underlyingSymbol}] calculateFreshCredit: waiting 500ms for market data to settle" }
        delay(500.milliseconds) // Wait for market data to settle

        return try {
            val stream =
                marketTickPort.streamSpreadCredit(
                    request.soldContract,
                    request.boughtContract,
                )

            logger.info { "[${request.underlyingSymbol}] calculateFreshCredit: waiting up to 3s for first tick" }
            // streamSpreadCredit is a hot callbackFlow that never completes. Take the FIRST usable
            // tick and break — do NOT collect-with-timeout (that always hits the 3s timeout and
            // discards the computed credit). The timeout bounds the wait for that first tick only.
            val tick = withTimeout(3_000L.milliseconds) { stream.first() }

            logger.info {
                "[${request.underlyingSymbol}] calculateFreshCredit: received tick " +
                    "sold=${tick.soldBid}/${tick.soldAsk} bought=${tick.boughtBid}/${tick.boughtAsk} net=${tick.netCredit}"
            }

            // Liquidity re-check on the FRESH tick — the PreTradeValidator ran on scan-time quotes,
            // which can be minutes old by now. LITE (2026-07-06) passed the scan-time check, then
            // filled into a $6.90-wide book at execution: natural $0.49 vs mid $3.95, an instant
            // −$346. If either leg's book has blown out since the scan, abort instead of filling.
            fun legTooWide(
                bid: Double,
                ask: Double,
            ): Boolean {
                val legMid = (bid + ask) / 2.0
                return legMid > 0 && (ask - bid) / legMid > config.maxLegBidAskSpreadPct
            }
            if (legTooWide(tick.soldBid, tick.soldAsk) || legTooWide(tick.boughtBid, tick.boughtAsk)) {
                logger.warn {
                    "[${request.underlyingSymbol}] Fresh quote too wide at execution: " +
                        "sold=${tick.soldBid}/${tick.soldAsk} bought=${tick.boughtBid}/${tick.boughtAsk} " +
                        "(max ${config.maxLegBidAskSpreadPct * 100}% of leg mid) — aborting entry"
                }
                return Triple(
                    BigDecimal.ZERO,
                    QuoteFreshnessResult(
                        outcome = ExecutionOutcome.LIQUIDITY_REJECTED,
                        message = "[${request.underlyingSymbol}] Fresh leg quotes wider than maxLegBidAskSpreadPct; aborting entry",
                    ),
                    null,
                )
            }

            // Natural cross (immediately fillable): kept for logging/floor context only.
            val bidCredit =
                (tick.soldBid - tick.boughtAsk)
                    .toBigDecimal()
                    .setScale(4, RoundingMode.HALF_UP)

            // Fair value — the entry ladder STARTS here (see below) and drift is measured off it
            val soldMid = (tick.soldBid + tick.soldAsk) / 2.0
            val boughtMid = (tick.boughtBid + tick.boughtAsk) / 2.0
            val currentMid =
                (soldMid - boughtMid)
                    .toBigDecimal()
                    .setScale(4, RoundingMode.HALF_UP)

            val priceDrift = (currentMid - request.targetCredit).abs()

            logger.info {
                "[${request.underlyingSymbol}] calculateFreshCredit: analysis " +
                    "bidCredit=\$$bidCredit currentMid=\$$currentMid target=\$${request.targetCredit} " +
                    "drift=\$$priceDrift"
            }

            // Percentage-of-target threshold (floored at $0.05) rather than a flat dollar amount — a
            // flat $0.10 is ~30% of a $0.35 credit but only ~3% of a $3.00 one.
            val driftThreshold =
                request.targetCredit
                    .multiply(BigDecimal(config.freshCreditMaxDriftPct))
                    .max(BigDecimal("0.05"))
            if (priceDrift > driftThreshold) {
                // Market moved too far — safety abort
                val percent = "%.1f".format(priceDrift / request.targetCredit.max(BigDecimal("0.01")) * BigDecimal("100"))
                logger.warn {
                    "[${request.underlyingSymbol}] Market moved too far: " +
                        "scanner=\$${request.targetCredit} current-mid=\$$currentMid " +
                        "drift=\$$priceDrift ($percent%)"
                }
                return Triple(
                    BigDecimal.ZERO,
                    QuoteFreshnessResult(
                        outcome = ExecutionOutcome.MARKET_MOVED_TOO_FAR,
                        message =
                            "[${request.underlyingSymbol}] Market moved " +
                                "\$$priceDrift from target; aborting to prevent bad order",
                    ),
                    null,
                )
            }

            // Start the ladder AT the fresh mid (fair value), never at the natural cross. Submitting
            // at soldBid − boughtAsk donated the full displayed spread on every fill — the Jul 6–7
            // batch averaged 68% of mid (≈$84/spread) and those giveaways were the bulk of the open
            // book's mark-to-mid loss. The ladder walks DOWN from here; executeInternal raises the
            // floor to entryMinFillPctOfMid × mid so the worst acceptable fill is bounded too.
            // Retain the fresh per-leg NBBO for leg-by-leg pricing (LegQuotes).
            // 2026-11-26: optionally start ABOVE mid, part-way to the far side (soldAsk - boughtBid),
            // and let the timer ladder walk down through mid to the floor. Manual fills came in well
            // above the quoted mid; starting at mid gave that edge away up front.
            val farCredit =
                (tick.soldAsk - tick.boughtBid)
                    .toBigDecimal()
                    .setScale(4, RoundingMode.HALF_UP)
            val startPct = config.entryStartPctTowardFar.coerceIn(0.0, 1.0)
            val startCredit =
                if (startPct > 0.0 && farCredit > currentMid) {
                    currentMid.add(farCredit.subtract(currentMid).multiply(BigDecimal.valueOf(startPct)))
                } else {
                    currentMid
                }
            val freshCredit = startCredit.roundToOptionTick().coerceAtLeast(request.floorCredit)
            logger.info {
                "[${request.underlyingSymbol}] Fresh quotes: mid=\$$currentMid bid=\$$bidCredit far=\$$farCredit " +
                    "floor=\$${request.floorCredit} using=\$$freshCredit (ladder starts ${(startPct * 100).toInt()}% toward far)"
            }
            Triple(freshCredit, null, tick)
        } catch (e: TimeoutCancellationException) {
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000
            // DIAGNOSTIC: this is market-data starvation, NOT price drift — but it is currently
            // reported as MARKET_MOVED_TOO_FAR. Log the true cause + contract context so the no-tick
            // rate (and its likely cause: ambiguous no-conId contract or exhausted mkt-data lines)
            // is visible in the journal. See contractForMktData fallback + acquireMarketDataLine logs.
            logger.warn {
                "[${request.underlyingSymbol}] NO MARKET-DATA TICK in ${elapsedMs}ms (starvation, not price drift) — " +
                    "aborting entry. sold=${request.soldContract.strike}${request.soldContract.type.ibkrCode}" +
                    "/${request.soldContract.expiry} " +
                    "bought=${request.boughtContract.strike}${request.boughtContract.type.ibkrCode}/${request.boughtContract.expiry}"
            }
            Triple(
                BigDecimal.ZERO,
                QuoteFreshnessResult(
                    outcome = ExecutionOutcome.NO_MARKET_DATA,
                    message = "[${request.underlyingSymbol}] No market data tick received in ${elapsedMs}ms (no-tick starvation)",
                ),
                null,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) {
                "[${request.underlyingSymbol}] Error fetching fresh quotes; aborting entry"
            }
            Triple(
                BigDecimal.ZERO,
                QuoteFreshnessResult(
                    outcome = ExecutionOutcome.MARKET_MOVED_TOO_FAR,
                    message = "[${request.underlyingSymbol}] Quote fetch error: ${e.message}",
                ),
                null,
            )
        }
    }

    private data class QuoteFreshnessResult(
        val outcome: ExecutionOutcome,
        val message: String,
    )

    // -------------------------------------------------------------------------
    // Internal event types
    // -------------------------------------------------------------------------

    private sealed interface ExecutionEvent {
        data class Underlying(
            val price: Double,
        ) : ExecutionEvent

        data class Credit(
            val tick: SpreadCreditTick,
        ) : ExecutionEvent

        data class Fill(
            val status: OrderStatus,
            val orderId: Int,
        ) : ExecutionEvent

        data object Timer : ExecutionEvent
    }
}
