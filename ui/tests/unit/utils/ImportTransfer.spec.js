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

import { showTransfer, liveTransferRate, confirmedBaseCopy, isImportTransfer, transferProgress, transferStage } from '@/utils/importTransfer'

const v2k = { operation: 'vmware', migrationtool: 'ablestack_v2k', workspacestatus: 'Running', migrationstep: 'BASE_SYNC', syncprogresslabel: 'base' }
const n2k = { operation: 'nutanix', migrationtool: 'ablestack_n2k', workspacestatus: 'Running', migrationstep: 'sync-base' }

test.each(['kvm', 'image', 'volume', 'manage-vm', 'unmanage-vm', 'unmanage-volume', 'other'])('preserves %s progress', operation => {
  expect(isImportTransfer({ ...v2k, operation })).toBe(false)
})

test('requires a matching tool and operation', () => {
  expect(isImportTransfer({ operation: 'vmware', migrationtool: 'virt-v2v' })).toBe(false)
  expect(isImportTransfer({ operation: 'nutanix' })).toBe(false)
  expect(isImportTransfer({ ...n2k, operation: 'vmware' })).toBe(false)
  expect(isImportTransfer(v2k)).toBe(true)
  expect(isImportTransfer(n2k)).toBe(true)
})

test('preallocation is not copy progress', () => {
  const task = { ...v2k, syncpercent: 89, syncdonebytes: 68865470464, synctotalbytes: 77309411328, synccumulativedonebytes: 0, synccumulativeknownbytes: 77309411328 }
  expect(transferProgress(task)).toBe('label.import.transfer.unmeasured')
  expect(confirmedBaseCopy(task)).toBeNull()
  expect(confirmedBaseCopy({ ...task, syncprogresslabel: undefined, synccumulativedonebytes: task.syncdonebytes })).toBeNull()
})

test('N2K uses the active step and distinguishes confirmed disk capacity from transfer bytes', () => {
  const task = { ...n2k, displaystep: 'PLAN', syncpercent: 0, synccumulativedonebytes: 34359738368, synccumulativeknownbytes: 42949672960 }
  expect(transferStage(task)).toBe('label.import.transfer.base')
  expect(confirmedBaseCopy(task).percent).toBe(80)
  expect(confirmedBaseCopy({ ...task, migrationstep: 'sync-incr' })).toBeNull()
  expect(confirmedBaseCopy({ ...task, synccumulativeknownbytes: 0 })).toBeNull()
  expect(transferStage({ ...task, migrationstep: 'Phase2_In_Progress', displaystep: 'PHASE1_DONE' })).toBe('label.import.transfer.cutover')
})

test.each(['Failed', 'Cancelled', 'Queued', 'Waiting'])('does not show a green bar for %s', workspacestatus => {
  expect(transferProgress({ ...v2k, workspacestatus, syncpercent: 100 })).toBe('label.import.workspace.status.' + workspacestatus)
})

test('successful work is complete even without a sync sample', () => {
  expect(transferProgress({ ...n2k, workspacestatus: 'Completed' })).toBe(100)
})

test.each([v2k, n2k])('cutover events take precedence over the last sync', task => {
  for (const [migrationstep, label] of Object.entries({ shutdown_guest_start: 'shutdown', winpe: 'winpe', start_vm: 'start', 'guest-config-pending': 'verify', phase2_failed: 'failed' })) {
    expect(transferStage({ ...task, migrationstep, displaystep: 'Final Sync' })).toBe('label.import.transfer.' + label)
  }
})

test.each([v2k, n2k])('shows worker checkpoints over stale FINAL_SYNC', task => {
  const active = { ...task, currentphase: 'phase2', migrationstep: 'FINAL_SYNC' }
  expect(transferStage({ ...active, displaystep: 'vm-deployed' })).toBe('label.import.transfer.vm_deployed')
  expect(transferStage({ ...active, displaystep: 'guest-config-pending' })).toBe('label.import.transfer.verify')
  expect(transferStage({ ...active, displaystep: 'PLAN' })).toBe('label.import.transfer.final')
})

