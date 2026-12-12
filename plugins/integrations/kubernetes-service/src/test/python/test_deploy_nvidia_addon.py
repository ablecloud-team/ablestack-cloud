# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations

import importlib.machinery
import importlib.util
import pathlib
import unittest
from unittest.mock import patch


source = pathlib.Path(__file__).resolve().parents[2] / "main/resources/script/deploy-cks-nvidia-addon"
loader = importlib.machinery.SourceFileLoader("nvidia_addon", str(source))
spec = importlib.util.spec_from_loader(loader.name, loader)
addon = importlib.util.module_from_spec(spec)
loader.exec_module(addon)
VM_UUID = "76a2c479-2e7b-4abb-907a-a0a6c2351910"


def node(labels=None, count="1", uuid=VM_UUID):
    return {
        "metadata": {"labels": labels or {}},
        "spec": {"providerID": "external-cloudstack://" + uuid},
        "status": {"conditions": [{"type": "Ready", "status": "True"}],
                   "allocatable": {"nvidia.com/gpu": count}},
    }


class DeployNvidiaAddonTest(unittest.TestCase):
    def test_worker_labels_match_authoritative_vm_identity(self):
        nodes = {"gpu-worker": node(), "cpu-worker": node({addon.LABEL: "true"})}
        with patch.object(addon, "node_list", return_value=nodes), patch.object(addon, "kubectl") as client:
            addon.select_workers({"gpu-worker": {"uuid": VM_UUID}})
        self.assertEqual([call.args for call in client.call_args_list], [
            ("label", "node", "gpu-worker", addon.LABEL + "=true", "--overwrite"),
            ("label", "node", "cpu-worker", addon.LABEL + "-"),
        ])

    def test_same_name_with_different_vm_identity_never_gets_label(self):
        nodes = {"gpu-worker": node(uuid="86a2c479-2e7b-4abb-907a-a0a6c2351910")}
        with patch.object(addon, "node_list", return_value=nodes), patch.object(addon, "kubectl") as client:
            with self.assertRaises(addon.ReconcileError):
                addon.select_workers({"gpu-worker": {"uuid": VM_UUID}})
        client.assert_not_called()

    def test_external_runtime_class_is_not_adopted(self):
        with patch.object(addon, "get", return_value={"metadata": {"name": "nvidia"}}):
            with self.assertRaisesRegex(addon.ReconcileError, "managed outside Mold"):
                addon.verify_ownership()

    def test_exact_allocatable_count_completes_readiness(self):
        ds = {"metadata": {"generation": 2}, "status": {"observedGeneration": 2, "numberReady": 1, "desiredNumberScheduled": 1}}
        with patch.object(addon, "get", return_value=ds), patch.object(addon, "node_list", return_value={"gpu-worker": node()}):
            addon.wait_until_ready({"gpu-worker": {"uuid": VM_UUID, "count": 1}})


if __name__ == "__main__":
    unittest.main()
