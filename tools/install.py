#!/usr/bin/env python3
"""
installs ShellyElevate over adb. picks the install method from the device itself

  gen1 (legacy MT6580 userdebug, Stargate/Atlantis): adb root works so the apk goes straight
        into /system/priv-app, same as tools/install-privapp.sh
  gen2 (modern production user builds, X2/XL/U1/X2i/X1i/D1): adb root is refused. root comes from
        the Mali Bifrost GPU driver on the Rockchip kernel (a page-cache write, no signed firmware
        zip needed). the app is installed with pm. making it the device owner is optional (--device-owner)

this roots real devices and has no warranty. use it only on displays you own. it is still unofficial and has not been tested on
every model. a display that no longer boots can only be recovered by wiping it (fastboot -w)

usage:
    install.py <apk>                               auto detect and install
    install.py <apk> --method gen1|gen2|auto        force a path (default auto)
    install.py <apk> --device-owner                gen2: also make ShellyElevate the device owner
    install.py --probe                             gen2: copy the stock device owner files off the
                                                   display so they can be checked (changes no files)
    install.py --restore-owner                     gen2: undo the device owner swap and reboot

note to Shelly / Allterco: this uses a Rockchip Mali GPU kernel bug so the owner of a display can
run their own software on hardware they already own (right to repair). please do not close it with
a kernel or SELinux update without giving owners an official, supported unlock first. this is local
control only, not a remote attack: the stock cloud and backup holes are deliberately not used.

keep tools/se_mali_root next to install.py (the stripped arm64 helper). it works on the shared
Rockchip 4.19 / Mali Bifrost g7p1 kernel of the gen2 models. nothing is written to the system
partition on disk: the helper runs the payload as root through the page cache of
check_stargate_update.sh and restores it afterwards.

device owner on gen2 is set by editing /data/system/device_owner_2.xml (and the unused
device_admins.xml when it names stargate) as root and locking them with chattr +i so the stargate.rc
boot copy cannot put the stock owner back. android itself then makes the app an active admin
(dpm set-active-admin). device_policies.xml stays android's own. it only takes effect after the
reboot. the app cannot be uninstalled until --restore-owner has run, which puts the stock owner
files back and removes the active admin record of the app

joining a wifi network is not done here and there is no option for it. this tool only switches
adb over wifi on, the display must already be on a network for that to be of use. to join wifi
use tools/install-privapp.sh (gen1) or tools/uart-setup.py

requires: adb on PATH, python 3.8+ (standard library only), tools/se_mali_root next to this file
"""

import argparse
import base64
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import traceback
import zipfile

PKG = "me.rapierxbox.shellyelevatev2"
ADMIN = PKG + "/.ShellyDeviceAdminReceiver"
PRIV_DIR = "/system/priv-app/ShellyElevateV2"
PRIV_APK = PRIV_DIR + "/ShellyElevateV2.apk"
TMP = "/data/local/tmp"
STOCK = "cloud.shelly.stargate"
ADB_TCP_PORT = 5555
BOOT_TIMEOUT = 300
PAYLOAD_TIMEOUT = 300
ADMIN_FULL = PKG + "/" + PKG + ".ShellyDeviceAdminReceiver"
OWNER_FILE = "/data/system/device_owner_2.xml"
SWAP_FILES = (OWNER_FILE, "/data/system/device_admins.xml")
POLICY_FILE = "/data/system/device_policies.xml"
OWNER_FILES = SWAP_FILES + (POLICY_FILE, "/data/system/users/0/device_policies.xml")
RECEIVER_CLASS = b"ShellyDeviceAdminReceiver"
PAYLOAD_APK = TMP + "/ShellyElevateV2.apk"
PAYLOAD_LOG = TMP + "/se_payload.log"
STOCK_UPDATER = "/system/bin/check_stargate_update.sh"
MALI_BIN = TMP + "/se_mali_root"
MALI_SCRIPT = TMP + "/se_root.sh"
MALI_RC = TMP + "/se_root.rc"
MALI_OUT = TMP + "/se_root.log"
MALI_BIN_LOCAL = os.path.join(os.path.dirname(os.path.abspath(__file__)), "se_mali_root")
MALI_CLEAN = "rm -f %s %s %s %s %s; true" % (MALI_RC, MALI_OUT, PAYLOAD_LOG, MALI_BIN, MALI_SCRIPT)
MALI_PREPARE = "chmod 755 %s; chmod 644 %s; true" % (MALI_BIN, MALI_SCRIPT)
MALI_CLEANUP = "rm -f %s %s %s %s; true" % (MALI_BIN, MALI_SCRIPT, MALI_RC, PAYLOAD_APK)

