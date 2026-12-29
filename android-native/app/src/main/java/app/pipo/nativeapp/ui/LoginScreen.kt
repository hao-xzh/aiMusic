package app.pipo.nativeapp.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun LoginScreen(onBack: () -> Unit) {
    val repository = PipoGraph.repository
    val account by repository.account.collectAsState(initial = null)
    val qqTransport = PipoGraph.music.qqTransport
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val qqConnection by qqTransport.connection.collectAsState()
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf<LoginProvider?>(null) }
    var mode by remember { mutableStateOf(LoginMode.Phone) }
    var phone by remember { mutableStateOf("") }
    var captcha by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var loggingIn by remember { mutableStateOf(false) }
    var cooldown by remember { mutableIntStateOf(0) }
    var loginCooldown by remember { mutableIntStateOf(0) }
    var qrContent by remember { mutableStateOf<String?>(null) }
    var qrRefreshNonce by remember { mutableIntStateOf(0) }
    var qrStatus by remember { mutableStateOf("使用网易云音乐 App 扫码登录") }
    var qqMethod by remember { mutableStateOf(qqTransport.loginMethods.firstOrNull().orEmpty()) }
    var qqQrContent by remember { mutableStateOf<String?>(null) }
    var qqQrRefreshNonce by remember { mutableIntStateOf(0) }
    var qqQrStatus by remember { mutableStateOf("选择扫码方式") }
    val phoneOk = Regex("^1[0-9]{10}$").matches(phone)
    val captchaOk = captcha.length in 4..6
    LaunchedEffect(provider, account?.userId, qqConnection.account?.id) {
        if (provider == LoginProvider.NetEase && account != null) onBack()
        if (provider == LoginProvider.Qq && qqConnection.account != null) onBack()
    }
    LaunchedEffect(cooldown) { if (cooldown > 0) { delay(1_000); cooldown-- } }
    LaunchedEffect(loginCooldown) { if (loginCooldown > 0) { delay(1_000); loginCooldown-- } }
    LaunchedEffect(provider, mode, qrRefreshNonce) {
        if (provider != LoginProvider.NetEase || mode != LoginMode.Qr) { qrContent = null; return@LaunchedEffect }
        runQrFlow(repository, onContent = { qrContent = it }, onStatus = { qrStatus = it })
    }
    LaunchedEffect(provider, qqMethod, qqQrRefreshNonce, lifecycle) {
        if (provider != LoginProvider.Qq || qqMethod.isBlank()) { qqQrContent = null; return@LaunchedEffect }
        runQqQrFlow(qqTransport, qqMethod,
            awaitVisible = { lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) } },
            onContent = { qqQrContent = it }, onStatus = { qqQrStatus = it })
    }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = BrowseMuted, unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
        focusedContainerColor = Color.White.copy(alpha = 0.025f), unfocusedContainerColor = Color.White.copy(alpha = 0.025f),
        focusedTextColor = BrowseInk, unfocusedTextColor = BrowseInk,
        focusedPlaceholderColor = BrowseMuted, unfocusedPlaceholderColor = BrowseMuted,
        focusedPrefixColor = BrowseInk, unfocusedPrefixColor = BrowseInk, cursorColor = PipoColors.Mint
    )
    BrowsePageScaffold("", coverUrl = "file:///android_asset/artwork/login-music-classics-handdrawn.webp", artistic = true, onBack = onBack) {
        Text("把两份喜欢，\n放在一起。", color = BrowseInk, fontSize = 36.sp, lineHeight = 48.sp)
        Text("登录网易云音乐和 QQ 音乐，两边的歌单和喜欢的歌曲会合并到资料库", color = BrowseMuted, fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp, bottom = 40.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PlatformLoginButton("网易云音乐", account?.nickname, provider == LoginProvider.NetEase) { provider = LoginProvider.NetEase }
            PlatformLoginButton("QQ 音乐", qqConnection.account?.nickname, provider == LoginProvider.Qq) { provider = LoginProvider.Qq }
        }
        when (provider) {
            null -> BrowseNotice("选择要登录的平台")
            LoginProvider.NetEase -> NetEaseLoginContent(
                account = account,
                mode = mode,
                onModeChange = { mode = it },
                phone = phone,
                onPhoneChange = { phone = it },
                captcha = captcha,
                onCaptchaChange = { captcha = it },
                phoneOk = phoneOk,
                captchaOk = captchaOk,
                sending = sending,
                loggingIn = loggingIn,
                cooldown = cooldown,
                loginCooldown = loginCooldown,
                status = status,
                onSend = {
                    if (sending || loggingIn || cooldown > 0 || loginCooldown > 0) return@NetEaseLoginContent
                    val requestedPhone = phone
                    sending = true
                    cooldown = 60
                    status = "正在发送验证码…"
                    scope.launch {
                        try {
                            val sent = repository.sendPhoneCaptcha(requestedPhone)
                            status = phoneStatus(sent, null)
                            if (sent.code == 200) DiagnosticsLogStore.record("login", "phone_captcha_sent")
                            else DiagnosticsLogStore.record("login", "phone_captcha_failed", mapOf("code" to sent.code))
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { status = phoneStatus(null, e) }
                        finally { sending = false }
                    }
                },
                onLogin = {
                    if (sending || loggingIn || loginCooldown > 0) return@NetEaseLoginContent
                    val requestedPhone = phone
                    val requestedCaptcha = captcha
                    loggingIn = true
                    status = "正在登录…"
                    scope.launch {
                        try {
                            val result = repository.loginWithPhone(requestedPhone, requestedCaptcha)
                            status = phoneLoginStatus(result, null)
                            if (isPhoneLoginRestricted(result.code, result.message)) loginCooldown = 60
                            if (result.code == 200) { DiagnosticsLogStore.record("login", "phone_login_success"); repository.refreshAccount() }
                            else DiagnosticsLogStore.record("login", "phone_login_failed", mapOf("code" to result.code))
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { loginCooldown = 60; status = phoneLoginStatus(null, e) }
                        finally { loggingIn = false }
                    }
                },
                fieldColors = fieldColors,
                qrContent = qrContent,
                qrStatus = qrStatus,
                onRefreshQr = { qrRefreshNonce++ },
            )
            LoginProvider.Qq -> QqLoginContent(
                connection = qqConnection,
                methods = qqTransport.loginMethods,
                selectedMethod = qqMethod,
                onMethodChange = { qqMethod = it; qqQrRefreshNonce++ },
                qrContent = qqQrContent,
                qrStatus = qqQrStatus,
                onRefreshQr = { qqQrRefreshNonce++ },
            )
        }
    }
}

@Composable
private fun PlatformLoginButton(name: String, accountName: String?, selected: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 58.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (selected) BrowseInk else BrowseMuted),
        border = androidx.compose.foundation.BorderStroke(1.dp, if (selected) BrowseInk else Color.White.copy(alpha = 0.16f)),
        shape = RoundedCornerShape(PipoDimens.SurfaceCornerDp),
    ) {
        Column(horizontalAlignment = Alignment.Start) {
            Text(name, fontSize = 14.sp)
            Text(accountName ?: "未登录", fontSize = 12.sp, color = BrowseMuted)
        }
    }
}

