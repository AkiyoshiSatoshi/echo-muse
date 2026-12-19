package jp.nuits.echomuse.protocol

import android.net.http.X509TrustManagerExtensions
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

// emSign ECC Root CA - G3 and Comodo AAA Services root (certificate and SPKI).
private val distrusted = setOf(
    "86a1ecba089c4a8d3bbe2734c612ba341d813e043cf9e8a862cd5c57a36bbe6b",
    "8d417db2dd8bf5e3084d1e3f196d583849d81bdd4c00c70b9d39369e96b8c782",
    "d7a7a0fb5d7e2731d771e9484ebcdef71d5f0c3e0a2948782bc83ee0ea699ef4",
    "bd153ed7b0434f6886b17bce8bbe84ed340c7132d702a8f4fa318f756ecbd6f3",
)

internal fun checkMuseChain(chain: List<X509Certificate>) {
    val digest = MessageDigest.getInstance("SHA-256")
    for (cert in chain) {
        for (data in listOf(cert.encoded, cert.publicKey.encoded)) {
            if (digest.digest(data).joinToString("") { "%02x".format(it) } in distrusted) {
                throw CertificateException("Distrusted Muse CA")
            }
        }
    }
}

internal class MuseTrustManager(
    private val system: X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().single(),
) : X509TrustManager by system {
    private val platform = X509TrustManagerExtensions(system)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        checkServerTrusted(chain, authType, null)
    }

    // Android also invokes this overload by reflection. Inspect the built path including the local anchor.
    fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, host: String?): List<X509Certificate> =
        platform.checkServerTrusted(chain, authType, host).also(::checkMuseChain)
}
