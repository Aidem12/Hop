package io.github.aidem12.hop

import io.github.aidem12.hop.core.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.random.Random

class CoreTest {
    @get:Rule val temp = TemporaryFolder()

    private inner class Device(name: String) {
        val folder: File = temp.newFolder(name)
        val me = identity(name)
        val saved = File(folder, "in").apply { mkdirs() }
        val peers = CopyOnWriteArrayList<Peer>()
        val ends = CopyOnWriteArrayList<Progress>()
        val errors = CopyOnWriteArrayList<String>()
        val receiver = Receiver(object : Inbox {
            override val partials = File(folder, "partials")
            override fun free() = Long.MAX_VALUE / 4
            override fun publish(partial: File, name: String): Saved {
                var target = File(saved, name)
                while (target.exists()) target = File(saved, "(2) " + target.name)
                check(partial.renameTo(target))
                return Saved(target.name, target.path)
            }
        }) { _, progress, _ -> if (progress.state.over) ends += progress }
        val door = Door(me, receiver, { peers.map { it.id }.toSet() }, linked = { peer, error -> peer?.let(peers::add); error?.let(errors::add) })
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())

        init {
            thread(isDaemon = true) { while (true) { val s = try { server.accept() } catch (_: IOException) { break }; thread(isDaemon = true) { runCatching { door.handle(raw(s)) } } } }
        }

