package io.github.aidem12.hop.data

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aidem12.hop.core.Peer
import org.json.JSONArray
import org.json.JSONObject

/** The linked devices. */
class Peers(private val settings: SharedPreferences) {
    var all by mutableStateOf(load())
        private set

    private fun load(): List<Peer> = runCatching {
        val list = JSONArray(settings.getString("peers", "[]"))
        (0 until list.length()).map { list.getJSONObject(it) }.map { item ->
            val addresses = item.getJSONArray("addresses")
            Peer(item.getString("id"), item.getString("name"), item.getString("kind"), (0 until addresses.length()).map(addresses::getString), item.optString("bluetooth").ifEmpty { null }, item.optString("last").ifEmpty { null }, item.optString("use", "auto"),
                // Chosen before the two shared it: the other one has to know.
                item.optInt("change", if (item.optString("use", "auto") == "auto") 0 else 1), item.optBoolean("told", item.optString("use", "auto") == "auto"))
        }
    }.getOrDefault(emptyList())

    @Synchronized private fun change(edit: (List<Peer>) -> List<Peer>) {
        val now = edit(all)
        if (now == all) return
        all = now
        settings.edit().putString("peers", JSONArray(now.map {
            JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind).put("addresses", JSONArray(it.addresses)).put("bluetooth", it.bluetooth.orEmpty()).put("last", it.last.orEmpty()).put("use", it.use).put("change", it.change).put("told", it.told)
        }).toString()).apply()
    }

    fun ids() = all.map { it.id }.toSet()
    fun get(id: String) = all.firstOrNull { it.id == id }
    fun name(id: String) = get(id)?.name.orEmpty()
    fun add(peer: Peer) = change { list -> list.filter { it.id != peer.id } + peer }
    fun use(id: String, way: String) = change { list -> list.map { if (it.id == id) it.choose(way) else it } }
    fun agree(id: String, way: String, number: Int, first: Boolean): Peer? { change { list -> list.map { if (it.id == id) it.agree(way, number, first) else it } }; return get(id) }
    fun remove(id: String) = change { list -> list.filter { it.id != id } }
    /** Keeps the last addresses that worked, the newest first. */
    fun workedAt(id: String, address: String) = change { list -> list.map { if (it.id == id) it.copy(addresses = (listOf(address) + it.addresses).distinct().take(4), last = "wifi") else it } }
    fun bluetoothAt(id: String, address: String) = change { list -> list.map { if (it.id == id) it.copy(bluetooth = address, last = "bluetooth") else it } }
}
