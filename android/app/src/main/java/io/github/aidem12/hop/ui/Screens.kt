package io.github.aidem12.hop.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.aidem12.hop.Hop
import io.github.aidem12.hop.Linking
import io.github.aidem12.hop.R
import io.github.aidem12.hop.Shown
import io.github.aidem12.hop.core.Peer
import io.github.aidem12.hop.core.Saved
import io.github.aidem12.hop.core.State
import io.github.aidem12.hop.data.Entry
import io.github.aidem12.hop.data.History
import io.github.aidem12.hop.data.Pick
import io.github.aidem12.hop.data.isPicture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat

/** What only the activity can do. */
class Actions(val pick: () -> Unit, val allowBluetooth: () -> Unit, val open: (Saved) -> Unit, val share: (List<Saved>) -> Unit, val say: (Int) -> Unit)

fun errorText(context: Context, code: String?) = context.getString(when (code) {
    "unreachable" -> R.string.e_unreachable
    "only_wifi" -> R.string.e_only_wifi
    "only_bluetooth" -> R.string.e_only_bluetooth
    "lost" -> R.string.e_lost
    "link_wifi" -> R.string.e_link_wifi
    "link_bluetooth" -> R.string.e_link_bluetooth
    "no_space" -> R.string.e_no_space
    "changed" -> R.string.e_changed
    "not_found" -> R.string.e_not_found
    "damaged" -> R.string.e_damaged
    "version" -> R.string.e_version
    "pair_refused" -> R.string.e_pair_refused
    "pair_closed" -> R.string.e_pair_closed
    "cancelled" -> R.string.cancelled
    else -> R.string.e_unknown
})

@Composable
private fun size(bytes: Long): String = Formatter.formatShortFileSize(LocalContext.current, bytes)

@Composable
private fun files(count: Int) = pluralStringResource(R.plurals.files, count, count)

@Composable
fun Screen(actions: Actions) {
    Column(Modifier.fillMaxSize().background(Palette.Background).safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()) {
            val linking = Hop.linking
            var device by rememberSaveable { mutableStateOf<String?>(null) }
            val peer = device?.let(Hop.peers::get)
            if (linking != null) Link(linking, actions) else if (peer != null) Device(peer, actions) { device = null } else Home(actions) { device = it.id }
        }
    }
}

@Composable
private fun ColumnScope.Home(actions: Actions, settings: (Peer) -> Unit) {
    val peers = Hop.peers.all
    val sending = Hop.sending
    val busy = sending?.progress?.state?.over == false
    Title(stringResource(R.string.app_name), stringResource(R.string.hint))
    sending?.let { Moving(it, true) }
    Hop.receiving.forEach { Moving(it, false) }

    if (!busy) {
        val chosen = Hop.chosen
        when {
            Hop.preparing -> Card { Note(stringResource(R.string.preparing)) }
            chosen.isEmpty() -> Go(stringResource(R.string.choose), Icons.File, main = peers.isNotEmpty(), onClick = actions.pick)
            else -> Chosen(chosen, actions)
        }
        if (peers.isNotEmpty()) {
            Caption(stringResource(R.string.to))
            val target = Hop.target
            for (peer in peers) Item(Icons.of(peer.kind), peer.name, stringResource(if (peer.id in Hop.unprepared && peer.use != "wifi") R.string.unready else if (peer.id == target?.id) R.string.aimed else R.string.aim), on = peer.id == target?.id, end = {
                Hop.ways(peer).forEach { Way(it, it == Hop.way(peer), Hop.off(peer, it)) }
                Tool(Icons.More, stringResource(R.string.settings, peer.name)) { settings(peer) }
            }) {
                Hop.aim(peer)
            }
            if (chosen.isNotEmpty()) Go(stringResource(R.string.send, files(chosen.size)), Icons.Send, main = true) {
                if (target == null) actions.say(R.string.aim_first) else Hop.send(target)
            }
        } else Card(Modifier.padding(top = 6.dp)) { Note(stringResource(R.string.no_devices)) }
        Go(stringResource(if (peers.isEmpty()) R.string.link_first else R.string.link), Icons.Add, main = peers.isEmpty()) { Hop.link() }
    }

    Log(actions)
    if (peers.isNotEmpty()) {
        Spacer(Modifier.height(18.dp))
        Option(R.string.always, R.string.always_hint, Hop.always, Hop::always)
        Option(R.string.notices, R.string.notices_hint, Hop.notices, Hop::notices)
        if (!Hop.bluetoothAllowed) Card { Note(stringResource(R.string.allow_body)); Go(stringResource(R.string.allow), Icons.Bluetooth, onClick = actions.allowBluetooth) }
    }
}

