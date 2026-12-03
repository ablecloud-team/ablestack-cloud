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
  <a-card v-if="displayOperation" class="vm-storage-operation-details" size="small" :title="$t('label.vm.operation.details')">
    <template #extra>
      <a-space>
        <a-button size="small" @click="refreshAll">{{ $t('label.vm.operation.refresh') }}</a-button>
        <a-button
          v-if="showCancel"
          danger
          size="small"
          :disabled="!displayOperation.cancelable || submitting"
          @click="requestConfirmation">
          {{ $t('label.vm.operation.cancel') }}
        </a-button>
      </a-space>
    </template>
    <a-space direction="vertical" :size="8" style="width: 100%">
      <a-descriptions :column="{ xs: 1, md: 2, xl: 3 }" size="small">
        <a-descriptions-item :label="$t('label.state')">
          <a-tag :color="statusColor">{{ $t(phaseLabel(displayOperation.phase)) }}</a-tag>
        </a-descriptions-item>
        <a-descriptions-item :label="$t('label.vm.operation.id')">
          <a-typography-text copyable class="vm-storage-operation-details__id">{{ displayOperation.id }}</a-typography-text>
        </a-descriptions-item>
        <a-descriptions-item v-if="displayOperation.updated" :label="$t('label.vm.operation.updated')">
          {{ formattedUpdate }}
        </a-descriptions-item>
      </a-descriptions>
      <a-progress v-if="hasProgress" :percent="displayOperation.progress" :status="isTerminal ? 'normal' : 'active'" />
      <span v-else-if="!isTerminal" class="vm-storage-operation-details__hint">{{ $t('message.vm.operation.progress.unavailable') }}</span>
      <a-collapse v-if="batch?.targets?.length" ghost>
        <a-collapse-panel key="targets" :header="$t('label.vm.operation.targets', { complete: completedTargets, total: batch.targets.length })">
          <a-list size="small" :data-source="batch.targets">
            <template #renderItem="{ item }">
              <a-list-item>
                <a-space wrap>
                  <router-link v-if="item.id" :to="'/vm/' + item.id">{{ item.name }}</router-link>
                  <span v-else>{{ item.name }}</span>
                  <a-tag>{{ cloneTargetPhaseLabel(item.phase || item.state, $t) }}</a-tag>
                  <a-tag v-for="(disk, position) in item.volumes || []" :key="disk.id || position">
                    {{ disk.type }} · {{ disk.state || '-' }}
                  </a-tag>
                </a-space>
              </a-list-item>
            </template>
          </a-list>
        </a-collapse-panel>
      </a-collapse>
      <a-collapse v-else-if="volumes.length" ghost>
        <a-collapse-panel key="volumes" :header="$t('label.vm.operation.volumes')">
          <a-list size="small" :data-source="volumes">
            <template #renderItem="{ item }">
              <a-list-item>
                <a-space wrap>
                  <router-link :to="'/volume/' + item.id">{{ item.name }}</router-link>
                  <a-tag>{{ item.type }}</a-tag>
                  <a-tag>{{ item.state || '-' }}</a-tag>
                  <span v-if="item.storage">{{ item.storage }}</span>
                </a-space>
              </a-list-item>
            </template>
          </a-list>
        </a-collapse-panel>
      </a-collapse>
      <span v-if="showCancel && !displayOperation.cancelable && displayOperation.cancelreason" class="vm-storage-operation-details__hint">
        {{ $t('message.vm.operation.cancel.' + displayOperation.cancelreason.toLowerCase()) }}
      </span>
      <a-alert v-if="requestError" type="warning" show-icon :message="$t('message.vm.operation.request.failed')" />
    </a-space>
    <a-modal
      v-model:visible="confirming"
      :title="$t('label.vm.operation.cancel')"
      :ok-text="$t('label.vm.operation.cancel')"
      :cancel-text="$t('label.cancel')"
      :confirm-loading="submitting"
      :ok-button-props="{ danger: true, disabled: !displayOperation.cancelable }"
      @ok="cancelOperation">
      <p>{{ $t(cancelConfirmationKey) }}</p>
      <a-typography-text code>{{ confirmationId }}</a-typography-text>
    </a-modal>
  </a-card>
</template>

<script>
import { getAPI, postAPI } from '@/api'
import { eventProjectScope } from '@/utils/eventTimeline'
import { cloneTargetPhaseLabel, listVmStorageOperations, storageOperationPhaseLabel, terminalOperationPhase, VM_STORAGE_CANCEL_API, VM_STORAGE_OPERATIONS_API } from '@/utils/vmStorageOperations'

