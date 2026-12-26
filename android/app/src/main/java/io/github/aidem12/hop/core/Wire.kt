package io.github.aidem12.hop.core

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

// Messages and chunks over a Link. See docs/protocol.md.

const val PROTOCOL = 1
const val MAX_MESSAGE = 1024 * 1024
const val MAX_CHUNK = 1024 * 1024
private const val CANCEL = -1

/** An error the screen shows in the user's language, identified by [code]. */
class HopError(val code: String) : Exception(code)

/** A stream of bytes to the other device. Reading or writing after it breaks throws an IOException. */
interface Link {
    /** How long the other side may stay silent before the connection counts as lost. */
    var patience: Long
    fun read(to: ByteArray, from: Int, count: Int): Int
    fun write(data: ByteArray, from: Int = 0, count: Int = data.size)
    fun close()
}

fun Link.exactly(count: Int): ByteArray {
    val data = ByteArray(count)
    var done = 0
    while (done < count) {
        val got = read(data, done, count - done)
        if (got < 0) throw IOException("closed")
        done += got
    }
    return data
}

private fun Link.number() = ByteBuffer.wrap(exactly(4)).int
private fun number(value: Int) = ByteBuffer.allocate(4).putInt(value).array()

fun Link.send(type: String, vararg values: Pair<String, Any?>) {
    val message = JSONObject().put("type", type)
    for ((key, value) in values) if (value != null) message.put(key, value)
    val data = message.toString().toByteArray()
    if (data.size > MAX_MESSAGE) throw HopError("too_many")
    write(number(data.size) + data)
}

fun Link.message(vararg types: String): JSONObject {
    val size = number()
    if (size !in 0..MAX_MESSAGE) throw HopError("protocol")
    val message = try { JSONObject(String(exactly(size))) } catch (_: JSONException) { throw HopError("protocol") }
    if (message.optString("type") !in types) throw HopError("protocol")
    return message
}

fun Link.chunk(data: ByteArray, count: Int) {
    write(number(count))
    if (count > 0) write(data, 0, count)
}

fun Link.cancelled() = write(number(CANCEL))

/** The next piece of a file; null at its end. */
fun Link.chunk(): ByteArray? {
    val size = number()
    if (size == CANCEL) throw HopError("cancelled")
    if (size !in 0..MAX_CHUNK) throw HopError("protocol")
    return if (size == 0) null else exactly(size)
}

/** Waits for the other side to close: closing first can lose the last message, above all over Bluetooth. */
fun Link.finish() {
    try {
        patience = 3000
        val rest = ByteArray(1024)
        while (read(rest, 0, rest.size) >= 0) Unit
    } catch (_: IOException) {
    }
}

fun JSONObject.shortText(key: String): String =
    (opt(key) as? String ?: throw HopError("protocol")).filter { !it.isISOControl() && it.category != CharCategory.FORMAT }.trim().take(64)

fun JSONObject.whole(key: String): Long = when (val value = opt(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw HopError("protocol")
}

fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }
fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
fun unhex(text: String, size: Int): ByteArray {
    if (text.length != size * 2 || text.any { it !in "0123456789abcdef" }) throw HopError("protocol")
    return ByteArray(size) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

private val ADDRESS = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")
fun bluetoothAddress(value: Any?) = (value as? String)?.uppercase()?.takeIf(ADDRESS::matches)
