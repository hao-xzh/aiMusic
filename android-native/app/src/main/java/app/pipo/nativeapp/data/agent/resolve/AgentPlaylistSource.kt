package app.pipo.nativeapp.data.agent.resolve

import android.os.SystemClock
import app.pipo.nativeapp.data.PipoPlaylist
import app.pipo.nativeapp.data.PipoRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The agent's NetEase playlist list. An empty list is re-read from the network only when signed in
 * and at most every few minutes, so an account with no playlists does not refetch on every turn.
 */
internal object AgentPlaylistSource {
    @Volatile private var lastEmptyRefreshAt = 0L

    suspend fun available(repository: PipoRepository): List<PipoPlaylist> {
        val playlists = read(repository)
        if (playlists.isNotEmpty() || repository.account.value == null) return playlists
        val now = SystemClock.elapsedRealtime()
        if (lastEmptyRefreshAt != 0L && now - lastEmptyRefreshAt < EMPTY_REFRESH_INTERVAL_MS) return playlists
        lastEmptyRefreshAt = now
        try {
            repository.refreshPlaylists()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return playlists
        }
        return read(repository)
    }

    private suspend fun read(repository: PipoRepository): List<PipoPlaylist> = try {
        repository.playlists.first()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private const val EMPTY_REFRESH_INTERVAL_MS = 5L * 60_000L
}
