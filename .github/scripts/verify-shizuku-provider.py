#!/usr/bin/env python3
"""Reject an unprotected/missing/duplicated official provider before APK publication."""
import re
import subprocess
import sys

NAME="rikka.shizuku.ShizukuProvider"
PROTECTION="android.permission.INTERACT_ACROSS_USERS_FULL"

def verify_tree(tree, package):
    # aapt2 emits one indentation level for each nested manifest element.
    blocks=[]
    active=None
    for line in tree.splitlines():
        match=re.match(r"^(\s*)E: (\S+)",line)
        if match:
            depth=len(match[1])
            if active is not None and depth <= active[0]:
                blocks.append(active[1])
                active=None
            if match[2]=="provider":
                active=(depth,[])
        elif active is not None:
            active[1].append(line.strip())
    if active is not None: blocks.append(active[1])
    def attr(block,key):
        matches=[v.split("=",1)[1].strip() for v in block if re.search(rf":{key}\([^)]*\)=",v)]
        if len(matches)!=1:
            raise ValueError(f"provider attribute {key} missing or ambiguous")
        return matches[0]
    def named(block):
        try:return attr(block,"name").startswith('"'+NAME+'"')
        except ValueError:return False
    selected=[b for b in blocks if named(b)]
    if len(selected)!=1:raise ValueError(f"expected exactly one official provider, got {len(selected)}")
    b=selected[0]
    assert attr(b,"authorities").startswith('"'+package+'.shizuku"'), "bad provider authority"
    assert attr(b,"permission").startswith('"'+PROTECTION+'"'), "provider not protected"
    for key,expected in (("enabled",True),("exported",True),("multiprocess",False)):
        raw=attr(b,key)
        bool_hex = re.search(r"0x([0-9a-fA-F]+)$", raw)
        numeric_ok = bool_hex is not None and int(bool_hex.group(1),16) in ((1,0xffffffff) if expected else (0,))
        if not (raw == str(expected).lower() or raw.startswith('"' + str(expected).lower()+'"') or numeric_ok):
            raise ValueError(f"bad provider flag {key}: {raw}")
    print("APK contains exactly one protected, single-process official Shizuku provider")

def self_test():
    good="""
  E: application (line=1)
    E: provider (line=2)
      A: android:name(0x01010003)="rikka.shizuku.ShizukuProvider"
      A: android:authorities(0x01010018)="com.example.shizuku"
      A: android:permission(0x01010006)="android.permission.INTERACT_ACROSS_USERS_FULL"
      A: android:enabled(0x0101000e)=(type 0x12)0xffffffff
      A: android:exported(0x01010010)=(type 0x12)0xffffffff
      A: android:multiprocess(0x01010013)=(type 0x12)0x0
"""
    verify_tree(good,"com.example")
    verify_tree(good.replace("(type 0x12)0xffffffff","true").replace("(type 0x12)0x0","false"),"com.example")
    for bad in ("",good+good,good.replace(PROTECTION,"android.permission.INTERNET"),good.replace("com.example.shizuku","wrong")):
        try:verify_tree(bad,"com.example")
        except (AssertionError,ValueError):continue
        raise RuntimeError("Accepted invalid provider")
if __name__=="__main__":
    if len(sys.argv)==2 and sys.argv[1]=="--self-test":self_test()
    else:verify_tree(subprocess.check_output([sys.argv[1],"dump","xmltree","--file","AndroidManifest.xml",sys.argv[2]],text=True),sys.argv[3])
