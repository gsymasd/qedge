package me.lengyu.qedge.hook.item.chat

import me.lengyu.qedge.hook.item.chat.QqRedPacketFlow.GrabResult
import me.lengyu.qedge.hook.item.chat.QqRedPacketFlow.PreResult
import me.lengyu.qedge.hook.item.chat.QqRedPacketFlow.Result
import org.junit.Assert.*
import org.junit.Test

class QqRedPacketFlowTest {
    private class FakeTransport : QqRedPacketFlow.Transport {
        var preCalls = 0
        val tokens = mutableListOf<String>()
        lateinit var preCallback: (PreResult) -> Unit
        lateinit var grabCallback: (GrabResult) -> Unit
        var preAction: ((PreResult) -> Unit) -> Unit = {}
        var grabAction: (String, (GrabResult) -> Unit) -> Unit = { _, _ -> }

        override fun preGrab(callback: (PreResult) -> Unit) {
            preCalls++
            preCallback = callback
            preAction(callback)
        }

        override fun grab(token: String, callback: (GrabResult) -> Unit) {
            tokens.add(token)
            grabCallback = callback
            grabAction(token, callback)
        }
    }

    private class Fixture {
        val transport = FakeTransport()
        val results = mutableListOf<Result>()
        var checks = 0
        var gate: () -> Boolean = { true }
        var resultAction: (Result) -> Unit = {}
        val flow = QqRedPacketFlow(transport, {
            checks++
            gate()
        }, {
            results.add(it)
            resultAction(it)
        })

        fun pre(state: Int = 16, token: String = "opaque-token") {
            transport.preCallback(PreResult(state, token))
        }

        fun grab(code: Int = 0, state: Int = 0, amount: Long = 123L) {
            transport.grabCallback(GrabResult(code, state, amount))
        }

        fun startGrab() {
            flow.start()
            pre()
        }

        fun failure(): Result.Failure {
            assertEquals(1, results.size)
            assertTrue(results.single() is Result.Failure)
            return results.single() as Result.Failure
        }
    }

    @Test fun normalFlowUsesTokenAndReportsAmount() {
        val f = Fixture()
        f.flow.start()
        assertEquals(1, f.transport.preCalls)
        assertTrue(f.transport.tokens.isEmpty())
        f.pre(token = "exact-token")
        assertEquals(listOf("exact-token"), f.transport.tokens)
        assertTrue(f.results.isEmpty())
        f.grab(amount = 987L)
        assertEquals(listOf(Result.Success(987L)), f.results)
        assertEquals(4, f.checks)
    }

    @Test fun startIsOneShotWhilePending() {
        val f = Fixture()
        repeat(3) { f.flow.start() }
        assertEquals(1, f.transport.preCalls)
    }

    @Test fun startDoesNotRestartCompletedFlow() {
        val f = Fixture()
        f.startGrab()
        f.grab()
        f.flow.start()
        assertEquals(1, f.transport.preCalls)
        assertEquals(1, f.results.size)
    }

    @Test fun everyOtherPreStateStopsWithSameGenericFailure() {
        val messages = listOf(0, 5, 7, 8, -1, 1, 15, 17, Int.MAX_VALUE).map { state ->
            val f = Fixture()
            f.flow.start()
            f.pre(state, "secret-token")
            assertTrue(f.transport.tokens.isEmpty())
            val message = f.failure().message
            assertFalse(message.contains("secret-token"))
            message
        }
        assertEquals(1, messages.toSet().size)
    }

    @Test fun emptyTokenStopsEvenWithReadyState() {
        val f = Fixture()
        f.flow.start()
        f.pre(token = "")
        assertTrue(f.transport.tokens.isEmpty())
        f.failure()
    }

    @Test fun blankTokenStopsEvenWithReadyState() {
        val f = Fixture()
        f.flow.start()
        f.pre(token = " \t\n")
        assertTrue(f.transport.tokens.isEmpty())
        assertEquals("暂时无法领取红包", f.failure().message)
    }

    @Test fun nonzeroGrabCodeFails() {
        listOf(-1, 1, Int.MAX_VALUE).forEach { code ->
            val f = Fixture()
            f.startGrab()
            f.grab(code = code)
            f.failure()
        }
    }

    @Test fun nonzeroGrabStateFails() {
        listOf(-1, 1, 16).forEach { state ->
            val f = Fixture()
            f.startGrab()
            f.grab(state = state)
            f.failure()
        }
    }

    @Test fun zeroAmountFails() {
        val f = Fixture()
        f.startGrab()
        f.grab(amount = 0)
        f.failure()
    }

