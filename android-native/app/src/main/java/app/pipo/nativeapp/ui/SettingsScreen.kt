package app.pipo.nativeapp.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.FileProvider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.userMessage
import app.pipo.nativeapp.data.updateSettings
import app.pipo.nativeapp.data.AudioCacheStats
import app.pipo.nativeapp.data.AiConfigView
import app.pipo.nativeapp.data.AiProviderView
import app.pipo.nativeapp.data.AiModelCache
import app.pipo.nativeapp.data.AiModelCatalog
import app.pipo.nativeapp.data.ModelOption
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.PetPersona
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.mcp.LocalMcp
import app.pipo.nativeapp.playback.DolbyAtmosPlayback
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.RustBridgeRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(repository: PipoRepository = PipoGraph.repository, aiOnly: Boolean = false, bottomBar: (@Composable () -> Unit)? = null) {
    val context = LocalContext.current
    remember(context) { app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore.initialize(context) }
    val livePreferences by app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore.state.collectAsState()
    val account by repository.account.collectAsState()
    val qqConnection by PipoGraph.music.qqTransport.connection.collectAsState()
    val playlists by repository.playlists.collectAsState(initial = emptyList())
    val cacheStats by repository.audioCacheStats.collectAsState(initial = AudioCacheStats(0, 0, 0))
    val aiConfig by repository.aiConfig.collectAsState(initial = AiConfigView("", emptyList()))
    val settings by repository.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val nav = LocalNav.current
    val active = aiConfig.providers.firstOrNull { it.id == aiConfig.activeProvider }
    var apiKeyDraft by remember(active?.id) { mutableStateOf("") }
    var reply by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val catalogKey = Triple(active?.id, active?.baseUrl, active?.keyPreview)
    var modelOptions by remember(catalogKey) { mutableStateOf<List<ModelOption>>(emptyList()) }
    var remoteModels by remember(catalogKey) { mutableStateOf<AiModelCatalog?>(null) }
    var fetchingModels by remember(catalogKey) { mutableStateOf(false) }
    var modelsNote by remember(catalogKey) { mutableStateOf<String?>(null) }
    var catalogRefresh by remember(catalogKey) { mutableStateOf(0) }
    fun perform(success: String? = null, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        reply = null
        scope.launch {
            try { block(); if (success != null) reply = success }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { reply = e.userMessage("操作失败，请重试") }
            finally { busy = false }
        }
    }
    LaunchedEffect(aiOnly) {
        try {
            if (!aiOnly) {
                repository.refreshAccount()
                PipoGraph.music.qqTransport.refreshAccount()
                try {
                    repository.refreshAudioCacheStats()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    reply = error.userMessage("缓存占用读取失败")
                }
            }
            repository.refreshAiConfig()
        }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { reply = e.userMessage("设置加载失败") }
    }
    LaunchedEffect(aiOnly, catalogKey, active?.hasKey, catalogRefresh) {
        if (!aiOnly) return@LaunchedEffect
        modelsNote = null
        val provider = active ?: return@LaunchedEffect
        try { modelOptions = repository.aiListModels(provider.id) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { reply = e.userMessage("模型列表加载失败") }
        val cached = AiModelCache.get(context, provider.id, provider.baseUrl)
        remoteModels = cached
        if (provider.hasKey && (catalogRefresh > 0 || AiModelCache.isStale(cached))) {
            fetchingModels = true
            try {
                val catalog = repository.aiFetchModels(provider.id)
                AiModelCache.put(context, provider.id, catalog)
                remoteModels = catalog
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                modelsNote = e.userMessage("模型列表刷新失败")
            } finally {
                fetchingModels = false
            }
        }
    }
    BrowsePageScaffold(if (aiOnly) "服务商与模型" else "设置", playlists.firstOrNull()?.coverUrl, bottomBar = bottomBar) {
        if (aiOnly) {
            Text("用于选歌与对话的 AI 服务", color = BrowseMuted, modifier = Modifier.padding(bottom = 24.dp))
            Text(if (active?.hasKey == true) "已配置 · ${active.label}" else "未配置，添加 API Key 后即可使用", color = BrowseInk, fontSize = 18.sp, fontWeight = FontWeight.Medium, modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp))
            PipoDivider()
            Spacer(Modifier.height(24.dp))
            Text("服务商", color = BrowseMuted)
            Spacer(Modifier.height(4.dp))
            PipoDropdown(currentLabel = active?.label ?: "选择服务商", selectedId = aiConfig.activeProvider, options = aiConfig.providers.map { PipoDropdownOption(it.id, it.label, providerStatusText(it)) }, onSelect = { option -> perform { repository.setAiProvider(option.id); repository.refreshAiConfig() } }, modifier = Modifier.fillMaxWidth(), fillTriggerWidth = true)
            if (active?.id == "custom") {
                var baseUrlDraft by remember(active.baseUrl) { mutableStateOf(active.baseUrl) }
                val baseUrl = baseUrlDraft.trim()
                Spacer(Modifier.height(22.dp))
                PipoTextField(
                    value = baseUrlDraft,
                    onValueChange = { baseUrlDraft = it },
                    label = "接口地址",
                    placeholder = "输入 OpenAI 兼容的 Base URL",
                )
                androidx.compose.material3.TextButton(
                    enabled = baseUrl.isNotEmpty() && baseUrl != active.baseUrl && !busy && !fetchingModels,
                    onClick = {
                        perform("接口地址已保存") {
                            repository.aiSetBaseUrl(active.id, baseUrl)
                            repository.refreshAiConfig()
                        }
                    },
                    colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = BrowseInk),
                ) { Text("保存地址") }
            }
            Spacer(Modifier.height(22.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("模型", color = BrowseMuted, modifier = Modifier.weight(1f))
                androidx.compose.material3.TextButton(
                    enabled = active?.hasKey == true && !fetchingModels && !busy,
                    onClick = { catalogRefresh++ },
                    colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = BrowseInk),
                ) { Text(if (fetchingModels) "获取中…" else "刷新模型与能力", fontSize = 13.sp) }
            }
            Spacer(Modifier.height(4.dp))
            active?.let { provider ->
                val catalog = remoteModels
                PipoDropdown(
                    currentLabel = provider.model.ifBlank { "选择模型" },
                    selectedId = provider.model,
                    options = mergedModelOptions(
                        provider.model,
                        catalog?.models ?: modelOptions,
                        includeMissingSelection = provider.id != "openai",
                    ),
                    onSelect = { option -> perform { repository.aiSetModel(provider.id, option.id); repository.refreshAiConfig() } },
                    modifier = Modifier.fillMaxWidth(),
                    fillTriggerWidth = true,
                    scrollable = true,
                )
                Text(
                    when {
                        fetchingModels -> "正在从服务商获取模型列表…"
                        catalog != null -> buildString {
                            append("服务商模型列表 · 更新于 ")
                            append(java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(catalog.fetchedAtMs)))
                            if (catalog.models.isEmpty()) append(" · 没有可选模型")
                            else if (provider.model.isNotBlank() && catalog.models.none { it.id == provider.model }) append(" · 当前模型不在可选列表中")
                            if (modelsNote != null) append(" · $modelsNote")
                            else if (catalog.capabilityRefreshIncomplete) append(" · 部分能力资料暂未更新")
                        }
                        modelsNote != null -> "内置列表 · $modelsNote"
                        provider.hasKey -> "内置列表"
                        else -> "填写 API Key 后可获取服务商的最新模型"
                    },
                    color = BrowseMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(22.dp))
                Text("思考强度", color = BrowseMuted)
                Spacer(Modifier.height(4.dp))
                if (provider.reasoningOptions.isEmpty()) {
                    Text(
                        when {
                            fetchingModels -> "正在查询此模型的思考强度…"
                            !provider.hasKey -> "配置 API Key 后可查询模型能力"
                            provider.reasoningSource == "provider_metadata" -> "服务商未提供可选择的思考档位"
                            else -> "在线资料尚未确认此模型的可选档位，将使用服务商默认值"
                        },
                        color = BrowseMuted, fontSize = 12.sp,
                    )
                } else {
                    val selectedEffort = provider.reasoningEffort.orEmpty()
                    PipoDropdown(
                        currentLabel = provider.reasoningEffort?.let(::reasoningEffortLabel) ?: "服务商默认",
                        selectedId = selectedEffort,
                        options = provider.reasoningOptions.map { PipoDropdownOption(it, reasoningEffortLabel(it)) },
                        onSelect = { option ->
                            perform {
                                repository.aiSetReasoningEffort(provider.id, option.id)
                                repository.refreshAiConfig()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        fillTriggerWidth = true,
                        scrollable = true,
                    )
                    val source = when (provider.reasoningSource) {
                        "provider_metadata" -> "服务商返回的档位"
                        "official_catalog" -> "OpenAI 官方模型目录"
                        "official_documentation" -> "DeepSeek 官方文档"
                        "offline_fallback" -> "内置兼容配置"
                        else -> null
                    }
                    if (source != null) {
                        val updated = provider.reasoningFetchedAtMs?.let {
                            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it))
                        }
                        Text(if (updated == null) source else "$source · $updated", color = BrowseMuted, fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
            PipoTextField(apiKeyDraft, { apiKeyDraft = it }, "API Key", singleLine = true, visualTransformation = PasswordVisualTransformation(), placeholder = "输入 API Key")
            Spacer(Modifier.height(20.dp))
            androidx.compose.material3.Button(enabled = apiKeyDraft.isNotBlank() && active != null && !busy, onClick = {
                val id = active?.id ?: return@Button
                val key = apiKeyDraft.trim()
                perform("API Key 已保存") {
                    AiModelCache.invalidate(context, id)
                    repository.aiSetApiKey(id, key)
                    apiKeyDraft = ""
                    catalogRefresh++
                }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = BrowseInk, contentColor = Color.Black), shape = RoundedCornerShape(8.dp)) { Text("保存") }
            androidx.compose.material3.TextButton(enabled = active?.hasKey == true && !busy, onClick = { perform { reply = repository.aiPing() } }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 50.dp), colors = androidx.compose.material3.ButtonDefaults.textButtonColors(contentColor = BrowseInk)) { Text("测试连接") }
            Spacer(Modifier.height(24.dp))
            Text("连接结果", color = BrowseMuted)
            Text(if (busy) "正在处理…" else reply ?: "保存后可测试连接", color = BrowseMuted, modifier = Modifier.padding(top = 12.dp))
            if (active?.id == "openai" && active.model.isNotBlank()) {
                Spacer(Modifier.height(28.dp))
                PipoDivider()
                Spacer(Modifier.height(20.dp))
                PipoToggleRow("GPT-Live 实时通话", checked = livePreferences.enabled,
                    subtitle = "共用上方 OpenAI API Key，任务由当前聊天模型执行",
                    onCheckedChange = { enabled ->
                        app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore.update(livePreferences.copy(enabled = enabled))
                    })
                if (livePreferences.enabled) {
                    Spacer(Modifier.height(16.dp))
                    Text("通话音色", color = BrowseMuted)
                    Spacer(Modifier.height(4.dp))
                    PipoDropdown(
                        currentLabel = livePreferences.voice.replaceFirstChar { it.uppercaseChar() },
                        selectedId = livePreferences.voice,
                        options = app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore.voices.map {
                            PipoDropdownOption(it, it.replaceFirstChar { letter -> letter.uppercaseChar() },
                                if (it == "marin") "默认音色" else null)
                        },
                        onSelect = { option ->
                            app.pipo.nativeapp.data.voice.LiveVoicePreferencesStore.update(livePreferences.copy(voice = option.id))
                        }, modifier = Modifier.fillMaxWidth(), fillTriggerWidth = true, scrollable = true,
                    )
                    Text("音色将在下次通话生效。需要当前 OpenAI 账号支持 GPT-Live，通话单独计费。",
                        color = BrowseMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                }
            }
        } else {
            SettingsGroup {
                PipoRow("网易云音乐", account?.nickname ?: "未登录") {
                    PipoButton(if (account == null) "登录" else "退出登录", {
                        if (account == null) nav?.openLogin?.invoke()
                        else perform("已退出网易云音乐") { repository.logout(); PipoGraph.lastPlayback.clear(); PipoGraph.library.invalidate() }
                    })
                }
                PipoRow("QQ 音乐", qqConnection.account?.nickname ?: qqConnection.error ?: "未登录") {
                    PipoButton(if (qqConnection.account == null) "登录" else "退出登录", {
                        if (qqConnection.account == null) nav?.openLogin?.invoke()
                        else perform("已退出 QQ 音乐") { PipoGraph.music.qqTransport.logout() }
                    })
                }
                if (BuildConfig.THREE_CHANNELS) {
                    PipoRow("Apple Music", "使用本机已登录的 App") {
                        PipoButton("连接与授权", { openAppleMusicTest(context) })
                    }
                }
            }
            if (BuildConfig.THREE_CHANNELS) {
                SettingsSectionHeader("搜索渠道")
                SettingsGroup {
                    MusicProviders.searchOptions.forEach { provider ->
                        val checked = provider in settings.searchProviderIds
                        val last = checked && settings.searchProviderIds.size == 1
                        val subtitle = listOfNotNull(
                            "国区曲库，在 Pipo 内控制播放".takeIf { provider == MusicProviders.APPLE },
                            "至少保留一个搜索渠道".takeIf { last },
                        ).joinToString(" · ").ifEmpty { null }
                        PipoToggleRow(
                            title = MusicProviders.fullLabel(provider),
                            subtitle = subtitle,
                            checked = checked,
                            onCheckedChange = { selected ->
                                perform {
                                    repository.updateSettings {
                                        val channels = if (selected) it.searchProviderIds + provider else it.searchProviderIds - provider
                                        if (channels.isEmpty()) return@updateSettings it
                                        val preferred = it.preferredSearchProviderId.takeIf { id -> id in channels }
                                            ?: MusicProviders.searchOptions.first { id -> id in channels }
                                        it.copy(searchProviderIds = channels, preferredSearchProviderId = preferred)
                                    }
                                }
                            },
                            enabled = !busy && !last,
                        )
                    }
                }
            }
            SettingsSectionHeader("播放")
            var roomOpen by rememberSaveable { mutableStateOf(false) }
            if (roomOpen) ListenTogetherDialog(onDismiss = { roomOpen = false })
            SettingsGroup {
                PipoToggleRow(
                    "智能无缝接歌",
                    subtitle = "开启后，准备就绪时在两首歌之间淡入淡出，其余情况按原曲自然换歌",
                    checked = settings.smartSeamlessPlayback,
                    onCheckedChange = { enabled ->
                        perform { repository.updateSettings { it.copy(smartSeamlessPlayback = enabled) } }
                    },
                )
                PipoToggleRow(
                    "允许与其他应用同时播放",
                    subtitle = "开启后，其他应用发声时 Pipo 不会暂停或降低音量；来电、闹钟或断开耳机时仍会暂停",
                    checked = settings.allowConcurrentPlayback,
                    onCheckedChange = { enabled ->
                        perform { repository.updateSettings { it.copy(allowConcurrentPlayback = enabled) } }
                    },
                )
                // 与 Apple Music 安卓版一致：App 内只有这一个开关，选杜比全景声内容，
                // 解码和空间渲染由手机的杜比解码器完成，不依赖系统“空间音频”设置。
                PipoToggleRow(
                    "空间音频（杜比全景声）",
                    subtitle = if (DolbyAtmosPlayback.deviceCanDecode()) {
                        "有杜比全景声版本的歌曲自动播放杜比版，由手机的杜比解码器渲染；需要网易云黑胶 SVIP，更改后从下一首开始生效"
                    } else {
                        "此手机没有杜比解码器，无法播放杜比全景声曲目"
                    },
                    checked = settings.dolbyAtmos,
                    onCheckedChange = { enabled -> perform { repository.updateSettings { it.copy(dolbyAtmos = enabled) } } },
                )
                PipoRow("一起听", onClick = { roomOpen = true }) {
                    ListenTogetherGlyph(color = BrowseMuted)
                }
            }
            SettingsSectionHeader("AI 与偏好")
            SettingsGroup {
                PipoRow(
                    "首选平台",
                    if (BuildConfig.THREE_CHANNELS) "搜索和自动播放优先使用所选平台，找不到同一版本时使用其他渠道"
                    else "搜索时优先显示该平台的歌曲；若只有一个平台开通了会员，则优先该平台",
                ) {
                    val providers = if (BuildConfig.THREE_CHANNELS) {
                        MusicProviders.searchOptions.filter { it in settings.searchProviderIds }
                    } else MusicProviders.nativeSearch
                    PipoDropdown(
                        currentLabel = MusicProviders.label(settings.preferredSearchProviderId),
                        selectedId = settings.preferredSearchProviderId,
                        options = providers.map { PipoDropdownOption(it, MusicProviders.label(it)) },
                        onSelect = { option ->
                            perform {
                                repository.updateSettings {
                                    if (!BuildConfig.THREE_CHANNELS || option.id in it.searchProviderIds) {
                                        it.copy(preferredSearchProviderId = option.id)
                                    } else it
                                }
                            }
                        },
                    )
                }
                PipoRow(
                    title = "音乐口味",
                    subtitle = "查看 Pipo 对你口味的了解",
                    onClick = { nav?.openTaste?.invoke() },
                ) {
                    Icon(Icons.Rounded.ChevronRight, null, tint = BrowseMuted)
                }
                PipoRow(
                    title = "服务商与模型",
                    subtitle = active?.let { if (it.hasKey) "${it.label} · ${it.model}" else "未配置" } ?: "未配置",
                    onClick = { nav?.openAiSettings?.invoke() },
                ) {
                    Icon(Icons.Rounded.ChevronRight, null, tint = BrowseMuted)
                }
                PipoRow("AI 性格", "Pipo 说话的风格") {
                    PipoPersonaDropdown(current = PetPersona.fromId(settings.personaId), onSelect = { persona -> perform { repository.updateSettings { it.copy(personaId = persona.id) } } })
                }
                PipoToggleRow("每日问候", subtitle = "每天首次打开时，Pipo 会在播放页打个招呼", checked = settings.aiNarration, onCheckedChange = { enabled -> perform { repository.updateSettings { it.copy(aiNarration = enabled) } } })
                PipoToggleRow("隐藏 AI 助手悬浮球", checked = settings.hideAiPetOrb, onCheckedChange = { enabled -> perform { repository.updateSettings { it.copy(hideAiPetOrb = enabled) } } })
            }
            McpSettings()
            SettingsSectionHeader("关于你")
            Text("Pipo 选歌和聊天时会参考这些信息", color = BrowseMuted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp))
            UserFactsEditor(repository, account?.userId, qqConnection.account?.id)
            PipoButton("清空 AI 对话记忆", { perform("已清空 AI 对话记忆") { val epoch = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageLifecycle.newConversation(context, clearHistory = true); PetChatStore.clear(epoch); DiagnosticsLogStore.record("ai_pet", "clear_conversation") } }, modifier = Modifier.align(Alignment.End).padding(top = 10.dp))
            SettingsSectionHeader("存储与诊断")
            SettingsGroup {
                PipoRow("音频缓存", "${cacheStats.totalMb} MB / ${cacheStats.maxMb} MB") {
                    PipoButton("清除", { perform("可清理的缓存已清除") { repository.clearAudioCache() } })
                }
                PipoRow(
                    "缓存容量上限",
                    if (cacheStats.auto) "按手机剩余空间调整，当前 ${cacheSizeLabel(cacheStats.maxMb)}" else null,
                ) {
                    PipoDropdown(
                        currentLabel = if (cacheStats.auto) "自动" else cacheSizeLabel(cacheStats.maxMb),
                        selectedId = if (cacheStats.auto) CACHE_SIZE_AUTO_ID else cacheStats.maxMb.toString(),
                        options = listOf(PipoDropdownOption(CACHE_SIZE_AUTO_ID, "自动")) +
                            CACHE_SIZE_OPTIONS_MB.map { PipoDropdownOption(it.toString(), cacheSizeLabel(it)) },
                        onSelect = { option ->
                            val mb = option.id.toLongOrNull() ?: AudioCacheStats.AUTO_MAX_MB
                            perform { repository.setCacheMaxMb(mb) }
                        },
                    )
                }
                PipoRow("诊断日志", "反馈问题时可附上") {
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        PipoButton("复制", { perform { copyDiagnosticsToClipboard(context) } })
                        PipoButton("分享", { perform { shareDiagnosticsTxt(context) } })
                    }
                }
            }
            reply?.let { BrowseNotice(it) }
            if (busy) BrowseNotice("正在处理…")
        }
    }
}

