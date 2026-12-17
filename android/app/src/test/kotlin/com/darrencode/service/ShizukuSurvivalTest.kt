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
    @Test fun developerOptionsIntentFallbackOrder() {
        assertEquals(listOf("android.settings.APPLICATION_DEVELOPMENT_SETTINGS", "android.settings.SETTINGS"),
            ShizukuSurvival.developerOptionsActions())
    }
    @Test fun adbFallbackPrefixesEveryCommand() {
        val lines = ShizukuSurvival.adbFallback("com.darrencode").lines()
        assertEquals(ShizukuSurvival.commands("com.darrencode").size, lines.size)
        assertTrue(lines.all { it.startsWith("adb shell ") })
    }
}
