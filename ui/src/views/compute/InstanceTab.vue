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
  <a-spin :spinning="loading" :wrapper-class-name="viewportScroll ? 'vm-tabs-viewport' : undefined">
    <a-tabs
      ref="vmTabs"
      class="resource-detail-tabset"
      :class="{ 'workspace-tabset': viewportScroll }"
      v-scroll-activity="viewportScroll && { selector: '.ant-tabs-content-holder', label: $t('label.details') }"
      :tabPosition="resourceTabPosition"
      :activeKey="visibleCurrentTab"
      :animated="false"
      @change="handleChangeTab">
      <a-tab-pane :tab="$t('label.details')" key="details">
        <FtPlannedPower v-if="visibleCurrentTab === 'details' && resource.ftctlprotected" ribbon :resource="resource" :show-ft="showFtTab" @tab="handleChangeTab" />
        <KubernetesNodeNotice :resource="resource" />
        <HostClockPanel v-if="visibleCurrentTab === 'details'" :resource="resource" />
        <VmObservation v-if="$route.meta?.name === 'vm'" :resource="resource" :read-failed="readFailed" @tab="handleChangeTab" />
        <a-alert v-if="vm.qemuagentversion === 'Not Installed'" :message="$t('message.alert.qemuagentversion')" type="error" show-icon class="vm-summary-notice" />
        <a-alert v-if="protectionLookupFailed" type="warning" show-icon class="protection-tab-notice">
          <template #message>{{ $t('message.vm.protection.lookup.failed') }}</template>
          <template #description>
            <a-button size="small" :loading="protectionLookupPending" @click="refreshProtectionTabs"><template #icon><reload-outlined /></template>{{ $t('label.refresh') }}</a-button>
          </template>
        </a-alert>
        <a-alert
          v-else-if="(currentTab === 'ftctl' && ftEligibility === 'pending') || (currentTab === 'drplans' && drEligibility === 'pending')"
          type="info"
          show-icon
          class="protection-tab-notice"
          :message="$t('message.vm.protection.lookup.pending')" />
        <DetailsTab :resource="dataResource" :loading="loading" />
      </a-tab-pane>
      <a-tab-pane
        :tab="$t('label.vm.ip.configuration')"
        key="guestnetwork"
        v-if="resource.hypervisor === 'KVM' && 'getVirtualMachineGuestNetworkState' in $store.getters.apis">
        <GuestNetworkTab :resource="vm"/>
      </a-tab-pane>
      <a-tab-pane v-if="'listVirtualMachinesUsageHistory' in $store.getters.apis" :tab="$t('label.metrics')" key="stats">
        <StatsTab :resource="resource"/>
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.vmprocess.tab')" key="processes" v-if="resource.hypervisor === 'KVM' && 'getVirtualMachineProcessCapabilities' in $store.getters.apis && 'listVirtualMachineProcesses' in $store.getters.apis">
        <VmProcessesTab :resource="vm" :active="visibleCurrentTab === 'processes'" @open-iso="handleChangeTab('cdrom')" />
      </a-tab-pane>
      <a-tab-pane
        :tab="$t('label.schedules')"
        key="schedules"
        v-if="'listResourceSchedule' in $store.getters.apis && !dataResource.autoscalevmgroupid"
      >
        <VmSchedulesTab
          :resource="vm"
          :loading="loading"/>
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.iso')" key="cdrom" v-if="'listIsos' in $store.getters.apis && vm.hypervisor !== 'External'">
        <VmIsoTab :resource="vm" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.volumes')" key="volumes" v-if="'listVolumes' in $store.getters.apis">
        <VmVolumesTab :resource="vm" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.nics')" key="nics" v-if="'listNics' in $store.getters.apis">
        <NicsTab :resource="vm"/>
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.securitygroups')" key="securitygroups" v-if="(dataResource.securitygroup && dataResource.securitygroup.length > 0) || ($store.getters.showSecurityGroups && securityGroupNetworkProviderUseThisVM)">
        <div v-if="canManageVmSecurityGroups" class="security-group-toolbar">
          <a-tooltip :title="vm.state !== 'Stopped' ? $t('message.vm.security.groups.stop') : undefined">
            <span>
              <a-button
                type="primary"
                :disabled="vm.state !== 'Stopped'"
                :loading="loading"
                @click="showUpdateSGModal">
                <template #icon><edit-outlined /></template> {{ $t('label.action.update.security.groups') }}
              </a-button>
            </span>
          </a-tooltip>
        </div>
        <ListResourceTable
          detail-tab
          apiName="listSecurityGroups"
          :params="{virtualmachineid: dataResource.id}"
          :items="dataResource.securitygroup"
          :columns="['name', 'description']"
          :routerlinks="(record) => { return { name: '/securitygroups/' + record.id } }"
          :showSearch="false"/>
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.settings')" key="settings">
        <VmSettingsTab :resource="dataResource" :active="currentTab === 'settings'" />
      </a-tab-pane>
      <a-tab-pane
        :tab="$t('label.listhostdevices')"
        key="hostdevices"
      >
        <VmDevicesTab :resource="vm" :active="currentTab === 'hostdevices'" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.gpu')" key="gpu" v-if="showGpuTab">
        <VmGpuTab :resource="vm" :active="visibleCurrentTab === 'gpu'" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.vm.snapshots')" key="vmsnapshots" v-if="'listVMSnapshot' in $store.getters.apis">
        <VmSnapshotsTab :resource="vm" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.backup')" key="backups" v-if="'listBackups' in $store.getters.apis">
        <a-alert v-if="vm.backupblockedreason" type="warning" show-icon :message="$t('message.backup.snapshot.backup.blocked')" style="margin-bottom: 16px" />
        <VmBackupsTab :resource="vm" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.ftctl.fault.protection')" key="ftctl" v-if="showFtTab">
        <FtctlTab v-if="visibleCurrentTab === 'ftctl'" :resource="vm" :loading="loading" @keep-current-tab="keepCurrentTab" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.dr.vm.protection.status')" key="drplans" v-if="showDrTab">
        <DrPlanVmTab
          v-if="visibleCurrentTab === 'drplans'"
          :view="drView"
          :loading="drEligibility === 'pending'"
          :loadError="drEligibility === 'error'"
          @refresh="refreshProtectionTabs" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.events')" key="events" v-if="'listEvents' in $store.getters.apis">
        <events-tab :resource="dataResource" resourceType="VirtualMachine" :loading="loading" />
      </a-tab-pane>
      <a-tab-pane :tab="$t('label.annotations')" key="comments" v-if="'listAnnotations' in $store.getters.apis">
        <AnnotationsTab
          :resource="vm"
          :items="annotations">
        </AnnotationsTab>
      </a-tab-pane>
    </a-tabs>

    <a-modal
      v-if="showUpdateSecurityGroupsModal"
      :visible="true"
      :title="$t('label.action.update.security.groups')"
      :maskClosable="false"
      :closable="!savingSecurityGroups"
      :confirmLoading="savingSecurityGroups"
      :okButtonProps="{ disabled: !securityGroupOptionsReady || !canManageVmSecurityGroups || vm.state !== 'Stopped' }"
      :cancelButtonProps="{ disabled: savingSecurityGroups }"
      @ok="updateSecurityGroups"
      @cancel="closeModals">
      <security-group-selection
        :zoneId="vm.zoneid"
        :value="securitygroupids"
        :loading="savingSecurityGroups"
        :domainId="vmSecurityGroupOwner.domainid"
        :account="vmSecurityGroupOwner.account"
        :projectId="vmSecurityGroupOwner.projectid"
        require-owner
        @options-ready="securityGroupOptionsReady = $event"
        @select-security-group-item="updateSecurityGroupsSelection" />
    </a-modal>

  </a-spin>
