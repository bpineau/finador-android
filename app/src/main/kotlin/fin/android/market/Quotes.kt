package fin.android.market

import fin.android.domain.Asset
import fin.android.domain.AssetKind
import fin.android.domain.Book
import fin.android.domain.DividendEvent
import fin.android.domain.MarketData
import fin.android.domain.PricePoint
import fin.android.domain.PriceSeries
import fin.android.domain.TxKind
import fin.android.domain.quoteKey
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs

/**
 * Orchestrates a market refresh for a [Book]: fetches a daily series for each security (by ticker
 * then ISIN, via the [MultiSource] chain), the per-currency USD FX series (via Yahoo), then one
 * batched pass of live quotes, and merges everything into the existing [MarketData]. Pure of
 * Android - callers handle the encrypted sidecar cache.
 *
 * The two passes answer two different questions. The daily pass owns history and dividends and is
 * fetched incrementally, from the last cached close rather than from [from], as soon as a series
 * already reaches that far back: re-downloading years of closes per asset on every refresh is what
 * gets a phone throttled, and a throttled fetch silently falls through to end-of-day providers. The
 * spot pass then overwrites today's point with the live market price, which is the only thing that
 * moves during a session.
 *
 * [refreshExtended] adds the extended-hours opt-in: the same passes, plus the off-hours prints of
 * the US-listed lines, collected for display and stored nowhere.
 *
 * A held employee-savings fund ([AirfundFunds]) adds a third concern. Its NAV is published two days
 * late, so both passes are followed by a [Nowcast] estimate read off a listed proxy, which the
 * refresh fetches even when the user holds none of it. Estimates are recomputed from scratch every
 * time: the cached series is stripped of the previous ones before anything merges into it, and the
 * cache sidecar strips them again on the way to disk.
 */
object Quotes {

    /**
     * An off-hours print of one asset: display only, never merged into a series and never cached.
     * [ticker] and [ccy] are the asset's declared ones (the quote passed the currency contract),
     * [time] the instant the print was struck (epoch seconds) and [session] "pre" or "post".
     * [regularTime] is the instant of the regular print observed in the same pass, which is what
     * makes [currentAt] able to re-check the freshness the print was accepted on.
     */
    data class OffHoursPrint(
        val ticker: String,
        val ccy: String,
        val price: Double,
        val time: Long,
        val session: String,
        val regularTime: Long,
    ) {
        /** Whether this print still prices a screen at [now] (see [Session.stillCurrent]). */
        fun currentAt(now: Instant): Boolean =
            Session.stillCurrent(Session.Print(price, time, session), regularTime, now)
    }

    /**
     * The prints of [offHours] that still price a screen at [now]: an observed print has a
     * validity, and a screen outlives the refresh that took it (see [Session.stillCurrent]). Every
     * consumer of [Refresh.offHours] must read them through this, and with the clock it displays
     * with - a valuation carrying a print the venue has moved past is a wrong total with a caption.
     */
    fun current(offHours: Map<String, OffHoursPrint>, now: Instant): Map<String, OffHoursPrint> =
        offHours.filterValues { it.currentAt(now) }

    /** How a warning names an asset: its ticker, or its name when it has none. */
    private fun label(asset: Asset): String = asset.ticker ?: asset.name.ifBlank { asset.isin.orEmpty() }

    /**
     * What the holder is told when [asset]'s cached series belonged to another instrument and was
     * dropped. The repository discards such series before valuing, so it reports them itself.
     */
    fun instrumentChangedWarning(asset: Asset): String =
        "${label(asset)}: ticker, ISIN or currency changed - cached quotes dropped, history fetched again"

    /**
     * What a refresh observed: the [market] to store (exactly what a plain [refresh] produces),
     * the [offHours] prints to SHOW, keyed by asset id, and the [warnings] to surface - a source
     * that restated its history is the one event a holder must act on, since a split moves the
     * position too and only a ledger record can fix that.
     */
    data class Refresh(
        val market: MarketData,
        val offHours: Map<String, OffHoursPrint>,
        val warnings: List<String> = emptyList(),
    )

    /**
     * How far back a price series reaches by default, mirroring Go's `priceHistoryYears = 10`
     * (`internal/market/refresh.go`), so the asset price chart shows years of history even for a
     * recently bought security.
     */
    const val PRICE_HISTORY_YEARS = 10L

    fun refresh(
        book: Book,
        existing: MarketData?,
        from: LocalDate? = null,
        now: LocalDate,
        referenceCcy: String? = null,
        multi: MultiSource = MultiSource.default(),
        yahoo: Yahoo = Yahoo(),
    ): MarketData = refreshDetailed(
        book, existing, from = from ?: now.minusYears(PRICE_HISTORY_YEARS), now = now,
        referenceCcy = referenceCcy, multi = multi, yahoo = yahoo, extendedHours = false,
    ).market

