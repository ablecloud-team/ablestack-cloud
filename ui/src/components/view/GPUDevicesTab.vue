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
  <div :class="{ 'host-gpu-devices': resourceType === 'Host' }">
    <resource-table-toolbar v-if="resourceType === 'Host'" :refreshable="false">
      <slot name="actions" />
      <template #actions>
        <a-button :loading="listRefreshing > 0" @click="refresh">
          <template #icon><reload-outlined /></template>
          {{ $t('label.host.gpu.inventory.refresh') }}
        </a-button>
        <a-dropdown v-if="selectionActions.length" placement="bottomRight" :trigger="['click']" :disabled="!hasSelectedDevices">
          <a-button
            ref="selectionActionsTrigger"
            :disabled="!hasSelectedDevices"
            :aria-label="$t('label.host.gpu.selection.actions')"
            aria-haspopup="menu">
            {{ $t('label.host.gpu.selection.actions') }}
            <down-outlined />
          </a-button>
          <template #overlay>
            <a-menu @click="confirmSelectionAction">
              <a-menu-item v-for="action in selectionActions" :key="action.api" :danger="action.danger">
                {{ $t(action.label) }}
              </a-menu-item>
            </a-menu>
          </template>
        </a-dropdown>
      </template>
    </resource-table-toolbar>
    <p v-if="listRefreshFailed" role="status">{{ $t('message.list.refresh.stale') }}</p>

    <component
      :is="resourceType === 'Host' ? 'detail-tab-table' : 'a-table'"
      :loading="loading"
      :columns="columns"
      :dataSource="items"
      :pagination="false"
      :rowKey="record => record.id"
      :childrenColumnName="'children'"
      :defaultExpandAllRows="true"
      :expandedRowKeys="expandedRowKeys"
      @expand="onExpand"
      :rowSelection="resourceType === 'Host' && selectionActions.length ? {
        selectedRowKeys: selectedGpuDeviceIds,
        onChange: onGpuDeviceSelectionChange,
        getCheckboxProps: record => ({ disabled: protectedDevice(record) || !!record.children?.length })
      } : null"
      :customRow="customRowProps"
      :scroll="resourceType === 'Host' ? { x: 720 } : undefined"
      size="small"
    >
      <template #bodyCell="{ column, record }">
        <template v-if="column.key === 'hostdevice'">
          <span>{{ isVirtualGpu(record) ? (record.vgpuprofilename || record.gpucardname) : record.gpucardname }}</span>
          <small class="host-gpu-device-meta">
            {{ $t(isVirtualGpu(record) ? 'label.host.gpu.virtual.kind' : 'label.gpu.partition.physical') }}
            · {{ record.busaddress }}
          </small>
        </template>
        <template v-else-if="column.key === 'hoststatus'">
          <Status :text="record.state" :display-text="true" />
          <small v-if="physicalGpu(record)?.sriov_total" class="host-gpu-device-meta">
            {{ $t('label.gpu.partition.vfs') }} {{ physicalGpu(record).sriov_enabled }} / {{ physicalGpu(record).sriov_total }}
          </small>
          <small v-if="physicalGpu(record)?.sriov_total && hostCapabilities.boot_policy" class="host-gpu-device-meta">
            {{ $t('label.host.gpu.boot.configuration') }} · {{ gpuBootText(record) }}
          </small>
          <a-button
            v-if="record.state === 'Error' && gpuActionAllowed('discoverGpuDevices') && gpuActionAllowed('getHostGpuCapabilities')"
            size="small"
            type="link"
            @click.stop="$emit('inspect-gpu', record.busaddress)">
            {{ $t('label.gpu.registration.inspect') }}
          </a-button>
        </template>
        <template v-else-if="column.key === 'hostusage'">
          <span v-if="usageState(record) === 'inactive' || record.state === 'Error'">{{ usageText(record) }}</span>
          <a-button v-else size="small" type="link" :aria-label="record.busaddress + ' · ' + $t('label.host.gpu.usage')" @click="$emit('open-usage', record)">
            {{ usageText(record) }}
          </a-button>
        </template>
        <template v-else-if="column.key === 'hostactions'">
          <a-dropdown v-if="hostRowActions(record).length" placement="bottomRight" :trigger="['click']">
            <a-button size="small" :aria-label="record.busaddress + ' · ' + $t('label.actions')"><down-outlined /></a-button>
            <template #overlay>
              <a-menu @click="({ key }) => openHostRowAction(key, record)">
                <MoldMenuItem v-for="action in hostRowActions(record)" :key="action.key" :disabled="action.disabled" :danger="action.danger" :disabled-reason="action.reason ? $t(action.reason) : ''">
                  {{ $t(action.label) }}
                </MoldMenuItem>
              </a-menu>
            </template>
          </a-dropdown>
        </template>
        <template v-else-if="column.key === 'busaddress'">
          <span :style="{ paddingLeft: record.parentgpudeviceid ? '20px' : '0px' }">
            {{ record.busaddress }}
          </span>
        </template>
        <template v-else-if="column.key === 'virtualmachinename'">
          <div style="display: flex; align-items: center; gap: 8px;">
            <Status
              v-if="record.vmstate"
              :text="record.vmstate"
              :displayText="false"
              :vmState="true"
            />
            <div v-if="record.virtualmachinename">
              <router-link
                v-if="record.virtualmachineid"
                :to="{ path: '/vm/' + record.virtualmachineid }"
              >
                {{ record.virtualmachinename }}
              </router-link>
              <span v-else>{{ record.virtualmachinename }}</span>
            </div>
            <span v-else>{{ record.virtualmachinename }}</span>
          </div>
        </template>
        <template v-else-if="column.key === 'gpucardname'">
          <router-link
            v-if="record.gpucardid"
            :to="{ path: '/gpucard/' + record.gpucardid }"
            :title="record.gpucardname"
            class="text-ellipsis"
          >
            {{ record.gpucardname }}
          </router-link>
          <span
            v-else
            :title="record.gpucardname"
            class="text-ellipsis"
          >{{ record.gpucardname }}</span>
        </template>
        <template v-else-if="column.key === 'vgpuprofilename'">
          <span v-if="!(record.children && record.children.length > 0)">
            <router-link
              v-if="record.vgpuprofileid"
              :to="{ path: '/vgpuprofile/' + record.vgpuprofileid }"
              :title="record.vgpuprofilename"
              class="text-ellipsis"
            >
              {{ record.vgpuprofilename }}
            </router-link>
            <span
              v-else
              :title="record.vgpuprofilename"
              class="text-ellipsis"
            >{{ record.vgpuprofilename }}</span>
          </span>
          <span v-else></span>
        </template>
        <template v-else-if="column.key === 'hostname'">
          <router-link
            v-if="record.hostid"
            :to="{ path: '/host/' + record.hostid }"
            :title="record.hostname"
            class="text-ellipsis"
          >
            {{ record.hostname }}
          </router-link>
          <span
            v-else
            :title="record.hostname"
            class="text-ellipsis"
          >{{ record.hostname }}</span>
        </template>
        <template v-else-if="column.key === 'managedstate'">
          <Status
            v-if="!record.children || record.children.length === 0"
            :text="record.managedstate"
            :displayText="true"
          />
          <span v-else></span>
        </template>
        <template v-else-if="column.key === 'state'">
          <Status
            v-if="!record.children || record.children.length === 0"
            :text="record.state"
            :displayText="true"
          />
          <span v-else></span>
          <a-button
            v-if="resourceType === 'Host' && record.state === 'Error' && gpuActionAllowed('discoverGpuDevices') && gpuActionAllowed('getHostGpuCapabilities')"
            size="small"
            type="link"
            @click.stop="$emit('inspect-gpu', record.busaddress)">
            {{ $t('label.gpu.registration.inspect') }}
          </a-button>
        </template>
        <template v-else-if="column.key === 'actions'">
          <a-space v-if="!record.children || record.children.length === 0">
            <!-- Manage/Unmanage Action -->
            <a-popconfirm
              v-if="gpuActionAllowed('manageGpuDevice') && record.managedstate && record.managedstate.toLowerCase() === 'unmanaged'"
              :title="$t('message.confirm.manage.gpu.devices')"
              @confirm="manageGpuDevice(record)"
              :ok-text="$t('label.ok')"
              :cancel-text="$t('label.cancel')"
            >
              <a-tooltip :title="$t('label.gpu.devices.manage')">
                <a-button
                  :aria-label="$t('label.gpu.devices.manage')"
                  type="primary"
                  size="small"
                  shape="circle"
                >
                  <template #icon><play-circle-outlined /></template>
                </a-button>
              </a-tooltip>
            </a-popconfirm>
            <a-popconfirm
              v-else-if="gpuActionAllowed('unmanageGpuDevice') && record.managedstate && record.managedstate.toLowerCase() === 'managed'"
              :title="$t('message.confirm.unmanage.gpu.devices')"
              @confirm="unmanageGpuDevice(record)"
              :ok-text="$t('label.ok')"
              :cancel-text="$t('label.cancel')"
            >
              <a-tooltip :title="$t('label.gpu.devices.unmanage')">
                <a-button
                  :aria-label="$t('label.gpu.devices.unmanage')"
                  size="small"
                  shape="circle"
                >
                  <template #icon><pause-circle-outlined /></template>
                </a-button>
              </a-tooltip>
            </a-popconfirm>

            <!-- Edit Action -->
            <a-tooltip v-if="gpuActionAllowed('updateGpuDevice')" :title="$t('label.edit')">
              <a-button
                  :aria-label="$t('label.edit')"
                type="primary"
                size="small"
                shape="circle"
                @click="showUpdateGpuDeviceModal(record)"
              >
                <template #icon><edit-outlined /></template>
              </a-button>
            </a-tooltip>

            <!-- Delete Action -->
            <a-popconfirm
              v-if="gpuActionAllowed('deleteGpuDevice')"
              :title="$t('message.confirm.delete.gpu.devices')"
              @confirm="deleteGpuDevice(record)"
              :ok-text="$t('label.ok')"
              :cancel-text="$t('label.cancel')"
            >
              <a-tooltip :title="$t('label.delete')">
                <a-button
                  :aria-label="$t('label.delete')"
                  type="primary"
                  danger
                  size="small"
                  shape="circle"
                >
                  <template #icon><delete-outlined /></template>
                </a-button>
              </a-tooltip>
            </a-popconfirm>
          </a-space>
        </template>
      </template>

      <!-- Custom Filter Dropdown for Column Selection -->
      <template #customFilterDropdown="{ column }">
        <div
          v-if="column.key === 'columnFilter'"
          style="padding: 8px; min-width: 200px;"
        >
          <div style="margin-bottom: 8px; font-weight: 500;">{{ $t('label.select.columns') }}</div>
          <div style="margin-bottom: 8px;">
            <a-space>
              <a-button
                size="small"
                @click="selectAllColumns"
              >
                {{ $t('label.select.all') }}
              </a-button>
              <a-button
                size="small"
                @click="clearAllColumns"
              >
                {{ $t('label.clear.all') }}
              </a-button>
            </a-space>
          </div>
          <div style="max-height: 200px; overflow-y: auto;">
            <div
              v-for="columnKey in columnKeys"
              :key="columnKey"
              style="margin-bottom: 4px;"
            >
              <a-checkbox
                :checked="selectedColumnKeys.includes(columnKey)"
                @change="updateSelectedColumns(columnKey)"
              >
                {{ $t('label.' + String(columnKey).toLowerCase()) }}
              </a-checkbox>
            </div>
          </div>
        </div>
      </template>
    </component>
  </div>

  <mold-dialog
    v-if="rowOperation"
    size="md"
    focus-guard
    form-actions
    :visible="true"
    :title="$t(rowOperation.action.label)"
    @cancel="closeHostRowOperation">
    <a-descriptions :column="1" size="small" bordered>
      <a-descriptions-item :label="$t('label.busaddress')">{{ rowOperation.record.busaddress }}</a-descriptions-item>
    </a-descriptions>
    <p>{{ $t('message.host.gpu.' + rowOperation.action.key) }}</p>
    <a-alert v-if="rowOperationError" show-icon type="error" :message="rowOperationError" />
    <mold-dialog-actions :busy="rowOperationBusy">
      <a-button :disabled="rowOperationBusy" @click="closeHostRowOperation">{{ $t('label.cancel') }}</a-button>
      <a-button type="primary" :danger="rowOperation.action.danger" :loading="rowOperationBusy" @click="runHostRowOperation">
        {{ $t(rowOperation.action.label) }}
      </a-button>
    </mold-dialog-actions>
  </mold-dialog>

  <!-- Update GPU Device Modal -->
  <mold-dialog
    size="md"
    focus-guard
    form-actions
    :visible="updateGpuDeviceModalVisible"
    :title="$t('label.update.gpu.device')"
    @cancel="closeGpuDeviceUpdate">
    <a-form layout="vertical">
      <a-form-item
        v-for="field in updateFormFields"
        :key="field.key"
        :label="field.label"
        :html-for="'gpu-device-update-' + field.key"
        :required="field.required"
      >
        <!-- Input field -->
        <a-input
          v-if="field.type === 'input'"
          :id="'gpu-device-update-' + field.key"
          v-model:value="gpuDeviceForm[field.key]"
          :disabled="editSaving"
          :placeholder="field.placeholder"
        />

        <!-- Select field -->
        <a-select
          v-else-if="field.type === 'select'"
          :id="'gpu-device-update-' + field.key"
          v-model:value="gpuDeviceForm[field.key]"
          :placeholder="field.placeholder"
          :options="getFieldOptions(field.key)"
          :loading="getFieldLoading(field.key)"
          :disabled="editSaving"
          :show-search="field.showSearch"
          :filter-option="filterOption"
          :allow-clear="field.allowClear"
          @change="field.onChange" />
      </a-form-item>
    </a-form>
    <mold-dialog-actions :busy="editSaving">
      <a-button :disabled="editSaving" @click="closeGpuDeviceUpdate">{{ $t('label.cancel') }}</a-button>
      <a-button type="primary" :loading="editSaving" @click="updateGpuDevice">{{ $t('label.save') }}</a-button>
    </mold-dialog-actions>
  </mold-dialog>
