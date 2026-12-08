package app.zenmoney.jsbridge

import androidx.test.platform.app.InstrumentationRegistry
import app.zenmoney.jsbridge.webview.JsWebViewBlockingRequestTest
import app.zenmoney.jsbridge.webview.assertWebViewRequestPhaseRenewal
import app.zenmoney.jsbridge.webview.assertWebViewShorterExecutionBudget
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

class JsWebViewRequestTimeoutAndroidTest {
    @Test
    fun mainThreadKeepsProcessingBridgeTasksAfterPhaseChange() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertWebViewRequestPhaseRenewal { delay, action ->
                    executor.schedule({ AndroidMainThread.dispatch { action() } }, delay, TimeUnit.MILLISECONDS)
                }
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun mainThreadReceivesPhaseAndResultFromBackgroundThread() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertWebViewRequestPhaseRenewal { delay, action -> executor.schedule(action, delay, TimeUnit.MILLISECONDS) }
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun backgroundThreadCanContinueWaitingAfterPhaseChange() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            assertWebViewRequestPhaseRenewal { delay, action -> executor.schedule(action, delay, TimeUnit.MILLISECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun phaseChangeInterruptsLongerWaitOnMainAndBackgroundThreads() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            assertWebViewShorterExecutionBudget { delay, action -> executor.schedule(action, delay, TimeUnit.MILLISECONDS) }
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                assertWebViewShorterExecutionBudget { delay, action ->
                    executor.schedule({ AndroidMainThread.dispatch { action() } }, delay, TimeUnit.MILLISECONDS)
                }
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun mainThreadPreservesCompletedResultsAndTimesOutMissingReplies() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            JsWebViewBlockingRequestTest().apply {
                completedNullableResultIsAvailableWithNoTimeRemaining()
                completedFailureIsPreservedWithNoTimeRemaining()
                cancellationResultIsNotMistakenForAnExpiredWait()
                absentReplyStillTimesOut()
                completedResultCanBeReadRepeatedlyAndCannotBeOverwritten()
            }
        }
    }
}
