package org.koitharu.kotatsu.stats.ui.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.rememberNestedScrollInteropConnection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.koitharu.kotatsu.BuildConfig
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.wrap.ui.WrapTheme
import org.koitharu.kotatsu.wrap.ui.common.WrapHue
import java.util.Locale
import java.time.format.TextStyle as DateTextStyle

/**
 * Pure Google Material reading statistics screen modeled after Google Digital Wellbeing /
 * Google Fit: standard TopAppBar rhythm, Material TabRow, FilterChip row, OutlinedCard KPI
 * summary with hairline dividers, clean single-accent 7-day bar chart, and standard ListItem
 * rows for top series. Zero custom asymmetric shapes or multicolored tiles.
 */
@Composable
fun StatsScreenBento(
	state: StatsUiState = sampleStatsUiState(StatsRange.MONTH),
	modifier: Modifier = Modifier,
	onRangeSelect: (StatsRange) -> Unit = {},
	onAllCategoriesClick: () -> Unit = {},
	onCategoryToggle: (CategoryChip) -> Unit = {},
	onSeriesClick: (TopSeriesItem) -> Unit = {},
	onWrapClick: () -> Unit = {},
	onBackClick: (() -> Unit)? = null,
	onSeedDebugClick: (() -> Unit)? = null,
	onResetDebugClick: (() -> Unit)? = null,
	applyStatusBarsPadding: Boolean = true,
	extraBottomPadding: Dp = 0.dp,
) {
	WrapTheme {
		StatsContent(
			state = state,
			modifier = modifier,
			onRangeSelect = onRangeSelect,
			onAllCategoriesClick = onAllCategoriesClick,
			onCategoryToggle = onCategoryToggle,
			onSeriesClick = onSeriesClick,
			onWrapClick = onWrapClick,
			onBackClick = onBackClick,
			onSeedDebugClick = onSeedDebugClick,
			onResetDebugClick = onResetDebugClick,
			applyStatusBarsPadding = applyStatusBarsPadding,
			extraBottomPadding = extraBottomPadding,
		)
	}
}

@Composable
private fun StatsContent(
	state: StatsUiState,
	modifier: Modifier,
	onRangeSelect: (StatsRange) -> Unit,
	onAllCategoriesClick: () -> Unit,
	onCategoryToggle: (CategoryChip) -> Unit,
	onSeriesClick: (TopSeriesItem) -> Unit,
	onWrapClick: () -> Unit,
	onBackClick: (() -> Unit)?,
	onSeedDebugClick: (() -> Unit)?,
	onResetDebugClick: (() -> Unit)?,
	applyStatusBarsPadding: Boolean,
	extraBottomPadding: Dp,
) {
	val cs = MaterialTheme.colorScheme
	val nestedScroll = rememberNestedScrollInteropConnection()
	Column(
		modifier
			.fillMaxSize()
			.background(cs.surface)
			.nestedScroll(nestedScroll)
			.verticalScroll(rememberScrollState())
			.then(if (applyStatusBarsPadding) Modifier.statusBarsPadding() else Modifier)
			.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
			.padding(bottom = 24.dp + extraBottomPadding),
	) {
		StatsTopBar(
			state = state,
			onBackClick = onBackClick,
			onSeedDebugClick = onSeedDebugClick,
			onResetDebugClick = onResetDebugClick,
		)
		RangeTabs(selected = state.range, onSelect = onRangeSelect)
		if (state.categories.isNotEmpty()) {
			CategoryFilterRow(
				categories = state.categories,
				isUnfiltered = state.isUnfiltered,
				onAllClick = onAllCategoriesClick,
				onToggle = onCategoryToggle,
			)
		} else {
			Spacer(Modifier.height(12.dp))
		}
		if (state.isEmpty) {
			StatsEmptyCard(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
			if (state.showWrapBanner) {
				Spacer(Modifier.height(12.dp))
				WrapRow(state.wrapYear, onWrapClick)
			}
		} else {
			StatsBody(state, onSeriesClick, onWrapClick)
		}
	}
}

@Composable
private fun StatsTopBar(
	state: StatsUiState,
	onBackClick: (() -> Unit)?,
	onSeedDebugClick: (() -> Unit)?,
	onResetDebugClick: (() -> Unit)?,
) {
	val cs = MaterialTheme.colorScheme
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.height(64.dp)
			.padding(horizontal = if (onBackClick != null) 4.dp else 16.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		if (onBackClick != null) {
			IconButton(
				onClick = onBackClick,
				modifier = Modifier.size(48.dp),
			) {
				Icon(
					imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
					contentDescription = stringResource(R.string.back),
					tint = cs.onSurface,
				)
			}
			Spacer(Modifier.width(4.dp))
		}
		Text(
			text = stringResource(R.string.reading_stats),
			style = MaterialTheme.typography.titleLarge,
			color = cs.onSurface,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
			modifier = Modifier.weight(1f),
		)
		if (BuildConfig.DEBUG && onSeedDebugClick != null) {
			val action = if (state.isEmpty || onResetDebugClick == null) onSeedDebugClick else onResetDebugClick
			val label = if (state.isEmpty || onResetDebugClick == null) "Seed" else "Reset"
			TextButton(onClick = action) {
				Text(text = label)
			}
		}
	}
}

@Composable
private fun RangeTabs(
	selected: StatsRange,
	onSelect: (StatsRange) -> Unit,
) {
	val ranges = StatsRange.entries
	TabRow(
		selectedTabIndex = selected.ordinal,
		containerColor = MaterialTheme.colorScheme.surface,
		contentColor = MaterialTheme.colorScheme.primary,
		divider = { HorizontalDivider() },
	) {
		ranges.forEach { range ->
			Tab(
				selected = range == selected,
				onClick = { onSelect(range) },
				text = {
					Text(
						text = stringResource(range.titleResId),
						maxLines = 1,
						overflow = TextOverflow.Ellipsis,
						style = MaterialTheme.typography.titleSmall,
					)
				},
			)
		}
	}
}

@Composable
private fun CategoryFilterRow(
	categories: List<CategoryChip>,
	isUnfiltered: Boolean,
	onAllClick: () -> Unit,
	onToggle: (CategoryChip) -> Unit,
) {
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.horizontalScroll(rememberScrollState())
			.padding(horizontal = 16.dp, vertical = 12.dp),
		horizontalArrangement = Arrangement.spacedBy(8.dp),
	) {
		FilterChip(
			selected = isUnfiltered,
			onClick = onAllClick,
			label = { Text("All", maxLines = 1) },
		)
		categories.forEach { chip ->
			FilterChip(
				selected = chip.isSelected,
				onClick = { onToggle(chip) },
				label = { Text(chip.title, maxLines = 1) },
			)
		}
	}
}

