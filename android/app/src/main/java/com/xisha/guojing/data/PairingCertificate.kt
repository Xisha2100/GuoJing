package com.xisha.guojing.data

import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.UUID
import javax.security.auth.x500.X500Principal

internal const val MAX_PEM_BYTES = 16_384

internal fun publicKeyFingerprint(key: PublicKey): String =
    MessageDigest.getInstance("SHA-256").digest(key.encoded)
        .joinToString("") { "%02x".format(it) }

/** PKCS#10, fixed shape: version 0, one CN, SPKI supplied by the Keystore and no attributes. */
internal fun pairingCsr(id: UUID, keys: KeyPair): String {
    val subject = X500Principal("CN=$id").encoded
    val info = der(0x30, byteArrayOf(2, 1, 0) + subject + keys.public.encoded + byteArrayOf(0xa0.toByte(), 0))
    val signature = Signature.getInstance("SHA256withECDSA").run {
        initSign(keys.private)
        update(info)
        sign()
    }
    // id-ecdsa-with-SHA256 (1.2.840.10045.4.3.2), absent parameters.
    val algorithm = byteArrayOf(0x30, 10, 6, 8, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 4, 3, 2)
    val request = der(0x30, info + algorithm + der(3, byteArrayOf(0) + signature))
    val body = Base64.getEncoder().encodeToString(request).chunked(64).joinToString("\n")
    return "-----BEGIN CERTIFICATE REQUEST-----\n$body\n-----END CERTIFICATE REQUEST-----\n"
}

private fun der(tag: Int, value: ByteArray): ByteArray {
    val size = value.size
    require(size < 65536)
    val length = when {
        size < 128 -> byteArrayOf(size.toByte())
        size < 256 -> byteArrayOf(0x81.toByte(), size.toByte())
        else -> byteArrayOf(0x82.toByte(), (size ushr 8).toByte(), size.toByte())
    }
    return byteArrayOf(tag.toByte()) + length + value
}

private val singleLeaf = Regex(
    """-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\r\n]+)-----END CERTIFICATE-----""",
)

internal fun parseCertificate(der: ByteArray): X509Certificate {
    val cert = CertificateFactory.getInstance("X.509")
        .generateCertificate(der.inputStream()) as X509Certificate
    require(der.contentEquals(cert.encoded))
    return cert
}

internal fun clientCertificate(
    authority: X509Certificate,
    pem: String,
    id: UUID,
    key: PublicKey,
): X509Certificate {
    require(pem.length <= MAX_PEM_BYTES)
    val body = requireNotNull(singleLeaf.matchEntire(pem.trim())).groupValues[1]
    val cert = parseCertificate(Base64.getDecoder().decode(body.filterNot { it == '\n' || it == '\r' }))
    authority.checkValidity()
    cert.checkValidity()
    require(authority.basicConstraints >= 0 && cert.basicConstraints == -1)
    require(cert.issuerX500Principal == authority.subjectX500Principal)
    require(cert.subjectX500Principal.name == "CN=$id")
    require(cert.publicKey.encoded.contentEquals(key.encoded))
    require(cert.extendedKeyUsage == listOf("1.3.6.1.5.5.7.3.2"))
    val usage = requireNotNull(cert.keyUsage)
    require(usage[0] && !usage[5])
    require(cert.serialNumber.signum() > 0)
    val path = CertificateFactory.getInstance("X.509").generateCertPath(listOf(cert))
    val parameters = PKIXParameters(setOf(TrustAnchor(authority, null))).apply {
        // Offline import, revocation is enforced by the server's serial allowlist.
        isRevocationEnabled = false
    }
    CertPathValidator.getInstance("PKIX").validate(path, parameters)
    return cert
}
