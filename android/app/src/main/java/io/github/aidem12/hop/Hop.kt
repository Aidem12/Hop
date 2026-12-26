package io.github.aidem12.hop

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aidem12.hop.core.Door
import io.github.aidem12.hop.core.HopError
import io.github.aidem12.hop.core.Pairing
import io.github.aidem12.hop.core.Peer
import io.github.aidem12.hop.core.Progress
import io.github.aidem12.hop.core.Receiver
import io.github.aidem12.hop.core.Route
import io.github.aidem12.hop.core.Saved
import io.github.aidem12.hop.core.Sending
import io.github.aidem12.hop.core.State
import io.github.aidem12.hop.core.USES
import io.github.aidem12.hop.core.message
import io.github.aidem12.hop.core.send
import io.github.aidem12.hop.data.Bluetooth
import io.github.aidem12.hop.data.Downloads
import io.github.aidem12.hop.data.Entry
import io.github.aidem12.hop.data.Files
import io.github.aidem12.hop.data.Found
import io.github.aidem12.hop.data.History
import io.github.aidem12.hop.data.HopService
import io.github.aidem12.hop.data.Keys
import io.github.aidem12.hop.data.Peers
import io.github.aidem12.hop.data.Pick
import io.github.aidem12.hop.data.Wifi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.TimeUnit

class HopApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Hop.start(this)
    }
}

/** The linking screen. */
sealed interface Linking {
    data class Search(val found: List<Found>, val busy: Boolean) : Linking
    /** [closed]: the other device does not have its linking screen open. */
    class Wait(val closed: Boolean = false) : Linking
    data class Code(val code: String, val peer: Peer) : Linking
    data class Done(val peer: Peer) : Linking
    data class Failed(val error: String) : Linking
}

/** A transfer on the screen; [peer] is the name of the other device. */
data class Shown(val progress: Progress, val peer: String)

/** Everything the screens and the service share. The state is read by Compose and only written on the main thread. */
object Hop {
    const val TAG = "Hop"
    private const val OPENING = 180_000_000_000        // ns, to open the linking screen of the other device
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: Context
    lateinit var peers: Peers
        private set
    lateinit var history: History
        private set
    private lateinit var wifi: Wifi
    private lateinit var bluetooth: Bluetooth
    private lateinit var receiver: Receiver
    private lateinit var door: Door
    private var myId = ""

    var chosen by mutableStateOf<List<Pick>>(emptyList())
        private set
    var preparing by mutableStateOf(false)
        private set
    var sending by mutableStateOf<Shown?>(null)
        private set
    var receiving by mutableStateOf<List<Shown>>(emptyList())
        private set
    var linking by mutableStateOf<Linking?>(null)
        private set
    var always by mutableStateOf(true)
        private set
    /** Whether to announce what arrives. */
    var notices by mutableStateOf(true)
        private set
    private var job: Sending? = null
    private var ticker: Job? = null
    private val answers = SynchronousQueue<Boolean>()

    fun start(context: Context) {
        app = context.applicationContext
        val settings = app.getSharedPreferences("hop", Context.MODE_PRIVATE)
        always = settings.getBoolean("always", true)
        notices = settings.getBoolean("notices", true)
        targetId = settings.getString("target", "").orEmpty()
        bluetoothReady = settings.getStringSet("bluetooth", null).orEmpty().toSet()
        peers = Peers(settings)
        history = History(app)
        receiver = Receiver(Downloads(app), ::agree) { peer, progress, files -> 
            if (progress.state == State.Done) history.keep(progress.id, files.firstNotNullOfOrNull { History.small(app, Uri.parse(it.uri)) })
            scope.launch { arrived(peer, progress, files) }
        }
        // Making the key the first time takes a moment.
        scope.launch(Dispatchers.IO) {
            val me = try { Keys.identity(app) } catch (e: Exception) { Log.e(TAG, "key", e); return@launch }
            myId = me.id
            door = Door(me, receiver, peers::ids, linked = { peer, error -> scope.launch { linked(peer, error) } })
            wifi = Wifi(app, me, peers, door, { ready && bluetooth.usable }) { id, off -> scope.launch { heard(id, off) } }
            bluetooth = Bluetooth(app, me, peers, door) { id -> scope.launch { met(id, true) } }
            wifi.start()
            bluetooth.start()
            withContext(Dispatchers.Main) { look() }
        }
    }

