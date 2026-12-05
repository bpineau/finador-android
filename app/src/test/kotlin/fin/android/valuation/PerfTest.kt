package fin.android.valuation

import fin.android.domain.Account
import fin.android.domain.Asset
import fin.android.domain.AssetKind
import fin.android.domain.Book
import fin.android.domain.DividendEvent
import fin.android.domain.MarketData
import fin.android.domain.Money
import fin.android.domain.PricePoint
import fin.android.domain.PriceSeries
import fin.android.domain.TaxRule
import fin.android.domain.Tx
import fin.android.domain.TxKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.math.pow

/**
 * Parity tests for the performance layer, ported from the Go `internal/perf`
 * (perf_test.go) and `internal/portfolio` (series_test.go) suites. Each ported
 * case keeps the Go expected number in a comment. Tolerances: 1e-4 in general,
 * 1e-2 for XIRR (bisection).
 */
class PerfTest {
    private val tol = 1e-4
    private val xirrTol = 1e-2

    private fun d(s: String) = LocalDate.parse(s)
    private fun p(date: String, v: Double) = PricePoint(d(date), v)
    private fun f(date: String, amt: Double) = Flow(d(date), amt)

    // ---- TWR (perf_test.go: TestTWR*) ----

    /** TestTWRNoFlows: 100→110 (+10 %), 110→99 (−10 %) → 0.99−1 = −1 %. */
    @Test fun twrNoFlows() {
        val pts = listOf(p("2026-06-01", 100.0), p("2026-06-02", 110.0), p("2026-06-03", 99.0))
        assertEquals(-0.01, Perf.twr(pts, emptyList()), tol)
    }

    /** TestTWRNeutralizesFlows: a day-3 contribution of 100 lifts the base from 105
     *  to 205, then +10 % → 225.5. Start-of-day flow: r3 = 225.5/(105+100) = +10 %.
     *  TWR = 1.05 × 1.10 − 1 = 0.155. */
    @Test fun twrNeutralizesFlows() {
        val pts = listOf(p("2026-06-01", 100.0), p("2026-06-02", 105.0), p("2026-06-03", 225.5))
        val flows = listOf(f("2026-06-03", 100.0))
        assertEquals(0.155, Perf.twr(pts, flows), tol)
    }

    /** TestTWRLargeFlowOnTinyBase (Go pofo): 100 sits, then 318000 arrives and is
     *  invested, closing 68.71 under cost. End-of-day (V−F)/V0 would divide that by
     *  the 100 base → a negative factor and a detonated chain; start-of-day keeps
     *  the day at its true ~−0.05 %. */
    @Test fun twrLargeFlowOnTinyBase() {
        val pts = listOf(p("2026-06-01", 100.0), p("2026-06-02", 317931.29))
        val flows = listOf(f("2026-06-02", 318000.0))
        val got = Perf.twr(pts, flows)
        assertEquals(317931.29 / 318100 - 1, got, tol)
        assertTrue("large same-day flow detonated the chain: $got", got > -0.01)
    }

    /** TestTWRSkipsZeroBase: day-2 base is 0 → skipped; day-3 = +10 %. */
    @Test fun twrSkipsZeroBase() {
        val pts = listOf(p("2026-06-01", 0.0), p("2026-06-02", 100.0), p("2026-06-03", 110.0))
        val flows = listOf(f("2026-06-02", 100.0))
        assertEquals(0.10, Perf.twr(pts, flows), tol)
    }

    /**
     * TestTWROutflowLeavesAtTheClose (Go D50): a sale is valued at the day's close, so the money it
     * takes out leaves at the END of its day. 10 shares, 100 -> 110 -> sold at the 105 close: the
     * holder made +5 %. Booked at the start of the day, the outflow left a base of the day's loss
     * and a value of 0, a -100 % day that zeroed the whole TWR for good.
     */
    @Test fun twrOutflowLeavesAtTheClose() {
        val pts = listOf(p("2026-03-02", 1000.0), p("2026-03-03", 1100.0), p("2026-03-04", 0.0), p("2026-03-05", 0.0))
        val flows = listOf(f("2026-03-04", -1050.0))
        assertEquals(0.05, Perf.twr(pts, flows), tol)

        // Half sold at the same 105 close: the kept half reads the same day.
        val half = listOf(p("2026-03-02", 1000.0), p("2026-03-03", 1100.0), p("2026-03-04", 525.0))
        assertEquals(0.05, Perf.twr(half, listOf(f("2026-03-04", -525.0))), tol)

        val rs = Perf.dailyReturns(pts, flows)
        assertEquals("the day after the sale has nothing left to earn on", 2, rs.size)
        assertEquals(105.0 / 110 - 1, rs[1], 1e-9)
    }

    /**
     * TestTWRCostOnAnEmptyScopeIsNoReturn (Go D52): a cost booked on a day the scope holds nothing
     * has no capital to be a return of. Its factor was 0/fee, a -100 % day; such a day is no return
     * at all (the money still shows in the gain: (0 - 1000) - (-1100 + 2) = 98).
     */
    @Test fun twrCostOnAnEmptyScopeIsNoReturn() {
        val pts = listOf(p("2026-03-02", 1000.0), p("2026-03-03", 0.0), p("2026-03-04", 0.0), p("2026-03-05", 0.0))
        val flows = listOf(f("2026-03-03", -1100.0), f("2026-03-05", 2.0)) // sold at +10 %, a fee two days later
        assertEquals(0.10, Perf.twr(pts, flows), 1e-9)
    }

