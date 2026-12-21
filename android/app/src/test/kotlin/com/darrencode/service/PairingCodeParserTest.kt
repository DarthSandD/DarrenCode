package com.darrencode.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PairingCodeParserTest {
    @Test fun aospPairingDialog() {
        val info = PairingCodeParser.parse(listOf(
            "Pair with device",
            "Wi-Fi pairing code",
            "123456",
            "192.168.1.20:37123",
        ))
        assertEquals("123456", info?.code)
        assertEquals("192.168.1.20", info?.host)
        assertEquals(37123, info?.port)
    }

    @Test fun samsungOneUiPairingDialog() {
        val info = PairingCodeParser.parse(listOf(
            "Wireless debugging",
            "Pair device with pairing code",
            "654321",
            "IP address & Port",
            "10.0.0.5:41555",
        ))
        assertEquals("654321", info?.code)
        assertEquals("10.0.0.5", info?.host)
        assertEquals(41555, info?.port)
    }

    @Test fun codeWithoutEndpointFallsBackToMdns() {
        val info = PairingCodeParser.parse(listOf("Pairing code", "042069"))
        assertEquals("042069", info?.code)
        assertNull(info?.host)
        assertNull(info?.port)
    }

    @Test fun noMarkerNoCode() {
        // A PIN pad or build number elsewhere in Settings is not a pairing code.
        assertNull(PairingCodeParser.parse(listOf("Enter PIN", "123456")))
        assertNull(PairingCodeParser.parse(listOf("Build number", "AP3A.240905.015")))
        assertNull(PairingCodeParser.parse(emptyList()))
    }

    @Test fun markerWithoutCodeIsNull() {
        assertNull(PairingCodeParser.parse(listOf("Pair device with pairing code", "Waiting…")))
    }

    @Test fun portIsNeverReadAsCode() {
        val info = PairingCodeParser.parse(listOf(
            "Pair with device", "192.168.1.20:371234",
        ))
        assertNull(info)
    }

    @Test fun invalidEndpointIsDroppedNotTrusted() {
        val info = PairingCodeParser.parse(listOf(
            "Pairing code", "123456", "999.168.1.20:37123",
        ))
        assertEquals("123456", info?.code)
        assertNull(info?.host)
        assertNull(info?.port)
    }

    @Test fun extractCodeFromPastedText() {
        assertEquals("123456", PairingCodeParser.extractCode("123456"))
        assertEquals("123456", PairingCodeParser.extractCode("code: 123456 "))
        assertNull(PairingCodeParser.extractCode("192.168.1.20:371234"))
        assertNull(PairingCodeParser.extractCode("no code here"))
        assertNull(PairingCodeParser.extractCode("12345"))
    }

    @Test fun redactNeverContainsTheCode() {
        val info = PairingCodeParser.parse(listOf(
            "Pair with device", "123456", "192.168.1.20:37123",
        ))
        val line = PairingCodeParser.redact(info)
        assertFalse(line.contains("123456"))
        assertTrue(line.contains("hidden"))
        assertEquals("no pairing code read", PairingCodeParser.redact(null))
    }
}
