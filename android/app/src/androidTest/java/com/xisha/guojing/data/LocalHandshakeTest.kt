package com.xisha.guojing.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.platform.app.InstrumentationRegistry
import com.xisha.guojing.BuildConfig
import com.xisha.guojing.session.EncryptedDeviceAccessStore
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Local proof of possession after the offline import. No HTTP or remote connection. */
class LocalHandshakeTest {
    @Test
    fun paired_keystore_key_authenticates_to_a_loopback_peer() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("guojingFamilySmoke") == "handshake")
        assumeTrue(android.os.Build.MODEL.contains("sdk"))
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val access = runBlocking { checkNotNull(EncryptedDeviceAccessStore(app).load()) }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "guojing.family.${access.installationId}"
        val authority = parseCertificate(Base64.getDecoder().decode(BuildConfig.CLIENT_CA_DER))
        val leaf = clientCertificate(
            authority, checkNotNull(access.certificate), access.installationId, store.getCertificate(alias).publicKey,
        )
        val manager = InstallationKeyManager(store.getKey(alias, null) as PrivateKey, leaf)
        val temporary = "test-only-${UUID.randomUUID()}"
        val spec = KeyGenParameterSpec.Builder(
            temporary, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE).build()
        val keys = KeyPairGenerator.getInstance("EC", "AndroidKeyStore").run {
            initialize(spec)
            generateKeyPair()
        }
        try {
            val peer = store.getCertificate(temporary) as X509Certificate
            val server = context(PeerKey(keys.private, peer), authority)
            val client = context(manager, peer)
            val local = InetAddress.getLoopbackAddress()
            (server.serverSocketFactory.createServerSocket(0, 1, local) as SSLServerSocket).use { listener ->
                listener.needClientAuth = true
                listener.soTimeout = 5000
                runBlocking {
                    val presented = async(Dispatchers.IO) {
                        (listener.accept() as SSLSocket).use {
                            it.soTimeout = 5000
                            it.startHandshake()
                            it.session.peerCertificates.first()
                        }
                    }
                    (client.socketFactory.createSocket(local, listener.localPort) as SSLSocket).use {
                        it.soTimeout = 5000
                        it.startHandshake()
                        assertEquals(peer, it.session.peerCertificates.first())
                        assertEquals(leaf, it.session.localCertificates?.first())
                        assertEquals(leaf, presented.await())
                    }
                }
            }
        } finally {
            store.deleteEntry(temporary)
        }
    }

    private fun context(manager: X509ExtendedKeyManager, anchor: X509Certificate): SSLContext {
        val pins = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setCertificateEntry("only", anchor)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(pins) }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(manager), trust.trustManagers, null) }
    }

    private class PeerKey(val key: PrivateKey, val cert: X509Certificate) : X509ExtendedKeyManager() {
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
            "peer".takeIf { type == "EC" }
        override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
            chooseServerAlias(type, issuers, null)
        override fun getPrivateKey(alias: String?) = key.takeIf { alias == "peer" }
        override fun getCertificateChain(alias: String?) = arrayOf(cert).takeIf { alias == "peer" }
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = null
    }
}
