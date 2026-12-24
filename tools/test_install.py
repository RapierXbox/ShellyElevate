#!/usr/bin/env python3
"""unit tests for the gen2 forge delivery and the forge/watcher selection in install.py.

these mock the Adb class (.sh/.run/.push) with an in memory device: a virtual filesystem, system
properties and the flash_img factory service, so the forge primitives can be exercised with no real
hardware. the FakeAdb below simulates:
  - PRIMITIVE 1: ctl.start flash_img copies getprop(vendor.flash_if_path) -> getprop(vendor.flash_of_path)
  - PRIMITIVE 2: once the update trigger is set, our payload zip is at /data/ota_package/update.zip and
    /cache/.update_verified has been forged to "1", the stock updater "runs" our payload as root, which
    is modelled by writing a realistic se_payload.log and the root only stock update_log

the owner swap payload itself is reused unchanged from the watcher path and is NOT exercised here against
real hardware; these tests only cover the new DELIVERY and the selection. run with:
    python -m unittest test_install    (from the tools/ directory)
    python test_install.py
"""

import json
import os
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import install  # noqa: E402


# a realistic se_payload.log the stock updater leaves after sourcing our updater-script as root.
# "uid=0" is the started-as-root marker and "payload done" the finished marker the delivery waits on
DEFAULT_PAYLOAD_LOG = "\n".join([
    "payload uid: uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0",
    "installing app",
    "pm install rc=0",
    "device owner files ready: 1",
    "sync",
    "payload done",
]) + "\n"

DEFAULT_STOCK_LOG = "\n".join([
    "ShellyWallDisplay: update_arrived /data/ota_package/update.zip",
    "ShellyWallDisplay: Verification result: 1",
    "ShellyWallDisplay: update finished ok",
]) + "\n"


class FakeClock:
    """stands in for the time module so wait_for's timeouts pass in virtual time, no real waiting"""

    def __init__(self):
        self.t = 0.0

    def time(self):
        return self.t

    def sleep(self, seconds):
        self.t += (seconds or 0)


