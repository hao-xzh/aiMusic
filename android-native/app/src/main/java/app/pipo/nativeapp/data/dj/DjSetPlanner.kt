package app.pipo.nativeapp.data.dj

import app.pipo.nativeapp.data.AudioFeatures
import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PipoGraph
import app.pipo.nativeapp.data.TrackLanguage
import app.pipo.nativeapp.data.TrackStructure
import app.pipo.nativeapp.playback.transition.TrackEnergy
import kotlin.math.abs
import kotlin.math.min

/** DJ 编排只关心“中文 / 英文 / 其它”三块；推断不了的不计入配比，也不打断语种块。 */
enum class DjLanguage { Chinese, English, Other, Unknown }

/**
 * DJ 续播的无人值守过滤：DJ版、串烧、Remix、Live、伴奏、加速/降速、片段、铃声等衍生版本会污染召回，
 * 整场 DJ 只要原版录音。只在 DJ 续播源里使用；用户风格方向明确点到的标记（如 live）放行。
 */
object DjVersionFilter {
    private val bracketed = Regex("[(（\\[【「『]([^)）\\]】」』]*)[)）\\]】」』]")
    private val versionMarker = Regex(
        "\\b(?:dj|remix|remixed|live|instrumental|inst|off ?vocal|karaoke|ktv|sped ?up|speed ?up|slowed|nightcore|" +
            "reverb|8d|medley|mashup|tv ?size|tv ?ver|cut)\\b|" +
            "现场|演唱会|伴奏|纯音乐|片段|加速|降速|倍速|铃声|串烧|抖音|车载|电音版|慢摇|0\\.\\d+x|1\\.\\d+x",
        RegexOption.IGNORE_CASE,
    )
    private val titleMarker = Regex(
        "dj版|串烧|铃声|抖音|车载|加速版|降速版|0\\.\\d+x|1\\.\\d+x|\\bsped ?up\\b|\\bnightcore\\b|\\bmedley\\b|\\bmashup\\b",
        RegexOption.IGNORE_CASE,
    )
    private val suffixMarker = Regex("\\s[-–—]\\s*(.+)$")
    private val albumMarker = Regex("演唱会|现场|串烧|抖音|车载|\\blive\\b|\\bdj\\b", RegexOption.IGNORE_CASE)

    /** 命中的衍生版本标记；null = 原版。 */
    fun derivativeMarker(track: NativeTrack, allowedHints: List<String> = emptyList()): String? {
        val allowed = allowedHints.joinToString(" ").lowercase()
        fun pick(match: String?): String? = match?.lowercase()?.takeUnless { it.isNotBlank() && it in allowed }
        val title = track.title
        titleMarker.find(title)?.value?.let { pick(it) }?.let { return it }
        for (group in bracketed.findAll(title)) {
            versionMarker.find(group.groupValues[1])?.value?.let { pick(it) }?.let { return it }
        }
        suffixMarker.find(title)?.groupValues?.get(1)?.let { suffix ->
            versionMarker.find(suffix)?.value?.let { pick(it) }?.let { return it }
        }
        albumMarker.find(track.album)?.value?.let { pick(it) }?.let { return "album:$it" }
        return null
    }

    fun isDerivative(track: NativeTrack, allowedHints: List<String> = emptyList()): Boolean =
        derivativeMarker(track, allowedHints) != null
}

