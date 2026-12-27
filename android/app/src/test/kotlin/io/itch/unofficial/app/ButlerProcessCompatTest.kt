package io.itch.unofficial.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM unit tests for [ProcessCompat] API-24-compatible process lifecycle helpers.
 *
 * Covers running vs exited detection, graceful shutdown, timeout + termination fallback,
 * unexpected exit, interruption semantics, bounded backoff (no busy loops), and concurrent
 * repeated stop/restart sequences.
 */
class ButlerProcessCompatTest {

    private class FakeProcess(
        initialExitCode: Int? = null,
        private val exitCodeOnDestroy: Int? = 143,
    ) : Process() {
        private val exitCode = java.util.concurrent.atomic.AtomicReference<Int?>(initialExitCode)
        val destroyCount = AtomicInteger(0)
        private val out = ByteArrayOutputStream()
        private val inp = ByteArrayInputStream(ByteArray(0))
        private val err = ByteArrayInputStream(ByteArray(0))

        fun finishWith(code: Int) {
            exitCode.set(code)
        }

        override fun getOutputStream(): OutputStream = out
        override fun getInputStream(): InputStream = inp
        override fun getErrorStream(): InputStream = err

        override fun waitFor(): Int {
            while (true) {
                val code = exitCode.get()
                if (code != null) return code
                Thread.sleep(5L)
            }
        }

        override fun exitValue(): Int {
            return exitCode.get() ?: throw IllegalThreadStateException("Process still running")
        }

        override fun destroy() {
            destroyCount.incrementAndGet()
            if (exitCodeOnDestroy != null) {
                exitCode.set(exitCodeOnDestroy)
            }
        }
    }

    @Test
    fun isAlive_andSafeExitCode_distinguishRunningVsExited() {
        val running = FakeProcess(initialExitCode = null)
        assertTrue(ProcessCompat.isAlive(running))
        assertNull(ProcessCompat.safeExitCode(running))

        running.finishWith(0)
        assertFalse(ProcessCompat.isAlive(running))
        assertEquals(0, ProcessCompat.safeExitCode(running))

        val failed = FakeProcess(initialExitCode = 137)
        assertFalse(ProcessCompat.isAlive(failed))
        assertEquals(137, ProcessCompat.safeExitCode(failed))
    }

