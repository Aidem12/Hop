package io.github.aidem12.hop.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** This device: what it is called and the certificate that proves it. */
class Identity(val name: String, val kind: String, val key: PrivateKey, val certificate: X509Certificate) {
    val id = idOf(certificate)
}

fun idOf(certificate: X509Certificate) = sha256(certificate.encoded).hex()

/** An open connection of any kind (WiFi or Bluetooth), before TLS. */
class Raw(val input: InputStream, val output: OutputStream, val close: () -> Unit)

/** Always shows the same certificate, or none. */
private class OneKey(private val identity: Identity?) : X509ExtendedKeyManager() {
    private val alias = if (identity == null) null else "hop"
    override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = alias?.let { arrayOf(it) }
    override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = alias?.let { arrayOf(it) }
    override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias
    override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = alias
    override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
    // Asked once for each type of key; ours is the only one there is.
    override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias.takeIf { type == null || type.startsWith("EC") }
    override fun getCertificateChain(alias: String?) = identity?.let { arrayOf(it.certificate) }
    override fun getPrivateKey(alias: String?) = identity?.key
}

/** Accepts exactly the devices in [ids]; null accepts any (only for pairing, where the six digits prove it). */
@Suppress("CustomX509TrustManager")
private class Only(private val ids: Set<String>?) : X509ExtendedTrustManager() {
    private fun check(chain: Array<out X509Certificate>?) {
        val certificate = chain?.firstOrNull() ?: throw CertificateException("none")
        if (ids != null && idOf(certificate) !in ids) throw CertificateException("not paired")
    }
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?, engine: SSLEngine?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
}

/** TLS 1.3 by hand over two streams, because a Bluetooth socket is not a Socket. One thread to read and one to write. */
class Tls private constructor(private val raw: Raw, private val engine: SSLEngine, patience: Long) : Link {
    @Volatile override var patience = patience
    @Volatile private var touched = System.nanoTime()
    @Volatile private var closed = false
    private val received = ByteBuffer.allocate(engine.session.packetBufferSize * 2).apply { flip() }
    private var plain = ByteBuffer.allocate(engine.session.applicationBufferSize * 2).apply { flip() }
    private val outgoing = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
    // Bluetooth has no timeouts of its own: this one closes the connection when nothing moves.
    private val guard: ScheduledFuture<*> = clock.scheduleWithFixedDelay({
        if (System.nanoTime() - touched > this.patience * 1_000_000) drop()
    }, 500, 500, TimeUnit.MILLISECONDS)

    /** The other side's certificate; null when it showed none. */
    val peer: X509Certificate? get() = try { engine.session.peerCertificates.firstOrNull() as? X509Certificate } catch (_: SSLPeerUnverifiedException) { null }

    private fun fill() {
        received.compact()
        val count = try { raw.input.read(received.array(), received.position(), received.remaining()) } finally { received.flip() }
        if (count < 0) throw IOException("closed")
        received.limit(received.limit() + count)
        touched = System.nanoTime()
    }

    @Synchronized private fun wrap(data: ByteBuffer) {
        outgoing.clear()
        val result = engine.wrap(data, outgoing)
        if (outgoing.position() > 0) {
            touched = System.nanoTime()
            raw.output.write(outgoing.array(), 0, outgoing.position())
            raw.output.flush()
            touched = System.nanoTime()
        } else if (result.status == Status.CLOSED) throw IOException("closed")
    }

    /** Decrypts what there is into [plain]; false when the other side closed. */
    private fun unwrap(): Boolean {
        while (true) {
            plain.compact()
            val result = try { engine.unwrap(received, plain) } finally { plain.flip() }
            when (result.status!!) {
                Status.OK -> return true
                Status.CLOSED -> return false
                Status.BUFFER_UNDERFLOW -> fill()
                Status.BUFFER_OVERFLOW -> plain = ByteBuffer.allocate(plain.capacity() * 2).put(plain).apply { flip() }
            }
        }
    }

    private fun settle() {
        while (true) when (engine.handshakeStatus!!) {
            HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
            HandshakeStatus.NEED_WRAP -> wrap(EMPTY)
            HandshakeStatus.NEED_UNWRAP -> if (!unwrap()) throw SSLException("closed")
            else -> return
        }
    }

    override fun read(to: ByteArray, from: Int, count: Int): Int {
        while (!plain.hasRemaining()) {
            if (!unwrap()) return -1
            settle()
        }
        return minOf(count, plain.remaining()).also { plain.get(to, from, it) }
    }

    override fun write(data: ByteArray, from: Int, count: Int) {
        val buffer = ByteBuffer.wrap(data, from, count)
        while (buffer.hasRemaining()) wrap(buffer)
    }

    /** Closes at once; whoever is reading or writing gets an IOException. */
    fun drop() {
        closed = true
        guard.cancel(false)
        runCatching { raw.close() }
    }

    override fun close() {
        if (!closed) runCatching { engine.closeOutbound(); wrap(EMPTY) }
        drop()
    }

    companion object {
        private val EMPTY: ByteBuffer = ByteBuffer.allocate(0)
        private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "hop-clock").apply { isDaemon = true } }
        const val PATIENCE = 15_000L

        private fun start(raw: Raw, me: Identity?, ids: Set<String>?, client: Boolean, patience: Long): Tls {
            val context = SSLContext.getInstance("TLSv1.3")
            context.init(arrayOf(OneKey(me)), arrayOf(Only(ids)), null)
            val engine = context.createSSLEngine()
            engine.useClientMode = client
            engine.enabledProtocols = arrayOf("TLSv1.3")
            if (!client) engine.wantClientAuth = true
            val tls = Tls(raw, engine, patience)
            try {
                engine.beginHandshake()
                tls.settle()
            } catch (e: Exception) {
                tls.drop()
                throw e as? IOException ?: IOException(e)
            }
            return tls
        }

        /** To a paired device; anybody else is turned down. */
        fun to(raw: Raw, me: Identity, peer: String, patience: Long = PATIENCE) = start(raw, me, setOf(peer), true, patience)
        fun toPair(raw: Raw, patience: Long) = start(raw, null, null, true, patience)
        fun from(raw: Raw, me: Identity, paired: Set<String>, patience: Long = PATIENCE) = start(raw, me, paired, false, patience)
    }
}
