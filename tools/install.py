#!/usr/bin/env python3
"""
installs ShellyElevate over adb. picks the install method from the device itself

  gen1 (legacy MT6580 userdebug, Stargate/Atlantis): adb root works so the apk goes straight
        into /system/priv-app, same as tools/install-privapp.sh
  gen2 (modern production user builds, X2/XL/U1/X2i/X1i/D1): adb root is refused. root comes from the
        stock firmware update path. the primary route is the forge delivery (permissive selinux + a
        flash_img root dd that forges the update signature gate, no signed zip needed, see issues #136 #16).
        when the forge primitive is missing a runtime probe falls back to the old TOCTOU swap (issues #85
        #117), which still needs a signed zip. the app is then installed with pm. making it the device
        owner is optional (--device-owner)

this roots real devices and has no warranty. use it only on displays you own. it is still unofficial and has not been tested on
every model. a display that no longer boots can only be recovered by wiping it (fastboot -w)

usage:
    install.py <apk>                               auto detect and install
    install.py <apk> --official-zip <fw.zip>       gen2 needs a genuine signed shelly firmware zip
    install.py <apk> --method gen1|gen2|auto        force a path (default auto)
    install.py <apk> --official-zip <fw.zip> --device-owner
                                                   gen2: also make ShellyElevate the device owner
    install.py --probe --official-zip <fw.zip>     gen2: copy the stock device owner files off the
                                                   display so they can be checked. changes no files
                                                   but runs the same update race as an install
    install.py --restore-owner --official-zip <fw.zip>
                                                   gen2: undo the device owner swap and reboot

first run on a gen2 display, in this order:
    1. reboot the display and run right after boot
    2. install.py --probe --official-zip <fw.zip>
    3. install.py <apk> --official-zip <fw.zip>
    4. only then, if you want it: the same with --device-owner

the official zip:
    it only has to pass shelly's signature check. our payload never ships a forged signature, it only
    wins the race after the real zip has already been verified. if that race is lost the stock updater
    installs the official zip for real, so use the zip of the firmware version the display already
    runs. then a lost race only reinstalls the same version. a newer zip needs --allow-firmware-change
    and an older one is always refused. the tool prints the installed version so you know which zip
    to get. copy it from the display while it downloads an update, or see issue #117 and the root
    guides linked there for where to find it

the official zip is only needed for the TOCTOU fallback. the primary forge route forges the signature
gate so it needs no signed zip. the watcher fallback needs stargate running and not hidden
(pm unhide cloud.shelly.stargate). the most reliable moment for either route is right after a reboot.
if a run fails reboot the display before the next try

device owner on gen2 is set by editing /data/system/device_owner_2.xml (and the unused
device_admins.xml when it names stargate) as root and locking them with chattr +i so the stargate.rc
boot copy cannot put the stock owner back. android itself then makes the app an active admin
(dpm set-active-admin). device_policies.xml stays android's own. it only takes effect after the
reboot. the app cannot be uninstalled until --restore-owner has run, which puts the stock owner
files back and removes the active admin record of the app

joining a wifi network is not done here and there is no option for it. this tool only switches
adb over wifi on, the display must already be on a network for that to be of use. to join wifi
use tools/install-privapp.sh (gen1) or tools/uart-setup.py

requires: adb on PATH, python 3.8+ (standard library only)
"""

import argparse
import json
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
SWAP_TIMEOUT = 120
ROOT_TIMEOUT = 60
PAYLOAD_TIMEOUT = 300
# check_stargate_update.sh refuses a manifest whose name is not this
FW_NAME = "WallDisplayV2"
LOG_TAG = "ShellyWallDisplay"
# android writes the component in full form so the owner files get it that way too
ADMIN_FULL = PKG + "/" + PKG + ".ShellyDeviceAdminReceiver"
OWNER_FILE = "/data/system/device_owner_2.xml"
# the files the owner swap patches and locks. the owner file is required
SWAP_FILES = (OWNER_FILE, "/data/system/device_admins.xml")
# android 11 keeps the active admins of user 0 here. the swap never touches it
POLICY_FILE = "/data/system/device_policies.xml"
# everything an older run may have locked. the restore unlocks all of them
OWNER_FILES = SWAP_FILES + (POLICY_FILE, "/data/system/users/0/device_policies.xml")
RECEIVER_CLASS = b"ShellyDeviceAdminReceiver"

