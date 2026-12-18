package com.darrencode.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShizukuSurvivalTest {
    @Test fun commandsCoverPhantomAndBattery() {
        val c = ShizukuSurvival.commands("com.darrencode.debug")
        assertTrue(c.any { it.contains("settings_enable_monitor_phantom_procs false") })
        assertTrue(c.any { it.contains("max_phantom_processes") })
        assertTrue(c.any { it.contains("deviceidle whitelist +com.darrencode.debug") })
        assertTrue(c.all { !it.contains(";") && !it.contains("&&") })
    }
    @Test fun statusLabelsAreHuman() {
        assertTrue(ShizukuSurvival.statusLabel(ShizukuSurvival.Status.NOT_RUNNING).contains("not running"))
        assertTrue(ShizukuSurvival.statusLabel(ShizukuSurvival.Status.NO_PERMISSION).contains("permission needed"))
        assertEquals("ready", ShizukuSurvival.statusLabel(ShizukuSurvival.Status.READY))
    }
    @Test fun pairingStateTransitions() {
        assertEquals(ShizukuSurvival.PairingState.SHIZUKU_NOT_INSTALLED,
            ShizukuSurvival.pairingState(false, ShizukuSurvival.Status.NOT_RUNNING, false))
        assertEquals(ShizukuSurvival.PairingState.NOT_PAIRED,
            ShizukuSurvival.pairingState(true, ShizukuSurvival.Status.NOT_RUNNING, false))
        assertEquals(ShizukuSurvival.PairingState.PAIRING_NEEDED,
            ShizukuSurvival.pairingState(true, ShizukuSurvival.Status.NOT_RUNNING, true))
        assertEquals(ShizukuSurvival.PairingState.PAIRED_PERMISSION_NEEDED,
            ShizukuSurvival.pairingState(true, ShizukuSurvival.Status.NO_PERMISSION, true))
        assertEquals(ShizukuSurvival.PairingState.PAIRED_READY,
            ShizukuSurvival.pairingState(true, ShizukuSurvival.Status.READY, false))
        assertTrue(ShizukuSurvival.pairingLabel(ShizukuSurvival.PairingState.PAIRED_READY).contains("Paired"))
        assertTrue(ShizukuSurvival.pairingLabel(ShizukuSurvival.PairingState.NOT_PAIRED).contains("Not paired"))
    }
    @Test fun detectionClassifyEveryState() {
        // binder dead is not running, never Ready
        assertEquals(ShizukuSurvival.Status.NOT_RUNNING, ShizukuSurvival.classify(true, false, false, null))
        assertEquals(ShizukuSurvival.Status.NOT_RUNNING, ShizukuSurvival.classify(true, false, true, null))
        // binder alive without permission is not "not running"
        assertEquals(ShizukuSurvival.Status.NO_PERMISSION, ShizukuSurvival.classify(true, true, false, null))
        assertEquals(ShizukuSurvival.Status.READY, ShizukuSurvival.classify(true, true, true, null))
        // exact error surfaces instead of a false not-running
        assertEquals(ShizukuSurvival.Status.DETECTION_FAILED, ShizukuSurvival.classify(true, false, false, "IllegalStateException: binder died"))
        assertEquals(ShizukuSurvival.Status.DETECTION_FAILED, ShizukuSurvival.classify(false, false, false, "x"))
    }
    @Test fun staleStateRecoverySequence() {
        // ready -> binder dies -> not running -> paired again -> permission -> ready
        val seq = listOf(
            ShizukuSurvival.classify(true, true, true, null),
            ShizukuSurvival.classify(true, false, true, null),
            ShizukuSurvival.classify(true, true, false, null),
            ShizukuSurvival.classify(true, true, true, null),
        )
        assertEquals(listOf(ShizukuSurvival.Status.READY, ShizukuSurvival.Status.NOT_RUNNING,
            ShizukuSurvival.Status.NO_PERMISSION, ShizukuSurvival.Status.READY), seq)
    }
    @Test fun wirelessAdbStateTransitions() {
        assertEquals(WirelessAdb.AdbState.NOT_PAIRED, WirelessAdb.adbState(false, false, false))
        assertEquals(WirelessAdb.AdbState.PAIRED, WirelessAdb.adbState(true, false, false))
        assertEquals(WirelessAdb.AdbState.CONNECTED, WirelessAdb.adbState(true, true, false))
        assertEquals(WirelessAdb.AdbState.FAILED, WirelessAdb.adbState(false, false, true))
        assertTrue(WirelessAdb.adbLabel(WirelessAdb.AdbState.CONNECTED).contains("connected"))
    }
    @Test fun developerOptionsIntentFallbackOrder() {
        assertEquals(listOf("android.settings.APPLICATION_DEVELOPMENT_SETTINGS", "android.settings.SETTINGS"),
            ShizukuSurvival.developerOptionsActions())
    }
    @Test fun adbFallbackPrefixesEveryCommand() {
        val lines = ShizukuSurvival.adbFallback("com.darrencode").lines()
        assertEquals(ShizukuSurvival.commands("com.darrencode").size, lines.size)
        assertTrue(lines.all { it.startsWith("adb shell ") })
    }

    @Test fun developerOptionsPlanWhenNotEnabled() {
        // Not enabled: About phone (Build number) is the only honest landing.
        assertEquals(listOf(ShizukuSurvival.DeveloperOptionsStep.ABOUT_PHONE),
            ShizukuSurvival.developerOptionsPlan(false))
    }
    @Test fun developerOptionsPlanFallbackOrder() {
        assertEquals(listOf(
            ShizukuSurvival.DeveloperOptionsStep.DEVELOPMENT_SETTINGS,
            ShizukuSurvival.DeveloperOptionsStep.DEVELOPMENT_COMPONENT,
            ShizukuSurvival.DeveloperOptionsStep.SETTINGS_HOME,
        ), ShizukuSurvival.developerOptionsPlan(true))
    }
}