private const val USER_FACTS_MAX_LENGTH = 400
private const val USER_FACTS_SAVE_DELAY_MS = 350L
private val userFactsSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

private class UserFactsDraft(val text: String, val accountGeneration: Long?)

@Composable
private fun McpSettings() {
    val context = LocalContext.current
    val status by LocalMcp.state.collectAsState()
    fun copy(label: String, value: String, sensitive: Boolean = false) {
        val clip = ClipData.newPlainText(label, value)
        if (sensitive) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
        if (android.os.Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context, "${label}已复制", Toast.LENGTH_SHORT).show()
        }
    }

    SettingsSectionHeader("MCP 服务")
    SettingsGroup {
        PipoToggleRow("启用本机 MCP 服务", status.detail, status.enabled, LocalMcp::setEnabled)
        if (status.running) {
            PipoRow("服务名称", "Pipo") {
                PipoButton("复制", { copy("服务名称", "Pipo") })
            }
            PipoRow("服务器 URL", LocalMcp.URL) {
                PipoButton("复制", { copy("服务器 URL", LocalMcp.URL) })
            }
            PipoRow("Auth Token", "Bearer ••••••••") {
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    PipoButton("重置", LocalMcp::resetToken)
                    PipoButton("复制", { LocalMcp.authorizationForCopy()?.let { copy("Auth Token", it, true) } })
                }
            }
            Text(
                "将以上三项填入小爱的 MCP 服务。开启期间会有前台服务通知，系统强行停止后请重新打开 Pipo。持有令牌的本机应用可控制播放、读写收藏、歌单和长期偏好，也可分析音频和编辑混音工程。工具结果会返回给调用方。",
                color = BrowseMuted, fontSize = 13.sp, lineHeight = 19.sp,
            )
        }
    }
}

