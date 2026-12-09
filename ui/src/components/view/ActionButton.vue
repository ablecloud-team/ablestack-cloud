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
  <span :class="['row-action-button', { 'row-action-button--dataview': dataView }]">
    <ResourceActionMenu
      v-if="dataView"
      :entries="dataViewMenuEntries"
      :title="displayTitle"
      :title-suffix="titleSuffix"
      :show-resource-title="showResourceTitle"
      @execute="executeDataViewEntry" />
    <template v-else>
    <a-tooltip
      v-for="(action, actionIndex) in toolbarActions"
      :key="actionIndex"
      arrowPointAtCenter
      placement="bottomRight">
      <template v-if="getActionTooltip(action)" #title>
        {{ getActionTooltip(action) }}
      </template>
      <template v-else-if="!dataView && action.hoverLabel" #title>
        {{ $t(action.hoverLabel) }}
      </template>
      <template v-else-if="!dataView" #title>
        {{ $t(action.toolbarLabel || action.label) }}
      </template>
      <a-badge
        class="button-action-badge"
        :overflowCount="9"
        :count="actionBadge[action.api] ? actionBadge[action.api].badgeNum : 0"
        v-if="action.api in $store.getters.apis &&
          action.showBadge && (
            (!dataView && ((action.listView && ('show' in action ? action.show(resource, $store.getters) : true)) || (action.groupAction && selectedRowKeys.length > 0 && ('groupShow' in action ? action.groupShow(selectedItems, $store.getters) : true)))) ||
            (dataView && action.dataView && ('show' in action ? action.show(resource, $store.getters) : true))
          )"
        :disabled="isActionDisabled(action)" >
        <a-button
          :disabled="isActionDisabled(action)"
          :aria-label="$t(action.label)"
          :type="actionButtonType(action)"
          :shape="actionButtonShape(action, true)"
          :danger="dangerIconList.includes(action.icon)"
          :style="dataView || breadcrumbToolbar ? {} : { marginLeft: '5px' }"
          :class="['action-button-item', { 'action-button-item--dataview': dataView }]"
          :size="size"
          @click="execAction(action)">
          <render-icon v-if="(typeof action.icon === 'string')" :icon="action.icon" class="action-button-item__icon" />
          <font-awesome-icon v-else :icon="action.icon" class="action-button-item__icon" />
          <span v-if="dataView" class="action-button-item__label">
            {{ $t(action.label) }}
          </span>
          <span v-else-if="breadcrumbToolbar ? action === mainToolbarAction : ['PlusOutlined', 'plus-outlined'].includes(action.icon)">
            {{ $t(breadcrumbToolbar ? action.toolbarLabel || action.label : action.label) }}
          </span>
        </a-button>
      </a-badge>
      <a-button
        v-if="action.api in $store.getters.apis &&
          !action.showBadge && (
            (!dataView && ((action.listView && ('show' in action ? action.show(resource, $store.getters) : true)) || (action.groupAction && selectedRowKeys.length > 0 && ('groupShow' in action ? action.groupShow(selectedItems, $store.getters) : true)))) ||
            (dataView && action.dataView && ('show' in action ? action.show(resource, $store.getters) : true))
          )"
        :disabled="isActionDisabled(action)"
        :aria-label="$t(action.toolbarLabel || action.label)"
        :type="actionButtonType(action)"
        :danger="dangerIconList.includes(action.icon)"
        :shape="actionButtonShape(action)"
        :style="dataView || breadcrumbToolbar ? {} : { marginLeft: '5px' }"
        :class="['action-button-item', { 'action-button-item--dataview': dataView }]"
        :size="size"
        @click="execAction(action)">
        <render-icon v-if="(typeof action.icon === 'string')" :icon="action.icon" class="action-button-item__icon" />
        <font-awesome-icon v-else :icon="action.icon" class="action-button-item__icon" />
        <span v-if="dataView" class="action-button-item__label">
          {{ $t(action.label) }}
        </span>
        <span v-else-if="breadcrumbToolbar && action === mainToolbarAction">{{ $t(action.toolbarLabel || action.label) }}</span>
        <span v-else-if="!breadcrumbToolbar && action.showLabel" class="action-button-item__visible-label">{{ $t(action.label) }}</span>
        <span v-else-if="!breadcrumbToolbar && (action.toolbarLabel || ['PlusOutlined', 'plus-outlined', 'UserAddOutlined', 'user-add-outlined'].includes(action.icon))">
          {{ $t(action.toolbarLabel || action.label) }}
        </span>
      </a-button>
    </a-tooltip>
    </template>
  </span>
