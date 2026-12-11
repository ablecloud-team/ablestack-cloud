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
  <a-alert v-if="dashboardReadError" type="error" show-icon :message="$t('message.request.failed')"><template #description><a-button @click="fetchData">{{ $t('label.refresh') }}</a-button></template></a-alert>
  <div class="capacity-dashboard-wrapper">
    <div class="capacity-dashboard-select">
      <a-select
        :placeholder="$t('label.select.a.zone')"
        v-model:value="zoneSelectedKey"
        @change="changeZone"
        showSearch
        optionFilterProp="label"
        :filterOption="(input, option) => {
          return  option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
        }" >
        <a-select-option v-for="(zone, index) in zones" :key="index" :label="zone.name">
          <span>
            <resource-icon v-if="zone.icon && zone.icon.base64image" :image="zone.icon.base64image" size="2x" style="margin-right: 5px"/>
            <global-outlined v-else style="margin-right: 5px" />
            {{ zone.name }}
          </span>
        </a-select-option>
      </a-select>
    </div>
    <div class="capacity-dashboard-actions">
      <span v-if="admissionMode" class="capacity-dashboard-mode" role="status">
        <span>{{ $t('label.capacity.admission.mode') }}</span>
        <span class="capacity-dashboard-mode-value">{{ $t('label.capacity.admission.mode.' + admissionMode) }}</span>
      </span>
      <a-button
        class="capacity-dashboard-button"
        shape="round"
        @click="() => { updateData(zoneSelected, true); listAlerts(); listEvents(); fetchAdmissionMode(); }">
        <reload-outlined/>
        {{ $t('label.fetch.latest') }}
      </a-button>
    </div>
  </div>
  <a-row class="capacity-dashboard dashboard-card-grid" :gutter="[12,12]">
    <a-col :xs="{ span: 24 }" :lg="{ span: 12 }" :xl="{ span: 8 }" :xxl="{ span: 8 }">
      <chart-card :loading="loading" class="dashboard-card">
        <template #title>
          <div class="center">
            <router-link :to="{ path: '/infrasummary' }" v-if="!zoneSelected.id">
              <h3>
                <bank-outlined />
                {{ $t('label.infrastructure') }}
              </h3>
            </router-link>
            <router-link :to="{ path: '/zone/' + zoneSelected.id }" v-else>
              <h3>
                <global-outlined />
                {{ $t('label.zone') }}
              </h3>
            </router-link>
          </div>
        </template>
        <a-divider style="margin: 0px 0px; border-width: 0px"/>
        <a-row :gutter="[12, 12]">
          <a-col :span="12">
            <router-link :to="{ path: '/pod', query: { zoneid: zoneSelected.id } }">
              <a-statistic
                :title="$t('label.pods')"
                :value="data.pods"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <appstore-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/cluster', query: { zoneid: zoneSelected.id } }">
              <a-statistic
                :title="$t('label.clusters')"
                :value="data.clusters"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <cluster-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/host', query: { zoneid: zoneSelected.id } }">
              <a-statistic
                :title="$t('label.hosts')"
                :value="data.totalHosts"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <database-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/host', query: { zoneid: zoneSelected.id, state: 'warning' } }">
              <a-statistic
                :title="$t('label.host.alerts')"
                :value="data.alertHosts"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <database-outlined/>
                  <a-badge v-if="data.alertHosts > 0" count="!" style="margin-left: -5px" />
                  <a-badge v-else count="✓" style="margin-left: -5px" :number-style="{ backgroundColor: '#52c41a' }" />
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/storagepool', query: { zoneid: zoneSelected.id } }">
              <a-statistic
                :title="$t('label.primary.storage')"
                :value="data.pools"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <hdd-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/systemvm', query: { zoneid: zoneSelected.id } }">
              <a-statistic
                :title="$t('label.system.vms')"
                :value="data.systemvms"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <thunderbolt-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/router', query: { zoneid: zoneSelected.id } }">
              <a-statistic
                :title="$t('label.virtual.routers')"
                :value="data.routers"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <fork-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
          <a-col :span="12">
            <router-link :to="{ path: '/vm', query: { zoneid: zoneSelected.id, projectid: '-1' } }">
              <a-statistic
                :title="$t('label.instances')"
                :value="data.instances"
                :value-style="{ color: $config.theme['@primary-color'] }">
                <template #prefix>
                  <cloud-server-outlined/>&nbsp;
                </template>
              </a-statistic>
            </router-link>
          </a-col>
        </a-row>
      </chart-card>
    </a-col>
    <a-col :xs="{ span: 24 }" :lg="{ span: 12 }" :xl="{ span: 8 }" :xxl="{ span: 8 }">
      <chart-card :loading="capacityLoading" class="dashboard-card">
        <template #title>
          <div class="center">
            <h3><cloud-outlined /> {{ $t('label.compute') }}</h3>
            <a-radio-group
              v-model:value="displayAllocatedCompute"
              :aria-label="$t('label.compute') + ' ' + $t('label.capacity')"
              size="small"
              button-style="solid"
            >
              <a-radio-button :value="false">{{ $t('label.dashboard.compute.capacity.used') }}</a-radio-button>
              <a-radio-button :value="true">{{ $t('label.dashboard.compute.capacity.allocated') }}</a-radio-button>
            </a-radio-group>
            <a-tooltip :trigger="['hover', 'focus']" :overlay-style="{ maxWidth: '320px' }">
              <template #title>
                <div class="capacity-tooltip">
                  <div class="compute-capacity-tooltip-item">
                    <strong>{{ $t('label.dashboard.compute.capacity.used') }}</strong>
                    <span>{{ $t('message.dashboard.compute.capacity.used') }}</span>
                  </div>
                  <div class="compute-capacity-tooltip-item">
                    <strong>{{ $t('label.dashboard.compute.capacity.allocated') }}</strong>
                    <span>{{ $t('message.dashboard.compute.capacity.allocated') }}</span>
                  </div>
                  <hr class="compute-capacity-tooltip-divider">
                  <span>{{ $t('message.dashboard.compute.capacity.overlimit') }}</span>
                  <div v-if="computeCapacityBars.some(bar => bar.type === 'GPU')" class="compute-capacity-tooltip-item">
                    <strong>{{ $t('label.gpu') }}</strong>
                    <span>{{ $t('message.dashboard.compute.capacity.gpu') }}</span>
                  </div>
                </div>
              </template>
              <button type="button" class="capacity-info" :aria-label="$t('label.dashboard.compute.capacity.help')">
                <info-circle-outlined />
              </button>
            </a-tooltip>
          </div>
        </template>
        <div
          v-for="bar in computeCapacityBars"
          v-show="bar.type === 'GPU' || bar.amountLabel === (displayAllocatedCompute ? 'label.allocated' : 'label.used')"
          :key="bar.label"
          class="capacity-dashboard-compute-bar"
          role="group"
          :aria-labelledby="'compute-' + bar.label"
          :aria-describedby="'compute-details-' + bar.label">
          <strong :id="'compute-' + bar.label">{{ $t(bar.label) }}</strong>
          <div class="capacity-dashboard-compute-track">
            <a-progress
              status="active"
              :percent="bar.percent"
              :show-info="false"
              aria-hidden="true"
              stroke-color="#52c41a"
              size="small"
            />
            <span v-if="bar.available">{{ bar.total > 0 ? bar.percent.toFixed(2) + '%' : '0%' }}</span>
          </div>
          <div :id="'compute-details-' + bar.label" class="capacity-dashboard-compute-details">
            <template v-if="bar.available">
              {{ displayData(bar.type, bar.value) }} {{ $t(bar.amountLabel) }} | {{ displayData(bar.type, bar.total) }} {{ $t(bar.totalLabel) }}
            </template>
            <template v-else>
              {{ $t(bar.reason) }}
            </template>
          </div>
        </div>
      </chart-card>
    </a-col>
    <a-col :xs="{ span: 24 }" :lg="{ span: 12 }" :xl="{ span: 8 }" :xxl="{ span: 8 }">
      <chart-card :loading="capacityLoading" class="dashboard-storage dashboard-card-scroll">
        <template #title>
          <div class="center">
            <h3><hdd-outlined /> {{ $t('label.storage') }}</h3>
          </div>
        </template>
        <div>
          <div v-for="ctype in ['STORAGE', 'STORAGE_ALLOCATED', 'LOCAL_STORAGE', 'SECONDARY_STORAGE', 'BACKUP_STORAGE', 'OBJECT_STORAGE']" :key="ctype" >
            <div v-if="statsMap[ctype]">
              <div>
                <strong>{{ $t(ts[ctype]) }}</strong>
              </div>
              <a-progress
              status="active"
              :percent="statsMap[ctype]?.capacitytotal > 0 ? parseFloat(100.0 * statsMap[ctype]?.capacityused / statsMap[ctype]?.capacitytotal) : 0"
              :format="p => statsMap[ctype]?.capacitytotal > 0 ? parseFloat(100.0 * statsMap[ctype]?.capacityused / statsMap[ctype]?.capacitytotal).toFixed(2) + '%' : '0%'"
              stroke-color="#52c41a"
              size="small"
              style="width:95%; float: left"
              />
              <br/>
              <div style="text-align: center">
                {{ displayData(ctype, statsMap[ctype]?.capacityused) }} <span v-if="ctype !== 'STORAGE' && ctype !== 'SECONDARY_STORAGE'">{{ $t('label.allocated') }}</span><span v-else>{{ $t('label.used') }}</span> | {{ displayData(ctype, statsMap[ctype]?.capacitytotal) }} {{ $t('label.total') }}
              </div>
            </div>
          </div>
        </div>
      </chart-card>
    </a-col>
    <a-col :xs="{ span: 24 }" :lg="{ span: 12 }" :xl="{ span: 8 }" :xxl="{ span: 8 }">
      <chart-card :loading="capacityLoading" class="dashboard-card">
        <template #title>
          <div class="center">
            <h3><apartment-outlined /> {{ $t('label.network') }}</h3>
          </div>
        </template>
        <div>
          <div v-for="ctype in ['VLAN', 'VIRTUAL_NETWORK_PUBLIC_IP', 'VIRTUAL_NETWORK_IPV6_SUBNET', 'DIRECT_ATTACHED_PUBLIC_IP', 'PRIVATE_IP']" :key="ctype" >
            <div v-if="statsMap[ctype]">
              <div>
                <strong>{{ $t(ts[ctype]) }}</strong>
                <a-tooltip
                  v-if="ctype === 'VIRTUAL_NETWORK_PUBLIC_IP'"
                  :trigger="['hover', 'click']"
                >
                  <template #title>
                    <div class="capacity-tooltip">
                      <span>{{ $t('message.dashboard.public.ip.pool') }}</span>
                      <span>{{ $t('message.dashboard.public.ip.pool.scope') }}</span>
                      <span>{{ $t('message.dashboard.public.ip.pool.projects') }}</span>
                    </div>
                  </template>
                  <button type="button" class="capacity-info" :aria-label="$t('label.dashboard.public.ip.pool.help')">
                    <info-circle-outlined />
                  </button>
                </a-tooltip>
              </div>
              <a-progress
              status="active"
              :percent="statsMap[ctype]?.capacitytotal > 0 ? parseFloat(100.0 * statsMap[ctype]?.capacityused / statsMap[ctype]?.capacitytotal) : 0"
              :format="p => statsMap[ctype]?.capacitytotal > 0 ? parseFloat(100.0 * statsMap[ctype]?.capacityused / statsMap[ctype]?.capacitytotal).toFixed(2) + '%' : '0%'"
              stroke-color="#52c41a"
              size="small"
              style="width:95%; float: left"
              />
              <br/>
              <div style="text-align: center">
                {{ displayData(ctype, statsMap[ctype]?.capacityused) }} {{ $t(ctype === 'VIRTUAL_NETWORK_PUBLIC_IP' ? 'label.dashboard.public.ip.pool.occupied' : 'label.allocated') }} | {{ displayData(ctype, statsMap[ctype]?.capacitytotal) }} {{ $t('label.total') }}
              </div>
            </div>
          </div>
        </div>
      </chart-card>
    </a-col>
    <a-col :xs="{ span: 24 }" :lg="{ span: 12 }" :xl="{ span: 8 }" :xxl="{ span: 8 }">
      <router-link :to="{ path: '/alert' }">
      <a-card :loading="loading" :bordered="false" class="dashboard-card dashboard-event dashboard-card-scroll">
        <div class="center" style="margin-top: -8px">
          <h3>
            <flag-outlined />
            {{ $t('label.alerts') }}
          </h3>
        </div>
        <a-divider style="margin: 6px 0px; border-width: 0px"/>
        <a-timeline>
          <a-timeline-item
            v-for="alert in alerts"
            :key="alert.id"
            color="red">
            <span :style="{ color: '#999' }"><small>{{ $toLocaleDate(alert.sent) }}</small></span>&nbsp;
            <span :style="{ color: '#666' }"><small><router-link :to="{ path: '/alert/' + alert.id }">{{ alert.name }}</router-link></small></span><br/>
            <span :style="{ color: '#aaa' }">{{ alert.description }}</span>
          </a-timeline-item>
        </a-timeline>
        <router-link :to="{ path: '/alert' }">
          <a-button>
            {{ $t('label.view') }} {{ $t('label.alerts') }}
          </a-button>
        </router-link>
      </a-card>
      </router-link>
    </a-col>
    <a-col :xs="{ span: 24 }" :lg="{ span: 12 }" :xl="{ span: 8 }" :xxl="{ span: 8 }">
      <router-link :to="{ path: '/event' }">
      <a-card :loading="loading" :bordered="false" class="dashboard-card dashboard-event dashboard-card-scroll">
        <div class="center" style="margin-top: -8px">
          <h3>
            <schedule-outlined />
            {{ $t('label.events') }}
          </h3>
        </div>
        <a-divider style="margin: 6px 0px; border-width: 0px"/>
        <a-timeline>
          <a-timeline-item
            v-for="event in events"
            :key="event.id"
            :color="getEventColour(event)">
            <span :style="{ color: '#999' }"><small>{{ $toLocaleDate(event.created) }}</small></span>&nbsp;
            <span :style="{ color: '#666' }"><small><router-link :to="{ path: '/event/' + event.id }">{{ event.type }}</router-link></small></span><br/>
            <span>
              <resource-label :resourceType="event.resourcetype" :resourceId="event.resourceid" :resourceName="event.resourcename" />
            </span>
            <span :style="{ color: '#aaa' }">({{ event.username }}) {{ event.description }}</span>
          </a-timeline-item>
        </a-timeline>
        <router-link :to="{ path: '/event' }">
          <a-button>
            {{ $t('label.view') }} {{ $t('label.events') }}
          </a-button>
        </router-link>
      </a-card>
      </router-link>
    </a-col>
  </a-row>