    private val ready get() = ::bluetooth.isInitialized
    fun permissionsChanged() { if (ready) bluetooth.start(); look() }

    /** The linked devices whose Bluetooth is not ready yet, because the two systems are not paired. */
    var unprepared by mutableStateOf<Set<String>>(emptySet())
        private set
    /** The linked devices that Bluetooth can be used with. */
    var bluetoothReady by mutableStateOf<Set<String>>(emptySet())
        private set
    /** The ones with Bluetooth turned off, here or there. */
    var withoutBluetooth by mutableStateOf<Set<String>>(emptySet())
        private set
    /** Whether each one answered over Bluetooth, asked when WiFi does not reach it; without it, it is not known. */
    var reached by mutableStateOf<Map<String, Boolean>>(emptyMap())
        private set
    private val metAt = HashMap<String, Long>()
    /** The linked devices that answer over WiFi; null until it is known. */
    var near by mutableStateOf<Set<String>?>(null)
        private set
    var preparingBluetooth by mutableStateOf(false)
        private set

    private fun look() {
        if (!ready || (bluetoothAllowed && !bluetooth.on)) return      // turned off, the system does not say who it is paired with
        val known = if (bluetooth.usable) peers.all.filter { it.bluetooth != null } else emptyList()
        val (done, left) = known.partition { it.kind == "android" || bluetooth.prepared(it.bluetooth!!) }
        bluetoothReady = done.map { it.id }.toSet()
        app.getSharedPreferences("hop", Context.MODE_PRIVATE).edit().putStringSet("bluetooth", bluetoothReady).apply()
        unprepared = left.map { it.id }.toSet()
        greet()
    }

    /** Those that know this phone's Bluetooth address since the app started; the phone cannot tell it, they see it when it connects. */
    private val greeted = HashSet<String>()
    private var greeting = false

    private fun greet() {
        // When it does not answer, it is tried again the next time the app is opened.
        greet((bluetoothReady - greeted).firstOrNull { peers.get(it)?.use != "wifi" } ?: return) { if (it) greet() }
    }

    private fun greet(id: String, then: (Boolean) -> Unit = {}) {
        if (!ready || !bluetooth.usable || greeting || sending?.progress?.state?.over == false || receiving.isNotEmpty()) return
        greeting = true
        val began = SystemClock.elapsedRealtime()
        scope.launch {
            // Twice: the two can be calling each other at the same time.
            val done = withContext(Dispatchers.IO) { bluetooth.greet(id) || (sending?.progress?.state?.over != false && bluetooth.greet(id)) }
            greeting = false
            if (done) greeted += id
            if (done || (metAt[id] ?: 0) < began) met(id, done)      // unless it connected in the meantime
            then(done)
        }
    }

    private fun met(id: String, answered: Boolean) {
        if (reached[id] != answered) Log.i(TAG, "bluetooth: ${peers.get(id)?.kind} ${if (answered) "answers" else "does not answer"}")
        metAt[id] = SystemClock.elapsedRealtime()
        reached = reached + (id to answered)
    }

    /** When each one was last heard over WiFi, and those that said that their Bluetooth is off. */
    private val heardAt = HashMap<String, Long>()
    private val saidOff = HashSet<String>()

    /** It answered over WiFi, or asked: either way WiFi goes from there to here. */
    private fun heard(id: String, bluetoothOff: Boolean) {
        if (peers.get(id) == null) return
        heardAt[id] = SystemClock.elapsedRealtime()
        if (bluetoothOff) saidOff += id else saidOff -= id
        near?.let { near = it + id }
    }