object DjTrackTraits {
    /** 语义资料可信时用它；否则按标题+歌手的字符集粗判（周杰伦《Mojito》= 中文，有假名/谚文 = 其它）。 */
    fun language(track: NativeTrack): DjLanguage {
        val profile = runCatching { PipoGraph.trackSemanticStore.get(track.id) }.getOrNull()
        if (profile != null && profile.languageConfidence >= 0.6) {
            when (profile.language) {
                TrackLanguage.Mandarin, TrackLanguage.Cantonese -> return DjLanguage.Chinese
                TrackLanguage.English -> return DjLanguage.English
                TrackLanguage.Japanese, TrackLanguage.Korean -> return DjLanguage.Other
                TrackLanguage.Instrumental -> return DjLanguage.Unknown
                TrackLanguage.Mixed, TrackLanguage.Unknown -> Unit
            }
        }
        var han = 0
        var latin = 0
        var other = 0
        for (ch in "${track.title} ${track.artist}") {
            when (Character.UnicodeScript.of(ch.code)) {
                Character.UnicodeScript.HAN -> han++
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL -> other++
                Character.UnicodeScript.LATIN -> latin++
                else -> Unit
            }
        }
        return when {
            other > 0 -> DjLanguage.Other
            han > 0 -> DjLanguage.Chinese
            latin >= 3 -> DjLanguage.English
            else -> DjLanguage.Unknown
        }
    }

    fun features(track: NativeTrack): AudioFeatures? =
        runCatching { PipoGraph.audioFeaturesStore.get(track.id) }.getOrNull()

    fun structure(track: NativeTrack): TrackStructure? =
        runCatching { PipoGraph.trackStructureStore.structure(track.id) }.getOrNull()
}

/**
 * DJ set 编排：在口味准入的候选里，按“可混性 + 语种块 + 能量走向 + 歌手间隔”排出一批。
 *
 * 口味分是准入门槛（每个语种只收口味排名靠前的一段），可混性只用于排序；
 * 先贪心逐首挑，再做有限轮的两两交换改进（同 SeamlessQueueOptimizer 的局部交换思路）。
 * 缺分析的歌各项按中性分处理，不会因为没分析就被挤掉。
 */
internal object DjSetPlanner {
    class Candidate(
        val track: NativeTrack,
        /** 召回顺序即口味排序，0 = 最想推。 */
        val tasteRank: Int,
        val language: DjLanguage,
    ) {
        val features: AudioFeatures? = DjTrackTraits.features(track)
        val structure: TrackStructure? = DjTrackTraits.structure(track)
        val artistKey: String = artistKey(track)
        val energy: Double? = energyOf(features)
        /** 整首歌有多“燃”（与 DJ 接缝能量衔接同一把尺）。 */
        val songEnergy: Double? = TrackEnergy.song(features)
    }

    /** 歌手间隔/配额用的主歌手键（合作曲只看第一位）。 */
    fun artistKey(track: NativeTrack): String =
        track.artist.split("/", "&", ",", "、").firstOrNull()?.trim()?.lowercase().orEmpty()

    class Result(
        val ordered: List<Candidate>,
        val admittedCount: Int,
        val languageCounts: Map<DjLanguage, Int>,
        val meanMix: Double,
    )

    fun order(
        anchor: Candidate?,
        /** 最近已排进 set 的歌（旧→新），用于语种块和歌手间隔。 */
        history: List<Candidate>,
        candidates: List<Candidate>,
        params: DjMode.Params,
        want: Int,
        /** 每个语种最多收多少首口味靠前的候选；电台整串排歌时放大，续播一批 8 首时用默认值。 */
        admitPerLanguage: Int = ADMIT_PER_LANGUAGE,
        /** 电台整串排歌：相邻速度差 >6% 或调性冲突按硬约束扣分（接缝只许长融合，接不上就换歌），续播一批不开。 */
        strictChain: Boolean = false,
    ): Result {
        val admitted = admit(candidates, params, admitPerLanguage)
        if (admitted.isEmpty()) return Result(emptyList(), 0, emptyMap(), 0.0)
        val greedy = ArrayList<Candidate>(want)
        val pool = admitted.toMutableList()
        while (greedy.size < want && pool.isNotEmpty()) {
            val best = pool.maxBy { slotScore(anchor, history, greedy, it, params, want, strictChain) }
            greedy.add(best)
            pool.remove(best)
        }
        val improved = localSwapImprove(anchor, history, greedy, params, want, strictChain)
        val mixes = (listOfNotNull(anchor) + improved).zipWithNext().map { (a, b) -> mixability(a, b) }
        return Result(
            ordered = improved,
            admittedCount = admitted.size,
            languageCounts = improved.groupingBy { it.language }.eachCount(),
            meanMix = mixes.takeIf { it.isNotEmpty() }?.average() ?: 0.0,
        )
    }

