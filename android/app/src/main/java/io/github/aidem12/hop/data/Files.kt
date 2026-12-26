package io.github.aidem12.hop.data

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.webkit.MimeTypeMap
import io.github.aidem12.hop.Hop
import io.github.aidem12.hop.core.Inbox
import io.github.aidem12.hop.core.Saved
import io.github.aidem12.hop.core.Source
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/** A file chosen to be sent. */
class Pick(val source: Source, val uri: Uri, val image: Boolean)

/** What other apps give to send. */
object Files {
    /** What each Source holds until it is released. */
    private val held = HashMap<Source, () -> Unit>()

    /** Opened right away: the permission to read them can end when the screen closes. */
    fun open(context: Context, uris: List<Uri>): List<Pick> {
        val done = ArrayList<Pick>()
        try {
            for (uri in uris.distinct().take(MOST)) done += Pick(open(context, uri), uri, context.contentResolver.getType(uri).orEmpty().startsWith("image/"))
        } catch (e: Exception) {
            release(done)
            throw e
        }
        return done
    }

    private fun open(context: Context, uri: Uri): Source {
        if (uri.scheme != "content") throw IOException("not a shared file")
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: uri.lastPathSegment ?: "file"
        val file = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("nothing there")
        if (file.statSize >= 0 && seekable(file)) return keep(Source(name, file.statSize) { Again(file) }) { file.close() }
        // It comes through a pipe and can be read only once: keep a copy for as long as it takes.
        val copy = File(File(context.cacheDir, "outgoing").apply { mkdirs() }, UUID.randomUUID().toString())
        try {
            ParcelFileDescriptor.AutoCloseInputStream(file).use { input -> copy.outputStream().use(input::copyTo) }
        } catch (e: IOException) {
            copy.delete()
            throw e
        }
        return keep(Source(name, copy.length()) { copy.inputStream() }) { copy.delete() }
    }

    private fun seekable(file: ParcelFileDescriptor) = try { Os.lseek(file.fileDescriptor, 0, OsConstants.SEEK_SET); true } catch (_: ErrnoException) { false }

    private fun keep(source: Source, end: () -> Unit) = source.also { synchronized(held) { held[it] = end } }

    fun release(picks: List<Pick>) = picks.forEach { pick -> synchronized(held) { held.remove(pick.source) }?.let { runCatching(it) } }

    const val MOST = 500

    /** The uri when it can still be read after closing Hop, so the picture can be seen again; empty when the other app does not allow it. */
    fun lasting(context: Context, uri: Uri): String = try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        uri.toString()
    } catch (_: SecurityException) { "" }

    fun forget(context: Context, uri: String) { runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) } }

    /** Reads an open file from its start; closing this leaves the file open for the next time. */
    private class Again(file: ParcelFileDescriptor) : InputStream() {
        private val input = FileInputStream(file.fileDescriptor).apply { channel.position(0) }
        override fun read() = input.read()
        override fun read(b: ByteArray, off: Int, len: Int) = input.read(b, off, len)
    }
}

/** Files arrive in a private folder and are copied to Downloads when complete. */
class Downloads(private val context: Context) : Inbox {
    override val partials = File(context.filesDir, "arriving")
    override fun free() = context.filesDir.usableSpace

    override fun publish(partial: File, name: String): Saved {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream")
            put(MediaStore.Downloads.IS_PENDING, 1)      // hidden until it is complete
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("no Downloads")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("closed")).use { output -> partial.inputStream().use { it.copyTo(output, 1 shl 16) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        partial.delete()
        // Android adds a number when the name is taken.
        val final = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        return Saved(final ?: name, uri.toString())
    }

    companion object {
        /** Only for what [publish] made. True when it is no longer there, whoever deleted it; Android turns it down for files from before Hop was installed again. */
        fun delete(context: Context, uri: Uri): Boolean = try {
            context.contentResolver.delete(uri, null, null) > 0 || context.contentResolver.query(uri, null, null, null, null)?.use { it.count == 0 } ?: true
        } catch (e: SecurityException) { Log.w(Hop.TAG, "delete: $e"); false }
    }
}
