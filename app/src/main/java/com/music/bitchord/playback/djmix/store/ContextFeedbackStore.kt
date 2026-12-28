package com.music.bitchord.playback.djmix.store

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.music.bitchord.djmix.core.learning.ContextFeedback
import com.music.bitchord.djmix.core.learning.ContextProfile
import kotlinx.serialization.json.Json
import java.util.UUID

/** Only called on DjmixServices' serialized I/O worker. No legacy import or ranking API. */
class ContextFeedbackStore(private val database: DjmixDatabase) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun profile(): ContextProfile {
        val db = database.writableDatabase
        db.insertWithOnConflict("context_profile_meta", null, ContentValues().apply {
            put("singleton", 1); put("profile_id", UUID.randomUUID().toString())
            put("activated_at", System.currentTimeMillis()); put("reset_epoch", 0L)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        return db.rawQuery("SELECT profile_id, activated_at, reset_epoch FROM context_profile_meta WHERE singleton=1", null).use {
            check(it.moveToFirst()); ContextProfile(it.getString(0), it.getLong(1), it.getLong(2))
        }
    }

    /**
     * Rows of one profile, newest first, without the frozen plan and script. Those are about 75 KB of text each, are
     * kept in the database for study and are read by nobody here; loading them with every mix took 27 s of a core and
     * 112 MB on a phone with some hundred mixes. Only this store writes rows, so what it has read stays true.
     */
    private class Loaded(val profile: ContextProfile, val rows: MutableList<ContextFeedback>)
    private var loaded: Loaded? = null

    @Synchronized
    fun rows(profile: ContextProfile, nowMs: Long): List<ContextFeedback> {
        val held = loaded?.takeIf { it.profile == profile } ?: Loaded(profile, load(profile)).also { loaded = it }
        return held.rows.filter { it.compatible(profile, nowMs) }
    }

    /** One row at a time: a cursor over the payloads starts over for every 2 MB it hands out. */
    private fun load(profile: ContextProfile): MutableList<ContextFeedback> {
        val db = database.readableDatabase
        val ids = db.query("context_feedback", arrayOf("rowid"), "profile_id=? AND reset_epoch=?",
            arrayOf(profile.profileId, profile.resetEpoch.toString()), null, null, "created_at DESC", "$MAX_ROWS",
        ).use { cursor -> LongArray(cursor.count) { cursor.moveToPosition(it); cursor.getLong(0) } }
        return ids.asSequence().mapNotNull { id -> payload(db, "rowid=?", arrayOf(id.toString()))?.light() }.toMutableList()
    }

    private fun payload(db: SQLiteDatabase, where: String, args: Array<String>): ContextFeedback? =
        db.query("context_feedback", arrayOf("payload"), where, args, null, null, null).use { cursor ->
            if (!cursor.moveToFirst()) null
            else runCatching { json.decodeFromString(ContextFeedback.serializer(), cursor.getString(0)) }.getOrNull()
        }

    private fun ContextFeedback.light() = copy(frozenPlanJson = "", frozenScriptJson = null)

    /** A row that came from [rows] gets its stored plan and script back before it is written. */
    private fun ContextFeedback.whole(db: SQLiteDatabase): ContextFeedback {
        if (frozenPlanJson.isNotEmpty()) return this
        val stored = payload(db, "profile_id=? AND reset_epoch=? AND transition_key=?",
            arrayOf(profileId, resetEpoch.toString(), transitionKey)) ?: return this
        return copy(frozenPlanJson = stored.frozenPlanJson, frozenScriptJson = stored.frozenScriptJson)
    }

    @Synchronized
    fun put(row: ContextFeedback): Boolean {
        val profile = profile()
        val now = System.currentTimeMillis()
        if (!row.compatible(profile, now)) return false
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            check(db.insertWithOnConflict("context_feedback", null, ContentValues().apply {
                put("profile_id", row.profileId); put("reset_epoch", row.resetEpoch); put("transition_key", row.transitionKey)
                put("created_at", row.createdAtMs); put("payload", json.encodeToString(ContextFeedback.serializer(), row.whole(db)))
            }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            db.delete("context_feedback", "created_at < ?", arrayOf((now - ContextFeedback.RETENTION_MS).toString()))
            db.execSQL("DELETE FROM context_feedback WHERE rowid NOT IN (SELECT rowid FROM context_feedback ORDER BY created_at DESC, rowid DESC LIMIT $MAX_ROWS)")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        loaded?.takeIf { it.profile == profile }?.rows?.let { rows ->
            rows.removeAll { it.transitionKey == row.transitionKey }
            rows.add(rows.indexOfFirst { it.createdAtMs <= row.createdAtMs }.let { if (it < 0) rows.size else it }, row.light())
            while (rows.size > MAX_ROWS) rows.removeAt(rows.lastIndex)
        }
        return true
    }

    private companion object { const val MAX_ROWS = 2000 }
}