    /**
     * 整串最优（束搜索）：每一步只允许接缝成立的相邻（[seamScore] 非 null），总分 = 逐槽位分
     * （口味 / 可混 / 语种 / 能量 / 歌手间隔 / 速度调性硬约束）+ [SEAM_WEIGHT] × 接缝分 + [adjacencyBonus]（AI 读歌的内容连贯）。
     * 凑不满 [want] 时取最长的最优链——宁可短，也不塞一个接不上的位置。
     */
    fun chain(
        candidates: List<Candidate>,
        params: DjMode.Params,
        want: Int,
        admitPerLanguage: Int,
        seamScore: (Candidate, Candidate) -> Double?,
        adjacencyBonus: (Candidate, Candidate) -> Double = { _, _ -> 0.0 },
        beamWidth: Int = BEAM_WIDTH,
        /** false = 不按语种成块排（Mixtape：中英文怎么接都行，只看接不接得上，2026-10-28 用户）。 */
        languageBlocks: Boolean = true,
        /** 重分配时可沿一条已经成立的短串继续找；前缀也使用同样的相邻门槛。 */
        prefixIds: List<String> = emptyList(),
    ): Result {
        val admitted = admit(candidates, params, admitPerLanguage)
        if (admitted.isEmpty()) return Result(emptyList(), 0, emptyMap(), 0.0)
        class State(val path: List<Candidate>, val score: Double)
        var beam = if (prefixIds.isEmpty()) {
            admitted
                .map { State(listOf(it), slotScore(null, emptyList(), emptyList(), it, params, want, true, languageBlocks)) }
                .sortedByDescending { it.score }
                .take(beamWidth)
        } else {
            val byId = admitted.associateBy { it.track.id }
            val prefix = prefixIds.take(want).distinct().mapNotNull { byId[it] }
            if (prefix.size != prefixIds.size) return Result(emptyList(), admitted.size, emptyMap(), 0.0)
            val score = scoreChain(prefix, params, want, seamScore, adjacencyBonus, languageBlocks)
                ?: return Result(emptyList(), admitted.size, emptyMap(), 0.0)
            listOf(State(prefix, score))
        }
        var best = beam.first()
        while (beam.isNotEmpty() && beam.first().path.size < want) {
            val next = ArrayList<State>()
            for (state in beam) {
                val last = state.path.last()
                for (candidate in admitted) {
                    if (state.path.any { it.track.id == candidate.track.id }) continue
                    val seam = seamScore(last, candidate) ?: continue
                    val score = state.score +
                        slotScore(null, emptyList(), state.path, candidate, params, want, true, languageBlocks) +
                        SEAM_WEIGHT * seam.coerceIn(-1.0, 4.0) +
                        adjacencyBonus(last, candidate)
                    next += State(state.path + candidate, score)
                }
            }
            if (next.isEmpty()) break
            // 同一组歌、同一末尾只留最好的排列，免得 beam 被同一组歌的不同顺序占满。
            beam = next
                .groupBy { s -> s.path.map { it.track.id }.toSet() to s.path.last().track.id }
                .values.map { group -> group.maxBy { it.score } }
                .sortedByDescending { it.score }
                .take(beamWidth)
            val head = beam.first()
            if (head.path.size > best.path.size || (head.path.size == best.path.size && head.score > best.score)) best = head
        }
        val ordered = best.path
        val mixes = ordered.zipWithNext().map { (a, b) -> mixability(a, b) }
        return Result(
            ordered = ordered,
            admittedCount = admitted.size,
            languageCounts = ordered.groupingBy { it.language }.eachCount(),
            meanMix = mixes.takeIf { it.isNotEmpty() }?.average() ?: 0.0,
        )
    }