    /**
     * TestTWRResumesAfterAnEmptySpell (Go D52, D54): a line sold, held at zero for a day, then
     * bought again. The empty day is no return and the track record resumes on the new money.
     */
    @Test fun twrResumesAfterAnEmptySpell() {
        val pts = listOf(
            p("2026-03-02", 1000.0), p("2026-03-03", 0.0), p("2026-03-04", 0.0),
            p("2026-03-05", 500.0), p("2026-03-06", 550.0),
        )
        val flows = listOf(f("2026-03-03", -1100.0), f("2026-03-05", 500.0)) // sold at +10 %, bought back
        assertEquals(1.1 * 1.1 - 1, Perf.twr(pts, flows), 1e-9)
        assertEquals("sale day, re-entry day (flat), last day", 3, Perf.dailyReturns(pts, flows).size)
    }

    // ---- DailyReturns (perf_test.go: TestDailyReturns*) ----

    /** TestDailyReturnsWeekdaysOnly: Fri (+2 %) and Mon (104/102−1) kept; Sat/Sun dropped. */
    @Test fun dailyReturnsWeekdaysOnly() {
        // 2026-06-05 is a Friday, 06 Sat, 07 Sun, 08 Mon.
        val pts = listOf(
            p("2026-06-04", 100.0), p("2026-06-05", 102.0),
            p("2026-06-06", 102.0), p("2026-06-07", 102.0), p("2026-06-08", 104.0),
        )
        val rs = Perf.dailyReturns(pts, emptyList())
        assertEquals(2, rs.size)
        assertEquals(0.02, rs[0], tol)
        assertEquals(104.0 / 102.0 - 1, rs[1], tol)
    }

    /** TestDailyReturnsAdjustsFlows: a Fri contribution of 100 lifts the base to 200,
     *  then +10 % → 220. Start-of-day flow: r = 220/(100+100) − 1 = +10 %. */
    @Test fun dailyReturnsAdjustsFlows() {
        val pts = listOf(p("2026-06-04", 100.0), p("2026-06-05", 220.0))
        val rs = Perf.dailyReturns(pts, listOf(f("2026-06-05", 100.0)))
        assertEquals(1, rs.size)
        assertEquals(0.10, rs[0], tol)
    }

    // ---- XIRR (perf_test.go: TestXIRR*) ----

    /** TestXIRRKnownValue: −1000 on Jan 1, +1100 on Dec 31 2026 (364 days).
     *  1.10 over 364/365.25 years → r = 1.10^(365.25/364) − 1 ≈ 0.1003. */
    @Test fun xirrKnownValue() {
        val r = Perf.xirr(listOf(f("2026-01-01", -1000.0), f("2026-12-31", 1100.0)))
        assertNotNull(r)
        assertEquals(1.10.pow(365.25 / 364) - 1, r!!, xirrTol)
    }

    /** TestXIRRWithIntermediateFlow: −1000 start, −500 mid-year, +1600 after a year.
     *  Independent truth: NPV(XIRR) ≈ 0 and r in [5 %, 10 %]. */
    @Test fun xirrWithIntermediateFlow() {
        val flows = listOf(f("2026-01-01", -1000.0), f("2026-07-01", -500.0), f("2027-01-01", 1600.0))
        val r = Perf.xirr(flows)
        assertNotNull(r)
        var npv = 0.0
        for (fl in flows) {
            val days = (fl.date.toEpochDay() - d("2026-01-01").toEpochDay()).toDouble()
            npv += fl.amount * (1 + r!!).pow(-days / 365.25)
        }
        assertEquals(0.0, npv, 1e-2)
        assertTrue("XIRR $r out of [5%,10%]", r!! in 0.05..0.10)
    }

    /** TestXIRRNoSolution: two same-sign flows → no IRR → null. */
    @Test fun xirrNoSolution() {
        assertNull(Perf.xirr(listOf(f("2026-01-01", -100.0), f("2026-06-01", -50.0))))
    }

    // ---- CAGR (perf_test.go: TestCAGR / TestCAGRGuards) ----

    /** TestCAGR: +21 % over 731 days → 1.21^(365.25/731) − 1; and 1y case. */
    @Test fun cagr() {
        assertEquals(1.21.pow(365.25 / 731) - 1, Perf.cagr(0.21, 731), tol)
        assertEquals(1.10.pow(365.25 / 365) - 1, Perf.cagr(0.10, 365), tol)
    }

    /** TestCAGRGuards: days ≤ 0 or totalReturn ≤ −1 → 0. */
    @Test fun cagrGuards() {
        assertEquals(0.0, Perf.cagr(0.10, 0), tol)
        assertEquals(0.0, Perf.cagr(-1.5, 100), tol)
    }

    // ---- Vol / Sharpe / Sortino (perf_test.go: TestVolSharpeSortino, TestVolEmptyAndSingle) ----

    /** TestVolSharpeSortino: hand-computed sample stdev × √252, Sharpe and Sortino at rf=2 %. */
    @Test fun volSharpeSortino() {
        val rs = listOf(0.01, -0.005, 0.002, 0.007, -0.003)
        val mean = (0.01 - 0.005 + 0.002 + 0.007 - 0.003) / 5
        var ss = 0.0
        for (r in rs) ss += (r - mean) * (r - mean)
        val wantVol = kotlin.math.sqrt(ss / 4) * kotlin.math.sqrt(252.0)
        assertEquals(wantVol, Perf.vol(rs), tol)

        val wantSharpe = (mean * 252 - 0.02) / wantVol
        assertEquals(wantSharpe, Perf.sharpe(rs, 0.02), tol)

        val rfDaily = 0.02 / 252
        var dss = 0.0
        for (r in rs) if (r < rfDaily) dss += (r - rfDaily) * (r - rfDaily)
        val wantDown = kotlin.math.sqrt(dss / rs.size) * kotlin.math.sqrt(252.0)
        assertEquals((mean * 252 - 0.02) / wantDown, Perf.sortino(rs, 0.02), tol)
    }

