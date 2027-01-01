package me.lengyu.qedge.hook.item.chat

internal class QqRedPacketFlow(
    private val transport: Transport,
    private val mayContinue: () -> Boolean,
    private val onResult: (Result) -> Unit,
    private val onStage: (String, Long) -> Unit = { _, _ -> }
) {
    interface Transport {
        fun preGrab(callback: (PreResult) -> Unit)
        fun grab(token: String, callback: (GrabResult) -> Unit)
    }

    data class PreResult(val state: Int, val token: String)
    data class GrabResult(val code: Int, val state: Int, val amount: Long)

    sealed class Result {
        data class Success(val amount: Long) : Result()
        data class Failure(val message: String) : Result()
    }

    private enum class Phase { IDLE, PRE_PENDING, PRE_RESULT, GRAB_PENDING, GRAB_RESULT, FINISHED, CANCELLED }

    private val lock = Any()
    private var phase = Phase.IDLE
    private var phaseStartedAt = 0L

    // Serialize cancellation with dispatch while allowing inline callbacks to reenter.
    fun start() {
        synchronized(lock) {
            if (phase != Phase.IDLE) return
            phase = Phase.PRE_PENDING
            phaseStartedAt = (System.nanoTime() / 1_000_000L)
            if (!active(Phase.PRE_PENDING)) return
            try {
                transport.preGrab(::onPreResult)
            } catch (error: Exception) {
                transportFailure(Phase.PRE_PENDING, error)
            }
        }
    }

    fun cancel() {
        synchronized(lock) {
            if (phase != Phase.FINISHED) phase = Phase.CANCELLED
        }
    }

    private fun onPreResult(result: PreResult) {
        synchronized(lock) {
            if (phase != Phase.PRE_PENDING) return
            phase = Phase.PRE_RESULT
            onStage("预领取响应 state=${result.state}", (System.nanoTime() / 1_000_000L) - phaseStartedAt)
            if (!active(Phase.PRE_RESULT)) return
            if (result.state != 16 || result.token.isBlank()) {
                finish(Result.Failure("暂时无法领取红包"))
                return
            }
            phase = Phase.GRAB_PENDING
            phaseStartedAt = (System.nanoTime() / 1_000_000L)
            onStage("最终领取请求发起", 0)
            if (!active(Phase.GRAB_PENDING)) return
            try {
                transport.grab(result.token, ::onGrabResult)
            } catch (error: Exception) {
                transportFailure(Phase.GRAB_PENDING, error)
            }
        }
    }

    private fun onGrabResult(result: GrabResult) {
        synchronized(lock) {
            if (phase != Phase.GRAB_PENDING) return
            phase = Phase.GRAB_RESULT
            onStage("最终领取响应 code=${result.code} state=${result.state}", (System.nanoTime() / 1_000_000L) - phaseStartedAt)
            if (!active(Phase.GRAB_RESULT)) return
            finish(
                if (result.code == 0 && result.state == 0 && result.amount > 0) {
                    Result.Success(result.amount)
                } else {
                    Result.Failure("红包领取失败")
                }
            )
        }
    }

    private fun active(expected: Phase): Boolean {
        if (phase != expected) return false
        val allowed = mayContinue()
        if (phase != expected) return false
        if (!allowed) phase = Phase.CANCELLED
        return allowed
    }

    private fun transportFailure(expected: Phase, error: Exception) {
        if (!active(expected)) return
        finish(Result.Failure(error.javaClass.simpleName.ifEmpty { "Exception" }))
    }

    private fun finish(result: Result) {
        phase = Phase.FINISHED
        onResult(result)
    }
}
