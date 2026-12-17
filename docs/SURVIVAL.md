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
