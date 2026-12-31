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
  <div class="setup-status">
    <a-tag :color="managed ? 'blue' : 'default'">{{ $t('sharedfs.csi.' + scope) }}</a-tag>
    <template v-if="expanded">
      <a-alert
        v-if="resource.state === 'Error' && resource.creationstage"
        type="warning"
        show-icon
        :message="[resource.creationstage, resource.creationerrorcode, resource.vmstate].filter(Boolean).join(' · ')"
        :description="resource.creationstage === 'OBSERVATION_PENDING' ? $t('sharedfs.csi.review') : undefined" />
      <div v-if="evidence?.observed">{{ $t('sharedfs.csi.observed') }} {{ new Date(evidence.observed).toLocaleString() }}</div>
      <a-alert v-if="managed" type="warning" show-icon :message="$t('sharedfs.csi.warn')" />
      <a-alert v-if="evidence?.partial" type="info" show-icon :message="$t('sharedfs.csi.partial')" />
      <a-descriptions v-if="evidence?.mappings?.length" size="small" bordered :column="1">
        <a-descriptions-item v-for="mapping in evidence.mappings" :key="mapping.endpoint" :label="mapping.protocol">
          <div>PVC UID · {{ formatUid(mapping.pvc) }}</div>
          <div>DATA · {{ mapping.data }}</div>
          <div>{{ $t('sharedfs.csi.endpoint') }} · {{ mapping.endpoint }}</div>
        </a-descriptions-item>
      </a-descriptions>
      <div v-else-if="evidence?.pvc">PVC UID · {{ formatUid(evidence.pvc) }}</div>
      <small>{{ $t('sharedfs.csi.io') }}</small>
    </template>
    <div v-if="!deletion">{{ $t('sharedfs.csi.setup') }} · {{ $t('label.sharedfs.setup.' + stage) }}</div>
    <div v-if="progress">{{ progress }}</div>
    <small v-if="info?.at">{{ new Date(info.at).toLocaleString() }}</small>
    <div v-if="info?.last && stage !== 'verified'">{{ $t('label.sharedfs.setup.last') }} {{ new Date(info.last).toLocaleString() }}</div>
    <div v-if="!expanded">{{ $t('label.sharedfs.setup.client') }}</div>
  </div>
</template>
<script>
export default {
  props: { expanded: Boolean, deletion: Boolean, resource: { type: Object, required: true } },
  data () { return { info: null, expiry: null, now: Date.now() } },
  computed: {
    evidence () {
      try {
        const value = JSON.parse(this.resource.csievidence || 'null')
        return Array.isArray(value?.mappings) && Number.isFinite(value.observed) ? value : null
      } catch { return null }
    },
    scope () {
      const value = this.evidence?.scope
      return ['dedicated', 'mixed', 'unconfirmed'].includes(value) ? value : 'unknown'
    },
    managed () { return ['dedicated', 'mixed'].includes(this.scope) },
    progress () {
      const labels = { NFS: 'NFS', SMB: 'SMB', ISCSI: 'iSCSI', NVME_OF: 'NVMe-oF' }
      const services = this.info?.services
      if (!Array.isArray(services) || !services.length || !services.every(key => Object.keys(labels).includes(key))) return ''
      if (this.stage === 'verified') return services.map(key => labels[key]).join(' · ')
      const index = services.indexOf(this.info.active)
      if (index < 0 || !['files', 'block', 'partial'].includes(this.stage)) return ''
      return this.$t('label.sharedfs.setup.progress', {
        done: index,
        total: services.length,
        current: labels[services[index]],
        remaining: services.slice(index + 1).map(key => labels[key]).join(', ') || '—'
      })
    },
    stage () {
      if (!this.info || this.resource.state !== 'Ready') return 'unknown'
      if (this.now - this.info.at >= 300000 && ['files', 'block', 'checking', 'protocol'].includes(this.info.stage)) return 'unknown'
      return this.info.stage
    }
  },
  watch: { 'resource.id': { immediate: true, handler () { this.read() } } },
  mounted () {
    window.addEventListener('sharedfs-setup', this.read)
    window.addEventListener('storage', this.read)
  },
  beforeUnmount () {
    clearTimeout(this.expiry)
    window.removeEventListener('sharedfs-setup', this.read)
    window.removeEventListener('storage', this.read)
  },
  methods: {
    formatUid (value) {
      return String(value).replace(/^(.{8})(.{4})(.{4})(.{4})(.{12})$/, '$1-$2-$3-$4-$5')
    },
    read (event) {
      const key = 'sharedfs.setup.' + this.resource.id
      if (event?.key && event.key !== key) return
      clearTimeout(this.expiry)
      this.now = Date.now()
      try {
        const info = JSON.parse(localStorage.getItem(key))
        this.info = Number.isFinite(info?.at) && info.at <= this.now && this.now - info.at < 86400000 ? info : null
        if (this.info) {
          const age = this.now - info.at
          this.expiry = setTimeout(() => this.read(), (age < 300000 ? 300000 : 86400000) - age)
        }
        if (info && !this.info) localStorage.removeItem(key)
      } catch (_) { this.info = null }
    }
  }
}
</script>
<style scoped>
.setup-status { line-height: 1.5; white-space: normal; overflow-wrap: anywhere; color: var(--ui-text-secondary); }
</style>
