package app.pipo.nativeapp.playback.transition

import app.pipo.nativeapp.data.LyricVocalMap
import app.pipo.nativeapp.data.TrackStructure
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 智能切歌规划器：在“上一首出点 × 下一首入点 × 风格 × 小节数”里搜最像同一首歌的接法。
 *
 * 借鉴 Apple AutoMix 的 regionPair/风格目录/降级梯，并在三处更进一步：
 *  - 局部和声：比较重叠段与衔接小节的 chroma，而不只比较整曲调性；
 *  - 歌词驱动：用逐字/逐行时间轴判断最后一句何时唱完、第一句何时开口，让下一首像“下一句”；
 *  - 跳过代价：允许跳过冗长尾奏/前奏，但跳过人声代价极高。
 *
 * 所有时间为源音频坐标毫秒；规划器是纯函数，无 Android 依赖。
 */
object TransitionPlanner {

    class Track(
        val id: String,
        val structure: TrackStructure,
        val vocals: LyricVocalMap?,
        /** 队列条目的头裁剪（源坐标），下一首不能早于它进入。 */
        val clipStartMs: Long,
        /** 队列条目的尾裁剪终点（源坐标）；null = 播到源结尾。 */
        val clipEndMs: Long?,
        /** 全曲重复出现的歌词行区间（源坐标）；DJ 用它找副歌。null = 没有歌词文本。 */
        val repeatedLyrics: List<Pair<Long, Long>>? = null,
        /** 整首歌有多“燃”（[TrackEnergy.song]，0..1）；null = 没有特征，DJ 能量衔接只看段落相对强度。 */
        val energy: Double? = null,
    )

    class Input(
        val outgoing: Track,
        val incoming: Track,
        val styles: List<TransitionStyle>,
        val engines: Set<StyleEngine>,
        val recentStyleIds: List<String>,
        val styleBias: Map<String, Float>,
        val profile: Profile = Profile.Normal,
        /** 上一首这次实际从哪里开始播（源坐标；DJ 从副歌进时不是 0），用于最短播放时长。 */
        val outgoingPlayedFromMs: Long? = null,
        /** 规划时上一首的播放位置（源坐标）；出点不能落在已经播过的地方。 */
        val outgoingPositionMs: Long? = null,
        /** 渲染走单播放器拼接：能执行 DJ 专用风格、移调和过渡后的速度/音高回归。 */
        val djRender: Boolean = false,
        /** 允许一听就知道被处理过的接法（回声冻结、循环滚动、刹车、倒带、硬切、循环床）；默认只用自然的接法。 */
        val allowObviousFx: Boolean = false,
        /** AI 读歌给的“唱完这句之后送出”位置（上一首源坐标）：可行出点里离它一小节内的加分。 */
        val preferredExitMs: List<Long> = emptyList(),
        /** AI 读歌给的“从这句进”位置（下一首源坐标）：入点落在它前两小节内的加分。 */
        val preferredEntryMs: List<Long> = emptyList(),
        /** false = 这对歌的对拍相位在干跑里对不上，重新规划时一律不变速对拍。 */
        val allowBeatmatch: Boolean = true,
        /** 构建器会给融合接缝分离伴奏（上一首尾段、下一首换低音前只出伴奏）：句边硬约束只看分离后还听得到的人声。 */
        val stemsAvailable: Boolean = false,
        /** 还能做 4 轨分离（drums / bass / other 模型都在）：分层交接风格才成立。 */
        val stemLayersAvailable: Boolean = false,
        /**
         * 否决候选的原因计数（Mixtape 构建器用它解释“这两首为什么接不顺”，再交给 AI 补歌 / 评审）；
         * null = 不统计。规划器是纯函数，这个表只由调用方读。
         */
        val rejections: MutableMap<String, Int>? = null,
        /** [preferredExitMs] / [preferredEntryMs] 加分的倍数：接缝评审给的修复位置用大倍数在可行候选里强力偏向那句；默认 1.0。 */
        val preferredCueWeight: Double = 1.0,
        /** 可用单播放器拼接：上一首在切点结束，重叠段烘焙进文件。 */
        val spliceRender: Boolean = false,
    )

    /**
     * Dj：整场 DJ set 的接法。重叠长度按配对给（两边都没人声才允许长重叠，有人声 ≤8 小节/15s），
     * 两路主唱同时唱超过 1 小节直接否决，下一首贴着上一首无人声尾奏开唱加分，人声附近变速上限 4%。
     *
     * 片段编排：接得好优先于放完整。有歌词时间轴的歌，出点可提前到末声前约 110s 的段落/乐句边界
     * （如最后一遍副歌唱完），入点可越过前奏和主歌直接进副歌；切点必须落在两句歌词之间，
     * 每首至少播放 60s。没有歌词的歌人声位置不可靠，只用常规窗口。
     *
     * 真 DJ 混音（[Input.djRender] = 拼接渲染可用时）：优先 DJ 专用风格（对拍长融合/低频交换、共振扫频、
     * 回声冻结、循环滚动、刹车、倒带、一拍硬切、唱机式融合）；对拍只要求拍点可靠（不再要求强拍置信度），
     * 速度差 ≤8%（接缝附近有人声 ≤4%，超出走半/倍拍或不对拍的切法），下一首在重叠段内对齐上一首的速度、之后若干小节回到原速；
     * 低频交换/落拍等事件锚在下一首的段落/乐句起点（[Plan.eventAnchorT]），不是重叠进度的固定位置；
     * 调性不合时下一首在重叠段内移 ±1–2 个半音做和声混音，再滑回原调；对拍长融合可到 32 小节（≤48s）。
     */
    enum class Profile { Normal, Dj }

    /** Render：Rust 预渲染（可变速对拍/混响）；PhraseRealtime：双播放器且对相位；BlendRealtime：双播放器不对拍。 */
    enum class Mode { Render, PhraseRealtime, BlendRealtime }

    class Plan(
        val mode: Mode,
        val style: TransitionStyle,
        /** 过渡起点 t=0 时上一首的源位置。 */
        val outgoingStartMs: Long,
        /** 过渡终点：上一首在混音里最后被听到（或输入被切断）的源位置。 */
        val outgoingEndMs: Long,
        /** 下一首从这里进入（t=0）。 */
        val incomingStartMs: Long,
        val durationMs: Long,
        val bars: Int,
        /** 下一首相对上一首的速度比（已折算半拍/倍拍）；null = 不对拍。 */
        val tempoRatio: Double?,
        /** 主播放器接管下一首的过渡进度：上一首此时已基本听不见。 */
        val handoffT: Float,
        val score: Double,
        val reasons: List<String>,
        val diagnostics: Map<String, Any?>,
        /** DJ 和声混音：下一首在重叠段内移调的半音数（拼接渲染在回归段内滑回 0）。 */
        val incomingPitchSemitones: Int = 0,
        /** DJ：重叠后下一首从对齐速度/移过的调回到原速原调用的时长；0 = 不需要。 */
        val incomingRecoveryMs: Long = 0L,
        /** Mixtape：电台构建时分离好的伴奏轨（上一首 / 下一首），渲染时替代原声；null = 原声。 */
        val outgoingStem: StemRef? = null,
        val incomingStem: StemRef? = null,
        /**
         * DJ 事件锚点：风格里名义锚点（低频交换、落拍）实际应落在过渡进度的这个位置，
         * 即下一首入点之后第一个段落/乐句起点；渲染据此重映射自动化进度。null = 按风格原样。
         */
        val eventAnchorT: Float? = null,
        /** Mixtape：这个计划的句边约束依赖人声分离（上一首尾段 / 下一首换低音前的人声会被伴奏替掉），伴奏做不出就不能按它播。 */
        val needsStems: Boolean = false,
        /** 上一首的人声最后被听到的源位置（分离时 = 伴奏接管点，否则 = 过渡终点）：接缝评审据此找“唱到哪句”。 */
        val outgoingVocalEndMs: Long = outgoingEndMs,
        /** 下一首的人声从这里起能被听到（分离时 = 换声点，否则 = 入点）：接缝评审据此找“从哪句进”。 */
        val incomingVocalStartMs: Long = incomingStartMs,
    )

    fun isMixtapeStyle(id: String): Boolean = id == MIXTAPE_RHYTHMIC_STYLE ||
        id == MIXTAPE_HARMONY_STYLE || id == MIXTAPE_VOCAL_STYLE

    fun mixtapeLimiterAcceptable(reductionDb: Double): Boolean = reductionDb.isFinite() && reductionDb >= -3.0

    fun mixtapeCutAudible(levelDb: Double?): Boolean = levelDb != null && levelDb.isFinite() && levelDb >= -42.0

    fun mixtapeBeatPhaseAcceptable(confidence: Double, residualMs: Double?): Boolean =
        confidence.isFinite() && confidence >= 0.25 && residualMs != null && residualMs.isFinite() && abs(residualMs) <= 15.0

    fun mixtapeOverlapAcceptable(styleId: String, durationMs: Long, audibleMs: Double?): Boolean {
        val minimum = if (styleId == MIXTAPE_VOCAL_STYLE) {
            val isolatedMs = durationMs * (MIXTAPE_VOCAL_TO_T - MIXTAPE_MELODY_FROM_T).toDouble() -
                (MIXTAPE_MELODY_FADE_MS + MIXTAPE_VOCAL_FADE_MS) / 2.0
            (isolatedMs * 0.75).coerceIn(500.0, 850.0)
        } else 500.0
        return audibleMs != null && audibleMs.isFinite() && audibleMs >= minimum
    }

    data class MixtapeWindow(val outgoingStartMs: Long, val incomingStartMs: Long, val durationMs: Long)

    class MixtapeSearchDiagnostics {
        var candidateCount: Int = 0
            internal set
        val rejections: MutableMap<String, Int> = linkedMapOf()

        internal fun reject(reason: String) {
            rejections[reason] = (rejections[reason] ?: 0) + 1
        }
    }

    /** 只校验 AI 明确选择的接缝。原轨维持原速原调，失败时不搜索替代窗口。 */
    fun planMixtape(
        outgoing: Track,
        incoming: Track,
        styles: List<TransitionStyle>,
        fixedWindow: MixtapeWindow,
        maxOverlapMs: Long? = null,
        keepIntro: Boolean = false,
        keepOutro: Boolean = false,
        melodyEdit: StemProcessing? = null,
        searchDiagnostics: MixtapeSearchDiagnostics? = null,
    ): Plan? {
        fun reject(reason: String): Plan? {
            searchDiagnostics?.reject(reason)
            return null
        }
        val style = styles.singleOrNull {
            it.stemLayers && it.supports(StyleEngine.Render) && isMixtapeStyle(it.id)
        } ?: return reject("style-unavailable")
        searchDiagnostics?.let { it.candidateCount++ }
        val a = outgoing.structure
        val b = incoming.structure
        val barA = barDurationMs(a) ?: 2_000.0
        val barB = barDurationMs(b) ?: 2_000.0
        val fullEndA = minOf(outgoing.clipEndMs ?: Long.MAX_VALUE, (a.durationS * 1000).roundToLong())
        val fullEndB = minOf(incoming.clipEndMs ?: Long.MAX_VALUE, (b.durationS * 1000).roundToLong())
        val soundEndA = minOf(outgoing.clipEndMs ?: Long.MAX_VALUE, (a.lastSoundS * 1000).roundToLong())
        val soundStartB = maxOf(incoming.clipStartMs, (b.firstSoundS * 1000).roundToLong() - MIXTAPE_PREROLL_MS)
        val duration = fixedWindow.durationMs
        val startA = fixedWindow.outgoingStartMs
        val startB = fixedWindow.incomingStartMs
        val overlapLimit = maxOverlapMs?.coerceAtMost(MIXTAPE_MAX_OVERLAP_MS) ?: MIXTAPE_MAX_OVERLAP_MS
        if (duration !in MIN_AGENT_OVERLAP_MS..overlapLimit) return reject("requested-overlap-out-of-bounds")
        // 先用差值检查范围，避免相加溢出；不裁剪或吸附 AI 的坐标。
        if (startA <= outgoing.clipStartMs || startA >= fullEndA || duration > fullEndA - startA ||
            startB < incoming.clipStartMs || startB >= fullEndB || duration >= fullEndB - startB
        ) return reject("source-or-clip-bounds")
        val endA = startA + duration
        val blendEndB = startB + duration
        if ((keepOutro && endA < soundEndA) || (keepIntro && startB > soundStartB)) {
            return reject("requested-window-trims-protected-intro-or-outro")
        }
        val vocalBlend = style.id == MIXTAPE_VOCAL_STYLE
        val rhythmicHandoff = style.id == MIXTAPE_RHYTHMIC_STYLE
        val firstLine = incoming.vocals?.firstVocalStartMs()
        val drumsA = meanPercussive(a, startA, endA)
        val drumsB = meanPercussive(b, startB, blendEndB)
        val bothRhythmic = drumsA != null && drumsB != null && min(drumsA, drumsB) >= MIXTAPE_RHYTHM_MIN
        val tempoGap = tempoRatio(a, b)?.let { abs(it - 1.0) }
        val samePulse = bothRhythmic && mixtapePulseMatches(a, b, startA, startB, duration)
        if (rhythmicHandoff) {
            when {
                duration < MIXTAPE_UNALIGNED_MAX_MS -> return reject("rhythm-overlap-too-short")
                drumsA == null || drumsB == null || !djBeatsReliable(a) || !djBeatsReliable(b) || tempoGap == null ->
                    return reject("rhythm-analysis-unavailable")
                !bothRhythmic -> return reject("rhythm-not-present")
                !samePulse -> return reject("rhythm-incompatible")
            }
        }
        // 和声/节奏层交接固定在指定重叠区间中点，AI 可通过起点和时长决定它的位置。
        val swap = 0.5f
        if (!mixtapeVocalsSafe(outgoing, incoming, startA, endA, startB, duration, style.id, swap,
                minOverlapMs = MIN_AGENT_OVERLAP_MS)) {
            val audioVocalAnalysisAvailable = listOf(outgoing, incoming).all { track ->
                track.vocals?.instrumental == true ||
                    (track.structure.barVocal.isNotEmpty() && track.structure.barVocal.size == track.structure.bars.size)
            }
            return reject(when {
                vocalBlend && (incoming.vocals == null || firstLine == null) -> "incoming-vocal-timing-unavailable"
                !audioVocalAnalysisAvailable -> "audio-vocal-analysis-unavailable"
                else -> "vocal-protection"
            })
        }
        val loudA = loudReference(a)
        val loudB = loudReference(b)
        val useSong = outgoing.energy != null && incoming.energy != null
        val beforeA = meanLoudness(a, startA - MIXTAPE_LEVEL_REFERENCE_MS, startA)
        val overlapA = meanLoudness(a, startA + duration / 5, startA + duration * 3 / 5)
        val presenceA = overlapA - maxOf(beforeA, loudA - MIXTAPE_OUTRO_LEVEL_ALLOWANCE_DB)
        val vocalHarmony = if (vocalBlend) mixtapeVocalHarmony(a, b, startA, startB, duration, melodyEdit) else null
        val pitchShift = melodyEdit?.transposeSemitones ?: 0
        val harmony = if (vocalHarmony != null && pitchShift != 0) vocalHarmony
            else cosine(meanChroma(a, startA, endA), meanChroma(b, startB, blendEndB))
        val harmonyKey = keyCompatibility(a, b, if (vocalBlend) -pitchShift else 0)
        val before = seamEnergy(outgoing, startA - (4 * barA).roundToLong(), startA, loudA, useSong)
        val after = seamEnergy(incoming, blendEndB, blendEndB + (4 * barB).roundToLong(), loudB, useSong)
        val energyStep = after - before
        val loudnessGap = abs(meanLoudness(a, startA, endA) - meanLoudness(b, startB, blendEndB))
        val entryLeadMs = firstLine?.minus(blendEndB)?.coerceAtLeast(0L)
        val voiceFit = entryLeadMs?.let { (1.0 - it / (3 * barB)).coerceIn(0.0, 1.0) } ?: 0.0
        val score = 2.6 + 1.4 * harmony + 0.55 * harmonyKey + (duration / 15_000.0) +
            (if (samePulse) 0.35 else 0.0) + 0.45 * voiceFit + (if (vocalBlend) 0.35 else 0.0) +
            0.045 * presenceA.coerceIn(MIXTAPE_MIN_OUTGOING_PRESENCE_DB, 4.0) -
            2.6 * abs(energyStep) - 0.04 * (loudnessGap - 3.0).coerceAtLeast(0.0) -
            (soundEndA - endA) / 28_000.0 - (startB - soundStartB) / 24_000.0
        return Plan(
            mode = Mode.Render,
            style = style,
            outgoingStartMs = startA,
            outgoingEndMs = endA,
            incomingStartMs = startB,
            durationMs = duration,
            bars = (duration / barA).roundToLong().toInt().coerceAtLeast(1),
            tempoRatio = null,
            handoffT = 1f,
            score = score,
            reasons = listOf("AI 指定接缝", "分层交接", when {
                vocalBlend -> "旋律接唱"
                rhythmicHandoff -> "原速换鼓与低音"
                else -> "和声渐进"
            }),
            diagnostics = buildMap {
                put("harmony", harmony)
                put("energyStep", energyStep)
                put("pulseMatches", samePulse)
                put("tempoGap", tempoGap)
                put("outgoingPresenceDb", presenceA)
                put("incomingVocalLeadMs", entryLeadMs)
                put("vocalTimingSafe", true)
                put("windowSelection", "agent-explicit")
                put("vocalWindowAdjusted", false)
            },
            eventAnchorT = swap,
            needsStems = true,
            incomingVocalStartMs = if (vocalBlend) firstLine ?: startB else startB,
        )
    }

