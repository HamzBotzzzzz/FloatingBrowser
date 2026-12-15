package com.ilham.floatingbrowser

import android.content.Context
import android.view.ContextThemeWrapper
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.os.Handler
import android.os.Looper

/**
 * Task 3: AI Mode client terpisah untuk jalur Screen Pinning.
 * Instance ini tidak dipasang ke BrowserWindow/WindowManager dan tidak membaca atau mengubah
 * URL, visibility, lifecycle, maupun navigasi milik BrowserWindow.
 */
internal class BackgroundAiProcessor(
    context: Context,
    private val handler: Handler,
    private val listener: Listener
) {
    interface Listener {
        fun onAnswer(key: String)
        fun onFailure(reason: String)
    }

    private val appContext: Context = ContextThemeWrapper(context, android.R.style.Theme_Material_Light_NoActionBar)
    private var webView: WebView? = null
    private var provider: AiResponseProvider? = null
    private var activeQuestion: ParsedQuestion? = null
    private var released = false

    fun start(extractedText: String): Boolean {
        if (released || extractedText.isBlank()) {
            listener.onFailure("Teks soal kosong")
            return false
        }
        cancelCurrent()

        val parsed = QuestionParser.parse(extractedText)
        if (!parsed.isValid || parsed.questionText.isBlank() || parsed.options.size < AutoAnswerPrompt.MIN_OPTIONS) {
            listener.onFailure("Soal atau opsi tidak terbaca")
            return false
        }
        val built = AutoAnswerPrompt.build(parsed)
        if (!built.isOk) {
            listener.onFailure("Format soal tidak valid")
            return false
        }
        if (!hasInternet()) {
            listener.onFailure("Tidak ada koneksi internet")
            return false
        }

        return try {
            activeQuestion = parsed
            val view = WebView(appContext)
            webView = view
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                safeBrowsingEnabled = true
                userAgentString = userAgentString.replace("; wv", "")
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().flush()

            val responseProvider = AiResponseProvider(
                handler = handler,
                evaluate = { script, callback ->
                    val current = webView
                    if (current == null || released) callback(null)
                    else current.evaluateJavascript(script, callback)
                },
                listener = object : AiResponseProvider.Listener {
                    override fun onStatus(questionId: String, status: AiProcessStatus) {
                        Log.d(TAG, "Background AI status=$status id=$questionId")
                    }

                    override fun onResult(result: AiResponseResult) {
                        val question = activeQuestion
                        if (question == null || result.questionId != question.questionId) return
                        if (!result.isSuccess) {
                            finishFailure("AI tidak memberikan respons (${result.failure ?: result.status})")
                            return
                        }
                        val answer = AutoAnswerResponseParser.parse(question, result.responseText)
                        if (!answer.isAnswer || answer.key.isNullOrBlank()) {
                            finishFailure(
                                when (answer.status) {
                                    AutoAnswerParseStatus.AMBIGUOUS -> "Jawaban AI ambigu"
                                    AutoAnswerParseStatus.CANNOT_DETERMINE -> "AI tidak dapat menentukan jawaban"
                                    else -> "Jawaban AI tidak valid"
                                }
                            )
                            return
                        }
                        finishSuccess(answer.key)
                    }
                },
                config = AutoAnswerPrompt.RESPONSE_CONFIG
            )
            provider = responseProvider

            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val scheme = request?.url?.scheme?.lowercase()
                    return scheme != "https" && scheme != "http"
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        provider?.onNavigationError(error?.description?.toString().orEmpty())
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: android.webkit.SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    handler?.cancel()
                    provider?.onNavigationError("SSL error")
                }
            }
            view.webChromeClient = WebChromeClient()

            val url = AI_MODE_URL + Uri.encode(built.prompt)
            responseProvider.begin(QuestionPayload.fromParsed(parsed), built.prompt)
            view.loadUrl(url)
            responseProvider.onSent()
            true
        } catch (error: RuntimeException) {
            Log.e(TAG, "Background AI startup failed", error)
            finishFailure("Gagal memulai AI background")
            false
        }
    }

    fun cancel() {
        cancelCurrent()
    }

    fun release() {
        if (released) return
        released = true
        cancelCurrent()
    }

    private fun cancelCurrent() {
        provider?.release()
        provider = null
        activeQuestion = null
        val old = webView
        webView = null
        if (old != null) {
            try {
                old.stopLoading()
                old.webChromeClient = WebChromeClient()
                old.webViewClient = WebViewClient()
                old.loadUrl("about:blank")
                old.destroy()
            } catch (error: RuntimeException) {
                Log.w(TAG, "Background WebView cleanup failed", error)
            }
        }
    }

    private fun finishSuccess(key: String) {
        cancelCurrent()
        listener.onAnswer(key)
    }

    private fun finishFailure(reason: String) {
        cancelCurrent()
        listener.onFailure(reason)
    }

    private fun hasInternet(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private companion object {
        const val TAG = "BackgroundAi"
        const val AI_MODE_URL = "https://www.google.com/search?udm=50&q="
    }
}