# the forge delivery (primary gen2 route). the modern firmware (2.8.x) copies the update zip to a root only
# dir and verifies a fixed path before the old TOCTOU swap can land, so the watcher delivery fails there
# (issues #136 app, #16 integration). the forge delivery gets root without a signed zip using two read only
# facts of the rk3326 user build, both confirmed on hardware:
#   - selinux is PERMISSIVE: a denied setprop/ctl.start is logged but still runs
#   - the rockchip factory service flash_img runs /vendor/bin/flash_img.sh as root, which is just
#       dd if=$(getprop vendor.flash_if_path) of=$(getprop vendor.flash_of_path)
# ctl.start flash_img re-runs it, giving an arbitrary root file copy (PRIMITIVE 1). with it we forge
# /cache/.update_verified to "1" so the stock updater (check_stargate_update.sh, run as root by init on
# cloud.shelly.update_arrived) sources our updater-script as root (PRIMITIVE 2). the 2.8.x ODM script has
# only that one whole file gate; the older 2.6.0 script also diffs an otacert, which our zip passes by omitting
# META-INF/com/android/otacert. do NOT use core_pattern/modprobe (usermodehelper is
# dead on this kernel). PRIMITIVE 1 and PRIMITIVE 2 are HARDWARE VERIFIED on X2i (Jenna) and X1i (Cally);
# the reused owner swap payload was NOT re-verified through this delivery and still needs a hardware test
FORGE_SCRIPT = "/vendor/bin/flash_img.sh"
FORGE_SERVICE = "flash_img"
FORGE_IF_PROP = "vendor.flash_if_path"
FORGE_OF_PROP = "vendor.flash_of_path"
FORGE_INIT_DIRS = "/vendor/etc/init"
STOCK_UPDATER = "/system/bin/check_stargate_update.sh"
# init runs the stock updater as root on this property, with the zip path as its value
UPDATE_TRIGGER_PROP = "cloud.shelly.update_arrived"
# a root only dir both the 2.8.x fixed path script and the 2.6.0 realpath script read the zip from
UPDATE_ZIP = "/data/ota_package/update.zip"
# the whole file signature gate (gate B): the stock script waits for this file to hold "1"
VERIFIED_FILE = "/cache/.update_verified"
# the stock updater log, root only, path differs by firmware (2.8.x first, 2.6.0 second). read with PRIMITIVE 1
STOCK_LOGS = ("/data/stargate_update/log/update_log", "/cache/update_log")
FORGE_DD_SETTLE = 1.0    # the oneshot dd service takes about a second to run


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
        if ("package:%s" % STOCK) not in adb.sh("pm list packages -d %s" % STOCK):
            warn("could not disable %s. it may come back to the front after the reboot" % STOCK)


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
             "and the manifest.json of the installed firmware zip, then pass --fw-version and --build-id" % STOCK)
    m["version"] = ver or str(m.get("version") or "0.0.0")
    m["build_id"] = bid or str(m.get("build_id") or "")
    return json.dumps(m, separators=(",", ":")), source


def build_payload(manifest, out_zip, mode="install", set_owner=False):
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
    """True when the swap happened, False when the display is clean again, None when that is unknown"""
    # with both zips gone the stock script has nothing left to install even if it gets going later
    if adb.sh("echo ok") != "ok":
        return None
    stop_watcher(adb)
    # the watcher can die between its mv and the SWAPPED line. a missing payload.zip means the mv happened
    if "SWAPPED" in adb.sh("cat %s/se_swap.log 2>/dev/null" % TMP):
        return True
    if adb.sh("[ -f %s/payload.zip ] && echo yes || echo no" % TMP) == "no":
        return True
    adb.sh("rm -f %s/official.zip %s/payload.zip" % (TMP, TMP))
    adb.sh("setprop cloud.shelly.update_arrived ''")
    clean = adb.sh("ls %s/official.zip %s/payload.zip 2>/dev/null; getprop cloud.shelly.update_arrived" % (TMP, TMP))
    return False if clean == "" else None


