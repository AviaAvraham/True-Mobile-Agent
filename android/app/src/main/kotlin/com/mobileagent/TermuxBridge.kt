// Kotlin - TermuxBridge.kt - run commands in Termux without touching the screen
//
// Uses the documented RUN_COMMAND service: our app sends an intent, Termux runs
// the command in its own process and returns stdout/stderr/exit code through a
// broadcast. Requires com.termux.permission.RUN_COMMAND and
// allow-external-apps=true in Termux's termux.properties.
package com.mobileagent

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

object TermuxBridge {

    private const val PACKAGE = "com.termux"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val BASH = "/data/data/com.termux/files/usr/bin/bash"

    private val pending = ConcurrentHashMap<Int, CompletableFuture<Map<String, Any?>>>()
    private val ids = AtomicInteger(1000)

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun run(context: Context, command: String, workdir: String?, timeoutSec: Int): Map<String, Any?> {
        if (command.isBlank()) return mapOf("ok" to false, "error" to "command is required")
        if (!installed(context)) {
            return mapOf(
                "ok" to false,
                "error" to "Termux is not installed. Install it from F-Droid (Settings -> Termux) " +
                    "and set allow-external-apps=true, then say 'continue'.",
                "needs_termux" to true,
            )
        }

        val id = ids.incrementAndGet()
        val future = CompletableFuture<Map<String, Any?>>()
        pending[id] = future

        val resultIntent = Intent(context, TermuxResultReceiver::class.java).putExtra("id", id)
        val flags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(context, id, resultIntent, flags)

        val intent = Intent().apply {
            setClassName(PACKAGE, SERVICE)
            action = "com.termux.RUN_COMMAND"
            putExtra("com.termux.RUN_COMMAND_PATH", BASH)
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", command))
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            // "3" = keep the current session and do not open the Termux activity.
            putExtra("com.termux.RUN_COMMAND_SESSION_ACTION", "3")
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "Mobile Agent")
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", command.take(160))
            if (!workdir.isNullOrBlank()) putExtra("com.termux.RUN_COMMAND_WORKDIR", workdir)
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pendingIntent)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (t: Throwable) {
            pending.remove(id)
            return mapOf(
                "ok" to false,
                "error" to "Termux refused the request: ${t.message ?: t.javaClass.simpleName}. " +
                    "Check that the RUN_COMMAND permission is granted to Mobile Agent.",
            )
        }

        return try {
            future.get(timeoutSec.toLong().coerceIn(5, 900), TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            try {
                pendingIntent.cancel()
            } catch (_: Throwable) {
            }
            mapOf("ok" to false, "error" to "Timed out after ${timeoutSec}s. The command may still be running in Termux.")
        } catch (t: Throwable) {
            mapOf("ok" to false, "error" to (t.message ?: "Termux call failed"))
        } finally {
            pending.remove(id)
        }
    }

    /** Called by the receiver when Termux broadcasts the finished command. */
    fun deliver(intent: Intent) {
        val id = intent.getIntExtra("id", -1)
        val bundle = intent.getBundleExtra("result")
        val future = pending.remove(id) ?: return
        if (bundle == null) {
            future.complete(
                mapOf(
                    "ok" to false,
                    "error" to "Termux returned no result. Set allow-external-apps=true in " +
                        "~/.termux/termux.properties and restart Termux.",
                ),
            )
            return
        }
        val stdout = bundle.getString("stdout", "") ?: ""
        val stderr = bundle.getString("stderr", "") ?: ""
        val exitCode = bundle.getInt("exitCode", -1)
        val err = bundle.getInt("err", 0)
        val errmsg = bundle.getString("errmsg", "") ?: ""
        val outLen = bundle.getString("stdout_original_length")?.toIntOrNull()
        val truncated = outLen != null && outLen > stdout.length

        future.complete(
            mapOf(
                "ok" to (exitCode == 0 && errmsg.isEmpty()),
                "stdout" to stdout,
                "stderr" to stderr,
                "exit_code" to exitCode,
                "truncated" to truncated,
                "error" to if (errmsg.isEmpty()) "" else errmsg,
                "err_code" to err,
            ),
        )
    }
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBridge.deliver(intent)
    }
}
