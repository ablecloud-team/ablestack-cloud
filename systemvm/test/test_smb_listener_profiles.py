# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file distributed
# with this work for additional information regarding copyright ownership.
# The ASF licenses this file under the Apache License, Version 2.0
# http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS.
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
import uuid

MODULE = Path(os.environ.get("CONFIGURATION_MODULE", Path(__file__).resolve().parents[1] /
              "debian/usr/local/lib/ablestack-storage/configuration_transaction.py"))
spec = importlib.util.spec_from_file_location("configuration_transaction", MODULE)
configuration = importlib.util.module_from_spec(spec)
spec.loader.exec_module(configuration)


class SmbListenerLaunchTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.controller = configuration.SmbListenerProfiles(self.root / "profiles", self.root / "base.conf")
        self.endpoint = {"id": str(uuid.uuid4()), "listenIp": "192.0.2.10", "port": 445}
        self.row = self.controller.record(self.endpoint)

    def tearDown(self):
        self.temp.cleanup()

    def test_share_membership_requires_unchanged_acl_and_endpoints(self):
        old_share = {"uuid": "old", "acls": [
            {"principal": "reader", "permission": "READ_ONLY", "config": {"passwordSupplied": True}}]}
        additional = {"uuid": "new", "acls": [{"principal": "writer", "password": "fixture"}]}
        old = {"listeners": [self.endpoint], "shares": [old_share]}
        new = {**old, "shares": [old_share, additional]}
        def membership(before, after):
            return configuration.smb_share_membership_change({
                "before": {"smb share apply": before}, "candidate": {"smb share apply": after}})
        self.assertTrue(membership(old, new))
        self.assertTrue(membership(new, old))
        self.assertFalse(membership(old, {**new, "listeners": [{**self.endpoint, "port": 1445}]}))
        self.assertFalse(membership(old, {**new, "shares": [{**old_share, "readOnly": True}, additional]}))
        changed = {**old_share, "acls": [{**old_share["acls"][0], "password": "fixture"}]}
        self.assertFalse(membership(old, {**new, "shares": [changed, additional]}))

    def test_share_membership_reload_keeps_owned_process(self):
        instance = str(uuid.uuid4())
        value = {"instanceUuid": instance, "listeners": [self.endpoint]}
        configuration.atomic_json(self.controller.manifest,
                                  {"instanceUuid": instance, "profiles": {self.row["key"]: self.row}})
        with patch.object(self.controller, "raw_pid", return_value=234), \
             patch.object(self.controller, "pid", return_value=234), \
             patch.object(self.controller, "ready", return_value=True), \
             patch.object(self.controller, "configuration", return_value=self.root / "binding.conf"), \
             patch.object(self.controller, "verify") as verify, \
             patch.object(self.controller, "stop") as stop, \
             patch.object(self.controller, "start") as start, \
             patch.object(configuration, "checked") as checked:
            self.controller.refresh(value, share_membership_only=True)
        stop.assert_not_called()
        start.assert_not_called()
        verify.assert_called_once()
        self.assertEqual(["reload-config", "ping"], [c.args[0][-1] for c in checked.call_args_list[1:]])
        self.assertTrue(all(c.args[0][-2] == "234" for c in checked.call_args_list[1:]))

    def test_share_membership_rollback_replays_before_without_stopping_smb(self):
        before = {"smb share apply": {"shares": [{"uuid": "original"}]}}
        candidate = {"smb share apply": {"shares": [{"uuid": "original"}, {"uuid": "new"}]}}
        adapter = configuration.RuntimeAdapter(self.root)
        configuration.atomic_json(adapter.snapshot_path, {"kernel": {}, "metadata": {}})
        configuration.atomic_json(adapter.payload_path, {"before": before, "candidate": candidate})
        configuration.atomic_json(self.controller.manifest, {})
        configuration.atomic_json(self.root / "pathbindings.json", {})
        paths = Mock()
        paths.journal_value.return_value = {}
        paths.rows.return_value = []
        with patch.object(configuration, "SmbListenerProfiles", return_value=self.controller), \
             patch.object(self.controller, "stop_all") as stop, \
             patch.object(adapter, "path_bindings", return_value=paths), \
             patch.multiple(adapter, restore_files=Mock(), restore_accounts=Mock(),
                            capture_new_ports_for_restore=Mock(), restore_kernel=Mock(),
                            restore_lio_credentials=Mock(), apply=Mock(),
                            cleanup_new_backstores=Mock(), restore_alias_mounts=Mock(),
                            restore_network=Mock()):
            adapter.restore()
            adapter.apply.assert_called_once_with(before)
        paths.rollback.assert_called_once_with()
        self.assertTrue(configuration.load(self.root / "path-restore.json")["restoring"])
        stop.assert_not_called()

    @unittest.skipUnless(hasattr(os, "setsid"), "Linux/systemd execution contract")
    def test_systemd_session_leader_does_not_run_samba_setsid_again(self):
        """The old smbd -F invocation fails EPERM before socket creation.

        Exercise the real kernel constraint, then emulate Samba's documented
        no-process-group decision at the systemd-run boundary.  The SystemVM
        integration test additionally executes the installed smbd binary.
        """
        failure = subprocess.run([sys.executable, "-c", "import os;os.setsid()"],
                                 start_new_session=True, capture_output=True, text=True)
        self.assertNotEqual(0, failure.returncode)
        self.assertIn("Operation not permitted", failure.stderr)
        calls = []
        def launcher(args, *unused, **kw):
            calls.append(args)
            if args[0] == "systemd-run":
                code = "import os;" + ("pass" if "--no-process-group" in args else "os.setsid()")
                subprocess.run([sys.executable, "-c", code], start_new_session=True, check=True,
                               capture_output=True)
            return b""
        with patch.object(self.controller, "ready", side_effect=[False, True]), \
             patch.object(self.controller, "sockets", return_value=set()), \
             patch.object(self.controller, "configuration", return_value=self.root / "binding.conf"), \
             patch.object(configuration, "checked", side_effect=launcher):
            self.controller.start(self.row, {self.row["key"]: self.row})
        start = calls[0]
        self.assertEqual("systemd-run", start[0])
        self.assertIn("--property=KillMode=control-group", start)
        self.assertIn("--property=Restart=no", start)
        self.assertIn("--unit=" + self.row["unit"], start)
        self.assertIn("--no-process-group", start)

    def test_live_owned_tuple_is_not_started_twice(self):
        with patch.object(self.controller, "ready", return_value=True), \
             patch.object(configuration, "checked") as run:
            self.controller.start(self.row, {self.row["key"]: self.row})
            run.assert_not_called()

    def test_conflicting_socket_is_rejected_before_any_process_start(self):
        with patch.object(self.controller, "ready", return_value=False), \
             patch.object(self.controller, "sockets", return_value={("0.0.0.0", 445)}), \
             patch.object(configuration, "checked") as run:
            with self.assertRaisesRegex(configuration.Rejected, "SMB_ENDPOINT_IN_USE"):
                self.controller.start(self.row, {self.row["key"]: self.row})
            run.assert_not_called()

    def test_corrupt_unit_identity_cannot_select_another_service(self):
        with self.assertRaisesRegex(configuration.Rejected, "SMB_PROFILE_IDENTITY_CHANGED"):
            self.controller.raw_pid(dict(self.row, unit="ssh.service"))

    def test_null_defaults_are_a_single_tuple_but_different_ports_are_distinct(self):
        a = dict(self.endpoint, listenIp=None, port=None)
        b = dict(a, id=str(uuid.uuid4()), listenIp="0.0.0.0", port=445)
        with self.assertRaisesRegex(configuration.Rejected, "DUPLICATE_SMB_ENDPOINT"):
            self.controller.normalized({"listeners": [a, b]})
        b["port"] = 1445
        self.assertEqual(2, len(self.controller.normalized({"listeners": [a, b]})))

    def test_only_new_secondary_with_matching_persisted_nic_identity_is_owned(self):
        original = [{"ifname": "eth0", "address": "02:00:00:00:00:01",
                     "addr_info": [{"local": "192.0.2.1", "prefixlen": 24}]}]
        current = [{**original[0], "addr_info": original[0]["addr_info"] + [
            {"local": "192.0.2.10", "prefixlen": 24, "secondary": True}]}]
        entry = {"listenIp": "192.0.2.10", "macAddress": "02:00:00:00:00:01", "prefixlen": 24}
        configuration.atomic_json(self.root / "network-endpoints.json", {"endpoints": [entry]})
        state = {}
        with patch.object(configuration, "checked", return_value=json.dumps(current).encode()):
            self.controller.remember_added_aliases(state, [self.endpoint], original)
        self.assertEqual({"192.0.2.10"}, set(state["ownedAliases"]))
        state = {}
        with patch.object(configuration, "checked", return_value=json.dumps(current).encode()):
            self.controller.remember_added_aliases(state, [self.endpoint], current)
        self.assertEqual({}, state["ownedAliases"])

    def test_release_requires_secondary_and_does_not_replay_after_boot(self):
        ip = "192.0.2.10"
        alias = {"listenIp": ip, "interface": "eth0", "macAddress": "02:00:00:00:00:01", "prefixlen": 24}
        state = {"instanceUuid": str(uuid.uuid4()), "profiles": {}, "ownedAliases": {ip: alias}}
        path = self.root / "network-endpoints.json"
        configuration.atomic_json(path, {"endpoints": [alias]})
        current = [{"ifname": "eth0", "address": alias["macAddress"], "addr_info": [
            {"local": "192.0.2.1", "prefixlen": 24}, {"local": ip, "prefixlen": 24, "secondary": True}]}]
        with patch.object(configuration, "checked", side_effect=[json.dumps(current).encode(), b""]) as commands:
            self.controller.release_owned_aliases(state, {"listeners": [], "releaseAddresses": [ip]})
            self.assertEqual(["ip", "addr", "del", ip + "/24", "dev", "eth0"], commands.call_args_list[1].args[0])
        self.assertEqual([], configuration.load(path)["endpoints"])
        self.assertEqual({}, state["ownedAliases"])
        value = {"instanceUuid": state["instanceUuid"], "listeners": [], "releaseAddresses": [ip]}
        operation = str(uuid.uuid4())
        configuration.atomic_json(self.controller.manifest, {**state, "pending": {
            "operationid": operation, "wanted": [], "value": value}})
        with patch.object(self.controller, "release_owned_aliases"):
            self.controller.commit(operation)
        self.assertNotIn("releaseAddresses", configuration.load(self.controller.desired))

    def test_listener_only_commit_persists_full_replayable_policy_without_request_hint(self):
        operation = str(uuid.uuid4())
        policy = {"instanceUuid": str(uuid.uuid4()), "enabled": True, "listenerOnly": True,
                  "listeners": [], "shares": [{"uuid": str(uuid.uuid4()), "name": "kept",
                  "config": {"pathBindingVersion": 1, "ownerUid": 1001},
                  "acls": [{"principal": "existing-user", "permission": "READ_WRITE"}]}]}
        configuration.atomic_json(self.controller.manifest, {"profiles": {}, "pending": {
            "operationid": operation, "wanted": [], "value": policy}})
        with patch.object(configuration, "checked") as commands:
            self.controller.commit(operation)
        stored = configuration.load(self.controller.desired)
        self.assertNotIn("listenerOnly", stored)
        self.assertEqual({k: v for k, v in policy.items() if k != "listenerOnly"}, stored)
        self.assertTrue(policy["listenerOnly"])
        commands.assert_not_called()  # No user, ACL, ownership or daemon action at commit.
        self.assertEqual(0o600, self.controller.desired.stat().st_mode & 0o777)

    def test_primary_manual_or_still_bound_alias_cannot_be_released(self):
        ip = self.endpoint["listenIp"]
        with self.assertRaisesRegex(configuration.Rejected, "SMB_ALIAS_RELEASE_NOT_OWNED"):
            self.controller.release_owned_aliases({"ownedAliases": {}}, {"releaseAddresses": [ip]})
        alias = {"listenIp": ip, "interface": "eth0", "macAddress": "02:00:00:00:00:01", "prefixlen": 24}
        state = {"profiles": {}, "ownedAliases": {ip: alias}}
        value = {"listeners": [self.endpoint], "releaseAddresses": [ip]}
        with self.assertRaisesRegex(configuration.Rejected, "SMB_ALIAS_RELEASE_NOT_OWNED"):
            self.controller.release_owned_aliases(state, value)
        configuration.atomic_json(self.root / "network-endpoints.json", {"endpoints": [alias]})
        primary = [{"ifname": "eth0", "address": alias["macAddress"],
                    "addr_info": [{"local": ip, "prefixlen": 24}]}]
        with patch.object(configuration, "checked", return_value=json.dumps(primary).encode()) as commands:
            with self.assertRaisesRegex(configuration.Rejected, "SMB_ALIAS_RELEASE_NOT_SECONDARY"):
                self.controller.release_owned_aliases(state, {"listeners": [], "releaseAddresses": [ip]})
            self.assertEqual(1, commands.call_count)

