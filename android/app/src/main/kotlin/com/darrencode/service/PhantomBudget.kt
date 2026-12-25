package com.darrencode.service

import java.io.File

/**
 * Android's phantom-process budget: the system kills child processes past a
 * system-wide limit of about 32 (the "Process completed (signal 9)" death)
 * unless the boost turned the monitor off. This counts our own descendant
 * processes from /proc so the survival card can warn before SIGKILL
 * territory instead of after it. Pure logic, unit-tested; the /proc read is
 * the only impure part and it fails soft to zero.
 */
object PhantomBudget {
    const val LIMIT = 32
    const val WARN_AT = 24
    const val CRITICAL_AT = 30

    enum class Level { OK, WARN, CRITICAL }

    /** Warn/critical only matter while the boost is off; with it on the
     * monitor does not kill at this limit, so the card stays quiet. */
    fun level(descendantCount: Int, boostApplied: Boolean): Level = when {
        boostApplied -> Level.OK
        descendantCount >= CRITICAL_AT -> Level.CRITICAL
        descendantCount >= WARN_AT -> Level.WARN
        else -> Level.OK
    }

    /** One line appended to the status reason, or null when there is
     * nothing worth saying. */
    fun warning(descendantCount: Int, boostApplied: Boolean): String? =
        when (level(descendantCount, boostApplied)) {
            Level.OK -> null
            Level.WARN -> "$descendantCount child processes running, near Android's " +
                "$LIMIT phantom-process limit. Apply the boost before starting more agents."
            Level.CRITICAL -> "$descendantCount child processes running, at Android's " +
                "$LIMIT phantom-process limit. Android may kill agents now; apply the boost."
        }

    /**
     * Parent pid from one /proc/<pid>/stat line, or null when unparsable.
     * The comm field in parentheses can itself contain spaces and parens,
     * so fields are read after the LAST ')': state, then ppid.
     */
    fun parsePpid(statLine: String): Int? {
        val close = statLine.lastIndexOf(')')
        if (close < 0) return null
        val fields = statLine.substring(close + 1).trim().split(Regex("\\s+"))
        // fields[0] is state, fields[1] is ppid.
        return fields.getOrNull(1)?.toIntOrNull()
    }

    /** Descendants of [rootPid] in a pid -> ppid map, root excluded.
     * Cycle-safe: a pid is counted once. */
    fun countDescendants(rootPid: Int, ppidByPid: Map<Int, Int>): Int {
        val childrenByParent = HashMap<Int, MutableList<Int>>()
        for ((pid, ppid) in ppidByPid) {
            childrenByParent.getOrPut(ppid) { mutableListOf() }.add(pid)
        }
        var count = 0
        val seen = HashSet<Int>().apply { add(rootPid) }
        val queue = ArrayDeque<Int>().apply { add(rootPid) }
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (child in childrenByParent[parent].orEmpty()) {
                if (seen.add(child)) {
                    count++
                    queue.add(child)
                }
            }
        }
        return count
    }

    /** Live descendant count of this app process. Processes that vanish
     * mid-scan are skipped; any failure answers zero rather than throwing
     * into a status refresh. */
    fun countOwnDescendants(): Int = try {
        val ppidByPid = HashMap<Int, Int>()
        File("/proc").listFiles()?.forEach { entry ->
            val pid = entry.name.toIntOrNull() ?: return@forEach
            try {
                val stat = File(entry, "stat").readText()
                parsePpid(stat)?.let { ppidByPid[pid] = it }
            } catch (_: Exception) { /* process exited mid-scan */ }
        }
        countDescendants(android.os.Process.myPid(), ppidByPid)
    } catch (_: Exception) { 0 }
}
