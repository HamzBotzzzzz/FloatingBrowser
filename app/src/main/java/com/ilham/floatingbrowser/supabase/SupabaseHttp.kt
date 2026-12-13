package com.ilham.floatingbrowser.supabase

import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

internal class HttpReply(val code: Int, val body: String)

/** HTTP POST JSON minimal (HttpURLConnection). Panggil hanya dari thread latar. */
internal object SupabaseHttp {

    private const val MAX_BODY_CHARS = 64 * 1024

    fun postJson(url: String, bearer: String?, body: JSONObject): HttpReply {
        val conn = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw mapIo(e)
        }
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = SupabaseConfig.CONNECT_TIMEOUT_MS
            conn.readTimeout = SupabaseConfig.READ_TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("apikey", SupabaseConfig.PUBLISHABLE_KEY)
            if (bearer != null) conn.setRequestProperty("Authorization", "Bearer $bearer")

            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val buf = CharArray(4096)
                val sb = StringBuilder()
                while (sb.length < MAX_BODY_CHARS) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            } ?: ""
            return HttpReply(code, text)
        } catch (e: IOException) {
            throw mapIo(e)
        } finally {
            conn.disconnect()
        }
    }

    private fun mapIo(e: IOException): SupabaseException = when (e) {
        is SocketTimeoutException -> SupabaseException(FailureKind.TIMEOUT)
        is UnknownHostException, is ConnectException -> SupabaseException(FailureKind.NO_INTERNET)
        else -> SupabaseException(FailureKind.NO_INTERNET)
    }
}
