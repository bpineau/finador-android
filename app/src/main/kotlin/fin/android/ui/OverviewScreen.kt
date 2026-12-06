package fin.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fin.android.data.AppState
import fin.android.market.FxRate
import fin.android.market.Quotes
import fin.android.valuation.AssetGain
import fin.android.valuation.PeriodGain
import fin.android.valuation.PerfMetrics
import fin.android.valuation.Position
import fin.android.valuation.ValuationLine


private val ListPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)

/* ---------------------------------------------------------------------------------------------- */
/* Portfolio section                                                                              */
/* ---------------------------------------------------------------------------------------------- */

@Composable
fun PortfolioScreen(vm: AppViewModel, ready: AppState.Ready, onAssetClick: (String) -> Unit) {
    Scaffold(topBar = { FinTopBar("finador", ready.refreshing) { vm.refreshAll() } }) { padding ->
        val v = ready.valuation
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxWidth(),
            contentPadding = ListPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { SyncBanner(ready) }

            item { TotalCard(v.gross, v.tax, v.net, v.referenceCcy, ready.offHours.isNotEmpty()) }

            if (ready.offHours.isNotEmpty()) {
                item { OffHoursNote() }
            }

            if (ready.fxRates.isNotEmpty()) {
                item { FxRatesNote(ready.fxRates) }
            }

            if (v.taxNote != null) {
                item {
                    Text(
                        v.taxNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (ready.perf != null) {
                val dayChange = ready.gains?.periods?.firstOrNull { it.label == "1d" }?.relative
                item { PerfCard(ready.perf, dayChange) }
            }

            if (v.lines.isNotEmpty()) {
                item { SectionHeader("Breakdown") }
                item { CardList(v.lines) { line -> LineRow(line, v.referenceCcy) } }
            }

            if (v.positions.isNotEmpty()) {
                item { SectionHeader("Positions") }
                item {
                    CardList(v.positions) { p ->
                        val estimated = p.assetId?.let { ready.assetDetails[it]?.priceEstimated } == true
                        PositionRow(p, v.referenceCcy, ready.offHours[p.assetId], estimated, onAssetClick)
                    }
                }
            }

            item { Spacer(Modifier.height(8.dp)) }
        }
    }
}

/* ---------------------------------------------------------------------------------------------- */
/* Gains section                                                                                  */
/* ---------------------------------------------------------------------------------------------- */

@Composable
fun GainsScreen(vm: AppViewModel, ready: AppState.Ready, onAssetClick: (String) -> Unit) {
    Scaffold(topBar = { FinTopBar("Gains", ready.refreshing) { vm.refreshAll() } }) { padding ->
        val gains = ready.gains
        LazyColumn(
            modifier = Modifier.padding(padding).fillMaxWidth(),
            contentPadding = ListPadding,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (gains == null) {
                item {
                    Text(
                        "Gains are unavailable - refresh quotes to compute them.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@LazyColumn
            }

            item { SectionHeader("Portfolio gains") }
            // Two-column grid of compact period cards.
            items(gains.periods.chunked(2)) { pair ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for (pg in pair) {
                        PeriodCard(pg, gains.referenceCcy, Modifier.weight(1f))
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }

            if (gains.assets.isNotEmpty()) {
                item { SectionHeader("Per-asset gains") }
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column {
                            AssetGainHeader(gains.referenceCcy)
                            gains.assets.forEachIndexed { i, a ->
                                if (i > 0) HairlineDivider()
                                AssetGainRow(a, onAssetClick)
                            }
                        }
                    }
                }
                item {
                    Text(
                        "Holdings are the consolidated gross value across accounts (before tax), " +
                            "converted at the current rate; 1d is the last-session price/FX move.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            item { Spacer(Modifier.height(8.dp)) }
        }
    }
}

/* ---------------------------------------------------------------------------------------------- */
/* Shared chrome                                                                                  */
/* ---------------------------------------------------------------------------------------------- */

/** Title + a single refresh icon that triggers sync + quotes; shows a spinner while refreshing. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FinTopBar(title: String, refreshing: Boolean, onRefresh: () -> Unit) {
    TopAppBar(
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        actions = {
            if (refreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp).padding(end = 4.dp),
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.size(8.dp))
            } else {
                IconButton(onClick = onRefresh) {
                    Icon(FinIcons.Refresh, contentDescription = "Refresh sync & quotes")
                }
            }
        },
    )
}

/** Wraps a list of native rows in a single rounded surfaceVariant card with hairline separators. */
@Composable
private fun <T> CardList(items: List<T>, row: @Composable (T) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column {
            items.forEachIndexed { i, item ->
                if (i > 0) HairlineDivider()
                row(item)
            }
        }
    }
}

@Composable
private fun HairlineDivider() {
    HorizontalDivider(
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
}

/* ---------------------------------------------------------------------------------------------- */
/* Gains pieces                                                                                   */
/* ---------------------------------------------------------------------------------------------- */

@Composable
private fun PeriodCard(pg: PeriodGain, ccy: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                pg.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                formatSignedPercent(pg.relative),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = gainLossColor(pg.relative),
            )
            Text(
                "${formatGainCell(pg.absolute)} $ccy",
                style = MaterialTheme.typography.bodySmall,
                color = gainLossColor(pg.absolute),
            )
        }
    }
}

@Composable
private fun AssetGainHeader(ccy: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(
            "Asset",
            modifier = Modifier.weight(1.3f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "1d",
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Holdings ($ccy)",
            modifier = Modifier.weight(1.5f),
            textAlign = TextAlign.End,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(20.dp))
    }
}

@Composable
private fun AssetGainRow(a: AssetGain, onAssetClick: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onAssetClick(a.assetId) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            a.name,
            modifier = Modifier.weight(1.3f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            formatSignedPercent(a.d1),
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
            style = MaterialTheme.typography.bodyMedium,
            color = gainLossColor(a.d1),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            formatWholeAmount(a.value),
            modifier = Modifier.weight(1.5f),
            textAlign = TextAlign.End,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.size(4.dp))
        Chevron()
    }
}

/* ---------------------------------------------------------------------------------------------- */
/* Portfolio pieces                                                                               */
/* ---------------------------------------------------------------------------------------------- */

/** Quiet by default: shows only for a token rejection (re-login) or unpushed local changes. */
@Composable
private fun SyncBanner(ready: AppState.Ready) {
    val text = when {
        ready.sync.authError != null -> "GitHub token rejected - re-login (Settings → Forget) to sync"
        ready.sync.dirty -> "Unpushed changes (offline)"
        else -> return
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                FinIcons.CloudOff,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * The rates the total was crossed at, one caption line per foreign currency held: the answer to
 * "at what exchange rate is this valued?", right under the number it moves.
 */
@Composable
private fun FxRatesNote(rates: List<FxRate>) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for (r in rates) {
            Text(
                formatFxRate(r),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Says once, right where the total is, that off-hours prints are inside these figures. A print
 * struck outside the regular session is thinner than a close, and the number it feeds is not one.
 */
@Composable
private fun OffHoursNote() {
    Text(
        "Off-hours prints, not closes.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * The hero card: large bold net-worth number + a compact gross / tax / net breakdown. [extended]
 * says the total counts at least one off-hours print, and is the screen's single such mention.
 */
@Composable
private fun TotalCard(gross: Double, tax: Double, net: Double, ccy: String, extended: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (extended) "Net worth · extended hours" else "Net worth",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                formatMoney(net, ccy),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(6.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(4.dp))
            AmountRow("Gross", formatMoney(gross, ccy))
            AmountRow("Estimated tax", formatMoney(tax, ccy))
            AmountRow("Net", formatMoney(net, ccy))
        }
    }
}

@Composable
private fun AmountRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun PerfCard(perf: PerfMetrics, dayChange: Double?) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Performance",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(Modifier.padding(vertical = 2.dp), color = MaterialTheme.colorScheme.outlineVariant)
            PerfRow("Day", formatPercent(dayChange), dayChange)
            PerfRow("TWR", formatPercent(perf.twr), perf.twr)
            PerfRow("XIRR", formatPercent(perf.xirr), perf.xirr)
            PerfRow("CAGR", formatPercent(perf.cagr), perf.cagr)
            AmountRow("Volatility", formatPercent(perf.volatility))
            AmountRow("Sharpe", formatRatio(perf.sharpe))
            AmountRow("Sortino", formatRatio(perf.sortino))
            PerfRow("Max drawdown", formatPercent(perf.maxDrawdown), perf.maxDrawdown)
        }
    }
}

/** A perf row whose value is tinted gain/loss by its sign. */
@Composable
private fun PerfRow(label: String, value: String, raw: Double?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = gainLossColor(raw))
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp, start = 4.dp),
    )
}

