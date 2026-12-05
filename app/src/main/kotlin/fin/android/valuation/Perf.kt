// Package-internal performance layer. Mirrors the Go `internal/perf` package
// (perf.go, periods.go, report.go) and the external-flow separation of
// `internal/portfolio/series.go`: pure math on a daily value series plus the
// dated external cash-flows that TWR neutralizes and XIRR consumes.
//
// Money is a Double here (matching Go's float64); quantities stay BigDecimal.
package fin.android.valuation

import fin.android.domain.Asset
import fin.android.domain.AssetKind
import fin.android.domain.Book
import fin.android.domain.MarketData
import fin.android.domain.Money
import fin.android.domain.PricePoint
import fin.android.domain.Tx
import fin.android.domain.TxKind
import fin.android.market.Converter
import java.time.DayOfWeek
import java.time.LocalDate
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Summary performance figures over `[from, to]`. Nullable where undefined
 * (too few points, no sign change, etc.). Mirrors the Go `perf.Metrics`/`Report`
 * outputs: [twr] cumulative since inception, the rest annualized.
 */
data class PerfMetrics(
    val from: LocalDate,
    val to: LocalDate,
    val twr: Double?,
    val xirr: Double?,
    val cagr: Double?,
    val volatility: Double?,
    val sharpe: Double?,
    val sortino: Double?,
    val maxDrawdown: Double?,
)

/** One external in/out of the measured scope (positive = money in). */
internal data class Flow(val date: LocalDate, val amount: Double)

object Perf {
    /**
     * Builds the daily value series of the whole book in [referenceCcy] (defaults
     * to `book.config["currency"]` then "EUR") over `[from, to]`, then derives the
     * performance figures, mirroring the Go formulas; they are measured from the first day the
     * book holds anything, which [PerfMetrics.from] reports (see [compute]). [riskFree] is the annualized
     * risk-free rate; when 0 (the default) and `book.config["risk-free"]` is set,
     * that value is used instead.
     */
    fun metrics(
        book: Book,
        market: MarketData,
        referenceCcy: String? = null,
        from: LocalDate,
        to: LocalDate,
        riskFree: Double = 0.0,
    ): PerfMetrics {
        val ccy = referenceCcy ?: book.config["currency"] ?: "EUR"
        val rf = if (riskFree != 0.0) riskFree else riskFreeFromConfig(book.config)
        val series = SeriesBuilder(book, market, ccy).build(from, to)
        return compute(series.points, series.flows, from, to, rf)
    }

    /**
     * The daily portfolio value (gross, in reference ccy) over `[from, to]`.
     * Useful for charts and as the TWR/volatility input. Days lacking price/FX
     * data contribute 0 (a curve must stay drawable), mirroring the Go series.
     */
    fun valueSeries(
        book: Book,
        market: MarketData,
        referenceCcy: String? = null,
        from: LocalDate,
        to: LocalDate,
    ): List<PricePoint> {
        val ccy = referenceCcy ?: book.config["currency"] ?: "EUR"
        return SeriesBuilder(book, market, ccy).build(from, to).points
    }

    // ---- metric assembly (report.go) ----

    /** Minimum track records before annualized figures mean anything. */
    private const val MIN_DAYS_FOR_RISK = 90
    private const val MIN_DAYS_FOR_CAGR = 365

