#!/usr/bin/python3
# SPDX-License-Identifier: Apache-2.0
"""Local Mold KVM clock worker. A missing policy never authorizes a write."""
import json
import os
import re
import subprocess
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path('/run/mold-host-clock')
POLICY = Path('/etc/cloudstack/agent/host-clock.d')


def healthy():
    row = subprocess.check_output(['chronyc', '-cn', 'tracking'], timeout=2, text=True).strip().split(',')
    return (row[-1] == 'Normal' and 0 < int(row[2]) < 16 and abs(float(row[4])) < .05
            and 0 <= time.time() - float(row[3]) < 4096)


def decision(mode, offset, delay):
    if delay < 0 or delay > 10:
        return 'high-rtt'
    if abs(offset) <= 100:
        return 'in-sync'
    if mode != 'windows-step':
        return 'observe'
    if abs(offset) > 3000:
        return 'unsafe-step'
    return 'correct'


def inspect_vm(dom, mode, state):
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
        return decision(mode, state['offset_ms'], state['rtt_ms'])

    def stable():
        return dom.ID() == ident and dom.state()[0] == 1 and dom.jobInfo()[0] == 0

    ident = dom.ID()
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
    if 'guest-set-time' not in commands or call('guest-get-osinfo')['id'] != 'mswindows':
        return 'unsupported'
    if not stable() or not healthy() or measure() != 'correct':
        return 'deferred'
    if not stable() or (POLICY / (state['uuid'] + '.policy')).read_text().strip() != mode:
        return 'policy-changed'
    state['before_ms'] = state['offset_ms']
    try:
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
        mode = file.read_text().strip()
        state['mode'] = mode
        if mode not in ('windows-step', 'observe'):
            state['result'] = 'disabled'
        elif previous.get('mode') == mode and 0 < previous.get('retry_at', 0) - state['at'] <= 120:
            return
        else:
            conn = libvirt.open('qemu:///system')
            try:
                dom = conn.lookupByUUIDString(key)
                state['result'] = inspect_vm(dom, mode, state)
            finally:
                conn.close()
    except Exception as exc:
        state.update(result='unavailable', error=str(exc)[:180])
    state['last_good'] = previous.get('last_good')
    if state['result'] in ('corrected', 'in-sync'):
        state['last_good'] = state['at']
    if state['result'] in ('unsupported', 'unavailable', 'set-failed-check-rtc', 'verify-failed'):
        state['failures'] = min(3, previous.get('failures', 0) + 1)
        state['retry_at'] = state['at'] + 15 * (2 ** state['failures'])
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
    run()
