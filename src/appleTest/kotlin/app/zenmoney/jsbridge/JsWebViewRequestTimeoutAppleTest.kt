package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebViewBlockingRequestTest
import app.zenmoney.jsbridge.webview.assertWebViewRequestPhaseRenewal
import app.zenmoney.jsbridge.webview.assertWebViewShorterExecutionBudget
import app.zenmoney.jsbridge.webview.createTestWebViewRequest
import platform.Foundation.NSThread
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_time
import kotlin.test.Test
import kotlin.test.assertTrue

class JsWebViewRequestTimeoutAppleTest {
    @Test
    fun mainThreadKeepsProcessingRepliesAfterPhaseChange() {
        assertTrue(NSThread.isMainThread())
        assertPhaseRenewal()
    }

    @Test
    fun backgroundThreadCanContinueWaitingAfterPhaseChange() {
        onBackground { assertPhaseRenewal() }
    }

    @Test
    fun backgroundThreadPreservesCompletedResultsAndTimesOutMissingReplies() {
        onBackground {
            JsWebViewBlockingRequestTest().apply {
                completedNullableResultIsAvailableWithNoTimeRemaining()
                completedFailureIsPreservedWithNoTimeRemaining()
                cancellationResultIsNotMistakenForAnExpiredWait()
                absentReplyStillTimesOut()
                completedResultCanBeReadRepeatedlyAndCannotBeOverwritten()
            }
        }
    }

    @Test
    fun phaseChangeInterruptsLongerWaitOnMainAndBackgroundThreads() {
        val check = {
            assertWebViewShorterExecutionBudget { delay, action ->
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay * 1_000_000), dispatch_get_main_queue()) { action() }
            }
        }
        check()
        onBackground(check)
    }

    private fun assertPhaseRenewal() {
        assertWebViewRequestPhaseRenewal { delay, action ->
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay * 1_000_000), dispatch_get_main_queue()) { action() }
        }
    }

    private fun onBackground(block: () -> Unit) {
        val completed = createTestWebViewRequest<Unit>("background request timeout test")
        dispatch_async(dispatch_queue_create("app.zenmoney.jsbridge.request.timeout.test", null)) {
            completed.complete(runCatching(block))
        }
        completed.await()
    }
}
