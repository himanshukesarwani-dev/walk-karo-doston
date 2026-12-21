package com.traillog.steps.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.traillog.steps.data.DailyStepEntry
import com.traillog.steps.data.OverallAnalytics
import com.traillog.steps.data.StepMetricsCalculator
import com.traillog.steps.data.WalkSession
import com.traillog.steps.ui.theme.TrailPalette
import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun OverviewScreen(
    entries: List<DailyStepEntry>,
    walks: List<WalkSession>,
    analytics: OverallAnalytics,
    dailyGoal: Int,
    strideMeters: Double = StepMetricsCalculator.DEFAULT_STRIDE_METERS,
    onOpenDay: (dateKey: String, dateLabel: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val today = LocalDate.now()
    val currentMonth = YearMonth.from(today)
    var viewedMonth by remember { mutableStateOf(currentMonth) }
    var selectedDate by remember { mutableStateOf(today) }

    val entryMap = remember(entries) { entries.associateBy { it.date } }
    val walksByDate = remember(walks) { walks.groupBy { it.date } }
    val nf = NumberFormat.getIntegerInstance()
    val monthTitleFmt = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.getDefault())
    val goalGreen = TrailPalette.FitEmerald
    val closeAmber = TrailPalette.FitAmber

    val firstOfMonth = viewedMonth.atDay(1)
    val startPad = firstOfMonth.dayOfWeek.value - 1
    val daysInMonth = viewedMonth.lengthOfMonth()
    val totalSlots = ((startPad + daysInMonth + 6) / 7) * 7
    val rowsCount = totalSlots / 7

    val monthSummary = remember(viewedMonth, entryMap, dailyGoal, today) {
        computeMonthGoalSummary(viewedMonth, entryMap, dailyGoal, today)
    }

    val selectedKey = selectedDate.toString()
    val selectedSteps = entryMap[selectedKey]?.steps ?: 0
    val selectedWalks = walksByDate[selectedKey].orEmpty()
    val mappedKm = selectedWalks.sumOf { it.distanceMeters } / 1000.0
    val estKm = (selectedSteps * strideMeters) / 1000.0

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
    ) {
        // 1. Daily Goal Streak
        item(key = "streak_section") {
            GoalStreakCard(
                analytics = analytics,
                dailyGoal = dailyGoal,
                goalGreen = goalGreen,
                today = today,
                nf = nf
            )
            Spacer(modifier = Modifier.height(22.dp))
            HorizontalDivider(color = TrailPalette.RuleLine)
            Spacer(modifier = Modifier.height(20.dp))
        }

        // 2. Monthly Calendar + selected day steps pill
        item(key = "month_section") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = viewedMonth.format(monthTitleFmt),
                        style = MaterialTheme.typography.headlineSmall,
                        color = TrailPalette.InkPrimary
                    )
                    Text(
                        text = "${nf.format(monthSummary.totalSteps)} steps · ${nf.format(dailyGoal)}/day goal",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            viewedMonth = viewedMonth.minusMonths(1)
                            selectedDate = viewedMonth.atEndOfMonth().let { if (it.isAfter(today)) today else it }
                        },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
                            contentDescription = "Previous month",
                            tint = TrailPalette.InkPrimary,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    IconButton(
                        onClick = {
                            if (viewedMonth.isBefore(currentMonth)) {
                                viewedMonth = viewedMonth.plusMonths(1)
                                selectedDate = if (viewedMonth == currentMonth) today else viewedMonth.atDay(1)
                            }
                        },
                        enabled = viewedMonth.isBefore(currentMonth),
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = "Next month",
                            tint = if (viewedMonth.isBefore(currentMonth)) TrailPalette.InkPrimary else TrailPalette.InkDisabled,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MonthGoalPill(
                    count = monthSummary.goalsHit,
                    label = "On target",
                    accentColor = goalGreen,
                    modifier = Modifier.weight(1f)
                )
                MonthGoalPill(
                    count = monthSummary.goalsMissed,
                    label = "Missed",
                    accentColor = TrailPalette.InkPrimary,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                listOf("M", "T", "W", "T", "F", "S", "S").forEach { dow ->
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            text = dow,
                            style = MaterialTheme.typography.labelMedium,
                            color = TrailPalette.InkSecondary
                        )
                    }
                }
            }

            for (weekRow in 0 until rowsCount) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    for (col in 0 until 7) {
                        val slot = weekRow * 7 + col
                        val dayNum = slot - startPad + 1
                        if (dayNum < 1 || dayNum > daysInMonth) {
                            Box(modifier = Modifier.weight(1f).aspectRatio(0.95f))
                        } else {
                            val date = viewedMonth.atDay(dayNum)
                            val isFuture = date.isAfter(today)
                            val isToday = date == today
                            val isSelected = date == selectedDate
                            val daySteps = entryMap[date.toString()]?.steps ?: 0
                            val tier = if (isFuture) CalendarGoalTier.NONE else classifyCalendarGoalTier(daySteps, dailyGoal)
                            val stepLabel = if (isFuture) "" else formatCompactCalendarSteps(daySteps)

                            val dayNumColor = if (isFuture) TrailPalette.InkDisabled else TrailPalette.InkPrimary
                            val stepColor = when (tier) {
                                CalendarGoalTier.MET -> goalGreen
                                CalendarGoalTier.CLOSE -> closeAmber
                                CalendarGoalTier.BELOW -> TrailPalette.InkSecondary
                                CalendarGoalTier.NONE -> Color.Transparent
                            }

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .aspectRatio(0.95f)
                                    .padding(2.dp)
                                    .clip(CircleShape)
                                    .then(
                                        if (!isToday && isSelected) {
                                            Modifier
                                                .background(TrailPalette.StoneElevated, CircleShape)
                                                .border(1.dp, TrailPalette.RuleStrong, CircleShape)
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .clickable(enabled = !isFuture) { selectedDate = date },
                                contentAlignment = Alignment.Center
                            ) {
                                if (isToday) {
                                    val ringColor = TrailPalette.InkSecondary.copy(
                                        alpha = if (isSelected) 0.90f else 0.55f
                                    )
                                    Canvas(modifier = Modifier.fillMaxSize()) {
                                        val r = (minOf(size.width, size.height) / 2f) - 2.dp.toPx()
                                        drawCircle(
                                            color = ringColor,
                                            radius = r.coerceAtLeast(1f),
                                            style = Stroke(
                                                width = 1.4.dp.toPx(),
                                                pathEffect = PathEffect.dashPathEffect(
                                                    floatArrayOf(5.dp.toPx(), 4.dp.toPx()),
                                                    0f
                                                )
                                            )
                                        )
                                    }
                                }
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = dayNum.toString(),
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontSize = 13.sp,
                                            lineHeight = 15.sp,
                                            fontWeight = if (isToday || isSelected) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = dayNumColor
                                    )
                                    if (stepLabel.isNotEmpty()) {
                                        Spacer(modifier = Modifier.height(1.dp))
                                        Text(
                                            text = stepLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 9.5.sp,
                                                lineHeight = 11.sp,
                                                fontFeatureSettings = "tnum"
                                            ),
                                            color = stepColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Clip
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            val selectedLabel = formatCalendarSelectedDateLabel(selectedDate, today)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(TrailPalette.StoneSurface)
                    .border(1.dp, TrailPalette.RuleLine, RoundedCornerShape(18.dp))
                    .clickable { onOpenDay(selectedKey, selectedLabel) }
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selectedLabel,
                        style = MaterialTheme.typography.titleMedium,
                        color = TrailPalette.InkPrimary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    val sub = if (selectedWalks.isNotEmpty()) {
                        "View %.2f km · %d walk%s".format(
                            mappedKm,
                            selectedWalks.size,
                            if (selectedWalks.size == 1) "" else "s"
                        )
                    } else {
                        "~%.2f km · View day".format(estKm)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = sub,
                            style = MaterialTheme.typography.labelLarge,
                            color = TrailPalette.InkSecondary
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                            contentDescription = "View walks",
                            tint = TrailPalette.InkSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Text(
                    text = nf.format(selectedSteps),
                    style = MaterialTheme.typography.headlineSmall,
                    color = TrailPalette.InkPrimary
                )
            }
            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun GoalStreakCard(
    analytics: OverallAnalytics,
    dailyGoal: Int,
    goalGreen: Color,
    today: LocalDate,
    nf: NumberFormat
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = TrailPalette.StoneSurface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = "${analytics.currentStreak}",
                            style = MaterialTheme.typography.displayMedium,
                            color = if (analytics.currentStreak > 0) TrailPalette.FitAmber else TrailPalette.InkPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (analytics.currentStreak == 1) "day streak" else "days streak",
                            style = MaterialTheme.typography.titleMedium,
                            color = TrailPalette.InkSecondary,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    Text(
                        text = "Best ${analytics.bestStreak}d · ${nf.format(dailyGoal)} daily goal",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary
                    )
                }

                if (analytics.todayStreakActive) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = goalGreen.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = "Goal met today",
                            style = MaterialTheme.typography.labelMedium,
                            color = goalGreen,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = TrailPalette.RuleLine)
            Spacer(modifier = Modifier.height(14.dp))

            val streakFlags = analytics.lastSevenStreakDays
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                (6 downTo 0).forEachIndexed { idx, daysAgo ->
                    val d = today.minusDays(daysAgo.toLong())
                    val dow = d.dayOfWeek.getDisplayName(TextStyle.NARROW, Locale.getDefault())
                    val active = streakFlags.getOrNull(idx) == true
                    val isToday = daysAgo == 0
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        active -> goalGreen
                                        else -> TrailPalette.PuttyGround
                                    }
                                )
                                .border(
                                    width = 1.dp,
                                    color = when {
                                        active -> goalGreen
                                        isToday -> TrailPalette.Vermilion
                                        else -> TrailPalette.RuleLine
                                    },
                                    shape = CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (active) {
                                Icon(
                                    imageVector = Icons.Outlined.Check,
                                    contentDescription = "Goal met",
                                    tint = Color(0xFF0A140D),
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = dow,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isToday) TrailPalette.InkPrimary else TrailPalette.InkSecondary
                        )
                    }
                }
            }
        }
    }
}

