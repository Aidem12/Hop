package io.github.aidem12.hop.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class State { Connecting, Running, Waiting, Done, Cancelled, Failed;
    val over get() = this == Done || this == Cancelled || this == Failed
}

/** What the screen shows of a transfer. */
data class Progress(val id: String, val state: State, val total: Long, val done: Long, val items: Int, val finished: Int,
    val current: String, val route: String? = null, val error: String? = null)

/** Something to send. [open] gives it from the start each time, because a cut transfer reads it again. */
class Source(val name: String, val size: Long, val open: () -> InputStream)

/** A way to the other device: over WiFi or over Bluetooth. */
class Route(val name: String, val connect: () -> Link)

/** Sends over the first route that answers, and over the next one if it stops. */
class Sending(private val files: List<Source>, private val routes: List<Route>, private val pause: Long = 1000, private val changed: (Progress) -> Unit = {}) {
    val id = UUID.randomUUID().toString().replace("-", "")
    private val total = files.sumOf { it.size }
    private val stop = CountDownLatch(1)
    @Volatile private var done = 0L
    @Volatile private var index = 0
    @Volatile private var route: String? = null
    @Volatile private var state = State.Connecting
    @Volatile private var error: String? = null
    val progress get() = Progress(id, state, total, done, files.size, index, files.getOrNull(index)?.name.orEmpty(), route, error)
    private val cancelled get() = stop.count == 0L

    private fun to(state: State, error: String? = null): State {
        this.error = error
        this.state = state
        changed(progress)
        return state
    }

    fun cancel() = stop.countDown()

    fun run(): State {
        var left = TRIES
        while (left > 0) {
            val before = done
            for (way in routes) {
                if (cancelled) return to(State.Cancelled)
                route = way.name
                to(State.Connecting)
                try {
                    val link = way.connect()
                    try { talk(link) } finally { link.close() }
                    return to(State.Done)
                } catch (e: HopError) {
                    return if (e.code == "cancelled") to(State.Cancelled) else to(State.Failed, e.code)
                } catch (_: IOException) {
                    // The next route, or this one again.
                }
            }
            left = if (done > before) TRIES else left - 1
            if (left > 0) stop.await(pause, TimeUnit.MILLISECONDS)
        }
        return to(State.Failed, if (done == 0L) "unreachable" else "lost")
    }

    private fun talk(link: Link) {
        link.send("offer", "protocol" to PROTOCOL, "id" to id,
            "files" to JSONArray(files.map { JSONObject().put("name", it.name).put("size", it.size) }))
        val usual = link.patience
        link.patience = 60_000
        val answer = link.message("accept", "reject")
        link.patience = usual
        if (answer.getString("type") == "reject") throw HopError(answer.optString("reason").take(32))
        val at = answer.whole("index")
        var offset = answer.whole("offset")
        if (at !in 0..files.size || offset < 0 || offset > (files.getOrNull(at.toInt())?.size ?: 0)) throw HopError("protocol")
        index = at.toInt()
        done = files.take(index).sumOf { it.size } + offset
        to(State.Running)
        while (index < files.size) {
            put(link, files[index], offset)
            val result = link.message("saved", "error")
            if (result.getString("type") == "error") throw HopError(result.optString("code").take(32))
            index++
            offset = 0
        }
    }

    private fun put(link: Link, file: Source, offset: Long) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(CHUNK)
        var position = 0L
        val input = try { file.open() } catch (_: Exception) { throw HopError("not_found") }
        input.use {
            while (position < file.size) {
                if (cancelled) { link.cancelled(); throw HopError("cancelled") }
                // What the other side already has is read again only for the check at the end.
                val want = minOf(CHUNK.toLong(), (if (position < offset) offset else file.size) - position).toInt()
                val got = try { input.read(buffer, 0, want) } catch (_: IOException) { throw HopError("not_found") }
                if (got <= 0) throw HopError("changed")
                digest.update(buffer, 0, got)
                if (position >= offset) {
                    link.chunk(buffer, got)
                    done += got
                }
                position += got
            }
            if (try { input.read() } catch (_: IOException) { -1 } != -1) throw HopError("changed")
        }
        link.chunk(buffer, 0)
        link.send("end", "sha256" to digest.digest().hex())
    }

    private companion object {
        const val CHUNK = 64 * 1024
        const val TRIES = 4
    }
}