@Composable
private fun LineRow(line: ValuationLine, ccy: String) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(line.label, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
        Text(formatMoney(line.net, ccy), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * Native list row: name + value, a trailing chevron, whole-row ripple (when navigable). [offHours],
 * when present, is the off-hours print this line is valued at, captioned under the quantity;
 * [estimated] flags a fund priced from a nowcast tail rather than a published NAV.
 */
@Composable
private fun PositionRow(
    p: Position,
    ccy: String,
    offHours: Quotes.OffHoursPrint?,
    estimated: Boolean,
    onAssetClick: (String) -> Unit,
) {
    // Cash positions (null assetId) have no detail page and are not clickable.
    val clickMod = p.assetId?.let { id -> Modifier.clickable { onAssetClick(id) } } ?: Modifier
    Row(
        Modifier.fillMaxWidth().then(clickMod).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "${p.accountName} · ${p.assetName}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (p.kind == "security" && p.qty.signum() != 0) {
                Text(
                    formatQuantity(p.qty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (offHours != null) {
                Text(
                    formatOffHours(offHours),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (estimated) {
                Text(
                    "est.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            formatMoney(p.net, ccy),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (p.assetId != null) {
            Spacer(Modifier.size(4.dp))
            Chevron()
        } else {
            Spacer(Modifier.size(20.dp))
        }
    }
}

/** Subtle trailing chevron that signals a navigable native row. */
@Composable
private fun Chevron() {
    Icon(
        FinIcons.KeyboardArrowRight,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(20.dp),
    )
}