    /**
     * [refresh] with the extended-hours opt-in (parity with the Go reference's
     * `SpotRefreshExtended`, behind finador's `value --extended`): a venue's pre-market or
     * after-hours print is collected for display when it is newer than the regular session's last
     * price.
     *
     * Such a print is DISPLAYED, NEVER STORED: it is a thinner trade than a close, and its instant
     * belongs to a session the persisted daily series does not model (an after-hours print in New
     * York already falls on the next civil day in Paris). It travels in [Refresh.offHours] alone,
     * and [Refresh.market] is byte-for-byte what the same refresh without the opt-in would have
     * returned - so no caller, and no cache, can persist it by accident.
     *
     * An employee-savings fund ([AirfundFunds]) never takes a session: its price is an estimate read
     * off a proxy's REGULAR print, and it is not a spot target at all.
     */
    fun refreshExtended(
        book: Book,
        existing: MarketData?,
        from: LocalDate? = null,
        now: LocalDate,
        referenceCcy: String? = null,
        multi: MultiSource = MultiSource.default(),
        yahoo: Yahoo = Yahoo(),
    ): Refresh = refreshDetailed(
        book, existing, from = from ?: now.minusYears(PRICE_HISTORY_YEARS), now = now,
        referenceCcy = referenceCcy, multi = multi, yahoo = yahoo, extendedHours = true,
    )

    /**
     * The one implementation behind [refresh] and [refreshExtended], with the extended-hours
     * opt-in as a parameter and the whole [Refresh] as its answer. What the app itself calls: it
     * must store the market, show the prints AND surface the warnings, whichever mode it is in.
     *
     * Mirrors the Go reference's `Refresh` + `RefreshFX` + `refreshProxies` + `SpotRefresh`
     * (`internal/market/refresh.go`): daily series already fetched today (`fetchedAt >= now` with
     * `histFrom` already covering the floor) are skipped, leaving intraday refreshes to the single
     * batched `yahoo.quotes` spot pass; incremental price refreshes resume at `n - 2` so an
     * intraday spot print never triggers a false restatement; and `histFrom` prevents repeated
     * deep back-fills on weekend floors or young listings.
     */
    fun refreshDetailed(
        book: Book,
        existing: MarketData?,
        from: LocalDate? = null,
        now: LocalDate,
        referenceCcy: String? = null,
        multi: MultiSource = MultiSource.default(),
        yahoo: Yahoo = Yahoo(),
        extendedHours: Boolean = false,
    ): Refresh = refreshDetailed(
        book = book,
        existing = existing,
        from = from,
        now = now,
        referenceCcy = referenceCcy,
        multi = multi,
        yahoo = yahoo,
        extendedHours = extendedHours,
        parallel = true,
    )