@Composable
private fun StatsBody(
	state: StatsUiState,
	onSeriesClick: (TopSeriesItem) -> Unit,
	onWrapClick: () -> Unit,
) {
	val cs = MaterialTheme.colorScheme
	Column {
		OverviewCard(state)
		Spacer(Modifier.height(16.dp))
		WeeklyActivityCard(state)
		if (state.showWrapBanner) {
			Spacer(Modifier.height(16.dp))
			WrapRow(state.wrapYear, onWrapClick)
		}
		Spacer(Modifier.height(24.dp))
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.padding(horizontal = 16.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Text(
				text = "Top series",
				style = MaterialTheme.typography.titleMedium,
				color = cs.onSurface,
				modifier = Modifier.weight(1f),
			)
			Text(
				text = "${state.seriesCount} read",
				style = MaterialTheme.typography.bodySmall,
				color = cs.onSurfaceVariant,
			)
		}
		Spacer(Modifier.height(8.dp))
		HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
		val shown = state.topSeries.take(10)
		shown.forEachIndexed { index, item ->
			SeriesListItem(item = item, hue = seriesHue(index)) { onSeriesClick(item) }
			HorizontalDivider(modifier = Modifier.padding(start = 84.dp, end = 16.dp))
		}
		val more = state.seriesCount - shown.size
		val moreMinutes = state.otherMinutes + state.topSeries.drop(shown.size).sumOf { it.minutes }
		if (more > 0 && moreMinutes > 0) {
			Text(
				text = "+ $more more series · ${formatDuration(moreMinutes)}",
				style = MaterialTheme.typography.bodySmall,
				color = cs.onSurfaceVariant,
				modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
			)
		}
	}
}

