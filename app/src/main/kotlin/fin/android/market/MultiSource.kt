package fin.android.market

import java.time.LocalDate

/**
 * Quotes a daily series by trying an ordered chain of providers: the first that returns a non-null
 * result with a non-empty close series wins. The default chain mirrors the Go implementation -
 * Yahoo for ticker symbols, with Financial Times as the ISIN fallback for funds Yahoo lacks
 * ([Morningstar] stays in-tree but is omitted by default after its public view token was revoked).
 * Airfund leads: it answers for a handful of employee-savings funds no other provider covers at
 * all, and returns null instantly for every other ref.
 * Chain: Airfund -> Yahoo -> FT.
 */
class MultiSource(private val providers: List<Provider>) {

    /**
     * The first provider's answer, with any venue SUB-UNIT already removed ([Units.normalize]).
     * Each provider normalizes its own numbers; doing it again here is free (the call is
     * idempotent) and makes this the one door a provider added later cannot walk a pence price
     * through.
     *
     * When [expectedCurrency] is supplied, a provider answering in a different currency is skipped
     * rather than short-circuiting the chain: a European ETF whose bare ticker collides with a US
     * equity on Yahoo (for example MTH in EUR vs the US stock in USD) then falls through cleanly
     * to the ISIN-based providers (Financial Times, Morningstar).
     */
    fun daily(ref: Ref, from: LocalDate, expectedCurrency: String? = null): DailyData? {
        for (p in providers) {
            if (!p.accepts(ref)) continue
            // Serialize calls per provider instance so cross-host parallelism never sends
            // concurrent requests to the same host (including on fallback) and keeps test fakes safe.
            val d = synchronized(p) { p.daily(ref, from) }
            if (d == null || d.closes.isEmpty()) continue
            val norm = Units.normalize(d)
            if (expectedCurrency != null && norm.currency != null && !Units.same(norm.currency, expectedCurrency)) {
                continue
            }
            return norm
        }
        return null
    }

    companion object {
        fun default(): MultiSource = MultiSource(listOf(Airfund(), Yahoo(), Ft()))
    }
}
