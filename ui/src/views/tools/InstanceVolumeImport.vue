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
  <div class="mold-workspace import-workspace" v-if="$route.name !== 'managevolumes'">
    <div class="content-breadcrumb">
      <a-card class="breadcrumb-card breadcrumb-toolbar" style="z-index: 10">
        <a-row class="breadcrumb-toolbar-row">
          <a-col class="breadcrumb-toolbar-path">
            <breadcrumb>
              <template #end>
                <a-button v-if="canList" :loading="loading" shape="round" size="small" @click="fetchTasks()">
                  <template #icon><reload-outlined /></template>
                  {{ $t('label.refresh') }}
                </a-button>
              </template>
            </breadcrumb>
          </a-col>
          <a-col class="breadcrumb-toolbar-actions">
            <div class="row-action-button">
              <a-button v-if="sources.vmware" :aria-label="$t('label.import.workspace.vmware')" shape="round" type="primary" @click="openSource('vmware')">
                <template #icon><plus-outlined /></template>
                {{ $t('label.import.workspace.vmware') }}
              </a-button>
              <a-tooltip v-for="action in actions" :key="action.key" :title="$t(action.label)">
                <a-button :aria-label="$t(action.label)" shape="circle" @click="openAction(action.key)">
                  <template #icon><component :is="action.icon" /></template>
                </a-button>
              </a-tooltip>
            </div>
            <span v-if="canList" class="breadcrumb-toolbar-search">
              <span class="filter-group">
                <a-input-search
                  v-model:value="searchInput"
                  class="input-search"
                  :aria-label="$t('label.import.workspace.search')"
                  :placeholder="$t('label.import.workspace.search')"
                  allow-clear
                  @search="search">
                  <template #addonBefore>
                    <a-popover v-model:visible="filterOpen" placement="bottomRight" trigger="click" :title="$t('label.filterby')">
                      <template #content>
                        <a-form layout="vertical" class="import-workspace-filters">
                          <a-form-item :label="$t('label.import.workspace.operation')" html-for="import-operation">
                            <a-select id="import-operation" v-model:value="draftOperation" :options="operationOptions" />
                          </a-form-item>
                          <a-form-item :label="$t('label.state')" html-for="import-status">
                            <a-select id="import-status" v-model:value="draftStatus" :options="statusOptions" />
                          </a-form-item>
                          <div class="filter-buttons">
                            <a-button size="small" @click="resetFilters">{{ $t('label.reset') }}</a-button>
                            <a-button size="small" type="primary" @click="applyFilters">{{ $t('label.apply') }}</a-button>
                          </div>
                        </a-form>
                      </template>
                      <a-button
                        class="filter-button"
                        size="small"
                        :aria-label="$t('label.advanced.search')"
                        :aria-expanded="filterOpen">
                        <filter-two-tone v-if="query.operation || query.taskstatus" />
                        <filter-outlined v-else />
                      </a-button>
                    </a-popover>
                  </template>
                </a-input-search>
              </span>
            </span>
          </a-col>
        </a-row>
      </a-card>
    </div>

    <a-alert v-if="listError" class="import-workspace-error" type="error" show-icon :message="$t('error.fetching.data')" />
    <ImportVmTasks
      v-if="canList"
      workspace
      :tasks="tasks"
      :loading="loading && !loaded"
      :scope="requestScope"
      :total="total"
      :page="query.page"
      :page-size="query.pagesize"
      :sort-key="query.sortkey"
      :sort-order="query.sortorder"
      @change-sort="sortChanged"
      @change-pagination="pageChanged"
      @fetch-import-vm-tasks="fetchTasks()"
      @task-submitted="taskChanged"
      @start-phase2="$refs.wizard?.onStartPhase2($event)" />
    <a-result v-else status="403" :title="$t('message.you.are.not.authorized')" />

    <ManageInstances
      v-if="hasWizard || canList"
      ref="wizard"
      mode="instances"
      workspace
      :workspace-operation="wizardOperation"
      @workspace-changed="taskChanged" />

    <StorageImageImportWizard
      v-if="panel === 'image'"
      :modes="imageSources"
      :initial-zone="$route.query.zoneid"
      @close="closePanel"
      @submitted="onImportSubmitted"
      @workspace-changed="taskChanged" />

    <MoldDialog v-if="panel === 'kvm'" size="sm" :title="$t('label.import.workspace.kvm')" @cancel="closePanel">
      <a-radio-group v-model:value="sourceChoice" class="import-source-choice">
        <a-radio v-for="candidate in kvmSources" :key="candidate" :value="candidate">{{ $t('label.import.workspace.source.' + candidate) }}</a-radio>
      </a-radio-group>
      <template #footer>
        <a-button @click="closePanel">{{ $t('label.cancel') }}</a-button>
        <a-button type="primary" :disabled="!sourceChoice" @click="openSource(sourceChoice)">{{ $t('label.next') }}</a-button>
      </template>
    </MoldDialog>

    <DataVolumeImportWizard
      v-if="panel === 'volume'"
      :initial-location="$route.query"
      :can-import="canImportVolume"
      :can-manage="canListManagedVolumes"
      @close="closePanel"
      @submitted="onImportSubmitted"
      @workspace-changed="taskChanged" />

    <MigrationSourceCredentialManager
      v-if="panel === 'credentials'"
      :zone-id="$route.query.zoneid"
      @close="closePanel" />

    <InstanceManagementWizard
      v-if="panel === 'manage'"
      :initial-location="$route.query"
      :can-release="canUnmanage"
      :can-adopt="sources.unmanaged"
      @close="closePanel"
      @submitted="onImportSubmitted"
      @workspace-changed="taskChanged" />
  </div>
