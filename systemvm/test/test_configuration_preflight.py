# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See NOTICE. Apache License, Version 2.0.
# http://www.apache.org/licenses/LICENSE-2.0
import copy
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch
import uuid

ROOT = Path(__file__).resolve().parents[1] / "debian/usr/local/lib/ablestack-storage"
sys.path.insert(0, str(ROOT))
import configuration_preflight as preflight
import configuration_transaction as transaction

class AdmissionTests(unittest.TestCase):
    def setUp(self):
        self.intent = {"protocol": "NFS", "instanceUuid": str(uuid.uuid4()), "revision": 2,
                       "action": "UPDATE", "resourceids": ["export"], "ackrequired": True}
        self.sample = {"memoryavailablebytes": 1024*preflight.MIB, "filesystems": [
            {"freebytes": 1024*preflight.MIB, "freeinodes": 1000, "readonly": False}],
            "busyvolumes": [], "connections": 1, "load1": .1, "cpucount": 2, "snapshotbytes": 13321, "observedat": time.time()}

    def test_implicit_smb_handoff_forces_current_drain_and_confirms_both_bindings(self):
        intent={"protocol":"SMB","instanceUuid":str(uuid.uuid4()),"revision":3,"action":"ENABLE",
                "smblistenerchange":True,"ports":[1445],"ackrequired":False,"drainrequired":False,
                "smbendpoint":{"listenip":"192.0.2.10","port":1445}}
        proof={"mode":"IMPLICIT_LEGACY","port":445,"sockets":[["0.0.0.0",445],["::",445]],"pid":41}
        with patch.object(transaction.SmbListenerProfiles,"implicit_legacy",return_value=proof), patch.object(preflight,"sample",return_value=self.sample) as sample:
            report=preflight.inspect(intent)
            self.assertEqual("BLOCKED",report["status"])
            self.assertTrue(report["impact"]["drainrequired"]);self.assertTrue(report["impact"]["ackrequired"])
            self.assertEqual(proof["sockets"],report["smblegacypreview"]["bindings"])
            self.assertEqual([445,1445],sample.call_args[0][0]["ports"])
            self.assertTrue(any(c["code"]=="DRAIN_REQUIRED" and c["blocking"] for c in report["checks"]))
    def test_legacy_identity_changes_invalidate_ack_but_resource_sample_changes_do_not(self):
        intent={"protocol":"SMB","instanceUuid":str(uuid.uuid4()),"revision":3,"action":"ENABLE","smblistenerchange":True}
        proof={"mode":"IMPLICIT_LEGACY","port":445,"sockets":[["0.0.0.0",445]],"pid":41}
        with patch.object(transaction.SmbListenerProfiles,"implicit_legacy",return_value=proof) as observe, patch.object(preflight,"sample",return_value={**self.sample,"connections":0}):
            first=preflight.inspect(intent);observe.return_value={**proof,"pid":42};second=preflight.inspect(intent)
            self.assertNotEqual(first["fingerprint"],second["fingerprint"])
    def test_managed_smb_and_observation_loss_keep_existing_admission_contract(self):
        intent={"protocol":"SMB","instanceUuid":str(uuid.uuid4()),"revision":3,"action":"ENABLE","smblistenerchange":True}
        with patch.object(transaction.SmbListenerProfiles,"implicit_legacy",return_value=None), patch.object(preflight,"sample",return_value=self.sample):
            report=preflight.inspect(intent);self.assertEqual("READY",report["status"])
            self.assertNotIn("smblegacypreview",report)
        with patch.object(transaction.SmbListenerProfiles,"implicit_legacy",side_effect=OSError("transport unavailable")):
            self.assertEqual("UNKNOWN",preflight.inspect(intent)["status"])

    def test_smb_delete_drain_counts_only_connections_on_selected_share(self):
        intent = {**self.intent, "protocol": "SMB", "action": "DELETE", "drainrequired": True,
                  "pathoperation": "deleteStorageSmbShare", "pathtarget": {"uuid": "target"}}
        desired_state = {"instanceUuid": intent["instanceUuid"], "shares": [
            {"uuid": "other", "name": "first"}, {"uuid": "target", "name": "second"}]}
        trees = {"1": {"service": "first"}, "2": {"service": "IPC$"}}
        with tempfile.TemporaryDirectory() as root:
            desired = Path(root) / "desired.json"
            desired.write_text(json.dumps(desired_state))
            with patch.object(preflight.subprocess, "run") as run:
                run.return_value = subprocess.CompletedProcess([], 0, json.dumps({"tcons": trees}), "")
                self.assertEqual(0, preflight.smb_share_connections(intent, desired))
                trees["3"] = {"service": "SECOND"}
                run.return_value.stdout = json.dumps({"tcons": trees})
                self.assertEqual(1, preflight.smb_share_connections(intent, desired))
                run.return_value.stdout = "{}"
                with self.assertRaisesRegex(ValueError, "SESSION_OBSERVATION_UNAVAILABLE"):
                    preflight.smb_share_connections(intent, desired)
                desired_state["shares"].pop(0)
                desired.write_text(json.dumps(desired_state))
                run.reset_mock()
                self.assertIsNone(preflight.smb_share_connections(intent, desired))
                run.assert_not_called()

    def report(self, **patches):
        return preflight.evaluate(self.intent, {**self.sample, **patches})

    def test_real_units_and_sparse_virtual_size_do_not_become_memory_or_root_requirements(self):
        baseline = self.report()
        self.assertEqual("READY", baseline["status"])
        self.intent["virtualSizeBytes"] = 10*1024**4
        self.assertEqual(baseline, self.report())

    def test_process_cgroup_limit_is_used_instead_of_only_host_memory(self):
        with tempfile.TemporaryDirectory() as temporary:
            base=Path(temporary);group=base/"v2/slice/agent";group.mkdir(parents=True)
            (base/"meminfo").write_text("MemAvailable: 1048576 kB\n")
            (base/"groups").write_text("0::/slice/agent\n")
            (group/"memory.max").write_text(str(256*preflight.MIB))
            (group/"memory.current").write_text(str(200*preflight.MIB))
            value=preflight.available_memory(base/"meminfo",base/"groups",base/"v2",base/"v1")
            self.assertEqual(56*preflight.MIB,value)

    def test_resource_failures_and_unknown_cannot_pass(self):
        for values, code in [
            ({"memoryavailablebytes": 1}, "MEMORY_LOW"),
            ({"filesystems": [{"freebytes":1,"freeinodes":1000,"readonly":False}]}, "SPACE_LOW"),
            ({"filesystems": [{"freebytes":10**9,"freeinodes":1000,"readonly":True}]}, "FILESYSTEM_READONLY"),
            ({"busyvolumes": ["data"]}, "VOLUME_PREPARATION_ACTIVE"),
        ]:
            with self.subTest(code=code):
                report=self.report(**values)
                self.assertEqual("BLOCKED",report["status"])
                self.assertTrue(any(x["code"]==code and x["blocking"] for x in report["checks"]))
        with patch.object(preflight,"sample",side_effect=OSError("unavailable")):
            self.assertEqual("UNKNOWN",preflight.inspect(self.intent)["status"])

    def test_drain_and_load_are_distinct_and_fingerprint_ignores_sample_drift(self):
        self.intent["drainrequired"]=True
        self.assertEqual("BLOCKED",self.report()["status"])
        self.intent["drainrequired"]=False
        high=self.report(load1=20)
        self.assertEqual("READY",high["status"])
        self.assertTrue(any(c["code"]=="LOAD_HIGH" for c in high["checks"]))
        self.assertEqual(self.report()["fingerprint"],self.report(memoryavailablebytes=2*1024**3)["fingerprint"])
        first=self.report()["fingerprint"];self.intent["revision"]=3
        self.assertNotEqual(first,self.report()["fingerprint"])

    def test_gate_rejects_before_snapshot_apply_or_restore(self):
        with tempfile.TemporaryDirectory() as directory:
            counts=[]
            class Gated(transaction.RuntimeAdapter):
                def snapshot(self,p):counts.append("snapshot")
                def apply(self,p):counts.append("apply")
                def restore(self):counts.append("restore")
            payload={"instanceUuid":str(uuid.uuid4()),"operationid":str(uuid.uuid4()),"baseRevision":0,"targetRevision":1,
                     "before":{},"candidate":{"nfs export apply":{}},"preflight":self.intent}
            with patch.object(preflight,"sample",return_value={**self.sample,"memoryavailablebytes":1}):
                result=transaction.Transaction(Path(directory),Gated).execute("apply",payload)
            self.assertEqual("ROLLED_BACK",result["state"])
            self.assertEqual("NOT_NEEDED",result["rollback"]["state"])
            self.assertEqual("MEMORY_LOW",result["originalfailure"]["code"])
            self.assertEqual([],counts)

    def test_bounded_child_drains_output_without_persisting_raw_secrets(self):
        with tempfile.TemporaryDirectory() as directory:
            private=Path(directory)
            transaction.atomic_json(private/"request.json",{"executionProfile":{"softdeadlineseconds":300}})
            original=subprocess.Popen
            program="import os,json; [os.write(1,b'x'*8192+b'\\n') for _ in range(1152)]; print(json.dumps({'success':True,'password':'private-sentinel'}))"
            with patch.object(transaction.subprocess,"Popen",side_effect=lambda *a,**kw: original([sys.executable,"-c",program],**kw)):
                transaction.run_child(private,"nfs export apply",0)
            result=json.loads((private/"runner-result.json").read_text())
            self.assertTrue(result["outputTruncated"])
            self.assertEqual({"success":True},result["result"])
            self.assertNotIn("private-sentinel",(private/"runner-result.json").read_text())
            progress=json.loads((private/"runner-progress.json").read_text())
            self.assertFalse(progress["cancellationSupported"])
            self.assertEqual(300,round(progress["softDeadlineAt"]-progress["startedAt"]))

    def test_getter_observes_live_worker_overdue_without_any_writes(self):
        with tempfile.TemporaryDirectory() as directory:
            payload={"instanceUuid":str(uuid.uuid4()),"operationid":str(uuid.uuid4())}
            tx=transaction.Transaction(Path(directory))
            _,private,status=tx.paths(payload);private.mkdir(parents=True)
            identity={"pid":__import__("os").getpid(),"boot":Path("/proc/sys/kernel/random/boot_id").read_text().strip(),
                      "start":Path("/proc/self/stat").read_text().split()[21]}
            transaction.atomic_json(status,{"operationid":payload["operationid"],"state":"RUNNING","phase":"APPLYING"})
            transaction.atomic_json(private/"runner-progress.json",{"child":identity,"heartbeatAt":time.time(),"softDeadlineAt":time.time()-1})
            before={p.name:p.read_bytes() for p in private.iterdir()}
            view=tx.show(payload)
            self.assertTrue(view["workerActive"]);self.assertTrue(view["execution"]["overdue"])
            self.assertFalse(view["cancellationSupported"])
            self.assertEqual(before,{p.name:p.read_bytes() for p in private.iterdir()})

if __name__=="__main__":
    unittest.main(verbosity=2)