    /** 上一首最后一句已收完，下一首先从第一句开口。旋律接唱时先听见分离的人声。 */
    fun mixtapeVocalsSafe(
        a: Track, b: Track, startA: Long, endA: Long, startB: Long, duration: Long, styleId: String, swapT: Float,
        verifiedVocalIntro: Boolean = false,
        minOverlapMs: Long = MIXTAPE_MIN_OVERLAP_MS,
    ): Boolean {
        if (!isMixtapeStyle(styleId) || swapT !in 0.35f..0.65f ||
            startA < a.clipStartMs || startB < b.clipStartMs || duration !in minOverlapMs..MIXTAPE_MAX_OVERLAP_MS
        ) return false
        if (a.clipEndMs?.let { endA > it } == true || b.clipEndMs?.let { startB + duration > it } == true) return false
        val endOfLastLine = a.vocals?.lastVocalEndMs()
        if (endOfLastLine != null && endOfLastLine + MIXTAPE_VOCAL_PAD_MS > startA) return false
        val firstLine = b.vocals?.firstVocalStartMs()
        // 实播会核对同一完整版音源，歌词缓存未恢复时可沿用已冻结的接唱检查。
        val useVerifiedIntro = styleId == MIXTAPE_VOCAL_STYLE && b.vocals == null && verifiedVocalIntro
        val guardB = if (styleId == MIXTAPE_VOCAL_STYLE) {
            if (useVerifiedIntro) b.clipStartMs else {
                val vocals = b.vocals ?: return false
                val opening = firstLine ?: return false
                val melodyFrom = startB + (duration * MIXTAPE_MELODY_FROM_T).roundToLong()
                val voiceUntil = startB + (duration * MIXTAPE_VOCAL_TO_T).roundToLong() - MIXTAPE_VOCAL_FADE_MS / 2
                if (opening < startB + MIXTAPE_VOCAL_PAD_MS ||
                    vocals.vocalOverlapMs(maxOf(opening, melodyFrom), voiceUntil) < MIXTAPE_VOCAL_MIN_EXPOSURE_MS
                ) return false
                minOf(startB, opening - MIXTAPE_VOCAL_PAD_MS)
            }
        } else {
            // 原声回满的名义进度是 .53 / .78，实际位置按 .5 锚点重映射。
            val fullB = startB + (duration * mixtapeIncomingFullT(styleId, swapT)).roundToLong()
            (fullB + MIXTAPE_VOCAL_PAD_MS).also { if (firstLine != null && firstLine < it) return false }
        }
        // 歌词未必包含哼唱或尾声；额外用音频代理查重叠和被剪掉的窗口。
        fun hasAudioVocal(track: Track, from: Long, to: Long): Boolean {
            if (to <= from) return false
            if (track.vocals?.instrumental == true) return false
            val s = track.structure
            if (s.barVocal.size != s.bars.size || s.barVocal.isEmpty()) return true
            val threshold = if (track.vocals == null) AUDIO_VOCAL_THRESHOLD else 0.72f
            return (firstBarFrom(s, from) until s.bars.size).any { i ->
                s.barVocal[i] >= threshold &&
                    min(to.toDouble(), s.barEndS(i) * 1000.0) - max(from.toDouble(), s.bars[i] * 1000.0) > 250.0
            }
        }
        return !hasAudioVocal(a, startA - MIXTAPE_VOCAL_PAD_MS, (a.structure.lastSoundS * 1000).roundToLong()) &&
            !hasAudioVocal(b, b.clipStartMs, guardB)
    }

    private fun mixtapeIncomingFullT(styleId: String, swapT: Float): Double {
        val fullT = if (styleId == MIXTAPE_RHYTHMIC_STYLE) 0.53 else 0.78
        return swapT + (fullT - 0.5) * (1.0 - swapT) / 0.5
    }

    private fun mixtapeVocalHarmony(
        a: TrackStructure, b: TrackStructure, startA: Long, startB: Long, duration: Long, edit: StemProcessing?,
    ): Double {
        val from = (duration * MIXTAPE_MELODY_FROM_T).roundToLong()
        val mid = (duration * 0.42).roundToLong()
        val to = (duration * MIXTAPE_VOCAL_TO_T).roundToLong()
        return listOf(from to mid, mid to to).minOf { (lo, hi) ->
            cosine(editedMelodyChroma(a, startA, duration, from, lo, hi, edit), meanChroma(b, startB + lo, startB + hi))
        }
    }

    private fun editedMelodyChroma(
        track: TrackStructure, startMs: Long, durationMs: Long, melodyFromMs: Long,
        fromMs: Long, toMs: Long, edit: StemProcessing?,
    ): FloatArray {
        if (edit == null) return meanChroma(track, startMs + fromMs, startMs + toMs)
        val centerMs = (melodyFromMs + durationMs) / 2.0
        fun sourceMs(offset: Long) =
            startMs + (centerMs + (offset - centerMs - edit.phaseOffsetMs) * edit.warpRate).roundToLong()
        return rotateChroma(meanChroma(track, sourceMs(fromMs), sourceMs(toMs)), edit.transposeSemitones)
    }

    private fun mixtapePulseMatches(a: TrackStructure, b: TrackStructure, startA: Long, startB: Long, duration: Long): Boolean {
        if (!djBeatsReliable(a) || !djBeatsReliable(b) || a.meter != b.meter) return false
        val ratio = tempoRatio(a, b) ?: return false
        if (abs(ratio - 1.0) * duration > 85.0) return false
        fun nextBeat(s: TrackStructure, start: Long): Long? {
            val t = start / 1000f
            val index = s.beats.binarySearch(t).let { if (it >= 0) it else -it - 1 }
            return s.beats.getOrNull(index)?.let { (it * 1000).roundToLong() - start }
        }
        val beatA = nextBeat(a, startA) ?: return false
        val beatB = nextBeat(b, startB) ?: return false
        return abs(beatA - beatB) <= 70L
    }

    fun plan(input: Input): Plan? {
        if (input.profile == Profile.Normal) return planNormal(input)
        val a = input.outgoing
        val b = input.incoming
        val sa = a.structure
        val sb = b.structure
        if (sa.bars.size < MIN_BARS_FOR_PLANNING || sb.bars.size < MIN_BARS_FOR_PLANNING) return null
        val barMsA = barDurationMs(sa) ?: return null
        val barMsB = barDurationMs(sb) ?: return null
        val dj = input.profile == Profile.Dj
        val djMix = dj && input.djRender
        val tempoRatio = tempoRatio(sa, sb)
        val itemEndMs = (a.clipEndMs ?: (sa.durationS * 1000).roundToLong()) - ITEM_END_GUARD_MS
        val outgoingEndLimitMs = min((sa.lastSoundS * 1000).roundToLong(), itemEndMs)
        val incomingStartFloorMs = max((sb.firstSoundS * 1000).roundToLong(), b.clipStartMs)
        // DJ：接缝附近有人声时变速上限收紧（人声变速最容易听出来）；能做速度回归的拼接渲染放宽到 ±16%。
        val vocalSeam = dj && vocalNearSeam(a, b, outgoingEndLimitMs, incomingStartFloorMs)
        val renderTempoLimit = when {
            djMix -> if (vocalSeam) DJ_MIX_VOCAL_TEMPO_DELTA else DJ_MIX_TEMPO_DELTA
            vocalSeam -> DJ_VOCAL_TEMPO_DELTA
            else -> MAX_RENDER_TEMPO_DELTA
        }
        // DJ 对拍只要拍点网格可靠：强拍判错最多让乐句错开半小节，拍子仍然对得上，不能因此放弃对拍。
        val beatsOk = if (dj) djBeatsReliable(sa) && djBeatsReliable(sb) else beatsReliable(sa) && beatsReliable(sb)
        val beatmatchRender = input.allowBeatmatch && tempoRatio != null && abs(tempoRatio - 1.0) <= renderTempoLimit && beatsOk
        val phaseRealtime = input.allowBeatmatch && tempoRatio != null && abs(tempoRatio - 1.0) <= min(MAX_REALTIME_TEMPO_DELTA, renderTempoLimit) &&
            beatsOk
        // 和声混音的候选移调：两首调性都可信时，找能让调性相容的最小移调（下一首有人声时最多 ±1）。
        val pitchShifts = if (djMix) djPitchShift(sa, sb, 2) to djPitchShift(sa, sb, 1) else 0 to 0
        val choruses = if (dj) {
            SectionLabels.choruses(sa, a.vocals, a.repeatedLyrics) to SectionLabels.choruses(sb, b.vocals, b.repeatedLyrics)
        } else {
            emptyList<SectionLabels.Chorus>() to emptyList()
        }
        val exits = exitCandidates(sa, outgoingEndLimitMs, deep = dj && a.vocals != null, choruses.first)
        val renderAvailable = StyleEngine.Render in input.engines
        val entries = entryCandidates(sb, b.vocals, incomingStartFloorMs, deep = dj && b.vocals != null, choruses.second)
        val random = Random((a.id + "->" + b.id).hashCode())
        val energeticPair = isEnergetic(sa) && isEnergetic(sb)
        val ambientPair = isAmbient(sa) && isAmbient(sb)
        // DJ 能量衔接的参照：每首歌“最响那部分”的响度（80 分位），段落强度按离它多远来算。
        val loudRefs = if (dj) loudReference(sa) to loudReference(sb) else null

        var best: Scored? = null
        // 真 DJ 混音：先只在 DJ 专用风格里找（对拍融合、循环床、回声冻结、刹车、倒带、一拍硬切…），
        // 有像样的方案（分数不低于 DJ_GROUP_MIN_SCORE）就不再考虑普通风格——普通融合是默认无缝切歌的接法，不是 DJ 手法。
        // DJ 风格只有凑合的方案（2026-10-27 真机：Home→What is Love? 用 -1.30 分的循环滚动硬上）或一个都不成立时，
        // 才让普通风格一起比；普通风格在 DJ 模式带 DJ_GENERIC_STYLE_PENALTY，赢了说明这对歌确实不适合 DJ 手法。
        val styleGroups = if (djMix) listOf(input.styles.filter { it.djOnly }, input.styles.filterNot { it.djOnly }) else listOf(input.styles)
        for ((groupIndex, group) in styleGroups.withIndex()) {
            for (style in group) {
                if (input.engines.none(style::supports)) continue
                // DJ 专用风格只在 DJ 模式且拼接渲染可用时出现；DJ 模式里普通风格降权，让 DJ 手法优先。
                if (style.djOnly && !djMix) continue
                // 2026-10-28 用户裁决：切歌要自然，回声重复的齿音、口吃滚动、刹车倒带这类一听就是效果器的接法默认不用。
                if (style.obviousFx && !input.allowObviousFx) continue
                if (style.beatmatch == BeatmatchRule.Required && !(beatmatchRender && renderAvailable)) continue
                if (style.beatmatch == BeatmatchRule.Never && beatmatchRender && !ambientPair) continue
                val styleMaxTempoDelta = style.maxTempoDelta
                if (styleMaxTempoDelta != null && (tempoRatio == null || abs(tempoRatio - 1.0) > styleMaxTempoDelta)) continue
                val jitter = random.nextDouble(-JITTER, JITTER) - if (djMix && !style.djOnly) DJ_GENERIC_STYLE_PENALTY else 0.0
                val mode = modeFor(style, renderAvailable, beatmatchRender, phaseRealtime)
                // 没对齐拍子的两首歌不能长时间叠在一起；对齐越可靠允许越长。
                val maxDurationMs = when (mode) {
                    Mode.Render -> if (djMix) DJ_MAX_RENDER_DURATION_MS else MAX_RENDER_DURATION_MS
                    Mode.PhraseRealtime -> MAX_PHASE_DURATION_MS
                    Mode.BlendRealtime -> MAX_UNSYNCED_DURATION_MS
                }
                val durations = barOptions(style, dj).map { it to (it * barMsA).roundToLong() }
                for ((bars, durationMs) in durations) {
                    // DJ/Mixtape：接缝必须是至少一个乐句（4 小节）的融合——2 小节的接法听起来就是换歌，不是一首歌。
                    if (dj && bars < DJ_MIN_BARS) continue
                    if (durationMs !in MIN_DURATION_MS..maxDurationMs) continue
                    for (exit in exits) {
                        for (entry in entries) {
                            val scored = score(
                                input = input,
                                style = style,
                                mode = mode,
                                bars = bars,
                                durationMs = durationMs,
                                exit = exit,
                                entry = entry,
                                barMsA = barMsA,
                                barMsB = barMsB,
                                beatmatchRender = beatmatchRender,
                                energeticPair = energeticPair,
                                ambientPair = ambientPair,
                                itemEndMs = itemEndMs,
                                incomingStartFloorMs = incomingStartFloorMs,
                                choruses = choruses,
                                pitchShifts = if (mode == Mode.Render) pitchShifts else 0 to 0,
                                loudRefs = loudRefs,
                            ) ?: continue
                            val total = scored.score + jitter
                            if (best == null || total > best.score) best = scored.copy(score = total, mode = mode)
                        }
                    }
                }
            }
            val settled = best
            if (settled != null && (groupIndex > 0 || settled.score >= DJ_GROUP_MIN_SCORE)) break
        }
        val chosen = best ?: return null
        val mode = chosen.mode
        val plannedTempoRatio = when (mode) {
            Mode.Render -> tempoRatio?.takeIf { chosen.beatSynced }
            Mode.PhraseRealtime -> tempoRatio
            Mode.BlendRealtime -> null
        }
        val pitchSemitones = if (djMix && mode == Mode.Render) chosen.pitchShift else 0
        val recoveryMs = if (djMix && mode == Mode.Render) {
            recoveryMs(chosen.style, plannedTempoRatio, pitchSemitones, barMsB)
        } else {
            0L
        }
        return Plan(
            mode = mode,
            style = chosen.style,
            outgoingStartMs = chosen.outgoingStartMs,
            outgoingEndMs = chosen.outgoingEndMs,
            incomingStartMs = chosen.incomingStartMs,
            durationMs = chosen.durationMs,
            bars = chosen.bars,
            tempoRatio = plannedTempoRatio,
            handoffT = handoffT(chosen.style),
            score = chosen.score,
            reasons = chosen.reasons,
            outgoingVocalEndMs = chosen.outgoingVocalEndMs,
            incomingVocalStartMs = chosen.incomingVocalStartMs,
            diagnostics = chosen.diagnostics() + mapOf(
                "mode" to mode.name,
                "tempoRatio" to tempoRatio?.let { "%.4f".format(it) },
                "beatmatchRender" to beatmatchRender,
                "phaseRealtime" to phaseRealtime,
                "exitCandidates" to exits.size,
                "entryCandidates" to entries.size,
                "profile" to input.profile.name,
                "renderTempoLimit" to renderTempoLimit,
                "choruses" to if (dj) "${choruses.first.size}/${choruses.second.size}" else null,
                "djMix" to djMix.takeIf { dj },
                "pitchSemitones" to pitchSemitones.takeIf { djMix },
                "recoveryMs" to recoveryMs.takeIf { djMix },
                "beatsOk" to beatsOk,
                "vocalEndMs" to null,
                "eventAnchorT" to chosen.eventAnchorT?.takeIf { djMix && mode == Mode.Render }?.let { "%.2f".format(it) },
            ),
            incomingPitchSemitones = pitchSemitones,
            incomingRecoveryMs = recoveryMs,
            eventAnchorT = chosen.eventAnchorT.takeIf { djMix && mode == Mode.Render },
            needsStems = chosen.needsStems,
        )
    }