@Composable
private fun UserFactsEditor(repository: PipoRepository, neteaseId: Long?, qqId: String?) {
    key(repository, neteaseId, qqId) {
        val savedFacts by PipoGraph.userTaste.userFacts.collectAsState()
        val context = LocalContext.current.applicationContext
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val native = repository as? RustBridgeRepository
        val qqConnection = PipoGraph.music.qqTransport.connection
        var draft by remember { mutableStateOf<UserFactsDraft?>(null) }
        var submitted by remember { mutableStateOf<UserFactsDraft?>(null) }
        var failed by remember { mutableStateOf(false) }
        var mounted by remember { mutableStateOf(true) }

        fun submit() {
            val edit = draft ?: return
            if (edit === submitted) return
            submitted = edit
            failed = false
            userFactsSaveScope.launch {
                val saved = try {
                    if (native != null) {
                        native.updateUserFacts(
                            facts = edit.text,
                            generation = checkNotNull(edit.accountGeneration),
                            neteaseId = neteaseId,
                            isQqAccountCurrent = { qqConnection.value.account?.id == qqId },
                            taste = PipoGraph.userTaste,
                        )
                    } else withContext(Dispatchers.IO) {
                        if (repository.account.value?.userId != neteaseId || qqConnection.value.account?.id != qqId) {
                            return@withContext false
                        }
                        PipoGraph.userTaste.updateUserFacts(edit.text)
                        true
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    DiagnosticsLogStore.record("settings", "user_facts_save_failed", mapOf("errorType" to error.javaClass.simpleName))
                    if (draft === edit) {
                        failed = true
                        if (!mounted) Toast.makeText(context, "关于你的信息保存失败", Toast.LENGTH_SHORT).show()
                    }
                    null
                }
                if (submitted === edit) submitted = null
                if (draft === edit && saved != null) draft = null
            }
        }

        LaunchedEffect(draft) {
            if (draft != null) {
                delay(USER_FACTS_SAVE_DELAY_MS)
                submit()
            }
        }
        DisposableEffect(lifecycle) {
            mounted = true
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) submit()
            }
            lifecycle.addObserver(observer)
            onDispose {
                mounted = false
                lifecycle.removeObserver(observer)
                submit()
            }
        }

        val facts = draft?.text ?: savedFacts
        PipoTextField(
            value = facts,
            onValueChange = { value ->
                val text = value.take(USER_FACTS_MAX_LENGTH)
                if (text != facts) {
                    failed = false
                    draft = UserFactsDraft(text, native?.settingsAccountGeneration())
                }
            },
            label = "",
            placeholder = "例如：喜欢 90 年代粤语歌，通勤时不听慢歌",
            singleLine = false,
            minLines = 3,
            maxLines = 6,
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (failed) PipoButton("保存失败，重试", ::submit, modifier = Modifier.padding(end = 8.dp))
            Text("${facts.length} / $USER_FACTS_MAX_LENGTH", color = BrowseMuted, fontSize = 12.sp)
        }
    }
}

