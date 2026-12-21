package com.traillog.steps.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import java.time.Instant

class StepDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_ENTRIES (
                $COL_DATE TEXT PRIMARY KEY,
                $COL_STEPS INTEGER NOT NULL DEFAULT 0,
                $COL_NOTE TEXT NOT NULL DEFAULT '',
                $COL_TAG TEXT NOT NULL DEFAULT '',
                $COL_UPDATED_AT TEXT NOT NULL
            )
            """.trimIndent()
        )
        createWalksTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createWalksTable(db)
        }
        if (oldVersion < 3) {
            runCatching {
                db.execSQL("ALTER TABLE $TABLE_WALKS ADD COLUMN $COL_WALK_BREAKS TEXT NOT NULL DEFAULT '[]'")
            }
        }
    }

    private fun createWalksTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_WALKS (
                $COL_WALK_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_DATE TEXT NOT NULL,
                $COL_WALK_TITLE TEXT NOT NULL,
                $COL_WALK_START INTEGER NOT NULL,
                $COL_WALK_END INTEGER NOT NULL,
                $COL_STEPS INTEGER NOT NULL DEFAULT 0,
                $COL_WALK_DISTANCE REAL NOT NULL DEFAULT 0,
                $COL_WALK_POINTS TEXT NOT NULL DEFAULT '[]',
                $COL_WALK_BREAKS TEXT NOT NULL DEFAULT '[]'
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_walks_date ON $TABLE_WALKS($COL_DATE)"
        )
    }

    fun getAllEntries(): List<DailyStepEntry> {
        val result = mutableListOf<DailyStepEntry>()
        readableDatabase.query(
            TABLE_ENTRIES,
            arrayOf(COL_DATE, COL_STEPS, COL_NOTE, COL_TAG, COL_UPDATED_AT),
            null,
            null,
            null,
            null,
            "$COL_DATE DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    DailyStepEntry(
                        date = cursor.getString(0),
                        steps = cursor.getInt(1),
                        note = cursor.getString(2),
                        tag = WalkTag.fromLabel(cursor.getString(3)),
                        updatedAt = cursor.getString(4)
                    )
                )
            }
        }
        return result
    }

    fun getEntry(date: String): DailyStepEntry? {
        readableDatabase.query(
            TABLE_ENTRIES,
            arrayOf(COL_DATE, COL_STEPS, COL_NOTE, COL_TAG, COL_UPDATED_AT),
            "$COL_DATE = ?",
            arrayOf(date),
            null,
            null,
            null
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                return DailyStepEntry(
                    date = cursor.getString(0),
                    steps = cursor.getInt(1),
                    note = cursor.getString(2),
                    tag = WalkTag.fromLabel(cursor.getString(3)),
                    updatedAt = cursor.getString(4)
                )
            }
        }
        return null
    }

    fun incrementStepsForDate(date: String, deltaSteps: Int): DailyStepEntry {
        val db = writableDatabase
        val now = Instant.now().toString()
        db.beginTransaction()
        try {
            val existing = getEntry(date)
            val newSteps = ((existing?.steps ?: 0) + deltaSteps).coerceAtLeast(0)
            val values = ContentValues().apply {
                put(COL_DATE, date)
                put(COL_STEPS, newSteps)
                put(COL_NOTE, existing?.note ?: "")
                put(COL_TAG, existing?.tag?.label ?: "")
                put(COL_UPDATED_AT, now)
            }
            db.insertWithOnConflict(TABLE_ENTRIES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            return DailyStepEntry(
                date = date,
                steps = newSteps,
                note = existing?.note ?: "",
                tag = existing?.tag ?: WalkTag.NONE,
                updatedAt = now
            )
        } finally {
            db.endTransaction()
        }
    }

    fun updateNoteAndTag(date: String, note: String, tag: WalkTag) {
        val db = writableDatabase
        val now = Instant.now().toString()
        db.beginTransaction()
        try {
            val existing = getEntry(date)
            val values = ContentValues().apply {
                put(COL_DATE, date)
                put(COL_STEPS, existing?.steps ?: 0)
                put(COL_NOTE, note.trim())
                put(COL_TAG, tag.label)
                put(COL_UPDATED_AT, now)
            }
            db.insertWithOnConflict(TABLE_ENTRIES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteEntry(date: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TABLE_ENTRIES, "$COL_DATE = ?", arrayOf(date))
            db.delete(TABLE_WALKS, "$COL_DATE = ?", arrayOf(date))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun resetStepsForDate(date: String) {
        val db = writableDatabase
        val now = Instant.now().toString()
        db.beginTransaction()
        try {
            val existing = getEntry(date)
            val values = ContentValues().apply {
                put(COL_DATE, date)
                put(COL_STEPS, 0)
                put(COL_NOTE, existing?.note ?: "")
                put(COL_TAG, existing?.tag?.label ?: "")
                put(COL_UPDATED_AT, now)
            }
            db.insertWithOnConflict(TABLE_ENTRIES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun insertWalkSession(session: WalkSession): Long {
        val values = walkContentValues(session)
        return writableDatabase.insert(TABLE_WALKS, null, values)
    }

    fun updateWalkSession(session: WalkSession): Int {
        if (session.id <= 0L) return 0
        val values = walkContentValues(session)
        return writableDatabase.update(
            TABLE_WALKS,
            values,
            "$COL_WALK_ID = ?",
            arrayOf(session.id.toString())
        )
    }

    private fun walkContentValues(session: WalkSession): ContentValues {
        return ContentValues().apply {
            put(COL_DATE, session.date)
            put(COL_WALK_TITLE, session.title)
            put(COL_WALK_START, session.startTimeMs)
            put(COL_WALK_END, session.endTimeMs)
            put(COL_STEPS, session.steps)
            put(COL_WALK_DISTANCE, session.distanceMeters)
            put(COL_WALK_POINTS, encodePoints(session.points))
            put(COL_WALK_BREAKS, encodeBreaks(session.effectiveBreaks))
        }
    }

    fun getAllWalkSessions(): List<WalkSession> {
        val result = mutableListOf<WalkSession>()
        readableDatabase.query(
            TABLE_WALKS,
            arrayOf(
                COL_WALK_ID,
                COL_DATE,
                COL_WALK_TITLE,
                COL_WALK_START,
                COL_WALK_END,
                COL_STEPS,
                COL_WALK_DISTANCE,
                COL_WALK_POINTS,
                COL_WALK_BREAKS
            ),
            null,
            null,
            null,
            null,
            "$COL_WALK_START DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    WalkSession(
                        id = cursor.getLong(0),
                        date = cursor.getString(1),
                        title = cursor.getString(2),
                        startTimeMs = cursor.getLong(3),
                        endTimeMs = cursor.getLong(4),
                        steps = cursor.getInt(5),
                        distanceMeters = cursor.getDouble(6),
                        points = decodePoints(cursor.getString(7)),
                        breaks = decodeBreaks(cursor.getString(8))
                    )
                )
            }
        }
        return result
    }

    fun deleteWalkSession(walkId: Long) {
        writableDatabase.delete(TABLE_WALKS, "$COL_WALK_ID = ?", arrayOf(walkId.toString()))
    }

    fun replaceMergedWalkSession(merged: WalkSession, redundantIds: List<Long>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (merged.id > 0L) {
                db.update(TABLE_WALKS, walkContentValues(merged), "$COL_WALK_ID = ?", arrayOf(merged.id.toString()))
            } else {
                db.insert(TABLE_WALKS, null, walkContentValues(merged))
            }
            for (rid in redundantIds) {
                if (rid != merged.id && rid > 0L) {
                    db.delete(TABLE_WALKS, "$COL_WALK_ID = ?", arrayOf(rid.toString()))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun runInTransaction(block: () -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun mergeImportedEntry(entry: DailyStepEntry) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = getEntry(entry.date)
            val mergedSteps = maxOf(existing?.steps ?: 0, entry.steps.coerceAtLeast(0))
            val mergedNote = when {
                existing?.note?.isNotBlank() == true -> existing.note
                else -> entry.note.trim()
            }
            val mergedTag = when {
                existing != null && existing.tag != WalkTag.NONE -> existing.tag
                else -> entry.tag
            }
            val mergedUpdatedAt = existing?.updatedAt?.takeIf { it.isNotBlank() } ?: entry.updatedAt
            val values = ContentValues().apply {
                put(COL_DATE, entry.date)
                put(COL_STEPS, mergedSteps)
                put(COL_NOTE, mergedNote)
                put(COL_TAG, mergedTag.label)
                put(COL_UPDATED_AT, mergedUpdatedAt)
            }
            db.insertWithOnConflict(TABLE_ENTRIES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun hasWalkSession(startTimeMs: Long, endTimeMs: Long): Boolean {
        readableDatabase.query(
            TABLE_WALKS,
            arrayOf(COL_WALK_ID),
            "$COL_WALK_START = ? AND $COL_WALK_END = ?",
            arrayOf(startTimeMs.toString(), endTimeMs.toString()),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun encodePoints(points: List<RoutePoint>): String {
        val arr = JSONArray()
        for (p in points) {
            arr.put(
                JSONArray().apply {
                    put(p.lat)
                    put(p.lng)
                    put(p.timestampMs)
                    put(p.accuracyM.toDouble())
                }
            )
        }
        return arr.toString()
    }

    private fun decodePoints(raw: String): List<RoutePoint> {
        val out = mutableListOf<RoutePoint>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.getJSONArray(i)
                out.add(
                    RoutePoint(
                        lat = item.getDouble(0),
                        lng = item.getDouble(1),
                        timestampMs = item.getLong(2),
                        accuracyM = item.optDouble(3, 0.0).toFloat()
                    )
                )
            }
        }
        return out
    }

    companion object {
        internal fun encodeBreaks(breaks: List<WalkBreak>): String {
            return breaks.joinToString(prefix = "[", postfix = "]", separator = ",") { b ->
                val lat = b.lat
                val lng = b.lng
                if (lat != null && lat.isFinite() && lng != null && lng.isFinite()) {
                    "[${b.startTimeMs},${b.endTimeMs},$lat,$lng]"
                } else {
                    "[${b.startTimeMs},${b.endTimeMs}]"
                }
            }
        }

        internal fun decodeBreaks(raw: String?): List<WalkBreak> {
            if (raw.isNullOrBlank()) return emptyList()
            val out = mutableListOf<WalkBreak>()
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONArray(i)
                    val lat = if (item.length() > 2 && !item.isNull(2)) {
                        item.optDouble(2, Double.NaN).takeIf { !it.isNaN() }
                    } else null
                    val lng = if (item.length() > 3 && !item.isNull(3)) {
                        item.optDouble(3, Double.NaN).takeIf { !it.isNaN() }
                    } else null
                    out.add(
                        WalkBreak(
                            startTimeMs = item.getLong(0),
                            endTimeMs = item.getLong(1),
                            lat = lat,
                            lng = lng
                        )
                    )
                }
            }
            return out
        }

        private const val DB_NAME = "traillog_steps.db"
        private const val DB_VERSION = 3
        private const val TABLE_ENTRIES = "daily_entries"
        private const val TABLE_WALKS = "walk_sessions"
        private const val COL_DATE = "date"
        private const val COL_STEPS = "steps"
        private const val COL_NOTE = "note"
        private const val COL_TAG = "tag"
        private const val COL_UPDATED_AT = "updated_at"
        private const val COL_WALK_ID = "id"
        private const val COL_WALK_TITLE = "title"
        private const val COL_WALK_START = "start_time_ms"
        private const val COL_WALK_END = "end_time_ms"
        private const val COL_WALK_DISTANCE = "distance_meters"
        private const val COL_WALK_POINTS = "points_json"
        private const val COL_WALK_BREAKS = "breaks_json"
    }
}