    /**
     * 给定顺序按 [chain] 同一把尺打分（AI 故事排序 vs 束搜索的链比较用）；某个相邻接缝不成立（[seamScore] 为 null）返回 null。
     */
    fun scoreChain(
        ordered: List<Candidate>,
        params: DjMode.Params,
        want: Int,
        seamScore: (Candidate, Candidate) -> Double?,
        adjacencyBonus: (Candidate, Candidate) -> Double = { _, _ -> 0.0 },
        languageBlocks: Boolean = true,
    ): Double? {
        if (ordered.isEmpty()) return null
        var total = slotScore(null, emptyList(), emptyList(), ordered[0], params, want, true, languageBlocks)
        for (index in 1 until ordered.size) {
            val previous = ordered[index - 1]
            val candidate = ordered[index]
            val seam = seamScore(previous, candidate) ?: return null
            total += slotScore(null, emptyList(), ordered.subList(0, index), candidate, params, want, true, languageBlocks) +
                SEAM_WEIGHT * seam.coerceIn(-1.0, 4.0) +
                adjacencyBonus(previous, candidate)
        }
        return total
    }

    /** 每个语种只收口味排名前 [ADMIT_PER_LANGUAGE] 的候选；“只要中文/英文”时其它语种不进池。 */
    private fun admit(candidates: List<Candidate>, params: DjMode.Params, admitPerLanguage: Int): List<Candidate> {
        val only = when (params.languageMix) {
            DjMode.LanguageMix.ChineseOnly -> DjLanguage.Chinese
            DjMode.LanguageMix.EnglishOnly -> DjLanguage.English
            else -> null
        }
        return candidates
            .filter { only == null || it.language == only || it.language == DjLanguage.Unknown }
            .sortedBy { it.tasteRank }
            .groupBy { it.language }
            .values
            .flatMap { it.take(admitPerLanguage) }
            .sortedBy { it.tasteRank }
    }

    private fun localSwapImprove(
        anchor: Candidate?,
        history: List<Candidate>,
        start: List<Candidate>,
        params: DjMode.Params,
        want: Int,
        strictChain: Boolean,
    ): List<Candidate> {
        if (start.size <= 2) return start
        var best = start
        var bestScore = sequenceScore(anchor, history, best, params, want, strictChain)
        repeat(MAX_SWAP_ROUNDS) {
            var improved = false
            for (i in best.indices) {
                for (j in i + 1 until best.size) {
                    val candidate = best.toMutableList().also { java.util.Collections.swap(it, i, j) }
                    val score = sequenceScore(anchor, history, candidate, params, want, strictChain)
                    if (score > bestScore + 0.001) {
                        best = candidate
                        bestScore = score
                        improved = true
                    }
                }
            }
            if (!improved) return best
        }
        return best
    }

    private fun sequenceScore(
        anchor: Candidate?,
        history: List<Candidate>,
        sequence: List<Candidate>,
        params: DjMode.Params,
        want: Int,
        strictChain: Boolean,
    ): Double {
        var total = 0.0
        for (index in sequence.indices) {
            total += slotScore(anchor, history, sequence.subList(0, index), sequence[index], params, want, strictChain)
        }
        return total
    }

