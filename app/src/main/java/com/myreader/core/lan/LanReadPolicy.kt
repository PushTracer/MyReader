package com.myreader.core.lan

import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

private const val METADATA_RETRY_DELAY_MS = 250L

internal class LanHttpException(val status: Int) : IOException("HTTP $status")

internal fun lanFailure(e: Throwable): String = when (e) {
    is CancellationException -> "操作已取消"
    is LanHttpException -> when (e.status) {
        401 -> "设备未配对或令牌已失效，请重新输入配对码连接"
        403 -> "没有访问权限，请重新配对后重试"
        404 -> "未找到对端资源，请检查端口、更新两端应用或刷新目录"
        408 -> "连接超时，请检查共享是否开启、设备是否在同一可互访的网络"
        429 -> "请求过于频繁，请稍后再试"
        502, 503, 504 -> "对端服务暂时不可用，请稍后重试"
        in 500..599 -> "对端服务异常（HTTP ${e.status}），请稍后重试"
        else -> "请求失败（HTTP ${e.status}），请检查共享状态或重新配对"
    }
    is java.io.InterruptedIOException -> "连接超时，请检查共享是否开启、设备是否在同一可互访的网络"
    is ConnectException -> "无法连接，请检查对端地址、端口和共享开关"
    is UnknownHostException -> "无法解析设备地址，请检查输入"
    is NoRouteToHostException -> "无法到达目标设备，请检查是否在同一可互访的网络"
    is SSLException -> "安全连接失败，请检查对端地址和网络设置"
    is FileNotFoundException -> "无法打开缓存文件，请检查剩余空间后重试"
    is SerializationException -> "对端返回的数据格式异常，请更新应用或重试"
    is IOException -> "传输中断，请检查剩余空间和网络后重试"
    else -> trustedLocalValidationMessage(e) ?: "传输中断，请检查剩余空间和网络后重试"
}

internal suspend fun <T> readLanMetadata(block: suspend () -> T): T {
    return try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        if (!isRetryableLanMetadataError(e)) throw e
        delay(METADATA_RETRY_DELAY_MS)
        currentCoroutineContext().ensureActive()
        block()
    }
}

internal suspend fun Call.awaitLanText(maxBytes: Long = 16L * 1024 * 1024): String = suspendCancellableCoroutine { cont ->
    val completed = AtomicBoolean(false)
    cont.invokeOnCancellation {
        runCatching { cancel() }
    }
    if (!cont.isActive) return@suspendCancellableCoroutine
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (completed.compareAndSet(false, true) && cont.isActive) {
                cont.resumeWith(Result.failure(e))
            }
        }

        override fun onResponse(call: Call, response: Response) {
            val result: Result<String> = try {
                response.use { resp ->
                    if (!cont.isActive) return
                    if (!resp.isSuccessful) {
                        Result.failure(LanHttpException(resp.code))
                    } else {
                        val body = resp.body
                        if (body != null && (body.contentLength() > maxBytes || body.source().request(maxBytes + 1))) {
                            Result.failure(IOException("Metadata too large"))
                        } else Result.success(body?.string().orEmpty())
                    }
                }
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (completed.compareAndSet(false, true) && cont.isActive) {
                cont.resumeWith(result)
            }
        }
    })
}

private fun isRetryableLanMetadataError(e: Throwable): Boolean = when (e) {
    is SocketTimeoutException -> true
    is java.io.InterruptedIOException -> e.message == "timeout"
    is ConnectException -> true
    is LanHttpException -> e.status == 408 || e.status == 502 || e.status == 503 || e.status == 504
    else -> false
}

private val localValidationMessages = setOf(
    "不能连接本机自身 IP，请在电脑端查看本机局域网地址", "不能连接本机自身设备，请输入电脑端显示的局域网 IP",
    "对端设备与配对码不一致", "二维码配对未完成，请在电脑端重新生成配对码",
    "配对码过长", "配对码无效或没有可用的局域网地址", "未找到配对码中的设备，请确认双方位于同一局域网",
    "需要输入对端 6 位配对码（或配对码已过期）", "需要输入对端 6 位配对码或配对码错误",
    "配对尝试次数过多，请稍后再试", "配对已失效，请重新连接设备",
    "对端文件已移动或不可用，请刷新目录", "对端文件大小已变化，请刷新目录",
    "文件内容指纹校验失败，请刷新目录后重试", "服务器返回的续传范围无效", "下载文件大小不完整",
    "请输入有效的局域网地址和端口", "请输入 6 位数字配对码", "对端身份已改变，请重新配对"
)

private fun trustedLocalValidationMessage(e: Throwable): String? = e.message?.takeIf { it in localValidationMessages }

internal fun validLanEndpoint(value: String): Boolean = runCatching {
    val uri = java.net.URI(value)
    uri.scheme.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank() &&
        uri.port in 1..65535 && uri.userInfo == null && uri.query == null && uri.fragment == null &&
        uri.rawPath in setOf("", "/")
}.getOrDefault(false)
