#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reconcile administrator-approved golden templates with local Mold KVM workers.
Use on a trusted operations station with a CloudMonkey profile and pinned SSH hosts.
Never read authorization from a guest, a VM name or a tenant-supplied detail.
"""
import datetime
import json
import re
import subprocess
import sys
import time
from uuid import UUID


def cli(name, **params):
    raw = subprocess.check_output(['cmk', '-o', 'json', name] +
                                  [f'{key}={value}' for key, value in params.items()], timeout=60)
    response = json.loads(raw)
    return response.get(name.lower() + 'response', response)


def ssh(alias, script):
    if not re.fullmatch('[A-Za-z0-9][A-Za-z0-9._-]*', alias):
        raise ValueError('invalid SSH alias')
    return subprocess.check_output(['ssh', '-oBatchMode=yes', '-oStrictHostKeyChecking=yes',
                                    '-oConnectTimeout=4', alias, script], text=True, timeout=12)


def sync(config, api=cli, remote=ssh):
    hosts = config['hosts']
    page = 1
    while True:
        rows = api('listVirtualMachines', zoneid=str(UUID(config['zone'])), listall='true',
                   details='all', page=page, pagesize=100).get('virtualmachine', [])
        for vm in rows:
            key = str(UUID(vm['id']))
            if vm.get('state') != 'Running' or vm.get('hostid') not in hosts:
                continue
            policy = config.get('instances', {}).get(key, config['templates'].get(vm.get('templateid')))
            if policy not in ('windows-step', 'observe', 'off'):
                continue
            path = '/etc/cloudstack/agent/host-clock.d/' + key + '.policy'
            # Standby hosts also need the policy after migration. No active domain means no write.
            for alias in hosts.values():
                remote(alias, f'set -e; umask 077; if [ "$(cat {path} 2>/dev/null || :)" != "{policy}" ]; '
                              f'then echo {policy} >{path}.new; mv {path}.new {path}; fi')
            owner = hosts[vm['hostid']]
            out = remote(owner, f'cat /run/mold-host-clock/{key}.json 2>/dev/null || true')
            if not out:
                continue
            record = json.loads(out)
            if (record['uuid'] != key or record['mode'] != policy or
                    abs(time.time() - record['at']) > 60):
                continue
            stamp = datetime.datetime.fromtimestamp(record['at'], datetime.timezone.utc).isoformat()
            value = (f"{policy} {record['result']} UTC {stamp} "
                     f"QGA offset={record.get('offset_ms','?')}ms RTT={record.get('rtt_ms','?')}ms")
            if vm.get('details', {}).get('hostclock.status') != value:
                api('addResourceDetail', resourceid=key, resourcetype='UserVm',
                    **{'details[0].key': 'hostclock.status', 'details[0].value': value})
            print(key, value)
        if len(rows) < 100:
            break
        page += 1


if __name__ == '__main__':
    with open(sys.argv[1]) as file:
        sync(json.load(file))