    private fun slotScore(
        anchor: Candidate?,
        history: List<Candidate>,
        placed: List<Candidate>,
        candidate: Candidate,
        params: DjMode.Params,
        want: Int,
        strictChain: Boolean = false,
        languageBlocks: Boolean = true,
    ): Double {
        val previous = placed.lastOrNull() ?: anchor
        val taste = 1.0 - candidate.tasteRank.coerceAtMost(TASTE_RANK_SCALE) / TASTE_RANK_SCALE.toDouble()
        val mix = previous?.let { mixability(it, candidate) } ?: 0.5
        val recent = (history + listOfNotNull(anchor) + placed)
        val language = if (languageBlocks) languageScore(recent, candidate, params) else 0.0
        val energy = energyScore(previous, candidate, params, placed.size, want)
        val sameAlbumAsPrevious = !languageBlocks && strictChain && previous != null &&
            candidate.artistKey == previous.artistKey && candidate.track.album.isNotBlank() &&
            candidate.track.album.trim().equals(previous.track.album.trim(), ignoreCase = true)
        val artistPenalty = if (!sameAlbumAsPrevious && candidate.artistKey.isNotBlank() &&
            recent.takeLast(ARTIST_SPACING).any { it.artistKey == candidate.artistKey }
        ) {
            if (!languageBlocks && strictChain) 0.35 else 1.0
        } else 0.0
        // 相邻两首速度差太大只能硬切、不能融合：单独再扣一笔，别让口味分和歌手间隔把 112→148 这种跳跃排到相邻。
        val tempoJump = previous?.let { tempoJumpPenalty(it, candidate) } ?: 0.0
        // 整串像一首歌：相邻速度差超过对拍上限只能硬切、调性冲突融合会打架，这两种组合在电台排歌里几乎不允许相邻。
        val chain = if (strictChain && previous != null) chainPenalty(previous, candidate) else 0.0
        return TASTE_WEIGHT * taste + MIX_WEIGHT * mix + language + ENERGY_WEIGHT * energy -
            artistPenalty - tempoJump - chain
    }

    private fun chainPenalty(a: Candidate, b: Candidate): Double {
        var penalty = 0.0
        val delta = tempoDelta(a, b)
        if (delta != null && delta > STRICT_TEMPO_DELTA) penalty += STRICT_TEMPO_PENALTY
        if (keyScore(a, b) <= STRICT_KEY_CLASH_SCORE) penalty += STRICT_KEY_PENALTY
        // 相邻两首整体能量差太多：一首燃的摇滚后面直接接一首轻的抒情，接缝做得再顺也像“突然泄了气”
        // （2026-10-28 用户：梦龙 → Ariana）。能量要一档一档地走。
        val ea = a.songEnergy
        val eb = b.songEnergy
        if (ea != null && eb != null) {
            val gap = abs(ea - eb)
            if (gap > STRICT_ENERGY_GAP) penalty += STRICT_ENERGY_PENALTY * (gap - STRICT_ENERGY_GAP) / STRICT_ENERGY_GAP
        }
        return penalty
    }

    private fun tempoJumpPenalty(a: Candidate, b: Candidate): Double {
        val delta = tempoDelta(a, b) ?: return 0.0
        return when {
            delta > 0.12 -> TEMPO_JUMP_PENALTY
            delta > 0.08 -> TEMPO_JUMP_PENALTY * 0.4
            else -> 0.0
        }
    }

    /** 两首速度最接近 1:1 / 2:1 / 1:2 的相对偏差；任一首没有可信 BPM 返回 null。 */
    private fun tempoDelta(a: Candidate, b: Candidate): Double? {
        val bpmA = bpmOf(a) ?: return null
        val bpmB = bpmOf(b) ?: return null
        return listOf(bpmB / bpmA, bpmB / (2 * bpmA), 2 * bpmB / bpmA).minOf { abs(it - 1.0) }
    }

