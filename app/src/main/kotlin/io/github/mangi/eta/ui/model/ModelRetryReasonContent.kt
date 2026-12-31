package io.github.mangi.eta.ui.model

/** Plain diagnostic text for the existing official retry row's collapsed reason. */
internal data class ModelRetryReasonContent(
    val metadata: String?,
    val rawResponse: String?,
) {
    fun canExpand(running: Boolean): Boolean =
        rawResponse != null || (!running && metadata != null)

    companion object {
        fun from(message: SystemNoticeMessageUi, metadata: String?): ModelRetryReasonContent {
            val diagnostic = SystemNoticeDiagnosticCodec.decode(
                message.detail, upstreamError = message.upstreamError,
            )
            val cleanMetadata = SystemNoticeDiagnosticCodec.decode(metadata).detail
            return ModelRetryReasonContent(
                metadata = cleanMetadata ?: diagnostic.detail.takeIf { message.retryInfo == null },
                rawResponse = diagnostic.upstreamError,
            )
        }
    }
}