@Composable
private fun NetEaseLoginContent(
    account: PipoAccount?, mode: LoginMode, onModeChange: (LoginMode) -> Unit,
    phone: String, onPhoneChange: (String) -> Unit, captcha: String, onCaptchaChange: (String) -> Unit,
    phoneOk: Boolean, captchaOk: Boolean, sending: Boolean, loggingIn: Boolean, cooldown: Int, loginCooldown: Int,
    status: String, onSend: () -> Unit, onLogin: () -> Unit,
    fieldColors: TextFieldColors, qrContent: String?, qrStatus: String, onRefreshQr: () -> Unit,
) {
    account?.let { BrowseNotice("已登录 · ${it.nickname}") }
    Row(horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.padding(top = 18.dp)) {
        TextButton(enabled = !sending && !loggingIn, onClick = { onModeChange(LoginMode.Phone) }) { Text("手机号登录", color = if (mode == LoginMode.Phone) BrowseInk else BrowseMuted) }
        TextButton(enabled = !sending && !loggingIn, onClick = { onModeChange(LoginMode.Qr) }) { Text("扫码登录", color = if (mode == LoginMode.Qr) BrowseInk else BrowseMuted) }
    }
    if (mode == LoginMode.Phone) {
        OutlinedTextField(phone, { onPhoneChange(it.filter { c -> c in '0'..'9' }.take(11)) }, Modifier.fillMaxWidth().padding(top = 18.dp), colors = fieldColors, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 16.sp), prefix = { Text("+86  ") }, placeholder = { Text("手机号") }, singleLine = true, readOnly = sending || loggingIn, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), shape = RoundedCornerShape(PipoDimens.SurfaceCornerDp))
        OutlinedTextField(captcha, { onCaptchaChange(it.filter { c -> c in '0'..'9' }.take(6)) }, Modifier.fillMaxWidth().padding(top = 18.dp), colors = fieldColors, textStyle = androidx.compose.ui.text.TextStyle(fontSize = 16.sp), placeholder = { Text("短信验证码") }, singleLine = true, readOnly = sending || loggingIn, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = RoundedCornerShape(PipoDimens.SurfaceCornerDp), trailingIcon = {
            TextButton(enabled = phoneOk && !sending && !loggingIn && cooldown == 0 && loginCooldown == 0, onClick = onSend) { Text(if (sending) "发送中…" else if (cooldown > 0) "${cooldown} 秒后重发" else "发送验证码", fontSize = 12.sp) }
        })
        Button(enabled = phoneOk && captchaOk && !sending && !loggingIn && loginCooldown == 0, onClick = onLogin, modifier = Modifier.fillMaxWidth().padding(top = 22.dp).heightIn(min = 52.dp), colors = ButtonDefaults.buttonColors(containerColor = BrowseInk, contentColor = Color.Black), shape = RoundedCornerShape(PipoDimens.SurfaceCornerDp)) { Text(if (loggingIn) "登录中…" else if (loginCooldown > 0) "${loginCooldown} 秒后可重试" else "登录") }
        if (status.isNotEmpty()) BrowseNotice(status)
        Text("仅支持已注册的网易云音乐账号", color = BrowseMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 14.dp))
    } else {
        Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
            qrContent?.let { QrCode(content = it, modifier = Modifier.size(200.dp)) } ?: Text(qrStatus, color = BrowseMuted)
        }
        Text(qrStatus, color = BrowseMuted)
        TextButton(onClick = onRefreshQr) { Text("刷新二维码") }
    }
}

