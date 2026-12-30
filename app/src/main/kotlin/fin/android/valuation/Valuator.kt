// Package valuation replays the ledger and values the whole patrimoine at a date,
// in one reference currency. It mirrors the Go `internal/portfolio` package
// (replay.go, value.go, breakdown.go, scope.go) faithfully: same holdings replay,
// same per-envelope tax rules, same per-line approximation with a divergence note.
//
// Money is a Double here (matching Go's float64); quantities stay BigDecimal.
package fin.android.valuation

import fin.android.domain.Account
import fin.android.domain.Asset
import fin.android.domain.AssetKind
import fin.android.domain.Book
import fin.android.domain.MarketData
import fin.android.domain.TaxRule
import fin.android.domain.Tx
import fin.android.domain.TxKind
import fin.android.market.Converter
import java.math.BigDecimal
import java.time.LocalDate

/** One valued position. [assetId] is null for an envelope's declared cash. */
data class Position(
    val accountId: String,
    val accountName: String,
    val assetId: String?,
    val assetName: String,
    val kind: String, // "cash" | "security" | "property"
    val group: String?,
    val qty: BigDecimal,
    val ccy: String,
    val gross: Double,
    val tax: Double,
    val net: Double,
    val costBasis: Double?,
)

/** One breakdown line (a group root, a category, or an envelope). */
data class ValuationLine(val label: String, val gross: Double, val tax: Double, val net: Double)

/**
 * The value of the whole book at [asOf], in [referenceCcy]. Line taxes are the
 * per-position approximation; [gross]/[tax]/[net] use the exact per-account
 * envelope rule, and [taxNote] is set when the two visibly diverge, or when a
 * rate was missing - in which case it NAMES each record it could not convert
 * (kind, amount, currency, date, asset, envelope, id), since the amount was
 * counted as 0 and a total must never lose a line in silence.
 */
data class Valuation(
    val asOf: LocalDate,
    val referenceCcy: String,
    val gross: Double,
    val tax: Double,
    val net: Double,
    val lines: List<ValuationLine>,
    val positions: List<Position>,
    val taxNote: String?,
)

object Valuator {
    /**
     * Values [book] against [market] at [at], in [referenceCcy] (defaults to
     * `book.config["currency"]` then "EUR"). [byGroup] true breaks lines down by
     * the asset group root (default); false breaks them down by envelope, each
     * envelope line carrying its positions AND its cash (mirrors Go's
     * `WithLinesByAccount`).
     *
     * [priceOverrides] forces the price of given assets (keyed by asset id, in the ASSET'S quote
     * currency), for this one valuation and nothing else - the extended-hours prints of
     * `Quotes.refreshExtended`, which are shown but never stored (mirrors Go's
     * `WithPriceOverrides`). Nothing here is persisted.
     */
    fun value(
        book: Book,
        market: MarketData,
        referenceCcy: String? = null,
        at: LocalDate,
        byGroup: Boolean = true,
        priceOverrides: Map<String, Double> = emptyMap(),
    ): Valuation {
        val ccy = referenceCcy ?: book.config["currency"] ?: "EUR"
        return Valuer(book, market, at, ccy, byGroup, priceOverrides).value()
    }
}

private const val NOTE_TAX_APPROX =
    "total tax follows the per-account rule; the per-line breakdown is approximate"

