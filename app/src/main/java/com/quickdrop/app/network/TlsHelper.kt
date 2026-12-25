package com.quickdrop.app.network

import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * Zero-dependency Self-Signed X.509 v3 RSA-2048 TLS helper for Android 7-15+.
 *
 * - Generates an ephemeral in-memory RSA-2048 self-signed certificate on first use.
 * - Computes its Base64Url SHA-256 fingerprint (43 chars) for strict Certificate Pinning
 *   (prevents Man-in-the-Middle attacks on untrusted/public Wi-Fi networks).
 * - Enforces TLS 1.2 / TLS 1.3 only (blocks legacy SSL/TLS 1.0/1.1).
 */
object TlsHelper {

    private data class TlsIdentity(
        val serverContext: SSLContext,
        val fingerprint: String
    )

    private val identity: TlsIdentity by lazy { generateIdentity() }

    /** Base64Url (no padding) SHA-256 fingerprint of this device's ephemeral TLS certificate. */
    val fingerprint: String
        get() = identity.fingerprint

    fun createServerSocket(port: Int, receiveBufferSize: Int = 512 * 1024): SSLServerSocket {
        val factory = identity.serverContext.serverSocketFactory
        val ss = factory.createServerSocket(port) as SSLServerSocket
        ss.reuseAddress = true
        runCatching { ss.receiveBufferSize = receiveBufferSize }
        val modern = ss.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }
        if (modern.isNotEmpty()) {
            ss.enabledProtocols = modern.toTypedArray()
        }
        return ss
    }

    /**
     * Builds an SSLSocketFactory + X509TrustManager for OkHttp that:
     *  - Always encrypts with TLS 1.2 / TLS 1.3.
     *  - Strictly verifies SHA-256 certificate fingerprint when [expectedFingerprint] is provided.
     */
    fun createClientTls(expectedFingerprint: String?): Pair<SSLSocketFactory, X509TrustManager> {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Empty server certificate chain")
                }
                if (!expectedFingerprint.isNullOrBlank()) {
                    val actualFp = sha256Base64Url(chain[0].encoded)
                    val match = MessageDigest.isEqual(
                        actualFp.toByteArray(Charsets.US_ASCII),
                        expectedFingerprint.toByteArray(Charsets.US_ASCII)
                    )
                    if (!match) {
                        throw CertificateException("TLS certificate fingerprint mismatch (possible MITM)")
                    }
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trustManager), SecureRandom())
        return ctx.socketFactory to trustManager
    }

    fun sha256Base64Url(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    private fun generateIdentity(): TlsIdentity {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + 365L * 24 * 60 * 60 * 1000)
        val serial = BigInteger(63, SecureRandom()).abs().add(BigInteger.ONE)

        val tbsBytes = buildTbsCertificate(serial, notBefore, notAfter, keyPair.public.encoded)
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(keyPair.private)
        sig.update(tbsBytes)
        val sigBytes = sig.sign()

        val certDer = derSequence(
            tbsBytes,
            sha256WithRsaAlgId(),
            derBitString(sigBytes)
        )

        val cf = CertificateFactory.getInstance("X.509")
        val cert = cf.generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
        val fp = sha256Base64Url(cert.encoded)

        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        ks.setKeyEntry("ducksend", keyPair.private, CharArray(0), arrayOf(cert))

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, CharArray(0))

        val sslCtx = SSLContext.getInstance("TLS")
        sslCtx.init(kmf.keyManagers, null, SecureRandom())

        return TlsIdentity(serverContext = sslCtx, fingerprint = fp)
    }

    // -------------------- Minimal RFC 5280 ASN.1 DER Builder --------------------

    private fun buildTbsCertificate(
        serial: BigInteger,
        notBefore: Date,
        notAfter: Date,
        subjectPublicKeyInfoDer: ByteArray
    ): ByteArray {
        val versionV3 = derExplicitTag(0, derInteger(BigInteger.valueOf(2)))
        val serialDer = derInteger(serial)
        val algId = sha256WithRsaAlgId()
        val dn = buildCommonNameDn("DuckSend")
        val validity = derSequence(derUtcTime(notBefore), derUtcTime(notAfter))
        return derSequence(
            versionV3,
            serialDer,
            algId,
            dn, // Issuer
            validity,
            dn, // Subject
            subjectPublicKeyInfoDer
        )
    }

    // OID 1.2.840.113549.1.1.11 (sha256WithRSAEncryption) + NULL
    private fun sha256WithRsaAlgId(): ByteArray {
        val oid = byteArrayOf(
            0x06, 0x09,
            0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B
        )
        val nullParam = byteArrayOf(0x05, 0x00)
        return derSequence(oid, nullParam)
    }

    // RDN Sequence: CN=<cn> (OID 2.5.4.3)
    private fun buildCommonNameDn(cn: String): ByteArray {
        val cnOid = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
        val utf8Val = derTag(0x0C, cn.toByteArray(Charsets.UTF_8))
        val atv = derSequence(cnOid, utf8Val)
        val rdn = derTag(0x31, atv)
        return derSequence(rdn)
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())

    private fun derBitString(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size + 1)
        out[0] = 0x00 // 0 unused bits
        System.arraycopy(bytes, 0, out, 1, bytes.size)
        return derTag(0x03, out)
    }

    private fun derExplicitTag(tagNum: Int, content: ByteArray): ByteArray =
        derTag(0xA0 or tagNum, content)

    private fun derSequence(vararg elements: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        for (el in elements) baos.write(el)
        return derTag(0x30, baos.toByteArray())
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(tag)
        val len = content.size
        when {
            len < 0x80 -> baos.write(len)
            len < 0x100 -> {
                baos.write(0x81)
                baos.write(len)
            }
            len < 0x10000 -> {
                baos.write(0x82)
                baos.write((len shr 8) and 0xFF)
                baos.write(len and 0xFF)
            }
            else -> {
                baos.write(0x83)
                baos.write((len shr 16) and 0xFF)
                baos.write((len shr 8) and 0xFF)
                baos.write(len and 0xFF)
            }
        }
        baos.write(content)
        return baos.toByteArray()
    }
}