    internal fun refreshDetailed(
        book: Book,
        existing: MarketData?,
        from: LocalDate?,
        now: LocalDate,
        referenceCcy: String?,
        multi: MultiSource,
        yahoo: Yahoo,
        extendedHours: Boolean,
        parallel: Boolean,
    ): Refresh {
        val baseFloor = from ?: now.minusYears(PRICE_HISTORY_YEARS)
        // The effective display currency must have its FX series fetched too, so a value/gain
        // shown in a non-book currency can be converted. Falls back to the book's, then EUR.
        val refCcy = referenceCcy?.trim()?.uppercase()?.ifBlank { null } ?: book.config["currency"] ?: "EUR"
        // Yesterday's estimates go first: a nowcast stands on the proxy of the moment, never on
        // itself, and the published NAV it stood in for may well have landed since.
        val cachedMarket = existing ?: MarketData()
        val invalidated = cachedMarket.invalidatedAssets(book)
        val usable = cachedMarket.withoutAssets(invalidated)
        val prices = LinkedHashMap(usable.prices.mapValues { it.value.withoutEstimates() })
        val fx = LinkedHashMap(usable.fx)
        val dividends = LinkedHashMap(usable.dividends)
        val proxyOpens = LinkedHashMap(usable.proxyOpens)
        val currencies = linkedSetOf<String>()
        val warnings = mutableListOf<String>()

        // asset id -> (declared ticker, declared currency, quote key), the spot pass's targets.
        val spotTargets = LinkedHashMap<String, Triple<String, String, String>>()
        // asset id -> the employee-savings fund it is, the nowcast's targets. Kept apart from
        // spotTargets because no quote provider covers an FCPE: its live price is an estimate.
        val fundTargets = LinkedHashMap<String, AirfundFund>()
        // Daily fetch plans partitioned by primary host: Airfund, Yahoo (tickers + FX + proxies),
        // and ISIN-only (FT). Within each host, calls stay strictly serial; across
        // distinct hosts, lanes overlap so slow hosts hide behind each other.
        val airfundPlans = mutableListOf<AssetFetchPlan>()
        val yahooAssetPlans = mutableListOf<AssetFetchPlan>()
        val isinAssetPlans = mutableListOf<AssetFetchPlan>()

        for (asset in book.assets.values) {
            currencies.add(asset.ccy)
            if (asset.kind != AssetKind.SECURITY) continue
            if (asset.ticker == null && asset.isin == null) continue
            val key = asset.quoteKey()
            val fund = AirfundFunds.byTicker(asset.ticker)
            if (fund != null) {
                fundTargets[asset.id] = fund
                currencies.add(fund.proxyCcy) // the proxy's own currency must be convertible
            } else {
                asset.ticker?.let { spotTargets[asset.id] = Triple(it, asset.ccy, key) }
            }
            val assetFloor = priceHistoryFloor(book, asset.id, baseFloor)
            val cached = prices[asset.id]
            // Already fetched today and back-filled to the floor: skip the daily pass (Go refresh.go:63).
            // The batched spot pass below still updates today's live price.
            if (isFreshDaily(cached, assetFloor, now)) continue
            val plan = AssetFetchPlan(
                asset = asset,
                key = key,
                floor = assetFloor,
                cached = cached,
                reqFrom = priceFetchFrom(book, asset.id, cached, baseFloor),
            )
            when {
                fund != null -> airfundPlans += plan
                asset.ticker != null -> yahooAssetPlans += plan
                else -> isinAssetPlans += plan
            }
        }
        for (account in book.accounts.values) currencies.add(account.ccy)
        // A currency reaches the book a THIRD way: on the record itself. A fee charged in JPY, a
        // deposit made in CHF, a dividend paid in USD on a euro line, a statement declaring a
        // balance - each is money the valuation has to cross, and collecting only the accounts and
        // the assets left those amounts with no rate, hence counted as zero (Go D43).
        for (tx in book.txs.values) currencies.add(tx.amount.ccy)
        currencies.add(refCcy)

        // The rate is needed AT THE DATE the record carries, not today: a historical deposit is
        // crossed at the rate of its own day. The FX floor therefore reaches a week before the
        // oldest record of the book, whatever window the caller asked for (Go D43).
        val fxFloor = fxHistoryFloor(book, baseFloor)
        val fxPlans = currencies
            .filter { it != "USD" }
            .mapNotNull { ccy ->
                val cachedFx = fx[ccy]
                if (isFreshDaily(cachedFx, fxFloor, now)) {
                    null
                } else {
                    FxFetchPlan(ccy, cachedFx, fxFetchFrom(book, cachedFx, baseFloor))
                }
            }

        val proxiesBySymbol = LinkedHashMap<String, MutableList<Pair<String, AirfundFund>>>()
        for ((assetId, fund) in fundTargets) {
            proxiesBySymbol.getOrPut(fund.proxy) { mutableListOf() }.add(assetId to fund)
        }
        val proxies = fundTargets.values.distinctBy { it.proxy }
        val staleProxies = proxies.filter { fund ->
            val cachedProxy = prices[Nowcast.proxyKey(fund.proxy)]
            cachedProxy?.fetchedAt == null || cachedProxy.fetchedAt.isBefore(now) || cachedProxy.histFrom == null
        }

        val hasAirfundWork = airfundPlans.isNotEmpty()
        val hasIsinWork = isinAssetPlans.isNotEmpty()
        val hasYahooWork = yahooAssetPlans.isNotEmpty() || fxPlans.isNotEmpty() || staleProxies.isNotEmpty()
        val activeLanes = listOf(hasAirfundWork, hasIsinWork, hasYahooWork).count { it }

        val assetResults = LinkedHashMap<String, AssetFetchOutcome>()
        val fxResults = LinkedHashMap<String, Pair<LocalDate, PriceSeries?>>()
        val proxyResults = LinkedHashMap<String, Pair<LocalDate, DailyData?>>()

        fun fetchProxies(airfundOutcomes: Map<String, AssetFetchOutcome>): Map<String, Pair<LocalDate, DailyData?>> {
            val out = LinkedHashMap<String, Pair<LocalDate, DailyData?>>()
            for (fund in staleProxies) {
                val group = proxiesBySymbol.getValue(fund.proxy)
                val earliestNav = group
                    .mapNotNull { (assetId, _) ->
                        val series = (airfundOutcomes[assetId] as? AssetFetchOutcome.Updated)?.series ?: prices[assetId]
                        series?.points?.lastOrNull()?.date
                    }
                    .minOrNull()
                val start = earliestNav?.minusDays(PROXY_LOOKBACK_DAYS) ?: now.minusDays(2 * PROXY_LOOKBACK_DAYS)
                out[fund.proxy] = start to multi.daily(Ref(fund.proxy, null), start, expectedCurrency = fund.proxyCcy)
            }
            return out
        }

        if (parallel && activeLanes > 1) {
            val pool = Executors.newFixedThreadPool(activeLanes)
            try {
                val airfundFuture: Future<Map<String, AssetFetchOutcome>>? = if (hasAirfundWork) {
                    pool.submit(Callable {
                        airfundPlans.associate { it.asset.id to fetchAssetDaily(book, it, now, multi) }
                    })
                } else null
                val isinFuture: Future<Map<String, AssetFetchOutcome>>? = if (hasIsinWork) {
                    pool.submit(Callable {
                        isinAssetPlans.associate { it.asset.id to fetchAssetDaily(book, it, now, multi) }
                    })
                } else null
                val yahooFuture: Future<YahooLaneResult>? = if (hasYahooWork) {
                    pool.submit(Callable {
                        val yAssets = yahooAssetPlans.associate { it.asset.id to fetchAssetDaily(book, it, now, multi) }
                        val yFx = fxPlans.associate { it.ccy to (it.reqFrom to yahoo.fxToUsd(it.ccy, it.reqFrom)) }
                        val airfundOutcomes = airfundFuture?.let(::await) ?: emptyMap()
                        val yProxies = fetchProxies(airfundOutcomes)
                        YahooLaneResult(yAssets, yFx, yProxies)
                    })
                } else null

                airfundFuture?.let { assetResults.putAll(await(it)) }
                isinFuture?.let { assetResults.putAll(await(it)) }
                yahooFuture?.let { res ->
                    val y = await(res)
                    assetResults.putAll(y.assets)
                    fxResults.putAll(y.fx)
                    proxyResults.putAll(y.proxies)
                }
            } finally {
                pool.shutdownNow()
            }
        } else {
            val airfundOutcomes = airfundPlans.associate { it.asset.id to fetchAssetDaily(book, it, now, multi) }
            assetResults.putAll(airfundOutcomes)
            for (p in yahooAssetPlans) assetResults[p.asset.id] = fetchAssetDaily(book, p, now, multi)
            for (p in isinAssetPlans) assetResults[p.asset.id] = fetchAssetDaily(book, p, now, multi)
            for (p in fxPlans) fxResults[p.ccy] = p.reqFrom to yahoo.fxToUsd(p.ccy, p.reqFrom)
            proxyResults.putAll(fetchProxies(airfundOutcomes))
        }

        // Apply fetched asset results in exact deterministic book order so warnings, series,
        // dividends and newly observed currencies match serial execution byte for byte.
        val extraCurrencies = linkedSetOf<String>()
        for (asset in book.assets.values) {
            if (asset.kind != AssetKind.SECURITY) continue
            if (asset.ticker == null && asset.isin == null) continue
            // A series fetched for another instrument (the ticker, ISIN or currency was edited,
            // maybe on another device) holds numbers that are not this asset's, possibly in another
            // currency: drop them and fetch afresh (mirrors Go's refresh).
            if (asset.id in invalidated) {
                warnings += instrumentChangedWarning(asset)
            }
            when (val outcome = assetResults[asset.id]) {
                null, AssetFetchOutcome.Ignored -> Unit
                is AssetFetchOutcome.FailedRestatement -> warnings += outcome.warning
                is AssetFetchOutcome.Updated -> {
                    warnings += outcome.warnings
                    prices[asset.id] = outcome.series
                    if (outcome.dividends.isNotEmpty()) {
                        // Upsert by ex-date (mirror Go's mergeDividends): an incremental fetch returns
                        // only a recent window, so overwriting would drop historical dividends.
                        val byDate = LinkedHashMap<LocalDate, DividendEvent>()
                        for (d in dividends[asset.id].orEmpty()) byDate[d.exDate] = d
                        for (d in outcome.dividends) byDate[d.exDate] = d
                        dividends[asset.id] = byDate.values.sortedBy { it.exDate }
                    }
                    outcome.currency?.let {
                        if (currencies.add(it)) extraCurrencies.add(it)
                    }
                }
            }
        }

        // The nowcast proxies (mirrors Go `refreshProxies`, internal/market/refresh.go:645-693).
        // Fetched once a day over a short lookback around the last published NAV and replaced whole
        // (adjusted closes restate on distributions). Cached under a reserved key; raw open-to-close
        // ratios for NavAnchor.OPEN funds stay in [proxyOpens] so skipped intraday refreshes keep
        // their open anchor. Estimates themselves are still never stored.
        for (fund in staleProxies) {
            val (start, daily) = proxyResults[fund.proxy] ?: continue
            if (daily == null) continue
            // Same contract: the proxy's declared currency is what the nowcast converts FROM.
            if (!Units.same(daily.currency, fund.proxyCcy)) continue
            val key = Nowcast.proxyKey(fund.proxy)
            prices[key] = PriceSeries(fetchedAt = now, histFrom = start).merge(daily.closes)
            val group = proxiesBySymbol.getValue(fund.proxy)
            val needsOpen = group.any { (_, f) -> f.navAnchor == NavAnchor.OPEN }
            if (needsOpen && daily.openFactors.isNotEmpty()) {
                proxyOpens[fund.proxy] = PriceSeries(fetchedAt = now, histFrom = start).merge(daily.openFactors)
            } else {
                proxyOpens.remove(fund.proxy)
            }
        }

        for (ccy in currencies) {
            if (ccy == "USD") continue
            val cachedFx = fx[ccy]
            if (isFreshDaily(cachedFx, fxFloor, now)) continue
            val (reqFrom, series) = fxResults[ccy] ?: run {
                if (ccy !in extraCurrencies) continue
                val fromExtra = fxFetchFrom(book, cachedFx, baseFloor)
                fromExtra to yahoo.fxToUsd(ccy, fromExtra)
            }
            if (series == null) continue
            val newHistFrom = earlierOf(cachedFx?.histFrom, reqFrom)
            fx[ccy] = (cachedFx ?: PriceSeries())
                .merge(series.points)
                .copy(fetchedAt = now, histFrom = newHistFrom)
        }

        // The published NAVs are in; estimate the days the funds have not priced yet.
        val converter = Converter(fx)
        for ((assetId, fund) in fundTargets) {
            val series = prices[assetId] ?: continue
            prices[assetId] = Nowcast
                .forward(series, prices[Nowcast.proxyKey(fund.proxy)], fund, converter, proxyOpens[fund.proxy])
        }

        // One batched call for every live price: securities, cached nowcast proxies and FX alike.
        // Mirrors Go `SpotRefresh`: never stamps `fetchedAt`, so a failed daily pass is not masked
        // by a live print and will still run on the next refresh.
        val fxSymbols = currencies.filter { it != "USD" }.associateBy({ "${it}USD=X" }, { it })
        val liveProxies = proxies.filter { prices[Nowcast.proxyKey(it.proxy)]?.points?.isNotEmpty() == true }
        val quotes = yahoo.quotes(
            spotTargets.values.map { it.first } + liveProxies.map { it.proxy } + fxSymbols.keys,
            extendedHours = extendedHours,
        )
        val offHours = LinkedHashMap<String, OffHoursPrint>()
        for ((assetId, target) in spotTargets) {
            val (ticker, ccy, key) = target
            val q = quotes[ticker] ?: continue
            // The declared currency is the contract: a quote from a twin listing in another
            // currency is dropped, never spliced into a series denominated in the first one.
            if (!Units.same(q.currency, ccy)) continue
            // The off-hours print is collected apart and merged nowhere; the regular one below is
            // the only thing that reaches the series, opt-in or not.
            q.offHours?.let {
                offHours[assetId] = OffHoursPrint(ticker, ccy, it.price, it.time, it.session, q.time)
            }
            prices[assetId] = (prices[assetId] ?: PriceSeries())
                .merge(listOf(PricePoint(dayOf(q), q.price)))
                .copy(quote = key)
        }
        for ((symbol, ccy) in fxSymbols) {
            val q = quotes[symbol] ?: continue
            if (!Units.same(q.currency, "USD")) continue // FX series hold USD per unit
            fx[ccy] = (fx[ccy] ?: PriceSeries())
                .merge(listOf(PricePoint(dayOf(q), q.price)))
        }

        // The proxies' own live prices, then the funds' estimated ones. The proxy point lands
        // first so the next refresh anchors on the freshest close the app has.
        for (fund in liveProxies) {
            val q = quotes[fund.proxy] ?: continue
            if (!Units.same(q.currency, fund.proxyCcy)) continue
            val key = Nowcast.proxyKey(fund.proxy)
            prices[key] = (prices[key] ?: PriceSeries())
                .merge(listOf(PricePoint(dayOf(q), q.price)))
        }
        // Rebuilt after the FX spot pass, so the fallback rate is the freshest one the app holds.
        val liveConverter = Converter(fx)
        for ((assetId, fund) in fundTargets) {
            val series = prices[assetId] ?: continue
            val q = quotes[fund.proxy] ?: continue
            if (!Units.same(q.currency, fund.proxyCcy)) continue
            val rate = Nowcast.liveRate(quotes, fund.proxyCcy, fund.ccy)
            prices[assetId] = Nowcast
                .live(series, prices[Nowcast.proxyKey(fund.proxy)], fund, q, rate, liveConverter, proxyOpens[fund.proxy])
        }

        return Refresh(MarketData(prices, fx, dividends, proxyOpens), offHours, warnings)
    }