</template>

<script>
import { markRaw } from 'vue'
import { isImportTransfer } from '@/utils/importTransfer'
import { getAPI } from '@/api'
import Breadcrumb from '@/components/widgets/Breadcrumb'
import MoldDialog from '@/components/view/MoldDialog'
import { FileImageOutlined, SafetyCertificateOutlined } from '@ant-design/icons-vue'
import MigrationSourceCredentialManager from './MigrationSourceCredentialManager.vue'
import ManageInstances from './ManageInstances.vue'
import InstanceManagementWizard from './InstanceManagementWizard.vue'
import DataVolumeImportWizard from './DataVolumeImportWizard.vue'
import StorageImageImportWizard from './StorageImageImportWizard.vue'
import ImportVmTasks from './ImportVmTasks.vue'

const sourcePermissions = {
  vmware: ['listVmsForImport', 'importUnmanagedInstanceForAblestackV2K'],
  nutanix: ['listVmsForImport', 'importUnmanagedInstanceForAblestackN2K'],
  unmanaged: ['listUnmanagedInstances', 'importUnmanagedInstance'],
  external: ['listVmsForImport', 'importVm'],
  local: ['listVolumesForImport', 'importVm'],
  shared: ['listVolumesForImport', 'importVm']
}
const operationTypes = ['vmware', 'nutanix', 'kvm', 'image', 'volume', 'manage-vm', 'unmanage-vm', 'unmanage-volume']
const statuses = ['Queued', 'Running', 'Waiting', 'Completed', 'Failed', 'Cancelled']

