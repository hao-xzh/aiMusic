package app.pipo.nativeapp.data.agent.runtime

import app.pipo.nativeapp.data.PipoRepository
import app.pipo.nativeapp.data.agent.domain.AgentTurnInput
import app.pipo.nativeapp.data.agent.domain.TurnOutcome
import app.pipo.nativeapp.data.agent.execute.AgentActionExecutor
import app.pipo.nativeapp.data.agent.memory.AgentLedgerStore
import app.pipo.nativeapp.data.agent.queue.AgentQueuePlanner
import app.pipo.nativeapp.data.agent.resolve.MusicResolver

/** Signals the durable task layer whether a tool-loop failure should be attempted again. */
class AgentTurnExecutionException(
    val retryable: Boolean,
    reason: String,
) : IllegalStateException(reason)

/**
 * Android 对话唯一入口：模型理解目标并自由组合工具，执行器校验与读回真实结果。
 * select_tracks 是无副作用的可选选曲能力；播放器与工程工具返回结果后继续模型循环。
 * 目标、工具和权限边界见 docs/development/goal-agent-plan.md。
 */
class AgentRuntime(
    private val repository: PipoRepository,
    private val ledger: AgentLedgerStore,
    private val resolver: MusicResolver = MusicResolver(repository),
    private val queuePlanner: AgentQueuePlanner = AgentQueuePlanner(),
) {
    private val toolLoop by lazy {
        AgentToolLoop(
            repository = repository,
            ledger = ledger,
            resolver = resolver,
            queuePlanner = queuePlanner,
        )
    }

    suspend fun handle(
        input: AgentTurnInput,
        executor: AgentActionExecutor,
    ): TurnOutcome = app.pipo.nativeapp.data.agent.lifecycle.AgentStorageGate.withUse {
        toolLoop.run(input, executor)
    }
}