</template>

<script>
import { isVmDeletion, vmDeletionReason } from '@/utils/vmDeletion'
import { postAPI } from '@/api'
import ResourceActionMenu from '@/components/view/ResourceActionMenu'
import { isDangerAction, resolveActionMenuGroup } from '@/utils/actionMenu'

import { drVmOperationReason } from '@/utils/dr/vmOperationPolicy'
import { drVolumeOperationReason } from '@/utils/dr/volumeOperationPolicy'
import { vmDisplayName, isVmIdentityRoute } from '@/utils/vmIdentity'
import { vmWallUrl } from '@/utils/vnfVmActions'
import { vnfNoticeScope } from '@/utils/vnfAccess'

export default {
  name: 'ActionButton',
  inject: { resourceActionReady: { default: () => () => true } },
  components: { ResourceActionMenu },
  data () {
    return {
      actionBadge: {},
      cubePortalPort: '9090',
      cubePortalPortLoaded: false,
      wallLinkUrl: '',
      wallLinkReady: false,
      wallLinkReason: 'message.vnf.action.monitor.loading',
      wallRequestVersion: 0
    }
  },
  created () {
    this.onResourceChange(this.resource)
  },
  beforeUnmount () { this.wallRequestVersion++ },
  props: {
    actions: {
      type: Array,
      default () {
        return []
      }
    },
    resource: {
      type: Object,
      default () {
        return {}
      }
    },
    breadcrumbToolbar: {
      type: Boolean,
      default: false
    },
    hasToolbarPrimary: {
      type: Boolean,
      default: false
    },
    dataView: {
      type: Boolean,
      default: false
    },
    groupResource: { type: Object, default: null },
    selectedRowKeys: {
      type: Array,
      default () {
        return []
      }
    },
    selectedItems: {
      type: Array,
      default () {
        return []
      }
    },
    loading: {
      type: Boolean,
      default: false
    },
    size: {
      type: String,
      default: 'default'
    },
    showResourceTitle: {
      type: Boolean,
      default: false
    },
    titleOverride: {
      type: String,
      default: ''
    },
    titleSuffix: {
      type: String,
      default: ''
    }
  },
  watch: {
    resource: {
      deep: true,
      handler (newItem, oldItem) {
        this.onResourceChange(newItem)
      }
    },
    routeName () {
      this.updateWallLinkUrl()
      this.updateCubePortalPort()
    },
    wallScope () { this.updateWallLinkUrl() }
  },
  computed: {
    mainToolbarAction () {
      if (!this.breadcrumbToolbar || this.hasToolbarPrimary) return null
      const available = this.actions.filter(action =>
        action.listView && !action.groupAction && !isDangerAction(action) &&
        action.api in this.$store.getters.apis && (!action.show || action.show(this.resource, this.$store.getters)))
      return available.find(action =>
        ['PlusOutlined', 'plus-outlined', 'UserAddOutlined', 'user-add-outlined'].includes(action.icon)
      ) || available[0]
    },
    toolbarActions () {
      const main = this.mainToolbarAction
      return main ? [main, ...this.actions.filter(action => action !== main)] : this.actions
    },
    routeName () {
      return this.$route?.meta?.name || this.$route?.name || ''
    },
    wallScope () { return JSON.stringify([this.routeName, this.resource?.id, this.resource?.ipaddress, vnfNoticeScope(this.$store)]) },
    dataViewMenuEntries () {
      const entries = []
      if (this.routeName === 'vnfapp' && this.resource?.templatetype === 'VNF') {
        const scope = this.wallScope; const id = this.resource.id
        entries.push(this.createBuiltInMenuEntry('vm-management', 'label.vnf.action.vm.management', 'DesktopOutlined', {
          disabled: !this.resourceActionReady() || !this.$store.getters.apis?.listVirtualMachines,
          tooltip: this.$t(this.resourceActionReady() ? 'message.vnf.action.permission' : 'message.vnf.action.lookup.failed'),
          handler: () => { if (scope === this.wallScope && this.resourceActionReady() && this.$store.getters.apis?.listVirtualMachines) this.$router.push('/vm/' + encodeURIComponent(id)) }
        }))
      }
      if (this.showConsoleButtons) {
        entries.push(this.createBuiltInMenuEntry('console', 'label.view.console', 'CodeOutlined', {
          disabled: this.consoleButtonDisabled,
          tooltip: this.consoleButtonReason,
          handler: () => this.openConsole(false)
        }))
        entries.push(this.createBuiltInMenuEntry('copy-console-url', 'label.copy.consoleurl', 'CopyOutlined', {
          disabled: this.consoleButtonDisabled,
          tooltip: this.consoleButtonReason,
          handler: () => this.openConsole(true)
        }))
      }
      if (this.showWorksButton) {
        entries.push(this.createExternalLinkEntry('works', 'label.works.portal.url', 'LaptopOutlined', this.worksUrl))
      }
      if (this.routeName === 'vnfapp' && this.shouldShowWallLink) {
        const scope = this.wallScope; const url = this.wallLinkUrl
        entries.push(this.createBuiltInMenuEntry('wall', 'label.wall.portal.vm.url', 'AreaChartOutlined', {
          disabled: !this.wallLinkReady || !this.resourceActionReady(),
          tooltip: this.$t(this.resourceActionReady() ? this.wallLinkReason : 'message.vnf.action.lookup.failed'),
          handler: () => { if (scope === this.wallScope && url === this.wallLinkUrl && this.wallLinkReady && this.resourceActionReady()) window.open(url, '_blank', 'noopener,noreferrer') }
        }))
      } else if (this.wallLinkReady) {
        entries.push(this.createExternalLinkEntry('wall', `label.wall.portal.${this.routeName}.url`, 'AreaChartOutlined', this.wallLinkUrl))
      }
      if (this.showGenieButton) {
        entries.push(this.createExternalLinkEntry('genie', 'label.genie.portal.url', 'LaptopOutlined', this.genieUrl))
      }
      if (this.showOobmButton) {
        entries.push(this.createExternalLinkEntry('oobm', 'label.oobm.portal.url', 'LaptopOutlined', this.oobmUrl, this.oobmButtonDisabled, this.$t('message.action.menu.console.oobm')))
      }
      if (this.showCubeButton) {
        entries.push(this.createExternalLinkEntry('cube', 'label.cube.portal.url', 'BankOutlined', this.cubeUrl))
      }

      this.actions.forEach((action, index) => {
        if (!this.shouldShowDataViewAction(action)) {
          return
        }
        entries.push({
          key: `action-${action.api || action.label}-${index}`,
          label: action.label,
          icon: action.icon,
          group: resolveActionMenuGroup(action),
          danger: isDangerAction(action),
          disabled: this.isActionDisabled(action),
          tooltip: this.getActionTooltip(action),
          badge: action.showBadge && this.actionBadge[action.api] ? this.actionBadge[action.api].badgeNum : 0,
          action
        })
      })
      return entries
    },
    primaryIconList () {
      return ['PlusOutlined', 'plus-outlined', 'DeleteOutlined', 'delete-outlined', 'UsergroupDeleteOutlined', 'usergroup-delete-outlined']
    },
    dangerIconList () {
      return ['DeleteOutlined', 'delete-outlined', 'UsergroupDeleteOutlined', 'usergroup-delete-outlined']
    },
    resourceDisplayName () {
      if (!this.resource) {
        return ''
      }
      if (isVmIdentityRoute(this.$route)) return vmDisplayName(this.resource)
      return this.resource.displayname || this.resource.name || this.resource.hostname || this.resource.vmname || this.resource.annotation || this.resource.hypervisor || this.resource.type || this.resource.username || this.resource.ipaddress || this.resource.uuid || this.resource.id || ''
    },
    displayTitle () {
      return this.titleOverride || this.resourceDisplayName
    },
    showConsoleButtons () {
      if (!this.resource || !this.resource.id) {
        return false
      }
      if (this.selectedRowKeys && this.selectedRowKeys.length > 1) {
        return false
      }
      const requiredApis = ['listVirtualMachines', 'createConsoleEndpoint']
      const hasApis = requiredApis.every(apiName => apiName in this.$store.getters.apis)
      return hasApis && ['vm', 'systemvm', 'router', 'ilbvm', 'vnfapp'].includes(this.routeName)
    },
    consoleButtonDisabled () {
      if (!this.resource) {
        return true
      }
      return ['Stopped', 'Error', 'Destroyed'].includes(this.resource.state) || this.resource.hostcontrolstate === 'Offline'
    },
    consoleButtonReason () {
      if (!this.resource) return ''
      if (this.resource.hostcontrolstate === 'Offline') return this.$t('message.action.menu.host.offline')
      if (this.resource.state === 'Stopped') return this.$t('message.action.menu.console.stopped')
      return this.$t('message.action.menu.console.state')
    },
    showWorksButton () {
      return this.resource && this.resource.id && this.resource.worksvmip &&
        this.routeName === 'desktopcluster' &&
        ('listDesktopClusters' in this.$store.getters.apis)
    },
    worksUrl () {
      if (!this.showWorksButton) {
        return ''
      }
      return `http://${this.resource.worksvmip}:${this.$store.getters.features.desktopworksportalport}`
    },
    shouldShowWallLink () {
      if (this.selectedRowKeys && this.selectedRowKeys.length > 1) {
        return false
      }
      return this.resource && this.resource.id && ['vm', 'vnfapp', 'host', 'cluster'].includes(this.routeName)
    },
    showGenieButton () {
      return this.resource && this.resource.id &&
        this.routeName === 'automationcontroller' &&
        ('listAutomationController' in this.$store.getters.apis)
    },
    genieUrl () {
      if (!this.showGenieButton) {
        return ''
      }
      return `http://${this.resource.automationcontrollerpublicip}:80`
    },
    showOobmButton () {
      return this.resource && this.resource.id && this.routeName === 'host'
    },
    oobmButtonDisabled () {
      if (!this.showOobmButton) {
        return true
      }
      return this.resource.details?.manageconsoleport == null
    },
    oobmUrl () {
      if (!this.showOobmButton || this.oobmButtonDisabled) {
        return '#'
      }
      const protocol = this.resource.details?.manageconsoleprotocol || 'http'
      const address = this.resource.outofbandmanagement?.address || ''
      const port = this.resource.details?.manageconsoleport
      return `${protocol}://${address}:${port}`
    },
    showCubeButton () {
      return this.resource && this.resource.id && this.routeName === 'host'
    },
    cubeUrl () {
      if (!this.showCubeButton) {
        return ''
      }
      return `https://${this.resource.ipaddress}:${this.cubePortalPort}`
    }
  },
  methods: {
    actionButtonType (action) {
      if (this.breadcrumbToolbar) return action === this.mainToolbarAction ? 'primary' : 'default'
      return this.dataView ? 'text' : (this.primaryIconList.includes(action.icon) ? 'primary' : 'default')
    },
    actionButtonShape (action, badge = false) {
      if (this.breadcrumbToolbar) return action === this.mainToolbarAction ? 'round' : 'circle'
      if (this.dataView || (!badge && action.showLabel)) return null
      const icons = badge ? ['PlusOutlined', 'plus-outlined'] : ['PlusOutlined', 'plus-outlined', 'UserAddOutlined', 'user-add-outlined']
      return icons.includes(action.icon) || (!badge && action.toolbarLabel) ? 'round' : 'circle'
    },
    createBuiltInMenuEntry (key, label, icon, options = {}) {
      return {
        key: `built-in-${key}`,
        label,
        icon,
        group: 'ACCESS',
        danger: false,
        disabled: Boolean(options.disabled),
        tooltip: options.tooltip || '',
        handler: options.handler
      }
    },
    createExternalLinkEntry (key, label, icon, url, disabled = false, tooltip = '') {
      return this.createBuiltInMenuEntry(key, label, icon, {
        disabled,
        tooltip,
        handler: () => window.open(url, '_blank', 'noopener')
      })
    },
    shouldShowDataViewAction (action) {
      if (!(action.api in this.$store.getters.apis)) {
        return false
      }
      const isGroupSelection = action.groupAction && this.selectedRowKeys.length > 1
      if (!action.dataView && !isGroupSelection) {
        return false
      }
      if (isGroupSelection && 'groupShow' in action) {
        return action.groupShow(this.selectedItems, this.$store.getters)
      }
      return 'show' in action ? action.show(this.resource, this.$store.getters) : true
    },
    executeDataViewEntry (entry) {
      if (entry.handler) {
        entry.handler()
        return
      }
      if (entry.action) {
        this.execAction(entry.action)
      }
    },
    onResourceChange (item) {
      if (!item || !item.id) {
        this.wallLinkReady = false
        this.wallLinkUrl = ''
        return
      }
      this.handleShowBadge()
      this.updateWallLinkUrl()
      this.updateCubePortalPort()
    },
    execAction (action) {
      if (this.isActionDisabled(action)) {
        return
      }
      const resource = this.actionResource(action)
      const docHelp = action.docHelp ? this.$applyDocHelpMappings(action.docHelp) : action.docHelp
      this.$emit('exec-action', { ...action, resource, docHelp })
    },
    actionResource (action) {
      return action.groupAction && this.groupResource ? this.groupResource : this.resource
    },
    isActionDisabled (action) {
      if ((this.dataView || action.groupAction) && this.resourceActionReady?.() === false) return true
      if (this.drOperationTooltip(action) || this.vmDeleteTooltip(action)) return true
      return 'disabled' in action ? action.disabled(this.actionResource(action), this.$store.getters, this.selectedItems) : false
    },
    drOperationTooltip (action) {
      const rows = action.groupAction && this.selectedItems?.length > 1 ? this.selectedItems : [this.actionResource(action)]
      return rows.map(row => {
        const volumeReason = drVolumeOperationReason(row, action.drVolumeOperation || action.api)
        if (volumeReason) {
          const plan = row.drvolumeoperationrestrictions.plan
          const text = this.$t(volumeReason)
          return plan ? text + ' ' + this.$t('message.dr.volume.operation.plan', { plan }) : text
        }
        const vmReason = drVmOperationReason(row, action.drVmOperation || action.api)
        return vmReason ? this.$t(vmReason) : ''
      }).filter(Boolean).join(' · ')
    },
    vmDeleteTooltip (action) {
      if (!isVmDeletion(action)) return ''
      // The list context menu also uses dataView rendering for a bulk selection.
      const rows = action.groupAction && this.selectedItems?.length > 1 ? this.selectedItems : this.dataView ? [this.resource] : (this.selectedItems || [])
      return rows.map(row => {
        const reason = vmDeletionReason(row, action, this.$store.getters)
        return reason ? `${vmDisplayName(row)} (${row.id}): ${this.$t(reason)}` : ''
      }).filter(Boolean).join(' · ')
    },
    getActionTooltip (action) {
      if (isVmDeletion(action) && this.resourceActionReady?.() === false) return this.$t('message.vm.delete.read.failed')
      const reason = this.drOperationTooltip(action) || this.vmDeleteTooltip(action)
      if (reason) return reason
      if (!('tooltip' in action)) {
        return ''
      }
      const tooltip = action.tooltip(this.actionResource(action), this.$store.getters, this.selectedItems)
      return tooltip ? this.$t(tooltip) : ''
    },
    async openConsole (copyUrlToClipboard) {
      if (!this.resource || !this.resource.id) {
        return
      }

      const externalUrl = this.resource?.details?.['External:console_url']
      if (externalUrl) {
        if (copyUrlToClipboard) {
          this.$copyText(externalUrl)
          this.$message.success({ content: this.$t('label.copied.clipboard') })
        } else {
          window.open(externalUrl, '_blank')
        }
        return
      }

      const params = { virtualmachineid: this.resource.id }
      const json = await postAPI('createConsoleEndpoint', params)
      const response = json?.createconsoleendpointresponse?.consoleendpoint
      const url = response?.url || '#/exception/404'
      if (response?.result) {
        if (copyUrlToClipboard) {
          this.$copyText(url)
          this.$message.success({ content: this.$t('label.copied.clipboard') })
        } else {
          window.open(url, '_blank')
        }
      } else {
        this.$notification.error({
          message: this.$t('error.execute.api.failed') + ' createConsoleEndpoint',
          description: response?.details
        })
      }
    },
    updateWallLinkUrl () {
      const version = ++this.wallRequestVersion; const scope = this.wallScope
      this.wallLinkReady = false; this.wallLinkUrl = ''; this.wallLinkReason = 'message.vnf.action.monitor.loading'
      if (!this.shouldShowWallLink) {
        return
      }
      if (!this.$store.getters.apis?.listConfigurations) { this.wallLinkReason = 'message.vnf.action.permission'; return }
      postAPI('listConfigurations', { keyword: 'monitoring.wall.portal' }).then(json => {
        if (version !== this.wallRequestVersion || scope !== this.wallScope) return
        const items = json?.listconfigurationsresponse?.configuration || []
        if (this.routeName === 'vnfapp') {
          this.wallLinkUrl = vmWallUrl(items, this.$store.getters.features.host, this.resource.id)
          this.wallLinkReady = !!this.wallLinkUrl
          this.wallLinkReason = this.wallLinkReady ? '' : 'message.vnf.action.monitor.unconfigured'
          return
        }
        const getValue = (name) => {
          const config = items.find(item => item.name === name)
          return config ? config.value : ''
        }
        const protocol = getValue('monitoring.wall.portal.protocol') || 'http'
        const port = getValue('monitoring.wall.portal.port')
        let domain = getValue('monitoring.wall.portal.domain')
        if (!domain) {
          domain = this.$store.getters.features.host
        }
        let baseUrl = `${protocol}://${domain}`
        if (port) {
          baseUrl += `:${port}`
        }

        let finalUrl = ''
        if (this.routeName === 'vm') {
          const path = getValue('monitoring.wall.portal.vm.uri') || ''
          finalUrl = `${baseUrl}${path}&var-vm_uuid=${this.resource.id}`
        } else if (this.routeName === 'host') {
          const path = getValue('monitoring.wall.portal.host.uri') || ''
          finalUrl = `${baseUrl}${path}&var-host=${this.resource.ipaddress}`
        } else if (this.routeName === 'cluster') {
          const path = getValue('monitoring.wall.portal.cluster.uri') || ''
          finalUrl = `${baseUrl}${path}`
        }

        this.wallLinkUrl = finalUrl
        this.wallLinkReady = !!finalUrl
      }).catch(() => {
        if (version !== this.wallRequestVersion || scope !== this.wallScope) return
        this.wallLinkReady = false; this.wallLinkUrl = ''; this.wallLinkReason = 'message.vnf.action.lookup.failed'
      })
    },
    updateCubePortalPort () {
      if (!this.showCubeButton || this.cubePortalPortLoaded) {
        return
      }
      this.cubePortalPortLoaded = true
      postAPI('listConfigurations', { name: 'cube.portal.port' }).then(json => {
        const value = json?.listconfigurationsresponse?.configuration?.[0]?.value
        const port = Number(value)
        if (Number.isInteger(port) && port >= 1 && port <= 65535) {
          this.cubePortalPort = String(port)
        }
      }).catch(() => {
        this.cubePortalPort = '9090'
      })
    },
    handleShowBadge () {
      this.actionBadge = {}
      const arrAsync = []
      const actionBadge = this.actions.filter(action => action.showBadge === true)

      if (actionBadge && actionBadge.length > 0) {
        const dataLength = actionBadge.length

        for (let i = 0; i < dataLength; i++) {
          const action = actionBadge[i]

          arrAsync.push(new Promise((resolve, reject) => {
            postAPI(action.api, action.param).then(json => {
              let responseJsonName
              const response = {}

              response.api = action.api
              response.count = 0

              for (const key in json) {
                if (key.includes('response')) {
                  responseJsonName = key
                  break
                }
              }

              if (json[responseJsonName] && json[responseJsonName].count && json[responseJsonName].count > 0) {
                response.count = json[responseJsonName].count
              }

              resolve(response)
            }).catch(error => {
              reject(error)
            })
          }))
        }

        Promise.all(arrAsync).then(response => {
          for (let j = 0; j < response.length; j++) {
            this.actionBadge[response[j].api] = {}
            this.actionBadge[response[j].api].badgeNum = response[j].count
          }
        }).catch(() => {})
      }
    }
  }
}
</script>

<style scoped >
.button-action-badge {
  margin-left: 5px;
}

:deep(.button-action-badge) .ant-badge-count {
  right: 10px;
  z-index: 8;
}
</style>

<style scoped>
.action-button-item__visible-label { margin-inline-start: 6px; }
</style>