</template>

<script>
import MoldMenuItem from '@/components/view/MoldMenuItem'
import { listRefreshMixin } from '@/utils/listRefreshMixin'
import ResourceTableToolbar from '@/components/view/ResourceTableToolbar'
import MoldDialog from '@/components/view/MoldDialog'
import MoldDialogActions from '@/components/view/MoldDialogActions'

import { getAPI, postAPI } from '@/api'
import { genericCompare } from '@/utils/sort.js'
import Status from '@/components/widgets/Status'
import { DownOutlined, ReloadOutlined, EditOutlined, DeleteOutlined, PlayCircleOutlined, PauseCircleOutlined } from '@ant-design/icons-vue'

const keyFor = address => address?.toLowerCase().replace(/^([0-9a-f]{2}:[0-9a-f]{2}\.[0-7])$/, '0000:$1')

const gpuSelectionActions = [
  {
    api: 'manageGpuDevice',
    label: 'label.gpu.devices.manage',
    confirmation: 'message.confirm.manage.gpu.devices',
    success: 'message.success.manage.gpu.devices'
  },
  {
    api: 'unmanageGpuDevice',
    label: 'label.gpu.devices.unmanage',
    confirmation: 'message.confirm.unmanage.gpu.devices',
    success: 'message.success.unmanage.gpu.devices',
    danger: true
  },
  {
    api: 'deleteGpuDevice',
    label: 'label.gpu.devices.delete',
    confirmation: 'message.confirm.delete.selected.gpu.devices',
    success: 'message.success.delete.gpu.devices',
    danger: true
  }
]

