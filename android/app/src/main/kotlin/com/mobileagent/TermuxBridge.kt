// Kotlin - TermuxBridge.kt - run commands in Termux without touching the screen
//
// Uses the documented RUN_COMMAND service: our app sends an intent, Termux runs
// the command in its own process and returns stdout/stderr/exit code through a
// broadcast. Requires com.termux.permission.RUN_COMMAND and
// allow-external-apps=true in Termux's termux.properties.
//
// Streamed runs (stream=true) additionally tee the command's output into a log
// file this app can read and poll it while the command runs, pushing
// termuxStarted / termuxOutput / termuxDone events to Dart. RUN_COMMAND's
// pending intent only reports at exit, so the log file is the only way to
// show live output. If the log cannot be created the run degrades silently to
// a plain (non-streamed) one.
package com.mobileagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

object TermuxBridge {

    private const val PACKAGE = "com.termux"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val BASH = "/data/data/com.termux/files/usr/bin/bash"
    private const val LOG_DIR = "/storage/emulated/0/.mobile-agent-logs"
    private const val DONE_CHANNEL = "command_done"

    /** Poll cadence for streamed logs: fast enough to feel live, cheap to run. */
    private const val POLL_MS = 400L

    /** A command whose broadcast never arrives must not poll forever. */
    private const val POLL_GIVE_UP_MS = 4L * 60L * 60L * 1000L

    /** Largest chunk the poller reads per pass. */
    private const val POLL_CHUNK_BYTES = 256 * 1024

    /** One streamed run: the log file the poller tails plus its progress. */
    class Job(
        val id: Int,
        val command: String,
        val title: String,
        val future: CompletableFuture<Map<String, Any?>>,
        val logFile: File,
        val startMs: Long,
        val appContext: Context,
    ) {
        @Volatile var detached: Boolean = false
        @Volatile var byteOffset: Long = 0
        @Volatile var poller: Thread? = null
    }

    /** Plain (non-streamed) runs: a future per id, the pre-streaming shape. */
    private val pending = ConcurrentHashMap<Int, CompletableFuture<Map<String, Any?>>>()

    /** Streamed runs keyed by id; removed by [deliver] or by a poller giving up. */
    private val jobs = ConcurrentHashMap<Int, Job>()
    private val ids = AtomicInteger(1000)

    /**
     * Dart push for job events, armed by MainActivity and invoked from the
     * poller and broadcast threads; the host hops to the UI thread itself.
     */
    @Volatile
    var onJobEvent: ((method: String, args: Map<String, Any?>) -> Unit)? = null

    private fun emit(method: String, args: Map<String, Any?>) {
        val listener = onJobEvent ?: return
        try {
            listener(method, args)
        } catch (_: Throwable) {
        }
    }

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun hasDetachedJobs(): Boolean = jobs.values.any { it.detached }

    /** Marks a streamed job detached: it keeps running in Termux to completion. */
    fun detach(id: Int): Boolean {
        val job = jobs[id] ?: return false
        job.detached = true
        return true
    }