def ensure_stargate_running(adb):
    # stargate answers the CHECK_FILE_SIGNATURE broadcast. without it the stock script waits forever (#85)
    # in kiosk lock task the start is refused with code 101 which is harmless as long as the process lives
    adb.sh("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
    deadline = time.time() + 15
    while time.time() < deadline:
        if adb.sh("pidof %s" % STOCK):
            return
        time.sleep(1)
    adb.sh("rm -f %s/official.zip %s/payload.zip" % (TMP, TMP))
    STATE["phase"] = "idle"
    die("stargate (%s) is not running so nothing would verify the zip. nothing was triggered. "
        "reboot the display and run this again right after boot" % STOCK)


def fail_unconfirmed(adb, what):
    # root never showed up after a swap. never reboot here since the stock updater may be flashing for real
    lines = stock_log(adb)
    if lines:
        print(lines, file=sys.stderr)
    if re.search(r"Refusing to install|Signature mismatch|Verification result: [^1]", lines):
        die(what + ". the stock updater refused the zip (see its log above) so nothing was installed. "
            "check --fw-version and --build-id, reboot the display and try again")
    die(what + ". the swap may have come too late, in which case the stock updater is installing the "
        "official zip right now. DO NOT unplug or reboot the display. give it ten minutes, let it "
        "reboot on its own, then check the firmware version before trying again")


def run_root_payload(adb, official_zip, manifest, mode, set_owner=False):
    """wins the race and runs the payload as root. returns the payload log. never reboots"""
    if stock_script_running(adb):
        die("an earlier update check is still running on the display. reboot it and try again")

    work = tempfile.mkdtemp(prefix="se-gen2-")
    payload = os.path.join(work, "payload.zip")
    watcher = os.path.join(work, "watcher.sh")
    mark = "SE_ARM_%d_%d" % (os.getpid(), int(time.time()))
    build_payload(manifest, payload, mode, set_owner)
    with open(watcher, "w", encoding="utf-8", newline="\n") as f:
        f.write(WATCHER.replace("TMPDIR", TMP).replace("LOGTAG", LOG_TAG).replace("ARMMARK", mark))

    log("pushing the payload, the official zip and the watcher")
    stop_watcher(adb)
    adb.sh("rm -f %s/se_swap.log %s/se_armed.log %s/se_payload.log %s/se_probe_*" % (TMP, TMP, TMP, TMP))
    adb.push(payload, TMP + "/payload.zip")
    adb.push(official_zip, TMP + "/official.zip")
    adb.push(watcher, TMP + "/watcher.sh")
    adb.sh("chmod 755 %s/watcher.sh" % TMP)
    # from here on an abort has to clean up the display (see abort in main)
    STATE["phase"] = "armed"

    ensure_stargate_running(adb)

    log("arming the watcher")
    adb.sh("logcat -c -b all")
    # the watcher must be started exactly like this or it dies when the adb shell exits (see #85)
    adb.sh("/system/bin/sh -c '%s/watcher.sh >%s/watcher.out 2>&1 &'" % (TMP, TMP))

    # a trigger with no live watcher installs the real firmware so prove the whole chain first
    def armed():
        adb.sh("log -p E -t %s %s" % (LOG_TAG, mark))
        return mark in adb.sh("cat %s/se_armed.log 2>/dev/null" % TMP)
    if not wait_for("the watcher", 15, armed):
        disarm(adb)
        STATE["phase"] = "idle"
        die("the watcher did not come up (see %s/watcher.out on the display). nothing was triggered" % TMP)

    log("triggering the update check, waiting for the swap (up to %ds)" % SWAP_TIMEOUT)
    adb.sh("setprop cloud.shelly.update_arrived %s/official.zip" % TMP)
    swapped = wait_for("stargate to verify the zip", SWAP_TIMEOUT,
                       lambda: "SWAPPED" in adb.sh("cat %s/se_swap.log 2>/dev/null" % TMP))
    if not swapped:
        swapped = disarm(adb)
    if swapped is None:
        die("lost the display while waiting for the swap, so it is unknown whether the update check is still "
            "running. DO NOT unplug or reboot the display for ten minutes. if it updates let it finish")
    if not swapped:
        STATE["phase"] = "idle"
        lines = stock_log(adb)
        if "Verification result: 1" in lines:
            print(lines, file=sys.stderr)
            die("the zip was verified but the watcher did not swap it. the stock updater may be installing "
                "the official zip right now. DO NOT unplug or reboot the display for ten minutes")
        die("the swap never happened and the zips are removed again, so nothing can install. stargate did "
            "not verify the zip in time. the stock script is still waiting, reboot the display to clear it "
            "and try again right after boot")

    STATE["phase"] = "rooted"
    log("swap won. DO NOT unplug or reboot the display from here until this tool says so")
    log("waiting for root")
    def payload_has(marker):
        text = adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP)
        return text if marker in text else ""
    payload_log = wait_for("the payload to start as root", ROOT_TIMEOUT, lambda: payload_has("uid=0"))
    stop_watcher(adb)
    if "uid=0" not in payload_log:
        fail_unconfirmed(adb, "the swap was reported but the payload never ran as root")

    # root is confirmed so our script is the one running. let it finish as a reboot now would cut pm install short
    log("root confirmed, waiting for the payload to finish (up to %ds)" % PAYLOAD_TIMEOUT)
    payload_log = (wait_for("the payload to finish", PAYLOAD_TIMEOUT, lambda: payload_has("payload done"), poll=2)
                   or adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP))
    print(payload_log)
    if "payload done" not in payload_log:
        die("the payload did not finish within %ds. not rebooting. see %s/se_payload.log on the display"
            % (PAYLOAD_TIMEOUT, TMP))
    # the stock script removes the zip and clears the trigger on its way out
    wait_for("the stock update script to exit", 20, lambda: not stock_script_running(adb))
    adb.sh("rm -f %s/watcher.sh %s/watcher.out %s/se_swap.log %s/se_armed.log %s/payload.zip %s/official.zip"
           % (TMP, TMP, TMP, TMP, TMP, TMP))
    STATE["phase"] = "idle"
    return payload_log