STATE = {"phase": "idle", "adb": None}


def die(msg):
    print("error: " + msg, file=sys.stderr)
    sys.exit(1)


def log(msg):
    print("[*] " + msg, flush=True)


def warn(msg):
    print("warning: " + msg, file=sys.stderr, flush=True)


# where a run is so a ctrl+c or an adb error can tell the user what is safe to do
#   idle         nothing on the display waits on this run
#   armed        (watcher) the zips and the watcher are on the display and the trigger may be set
#   rooted       (watcher) the swap happened and the payload runs as root
#   forge-armed  (forge) stargate is hidden and the stock updater may have been triggered
#   forge-rooted (forge) the forged verify passed and the payload runs as root
STATE = {"phase": "idle", "adb": None}


def wait_for(what, timeout, check, poll=1.0):
    """polls check until it returns something truthy or the timeout passes. says so every 10s"""
    start = time.time()
    note = start + 10
    while True:
        value = check()
        now = time.time()
        if value or now - start >= timeout:
            return value
        if now >= note:
            log("still waiting for %s (%ds of %ds)" % (what, now - start, timeout))
            note += 10
        time.sleep(poll)


class Adb:
    def __init__(self, serial=None):
        self.base = ["adb"] + (["-s", serial] if serial else [])

    def run(self, *args, check=False, timeout=120):
        # adb and the stock log speak utf-8 whatever the windows codepage is so never let decoding throw
        p = subprocess.run(self.base + list(args), capture_output=True, encoding="utf-8", errors="replace",
                           timeout=timeout)
        if check and p.returncode != 0:
            die("adb " + " ".join(args) + " failed: " + (p.stderr or p.stdout).strip())
        return p

    def sh(self, cmd, timeout=120):
        # one shell line, cr stripped so prompts and pty newlines do not confuse callers
        p = self.run("shell", cmd, timeout=timeout)
        return (p.stdout or "").replace("\r", "").strip()

    def push(self, local, remote, check=True):
        # a firmware zip is hundreds of MB so allow a slow link about 1 MB/s
        timeout = 120 + os.path.getsize(local) // 1000000
        return self.run("push", local, remote, check=check, timeout=timeout)

    def getprop(self, name):
        return self.sh("getprop " + name)

    def wait(self):
        try:
            self.run("wait-for-device", timeout=BOOT_TIMEOUT)
        except subprocess.TimeoutExpired:
            die("no device showed up on adb within %ds. check the usb cable or run adb connect <ip>:%d"
                % (BOOT_TIMEOUT, ADB_TCP_PORT))


def check_adb(serial):
    """dies with a clear message when adb is missing or the device choice is unclear"""
    if not shutil.which("adb"):
        die("adb was not found. install the android platform tools and put adb on your PATH")
    out = subprocess.run(["adb", "devices"], capture_output=True, encoding="utf-8", errors="replace",
                         timeout=30).stdout or ""
    rows = [line.split() for line in out.replace("\r", "").splitlines()[1:] if line.strip()]
    ready = [r[0] for r in rows if len(r) > 1 and r[1] == "device"]
    unauthorized = [r[0] for r in rows if len(r) > 1 and r[1] == "unauthorized"]
    if serial:
        if serial in unauthorized:
            die("%s has not allowed this computer yet. allow usb debugging on it and run this again" % serial)
        return
    if len(ready) > 1:
        die("several devices are attached (%s). pass --serial with the one to install on" % ", ".join(ready))
    if not ready and unauthorized:
        die("%s has not allowed this computer yet. allow usb debugging on it and run this again"
            % ", ".join(unauthorized))
    if not ready:
        log("waiting for a device on adb. plug in usb or run adb connect <ip>:%d" % ADB_TCP_PORT)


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
    log("adb root refused -> gen2 (modern) install via the Mali helper")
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
        if ("package:%s" % STOCK) not in adb.sh("pm list packages -d %s" % STOCK):
            warn("could not disable %s. it may come back to the front after the reboot" % STOCK)