    /** While the app is on the screen, finds out which way a transfer would take. */
    suspend fun watch() = coroutineScope {
        var asks = 0
        reached = emptyMap()
        metAt.clear()
        launch {
            while (true) {
                if (ready && peers.all.isNotEmpty()) {
                    withContext(Dispatchers.IO) { wifi.near() }.forEach { heard(it.id, it.bluetoothOff) }
                    asks++
                    tell()
                }
                delay(if (ready) 4_000 else 300)
            }
        }
        try {
            while (true) {
                if (ready) judge(withContext(Dispatchers.IO) { wifi.address() } != null, asks)
                delay(1_000)
            }
        } finally { near = null; withoutBluetooth = emptySet() }
    }

    /** WiFi loses a lot now and then, so it is only taken as lost after a while without hearing from a device. */
    private fun judge(network: Boolean, asks: Int) {
        val now = SystemClock.elapsedRealtime()
        fun silent(id: String) = if (network) now - (heardAt[id] ?: -60_000) else 60_000
        val ids = peers.ids()
        val all = ids.filter { silent(it) < WIFI_MS }.toSet()
        near = all.takeIf { asks > 1 || !network || it.size == ids.size }
        withoutBluetooth = if (bluetooth.on) saidOff intersect all else ids
        if (!bluetooth.on) { reached = emptyMap(); metAt.clear(); return }
        if (ids.any { it !in bluetoothReady && it !in unprepared }) look()
        // Over WiFi it says whether its Bluetooth is on. Without WiFi only Bluetooth itself can tell, but not before: with one antenna for both, it makes WiFi worse.
        val (doubt, sure) = peers.all.filter { it.use != "wifi" }.partition { it.use == "bluetooth" || silent(it.id) > DOUBT_MS }
        sure.map { it.id }.toSet().let { known -> if (known.any { it in reached }) { reached = reached - known; metAt -= known } }
        if (asks > 0) doubt.map { it.id }.filter { it in bluetoothReady && now - (metAt[it] ?: -60_000) > if (reached[it] == false) GONE_MS else GREET_MS }
            .minByOrNull { metAt[it] ?: 0 }?.let { greet(it) }
    }

    private const val WIFI_MS = 15_000L
    private const val DOUBT_MS = 10_000L
    private const val GREET_MS = 11_000L
    private const val GONE_MS = 14_000L
    private const val TELL_MS = 15_000L

    /** The way a transfer would go now: WiFi when it answers, or else Bluetooth; null when there is none, or it is not known. */
    fun way(peer: Peer): String? {
        val wifi = if (peer.use == "bluetooth") false else near?.contains(peer.id)
        return if (wifi != false) "wifi".takeIf { wifi == true } else "bluetooth".takeIf { peer.use != "wifi" && peer.id in bluetoothReady && peer.id !in withoutBluetooth && reached[peer.id] == true }
    }

    /** Whether it cannot be used: turned off here or there, or without an answer. While it is not known it is neither. */
    fun off(peer: Peer, way: String) = if (way == "wifi") near?.contains(peer.id) == false
        else peer.id !in bluetoothReady || peer.id in withoutBluetooth || ((peer.use == "bluetooth" || near?.contains(peer.id) != true) && reached[peer.id] == false)

    /** The ways to use with it. */
    fun ways(peer: Peer) = if (peer.use != "auto") listOf(peer.use) else listOfNotNull("wifi".takeIf { peer.addresses.isNotEmpty() || peer.last == "wifi" }, "bluetooth".takeIf { peer.id in bluetoothReady })

    /** The way that this phone and that device use: "wifi", "bluetooth", or "auto" for the first one that answers. */
    fun use(peer: Peer, way: String) {
        peers.use(peer.id, way)
        reached = reached - peer.id
        metAt -= peer.id
        toldAt = 0
        tell()
    }