@Composable
private fun OverviewCard(state: StatsUiState) {
	val cs = MaterialTheme.colorScheme
	OutlinedCard(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp),
		shape = RoundedCornerShape(12.dp),
	) {
		Column(modifier = Modifier.padding(16.dp)) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Icon(
					painter = painterResource(R.drawable.ic_timer),
					contentDescription = null,
					tint = cs.primary,
					modifier = Modifier.size(20.dp),
				)
				Spacer(Modifier.width(8.dp))
				Text(
					text = "Reading time",
					style = MaterialTheme.typography.titleSmall,
					color = cs.onSurfaceVariant,
					modifier = Modifier.weight(1f),
				)
				Text(
					text = state.trendText(),
					style = MaterialTheme.typography.labelMedium,
					color = cs.primary,
				)
			}
			Spacer(Modifier.height(8.dp))
			Text(
				text = formatDuration(state.totalMinutes),
				style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"),
				color = cs.onSurface,
				maxLines = 1,
			)
			val subtitle = if (state.range == StatsRange.DAY) {
				val prev = state.previousMinutes ?: 0
				if (prev > 0) "Yesterday ${formatDuration(prev)}" else "Today's total"
			} else {
				"Average ${formatDuration(state.dailyAverageMinutes)} per day"
			}
			Text(
				text = subtitle,
				style = MaterialTheme.typography.bodySmall,
				color = cs.onSurfaceVariant,
			)
			Spacer(Modifier.height(16.dp))
			HorizontalDivider()
			Spacer(Modifier.height(12.dp))
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
			) {
				MetricCell(
					value = "${state.currentStreak}d",
					label = "Streak (best ${state.longestStreak}d)",
					modifier = Modifier.weight(1f),
				)
				VerticalDivider(modifier = Modifier.height(36.dp))
				MetricCell(
					value = formatShortCount(state.pagesRead),
					label = "${formatShortCount(state.chaptersRead)} chapters",
					modifier = Modifier.weight(1f),
				)
			}
			Spacer(Modifier.height(12.dp))
			HorizontalDivider()
			Spacer(Modifier.height(12.dp))
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
			) {
				MetricCell(
					value = formatShortCount(state.seriesCount),
					label = "Series",
					modifier = Modifier.weight(1f),
				)
				VerticalDivider(modifier = Modifier.height(36.dp))
				MetricCell(
					value = formatShortCount(state.sessions),
					label = "Sessions",
					modifier = Modifier.weight(1f),
				)
				VerticalDivider(modifier = Modifier.height(36.dp))
				MetricCell(
					value = formatDuration(state.minutesPerSession),
					label = "Avg / session",
					modifier = Modifier.weight(1f),
				)
			}
		}
	}
}

@Composable
private fun MetricCell(
	value: String,
	label: String,
	modifier: Modifier = Modifier,
) {
	val cs = MaterialTheme.colorScheme
	Column(
		modifier = modifier.padding(horizontal = 8.dp),
		horizontalAlignment = Alignment.CenterHorizontally,
	) {
		Text(
			text = value,
			style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
			color = cs.onSurface,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
		)
		Spacer(Modifier.height(2.dp))
		Text(
			text = label,
			style = MaterialTheme.typography.bodySmall,
			color = cs.onSurfaceVariant,
			maxLines = 1,
			overflow = TextOverflow.Ellipsis,
		)
	}
}

@Composable
private fun WeeklyActivityCard(state: StatsUiState) {
	val cs = MaterialTheme.colorScheme
	val week = state.lastSevenDays
	val max = week.maxOfOrNull { it.minutes }?.coerceAtLeast(1) ?: 1
	val peakIndex = week.indices.maxByOrNull { week[it].minutes } ?: -1
	OutlinedCard(
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp),
		shape = RoundedCornerShape(12.dp),
	) {
		Column(modifier = Modifier.padding(16.dp)) {
			Row(
				modifier = Modifier.fillMaxWidth(),
				verticalAlignment = Alignment.CenterVertically,
			) {
				Column(modifier = Modifier.weight(1f)) {
					Text(
						text = "Last 7 days",
						style = MaterialTheme.typography.titleMedium,
						color = cs.onSurface,
					)
					Text(
						text = "${formatDuration(week.sumOf { it.minutes })} · ${week.count { it.minutes > 0 }} of 7 active days",
						style = MaterialTheme.typography.bodySmall,
						color = cs.onSurfaceVariant,
					)
				}
				if (peakIndex >= 0 && week[peakIndex].minutes > 0) {
					val dayName = week[peakIndex].date.dayOfWeek.getDisplayName(
						DateTextStyle.SHORT,
						Locale.getDefault(),
					)
					Text(
						text = "Peak: $dayName",
						style = MaterialTheme.typography.labelMedium,
						color = cs.primary,
					)
				}
			}
			Spacer(Modifier.height(16.dp))
			Row(
				modifier = Modifier
					.fillMaxWidth()
					.height(144.dp),
				horizontalArrangement = Arrangement.spacedBy(8.dp),
			) {
				week.forEachIndexed { index, day ->
					val isToday = day.date == state.today
					val isPeak = index == peakIndex && day.minutes > 0
					val fraction = if (day.minutes > 0) {
						(day.minutes.toFloat() / max).coerceAtLeast(0.06f)
					} else 0f
					Column(
						modifier = Modifier
							.weight(1f)
							.fillMaxHeight(),
						horizontalAlignment = Alignment.CenterHorizontally,
					) {
						Box(
							modifier = Modifier
								.weight(1f)
								.fillMaxWidth()
								.clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
								.background(cs.surfaceVariant.copy(alpha = 0.4f)),
							contentAlignment = Alignment.BottomCenter,
						) {
							if (fraction > 0f) {
								Box(
									modifier = Modifier
										.fillMaxWidth()
										.fillMaxHeight(fraction)
										.clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
										.background(if (isPeak || isToday) cs.primary else cs.primary.copy(alpha = 0.45f)),
								)
							}
						}
						Spacer(Modifier.height(6.dp))
						Text(
							text = day.date.dayOfWeek.getDisplayName(DateTextStyle.NARROW, Locale.getDefault()),
							style = MaterialTheme.typography.labelSmall,
							color = if (isToday) cs.primary else cs.onSurfaceVariant,
						)
					}
				}
			}
		}
	}
}