# --------------------------------------------------------------------------- gen2 root payload
# payload_script() assembles the pieces below into one shell script that runs as uid 0 on the
# display. they are plain templates, not f-strings: the script is sourced verbatim as root, so the
# UPPERCASE tokens (PKGNAME, TMPDIR, OWNERFILES, STOCKRE ...) are filled in by a single str.replace
# pass in payload_script() instead of being interpolated here. se_ prefixes avoid clashing with the
# stock updater's own shell variables when it sources the payload.
PAYLOAD_HEAD = r'''#!/system/bin/sh
# root payload, runs as uid 0: installs the app and optionally swaps the device owner. owner only, reversible.
se_umask=$(umask)
umask 022
{
  echo "payload uid: $(id)"
  se_pkg=PKGNAME
  se_admin=ADMINCOMP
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
  se_rc=$?
  echo "pm install rc=$se_rc"

  settings put global development_settings_enabled 1
  settings put global adb_enabled 1
  settings put global adb_wifi_enabled 1
  setprop persist.adb.tcp.port PORTNUM
'''

# makes ShellyElevate the device owner by cloning the stock owner files and swapping the identity
# cloning keeps the exact on disk format of this firmware version which is safer than hand writing xml
# android 11 reads the owner from device_owner_2.xml only. stargate.rc copies it and device_admins.xml from
# /system/etc/stargate on every boot so both are patched and locked. device_admins.xml is a leftover android 11
# does not read so a failure there does not block. device_policies.xml is android's own and never touched
# only the admin component (written in full form like android does) and package= change
# all or nothing for the owner file: patched into a copy and checked then backed up and the lock tested
# before anything is replaced. a failure while replacing or locking it puts every stock copy back
# after the swap dpm makes the app an active admin. stock runs its owner without one so a failure only warns
# it only runs when pm install worked and the installed app really has the admin receiver
# variables carry an se_ prefix since the stock script sources this file and shares its variables
PAYLOAD_OWNER = r'''
  se_names_stock() { grep -q -e "STOCKPKG/" -e "package=\"STOCKPKG\"" "$1"; }
  se_rollback() {
    for se_f in SWAPFILES; do
      [ -f "$se_f.sestock" ] || continue
      chattr -i "$se_f" 2>/dev/null
      if cp -p "$se_f.sestock" "$se_f.senew" && chown system:system "$se_f.senew" && chmod 0600 "$se_f.senew" \
          && mv -f "$se_f.senew" "$se_f"; then
        restorecon "$se_f" 2>/dev/null
        echo "rolled back $se_f"
      else
        echo "warn: could not roll back $se_f"
      fi
    done
  }
  if [ "$se_rc" != 0 ]; then
    echo "warn: pm install failed, device owner files left alone"
    echo "device owner files ready: 0"
  elif ! dumpsys package "$se_pkg" 2>/dev/null | grep -q "ShellyDeviceAdminReceiver"; then
    echo "warn: the installed app has no ShellyDeviceAdminReceiver, device owner files left alone"
    echo "device owner files ready: 0"
  else
    se_full=ADMINFULL
    se_ready=""
    se_made=""
    se_owner=0
    se_fail=0
    se_touched=0
    for se_f in SWAPFILES; do
      [ -f "$se_f" ] || continue
      if grep -q "PKGNAME/" "$se_f" && ! se_names_stock "$se_f"; then
        echo "$se_f already names $se_pkg"
        [ "$se_f" = OWNERFILE ] && se_owner=1
        continue
      fi
      se_names_stock "$se_f" || continue
      rm -f "$se_f.senew"
      # the component in full form like android writes it then package=
      sed -e "s#STOCKRE/[^\"]*#$se_full#g" -e "s#package=\"STOCKRE\"#package=\"$se_pkg\"#g" "$se_f" > "$se_f.senew"
      if [ -s "$se_f.senew" ] && ! se_names_stock "$se_f.senew" && grep -q "\"$se_full\"" "$se_f.senew" \
          && [ "$(wc -l < "$se_f")" = "$(wc -l < "$se_f.senew")" ]; then
        se_ready="$se_ready $se_f"
        [ "$se_f" = OWNERFILE ] && se_owner=1
      elif [ "$se_f" = OWNERFILE ]; then
        echo "warn: $se_f did not patch cleanly"
        se_fail=1
      else
        echo "warn: $se_f did not patch cleanly, left as it is"
        rm -f "$se_f.senew"
      fi
    done
    [ $se_owner = 1 ] || se_fail=1
    # keep the first stock copy of every file for the restore. no backup of the owner file means no swap
    if [ $se_fail = 0 ]; then
      se_keep=""
      for se_f in $se_ready; do
        if [ -f "$se_f.sestock" ]; then
          se_keep="$se_keep $se_f"
        elif cp -p "$se_f" "$se_f.sestock"; then
          se_keep="$se_keep $se_f"
          se_made="$se_made $se_f"
        elif [ "$se_f" = OWNERFILE ]; then
          echo "warn: could not back up $se_f"
          rm -f "$se_f.sestock"
          se_fail=1
        else
          echo "warn: could not back up $se_f, left as it is"
          rm -f "$se_f.sestock" "$se_f.senew"
        fi
      done
      se_ready=$se_keep
    fi
    # without a working lock the boot copy would bring back the stock owner so prove it first
    if [ $se_fail = 0 ]; then
      se_t=/data/system/.se_locktest
      rm -f "$se_t"
      echo test > "$se_t" && chattr +i "$se_t" 2>/dev/null
      case "$(lsattr "$se_t" 2>/dev/null | cut -d' ' -f1)" in
        *i*) ;;
        *) echo "warn: chattr +i does not work on /data/system"; se_fail=1 ;;
      esac
      chattr -i "$se_t" 2>/dev/null
      rm -f "$se_t"
    fi
    if [ $se_fail = 0 ]; then
      for se_f in $se_ready; do
        chattr -i "$se_f" 2>/dev/null
        se_touched=1
        if chown system:system "$se_f.senew" && chmod 0600 "$se_f.senew" && mv -f "$se_f.senew" "$se_f"; then
          restorecon "$se_f" 2>/dev/null
          echo "patched $se_f"
        elif [ "$se_f" = OWNERFILE ]; then
          echo "warn: could not replace $se_f"
          se_fail=1
          break
        else
          echo "warn: could not replace $se_f, left as it is"
        fi
      done
    fi
    # lock every swap file that names us including the ones a former run already patched
    if [ $se_fail = 0 ]; then
      for se_f in SWAPFILES; do
        [ -f "$se_f" ] && grep -q "PKGNAME/" "$se_f" || continue
        chattr +i "$se_f" 2>/dev/null
        case "$(lsattr "$se_f" 2>/dev/null | cut -d' ' -f1)" in
          *i*) echo "locked $se_f" ;;
          *)
            if [ "$se_f" = OWNERFILE ]; then
              echo "warn: could not lock $se_f"
              se_fail=1
              break
            fi
            echo "warn: could not lock $se_f, the boot copy puts the stock one back" ;;
        esac
      done
    fi
    for se_f in SWAPFILES; do rm -f "$se_f.senew"; done
    if [ $se_fail = 0 ]; then
      # android records the active admin itself. dpm can exit 0 on an error so read its output
      se_out=$(dpm set-active-admin --user 0 "$se_admin" 2>&1)
      echo "$se_out"
      case "$se_out" in
        *Success*) echo "active admin set" ;;
        *) echo "warn: dpm set-active-admin failed, the owner works without it like on stock" ;;
      esac
      echo "device owner files ready: 1"
    else
      echo "warn: owner file ok=$se_owner, the swap needs it and no failure"
      # anything already replaced goes back so the display never boots with a mixed owner
      if [ $se_touched = 1 ]; then
        se_rollback
      else
        for se_f in $se_made; do rm -f "$se_f.sestock"; done
      fi
      echo "device owner files ready: 0"
    fi
  fi
'''

