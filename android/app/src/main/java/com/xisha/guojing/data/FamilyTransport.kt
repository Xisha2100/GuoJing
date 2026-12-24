package com.xisha.guojing.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.xisha.guojing.model.DeviceAccess
import com.xisha.guojing.session.DevicePairing
import com.xisha.guojing.session.PairingInfo
import com.xisha.guojing.session.PairingRequest
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.sse.EventSource
import okhttp3.sse.EventSources

internal data class FamilyConnection(val client: OkHttpClient, val events: EventSource.Factory)

internal class FamilyTransport(caDer: String) : DevicePairing {
    private val authority by lazy { parseCertificate(Base64.getDecoder().decode(caDer)) }
    private var connection: FamilyConnection? = null
    private var connectedCertificate: X509Certificate? = null

    override suspend fun request(access: DeviceAccess): PairingRequest = withContext(Dispatchers.IO) {
        val keys = keys(access.installationId, create = access.certificate == null && access.deviceId == null)
        val info = PairingInfo(access.installationId, publicKeyFingerprint(keys.public))
        PairingRequest(info, pairingCsr(access.installationId, keys))
    }

    override suspend fun check(access: DeviceAccess): PairingInfo = withContext(Dispatchers.IO) {
        val keys = keys(access.installationId)
        val leaf = verifiedLeaf(access, keys)
        val expiration = leaf.notAfter.toInstant()
        PairingInfo(
            access.installationId, publicKeyFingerprint(keys.public), expiration.toString(),
            expiration.isBefore(Instant.now().plus(Duration.ofDays(14))),
        )
    }

    suspend fun connect(access: DeviceAccess): FamilyConnection = withContext(Dispatchers.IO) {
        val keys: KeyPair
        val cert: X509Certificate
        try {
            keys = keys(access.installationId)
            cert = verifiedLeaf(access, keys)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            discardConnections()
            throw AgentHttpException(403, "installation_denied")
        }
        synchronized(this@FamilyTransport) {
            if (cert != connectedCertificate) {
                discardConnections()
                val client = pairedClient(keys.private, cert)
                connection = FamilyConnection(client, EventSources.createFactory(client))
                connectedCertificate = cert
            }
            requireNotNull(connection)
        }
    }

    @Synchronized
    override fun discardConnections() {
        connection?.client?.apply {
            dispatcher.cancelAll()
            connectionPool.evictAll()
        }
        connection = null
        connectedCertificate = null
    }

    private fun verifiedLeaf(access: DeviceAccess, keys: KeyPair) =
        clientCertificate(authority, requireNotNull(access.certificate), access.installationId, keys.public)

    private fun keys(id: UUID, create: Boolean = false): KeyPair {
        val alias = "guojing.family.$id"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias(alias)) {
            val key = store.getKey(alias, null) as PrivateKey
            return KeyPair(store.getCertificate(alias).publicKey, key)
        }
        check(create)
        val spec = KeyGenParameterSpec.Builder(
            alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // Conscrypt may pass the prehashed TLS signature input to the Keystore.
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
            .build()
        return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
            initialize(spec)
            generateKeyPair()
        }
    }
}

internal fun pairedClient(key: PrivateKey, leaf: X509Certificate): OkHttpClient {
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run {
        init(null as KeyStore?)
        trustManagers.filterIsInstance<X509TrustManager>().single()
    }
    val context = SSLContext.getInstance("TLS").apply {
        init(arrayOf(InstallationKeyManager(key, leaf)), arrayOf(trust), null)
    }
    return OkHttpClient.Builder()
        .sslSocketFactory(context.socketFactory, trust)
        .connectTimeout(Duration.ofSeconds(10))
        .readTimeout(Duration.ofSeconds(100))
        .callTimeout(Duration.ofSeconds(100))
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            // A TLS endpoint that never asked for this phone's certificate must not receive data.
            if (chain.connection()?.handshake()?.localCertificates?.firstOrNull() != leaf) {
                throw SSLException("Client certificate was not negotiated")
            }
            chain.proceed(chain.request())
        }
        .build()
}

internal class InstallationKeyManager(
    private val key: PrivateKey,
    private val leaf: X509Certificate,
) : X509ExtendedKeyManager() {
    private val alias = "family"

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
        if (keyType == "EC" && (issuers.isNullOrEmpty() || leaf.issuerX500Principal in issuers)) {
            arrayOf(alias)
        } else null

    override fun chooseClientAlias(
        keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?,
    ): String? = keyType?.firstNotNullOfOrNull { getClientAliases(it, issuers)?.first() }

    override fun chooseEngineClientAlias(
        keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?,
    ): String? = chooseClientAlias(keyType, issuers, null)

    override fun getPrivateKey(alias: String?) = key.takeIf { alias == this.alias }

    override fun getCertificateChain(alias: String?) = arrayOf(leaf).takeIf { alias == this.alias }

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = null

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null
}