internal data class MonthGoalSummary(
    val totalSteps: Int,
    val elapsedDays: Int,
    val goalsHit: Int,
    val goalsMissed: Int
)

internal fun computeMonthGoalSummary(
    month: YearMonth,
    entryMap: Map<String, DailyStepEntry>,
    dailyGoal: Int,
    today: LocalDate = LocalDate.now()
): MonthGoalSummary {
    val safeGoal = dailyGoal.coerceAtLeast(1)
    var totalSteps = 0
    var elapsedDays = 0
    var closedDays = 0
    var goalsHit = 0
    for (day in 1..month.lengthOfMonth()) {
        val date = month.atDay(day)
        if (date.isAfter(today)) continue
        elapsedDays++
        val steps = entryMap[date.toString()]?.steps ?: 0
        totalSteps += steps
        val hit = steps >= safeGoal
        if (hit) {
            goalsHit++
        }
        if (date.isBefore(today) || hit) {
            closedDays++
        }
    }
    return MonthGoalSummary(
        totalSteps = totalSteps,
        elapsedDays = elapsedDays,
        goalsHit = goalsHit,
        goalsMissed = (closedDays - goalsHit).coerceAtLeast(0)
    )
}

@Composable
private fun MonthGoalPill(
    count: Int,
    label: String,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val unit = if (count == 1) "day" else "days"
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = TrailPalette.StoneSurface,
        border = BorderStroke(1.dp, TrailPalette.RuleLine),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontFeatureSettings = "tnum"
                    ),
                    color = accentColor
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = unit,
                    style = MaterialTheme.typography.labelLarge,
                    color = TrailPalette.InkSecondary,
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = TrailPalette.InkSecondary
            )
        }
    }
}

internal enum class CalendarGoalTier {
    NONE,
    BELOW,
    CLOSE,
    MET
}

internal fun classifyCalendarGoalTier(steps: Int, dailyGoal: Int): CalendarGoalTier {
    if (steps <= 0) return CalendarGoalTier.NONE
    val safeGoal = dailyGoal.coerceAtLeast(1)
    return when {
        steps >= safeGoal -> CalendarGoalTier.MET
        steps * 4 >= safeGoal * 3 -> CalendarGoalTier.CLOSE
        else -> CalendarGoalTier.BELOW
    }
}

internal fun formatCompactCalendarSteps(steps: Int): String {
    if (steps <= 0) return ""
    if (steps < 1_000) return steps.toString()
    val tenths = (steps + 50) / 100
    return "${tenths / 10}.${tenths % 10}k"
}

internal fun formatCalendarSelectedDateLabel(
    selectedDate: LocalDate,
    today: LocalDate = LocalDate.now()
): String {
    return if (selectedDate == today) {
        "Today · ${selectedDate.format(DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()))}"
    } else {
        selectedDate.format(DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.getDefault()))
    }
}