# ----------------------------------------------------------------------------- gen2 root delivery (forge)

def root_dd(adb, src, dst, settle=FORGE_DD_SETTLE):
    """copies src to dst as root via the flash_img factory service (PRIMITIVE 1). fire and settle since the
    oneshot runs asynchronously, the caller confirms the result. selinux is permissive so the denied
    ctl.start still starts the service"""
    adb.sh("setprop %s %s; setprop %s %s; setprop ctl.start %s"
           % (FORGE_IF_PROP, src, FORGE_OF_PROP, dst, FORGE_SERVICE))
    time.sleep(settle)


def root_read(adb, path):
    """reads a root only file by root dd-ing it into a shell owned 0666 file then cat-ing that. '' when
    missing. the dst keeps its shell ownership because dd writes into the pre created file"""
    dst = "%s/se_forge_read" % TMP
    adb.sh(": > %s && chmod 666 %s" % (dst, dst))
    root_dd(adb, path, dst)
    return adb.sh("cat %s 2>/dev/null" % dst)


def forge_self_test(adb):
    """proves PRIMITIVE 1 really copies a file through the service: round trip a known marker and read it back.
    this is what actually gates the forge path on models that were never tested (e.g. the XL)"""
    mark = "SE_FORGE_%d" % int(time.time())
    src = "%s/se_forge_src" % TMP
    dst = "%s/se_forge_dst" % TMP
    adb.sh("printf %s > %s" % (mark, src))
    adb.sh(": > %s && chmod 666 %s" % (dst, dst))
    root_dd(adb, src, dst)
    got = adb.sh("cat %s 2>/dev/null" % dst).strip()
    adb.sh("rm -f %s %s" % (src, dst))
    return got == mark


