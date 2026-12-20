#!/usr/bin/env python3
"""Hold the pairing accessibility service to its least-flag scope.

The auto-read pairing helper is the one component installers scrutinise:
Play Protect and OEM blockers warn on sideloaded apps that declare an
AccessibilityService, and Android 13+ restricted settings gate enabling
one. The declaration is therefore kept as narrow as the feature allows,
and this check refuses drift:

  * packageNames is exactly com.android.settings (no other app readable)
  * only window state/content events, no gesture, key, touch or
    interactive-window capabilities
  * no accessibilityFlags (flagReportViewIds was declared and never used)
  * isAccessibilityTool is not claimed: this is an automation helper, not
    a disability tool, and Play policy reserves that flag
  * the manifest service keeps BIND_ACCESSIBILITY_SERVICE and a
    description, so Settings shows what it does before it is enabled
"""

import pathlib
import sys
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parent.parent
NS = "{http://schemas.android.com/apk/res/android}"
CONFIG = ROOT / "android/app/src/main/res/xml/pairing_accessibility.xml"
MANIFEST = ROOT / "android/app/src/main/AndroidManifest.xml"

failures = []


def check(cond, msg):
    if not cond:
        failures.append(msg)


cfg = ET.parse(CONFIG).getroot()
check(cfg.get(f"{NS}packageNames") == "com.android.settings",
      "packageNames must be exactly com.android.settings")
check(cfg.get(f"{NS}accessibilityEventTypes") ==
      "typeWindowStateChanged|typeWindowContentChanged",
      "only window state/content events may be declared")
for attr in ("accessibilityFlags", "canPerformGestures",
             "canRequestTouchExplorationMode", "canRequestFilterKeyEvents",
             "canRetrieveInteractiveWindows", "isAccessibilityTool"):
    check(cfg.get(f"{NS}{attr}") is None,
          f"{attr} must not be declared")
check(cfg.get(f"{NS}canRetrieveWindowContent") == "true",
      "canRetrieveWindowContent is the one capability pairing needs")
check(bool(cfg.get(f"{NS}description")), "description must be set")

services = [s for s in ET.parse(MANIFEST).getroot().iter("service")
            if s.get(f"{NS}name", "").endswith("PairingAccessibilityService")]
check(len(services) == 1, "exactly one PairingAccessibilityService")
if services:
    svc = services[0]
    check(svc.get(f"{NS}permission") ==
          "android.permission.BIND_ACCESSIBILITY_SERVICE",
          "service must keep BIND_ACCESSIBILITY_SERVICE")

if failures:
    print("FAIL accessibility scope:")
    for f in failures:
        print(f"  - {f}")
    sys.exit(1)
print("ok      pairing accessibility service stays Settings-scoped, "
      "no extra capabilities, no isAccessibilityTool claim")