    @Test fun negativeAmountFails() {
        val f = Fixture()
        f.startGrab()
        f.grab(amount = Long.MIN_VALUE)
        f.failure()
    }

    @Test fun positiveLongAmountIsNotNarrowed() {
        val f = Fixture()
        f.startGrab()
        f.grab(amount = Long.MAX_VALUE)
        assertEquals(listOf(Result.Success(Long.MAX_VALUE)), f.results)
    }

    @Test fun repeatedPreCallbacksDoNotResendOrOverridePendingGrab() {
        val f = Fixture()
        f.startGrab()
        f.pre()
        f.pre(state = 0)
        f.pre(token = "different-token")
        assertEquals(listOf("opaque-token"), f.transport.tokens)
        assertTrue(f.results.isEmpty())
        f.grab()
        assertEquals(listOf(Result.Success(123L)), f.results)
    }

    @Test fun repeatedPreFailureCannotRestartFlow() {
        val f = Fixture()
        f.flow.start()
        f.pre(state = 5)
        f.pre()
        f.flow.start()
        assertEquals(1, f.transport.preCalls)
        assertTrue(f.transport.tokens.isEmpty())
        f.failure()
    }

    @Test fun repeatedGrabCallbacksNotifyOnlyOnce() {
        val f = Fixture()
        f.startGrab()
        f.grab()
        f.grab(amount = 456L)
        f.grab(code = 1)
        f.pre()
        assertEquals(listOf(Result.Success(123L)), f.results)
    }

    @Test fun failedGrabCannotBeOverriddenByLaterSuccess() {
        val f = Fixture()
        f.startGrab()
        f.grab(code = 1)
        f.grab()
        f.failure()
    }

    @Test fun cancelBeforeStartPreventsDispatch() {
        val f = Fixture()
        repeat(3) { f.flow.cancel() }
        f.flow.start()
        assertEquals(0, f.transport.preCalls)
        assertEquals(0, f.checks)
        assertTrue(f.results.isEmpty())
    }

    @Test fun cancelWhileWaitingForPreSuppressesGrabAndResult() {
        val f = Fixture()
        f.flow.start()
        repeat(3) { f.flow.cancel() }
        f.pre()
        f.pre(state = 0)
        f.flow.start()
        assertEquals(1, f.transport.preCalls)
        assertTrue(f.transport.tokens.isEmpty())
        assertTrue(f.results.isEmpty())
    }

    @Test fun cancelWhileWaitingForGrabSuppressesEveryResult() {
        val f = Fixture()
        f.startGrab()
        repeat(3) { f.flow.cancel() }
        f.grab()
        f.grab(code = 1)
        f.flow.start()
        assertEquals(1, f.transport.preCalls)
        assertTrue(f.results.isEmpty())
    }

    @Test fun cancelAfterCompletionDoesNotNotifyAgain() {
        val f = Fixture()
        f.startGrab()
        f.grab()
        repeat(3) { f.flow.cancel() }
        f.grab()
        assertEquals(listOf(Result.Success(123L)), f.results)
    }

    @Test fun falseGateBeforePreDispatchCancelsPermanently() {
        val f = Fixture()
        f.gate = { false }
        f.flow.start()
        f.gate = { true }
        f.flow.start()
        assertEquals(0, f.transport.preCalls)
        assertTrue(f.results.isEmpty())
    }

    @Test fun falseGateInPreCallbackSuppressesFailure() {
        val f = Fixture()
        f.flow.start()
        f.gate = { false }
        f.pre(state = 7)
        assertTrue(f.transport.tokens.isEmpty())
        assertTrue(f.results.isEmpty())
    }

    @Test fun falseGateBeforeGrabDispatchSuppressesRequest() {
        val f = Fixture()
        f.gate = { f.checks < 3 }
        f.startGrab()
        assertEquals(3, f.checks)
        assertTrue(f.transport.tokens.isEmpty())
        assertTrue(f.results.isEmpty())
    }

    @Test fun falseGateInGrabCallbackSuppressesSuccess() {
        val f = Fixture()
        f.startGrab()
        f.gate = { false }
        f.grab()
        f.gate = { true }
        f.grab()
        assertTrue(f.results.isEmpty())
    }

    @Test fun falseGateInGrabCallbackSuppressesFailure() {
        val f = Fixture()
        f.startGrab()
        f.gate = { false }
        f.grab(code = 1)
        assertTrue(f.results.isEmpty())
    }