/** Something to turn on or off, by pressing anywhere on it. */
@Composable
private fun Option(name: Int, hint: Int, on: Boolean, set: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = set).padding(start = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(name), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Note(stringResource(hint))
        }
        Switch(on, null, colors = SwitchDefaults.colors(checkedThumbColor = Palette.OnAccent, checkedTrackColor = Palette.Accent))
    }

/** The files that will be sent, to look at them and take some out. */
@Composable
private fun Chosen(chosen: List<Pick>, actions: Actions) {
    var all by rememberSaveable { mutableStateOf(false) }
    var view by remember { mutableStateOf<Pick?>(null) }
    val context = LocalContext.current
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${files(chosen.size)} · ${size(chosen.sumOf { it.source.size })}", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (chosen.size > 1) Text(stringResource(R.string.clear), color = Palette.Accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.pressable { Hop.clear() }.padding(8.dp))
        }
        (if (all) chosen else chosen.take(LISTED)).forEach { pick ->
            key(pick) {
                val picture by produceState<Bitmap?>(null) { value = withContext(Dispatchers.IO) { runCatching { History.small(context, pick.uri) }.getOrNull() } }
                FileRow(pick.source.name, size(pick.source.size), picture) {
                    if (pick.image) Tool(Icons.Expand, stringResource(R.string.enlarge, pick.source.name)) { view = pick }
                    Tool(Icons.Close, stringResource(R.string.take_out, pick.source.name)) { Hop.drop(pick) }
                }
            }
        }
        if (chosen.size > LISTED) Go(if (all) stringResource(R.string.less) else stringResource(R.string.more, chosen.size)) { all = !all }
        Go(stringResource(R.string.add_files), Icons.Add, onClick = actions.pick)
    }
    view?.let { pick -> Viewer(pick.source.name, { History.large(context, pick.uri) }) { view = null } }
}

private const val LISTED = 5

/** One file of several, inside a card. */
@Composable
private fun FileRow(name: String, sub: String?, picture: Bitmap?, onClick: (() -> Unit)? = null, end: @Composable () -> Unit) =
    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(if (onClick != null) Modifier.pressable(onClick = onClick) else Modifier), verticalAlignment = Alignment.CenterVertically) {
            Thumb(Icons.File, picture)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (sub != null) Text(sub, color = Palette.Sub, fontSize = 13.sp)
            }
        }
        end()
    }

/** An image, larger. [load] is not called on the main thread. */
@Composable
private fun Viewer(name: String, load: () -> Bitmap?, close: () -> Unit) = Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
    val picture by produceState<Result<Bitmap?>?>(null) { value = withContext(Dispatchers.IO) { runCatching(load) } }
    Column(Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Palette.Surface).padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Tool(Icons.Close, stringResource(R.string.close), close)
        }
        val large = picture?.getOrNull()
        if (large != null) Image(remember(large) { large.asImageBitmap() }, name, Modifier.padding(top = 6.dp, end = 8.dp).fillMaxWidth().heightIn(max = 520.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Fit)
        else Note(stringResource(if (picture == null) R.string.opening else R.string.no_picture))
    }
}