    /** 普通队列保留歌曲头尾。只有首尾有安全窗口、而且接缝本身足够匹配才重叠。 */
    private fun planNormal(input: Input): Plan? {
        val a = input.outgoing
        val b = input.incoming
        val sa = a.structure
        val sb = b.structure
        if (sa.bars.size < MIN_BARS_FOR_PLANNING || sb.bars.size < MIN_BARS_FOR_PLANNING) {
            return reject(input, "normal_structure")
        }
        val vocalsA = a.vocals ?: return reject(input, "normal_outgoing_vocals_unknown")
        val vocalsB = b.vocals ?: return reject(input, "normal_incoming_vocals_unknown")
        val lastLineEnd = if (vocalsA.instrumental) null else vocalsA.lastVocalEndMs()
        val firstLineStart = if (vocalsB.instrumental) null else vocalsB.firstVocalStartMs()
        if (!vocalsA.instrumental && lastLineEnd == null) return reject(input, "normal_outgoing_vocals_unknown")
        if (!vocalsB.instrumental && firstLineStart == null) return reject(input, "normal_incoming_vocals_unknown")
        val outgoingFloor = lastLineEnd?.plus(NORMAL_VOCAL_TAIL_GUARD_MS)
        val incomingCleanBy = firstLineStart?.minus(NORMAL_VOCAL_HEAD_GUARD_MS)

        val itemEndA = min(a.clipEndMs ?: Long.MAX_VALUE, (sa.durationS * 1000).roundToLong())
        val endA = min(itemEndA, (sa.lastSoundS * 1000).roundToLong())
        val endB = min(b.clipEndMs ?: Long.MAX_VALUE, (sb.lastSoundS * 1000).roundToLong())
        val audibleStartB = max(b.clipStartMs, (sb.firstSoundS * 1000).roundToLong())
        val naturalStartB = max(b.clipStartMs, audibleStartB - NORMAL_PREROLL_MS)
        val latestStartB = audibleStartB + if (firstLineStart != null) NORMAL_MAX_INTRO_SKIP_MS else 0L
        val playedFrom = max(a.clipStartMs, input.outgoingPlayedFromMs ?: a.clipStartMs)
        val earliestStartA = max(playedFrom + MIN_OUTGOING_PLAYED_MS, input.outgoingPositionMs ?: playedFrom)
        // 原速淡变无需给变速回归留 1.5 秒。保留包边界余量，尽量把尾音自然送完。
        val plainEnd = min(endA, itemEndA - NORMAL_PLAIN_END_GUARD_MS)
        val maxPlainMs = minOf(
            NORMAL_PLAIN_MAX_MS,
            plainEnd - max(earliestStartA, outgoingFloor ?: earliestStartA),
            min(endB - MIN_INCOMING_REMAINING_MS, incomingCleanBy ?: endB) - naturalStartB,
        )
        val fadeOutMs = sa.fadeOutStartS?.let { plainEnd - (it * 1000).roundToLong() } ?: 0L
        val fadeInMs = (sb.fadeInEndS * 1000).roundToLong() - audibleStartB
        val preferredMs = min(maxPlainMs, maxOf(NORMAL_PLAIN_PREFERRED_MS, fadeOutMs, fadeInMs))
        if (lastLineEnd != null && lastLineEnd >= endA) return reject(input, "normal_outgoing_vocal")
        if (firstLineStart != null && firstLineStart !in b.clipStartMs until endB) {
            return reject(input, "normal_incoming_vocal")
        }

        fun candidate(style: TransitionStyle, startA: Long, startB: Long, duration: Long, ratio: Double?): Plan? {
            val beatmatched = ratio != null
            val pad = if (beatmatched) NORMAL_RENDER_PAD_MS else 0L
            val endRateA = ratio ?: 1.0
            val startRateB = 1.0 / endRateA
            val blendEndA = startA + (duration * (1.0 + endRateA) / 2.0).roundToLong()
            val blendEndB = startB + (duration * (1.0 + startRateB) / 2.0).roundToLong()
            // 渲染会微调拍相位和速度比。源时间上按更快的一端计算安全上限，句边再留缓冲。
            val safeEndA = if (ratio == null) blendEndA else
                startA + (duration * max(1.0, ratio + NORMAL_RENDER_RATIO_REFINEMENT)).roundToLong() + pad
            val safeEndB = if (ratio == null) blendEndB else
                startB + (duration * max(1.0, 1.0 / (ratio - NORMAL_RENDER_RATIO_REFINEMENT))).roundToLong() + pad
            if (startA < earliestStartA || safeEndA > endA || endA - blendEndA > NORMAL_MAX_TAIL_SKIP_MS ||
                startB !in naturalStartB..latestStartB || endB - safeEndB < MIN_INCOMING_REMAINING_MS
            ) return reject(input, "normal_window")
            if (outgoingFloor != null && startA < outgoingFloor + pad) return reject(input, "normal_outgoing_vocal")
            if (incomingCleanBy != null && safeEndB > incomingCleanBy) return reject(input, "normal_incoming_vocal")

            val drumsA = meanPercussive(sa, startA, blendEndA - 1)
            val drumsB = meanPercussive(sb, startB, blendEndB - 1)
            val bothRhythmic = (drumsA ?: 1.0) >= NORMAL_RHYTHM_MIN && (drumsB ?: 1.0) >= NORMAL_RHYTHM_MIN
            val minBeats = if (beatmatched) NORMAL_RENDER_MIN_LOCAL_BEATS else 2
            val pulseErrorMs = normalPulseErrorMs(sa, sb, startA, startB, duration, ratio ?: 1.0, minBeats)
            val maxPulseErrorMs = if (beatmatched) NORMAL_RENDER_PULSE_ERROR_MS else NORMAL_PLAIN_PULSE_ERROR_MS
            if ((beatmatched && (drumsA == null || drumsB == null || !bothRhythmic)) ||
                ((beatmatched || bothRhythmic) && (pulseErrorMs == null || pulseErrorMs > maxPulseErrorMs))
            ) return reject(input, "normal_pulse")

            val harmony = cosine(meanChroma(sa, startA, blendEndA), meanChroma(sb, startB, blendEndB))
            val key = keyCompatibility(sa, sb)
            if (harmony < (if (beatmatched) NORMAL_RENDER_HARMONY_MIN else NORMAL_PLAIN_HARMONY_MIN) ||
                (key <= 0.3 && harmony < 0.72)
            ) return reject(input, "normal_harmony")
            val loudA = meanLoudness(sa, startA, blendEndA)
            val loudB = meanLoudness(sb, startB, blendEndB)
            val loudAfter = meanLoudness(sb, blendEndB, blendEndB + duration)
            val loudnessGap = max(abs(loudA - loudB), abs(loudA - loudAfter))
            if (min(loudA, min(loudB, loudAfter)) <= SILENT_BAR_DB || loudnessGap > NORMAL_LOUDNESS_GAP_DB) {
                return reject(input, "normal_loudness")
            }

            val pulseQuality = 1.0 - ((pulseErrorMs ?: maxPulseErrorMs) / maxPulseErrorMs).coerceIn(0.0, 1.0)
            val tailSkip = (endA - blendEndA) / 1000.0
            val introSkip = max(0L, startB - audibleStartB) / 1000.0
            val quality = 1.6 * harmony + 0.6 * key + 0.45 * pulseQuality - 0.065 * loudnessGap -
                0.12 * tailSkip - 0.45 * introSkip
            if (quality < NORMAL_MIN_SCORE) return reject(input, "normal_score")
            // 先过音质门槛。相近的候选优先贴合原曲淡入淡出长度。
            val score = quality - if (beatmatched) 0.0 else 0.08 * abs(duration - preferredMs) / 1000.0
            val mode = Mode.Render
            return Plan(
                mode = mode,
                style = style,
                outgoingStartMs = startA,
                outgoingEndMs = blendEndA,
                incomingStartMs = startB,
                durationMs = duration,
                bars = if (beatmatched) NORMAL_RENDER_BARS else 1,
                tempoRatio = ratio,
                handoffT = 1f,
                score = score,
                reasons = listOf(if (beatmatched) "节拍融合" else "短原声淡变"),
                diagnostics = mapOf(
                    "profile" to input.profile.name,
                    "mode" to mode.name,
                    "harmony" to harmony,
                    "loudnessGapDb" to loudnessGap,
                    "pulseErrorMs" to pulseErrorMs,
                    "outgoingVocalEndMs" to lastLineEnd,
                    "incomingFirstVocalMs" to firstLineStart,
                ),
            )
        }

        if (!input.spliceRender || StyleEngine.Render !in input.engines) return reject(input, "normal_render_unavailable")
        var best: Plan? = null
        val plain = input.styles.firstOrNull {
            it.id == NORMAL_PLAIN_STYLE_ID && it.supports(StyleEngine.Render)
        }
        if (plain != null && maxPlainMs >= NORMAL_PLAIN_MIN_MS) {
            val durations = linkedSetOf(preferredMs, maxPlainMs, 3_000L, 3_600L, 4_800L, NORMAL_PLAIN_MIN_MS)
            // 固定两首歌的自然首尾，只移动 A 的淡出起点，让 B 的首拍落在 A 的实际拍点。
            // 每个候选仍须通过整个窗口的拍点误差、和声、响度和人声检查。
            val firstBeatB = sb.beats.firstOrNull { it * 1000 >= naturalStartB }
            if (firstBeatB != null && beatsReliable(sa) && beatsReliable(sb)) {
                val offsetB = (firstBeatB * 1000).roundToLong() - naturalStartB
                for (i in sa.beats.indices.reversed()) {
                    val duration = plainEnd - (sa.beats[i] * 1000).roundToLong() + offsetB
                    if (duration > maxPlainMs) break
                    if (duration > offsetB) durations.add(duration)
                }
            }
            for (duration in durations) {
                if (duration !in NORMAL_PLAIN_MIN_MS..maxPlainMs) continue
                val plan = candidate(plain, plainEnd - duration, naturalStartB, duration, null) ?: continue
                if (plan.score > (best?.score ?: Double.NEGATIVE_INFINITY)) best = plan
            }
        }
        val blend = input.styles.firstOrNull {
            it.id == NORMAL_RENDER_STYLE_ID && it.supports(StyleEngine.Render)
        }
        if (blend != null && input.allowBeatmatch) {
            val bpmA = sa.bpm?.toDouble()?.takeIf { it > 0.0 }
            val bpmB = sb.bpm?.toDouble()?.takeIf { it > 0.0 }
            val ratio = if (bpmA != null && bpmB != null) bpmB / bpmA else null
            val maxTempoDelta = min(NORMAL_RENDER_TEMPO_DELTA, blend.maxTempoDelta ?: NORMAL_RENDER_TEMPO_DELTA)
            if (ratio != null && abs(ratio - 1.0) <= maxTempoDelta && beatsReliable(sa) && beatsReliable(sb) &&
                sa.beatsPerBar == 4 && sb.beatsPerBar == 4 && sa.meter == 4 && sb.meter == 4
            ) {
                val startB = sb.bars.firstOrNull { (it * 1000).roundToLong() >= naturalStartB }
                    ?.let { (it * 1000).roundToLong() }
                if (startB == null || startB > latestStartB) {
                    reject(input, "normal_incoming_grid")
                } else {
                    for (i in sa.bars.indices) {
                        val startA = barStartMs(sa, i) ?: continue
                        if (startA !in (endA - NORMAL_MAX_TAIL_SKIP_MS - NORMAL_RENDER_MAX_MS)..endA) continue
                        val nextBar = barStartMs(sa, i + NORMAL_RENDER_BARS) ?: continue
                        val duration = nextBar - startA
                        if (duration !in NORMAL_RENDER_MIN_MS..NORMAL_RENDER_MAX_MS) continue
                        val plan = candidate(blend, startA, startB, duration, ratio) ?: continue
                        if (plan.score > (best?.score ?: Double.NEGATIVE_INFINITY)) best = plan
                    }
                }
            } else {
                reject(input, "normal_beat_grid")
            }
        }
        return best ?: reject(input, "normal_no_candidate")
    }

    /** 重叠内实际检测的拍点按同一时间轴比较，避免用整曲 BPM 猜接缝相位。 */
    private fun normalPulseErrorMs(
        a: TrackStructure, b: TrackStructure, startA: Long, startB: Long, duration: Long, ratio: Double, minBeats: Int,
    ): Double? {
        fun offsets(s: TrackStructure, start: Long, rate: Double): List<Double> = s.beats.asSequence()
            .map { (it * 1000.0 - start) / rate }
            .dropWhile { it < -BAR_ALIGN_TOLERANCE_MS }
            .takeWhile { it < duration - BAR_ALIGN_TOLERANCE_MS }
            .toList()
        val offsetsA = offsets(a, startA, 1.0)
        val offsetsB = offsets(b, startB, ratio)
        if (offsetsA.size < minBeats || offsetsA.size != offsetsB.size) return null
        return offsetsA.indices.maxOf { abs(offsetsA[it] - offsetsB[it]) }
    }

    /**
     * 重叠结束时下一首如果还停在上一首的速度（DJ 风格全程让下一首跟拍）、移过调或用了唱机式变速，
     * 给它 8 小节（变速超过 6% 时 16 小节）平滑回到原速原调，限制在 6–16s。
     */
    private fun recoveryMs(style: TransitionStyle, tempoRatio: Double?, pitchSemitones: Int, barMsB: Double): Long {
        val followsAtEnd = style.incoming(FxParam.Tempo, 1f) > 0.01f
        val tempoDeviation = tempoRatio?.let { abs(it - 1.0) } ?: 0.0
        val tempoNeedsReturn = followsAtEnd && tempoDeviation > 0.004
        if (!tempoNeedsReturn && pitchSemitones == 0 && style.incomingKeyLock) return 0L
        val bars = if (tempoDeviation > 0.06) 16 else 8
        return (bars * barMsB).roundToLong().coerceIn(DJ_MIN_RECOVERY_MS, DJ_MAX_RECOVERY_MS)
    }

    /** 让两首调性相容（Camelot 距离 ≤1）的最小移调；原本就相容、调性不可信或移不到相容时为 0。 */
    private fun djPitchShift(a: TrackStructure, b: TrackStructure, maxSemitones: Int): Int {
        val ka = a.key ?: return 0
        val kb = b.key ?: return 0
        if (a.keyConfidence < DJ_SHIFT_KEY_CONFIDENCE || b.keyConfidence < DJ_SHIFT_KEY_CONFIDENCE) return 0
        val minorA = a.minor == true
        val minorB = b.minor == true
        fun distance(shift: Int): Int {
            val ca = camelot(ka, minorA).first
            val cb = camelot((kb + shift).mod(12), minorB).first
            val wheel = min(abs(ca - cb), 12 - abs(ca - cb))
            return wheel + if (minorA == minorB) 0 else 1
        }
        val base = distance(0)
        if (base <= 1) return 0
        val best = (-maxSemitones..maxSemitones).filter { it != 0 }
            .minWithOrNull(compareBy<Int>({ distance(it) }, { abs(it) })) ?: return 0
        return if (distance(best) <= 1) best else 0
    }

