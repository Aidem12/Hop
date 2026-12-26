package io.github.aidem12.hop.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aidem12.hop.core.Saved
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** A finished transfer. The files of the ones that were [sent] only have a uri when it can still be read. */
data class Entry(val id: String, val sent: Boolean, val peer: String, val time: Long, val route: String?, val files: List<Saved>) {
    /** The one that the picture kept for the entry is of, if it is an image. */
    val pictured get() = files.firstOrNull { isPicture(it.name) }
}

private val PICTURE = Regex("\\.(jpe?g|png|webp|gif|hei[cf]|bmp|avif)$", RegexOption.IGNORE_CASE)
fun isPicture(name: String) = PICTURE.containsMatchIn(name)

/** The last files sent and received, with a small picture of the first image of each. Only in this phone. */
class History(private val context: Context) {
    private val settings = context.getSharedPreferences("history", Context.MODE_PRIVATE)
    private val pictures = File(context.filesDir, "pictures")
    var all by mutableStateOf(load())
        private set

    private fun load(): List<Entry> = runCatching {
        val list = JSONArray(settings.getString("entries", "[]"))
        (0 until list.length()).map { list.getJSONObject(it) }.map { item ->
            val files = item.getJSONArray("files")
            Entry(item.getString("id"), item.getBoolean("sent"), item.getString("peer"), item.getLong("time"), item.optString("route").ifEmpty { null },
                (0 until files.length()).map { files.getJSONObject(it) }.map { Saved(it.getString("name"), it.getString("uri")) })
        }
    }.getOrDefault(emptyList())

    private fun save() = settings.edit().putString("entries", JSONArray(all.map { entry ->
        JSONObject().put("id", entry.id).put("sent", entry.sent).put("peer", entry.peer).put("time", entry.time).put("route", entry.route.orEmpty())
            .put("files", JSONArray(entry.files.map { JSONObject().put("name", it.name).put("uri", it.uri) }))
    }).toString()).apply()

    private fun file(id: String) = File(pictures, "$id.jpg")

    /** Before [add], so the picture is there when the entry is drawn. Not on the main thread. */
    fun keep(id: String, picture: Bitmap?) {
        if (picture == null) return
        pictures.mkdirs()
        runCatching { file(id).outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 80, it) } }
    }

    /** The picture kept for an entry, small unless [whole]. Not on the main thread. */
    fun picture(id: String, whole: Boolean = false): Bitmap? {
        val path = file(id).takeIf { it.exists() }?.path ?: return null
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (!whole) BitmapFactory.decodeFile(path, size)
        return BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { if (!whole) inSampleSize = maxOf(1, minOf(size.outWidth, size.outHeight) / SIDE) })
    }

    private fun forget(entry: Entry) {
        file(entry.id).delete()
        val used = all.flatMap { it.files }.map { it.uri }.toSet()
        if (entry.sent) entry.files.filter { it.uri.isNotEmpty() && it.uri !in used }.forEach { Files.forget(context, it.uri) }
    }

    /** Takes a file off the list; its picture goes too. */
    fun drop(id: String, saved: Saved) {
        val entry = all.firstOrNull { it.id == id } ?: return
        val left = entry.copy(files = entry.files - saved)
        all = all.mapNotNull { if (it.id != id) it else left.takeIf { left.files.isNotEmpty() } }
        if (left.files.isEmpty() || entry.pictured == saved) file(id).delete()
        save()
    }

    fun add(entry: Entry) {
        if (all.any { it.id == entry.id }) return      // the same transfer, asked about again
        val now = listOf(entry.copy(files = entry.files.take(FILES))) + all
        all = now.take(KEEP)
        now.drop(KEEP).forEach(::forget)
        save()
    }

    /** The files stay where they are. */
    fun clear() {
        val before = all
        all = emptyList()
        before.forEach(::forget)
        save()
    }

    companion object {
        private const val KEEP = 50
        private const val FILES = 200
        private const val SIDE = 240
        private const val SCREEN = 1600

        /** A small picture of an image or a video, or null. Not on the main thread. */
        fun small(context: Context, uri: Uri): Bitmap? {
            val type = context.contentResolver.getType(uri).orEmpty()
            if (!type.startsWith("image/") && !type.startsWith("video/")) return null
            try { return context.contentResolver.loadThumbnail(uri, Size(SIDE, SIDE), null) } catch (_: IOException) { } catch (_: RuntimeException) { }
            if (!type.startsWith("image/")) return null
            return decode(context, uri) { minOf(it.width, it.height) / SIDE }
        }

        /** An image as large as a screen can show, or null. Not on the main thread. */
        fun large(context: Context, uri: Uri): Bitmap? = decode(context, uri) { maxOf(it.width, it.height) / SCREEN }

        private fun decode(context: Context, uri: Uri, shrink: (Size) -> Int): Bitmap? = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(maxOf(1, shrink(info.size)))
            }
        } catch (_: IOException) { null } catch (_: RuntimeException) { null }
    }
}
