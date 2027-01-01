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
  <a-spin :spinning="loading || allocationLookupLoading">
    <a-alert v-if="allocationLookupError" type="error" show-icon :message="$t('message.clone.allocation.lookup.failed')" style="margin-bottom: 16px">
      <template #description><a-button @click="fetchSourceVolumes">{{ $t('label.retry') }}</a-button></template>
    </a-alert>
    <a-alert v-if="hasFullRbdAllocation" type="info" show-icon :message="$t('message.clone.allocation.full.linked')" style="margin-bottom: 16px" />
    <a-alert v-if="localPlacementRequired" type="info" show-icon :message="$t('message.clone.allocation.local.placement')" style="margin-bottom: 16px" />
    <a-alert v-if="rawSourceRequiresStop" type="warning" show-icon :message="$t('message.clone.allocation.raw.stop')" style="margin-bottom: 16px" />
    <a-alert
      v-if="extraConfigDiskAttached"
      type="warning"
      show-icon
      :message="$t('message.clone.extraconfig.disk.blocked')"
      style="margin-bottom: 16px" />
    <section v-if="sourceVolumes.length" class="clone-source vm-action-form">
      <a-descriptions size="small" :column="1">
        <a-descriptions-item :label="$t('label.vm.storage.operation.source')">{{ vmDisplayName(resource) }}</a-descriptions-item>
        <a-descriptions-item :label="$t('label.clonetype')">{{ cloneMethod }}</a-descriptions-item>
      </a-descriptions>
      <vm-operation-volumes
        :volumes="sourceVolumes"
        :mappings="placementEnabled ? placement.mappings : []"
        :unresolved-target="placementEnabled ? 'label.clone.placement.unselected' : 'label.vm.storage.operation.keep'" />
    </section>
    <section v-if="batchRequest" class="clone-batch-result vm-action-form" :aria-label="$t('label.clone.batch.title')">
      <a-alert :type="batchResult?.status === 'SUCCEEDED' ? 'success' : batchBusy ? 'info' : 'warning'" show-icon :message="$t('label.clone.batch.title')" style="margin-bottom: 12px">
        <template #description>
          <div>{{ batchRequest.params.name }} · {{ $t('label.deploy.vm.number') }}: {{ batchRequest.params.count }} · {{ batchResult?.status || 'UNKNOWN' }}</div>
          <div>{{ $t('label.clone.batch.request') }}: <code>{{ batchRequest.id }}</code></div>
          <div v-if="batchResult?.jobid">Job: <code>{{ batchResult.jobid }}</code></div>
        </template>
      </a-alert>
      <a-alert v-if="batchError" type="error" show-icon :message="batchError" style="margin-bottom: 12px" />
      <a-alert v-if="batchStorageError" type="warning" show-icon :message="batchStorageError" style="margin-bottom: 12px" />
      <a-alert v-if="batchResult?.error" type="warning" show-icon :message="batchResult.error" style="margin-bottom: 12px" />
      <a-alert v-if="batchResult?.snapshotcleanuperror" type="warning" show-icon :message="batchResult.snapshotcleanuperror" style="margin-bottom: 12px" />
      <a-alert v-if="batchResult?.cleanupavailable" type="info" show-icon :message="$t('message.clone.batch.cleanup')" style="margin-bottom: 12px" />
      <a-alert v-if="retryTargets.some(t => t.retryaction === 'CREATE')" type="info" show-icon :message="$t('message.clone.batch.recapture')" style="margin-bottom: 12px" />
      <a-table :columns="batchColumns" :data-source="batchResult?.targets || []" row-key="index" :pagination="false" size="small" :scroll="{ x: 820 }">
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'target'">
            <router-link v-if="record.id && record.state !== 'REMOVED'" :to="'/vm/' + record.id" @click="closeAction">{{ record.name }}</router-link><span v-else>{{ record.name }}</span>
            <div v-if="record.id" class="batch-uuid">{{ record.id }}</div>
          </template>
          <template v-else-if="column.key === 'outcome'">
            <div>{{ record.phase === 'ACCESS_RESTRICTED' ? $t('label.clone.batch.restricted') : record.created ? $t('label.clone.batch.created') : $t('label.clone.batch.notcreated') }} · {{ record.state }}</div>
            <div>{{ cloneTargetPhaseLabel(record.phase, $t) }} · {{ $t('label.clone.batch.action.' + record.retryaction) }}</div>
            <div v-if="record.error" class="batch-error">{{ record.error }}</div>
          </template>
          <template v-else-if="column.key === 'cleanup'">
            <div>{{ record.cleanup }}</div>
            <div v-if="record.cleanuperror" class="batch-error">{{ record.cleanuperror }}</div>
            <div v-for="disk in record.volumes" :key="disk.id" class="batch-uuid">
              {{ disk.type }} · {{ disk.state }} · {{ disk.cleanup }}
              <router-link v-if="!['NOT_CREATED', 'Expunged'].includes(disk.state)" :to="'/volume/' + disk.id" @click="closeAction">{{ disk.id }}</router-link><span v-else>{{ disk.id }}</span>
            </div>
          </template>
        </template>
      </a-table>
      <p v-if="!batchBusy && !retryTargets.length && batchResult?.status !== 'SUCCEEDED'">{{ $t('message.clone.batch.inspect') }}</p>
      <mold-dialog-actions class="batch-actions">
        <a-button :loading="queryingBatch" @click="refreshBatch">{{ $t('label.refresh') }}</a-button>
        <a-button v-if="batchUnconfirmed" :loading="loading" :disabled="queryingBatch" @click="submitBatch">{{ $t('label.clone.batch.resend') }}</a-button>
        <a-button v-if="retryTargets.length" type="primary" :disabled="batchBusy || loading || queryingBatch" @click="retryBatch">{{ $t('label.clone.batch.retry') }} ({{ retryTargets.map(t => t.index).join(', ') }})</a-button>
        <a-button v-if="batchResult?.cleanupavailable" :disabled="batchBusy || loading || queryingBatch" @click="cleanupBatch">{{ $t('label.clone.batch.cleanup.retry') }}</a-button>
        <a-button :disabled="batchBusy || batchUnconfirmed || loading || queryingBatch" @click="newBatch">{{ $t('label.clone.batch.new') }}</a-button>
        <a-button @click="closeAction">{{ $t('label.close') }}</a-button>
      </mold-dialog-actions>
    </section>
    <a-form
      v-else
      class="form-layout vm-action-form"
      :class="{ 'with-placement': placementEnabled }"
      layout="vertical"
      :ref="formRef"
      :model="form"
      :rules="rules"
      v-ctrl-enter="handleSubmit"
      @finish="handleSubmit">
      <!-- <a-alert style="margin-bottom: 5px" type="info" show-icon>
        <template #message>
          <span v-html="$t('message.clone.vm')" />
        </template>
      </a-alert> -->
      <a-form-item name="name" ref="name">
        <template #label>
          <tooltip-label :title="$t('label.name')" :tooltip="apiParams.name.description"/>
        </template>
        <a-input v-model:value="form.name" v-focus="true" />
      </a-form-item>
      <a-form-item v-if="resource.pooltype == 'RBD' && !placementEnabled" ref="clonetype" name="clonetype">
        <template #label>
          <tooltip-label :title="$t('label.clonetype')" :tooltip="apiParams.clonetype.description"/>
        </template>
        <a-select v-model:value="form.clonetype" @change="typeChange">
          <a-select-option value='full'>Full</a-select-option>
          <a-select-option value='linked' :disabled="hasFullRbdAllocation">Linked</a-select-option>
        </a-select>
      </a-form-item>
      <a-form-item name="startvm" ref="startvm" >
        <template #label>
          <tooltip-label :title="$t('label.action.start.instance')" :tooltip="apiParams.startvm.description"/>
        </template>
        <a-switch v-model:checked="form.startvm" />
      </a-form-item>
      <a-form-item :label="$t('label.deploy.vm.number')" name="count" ref="vmNumber">
        <a-input-number :min=1 :max=50 :maxlength="2" v-model:value="form.count" />
      </a-form-item>
      <a-form-item v-if="placementSupported" :label="$t('label.clone.placement.title')">
        <a-switch v-model:checked="placementEnabled" :disabled="localPlacementRequired" />
      </a-form-item>
      <a-alert
        v-if="placementEnabled && resource.state === 'Running'"
        type="info"
        show-icon
        :message="$t('message.clone.running.capture')" />
      <a-alert
        v-else-if="showRunningPlacementUnavailable"
        type="info"
        show-icon
        :message="$t('message.clone.running.stop')" />
      <vm-clone-placement
        v-if="placementEnabled"
        :resource="resource"
        :volumes="sourceVolumes"
        :count="Number(form.count || 0)"
        @change="updatePlacement" />

      <mold-dialog-actions>
        <a-button :loading="loading" @click="closeAction">{{ $t('label.cancel') }}</a-button>
        <a-button :loading="loading" :disabled="cloneBlocked" ref="submit" type="primary" @click="handleSubmit">{{ $t('label.ok') }}</a-button>
      </mold-dialog-actions>
    </a-form>
  </a-spin>
