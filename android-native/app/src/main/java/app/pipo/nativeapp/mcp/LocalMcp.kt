package app.pipo.nativeapp.mcp

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.runtime.AppForeground
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.net.BindException
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Only the application process owns the listener. All state transitions use the control dispatcher. */
internal object LocalMcp {
    const val PORT = 18960
    const val URL = "http://127.0.0.1:$PORT/mcp"
    private const val KEY = "pipo.mcp.loopback.v1"
    private val control = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private lateinit var app: Context
    private val enabledFile get() = File(app.noBackupFilesDir, "mcp-enabled")
    private var server: McpHttpServer? = null
    @Volatile private var authorization: String? = null

    private var enabled = false
    private var foreground = false
    private var promoting = false
    private var retry: Job? = null
    private var checking: Job? = null
    private var stage = ""
    private var verified = false
    private val service get() = Intent(app, McpService::class.java)

    data class Status(
        val enabled: Boolean = false,
        val running: Boolean = false,
        val detail: String = "仅本机可用，可控制播放、修改歌单和偏好、制作混音",
    )
    private val status = MutableStateFlow(Status())
    val state = status.asStateFlow()

    fun install(context: Context) {
        app = context.applicationContext
        control.launch {
            enabled = enabledFile.exists()
            if (enabled) start()
        }
    }

    fun onAppResumed() {
        control.launch {
            if (!enabled) return@launch
            if (server == null) start() else {
                ensureForeground()
                checkListener()
            }
        }
    }

    fun setEnabled(value: Boolean) {
        control.launch {
            if (value) {
                if (!enabled) {
                    enabled = runCatching { enabledFile.exists() || enabledFile.createNewFile() }.getOrDefault(false)
                    if (!enabled) {
                        status.value = Status(detail = "无法保存本机服务设置")
                        return@launch
                    }
                }
                if (server == null) start() else ensureForeground()
            } else {
                enabled = false
                closeListener()
                app.stopService(service)
                status.value = if (enabledFile.delete() || !enabledFile.exists()) Status()
                    else Status(detail = "已停止，无法保存关闭设置")
            }
        }
    }

    fun resetToken() {
        control.launch { if (enabled) start(rotate = true) }
    }

    fun authorizationForCopy(): String? = authorization

    private fun ensureForeground() {
        if (!enabled || foreground || promoting || !AppForeground.isForeground.value) return
        promoting = true
        try {
            app.startForegroundService(service)
        } catch (failure: RuntimeException) {
            onServiceFailed(failure)
        }
    }

    fun onServiceReady() {
        control.launch {
            promoting = false
            foreground = true
            if (!enabled) app.stopService(service)
            else if (server == null && retry == null) start()
            else publish()
        }
    }

    fun onServiceStopped() {
        control.launch {
            foreground = false
            promoting = false
            publish()
        }
    }

    fun onServiceFailed(failure: RuntimeException) {
        control.launch {
            promoting = false
            foreground = false
            DiagnosticsLogStore.record("mcp", "foreground_failed", mapOf("error" to failure.javaClass.simpleName))
            publish()
        }
    }

    private fun publish() {
        if (server == null) return
        val listener = if (verified) "本机监听正常" else "正在检查本机监听"
        val background = when {
            foreground -> "后台服务运行中"
            promoting -> "正在启动后台服务"
            else -> "后台服务未启动"
        }
        status.value = Status(true, true, "$listener · $background\n$stage")
    }

    private fun checkListener(attempt: Int = 0) {
        val source = server ?: return
        if (checking?.isActive == true) return
        checking = control.launch {
            val alive = source.acceptsLoopback()
            if (server !== source) return@launch
            if (alive) {
                verified = true
                publish()
            } else {
                recover("监听未响应", attempt)
            }
        }
    }

    private fun closeListener() {
        checking?.cancel()
        checking = null
        retry?.cancel()
        retry = null
        authorization = null
        server?.close()
        server = null
        verified = false
    }

    private fun recover(reason: String, attempt: Int) {
        closeListener()
        if (!enabled) return
        DiagnosticsLogStore.record("mcp", "restore", mapOf("reason" to reason, "attempt" to attempt))
        val wait = listOf(300L, 1000L, 3000L, 6000L).getOrNull(attempt)
        status.value = Status(true, false, reason + if (wait != null) "，正在重连" else "，请重新开启")
        if (wait == null) {
            app.stopService(service)
            return
        }
        retry = control.launch {
            delay(wait)
            retry = null
            if (enabled && server == null) start(attempt = attempt + 1)
        }
    }

    private fun start(rotate: Boolean = false, attempt: Int = 0) {
        closeListener()
        try {
            val header = "Bearer " + token(rotate)
            val listener = McpHttpServer(app, header) { source, detail ->
                control.launch {
                    if (server === source) {
                        stage = DateFormat.format("HH:mm:ss", System.currentTimeMillis()).toString() + " · " + detail
                        DiagnosticsLogStore.record("mcp", "request", mapOf("stage" to detail))
                        publish()
                    }
                }
            }
            server = listener
            authorization = header
            stage = if (rotate) "令牌已更新，请重新复制到小爱" else "等待本机连接"
            listener.start { source ->
                control.launch { if (server === source) recover("监听已中断", if (verified) 0 else attempt) }
            }
            ensureForeground()
            publish()
            checkListener(attempt)
        } catch (failure: Exception) {
            recover(if (failure is BindException) "本机端口已占用" else "启动失败", attempt)
        }
    }

    // Derive the same bearer value after process restart without storing its plaintext in backups.
    private fun token(rotate: Boolean): String {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = (if (rotate) null else store.getKey(KEY, null) as? SecretKey)
            ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
                generateKey()
            }
        val bytes = Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(KEY.toByteArray())
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
    }
}
