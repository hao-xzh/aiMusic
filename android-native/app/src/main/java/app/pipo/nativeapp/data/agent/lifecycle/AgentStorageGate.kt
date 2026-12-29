package app.pipo.nativeapp.data.agent.lifecycle

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Cleanup cannot race a producer. Leases may overlap; cleanup runs only between leases. */
object AgentStorageGate {
    private val gate = Mutex()
    private var users = 0

    suspend fun <T> withUse(block: suspend () -> T): T {
        gate.withLock { users += 1 }
        try {
            return block()
        } finally {
            withContext(NonCancellable) { gate.withLock { users -= 1 } }
        }
    }

    suspend fun <T : Any> whenIdle(block: suspend () -> T): T? = gate.withLock {
        if (users != 0) null else block()
    }
}

fun CoroutineScope.launchWithAgentStorageLease(
    context: CoroutineContext = EmptyCoroutineContext,
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend CoroutineScope.() -> Unit,
): Job = launch(context, start) { AgentStorageGate.withUse { block(this@launch) } }
