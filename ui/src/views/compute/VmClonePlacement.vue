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
  <a-spin :spinning="loading">
    <a-alert type="info" show-icon :message="$t(conversionNotice)" />
    <a-alert v-if="showRbdScope" type="info" show-icon class="placement-notice" :message="$t('message.clone.placement.rbd.scope')" />
    <a-alert v-if="lookupError" type="error" show-icon :message="lookupError" class="placement-notice">
      <template #description><a-button @click="retryLookup">{{ $t('label.retry') }}</a-button></template>
    </a-alert>
    <a-form-item v-if="!fixedHostId" :label="$t(conversionOnly ? 'label.vm.storage.conversion.worker' : 'label.clone.placement.host')" class="placement-notice">
      <a-select
:value="hostId"
:options="hostOptions"
show-search
option-filter-prop="label"
        :disabled="loading"
:placeholder="$t(conversionOnly ? 'label.vm.storage.conversion.worker' : 'label.clone.placement.host')"
@change="selectHost" />
    </a-form-item>
    <a-table
      v-if="hostId"
      size="small"
      table-layout="fixed"
      row-key="id"
      :columns="columns"
      :data-source="volumes"
      :pagination="false"
      :scroll="{ x: 620 }">
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'volume'">
          <strong class="placement-volume-name">{{ record.name || record.id }}</strong>
          <div class="placement-secondary">{{ record.type }} · {{ $t('label.deviceid') }} {{ record.deviceid ?? '—' }}</div>
        </template>
        <template v-else-if="column.key === 'pool'">
          <a-select
:value="targets[record.id]?.pool?.id"
:options="poolOptions(record)"
show-search
option-filter-prop="label"
            :aria-label="$t('label.selected.storage') + ' ' + record.type"
class="placement-selector"
            :placeholder="$t('label.selected.storage')"
@change="pool => selectPool(record, pool)" />
        </template>
        <template v-else-if="column.key === 'offering'">
          <a-select
:value="targets[record.id]?.offering?.id"
:options="offeringOptions(record)"
show-search
option-filter-prop="label"
            :aria-label="$t('label.diskoffering') + ' ' + record.type"
class="placement-selector"
            :disabled="!targets[record.id]?.pool"
:placeholder="$t('label.diskoffering')"
@change="offering => selectOffering(record, offering)" />
          <div v-if="targets[record.id]?.pool && !offeringOptions(record).length" class="placement-secondary">
            {{ $t(conversionOnly ? 'message.vm.storage.migration.conversion.no.offerings' : 'message.clone.placement.no.offerings') }}
          </div>
          <div v-if="targets[record.id]?.checking" role="status" class="placement-secondary">{{ $t('message.clone.placement.checking') }}</div>
          <div v-else-if="targets[record.id]?.error" role="alert" class="placement-error">
            {{ targets[record.id].error }}
            <a-button v-if="!conversionOnly || targets[record.id].retryable" size="small" @click="selectOffering(record, targets[record.id].offering?.id)">{{ $t('label.retry') }}</a-button>
          </div>
        </template>
      </template>
    </a-table>
    <a-alert v-if="capacityExceeded" type="warning" show-icon class="placement-notice" :message="$t('message.clone.placement.capacity')" />
  </a-spin>
</template>
<script>
import { getAPI } from '@/api'
import { allocationIntent, offeringAllocationPolicies, poolAcceptsIntent, rbdFormatTarget, readAllocationList } from '@/utils/volumeAllocation'

