package io.github.aidem12.hop.data

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.aidem12.hop.Hop
import io.github.aidem12.hop.core.Door
import io.github.aidem12.hop.core.HopError
import io.github.aidem12.hop.core.Identity
import io.github.aidem12.hop.core.Link
import io.github.aidem12.hop.core.Pairing
import io.github.aidem12.hop.core.Peer
import io.github.aidem12.hop.core.Raw
import io.github.aidem12.hop.core.Tls
import io.github.aidem12.hop.core.hex
import java.io.IOException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.concurrent.thread

/** Bluetooth, for when WiFi does not answer. See "Bluetooth" in docs/protocol.md. */
@SuppressLint("MissingPermission")
class Bluetooth(private val context: Context, private val me: Identity, private val peers: Peers, private val door: Door,
                private val met: (String) -> Unit) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var listener: Thread? = null
    val on get() = adapter?.isEnabled == true
    val usable get() = allowed(context) && on

    @Synchronized fun start() {
        if (adapter == null || !allowed(context) || listener?.isAlive == true) return
        listener = thread(isDaemon = true, name = "hop-bluetooth") {
            while (allowed(context)) {
                if (adapter.isEnabled) try { listen() } catch (e: IOException) { Log.i(Hop.TAG, "bluetooth: $e") } catch (e: SecurityException) { Log.w(Hop.TAG, "bluetooth: $e") }
                Thread.sleep(if (adapter.isEnabled) 15_000 else 2_000)      // off: it can be turned on at any moment
            }
        }
    }

    private fun raw(socket: BluetoothSocket) = Raw(socket.inputStream, socket.outputStream, socket::close)

    private fun listen() = adapter!!.listenUsingInsecureRfcommWithServiceRecord("Hop", SERVICE).use { server ->
        while (true) {
            val socket = server.accept()
            thread(isDaemon = true, name = "hop-bluetooth-in") {
                val address = socket.remoteDevice.address
                try {
                    door.handle(raw(socket), { peers.bluetoothAt(it, address); met(it) }) { it.copy(bluetooth = address, last = "bluetooth") }
                } catch (e: IOException) { if ("socket closed" !in e.message.orEmpty()) Log.i(Hop.TAG, "bluetooth in: $e") } catch (e: HopError) { Log.i(Hop.TAG, "bluetooth in: ${e.code}") } finally {
                    runCatching { socket.close() }
                }
            }
        }
    }

    /** The Deck and the PC are always on the same channel, which Android can only be told through a hidden method. */
    private fun socket(device: BluetoothDevice, kind: String, secure: Boolean = isPaired(device)): BluetoothSocket =
        if (kind == "android") device.createInsecureRfcommSocketToServiceRecord(SERVICE)
        else BluetoothDevice::class.java.getMethod(if (secure) "createRfcommSocket" else "createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            .invoke(device, CHANNEL) as BluetoothSocket

    private fun isPaired(device: BluetoothDevice) = device.bondState == BluetoothDevice.BOND_BONDED

    /** Whether the system is paired with it, without which Android turns down the connection. */
    fun prepared(address: String): Boolean = try { usable && isPaired(adapter!!.getRemoteDevice(address)) } catch (_: SecurityException) { false }

    /** Pairs the two systems: a secure connection makes Android ask, with classic Bluetooth. The other one must have its linking screen open. */
    fun prepare(address: String): Boolean = try {
        val device = adapter!!.getRemoteDevice(address)
        if (!isPaired(device)) {
            val socket = socket(device, "pc", secure = true)
            try { socket.connect() } catch (e: IOException) { Log.i(Hop.TAG, "bluetooth to prepare: $e") } finally { runCatching { socket.close() } }
            // The connection can give up while the person is still comparing the number.
            var left = 80
            while (device.bondState == BluetoothDevice.BOND_BONDING && left-- > 0) Thread.sleep(500)
        }
        isPaired(device)
    } catch (e: SecurityException) { false } catch (e: ReflectiveOperationException) { Log.w(Hop.TAG, "bluetooth to prepare: $e"); false }

    /** The devices that can be a Deck, a PC or a phone, so no headphones. */
    private fun fits(device: BluetoothDevice) = device.bluetoothClass?.majorDeviceClass in KINDS

    /** What a Deck or a PC sends while its linking screen is open: see "Pairing" in docs/protocol.md. */
    private fun found(result: ScanResult): Found? {
        val data = result.scanRecord?.getManufacturerSpecificData(COMPANY)?.takeIf { it.size == 19 && it.copyOf(MARK.size).contentEquals(MARK) } ?: return null
        val kind = when (data[4].toInt()) { 1 -> "deck"; 2 -> "pc"; else -> return null }
        val address = data.copyOfRange(13, 19).takeIf { bytes -> bytes.any { it != 0.toByte() } }?.joinToString(":") { "%02X".format(it) } ?: result.device.address
        val name = result.scanRecord?.deviceName?.filter { !it.isISOControl() }?.trim()?.take(64).orEmpty()
        val plain = if (kind == "deck") "Steam Deck" else "PC"
        return Found(data.copyOfRange(5, 13).hex(), if (name.isEmpty() || name.equals("steamdeck", true)) plain else name, kind, null, 0, address)
    }

    /**
     * Looks for devices with Hop while [going], at most [millis]; [change] gets the list every time it grows.
     * It is long because some phones only listen now and then.
     */
    fun nearby(going: () -> Boolean, millis: Long = 25_000, change: (List<Found>) -> Unit) {
        val scanner = adapter?.bluetoothLeScanner
        if (!usable || !mayLook(context) || scanner == null) return
        val devices = LinkedHashMap<String, Found>()
        val heard = HashSet<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) {
                heard += result.device.address
                val found = found(result) ?: return
                if (devices.put(found.id, found) == found) return
                Log.i(Hop.TAG, "bluetooth: ${found.kind} with Hop, ${result.rssi} dBm")
                change(devices.values.toList())
            }
            override fun onScanFailed(code: Int) { Log.w(Hop.TAG, "bluetooth scan: $code") }
        }
        // Everything is heard and chosen here: a filter goes to the Bluetooth chip, which on some phones has no room left and hears nothing.
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            val end = SystemClock.elapsedRealtime() + millis
            try { while (going() && SystemClock.elapsedRealtime() < end) Thread.sleep(200) } finally { scanner.stopScan(callback) }
            Log.i(Hop.TAG, "bluetooth scan: ${heard.size} devices, ${devices.size} with Hop")
        } catch (e: SecurityException) { Log.w(Hop.TAG, "bluetooth scan: $e") } catch (e: IllegalStateException) { Log.i(Hop.TAG, "bluetooth scan: $e") }
    }

    fun pair(address: String, confirm: (String, Peer) -> Boolean): Peer = try {
        if (!prepare(address)) throw IOException("not paired with the system")
        val socket = socket(adapter!!.getRemoteDevice(address), "pc")
        try { socket.connect() } catch (e: IOException) { runCatching { socket.close() }; throw e }
        val link = Tls.toPair(raw(socket), 120_000)
        try { Pairing.ask(link, me, confirm).copy(bluetooth = address, last = "bluetooth") } finally { link.close() }
    } catch (e: SecurityException) { throw IOException(e) } catch (e: ReflectiveOperationException) { throw IOException(e) }

    /** Connects once and says nothing: it proves that Bluetooth works, and the other device learns which address is this one. */
    fun greet(id: String): Boolean = try {
        calling.withLock {
            val link = connect(id, known = true)
            try { Thread.sleep(1_000) } finally { link.close() }      // closing at once can lose what is on its way
        }
        true
    } catch (e: IOException) { Log.i(Hop.TAG, "bluetooth greeting: $e"); false } catch (e: HopError) { Log.i(Hop.TAG, "bluetooth greeting: ${e.code}"); false }

    /** There can only be one connection from here to each device. */
    private val calling = ReentrantLock()

    /** Where it was the last time and then, unless only [known], the devices paired with the system. */
    fun connect(id: String, known: Boolean = false): Link = calling.withLock { call(id, known) }

    private fun call(id: String, only: Boolean): Link {
        val peer = peers.get(id) ?: throw HopError("not_paired")
        var last = IOException("no Bluetooth device")
        try {
            val known = peer.bluetooth?.let { adapter?.getRemoteDevice(it) }
            val others = if (only) emptyList() else adapter?.bondedDevices.orEmpty().filter(::fits)
            for (device in (listOfNotNull(known) + others).distinct()) {
                val socket = try { socket(device, peer.kind) } catch (e: ReflectiveOperationException) { throw IOException(e) }
                try {
                    socket.connect()
                    return Tls.to(raw(socket), me, id).also { peers.bluetoothAt(id, device.address) }
                } catch (e: IOException) {
                    Log.i(Hop.TAG, "bluetooth to ${peer.kind}: $e")
                    runCatching { socket.close() }
                    last = e
                }
            }
        } catch (e: SecurityException) {
            throw IOException(e)
        }
        throw last
    }

    companion object {
        private val SERVICE = UUID.fromString("7b0f5b2e-64c1-4d0e-9a3b-0d5e6c1f4a27")
        private const val CHANNEL = 27
        private const val COMPANY = 0xFFFF
        private val MARK = "HOP1".toByteArray()
        private val KINDS = setOf(BluetoothClass.Device.Major.COMPUTER, BluetoothClass.Device.Major.PHONE, BluetoothClass.Device.Major.TOY)
        /** Before Android 12 looking around needs the location, which Hop does not ask for: there, linking is only over WiFi. */
        private fun mayLook(context: Context) = Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        fun allowed(context: Context) = Build.VERSION.SDK_INT < 31 || context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    }
}
