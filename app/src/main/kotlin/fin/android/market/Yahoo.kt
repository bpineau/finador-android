package fin.android.market

import fin.android.domain.DividendEvent
import fin.android.domain.PricePoint
import fin.android.domain.PriceSeries
import fin.android.net.Http
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The default provider: the unofficial but stable Yahoo Finance chart API. No key, no auth - just a
 * browser-looking User-Agent and one polite retry on 429/5xx.
 *
 * Timezone note: a daily bar carries an instant of the session, not a date, so it is dated in the
 * venue's own zone ([VenueDay], off the payload's `exchangeTimezoneName`) and never in UTC, which
 * would put half of every Australian history one day early; a currency cross's bar, stamped at
 * midnight London, is dated on the session whose close it holds ([VenueDay.crossDateOf]). Quote units are normalized the same
 * way, at this boundary: a London line comes back in PENCE, labelled `GBp` ([Units]).
 */
class Yahoo(
    private val baseUrl: String = "https://query1.finance.yahoo.com",
    private val cookieUrl: String = "https://fc.yahoo.com/",
) : Provider {

    override val name: String = "yahoo"

    override fun accepts(ref: Ref): Boolean = !ref.symbol.isNullOrEmpty()

    /** Yahoo's quote-API credentials, kept for the life of this provider. */
    private data class Auth(val cookie: String, val crumb: String)

    private var auth: Auth? = null

    override fun daily(ref: Ref, from: LocalDate): DailyData? {
        val symbol = ref.symbol?.takeIf { it.isNotEmpty() } ?: return null // a ticker provider needs a symbol
        val r = chart(symbol, from)?.chart?.result?.firstOrNull() ?: return null
        val zone = VenueDay.zoneOf(symbol, r.meta?.exchangeTimezoneName)
        val dividends = (r.events?.dividends?.values ?: emptyList())
            .map { DividendEvent(VenueDay.dateOf(it.date, zone), it.amount) }
            .sortedBy { it.exDate }
        return Units.normalize(
            DailyData(
                currency = r.meta?.currency,
                closes = closesOf(symbol, r, VenueDay.barDay(symbol, r.meta?.exchangeTimezoneName), zone),
                dividends = dividends,
                openFactors = openFactorsOf(symbol, r, zone),
            ),
        )
    }

    /**
     * Returns the live regular-market price of each symbol, in one batched call per 50 symbols.
     * Symbols Yahoo does not answer for are simply absent; the whole call degrades to an empty map
     * rather than throwing, so a quote outage never breaks a refresh - it only leaves the daily
     * closes in charge.
     *
     * With [extendedHours], the same answer is also read for the venue's pre-market and after-hours
     * fields, and the freshest of the three lands in [Quote.offHours] when it is an off-hours one
     * ([Session.freshest]). The endpoint and the request are unchanged: Yahoo serves those fields
     * to everyone, so the opt-in costs no extra call - it only decides whether they are read. The
     * regular print stays in [Quote.price] either way, which is what keeps an off-hours trade out
     * of every stored series.
     *
     * The quote API, unlike the chart API, needs a cookie + crumb pair. It is fetched once and
     * renewed once on the 401/403 an expired crumb produces.
     */
    fun quotes(symbols: List<String>, extendedHours: Boolean = false): Map<String, Quote> {
        if (symbols.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Quote>()
        for (chunk in symbols.distinct().chunked(QUOTE_BATCH_MAX)) {
            var auth = auth() ?: return out
            var (code, body) = quoteBody(chunk, auth)
            // Only 401/403 means the crumb went stale. Anything else - a 429 above all - must NOT
            // trigger a renewal: throwing three more requests at a host that is already throttling
            // is how a refresh turns into a ban, which is the very lag this pass exists to fix.
            if (body == null && (code == 401 || code == 403)) {
                this.auth = null
                auth = auth() ?: return out
                quoteBody(chunk, auth).let { (_, retried) -> body = retried }
            }
            parseQuotes(body ?: continue, extendedHours, out)
        }
        return out
    }

    private fun parseQuotes(body: String, extendedHours: Boolean, into: MutableMap<String, Quote>) {
        val results = try {
            json.decodeFromString(QuoteResponse.serializer(), body).quoteResponse.result.orEmpty()
        } catch (_: Exception) {
            return
        }
        for (r in results) {
            val price = r.regularMarketPrice ?: continue
            // A price with no timestamp is not a quote: dated at the Unix epoch it splices a 1970
            // point into the cached series, where nothing ever removes it. Yahoo omits the field on
            // some halted and OTC lines.
            val time = r.regularMarketTime ?: continue
            if (price <= 0 || time <= 0) continue
            // A venue with no extended session serves no pre/post field at all
            // (hasPrePostMarketData false), so the nulls below settle it by themselves.
            val offHours = if (!extendedHours) {
                null
            } else {
                Session.freshest(price, time, r.preMarketPrice, r.preMarketTime, r.postMarketPrice, r.postMarketTime)
                    .takeIf { it.extended }
            }
            // The units and the venue zone are settled HERE, where the provider's numbers enter the
            // app: no consumer downstream ever sees a sub-unit code or has to guess a trading day.
            into[r.symbol] = Units.normalize(
                Quote(r.symbol, price, time, r.currency, offHours, r.exchangeTimezoneName),
            )
        }
    }

    /** The v7 quote call for one chunk, as (HTTP status, body); the body is null on any failure. */
    private fun quoteBody(symbols: List<String>, auth: Auth): Pair<Int, String?> {
        val url = Http.url(
            "$baseUrl/v7/finance/quote",
            "symbols" to symbols.joinToString(","),
            "crumb" to auth.crumb,
        )
        return fetch(url, auth.cookie)
    }

    /**
     * The cached cookie + crumb pair. Kept for the life of this provider, which is why callers
     * should hold on to one [Yahoo] rather than build a new one per refresh: the pair costs two
     * extra requests, and Yahoo counts them.
     */
    private fun auth(): Auth? {
        auth?.let { return it }
        val cookie = cookie() ?: return null
        val crumb = get("$baseUrl/v1/test/getcrumb", cookie)?.trim()
        if (crumb.isNullOrEmpty()) return null
        return Auth(cookie, crumb).also { auth = it }
    }

    /** Bootstraps Yahoo's consent cookie. The host answers 404 - the cookie is the point, not the body. */
    private fun cookie(): String? {
        val resp = Http.send(cookieUrl, headers = mapOf("User-Agent" to Http.USER_AGENT))
        return resp.header("Set-Cookie")
            .mapNotNull { it.substringBefore(';').takeIf { c -> c.contains('=') } }
            .ifEmpty { return null }
            .joinToString("; ")
    }

    /**
     * Quotes `"{ccy}USD=X"` and returns its close series - the value of one unit of [ccy] in USD.
     *
     * A cross the venue serves in any other currency is refused (null): an FX series holds the USD
     * value of one unit, so a mis-denominated one would corrupt every conversion crossing it, for
     * every asset at once. Mirrors the FX guard of the Go reference's `market/refresh.go`.
     */
    fun fxToUsd(ccy: String, from: LocalDate): PriceSeries? {
        val symbol = "${ccy}USD=X"
        val r = chart(symbol, from)?.chart?.result?.firstOrNull() ?: return null
        val quoted = r.meta?.currency
        if (!Units.same(quoted, "USD")) return null
        // A cross bar is dated on the session whose close it holds ([VenueDay.crossDateOf]); the
        // sub-unit rescaling is here for form only, a cross never being quoted in one.
        val data = Units.normalize(
            DailyData(
                currency = quoted,
                closes = closesOf(symbol, r, VenueDay.barDay(symbol, r.meta?.exchangeTimezoneName), null),
            ),
        )
        if (data.closes.isEmpty()) return null
        return PriceSeries(data.closes)
    }

    /**
     * Pairs the result's timestamps with its close values, skipping the days that carry no usable
     * one: a null (a holiday) and a non-positive number alike. A zero close is served on halted and
     * freshly listed lines, and it is not a price - stored, it would show a held position as worth
     * nothing, and on an FX series every conversion crossing that currency would divide by it (the
     * same rule as the live quotes' own `price <= 0` guard, and as [Converter]'s). [dayOf] dates a
     * bar's timestamp ([VenueDay.barDay]).
     */
    private fun closesOf(
        symbol: String,
        r: ChartResponse.Result,
        dayOf: (Long) -> LocalDate,
        zone: ZoneId?,
    ): List<PricePoint> {
        val quoteCloses = r.indicators?.quote?.firstOrNull()?.close ?: return emptyList()
        val timestamps = r.timestamp ?: return emptyList()
        val isCross = VenueDay.isCross(symbol)
        val closes = mutableListOf<PricePoint>()
        for (i in timestamps.indices) {
            if (i >= quoteCloses.size) break
            var c = quoteCloses[i]?.takeIf { it > 0 }
            val day = dayOf(timestamps[i])
            // Pre-open / early-session Yahoo payloads can leave the trailing bar's close null while
            // meta.regularMarketPrice already holds that same session's price.
            if (c == null && i == timestamps.lastIndex && !isCross) {
                val rmPrice = r.meta?.regularMarketPrice
                val rmTime = r.meta?.regularMarketTime
                if (rmPrice != null && rmPrice > 0 && rmTime != null && VenueDay.dateOf(rmTime, zone) == day) {
                    c = rmPrice
                }
            }
            if (c == null) continue // holiday, or no usable close
            // Yahoo sometimes repeats the running day; keep the latest value (mirrors Go).
            if (closes.isNotEmpty() && closes.last().date == day) {
                closes[closes.size - 1] = PricePoint(day, c)
                continue
            }
            closes.add(PricePoint(day, c))
        }
        // Right after a venue opens, Yahoo appends today's bar while leaving the prior session's
        // penultimate bar null. Two states occur:
        //   - before the first print arrives, both trailing bars are null and
        //     meta.regularMarketTime is still on penDay (regularMarketPrice holds penDay's close,
        //     zero extra requests);
        //   - once trading prints arrive, regularMarketTime advances to lastDay and range=1d
        //     meta.chartPreviousClose holds penDay's close.
        // Both paths skip backfill when a split occurred on lastDay, because raw daily closes are
        // split-adjusted while chartPreviousClose may not be. FX crosses are excluded.
        val rmTime = r.meta?.regularMarketTime
        if (!isCross && timestamps.size >= 2 && quoteCloses.size >= timestamps.size && rmTime != null) {
            val pen = timestamps.size - 2
            val last = timestamps.size - 1
            val penClose = quoteCloses[pen]
            if (penClose == null || penClose <= 0) {
                val penDay = dayOf(timestamps[pen])
                val lastDay = dayOf(timestamps[last])
                val hasPen = closes.any { it.date == penDay }
                val splitOnLast = r.events?.splits?.values?.any { VenueDay.dateOf(it.date, zone) == lastDay } == true
                if (!hasPen && !splitOnLast && penDay.isBefore(lastDay)) {
                    val rmDay = VenueDay.dateOf(rmTime, zone)
                    val lastClose = quoteCloses[last]
                    val lastDropped = lastClose == null || lastClose <= 0
                    val rmPrice = r.meta.regularMarketPrice
                    when {
                        lastDropped && rmDay == penDay && rmPrice != null && rmPrice > 0 ->
                            closes.add(PricePoint(penDay, rmPrice))
                        rmDay == lastDay ->
                            fetchPreviousClose(symbol, lastDay, zone)?.let { prev ->
                                closes.add(PricePoint(penDay, prev))
                            }
                    }
                }
            }
        }
        // A cross bar dated one session back or a backfilled penultimate bar can fall out of order;
        // pofo sorts too.
        closes.sortBy { it.date }
        return closes
    }

    /**
     * Each session's open-to-close ratio, read off the `open` column the chart payload already
     * carries next to the `close` one (see [DailyData.openFactors]). A day missing either print, or
     * carrying a non-positive one, simply has no factor: the nowcast then stays on the close.
     *
     * The ratio is deliberately not a price. One session carries one exchange rate and one
     * adjustment factor, both of which the division cancels, so the factor needs no currency
     * contract and no FX plumbing of its own.
     */
    private fun openFactorsOf(symbol: String, r: ChartResponse.Result, zone: ZoneId?): List<PricePoint> {
        val q = r.indicators?.quote?.firstOrNull() ?: return emptyList()
        val opens = q.open ?: return emptyList() // a payload without the column: nothing to read
        val closes = q.close ?: return emptyList()
        val timestamps = r.timestamp ?: return emptyList()
        val isCross = VenueDay.isCross(symbol)
        val factors = mutableListOf<PricePoint>()
        for (i in timestamps.indices) {
            if (i >= opens.size || i >= closes.size) break
            val o = opens[i] ?: continue
            var c = closes[i]?.takeIf { it > 0 }
            val day = VenueDay.dateOf(timestamps[i], zone)
            if (c == null && i == timestamps.lastIndex && !isCross) {
                val rmPrice = r.meta?.regularMarketPrice
                val rmTime = r.meta?.regularMarketTime
                if (rmPrice != null && rmPrice > 0 && rmTime != null && VenueDay.dateOf(rmTime, zone) == day) {
                    c = rmPrice
                }
            }
            if (o <= 0 || c == null) continue
            if (factors.isNotEmpty() && factors.last().date == day) {
                factors[factors.size - 1] = PricePoint(day, o / c)
                continue
            }
            factors.add(PricePoint(day, o / c))
        }
        return factors
    }

    private fun fetchPreviousClose(symbol: String, wantDay: LocalDate, zone: ZoneId?): Double? {
        val meta = chartRange1d(symbol)?.chart?.result?.firstOrNull()?.meta ?: return null
        val rmTime = meta.regularMarketTime ?: return null
        val prev = meta.chartPreviousClose ?: return null
        if (prev <= 0 || VenueDay.dateOf(rmTime, zone) != wantDay) return null
        return prev
    }

    private fun chartRange1d(symbol: String): ChartResponse? {
        val url = Http.url(
            "$baseUrl/v8/finance/chart/${Http.escapePath(symbol)}",
            "range" to "1d",
            "interval" to "1d",
        )
        val body = get(url) ?: return null
        return try {
            json.decodeFromString(ChartResponse.serializer(), body)
        } catch (_: Exception) {
            null
        }
    }

    private fun chart(symbol: String, from: LocalDate): ChartResponse? {
        val period1 = from.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
        val period2 = Instant.now().epochSecond + 86400
        val url = Http.url(
            "$baseUrl/v8/finance/chart/${Http.escapePath(symbol)}",
            "period1" to period1.toString(),
            "period2" to period2.toString(),
            "interval" to "1d",
            "events" to "div,split",
        )
        val body = get(url) ?: return null
        return try {
            json.decodeFromString(ChartResponse.serializer(), body)
        } catch (_: Exception) {
            null
        }
    }

    /** GET with a browser User-Agent and one retry on 429/5xx; null on any IO/HTTP failure. */
    private fun get(url: String, cookie: String? = null): String? = fetch(url, cookie).second

    /**
     * [get], but reporting the HTTP status alongside the body, so a caller can tell an expired
     * credential (401/403, worth renewing) from a throttled host (429, worth backing off). The
     * status is 0 when the call never got an answer.
     */
    private fun fetch(url: String, cookie: String? = null): Pair<Int, String?> {
        val headers = buildMap {
            put("User-Agent", Http.USER_AGENT)
            if (cookie != null) put("Cookie", cookie)
        }
        val resp = Http.send(url, headers = headers)
        return resp.code to resp.bodyIf { it == 200 }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Yahoo accepts far more per quote call; chunking just keeps URLs short. */
        private const val QUOTE_BATCH_MAX = 50
    }
}

@Serializable
private data class QuoteResponse(val quoteResponse: Body) {
    @Serializable
    data class Body(val result: List<Result>? = null)

    @Serializable
    data class Result(
        val symbol: String,
        val currency: String? = null,
        // The venue's own zone, which is the calendar its prints belong to (see VenueDay).
        val exchangeTimezoneName: String? = null,
        val regularMarketPrice: Double? = null,
        val regularMarketTime: Long? = null,
        // Absent for a venue that runs no extended session (hasPrePostMarketData false), and
        // absent for the session Yahoo is not in; each print is dated at the instant it was struck.
        val preMarketPrice: Double? = null,
        val preMarketTime: Long? = null,
        val postMarketPrice: Double? = null,
        val postMarketTime: Long? = null,
    )
}

@Serializable
private data class ChartResponse(val chart: Chart) {
    @Serializable
    data class Chart(val result: List<Result>? = null, val error: kotlinx.serialization.json.JsonElement? = null)

    @Serializable
    data class Result(
        val meta: Meta? = null,
        val timestamp: List<Long>? = null,
        val events: Events? = null,
        val indicators: Indicators? = null,
    )

    @Serializable
    data class Meta(
        val currency: String? = null,
        val exchangeTimezoneName: String? = null,
        val regularMarketPrice: Double? = null,
        val regularMarketTime: Long? = null,
        val chartPreviousClose: Double? = null,
    )

    @Serializable
    data class Events(
        val dividends: Map<String, Dividend>? = null,
        val splits: Map<String, Split>? = null,
    )

    @Serializable
    data class Dividend(val amount: Double, val date: Long)

    @Serializable
    data class Split(val date: Long)

    @Serializable
    data class Indicators(val quote: List<Quote>? = null)

    @Serializable
    data class Quote(
        @SerialName("close") val close: List<Double?>? = null,
        // Read for the nowcast anchor of a fund struck at its proxy's opening print, as a ratio to
        // the close of the same session; absent from some sources and some halted lines.
        @SerialName("open") val open: List<Double?>? = null,
    )
}
