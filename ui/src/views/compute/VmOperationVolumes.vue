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
  <section v-if="volumes.length" class="vm-operation-volumes" :aria-label="$t('label.vm.storage.operation.review')">
    <h4>{{ $t('label.vm.storage.operation.review') }}</h4>
    <a-table :columns="columns" :data-source="orderedVolumes" row-key="id" size="small" :pagination="false" :scroll="{ x: 520 }">
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'volume'">
          <strong>{{ record.name || record.id }}</strong>
          <div class="volume-detail">{{ record.type }}<template v-if="record.deviceid != null"> · {{ $t('label.deviceid') }} {{ record.deviceid }}</template></div>
        </template>
        <template v-else-if="column.key === 'allocation'">
          {{ allocationLabel(record, $t) }}
          <div v-if="record.allocation?.actualformat && record.allocation.actualformat !== 'unknown'" class="volume-detail">
            {{ $t('label.allocation.actual.format') }} · {{ record.allocation.actualformat.toUpperCase() }}
          </div>
          <div v-if="mappingFor(record)?.targetOffering" class="volume-detail">
            {{ $t('label.vm.storage.operation.target.allocation') }} · {{ allocationLabel(mappingFor(record).targetOffering, $t) }}
            <div>{{ mappingFor(record).targetOffering.name }}</div>
          </div>
        </template>
        <template v-else-if="column.key === 'source'">{{ record.storage || record.storageid || '—' }}</template>
        <template v-else-if="column.key === 'destination'">
          {{ destination(record) }}
          <div v-if="mappings.find(mapping => mapping.volume === record.id)?.reason" class="volume-detail">
            {{ mappings.find(mapping => mapping.volume === record.id).reason }}
          </div>
        </template>
      </template>
    </a-table>
  </section>
</template>

<script>
import { allocationLabel } from '@/utils/volumeAllocation'

export default {
  name: 'VmOperationVolumes',
  props: {
    volumes: { type: Array, required: true },
    mappings: { type: Array, default: () => [] },
    pool: { type: Object, default: null },
    unresolvedTarget: { type: String, default: 'label.vm.storage.operation.keep' }
  },
  computed: {
    orderedVolumes () {
      const device = volume => Number(volume.deviceid ?? (volume.type === 'ROOT' ? 0 : Number.MAX_SAFE_INTEGER))
      return [...this.volumes].sort((left, right) => device(left) - device(right))
    },
    columns () {
      return [
        { key: 'volume', title: this.$t('label.volumeid') },
        { key: 'source', width: 128, title: this.$t('label.current.storage') },
        { key: 'destination', width: 148, title: this.$t('label.selected.storage') },
        { key: 'allocation', width: 188, title: this.$t('label.allocation.requested') }
      ]
    }
  },
  methods: {
    allocationLabel,
    mappingFor (volume) { return this.mappings.find(item => item.volume === volume.id) },
    destination (volume) {
      const mapping = this.mappings.find(item => item.volume === volume.id)
      const pool = this.pool || (mapping && { id: mapping.pool, name: mapping.poolName })
      if (!pool?.id || pool.id === -1) return this.$t(this.unresolvedTarget)
      if (pool.id === volume.storageid) return this.$t('label.vm.storage.operation.keep')
      return pool.name || pool.id
    }
  }
}
</script>

<style lang="less" scoped>
.vm-operation-volumes { margin: 16px 0; overflow-wrap: anywhere; }
.volume-detail { color: var(--ui-text-secondary); font-size: 12px; }
</style>