export default {
  name: 'VmStorageOperationDetails',
  props: {
    eventId: { type: String, default: '' },
    operation: { type: Object, default: null }
  },
  emits: ['updated'],
  data () {
    return {
      record: null,
      batch: null,
      volumes: [],
      resourceVersion: 0,
      resourceTimer: null,
      timer: null,
      requestVersion: 0,
      confirming: false,
      confirmationId: '',
      submitting: false,
      requestError: false
    }
  },
  computed: {
    displayOperation () { return this.operation || this.record },
    isTerminal () { return terminalOperationPhase(this.displayOperation?.phase) },
    hasProgress () { return Number.isFinite(this.displayOperation?.progress) },
    completedTargets () { return (this.batch?.targets || []).filter(target => target.phase === 'SUCCEEDED').length },
    showCancel () { return !!this.$store.getters.apis?.[VM_STORAGE_CANCEL_API] && !this.isTerminal },
    cancelConfirmationKey () {
      return this.displayOperation?.kind === 'SAME_HOST_STORAGE_MIGRATION'
        ? 'message.vm.operation.cancel.confirm.same.host'
        : 'message.vm.operation.cancel.confirm'
    },
    statusColor () {
      if (this.displayOperation?.phase === 'SUCCEEDED') return 'success'
      if (this.displayOperation?.phase === 'FAILED') return 'error'
      if (['PARTIAL', 'RECOVERING', 'CANCEL_REQUESTED'].includes(this.displayOperation?.phase)) return 'warning'
      return this.isTerminal ? 'default' : 'processing'
    },
    formattedUpdate () {
      const value = this.displayOperation.updated
      const date = new Date(value)
      return Number.isNaN(date.getTime()) ? value : date.toLocaleString(String(this.$i18n.locale || 'en-GB').replace('_', '-'))
    }
  },
  watch: {
    eventId: {
      immediate: true,
      handler () { this.restartRefresh() }
    },
    'displayOperation.id' () {
      this.confirming = false
      this.requestError = false
      this.batch = null
      this.volumes = []
      this.refreshRelatedResources()
    },
    'displayOperation.updated': {
      immediate: true,
      handler () { this.refreshRelatedResources() }
    }
  },
  mounted () {
    this.resourceTimer = setInterval(() => {
      if (!this.isTerminal && this.displayOperation) this.refreshRelatedResources()
    }, 5000)
  },
  beforeUnmount () {
    clearInterval(this.timer)
    clearInterval(this.resourceTimer)
    this.requestVersion++
    this.resourceVersion++
  },
  methods: {
    phaseLabel: storageOperationPhaseLabel,
    cloneTargetPhaseLabel,
    refreshAll () {
      this.$emit('updated')
      this.refresh()
      this.refreshRelatedResources()
    },
    restartRefresh () {
      clearInterval(this.timer)
      this.requestVersion++
      this.record = null
      if (!this.eventId || !this.$store.getters.apis?.[VM_STORAGE_OPERATIONS_API]) return
      this.refresh()
      this.timer = setInterval(() => this.refresh(), 5000)
    },
    async refresh () {
      if (!this.eventId) return
      const request = ++this.requestVersion
      try {
        const operations = await listVmStorageOperations({
          eventIds: [this.eventId], projectId: eventProjectScope(this.$route, this.$store.getters)
        })
        if (request !== this.requestVersion) return
        this.record = operations[0] || null
      } catch (error) {
        if (request === this.requestVersion && [401, 403].includes(error?.response?.status)) this.record = null
      }
    },
    async refreshRelatedResources () {
      const request = ++this.resourceVersion
      const operation = this.displayOperation
      const apis = this.$store.getters.apis
      if (!operation) return
      try {
        if (operation.batchid && apis?.queryVMCloneBatch) {
          const json = await getAPI('queryVMCloneBatch', { requestid: operation.batchid }, { preserveOnFailure: true })
          if (request === this.resourceVersion) this.batch = json.queryvmclonebatchresponse?.clonebatch || null
        } else if (operation.kind !== 'CLONE' && (operation.volumeid || operation.virtualmachineid) && apis?.listVolumes) {
          const filter = operation.volumeid ? { id: operation.volumeid } : { virtualmachineid: operation.virtualmachineid }
          const json = await getAPI('listVolumes', { ...filter, listall: true }, { preserveOnFailure: true })
          if (request === this.resourceVersion) this.volumes = json.listvolumesresponse?.volume || []
        }
      } catch (error) {
        if (request === this.resourceVersion && [401, 403].includes(error?.response?.status)) {
          this.batch = null
          this.volumes = []
        }
      }
    },
    requestConfirmation () {
      this.confirmationId = this.displayOperation.id
      this.requestError = false
      this.confirming = true
    },
    async cancelOperation () {
      if (this.submitting || !this.displayOperation?.cancelable || this.displayOperation.id !== this.confirmationId) return
      this.submitting = true
      this.requestError = false
      try {
        await postAPI(VM_STORAGE_CANCEL_API, { id: this.confirmationId, attemptid: this.confirmationId }, { preserveOnFailure: true })
        this.confirming = false
      } catch (error) {
        this.requestError = true
        this.confirming = false
      } finally {
        this.submitting = false
        this.$emit('updated')
        this.refresh()
      }
    }
  }
}
</script>

<style scoped>
.vm-storage-operation-details {
  margin-block: 8px;
}
.vm-storage-operation-details__id {
  overflow-wrap: anywhere;
}
.vm-storage-operation-details__hint {
  color: var(--ui-text-secondary);
}
</style>
