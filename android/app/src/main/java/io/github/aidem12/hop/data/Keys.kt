package io.github.aidem12.hop.data

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.aidem12.hop.core.Identity
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.security.auth.x500.X500Principal

/** This phone's certificate. Its key never leaves the Android keystore. */
object Keys {
    private const val STORE = "AndroidKeyStore"
    private const val ALIAS = "hop"

    fun identity(context: Context): Identity {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            // TLS signs a digest it has already made, hence DIGEST_NONE.
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(X500Principal("CN=hop"))
                .setCertificateSerialNumber(BigInteger.valueOf(System.currentTimeMillis()))
                .setCertificateNotBefore(Date(946_684_800_000)).setCertificateNotAfter(Date(4_102_444_800_000))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).run { initialize(spec); generateKeyPair() }
        }
        val name = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.trim().orEmpty().ifEmpty { Build.MODEL }
        return Identity(name.take(64), "android", store.getKey(ALIAS, null) as PrivateKey, store.getCertificate(ALIAS) as X509Certificate)
    }
}
