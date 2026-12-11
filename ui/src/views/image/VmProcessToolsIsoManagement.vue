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
  <MoldDialog size="lg" focus-guard :title="$t('label.vmprocess.tools.manage')" :closable="!busy" :keyboard="!busy" @cancel="close">
    <div class="tools-catalog">
      <a-alert v-if="error" type="error" show-icon :message="error" />
      <a-alert v-if="notice" type="success" show-icon :message="notice" />
      <template v-if="!editing">
        <a-form layout="vertical">
          <a-form-item :label="$t('label.zone')">
            <a-select v-model:value="zoneId" :loading="loading" :options="zoneOptions" :disabled="busy" @change="load" />
          </a-form-item>
        </a-form>
        <a-table :columns="columns" :data-source="catalog.entries || []" :loading="loading" :pagination="false" row-key="family" size="small">
          <template #bodyCell="{ column, record }">
            <template v-if="column.key === 'family'">{{ familyLabel(record.family) }}<div class="catalog-subtext">{{ record.arch }}</div></template>
            <template v-if="column.key === 'media'"><span class="catalog-break">{{ record.name || '—' }}</span></template>
            <template v-if="column.key === 'status'"><a-badge :status="badgeStatus(record.status)" :text="statusLabel(record.status)" /></template>
            <template v-if="column.key === 'action'"><a-button size="small" @click="edit(record)">{{ $t('label.vmprocess.tools.manage.row') }}</a-button></template>
          </template>
        </a-table>
        <a-collapse v-if="catalog.legacy?.length || catalog.legacyStatus === 'INVALID_CONFIG'" :bordered="false">
          <a-collapse-panel key="legacy" :header="$t('label.vmprocess.tools.legacy')">
            <a-alert v-if="catalog.legacyStatus === 'INVALID_CONFIG'" type="warning" show-icon :message="statusLabel('INVALID_CONFIG')" />
            <a-list v-else size="small" :data-source="catalog.legacy">
              <template #renderItem="{ item }">
                <a-list-item>
                  <div class="catalog-break">{{ item.name || item.isoId }}<div v-if="item.name" class="catalog-subtext">{{ item.isoId }}</div></div>
                  <a-badge :status="badgeStatus(item.status)" :text="statusLabel(item.status)" />
                </a-list-item>
              </template>
            </a-list>
          </a-collapse-panel>
        </a-collapse>
      </template>
      <template v-else>
        <a-descriptions bordered :column="1" size="small">
          <a-descriptions-item :label="$t('label.zone')">{{ zoneOptions.find(zone => zone.value === zoneId)?.label }}</a-descriptions-item>
          <a-descriptions-item :label="$t('label.os')">{{ familyLabel(editing.family) }} · {{ editing.arch }}</a-descriptions-item>
          <a-descriptions-item :label="$t('label.vmprocess.tools.active')">
            <span class="catalog-break">{{ editing.name || '—' }}</span>
            <a-badge class="catalog-inline-status" :status="badgeStatus(editing.status)" :text="statusLabel(editing.status)" />
          </a-descriptions-item>
        </a-descriptions>
        <div v-if="editing.previous" class="retained-iso">
          <div class="catalog-break">{{ $t('label.vmprocess.tools.previous') }} · {{ editing.previousName || editing.previous.isoId }}</div>
          <a-space wrap>
            <a-popconfirm :title="$t('message.vmprocess.tools.restore.confirm')" :disabled="busy" @confirm="change('restore')">
              <a-button size="small" :disabled="busy">{{ $t('label.vmprocess.tools.restore') }}</a-button>
            </a-popconfirm>
            <a-popconfirm :title="$t('message.vmprocess.tools.forget.confirm')" :disabled="busy" @confirm="change('forget')">
              <a-button size="small" :disabled="busy">{{ $t('label.vmprocess.tools.forget') }}</a-button>
            </a-popconfirm>
          </a-space>
        </div>
        <a-alert type="info" show-icon :message="$t('message.vmprocess.tools.admin.source')" />
        <a-form layout="vertical">
          <a-form-item :label="$t('label.vmprocess.tools.candidate')" required>
            <a-select
              v-model:value="isoId"
              :options="isoOptions"
              :disabled="busy"
              :loading="finding"
              show-search
              :filter-option="false"
              :placeholder="$t('label.search')"
              @search="search"
              @change="verified = null" />
          </a-form-item>
          <a-form-item v-for="file in ['manifest', 'sha256sums']" :key="file" :label="file === 'manifest' ? 'manifest.json' : 'SHA256SUMS'" required>
            <div class="catalog-file">
              <a-upload :before-upload="value => readFile(file, value)" :show-upload-list="false" :disabled="busy">
                <a-button :disabled="busy">{{ $t('label.vmprocess.tools.file') }}</a-button>
              </a-upload>
              <span v-if="files[file]" class="catalog-break">{{ files[file].name }}</span>
            </div>
          </a-form-item>
        </a-form>
        <a-alert v-if="verified" type="success" show-icon :message="$t('message.vmprocess.tools.admin.verified')" :description="verified.versions.join(' · ')" />
      </template>
    </div>
    <template #footer>
      <div class="mold-dialog-actions">
        <a-button v-if="editing" :disabled="busy" @click="editing = null; error = ''">{{ $t('label.vmprocess.tools.back') }}</a-button>
        <a-button :disabled="busy" @click="close">{{ $t('label.close') }}</a-button>
        <a-button v-if="!editing" :loading="loading" @click="load">{{ $t('label.vmprocess.tools.recheck') }}</a-button>
        <a-button v-else-if="verified" type="primary" :loading="busy" @click="change('activate')">{{ $t('label.vmprocess.tools.activate') }}</a-button>
        <a-button v-else type="primary" :loading="busy" :disabled="!isoId || !files.manifest || !files.sha256sums" @click="change('validate')">{{ $t('label.vmprocess.tools.validate') }}</a-button>
      </div>
    </template>
  </MoldDialog>
