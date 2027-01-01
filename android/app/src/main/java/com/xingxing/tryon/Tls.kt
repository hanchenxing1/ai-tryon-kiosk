package com.xingxing.tryon

import android.content.Context
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Android 4.4 等老系统的根证书库较旧，部分新证书链可能校验失败。
 * 系统信任库校验失败时，再尝试使用 assets/cloud-ca.pem 中的证书（如有）作为附加信任锚。
 */
object Tls {
    @Volatile
    private var factory: SSLSocketFactory? = null

    fun init(context: Context) {
        if (factory != null) return
        synchronized(this) {
            if (factory != null) return
            try {
                val app = context.applicationContext
                val cf = CertificateFactory.getInstance("X.509")
                val customKs = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
                app.assets.open("cloud-ca.pem").use { input ->
                    val bytes = input.readBytes()
                    val bin = ByteArrayInputStream(bytes)
                    var index = 0
                    while (bin.available() > 0) {
                        val cert = cf.generateCertificate(bin) as? X509Certificate ?: break
                        customKs.setCertificateEntry("cloud-ca-$index", cert)
                        index++
                    }
                }
                val customTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                customTmf.init(customKs)
                val custom = firstX509(customTmf.trustManagers)

                val systemTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                systemTmf.init(null as KeyStore?)
                val system = firstX509(systemTmf.trustManagers)

                val sslContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf<TrustManager>(CompositeTrustManager(system, custom)), null)
                factory = sslContext.socketFactory
            } catch (_: Throwable) {
                factory = null
            }
        }
    }

    fun apply(conn: HttpURLConnection) {
        val f = factory ?: return
        if (conn is HttpsURLConnection) conn.sslSocketFactory = f
    }

    private fun firstX509(managers: Array<TrustManager>?): X509TrustManager? {
        if (managers != null) {
            for (tm in managers) if (tm is X509TrustManager) return tm
        }
        return null
    }

    private class CompositeTrustManager(
        private val system: X509TrustManager?,
        private val custom: X509TrustManager?
    ) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            system?.checkClientTrusted(chain, authType)
                ?: custom?.checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            var first: java.security.cert.CertificateException? = null
            if (system != null) {
                try {
                    system.checkServerTrusted(chain, authType)
                    return
                } catch (e: java.security.cert.CertificateException) {
                    first = e
                }
            }
            if (custom != null) {
                try {
                    custom.checkServerTrusted(chain, authType)
                    return
                } catch (e: java.security.cert.CertificateException) {
                    if (first == null) first = e else throw e
                }
            }
            if (first != null) throw first
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> {
            val all = ArrayList<X509Certificate>()
            system?.acceptedIssuers?.let { all.addAll(it) }
            custom?.acceptedIssuers?.let { all.addAll(it) }
            return all.toTypedArray()
        }
    }
}