private suspend fun copyDiagnosticsToClipboard(context: Context) {
    val text = withContext(Dispatchers.IO) {
        DiagnosticsLogStore.snapshotText(context, maxBytes = 360_000)
    }
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Pipo diagnostic log", text))
    DiagnosticsLogStore.record("diagnostics", "copied", mapOf("chars" to text.length))
    Toast.makeText(context, "诊断日志已复制", Toast.LENGTH_SHORT).show()
}

private suspend fun shareDiagnosticsTxt(context: Context) {
    val file = withContext(Dispatchers.IO) {
        DiagnosticsLogStore.createShareFile(context)
    }
    val uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.diagnostics",
        file,
    )
    DiagnosticsLogStore.record(
        area = "diagnostics",
        event = "share_txt",
        fields = mapOf("bytes" to file.length()),
    )
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Pipo diagnostic log")
        putExtra(Intent.EXTRA_TEXT, "Pipo 诊断日志")
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
        context.startActivity(Intent.createChooser(sendIntent, "分享诊断日志"))
    }.onFailure {
        Toast.makeText(context, "没有可用的分享应用", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
        PipoDivider()
        Text(
            title,
            color = BrowseInk,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
        )
    }
}

@Composable
private fun PipoDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(0.5.dp)
            .background(Color.White.copy(alpha = 0.10f))
    )
}

