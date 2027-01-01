// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

import Placement from '@/views/compute/VmClonePlacement'
import Migration from '@/views/compute/MigrateVMStorage'
import { postAPI } from '@/api'

jest.mock('@/api', () => ({ getAPI: jest.fn(), postAPI: jest.fn() }))

function offering (id, requestedformat, requestedpolicy, storagetype = 'shared') {
  return { id, name: id, storagetype, allocation: { contractversion: '1', requestedformat, requestedpolicy } }
}

const source = { ...offering('volume', 'raw', 'full'), storageid: 'current', size: 1024 ** 3 }
const pools = [
  { id: 'current', type: 'RBD' },
  { id: 'r', type: 'RBD' },
  { id: 'g', type: 'SharedMountPoint' },
  { id: 'l', type: 'Filesystem', scope: 'HOST' }
]

test('offline placement excludes the source pool and requires explicit intent', () => {
  const context = { offlinePlacement: true, pools }
  expect(Placement.methods.poolOptions.call(context, source).map(row => row.value)).toEqual(['r', 'g', 'l'])
  expect(Placement.methods.poolOptions.call(context, {})).toEqual([])
})

test.each([['r', ['ro', 'rf']], ['g', ['ro', 'rf', 'gqa']], ['l', ['lr', 'lqm']]])('offline copy choices for %s', (id, expected) => {
  const context = {
    targets: { volume: { pool: pools.find(pool => pool.id === id) } },
    offlinePlacement: true,
    sourcePoolType: () => 'RBD',
    offerings: [
      offering('ro', 'raw', 'off'), offering('rf', 'raw', 'full'), offering('gqa', 'qcow2', 'falloc'),
      offering('lr', 'raw', 'off', 'local'), offering('lqm', 'qcow2', 'metadata', 'local'),
      offering('bad', 'raw', 'full', 'local'), { ...offering('encrypted', 'raw', 'full'), encrypt: true }
    ]
  }
  expect(Placement.methods.offeringOptions.call(context, source).map(row => row.value)).toEqual(expected)
})

test('a new selection invalidates consent and same-format rows send their target offering', () => {
  const context = { resource: { id: 'vm' }, migrateMode: 3, conversionAvailable: true, confirmedPlacement: true }
  const mappings = [{ volume: 'volume', pool: 'r', convertsFormat: false, targetOffering: { id: 'ro' } }]
  Migration.methods.handleConversionChange.call(context, { params: {}, mappings })
  expect(Migration.computed.formSubmitAllowed.call(context)).toBe(false)
  context.confirmedPlacement = true
  expect(Migration.computed.formSubmitAllowed.call(context)).toBe(true)
  postAPI.mockReturnValue(new Promise(() => {}))
  Migration.methods.migrateVm.call(context, 'migrateVirtualMachineWithVolume', null, mappings)
  expect(postAPI.mock.calls[0][1]).toMatchObject({ 'migrateto[0].diskofferingid': 'ro', 'migrateto[0].convertformat': true })
})

test('the clone policy notice is not shown in storage migration', () => {
  const context = { pools, sourcePools: {}, conversionOnly: true }
  expect(Placement.computed.showRbdScope.call(context)).toBe(false)
  expect(Placement.computed.showRbdScope.call({ ...context, conversionOnly: false })).toBe(true)
})
