package org.lineageos.pcprint.share

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.math.BigInteger
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal
import org.lineageos.pcprint.core.share.ServerSockets

private const val TAG = "PcPrint"

/**
 * IPP over TLS for the shared printers (_ipps._tcp). The key is an EC key in the Android keystore with a
 * self-signed certificate, made once; clients accept it the way they accept printers' own certificates.
 * The key never leaves the keystore: Conscrypt signs the handshake through it.
 */
object ServerTls {
    private const val ALIAS = "pcprint-sharing"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val CURVE = "secp256r1"
    private const val VALID_YEARS = 20L
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** A TLS server socket on [preferred] (or any free port), or null when TLS cannot be set up here. */
    fun bind(preferred: Int, computerName: String): ServerSocket? = try {
        val factory = contextFor(computerName).serverSocketFactory
        ServerSockets.bind(preferred) { factory.createServerSocket() }
    } catch (e: Exception) {
        Log.w(TAG, "Printer sharing without TLS", e)
        null
    }

    private fun contextFor(computerName: String): SSLContext {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!store.containsAlias(ALIAS)) generate(computerName)
        val key = store.getKey(ALIAS, null) as PrivateKey
        val chain = store.getCertificateChain(ALIAS).map { it as X509Certificate }.toTypedArray()
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(FixedKeyManager(key, chain)), null, SecureRandom())
        return context
    }

    private fun generate(computerName: String) {
        val now = System.currentTimeMillis()
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
            // The TLS stack signs a digest it made itself (NONEwithECDSA).
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setCertificateSubject(X500Principal("CN=${computerName.replace(Regex("[,+=\"\\\\<>;#]"), " ")}"))
            .setCertificateSerialNumber(BigInteger.valueOf(now))
            .setCertificateNotBefore(Date(now - DAY_MS))
            .setCertificateNotAfter(Date(now + VALID_YEARS * 365 * DAY_MS))
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).apply { initialize(spec) }.generateKeyPair()
    }

    /** Always the one key and certificate, for EC cipher suites (the only kind of key it has). */
    private class FixedKeyManager(private val key: PrivateKey, private val chain: Array<X509Certificate>) : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = aliasFor(keyType)?.let { arrayOf(it) }

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = aliasFor(keyType)

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? = aliasFor(keyType)

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? = chain.takeIf { alias == ALIAS }

        override fun getPrivateKey(alias: String?): PrivateKey? = key.takeIf { alias == ALIAS }

        private fun aliasFor(keyType: String?): String? = ALIAS.takeIf { keyType == KEY_TYPE_EC }

        private companion object {
            const val KEY_TYPE_EC = "EC"
        }
    }
}
