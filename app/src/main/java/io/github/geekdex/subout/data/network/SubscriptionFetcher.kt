package io.github.geekdex.subout.data.network

import android.util.Log
import io.github.geekdex.subout.domain.model.ProxyNode
import io.github.geekdex.subout.domain.parser.ProxyParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class SubscriptionFetcher {

    companion object {
        private const val TAG = "SubscriptionFetcher"
        private const val UA_SING_BOX = "sing-box/1.10.0 subout-android/1.0.0"
        private const val UA_V2RAY = "v2rayN/6.23"
        private const val UA_CLASH = "ClashMeta/1.18.0"

        private val USER_AGENTS = listOf(
            UA_SING_BOX,
            UA_V2RAY,
            UA_CLASH
        )
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    suspend fun fetch(urlOrContent: String): Result<Pair<List<ProxyNode>, List<String>>> =
        withContext(Dispatchers.IO) {
            try {
                val trimmed = urlOrContent.trim()
                if (trimmed.isBlank()) {
                    return@withContext Result.failure(Exception("订阅内容为空"))
                }

                if (trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true)
                ) {
                    fetchFromUrl(trimmed)
                } else {
                    // Plain text / Base64 / URI / JSON content directly
                    val (nodes, skipped) = ProxyParser.parseSubscription(trimmed)
                    if (nodes.isEmpty()) {
                        Result.failure(Exception("未能解析出有效节点 (跳过公告节点数: ${skipped.size})"))
                    } else {
                        Result.success(Pair(nodes, skipped))
                    }
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun fetchFromUrl(url: String): Result<Pair<List<ProxyNode>, List<String>>> {
        var lastError: Throwable? = null
        var anyHttpSuccess = false
        var lastSkippedCount = 0

        for (ua in USER_AGENTS) {
            val result = executeFetch(url, ua)
            if (result.isSuccess) {
                anyHttpSuccess = true
                val content = result.getOrThrow()
                val (nodes, skipped) = ProxyParser.parseSubscription(content)
                if (nodes.isNotEmpty()) {
                    return Result.success(Pair(nodes, skipped))
                }
                lastSkippedCount = skipped.size
                logWarn("UA ($ua) returned 0 valid nodes (skipped: ${skipped.size}). Trying next UA...")
            } else {
                val err = result.exceptionOrNull()
                if (lastError == null) lastError = err
                logWarn("UA ($ua) failed: ${err?.message}. Trying next UA...")
            }
        }

        if (anyHttpSuccess) {
            return Result.failure(Exception("未能解析出有效节点 (跳过公告节点数: $lastSkippedCount)"))
        }
        return Result.failure(lastError ?: Exception("订阅请求失败"))
    }

    private fun logWarn(msg: String) {
        try {
            Log.w(TAG, msg)
        } catch (_: Throwable) {
            // Safe no-op in JVM unit tests where android.util.Log is not mocked
        }
    }

    private fun executeFetch(url: String, userAgent: String): Result<String> {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Result.failure(Exception("HTTP ${response.code} ${response.message}"))
                } else {
                    val body = response.body?.string() ?: ""
                    if (body.isBlank()) {
                        Result.failure(Exception("响应内容为空"))
                    } else {
                        Result.success(body)
                    }
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
