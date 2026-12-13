package com.ilham.floatingbrowser

import android.os.Handler

/**
 * Stage 17.5A: adapter Android untuk [AutomaticAnswerEngine]. Hanya penerjemah; tidak ada logika Automatic Answer.
 */

/** Stage 12 untuk engine: membungkus [AiResponseProvider] (tidak diubah). Dibuat dan dimiliki engine, bukan Pointer. */
class AiResponseSyncAdapter(
    handler: Handler,
    evaluate: (script: String, callback: (String?) -> Unit) -> Unit,
    listener: AiSyncListener,
    /** Stage 17.7: konfigurasi khusus jawaban singkat Automatic Answer (Pointer tidak memakai Stage 12). */
    config: AiResponseConfig = AutoAnswerPrompt.RESPONSE_CONFIG
) : AiSyncPort {
    private val provider = AiResponseProvider(handler, evaluate, object : AiResponseProvider.Listener {
        override fun onStatus(questionId: String, status: AiProcessStatus) = listener.onStatus(questionId, status)
        override fun onResult(result: AiResponseResult) = listener.onResult(result)
    }, config)

    override val isActive: Boolean get() = provider.isActive
    override fun begin(payload: QuestionPayload, prompt: String) = provider.begin(payload, prompt)
    override fun onSent() = provider.onSent()
    override fun cancel() = provider.cancel()
    override fun onNavigationError(message: String) = provider.onNavigationError(message)
    override fun release() = provider.release()
}

/**
 * Adapter hasil Stage 11 -> [AutoExtractionResult]. Teks diteruskan APA ADANYA (tidak dimodifikasi) dan hasil yang
 * dipakai Pointer Hybrid tidak disentuh; kebutuhan format Automatic Answer ditangani di sisi engine (parser Stage 13).
 */
object HybridExtractionAdapter {
    fun success(text: String): AutoExtractionResult = AutoExtractionResult.Success(text)

    fun failure(reason: HybridExtractionController.Failure): AutoExtractionResult = AutoExtractionResult.Failure(
        when (reason) {
            HybridExtractionController.Failure.NOTHING_READABLE -> AutoExtractFailure.NOTHING_READABLE
            HybridExtractionController.Failure.NOTHING_READABLE_A11Y_OFF,
            HybridExtractionController.Failure.A11Y_NOT_CONNECTED -> AutoExtractFailure.A11Y_UNAVAILABLE
            HybridExtractionController.Failure.A11Y_TIMEOUT -> AutoExtractFailure.A11Y_TIMEOUT
        }
    )
}
