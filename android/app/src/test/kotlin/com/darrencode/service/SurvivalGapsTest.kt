package com.darrencode.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SurvivalGapsTest {

    // -- Samsung Never-sleeping deep link --

    @Test fun samsungDeepLinkTargetsNeverSleepingList() {
        assertEquals(
            "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY",
            SamsungNeverSleeping.ACTION,
        )
        assertEquals("com.samsung.android.lool", SamsungNeverSleeping.PACKAGE)
        assertEquals("activity_type", SamsungNeverSleeping.EXTRA_ACTIVITY_TYPE)
        assertEquals(2, SamsungNeverSleeping.ACTIVITY_TYPE_NEVER_SLEEPING)
    }

    @Test fun samsungLinkOnlyForSamsungManufacturer() {
        assertTrue(SamsungNeverSleeping.isSamsung("samsung"))
        assertTrue(SamsungNeverSleeping.isSamsung("Samsung"))
        assertFalse(SamsungNeverSleeping.isSamsung("Google"))
        assertFalse(SamsungNeverSleeping.isSamsung(null))
        assertFalse(SamsungNeverSleeping.isSamsung(""))
    }

    @Test fun samsungFallbackChainEndsAtAppSettings() {
        assertEquals(
            listOf(
                SamsungNeverSleeping.Step.SAMSUNG_LIST,
                SamsungNeverSleeping.Step.BATTERY_SETTINGS,
                SamsungNeverSleeping.Step.APP_SETTINGS,
            ),
            SamsungNeverSleeping.plan(),
        )
    }

    // -- Phantom budget --

    @Test fun phantomLevelsWarnBeforeTheLimitOnlyWhenBoostOff() {
        assertEquals(PhantomBudget.Level.OK, PhantomBudget.level(23, boostApplied = false))
        assertEquals(PhantomBudget.Level.WARN, PhantomBudget.level(24, boostApplied = false))
        assertEquals(PhantomBudget.Level.WARN, PhantomBudget.level(29, boostApplied = false))
        assertEquals(PhantomBudget.Level.CRITICAL, PhantomBudget.level(30, boostApplied = false))
        assertEquals(PhantomBudget.Level.CRITICAL, PhantomBudget.level(40, boostApplied = false))
        assertEquals(PhantomBudget.Level.OK, PhantomBudget.level(40, boostApplied = true))
        assertNull(PhantomBudget.warning(10, boostApplied = false))
        assertNull(PhantomBudget.warning(40, boostApplied = true))
        assertTrue(PhantomBudget.warning(24, boostApplied = false)!!.contains("24"))
        assertTrue(PhantomBudget.warning(31, boostApplied = false)!!.contains("kill"))
    }

    @Test fun parsePpidSurvivesSpacesAndParensInComm() {
        assertEquals(100, PhantomBudget.parsePpid("123 (node) S 100 123 123 0 -1"))
        assertEquals(100, PhantomBudget.parsePpid("123 (my (odd) proc) R 100 1 1 0"))
        assertNull(PhantomBudget.parsePpid("not a stat line"))
        assertNull(PhantomBudget.parsePpid("123 (node)"))
    }

    @Test fun countDescendantsWalksTheWholeTreeOnce() {
        // 1 -> 2,3 ; 2 -> 4,5 ; 5 -> 6 ; 99 is unrelated.
        val ppid = mapOf(2 to 1, 3 to 1, 4 to 2, 5 to 2, 6 to 5, 99 to 98)
        assertEquals(5, PhantomBudget.countDescendants(1, ppid))
        assertEquals(3, PhantomBudget.countDescendants(2, ppid))
        assertEquals(0, PhantomBudget.countDescendants(6, ppid))
        assertEquals(0, PhantomBudget.countDescendants(7, ppid))
    }

    // -- Wake lock scope --

    @Test fun wakeLockHeldWhileActiveAndThroughIdleGrace() {
        val idle = WakeLockScope.IDLE_RELEASE_MS
        assertTrue(WakeLockScope.shouldHold(activeWork = true, lastActiveAtMs = 0, nowMs = idle * 10))
        assertTrue(WakeLockScope.shouldHold(activeWork = false, lastActiveAtMs = 1_000, nowMs = 1_000 + idle - 1))
        assertFalse(WakeLockScope.shouldHold(activeWork = false, lastActiveAtMs = 1_000, nowMs = 1_000 + idle))
        assertFalse(WakeLockScope.shouldHold(activeWork = false, lastActiveAtMs = 0, nowMs = idle + 1))
    }

    @Test fun activeWorkMeansChildrenBeyondTheServer() {
        assertFalse(WakeLockScope.isActiveWork(descendantCount = 0, servingRecently = false))
        assertFalse(WakeLockScope.isActiveWork(descendantCount = 1, servingRecently = false))
        assertTrue(WakeLockScope.isActiveWork(descendantCount = 2, servingRecently = false))
        assertTrue(WakeLockScope.isActiveWork(descendantCount = 0, servingRecently = true))
    }

    // -- Boost-lost probe parser --

    @Test fun boostProbeReadsAppliedValues() {
        assertEquals(
            BoostProbe.Verdict.APPLIED,
            BoostProbe.parse("false\n", "2147483647\n"),
        )
        // Wireless ADB exit marker is stripped.
        assertEquals(
            BoostProbe.Verdict.APPLIED,
            BoostProbe.parse("false\n__DC_EXIT__0", "2147483647\n__DC_EXIT__0"),
        )
    }

    @Test fun boostProbeReadsResetValuesAsLost() {
        assertEquals(BoostProbe.Verdict.LOST, BoostProbe.parse("true", "2147483647"))
        assertEquals(BoostProbe.Verdict.LOST, BoostProbe.parse("null", "null"))
        assertEquals(BoostProbe.Verdict.LOST, BoostProbe.parse("false", "null"))
        assertEquals(BoostProbe.Verdict.LOST, BoostProbe.parse("false", "32"))
        assertEquals(BoostProbe.Verdict.LOST, BoostProbe.parse(null, "null"))
    }

    @Test fun boostProbeUnknownNeverClearsTheFlag() {
        assertEquals(BoostProbe.Verdict.UNKNOWN, BoostProbe.parse(null, null))
        assertEquals(BoostProbe.Verdict.UNKNOWN, BoostProbe.parse("", ""))
        assertEquals(BoostProbe.Verdict.UNKNOWN, BoostProbe.parse("garbage", "also garbage"))
        // Half an answer that still looks applied is not proof either way.
        assertEquals(BoostProbe.Verdict.UNKNOWN, BoostProbe.parse("false", null))
    }

    // -- SurvivalFlow: revive, boost lost, phantom warning --

    private fun state(
        boost: Boolean = false,
        battery: Boolean = false,
        paired: Boolean = false,
        phantom: Int = 0,
        boostLost: Boolean = false,
        serverDead: Boolean = false,
    ) = SurvivalFlow.State(
        boostApplied = boost,
        batteryExempt = battery,
        adbPaired = paired,
        adbConnected = false,
        pairingEndpointFound = false,
        shizukuStatus = ShizukuSurvival.Status.NOT_RUNNING,
        phantomCount = phantom,
        boostLost = boostLost,
        serverDead = serverDead,
    )

    @Test fun deadServerRevivesOnceBoostApplied() {
        val d = SurvivalFlow.decide(state(boost = true, battery = true, serverDead = true))
        assertEquals(SurvivalFlow.PrimaryAction.REVIVE_SERVER, d.primary)
        assertEquals("Revive server", d.primaryLabel)
        assertFalse(d.protected)
        // Revive outranks the battery step too.
        assertEquals(
            SurvivalFlow.PrimaryAction.REVIVE_SERVER,
            SurvivalFlow.decide(state(boost = true, serverDead = true)).primary,
        )
    }

    @Test fun deadServerBeforeBoostKeepsPairingPathPrimary() {
        assertEquals(
            SurvivalFlow.PrimaryAction.OPEN_DEVELOPER_OPTIONS,
            SurvivalFlow.decide(state(serverDead = true)).primary,
        )
        assertEquals(
            SurvivalFlow.PrimaryAction.CONNECT_APPLY_ADB,
            SurvivalFlow.decide(state(paired = true, serverDead = true)).primary,
        )
    }

    @Test fun boostLostReasonWithExistingReapplyPath() {
        val d = SurvivalFlow.decide(state(paired = true, boostLost = true))
        assertEquals(SurvivalFlow.PrimaryAction.CONNECT_APPLY_ADB, d.primary)
        assertEquals("Boost was reset (reboot/system sync). Tap once to re-apply.", d.reason)
        // A still-applied boost never shows the reset line.
        val ok = SurvivalFlow.decide(state(boost = true, battery = true, boostLost = true))
        assertTrue(ok.protected)
        assertFalse(ok.reason.contains("reset"))
    }

    @Test fun phantomWarningAppendsOnlyAtWarnOrCriticalWithBoostOff() {
        assertFalse(
            SurvivalFlow.decide(state(phantom = 23)).reason.contains("child processes"),
        )
        assertTrue(
            SurvivalFlow.decide(state(phantom = 24)).reason.contains("24 child processes"),
        )
        assertTrue(
            SurvivalFlow.decide(state(phantom = 30)).reason.contains("30 child processes"),
        )
        assertFalse(
            SurvivalFlow.decide(state(boost = true, battery = true, phantom = 40))
                .reason.contains("child processes"),
        )
    }
}