@Composable
private fun PipoRow(
    title: String,
    subtitle: String? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) {
                val press = remember { MutableInteractionSource() }
                Modifier.clickable(press, LocalIndication.current, role = Role.Button, onClick = onClick)
                    .pipoPressMotion(press)
            } else Modifier)
            .heightIn(min = if (subtitle == null) 64.dp else 76.dp)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = PipoColors.Ink,
                style = TextStyle(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium
                )
            )
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    color = BrowseMuted,
                    style = TextStyle(
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                )
            }
        }
        if (content != null) {
            Spacer(modifier = Modifier.width(16.dp))
            content()
        }
    }
}

@Composable
private fun PipoToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    PipoRow(
        title = title,
        subtitle = subtitle,
    ) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = PipoColors.Mint,
                uncheckedThumbColor = PipoColors.TextDim,
                uncheckedTrackColor = Color(0x14FFFFFF),
                checkedBorderColor = Color.Transparent,
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}

@Composable
private fun PipoButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val press = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .widthIn(min = 48.dp)
            .heightIn(min = 48.dp)
            .clickable(press, LocalIndication.current, role = Role.Button, onClick = onClick)
            .pipoPressMotion(press),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Text(text, color = BrowseMuted, fontSize = 14.sp, fontWeight = FontWeight.Normal)
    }
}

