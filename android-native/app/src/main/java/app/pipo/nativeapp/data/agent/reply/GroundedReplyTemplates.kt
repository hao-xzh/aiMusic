package app.pipo.nativeapp.data.agent.reply

import app.pipo.nativeapp.data.NativeTrack
import app.pipo.nativeapp.data.PetPersona

class GroundedReplyTemplates {
    fun grounded(facts: ReplyFacts, persona: PetPersona): String {
        if (!facts.success) return safeFallback(facts, persona)
        return when (facts.actionType) {
            "play_queue", "replace_queue", "play_now" -> playQueue(facts, persona)
            "insert_next" -> insert(facts, persona)
            "skip" -> skip(persona)
            "like" -> like(facts, persona)
            "playlist" -> playlist(facts, persona)
            "playlist_create" -> playlistCreated(facts, persona)
            "say", "clarify" -> facts.errorMessage.ifBlank { "嗯。" }
            else -> safeFallback(facts, persona)
        }
    }

    fun playQueueOpening(persona: PetPersona, firstTrack: NativeTrack?): String {
        val prefix = PersonaReplyPrompt.actionPrefix(persona)
        return if (firstTrack == null) prefix else "$prefix 先听${formatTrack(firstTrack)}。"
    }

    fun insert(track: NativeTrack?, jumpNow: Boolean): String {
        val formatted = track?.let(::formatTrack).orEmpty()
        return if (jumpNow) {
            if (formatted.isBlank()) "已切歌。" else "已切到$formatted。"
        } else {
            if (formatted.isBlank()) "已安排为下一首，不打断当前播放。" else "下一首播放$formatted，不打断当前播放。"
        }
    }

    fun formatTrack(track: NativeTrack): String {
        val title = track.title.trim().ifBlank { "这首歌" }
        val artist = track.artist.trim()
        return if (artist.isBlank()) "《$title》" else "《$title》-$artist"
    }

    fun safeFallback(facts: ReplyFacts, persona: PetPersona): String {
        val track = formatTrack(facts.firstTrackTitle, facts.firstTrackArtist)
        if (!facts.success) {
            if (facts.actionType == "playlist_create" && facts.errorMessage.isNotBlank()) {
                return facts.errorMessage.take(180)
            }
            return when (persona) {
                PetPersona.FRIENDLY -> when {
                    facts.requiredArtist.isNotBlank() -> "暂时没找到能播放的${facts.requiredArtist}，没有用别的歌手代替。可以稍后再试，或换个说法。"
                    else -> "这次没能完成，可以稍后再试，或换个说法。"
                }
                PetPersona.TOXIC -> when {
                    facts.requiredArtist.isNotBlank() -> "没找到能播的${facts.requiredArtist}，不拿别人凑数。换个说法再试。"
                    else -> "这次没办成，换个说法再试。"
                }
                PetPersona.COLD -> when {
                    facts.requiredArtist.isNotBlank() -> "未找到${facts.requiredArtist}。请重试。"
                    else -> "未完成。请重试。"
                }
                PetPersona.KITTY -> when {
                    facts.requiredArtist.isNotBlank() -> "没找到${facts.requiredArtist}的歌喵，换个说法再试试？"
                    else -> "这次没办成喵，换个说法再试试？"
                }
                PetPersona.JIANGHU -> when {
                    facts.requiredArtist.isNotBlank() -> "${facts.requiredArtist}这回没找着，不拿别人凑数。换个说法再来。"
                    else -> "这回没办成，换个说法再来。"
                }
            }
        }
        return when (persona) {
            PetPersona.TOXIC -> when {
                facts.requiredArtist.isNotBlank() -> "行，${facts.requiredArtist}专场，别乱塞。"
                track.isNotBlank() -> "行，先从${track}来。"
                else -> "行，这步我接了。"
            }
            PetPersona.FRIENDLY -> when {
                facts.requiredArtist.isNotBlank() -> "好，给你排一组${facts.requiredArtist}。"
                track.isNotBlank() -> "好，先从${track}来。"
                else -> "好，这步处理好了。"
            }
            PetPersona.COLD -> when {
                facts.requiredArtist.isNotBlank() -> "${facts.requiredArtist}，队列接上。"
                track.isNotBlank() -> "$track，接上。"
                else -> "好了。"
            }
            PetPersona.KITTY -> when {
                facts.requiredArtist.isNotBlank() -> "${facts.requiredArtist}来啦喵。"
                track.isNotBlank() -> "先从${track}来喵。"
                else -> "弄好啦喵。"
            }
            PetPersona.JIANGHU -> when {
                facts.requiredArtist.isNotBlank() -> "走着，${facts.requiredArtist}这局排上。"
                track.isNotBlank() -> "走着，先从${track}来。"
                else -> "妥了。"
            }
        }
    }

    fun formatTrack(title: String, artist: String = ""): String {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return ""
        val cleanArtist = artist.trim()
        return if (cleanArtist.isBlank()) "《$cleanTitle》" else "《$cleanTitle》-$cleanArtist"
    }

