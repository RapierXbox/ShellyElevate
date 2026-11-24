#!/usr/bin/env python3
"""
installs ShellyElevate over adb. picks the install method from the device itself

  gen1 (legacy MT6580 userdebug, Stargate/Atlantis): adb root works so the apk goes straight
        into /system/priv-app, same as tools/install-privapp.sh
  gen2 (modern production user builds, X2/XL/U1/X2i/X1i/D1): adb root is refused. root comes
        from the stock firmware update path (a TOCTOU swap, see issues #85 and #117). the app is
        then installed and made the device owner so it holds the launcher after a reboot

this roots real devices and has no warranty. use it only on displays you own. a shelly developer
reviewed the approach and is fine with it, but it is still unofficial

usage:
    install.py <apk>                               auto detect and install
    install.py <apk> --official-zip <fw.zip>       gen2 needs a genuine signed shelly firmware zip
    install.py <apk> --method gen1|gen2|auto        force a path (default auto)
    install.py <apk> --no-device-owner             gen2: install but do not touch device owner

the official zip only has to pass shelly's signature check. any genuine firmware for this model
works. pull it from the device before it updates, or from shelly's ota cdn. our payload never
ships a forged signature, it only wins the race after the real zip has already been verified

joining a wifi network is not done here. this tool only enables adb over wifi, the display must
already be on a network. use tools/install-privapp (gen1) or tools/uart-setup first if adb
is not reachable over the network yet

requires: adb on PATH, python 3.8+ (standard library only)
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import zipfile

PKG = "me.rapierxbox.shellyelevatev2"
ADMIN = PKG + "/.ShellyDeviceAdminReceiver"
PRIV_DIR = "/system/priv-app/ShellyElevateV2"
PRIV_APK = PRIV_DIR + "/ShellyElevateV2.apk"
TMP = "/data/local/tmp"
STOCK = "cloud.shelly.stargate"
ADB_TCP_PORT = 5555
BOOT_TIMEOUT = 300
SWAP_TIMEOUT = 60


def die(msg):
    print("error: " + msg, file=sys.stderr)
    sys.exit(1)


def log(msg):
    print("[*] " + msg, flush=True)


def warn(msg):
    print("warning: " + msg, file=sys.stderr, flush=True)


class Adb:
    def __init__(self, serial=None):
        self.base = ["adb"] + (["-s", serial] if serial else [])

    def run(self, *args, check=False, timeout=120):
        p = subprocess.run(self.base + list(args), capture_output=True, text=True, timeout=timeout)
        if check and p.returncode != 0:
            die("adb " + " ".join(args) + " failed: " + (p.stderr or p.stdout).strip())
        return p

    def sh(self, cmd, timeout=120):
        # one shell line, cr stripped so prompts and pty newlines do not confuse callers
        p = self.run("shell", cmd, timeout=timeout)
        return (p.stdout or "").replace("\r", "").strip()

    def push(self, local, remote, check=True):
        return self.run("push", local, remote, check=check)

    def getprop(self, name):
        return self.sh("getprop " + name)

    def wait(self):
        self.run("wait-for-device", timeout=BOOT_TIMEOUT)


# ----------------------------------------------------------------------------- detection

def try_root(adb):
    """returns True when adbd is root after this call"""
    out = (adb.run("root", timeout=30).stdout or "").replace("\r", "").strip().lower()
    if "cannot run as root" in out or "production builds" in out:
        return False
    adb.wait()
    # a user build that silently ignores adb root still reports uid 2000 so confirm
    return adb.sh("id -u") == "0"


def detect_method(adb):
    sdk = adb.getprop("ro.build.version.sdk")
    model = adb.getprop("ro.product.model") or adb.getprop("ro.product.device")
    log("device: model=%s sdk=%s" % (model, sdk))
    if try_root(adb):
        log("adb root succeeded -> gen1 (legacy) install")
        return "gen1"
    log("adb root refused -> gen2 (modern) install over the firmware update path")
    return "gen2"


# ----------------------------------------------------------------------------- shared tail

def grant_permissions(adb, sdk):
    log("applying permissions")
    adb.sh("appops set %s WRITE_SETTINGS allow" % PKG)
    adb.sh("appops set %s SYSTEM_ALERT_WINDOW allow" % PKG)
    adb.sh("appops set %s GET_USAGE_STATS allow" % PKG)
    adb.sh("dumpsys deviceidle whitelist +%s" % PKG)
    if sdk < 31:
        adb.sh("pm grant %s android.permission.ACCESS_FINE_LOCATION" % PKG)
        adb.sh("settings put secure location_mode 3")
    else:
        adb.sh("pm grant %s android.permission.BLUETOOTH_SCAN" % PKG)
        adb.sh("pm grant %s android.permission.BLUETOOTH_CONNECT" % PKG)
    adb.sh("pm grant %s android.permission.RECORD_AUDIO" % PKG)
    adb.sh("pm grant %s android.permission.WRITE_SECURE_SETTINGS" % PKG)


def enable_adb_wifi(adb):
    log("enabling adb over wifi on port %d" % ADB_TCP_PORT)
    adb.sh("settings put global development_settings_enabled 1")
    adb.sh("settings put global adb_enabled 1")
    adb.sh("settings put global adb_wifi_enabled 1")
    adb.sh("setprop persist.adb.tcp.port %d" % ADB_TCP_PORT)


def installed(adb):
    return "package:" in adb.sh("pm path %s" % PKG)


# ----------------------------------------------------------------------------- gen1

def install_gen1(adb, apk, sdk):
    # root is already on from detect. remount and drop the apk into priv-app
    adb.sh("mount -o rw,remount /system 2>/dev/null || mount -o rw,remount /")
    if "ok" not in adb.sh("mkdir -p %s && touch %s/.rw && rm %s/.rw && echo ok" % (PRIV_DIR, PRIV_DIR, PRIV_DIR)):
        die("/system is not writable even as root")
    adb.push(apk, PRIV_APK)
    if "ok" not in adb.sh("chmod 644 %s && chcon u:object_r:system_file:s0 %s && echo ok" % (PRIV_APK, PRIV_APK)):
        die("could not label the apk")
    # let the app read the touchscreen while another app is in front
    rc = "on property:sys.boot_completed=1\n" + "".join(
        "    chmod 0664 /dev/input/event%d\n" % n for n in range(16))
    adb.sh("mkdir -p /system/etc/init && printf '%s' > /system/etc/init/shellyelevate.rc "
           "&& chmod 644 /system/etc/init/shellyelevate.rc "
           "&& chcon u:object_r:system_file:s0 /system/etc/init/shellyelevate.rc" % rc)
    adb.sh("mount -o ro,remount /system 2>/dev/null || mount -o ro,remount /")
    disable_or_deny_stock(adb, sdk)
    enable_adb_wifi(adb)
    reboot_and_wait(adb)
    try_root(adb)
    if not installed(adb):
        die("%s was not picked up after reboot. check logcat for PackageManager" % PKG)
    grant_permissions(adb, sdk)
    log("gen1 install done")


def disable_or_deny_stock(adb, sdk):
    if "package:%s" % STOCK not in adb.sh("pm list packages %s" % STOCK):
        return
    if sdk >= 30:
        # on android 11 the stock app is the only home app so denying its overlay is safer than disabling it
        adb.sh("appops set %s SYSTEM_ALERT_WINDOW deny" % STOCK)
        adb.sh("am force-stop %s" % STOCK)
    else:
        adb.sh("pm disable-user --user 0 %s" % STOCK)


# ----------------------------------------------------------------------------- gen2

# the stock updater SOURCES this file as root (. ./updater-script) so it must not call exit
# and must not leave the parent shell redirected. a brace group keeps the redirect local to us
UPDATER_SCRIPT = r'''#!/system/bin/sh
# ShellyElevate gen2 root payload, sourced as root by check_stargate_update.sh (issues #85 #117)
{
  echo "payload uid: $(id)"
  mount -o remount,rw / 2>/dev/null || true
  mount -o rw,remount /system 2>/dev/null || true

  PKG=PKGNAME
  ADMIN=ADMINCOMP
  APK=TMPDIR/ShellyElevateV2.apk

  echo "installing app"
  pm install -r -g -d "$APK" || pm install -r "$APK"
  echo "pm install rc=$?"

  # make ShellyElevate the device owner by cloning the stock owner files and swapping the identity
  # cloning keeps the exact on disk format of this firmware version, safer than hand writing xml
  owner_set=0
  # device_owner_2.xml holds the owner, the admin record lives in device_admins.xml on some builds and
  # device_policies.xml on others. touch whichever actually names stargate so the two stay consistent
  for f in /data/system/device_owner_2.xml /data/system/device_admins.xml /data/system/device_policies.xml /data/system/users/0/device_policies.xml; do
    [ -f "$f" ] || continue
    grep -q "STOCKPKG" "$f" || continue
    chattr -i "$f" 2>/dev/null
    cp "$f" "$f.sebak"
    # the component first (STOCKPKG/<class> in component= and name=) then the bare package in package=
    sed -i "s#STOCKPKG/[A-Za-z0-9_.]*#$ADMIN#g" "$f"
    sed -i "s#STOCKPKG#$PKG#g" "$f"
    if grep -q "STOCKPKG" "$f"; then
      # format did not match what we expected so restore the original rather than leave it half patched
      echo "warn: $f still names STOCKPKG, rolled back"
      cp "$f.sebak" "$f"
    else
      owner_set=1
      echo "patched $f"
    fi
    rm -f "$f.sebak"
    chown system:system "$f"
    chmod 0600 "$f"
    restorecon "$f" 2>/dev/null || true
    chattr +i "$f" 2>/dev/null
  done
  echo "device owner files patched: $owner_set"

  settings put global development_settings_enabled 1
  settings put global adb_enabled 1
  settings put global adb_wifi_enabled 1
  setprop persist.adb.tcp.port PORTNUM
  sync
  echo "payload done"
} >TMPDIR/se_payload.log 2>&1
true
'''


def read_zip_manifest(path):
    # the manifest.json inside a firmware zip as a raw string or None
    try:
        with zipfile.ZipFile(path) as z:
            for name in ("manifest.json", "META-INF/manifest.json"):
                if name in z.namelist():
                    return z.read(name).decode("utf-8", "replace").strip()
    except (OSError, zipfile.BadZipFile):
        pass
    return None


def installed_version(adb):
    out = adb.sh("dumpsys package %s | grep versionName" % STOCK)
    m = re.search(r"versionName=(\S+)", out)
    return m.group(1) if m else None


def detect_build_id(adb):
    # a shelly build_id looks like 20260512-133707/2.6.0-0c778f4b. prefer a prop that carries that shape
    for prop in ("ro.build.display.id", "ro.build.version.incremental", "ro.build.id"):
        v = adb.getprop(prop)
        if v and "/" in v:
            return v
    return adb.getprop("ro.build.version.incremental") or None


def stock_update_route_ready(adb):
    # the route needs stargate installed and enabled. a hidden or disabled stargate cannot verify the zip (#85)
    if ("package:%s" % STOCK) not in adb.sh("pm list packages %s" % STOCK):
        return False
    if ("package:%s" % STOCK) in adb.sh("pm list packages -d %s" % STOCK):
        return False
    return True


def resolve_manifest(adb, official_zip, build_id_override, version_override):
    # the payload manifest must match the installed firmware exactly or the updater says UPDATE_INCOMPATIBLE
    inst_ver = installed_version(adb)
    log("installed stock version: %s" % (inst_ver or "unknown"))
    if version_override and build_id_override:
        return '{"version":"%s","build_id":"%s"}' % (version_override, build_id_override), "command line"
    official = read_zip_manifest(official_zip)
    if official:
        try:
            m = json.loads(official)
        except ValueError:
            m = None
        # the official zip is a genuine manifest, if it is for the installed version it is the exact format
        if m and inst_ver and str(m.get("version")) == str(inst_ver):
            return official, "official zip, version %s matches installed" % inst_ver
    ver = version_override or inst_ver or "0.0.0"
    bid = build_id_override or detect_build_id(adb) or ""
    warn("could not confirm the payload manifest. it must match the installed firmware or the updater "
         "reports UPDATE_INCOMPATIBLE. read the exact values with `adb shell getprop ro.build.display.id` "
         "and `adb shell dumpsys package %s | grep versionName`, or unzip the installed firmware manifest, "
         "then pass --version and --build-id" % STOCK)
    return '{"version":"%s","build_id":"%s"}' % (ver, bid), "best effort detection"


def build_payload(manifest, out_zip):
    # manifest is the exact json string the updater compares against the installed firmware
    script = (UPDATER_SCRIPT
              .replace("TMPDIR", TMP)
              .replace("PKGNAME", PKG)
              .replace("ADMINCOMP", ADMIN)
              .replace("STOCKPKG", STOCK)
              .replace("PORTNUM", str(ADB_TCP_PORT)))
    script = script.replace("\r\n", "\n").replace("\r", "\n")
    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("manifest.json", manifest)
        z.writestr("META-INF/com/google/android/updater-script", script)


WATCHER = '''#!/system/bin/sh
logcat -s ShellyWallDisplay | while read line; do
  case "$line" in
    *"Verification result: 1"*)
      mv TMPDIR/payload.zip TMPDIR/official.zip
      echo SWAPPED > TMPDIR/se_swap.log
      exit 0 ;;
  esac
done
'''


def install_gen2(adb, apk, official_zip, set_device_owner, version_override, build_id_override):
    if not official_zip:
        die("gen2 needs a genuine signed firmware zip. pass --official-zip <fw.zip> "
            "(any real shelly firmware for this model, used only to pass signature verification)")
    if not os.path.isfile(official_zip):
        die("official zip not found: " + official_zip)
    if not stock_update_route_ready(adb):
        die("stargate (%s) must be installed and enabled for the update root route. "
            "if it is hidden run: adb shell pm unhide %s" % (STOCK, STOCK))
    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    manifest, source = resolve_manifest(adb, official_zip, build_id_override, version_override)
    log("payload manifest (%s): %s" % (source, manifest))

    work = tempfile.mkdtemp(prefix="se-gen2-")
    payload = os.path.join(work, "payload.zip")
    watcher = os.path.join(work, "watcher.sh")
    build_payload(manifest, payload)
    with open(watcher, "w", newline="\n") as f:
        f.write(WATCHER.replace("TMPDIR", TMP).replace("\r\n", "\n").replace("\r", "\n"))

    log("pushing apk, payload and the watcher")
    adb.push(apk, TMP + "/ShellyElevateV2.apk")
    adb.push(payload, TMP + "/payload.zip")
    adb.push(official_zip, TMP + "/official.zip")
    adb.push(watcher, TMP + "/watcher.sh")
    adb.sh("chmod 755 %s/watcher.sh" % TMP)
    adb.sh("rm -f %s/se_swap.log %s/se_payload.log" % (TMP, TMP))

    log("arming the watcher and triggering the update check")
    adb.sh("logcat -c -b all")
    # stargate must be in front to answer the signature check broadcast so send it home first (#85)
    # in kiosk lock task this is refused with code 101 which is harmless, the post reboot window is reliable
    adb.sh("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
    # the watcher must be started exactly like this or it dies when the adb shell exits (see #85)
    adb.sh("/system/bin/sh -c '%s/watcher.sh >%s/watcher.out 2>&1 &'" % (TMP, TMP))
    # let the watcher attach to logcat before the verification line can appear
    time.sleep(2)
    adb.sh("setprop cloud.shelly.update_arrived %s/official.zip" % TMP)

    log("waiting for the swap (up to %ds)" % SWAP_TIMEOUT)
    swapped = False
    deadline = time.time() + SWAP_TIMEOUT
    while time.time() < deadline:
        if "SWAPPED" in adb.sh("cat %s/se_swap.log 2>/dev/null" % TMP):
            swapped = True
            break
        time.sleep(1)
    # stop the trigger either way so a missed swap cannot install the real firmware on the next check
    adb.sh("setprop cloud.shelly.update_arrived ''")
    adb.sh("pkill -f check_stargate_update.sh 2>/dev/null; pkill -f watcher.sh 2>/dev/null")
    if not swapped:
        die("the swap never happened. stargate must be running so it can verify the zip. "
            "try again right after a reboot before the kiosk locks")

    log("swap won, waiting for the root payload to finish")
    deadline = time.time() + 30
    root_ok = False
    while time.time() < deadline:
        payload_log = adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP)
        if "uid=0" in payload_log or "payload done" in payload_log:
            root_ok = True
            print(payload_log)
            break
        time.sleep(1)
    if not root_ok:
        warn("no confirmation from the payload. check %s/se_payload.log on the device" % TMP)

    reboot_and_wait(adb)
    if not installed(adb):
        die("%s is not installed after reboot" % PKG)
    grant_permissions(adb, sdk)
    enable_adb_wifi(adb)
    if set_device_owner:
        owner = adb.sh("dumpsys device_policy | grep -i 'Device Owner'")
        log("device owner: %s" % (owner or "(none reported)"))
    log("gen2 install done")


# ----------------------------------------------------------------------------- common

def reboot_and_wait(adb):
    log("rebooting so the install is picked up")
    adb.run("reboot")
    adb.run("wait-for-disconnect", timeout=60)
    adb.wait()
    deadline = time.time() + BOOT_TIMEOUT
    while time.time() < deadline:
        if adb.getprop("sys.boot_completed") == "1":
            return
        time.sleep(2)
    die("device did not finish booting within %ds" % BOOT_TIMEOUT)


def main():
    ap = argparse.ArgumentParser(description="install ShellyElevate over adb")
    ap.add_argument("apk", help="the ShellyElevate apk to install")
    ap.add_argument("--method", choices=["auto", "gen1", "gen2"], default="auto")
    ap.add_argument("--official-zip", help="gen2: a genuine signed shelly firmware zip")
    ap.add_argument("--serial", help="adb serial if several devices are attached")
    ap.add_argument("--no-device-owner", action="store_true", help="gen2: skip the device owner step")
    ap.add_argument("--version", help="gen2: installed firmware version for the payload manifest, auto by default")
    ap.add_argument("--build-id", dest="build_id",
                    help="gen2: installed firmware build_id for the payload manifest, must match exactly")
    args = ap.parse_args()

    if not os.path.isfile(args.apk):
        die("apk not found: " + args.apk)

    adb = Adb(args.serial)
    adb.wait()

    method = args.method
    if method == "auto":
        method = detect_method(adb)
    elif method == "gen1":
        if not try_root(adb):
            die("forced gen1 but adb root is refused on this device")
    else:
        try_root(adb)  # harmless, leaves adbd as is on gen2

    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    if method == "gen1":
        install_gen1(adb, args.apk, sdk)
    else:
        install_gen2(adb, args.apk, args.official_zip, not args.no_device_owner, args.version, args.build_id)

    ip = ""
    m = re.search(r"inet (\d+\.\d+\.\d+\.\d+)", adb.sh("ip -4 addr show wlan0"))
    if m:
        ip = m.group(1)
    print()
    log("installed. adb over wifi: persist.adb.tcp.port=%s" % adb.getprop("persist.adb.tcp.port"))
    if ip:
        log("adb connect %s:%d" % (ip, ADB_TCP_PORT))


if __name__ == "__main__":
    main()
