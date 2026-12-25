package com.darrencode.service

/**
 * Samsung's official deep link into Device care's app lists (Samsung
 * Developer, Application Management). activity_type 2 is the "Never
 * sleeping apps" list (0 sleeping, 1 deep sleeping): apps on it are exempt
 * from Samsung's automatic sleeping/deep-sleeping control, which no
 * platform API can grant. Pure constants and plan, unit-tested; the
 * activity builds the intents.
 */
object SamsungNeverSleeping {
    const val ACTION = "com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY"
    const val PACKAGE = "com.samsung.android.lool"
    const val EXTRA_ACTIVITY_TYPE = "activity_type"
    const val ACTIVITY_TYPE_NEVER_SLEEPING = 2

    /** One step of the fallback chain, in order. Every landing that is not
     * the Samsung list itself is announced, never silent. */
    enum class Step { SAMSUNG_LIST, BATTERY_SETTINGS, APP_SETTINGS }

    fun isSamsung(manufacturer: String?): Boolean =
        manufacturer?.trim()?.equals("samsung", ignoreCase = true) == true

    fun plan(): List<Step> =
        listOf(Step.SAMSUNG_LIST, Step.BATTERY_SETTINGS, Step.APP_SETTINGS)
}