    private fun playQueue(facts: ReplyFacts, persona: PetPersona): String {
        val track = formatTrack(facts.firstTrackTitle, facts.firstTrackArtist)
        val strictArtist = facts.requiredArtist.takeIf {
            it.isNotBlank() && facts.artistScope == "Strict" && facts.validationPassed
        }
        val base = when (persona) {
            PetPersona.TOXIC -> when {
                strictArtist != null && track.isNotBlank() -> "行，${strictArtist}专场，先从${track}来。"
                strictArtist != null -> "行，${strictArtist}专场，别乱塞。"
                track.isNotBlank() -> "行，先从${track}来。"
                else -> "行，队列接上。"
            }
            PetPersona.FRIENDLY -> when {
                strictArtist != null && track.isNotBlank() -> "好，给你排一组${strictArtist}，先从${track}来。"
                strictArtist != null -> "好，给你排一组${strictArtist}。"
                track.isNotBlank() -> "好，队列接上，先从${track}来。"
                else -> "好，队列接上了。"
            }
            PetPersona.COLD -> when {
                strictArtist != null -> "${strictArtist}，队列接上。"
                track.isNotBlank() -> "$track，接上。"
                else -> "队列接上。"
            }
            PetPersona.KITTY -> when {
                strictArtist != null && track.isNotBlank() -> "${strictArtist}来啦，先从${track}来喵。"
                strictArtist != null -> "${strictArtist}来啦喵。"
                track.isNotBlank() -> "先从${track}来喵。"
                else -> "队列接上啦喵。"
            }
            PetPersona.JIANGHU -> when {
                strictArtist != null -> "走着，${strictArtist}这局排上。"
                track.isNotBlank() -> "走着，先从${track}来。"
                else -> "走着，队列接上。"
            }
        }
        val extras = mutableListOf<String>()
        if (facts.reorderedForSeamless) extras.add("顺序按接歌顺过。")
        if (facts.closerTitle.isNotBlank()) extras.add("最后用《${facts.closerTitle}》收住。")
        return (base + extras.joinToString("")).take(120)
    }

    private fun insert(facts: ReplyFacts, persona: PetPersona): String {
        val track = formatTrack(facts.insertedTitle, facts.insertedArtist)
            .ifBlank { formatTrack(facts.firstTrackTitle, facts.firstTrackArtist) }
        val count = facts.changedTrackCount.takeIf { it > 0 } ?: facts.queueCount
        if (count > 1) {
            return when (persona) {
                PetPersona.TOXIC -> if (track.isBlank()) "下一首开始给你接，别催，共接${count}首。" else "下一首从${track}开始，别打断，共接${count}首。"
                PetPersona.FRIENDLY -> if (track.isBlank()) "下一首开始给你接上，共接${count}首，不打断现在这首。" else "下一首从${track}开始，共接${count}首，不打断现在这首。"
                PetPersona.COLD -> if (track.isBlank()) "下一首开始，共接${count}首。" else "下一首从${track}开始，共接${count}首。"
                PetPersona.KITTY -> if (track.isBlank()) "下一首开始接上喵，共接${count}首。" else "下一首从${track}开始喵，共接${count}首。"
                PetPersona.JIANGHU -> if (track.isBlank()) "下一首开始接上，稳着，共接${count}首。" else "下一首从${track}开始，稳着，共接${count}首。"
            }
        }
        return when (persona) {
            PetPersona.TOXIC -> if (track.isBlank()) "下一首给你接上，别催。" else "下一首接$track，别打断。"
            PetPersona.FRIENDLY -> if (track.isBlank()) "下一首给你接上，不打断现在这首。" else "下一首接$track，不打断现在这首。"
            PetPersona.COLD -> if (track.isBlank()) "下一首接上。" else "下一首：$track。"
            PetPersona.KITTY -> if (track.isBlank()) "下一首接上喵。" else "下一首接${track}喵。"
            PetPersona.JIANGHU -> if (track.isBlank()) "下一首接上，稳着。" else "下一首接$track，稳着。"
        }
    }

    private fun skip(persona: PetPersona): String =
        when (persona) {
            PetPersona.TOXIC -> "行，换掉。"
            PetPersona.FRIENDLY -> "好，换下一首。"
            PetPersona.COLD -> "下一首。"
            PetPersona.KITTY -> "换下一首喵。"
            PetPersona.JIANGHU -> "走着，换。"
        }

    private fun like(facts: ReplyFacts, persona: PetPersona): String {
        val title = facts.likedTitle.ifBlank { facts.firstTrackTitle }
        return when (persona) {
            PetPersona.TOXIC -> if (title.isBlank()) "行，收藏这口味。" else "行，《$title》记上。"
            PetPersona.FRIENDLY -> if (title.isBlank()) "好，收藏好了。" else "好，《$title》收藏好了。"
            PetPersona.COLD -> if (title.isBlank()) "已收藏。" else "《$title》，已收藏。"
            PetPersona.KITTY -> if (title.isBlank()) "收藏好啦喵。" else "《$title》收好啦喵。"
            PetPersona.JIANGHU -> if (title.isBlank()) "妥，收藏。" else "妥，《$title》收着。"
        }
    }

    private fun playlist(facts: ReplyFacts, persona: PetPersona): String {
        val name = facts.playlistName.ifBlank { "歌单" }
        return when (persona) {
            PetPersona.TOXIC -> "行，$name 处理了。"
            PetPersona.FRIENDLY -> "好，$name 处理好了。"
            PetPersona.COLD -> "$name，已处理。"
            PetPersona.KITTY -> "$name 弄好啦喵。"
            PetPersona.JIANGHU -> "妥，$name 处理好。"
        }
    }

    private fun playlistCreated(facts: ReplyFacts, persona: PetPersona): String {
        facts.resultMessage.takeIf(String::isNotBlank)?.let { return it.take(180) }
        val name = facts.playlistName.ifBlank { "歌单" }
        val count = facts.changedTrackCount.takeIf { it > 0 }?.let { "，添加 $it 首歌" }.orEmpty()
        return when (persona) {
            PetPersona.TOXIC -> "行，$name 建好了$count。"
            PetPersona.FRIENDLY -> "好，$name 创建好了$count。"
            PetPersona.COLD -> "$name，已创建$count。"
            PetPersona.KITTY -> "$name 建好啦$count，喵。"
            PetPersona.JIANGHU -> "妥，$name 建好了$count。"
        }
    }
}
