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

<template>
  <div class="form vm-action-form" v-ctrl-enter="handleKeyboardSubmit">
    <a-alert
      v-if="protectedSourceStorage"
      type="info"
      show-icon
      :message="$t('message.dr.vm.operation.protected.source.storage')"
      class="top-spaced" />
    <a-alert v-if="!sameHostStorage" :type="extraConfigExist ? 'warning': 'info'">
      <template #message>
        <span v-html="extraConfigExist ? $t('message.migrate.instance.to.host') + $t('message.migrate.instance.to.host.extraconfig') : $t('message.migrate.instance.to.host')" />
      </template>
    </a-alert>
    <a-form-item v-if="sameHostModeAvailable" :label="$t('label.vm.storage.migration.mode')" class="top-spaced same-host-storage-migration">
      <a-radio-group v-model:value="sameHostStorage">
        <a-radio :value="false">{{ $t('label.vm.storage.migration.other.host') }}</a-radio>
        <a-radio :value="true">{{ $t('label.vm.storage.migration.same.host') }}</a-radio>
      </a-radio-group>
    </a-form-item>
    <a-form-item v-if="sameHostStorage" :label="$t('label.vm.storage.migration.current.host')" class="top-spaced">
      <span>{{ resource.hostname || resource.hostid }}</span>
    </a-form-item>
    <a-alert v-if="lookupError" type="error" show-icon :message="lookupError" class="top-spaced">
      <template #description><a-button size="small" @click="fetchData">{{ $t('label.retry') }}</a-button></template>
    </a-alert>
    <a-input-search
      v-if="!sameHostStorage"
      class="top-spaced"
      :placeholder="$t('label.search')"
      v-model:value="searchQuery"
      @search="fetchHostsForMigration"
      v-focus="true" />
    <a-table
      v-if="!sameHostStorage"
      class="top-spaced"
      size="small"
      :scroll="isUserVm ? { x: 760 } : undefined"
      :loading="loading"
      :columns="columns"
      :dataSource="hosts"
      :pagination="false"
      :rowKey="record => record.id">
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'name'">
          {{ record.name }}
          <a-tooltip v-if="record.name === $t('label.auto.assign')" :title="$t('message.migrate.instance.host.auto.assign')" placement="top">
            <info-circle-outlined class="table-tooltip-icon" />
          </a-tooltip>
        </template>
        <template v-if="column.key === 'suitability'">
          <check-circle-two-tone
            class="host-item__suitability-icon"
            twoToneColor="#52c41a"
            v-if="record.suitableformigration" />
          <close-circle-two-tone
            class="host-item__suitability-icon"
            twoToneColor="#f5222d"
            v-else />
        </template>
        <template v-if="column.key === 'memused'">
          <span v-if="record.memoryused">
            {{ $bytesToHumanReadableSize(record.memoryused) }}
          </span>
        </template>
        <template v-if="column.key === 'memoryallocatedpercentage'">
          {{ record.memoryallocatedpercentage }}
        </template>
        <template v-if="column.key === 'cluster'">
          {{ record.clustername }}
        </template>
        <template v-if="column.key === 'pod'">
          {{ record.podname }}
        </template>
        <template v-if="column.key === 'requiresstoragemigration'">
          {{ record.requiresStorageMotion ? $t('label.yes') : $t('label.no') }}
        </template>
        <template v-if="column.key === 'select'">
          <a-radio
            class="host-item__radio"
            @click="handleSelectedHostChange(record)"
            :checked="record.id === selectedHost.id"
            :disabled="loading || !record.suitableformigration"></a-radio>
        </template>
      </template>
    </a-table>
    <a-pagination
      v-if="!sameHostStorage"
      class="pagination"
      size="small"
      :current="page"
      :pageSize="pageSize"
      :total="totalCount"
      :showTotal="total => `${$t('label.total')} ${total} ${$t('label.items')}`"
      :pageSizeOptions="['10', '20', '40', '80', '100']"
      @change="handleChangePage"
      @showSizeChange="handleChangePageSize"
      showSizeChanger>
      <template #buildOptionText="props">
        <span>{{ props.value }} / {{ $t('label.page') }}</span>
      </template>
    </a-pagination>
    <a-alert
      v-if="crossClusterPlacement"
      class="top-spaced"
      type="warning"
      show-icon
      :message="$t('message.vm.storage.cross.cluster.cpu')"
      :description="$t('message.vm.storage.cross.cluster.guidance')" />

    <a-form-item
      v-if="isUserVm && hasVolumes && !sameHostStorage && !protectedSourceStorage"
      class="top-spaced">
      <template #label>
        <tooltip-label :title="$t('label.migrate.with.storage')" :tooltip="$t('message.migrate.with.storage')"/>
      </template>
      <a-switch
        v-model:checked="migrateWithStorage"
        :disabled="!explicitStoragePlacementAvailable && (!selectedHost.id || selectedHost.id === -1)" />
    </a-form-item>

    <a-radio-group
      v-if="showStoragePlacement && !sameHostStorage"
      v-model:value="migrateMode"
      @change="e => { handleMigrateModeChange(e.target.value) }">
      <a-radio class="radio-style" :value="1">
        {{ $t('label.migrate.instance.single.storage') }}
      </a-radio>
      <a-radio class="radio-style" :value="2">
        {{ $t('label.migrate.instance.specific.storages') }}
      </a-radio>
      <a-radio v-if="conversionAvailable" class="radio-style" :value="3">
        {{ $t('label.vm.storage.conversion.mode') }}
      </a-radio>
    </a-radio-group>

    <div v-if="showStoragePlacement && migrateMode === 1" :key="selectedHost.id">
      <storage-pool-select-view
        ref="storagePoolSelection"
        :autoAssignAllowed="false"
        :hostId="useLivePlan ? selectedHost.id : null"
        :dialog-layout="isUserVm"
        :resource="resource"
        @select="handleStoragePoolChange" />
    </div>
    <instance-volumes-storage-pool-select-list-view
      v-if="sameHostStorage || (showStoragePlacement && migrateMode === 2)"
      :key="selectedHost.id"
      class="top-spaced"
      :resource="resource"
      :hostId="useLivePlan ? selectedHost.id : null"
      :clusterId="selectedHost.id ? selectedHost.clusterid : null"
      :dialog-layout="isUserVm"
      @select="handleVolumeToPoolChange" />
    <vm-clone-placement
      v-if="showStoragePlacement && migrateMode === 3 && conversionAvailable"
      :key="selectedHost.id"
      :fixed-host-id="selectedHost.id"
      conversion-only
      live-placement
      :resource="resource"
      :volumes="volumes"
      :count="1"
      @change="handleConversionChange" />

    <a-checkbox v-if="showStoragePlacement && migrateMode === 3 && volumeToPoolSelection.length" v-model:checked="placementConfirmed" :disabled="submitting">
      {{ $t('message.vm.storage.confirm.placement') }}
    </a-checkbox>
    <a-alert
      v-if="isUserVm && !sameHostStorage && selectedHost.requiresStorageMotion && !migrateWithStorage"
      type="info"
      show-icon
      :message="$t('message.vm.storage.operation.auto')"
      class="top-spaced" />
    <a-alert v-if="useLivePlan && planLoading" type="info" show-icon class="top-spaced" :message="$t('message.live.migration.checking')" />
    <a-alert
      v-else-if="useLivePlan && (planError || (migrationPlan && !migrationPlan.supported))"
      type="warning"
      show-icon
      class="top-spaced"
      :message="planError || migrationReason(migrationBlockReason)">
      <template v-if="!planError && (showSameHostMoveGuidance || showFormatMoveGuidance)" #description>
        <ul class="migration-guidance">
          <li v-if="showSameHostMoveGuidance">
            {{ $t('message.vm.storage.migration.other.host.guidance', {
              mode: $t('label.vm.storage.migration.other.host'),
              withStorage: $t('label.migrate.with.storage')
            }) }}
          </li>
          <li>
            {{ $t('message.vm.storage.migration.stopped.guidance', { action: $t('label.migrate.instance.to.ps') }) }}
          </li>
          <li>
            {{ $t('message.vm.storage.migration.format.guidance', { formatConversion: $t('label.vm.storage.conversion.mode') }) }}
          </li>
        </ul>
      </template>
      <template v-else-if="planError" #description>
        <a-button size="small" @click="refreshLivePlan">{{ $t('label.retry') }}</a-button>
      </template>
    </a-alert>
    <a-alert
      v-else-if="sameHostStorage && migrationPlan?.supported"
      type="success"
      show-icon
      class="top-spaced"
      :message="$t('message.vm.storage.migration.same.host.verified')" />
    <vm-operation-volumes
      v-if="isUserVm && selectedHost.id"
      :volumes="volumes"
      :mappings="reviewMappings"
      :unresolved-target="reviewUnresolvedTarget" />
    <mold-dialog-actions :busy="submitting">
      <a-button @click="closeModal">{{ $t('label.cancel') }}</a-button>
      <a-button type="primary" ref="submit" :loading="submitting" :disabled="!formSubmitAllowed" @click="submitForm">{{ $t('label.ok') }}</a-button>
    </mold-dialog-actions>
  </div>
