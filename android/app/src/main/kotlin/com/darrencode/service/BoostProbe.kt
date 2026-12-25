package com.darrencode.service

/**
 * Reads back whether the phantom boost is still in force. The boost writes
 * a global setting and a device_config value; both can be reset by a reboot
 * or a Play services sync, so a saved "boost applied" flag can quietly stop
 * being true. The survival screen probes through whichever shell channel it
 * already has (wireless ADB or Shizuku) and this pure parser turns the two
 * answers into a verdict. Unknown never clears the flag: only a probe that
 * actually read a reset value does.
 */
object BoostProbe {

    enum class Verdict { APPLIED, LOST, UNKNOWN }

    const val MONITOR_COMMAND =
        "settings get global settings_enable_monitor_phantom_procs"
    const val MAX_COMMAND =
        "/system/bin/device_config get activity_manager max_phantom_processes"

    /** The boost raises the limit far past the stock ~32; anything clearly
     * above stock counts as still raised, so a hand-set value is honoured. */
    private const val RAISED_ABOVE = 32L

    /**
     * [monitorOutput] is `settings get ...` output ("false" once the boost
     * ran, "true" or "null" at stock defaults) and [maxOutput] is the
     * device_config value (a large number once raised, "null" at default).
     * Either may carry the wireless-ADB exit marker or be null when the
     * channel could not answer.
     */
    fun parse(monitorOutput: String?, maxOutput: String?): Verdict {
        val monitor = clean(monitorOutput)?.lowercase()
        val max = clean(maxOutput)?.toLongOrNull()
        val monitorOff = monitor == "false"
        val monitorOn = monitor == "true" || monitor == "null"
        val maxRaised = max != null && max > RAISED_ABOVE
        val maxStock = clean(maxOutput)?.lowercase() == "null" ||
            (max != null && max <= RAISED_ABOVE)
        return when {
            monitorOff && maxRaised -> Verdict.APPLIED
            // One half read back reset is enough: re-applying is one tap
            // and idempotent, while trusting a half-boost risks SIGKILLs.
            monitorOn || maxStock -> Verdict.LOST
            else -> Verdict.UNKNOWN
        }
    }

    /** First non-blank line, without the wireless-ADB exit marker. */
    private fun clean(output: String?): String? = output
        ?.substringBefore("__DC_EXIT__")
        ?.lineSequence()
        ?.map { it.trim() }
        ?.firstOrNull { it.isNotEmpty() }
}
