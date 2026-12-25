# Survival on Android 16+ (general OEM)

DarrenCode agents depend on child processes (Node, terminals, MCP servers).
Android's phantom-process monitor (system-wide limit ~32) and OEM battery
killers can kill them. No app without root/system privilege is invisible to
Android kill. This is the layered stack, strongest first:

1. **Shizuku (optional, independent)**: start Shizuku yourself (wireless
   debugging), open DarrenCode Survival screen, grant permission, Apply.
   Runs: disable phantom monitor, raise max_phantom_processes, deviceidle
   whitelist, appops background allow. Re-apply after reboot if reset.
2. **Developer Options**: enable "Disable child process restrictions".
3. **ADB fallback**: commands shown on the Survival screen.
4. **Built in**: specialUse foreground service, partial wake lock while
   serving (released on Stop, battery cost), battery exemption request,
   exact-alarm restart, heartbeat, boot/update receivers, survivor adoption.
5. **OEM**: battery Unrestricted; Samsung Never sleeping apps; Xiaomi
   Autostart + No restrictions; Oppo/Vivo background activity + autostart;
   Pixel Unrestricted. Lock DarrenCode in Recents.

![Survival architecture](diagrams/survival-architecture.svg)


## Shizuku pairing setup

Settings, search "Background survival". The top card shows pairing state in
plain words and the last time Shizuku was paired and ready. Tap **Set up
Shizuku pairing** to open Developer Options directly, turn on Wireless
debugging, tap its name, then **Pair device with pairing code** and keep the
6-digit popup open. In the Shizuku app tap **Pairing** under Start via
Wireless debugging, pull down the notification shade over the popup, enter the
code in the Shizuku notification, then tap **Start** in Shizuku. Return to
DarrenCode: the screen polls the Shizuku binder every two seconds and flips to
**Paired and ready** by itself. Pairing is between the Shizuku app and Android;
DarrenCode cannot enable Developer Options or Wireless debugging, read the
pairing code, or type it for you.


## Primary path (no Shizuku required)

1. Developer Options: turn on **Disable child process restrictions** and
   confirm on the Background survival screen. Android does not expose this
   toggle to apps, so the screen records your confirmation honestly as
   on/off/unknown.
2. Built-in Wireless ADB: DarrenCode pairs with this phone's Wireless
   debugging itself (6-digit code, pairing service found by mDNS, RSA key in
   app-private storage), connects, and applies the phantom/battery/appops
   boost only after you tap Connect and apply. Pairing persists; reconnect
   after reboot needs Wireless debugging turned on again.
3. Foreground service, wake lock, unrestricted battery, OEM steps as above.

Shizuku is an optional boost only, never a blocker. Root or device-owner is
documented as the extreme option and is not implemented.

## What the card watches now

- **Samsung Never sleeping apps**: on Samsung phones the card shows a
  "Never sleeping apps" link that opens Samsung's own list through its
  official deep link (action
  `com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY`, package
  `com.samsung.android.lool`, extra `activity_type=2`). Add DarrenCode
  there once; it is then exempt from Samsung's automatic sleeping and
  deep-sleeping control. If the deep link is unavailable the link falls
  back to battery settings, then this app's settings page, and says so.
- **Phantom budget**: while the boost is off, the card counts DarrenCode's
  own child processes (from `/proc`) and warns at 24 and again at 30,
  before Android's ~32 phantom-process limit starts killing agents.
- **Boost-lost detection**: the boost writes a global setting and a
  `device_config` value that a reboot or Play services sync can reset.
  When a shell channel is already up (connected wireless ADB or Shizuku),
  the card reads both values back; if they were reset it says "Boost was
  reset (reboot/system sync). Tap once to re-apply." and the primary
  button is the same one-tap apply. The optional
  `device_config set_sync_disabled_for_tests persistent` would stop the
  resets but also blocks other remote config, so it is not applied.
- **Wake lock scoping**: the partial wake lock is held while agent or
  terminal children exist (or the server only just came up) and for
  15 minutes after the last active moment; a minute heartbeat renews it,
  re-acquires it if the system dropped it, and releases it once idle with
  no child beyond the server. Long agent runs keep children alive, so
  they are never frozen mid-run; an idle editor no longer holds the CPU
  all night.
- **Revive server**: if a server should be serving but the service behind
  it is gone (and the boost is applied), the primary button becomes
  "Revive server" and restarts it through the normal foreground-service
  start.

## Platform rules this relies on

- Android 14+: every foreground service needs a declared type and matching
  permission. DarrenCode uses `specialUse` with
  `FOREGROUND_SERVICE_SPECIAL_USE` and the subtype justification property.
- Android 15: `dataSync` and `mediaProcessing` foreground services are
  capped at 6 hours per 24 hours in the background and must stop on
  timeout; `specialUse` has no such timeout, which is why a local dev
  server belongs there. BOOT_COMPLETED receivers cannot launch certain
  types (dataSync, camera, mediaPlayback, phoneCall, mediaProjection,
  microphone); `specialUse` is not in that list.
- Android 16: jobs started from a foreground service obey JobScheduler
  runtime quotas and `setImportantWhileForeground()` is a no-op, so
  keep-alive here rests on the foreground service plus exact alarms, not
  WorkManager quotas. Exact-alarm delivery and BOOT_COMPLETED are named
  exemptions to the Android 12+ background foreground-service start ban.
- Phantom processes: Android 12+ kills child processes past a system-wide
  limit of about 32. Android 14+ Developer Options has "Disable child
  process restrictions", which persists across reboot; turning Developer
  Options off re-enables killing. The ADB/Shizuku route is
  `settings put global settings_enable_monitor_phantom_procs false` plus
  `device_config put activity_manager max_phantom_processes 2147483647`.
- Samsung One UI puts unused apps to sleep (about 3 days) and deep sleep
  (about 16 days); Never sleeping apps are exempt from that automatic
  control. Per-app Battery = Unrestricted and the Recents "Keep open" lock
  help as well.

Sources: developer.android.com/develop/background-work/services/fgs/timeout,
developer.android.com/develop/background-work/services/fgs/changes,
developer.android.com/reference/kotlin/android/content/pm/ServiceInfo,
developer.samsung.com/mobile/app-management.html, dontkillmyapp.com/samsung,
github.com/sabamdarif/termux-desktop (disable-phantom-process-killing),
docs.andronix.app/troubleshooting/signal-9.