    private data class AssetFetchPlan(
        val asset: Asset,
        val key: String,
        val floor: LocalDate,
        val cached: PriceSeries?,
        val reqFrom: LocalDate,
    )

    private data class FxFetchPlan(
        val ccy: String,
        val cached: PriceSeries?,
        val reqFrom: LocalDate,
    )

    private data class YahooLaneResult(
        val assets: Map<String, AssetFetchOutcome>,
        val fx: Map<String, Pair<LocalDate, PriceSeries?>>,
        val proxies: Map<String, Pair<LocalDate, DailyData?>>,
    )

    private sealed interface AssetFetchOutcome {
        data object Ignored : AssetFetchOutcome
        data class FailedRestatement(val warning: String) : AssetFetchOutcome
        data class Updated(
            val series: PriceSeries,
            val dividends: List<DividendEvent>,
            val currency: String?,
            val warnings: List<String>,
        ) : AssetFetchOutcome
    }

    private fun fetchAssetDaily(
        book: Book,
        plan: AssetFetchPlan,
        now: LocalDate,
        multi: MultiSource,
    ): AssetFetchOutcome {
        val asset = plan.asset
        var cached = plan.cached
        var reqFrom = plan.reqFrom
        var daily = multi.daily(Ref(asset.ticker, asset.isin), reqFrom, expectedCurrency = asset.ccy)
            ?: return AssetFetchOutcome.Ignored
        // The declared currency is the contract here exactly as it is on the spot pass below: a
        // series served in another currency (an FT twin listing) would be merged into a series
        // the valuation reads as the declared one, and persisted. Skipping leaves `fetchedAt`
        // unstamped, so a later run tries again (mirrors Go).
        //
        // The comparison goes through [Units.same], never a bare `!=`: a venue SUB-UNIT is the
        // same money as its currency (the provider has already rescaled the numbers), and a
        // London line answering "GBp" for a GBP holding is a match, not a mismatch. Reading it
        // as one is what used to leave such a holding at its cost basis for ever.
        if (!Units.same(daily.currency, asset.ccy)) return AssetFetchOutcome.Ignored
        // A source that RESTATES its history - a share split, a currency redenomination, a
        // class merge - answers the overlap day with a different close. The fetch above is
        // incremental (it starts at the point before the last cached one), so merging such an
        // answer would leave the old scale in front of the new one: a permanent cliff the
        // valuation, the chart and the TWR all read as a session that never happened (after a
        // 4:1 split, -75%). Rebuild the whole series from the source instead (Go D40).
        val assetWarnings = mutableListOf<String>()
        val restatement = restated(cached, daily.closes)
        if (restatement != null) {
            val label = label(asset)
            val full = multi.daily(Ref(asset.ticker, asset.isin), plan.floor, expectedCurrency = asset.ccy)
            if (full == null || !Units.same(full.currency, asset.ccy)) {
                return AssetFetchOutcome.FailedRestatement(
                    "$label: the source restated its history (split or redenomination) " +
                        "and the deep re-fetch failed: quotes ignored",
                )
            }
            // Name the event when it looks like a split, and say which quantities the ledger
            // owes: the series is now split-adjusted over its whole history and the ledger is
            // not, so the position reads at 1/N of reality until a record fixes it (Go D47).
            // The advice comes FIRST, since the holder is shown one message.
            splitAdvice(book, asset.id, label, restatement)?.let { assetWarnings += it }
            assetWarnings += "$label: history restated by the source on ${restatement.on} " +
                "(split or redenomination) - series rebuilt from ${plan.floor}; check the ledger quantities"
            cached = null
            reqFrom = plan.floor
            daily = full
        }
        val newHistFrom = earlierOf(cached?.histFrom, reqFrom)
        val merged = (cached ?: PriceSeries())
            .merge(daily.closes)
            .copy(fetchedAt = now, histFrom = newHistFrom, quote = plan.key)
        return AssetFetchOutcome.Updated(merged, daily.dividends, daily.currency, assetWarnings)
    }

