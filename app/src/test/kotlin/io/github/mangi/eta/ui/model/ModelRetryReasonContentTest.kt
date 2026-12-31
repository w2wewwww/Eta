package io.github.mangi.eta.ui.model

import org.junit.Assert.*
import org.junit.Test

class ModelRetryReasonContentTest {
    private fun notice(raw: String? = null, detail: String? = "retry summary", running: Boolean = false) =
        SystemNoticeMessageUi(
            id = "assistant-run-retry-1",
            code = SystemNoticeCode.ModelRetry,
            detail = detail,
            upstreamError = raw,
            running = running,
            retryInfo = ModelRetryInfoUi(1, 8, 2000, "HTTP_503"),
        )

    @Test fun originalResponseIsSeparateFromOfficialMetadata() {
        val raw = "{\n  \"error\": {\"message\": \"service unavailable\"}\n}"
        val reason = ModelRetryReasonContent.from(notice(raw), "Server error (HTTP_503) · 1/8 · 2 seconds")
        assertEquals("Server error (HTTP_503) · 1/8 · 2 seconds", reason.metadata)
        assertEquals(raw, reason.rawResponse)
        assertFalse(reason.metadata.orEmpty().contains("service unavailable"))
        assertTrue(reason.canExpand(running = false))
    }

    @Test fun rawResponseIsExpandableWhileRetryCountdownIsRunning() {
        val reason = ModelRetryReasonContent.from(notice(raw = "upstream body", running = true), "1/8")
        assertTrue(reason.canExpand(running = true))
        assertEquals("upstream body", reason.rawResponse)
    }

    @Test fun ordinaryRunningRetryKeepsOfficialNonExpandableBehavior() {
        val reason = ModelRetryReasonContent.from(notice(running = true), "1/8")
        assertNull(reason.rawResponse)
        assertFalse(reason.canExpand(running = true))
        assertTrue(reason.canExpand(running = false))
    }

    @Test fun legacyRealNewlineBodyAppearsOnlyInOriginalResponseSection() {
        val reason = ModelRetryReasonContent.from(notice(detail = "summary\n\n上游原始错误：\nlegacy response"), "HTTP_503")
        assertEquals("HTTP_503", reason.metadata)
        assertEquals("legacy response", reason.rawResponse)
    }

    @Test fun legacyEscapedNewlinesAndMissingRetryInfoAreSupported() {
        val legacy = notice(detail = "summary\\n\\n上游原始错误（HTTP 429）：\\nlegacy body").copy(retryInfo = null)
        val reason = ModelRetryReasonContent.from(legacy, legacy.detail)
        assertEquals("summary", reason.metadata)
        assertEquals("legacy body", reason.rawResponse)
    }

    @Test fun blankOrAbsentResponseDoesNotCreateAnEmptySection() {
        val blank = ModelRetryReasonContent.from(notice(raw = " \n "), "metadata")
        assertNull(blank.rawResponse)
        assertFalse(blank.canExpand(running = true))
        val empty = ModelRetryReasonContent.from(notice(detail = null).copy(retryInfo = null), null)
        assertNull(empty.metadata)
        assertNull(empty.rawResponse)
        assertFalse(empty.canExpand(running = false))
    }

    @Test fun recoveredRetryStillOffersItsRetainedOriginalResponse() {
        val recovered = notice(raw = "diagnostic", running = false).copy(
            retryInfo = ModelRetryInfoUi(2, 8, 4000, "HTTP_503", recovered = true),
        )
        val reason = ModelRetryReasonContent.from(recovered, "2 retries, recovered")
        assertTrue(reason.canExpand(running = false))
        assertEquals("diagnostic", reason.rawResponse)
    }

    @Test fun untrustedResponseIsPreservedAsPlainTextAndStaysBounded() {
        val response = "# external text\n<script>do not execute</script>\n\n" + "x".repeat(20000)
        val reason = ModelRetryReasonContent.from(notice(raw = response), "metadata")
        assertEquals(response.take(16384), reason.rawResponse)
        assertEquals(16384, reason.rawResponse!!.length)
        assertEquals("metadata", reason.metadata)
    }
}
