package com.robin.app

import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.junit.runners.model.TestTimedOutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Per-test timeout rule compatible with Robolectric's paused main looper.
 *
 * Unlike JUnit's [org.junit.rules.Timeout] (which moves test execution onto a separate
 * worker thread and breaks Robolectric's main-thread assertions), this rule keeps
 * execution on the calling thread and uses a daemon watchdog to dump stack traces,
 * interrupt the stuck thread, and fail with [TestTimedOutException].
 */
class MainThreadTimeoutRule(
    private val timeout: Long = 60L,
    private val unit: TimeUnit = TimeUnit.SECONDS
) : TestRule {

    override fun apply(base: Statement, description: Description): Statement {
        return object : Statement() {
            override fun evaluate() {
                val testThread = Thread.currentThread()
                val timedOut = AtomicBoolean(false)
                val capturedError = AtomicReference<Throwable?>(null)
                val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
                    Thread(runnable, "robin-test-watchdog-${description.methodName}").apply {
                        isDaemon = true
                    }
                }
                val watchdog = scheduler.schedule({
                    if (timedOut.compareAndSet(false, true)) {
                        val stuckTrace = testThread.stackTrace
                        val snapshot = RuntimeException(
                            "Test ${description.displayName} stuck on thread '${testThread.name}' after $timeout $unit"
                        ).apply {
                            stackTrace = stuckTrace
                        }
                        capturedError.set(snapshot)

                        val dump = buildString {
                            appendLine("=== TEST TIMEOUT (${timeout} ${unit}): ${description.displayName} ===")
                            appendLine("Thread '${testThread.name}' (${testThread.state}):")
                            stuckTrace.forEach { appendLine("    at $it") }
                            appendLine("--- Other threads ---")
                            Thread.getAllStackTraces()
                                .filterKeys { it != testThread && it != Thread.currentThread() }
                                .forEach { (thread, trace) ->
                                    if (trace.isNotEmpty()) {
                                        appendLine("Thread '${thread.name}' (${thread.state}):")
                                        trace.take(25).forEach { appendLine("    at $it") }
                                    }
                                }
                        }
                        System.err.println(dump)
                        testThread.interrupt()
                    }
                }, timeout, unit)

                var testFailure: Throwable? = null
                try {
                    base.evaluate()
                } catch (t: Throwable) {
                    testFailure = t
                } finally {
                    watchdog.cancel(false)
                    scheduler.shutdownNow()
                    if (timedOut.get()) {
                        Thread.interrupted()
                    }
                }

                if (timedOut.get()) {
                    val timeoutEx = TestTimedOutException(timeout, unit)
                    capturedError.get()?.let { timeoutEx.initCause(it) }
                    throw timeoutEx
                }
                if (testFailure != null) {
                    throw testFailure
                }
            }
        }
    }
}