/** Where files arrive. */
interface Inbox {
    /** For what is still arriving; nobody else sees it. */
    val partials: File
    fun free(): Long
    /** Puts a complete file in its place, without overwriting any, and returns its final name and how to open it. */
    fun publish(partial: File, name: String): Saved
}

data class Saved(val name: String, val uri: String)

/** Names come from another device: anything that could leave the folder or hide the file is replaced. */
fun safeName(given: Any?): String {
    if (given !is String) throw HopError("protocol")
    val name = given.map { if (it in "/\\:*?\"<>|" || it.isISOControl() || it.category == CharCategory.FORMAT) '_' else it }.joinToString("")
        .trim().trimStart('.').trimEnd('.', ' ').ifEmpty { "file" }
    val dot = name.lastIndexOf('.')
    val ext = if (dot > 0) name.substring(dot).takeIf { it.toByteArray().size <= 32 }.orEmpty() else ""
    var stem = name.removeSuffix(ext)
    while (stem.toByteArray().size > 240 - ext.toByteArray().size) stem = stem.dropLast(if (stem.last().isLowSurrogate()) 2 else 1)
    return stem + ext
}

/** [agree] says which way holds when a device says which one to use. */
class Receiver(private val inbox: Inbox, private val agree: (String, String, Int) -> Peer? = { _, _, _ -> null }, private val changed: (String, Progress, List<Saved>) -> Unit = { _, _, _ -> }) {
    private class File_(val name: String, val size: Long)

    /** One transfer that is arriving; it outlives its connection. */
    private inner class Incoming(val peer: String, val id: String, val files: List<File_>) {
        val partial = File(inbox.partials, "${peer.take(16)}-$id")
        val total = files.sumOf { it.size }
        val lock = ReentrantLock()
        val saved = ArrayList<Saved>()
        @Volatile var done = 0L
        @Volatile var index = 0
        @Volatile var state = State.Running
        @Volatile var error: String? = null
        @Volatile var link: Tls? = null
        @Volatile var touched = System.nanoTime()
        val progress get() = Progress(id, state, total, done, files.size, index, files.getOrNull(index)?.name.orEmpty(), null, error)
        fun tell() = changed(peer, progress, synchronized(saved) { saved.toList() })
        fun stop(state: State, error: String? = null) { this.error = error; this.state = state; partial.delete() }
    }

    private val transfers = HashMap<String, Incoming>()

    init { inbox.partials.deleteRecursively() }

    val live: List<Pair<String, Progress>> get() = synchronized(transfers) { transfers.values.filter { !it.state.over }.map { it.peer to it.progress } }

    fun cancel(id: String) {
        for (item in synchronized(transfers) { transfers.values.filter { it.id == id && !it.state.over } }) {
            item.state = State.Cancelled
            item.link?.drop()
            item.lock.withLock { item.stop(State.Cancelled) }
            item.tell()
        }
    }

    private fun expire() {
        for ((key, item) in transfers.toMap()) if (item.state != State.Running && System.nanoTime() - item.touched > KEEP) {
            if (item.state == State.Waiting) { item.stop(State.Failed, "lost"); item.tell() }
            transfers.remove(key)
        }
    }

    private fun find(peer: String, offer: JSONObject): Incoming {
        if (offer.opt("protocol") != PROTOCOL) throw HopError("version")
        val id = offer.optString("id").also { unhex(it, 16) }
        val list = offer.opt("files") as? JSONArray ?: throw HopError("protocol")
        if (list.length() !in 1..1000) throw HopError("too_many")
        val files = (0 until list.length()).map {
            val file = list.opt(it) as? JSONObject ?: throw HopError("protocol")
            val size = file.whole("size")
            if (size !in 0 until (1L shl 53)) throw HopError("protocol")
            File_(safeName(file.opt("name")), size)
        }
        synchronized(transfers) {
            expire()
            transfers["$peer $id"]?.let { item ->
                if (item.files.map { it.name to it.size } != files.map { it.name to it.size }) throw HopError("protocol")
                if (item.state == State.Cancelled) throw HopError("cancelled")
                if (item.state == State.Failed) throw HopError(item.error ?: "io")
                return item
            }
            // Twice: a file is copied from the private folder to Downloads when it is complete.
            if (inbox.free() - files.sumOf { it.size } - files.maxOf { it.size } < RESERVE) throw HopError("no_space")
            return Incoming(peer, id, files).also { transfers["$peer $id"] = it }
        }
    }

