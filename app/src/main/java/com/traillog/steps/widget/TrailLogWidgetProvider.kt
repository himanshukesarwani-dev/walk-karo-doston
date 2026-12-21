package com.traillog.steps.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.traillog.steps.MainActivity
import com.traillog.steps.R
import com.traillog.steps.data.StepDatabaseHelper
import java.text.NumberFormat
import java.time.LocalDate

class TrailLogWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateWidget(context, appWidgetManager, appWidgetId)
        }
    }

    companion object {
        fun requestUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, TrailLogWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isEmpty()) return
            for (id in ids) {
                updateWidget(context, manager, id)
            }
        }

        private fun updateWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = context.getSharedPreferences("traillog_prefs", Context.MODE_PRIVATE)
            val goal = prefs.getInt("daily_goal", 8000).coerceAtLeast(1)
            val db = StepDatabaseHelper(context.applicationContext)
            val entries: List<com.traillog.steps.data.DailyStepEntry>
            val walks: List<com.traillog.steps.data.WalkSession>
            try {
                entries = db.getAllEntries()
                walks = db.getAllWalkSessions()
            } finally {
                db.close()
            }

            val today = LocalDate.now()
            val todayKey = today.toString()
            val todaySteps = entries.firstOrNull { it.date == todayKey }?.steps ?: 0
            val weekKeys = (0L..6L).map { today.minusDays(it).toString() }.toSet()
            val weekSteps = entries.filter { it.date in weekKeys }.sumOf { it.steps }
            val todayWalks = walks.filter { it.date == todayKey }

            val nf = NumberFormat.getIntegerInstance()
            val progressPct = ((todaySteps * 100L) / goal).toInt().coerceIn(0, 100)
            val goalTag = if (todaySteps >= goal) "Goal met" else "Goal ${nf.format(goal)}"
            val subtitle = if (todayWalks.isNotEmpty()) {
                val km = todayWalks.sumOf { it.distanceMeters } / 1000.0
                "${todayWalks.size} walk${if (todayWalks.size == 1) "" else "s"} (%.1f km) • $goalTag".format(km)
            } else {
                "$goalTag • 7-day: ${nf.format(weekSteps)}"
            }

            val openIntent = Intent(context, MainActivity::class.java)
            val pendingIntent = PendingIntent.getActivity(
                context,
                1,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val views = RemoteViews(context.packageName, R.layout.traillog_widget).apply {
                setTextViewText(R.id.widget_steps, "${nf.format(todaySteps)} steps")
                setProgressBar(R.id.widget_progress, 100, progressPct, false)
                setTextViewText(R.id.widget_subtitle, subtitle)
                setOnClickPendingIntent(R.id.widget_root, pendingIntent)
            }
            manager.updateAppWidget(appWidgetId, views)
        }
    }
}