    /**
     * The figures of [allPoints] over `[from, to]`, measured from the first point the scope holds
     * anything at (Go `perf.Held`, D52): a series starts with the BOOK's first record, and the
     * zeros in front of a line bought later would otherwise date its inception early and annualize
     * a few weeks' return over them. The flows dated at or before that first point are part of its
     * value, so they reach neither XIRR nor any other figure a second time. The returned
     * [PerfMetrics.from] is that first point's date. A series that never holds anything is
     * measured whole.
     */
    internal fun compute(
        allPoints: List<PricePoint>,
        allFlows: List<Flow>,
        windowFrom: LocalDate,
        to: LocalDate,
        rf: Double,
    ): PerfMetrics {
        val first = allPoints.indexOfFirst { it.close != 0.0 }
        val points = if (first > 0) allPoints.subList(first, allPoints.size) else allPoints
        val from = if (first > 0) points[0].date else windowFrom
        val flows = if (first > 0) allFlows.filter { it.date.isAfter(from) } else allFlows
        if (points.size < 2) {
            return PerfMetrics(from, to, null, null, null, null, null, null, null)
        }
        val twr = twr(points, flows)
        val returns = dailyReturns(points, flows)
        val days = (points.last().date.toEpochDay() - points.first().date.toEpochDay()).toInt()

        val xirr = xirrOfWindow(points, flows, from, to)

        var vol: Double? = null
        var sharpe: Double? = null
        var sortino: Double? = null
        if (days >= MIN_DAYS_FOR_RISK && returns.size >= 2) {
            vol = vol(returns)
            sharpe = sharpe(returns, rf)
            sortino = sortino(returns, rf)
        }
        val cagr = if (days >= MIN_DAYS_FOR_CAGR) cagr(twr, days) else null
        val maxDd = maxDrawdown(points, flows) + 0.0 // + 0.0 folds a possible -0.0 into 0.0

        return PerfMetrics(
            from = from,
            to = to,
            twr = twr,
            xirr = xirr,
            cagr = cagr,
            volatility = vol,
            sharpe = sharpe,
            sortino = sortino,
            maxDrawdown = maxDd,
        )
    }

    /**
     * XIRR over the full window: V0 invested at the start, external flows as the
     * investor's outflows/inflows, the final value cashed out. Mirrors the Go
     * `periodRow` XIRR block: windows under 30 days or V0 ≤ 0 → null.
     */
    private fun xirrOfWindow(
        points: List<PricePoint>,
        flows: List<Flow>,
        from: LocalDate,
        to: LocalDate,
    ): Double? {
        if (points.size < 2) return null
        val v0 = points.first()
        if (v0.close <= 0) return null
        if (to.toEpochDay() - from.toEpochDay() < 30) return null
        val cfs = mutableListOf(Flow(v0.date, -v0.close))
        for (f in flows) cfs += Flow(f.date, -f.amount)
        cfs += Flow(points.last().date, points.last().close)
        return xirr(cfs)
    }

    // ---- pure math (perf.go) ----

    /**
     * The flow-neutral growth of a value series: [index] starts at 1 and says what one unit held
     * from the first point became, contributions and withdrawals neutralized; [live] says, per
     * point, whether that day's growth was measured or held flat for want of a base (`live[0]` is
     * false).
     */
    internal class FlowGrowth(val index: DoubleArray, val live: BooleanArray)

    /**
     * Chain-links the flow-neutral daily growth of [points] into a [FlowGrowth], exactly pofo's
     * `metrics.flowGrowth` (v0.2.88), which the Go reference delegates to (D50, D52, D54).
     *
     * The flows of a day are netted and the net is booked by its direction. Money coming in is
     * booked at the START of the day, r = V_t/(V_{t-1}+F_t): it earns that day, and a large
     * contribution never has its first-day move charged to a tiny pre-flow value. Money going out
     * is booked at the CLOSE, r = (V_t-F_t)/V_{t-1} with F_t negative: a sale is valued at the
     * day's close, so the shares earned the day before they left. Booked at the start instead, a
     * whole line sold on a down day read as a -100 % day that zeroed everything after it.
     *
     * A day with nothing to earn on, a non-positive base or a scope that holds nothing before nor
     * after (a fee posted once the account is empty), keeps the index flat and is not live. Between
     * two flows the index is the value times a constant scale rather than a running product, so a
     * flowless stretch reads exactly the value's ratios and an exact return to a peak stays exact.
     */
    internal fun flowGrowth(points: List<PricePoint>, flows: List<Flow>): FlowGrowth {
        val n = points.size
        val index = DoubleArray(n)
        val live = BooleanArray(n)
        if (n == 0) return FlowGrowth(index, live)
        val byDay = flowsByDay(points, flows)
        index[0] = 1.0
        var scale = if (points[0].close > 0) 1 / points[0].close else 0.0 // index per unit of value
        for (i in 1 until n) {
            val v = points[i].close
            val prev = points[i - 1].close
            val flow = byDay[points[i].date] ?: 0.0
            if (flow == 0.0 && scale > 0 && v > 0 && prev > 0) {
                index[i] = scale * v
                live[i] = true
                continue // the scale holds until the next flow
            }
            index[i] = index[i - 1]
            var num = v
            var base = prev + flow // money in: at the start of the day
            if (flow < 0) {
                num = v - flow // money out: at the close
                base = prev
            }
            if (base > 0 && (prev > 0 || v > 0)) {
                index[i] *= num / base
                live[i] = true
            }
            scale = if (v > 0) index[i] / v else 0.0
        }
        return FlowGrowth(index, live)
    }

