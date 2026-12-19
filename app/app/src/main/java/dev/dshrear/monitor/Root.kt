package dev.dshrear.monitor

import java.util.concurrent.TimeUnit

/**
 * Root shell helpers: everything here runs `su -M -c <cmd>` (KernelSU, global
 * mount namespace so sibling apps' data dirs are visible).
 * Used for rear-display placement and DSH Go engine discovery.
 */
object Root {

    data class Result(val code: Int, val output: String)

    /** Run [cmd] via `su -M -c`. KernelSU `-M` forces the global mount namespace — the
     *  app's own namespace can hide other apps' /data/data (observed on HyperOS + KernelSU
     *  3.3.2: ENOENT for /data/data/<other-pkg> without -M). Returns null if su is
     *  unavailable or the process could not start. */
    fun exec(cmd: String, timeoutSeconds: Long = 15): Result? = runCatching {
        val process = ProcessBuilder("su", "-M", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        val out = StringBuilder()
        val reader = process.inputStream.bufferedReader()
        val t = Thread {
            reader.forEachLine { out.append(it).append('\n') }
        }
        t.start()
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroy()
            return@runCatching Result(-1, out.toString())
        }
        t.join(1000)
        Result(process.exitValue(), out.toString())
    }.getOrNull()

    fun available(): Boolean {
        val r = exec("id", 5) ?: return false
        return r.code == 0 && r.output.contains("uid=")
    }

    /** Installed packages whose name contains "dsh" (case-insensitive). */
    fun dshPackages(ownPackage: String): List<String> {
        val r = exec("pm list packages", 10) ?: return emptyList()
        return r.output.lineSequence()
            .map { it.removePrefix("package:").trim() }
            .filter { it.contains("dsh", ignoreCase = true) && it != ownPackage }
            .toList()
    }

    /** Numeric uid of a package, or null. Prefers `stat` on the data dir (dumpsys is unreliable on HyperOS). */
    fun packageUid(pkg: String): Int? {
        val stat = exec("stat -c %u /data/data/$pkg 2>/dev/null", 10)
        val uid = stat?.output?.trim()?.toIntOrNull()
        if (uid != null && uid > 0) return uid
        val r = exec("dumpsys package $pkg | grep -m1 'userId='", 10) ?: return null
        val m = Regex("userId=(\\d+)").find(r.output) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    /** First .credentials.yaml under the package's data dir, or null. [diag] receives raw diagnostics. */
    fun findCredentialsFile(pkg: String, diag: (String) -> Unit = {}): String? {
        val r = exec("find /data/data/$pkg -name '.credentials.yaml' 2>/dev/null | head -1", 25)
        diag("find rc=${r?.code} out='${r?.output?.trim()?.take(140)}'")
        if (r != null && r.code == 0) {
            val path = r.output.trim().lines().firstOrNull { it.isNotBlank() }
            if (path != null) return path
        }
        // Fallback: DSH Go's known runtime layout (rootfs PRoot home).
        val direct = "/data/data/$pkg/files/runtime/rootfs/root/.dsh/.credentials.yaml"
        val r2 = exec("test -f '$direct' && echo yes", 10)
        diag("direct rc=${r2?.code} out='${r2?.output?.trim()}'")
        if (r2?.output?.contains("yes") == true) return direct
        return null
    }

    fun readFile(path: String): String? {
        val r = exec("cat '$path' 2>/dev/null", 10) ?: return null
        return if (r.code == 0) r.output else null
    }

    /**
     * Listening TCP ports (from /proc/net/tcp + tcp6). When [uid] is given,
     * only sockets owned by that uid are returned.
     */
    fun listeningPorts(uid: Int?): List<Int> {
        val ports = sortedSetOf<Int>()
        for (file in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val r = exec("cat $file 2>/dev/null", 10) ?: continue
            for (line in r.output.lines().drop(1)) {
                val f = line.trim().split(Regex("\\s+"))
                if (f.size < 8) continue
                if (f[3] != "0A") continue // TCP_LISTEN
                if (uid != null && f[7].toIntOrNull() != uid) continue
                val local = f[1]
                val portHex = local.substringAfterLast(':', "")
                val port = portHex.toIntOrNull(16) ?: continue
                if (port in 1..65535) ports.add(port)
            }
        }
        return ports.toList()
    }

    /**
     * Find the RootTask id whose stack contains [activityName], via `am stack list`
     * (blocks look like "RootTask id=N ..." followed by "  taskId=M: pkg/... topActivity=...").
     */
    fun findRootTaskId(activityName: String): String? {
        val r = exec("am stack list", 10) ?: return null
        if (r.code != 0) return null
        var current: String? = null
        for (line in r.output.lineSequence()) {
            Regex("RootTask id=(\\d+)").find(line)?.let { current = it.groupValues[1] }
            if (current != null && line.contains(activityName)) return current
        }
        return null
    }

    /**
     * Move a root task to [displayId] through the hidden ActivityTaskManager binder
     * transaction (transaction 50 = moveRootTaskToDisplay(rootTaskId, displayId)).
     * NOTE: with `miui.rear.policy=1` declared (app + activity), a rooted
     * `am start --display 1` now starts DIRECTLY on the rear panel — that is the
     * primary path (Root.launchOnDisplay / MonitorService.launchRear), verified on
     * Xiaomi 17 Pro Max / HyperOS 3. This move is kept only as a fallback for when a
     * task somehow lands on the wrong display. Requires root; success output is
     * "Result: Parcel( 0x00000000 ... )", failures carry an Exception.
     */
    fun moveRootTaskToDisplay(rootTaskId: String, displayId: Int = 1): Result? =
        exec("service call activity_task 50 i32 $rootTaskId i32 $displayId", 10)
}