    /** What the other device says about it. Not on the main thread. */
    private fun agree(id: String, way: String, change: Int) = if (way in USES && change >= 0) peers.agree(id, way, change, myId < id) else null

    private var telling = false
    private var toldAt = 0L

    /** Tells the others what was chosen here, over whichever way answers; it is tried again until they know. */
    private fun tell() {
        val untold = peers.all.filter { !it.told }
        val now = SystemClock.elapsedRealtime()
        if (!ready || telling || untold.isEmpty() || (toldAt > 0 && now - toldAt < TELL_MS) || sending?.progress?.state?.over == false || receiving.isNotEmpty()) return
        telling = true
        toldAt = now
        scope.launch {
            withContext(Dispatchers.IO) { untold.forEach { peer -> runCatching { tell(peer.id) }.onFailure { Log.i(TAG, "the way to use was not told: $it") } } }
            telling = false
        }
    }

    private fun tell(id: String) {
        val link = try { wifi.connect(id) } catch (e: IOException) { if (bluetooth.usable) bluetooth.connect(id, known = true) else throw e }
        try {
            val mine = peers.get(id) ?: return
            link.send("use", "use" to mine.use, "change" to mine.change)
            val answer = link.message("use")
            agree(id, answer.optString("use"), answer.optInt("change", -1))
        } finally { link.close() }
    }

    fun prepareBluetooth(peer: Peer, result: (Boolean) -> Unit) {
        val address = peer.bluetooth ?: return
        if (preparingBluetooth) return
        preparingBluetooth = true
        scope.launch {
            val done = withContext(Dispatchers.IO) { bluetooth.prepare(address) }
            preparingBluetooth = false
            look()
            result(done)
        }
    }
    val bluetoothAllowed get() = Bluetooth.allowed(app)
    val address get() = if (ready) wifi.address() else null

    fun always(on: Boolean) {
        always = on
        app.getSharedPreferences("hop", Context.MODE_PRIVATE).edit().putBoolean("always", on).apply()
        HopService.update(app)
    }

    fun notices(on: Boolean) {
        notices = on
        app.getSharedPreferences("hop", Context.MODE_PRIVATE).edit().putBoolean("notices", on).apply()
    }

    /** Whether something needs the app alive with the screen closed. */
    val active get() = always || sending?.progress?.state?.over == false || receiving.isNotEmpty()

    // Sending

    /** [more]: next to what was already chosen, not instead of it. */
    fun choose(uris: List<Uri>, more: Boolean, unreadable: () -> Unit) {
        val before = if (more) chosen.map { it.uri }.toSet() else emptySet()
        val left = (uris - before).take(Files.MOST - before.size)
        if (left.isEmpty()) return
        preparing = true
        scope.launch {
            val files = withContext(Dispatchers.IO) { runCatching { Files.open(app, left) }.onFailure { Log.w(TAG, "files", it) }.getOrNull() }
            preparing = false
            if (files.isNullOrEmpty()) unreadable() else if (more) chosen = chosen + files else { Files.release(chosen); chosen = files }
        }
    }

    /** The device that was chosen, now or the last time; with only one there is nothing to choose. */
    val target get() = peers.get(targetId) ?: peers.all.singleOrNull()
    private var targetId by mutableStateOf("")

    fun aim(peer: Peer) {
        targetId = peer.id
        app.getSharedPreferences("hop", Context.MODE_PRIVATE).edit().putString("target", peer.id).apply()
    }

    fun drop(pick: Pick) { Files.release(listOf(pick)); chosen = chosen - pick }
    fun clear() { Files.release(chosen); chosen = emptyList() }