        fun route(other: Device, limit: Long = Long.MAX_VALUE, patience: Long = 2000) = Route("wifi") {
            Tls.to(cut(raw(Socket(other.server.inetAddress, other.server.localPort)), limit), me, other.me.id, patience)
        }
    }

    private fun identity(name: String): Identity {
        val file = File(temp.root, "$name.p12")
        val tool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(tool, "-genkeypair", "-alias", "hop", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=hop", "-validity", "9999",
            "-keystore", file.path, "-storetype", "PKCS12", "-storepass", "secret").redirectErrorStream(true).start()
        made.inputStream.readBytes()
        assertTrue(made.waitFor(30, TimeUnit.SECONDS))
        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "secret".toCharArray()) } }
        return Identity(name, "android", store.getKey("hop", "secret".toCharArray()) as PrivateKey, store.getCertificate("hop") as X509Certificate)
    }

    private fun raw(socket: Socket) = Raw(socket.getInputStream(), socket.getOutputStream(), socket::close)

    /** Goes silent after [limit] bytes, like a WiFi that is gone. */
    private fun cut(raw: Raw, limit: Long): Raw {
        val left = AtomicLong(limit)
        return Raw(raw.input, object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) { if (left.addAndGet(-len.toLong()) > 0) raw.output.write(b, off, len) }
        }, raw.close)
    }

    private fun link(a: Device, b: Device): List<String> {
        val codes = CopyOnWriteArrayList<String>()
        b.door.confirm = { code, _ -> codes += code; true }
        val link = Tls.toPair(raw(Socket(b.server.inetAddress, b.server.localPort)), 5000)
        a.peers += Pairing.ask(link, a.me) { code, _ -> codes += code; true }
        link.close()
        until { b.peers.isNotEmpty() }
        b.door.confirm = null
        return codes
    }

    private fun until(condition: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000
        while (!condition()) { assertTrue("timed out", System.nanoTime() < end); Thread.sleep(10) }
    }

    private fun source(name: String, data: ByteArray) = Source(name, data.size.toLong()) { data.inputStream() }

    @Test fun linksAndSends() {
        val a = Device("a"); val b = Device("b")
        val codes = link(a, b)
        assertEquals(2, codes.size); assertEquals(codes[0], codes[1]); assertTrue(codes[0].matches(Regex("\\d{6}")))
        assertEquals("a", b.peers.single().name)
        val big = Random(1).nextBytes(3_000_000)
        assertEquals(State.Done, Sending(listOf(source("x.bin", big), source("empty", ByteArray(0)), source("x.bin", byteArrayOf(1))), listOf(a.route(b))).run())
        assertArrayEquals(big, File(b.saved, "x.bin").readBytes())
        assertEquals(1, File(b.saved, "(2) x.bin").length())
        assertTrue(File(b.saved, "empty").exists())
    }

    @Test fun aStrangerDoesNotEndTheLinking() {
        val a = Device("a"); val b = Device("b")
        b.door.confirm = { _, _ -> throw HopError("busy") }
        Tls.toPair(raw(Socket(b.server.inetAddress, b.server.localPort)), 5000).close()
        val link = Tls.toPair(raw(Socket(b.server.inetAddress, b.server.localPort)), 5000)
        // As a no, or as a cut when the answer from here gets there first.
        val turnedDown = assertThrows(Exception::class.java) { Pairing.ask(link, a.me) { _, _ -> true } }
        assertTrue("$turnedDown", turnedDown is IOException || (turnedDown as? HopError)?.code == "pair_refused")
        link.close()
        Thread.sleep(300)
        assertEquals(emptyList<String>(), b.errors)
        link(a, b)
        assertEquals("a", b.peers.single().name)
    }

    @Test fun aNoTakesTheCodeAwayOnTheOtherSide() {
        val a = Device("a"); val b = Device("b")
        var interrupted = false
        b.door.confirm = { _, _ -> try { Thread.sleep(20_000); true } catch (_: InterruptedException) { interrupted = true; false } }
        val link = Tls.toPair(raw(Socket(b.server.inetAddress, b.server.localPort)), 30_000)
        val refused = assertThrows(HopError::class.java) { Pairing.ask(link, a.me) { _, _ -> false } }
        assertEquals("pair_refused", refused.code)
        until { b.errors.isNotEmpty() }
        assertTrue(interrupted)
        assertEquals(listOf("pair_refused"), b.errors.toList())
        link.close()
    }

    @Test fun strangersAreTurnedDown() {
        val a = Device("a"); val b = Device("b"); val c = Device("c")
        link(a, b)
        assertEquals(State.Failed, Sending(listOf(source("x", byteArrayOf(1))), listOf(c.route(b)), 10).run())
        assertEquals(State.Failed, Sending(listOf(source("x", byteArrayOf(1))), listOf(Route("wifi") { // c answers where a expected b
            Tls.to(raw(Socket(c.server.inetAddress, c.server.localPort)), a.me, b.me.id, 2000) }), 10).run())
        val closed = assertThrows(HopError::class.java) { Pairing.ask(Tls.toPair(raw(Socket(b.server.inetAddress, b.server.localPort)), 5000), c.me) { _, _ -> true } }
        assertEquals("pair_closed", closed.code)
        assertEquals(0, b.saved.list()!!.size)
    }

    @Test fun aSilentWifiGoesOnOverTheOtherRoute() {
        val a = Device("a"); val b = Device("b")
        link(a, b)
        val big = Random(2).nextBytes(4_000_000)
        val points = CopyOnWriteArrayList<Pair<String?, Long>>()
        val job = Sending(listOf(source("x.bin", big)), listOf(a.route(b, 2_000_000, 1000), Route("bluetooth", a.route(b).connect)), 10) { if (it.state == State.Running) points += it.route to it.done }
        assertEquals(State.Done, job.run())
        assertEquals(listOf("wifi", "bluetooth"), points.map { it.first })
        assertTrue(points[1].second > 1_000_000)
        assertArrayEquals(big, File(b.saved, "x.bin").readBytes())
    }

    @Test fun cancelFromEachSide() {
        for (sender in listOf(true, false)) {
            val a = Device("a$sender"); val b = Device("b$sender")
            link(a, b)
            val slow = Source("x", 50_000_000) { object : java.io.InputStream() {
                override fun read() = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(2); return len }
            } }
            val job = Sending(listOf(slow), listOf(a.route(b)), 10)
            var result: State? = null
            val runner = thread { result = job.run() }
            until { job.progress.done > 500_000 }
            if (sender) job.cancel() else b.receiver.cancel(job.id)
            runner.join(8000)
            assertEquals(State.Cancelled, result)
            until { b.ends.isNotEmpty() }
            assertEquals(State.Cancelled, b.ends.first().state)
            assertEquals(0, File(b.folder, "partials").list().orEmpty().size + b.saved.list()!!.size)
        }
    }

    @Test fun aFileThatChanged() {
        val a = Device("a"); val b = Device("b")
        link(a, b)
        for (size in listOf(3L, 9L)) {
            val job = Sending(listOf(Source("x", size) { ByteArray(5).inputStream() }), listOf(a.route(b)), 10)
            assertEquals(State.Failed, job.run()); assertEquals("changed", job.progress.error)
        }
    }

    @Test fun names() {
        for ((given, expected) in mapOf("a.txt" to "a.txt", "../a" to "_a", ".bashrc" to "bashrc", ".." to "file", "" to "file", "a\n\u0000b" to "a__b", "10:30?.png" to "10_30_.png"))
            assertEquals(expected, safeName(given))
        assertTrue(safeName("ñ".repeat(300) + ".jpeg").run { toByteArray().size <= 245 && endsWith(".jpeg") })
    }

    // Against the Python of the Deck

    private fun order(port: Int, word: String) = Socket("127.0.0.1", port + 1).also { it.getOutputStream().write("$word\n".toByteArray()) }
    private fun ask(port: Int, word: String) = order(port, word).use { String(it.getInputStream().readBytes()) }

    @Test fun speaksWithTheDeck() {
        val port = System.getProperty("hop.peer").orEmpty().toIntOrNull()
        assumeTrue("The Python side is not running", port != null)
        val a = Device("phone")
        val codes = ArrayList<String>()
        val pair = Tls.toPair(raw(Socket("127.0.0.1", port!!)), 10_000)
        val deck = Pairing.ask(pair, a.me) { code, _ -> codes += code; true }
        pair.close()
        assertEquals(Peer(deck.id, "Test Deck", "deck", bluetooth = "AA:BB:CC:DD:EE:FF"), deck)
        assertEquals(codes.single(), ask(port, "code"))
        a.peers += deck
        Thread.sleep(300)

        fun route(limit: Long = Long.MAX_VALUE) = Route("wifi") { Tls.to(cut(raw(Socket("127.0.0.1", port)), limit), a.me, deck.id, 3000) }
        val big = Random(3).nextBytes(5_000_000)
        val job = Sending(listOf(source("foto ñ.jpg", big), source("nada", ByteArray(0))), listOf(route(2_000_000), route()), 10)
        assertEquals(job.progress.error, State.Done, job.run())
        val files = JSONArray(ask(port, "files"))
        assertEquals(2, files.length())
        assertEquals(sha256(big).hex(), files.getJSONObject(0).getString("sha256"))

        // The other way: the Deck speaks first, over a connection opened from here.
        a.door.handle(raw(order(port, "send")))
        assertEquals(State.Done, a.ends.single().state)
        assertEquals(listOf("dos.bin", "uno.bin", "vacío.txt"), a.saved.list()!!.sorted())
        assertEquals(sha256(ByteArray(3_000_000) { (it * 7L % 251).toByte() }).hex(), sha256(File(a.saved, "uno.bin").readBytes()).hex())

        fun use(way: String, change: Int) = Tls.to(raw(Socket("127.0.0.1", port)), a.me, deck.id, 3000).let { link ->
            link.send("use", "use" to way, "change" to change)
            link.message("use").let { it.getString("use") to it.getInt("change") }.also { link.close() }
        }
        assertEquals("wifi" to 3, use("wifi", 3))
        assertEquals("wifi" to 3, use("bluetooth", 2))       // an older choice

        val b = Device("other")
        b.door.confirm = { code, _ -> codes += code; true }
        b.door.handle(raw(order(port, "pair")))
        assertEquals("Test Deck", b.peers.single().name)
        assertEquals(codes.last(), ask(port, "code"))
    }

    @Test fun theTwoUseTheSameWay() {
        val here = Peer("b", "", "deck")
        assertEquals(Triple("wifi", 1, false), here.choose("wifi").run { Triple(use, change, told) })
        assertEquals(here, here.choose("auto"))
        val mine = here.choose("wifi")
        assertEquals(mine.copy(told = true), mine.agree("wifi", 1, true))                                        // it answered the same
        assertEquals("bluetooth" to true, mine.agree("bluetooth", 2, true).run { use to told })                  // it changed it later
        assertEquals("wifi" to false, mine.agree("bluetooth", 1, true).run { use to told })                      // at the same time
        assertEquals("bluetooth" to true, mine.agree("bluetooth", 1, false).run { use to told })
        assertEquals("wifi" to false, mine.agree("auto", 0, false).run { use to told })
    }

    @Before fun quiet() { System.setProperty("java.net.preferIPv4Stack", "true") }
}
