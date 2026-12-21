package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.data.model.ClientIdentityProfiles
import io.github.mangi.eta.data.model.CustomHeader
import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClientIdentityHeadersTest {
    @Test
    fun profilesProduceExpectedHeadersAndCodexOriginatorIsOptIn() {
        val eta = ClientIdentityHeaders.resolve(ClientIdentityProfiles.ETA)
        assertEquals("Eta/Android", eta.single().value)

        val codex = ClientIdentityHeaders.resolve(ClientIdentityProfiles.CODEX)
        assertTrue(codex.first().value.startsWith("codex_cli_rs/0.179.0 (Android "))
        assertEquals("codex_cli_rs", codex.last().value)
        assertEquals(
            listOf("User-Agent"),
            ClientIdentityHeaders.resolve(
                ClientIdentityProfiles.CODEX,
                includeCodexOriginator = false,
            ).map { it.name },
        )
        assertEquals(
            "opencode/latest/2.6.6/cli",
            ClientIdentityHeaders.resolve(ClientIdentityProfiles.OPENCODE).single().value,
        )
    }

    @Test
    fun providerHeadersOverrideIdentityAndCustomValuesRejectInjection() {
        val headers = Headers.Builder().apply {
            ClientIdentityHeaders.mergeInto(
                builder = this,
                profile = ClientIdentityProfiles.CODEX,
                customHeaders = listOf(CustomHeader("User-Agent", "custom-provider/1")),
            )
        }.build()
        assertEquals("custom-provider/1", headers["User-Agent"])
        assertEquals("codex_cli_rs", headers["originator"])

        assertTrue(ClientIdentityHeaders.validationError("custom", "evil\r\nX-Test: 1", "") != null)
        assertTrue(ClientIdentityHeaders.validationError("custom", "x".repeat(513), "") != null)
        assertFalse(ClientIdentityHeaders.validationError("custom", "client/1", "mobile") != null)
        assertEquals(ClientIdentityProfiles.DEFAULT, ClientIdentityProfiles.normalize("unknown"))
    }
}