class FakeAdb:
    """a mock of install.Adb driven by a scenario dict. it records every shell line in self.calls"""

    def __init__(self, scenario=None):
        self.scenario = dict(scenario or {})
        self.fs = dict(self.scenario.get("fs", {}))
        self.props = dict(self.scenario.get("props", {}))
        self.files = set(self.scenario.get("files",
                                           {install.FORGE_SCRIPT, install.STOCK_UPDATER}))
        self.hidden = set()
        self.calls = []
        self.pushed = []
        self.payload_started = False

    # -- the Adb surface install.py uses -------------------------------------------------
    def getprop(self, name):
        return self.props.get(name, "")

    def push(self, local, remote, check=True):
        self.pushed.append((local, remote))
        with open(local, "rb") as fh:
            self.fs[remote] = fh.read()
        return None

    def run(self, *args, check=False, timeout=120):
        return None

    def sh(self, cmd, timeout=120):
        self.calls.append(cmd)
        return self._handle(cmd.strip())

    # -- the simulated device -----------------------------------------------------------
    def _maybe_run_updater(self):
        if self.payload_started:
            return
        if self.props.get(install.UPDATE_TRIGGER_PROP) != install.UPDATE_ZIP:
            return
        verified = self.fs.get(install.VERIFIED_FILE)
        if verified is None or str(verified).strip() != "1":
            return
        if not self.fs.get(install.UPDATE_ZIP):
            return
        # a hidden stargate cannot race us; if it is not hidden and the scenario says its verifier races,
        # the real "0" would beat the forge and the payload never runs
        if install.STOCK not in self.hidden and self.scenario.get("verifier_races", False):
            return
        self.payload_started = True
        self.fs[install.TMP + "/se_payload.log"] = self.scenario.get("payload_log", DEFAULT_PAYLOAD_LOG)
        for path in install.STOCK_LOGS:
            self.fs[path] = self.scenario.get("stock_log", DEFAULT_STOCK_LOG)

    def _handle(self, c):
        if c == "getenforce":
            return self.scenario.get("getenforce", "Permissive")
        if c.startswith("setprop"):
            trigger_dd = False
            for part in c.split(";"):
                part = part.strip()
                if not part.startswith("setprop "):
                    continue
                toks = part.split()
                name = toks[1]
                val = toks[2] if len(toks) > 2 else ""
                if val in ("''", '""'):
                    val = ""
                if name == "ctl.start" and val == install.FORGE_SERVICE:
                    trigger_dd = True
                else:
                    self.props[name] = val
            if trigger_dd and self.scenario.get("dd_works", True):
                src = self.props.get(install.FORGE_IF_PROP, "")
                dst = self.props.get(install.FORGE_OF_PROP, "")
                if dst:
                    self.fs[dst] = self.fs.get(src, "")
            self._maybe_run_updater()
            return ""
        if c.startswith("printf "):
            before, _, after = c.partition(">")
            path = after.strip().split()[0]
            self.fs[path] = before[len("printf "):].strip()
            return ""
        if c.startswith(":>") or c.startswith(": >"):
            path = c.split(">", 1)[1].strip().split()[0]
            self.fs[path] = ""
            return ""
        if c.startswith("cat "):
            path = c[4:].split()[0]
            return str(self.fs.get(path, ""))
        if c.startswith("rm -f"):
            for a in c[len("rm -f"):].split():
                if a.endswith("*"):
                    pre = a[:-1]
                    for k in [k for k in self.fs if k.startswith(pre)]:
                        del self.fs[k]
                else:
                    self.fs.pop(a, None)
            return ""
        if c.startswith("pgrep"):
            return "1234" if self.scenario.get("running") else ""
        if c.startswith("[ -f "):
            path = c[len("[ -f "):].split("]")[0].strip()
            return "yes" if path in self.files else "no"
        if c.startswith("grep -rsl"):
            return "/vendor/etc/init/hw/init.rk30board.rc" if self.scenario.get("flash_service", True) else ""
        if c.startswith("grep -q"):
            return "yes" if self.scenario.get("flash_props_grep", True) else "no"
        if c.startswith("pm hide "):
            self.hidden.add(c.split()[2])
            return ""
        if c.startswith("pm unhide "):
            self.hidden.discard(c.split()[2])
            return ""
        if c.startswith("pm list packages"):
            toks = c.split()
            pkg = toks[-1]
            if "-d" in toks:
                return ""  # nothing disabled in these scenarios
            if pkg in self.hidden:
                return ""
            return "package:%s" % pkg
        if "dumpsys package" in c and "versionName" in c:
            return self.scenario.get("version_line", "versionName=2.8.1")
        return ""


def _silence():
    install.log = lambda *a, **k: None
    install.warn = lambda *a, **k: None


class ForgeProbeTests(unittest.TestCase):
    def setUp(self):
        self._time = install.time
        install.time = FakeClock()
        _silence()
        install.STATE["phase"] = "idle"

    def tearDown(self):
        install.time = self._time

    def test_probe_true_on_permissive_with_primitive(self):
        adb = FakeAdb()
        self.assertTrue(install.probe_forge(adb))
        # the probe must actually fire a flash_img self test (PRIMITIVE 1) before trusting the device
        self.assertTrue(any("ctl.start %s" % install.FORGE_SERVICE in c for c in adb.calls))

    def test_probe_false_when_enforcing(self):
        self.assertFalse(install.probe_forge(FakeAdb({"getenforce": "Enforcing"})))

    def test_probe_false_without_flash_img_script(self):
        self.assertFalse(install.probe_forge(FakeAdb({"files": {install.STOCK_UPDATER}})))

    def test_probe_false_without_stock_updater(self):
        self.assertFalse(install.probe_forge(FakeAdb({"files": {install.FORGE_SCRIPT}})))

    def test_probe_false_when_self_test_does_not_land(self):
        # the flash_img service is present but the dd does nothing (e.g. an untested model like the XL) -> fallback
        self.assertFalse(install.probe_forge(FakeAdb({"dd_works": False})))


