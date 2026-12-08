package com.vscodroid.service

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * That the permission the restart path depends on can actually be granted.
 *
 * Both recovery alarms fall back to inexact without SCHEDULE_EXACT_ALARM, and
 * an inexact alarm is not one of the cases in which Android 12+ lets a
 * background receiver start the service, so the fallback recovers nothing. From
 * Android 14 the permission is denied at install for an app that targets 13 or
 * higher and is not a calendar or alarm clock app, which is the state a fresh
 * install is in.
 *
 * The scheduler and the config here were both written as though the permission
 * were held: exactness is described as load-bearing and the fallback as the
 * exceptional path. It is not, so the card the user sees while the server runs
 * has to carry the request. These cases read the source because the property is
 * a call inside a Service that a plain JVM cannot build.
 */
class ExactAlarmNotificationTest {

    private val service = SourceScan.withoutComments(
        SourceScan.read("src/main/kotlin/com/vscodroid/service/NodeService.kt"),
    )
    private val keepAlive = SourceScan.withoutComments(
        SourceScan.read("src/main/kotlin/com/vscodroid/service/ServerKeepAlive.kt"),
    )

    @Test
    fun `the server card offers the exact alarm request while the permission is missing`() {
        val notification = SourceScan.body(service, "private fun createNotification(")
        assertTrue(
            notification.contains("ServerKeepAlive.canScheduleExactAlarms(this)"),
            "the card no longer asks whether exact alarms are allowed, so a user who cannot " +
                "grant it is never told and the swipe recovery silently does nothing",
        )
        assertTrue(
            notification.contains("ServerKeepAlive.exactAlarmRequestIntent(this)"),
            "the card asks the question but carries no action to answer it",
        )
        assertTrue(
            notification.contains("R.string.action_allow_exact_alarms"),
            "the action has no label to show",
        )
    }

    /**
     * Only while a server runs, for the same reason the battery action beside it
     * is: the stopped card says the server is gone, and an action that promises a
     * protection for nothing is a card lying about its own state.
     */
    @Test
    fun `the exact alarm action is offered only on the running card`() {
        val notification = SourceScan.body(service, "private fun createNotification(")
        val at = notification.indexOf("canScheduleExactAlarms")
        assertTrue(at > 0, "the exact alarm check moved or was removed")
        val guard = notification.substring(notification.lastIndexOf("if (", at) until at)
        assertTrue(
            guard.contains("serverRunning"),
            "the exact alarm action is offered on a card that is not the running one: $guard",
        )
    }

    /**
     * Distinct request codes, or the two PendingIntents are the same object to
     * the system and one action silently replaces the other.
     */
    @Test
    fun `the two card actions do not share a request code`() {
        val battery = Regex("""REQUEST_CODE_BATTERY_EXEMPTION = (\d+)""").find(service)
            ?: error("REQUEST_CODE_BATTERY_EXEMPTION is no longer a literal, so its value cannot be compared")
        val exact = Regex("""REQUEST_CODE_EXACT_ALARM = (\d+)""").find(service)
            ?: error("REQUEST_CODE_EXACT_ALARM is missing, so the exact alarm action has no request code")
        assertTrue(
            battery.groupValues[1] != exact.groupValues[1],
            "both card actions use request code ${battery.groupValues[1]}; the second PendingIntent " +
                "replaces the first and one action disappears from the card",
        )
    }

    @Test
    fun `the request is aimed at this package and asks for the exact alarm grant`() {
        val intent = SourceScan.body(keepAlive, "fun exactAlarmRequestIntent(")
        assertTrue(
            intent.contains("Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM"),
            "the action no longer opens the exact alarm screen",
        )
        assertTrue(
            intent.contains("""package:${'$'}{context.packageName}"""),
            "the intent names no package, so the settings screen cannot show this app's toggle",
        )
    }

    /**
     * The action and the permission both arrived with Android 12, and the
     * module's minSdk is 29. Lint's InlinedApi fails the build on an unguarded
     * reference, which is the right call here: the constant is copied into the
     * class file, so below 31 it would reach a device with no handler for it.
     */
    @Test
    fun `the request is gated on the version that has the action`() {
        val intent = SourceScan.body(keepAlive, "fun exactAlarmRequestIntent(")
        assertTrue(
            intent.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.S") &&
                intent.contains("return null"),
            "exactAlarmRequestIntent no longer returns null below API 31, so lint's InlinedApi " +
                "fails the build on a constant that is inlined into the class file",
        )
    }

    /**
     * The manifest permission and the runtime check are two halves of one thing.
     * Asking for the grant here without declaring it there opens a screen with
     * nothing to grant.
     */
    @Test
    fun `the manifest declares SCHEDULE_EXACT_ALARM`() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            manifest.contains("""android:name="android.permission.SCHEDULE_EXACT_ALARM""""),
            "the app offers to request a permission its manifest does not declare",
        )
    }

    /**
     * The battery action has to open something. A ROM without the request
     * dialog answers nothing for it, and the card would still show the action:
     * the PendingIntent is built either way, and the tap would do nothing.
     */
    @Test
    fun `the battery action falls back to the settings list`() {
        val battery = SourceScan.withoutComments(
            SourceScan.read("src/main/kotlin/com/vscodroid/service/BatteryExemption.kt"),
        )
        val offer = SourceScan.body(battery, "fun offerIntent(")
        assertTrue(
            offer.contains("isHandled(context, request)") && offer.contains("settingsIntent(context)"),
            "offerIntent no longer checks that the request resolves, so a ROM without the " +
                "dialog shows a card action whose tap does nothing",
        )
        val handled = SourceScan.body(battery, "private fun isHandled(")
        assertTrue(
            handled.contains("resolveActivity"),
            "isHandled no longer asks the PackageManager, so it answers something else than " +
                "whether a settings screen exists",
        )
        val notification = SourceScan.body(service, "private fun createNotification(")
        assertTrue(
            notification.contains("BatteryExemption.offerIntent(this)"),
            "the card builds its battery intent directly again, skipping the resolution check",
        )
        assertEquals(
            0,
            Regex("""BatteryExemption\.requestIntent\(""").findAll(notification).count(),
            "the card must go through offerIntent so the fallback is the one place that decides",
        )
    }
}
