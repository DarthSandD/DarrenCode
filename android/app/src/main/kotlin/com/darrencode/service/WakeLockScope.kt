package com.darrencode.service

/**
 * When the partial wake lock should be held, as a pure decision.
 *
 * Holding it for all serving time keeps an idle editor awake all night;
 * never holding it lets Doze freeze agent children screen-off. The scope:
 * hold while work is active (child processes beyond the server itself, or
 * a server that only just came up), and for [IDLE_RELEASE_MS] after the
 * last active moment, so a burst of short tasks does not flap the lock.
 * A long agent run keeps spawning/holding children, so it stays active
 * and the lock is never dropped under it.
 */
object WakeLockScope {
    const val IDLE_RELEASE_MS = 15 * 60 * 1000L

    /**
     * Active work means more descendants than the server alone: the Node
     * server is one child, so anything past that is a terminal, agent or
     * MCP process doing work. [servingRecently] covers startup, before
     * children exist.
     */
    fun isActiveWork(descendantCount: Int, servingRecently: Boolean): Boolean =
        descendantCount > 1 || servingRecently

    fun shouldHold(
        activeWork: Boolean,
        lastActiveAtMs: Long,
        nowMs: Long,
        idleReleaseMs: Long = IDLE_RELEASE_MS,
    ): Boolean = activeWork || nowMs - lastActiveAtMs < idleReleaseMs
}
