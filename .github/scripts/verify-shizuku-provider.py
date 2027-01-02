#!/usr/bin/env python3
"""Reject retired Shizuku installer privileges in the signed manual-only APK."""
import subprocess
import sys

FORBIDDEN = ("rikka.shizuku.ShizukuProvider", "moe.shizuku.manager.permission.API_V23",
             "moe.shizuku.client.V3_SUPPORT")

def verify_tree(tree, package):
    if not tree.strip():
        raise ValueError("Missing manifest dump")
    if any(value in tree for value in FORBIDDEN) or package + ".shizuku" in tree:
        raise ValueError("Manual-only APK contains retired Shizuku installer privilege")
    print("APK contains no Shizuku installer privilege")

def self_test():
    good = 'E: manifest\n  E: application\n    E: provider\n      A: android:name="com.example.UpdateFileProvider"'
    verify_tree(good, "com.example")
    for value in (*FORBIDDEN, "com.example.shizuku"):
        try:
            verify_tree(good + '\n      A: android:name="' + value + '"', "com.example")
        except ValueError:
            continue
        raise AssertionError("Accepted retired Shizuku privilege")
    try:
        verify_tree("", "com.example")
    except ValueError:
        return
    raise AssertionError("Accepted missing manifest dump")

if __name__ == "__main__":
    if len(sys.argv) == 2 and sys.argv[1] == "--self-test":
        self_test()
    else:
        verify_tree(subprocess.check_output([sys.argv[1], "dump", "xmltree", "--file", "AndroidManifest.xml", sys.argv[2]], text=True), sys.argv[3])
