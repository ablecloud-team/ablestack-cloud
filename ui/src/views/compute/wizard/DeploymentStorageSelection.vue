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
  <div class="deployment-storage-selection">
    <div class="storage-toolbar">
      <strong>{{ title }}</strong>
      <a-button @click="fetchPools" :loading="loading"><template #icon><ReloadOutlined /></template>{{ $t('label.refresh') }}</a-button>
      <a-input-search v-model:value="keyword" :placeholder="$t('label.search')" allow-clear style="max-width: 240px" />
    </div>
    <a-radio-group class="storage-options" :value="value.id || ''" :aria-label="title" @change="selectPool">
      <a-radio value="">{{ $t('label.vm.storage.auto') }}</a-radio>
      <div v-if="filteredPools.length" class="storage-pool-list">
        <div class="storage-pool-row storage-pool-header" aria-hidden="true">
          <span>{{ $t('label.storage') }}</span>
          <span v-for="metric in capacityFields" :key="metric.key">{{ $t(metric.title) }}</span>
        </div>
        <div v-for="pool in filteredPools" :key="pool.id" class="storage-pool-row" :class="{ 'storage-pool-selected': value.id === pool.id }">
          <div class="storage-pool-name">
            <a-radio :value="pool.id" :disabled="pool.unsuitablereason === 'allocation' || (pool.requiredbytes != null && !pool.suitable)">
              {{ pool.name }}
            </a-radio>
            <div class="storage-meta">{{ pool.type }} · {{ pool.scope }}</div>
            <div v-if="pool.localhostname" class="storage-meta">{{ $t('label.offering.storage.local.owner') }} · {{ pool.localhostname }}</div>
            <div v-if="pool.scope === 'HOST' && pool.diskoffering?.allocation?.contractversion === '1'" class="storage-meta">
              {{ allocationLabel(pool.diskoffering, $t) }}
            </div>
            <div v-if="pool.unsuitablereason === 'allocation'" class="storage-meta storage-warning">{{ $t('message.volume.storage.local.capability') }}</div>
            <div v-else-if="pool.unsuitablereason === 'physical'" class="storage-meta storage-warning">{{ $t('message.vm.storage.local.root.physical') }}</div>
            <div v-else-if="pool.requiredbytes == null" class="storage-meta">{{ $t('message.vm.storage.size.pending') }}</div>
            <div v-else-if="!pool.suitable" class="storage-meta storage-warning">
              {{ $t(pool.unsuitablereason === 'iops' ? 'message.vm.storage.iops.insufficient' : 'message.vm.storage.insufficient') }}
            </div>
          </div>
          <div v-for="metric in capacityFields" :key="metric.key" class="storage-pool-capacity">
            <span class="storage-pool-label">{{ $t(metric.title) }}</span>
            <span>{{ bytes(pool[metric.key]) }}</span>
          </div>
        </div>
      </div>
      <a-empty v-else-if="!loading" :description="$t(verified ? 'message.vm.storage.empty' : 'message.vm.storage.wait')" />
    </a-radio-group>
    <a-alert v-if="error" type="error" show-icon :message="$t('message.vm.storage.fetch.failed')" />
    <a-alert v-else-if="automaticUnavailable" type="warning" show-icon :message="$t('message.vm.storage.auto.unavailable')" />
    <a-alert v-else-if="value.id && verified && !valid && !selectedSizePending" type="warning" show-icon :message="$t('message.vm.storage.reselect')" />
    <p class="storage-meta">{{ $t('message.vm.storage.remaining') }}<span v-if="updatedAt"> · {{ updatedAt }}</span></p>
  </div>
</template>

<script>
import { getAPI } from '@/api'
import { allocationLabel } from '@/utils/volumeAllocation'
import { ReloadOutlined } from '@ant-design/icons-vue'

