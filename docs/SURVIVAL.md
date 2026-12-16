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
