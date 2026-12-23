package fin.android.market

import fin.android.domain.PricePoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class MultiSourceTest {
    private val from = LocalDate.parse("2024-01-01")
    private val ref = Ref(symbol = "ABC", isin = null)

    private class Fake(override val name: String, private val result: DailyData?) : Provider {
        var called = false
        override fun daily(ref: Ref, from: LocalDate): DailyData? { called = true; return result }
    }

    private fun nonEmpty(ccy: String) =
        DailyData(ccy, listOf(PricePoint(LocalDate.parse("2024-01-02"), 10.0)))

    @Test fun firstNullFallsThrough() {
        val a = Fake("a", null)
        val b = Fake("b", nonEmpty("EUR"))
        val out = MultiSource(listOf(a, b)).daily(ref, from)
        assertEquals("EUR", out!!.currency)
        assertEquals(true, a.called && b.called)
    }

    @Test fun firstEmptyFallsThrough() {
        val a = Fake("a", DailyData("USD", emptyList())) // non-null but empty closes
        val b = Fake("b", nonEmpty("GBP"))
        val out = MultiSource(listOf(a, b)).daily(ref, from)
        assertEquals("GBP", out!!.currency)
    }

    @Test fun firstNonEmptyWinsAndShortCircuits() {
        val a = Fake("a", nonEmpty("USD"))
        val b = Fake("b", nonEmpty("EUR"))
        val out = MultiSource(listOf(a, b)).daily(ref, from)
        assertEquals("USD", out!!.currency)
        assertEquals(false, b.called) // first usable provider short-circuits the chain
    }

    @Test fun allEmptyOrNullIsNull() {
        val a = Fake("a", null)
        val b = Fake("b", DailyData("USD", emptyList()))
        assertNull(MultiSource(listOf(a, b)).daily(ref, from))
    }

    @Test fun offCurrencyFallsThroughWhenExpectedCurrencySet() {
        val yahooWrongCcy = Fake("yahoo", nonEmpty("USD"))
        val ftMatchingCcy = Fake("ft", nonEmpty("EUR"))
        val out = MultiSource(listOf(yahooWrongCcy, ftMatchingCcy))
            .daily(Ref(symbol = "MTH", isin = "LU1686832194"), from, expectedCurrency = "EUR")
        assertEquals("EUR", out!!.currency)
        assertEquals(true, yahooWrongCcy.called && ftMatchingCcy.called)
    }

    @Test fun offCurrencySubUnitStillMatchesExpectedCurrency() {
        val yahooPence = Fake("yahoo", DailyData("GBp", listOf(PricePoint(LocalDate.parse("2024-01-02"), 12345.0))))
        val ft = Fake("ft", nonEmpty("GBP"))
        val out = MultiSource(listOf(yahooPence, ft)).daily(ref, from, expectedCurrency = "GBP")
        assertEquals("GBP", out!!.currency)
        assertEquals(123.45, out.closes.single().close, 0.0)
        assertEquals(false, ft.called)
    }

    @Test fun defaultBuildsAirfundYahooFt() {
        // The default factory wires the active chain (Morningstar is disabled by default).
        MultiSource.default()
    }
}
