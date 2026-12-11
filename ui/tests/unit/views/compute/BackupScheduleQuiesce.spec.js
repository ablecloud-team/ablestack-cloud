// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

import { mount, flushPromises } from '@vue/test-utils'
import FormSchedule from '@/views/compute/backup/FormSchedule.vue'
import BackupSchedule from '@/views/compute/backup/BackupSchedule.vue'
import { backupUtilPlugin } from '@/utils/plugins'
import { mixinForm } from '@/utils/mixin'
import { postAPI } from '@/api'
import { isExternalRetentionManaged } from '@/utils/backupOfferingOptions'

jest.mock('@/utils/timezone', () => ({ timeZone: () => Promise.resolve([]) }))
jest.mock('@/store', () => ({ getters: { apis: {}, userInfo: {} } }))
jest.mock('@/api', () => ({ getAPI: jest.fn(), postAPI: jest.fn() }))

const app = { config: { globalProperties: {} } }
backupUtilPlugin.install(app)
const supportsQuiesce = app.config.globalProperties.$isBackupProviderSupportsQuiesceVm

function context (provider, quiescevm) {
  const form = {
    intervaltype: 'hourly',
    time: 15,
    timezone: 'Asia/Seoul',
    maxbackups: 2,
    quiescevm
  }
  return {
    resource: { id: 'vm-1' },
    form,
    $refs: Object.fromEntries(['intervaltype', 'time', 'timezone', 'maxbackups', 'quiescevm'].map(field => [field, {}])),
    formRef: { value: { validate: () => Promise.resolve() } },
    isQuiesceVmSupported: supportsQuiesce(provider),
    isVeeamSchedule: provider === 'ablestack-veeam',
    externalRetentionManaged: isExternalRetentionManaged(provider),
    handleRemoveFields: mixinForm.methods.handleRemoveFields,
    resetForm: jest.fn(),
    refreshSchedule: jest.fn(),
    closeSchedule: jest.fn(),
    $notification: { success: jest.fn() },
    $notifyError: jest.fn(),
    $t: key => key
  }
}

beforeEach(() => {
  postAPI.mockReset()
  postAPI.mockResolvedValue({})
})

test.each([
  ['ablestack-commvault', true],
  ['ablestack-commvault', false],
  ['ablestack-netbackup', true],
  ['ablestack-netbackup', false],
  ['ablestack-veeam', true],
  ['ablestack-veeam', false]
])('%s schedule sends the explicit quiesce choice %s to the API', async (provider, quiescevm) => {
  const vm = context(provider, quiescevm)
  FormSchedule.methods.handleSubmit.call(vm)
  await flushPromises()
  expect(postAPI).toHaveBeenCalledWith('createBackupSchedule', expect.objectContaining({
    virtualmachineid: 'vm-1', schedule: 15, quiescevm
  }))
  expect(vm.closeSchedule).toHaveBeenCalledTimes(1)
})

test('custom schedule submission retains the disabled choice', async () => {
  const vm = context('ablestack-netbackup', false)
  vm.submitFn = jest.fn()
  FormSchedule.methods.handleSubmit.call(vm)
  await flushPromises()
  expect(vm.submitFn).toHaveBeenCalledWith(expect.objectContaining({ quiescevm: false }))
  expect(postAPI).not.toHaveBeenCalled()
})

test.each(['ablestack-netbackup', 'ablestack-veeam', 'ablestack-commvault'])('%s omits count retention even when editing an old value', async provider => {
  const vm = context(provider, false)
  FormSchedule.methods.handleSubmit.call(vm)
  await flushPromises()
  expect(postAPI.mock.calls[0][1]).not.toHaveProperty('maxbackups')
  expect(postAPI.mock.calls[0][1]).not.toHaveProperty('veeamfullretentiondays')
  expect(postAPI.mock.calls[0][1]).not.toHaveProperty('veeamincrementalretentiondays')
})

