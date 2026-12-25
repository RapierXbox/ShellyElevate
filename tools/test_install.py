#!/usr/bin/env python3
"""unit tests for the gen2 Mali delivery in install.py (standard library only).

these mock the Adb class (.sh/.run/.push) with an in-memory device so the delivery and the
obfuscated root script can be exercised with no real hardware. run with:
    python -m unittest test_install    (from the tools/ directory)
    python test_install.py
"""

import base64
import io
import os
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import install  # noqa: E402


DEFAULT_PAYLOAD_LOG = "\n".join([
    "payload uid: uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0",
    "installing app",
    "pm install rc=0",
    "device owner files ready: 1",
    "sync",
    "payload done",
]) + "\n"


def _apk():
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("classes.dex", b"LShellyDeviceAdminReceiver;")
    return buf.getvalue()


class FakeAdb:
    """mock of install.Adb; records calls and simulates the helper running the payload."""

    def __init__(self, scenario=None):
        self.scenario = dict(scenario or {})
        self.fs = dict(self.scenario.get("fs", {}))
        self.props = dict(self.scenario.get("props", {}))
        self.files = set(self.scenario.get("files", {install.STOCK_UPDATER}))
        self.calls = []
        self.uploads = []

    def getprop(self, name):
        return self.props.get(name, "")

    def push(self, local, remote, check=True):
        with open(local, "rb") as fh:
            data = fh.read()
        self.uploads.append((remote, data))
        self.fs[remote] = data
        return None

    def run(self, *args, check=False, timeout=120):
        return None

    def sh(self, cmd, timeout=120):
        self.calls.append(cmd)
        return self._handle(cmd.strip())

    def _handle(self, c):
        if c == "getenforce":
            return self.scenario.get("getenforce", "Permissive")
        if c.startswith("[ -c /dev/mali0 ]"):
            return "yes" if self.scenario.get("mali", True) else "no"
        if c.startswith("[ -f ") and install.STOCK_UPDATER in c:
            return "yes" if install.STOCK_UPDATER in self.files else "no"
        if c == install.MALI_CLEAN or c == install.MALI_CLEANUP:
            names = c[len("rm -f "):].split(";")[0].split()
            for name in names:
                self.fs.pop(name, None)
            return ""
        if c == install.MALI_PREPARE:
            return ""
        if c.startswith(install.MALI_BIN + " -w "):
            if not self.scenario.get("root_works", True):
                return "[-] JOB_SUBMIT: Operation not permitted"
            self.fs[install.PAYLOAD_LOG] = self.scenario.get("payload_log", DEFAULT_PAYLOAD_LOG)
            return "[*] payload rc=0"
        if c.startswith("cat " + install.PAYLOAD_LOG):
            return str(self.fs.get(install.PAYLOAD_LOG, ""))
        if c.startswith("pgrep -f"):
            return "1234" if self.scenario.get("running") else ""
        if c.startswith("pm path "):
            return "package:/data/app/x/base.apk" if self.scenario.get("installed", False) else ""
        if c.startswith("pm list packages"):
            return "package:%s" % install.STOCK
        if c.startswith("dumpsys package") and "versionName" in c:
            return self.scenario.get("version_line", "versionName=2.8.1")
        if "dumpsys device_policy" in c:
            return self.scenario.get("owner_dump", "")
        if c.startswith("[ -f ") and "/se_probe" in c:
            return "yes"
        return ""


def _silence():
    install.log = lambda *a, **k: None
    install.warn = lambda *a, **k: None


