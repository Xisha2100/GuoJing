package com.xisha.guojing.data

import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import javax.security.auth.x500.X500Principal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PairingCertificateTest {
    @get:Rule val temporary = TemporaryFolder()

    private val password = UUID.randomUUID().toString()
    private val id = UUID.randomUUID()
    private val generator = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }
    private val keys = generator.generateKeyPair()

    // The JDK issuer is independent of our PKCS#10 encoder. No real certificates, network
    // connections or private key fixtures are needed.
    private fun keytool(vararg options: String) {
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            *options, "-storetype", "PKCS12", "-storepass:env", "TEST_CA_PASSWORD",
            "-keystore", "issuer.p12", "-alias", "issuer",
        ).directory(temporary.root).redirectErrorStream(true).apply {
            environment()["TEST_CA_PASSWORD"] = password
        }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
    }

    private fun issuer(): X509Certificate {
        keytool(
            "-genkeypair", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=Test CA",
            "-ext", "BC:critical=ca:true,pathlen:0", "-ext", "KU:critical=keyCertSign",
        )
        val store = KeyStore.getInstance("PKCS12")
        File(temporary.root, "issuer.p12").inputStream().use { store.load(it, password.toCharArray()) }
        return store.getCertificate("issuer") as X509Certificate
    }

    private fun sign(usage: String, vararg options: String): String {
        File(temporary.root, "phone.csr").writeText(pairingCsr(id, keys))
        keytool(
            "-gencert", "-rfc", "-infile", "phone.csr", "-outfile", "phone.pem",
            "-ext", "BC:critical=ca:false", "-ext", "KU:critical=digitalSignature",
            "-ext", "EKU:critical=$usage", *options,
        )
        return File(temporary.root, "phone.pem").readText()
    }

    @Test
    fun independently_signed_csr_binds_the_key_installation_and_issuer() {
        val ca = issuer()
        val pem = sign("clientAuth")
        val leaf = clientCertificate(ca, pem, id, keys.public)
        assertEquals("CN=$id", leaf.subjectX500Principal.name)
        assertEquals(64, publicKeyFingerprint(keys.public).length)
        assertTrue(runCatching { clientCertificate(ca, pem, UUID.randomUUID(), keys.public) }.isFailure)
        assertTrue(runCatching { clientCertificate(ca, pem, id, generator.generateKeyPair().public) }.isFailure)
        assertTrue(runCatching { clientCertificate(ca, pem + pem, id, keys.public) }.isFailure)
        assertTrue(runCatching { clientCertificate(leaf, pem, id, keys.public) }.isFailure)
        val manager = InstallationKeyManager(keys.private, leaf)
        val alias = manager.chooseClientAlias(arrayOf("EC"), arrayOf(ca.subjectX500Principal), null)
        assertEquals(keys.private, manager.getPrivateKey(alias))
        assertEquals(leaf, manager.getCertificateChain(alias)?.single())
        assertNull(manager.chooseClientAlias(arrayOf("RSA"), null, null))
        assertNull(manager.chooseClientAlias(arrayOf("EC"), arrayOf(X500Principal("CN=Wrong")), null))
        assertNull(manager.getPrivateKey("other"))
        val http = pairedClient(keys.private, leaf)
        assertFalse(http.followRedirects)
        assertFalse(http.followSslRedirects)
        assertFalse(http.retryOnConnectionFailure)
    }

    @Test
    fun server_only_and_expired_leaves_are_rejected() {
        val ca = issuer()
        val wrong = sign("serverAuth")
        val expired = sign("clientAuth", "-startdate", "-10d", "-validity", "1")
        for (pem in listOf(wrong, expired, "not a certificate")) {
            assertTrue(runCatching { clientCertificate(ca, pem, id, keys.public) }.isFailure)
        }
    }
}