</template>

<script>
import scrollActivity from '@/utils/scrollActivity'
import KubernetesNodeNotice from '@/views/compute/KubernetesNodeNotice'

import FtPlannedPower from './FtPlannedPower.vue'
import { getAPI, postAPI } from '@/api'
import { mixinDevice } from '@/utils/mixin.js'
import ResourceLayout from '@/layouts/ResourceLayout'
import DetailsTab from '@/components/view/DetailsTab'
import StatsTab from '@/components/view/StatsTab'
import EventsTab from '@/components/view/EventsTab'
import HostClockPanel from './HostClockPanel.vue'
import VmSettingsTab from '@/views/compute/VmSettingsTab.vue'
import NicsTab from '@/views/compute/VmNicsTab.vue'
import GuestNetworkTab from '@/views/compute/GuestNetworkTab'
import VmSchedulesTab from '@/views/compute/VmSchedulesTab.vue'
import ListResourceTable from '@/components/view/ListResourceTable'
import ResourceIcon from '@/components/view/ResourceIcon'
import AnnotationsTab from '@/components/view/AnnotationsTab'
import VmDevicesTab from '@/views/compute/VmDevicesTab.vue'
import VmIsoTab from '@/views/compute/VmIsoTab.vue'
import VmVolumesTab from '@/views/compute/VmVolumesTab.vue'
import SecurityGroupSelection from '@views/compute/wizard/SecurityGroupSelection'
import DrPlanVmTab from '@/views/compute/dr/DrPlanVmTab.vue'
import VmGpuTab from '@/views/compute/VmGpuTab.vue'
import FtctlTab from '@/views/compute/FtctlTab.vue'
import VmBackupsTab from '@/views/compute/VmBackupsTab.vue'
import VmSnapshotsTab from '@/views/compute/VmSnapshotsTab.vue'
import VmProcessesTab from '@/views/compute/VmProcessesTab.vue'
import VmObservation from '@/views/compute/VmObservation.vue'
import vmProtectionTabs from '@/utils/vmProtectionTabs'