class MaliPrimitiveTests(unittest.TestCase):
    def setUp(self):
        _silence()
        install.STATE["phase"] = "idle"
        install.STATE["adb"] = None

    def test_helper_binary_is_present_arm64_elf(self):
        with open(install.MALI_BIN_LOCAL, "rb") as fh:
            head = fh.read(4)
        self.assertEqual(head, b"\x7fELF")
        self.assertGreater(os.path.getsize(install.MALI_BIN_LOCAL), 100000)

    def test_root_script_is_obfuscated_and_decodes_to_payload(self):
        wrapped = install.root_script("install", set_owner=True)
        self.assertTrue(wrapped.startswith("#!/system/bin/sh\n"))
        self.assertIn("base64 packed", wrapped)
        self.assertIn("right to repair", wrapped)
        self.assertIn("Shelly", wrapped)
        self.assertIn("Allterco", wrapped)
        self.assertNotIn("pm install -r -g -d", wrapped)
        blob = wrapped.split("<<'SE_OBFUSCATED_BLOB_END'\n", 1)[1].split("\nSE_OBFUSCATED_BLOB_END", 1)[0]
        plain = base64.b64decode(blob).decode()
        self.assertIn('pm install -r -g -d "/data/local/tmp/ShellyElevateV2.apk"', plain)
        self.assertIn("device owner files ready: 1", plain)
        self.assertEqual(plain, install.payload_script("install", set_owner=True))
        for marker in ("TMPDIR", "PKGNAME", "ADMINCOMP", "OWNERFILES", "STOCKRE", "PORTNUM", "VERSIONLINE"):
            self.assertNotIn(marker, plain)
        restore = install.root_script("restore")
        blob = restore.split("<<'SE_OBFUSCATED_BLOB_END'\n", 1)[1].split("\nSE_OBFUSCATED_BLOB_END", 1)[0]
        self.assertNotIn("pm install", base64.b64decode(blob).decode())
        self.assertIn("chattr -i", base64.b64decode(blob).decode())

    def test_require_mali_preconditions(self):
        install.require_mali(FakeAdb())  # permissive, /dev/mali0 present, stock updater present
        for scenario in (
            {"getenforce": "Enforcing"},
            {"mali": False},
            {"files": set()},
        ):
            with self.assertRaises(SystemExit):
                install.require_mali(FakeAdb(scenario))
        old = install.MALI_BIN_LOCAL
        try:
            install.MALI_BIN_LOCAL = "/nonexistent/se_mali_root"
            with self.assertRaises(SystemExit):
                install.require_mali(FakeAdb())
        finally:
            install.MALI_BIN_LOCAL = old

    def test_run_root_payload_uses_helper_and_cleans_up(self):
        adb = FakeAdb({"props": {"ro.build.display.id": "20260512-133707/2.8.1-abcdef"}})
        log = install.run_root_payload(adb, "install", set_owner=True)
        self.assertIn("pm install rc=0", log)
        self.assertIn("payload done", log)
        self.assertEqual(install.STATE["phase"], "idle")
        self.assertTrue(any(c.startswith(install.MALI_BIN + " -w ") for c in adb.calls))
        self.assertIn(install.MALI_PREPARE, adb.calls)
        self.assertIn(install.MALI_CLEANUP, adb.calls)
        uploaded = dict(adb.uploads)
        self.assertEqual(uploaded[install.MALI_BIN][:4], b"\x7fELF")
        blob = uploaded[install.MALI_SCRIPT].decode()
        self.assertIn("right to repair", blob)

    def test_run_root_payload_errors_and_cleans_up_when_helper_fails(self):
        adb = FakeAdb({"root_works": False})
        with self.assertRaises(SystemExit):
            install.run_root_payload(adb, "install")
        self.assertIn(install.MALI_CLEANUP, adb.calls)
        self.assertEqual(install.STATE["phase"], "idle")

    def test_run_root_payload_refuses_while_an_update_check_runs(self):
        adb = FakeAdb({"running": True})
        with self.assertRaises(SystemExit):
            install.run_root_payload(adb, "install")
        self.assertFalse(adb.uploads)

    def test_install_gen2_pushes_apk_runs_payload_and_reboots(self):
        with tempfile.TemporaryDirectory() as d:
            apk = os.path.join(d, "app.apk")
            with open(apk, "wb") as fh:
                fh.write(_apk())
            adb = FakeAdb({"installed": True})
            install.reboot_and_wait = lambda a: None
            install.grant_permissions = lambda a, sdk: None
            install.enable_adb_wifi = lambda a: None
            install.install_gen2(adb, apk, set_device_owner=False)
            uploaded = dict(adb.uploads)
            self.assertIn(install.PAYLOAD_APK, uploaded)
            self.assertEqual(uploaded[install.PAYLOAD_APK], _apk())

    def test_install_gen2_refuses_old_apk_for_owner(self):
        with tempfile.TemporaryDirectory() as d:
            apk = os.path.join(d, "app.apk")
            buf = io.BytesIO()
            with zipfile.ZipFile(buf, "w") as z:
                z.writestr("classes.dex", b"nothing")
            with open(apk, "wb") as fh:
                fh.write(buf.getvalue())
            with self.assertRaises(SystemExit):
                install.install_gen2(FakeAdb(), apk, set_device_owner=True)

    def test_probe_gen2_runs_probe_and_pulls_files(self):
        adb = FakeAdb({"payload_log": "payload uid: uid=0(root)\ncopied /x\npayload done\n"})
        adb.sh = lambda cmd, timeout=120: (self._probe_sh(adb, cmd))
        with tempfile.TemporaryDirectory() as d:
            install.probe_gen2(adb, d)
            self.assertTrue(os.path.exists(os.path.join(d, "dumpsys_device_policy.txt")))

    def _probe_sh(self, adb, cmd):
        adb.calls.append(cmd)
        if cmd == "ls /data/local/tmp":
            return "se_probe_ls.txt"
        if cmd.startswith("pull ") or cmd.startswith("rm -f "):
            return ""
        return FakeAdb._handle(adb, cmd)


class SelectionTests(unittest.TestCase):
    def setUp(self):
        _silence()

    def test_detect_method_gen2(self):
        adb = FakeAdb({"props": {"ro.build.version.sdk": "30", "ro.product.model": "Jenna"}})
        adb.sh = lambda cmd, timeout=120: "2000" if cmd == "id -u" else FakeAdb._handle(adb, cmd)
        adb.run = lambda *a, **k: type("P", (), {"stdout": "cannot run as root in production builds"})()
        self.assertEqual(install.detect_method(adb), "gen2")

    def test_cli_has_no_official_zip_option(self):
        import inspect
        src = inspect.getsource(install.main)
        self.assertNotIn("--official-zip", src)
        self.assertIn("--restore-owner", src)


if __name__ == "__main__":
    unittest.main(verbosity=2)