    fun run(
        context: Context,
        command: String,
        workdir: String?,
        timeoutSec: Int,
        stream: Boolean,
        title: String,
    ): Map<String, Any?> {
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

        // Streamed run: tee the output into a log file this app can read while
        // the command runs. Any failure to create the log degrades silently
        // to today's plain run (no events, no registry entry).
        var job: Job? = null
        if (stream) {
            job = try {
                val dir = File(LOG_DIR)
                if (!dir.isDirectory && !dir.mkdirs()) null
                else {
                    // Best-effort permissions on the log dir and file: a
                    // no-op on FUSE shared storage, but they let Termux's
                    // own user write the log on filesystems that honour them.
                    // tee failures stay harmless either way (see the wrap
                    // below), so nothing here is allowed to fail the run.
                    dir.setWritable(true, false)
                    dir.setReadable(true, false)
                    // The name must be unique across app processes: ids
                    // restart at 1000 in each one, so a stale orphan loop in
                    // Termux (process died mid-run, tee still appending)
                    // must never share a file with a fresh job — the new
                    // poller would replay the orphan's output into the
                    // preview. startMs makes the name unique per launch.
                    val startMs = System.currentTimeMillis()
                    File(dir, "job-$id-$startMs.log").let { file ->
                        if (file.exists() || file.createNewFile()) {
                            file.setWritable(true, false)
                            file.setReadable(true, false)
                            Job(id, command, title, future, file, startMs, context.applicationContext)
                        } else {
                            null
                        }
                    }
                }
            } catch (_: Throwable) {
                null
            }
        }
        if (job != null) jobs[id] = job else pending[id] = future

        val resultIntent = Intent(context, TermuxResultReceiver::class.java).putExtra("id", id)
        val flags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(context, id, resultIntent, flags)

        val intent = Intent().apply {
            setClassName(PACKAGE, SERVICE)
            action = "com.termux.RUN_COMMAND"
            putExtra("com.termux.RUN_COMMAND_PATH", BASH)
            // Streamed: stderr merges into stdout (one tee stream). The
            // command's own exit code is preserved via PIPESTATUS[0] no
            // matter what tee does, and tee's stderr is suppressed so a
            // log it cannot write ("Permission denied" on storage-restricted
            // Termux installs) never pollutes the output nor the exit code
            // — streaming stays best-effort. "\$" keeps the bash template
            // out of Kotlin string interpolation.
            putExtra(
                "com.termux.RUN_COMMAND_ARGUMENTS",
                arrayOf(
                    "-lc",
                    if (job != null) {
                        "(${command}) 2>&1 | tee -a '${job.logFile.absolutePath}' 2>/dev/null; exit \${PIPESTATUS[0]}"
                    } else {
                        command
                    },
                ),
            )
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
            jobs.remove(id)
            pending.remove(id)
            return mapOf(
                "ok" to false,
                "error" to "Termux refused the request: ${t.message ?: t.javaClass.simpleName}. " +
                    "Check that the RUN_COMMAND permission is granted to Mobile Agent.",
            )
        }

        if (job != null) {
            emit("termuxStarted", mapOf("jobId" to id))
            startPoller(job)
        }

        return try {
            val out = future.get(timeoutSec.toLong().coerceIn(5, 900), TimeUnit.SECONDS)
            // Plain runs are forget-on-return as before; streamed runs stay
            // registered until the broadcast lands (deliver owns removal).
            if (job == null) pending.remove(id)
            out
        } catch (_: TimeoutException) {
            if (job == null) {
                try {
                    pendingIntent.cancel()
                } catch (_: Throwable) {
                }
                pending.remove(id)
                mapOf("ok" to false, "error" to "Timed out after ${timeoutSec}s. The command may still be running in Termux.")
            } else {
                // Streamed: the registry entry stays so deliver() still
                // completes the future and fires termuxDone whenever the
                // command ends. Marking the job detached here makes that
                // completion post the notification too (a command the user
                // walked away from must wake them), and the jobId lets Dart
                // report backgrounding instead of an error the model would
                // poll on. The command itself keeps running in Termux.
                job.detached = true
                mapOf(
                    "ok" to false,
                    "error" to "Timed out after ${timeoutSec}s. The command may still be running in Termux.",
                    "jobId" to id,
                )
            }
        } catch (t: Throwable) {
            if (job == null) pending.remove(id) else jobs.remove(id)
            mapOf("ok" to false, "error" to (t.message ?: "Termux call failed"))
        }
    }

    /**
     * Tails [job]'s log file and pushes each new completed line chunk to Dart
     * as termuxOutput. Stops when the future completes (deliver removed the
     * job) or, as leak safety, after [POLL_GIVE_UP_MS] without any broadcast.
     */
    private fun startPoller(job: Job) {
        val thread = Thread(
            {
                try {
                    while (!job.future.isDone &&
                        jobs.containsKey(job.id) &&
                        System.currentTimeMillis() - job.startMs < POLL_GIVE_UP_MS
                    ) {
                        Thread.sleep(POLL_MS)
                        val len = try {
                            job.logFile.length()
                        } catch (_: Throwable) {
                            0L
                        }
                        if (len <= job.byteOffset) continue
                        val chunk = try {
                            RandomAccessFile(job.logFile, "r").use { raf ->
                                raf.seek(job.byteOffset)
                                val size = (len - job.byteOffset).toInt().coerceAtMost(POLL_CHUNK_BYTES)
                                val buf = ByteArray(size)
                                val read = raf.read(buf)
                                if (read <= 0) null else buf.copyOf(read)
                            }
                        } catch (_: Throwable) {
                            null
                        } ?: continue
                        // Ship only complete lines; a partial tail waits for
                        // the next pass so Dart never sees half a line.
                        var end = -1
                        for (i in chunk.size - 1 downTo 0) {
                            if (chunk[i] == '\n'.code.toByte()) {
                                end = i + 1
                                break
                            }
                        }
                        if (end < 0) {
                            // One line larger than the read window: ship it
                            // whole rather than stall the stream.
                            end = chunk.size
                        }
                        job.byteOffset += end
                        val delta = String(chunk, 0, end, Charsets.UTF_8)
                        if (delta.isNotEmpty()) {
                            emit("termuxOutput", mapOf("jobId" to job.id, "delta" to delta))
                        }
                    }
                    // Gave up without a broadcast: report the death so the Dart
                    // side can close the row instead of spinning forever.
                    if (!job.future.isDone && jobs.remove(job.id) != null) {
                        try {
                            job.logFile.delete()
                        } catch (_: Throwable) {
                        }
                        val dead = mapOf(
                            "ok" to false,
                            "error" to "No completion arrived from Termux; the job was abandoned " +
                                "after ${POLL_GIVE_UP_MS / 60000} minutes.",
                        )
                        job.future.complete(dead)
                        emit("termuxDone", mapOf("jobId" to job.id) + dead)
                        maybeStopService(job.appContext)
                    }
                } catch (_: Throwable) {
                    // A dead poller must never take the process down; deliver
                    // still completes the future.
                }
            },
            "termux-poll-${job.id}",
        )
        job.poller = thread
        thread.isDaemon = true
        thread.start()
    }