    // ---------- 候选 ----------

    private fun modeFor(
        style: TransitionStyle,
        renderAvailable: Boolean,
        beatmatchRender: Boolean,
        phaseRealtime: Boolean,
    ): Mode = when {
        !style.supports(StyleEngine.Realtime) -> Mode.Render
        renderAvailable && beatmatchRender && style.supports(StyleEngine.Render) &&
            style.beatmatch != BeatmatchRule.Never -> Mode.Render
        phaseRealtime -> Mode.PhraseRealtime
        else -> Mode.BlendRealtime
    }

    private class Exit(val endMs: Long, val kind: String, val barAligned: Boolean)

    private class Entry(val startMs: Long, val kind: String, val barAligned: Boolean)

    /**
     * 出点 = 上一首在混音里最后被听到的位置：末声，或最后 75s 内的乐句/段落边界。
     * [deep]（DJ 且有歌词时间轴）时放宽到约 110s，副歌结束处优先保留。
     */
    private fun exitCandidates(s: TrackStructure, endLimitMs: Long, deep: Boolean, choruses: List<SectionLabels.Chorus>): List<Exit> {
        val exits = mutableListOf(Exit(endLimitMs, "natural", barAlignedAt(s, endLimitMs)))
        // 长淡出的中段：上一首已明显变轻，正适合被下一首接过去。
        s.fadeOutStartS?.let { fade ->
            val fadeStartMs = (fade * 1000).roundToLong()
            if (endLimitMs - fadeStartMs >= MIN_FADE_EXIT_MS) {
                val mid = fadeStartMs + (endLimitMs - fadeStartMs) / 2
                exits += Exit(mid, "fade", barAlignedAt(s, mid))
            }
        }
        val earliest = endLimitMs - if (deep) DJ_MAX_EXIT_SEARCH_MS else MAX_EXIT_SEARCH_MS
        val sectionBars = (s.sections.map { it.startBar } + s.sections.map { it.endBar }).toSet()
        val boundaries = (s.phraseStartBars.toList() + sectionBars).distinct()
        for (bar in boundaries) {
            val t = barStartMs(s, bar) ?: continue
            if (t in earliest..(endLimitMs - MIN_EXIT_BEFORE_END_MS)) {
                exits += Exit(t, if (deep && bar in sectionBars) "section" else "phrase", true)
            }
        }
        val distinct = exits.distinctBy { it.endMs / 50 }
        if (!deep || distinct.size <= DJ_MAX_EXITS) return distinct
        // 候选太多会拖慢主线程规划：保留末声/淡出、副歌结束、段落边界，其余按离结尾近优先。
        fun priority(exit: Exit): Int = when {
            exit.kind == "natural" || exit.kind == "fade" -> 0
            choruses.any { abs(it.endMs - exit.endMs) <= BAR_ALIGN_TOLERANCE_MS * 4 } -> 1
            exit.kind == "section" -> 2
            else -> 3
        }
        return distinct.sortedWith(compareBy<Exit>({ priority(it) }, { endLimitMs - it.endMs })).take(DJ_MAX_EXITS)
    }

    /**
     * 入点 = 下一首从哪里进：首声、第一个强拍，或开口前 45s 内的乐句起点（不跳过人声）。
     * [deep]（DJ 且有歌词时间轴）时可越过前奏/主歌，在首声后约 100s 内的段落/乐句起点进入，
     * 但入点不能落在一句歌词中间；副歌起点优先保留。
     */
    private fun entryCandidates(
        s: TrackStructure,
        vocals: LyricVocalMap?,
        floorMs: Long,
        deep: Boolean,
        choruses: List<SectionLabels.Chorus>,
    ): List<Entry> {
        val entries = mutableListOf(Entry(floorMs, "natural", barAlignedAt(s, floorMs)))
        val firstVocalMs = firstVocalMs(s, vocals, floorMs)
        val latest = if (deep) floorMs + DJ_MAX_ENTRY_SEARCH_MS else min(floorMs + MAX_ENTRY_SEARCH_MS, firstVocalMs ?: Long.MAX_VALUE)
        val sectionBars = s.sections.map { it.startBar }.toSet()
        val boundaries = (listOf(0) + s.phraseStartBars.toList() + sectionBars).distinct()
        for (bar in boundaries) {
            val t = barStartMs(s, bar) ?: continue
            val skipsEnough = t - floorMs >= MIN_ENTRY_SKIP_MS
            if (t !in floorMs..latest || !(skipsEnough || bar == 0)) continue
            if (deep && insideLyricLine(vocals, t)) continue
            val kind = when {
                bar == 0 -> "downbeat"
                deep && bar in sectionBars -> "section"
                else -> "phrase"
            }
            entries += Entry(t, kind, true)
        }
        val distinct = entries.distinctBy { it.startMs / 50 }
        if (!deep || distinct.size <= DJ_MAX_ENTRIES) return distinct
        fun priority(entry: Entry): Int = when {
            entry.kind == "natural" || entry.kind == "downbeat" -> 0
            choruses.any { abs(it.startMs - entry.startMs) <= BAR_ALIGN_TOLERANCE_MS * 4 } -> 1
            entry.kind == "section" -> 2
            else -> 3
        }
        return distinct.sortedWith(compareBy<Entry>({ priority(it) }, { it.startMs })).take(DJ_MAX_ENTRIES)
    }

    /** [timeMs] 压在一句歌词上：句首 150ms 内不算（从句首进是干净的），句尾加 [tailGuardMs] 的拖音余量。 */
    private fun vocalActiveAt(vocals: LyricVocalMap, timeMs: Long, tailGuardMs: Long): Boolean {
        if (vocals.instrumental) return false
        return vocals.spans.any { timeMs > it.startMs + LINE_EDGE_TOLERANCE_MS && timeMs < it.endMs + tailGuardMs }
    }

    /** [timeMs] 落在一句歌词中间（不是句首）：从这里切会把一句唱断。纯音乐没有句子。 */
    private fun insideLyricLine(vocals: LyricVocalMap?, timeMs: Long): Boolean {
        if (vocals == null || vocals.instrumental) return false
        return vocals.spans.any { timeMs > it.startMs + LINE_EDGE_TOLERANCE_MS && timeMs < it.endMs - LINE_EDGE_TOLERANCE_MS }
    }

    // ---------- 评分 ----------

    private data class Scored(
        val style: TransitionStyle,
        val mode: Mode = Mode.BlendRealtime,
        val bars: Int,
        val durationMs: Long,
        val outgoingStartMs: Long,
        val outgoingEndMs: Long,
        val incomingStartMs: Long,
        val score: Double,
        val reasons: List<String>,
        /** 只给最终选中的方案格式化：DJ 片段搜索的组合数多，逐个拼诊断会拖慢主线程。 */
        val diagnostics: () -> Map<String, Any?>,
        val pitchShift: Int = 0,
        val eventAnchorT: Float? = null,
        /** 这一候选是否变速对拍（可选对拍的风格在鼓点弱的歌对上按不对拍规划）。 */
        val beatSynced: Boolean = false,
        /** 句边约束依赖人声分离：构建器必须给这个接缝做出伴奏，做不出要重新规划。 */
        val needsStems: Boolean = false,
        val outgoingVocalEndMs: Long = outgoingEndMs,
        val incomingVocalStartMs: Long = incomingStartMs,
    )

    /** 否决一个候选并按原因计数（见 [Input.rejections]）。 */
    private fun reject(input: Input, code: String): Nothing? {
        input.rejections?.merge(code, 1, Int::plus)
        return null
    }