def probe_forge(adb):
    """True when the forge delivery is usable, else False so the caller falls back to the watcher delivery.
    the selection rules: selinux permissive, the flash_img root dd primitive present and self testing ok, and
    the stock updater present for the root command exec. only hardware verified on X2i/X1i so the self test is
    what keeps it safe on untested models like the XL (Blake), where command exec almost certainly works but
    the flash_img primitive is the one unknown"""
    if adb.sh("getenforce").strip().lower() != "permissive":
        log("forge probe: selinux is not permissive, using the watcher fallback")
        return False
    if adb.sh("[ -f %s ] && echo yes || echo no" % FORGE_SCRIPT) != "yes":
        log("forge probe: %s is not present, using the watcher fallback" % FORGE_SCRIPT)
        return False
    reads_props = adb.sh("grep -q %s %s && echo yes || echo no" % (FORGE_IF_PROP, FORGE_SCRIPT)) == "yes"
    service = adb.sh("grep -rsl 'service %s' %s 2>/dev/null" % (FORGE_SERVICE, FORGE_INIT_DIRS)).strip()
    if not (reads_props and service):
        log("forge probe: the flash_img service or its vendor.flash_*_path reads are missing, watcher fallback")
        return False
    if adb.sh("[ -f %s ] && echo yes || echo no" % STOCK_UPDATER) != "yes":
        log("forge probe: %s is not present so nothing drives the root command exec, watcher fallback" % STOCK_UPDATER)
        return False
    if not forge_self_test(adb):
        log("forge probe: the root dd self test did not land, using the watcher fallback")
        return False
    log("forge probe: permissive selinux, a working flash_img root dd and the stock updater, using the forge delivery")
    return True


def forge_stock_log(adb):
    """the stock updater log, read as root since it is root only. tries each known path, first non empty wins"""
    for path in STOCK_LOGS:
        text = root_read(adb, path)
        if text.strip():
            return text
    return ""


def forge_cleanup(adb):
    """best effort undo of the forge delivery, safe to call more than once. leaves se_payload.log for the user"""
    adb.sh("setprop %s ''" % UPDATE_TRIGGER_PROP)
    adb.sh("setprop %s ''; setprop %s ''" % (FORGE_IF_PROP, FORGE_OF_PROP))
    adb.sh("pm unhide %s 2>/dev/null" % STOCK)
    adb.sh("rm -f %s/payload.zip %s/se_one %s/se_forge_read %s/se_forge_src %s/se_forge_dst" % ((TMP,) * 5))


def run_root_payload_forge(adb, manifest, mode, set_owner=False):
    """the PRIMARY gen2 delivery (new). forges the update signature gate so the stock updater sources our
    payload as root, no genuine firmware zip needed. returns the payload log and never reboots. mirrors the
    contract of run_root_payload (the watcher fallback) so the gen2 callers parse the result the same way.

    PRIMITIVE 1 (root dd) and PRIMITIVE 2 (root command exec via the forge) are HARDWARE VERIFIED on X2i.
    the reused owner swap payload was NOT re-verified through this delivery, so device owner on the forge
    path still needs a hardware test"""
    if stock_script_running(adb):
        die("an earlier update check is still running on the display. reboot it and try again")

    work = tempfile.mkdtemp(prefix="se-gen2-")
    payload = os.path.join(work, "payload.zip")
    # same updater-script body as the watcher path. the 2.8.x script verifies only the whole file gate we forge
    # below; build_payload still omits META-INF/com/android/otacert so the older 2.6.0 cert diff passes too, and
    # keeps the manifest space formatted since the 2.6.0 script echoes it unquoted into jq (brace expansion)
    build_payload(manifest, payload, mode, set_owner)

    log("pushing the payload")
    adb.sh("rm -f %s/se_payload.log %s/se_one %s/se_forge_* %s/se_probe_*" % ((TMP,) * 4))
    adb.push(payload, TMP + "/payload.zip")

    # from here the display needs cleanup (unhide, cleared trigger) on any exit
    STATE["phase"] = "forge-armed"
    # hide stargate so its real verifier cannot race our forged /cache/.update_verified with a "0"
    adb.sh("pm hide %s" % STOCK)
    if ("package:%s" % STOCK) in adb.sh("pm list packages %s" % STOCK):
        warn("could not hide %s, its verifier may race the forged verify file. if the run fails reboot and retry"
             % STOCK)
    # PRIMITIVE 1: put our payload zip into the root only dir the stock updater reads from
    root_dd(adb, TMP + "/payload.zip", UPDATE_ZIP)

    log("triggering the stock updater and forging the signature gate (up to %ds)" % ROOT_TIMEOUT)
    adb.sh("printf 1 > %s/se_one" % TMP)
    # init runs check_stargate_update.sh as root on this property
    adb.sh("setprop %s %s" % (UPDATE_TRIGGER_PROP, UPDATE_ZIP))

    def payload_has(marker):
        text = adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP)
        return text if marker in text else ""

    # PRIMITIVE 2: forge /cache/.update_verified to "1" on every poll until the payload runs as root. hiding
    # stargate above makes this deterministic: each pass rewrites the file after the stock script's rm -f, so a
    # forged "1" survives into the stock verify loop however late that loop opens. keep forging for the whole
    # wait (the stock side gives its own verify 300s) instead of stopping early and letting a late loop miss it
    started = ""
    forge_deadline = time.time() + ROOT_TIMEOUT
    while True:
        root_dd(adb, TMP + "/se_one", VERIFIED_FILE)
        started = payload_has("uid=0")
        if started or time.time() >= forge_deadline:
            break
    if not started:
        STATE["phase"] = "idle"
        stock = forge_stock_log(adb)
        forge_cleanup(adb)
        if stock:
            print(stock, file=sys.stderr)
        die("the stock updater never ran our payload as root (forge gate refused, log above if any). stargate "
            "was unhidden and the trigger cleared so nothing was installed. reboot the display and try again")

    STATE["phase"] = "forge-rooted"
    log("root confirmed, waiting for the payload to finish (up to %ds)" % PAYLOAD_TIMEOUT)
    payload_log = (wait_for("the payload to finish", PAYLOAD_TIMEOUT, lambda: payload_has("payload done"), poll=2)
                   or adb.sh("cat %s/se_payload.log 2>/dev/null" % TMP))
    print(payload_log)
    stock = forge_stock_log(adb)
    if stock.strip():
        log("stock updater log tail: %s" % stock.strip().splitlines()[-1])
    if "payload done" not in payload_log:
        die("the payload did not finish within %ds. not rebooting. see %s/se_payload.log on the display"
            % (PAYLOAD_TIMEOUT, TMP))
    wait_for("the stock update script to exit", 20, lambda: not stock_script_running(adb))
    forge_cleanup(adb)
    STATE["phase"] = "idle"
    return payload_log


