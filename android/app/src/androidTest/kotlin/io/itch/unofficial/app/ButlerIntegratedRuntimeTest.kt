package io.itch.unofficial.app

import android.os.Process as AndroidProcess
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phase 3D.1 integrated runtime validation test exercising the REAL production
 * ButlerProcessManager singleton inside io.itch.unofficial.app (no fake data,
 * no mock daemon, no duplicate test process manager).
 */
@RunWith(AndroidJUnit4::class)
class ButlerIntegratedRuntimeTest {

    companion object {
        private const val TAG = "ButlerIntegratedTest"
    }

    @Test
    fun validateIntegratedButlerLifecycleAndConcurrency() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = ButlerProcessManager.getInstance(context)
        val report = JSONObject()

        try {
            // 1. Clean baseline stop + concurrent start() storm -> MUST yield 1 PID / 1 generation.
            manager.stop()
            val stormPool = Executors.newFixedThreadPool(4)
            val stormSnapshots = try {
                val tasks = (1..4).map { Callable { manager.start() } }
                stormPool.invokeAll(tasks).map { it.get(20, TimeUnit.SECONDS) }
            } finally {
                stormPool.shutdownNow()
            }

            val stormPids = stormSnapshots.mapNotNull { it.pid }.toSet()
            val stormGens = stormSnapshots.map { it.instanceGeneration }.toSet()
            assertEquals("Concurrent start() storm must produce exactly 1 PID: $stormPids", 1, stormPids.size)
            assertEquals("Concurrent start() storm must produce exactly 1 generation: $stormGens", 1, stormGens.size)
            val initialStatus = stormSnapshots.first()
            val initialPid = initialStatus.pid
            assertNotNull("Butler PID must be resolvable", initialPid)
            assertTrue("Butler must be running", initialStatus.running)
            assertEquals(ButlerProcessManager.EXPECTED_SHA256, initialStatus.binarySha256)

            // 2. Sequential Version.Get + Profile.List on the exact same process.
            val v1 = manager.call("Version.Get", JSONObject())
            val v1Obj = v1.result as JSONObject
            val version = v1Obj.optString("version")
            assertTrue("Version.Get must return non-empty version", version.isNotEmpty())

            val p1 = manager.call("Profile.List", JSONObject())
            val p1Obj = p1.result as JSONObject
            val profilesArray = p1Obj.optJSONArray("profiles")
            val profileCount = profilesArray?.length() ?: 0
            val statusAfterSeq = manager.status()
            assertEquals("Sequential calls must reuse same PID", initialPid, statusAfterSeq.pid)
            assertEquals("Sequential calls must reuse same generation", initialStatus.instanceGeneration, statusAfterSeq.instanceGeneration)
            assertEquals("No leaked pending requests after sequential calls", 0, statusAfterSeq.activeRequestCount)

            // 3. Concurrent RPC requests (6 parallel calls) on the shared process.
            val rpcPool = Executors.newFixedThreadPool(6)
            val concurrentResults = try {
                val tasks = listOf(
                    Callable { manager.call("Version.Get", JSONObject()) },
                    Callable { manager.call("Profile.List", JSONObject()) },
                    Callable { manager.call("System.StatFS", JSONObject().put("path", context.filesDir.absolutePath)) },
                    Callable { manager.call("Version.Get", JSONObject()) },
                    Callable { manager.call("Profile.List", JSONObject()) },
                    Callable { manager.call("System.StatFS", JSONObject().put("path", context.filesDir.absolutePath)) },
                )
                rpcPool.invokeAll(tasks).map { it.get(20, TimeUnit.SECONDS) }
            } finally {
                rpcPool.shutdownNow()
            }
            assertEquals(6, concurrentResults.size)
            val statusAfterConcurrent = manager.status()
            assertEquals("Concurrent RPCs must share same PID", initialPid, statusAfterConcurrent.pid)
            assertEquals("No leaked pending requests after concurrent calls", 0, statusAfterConcurrent.activeRequestCount)

            // 4. Health check uses same PID.
            val health = manager.healthCheck()
            assertTrue("Health check must succeed", health.ok)
            assertEquals("Health check must share same PID", initialPid, health.status.pid)

            // 5. Graceful stop -> exit code 0.
            val stopped = manager.stop()
            assertFalse("Butler must not be running after stop()", stopped.running)
            assertEquals("Expected STOPPED state", ButlerProcessManager.State.STOPPED, stopped.state)
            assertEquals("Graceful Meta.Shutdown should exit 0", 0, stopped.lastExitCode)

            // 6. Restart against persistent DB.
            val restarted = manager.restart()
            assertTrue("Butler must be running after restart()", restarted.running)
            assertTrue("Generation must advance on restart", restarted.instanceGeneration > initialStatus.instanceGeneration)
            val p2 = manager.call("Profile.List", JSONObject())
            val p2Obj = p2.result as JSONObject
            assertEquals("Restarted DB Profile.List count", profileCount, p2Obj.optJSONArray("profiles")?.length() ?: 0)

            // 7. Real external SIGKILL death detection + recovery.
            val killPid = restarted.pid!!
            val aliveBeforeKill = restarted.running
            AndroidProcess.sendSignal(killPid, AndroidProcess.SIGNAL_KILL)
            val deadlineMs = System.currentTimeMillis() + 5_000L
            var afterKill = manager.status()
            while (afterKill.running && System.currentTimeMillis() < deadlineMs) {
                Thread.sleep(50L)
                afterKill = manager.status()
            }
            // Give stdout EOF handler a brief moment to record exit code & reason.
            Thread.sleep(300L)
            afterKill = manager.status()
            assertFalse("Butler must be detected dead after SIGKILL", afterKill.running)

            // 8. Automatic recovery on next RPC call.
            val recovered = manager.call("Version.Get", JSONObject())
            val recoveredStatus = manager.status()
            assertTrue("Butler must recover and run on next RPC", recoveredStatus.running)
            assertNotEquals("Recovered Butler must be a new OS process", killPid, recoveredStatus.pid)
            assertTrue("Recovered Butler must be a newer generation", recoveredStatus.instanceGeneration > restarted.instanceGeneration)
            assertEquals("No leaked pending requests after recovery", 0, recoveredStatus.activeRequestCount)

            // Clean final shutdown.
            val finalStop = manager.stop()
            assertEquals(0, finalStop.lastExitCode)

            report
                .put("status", "PASS")
                .put("concurrentStartUniquePids", JSONArray(stormPids.toList()))
                .put("concurrentStartUniqueGenerations", JSONArray(stormGens.toList()))
                .put("initialPid", initialPid)
                .put("versionResult", v1Obj)
                .put("profileListResult", p1Obj)
                .put("concurrentRpcCount", concurrentResults.size)
                .put("healthLatencyMs", health.latencyMs)
                .put("gracefulStopExitCode", stopped.lastExitCode)
                .put("gracefulStopReason", stopped.lastExitReason)
                .put("restartedGeneration", restarted.instanceGeneration)
                .put("aliveBeforeExternalSigkill", aliveBeforeKill)
                .put("afterSigkillState", afterKill.state.wireValue)
                .put("afterSigkillExitCode", afterKill.lastExitCode ?: JSONObject.NULL)
                .put("afterSigkillReason", afterKill.lastExitReason ?: JSONObject.NULL)
                .put("recoveredPid", recoveredStatus.pid)
                .put("recoveredVersionResult", recovered.result as JSONObject)
                .put("finalStopExitCode", finalStop.lastExitCode)
        } catch (t: Throwable) {
            report
                .put("status", "FAIL")
                .put("error", t.message ?: t::class.java.name)
                .put("stackTrace", Log.getStackTraceString(t))
            throw t
        } finally {
            val outFile = File(context.filesDir, "butler-integrated-runtime-report.json")
            val text = report.toString(2)
            outFile.writeText(text)
            Log.i(TAG, "REPORT_PATH=${outFile.absolutePath}")
            var i = 0
            while (i < text.length) {
                val end = minOf(i + 3500, text.length)
                Log.i(TAG, text.substring(i, end))
                i = end
            }
        }
    }
}