export default {
  name: 'InstanceTab',
  directives: { scrollActivity },
  components: {
    FtPlannedPower,
    KubernetesNodeNotice,
    VmObservation,
    VmDevicesTab,
    ResourceLayout,
    DetailsTab,
    StatsTab,
    EventsTab,
    VmSettingsTab,
    HostClockPanel,
    NicsTab,
    GuestNetworkTab,
    DrPlanVmTab,
    VmGpuTab,
    FtctlTab,
    VmSnapshotsTab,
    VmProcessesTab,
    VmBackupsTab,
    VmSchedulesTab,
    ListResourceTable,
    SecurityGroupSelection,
    ResourceIcon,
    AnnotationsTab,
    VmVolumesTab,
    VmIsoTab
  },
  mixins: [mixinDevice, vmProtectionTabs],
  props: {
    readFailed: Boolean,
    viewportScroll: { type: Boolean, default: false },
    resource: {
      type: Object,
      required: true
    },
    loading: {
      type: Boolean,
      default: false
    }
  },
  inject: ['parentFetchData'],
  data () {
    return {
      vm: {},
      detectedGpuVm: null,
      gpuDiscoveryRequest: 0,
      totalStorage: 0,
      listRefreshDisposed: false,
      currentTab: this.resolveCurrentTabFromRoute(),
      showUpdateSecurityGroupsModal: false,
      diskOfferings: [],
      annotations: [],
      dataResource: {},
      editeNic: '',
      editNicLinkStat: '',
      securitygroupids: [],
      securityGroupOptionsReady: false,
      savingSecurityGroups: false,
      securityGroupFetchVersion: 0,
      securityGroupNetworkProviderUseThisVM: false

    }
  },
  created () {
    this.dataResource = this.resource
    this.vm = this.dataResource
    this.fetchData()
    this.fetchSecurityGroupSupport()
    this.detectVmGpu()
    window.addEventListener('popstate', this.setCurrentTab)
  },
  watch: {
    visibleCurrentTab: {
      flush: 'post',
      handler () {
        if (this.viewportScroll) {
          const viewport = this.$refs.vmTabs?.$el?.querySelector('.ant-tabs-content-holder')
          if (viewport) viewport.scrollTop = 0
        }
      }
    },
    resource: {
      deep: true,
      handler (newData, oldData) {
        if (newData !== oldData) {
          const oldHostId = this.dataResource?.hostid
          const oldState = this.dataResource?.state
          const newHostId = newData?.hostid
          const newState = newData?.state

          this.dataResource = newData
          this.vm = this.dataResource

          // 호스트가 변경되었거나, VM 상태가 변경되면 디바이스 캐시 초기화
          if (oldHostId !== newHostId || oldState !== newState) {
            // 디바이스 탭이 열려있으면 즉시 새로고침
            if (this.currentTab === 'hostdevices') {
              this.fetchData()
            }
          }
        }
      }
    },
    'vm.id' () { this.detectVmGpu() },
    vmSecurityGroupScope () {
      this.showUpdateSecurityGroupsModal = false
      this.securityGroupOptionsReady = false
      this.savingSecurityGroups = false
      this.fetchSecurityGroupSupport()
    },
    '$route.fullPath': function () {
      this.setCurrentTab()
    }
  },
  beforeUnmount () {
    this.listRefreshDisposed = true
    this.gpuDiscoveryRequest++
    window.removeEventListener('popstate', this.setCurrentTab)
  },
  mounted () {
    this.setCurrentTab()
  },
  computed: {
    showGpuTab () {
      return !!this.$store.getters.apis?.listGpuDevices && (
        Boolean(this.vm.gpucardname || this.vm.vgpuprofilename || this.vm.gpucount > 0) || this.detectedGpuVm === this.vm.id)
    },
    vmSecurityGroupOwner () {
      if (this.vm.projectid) return { projectid: this.vm.projectid }
      if (!this.vm.account || !this.vm.domainid) return {}
      return { account: this.vm.account, domainid: this.vm.domainid }
    },
    vmSecurityGroupNetworks () {
      return [...new Set((this.vm.nic || []).map(nic => nic.networkid).filter(Boolean))]
    },
    vmSecurityGroupScope () {
      return JSON.stringify([this.vm.id, this.vmSecurityGroupOwner, this.vmSecurityGroupNetworks])
    },
    canManageVmSecurityGroups () {
      const apis = this.$store.getters.apis || {}
      return !!this.vm.id && this.vm.hypervisor !== 'VMware' && !!Object.keys(this.vmSecurityGroupOwner).length &&
        this.securityGroupNetworkProviderUseThisVM && 'listSecurityGroups' in apis && 'updateVirtualMachine' in apis
    },
    attachedIsos () {
      if (this.vm.isos && this.vm.isos.length > 0) {
        return [...this.vm.isos].sort((a, b) => (a.deviceseq || 0) - (b.deviceseq || 0))
      }
      if (this.vm.isoid) {
        return [{
          id: this.vm.isoid,
          name: this.vm.isoname,
          displaytext: this.vm.isodisplaytext,
          deviceseq: 3
        }]
      }
      return []
    }
  },
  methods: {
    async detectVmGpu () {
      const id = this.vm.id
      const request = ++this.gpuDiscoveryRequest
      this.detectedGpuVm = null
      if (!id || this.showGpuTab || !this.$store.getters.apis?.listGpuDevices) return
      try {
        const response = await getAPI('listGpuDevices', { virtualmachineid: id, page: 1, pagesize: 1 }, { preserveOnFailure: true })
        if (request === this.gpuDiscoveryRequest && response.listgpudevicesresponse?.gpudevice?.length) {
          this.detectedGpuVm = id
        }
      } catch { /* Keep GPU visibility based on the VM configuration if the probe fails. */ }
    },
    // 디바이스 이름을 포맷팅하여 괄호 안의 내용을 줄바꿈으로 표시
    formatDeviceName (deviceName) {
      if (!deviceName) return ''

      // 괄호가 있는 경우 줄바꿈으로 분리
      const match = deviceName.match(/^(.+?)\s*\((.+?)\)$/)
      if (match) {
        const [, mainName, bracketContent] = match
        const result = `${mainName.trim()}\n(${bracketContent})`
        return result
      }

      return deviceName
    },
    formatHostDevicesText (text) {
      if (!text) {
        return ''
      }

      let formattedText = String(text)
      formattedText = formattedText.replace(/(^|\s)USE:\s*/g, '$1TRANSPORT: ')

      formattedText = formattedText.replace(/\s+SIZE:/g, '\nSIZE:')
      formattedText = formattedText.replace(/\s+HAS_PARTITIONS:/g, '\nHAS_PARTITIONS:')
      formattedText = formattedText.replace(/\s+SCSI_ADDRESS:/g, '\nSCSI_ADDRESS:')
      formattedText = formattedText.replace(/\s+SCSI\s+Address:/g, '\nSCSI Address:')
      formattedText = formattedText.replace(/\s+Type:/g, '\nType:')
      formattedText = formattedText.replace(/\s+Vendor:/g, '\nVendor:')
      formattedText = formattedText.replace(/\s+Model:/gi, '\nModel:')
      formattedText = formattedText.replace(/\s+Revision:/gi, '\nRevision:')
      formattedText = formattedText.replace(/\s+Device:/gi, '\nDevice:')
      formattedText = formattedText.replace(/\s+BY_ID:/g, '\nBY_ID:')
      formattedText = formattedText.replace(/\s+TRANSPORT:/g, '\nTRANSPORT:')
      formattedText = formattedText.replace(/\s+파티션\s+없음/g, '\n파티션 없음')
      formattedText = formattedText.replace(/\s+파티션\s+있음/g, '\n파티션 있음')
      formattedText = formattedText.replace(/\s+WWNN:/g, '\nWWNN:')
      formattedText = formattedText.replace(/\s+WWPN:/g, '\nWWPN:')
      formattedText = formattedText.replace(/\s+Fabric\s+WWN:/g, '\nFabric WWN:')
      formattedText = formattedText.replace(/\s+Max\s+vPorts:/g, '\nMax vPorts:')
      formattedText = formattedText.replace(/\s+ID\s+/g, '\nID ')

      formattedText = formattedText.replace(/(Revision:\s+[^\s\n]+)( +)(?=\S)/gi, '$1\n$2')

      formattedText = formattedText.replace(/HAS_PARTITIONS:\s*false/gi, '')
      formattedText = formattedText.replace(/HAS_PARTITIONS:\s*true/gi, this.$t('label.has.partitions'))

      formattedText = formattedText.replace(/USAGE_STATUS:\s*사용안함/gi, '사용안함')
      formattedText = formattedText.replace(/USAGE_STATUS:\s*사용중/gi, '사용중')

      formattedText = formattedText.replace(/IN_USE:\s*false/gi, this.$t('label.not.in.use'))
      formattedText = formattedText.replace(/IN_USE:\s*true/gi, this.$t('label.in.use'))

      formattedText = formattedText.replace(/(?:\r\n|\r|\n)/g, '<br/>')

      return formattedText
    },
    formatScsiHostDevicesText (text) {
      if (!text) {
        return ''
      }
      const withoutDevice = String(text).replace(/\s*Device:\s*\S+/gi, '')
      return this.formatHostDevicesText(withoutDevice)
    },
    slotLabel (deviceseq) {
      // 3 -> hdc, 4 -> hdd, ... matches LibvirtVMDef.getDevLabel for the IDE bus on KVM.
      if (typeof deviceseq !== 'number') return ''
      return 'hd' + String.fromCharCode('a'.charCodeAt(0) + deviceseq - 1)
    },
    setCurrentTab () {
      if (this.$route?.path !== '/vm/' + this.resource?.id) return
      const routeTab = this.resolveCurrentTabFromRoute()
      if (this.currentTab !== routeTab) {
        this.currentTab = routeTab
      }
      this.normalizeProtectionTab()
    },
    resolveCurrentTabFromRoute () {
      let tab = null
      if (this.$route?.query?.tab) {
        tab = this.$route.query.tab
      }
      if (typeof window !== 'undefined' && window.location?.hash?.split('?')[0] === '#' + this.$route?.path) {
        const queryString = window.location.hash.split('?')[1] || ''
        tab = new URLSearchParams(queryString).get('tab')
      }
      if (tab === 'disasterrecoverycluster') {
        return 'drplans'
      }
      if (tab === 'events' && !this.$store.getters.apis?.listEvents) return 'details'
      if (tab === 'comments' && !this.$store.getters.apis?.listAnnotations) return 'details'
      if (tab === 'stats' && !('listVirtualMachinesUsageHistory' in this.$store.getters.apis)) return 'details'
      return tab || 'details'
    },
    async fetchData () {
      if (!this.vm || !this.vm.id) {
        return
      }
      const annotationEntityId = this.dataResource.id
      if (this.$store.getters.apis?.listAnnotations) {
        getAPI('listAnnotations', { entityid: annotationEntityId, entitytype: 'VM', annotationfilter: 'all' }).then(json => {
          if (this.listRefreshDisposed || annotationEntityId !== this.dataResource.id || !this.$store.getters.apis?.listAnnotations) return
          this.annotations = json.listannotationsresponse?.annotation || []
        })
      }
    },
    async fetchSecurityGroupSupport () {
      const version = ++this.securityGroupFetchVersion
      const scope = this.vmSecurityGroupScope
      this.securityGroupNetworkProviderUseThisVM = false
      if (!this.vm.id || !this.$store.getters.apis?.listNetworks) return

      const results = await Promise.allSettled(this.vmSecurityGroupNetworks.map(id => getAPI('listNetworks',
        { id, supportedservices: 'SecurityGroup', ignoreproject: true, projectid: this.vmSecurityGroupOwner.projectid },
        { preserveOnFailure: true }).then(json => (json.listnetworksresponse?.network || []).some(network => network.id === id))))
      if (this.listRefreshDisposed || version !== this.securityGroupFetchVersion || scope !== this.vmSecurityGroupScope || !this.$store.getters.apis?.listNetworks) return
      this.securityGroupNetworkProviderUseThisVM = results.some(result => result.status === 'fulfilled' && result.value)
    },
    listDiskOfferings () {
      getAPI('listDiskOfferings', {
        listAll: 'true',
        zoneid: this.vm.zoneid
      }).then(response => {
        this.diskOfferings = response.listdiskofferingsresponse.diskoffering
      })
    },
    showAddVolModal () {
      this.showAddVolumeModal = true
      this.listDiskOfferings()
    },
    showUpdateSGModal () {
      if (!this.canManageVmSecurityGroups || this.vm.state !== 'Stopped') return
      this.securitygroupids = (this.vm.securitygroup || []).map(group => group.id)
      this.securityGroupOptionsReady = false
      this.showUpdateSecurityGroupsModal = true
    },
    closeModals () {
      if (!this.savingSecurityGroups) this.showUpdateSecurityGroupsModal = false
    },
    updateSecurityGroupsSelection (securitygroupids) {
      if (!this.savingSecurityGroups) this.securitygroupids = securitygroupids || []
    },
    async updateSecurityGroups () {
      if (!this.canManageVmSecurityGroups || this.vm.state !== 'Stopped' || !this.securityGroupOptionsReady || this.savingSecurityGroups) return
      const scope = this.vmSecurityGroupScope
      const id = this.vm.id
      const active = () => !this.listRefreshDisposed && this.vmSecurityGroupScope === scope
      this.savingSecurityGroups = true
      try {
        await postAPI('updateVirtualMachine', { id, securitygroupids: this.securitygroupids.join(','), ignoreproject: true }, { preserveOnFailure: true })
        if (active()) {
          this.showUpdateSecurityGroupsModal = false
          await this.parentFetchData()
        }
      } catch (error) {
        if (active()) this.$notifyError(error)
      } finally {
        if (active()) this.savingSecurityGroups = false
      }
    },
    async handleChangeTab (activeKey) {
      const required = { events: 'listEvents', comments: 'listAnnotations', stats: 'listVirtualMachinesUsageHistory' }
      if (required[activeKey] && !this.$store.getters.apis?.[required[activeKey]]) return
      if ((activeKey === 'ftctl' && !this.showFtTab) || (activeKey === 'drplans' && !this.showDrTab)) return
      // Load host device data only when the device tab is selected.
      if (activeKey === 'hostdevices') {
        await this.fetchData()
      }

      if (this.currentTab !== activeKey) {
        this.currentTab = activeKey

        // Keep the tab in the URL without triggering a full route update.
        const query = Object.assign({}, this.$route.query)
        query.tab = activeKey
        const queryString = Object.keys(query).map(key => {
          return encodeURIComponent(key) + '=' + encodeURIComponent(query[key])
        }).join('&')

        history.pushState({}, null, '#' + this.$route.path + '?' + queryString)
      }
    },
    keepCurrentTab (activeKey = 'ftctl') {
      if (activeKey === 'ftctl' && !this.showFtTab) return
      const query = Object.assign({}, this.$route.query)
      if (query.tab !== activeKey) {
        query.tab = activeKey
        const queryString = Object.keys(query).map(key => {
          return encodeURIComponent(key) + '=' + encodeURIComponent(query[key])
        }).join('&')
        history.pushState({}, null, '#' + this.$route.path + '?' + queryString)
      }
      this.currentTab = activeKey
    }

  }
}
</script>