</template>

<script>
import { getAPI, postAPI } from '@/api'
import MoldDialogActions from '@/components/view/MoldDialogActions'
import TooltipLabel from '@/components/widgets/TooltipLabel'
import StoragePoolSelectView from '@/components/view/StoragePoolSelectView'
import InstanceVolumesStoragePoolSelectListView from '@/components/view/InstanceVolumesStoragePoolSelectListView'
import VmOperationVolumes from './VmOperationVolumes.vue'
import VmClonePlacement from './VmClonePlacement.vue'
import { readAllocationList } from '@/utils/volumeAllocation'

import { vmDisplayName } from '@/utils/vmIdentity'

export default {
  name: 'VMMigrateWizard',
  components: {
    MoldDialogActions,
    TooltipLabel,
    StoragePoolSelectView,
    InstanceVolumesStoragePoolSelectListView,
    VmOperationVolumes,
    VmClonePlacement
  },
  props: {
    resource: {
      type: Object,
      required: true
    }
  },
  data () {
    return {
      loading: true,
      volumesLoading: false,
      submitting: false,
      migrationPlan: null,
      planError: '',
      planLoading: false,
      planRequest: 0,
      hostLookupError: '',
      volumeLookupError: '',
      hostRequest: 0,
      volumeRequest: 0,
      hosts: [],
      selectedHost: {},
      sourceHost: null,
      searchQuery: '',
      totalCount: 0,
      page: 1,
      pageSize: 10,
      columns: [
        {
          key: 'name',
          title: this.$t('label.hostid')
        },
        {
          key: 'suitability',
          title: this.$t('label.suitability')
        },
        {
          title: this.$t('label.cpuused'),
          dataIndex: 'cpuused'
        },
        {
          key: 'memoryallocatedpercentage',
          title: this.$t('label.memoryallocated')
        },
        {
          key: 'memused',
          title: this.$t('label.memused')
        },
        {
          key: 'cluster',
          title: this.$t('label.cluster')
        },
        {
          key: 'pod',
          title: this.$t('label.pod')
        },
        {
          key: 'requiresstoragemigration',
          title: this.$t('label.storage.migration.required')
        },
        {
          key: 'select',
          title: this.$t('label.select')
        }
      ],
      sameHostStorage: false,
      migrateWithStorage: false,
      migrateMode: 1,
      placementConfirmed: false,
      volumeToPoolSelection: [],
      volumes: [],
      extraConfigExist: false
    }
  },
  created () {
    const _rawExtraCfg1 = this.resource?.details?.['extraconfig-1']
    const _asString = (_rawExtraCfg1 == null) ? '' : String(_rawExtraCfg1).trim()

    // 진짜 값이 있을 때만 (빈문자열, "undefined", "null" 모두 제외)
    if (_asString !== '' && _asString.toLowerCase() !== 'undefined' && _asString.toLowerCase() !== 'null') {
      this.extraConfigExist = true
    }
    this.fetchData()
    if (this.hasLivePlan && this.resource.hostid && !this.resource.clusterid && this.$store.getters.apis?.listHosts) {
      const id = this.resource.hostid
      getAPI('listHosts', { id }, { preserveOnFailure: true }).then(json => {
        if (this.resource.hostid === id) this.sourceHost = json.listhostsresponse?.host?.find(host => host.id === id)
      }).catch(() => { this.sourceHost = null })
    }
  },
  computed: {
    isUserVm () {
      return this.$route.meta.resourceType === 'UserVm'
    },
    hasVolumes () {
      return this.volumes && this.volumes.length > 0
    },
    lookupError () {
      return (!this.sameHostStorage && this.hostLookupError) || this.volumeLookupError
    },
    hasLivePlan () {
      return this.isUserVm && this.resource.hypervisor === 'KVM' && Boolean(this.$store.getters.apis?.getLiveVmStorageMigrationPlan)
    },
    protectedSourceStorage () {
      return this.resource?.drvmoperationrestrictions?.migrate_storage === 'PROTECTED_SOURCE_STORAGE'
    },
    sameHostModeAvailable () {
      return !this.protectedSourceStorage && this.hasLivePlan && this.resource.hostid && this.resource.state === 'Running' &&
        Boolean(this.$store.getters.apis?.getSameHostVmStorageMigrationPlan && this.$store.getters.apis?.migrateVmStorageOnSameHost)
    },
    useLivePlan () {
      return !this.protectedSourceStorage && this.hasLivePlan && this.selectedHost.id && this.selectedHost.id !== -1
    },
    explicitStoragePlacementAvailable () {
      return this.hasLivePlan && this.$store.getters.apis?.findHostsForMigration?.params?.some(param => param.name === 'explicitstorageplacement')
    },
    crossClusterPlacement () {
      if (!this.useLivePlan || this.sameHostStorage) return false
      const source = this.sourceHost?.id && this.sourceHost.id === this.resource.hostid ? this.sourceHost : this.resource
      const target = this.selectedHost
      if (source.clusterid && target.clusterid) return source.clusterid !== target.clusterid
      // Missing cluster identifiers cannot establish that both hosts share a cluster.
      return true
    },
    showStoragePlacement () {
      return this.migrateWithStorage && this.selectedHost.id && this.selectedHost.id !== -1
    },
    conversionAvailable () {
      return this.useLivePlan && ['listHosts', 'listStoragePools', 'listDiskOfferings', 'getVolumeAllocationCapabilities']
        .every(api => api in this.$store.getters.apis)
    },
    livePlanParams () {
      if (!this.useLivePlan || this.volumesLoading || this.lookupError ||
          (!this.sameHostStorage && this.migrateWithStorage && this.explicitStoragePlacementAvailable && !this.volumeToPoolSelection.length)) return null
      return {
        virtualmachineid: this.resource.id,
        hostid: this.selectedHost.id,
        ...this.migrationMappingParams(this.sameHostStorage || this.migrateWithStorage ? this.volumeToPoolSelection : [])
      }
    },
    migrationBlockReason () {
      if (this.migrationPlan?.reason) return this.migrationPlan.reason
      const reasons = new Set(this.migrationPlan?.volume?.map(row => row.reason).filter(Boolean))
      return reasons.size === 1 ? [...reasons][0] : null
    },
    showSameHostMoveGuidance () {
      return this.sameHostStorage && [
        'SAME_HOST_DISK_OR_POOL_UNSUPPORTED',
        'SAME_HOST_NO_ELIGIBLE_TARGET',
        'SAME_HOST_AGENT_UNSUPPORTED'
      ].includes(this.migrationPlan?.reason)
    },
    showFormatMoveGuidance () {
      const reason = 'LIVE_MIGRATION_RBD_FORMAT_CONVERSION_REQUIRED'
      return !this.sameHostStorage && (this.migrationPlan?.reason === reason ||
        this.migrationPlan?.volume?.some(row => row.reason === reason))
    },
    reviewUnresolvedTarget () {
      if (this.sameHostStorage && !this.migrationPlan?.supported) return 'label.vm.storage.operation.unassigned'
      return !this.sameHostStorage && this.requiresStorageMigration() ? 'label.auto.assign' : 'label.vm.storage.operation.keep'
    },
    reviewMappings () {
      if (this.sameHostStorage && !this.migrationPlan?.supported) return this.volumeToPoolSelection
      if (this.useLivePlan && this.migrationPlan) {
        return (this.migrationPlan.volume || []).map(row => ({
          ...this.volumeToPoolSelection?.find(mapping => mapping.volume === row.id && mapping.pool === row.targetpoolid),
          volume: row.id,
          pool: row.targetpoolid,
          poolName: row.targetpool,
          reason: row.reason ? this.migrationReason(row.reason) : ''
        }))
      }
      return this.migrateWithStorage ? this.volumeToPoolSelection : []
    },
    formSubmitAllowed () {
      if ((!this.sameHostStorage && this.loading) || this.volumesLoading || this.submitting || this.lookupError || !this.selectedHost.id || this.selectedHost.suitableformigration === false) return false
      if (this.useLivePlan && (this.planLoading || this.planError || !this.migrationPlan?.supported)) return false
      if (this.sameHostStorage) return this.volumeToPoolSelection.length > 0
      if (!this.migrateWithStorage) return true
      if (this.migrateMode === 3 && !this.placementConfirmed) return false
      return this.volumeToPoolSelection.length > 0 || (this.migrateMode === 2 && this.selectedHost.requiresStorageMotion === true)
    }
  },
  watch: {
    livePlanParams: 'refreshLivePlan',
    sameHostStorage (enabled) {
      this.volumeToPoolSelection = []
      this.selectedHost = enabled ? { id: this.resource.hostid, name: this.resource.hostname, suitableformigration: true } : {}
      if (enabled) this.hostRequest++
      else this.fetchHostsForMigration()
    },
    migrateWithStorage (enabled) {
      if (!enabled) this.volumeToPoolSelection = []
      if (this.explicitStoragePlacementAvailable) this.fetchHostsForMigration(true)
    },
    searchQuery (newValue, oldValue) {
      if (newValue !== oldValue) {
        this.page = 1
      }
    }
  },
  beforeUnmount () {
    this.hostRequest++
    this.volumeRequest++
    this.planRequest++
  },
  methods: {
    arrayHasItems (array) {
      return array !== null && array !== undefined && Array.isArray(array) && array.length > 0
    },
    fetchData () {
      this.fetchHostsForMigration()
      if (this.isUserVm) this.fetchVolumes()
    },
    fetchHostsForMigration (refreshSelection = false) {
      const request = ++this.hostRequest
      this.loading = true
      this.hostLookupError = ''
      const explicit = this.explicitStoragePlacementAvailable && this.migrateWithStorage
      getAPI('findHostsForMigration', {
        virtualmachineid: this.resource.id,
        keyword: this.searchQuery,
        page: this.page,
        pagesize: this.pageSize,
        ...(explicit ? { explicitstorageplacement: true } : {})
      }, { preserveOnFailure: true }).then(response => {
        if (request !== this.hostRequest) return
        const hosts = response.findhostsformigrationresponse.host || []
        this.hosts = this.protectedSourceStorage ? hosts.filter(host => !host.requiresStorageMotion) : hosts
        this.hosts.sort((a, b) => {
          return b.suitableformigration - a.suitableformigration
        })
        const suitable = this.hosts.filter(host => host.suitableformigration)
        const storageMotionRequired = suitable.every(host => host.requiresStorageMotion === true)
        const volumeAutoSelect = this.$store.getters.apis?.migrateVirtualMachineWithVolume?.params?.some(param => param.name === 'autoselect')
        if (!explicit && suitable.length && (!storageMotionRequired || (this.isUserVm && volumeAutoSelect))) {
          this.hosts.unshift({ id: -1, name: this.$t('label.auto.assign'), suitableformigration: true, requiresStorageMotion: storageMotionRequired })
        }
        if (refreshSelection === true && this.selectedHost.id) {
          const selected = this.hosts.find(host => host.id === this.selectedHost.id && host.suitableformigration)
          if (selected) {
            this.selectedHost = selected
          } else {
            this.selectedHost = {}
            this.volumeToPoolSelection = []
          }
        }
        this.totalCount = response.findhostsformigrationresponse.count
      }).catch(error => {
        if (request === this.hostRequest) this.hostLookupError = Object.values(error.response?.data || {}).find(value => value?.errortext)?.errortext || error.message || this.$t('message.vm.storage.operation.lookup.failed')
      }).finally(() => {
        if (request === this.hostRequest) this.loading = false
      })
    },
    handleChangePage (page, pageSize) {
      this.page = page
      this.pageSize = pageSize
      this.fetchHostsForMigration()
    },
    handleChangePageSize (currentPage, pageSize) {
      this.page = currentPage
      this.pageSize = pageSize
      this.fetchHostsForMigration()
    },
    handleSelectedHostChange (host) {
      if (host.id === -1) {
        this.migrateWithStorage = false
      }
      this.selectedHost = host
      this.selectedVolumeForStoragePoolSelection = {}
      this.volumeToPoolSelection = []
    },
    handleMigrateModeChange () {
      this.volumeToPoolSelection = []
    },
    handleStoragePoolChange (storagePool) {
      this.volumeToPoolSelection = []
      for (const volume of this.volumes) {
        if (storagePool && storagePool.id && storagePool.id !== -1) {
          this.volumeToPoolSelection.push({ volume: volume.id, pool: storagePool.id, poolName: storagePool.name })
        }
      }
    },
    handleVolumeToPoolChange (volumeToPool) {
      this.volumeToPoolSelection = volumeToPool
    },
    handleConversionChange (conversion) {
      this.placementConfirmed = false
      this.volumeToPoolSelection = conversion.params ? conversion.mappings : []
    },
    async fetchVolumes () {
      const request = ++this.volumeRequest
      const current = () => request === this.volumeRequest
      this.volumesLoading = true
      this.volumeLookupError = ''
      try {
        const volumes = await readAllocationList(getAPI, 'listVolumes', 'volume',
          { listall: true, virtualmachineid: this.resource.id }, current)
        if (current() && volumes) this.volumes = volumes
      } catch (error) {
        if (current()) this.volumeLookupError = this.$t('message.vm.storage.operation.lookup.failed')
      } finally {
        if (current()) this.volumesLoading = false
      }
    },
    migrationReason (reason) {
      if (!reason) return this.$t('message.live.migration.blocked')
      if (!/^(LIVE_MIGRATION|SAME_HOST)_[A-Z_]+$/.test(reason)) return reason
      const key = 'message.live.migration.reason.' + reason
      const translated = this.$t(key)
      return translated === key ? reason : translated
    },
    migrationMappingParams (mappings) {
      const params = {}
      mappings.forEach((mapping, index) => {
        params['migrateto[' + index + '].volume'] = mapping.volume
        params['migrateto[' + index + '].pool'] = mapping.pool
        if (mapping.targetOffering?.id) {
          params['migrateto[' + index + '].convertformat'] = true
          params['migrateto[' + index + '].diskofferingid'] = mapping.targetOffering.id
        }
      })
      return params
    },
    async readLivePlan (params) {
      const command = this.sameHostStorage ? 'getSameHostVmStorageMigrationPlan' : 'getLiveVmStorageMigrationPlan'
      const json = await getAPI(command, params, { preserveOnFailure: true })
      const plan = json[command.toLowerCase() + 'response']?.livemigrationplan
      if (!plan || plan.hostid !== params.hostid || plan.virtualmachineid !== params.virtualmachineid) {
        throw new Error('Unexpected migration plan')
      }
      return { ...plan, volume: [...(plan.volume || [])].sort((left, right) => left.id.localeCompare(right.id)) }
    },
    async refreshLivePlan () {
      const request = ++this.planRequest
      const params = this.livePlanParams
      this.migrationPlan = null
      this.planError = ''
      this.planLoading = Boolean(params)
      if (!params) return
      try {
        const plan = await this.readLivePlan(params)
        if (request === this.planRequest) this.migrationPlan = plan
      } catch (error) {
        if (request === this.planRequest) this.planError = this.$t('message.live.migration.lookup.failed')
      } finally {
        if (request === this.planRequest) this.planLoading = false
      }
    },
    requiresStorageMigration () {
      if (this.useLivePlan && this.migrationPlan) return this.migrationPlan.requiresstoragemotion
      if (this.selectedHost.requiresStorageMotion || (this.migrateWithStorage && this.volumeToPoolSelection.length > 0)) {
        return true
      }
      return false
    },
    handleKeyboardSubmit () {
      if (this.formSubmitAllowed) this.submitForm()
    },
    closeModal () {
      this.$emit('close-action')
    },
    async submitForm () {
      if (!this.formSubmitAllowed) return
      this.submitting = true
      if (this.useLivePlan) {
        const request = this.planRequest
        const previous = this.migrationPlan
        try {
          const plan = await this.readLivePlan(this.livePlanParams)
          if (request !== this.planRequest) return
          this.migrationPlan = plan
          if (!plan.supported || JSON.stringify(plan) !== JSON.stringify(previous)) {
            if (plan.supported) this.planError = this.$t('message.live.migration.changed')
            return
          }
        } catch (error) {
          this.planError = this.$t('message.live.migration.lookup.failed')
          return
        } finally {
          this.submitting = false
        }
        this.submitting = true
      }
      let migrateApi = 'migrateSystemVm'
      if (this.sameHostStorage) {
        migrateApi = 'migrateVmStorageOnSameHost'
      } else if (this.isUserVm) {
        migrateApi = this.requiresStorageMigration() ? 'migrateVirtualMachineWithVolume' : 'migrateVirtualMachine'
      }
      var params = this.selectedHost.id === -1
        ? { autoselect: true, virtualmachineid: this.resource.id }
        : { hostid: this.selectedHost.id, virtualmachineid: this.resource.id }
      if (this.useLivePlan && this.migrationPlan) {
        const selected = this.volumeToPoolSelection || []
        const moves = (this.migrationPlan.volume || []).filter(row => row.move).map(row => ({
          ...selected.find(mapping => mapping.volume === row.id && mapping.pool === row.targetpoolid),
          volume: row.id,
          pool: row.targetpoolid
        }))
        if (selected.some(row => row.targetOffering && !moves.some(move => move.volume === row.volume && move.targetOffering?.id === row.targetOffering.id))) {
          this.planError = this.$t('message.live.migration.changed')
          this.submitting = false
          return
        }
        Object.assign(params, this.migrationMappingParams(moves))
      } else if (this.migrateWithStorage) {
        Object.assign(params, this.migrationMappingParams(this.volumeToPoolSelection))
      }
      const resourceName = this.isUserVm ? vmDisplayName(this.resource) : this.resource.name
      const sameHostStorage = this.sameHostStorage
      postAPI(migrateApi, params, { preserveOnFailure: true }).then(response => {
        const jobId = response[migrateApi.toLowerCase() + 'response'].jobid
        this.$pollJob({
          jobId: jobId,
          title: `${this.$t('label.migrating')} ${resourceName}`,
          description: resourceName,
          action: sameHostStorage ? { suppressErrorNotification: true } : null,
          successMessage: `${this.$t('message.success.migrating')} ${resourceName}`,
          successMethod: () => {
            this.closeModal()
          },
          errorMessage: this.$t('message.migrating.failed'),
          errorMethod: () => {
            if (sameHostStorage) {
              this.$notification.info({
                message: this.$t('label.vm.storage.migration.action'),
                description: this.$t('message.vm.storage.migration.same.host.check.events')
              })
            }
            this.closeModal()
          },
          loadingMessage: `${this.$t('message.migrating.processing')} ${resourceName}`,
          catchMessage: this.$t('error.fetching.async.job.result'),
          catchMethod: () => {
            this.closeModal()
          }
        })
        this.closeModal()
      }).catch(error => {
        this.$notification.error({
          message: this.$t('message.request.failed'),
          description: (error.response?.headers?.['x-description']) || error.message,
          duration: 0
        })
      }).finally(() => {
        this.submitting = false
      })
    }
  }
}
</script>

<style scoped lang="scss">

  .form {
    width: 95vw;
    @media (min-width: 900px) {
      width: 850px;
    }
  }

  .host-item {
    padding-right: 20px;
    padding-bottom: 0;
    padding-left: 20px;

    &--selected {
      background-color: #e6f7ff;
    }

    &__row {
      display: flex;
      flex-direction: column;
      width: 100%;

      @media (min-width: 760px) {
        flex-direction: row;
      }
    }

    &__value {
      display: flex;
      flex-direction: column;
      align-items: flex-start;
      flex: 1;
      margin-bottom: 10px;

      &--small {

        @media (min-width: 760px) {
          flex: none;
          margin-right: 40px;
          margin-left: 40px;
        }
      }
    }

    &__title {
      font-weight: bold;
    }

    &__suitability-icon {
      margin-top: 5px;
    }

    &__radio {
      display: flex;
      align-items: center;
    }

  }

  .top-spaced {
    margin-top: 20px;
  }

  .migration-guidance {
    margin: 0;
    padding-inline-start: 20px;
  }

  .pagination {
    margin-top: 20px;
  }

  .table-tooltip-icon {
    color: var(--ui-text-muted);
  }
</style>