    private fun score(
        input: Input,
        style: TransitionStyle,
        mode: Mode,
        bars: Int,
        durationMs: Long,
        exit: Exit,
        entry: Entry,
        barMsA: Double,
        barMsB: Double,
        beatmatchRender: Boolean,
        energeticPair: Boolean,
        ambientPair: Boolean,
        itemEndMs: Long,
        incomingStartFloorMs: Long,
        choruses: Pair<List<SectionLabels.Chorus>, List<SectionLabels.Chorus>>,
        /** (最多 ±2, 最多 ±1) 半音的和声移调候选；非渲染方案为 0。 */
        pitchShifts: Pair<Int, Int>,
        /** DJ：两首各自最响那部分的响度（dB），段落强度的参照；非 DJ 为 null。 */
        loudRefs: Pair<Double, Double>?,
    ): Scored? {
        val a = input.outgoing
        val b = input.incoming
        // 锚点风格（回声送出）：出点是上一首输入被切断的时刻，过渡从它之前 anchorT·D 开始，
        // 回声尾巴在之后继续；整个过渡期间主播放器必须仍在上一首里。
        val anchorT = style.outgoingCutAnchorT
        val rawOutgoingStartMs = if (anchorT != null) exit.endMs - (anchorT * durationMs).roundToLong() else exit.endMs - durationMs
        val dj = input.profile == Profile.Dj
        // DJ 可选对拍的接法：接缝一侧基本没有节奏型（纯钢琴/弦乐）时对拍没有东西可锁、相位残差只是噪声（2026-10-28 真机：同一对歌
        // 三次渲染残差 81/117/47ms），这一候选按不对拍规划（不变速、不吸附小节），靠和声与人声分离成立。
        // 有节奏型就对拍，鼓不重也一样（2026-11-02 真机：门槛用 0.35 时 26 个接缝只有 3 个对拍，两首各走各的节奏叠在一起）。
        val weakBeatPair = dj && style.djOnly && style.beatmatch == BeatmatchRule.Optional && mode == Mode.Render && beatmatchRender &&
            (listOfNotNull(
                meanPercussive(a.structure, rawOutgoingStartMs, rawOutgoingStartMs + durationMs),
                meanPercussive(b.structure, entry.startMs, entry.startMs + durationMs),
            ).minOrNull()?.let { it < DJ_BEAT_LOCK_MIN } ?: false)
        // 对拍的接法必须强拍对强拍：两边起点吸附到最近的小节起点（下一首不早于可入下限）。
        val beatSynced = mode == Mode.PhraseRealtime ||
            (mode == Mode.Render && beatmatchRender && style.beatmatch != BeatmatchRule.Never && !weakBeatPair)
        val outgoingStartMs = if (beatSynced) snapToBar(a.structure, rawOutgoingStartMs, Long.MIN_VALUE) else rawOutgoingStartMs
        val outgoingEndMs = outgoingStartMs + durationMs
        val audibleEndMs = if (anchorT != null) outgoingStartMs + (anchorT * durationMs).roundToLong() else outgoingEndMs
        // 锚点风格（回声冻结/刹车/倒带/一拍硬切）在拼接渲染里，上一首在切断点之后只剩效果尾巴（渲染补零），
        // 所以 DJ 渲染只要求切断点落在条目结束前：可以贴着歌尾、唱完最后一句就送出。
        val anchoredRender = anchorT != null && input.profile == Profile.Dj && mode == Mode.Render
        if (outgoingEndMs > itemEndMs && !anchoredRender) return reject(input, "window")
        if (anchoredRender && audibleEndMs > itemEndMs) return reject(input, "window")
        if (outgoingStartMs < a.clipStartMs + MIN_OUTGOING_PLAYED_MS) return reject(input, "window")
        val incomingStartMs = if (beatSynced) snapToBar(b.structure, entry.startMs, incomingStartFloorMs) else entry.startMs
        if (incomingStartMs < incomingStartFloorMs) return reject(input, "window")
        val incomingEndMs = incomingStartMs + durationMs
        if (incomingEndMs > (b.structure.lastSoundS * 1000).roundToLong() - MIN_INCOMING_REMAINING_MS) return reject(input, "window")
        if (dj) {
            // 出点在播放器准备窗口内（整段过渡要在条目结束前 ~2 分钟内开始），且不能落在已经播过的地方。
            if (itemEndMs - outgoingStartMs > DJ_MAX_EXIT_LEAD_MS) return reject(input, "exit_lead")
            input.outgoingPositionMs?.let { if (outgoingStartMs < it + DJ_PREPARE_MARGIN_MS) return reject(input, "exit_lead") }
        }

        val reasons = mutableListOf<String>()
        var score = 0.0

        // DJ 事件锚点（换低音 / 落拍 / 人声回来的那一刻）：落在下一首入点之后第一个段落或乐句起点上，不是重叠进度的固定位置。
        val nominalAnchor = style.eventAnchorT
        val eventAnchorT: Float? = if (dj && mode == Mode.Render && nominalAnchor != null) {
            incomingEventAnchor(b.structure, incomingStartMs, durationMs, nominalAnchor)
        } else {
            null
        }
        // Mixtape 人声分离：融合接缝的上一首在换声点之前就交给伴奏，下一首到换声点为止只出伴奏，这两段里的人声听不到，
        // 所以人声约束只看伴奏接管之前（上一首）/ 人声回来之后（下一首）的部分。
        // 换声点 = 换低音那一刻（最晚 DJ_OUTGOING_TAIL_T）：旋律接着走，忽然换了一个人唱——用户定义的理想效果（2026-10-28）。
        val stems = dj && input.stemsAvailable && anchorT == null && mode == Mode.Render && !style.handlesOutroVocal
        // 分层交接整个靠分离出的伴奏层完成，没有分离就不成立。
        if (style.stemLayers && !(stems && input.stemLayersAvailable)) return reject(input, "needs_layers")
        val stemSwapT = (eventAnchorT?.toDouble() ?: style.eventAnchorT?.toDouble() ?: DJ_INCOMING_SWAP_T).coerceAtLeast(DJ_INCOMING_RAMP_T)
        val stemTailFromMs = outgoingStartMs + (durationMs * min(DJ_OUTGOING_TAIL_T, stemSwapT)).roundToLong()
        val stemSwapMs = incomingStartMs + (durationMs * stemSwapT).roundToLong()
        val outgoingVocalEndMs = if (stems) min(audibleEndMs, stemTailFromMs) else audibleEndMs
        val incomingVocalStartMs = if (stems) stemSwapMs else incomingStartMs

        // DJ 和声混音：下一首重叠段（分离后还听得到的那段）有人声时最多移 ±1 个半音（移得多人声会变味）。
        val pitchShift = if (pitchShifts.first == 0 && pitchShifts.second == 0) 0 else {
            val incomingSung = vocalFraction(b.structure, b.vocals, incomingVocalStartMs, incomingEndMs)
            if (incomingSung > DJ_VOCAL_FREE_FRACTION) pitchShifts.second else pitchShifts.first
        }

        // 1) 和声：重叠段整体 + 衔接小节（旋律能不能接上）；移调时按移过之后的音级比较。
        val harmony = cosine(
            meanChroma(a.structure, outgoingStartMs, audibleEndMs),
            rotateChroma(meanChroma(b.structure, incomingStartMs, incomingStartMs + durationMs), pitchShift),
        )
        val junction = cosine(
            meanChroma(a.structure, audibleEndMs - barMsA.roundToLong(), audibleEndMs),
            rotateChroma(meanChroma(b.structure, incomingStartMs + (durationMs * 0.75).roundToLong(), incomingEndMs), pitchShift),
        )
        val key = keyCompatibility(a.structure, b.structure, pitchShift)
        val harmonicWeight = if (style.toleratesKeyClash) 0.5 else 1.0
        score += harmonicWeight * (HARMONY_WEIGHT * harmony + JUNCTION_WEIGHT * junction + KEY_WEIGHT * key)
        if (harmony >= 0.85) reasons += "和声贴合"
        // “听着听着变成另一首”的前提是旋律接得上：长融合里两首调性明确不合（移调也救不回）时重罚。
        if (dj && bars >= DJ_LONG_BLEND_BARS && key <= DJ_LONG_BLEND_MIN_KEY) score -= DJ_LONG_BLEND_KEY_CLASH_PENALTY
        if (pitchShift != 0) {
            // 移调本身有代价（算法瑕疵；渲染时保留共振峰、音色不变——2026-10-29 用户裁决），只有换来调性相容时才值得。
            score -= DJ_PITCH_SHIFT_COST * abs(pitchShift)
            reasons += "移调和声"
        }

        // 2) 人声：上一首在重叠后半段还在唱、两首同时在唱都要扣分；能送走人声的风格扣得少。
        // 锚点风格在切断前上一首是满音量，统计整段切断前的人声；否则只看重叠后半段。
        val vocalFrom = if (anchorT != null) outgoingStartMs else outgoingStartMs + (durationMs * 0.35).roundToLong()
        val outgoingVocal = vocalFraction(a.structure, a.vocals, vocalFrom, outgoingVocalEndMs)
        val incomingVocal = vocalFraction(
            b.structure, b.vocals, incomingVocalStartMs,
            max(incomingVocalStartMs, incomingStartMs + (durationMs * 0.6).roundToLong()),
        )
        val clash = min(outgoingVocal, incomingVocal)
        val phraseEnd = outgoingVocal > 0.1 && anchorT != null && phraseEndsNear(a.structure, a.vocals, audibleEndMs, barMsA)
        // 默认无缝没有歌词时间轴时人声位置只是估计，送走人声的风格也不打折。
        if (style.handlesOutroVocal && (dj || a.vocals != null)) {
            score -= 0.5 * outgoingVocal + 1.0 * clash
            if (phraseEnd) {
                score += 0.5
                reasons += "唱完这句送出"
            }
        } else if (stems && a.vocals != null) {
            // 人声分离 + 歌词时间轴：上一首的人声在伴奏接管点（不在句中，下面硬约束）整句唱完后交出去，下一首的人声从换声点才回来，
            // 两路人声不会同时出现——唱到接管点是“唱完这句、下一句换人”，不是被切走（2026-10-28 用户：
            // 唱完一句、下一句接另一首，两首伴奏融在一起，人声快也没事，只要不在一句中间）。只轻扣，让无人声长融合仍略占优。
            score -= DJ_STEM_OUTGOING_VOCAL_COST * outgoingVocal
        } else {
            score -= 2.0 * outgoingVocal + 3.0 * clash
        }
        // DJ：不会送走人声的风格（普通融合）不许在上一首还在唱时接——要么用回声/刹车/倒带送出，要么换出点。
        // 2026-10-27 真机：我愿意→滚滚红尘在人声未完时被 2 小节普通融合硬接。有人声分离且能核验句边时，人声在接管点干净交出，
        // 不受这条限制；没有歌词时间轴就无从判断接管点在不在句中，仍按占比拦。
        if (dj && !style.handlesOutroVocal && !(stems && a.vocals != null) && outgoingVocal > DJ_HARD_OUTGOING_VOCAL) return reject(input, "outgoing_vocal")
        // 2026-10-28 真机：上一首还在唱就被切走、下一首进来时已唱了半句。有歌词时间轴就按句子硬约束：
        // 切断点/淡出尾段不能压在一句歌词上（句尾留拖音余量），下一首真正出声的时刻不能落在句中，
        // 融合的淡入段里也不能开口（第一句会被淡入吃掉半句）。没歌词的歌仍按上面的占比规则。
        var needsStems = false
        if (dj) {
            if (a.vocals != null) {
                if (stems) {
                    // 伴奏从 stemTailFromMs 起接管：接管点不能压在一句歌词上；之后的句子都听不到，不用再管。
                    if (vocalActiveAt(a.vocals, stemTailFromMs, DJ_VOCAL_TAIL_GUARD_MS)) return reject(input, "outgoing_line_cut")
                    if (vocalMs(a.structure, a.vocals, stemTailFromMs, audibleEndMs + DJ_VOCAL_TAIL_GUARD_MS) > 0L) needsStems = true
                } else {
                    val tailGuardMs = if (style.handlesOutroVocal) DJ_VOCAL_TAIL_GUARD_ECHO_MS else DJ_VOCAL_TAIL_GUARD_MS
                    if (vocalActiveAt(a.vocals, audibleEndMs, tailGuardMs)) return reject(input, "outgoing_line_cut")
                    if (anchorT == null) {
                        val tailFromMs = outgoingStartMs + (durationMs * DJ_OUTGOING_TAIL_T).roundToLong()
                        if (vocalMs(a.structure, a.vocals, tailFromMs, audibleEndMs + DJ_VOCAL_TAIL_GUARD_MS) > DJ_OUTGOING_TAIL_MAX_VOCAL_MS) return reject(input, "outgoing_tail_vocal")
                    }
                }
            }
            if (b.vocals != null) {
                if (stems) {
                    // 下一首在换低音点之前只出伴奏，人声从换低音点回来：那一刻不能在句中（从句首进是干净的）。
                    if (vocalActiveAt(b.vocals, stemSwapMs, DJ_VOCAL_TAIL_GUARD_MS)) return reject(input, "incoming_line_cut")
                    // 2026-10-28 真机（慢冷→知足）：换声前下一首已在唱，分离出的和声层里人声残留听成“另一把声音”。
                    // 换声前不允许下一首有人声，不因为有分离而放宽（用户裁决）。
                    if (vocalMs(b.structure, b.vocals, incomingStartMs, stemSwapMs) > 0L) return reject(input, "incoming_vocal_early")
                } else {
                    // 锚点风格的下一首在切断前是静音的，真正出声在切断点；融合从淡入起点就能听见。
                    val incomingAudibleMs = incomingStartMs + if (anchorT != null) (anchorT * durationMs).roundToLong() else 0L
                    if (vocalActiveAt(b.vocals, incomingAudibleMs, DJ_VOCAL_TAIL_GUARD_MS)) return reject(input, "incoming_line_cut")
                    if (anchorT == null) {
                        // 下一首在换低音（两首交接的那一拍）之前只能是伴奏：先让它的鼓和低音接管，再开口，
                        // 听起来才像同一首歌进了下一段；在淡入段或上一首低音还在时就开口，就是“两首歌叠着”。
                        if (vocalMs(b.structure, b.vocals, incomingStartMs, stemSwapMs) > 0L) return reject(input, "incoming_vocal_early")
                    }
                }
            }
            if (style.stemLayers) {
                needsStems = true
                reasons += "分层交接"
            } else if (needsStems) {
                reasons += "人声分离"
            }
        }

        if (dj) {
            // AI 读歌：在技术上可行的候选里，优先“这句之后送出 / 从这句进”的位置（内容上的自然，而不只是数据上的对齐）。
            // 分离时上一首的人声在伴奏接管点交出去：“唱完这句之后送出”按接管点比，而不是重叠终点。
            if (input.preferredExitMs.any { abs(outgoingVocalEndMs - it) <= barMsA.roundToLong() }) {
                score += DJ_READING_BONUS * input.preferredCueWeight
                reasons += "读歌：这句之后送出"
            }
            // 分离时下一首的人声从换声点才回来：“从这句进”的那句要落在换声点上，而不是重叠起点。
            if (input.preferredEntryMs.any { (it - incomingVocalStartMs) in 0L..((if (stems) 1 else 2) * barMsB).roundToLong() }) {
                score += DJ_READING_BONUS * input.preferredCueWeight
                reasons += "读歌：从这句进"
            }
        }
        // DJ：重叠长度按配对条件给，并且不让两路主唱同时唱超过 1 小节。
        var djVocalFree: Boolean? = null
        var djConcurrentVocalMs: Long? = null
        var djPercussive: String? = null
        if (input.profile == Profile.Dj) {
            // 分离后还听得到的人声：上一首到伴奏接管点为止、下一首从人声回来起（没分离就是整个重叠段）。
            val outgoingOverlapVocal = vocalMs(a.structure, a.vocals, outgoingStartMs, outgoingVocalEndMs).toDouble() /
                (audibleEndMs - outgoingStartMs).coerceAtLeast(1L)
            val incomingOverlapVocal = vocalMs(b.structure, b.vocals, incomingVocalStartMs, incomingEndMs).toDouble() / durationMs.coerceAtLeast(1L)
            val vocalFree = outgoingOverlapVocal <= DJ_VOCAL_FREE_FRACTION && incomingOverlapVocal <= DJ_VOCAL_FREE_FRACTION
            // 有人声的重叠不能太长；分离时人声只在伴奏接管前/换声后出现、两路不叠，慢歌的 8 小节接唱可以到约 22 秒。
            val vocalMaxDurationMs = if (stems) DJ_STEM_VOCAL_MAX_DURATION_MS else DJ_VOCAL_MAX_DURATION_MS
            if (!vocalFree && (bars > DJ_VOCAL_MAX_BARS || durationMs > vocalMaxDurationMs)) return reject(input, "vocal_overlap_long")
            val concurrentMs = concurrentVocalMs(a, b, outgoingStartMs, audibleEndMs, incomingStartMs, incomingEndMs, outgoingVocalEndMs, incomingVocalStartMs)
            if (concurrentMs > barMsA.roundToLong()) return reject(input, "concurrent_vocals")
            djVocalFree = vocalFree
            djConcurrentVocalMs = concurrentMs
            if (vocalFree && bars >= DJ_LONG_BLEND_BARS) {
                score += 0.15
                reasons += "无人声长融合"
            }
            // 两边都没人声时，越长的融合越像一首歌（2 小节的接法听起来像普通切歌）；对数递增，16 小节 +0.36。
            if (vocalFree && bars > 2) score += DJ_BARS_BONUS * log2(bars / 2.0)
            if (beatSynced) score += 0.2
            // 有鼓才融合：两侧接缝都有稳定鼓点才允许 ≥8 小节的对拍长融合；一侧没鼓就只许短对拍或切法。
            if (beatSynced) {
                val percA = meanPercussive(a.structure, outgoingStartMs, audibleEndMs)
                val percB = meanPercussive(b.structure, incomingStartMs, incomingEndMs)
                djPercussive = "%.2f/%.2f".format(percA ?: -1.0, percB ?: -1.0)
                if (style.loopBed) {
                    // 循环床：上一首重叠起点两小节要有鼓且没人声才能循环；下一首前奏没鼓时才值得垫。
                    if (percA == null || percA < DJ_PERCUSSIVE_MIN) return reject(input, "no_drums")
                    // 被循环的两小节里一个字都不能有（含前一句的拖音），否则半个字会被反复播。
                    val loopEndMs = outgoingStartMs + (2 * barMsA).roundToLong()
                    if (a.vocals != null) {
                        if (vocalMs(a.structure, a.vocals, outgoingStartMs - DJ_VOCAL_TAIL_GUARD_MS, loopEndMs) > 0L) return reject(input, "loop_vocal")
                    } else if (outgoingOverlapVocal > DJ_VOCAL_FREE_FRACTION) {
                        return reject(input, "loop_vocal")
                    }
                    if (percB != null && percB >= DJ_PERCUSSIVE_MIN) {
                        score -= 0.4
                    } else {
                        score += 0.25
                        reasons += "循环床垫前奏"
                    }
                } else {
                    if (style.rollsOutgoing) {
                        // 循环滚动切的是上一首最后半小节的素材：没有鼓只会听成口吃，正在唱的人声滚起来更糟（刚好唱完一句除外）。
                        // 2026-10-27 真机：Home→What is Love? 在无鼓（0.00/0.04）、人声 0.70 的段落上做了循环滚动。
                        if (percA == null || percA < DJ_PERCUSSIVE_MIN) return reject(input, "no_drums")
                        // 被滚动的那段（切断前最后半小节）一个字都不能有；没歌词的歌按人声占比。
                        val rollFromMs = outgoingStartMs + (durationMs * DJ_ROLL_START_T).roundToLong()
                        if (a.vocals != null) {
                            if (vocalMs(a.structure, a.vocals, rollFromMs - DJ_VOCAL_TAIL_GUARD_MS, audibleEndMs) > 0L) return reject(input, "roll_vocal")
                        } else if (outgoingVocal > DJ_ROLL_MAX_VOCAL && !phraseEnd) {
                            return reject(input, "roll_vocal")
                        }
                    }
                    val weakest = listOfNotNull(percA, percB).minOrNull()
                    if (weakest != null) {
                        if (weakest < DJ_PERCUSSIVE_MIN) {
                            // 一侧没鼓：对拍本身没有东西可锁，必须对拍的风格（长融合、滤波扫频、一拍硬切、循环滚动）不成立；
                            // 可选对拍的切法（回声冻结、刹车、倒带）仍可用，只是短。
                            if (dj && style.beatmatch == BeatmatchRule.Required) return reject(input, "no_drums")
                            // DJ 可选对拍的融合靠和声与分层成立，鼓弱也能对拍叠长；其余风格没鼓就只许短对拍。
                            if (bars >= DJ_LONG_BLEND_BARS && !(style.djOnly && style.beatmatch == BeatmatchRule.Optional)) return reject(input, "no_drums")
                            score -= 0.3 * (DJ_PERCUSSIVE_MIN - weakest) / DJ_PERCUSSIVE_MIN
                        } else if (bars >= DJ_LONG_BLEND_BARS) {
                            score += DJ_PERCUSSIVE_LONG_BONUS
                            reasons += "鼓点融合"
                        }
                    }
                }
            } else if (style.loopBed) {
                return reject(input, "no_drums")
            } else if (mode == Mode.Render && bars >= DJ_LONG_BLEND_BARS && !style.stemLayers) {
                // 不对拍的长融合：两边都有稳定鼓点时两套鼓会打架，只有至少一侧没鼓的歌才能叠这么长。
                // 分层交接不受限：换段之前只有上一首的鼓，之后只有下一首的鼓，两套鼓不会叠在一起。
                val percA = meanPercussive(a.structure, outgoingStartMs, audibleEndMs)
                val percB = meanPercussive(b.structure, incomingStartMs, incomingEndMs)
                djPercussive = "%.2f/%.2f".format(percA ?: -1.0, percB ?: -1.0)
                val weakest = listOfNotNull(percA, percB).minOrNull()
                if (weakest != null && weakest >= DJ_PERCUSSIVE_MIN) return reject(input, "both_drums")
            }
            // 没对拍的接缝：速度差越大节奏越打架。长融合里速度差超过对拍上限、两边又都有节奏型就不成立，其余按差距扣分
            // （2026-11-02 真机：雨天 116 → Focus 87 的 8 小节长融合）。分层交接任一时刻只有一套鼓，只扣分。
            if (mode == Mode.Render && !beatSynced) {
                val tempoGap = tempoRatio(a.structure, b.structure)?.let { abs(it - 1.0) }
                if (tempoGap != null && tempoGap > DJ_UNSYNCED_TEMPO_FREE) {
                    val rhythmA = meanPercussive(a.structure, outgoingStartMs, audibleEndMs) ?: 1.0
                    val rhythmB = meanPercussive(b.structure, incomingStartMs, incomingEndMs) ?: 1.0
                    if (bars >= DJ_LONG_BLEND_BARS && !style.stemLayers && tempoGap > DJ_MIX_TEMPO_DELTA &&
                        min(rhythmA, rhythmB) >= DJ_BEAT_LOCK_MIN
                    ) {
                        return reject(input, "tempo_gap")
                    }
                    score -= DJ_UNSYNCED_TEMPO_PENALTY * ((tempoGap - DJ_UNSYNCED_TEMPO_FREE) / DJ_UNSYNCED_TEMPO_SPAN).coerceAtMost(1.0)
                }
            }
            if (style.stemLayers && bars > DJ_STEM_NO_DRUMS_MAX_BARS) {
                // 分层交接的前提是“任何时刻只有一套鼓、一条贝斯”；两边都没鼓的歌（钢琴弦乐抒情）和声层就是整首歌的编曲，
                // 叠 8 小节仍是两首歌同时响（2026-10-28 真机：慢冷→知足，两边和声层占比 0.99 / 0.96）。两边都没鼓只许 4 小节。
                val percA = meanPercussive(a.structure, outgoingStartMs, audibleEndMs)
                val percB = meanPercussive(b.structure, incomingStartMs, incomingEndMs)
                if ((percA ?: 0.0) < DJ_PERCUSSIVE_MIN && (percB ?: 0.0) < DJ_PERCUSSIVE_MIN) return reject(input, "no_drums")
            }
            // 像现场：下一首压在上一首无人声的尾奏上开唱。
            val firstSung = firstVocalMs(b.structure, b.vocals, incomingVocalStartMs)
            if (firstSung != null &&
                firstSung in (incomingStartMs + (durationMs * 0.25).roundToLong())..(incomingEndMs + barMsB.roundToLong())
            ) {
                val outgoingAtEntryMs = outgoingStartMs + (firstSung - incomingStartMs)
                if (vocalMs(a.structure, a.vocals, outgoingAtEntryMs, outgoingVocalEndMs) < DJ_OUTRO_VOCAL_TOLERANCE_MS) {
                    score += DJ_OVER_OUTRO_BONUS
                    reasons += "压尾奏开唱"
                }
            }
            // 换声接唱：上一首的人声停下（或交给伴奏）之后，下一首的人声开口——听众先听到旋律接着走，再忽然换了一个人唱
            // （2026-10-28 用户定义的理想效果）。一拍到一个半小节内接上就是“接唱”：唱完一句，下一句由另一首唱下去，
            // 中间两首的伴奏融在一起——用户点名的惊艳手法，人声来得快没关系，只要两边都在句子边界（上面的硬约束）。
            val lastOutgoingVoiceMs = vocalIntervals(a.structure, a.vocals, outgoingStartMs, outgoingVocalEndMs).maxOfOrNull { it.second }
            if (firstSung != null && lastOutgoingVoiceMs != null && firstSung <= incomingEndMs + barMsB.roundToLong()) {
                val gapMs = (firstSung - incomingStartMs) - (lastOutgoingVoiceMs - outgoingStartMs)
                when (gapMs) {
                    in (barMsA * DJ_SUNG_HANDOFF_MIN_BARS).roundToLong()..(barMsA * DJ_SUNG_HANDOFF_TIGHT_BARS).roundToLong() -> {
                        score += DJ_SUNG_HANDOFF_BONUS
                        reasons += "接唱"
                    }
                    in (barMsA * DJ_SUNG_HANDOFF_TIGHT_BARS).roundToLong()..(barMsA * DJ_VOICE_HANDOFF_BARS).roundToLong() -> {
                        score += DJ_VOICE_HANDOFF_BONUS
                        reasons += "换声接唱"
                    }
                    // 空得更久，中间就是一段纯伴奏，听不出是接着唱（2026-11-02 真机：我好像在哪见过你 → 克卜勒 空了约 7 秒）：只给一点加分，不算接唱。
                    in (barMsA * DJ_VOICE_HANDOFF_BARS).roundToLong()..(barMsA * 4).roundToLong() -> {
                        score += DJ_VOICE_HANDOFF_BONUS * 0.4
                    }
                }
            }
        }

        // 3) 跳过的内容：可以剪掉冗长尾奏/前奏，跳过人声代价极高。
        val outgoingSoundEndMs = (a.structure.lastSoundS * 1000).roundToLong()
        val skippedOutgoingMs = (outgoingSoundEndMs - audibleEndMs).coerceAtLeast(0L)
        val skippedOutgoingVocalMs = vocalMs(a.structure, a.vocals, audibleEndMs, outgoingSoundEndMs)
        val skippedIncomingMs = (incomingStartMs - incomingStartFloorMs).coerceAtLeast(0L)
        val skippedIncomingVocalMs = vocalMs(b.structure, b.vocals, incomingStartFloorMs, incomingStartMs)
        // DJ 有歌词时间轴时切点可核验（不在句中），接得好比放完整重要：跳过整段只收很小的代价。
        val cleanOutgoingCut = dj && a.vocals != null
        val cleanIncomingCut = dj && b.vocals != null
        if (cleanOutgoingCut) {
            if (skippedOutgoingVocalMs > LINE_EDGE_TOLERANCE_MS && insideLyricLine(a.vocals, audibleEndMs)) return reject(input, "outgoing_line_cut")
            score -= DJ_SKIP_COST * skippedOutgoingMs / 10_000.0 + DJ_SKIP_VOCAL_COST * skippedOutgoingVocalMs / 10_000.0
        } else {
            score -= 0.15 * skippedOutgoingMs / 10_000.0 + 1.5 * skippedOutgoingVocalMs / 5_000.0
        }
        if (cleanIncomingCut) {
            score -= DJ_SKIP_COST * skippedIncomingMs / 10_000.0 + DJ_SKIP_VOCAL_COST * skippedIncomingVocalMs / 10_000.0
        } else {
            score -= 0.15 * skippedIncomingMs / 10_000.0 + 3.0 * skippedIncomingVocalMs / 2_000.0
        }
        if (skippedOutgoingMs > 8_000 && skippedOutgoingVocalMs < 500) reasons += "剪掉冗长尾奏"
        var exitAfterChorus = false
        var entryAtChorus = false
        if (dj) {
            // 片段编排的底线：每首都要听够，剪过的下一首后面也要留够。
            val playedFromMs = input.outgoingPlayedFromMs ?: a.clipStartMs
            if (skippedOutgoingMs > DJ_TRIM_TOLERANCE_MS && audibleEndMs - playedFromMs < DJ_MIN_PLAYED_MS) return reject(input, "too_short")
            val incomingRemainingMs = (b.structure.lastSoundS * 1000).roundToLong() - incomingStartMs
            if (skippedIncomingMs > DJ_TRIM_TOLERANCE_MS && incomingRemainingMs < DJ_MIN_PLAYED_MS) return reject(input, "too_short")
            exitAfterChorus = choruses.first.any { audibleEndMs in (it.endMs - (barMsA / 2).roundToLong())..(it.endMs + barMsA.roundToLong()) }
            if (exitAfterChorus) {
                score += DJ_CHORUS_EXIT_BONUS
                reasons += "副歌唱完送出"
            }
            entryAtChorus = skippedIncomingMs > DJ_TRIM_TOLERANCE_MS &&
                choruses.second.any { incomingVocalStartMs in (it.startMs - barMsB.roundToLong())..(it.startMs + BAR_ALIGN_TOLERANCE_MS) }
            // 主歌接副歌：上一首唱到自己的副歌之前就交出去（它的副歌在交出人声后几小节内就要来），下一首从副歌开口——
            // 听众等着这首的副歌，来的是另一首的副歌（2026-10-28 用户点名的惊艳手法）。调性要合，不然就是撞车。
            val handoffMs = vocalIntervals(a.structure, a.vocals, outgoingStartMs, outgoingVocalEndMs).maxOfOrNull { it.second } ?: outgoingVocalEndMs
            val ownChorusNext = choruses.first.any { it.startMs in handoffMs..(handoffMs + (barMsA * DJ_CHORUS_SWAP_WINDOW_BARS).roundToLong()) }
            val chorusSwap = entryAtChorus && ownChorusNext && key >= DJ_CHORUS_SWAP_MIN_KEY
            // 不许“跳进下一首的中间”、也不许“没唱完副歌就把上一首切走”——除了主歌接副歌。
            // 2026-10-28 真机：We Don't Talk Anymore 唱完副歌后，从 Lust For Life 的 0:59 一句歌词中间段接进去（“快歌突然跳到快歌的中间，
            // 情绪和听感全部接不上”）；Wrecked 在 2:30、最后一遍副歌之前就被送走。下一首只能从头/前奏之后进（跳过的人声不超过一句的起头），
            // 上一首要把副歌唱完；分离时下一首在换声点之前的人声听不到，也算跳过。
            val skippedIncomingVocalHeardMs = vocalMs(b.structure, b.vocals, incomingStartFloorMs, incomingVocalStartMs)
            if (skippedIncomingVocalHeardMs > DJ_ENTRY_VOCAL_SKIP_MS && !chorusSwap) return reject(input, "incoming_mid_song")
            val unsungChorusAhead = choruses.first.any { it.startMs >= handoffMs - BAR_ALIGN_TOLERANCE_MS }
            val bigOutgoingVocalSkip = choruses.first.isEmpty() && skippedOutgoingVocalMs > DJ_EXIT_VOCAL_SKIP_MS
            if ((unsungChorusAhead || bigOutgoingVocalSkip) && !chorusSwap) return reject(input, "chorus_unfinished")
            if (entryAtChorus) {
                score += DJ_CHORUS_ENTRY_BONUS
                reasons += "从副歌进"
            }
            if (chorusSwap) {
                score += DJ_CHORUS_SWAP_BONUS
                reasons += "主歌接副歌"
            }
        }

        // 4) “像下一句”：下一首第一句恰好在过渡尾部开口。
        val firstVocal = firstVocalMs(b.structure, b.vocals, incomingVocalStartMs)
        if (firstVocal != null && firstVocal in (incomingStartMs + (durationMs * 0.7).roundToLong())..(incomingEndMs + barMsB.roundToLong())) {
            score += 0.6
            reasons += "下一首开口接上"
        }

        // 5) 乐句对齐：出入点都在小节线上，接缝落在乐句边界。
        if (exit.barAligned && entry.barAligned) {
            score += 0.4
            reasons += "乐句对齐"
        }
        // DJ 事件锚点加分：换低音（也是换声点）落在下一首的段落或乐句起点上，像 DJ 在 drop 上换低音。
        if (eventAnchorT != null) {
            score += DJ_EVENT_ANCHOR_BONUS
            reasons += "在段落起点换低音"
        }

        // 5b) DJ 能量衔接：上一首在过渡开始时有多燃 vs 下一首过渡结束后有多燃。上一首正在高潮、下一首却从安静的前奏/主歌进来，
        //     就是“上一秒还高亢、下一秒突然平淡”（2026-10-28 用户：Imagine Dragons《Wrecked》在 2:30 的高潮处被回声送走，
        //     接进 Ariana《hate that i made you love me》的开头）；反过来从安静处猛地冲进高潮也突兀。
        //     差得太多的出入点组合直接不成立，让规划器去找“上一首收着的地方”或“下一首的副歌”。
        var djEnergyStep: Double? = null
        if (loudRefs != null) {
            val useSong = a.energy != null && b.energy != null
            // 上一首：被切断的风格看切断前几小节，融合看过渡起点前后；下一首：过渡结束（或切断后开始出声）之后几小节。
            val outgoingFocusMs = if (anchorT != null) audibleEndMs - (2 * barMsA).roundToLong() else outgoingStartMs
            val incomingFocusMs = if (anchorT != null) incomingStartMs + (anchorT * durationMs).roundToLong() else incomingEndMs
            val before = seamEnergy(
                a, outgoingFocusMs - (2 * barMsA).roundToLong(), outgoingFocusMs + (2 * barMsA).roundToLong(), loudRefs.first, useSong,
            )
            val after = seamEnergy(b, incomingFocusMs, incomingFocusMs + (4 * barMsB).roundToLong(), loudRefs.second, useSong)
            val step = after - before
            djEnergyStep = step
            if (step < -DJ_ENERGY_DROP_MAX) return reject(input, "energy_drop")
            if (step > DJ_ENERGY_RISE_MAX) return reject(input, "energy_rise")
            when {
                step < -DJ_ENERGY_TOLERANCE -> score -= DJ_ENERGY_DROP_WEIGHT * (-step - DJ_ENERGY_TOLERANCE)
                step > DJ_ENERGY_TOLERANCE -> score -= DJ_ENERGY_RISE_WEIGHT * (step - DJ_ENERGY_TOLERANCE)
                abs(step) <= DJ_ENERGY_MATCH -> {
                    score += DJ_ENERGY_MATCH_BONUS
                    reasons += "能量衔接"
                }
            }
        }

        // 6) 响度连贯：上一首结尾与下一首满音量处的差。
        val loudA = meanLoudness(a.structure, audibleEndMs - 2 * barMsA.roundToLong(), audibleEndMs)
        val loudB = meanLoudness(b.structure, incomingEndMs, incomingEndMs + 2 * barMsB.roundToLong())
        score -= 0.04 * max(0.0, abs(loudA - loudB) - 3.0)

        // 7) 节拍：真的对拍才加分和标“节拍对齐”（2026-11-02 真机：标着节拍对齐的 9 个接缝 6 个没对拍）；
        // 实时只在速度极近时加分（辅播放器微调速对相位）。
        if (mode == Mode.Render && beatSynced) {
            score += 0.5
            reasons += "节拍对齐"
        } else if (mode == Mode.PhraseRealtime) {
            score += 0.3
        }
        if (style.energetic && !energeticPair) score -= 0.5
        if (style.ambientOnly && !ambientPair) score -= 1.0

        // 8) 风格权重、偏好时长、近期去重、用户反馈。
        score += 0.5 * (style.weight - 1.0)
        score -= 0.05 * abs(log2(bars.toDouble() / style.preferredBars.toDouble()))
        if (style.id in input.recentStyleIds) score -= RECENT_STYLE_PENALTY
        score += input.styleBias[style.id]?.toDouble() ?: 0.0

        return Scored(
            style = style,
            bars = bars,
            durationMs = durationMs,
            outgoingStartMs = outgoingStartMs,
            outgoingEndMs = outgoingEndMs,
            incomingStartMs = incomingStartMs,
            mode = mode,
            score = score,
            reasons = reasons,
            beatSynced = beatSynced,
            needsStems = needsStems,
            outgoingVocalEndMs = outgoingVocalEndMs,
            incomingVocalStartMs = incomingVocalStartMs,
            diagnostics = { mapOf(
                "style" to style.id,
                "needsStems" to needsStems,
                "bars" to bars,
                "durationMs" to durationMs,
                "exitKind" to exit.kind,
                "entryKind" to entry.kind,
                "harmony" to "%.3f".format(harmony),
                "junction" to "%.3f".format(junction),
                "key" to "%.2f".format(key),
                "outgoingVocal" to "%.2f".format(outgoingVocal),
                "incomingVocal" to "%.2f".format(incomingVocal),
                "skippedOutgoingMs" to skippedOutgoingMs,
                "skippedIncomingMs" to skippedIncomingMs,
                "loudnessGapDb" to "%.1f".format(abs(loudA - loudB)),
                "score" to "%.3f".format(score),
                "djVocalFree" to djVocalFree,
                "djConcurrentVocalMs" to djConcurrentVocalMs,
                "djPercussive" to djPercussive,
                "djExitAfterChorus" to exitAfterChorus.takeIf { dj },
                "djEntryAtChorus" to entryAtChorus.takeIf { dj },
                "playedFromMs" to input.outgoingPlayedFromMs,
                "pitchShift" to pitchShift.takeIf { it != 0 },
                "eventAnchorT" to eventAnchorT?.let { "%.2f".format(it) },
                "djEnergyStep" to djEnergyStep?.let { "%.2f".format(it) },
            ) },
            pitchShift = pitchShift,
            eventAnchorT = eventAnchorT,
        )
    }