export default {
  name: 'InstanceVolumeImport',
  components: { Breadcrumb, FileImageOutlined, SafetyCertificateOutlined, MigrationSourceCredentialManager, MoldDialog, ManageInstances, InstanceManagementWizard, DataVolumeImportWizard, ImportVmTasks, StorageImageImportWizard },
  data () {
    return {
      tasks: [],
      total: 0,
      loading: false,
      loaded: false,
      listError: false,
      currentRequest: null,
      pollTimer: null,
      submittedUntil: 0,
      query: { page: 1, pagesize: this.$store.getters.defaultListViewPageSize },
      searchInput: '',
      filterOpen: false,
      draftOperation: '',
      draftStatus: '',
      panel: '',
      sourceChoice: '',
      wizardOperation: ''
    }
  },
  computed: {
    apis () { return this.$store.getters.apis || {} },
    sources () {
      return Object.fromEntries(Object.entries(sourcePermissions).map(([key, permissions]) =>
        [key, permissions.every(api => api in this.apis)]))
    },
    hasWizard () { return Object.values(this.sources).some(Boolean) },
    canList () { return 'listImportWorkspaceTasks' in this.apis && this.$route.name !== 'managevolumes' },
    canUnmanage () { return 'unmanageVirtualMachine' in this.apis && 'listVirtualMachines' in this.apis },
    canImportVolume () { return 'listVolumesForImport' in this.apis && 'importVolume' in this.apis },
    canListManagedVolumes () { return 'listVolumes' in this.apis },
    actions () {
      return [
        ['nutanix', 'apartment-outlined', this.sources.nutanix],
        ['kvm', 'desktop-outlined', this.sources.unmanaged || this.sources.external],
        ['image', 'file-image-outlined', this.sources.local || this.sources.shared],
        ['volume', 'database-outlined', this.canImportVolume || ('listVolumesForImport' in this.apis && this.canListManagedVolumes)],
        ['manage', 'interaction-outlined', this.canUnmanage || this.sources.unmanaged],
        ['credentials', 'SafetyCertificateOutlined', 'listMigrationSourceCredentials' in this.apis]
      ].filter(([, , allowed]) => allowed).map(([key, icon]) => ({ key, icon, label: 'label.import.workspace.' + key }))
    },
    kvmSources () {
      return ['unmanaged', 'external'].filter(key => this.sources[key])
    },
    imageSources () {
      return [...['local', 'shared'].filter(key => this.sources[key]), ...(this.sources.shared ? ['rbd'] : [])]
    },
    operationOptions () {
      return [{ value: '', label: this.$t('label.all') }, ...operationTypes.map(value =>
        ({ value, label: this.$t('label.import.workspace.operation.' + value) }))]
    },
    statusOptions () {
      return [{ value: '', label: this.$t('label.all') }, ...statuses.map(value =>
        ({ value, label: this.$t('label.import.workspace.status.' + value) }))]
    },
    requestParams () {
      const projectid = this.$store.getters.project?.id
      const zoneid = this.$route.query.zoneid
      return { ...this.query, ...(zoneid ? { zoneid } : {}), ...(projectid ? { projectid } : {}) }
    },
    requestScope () { return this.canList ? JSON.stringify(this.requestParams) : '' }
  },
  watch: {
    requestScope: {
      immediate: true,
      handler (next, previous) {
        if (!next) return
        const old = previous && JSON.parse(previous)
        if (old && old.projectid !== this.requestParams.projectid && this.query.page !== 1) {
          this.query.page = 1
          return
        }
        if (old && (old.projectid !== this.requestParams.projectid || old.zoneid !== this.requestParams.zoneid)) {
          this.tasks = []
          this.total = 0
          this.loaded = false
        }
        this.fetchTasks()
      }
    },
    '$route.name': {
      immediate: true,
      handler (name) {
        if (name === 'managevolumes') {
          this.$router.replace({ name: 'manageinstances', query: { ...this.$route.query, tab: 'volumes' } })
        }
      }
    },
    '$route.query.tab' () { this.openLegacyPanel() }
  },
  mounted () {
    this.openLegacyPanel()
  },
  beforeUnmount () {
    this.currentRequest = null
    clearTimeout(this.pollTimer)
  },
  methods: {
    fetchTasks () {
      if (!this.canList) return
      const scope = this.requestScope
      if (this.currentRequest?.scope === scope) return this.currentRequest.promise
      clearTimeout(this.pollTimer)
      const request = markRaw({ scope })
      this.currentRequest = request
      this.loading = true
      request.promise = getAPI('listImportWorkspaceTasks', { ...this.requestParams }, { preserveOnFailure: true }).then(response => {
        if (this.currentRequest !== request) return
        const result = response.listimportworkspacetasksresponse
        this.tasks = result.importvmtask || []
        this.total = result.count || 0
        this.loaded = true
        this.listError = false
        const max = Math.max(1, Math.ceil(this.total / this.query.pagesize))
        if (this.query.page > max) this.query.page = max
      }).catch(() => {
        if (this.currentRequest === request) this.listError = true
      }).finally(() => {
        if (this.currentRequest !== request) return
        this.currentRequest = null
        this.loading = false
        this.scheduleRefresh()
      })
      return request.promise
    },
    scheduleRefresh () {
      clearTimeout(this.pollTimer)
      const submitting = Date.now() < this.submittedUntil
      if (submitting || this.tasks.some(task => ['Running', 'Queued'].includes(task.workspacestatus))) {
        const measuring = this.tasks.some(task => task.workspacestatus === 'Running' && isImportTransfer(task))
        this.pollTimer = setTimeout(() => this.fetchTasks(), submitting || measuring ? 3000 : 15000)
      }
    },
    taskChanged () {
      this.submittedUntil = Date.now() + 9000
      this.fetchTasks()
    },
    search (text) {
      this.query = { ...this.query, page: 1, keyword: (text || '').trim() || undefined }
    },
    resetFilters () {
      this.draftOperation = ''
      this.draftStatus = ''
      this.applyFilters()
    },
    applyFilters () {
      this.query = { ...this.query, page: 1, operation: this.draftOperation || undefined, taskstatus: this.draftStatus || undefined }
      this.filterOpen = false
    },
    sortChanged (sortkey, sortorder) {
      if (this.query.sortkey === sortkey && this.query.sortorder === sortorder) return
      this.query = { ...this.query, sortkey, sortorder, page: 1 }
    },
    pageChanged (page, size) {
      this.query = { ...this.query, page: size === this.query.pagesize ? page : 1, pagesize: size }
    },
    openLegacyPanel () {
      const action = { volumes: 'volume', release: 'manage', instances: 'kvm' }[this.$route.query.tab]
      if (action && this.actions.some(a => a.key === action)) this.openAction(action)
    },
    openAction (key) {
      if (key === 'nutanix') {
        this.openSource(key)
        return
      }
      if (key === 'kvm' && (!this.sources.external || 'listMigrationSourceCredentials' in this.apis)) {
        this.openSource(this.kvmSources[0], 'kvm', this.kvmSources)
        return
      }
      this.panel = key
      if (key === 'kvm') this.sourceChoice = this.kvmSources[0]
    },
    onImportSubmitted () {
      this.closePanel()
      this.taskChanged()
    },
    closePanel () {
      this.panel = ''
      if (this.$route.query.tab && this.$route.query.tab !== 'tasks') {
        const { tab, ...query } = this.$route.query
        this.$router.replace({ query })
      }
    },
    openSource (source, operation = '', kvmSources = []) {
      const wizard = this.$refs.wizard
      const action = wizard?.allowedSourceActions.find(action => action.name === source)
      if (!action) return
      this.closePanel()
      this.wizardOperation = operation || ({ unmanaged: 'kvm', external: 'kvm', local: 'image', shared: 'image' }[source] || '')
      wizard.openImportWizard(action, kvmSources)
    }
  }
}
</script>

<style scoped>
.import-workspace-error {
  flex: none;
}
.import-workspace-filters {
  min-width: 220px;
}
.import-workspace-filters .ant-form-item {
  margin-bottom: 12px;
}
.filter-buttons {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
.import-source-choice {
  display: grid;
  gap: 10px;
}
@media (min-width: 1024px) {
  .import-workspace :deep(.breadcrumb-toolbar-row) {
    flex-wrap: nowrap;
  }
  .import-workspace :deep(.breadcrumb-toolbar-search) {
    min-width: 145px;
  }
}
@media (max-width: 767px) {
  .import-workspace :deep(.breadcrumb-toolbar-actions) {
    justify-content: flex-start;
  }
}
</style>

<style scoped lang="less" src="@/style/components/view/search-view.less" />