def version_key(version):
    # "2.6.0" or "2.6.0-0c778f4b" as (2, 6, 0) so versions can be ordered. None when there is no number
    nums = re.findall(r"\d+", str(version or "").split("-")[0])
    return tuple(int(n) for n in nums) if nums else None


def apk_has_admin_receiver(apk):
    # the receiver class name sits in the dex of any apk built with device owner support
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
        # the section ends at the next line that is not indented deeper than its header
        for sub in lines[i + 1:]:
            if sub.strip() and len(sub) - len(sub.lstrip()) <= indent:
                break
            if sub.strip().startswith(PKG + "/"):
                admin = True
    return owner, admin


def forge_manifest(adb, inst_ver, version_override, build_id_override):
    """the manifest.json for the forge path. it MUST be space formatted: the stock script runs
    `echo $MANIFEST | jq` UNQUOTED and compact json like {"a":"b","c":"d"} triggers mksh brace expansion
    which corrupts it. the default json.dumps separators keep the spaces that disable brace expansion.
    name must be WallDisplayV2 or the stock script refuses with UPDATE_INCOMPATIBLE. version/build_id should
    match the installed firmware since the script pins them to /cache/.last_update"""
    ver = version_override or inst_ver
    bid = build_id_override or detect_build_id(adb)
    if not bid or not ver:
        warn("could not confirm the payload manifest against the installed firmware. if the stock updater "
             "reports UPDATE_INCOMPATIBLE pass --fw-version and --build-id (read versionName with "
             "`adb shell dumpsys package %s | grep versionName`)" % STOCK)
    m = {"name": FW_NAME, "version": str(ver or "0.0.0"), "build_id": str(bid or "")}
    # default separators are (", ", ": ") -> space formatted, which the stock jq requires (see the docstring)
    return json.dumps(m)


def prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change):
    """picks the gen2 root delivery and returns (manifest, use_forge). the forge delivery (new, primary)
    forges the signature gate so it needs no genuine firmware zip. the watcher delivery (old fallback) does,
    with the version checks below. the forge probe runs a harmless root dd self test on the display, nothing
    else here changes the display"""
    inst_ver = installed_version(adb)
    if probe_forge(adb):
        if official_zip:
            log("the forge delivery does not need the official zip, it will be ignored")
        manifest = forge_manifest(adb, inst_ver, version_override, build_id_override)
        log("payload manifest (forge, space formatted): %s" % manifest)
        return manifest, True
    log("the forge delivery is unavailable, falling back to the watcher delivery which needs a signed zip")
    if not official_zip:
        die("this display needs the watcher fallback, which needs a genuine signed shelly firmware zip. pass "
            "--official-zip <fw.zip>. the display runs firmware %s, a zip of exactly that version is the safe "
            "choice (see the help text for where to get it)" % (inst_ver or "unknown"))
    if not os.path.isfile(official_zip):
        die("official zip not found: " + official_zip)
    if not zipfile.is_zipfile(official_zip):
        die("official zip is not a zip file: " + official_zip)
    if not stock_update_route_ready(adb):
        die("stargate (%s) must be installed and enabled for the watcher update route. "
            "if it is hidden run: adb shell pm unhide %s" % (STOCK, STOCK))
    official_raw = read_zip_manifest(official_zip)
    official_ver = parse_manifest(official_raw).get("version")
    log("installed stock version: %s, official zip version: %s" % (inst_ver or "unknown", official_ver or "unknown"))
    if not same_version(official_ver, inst_ver):
        if version_key(official_ver) is None or version_key(inst_ver) is None:
            # without both versions a lost race could downgrade without anyone noticing
            die("could not read the firmware version of %s. use the zip of the installed version %s"
                % ("the display" if version_key(inst_ver) is None else "the official zip", inst_ver or "(unknown)"))
        if version_key(official_ver) < version_key(inst_ver):
            # a lost race would flash the older firmware which is the one outcome that may not be safe
            die("the official zip is firmware %s which is older than the installed %s. a lost race would "
                "downgrade the display so this is always refused. use the zip of %s"
                % (official_ver, inst_ver, inst_ver))
        msg = ("the official zip is firmware %s but the display runs %s. if the swap loses the race the "
               "stock updater installs that zip for real" % (official_ver or "unknown", inst_ver or "unknown"))
        if not allow_firmware_change:
            die(msg + ". use the zip of the installed version, or pass --allow-firmware-change to accept that")
        warn(msg)
    manifest, source = resolve_manifest(adb, official_raw, inst_ver, build_id_override, version_override)
    log("payload manifest (watcher, %s): %s" % (source, manifest))
    return manifest, False


def install_gen2(adb, apk, official_zip, set_device_owner, version_override, build_id_override,
                 allow_firmware_change):
    if set_device_owner and not apk_has_admin_receiver(apk):
        die("%s has no ShellyDeviceAdminReceiver so it cannot be the device owner. use an apk that has "
            "device owner support or leave out --device-owner" % apk)
    manifest, use_forge = prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change)
    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    adb.push(apk, TMP + "/ShellyElevateV2.apk")
    if use_forge:
        payload_log = run_root_payload_forge(adb, manifest, "install", set_device_owner)
    else:
        payload_log = run_root_payload(adb, official_zip, manifest, "install", set_device_owner)
    if "pm install rc=0" not in payload_log:
        die("pm install failed as root (log above). the device owner files were not touched and the display "
            "was not rebooted. a signature mismatch with an installed ShellyElevate shows up here")
    owner_ready = "device owner files ready: 1" in payload_log
    if "could not roll back" in payload_log:
        warn("a stock owner file could not be put back (log above). run --restore-owner before anything else")
    if set_device_owner and not owner_ready:
        warn("the app is installed but the device owner files were not changed (log above). run with --probe "
             "and attach the se-probe folder to issue #85 so the owner files of this firmware can be checked")

    reboot_and_wait(adb)
    if not installed(adb):
        die("%s is not installed after reboot" % PKG)
    adb.sh("rm -f %s/ShellyElevateV2.apk" % TMP)
    grant_permissions(adb, sdk)
    enable_adb_wifi(adb)
    if set_device_owner and owner_ready:
        is_owner, is_admin = owner_status(adb)
        if is_owner and not is_admin:
            # the payload sets it with dpm but that may not have stuck so try once more as shell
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


