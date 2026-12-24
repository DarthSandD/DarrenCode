package com.darrencode.service

/**
 * Helpers for the wireless-debugging pairing code Darren types or pastes
 * into DarrenCode himself. There is deliberately no accessibility service
 * reading the Settings dialog: Play Protect hard-blocks sideloaded apps
 * that declare one, with no Install anyway, so the app would not install.
 *
 * The code is a credential for as long as the dialog is open: it is held in
 * memory only, never written to preferences, never logged, and [redact]
 * exists so no caller can accidentally print it.
 */
object PairingCodeParser {

    data class PairingInfo(val code: String, val host: String?, val port: Int?)

    // Wording Android Settings uses for the pairing dialog. AOSP: "Pair with
    // device" / "Wi-Fi pairing code"; Samsung One UI: "Pair device with
    // pairing code". A bare 6-digit number elsewhere in Settings (a PIN pad,
    // a build number) must never be taken for a pairing code, so a dialog
    // marker is required before any digits are read.
    private val markers = listOf(
        "pair with device",
        "pair device with pairing code",
        "wi-fi pairing code",
        "wifi pairing code",
        "pairing code",
    )

    private val codePattern = Regex("""(?<!\d)(\d{6})(?!\d)""")
    private val endpointPattern =
        Regex("""(?<!\d)(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,6})(?!\d)""")

    /**
     * Parse the visible texts of one Settings window. Returns null unless a
     * pairing-dialog marker and a standalone 6-digit code are both present.
     * The IP address and port Settings prints under the code are returned
     * when present; mDNS discovery is the fallback when they are not.
     */
    fun parse(texts: List<String>): PairingInfo? {
        val joined = texts.joinToString("\n")
        val lower = joined.lowercase()
        if (markers.none { it in lower }) return null
        // The code is the 6-digit run that is not part of the IP:port line:
        // strip endpoints first so a port can never be read as half a code.
        val withoutEndpoints = endpointPattern.replace(joined, " ")
        val code = codePattern.find(withoutEndpoints)?.groupValues?.get(1) ?: return null
        val endpoint = endpointPattern.find(joined)
        val host = endpoint?.groupValues?.get(1)?.takeIf { validIpv4(it) }
        val port = endpoint?.groupValues?.get(2)?.toIntOrNull()?.takeIf { it in 1..65535 }
        return PairingInfo(code, host, if (host != null) port else null)
    }

    private fun validIpv4(host: String): Boolean =
        host.split(".").let { parts ->
            parts.size == 4 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 }
        }

    /**
     * Extract a standalone 6-digit code from text Darren pasted. Endpoints
     * are stripped first so a port is never read as a code.
     */
    fun extractCode(text: String): String? =
        codePattern.find(endpointPattern.replace(text, " "))?.groupValues?.get(1)

    /** For logs and results: the code never appears, only that one was read. */
    fun redact(info: PairingInfo?): String =
        if (info == null) "no pairing code read"
        else "pairing code read (6 digits, hidden)" +
            (info.host?.let { ", endpoint $it:${info.port}" } ?: ", endpoint from mDNS")
}
