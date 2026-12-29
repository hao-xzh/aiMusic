package app.pipo.nativeapp.data.agent.resolve

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.agent.normalize.CommandTextSignals

class ArtistResolver(
    private val library: List<NativeTrack>,
) {
    private val creditedNamesByKey by lazy {
        val credits = library.asSequence().map { it.artist.trim() }.filter(String::isNotBlank).distinct().toList()
        buildMap {
            for (candidate in credits.asSequence() + credits.asSequence().flatMap(::creditedArtists)) {
                if (candidate.isNotBlank()) putIfAbsent(CommandTextSignals.normalizeForMatch(candidate), candidate)
            }
        }
    }

    fun resolve(raw: String): ResolvedArtist {
        val rawKey = CommandTextSignals.normalizeForMatch(raw)
        val group = aliasGroup(rawKey)
        val aliases = group?.let { listOf(it.key) + it.value }.orEmpty()
        val exact = creditedNamesByKey[rawKey]
        val aliasHit = if (exact == null && aliases.isNotEmpty()) {
            val aliasKeys = aliases.mapTo(HashSet(), CommandTextSignals::normalizeForMatch)
            creditedNamesByKey.entries.firstOrNull { it.key in aliasKeys }?.value
        } else null
        val canonical = exact ?: aliasHit ?: group?.key ?: raw
        return ResolvedArtist(
            raw = raw,
            canonical = canonical,
            aliases = aliases,
            confidence = when {
                exact != null -> 1.0
                aliasHit != null -> 0.92
                else -> 0.55
            },
        )
    }

    companion object {
        fun matchesCredit(actual: String, expected: String): Boolean =
            matchesAnyCredit(actual, listOf(expected))

        fun matchesAnyCredit(actual: String, expected: List<String>): Boolean {
            val keys = expected.map(::identityKey).filter(String::isNotBlank)
            if (keys.isEmpty()) return false
            if (identityKey(actual) in keys) return true
            return creditedArtists(actual).any { identityKey(it) in keys }
        }

        private val creditSeparator = Regex("""[/／,，、;；]|(?:feat|ft)\.|\b(?:feat(?:uring)?|ft)\s+""", RegexOption.IGNORE_CASE)

        private fun creditedArtists(raw: String): Sequence<String> {
            val groups = creditSeparator.splitToSequence(raw)
            return groups.flatMap { group ->
                if ('&' in group || '＆' in group) sequenceOf(group) + group.splitToSequence("&", "＆")
                else sequenceOf(group)
            }.map(String::trim)
        }

        fun creditKeys(raw: String): Set<String> = buildSet {
            if (creditSeparator.containsMatchIn(raw)) add(identityKey(raw))
            creditedArtists(raw).forEach { add(identityKey(it)) }
            remove("")
        }

        fun identityKey(raw: String): String {
            val key = CommandTextSignals.normalizeForMatch(raw)
            return aliasGroup(key)?.key?.let(CommandTextSignals::normalizeForMatch) ?: key
        }

        private fun aliasGroup(key: String): Map.Entry<String, List<String>>? = aliasesByKey[key]

        private val MANUAL_ALIASES = mapOf(
            "五月天" to listOf("Mayday", "五月天 Mayday", "Mayday 五月天"),
            "陈奕迅" to listOf("Eason Chan", "Eason"),
            "eason" to listOf("陈奕迅", "Eason Chan"),
            "周杰伦" to listOf("Jay Chou", "Jay"),
            "jaychou" to listOf("周杰伦", "Jay"),
            "莫文蔚" to listOf("Karen Mok"),
            "karenmok" to listOf("莫文蔚"),
            "汪苏泷" to listOf("Silence Wang"),
            "silencewang" to listOf("汪苏泷"),
            "The Weeknd" to listOf("Weeknd", "The Weekend", "威肯", "盆栽"),
            "sza" to listOf("SZA"),
        )

        private val aliasesByKey = buildMap {
            for (group in MANUAL_ALIASES.entries) {
                // The first declared group wins when aliases overlap.
                for (name in listOf(group.key) + group.value) {
                    putIfAbsent(CommandTextSignals.normalizeForMatch(name), group)
                }
            }
        }
    }
}

data class ResolvedArtist(
    val raw: String,
    val canonical: String,
    val aliases: List<String>,
    val confidence: Double,
)