    fun send(peer: Peer) {
        if (!ready || chosen.isEmpty() || sending?.progress?.state?.over == false) return
        val files = chosen
        chosen = emptyList()
        // For the history, of the first image or video.
        val small = scope.async(Dispatchers.IO) { files.take(20).firstNotNullOfOrNull { runCatching { History.small(app, it.uri) }.getOrNull() } }
        val routes = buildList {
            if (peer.use != "bluetooth") add(Route("wifi") { wifi.connect(peer.id) })
            if (peer.use == "bluetooth" || peer.use == "auto" && bluetooth.usable) add(Route("bluetooth") { bluetooth.connect(peer.id) })
        }
        val work = Sending(files.map { it.source }, routes)
        job = work
        sending = Shown(work.progress, peer.name)
        HopService.update(app)
        tick()
        scope.launch(Dispatchers.IO) {
            try { work.run() } catch (e: Exception) { Log.e(TAG, "sending", e) }
            val end = work.progress
            val sent = if (end.state == State.Done) files.map { Saved(it.source.name, Files.lasting(app, it.uri)) } else emptyList()
            if (end.state == State.Done) {
                // What cannot be read later is kept larger, to see it again.
                val lost = files.indexOfFirst { it.image }.takeIf { it >= 0 && sent[it].uri.isEmpty() }
                history.keep(work.id, lost?.let { runCatching { History.large(app, files[it].uri) }.getOrNull() } ?: small.await())
            }
            withContext(Dispatchers.Main) {
                if (end.state == State.Done) history.add(Entry(work.id, true, peer.name, System.currentTimeMillis(), end.route, sent))
                // What was not sent stays chosen, to try again.
                if (work.progress.state == State.Done || chosen.isNotEmpty()) Files.release(files) else chosen = files
                sending = Shown(work.progress.let { if (it.state.over) it else it.copy(state = State.Failed, error = "io") }.let { if (it.error == "unreachable" && peer.use != "auto") it.copy(error = "only_${peer.use}") else it }, peer.name)
                look()
                HopService.update(app)
            }
        }
    }

    fun cancel(id: String) {
        if (job?.id == id) job?.cancel() else scope.launch(Dispatchers.IO) { receiver.cancel(id) }
    }

    /** The person has seen the result. */
    fun seen() { if (sending?.progress?.state?.over == true) sending = null }