export default {
  mixins: [listRefreshMixin(['fetchDevicesData'])],
  name: 'GPUDevicesTab',
  components: {
    MoldMenuItem,
    ResourceTableToolbar,
    MoldDialog,
    MoldDialogActions,
    Status,
    DownOutlined,
    ReloadOutlined,
    EditOutlined,
    DeleteOutlined,
    PlayCircleOutlined,
    PauseCircleOutlined
  },
  emits: ['refresh', 'inspect-gpu', 'host-operation', 'open-usage'],
  props: {
    hostCapabilities: { type: Object, default: () => ({}) },
    hostUsage: { type: Object, default: () => ({}) },
    usageEnabled: Boolean,
    usageFailed: Boolean,
    resource: {
      type: Object,
      required: true
    },
    loading: {
      type: Boolean,
      default: false
    },
    resourceType: {
      type: String,
      required: true,
      default: 'Host'
    }
  },
  data () {
    return {
      columnKeys: ['gpucardname', 'vgpuprofilename', 'managedstate', 'state'],
      selectedColumnKeys: [],
      columns: [],
      items: [],
      expandedRowKeys: [],
      selectedGpuDeviceIds: [],
      rowOperation: null,
      rowOperationBusy: false,
      rowOperationError: '',
      updateGpuDeviceModalVisible: false,
      editSaving: false,
      editRevision: 0,
      profileRevision: 0,
      selectedGpuDevice: null,
      gpuDeviceForm: {},
      gpuCards: [],
      vgpuProfiles: [],
      parentGpuDevices: [],
      loadingGpuCards: false,
      loadingVgpuProfiles: false,
      loadingParentDevices: false,
      updateApiParams: {},
      updateFormFields: []
    }
  },
  computed: {
    hasSelectedDevices () {
      return this.selectedGpuDeviceIds.length > 0
    },
    selectionActions () {
      return this.isAdmin ? gpuSelectionActions.filter(action => this.gpuActionAllowed(action.api)) : []
    },
    isAdmin () {
      return this.$store.getters.userInfo.roletype === 'Admin'
    }
  },
  created () {
    this.fetchUpdateApiParams()
    this.selectedColumnKeys = this.columnKeys
    if (this.resourceType === 'VirtualMachine') {
      // For VMs: GPU card, GPU profile, BUS ID/uuid, VRAM/metadata, Host (admin only)
      this.columnKeys = ['gpucardname', 'vgpuprofilename']
      if (this.$store.getters.userInfo.roletype === 'Admin') {
        this.columnKeys.push('hostname', 'busaddress', 'managedstate', 'state')
      }
    } else {
      // For other resource types (like Host)
      this.columnKeys = ['busaddress', 'gpucardname', 'vgpuprofilename', 'managedstate', 'state', 'virtualmachinename']
    }
    this.selectedColumnKeys = this.columnKeys
    this.updateColumns()
    this.fetchDevicesData()
  },
  watch: {
    usageEnabled () { this.updateColumns() },
    resource: {
      handler (resource, previous) {
        if (this.resourceType === 'Host' && resource.id !== previous?.id) {
          this.selectedGpuDeviceIds = []
          this.items = []
          this.rowOperation = null
          this.closeGpuDeviceUpdate()
        }
        this.fetchDevicesData()
      }
    }
  },
  methods: {
    isVirtualGpu (record) {
      return !!record.parentgpudeviceid || String(record.type || record.gpudevicetype).toUpperCase() === 'MDEV'
    },
    physicalGpu (record) {
      if (this.isVirtualGpu(record)) return undefined
      return this.hostCapabilities.devices?.find(device => keyFor(device.address) === keyFor(record.busaddress))
    },
    gpuBootText (record) {
      const policy = this.hostCapabilities.boot_policy
      const address = keyFor(record.busaddress)
      if (['conflict', 'failed'].includes(policy.state)) return this.$t('label.host.gpu.boot.' + policy.state)
      if (!this.physicalGpu(record)?.can_enable_sriov) return this.$t('label.host.gpu.boot.unsupported')
      if (!policy.targets?.includes(address)) {
        return this.$t('label.host.gpu.boot.' + (policy.state === 'configured' ? 'excluded' : policy.state))
      }
      return this.$t('label.host.gpu.boot.' + (policy.boot?.devices?.[address]?.result || 'unknown'))
    },
    protectedDevice (record) {
      return !!record.virtualmachineid || record.state === 'Allocated' ||
        !!record.children?.some(child => this.protectedDevice(child))
    },
    hostRowActions (record) {
      const actions = []
      const physical = this.physicalGpu(record)
      const reserved = this.protectedDevice(record)
      const reason = reserved ? 'message.host.gpu.operation.assigned' : undefined
      const canPartition = this.gpuActionAllowed('manageHostGpuPartition')
      if (physical && this.gpuActionAllowed('getHostGpuCapabilities')) {
        actions.push({ key: 'capacity', label: 'label.host.gpu.capacity.summary' })
        if (canPartition && physical.can_enable_sriov && !physical.sriov_enabled) {
          actions.push({ key: 'prepare', label: 'label.gpu.partition.prepare', disabled: reserved, reason })
        }
        if (canPartition) {
          actions.push({ key: 'create', label: 'label.gpu.partition.create' })
          if (physical.sriov_total && this.hostCapabilities.boot_policy) {
            actions.push({ key: 'boot', label: 'label.host.gpu.boot.action' })
          }
        }
      }
      if (this.gpuActionAllowed('updateGpuDevice')) {
        actions.push({ key: 'updateGpuDevice', label: 'label.host.gpu.edit', disabled: reserved, reason })
      }
      if (this.isVirtualGpu(record) || !record.children?.length) {
        const change = record.managedstate === 'Managed' ? 'unmanageGpuDevice' : 'manageGpuDevice'
        if (record.managedstate && this.gpuActionAllowed(change)) {
          actions.push({ key: change, label: 'label.host.gpu.' + change, disabled: reserved, reason })
        }
        if (this.gpuActionAllowed('deleteGpuDevice')) {
          actions.push({ key: 'deleteGpuDevice', label: 'label.host.gpu.deleteGpuDevice', disabled: reserved, reason, danger: true })
        }
      }
      if (canPartition && this.hostCapabilities.managed_partitions?.some(device => keyFor(device.identifier) === keyFor(record.busaddress))) {
        actions.push({ key: 'remove', label: 'label.gpu.partition.remove', disabled: reserved || record.state !== 'Free', reason, danger: true })
      }
      return actions
    },
    openHostRowAction (key, record) {
      const action = this.hostRowActions(record).find(item => item.key === key)
      if (!action || action.disabled) return
      if (['capacity', 'prepare', 'create', 'remove', 'boot'].includes(key)) {
        this.$emit('host-operation', key, record)
      } else if (key === 'updateGpuDevice') {
        this.showUpdateGpuDeviceModal(record)
      } else {
        this.rowOperation = { action, record, hostid: this.resource.id }
      }
    },
    closeHostRowOperation () {
      if (!this.rowOperationBusy) {
        this.rowOperation = null
        this.rowOperationError = ''
      }
    },
    async runHostRowOperation () {
      if (this.rowOperationBusy || !this.rowOperation || this.rowOperation.hostid !== this.resource.id) return
      const { action, record, hostid } = this.rowOperation
      if (!this.gpuActionAllowed(action.key)) return
      this.rowOperationBusy = true
      this.rowOperationError = ''
      try {
        const request = action.key === 'deleteGpuDevice' ? postAPI : getAPI
        await request(action.key, { ids: record.id }, { preserveOnFailure: true })
        if (this.resource.id === hostid) {
          this.rowOperation = null
          this.$notification.success({ message: this.$t('label.success') })
          this.refresh()
        }
      } catch (error) {
        if (this.resource.id === hostid) {
          this.rowOperationError = this.$t('message.gpu.partition.failed')
          this.$notifyError(error)
        }
      } finally {
        this.rowOperationBusy = false
      }
    },
    usageState (record) {
      if (record.state === 'Error') return 'unavailable'
      const reading = this.hostUsage[record.id]
      if (this.usageFailed && reading?.status !== 'inactive') return reading?.metrics ? 'stale' : 'failed'
      if (reading?.status === 'available' && !Number.isFinite(reading.metrics?.utilizationPercent)) {
        return reading.metrics?.utilizationStatus || 'pending'
      }
      return reading?.status || (this.isVirtualGpu(record) && !record.virtualmachineid ? 'inactive' : 'pending')
    },
    usageText (record) {
      const status = this.usageState(record)
      if (status === 'available') return this.hostUsage[record.id].metrics.utilizationPercent + '%'
      if (status === 'inactive' && record.virtualmachineid) return this.$t('label.host.gpu.usage.not.running')
      return this.$t('label.host.gpu.usage.' + status)
    },
    gpuActionAllowed (api) {
      return this.resourceType !== 'Host' || Boolean(this.$store.getters.apis?.[api])
    },
    fetchDevicesData () {
      const listRequest = this.listRequestToken('fetchDevicesData')
      if (!this.resource.id) {
        return
      }
      // Reset expanded keys when fetching new data

      const params = {}
      if (this.resourceType === 'Host') {
        params.hostid = this.resource.id
      } else if (this.resourceType === 'VirtualMachine') {
        params.virtualmachineid = this.resource.id
      }
      return getAPI('listGpuDevices', params).then(json => {
        if (!this.isListRequestCurrent('fetchDevicesData', listRequest)) return
        const previousParents = new Set(this.items.filter(row => row.children?.length).map(row => row.id))
        const previousExpanded = new Set(this.expandedRowKeys)
        const devices = json?.listgpudevicesresponse?.gpudevice || []
        this.items = this.buildGpuTree(devices)
        if (this.resourceType === 'Host') {
          this.expandedRowKeys = this.expandedRowKeys.filter(id => !previousParents.has(id) || previousExpanded.has(id))
        }
        const deviceIds = new Set(devices.map(device => device.id))
        this.selectedGpuDeviceIds = this.selectedGpuDeviceIds.filter(id => deviceIds.has(id))
      }).catch(error => {
        if (!this.isListRequestCurrent('fetchDevicesData', listRequest)) return
        listRequest.failed = true
        this.listRefreshFailed = true
        if (listRequest.loaded) return

        this.$notifyError(error)
      })
    },
    buildGpuTree (devices) {
      // Separate parent devices and vGPUs
      const parentDevices = []
      const vgpuDevices = []
      for (const device of devices) {
        if (device.parentgpudeviceid) {
          vgpuDevices.push(device)
        } else {
          parentDevices.push(device)
        }
      }

      // Sort parent devices by busaddress
      parentDevices.sort((a, b) => {
        const busAddressA = a.busaddress || ''
        const busAddressB = b.busaddress || ''
        return busAddressA.localeCompare(busAddressB)
      })

      // Group vGPUs by their parent ID
      const vgpusByParent = {}
      vgpuDevices.forEach(vgpu => {
        const parentId = vgpu.parentgpudeviceid
        if (!vgpusByParent[parentId]) {
          vgpusByParent[parentId] = []
        }
        vgpusByParent[parentId].push(vgpu)
      })

      // Sort vGPUs within each parent group by busaddress
      Object.keys(vgpusByParent).forEach(parentId => {
        vgpusByParent[parentId].sort((a, b) => {
          const busA = a.busaddress || ''
          const busB = b.busaddress || ''
          return busA.localeCompare(busB, undefined, { numeric: true })
        })
      })

      // Build tree structure and collect parent IDs that have children
      const expandedKeys = []
      const treeData = parentDevices.map(parent => {
        const children = vgpusByParent[parent.id] || []
        if (children.length > 0) {
          expandedKeys.push(parent.id)
          return {
            ...parent,
            children: children
          }
        }
        return parent
      })

      // Set expanded row keys for all parents with children
      this.expandedRowKeys = expandedKeys

      if (treeData.length === 0) {
        // Sort standalone vGPU devices by busaddress
        return vgpuDevices.sort((a, b) => {
          const busA = a.busaddress || ''
          const busB = b.busaddress || ''
          return busA.localeCompare(busB, undefined, { numeric: true })
        })
      }

      if (this.resourceType === 'Host') {
        const parents = new Set(parentDevices.map(device => device.id))
        treeData.push(...vgpuDevices.filter(device => !parents.has(device.parentgpudeviceid)))
      }
      return treeData
    },
    confirmSelectionAction ({ key }) {
      const action = this.selectionActions.find(action => action.api === key)
      const hostId = this.resource.id
      const deviceIds = [...this.selectedGpuDeviceIds]
      if (!action || !hostId || !deviceIds.length) return

      this.$confirm({
        title: this.$t(action.confirmation, { count: deviceIds.length }),
        okText: this.$t('label.ok'),
        cancelText: this.$t('label.cancel'),
        okType: action.danger ? 'danger' : 'primary',
        afterClose: () => {
          const trigger = this.$refs.selectionActionsTrigger?.$el
          if (trigger && !trigger.disabled) trigger.focus()
        },
        onOk: async () => {
          if (this.resource.id !== hostId || !this.isAdmin || !this.gpuActionAllowed(action.api)) return

          const request = action.api === 'deleteGpuDevice' ? postAPI : getAPI
          try {
            await request(action.api, { ids: deviceIds.join(',') }, { preserveOnFailure: true })
            if (this.resource.id !== hostId) return
            this.$notification.success({
              message: this.$t('label.success'),
              description: this.$t(action.success, { count: deviceIds.length })
            })
            this.selectedGpuDeviceIds = this.selectedGpuDeviceIds.filter(id => !deviceIds.includes(id))
            this.refresh()
          } catch (error) {
            this.$notifyError(error)
          }
        }
      })
    },
    updateSelectedColumns (key) {
      if (this.selectedColumnKeys.includes(key)) {
        this.selectedColumnKeys = this.selectedColumnKeys.filter(x => x !== key)
      } else {
        this.selectedColumnKeys.push(key)
      }
      this.updateColumns()
    },
    updateColumns () {
      if (this.resourceType === 'Host') {
        this.columns = [
          { key: 'hostdevice', title: this.$t('label.host.gpu.device'), width: 245 },
          { key: 'hoststatus', title: this.$t('label.state'), width: 170 },
          { key: 'virtualmachinename', title: this.$t('label.virtualmachine'), width: 150 }
        ]
        if (this.usageEnabled) this.columns.push({ key: 'hostusage', title: this.$t('label.host.gpu.utilization'), width: 115 })
        if (this.isAdmin) this.columns.push({ key: 'hostactions', title: this.$t('label.actions'), width: 75, fixed: 'right' })
        return
      }
      this.columns = []
      for (var columnKey of this.columnKeys) {
        if (!this.selectedColumnKeys.includes(columnKey)) continue
        this.columns.push({
          key: columnKey,
          title: this.$t('label.' + String(columnKey).toLowerCase()),
          dataIndex: columnKey,
          sorter: (a, b) => { return genericCompare(a[columnKey] || '', b[columnKey] || '') }
        })
      }

      // Add column filter as the last column
      this.columns.push({
        key: 'columnFilter',
        title: null,
        dataIndex: 'columnFilter',
        customFilterDropdown: true,
        onFilter: () => true
      })
    },
    onGpuDeviceSelectionChange (keys) {
      this.selectedGpuDeviceIds = keys
    },
    onExpand (expanded, record) {
      if (expanded) {
        if (!this.expandedRowKeys.includes(record.id)) {
          this.expandedRowKeys.push(record.id)
        }
      } else {
        this.expandedRowKeys = this.expandedRowKeys.filter(key => key !== record.id)
      }
    },
    customRowProps (record) {
      return {
        class: record.parentgpudeviceid ? 'vgpu-row' : 'parent-gpu-row'
      }
    },
    selectAllColumns () {
      this.selectedColumnKeys = this.columnKeys
      this.updateColumns()
    },
    clearAllColumns () {
      this.selectedColumnKeys = []
      this.updateColumns()
    },
    manageGpuDevice (record) {
      getAPI('manageGpuDevice', {
        ids: record.id
      }).then(() => {
        this.$notification.success({
          message: this.$t('label.success'),
          description: this.$t('message.success.manage.gpu.devices')
        })
        this.refresh()
      }).catch(error => {
        this.$notifyError(error)
      })
    },
    unmanageGpuDevice (record) {
      getAPI('unmanageGpuDevice', {
        ids: record.id
      }).then(() => {
        this.$notification.success({
          message: this.$t('label.success'),
          description: this.$t('message.success.unmanage.gpu.devices')
        })
        this.refresh()
      }).catch(error => {
        this.$notifyError(error)
      })
    },
    filterOption (input, option) {
      return String(option?.label || '').toLowerCase().includes(input.toLowerCase())
    },
    fetchUpdateApiParams () {
      this.updateApiParams = this.$getApiParams('updateGpuDevice') || {}
      this.generateUpdateFormFields()
    },
    generateUpdateFormFields () {
      // Generate update form fields
      this.updateFormFields = this.buildFormFieldsFromParams(this.updateApiParams, 'update')
    },
    buildFormFieldsFromParams (apiParams, formType) {
      const fields = []
      const fieldOrder = ['gpucardid', 'vgpuprofileid', 'type', 'parentgpudeviceid']

      fieldOrder.forEach(paramName => {
        if (paramName === 'hostid') return // Skip hostid as it's auto-populated

        const param = apiParams[paramName]
        if (!param) return

        const field = {
          key: paramName,
          label: this.$t(`label.${paramName}`),
          required: param.required,
          placeholder: param.description,
          type: this.getFieldType(paramName, param)
        }

        // Add special configurations for dropdown fields
        if (field.type === 'select') {
          field.showSearch = true
          field.allowClear = true

          if (paramName === 'gpucardid') {
            field.onChange = this.onGpuCardChange
          }
        }

        fields.push(field)
      })

      return fields
    },
    getFieldType (paramName, param) {
      const selectFields = ['gpucardid', 'vgpuprofileid', 'parentgpudeviceid', 'type']
      return selectFields.includes(paramName) ? 'select' : 'input'
    },
    getFieldOptions (paramName) {
      switch (paramName) {
        case 'gpucardid':
          return this.gpuCards.map(card => ({ value: card.id, label: card.name }))
        case 'vgpuprofileid':
          return this.vgpuProfiles.map(profile => ({ value: profile.id, label: profile.name }))
        case 'parentgpudeviceid':
          return this.parentGpuDevices.map(device => ({
            value: device.id,
            label: `${device.gpucardname} - ${device.busaddress}`
          }))
        case 'type':
          return [
            { value: 'PCI', label: 'PCI' },
            { value: 'MDEV', label: 'MDEV' },
            { value: 'VGPUOnly', label: 'VGPUOnly' }
          ]
        default:
          return []
      }
    },
    getFieldLoading (paramName) {
      switch (paramName) {
        case 'gpucardid':
          return this.loadingGpuCards
        case 'vgpuprofileid':
          return this.loadingVgpuProfiles
        case 'parentgpudeviceid':
          return this.loadingParentDevices
        default:
          return false
      }
    },
    onGpuCardChange (gpucardid) {
      // Clear the selected vGPU profile when GPU card changes
      this.gpuDeviceForm.vgpuprofileid = null
      this.vgpuProfiles = []
      // Fetch vGPU profiles for the selected GPU card
      if (gpucardid) {
        this.fetchVgpuProfiles(gpucardid)
      } else {
        this.profileRevision++
        this.loadingVgpuProfiles = false
      }
    },
    fetchGpuCards () {
      const revision = this.editRevision
      this.loadingGpuCards = true
      getAPI('listGpuCards', {}, { preserveOnFailure: true }).then(json => {
        if (revision === this.editRevision) this.gpuCards = json?.listgpucardsresponse?.gpucard || []
      }).catch(error => {
        if (revision === this.editRevision) this.$notifyError(error)
      }).finally(() => {
        if (revision === this.editRevision) this.loadingGpuCards = false
      })
    },
    fetchVgpuProfiles (gpucardid) {
      const revision = ++this.profileRevision
      this.loadingVgpuProfiles = true
      getAPI('listVgpuProfiles', { gpucardid }, { preserveOnFailure: true }).then(json => {
        if (revision === this.profileRevision) this.vgpuProfiles = json?.listvgpuprofilesresponse?.vgpuprofile || []
      }).catch(error => {
        if (revision === this.profileRevision) this.$notifyError(error)
      }).finally(() => {
        if (revision === this.profileRevision) this.loadingVgpuProfiles = false
      })
    },
    fetchParentGpuDevices () {
      const hostid = this.resource.id
      if (!hostid || this.resourceType !== 'Host') return
      const revision = this.editRevision
      this.loadingParentDevices = true
      getAPI('listGpuDevices', { hostid, page: 1, pagesize: 500 }, { preserveOnFailure: true }).then(json => {
        if (revision !== this.editRevision || hostid !== this.resource.id) return
        const devices = json?.listgpudevicesresponse?.gpudevice || []
        this.parentGpuDevices = devices.filter(device => !this.isVirtualGpu(device) && device.id !== this.selectedGpuDevice.id)
      }).catch(error => {
        if (revision === this.editRevision) this.$notifyError(error)
      }).finally(() => {
        if (revision === this.editRevision) this.loadingParentDevices = false
      })
    },
    closeGpuDeviceUpdate () {
      if (this.editSaving) return
      this.updateGpuDeviceModalVisible = false
      this.editRevision++
      this.profileRevision++
      this.loadingGpuCards = false
      this.loadingVgpuProfiles = false
      this.loadingParentDevices = false
    },
    showUpdateGpuDeviceModal (record) {
      this.editRevision++
      this.profileRevision++
      this.selectedGpuDevice = record
      this.gpuCards = []
      this.vgpuProfiles = []
      this.parentGpuDevices = []
      this.gpuDeviceForm = {
        gpucardid: record.gpucardid,
        vgpuprofileid: record.vgpuprofileid,
        type: record.gpudevicetype || record.type,
        numanode: record.numanode,
        parentgpudeviceid: record.parentgpudeviceid
      }
      this.updateGpuDeviceModalVisible = true
      this.fetchGpuCards()
      if (record.gpucardid) this.fetchVgpuProfiles(record.gpucardid)
      this.fetchParentGpuDevices()
    },

    updateGpuDevice () {
      if (this.editSaving || !this.selectedGpuDevice || !this.gpuActionAllowed('updateGpuDevice')) return
      const hostId = this.resource.id
      const params = {
        id: this.selectedGpuDevice.id
      }

      // Add only fields that have values
      if (this.gpuDeviceForm.gpucardid) {
        params.gpucardid = this.gpuDeviceForm.gpucardid
      }
      if (this.gpuDeviceForm.vgpuprofileid) {
        params.vgpuprofileid = this.gpuDeviceForm.vgpuprofileid
      }
      if (this.gpuDeviceForm.type) {
        params.type = this.gpuDeviceForm.type
      }
      if (this.gpuDeviceForm.numanode) {
        params.numanode = this.gpuDeviceForm.numanode
      }
      if (this.gpuDeviceForm.parentgpudeviceid) {
        params.parentgpudeviceid = this.gpuDeviceForm.parentgpudeviceid
      }

      this.editSaving = true
      postAPI('updateGpuDevice', params, { preserveOnFailure: true }).then(() => {
        if (this.resource.id !== hostId) return
        this.$notification.success({
          message: this.$t('label.success'),
          description: this.$t('message.success.update.gpu.device')
        })
        this.editSaving = false
        this.closeGpuDeviceUpdate()
        this.refresh()
      }).catch(error => {
        this.$notifyError(error)
      }).finally(() => {
        this.editSaving = false
      })
    },
    deleteGpuDevice (record) {
      this.deleteGpuDevices([record.id], 'message.success.delete.gpu.devices')
    },
    deleteGpuDevices (deviceIds, successMessageKey) {
      postAPI('deleteGpuDevice', {
        ids: deviceIds.join(',')
      }).then(() => {
        this.$notification.success({
          message: this.$t('label.success'),
          description: this.$t(successMessageKey, { count: deviceIds.length })
        })
        if (deviceIds.length > 1) {
          this.selectedGpuDeviceIds = []
        }
        this.refresh()
      }).catch(error => {
        this.$notifyError(error)
      })
    },
    refresh () {
      this.fetchDevicesData()
      this.$emit('refresh')
    }
  }
}
</script>

