package app.pipo.nativeapp.data

import app.pipo.nativeapp.DiagnosticsLogStore
import java.io.IOException

/** 文案本身就是给用户看的校验失败；其它异常的原文只进诊断日志。 */
class UserFacingException(message: String) : IllegalStateException(message)

inline fun userCheck(value: Boolean, lazyMessage: () -> String) {
    if (!value) throw UserFacingException(lazyMessage())
}

/** 界面统一用这里把异常换成固定文案，避免把接口字段、状态码、异常类名露给用户。 */
fun Throwable.userMessage(fallback: String): String {
    DiagnosticsLogStore.record(
        "ui_error",
        "user_message",
        mapOf("type" to javaClass.simpleName, "message" to message, "fallback" to fallback),
    )
    return when (this) {
        is UserFacingException -> message ?: fallback
        is MusicProviderException -> {
            val name = MusicProviders.fullLabel(providerId)
            when (code) {
                MusicProviderError.AUTH_REQUIRED -> joinCjk("请先登录", name)
                MusicProviderError.STALE_SESSION -> "${name}登录状态已变化，请刷新后重试"
                MusicProviderError.NETWORK -> NETWORK_ERROR_MESSAGE
                MusicProviderError.RATE_LIMITED -> "${name}请求过于频繁，请稍后再试"
                MusicProviderError.UNSUPPORTED -> "${name}暂不支持此操作"
                MusicProviderError.UNCONFIGURED -> "${name}暂不可用"
                MusicProviderError.REMOTE -> fallback
            }
        }
        is IOException -> NETWORK_ERROR_MESSAGE
        else -> fallback
    }
}

const val NETWORK_ERROR_MESSAGE = "网络连接失败，请检查网络后重试"

/** 中文与英文/数字相接处补一个空格，例如「请先登录」+「QQ 音乐」。 */
fun joinCjk(left: String, right: String): String {
    val a = left.lastOrNull() ?: return right
    val b = right.firstOrNull() ?: return left
    val ascii = { c: Char -> c.code < 128 && c.isLetterOrDigit() }
    val cjk = { c: Char -> Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN }
    return if ((cjk(a) && ascii(b)) || (ascii(a) && cjk(b))) "$left $right" else left + right
}
