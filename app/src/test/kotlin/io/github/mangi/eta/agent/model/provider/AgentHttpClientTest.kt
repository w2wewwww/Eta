package io.github.mangi.eta.agent.model.provider

import java.io.IOException
import javax.net.ssl.SSLHandshakeException
import okhttp3.TlsVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentHttpClientTest {
    @Test
    fun modelTLSCompatibilityProfileKeepsOnlyTls12AndTls13() {
        val profile = AgentHttpClient.modelClient.connectionSpecs[0]

        assertTrue(profile.isTls)
        assertEquals(
            listOf(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2),
            profile.tlsVersions,
        )
        // OkHttp 用 null 表示使用当前 TLS socket 的全部已启用 cipher suites。
        assertNull(profile.cipherSuites)
    }

    @Test
    fun networkFailureAddsHostAndPreservesTlsCause() {
        val cause = SSLHandshakeException("SSLV3_ALERT_HANDSHAKE_FAILURE")
        val failure = AgentHttpClient.networkFailure(
            "https://anyrouter.top/v1/chat/completions",
            cause,
        )

        assertTrue(failure is IOException)
        assertTrue(failure.message.orEmpty().contains("anyrouter.top"))
        assertTrue(failure.message.orEmpty().contains("HTTPS/TLS"))
        assertTrue(failure.message.orEmpty().contains("SSLV3_ALERT_HANDSHAKE_FAILURE"))
        assertEquals(cause, failure.cause)
    }
}
