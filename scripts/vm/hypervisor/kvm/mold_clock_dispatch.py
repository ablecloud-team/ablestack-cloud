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
"""Mold management node. Renew short-lived permits only on the current owner."""
import json
import os
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from uuid import UUID

import pymysql

HOME = Path('/var/lib/mold-clock')
RUN = Path('/run/mold-clock')
HELPER = '/usr/share/cloudstack-common/scripts/vm/hypervisor/kvm/mold_host_clock.py'


def exchange(pair):
    (host, alias), keys = pair
    try:
        result = subprocess.run(['ssh', '-oBatchMode=yes', '-oStrictHostKeyChecking=yes',
                                 '-oConnectTimeout=3', 'root@' + alias,
                                 '/usr/bin/python3', HELPER, 'exchange'],
                                input=json.dumps({'at': int(time.time()), 'keys': keys}),
                                capture_output=True, text=True, timeout=6, check=True)
        return host, json.loads(result.stdout)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print('host unavailable', host, type(error).__name__, flush=True)
        return host, {}


def main():
    cfg = json.loads((HOME/'config.json').read_text())
    db = pymysql.connect(user='mold_clock', password=cfg['password'], database='cloud',
                         unix_socket='/var/lib/mysql/mysql.sock', autocommit=True)
    with db.cursor() as cur:
        cur.execute('SELECT uuid,state,host,template,clock_mode FROM mold_clock_inventory')
        rows = cur.fetchall()
        work = {(host, alias): {} for host, alias in cfg['hosts'].items()}
        for key, state, host, template, default_mode in rows:
            if state == 'Running' and host in cfg['hosts']:
                mode = cfg.get('instances', {}).get(key, cfg.get('templates', {}).get(template, default_mode))
                if mode not in (default_mode, 'observe', 'off'):
                    mode = 'off'
                work[(host, cfg['hosts'][host])][str(UUID(key))] = mode
        with ThreadPoolExecutor(max_workers=8) as workers:
            responses = dict(workers.map(exchange, work.items()))
        now = int(time.time())
        live = set()
        for key, state, host, template, default_mode in rows:
            cache = RUN / (str(UUID(key)) + '.json')
            live.add(cache)
            previous = json.loads(cache.read_text()) if cache.exists() else {}
            sample = responses.get(host, {}).get(key, {}) if state == 'Running' else {}
            if sample.get('uuid') != key or abs(now - sample.get('at', 0)) > 60:
                sample = dict(uuid=key, result=state if state != 'Running' else 'pending', at=now)
            sample.pop('error', None)
            sample['source'] = 'KVM / QGA'
            sample['owner'] = host
            sample['last_good'] = sample.get('last_good') or previous.get('last_good')
            events = previous.get('events', [])
            if sample['result'] != previous.get('result') or host != previous.get('owner'):
                events = [[sample['at'], sample['result']]] + events[:11]
            sample['events'] = events
            if sample == previous:
                continue
            payload = json.dumps(sample, separators=(',', ':'))
            cur.execute('CALL mold_clock_publish(%s,%s,%s,%s)', (key,host,state,payload))
            tmp = cache.with_suffix('.tmp')
            tmp.write_text(payload)
            os.replace(tmp, cache)
        for path in RUN.glob('*.json'):
            if path not in live:
                path.unlink()
    db.close()


if __name__ == '__main__':
    main()
