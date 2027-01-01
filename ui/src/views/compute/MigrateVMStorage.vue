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
  <div class="form-layout vm-action-form" v-ctrl-enter="handleKeyboardSubmit">
    <a-alert type="warning">
      <template #message>
        <span v-html="$t('message.migrate.instance.to.ps')" />
      </template>
      <template v-if="conversionAvailable && migrateMode !== 3" #description>
        {{ $t('message.vm.storage.migration.format.guidance', { formatConversion: $t('label.vm.storage.conversion.mode') }) }}
      </template>
    </a-alert>
    <a-alert v-if="lookupError" type="error" show-icon :message="lookupError" class="top-spaced">
      <template #description><a-button size="small" @click="fetchVolumes">{{ $t('label.retry') }}</a-button></template>
    </a-alert>
    <a-radio-group
      v-if="migrateVmWithVolumeAllowed"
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
    <div v-if="migrateMode == 1">
      <storage-pool-select-view
        ref="storagePoolSelection"
        :resource="resource"
        :dialog-layout="isUserVm"
        @select="handleStoragePoolChange" />
    </div>
    <instance-volumes-storage-pool-select-list-view
      v-else-if="migrateMode === 2"
      :resource="resource"
      :dialog-layout="isUserVm"
      @select="handleVolumeToPoolChange" />
    <vm-clone-placement
      v-else
      conversion-only
      offline-placement
      :resource="resource"
      :volumes="volumes"
      :count="1"
      @change="handleConversionChange" />

    <vm-operation-volumes
      v-if="isUserVm"
      :volumes="volumes"
      :pool="migrateMode === 1 && selectedPool.id ? selectedPool : null"
      :mappings="migrateMode === 3 ? conversion.mappings : volumeToPoolSelection"
      :unresolved-target="migrateMode === 3 ? 'label.vm.storage.operation.keep' :
        migrateMode === 2 && volumeToPoolSelection.length ? 'label.auto.assign' : 'label.vm.storage.operation.unassigned'" />
    <a-checkbox v-if="migrateMode === 3 && conversion.params" v-model:checked="confirmedPlacement" :disabled="submitting">
      {{ $t('message.vm.storage.confirm.placement') }}
    </a-checkbox>
    <mold-dialog-actions :busy="submitting">
      <a-button @click="closeModal">{{ $t('label.cancel') }}</a-button>
      <a-button type="primary" :loading="submitting" :disabled="!formSubmitAllowed" @click="submitForm">{{ $t('label.ok') }}</a-button>
    </mold-dialog-actions>
  </div>
</template>

<script>
import { getAPI, postAPI } from '@/api'
import MoldDialogActions from '@/components/view/MoldDialogActions'
import StoragePoolSelectView from '@/components/view/StoragePoolSelectView'
import InstanceVolumesStoragePoolSelectListView from '@/components/view/InstanceVolumesStoragePoolSelectListView'
import VmOperationVolumes from './VmOperationVolumes.vue'
import VmClonePlacement from './VmClonePlacement.vue'
import { readAllocationList } from '@/utils/volumeAllocation'
import { vmDisplayName } from '@/utils/vmIdentity'