    private fun tick() {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (true) {
                delay(250)
                sending?.takeIf { !it.progress.state.over }?.let { shown -> job?.progress?.takeIf { !it.state.over }?.let { sending = shown.copy(progress = it) } }
                receiving = receiver.live.map { (peer, progress) -> Shown(progress.copy(route = peers.get(peer)?.last), peers.name(peer)) }
                HopService.progress(app)
                if (receiving.isEmpty() && sending?.progress?.state?.over != false) break
            }
            HopService.update(app)
        }
    }

    // Receiving

    private fun arrived(peer: String, progress: Progress, files: List<Saved>) {
        val name = peers.name(peer)
        look()
        if (!progress.state.over) return HopService.update(app).also { tick() }
        if (progress.state == State.Done) {
            if (history.all.any { it.id == progress.id }) return      // the same transfer, asked about again
            history.add(Entry(progress.id, false, name, System.currentTimeMillis(), peers.get(peer)?.last, files))
        }
        HopService.ended(app, name, progress, files)
    }

    /** Deletes a received file from Downloads, and takes it off the list. The person has been asked. */
    fun delete(entry: Entry, saved: Saved, failed: () -> Unit) {
        scope.launch {
            val gone = withContext(Dispatchers.IO) { Downloads.delete(app, Uri.parse(saved.uri)) }
            if (gone) history.drop(entry.id, saved) else failed()
        }
    }

    // Linking

    fun link() {
        if (!ready) return
        linking = Linking.Search(emptyList(), true)
        door.confirm = ::confirm
        wifi.listen(true)
        search()
    }

    fun search() {
        if (linking !is Linking.Search) return
        linking = Linking.Search((linking as Linking.Search).found, true)
        scope.launch {
            var overWifi = emptyList<Found>()
            var overBluetooth = emptyList<Found>()
            fun show(busy: Boolean) { if (linking is Linking.Search) linking = Linking.Search(together(overWifi, overBluetooth), busy) }
            val looking = launch(Dispatchers.IO) { bluetooth.nearby({ linking is Linking.Search }) { list -> scope.launch { overBluetooth = list; show(true) } } }
            overWifi = withContext(Dispatchers.IO) { wifi.discover() }
            show(true)
            looking.join()
            show(false)
        }
    }

    fun linkWith(address: String) = linkWith(Found("", "", "", address, Wifi.PORT))

    fun linkWith(found: Found) {
        var waiting = Linking.Wait()
        linking = waiting
        scope.launch(Dispatchers.IO) {
            val end = System.nanoTime() + OPENING
            var result: Pair<Peer?, String?>
            while (true) {
                result = try {
                    (pairOverWifi(found) ?: bluetooth.pair(found.bluetooth!!, ::confirm)) to null
                } catch (e: HopError) { null to e.code } catch (e: IOException) {
                    Log.i(TAG, "linking: $e")
                    null to if (found.bluetooth != null) "link_bluetooth" else "link_wifi"
                }
                if (result.second != "pair_closed" || System.nanoTime() > end) break
                // Somebody has to open the screen there. It stops when the person leaves, or the other device starts by itself.
                val still = withContext(Dispatchers.Main) {
                    (linking === waiting).also { if (it && !waiting.closed) { waiting = Linking.Wait(true); linking = waiting } }
                }
                if (!still) return@launch
                delay(1_500)
                if (withContext(Dispatchers.Main) { linking !== waiting }) return@launch
            }
            // Busy: the other device was first and its code is on the screen.
            if (result.second != "busy") withContext(Dispatchers.Main) { linked(result.first, result.second) }
        }
    }

    /** One entry for each device that is not linked yet, with the two ways to it. */
    private fun together(overWifi: List<Found>, overBluetooth: List<Found>): List<Found> {
        val known = peers.ids()
        val both = overWifi.map { found -> found.copy(bluetooth = overBluetooth.firstOrNull { found.id.startsWith(it.id) }?.bluetooth) }
        return (both + overBluetooth.filter { found -> overWifi.none { it.id.startsWith(found.id) } }).filter { found -> known.none { it.startsWith(found.id) } }
    }

    /** Null when WiFi does not reach it and there is still Bluetooth. */
    private fun pairOverWifi(found: Found): Peer? {
        val address = found.address ?: return null
        val shown = linking
        return try { wifi.pair(address, found.port, ::confirm) } catch (e: IOException) {
            // Once the digits have been on the screen it was there: that is a cut, not a silent WiFi.
            if (found.bluetooth == null || linking != shown) throw e
            null
        }
    }

    /** Runs in the thread of the connection and waits there for the person. */
    private fun confirm(code: String, peer: Peer): Boolean {
        runBlocking(Dispatchers.Main) {
            if (linking !is Linking.Search && linking !is Linking.Wait) throw HopError("busy")
            linking = Linking.Code(code, peer)
        }
        return try { answers.poll(110, TimeUnit.SECONDS) ?: false } catch (_: InterruptedException) { false }
    }

    fun answer(same: Boolean) {
        linking = Linking.Wait()
        scope.launch(Dispatchers.IO) { answers.offer(same, 2, TimeUnit.SECONDS) }
    }

    private fun linked(peer: Peer?, error: String?) {
        if (peer != null) { peers.add(peer); greeted -= peer.id }
        look()
        door.confirm = null
        wifi.listen(false)
        if (linking != null) linking = if (peer != null) Linking.Done(peer) else Linking.Failed(error ?: "lost")
    }

    fun stopLinking() {
        if (linking is Linking.Code) answer(false)
        linking = null
        if (ready) { door.confirm = null; wifi.listen(false) }
    }

    fun unlink(peer: Peer) = peers.remove(peer.id)
}