@Composable
private fun QqLoginContent(
    connection: MusicProviderConnection,
    methods: List<String>,
    selectedMethod: String,
    onMethodChange: (String) -> Unit,
    qrContent: String?,
    qrStatus: String,
    onRefreshQr: () -> Unit,
) {
    connection.account?.let { BrowseNotice("已登录 · ${it.nickname}") }
    connection.error?.let { BrowseNotice(it, "重试", onRefreshQr) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 18.dp)) {
        methods.forEach { method ->
            TextButton(onClick = { onMethodChange(method) }) {
                Text(if (method == "wechat") "微信扫码" else "QQ 扫码", color = if (selectedMethod == method) BrowseInk else BrowseMuted)
            }
        }
    }
    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
        qrContent?.let { AsyncImage(model = it, contentDescription = "QQ 音乐登录二维码", modifier = Modifier.size(200.dp)) } ?: Text(qrStatus, color = BrowseMuted)
    }
    Text(qrStatus, color = BrowseMuted)
    TextButton(onClick = onRefreshQr) { Text("刷新二维码") }
}

private enum class LoginProvider { NetEase, Qq }
private enum class LoginMode { Phone, Qr }

private suspend fun runQqQrFlow(
    transport: app.pipo.nativeapp.data.qqnative.QqNativeTransport,
    channel: String,
    awaitVisible: suspend () -> Unit,
    onContent: (String?) -> Unit,
    onStatus: (String) -> Unit,
) {
    onContent(null)
    onStatus("正在请求二维码…")
    val start = try {
        transport.startQr(channel)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        onContent(null)
        onStatus(e.userMessage("二维码加载失败，请检查网络后刷新"))
        return
    }
    if (start.qrContent.isBlank()) {
        onContent(null)
        onStatus("二维码加载失败，请检查网络后刷新")
        return
    }
    onContent(start.qrContent)
    onStatus("请扫码登录")
    try {
        // The transport owns the QR expiry; do not stop listening before it expires.
        while (true) {
            delay(2_000)
            // Keep the QR session while QQ is foreground; query its status when PIPO is visible again.
            awaitVisible()
            val status = try {
                transport.checkQr(start.key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onContent(null)
                onStatus(e.userMessage("登录状态获取失败，请刷新二维码"))
                return
            }
            when (status.code) {
                801 -> onStatus(status.message ?: "请扫码登录")
                802 -> onStatus(status.message ?: "已扫码，请在手机上确认")
                803 -> {
                    onStatus(status.nickname?.let { "已登录 · $it" } ?: "登录成功")
                    onContent(null)
                    return
                }
                800 -> {
                    onStatus(status.message ?: "二维码已过期，请刷新")
                    onContent(null)
                    return
                }
                else -> {
                    onStatus(status.message ?: "登录状态异常，请刷新二维码")
                    onContent(null)
                    return
                }
            }
        }
    } finally {
        if (transport.connection.value.account == null) {
            try { transport.cancelQr(start.key) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
    }
}

private suspend fun runQrFlow(
    repository: PipoRepository,
    onContent: (String?) -> Unit,
    onStatus: (String) -> Unit,
) {
    onStatus("正在请求二维码…")
    val startResult = runCatching { repository.startQrLogin() }
    val start = startResult.getOrNull()
    if (start == null || start.qrContent.isBlank()) {
        onContent(null)
        onStatus("二维码加载失败，请检查网络后刷新")
        return
    }
    onContent(start.qrContent)
    onStatus("请扫码登录")
    repeat(30) {
        delay(2_000)
        val checkResult = runCatching { repository.checkQrLogin(start.key) }
        val s = checkResult.getOrNull()
        if (s == null) {
            onStatus("登录状态获取失败，请刷新二维码")
            onContent(null)
            return
        }
        when (s.code) {
            801 -> onStatus("请扫码登录")
            802 -> onStatus("已扫码，请在手机上确认")
            803 -> {
                onStatus(s.nickname?.let { "已登录 · $it" } ?: "登录成功")
                onContent(null)
                runCatching { repository.refreshAccount() }
                return
            }
            800 -> {
                onStatus("二维码已过期，请刷新")
                onContent(null)
                return
            }
            else -> {
                onStatus(s.message ?: "登录状态异常，请刷新二维码")
                if (s.code < 0) {
                    onContent(null)
                    return
                }
            }
        }
    }
    onStatus("二维码已过期，请刷新")
    onContent(null)
}

private fun isPhoneLoginRestricted(code: Int?, message: String?): Boolean =
    code in setOf(-462, 503, 8821) || message?.let {
        it.contains("风险") || it.contains("风控") || it.contains("频繁") || it.contains("行为验证")
    } == true

private fun phoneStatus(sent: CaptchaSentStatus?, error: Throwable?): String {
    val msg = sent?.message?.takeIf { it.isNotBlank() }
    return when {
        error != null -> error.userMessage("验证码发送失败，请检查网络后重试")
        sent?.code == 200 -> "验证码已发送"
        sent?.code == 8821 -> ACCOUNT_VERIFICATION_REQUIRED
        isPhoneLoginRestricted(sent?.code, msg) -> "请求过于频繁，请稍后再试"
        sent?.code != null -> msg ?: "验证码发送失败，请稍后重试"
        else -> "验证码发送失败，请检查网络后重试"
    }
}

private fun phoneLoginStatus(login: PhoneLoginStatus?, error: Throwable?): String {
    val msg = login?.message?.takeIf { it.isNotBlank() }
    return when {
        error != null -> error.userMessage("登录失败，请检查网络后重试")
        login?.code == 200 -> login.nickname?.let { "登录成功 · $it" } ?: "登录成功"
        login?.code == 8821 -> ACCOUNT_VERIFICATION_REQUIRED
        isPhoneLoginRestricted(login?.code, msg) -> "登录过于频繁，请稍后再试"
        login?.code == 502 -> "验证码错误，请重新输入"
        login?.code != null -> msg ?: "登录失败，请稍后重试"
        else -> "登录失败，请检查网络后重试"
    }
}

private const val ACCOUNT_VERIFICATION_REQUIRED = "网易云音乐需要验证账号安全，请先在网易云音乐 App 中完成验证，或改用扫码登录"
