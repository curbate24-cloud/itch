package io.itch.unofficial.butlerpoc.testapp

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.itch.unofficial.butlerpoc.ButlerPocRunner
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Disposable Phase 3C runtime validation activity.
 * Runs ButlerPocRunner.runFullValidationSuite() on a background thread, logs structured
 * output under tag "ButlerPocTest", writes JSON results to filesDir/butler-poc-report.json,
 * and renders the verbatim report on screen.
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = "ButlerPocTest"
        const val REPORT_FILENAME = "butler-poc-report.json"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var outputView: TextView
    private lateinit var runButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#141414"))
            setPadding(32, 48, 32, 32)
        }

        runButton = Button(this).apply {
            text = "Run Butler POC"
            setOnClickListener { runValidation() }
        }

        outputView = TextView(this).apply {
            setTextColor(Color.parseColor("#E6E6E6"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            text = "Starting Butler ARM64 POC validation...\n"
        }

        val scroll = ScrollView(this).apply {
            addView(outputView)
        }

        root.addView(runButton)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        setContentView(root)

        runValidation()
    }

    private fun runValidation() {
        runButton.isEnabled = false
        outputView.text = "Running Butler ARM64 POC validation...\n"

        executor.execute {
            val runner = ButlerPocRunner(applicationContext)
            val reportFile = File(filesDir, REPORT_FILENAME)
            try {
                Log.i(TAG, "Starting full validation suite; binary=${runner.binaryFile().absolutePath}")
                val report = runner.runFullValidationSuite(
                    useMemoryDb = false,
                    expectedSha256 = ButlerPocRunner.EXPECTED_SHA256,
                )
                val jsonText = report.toJson().toString(2)
                reportFile.writeText(jsonText)
                Log.i(TAG, "PASS wrote ${reportFile.absolutePath}")
                logLongInfo(jsonText)

                runOnUiThread {
                    outputView.text = "PASS\nReport: ${reportFile.absolutePath}\n\n$jsonText"
                    runButton.isEnabled = true
                }
            } catch (t: Throwable) {
                val errJson = JSONObject()
                    .put("status", "FAIL")
                    .put("errorType", t::class.java.name)
                    .put("message", t.message ?: "(no message)")
                    .put("stackTrace", Log.getStackTraceString(t))
                    .toString(2)
                try {
                    reportFile.writeText(errJson)
                } catch (_: Throwable) {
                }
                Log.e(TAG, "FAIL validation suite", t)

                runOnUiThread {
                    outputView.text = "FAIL\nReport: ${reportFile.absolutePath}\n\n$errJson"
                    runButton.isEnabled = true
                }
            }
        }
    }

    private fun logLongInfo(text: String) {
        val chunkSize = 3500
        var idx = 0
        while (idx < text.length) {
            val end = minOf(idx + chunkSize, text.length)
            Log.i(TAG, text.substring(idx, end))
            idx = end
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdownNow()
    }
}