test('editing a Veeam schedule updates its existing interval instead of creating another', async () => {
  const vm = context('ablestack-veeam', false)
  vm.editingSchedule = { id: 'schedule-1', intervaltype: 'HOURLY' }
  vm.form.time = 24
  FormSchedule.methods.handleSubmit.call(vm)
  await flushPromises()
  expect(postAPI).toHaveBeenCalledWith('updateBackupSchedule', expect.objectContaining({
    virtualmachineid: 'vm-1', intervaltype: 'HOURLY', schedule: 24
  }))
  expect(postAPI.mock.calls[0][1]).not.toHaveProperty('maxbackups')
})

test('editing keeps the original interval available and prevents changing its identity', () => {
  const vm = { editingSchedule: { intervaltype: 'HOURLY' }, dataSource: [{ intervaltype: 'HOURLY' }] }
  expect(FormSchedule.methods.isIntervalDisabled.call(vm, 'hourly')).toBe(false)
  expect(FormSchedule.methods.isIntervalDisabled.call(vm, 'daily')).toBe(true)
})

test('editing preloads an existing hourly schedule', () => {
  const vm = {
    editingSchedule: { intervaltype: 'HOURLY', schedule: '18', maxbackups: 1, timezone: 'Asia/Seoul', quiescevm: true },
    form: {},
    handleChangeIntervalType: jest.fn()
  }
  FormSchedule.methods.applyEditingSchedule.call(vm)
  expect(vm.form).toEqual(expect.objectContaining({
    intervaltype: 'hourly', time: 18, maxbackups: 1, timezone: 'Asia/Seoul', quiescevm: true
  }))
})

test.each(['veeam', 'dummy', undefined, {}])('unsupported provider %j omits quiesce even if the form retains a value', async provider => {
  const vm = context(provider, true)
  FormSchedule.methods.handleSubmit.call(vm)
  await flushPromises()
  expect(postAPI).toHaveBeenCalledTimes(1)
  expect(postAPI.mock.calls[0][1]).not.toHaveProperty('quiescevm')
})

test.each(['ablestack-netbackup', 'ablestack-veeam'])('%s explains filesystem freeze behavior', backupProvider => {
  const vm = { backupProvider, $t: key => key }
  expect(FormSchedule.computed.quiesceVmTooltip.call(vm)).toBe('message.backup.volume.quiesce')
})


test.each(['ablestack-netbackup', 'ablestack-commvault', 'ablestack-veeam', 'ablestack-nas', 'netbackup', 'commvault', 'veeam'])('%s shows count input only when Mold owns retention', async provider => {
  const wrapper = mount(FormSchedule, {
    props: { resource: { id: 'vm-1', backupoffering: { provider } }, dataSource: [] },
    global: {
      provide: { refreshSchedule: jest.fn(), closeSchedule: jest.fn() },
      mocks: {
        $t: key => key, $getApiParams: () => ({ quiescevm: {} }),
        $store: { getters: { apis: {} } }, $isBackupProviderSupportsQuiesceVm: supportsQuiesce,
        $notifyError: jest.fn()
      }
    }
  })
  await flushPromises()
  expect(wrapper.text().includes('label.keep')).toBe(!isExternalRetentionManaged(provider))
  expect(wrapper.vm.backupChainRetentionMessage).toBeNull()
  wrapper.unmount()
})

test('existing external schedules hide the count column, while NAS retains it', () => {
  const context = { showRetention: true, dataSource: [{ maxbackups: 2, retentionmanagedexternally: true }], $t: key => key }
  expect(BackupSchedule.computed.columns.call(context).some(column => column.key === 'keep')).toBe(false)
  context.dataSource = [{ maxbackups: 2, retentionmanagedexternally: false }]
  expect(BackupSchedule.computed.columns.call(context).some(column => column.key === 'keep')).toBe(true)
})

test.each(['ablestack-nas', 'netbackup', 'commvault'])('%s retains its existing count parameter', async provider => {
  const vm = context(provider, false)
  FormSchedule.methods.handleSubmit.call(vm)
  await flushPromises()
  expect(postAPI.mock.calls[0][1]).toHaveProperty('maxbackups', 2)
})
