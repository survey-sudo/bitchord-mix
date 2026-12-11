package com.music.bitchord.devctl

import android.content.ContentProvider
import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.FileNotFoundException

/** Synchronous, one-row JSON RPC for `adb shell content query`. No broadcast sender ambiguity. */
class DevctlProvider(private val callingUid: () -> Int = { Binder.getCallingUid() }) : ContentProvider() {
    override fun onCreate() = true // Do not bind playback or start any job until an explicit command.

    private fun admit() = DevctlAccess.enforce(callingUid())

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        admit() // Before parsing, identity clearing, disk access, or launching coroutines.
        val identity = Binder.clearCallingIdentity()
        try {
            val response = try {
                require(uri.path == "/v1") { "Expected /v1" }
                val encoded = requireNotNull(uri.getQueryParameter("request")) { "Missing request" }
                require(encoded.length <= 16_384) { "Request is too large" }
                val text = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP).toString(Charsets.UTF_8)
                val request = DevctlRequest.json.decodeFromString(DevctlRequest.serializer(), text).also { it.validate() }
                runBlocking { withTimeout(90_000L) { commandLock.withLock { DevctlCommands(requireNotNull(context)).execute(request) } } }
            } catch (error: Exception) {
                buildJsonObject {
                    put("ok", false); put("error", error.javaClass.simpleName)
                    put("message", error.message ?: "Command failed")
                }
            }
            return MatrixCursor(arrayOf("json"), 1).apply { addRow(arrayOf(response.toString())) }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun getType(uri: Uri): String { admit(); return "application/json" }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? { admit(); throw UnsupportedOperationException("Use query /v1") }
    override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
        admit(); throw UnsupportedOperationException("Use query /v1")
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? { admit(); throw UnsupportedOperationException() }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int { admit(); throw UnsupportedOperationException() }
    override fun delete(uri: Uri, extras: Bundle?): Int { admit(); throw UnsupportedOperationException() }
    override fun insert(uri: Uri, values: ContentValues?, extras: Bundle?): Uri? { admit(); throw UnsupportedOperationException() }
    override fun update(uri: Uri, values: ContentValues?, extras: Bundle?): Int { admit(); throw UnsupportedOperationException() }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int { admit(); throw UnsupportedOperationException() }
    override fun bulkInsert(uri: Uri, values: Array<out ContentValues>): Int { admit(); throw UnsupportedOperationException() }
    override fun applyBatch(operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> { admit(); throw UnsupportedOperationException() }
    override fun applyBatch(authority: String, operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> {
        admit(); throw UnsupportedOperationException()
    }
    override fun canonicalize(uri: Uri): Uri? { admit(); return null }
    override fun uncanonicalize(uri: Uri): Uri? { admit(); return null }
    override fun refresh(uri: Uri, args: Bundle?, cancellationSignal: CancellationSignal?): Boolean { admit(); return false }
    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? { admit(); return null }
    // API 34+ otherwise allows anonymous MIME discovery without entering getType().
    override fun getTypeAnonymous(uri: Uri): String? { admit(); return null }
    override fun query(uri: Uri, projection: Array<out String>?, queryArgs: Bundle?, cancellationSignal: CancellationSignal?): Cursor {
        admit(); return query(uri, projection, null, null, null)
    }
    override fun openFile(uri: Uri, mode: String, cancellationSignal: CancellationSignal?): ParcelFileDescriptor {
        admit(); throw FileNotFoundException("Use adb run-as to export")
    }
    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor { admit(); throw FileNotFoundException("Use adb run-as to export") }
    override fun openAssetFile(uri: Uri, mode: String, cancellationSignal: CancellationSignal?): AssetFileDescriptor {
        admit(); throw FileNotFoundException("Use adb run-as to export")
    }
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor {
        admit(); throw FileNotFoundException("Use adb run-as to export")
    }
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?, cancellationSignal: CancellationSignal?): AssetFileDescriptor {
        admit(); throw FileNotFoundException("Use adb run-as to export")
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor { admit(); throw FileNotFoundException("Use adb run-as to export") }
    companion object { private val commandLock = Mutex() }
}