export default {
  name: 'VmClonePlacement',
  props: {
    resource: { type: Object, required: true },
    volumes: { type: Array, required: true },
    count: { type: Number, required: true },
    offlinePlacement: { type: Boolean, default: false },
    livePlacement: { type: Boolean, default: false },
    conversionOnly: { type: Boolean, default: false },
    fixedHostId: { type: String, default: null }
  },
  emits: ['change'],
  data () {
    return { hosts: [], pools: [], sourcePools: {}, offerings: [], hostId: undefined, targets: {}, loading: false, lookupError: '', revision: 0 }
  },
  computed: {
    columns () {
      return [
        { key: 'volume', title: this.$t('label.volumeid') },
        { key: 'pool', width: 190, title: this.$t('label.selected.storage') },
        { key: 'offering', width: 220, title: this.$t('label.diskoffering') }
      ]
    },
    hostOptions () { return this.hosts.map(host => ({ value: host.id, label: host.name })) },
    conversionNotice () {
      if (!this.conversionOnly) return 'message.clone.placement.full'
      return this.fixedHostId ? 'message.vm.storage.conversion.live' : 'message.vm.storage.conversion.stopped'
    },
    showRbdScope () {
      if (this.conversionOnly) return false
      return this.pools.some(pool => pool.type === 'RBD') || Object.values(this.sourcePools).includes('RBD')
    },
    capacityExceeded () {
      return this.pools.some(pool => {
        if (!(Number(pool.disksizetotal) > 0) || pool.disksizeused == null) return false
        const needed = this.volumes.filter(volume => this.targets[volume.id]?.pool?.id === pool.id)
          .reduce((sum, volume) => sum + Number(volume.size), 0) * this.count
        return needed > Number(pool.disksizetotal) - Number(pool.disksizeused)
      })
    },
    selection () {
      const mappings = this.volumes.flatMap(volume => {
        const row = this.targets[volume.id]
        return row?.pool ? [{
          volume: volume.id,
          pool: row.pool.id,
          poolName: row.pool.name,
          targetOffering: row.offering,
          convertsFormat: this.convertsFormat(volume, row.offering)
        }] : []
      })
      const selected = this.conversionOnly ? mappings.map(mapping => mapping.volume) : this.volumes.map(volume => volume.id)
      if (!this.hostId || !selected.length || this.loading || this.lookupError || this.capacityExceeded ||
          !selected.every(volume => this.targets[volume]?.verified)) {
        return { params: null, mappings }
      }
      if (this.conversionOnly) return { params: {}, mappings }
      const params = { targethostid: this.hostId, clonetype: 'full' }
      this.volumes.forEach((volume, index) => {
        const row = this.targets[volume.id]
        const prefix = 'cloneto[' + index + '].'
        params[prefix + 'volume'] = volume.id
        params[prefix + 'pool'] = row.pool.id
        params[prefix + 'diskofferingid'] = row.offering.id
        if (this.convertsFormat(volume, row.offering)) params[prefix + 'convertformat'] = true
      })
      return { params, mappings }
    }
  },
  watch: { selection: { handler (selection) { this.$emit('change', selection) }, immediate: true } },
  async created () {
    await this.fetchChoices()
    if (this.fixedHostId && !this.lookupError) await this.selectHost(this.fixedHostId)
  },
  beforeUnmount () { this.revision++ },
  methods: {
    async fetchChoices () {
      const revision = ++this.revision
      const current = () => revision === this.revision
      this.loading = true
      this.lookupError = ''
      try {
        const scope = { zoneid: this.resource.zoneid }
        const [hosts, offerings, sourcePools] = await Promise.all([
          readAllocationList(getAPI, 'listHosts', 'host', { ...scope, type: 'Routing', state: 'Up' }, current),
          readAllocationList(getAPI, 'listDiskOfferings', 'diskoffering', { ...scope, listall: true }, current),
          (this.resource.state === 'Stopped' || this.conversionOnly)
            ? readAllocationList(getAPI, 'listStoragePools', 'storagepool', scope, current)
            : []
        ])
        if (!current()) return
        this.hosts = hosts.filter(host => host.hypervisor === 'KVM' && host.state === 'Up' && host.resourcestate === 'Enabled')
        this.offerings = offerings
        this.sourcePools = Object.fromEntries(sourcePools.map(pool => [pool.id, pool.type]))
        if (!this.hosts.length) this.lookupError = this.$t('message.clone.placement.no.hosts')
      } catch (error) {
        if (current()) this.lookupError = this.$t('message.clone.placement.lookup')
      } finally {
        if (current()) this.loading = false
      }
    },
    async selectHost (hostId) {
      const revision = ++this.revision
      const current = () => revision === this.revision
      this.hostId = hostId
      this.targets = {}
      this.pools = []
      this.lookupError = ''
      this.loading = true
      try {
        const pools = await readAllocationList(getAPI, 'listStoragePools', 'storagepool',
          { zoneid: this.resource.zoneid, hostid: hostId, status: 'Up' }, current)
        if (!current()) return
        this.pools = pools.filter(pool => !pool.managed && (pool.type === 'SharedMountPoint' ||
          (pool.type === 'Filesystem' && pool.scope === 'HOST') || pool.type === 'RBD'))
        if (!this.pools.length) this.lookupError = this.$t('message.clone.placement.no.pools')
      } catch (error) {
        if (current()) this.lookupError = this.$t('message.clone.placement.lookup')
      } finally {
        if (current()) this.loading = false
      }
    },
    async retryLookup () {
      if (this.hostId) {
        await this.selectHost(this.hostId)
        return
      }
      await this.fetchChoices()
      if (this.fixedHostId && !this.lookupError) await this.selectHost(this.fixedHostId)
    },
    sourcePoolType (volume) { return this.sourcePools[volume.storageid] || this.resource.pooltype },
    convertsFormat (volume, offering) {
      const target = allocationIntent(offering)
      return !!target && target.format !== volume.allocation?.actualformat
    },
    poolOptions (volume) {
      if (this.offlinePlacement || this.livePlacement) {
        if (!allocationIntent(volume)) return []
        return this.pools.filter(pool => pool.id !== volume.storageid)
          .map(pool => ({ value: pool.id, label: pool.name }))
      }
      const sourceType = this.sourcePoolType(volume)
      const legacyRbdThin = sourceType === 'RBD' && volume.allocation?.policyorigin === 'legacy' &&
        volume.allocation?.requestedpolicy?.toLowerCase() === 'thin'
      const sameRbdFormat = this.resource.state === 'Stopped' && volume.allocation?.actualformat === 'raw' &&
        (['off', 'full'].includes(allocationIntent(volume)?.policy) || legacyRbdThin)
      return this.pools
        .filter(pool => rbdFormatTarget(volume, sourceType, pool.type) ||
          (!this.conversionOnly && ((pool.type !== 'RBD' && sourceType !== 'RBD') || sameRbdFormat)))
        .map(pool => ({ value: pool.id, label: pool.name }))
    },
    selectPool (volume, poolId) {
      const pool = this.pools.find(choice => choice.id === poolId)
      this.targets[volume.id] = { pool }
      if (this.conversionOnly) return
      const equivalent = this.offeringOptions(volume).find(choice => choice.value === volume.diskofferingid)
      if (equivalent) this.selectOffering(volume, equivalent.value)
    },
    offeringOptions (volume) {
      const pool = this.targets[volume.id]?.pool
      if (!pool) return []
      const local = pool.type === 'Filesystem'
      const format = volume.allocation?.actualformat
      const sourceIntent = allocationIntent(volume)
      const sourceType = this.sourcePoolType(volume)
      const usesRbd = pool.type === 'RBD' || sourceType === 'RBD'
      const conversion = rbdFormatTarget(volume, sourceType, pool.type)
      return this.offerings.filter(offering => {
        const intent = allocationIntent(offering)
        if (!intent || offering.encrypt || (offering.storagetype === 'local') !== local) return false
        const size = Number(offering.disksize || 0)
        if (size && size * 1024 ** 3 !== Number(volume.size)) return false
        if (this.offlinePlacement || this.livePlacement) {
          return !offering.shareable && !offering.kvdoenable && poolAcceptsIntent(pool, offering) &&
            offeringAllocationPolicies(intent.format, local).includes(intent.policy)
        }
        if (conversion && conversion.format === intent.format && conversion.policy === intent.policy &&
            !offering.shareable && !offering.kvdoenable) return true
        return !this.conversionOnly && intent.format === format && (!sourceIntent || sourceIntent.policy === intent.policy) &&
          (!usesRbd || intent.policy === 'off' || (intent.policy === 'full' && sourceIntent?.policy === 'full')) && offeringAllocationPolicies(format, local).includes(intent.policy)
      }).map(offering => {
        const { policy, format } = allocationIntent(offering)
        return { value: offering.id, label: offering.name + ' · ' + format.toUpperCase() + ' · ' + policy }
      })
    },
    async selectOffering (volume, offeringId) {
      const pool = this.targets[volume.id].pool
      const offering = this.offerings.find(choice => choice.id === offeringId)
      if (!offering) return
      const revision = this.revision
      const hostId = this.hostId
      const { format, policy } = allocationIntent(offering)
      this.targets[volume.id] = { pool, offering, checking: true }
      const current = () => revision === this.revision && this.targets[volume.id]?.pool?.id === pool.id && this.targets[volume.id]?.offering?.id === offeringId
      try {
        const json = await getAPI('getVolumeAllocationCapabilities', {
          storageid: pool.id,
          hostid: hostId,
          allocationformat: format,
          allocationpolicy: policy,
          operation: 'copy'
        }, { preserveOnFailure: true })
        if (!current()) return
        const cap = json.getvolumeallocationcapabilitiesresponse?.volumeallocationcapability
        if (cap?.contractversion !== 1 || cap.storageid !== pool.id || cap.hostid !== hostId || cap.allocationformat !== format ||
            cap.operation !== 'copy') throw new Error('Unverified target')
        if (!cap.supported || !cap.agentpolicies?.[policy]) {
          const message = this.conversionOnly ? 'message.vm.storage.migration.conversion.target.unsupported' : 'message.allocation.capability.failed'
          this.targets[volume.id] = { pool, offering, error: this.$t(message) }
          return
        }
        this.targets[volume.id] = { pool, offering, verified: true }
      } catch (error) {
        if (current()) this.targets[volume.id] = { pool, offering, error: this.$t('message.allocation.capability.failed'), retryable: true }
      }
    }
  }
}
</script>
<style scoped lang="less">
.placement-notice { margin-top: 12px; }
.placement-selector { width: 100%; }
.placement-volume-name { overflow-wrap: anywhere; }
.placement-secondary { color: var(--ui-text-secondary); font-size: 12px; }
.placement-error { color: var(--ui-error-text); margin-top: 4px; }
</style>