def probe_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change, out_dir):
    manifest, use_forge = prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change)
    if use_forge:
        run_root_payload_forge(adb, manifest, "probe")
    else:
        run_root_payload(adb, official_zip, manifest, "probe")
    os.makedirs(out_dir, exist_ok=True)
    names = [n for n in adb.sh("ls %s" % TMP).split() if n.startswith("se_probe")]
    for n in names:
        adb.run("pull", "%s/%s" % (TMP, n), os.path.join(out_dir, n), check=True)
    adb.sh("rm -f %s/se_probe*" % TMP)
    dump = adb.sh("dumpsys device_policy")
    with open(os.path.join(out_dir, "dumpsys_device_policy.txt"), "w", encoding="utf-8", newline="\n") as f:
        f.write(dump + "\n")
    log("probe done, %d files in %s. no files on the display were changed" % (len(names) + 1, out_dir))
    log("next: install without --device-owner, or attach %s to issue #85 if you are unsure" % out_dir)


def restore_owner_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change):
    manifest, use_forge = prepare_gen2(adb, official_zip, version_override, build_id_override, allow_firmware_change)
    if use_forge:
        payload_log = run_root_payload_forge(adb, manifest, "restore")
    else:
        payload_log = run_root_payload(adb, official_zip, manifest, "restore")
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
    if phase in ("forge-armed", "forge-rooted") and adb is not None:
        try:
            forge_cleanup(adb)
        except (Exception, KeyboardInterrupt):
            pass
        if phase == "forge-rooted":
            die(why + ". the payload runs as root on the display by itself now. the forge path installs only "
                "our own payload, never a real firmware, but a reboot could still cut pm install short. give it "
                "a minute, then check adb shell cat %s/se_payload.log, it ends with payload done" % TMP)
        die(why + ". stargate was unhidden and the update trigger cleared. the forge path installs only our "
            "own payload, never a real firmware, so it is safe to reboot the display and run this again")
    if phase == "armed" and adb is not None:
        try:
            swapped = disarm(adb)
        except (Exception, KeyboardInterrupt):
            swapped = None
        if swapped is None:
            die(why + ". could not clean up the display. DO NOT unplug or reboot it for ten minutes. if it starts "
                "a firmware update on its own let that finish")
        if not swapped:
            die(why + ". the trigger is cleared and both zips are removed so nothing was installed. reboot the "
                "display before the next try")
        phase = "rooted"
    if phase == "rooted":
        die(why + ". the payload runs as root on the display by itself now. DO NOT unplug or reboot it for ten "
            "minutes. then check adb shell cat %s/se_payload.log, it ends with payload done" % TMP)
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

    gen2_args = (args.official_zip, args.version, args.build_id, args.allow_firmware_change)
    if args.probe:
        probe_gen2(adb, *gen2_args, args.probe_dir)
        return
    if args.restore_owner:
        restore_owner_gen2(adb, *gen2_args)
        return

    sdk = int(adb.getprop("ro.build.version.sdk") or "0")
    if method == "gen1":
        if args.device_owner:
            warn("--device-owner is gen2 only, on gen1 the app is a system app instead")
        install_gen1(adb, args.apk, sdk)
    else:
        install_gen2(adb, args.apk, args.official_zip, args.device_owner, args.version, args.build_id,
                     args.allow_firmware_change)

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
    ap.add_argument("--official-zip",
                    help="gen2: genuine signed firmware zip, only the TOCTOU fallback needs it, the forge route does not")
    ap.add_argument("--serial", help="adb serial if several devices are attached")
    ap.add_argument("--device-owner", action="store_true",
                    help="gen2: also make ShellyElevate the device owner. run --probe first")
    ap.add_argument("--allow-firmware-change", action="store_true",
                    help="gen2: accept a newer official zip. a lost race installs it. older ones are always refused")
    ap.add_argument("--fw-version", dest="version",
                    help="gen2: installed firmware version for the payload manifest, auto by default")
    ap.add_argument("--build-id", dest="build_id",
                    help="gen2: installed firmware build_id for the payload manifest, auto by default")
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--probe", action="store_true",
                      help="gen2: copy the stock device owner files off the display. changes no files but runs "
                           "the same update race as an install")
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