</template>

<script>
import { getAPI, postAPI } from '@/api'
import MoldDialog from '@/components/view/MoldDialog.vue'

const listApi = 'listVmProcessToolsIsos'
const updateApi = 'updateVmProcessToolsIso'
const body = (json, api) => json?.[api.toLowerCase() + 'response']
const catalogBody = (json, api) => body(json, api)?.catalog?.catalog
const metadataLimit = 65536

export default {
  name: 'VmProcessToolsIsoManagement',
  components: { MoldDialog },
  emits: ['close-action', 'refresh-data'],
  data () {
    return {
      zoneId: undefined,
      zones: [],
      catalog: {},
      editing: null,
      isoId: undefined,
      isoOptions: [],
      files: {},
      verified: null,
      error: '',
      notice: '',
      loading: false,
      finding: false,
      busy: false,
      disposed: false,
      request: 0,
      searchRequest: 0,
      searchTimer: null
    }
  },
  computed: {
    scope () { return JSON.stringify([this.$store.getters.userInfo?.id, this.$store.getters.project?.id, this.$store.state?.user?.token]) },
    zoneOptions () { return this.zones.map(zone => ({ value: zone.id, label: zone.name })) },
    columns () {
      return [
        { key: 'family', title: this.$t('label.os') },
        { key: 'media', title: this.$t('label.vmprocess.tools.active'), responsive: ['sm'] },
        { key: 'status', title: this.$t('label.vmprocess.tools.stage') },
        { key: 'action', title: this.$t('label.actions'), align: 'right' }
      ]
    }
  },
  watch: { scope () { this.$emit('close-action') } },
  created () { this.load() },
  beforeUnmount () { this.disposed = true; clearTimeout(this.searchTimer) },
  methods: {
    familyLabel (family) { return this.$t('label.vmprocess.tools.family.' + family) },
    statusLabel (status) { return this.$t('label.vmprocess.tools.status.' + status.toLowerCase()) },
    badgeStatus (status) {
      if (status === 'MATCHED') return 'success'
      if (['DELETED', 'DOWNLOAD_FAILED', 'CHECKSUM_MISMATCH', 'INVALID_CONFIG', 'INVALID_MEDIA'].includes(status)) return 'error'
      if (['NOT_READY', 'AMBIGUOUS', 'DUPLICATE'].includes(status)) return 'warning'
      return 'default'
    },
    current (scope) { return !this.disposed && this.scope === scope },
    describeError (error) {
      const detail = Object.values(error?.response?.data || {}).find(value => value?.errortext)
      return detail?.errortext || error.message || this.$t('message.request.failed')
    },
    close () { if (!this.busy) this.$emit('close-action') },
    async load () {
      const scope = this.scope
      const request = ++this.request
      this.loading = true
      this.error = ''
      try {
        if (!this.zones.length) {
          const zones = body(await getAPI('listZones', { listall: true, ignoreproject: true }), 'listZones')?.zone || []
          if (!this.current(scope) || request !== this.request) return
          this.zones = zones
          this.zoneId = zones[0]?.id
        }
        if (this.zoneId) {
          this.catalog = {}
          const result = catalogBody(await getAPI(listApi, { zoneid: this.zoneId, ignoreproject: true }), listApi)
          if (this.current(scope) && request === this.request) this.catalog = result || {}
        }
      } catch (error) {
        if (this.current(scope) && request === this.request) this.error = this.describeError(error)
      } finally {
        if (this.current(scope) && request === this.request) this.loading = false
      }
    },
    edit (row) {
      this.editing = row
      this.isoId = undefined
      this.isoOptions = []
      this.files = {}
      this.verified = null
      this.notice = ''
      this.findIsos('')
    },
    search (keyword) {
      clearTimeout(this.searchTimer)
      this.searchTimer = setTimeout(() => this.findIsos(keyword), 250)
    },
    async findIsos (keyword) {
      const scope = this.scope
      const request = ++this.searchRequest
      this.finding = true
      try {
        const params = { zoneid: this.zoneId, isofilter: 'all', isready: true, bootable: false, arch: 'x86_64', page: 1, pagesize: 50, listall: true, ignoreproject: true }
        if (keyword) params.keyword = keyword
        const rows = body(await getAPI('listIsos', params), 'listIsos')?.iso || []
        if (!this.current(scope) || request !== this.searchRequest || !this.editing) return
        const existing = this.isoOptions.find(option => option.value === this.isoId)
        const options = rows.filter(iso => iso.isready && !iso.bootable).map(iso => ({ value: iso.id, label: iso.name }))
        if (existing && !options.some(option => option.value === existing.value)) options.unshift(existing)
        this.isoOptions = options
      } catch (error) {
        if (this.current(scope) && request === this.searchRequest) this.error = this.describeError(error)
      } finally {
        if (this.current(scope) && request === this.searchRequest) this.finding = false
      }
    },
    async readFile (key, file) {
      const scope = this.scope
      const row = this.editing
      this.verified = null
      this.error = ''
      delete this.files[key]
      if (file.size > metadataLimit) {
        this.error = this.$t('message.vmprocess.tools.file.size')
      } else {
        try {
          const text = await file.text()
          if (this.current(scope) && this.editing === row) this.files[key] = { name: file.name, text }
        } catch (error) {
          if (this.current(scope)) this.error = this.describeError(error)
        }
      }
      return false
    },
    async change (action) {
      if (this.busy || !this.editing) return
      const scope = this.scope
      const params = { zoneid: this.zoneId, family: this.editing.family, action, ignoreproject: true }
      if (this.editing.revision) params.revision = this.editing.revision
      if (action === 'validate' || action === 'activate') {
        if (!this.isoId || !this.files.manifest || !this.files.sha256sums) return
        Object.assign(params, { id: this.isoId, manifest: this.files.manifest.text, sha256sums: this.files.sha256sums.text })
      }
      this.busy = true
      this.error = ''
      try {
        const response = catalogBody(await postAPI(updateApi, params), updateApi)
        if (!this.current(scope)) return
        if (action === 'validate' && response?.status === 'VERIFIED') {
          this.verified = response.candidate
        } else if (response?.status === 'UPDATED') {
          this.editing = null
          this.notice = this.$t('message.vmprocess.tools.admin.updated')
          await this.load()
          if (this.current(scope)) this.$emit('refresh-data')
        } else {
          throw new Error(this.$t('message.request.failed'))
        }
      } catch (error) {
        if (this.current(scope)) this.error = this.describeError(error)
      } finally {
        if (this.current(scope)) this.busy = false
      }
    }
  }
}
</script>

<style lang="scss" scoped>
.tools-catalog { display: grid; gap: 12px; min-width: 0; }
.tools-catalog :deep(.ant-form-item:last-child) { margin-bottom: 0; }
.catalog-subtext { color: var(--ui-text-secondary); }
.catalog-break { overflow-wrap: anywhere; min-width: 0; }
.catalog-inline-status { margin-inline-start: 8px; }
.catalog-file, .retained-iso { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.retained-iso { justify-content: space-between; }
</style>