</template>

<script>
import dashboardReadMixin from '@/utils/dashboardReadMixin'
import { getAPI } from '@/api'

import ResourceIcon from '@/components/view/ResourceIcon'
import ChartCard from '@/components/widgets/ChartCard'
import ResourceLabel from '@/components/widgets/ResourceLabel'
import Status from '@/components/widgets/Status'

export default {
  name: 'CapacityDashboard',
  mixins: [dashboardReadMixin],
  components: {
    ChartCard,
    ResourceIcon,
    ResourceLabel,
    Status
  },
  data () {
    return {
      loading: true,
      capacityLoading: true,
      tabKey: 'alerts',
      alerts: [],
      events: [],
      zones: [],
      zoneSelected: {},
      statsMap: {},
      physicalCompute: null,
      admissionMode: null,
      displayAllocatedCompute: false,
      data: {
        pods: 0,
        clusters: 0,
        totalHosts: 0,
        alertHosts: 0,
        pools: 0,
        instances: 0,
        systemvms: 0,
        routers: 0
      },
      ts: {
        DIRECT_ATTACHED_PUBLIC_IP: 'label.direct.ips',
        LOCAL_STORAGE: 'label.local.storage',
        PRIVATE_IP: 'label.management.ips',
        SECONDARY_STORAGE: 'label.secondary.storage',
        BACKUP_STORAGE: 'label.backup.storage',
        OBJECT_STORAGE: 'label.object.storage',
        STORAGE: 'label.primary.storage.used',
        STORAGE_ALLOCATED: 'label.primary.storage.allocated',
        VIRTUAL_NETWORK_PUBLIC_IP: 'label.dashboard.public.ip.pool',
        VLAN: 'label.vlan',
        VIRTUAL_NETWORK_IPV6_SUBNET: 'label.ipv6.subnets'
      }
    }
  },
  computed: {
    computeCapacityBars () {
      const bars = [
        { type: 'CPU', field: 'capacityused', label: 'label.cpuusedghz', amountLabel: 'label.used' },
        { type: 'CPU', field: 'capacityallocated', label: 'label.cpuallocatedghz', amountLabel: 'label.allocated' },
        { type: 'MEMORY', field: 'capacityused', label: 'label.memory.used', amountLabel: 'label.used' },
        { type: 'MEMORY', field: 'capacityallocated', label: 'label.memoryallocated', amountLabel: 'label.allocated' }
      ]
      if (this.statsMap.GPU?.capacitytotal > 0) {
        bars.push({ type: 'GPU', field: 'capacityused', label: 'label.gpu', amountLabel: 'label.used' })
      }
      return bars.filter(({ type, field }) => field === 'capacityused' || this.statsMap[type]).map(({ type, field, label, amountLabel }) => {
        const stat = this.statsMap[type]
        const measured = type !== 'GPU' && field === 'capacityused'
        // listCapacity already applies each cluster's overcommit ratio to the allocation denominator.
        const capacity = measured ? this.physicalCompute?.totals?.[type] : { value: stat[field] ?? 0, total: stat.capacitytotal }
        const totalLabel = type === 'GPU' ? 'label.total' : measured
          ? 'label.capacity.admission.physical.total'
          : 'label.capacity.admission.allocated.limit'
        const { value, total } = capacity || {}
        return {
          type,
          label,
          amountLabel,
          totalLabel,
          value,
          total,
          available: !!capacity,
          percent: total > 0 ? 100 * value / total : 0,
          reason: this.physicalCompute?.reason || 'label.capacity.admission.state.missing'
        }
      })
    },
    zoneSelectedKey () {
      if (this.zones.length === 0) {
        return this.zoneSelected.name
      }
      const zoneIndex = this.zones.findIndex(zone => zone.id === this.zoneSelected.id)
      return zoneIndex
    }
  },
  created () {
    this.fetchData()
  },
  watch: {
    dashboardScope () {
      this.physicalCompute = null
    },
    '$route' (to, from) {
      if (to.name === 'dashboard') {
        this.fetchData()
      }
    }
  },
  mounted () {
    this.fetchAdmissionMode()
  },
  methods: {
    async fetchAdmissionMode () {
      if (!this.$store.getters.apis.listConfigurations) return
      try {
        const result = await getAPI('listConfigurations', { name: 'capacity.admission.mode' })
        const value = result.listconfigurationsresponse?.configuration?.find(item => item.name === 'capacity.admission.mode')?.value
        this.admissionMode = ['allocated', 'actual'].includes(value) ? value : null
      } catch {
        this.admissionMode = null
      }
    },
    getStatus (value) {
      if (value > 85) {
        return 'exception'
      }
      if (value > 75) {
        return 'active'
      }
      return 'normal'
    },
    displayData (dataType, value) {
      if (!value) {
        value = 0
      }
      switch (dataType) {
        case 'CPU':
          value = parseFloat(value / 1000.0, 10).toFixed(2) + ' GHz'
          break
        case 'MEMORY':
        case 'STORAGE':
        case 'STORAGE_ALLOCATED':
        case 'SECONDARY_STORAGE':
        case 'BACKUP_STORAGE':
        case 'OBJECT_STORAGE':
        case 'LOCAL_STORAGE':
          value = parseFloat(value / (1024 * 1024 * 1024.0), 10).toFixed(2)
          if (value >= 1024.0) {
            value = parseFloat(value / 1024.0).toFixed(2) + ' TiB'
          } else {
            value = value + ' GiB'
          }
          break
      }
      return value
    },
    fetchData () {
      this.listZones()
      this.listAlerts()
      this.listEvents()
    },
    summarizePhysicalCompute (clusters) {
      const selected = clusters.filter(cluster => cluster.allocationstate !== 'Disabled')
        .map(cluster => cluster.capacityadmission)
      // A disconnected host is excluded from eligiblehosts, including when the entire cluster is offline.
      if (selected.some(observation => observation?.reason === 'AGENT_CONNECTION_LOST')) {
        return { reason: 'label.dashboard.compute.agent.connection.failed' }
      }
      const observations = selected.filter(observation => observation?.eligiblehosts !== 0)
      if (observations.some(observation => observation?.state === 'PARTIAL')) {
        return { reason: 'label.capacity.admission.state.partial' }
      }
      if (!observations.length) return { reason: 'label.capacity.admission.state.missing' }

      const totals = { CPU: { value: 0, total: 0 }, MEMORY: { value: 0, total: 0 } }
      for (const observation of observations) {
        if (observation?.state !== 'READY') return { reason: 'label.capacity.admission.state.missing' }
        const { physicalcpu, physicalcpuused, physicalmemory, physicalmemoryused } = observation
        if (![physicalcpu, physicalcpuused, physicalmemory, physicalmemoryused].every(Number.isFinite)) {
          return { reason: 'label.capacity.admission.state.missing' }
        }
        totals.CPU.value += physicalcpuused
        totals.CPU.total += physicalcpu
        totals.MEMORY.value += physicalmemoryused
        totals.MEMORY.total += physicalmemory
      }
      return { totals }
    },
    async listClusterCapacity (zone, capacities) {
      const clusters = new Map()
      for (let page = 1; ; page++) {
        let response
        await this.readDashboard('listClusters', { zoneid: zone.id, page, pagesize: 100 }, json => {
          response = json?.listclustersresponse
        })
        if (capacities !== this.statsMap) return
        if (!response) {
          this.physicalCompute = { reason: 'label.dashboard.compute.read.failed' }
          return
        }
        const entries = response.cluster || []
        const count = response.count ?? entries.length
        this.data.clusters = count
        const previousSize = clusters.size
        for (const cluster of entries) {
          clusters.set(cluster.id, cluster)
        }
        if (clusters.size >= count) {
          this.physicalCompute = this.summarizePhysicalCompute([...clusters.values()])
          return
        }
        if (clusters.size === previousSize) {
          this.physicalCompute = { reason: 'label.dashboard.compute.read.failed' }
          return
        }
      }
    },
    listCapacity (zone, latest, capacities) {
      return this.readDashboard('listCapacity', { zoneid: zone.id, fetchlatest: latest }, json => {
        if (capacities !== this.statsMap) return
        for (const stat of json?.listcapacityresponse?.capacity || []) {
          if (stat.tag) continue
          const prior = capacities[stat.name]
          if (!prior) {
            capacities[stat.name] = { ...stat }
            continue
          }
          for (const field of ['capacityused', 'capacityallocated', 'capacitytotal']) {
            prior[field] = (prior[field] ?? 0) + (stat[field] ?? 0)
          }
        }
      })
    },
    updateData (zone, latest = false) {
      this.statsMap = {}
      this.physicalCompute = null
      this.capacityLoading = true
      const capacities = this.statsMap
      const zones = zone.id ? [zone] : this.zones.slice(1)
      Promise.all([
        ...zones.map(item => this.listCapacity(item, latest, capacities)),
        this.listClusterCapacity(zone, capacities)
      ]).finally(() => {
        if (capacities === this.statsMap) this.capacityLoading = false
      })

      this.data = {
        pods: 0,
        clusters: 0,
        totalHosts: 0,
        alertHosts: 0,
        pools: 0,
        instances: 0,
        systemvms: 0,
        routers: 0
      }

      this.readDashboard('listPods', { zoneid: zone.id }, json => {
        this.data.pods = json?.listpodsresponse?.count
        if (!this.data.pods) {
          this.data.pods = 0
        }
      })
      this.readDashboard('listHosts', { zoneid: zone.id, listall: true, details: 'min', type: 'routing', page: 1, pagesize: 1 }, json => {
        this.data.totalHosts = json?.listhostsresponse?.count
        if (!this.data.totalHosts) {
          this.data.totalHosts = 0
        }
      })
      this.readDashboard('listHosts', { zoneid: zone.id, listall: true, details: 'min', type: 'routing' }, json => {
        this.data.alertHosts = 0
        for (var i = 0; i < json?.listhostsresponse?.count; i++) {
          if (json?.listhostsresponse?.host[i].state !== 'Up') {
            this.data.alertHosts += 1
          }
        }
        if (!this.data.alertHosts) {
          this.data.alertHosts = 0
        }
      })
      this.readDashboard('listStoragePools', { zoneid: zone.id }, json => {
        this.data.pools = json?.liststoragepoolsresponse?.count
        if (!this.data.pools) {
          this.data.pools = 0
        }
      })
      this.readDashboard('listSystemVms', { zoneid: zone.id }, json => {
        this.data.systemvms = json?.listsystemvmsresponse?.count
        if (!this.data.systemvms) {
          this.data.systemvms = 0
        }
      })
      this.readDashboard('listRouters', { zoneid: zone.id, listall: true, projectid: '-1' }, json => {
        this.data.routers = json?.listroutersresponse?.count
        if (!this.data.routers) {
          this.data.routers = 0
        }
      })
      this.readDashboard('listVirtualMachines', { zoneid: zone.id, listall: true, projectid: '-1', details: 'min', page: 1, pagesize: 1 }, json => {
        this.data.instances = json?.listvirtualmachinesresponse?.count
        if (!this.data.instances) {
          this.data.instances = 0
        }
      })
    },
    listAlerts () {
      const params = {
        page: 1,
        pagesize: 8,
        listall: true
      }

      this.readDashboard('listAlerts', params, json => {
        this.alerts = []

        if (json && json.listalertsresponse && json.listalertsresponse.alert) {
          this.alerts = json.listalertsresponse.alert
        }
      })
    },
    listEvents () {
      const params = {
        page: 1,
        pagesize: 8,
        listall: true
      }

      this.readDashboard('listEvents', params, json => {
        this.events = []

        if (json && json.listeventsresponse && json.listeventsresponse.event) {
          this.events = json.listeventsresponse.event
        }
      })
    },
    getEventColour (event) {
      if (event.level === 'ERROR') {
        return 'red'
      }
      if (event.state === 'Completed') {
        return 'green'
      }
      return 'blue'
    },
    getAlertColour (alert) {
      const alertText = alert.description.toLowerCase()
      if (alertText.includes('fail') || alertText.includes('error')) {
        return 'red'
      }
      return 'blue'
    },
    listZones () {
      this.readDashboard('listZones', { showicon: true }, json => {
        if (json && json.listzonesresponse && json.listzonesresponse.zone) {
          this.zones = json.listzonesresponse.zone
          if (this.zones.length > 0) {
            this.zones.splice(0, 0, { name: this.$t('label.all.zone') })
            this.zoneSelected = this.zones[0]
            this.updateData(this.zones[0])
          }
        }
      })
    },
    changeZone (index) {
      this.zoneSelected = this.zones[index]
      this.updateData(this.zoneSelected)
    },
    filterZone (input, option) {
      return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
    }
  }
}
</script>