test.each([v2k, n2k])('uses the new logical counter instead of allocated bytes', task => {
  const sample = { ...task, syncprogresslabel: 'base-logical', syncdonebytes: 16, synctotalbytes: 72, syncpercent: 89 }
  expect(confirmedBaseCopy(sample).percent).toBe(22)
  expect(transferStage({ ...task, currentphase: 'phase2', displaystep: 'guest_address_pending' })).toBe('label.import.transfer.addressPending')
})

test.each([v2k, n2k])('keeps measured zero distinct from stale and missing rates', task => {
  const sample = { ...task, transferbytes: 4096, transferbytespersecond: 0, transfersampledms: 90000 }
  expect(liveTransferRate(sample, 91000)).toBe(0)
  expect(liveTransferRate(sample, 101000)).toBeNull()
  expect(liveTransferRate({ ...sample, workspacestatus: 'Failed' }, 91000)).toBeNull()
  expect(liveTransferRate({ ...sample, transferbytespersecond: null }, 91000)).toBeNull()
})

test('labels preparation, failure and cancellation without exposing raw markers', () => {
  expect(transferStage({ ...n2k, migrationstep: 'Phase1_In_Progress' })).toBe('label.import.transfer.preparing')
  expect(transferStage({ ...n2k, migrationstep: 'phase1_failed', workspacestatus: 'Failed' })).toBe('label.import.transfer.phase1Failed')
  expect(transferStage({ ...n2k, migrationstep: 'run-phase2', workspacestatus: 'Cancelled' })).toBe('label.import.workspace.status.Cancelled')
})

test('uses the active N2K patch stage until the round is committed', () => {
  const active = { ...n2k, currentphase: 'phase2', migrationstep: 'Phase2_In_Progress', displaystep: 'Final Sync', syncprogresslabel: 'incr' }
  expect(transferStage(active)).toBe('label.import.transfer.final')
  expect(transferStage({ ...active, syncprogresslabel: 'final' })).toBe('label.import.transfer.cutover')
  expect(transferStage({ ...active, displaystep: 'Incr Sync', syncprogresslabel: null })).toBe('label.import.transfer.incremental')
})

test.each([v2k, n2k])('keeps patch rates and completed round averages separate', task => {
  const sample = { ...task, currentphase: 'phase2', migrationstep: 'FINAL_SYNC', transferphase: 'final', transferbytes: 512, transfersampledms: 90000, transferbytespersecond: 256 }
  expect(liveTransferRate(sample, 92000)).toBe(256)
  expect(showTransfer({ ...sample, transferphase: 'base' })).toBe(false)
  expect(showTransfer({ ...sample, transferphase: 'incr', transferaveragebytespersecond: 5 })).toBe(false)
  expect(liveTransferRate({ ...sample, transferaveragebytespersecond: 10 }, 92000)).toBeNull()
  expect(showTransfer({ ...sample, transferphase: 'incr', transferaveragebytespersecond: 0, workspacestatus: 'Waiting' })).toBe(true)
})

test('uses active patch telemetry when N2K still reports the last round', () => {
  const current = { ...n2k, currentphase: 'phase2', migrationstep: 'Phase2_In_Progress', displaystep: 'PHASE1_DONE', transferphase: 'incr', transferbytes: 2991104, transferbytespersecond: 1045844, transfersampledms: 1798901685033 }
  expect(transferStage(current)).toBe('label.import.transfer.incremental')
  expect(liveTransferRate(current, 1798901685100)).toBe(1045844)
  expect(transferStage({ ...current, displaystep: 'Incr Sync', transferphase: 'final' })).toBe('label.import.transfer.final')
  expect(transferStage({ ...current, displaystep: 'guest-config-pending' })).toBe('label.import.transfer.verify')
})
