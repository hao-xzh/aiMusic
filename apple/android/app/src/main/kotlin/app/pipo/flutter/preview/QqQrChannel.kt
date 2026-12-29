package app.pipo.flutter.preview

import android.os.SystemClock
import app.pipo.nativeapp.data.qqnative.QqHttpQrLogin
import app.pipo.nativeapp.data.qqnative.QqHttpQrResponse
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.ProtocolException
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

// AudioService can keep the engine and the scan page alive across Activity recreation.
internal class QqQrPlugin : FlutterPlugin {
    private var channel: QqQrChannel? = null
    private var foregroundOwner: Any? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel = QqQrChannel(binding.binaryMessenger)
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        foregroundOwner = null
        channel?.close()
        channel = null
    }

    fun setResumed(owner: Any, resumed: Boolean) {
        // An older Activity may detach after its replacement has resumed.
        if (!resumed && foregroundOwner !== owner) return
        foregroundOwner = if (resumed) owner else null
        channel?.setResumed(resumed)
    }
}

/** Flutter owns foreground polling. Going to QQ does not discard the in-memory login. */
internal class QqQrChannel(messenger: BinaryMessenger) {
    private val channel = MethodChannel(messenger, "app.pipo.flutter/qq.qr")
    private val http by lazy {
        OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
    }
    private var active: Scan? = null
    private var foreground = false

    init {
        channel.setMethodCallHandler(::handle)
    }

    fun setResumed(value: Boolean) {
        foreground = value
    }

    private class Scan(val id: String, http: OkHttpClient) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val pending = mutableListOf<MethodChannel.Result>()
        var deadline: Long? = null
        val expired get() = deadline?.let { SystemClock.elapsedRealtime() >= it } ?: false
        var png: ByteArray? = null
        var status = "waiting"
        var approved = false
        private val running = AtomicReference<Call?>()
        val login = QqHttpQrLogin(http) { client, request ->
            val call = client.newCall(request)
            running.set(call)
            try {
                currentCoroutineContext().ensureActive()
                call.execute().use { response ->
                    QqHttpQrResponse(
                        response.code, response.headers, response.body?.bytes() ?: ByteArray(0),
                    )
                }
            } finally {
                running.compareAndSet(call, null)
            }
        }

        fun close() {
            scope.cancel()
            running.getAndSet(null)?.cancel()
            login.close()
            png = null
        }
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        val id = (call.arguments as? String)?.takeIf { it.isNotBlank() }
            ?: return result.error("failed", null, null)
        val current = active
        if (call.method == "close") {
            if (current?.id == id) finish(current, error = "closed")
            return result.success(null)
        }
        if (call.method != "create" && call.method != "poll") return result.notImplemented()
        if (current?.id == id && current.expired) {
            finish(current, error = "expired")
            return result.error("expired", null, null)
        }
        if (call.method == "create") {
            if (current?.id == id) {
                val cached = current.png
                if (cached != null) result.success(cached) else current.pending.add(result)
                return
            }
            if (current != null) finish(current, error = "closed")
            val scan = Scan(id, http)
            active = scan
            run(scan, result, create = true)
        } else {
            if (current == null || current.id != id) return result.error("closed", null, null)
            // A resumed page can ask again before its previous request has completed.
            // Keep just one poll and one authorization-code exchange per approval.
            if (!foreground || current.pending.isNotEmpty()) {
                return result.success(mapOf("status" to current.status))
            }
            run(current, result, create = false)
        }
    }

    private fun run(scan: Scan, result: MethodChannel.Result, create: Boolean) {
        scan.pending.add(result)
        scan.scope.launch {
            try {
                if (create) {
                    val png = withContext(Dispatchers.IO) {
                        val data = scan.login.create().removePrefix("data:image/png;base64,")
                        Base64.getDecoder().decode(data)
                    }
                    scan.png = png
                    scan.deadline = SystemClock.elapsedRealtime() + LIFETIME_MS
                    scan.scope.launch {
                        delay(LIFETIME_MS)
                        finish(scan, error = "expired")
                    }
                    finish(scan, png)
                    return@launch
                }
                if (scan.approved) {
                    val code = withContext(Dispatchers.IO) { scan.login.authorizationCode() }
                    finish(scan, mapOf("status" to "authorized", "code" to code), terminal = true)
                    return@launch
                }
                val status = withContext(Dispatchers.IO) { scan.login.poll() }
                if (scan.expired) {
                    finish(scan, error = "expired")
                    return@launch
                }
                when (status) {
                    66, 67 -> {
                        scan.status = if (status == 67) "scanned" else "waiting"
                        finish(scan, mapOf("status" to scan.status))
                    }
                    65, 68 -> {
                        val state = if (status == 65) "expired" else "rejected"
                        finish(scan, mapOf("status" to state), terminal = true)
                    }
                    0 -> {
                        // Report approval first, even when the poll finishes in the background.
                        // The next foreground request exchanges it without polling QQ again.
                        scan.approved = true
                        scan.status = "connecting"
                        finish(scan, mapOf("status" to scan.status))
                    }
                    else -> finish(scan, error = "failed")
                }
            } catch (_: CancellationException) {
                // The closing or replacing call has already completed all pending replies.
            } catch (failure: Exception) {
                val recoverable = !scan.approved && failure is IOException &&
                    failure !is ProtocolException && failure !is SSLException
                finish(
                    scan,
                    error = if (recoverable) "network" else "failed",
                    terminal = create || !recoverable,
                )
            }
        }
    }

    private fun finish(
        scan: Scan,
        value: Any? = null,
        error: String? = null,
        terminal: Boolean = error != null,
    ) {
        if (active !== scan) return
        val failure = if (scan.expired && error != "closed") "expired" else error
        if (terminal || failure == "expired") {
            active = null
            scan.close()
        }
        for (reply in scan.pending) {
            if (failure == null) reply.success(value) else reply.error(failure, null, null)
        }
        scan.pending.clear()
    }

    fun close() {
        channel.setMethodCallHandler(null)
        active?.let { finish(it, error = "closed") }
    }

    private companion object {
        const val LIFETIME_MS = 180_000L
    }
}
