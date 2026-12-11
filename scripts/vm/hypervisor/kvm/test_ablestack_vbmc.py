#!/usr/bin/env python3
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
# under the License.
from contextlib import nullcontext
import importlib.util
import json
from pathlib import Path
import tempfile
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch, Mock

spec = importlib.util.spec_from_file_location('vbmc_lifecycle', Path(__file__).with_name('ablestack_vbmc.py'))
vbmc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(vbmc)


class LifecycleTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.patch = patch.object(vbmc, 'ROOT', self.root)
        self.patch.start()
        self.addCleanup(self.patch.stop)
        self.item = dict(name='i-2-99-VM', port=6230, token='a' * 36,
                         address='10.10.31.2', cidr='10.10.0.0/16', uuid='test-domain')
        self.path = self.root / '6230.json'
        self.path.write_text(json.dumps(self.item))

    def test_conflicting_owner_cannot_delete(self):
        with patch.object(vbmc, 'run') as run:
            with self.assertRaises(RuntimeError):
                vbmc.execute('delete', self.item['name'], '6230', 'b' * 36,
                             self.item['address'], self.item['cidr'], None)
            run.assert_not_called()
        self.assertTrue(self.path.exists())

    def test_listener_preserves_reservation(self):
        with patch.object(vbmc, 'run', return_value=Mock(stdout='UNCONN 6230')):
            with self.assertRaises(RuntimeError):
                vbmc.delete(self.item, self.path)
        self.assertTrue(self.path.exists())

    def test_firewall_failure_restores_manifest(self):
        with patch.object(vbmc, 'run', return_value=Mock(stdout='')), \
                patch.object(vbmc, 'firewall_rule', side_effect=RuntimeError('failure')):
            with self.assertRaises(RuntimeError):
                vbmc.delete(self.item, self.path)
        self.assertEqual(json.loads(self.path.read_text()), self.item)

    def test_confirmed_delete_removes_manifest_and_power_off_evidence(self):
        vbmc.fence_record(self.item).write_text(json.dumps(self.item))
        vbmc.fence_lock_path(self.item).touch()
        with patch.object(vbmc, 'run', return_value=Mock(stdout='')), patch.object(vbmc, 'firewall_rule'):
            vbmc.delete(self.item, self.path)
        self.assertFalse(self.path.exists())
        self.assertFalse(vbmc.fence_record(self.item).exists())
        self.assertFalse(vbmc.fence_lock_path(self.item).exists())

    def test_policy_does_not_reload_or_flush_existing_host_rules(self):
        with patch.object(vbmc, 'run', return_value=Mock(returncode=1)) as run:
            vbmc.firewall_rule(self.item)
            commands = [' '.join(c.args[0]) for c in run.call_args_list]
        self.assertTrue(any('! -s 10.10.0.0/16' in c and '-j DROP' in c for c in commands))
        self.assertTrue(any('--permanent' in c for c in commands))
        self.assertFalse(any('--reload' in c or 'flush' in c for c in commands))

    def test_credentials_are_not_process_arguments(self):
        password = 'unit-test-secret-123'
        with patch.object(vbmc, 'run') as run:
            vbmc.vbmc(['add', 'i-2-99-VM'], password)
            self.assertNotIn(password, ' '.join(run.call_args.args[0]))
            self.assertEqual(run.call_args.kwargs['env']['CLOUD_VBMC_PASSWORD'], password)


class LookupErrorCode(Exception):
    def get_error_code(self):
        return self.args[0]


class FencingTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = patch.object(vbmc, 'ROOT', Path(temp.name))
        root.start()
        self.addCleanup(root.stop)
        self.item = dict(name='i-2-99-VM', port=6230, uuid='owner-vm', token='allocation-a')
        self.guest = Mock()
        self.guest.UUIDString.return_value = self.item['uuid']
        self.guest.isActive.return_value = True
        self.conn = Mock()
        self.conn.lookupByName.return_value = self.guest
        self.absent = LookupErrorCode(42)
        libvirt = SimpleNamespace(libvirtError=LookupErrorCode, VIR_ERR_NO_DOMAIN=42)
        self.open = Mock(side_effect=lambda *args, **kwargs: nullcontext(self.conn))
        utils = SimpleNamespace(libvirt_open=self.open)
        modules = patch.dict(sys.modules, {'libvirt': libvirt, 'virtualbmc.utils': utils})
        modules.start()
        self.addCleanup(modules.stop)

    def remove_domain(self):
        self.conn.lookupByName.side_effect = self.absent
        self.conn.lookupByUUIDString.side_effect = self.absent

    def test_transient_domain_can_be_confirmed_off_after_fencing(self):
        self.guest.destroy.side_effect = self.remove_domain
        vbmc.fence_power_off(self.item)
        self.assertFalse(vbmc.local_power_state(self.item))
        vbmc.fence_power_off(self.item)
        self.guest.destroy.assert_called_once()

    def test_unconfirmed_absence_fails_off_and_status(self):
        self.remove_domain()
        with self.assertRaises(RuntimeError):
            vbmc.fence_power_off(self.item)
        with self.assertRaises(RuntimeError):
            vbmc.local_power_state(self.item)
        self.assertFalse(vbmc.fence_record(self.item).exists())

    def test_different_allocation_cannot_reuse_off_evidence(self):
        self.guest.destroy.side_effect = self.remove_domain
        vbmc.fence_power_off(self.item)
        with self.assertRaises(RuntimeError):
            vbmc.local_power_state(dict(self.item, token='allocation-b'))

    def test_different_domain_with_the_same_name_is_rejected(self):
        self.guest.UUIDString.return_value = 'replacement-vm'
        with self.assertRaises(RuntimeError):
            vbmc.fence_power_off(self.item)
        with self.assertRaises(RuntimeError):
            vbmc.local_power_state(self.item)
        self.guest.destroy.assert_not_called()

    def test_domain_with_the_same_uuid_but_different_name_is_rejected(self):
        vbmc.fence_record(self.item).write_text(json.dumps(self.item))
        self.conn.lookupByName.side_effect = self.absent
        self.conn.lookupByUUIDString.return_value = self.guest
        with self.assertRaises(RuntimeError):
            vbmc.local_power_state(self.item)

    def test_libvirt_errors_do_not_use_stored_power_off(self):
        vbmc.fence_record(self.item).write_text(json.dumps(self.item))
        self.conn.lookupByName.side_effect = LookupErrorCode(5)
        with self.assertRaises(LookupErrorCode):
            vbmc.local_power_state(self.item)
        self.open.side_effect = OSError('libvirt unreachable')
        with self.assertRaises(OSError):
            vbmc.local_power_state(self.item)

    def test_active_domain_invalidates_an_older_off_record(self):
        vbmc.fence_record(self.item).write_text(json.dumps(self.item))
        self.assertTrue(vbmc.local_power_state(self.item))
        self.remove_domain()
        with self.assertRaises(RuntimeError):
            vbmc.local_power_state(self.item)

    def test_failed_destroy_cannot_confirm_off(self):
        self.guest.destroy.side_effect = LookupErrorCode(5)
        with self.assertRaises(LookupErrorCode):
            vbmc.fence_power_off(self.item)
        self.remove_domain()
        with self.assertRaises(RuntimeError):
            vbmc.local_power_state(self.item)


if __name__ == '__main__':
    unittest.main()
