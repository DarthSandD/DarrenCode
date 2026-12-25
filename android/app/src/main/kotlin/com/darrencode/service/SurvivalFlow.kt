package com.darrencode.service

/**
 * Minimal Background Survival flow: one status line, one primary button.
 *
 * Pure state -> next-step mapping, unit-tested. The screen never shows a
 * wizard; it reads live state and the primary button does the next correct
 * step. Pairing is the only step Android forces the user to type (the
 * 6-digit code), so it stays as one compact row in the same card.
 */
object SurvivalFlow {

    enum class PrimaryAction {
        /** Everything applied: button disabled, nothing to do. */
        DONE,
        /** Boost applied, only unrestricted battery is missing. */
        REQUEST_BATTERY,
        /** Paired (or connected) over wireless ADB: connect and apply. */
        CONNECT_APPLY_ADB,
        /** Pairing service found on this phone: focus the code field. */
        ENTER_PAIRING_CODE,
        /** Shizuku ready: apply the boost through it. */
        APPLY_SHIZUKU,
        /** Shizuku running, permission not granted yet. */
        REQUEST_SHIZUKU_PERMISSION,
        /** Nothing paired yet: open Developer Options to start pairing. */
        OPEN_DEVELOPER_OPTIONS,
        /** Boost done but the server that should be serving is dead. */
        REVIVE_SERVER,
    }

    data class State(
        val boostApplied: Boolean,
        val batteryExempt: Boolean,
        val adbPaired: Boolean,
        val adbConnected: Boolean,
        val pairingEndpointFound: Boolean,
        val shizukuStatus: ShizukuSurvival.Status,
        /** Own descendant processes, for the phantom budget warning. */
        val phantomCount: Int = 0,
        /** A probe read the boost values back reset (reboot/system sync). */
        val boostLost: Boolean = false,
        /** A server should be serving but the service behind it is gone. */
        val serverDead: Boolean = false,
    )

    data class Decision(
        val protected: Boolean,
        val reason: String,
        val primary: PrimaryAction,
        val primaryLabel: String,
    )

    fun decide(state: State): Decision {
        // A dead server outranks everything once the boost is in: reviving
        // is the one tap that matters, battery included. Before the boost,
        // the pairing path stays primary and the restart chains own revival.
        if (state.serverDead && state.boostApplied) {
            return Decision(
                protected = false,
                reason = "The server should be running but is not. Tap to bring it back.",
                primary = PrimaryAction.REVIVE_SERVER,
                primaryLabel = "Revive server",
            )
        }
        val base = decideNextStep(state)
        val reason = when {
            state.boostLost && !state.boostApplied ->
                "Boost was reset (reboot/system sync). Tap once to re-apply."
            else -> base.reason
        }
        val warning = PhantomBudget.warning(state.phantomCount, state.boostApplied)
        return base.copy(
            reason = if (warning == null) reason else "$reason $warning",
        )
    }

    private fun decideNextStep(state: State): Decision = when {
        state.boostApplied && state.batteryExempt -> Decision(
            protected = true,
            reason = "Boost applied and battery unrestricted. Agents keep running in the background.",
            primary = PrimaryAction.DONE,
            primaryLabel = "Protected",
        )
        state.boostApplied -> Decision(
            protected = false,
            reason = "Boost applied. One thing left: allow unrestricted battery.",
            primary = PrimaryAction.REQUEST_BATTERY,
            primaryLabel = "Allow unrestricted battery",
        )
        state.adbConnected || state.adbPaired -> Decision(
            protected = false,
            reason = "Paired with this phone. Tap once to connect and apply the boost.",
            primary = PrimaryAction.CONNECT_APPLY_ADB,
            primaryLabel = "Connect and protect",
        )
        state.shizukuStatus == ShizukuSurvival.Status.READY -> Decision(
            protected = false,
            reason = "Shizuku is ready. Tap once to apply the boost.",
            primary = PrimaryAction.APPLY_SHIZUKU,
            primaryLabel = "Protect now",
        )
        state.shizukuStatus == ShizukuSurvival.Status.NO_PERMISSION -> Decision(
            protected = false,
            reason = "Shizuku is running. Grant it permission, then protect.",
            primary = PrimaryAction.REQUEST_SHIZUKU_PERMISSION,
            primaryLabel = "Grant Shizuku permission",
        )
        state.pairingEndpointFound -> Decision(
            protected = false,
            reason = "Pairing popup found on this phone. Type its 6-digit code below.",
            primary = PrimaryAction.ENTER_PAIRING_CODE,
            primaryLabel = "Pair and protect",
        )
        else -> Decision(
            protected = false,
            reason = "Not paired yet. Open Developer Options, turn on Wireless debugging, " +
                "tap Pair device with pairing code, then come back here.",
            primary = PrimaryAction.OPEN_DEVELOPER_OPTIONS,
            primaryLabel = "Open Developer Options",
        )
    }
}
