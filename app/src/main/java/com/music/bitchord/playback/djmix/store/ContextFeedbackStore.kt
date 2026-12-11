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
    fun rows(profile: ContextProfile, nowMs: Long): List<ContextFeedback> = database.readableDatabase.query(
        "context_feedback", arrayOf("payload"), "profile_id=? AND reset_epoch=? AND created_at>=?",
        arrayOf(profile.profileId, profile.resetEpoch.toString(), (nowMs - ContextFeedback.RETENTION_MS).toString()),
        null, null, "created_at DESC", "2000",
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) {
            val row = runCatching { json.decodeFromString(ContextFeedback.serializer(), cursor.getString(0)) }.getOrNull()
            if (row != null && row.compatible(profile, nowMs)) add(row)
        }
    } }
    fun put(row: ContextFeedback): Boolean {
        val profile = profile()
        val now = System.currentTimeMillis()
        if (!row.compatible(profile, now)) return false
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            check(db.insertWithOnConflict("context_feedback", null, ContentValues().apply {
                put("profile_id", row.profileId); put("reset_epoch", row.resetEpoch); put("transition_key", row.transitionKey)
                put("created_at", row.createdAtMs); put("payload", json.encodeToString(ContextFeedback.serializer(), row))
            }, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
            db.delete("context_feedback", "created_at < ?", arrayOf((now - ContextFeedback.RETENTION_MS).toString()))
            db.execSQL("DELETE FROM context_feedback WHERE rowid NOT IN (SELECT rowid FROM context_feedback ORDER BY created_at DESC, rowid DESC LIMIT 2000)")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return true
    }
}