<style scoped>
/* Background colors for GPU device types */
:deep(.parent-gpu-row) {
  background-color: #fafafa;
}

:deep(.vgpu-row) {
  background-color: #f0f8ff;
}

:deep(.parent-gpu-row:hover) {
  background-color: #f5f5f5 !important;
}

:deep(.vgpu-row:hover) {
  background-color: #e6f4ff !important;
}

.host-gpu-device-meta {
  display: block;
  overflow-wrap: anywhere;
  color: var(--ui-text-secondary);
}

.host-gpu-devices :deep(.parent-gpu-row > td) {
  background: var(--ui-bg-surface);
}

.host-gpu-devices :deep(.vgpu-row > td) {
  background: var(--ui-bg-elevated);
}

.host-gpu-devices :deep(.ant-table-row:hover > td) {
  background: var(--ui-bg-hover);
}

/* Text truncation for long names */
:deep(.ant-table-tbody .ant-table-cell) {
  max-width: 200px;
}

:deep(.ant-table-tbody .ant-table-cell:has([data-column="gpucardname"]),
  .ant-table-tbody .ant-table-cell:has([data-column="vgpuprofilename"]),
  .ant-table-tbody .ant-table-cell:has([data-column="hostname"])) {
  max-width: 150px;
}

.text-ellipsis {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 100%;
  display: inline-block;
}
</style>