    @Test
    fun waitFor_gracefulShutdownReturnsTrueWithoutDestroy() {
        val proc = FakeProcess(initialExitCode = null)
        val nowNs = AtomicLong(0L)
        val sleeps = mutableListOf<Long>()

        val exited = ProcessCompat.waitForWithPolling(
            process = proc,
            timeoutNs = TimeUnit.MILLISECONDS.toNanos(200L),
            nanoTime = { nowNs.get() },
            sleeper = { ms ->
                sleeps.add(ms)
                nowNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms))
                if (sleeps.size == 2) {
                    proc.finishWith(0)
                }
            },
        )

        assertTrue(exited)
        assertEquals(0, proc.destroyCount.get())
        assertEquals(0, ProcessCompat.safeExitCode(proc))
        assertEquals(listOf(10L, 20L), sleeps)
    }

    @Test
    fun waitFor_timeoutUsesBoundedBackoffThenTerminateFallbackStopsProcess() {
        val proc = FakeProcess(initialExitCode = null, exitCodeOnDestroy = 143)
        val nowNs = AtomicLong(0L)
        val sleeps = mutableListOf<Long>()

        val exitedBeforeKill = ProcessCompat.waitForWithPolling(
            process = proc,
            timeoutNs = TimeUnit.MILLISECONDS.toNanos(200L),
            nanoTime = { nowNs.get() },
            sleeper = { ms ->
                sleeps.add(ms)
                nowNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(ms))
            },
        )

        assertFalse(exitedBeforeKill)
        // Verify smooth capped backoff (10, 20, 40, 50, 50, 30) — no busy loop.
        assertEquals(listOf(10L, 20L, 40L, 50L, 50L, 30L), sleeps)
        assertTrue(sleeps.all { it in 1L..ProcessCompat.MAX_POLL_INTERVAL_MS })

        val method = ProcessCompat.terminateForcibly(proc)
        assertEquals(ProcessCompat.TerminationMethod.DESTROY_FALLBACK, method)
        assertEquals(1, proc.destroyCount.get())
        assertTrue(ProcessCompat.waitFor(proc, 100L, TimeUnit.MILLISECONDS))
        assertEquals(143, ProcessCompat.safeExitCode(proc))

        // Repeating termination on already-exited process is a no-op.
        assertEquals(ProcessCompat.TerminationMethod.NOT_NEEDED, ProcessCompat.terminateForcibly(proc))
        assertEquals(1, proc.destroyCount.get())
    }

    @Test
    fun waitFor_stubbornProcessIgnoringDestroyStillTimesOutBounded() {
        val stubborn = FakeProcess(initialExitCode = null, exitCodeOnDestroy = null)
        val method = ProcessCompat.terminateForcibly(stubborn)
        assertEquals(ProcessCompat.TerminationMethod.DESTROY_FALLBACK, method)
        assertEquals(1, stubborn.destroyCount.get())
        assertTrue(ProcessCompat.isAlive(stubborn))

        val exited = ProcessCompat.waitFor(stubborn, 60L, TimeUnit.MILLISECONDS)
        assertFalse(exited)
        assertTrue(ProcessCompat.isAlive(stubborn))
    }

    @Test
    fun waitFor_unexpectedNonZeroExitReturnsTrueWithExitCode() {
        val proc = FakeProcess(initialExitCode = null)
        val exec = Executors.newSingleThreadScheduledExecutor()
        try {
            exec.schedule({ proc.finishWith(2) }, 25L, TimeUnit.MILLISECONDS)
            val exited = ProcessCompat.waitFor(proc, 500L, TimeUnit.MILLISECONDS)
            assertTrue(exited)
            assertEquals(2, ProcessCompat.safeExitCode(proc))
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun waitFor_zeroTimeoutChecksImmediatelyWithoutSleeping() {
        val running = FakeProcess(initialExitCode = null)
        assertFalse(ProcessCompat.waitFor(running, 0L, TimeUnit.MILLISECONDS))

        val exited = FakeProcess(initialExitCode = 0)
        assertTrue(ProcessCompat.waitFor(exited, 0L, TimeUnit.MILLISECONDS))
    }

    @Test
    fun waitFor_interruptedDuringBoundedWaitThrowsImmediately() {
        val proc = FakeProcess(initialExitCode = null)
        val started = CountDownLatch(1)
        val threwInterrupted = AtomicBoolean(false)

        val waiter = Thread {
            started.countDown()
            try {
                ProcessCompat.waitFor(proc, 5_000L, TimeUnit.MILLISECONDS)
                fail("Expected InterruptedException")
            } catch (_: InterruptedException) {
                threwInterrupted.set(true)
            }
        }
        waiter.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        Thread.sleep(20L)
        waiter.interrupt()
        waiter.join(1_000L)

        assertFalse("Waiter thread should exit promptly on interrupt", waiter.isAlive)
        assertTrue(threwInterrupted.get())
    }

    @Test
    fun waitFor_preInterruptedThreadThrowsOnRunningProcessAndReturnsTrueOnExited() {
        val exited = FakeProcess(initialExitCode = 0)
        Thread.currentThread().interrupt()
        try {
            assertTrue(ProcessCompat.waitFor(exited, 100L, TimeUnit.MILLISECONDS))
        } finally {
            Thread.interrupted()
        }

        val running = FakeProcess(initialExitCode = null)
        Thread.currentThread().interrupt()
        try {
            ProcessCompat.waitFor(running, 500L, TimeUnit.MILLISECONDS)
            fail("Expected InterruptedException when thread is already interrupted")
        } catch (_: InterruptedException) {
            // expected
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun repeatedStopRestartAndConcurrentWaits_completeCleanlyWithoutDeadlock() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(5) {
                val proc = FakeProcess(initialExitCode = null, exitCodeOnDestroy = 0)
                val waitFutures = (1..3).map {
                    pool.submit<Boolean> {
                        ProcessCompat.waitFor(proc, 1_000L, TimeUnit.MILLISECONDS)
                    }
                }
                val stopper = pool.submit<ProcessCompat.TerminationMethod> {
                    Thread.sleep(15L)
                    ProcessCompat.terminateForcibly(proc)
                }

                val method = stopper.get(2, TimeUnit.SECONDS)
                assertTrue(
                    method == ProcessCompat.TerminationMethod.DESTROY_FALLBACK ||
                        method == ProcessCompat.TerminationMethod.NOT_NEEDED,
                )
                for (f in waitFutures) {
                    assertTrue(f.get(2, TimeUnit.SECONDS))
                }
                assertFalse(ProcessCompat.isAlive(proc))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