@Composable
private fun SettingsGroup(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), content = content)
}

private fun Modifier.settingsUnderline(highlighted: Boolean = false): Modifier = drawBehind {
    val strokeWidth = (if (highlighted) 1.dp else 0.5.dp).toPx()
    val y = size.height - strokeWidth / 2
    drawLine(
        color = if (highlighted) BrowseInk else Color.White.copy(alpha = 0.14f),
        start = Offset(0f, y),
        end = Offset(size.width, y),
        strokeWidth = strokeWidth,
    )
}


private data class PipoDropdownOption(
    val id: String,
    val label: String,
    val description: String? = null,
)

private const val CACHE_SIZE_AUTO_ID = "auto"
private val CACHE_SIZE_OPTIONS_MB = listOf(1024L, 2048L, 4096L, 8192L)

private fun cacheSizeLabel(mb: Long): String = when {
    mb >= 1024 && mb % 1024 == 0L -> "${mb / 1024} GB"
    mb >= 1024 -> String.format(java.util.Locale.ROOT, "%.1f GB", mb / 1024.0)
    else -> "$mb MB"
}

private fun providerStatusText(provider: AiProviderView): String {
    val keyStatus = if (provider.hasKey) {
        "API Key：${provider.keyPreview ?: "已填写"}"
    } else {
        "未填写 API Key"
    }
    return "$keyStatus · ${provider.model}"
}

