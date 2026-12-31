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

import { shallowRef, defineAsyncComponent } from 'vue'
import store from '@/store'
import { getAblestackBackupOfferingRemovalMessage, isAblestackBackupProvider, isAblestackOriginalVmUnavailable, isKbossBackupProvider } from '@/utils/ablestackBackupPolicy'
import { isZoneCreated } from '@/utils/zone'
import { isFtProtected, ftctlOperationReason } from '@/utils/ftctlOperationPolicy'
import { isAdmin } from '@/role'
import { canDeleteVolume, volumeDeleteReason } from '@/utils/volumeEdit'
import { assignmentReason } from '@/utils/storageManagement'
import { canEditPolicy, canManagePolicy } from '@/utils/snapshotPolicyEditing'
import { canDeletePolicy } from '@/utils/snapshotPolicyDeletion'

const activeFastCloneFlattenStatuses = ['pending', 'running']

const isFastCloneFlattenActive = (record) => {
  return activeFastCloneFlattenStatuses.includes(
    String(record?.clonefastflattenstatus || record?.details?.['clone.fast.flatten.status'] || '').toLowerCase()
  )
}

const isBackupSourceControlClosed = (record) => {
  return ['COMPLETED', 'FAILED', 'CANCELED', 'CANCELLED', 'INTERRUPTED', 'CANCEL_PENDING'].includes(String(record?.backupjobstate || '').toUpperCase()) ||
    String(record?.backupjobstep || '').toUpperCase() === 'FINALIZING'
}

const hasBackupCapability = (record, capability) => {
  if (['cancel', 'live-bandwidth'].includes(capability) && isBackupSourceControlClosed(record)) return false
  return String(record?.capabilities ?? record?.backupjobcapabilities ?? '')
    .split(',')
    .map(item => item.trim())
    .includes(capability)
}

const isLiveBandwidthBackup = (record) => {
  return hasBackupCapability(record, 'live-bandwidth')
}

const isVolumeBackup = (record) => {
  return (record?.vmdetails?.['thirdparty.staging.mode'] ?? record?.details?.['thirdparty.staging.mode']) === 'VOLUME'
}

const hasSubmittedCommvaultJob = (record) => {
  if (String(record?.provider || '').toLowerCase() !== 'ablestack-commvault') return false
  if (isVolumeBackup(record)) return false
  const externalId = String(record?.externalid || '')
  const separator = externalId.lastIndexOf(',')
  return separator >= 0 && !!externalId.substring(separator + 1).trim()
}

const isBackupOperationInProgress = (record) => {
  const restoreState = String(record?.restorejobstate || '').toLowerCase()
  const restoreFinished = ['completed', 'failed', 'canceled', 'cancelled', 'interrupted'].includes(restoreState)
  return record?.backupcancellationpending === true || ['backingup', 'restoring'].includes(String(record?.status || '').toLowerCase()) ||
    record?.restoreoperationpending === true || ['starting', 'running'].includes(restoreState) ||
    (!!record?.restorejobid && !restoreFinished)
}

const getBackupOperationActionTooltip = (record, defaultLabel) => {
  return isBackupOperationInProgress(record) ? 'message.backup.operation.action.disabled' : defaultLabel
}