# copies the owner files, the stock templates and the stock update scripts to where adb can pull them
PAYLOAD_PROBE = r'''
  for se_f in OWNERFILES /system/etc/stargate/device_owner_2.xml /system/etc/stargate/device_admins.xml \
      /system/bin/check_stargate_update.sh /system/etc/init/*stargate*; do
    [ -f "$se_f" ] || continue
    se_out="TMPDIR/se_probe$(echo "$se_f" | tr / _)"
    cp "$se_f" "$se_out" && chmod 644 "$se_out" && echo "copied $se_f"
  done
  ls -lZ /data/system/ /system/etc/stargate/ > TMPDIR/se_probe_ls.txt 2>&1
  lsattr /data/system/ >> TMPDIR/se_probe_ls.txt 2>&1
  chmod 644 TMPDIR/se_probe_ls.txt
'''

# unlocks the owner files and puts the saved stock copies back. the boot copy restores the rest
# then drops the active admin record of the app from device_policies.xml so pm uninstall works again
PAYLOAD_RESTORE = r'''
  # unlocks every file an older run may have locked and puts the saved stock copies back
  for se_f in OWNERFILES; do
    [ -f "$se_f" ] || [ -f "$se_f.sestock" ] || continue
    chattr -i "$se_f" 2>/dev/null
    if [ -f "$se_f.sestock" ]; then
      cp "$se_f.sestock" "$se_f.senew" && chown system:system "$se_f.senew" && chmod 0600 "$se_f.senew" \
        && mv -f "$se_f.senew" "$se_f" && rm -f "$se_f.sestock" && echo "restored $se_f"
      restorecon "$se_f" 2>/dev/null
    else
      echo "unlocked $se_f"
    fi
  done
  # dpm cannot remove a non test admin and pm uninstall then fails so drop our admin record here
  se_p=POLICYFILE
  se_name="PKGRE/[^\"]*ShellyDeviceAdminReceiver\""
  se_sedname="<admin name=\"PKGRE\/[^\"]*ShellyDeviceAdminReceiver\""
  if [ -f "$se_p" ] && grep -q "<admin name=\"$se_name" "$se_p"; then
    rm -f "$se_p.senew"
    if cp -p "$se_p" "$se_p.sebak" \
        && sed -e "/$se_sedname[^>]*\/>/d" -e "/$se_sedname/,/<\/admin>/d" "$se_p" > "$se_p.senew" \
        && [ -s "$se_p.senew" ] && grep -q "<policies" "$se_p.senew" && grep -q "</policies>" "$se_p.senew" \
        && [ "$(head -n 1 "$se_p")" = "$(head -n 1 "$se_p.senew")" ] \
        && [ "$(tail -n 1 "$se_p")" = "$(tail -n 1 "$se_p.senew")" ] \
        && ! grep -q "$se_name" "$se_p.senew" \
        && chown system:system "$se_p.senew" && chmod 0600 "$se_p.senew" && mv -f "$se_p.senew" "$se_p"; then
      restorecon "$se_p" 2>/dev/null
      echo "removed the active admin record of $se_pkg from $se_p"
    else
      rm -f "$se_p.senew"
      echo "warn: could not remove the active admin record of $se_pkg from $se_p, left as it is"
    fi
  else
    echo "no active admin record of $se_pkg in $se_p"
  fi
'''



