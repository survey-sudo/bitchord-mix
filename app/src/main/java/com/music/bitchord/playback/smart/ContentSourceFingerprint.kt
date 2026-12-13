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
 * Version a content URI using columns its provider actually defines. MediaStore
 * rejects DocumentsContract's `last_modified` column, so all consumers use its
 * `_size` and `date_modified` (seconds). Both MediaStore values are required;
 * a same-size rewrite in the same second cannot be detected with these columns.
 * Other providers retain the original document fingerprint.
 */
internal object ContentSourceFingerprint {

    private const val TAG = "BitChordContentVersion"

    private val MEDIA_STORE_PROJECTION = arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
    private val DOCUMENT_PROJECTION = arrayOf(OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    /** A refused query used to vanish without a trace. Say so once per provider per process. */
    private val reportedAuthorities = ConcurrentHashMap.newKeySet<String>()

    /** Fingerprint of [uri], or null when its provider publishes no usable version. Blocking IPC. */
    fun of(resolver: ContentResolver, uri: Uri): String? =
        of(uri.authority) { projection -> resolver.query(uri, projection, null, null, null) }

    internal fun of(authority: String?, query: (projection: Array<String>) -> Cursor?): String? {
        if (authority == MediaStore.AUTHORITY) {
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
