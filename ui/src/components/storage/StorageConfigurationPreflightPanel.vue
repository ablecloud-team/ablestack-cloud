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
  <MoldDialog class="sharedfs-standard-dialog" :title="context ? $t('sharedfs.check.title') + ' · ' + context : $t('sharedfs.check.title')" size="md" focus-guard initial-focus=".preflight-back" @cancel="$emit('back')">
    <section class="configuration-preflight" aria-live="polite">
      <a-alert
        :type="report.status === 'READY' ? (report.impact?.ackrequired ? 'warning' : 'success') : 'error'"
        show-icon
        :message="$t('label.storage.preflight.' + report.status.toLowerCase())">
        <template v-if="actions.length" #description>
          <div v-for="message in actions" :key="message" class="check-message">{{ message }}</div>
        </template>
      </a-alert>
      <a-descriptions bordered size="small" :column="1" class="summary">
        <a-descriptions-item v-if="target" :label="$t('sharedfs.check.target')">{{ target }}</a-descriptions-item>
        <a-descriptions-item v-if="report.impact?.class" :label="$t('label.storage.preflight.impact')">{{ $t('label.storage.preflight.' + report.impact.class) }} <span v-if="report.impact.affectedcount != null">· {{ $t('sharedfs.check.affected', { count: report.impact.affectedcount }) }}</span></a-descriptions-item>
        <a-descriptions-item v-if="report.impact?.connections !== undefined" :label="$t('label.storage.preflight.connections')">{{ $t('sharedfs.check.tcp', { count: report.impact.connections }) }}</a-descriptions-item>
        <a-descriptions-item :label="$t('label.storage.preflight.observed')">{{ observedTime }}</a-descriptions-item>
      </a-descriptions>
      <slot />
      <details v-if="report.checks?.length" :open="report.status !== 'READY' && !actions.length">
        <summary>{{ $t('sharedfs.check.diagnostics') }} ({{ report.checks.length }})</summary>
        <div class="check">{{ $t('label.storage.preflight.revision') }} · {{ report.revision }}</div>
        <div v-for="(check, index) in report.checks" :key="index" class="check">
          <a-tag :color="check.blocking ? 'red' : check.severity === 'WARNING' ? 'orange' : 'green'">{{ check.code === 'DRAIN_REQUIRED' && !check.blocking && (report.impact?.method === 'NFS_CLIENT_RELOAD' || ['ONLINE', 'ONLINE_RELOAD'].includes(report.impact?.class)) ? $t('label.storage.nfs.client.online.check') : checkLabel(check.code) }}</a-tag>
          <span v-if="check.message" class="check-message">{{ check.httpstatus ? 'HTTP ' + check.httpstatus + ' · ' : '' }}{{ check.message }}</span>
          <span v-if="policyBlockMessage(check) && policyBlockMessage(check) !== check.message" class="check-message">{{ policyBlockMessage(check) }}</span>
          <code v-if="['SMB_PARENT_TRAVERSAL_DENIED', 'SMB_RUNTIME_BINDING_TRAVERSAL_DENIED'].includes(check.code) && check.path" class="check-message">{{ check.path }}</code>
          <span v-if="check.availablebytes !== undefined">{{ mib(check.availablebytes) }} MiB / {{ mib(check.requiredbytes) }} MiB</span>
          <span v-if="check.connections !== undefined"> · {{ check.connections }} TCP</span>
        </div>
      </details>
      <section v-if="report.smblegacypreview" class="path-preview" data-testid="smb-legacy-handoff">
        <a-alert type="warning" show-icon :message="$t('label.storage.smb.legacy.handoff')" :description="$t('message.storage.smb.legacy.handoff')" />
        <a-descriptions bordered size="small" :column="1" class="summary">
          <a-descriptions-item :label="$t('label.storage.smb.legacy.bindings')">{{ legacyBindings }}</a-descriptions-item>
          <a-descriptions-item :label="$t('label.storage.smb.legacy.requested')">{{ legacyRequested }}</a-descriptions-item>
        </a-descriptions>
      </section>
      <a-descriptions v-if="report.posixobservation && Object.keys(report.posixchanges || {}).length" bordered size="small" :column="1" class="summary">
        <a-descriptions-item :label="$t('label.storage.nfs.current.posix')">{{ beforePosix }}</a-descriptions-item>
        <a-descriptions-item :label="$t('label.storage.nfs.after.posix')">{{ afterPosix }}</a-descriptions-item>
        <a-descriptions-item :label="$t('label.storage.nfs.permission.scope')">{{ $t(report.posixchanges?.recursivePermission ? 'message.storage.nfs.recursive.scope' : 'message.storage.nfs.root.only') }}</a-descriptions-item>
      </a-descriptions>
      <section v-if="report.pathpreview" class="path-preview">
        <a-descriptions bordered size="small" :column="1" class="summary">
          <a-descriptions-item :label="$t('label.storage.path.physical')"><code>{{ report.pathpreview.physicalpath }}</code></a-descriptions-item>
          <a-descriptions-item :label="$t('label.storage.path.identity')">{{ report.pathpreview.filesystemuuid }} · {{ report.pathpreview.inode || '-' }}</a-descriptions-item>
          <a-descriptions-item :label="$t('label.storage.nfs.current.posix')">{{ report.pathpreview.exists ? report.pathpreview.owneruid + ':' + report.pathpreview.ownergid + ' / ' + report.pathpreview.mode : $t('label.storage.path.absent') }}</a-descriptions-item>
        </a-descriptions>
        <a-table size="small" row-key="uuid"  :data-source="report.pathpreview.resources || []" :columns="pathColumns">
          <template #bodyCell="{ column, record }"><span v-if="column.key === 'relation'">{{ $t('label.storage.path.' + record.relation.toLowerCase()) }}</span></template>
        </a-table>
        <a-alert v-if="report.pathpreview.parentaccesswarning" type="warning" show-icon :message="$t('message.storage.path.parent.access')" />
      </section>
      <a-alert v-if="report.impact?.ackrequired" type="warning" show-icon :message="$t(report.impact?.method === 'SMB_AD_NAMES_ONLY' ? 'message.storage.smb.names.no.restart' : report.impact?.method === 'NFS_CLIENT_RELOAD' ? 'message.storage.nfs.client.online' : report.impact?.class === 'ONLINE_RELOAD' ? 'message.storage.preflight.online.reload' : 'message.storage.preflight.interruption')" />
      <a-checkbox
  v-if="report.impact?.ackrequired"
  :checked="acknowledged"
  :disabled="report.status !== 'READY'"
        class="ack"
  @change="$emit('acknowledge', $event.target.checked)">{{ $t(report.impact?.method === 'SMB_AD_NAMES_ONLY' ? 'message.storage.smb.names.ack' : report.impact?.method === 'NFS_CLIENT_RELOAD' ? 'message.storage.nfs.client.ack' : report.impact?.class === 'ONLINE_RELOAD' ? 'message.storage.preflight.online.ack' : 'message.storage.preflight.acknowledge') }}</a-checkbox>
    </section>
    <template #footer>
      <div class="preflight-actions">
        <a-button class="preflight-back" :disabled="loading" @click="$emit('back')">{{ $t('sharedfs.check.back') }}</a-button>
        <a-button :loading="loading" @click="$emit('refresh')"><template #icon><ReloadOutlined /></template>{{ $t('sharedfs.check.repeat') }}</a-button>
        <a-button type="primary" :disabled="loading || !canApply || report.status !== 'READY'" @click="$emit('apply')">{{ $t('label.storage.preflight.apply') }}</a-button>
      </div>
    </template>
  </MoldDialog>
