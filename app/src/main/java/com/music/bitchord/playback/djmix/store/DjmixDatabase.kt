package com.music.bitchord.playback.djmix.store

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.music.bitchord.playback.smart.AnalysisLog

/**
 * Persistent `djmix.db` store (Stage 3 Wave 3B-2, B3.1 + ADR 0006).
 *
 * Direct `SQLiteOpenHelper` with WAL mode — the same 4-table schema as the
 * Room design, minus the Kotlin 2.3.20 KSP build-time overhead (ADR 0006
 * addendum). Table/column parity with Room is the contract; the pure-JVM
 * contract test asserts the SQL constants below verbatim.
 *
 * Data access lives in [DjmixAnalysisStore]; this class owns only the
 * database file, its schema, and write-ahead logging setup.
 */
class DjmixDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, SCHEMA_VERSION) {

    init {
        // API 16+; minSdk is 26. WAL lets the queue worker read while the
        // playback path writes, without blocking either.
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // NORMAL synchronous is the WAL companion: durable across process
        // death, without paying FULL's fsync per write.
        runCatching {
            db.execSQL("PRAGMA journal_mode=WAL;")
            db.execSQL("PRAGMA synchronous=NORMAL;")
        }.onFailure { AnalysisLog.warn("djmix.db pragma setup failed", it) }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(CREATE_TRACK_ANALYSIS)
        db.execSQL(CREATE_STEM_INDEX)
        db.execSQL(CREATE_TRANSITION_HISTORY)
        db.execSQL(CREATE_PREFERENCE)
        db.execSQL(CREATE_CONTEXT_PROFILE)
        db.execSQL(CREATE_CONTEXT_FEEDBACK)
        db.execSQL(INDEX_TRACK_ANALYSIS_TRACK)
        db.execSQL(INDEX_STEM_LAST_USED)
        db.execSQL(INDEX_STEM_TRACK)
        db.execSQL(INDEX_TRANSITION_CREATED)
        db.execSQL(INDEX_TRANSITION_PAIR)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // vc108 Wave 1-C: strictly non-destructive. Every step is additive
        // (ALTER TABLE ... ADD COLUMN / new tables); vc107 rows are never
        // dropped and stay readable through the JSON payload's defaults.
        // Idempotent: each statement is executed only when its column/table is
        // actually missing, so a partially-applied upgrade or a replay is safe.
        val existingColumns = columnsOf(db, TABLE_TRACK_ANALYSIS)
        for (statement in migrationPlan(oldVersion, newVersion)) {
            runCatching {
                if (statement.startsWith(ALTER_COLUMN_PREFIX.format(TABLE_TRACK_ANALYSIS))) {
                    val column = statement.substringAfter("ADD COLUMN ").substringBefore(" ").trim()
                    if (column in existingColumns) return@runCatching // already applied: replay-safe
                }
                db.execSQL(statement)
            }.onFailure { AnalysisLog.warn("djmix.db migration step skipped: $statement", it) }
        }
        // Creates any still-missing tables and indexes (every CREATE uses IF
        // NOT EXISTS), without touching existing rows.
        onCreate(db)
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Rows written by a newer schema stay: the extra column defaults
        // safely and this version's SQL uses explicit column lists, while the
        // payload JSON decodes with ignoreUnknownKeys.
        onCreate(db)
    }

    companion object {
        const val DB_NAME = "djmix.db"
        const val SCHEMA_VERSION = 3

        /** Blocking: call on an I/O worker before publishing the analysis store. */
        fun openOrNull(context: Context): DjmixDatabase? {
            var helper: DjmixDatabase? = null
            fun closeFailedHelper() {
                runCatching { helper?.close() }
                    .onFailure { Log.w("BitChordMix", "djmix.db failed helper could not close", it) }
                helper = null
            }
            fun open(): DjmixDatabase = DjmixDatabase(context).also {
                helper = it
                // SQLiteOpenHelper construction alone does not open the file.
                it.writableDatabase
            }

            return runCatching { open() }
                .recoverCatching { error ->
                    Log.w("BitChordMix", "djmix.db open failed; deleting cache and retrying once", error)
                    closeFailedHelper()
                    // Context.deleteDatabase also removes SQLite journal/WAL sidecars.
                    check(context.deleteDatabase(DB_NAME) || !context.getDatabasePath(DB_NAME).exists()) {
                        "djmix.db cache could not be deleted"
                    }
                    open()
                }
                .onFailure { error ->
                    Log.w("BitChordMix", "djmix.db unavailable; continuing without cached analysis", error)
                    closeFailedHelper()
                }
                .getOrNull()
        }

        const val TABLE_TRACK_ANALYSIS = "track_analysis"
        const val TABLE_STEM_INDEX = "stem_index"
        const val TABLE_TRANSITION_HISTORY = "transition_history"
        const val TABLE_PREFERENCE = "preference"

        // Column names shared by DjmixAnalysisStore's SQL.
        const val COL_TRACK_ID = "track_id"
        const val COL_CONTENT_HASH = "content_hash"
        const val COL_SCHEMA_VERSION = "schema_version"
        const val COL_PAYLOAD = "payload"
        const val COL_MODEL_VERSIONS = "model_versions"
        const val COL_LEVEL = "level"
        const val COL_CREATED_AT = "created_at"
        const val COL_WINDOW_START_MS = "window_start_ms"
        const val COL_WINDOW_END_MS = "window_end_ms"
        const val COL_MODEL_ID = "model_id"
        const val COL_FILE_PATH = "file_path"
        const val COL_BYTES = "bytes"
        const val COL_LAST_USED = "last_used"
        const val COL_ID = "id"
        const val COL_OUT_ID = "out_id"
        const val COL_IN_ID = "in_id"
        const val COL_PLAN_ID = "plan_id"
        const val COL_RECIPE = "recipe"
        const val COL_PATH = "path"
        const val COL_TIMINGS_JSON = "timings_json"
        const val COL_OUTCOME = "outcome"
        const val COL_RATING = "rating"
        const val COL_PREF_KEY = "pref_key"
        const val COL_WEIGHT = "weight"
        const val COL_SAMPLE_COUNT = "sample_count"
        const val COL_UPDATED_AT = "updated_at"

        /**
         * vc108 Wave 1-C: perception pass marker on analysis rows. Rows written
         * before schema 2 (vc107 caches) carry the default 0 and remain fully
         * readable; Wave 2 stamps rows enriched by the perception pass.
         */
        const val COL_PERCEPTION_VERSION = "perception_version"

        /** Shared prefix for the additive column migrations this schema applies. */
        private const val ALTER_COLUMN_PREFIX = "ALTER TABLE %s ADD COLUMN "

        /**
         * The ordered, additive statements that take a `track_analysis` table
         * from [oldVersion] to [newVersion]. Steps for versions at or above
         * [newVersion] are skipped; an up-to-date database gets an empty plan.
         * Pure (no I/O), so the JVM contract test pins the exact upgrade path.
         */
        fun migrationPlan(oldVersion: Int, newVersion: Int): List<String> {
            if (oldVersion >= newVersion) return emptyList()
            val plan = ArrayList<String>()
            for (from in oldVersion until newVersion) {
                when (from) {
                    1 -> plan += "ALTER TABLE $TABLE_TRACK_ANALYSIS ADD COLUMN " +
                        "$COL_PERCEPTION_VERSION INTEGER NOT NULL DEFAULT 0"
                    // Future steps append here; never a DROP TABLE.
                }
            }
            return plan
        }

        /** Column names of [table] as it exists right now (PRAGMA table_info). */
        private fun columnsOf(db: SQLiteDatabase, table: String): Set<String> = runCatching {
            db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                val names = HashSet<String>(cursor.count)
                while (cursor.moveToNext()) names += cursor.getString(nameIndex)
                names
            }
        }.getOrDefault(emptySet())