    /** TestVolEmptyAndSingle: vol/Sharpe of empty or single-point series → 0. */
    @Test fun volEmptyAndSingle() {
        assertEquals(0.0, Perf.vol(emptyList()), tol)
        assertEquals(0.0, Perf.vol(listOf(0.01)), tol)
        assertEquals(0.0, Perf.sharpe(emptyList(), 0.02), tol)
    }

    // ---- MaxDrawdown (perf_test.go: TestMaxDrawdown*) ----

    /** TestMaxDrawdown: 120 → 90 → −25 %. */
    @Test fun maxDrawdown() {
        val pts = listOf(
            p("2026-01-01", 100.0), p("2026-02-01", 120.0), p("2026-03-01", 90.0),
            p("2026-04-01", 100.0), p("2026-05-01", 125.0),
        )
        assertEquals(-0.25, Perf.maxDrawdown(pts, emptyList()), tol)
    }

    /** TestMaxDrawdownNotRecovered: 100 → 80 → −20 %. */
    @Test fun maxDrawdownNotRecovered() {
        val pts = listOf(p("2026-01-01", 100.0), p("2026-02-01", 80.0))
        assertEquals(-0.20, Perf.maxDrawdown(pts, emptyList()), tol)
    }

    /** TestMaxDrawdownReanchorsOnExactRetouch: retouching 120 re-anchors the peak,
     *  so the worst drawdown is the later 120 → 60 = −50 %, not 120 → 60 straddling
     *  a recovery. */
    @Test fun maxDrawdownReanchorsOnExactRetouch() {
        val pts = listOf(
            p("2026-01-01", 100.0), p("2026-02-01", 120.0), p("2026-03-01", 90.0),
            p("2026-04-01", 120.0), p("2026-05-01", 60.0), p("2026-06-01", 121.0),
        )
        assertEquals(-0.5, Perf.maxDrawdown(pts, emptyList()), tol)
    }

    /**
     * TestMaxDrawdownIgnoresWithdrawals (Go D49): a withdrawal lowers the value and loses nothing.
     * Half withdrawn on 06-03 with the rest flat, then -10 %: the drawdown is that -10 % (peak 06-03,
     * trough 06-04), never the -50 % the value shows.
     */
    @Test fun maxDrawdownIgnoresWithdrawals() {
        val pts = listOf(p("2026-06-01", 100.0), p("2026-06-02", 110.0), p("2026-06-03", 55.0), p("2026-06-04", 49.5))
        val flows = listOf(f("2026-06-03", -55.0))
        val m = Perf.compute(pts, flows, d("2026-06-01"), d("2026-06-04"), 0.0)
        assertEquals(-0.10, m.maxDrawdown!!, 1e-9)
    }

    /** TestTWRResumesAfterAnEmptySpell's drawdown: a sale and a re-entry are no fall (D49). */
    @Test fun maxDrawdownAcrossAnEmptySpell() {
        val pts = listOf(
            p("2026-03-02", 1000.0), p("2026-03-03", 0.0), p("2026-03-04", 0.0),
            p("2026-03-05", 500.0), p("2026-03-06", 550.0),
        )
        val flows = listOf(f("2026-03-03", -1100.0), f("2026-03-05", 500.0))
        val m = Perf.compute(pts, flows, d("2026-03-02"), d("2026-03-06"), 0.0)
        assertEquals(0.0, m.maxDrawdown!!, 1e-9)
    }

    /** Go TestSeriesTWRSaneWhenAWholeLineIsSoldOnADownDay's drawdown: the 110 -> 105 day, not -100 %. */
    @Test fun seriesDrawdownWhenAWholeLineIsSoldOnADownDay() {
        val (book, market) = downDaySaleBook()
        val m = Perf.metrics(book, market, referenceCcy = "EUR", from = d("2026-03-02"), to = d("2026-03-06"))
        assertEquals(105.0 / 110 - 1, m.maxDrawdown!!, 1e-9)
    }

    // ---- compute() assembly: degenerate & full ----

    /** A single point → every metric null (too few points). */
    @Test fun degenerateSinglePoint() {
        val m = Perf.compute(listOf(p("2026-01-01", 100.0)), emptyList(), d("2026-01-01"), d("2026-01-01"), 0.0)
        assertNull(m.twr); assertNull(m.xirr); assertNull(m.cagr)
        assertNull(m.volatility); assertNull(m.sharpe); assertNull(m.sortino); assertNull(m.maxDrawdown)
    }

    /** Short window (< 90 days, < 1 year): TWR present, annualized risk/CAGR null, XIRR null < 30 days. */
    @Test fun shortWindowHidesAnnualized() {
        val pts = listOf(p("2026-01-01", 100.0), p("2026-01-10", 110.0))
        val m = Perf.compute(pts, emptyList(), d("2026-01-01"), d("2026-01-10"), 0.0)
        assertNotNull(m.twr)
        assertNull("CAGR needs ≥365 days", m.cagr)
        assertNull("vol needs ≥90 days", m.volatility)
        assertNull("XIRR needs ≥30-day window", m.xirr)
    }

    // ---- Series builder: flow-neutralized TWR over a real ledger ----

