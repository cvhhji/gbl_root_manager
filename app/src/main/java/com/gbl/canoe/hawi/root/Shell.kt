package com.gbl.canoe.hawi.root

import java.io.File
import java.util.concurrent.TimeUnit


class RootShell {
    @Volatile private var operationToken: String? = null
    @Volatile private var originalDir: String? = null
    private var originalOwner: Int = 0
    private var session: Process? = null
    private var sessionError = StringBuilder()
    private var sessionOutput = StringBuilder()
    private var outputThread: Thread? = null
    private var errorThread: Thread? = null

    private fun snapshot(buffer: StringBuilder): String = synchronized(buffer) { buffer.toString() }


    @Synchronized fun beginOperation(backend: String, originals: String? = null, owner: Int = 0): Result {
        if (session != null) return Result(1, "", "Another operation is running")
        val token = java.util.UUID.randomUUID().toString()
        var started: Process? = null
        return try {
            val process = ProcessBuilder("su", "-M", "-c",
                "export EFI_MANAGER_TOKEN=" + q(token) + "; exec sh " + q(backend) + " session").start()
            started = process
            sessionError = StringBuilder()
            sessionOutput = StringBuilder()
            val errors = sessionError
            val output = sessionOutput
            errorThread = Thread {
                process.errorStream.bufferedReader().use { reader ->
                    reader.forEachLine { synchronized(errors) { errors.append(it).append('\n') } }
                }
            }.apply { isDaemon = true; start() }
            val readiness = java.util.concurrent.CompletableFuture<String?>()
            outputThread = Thread {
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        readiness.complete(reader.readLine())
                        reader.forEachLine { synchronized(output) { output.append(it).append('\n') } }
                    }
                } catch (e: Exception) { readiness.completeExceptionally(e) }
            }.apply { isDaemon = true; start() }
            val ready = readiness.get(15, TimeUnit.SECONDS)
            if (ready != "READY") {
                process.outputStream.close()
                process.waitFor(5, TimeUnit.SECONDS)
                errorThread?.join(2000)
                Result(1, snapshot(output), snapshot(errors).ifBlank { "Cannot acquire operation lock" })
            } else {
                session = process
                operationToken = token
                originalDir = originals
                originalOwner = owner
                Result(0, "", "")
            }
        } catch (e: Exception) {
            runCatching { started?.outputStream?.close() }
            Result(1, "", e.toString())
        }
    }

    @Synchronized fun endOperation(commit: Boolean): Result {
        val process = session ?: return Result(1, "", "No active operation")
        var ended = false
        return try {
            process.outputStream.bufferedWriter().use { writer ->
                writer.write(if (commit) "COMMIT\n" else "ROLLBACK\n")
                writer.flush()
            }
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                Result(124, "", "Operation cleanup is still running; retain backups")
            } else {
                ended = true
                outputThread?.join(2000)
                errorThread?.join(2000)
                Result(process.exitValue(), snapshot(sessionOutput), snapshot(sessionError))
            }
        } finally {
            if (ended) session = null
            operationToken = null
            originalDir = null
        }
    }

    data class Result(val code: Int, val out: String, val err: String) {
        val ok: Boolean get() = code == 0
    }

    fun available(): Boolean {
        val r = run("id -u")
        return r.ok && r.out.trim() == "0"
    }

    fun run(script: String, timeoutMs: Long = 120_000): Result {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-M", "-c",
                (operationToken?.let { "export EFI_MANAGER_TOKEN=" + q(it) + "; " } ?: "") +
                (originalDir?.let { "export EFI_MANAGER_BACKUP_DIR=" + q(it) + " EFI_MANAGER_BACKUP_OWNER=$originalOwner; " } ?: "") +
                script))
            val outBox = arrayOf("")
            val errBox = arrayOf("")
            val tOut = Thread { outBox[0] = p.inputStream.bufferedReader().readText() }.apply { isDaemon = true }
            val tErr = Thread { errBox[0] = p.errorStream.bufferedReader().readText() }.apply { isDaemon = true }
            tOut.start()
            tErr.start()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                return Result(124, "", "timeout: $script")
            }
            tOut.join(2000)
            tErr.join(2000)
            Result(p.exitValue(), outBox[0], errBox[0])
        } catch (e: Exception) {
            Result(-1, "", e.toString())
        }
    }

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"


    fun copyAsRoot(src: File, dst: String): Result =
        run("mkdir -p ${q(dst.substringBeforeLast('/'))} && " +
            "cp ${q(src.absolutePath)} ${q(dst)} && chmod 0755 ${q(dst)}")
}