    /** 同语种连放 2–4 首；有配比时在块长允许的边界往缺的语种换，没有配比只避免一首一换。 */
    private fun languageScore(recent: List<Candidate>, candidate: Candidate, params: DjMode.Params): Double {
        if (candidate.language == DjLanguage.Unknown) return UNKNOWN_LANGUAGE_SCORE
        val known = recent.filter { it.language != DjLanguage.Unknown }
        val runLanguage = known.lastOrNull()?.language ?: return 0.0
        val runLength = known.reversed().takeWhile { it.language == runLanguage }.size
        val same = candidate.language == runLanguage
        val share = params.languageMix.chineseShare
        if (share == null) {
            return when {
                runLength < MIN_BLOCK -> if (same) 0.6 else -0.6
                else -> if (same) 0.1 else 0.0
            }
        }
        if (runLength < MIN_BLOCK) return if (same) 0.8 else -0.8
        if (runLength >= MAX_BLOCK) return if (same) -0.8 else 0.6
        val window = known.takeLast(LANGUAGE_WINDOW)
        val chineseShare = window.count { it.language == DjLanguage.Chinese }.toDouble() / window.size.coerceAtLeast(1)
        val wanted = if (chineseShare < share) DjLanguage.Chinese else DjLanguage.English
        return when {
            candidate.language == wanted -> 0.4
            same -> 0.1
            else -> -0.3
        }
    }

    private fun energyScore(previous: Candidate?, candidate: Candidate, params: DjMode.Params, slot: Int, want: Int): Double {
        val e = candidate.energy ?: return 0.5
        return when (params.energy) {
            DjMode.Energy.Chill -> 1.0 - e
            DjMode.Energy.Peak -> e
            DjMode.Energy.Build -> {
                val startEnergy = previous?.energy ?: 0.4
                val target = startEnergy + (BUILD_TARGET - startEnergy) * (slot + 1) / want.coerceAtLeast(1)
                1.0 - abs(e - target)
            }
            DjMode.Energy.Steady -> previous?.energy?.let { 1.0 - abs(e - it) } ?: 0.5
        }
    }

    /** 0..1：调性（Camelot/五度圈）、速度比（1:1、2:1 ±4% 最好，±16% 内仍能对拍）、尾头能量、人声冲突。 */
    fun mixability(a: Candidate, b: Candidate): Double {
        val key = keyScore(a, b)
        val tempo = tempoScore(a, b)
        val fa = a.features
        val fb = b.features
        val energy = if (fa != null && fb != null) 1.0 - min(1.0, abs(fa.outroEnergy - fb.introEnergy) / 0.4) else 0.5
        val clash = if (fa != null && fb != null) 1.0 - min(1.0, fa.outroVocalDensity * fb.introVocalDensity * 4.0) else 0.5
        val seam = seamPercussive(a, b)
        return 0.3 * key + 0.3 * tempo + 0.2 * energy + 0.1 * clash + 0.1 * seam
    }

    /** 接缝处有没有鼓：上一首尾 8 小节与下一首头 8 小节打击感的较小值；旧缓存没有字段按中性 0.5。 */
    private fun seamPercussive(a: Candidate, b: Candidate): Double {
        val outro = a.structure?.barPercussive?.takeIf { it.isNotEmpty() }?.let { bars -> bars.takeLast(8).average() }
        val intro = b.structure?.barPercussive?.takeIf { it.isNotEmpty() }?.let { bars -> bars.take(8).average() }
        if (outro == null || intro == null) return 0.5
        return min(outro, intro).coerceIn(0.0, 1.0)
    }

    private fun keyScore(a: Candidate, b: Candidate): Double {
        val sa = a.structure?.takeIf { it.keyConfidence >= MIN_KEY_CONFIDENCE }
        val sb = b.structure?.takeIf { it.keyConfidence >= MIN_KEY_CONFIDENCE }
        val keyA = sa?.key
        val keyB = sb?.key
        if (keyA != null && keyB != null) {
            val minorA = sa?.minor == true
            val minorB = sb?.minor == true
            val ca = camelot(keyA, minorA)
            val cb = camelot(keyB, minorB)
            val wheel = min(abs(ca - cb), 12 - abs(ca - cb))
            val distance = wheel + if (minorA == minorB) 0 else 1
            return when {
                distance <= 1 -> 1.0
                distance == 2 -> 0.6
                distance == 3 -> 0.3
                else -> 0.1
            }
        }
        val ka = a.features?.takeIf { it.tonalConfidence >= MIN_TONAL_CONFIDENCE }?.tonalKey ?: return 0.5
        val kb = b.features?.takeIf { it.tonalConfidence >= MIN_TONAL_CONFIDENCE }?.tonalKey ?: return 0.5
        val fifths = ((kb - ka) * 7).mod(12)
        return when (min(fifths, 12 - fifths)) {
            0 -> 1.0
            1 -> 0.9
            2 -> 0.6
            3 -> 0.4
            else -> 0.15
        }
    }

