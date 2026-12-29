package app.pipo.nativeapp.playback

import android.os.SystemClock
import android.util.LruCache
import app.pipo.nativeapp.BuildConfig
import app.pipo.nativeapp.DiagnosticsLogStore
import app.pipo.nativeapp.data.MusicCatalog
import app.pipo.nativeapp.data.MusicProviders
import app.pipo.nativeapp.data.MusicSourceRef
import app.pipo.nativeapp.data.NativeSongUrl
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.QqStreamQuality
import app.pipo.nativeapp.data.dj.DjMode
import app.pipo.nativeapp.data.dj.station.DjStationResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal fun verifiedMixtapeAudioTrack(trackId: String): NativeTrack? =
    DjMode.current()?.stationId?.let { PipoGraph.djStations.byId(it)?.verifiedAudioTrack(trackId) }

internal fun isPlayingChatWorkbench(): Boolean =
    DjMode.current()?.stationId?.let { PipoGraph.djStations.byId(it)?.chatWorkbench } == true

internal class PlaybackUrlResolver(
    private val repository: PipoRepository,
    private val music: MusicCatalog,
    /** 每次解析时取当前档位链：杜比全景声开关变化后下一次解析立即生效。 */
    private val streamLevelFallbacks: () -> List<String>,
    private val streamUrlTimeoutMs: Long,
    private val verifiedTrack: (String) -> NativeTrack? = { null },
    private val allowVerifiedTrackFallback: () -> Boolean = { false },
) {
    private data class ExistingQualityProbe(val accountKey: String?, val cacheKey: String, val firstLevel: String)
    private data class ExistingQualityProbeResult(val startedAt: Long, val upgraded: ResolvedPlaybackUrl? = null)

    private val existingQualityProbes by lazy { LruCache<ExistingQualityProbe, ExistingQualityProbeResult>(256) }

    data class ResolvedPlaybackUrl(
        val url: String,
        val cacheKey: String,
        val source: MusicSourceRef? = null,
        val isTrial: Boolean = false,
    ) {
        fun applyTo(track: NativeTrack): NativeTrack {
            val knownSource = source == null || source.key == track.musicSource?.key ||
                track.alternateSources.any { it.key == source.key }
            val alternates = when {
                source == null -> track.alternateSources
                !knownSource -> emptyList()
                else -> (track.alternateSources + listOfNotNull(track.musicSource))
                    .filter { it.key != source.key }.distinctBy(MusicSourceRef::key)
            }
            return track.copy(
                neteaseId = if (source != null) source.neteaseId else track.neteaseId,
                sourceRef = source ?: track.sourceRef,
                recordingId = track.recordingId.takeIf { knownSource },
                alternateSources = alternates,
                streamUrl = url,
                streamCacheKey = cacheKey,
            )
        }
    }

    suspend fun fetchPlayable(id: Long): ResolvedPlaybackUrl? {
        verifiedTrack(id.toString())?.let { return fetchPinnedPlayable(it) }
        var attemptedLevels = 0
        var fullFallback: ResolvedPlaybackUrl? = null
        var trialFallback: ResolvedPlaybackUrl? = null
        val levels = streamLevelFallbacks()
        val probeHigher = prefersHighestOriginal(levels)
        for (level in StreamLevelMemory.filter(id, levels)) {
            if (fullFallback?.canImproveAtNeteaseLevel(level) == false) break
            attemptedLevels += 1
            val songUrl = withTimeoutOrNull(streamUrlTimeoutMs) {
                try {
                    repository.songUrls(listOf(id), level).firstOrNull { it.id == id }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
            val url = songUrl?.url?.takeIf { it.isNotBlank() }
            if (!url.isNullOrBlank() && PlaybackStreamLevels.accepts(level, songUrl.level)) {
                val resolved = neteaseResolved(songUrl, url, requestedLevel = level)
                if (!songUrl.isTrial) {
                    if (fullFallback?.canImproveAtNeteaseLevel(songUrl.level) == false) continue
                    if (!probeHigher || !resolved.canImproveAtNeteaseLevel(level)) return resolved
                    fullFallback = resolved
                    continue
                }
                if (trialFallback == null) trialFallback = resolved
            } else {
                // 有响应但不是这档（无此版本或无权限）：记住，下次不再为它发这档请求。
                if (songUrl != null) StreamLevelMemory.recordMissing(id, level)
                if (level == PlaybackStreamLevels.DOLBY) {
                    DiagnosticsLogStore.record(
                        area = "playback",
                        event = "dolby_level_empty",
                        fields = mapOf("neteaseId" to id, "hasResponse" to (songUrl != null), "actualLevel" to songUrl?.level),
                    )
                }
            }
        }
        if (fullFallback != null) return fullFallback
        if (trialFallback != null) return trialFallback
        DiagnosticsLogStore.record(
            area = "playback",
            event = "playable_url_empty",
            fields = mapOf(
                "neteaseId" to id,
                "attemptedLevels" to attemptedLevels,
                "timeoutMs" to streamUrlTimeoutMs,
            ),
        )
        return null
    }

    suspend fun fetchPlayableUrl(id: Long): String? = fetchPlayable(id)?.url

    /** Prefer the sole subscribed provider among explicitly confirmed versions of this recording. */
    suspend fun fetchPlayable(track: NativeTrack): ResolvedPlaybackUrl? = fetchPlayable(track, probeDowngrades = true)

    private suspend fun fetchPlayable(track: NativeTrack, probeDowngrades: Boolean): ResolvedPlaybackUrl? {
        verifiedTrack(track.id)?.let { return fetchPinnedPlayable(it, probeDowngrades) }
        return fetchUnpinnedPlayable(track, probeDowngrades)
    }

    private suspend fun fetchPinnedPlayable(pinned: NativeTrack, probeDowngrades: Boolean = true): ResolvedPlaybackUrl? {
        val allowFallback = allowVerifiedTrackFallback()
        return refreshVerifiedTrack(pinned) ?: if (allowFallback) fetchUnpinnedPlayable(pinned, probeDowngrades) else null
    }

    private suspend fun fetchUnpinnedPlayable(track: NativeTrack, probeDowngrades: Boolean): ResolvedPlaybackUrl? {
        if (track.musicSource?.providerId == MusicProviders.APPLE) return null
        val preferred = if (BuildConfig.THREE_CHANNELS) repository.settings.value.preferredSearchProviderId
            else music.subscriptionPreferredProviderId()
        val sources = buildList {
            track.musicSource?.let(::add)
            track.alternateSources.forEach(::add)
        }.distinctBy(MusicSourceRef::key).sortedBy { if (it.providerId == preferred) 0 else 1 }
        if (sources.isEmpty()) return null

        val resolved = resolveSources(track, sources, probeDowngrades = probeDowngrades)
        if (resolved != null && !resolved.isTrial) return resolved
        resolveFullFallback(track, sources, probeDowngrades)?.let { return it }
        return resolved
    }

    /** 签名失效只刷新已校验的录音与档位。同一首歌的其它文件不能沿用原来的分轨。 */
    internal suspend fun refreshVerifiedTrack(track: NativeTrack): ResolvedPlaybackUrl? {
        val source = track.musicSource ?: return null
        val key = track.streamCacheKey ?: return null
        val exactLevel = PlaybackStreamLevels.levelFromCacheKey(key)
        val levels = if (exactLevel != null) listOf(exactLevel) else {
            PlaybackStreamLevels.forProvider(source.providerId, DjStationResolver.STREAM_LEVELS)
        }
        for (level in levels) {
            val audio = withTimeoutOrNull(streamUrlTimeoutMs) {
                try {
                    music.resolveAudio(track, level)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            }
            if (audio != null && !audio.isTrial && audio.cacheKey == key && audio.url.isNotBlank()) {
                return ResolvedPlaybackUrl(audio.url, key, source)
            }
        }
        DiagnosticsLogStore.record(
            area = "playback",
            event = "mixtape_verified_source_unavailable",
            fields = mapOf("trackId" to track.id, "sourceKey" to source.key, "cacheKey" to key),
        )
        return null
    }

    fun canResolveRecoveryRendition(track: NativeTrack, lower: Boolean): Boolean {
        if (!BuildConfig.THREE_CHANNELS || track.studioPlayback != null || hasTrialStream(track) ||
            verifiedTrack(track.id) != null
        ) return false
        val source = track.musicSource ?: return false
        val cacheKey = track.streamCacheKey ?: return false
        return PlaybackStreamLevels.recoveryLevels(source.providerId, cacheKey, lower).isNotEmpty()
    }

    suspend fun fetchRecoveryRendition(track: NativeTrack, lower: Boolean): ResolvedPlaybackUrl? {
        if (!canResolveRecoveryRendition(track, lower)) return null
        val source = track.musicSource ?: return null
        val cacheKey = track.streamCacheKey ?: return null
        val levels = PlaybackStreamLevels.recoveryLevels(source.providerId, cacheKey, lower)
        var fallback: ResolvedPlaybackUrl? = null
        return withTimeoutOrNull(streamUrlTimeoutMs) {
            for (level in levels) {
                if (fallback?.canImproveAtNeteaseLevel(level) == false) break
                val audio = withTimeoutOrNull(if (lower) RECOVERY_LEVEL_TIMEOUT_MS else streamUrlTimeoutMs) {
                    try {
                        music.resolveAudio(track, level)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                } ?: continue
                if (audio.isTrial || audio.url.isBlank() || audio.cacheKey.isBlank() ||
                    !PlaybackStreamLevels.accepts(level, audio.quality)
                ) continue
                val resolved = ResolvedPlaybackUrl(audio.url, audio.cacheKey, source)
                if (source.providerId == MusicProviders.QQ) {
                    if (audio.quality == QqStreamQuality.forLevel(level)) return@withTimeoutOrNull resolved
                    continue
                }
                val actualLevel = PlaybackStreamLevels.levelFromCacheKey(audio.cacheKey)
                if (actualLevel == level) return@withTimeoutOrNull resolved
                if (lower && actualLevel in levels && resolved.canImproveAtNeteaseLevel(level) &&
                    fallback?.canImproveAtNeteaseLevel(actualLevel) != false
                ) {
                    fallback = resolved
                }
            }
            fallback
        } ?: fallback
    }

    private suspend fun resolveVerifiedTrack(
        track: NativeTrack,
        verified: NativeTrack,
        probeDowngrades: Boolean = true,
    ): NativeTrack? {
        if (track.streamCacheKey == verified.streamCacheKey && track.streamUrl.isNotBlank()) return track
        return fetchPinnedPlayable(verified, probeDowngrades)?.applyTo(verified)
    }

    /**
     * The current sources gave only a trial or nothing. Try the user's own cloud copy first,
     * then the same song on another signed-in provider. A trial is never chosen here.
     */
    private suspend fun resolveFullFallback(
        track: NativeTrack,
        attemptedSources: List<MusicSourceRef> = listOfNotNull(track.musicSource),
        probeDowngrades: Boolean = true,
    ): ResolvedPlaybackUrl? {
        val attemptedKeys = attemptedSources.mapTo(hashSetOf(), MusicSourceRef::key)
        for ((event, lookup) in listOf<Pair<String, suspend () -> List<NativeTrack>>>(
            "cloud_full_source_selected" to { music.cloudPlaybackCandidates(track) },
            "cross_provider_full_source_selected" to { music.crossProviderPlaybackCandidates(track) },
        )) {
            val candidates = try {
                lookup()
            } catch (error: CancellationException) {
                // A lookup timeout must not abandon the next fallback or the caller.
                currentCoroutineContext().ensureActive()
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            val sources = candidates.mapNotNull(NativeTrack::musicSource)
                .distinctBy(MusicSourceRef::key).filter { it.key !in attemptedKeys }
            if (sources.isEmpty()) continue
            attemptedKeys += sources.map(MusicSourceRef::key)
            resolveSources(track, sources, probeDowngrades = probeDowngrades)?.takeUnless { it.isTrial }?.let {
                DiagnosticsLogStore.record(
                    area = "playback", event = event,
                    fields = mapOf("requestedSource" to track.sourceKey, "fallbackSource" to it.source?.key),
                )
                return it
            }
        }
        return null
    }

    private suspend fun resolveSources(
        track: NativeTrack,
        sources: List<MusicSourceRef>,
        levelFallbacks: List<String>? = null,
        probeDowngrades: Boolean = true,
    ): ResolvedPlaybackUrl? {
        var attemptedLevels = 0
        var trialFallback: ResolvedPlaybackUrl? = null
        for (source in sources) {
            val sourceTrack = track.copy(
                neteaseId = source.neteaseId,
                sourceRef = source,
                streamUrl = "",
                streamCacheKey = null,
                alternateSources = emptyList(),
            )
            val neteaseId = source.neteaseId.takeIf { source.providerId == MusicProviders.NETEASE }
            val requestedLevels = levelFallbacks ?: streamLevelFallbacks()
            val probeHigher = probeDowngrades && neteaseId != null && prefersHighestOriginal(requestedLevels)
            val levels = StreamLevelMemory.filter(
                neteaseId, PlaybackStreamLevels.forProvider(source.providerId, requestedLevels),
            )
            var fullFallback: ResolvedPlaybackUrl? = null
            for (level in levels) {
                if (fullFallback?.canImproveAtNeteaseLevel(level) == false) break
                attemptedLevels += 1
                val audio = withTimeoutOrNull(streamUrlTimeoutMs) {
                    try {
                        music.resolveAudio(sourceTrack, level)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                }
                if (level == PlaybackStreamLevels.DOLBY && source.providerId == MusicProviders.NETEASE) {
                    // 多平台路径的杜比请求也要看得见：actualLevel 不是 dolby 说明服务端降档。
                    DiagnosticsLogStore.record(
                        area = "playback",
                        event = "dolby_level_resolved",
                        fields = mapOf(
                            "sourceKey" to source.key,
                            "requestedLevel" to level,
                            "actualLevel" to audio?.quality,
                            "hasUrl" to (audio?.url?.isNotBlank() == true),
                            "isTrial" to audio?.isTrial,
                        ),
                    )
                }
                if (neteaseId != null && audio != null && !PlaybackStreamLevels.accepts(level, audio.quality)) {
                    StreamLevelMemory.recordMissing(neteaseId, level)
                }
                if (audio?.url?.isNotBlank() == true && audio.cacheKey.isNotBlank() &&
                    PlaybackStreamLevels.accepts(level, audio.quality)
                ) {
                    val resolved = ResolvedPlaybackUrl(
                        url = audio.url, cacheKey = audio.cacheKey, source = source, isTrial = audio.isTrial,
                    )
                    if (!audio.isTrial) {
                        if (fullFallback?.canImproveAtNeteaseLevel(audio.quality) == false) continue
                        if (!probeHigher || !resolved.canImproveAtNeteaseLevel(level)) return resolved
                        fullFallback = resolved
                        continue
                    }
                    if (trialFallback == null) trialFallback = resolved
                }
            }
            if (fullFallback != null) return fullFallback
        }
        if (trialFallback != null) return trialFallback
        DiagnosticsLogStore.record(
            area = "playback",
            event = "playable_source_empty",
            fields = mapOf(
                "sourceKey" to track.sourceKey,
                "provider" to track.musicSource?.providerId,
                "attemptedLevels" to attemptedLevels,
                "timeoutMs" to streamUrlTimeoutMs,
            ),
        )
        return null
    }

    /** Mixed playback owns provider ordering. Resolve just this candidate, never a preview. */
    suspend fun resolveSelectedSource(track: NativeTrack): NativeTrack? {
        val source = track.musicSource?.takeIf { it.providerId in MusicProviders.nativeSearch } ?: return null
        val result = resolveSources(track, listOf(source))
        if (result != null && !result.isTrial && result.url.isNotBlank()) return result.applyTo(track)
        return track.takeIf { it.streamUrl.isNotBlank() && !hasTrialStream(it) }
    }

    suspend fun resolveSinglePlayable(track: NativeTrack): NativeTrack? = resolveSinglePlayable(track, upgradeExisting = true)

    private suspend fun resolveSinglePlayable(
        track: NativeTrack,
        upgradeExisting: Boolean,
        probeDowngrades: Boolean = true,
    ): NativeTrack? {
        verifiedTrack(track.id)?.let { return resolveVerifiedTrack(track, it, probeDowngrades) }
        if (track.streamUrl.isNotBlank() && !hasTrialStream(track) && !shouldPreferAlternate(track)) {
            return if (upgradeExisting) upgradeExistingFullStream(track) else track
        }
        val resolved = fetchPlayable(track, probeDowngrades) ?: return track.takeIf { it.streamUrl.isNotBlank() }
        return track.withResolvedSource(resolved)
    }

    private suspend fun upgradeExistingFullStream(track: NativeTrack): NativeTrack {
        if (!BuildConfig.THREE_CHANNELS || track.studioPlayback != null) return track
        val source = track.musicSource ?: return track
        val key = track.streamCacheKey ?: return track
        val levels = streamLevelFallbacks()
        if (!prefersHighestOriginal(levels)) return track
        val aboveCurrent = when (source.providerId) {
            MusicProviders.NETEASE -> {
                val currentLevel = PlaybackStreamLevels.levelFromCacheKey(key)
                levels.filter { PlaybackStreamLevels.isLowerNeteaseLevel(currentLevel, it) }
            }
            MusicProviders.QQ -> {
                val prefix = key.split(':').takeIf { it.firstOrNull() == MusicProviders.QQ }?.getOrNull(2)
                levels.filter { level ->
                    val quality = QqStreamQuality.forLevel(level)
                    when (prefix) {
                        "M800" -> quality == "flac"
                        "M500", "C400" -> quality == "flac" || quality == "320"
                        else -> false
                    }
                }
            }
            else -> emptyList()
        }
        val firstLevel = aboveCurrent.firstOrNull() ?: return track
        val probe = ExistingQualityProbe(music.accountKeyFor(source.providerId), key, firstLevel)
        val now = SystemClock.elapsedRealtime()
        val attempt = ExistingQualityProbeResult(now)
        synchronized(existingQualityProbes) {
            val previous = existingQualityProbes.get(probe)
            if (previous != null && now - previous.startedAt < streamUrlTimeoutMs) {
                return previous.upgraded?.let { track.withResolvedSource(it) } ?: track
            }
            existingQualityProbes.put(probe, attempt)
        }

        val upgraded = withTimeoutOrNull(streamUrlTimeoutMs) {
            resolveSources(track, listOf(source), aboveCurrent)
        } ?: return track
        if (upgraded.isTrial || PlaybackStreamLevels.rank(upgraded.cacheKey) <= PlaybackStreamLevels.rank(key)) return track
        synchronized(existingQualityProbes) {
            if (existingQualityProbes.get(probe) === attempt) {
                existingQualityProbes.put(probe, attempt.copy(upgraded = upgraded))
            }
        }
        return track.withResolvedSource(upgraded)
    }

    suspend fun resolveFirstPlayable(
        candidates: List<NativeTrack>,
        scanLimit: Int,
    ): NativeTrack? {
        candidates.take(scanLimit).forEach { track ->
            resolveSinglePlayable(track, upgradeExisting = false)?.let { return it }
        }
        return null
    }

    suspend fun resolveResumptionAnchor(queue: List<NativeTrack>, startIndex: Int): Pair<Int, NativeTrack>? {
        suspend fun resolve(index: Int): Pair<Int, NativeTrack>? = withTimeoutOrNull(RESUMPTION_TRACK_TIMEOUT_MS) {
            // 已拿到完整地址就保住恢复锚点，避免额外探档耗尽恢复时限。
            resolveSinglePlayable(queue[index], upgradeExisting = false, probeDowngrades = false)
                ?.takeIf { it.streamUrl.isNotBlank() }?.let { index to it }
        }

        resolve(startIndex)?.let { return it }
        val nearby = queue.indices.filter { it != startIndex }
            .sortedWith(compareBy<Int>({ kotlin.math.abs(it - startIndex) }, { it < startIndex }))
        for (chunk in nearby.chunked(SOURCE_RESOLVE_CONCURRENCY)) {
            val playable = coroutineScope {
                val attempts = chunk.map { index -> async { resolve(index) } }
                try {
                    attempts.firstNotNullOfOrNull { it.await() }
                } finally {
                    attempts.forEach { it.cancel() }
                }
            }
            if (playable != null) return playable
        }
        return null
    }

    suspend fun resolvePlayableQueue(queue: List<NativeTrack>): List<NativeTrack> {
        val verified = queue.mapNotNull { track -> verifiedTrack(track.id)?.let { track.id to it } }.toMap()
        val missingIds = queue.mapNotNull { track ->
            if (track.id !in verified && track.streamUrl.isBlank() && track.musicSource?.providerId == MusicProviders.NETEASE &&
                !shouldPreferAlternate(track)) {
                track.neteaseId
            } else {
                null
            }
        }.distinct()

        val urls = HashMap<Long, ResolvedPlaybackUrl>()
        val trialUrls = HashMap<Long, ResolvedPlaybackUrl>()
        var unresolved = missingIds
        val levels = streamLevelFallbacks()
        val probeHigher = prefersHighestOriginal(levels)
        for (level in levels) {
            // 已知没有这档的歌不再请求（节省直链请求）；它们留在 unresolved 等下一档。
            val eligible = unresolved.filter { id ->
                StreamLevelMemory.mayHave(id, level) && urls[id]?.canImproveAtNeteaseLevel(level) != false
            }
            for (chunk in eligible.chunked(50)) {
                withTimeoutOrNull(streamUrlTimeoutMs) {
                    try {
                        repository.songUrls(chunk, level)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                }?.forEach { u ->
                    if (!PlaybackStreamLevels.accepts(level, u.level)) {
                        StreamLevelMemory.recordMissing(u.id, level)
                        return@forEach
                    }
                    u.url?.takeIf { it.isNotBlank() }?.let { url ->
                        val resolved = neteaseResolved(u, url, requestedLevel = level)
                        if (u.isTrial) {
                            trialUrls.putIfAbsent(u.id, resolved)
                        } else if (!probeHigher || urls[u.id]?.canImproveAtNeteaseLevel(u.level) != false) {
                            urls[u.id] = resolved
                        }
                    }
                }
            }
            unresolved = unresolved.filter { id ->
                val full = urls[id]
                full == null || (probeHigher && full.canImproveAtNeteaseLevel(level))
            }
            if (unresolved.isEmpty()) break
        }
        unresolved = unresolved.filter { it !in urls }
        if (unresolved.isNotEmpty()) {
            DiagnosticsLogStore.record(
                area = "playback",
                event = "playable_queue_partial",
                fields = mapOf(
                    "missingCount" to missingIds.size,
                    "resolvedCount" to urls.size,
                    "unresolvedCount" to unresolved.size,
                    "attemptedLevels" to levels.size,
                    "timeoutMs" to streamUrlTimeoutMs,
                ),
            )
        }

        val sourceCandidates = queue.mapIndexedNotNull { index, track ->
            if (track.id in verified) return@mapIndexedNotNull index to track
            val hasBatchResolution = track.neteaseId?.let(urls::containsKey) == true
            if (track.canResolveAudio && (shouldPreferAlternate(track) || hasTrialStream(track) ||
                (track.streamUrl.isBlank() && !hasBatchResolution))
            ) {
                index to track
            } else {
                null
            }
        }
        val sourceResolved = HashMap<Int, NativeTrack>()
        for (chunk in sourceCandidates.chunked(SOURCE_RESOLVE_CONCURRENCY)) {
            coroutineScope {
                chunk.map { (index, track) ->
                    async {
                        // The batch already tried every quality. Look for a full version before
                        // accepting its trial URL, without repeating those public requests.
                        val pinned = verified[track.id]
                        val resolved = if (pinned != null) {
                            resolveVerifiedTrack(track, pinned) ?: pinned.copy(streamUrl = "")
                        } else if (track.neteaseId in missingIds && track.alternateSources.isEmpty()) {
                            resolveFullFallback(track)?.let { track.withResolvedSource(it) }
                        } else {
                            resolveSinglePlayable(track, upgradeExisting = false)
                        }
                        index to (resolved ?: track)
                    }
                }.awaitAll()
            }.forEach { (index, track) ->
                sourceResolved[index] = track
            }
        }

        return queue.mapIndexed { index, track ->
            if (track.id in verified) return@mapIndexed sourceResolved.getValue(index)
            val resolved = track.neteaseId?.let { urls[it] ?: trialUrls[it] }
            val sourceTrack = sourceResolved[index]
            when {
                sourceTrack?.streamUrl?.isNotBlank() == true -> sourceTrack
                track.streamUrl.isBlank() && resolved != null -> track.withResolvedSource(resolved)
                else -> track
            }
        }
    }

    private fun shouldPreferAlternate(track: NativeTrack): Boolean {
        val preferred = if (BuildConfig.THREE_CHANNELS) repository.settings.value.preferredSearchProviderId
            else music.subscriptionPreferredProviderId() ?: return false
        return track.musicSource?.providerId != preferred && track.alternateSources.any { it.providerId == preferred }
    }

    private fun hasTrialStream(track: NativeTrack): Boolean = track.streamCacheKey?.endsWith(":trial") == true

    private fun prefersHighestOriginal(levels: List<String>): Boolean = BuildConfig.THREE_CHANNELS && PlaybackStreamLevels.HI_RES in levels

    private fun ResolvedPlaybackUrl.canImproveAtNeteaseLevel(level: String?): Boolean =
        PlaybackStreamLevels.isLowerNeteaseLevel(PlaybackStreamLevels.levelFromCacheKey(cacheKey), level)

    /**
     * 网易云直链 → 播放结果。缓存键用服务端实际给出的档位：请求杜比而歌曲没有杜比版时
     * 服务端自动降档，不能把降档后的文件标成杜比。
     */
    private fun neteaseResolved(songUrl: NativeSongUrl, url: String, requestedLevel: String): ResolvedPlaybackUrl {
        val actualLevel = songUrl.level?.takeIf { it.isNotBlank() } ?: requestedLevel
        if (requestedLevel == PlaybackStreamLevels.DOLBY || actualLevel == PlaybackStreamLevels.DOLBY) {
            // 请求了杜比档位就记一条：actualLevel 不是 dolby 说明服务端降档（无杜比版或无权限）。
            DiagnosticsLogStore.record(
                area = "playback",
                event = "dolby_level_resolved",
                fields = mapOf(
                    "neteaseId" to songUrl.id,
                    "requestedLevel" to requestedLevel,
                    "actualLevel" to actualLevel,
                    "type" to songUrl.fileType,
                    "encodeType" to songUrl.encodeType,
                    "bitrate" to songUrl.bitrate,
                    "sizeBytes" to songUrl.sizeBytes,
                    "isTrial" to songUrl.isTrial,
                ),
            )
        }
        return ResolvedPlaybackUrl(
            url = url,
            cacheKey = PlaybackCacheKeys.resolvedNetease(
                id = songUrl.id,
                level = actualLevel,
                bitrate = songUrl.bitrate,
                sizeBytes = songUrl.sizeBytes,
                isTrial = songUrl.isTrial,
            ),
            source = MusicSourceRef(MusicProviders.NETEASE, songUrl.id.toString()),
            isTrial = songUrl.isTrial,
        )
    }

    private fun NativeTrack.withResolvedSource(resolved: ResolvedPlaybackUrl): NativeTrack = resolved.applyTo(this)

    private companion object {
        const val RECOVERY_LEVEL_TIMEOUT_MS = 4_000L
        const val RESUMPTION_TRACK_TIMEOUT_MS = 5_000L
        const val SOURCE_RESOLVE_CONCURRENCY = 4
    }
}