    /**
     * Mirrors series_test.go TestSeriesOpeningBuyValuedAtMarket: A is bought at
     * market and held flat; B is onboarded mid-window at a stale cost (500) while
     * the market says 1000. The opening flow is the +1000 MARKET value, and TWR
     * stays ~0 (the cost→market gap is NOT fabricated as performance).
     */
    @Test fun seriesOpeningBuyValuedAtMarket() {
        var seq = 0
        fun tx(date: String, asset: String, kind: TxKind, qty: String, amt: String) = Tx(
            id = "tx-%04d".format(seq++), date = d(date), account = "cto", asset = asset,
            kind = kind, qty = BigDecimal(qty), amount = Money(BigDecimal(amt), "EUR"),
        )
        val accounts = mapOf("cto" to Account("cto", "CTO", "EUR", TaxRule.None))
        val assets = mapOf(
            "aa" to Asset("aa", AssetKind.SECURITY, "A", ccy = "EUR", group = "g"),
            "bb" to Asset("bb", AssetKind.SECURITY, "B", ccy = "EUR", group = "g"),
        )
        val txs = listOf(
            tx("2026-01-01", "aa", TxKind.buy, "10", "1000"),
            tx("2026-01-05", "bb", TxKind.buy, "10", "500"), // stale cost
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(
            prices = mapOf(
                "aa" to PriceSeries(listOf(PricePoint(d("2026-01-01"), 100.0))), // 10×100 flat
                "bb" to PriceSeries(listOf(PricePoint(d("2026-01-05"), 100.0))), // 10×100 at entry, flat
            ),
        )
        val series = SeriesBuilder(book, market, "EUR").build(d("2026-01-01"), d("2026-01-10"))
        // Exactly one external flow: B's entry at market value 1000 (not the 500 cost).
        assertEquals(1, series.flows.size)
        assertEquals(1000.0, series.flows[0].amount, 1e-2)
        // Everything flat at market → TWR ~0, not the +50 % the cost→market gap would fabricate.
        assertEquals(0.0, Perf.twr(series.points, series.flows), tol)
    }

    /**
     * Go TestSeriesTWRSaneWhenAWholeLineIsSoldOnADownDay (D50): bought 10 at 100, the close rises to
     * 110, the whole line is sold at the 105 close. The sale flow is the shares' market value at that
     * close (-1050) and leaves at the end of the day: TWR +5 %, not -100 %.
     */
    @Test fun seriesTwrSaneWhenAWholeLineIsSoldOnADownDay() {
        val (book, market) = downDaySaleBook()
        val m = Perf.metrics(book, market, referenceCcy = "EUR", from = d("2026-03-02"), to = d("2026-03-06"))
        assertEquals(0.05, m.twr!!, 1e-9)
    }

    private fun downDaySaleBook(): Pair<Book, MarketData> {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO Meridia", "EUR", TaxRule.None))
        val assets = mapOf("cw8" to Asset("cw8", AssetKind.SECURITY, "World", ticker = "CW8.PA", ccy = "EUR", group = "g"))
        val txs = listOf(
            tx("2026-03-02", "cto", "cw8", TxKind.buy, "10", eur("1000")),
            tx("2026-03-04", "cto", "cw8", TxKind.sell, "10", eur("1050")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(
            prices = mapOf(
                "cw8" to PriceSeries(
                    listOf(PricePoint(d("2026-03-02"), 100.0), PricePoint(d("2026-03-03"), 110.0), PricePoint(d("2026-03-04"), 105.0)),
                ),
            ),
        )
        return book to market
    }

    /**
     * Mirrors series_test.go TestSeriesPropertyRevaluationIsNotPerformance:
     * a property's +60000 re-statement is an adjustment flow, not a return → TWR ~0.
     */
    @Test fun seriesPropertyRevaluationIsNotPerformance() {
        var seq = 0
        fun stmt(date: String, amt: String) = Tx(
            id = "tx-%04d".format(seq++), date = d(date), account = "immo", asset = "house",
            kind = TxKind.statement, qty = BigDecimal.ZERO, amount = Money(BigDecimal(amt), "EUR"),
        )
        val accounts = mapOf("immo" to Account("immo", "Immo", "EUR", TaxRule.None))
        val assets = mapOf("house" to Asset("house", AssetKind.PROPERTY, "House", ccy = "EUR", group = "immo"))
        val txs = listOf(stmt("2026-01-01", "200000"), stmt("2026-03-01", "260000")).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val series = SeriesBuilder(book, MarketData(), "EUR").build(d("2026-01-01"), d("2026-06-05"))
        assertEquals(0.0, Perf.twr(series.points, series.flows), tol)
    }

    /**
     * Mirrors the series half of value_test.go TestPropertyPurchaseAndFirstEstimateCountOnce (D58):
     * bought for 90 on 03-01, estimated 100 on 03-02 and 150 on 03-03. The purchase day is worth its
     * cost (not 0, which read as a -100 % day), and the flows add up to the 150 declared: the 90
     * paid, then each estimate's change over the value carried before it.
     */
    @Test fun seriesCarriesBoughtPropertyAtCostUntilEstimated() {
        val accounts = mapOf("env" to Account("env", "Envelope", "EUR", TaxRule.Gains(BigDecimal("0.20"))))
        val assets = mapOf("property" to Asset("property", AssetKind.PROPERTY, "House", ccy = "EUR"))
        val txs = listOf(
            tx("2026-03-02", "env", "property", TxKind.statement, amount = eur("100")),
            tx("2026-03-01", "env", "property", TxKind.buy, "1", eur("90")),
            tx("2026-03-03", "env", "property", TxKind.statement, amount = eur("150")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val series = SeriesBuilder(book, MarketData(), "EUR").build(d("2026-02-28"), d("2026-03-03"))
        assertEquals(90.0, series.points[1].close, tol)
        assertEquals(150.0, series.points.last().close, tol)
        assertEquals(
            listOf(d("2026-03-01") to 90.0, d("2026-03-02") to 10.0, d("2026-03-03") to 50.0),
            series.flows.map { it.date to it.amount },
        )
        assertEquals(0.0, Perf.twr(series.points, series.flows), tol)
    }

    /**
     * The flow-neutralization integration test on the rich valuation fixture
     * (mirror of value_test.go / series_test.go `valuationBook`). The whole-book
     * series endpoint must match the Go gross at 2026-06-05 (479840), and the
     * collected "All" external flows must match TestSeriesExternalFlowsAllScope.
     */
    @Test fun seriesAllScopeFlowsAndEndpointMatchGo() {
        val (book, market) = valuationBook()
        val series = SeriesBuilder(book, market, "EUR").build(d("2026-01-01"), d("2026-06-05"))
        // Endpoint gross == Valuator.value gross (golden 479840).
        assertEquals(479840.0, series.points.last().close, 0.01)
        // Go TestSeriesExternalFlowsAllScope flows: every trade is a flow (D29), valued at
        // its cash amount here since no quote exists before 03-20.
        val want = listOf(
            "2026-01-05" to 12000.0, // livret cash adoption, D8
            "2026-01-10" to 10000.0, // pea deposit
            "2026-01-15" to 5000.0,  // pea buy
            "2026-01-20" to 1100.0,  // cto buy
            "2026-02-15" to 2750.0,  // pea buy
            "2026-03-15" to -1800.0, // pea sell
            "2026-06-01" to 50000.0, // maison re-base
        )
        assertEquals(want.size, series.flows.size)
        for (i in want.indices) {
            assertEquals(d(want[i].first), series.flows[i].date)
            assertEquals(want[i].second, series.flows[i].amount, 0.01)
        }
    }

    /**
     * Go TestFeeWeighsOnPerformanceWithoutCash: a fee is capital that enters the
     * envelope and buys nothing - a positive flow with no value against it, so it
     * reads as a loss of exactly the fee (D29). Flows: +10000 the buy, +20 the fee;
     * the value never moves (flat quote), so TWR = 10000/10020 − 1.
     */
    @Test fun feeWeighsOnPerformanceWithoutCash() {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO", "EUR", TaxRule.None))
        val assets = mapOf("cw8" to Asset("cw8", AssetKind.SECURITY, "CW8", ccy = "EUR", group = "g"))
        val txs = listOf(
            tx("2026-01-10", "cto", "cw8", TxKind.buy, "100", eur("10000")),
            tx("2026-01-15", "cto", "cw8", TxKind.fee, amount = eur("20")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(prices = mapOf("cw8" to PriceSeries(listOf(PricePoint(d("2026-01-10"), 100.0)))))
        val series = SeriesBuilder(book, market, "EUR").build(d("2026-01-01"), d("2026-01-20"))
        assertEquals(2, series.flows.size)
        assertEquals(10000.0, series.flows[0].amount, 0.01)
        assertEquals(20.0, series.flows[1].amount, 0.01)
        assertEquals(10000.0 / 10020 - 1, Perf.twr(series.points, series.flows), tol)
    }

    /**
     * Go TestDividendLeavesPocketNetOfWithholding: an automatic dividend leaves the
     * pocket as a negative flow, net of withholding tax, and never lands on the
     * declared cash (D29). Whole-book deviation from the Go PEA-scoped −25.5: the
     * CTO also holds 2 shares on the ex-date and adds its own −2×2×0.85 = −3.4.
     */
    @Test fun dividendLeavesPocketNetOfWithholding() {
        val (book, market) = valuationBook()
        val cw8 = book.assets.getValue("cw8").copy(withholding = 0.15)
        val book2 = book.copy(assets = book.assets + ("cw8" to cw8))
        val withDiv = market.copy(dividends = mapOf("cw8" to listOf(DividendEvent(d("2026-03-01"), 2.0))))
        val series = SeriesBuilder(book2, withDiv, "EUR").build(d("2026-01-01"), d("2026-06-05"))
        val divFlows = series.flows.filter { it.date == d("2026-03-01") }.map { it.amount }
        assertEquals(2, divFlows.size)
        assertEquals(-25.5, divFlows[0], 0.01) // PEA: 15 shares × 2 × (1 − 0.15)
        assertEquals(-3.4, divFlows[1], 0.01) // CTO: 2 shares × 2 × (1 − 0.15)
    }

    /**
     * Go TestSeriesAutoDividendGoesToThePreviousCloseHolders (D53): the dividend of an ex-date
     * belongs to the shares held at the previous close. A share bought ON the ex-date is bought
     * without its coupon, and a share sold that day still collects it. `aa`: 10 held the day
     * before, 5 more bought on the ex-date, so 10 x 2; `bb`: 4 held, all sold on the ex-date, so
     * 4 x 3.
     */
    @Test fun autoDividendGoesToThePreviousCloseHolders() {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO Meridia", "EUR", TaxRule.None))
        val assets = mapOf(
            "aa" to Asset("aa", AssetKind.SECURITY, "aa", ccy = "EUR", group = "g"),
            "bb" to Asset("bb", AssetKind.SECURITY, "bb", ccy = "EUR", group = "g"),
        )
        val txs = listOf(
            tx("2026-03-02", "cto", "aa", TxKind.buy, "10", eur("1000")),
            tx("2026-03-04", "cto", "aa", TxKind.buy, "5", eur("490")),
            tx("2026-03-02", "cto", "bb", TxKind.buy, "4", eur("400")),
            tx("2026-03-04", "cto", "bb", TxKind.sell, "4", eur("388")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val ex = d("2026-03-04")
        val market = MarketData(
            dividends = mapOf("aa" to listOf(DividendEvent(ex, 2.0)), "bb" to listOf(DividendEvent(ex, 3.0))),
        )
        val series = SeriesBuilder(book, market, "EUR").build(d("2026-03-01"), d("2026-03-05"))
        val coupons = series.flows.filter { it.date == ex && it.amount < 0 && it.amount > -50 }.map { it.amount }
        assertEquals(listOf(-20.0, -12.0), coupons.sorted()) // aa 10 x 2, bb 4 x 3
    }

    /**
     * Go TestSeriesManualDividendSilencesOnlyItsEnvelope (D53): a dividend typed by hand (a broker
     * statement booking its coupon, paid later) replaces the automatic ones of ITS (account, asset)
     * pair only. The same fund held in another envelope keeps its automatic coupons; silencing them
     * made every ex-date there read as a price fall with no income against it.
     */
    @Test fun manualDividendSilencesOnlyItsEnvelope() {
        nextSeq = 0
        val accounts = mapOf(
            "cto" to Account("cto", "cto", "EUR", TaxRule.None),
            "pea" to Account("pea", "pea", "EUR", TaxRule.None),
        )
        val assets = mapOf("vt" to Asset("vt", AssetKind.SECURITY, "World", ccy = "EUR", group = "g"))
        val txs = listOf(
            tx("2026-03-02", "cto", "vt", TxKind.buy, "10", eur("1000")),
            tx("2026-03-02", "pea", "vt", TxKind.buy, "10", eur("1000")),
            tx("2026-03-10", "cto", "vt", TxKind.dividend, amount = eur("10")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(dividends = mapOf("vt" to listOf(DividendEvent(d("2026-03-04"), 1.0))))
        val series = SeriesBuilder(book, market, "EUR").build(d("2026-03-01"), d("2026-03-12"))
        val coupons = series.flows.filter { it.amount < 0 }
        assertEquals("one coupon per envelope, never twice", 2, coupons.size)
        assertEquals(d("2026-03-04"), coupons[0].date) // pea, automatic
        assertEquals(-10.0, coupons[0].amount, 1e-9)
        assertEquals(d("2026-03-10"), coupons[1].date) // cto, by hand
        assertEquals(-10.0, coupons[1].amount, 1e-9)
        assertEquals(-20.0, coupons.sumOf { it.amount }, 1e-9)
    }

    /**
     * A fee whose (account, asset) pair does not resolve - a custody or account charge naming no
     * asset, or an orphaned reference left behind by an asset-del - belongs to the ENVELOPE: it is
     * capital that entered and bought nothing, and it weighs on the whole account (Go `series.go`
     * `case domain.Fee`, f86f4f1). In the whole-book scope it reads exactly like a fee on a held
     * asset, so all three cross the boundary.
     */
    @Test fun feeWithoutAssetPairWeighsOnTheEnvelope() {
        val (book, flows) = flowsWithOrphans(TxKind.fee)
        assertEquals(4, flows.size)
        assertEquals(1000.0, flows[0].amount, 0.01) // the buy
        assertEquals(20.0, flows[1].amount, 0.01) // on the held asset
        assertEquals(20.0, flows[2].amount, 0.01) // naming no asset
        assertEquals(20.0, flows[3].amount, 0.01) // naming an asset deleted since
        assertEquals(3, book.txs.values.count { it.kind == TxKind.fee })
    }

    /** Same pair() guard for manual dividends: no resolvable asset, no flow. */
    @Test fun dividendWithoutAssetPairEmitsNoFlow() {
        val (book, flows) = flowsWithOrphans(TxKind.dividend)
        assertEquals(2, flows.size)
        assertEquals(1000.0, flows[0].amount, 0.01) // the buy
        assertEquals(-20.0, flows[1].amount, 0.01) // the well-formed dividend leaves the pocket
        assertEquals(3, book.txs.values.count { it.kind == TxKind.dividend })
    }

    /** One buy, then a [kind] on the held asset, on no asset, and on a deleted asset. */
    private fun flowsWithOrphans(kind: TxKind): Pair<Book, List<Flow>> {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO", "EUR", TaxRule.None))
        val assets = mapOf("aa" to Asset("aa", AssetKind.SECURITY, "A", ccy = "EUR", group = "g"))
        val txs = listOf(
            tx("2026-01-02", "cto", "aa", TxKind.buy, "10", eur("1000")),
            tx("2026-01-03", "cto", "aa", kind, amount = eur("20")),
            tx("2026-01-04", "cto", null, kind, amount = eur("20")),
            tx("2026-01-05", "cto", "ghost", kind, amount = eur("20")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val series = SeriesBuilder(book, MarketData(), "EUR").build(d("2026-01-01"), d("2026-01-10"))
        return book to series.flows
    }

    // ---- same-day ordering and quantity replay (Go D39, D41) ----

    /**
     * The invariant [Valuator] and [SeriesBuilder] share: the last point of a series is what the
     * valuation reports at that date. The named tests below pin the conventions; `EndpointFuzzTest`
     * pins the agreement itself over randomized ledgers.
     */
    private fun endpointEquality(book: Book, market: MarketData, from: LocalDate, at: LocalDate) {
        val want = Valuator.value(book, market, referenceCcy = "EUR", at = at).gross
        val got = SeriesBuilder(book, market, "EUR").build(from, at).points.last().close
        assertEquals("Valuator and series disagree on the endpoint", want, got, 0.01)
    }

    /**
     * Go TestSameDayCashStatementSupersedesDeposit (D39): a deposit typed AFTER a same-day cash
     * statement is already inside the declared balance - the statement declares the account's whole
     * cash at that date. Replaying in plain (date, id) order counted it twice: 12500 in the series
     * against the valuation's 12000. Side benefit of the fix: the flows add up to the declared
     * balance again (500 deposited plus an 11500 adoption), where 500 of contribution used to read
     * as performance.
     */
    @Test fun sameDayCashStatementSupersedesDeposit() {
        nextSeq = 0
        val accounts = mapOf("livret" to Account("livret", "Livret", "EUR", TaxRule.None))
        val txs = listOf(
            tx("2026-01-05", "livret", null, TxKind.statement, amount = eur("12000")),
            tx("2026-01-05", "livret", null, TxKind.deposit, amount = eur("500")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, txs = txs, config = mapOf("currency" to "EUR"))
        val from = d("2026-01-01")
        val at = d("2026-01-10")
        val series = SeriesBuilder(book, MarketData(), "EUR").build(from, at)
        assertEquals(12000.0, series.points.last().close, 0.01)
        assertEquals(12000.0, series.flows.sumOf { it.amount }, 0.01)
        endpointEquality(book, MarketData(), from, at)
    }

    /**
     * Go TestSameDayBuyIsInsideTheStatement (D39): a security statement declares the pair's TOTAL
     * value at its date, so a buy typed the same day is inside it. Scaling the statement per share
     * against the pre-buy quantity doubled the position - 2200 against the valuation's 1100.
     */
    @Test fun sameDayBuyIsInsideTheStatement() {
        nextSeq = 0
        val accounts = mapOf("pee" to Account("pee", "PEE", "EUR", TaxRule.None))
        val assets = mapOf("fcpe" to Asset("fcpe", AssetKind.SECURITY, "FCPE", ccy = "EUR", group = "g"))
        val txs = listOf(
            tx("2026-01-10", "pee", "fcpe", TxKind.buy, "10", eur("1000")),
            tx("2026-02-01", "pee", "fcpe", TxKind.statement, amount = eur("1100")),
            tx("2026-02-01", "pee", "fcpe", TxKind.buy, "10", eur("1100")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val from = d("2026-01-01")
        val at = d("2026-03-01")
        val series = SeriesBuilder(book, MarketData(), "EUR").build(from, at)
        assertEquals(1100.0, series.points.last().close, 0.01)
        endpointEquality(book, MarketData(), from, at)
    }

    /**
     * Go TestStatementOrderingIsPerDayOnly (D39): the rule is per DAY. A statement of the 5th still
     * anchors the deposit of the 10th, which lands on top of the declared balance.
     */
    @Test fun statementOrderingIsPerDayOnly() {
        nextSeq = 0
        val accounts = mapOf("livret" to Account("livret", "Livret", "EUR", TaxRule.None))
        val txs = listOf(
            tx("2026-01-05", "livret", null, TxKind.statement, amount = eur("12000")),
            tx("2026-01-10", "livret", null, TxKind.deposit, amount = eur("500")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, txs = txs, config = mapOf("currency" to "EUR"))
        // A window opening after both records must still replay them in order.
        val from = d("2026-02-01")
        val at = d("2026-02-10")
        val series = SeriesBuilder(book, MarketData(), "EUR").build(from, at)
        assertEquals(12500.0, series.points.last().close, 0.01)
        endpointEquality(book, MarketData(), from, at)
    }

    /**
     * Go TestSellBeforeItsCoveringBuyNetsOut (D41): an intraday round trip typed sell-first (the
     * sell carries the lower id, because it was entered first) must net out. The walker clamped the
     * position at every sell, so the sell vanished and the buy alone was valued: 9 shares where the
     * holdings replay - and therefore the valuation - reads 1.
     */
    @Test fun sellBeforeItsCoveringBuyNetsOut() {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO", "EUR", TaxRule.None))
        val assets = mapOf("x" to Asset("x", AssetKind.SECURITY, "X", ccy = "EUR", group = "g"))
        val txs = listOf(
            tx("2026-02-03", "cto", "x", TxKind.sell, "8", eur("192")),
            tx("2026-02-03", "cto", "x", TxKind.buy, "9", eur("216")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(prices = mapOf("x" to PriceSeries(listOf(PricePoint(d("2026-02-02"), 24.0)))))
        val from = d("2026-02-01")
        val at = d("2026-02-10")
        val series = SeriesBuilder(book, market, "EUR").build(from, at)
        assertEquals(24.0, series.points.last().close, 0.01) // one share left, not nine
        endpointEquality(book, market, from, at)
    }

    /**
     * Go TestTradeWithNoAssetStillFeedsTheEnvelopeBasis (D41): a trade whose asset cell is empty (a
     * CSV import can write one) or whose asset was deleted still moved capital across the envelope.
     * The walker dropped it while `Valuer.accountBasis` counts it. Android's series is gross-only,
     * so what it can pin is the flow: the Go reference also pins the envelope tax the two engines
     * used to split.
     */
    @Test fun tradeWithNoAssetStillCrossesTheEnvelope() {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO", "EUR", TaxRule.Gains(BigDecimal("0.314"))))
        val txs = listOf(
            tx("2026-02-01", "cto", null, TxKind.deposit, amount = eur("700")),
            tx("2026-02-03", "cto", null, TxKind.sell, "8", eur("500")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, txs = txs, config = mapOf("currency" to "EUR"))
        val from = d("2026-01-01")
        val at = d("2026-02-10")
        val series = SeriesBuilder(book, MarketData(), "EUR").build(from, at)
        assertEquals(2, series.flows.size)
        assertEquals(700.0, series.flows[0].amount, 0.01) // the deposit
        assertEquals(-500.0, series.flows[1].amount, 0.01) // the trade naming no asset
        endpointEquality(book, MarketData(), from, at)
    }

    /**
     * Metrics over the rich fixture, starting at the earliest tx (V0 > 0, the
     * property statement 400000) and running > 365 days so risk and CAGR appear.
     * Cross-checked: TWR equals Perf.twr over the same series, XIRR is defined.
     */
    @Test fun metricsOverFixture() {
        val (book, market) = valuationBook()
        val from = d("2026-01-01") // earliest tx → V0 = 400000 > 0
        val to = d("2027-01-05") // > 365 calendar days, prices forward-fill past 06-05
        val m = Perf.metrics(book, market, referenceCcy = "EUR", from = from, to = to)
        // V0 > 0 and ≥ 365 / ≥ 90 days → every figure present.
        assertNotNull(m.twr); assertNotNull(m.xirr); assertNotNull(m.cagr)
        assertNotNull(m.volatility); assertNotNull(m.sharpe); assertNotNull(m.sortino)
        assertNotNull(m.maxDrawdown)
        // TWR is internally consistent with the series builder it wraps.
        val series = SeriesBuilder(book, market, "EUR").build(from, to)
        assertEquals(Perf.twr(series.points, series.flows), m.twr!!, tol)
        // maxDrawdown is non-positive.
        assertTrue(m.maxDrawdown!! <= 0.0)
    }

    /**
     * Go TestReportInceptionIsTheFirstHolding (D52): a scope's series starts with the book's first
     * record, so a line bought later arrives with zeros in front. The track record starts with the
     * first holding: 500 empty days, then sixty days of a ramp bought on 2026-05-16, measured since
     * 2026-05-16 (60 days, no CAGR, no risk figures, TWR 0.06). The flow that bought it is part of
     * the first value: it must not reach XIRR a second time.
     */
    @Test fun inceptionIsTheFirstHolding() {
        val start = d("2025-01-01")
        val pts = mutableListOf<PricePoint>()
        for (i in 0 until 500) pts += PricePoint(start.plusDays(i.toLong()), 0.0)
        val bought = start.plusDays(500)
        assertEquals(d("2026-05-16"), bought)
        for (i in 0..60) pts += PricePoint(bought.plusDays(i.toLong()), 100.0 + 0.1 * i + (i % 3))
        val evalTo = bought.plusDays(60)
        val flows = listOf(Flow(bought, 100.0))

        val m = Perf.compute(pts, flows, start, evalTo, 0.0)
        assertEquals(bought, m.from)
        assertNull("60 days annualized", m.cagr)
        assertNull(m.volatility); assertNull(m.sharpe); assertNull(m.sortino)
        assertEquals(0.06, m.twr!!, 1e-9)
        // 100 in on 05-16, 106 out on 07-15: the buy flow is inside the first value.
        assertEquals(1.06.pow(365.25 / 60) - 1, m.xirr!!, xirrTol)
    }

    /**
     * A window opening before any holding (V0 = 0) measures from the first holding (Go D52): the
     * figures are those of the window that opens on that day, XIRR included (it needs a positive
     * opening value, which the zeros in front used to deny it).
     */
    @Test fun metricsZeroOpeningValueStartsAtTheFirstHolding() {
        val (book, market) = valuationBook()
        val m = Perf.metrics(book, market, referenceCcy = "EUR", from = d("2025-06-14"), to = d("2026-06-14"))
        val held = Perf.metrics(book, market, referenceCcy = "EUR", from = d("2026-01-01"), to = d("2026-06-14"))
        assertEquals(d("2026-01-01"), m.from) // the property statement, the book's first holding
        assertNotNull(m.xirr)
        assertEquals(held.twr!!, m.twr!!, 1e-12)
        assertEquals(held.xirr!!, m.xirr!!, 1e-12)
        assertEquals(held.maxDrawdown!!, m.maxDrawdown!!, 1e-12)
    }

    /** risk-free rate read from book.config["risk-free"]: "2.4%" → 0.024. */
    @Test fun riskFreeFromConfig() {
        assertEquals(0.024, Perf.riskFreeFromConfig(mapOf("risk-free" to "2.4%")), tol)
        assertEquals(0.024, Perf.riskFreeFromConfig(mapOf("risk-free" to "2.4")), tol)
        assertEquals(0.0, Perf.riskFreeFromConfig(emptyMap()), tol)
    }

    // ---- fixture (mirror of ValuatorTest.valuationBook) ----

    private var nextSeq = 0
    private fun eur(s: String) = Money(BigDecimal(s), "EUR")
    private fun tx(date: String, account: String, asset: String?, kind: TxKind, qty: String = "0", amount: Money) =
        Tx(id = "tx-%04d".format(nextSeq++), date = d(date), account = account, asset = asset,
            kind = kind, qty = BigDecimal(qty), amount = amount)

    private fun valuationBook(): Pair<Book, MarketData> {
        nextSeq = 0
        val accounts = listOf(
            Account("pea", "PEA", "EUR", TaxRule.Gains(BigDecimal("0.172"))),
            Account("cto", "CTO", "EUR", TaxRule.Gains(BigDecimal("0.30"))),
            Account("livret", "Livret", "EUR", TaxRule.None),
            Account("immo", "Immo", "EUR", TaxRule.Gains(BigDecimal("0.30"))),
        ).associateBy { it.id }
        val assets = listOf(
            Asset("cw8", AssetKind.SECURITY, "CW8", ticker = "CW8.PA", ccy = "EUR", group = "actions/monde"),
            Asset("maison", AssetKind.PROPERTY, "Maison à Rénover", ccy = "EUR", group = "immo"),
        ).associateBy { it.id }
        val txs = listOf(
            tx("2026-01-10", "pea", null, TxKind.deposit, amount = eur("10000")),
            tx("2026-01-15", "pea", "cw8", TxKind.buy, "10", eur("5000")),
            tx("2026-02-15", "pea", "cw8", TxKind.buy, "5", eur("2750")),
            tx("2026-03-15", "pea", "cw8", TxKind.sell, "3", eur("1800")),
            tx("2026-01-20", "cto", "cw8", TxKind.buy, "2", eur("1100")),
            tx("2026-01-05", "livret", null, TxKind.statement, amount = eur("12000")),
            tx("2026-01-01", "immo", "maison", TxKind.statement, amount = eur("400000")),
            tx("2026-06-01", "immo", "maison", TxKind.statement, amount = eur("450000")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(
            prices = mapOf(
                "cw8" to PriceSeries(listOf(PricePoint(d("2026-03-20"), 540.0), PricePoint(d("2026-06-05"), 560.0))),
            ),
        )
        return book to market
    }
}