    private fun tempoScore(a: Candidate, b: Candidate): Double {
        val delta = tempoDelta(a, b) ?: return 0.5
        // DJ 对拍变速上限 ±8%（真实 DJ 过渡 86% <5%、94.5% <10%）；超过只能用不对拍的 DJ 切法接，
        // 这类配对尽量放到语种块边界，不进相邻位置。
        return when {
            delta <= 0.04 -> 1.0
            delta <= 0.08 -> 0.7
            delta <= 0.12 -> 0.3
            else -> 0.15
        }
    }

    private fun bpmOf(c: Candidate): Double? =
        c.structure?.takeIf { it.bpmConfidence >= 0.2f }?.bpm?.toDouble()?.takeIf { it > 0 }
            ?: c.features?.takeIf { it.bpmConfidence >= 0.28 }?.bpm?.takeIf { it > 0 }

    private fun camelot(tonic: Int, minor: Boolean): Int {
        val reference = if (minor) 9 else 0
        return (((tonic - reference).mod(12) * 7).mod(12) + 7).mod(12)
    }

    /** 0..1：整曲响度为主、速度为辅；没分析过返回 null（按中性分）。 */
    private fun energyOf(features: AudioFeatures?): Double? {
        features ?: return null
        val loud = ((features.rmsDb + 22.0) / 14.0).coerceIn(0.0, 1.0)
        val tempo = features.bpm?.takeIf { features.bpmConfidence >= 0.28 }?.let { ((it - 70.0) / 70.0).coerceIn(0.0, 1.0) }
        return if (tempo != null) 0.65 * loud + 0.35 * tempo else loud
    }

    private const val ADMIT_PER_LANGUAGE = 12
    private const val TASTE_RANK_SCALE = 24
    private const val TASTE_WEIGHT = 1.0
    private const val MIX_WEIGHT = 1.2
    private const val ENERGY_WEIGHT = 0.5
    /** 贴题比口味重：有题目的电台不能让常听的跑题歌把贴题的歌挤掉（2026-11-02 真机：爵士电台 14 首里 11 首华语流行）。 */
    private const val UNKNOWN_LANGUAGE_SCORE = -0.1
    private const val ARTIST_SPACING = 3
    private const val TEMPO_JUMP_PENALTY = 0.5
    /** 电台整串硬约束：相邻速度差（含 1:2 关系）超过对拍上限、或调性在五度圈上相距 ≥3 步。 */
    private const val STRICT_TEMPO_DELTA = 0.06
    private const val STRICT_TEMPO_PENALTY = 4.0
    private const val STRICT_KEY_CLASH_SCORE = 0.3
    private const val STRICT_KEY_PENALTY = 0.8
    /** 相邻能量差超过这么多开始扣，每再多一个这么多扣 [STRICT_ENERGY_PENALTY]。 */
    private const val STRICT_ENERGY_GAP = 0.15
    private const val STRICT_ENERGY_PENALTY = 1.5
    private const val BEAM_WIDTH = 48
    private const val SEAM_WEIGHT = 0.5
    private const val MIN_BLOCK = 2
    private const val MAX_BLOCK = 4
    private const val LANGUAGE_WINDOW = 10
    private const val BUILD_TARGET = 0.9
    private const val MAX_SWAP_ROUNDS = 20
    private const val MIN_KEY_CONFIDENCE = 0.03f
    private const val MIN_TONAL_CONFIDENCE = 0.025
}
