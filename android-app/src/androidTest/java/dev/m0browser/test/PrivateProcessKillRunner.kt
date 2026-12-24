package dev.m0browser.test

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnitRunner
import java.io.PrintWriter
import java.io.StringWriter

/**
 * Dedicated runner for T04 real process-kill scenarios:
 *   adb shell am instrument -w -r -e runnerClass dev.m0browser.test.PrivateProcessKillRunner \
 *       -e phase 1 dev.m0browser.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Kept out of @Test discovery so normal `connectedAndroidTest` runs never kill their own process.
 */
class PrivateProcessKillRunner : AndroidJUnitRunner() {
    private var launchArgs: Bundle? = null

    override fun onCreate(arguments: Bundle?) {
        launchArgs = arguments
        super.onCreate(arguments)
    }

    override fun onStart() {
        val args = launchArgs ?: InstrumentationRegistry.getArguments()
        val phase = args.getString("phase")
        if (phase != "1" && phase != "2") {
            super.onStart()
            return
        }
        // Instrumentation.onStart() may run on the main thread. Never block it with join():
        // the test body uses runOnMainSync and WebView requires the main thread to remain free.
        Thread {
            val results = Bundle()
            try {
                val test = PrivateLifecycleTest()
                if (phase == "1") {
                    // Tell adb shell am instrument we are alive and running; then the process kills itself.
                    results.putString("stream", "PHASE1_STARTED killing process now\n")
                    sendStatus(2, results)
                    test.runPhase1KillProcessForTest()
                    val fail = Bundle()
                    fail.putString("stream", "ERROR: phase1 returned without killing process\n")
                    finish(-1, fail)
                } else {
                    test.runPhase2VerifyAfterColdStartForTest()
                    results.putString("stream", "\nOK (t04_phase2_verifyColdStartAfterKillProcess)\n")
                    finish(0, results)
                }
            } catch (e: Throwable) {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                results.putString("stream", "\nFAIL: ${e.javaClass.simpleName}: ${e.message}\n$sw\n")
                finish(-1, results)
            }
        }.start()
    }
}
