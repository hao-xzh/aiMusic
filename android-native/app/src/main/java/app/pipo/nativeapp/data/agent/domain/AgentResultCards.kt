package app.pipo.nativeapp.data.agent.domain

/** Product publication and playback of that exact product have one user-facing result. */
object AgentResultCards {
    fun canonical(cards: List<AgentUiCard>): List<AgentUiCard> {
        fun productKey(card: AgentUiCard): Pair<AgentUiCard.Kind, String>? = when (card.kind) {
            AgentUiCard.Kind.Mixtape -> card.stationId
            AgentUiCard.Kind.StudioMixtape -> card.studioResultId
            else -> null
        }?.takeIf { card.ok && it.isNotBlank() }?.let { card.kind to it }
        val lastProducts = linkedMapOf<Pair<AgentUiCard.Kind, String>, Int>()
        cards.forEachIndexed { index, card -> productKey(card)?.let { lastProducts[it] = index } }
        val products = lastProducts.values.map(cards::get)
        return cards.filterIndexed { index, card ->
            val key = productKey(card)
            when {
                key != null -> lastProducts[key] == index
                card.kind == AgentUiCard.Kind.Play && card.ok && !card.insert && card.trackIds.isNotEmpty() && card.trackIds.all(String::isNotBlank) ->
                    products.none { it.trackIds == card.trackIds }
                else -> true
            }
        }
    }
}
