package io.github.aidem12.hop.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import io.github.aidem12.hop.Hop
import io.github.aidem12.hop.core.Door
import io.github.aidem12.hop.core.HopError
import io.github.aidem12.hop.core.Identity
import io.github.aidem12.hop.core.KINDS
import io.github.aidem12.hop.core.Link
import io.github.aidem12.hop.core.Pairing
import io.github.aidem12.hop.core.Peer
import io.github.aidem12.hop.core.Raw
import io.github.aidem12.hop.core.Tls
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/** A device that answers now. Only a hint: TLS proves who it is. Found over [bluetooth] (its address there), [id] is only the beginning. */
data class Found(val id: String, val name: String, val kind: String, val address: String?, val port: Int, val bluetooth: String? = null, val bluetoothOff: Boolean = false)

/** WiFi, also when this phone is the hotspot: listening, finding devices and connecting to them. */
class Wifi(context: Context, private val me: Identity, private val peers: Peers, private val door: Door, private val bluetoothOn: () -> Boolean,
           private val heard: (id: String, bluetoothOff: Boolean) -> Unit) {
    private val networks = context.getSystemService(ConnectivityManager::class.java)
    private val lock = context.getSystemService(WifiManager::class.java)?.createMulticastLock("hop")?.apply { setReferenceCounted(false) }
    private val places = Semaphore(8)

    fun start() {
        thread(isDaemon = true, name = "hop-tcp") { keep("tcp", ::accept) }
        thread(isDaemon = true, name = "hop-udp") { keep("udp", ::answer) }
    }

    private fun keep(what: String, work: () -> Unit) {
        while (true) {
            try { work() } catch (e: IOException) { Log.w(Hop.TAG, "$what: $e") }
            Thread.sleep(10_000)
        }
    }

    private fun raw(socket: Socket) = Raw(socket.getInputStream(), socket.getOutputStream(), socket::close)

    private fun accept() = ServerSocket().use { server ->
        server.reuseAddress = true
        server.bind(InetSocketAddress(PORT))
        while (true) {
            val socket = server.accept()
            if (!places.tryAcquire()) { socket.close(); continue }
            thread(isDaemon = true, name = "hop-in") {
                val address = socket.inetAddress.hostAddress.orEmpty()
                try {
                    door.handle(raw(socket), { peers.workedAt(it, address) }) { it.copy(addresses = listOf(address), last = "wifi") }
                } catch (e: IOException) { Log.i(Hop.TAG, "in: $e") } catch (e: HopError) { Log.i(Hop.TAG, "in: ${e.code}") } finally {
                    places.release()
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun answer() = DatagramSocket(PORT).use { udp ->
        val about = JSONObject().put("hop", 1).put("id", me.id).put("name", me.name).put("kind", me.kind).put("port", PORT)
        val packet = DatagramPacket(ByteArray(512), 512)
        while (true) {
            packet.length = 512
            udp.receive(packet)
            val question = try { JSONObject(String(packet.data, 0, packet.length)) } catch (_: JSONException) { continue }
            if (question.optInt("hop") == 1 && question.opt("ask") == true) {
                val answer = about.put("bluetooth", bluetoothOn()).toString().toByteArray()
                try { udp.send(DatagramPacket(answer, answer.size, packet.socketAddress)) } catch (e: IOException) { Log.i(Hop.TAG, "udp: $e") }
                // Who asks says who it is: WiFi goes from there to here.
                question.optString("id").takeIf { it.isNotEmpty() }?.let { heard(it, question.opt("bluetooth") == false) }
            }
        }
    }

    /** While the linking screen is open, let the radio hand over what is sent to everybody. */
    fun listen(on: Boolean) { runCatching { if (on) lock?.acquire() else lock?.release() } }

    /** WiFi and cable, by name: without internet in them, Android sends everything through the mobile network. */
    @Suppress("DEPRECATION")
    private fun local(): List<Network> = networks.allNetworks.filter { network ->
        networks.getNetworkCapabilities(network)?.let {
            (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true
    }

    private fun interfaces() = runCatching { NetworkInterface.getNetworkInterfaces().toList() }.getOrDefault(emptyList())
        .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false) }

    /** To type it on the other device. */
    fun address(): String? = (local().flatMap { networks.getLinkProperties(it)?.linkAddresses.orEmpty().map { a -> a.address } } +
        interfaces().filter { it.name.startsWith("ap") || it.name.startsWith("swlan") || it.name.startsWith("wlan") }.flatMap { it.inetAddresses.toList() })
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress

    /** The linked devices that answer over WiFi now, but the ones that are not to be used with it. One packet is easily lost, so it asks three times. */
    fun near(): List<Found> {
        val linked = peers.all.filter { it.use != "bluetooth" }
        if (linked.isEmpty()) return emptyList()
        val at = linked.flatMap { it.addresses }.distinct().mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
        val ids = linked.map { it.id }.toSet()
        val question = JSONObject().put("hop", 1).put("ask", true).put("id", me.id).put("bluetooth", bluetoothOn()).toString()
        return discover(2000, at, 3, ids, question).filter { it.id in ids }
    }

    /**
     * Asks [times] in [millis], and ends early when all [wanted] have answered. [ask] only goes to the addresses in [also]:
     * some routers only let through what goes to everybody, so getting that proves nothing.
     */
    fun discover(millis: Long = 1200, also: List<InetAddress> = emptyList(), times: Int = 2, wanted: Set<String> = emptySet(), ask: String = PLAIN): List<Found> {
        val found = ConcurrentHashMap<String, Found>()
        val (plain, question) = listOf(PLAIN, ask).map { it.toByteArray() }
        val everybody = interfaces().flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.toSet() + InetAddress.getByName("255.255.255.255")
        val start = System.nanoTime()
        (local() + null).map { network ->
            thread(isDaemon = true) {
                try {
                    DatagramSocket().use { udp ->
                        udp.broadcast = true
                        network?.bindSocket(udp)
                        var asked = 0
                        while (wanted.isEmpty() || !found.keys.containsAll(wanted)) {
                            val past = (System.nanoTime() - start) / 1_000_000
                            if (past >= millis) break
                            if (asked < times && past >= asked * millis / (times + 1)) {
                                asked++
                                for (address in everybody) runCatching { udp.send(DatagramPacket(plain, plain.size, address, PORT)) }
                                for (address in also) runCatching { udp.send(DatagramPacket(question, question.size, address, PORT)) }
                            }
                            // Never long: another network can have found them all.
                            udp.soTimeout = ((if (asked < times) asked * millis / (times + 1) else millis) - past).coerceIn(1, 200).toInt()
                            val packet = DatagramPacket(ByteArray(2048), 2048)
                            try { udp.receive(packet) } catch (_: SocketTimeoutException) { continue }
                            read(packet)?.takeIf { it.id != me.id }?.let { found[it.id] = it }
                        }
                    }
                } catch (_: IOException) {
                }
            }
        }.forEach { it.join(millis + 500) }
        return found.values.sortedBy { it.name }
    }

    private fun read(packet: DatagramPacket): Found? = try {
        val info = JSONObject(String(packet.data, 0, packet.length))
        Found(info.getString("id"), info.getString("name").filter { !it.isISOControl() }.take(64), info.getString("kind"), packet.address.hostAddress.orEmpty(), info.getInt("port"), bluetoothOff = info.opt("bluetooth") == false)
            .takeIf { info.getInt("hop") == 1 && it.id.length == 64 && it.kind in KINDS && it.port in 1..65535 }
    } catch (_: JSONException) { null }

    /** Through each local network, and then the usual way, which reaches the ones connected to this phone's hotspot. */
    private fun open(address: String, port: Int): Raw {
        var last = IOException("no network")
        for (network in local() + null) {
            val socket = Socket()
            try {
                network?.bindSocket(socket)
                socket.connect(InetSocketAddress(address, port), CONNECT_MS)
                socket.tcpNoDelay = true
                return raw(socket)
            } catch (e: IOException) {
                runCatching { socket.close() }
                last = e
            }
        }
        throw last
    }

    /** Where it was the last time first, then wherever it answers. */
    fun connect(id: String): Link {
        val peer = peers.get(id) ?: throw HopError("not_paired")
        val gateways = local().flatMap { networks.getLinkProperties(it)?.routes.orEmpty() }.filter { it.isDefaultRoute }.mapNotNull { (it.gateway as? Inet4Address)?.hostAddress }
        for (address in (peer.addresses + gateways).distinct()) {
            try { return Tls.to(open(address, PORT), me, id).also { peers.workedAt(id, address) } } catch (e: IOException) { Log.i(Hop.TAG, "wifi to ${peer.kind}: $e") }
        }
        val now = discover().firstOrNull { it.id == id } ?: throw IOException("no answer")
        return Tls.to(open(now.address!!, now.port), me, id).also { peers.workedAt(id, now.address) }
    }

    fun pair(address: String, port: Int, confirm: (String, Peer) -> Boolean): Peer {
        val link = Tls.toPair(open(address, port), 120_000)
        return try { Pairing.ask(link, me, confirm).copy(addresses = listOf(address), last = "wifi") } finally { link.close() }
    }

    companion object {
        const val PORT = 47321
        private const val CONNECT_MS = 2000
        private const val PLAIN = "{\"hop\": 1, \"ask\": true}"
    }
}
