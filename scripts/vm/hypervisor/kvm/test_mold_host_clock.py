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

# SPDX-License-Identifier: Apache-2.0
import unittest
from unittest.mock import patch
import mold_host_clock as clock


class ClockPolicy(unittest.TestCase):
    def test_no_writes_for_inactive_modes(self):
        for mode in ('observe', 'off', '', None):
            for drift in (-2000, 2000):
                self.assertNotEqual(clock.decision(mode, drift, 1), 'correct')

    def test_guards(self):
        for drift, delay, result in ((2000, 11, 'high-rtt'), (-10, 2, 'in-sync'),
                                     (-3001, .5, 'unsafe-step'), (100, 1, 'in-sync'),
                                     (-2000, 1, 'correct'), (2000, .8, 'correct')):
            self.assertEqual(clock.decision('windows-step', drift, delay), result)

    @patch('mold_host_clock.subprocess.check_output')
    def test_bad_reference(self, tracking):
        for leap, age, drift in [('Not synchronised', 10, 0), ('Normal', 5000, 0), ('Normal', 1, .1)]:
            tracking.return_value = f'0,host,2,{clock.time.time()-age},{drift},0,{leap}'
            self.assertFalse(clock.healthy())


class AgentGuards(unittest.TestCase):
    def setUp(self):
        from types import SimpleNamespace
        self.guest = SimpleNamespace(name=lambda: 'i-2-273-VM', ID=lambda: 7, state=lambda: [1], jobInfo=lambda: [0])
        self.commands = ['guest-get-time','guest-set-time','guest-exec','guest-exec-status']
        self.offset = 2_000_000_000
        self.writes = 0
        self.fail = False

    def qga(self, dom, raw, timeout, flags):
        request = clock.json.loads(raw)
        op = request['execute']
        if op == 'guest-info':
            value = {'supported_commands':[dict(name=n, enabled=True) for n in self.commands]}
        elif op == 'guest-get-time':
            value = clock.time.time_ns() + self.offset
        elif op == 'guest-get-osinfo':
            value = getattr(self, 'osinfo', {'id':'mswindows'})
        elif op == 'guest-exec':
            self.assertEqual(request['arguments']['path'], '/usr/local/libexec/ablestack-clock')
            self.assertLess(abs(int(request['arguments']['arg'][0])-clock.time.time_ns()), 100000000)
            self.writes += 1
            self.offset = 0
            value = {'pid': 42}
        elif op == 'guest-exec-status':
            value = {'exited': True, 'exitcode': 0}
        elif op == 'guest-set-time':
            self.writes += 1
            self.offset = 0
            if self.fail:
                raise RuntimeError('RTC write failed')
            value = {}
        else:
            raise AssertionError(op)
        return clock.json.dumps({'return':value})

    def inspect(self, healthy=True, local=True, mode='windows-step', permit='windows-step'):
        from types import SimpleNamespace
        self.record = {'uuid':'test'}
        with patch.dict('sys.modules', {'libvirt_qemu': SimpleNamespace(qemuAgentCommand=self.qga)}), \
                patch.object(clock,'healthy',return_value=healthy), patch.object(clock,'local_clock',return_value=local), \
                patch.object(clock,'permit',return_value=permit):
            return clock.inspect_vm(self.guest,mode,self.record)

    def test_freebsd(self):
        for version in ('14.5', '15.2'):
            self.offset = 2000000000
            self.osinfo = {'id':'freebsd', 'version-id':version}
            self.assertEqual(self.inspect(mode='freebsd-step', permit='freebsd-step'), 'corrected')
        self.offset = 2000000000
        self.assertEqual(self.inspect(), 'unsupported')
        self.osinfo['version-id'] = '13.5'
        self.assertEqual(self.inspect(mode='freebsd-step', permit='freebsd-step'), 'unsupported')
        self.assertEqual(self.writes, 2)

    def test_conflict_and_health(self):
        self.assertEqual(self.inspect(healthy=False),'host-unsynchronized')
        self.assertEqual(self.inspect(local=False),'clock-conflict')
        self.assertEqual(self.inspect(mode='observe'),'observe')
        self.assertEqual(self.inspect(permit='off'),'policy-changed')
        self.assertEqual(self.writes,0)

    def test_unsupported_and_migration(self):
        self.commands.remove('guest-set-time')
        self.assertEqual(self.inspect(),'unsupported')
        self.guest.jobInfo = lambda: [1]
        self.assertEqual(self.inspect(),'not-running-or-busy')
        self.assertEqual(self.writes,0)

    def test_partial_rtc(self):
        self.fail = True
        self.assertEqual(self.inspect(),'set-failed-check-rtc')
        self.assertLess(abs(self.record['offset_ms']),10)
        self.assertEqual(self.writes,1)

    def test_local_and_external(self):
        def probe(out):
            def call(op, **kw):
                if op == 'guest-exec':
                    return dict(pid=1)
                return {'exited':True,'exitcode':0,'out-data':clock.base64.b64encode(out)}
            return clock.local_clock(call)
        self.assertFalse(probe(b'time.example.org'))
        self.assertTrue(probe(b'Local CMOS Clock'))

    def test_stale_authority(self):
        from tempfile import TemporaryDirectory
        with TemporaryDirectory() as root, patch.object(clock, 'POLICY',clock.Path(root)):
            key = 'vm'
            (clock.POLICY/'vm.policy').write_text(clock.json.dumps({'mode':'windows-step','since':clock.time.monotonic()-30}))
            self.assertEqual(clock.permit(key),'off')

    def test_forward_resume_only(self):
        sample = {'domain_id':7, 'last_good':100, 'paused':True}
        self.assertTrue(clock.recovery_allowed(sample,7,130,-24000))
        self.assertFalse(clock.recovery_allowed(sample,7,130,24000))
        self.assertFalse(clock.recovery_allowed(sample,7,130,-32000))
        self.assertFalse(clock.recovery_allowed(sample,7,450,-24000))
        sample['paused'] = False
        self.assertFalse(clock.recovery_allowed(sample,7,130,-24000))
        self.assertTrue(clock.recovery_allowed(sample,8,130,-24000))
