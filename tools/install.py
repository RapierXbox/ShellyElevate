#!/usr/bin/env python3
"""
installs ShellyElevate over adb. picks the install method from the device itself

  gen1 (legacy MT6580 userdebug, Stargate/Atlantis): adb root works so the apk goes straight
        into /system/priv-app, same as tools/install-privapp.sh
  gen2 (modern production user builds, X2/XL/U1/X2i/X1i/D1): adb root is refused. root comes
        from the stock firmware update path (a TOCTOU swap, see issues #85 and #117). the app is
        then installed with pm and made the device owner in place of the stock launcher

this roots real devices and has no warranty. use it only on displays you own. a shelly developer
reviewed the approach and is fine with it, but it is still unofficial

usage:
    install.py <apk>                               auto detect and install
    install.py <apk> --official-zip <fw.zip>       gen2 needs a genuine signed shelly firmware zip
    install.py <apk> --method gen1|gen2|auto        force a path (default auto)
    install.py <apk> --no-device-owner             gen2: install but leave the device owner files alone
    install.py --probe --official-zip <fw.zip>     gen2: change nothing, only copy the stock device owner
                                                   xml files off the display so they can be read first
    install.py --restore-owner --official-zip <fw.zip>
                                                   gen2: undo the device owner swap and reboot

the official zip only has to pass shelly's signature check. our payload never ships a forged
signature, it only wins the race after the real zip has already been verified. if that race is
lost the stock updater installs the official zip for real, so use the zip of the firmware version
the display already runs. then a lost race only reinstalls the same version. any other zip needs
--allow-firmware-change. pull the zip from the device before it updates or from shelly's ota cdn

the gen2 route needs stargate running and not hidden (pm unhide cloud.shelly.stargate). the most
reliable moment is right after a reboot. if a run fails reboot the display before the next try

device owner on gen2 is set by editing /data/system/device_owner_2.xml and the admin record file
as root and locking them with chattr +i so the stargate.rc boot copy cannot put the stock owner
back. it only takes effect after the reboot. while the files are locked android cannot save later
policy changes. --restore-owner unlocks them and puts the stock files back

joining a wifi network is not done here and there is no option for it. this tool only switches
adb over wifi on, the display must already be on a network for that to be of use. to join wifi
use tools/install-privapp.sh (gen1) or tools/uart-setup.py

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
SWAP_TIMEOUT = 120
ROOT_TIMEOUT = 60
PAYLOAD_TIMEOUT = 300
# check_stargate_update.sh refuses a manifest whose name is not this
FW_NAME = "WallDisplayV2"
LOG_TAG = "ShellyWallDisplay"
OWNER_FILES = (
    "/data/system/device_owner_2.xml",
    "/data/system/device_admins.xml",
    "/data/system/device_policies.xml",
    "/data/system/users/0/device_policies.xml",
)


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
# init runs the updater with a tight umask so open it up first or adb cannot read the log
PAYLOAD_HEAD = r'''#!/system/bin/sh
# ShellyElevate gen2 root payload, sourced as root by check_stargate_update.sh (issues #85 #117)
se_umask=$(umask)
umask 022
{
  echo "payload uid: $(id)"
  PKG=PKGNAME
  ADMIN=ADMINCOMP
'''

PAYLOAD_TAIL = r'''
  sync
  echo "payload done"
} >TMPDIR/se_payload.log 2>&1
umask $se_umask
VERSIONLINE
true
'''

PAYLOAD_INSTALL = r'''
  echo "installing app"
  pm install -r -g -d "TMPDIR/ShellyElevateV2.apk" || pm install -r "TMPDIR/ShellyElevateV2.apk"
  echo "pm install rc=$?"

  settings put global development_settings_enabled 1
  settings put global adb_enabled 1
  settings put global adb_wifi_enabled 1
  setprop persist.adb.tcp.port PORTNUM
'''

# makes ShellyElevate the device owner by cloning the stock owner files and swapping the identity
# cloning keeps the exact on disk format of this firmware version which is safer than hand writing xml
# device_owner_2.xml holds the owner. going by stargate.rc the admin record is in device_admins.xml while
# plain android 11 keeps it in device_policies.xml so every file that names stargate is patched
# each file is patched into a copy and checked. nothing is replaced unless the owner file and an admin
# record both came out clean. the replace is a rename so a file is never left half written
PAYLOAD_OWNER = r'''
  if pm path "$PKG" >/dev/null 2>&1; then
    se_ready=""
    se_owner=0
    se_admin=0
    for f in OWNERFILES; do
      name=${f##*/}
      src=""
      if [ -f "$f" ] && grep -q "STOCKPKG" "$f"; then
        src="$f"
      elif [ -f "$f" ] && grep -q "$ADMIN" "$f"; then
        echo "$f already names $PKG"
        [ "$name" = device_owner_2.xml ] && se_owner=1 || se_admin=1
        continue
      elif [ "$f" = "/data/system/$name" ] && [ -f "/system/etc/stargate/$name" ] && grep -q "STOCKPKG" "/system/etc/stargate/$name"; then
        # some other app owns the display. start from the template the boot copy would have used
        src="/system/etc/stargate/$name"
      fi
      [ -n "$src" ] || continue
      rm -f "$f.senew"
      # the component first (STOCKPKG/<class> in component= and name=) then the bare package in package=
      sed -e "s#STOCKRE/[^\"]*#$ADMIN#g" -e "s#STOCKRE#$PKG#g" "$src" > "$f.senew"
      if [ -s "$f.senew" ] && ! grep -q "STOCKPKG" "$f.senew" && grep -q "\"$ADMIN\"" "$f.senew" \
          && [ "$(wc -l < "$src")" = "$(wc -l < "$f.senew")" ]; then
        se_ready="$se_ready $f"
        [ "$name" = device_owner_2.xml ] && se_owner=1 || se_admin=1
      else
        echo "warn: $src did not patch cleanly, $f left alone"
        rm -f "$f.senew"
      fi
    done
    if [ $se_owner = 1 ] && [ $se_admin = 1 ]; then
      for f in $se_ready; do
        chattr -i "$f" 2>/dev/null
        # keep the first stock copy for --restore-owner
        [ -f "$f" ] && [ ! -f "$f.sestock" ] && cp "$f" "$f.sestock"
        chown system:system "$f.senew"
        chmod 0600 "$f.senew"
        if mv -f "$f.senew" "$f"; then
          restorecon "$f" 2>/dev/null
          echo "patched $f"
        else
          echo "warn: could not replace $f"
        fi
      done
      # lock every owner file that names us including the ones a former run already patched
      for f in OWNERFILES; do
        [ -f "$f" ] && grep -q "$ADMIN" "$f" || continue
        chattr +i "$f" 2>/dev/null
        case "$(lsattr "$f" 2>/dev/null | cut -d' ' -f1)" in
          *i*) echo "locked $f" ;;
          *) echo "warn: $f is not immutable, the boot copy will put the stock owner back" ;;
        esac
      done
      echo "device owner files ready: 1"
    else
      for f in $se_ready; do rm -f "$f.senew"; done
      echo "warn: owner file ok=$se_owner admin record ok=$se_admin, need both so nothing was changed"
      echo "device owner files ready: 0"
    fi
  else
    echo "warn: $PKG is not installed, device owner files left alone"
    echo "device owner files ready: 0"
  fi
'''

# copies the owner files and the stock templates to where adb can pull them. changes nothing
PAYLOAD_PROBE = r'''
  for f in OWNERFILES /system/etc/stargate/device_owner_2.xml /system/etc/stargate/device_admins.xml; do
    [ -f "$f" ] || continue
    out="TMPDIR/se_probe$(echo "$f" | tr / _)"
    cp "$f" "$out" && chmod 644 "$out" && echo "copied $f"
  done
  ls -lZ /data/system/ /system/etc/stargate/ > TMPDIR/se_probe_ls.txt 2>&1
  lsattr /data/system/ >> TMPDIR/se_probe_ls.txt 2>&1
  chmod 644 TMPDIR/se_probe_ls.txt
'''

# unlocks the owner files and puts the saved stock copies back. the boot copy restores the rest
PAYLOAD_RESTORE = r'''
  for f in OWNERFILES; do
    [ -f "$f" ] || [ -f "$f.sestock" ] || continue
    chattr -i "$f" 2>/dev/null
    if [ -f "$f.sestock" ]; then
      cp "$f.sestock" "$f.senew" && chown system:system "$f.senew" && chmod 0600 "$f.senew" \
        && mv -f "$f.senew" "$f" && rm -f "$f.sestock" && echo "restored $f"
      restorecon "$f" 2>/dev/null
    else
      echo "unlocked $f"
    fi
  done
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


def parse_manifest(raw):
    try:
        m = json.loads(raw) if raw else None
    except ValueError:
        m = None
    return m if isinstance(m, dict) else {}


def installed_version(adb):
    out = adb.sh("dumpsys package %s | grep versionName" % STOCK)
    m = re.search(r"versionName=(\S+)", out)
    return m.group(1) if m else None


def same_version(manifest_version, inst_ver):
    if not manifest_version or not inst_ver:
        return False
    mv, iv = str(manifest_version), str(inst_ver)
    return mv == iv or iv.startswith(mv + "-")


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


def resolve_manifest(adb, official_raw, inst_ver, build_id_override, version_override):
    # the swap can land before or after the stock script reads manifest.json so ours has to pass the same
    # checks as the real one. the name must be WallDisplayV2 and the build_id should be the installed one
    # since the script writes it to /cache/.last_update. a wrong one shows as UPDATE_INCOMPATIBLE (#85)
    official = parse_manifest(official_raw)
    if not (version_override or build_id_override) and same_version(official.get("version"), inst_ver) \
            and official.get("name") and official.get("build_id"):
        # a genuine manifest for the installed version is the exact format
        return official_raw, "official zip, version %s matches installed" % inst_ver
    m = dict(official)
    m.setdefault("name", FW_NAME)
    ver = version_override or inst_ver
    bid = build_id_override or detect_build_id(adb)
    source = "command line" if (version_override and build_id_override) else "best effort detection"
    if source != "command line":
        warn("could not confirm the payload manifest against the installed firmware. if the updater reports "
             "UPDATE_INCOMPATIBLE read the exact values with `adb shell dumpsys package %s | grep versionName` "
             "and the manifest.json of the installed firmware zip, then pass --version and --build-id" % STOCK)
    m["version"] = ver or str(m.get("version") or "0.0.0")
    m["build_id"] = bid or str(m.get("build_id") or "")
    return json.dumps(m, separators=(",", ":")), source


def build_payload(manifest, out_zip, mode="install", set_owner=True):
    # manifest is the exact json string the updater reads from the zip
    body = {
        "install": PAYLOAD_INSTALL + (PAYLOAD_OWNER if set_owner else ""),
        "probe": PAYLOAD_PROBE,
        "restore": PAYLOAD_RESTORE,
    }[mode]
    # the parent script writes VERSION to /cache/.last_update once we return. pin it to our build_id so
    # the result is the same whichever side of its manifest read the swap landed on
    build_id = str(parse_manifest(manifest).get("build_id") or "")
    version_line = "VERSION='%s'" % build_id if re.fullmatch(r"[A-Za-z0-9._/+-]+", build_id) else ""
    script = (PAYLOAD_HEAD + body + PAYLOAD_TAIL)
    script = (script
              .replace("VERSIONLINE", version_line)
              .replace("OWNERFILES", " ".join(OWNER_FILES))
              .replace("TMPDIR", TMP)
              .replace("PKGNAME", PKG)
              .replace("ADMINCOMP", ADMIN)
              .replace("STOCKRE", STOCK.replace(".", r"\."))
              .replace("STOCKPKG", STOCK)
              .replace("PORTNUM", str(ADB_TCP_PORT)))
    script = script.replace("\r\n", "\n").replace("\r", "\n")
    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("manifest.json", manifest)
        z.writestr("META-INF/com/google/android/updater-script", script)
    return script


# the swap only fires on a verification line that comes after the arm marker of this run. a stale line
# from an earlier attempt can then never swap early and the marker proves logcat reaches the loop
WATCHER = '''#!/system/bin/sh
armed=0
logcat -s LOGTAG | while read line; do
  case "$line" in
    *"Verification result: 1"*)
      [ $armed = 1 ] || continue
      mv TMPDIR/payload.zip TMPDIR/official.zip
      echo SWAPPED > TMPDIR/se_swap.log
      exit 0 ;;
    *"ARMMARK"*)
      armed=1
      echo ARMMARK > TMPDIR/se_armed.log ;;
  esac
done
'''


def stock_log(adb):
    # what check_stargate_update.sh said so far
    return adb.sh("logcat -d -s %s" % LOG_TAG)


def stock_script_running(adb):
    # the brackets keep the pattern from matching the shell that carries it
    return bool(adb.sh("pgrep -f 'check_stargate_update[.]sh'"))


def stop_watcher(adb):
    adb.sh("pkill -f 'watcher[.]sh' 2>/dev/null; pkill -f 'logcat -s %s[y]' 2>/dev/null" % LOG_TAG[:-1])


def disarm(adb):
    # with both zips gone the stock script has nothing left to install even if it gets going later
    stop_watcher(adb)
    swapped = "SWAPPED" in adb.sh("cat %s/se_swap.log 2>/dev/null" % TMP)
    if not swapped:
        adb.sh("rm -f %s/official.zip %s/payload.zip" % (TMP, TMP))
        adb.sh("setprop cloud.shelly.update_arrived ''")
    return swapped


def ensure_stargate_running(adb):
    # stargate answers the CHECK_FILE_SIGNATURE broadcast. without it the stock script waits forever (#85)
    # in kiosk lock task the start is refused with code 101 which is harmless as long as the process lives
    adb.sh("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
    deadline = time.time() + 15
    while time.time() < deadline:
        if adb.sh("pidof %s" % STOCK):
            return
        time.sleep(1)
    die("stargate (%s) is not running so nothing would verify the zip. nothing was triggered. "
        "reboot the display and run this again right after boot" % STOCK)


def fail_unconfirmed(adb, what):
    # root never showed up after a swap. never reboot here since the stock updater may be flashing for real
    lines = stock_log(adb)
    if lines:
        print(lines, file=sys.stderr)
    if re.search(r"Refusing to install|Signature mismatch|Verification result: [^1]", lines):
        die(what + ". the stock updater refused the zip (see its log above) so nothing was installed. "
            "check --version and --build-id, reboot the display and try again")
    die(what + ". the swap may have come too late, in which case the stock updater is installing the "
        "official zip right now. DO NOT unplug or reboot the display. give it ten minutes, let it "
        "reboot on its own, then check the firmware version before trying again")


def run_root_payload(adb, official_zip, manifest, mode, set_owner=True):
    """wins the race and runs the payload as root. returns the payload log. never reboots"""
    if stock_script_running(adb):
        die("an earlier update check is still running on the display. reboot it and try again")

    work = tempfile.mkdtemp(prefix="se-gen2-")
    payload = os.path.join(work, "payload.zip")
    watcher = os.path.join(work, "watcher.sh")
    mark = "SE_ARM_%d_%d" % (os.getpid(), int(time.time()))
    build_payload(manifest, payload, mode, set_owner)
    with open(watcher, "w", newline="\n") as f:
        f.write(WATCHER.replace("TMPDIR", TMP).replace("LOGTAG", LOG_TAG).replace("ARMMARK", mark))

    log("pushing the payload, the official zip and the watcher")
    stop_watcher(adb)
    adb.sh("rm -f %s/se_swap.log %s/se_armed.log %s/se_payload.log %s/se_probe_*" % (TMP, TMP, TMP, TMP))
    adb.push(payload, TMP + "/payload.zip")
    adb.push(official_zip, TMP + "/official.zip")
    adb.push(watcher, TMP + "/watcher.sh")
    adb.sh("chmod 755 %s/watcher.sh" % TMP)

    ensure_stargate_running(adb)

    log("arming the watcher")
    adb.sh("logcat -c -b all")
    # the watcher must be started exactly like this or it dies when the adb shell exits (see #85)
    adb.sh("/system/bin/sh -c '%s/watcher.sh >%s/watcher.out 2>&1 &'" % (TMP, TMP))
    # a trigger with no live watcher installs the real firmware so prove the whole chain first
    armed = False
    deadline = time.time() + 15
    while time.time() < deadline and not armed:
        adb.sh("log -p E -t %s %s" % (LOG_TAG, mark))
        time.sleep(1)
        armed = mark in adb.sh("cat %s/se_armed.log 2>/dev/null" % TMP)
    if not armed:
        disarm(adb)
        die("the watcher did not come up (see %s/watcher.out on the display). nothing was triggered" % TMP)

    log("triggering the update check, waiting for the swap (up to %ds)" % SWAP_TIMEOUT)
    adb.sh("setprop cloud.shelly.update_arrived %s/official.zip" % TMP)
    swapped = False
    deadline = time.time() + SWAP_TIMEOUT
    while time.time() < deadline:
        if "SWAPPED" in adb.sh("cat %s/se_swap.log 2>/dev/null" % TMP):
            swapped = True
            break
        time.sleep(1)
    if not swapped:
        swapped = disarm(adb)
    if not swapped:
        lines = stock_log(adb)
        if "Verification result: 1" in lines:
            print(lines, file=sys.stderr)
            die("the zip was verified but the watcher did not swap it. the stock updater may be installing "
                "the official zip right now. DO NOT unplug or reboot the display for ten minutes")
        die("the swap never happened and the zips are removed again, so nothing can install. stargate did "
            "not verify the zip in time. the stock script is still waiting, reboot the display to clear it "
            "and try again right after boot")

    log("swap won, waiting for root")
    payload_log = ""
    deadline = time.time() + ROOT_TIMEOUT
    while time.time() < deadline and "uid=0" not in payload_log:
        time.sleep(1)
        payload_log = adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP)
    stop_watcher(adb)
    if "uid=0" not in payload_log:
        fail_unconfirmed(adb, "the swap was reported but the payload never ran as root")

    # root is confirmed so our script is the one running. let it finish as a reboot now would cut pm install short
    log("root confirmed, waiting for the payload to finish (up to %ds)" % PAYLOAD_TIMEOUT)
    deadline = time.time() + PAYLOAD_TIMEOUT
    while time.time() < deadline and "payload done" not in payload_log:
        time.sleep(2)
        payload_log = adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP)
    print(payload_log)
    if "payload done" not in payload_log:
        die("the payload did not finish within %ds. not rebooting. see %s/se_payload.log on the display"
            % (PAYLOAD_TIMEOUT, TMP))
    # the stock script removes the zip and clears the trigger on its way out
    deadline = time.time() + 20
    while time.time() < deadline and stock_script_running(adb):
        time.sleep(1)
    adb.sh("rm -f %s/watcher.sh %s/watcher.out %s/se_swap.log %s/se_armed.log %s/payload.zip %s/official.zip"
           % (TMP, TMP, TMP, TMP, TMP, TMP))
    return payload_log


def prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change):
    """checks everything that can be checked before the display is touched. returns the payload manifest"""
    if not official_zip:
        die("gen2 needs a genuine signed firmware zip. pass --official-zip <fw.zip> "
            "(a real shelly firmware for this model, used only to pass signature verification)")
    if not os.path.isfile(official_zip):
        die("official zip not found: " + official_zip)
    if not zipfile.is_zipfile(official_zip):
        die("official zip is not a zip file: " + official_zip)
    if not stock_update_route_ready(adb):
        die("stargate (%s) must be installed and enabled for the update root route. "
            "if it is hidden run: adb shell pm unhide %s" % (STOCK, STOCK))
    inst_ver = installed_version(adb)
    official_raw = read_zip_manifest(official_zip)
    official_ver = parse_manifest(official_raw).get("version")
    log("installed stock version: %s, official zip version: %s" % (inst_ver or "unknown", official_ver or "unknown"))
    if not same_version(official_ver, inst_ver):
        msg = ("the official zip is firmware %s but the display runs %s. if the swap loses the race the "
               "stock updater installs that zip for real" % (official_ver or "unknown", inst_ver or "unknown"))
        if not allow_firmware_change:
            die(msg + ". use the zip of the installed version, or pass --allow-firmware-change to accept that")
        warn(msg)
    manifest, source = resolve_manifest(adb, official_raw, inst_ver, build_id_override, version_override)
    log("payload manifest (%s): %s" % (source, manifest))
    return manifest


def install_gen2(adb, apk, official_zip, set_device_owner, version_override, build_id_override,
                 allow_firmware_change):
    manifest = prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change)
    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    adb.push(apk, TMP + "/ShellyElevateV2.apk")
    payload_log = run_root_payload(adb, official_zip, manifest, "install", set_device_owner)
    if "pm install rc=0" not in payload_log:
        die("pm install failed as root (log above). the device owner files were not touched and the display was not rebooted")
    owner_ready = "device owner files ready: 1" in payload_log
    if set_device_owner and not owner_ready:
        warn("the app is installed but the device owner files were not changed (log above). "
             "run with --probe and look at the stock xml files")

    reboot_and_wait(adb)
    if not installed(adb):
        die("%s is not installed after reboot" % PKG)
    adb.sh("rm -f %s/ShellyElevateV2.apk" % TMP)
    grant_permissions(adb, sdk)
    enable_adb_wifi(adb)
    if set_device_owner:
        owner = adb.sh("dumpsys device_policy | grep -i -A3 'Device Owner'")
        if PKG in owner:
            log("device owner is now %s" % ADMIN)
        elif owner_ready:
            warn("the owner files were patched but android does not report %s as device owner:\n%s\n"
                 "undo with --restore-owner" % (PKG, owner or "(no device owner reported)"))
    log("gen2 install done")


def probe_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change, out_dir):
    manifest = prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change)
    run_root_payload(adb, official_zip, manifest, "probe")
    os.makedirs(out_dir, exist_ok=True)
    names = [n for n in adb.sh("ls %s" % TMP).split() if n.startswith("se_probe")]
    for n in names:
        adb.run("pull", "%s/%s" % (TMP, n), os.path.join(out_dir, n), check=True)
    adb.sh("rm -f %s/se_probe*" % TMP)
    dump = adb.sh("dumpsys device_policy")
    with open(os.path.join(out_dir, "dumpsys_device_policy.txt"), "w", newline="\n") as f:
        f.write(dump + "\n")
    log("probe done, %d files in %s. nothing on the display was changed" % (len(names) + 1, out_dir))


def restore_owner_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change):
    manifest = prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change)
    run_root_payload(adb, official_zip, manifest, "restore")
    reboot_and_wait(adb)
    log("device owner after restore: %s"
        % (adb.sh("dumpsys device_policy | grep -i -A3 'Device Owner'") or "(none reported)"))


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
    ap = argparse.ArgumentParser(description="install ShellyElevate over adb (does not join wifi)")
    ap.add_argument("apk", nargs="?", help="the ShellyElevate apk to install")
    ap.add_argument("--method", choices=["auto", "gen1", "gen2"], default="auto")
    ap.add_argument("--official-zip", help="gen2: a genuine signed shelly firmware zip, best the installed version")
    ap.add_argument("--serial", help="adb serial if several devices are attached")
    ap.add_argument("--no-device-owner", action="store_true",
                    help="gen2: install the app but leave the device owner files alone")
    ap.add_argument("--allow-firmware-change", action="store_true",
                    help="gen2: accept an official zip of another firmware version. a lost race installs it")
    ap.add_argument("--version", help="gen2: installed firmware version for the payload manifest, auto by default")
    ap.add_argument("--build-id", dest="build_id",
                    help="gen2: installed firmware build_id for the payload manifest, auto by default")
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--probe", action="store_true",
                      help="gen2: change nothing, copy the stock device owner xml files off the display")
    mode.add_argument("--restore-owner", action="store_true",
                      help="gen2: unlock the device owner files, put the stock ones back and reboot")
    ap.add_argument("--probe-dir", default="se-probe", help="where --probe saves the files (default se-probe)")
    args = ap.parse_args()

    special = args.probe or args.restore_owner
    if special and args.method == "gen1":
        die("--probe and --restore-owner are gen2 only")
    if not special:
        if not args.apk:
            ap.error("the apk is required")
        if not os.path.isfile(args.apk):
            die("apk not found: " + args.apk)

    adb = Adb(args.serial)
    adb.wait()

    method = args.method
    if method == "auto":
        method = detect_method(adb)
        if special and method == "gen1":
            die("--probe and --restore-owner are gen2 only, this display has adb root")
    elif method == "gen1":
        if not try_root(adb):
            die("forced gen1 but adb root is refused on this device")
    else:
        try_root(adb)  # harmless, leaves adbd as is on gen2

    gen2_args = (args.official_zip, args.version, args.build_id, args.allow_firmware_change)
    if args.probe:
        probe_gen2(adb, *gen2_args, args.probe_dir)
        return
    if args.restore_owner:
        restore_owner_gen2(adb, *gen2_args)
        return

    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    if method == "gen1":
        install_gen1(adb, args.apk, sdk)
    else:
        install_gen2(adb, args.apk, args.official_zip, not args.no_device_owner, args.version, args.build_id,
                     args.allow_firmware_change)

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