    /** Called by the receiver when Termux broadcasts the finished command. */
    fun deliver(context: Context, intent: Intent) {
        val id = intent.getIntExtra("id", -1)
        val bundle = intent.getBundleExtra("result")
        val job = jobs.remove(id)
        if (job == null) {
            // Plain run: exactly the pre-streaming delivery.
            val future = pending.remove(id) ?: return
            future.complete(resultOf(bundle) ?: noResultError())
            return
        }
        val result = resultOf(bundle) ?: noResultError()
        job.future.complete(result)
        // The title rides along so the Dart completion note can name the job.
        emit("termuxDone", mapOf("jobId" to id, "title" to job.title) + result)
        try {
            job.logFile.delete()
        } catch (_: Throwable) {
        }
        if (job.detached) notifyDone(context, job, result)
        // The foreground service may have been kept alive only for this job.
        maybeStopService(context.applicationContext)
    }

    /** Stopping the run service is safe only when no agent run owns it and no
     *  other detached job still needs the process kept alive. */
    private fun maybeStopService(context: Context) {
        if (hasDetachedJobs() || AgentRunService.isRunActive()) return
        try {
            AgentRunService.stop(context)
        } catch (_: Throwable) {
        }
    }

    private fun noResultError(): Map<String, Any?> = mapOf(
        "ok" to false,
        "error" to "Termux returned no result. Set allow-external-apps=true in " +
            "~/.termux/termux.properties and restart Termux.",
    )

    private fun resultOf(bundle: Bundle?): Map<String, Any?>? {
        if (bundle == null) return null
        val stdout = bundle.getString("stdout", "") ?: ""
        val stderr = bundle.getString("stderr", "") ?: ""
        val exitCode = bundle.getInt("exitCode", -1)
        val err = bundle.getInt("err", 0)
        val errmsg = bundle.getString("errmsg", "") ?: ""
        val outLen = bundle.getString("stdout_original_length")?.toIntOrNull()
        val truncated = outLen != null && outLen > stdout.length
        return mapOf(
            "ok" to (exitCode == 0 && errmsg.isEmpty()),
            "stdout" to stdout,
            "stderr" to stderr,
            "exit_code" to exitCode,
            "truncated" to truncated,
            "error" to if (errmsg.isEmpty()) "" else errmsg,
            "err_code" to err,
        )
    }

    /**
     * Completion notification for detached commands, posted straight from the
     * bridge so it fires even when the Flutter engine is gone. Tapping it
     * opens the chat.
     */
    private fun notifyDone(context: Context, job: Job, result: Map<String, Any?>) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                manager.getNotificationChannel(DONE_CHANNEL) == null
            ) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        DONE_CHANNEL,
                        "Finished commands",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply { description = "A backgrounded command finished" },
                )
            }
            val open = PendingIntent.getActivity(
                context,
                job.id,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, DONE_CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            val exit = result["exit_code"] ?: "?"
            // The command's own short title when it carried one; the command
            // line otherwise.
            val label = if (job.title.isBlank()) {
                job.command.lineSequence().firstOrNull()?.take(80) ?: ""
            } else {
                job.title
            }
            manager.notify(
                job.id,
                builder
                    .setContentTitle("Command finished")
                    .setContentText("exit $exit · $label")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build(),
            )
        } catch (_: Throwable) {
            // A failed notification must never break delivery.
        }
    }
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        TermuxBridge.deliver(context, intent)
    }
}
