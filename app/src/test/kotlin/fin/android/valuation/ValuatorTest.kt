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
import fin.android.format.Ledger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Parity tests for the valuation layer: each Go `value_test.go` case rebuilt with
 * the same Book and price overrides, asserting the same Gross/Tax/Net (tolerance 0.01).
 * The Go fixture (`valuationBook`) is reproduced in [valuationBook] below.
 */
class ValuatorTest {
    private val tol = 0.01

    private fun d(s: String) = LocalDate.parse(s)
    private fun eur(s: String) = Money(BigDecimal(s), "EUR")

    private var nextSeq = 0
    /** Stable, date-monotonic id so (date, id) sort matches insertion intent. */
    private fun tx(
        date: String, account: String, asset: String?, kind: TxKind,
        qty: String = "0", amount: Money,
    ) = Tx(
        id = "tx-%04d".format(nextSeq++),
        date = d(date),
        account = account,
        asset = asset,
        kind = kind,
        qty = BigDecimal(qty),
        amount = amount,
    )

    /**
     * Mirror of Go's `valuationBook`:
     *   PEA (gains:17.2%, cash tracked via deposit), CTO (gains:30%, cash NOT tracked),
     *   Livret (none, cash statement 12000), Immo (gains:30%) with a property "maison"
     *   holding two statements (400000 on Jan 1, 450000 on Jun 1).
     *   CW8 (security, group actions/monde): pea buys 10 then 5, sells 3 → 12; cto buys 2.
     *   Price series: 540 on 2026-03-20, 560 on 2026-06-05.
     */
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
                "cw8" to PriceSeries(
                    listOf(PricePoint(d("2026-03-20"), 540.0), PricePoint(d("2026-06-05"), 560.0)),
                ),
            ),
        )
        return book to market
    }

    private fun withTx(book: Book, vararg extra: Tx): Book {
        val merged = LinkedHashMap(book.txs)
        for (t in extra) merged[t.id] = t
        return book.copy(txs = merged)
    }

    // ---- Ported Go cases ----

    /**
     * TestValueAll (gains-taxed PEA security + declared cash, gains CTO, none Livret, gains property).
     *   PEA: 12×560 = 6720 ; declared cash = the 10000 deposit, untouched by the trades (D29)
     *   CTO: 2×560 = 1120 ; Livret: 12000 ; Maison: 450000
     *   gross = 6720+10000+1120+12000+450000 = 479840
     *   Exact tax: PEA gains:17.2% base (5000+2750−1800)+10000 = 15950, value 16720 → 770×0.172 = 132.44
     *              CTO gains:30% base 1100 (buys−sells), value 1120 → 20×0.30 = 6
     *              Livret none → 0 ; Immo gains:30% base 400000, value 450000 → 50000×0.30 = 15000
     *   tax = 132.44 + 6 + 15000 = 15138.44
     */
    @Test fun valueAll() {
        val (book, market) = valuationBook()
        val v = Valuator.value(book, market, at = d("2026-06-05"))
        assertEquals(479840.0, v.gross, tol)
        assertEquals(132.44 + 6 + 15000, v.tax, tol)
        assertEquals(v.gross - v.tax, v.net, tol)
        // Per-line breakdown tax diverges from the exact envelope total → taxNote set.
        assertNotNull("taxNote expected (per-line approx ≠ envelope)", v.taxNote)
        val labels = v.lines.map { it.label }.toSet()
        for (want in listOf("actions", "immo", "cash")) {
            assertTrue("line $want absent in $labels", want in labels)
        }
    }

    /**
     * A price override prices this one valuation and nothing else - the extended-hours print of
     * `Quotes.refreshExtended`, shown but never stored (mirrors Go's `WithPriceOverrides`).
     * CW8 forced to 600 instead of its 560 close: 14 shares held, so gross rises by 14 × 40 = 560,
     * and the envelope taxes follow the value the holder is actually shown.
     *   PEA 12×600 + 10000 cash = 17200, base 15950 → 1250 × 0.172 = 215
     *   CTO 2×600 = 1200, base 1100 → 100 × 0.30 = 30 ; Immo unchanged at 15000
     */
    @Test fun aPriceOverridePricesThisValuationOnly() {
        val (book, market) = valuationBook()
        val v = Valuator.value(book, market, at = d("2026-06-05"), priceOverrides = mapOf("cw8" to 600.0))
        assertEquals(480400.0, v.gross, tol)
        assertEquals(215.0 + 30 + 15000, v.tax, tol)

        // Nothing was persisted: the same call without the override is the untouched valuation.
        assertEquals(479840.0, Valuator.value(book, market, at = d("2026-06-05")).gross, tol)
        assertEquals(560.0, market.prices["cw8"]!!.points.last().close, 0.0)
    }

    /**
     * TestValueAtEarlierDate: at 2026-03-21 the forward-filled close is 540 (Mar 20),
     * the property uses its first statement (400000).
     *   PEA 12×540=6480, declared cash 10000 ; CTO 2×540=1080 ; livret 12000 ; maison 400000
     */
    @Test fun valueAtEarlierDate() {
        val (book, market) = valuationBook()
        val v = Valuator.value(book, market, at = d("2026-03-21"))
        assertEquals(6480.0 + 10000 + 1080 + 12000 + 400000, v.gross, tol)
    }

    /**
     * TestValueOtherCurrency: reference USD with EUR→USD = 1.10. Only the PEA scope in Go,
     * but here value() is whole-book; we check the PEA envelope line in USD instead.
     *   PEA gross (EUR) = 6720 + 10000 = 16720 → ×1.10 = 18392 (USD).
     * fx[EUR] = value of 1 EUR in USD = 1.10 (Converter crosses via USD).
     */
    @Test fun valueOtherCurrency() {
        val (book, market) = valuationBook()
        val withFx = market.copy(fx = mapOf("EUR" to PriceSeries(listOf(PricePoint(d("2026-01-01"), 1.10)))))
        val v = Valuator.value(book, withFx, referenceCcy = "USD", at = d("2026-06-05"), byGroup = false)
        val pea = v.lines.first { it.label == "PEA" }
        assertEquals((6720.0 + 10000) * 1.10, pea.gross, tol)
        assertEquals("USD", v.referenceCcy)
    }

    /**
     * Display-currency override: the same all-EUR book valued in EUR vs USD with 1 EUR = 1.20 USD.
     * The whole-book gross in USD must equal the EUR gross × 1.20 (a flat-FX book scales exactly).
     */
    @Test fun displayCurrencyOverrideScalesValue() {
        val (book, market) = valuationBook()
        val withFx = market.copy(fx = mapOf("EUR" to PriceSeries(listOf(PricePoint(d("2026-01-01"), 1.20)))))
        val eur = Valuator.value(book, withFx, referenceCcy = "EUR", at = d("2026-06-05"))
        val usd = Valuator.value(book, withFx, referenceCcy = "USD", at = d("2026-06-05"))
        assertEquals("EUR", eur.referenceCcy)
        assertEquals("USD", usd.referenceCcy)
        assertEquals(eur.gross * 1.20, usd.gross, eur.gross * 1.20 * 1e-9)
    }

    /**
     * Income never lands on the declared cash (D29): a Yahoo dividend, like a manual one,
     * leaves the pocket as a negative flow, so the valuation is positions + what was declared.
     */
    @Test fun valueAutoDividends() {
        val (book, market) = valuationBook()
        val withDiv = market.copy(dividends = mapOf("cw8" to listOf(DividendEvent(d("2026-03-01"), 2.0))))
        val v = Valuator.value(withTx(book), withDiv, at = d("2026-06-05"), byGroup = false)
        assertEquals(6720.0 + 10000, v.lines.first { it.label == "PEA" }.gross, tol)

        val book2 = withTx(book, tx("2026-03-02", "pea", "cw8", TxKind.dividend, amount = eur("25")))
        val v2 = Valuator.value(book2, withDiv, at = d("2026-06-05"), byGroup = false)
        assertEquals(6720.0 + 10000, v2.lines.first { it.label == "PEA" }.gross, tol)
    }

    /** A withholding rate no longer changes the valuation: it only nets the dividend flow. */
    @Test fun withholdingDoesNotChangeValuation() {
        val (book, market) = valuationBook()
        val cw8 = book.assets.getValue("cw8").copy(withholding = 0.15)
        val book2 = book.copy(assets = book.assets + ("cw8" to cw8))
        val withDiv = market.copy(dividends = mapOf("cw8" to listOf(DividendEvent(d("2026-03-01"), 2.0))))
        val v = Valuator.value(book2, withDiv, at = d("2026-06-05"), byGroup = false)
        assertEquals(6720.0 + 10000, v.lines.first { it.label == "PEA" }.gross, tol)
    }

    /**
     * TestPropertyWithBuyNotDoubleCounted: a buy recorded on the property (e.g. notary)
     * must not value it twice - it stays valued by its statements (450000).
     */
    @Test fun propertyWithBuyNotDoubleCounted() {
        val (book, market) = valuationBook()
        val book2 = withTx(book, tx("2026-01-01", "immo", "maison", TxKind.buy, "1", eur("400000")))
        val v = Valuator.value(book2, market, at = d("2026-06-05"), byGroup = false)
        assertEquals(450000.0, v.lines.first { it.label == "Immo" }.gross, tol)
    }

    /**
     * TestEnvelopeGainIgnoresDeclaredCash: the declared cash cancels out of
     * gross − basis, so an over-withdrawal changes the gross but not the taxable gain (D29).
     *   cash = 10000 − 15000 = −5000 ; cw8 PEA = 12×560 = 6720 ; gross = 1720
     *   base = (5000+2750−1800) − 5000 = 950 ; gain = 770 → tax = 132.44, as without it.
     */
    @Test fun envelopeGainIgnoresDeclaredCash() {
        val (book, market) = valuationBook()
        val book2 = withTx(book, tx("2026-04-01", "pea", null, TxKind.withdraw, amount = eur("15000")))
        val v = Valuator.value(book2, market, at = d("2026-06-05"), byGroup = false)
        val pea = v.lines.first { it.label == "PEA" }
        assertEquals(1720.0, pea.gross, tol)
        assertEquals(132.44 + 6 + 15000, v.tax, tol)
    }

    /**
     * TestNegativeEnvelopeBasisClamped: an envelope emptied of more cash than it ever
     * held, with no position left, keeps its basis clamped at zero rather than taxing a loss.
     *   basis = (5000+2750−1800−6600) + (10000−15000) = −5650 → clamped to 0
     *   gross = 0 (no shares left) − 5000 (cash) = −5000 ; gain < 0 → PEA tax 0.
     */
    @Test fun negativeEnvelopeBasisClamped() {
        val (book, market) = valuationBook()
        val book2 = withTx(
            book,
            tx("2026-04-01", "pea", "cw8", TxKind.sell, "12", eur("6600")),
            tx("2026-04-02", "pea", null, TxKind.withdraw, amount = eur("15000")),
        )
        val v = Valuator.value(book2, market, at = d("2026-06-05"), byGroup = false)
        assertEquals(-5000.0, v.lines.first { it.label == "PEA" }.gross, tol)
        // PEA owes nothing; only CTO (6) and Immo (15000) are still taxed.
        assertEquals(6.0 + 15000, v.tax, tol)
    }

    /**
     * TestValueLinesByAccount: byGroup=false → one line per envelope carrying positions AND cash.
     *   PEA = 6720 + 10000 ; CTO = 1120 ; Livret = 12000 ; Immo = 450000 ; total 479840.
     */
    @Test fun valueLinesByAccount() {
        val (book, market) = valuationBook()
        val v = Valuator.value(book, market, at = d("2026-06-05"), byGroup = false)
        val got = v.lines.associate { it.label to it.gross }
        assertEquals(6720.0 + 10000, got.getValue("PEA"), tol)
        assertEquals(1120.0, got.getValue("CTO"), tol)
        assertEquals(12000.0, got.getValue("Livret"), tol)
        assertEquals(450000.0, got.getValue("Immo"), tol)
        assertEquals(479840.0, v.gross, tol)
    }

    /**
     * A cash-only / none-taxed account contributes its balance untaxed.
     * Livret line (none) → gross 12000, tax 0.
     */
    @Test fun noneAccountIsUntaxed() {
        val (book, market) = valuationBook()
        val v = Valuator.value(book, market, at = d("2026-06-05"), byGroup = false)
        val livret = v.lines.first { it.label == "Livret" }
        assertEquals(12000.0, livret.gross, tol)
        assertEquals(0.0, livret.tax, tol)
    }

    /** A value-taxed (PER-like) envelope taxes the whole value, not the gain. */
    @Test fun valueTaxedEnvelope() {
        nextSeq = 0
        val accounts = mapOf(
            "per" to Account("per", "PER", "EUR", TaxRule.Value(BigDecimal("0.30"))),
        )
        val assets = mapOf(
            "cw8" to Asset("cw8", AssetKind.SECURITY, "CW8", ccy = "EUR", group = "actions"),
        )
        val txs = listOf(
            tx("2026-01-10", "per", null, TxKind.deposit, amount = eur("10000")),
            tx("2026-01-15", "per", "cw8", TxKind.buy, "10", eur("5000")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData(prices = mapOf("cw8" to PriceSeries(listOf(PricePoint(d("2026-06-01"), 600.0)))))
        val v = Valuator.value(book, market, at = d("2026-06-05"))
        // security 10×600 = 6000 ; declared cash 10000 (the buy does not spend it) ; gross = 16000.
        assertEquals(16000.0, v.gross, tol)
        // value:30% taxes the whole value → 16000 × 0.30 = 4800. Per-line == envelope → no note.
        assertEquals(4800.0, v.tax, tol)
        assertNull(v.taxNote)
    }

    /**
     * A held security with no price and no statement is valued at its cost basis
     * (mirrors Go `positionValue`): a bought position is never worth 0 just because
     * nothing observed it yet, or the buy itself would read as a loss.
     */
    @Test fun missingPriceFallsBackToCostBasis() {
        nextSeq = 0
        val accounts = mapOf("cto" to Account("cto", "CTO", "EUR", TaxRule.None))
        val assets = mapOf("xyz" to Asset("xyz", AssetKind.SECURITY, "XYZ", ccy = "EUR", group = "actions"))
        val txs = listOf(tx("2026-01-15", "cto", "xyz", TxKind.buy, "10", eur("5000")))
            .associateBy { it.id }
        val book = Book(accounts = accounts, assets = assets, txs = txs)
        val v = Valuator.value(book, MarketData(), at = d("2026-06-05"))
        assertEquals(5000.0, v.gross, tol)
        assertEquals(0.0, v.tax, tol)
    }

    // ---- Sample-ledger valuation ----

    private fun sampleBytes(): ByteArray =
        javaClass.getResourceAsStream("/sample.ledger")!!.use { it.readBytes() }

    /**
     * Opens the committed sample ledger and values it with a CW8 close of 500 EUR (all-EUR,
     * so no FX). Sample contents (see SampleLedgerTest):
     *   PEA Zephyr (gains:17.2%): deposit 10000, buy 20 CW8 @ 9000.
     *   Livret (none): cash statement 15000.
     *   "Appart Lyon" property: no statement → excluded (no value).
     *
     * Derivation (at 2026-12-31):
     *   PEA cw8 = 20 × 500 = 10000.
     *   PEA declared cash = the 10000 deposit; the buy does not spend it (D29).
     *   Livret cash = 15000 (statement). Property has no statement → not a position.
     *   gross = 10000 + 10000 + 15000 = 35000.
     *   PEA exact envelope tax: gains:17.2%, base = buy 9000 + cash 10000 = 19000,
     *     value = 20000 → max(0, 20000 − 19000) × 0.172 = 172.
     *   Livret none → 0. Total tax = 172. net = 35000 − 172 = 34828.
     */
    @Test fun sampleLedgerValuation() {
        val ledger = Ledger.open(sampleBytes(), "finador-format-spec-v3")
        val cw8Id = "06fjrvs9ha04wzbwzfj344g"
        val market = MarketData(
            prices = mapOf(cw8Id to PriceSeries(listOf(PricePoint(d("2024-12-31"), 500.0)))),
        )
        val v = Valuator.value(ledger.book, market, at = d("2026-12-31"))
        assertEquals(35000.0, v.gross, tol)
        assertEquals(172.0, v.tax, tol)
        assertEquals(34828.0, v.net, tol)
        // The property carries no statement, so it produces no position.
        assertTrue(v.positions.none { it.kind == "property" })
        // Both the PEA security/cash and the Livret cash appear.
        assertTrue(v.positions.any { it.kind == "security" && it.gross == 10000.0 })
        assertTrue(v.positions.any { it.kind == "cash" && it.gross == 10000.0 })
        assertTrue(v.positions.any { it.kind == "cash" && it.gross == 15000.0 })
    }
    /**
     * A total must never lose a line in silence. When no rate crosses a record's currency the
     * amount is counted as zero - the valuation still has to render on a phone - but the note says
     * WHICH record, in WHICH currency, on WHICH date, instead of "some positions could not be
     * priced or converted". Mirrors the Go reference, where the same information names the record
     * (Go D43; the CLI refuses the total outright, a phone screen cannot).
     */
    @Test fun aMissingRateNamesTheRecord() {
        val (book, market) = valuationBook()
        val withFee = withTx(
            book,
            tx("2026-02-20", "pea", "cw8", TxKind.fee, amount = Money(BigDecimal("10000"), "JPY")),
        )
        val v = Valuator.value(withFee, market, at = d("2026-06-05"))
        val note = v.taxNote
        assertNotNull("a missing rate must be reported", note)
        for (want in listOf("JPY", "2026-02-20", "fee", "CW8", "counted as 0")) {
            assertTrue("the note does not name \"$want\": $note", want in note!!)
        }
    }

    /**
     * One line per (record, currency pair), whatever the size of the book: a note the user cannot
     * read is a note that says nothing.
     */
    @Test fun missingRatesAreReportedOncePerRecord() {
        val (book, market) = valuationBook()
        val yen = Money(BigDecimal("10000"), "JPY")
        val withFees = withTx(
            book,
            tx("2026-02-20", "pea", "cw8", TxKind.fee, amount = yen),
            tx("2026-02-21", "pea", "cw8", TxKind.fee, amount = yen),
            tx("2026-02-22", "pea", "cw8", TxKind.fee, amount = yen),
        )
        val v = Valuator.value(withFees, market, at = d("2026-06-05"))
        val note = v.taxNote!!
        assertEquals("2026-02-20 named once", 1, Regex("2026-02-20").findAll(note).count())
        assertTrue("every failing record is named: $note", "2026-02-22" in note)
    }

    /**
     * The exact envelope tax is summed in a SORTED account order, exactly as the Go reference does
     * since D46: a float sum is not associative, so two implementations adding the same per-account
     * taxes in different orders can differ in their last digits.
     */
    @Test fun theEnvelopeTaxTotalIsSummedInASortedOrder() {
        // Magnitudes ten orders apart: one large envelope and forty tiny ones, each below the ULP
        // of the large one. Added large-first they vanish, small-first they count - so the order
        // the sum is taken in is visible in the last digits.
        val accounts = LinkedHashMap<String, Account>()
        val txs = LinkedHashMap<String, Tx>()
        var n = 0
        fun envelope(id: String, amount: String) {
            accounts[id] = Account(id, id, "EUR", TaxRule.Value(BigDecimal("0.20")))
            val t = Tx("s-%04d".format(n++), d("2026-01-05"), id, null, TxKind.statement, BigDecimal.ZERO, eur(amount))
            txs[t.id] = t
        }
        envelope("big", "10000000000.13")
        repeat(40) { envelope("small%02d".format(it), "0.0000005") }
        val book = Book(accounts = accounts, txs = txs, config = mapOf("currency" to "EUR"))
        val market = MarketData()

        val first = Valuator.value(book, market, at = d("2026-06-05"))
        // Re-declare the envelopes in the reverse order: the total must not move by one ulp.
        val reversed = book.copy(
            accounts = accounts.entries.reversed().associate { it.key to it.value },
            txs = txs.entries.reversed().associate { it.key to it.value },
        )
        val second = Valuator.value(reversed, market, at = d("2026-06-05"))
        assertEquals(first.tax, second.tax, 0.0)
        // Only the TAX total is pinned here: the gross is summed position by position, in the
        // order the ledger declares them, and reversing the ledger genuinely reverses that order
        // (the Go reference does the same). What must not depend on the declaration order is the
        // per-envelope tax, which both implementations now sum by sorted account id.
    }

    /**
     * Mirrors value_test.go TestPropertyPurchaseAndFirstEstimateCountOnce (D58): a property bought
     * for 90 the day before its first estimate (100), then estimated at 150, in a gains:20%
     * envelope. Before the estimate it is carried at its paid cost; the cost, not the estimate, is
     * the basis, counted once: tax = (150 − 90) × 20% = 12, on the line and in the total.
     */
    @Test fun propertyPurchaseAndFirstEstimateCountOnce() {
        val book = propertyPurchaseBook()
        val before = Valuator.value(book, MarketData(), at = d("2026-03-01"))
        assertEquals(90.0, before.gross, tol)
        val v = Valuator.value(book, MarketData(), at = d("2026-03-03"))
        assertEquals(150.0, v.gross, tol)
        assertEquals(12.0, v.tax, tol)
        val line = v.positions.single { it.kind == "property" }
        assertEquals(12.0, line.tax, tol)
        assertEquals(90.0, line.costBasis!!, tol)
        assertNull(v.taxNote)
    }

    /**
     * Mirrors TestPropertyWithBuyNotDoubleCounted, and now its tax too: the 400000 buy dated with
     * the first estimate is the basis, once, so Immo owes (450000 − 400000) × 30% = 15000 instead
     * of nothing (the basis used to count both the buy and the estimate).
     */
    @Test fun propertyBuyBesideFirstEstimateIsTheBasisOnce() {
        val (book, market) = valuationBook()
        val book2 = withTx(book, tx("2026-01-01", "immo", "maison", TxKind.buy, "1", eur("400000")))
        val v = Valuator.value(book2, market, at = d("2026-06-05"), byGroup = false)
        val alone = Valuator.value(book, market, at = d("2026-06-05"), byGroup = false)
        assertEquals(alone.tax, v.tax, tol)
    }

    /**
     * Mirrors fxmissing_test.go TestValueOnlyNeedsFXForTheCurrentCashBalance: a superseded USD
     * cash statement needs no rate (the next EUR statement replaces it), so nothing is missing.
     */
    @Test fun valueOnlyNeedsFxForTheCurrentCashBalance() {
        val accounts = mapOf("sav" to Account("sav", "Savings", "EUR", TaxRule.None))
        val txs = listOf(
            tx("2026-01-01", "sav", null, TxKind.statement, amount = Money(BigDecimal("20"), "USD")),
            tx("2026-01-02", "sav", null, TxKind.statement, amount = eur("75")),
            tx("2026-01-03", "sav", null, TxKind.deposit, amount = eur("5")),
        ).associateBy { it.id }
        val book = Book(accounts = accounts, assets = emptyMap(), txs = txs, config = mapOf("currency" to "EUR"))
        val v = Valuator.value(book, MarketData(), at = d("2026-01-03"))
        assertEquals(80.0, v.gross, tol)
        assertNull(v.taxNote)
    }

    /**
     * Mirrors value_test.go TestClosedPropertyContributesNoEnvelopeBasis (D61): a property
     * declared at 0 is closed and must leave no opening, purchase or fee basis in the envelope's
     * tax calculation, so a sibling holding in the same gains envelope keeps its full latent tax.
     */
    @Test fun closedPropertyContributesNoEnvelopeBasis() {
        val accounts = mapOf("env" to Account("env", "Patrimoine", "EUR", TaxRule.Gains(BigDecimal("0.30"))))
        val assets = mapOf(
            "prop" to Asset("prop", AssetKind.PROPERTY, "Ancien bien", ccy = "EUR"),
            "etf" to Asset("etf", AssetKind.SECURITY, "CW8", ticker = "CW8.PA", ccy = "EUR"),
        )
        val market = MarketData(
            prices = mapOf("etf" to PriceSeries(listOf(PricePoint(d("2026-06-05"), 150.0)))),
        )

        // Adopted by statement then closed at 0: only the ETF's gain (150 - 100) is taxed.
        val adopted = Book(
            accounts = accounts,
            assets = assets,
            txs = listOf(
                tx("2026-01-01", "env", "prop", TxKind.statement, amount = eur("200")),
                tx("2026-02-01", "env", "prop", TxKind.statement, amount = eur("0")),
                tx("2026-03-01", "env", "etf", TxKind.buy, "1", eur("100")),
            ).associateBy { it.id },
            config = mapOf("currency" to "EUR"),
        )
        val vAdopted = Valuator.value(adopted, market, at = d("2026-06-05"))
        assertEquals(150.0, vAdopted.gross, tol)
        assertEquals(15.0, vAdopted.tax, tol)

        // Bought with a fee then closed at 0: neither buy nor fee shields the ETF's gain.
        val bought = Book(
            accounts = accounts,
            assets = assets,
            txs = listOf(
                tx("2026-01-01", "env", "prop", TxKind.buy, "1", eur("200")),
                tx("2026-01-02", "env", "prop", TxKind.fee, amount = eur("20")),
                tx("2026-02-01", "env", "prop", TxKind.statement, amount = eur("0")),
                tx("2026-03-01", "env", "etf", TxKind.buy, "1", eur("100")),
            ).associateBy { it.id },
            config = mapOf("currency" to "EUR"),
        )
        val vBought = Valuator.value(bought, market, at = d("2026-06-05"))
        assertEquals(150.0, vBought.gross, tol)
        assertEquals(15.0, vBought.tax, tol)
    }

    /**
     * Mirrors value_test.go TestClosedPropertyHasNoLine (D62): a property closed at 0 has no
     * line, like a sold security, but it is still listed the day before.
     */
    @Test fun closedPropertyHasNoLine() {
        val book = Book(
            accounts = mapOf("env" to Account("env", "Patrimoine", "EUR", TaxRule.Gains(BigDecimal("0.30")))),
            assets = mapOf("prop" to Asset("prop", AssetKind.PROPERTY, "Ancien bien", ccy = "EUR")),
            txs = listOf(
                tx("2026-01-01", "env", "prop", TxKind.statement, amount = eur("200")),
                tx("2026-02-01", "env", "prop", TxKind.statement, amount = eur("0")),
            ).associateBy { it.id },
            config = mapOf("currency" to "EUR"),
        )
        assertEquals(1, Valuator.value(book, MarketData(), at = d("2026-01-31")).positions.size)
        for (byGroup in listOf(true, false)) {
            val closed = Valuator.value(book, MarketData(), at = d("2026-02-01"), byGroup = byGroup)
            assertTrue(closed.positions.isEmpty())
            assertTrue(closed.lines.isEmpty())
            assertEquals(0.0, closed.gross, tol)
            assertEquals(0.0, closed.tax, tol)
        }
    }

    private fun propertyPurchaseBook(): Book {
        val accounts = mapOf("env" to Account("env", "Envelope", "EUR", TaxRule.Gains(BigDecimal("0.20"))))
        val assets = mapOf("property" to Asset("property", AssetKind.PROPERTY, "House", ccy = "EUR"))
        val txs = listOf(
            tx("2026-03-02", "env", "property", TxKind.statement, amount = eur("100")),
            tx("2026-03-01", "env", "property", TxKind.buy, "1", eur("90")),
            tx("2026-03-03", "env", "property", TxKind.statement, amount = eur("150")),
        ).associateBy { it.id }
        return Book(accounts = accounts, assets = assets, txs = txs, config = mapOf("currency" to "EUR"))
    }
}
