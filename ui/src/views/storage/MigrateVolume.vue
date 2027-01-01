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
  <div class="volume-operation-form" v-ctrl-enter="submitForm">
    <div class="volume-operation-target"><hdd-outlined aria-hidden="true" /><span>{{ resource.name }}</span><span class="operation-secondary">{{ resource.type }}</span></div>
    <a-form layout="vertical">
      <a-form-item html-for="volume-migration-pool">
        <template #label><span class="operation-label"><span>{{ $t('label.volume.operation.target.pool') }}</span><span class="operation-secondary">{{ $t('label.current') }} {{ resource.storage || '—' }}</span></span></template>
        <a-select
          id="volume-migration-pool"
          :value="selectedStoragePool?.id"
          :loading="poolLoading"
          :disabled="disabled || (explicit && !hasPlanApi) || !!poolError"
          show-search
          option-filter-prop="label"
          :placeholder="$t('label.select')"
          aria-describedby="volume-migration-pool-help"
          @change="selectStoragePool">
          <a-select-option v-for="pool in storagePools" :key="pool.id" :value="pool.id" :label="pool.name" :disabled="!poolAvailable(pool)">{{ pool.name }}<template v-if="!poolAvailable(pool)"> · {{ pool.state }}</template></a-select-option>
        </a-select>
        <a-alert
          v-if="explicit && !hasPlanApi"
          id="volume-migration-pool-help"
          class="operation-help"
          type="warning"
          show-icon
          :message="$t(resource.virtualmachineid ? 'message.volume.operation.move.explicit' : 'message.volume.operation.move.explicit.detached')">
          <template v-if="resource.virtualmachineid && ['Running', 'Stopped'].includes(resource.vmstate)" #description>
            {{ $t(resource.vmstate === 'Running' ? 'message.volume.migration.other.host' : 'message.volume.migration.vm.storage') }}
          </template>
        </a-alert>
        <p v-else id="volume-migration-pool-help" class="operation-help" :class="{ 'operation-error': poolError }" aria-live="polite">
          <template v-if="poolError">{{ poolError }}</template>
          <template v-else-if="!poolLoading && !storagePools.length">{{ $t(explicit ? 'message.volume.migration.no.pools' : 'message.volume.operation.no.pools') }}</template>
          <template v-else-if="selectedStoragePool && !explicit">{{ $t(selectedStoragePool.suitableformigration ? 'label.volume.operation.suitable' : 'label.volume.operation.unsuitable') }} · {{ selectedStoragePool.state }} · {{ $t('label.disksizefree') }} {{ freeSize }}</template>
        </p>
        <a-button v-if="poolError && poolRetryable" class="operation-retry" :loading="poolLoading" :disabled="disabled" @click="fetchStoragePools">{{ $t('label.retry') }}</a-button>
        <details v-if="selectedStoragePool && !poolError && !explicit" class="pool-details">
          <summary>{{ $t('label.volume.operation.pool.details') }}</summary>
          <dl><dt>{{ $t('label.clusterid') }} / {{ $t('label.podid') }}</dt><dd>{{ selectedStoragePool.clustername || '—' }} / {{ selectedStoragePool.podname || '—' }}</dd><dt>{{ $t('label.disksizetotal') }} / {{ $t('label.disksizeused') }}</dt><dd>{{ bytes(selectedStoragePool.disksizetotal) }} / {{ bytes(selectedStoragePool.disksizeused) }}</dd><dt>{{ $t('label.size') }}</dt><dd>{{ bytes(resource.size) }}</dd></dl>
        </details>
        <p class="operation-help">{{ resource.virtualmachineid ? $t('label.virtualmachine') + ': ' + (resource.vmdisplayname || resource.vmname || resource.virtualmachineid) + ' · ' + $t(resource.vmstate) : $t('message.volume.operation.detached') }}</p>
      </a-form-item>
      <a-alert
        v-if="explicit && selectedStoragePool && (plan?.reason || planError)"
        class="operation-help"
        type="warning"
        show-icon
        :message="planError || localizedPlanReason(plan.reason)"
        :description="planError ? null : planAction(plan.reason)" />
      <a-button v-if="planError && planRetryable" class="operation-retry" :disabled="disabled" @click="fetchPlan">{{ $t('label.retry') }}</a-button>
      <a-spin v-if="planLoading" size="small" :tip="$t('message.volume.migration.checking')" />
      <a-descriptions v-if="explicit && plan?.supported" :column="{ xs: 1, sm: 2 }" size="small" class="operation-help">
        <a-descriptions-item :label="$t('label.current')">{{ allocationLabel(resource, $t) }}</a-descriptions-item>
        <a-descriptions-item :label="$t('label.volume.migration.target.allocation')">{{ plan.targetformat.toUpperCase() }} · {{ $t('label.allocation.policy.' + plan.allocationpolicy) }}</a-descriptions-item>
        <a-descriptions-item :label="$t('label.disk.offering')">{{ plan.offeringname }}</a-descriptions-item>
      </a-descriptions>
      <a-checkbox v-if="explicit && plan?.supported && plan.convertformat" v-model:checked="confirmConversion" :disabled="disabled">
        {{ $t('message.volume.migration.confirm.conversion') }}
      </a-checkbox>
      <details v-if="(resource.virtualmachineid || explicit) && selectedStoragePool && !poolError" class="operation-options">
        <summary>{{ $t('label.volume.resize.more.options') }} · {{ $t(replaceDiskOffering ? 'label.volume.operation.replace.offering' : 'label.volume.operation.keep.offering') }}</summary>
        <a-checkbox v-model:checked="replaceDiskOffering" :disabled="disabled || (explicit && planLoading)">{{ $t('label.usenewdiskoffering') }}</a-checkbox>
        <a-form-item v-if="replaceDiskOffering" class="replacement-offering" html-for="volume-migration-offering">
          <template #label><span class="operation-label"><span>{{ $t('label.newdiskoffering') }}</span><span class="operation-secondary">{{ $t('label.current') }} {{ resource.diskofferingname || '—' }}</span></span></template>
          <a-select
            id="volume-migration-offering"
            v-model:value="selectedDiskOffering"
            :loading="diskOfferingLoading"
            :disabled="disabled || !!offeringError"
            show-search
            option-filter-prop="label"
            aria-describedby="volume-migration-offering-help"
            @change="changeOffering">
            <a-select-option v-for="offering in diskOfferings" :value="offering.id" :key="offering.id" :label="offering.displaytext || offering.name" :disabled="!!offeringReason(offering)">{{ offering.displaytext || offering.name }}</a-select-option>
          </a-select>
          <p id="volume-migration-offering-help" class="operation-help" :class="{ 'operation-error': offeringError }">{{ offeringError || $t(!diskOfferingLoading && !diskOfferings.length ? 'message.volume.operation.no.offerings' : 'message.volume.operation.pool.offerings') }}</p>
          <a-button v-if="offeringError && offeringRetryable" class="operation-retry" :disabled="disabled" :loading="diskOfferingLoading" @click="fetchDiskOfferings">{{ $t('label.retry') }}</a-button>
        </a-form-item>
      </details>
      <p v-if="errorText" class="operation-error operation-help" role="alert">{{ errorText }}</p>
      <MoldDialogActions class="operation-footer" :busy="isSubmitted">
        <span class="operation-summary operation-secondary" aria-live="polite">{{ resource.storage || '—' }} → {{ selectedStoragePool?.name || '—' }}<template v-if="replaceDiskOffering"> · {{ selectedOffering?.displaytext || selectedOffering?.name || $t('label.volume.operation.replace.offering') }}</template></span>
        <a-button :disabled="isSubmitted" @click="closeModal">{{ $t('label.cancel') }}</a-button>
        <a-button v-if="jobId" :loading="isSubmitted" type="primary" @click="resumeJob">{{ $t('message.volume.edit.check.result') }}</a-button>
        <a-button v-else type="primary" :loading="isSubmitted" :disabled="!canSubmit" @click="submitForm">{{ $t('label.volume.operation.move') }}</a-button>
      </MoldDialogActions>
    </a-form>
  </div>