    /**
     * 下一首入点之后、重叠结束之前的第一个段落起点（没有就用乐句起点）在过渡进度里的位置。
     * 取最接近风格名义锚点的那个；偏离太远（<0.3 或 >0.8）就不重映射，保持风格原样。
     */
    private fun incomingEventAnchor(s: TrackStructure, incomingStartMs: Long, durationMs: Long, nominal: Float): Float? {
        if (durationMs <= 0L) return null
        val endMs = incomingStartMs + durationMs
        fun pick(bars: Collection<Int>): Float? = bars.asSequence()
            .mapNotNull { barStartMs(s, it) }
            .filter { it > incomingStartMs + BAR_ALIGN_TOLERANCE_MS && it < endMs - BAR_ALIGN_TOLERANCE_MS }
            .map { ((it - incomingStartMs).toDouble() / durationMs).toFloat() }
            .filter { it in DJ_EVENT_ANCHOR_MIN..DJ_EVENT_ANCHOR_MAX }
            .minByOrNull { abs(it - nominal) }
        return pick(s.sections.map { it.startBar }) ?: pick(s.phraseStartBars.toList())
    }

    // ---------- 结构辅助 ----------

    private fun barDurationMs(s: TrackStructure): Double? {
        if (s.bars.size >= 2) {
            val spans = (1 until s.bars.size).map { (s.bars[it] - s.bars[it - 1]).toDouble() }.sorted()
            val median = spans[spans.size / 2] * 1000.0
            if (median in 600.0..6_000.0) return median
        }
        return s.bpm?.takeIf { it > 0f }?.let { 60_000.0 / it * s.beatsPerBar }
    }

