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

// Only these two workers expose the migration steps below. VMware also
// supports the legacy converter, which uses different progress semantics.
export function isImportTransfer (task) {
  return (task.operation === 'vmware' && task.migrationtool === 'ablestack_v2k') ||
    (task.operation === 'nutanix' && task.migrationtool === 'ablestack_n2k')
}

const steps = {
  init: 'preparing',
  phase1_in_progress: 'preparing',
  phase1_failed: 'phase1Failed',
  preflight: 'preflight',
  base_snap: 'baseSnapshot',
  snapshot_base: 'baseSnapshot',
  base_sync: 'base',
  sync_base: 'base',
  incr_snap: 'incrementalSnapshot',
  incr_sync: 'incremental',
  sync_incr: 'incremental',
  final_snap: 'finalSnapshot',
  snapshot_final: 'finalSnapshot',
  final_sync: 'final',
  sync_final: 'final',
  shutdown_guest_start: 'shutdown',
  shutdown_source: 'shutdown',
  source_shutdown: 'shutdown',
  winpe: 'winpe',
  start_vm: 'start',
  vm_started: 'started',
  guest_config_pending: 'verify',
  guest_address_pending: 'addressPending',
  phase2_failed: 'failed',
  phase2_done: 'finishing',
  poweroff_fallback: 'poweroff_fallback',
  source_off: 'source_off',
  final_copied: 'final_copied',
  winpe_done: 'winpe_done',
  integrity_verified: 'integrity_verified',
  root_import_submitted: 'root_import_submitted',
  root_imported: 'root_imported',
  vm_deploy_submitted: 'vm_deploy_submitted',
  vm_deployed: 'vm_deployed',
  nic_verified: 'nic_verified',
  root_ready: 'root_ready',
  data_import_submitted: 'data_import_submitted',
  data_imported: 'data_imported',
  data_attached: 'data_attached',
  vm_start_failed: 'vm_start_failed',
  cleanup: 'cleanup',
  cutover: 'cutover'
}

export function transferStage (task) {
  const status = task.workspacestatus
  if (status === 'Completed' || status === 'Waiting' || status === 'Queued' || status === 'Cancelled') {
    return 'label.import.workspace.status.' + status
  }
  const step = (task.migrationstep || '').toLowerCase().replace(/-/g, '_')
  // During cutover a confirmed worker checkpoint takes precedence over
  // the last sync. Older agents may return PLAN or a stale phase marker.
  const observed = (task.displaystep || '').toLowerCase().replace(/-/g, '_')
  if (status === 'Running' && (task.currentphase || task.phase) === 'phase2' &&
    typeof steps[observed] === 'string' && !['base', 'incremental', 'final'].includes(steps[observed])) {
    return 'label.import.transfer.' + steps[observed]
  }
  // N2K keeps the phase marker during patch rounds. Use the active worker
  // step only until its matching committed-byte label catches up.
  if (task.migrationtool === 'ablestack_n2k' && status === 'Running' && step === 'phase2_in_progress') {
    // N2K can still carry PHASE1_DONE or the previous committed sync while
    // the new worker counter has already started. Never override a checkpoint.
    if (hasTransferSample(task) && task.transferaveragebytespersecond == null &&
      ['incr', 'final'].includes(task.transferphase)) return sampleStage(task)
    if (observed === 'final sync' && task.syncprogresslabel !== 'final') return 'label.import.transfer.final'
    if (observed === 'incr sync' && task.syncprogresslabel !== 'incr') return 'label.import.transfer.incremental'
  }
  // A phase marker cannot identify the current sub-step. displaystep can
  // still hold the last completed sync while registration is in progress.
  if (step === 'phase2_in_progress') return 'label.import.transfer.cutover'
  const stage = steps[step]
  return typeof stage === 'string' ? 'label.import.transfer.' + stage : null
}

export function transferProgress (task) {
  if (task.workspacestatus === 'Completed') return 100
  if (['Failed', 'Cancelled', 'Queued', 'Waiting'].includes(task.workspacestatus)) {
    return 'label.import.workspace.status.' + task.workspacestatus
  }
  // syncpercent may reflect preallocated space. Cumulative counters can
  // include whole logical disks or values parsed from rounded legacy text.
  // Neither is a measurement of transferred bytes or transfer speed.
  return 'label.import.transfer.unmeasured'
}

// Accept the converter's weighted logical estimate or completed N2K disks.
// Legacy V2K cumulative values can also be derived from preallocation.
export function confirmedBaseCopy (task) {
  if (task.workspacestatus !== 'Running' || transferStage(task) !== 'label.import.transfer.base') return null
  const converter = task.syncprogresslabel === 'base-logical'
  if (!converter && task.migrationtool === 'ablestack_v2k') return null
  const done = Number(converter ? task.syncdonebytes : task.synccumulativedonebytes)
  const total = Number(converter ? task.synctotalbytes : task.synccumulativeknownbytes)
  if (!Number.isSafeInteger(done) || !Number.isSafeInteger(total) || done <= 0 || done >= total) return null
  return { done, total, percent: Math.floor(100 * done / total) }
}

export function hasTransferSample (task) {
  return isImportTransfer(task) && Number.isSafeInteger(task.transferbytes) && task.transferbytes >= 0 &&
    Number.isSafeInteger(task.transfersampledms) && task.transfersampledms > 0
}

export function sampleStage (task) {
  if (task.transferphase === 'incr') return 'label.import.transfer.incremental'
  if (task.transferphase === 'final') return 'label.import.transfer.final'
  return 'label.import.transfer.base'
}

export function showTransfer (task) {
  if (!hasTransferSample(task)) return false
  const patch = ['incr', 'final'].includes(task.transferphase)
  if (patch && Number.isSafeInteger(task.transferaveragebytespersecond)) {
    return ['Waiting', 'Running'].includes(task.workspacestatus) &&
      !(task.transferphase === 'incr' && transferStage(task) === 'label.import.transfer.final')
  }
  return task.workspacestatus === 'Running' && sampleStage(task) === transferStage(task)
}

export function liveTransferRate (task, now) {
  if (!showTransfer(task) || task.workspacestatus !== 'Running' || Number.isSafeInteger(task.transferaveragebytespersecond)) return null
  const age = now - task.transfersampledms
  if (age < -2000 || age > 10000 || !Number.isSafeInteger(task.transferbytespersecond) || task.transferbytespersecond < 0) return null
  return task.transferbytespersecond
}