class SmbLegacyRollbackTests(unittest.TestCase):
    def setUp(self):
        import base64
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.controller = configuration.SmbListenerProfiles(self.root / "profiles", self.root / "smb.conf")
        self.controller.base.write_text("[global]\n smb ports = 445\n")
        self.controller.desired.parent.mkdir(parents=True)
        self.value = {"instanceUuid": str(uuid.uuid4()), "listenerOnly": True,
                      "listeners": [{"id": str(uuid.uuid4()), "listenIp": "0.0.0.0", "port": 445}]}
        self.controller.desired.write_text(json.dumps(self.value))
        files = {}
        for path in (self.controller.base, self.controller.desired):
            s = path.stat()
            files[str(path)] = {"content": base64.b64encode(path.read_bytes()).decode(),
                                "mode": s.st_mode & 0o777, "uid": s.st_uid, "gid": s.st_gid}
        self.snapshot = {"files": files, "metadata": {}}
        self.read_bytes = Path.read_bytes

    def tearDown(self):
        self.temp.cleanup()

    def verify(self, config=None, pid=123):
        def read(path):
            if str(path) == "/proc/123/cmdline":
                return b"/usr/sbin/smbd\0--configfile=" + os.fsencode(config or self.controller.base) + b"\0"
            return self.read_bytes(path)
        with patch.object(self.controller, "pid", return_value=pid), \
             patch.object(self.controller, "sockets", return_value={("0.0.0.0", 445)}), \
             patch.object(Path, "read_bytes", new=read), \
             patch.object(self.controller, "start") as start, patch.object(self.controller, "stop") as stop:
            self.controller.verify_legacy_restored(self.value, self.snapshot)
            start.assert_not_called(); stop.assert_not_called()

    def test_manifest_was_never_created_and_unchanged_owned_legacy_is_restored(self):
        self.verify()
        self.assertFalse(self.controller.manifest.exists())

    def test_missing_or_changed_before_configuration_cannot_be_accepted(self):
        image = self.snapshot["files"].pop(str(self.controller.base))
        with self.assertRaisesRegex(configuration.Rejected, "SMB_LEGACY_BEFORE_IMAGE_UNAVAILABLE"):
            self.verify()
        self.snapshot["files"][str(self.controller.base)] = image
        self.controller.base.write_text("changed")
        with self.assertRaisesRegex(configuration.Rejected, "SMB_LEGACY_BEFORE_IMAGE_CHANGED"):
            self.verify()

    def test_wrong_instance_listener_process_or_running_configuration_cannot_be_accepted(self):
        with self.assertRaisesRegex(configuration.Rejected, "SMB_LEGACY_BINDING_UNCONFIRMED"):
            self.verify(pid=None)
        with self.assertRaisesRegex(configuration.Rejected, "SMB_LEGACY_CONFIGURATION_UNCONFIRMED"):
            self.verify(config=self.root / "other.conf")
        self.snapshot["smbListeners"] = {"listeners": [{"id": self.value["listeners"][0]["id"], "pid": 122}]}
        with self.assertRaisesRegex(configuration.Rejected, "SMB_LEGACY_PROCESS_CHANGED"):
            self.verify()
        self.snapshot.pop("smbListeners")
        self.value["instanceUuid"] = str(uuid.uuid4())
        with self.assertRaisesRegex(configuration.Rejected, "SMB_LEGACY_IDENTITY_UNCONFIRMED"):
            self.verify()

    def test_a_missing_managed_manifest_does_not_fall_back_to_legacy(self):
        self.snapshot["files"][str(self.controller.manifest)] = {}
        with self.assertRaisesRegex(configuration.Rejected, "SMB_PROFILE_BEFORE_IMAGE_MISSING"):
            self.verify()

    def test_runtime_adapter_uses_before_image_for_failed_first_migration(self):
        private = self.root / "operation"
        private.mkdir()
        adapter = configuration.RuntimeAdapter(private)
        configuration.atomic_json(adapter.payload_path, {"instanceUuid": self.value["instanceUuid"],
            "before": {"smb share apply": self.value}, "candidate": {"smb share apply": self.value}})
        configuration.atomic_json(adapter.snapshot_path, self.snapshot)
        with patch.object(configuration, "SmbListenerProfiles", return_value=self.controller), \
             patch.object(self.controller, "verify_legacy_restored", wraps=self.controller.verify_legacy_restored), \
             patch.object(adapter, "verify") as managed:
            def read(path):
                if str(path) == "/proc/123/cmdline":
                    return b"/usr/sbin/smbd\0--configfile=" + os.fsencode(self.controller.base) + b"\0"
                return self.read_bytes(path)
            with patch.object(self.controller, "pid", return_value=123), \
                 patch.object(self.controller, "sockets", return_value={("0.0.0.0", 445)}), \
                 patch.object(Path, "read_bytes", new=read):
                adapter.verify_restored()
            managed.assert_not_called()


if __name__ == "__main__":
    unittest.main()
