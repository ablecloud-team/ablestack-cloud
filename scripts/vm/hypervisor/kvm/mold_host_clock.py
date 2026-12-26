#!/usr/bin/python3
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
"""Local Mold KVM clock worker. A missing policy never authorizes a write."""
import base64
import sys
import json
import os
import re
import subprocess
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path('/run/mold-host-clock')
POLICY = ROOT / 'leases'


def permit(key):
    try:
        lease = json.loads((POLICY / (key + '.policy')).read_text())
        if 0 <= time.monotonic() - lease['since'] < 24:
            return lease['mode']
    except (OSError, ValueError, KeyError):
        pass
    return 'off'


def exchange():
    request = json.load(sys.stdin)
    if abs(time.time() - request['at']) > 10:
        raise ValueError('stale ownership request')
    POLICY.mkdir(mode=0o700, parents=True, exist_ok=True)
    keys = request['keys']
    result = {}
    for file in POLICY.glob('*.policy'):
        if file.stem not in keys:
            file.unlink()
            (ROOT / (file.stem + '.json')).unlink(missing_ok=True)
    for key, mode in keys.items():
        if str(uuid.UUID(key)) != key or mode not in ('windows-step','freebsd-step','observe','off'):
            raise ValueError('invalid lease')
        tmp = POLICY / (key + '.tmp')
        tmp.write_text(json.dumps(dict(since=time.monotonic(),mode=mode)))
        os.replace(tmp, POLICY / (key + '.policy'))
        target = ROOT / (key + '.json')
        if target.exists():
            sample = json.loads(target.read_text())
            if sample.get('mode') == mode:
                result[key] = sample
    print(json.dumps(result))


def healthy():
    row = subprocess.check_output(['chronyc', '-cn', '-h', '127.0.0.1', 'tracking'], timeout=2, text=True).strip().split(',')
    return (row[-1] == 'Normal' and 0 < int(row[2]) < 16 and abs(float(row[4])) < .05
            and 0 <= time.time() - float(row[3]) < 4096)


def decision(mode, offset, delay):
    if delay < 0 or delay > 10:
        return 'high-rtt'
    if abs(offset) <= 100:
        return 'in-sync'
    if mode not in ('windows-step', 'freebsd-step'):
        return 'observe'
    if abs(offset) > 3000:
        return 'unsafe-step'
    return 'correct'


def local_clock(call):
    # Fixed, read-only query. A failed query must never authorize clock changes.
    pid = call('guest-exec', path=r'C:\Windows\System32\w32tm.exe',
               arg=['/query','/source'], **{'capture-output': True})['pid']
    for _ in range(12):
        time.sleep(.15)
        result = call('guest-exec-status', pid=pid)
        if result['exited']:
            text = base64.b64decode(result.get('out-data','')).decode('ascii', errors='replace').strip()
            return result.get('exitcode') == 0 and text in ('Local CMOS Clock','Free-running System Clock')
    return False


def recovery_allowed(previous, ident, now, offset):
    # Only catch up a lag bounded by an observed pause or restored domain.
    if not previous.get('last_good') or offset >= -3000:
        return False
    elapsed = now - previous['last_good']
    restored = previous.get('domain_id') not in (None, ident)
    return (previous.get('paused', False) or restored) and 0 < elapsed <= 300 and -offset <= elapsed * 1000 + 500