<style lang="less" scoped>
.capacity-dashboard {
  &-wrapper {
    display: flex;
    align-items: center;
    gap: 12px;
  }

  &-chart-card-inner {
     text-align: center;
     white-space: nowrap;
     overflow: hidden;
  }

  &-compute-track {
    display: grid;
    grid-template-columns: minmax(0, 1fr) 5em;
    min-height: 22px;
    align-items: center;
    gap: 8px;
    font-variant-numeric: tabular-nums;
  }

  &-compute-details {
    min-height: 1.5em;
    text-align: center;
    overflow-wrap: anywhere;
  }

  &-select {
    flex: 1 1 0;
    min-width: 0;

    .ant-select {
      width: 100%;
    }
  }

  &-actions {
    display: flex;
    flex: none;
    flex-wrap: wrap;
    align-items: center;
    gap: 8px 12px;
  }

  &-mode {
    display: inline-flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 6px;
    color: var(--ui-text-secondary);
    font-size: 14px;
    line-height: 20px;
  }

  &-mode-value {
    display: inline-flex;
    align-items: center;
    min-height: 24px;
    padding-inline: 8px;
    border-radius: 999px;
    background-color: var(--ui-info-bg);
    color: var(--ui-info-text);
    font-size: 13px;
    font-weight: 500;
    line-height: 20px;
  }

  &-button {
    flex: none;
    margin-inline-start: auto;
    white-space: nowrap;
  }

  &-title {
    padding-top: 12px;
    padding-left: 3px;
    white-space: normal;
  }
}

@media (max-width: 600px) {
  .capacity-dashboard {
    &-wrapper {
      flex-wrap: wrap;
      row-gap: 8px;
    }

    &-select,
    &-actions {
      flex: 1 0 100%;
      min-width: 0;
    }
  }
}

.center {
  display: block;
  text-align: center;
}

.capacity-tooltip {
  display: grid;
  gap: 8px;
}

.compute-capacity-tooltip-item {
  display: grid;
  gap: 4px;
}

.compute-capacity-tooltip-divider {
  width: 100%;
  margin: 0;
  border: 0;
  border-top: 1px solid currentColor;
  opacity: 0.3;
}

.capacity-info {
  display: inline-grid;
  place-items: center;
  inline-size: 20px;
  block-size: 20px;
  margin-inline-start: 4px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--ui-text-secondary);
  vertical-align: middle;
  cursor: help;

  &:focus-visible {
    outline: 2px solid var(--ui-action-primary-bg);
  }
}

</style>