# the assembled payload is base64 packed before it is pushed: NOTICE_HEADER writes the blob to a
# temp file, NOTICE_FOOTER decodes it, runs it and removes both temp files. this only keeps the
# pushed script compact and quiet in logs. obfuscated_script() wraps a payload_script() result.
NOTICE_HEADER = """#!/system/bin/sh
# ShellyElevate root payload, base64 packed below. it lets the owner of this display install and run
# their own software on hardware they own (right to repair). reversible with install.py --restore-owner.
# note to Shelly / Allterco: please give owners an official unlock instead of closing this route.
umask 022
se_obf_bin="/data/local/tmp/.se_mali_obf_$$.b64"
se_obf_sh="/data/local/tmp/.se_mali_obf_$$.sh"
cat > "$se_obf_bin" <<'SE_OBFUSCATED_BLOB_END'
"""

NOTICE_FOOTER = """SE_OBFUSCATED_BLOB_END
/system/bin/base64 -d "$se_obf_bin" > "$se_obf_sh"
rm -f "$se_obf_bin"
/system/bin/sh "$se_obf_sh"
se_rc=$?
rm -f "$se_obf_sh"
exit $se_rc
"""


def obfuscated_script(script):
    """wrap the root payload in a base64 layer under a short header note"""
    blob = base64.b64encode(script.encode("utf-8")).decode("ascii")
    lines = "\n".join(blob[i:i + 76] for i in range(0, len(blob), 76))
    return NOTICE_HEADER + lines + "\n" + NOTICE_FOOTER