    @Test fun synchronousCallbacksAndReentrantStartNotifyOnce() {
        val f = Fixture()
        f.transport.preAction = { callback ->
            f.flow.start()
            callback(PreResult(16, "sync-token"))
            callback(PreResult(16, "duplicate-token"))
        }
        f.transport.grabAction = { _, callback ->
            callback(GrabResult(0, 0, 42L))
            callback(GrabResult(0, 0, 43L))
        }
        f.resultAction = {
            f.flow.start()
            f.flow.cancel()
        }
        f.flow.start()
        assertEquals(1, f.transport.preCalls)
        assertEquals(listOf("sync-token"), f.transport.tokens)
        assertEquals(listOf(Result.Success(42L)), f.results)
    }

    @Test fun synchronousPreExceptionReportsOnlyClassName() {
        val f = Fixture()
        f.transport.preAction = { throw IllegalStateException("auth=private token=secret") }
        f.flow.start()
        assertEquals("IllegalStateException", f.failure().message)
        assertTrue(f.transport.tokens.isEmpty())
        f.pre()
        assertTrue(f.transport.tokens.isEmpty())
    }

    @Test fun synchronousGrabExceptionReportsOnlyClassName() {
        val f = Fixture()
        f.transport.grabAction = { _, _ -> throw IllegalArgumentException("auth=private token=secret") }
        f.startGrab()
        assertEquals("IllegalArgumentException", f.failure().message)
        f.grab()
        assertEquals(1, f.results.size)
    }

    @Test fun preExceptionAfterCallbackDoesNotOverridePendingGrab() {
        val f = Fixture()
        f.transport.preAction = { callback ->
            callback(PreResult(16, "sync-token"))
            throw IllegalStateException("secret")
        }
        f.flow.start()
        assertTrue(f.results.isEmpty())
        f.grab()
        assertEquals(listOf(Result.Success(123L)), f.results)
    }

    @Test fun grabExceptionAfterCallbackDoesNotNotifyTwice() {
        val f = Fixture()
        f.transport.grabAction = { _, callback ->
            callback(GrabResult(0, 0, 9L))
            throw IllegalStateException("secret")
        }
        f.startGrab()
        assertEquals(listOf(Result.Success(9L)), f.results)
    }

    @Test fun preExceptionAfterCancelDoesNotNotify() {
        val f = Fixture()
        f.transport.preAction = {
            f.flow.cancel()
            throw IllegalStateException("secret")
        }
        f.flow.start()
        assertTrue(f.results.isEmpty())
    }

    @Test fun grabExceptionAfterCancelDoesNotNotify() {
        val f = Fixture()
        f.transport.grabAction = { _, _ ->
            f.flow.cancel()
            throw IllegalStateException("secret")
        }
        f.startGrab()
        assertTrue(f.results.isEmpty())
    }

    @Test fun exceptionChecksGateBeforeNotifying() {
        val f = Fixture()
        f.transport.preAction = {
            f.gate = { false }
            throw IllegalStateException("secret")
        }
        f.flow.start()
        assertTrue(f.results.isEmpty())
        assertEquals(2, f.checks)
    }

    @Test fun cancelReentryFromGatePreventsPreDispatch() {
        val f = Fixture()
        f.gate = {
            f.flow.cancel()
            true
        }
        f.flow.start()
        assertEquals(0, f.transport.preCalls)
        assertTrue(f.results.isEmpty())
    }

    @Test fun cancelReentryFromGatePreventsGrabDispatch() {
        val f = Fixture()
        f.gate = {
            if (f.checks == 3) f.flow.cancel()
            true
        }
        f.startGrab()
        assertTrue(f.transport.tokens.isEmpty())
        assertTrue(f.results.isEmpty())
    }

    @Test fun cancelReentryFromGatePreventsResult() {
        val f = Fixture()
        f.startGrab()
        f.gate = {
            f.flow.cancel()
            true
        }
        f.grab()
        assertTrue(f.results.isEmpty())
    }

    @Test fun preCallbackReentryFromGateDoesNotResendGrab() {
        val f = Fixture()
        f.flow.start()
        f.gate = {
            if (f.checks == 2) f.pre()
            true
        }
        f.pre()
        assertEquals(listOf("opaque-token"), f.transport.tokens)
        f.grab()
        assertEquals(listOf(Result.Success(123L)), f.results)
    }

    @Test fun grabCallbackReentryFromGateDoesNotNotifyTwice() {
        val f = Fixture()
        f.startGrab()
        f.gate = {
            f.grab(amount = 456L)
            true
        }
        f.grab()
        assertEquals(listOf(Result.Success(123L)), f.results)
    }
}