def inspect_vm(dom, mode, state, previous=None):
    import libvirt_qemu
    def call(name, **args):
        request = json.dumps(dict(execute=name, arguments=args))
        return json.loads(libvirt_qemu.qemuAgentCommand(dom, request, 2, 0))['return']

    def measure():
        start = time.time_ns()
        stamp = call('guest-get-time')
        end = time.time_ns()
        state.update(offset_ms=round((stamp - (start + end)//2)/1e6, 3),
                     rtt_ms=round((end - start)/1e6, 3))
        action = decision(mode, state['offset_ms'], state['rtt_ms'])
        if action == 'unsafe-step' and recovery_allowed(previous or {}, ident, time.time(), state['offset_ms']):
            state['catch_up'] = True
            return 'correct'
        return action

    def stable():
        return dom.ID() == ident and dom.state()[0] == 1 and dom.jobInfo()[0] == 0

    ident = dom.ID()
    state['domain_id'] = ident
    if dom.state()[0] == 3:
        state['paused'] = True
        return 'not-running-or-busy'
    if not re.fullmatch(r'i-\d+-\d+-VM', dom.name()) or not stable():
        return 'not-running-or-busy'
    if not healthy():
        return 'host-unsynchronized'
    commands = {c['name'] for c in call('guest-info')['supported_commands'] if c['enabled']}
    if 'guest-get-time' not in commands:
        return 'unsupported'
    action = measure()
    if action != 'correct':
        return action
    bsd = mode == 'freebsd-step'
    if 'guest-set-time' not in commands:
        return 'unsupported'
    osinfo = call('guest-get-osinfo')
    if osinfo['id'] != ('freebsd' if bsd else 'mswindows'):
        return 'unsupported'
    if bsd and osinfo.get('version-id') not in ('14.5', '15.2'):
        return 'unsupported'
    if not {'guest-exec','guest-exec-status'} <= commands:
        return 'unsupported'
    if not bsd and not local_clock(call):
        return 'clock-conflict'
    if not stable() or not healthy() or measure() != 'correct':
        return 'deferred'
    if not stable() or permit(state['uuid']) != mode:
        return 'policy-changed'
    state['before_ms'] = state['offset_ms']
    try:
        if bsd:
            # 14.5 QGA invokes Linux hwclock after settimeofday. Use the
            # installed guest helper and verify against the same host below.
            pid = call('guest-exec', path='/usr/local/libexec/ablestack-clock',
                       arg=[str(time.time_ns())], **{'capture-output': False})['pid']
            for _ in range(12):
                time.sleep(.05)
                result = call('guest-exec-status', pid=pid)
                if result.get('exited'):
                    if result.get('exitcode') != 0:
                        return 'clock-conflict'
                    break
            else:
                return 'verify-failed'
        else:
            call('guest-set-time', time=time.time_ns())
    except Exception:
        measure()
        return 'set-failed-check-rtc'
    return 'corrected' if measure() == 'in-sync' else 'verify-failed'


def check(file):
    import libvirt
    key = file.stem
    try:
        if str(uuid.UUID(key)) != key:
            return
    except ValueError:
        return
    target = ROOT / (key + '.json')
    state = {'uuid': key, 'at': int(time.time())}
    try:
        previous = json.loads(target.read_text())
    except (OSError, ValueError):
        previous = {}
    try:
        mode = permit(key)
        state['mode'] = mode
        if mode not in ('windows-step','freebsd-step', 'observe'):
            state['result'] = 'disabled'
        elif previous.get('mode') == mode and 0 < previous.get('retry_at', 0) - state['at'] <= 120:
            return
        else:
            conn = libvirt.open('qemu:///system')
            try:
                dom = conn.lookupByUUIDString(key)
                state['result'] = inspect_vm(dom, mode, state, previous)
            finally:
                conn.close()
    except Exception as exc:
        state.update(result='unavailable', error=str(exc)[:180])
    state['last_good'] = previous.get('last_good')
    if state['result'] in ('corrected', 'in-sync'):
        state['last_good'] = state['at']
    if state['result'] in ('unsupported', 'unavailable', 'set-failed-check-rtc', 'verify-failed'):
        state['failures'] = min(3, previous.get('failures', 0) + 1)
        delay = 15 if state['result'] == 'unavailable' else 15 * (2 ** state['failures'])
        state['retry_at'] = state['at'] + delay
    data = json.dumps(state)
    temp = target.with_suffix('.tmp')
    temp.write_text(data)
    os.replace(temp, target)
    print(data, flush=True)


def run():
    files = sorted(POLICY.glob('*.policy'))
    if files:
        start = (int(time.time()) // 15) % len(files)
        with ThreadPoolExecutor(max_workers=4) as pool:
            list(pool.map(check, files[start:] + files[:start]))


if __name__ == '__main__':
    if sys.argv[1:] == ['exchange']:
        exchange()
    else:
        run()