def payload_script(mode, set_owner=False):
    """the root payload run by /system/bin/sh as uid 0"""
    body = PAYLOAD_RESTORE if mode == "restore" else PAYLOAD_INSTALL + (PAYLOAD_OWNER if set_owner else "")
    if mode == "probe":
        body = PAYLOAD_PROBE
    script = (
        (PAYLOAD_HEAD + body + PAYLOAD_TAIL)
        .replace("VERSIONLINE", "")
        .replace("OWNERFILES", " ".join(OWNER_FILES))
        .replace("OWNERFILE", OWNER_FILE)
        .replace("SWAPFILES", " ".join(SWAP_FILES))
        .replace("POLICYFILE", POLICY_FILE)
        .replace("TMPDIR", TMP)
        .replace("PKGNAME", PKG)
        .replace("ADMINCOMP", ADMIN)
        .replace("ADMINFULL", ADMIN_FULL)
        .replace("PKGRE", PKG.replace(".", r"\."))
        .replace("STOCKRE", STOCK.replace(".", r"\."))
        .replace("STOCKPKG", STOCK)
        .replace("PORTNUM", str(ADB_TCP_PORT))
        .replace("ADBKEYLINE", "")
    )
    return script.replace("\r\n", "\n").replace("\r", "\n")


def root_script(mode, set_owner=False):
    """the packed root script pushed to the display"""
    return obfuscated_script(payload_script(mode, set_owner))


def require_mali(adb):
    """read-only preconditions for the gen2 Mali root helper"""
    if adb.sh("getenforce").strip().lower() != "permissive":
        die("SELinux is not permissive. the gen2 Mali route needs it; reboot the display and try again")
    if adb.sh("[ -c /dev/mali0 ] && [ -r /dev/mali0 ] && [ -w /dev/mali0 ] && echo yes || echo no").strip() != "yes":
        die("/dev/mali0 is missing or not readable/writable by the shell user. this model needs the "
            "Mali Bifrost driver (g7p1) on the Rockchip 4.19 kernel")
    if adb.sh("[ -f %s ] && echo yes || echo no" % STOCK_UPDATER).strip() != "yes":
        die("%s is missing" % STOCK_UPDATER)
    if not os.path.isfile(MALI_BIN_LOCAL):
        die("the helper %s is missing. keep tools/se_mali_root next to install.py" % MALI_BIN_LOCAL)


def stock_script_running(adb):
    return adb.sh("pgrep -f 'check_stargate_update[.]sh'")


def run_root_payload(adb, mode, set_owner=False):
    """run the root payload through the Mali page-cache helper. returns the payload log. never reboots"""
    require_mali(adb)
    if stock_script_running(adb):
        earlier = adb.sh("cat %s 2>/dev/null" % PAYLOAD_LOG)
        if "uid=0" in earlier and "payload done" not in earlier:
            die("an earlier run of ours is still installing as root. wait a minute and check "
                "adb shell cat %s" % PAYLOAD_LOG)
        die("an earlier stock update check is still running on the display. reboot it and try again")

    adb.sh(MALI_CLEAN)
    work = tempfile.mkdtemp(prefix="se-mali-")
    script_path = os.path.join(work, "se_root.sh")
    try:
        with open(script_path, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(root_script(mode, set_owner))
        log("pushing the root helper and payload")
        adb.push(MALI_BIN_LOCAL, MALI_BIN)
        adb.push(script_path, MALI_SCRIPT)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    STATE["phase"] = "armed"
    adb.sh(MALI_PREPARE)
    log("running the root helper (up to %ds)" % PAYLOAD_TIMEOUT)
    out = adb.sh("%s -w %d" % (MALI_BIN, PAYLOAD_TIMEOUT), timeout=PAYLOAD_TIMEOUT + 60)
    payload_log = adb.sh("cat %s 2>/dev/null" % PAYLOAD_LOG)
    if "uid=0" not in payload_log or "payload done" not in payload_log:
        adb.sh(MALI_CLEANUP)
        STATE["phase"] = "idle"
        if payload_log:
            print(payload_log)
        if out:
            print(out, file=sys.stderr)
        die("the root helper did not finish the payload. nothing was installed. reboot the display and try again")
    STATE["phase"] = "idle"
    adb.sh(MALI_CLEANUP)
    return payload_log


def apk_has_admin_receiver(apk):
    try:
        with zipfile.ZipFile(apk) as z:
            return any(RECEIVER_CLASS in z.read(n) for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n))
    except (OSError, zipfile.BadZipFile):
        return False


