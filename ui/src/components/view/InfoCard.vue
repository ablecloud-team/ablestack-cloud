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
  <a-spin :spinning="loading" :wrapper-class-name="viewportScroll ? 'resource-info-viewport' : undefined">
    <a-card
      class="spin-content"
      :class="{ 'template-info-card': $route.meta.name === 'template' || kmsDetailRoute($route), 'kms-info-card': kmsDetailRoute($route), 'event-info-card': $route.meta.name === 'event' }"
      :bordered="bordered"
      :title="title"
      @contextmenu="handleContextMenu">
      <div class="card-body">
        <div class="resource-summary-header">
          <div class="resource-details">
            <div class="resource-details__name">
              <div
                class="avatar"
                @click="showUploadModal(true)"
                v-clipboard:copy="name" >
                <upload-resource-icon v-if="'uploadResourceIcon' in $store.getters.apis" :visible="showUpload" :resource="resource" @handle-close="showUpload(false)"/>
                <div class="ant-upload-preview" v-if="$showIcon() && !$route.path.includes('zones')">
                  <edit-outlined class="upload-icon"/>
                </div>
                <slot name="avatar">
                  <span v-if="resourceIcon && !['router', 'systemvm', 'volume'].includes($route.path.split('/')[1])">
                    <resource-icon :image="resourceIcon" size="4x" style="margin-right: 5px"/>
                  </span>
                  <span v-else-if="resource.vmtype === 'sharedfsvm'">
                    <file-text-outlined style="font-size: 36px;" />
                  </span>
                  <span v-else>
                    <os-logo v-if="resource.ostypeid || resource.ostypename || resource.osdisplayname || ['guestoscategory'].includes($route.path.split('/')[1])" :osId="resource.ostypeid" :osName="executionOsName || resource.name" size="3x" />
                    <render-icon v-else-if="typeof $route.meta.icon ==='string'" style="font-size: 36px" :icon="$route.meta.icon" />
                    <font-awesome-icon
                      v-else-if="$route.meta.icon && Array.isArray($route.meta.icon)"
                      :icon="$route.meta.icon"
                      size="3x"
                      class="anticon"
                      :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
                    <render-icon v-else style="font-size: 36px" :svgIcon="$route.meta.icon" />
                  </span>
                </slot>
              </div>
              <slot name="name">
                <div v-if="$route.meta.name !== 'ssh' && ['USER.LOGIN', 'USER.LOGOUT', 'ROUTER.HEALTH.CHECKS', 'FIREWALL.CLOSE', 'ALERT.SERVICE.DOMAINROUTER'].includes(resource.name)">{{ $t(resource.name.toLowerCase()) }}</div>
                <div v-else>
                  <h4 class="name">
                    {{ name }}
                  </h4>
                </div>
              </slot>
            </div>
            <slot name="actions">
              <div class="tags">
                <template v-if="$route.meta.name === 'acllist' && resource.id">
                  <AclScopeValue :resource="resource" />
                  <a-tag v-if="aclDisplaySupported($store.getters) && typeof resource.fordisplay === 'boolean'">
                    {{ $t(aclDisplayLabel(resource.fordisplay)) }}
                  </a-tag>
                </template>
                <a-tag v-if="resource.instancename">
                  {{ resource.instancename }}
                </a-tag>
                <a-tag :color="$config.theme['@link-color']" v-if="$route.path.startsWith('/extension') && !resource.isuserdefined">
                  {{ $t('label.inbuilt') }}
                </a-tag>
                <AffinityGroupPolicy v-if="resource.type && $route.meta.name === 'affinitygroup'" :type="resource.type" compact />
                <a-tag v-else-if="resource.type">
                  <span v-if="['USER.LOGIN', 'USER.LOGOUT', 'ROUTER.HEALTH.CHECKS', 'FIREWALL.CLOSE', 'ALERT.SERVICE.DOMAINROUTER'].includes(resource.type)">{{ $t(resource.type.toLowerCase()) }}</span>
                  <span v-else-if="$route.meta.name === 'guestnetwork'">{{ $t(networkTypeLabel(resource.type)) }}</span>
                  <span v-else>
                    {{ resource.type }}
                  </span>
                </a-tag>
                <template v-if="$route.meta.name === 'role' && resource.id">
                  <a-tag>{{ $t(resource.isdefault ? 'label.default' : 'label.role.kind.custom') }}</a-tag>
                  <a-tag>{{ $t(resource.ispublic ? 'label.public' : 'label.role.visibility.private') }}</a-tag>
                </template>
                <a-tag v-if="resource.issourcenat">
                  {{ $t('label.issourcenat') }}
                </a-tag>
                <a-tag v-if="resource.broadcasturi">
                  {{ resource.broadcasturi }}
                </a-tag>
                <a-tag v-if="resource.arch">
                  {{ resource.arch }}
                </a-tag>
                <a-tag v-if="resource.hypervisor">
                  {{ resource.hypervisor }}
                </a-tag>
                <a-tag v-if="resource.haenable">
                  {{ $t('label.haenable') }}
                </a-tag>
                <a-tag v-if="resource.isdynamicallyscalable">
                  {{ $t('label.isdynamicallyscalable') }}
                </a-tag>
                <a-tag v-if="resource.scope">
                  {{ resource.scope }}
                </a-tag>
                <a-tag v-if="resource.version">
                  {{ $route.meta.name === 'kmskey' ? $t('label.kms.current.version', { version: resource.version }) : resource.version }}
                </a-tag>
                <a-tag v-if="resource.internetprotocol && ['IPv6', 'DualStack'].includes(resource.internetprotocol)">
                  {{ resource.internetprotocol ? $t('label.ip.v4.v6') : resource.internetprotocol }}
                </a-tag>
                <a-tag v-if="resource.archived" :color="this.$config.theme['@warning-color']">
                  {{ $t('label.archived') }}
                </a-tag>
                <a-tooltip placement="right" >
                  <template #title>
                    <span>{{ $t('label.view.console') }}</span>
                  </template>
                  <console
                    style="margin-top: -5px;"
                    :resource="resource"
                    size="default"
                    v-if="resource.id"
                  />
                </a-tooltip>
              </div>
            </slot>
          </div>
          <a-divider />
        </div>
        <div v-scroll-activity="viewportScroll && { label: $t('label.summary') }" class="card-content" :tabindex="scrollable ? 0 : undefined" :role="scrollable ? 'region' : undefined" :aria-label="scrollable ? title : undefined">
          <div>
            <div v-if="kmsDetailRoute($route) && typeof resource.enabled === 'boolean'" class="resource-detail-item">
              <div class="resource-detail-item__label">{{ $t('label.status') }}</div>
              <div class="resource-detail-item__details">
                <status :text="String(resource.enabled)" :display-label="$t(resource.enabled ? 'label.enabled' : 'label.disabled')" display-text />
              </div>
            </div>
            <div class="resource-detail-item" v-else-if="(resource.state || resource.status || (['template', 'iso', 'publicip', 'kubernetesiso'].includes($route.meta.name) && resource.id)) && !['zone', 'keypair', 'vpnuser'].includes($route.meta.name)">
          <div class="resource-detail-item__label">{{ $t($route.meta.name === 'kubernetesiso' ? 'label.kubernetes.iso.version.state' : 'label.status') }}</div>
          <div class="resource-detail-item__details">
            <kubernetes-iso-status v-if="$route.meta.name === 'kubernetesiso'" :resource="resource" mode="version" />
            <public-ip-status v-else-if="$route.meta.name === 'publicip'" :value="resource.state" />
            <template-availability v-else-if="['template', 'iso'].includes($route.meta.name)" :kind="$route.meta.name" :record="resource" :observation="$route.meta.name === 'template' ? templateObservation : null" inspectable @show-zones="$emit('show-template-zones')" />
            <backup-progress
              v-else-if="$route.meta.name === 'backup'"
              :record="resource"
              :statusText="resource.status"
              @capabilities-change="resource.capabilities !== $event && $emit('backup-controls-change', { capabilities: $event })"
              @cancellation-change="resource.backupcancellationpending !== $event && $emit('backup-controls-change', { backupcancellationpending: $event })"
              @restore-finished="$emit('backup-controls-change', { restoreoperationpending: false, restorejobstate: $event })" />
            <status v-else-if="isFastCloneSourceFlattenActive(resource)" class="status" :text="resource.state || resource.status" displayText>
              <template #tooltip>
                <div class="clone-fast-flatten-source-tooltip">
                  <div class="clone-fast-flatten-source-tooltip-title">{{ getCloneFastSourceTooltipTitle(resource) }}</div>
                  <div class="clone-fast-flatten-source-tooltip-description">{{ getCloneFastSourceTooltipDescription(resource) }}</div>
                </div>
              </template>
            </status>
            <status v-else-if="$route.meta.name === 's2svpnconn'" class="status" :text="resource.state || ''" :display-label="$t(vpnConnectionState(resource))" display-text />
            <status v-else-if="$route.meta.name === 'systemoffering'" class="status" :text="resource.state" :display-label="$t(systemOfferingStateLabel(resource.state))" display-text />
            <status v-else-if="['role', 'account'].includes($route.meta.name)" class="status" :text="resource.state" :display-label="$t('label.' + resource.state)" display-text />
            <RuntimeCatalogValue v-else-if="$route.meta.name === 'runtimebundle'" group="state" :value="resource.state" status />
            <status v-else class="status" :text="resource.state || resource.status" displayText/>
          </div>
        </div>
        <div class="resource-detail-item" v-if="isFastCloneFlattenActive(resource)">
          <div class="resource-detail-item__label">{{ $t('label.sharedmountpoint.clone.flatten.status') }}</div>
          <div class="resource-detail-item__details resource-detail-item__details--column">
            <div class="clone-fast-flatten-status-row">
              <clone-flatten-control :record="resource" show-status-label />
            </div>
            <div v-if="isFastCloneFlattenVisible(resource) && hasCloneFastFlattenProgress(resource)" class="clone-fast-flatten-progress-row">
              <a-progress
                class="progress-bar clone-fast-flatten-progress"
                size="small"
                :show-info="false"
                :status="getCloneFastStatus(resource) === 'running' ? 'active' : 'normal'"
                :percent="getCloneFastFlattenProgress(resource)" />
              <span class="clone-fast-flatten-percent">
                {{ formatCloneFastFlattenProgress(resource) }}
              </span>
            </div>
          </div>
        </div>
            <div class="resource-detail-item" v-if="resource.apikeyaccess && $route.meta.name === 'accountuser'">
              <div class="resource-detail-item__label">{{ $t('label.apikeyaccess') }}</div>
              <div class="resource-detail-item__details">
                <status class="status" :text="resource.apikeyaccess" :display-label="$route.meta.name === 'account' ? $t(resource.apikeyaccess === 'INHERIT' ? 'label.account.apikey.inherit' : 'label.' + resource.apikeyaccess.toLowerCase()) : ''" displayText/>
              </div>
            </div>
        <div class="resource-detail-item" v-if="resource.allocationstate">
          <div class="resource-detail-item__label">{{ $t('label.allocationstate') }}</div>
          <div class="resource-detail-item__details">
            <status class="status" :text="resource.allocationstate" displayText/>
          </div>
        </div>
        <div class="resource-detail-item" v-if="resource.resourcestate">
          <div class="resource-detail-item__label">{{ $t('label.resourcestate') }}</div>
          <div class="resource-detail-item__details">
            <a-tag v-if="$route.meta.name === 'host'" :color="hostStatusColor(resource.resourcestate)">{{ $t(hostStatusLabel(resource.resourcestate)) }}</a-tag>
            <status v-else class="status" :text="resource.resourcestate" displayText/>
          </div>
        </div>
        <div class="resource-detail-item" v-if="$route.meta.name === 'buckets'">
          <BucketUsageStatus :resource="resource" compact />
        </div>
        <div class="resource-detail-item" v-if="$route.meta.name === 'buckets' && bucketQuotaKB > 0">
          <div class="resource-detail-item__label">사용량</div>
          <div class="resource-detail-item__details">
            <hdd-outlined />
            {{ toSize(Number(resource.size || 0)) }} / {{ resource.quota }} GiB
          </div>
          <div>
            <a-progress
              class="progress-bar"
              size="small"
              status="active"
              :percent="bucketUsagePercent"
              :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% 사용됨'" />
          </div>
        </div>
        <div class="resource-detail-item" v-if="($route.meta.name === 'zone' && resource.id) || ($route.meta.name === 'cluster' && resource.resourcedetails)">
          <div class="resource-detail-item__label">{{ $t('label.haenable') }}</div>
          <div class="resource-detail-item__details">
            <status class="status" :text="zoneFeatureState(resource.resourcedetails?.resourceHAEnabled ?? false)" :display-label="$t(zoneFeatureLabel(resource.resourcedetails?.resourceHAEnabled ?? false))" display-text />
          </div>
        </div>
        <div class="resource-detail-item" v-if="$route.meta.name === 'host' && resource.outofbandmanagement">
          <div class="resource-detail-item__label">{{ $t('label.powerstate') }}</div>
          <div class="resource-detail-item__details">
            <a-tag :color="hostStatusColor(resource.outofbandmanagement.powerstate)">{{ $t(hostStatusLabel(resource.outofbandmanagement.powerstate)) }}</a-tag>
          </div>
        </div>
        <div class="resource-detail-item" v-if="$route.meta.name === 'host' && resource.hostha">
          <div class="resource-detail-item__label">{{ $t('label.haenable') }}</div>
          <div class="resource-detail-item__details">
            <a-tag :color="hostStatusColor(resource.hostha.haenable)">{{ $t(hostStatusLabel(resource.hostha.haenable)) }}</a-tag>
            <a-tag :color="hostStatusColor(resource.hostha.hastate)">{{ $t(hostStatusLabel(resource.hostha.hastate)) }}</a-tag>
          </div>
        </div>
        <div class="resource-detail-item" v-if="('success' in resource) && $route.meta.name === 'webhookdeliveries'">
          <div class="resource-detail-item__label">{{ $t('label.success') }}</div>
          <div class="resource-detail-item__details">
            <status class="status" :text="resource.success ? 'success' : 'error'"/>
          </div>
        </div>
        <div class="resource-detail-item" v-if="resource.drclusterstatus">
          <div class="resource-detail-item__label">{{ $t('label.drclusterstatus') }}</div>
          <div class="resource-detail-item__details">
            <status class="status" :text="resource.drclusterstatus" displayText/>
          </div>
        </div>
        <div class="resource-detail-item" v-if="resource.mirroringagentstatus">
          <div class="resource-detail-item__label">{{ $t('label.mirroringagentstatus') }}</div>
          <div class="resource-detail-item__details">
            <status class="status" :text="resource.mirroringagentstatus" displayText/>
          </div>
        </div>
        <div class="resource-detail-item" v-if="$route.meta.name === 'template' && templateRuntimeToolVisible">
          <router-link to="/runtimebundle">{{ $t('label.runtime.catalog') }}</router-link>
        </div>
        <div v-if="resource.id && $route.meta.name === 'oauthsetting'" class="resource-detail-item">
          <div class="resource-detail-item__label">{{ $t('label.scope') }}</div>
          <div class="resource-detail-item__details">
            <router-link v-if="resource.domainid && 'listDomains' in $store.getters.apis" :to="{ path: '/domain/' + resource.domainid, query: { tab: 'details' } }">{{ resource.domainpath || resource.domainid }}</router-link>
            <span v-else>{{ resource.domainid ? resource.domainpath || resource.domainid : $t('label.oauth.scope.global') }}</span>
          </div>
        </div>
        <div v-if="resource.id && $route.meta.name === 'ldapsetting'" class="resource-detail-item">
          <div class="resource-detail-item__label">{{ $t('label.scope') }}</div>
          <div class="resource-detail-item__details">{{ $t(resource.domainid ? 'label.domain' : 'label.ldap.scope.global') }}</div>
        </div>
        <div class="resource-detail-item" v-if="resource.id && !['vpnuser', 'ldapsetting'].includes($route.meta.name)">
          <div class="resource-detail-item__label">{{ $t('label.id') }}</div>
          <div class="resource-detail-item__details">
            <tooltip-button
              tooltipPlacement="top"
              :tooltip="$t('label.copyid')"
              icon="barcode-outlined"
              type="dashed"
              size="small"
              :copyResource="String(resource.id)"
              @onClick="$message.success($t('label.copied.clipboard'))" />
            <span style="margin-left: 10px;"><copy-label :label="resource.id" /></span>
          </div>
        </div>
            <div class="resource-detail-item" v-if="resource.apikey && resource.secretkey">
              <div class="user-keys">
                <key-outlined />
                <strong>
                  {{ $t('label.apikey') }}
                  <tooltip-button
                    tooltipPlacement="right"
                    :tooltip="$t('label.copy') + ' ' + $t('label.apikey')"
                    icon="CopyOutlined"
                    type="dashed"
                    size="small"
                    @onClick="$message.success($t('label.copied.clipboard'))"
                    :copyResource="resource.apikey" />
                </strong>
                <div>
                  {{ resource.apikey.substring(0, 20) }}...
                </div>
              </div> <br/>
              <div class="user-keys">
                <lock-outlined />
                <strong>
                  {{ $t('label.secretkey') }}
                  <tooltip-button
                    tooltipPlacement="right"
                    :tooltip="$t('label.copy') + ' ' + $t('label.secretkey')"
                    icon="CopyOutlined"
                    type="dashed"
                    size="small"
                    @onClick="$message.success($t('label.copied.clipboard'))"
                    :copyResource="resource.secretkey" />
                </strong>
                <div>
                  {{ resource.secretkey.substring(0, 20) }}...
                </div>
              </div>
            </div>
        <div class="resource-detail-item" v-if="(executionOsName && resource.ostypeid) || (['vm', 'vnfapp'].includes($route.meta.name) && resource.id)">
          <div class="resource-detail-item__label">{{ $t('label.ostypename') }}</div>
          <div class="resource-detail-item__details">
            <span v-if="resource.icon && resource.icon.base64image || images.template || images.iso">
              <resource-icon :image="getImage(images.template || images.iso)" size="1x" style="margin-right: 5px"/>
            </span>
            <os-logo v-else-if="executionOsName && resource.ostypeid" :osId="resource.ostypeid" :osName="executionOsName" size="lg" style="margin-left: -1px" />
            <span style="margin-left: 8px">{{ executionOsName || $t('label.unknown') }}</span>
          </div>
        </div>
        <div class="resource-detail-item" v-if="resource.ipaddress">
          <div class="resource-detail-item__label">{{ $t('label.ip') }}</div>
          <div class="resource-detail-item__details">
            <environment-outlined
              @click="$message.success(`${$t('label.copied.clipboard')} : ${ ipaddress }`)"
              v-clipboard:copy="ipaddress" />
            <router-link v-if="!isStatic && resource.ipaddressid" :to="{ path: '/publicip/' + resource.ipaddressid }">
              <copy-label :label="ipaddress" />
            </router-link>
            <span v-else>
              <span v-if="ipaddress.includes(',')">
                <span
                v-for="(value, index) in ipaddress.split(',')"
                :key="index">
                  <copy-label :label="value" /><br/>
                </span>
              </span>
              <span v-else>
                <copy-label :label="ipaddress" />
              </span>
            </span>
            <a-tooltip
              v-if="ipaddressSource"
              :title="ipaddressSource === 'QGA'
                ? $t('message.representative.ip.qga')
                : $t('message.representative.ip.cloud.fallback')">
              <a-tag
                class="representative-ip-source"
                :color="ipaddressSource === 'QGA' ? 'blue' : 'default'">
                {{ ipaddressSource === 'QGA' ? 'QGA' : $t('label.cloud') }}
                · {{ $t('label.primary.ip') }}
              </a-tag>
            </a-tooltip>
          </div>
        </div>
        <div class="resource-detail-item" v-if="('cpunumber' in resource && 'cpuspeed' in resource) || resource.cputotal || ($route.meta.name === 'kubernetes' && 'cpunumber' in resource)">
          <div class="resource-detail-item__label">{{ $t($route.meta.name === 'kubernetes' ? 'label.cpunumber' : 'label.cpu') }}</div>
          <div class="resource-detail-item__details">
            <font-awesome-icon
              :icon="['fa-solid', 'fa-microchip']"
              class="anticon"
              :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
            <span v-if="'cpunumber' in resource && 'cpuspeed' in resource">{{ resource.cpunumber }} CPU x {{ (resource.cpuspeed / 1000.0).toFixed(2) }} GHz
              <a-tooltip placement="top">
                <template #title>
                  {{ resource.cpuspeed }} MHz
                </template>
                <QuestionCircleOutlined />
              </a-tooltip>
            </span>
            <span v-else-if="$route.meta.name === 'kubernetes'">{{ resource.cpunumber }}</span>
            <span v-else>{{ $route.meta.name === 'zone' ? zoneMetricText(resource.cputotal) || $t('label.unknown') : resource.cputotal }}</span>
            <a-tag v-if="resource.arch" style="margin-left: 10px">
              {{ resource.arch }}
            </a-tag>
          </div>
          <div>
            <a-tooltip v-if="resource.statslastsampled" :title="new Date(resource.statslastsampled).toLocaleString()">
              <a-tag :color="resource.statscollectionstatus === 'STALE' ? 'orange' : 'default'">
                {{ $t(resource.statscollectionstatus === 'STALE' ? 'label.stats.stale' : 'label.stats.last.sample') }}
                {{ new Date(resource.statslastsampled).toLocaleTimeString() }}
              </a-tag>
            </a-tooltip>
            <span v-if="$route.meta.name === 'zone' ? zoneMetricText(resource.cpuused) : resource.cpuused">
              <a-progress
                v-if="resource.cpuused"
                class="progress-bar"
                size="small"
                status="active"
                :percent="parseFloat(resource.cpuused)"
                :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.used')"
              />
            </span>
            <span v-if="$route.meta.name === 'zone' ? zoneMetricText(resource.cpuallocated) : resource.cpuallocated">
              <a-progress
                class="progress-bar"
                size="small"
                :percent="parseFloat(resource.cpuallocated)"
                :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.allocated')"
              />
            </span>
          </div>
        </div>
        <div class="resource-detail-item" v-if="'memory' in resource">
          <div class="resource-detail-item__label">{{ $t('label.memory') }}</div>
          <div class="resource-detail-item__details">
            <font-awesome-icon
              :icon="['fa-solid', 'fa-memory']"
              class="anticon"
              :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
            {{ formatAllocatedMemory(resource.memory) }}
          </div>
          <div>
            <span v-if="resource.memorykbs && resource.memoryintusablekbs">
              <a-progress
                class="progress-bar"
                size="small"
                status="active"
                :percent="Number(parseFloat(100.0 * (resource.memorykbs - resource.memoryintusablekbs) / resource.memorykbs).toFixed(2))"
                :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.used')"
              />
            </span>
            <span v-if="resource.memorykbs && resource.memoryintfreekbs && resource.hypervisor === 'KVM' && $store.getters.userInfo.roletype === 'Admin'">
              <a-progress
                class="progress-bar"
                size="small"
                status="active"
                :percent="Number(parseFloat(100.0 * resource.memoryintfreekbs / resource.memorykbs).toFixed(2))"
                :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.reserved')"
              />
            </span>
          </div>
        </div>
        <div class="resource-detail-item" v-else-if="resource.memorytotalgb">
          <div class="resource-detail-item__label">{{ $t('label.memory') }}</div>
          <div class="resource-detail-item__details">
            <bulb-outlined />
            <span>
              {{ resource.memorytotalgb + ' ' + $t('label.memory') }}
              <a-tooltip placement="top">
                <template #title>
                  {{ (resource.memorytotal/(1024**2)).toFixed(3) }} MB
                </template>
                <QuestionCircleOutlined />
              </a-tooltip>
            </span>
          </div>
          <div>
            <span v-if="resource.memoryusedgb">
              <a-progress
                class="progress-bar"
                size="small"
                status="active"
                :percent="Number(parseFloat(100.0 * parseFloat(resource.memoryusedgb) / parseFloat(resource.memorytotalgb)).toFixed(2))"
                :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.used')"
              />
            </span>
            <span v-if="resource.memoryallocatedgb">
              <a-progress
                class="progress-bar"
                size="small"
                :percent="Number(parseFloat(100.0 * parseFloat(resource.memoryallocatedgb) / parseFloat(resource.memorytotalgb)).toFixed(2))"
                :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.allocated')"
              />
            </span>
          </div>
        </div>
        <div class="resource-detail-item" v-else-if="resource.memorytotal">
          <div class="resource-detail-item__label">{{ $t('label.memory') }}</div>
          <div class="resource-detail-item__details">

            <div style="display: flex; flex-direction: column; width: 100%;">
              <div>
                <bulb-outlined />{{ ($route.meta.name === 'zone' ? zoneMetricText(resource.memorytotal) || $t('label.unknown') : resource.memorytotal) + ' ' + $t('label.memory') }}
              </div>
              <div>
                <span
                  v-if="$route.meta.name === 'zone' ? zoneMetricText(resource.memoryused) : resource.memoryused">
                  <a-progress
                    class="progress-bar"
                    size="small"
                    status="active"
                    :percent="parseFloat(resource.memoryused)"
                    :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.used')" />
                </span>
                <span
                  v-if="$route.meta.name === 'zone' ? zoneMetricText(resource.memoryallocated) : resource.memoryallocated">
                  <a-progress
                    class="progress-bar"
                    size="small"
                    :percent="parseFloat(resource.memoryallocated)"
                    :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.allocated')" />
                </span>
              </div>
            </div>

          </div>
        </div>
            <div class="resource-detail-item" v-if="'gpucardname' in resource && resource.gpucardname !== ''">
              <div class="resource-detail-item__label">{{ $t($route.meta.name === 'vm' ? 'label.vm.gpu.request' : 'label.gpu') }}</div>
              <div class="resource-detail-item__details">
                <font-awesome-icon
                  :icon="['fa-solid', 'fa-microchip']"
                  class="anticon"
                  :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
                <span>
                  {{ resource.gpucount ? resource.gpucount + ' x ' : '' }}
                  <router-link v-if="resource.gpucardid" :to="{ path: '/gpucard/' + resource.gpucardid }">{{ resource.gpucardname}} </router-link>
                  <span v-else>{{ resource.gpucardname }}</span>
                  <router-link v-if="resource.vgpuprofilename !== 'passthrough' && resource.vgpuprofileid" :to="{ path: '/vgpuprofile/' + resource.vgpuprofileid }">{{ ' (' + resource.vgpuprofilename + ')' }}</router-link>
                  <span v-else-if="resource.vgpuprofilename !== 'passthrough' &&resource.vgpuprofilename">{{ ' (' + resource.vgpuprofilename + ')' }}</span>
                  <span v-if="resource.videoram || (resource.maxresolutionx || resource.maxresolutiony)">
                    <br/>{{ ' [' + (resource.videoram ? profileVram(resource.videoram) : '') +  ((resource.videoram && resource.maxresolutionx && resource.maxresolutiony) ? ', ' : '') +
                    (resource.maxresolutionx && resource.maxresolutiony ? resource.maxresolutionx + ' × ' + resource.maxresolutiony : '') + ']' }}
                  </span>
                </span>
              </div>
            </div>
            <div v-if="$route.meta.name === 'zone' && zoneMetricText(resource.gputotal) && Number(resource.gputotal) === 0" class="resource-detail-item">
              <div class="resource-detail-item__label">{{ $t('label.gpu') }}</div>
              <div>{{ $t('label.zone.capacity.unsupported') }}</div>
            </div>
            <div class="resource-detail-item" v-else-if="resource.gputotal">
              <div class="resource-detail-item__label">{{ $t('label.gpu') }}</div>
              <div class="resource-detail-item__details">
                <font-awesome-icon
                  :icon="['fa-solid', 'fa-microchip']"
                  class="anticon"
                  :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
                {{ resource.gputotal + ' ' + $t('label.gpu') }}
              </div>
              <div>
                <span v-if="$route.meta.name === 'zone' ? zoneMetricText(resource.gpuused) : resource.gpuused">
                  <a-progress
                    class="progress-bar"
                    size="small"
                    status="active"
                    :percent="Number(parseFloat(100.0 * parseFloat(resource.gpuused) / parseFloat(resource.gputotal)).toFixed(2))"
                    :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.used')"
                  />
                </span>
              </div>
            </div>
            <SharedFSCapacitySummary v-if="$route.meta.name === 'sharedfs'" :resource="resource" mode="info" />
            <SharedFSBootRecoverySummary v-if="$route.meta.name === 'sharedfs'" :resource="resource" />
            <div class="resource-detail-item" v-else-if="resource.volumes || resource.sizegb">
              <div class="resource-detail-item__label" v-if="$route.meta.name === 'backup'">{{ $t('label.size') }}</div>
              <div class="resource-detail-item__label" v-else>{{ $t('label.disksize') }}</div>
              <div class="resource-detail-item__details">
                <hdd-outlined />
                <span style="width: 100%;" v-if="$route.meta.name === 'vm' && resource.volumes">{{ (resource.volumes.reduce((total, item) => total += item.size, 0) / (1024 * 1024 * 1024.0)).toFixed(2) }} GB Storage</span>
                <span style="width: 100%;" v-else-if="$route.meta.name === 'backup'">
                  {{ $bytesToHumanReadableSize(resource.size) }}
                  <a-tooltip placement="right">
                    <template #title>
                      {{ resource.size }} bytes
                    </template>
                    <QuestionCircleOutlined />
                  </a-tooltip>
                </span>
                <span style="width: 100%;" v-else-if="resource.sizegb || resource.size">{{ resource.sizegb || (resource.size/1024.0) }}</span>
              </div>
              <div style="margin-left: 25px; margin-top: 5px" v-if="resource.diskkbsread && resource.diskkbswrite && resource.diskioread && resource.diskiowrite">
                <a-tag style="margin-bottom: 5px;">{{ $t('label.read') + ' ' + toSize(resource.diskkbsread) }}</a-tag>
                <a-tag style="margin-bottom: 5px;">{{ $t('label.write') + ' ' + toSize(resource.diskkbswrite) }}</a-tag><br/>
                <a-tag style="margin-bottom: 5px;">{{ $t('label.read.io') + ' ' + resource.diskioread }}</a-tag>
                <a-tag>{{ $t('label.writeio') + ' ' + resource.diskiowrite }}</a-tag>
              </div>
            </div>
            <div class="resource-detail-item" v-else-if="$route.meta.name === 'imagestore' && resource.disksizetotal">
              <div class="resource-detail-item__label">{{ $t('label.disksize') }}</div>
              <div class="resource-detail-item__details">
                <hdd-outlined />
                {{ $bytesToHumanReadableSize(resource.disksizeused || 0) }} / {{ $bytesToHumanReadableSize(resource.disksizetotal) }}
              </div>
              <div>
                <a-progress
                  class="progress-bar"
                  size="small"
                  status="active"
                  :percent="imageStoreUsagePercent"
                  :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.used')" />
              </div>
            </div>
            <div class="resource-detail-item" v-else-if="resource.disksizetotalgb">
              <div class="resource-detail-item__label">{{ $t('label.disksize') }}</div>
              <div class="resource-detail-item__details">
                <database-outlined />{{ resource.disksizetotalgb }}
              </div>
              <div>
                <span v-if="resource.disksizeusedgb">
                  <a-progress
                    class="progress-bar"
                    size="small"
                    status="active"
                    :percent="Number(parseFloat(100.0 * parseFloat(resource.disksizeusedgb) / parseFloat(resource.disksizetotalgb)).toFixed(2))"
                    :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.disksizeusedgb')" />
                </span>
                <span v-if="resource.disksizeallocatedgb">
                  <a-progress
                    class="progress-bar"
                    size="small"
                    :percent="Number(parseFloat(100.0 * parseFloat(resource.disksizeallocatedgb) / (parseFloat(resource.disksizetotalgb) *
                      (parseFloat(resource.overprovisionfactor) || 1.0))).toFixed(2))"
                    :format="(percent, successPercent) => parseFloat(percent).toFixed(2) + '% ' + $t('label.disksizeallocatedgb')" />
                </span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="$route.meta.name === 'volume' && resource.kmskey">
              <div class="resource-detail-item__label">{{ $t('label.kms.key') }}</div>
              <div class="resource-detail-item__details">
                <safety-outlined />
                <router-link
                  v-if="resource.kmskeyid && $router.resolve('/kmskey/' + resource.kmskeyid).matched[0].redirect !== '/exception/404'"
                  :to="{ path: '/kmskey/' + resource.kmskeyid }">
                  {{ resource.kmskey }}
                </router-link>
                <span v-else>{{ resource.kmskey }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="$route.meta.name === 'kmskey' && resource.hsmprofile">
              <div class="resource-detail-item__label">{{ $t('label.hsm.profile') }}</div>
              <div class="resource-detail-item__details">
                <safety-outlined />
                <router-link
                  v-if="resource.hsmprofileid && $router.resolve('/hsmprofile/' + resource.hsmprofileid).matched[0].redirect !== '/exception/404'"
                  :to="{ path: '/hsmprofile/' + resource.hsmprofileid }">
                  {{ resource.hsmprofile }}
                </router-link>
                <span v-else>{{ resource.hsmprofile }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.nic || ('networkkbsread' in resource && 'networkkbswrite' in resource)">
              <div class="resource-detail-item__label">{{ $t('label.network') }}</div>
              <div class="resource-detail-item__details resource-detail-item__details--start">
                <wifi-outlined />
                <loading-outlined v-if="vmNetworkSummaryStatus === 'loading'" class="vm-network-access-loading" :aria-label="$t('label.loading')" />
                <div>
                  <div v-if="'networkkbsread' in resource && 'networkkbswrite' in resource">
                    <a-tag><ArrowDownOutlined />RX {{ toSize(resource.networkkbsread) }}</a-tag>
                    <a-tag><ArrowUpOutlined />TX {{ toSize(resource.networkkbswrite) }}</a-tag>
                  </div>
                  <div v-else>{{ resource.nic.length }} NIC(s)</div>
                  <div
                    v-for="(eth, index) in resource.nic"
                    :key="eth.id"
                    style="margin-left: -24px; margin-top: 5px;">
                    <font-awesome-icon
                      :icon="['fa-solid', 'fa-ethernet']"
                      class="anticon"
                      :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
                    <strong>eth{{ index }}</strong>&nbsp;
                    <copy-label :label="eth.ip6address ? eth.ipaddress + ', ' + eth.ip6address : eth.ipaddress" />&nbsp;
                    <a-tag v-if="eth.isdefault">
                      {{ $t('label.default') }}
                    </a-tag ><br/>
                    <span v-if="!isStatic && eth.networkname && eth.networkid">
                      &nbsp;&nbsp;&nbsp;&nbsp;&nbsp;
                      <apartment-outlined/>
                      <router-link
                        v-if="!vmNetworkAccessManaged || vmNetworkSummaryLinks[eth.networkid]"
                        :to="{ path: '/guestnetwork/' + eth.networkid }"
                        custom
                        v-slot="{ href, navigate }">
                        <a
                          class="vm-network-summary-link"
                          :href="canOpenVmNetwork(eth.networkid) ? href : undefined"
                          :aria-disabled="canOpenVmNetwork(eth.networkid) ? undefined : 'true'"
                          @click="canOpenVmNetwork(eth.networkid) && navigate($event)">{{ eth.networkname }}</a>
                      </router-link>
                      <span v-else>{{ eth.networkname }}</span>
                    </span>
                  </div>
                  <a-alert v-if="vmNetworkSummaryStatus === 'error'" class="vm-network-access-error" type="warning" show-icon :message="$t('message.vm.network.lookup.failed')" role="status">
                    <template #description><a-button size="small" @click="fetchVmNetworkAccess()">{{ $t('label.retry') }}</a-button></template>
                  </a-alert>
                </div>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.networks && resource.networks.length > 0">
              <div class="resource-detail-item__label">{{ $t('label.networks') }}</div>
              <div class="resource-detail-item__details resource-detail-item__details--start">
                <div>
                  <div
                    v-for="network in resource.networks"
                    :key="network.id"
                    style="margin-top: 5px;">
                    <font-awesome-icon
                      :icon="['fa-solid', 'fa-ethernet']"
                      class="anticon"
                      :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
                    {{ network.name }}
                    <span v-if="resource.defaultnetworkid === network.id">
                      ({{ $t('label.default') }})
                    </span>
                  </div>
                </div>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.loadbalancer">
              <div class="resource-detail-item__label">{{ $t('label.loadbalancerrule') }}</div>
              <div class="resource-detail-item__details">
                <api-outlined />
                <span>{{ resource.loadbalancer.name }} ( {{ resource.loadbalancer.publicip }}:{{ resource.loadbalancer.publicport }})</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="$route.meta.name !== 'vpnuser' && (resource.projectid || resource.projectname)">
              <div class="resource-detail-item__label">{{ $t('label.project') }}</div>
              <div class="resource-detail-item__details">
                <span v-if="images.project">
                  <resource-icon :image="getImage(images.project)" size="1x" style="margin-right: 5px"/>
                </span>
                <project-outlined v-else />
                <router-link v-if="!isStatic && resource.projectid && ($route.meta.name !== 'snapshot' || 'listProjects' in $store.getters.apis)" :to="{ path: '/project/' + resource.projectid }">{{ resource.project || resource.projectname || resource.projectid }}</router-link>
                <span v-else>{{ resource.projectname || resource.projectid }}</span>
              </div>
            </div>

            <div class="resource-detail-item">
              <slot name="details">
              </slot>
            </div>

            <div class="resource-detail-item" v-if="resource.groupid">
              <div class="resource-detail-item__label">{{ $t('label.group') }}</div>
              <div class="resource-detail-item__details">
                <gold-outlined />
                <router-link :to="{ path: '/vmgroup/' + resource.groupid }">{{ resource.group || resource.groupid }}</router-link>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.autoscalevmgroupid">
              <div class="resource-detail-item__label">{{ $t('label.autoscalevmgroupname') }}</div>
              <div class="resource-detail-item__details">
                <gold-outlined />
                <router-link :to="{ path: '/autoscalevmgroup/' + resource.autoscalevmgroupid }">{{ resource.autoscalevmgroupname || resource.autoscalevmgroupid }}</router-link>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.keypairs && resource.keypairs.length > 0">
              <div class="resource-detail-item__label">{{ $t('label.keypairs') }}</div>
              <div class="resource-detail-item__details">
                <div>
                  <div
                    v-for="keypair in keypairs"
                    :key="keypair"
                    style="margin-top: 5px;">
                    <key-outlined />
                    <router-link :to="sshKeyPairNameLink(keypair, resource)" style="margin-right: 5px">{{ keypair }}</router-link>
                  </div>
                </div>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.resourcetype && resource.resourceid && routeFromResourceType">
              <div class="resource-detail-item__label">{{ $t('label.resource') }}</div>
              <div class="resource-detail-item__details">
                <resource-label :resourceType="resource.resourcetype" :resourceId="resource.resourceid" :resourceName="resource.resourcename" />
              </div>
            </div>
            <div class="resource-detail-item" v-if="(resource.virtualmachineid || $route.meta.name === 'publicip') && $route.meta.name !== 'snapshot'">
              <div class="resource-detail-item__label">{{ $t('label.vmname') }}</div>
              <div class="resource-detail-item__details">
                <network-ip-vm-link v-if="$route.meta.name === 'publicip'" :record="resource" />
                <template v-else>
                  <desktop-outlined />
                  <router-link v-if="volumeVmPath(resource, $router)" :to="{ path: volumeVmPath(resource, $router) }">{{ resource.vmname || resource.vm || resource.virtualmachinename || resource.virtualmachineid }} </router-link>
                  <span v-else>{{ resource.vmname || resource.virtualmachinename || resource.virtualmachineid }}</span>
                </template>
                <status class="status status--end" :text="resource.vmstate" v-if="resource.vmstate"/>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.volumeid && $route.meta.name !== 'snapshot'">
              <div class="resource-detail-item__label">{{ $t('label.volume') }}</div>
              <div class="resource-detail-item__details">
                <hdd-outlined />
                <router-link v-if="validLinks.volume && ($route.meta?.name !== 'snapshotpolicy' || policyVolumePath(resource, $store.getters.apis))" :to="$route.meta?.name === 'snapshotpolicy' ? policyVolumePath(resource, $store.getters.apis) : { path: '/volume/' + resource.volumeid }">{{ resource.volumename || resource.volume || resource.volumeid }} </router-link>
                <span v-else>{{ resource.volumename || resource.volume || resource.volumeid }}</span>
              </div>
            </div>
            <template v-if="$route.meta.name === 'publicip'">
              <div v-for="field in ['networkid', 'associatednetworkname', 'vpcname', 'fordisplay']" :key="field" class="resource-detail-item">
                <div class="resource-detail-item__label">{{ $t(publicIpFieldLabel(field)) }}</div>
                <div class="resource-detail-item__details"><PublicIpDetailValue :resource="resource" :field="field" compact /></div>
              </div>
            </template>
            <div class="resource-detail-item" v-if="$route.meta.name !== 'publicip' && resource.associatednetworkid">
              <div class="resource-detail-item__label">{{ $t('label.associatednetwork') }}</div>
              <div class="resource-detail-item__details">
                <wifi-outlined />
                <router-link :to="{ path: '/guestnetwork/' + resource.associatednetworkid }">{{ resource.associatednetworkname || resource.associatednetwork || resource.associatednetworkid }} </router-link>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.sourceipaddressnetworkid">
              <div class="resource-detail-item__label">{{ $t('label.network') }}</div>
              <div class="resource-detail-item__details">
                <wifi-outlined />
                <router-link :to="{ path: '/guestnetwork/' + resource.sourceipaddressnetworkid }">{{ resource.sourceipaddressnetworkname || resource.sourceipaddressnetworkid }} </router-link>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.guestnetworkid">
              <div class="resource-detail-item__label">{{ $t('label.guestnetwork') }}</div>
              <div class="resource-detail-item__details">
                <gateway-outlined />
                <router-link :to="{ path: '/guestnetwork/' + resource.guestnetworkid }">{{ resource.guestnetworkname || resource.guestnetworkid }} </router-link>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.publicip">
              <div class="resource-detail-item__label">{{ $t('label.public.ip') }}</div>
              <div class="resource-detail-item__details">
                <gateway-outlined />
                <router-link v-if="resource.publicipid" :to="{ path: '/publicip/' + resource.publicipid }">{{ resource.publicip }} </router-link>
                <copy-label v-if="resource.publicipid" :copyValue="resource.publicip" :showIcon=true />
                <copy-label v-else :label="resource.publicip" />
              </div>
            </div>
            <div class="resource-detail-item" v-if="!['publicip', 'acllist'].includes($route.meta.name) && resource.vpcid">
              <div class="resource-detail-item__label">{{ $t('label.vpcname') }}</div>
              <div class="resource-detail-item__details">
                <span v-if="images.vpc">
                  <resource-icon :image="images.vpc" size="1x" style="margin-right: 5px"/>
                </span>
                <deployment-unit-outlined v-else />
                <router-link :to="{ path: '/vpc/' + resource.vpcid }">{{ resource.vpcname || resource.vpcid }}</router-link>
              </div>
            </div>

            <div class="resource-detail-item" v-if="resource.aclid">
              <div class="resource-detail-item__label">{{ $t('label.aclid') }}</div>
              <div class="resource-detail-item__details">
                <span v-if="images.acl">
                  <resource-icon :image="images.acl" size="1x" style="margin-right: 5px"/>
                </span>
                <deployment-unit-outlined v-else />
                <router-link :to="{ path: '/acllist/' + resource.aclid }">{{ resource.aclname || resource.aclid }}</router-link>
              </div>
            </div>

            <div class="resource-detail-item" v-if="resource.affinitygroup && resource.affinitygroup.length > 0">
              <div class="resource-detail-item__label">{{ $t('label.affinitygroup') }}</div>
              <SwapOutlined />
              <span
                v-for="(group, index) in resource.affinitygroup"
                :key="group.id"
              >
                <router-link :to="{ path: '/affinitygroup/' + group.id }">{{ group.name }}</router-link>
                <span v-if="index + 1 < resource.affinitygroup.length">, </span>
              </span>
            </div>
            <div class="resource-detail-item" v-if="resource.templateid">
              <div class="resource-detail-item__label">{{ resource.templateformat === 'ISO'? $t('label.vmiso.source') : $t($route.meta.name === 'kubernetes' ? 'label.cks.cluster.default.template' : 'label.templatename') }}</div>
              <div class="resource-detail-item__details">
                <resource-icon v-if="images.template || images.guestoscategory" :image="images.template || images.guestoscategory" size="1x" style="margin-right: 5px"/>
                <SaveOutlined v-else />
                <router-link v-if="validLinks.template" :to="{ path: (resource.templateformat === 'ISO' ? '/iso/' : '/template/') + resource.templateid }">{{ resource.templatedisplaytext || resource.templatename || resource.templateid }} </router-link>
                <span v-else>{{ resource.templatedisplaytext || resource.templatename || resource.templateid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-for="template in kubernetesNodeTemplates" :key="template.role">
              <div class="resource-detail-item__label">{{ $t(template.label) }}</div>
              <div class="resource-detail-item__details">
                <SaveOutlined />
                <router-link v-if="validLinks.template" :to="{ path: '/template/' + template.id }">{{ template.name || template.id }}</router-link>
                <span v-else>{{ template.name || template.id }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="attachedIsoRows.length && $route.meta.name !== 'kubernetesiso'">
              <div class="resource-detail-item__label">{{ $t('label.isoname') }}</div>
              <div class="resource-detail-item__details" v-for="iso in attachedIsoRows" :key="iso.id">
                <router-link v-if="'listIsos' in $store.getters.apis" :to="{ path: '/iso/' + iso.id }">{{ iso.displaytext || iso.name || iso.id }}</router-link>
                <span v-else>{{ iso.displaytext || iso.name || iso.id }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.serviceofferingname && resource.serviceofferingid">
              <div class="resource-detail-item__label" v-if="$route.meta.name === 'router' || $route.meta.name === 'systemvm'">{{ $t('label.system.offering') }}</div>
              <div class="resource-detail-item__label" v-else >{{ $t('label.serviceofferingname') }}</div>
              <div class="resource-detail-item__details">
                <cloud-outlined />
                <router-link v-if="!isStatic && ($route.meta.name === 'router' || $route.meta.name === 'systemvm')" :to="{ path: '/systemoffering/' + resource.serviceofferingid}">{{ resource.serviceofferingname || resource.serviceofferingid }} </router-link>
                <router-link v-else-if="$router.resolve('/computeoffering/' + resource.serviceofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/computeoffering/' + resource.serviceofferingid }">{{ resource.serviceofferingname || resource.serviceofferingid }} </router-link>
                <span v-else>{{ resource.serviceofferingname || resource.serviceofferingid }}</span>
                <span v-if="resource.leaseduration !== undefined">
                  <a-tooltip>
                    <template #title>{{ $t('label.remainingdays')  + ": " + getRemainingLeaseText(record.leaseduration) }}</template>
                    <field-time-outlined
                      :style="{
                        color: $store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' },
                        fontSize: '20px',
                        paddingLeft: '5px'
                      }"/>
                  </a-tooltip>
                </span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.controlofferingname && resource.controlofferingid">
              <div class="resource-detail-item__label">{{ $t('label.service.offering.controlnodes') }}</div>
              <div class="resource-detail-item__details">
                <cloud-outlined />
                <router-link v-if="!isStatic && ($route.meta.name === 'router' || $route.meta.name === 'systemvm')" :to="{ path: '/systemoffering/' + resource.controlofferingid}">{{ resource.controlofferingname || resource.controlofferingid }} </router-link>
                <router-link v-else-if="$router.resolve('/computeoffering/' + resource.controlofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/computeoffering/' + resource.controlofferingid }">{{ resource.controlofferingname || resource.controlofferingid }} </router-link>
                <span v-else>{{ resource.controlofferingname || resource.controlofferingid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.workerofferingname && resource.workerofferingid">
              <div class="resource-detail-item__label">{{ $t('label.service.offering.workernodes') }}</div>
              <div class="resource-detail-item__details">
                <cloud-outlined />
                <router-link v-if="!isStatic && ($route.meta.name === 'router' || $route.meta.name === 'systemvm')" :to="{ path: '/systemoffering/' + resource.workerofferingid}">{{ resource.workerofferingname || resource.workerofferingid }} </router-link>
                <router-link v-else-if="$router.resolve('/computeoffering/' + resource.workerofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/computeoffering/' + resource.workerofferingid }">{{ resource.workerofferingname || resource.workerofferingid }} </router-link>
                <span v-else>{{ resource.workerofferingname || resource.workerofferingid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.etcdofferingname && resource.etcdofferingid">
              <div class="resource-detail-item__label">{{ $t('label.service.offering.etcdnodes') }}</div>
              <div class="resource-detail-item__details">
                <cloud-outlined />
                <router-link v-if="!isStatic && ($route.meta.name === 'router' || $route.meta.name === 'systemvm')" :to="{ path: '/systemoffering/' + resource.etcdofferingid}">{{ resource.etcdofferingname || resource.etcdofferingid }} </router-link>
                <router-link v-else-if="$router.resolve('/computeoffering/' + resource.etcdfferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/computeoffering/' + resource.etcdofferingid }">{{ resource.etcdofferingname || resource.etcdofferingid }} </router-link>
                <span v-else>{{ resource.etcdofferingname || resource.etcdofferingid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.rootdiskofferingid && resource.rootdiskofferingdisplaytext || resource.datadiskofferingid && resource.datadiskofferingdisplaytext">
              <div class="resource-detail-item__label">{{ $t('label.diskoffering') }}</div>
              <div class="resource-detail-item__details">
                <hdd-outlined />
                <div v-if="resource.rootdiskofferingid">
                  <router-link v-if="!isStatic && $router.resolve('/diskoffering/' + resource.rootdiskofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/diskoffering/' + resource.rootdiskofferingid }">{{ resource.rootdiskofferingdisplaytext }}</router-link>
                  <span v-else>{{ resource.rootdiskofferingdisplaytext }}</span>
                </div>
                <span v-if="resource.rootdiskofferingid && resource.datadiskofferingid">&nbsp;|&nbsp;</span>
                <div v-if="resource.datadiskofferingid">
                  <router-link v-if="!isStatic && $router.resolve('/diskoffering/' + resource.datadiskofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/diskoffering/' + resource.datadiskofferingid }">{{ resource.datadiskofferingdisplaytext }}</router-link>
                  <span v-else>{{ resource.datadiskofferingdisplaytext }}</span>
                </div>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.backupofferingid">
              <div class="resource-detail-item__label">{{ $t('label.backupofferingid') }}</div>
              <cloud-upload-outlined />
              <router-link v-if="!isStatic && $router.resolve('/backupoffering/' + resource.backupofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/backupoffering/' + resource.backupofferingid }">{{ resource.backupofferingname || resource.backupofferingid }} </router-link>
              <span v-else>{{ resource.backupofferingname || resource.backupofferingid }}</span>
            </div>
            <div class="resource-detail-item" v-if="resource.networkofferingid">
              <div class="resource-detail-item__label">{{ $t('label.networkofferingid') }}</div>
              <div class="resource-detail-item__details">
                <wifi-outlined />
                <router-link v-if="!isStatic && $router.resolve('/networkoffering/' + resource.networkofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/networkoffering/' + resource.networkofferingid }">{{ resource.networkofferingname || resource.networkofferingid }} </router-link>
                <span v-else>{{ resource.networkofferingname || resource.networkofferingid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.vpcofferingid">
              <div class="resource-detail-item__label">{{ $t('label.vpcoffering') }}</div>
              <div class="resource-detail-item__details">
                <DeploymentUnitOutlined />
                <router-link v-if="!isStatic && $router.resolve('/vpcoffering/' + resource.vpcofferingid).matched[0].redirect !== '/exception/404'" :to="{ path: '/vpcoffering/' + resource.vpcofferingid }">{{ resource.vpcofferingname || resource.vpcofferingid }} </router-link>
                <span v-else>{{ resource.vpcofferingname || resource.vpcofferingid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.storageid">
              <div class="resource-detail-item__label">{{ $t('label.storagepool') }}</div>
              <div class="resource-detail-item__details">
                <database-outlined />
                <router-link v-if="!isStatic && $router.resolve('/storagepool/' + encodeURIComponent(resource.storageid)).matched[0].redirect !== '/exception/404'" :to="{ path: '/storagepool/' + encodeURIComponent(resource.storageid) }">{{ resource.storage || resource.storageid }} </router-link>
                <span v-else>{{ resource.storage || resource.storageid }}</span>
                <a-tag style="margin-left: 5px;" v-if="resource.storagetype">
                  {{ resource.storagetype }}
                </a-tag>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.hostid">
              <div class="resource-detail-item__label">{{ $t('label.hostname') }}</div>
              <div class="resource-detail-item__details">
                <desktop-outlined />
                <router-link v-if="!isStatic && $router.resolve('/host/' + resource.hostid).matched[0].redirect !== '/exception/404'" :to="{ path: '/host/' + resource.hostid }">{{ resource.hostname || resource.hostid }} </router-link>
                <span v-else>{{ resource.hostname || resource.hostid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.clusterid">
              <div class="resource-detail-item__label">{{ $t('label.clusterid') }}</div>
              <div class="resource-detail-item__details">
                <cluster-outlined />
                <router-link v-if="!isStatic && $router.resolve('/cluster/' + resource.clusterid).matched[0].redirect !== '/exception/404'" :to="{ path: '/cluster/' + resource.clusterid }">{{ resource.clustername || resource.cluster || resource.clusterid }}</router-link>
                <span v-else>{{ resource.clustername || resource.cluster || resource.clusterid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.podid">
              <div class="resource-detail-item__label">{{ $t('label.podid') }}</div>
              <div class="resource-detail-item__details">
                <appstore-outlined />
                <router-link v-if="!isStatic && $router.resolve('/pod/' + resource.podid).matched[0].redirect !== '/exception/404'" :to="{ path: '/pod/' + resource.podid }">{{ resource.podname || resource.pod || resource.podid }}</router-link>
                <span v-else>{{ resource.podname || resource.pod || resource.podid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.zoneid && !['template', 'iso', 'snapshot', 'kubernetesiso'].includes($route.path.split('/')[1])">
              <div class="resource-detail-item__label">{{ $t('label.zone') }}</div>
              <div class="resource-detail-item__details">
                <span v-if="images.zone">
                  <resource-icon :image="images.zone" size="1x" style="margin-right: 5px"/>
                </span>
                <global-outlined v-else />
                <router-link v-if="!isStatic && $router.resolve('/zone/' + resource.zoneid).matched[0].redirect !== '/exception/404'" :to="$route.meta.name === 'physicalnetwork' ? physicalNetworkZoneLocation($route, resource.zoneid) : { path: '/zone/' + resource.zoneid }">{{ resource.zone || resource.zonename || resource.zoneid }}</router-link>
                <router-link v-else-if="$router.resolve('/zones/' + resource.zoneid).matched[0].redirect !== '/exception/404'" :to="{ path: '/zones/' + resource.zoneid }">{{ resource.zone || resource.zonename || resource.zoneid }}</router-link>
                <span v-else>{{ resource.zone || resource.zonename || resource.zoneid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.userdataname">
              <div class="resource-detail-item__label">{{ $t('label.user.data') }}</div>
              <div class="resource-detail-item__details">
                <solution-outlined />
                <router-link v-if="!isStatic && $router.resolve('/userdata/' + resource.userdataid).matched[0].redirect !== '/exception/404'" :to="{ path: '/userdata/' + resource.userdataid }">{{ resource.userdataname || resource.userdataid }}</router-link>
                <span v-else>{{ resource.userdataname || resource.userdataid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.extensionid">
              <div class="resource-detail-item__label">{{ $t('label.extensionid') }}</div>
              <div class="resource-detail-item__details">
                <appstore-add-outlined />
                <router-link v-if="$router.resolve('/extension/' + resource.extensionid).matched[0].redirect !== '/exception/404'" :to="{ path: '/extension/' + resource.extensionid }">{{ resource.extensionname || resource.extensionid }}</router-link>
                <span v-else>{{ resource.extensionname || resource.extensionid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.owner">
              <div class="resource-detail-item__label">{{ $t('label.owners') }}</div>
              <div class="resource-detail-item__details">
                <user-outlined />
                <template v-for="(item, idx) in resource.owner" :key="idx">
                  <span style="margin-right:5px">
                    <span v-if="$store.getters.userInfo.roletype !== 'User'">
                      <router-link v-if="!isStatic && 'user' in item" :to="{ path: '/accountuser', query: { username: item.user, domainid: resource.domainid }}">{{ item.account + '(' + item.user + ')' }}</router-link>
                      <router-link v-else :to="{ path: '/account', query: { name: item.account, domainid: resource.domainid } }">{{ item.account }}</router-link>
                    </span>
                    <span v-else>{{ item.user ? item.account + '(' + item.user + ')' : item.account }}</span>
                  </span>
                </template>
              </div>
            </div>
            <div class="resource-detail-item" v-if="$route.meta.name !== 'vpnuser' && resource.account && !resource.account.startsWith('PrjAcct-')">
              <div class="resource-detail-item__label">{{ $t('label.account') }}</div>
              <div class="resource-detail-item__details">
                <span v-if="images.account">
                  <resource-icon :image="images.account" size="1x" style="margin-right: 5px"/>
                </span>
                <user-outlined v-else />
                <router-link v-if="!isStatic && $store.getters.userInfo.roletype !== 'User' && ($route.meta.name !== 'snapshot' || 'listAccounts' in $store.getters.apis)" :to="{ path: '/account', query: { name: resource.account, domainid: resource.domainid } }">{{ resource.account }}</router-link>
                <span v-else>{{ resource.account }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.userid && $route.meta.name === 'keypair'">
              <div class="resource-detail-item__label">{{ $t('label.user') }}</div>
              <div class="resource-detail-item__details">
                <user-outlined />
                <router-link v-if="!isStatic && $router.resolve('/accountuser/' + resource.userid).matched[0].redirect !== '/exception/404'" :to="{ path: '/accountuser/' + resource.userid }">{{ resource.username }}</router-link>
                <span v-else>{{ resource.username }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.roleid">
              <div class="resource-detail-item__label">{{ $t('label.role') }}</div>
              <div class="resource-detail-item__details">
                <idcard-outlined />
                <router-link v-if="!isStatic && $router.resolve('/role/' + resource.roleid).matched[0].redirect !== '/exception/404'" :to="{ path: '/role/' + resource.roleid }">{{ resource.rolename || resource.role || resource.roleid }}</router-link>
                <span v-else>{{ resource.rolename || resource.role || resource.roleid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="!['vpnuser', 'ldapsetting', 'oauthsetting'].includes($route.meta.name) && resource.domainid">
              <div class="resource-detail-item__label">{{ $t('label.domain') }}</div>
              <div class="resource-detail-item__details">
                <resource-icon v-if="images.domain" :image="images.domain" size="1x" style="margin-right: 5px"/>
                <block-outlined v-else />
                <router-link v-if="!isStatic && $store.getters.userInfo.roletype !== 'User' && ($route.meta.name !== 'snapshot' || 'listDomains' in $store.getters.apis)" :to="{ path: '/domain/' + resource.domainid, query: { tab: 'details'}  }">{{ resource.domain || resource.domainid }}</router-link>
                <span v-else>{{ resource.domain || resource.domainid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.currency">
              <div class="resource-detail-item__label">{{ $t('label.currency') }}</div>
              <div class="resource-detail-item__details">
                <span>{{ resource.currency }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.balance">
              <div class="resource-detail-item__label">{{ $t('label.quota.current.balance') }}</div>
              <div class="resource-detail-item__details">
                <span>{{ resource.balance }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.payloadurl">
              <div class="resource-detail-item__label">{{ $t('label.payloadurl') }}</div>
              <div class="resource-detail-item__details">
              <link-outlined/>
                <a v-if="!isStatic" :href="resource.payloadurl">{{ resource.payloadurl }}</a>
                <span v-else>{{ resource.payloadurl }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.webhookid">
              <div class="resource-detail-item__label">{{ $t('label.webhook') }}</div>
              <div class="resource-detail-item__details">
                <node-index-outlined />
                <router-link v-if="!isStatic && $router.resolve('/webhook/' + resource.webhookid).matched[0].redirect !== '/exception/404'" :to="{ path: '/webhook/' + resource.webhookid }">{{ resource.webhookname || resource.webhookid }}</router-link>
                <span v-else>{{ resource.webhookname || resource.webhookid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.boottype">
              <div class="resource-detail-item__label">{{ $t('label.boottype') }}</div>
              <div class="resource-detail-item__details">
                <span>{{ resource.boottype }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.bootmode">
              <div class="resource-detail-item__label">{{ $t('label.bootmode') }}</div>
              <div class="resource-detail-item__details">
                <span>{{ resource.bootmode }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.managementserverid">
              <div class="resource-detail-item__label">{{ $t('label.management.servers') }}</div>
              <div class="resource-detail-item__details">
                <rocket-outlined />
                <router-link v-if="!isStatic && $router.resolve('/managementserver/' + resource.managementserverid).matched[0].redirect !== '/exception/404'" :to="{ path: '/managementserver/' + resource.managementserverid }">{{ resource.managementserver || resource.managementserverid }}</router-link>
                <span v-else>{{ resource.managementserver || resource.managementserverid }}</span>
              </div>
            </div>
            <div class="resource-detail-item" v-if="$route.meta?.name === 'event' && resource.username">
              <div class="resource-detail-item__label">{{ $t('label.username') }}</div>
              <div class="resource-detail-item__details"><user-outlined />{{ resource.username }}</div>
            </div>
            <div class="resource-detail-item" v-if="resource.created && !['template', 'iso'].includes($route.path.split('/')[1])">
              <div class="resource-detail-item__label">{{ $t('label.created') }}</div>
              <div class="resource-detail-item__details">
                <calendar-outlined />{{ $toLocaleDate(resource.created) }}
              </div>
            </div>
            <div class="resource-detail-item" v-if="resource.lastupdated">
              <div class="resource-detail-item__label">{{ $t('label.last.updated') }}</div>
              <div class="resource-detail-item__details">
                <calendar-outlined />{{ $toLocaleDate(resource.lastupdated) }}
              </div>
            </div>
          </div>
          <div class="resource-detail-item" v-if="'leaseduration' in resource && resource.leaseduration !== undefined">
            <div class="resource-detail-item__label">{{ $t('label.leaseduration') }}</div>
            <div class="resource-detail-item__details">
              <field-time-outlined
                    :style="{
                      color: $store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' },
                      fontSize: '20px'
                    }"/>
              {{ resource.leaseduration + ' ' + $t('label.days') }}
            </div>
          </div>
          <div class="resource-detail-item" v-if="'leaseexpiryaction' in resource && resource.leaseexpiryaction !== undefined">
            <div class="resource-detail-item__label">{{ $t('label.leaseexpiryaction') }}</div>
            <div class="resource-detail-item__details">
              <font-awesome-icon
                :icon="['fa-solid', 'fa-circle-xmark']"
                class="anticon"
                :style="[$store.getters.darkMode ? { color: 'rgba(255, 255, 255, 0.65)' } : { color: '#888' }]" />
              {{ resource.leaseexpiryaction }}
            </div>
          </div>
          <div v-if="$route.meta?.name === 'extension'" class="resource-detail-item">
            <strong>{{ $t('label.pathready') }}</strong>
            <div><a-tag :color="resource.pathready ? 'success' : 'default'">{{ $t(resource.pathready ? 'label.yes' : 'label.no') }}</a-tag></div>
          </div>
          <div class="account-center-tags" :class="{ 'account-related-actions': $route.meta.name === 'account' }" v-if="$route.meta.related">
            <a-divider/>
            <div v-for="item in $route.meta.related" :key="item.path">
              <router-link
                v-if="(item.show === undefined || item.show(resource)) && $router.resolve('/' + item.name).matched[0].redirect !== '/exception/404'"
                :to="{ name: item.name, query: getRouterQuery(item) }">
                <a-button style="margin-right: 10px">
                  <template #icon>
                    <render-icon :icon="$router.resolve('/' + item.name).meta.icon" />
                  </template>
                  {{ this.$localStorage.get('LOCALE') == 'ko_KR'? $t(item.title) + ' ' + $t('label.view') : $t('label.view') + ' ' + $t(item.title) }}
                </a-button>
              </router-link>
            </div>
            <image-deploy-instance-button
              v-if="'deployVirtualMachine' in $store.getters.apis && ['template', 'iso'].includes($route.meta.name)"
              :resource="resource"
              :osCategoryId="osCategoryId" />
          </div>

          <template v-if="$route.meta?.name === 'domain' && resource.path">
            <div class="resource-detail-item">
              <strong>{{ $t('label.path') }}</strong>
              <div class="domain-card-path">{{ resource.path }}</div>
            </div>
            <div v-if="resource.parentdomainid" class="resource-detail-item">
              <strong>{{ $t('label.parentdomainname') }}</strong>
              <div>{{ resource.parentdomainname || resource.parentdomainid }}</div>
            </div>
          </template>

          <resource-tags
            v-if="!isStatic && resourceType && tagsSupportingResourceTypes.includes(resourceType) && 'listTags' in $store.getters.apis"
            :resource="resource"
            :resource-type="resourceType"
            :can-edit="isAdminOrOwner()" />
        </div>
        <div class="card-footer" v-if="footerVisible">
          <slot name="footer-content"></slot>
        </div>
      </div>
    </a-card>
    <ResourceContextMenu
      v-if="showContextQuickView"
      :actions="contextMenuActions"
      :resource="resource"
      :position="contextQuickViewPosition"
      @close="closeContextQuickView"
      @exec-action="handleContextAction" />
  </a-spin>
</template>

<script>
import { formatAllocatedMemory } from '@/utils/units'
import { profileVram } from '@/utils/gpuPresentation'
import scrollActivity from '@/utils/scrollActivity'
import { hostStatusColor, hostStatusLabel } from '@/utils/hostPresentation'
import { systemOfferingStateLabel } from '@/utils/systemOfferingTypes'
import { physicalNetworkZoneLocation, zoneFeatureLabel, zoneFeatureState, zoneMetricText } from '@/utils/zone'
import AclScopeValue from '@/components/view/AclScopeValue'
import { aclDisplayLabel, aclDisplaySupported } from '@/utils/vpcAclAccess'
import { eventDisplayTitle, eventTimelineQuery, isEventDetailRoute } from '@/utils/eventTimeline'
import { kmsRelations, kmsRelatedFilter } from '@/utils/kmsRelated'
import { kmsDetailRoute } from '@/utils/kmsNavigation'
import { isStorageServiceTemplate, canReadTemplateRuntimeCatalog } from '@/utils/templateDetails'
import { networkTypeLabel } from '@/utils/networkLifecycle'
import { vmNetworkAccessMixin, vmNetworkRouteFamily } from '@/utils/vmNetworkAccess'
import { offeringNetworkQuery } from '@/utils/guestNetworkSearch'
import SharedFSCapacitySummary from '@/views/storage/SharedFSCapacitySummary.vue'
import SharedFSBootRecoverySummary from '@/views/storage/SharedFSBootRecoverySummary.vue'

import { volumeVmPath } from '@/utils/storageUi'
import PublicIpDetailValue from '@/components/widgets/PublicIpDetailValue'
import { publicIpFieldLabel } from '@/utils/publicIpDetails'
import NetworkIpVmLink from '@/components/widgets/NetworkIpVmLink'
import PublicIpStatus from '@/components/widgets/PublicIpStatus'
import { policyVolumePath } from '@/utils/snapshotPolicyDetail'
import { creationVmOsName } from '@/utils/creationVmPresentation'
import BucketUsageStatus from '@/components/view/BucketUsageStatus'
import AffinityGroupPolicy from '@/views/compute/AffinityGroupPolicy'
import { sshKeyPairNameLink, sshKeyPairVmQuery } from '@/utils/sshKeyPairIdentity'
import { attachedIsos } from '@/utils/vmIsoActions'
import { getAPI } from '@/api'
import ResourceTags from '@/components/view/ResourceTags'
import { createPathBasedOnVmType } from '@/utils/plugins'
import { validateLinksAsync } from '@/utils/links'
import Console from '@/components/widgets/Console'
import OsLogo from '@/components/widgets/OsLogo'
import Status from '@/components/widgets/Status'
import RuntimeCatalogValue from '@/components/view/RuntimeCatalogValue'
import TemplateAvailability from '@/components/widgets/TemplateAvailability'
import KubernetesIsoStatus from '@/components/widgets/KubernetesIsoStatus'
import BackupProgress from '@/components/view/BackupProgress'
import CloneFlattenControl from '@/components/widgets/CloneFlattenControl'
import { getFastClonePhaseLabel, getFastClonePhaseDescription, isFastCloneFlattenStatusVisible } from '@/utils/fastClone'
import CopyLabel from '@/components/widgets/CopyLabel'
import TooltipButton from '@/components/widgets/TooltipButton'
import UploadResourceIcon from '@/components/view/UploadResourceIcon'
import eventBus from '@/config/eventBus'
import ResourceIcon from '@/components/view/ResourceIcon'
import ResourceLabel from '@/components/widgets/ResourceLabel'
import ImageDeployInstanceButton from '@/components/view/ImageDeployInstanceButton'
import { FileTextOutlined } from '@ant-design/icons-vue'
import ActionButton from '@/components/view/ActionButton'
import ResourceContextMenu from '@/components/view/ResourceContextMenu'

import { gatewayName } from '@/utils/s2sGateway'
import { vpnConnectionState } from '@/utils/s2sConnection'
import { vpnConnectionName, vpnConnectionRoute } from '@/utils/s2sGatewaySearch'
import { vmDisplayName, isVmIdentityRoute } from '@/utils/vmIdentity'
import { ldapEndpointLabel } from '@/utils/ldapConfiguration'

const iconReads = new Map()

export default {
  name: 'InfoCard',
  directives: { scrollActivity },
  mixins: [vmNetworkAccessMixin()],
  components: {
    RuntimeCatalogValue,
    AclScopeValue,
    PublicIpDetailValue,
    TemplateAvailability,
    KubernetesIsoStatus,
    NetworkIpVmLink,
    PublicIpStatus,
    SharedFSCapacitySummary,
    SharedFSBootRecoverySummary,
    BucketUsageStatus,
    AffinityGroupPolicy,
    Console,
    OsLogo,
    Status,
    BackupProgress,
    CloneFlattenControl,
    CopyLabel,
    TooltipButton,
    UploadResourceIcon,
    ResourceIcon,
    ResourceLabel,
    ImageDeployInstanceButton,
    FileTextOutlined,
    ActionButton,
    ResourceContextMenu,
    ResourceTags
  },
  props: {
    templateObservation: { type: Object, default: null },
    resource: {
      type: Object,
      required: true
    },
    loading: {
      type: Boolean,
      default: false
    },
    title: {
      type: String,
      default: ''
    },
    bordered: {
      type: Boolean,
      default: true
    },
    isStatic: {
      type: Boolean,
      default: false
    },
    footerVisible: {
      type: Boolean,
      default: false
    },
    viewportScroll: { type: Boolean, default: false },
    scrollable: {
      type: Boolean,
      default: false
    },
    actions: {
      type: Array,
      default: () => []
    }
  },
  data () {
    return {
      ipaddress: '',
      ipaddressSource: '',
      drclusterip: '',
      resourceType: '',
      showKeys: false,
      showUpload: false,
      iconActive: true,
      renderedIconInputs: null,
      iconOwnerPath: null,
      images: {
        zone: '',
        template: '',
        iso: '',
        rbdimages: '',
        domain: '',
        account: '',
        project: '',
        vpc: '',
        network: ''
      },
      newResource: {},
      validLinks: {},
      osCategoryId: null,
      contextQuickViewVisible: false,
      contextQuickViewPosition: {
        x: 0,
        y: 0
      }
    }
  },
  watch: {
    iconInputs () { this.updateResourceAdditionalData() },
    resource: {
      deep: true,
      async handler (newData, oldData) {
        if (newData === oldData) return
        this.newResource = newData
        this.showKeys = false
        this.setData()
        this.validLinks = this.$route.meta?.name === 'kubernetesiso' ? {} : await validateLinksAsync(this.$router, this.isStatic, this.resource, api => !!this.$store.getters.apis?.[api])

        if (this.$route.meta.name === 'accountuser' && 'apikey' in this.resource) {
          this.getUserKeys()
        }
        this.updateResourceAdditionalData()
      }
    }
  },
  created () {
    this.iconOwnerPath = this.$route.path
    this.setData()
    eventBus.on('handle-close', (showModal) => {
      this.showUploadModal(showModal)
    })
    this.updateResourceAdditionalData()
  },
  beforeUnmount () { this.iconActive = false },
  computed: {
    iconInputs () {
      const resource = this.resource || {}
      const targets = [
        'account', 'domainid', 'networkid', 'zoneid', 'templateid', 'isoid',
        'projectid', 'vpcid', 'volumeId', 'oscategoryid', 'guestosid', 'ostypeid'
      ].map(key => resource[key])
      return targets.some(Boolean) ? JSON.stringify([
        resource.id, this.$store.getters.userInfo?.id, this.$store.getters.project?.id,
        this.$store.state?.user?.token, ...targets
      ]) : ''
    },
    vmNetworkSummaryStatus () { return vmNetworkRouteFamily(this.$route) === 'vm' ? this.vmNetworkAccessState?.status : this.vmNetworkAccessStatus },
    vmNetworkSummaryLinks () { return this.vmNetworkSummaryStatus === 'ready' ? this.vmNetworkAccessState.networks : {} },
    templateRuntimeToolVisible () { return canReadTemplateRuntimeCatalog(this.$store.getters) && !isStorageServiceTemplate(this.resource) },
    executionOsName () { return creationVmOsName(this.resource, this.$t) },
    kubernetesNodeTemplates () {
      if (this.$route.meta.name !== 'kubernetes') return []
      return ['control', 'worker', 'etcd'].map(role => ({
        role,
        id: this.resource[role + 'templateid'],
        name: this.resource[role + 'templatename'],
        label: 'label.cks.cluster.' + role + '.nodes.templateid'
      })).filter(template => template.id && (template.role !== 'etcd' || Number(this.resource.etcdnodes) > 0))
    },
    attachedIsoRows () { return attachedIsos(this.resource) },
    tagsSupportingResourceTypes () {
      return ['UserVm', 'Template', 'ISO', 'Volume', 'RbdImages', 'Snapshot', 'Backup', 'Network',
        'LoadBalancer', 'PortForwardingRule', 'FirewallRule', 'SecurityGroup', 'SecurityGroupRule',
        'PublicIpAddress', 'Project', 'Account', 'Vpc', 'NetworkACL', 'StaticRoute', 'VMSnapshot',
        'RemoteAccessVpn', 'User', 'SnapshotPolicy', 'VpcOffering']
    },
    name () {
      if (isEventDetailRoute(this.$route)) return eventDisplayTitle(this.resource, this.$t, date => this.$toLocaleDate(date))
      if (vpnConnectionRoute(this.$route)) return vpnConnectionName(this.resource)
      if (this.$route.meta?.name === 'ipv4subnets' && this.resource.subnet) return this.resource.subnet
      if (this.$route.meta?.name === 'guestvlans' && this.resource.vlan) return this.$t('label.vlan') + ' ' + this.resource.vlan
      if (this.$route.meta?.name === 's2svpn') return gatewayName(this.resource)
      if (isVmIdentityRoute(this.$route)) return vmDisplayName(this.resource)
      if (this.$route.meta?.name === 'ldapsetting') return ldapEndpointLabel(this.resource)
      return this.resource.displayname || this.resource.name || this.resource.displaytext || this.resource.username ||
        this.resource.ipaddress || this.resource.virtualmachinename || this.resource.osname || this.resource.osdisplayname || this.resource.templatetype || this.resource.rbdimagesname
    },
    keypairs () {
      if (!this.resource.keypairs) {
        return null
      }
      if (typeof this.resource.keypairs === 'string' || this.resource.keypairs instanceof String) {
        return this.resource.keypairs.split(',')
      }
      return [this.resource.keypairs.toString()]
    },
    isResourceShowingParentResourceIcon () {
      const resourcesShowParentResourceIcon = ['guestos']
      const routeName = this.$route.path.split('/')?.[1] || null
      if (!routeName) {
        return false
      }
      return resourcesShowParentResourceIcon.includes(routeName)
    },
    resourceIcon () {
      if (!this.$showIcon() && !this.isResourceShowingParentResourceIcon) {
        return null
      }
      if (this.resource?.icon?.base64image) {
        return this.resource.icon.base64image
      }
      if (this.resource?.resourceIcon?.base64image) {
        return this.resource.resourceIcon.base64image
      }
      return this.images.template || this.images.iso || this.images.guestoscategory || null
    },
    bucketQuotaKB () {
      const quotaGiB = Number(this.resource?.quota)
      if (!Number.isFinite(quotaGiB) || quotaGiB <= 0) {
        return 0
      }
      return quotaGiB * 1024 * 1024
    },
    bucketUsagePercent () {
      if (this.bucketQuotaKB <= 0) {
        return 0
      }
      const sizeKB = Number(this.resource?.size || 0)
      if (!Number.isFinite(sizeKB) || sizeKB <= 0) {
        return 0
      }
      return Math.min(Number(((sizeKB / this.bucketQuotaKB) * 100).toFixed(2)), 100)
    },
    imageStoreUsagePercent () {
      const total = Number(this.resource?.disksizetotal)
      const used = Number(this.resource?.disksizeused || 0)
      if (!Number.isFinite(total) || total <= 0 || !Number.isFinite(used) || used <= 0) {
        return 0
      }
      return Math.min(Number(((used / total) * 100).toFixed(2)), 100)
    },
    routeFromResourceType () {
      return this.$getRouteFromResourceType(this.resource.resourcetype)
    },
    showContextQuickView () {
      return !this.isStatic && this.contextQuickViewVisible && this.contextMenuActions.length > 0
    },
    contextMenuActions () {
      if (!this.actions || this.actions.length === 0) {
        return []
      }
      return this.actions.filter(action => {
        if (!(action.api in this.$store.getters.apis)) {
          return false
        }
        if (!action.dataView) {
          return false
        }
        return 'show' in action ? action.show(this.resource, this.$store.getters) : true
      })
    }
  },
  methods: {
    formatAllocatedMemory,
    profileVram,
    systemOfferingStateLabel,
    physicalNetworkZoneLocation,
    zoneFeatureState,
    hostStatusColor,
    hostStatusLabel,
    zoneFeatureLabel,
    zoneMetricText,
    aclDisplayLabel,
    aclDisplaySupported,
    vpnConnectionState,
    kmsDetailRoute,
    publicIpFieldLabel,
    getImage (image) {
      return image || this.resource?.icon?.base64image || this.resource?.resourceIcon?.base64image || null
    },
    networkTypeLabel,
    canOpenVmNetwork (id) { return !this.vmNetworkAccessManaged || !!this.vmNetworks[id] },
    policyVolumePath,
    volumeVmPath,
    sshKeyPairNameLink,
    createPathBasedOnVmType: createPathBasedOnVmType,
    updateResourceAdditionalData () {
      if (!this.resource || this.iconOwnerPath !== this.$route.path) return
      this.resourceType = this.$route.meta.resourceType
      if (this.renderedIconInputs === this.iconInputs) return
      this.renderedIconInputs = this.iconInputs
      if (!this.iconInputs) {
        this.images = {}
        return
      }
      this.fetchOsCategoryAndIcon()
      this.getIcons()
    },
    getCloneFastStatus (record) {
      return String(record?.clonefaststatus || record?.details?.['clone.fast.status'] || '').toLowerCase()
    },
    isFastCloneFlattenActive (record) {
      return isFastCloneFlattenStatusVisible(record)
    },
    hasCloneFastFlattenVolumeInfo (record) {
      return [
        record?.clonefastflattenvolumetype,
        record?.clonefastflattenvolumename,
        record?.clonefastflattendeviceid
      ].some(value => value !== undefined && value !== null && value !== '')
    },
    isFastCloneFlattenVisible (record) {
      return this.isFastCloneFlattenActive(record) && this.hasCloneFastFlattenVolumeInfo(record)
    },
    isFastCloneSourceFlattenActive (record) {
      return this.isFastCloneFlattenActive(record) && !this.hasCloneFastFlattenVolumeInfo(record)
    },
    getCloneFastSourceTooltipTitle (record) {
      const phaseLabel = getFastClonePhaseLabel(record)
      if (phaseLabel) return this.$t(phaseLabel)
      const status = this.getCloneFastStatus(record)
      if (status === 'pending') {
        return this.$t('message.sharedmountpoint.clone.source.flatten.pending.summary')
      }
      return this.$t('message.sharedmountpoint.clone.source.flatten.running.summary')
    },
    getCloneFastSourceTooltipDescription (record) {
      const description = getFastClonePhaseDescription(record)
      if (description) return this.$t(description)
      const status = this.getCloneFastStatus(record)
      if (status === 'pending') {
        return this.$t('message.sharedmountpoint.clone.source.flatten.pending')
      }
      return this.$t('message.sharedmountpoint.clone.source.flatten.running')
    },
    hasCloneFastFlattenProgress (record) {
      return !getFastClonePhaseLabel(record) && this.getCloneFastFlattenProgress(record) !== null
    },
    getCloneFastFlattenProgress (record) {
      const rawProgress = record?.clonefastflattenprogress || record?.details?.['clone.fast.flatten.progress']
      const progress = Number.parseFloat(rawProgress)
      if (!Number.isFinite(progress)) {
        return null
      }
      return Math.min(Math.max(progress, 0), 100)
    },
    formatCloneFastFlattenProgress (record) {
      const progress = this.getCloneFastFlattenProgress(record)
      return progress === null ? '' : progress.toFixed(2) + '%'
    },
    showUploadModal (show) {
      if (show) {
        if (this.$showIcon()) {
          this.showUpload = true
        }
      } else {
        this.showUpload = false
      }
    },
    fetchOsCategoryAndIcon () {
      const osId = this.resource.guestosid || this.resource.ostypeid
      if (osId && 'listOsTypes' in this.$store.getters.apis) {
        this.readIcon('listOsTypes', { id: osId }).then(json => {
          if (!json) return
          this.osCategoryId = json?.listostypesresponse?.ostype?.[0]?.oscategoryid || null
          if (this.osCategoryId) {
            this.fetchResourceIcon(this.osCategoryId, 'guestoscategory')
          }
        })
      }
    },
    getIcons () {
      this.images = {}
      if (this.resource.templateid) {
        this.fetchResourceIcon(this.resource.templateid, 'template')
      }
      if (this.resource.isoid) {
        this.fetchResourceIcon(this.resource.isoid, 'iso')
      }
      if (this.resource.volumeId) {
        this.fetchResourceIcon(this.resource.volumeId, 'volume')
      }
      if (this.resource.zoneid) {
        this.fetchResourceIcon(this.resource.zoneid, 'zone')
      }
      if (this.$route.meta.name !== 'vpnuser') {
        if (this.resource.domainid) this.fetchResourceIcon(this.resource.domainid, 'domain')
        if (this.resource.account) this.fetchAccount()
        if (this.resource.projectid) this.fetchResourceIcon(this.resource.projectid, 'project')
      }
      if (this.resource.vpcid) {
        this.fetchResourceIcon(this.resource.vpcid, 'vpc')
      }
      if (this.resource.networkid) {
        this.fetchResourceIcon(this.resource.networkid, 'network')
      }
      if (this.resource.oscategoryid) {
        this.fetchResourceIcon(this.resource.oscategoryid, 'guestoscategory')
      }
    },
    fetchAccount () {
      return this.readIcon('listAccounts', {
        name: this.resource.account,
        domainid: this.resource.domainid,
        showicon: true
      }).then(json => {
        const response = json?.listaccountsresponse?.account || []
        if (response?.[0]?.icon) {
          this.images.account = response[0].icon.base64image
        }
      })
    },
    iconScope () {
      const path = this.$route.path || this.$route.fullPath?.split('?')[0]
      return JSON.stringify([path, this.resource?.id, this.iconInputs, this.$store.getters.userInfo?.id,
        this.$store.getters.project?.id, this.$store.state?.user?.token])
    },
    async readIcon (command, params) {
      if (!(command in this.$store.getters.apis)) return
      const scope = this.iconScope()
      try {
        const getters = this.$store.getters
        const access = [getters.userInfo?.id, getters.userInfo?.roleid, getters.project?.id, this.$store.state?.user?.token]
        const key = JSON.stringify([access, command, Object.entries(params).sort()])
        if (!iconReads.has(key)) {
          const request = getAPI(command, params, { preserveOnFailure: true })
          iconReads.set(key, request)
          const release = () => { if (iconReads.get(key) === request) iconReads.delete(key) }
          request.then(release, release)
        }
        const result = await iconReads.get(key)
        if (this.iconActive && scope === this.iconScope()) return result
      } catch { /* Optional decoration may be canceled by navigation. */ }
    },
    fetchResourceIcon (resourceid, type) {
      if (resourceid) {
        return this.readIcon('listResourceIcon', {
          resourceids: resourceid,
          resourcetype: type
        }).then(json => {
          if (!json) return
          const response = json.listresourceiconresponse.icon || []
          this.images[type] = response?.[0]?.base64image || null
          return this.images
        })
      } else {
        this.images[type] = null
      }
    },
    setData () {
      const summary = this.resource.guestnetwork || {}
      if (summary.representativeaddress) {
        this.ipaddress = summary.representativeaddress
        this.ipaddressSource = 'QGA'
      } else if (this.resource.nic && this.resource.nic.length > 0) {
        const activeNics = this.resource.nic.filter(e => e.enabled !== false)
        const defaultNic = activeNics.find(e => e.isdefault) || activeNics[0]
        this.ipaddress = defaultNic
          ? (defaultNic.ipaddress || defaultNic.ip6address || '')
          : ''
        this.ipaddressSource = this.ipaddress ? 'CLOUD' : ''
      } else {
        this.ipaddress = this.resource.ipaddress
        this.ipaddressSource = ''
      }
    },
    toSize (kb) {
      if (!kb) {
        return '0 KB'
      }
      if (kb < 1024) {
        return kb + ' KB'
      }
      if (kb < 1024 * 1024) {
        return parseFloat(kb / 1024.0).toFixed(2) + ' MB'
      }
      return parseFloat(kb / (1024.0 * 1024.0)).toFixed(2) + ' GB'
    },
    getUserKeys () {
      if (!('getUserKeys' in this.$store.getters.apis)) {
        return
      }
      getAPI('getUserKeys', { id: this.resource.id }).then(json => {
        if (!this.isAdmin()) {
          this.newResource.apikeyaccess = json.getuserkeysresponse.userkeys.apikeyaccess ? 'Enabled' : 'Disabled'
        }
        this.$emit('change-resource', this.newResource)
      })
    },
    isAdminOrOwner () {
      return ['Admin'].includes(this.$store.getters.userInfo.roletype) ||
        (this.resource.domainid === this.$store.getters.userInfo.domainid && this.resource.account === this.$store.getters.userInfo.account) ||
        (this.resource.project && this.resource.projectid === this.$store.getters.project.id)
    },
    isAdmin () {
      return ['Admin'].includes(this.$store.getters.userInfo.roletype)
    },
    getRouterQuery (item) {
      const kind = this.$route.meta?.name
      if (kind === 'event' && item.name === 'event' && item.param === 'startid') {
        return eventTimelineQuery(this.resource, this.$route.query.projectid || this.$store.getters.project?.id)
      }
      if (kmsRelations[kind]?.filter === item.param) return kmsRelatedFilter(kind, this.resource, this.$store.getters)
      if (item.param === 'networkofferingid' && item.name === 'guestnetwork') return offeringNetworkQuery(this.resource, this.$route, this.$store.getters)
      const query = {}
      if (item.value) {
        query[item.param] = this.resource[item.value]
      } else {
        if (item.name === 'template') {
          query.templatefilter = 'self'
          query.filter = 'self'
        } else if (item.name === 'iso') {
          query.isofilter = 'self'
          query.filter = 'self'
        }

        if (item.param === 'account') {
          query[item.param] = this.resource.name
          query.domainid = this.resource.domainid
        } else if (item.param === 'keypair') {
          return sshKeyPairVmQuery(this.resource)
        } else {
          query[item.param] = this.resource.id
        }
      }
      if (item.param === 'affinitygroupid' && this.resource.projectid) query.projectid = this.resource.projectid
      return query
    },
    handleContextMenu (event) {
      if (this.isStatic || this.contextMenuActions.length === 0) {
        return
      }
      event.preventDefault()
      event.stopPropagation()
      this.contextQuickViewPosition = {
        x: event.clientX,
        y: event.clientY
      }
      this.contextQuickViewVisible = true
    },
    closeContextQuickView () {
      this.contextQuickViewVisible = false
      this.contextQuickViewPosition = { x: 0, y: 0 }
    },
    handleContextAction (action) {
      this.closeContextQuickView()
      this.$emit('exec-action', action)
    }
  }
}
</script>

<style lang="scss" scoped>
.kms-info-card .name { overflow-wrap: anywhere; }
.kms-info-card .resource-detail-item__details a { color: var(--ui-link); }
.template-info-card .card-content { min-width: 0; }
.template-info-card .resource-details__name > div:last-child { min-width: 0; }
.template-info-card .resource-detail-item__details { min-width: 0; max-width: 100%; overflow-wrap: anywhere; }
.template-info-card .resource-detail-item__details a { white-space: normal; overflow-wrap: anywhere; }
.vm-network-summary-link[aria-disabled="true"] {
  cursor: default;
}
.vm-network-access-error {
  margin-top: 8px;
  overflow-wrap: anywhere;
}
:deep(.ant-card-body) {
  padding: 0;
}

.card-body {
  width: 100%;
  height: 100%;
  flex-direction: column;
  display: flex;
}

.card-content {
  width: 100%;
  flex-grow: 1;
  overflow-y: auto;
  padding: 24px 30px 30px;
}

.card-footer {
  width: 100%;
  padding: 30px;
}

.resource-details {
  text-align: center;

  &__name {
    display: flex;
    align-items: center;

    .avatar {
      position: relative;
      margin-right: 20px;
      overflow: hidden;
      min-width: 50px;
      cursor: pointer;

      img {
        height: 100%;
        width: 100%;
      }
    }

    .name {
      margin-bottom: 0;
      font-size: 18px;
      line-height: 1;
      word-break: break-all;
      text-align: left;
    }

  }
}

.account-center-tags.account-related-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  .ant-divider { margin: 8px 0; }
  a { display: inline-flex; margin: 0; }
  .ant-btn { margin-right: 0 !important; }
}
.user-keys {
  word-wrap: break-word;
}
.account-center-tags {
  .ant-tag {
    margin-bottom: 8px;
  }

  a {
    display: block;
    margin-bottom: 10px;
  }

}
.title {
  margin-bottom: 5px;
  font-weight: bold;
}

.tags {
  display: flex;
  flex-wrap: wrap;
  margin-top: 20px;
  margin-bottom: -10px;

  .ant-tag {
    margin-right: 10px;
    margin-bottom: 10px;
    height: auto;
  }

}

.progress-bar {
  padding-right: 60px;
  width: 100%;
}

.representative-ip-source {
  margin-left: 8px;
}

.clone-fast-flatten-status-row {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 6px;
  max-width: 320px;
  width: 100%;
  min-width: 0;
}

.clone-fast-flatten-source-tooltip {
  max-width: 280px;
}

.clone-fast-flatten-source-tooltip-title {
  font-weight: 600;
  margin-bottom: 6px;
}

.clone-fast-flatten-source-tooltip-description {
  line-height: 20px;
}

.clone-fast-flatten-percent {
  color: #606266;
  flex: 0 0 auto;
  font-size: 12px;
  line-height: 22px;
  white-space: nowrap;
}

.clone-fast-flatten-progress-row {
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: 320px;
  width: 100%;
}

.clone-fast-flatten-progress {
  flex: 1 1 auto;
  max-width: none;
  min-width: 0;
  padding-right: 0;
}

.upload-icon {
  position: absolute;
  inset-block-end: 0;
  inset-inline-end: 0;
  opacity: 0.75;
  font-size: 0.75em;
  padding: 0.25rem;
  background: rgba(247, 245, 245, 0.767);
  border-radius: 50%;
  border: 1px solid rgba(177, 177, 177, 0.788);
}

</style>

<style scoped src="@/style/components/view/resource-detail-fields.css"></style>

<style scoped>
.domain-card-path { overflow-wrap: anywhere; }

.event-info-card .name { overflow-wrap: anywhere; }
</style>
