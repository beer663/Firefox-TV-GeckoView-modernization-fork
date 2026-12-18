package org.mozilla.tv.browser

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoWebExecutor
import java.io.File
import java.util.concurrent.TimeUnit

/** One runtime per app process, with Gecko's normal rendering/network defaults. */
class BrowserApp : Application() {
    override fun onCreate() {
        super.onCreate()

        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                File(filesDir, "last-browser-crash.txt").writeText(
                    Log.getStackTraceString(error).take(24000)
                )
            } catch (_: Exception) {
            }

            try {
                previous?.uncaughtException(thread, error)
            } finally {
                Process.killProcess(Process.myPid())
            }
        }
    }

    companion object {
        private const val TAG = "TVBrowser"
        private var runtime: GeckoRuntime? = null
        private var executor: GeckoWebExecutor? = null
        private var lastSearchConnect = -30000L

        @JvmStatic
        fun getRuntime(context: Context): GeckoRuntime {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())

            runtime?.let {
                Log.d(TAG, "GECKO_RUNTIME_REUSED")
                return it
            }

            val startedAt = SystemClock.elapsedRealtime()
            Log.i(TAG, "GECKO_RUNTIME_CREATE_BEGIN")

            return GeckoRuntime.create(
                context.applicationContext,
                GeckoRuntimeSettings.Builder()
                    .extensionsWebAPIEnabled(true)
                    .crashHandler(NativeCrashService::class.java)
                    .build()
            ).also {
                runtime = it
                Log.i(
                    TAG,
                    "GECKO_RUNTIME_CREATE_RETURN " +
                        "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms"
                )

                // Local content scripts only. Page loading does not wait for installation.
                it.webExtensionController.ensureBuiltIn(
                    "resource://android/assets/tv-video/",
                    "tv-video@mom-browser.local"
                ).accept(
                    { Log.i(TAG, "TV video controls ready") },
                    { error ->
                        Log.e(TAG, "TV video controls could not load", error)
                    }
                )
            }
        }

        /**
         * GeckoView 150+ no longer prelaunches a content process when the runtime is created.
         * Warm it up before the first navigation when Android is not reporting low memory.
         * GeckoRuntime.warmUp() is idempotent, so callers can safely use lifecycle and
         * navigation entry points without creating multiple preallocated processes.
         */
        @JvmStatic
        fun warmUpIfMemoryAllows(context: Context, reason: String) {
            check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())

            try {
                val memory = ActivityManager.MemoryInfo()
                context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)

                if (memory.lowMemory) {
                    Log.i(
                        TAG,
                        "GECKO_WARMUP_SKIPPED reason=$reason lowMemory=true " +
                            "available=${memory.availMem / 1048576}MiB"
                    )
                    return
                }

                val startedAt = SystemClock.elapsedRealtime()
                getRuntime(context).warmUp()
                Log.i(
                    TAG,
                    "GECKO_WARMUP_REQUESTED reason=$reason " +
                        "available=${memory.availMem / 1048576}MiB " +
                        "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms"
                )
            } catch (error: Exception) {
                Log.w(TAG, "GECKO_WARMUP_FAILED reason=$reason", error)
            }
        }

        /** A connection only: no results page, query, or extra browser session is loaded. */
        fun prepareSearchConnection(context: Context) {
            // Address entry gives Gecko time to prepare while the user types.
            warmUpIfMemoryAllows(context, "address-focus")

            val now = SystemClock.elapsedRealtime()
            if (now - lastSearchConnect < 30000) return
            lastSearchConnect = now
            try {
                val memory = ActivityManager.MemoryInfo()
                context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                if (memory.lowMemory) return
                val web = executor ?: GeckoWebExecutor(getRuntime(context)).also { executor = it }
                web.speculativeConnect("https://www.google.com")
            } catch (error: Exception) {
                Log.d(TAG, "Search connection preparation skipped", error)
            }
        }

        /** Only called from the manually opened diagnostics screen, on a worker. */
        fun crashReport(context: Context): String = buildString {
            append("Native crash recorder: enabled\n\nSaved native Gecko crash:\n")

            val native = File(context.filesDir, "last-native-crash.txt")
            append(
                if (native.isFile) native.readText().take(24000)
                else "None recorded.\n"
            )

            append("\nSaved Java crash:\n")

            val saved = File(context.filesDir, "last-browser-crash.txt")
            append(
                if (saved.isFile) saved.readText().take(24000)
                else "None recorded.\n"
            )

            if (Build.VERSION.SDK_INT >= 30) {
                append("\nRecent Android process exits:\n")

                try {
                    val manager = context.getSystemService(ActivityManager::class.java)

                    manager.getHistoricalProcessExitReasons(context.packageName, 0, 6)
                        .forEach {
                            append(
                                "${it.processName}: reason=${it.reason} " +
                                    "status=${it.status} ${it.description}\n"
                            )
                        }
                } catch (error: Exception) {
                    append(error.message).append('\n')
                }
            } else {
                append("\nAndroid process exit history requires Android 11 or later.\n")
            }

            append("\nRecent browser logs:\n")

            var logFile: File? = null

            try {
                val file = File.createTempFile("browser-log-", ".txt", context.cacheDir)
                logFile = file

                val process = ProcessBuilder(
                    "logcat", "-d", "-t", "1500", "-v", "brief",
                    "TVBrowser:I", "AndroidRuntime:E", "Gecko:E",
                    "libc:F", "DEBUG:F", "*:S"
                ).redirectErrorStream(true).redirectOutput(file).start()

                if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroy()

                append(file.readText().takeLast(16000))
            } catch (error: Exception) {
                append(error.message)
            } finally {
                logFile?.delete()
            }
        }
    }
}