</template>

<script>
import MoldDialogActions from '@/components/view/MoldDialogActions'
import { postAPI } from '@/api'
import { getAPI } from '@/utils/storageApi'
import { allocationIntent, allocationLabel, allocationOfferingReason, migrationPolicyLimit, readAllocationList } from '@/utils/volumeAllocation'

export default {
  components: { MoldDialogActions },
  name: 'MigrateVolume',
  props: { resource: { type: Object, required: true } },
  emits: ['close-action', 'refresh-data'],
  data () {
    return { storagePools: [], selectedStoragePool: null, poolLoading: false, poolError: '', poolRetryable: false, plan: null, planLoading: false, planError: '', planRetryable: false, planRequest: 0, confirmConversion: false, diskOfferings: [], diskOfferingLoading: false, offeringError: '', offeringRetryable: false, replaceDiskOffering: false, selectedDiskOffering: null, isSubmitted: false, errorText: '', jobId: null, submissionUnknown: false, active: true, offeringRequest: 0 }
  },
  computed: {
    explicit () { return !!allocationIntent(this.resource) },
    hasPlanApi () { return !!this.$store.getters.apis?.getVolumeMigrationPlan },
    disabled () { return this.isSubmitted || !!this.jobId || this.submissionUnknown || !this.current() },
    selectedOffering () { return this.diskOfferings.find(o => o.id === this.selectedDiskOffering) },
    canSubmit () {
      if (this.disabled || this.poolLoading || this.poolError || !this.poolAvailable(this.selectedStoragePool)) return false
      if (this.replaceDiskOffering && (this.diskOfferingLoading || this.offeringError || this.offeringReason(this.selectedOffering))) return false
      return !this.explicit || (this.plan?.supported && !this.planLoading && !this.planError &&
        (!this.plan.convertformat || this.confirmConversion))
    },
    freeSize () {
      const pool = this.selectedStoragePool
      return pool?.disksizetotal != null && pool?.disksizeused != null ? this.bytes(Math.max(0, Number(pool.disksizetotal) - Number(pool.disksizeused))) : '—'
    }
  },
  watch: {
    replaceDiskOffering (enabled) {
      if (enabled) this.fetchDiskOfferings()
      else {
        this.offeringRequest++
        this.fetchPlan()
      }
    }
  },
  created () { this.originalScope = this.scope(); if (!this.explicit || this.hasPlanApi) this.fetchStoragePools() },
  beforeUnmount () { this.active = false; this.offeringRequest++; this.planRequest++ },
  methods: {
    scope () { const s = this.$store?.getters || {}; return JSON.stringify([this.resource.id, s.userInfo?.id, s.userInfo?.roletype, s.project?.id, this.$route?.path]) },
    current () { return this.active && this.originalScope === this.scope() },
    bytes (value) { return value == null ? '—' : this.$bytesToHumanReadableSize(value) },
    failureText (error) { return Object.values(error?.response?.data || {}).find(v => v?.errortext)?.errortext || error?.errortext || error?.message || this.$t('message.request.failed') },
    allocationLabel,
    poolAvailable (pool) { return !!pool && (this.explicit || pool.state === 'Up') },
    offeringReason (offering) {
      if (!this.explicit) return allocationOfferingReason(this.resource, offering)
      return !offering || !allocationIntent(offering) ? 'message.allocation.select' : ''
    },
    retryable (error) { return !error?.response || error.response.status >= 500 || error.response.status === 429 },
    localizedPlanReason (reason) {
      if (migrationPolicyLimit(reason, this.resource)) return this.$t('message.volume.migration.policy.limit', { policy: allocationIntent(this.resource).policy })
      const key = {
        SAME_HOST_TARGET_OFFERING_UNAVAILABLE: 'offering',
        VOLUME_MIGRATION_TARGET_OFFERING_UNAVAILABLE: 'offering',
        SAME_HOST_TARGET_CAPACITY: 'capacity',
        RBD_CONVERSION_TARGET_CAPACITY: 'capacity',
        SAME_HOST_AGENT_UNSUPPORTED: 'agent',
        VOLUME_MIGRATION_LIVE_CONVERSION_UNAVAILABLE: 'live',
        SAME_HOST_DISK_OR_POOL_UNSUPPORTED: 'placement',
        VOLUME_MIGRATION_TARGET_UNAVAILABLE: 'target',
        VOLUME_MIGRATION_SOURCE_UNSUPPORTED: 'source',
        VOLUME_MIGRATION_SOURCE_CHANGED: 'changed',
        SAME_HOST_VM_STORAGE_UNSUPPORTED: 'source'
      }[reason?.split(':')[0]]
      return this.$t('message.volume.migration.reason.' + (key || 'unsupported'))
    },
    planAction (reason) {
      if (migrationPolicyLimit(reason, this.resource)) return this.$t('message.volume.migration.policy.keep')
      if (reason?.includes('OFFERING')) return this.$t('message.volume.migration.choose.offering')
      if (reason?.includes('CAPACITY') || reason === 'VOLUME_MIGRATION_TARGET_UNAVAILABLE') return this.$t('message.volume.migration.choose.pool')
      if (reason === 'VOLUME_MIGRATION_SOURCE_CHANGED') return this.$t('message.volume.migration.open.again')
      if (['VOLUME_MIGRATION_SOURCE_UNSUPPORTED', 'SAME_HOST_VM_STORAGE_UNSUPPORTED'].includes(reason)) return this.$t('message.volume.migration.check.source')
      if (this.resource.vmstate === 'Running') return this.$t('message.volume.migration.running.alternatives')
      return this.$t(this.resource.virtualmachineid ? 'message.volume.migration.vm.storage' : 'message.volume.migration.choose.pool')
    },
    async fetchPlan () {
      const request = ++this.planRequest
      this.plan = null
      this.planError = ''
      this.planLoading = false
      this.confirmConversion = false
      if (!this.explicit || !this.selectedStoragePool || (this.replaceDiskOffering && !this.selectedDiskOffering)) return
      this.planLoading = true
      try {
        const params = { volumeid: this.resource.id, storageid: this.selectedStoragePool.id }
        if (this.replaceDiskOffering) params.newdiskofferingid = this.selectedDiskOffering
        const result = (await getAPI('getVolumeMigrationPlan', params, { preserveOnFailure: true }))?.getvolumemigrationplanresponse?.volumemigrationplan
        if (!this.current() || request !== this.planRequest) return
        if (!result) throw new Error(this.$t('message.volume.migration.checking'))
        this.plan = result.sourcepoolid !== this.resource.storageid ? { reason: 'VOLUME_MIGRATION_SOURCE_CHANGED' } : result
      } catch (error) {
        if (this.current() && request === this.planRequest) {
          this.planError = this.failureText(error)
          this.planRetryable = this.retryable(error)
        }
      } finally {
        if (request === this.planRequest) this.planLoading = false
      }
    },
    async fetchStoragePools () {
      if (this.poolLoading || this.disabled) return
      this.poolLoading = true
      this.poolError = ''
      try {
        if (this.explicit) {
          const result = (await getAPI('getVolumeMigrationPlan', { volumeid: this.resource.id }, { preserveOnFailure: true }))?.getvolumemigrationplanresponse?.volumemigrationplan
          if (!this.current()) return
          if (!result) throw new Error(this.$t('message.volume.migration.checking'))
          this.storagePools = result.storagepool || []
          return
        }
        const rows = await readAllocationList(getAPI, 'findStoragePoolsForMigration', 'storagepool', { id: this.resource.id }, () => this.current())
        if (!rows || !this.current()) return
        this.storagePools = rows.filter(p => p.id !== this.resource.storageid)
        this.selectedStoragePool = this.storagePools.find(p => p.id === this.selectedStoragePool?.id && p.state === 'Up') || this.storagePools.find(p => p.state === 'Up' && p.suitableformigration) || this.storagePools.find(p => p.state === 'Up') || null
        if (this.replaceDiskOffering) await this.fetchDiskOfferings()
      } catch (error) {
        if (this.active) {
          this.poolError = this.failureText(error)
          this.poolRetryable = this.retryable(error)
        }
      } finally { this.poolLoading = false }
    },
    selectStoragePool (id) {
      this.selectedStoragePool = this.storagePools.find(p => p.id === id && this.poolAvailable(p)) || null
      if (this.replaceDiskOffering) {
        this.selectedDiskOffering = null
        this.fetchDiskOfferings()
      }
      this.fetchPlan()
    },
    changeOffering () { this.fetchPlan() },
    async fetchDiskOfferings () {
      const request = ++this.offeringRequest
      if ((!this.resource.virtualmachineid && !this.explicit) || !this.replaceDiskOffering || !this.selectedStoragePool || this.disabled) return
      const poolId = this.selectedStoragePool.id
      this.diskOfferingLoading = true
      this.offeringError = ''
      try {
        const rows = await readAllocationList(getAPI, 'listDiskOfferings', 'diskoffering', { storageid: poolId, listall: true }, () => this.current() && request === this.offeringRequest)
        if (!rows || !this.current() || request !== this.offeringRequest) return
        this.diskOfferings = rows.filter(o => !!o.kvdoenable === !!this.resource.kvdoenable)
        this.selectedDiskOffering = this.diskOfferings.find(o => o.id === this.selectedDiskOffering && !this.offeringReason(o))?.id || this.diskOfferings.find(o => !this.offeringReason(o))?.id || null
        await this.fetchPlan()
      } catch (error) {
        if (this.active && request === this.offeringRequest) {
          this.offeringError = this.failureText(error)
          this.offeringRetryable = this.retryable(error)
        }
      } finally { if (request === this.offeringRequest) this.diskOfferingLoading = false }
    },
    async submitForm () {
      if (!this.canSubmit) return
      this.isSubmitted = true
      this.errorText = ''
      try {
        if (!this.current()) throw new Error(this.$t('message.volume.resize.context'))
        const params = { livemigrate: this.resource.vmstate === 'Running', storageid: this.selectedStoragePool.id, volumeid: this.resource.id }
        if (this.explicit) {
          params.sourcepoolid = this.plan.sourcepoolid
          params.newdiskofferingid = this.plan.offeringid
          if (this.plan.convertformat) params.convertformat = true
        } else if (this.replaceDiskOffering) {
          params.newdiskofferingid = this.selectedDiskOffering
        }
        this.submissionUnknown = true
        const result = (await postAPI('migrateVolume', params, { preserveOnFailure: true }))?.migratevolumeresponse
        if (!result?.jobid) throw new Error(this.$t('message.volume.operation.unknown'))
        this.submissionUnknown = false
        this.jobId = result.jobid
        if (this.explicit) this.closeModal()
        await this.poll(false)
      } catch (error) {
        if (error?.response?.status >= 400 && error?.response?.data) this.submissionUnknown = false
        if (this.active) this.errorText = this.submissionUnknown ? this.$t('message.volume.operation.unknown') : this.failureText(error)
      } finally { this.isSubmitted = false }
    },
    async poll (retry) {
      const result = await this.$pollJob({ jobId: this.jobId, batchKey: this.jobId, resourceId: this.resource.id, retry, title: this.$t('label.migrate.volume'), description: this.resource.name, successMessage: this.$t('message.success.migrate.volume'), errorMessage: this.$t('message.migrate.volume.failed') })
      if (!this.current()) return
      if (result.jobstatus === 1) { this.jobId = null; this.$emit('refresh-data'); this.closeModal() } else if (result.jobstatus === 2) { this.jobId = null; this.errorText = this.failureText(result.jobresult) } else this.errorText = this.$t('message.volume.operation.unknown')
    },
    async resumeJob () {
      if (this.isSubmitted || !this.jobId || !this.current()) return
      this.isSubmitted = true
      try { await this.poll(true) } catch (error) { if (this.active) this.errorText = this.failureText(error) } finally { this.isSubmitted = false }
    },
    closeModal () { this.$emit('close-action') }
  }
}
</script>

<style lang="scss" scoped>
@import '@/style/volume-operation-dialog';
.pool-details { margin-top: 10px; }
.pool-details dl { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 8px 12px; margin: 10px 0; font-size: 12px; }
.pool-details dt { opacity: .8; }
.pool-details dd { margin: 0; overflow-wrap: anywhere; }
.replacement-offering { margin-top: 20px; }
@media (max-width: 480px) { .pool-details dl { grid-template-columns: minmax(0, 1fr); gap: 3px; } .pool-details dd { margin-bottom: 8px; } }
</style>