    /**
     * Time-weighted total return: the last point of [flowGrowth]'s index less one, so external
     * flows are neutralized and the result measures the strategy, not the saver. 0 for fewer than
     * two points. Mirrors Go `perf.TWR` (pofo `metrics.TWR`).
     */
    internal fun twr(points: List<PricePoint>, flows: List<Flow>): Double {
        if (points.size < 2) return 0.0
        return flowGrowth(points, flows).index.last() - 1
    }

    /**
     * Flow-adjusted weekday returns of a calendar-daily series, read on [flowGrowth]'s index.
     * Saturday and Sunday points are folded into the next weekday's return (forward-filled flats
     * would dilute the volatility; ≈252 returns a year, annualized with √252). A day that is not
     * live yields no return. Mirrors Go `perf.DailyReturns` (pofo `metrics.FlowReturns`).
     */
    internal fun dailyReturns(points: List<PricePoint>, flows: List<Flow>): List<Double> {
        val g = flowGrowth(points, flows)
        val out = mutableListOf<Double>()
        var last = 0
        for (i in 1 until points.size) {
            val wd = points[i].date.dayOfWeek
            if (wd == DayOfWeek.SATURDAY || wd == DayOfWeek.SUNDAY) continue
            // A return runs from the last weekday point, so a weekend folded into Monday counts
            // as the one trading period it is.
            val from = last
            last = i
            if (!g.live[i] || !(g.index[from] > 0)) continue
            out += g.index[i] / g.index[from] - 1
        }
        return out
    }

    /**
     * Flow amounts summed per point date, each flow on the first point dated at or after it (pofo
     * `flowsByDay`); a flow past the last point is dropped. [points] are ascending.
     */
    private fun flowsByDay(points: List<PricePoint>, flows: List<Flow>): Map<LocalDate, Double> {
        val byDay = HashMap<LocalDate, Double>()
        for (f in flows) {
            var lo = 0
            var hi = points.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (points[mid].date.isBefore(f.date)) lo = mid + 1 else hi = mid
            }
            if (lo < points.size) {
                val day = points[lo].date
                byDay[day] = (byDay[day] ?: 0.0) + f.amount
            }
        }
        return byDay
    }

    /**
     * XIRR solves the money-weighted annual rate by bisection. Cashflows follow
     * the investor's convention: invested money negative, final value positive.
     * Returns null when there are fewer than two flows or no sign change.
     */
    internal fun xirr(cashflows: List<Flow>): Double? {
        if (cashflows.size < 2) return null
        val t0 = cashflows[0].date
        fun npv(r: Double): Double {
            var sum = 0.0
            for (f in cashflows) {
                val years = (f.date.toEpochDay() - t0.toEpochDay()).toDouble() / 365.25
                sum += f.amount * (1 + r).pow(-years)
            }
            return sum
        }
        var lo = -0.9999
        var hi = 100.0
        var flo = npv(lo)
        val fhi = npv(hi)
        if (flo.isNaN() || fhi.isNaN() || flo * fhi > 0) return null
        repeat(200) {
            val mid = (lo + hi) / 2
            val fm = npv(mid)
            if (fm == 0.0 || hi - lo < 1e-10) return mid
            if (fm * flo < 0) {
                hi = mid
            } else {
                lo = mid
                flo = fm
            }
        }
        return (lo + hi) / 2
    }

    /** CAGR annualizes a total return over a calendar-day span. */
    internal fun cagr(totalReturn: Double, days: Int): Double {
        if (days <= 0 || totalReturn <= -1) return 0.0
        return (1 + totalReturn).pow(365.25 / days) - 1
    }

    /** Annualized sample standard deviation of daily returns. */
    internal fun vol(returns: List<Double>): Double {
        if (returns.size < 2) return 0.0
        val m = mean(returns)
        var ss = 0.0
        for (r in returns) ss += (r - m) * (r - m)
        return sqrt(ss / (returns.size - 1)) * sqrt(252.0)
    }

    /** Arithmetic annualization of the mean daily excess return over the vol. */
    internal fun sharpe(returns: List<Double>, rfAnnual: Double): Double {
        val v = vol(returns)
        if (v == 0.0) return 0.0
        return (mean(returns) * 252 - rfAnnual) / v
    }

    /** Like Sharpe but the denominator is the downside deviation vs the daily rf target. */
    internal fun sortino(returns: List<Double>, rfAnnual: Double): Double {
        if (returns.isEmpty()) return 0.0
        val target = rfAnnual / 252
        var ss = 0.0
        for (r in returns) if (r < target) ss += (r - target) * (r - target)
        val down = sqrt(ss / returns.size) * sqrt(252.0)
        if (down == 0.0) return 0.0
        return (mean(returns) * 252 - rfAnnual) / down
    }

    private fun mean(xs: List<Double>): Double {
        var s = 0.0
        for (x in xs) s += x
        return s / xs.size
    }

    /**
     * Worst peak-to-trough loss of the series (negative; −0.25 = −25 %), measured on its
     * flow-neutral growth ([flowGrowth]'s index), never on the value: a withdrawal or a sale
     * lowers the value and loses nothing, so it is never a drawdown (Go D49). A level that regains
     * exactly the peak re-anchors the peak: a drawdown must not straddle a full recovery. Mirrors
     * the Go `perf.MaxDrawdown(points, flows).Depth`.
     */
    internal fun maxDrawdown(points: List<PricePoint>, flows: List<Flow>): Double {
        if (points.isEmpty()) return 0.0
        val index = flowGrowth(points, flows).index
        var depth = 0.0
        var peak = index[0]
        for (i in 1 until index.size) {
            val v = index[i]
            if (v >= peak) {
                peak = v
                continue
            }
            if (peak <= 0) continue
            val d = (v - peak) / peak
            if (d < depth) depth = d
        }
        return depth
    }

    /** Annualized risk-free rate from `cfg["risk-free"]` ("2.4" or "2.4%" → 0.024); 0 if absent. */
    internal fun riskFreeFromConfig(cfg: Map<String, String>): Double {
        val s = (cfg["risk-free"] ?: "").trim().removeSuffix("%")
        if (s.isEmpty()) return 0.0
        return s.toDoubleOrNull()?.let { it / 100 } ?: 0.0
    }
}

