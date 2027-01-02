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

import ImportVmTasks from '@/views/tools/ImportVmTasks.vue'
jest.mock('@/api', () => ({ getAPI: jest.fn(), postAPI: jest.fn() }))

const vm = { ...ImportVmTasks.methods, $t: key => key }

test.each(['vmware', 'kvm', 'volume', 'image', 'manage-vm', 'unmanage-vm', 'unmanage-volume'])('retains %s workspace step and progress fallback for other tools', operation => {
  const task = { operation, migrationtool: 'other', workspacestatus: 'Failed', displaystep: 'Original', migrationstep: 'sync-base', syncpercent: 57 }
  expect(vm.workspaceCell(task, 'step')).toBe('Original')
  expect(vm.workspacePercent(task)).toBe(57)
  expect(vm.workspacePercent({ ...task, syncpercent: null, syncdonebytes: 5, synctotalbytes: 20 })).toBe(25)
  expect(vm.workspacePercent({ ...task, syncpercent: null })).toBeNaN()
})

test('the workspace override does not alter the legacy table or the task itself', () => {
  const task = Object.freeze({ operation: 'nutanix', migrationtool: 'ablestack_n2k', workspacestatus: 'Completed' })
  expect(vm.workspacePercent(task)).toBe(100)
  expect(vm.getSyncProgressPercent(task)).toBeNaN()
})

test('mixed lists preserve the existing column and sort keys', () => {
  const columns = ImportVmTasks.computed.workspaceColumns.call(vm)
  expect(columns.map(c => c.key)).toEqual(['sourcevmname', 'operation', 'targetvmname', 'state', 'step', 'progress', 'created'])
  const $emit = jest.fn()
  vm.workspaceTableChanged.call({ $emit }, {}, {}, { columnKey: 'progress', order: 'descend' }, { action: 'sort' })
  expect($emit).toHaveBeenCalledWith('change-sort', 'progress', 'desc')
})