</template>
<script>
import { ref, reactive, toRaw } from 'vue'
import { getAPI, postAPI } from '@/api'
import MoldDialogActions from '@/components/view/MoldDialogActions'
import { batchStorageKey, newCloneRequest, cloneAttemptParams, retryableTargets, cloneBatchBusy, retryCloneRequest, readCloneRequest } from '@/utils/cloneBatch'
import { hasExtraConfigDisk } from '@/utils/vmClone'
import { vmDisplayName } from '@/utils/vmIdentity'
import { readAllocationList } from '@/utils/volumeAllocation'
import { cloneTargetPhaseLabel } from '@/utils/vmStorageOperations'
import TooltipLabel from '@/components/widgets/TooltipLabel'
import VmOperationVolumes from './VmOperationVolumes.vue'
import VmClonePlacement from './VmClonePlacement.vue'

export default {
  name: 'CloneVM',
  components: {
    MoldDialogActions,
    TooltipLabel,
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
      loading: false,
      batchRequest: null,
      batchResult: null,
      batchError: '',
      batchStorageError: '',
      queryingBatch: false,
      batchDisposed: false,
      batchTimer: null,
      cleanupJob: null,
      sourceVolumes: [],
      placementEnabled: false,
      placement: { params: null, mappings: [] },
      allocationLookupLoading: false,
      allocationLookupError: ''
    }
  },
  computed: {
    batchBusy () { return Boolean(this.cleanupJob) || cloneBatchBusy(this.batchResult) },
    cloneMethod () {
      if (this.placementEnabled || this.batchRequest?.params.targethostid) return this.$t('label.vm.storage.operation.full')
      if (this.resource.pooltype === 'RBD') {
        return this.$t((this.batchRequest?.params.clonetype || this.form?.clonetype) === 'linked'
          ? 'label.vm.storage.operation.linked' : 'label.vm.storage.operation.full')
      }
      return this.$t('label.vm.storage.operation.clone.default')
    },
    batchUnconfirmed () { return !this.batchResult || this.batchResult.status === 'NOTFOUND' || (this.batchResult.status === 'QUEUED' && !this.batchResult.jobid) || this.batchResult.attemptid !== (this.batchRequest?.attempt?.id || this.batchRequest?.id) },
    retryTargets () { return this.batchBusy || this.batchUnconfirmed ? [] : retryableTargets(this.batchResult) },
    batchColumns () {
      return [
        { title: '#', dataIndex: 'index', key: 'index', width: 45 },
        { title: this.$t('label.name'), key: 'target', width: 210 },
        { title: this.$t('label.clone.batch.outcome'), key: 'outcome', width: 240 },
        { title: this.$t('label.clone.batch.cleanup'), key: 'cleanup', width: 320 }
      ]
    },
    extraConfigDiskAttached () {
      return hasExtraConfigDisk(this.resource)
    },
    hasFullRbdAllocation () {
      return this.resource.pooltype === 'RBD' && this.sourceVolumes.some(v =>
        v.allocation?.policyorigin === 'explicit' && v.allocation?.requestedpolicy === 'full')
    },
    localPlacementRequired () {
      return this.resource.hypervisor === 'KVM' && this.sourceVolumes.some(v =>
        (v.storagetype === 'local' || this.resource.pooltype === 'Filesystem') && v.allocation?.policyorigin === 'explicit')
    },
    rawSourceRequiresStop () {
      return this.resource.pooltype === 'SharedMountPoint' && this.resource.state !== 'Stopped' &&
        this.sourceVolumes.some(v => v.allocation?.policyorigin === 'explicit') &&
        this.sourceVolumes.some(v => v.allocation?.actualformat === 'raw')
    },
    placementSupported () {
      return (this.resource.state === 'Stopped' || this.runningPlacementSupported) && this.resource.hypervisor === 'KVM' &&
        ['Filesystem', 'SharedMountPoint', 'RBD'].includes(this.resource.pooltype) && this.$store.getters.userInfo?.roletype === 'Admin' &&
        Boolean(this.apiParams?.targethostid) && ['listHosts', 'listStoragePools', 'listDiskOfferings', 'getVolumeAllocationCapabilities']
        .every(api => api in this.$store.getters.apis)
    },
    runningPlacementSupported () {
      const disks = this.sourceVolumes.filter(disk => ['ROOT', 'DATADISK'].includes(disk.type))
      const poolId = disks[0]?.storageid
      return this.resource.state === 'Running' && this.resource.pooltype === 'SharedMountPoint' && !!poolId &&
        disks.every(disk => disk.storageid === poolId && disk.allocation?.actualformat?.toLowerCase() === 'qcow2')
    },
    showRunningPlacementUnavailable () {
      return this.resource.state === 'Running' && this.resource.hypervisor === 'KVM' &&
        ['Filesystem', 'SharedMountPoint', 'RBD'].includes(this.resource.pooltype) && this.$store.getters.userInfo?.roletype === 'Admin' &&
        this.sourceVolumes.length > 0 && !this.rawSourceRequiresStop && !this.runningPlacementSupported
    },
    cloneBlocked () {
      return this.extraConfigDiskAttached || this.allocationLookupLoading || !!this.allocationLookupError ||
        (this.localPlacementRequired && (!this.placementSupported || !this.placementEnabled)) ||
        this.rawSourceRequiresStop || (!this.placementEnabled && this.hasFullRbdAllocation && this.form.clonetype === 'linked') ||
        (this.placementEnabled && !this.placement.params)
    }
  },
  watch: {
    placementEnabled () { this.placement = { params: null, mappings: [] } },
    'form.count' () {
      if (this.form.name && this.formRef.value) {
        this.formRef.value.validateFields(['name']).catch(() => {})
      }
    }
  },
  beforeCreate () {
    this.apiParams = this.$getApiParams('cloneVirtualMachine')
  },
  created () {
    this.initForm()
    this.fetchSourceVolumes()
    this.restoreBatch()
  },
  beforeUnmount () {
    this.batchDisposed = true
    clearTimeout(this.batchTimer)
  },
  methods: {
    vmDisplayName,
    cloneTargetPhaseLabel,
    updatePlacement (selection) { this.placement = selection },
    async fetchSourceVolumes () {
      this.allocationLookupLoading = true
      this.allocationLookupError = ''
      try {
        const sourceId = this.resource.id
        const volumes = await readAllocationList(getAPI, 'listVolumes', 'volume',
          { virtualmachineid: sourceId, listall: true }, () => !this.batchDisposed && this.resource.id === sourceId)
        if (!volumes) return
        if (!volumes.length) throw new Error('No source volumes')
        this.sourceVolumes = volumes
        if (this.localPlacementRequired && this.placementSupported) this.placementEnabled = true
      } catch (error) {
        this.allocationLookupError = this.$t('message.clone.allocation.lookup.failed')
      } finally {
        this.allocationLookupLoading = false
      }
    },
    initForm () {
      this.formRef = ref()
      this.form = reactive({
        clonetype: 'full',
        startvm: false,
        count: 1
      })
      this.rules = reactive({
        name: [
          { required: true, message: this.$t('label.required') },
          { validator: this.validateCloneName }
        ],
        count: [{ required: true, type: 'integer', min: 1, max: 50, message: this.$t('message.clone.count.invalid') }]
      })
    },
    async validateCloneName (rule, value) {
      if (!value) return
      if (!/^[a-zA-Z]/.test(value) || /[^a-zA-Z0-9-]/.test(value) || value.endsWith('-')) {
        throw new Error(this.$t('message.clone.name.invalid'))
      }
      const count = this.form.count
      const suffix = Number.isInteger(count) && count > 1 ? `-${count}` : ''
      if (value.length + suffix.length > 63) {
        throw new Error(this.$t('message.clone.name.length', { max: 63 - suffix.length }))
      }
    },
    handleSubmit (e) {
      if (e) e.preventDefault()
      if (this.loading || this.cloneBlocked) return
      this.formRef.value.validate().then(() => {
        if (this.loading || this.cloneBlocked) return
        const values = toRaw(this.form)

        const params = {
          virtualmachineid: this.resource.id
        }
        for (const key in values) {
          if (values[key]) {
            params[key] = values[key]
          }
        }
        params.startvm = this.form.startvm
        if (this.resource.pooltype !== 'RBD') {
          params.clonetype = null
        }
        if (this.placementEnabled) Object.assign(params, this.placement.params)
        this.batchRequest = newCloneRequest(params)
        this.batchResult = null
        this.persistBatch()
        this.submitBatch()
      }).catch(error => {
        this.formRef.value.scrollToField(error.errorFields[0].name)
      })
    },
    storageKey () {
      return batchStorageKey(this.$store?.getters?.userInfo?.id || 'current', this.resource.id)
    },
    persistBatch () {
      try { window.localStorage.setItem(this.storageKey(), JSON.stringify(this.batchRequest)); this.batchStorageError = '' } catch (error) { this.batchStorageError = this.$t('message.clone.batch.storage') }
    },
    restoreBatch () {
      try { this.batchRequest = readCloneRequest(window.localStorage, this.storageKey(), this.resource.id) } catch (error) { this.batchStorageError = this.$t('message.clone.batch.storage') }
      if (this.batchRequest) this.refreshBatch()
    },
    async submitBatch () {
      if (!this.batchRequest || this.loading) return
      this.loading = true
      this.batchError = ''
      try {
        await getAPI('cloneVirtualMachine', cloneAttemptParams(this.batchRequest), { preserveOnFailure: true })
        await this.refreshBatch()
      } catch (error) {
        this.$notifyError(error)
        const result = await this.refreshBatch()
        if (result?.status === 'NOTFOUND' && error.response?.data?.clonevirtualmachineresponse?.errorcode) {
          this.batchRequest = null
          window.localStorage.removeItem(this.storageKey())
        } else if (!result || this.batchUnconfirmed) {
          this.batchError = this.$t('message.clone.batch.pending')
        }
      } finally { this.loading = false }
    },
    async refreshBatch () {
      if (!this.batchRequest || this.queryingBatch || this.batchDisposed) return
      clearTimeout(this.batchTimer)
      this.queryingBatch = true
      const requestId = this.batchRequest.id
      try {
        if (this.cleanupJob) {
          const job = (await getAPI('queryAsyncJobResult', { jobid: this.cleanupJob }, { preserveOnFailure: true })).queryasyncjobresultresponse
          if (job.jobstatus !== 0) this.cleanupJob = null
        }
        const json = await getAPI('queryVMCloneBatch', { requestid: requestId }, { preserveOnFailure: true })
        const result = json.queryvmclonebatchresponse?.clonebatch
        if (!result) throw new Error('Clone batch result unavailable')
        if (this.batchDisposed || this.batchRequest?.id !== requestId) return
        this.batchResult = result
        this.batchError = ''
        if (cloneBatchBusy(result) || this.cleanupJob) this.batchTimer = setTimeout(() => this.refreshBatch(), 2000)
        return result
      } catch (error) {
        if (!this.batchDisposed) this.batchError = this.$t('message.clone.batch.query.failed')
      } finally { this.queryingBatch = false }
    },
    retryBatch () {
      if (this.batchBusy || this.loading || this.queryingBatch || !this.retryTargets.length) return
      this.batchRequest = retryCloneRequest(this.batchRequest, this.batchResult)
      this.persistBatch()
      this.submitBatch()
    },
    async cleanupBatch () {
      if (this.batchBusy || this.loading || this.queryingBatch || !this.batchResult?.cleanupavailable) return
      this.loading = true
      try {
        const json = await postAPI('cleanupVMCloneBatch', { requestid: this.batchRequest.id }, { preserveOnFailure: true })
        this.cleanupJob = json.cleanupvmclonebatchresponse.jobid
      } catch (error) { this.$notifyError(error) } finally { this.loading = false }
      await this.refreshBatch()
    },
    newBatch () {
      if (this.batchBusy || this.batchUnconfirmed || this.loading || this.queryingBatch) return
      clearTimeout(this.batchTimer)
      try { window.localStorage.removeItem(this.storageKey()) } catch (error) { this.batchError = this.$t('message.clone.batch.storage'); return }
      this.batchRequest = null
      this.batchResult = null
      this.batchError = ''
      this.placementEnabled = this.localPlacementRequired && this.placementSupported
      this.initForm()
    },
    closeAction () {
      this.$emit('close-action')
    },
    typeChange (val) {
      this.form.clonetype = val
    }
  }
}
</script>

<style scoped lang="less">
  .clone-batch-result { width: 82vw; max-width: 1100px; }
  .clone-source { width: 80vw; max-width: 760px; }
  .batch-uuid { overflow-wrap: anywhere; font-size: 12px; margin-top: 4px; }
  .batch-error { color: var(--ui-error-text); overflow-wrap: anywhere; }
  .batch-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 16px; }
  .form-layout {
    width: 80vw;
    @media (min-width: 800px) {
      width: 400px;
    }
  }
  .form-layout.with-placement { width: 80vw; max-width: 760px; }
</style>
