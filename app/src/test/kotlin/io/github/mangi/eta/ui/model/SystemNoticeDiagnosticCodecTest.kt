package io.github.mangi.eta.ui.model

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SystemNoticeDiagnosticCodecTest {
    @Test fun modernDiagnosticsStaySeparateFromVisibleSummary() {
        val payload = SystemNoticeDiagnosticCodec.encode(null, "{\"error\":\"secret upstream response\"}")
        val decoded = SystemNoticeDiagnosticCodec.decode("模型请求失败", payload)
        assertEquals("模型请求失败", decoded.detail)
        assertEquals("{\"error\":\"secret upstream response\"}", decoded.upstreamError)
        assertFalse(decoded.detail.orEmpty().contains("secret"))
    }

    @Test fun legacyRealNewlinesAreSplitWithoutDestroyingTheRawResponse() {
        val raw = "{\n  \"error\": \"temporary failure\"\n}"
        val decoded = SystemNoticeDiagnosticCodec.decode("失败摘要\n\n上游原始错误：\n$raw")
        assertEquals("失败摘要", decoded.detail)
        assertEquals(raw, decoded.upstreamError)
    }

    @Test fun legacyEscapedNewlinesAndHttpStatusAreRecognized() {
        val decoded = SystemNoticeDiagnosticCodec.decode("失败摘要\\n\\n上游原始错误（HTTP 429）：\\n{\"error\":\"rate limit\"}")
        assertEquals("失败摘要", decoded.detail)
        assertEquals("{\"error\":\"rate limit\"}", decoded.upstreamError)
    }

    @Test fun explicitRawResponseWinsWithoutDuplicatingTheLegacyDetail() {
        val decoded = SystemNoticeDiagnosticCodec.decode("失败摘要\n\n上游原始错误：\nold", upstreamError = "latest")
        assertEquals("失败摘要", decoded.detail)
        assertEquals("latest", decoded.upstreamError)
    }

    @Test fun officialRetryMetadataIsPreservedWhenDiagnosticsAreAdded() {
        val original = """{"schema":"eta_model_retry_v1","attempt":2,"max_attempts":8,"delay_ms":4000,"recovered":true}"""
        val encoded = SystemNoticeDiagnosticCodec.encode(original, "upstream")!!
        val json = JSONObject(encoded)
        assertEquals("eta_model_retry_v1", json.getString("schema"))
        assertEquals(2, json.getInt("attempt"))
        assertEquals(8, json.getInt("max_attempts"))
        assertEquals(4000, json.getInt("delay_ms"))
        assertTrue(json.getBoolean("recovered"))
        assertEquals("upstream", SystemNoticeDiagnosticCodec.decode("summary", encoded).upstreamError)
    }

    @Test fun malformedOrMissingMetadataDoesNotPolluteTheSummary() {
        assertEquals(SystemNoticeDiagnosticCodec.Details("summary", null), SystemNoticeDiagnosticCodec.decode("summary", "{broken"))
        assertEquals(SystemNoticeDiagnosticCodec.Details(null, null), SystemNoticeDiagnosticCodec.decode(null))
        assertEquals("{broken", SystemNoticeDiagnosticCodec.encode("{broken", null))
        assertEquals("ordinary 上游原始错误 label", SystemNoticeDiagnosticCodec.decode("ordinary 上游原始错误 label").detail)
    }

    @Test fun diagnosticBodiesRemainBounded() {
        val raw = "x".repeat(50_000)
        assertEquals(16_384, SystemNoticeDiagnosticCodec.decode("summary", upstreamError = raw).upstreamError!!.length)
        val encoded = SystemNoticeDiagnosticCodec.encode(null, raw)!!
        assertEquals(16_384, SystemNoticeDiagnosticCodec.decode("summary", encoded).upstreamError!!.length)
    }
}