    private fun tempoRatio(a: TrackStructure, b: TrackStructure): Double? {
        val bpmA = a.bpm?.toDouble()?.takeIf { it > 0 } ?: return null
        val bpmB = b.bpm?.toDouble()?.takeIf { it > 0 } ?: return null
        return listOf(bpmB / bpmA, bpmB / (2 * bpmA), 2 * bpmB / bpmA).minByOrNull { abs(it - 1.0) }
    }

    /** DJ 对拍：只看拍点网格（速度稳定、速度估计可信），不看强拍置信度；确信是三拍/复合拍的歌不对拍。 */
    private fun djBeatsReliable(s: TrackStructure): Boolean =
        s.tempoStability >= DJ_MIN_TEMPO_STABILITY && s.bpmConfidence >= DJ_MIN_BPM_CONFIDENCE &&
            (s.meter == 4 || s.meterConfidence < DJ_METER_CONFIDENCE)

    /** [fromMs, toMs) 内小节打击感均值；结构里没有该字段（旧缓存）返回 null = 未知。 */
    private fun meanPercussive(s: TrackStructure, fromMs: Long, toMs: Long): Double? {
        if (s.barPercussive.isEmpty()) return null
        val from = s.barIndexAt(fromMs / 1000f).coerceAtLeast(0)
        val to = s.barIndexAt(toMs / 1000f).coerceAtLeast(from)
        var sum = 0.0
        var n = 0
        for (i in from..to) {
            val v = s.barPercussive.getOrNull(i) ?: continue
            sum += v
            n++
        }
        return if (n == 0) null else sum / n
    }

    private fun beatsReliable(s: TrackStructure): Boolean =
        s.tempoStability >= MIN_TEMPO_STABILITY && s.bpmConfidence >= MIN_BPM_CONFIDENCE &&
            s.downbeatConfidence >= MIN_DOWNBEAT_CONFIDENCE

    private fun isEnergetic(s: TrackStructure): Boolean {
        val loud = s.barLoudnessDb.takeIf { it.isNotEmpty() }?.average() ?: return false
        val low = s.barLowEnergy.takeIf { it.isNotEmpty() }?.average() ?: return false
        return loud >= -14.0 && low >= 0.25 && s.tempoStability >= MIN_TEMPO_STABILITY
    }

    private fun isAmbient(s: TrackStructure): Boolean {
        val loud = s.barLoudnessDb.takeIf { it.isNotEmpty() }?.average() ?: return true
        return s.bpmConfidence < MIN_BPM_CONFIDENCE || s.tempoStability < 0.3 || loud < -22.0
    }

    /** 最近的小节起点；不早于 [floorMs]（下一首入点不能早于首声/裁剪起点）。 */
    private fun snapToBar(s: TrackStructure, timeMs: Long, floorMs: Long): Long {
        var best = timeMs
        var bestDistance = Long.MAX_VALUE
        for (bar in s.bars) {
            val barMs = (bar * 1000).roundToLong()
            if (barMs < floorMs) continue
            val distance = abs(barMs - timeMs)
            if (distance < bestDistance) {
                bestDistance = distance
                best = barMs
            }
        }
        return best
    }

    private fun barStartMs(s: TrackStructure, bar: Int): Long? =
        s.bars.getOrNull(bar)?.let { (it * 1000).roundToLong() }

    private fun barAlignedAt(s: TrackStructure, timeMs: Long): Boolean {
        val index = s.barIndexAt(timeMs / 1000f)
        if (index < 0) return false
        val start = (s.bars[index] * 1000).roundToLong()
        val next = s.bars.getOrNull(index + 1)?.let { (it * 1000).roundToLong() }
        return abs(timeMs - start) <= BAR_ALIGN_TOLERANCE_MS || (next != null && abs(next - timeMs) <= BAR_ALIGN_TOLERANCE_MS)
    }

    private fun meanChroma(s: TrackStructure, startMs: Long, endMs: Long): FloatArray {
        val acc = FloatArray(12)
        for (i in firstBarFrom(s, startMs) until s.bars.size) {
            val barStart = s.bars[i] * 1000f
            if (barStart >= endMs) break
            val barEnd = s.barEndS(i) * 1000f
            val overlap = min(barEnd, endMs.toFloat()) - max(barStart, startMs.toFloat())
            if (overlap <= 0f) continue
            val chroma = s.barChroma.getOrNull(i) ?: continue
            for (pc in 0 until 12) acc[pc] += chroma.getOrElse(pc) { 0f } * overlap
        }
        return acc
    }

    /** 一首歌“最响那部分”的响度：有声小节响度的 80 分位（副歌/高潮通常在这一档）。 */
    private fun loudReference(s: TrackStructure): Double {
        val first = s.barIndexAt(s.firstSoundS).coerceAtLeast(0)
        val last = s.barIndexAt(s.lastSoundS).coerceAtLeast(first)
        val values = (first..last).mapNotNull { s.barLoudnessDb.getOrNull(it)?.toDouble() }.filter { it > SILENT_BAR_DB }.sorted()
        if (values.isEmpty()) return SILENT_BAR_DB
        return values[(values.size * 0.8).toInt().coerceAtMost(values.size - 1)]
    }

    /**
     * 接缝一侧的能量 0..1：这几小节在本曲里的相对强度（比最响那部分低 [DJ_SECTION_RANGE_DB] 以上算 0），
     * 两首都有整曲能量时再与整曲能量各占一半（摇滚的主歌也比抒情歌的副歌燃）。
     */
    private fun seamEnergy(track: Track, fromMs: Long, toMs: Long, loudRefDb: Double, useSong: Boolean): Double {
        val section = (1.0 + (meanLoudness(track.structure, fromMs, toMs) - loudRefDb) / DJ_SECTION_RANGE_DB).coerceIn(0.0, 1.0)
        val song = track.energy?.takeIf { useSong } ?: return section
        return 0.5 * song + 0.5 * section
    }

    private fun meanLoudness(s: TrackStructure, startMs: Long, endMs: Long): Double {
        var weighted = 0.0
        var total = 0.0
        for (i in firstBarFrom(s, startMs) until s.bars.size) {
            if (s.bars[i] * 1000.0 >= endMs) break
            val overlap = min(s.barEndS(i) * 1000.0, endMs.toDouble()) - max(s.bars[i] * 1000.0, startMs.toDouble())
            if (overlap <= 0.0) continue
            weighted += (s.barLoudnessDb.getOrNull(i) ?: -60f) * overlap
            total += overlap
        }
        return if (total > 0.0) weighted / total else -60.0
    }

