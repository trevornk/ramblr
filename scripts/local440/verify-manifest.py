#!/usr/bin/env python3
"""Check the XML produced by SDK apkanalyzer manifest print for the #440 APK."""

import argparse
import xml.etree.ElementTree as ET

PACKAGE = "com.trevornk.ramblr.w3440"
NAMESPACE = "com.trevornk.ramblr"
ANDROID = "{http://schemas.android.com/apk/res/android}"
FORBIDDEN = {
    "INTERNET", "WRITE_SECURE_SETTINGS", "REQUEST_INSTALL_PACKAGES",
    "UPDATE_PACKAGES_WITHOUT_USER_ACTION",
}


def verify(manifest, *, source_merge=False):
    if manifest.tag != "manifest" or manifest.get("package") != PACKAGE or ANDROID + "sharedUserId" in manifest.attrib:
        raise ValueError("Expected the isolated #440 package without a shared UID")
    permissions = {
        node.get(ANDROID + "name") for node in manifest if node.tag.startswith("uses-permission")
    }
    if permissions & {"android.permission." + permission for permission in FORBIDDEN}:
        raise ValueError("Unexpected network, installation or secure-settings permission")
    if "android.permission.RECORD_AUDIO" not in permissions:
        raise ValueError("Real microphone capture permission is missing")
    app = manifest.find("application")
    if app is None or app.get(ANDROID + "allowBackup") != "false":
        raise ValueError("Expected a dedicated application with backup disabled")
    if not source_merge and app.get(ANDROID + "debuggable") != "true":
        raise ValueError("Expected the debug APK")
    for tag, name, permission, exported in (
        ("activity", "BenchmarkEditorActivity", "DUMP", "true"),
        ("service", "RamblrImeService", "BIND_INPUT_METHOD", "true"),
        ("service", "WhisperAccessibilityService", "BIND_ACCESSIBILITY_SERVICE", "false"),
    ):
        component = app.find(f"{tag}[@{ANDROID}name='{NAMESPACE}.{name}']")
        if (component is None or component.get(ANDROID + "enabled") == "false"
                or component.get(ANDROID + "permission") != "android.permission." + permission
                or component.get(ANDROID + "exported") != exported):
            raise ValueError(f"Missing or unexpected component contract for {name}")
    for tag, name in (("receiver", "DebugDeliverReceiver"), ("activity", "ImeTestHarnessActivity")):
        if app.find(f"{tag}[@{ANDROID}name='{NAMESPACE}.{name}']") is not None:
            raise ValueError(f"Unexpected debug entry point {name}")
    for provider in app.findall("provider"):
        authorities = provider.get(ANDROID + "authorities", "").split(";")
        if any(not authority.startswith(PACKAGE + ".") for authority in authorities):
            raise ValueError(f"Non-isolated content provider authorities {authorities}")
        if provider.get(ANDROID + "exported") != "false":
            raise ValueError(f"Unexpected exported content provider {authorities}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest")
    parser.add_argument("--source-merge", action="store_true", help="Allow XML before debug APK packaging")
    args = parser.parse_args()
    try:
        verify(ET.parse(args.manifest).getroot(), source_merge=args.source_merge)
    except (OSError, ET.ParseError, ValueError) as error:
        parser.exit(1, f"Local bench manifest rejected: {error}\n")
    print(f"Verified {PACKAGE} {'source merge' if args.source_merge else 'APK manifest'}")


if __name__ == "__main__":
    main()