        val CREATE_TRACK_ANALYSIS = """
            CREATE TABLE IF NOT EXISTS track_analysis(
              track_id TEXT NOT NULL,
              content_hash TEXT NOT NULL,
              schema_version INTEGER NOT NULL,
              payload BLOB NOT NULL,
              model_versions TEXT NOT NULL,
              level TEXT NOT NULL,
              created_at INTEGER NOT NULL,
              perception_version INTEGER NOT NULL DEFAULT 0,
              PRIMARY KEY (track_id, content_hash))
        """.trimIndent()

        val CREATE_STEM_INDEX = """
            CREATE TABLE IF NOT EXISTS stem_index(
              track_id TEXT NOT NULL,
              window_start_ms INTEGER NOT NULL,
              window_end_ms INTEGER NOT NULL,
              model_id TEXT NOT NULL,
              file_path TEXT NOT NULL,
              bytes INTEGER NOT NULL,
              last_used INTEGER NOT NULL,
              PRIMARY KEY (track_id, window_start_ms, window_end_ms, model_id))
        """.trimIndent()

        val CREATE_TRANSITION_HISTORY = """
            CREATE TABLE IF NOT EXISTS transition_history(
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              out_id TEXT NOT NULL,
              in_id TEXT NOT NULL,
              plan_id TEXT NOT NULL,
              recipe TEXT NOT NULL,
              level TEXT NOT NULL,
              path TEXT NOT NULL,
              timings_json TEXT NOT NULL,
              outcome TEXT NOT NULL,
              rating INTEGER NOT NULL DEFAULT 0,
              created_at INTEGER NOT NULL)
        """.trimIndent()

        val CREATE_CONTEXT_PROFILE = """
            CREATE TABLE IF NOT EXISTS context_profile_meta(
              singleton INTEGER PRIMARY KEY CHECK(singleton=1),
              profile_id TEXT NOT NULL, activated_at INTEGER NOT NULL, reset_epoch INTEGER NOT NULL)
        """.trimIndent()

        val CREATE_CONTEXT_FEEDBACK = """
            CREATE TABLE IF NOT EXISTS context_feedback(
              profile_id TEXT NOT NULL, reset_epoch INTEGER NOT NULL, transition_key TEXT NOT NULL,
              created_at INTEGER NOT NULL, payload TEXT NOT NULL,
              PRIMARY KEY(profile_id, reset_epoch, transition_key))
        """.trimIndent()

        val CREATE_PREFERENCE = """
            CREATE TABLE IF NOT EXISTS preference(
              pref_key TEXT PRIMARY KEY,
              weight REAL NOT NULL,
              sample_count INTEGER NOT NULL,
              updated_at INTEGER NOT NULL)
        """.trimIndent()

        const val INDEX_TRACK_ANALYSIS_TRACK =
            "CREATE INDEX IF NOT EXISTS idx_track_analysis_track ON track_analysis(track_id)"

        // LRU eviction scans in this order; without it every cap check is a sort.
        const val INDEX_STEM_LAST_USED =
            "CREATE INDEX IF NOT EXISTS idx_stem_last_used ON stem_index(last_used)"

        const val INDEX_STEM_TRACK =
            "CREATE INDEX IF NOT EXISTS idx_stem_track ON stem_index(track_id)"

        const val INDEX_TRANSITION_CREATED =
            "CREATE INDEX IF NOT EXISTS idx_transition_created ON transition_history(created_at)"

        const val INDEX_TRANSITION_PAIR =
            "CREATE INDEX IF NOT EXISTS idx_transition_pair ON transition_history(out_id, in_id)"
    }
}