<style lang="scss" scoped>
.vm-summary-notice { margin-bottom: 12px; }
.security-group-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 20px;
}
  .protection-tab-notice {
    margin-bottom: 12px;
  }
  .page-header-wrapper-grid-content-main {
    width: 100%;
    height: 100%;
    min-height: 100%;
    transition: 0.3s;
    .vm-detail {
      .svg-inline--fa {
        margin-left: -1px;
        margin-right: 8px;
      }
      span {
        margin-left: 10px;
      }
      margin-bottom: 8px;
    }
  }

  .list {
    margin-top: 20px;

    &__item {
      display: flex;
      flex-direction: column;
      align-items: flex-start;

      @media (min-width: 760px) {
        flex-direction: row;
        align-items: center;
      }
    }
  }

  .modal-form {
    display: flex;
    flex-direction: column;

    &__label {
      margin-top: 20px;
      margin-bottom: 5px;
      font-weight: bold;

      &--no-margin {
        margin-top: 0;
      }
    }
  }

  .actions {
    display: flex;
    flex-wrap: wrap;

    button {
      padding: 5px;
      height: auto;
      margin-bottom: 10px;
      align-self: flex-start;

      &:not(:last-child) {
        margin-right: 10px;
      }
    }

  }

  .label {
    font-weight: bold;
  }

  .attribute {
    margin-bottom: 10px;
  }

  .ant-tag {
    padding: 4px 10px;
    height: auto;
    margin-left: 5px;
  }

  .title {
    display: flex;
    flex-wrap: wrap;
    justify-content: space-between;
    align-items: center;

    a {
      margin-right: 30px;
      margin-bottom: 10px;
    }

    .ant-tag {
      margin-bottom: 10px;
    }

    &__details {
      display: flex;
    }

    .tags {
      margin-left: 10px;
    }

  }
  .dr-simulation-modal {
    width: 100%;
  }

  .ant-list-item-meta-title {
    margin-bottom: -10px;
  }

  .divider-small {
    margin-top: 20px;
    margin-bottom: 20px;
  }

  .list-item {

    &:not(:first-child) {
      padding-top: 25px;
    }

  }
</style>
<style scoped>
.wide-modal {
  min-width: 50vw;
}

:deep(.ant-list-item) {
  padding-top: 12px;
  padding-bottom: 12px;
}

.host-devices-container .device-section {
  margin-bottom: 32px;
}

.host-devices-container .device-section:last-child {
  margin-bottom: 0;
}

.host-devices-container .device-section .section-title {
  margin-bottom: 16px;
  font-size: 16px;
  font-weight: 600;
  color: #1890ff;
  border-bottom: 2px solid #f0f0f0;
  padding-bottom: 8px;
}

.host-devices-container .device-section :deep(.ant-table-cell:nth-child(2)) {
  white-space: pre-line;
}

</style>