private fun reasoningEffortLabel(effort: String): String = when (effort) {
    "default" -> "服务商默认"
    "none" -> "关闭"
    "minimal" -> "最低"
    "enabled" -> "开启"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "超高"
    "max" -> "最高"
    else -> effort
}

private fun mergedModelOptions(
    activeModel: String,
    options: List<ModelOption>,
    includeMissingSelection: Boolean,
): List<PipoDropdownOption> {
    val knownOptions = options.map { option ->
        PipoDropdownOption(
            id = option.id,
            label = option.label,
            description = option.id,
        )
    }
    if (!includeMissingSelection || activeModel.isBlank() || knownOptions.any { it.id == activeModel }) {
        return knownOptions
    }
    return listOf(
        PipoDropdownOption(
            id = activeModel,
            label = activeModel,
            description = "当前自定义模型",
        )
    ) + knownOptions
}

/**
 * 单选下拉：行内显示文字与箭头，独占一行时使用底线。
 * trigger 显示当前项，点开 Popup 在 trigger 正下方对齐右边线弹出选项面板，
 * 选项内 (当前) 项 mint 高亮 + "当前" 角标。Popup 用 PopupPositionProvider 精确对齐，
 * 避免默认 alignment 把弹层贴到右侧外面。
 */
@Composable
private fun PipoDropdown(
    currentLabel: String,
    selectedId: String,
    options: List<PipoDropdownOption>,
    onSelect: (PipoDropdownOption) -> Unit,
    modifier: Modifier = Modifier,
    fillTriggerWidth: Boolean = false,
    scrollable: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    val positionProvider = remember(scrollable) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                // 右边线对齐 anchor 右边线，往下偏 6px 给点缝隙
                val x = (anchorBounds.right - popupContentSize.width).coerceAtLeast(0)
                val below = anchorBounds.bottom + 6
                val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
                val y = if (scrollable && below > maxY) {
                    (anchorBounds.top - popupContentSize.height - 6).coerceIn(0, maxY)
                } else {
                    below
                }
                return IntOffset(x, y)
            }
        }
    }
    Box(modifier = modifier, contentAlignment = Alignment.CenterEnd) {
        Box(
            modifier = (if (fillTriggerWidth) Modifier.fillMaxWidth().settingsUnderline(highlighted = expanded) else Modifier)
                .clickable(enabled = options.isNotEmpty(), role = Role.Button) { expanded = !expanded }
                .heightIn(min = 48.dp)
                .padding(vertical = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = if (fillTriggerWidth) Modifier.fillMaxWidth() else Modifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (fillTriggerWidth) Arrangement.SpaceBetween else Arrangement.Start,
            ) {
                Text(
                    text = currentLabel,
                    color = if (fillTriggerWidth) BrowseInk else BrowseMuted,
                    style = TextStyle(
                        fontSize = if (fillTriggerWidth) 16.sp else 14.sp,
                        fontWeight = FontWeight.Normal,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (fillTriggerWidth) Modifier.weight(1f) else Modifier.widthIn(max = 180.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (expanded) "▴" else "▾",
                    color = BrowseMuted,
                    style = TextStyle(fontSize = 10.sp),
                )
            }
        }
        if (expanded) {
            Popup(
                popupPositionProvider = positionProvider,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = 240.dp, max = 320.dp)
                        .shadow(16.dp, RoundedCornerShape(8.dp))
                        .background(PipoColors.Bg1, RoundedCornerShape(8.dp))
                        .then(if (scrollable) Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()) else Modifier)
                        .padding(vertical = 8.dp),
                ) {
                    options.forEach { option ->
                        val isCurrent = option.id == selectedId
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable {
                                    if (!isCurrent) {
                                        onSelect(option)
                                    }
                                    expanded = false
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = option.label,
                                        color = if (isCurrent) PipoColors.Mint else PipoColors.Ink,
                                        style = TextStyle(
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (isCurrent) {
                                        Text(
                                            text = "当前",
                                            color = PipoColors.Mint,
                                            style = TextStyle(
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.Bold,
                                                letterSpacing = 1.sp,
                                            ),
                                        )
                                    }
                                }
                                option.description?.takeIf { it.isNotBlank() }?.let { description ->
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = description,
                                        color = PipoColors.TextDim,
                                        style = TextStyle(fontSize = 11.sp, lineHeight = 14.sp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PipoPersonaDropdown(
    current: PetPersona,
    onSelect: (PetPersona) -> Unit,
    modifier: Modifier = Modifier,
) {
    PipoDropdown(
        currentLabel = current.label,
        selectedId = current.id,
        options = PetPersona.entries.map { persona ->
            PipoDropdownOption(
                id = persona.id,
                label = persona.label,
                description = persona.description,
            )
        },
        onSelect = { option ->
            PetPersona.entries.firstOrNull { it.id == option.id }?.let(onSelect)
        },
        modifier = modifier,
    )
}

@Composable
private fun PipoTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    placeholder: String? = null,
    minLines: Int = 1,
    maxLines: Int = 1
) {
    var isFocused by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    
    Column(modifier = modifier.fillMaxWidth()) {
        if (label.isNotBlank()) Text(
            text = label,
            color = PipoColors.InkDim,
            style = TextStyle(
                fontSize = 14.sp,
                fontWeight = FontWeight.Normal
            ),
            modifier = Modifier.padding(bottom = 6.dp)
        )
        
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            visualTransformation = visualTransformation,
            textStyle = TextStyle(
                color = PipoColors.Ink,
                fontSize = 16.sp,
                lineHeight = 24.sp
            ),
            cursorBrush = SolidColor(PipoColors.Ink),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusChanged { isFocused = it.isFocused }
                .heightIn(min = 56.dp)
                .settingsUnderline(highlighted = isFocused)
                .padding(vertical = 16.dp),
            decorationBox = { innerTextField ->
                Box(modifier = Modifier.fillMaxWidth()) {
                    if (value.isEmpty() && placeholder != null) {
                        Text(
                            text = placeholder,
                            color = PipoColors.TextDim,
                            style = TextStyle(
                                fontSize = 16.sp,
                                lineHeight = 24.sp
                            )
                        )
                    }
                    innerTextField()
                }
            }
        )
    }
}