/** Internal engine: a single throwaway valuation. Nothing is persisted. */
internal class Valuer(
    private val book: Book,
    market: MarketData,
    private val at: LocalDate,
    private val ccy: String,
    private val byGroup: Boolean,
    private val priceOverrides: Map<String, Double> = emptyMap(),
) {
    private val fx = Converter(market.fx)
    private val prices = market.prices

    /**
     * The amounts no rate could cross, keyed by "what:from->to" so one record is reported once
     * whatever the number of times it is replayed. A total that quietly drops a line - the
     * envelope basis understated, the latent tax overstated - is worse than no total at all, so
     * each one is NAMED: the record, its currency and its date (Go D43). The Go CLI refuses the
     * total outright; a phone screen has to render, so the amount is counted as 0 and said.
     */
    private val fxMissing = LinkedHashMap<String, String>()

    /** Records one failed conversion, named by [what]. */
    private fun noteMissing(what: String, from: String, to: String) {
        fxMissing.putIfAbsent("$what:$from->$to", "$what: cannot convert $from to $to - counted as 0")
    }

    /**
     * Names one ledger record in the note: what it is, when, on which asset, in which envelope,
     * and its id. Mirrors the Go reference's `describeTx`.
     */
    private fun describeTx(t: Tx): String {
        val where = mutableListOf<String>()
        t.asset?.let { id -> book.assets[id]?.let { where += it.name } }
        book.accounts[t.account]?.let { where += it.name }
        where += "tx ${t.id}"
        return "${t.kind} ${t.amount.amount.stripTrailingZeros().toPlainString()} ${t.amount.ccy} " +
            "on ${t.date} (${where.joinToString(", ")})"
    }

    fun value(): Valuation {
        val positions = mutableListOf<Position>()

        // 1. security positions (qty × price, converted at `at`).
        for (h in holdings()) {
            if (h.asset.kind == AssetKind.PROPERTY) continue // valued by statements below
            val gross = positionValue(h)
            val tax = positionTax(h.account, h.asset, gross)
            positions += Position(
                accountId = h.account.id,
                accountName = h.account.name,
                assetId = h.asset.id,
                assetName = h.asset.name,
                kind = "security",
                group = h.asset.group,
                qty = h.qty,
                ccy = h.asset.ccy,
                gross = gross,
                tax = tax,
                net = gross - tax,
                costBasis = if (h.account.tax is TaxRule.Gains) positionBasis(h.account.id, h.asset.id) else null,
            )
        }

        // 2. properties, valued by their latest statement (at cost until the first one, D58). One
        // closed at 0 is gone, as a sold security is (Go `heldProperties`, D62).
        for (p in propertyPairs()) {
            if (propertyClosed(p.account.id, p.asset.id)) continue
            val gross = statementValue(p.account.id, p.asset)
            val tax = propertyTax(p.account, p.asset, gross)
            positions += Position(
                accountId = p.account.id,
                accountName = p.account.name,
                assetId = p.asset.id,
                assetName = p.asset.name,
                kind = "property",
                group = p.asset.group,
                qty = BigDecimal.ZERO,
                ccy = p.asset.ccy,
                gross = gross,
                tax = tax,
                net = gross - tax,
                // Whatever the envelope's rule: the asset detail shows it as the purchase reference.
                costBasis = propertyBasis(p.account.id, p.asset.id).first,
            )
        }

        // 3. declared cash of the envelopes.
        for (acc in book.accounts.values) {
            val gross = cashValue(acc)
            if (gross == 0.0) continue
            val tax = if (acc.tax is TaxRule.Value) gross * rate(acc.tax) else 0.0
            positions += Position(
                accountId = acc.id,
                accountName = acc.name,
                assetId = null,
                assetName = "cash",
                kind = "cash",
                group = null,
                qty = BigDecimal.ZERO,
                ccy = acc.ccy,
                gross = gross,
                tax = tax,
                net = gross - tax,
                costBasis = null,
            )
        }

        // Lines: aggregate positions by label, preserving first-seen order.
        val lineOrder = mutableListOf<String>()
        val lineGross = LinkedHashMap<String, Double>()
        val lineTax = LinkedHashMap<String, Double>()
        var gross = 0.0
        var lineTaxTotal = 0.0
        val perAccount = LinkedHashMap<String, Double>()
        for (p in positions) {
            val label = lineLabel(p)
            if (label !in lineGross) lineOrder += label
            lineGross[label] = (lineGross[label] ?: 0.0) + p.gross
            lineTax[label] = (lineTax[label] ?: 0.0) + p.tax
            gross += p.gross
            lineTaxTotal += p.tax
            perAccount[p.accountId] = (perAccount[p.accountId] ?: 0.0) + p.gross
        }
        val lines = lineOrder.map {
            val g = lineGross.getValue(it)
            val t = lineTax.getValue(it)
            ValuationLine(it, g, t, g - t)
        }

        // All scope: the exact total tax follows the per-account envelope rule. Summed in a
        // SORTED account order, never the map's: a float sum is not associative, so two orders of
        // the same per-account taxes can differ in their last digits, and the Go reference sums
        // this exact list sorted (D46).
        var exactTax = 0.0
        for (accId in perAccount.keys.sorted()) {
            val acc = book.accounts[accId] ?: continue
            exactTax += accountTax(acc, perAccount.getValue(accId))
        }
        var note: String? = null
        val d = exactTax - lineTaxTotal
        if (d > 0.01 || d < -0.01) note = NOTE_TAX_APPROX
        if (fxMissing.isNotEmpty()) {
            val missingNote = fxMissing.values.sorted().joinToString("; ")
            note = if (note == null) missingNote else "$note; $missingNote"
        }

        return Valuation(
            asOf = at,
            referenceCcy = ccy,
            gross = gross,
            tax = exactTax,
            net = gross - exactTax,
            lines = lines,
            positions = positions,
            taxNote = note,
        )
    }

    // ---- replay (replay.go) ----

    private class Holding(val account: Account, val asset: Asset, val qty: BigDecimal)

    /** Folds buy/sell per (account, asset) up to `at`; non-positive dropped; first-seen order. */
    private fun holdings(): List<Holding> {
        val qty = LinkedHashMap<Pair<String, String?>, BigDecimal>()
        for (t in sortedTxs) {
            if (t.date.isAfter(at) || t.asset == null) continue
            val k = t.account to t.asset
            when (t.kind) {
                TxKind.buy -> qty[k] = (qty[k] ?: BigDecimal.ZERO) + t.qty
                TxKind.sell -> qty[k] = (qty[k] ?: BigDecimal.ZERO) - t.qty
                else -> {}
            }
        }
        val out = mutableListOf<Holding>()
        for ((k, q) in qty) {
            if (q.signum() <= 0) continue // oversell = data error: never a negative position
            val acc = book.accounts[k.first] ?: continue
            val asset = book.assets[k.second] ?: continue
            out += Holding(acc, asset, q)
        }
        return out
    }

    /** Quantity of one asset inside one account at [d] (clamped to 0 if negative). */
    private fun quantity(acc: String, asset: String, d: LocalDate): BigDecimal {
        var q = BigDecimal.ZERO
        for (t in sortedTxs) {
            if (t.date.isAfter(d) || t.account != acc || t.asset != asset) continue
            when (t.kind) {
                TxKind.buy -> q += t.qty
                TxKind.sell -> q -= t.qty
                else -> {}
            }
        }
        return if (q.signum() < 0) BigDecimal.ZERO else q
    }

    /** Ledger in replay order: (date, id). */
    // Sorted once (was re-sorted on every helper call, incl. per dividend ex-date).
    private val sortedTxs: List<Tx> = book.txs.values.sortedWith(compareBy({ it.date }, { it.id }))

    // ---- property pairs (value.go) ----

    private class PropertyPair(val account: Account, val asset: Asset)

    /** Distinct (account, property) couples bought or declared by `at`, closed ones included, first-seen. */
    private fun propertyPairs(): List<PropertyPair> {
        val seen = HashSet<Pair<String, String?>>()
        val out = mutableListOf<PropertyPair>()
        for (t in sortedTxs) {
            if (t.date.isAfter(at) || (t.kind != TxKind.statement && t.kind != TxKind.buy) || t.asset == null) continue
            val k = t.account to t.asset
            if (!seen.add(k)) continue
            val acc = book.accounts[t.account] ?: continue
            val asset = book.assets[t.asset] ?: continue
            if (asset.kind != AssetKind.PROPERTY) continue
            out += PropertyPair(acc, asset)
        }
        return out
    }

    // ---- valuation (value.go) ----

    /**
     * market close → last statement of the pair (a NAV observation, scaled per share when the
     * quantity changed since) → the cost basis (a bought position is never worth 0 just because
     * nothing observed it yet, or the buy itself would read as a loss). Converted to ref ccy at
     * `at`. Mirrors Go `value.go positionValue`.
     */
    private fun positionValue(h: Holding): Double {
        // An override outranks the close: it IS the fresher observation (an off-hours print), and
        // it is deliberately absent from the stored series.
        val close = priceOverrides[h.asset.id] ?: prices[h.asset.id]?.at(at)?.first
        if (close != null) {
            return toRef(toF(h.qty) * close, h.asset.ccy, at, h.asset.name)
        }
        val tx = lastStatement(h.account.id, h.asset.id)
        if (tx != null) {
            var total = toRef(tx.amount.amount.toDouble(), tx.amount.ccy, at, describeTx(tx))
            val qAt = quantity(h.account.id, h.asset.id, tx.date)
            if (qAt.signum() > 0) total = total / toF(qAt) * toF(h.qty)
            return total
        }
        return positionBasis(h.account.id, h.asset.id)
    }

    /** The latest estimate; before any, the paid acquisition cost (0 when none was paid). */
    private fun statementValue(acc: String, asset: Asset): Double {
        val tx = lastStatement(acc, asset.id) ?: return propertyBasis(acc, asset.id).first
        return toRef(tx.amount.amount.toDouble(), tx.amount.ccy, at, describeTx(tx))
    }

    private fun lastStatement(acc: String, asset: String?): Tx? {
        var last: Tx? = null
        for (t in sortedTxs) {
            if (t.date.isAfter(at) || t.kind != TxKind.statement || t.account != acc || t.asset != asset) continue
            last = t
        }
        return last
    }

    private fun firstStatement(acc: String, asset: String): Tx? {
        for (t in sortedTxs) {
            if (t.date.isAfter(at)) break
            if (t.kind == TxKind.statement && t.account == acc && t.asset == asset) return t
        }
        return null
    }

    /** True when the property's latest estimate at `at` is zero (closed position, Go D61). */
    private fun propertyClosed(acc: String, asset: String): Boolean =
        lastStatement(acc, asset)?.amount?.amount?.signum() == 0

    // ---- per-position tax (value.go) ----

    private fun positionTax(acc: Account, asset: Asset, gross: Double): Double = when (acc.tax) {
        is TaxRule.None -> 0.0
        is TaxRule.Value -> gross * rate(acc.tax)
        is TaxRule.Gains -> maxOf(0.0, gross - positionBasis(acc.id, asset.id)) * rate(acc.tax)
    }

    /** Average-cost basis of the pair's trades, in ref ccy (flows converted at their date). */
    private fun positionBasis(acc: String, asset: String): Double {
        var qty = 0.0
        var basis = 0.0
        for (t in sortedTxs) {
            if (t.date.isAfter(at) || t.account != acc || t.asset != asset) continue
            when (t.kind) {
                TxKind.buy -> {
                    basis += toRef(t)
                    qty += toF(t.qty)
                }
                TxKind.sell -> {
                    if (qty <= 0) continue
                    val sold = minOf(toF(t.qty), qty)
                    basis -= basis * sold / qty
                    qty -= sold
                }
                else -> {}
            }
        }
        return basis
    }

    /** The envelope's rule applied to the declared property value, gains measured from [propertyBasis]. */
    private fun propertyTax(acc: Account, asset: Asset, gross: Double): Double = when (acc.tax) {
        is TaxRule.None -> 0.0
        is TaxRule.Value -> gross * rate(acc.tax)
        is TaxRule.Gains -> maxOf(0.0, gross - propertyBasis(acc.id, asset.id).first) * rate(acc.tax)
    }

    /**
     * The property's basis and whether it was paid (Go `propertyBasis`, D58). A paid buy on or
     * before the first estimate makes the buys and sells up to that date the basis, and those
     * trades are already in the envelope's basis (second = true). Otherwise the first estimate is
     * the acquisition (D8), and 0 before any.
     */
    private fun propertyBasis(acc: String, asset: String): Pair<Double, Boolean> {
        val first = firstStatement(acc, asset)
        val cutoff = first?.date ?: at
        var basis = 0.0
        var paid = false
        for (t in sortedTxs) {
            if (t.date.isAfter(cutoff)) break
            if (t.account != acc || t.asset != asset) continue
            when (t.kind) {
                TxKind.buy -> {
                    paid = paid || t.amount.amount.signum() > 0
                    basis += toRef(t)
                }
                TxKind.sell -> basis -= toRef(t)
                else -> {}
            }
        }
        if (paid) return maxOf(0.0, basis) to true
        if (first == null) return 0.0 to false
        return toRef(first) to false
    }

    // ---- exact envelope tax (value.go) ----

    private fun accountTax(acc: Account, gross: Double): Double = when (acc.tax) {
        is TaxRule.None -> 0.0
        is TaxRule.Value -> gross * rate(acc.tax)
        is TaxRule.Gains -> maxOf(0.0, gross - accountBasis(acc)) * rate(acc.tax)
    }

    /** buys - sells + fees, plus the declared cash (counted in gross, never a gain) and the
     *  first estimate of each open property adopted without a paid purchase (D58, D61); clamped
     *  to 0. Mirrors Go `value.go accountBasis` (D29). */
    private fun accountBasis(acc: Account): Double {
        var basis = 0.0
        for (t in sortedTxs) {
            if (t.date.isAfter(at) || t.account != acc.id) continue
            if (t.asset != null && book.assets[t.asset]?.kind == AssetKind.PROPERTY && propertyClosed(acc.id, t.asset)) {
                continue
            }
            val sign = when (t.kind) {
                TxKind.buy, TxKind.fee -> 1.0
                TxKind.sell -> -1.0
                else -> continue
            }
            basis += sign * toRef(t)
        }
        basis += cashValue(acc)
        for (p in propertyPairs()) {
            if (p.account.id != acc.id || propertyClosed(acc.id, p.asset.id)) continue
            val (opening, paid) = propertyBasis(acc.id, p.asset.id)
            if (!paid) basis += opening // a paid purchase is among the trades above
        }
        return maxOf(0.0, basis)
    }

    // ---- cash (value.go) ----

    /**
     * The declared balance: anchor on the last pure-cash statement ≤ at, then the deposits and
     * withdrawals that follow it. Trades, dividends and fees never move it (D29). A superseded
     * statement is never converted, so it needs no rate at its date.
     */
    private fun cashValue(acc: Account): Double {
        var balance = 0.0
        var anchor: LocalDate? = null
        val last = lastStatement(acc.id, null)
        if (last != null) {
            balance = convert(last.amount.amount.toDouble(), last.amount.ccy, acc.ccy, last.date, describeTx(last))
            anchor = last.date
        }
        for (t in sortedTxs) {
            if (t.date.isAfter(at) || t.account != acc.id) continue
            if (anchor != null && !anchor.isBefore(t.date)) continue // already in the anchor statement
            val sign = when (t.kind) {
                TxKind.deposit -> 1.0
                TxKind.withdraw -> -1.0
                else -> continue
            }
            balance += sign * convert(t.amount.amount.toDouble(), t.amount.ccy, acc.ccy, t.date, describeTx(t))
        }
        if (balance == 0.0) return 0.0
        return toRef(balance, acc.ccy, at, "${acc.name} cash")
    }

    // ---- lines (scope.go) ----

    /** Default label: asset group root (or "(ungrouped)"); cash → "cash".
     *  By-account: the envelope name. */
    private fun lineLabel(p: Position): String {
        if (byGroup) {
            if (p.assetId == null) return "cash"
            val g = p.group
            if (g.isNullOrEmpty()) return "(ungrouped)"
            return g.substringBefore('/').lowercase()
        }
        return p.accountName
    }

    // ---- helpers ----

    private fun rate(t: TaxRule): Double = when (t) {
        is TaxRule.Gains -> t.rate.toDouble()
        is TaxRule.Value -> t.rate.toDouble()
        is TaxRule.None -> 0.0
    }

    private fun toF(d: BigDecimal): Double = d.toDouble()

    /** Convert [amount] from [from] to [to] at [d]; missing rate → 0, named by [what]. */
    private fun convert(amount: Double, from: String, to: String, d: LocalDate, what: String): Double {
        val r = fx.convert(amount, from, to, d)
        if (r == null) {
            noteMissing(what, from, to)
            return 0.0
        }
        return r
    }

    /** Convert to the reference ccy, naming the holding or the envelope the amount belongs to. */
    private fun toRef(amount: Double, from: String, d: LocalDate, what: String): Double =
        convert(amount, from, ccy, d, what)

    /** Convert a RECORD's amount to the reference ccy, at the record's own date, naming it. */
    private fun toRef(t: Tx): Double =
        convert(t.amount.amount.toDouble(), t.amount.ccy, ccy, t.date, describeTx(t))
}