    fun handle(link: Tls, peer: String) {
        val offer = link.message("offer", "use")
        if (offer.optString("type") == "use") {
            val now = agree(peer, offer.optString("use"), offer.optInt("change", -1)) ?: throw HopError("protocol")
            link.send("use", "use" to now.use, "change" to now.change)
            link.finish()
            return
        }
        val item = try { find(peer, offer) } catch (e: HopError) {
            link.send("reject", "reason" to e.code)
            link.finish()
            return
        }
        item.link?.drop()          // the old connection may still be waiting for a WiFi that is gone
        item.lock.withLock {
            if (item.state == State.Cancelled) {
                link.send("reject", "reason" to "cancelled")
                link.finish()
                return
            }
            item.link = link
            try {
                if (item.state != State.Done) item.state = State.Running
                receive(link, item)
                item.state = State.Done
                item.tell()
                link.finish()
            } catch (e: HopError) {
                if (item.state != State.Cancelled) {
                    if (e.code == "cancelled") item.stop(State.Cancelled) else {
                        item.stop(State.Failed, e.code)
                        runCatching { link.send("error", "code" to e.code); link.finish() }
                    }
                    item.tell()
                }
            } catch (_: IOException) {
                if (item.state == State.Running) { item.state = State.Waiting; item.tell() }
            } finally {
                item.link = null
                item.touched = System.nanoTime()
            }
        }
    }

    private fun receive(link: Tls, item: Incoming) {
        item.partial.parentFile?.mkdirs()
        var offset = item.partial.length()
        item.done = item.files.take(item.index).sumOf { it.size } + offset
        link.send("accept", "index" to item.index, "offset" to offset)
        item.tell()
        while (item.index < item.files.size) {
            val saved = get(link, item, item.files[item.index], offset)
            synchronized(item.saved) { item.saved += saved }
            item.index++
            offset = 0
            link.send("saved", "name" to saved.name)
        }
    }

    /** Errors of this device's storage, which a new connection would not fix. */
    private fun <T> local(work: () -> T): T = try { work() } catch (_: IOException) {
        throw HopError(if (inbox.free() < RESERVE) "no_space" else "io")
    } catch (_: SecurityException) { throw HopError("io") } catch (_: IllegalStateException) { throw HopError("io") }

    private fun get(link: Tls, item: Incoming, file: File_, offset: Long): Saved {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = offset
        local {
            if (offset > 0) item.partial.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) { val got = input.read(buffer); if (got < 0) break; digest.update(buffer, 0, got) }
            }
        }
        val output = local { FileOutputStream(item.partial, true) }
        output.use {
            while (true) {
                val data = link.chunk() ?: break
                size += data.size
                if (size > file.size) throw HopError("protocol")
                local { output.write(data) }
                digest.update(data)
                item.done += data.size
            }
            local { output.fd.sync() }
        }
        if (link.message("end").optString("sha256") != digest.digest().hex() || size != file.size) throw HopError("damaged")
        return local { inbox.publish(item.partial, file.name) }
    }

    private companion object {
        const val RESERVE = 200L * 1024 * 1024
        const val KEEP = 30L * 60 * 1_000_000_000
    }
}

/** What to do with a connection that arrives, whatever it came over. */
class Door(private val me: Identity, private val receiver: Receiver, private val paired: () -> Set<String>,
    private val seen: (String) -> Unit = {}, private val linked: (Peer?, String?) -> Unit = { _, _ -> }) {
    /** Set while the linking screen is open. */
    @Volatile var confirm: ((String, Peer) -> Boolean)? = null

    /** [seen] gets the id of a paired device, to remember where it came from. */
    fun handle(raw: Raw, seen: (String) -> Unit = this.seen, came: (Peer) -> Peer = { it }) {
        val link = Tls.from(raw, me, paired())
        try {
            val certificate = link.peer
            val ask = confirm
            if (certificate != null) {
                val id = idOf(certificate)
                seen(id)
                receiver.handle(link, id)
            } else if (ask != null) {
                link.patience = 120_000
                var shown = false
                try {
                    // "busy" when there is another code on the screen
                    linked(came(Pairing.answer(link, me) { code, peer -> ask(code, peer).also { shown = true } }), null)
                } catch (e: IOException) {
                    if (shown) linked(null, "lost")      // anything else that connects must not end the linking
                } catch (e: HopError) {
                    if (shown || e.code == "version") linked(null, e.code)
                }
            } else {
                link.message("pair")
                link.send("reject", "reason" to "pair_closed")
                link.finish()
            }
        } finally {
            link.close()
        }
    }
}
