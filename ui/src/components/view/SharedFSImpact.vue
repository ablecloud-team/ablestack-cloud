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
  <section class="sharedfs-impact">
    <a-alert type="warning" show-icon :message="$t('sharedfs.impact.pause')" :description="$t('sharedfs.impact.recovery')" />
    <div v-for="item in items" :key="item.id">
      <strong>{{ item.name || item.id }}</strong>
      <a-button type="link" size="small" :loading="item.pending" @click="refresh(item)">{{ $t('label.refresh') }}</a-button>
      <div>{{ $t('sharedfs.impact.checked') }} {{ item.checked ? new Date(item.checked).toLocaleString() : '—' }}</div>
      <a-alert v-if="item.operation" type="warning" show-icon :message="$t('sharedfs.impact.active', { protocol: item.operation.protocol || 'SharedFS' })" />
      <a-alert v-else-if="!item.pending && !item.reviewed" type="info" show-icon :message="$t('sharedfs.impact.review')" />
      <a-descriptions bordered size="small" :column="1">
        <a-descriptions-item v-for="row in item.rows" :key="row.type" :label="row.title">
          <strong>{{ count(item, row) }}</strong> · {{ $t('sharedfs.impact.' + row.type) }}
          <div>DATA · {{ row.volumes || $t('sharedfs.impact.unknown') }}</div>
        </a-descriptions-item>
      </a-descriptions>
    </div>
  </section>
</template>
<script>
import { getAPI } from '@/api'

const services = [
  ['NFS', 'NFS', 'listStorageNfsExports'],
  ['SMB', 'SMB', 'listStorageSmbShares'],
  ['ISCSI', 'iSCSI', 'listStorageIscsiTargets'],
  ['NVME_OF', 'NVMe-oF', 'listStorageNvmeOfNamespaces']
]
async function list (api, params) {
  const result = await getAPI(api, params, { timeout: 30000, preserveOnFailure: true })
  const body = result[api.toLowerCase() + 'response']
  if (!body || body.errorcode) throw new Error(api)
  return Object.values(body).find(Array.isArray) || []
}
export default {
  name: 'SharedFSImpact',
  props: { targets: { type: Array, required: true } },
  data () {
    return {
      now: Date.now(),
      items: this.targets.map(target => ({
        id: target.id,
        name: target.name,
        target,
        pending: false,
        operation: null,
        reviewed: false,
        checked: null,
        rows: services.map(([type, title, api]) => ({ type, title, api, sessions: null, partial: false, volumes: '' }))
      }))
    }
  },
  async mounted () {
    this.timer = setInterval(() => { this.now = Date.now() }, 5000)
    for (const item of this.items) {
      if (!this.timer) return
      await this.refresh(item)
    }
  },
  beforeUnmount () {
    clearInterval(this.timer)
    this.timer = null
  },
  methods: {
    count (item, row) {
      if (item.pending) return this.$t('sharedfs.impact.loading')
      if (item.checked && this.now - item.checked > 60000) return this.$t('sharedfs.impact.stale')
      if (row.sessions === null) return this.$t('sharedfs.impact.unknown')
      return this.$t(row.partial ? 'sharedfs.impact.partial' : 'sharedfs.impact.sessions', { count: row.sessions })
    },
    async refresh (item) {
      if (item.pending) return
      item.pending = true
      item.checked = null
      item.operation = null
      item.reviewed = false
      item.rows.forEach(row => { row.sessions = null; row.volumes = '' })
      try {
        let target = item.target
        if (!target.virtualmachineid) {
          target = (await list('listSharedFileSystems', { id: item.id })).find(x => x.id === item.id)
        }
        if (!target?.virtualmachineid) return
        const instances = await list('listStorageServiceInstances', { zoneid: target.zoneid, listall: true })
        const instance = instances.find(x => x.virtualmachineid === target.virtualmachineid)
        if (!instance) return
        const params = { instanceid: instance.id }
        const start = Date.now()
        const [history, runtime, ...links] = await Promise.allSettled([
          list('listStorageServiceConfigurationOperations', { ...params, page: 1, pagesize: 200 }),
          list('listStorageServiceSessions', params),
          ...item.rows.map(row => list(row.api, params))
        ])
        item.rows.forEach((row, i) => {
          const ids = links[i].value?.map(x => x.volumename || x.volumeid || x.name).filter(Boolean)
          if (ids?.length) row.volumes = [...new Set(ids)].join(', ')
        })
        const changes = history.value || []
        item.operation = changes.find(op => ['PENDING', 'RUNNING', 'RECOVERY_REQUIRED', 'UNCONFIRMED'].includes(op.state))
        item.reviewed = history.status === 'fulfilled' && changes.length < 200 &&
          changes.every(op => ['COMMITTED', 'ROLLED_BACK', 'SUBMISSION_REJECTED'].includes(op.state))
        const entry = runtime.value?.[0]
        const raw = entry?.resultjson || entry
        const data = typeof raw === 'string' ? JSON.parse(raw.replace(/\\=/g, '=')) : raw
        if (entry?.success === false || data?.success === false || !Array.isArray(data?.sessions)) return
        const partial = data.status !== 'ok' || data.warnings?.length > 0
        item.checked = start
        item.rows.forEach(row => {
          const observed = data.sessions.filter(s => (s.protocol || s.service || '').toUpperCase() === row.type)
          row.partial = partial || observed.some(s => s.mappingWarning || s.mappingStatus === 'UNMAPPED')
          row.sessions = row.partial && !observed.length ? null : observed.length
        })
      } catch {
        // A failed observation must never imply zero sessions.
      } finally {
        item.pending = false
      }
    }
  }
}
</script>
<style scoped>
.sharedfs-impact { margin-bottom: 16px; overflow-wrap: anywhere; }
.sharedfs-impact > div { margin-bottom: 8px; }
.sharedfs-impact :deep(.ant-descriptions-item-label) { width: 88px; }
</style>
