package io.github.mangi.eta.agent.model.provider

import java.io.IOException
import java.net.URI
import javax.net.ssl.SSLException
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.TlsVersion
import java.util.concurrent.TimeUnit

/**
 * 模块全局 OkHttp 客户端。
 *
 * 模型流与普通 HTTP 请求共享连接池，但独立设置读取等待与重试策略。
 */
internal object AgentHttpClient {

    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val READ_TIMEOUT_MS = 60_000L
    private const val WRITE_TIMEOUT_MS = 30_000L

    const val MODEL_READ_TIMEOUT_MS = 300_000L

    private val MODEL_TLS_COMPAT = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        .allEnabledCipherSuites()
        .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
        .build()
    // Keep the stock modern handshake first and use the wider cipher-suite list only
    // when a gateway rejects Android's default ClientHello.
    private val MODEL_CONNECTION_SPECS = listOf(
        ConnectionSpec.MODERN_TLS,
        MODEL_TLS_COMPAT,
        ConnectionSpec.CLEARTEXT,
    )

    fun networkFailure(url: String, throwable: IOException): IOException {
        val host = runCatching { URI(url).host }.getOrNull().orEmpty().ifBlank { url }
        val sslCause = generateSequence(throwable as Throwable?) { it.cause }
            .filterIsInstance<SSLException>()
            .firstOrNull()
        val category = if (sslCause != null) "HTTPS/TLS 握手或连接失败" else "网络请求失败"
        val detail = (sslCause ?: throwable).message?.trim()?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()
        return IOException("$category（$host）$detail", throwable)
    }

    val modelClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectionSpecs(MODEL_CONNECTION_SPECS)
            .readTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            // OkHttp recovery handles stale pooled connections and alternate routes;
            // AgentModelRetry still owns incomplete model attempt retries.
            .retryOnConnectionFailure(true)
            .build()
    }

    private val compactionClient: OkHttpClient by lazy {
        modelClient.newBuilder()
            .callTimeout(MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    fun modelClient(purpose: ProviderRequestPurpose): OkHttpClient =
        if (purpose == ProviderRequestPurpose.COMPACTION) compactionClient else modelClient

    fun vertexClient(client: OkHttpClient): OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .build()

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }
}