@Composable
private fun WrapRow(year: Int, onClick: () -> Unit) {
	val cs = MaterialTheme.colorScheme
	OutlinedCard(
		onClick = onClick,
		modifier = Modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp),
		shape = RoundedCornerShape(12.dp),
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.padding(16.dp),
			verticalAlignment = Alignment.CenterVertically,
		) {
			Icon(
				painter = painterResource(R.drawable.ic_wrap),
				contentDescription = null,
				tint = cs.primary,
				modifier = Modifier.size(24.dp),
			)
			Spacer(Modifier.width(16.dp))
			Column(modifier = Modifier.weight(1f)) {
				Text(
					text = stringResource(R.string.wrap_banner_title, year),
					style = MaterialTheme.typography.titleSmall,
					color = cs.onSurface,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
				)
				Text(
					text = stringResource(R.string.wrap_banner_text),
					style = MaterialTheme.typography.bodySmall,
					color = cs.onSurfaceVariant,
					maxLines = 2,
					overflow = TextOverflow.Ellipsis,
				)
			}
			Icon(
				imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
				contentDescription = null,
				tint = cs.onSurfaceVariant,
			)
		}
	}
}

@Composable
private fun SeriesListItem(
	item: TopSeriesItem,
	hue: WrapHue,
	onClick: () -> Unit,
) {
	val cs = MaterialTheme.colorScheme
	Row(
		modifier = Modifier
			.fillMaxWidth()
			.clickable(onClick = onClick)
			.padding(horizontal = 16.dp, vertical = 12.dp),
		verticalAlignment = Alignment.CenterVertically,
	) {
		StatsCover(
			title = item.title,
			coverUrl = item.coverUrl,
			hue = hue,
			caption = item.source,
			source = item.mangaSource,
			fallbackCoverUrl = item.fallbackCoverUrl,
			shape = RoundedCornerShape(8.dp),
			modifier = Modifier
				.width(52.dp)
				.height(74.dp),
		)
		Spacer(Modifier.width(16.dp))
		Column(modifier = Modifier.weight(1f)) {
			Row(verticalAlignment = Alignment.CenterVertically) {
				Text(
					text = item.title,
					style = MaterialTheme.typography.bodyLarge,
					color = cs.onSurface,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis,
					modifier = Modifier.weight(1f),
				)
				Spacer(Modifier.width(8.dp))
				Text(
					text = formatDuration(item.minutes),
					style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
					color = cs.onSurfaceVariant,
					maxLines = 1,
				)
			}
			Spacer(Modifier.height(2.dp))
			Text(
				text = "${item.source} · ${formatShortCount(item.chaptersRead)} ch · ${formatShortCount(item.pagesRead)} pages",
				style = MaterialTheme.typography.bodySmall,
				color = cs.onSurfaceVariant,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
			Spacer(Modifier.height(8.dp))
			Row(verticalAlignment = Alignment.CenterVertically) {
				LinearProgressIndicator(
					progress = { item.progress.coerceIn(0f, 1f) },
					modifier = Modifier
						.weight(1f)
						.height(4.dp)
						.clip(RoundedCornerShape(2.dp)),
					color = cs.primary,
					trackColor = cs.surfaceVariant,
				)
				Spacer(Modifier.width(8.dp))
				Text(
					text = if (item.isFinished) "Finished" else formatPercent(item.progress),
					style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
					color = cs.onSurfaceVariant,
					maxLines = 1,
				)
			}
		}
	}
}