export default {
  name: 'DeploymentStorageSelection',
  components: { ReloadOutlined },
  props: {
    title: { type: String, required: true },
    query: { type: Object, required: true },
    value: { type: Object, default: () => ({}) }
  },
  emits: ['update:value'],
  data () {
    return { pools: [], keyword: '', loading: false, verified: false, error: false, valid: true, updatedAt: '', requestSequence: 0, refreshTimer: null }
  },
  computed: {
    // Validation updates replace selection objects. Only actual query changes trigger a fetch.
    queryParams () {
      return Object.fromEntries(Object.entries(this.query).filter(([, value]) => value != null && value !== ''))
    },
    queryKey () { return JSON.stringify(this.queryParams) },
    automaticUnavailable () {
      return !this.value.id && this.verified && !this.error && !this.valid && this.pools.every(pool => pool.requiredbytes != null)
    },
    selectedSizePending () { return this.pools.some(pool => pool.id === this.value.id && pool.requiredbytes == null) },
    capacityFields () {
      return [
        { key: 'disksizetotal', title: 'label.vm.storage.total' },
        { key: 'disksizeallocated', title: 'label.vm.storage.allocated' },
        { key: 'allocationavailable', title: 'label.vm.storage.remaining' }
      ]
    },
    filteredPools () { return this.pools.filter(pool => pool.name.toLowerCase().includes(this.keyword.toLowerCase())) }
  },
  watch: {
    queryKey: {
      immediate: true,
      handler () {
        clearTimeout(this.refreshTimer)
        this.requestSequence++
        this.verified = false
        this.error = false
        this.valid = false
        this.$emit('update:value', { ...this.value, valid: false })
        this.refreshTimer = setTimeout(() => this.fetchPools(), 200)
      }
    }
  },
  beforeUnmount () { clearTimeout(this.refreshTimer); this.requestSequence++ },
  methods: {
    allocationLabel,
    bytes (value) {
      if (value == null || !Number.isFinite(Number(value))) return '—'
      const number = Number(value)
      if (number < 1024 ** 4) return (number / 1024 ** 3).toLocaleString(undefined, { maximumFractionDigits: 2 }) + ' GiB'
      return (number / 1024 ** 4).toLocaleString(undefined, { maximumFractionDigits: 2 }) + ' TiB'
    },
    selectPool (event) {
      const id = event.target.value
      this.select(id ? this.pools.find(pool => pool.id === id) : null)
    },
    select (pool) {
      this.valid = pool ? pool.suitable === true : this.verified && !this.loading && !this.error && this.pools.some(candidate => candidate.suitable === true)
      this.$emit('update:value', pool ? { id: pool.id, name: pool.name, valid: this.valid } : { valid: this.valid })
    },
    async fetchPools () {
      clearTimeout(this.refreshTimer)
      if (!this.query.zoneid || (!this.query.templateid && !this.query.snapshotid && !this.query.volumeid) || !this.query.serviceofferingid || !this.query.hypervisor || !Number.isInteger(this.query.diskcount || 1) || (this.query.diskcount != null && this.query.diskcount < 1)) { this.loading = false; return }
      const sequence = ++this.requestSequence
      this.loading = true
      this.error = false
      try {
        const result = await getAPI('listDeploymentStoragePools', { ...this.queryParams }, { preserveOnFailure: true })
        if (sequence !== this.requestSequence) return
        this.pools = result.listdeploymentstoragepoolsresponse.deploymentstoragepool || []
        this.verified = true
        this.updatedAt = new Date().toLocaleTimeString()
        if (this.value.id) {
          const selected = this.pools.find(pool => pool.id === this.value.id)
          this.valid = selected?.suitable === true
          this.$emit('update:value', { ...this.value, name: selected?.name || this.value.name, valid: this.valid })
        } else {
          this.valid = this.pools.some(pool => pool.suitable === true)
          this.$emit('update:value', { valid: this.valid })
        }
      } catch (error) {
        if (sequence !== this.requestSequence) return
        this.error = true
        this.valid = false
        this.$emit('update:value', { ...this.value, valid: false })
      } finally {
        if (sequence === this.requestSequence) this.loading = false
      }
    }
  }
}
</script>

<style lang="less" scoped>
.deployment-storage-selection { margin: 16px 0; }
.storage-toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; margin-bottom: 12px; }
.storage-toolbar strong { margin-right: auto; }
.storage-meta { font-size: 12px; color: var(--ui-text-secondary); margin-top: 4px; }
.storage-warning { color: var(--warning-color, #d48806); opacity: 1; }
.storage-options { display: block; }
.storage-pool-list { font-size: 14px; margin-top: 10px; border: 1px solid var(--ui-border); border-radius: 4px; }
.storage-pool-row {
  display: grid;
  grid-template-columns: minmax(100px, 1.25fr) repeat(3, minmax(0, 1fr));
  gap: 8px;
  align-items: start;
  padding: 8px 10px;
  border-bottom: 1px solid var(--ui-border);
}
.storage-pool-row:last-child { border-bottom: 0; }
.storage-pool-header { background: var(--ui-bg-elevated); color: var(--ui-text-primary); font-weight: 600; }
.storage-pool-header > span:not(:first-child),.storage-pool-capacity { text-align: end; }
.storage-pool-selected { background: var(--ui-bg-selected); }
.storage-pool-name { min-width: 0; overflow-wrap: anywhere; }
.storage-pool-name :deep(.ant-radio-wrapper) { align-items: baseline; margin: 0; }
.storage-pool-capacity { position: relative; font-variant-numeric: tabular-nums; color: var(--ui-text-primary); }
.storage-pool-label { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
@media (max-width: 765px) {
  .storage-toolbar strong { flex-basis: 100%; }
  .storage-toolbar :deep(.ant-input-search) { min-width: 0; flex: 1 1 140px; }
  .storage-pool-header { display: none; }
  .storage-pool-row { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .storage-pool-name { grid-column: ~"1 / -1"; }
  .storage-pool-capacity { display: grid; text-align: start; }
  .storage-pool-label { position: static; width: auto; height: auto; clip-path: none; color: var(--ui-text-secondary); font-size: 12px; }
}
.ant-alert { margin-top: 10px; }
</style>