class ForgeDeliveryTests(unittest.TestCase):
    def setUp(self):
        self._time = install.time
        install.time = FakeClock()
        _silence()
        install.STATE["phase"] = "idle"
        install.STATE["adb"] = None

    def tearDown(self):
        install.time = self._time

    def test_forge_delivery_runs_payload_as_root(self):
        adb = FakeAdb({"props": {"ro.build.display.id": "20260512-133707/2.8.1-abcdef"}})
        manifest = install.forge_manifest(adb, "2.8.1", None, None)
        log = install.run_root_payload_forge(adb, manifest, "install", set_owner=True)

        # the result mirrors the watcher path so install_gen2 parses it unchanged
        self.assertIn("pm install rc=0", log)
        self.assertIn("payload done", log)
        self.assertEqual(install.STATE["phase"], "idle")

        # PRIMITIVE 1: our payload zip was dd'd into the root only ota dir
        self.assertTrue(any("%s %s" % (install.FORGE_OF_PROP, install.UPDATE_ZIP) in c for c in adb.calls))
        self.assertTrue(adb.fs.get(install.UPDATE_ZIP))
        # PRIMITIVE 2: /cache/.update_verified was forged and the init trigger set
        self.assertTrue(any("%s %s" % (install.FORGE_OF_PROP, install.VERIFIED_FILE) in c for c in adb.calls))
        self.assertTrue(any("setprop %s %s" % (install.UPDATE_TRIGGER_PROP, install.UPDATE_ZIP) in c
                            for c in adb.calls))
        # stargate was hidden so the real verifier could not race, then unhidden on cleanup
        self.assertIn("pm hide %s" % install.STOCK, adb.calls)
        self.assertTrue(any(c.startswith("pm unhide %s" % install.STOCK) for c in adb.calls))
        # the trigger and vendor props were cleared on cleanup
        self.assertIn("setprop %s ''" % install.UPDATE_TRIGGER_PROP, adb.calls)
        self.assertEqual(adb.props.get(install.UPDATE_TRIGGER_PROP), "")

    def test_forge_delivery_does_not_need_official_zip(self):
        # no firmware zip anywhere; the forge path still delivers root
        adb = FakeAdb({"props": {"ro.build.display.id": "x/2.8.1"}})
        manifest = install.forge_manifest(adb, "2.8.1", None, None)
        log = install.run_root_payload_forge(adb, manifest, "install")
        self.assertIn("payload done", log)

    def test_forge_delivery_errors_and_cleans_up_when_payload_never_runs(self):
        # the dd works for the self test style copies but the stock updater never sources our payload
        # (model it by making the verified forge a no-op so /cache/.update_verified never becomes "1")
        adb = FakeAdb({"props": {"ro.build.display.id": "x/2.8.1"}})
        manifest = install.forge_manifest(adb, "2.8.1", None, None)

        orig = FakeAdb._maybe_run_updater
        FakeAdb._maybe_run_updater = lambda self: None  # the payload never starts
        try:
            with self.assertRaises(SystemExit):
                install.run_root_payload_forge(adb, manifest, "install")
        finally:
            FakeAdb._maybe_run_updater = orig
        # cleanup ran: stargate unhidden, trigger cleared, phase reset
        self.assertTrue(any(c.startswith("pm unhide %s" % install.STOCK) for c in adb.calls))
        self.assertEqual(adb.props.get(install.UPDATE_TRIGGER_PROP), "")
        self.assertEqual(install.STATE["phase"], "idle")