/** A daily value curve plus the scope's external flows. */
internal data class Series(val points: List<PricePoint>, val flows: List<Flow>)

/**
 * Walks the ledger once and produces the daily value of the WHOLE BOOK (the "All"
 * scope) between from and to, plus the external flows. Mirrors the Go
 * `portfolio.Series` walker for `Scope.All`: deposits/withdraws, trades and fees
 * cross the scope boundary as flows, while statements re-base value as adjustment
 * flows rather than performance. Cash is declarative, so nothing but a cash record
 * ever moves a balance (D29). Reuses the same holding/cash/dividend rules as
 * [Valuer]. Days lacking price/FX data contribute 0.
 */
internal class SeriesBuilder(
    private val book: Book,
    private val market: MarketData,
    private val ccy: String,
) {
    private val fx = Converter(market.fx)
    private val prices = market.prices
    private val dividends = market.dividends

    fun build(from: LocalDate, to: LocalDate): Series {
        val w = Walker()
        val txs = sorted()
        val flows = mutableListOf<Flow>()
        val points = mutableListOf<PricePoint>()

        var ti = 0
        var d = from
        while (!d.isAfter(to)) {
            // The ex-date's coupons first: a dividend belongs to the shares held at the PREVIOUS
            // close, so a share bought on the ex-date (without its coupon) collects none and a
            // share sold that day still collects it (Go D53). On `from` itself nothing is
            // collected, so the records dated before it need not be replayed yet.
            w.applyDividends(d, from.isBefore(d), flows)
            // Then every transaction up to and including day d, one calendar day at a time
            // (applyDay owns the order inside a day). Transactions strictly after `from` are
            // collected as flows.
            while (ti < txs.size && !d.isBefore(txs[ti].date)) {
                val start = ti
                val day = txs[ti].date
                while (ti < txs.size && txs[ti].date == day) ti++
                w.applyDay(txs.subList(start, ti), from.isBefore(day), flows)
            }
            points += PricePoint(d, w.valueAt(d))
            d = d.plusDays(1)
        }
        return Series(points, flows)
    }

    private fun sorted() = book.txs.values.sortedWith(compareBy({ it.date }, { it.id }))

    /**
     * Missing rate -> 0, silently: a curve must stay drawable (the Go reference's `Series` does
     * the same). Silent here only: [Valuer] reads the SAME ledger, so any record this cannot
     * convert it cannot convert either, and it names that record - currency, date and id - in the
     * valuation note the screen shows beside this curve (Go D43). The channel exists once; it is
     * not duplicated per view.
     */
    private fun convert(amount: Double, from: String, to: String, at: LocalDate): Double =
        fx.convert(amount, from, to, at) ?: 0.0

    private fun toRef(amount: Double, from: String, at: LocalDate): Double = convert(amount, from, ccy, at)

    /**
     * The (account, asset) pairs carrying at least one manual Dividend tx: those take no automatic
     * (Yahoo-known) distribution, every other pair does. Keyed by the PAIR, not the asset (Go
     * `manualDividendPairs`, D53): a coupon booked by hand in one envelope says nothing about the
     * same fund held in another, which would otherwise see each ex-date as a fall with no income.
     */
    private val manualDividendPairs: Set<Pair<String, String>> =
        book.txs.values.mapNotNullTo(HashSet()) { t ->
            if (t.kind == TxKind.dividend && t.asset != null) t.account to t.asset else null
        }

    private inner class PairState(val accId: String, val asset: Asset) {
        /**
         * The SIGNED running quantity, exactly [Valuer]'s `holdings` reading: every sell subtracts,
         * and only the value read out is clamped at zero. A sell recorded before the buy that covers
         * it (an intraday round trip typed in that order) must net out, not be dropped - dropping it
         * valued the position at the buy alone (Go D41).
         */
        var qty = 0.0

        /**
         * The average cost in ref ccy (flows converted at their date) and the quantity it backs - a
         * separate counter, because an average cost cannot go negative: a sell beyond what the basis
         * knows leaves it alone. Same split as `Valuer.positionBasis`.
         */
        var basis = 0.0
        var basisQty = 0.0

        var stmt: Money? = null // last seen statement (property/unpriced security)
        var stmtQty = 0.0 // quantity held when [stmt] was taken (per-share scaling of the NAV observation)

        /**
         * A property bought in the ledger before its first estimate: its paid cost, carried as its
         * value until that estimate (Go `paidOpening`, D58). [opening] sums the buys and sells
         * replayed before it; [paidOpening] says one of those buys was paid.
         */
        var opening = 0.0
        var paidOpening = false
    }

    private inner class AccountState(val accId: String, val ccyAcc: String) {
        var cash = 0.0 // declared balance in account currency, anchored on last statement
        var hadCashStmt = false
    }

    private inner class Walker {
        private val pairs = LinkedHashMap<Pair<String, String>, PairState>()
        private val accounts = LinkedHashMap<String, AccountState>()

        init {
            for (acc in book.accounts.values) accounts[acc.id] = AccountState(acc.id, acc.ccy)
        }

        private fun pair(accId: String, assetId: String): PairState? {
            val k = accId to assetId
            pairs[k]?.let { return it }
            if (book.accounts[accId] == null) return null
            val asset = book.assets[assetId] ?: return null // orphaned reference: skip
            val p = PairState(accId, asset)
            pairs[k] = p
            return p
        }

        private fun addFlow(flows: MutableList<Flow>, d: LocalDate, amount: Double, collect: Boolean) {
            if (collect && amount != 0.0) flows += Flow(d, amount)
        }

        /**
         * Applies the records of ONE calendar day: first everything that moves a position or a
         * balance, then that day's statements.
         *
         * A statement declares a TOTAL at its date - the pair's whole value, the account's whole
         * cash - so it must read the day's trades and flows rather than be overwritten by them.
         * [Valuer] reads it exactly that way (the per-share scaling divides by the quantity at the
         * statement's DATE, and the cash anchor supersedes every flow dated on or before it), and
         * the two engines must agree pointwise. Ordering the day this way is what makes them
         * agree: replaying in plain (date, id) order - and ids are ENTRY order, not event order -
         * made a deposit typed after a same-day cash statement count twice, and a buy typed after
         * a same-day security statement scale that statement by the whole position (Go D39). The
         * rule is per day: a statement of the 5th never supersedes a deposit of the 10th.
         */
        fun applyDay(day: List<Tx>, collect: Boolean, flows: MutableList<Flow>) {
            for (t in day) if (t.kind != TxKind.statement) applyTx(t, collect, flows)
            for (t in day) if (t.kind == TxKind.statement) applyTx(t, collect, flows)
        }

        fun applyTx(t: Tx, collect: Boolean, flows: MutableList<Flow>) {
            val acc = accounts[t.account] ?: return
            val accCcy = book.accounts[t.account]?.ccy ?: return

            when (t.kind) {
                TxKind.buy, TxKind.sell -> {
                    val sign = if (t.kind == TxKind.sell) -1.0 else 1.0
                    val disp = toRef(t.amount.amount.toDouble(), t.amount.ccy, t.date)
                    val p = t.asset?.let { pair(t.account, it) }
                    if (p == null) {
                        // No asset to price: a trade whose asset cell is empty (a CSV import can
                        // write one) or whose asset was deleted. It still moved capital across the
                        // envelope, and `Valuer.accountBasis` counts it, so it crosses the scope
                        // boundary here too - scoped like the envelope's own money, exactly like a
                        // fee that names no asset (Go D41).
                        addFlow(flows, t.date, sign * disp, collect)
                        return
                    }
                    val asset = p.asset
                    if (asset.kind == AssetKind.PROPERTY && p.stmt == null) {
                        // Carried at cost until the first estimate (Go D58).
                        p.opening += sign * disp
                        p.paidOpening = p.paidOpening || (t.kind == TxKind.buy && t.amount.amount.signum() > 0)
                        addFlow(flows, t.date, sign * disp, collect)
                        return
                    }
                    val qtyBefore = maxOf(0.0, p.qty) // a sell moves no more market value than was held

                    if (asset.kind != AssetKind.PROPERTY) {
                        if (t.kind == TxKind.buy) {
                            p.basis += disp
                            p.basisQty += t.qty.toDouble()
                            p.qty += t.qty.toDouble()
                        } else {
                            p.qty -= t.qty.toDouble()
                            if (p.basisQty > 0) {
                                val sold = minOf(t.qty.toDouble(), p.basisQty)
                                p.basis -= p.basis * sold / p.basisQty
                                p.basisQty -= sold
                            }
                        }
                    }

                    // Flow valued at the MARKET value of the shares transacted at t.date -
                    // the value crossing the scope boundary - not the cash amount; falls
                    // back to the cash amount when no price is known that day.
                    var flowVal = disp
                    if (asset.kind != AssetKind.PROPERTY) {
                        val close = prices[asset.id]?.at(t.date)?.first
                        if (close != null) {
                            var qtyTx = t.qty.toDouble()
                            if (t.kind == TxKind.sell) qtyTx = minOf(qtyTx, qtyBefore)
                            flowVal = convert(qtyTx * close, asset.ccy, ccy, t.date)
                        }
                    }

                    // A trade never moves the declared cash: it is capital crossing the
                    // scope boundary, always an external flow (D29).
                    addFlow(flows, t.date, sign * flowVal, collect)
                }

                TxKind.deposit, TxKind.withdraw -> {
                    val sign = if (t.kind == TxKind.withdraw) -1.0 else 1.0
                    val disp = toRef(t.amount.amount.toDouble(), t.amount.ccy, t.date)
                    val cashAmt = convert(t.amount.amount.toDouble(), t.amount.ccy, accCcy, t.date)
                    acc.cash += sign * cashAmt
                    addFlow(flows, t.date, sign * disp, collect)
                }

                TxKind.dividend -> {
                    // Income leaves the pocket: it never lands on the declared cash.
                    // Like the Go walker, an unresolvable (account, asset) pair - no
                    // asset, or an orphaned reference - emits nothing.
                    pair(t.account, t.asset ?: return) ?: return
                    addFlow(flows, t.date, -toRef(t.amount.amount.toDouble(), t.amount.ccy, t.date), collect)
                }

                TxKind.fee -> {
                    // A cost is capital that enters the envelope and buys nothing: the
                    // positive flow with no value against it reads as a loss of the fee,
                    // with or without declared cash (D29). A fee naming no asset (custody,
                    // account charge) belongs to the envelope itself and weighs on it just the
                    // same; in the whole-book scope the two readings coincide.
                    t.asset?.let { pair(t.account, it) }
                    addFlow(flows, t.date, toRef(t.amount.amount.toDouble(), t.amount.ccy, t.date), collect)
                }

                TxKind.statement -> {
                    if (t.asset == null) {
                        // Pure cash statement: first reconciliation = adoption (a flow);
                        // later ones measure performance (e.g. livret interest).
                        val newBalance = convert(t.amount.amount.toDouble(), t.amount.ccy, accCcy, t.date)
                        if (!acc.hadCashStmt) {
                            val currentDisp = convert(acc.cash, accCcy, ccy, t.date)
                            val newDisp = toRef(t.amount.amount.toDouble(), t.amount.ccy, t.date)
                            addFlow(flows, t.date, newDisp - currentDisp, collect)
                            acc.hadCashStmt = true
                        }
                        acc.cash = newBalance
                        return
                    }
                    val p = pair(t.account, t.asset) ?: return
                    val asset = p.asset
                    val isFirstStmt = p.stmt == null
                    val prevHeld = when {
                        !isFirstStmt -> toRef(p.stmt!!.amount.toDouble(), p.stmt!!.ccy, t.date)
                        p.paidOpening -> maxOf(0.0, p.opening) // the cost the property was carried at
                        else -> 0.0
                    }
                    p.stmt = t.amount
                    // The END-OF-DAY quantity: applyDay has already replayed the day's trades, so
                    // this is the quantity the statement's total is spread over, exactly as
                    // `Valuer.positionValue` reads it (the quantity at the statement's date).
                    p.stmtQty = p.qty
                    val newDisp = toRef(t.amount.amount.toDouble(), t.amount.ccy, t.date)
                    // A statement re-declares a value: the gap since the previously-held
                    // value is an adjustment (a flow), not performance.
                    //   - property: always declaration-valued → re-baseline every statement
                    //   - security: only a position that entered the ledger with NO basis (a
                    //     declared holding) adopts at its first statement. A position BOUGHT
                    //     in the ledger already entered through its buy flow and is valued at
                    //     cost until observed: its first statement is a NAV observation, and
                    //     the cost→declared gap is performance - a flow there would count the
                    //     same money twice.
                    when {
                        asset.kind == AssetKind.PROPERTY ->
                            addFlow(flows, t.date, newDisp - prevHeld, collect)
                        isFirstStmt -> {
                            val hasPx = prices[asset.id]?.at(t.date) != null
                            if (!hasPx && p.qty > 0 && p.basis == 0.0) addFlow(flows, t.date, newDisp, collect)
                        }
                    }
                }
            }
        }

        /**
         * Emits the scope flows of the day's automatic dividends. Like every income they
         * leave the pocket: they never land on the account's declared cash (D29).
         */
        fun applyDividends(d: LocalDate, collect: Boolean, flows: MutableList<Flow>) {
            for (p in pairs.values) {
                if (p.qty <= 0 || (p.accId to p.asset.id) in manualDividendPairs) continue
                val withholding = p.asset.withholding ?: 0.0
                for (ev in dividends[p.asset.id] ?: emptyList()) {
                    if (ev.exDate != d) continue
                    val net = p.qty * ev.amount * (1 - withholding)
                    addFlow(flows, d, -toRef(net, p.asset.ccy, d), collect)
                }
            }
        }

        /** Gross value of the whole book at day d. */
        fun valueAt(d: LocalDate): Double {
            var gross = 0.0
            // Security / property positions.
            for (p in pairs.values) {
                val asset = p.asset
                var v = 0.0
                if (asset.kind == AssetKind.PROPERTY) {
                    val s = p.stmt
                    if (s != null) v = toRef(s.amount.toDouble(), s.ccy, d)
                    else if (p.paidOpening) v = maxOf(0.0, p.opening)
                } else if (p.qty > 0) {
                    // Same fallback chain as Valuator.positionValue: market close → last
                    // statement (a NAV observation, scaled per share) → cost basis.
                    val close = prices[p.asset.id]?.at(d)?.first
                    v = when {
                        close != null -> convert(p.qty * close, asset.ccy, ccy, d)
                        p.stmt != null -> {
                            var total = toRef(p.stmt!!.amount.toDouble(), p.stmt!!.ccy, d)
                            if (p.stmtQty > 0) total = total / p.stmtQty * p.qty
                            total
                        }
                        else -> p.basis
                    }
                }
                gross += v
            }
            // Declared cash of the envelopes.
            for (acc in accounts.values) {
                gross += convert(acc.cash, acc.ccyAcc, ccy, d)
            }
            return gross
        }
    }
}