    /** 第一个可能与 [timeMs, …) 重叠的小节：起点不晚于 timeMs 的最后一个小节（小节起点递增）。 */
    private fun firstBarFrom(s: TrackStructure, timeMs: Long): Int {
        val t = timeMs / 1000f
        var lo = 0
        var hi = s.bars.size - 1
        var found = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (s.bars[mid] <= t) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in 0 until 12) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        return if (na <= 1e-12 || nb <= 1e-12) 0.5 else dot / (sqrt(na) * sqrt(nb))
    }

    /** 下一首移调 [semitones] 个半音后的音级分布。 */
    private fun rotateChroma(chroma: FloatArray, semitones: Int): FloatArray {
        if (semitones == 0) return chroma
        val out = FloatArray(12)
        for (pc in 0 until 12) out[(pc + semitones).mod(12)] = chroma[pc]
        return out
    }

    /** Camelot 距离折算的调性兼容度：同调/关系大小调/五度相邻 = 1，再远递减。[shift] = 下一首移调半音数。 */
    private fun keyCompatibility(a: TrackStructure, b: TrackStructure, shift: Int = 0): Double {
        val ka = a.key ?: return 0.5
        val kb = b.key?.let { (it + shift).mod(12) } ?: return 0.5
        if (a.keyConfidence < MIN_KEY_CONFIDENCE || b.keyConfidence < MIN_KEY_CONFIDENCE) return 0.5
        val ca = camelot(ka, a.minor == true)
        val cb = camelot(kb, b.minor == true)
        val wheel = min(abs(ca.first - cb.first), 12 - abs(ca.first - cb.first))
        val distance = wheel + if (ca.second == cb.second) 0 else 1
        return when {
            distance == 0 -> 1.0
            distance == 1 && (wheel == 0 || ca.second == cb.second) -> 1.0
            distance <= 2 -> 0.6
            distance == 3 -> 0.3
            else -> 0.0
        }
    }

    /** (Camelot 数字 0..11, 是否小调)。大调 C=8B，小调 A=8A；沿五度圈每升五度 +1。 */
    private fun camelot(tonic: Int, minor: Boolean): Pair<Int, Boolean> {
        val reference = if (minor) 9 else 0
        val fifths = ((tonic - reference).mod(12) * 7).mod(12)
        return Pair((fifths + 7).mod(12), minor)
    }

    private fun vocalMs(s: TrackStructure, vocals: LyricVocalMap?, startMs: Long, endMs: Long): Long {
        if (endMs <= startMs) return 0L
        if (vocals != null) return if (vocals.instrumental) 0L else vocals.vocalOverlapMs(startMs, endMs)
        var total = 0.0
        for (i in firstBarFrom(s, startMs) until s.bars.size) {
            if (s.bars[i] * 1000.0 >= endMs) break
            val overlap = min(s.barEndS(i) * 1000.0, endMs.toDouble()) - max(s.bars[i] * 1000.0, startMs.toDouble())
            if (overlap <= 0.0) continue
            val v = s.barVocal.getOrNull(i) ?: 0f
            if (v >= AUDIO_VOCAL_THRESHOLD) total += overlap * v
        }
        return total.roundToLong()
    }

    private fun vocalFraction(s: TrackStructure, vocals: LyricVocalMap?, startMs: Long, endMs: Long): Double {
        val span = (endMs - startMs).coerceAtLeast(1L)
        return (vocalMs(s, vocals, startMs, endMs).toDouble() / span).coerceIn(0.0, 1.0)
    }

    private fun firstVocalMs(s: TrackStructure, vocals: LyricVocalMap?, fromMs: Long): Long? {
        if (vocals != null) {
            if (vocals.instrumental) return null
            return vocals.spans.firstOrNull { it.endMs > fromMs }?.let { max(it.startMs, fromMs) }
        }
        for (i in s.bars.indices) {
            val start = (s.bars[i] * 1000).roundToLong()
            if (start < fromMs) continue
            if ((s.barVocal.getOrNull(i) ?: 0f) >= AUDIO_VOCAL_THRESHOLD) return start
        }
        return null
    }

    /** 上一首在切断点前一小节内刚好唱完一句（歌词时间轴最准）。 */
    private fun phraseEndsNear(s: TrackStructure, vocals: LyricVocalMap?, cutMs: Long, barMs: Double): Boolean {
        val window = barMs.roundToLong()
        if (vocals != null) {
            return vocals.spans.any { it.endMs in (cutMs - window)..(cutMs + BAR_ALIGN_TOLERANCE_MS) }
        }
        val bar = s.barIndexAt(cutMs / 1000f)
        return bar > 0 && (s.barVocal.getOrNull(bar - 1) ?: 0f) >= AUDIO_VOCAL_THRESHOLD &&
            (s.barVocal.getOrNull(bar) ?: 0f) < AUDIO_VOCAL_THRESHOLD
    }

    /** DJ 额外试 2/4/8/16 小节，让配对约束（有人声 ≤8 小节且 ≤15s，慢歌只剩 2–3 小节）总能找到合法长度；DJ 重叠不超过 16 小节。 */
    private fun barOptions(style: TransitionStyle, dj: Boolean): List<Int> {
        val base = listOf(style.preferredBars, style.preferredBars / 2, style.preferredBars * 2)
        val options = if (dj) base + listOf(2, 4, 8, 16) else base
        return options
            .filter { it in style.minBars..style.maxBars && it >= 1 && (!dj || it <= DJ_MAX_BARS) }
            .distinct()
    }

    /** 上一首末声前 30s、下一首首声后 30s 有明显人声：DJ 变速上限按人声段收紧。 */
    private fun vocalNearSeam(a: Track, b: Track, outgoingEndLimitMs: Long, incomingStartFloorMs: Long): Boolean =
        vocalFraction(a.structure, a.vocals, outgoingEndLimitMs - SEAM_VOCAL_WINDOW_MS, outgoingEndLimitMs) > SEAM_VOCAL_FRACTION ||
            vocalFraction(b.structure, b.vocals, incomingStartFloorMs, incomingStartFloorMs + SEAM_VOCAL_WINDOW_MS) > SEAM_VOCAL_FRACTION

    /** 过渡时间轴上两路同时有人声的毫秒数（上一首只算到被听到的终点）。 */
    private fun concurrentVocalMs(
        a: Track,
        b: Track,
        outgoingStartMs: Long,
        audibleEndMs: Long,
        incomingStartMs: Long,
        incomingEndMs: Long,
        /** 人声分离后上一首人声的可听终点 / 下一首人声的可听起点；默认整段。 */
        outgoingVocalEndMs: Long = audibleEndMs,
        incomingVocalStartMs: Long = incomingStartMs,
    ): Long {
        val outgoing = vocalIntervals(a.structure, a.vocals, outgoingStartMs, min(audibleEndMs, outgoingVocalEndMs))
            .map { (it.first - outgoingStartMs) to (it.second - outgoingStartMs) }
        val incoming = vocalIntervals(b.structure, b.vocals, max(incomingStartMs, incomingVocalStartMs), incomingEndMs)
            .map { (it.first - incomingStartMs) to (it.second - incomingStartMs) }
        var total = 0L
        for (x in outgoing) {
            for (y in incoming) total += (min(x.second, y.second) - max(x.first, y.first)).coerceAtLeast(0L)
        }
        return total
    }

    /** [startMs, endMs) 内的人声区间（源坐标）：有歌词用歌词，否则用音频人声代理的小节。 */
    private fun vocalIntervals(s: TrackStructure, vocals: LyricVocalMap?, startMs: Long, endMs: Long): List<Pair<Long, Long>> {
        if (endMs <= startMs) return emptyList()
        if (vocals != null) {
            if (vocals.instrumental) return emptyList()
            return vocals.spans.mapNotNull { span ->
                val from = max(span.startMs, startMs)
                val to = min(span.endMs, endMs)
                if (to > from) from to to else null
            }
        }
        return s.bars.indices.mapNotNull { i ->
            if ((s.barVocal.getOrNull(i) ?: 0f) < AUDIO_VOCAL_THRESHOLD) return@mapNotNull null
            val from = max((s.bars[i] * 1000).roundToLong(), startMs)
            val to = min((s.barEndS(i) * 1000).roundToLong(), endMs)
            if (to > from) from to to else null
        }
    }

    /**
     * 音色保护（2026-10-29 用户裁决：旋律可以为融合而变，音色不能变）：两首歌人声可闻的源时刻边界。
     * 渲染/实时效果链在人声可闻期间不把滤波扫进人声频段、不送回声混响；移调本身由渲染器保留共振峰。
     * 分离伴奏替代原声的那段按听不到人声算（上一首从换声点起、下一首到换声点为止）。
     */
    class VocalGuard(
        /** 上一首人声（含余量）最后可闻的源时刻；不晚于过渡起点 = 重叠段里没有人声。 */
        val outgoingVocalUntilMs: Long,
        /** 下一首人声（含余量）最早可闻的源时刻；null = 入点之后没有人声。 */
        val incomingVocalFromMs: Long?,
    )

    fun vocalGuard(a: Track, b: Track, plan: Plan): VocalGuard {
        val pad = VOCAL_GUARD_PAD_MS
        var untilMs = vocalIntervals(a.structure, a.vocals, plan.outgoingStartMs - pad, plan.outgoingEndMs + pad)
            .maxOfOrNull { it.second }?.plus(pad) ?: plan.outgoingStartMs
        plan.outgoingStem?.let { stem ->
            untilMs = min(untilMs, plan.outgoingStartMs + (plan.durationMs * stem.fromT.toDouble()).roundToLong())
        }
        // 入点附近已经在唱（含歌词时间轴误差）→ 从一开始就保护；否则找入点之后第一句/第一个有人声的小节。
        var fromMs = if (vocalMs(b.structure, b.vocals, plan.incomingStartMs - pad, plan.incomingStartMs + pad) > 0L) {
            plan.incomingStartMs - pad
        } else {
            firstVocalMs(b.structure, b.vocals, plan.incomingStartMs - pad)?.minus(pad)
        }
        plan.incomingStem?.let { stem ->
            val swapMs = plan.incomingStartMs + (plan.durationMs * stem.toT.toDouble()).roundToLong() - stem.fadeMs
            fromMs = fromMs?.let { max(it, swapMs) }
        }
        return VocalGuard(outgoingVocalUntilMs = untilMs, incomingVocalFromMs = fromMs)
    }

    /** 上一首（干声+回声）基本听不见、下一首已到满音量后的最早进度，作为主播放器接管时刻。 */
    fun handoffT(style: TransitionStyle): Float {
        var t = HANDOFF_SCAN_START
        while (t < 1f) {
            val outgoing = style.outgoing(FxParam.Gain, t)
            val incoming = style.incoming(FxParam.Gain, t)
            if (outgoing <= HANDOFF_OUTGOING_GAIN && incoming >= HANDOFF_INCOMING_GAIN) return t
            t += 0.01f
        }
        return 0.98f
    }

    internal const val MIXTAPE_RHYTHMIC_STYLE = "dj-stem-swap"
    internal const val MIXTAPE_HARMONY_STYLE = "mixtape-harmony-handoff"
    const val MIXTAPE_VOCAL_STYLE = "mixtape-melody-vocal"
    const val MIXTAPE_MELODY_FROM_T = 0.22f
    const val MIXTAPE_MELODY_FADE_MS = 250L
    const val MIXTAPE_VOCAL_TO_T = 0.62f
    const val MIXTAPE_VOCAL_FADE_MS = 420L
    private const val MIXTAPE_MIN_OVERLAP_MS = 2_400L
    internal const val MIN_AGENT_OVERLAP_MS = 600L
    private const val MIXTAPE_MAX_OVERLAP_MS = 9_000L
    private const val MIXTAPE_UNALIGNED_MAX_MS = 4_500L
    private const val MIXTAPE_RHYTHM_MIN = 0.15
    private const val MIXTAPE_LEVEL_REFERENCE_MS = 6_000L
    private const val MIXTAPE_OUTRO_LEVEL_ALLOWANCE_DB = 10.0
    private const val MIXTAPE_MIN_OUTGOING_PRESENCE_DB = -13.0
    private const val MIXTAPE_PREROLL_MS = 150L
    private const val MIXTAPE_VOCAL_PAD_MS = 450L
    private const val MIXTAPE_VOCAL_MIN_EXPOSURE_MS = 600L
    private const val MIN_BARS_FOR_PLANNING = 8
    private const val MAX_RENDER_TEMPO_DELTA = 0.08
    private const val MAX_REALTIME_TEMPO_DELTA = 0.035
    private const val MIN_TEMPO_STABILITY = 0.55f
    private const val MIN_BPM_CONFIDENCE = 0.2f
    private const val MIN_DOWNBEAT_CONFIDENCE = 0.15f
    private const val MIN_KEY_CONFIDENCE = 0.03f
    // 过渡必须在条目结束前完成交接：辅播放器起播有延迟，留足余量防止主播放器先自然进入下一首。
    private const val ITEM_END_GUARD_MS = 1_500L
    private const val MAX_EXIT_SEARCH_MS = 75_000L
    private const val MIN_EXIT_BEFORE_END_MS = 4_000L
    private const val MAX_ENTRY_SEARCH_MS = 45_000L
    private const val MIN_ENTRY_SKIP_MS = 1_000L
    private const val MIN_DURATION_MS = 2_000L
    private const val MAX_RENDER_DURATION_MS = 35_000L
    private const val MAX_PHASE_DURATION_MS = 24_000L
    private const val MAX_UNSYNCED_DURATION_MS = 12_000L
    private const val MIN_FADE_EXIT_MS = 4_000L
    private const val NORMAL_PLAIN_STYLE_ID = "plain-crossfade"
    private const val NORMAL_RENDER_STYLE_ID = "blend-bass-swap"
    private const val NORMAL_PLAIN_MIN_MS = 2_600L
    private const val NORMAL_PLAIN_PREFERRED_MS = 4_200L
    private const val NORMAL_PLAIN_MAX_MS = 5_500L
    private const val NORMAL_PLAIN_END_GUARD_MS = 150L
    private const val NORMAL_RENDER_BARS = 2
    private const val NORMAL_RENDER_MIN_LOCAL_BEATS = 6
    private const val NORMAL_RENDER_MIN_MS = 2_800L
    private const val NORMAL_RENDER_MAX_MS = 5_000L
    private const val NORMAL_MAX_TAIL_SKIP_MS = 2_400L
    private const val NORMAL_PREROLL_MS = 180L
    private const val NORMAL_MAX_INTRO_SKIP_MS = 500L
    private const val NORMAL_VOCAL_TAIL_GUARD_MS = 600L
    private const val NORMAL_VOCAL_HEAD_GUARD_MS = 750L
    /** 帧边界吸附、B 拍相位修正和渲染过渡到原声的余量。 */
    private const val NORMAL_RENDER_PAD_MS = 250L
    private const val NORMAL_RENDER_TEMPO_DELTA = 0.04
    /** Rust 渲染器允许局部拍网格相对计划速度比的最大修正。 */
    private const val NORMAL_RENDER_RATIO_REFINEMENT = 0.03
    private const val NORMAL_RHYTHM_MIN = 0.08
    private const val NORMAL_RENDER_PULSE_ERROR_MS = 60.0
    private const val NORMAL_PLAIN_PULSE_ERROR_MS = 70.0
    private const val NORMAL_RENDER_HARMONY_MIN = 0.62
    private const val NORMAL_PLAIN_HARMONY_MIN = 0.54
    private const val NORMAL_LOUDNESS_GAP_DB = 8.0
    private const val NORMAL_MIN_SCORE = 0.65
    private const val MIN_OUTGOING_PLAYED_MS = 30_000L
    private const val MIN_INCOMING_REMAINING_MS = 30_000L
    private const val BAR_ALIGN_TOLERANCE_MS = 80L
    private const val AUDIO_VOCAL_THRESHOLD = 0.5f
    private const val HARMONY_WEIGHT = 1.6
    private const val JUNCTION_WEIGHT = 0.8
    private const val KEY_WEIGHT = 0.6
    private const val RECENT_STYLE_PENALTY = 0.3
    private const val JITTER = 0.05
    private const val HANDOFF_SCAN_START = 0.5f
    private const val HANDOFF_OUTGOING_GAIN = 0.16f
    private const val HANDOFF_INCOMING_GAIN = 0.95f
    private const val DJ_VOCAL_TEMPO_DELTA = 0.04
    private const val DJ_VOCAL_FREE_FRACTION = 0.08
    private const val DJ_VOCAL_MAX_BARS = 8
    private const val DJ_VOCAL_MAX_DURATION_MS = 15_000L
    private const val DJ_MAX_BARS = 32
    private const val DJ_LONG_BLEND_BARS = 8
    /** 分层交接在两边都没鼓时的最长重叠（小节）。 */
    private const val DJ_STEM_NO_DRUMS_MAX_BARS = 4
    private const val DJ_OVER_OUTRO_BONUS = 0.8
    private const val DJ_OUTRO_VOCAL_TOLERANCE_MS = 400L
    private const val SEAM_VOCAL_WINDOW_MS = 30_000L
    private const val SEAM_VOCAL_FRACTION = 0.15
    private const val DJ_MAX_EXIT_SEARCH_MS = 110_000L
    private const val DJ_MAX_ENTRY_SEARCH_MS = 100_000L
    // SmartAutoMixer 最多提前 130s 准备；含渲染导入段 3s、准备余量 9s，过渡起点离条目结束不超过 112s。
    private const val DJ_MAX_EXIT_LEAD_MS = 112_000L
    private const val DJ_PREPARE_MARGIN_MS = 12_000L
    private const val DJ_MAX_EXITS = 18
    private const val DJ_MAX_ENTRIES = 14
    private const val DJ_MIN_PLAYED_MS = 60_000L
    private const val DJ_TRIM_TOLERANCE_MS = 8_000L
    private const val DJ_SKIP_COST = 0.04
    private const val DJ_SKIP_VOCAL_COST = 0.08
    private const val DJ_CHORUS_EXIT_BONUS = 0.45
    private const val DJ_CHORUS_ENTRY_BONUS = 0.35
    private const val LINE_EDGE_TOLERANCE_MS = 150L
    // 真实 DJ 过渡 86% 变速 <5%、94.5% <10%（Kim 等 ISMIR 2020）；超过 8% 的 WSOLA 变速鼓点会出双影。
    /** 对拍变速上限：排歌已把相邻速度差压到 6% 内，变速再大就能听出“被处理过”；人声附近 3%。 */
    private const val DJ_MIX_TEMPO_DELTA = 0.06
    private const val DJ_MIX_VOCAL_TEMPO_DELTA = 0.03
    /** DJ/Mixtape 接缝最短小节数：一个乐句。 */
    private const val DJ_MIN_BARS = 4
    /** AI 读歌给的送出句/进入句命中时的加分。 */
    private const val DJ_READING_BONUS = 0.45
    /** 换声接唱：上一首人声停下后半到四小节内下一首开口（旋律连着、忽然换人唱）的加分。 */
    private const val DJ_VOICE_HANDOFF_BONUS = 0.5
    /**
     * 能量衔接（0..1 的能量差）：±[DJ_ENERGY_TOLERANCE] 内不扣分、±[DJ_ENERGY_MATCH] 内加分；掉得比升得更难受，扣得更重；
     * 掉超过 [DJ_ENERGY_DROP_MAX] / 冲超过 [DJ_ENERGY_RISE_MAX] 的出入点组合不成立。段落强度 12 dB 量程。
     */
    private const val DJ_ENERGY_TOLERANCE = 0.12
    private const val DJ_ENERGY_MATCH = 0.06
    private const val DJ_ENERGY_MATCH_BONUS = 0.2
    private const val DJ_ENERGY_DROP_WEIGHT = 3.0
    private const val DJ_ENERGY_RISE_WEIGHT = 2.0
    private const val DJ_ENERGY_DROP_MAX = 0.35
    private const val DJ_ENERGY_RISE_MAX = 0.45
    private const val DJ_SECTION_RANGE_DB = 12.0
    private const val SILENT_BAR_DB = -50.0
    /** 接唱：上一首唱完一句后一拍到一个半小节内，下一首开口（比宽松的换声接唱更“接”）。 */
    private const val DJ_SUNG_HANDOFF_MIN_BARS = 0.25
    private const val DJ_SUNG_HANDOFF_TIGHT_BARS = 1.5
    private const val DJ_SUNG_HANDOFF_BONUS = 0.9
    /** 主歌接副歌：上一首交出人声后几小节内本该进它自己的副歌；调性相容度下限与加分（要抵过跳过它副歌的代价）。 */
    private const val DJ_CHORUS_SWAP_WINDOW_BARS = 3.0
    private const val DJ_CHORUS_SWAP_MIN_KEY = 0.6
    private const val DJ_CHORUS_SWAP_BONUS = 0.9
    /** 下一首入点最多跳过这么多听得见的人声（一句的起头）；上一首没有副歌信息时最多跳过这么多人声。超过只许主歌接副歌。 */
    private const val DJ_ENTRY_VOCAL_SKIP_MS = 4_000L
    private const val DJ_EXIT_VOCAL_SKIP_MS = 15_000L
    /** 人声分离时上一首唱到伴奏接管点的轻扣（不分离时是 2.0）。 */
    private const val DJ_STEM_OUTGOING_VOCAL_COST = 0.3
    private const val DJ_STEM_VOCAL_MAX_DURATION_MS = 22_000L
    /** 长融合里调性明确不合（keyCompatibility 不高于此值，即 Camelot 距离 ≥3）的重罚：旋律接不上就不像一首歌。 */
    private const val DJ_LONG_BLEND_MIN_KEY = 0.3
    private const val DJ_LONG_BLEND_KEY_CLASH_PENALTY = 0.6
    /** 融合风格没有声明换低音点时按一半算：下一首在此之前不开口。 */
    private const val DJ_INCOMING_SWAP_T = 0.5
    private const val DJ_EVENT_ANCHOR_BONUS = 0.3
    private const val DJ_EVENT_ANCHOR_MIN = 0.3f
    private const val DJ_EVENT_ANCHOR_MAX = 0.8f
    /** 有鼓才融合：两侧接缝小节打击感都 ≥ 此值才允许 ≥8 小节的对拍长融合。 */
    private const val DJ_PERCUSSIVE_MIN = 0.35
    /** 对拍的下限：接缝一侧小节打击感低于此值才算没有节奏型、不对拍（用户的歌接缝处普遍 0.1–0.2）。 */
    private const val DJ_BEAT_LOCK_MIN = 0.08
    /** 没对拍时速度差在此之内不扣分；超过后在 [DJ_UNSYNCED_TEMPO_SPAN] 内线性扣到 [DJ_UNSYNCED_TEMPO_PENALTY]。 */
    private const val DJ_UNSYNCED_TEMPO_FREE = 0.03
    private const val DJ_UNSYNCED_TEMPO_SPAN = 0.10
    private const val DJ_UNSYNCED_TEMPO_PENALTY = 1.0
    /** 换声接唱：上一首人声停下后最多空这么多小节，下一首开口，才算接着唱。 */
    private const val DJ_VOICE_HANDOFF_BARS = 2
    private const val DJ_PERCUSSIVE_LONG_BONUS = 0.2
    /** 循环滚动允许的上一首人声占比上限（没歌词时间轴时用；除非切点恰好在一句唱完处）。 */
    private const val DJ_ROLL_MAX_VOCAL = 0.35
    /** 循环滚动从过渡窗口的这个比例开始滚（风格 JSON 里 roll 自动化的起点）。 */
    private const val DJ_ROLL_START_T = 0.25
    /** 句尾拖音余量：切断点/循环段至少离上一句唱完这么久；回声/刹车能接住拖音，余量可以短一些。 */
    private const val DJ_VOCAL_TAIL_GUARD_MS = 500L
    /** 音色保护给人声区间两头各留的余量（歌词时间轴误差 + 拖音）。 */
    private const val VOCAL_GUARD_PAD_MS = 400L
    private const val DJ_VOCAL_TAIL_GUARD_ECHO_MS = 250L
    /** 融合：上一首从过渡的这个比例起已明显变轻，之后最多允许这么多人声。 */
    private const val DJ_OUTGOING_TAIL_T = 0.6
    private const val DJ_OUTGOING_TAIL_MAX_VOCAL_MS = 120L
    /** 融合：下一首淡入到满音量占过渡的比例（风格 JSON 里 incoming gain 的拐点），淡入段里不能开口。 */
    private const val DJ_INCOMING_RAMP_T = 0.25
    /** 拍号判定置信度 ≥ 此值且不是四拍的歌，DJ 不对拍（三拍/复合拍按 4 拍网格对会错位）。 */
    private const val DJ_METER_CONFIDENCE = 0.5f
    /** DJ：重叠后半段上一首人声占比超过此值时，不会送走人声的普通融合风格直接否决。 */
    private const val DJ_HARD_OUTGOING_VOCAL = 0.2
    /** DJ：无人声融合按 log2(小节/2) 加分的系数。 */
    private const val DJ_BARS_BONUS = 0.12
    private const val DJ_MIN_TEMPO_STABILITY = 0.45f
    private const val DJ_MIN_BPM_CONFIDENCE = 0.15f
    private const val DJ_MAX_RENDER_DURATION_MS = 48_000L
    private const val DJ_GENERIC_STYLE_PENALTY = 0.6
    /** DJ 专用风格的最好方案低于这个分数就算“凑合”，让普通风格一起比。 */
    private const val DJ_GROUP_MIN_SCORE = 0.5
    private const val DJ_SHIFT_KEY_CONFIDENCE = 0.08f
    private const val DJ_PITCH_SHIFT_COST = 0.15
    private const val DJ_MIN_RECOVERY_MS = 6_000L
    private const val DJ_MAX_RECOVERY_MS = 16_000L
}
