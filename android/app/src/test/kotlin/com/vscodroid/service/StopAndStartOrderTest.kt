package com.vscodroid.service

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * That the stop and a start arriving during it cannot both own the server.
 *
 * `NodeServiceStopTest` covers the outcome through a mocked service: the start
 * waits for the stop to end, and `stopEnded` launches it. This covers the two
 * places that outcome depends on, because a Service cannot be built in a plain
 * JVM and both are inside one.
 *
 * The defect these exist for ran on Build #103 and #112: the SERVE branch set
 * `isServiceRunning = true` and declined to launch while a stop was in flight,
 * `stopEnded` then read that flag as "a server is running", and the run the user
 * had asked for became a card taken down with nothing behind it.
 */
class StopAndStartOrderTest {

    private val service = SourceScan.withoutComments(
        SourceScan.read("src/main/kotlin/com/vscodroid/service/NodeService.kt"),
    )

    @Test
    fun `a start during a stop hands the run to the stop rather than claiming one`() {
        val serve = SourceScan.body(service, "StartCommand.SERVE -> {")
        assertTrue(
            serve.contains("if (stopInFlight) {") && serve.contains("isServiceRunning = false"),
            "a start that arrives while a stop is ending the server no longer clears " +
                "isServiceRunning, so stopEnded reads a live server that is not there and " +
                "takes the card down instead of launching the run",
        )
        assertTrue(
            serve.contains("launchServer()"),
            "the SERVE branch no longer launches anything, even when no stop is in flight",
        )
    }

    /**
     * The guard belongs where the invariant is, not in each caller. The file's
     * own contract listed the callers that were expected to know, and one of
     * them did not.
     */
    @Test
    fun `launchServer refuses to run while a stop is in flight`() {
        val launch = SourceScan.body(service, "private fun launchServer()")
        assertFalse(
            launch.isEmpty(),
            "launchServer is gone, so this case is measuring nothing",
        )
        assertTrue(
            launch.trimStart().startsWith("if (stopInFlight) return"),
            "launchServer starts a server during a stop again, which spawns one that " +
                "binds nothing and then gets taken down when the stop ends",
        )
    }

    /**
     * `stopEnded` is the other half: with no server, it is what starts the run
     * that arrived during the stop.
     */
    @Test
    fun `stopEnded launches the waiting start when no server is left`() {
        val ended = SourceScan.body(service, "private fun stopEnded()")
        assertTrue(
            ended.contains("launchServer()"),
            "a start that arrived during the stop is never launched",
        )
        assertTrue(
            ended.contains("if (isServiceRunning)"),
            "stopEnded no longer tells a live server from a stopped one, so it either " +
                "takes down a running card or launches over a server that is up",
        )
    }
}