@Composable
private fun Moving(shown: Shown, sending: Boolean) = Card {
    val progress = shown.progress
    val context = LocalContext.current
    if (progress.state.over) {
        Text(stringResource(when (progress.state) { State.Done -> R.string.sent; State.Cancelled -> R.string.cancelled; else -> R.string.not_sent }, shown.peer), fontSize = 19.sp, fontWeight = FontWeight.Bold)
        if (progress.state == State.Failed) Note(errorText(context, progress.error))
        Go(stringResource(R.string.done), if (progress.state == State.Done) Icons.Check else null, main = true) { Hop.seen() }
        return@Card
    }
    val bluetooth = progress.route == "bluetooth"
    Text(stringResource(if (sending) R.string.sending else R.string.receiving, shown.peer), fontSize = 19.sp, fontWeight = FontWeight.Bold)
    Text(progress.current, color = Palette.Sub, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (progress.route != null) Badge(bluetooth)
    Track(if (progress.total > 0) progress.done.toFloat() / progress.total else 0f)
    Note(if (progress.state == State.Connecting) stringResource(R.string.searching) else stringResource(R.string.of, size(progress.done), size(progress.total)))
    if (sending && bluetooth) Note(stringResource(R.string.over_bluetooth))
    if (progress.state == State.Waiting) Note(stringResource(R.string.waiting))
    Go(stringResource(R.string.cancel)) { Hop.cancel(progress.id) }
}

private val USES = listOf(Triple("auto", R.string.use_auto, R.string.use_auto_hint), Triple("wifi", R.string.use_wifi, R.string.use_wifi_hint), Triple("bluetooth", R.string.use_bluetooth, R.string.use_bluetooth_hint))

/** What can be chosen for a device: the way to send to it, preparing Bluetooth and unlinking it. */
@Composable
private fun ColumnScope.Device(peer: Peer, actions: Actions, close: () -> Unit) {
    var unlink by remember { mutableStateOf(false) }
    BackHandler(onBack = close)
    Title(peer.name)
    Caption(stringResource(R.string.use))
    for ((use, name, hint) in USES) Item(when (use) { "wifi" -> Icons.Wifi; "bluetooth" -> Icons.Bluetooth; else -> Icons.Swap }, stringResource(name), stringResource(hint), on = peer.use == use,
        end = { if (peer.use == use) Icon(Icons.Check, null, tint = Palette.Accent, modifier = Modifier.size(22.dp)) }) { Hop.use(peer, use) }
    Text(if (peer.told) stringResource(R.string.used_by_both) else stringResource(R.string.not_told, peer.name), color = Palette.Sub, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.padding(4.dp, 12.dp))
    Prepare(peer, actions)
    Go(stringResource(R.string.done), Icons.Check, main = true, onClick = close)
    Go(stringResource(R.string.unlink)) { unlink = true }
    if (unlink) Unlink(peer) { unlink = false }
}

/** Offered until the two systems are paired, which Bluetooth needs. */
@Composable
private fun Prepare(peer: Peer, actions: Actions) {
    if (peer.id !in Hop.unprepared) return
    Card {
        Note(stringResource(R.string.prepare_body, peer.name))
        Go(stringResource(if (Hop.preparingBluetooth) R.string.wait else R.string.prepare), Icons.Bluetooth) {
            Hop.prepareBluetooth(peer) { actions.say(if (it) R.string.prepared else R.string.not_prepared) }
        }
    }
}

/** The last files sent and received. */
@Composable
private fun Log(actions: Actions) {
    val all = Hop.history.all
    if (all.isEmpty()) return
    var more by rememberSaveable { mutableStateOf(false) }
    Caption(stringResource(R.string.last_files))
    (if (more) all else all.take(SHOWN)).forEachIndexed { index, entry -> key(entry.id) { Logged(entry, index == 0, actions) } }
    if (all.size > SHOWN) Go(stringResource(if (more) R.string.less else R.string.more, all.size)) { more = !more }
    if (more) Go(stringResource(R.string.clear_log)) { more = false; Hop.history.clear() }
}

private const val SHOWN = 4

/** Touching it shows what can be done with it; for what has just arrived that is at hand. */
@Composable
private fun Logged(entry: Entry, newest: Boolean, actions: Actions) {
    val context = LocalContext.current
    val picture by produceState<Bitmap?>(null, entry) { value = withContext(Dispatchers.IO) { Hop.history.picture(entry.id) } }
    var open by rememberSaveable(newest) { mutableStateOf(newest && !entry.sent) }
    var all by rememberSaveable { mutableStateOf(false) }
    var view by remember { mutableStateOf<Saved?>(null) }
    var delete by remember { mutableStateOf<Saved?>(null) }
    val one = entry.files.singleOrNull()
    val time = DateUtils.formatSameDayTime(entry.time, System.currentTimeMillis(), DateFormat.MEDIUM, DateFormat.SHORT)
    /** Of what was sent from an app that does not let it be read again there is only the picture that was kept. */
    fun visible(file: Saved) = isPicture(file.name) && (file.uri.isNotEmpty() || (picture != null && file == entry.pictured))
    Item(Icons.File, one?.name ?: files(entry.files.size), stringResource(if (entry.sent) R.string.log_sent else R.string.log_received, entry.peer, time), picture = picture,
        end = {
            entry.route?.let { Way(it) }
            if (one != null && visible(one)) Tool(Icons.Expand, stringResource(R.string.enlarge, one.name)) { view = one }
        },
        onClick = if (entry.sent && one != null) null else ({ open = !open }))
    if (open && one == null) Card {
        (if (all) entry.files else entry.files.take(LISTED)).forEachIndexed { index, file ->
            key(index, file) {
                val small by produceState<Bitmap?>(null) { if (file.uri.isNotEmpty()) value = withContext(Dispatchers.IO) { runCatching { History.small(context, Uri.parse(file.uri)) }.getOrNull() } }
                FileRow(file.name, null, small ?: picture.takeIf { file == entry.pictured }, onClick = if (file.uri.isEmpty()) null else ({ actions.open(file) })) {
                    if (visible(file)) Tool(Icons.Expand, stringResource(R.string.enlarge, file.name)) { view = file }
                    if (!entry.sent) Tool(Icons.Trash, stringResource(R.string.delete_one, file.name)) { delete = file }
                }
            }
        }
        if (entry.files.size > LISTED) Go(if (all) stringResource(R.string.less) else stringResource(R.string.more, entry.files.size)) { all = !all }
    }
    if (open && !entry.sent) {
        Row {
            if (one != null) Go(stringResource(R.string.open), modifier = Modifier.weight(1f).padding(end = 8.dp)) { actions.open(one) }
            Go(stringResource(R.string.share), modifier = Modifier.weight(1f)) { actions.share(entry.files) }
        }
        if (one != null) Go(stringResource(R.string.delete), Icons.Trash) { delete = one }
    }
    view?.let { file ->
        Viewer(file.name, { file.uri.takeIf { it.isNotEmpty() }?.let { History.large(context, Uri.parse(it)) } ?: if (file == entry.pictured) Hop.history.picture(entry.id, whole = true) else null }) { view = null }
    }
    delete?.let { file -> Delete(file, { delete = null }) { Hop.delete(entry, file) { actions.say(R.string.not_deleted) } } }
}

@Composable
private fun Delete(file: Saved, close: () -> Unit, yes: () -> Unit) = AlertDialog(onDismissRequest = close, containerColor = Palette.Surface,
    title = { Text(stringResource(R.string.delete_title, file.name)) }, text = { Text(stringResource(R.string.delete_body), color = Palette.Sub) },
    confirmButton = { TextButton({ yes(); close() }) { Text(stringResource(R.string.delete), color = Palette.Red) } },
    dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })

@Composable
private fun Unlink(peer: Peer, close: () -> Unit) = AlertDialog(onDismissRequest = close, containerColor = Palette.Surface,
    title = { Text(stringResource(R.string.unlink_title, peer.name)) }, text = { Text(stringResource(R.string.unlink_body), color = Palette.Sub) },
    confirmButton = { TextButton({ Hop.unlink(peer); close() }) { Text(stringResource(R.string.unlink)) } },
    dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })

private val ADDRESS = Regex("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})")

@Composable
private fun ColumnScope.Link(linking: Linking, actions: Actions) {
    BackHandler { Hop.stopLinking() }
    val context = LocalContext.current
    when (linking) {
        is Linking.Search -> {
            Title(stringResource(R.string.link_title), stringResource(R.string.link_hint))
            linking.found.forEach { found ->
                Item(Icons.of(found.kind), found.name, listOfNotNull(found.address?.let { "WiFi" }, found.bluetooth?.let { "Bluetooth" }).joinToString(" · "), on = true) { Hop.linkWith(found) }
            }
            Go(stringResource(if (linking.busy) R.string.looking else R.string.again), Icons.Refresh, main = linking.found.isEmpty()) { if (!linking.busy) Hop.search() }
            var typing by rememberSaveable { mutableStateOf(false) }
            if (typing) {
                Caption(stringResource(R.string.by_address))
                var address by rememberSaveable { mutableStateOf("") }
                var wrong by remember { mutableStateOf(false) }
                val go = {
                    val parts = ADDRESS.matchEntire(address.trim())?.groupValues?.drop(1)?.map(String::toInt)
                    wrong = parts == null || parts.any { it > 255 }
                    if (!wrong) Hop.linkWith(address.trim())
                }
                OutlinedTextField(address, { address = it; wrong = false }, Modifier.padding(top = 6.dp).fillMaxWidth(), singleLine = true, isError = wrong, label = { Text(stringResource(R.string.address)) },
                    supportingText = if (wrong) ({ Text(stringResource(R.string.bad_address)) }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }))
                Go(stringResource(R.string.go)) { go() }
            } else if (!linking.busy) Go(stringResource(R.string.type_address)) { typing = true }
            remember { Hop.address }?.let { Text(stringResource(R.string.mine, it), color = Palette.Dim, fontSize = 13.sp, modifier = Modifier.padding(4.dp, 14.dp)) }
            Go(stringResource(R.string.cancel)) { Hop.stopLinking() }
        }
        is Linking.Wait -> {
            Title(stringResource(R.string.link_title), stringResource(if (linking.closed) R.string.open_it else R.string.wait))
            Go(stringResource(R.string.cancel)) { Hop.stopLinking() }
        }
        is Linking.Code -> {
            Title(stringResource(R.string.link_with, linking.peer.name))
            Text("${linking.code.take(3)} ${linking.code.drop(3)}", fontSize = 48.sp, fontWeight = FontWeight.Bold, letterSpacing = 4.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(vertical = 32.dp).fillMaxWidth())
            Text(stringResource(R.string.same), color = Palette.Sub, fontSize = 16.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            Go(stringResource(R.string.yes), Icons.Check, main = true) { Hop.answer(true) }
            Go(stringResource(R.string.no)) { Hop.answer(false) }
        }
        is Linking.Done -> {
            Title(stringResource(R.string.linked, linking.peer.name))
            Prepare(linking.peer, actions)
            Go(stringResource(R.string.done), Icons.Check, main = true) { Hop.stopLinking() }
        }
        is Linking.Failed -> {
            Title(stringResource(R.string.not_linked), errorText(context, linking.error))
            Go(stringResource(R.string.again), Icons.Refresh, main = true) { Hop.stopLinking(); Hop.link() }
            Go(stringResource(R.string.cancel)) { Hop.stopLinking() }
        }
    }
}
