// Package market fetches and converts public market data: daily closes, dividends and FX, behind a
// pluggable chain of providers.
package fin.android.market

import fin.android.domain.DividendEvent
import fin.android.domain.PricePoint
import java.time.LocalDate

/**
 * Identifies an instrument to quote. Ticker-based providers (Yahoo) use [symbol]; fund providers
 * (Financial Times, Morningstar) use [isin]. A given fetch may carry both: each provider picks the
 * field it understands.
 */
data class Ref(val symbol: String?, val isin: String?)

/**
 * A live market price for one symbol: [price] in [currency], observed at [time] (epoch seconds).
 *
 * A daily series is only ever as fresh as the provider's last bar; a quote is the price right now.
 * The distinction is the whole reason this type exists - without it a session that moves 20% at the
 * open stays invisible until the provider closes the day.
 *
 * [price] and [time] are always the REGULAR session's last print, whatever the extended-hours
 * opt-in asked for: every consumer that stores a point (a price series, an FX series, a nowcast
 * anchor) reads them and can never persist an off-hours trade by accident. [offHours] carries the
 * venue's pre-market or after-hours print instead, and only when one exists and is fresher than the
 * regular one ([Session.freshest]); it is null otherwise, and always null without the opt-in.
 *
 * [zone] is the venue's own time zone as the provider names it (Yahoo's `exchangeTimezoneName`),
 * which is the calendar [time] must be read on: a Sydney print struck at 10:30 falls on the day
 * BEFORE in UTC (see [VenueDay]). Null when the provider names none, or for a currency cross.
 */
data class Quote(
    val symbol: String,
    val price: Double,
    val time: Long,
    val currency: String?,
    val offHours: Session.Print? = null,
    val zone: String? = null,
)

/**
 * Daily market data for one instrument: quotation [currency] (may be null), [closes] and
 * [dividends], plus the [openFactors] a provider can establish.
 *
 * [openFactors] is each session's open-to-close RATIO, dated on the session, not a price: only the
 * nowcast of a fund struck at its proxy's OPENING print reads it ([Nowcast]), the ratio being all
 * such an anchor needs and the one form that carries no currency and no adjustment of its own. It
 * is empty for a provider that serves no opening price, it is never merged into a price series and
 * nothing stores it, so no asset gains a stored field from it.
 */
data class DailyData(
    val currency: String?,
    val closes: List<PricePoint>,
    val dividends: List<DividendEvent> = emptyList(),
    val openFactors: List<PricePoint> = emptyList(),
)

/**
 * Supplies a daily series for the [Ref]s it understands. [daily] returns null when the ref falls
 * outside the provider's scope (Go's ErrNotCovered) or yields nothing, so the [MultiSource] chain can
 * fall through to the next provider. Providers catch their own IO/parse errors internally and return
 * null rather than throwing.
 */
interface Provider {
    /** Fast, side-effect-free pre-check: false when this provider never covers [ref]. */
    fun accepts(ref: Ref): Boolean = true
    fun daily(ref: Ref, from: LocalDate): DailyData?
    val name: String
}
