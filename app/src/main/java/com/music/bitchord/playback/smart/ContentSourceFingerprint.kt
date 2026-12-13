package com.music.bitchord.playback.smart

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * The version of a `content://` audio source, read from the metadata its own provider publishes.
 * [TrackAnalyzer] hashes it into analysis provenance, the loop/stem PCM keys and the tape asset version.
 *
 * Providers do not share a column set, and a strict provider rejects a projection that names a
 * column it lacks instead of leaving the column out. MediaStore is strict: asked for
 * DocumentsContract's `last_modified`, it throws `IllegalArgumentException: Invalid column
 * last_modified` (MediaProvider.queryInternal -> SQLiteQueryBuilder.enforceStrictColumns). Every
 * M6 MediaStore track queried that way had no tape version. During the E1 trial,
 * only tapes switch projections; non-tape callers retain their previous identity.
 *
 *  - MediaStore: `_size` and `date_modified` (seconds). These are the file's size and modification
 *    time as MediaStore records them, and they change when the file is rewritten and rescanned.
 *    Both are required. A row without them has no version, so nothing is guessed.
 *  - Any other provider (documents, FileProvider, ...): the original `_size` + `last_modified`
 *    query and fingerprint, byte for byte, so versions recorded before this change stay valid.
 */
internal object ContentSourceFingerprint {

    private const val TAG = "BitChordContentVersion"

    private val MEDIA_STORE_PROJECTION = arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
    private val DOCUMENT_PROJECTION = arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    /** A refused query used to vanish without a trace. Say so once per provider per process. */
    private val reportedAuthorities = ConcurrentHashMap.newKeySet<String>()

    /** Fingerprint of [uri], or null when its provider publishes no usable version. Blocking IPC. */
    fun of(resolver: ContentResolver, uri: Uri, forTape: Boolean): String? =
        of(uri.authority, forTape) { projection -> resolver.query(uri, projection, null, null, null) }

    internal fun of(authority: String?, forTape: Boolean, query: (projection: Array<String>) -> Cursor?): String? {
        if (forTape && authority == MediaStore.AUTHORITY) {
            val (size, modifiedSec) = firstRow(authority, MEDIA_STORE_PROJECTION, query) ?: return null
            if (size == null || size <= 0L || modifiedSec == null || modifiedSec <= 0L) return null
            return "content:$authority:$size:${modifiedSec}s"
        }
        val (size, modified) = firstRow(authority, DOCUMENT_PROJECTION, query) ?: return null
        val sizeOrMissing = size ?: -1L
        val modifiedOrMissing = modified ?: -1L
        return if (sizeOrMissing < 0L && modifiedOrMissing < 0L) null else "content:$authority:$sizeOrMissing:$modifiedOrMissing"
    }

    /** [projection]'s values in the first row (null where absent or NULL); null for no row or a refused query. */
    private fun firstRow(
        authority: String?,
        projection: Array<String>,
        query: (Array<String>) -> Cursor?,
    ): List<Long?>? = runCatching {
        query(projection)?.use { cursor ->
            if (!cursor.moveToFirst()) null else projection.map { column ->
                val index = cursor.getColumnIndex(column)
                if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else null
            }
        }
    }.onFailure { error ->
        if (reportedAuthorities.add(authority.toString())) Log.w(TAG, "No version metadata from $authority: $error")
    }.getOrNull()
}