    private fun <T> await(future: Future<T>): T = try {
        future.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    /**
     * How far a re-served close may sit from the cached one before the history counts as restated:
     * 2 %, far above a provider correcting a close to the cent and far below the smallest share
     * split (3:2, -33 %). A false positive costs one deep download and identical data, which is why
     * the threshold is low.
     */
    private const val RESTATED_TOLERANCE = 0.02

    /**
     * Whether [incoming] contradicts the [cached] series on a date both cover - the signature of a
     * source that re-scaled its history. It compares the FIRST shared date: an incremental fetch
     * starts at the last cached point, so that date is the junction the merge would glue.
     *
     * [cached] is read after [PriceSeries.withoutEstimates] has run over the whole cache, so a
     * nowcast tail - an estimate of a day the fund had not published yet - is never here to be
     * mistaken for a restatement: only published closes are compared.
     */
    private fun restated(cached: PriceSeries?, incoming: List<PricePoint>): Restatement? {
        if (cached == null || cached.points.isEmpty()) return null
        for (p in incoming) {
            val i = cached.points.binarySearchBy(p.date) { it.date }
            if (i < 0) continue
            val was = cached.points[i].close
            if (was <= 0 || p.close <= 0) return null
            if (abs(p.close - was) <= RESTATED_TOLERANCE * was) return null
            return Restatement(factor = was / p.close, on = p.date)
        }
        return null
    }

    /** A measured restatement: the [factor] the source applied (cached close divided by the
     *  re-served one) and the overlap [on] date it was measured on. A 4:1 split serves every close
     *  at a quarter, so the factor IS the ratio. */
    internal data class Restatement(val factor: Double, val on: LocalDate)

    /** A split ratio, as it is written ("4:1", "1:10" for a reverse split) and as the multiplier
     *  the LEDGER quantities owe. */
    internal data class SplitRatio(val label: String, val quantity: BigDecimal)

    /**
     * The share splits a restatement factor is matched against, as (new shares, old shares): a 4:1
     * split multiplies the quantity by 4 and divides the price by 4. Reverses are the same list
     * inverted. Anything else - a currency redenomination, a class merge, a provider rewriting a
     * stretch of closes - matches nothing, and nothing is then claimed. Mirrors the Go reference.
     */
    private val SPLIT_RATIOS = listOf(
        2 to 1, 3 to 1, 4 to 1, 5 to 1, 6 to 1, 7 to 1, 8 to 1, 10 to 1, 15 to 1, 20 to 1,
        50 to 1, 100 to 1, 3 to 2, 4 to 3, 5 to 2, 5 to 3, 5 to 4, 7 to 2, 7 to 5, 9 to 5,
    )

    /** How far the measured factor may sit from a ratio and still be named: 1 %, which absorbs
     *  closes rounded to the cent while leaving the ratios far apart (the closest pair is 1.25 and
     *  1.333). */
    private const val SPLIT_RATIO_TOLERANCE = 0.01

    /** Matches a restatement [factor] against the usual split ratios; null when it looks like no
     *  split at all. */
    internal fun splitRatioFor(factor: Double): SplitRatio? {
        if (factor <= 0 || factor.isNaN() || factor.isInfinite()) return null
        for ((n, d) in SPLIT_RATIOS) {
            val direct = n.toDouble() / d
            if (abs(factor - direct) <= SPLIT_RATIO_TOLERANCE * direct) {
                return SplitRatio("$n:$d", BigDecimal(n).divide(BigDecimal(d), MathContext.DECIMAL64))
            }
            val inverse = d.toDouble() / n
            if (abs(factor - inverse) <= SPLIT_RATIO_TOLERANCE * inverse) {
                return SplitRatio("$d:$n", BigDecimal(d).divide(BigDecimal(n), MathContext.DECIMAL64))
            }
        }
        return null
    }

    /**
     * The sentence a measured restatement earns when it looks like a split, or null. A split moves
     * the POSITION as well as the price, and nothing but a ledger record moves the position: the
     * source has already re-scaled its whole history, so every trade of the asset predating the
     * restatement owes the same re-scaling - quantities multiplied, amounts untouched (Go D47).
     */
    private fun splitAdvice(book: Book, assetId: String, label: String, r: Restatement): String? {
        val ratio = splitRatioFor(r.factor) ?: return null
        val head = "$label: the factor is ${trimRatio(r.factor)}, a ${ratio.label} split"
        val owed = book.txs.values
            .filter { it.asset == assetId && (it.kind == TxKind.buy || it.kind == TxKind.sell) && it.date.isBefore(r.on) }
            .sortedWith(compareBy({ it.date }, { it.id }))
            .map { "${it.kind} of ${it.date}: ${it.qty.stripTrailingZeros().toPlainString()} becomes " +
                (it.qty * ratio.quantity).stripTrailingZeros().toPlainString() }
        if (owed.isEmpty()) {
            return "$head - no trade of this security predates it, so no quantity to restate"
        }
        return "$head - the ledger still holds the pre-split quantities; restate them " +
            "(edit the quantity, leave the amount alone): ${owed.joinToString("; ")}"
    }

    /** Renders a measured factor without a trailing-zero tail. */
    private fun trimRatio(f: Double): String =
        BigDecimal(f).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    /**
     * Earliest date a price series must cover: [floor] (10 years back by default), or a week before
     * the asset's earliest transaction when that is older (mirrors Go `priceHistoryFloor`).
     */
    internal fun priceHistoryFloor(book: Book, assetId: String, floor: LocalDate): LocalDate {
        val first = book.txs.values.filter { it.asset == assetId }.minOfOrNull { it.date } ?: return floor
        return minOf(floor, first.minusDays(7))
    }

    /**
     * Where to start a security's daily fetch (mirrors Go `priceFetchFrom`, refresh.go:512-524):
     * - not yet back-filled to the floor (`histFrom` absent or after the floor) -> fetch from floor;
     * - already deep enough -> fetch from the point BEFORE the last one (`n - 2`), because the last
     *   point is rewritten intraday by the spot pass and comparing it in [restated] would read a
     *   2 % intraday move as a split.
     */
    internal fun priceFetchFrom(book: Book, assetId: String, cached: PriceSeries?, baseFloor: LocalDate): LocalDate {
        val floor = priceHistoryFloor(book, assetId, baseFloor)
        val histFrom = cached?.histFrom
        if (histFrom == null || floor.isBefore(histFrom)) return floor
        val pts = cached.points
        return when {
            pts.size >= 2 -> pts[pts.size - 2].date
            pts.size == 1 -> pts[0].date
            else -> floor
        }
    }

    /**
     * The earliest date an FX series must cover: a week before the oldest record of the book, since
     * any record may be denominated in any currency. Never later than the caller's own [floor].
     */
    internal fun fxHistoryFloor(book: Book, floor: LocalDate): LocalDate {
        val oldest = book.txs.values.minOfOrNull { it.date } ?: return floor
        return minOf(floor, oldest.minusDays(7))
    }

    /**
     * Where to start an FX fetch (mirrors Go `fxFetchFrom`, refresh.go:545-554): back-fill down to
     * [fxHistoryFloor] once (`histFrom`), then refresh incrementally from the last cached close.
     */
    internal fun fxFetchFrom(book: Book, cached: PriceSeries?, baseFloor: LocalDate): LocalDate {
        val floor = fxHistoryFloor(book, baseFloor)
        val histFrom = cached?.histFrom
        if (histFrom == null || floor.isBefore(histFrom)) return floor
        return cached.points.lastOrNull()?.date ?: floor
    }

    /**
     * True when [cached] has already been daily-refreshed today AND back-filled at least down to
     * [floor]. A legacy sidecar without [PriceSeries.histFrom] returns false once so it back-fills
     * and stamps [PriceSeries.histFrom].
     */
    private fun isFreshDaily(cached: PriceSeries?, floor: LocalDate, now: LocalDate): Boolean {
        val fetchedAt = cached?.fetchedAt ?: return false
        val histFrom = cached.histFrom ?: return false
        return !fetchedAt.isBefore(now) && !floor.isBefore(histFrom)
    }

    private fun earlierOf(a: LocalDate?, b: LocalDate): LocalDate =
        if (a == null || b.isBefore(a)) b else a

    /**
     * How many days before a fund's last published NAV its proxy's closes start (mirrors Go
     * `proxyLookback = 14`, refresh.go:636): covers any holiday around the NAV date.
     */
    private const val PROXY_LOOKBACK_DAYS = 14L

    /**
     * The civil day a live quote belongs to: the venue's own, never UTC ([VenueDay]). A print
     * struck at 10:30 in Sydney falls on the day BEFORE in UTC, and a spot point dated a day early
     * lands beside the daily bar of the same session instead of on it.
     */
    private fun dayOf(q: Quote): LocalDate =
        VenueDay.dateOf(q.time, VenueDay.zoneOf(q.symbol, q.zone))
}