export default {
  name: 'storage',
  title: 'label.storage',
  icon: 'hdd-outlined',
  children: [
    {
      name: 'volume',
      title: 'label.volumes',
      icon: 'hdd-outlined',
      docHelp: 'adminguide/storage.html#working-with-volumes',
      permission: ['listVolumesMetrics'],
      resourceType: 'Volume',
      filters: () => {
        if (store.getters.userInfo.roletype === 'Admin') {
          return ['user', 'all']
        } else {
          return []
        }
      },
      columns: () => {
        const fields = ['name', 'state', 'size', 'type', 'vmname', 'vmstate']
        const metricsFields = ['diskkbsread', 'diskkbswrite', 'diskiopstotal']

        if (store.getters.userInfo.roletype === 'Admin') {
          metricsFields.push('physicalsize')
        }
        metricsFields.push('utilization')

        if (store.getters.metrics) {
          fields.push(...metricsFields)
        }
        if (store.getters.userInfo.roletype === 'Admin') {
          fields.push('storage')
          fields.push('account')
        } else if (store.getters.userInfo.roletype === 'DomainAdmin') {
          fields.push('account')
        }
        if (store.getters.listAllProjects) {
          fields.push('project')
        }
        fields.push('zonename')
        fields.push('usedfsbytes')
        fields.push('kvdoenable')

        return fields
      },
      details: ['name', 'id', 'type', 'storagetype', 'diskofferingdisplaytext', 'kmskey', 'deviceid', 'sizegb', 'physicalsize', 'provisioningtype', 'cachemode', 'utilization', 'usedfsbytes', 'kvdoenable', 'compress', 'dedup', 'savingrate', 'diskkbsread', 'diskkbswrite', 'diskioread', 'diskiowrite', 'diskiopstotal', 'miniops', 'maxiops', 'path', 'sharedreferencesourceid', 'deleteprotection'],
      related: [{
        name: 'snapshot',
        title: 'label.snapshots',
        param: 'volumeid'
      }],
      tabs: [
        {
          name: 'details',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/DetailsTab.vue')))
        },
        {
          name: 'snapshots',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/StorageRelatedResources.vue'))),
          show: () => 'listSnapshots' in store.getters.apis
        },
        {
          name: 'recurringsnapshots',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/VolumeSnapshotPolicies.vue'))),
          show: () => 'listSnapshotPolicies' in store.getters.apis
        },
        {
          name: 'metrics',
          resourceType: 'Volume',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/StatsTab.vue'))),
          show: (record) => { return store.getters.features.instancesdisksstatsretentionenabled && 'listVolumesUsageHistory' in store.getters.apis }
        },
        {
          name: 'events',
          resourceType: 'Volume',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/EventsTab.vue'))),
          show: () => { return 'listEvents' in store.getters.apis }
        },
        {
          name: 'comments',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/AnnotationsTab.vue'))),
          show: () => 'listAnnotations' in store.getters.apis
        }
      ],
      searchFilters: () => {
        const filters = ['name', 'zoneid', 'domainid', 'account', 'state', 'tags', 'serviceofferingid', 'diskofferingid', 'kmskeyid', 'isencrypted']
        if (['Admin', 'DomainAdmin'].includes(store.getters.userInfo.roletype)) {
          filters.push('storageid')
        }
        return filters
      },
      actions: [
        {
          api: 'createVolume',
          icon: 'plus-outlined',
          docHelp: 'adminguide/storage.html#creating-a-new-volume',
          label: 'label.action.create.volume',
          show: isZoneCreated,
          listView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateVolume.vue')))
        },
        {
          api: 'createVolume',
          icon: 'cloud-upload-outlined',
          docHelp: 'adminguide/storage.html#uploading-an-existing-volume-to-a-virtual-machine',
          label: 'label.upload.volume.from.local',
          show: () => { return isZoneCreated() && 'getUploadParamsForVolume' in store.getters.apis },
          listView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/UploadLocalVolume.vue')))
        },
        {
          api: 'uploadVolume',
          icon: 'link-outlined',
          docHelp: 'adminguide/storage.html#uploading-an-existing-volume-to-a-virtual-machine',
          label: 'label.upload.volume.from.url',
          show: isZoneCreated,
          listView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/UploadVolume.vue')))
        },
        {
          api: 'attachVolume',
          disabled: record => isFtProtected(record),
          tooltip: record => ftctlOperationReason(record),
          icon: 'paper-clip-outlined',
          label: 'label.action.attach.disk',
          dataView: true,
          show: (record) => { return ['Allocated', 'Ready', 'Uploaded'].includes(record.state) && !('virtualmachineid' in record) },
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/AttachVolume.vue')))
        },
        {
          api: 'detachVolume',
          disabled: record => isFtProtected(record) || typeof record.volumemutationblockedreason !== 'string' || !!record.volumemutationblockedreason,
          tooltip: record => ftctlOperationReason(record) || (typeof record.volumemutationblockedreason !== 'string' ? 'message.vmvolume.backup.unknown' : record.volumemutationblockedreason ? 'message.vmvolume.backup.blocked' : 'label.action.detach.disk'),
          icon: 'link-outlined',
          label: 'label.action.detach.disk',
          message: 'message.detach.disk',
          dataView: true,
          show: (record) => {
            return record.virtualmachineid &&
              ['Running', 'Stopped', 'Destroyed'].includes(record.vmstate) &&
              !isFastCloneFlattenActive(record)
          }
        },
        {
          api: 'assignVolume',
          icon: 'swap-outlined',
          label: 'label.volume.assign',
          dataView: true,
          popup: true,
          show: () => ['Admin', 'DomainAdmin'].includes(store.getters.userInfo.roletype),
          disabled: record => !!assignmentReason(record, store.getters.userInfo.roletype),
          tooltip: record => assignmentReason(record, store.getters.userInfo.roletype) || 'label.volume.assign',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/AssignVolume.vue')))
        },
        {
          api: 'createSharedVolumeReference',
          icon: 'link-outlined',
          label: 'label.volume.shared.reference.create',
          dataView: true,
          popup: true,
          show: record => store.getters.userInfo?.roletype === 'Admin' &&
            !record.sharedreferencesourceid && ['DATADISK', 'DATA'].includes(record.type) &&
            record.state === 'Ready' && String(record.cachemode).toLowerCase() === 'none' &&
            record.allocation?.evidence === 'verified' && record.allocation?.actualformat === 'raw' &&
            ['falloc', 'off'].includes(record.allocation?.requestedpolicy),
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateSharedVolumeReference.vue')))
        },
        {
          api: 'updateVolume',
          icon: 'edit-outlined',
          label: 'label.edit',
          dataView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/UpdateVolume.vue'))),
          args: ['name', 'deleteprotection']
        },
        {
          api: 'updateCompressDedup',
          icon: 'clear-outlined',
          label: 'label.action.update.compress.dedup',
          message: 'message.enable.compress.dedup',
          dataView: true,
          show: (record) => { return record.virtualmachineid && ['Running'].includes(record.vmstate) && record.kvdoenable },
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/UpdateCompressDedup.vue')))
        },
        {
          api: 'createSnapshot',
          icon: 'camera-outlined',
          docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
          label: 'label.action.take.snapshot',
          dataView: true,
          show: (record, store) => {
            return record.state === 'Ready' &&
              (record.hypervisor !== 'KVM' ||
                ['Stopped', 'Destroyed'].includes(record.vmstate) ||
                store.features.kvmsnapshotenabled)
          },
          disabled: record => isFtProtected(record) || isFastCloneFlattenActive(record),
          tooltip: record => ftctlOperationReason(record) || (isFastCloneFlattenActive(record) ? 'message.sharedmountpoint.clone.flatten.in.progress' : 'label.action.take.snapshot'),
          popup: true,
          standardDialogSize: 'md',
          snapshotStandardDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/TakeSnapshot.vue')))
        },
        {
          api: 'createSnapshotPolicy',
          icon: 'clock-circle-outlined',
          docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
          label: 'label.action.recurring.snapshot',
          dataView: true,
          show: (record, store) => {
            return record.state === 'Ready' &&
              (record.hypervisor !== 'KVM' ||
                (['Stopped', 'Destroyed'].includes(record.vmstate)) ||
                (store.features.kvmsnapshotenabled))
          },
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/RecurringSnapshotVolume.vue'))),
          mapping: {
            volumeid: {
              value: (record) => { return record.id }
            },
            intervaltype: {
              options: ['HOURLY', 'DAILY', 'WEEKLY', 'MONTHLY']
            }
          }
        },
        {
          api: 'resizeVolume',
          icon: 'fullscreen-outlined',
          docHelp: 'adminguide/storage.html#resizing-volumes',
          label: 'label.action.resize.volume',
          dataView: true,
          popup: true,
          show: (record) => { return ['Allocated', 'Ready'].includes(record.state) },
          disabled: record => isFtProtected(record) || isFastCloneFlattenActive(record),
          tooltip: record => ftctlOperationReason(record) || (isFastCloneFlattenActive(record) ? 'message.sharedmountpoint.clone.flatten.in.progress' : 'label.action.resize.volume'),
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/ResizeVolume.vue')))
        },
        {
          api: 'migrateVolume',
          permission: ['migrateVolume', 'findStoragePoolsForMigration', 'listStoragePools', 'listDiskOfferings'],
          icon: 'drag-outlined',
          docHelp: 'adminguide/storage.html#id2',
          label: 'label.migrate.volume',
          args: ['volumeid', 'storageid', 'livemigrate'],
          dataView: true,
          show: (record, store) => { return record.state === 'Ready' && !record.kvdoenable },
          disabled: record => isFtProtected(record) || isFastCloneFlattenActive(record),
          tooltip: record => ftctlOperationReason(record) || (isFastCloneFlattenActive(record) ? 'message.sharedmountpoint.clone.flatten.in.progress' : 'label.migrate.volume'),
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/MigrateVolume.vue')))
        },
        {
          api: 'migrateVolumesToKMS',
          icon: 'lock-outlined',
          docHelp: 'adminguide/kms.html#migrating-existing-volumes-to-kms',
          label: 'label.migrate.volume.to.kms',
          message: 'message.action.migrate.volume.to.kms',
          dataView: true,
          popup: true,
          show: (record, store) => {
            return record.encryptformat && !record.kmskeyid &&
              ['Ready', 'Allocated'].includes(record.state)
          },
          args: ['kmskeyid'],
          mapping: {
            volumeids: {
              value: (record) => { return record.id }
            }
          }
        },
        {
          api: 'changeOfferingForVolume',
          icon: 'swap-outlined',
          docHelp: 'adminguide/storage.html#id2',
          label: 'label.change.offering.for.volume',
          args: ['id', 'diskofferingid', 'size', 'miniops', 'maxiops', 'automigrate'],
          dataView: true,
          show: (record, store) => { return ['Allocated', 'Ready'].includes(record.state) },
          disabled: record => isFtProtected(record) || isFastCloneFlattenActive(record),
          tooltip: record => ftctlOperationReason(record) || (isFastCloneFlattenActive(record) ? 'message.sharedmountpoint.clone.flatten.in.progress' : 'label.change.offering.for.volume'),
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/ChangeOfferingForVolume.vue')))
        },
        {
          api: 'extractVolume',
          icon: 'cloud-download-outlined',
          label: 'label.action.download.volume',
          message: 'message.download.volume.confirm',
          dataView: true,
          show: (record) => { return record.state === 'Ready' && (record.vmstate === 'Stopped' || !record.virtualmachineid) },
          disabled: record => isFastCloneFlattenActive(record),
          tooltip: (record) => isFastCloneFlattenActive(record) ? 'message.sharedmountpoint.clone.flatten.in.progress' : 'label.action.download.volume',
          args: ['zoneid', 'mode'],
          mapping: {
            zoneid: {
              value: (record) => { return record.zoneid }
            },
            mode: {
              value: (record) => { return 'HTTP_DOWNLOAD' }
            }
          },
          response: (result) => { return `Please click <a href="${result.volume.url}" target="_blank">${result.volume.url}</a> to download.` }
        },
        {
          api: 'createTemplate',
          icon: 'picture-outlined',
          label: 'label.action.create.template.from.volume',
          dataView: true,
          show: (record) => {
            return record.state === 'Ready' && (record.vmstate === 'Stopped' || !record.virtualmachineid)
          },
          disabled: isFastCloneFlattenActive,
          tooltip: (record) => isFastCloneFlattenActive(record) ? 'message.sharedmountpoint.clone.flatten.in.progress' : 'label.action.create.template.from.volume',
          popup: true,
          standardDialogSize: 'md',
          snapshotStandardDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateTemplate.vue')))
        },
        {
          api: 'recoverVolume',
          icon: 'medicine-box-outlined',
          label: 'label.action.recover.volume',
          message: 'message.action.recover.volume',
          dataView: true,
          show: (record, store) => {
            return (['Admin', 'DomainAdmin'].includes(store.userInfo.roletype) || store.features.allowuserexpungerecovervolume) && record.state === 'Destroy'
          }
        },
        {
          api: 'destroyVolume',
          icon: 'delete-outlined',
          label: 'label.action.destroy.volume',
          message: 'message.action.destroy.volume',
          dataView: true,
          args: (record, store) => {
            return (['Admin'].includes(store.userInfo.roletype) || store.features.allowuserexpungerecovervolume)
              ? ['expunge'] : []
          },
          show: (record, store) => {
            return !['Destroy', 'Destroyed', 'Expunging', 'Expunged', 'Migrating', 'Uploading', 'UploadError', 'Creating', 'Allocated', 'Uploaded'].includes(record.state) &&
              record.type !== 'ROOT' && !record.virtualmachineid
          },
          disabled: (record, store, selection) => !!volumeDeleteReason(selection?.length ? selection : [record], store, 'destroyVolume'),
          tooltip: (record, store, selection) => volumeDeleteReason(selection?.length ? selection : [record], store, 'destroyVolume') || 'label.action.destroy.volume'
        },
        {
          api: 'deleteVolume',
          icon: 'delete-outlined',
          label: 'label.action.delete.volume',
          message: 'message.action.delete.volume',
          dataView: true,
          show: canDeleteVolume,
          groupAction: true,
          popup: true,
          disabled: (record, store, selection) => !!volumeDeleteReason(selection?.length ? selection : [record], store),
          tooltip: (record, store, selection) => volumeDeleteReason(selection?.length ? selection : [record], store) || 'label.action.delete.volume',
          groupMap: (selection) => { return selection.map(x => { return { id: x } }) }
        }
      ]
    },
    {
      name: 'snapshot',
      title: 'label.storage.volume.snapshots',
      icon: 'build-outlined',
      docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
      permission: ['listSnapshots'],
      resourceType: 'Snapshot',
      columns: (getters, route) => {
        const fields = ['name', 'state', 'volumename', 'intervaltype', 'physicalsize', 'virtualsize', 'created']
        if (route?.query.showunique === 'false') fields.splice(1, 0, { field: 'copy', customTitle: 'snapshot.search.location' }, { field: 'datastorename', customTitle: 'storage' })
        if (store.getters.features.snapshotshowchainsize) {
          fields.splice(fields.indexOf('created'), 0, 'chainsize', 'parentname')
        }
        if (['Admin', 'DomainAdmin'].includes(store.getters.userInfo.roletype)) {
          fields.push('account')
          if (store.getters.listAllProjects) {
            fields.push('project')
          }
          fields.push('domain')
        } else if (store.getters.listAllProjects) {
          fields.push('project')
        }
        fields.push('zonename')
        return fields
      },
      details: () => {
        const fields = ['name', 'id', 'volumename', 'volumetype', 'snapshottype', 'intervaltype', 'physicalsize', 'virtualsize', 'account', 'domain', 'created']
        if (store.getters.features.snapshotshowchainsize) {
          fields.splice(fields.indexOf('account'), 0, 'chainsize', 'parentname')
        }
        return fields
      },
      tabs: [
        {
          name: 'details',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/StorageSnapshotDetails.vue')))
        },
        {
          name: 'zones',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotZones.vue')))
        },
        {
          name: 'events',
          resourceType: 'Snapshot',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/EventsTab.vue'))),
          show: () => { return 'listEvents' in store.getters.apis }
        },
        {
          name: 'comments',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/AnnotationsTab.vue')))
        }
      ],
      searchFilters: () => {
        const filters = ['name', 'volumeid', 'snapshottype', 'intervaltype', 'showunique', 'locationtype', 'domainid', 'account', 'tags', 'zoneid']
        if (['Admin', 'DomainAdmin'].includes(store.getters.userInfo.roletype)) {
          filters.push('storageid')
          filters.push('imagestoreid')
        }
        return filters
      },
      actions: [
        {
          api: 'deleteSnapshot',
          icon: 'tool-outlined',
          label: 'label.snapshot.recovery',
          listView: true,
          popup: true,
          standardDialogSize: 'md',
          snapshotStandardDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotDeletionRecovery.vue')))
        },
        {
          api: 'createTemplate',
          icon: 'picture-outlined',
          label: 'label.create.template',
          dataView: true,
          show: (record) => { return record.state === 'BackedUp' },
          popup: true,
          standardDialogSize: 'md',
          snapshotStandardDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateTemplate.vue')))
        },
        {
          api: 'createVolume',
          icon: 'hdd-outlined',
          label: 'label.action.create.volume',
          dataView: true,
          show: (record) => { return record.state === 'BackedUp' },
          popup: true,
          standardDialogSize: 'md',
          snapshotStandardDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateVolume.vue')))
        },
        {
          api: 'revertSnapshot',
          storageSnapshotMode: true,
          disabled: (record, store, selectedItems) => isFtProtected(record, selectedItems),
          tooltip: (record, store, selectedItems) => ftctlOperationReason(record, selectedItems),
          selfManagedDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/StorageSnapshotActionDialog.vue'))),
          icon: 'sync-outlined',
          label: 'label.action.revert.snapshot',
          message: 'message.action.revert.snapshot',
          dataView: true,
          show: (record) => { return record.state === 'BackedUp' && record.revertable }
        },
        {
          api: 'archiveSnapshot',
          storageSnapshotMode: true,
          disabled: (record, store, selectedItems) => isFtProtected(record, selectedItems),
          tooltip: (record, store, selectedItems) => ftctlOperationReason(record, selectedItems),
          selfManagedDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/StorageSnapshotActionDialog.vue'))),
          icon: 'inbox-outlined',
          label: 'label.action.archive.snapshot',
          dataView: true,
          show: record => ['BackedUp', 'CreatedOnPrimary', 'Error'].includes(record.state)
        },
        {
          api: 'extractSnapshot',
          storageSnapshotMode: true,
          selfManagedDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/StorageSnapshotActionDialog.vue'))),
          icon: 'cloud-download-outlined',
          label: 'label.action.download.snapshot',
          message: 'message.action.download.snapshot',
          dataView: true,
          show: (record, store) => {
            return (['Admin'].includes(store.userInfo.roletype) || // If admin or owner or belongs to current project
              ((record.domainid === store.userInfo.domainid && record.account === store.userInfo.account) ||
                (record.domainid === store.userInfo.domainid && record.projectid && store.project && store.project.id && record.projectid === store.project.id))) &&
              record.state === 'BackedUp'
          }
        },
        {
          api: 'deleteSnapshot',
          storageSnapshotMode: true,
          disabled: (record, store, selectedItems) => isFtProtected(record, selectedItems),
          tooltip: (record, store, selectedItems) => ftctlOperationReason(record, selectedItems),
          selfManagedDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/StorageSnapshotActionDialog.vue'))),
          icon: 'delete-outlined',
          label: 'label.action.delete.snapshot',
          toolbarLabel: 'label.action.delete.snapshot',
          message: 'message.action.delete.snapshot',
          dataView: true,
          show: (record) => { return record.state !== 'Destroyed' },
          groupAction: true,
          popup: true,
          groupMap: (selection) => { return selection.map(x => { return { id: x } }) }
        }
      ]
    },
    {
      name: 'snapshotpolicy',
      title: 'label.snapshotpolicies',
      icon: 'build-outlined',
      docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
      permission: ['listSnapshotPolicies'],
      resourceType: 'SnapshotPolicy',
      tabs: [
        { name: 'details', component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotPolicyDetails.vue'))) },
        {
          name: 'events',
          resourceType: 'SnapshotPolicy',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/EventsTab.vue'))),
          show: () => { return 'listEvents' in store.getters.apis }
        }
      ],
      params: { listall: true },
      columns: () => {
        var fields = ['intervaltype', 'maxsnaps', 'schedule', 'timezone', 'volumename', 'schedulingenabled']
        return fields
      },
      searchFilters: ['volumeid'],
      actions: [
        {
          api: 'createSnapshotPolicy',
          icon: 'edit-outlined',
          label: 'label.snapshot.policy.edit',
          dataView: true,
          show: record => !!record.id && canEditPolicy(store.getters.apis || {}),
          selfManagedDialog: true,
          popup: true,
          policyMode: 'edit',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotPolicyActionDialog.vue')))
        },
        {
          api: 'updateSnapshotPolicy',
          icon: 'pause-circle-outlined',
          label: 'label.snapshot.policy.pause',
          dataView: true,
          show: record => record.fordisplay === true && canManagePolicy(store.getters),
          selfManagedDialog: true,
          popup: true,
          policyMode: 'pause',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotPolicyActionDialog.vue')))
        },
        {
          api: 'updateSnapshotPolicy',
          icon: 'play-circle-outlined',
          label: 'label.snapshot.policy.resume',
          dataView: true,
          show: record => record.fordisplay === false && canManagePolicy(store.getters),
          selfManagedDialog: true,
          popup: true,
          policyMode: 'resume',
          drVolumeOperation: 'resumeSnapshotPolicy',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotPolicyActionDialog.vue')))
        },
        {
          api: 'createSnapshotPolicy',
          icon: 'plus-outlined',
          docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
          label: 'label.action.create.recurring.snapshot',
          listView: true,
          show: () => { return 'createSnapshotPolicy' in store.getters.apis },
          popup: true,
          standardDialogSize: 'md',
          snapshotStandardDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/RecurringSnapshotVolume.vue'))),
          mapping: {
            intervaltype: {
              options: ['HOURLY', 'DAILY', 'WEEKLY', 'MONTHLY']
            }
          }
        },
        {
          api: 'deleteSnapshotPolicies',
          icon: 'delete-outlined',
          label: 'label.delete.snapshot.policy',
          toolbarLabel: 'label.snapshot.policy.bulk.delete',
          groupAction: true,
          groupShow: (selection, getters) => selection.length > 0 && canDeletePolicy(getters.apis),
          dataView: true,
          show: record => !!record.id && canDeletePolicy(store.getters.apis),
          popup: true,
          selfManagedDialog: true,
          snapshotStandardDialog: true,
          policyDeleteDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SnapshotPolicyDeleteAction.vue')))
        }
      ]
    },
    {
      name: 'backup',
      title: 'label.backups',
      icon: 'cloud-upload-outlined',
      permission: ['listBackups'],
      params: { listvmdetails: 'true' },
      columns: ['name', 'status', 'compressionstatus', 'validationstatus', 'size', 'virtualsize', 'virtualmachinename', 'backupofferingname', 'intervaltype', 'type', 'created', 'account', 'domain', 'zone'],
      details: ['name', 'description', 'virtualmachinename', 'id', 'intervaltype', 'type', 'externalid', 'size', 'virtualsize', 'volumes', 'backupofferingname', 'backupjobdetails', 'restorejobid', 'restorejobstate', 'restorejobdetails', 'restorejoblogpath', 'zone', 'account', 'domain', 'created'],
      searchFilters: () => {
        var filters = ['name', 'virtualmachineid', 'zoneid', 'domainid', 'account', 'backupofferingname', 'status']
        return filters
      },
      tabs: [
        {
          name: 'details',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/DetailsTab.vue')))
        },
        {
          name: 'instance.metadata',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/BackupMetadata.vue')))
        }
      ],
      actions: [
        {
          api: 'restoreBackup',
          icon: 'sync-outlined',
          docHelp: 'adminguide/virtual_machines.html#restoring-instance-backups',
          label: 'label.backup.restore',
          successMessage: 'label.backup.restore.requested',
          message: 'message.backup.restore',
          isFetchData: false,
          dataView: true,
          show: (record) => { return ['BackingUp', 'BackedUp', 'Restoring'].includes(record.status) },
          disabled: (record) => { return isAblestackOriginalVmUnavailable(record) || record.restoreavailable === false || isBackupOperationInProgress(record) },
          tooltip: (record) => isAblestackOriginalVmUnavailable(record)
            ? 'message.backup.original.vm.unavailable'
            : getBackupOperationActionTooltip(record, 'label.backup.restore'),
          args: (record) => {
            if (!isKbossBackupProvider(record)) return []
            const fields = []
            fields.push('quickrestore')
            if (isAdmin()) {
              fields.push('hostid')
            }
            return fields
          }
        },
        {
          api: 'restoreVolumeFromBackupAndAttachToVM',
          icon: 'paper-clip-outlined',
          label: 'label.backup.attach.restore',
          message: 'message.backup.attach.restore',
          dataView: true,
          show: (record) => { return ['BackingUp', 'BackedUp', 'Restoring'].includes(record.status) },
          disabled: (record) => { return record.restoreavailable === false || isBackupOperationInProgress(record) },
          tooltip: (record) => getBackupOperationActionTooltip(record, 'label.backup.attach.restore'),
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/RestoreAttachBackupVolume.vue')))
        },
        {
          api: 'createVMFromBackup',
          icon: 'caret-right-outlined',
          docHelp: 'adminguide/virtual_machines.html#creating-a-new-instance-from-backup',
          label: 'label.create.instance.from.backup',
          message: 'message.backup.restore',
          dataView: true,
          popup: true,
          show: (record) => { return ['BackingUp', 'BackedUp', 'Restoring'].includes(record.status) },
          disabled: (record) => { return record.restoreavailable === false || isBackupOperationInProgress(record) },
          tooltip: (record) => getBackupOperationActionTooltip(record, 'label.create.instance.from.backup'),
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateVMFromBackup.vue')))
        },
        {
          api: 'updateBackupJobBandwidth',
          disabled: record => record.backupcancellationpending === true,
          icon: 'thunderbolt-outlined',
          label: 'label.action.update.backup.bandwidth',
          dataView: true,
          popup: true,
          show: (record) => { return record.status === 'BackingUp' && isLiveBandwidthBackup(record) && !hasSubmittedCommvaultJob(record) },
          suppressErrorNotification: true,
          args: ['id', 'bandwidthlimitmbps'],
          mapping: {
            id: {
              value: (record) => { return record.id }
            }
          }
        },
        {
          api: 'getBackupImageInfo',
          icon: 'info-circle-outlined',
          label: 'label.backup.image.information',
          dataView: true,
          popup: true,
          show: record => isAdmin() && String(record.provider || '').toLowerCase() === 'ablestack-netbackup' && isVolumeBackup(record),
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/BackupImageInfo.vue')))
        },
        {
          api: 'getBackupStagingInfo',
          icon: 'tool-outlined',
          label: 'label.backup.staging.management',
          dataView: true,
          popup: true,
          show: (record) => isAdmin() && ['ablestack-commvault', 'ablestack-netbackup', 'ablestack-veeam'].includes(String(record.provider || '').toLowerCase()) && record.stagingmanagementrequired === true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/BackupStagingManagement.vue')))
        },
        {
          api: 'cancelBackupStagingJob',
          icon: 'stop-outlined',
          label: 'label.cancel',
          message: 'message.confirm.cancel.backup',
          dataView: true,
          show: (record) => record?.stagingqueue?.state === 'WAITING',
          args: ['id', 'operation', 'stagingjobid'],
          mapping: {
            id: { value: (record) => record.id },
            operation: { value: (record) => record.stagingqueue.operation },
            stagingjobid: { value: (record) => record.stagingqueue.stagingjobid }
          }
        },
        {
          api: 'cancelBackup',
          successMessage: 'message.backup.cancellation.accepted',
          disabled: record => record.backupcancellationpending === true,
          icon: 'stop-outlined',
          label: 'label.cancel',
          message: 'message.confirm.cancel.backup',
          dataView: true,
          show: (record) => {
            if (record.status !== 'BackingUp' || isBackupSourceControlClosed(record)) return false
            if (record?.stagingqueue?.state === 'WAITING') return false
            if (isVolumeBackup(record) || String(record.provider || '').toLowerCase() === 'ablestack-nas') return hasBackupCapability(record, 'cancel')
            return !hasSubmittedCommvaultJob(record)
          },
          args: ['id'],
          mapping: {
            id: {
              value: (record) => { return record.id }
            }
          }
        },
        {
          api: 'removeVirtualMachineFromBackupOffering',
          icon: 'scissor-outlined',
          label: 'label.backup.offering.remove',
          message: getAblestackBackupOfferingRemovalMessage,
          dataView: true,
          show: (record) => { return record.state !== 'Destroyed' && record.vmbackupofferingremoved !== true },
          disabled: (record) => { return isBackupOperationInProgress(record) },
          tooltip: (record) => getBackupOperationActionTooltip(record, 'label.backup.offering.remove'),
          args: ['forced', 'virtualmachineid'],
          mapping: {
            forced: {
              value: (record) => !isAblestackBackupProvider(record)
            },
            virtualmachineid: {
              value: (record) => { return record.virtualmachineid }
            }
          }
        },
        {
          api: 'deleteBackup',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/DeleteBackup.vue'))),
          dialogWidth: 720,
          icon: 'delete-outlined',
          label: 'label.delete.backup',
          message: 'message.delete.backup',
          dataView: true,
          show: (record) => { return record.state !== 'Destroyed' },
          disabled: (record) => { return isBackupOperationInProgress(record) },
          tooltip: (record) => getBackupOperationActionTooltip(record, 'label.delete.backup'),
          groupAction: true,
          popup: true,
          groupMap: (selection, values) => { return selection.map(x => { return { id: x, forced: values.forced } }) },
          args: ['forced']
        }
      ]
    },
    {
      name: 'backupschedule',
      title: 'label.backup.schedules',
      icon: 'build-outlined',
      docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
      permission: ['listBackupSchedule'],
      resourceType: 'backupSchedule',
      params: { listall: true },
      columns: () => {
        var fields = ['intervaltype', 'maxbackups', 'schedule', 'timezone', 'virtualmachinename', 'quiescevm']
        return fields
      },
      searchFilters: ['virtualmachineid', 'intervaltype', 'quiescevm'],
      actions: [
        {
          api: 'createBackupSchedule',
          icon: 'plus-outlined',
          docHelp: 'adminguide/storage.html#working-with-volume-snapshots',
          label: 'label.action.create.backup.schedule',
          listView: true,
          show: () => { return 'createBackupSchedule' in store.getters.apis },
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/compute/backup/CreateBackupSchedule.vue'))),
          mapping: {
            intervaltype: {
              options: ['HOURLY', 'DAILY', 'WEEKLY', 'MONTHLY']
            }
          }
        },
        {
          api: 'deleteBackupSchedule',
          icon: 'delete-outlined',
          label: 'label.delete.backup.schedule',
          message: 'message.action.delete.backup.schedule',
          dataView: true,
          show: (record) => true,
          args: ['id'],
          mapping: {
            id: {
              value: (record) => record.id
            }
          }
        }
      ]
    },
    {
      name: 'buckets',
      title: 'label.buckets',
      icon: 'funnel-plot-outlined',
      permission: ['listBuckets'],
      searchFilters: () => store.getters.project?.id || store.getters.listAllProjects ? ['name'] : ['name', 'domainid', 'account'],
      columns: ['name', 'state', 'objectstore', { field: 'size', customTitle: 'used.capacity' }, { field: 'quota', customTitle: 'total.allocated.capacity' }, 'account'],
      details: ['id', 'name', 'state', 'objectstore', 'credentialstate', 'credentialchecked', 'quotaoperationtype', 'quotaoperationstate', 'quotaoperationid', 'quotaoperationupdated', 'usagestatus', 'usagelastupdated', 'usagelastattempt', { field: 'size', customTitle: 'used.capacity' }, 'url', 'credentialrevision', 'account', 'domain', 'created', { field: 'quota', customTitle: 'total.allocated.capacity' }, 'protectionverificationstate', 'protectionverifiedat', 'policy'],
      tabs: [
        {
          name: 'details',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/DetailsTab.vue')))
        },
        {
          name: 'browser',
          resourceType: 'Bucket',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/ObjectStoreBrowser.vue'))),
          show: (record) => { return record.provider !== 'Simulator' }

        },
        {
          name: 'protection',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/BucketProtection.vue'))),
          show: record => !!store.getters.apis.getBucketProtection
        },
        {
          name: 'versions',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/BucketVersions.vue'))),
          show: record => record.provider === 'Glue' && !!store.getters.apis.listBucketObjectVersions
        },
        {
          name: 'events',
          resourceType: 'Bucket',
          component: shallowRef(defineAsyncComponent(() => import('@/components/view/EventsTab.vue'))),
          show: () => { return 'listEvents' in store.getters.apis }
        }
      ],
      actions: [
        {
          api: 'createBucket',
          dialogWidth: 'min(720px, calc(100vw - 32px))',
          icon: 'plus-outlined',
          docHelp: 'installguide/configuration.html#create-bucket',
          label: 'label.create.bucket',
          listView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateBucket.vue')))
        },
        {
          api: 'getBucketCredentials',
          icon: 'key-outlined',
          label: 'label.bucket.credentials.manage',
          dialogWidth: 'min(720px, calc(100vw - 32px))',
          dataView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/BucketCredentials.vue'))),
          show: record => record.state === 'Created'
        },
        {
          api: 'updateBucket',
          dialogWidth: 'min(720px, calc(100vw - 32px))',
          icon: 'edit-outlined',
          docHelp: 'adminguide/object_storage.html#update-bucket',
          label: 'label.bucket.update',
          dataView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/UpdateBucket.vue'))),
          show: (record) => { return record.state !== 'Destroyed' }
        },
        {
          api: 'getBucketDeletionImpact',
          icon: 'delete-outlined',
          label: 'label.bucket.delete',
          dataView: true,
          popup: true,
          dialogWidth: 'min(720px, calc(100vw - 32px))',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/BucketDeletion.vue'))),
          show: record => record.provider === 'Glue'
        },
        {
          api: 'purgeBucket',
          icon: 'clear-outlined',
          label: 'label.bucket.purge',
          dataView: true,
          popup: true,
          dialogWidth: 'min(720px, calc(100vw - 32px))',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/PurgeBucket.vue'))),
          show: record => record.provider === 'Glue'
        },
        {
          api: 'deleteBucket',
          toolbarLabel: 'label.bucket.delete.empty',
          icon: 'delete-outlined',
          label: 'label.bucket.delete',
          message: 'message.bucket.delete',
          dataView: false,
          show: (record) => { return record.state !== 'Destroyed' },
          groupAction: true,
          popup: true,
          groupMap: (selection) => { return selection.map(x => { return { id: x } }) }
        }
      ]
    },
    {
      name: 'sharedfs',
      title: 'label.shared.filesystems',
      icon: 'file-text-outlined',
      permission: ['listSharedFileSystems'],
      resourceType: 'SharedFS',
      columns: () => {
        const fields = ['name', 'state', 'setupstatus', 'capacity']
        const metricsFields = ['diskkbsread', 'diskkbswrite', 'utilization', 'physicalsize']

        if (store.getters.metrics) {
          fields.push(...metricsFields)
        }
        if (store.getters.userInfo.roletype === 'Admin') {
          fields.push('storage')
          fields.push('account')
        } else if (store.getters.userInfo.roletype === 'DomainAdmin') {
          fields.push('account')
        }
        if (store.getters.listAllProjects) {
          fields.push('project')
        }
        fields.push('zonename')

        return fields
      },
      optionalColumns: ['sizegb', 'bootrecovery'],
      details: ['id', 'name', 'description', 'state', 'filesystem', 'diskofferingdisplaytext', 'ipaddress', 'provider', 'protocol', 'provisioningtype', 'utilization', 'diskkbsread', 'diskkbswrite', 'diskioread', 'diskiowrite', 'account', 'domain', 'created'],
      tabs: [{
        component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SharedFSTab.vue')))
      }],
      searchFilters: () => {
        var filters = ['name', 'zoneid', 'domainid', 'account', 'networkid', 'serviceofferingid', 'diskofferingid']
        return filters
      },
      actions: [
        {
          api: 'createSharedFileSystem',
          fixedFormFooter: true,
          icon: 'plus-outlined',
          docHelp: 'adminguide/storage.html#creating-a-new-file-share',
          label: 'label.create.sharedfs',
          listView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/CreateSharedFS.vue')))
        },
        {
          api: 'getSharedFileSystemPreparation',
          icon: 'clock-circle-outlined',
          label: 'label.sharedfs.preparation.status',
          dataView: true,
          popup: true,
          selfManagedDialog: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SharedFSPreparationStatus.vue'))),
          show: record => !!record.creationrequestid && !!record.preparation
        },
        {
          api: 'resumeSharedFileSystemCreation',
          icon: 'reload-outlined',
          label: 'sharedfs.csi.retryStart',
          message: 'sharedfs.csi.confirmStart',
          dataView: true,
          popup: true,
          args: [],
          mapping: {
            id: { value: record => record.id },
            requestid: { value: record => record.creationrequestid },
            action: { value: () => 'RETRY_START' }
          },
          show: record => record.creationstage === 'OBSERVATION_PENDING' && record.state === 'Error' &&
            record.backingmode === 'NEW' && record.vmstate === 'Stopped' && !!record.creationrequestid &&
            !!record.virtualmachineid && !record.preparation && !record.volumeid && /^cks-pvc-[0-9a-f]{32}-[0-9a-f]{32}-(nfs|smb|iscsi|nvmeof)$/.test(record.name)
        },
        {
          api: 'resumeSharedFileSystemCreation',
          icon: 'close-circle-outlined',
          label: 'label.sharedfs.initial.cancel',
          message: 'message.sharedfs.initial.corrupt',
          dataView: true,
          popup: true,
          args: [],
          mapping: {
            id: { value: record => record.id },
            requestid: { value: record => record.creationrequestid },
            action: { value: () => 'CANCEL_PREPARATION' }
          },
          show: record => record.creationstage === 'CORRUPT' && !!record.creationrequestid &&
            !record.virtualmachineid && ['Allocated', 'Error'].includes(record.state)
        },
        {
          api: 'updateSharedFileSystem',
          standardDialogSize: 'sm',
          icon: 'edit-outlined',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          label: 'label.update.sharedfs',
          dataView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/UpdateSharedFS.vue')))
        },
        {
          api: 'startSharedFileSystem',
          icon: 'caret-right-outlined',
          label: 'label.action.start.sharedfs',
          message: 'message.action.start.sharedfs',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          dataView: true,
          popup: true,
          groupAction: true,
          groupMap: (selection) => { return selection.map(x => { return { id: x } }) },
          show: (record) => { return ['Stopped'].includes(record.state) }
        },
        {
          api: 'stopSharedFileSystem',
          icon: 'poweroff-outlined',
          label: 'label.action.stop.sharedfs',
          message: 'message.action.stop.sharedfs',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          dataView: true,
          popup: true,
          groupAction: true,
          groupMap: (selection, values) => { return selection.map(x => { return { id: x, forced: values.forced } }) },
          args: ['forced'],
          show: (record) => { return ['Ready'].includes(record.state) }
        },
        {
          api: 'restartSharedFileSystem',
          icon: 'reload-outlined',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          label: 'label.action.restart.sharedfs',
          message: 'message.action.restart.sharedfs',
          dataView: true,
          popup: true,
          args: ['cleanup'],
          show: (record) => { return ['Stopped', 'Ready', 'Detached'].includes(record.state) }
        },
        {
          api: 'getSharedFileSystemComputeStatus',
          icon: 'arrows-alt-outlined',
          label: 'label.sharedfs.compute.online',
          dataView: true,
          popup: true,
          standardDialogSize: 'lg',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SharedFSCompute.vue'))),
          show: (record) => record.state === 'Ready' && 'changeSharedFileSystemServiceOffering' in store.getters.apis
        },
        {
          api: 'changeSharedFileSystemServiceOffering',
          standardDialogSize: 'md',
          icon: 'arrows-alt-outlined',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          label: 'label.change.service.offering',
          dataView: true,
          popup: true,
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/ChangeSharedFSServiceOffering.vue'))),
          show: (record) => { return ['Stopped'].includes(record.state) }
        },
        {
          api: 'destroySharedFileSystem',
          icon: 'delete-outlined',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          label: 'label.destroy.sharedfs',
          message: 'message.action.destroy.sharedfs',
          dataView: true,
          popup: true,
          standardDialogSize: 'xl',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SharedFSDeletion.vue'))),
          groupAction: true,
          groupMap: (selection, values) => { return selection.map(x => { return { id: x, expunge: values.expunge, forced: values.forced } }) },
          args: [],
          show: (record) => { return !['Destroyed', 'Expunging', 'Error'].includes(record.state) }
        },
        {
          api: 'recoverSharedFileSystem',
          icon: 'medicine-box-outlined',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          label: 'label.recover.sharedfs',
          message: 'message.action.recover.sharedfs',
          dataView: true,
          show: (record) => { return record.state === 'Destroyed' }
        },
        {
          api: 'expungeSharedFileSystem',
          icon: 'delete-outlined',
          docHelp: 'adminguide/storage.html#lifecycle-operations',
          label: 'label.expunge.sharedfs',
          message: 'message.action.expunge.sharedfs',
          dataView: true,
          popup: true,
          standardDialogSize: 'xl',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SharedFSDeletion.vue'))),
          show: (record) => { return ['Destroyed', 'Expunging', 'Error'].includes(record.state) }
        },
        {
          api: 'listSharedFileSystemDeletionOperations',
          listView: true,
          icon: 'clock-circle-outlined',
          toolbarLabel: 'label.sharedfs.delete.history',
          label: 'label.sharedfs.delete.history',
          dataView: false,
          popup: true,
          standardDialogSize: 'xl',
          component: shallowRef(defineAsyncComponent(() => import('@/views/storage/SharedFSDeletionHistory.vue')))
        }
      ]
    }
  ]
}
