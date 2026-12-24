package com.darrencode.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SurvivalFlowTest {
    private fun state(
        boost: Boolean = false,
        battery: Boolean = false,
        paired: Boolean = false,
        connected: Boolean = false,
        endpoint: Boolean = false,
        shizuku: ShizukuSurvival.Status = ShizukuSurvival.Status.NOT_RUNNING,
    ) = SurvivalFlow.State(boost, battery, paired, connected, endpoint, shizuku)

    @Test fun protectedOnlyWhenBoostAndBattery() {
        val d = SurvivalFlow.decide(state(boost = true, battery = true))
        assertTrue(d.protected)
        assertEquals(SurvivalFlow.PrimaryAction.DONE, d.primary)
    }

    @Test fun boostWithoutBatteryAsksBatteryOnly() {
        val d = SurvivalFlow.decide(state(boost = true))
        assertFalse(d.protected)
        assertEquals(SurvivalFlow.PrimaryAction.REQUEST_BATTERY, d.primary)
    }

    @Test fun pairedAdbConnectsAndAppliesInOneTap() {
        assertEquals(SurvivalFlow.PrimaryAction.CONNECT_APPLY_ADB,
            SurvivalFlow.decide(state(paired = true)).primary)
        assertEquals(SurvivalFlow.PrimaryAction.CONNECT_APPLY_ADB,
            SurvivalFlow.decide(state(connected = true)).primary)
    }

    @Test fun shizukuReadyAppliesDirectly() {
        assertEquals(SurvivalFlow.PrimaryAction.APPLY_SHIZUKU,
            SurvivalFlow.decide(state(shizuku = ShizukuSurvival.Status.READY)).primary)
    }

    @Test fun shizukuWithoutPermissionRequestsIt() {
        assertEquals(SurvivalFlow.PrimaryAction.REQUEST_SHIZUKU_PERMISSION,
            SurvivalFlow.decide(state(shizuku = ShizukuSurvival.Status.NO_PERMISSION)).primary)
    }

    @Test fun pairingPopupFoundAsksForCode() {
        assertEquals(SurvivalFlow.PrimaryAction.ENTER_PAIRING_CODE,
            SurvivalFlow.decide(state(endpoint = true)).primary)
    }

    @Test fun freshPhoneOpensDeveloperOptions() {
        val d = SurvivalFlow.decide(state())
        assertFalse(d.protected)
        assertEquals(SurvivalFlow.PrimaryAction.OPEN_DEVELOPER_OPTIONS, d.primary)
        assertTrue(d.reason.contains("Wireless debugging"))
    }

    @Test fun detectionFailureFallsBackToPairingPath() {
        assertEquals(SurvivalFlow.PrimaryAction.OPEN_DEVELOPER_OPTIONS,
            SurvivalFlow.decide(state(shizuku = ShizukuSurvival.Status.DETECTION_FAILED)).primary)
        assertEquals(SurvivalFlow.PrimaryAction.ENTER_PAIRING_CODE,
            SurvivalFlow.decide(state(endpoint = true,
                shizuku = ShizukuSurvival.Status.DETECTION_FAILED)).primary)
    }

    @Test fun everyDecisionHasOneLabelledPrimary() {
        val states = listOf(
            state(), state(endpoint = true), state(paired = true),
            state(shizuku = ShizukuSurvival.Status.READY),
            state(shizuku = ShizukuSurvival.Status.NO_PERMISSION),
            state(boost = true), state(boost = true, battery = true),
        )
        for (s in states) {
            val d = SurvivalFlow.decide(s)
            assertTrue(d.primaryLabel.isNotBlank())
            assertTrue(d.reason.isNotBlank())
        }
    }
}