export default {
  name: 'MigrateVMStorage',
  components: {
    MoldDialogActions,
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
      migrateMode: 1,
      selectedPool: {},
      volumeToPoolSelection: [],
      confirmedPlacement: false,
      conversion: { params: null, mappings: [] },
      volumes: [],
      volumesLoading: false,
      lookupError: '',
      volumeRequest: 0,
      submitting: false
    }
  },
  beforeCreate () {
    this.migrateVmWithVolumeApiParams = this.$getApiParams('migrateVirtualMachineWithVolume')
  },
  created () {
    if (this.isUserVm) this.fetchVolumes()
  },
  beforeUnmount () {
    this.volumeRequest++
  },
  computed: {
    isUserVm () {
      return this.$route.meta.resourceType === 'UserVm'
    },
    migrateVmWithVolumeAllowed () {
      return this.$route.meta.name === 'vm' && this.migrateVmWithVolumeApiParams?.hostid?.required === false
    },
    conversionAvailable () {
      return this.isUserVm && this.resource.hypervisor === 'KVM' && this.resource.state === 'Stopped' &&
        this.$store.getters.userInfo?.roletype === 'Admin' &&
        ['listHosts', 'listStoragePools', 'listDiskOfferings', 'getVolumeAllocationCapabilities']
          .every(api => api in this.$store.getters.apis)
    },
    formSubmitAllowed () {
      if (this.submitting || this.volumesLoading || this.lookupError) return false
      if (this.migrateMode === 3) return this.conversionAvailable && !!this.conversion.params && this.confirmedPlacement
      return this.migrateMode === 2 ? this.volumeToPoolSelection.length > 0 : Boolean(this.selectedPool.id)
    }
  },
  methods: {
    async fetchVolumes () {
      const request = ++this.volumeRequest
      const current = () => request === this.volumeRequest
      this.volumesLoading = true
      this.lookupError = ''
      try {
        const volumes = await readAllocationList(getAPI, 'listVolumes', 'volume',
          { listall: true, virtualmachineid: this.resource.id }, current)
        if (current() && volumes) this.volumes = volumes
      } catch (error) {
        if (current()) this.lookupError = this.$t('message.vm.storage.operation.lookup.failed')
      } finally {
        if (current()) this.volumesLoading = false
      }
    },
    handleMigrateModeChange (value) {
      this.migrateMode = value
      this.selectedPool = {}
      this.volumeToPoolSelection = []
      this.confirmedPlacement = false
      this.conversion = { params: null, mappings: [] }
    },
    handleStoragePoolChange (storagePool) {
      this.selectedPool = storagePool
    },
    handleVolumeToPoolChange (volumeToPool) {
      this.volumeToPoolSelection = volumeToPool
    },
    handleConversionChange (conversion) {
      this.confirmedPlacement = false
      this.conversion = conversion
    },
    handleKeyboardSubmit () {
      if (this.formSubmitAllowed) {
        this.submitForm()
      }
    },
    submitForm () {
      if (!this.formSubmitAllowed) return
      if (this.isUserVm && this.migrateMode !== 1) {
        const mappings = this.migrateMode === 3 ? this.conversion.mappings : this.volumeToPoolSelection
        this.migrateVm('migrateVirtualMachineWithVolume', null, mappings)
        return
      }
      this.migrateVm(this.isUserVm ? 'migrateVirtualMachine' : 'migrateSystemVm', this.selectedPool.id, null)
    },
    migrateVm (migrateApi, storageId, volumeToPool) {
      var params = {
        virtualmachineid: this.resource.id
      }
      if (volumeToPool) {
        for (var i = 0; i < volumeToPool.length; i++) {
          const mapping = volumeToPool[i]
          params['migrateto[' + i + '].volume'] = mapping.volume
          params['migrateto[' + i + '].pool'] = mapping.pool
          if (this.migrateMode === 3 || mapping.convertsFormat) {
            params['migrateto[' + i + '].convertformat'] = true
            params['migrateto[' + i + '].diskofferingid'] = mapping.targetOffering.id
          }
        }
      } else {
        params.storageid = storageId
      }
      this.submitting = true
      const name = this.isUserVm ? vmDisplayName(this.resource) : this.resource.name
      postAPI(migrateApi, params, { preserveOnFailure: true }).then(response => {
        const jobId = response[migrateApi.toLowerCase() + 'response'].jobid
        this.$pollJob({
          title: `${this.$t('label.migrating')} ${name}`,
          description: name,
          jobId: jobId,
          successMessage: `${this.$t('message.success.migrating')} ${this.resource.name}`,
          successMethod: () => {
            this.closeModal()
          },
          errorMessage: this.$t('message.migrating.failed'),
          errorMethod: () => {
            this.closeModal()
          },
          loadingMessage: `${this.$t('message.migrating.processing')} ${this.resource.name}`,
          catchMessage: this.$t('error.fetching.async.job.result'),
          catchMethod: () => {
            this.closeModal()
          }
        })
        this.closeModal()
      }).catch(error => {
        this.$notifyError(error)
      }).finally(() => {
        this.submitting = false
      })
    },
    closeModal () {
      this.$emit('close-action')
    }
  }
}
</script>

<style scoped lang="less">
  .form-layout {
    width: 80vw;

    @media (min-width: 900px) {
      width: 850px;
    }
  }

  .top-spaced {
    margin-top: 20px;
  }

  .radio-style {
    display: block;
    margin-left: 10px;
    align-items: flex-start;
    padding-block: 8px;
    white-space: normal;
  }

</style>