class ForgePrimitiveTests(unittest.TestCase):
    def setUp(self):
        self._time = install.time
        install.time = FakeClock()
        _silence()

    def tearDown(self):
        install.time = self._time

    def test_root_dd_copies_through_the_service(self):
        adb = FakeAdb()
        adb.fs["/data/local/tmp/src"] = "hello"
        adb.sh(": > /data/local/tmp/dst && chmod 666 /data/local/tmp/dst")
        install.root_dd(adb, "/data/local/tmp/src", "/data/local/tmp/dst")
        self.assertEqual(adb.fs["/data/local/tmp/dst"], "hello")

    def test_forge_stock_log_reads_root_only_log(self):
        adb = FakeAdb()
        adb.fs[install.STOCK_LOGS[0]] = "update ok line\n"
        self.assertIn("update ok line", install.forge_stock_log(adb))

    def test_forge_manifest_is_space_formatted(self):
        adb = FakeAdb({"props": {"ro.build.display.id": "x/2.8.1"}})
        m = install.forge_manifest(adb, "2.8.1", None, "buildid-1")
        self.assertIn('"name": "WallDisplayV2"', m)  # space after the colon disables mksh brace expansion
        self.assertIn(", ", m)
        self.assertEqual(json.loads(m)["name"], install.FW_NAME)
        self.assertEqual(json.loads(m)["build_id"], "buildid-1")

    def test_build_payload_omits_otacert_and_is_space_formatted(self):
        manifest = install.forge_manifest(FakeAdb({"props": {"ro.build.display.id": "x/2.8.1"}}),
                                          "2.8.1", None, "bid")
        with tempfile.TemporaryDirectory() as d:
            out = os.path.join(d, "payload.zip")
            install.build_payload(manifest, out, "install", set_owner=False)
            with zipfile.ZipFile(out) as z:
                names = z.namelist()
                self.assertIn("manifest.json", names)
                self.assertIn("META-INF/com/google/android/updater-script", names)
                # gate A stays trivially passing because the cert entry is absent
                self.assertNotIn("META-INF/com/android/otacert", names)
                self.assertEqual(z.read("manifest.json").decode(), manifest)


class SelectionTests(unittest.TestCase):
    def setUp(self):
        self._time = install.time
        install.time = FakeClock()
        _silence()

    def tearDown(self):
        install.time = self._time

    def test_prepare_gen2_picks_forge_without_official_zip(self):
        adb = FakeAdb({"props": {"ro.build.display.id": "x/2.8.1"}, "version_line": "versionName=2.8.1"})
        manifest, use_forge = install.prepare_gen2(adb, None, None, None, False)
        self.assertTrue(use_forge)
        self.assertEqual(json.loads(manifest)["name"], install.FW_NAME)

    def test_prepare_gen2_falls_back_to_watcher(self):
        # the forge primitive is missing (enforcing) so the watcher path is chosen; it needs a signed zip
        with tempfile.TemporaryDirectory() as d:
            fw = os.path.join(d, "fw.zip")
            official = '{ "name": "WallDisplayV2", "version": "2.6.0", "build_id": "20260101/2.6.0-aaa" }'
            with zipfile.ZipFile(fw, "w") as z:
                z.writestr("manifest.json", official)
            adb = FakeAdb({"getenforce": "Enforcing", "version_line": "versionName=2.6.0"})
            manifest, use_forge = install.prepare_gen2(adb, fw, None, None, False)
            self.assertFalse(use_forge)
            # the watcher path keeps the genuine compact-or-original manifest, not a forced forge one
            self.assertEqual(json.loads(manifest)["version"], "2.6.0")

    def test_prepare_gen2_watcher_requires_official_zip(self):
        adb = FakeAdb({"getenforce": "Enforcing", "version_line": "versionName=2.6.0"})
        with self.assertRaises(SystemExit):
            install.prepare_gen2(adb, None, None, None, False)


if __name__ == "__main__":
    unittest.main(verbosity=2)