</template>
<script>
import MoldDialog from '@/components/view/MoldDialog'
import SharedFSTable from '@/components/storage/SharedFSTable.vue'
import { ReloadOutlined } from '@ant-design/icons-vue'
export default {
  name: 'StorageConfigurationPreflightPanel',
  components: { MoldDialog, ATable: SharedFSTable, ReloadOutlined },
  props: { target: String, context: String, canApply: Boolean, report: { type: Object, required: true }, loading: Boolean, acknowledged: Boolean },
  emits: ['back', 'apply', 'refresh', 'acknowledge'],
  computed: {
    actions () {
      return [...new Set((this.report.checks || [])
        .filter(check => check.blocking || check.severity === 'WARNING')
        .flatMap(check => [this.policyBlockMessage(check), check.message])
        .filter(Boolean))]
    },
    observedTime () {
      const stamp = Date.parse(this.report.observedat)
      return Number.isFinite(stamp) ? new Date(stamp).toLocaleString() : (this.report.observedat || '—')
    },
    legacyBindings () {
      return (this.report.smblegacypreview?.bindings || []).map(([ip, port]) => (ip.includes(':') ? '[' + ip + ']' : ip) + ':' + port).join(', ')
    },
    legacyRequested () {
      const target = this.report.smblegacypreview?.requested || {}
      return target.listenip ? target.listenip + ':' + (target.port || 445) : this.$t('label.none')
    },
    pathColumns () {
      return [
        { title: this.$t('label.name'), dataIndex: 'name', key: 'name' },
        { title: this.$t('label.protocol'), dataIndex: 'protocol', key: 'protocol' },
        { title: this.$t('label.storage.path.relative'), dataIndex: 'relativepath', key: 'relativepath' },
        { title: this.$t('label.storage.path.relation'), dataIndex: 'relation', key: 'relation' }
      ]
    },
    beforePosix () {
      const p = this.report.posixobservation || {}
      return p.status === 'OBSERVED' ? `${p.owneruid}:${p.ownergid} / ${p.mode}` : this.$t('label.storage.nfs.posix.unavailable')
    },
    afterPosix () {
      const p = this.report.posixobservation || {}; const c = this.report.posixchanges || {}
      return `${c.ownerUid ?? p.owneruid ?? '-'}:${c.ownerGid ?? p.ownergid ?? '-'} / ${c.mode || p.mode || '-'}`
    }
  },
  methods: {
    checkLabel (code) {
      const names = ['MEMORY_AVAILABLE', 'FILESYSTEM_SPACE', 'VOLUME_PREPARATION_ACTIVE', 'RUNTIME_WRITER_ACTIVE', 'DRAIN_REQUIRED']
      return names.includes(code) ? this.$t('sharedfs.check.' + code) : code
    },
    mib (value) { return Math.ceil(Number(value || 0) / 1048576) },
    policyBlockMessage (check) {
      if (check.code === 'CONFIGURATION_WRITER_ACTIVE') {
        const operation = check.operation || {}
        const hint = ['POLL', 'READ_RESULT', 'RECHECK'].includes(operation.nextaction) ? operation.nextaction : 'INSPECT'
        return [this.$t('sharedfs.operation.' + hint), operation.phase, operation.failurecode, operation.operationid].filter(Boolean).join(' · ')
      }
      if (check.code === 'DRAIN_REQUIRED' && check.blocking && this.report.impact?.method !== 'NFS_CLIENT_RELOAD' && Number(check.connections) > 0) return this.$t('sharedfs.plan.drain')
      if (check.code === 'DIRECTORY_POLICY_REQUIRED') return this.$t('sharedfs.plan.aclhelp')
      if (check.code?.startsWith('SMB_CLIENT_ACCESS_')) {
        const key = 'message.storage.client.' + check.code
        const message = this.$t(key)
        if (message !== key) return message
      }
      const parentMessages = {
        SMB_PARENT_TRAVERSAL_DENIED: 'denied',
        SMB_RUNTIME_BINDING_TRAVERSAL_DENIED: 'runtime_denied',
        SMB_RUNTIME_BINDING_UNAVAILABLE: 'runtime_unavailable',
        SMB_RUNTIME_BINDING_CAPABILITY_REQUIRED: 'runtime_unavailable',
        SMB_PARENT_TRAVERSAL_UNAVAILABLE: 'unavailable',
        SMB_PARENT_TRAVERSAL_DEFERRED: 'deferred',
        SMB_PARENT_TRAVERSAL_PENDING_ACL: 'pending_acl'
      }
      if (parentMessages[check.code]) return this.$t('message.storage.smb.parent.' + parentMessages[check.code])
      if (this.report.status !== 'BLOCKED' || !check.blocking || !['SMB_PARENT_IDENTITY_CONFLICT', 'SMB_FIXED_IDENTITY_PERMISSION_DENIED'].includes(check.code)) return ''
      return this.$t('message.storage.file.identity.' + check.code)
    }
  }
}
</script>
<style scoped>
.configuration-preflight { overflow-wrap: anywhere; color: var(--ui-text-primary); }
.summary, .check, .ack { margin-top: 12px; }
.check-message { overflow-wrap: anywhere; white-space: normal; }
.path-preview { margin-top: 16px; display: grid; gap: 12px; }
.path-preview code { overflow-wrap: anywhere; white-space: normal; }
details { margin: 16px 0; }
.check { display: flex; align-items: baseline; flex-wrap: wrap; gap: 4px; }
summary { cursor: pointer; font-weight: 500; }
.preflight-actions { display: flex; flex-wrap: wrap; gap: 8px; justify-content: flex-end; }
.preflight-actions :deep(button) { margin: 0; }
</style>
