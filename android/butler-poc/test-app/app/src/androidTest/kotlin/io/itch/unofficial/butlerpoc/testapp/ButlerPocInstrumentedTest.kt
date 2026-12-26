package io.itch.unofficial.butlerpoc.testapp

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.itch.unofficial.butlerpoc.ButlerPocRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Automated instrumented test for Phase 3C runtime validation inside the
 * real Android untrusted_app sandbox (arm64-v8a).
 */
@RunWith(AndroidJUnit4::class)
class ButlerPocInstrumentedTest {

    @Test
    fun fullButlerLifecycleAndFaultTolerance() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val runner = ButlerPocRunner(context)
        val report = runner.runFullValidationSuite(
            useMemoryDb = false,
            expectedSha256 = ButlerPocRunner.EXPECTED_SHA256,
        )

        val jsonText = report.toJson().toString(2)
        val outFile = File(context.filesDir, "butler-poc-instrumented-report.json")
        outFile.writeText(jsonText)
        Log.i("ButlerPocTest", "INSTRUMENTED_REPORT_PATH=${outFile.absolutePath}")
        var i = 0
        while (i < jsonText.length) {
            val end = minOf(i + 3500, jsonText.length)
            Log.i("ButlerPocTest", jsonText.substring(i, end))
            i = end
        }

        assertEquals(ButlerPocRunner.EXPECTED_SHA256, report.binarySha256)
        assertTrue("libbutler.so must be executable", report.binaryCanExecute)

        // First boot cycle
        assertTrue("first Version.Get non-empty", report.firstCycle.version.isNotEmpty())
        assertEquals("first Profile.List empty on fresh DB", 0, report.firstCycle.profileCount)
        assertTrue("first System.StatFS totalBytes > 0", report.firstCycle.totalBytes > 0L)
        assertEquals("first Meta.Shutdown exit 0", 0, report.firstCycle.exitCode)

        // Restart cycle
        assertTrue("restart Version.Get non-empty", report.restartCycle.version.isNotEmpty())
        assertEquals("restart Profile.List empty", 0, report.restartCycle.profileCount)
        assertTrue("restart System.StatFS totalBytes > 0", report.restartCycle.totalBytes > 0L)
        assertEquals("restart Meta.Shutdown exit 0", 0, report.restartCycle.exitCode)

        // Fault tolerance checks
        assertEquals("JSON-RPC method-not-found code", -32601L, report.faultTolerance.unknownMethodCode)
        assertTrue("Meta.Flow triggered bounded timeout", report.faultTolerance.timeoutTriggeredOnMetaFlow)
        assertTrue("Meta.Flow process exited after kill", report.faultTolerance.timeoutProcessExited)
        assertTrue("forced kill exited non-zero", report.faultTolerance.forcedKillExitCode != 0)
        assertTrue("post-kill RPC failed fast", report.faultTolerance.postKillRpcFailedFast)
        assertEquals("recovery cycle exited 0", 0, report.faultTolerance.recoveryCycle.exitCode)
    }
}