def owner_status(adb):
    """(is device owner, is an active admin) as android reports it after boot"""
    dump = adb.sh("dumpsys device_policy")
    owner = re.search(r"Device Owner:\s*\n\s*admin=ComponentInfo\{" + re.escape(PKG) + "/", dump) is not None
    admin = False
    lines = dump.splitlines()
    for i, line in enumerate(lines):
        if "Enabled Device Admins" not in line:
            continue
        indent = len(line) - len(line.lstrip())
        for sub in lines[i + 1:]:
            if sub.strip() and len(sub) - len(sub.lstrip()) <= indent:
                break
            if sub.strip().startswith(PKG + "/"):
                admin = True
    return owner, admin


def install_gen2(adb, apk, set_device_owner):
    if set_device_owner and not apk_has_admin_receiver(apk):
        die("%s has no ShellyDeviceAdminReceiver so it cannot be the device owner. use an apk that has "
            "device owner support or leave out --device-owner" % apk)
    require_mali(adb)
    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    adb.push(apk, PAYLOAD_APK)
    payload_log = run_root_payload(adb, "install", set_device_owner)
    print(payload_log)
    if "pm install rc=0" not in payload_log:
        die("pm install failed as root (log above). the device owner files were not touched and the display "
            "was not rebooted. a signature mismatch with an installed ShellyElevate shows up here")
    owner_ready = "device owner files ready: 1" in payload_log
    if "could not roll back" in payload_log:
        warn("a stock owner file could not be put back (log above). run --restore-owner before anything else")
    if set_device_owner and not owner_ready:
        warn("the app is installed but the device owner files were not changed (log above). run with --probe "
             "and attach the se-probe folder so the owner files of this firmware can be checked")

    reboot_and_wait(adb)
    if not installed(adb):
        die("%s is not installed after reboot" % PKG)
    grant_permissions(adb, sdk)
    enable_adb_wifi(adb)
    if set_device_owner and owner_ready:
        is_owner, is_admin = owner_status(adb)
        if is_owner and not is_admin:
            log("android reports %s as device owner but not as an active admin, setting it with dpm" % PKG)
            log(adb.sh("dpm set-active-admin --user 0 %s" % ADMIN) or "(no output)")
            is_owner, is_admin = owner_status(adb)
        if is_owner:
            log("device owner is now %s" % ADMIN)
            if not is_admin:
                warn("android does not list %s as an active admin. the stock owner runs that way too so this "
                     "is only a warning" % PKG)
        else:
            warn("the owner files were patched but android does not report %s as device owner (active admin=%s). "
                 "undo it with --restore-owner" % (PKG, is_admin))
    log("gen2 install done")


def probe_gen2(adb, out_dir):
    payload_log = run_root_payload(adb, "probe")
    os.makedirs(out_dir, exist_ok=True)
    names = [n for n in adb.sh("ls %s" % TMP).split() if n.startswith("se_probe")]
    for n in names:
        adb.run("pull", "%s/%s" % (TMP, n), os.path.join(out_dir, n), check=True)
    adb.sh("rm -f %s/se_probe*" % TMP)
    dump = adb.sh("dumpsys device_policy")
    with open(os.path.join(out_dir, "dumpsys_device_policy.txt"), "w", encoding="utf-8", newline="\n") as f:
        f.write(dump + "\n")
    log("probe done, %d files in %s. no files on the display were changed" % (len(names) + 1, out_dir))
    log("next: install without --device-owner, or attach %s if you are unsure" % out_dir)


def restore_owner_gen2(adb):
    payload_log = run_root_payload(adb, "restore")
    print(payload_log)
    if "restored" not in payload_log:
        warn("no stock copy was put back (log above). the files were only unlocked, the boot copy restores them")
    if "could not remove the active admin record" in payload_log:
        warn("the active admin record of %s could not be removed (log above)" % PKG)
    reboot_and_wait(adb)
    is_owner, is_admin = owner_status(adb)
    if is_owner:
        warn("android still reports %s as device owner after the restore" % PKG)
    else:
        log("ShellyElevate is no longer the device owner")
    if is_admin:
        warn("android still lists %s as an active admin so pm uninstall fails with "
             "DELETE_FAILED_DEVICE_POLICY_MANAGER. reboot the display and run --restore-owner again" % PKG)
    else:
        log("ShellyElevate is no longer an active admin")
    log("device owner after restore: %s"
        % (adb.sh("dumpsys device_policy | grep -i -A3 'Device Owner'") or "(none reported)"))


