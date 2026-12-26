package io.github.aidem12.hop.core

import org.json.JSONObject
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A device this one is linked with. [last] is how they talked the last time: "wifi" or "bluetooth". [use] is the only way that the two use, or "auto"; [change] and [told]: see "The way that the two use" in docs/protocol.md. */
data class Peer(val id: String, val name: String, val kind: String, val addresses: List<String> = emptyList(), val bluetooth: String? = null, val last: String? = null, val use: String = "auto", val change: Int = 0, val told: Boolean = true) {
    /** What the person chose here. */
    fun choose(way: String) = if (way == use) this else copy(use = way, change = change + 1, told = false)

    /** What the other device says; [first] when this one has the lowest id. */
    fun agree(way: String, number: Int, first: Boolean): Peer {
        val theirs = number > change || (number == change && way != use && !first)
        val now = if (theirs) copy(use = way, change = number) else this
        return now.copy(told = now.use == way && now.change == number)
    }
}

val USES = setOf("auto", "wifi", "bluetooth")

val KINDS = setOf("deck", "android", "pc")

/** Shows the digits and returns the answer. It is interrupted when the other side says no or leaves. */
typealias Confirm = (String, Peer) -> Boolean

// Linking: both screens show the same six digits, and both people say yes. See docs/protocol.md.
object Pairing {
    private const val NONCE = 32

    fun code(derA: ByteArray, derB: ByteArray, nonceA: ByteArray, nonceB: ByteArray): String =
        BigInteger(1, sha256("hop-pair-1".toByteArray(), derA, derB, nonceA, nonceB)).mod(BigInteger.valueOf(1_000_000)).toString().padStart(6, '0')

    private fun nonce() = ByteArray(NONCE).also(SecureRandom()::nextBytes)

    private fun who(message: JSONObject, certificate: X509Certificate): Peer {
        val kind = message.optString("kind")
        if (kind !in KINDS) throw HopError("protocol")
        return Peer(idOf(certificate), message.shortText("name").ifEmpty { kind }, kind, bluetooth = bluetoothAddress(message.opt("bluetooth")))
    }

    private fun agree(link: Link, code: String, peer: Peer, confirm: Confirm): Peer {
        val here = Thread.currentThread()
        val asking = AtomicBoolean(true)
        // A no from the other side, or a cut, takes the digits off this screen too.
        val theirs = FutureTask {
            val yes = runCatching { link.message("confirm").opt("ok") == true }.getOrDefault(false)
            synchronized(asking) { if (!yes && asking.get()) here.interrupt() }
            yes
        }
        thread(name = "hop-confirm", isDaemon = true) { theirs.run() }
        val ok = try { confirm(code, peer) } finally { synchronized(asking) { asking.set(false); Thread.interrupted() } }
        if (theirs.isDone && !theirs.get()) throw HopError("pair_refused")
        link.send("confirm", "ok" to ok)
        if (!ok || !theirs.get()) throw HopError("pair_refused")
        return peer
    }

    /** The device that starts. */
    fun ask(link: Tls, me: Identity, confirm: Confirm): Peer {
        val theirs = link.peer ?: throw HopError("protocol")
        val mine = nonce()
        link.send("pair", "protocol" to PROTOCOL, "name" to me.name, "kind" to me.kind, "cert" to pem(me.certificate),
            "commit" to sha256(mine, me.certificate.encoded).hex())
        val answer = link.message("pair", "reject")
        if (answer.getString("type") == "reject") throw HopError("pair_closed")
        val peer = who(answer, theirs)
        val other = unhex(answer.optString("nonce"), NONCE)
        link.send("reveal", "nonce" to mine.hex())
        return agree(link, code(me.certificate.encoded, theirs.encoded, mine, other), peer, confirm)
    }

    /** The device that has its linking screen open. */
    fun answer(link: Link, me: Identity, confirm: Confirm): Peer {
        val request = link.message("pair")
        if (request.opt("protocol") != PROTOCOL) throw HopError("version")
        val certificate = try { certificate(request.optString("cert")) } catch (_: CertificateException) { throw HopError("protocol") }
        val peer = who(request, certificate)
        val mine = nonce()
        link.send("pair", "name" to me.name, "kind" to me.kind, "nonce" to mine.hex())
        val other = unhex(link.message("reveal").optString("nonce"), NONCE)
        val commit = unhex(request.optString("commit"), 32)
        if (!MessageDigest.isEqual(sha256(other, certificate.encoded), commit)) throw HopError("protocol")
        return agree(link, code(certificate.encoded, me.certificate.encoded, other, mine), peer, confirm).also { link.finish() }
    }

    fun pem(certificate: X509Certificate) = "-----BEGIN CERTIFICATE-----\n" +
        Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(certificate.encoded) + "\n-----END CERTIFICATE-----\n"

    private fun certificate(pem: String) = CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate
}