# ----------------------------------------------------------------------------- common

def reboot_and_wait(adb):
    log("rebooting so the install is picked up. this takes a minute or two")
    adb.run("reboot")
    try:
        adb.run("wait-for-disconnect", timeout=60)
    except subprocess.TimeoutExpired:
        warn("the display did not drop off adb after the reboot command, waiting for it anyway")
    adb.wait()
    if not wait_for("the display to finish booting", BOOT_TIMEOUT,
                    lambda: adb.getprop("sys.boot_completed") == "1", poll=2):
        die("the display did not finish booting within %ds. give it a few more minutes, then check it with "
            "adb shell getprop sys.boot_completed" % BOOT_TIMEOUT)


def abort(why):
    """ends the run after ctrl+c or an adb error with what is safe to do now"""
    phase, adb = STATE["phase"], STATE["adb"]
    if phase in ("armed", "rooted") and adb is not None:
        try:
            adb.sh(MALI_CLEANUP)
        except (Exception, KeyboardInterrupt):
            pass
        die(why + ". the system partition was not changed. the root payload may still be finishing on the "
            "display; give it a minute, then check adb shell cat %s/se_payload.log (it ends with payload done), "
            "or reboot the display and run this again" % TMP)
    die(why + ". nothing on the display is waiting on this run. it is safe to reboot it and run this again")


def run(args, ap):
    special = args.probe or args.restore_owner
    if special and args.method == "gen1":
        die("--probe and --restore-owner are gen2 only")
    if not special:
        if not args.apk:
            ap.error("the apk is required")
        if not os.path.isfile(args.apk):
            die("apk not found: " + args.apk)

    check_adb(args.serial)
    adb = Adb(args.serial)
    STATE["adb"] = adb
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

    if args.probe:
        probe_gen2(adb, args.probe_dir)
        return
    if args.restore_owner:
        restore_owner_gen2(adb)
        return

    if method == "gen1":
        if args.device_owner:
            warn("--device-owner is gen2 only, on gen1 the app is a system app instead")
        sdk = int(adb.getprop("ro.build.version.sdk") or "0")
        install_gen1(adb, args.apk, sdk)
    else:
        install_gen2(adb, args.apk, args.device_owner)

    ip = ""
    m = re.search(r"inet (\d+\.\d+\.\d+\.\d+)", adb.sh("ip -4 addr show wlan0"))
    if m:
        ip = m.group(1)
    print()
    log("installed. ShellyElevate starts by itself and opens its settings on the first start")
    log("adb over wifi: persist.adb.tcp.port=%s" % adb.getprop("persist.adb.tcp.port"))
    if ip:
        log("adb connect %s:%d" % (ip, ADB_TCP_PORT))
    if method == "gen2" and not args.device_owner:
        log("the stock app is still the device owner. that is fine for everyday use")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("apk", nargs="?", help="the ShellyElevate apk to install")
    ap.add_argument("--method", choices=["auto", "gen1", "gen2"], default="auto")
    ap.add_argument("--serial", help="adb serial if several devices are attached")
    ap.add_argument("--device-owner", action="store_true",
                    help="gen2: also make ShellyElevate the device owner. run --probe first")
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--probe", action="store_true",
                      help="gen2: copy the stock device owner files off the display. changes no files")
    mode.add_argument("--restore-owner", action="store_true",
                      help="gen2: unlock the device owner files, put the stock ones back, remove the "
                           "active admin record of the app and reboot")
    ap.add_argument("--probe-dir", default="se-probe", help="where --probe saves the files (default se-probe)")
    args = ap.parse_args()
    # a cp1252 console cannot print every character of a device log so replace instead of crashing
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(errors="replace")
        except (AttributeError, ValueError):
            pass
    try:
        run(args, ap)
    except KeyboardInterrupt:
        print(file=sys.stderr)
        abort("stopped by ctrl+c")
    except subprocess.TimeoutExpired as e:
        abort("adb did not answer in time (%s)" % " ".join(str(c) for c in e.cmd[1:]))
    except Exception as e:
        # anything unexpected still gets the phase specific advice instead of a bare traceback
        traceback.print_exc()
        abort("unexpected error %s: %s" % (type(e).__name__, e))


if __name__ == "__main__":
    main()
