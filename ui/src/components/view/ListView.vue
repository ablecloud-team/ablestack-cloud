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
  <div
    ref="tableViewport"
    class="list-view-table-wrapper"
    v-scroll-activity="scrollInViewport && { selector: tableScrollSelector, label: scrollRegionLabel || $t($route.meta?.title || 'label.items'), scope: viewportScope ?? detailTabScope }"
    :class="{ 'kms-table': kmsTable, 'autoscale-list': $route.name === 'autoscalevmgroup', 'snapshot-list-table': $route.name === 'snapshot', 'snapshot-policy-list-table': $route.name === 'snapshotpolicy', 'kubernetes-iso-list-table': isKubernetesIsoMainList, 'usage-records-list-table': isUsageList, 'vm-list-table': isVmMainList, 'mold-list-table': standardTable, 'workspace-table': scrollInViewport, 'detail-tab-table': detailTab && scrollInViewport }"
    :tabindex="scrollRegionLabel && !scrollInViewport ? 0 : undefined"
    :role="scrollRegionLabel && !scrollInViewport ? 'region' : undefined"
    :aria-label="scrollInViewport ? undefined : scrollRegionLabel"
    @keydown="scrollWideTable"
    @contextmenu="handleGlobalContextMenu">
    <a-table
      size="middle"
      :loading="loading"
      :columns="tableColumns"
      :dataSource="items"
      :tableLayout="standardTable || isIsoMainList || $route.meta?.name === 'ldapsetting' || scrollRegionLabel ? 'fixed' : undefined"
      :scroll="standardTable ? standardTableScroll : vmTableScroll || kmsTableScroll || tableScroll || systemOfferingTableScroll || kubernetesIsoTableScroll || isoTableScroll || templateTableScroll || (isRuntimeCatalogList ? { x: 850 } : $route.name === 'snapshot' ? { x: 1400 } : ['autoscalevmgroup', 'affinitygroup'].includes($route.name) ? { x: 980 } : undefined)"
      :rowKey="listRowKey"
      :pagination="false"
      :rowSelection="tableSelection"
      :rowClassName="getRowClassName"
      :customRow="rowEvents"
      @change="handleTableChange"
      @resizeColumn="handleResizeColumn"
      :style="{ 'overflow-y': this.$route.name === 'usage' ? 'hidden' : 'auto' }"
    >
    <template v-if="emptyText" #emptyText>
      <Empty :description="emptyText" :image="emptyTableImage" />
    </template>
    <template #customFilterDropdown>
      <div
        style="padding: 8px"
        class="filter-dropdown"
      >
        <a-menu>
          <a-menu-item
            v-for="(column, idx) in visibleColumnKeys"
            :key="idx"
            @click="updateSelectedColumns(column)"
          >
            <a-checkbox
              :id="idx.toString()"
              :checked="selectedColumns.includes(getColumnKey(column))"
            />
            {{ $t('label.' + String(getColumnTitle(column)).toLowerCase()) }}
          </a-menu-item>
        </a-menu>
      </div>
    </template>
    <template #bodyCell="{ column, text, record }">
      <span v-if="isVmMainList && column.key === 'displayname'" class="vm-list-name">
        <span class="vm-list-name-icon">
          <resource-icon v-if="record.icon && record.icon.base64image" :image="record.icon.base64image" size="2x" />
          <os-logo v-else :osId="record.ostypeid" :osName="record.ostypename || record.osdisplayname" :use-cache="isVmMainList" size="xl" />
        </span>
        <a-tooltip :title="vmDisplayName(record)" :trigger="['hover', 'focus']">
          <router-link class="vm-display-name" :to="{ path: '/vm/' + record.id }">{{ vmDisplayName(record) }}</router-link>
        </a-tooltip>
      </span>
      <template v-else-if="isVmMainList && column.key === 'haenable'">
        <a-badge
          v-if="record.haenable === true"
          status="success"
          :text="$t('label.ha.applied')" />
        <span v-else-if="record.haenable !== false">—</span>
      </template>
      <KeyboardTooltip v-else-if="isVmMainList && column.key === 'observation'" :title="$t('vm.obs.state.' + observationKey(record))">
        <router-link :to="{ path: '/vm/' + record.id, query: { tab: 'details' } }" class="vm-observation-link">
          <a-badge :status="observationTone(observationKey(record)) === 'info' ? 'default' : observationTone(observationKey(record))" :text="$t('vm.obs.short.' + observationKey(record))" />
        </router-link>
      </KeyboardTooltip>
      <TableOverflowText
        v-else-if="isVmMainList && vmTextColumns.has(column.key)"
        :text="text ?? ''"
        :location="vmTextLocation(column.key, record)" />
      <TableOverflowText v-else-if="isUsageList && column.key === 'usageid'" :text="text ?? ''">
        <CopyLabel v-if="text != null && text !== ''" :label="String(text)" hide-tooltip />
      </TableOverflowText>
      <TableOverflowText
        v-else-if="isUsageList && column.key !== 'usageActions'"
        :text="usageCellText(column.key, text, record)"
        :location="usageCellLocation(column.key, text, record)" />
      <TableOverflowText v-else-if="kmsTable && column.key !== 'filtercolumn'" :text="kmsValue(column.key, text)" :location="kmsCellLink(column.key, record)">
        <Status v-if="['enabled', 'state'].includes(column.key) && text != null" :text="String(text)" :display-label="kmsValue(column.key, text)" display-text />
        <template v-else>{{ kmsValue(column.key, text) }}</template>
      </TableOverflowText>
      <TableOverflowText
        v-else-if="$route.meta?.name === 'diskoffering' && ['storagetype', 'allocation.requested'].includes(column.key)"
        :text="column.key === 'storagetype' ? $t(diskOfferingStorageLabel(record.storagetype)) : allocationLabel(record, $t)" />
      <TableOverflowText v-else-if="$route.meta?.name === 'oauthsetting' && ['description', 'clientid', 'redirecturi'].includes(column.key)" :text="text || '—'" />
      <TableOverflowText v-else-if="isProjectMainList && column.key === 'displaytext'" :text="text || '—'" />
      <TableOverflowText
        v-else-if="isProjectMainList && column.key === 'domain'"
        :text="text || record.domainid || '—'"
        :location="record.domainid && $store.getters.apis.listDomains ? { path: '/domain/' + record.domainid, query: { tab: 'details' } } : null" />
      <VpnUserValue v-else-if="$route.meta?.name === 'vpnuser' && ['state', 'owners'].includes(column.key)" :field="column.key" :resource="record" />
      <AsnListCell v-else-if="$route.meta?.name === 'asnumbers' && column.key !== 'filtercolumn'" :record="record" :field="column.key" />
      <IsoListCell v-else-if="isIsoMainList && ['name', 'state', 'ostypename', 'arch', 'account', 'project', 'size'].includes(column.key)" :record="record" :field="column.key" :detail-query="column.key === 'name' ? isoReturnQuery : null" />
      <S2sGatewayValue v-else-if="$route.meta?.name === 's2svpn' && ['publicip','vpcname','account','domain','project'].includes(column.key)" :resource="record" :field="column.key" list />
      <KubernetesIsoListCell v-else-if="isKubernetesIsoMainList && ['state', 'isostate', 'zonename', 'semanticversion', 'mincpunumber', 'minmemory', 'arch'].includes(column.key)" :resource="record" :field="column.key" />
      <TableOverflowText
        v-else-if="systemOfferingOrder && column.key === 'state'"
        :text="systemOfferingValue('state', record, $t)">
        <status :text="text || ''" :display-label="systemOfferingValue('state', record, $t)" :show-tooltip="false" display-text />
      </TableOverflowText>
      <TableOverflowText
        v-else-if="systemOfferingOrder && ['systemvmtype', 'storagetype', 'offerha', 'cpunumber', 'cpuspeed', 'memory'].includes(column.key)"
        :text="systemOfferingValue(column.key, record, $t)" />
      <div v-else-if="systemOfferingOrder && column.key === 'name' && !resourcePath && record.id" class="system-offering-name-cell">
        <TableOverflowText
          :text="text || '—'"
          :location="{ path: '/systemoffering/' + record.id, query: systemOfferingListQuery($route.query) }" />
        <a-tag v-if="record.defaultuse" class="system-offering-default-tag">{{ $t('label.default') }}</a-tag>
        <div class="system-offering-name-actions">
          <QuickView
            :actions="actions"
            :resource="record"
            :enabled="quickViewEnabled(actions, columns, column.key)"
            @exec-action="$parent.execAction" />
        </div>
      </div>
      <AclScopeValue v-else-if="column.key === 'vpcname' && isAclListRoute($route)" :resource="record" />
      <a-tag v-else-if="column.key === 'fordisplay' && isAclListRoute($route) && typeof text === 'boolean'">
        {{ $t(aclDisplayLabel(text)) }}
      </a-tag>
      <template v-else-if="$route.meta?.name === 'zone' && ['cputotal', 'memorytotal', 'cpumaxdeviation', 'memorymaxdeviation', 'gputotal', 'gpuused'].includes(column.key)">
        {{ ['gputotal', 'gpuused'].includes(column.key) && zoneMetricText(record.gputotal) && Number(record.gputotal) === 0 ? $t('label.zone.capacity.unsupported') : zoneMetricText(text) || $t('label.unknown') }}
      </template>
      <template v-else>
      <VpnPsk v-if="column.key === 'ipsecpsk' || column.dataIndex === 'ipsecpsk'" :value="text" masked-only />
      <SharedFSCapacitySummary v-else-if="$route.name === 'sharedfs' && column.key === 'capacity'" :resource="record" mode="list" />
      <SharedFSSetupStatus v-else-if="$route.name === 'sharedfs' && column.key === 'setupstatus'" :resource="record" />
      <SharedFSBootRecoverySummary v-else-if="$route.name === 'sharedfs' && column.key === 'bootrecovery'" :resource="record" mode="list" />
      <span v-else-if="$route.name === 'snapshot' && column.key === 'copy'">{{ $t(record.copy?.role === 'Primary' ? 'label.primary.storage' : record.copy?.role === 'Image' ? 'label.secondary.storage' : 'label.unknown') }}</span>
      <span v-else-if="$route.name === 'snapshot' && column.key === 'datastorename'">{{ record.datastorename || $t('message.snapshot.search.store.unavailable') }}</span>
      <AffinityGroupPolicy v-else-if="$route.meta?.name === 'affinitygroup' && column.key === 'type'" :type="record.type" compact />
      <span v-else-if="$route.meta?.name === 'affinitygroup' && column.key === 'description'">{{ text || '—' }}</span>
      <template v-else-if="$route.name === 'autoscalevmgroup' && ['availablevirtualmachinecount', 'associatednetworkname', 'lastcheckedat', 'account', 'zonename'].includes(column.key)">
        <auto-scale-list-cell :resource="record" :column="column.key" />
      </template>
      <template v-else-if="$route.meta?.name === 'vmgroup' && ['virtualmachinecount', 'virtualmachinestates'].includes(column.key)">
        <InstanceGroupSummary :resource="record" :field="column.key" />
      </template>
      <template v-else-if="['name', 'provider'].includes(column.key)">
        <span
          v-if="(resourcePath === '/vm' || ['vm', 'vnfapp'].includes($route.path.split('/')[1]))"
          style="margin-right: 5px"
        >
          <span v-if="record.icon && record.icon.base64image">
            <resource-icon
              :image="record.icon.base64image"
              size="2x"
            />
          </span>
          <span v-else-if="record.vmtype === 'sharedfsvm'">
            <file-text-outlined style="font-size: 18px;" />
          </span>
          <os-logo v-else :osId="record.ostypeid" :osName="record.osdisplayname" size="xl" />
        </span>
        <span
          :class="{ 'mold-list-name-cell': standardTable, 'template-name-cell': (isTemplateMainList || isKubernetesIsoMainList) && record.id, 'project-list-name-cell': isProjectMainList }"
          :style="{ minWidth: (isTemplateMainList || isKubernetesIsoMainList) && record.id ? 0 : '120px' }">
          <QuickView
            v-if="$route.path !== '/extension' || resourcePath"
            style="margin-left: 5px"
            :actions="actions"
            :resource="record"
            :enabled="quickViewEnabled(actions, columns, column.key)"
            @exec-action="$parent.execAction"
          />
          <span
            v-if="$route.meta?.name === 'project' && !resourcePath && record.id"
            style="margin-right: 5px"
          >
            <tooltip-button
              type="dashed"
              size="small"
              icon="LoginOutlined"
              :tooltip="$t('label.project.enter.named', { name: record.name })"
              @onClick="changeProject(record)"
            />
          </span>
          <span
            v-if="($route.name === 'kubernetes' || isKubernetesIsoMainList || $showIcon()) && !['vm', 'vnfapp'].includes($route.path.split('/')[1])"
            :class="{ 'template-name-icon': (isTemplateMainList || isKubernetesIsoMainList) && record.id }"
            style="margin-right: 5px">
            <resource-icon v-if="$showIcon() && record.icon && record.icon.base64image" :image="record.icon.base64image" size="2x"/>
            <os-logo v-else-if="record.ostypename || ['guestoscategory'].includes($route.path.split('/')[1])" :osName="record.ostypename || record.name" size="xl" />
            <render-icon v-else-if="typeof $route.meta.icon ==='string'" style="font-size: 16px;" :icon="$route.meta.icon"/>
            <render-icon v-else :style="{ fontSize: $route.name === 'kubernetes' ? '18px' : '16px' }" :svgIcon="$route.meta.icon" />
          </span>
          <span
            v-else
            :class="{ 'template-name-icon': (isTemplateMainList || isKubernetesIsoMainList) && record.id }"
            :style="{ 'margin-right': record.ostypename ? '5px' : '0' }"
          >
            <os-logo
              v-if="record.ostypename"
              :osName="record.ostypename"
              size="xl"
            />
          </span>
          <span v-if="isTemplateMainList && record.id" class="template-primary-name">
            <a-tooltip :title="text" :trigger="['hover', 'focus']" placement="topLeft">
              <router-link class="template-name-link" :to="{ path: '/template/' + record.id, query: templateReturnQuery }">{{ text }}</router-link>
            </a-tooltip>
            <router-link v-if="record.hasannotations" class="template-name-comment" :aria-label="$t('label.comments')" :to="{ path: '/template/' + record.id, query: { ...templateReturnQuery, tab: 'comments' } }"><message-filled size="small" /></router-link>
          </span>
          <span v-else-if="isKubernetesIsoMainList && record.id" class="template-primary-name">
            <keyboard-tooltip :title="text" :trigger="['hover', 'focus']" placement="topLeft">
              <router-link class="template-name-link" :to="{ path: '/kubernetesiso/' + record.id, query: kubernetesIsoReturnQuery }">{{ text }}</router-link>
            </keyboard-tooltip>
          </span>
          <span v-else-if="isSshKeyPairList">
            <router-link :to="sshKeyPairLink(record)">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :to="sshKeyPairLink(record, 'comments')"><message-filled style="padding-left: 10px" size="small" /></router-link>
          </span>
          <span v-else-if="$route.meta?.name === 'cniconfiguration' && record.id">
            <router-link :to="cniDetailLink($route, record)">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :to="cniDetailLink($route, record, 'comments')"><message-filled style="padding-left: 10px" size="small" /></router-link>
          </span>
          <span v-else-if="$route.meta?.name === 'vpncustomergateway' && record.id" class="vpn-customer-gateway-name">
            <router-link :to="{ path: '/vpncustomergateway/' + record.id, query: $route.query }">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :aria-label="$t('label.comments')" :to="{ path: '/vpncustomergateway/' + record.id, query: { ...$route.query, tab: 'comments' } }"><message-filled /></router-link>
            <a-tooltip v-if="record.excludedparameters || record.obsoleteparameters" :title="$t('message.vpn.customer.gateway.contains.excluded.obsolete.parameters')">
              <warning-outlined :style="{ color: $config.theme['@warning-color'] }" />
            </a-tooltip>
          </span>
          <span v-else-if="$route.meta?.name === 'guestnetwork' && record.id">
            <router-link :to="networkDetailLocation($route, record)">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :to="networkDetailLocation($route, record, 'comments')"><message-filled style="padding-left: 10px" size="small" /></router-link>
          </span>
          <TableOverflowText v-else-if="$route.meta?.name === 'oauthsetting' && record.id" :text="text" :location="{ path: '/oauthsetting/' + record.id, query: oauthListQuery($route.query) }" />
          <router-link v-else-if="isAclListRoute($route) && !resourcePath && record.id" :to="aclListDetailLocation($route, record, $store.getters)">{{ text }}</router-link>
          <router-link v-else-if="$route.meta?.name === 'project' && !resourcePath && record.id" class="project-list-name-link" :title="text" :to="projectDetailLocation($route, record, $store.getters, $store.state?.user?.token)">{{ text }}</router-link>
          <router-link v-else-if="$route.meta?.name === 'account' && !resourcePath && record.id" :title="text" :to="accountDetailLocation($route, record, $store.getters, $store.state?.user?.token)">{{ text }}</router-link>
          <router-link v-else-if="$route.meta?.name === 'role' && !resourcePath && record.id" :title="text" :to="roleDetailLocation($route, record, $store.getters, $store.state?.user?.token)">{{ text }}</router-link>
          <router-link v-else-if="kmsListRoute($route) && !resourcePath && record.id" :to="kmsDetailLocation($route, record, $store.getters, $store.state?.user?.token)">{{ text }}</router-link>
          <router-link v-else-if="$route.path === '/webhook' && !resourcePath && record.id" :title="text" :to="{ path: '/webhook/' + record.id, query: webhookListDetailQuery($route.query) }">{{ text }}</router-link>
          <router-link v-else-if="$route.path === '/extension' && !resourcePath && record.id" :to="{ path: '/extension/' + record.id, query: extensionListQuery($route.query) }">{{ text }}</router-link>
          <span v-else-if="$route.path === '/imagestore' && !resourcePath && record.id">
            <router-link :to="{ path: '/imagestore/' + record.id, query: secondaryStorageListQuery($route.query) }">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :aria-label="$t('label.comments')" :to="{ path: '/imagestore/' + record.id, query: { ...secondaryStorageListQuery($route.query), tab: 'comments' } }"><message-filled /></router-link>
          </span>
          <span v-else-if="$route.path === '/storagepool' && !resourcePath && record.id">
            <router-link :to="{ path: '/storagepool/' + record.id, query: primaryStorageListQuery($route.query) }">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :aria-label="$t('label.comments')" :to="{ path: '/storagepool/' + record.id, query: { ...primaryStorageListQuery($route.query), tab: 'comments' } }"><message-filled /></router-link>
          </span>
          <span v-else-if="$route.path === '/cluster' && !resourcePath && record.id">
            <router-link :to="{ path: '/cluster/' + record.id, query: clusterListQuery($route.query) }">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :aria-label="$t('label.comments')" :to="{ path: '/cluster/' + record.id, query: { ...clusterListQuery($route.query), tab: 'comments' } }"><message-filled /></router-link>
          </span>
          <span v-else-if="$route.path === '/host' && !resourcePath && record.id">
            <router-link :to="{ path: '/host/' + record.id, query: hostListQuery($route.query) }">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :aria-label="$t('label.comments')" :to="{ path: '/host/' + record.id, query: { ...hostListQuery($route.query), tab: 'comments' } }"><message-filled /></router-link>
          </span>
          <span v-else-if="$route.path === '/zone' && !resourcePath && record.id">
            <router-link :to="{ path: '/zone/' + record.id, query: zoneListQuery($route.query) }">{{ text }}</router-link>
            <router-link v-if="record.hasannotations" :aria-label="$t('label.comments')" :to="{ path: '/zone/' + record.id, query: { ...zoneListQuery($route.query), tab: 'comments' } }"><message-filled /></router-link>
          </span>
          <router-link v-else-if="$route.path === '/dnsserver' && !resourcePath && record.id" :to="{ path: '/dnsserver/' + record.id, query: dnsServerListQuery($route.query) }">{{ text }}</router-link>
          <router-link v-else-if="$route.path === '/dnszone' && !resourcePath && record.id" :to="{ path: '/dnszone/' + record.id, query: dnsZoneListQuery($route.query) }">{{ text }}</router-link>
          <router-link
            v-else-if="isRuntimeCatalogList && record.id"
            :to="{ path: '/runtimebundle/' + encodeURIComponent(record.id), query: runtimeCatalogListQuery($route.query) }">{{ text }}</router-link>
          <span v-else-if="resourcePath && record.id" class="embedded-resource-name"><router-link :to="resourceLink ? resourceLink(record) : { path: resourcePath === '/vm' ? createPathBasedOnVmType(record.vmtype, record.id) : resourcePath + '/' + record.id }">{{ text }}</router-link></span>
          <span v-else-if="record.hasannotations">
            <span v-if="record.id">
              <router-link :to="{ path: $route.path + '/' + record.id }">{{ text }}</router-link>
              <router-link :to="{ path: $route.path + '/' + record.id, query: { tab: 'comments' } }"><message-filled
                  style="padding-left: 10px"
                  size="small"
                /></router-link>
            </span>
            <router-link
              v-else
              :to="{ path: $route.path + '/' + record.name }"
            >{{ text }}</router-link>
          </span>
          <span v-else-if="$route.path.startsWith('/globalsetting')">{{ text }}</span>
          <span v-else-if="$route.path.startsWith('/alertRules')">
            <router-link :to="{ path: $route.path + '/' + (record.uid || record.id || record.name), query: { tab: 'solution' } }">
              {{ text }}
            </router-link>
          </span>
          <span v-else-if="$route.path.startsWith('/alert')">
            <router-link :to="{ path: $route.path + '/' + (record.id || record.name) }">
              {{ $t(text.toLowerCase()) }}
            </router-link>
          </span>
          <span v-else-if="$route.path.startsWith('/tungstenfabric')">
            <router-link
              :to="{ path: $route.path + '/' + record.id }"
              v-if="record.id"
            >{{ $t(text.toLowerCase()) }}</router-link>
            <router-link
              :to="{ path: $route.path + '/' + record.name }"
              v-else
            >{{ $t(text.toLowerCase()) }}</router-link>
          </span>
          <span v-else-if="isTungstenPath()">
            <router-link
              :to="{ path: $route.path + '/' + record.uuid, query: { zoneid: record.zoneid } }"
              v-if="record.uuid && record.zoneid"
            >{{ $t(text.toLowerCase()) }}</router-link>
            <router-link
              :to="{ path: $route.path + '/' + record.uuid, query: { zoneid: $route.query.zoneid } }"
              v-else-if="record.uuid && $route.query.zoneid"
            >{{ $t(text.toLowerCase()) }}</router-link>
            <router-link
              :to="{ path: $route.path }"
              v-else
            >{{ $t(text.toLowerCase()) }}</router-link>
          </span>
          <span v-else-if="$route.path.startsWith('/guestnetwork') && record.id && record.displaynetwork === false">
            <router-link
              :to="{ path: $route.path + '/' + record.id, query: { displaynetwork: false } }"
              v-if="record.id"
            >{{ $t(text.toLowerCase()) }}</router-link>
          </span>
          <span v-else-if="$route.path.startsWith('/gpucard') && record.gpucardid">
            <router-link
              :to="{ path: '/vgpuprofile/' + record.id }"
              v-if="record.id"
            >{{ $t(text.toLowerCase()) }}</router-link>
          </span>
          <span v-else>
            <router-link :to="{ path: $route.path + '/' + encodeURIComponent(record.id) }" v-if="record.id">{{ text }}</router-link>
            <router-link :to="{ path: $route.path + '/' + record.name }" v-else>{{ text }}</router-link>
            <span v-if="['guestnetwork','vpc'].includes($route.path.split('/')[1]) && record.restartrequired && !record.vpcid">
              &nbsp;
              <a-tooltip>
                <template #title>{{ $t('label.restartrequired') }}</template>
                <warning-outlined style="color: #f5222d" />
              </a-tooltip>
            </span>
          </span>
          <span
            v-if="record.leaseduration !== undefined"
            :style="{
              'margin-right': '5px',
              'float': 'right'}">
              <a-tooltip>
                <template #title>{{ $t('label.remainingdays')  + ": " + getRemainingLeaseText(record.leaseduration) }}</template>
                <field-time-outlined
                  :style="{
                    color: getLeaseColor(record.leaseduration),
                    fontSize: '20px'
                  }"/>
              </a-tooltip>
          </span>
          <span
            v-if="['zone', 'host', 'vm', 'computeoffering', 'systemoffering'].includes($route.path.split('/')[1]) && (record?.gputotal > 0 || record?.gpucount > 0)"
            style="margin-right: 5px"
          >
            <a-tag style="margin-left: 5px">{{ $t('label.gpu.enabled') }}</a-tag>
          </span>
          <span v-if="$route.path.startsWith('/extension') && !record.isuserdefined" style="padding-left: 10px;">
            <a-tag :color="$config.theme['@link-color']">{{ $t('label.inbuilt') }}</a-tag>
          </span>
        </span>
      </template>
      <template v-if="column.key === 'templatetype'">
        <a-tag>{{ text || record.templatetype }}</a-tag>
      </template>
      <template v-if="$route.path.startsWith('/dnsserver') && !['name', 'provider', 'state', 'ispublic'].includes(column.key)">
        <span>{{ text }}</span>
      </template>
      <template v-if="column.key === 'gpu'">
        <span v-if="record.gpucardname && record.vgpuprofilename">
          {{ record?.gpucount > 0 ? record.gpucount + 'x' : '' }}
          <router-link v-if="record.gpucardid" :to="{ path: '/gpucard/' + record.gpucardid }">{{ record.gpucardname }}</router-link>
          <span v-else>{{ record.gpucardname }}</span>
          <router-link v-if="record.vgpuprofileid && record.vgpuprofilename !== 'passthrough'" :to="{ path: '/vgpuprofile/' + record.vgpuprofileid }">{{ record.vgpuprofilename === 'passthrough' ? '' : "(" + record.vgpuprofilename + ")"}}</router-link>
          <span v-else>{{ record.vgpuprofilename === 'passthrough' ? '' : "(" + record.vgpuprofilename + ")"}}</span>
        </span>
      </template>
      <template v-if="column.key === 'resolution'">
        <span v-if="record.maxresolutionx && record.maxresolutiony">
          {{ record.maxresolutionx }}x{{ record.maxresolutiony }}
        </span>
        <span v-else>
          {{ text }}
        </span>
      </template>
      <template v-if="column.key === 'templateid'">
        <router-link :to="{ path: '/template/' + record.templateid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'type' && $route.meta?.name !== 'affinitygroup'">
        <span
          v-if="$route.name === 'vmsnapshot'"
        >{{ $t(text === 'DiskAndMemory' ? 'label.vmsnapshot.disk.memory' : text === 'Disk' ? 'label.vmsnapshot.disk' : text) }}</span>
        <span
          v-else-if="$route.meta?.name === 'guestnetwork'"
        >{{ $t(networkTypeLabel(text)) }}</span>
        <router-link v-else-if="$route.meta?.name === 'event' && record.id" :to="eventRowLocation(record)">{{ translateEventType(text) }}</router-link>
        <span
          v-else-if="['USER.LOGIN', 'USER.LOGOUT', 'ROUTER.HEALTH.CHECKS', 'FIREWALL.CLOSE', 'ALERT.SERVICE.DOMAINROUTER'].includes(text)"
        >{{ translateEventType(text) }}</span>
        <span v-else>{{ translateEventType(text) }}</span>
        <a-tag v-if="record.archived && (isEventTimelineRoute($route) || isEventDetailRoute($route))" color="orange">{{ $t('label.archived') }}</a-tag>
      </template>
      <template v-if="$route.name === 'snapshot' && column.key === 'intervaltype'"><span>{{ $t(snapshotListInterval(text)) }}</span></template>
      <template v-if="column.key === 'schedule'">
        <span v-if="$route.meta?.name === 'snapshotpolicy'">{{ policySchedule(record, $t) }}</span>
        <div v-else-if="$route.path.endsWith('/backupschedule')">
          <label class="interval-content">
            <span v-if="record.intervaltype===0 || record.intervaltype==='HOURLY'">{{ record.schedule + $t('label.min.past.hour') }}</span>
            <span v-else>{{ record.schedule.split(':')[1] + ':' + record.schedule.split(':')[0] }}</span>
          </label>
          <span v-if="record.intervaltype===2 || record.intervaltype==='WEEKLY'">
            {{ ` ${$t('label.every')} ${$t(listDayOfWeek[record.schedule.split(':')[2] - 1])}` }}
          </span>
          <span v-else-if="record.intervaltype===3 || record.intervaltype==='MONTHLY'">
            {{ ` ${$t('label.day')} ${record.schedule.split(':')[2]} ${$t('label.of.month')}` }}
          </span>
        </div>
        <div v-else>
          {{ text }}
          <br />
          ({{ generateHumanReadableSchedule(text) }})
        </div>
      </template>
      <template v-if="column.key === 'intervaltype' && ['/snapshotpolicy', '/backupschedule'].some(path => $route.path.endsWith(path))">
        <QuickView
          style="margin-right: 8px"
          :actions="actions"
          :resource="record"
          :enabled="quickViewEnabled(actions, columns, column.key)"
          @exec-action="$parent.execAction"
        />
        <span v-if="record.intervaltype===0">
          <clock-circle-outlined />
        </span>
        <span class="custom-icon icon-daily" v-else-if="record.intervaltype===1">
          <calendar-outlined />
        </span>
        <span class="custom-icon icon-weekly" v-else-if="record.intervaltype===2">
          <calendar-outlined />
        </span>
        <span class="custom-icon icon-monthly" v-else-if="record.intervaltype===3">
          <calendar-outlined />
        </span>
        <router-link v-if="$route.meta?.name === 'snapshotpolicy'" :to="{ path: '/snapshotpolicy/' + record.id, ...(record.projectid ? { query: { projectid: record.projectid } } : {}) }">{{ policyInterval(record.intervaltype, $t) }}</router-link>
        <span v-else>{{ getIntervalTypeText(record.intervaltype) }}</span>
      </template>
      <template v-if="column.key === 'schedulingenabled'">{{ policyScheduling(record, $t) }}</template>
      <template v-if="column.key === 'timezone'">
        <label>{{ getTimeZone(record.timezone) }}</label>
      </template>
      <template v-if="column.key === 'displayname'">
        <span v-if="isVmIdentityRoute($route)" style="margin-right: 5px">
          <resource-icon v-if="record.icon && record.icon.base64image" :image="record.icon.base64image" size="2x"/>
          <os-logo v-else :osId="record.ostypeid" :osName="record.ostypename || record.osdisplayname" size="xl" />
        </span>
        <a-tooltip v-if="isVmIdentityRoute($route)" :title="vmDisplayName(record)">
          <router-link class="vm-display-name" :to="$route.meta?.name === 'vnfapp' ? vnfDetailLocation($route, record) : { path: $route.path + '/' + record.id }">{{ vmDisplayName(record) }}</router-link>
        </a-tooltip>
        <router-link v-else :to="{ path: $route.path + '/' + record.id }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'username'">
        <span
          v-if="$showIcon() && !['vm', 'vnfapp'].includes($route.path.split('/')[1])"
          style="margin-right: 5px"
        >
          <resource-icon
            v-if="$showIcon() && record.icon && record.icon.base64image"
            :image="record.icon.base64image"
            size="2x"
          />
          <user-outlined
            v-else
            style="font-size: 16px;"
          />
        </span>
        <router-link
          :class="{ 'vpn-user-name': $route.path === '/vpnuser' }"
          :to="$route.path === '/vpnuser' ? vpnUserDetailLocation(record) : { path: $route.path + '/' + record.id }"
          v-if="['/accountuser', '/vpnuser'].includes($route.path)"
        >{{ text }}</router-link>
        <router-link
          :to="{ path: '/accountuser', query: { username: record.username, domainid: record.domainid } }"
          v-else-if="$store.getters.userInfo.roletype !== 'User'"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'entityid'">
        <router-link :to="{ path: generateCommentsPath(record), query: { tab: 'comments' } }">{{ record.entityname
          }}</router-link>
      </template>
      <template v-if="column.key === 'entitytype'">
        {{ generateHumanReadableEntityType(record) }}
      </template>
      <template v-if="column.key === 'adminsonly' && ['Admin'].includes($store.getters.userInfo.roletype)">
        <a-checkbox
          :checked="record.adminsonly"
          :value="record.id"
          v-if="record.userid === $store.getters.userInfo.id"
          @change="e => updateAdminsOnly(e)"
        />
        <a-checkbox
          :checked="record.adminsonly"
          disabled
          v-else
        />
      </template>
      <template
        v-if="column.key === 'ipaddress'"
        href="javascript:;"
      >
        <guest-network-summary
          v-if="$route.path.startsWith('/vm') && record.guestnetwork"
          :cloudAddress="ipAddress(text, record)"
          :cloudNics="record.nic || []"
          :summary="record.guestnetwork" />
        <div v-else class="mold-list-ip-value">
          <router-link
            v-if="['/publicip', '/privategw'].includes($route.path)"
            :to="$route.path === '/publicip' ? publicIpDetailLocation($route, record) : { path: $route.path + '/' + record.id }"
          >{{ ipAddress(text, record) }}</router-link>
          <span v-else>
            <copy-label v-if="ipAddress(text, record)" :label="ipAddress(text, record)" />
          </span>
          <span v-if="record.issourcenat">
            &nbsp;
            <a-tag>source-nat</a-tag>
          </span>
          <span v-if="record.isstaticnat">
            &nbsp;
            <a-tag>static-nat</a-tag>
          </span>
          <span v-if="record.issystem">
            &nbsp;
            <a-tag>system</a-tag>
          </span>
        </div>
      </template>
      <template
        v-if="column.key === 'ip6address'"
        href="javascript:;"
      >
        <span>{{ ipV6Address(text, record) }}</span>
      </template>
      <template v-if="column.key === 'publicip'">
        <router-link
          v-if="['/autoscalevmgroup'].includes($route.path)"
          :to="{ path: '/publicip' + '/' + record.publicipid }"
        >{{ text }}</router-link>
        <router-link
          v-else-if="$route.meta?.name === 's2svpnconn'"
          :to="vpnConnectionDetailLocation($route, record, $store.getters)"
        >{{ text || record.id }}</router-link>
        <router-link
          v-else
          :to="$route.meta?.name === 's2svpn' ? s2sGatewayDetailLocation($route, record, $store.getters) : { path: $route.path + '/' + record.id }"
        >{{ text }}</router-link>
        <span v-if="$route.meta?.name === 's2svpnconn' && record.fordisplay === false && vpnConnectionDisplaySupported($store.getters)" class="s2s-connection-hidden">
          {{ $t('label.s2s.display.hidden') }}
        </span>
      </template>
      <template v-if="column.key === 'traffictype'">
        {{ text }}
      </template>
      <template v-if="column.key === 'vmname'">
        <router-link v-if="volumeVmPath(record, $router)" :to="{ path: volumeVmPath(record, $router) }">{{ text || record.virtualmachineid }}</router-link>
        <span v-else>{{ text || '—' }}</span>
      </template>
      <template v-if="column.key === 'virtualmachinename'">
        <network-ip-vm-link v-if="$route.meta.name === 'publicip'" :record="record" />
        <template v-else>
          <router-link v-if="record.virtualmachineid" :to="{ path: getVmRouteUsingType(record) + record.virtualmachineid }">{{ text }}</router-link>
          <span v-else>{{ text }}</span>
        </template>
      </template>
      <template v-if="column.key === 'volumename'">
        <router-link
          v-if="resourceIdToValidLinksMap[record.id]?.volume && ($route.meta?.name !== 'snapshotpolicy' || policyVolumePath(record, $store.getters.apis))"
          :to="$route.meta?.name === 'snapshotpolicy' ? policyVolumePath(record, $store.getters.apis) : { path: '/volume/' + record.volumeid }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template
        v-if="record.clustertype === 'ExternalManaged' && $route.path.split('/')[1] === 'kubernetes' && ['kubernetesversionname', 'cpunumber', 'memory', 'size'].includes(column.key)"
      >
        <span>{{ text <=
            0
            ||
            !text
            ? 'N/A'
            :
            text
            }}</span
          >
      </template>
      <template v-else-if="['size', 'virtualsize'].includes(column.key)">
        <span v-if="$route.name === 'snapshot'">{{ snapshotListSize(snapshotListSizeValue(record, column.key)) ?? $t('label.snapshot.list.unknown') }}</span>
        <span v-else-if="$route.meta.name === 'buckets' && text !== undefined && text !== null">
          {{ convertKB(text) }}
        </span>
        <span v-else-if="text && $route.path === '/kubernetes'">
          {{ text }}
        </span>
        <span v-else-if="text">
          {{ parseFloat(parseFloat(text) / 1024.0 / 1024.0 / 1024.0).toFixed(2) }} GiB
        </span>
      </template>
      <template v-if="$route.meta.name === 'buckets' && column.key === 'quota' && text !== undefined && text !== null">
        <span>{{ text }} GiB</span>
      </template>
      <template v-if="column.key === 'physicalsize'">
        <span v-if="$route.name === 'snapshot'">{{ snapshotListSize(snapshotListSizeValue(record, column.key)) ?? $t('label.snapshot.list.unknown') }}</span>
        <span v-else-if="text">
          {{ isNaN(text) ? text : (parseFloat(parseFloat(text) / 1024.0 / 1024.0 / 1024.0).toFixed(2) + ' GiB') }}
        </span>
      </template>
      <template v-if="['disksizetotal', 'disksizeused'].includes(column.key)">
        <span v-if="text !== undefined && text !== null">
          {{ $bytesToHumanReadableSize(text) }}
        </span>
      </template>
      <template v-if="column.key === 'videoram'">{{ profileVram(text) }}</template>
      <template v-if="$route.meta.name === 'gpucard' && column.key === 'deviceid'">
        {{ record.vendorid && text ? record.vendorid + ':' + text : text || '—' }}
      </template>
      <template v-if="$route.meta.name === 'gpudevices' && column.key === 'gpudevicetype'">
        {{ $t('label.vm.gpu.mode.' + gpuInventoryMode(record)) }}
      </template>
      <template v-if="column.key === 'physicalnetworkname'">
        <router-link :to="{ path: '/physicalnetwork/' + record.physicalnetworkid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'serviceofferingname'">
        <router-link :to="{ path: '/computeoffering/' + record.serviceofferingid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'backupofferingname'">
        <router-link :to="{ path: '/backupoffering/' + record.backupofferingid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'hypervisor'">
        <span v-if="$route.name === 'hypervisorcapability'">
          <router-link :to="{ path: $route.path + '/' + record.id }">{{ text }}</router-link>
        </span>
        <span v-else-if="$route.name === 'guestoshypervisormapping'">
          <QuickView
            style="margin-left: 5px"
            :actions="actions"
            :resource="record"
            :enabled="quickViewEnabled(actions, columns, column.key)"
            @exec-action="$parent.execAction"
          />
          <router-link :to="{ path: $route.path + '/' + record.id }">{{ text }}</router-link>
        </span>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'osname'">
        <span v-if="$route.name === 'guestos'">
          <router-link :to="{ path: $route.path + '/' + record.id }">{{ text }}</router-link>
        </span>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'oscategoryname'">
        <span v-if="('listOsCategories' in $store.getters.apis) && record.oscategoryid">
          <router-link :to="{ path: '/guestoscategory/' + record.oscategoryid }">{{ text }}</router-link>
        </span>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'isuserdefined'">
        <span>{{ text ? $t('label.yes') : $t('label.no') }}</span>
      </template>
      <template v-if="['ispublic', 'quiescevm'].includes(column.key)">
        <span>{{ text ? $t('label.yes') : $t('label.no') }}</span>
      </template>
      <template v-if="column.key === 'state'">
        <span class="list-state-with-flatten">
          <RuntimeCatalogValue v-if="isRuntimeCatalogList" group="state" :value="text" status />
          <status v-else-if="vpnConnectionListRoute($route)" :text="text || ''" :display-label="$t(vpnConnectionState(record))" display-text />
          <public-ip-status v-else-if="$route.meta?.name === 'publicip'" :value="text" />
          <template-availability v-else-if="['template', 'iso'].includes($route.meta?.name)" :kind="$route.meta.name" :record="record" compact single-line />
          <status v-else-if="$route.path.startsWith('/host')" :text="getHostState(record)" displayText />
          <status v-else :text="text ? text : ''" :displayLabel="column.stateLabel ? column.stateLabel(record) : ''" displayText />
          <a-tag v-if="record.vmStorageOperation">{{ storageOperationLabel(record.vmStorageOperation, $t) }}</a-tag>
          <clone-flatten-control :record="record" @refresh="$emit('refresh')" />
        </span>
        <SharedFSSetupStatus v-if="$route.name === 'sharedfs' && !columnKeys.includes('setupstatus')" :resource="record" />
      </template>
      <template v-if="$route.meta?.name === 'account' && column.key === 'roletype' && text">
        {{ $t('label.account.role.' + text.toLowerCase()) }}
      </template>

      <template v-if="column.key === 'status'">
        <backup-progress
          v-if="isBackupStatusColumn()"
          :record="record"
          :statusText="text ? text : ''"
          @capabilities-change="record.capabilities = $event"
              @cancellation-change="record.backupcancellationpending = $event"
          @restore-finished="record.restoreoperationpending = false; record.restorejobstate = $event" />
        <status
          v-else
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'clonefaststatus'">
        <a-badge v-if="isFastCloneFlattenActive(record)" :status="getFastClonePhaseColor(record)" :text="getCloneFastStatusLabel(record)" />
        <span v-else>-</span>
      </template>
      <template v-if="column.key === 'compressionstatus'">
        <status v-if="isKbossBackupProvider(record)" :text="text ? text : $t('label.unknown')" displayText />
        <span v-else>—</span>
      </template>
      <template v-if="column.key === 'validationstatus'">
        <RuntimeCatalogValue v-if="isRuntimeCatalogList" group="validationstatus" :value="text" status />
        <span v-else-if="$route.meta?.name === 'backup' && !isKbossBackupProvider(record)">—</span>
        <status v-else :text="text ? text : $t('label.unknown')" displayText />
      </template>
      <template v-if="column.key === 'taken' && $route.meta?.name === 'guestvlans'">
        {{ text ? $toLocaleDate(text) : '—' }}
      </template>
      <template v-if="$route.meta.name === 'cluster' && column.key === 'clustertype'">
        {{ $t(clusterStateLabel('clustertype', text)) }}
      </template>
      <template v-if="column.key === 'allocationstate'">
        <status
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'redundantstate'">
        <status
          v-if="record && record.isredundantrouter"
          :text="text ? text : ''"
          displayText
        />
        <status
          v-else
          :text="'N/A'"
          displayText
          :styles="{ 'min-width': '80px' }"
        />
      </template>
      <template v-if="column.key === 'resourcestate'">
        <a-badge v-if="$route.meta.name === 'host'" :status="hostStatusColor(text)" :text="$t(hostStatusLabel(text))" />
        <status
          v-else
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'powerstate'">
        <a-badge v-if="$route.meta.name === 'host'" :status="hostStatusColor(text)" :text="$t(hostStatusLabel(text))" />
        <status
          v-else
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'agentstate'">
        <status
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'ispaused'">
        <status
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'availability' && $route.path.startsWith('/extension')">
        <status :text="text ? text : ''" displayText />
      </template>
      <template v-if="column.key === 'cpunumber' && $route.path.split('/')[1] !== 'kubernetes'">
        <span>{{ record.serviceofferingdetails?.mincpunumber && record.serviceofferingdetails?.maxcpunumber ?
          `${record.serviceofferingdetails.mincpunumber} - ${record.serviceofferingdetails.maxcpunumber}` :
          record.cpunumber }}</span>
      </template>
      <template v-if="column.key === 'memory' && $route.path.split('/')[1] !== 'kubernetes'">
        <span>{{ record.serviceofferingdetails?.minmemory && record.serviceofferingdetails?.maxmemory ?
          `${formatAllocatedMemory(record.serviceofferingdetails.minmemory)} - ${formatAllocatedMemory(record.serviceofferingdetails.maxmemory)}` : formatAllocatedMemory(record.memory)
          }}</span>
      </template>
      <template v-if="column.key === 'quotastate'">
        <status
          :text="text ? text : ''"
          displayText
        />
      </template>
      <template v-if="column.key === 'qemuagentversion'">
        <a-badge v-if="text === 'Not Installed'" status="error" :text="$t('label.state.qemuagentversion.notinstalled')" />
        <a-badge v-else-if="text" status="success" :text="text" />
      </template>
      <template v-if="column.key === 'resources'">
        <span v-if="$route.meta.name === 'kubernetes' && record.clustertype === 'ExternalManaged'">N/A</span>
        <div v-else-if="hasValue(record.cpunumber) || hasValue(record.memory)" class="resource-summary">
          <span v-if="hasValue(record.cpunumber)" class="resource-item resource-item--cpu">
            <a-tooltip>
              <template #title>{{ $t('label.cpu') }}</template>
              <font-awesome-icon :icon="['fa-solid', 'fa-microchip']" class="resource-icon" />
            </a-tooltip>
            <span class="resource-value">{{ record.cpunumber }} CPU</span>
          </span>
          <span v-if="hasValue(record.memory)" class="resource-item resource-item--memory">
            <a-tooltip>
              <template #title>{{ $t('label.memory') }}</template>
              <font-awesome-icon :icon="['fa-solid', 'fa-memory']" class="resource-icon" />
            </a-tooltip>
            <span class="resource-value">{{ formatAllocatedMemory(record.memory) }}</span>
          </span>
        </div>
      </template>
      <template v-if="column.key === 'mirroringagentstatus'">
        <status :text="text ? text : ''" displayText />
      </template>
      <template v-if="column.key === 'drclusterstatus'">
        <status :text="text ? text : ''" displayText />
      </template>
      <template v-if="column.key === 'offerha'">
        {{ text ? $t('state.enabled') : $t('state.disabled')}}
      </template>
      <template v-if="column.key === 'vmstate'">
        <status :text="text ? text : ''" displayText vmState/>
      </template>
      <template v-if="column.key === 'vlan'">
        <router-link v-if="$route.path === '/guestvlans'" :to="{ path: '/guestvlans/' + record.id, query: guestVlanListQuery($route.query) }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'dnsservername' && $route.meta?.name === 'dnszone'">
        <router-link v-if="record.dnsserverid && $store.getters.apis?.listDnsServers" :to="{ path: '/dnsserver/' + record.dnsserverid }">{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'networkname'">
        <Ipv4SubnetResourceLink v-if="$route.meta?.name === 'ipv4subnets'" :record="record" field="networkname" />
        <router-link v-else :to="{ path: '/guestnetwork/' + record.networkid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'guestnetworkname'">
        <span v-if="['/router'].includes($route.path) && record.vpcid">
          <router-link :to="{ path: '/vpc/' + record.vpcid }">
            <deployment-unit-outlined />
            {{ record.vpcname || record.vpcid }}
          </router-link>
        </span>
        <router-link
          v-else
          :to="{ path: '/guestnetwork/' + record.guestnetworkid }"
        >
          <apartment-outlined />
          {{ text }}
        </router-link>
      </template>
      <template v-if="column.key === 'guest.networks' && record.network">
        <template
          v-for="(item, idx) in record.network"
          :key="idx"
        >
          <router-link v-if="guestVlanNetworkLocation(item, $store.getters.apis)" :to="guestVlanNetworkLocation(item, $store.getters.apis)">{{ item.name }}</router-link>
          <span v-else>{{ item.name }}</span>
          <span v-if="idx < (record.network.length - 1)">, </span>
        </template>
      </template>
      <template v-if="column.key === 'associatednetworkname' && $route.name !== 'autoscalevmgroup'">
        <public-ip-network-link v-if="$route.name === 'publicip' || $route.meta?.name === 'publicip'" :record="record" />
        <router-link v-else :to="{ path: '/guestnetwork/' + record.associatednetworkid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'vpcname'">
        <Ipv4SubnetResourceLink v-if="$route.meta?.name === 'ipv4subnets'" :record="record" field="vpcname" />
        <a v-else-if="record.vpcid">
          <router-link :to="{ path: '/vpc/' + record.vpcid }">{{ text || record.vpcid }}</router-link>
        </a>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'subnet' && $route.path === '/ipv4subnets'">
        <router-link :to="{ path: '/ipv4subnets/' + record.id, query: ipv4SubnetListQuery($route.query) }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'hostname'">
        <TableOverflowText
          v-if="isVmMainList"
          :text="text ?? ''"
          :location="record.hostid ? { path: '/host/' + record.hostid } : record.hostname ? { path: '/vm/' + record.id } : null" />
        <TableOverflowText
          v-else-if="$route.meta?.name === 'ldapsetting' && record.id"
          :text="text"
          :location="{ path: '/ldapsetting/' + record.id, query: ldapListQuery($route.query) }"
        />
        <router-link
          v-else-if="record.hostid"
          :to="{ path: '/host/' + record.hostid }"
        >{{ text }}</router-link>
        <router-link
          v-else-if="record.hostname"
          :to="{ path: $route.path + '/' + record.id }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'storage'">
        <router-link v-if="record.storageid" :to="{ path: '/storagepool/' + encodeURIComponent(record.storageid) }">{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'diskofferingname'">
        <LinkedDiskOffering :resource="record" />
      </template>
      <template v-for="(value, name) in thresholdMapping" :key="name">
        <template v-if="column.key === name">
          <TableOverflowText v-if="isVmMainList" :text="text ?? ''">
            <span
              :class="record[value.disable] ? 'alert-disable-threshold' : record[value.notification] ? 'alert-notification-threshold' : undefined"
              :style="record[value.disable] || record[value.notification] ? { padding: '10%' } : undefined">{{ text }}</span>
          </TableOverflowText>
          <span v-else>
            <span
              v-if="record[value.disable]"
              class="alert-disable-threshold"
            >
              {{ $route.meta.name === 'zone' ? zoneMetricText(text) || $t('label.unknown') : text }}
            </span>
            <span
              v-else-if="record[value.notification]"
              class="alert-notification-threshold"
            >
              {{ $route.meta.name === 'zone' ? zoneMetricText(text) || $t('label.unknown') : text }}
            </span>
            <span
              style="padding: 10%;"
              v-else
            >
              {{ $route.meta.name === 'zone' ? zoneMetricText(text) || $t('label.unknown') : text }}
            </span>
          </span>
          <a-tooltip v-if="$route.meta.name === 'storagepool' && name === 'disksizeallocatedgb'" :title="$t('message.storage.allocated.meaning')"><info-circle-outlined /></a-tooltip>
        </template>
      </template>
      <template v-if="column.key === 'level'">
        <span v-if="$route.meta?.name === 'event'">{{ text }}</span>
        <router-link v-else :to="eventRowLocation(record)">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'usageType'">
        {{ usageTypeMap[record.usagetype] }}
      </template>

      <template v-if="column.key === 'clustername'">
        <router-link :to="{ path: '/cluster/' + record.clusterid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'objectstore'">
        <router-link :to="{ path: '/objectstore/' + record.objectstorageid }">{{ text }}</router-link>
      </template>
      <template v-if="column.key === 'hsmprofile'">
        <router-link v-if="record.hsmprofileid" :to="{ path: '/hsmprofile/' + record.hsmprofileid }">{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'podname'">
        <router-link :to="{ path: '/pod/' + record.podid }">{{ text }}</router-link>
      </template>
      <template v-if="isVmMainList && column.key === 'account' && !record.owner && text">
        <TableOverflowText
          :text="text.startsWith('PrjAcct-') ? (record.projectname || record.account) + ' (' + $t('label.project') + ')' : text"
          :location="vmAccountLocation(text, record)" />
      </template>
      <template v-else-if="column.key === 'account' && $route.name !== 'autoscalevmgroup'">
        <template v-if="record.owner">
          <template
            v-for="(item, idx) in record.owner"
            :key="idx"
          >
            <span style="margin-right:5px">
              <span v-if="$store.getters.userInfo.roletype !== 'User'">
                <router-link
                  v-if="'user' in item"
                  :to="{ path: '/accountuser', query: { username: item.user, domainid: record.domainid }}"
                >{{ item.account + '(' + item.user + ')' }}</router-link>
                <router-link
                  v-else
                  :to="{ path: '/account', query: { name: item.account, domainid: record.domainid, dataView: true } }"
                >{{ item.account }}</router-link>
              </span>
              <span v-else>{{ item.user ? item.account + '(' + item.user + ')' : item.account }}</span>
            </span>
          </template>
        </template>
        <template v-if="text">
          <template v-if="!text.startsWith('PrjAcct-')">
            <router-link
              v-if="$route.path.startsWith('/quotasummary')"
              :to="{ path: `${$route.path}/${record.accountid}` }">{{ text }}</router-link>
            <router-link v-else-if="record.accountid" :to="{ path: '/account/' + record.accountid }">{{ text }}</router-link>
            <router-link
              v-else-if="$store.getters.userInfo.roletype !== 'User'"
              :to="{ path: '/account', query: { name: record.account, domainid: record.domainid, dataView: true } }">
              {{ text }}
            </router-link>
            <span v-else>{{ text }}</span>
          </template>
          <template v-else-if="$route.path.startsWith('/quotasummary')">
            <router-link :to="{ path: `${$route.path}/${record.accountid}` }">
              {{ (record.projectname || record.account).concat(' (').concat($t('label.project')).concat(')') }}
            </router-link>
          </template>
          <span v-else>{{ (record.projectname || record.account).concat(' (').concat($t('label.project')).concat(')') }}</span>
        </template>
      </template>
      <template v-if="column.key === 'resource'">
        <resource-label
          :resourceType="record.resourcetype"
          :resourceId="record.resourceid"
          :resourceName="record.resourcename"
        />
      </template>
      <template v-if="column.key === 'domain'">
        <span v-if="record.domainid && $store.getters.userInfo.roletype !== 'User'">
          <template v-for="(id, idx) in record.domainid.split(',')" :key="id">
            <router-link :to="{ path: '/domain/' + id, query: { tab: 'details' } }">
              {{ record.domain.split(',')[idx] || id }}
            </router-link>
            <span v-if="idx < record.domainid.split(',').length - 1">, </span>
          </template>
        </span>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'domainpath'">
        <TableOverflowText
          v-if="$route.meta?.name === 'oauthsetting'"
          :text="record.domainid ? text || record.domainid : $t('label.oauth.scope.global')"
          :location="record.domainid && 'listDomains' in $store.getters.apis ? { path: '/domain/' + record.domainid, query: { tab: 'details' } } : null" />
        <TableOverflowText
          v-else-if="$route.meta?.name === 'ldapsetting'"
          :text="text"
          :location="record.domainid && 'listDomains' in $store.getters.apis ? { path: '/domain/' + record.domainid, query: { tab: 'details' } } : null"
        />
        <router-link
          v-else-if="record.domainid && !record.domainid.includes(',') && $router.resolve('/domain/' + record.domainid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/domain/' + record.domainid, query: { tab: 'details' } }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'zone'">
        <router-link
          v-if="record.zoneid && !record.zoneid.includes(',') && $router.resolve('/zone/' + record.zoneid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/zone/' + record.zoneid }"
        >{{ text || record.zoneid }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'zonename' && $route.name !== 'autoscalevmgroup'">
        <TableOverflowText v-if="isVmMainList" :text="text ?? ''" :location="vmZoneLocation(record.zoneid)" />
        <router-link
          v-else-if="$router.resolve('/zone/' + record.zoneid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/zone/' + record.zoneid }"
        >{{ text }}</router-link>
        <router-link
          v-else-if="$router.resolve('/zones/' + record.zoneid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/zones/' + record.zoneid }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'rolename'">
        <router-link
          v-if="record.roleid && $router.resolve('/role/' + record.roleid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/role/' + record.roleid }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'project'">
        <router-link
          v-if="canLinkProject(record)"
          :to="{ path: '/project/' + record.projectid }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'parentname' && ['snapshot'].includes($route.path.split('/')[1])">
        <router-link
          v-if="record.parent && $router.resolve('/snapshot/' + record.parent).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/snapshot/' + record.parent }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'parentName' && ['vmsnapshot'].includes($route.path.split('/')[1])">
        <router-link
          v-if="record.parent && $router.resolve('/vmsnapshot/' + record.parent).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/vmsnapshot/' + record.parent }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'templateversion'">
        <span> {{ record.version }} </span>
      </template>
      <template v-if="column.key === 'drsimbalance'">
        <span> {{ record.drsimbalance }} </span>
      </template>
      <template v-if="column.key === 'softwareversion'">
        <span> {{ record.softwareversion ? record.softwareversion : 'N/A' }} </span>
      </template>
      <template v-if="column.key === 'readonly'">
        <status
          :text="record.readonly ? 'ReadOnly' : 'ReadWrite'"
          displayText
        />
      </template>
      <template v-if="column.key === 'requiresupgrade'">
        <a-badge :status="record.requiresupgrade ? 'warning' : 'default'" :text="$t(record.requiresupgrade ? 'label.yes' : 'label.no')" />
      </template>
      <template v-if="column.key === 'loadbalancerrule'">
        <InternalLbRules v-if="$route.meta.name === 'ilb'" :record="record" :loading="loading" />
        <span v-else> {{ record.loadbalancerrule }} </span>
      </template>
      <template v-if="$route.meta.name === 'kubernetes' && column.key === 'clustertype'">{{ $t(record.clustertype === 'ExternalManaged' ? 'label.external.managed' : 'label.cloud.managed') }}</template>
      <template v-if="column.key === 'autoscalingenabled'">
        <a-badge :status="record.autoscalingenabled ? 'processing' : 'default'" :text="$t(record.autoscalingenabled ? 'label.cks.cluster.autoscaling.enabled' : 'label.cks.cluster.autoscaling.disabled')" />
      </template>
      <template v-if="column.key === 'current'">
        <span v-if="$route.name === 'vmsnapshot'">{{ $t(record.current ? 'label.vmsnapshot.current.yes' : 'label.vmsnapshot.current.no') }}</span>
        <status v-else :text="record.current ? record.current.toString() : 'false'" />
      </template>
      <template v-if="column.key === 'enabled'">
        <a-badge :status="record.enabled ? 'success' : 'default'" :text="$t(record.enabled ? 'label.enabled' : 'label.disabled')" />
      </template>
      <template v-if="$route.meta?.name === 'publicip' && ['allocated', 'issystem', 'issourcenat', 'isstaticnat', 'fordisplay'].includes(column.key)"><public-ip-detail-value :resource="record" :field="column.key" compact /></template>
      <template
        v-if="!($route.meta?.name === 'publicip' && column.key === 'allocated') && (['created', 'sent', 'removed', 'effectiveDate', 'endDate', 'allocated', 'startdate', 'enddate'].includes(column.key) && !(['startdate', 'enddate'].includes(column.key) && ['vm', 'vnfapp', 'autoscalevmgroup'].includes($route.path.split('/')[1])) || (['startdate'].includes(column.key) && ['webhook'].includes($route.path.split('/')[1])) || (column.key === 'allocated' && ['asnumbers', 'publicip', 'ipv4subnets'].includes($route.meta.name) && text))"
      >
        {{ text && $toLocaleDate(text) }}
      </template>
      <template
        v-if="['startdate', 'enddate'].includes(column.key) && ['vm', 'vnfapp', 'autoscalevmgroup'].includes($route.path.split('/')[1])"
      >
        {{ getDateAtTimeZone(text, record.timezone) }}
      </template>
      <template v-if="column.key === 'payloadurl'">
        <copy-label :label="text" />
      </template>
      <template v-if="column.key === 'usageid'">
        <copy-label :label="text" />
      </template>
      <template v-if="column.key === 'eventtype'">
        <router-link
          v-if="$router.resolve('/event/' + record.eventid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/event/' + record.eventid }"
        >{{ translateEventType(text) }}</router-link>
        <span v-else>{{ translateEventType(text) }}</span>
      </template>
      <template v-if="column.key === 'gpucardname'">
        <router-link
          v-if="$router.resolve('/gpucard/' + record.gpucardid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/gpucard/' + record.gpucardid }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'managementservername'">
        <router-link
          v-if="$router.resolve('/managementserver/' + record.managementserverid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/managementserver/' + record.managementserverid }"
        >{{ text }}</router-link>
        <router-link
          v-else-if="$router.resolve('/managementservers/' + record.managementserverid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/managementservers/' + record.managementserverid }"
        >{{ text }}</router-link>
        <span v-else>{{ text }}</span>
      </template>
      <template v-if="column.key === 'payload'">
        <a-button
          v-if="inlineWebhookDelivery"
          type="link"
          :aria-label="$t('label.webhook.delivery.details')"
          @click="$emit('open-webhook-delivery', record)"
        >{{ getTrimmedText(text, 48) || $t('label.webhook.delivery.details') }}</a-button>
        <router-link
          v-else-if="$router.resolve('/webhookdeliveries/' + record.id).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/webhookdeliveries/' + record.id }"
        >{{ getTrimmedText(text, 48) }}</router-link>
        <span v-else> {{ getTrimmedText(text, 48) }} </span>
        <QuickView
          style="margin-left: 5px"
          :actions="actions"
          :resource="record"
          :enabled="quickViewEnabled(actions, columns, column.key)"
          @exec-action="$parent.execAction"
        />
      </template>
      <template v-if="column.key === 'webhookname'">
        <router-link
          v-if="$router.resolve('/webhook/' + record.webhookid).matched[0].redirect !== '/exception/404'"
          :to="{ path: '/webhook/' + record.webhookid }"
        >{{ text }}</router-link>
        <span v-else> {{ text }} </span>
      </template>
      <template v-if="column.key === 'extensionname'">
        <router-link v-if="$router.resolve('/extension/' + record.extensionid).matched[0].redirect !== '/exception/404'" :to="{ path: '/extension/' + record.extensionid }">{{ text }}</router-link>
        <span v-else>  {{ text + record}} </span>
      </template>
      <template v-if="column.key === 'success'">
        <status :text="text ? 'success' : 'error'" />
      </template>
      <template v-if="column.key === 'response'">
        <span> {{ getTrimmedText(text, 48) }} </span>
      </template>
      <template
        v-if="column.key === 'duration' && ['webhook', 'webhookdeliveries'].includes($route.path.split('/')[1])">
        <span> {{ getDuration(record.startdate, record.enddate) }} </span>
      </template>
      <template v-if="column.key === 'kvdoenable'">
        <status :text="record.kvdoenable ? 'enabled' : 'disabled'" displayText/>
      </template>
      <template v-if="column.key === 'usedfsbytes'">
        <span v-if="text">
          {{ isNaN(text) ? text : (parseFloat(parseFloat(text) / 1024.0 / 1024.0 / 1024.0).toFixed(2) + ' GiB') }}
        </span>
      </template>
      <template v-if="['cluster', 'zone'].includes($route.meta.name) && column.key === 'haenable'">
        <status :text="zoneFeatureState(record.resourcedetails?.resourceHAEnabled ?? false)" :display-label="$t(zoneFeatureLabel(record.resourcedetails?.resourceHAEnabled ?? false))" display-text />
      </template>
      <template v-if="$route.meta.name === 'host' && column.key === 'hastate'">
        <a-badge :status="hostStatusColor(record.hostha?.hastate)" :text="$t(hostStatusLabel(record.hostha?.hastate))" />
      </template>
      <template v-if="$route.meta.name === 'host' && column.key === 'haenable'">
        <a-badge :status="hostStatusColor(record.hostha?.haenable)" :text="$t(hostStatusLabel(record.hostha?.haenable))" />
      </template>
      <template v-if="['startdate', 'enddate'].includes(column.key) && $route.path.split('/')[1] === 'quotasummary'">
        {{ $toLocaleDate(text.replace('\'T\'', ' ')) }}
      </template>
      <template v-if="['isfeatured'].includes(column.key) && ['guestoscategory'].includes($route.path.split('/')[1])">
        {{ record.isfeatured ? $t('label.yes') : $t('label.no') }}
      </template>
      <template v-if="['agentscount'].includes(column.key)">
        <router-link
          v-if="['managementserver'].includes($route.path.split('/')[1]) && $router.resolve('/host').matched[0].redirect !== '/exception/404'"
          :to="{ path: '/host', query: { managementserverid: record.id } }">
          {{ text }}
        </router-link>
        <span v-else> {{ text }} </span>
      </template>
      <template v-if="column.key === 'order'">
        <div class="shift-btns">
          <a-tooltip
            :name="text"
            placement="top"
          >
            <template #title>{{ $t('label.move.to.top') }}</template>
            <a-button
              shape="round"
              :aria-label="$t('label.move.to.top')"
              :disabled="systemOfferingOrderDisabled"
              @click="moveItemTop(record)"
              class="shift-btn"
            >
              <template #icon>
                <DoubleLeftOutlined class="shift-btn--rotated" />
              </template>
            </a-button>
          </a-tooltip>
          <a-tooltip placement="top">
            <template #title>{{ $t('label.move.to.bottom') }}</template>
            <a-button
              shape="round"
              :aria-label="$t('label.move.to.bottom')"
              :disabled="systemOfferingOrderDisabled"
              @click="moveItemBottom(record)"
              class="shift-btn"
            >
              <template #icon>
                <DoubleRightOutlined class="shift-btn--rotated" />
              </template>
            </a-button>
          </a-tooltip>
          <a-tooltip placement="top">
            <template #title>{{ $t('label.move.up.row') }}</template>
            <a-button
              shape="round"
              :aria-label="$t('label.move.up.row')"
              :disabled="systemOfferingOrderDisabled"
              @click="moveItemUp(record)"
              class="shift-btn"
            >
              <template #icon>
                <CaretUpOutlined />
              </template>
            </a-button>
          </a-tooltip>
          <a-tooltip placement="top">
            <template #title>{{ $t('label.move.down.row') }}</template>
            <a-button
              shape="round"
              :aria-label="$t('label.move.down.row')"
              :disabled="systemOfferingOrderDisabled"
              @click="moveItemDown(record)"
              class="shift-btn"
            >
              <template #icon>
                <CaretDownOutlined />
              </template>
            </a-button>
          </a-tooltip>
        </div>
      </template>

      <template v-if="column.key === 'value'">
        <a-input
          v-if="editableValueKey === record.key"
          v-focus="true"
          :defaultValue="record.value"
          :disabled="!('updateConfiguration' in $store.getters.apis)"
          v-model:value="editableValue"
          @keydown.esc="editableValueKey = null"
          @pressEnter="saveValue(record)"
        >
        </a-input>
        <template v-else-if="['webhook'].includes($route.path.split('/')[1])">
          <span style="word-break: break-all">{{ text }}</span>
          <QuickView
            style="margin-left: 5px"
            :actions="actions"
            :resource="record"
            :enabled="quickViewEnabled(actions, columns, column.key)"
            @exec-action="$parent.execAction"
          />
        </template>
        <div
          v-else
          style="width: 200px; word-break: break-all"
        >
          {{ text }}
        </div>
      </template>
      <template v-if="column.key === 'actions'">
        <tooltip-button
          :tooltip="$t('label.edit')"
          :disabled="!('updateConfiguration' in $store.getters.apis)"
          v-if="editableValueKey !== record.key"
          icon="edit-outlined"
          @onClick="editValue(record)"
        />
        <tooltip-button
          :tooltip="$t('label.cancel')"
          @onClick="editableValueKey = null"
          v-if="editableValueKey === record.key"
          iconType="CloseCircleTwoTone"
          iconTwoToneColor="#f5222d"
        />
        <tooltip-button
          :tooltip="$t('label.ok')"
          :disabled="!('updateConfiguration' in $store.getters.apis)"
          @onClick="saveValue(record)"
          v-if="editableValueKey === record.key"
          iconType="CheckCircleTwoTone"
          iconTwoToneColor="#52c41a"
        />
        <tooltip-button
          :tooltip="$t('label.reset.config.value')"
          @onClick="$resetConfigurationValueConfirm(item, resetConfig)"
          v-if="editableValueKey !== record.key"
          icon="reload-outlined"
          :disabled="!('resetConfiguration' in $store.getters.apis) || record.value === record.defaultvalue"
        />
      </template>
      <template v-if="column.key === 'gpuDeviceActions'">
        <a-popconfirm
          v-if="record.state === 'Disabled'"
          :title="`${$t('label.action.enable.gpu.device')}?`"
          @confirm="$emit('enable-gpu-device', record)"
          :okText="$t('label.yes')"
          :cancelText="$t('label.no')"
        >
          <tooltip-button
            :tooltip="$t('label.enable.gpu.device')"
            :disabled="!('enableGpuDevice' in $store.getters.apis)"
            icon="play-circle-outlined"
          />
        </a-popconfirm>
        <a-popconfirm
          v-else
          :title="`${$t('label.action.disable.gpu.device')}?`"
          @confirm="$emit('disable-gpu-device', record)"
          :okText="$t('label.yes')"
          :cancelText="$t('label.no')"
        >
          <tooltip-button
            :tooltip="$t('label.disable.gpu.device')"
            :disabled="!('disableGpuDevice' in $store.getters.apis)"
            icon="pause-circle-outlined"
          />
        </a-popconfirm>
      </template>
      <template v-if="column.key === 'usageActions'">
        <tooltip-button
          :tooltip="$t('label.view')"
          icon="search-outlined"
          @onClick="$emit('view-usage-record', record)"
        />
        <slot></slot>
      </template>
      <template v-if="column.key === 'tariffActions'">
        <tooltip-button
          :tooltip="$t('label.edit')"
          v-if="editableValueKey !== record.key"
          :disabled="!('quotaTariffUpdate' in $store.getters.apis)"
          icon="edit-outlined"
          @onClick="editTariffValue(record)"
        />
        <slot></slot>
      </template>
      <template v-if="column.key === 'scheduleActions'">
        <slot
          name="scheduleActions"
          :record="record"
        ></slot>
      </template>
      <template v-if="column.key === 'vgpuActions'">
        <slot name="actionButtons" :record="record" :actions="actions"></slot>
      </template>
      <template v-if="column.key === 'operator'">
        <span>{{ formatOperator(text) }}</span>
      </template>
      <template v-if="column.key === 'threshold' && $route.path.split('/')[1] === 'alertRules'">
        <span>{{ formatThresholdLabelSafe(record) }}</span>
      </template>
      </template>
    </template>
    <template v-if="hasSelected || (viewportScroll && tableSelection)" #footer>
      <span :aria-live="viewportScroll ? 'polite' : undefined">
        {{ $t('label.items.selected.count', [selectedRowKeys.length]) }}
      </span>
    </template>
    </a-table>
  </div>
  <ResourceContextMenu
    v-if="showContextQuickView"
    :actions="contextMenuActions"
    :entries="contextQuickViewEntries"
    :resource="contextQuickViewRecord"
    :position="contextQuickViewPosition"
    :selectedRowKeys="$route.name === 'vmsnapshot' && selectedRowKeys.length < 2 ? [] : selectedRowKeys"
    :selectedItems="$route.name === 'vmsnapshot' && selectedRowKeys.length < 2 ? [] : selectionList"
    :titleOverride="contextMenuTitle"
    :titleSuffix="selectedRowKeys.length > 1 ? $t('label.items.more', [selectedRowKeys.length - 1]) : ''"
    @close="closeContextQuickView"
    @exec-action="handleContextAction"
    @execute-entry="handleContextEntry" />
</template>

<script>
import { h } from 'vue'
import { formatAllocatedMemory } from '@/utils/units'
import { allocationLabel, diskOfferingStorageLabel } from '@/utils/volumeAllocation'
import { gpuInventoryMode, profileVram } from '@/utils/gpuPresentation'
import { runtimeCatalogListQuery } from '@/utils/runtimeCatalog'
import { changedSelectionAnchor, defaultListContextEntries, isListRowClick, listGroupActionAvailable, listSelectionForClick, MOLD_SELECTION_WIDTH, moldListRecords, visibleListRowKeys } from '@/utils/moldListSelection'
import { moldListColumns, moldListColumnsWithFixedSelection, moldListScroll } from '@/utils/moldListColumns'
import '@/style/components/view/mold-list-table.css'
import RuntimeCatalogValue from '@/components/view/RuntimeCatalogValue'
import Ipv4SubnetResourceLink from '@/components/widgets/Ipv4SubnetResourceLink'
import { dnsServerListQuery } from '@/utils/dnsServer'
import { hostStatusColor, hostStatusLabel } from '@/utils/hostPresentation'
import { systemOfferingListQuery, systemOfferingValue } from '@/utils/systemOfferingTypes'
import { canReorderSystemOffering, readSystemOfferingOrder, systemOfferingOrderChanges } from '@/utils/systemOfferingOrder'
import { zoneFeatureLabel, zoneFeatureState, zoneListQuery, zoneMetricText } from '@/utils/zone'
import { extensionListQuery } from '@/utils/extension'
import { webhookListDetailQuery } from '@/utils/webhookDeliveryQuery'
import { clusterListQuery, clusterStateLabel } from '@/utils/clusterSearch'
import { primaryStorageListQuery } from '@/utils/primaryStorageSearch'
import { secondaryStorageListQuery } from '@/utils/secondaryStorageSearch'
import { hostListQuery } from '@/utils/hostSearch'
import { dnsZoneListQuery } from '@/utils/dnsZone'
import { oauthListQuery } from '@/utils/oauthConfiguration'
import { ldapListQuery } from '@/utils/ldapConfiguration'
import { ipv4SubnetListQuery } from '@/utils/ipv4Subnet'
import AclScopeValue from '@/components/view/AclScopeValue'
import { projectDetailLocation } from '@/utils/projectSearch'
import { accountDetailLocation } from '@/utils/accountSearch'
import { roleDetailLocation } from '@/utils/roleSearch'
import { aclDisplayLabel, aclListDetailLocation, isAclListRoute } from '@/utils/vpcAclAccess'
import { eventDetailLocation, eventTypeLabel, isEventDetailRoute, isEventTimelineRoute } from '@/utils/eventTimeline'
import { storageOperationLabel } from '@/utils/vmStorageOperations'
import S2sGatewayValue from '@/components/view/S2sGatewayValue'
import { networkTypeLabel } from '@/utils/networkLifecycle'
import { kmsDetailLocation } from '@/utils/kmsNavigation'
import { kmsListRoute } from '@/utils/kmsSearch'
import { kmsCellLabel, kmsTableColumns } from '@/utils/kmsPresentation'
import TableOverflowText from '@/components/view/TableOverflowText'
import ListColumnPicker from '@/components/view/ListColumnPicker'
import { kubernetesIsoDetailQuery } from '@/utils/kubernetesIsoSearch'
import { isoDetailQuery } from '@/utils/isoSearch'
import { templateDetailQuery } from '@/utils/templateSearch'
import IsoListCell from '@/components/view/IsoListCell'
import { networkDetailLocation } from '@/utils/guestNetworkSearch'
import { policyInterval, policySchedule, policyScheduling } from '@/utils/snapshotPolicyPresentation'
import { policyVolumePath } from '@/utils/snapshotPolicyDetail'
import AutoScaleListCell from '@/views/compute/AutoScaleListCell'
import InstanceGroupSummary from '@/views/compute/InstanceGroupSummary'
import { snapshotListSize, snapshotListInterval, snapshotListSizeValue } from '@/utils/storageSnapshotPresentation'
import { listRowKey } from '@/utils/listRefresh'
import { snapshotCopyList } from '@/utils/storageSnapshotSearch'
import { sshKeyPairLink } from '@/utils/sshKeyPairIdentity'
import { getAPI, postAPI } from '@/api'
import BackupProgress from '@/components/view/BackupProgress'
import OsLogo from '@/components/widgets/OsLogo'
import Status from '@/components/widgets/Status'
import { vpnConnectionDisplaySupported, vpnConnectionState } from '@/utils/s2sConnection'
import TemplateAvailability from '@/components/widgets/TemplateAvailability'
import KubernetesIsoListCell from '@/components/widgets/KubernetesIsoListCell'
import KeyboardTooltip from '@/components/widgets/KeyboardTooltip'
import CloneFlattenControl from '@/components/widgets/CloneFlattenControl'
import { getFastClonePhase, getFastClonePhaseLabel, getFastClonePhaseColor } from '@/utils/fastClone'
import ResourceContextMenu from '@/components/view/ResourceContextMenu'
import QuickView from '@/components/view/QuickView'
import ResourceIcon from '@/components/view/ResourceIcon'
import CopyLabel from '@/components/widgets/CopyLabel'
import { cniDetailLink } from '@/utils/cniDeletion'
import AffinityGroupPolicy from '@/views/compute/AffinityGroupPolicy'
import LinkedDiskOffering from '@/components/offering/LinkedDiskOffering'
import GuestNetworkSummary from '@/components/view/GuestNetworkSummary'
import ResourceLabel from '@/components/widgets/ResourceLabel'
import TooltipButton from '@/components/widgets/TooltipButton'
import { createPathBasedOnVmType } from '@/utils/plugins'
import { validateLinks } from '@/utils/links'
import { volumeVmPath } from '@/utils/storageUi'
import NetworkIpVmLink from '@/components/widgets/NetworkIpVmLink'
import PublicIpStatus from '@/components/widgets/PublicIpStatus'
import PublicIpDetailValue from '@/components/widgets/PublicIpDetailValue'
import AsnListCell from '@/components/view/AsnListCell'
import { guestVlanListQuery, guestVlanNetworkLocation } from '@/utils/guestVlan'
import PublicIpNetworkLink from '@/components/widgets/PublicIpNetworkLink'
import VpnPsk from '@/components/network/VpnPsk'
import InternalLbRules from '@/components/network/InternalLbRules'
import cronstrue from 'cronstrue/i18n'
import moment from 'moment-timezone'
import { timeZoneName } from '@/utils/timezone'
import { FileTextOutlined } from '@ant-design/icons-vue'
import { Empty, Tooltip } from 'ant-design-vue'
import scrollActivity, { tableScrollSelector } from '@/utils/scrollActivity'
import SharedFSCapacitySummary from '@/views/storage/SharedFSCapacitySummary.vue'
import SharedFSSetupStatus from '@/views/storage/SharedFSSetupStatus.vue'
import SharedFSBootRecoverySummary from '@/views/storage/SharedFSBootRecoverySummary.vue'

import { observationKey, observationTone } from '@/utils/vmObservation'
import { vmDisplayName, isVmIdentityRoute } from '@/utils/vmIdentity'
import VpnUserValue from '@/components/widgets/VpnUserValue'
import { vpnUserListQuery } from '@/utils/vpnUserSearch'
import { publicIpDetailLocation } from '@/utils/publicIpSearch'
import { s2sGatewayDetailLocation, vpnConnectionDetailLocation, vpnConnectionListRoute } from '@/utils/s2sGatewaySearch'
import { vnfDetailLocation } from '@/utils/vnfSearch'
import { backupColumnVisible } from '@/utils/backupProviderVisibility'
import { isKbossBackupProvider } from '@/utils/ablestackBackupPolicy'

const vmTextColumns = new Set([
  'instancename', 'arch', 'project', 'backupofferingname', 'serviceofferingname', 'cputotal',
  'memorytotal', 'memoryreserved', 'networkread', 'networkwrite', 'diskread', 'diskwrite', 'diskiopstotal'
])

const vmColumnWidths = {
  displayname: 252,
  instancename: 112,
  state: 116,
  haenable: 116,
  observation: 156,
  resources: 176,
  qemuagentversion: 92,
  ipaddress: 182,
  templatetype: 90,
  backupofferingname: 112,
  arch: 84,
  hostname: 116,
  account: 104,
  project: 110,
  zonename: 100,
  serviceofferingname: 134,
  filtercolumn: 44
}

export default {
  name: 'ListView',
  directives: { scrollActivity },
  components: {
    RuntimeCatalogValue,
    Empty,
    Ipv4SubnetResourceLink,
    VpnUserValue,
    AclScopeValue,
    S2sGatewayValue,
    TemplateAvailability,
    KubernetesIsoListCell,
    KeyboardTooltip,
    TableOverflowText,
    InternalLbRules,
    VpnPsk,
    NetworkIpVmLink,
    PublicIpStatus,
    PublicIpDetailValue,
    PublicIpNetworkLink,
    AsnListCell,
    BackupProgress,
    SharedFSCapacitySummary,
    SharedFSSetupStatus,
    SharedFSBootRecoverySummary,
    LinkedDiskOffering,
    AffinityGroupPolicy,
    AutoScaleListCell,
    InstanceGroupSummary,
    OsLogo,
    IsoListCell,
    Status,
    CloneFlattenControl,
    ResourceContextMenu,
    QuickView,
    CopyLabel,
    GuestNetworkSummary,
    TooltipButton,
    ResourceIcon,
    ResourceLabel,
    FileTextOutlined
  },
  emits: [
    'open-webhook-delivery',
    'disable-gpu-device',
    'edit-tariff-action',
    'enable-gpu-device',
    'refresh',
    'selection-change',
    'table-change',
    'update-selected-columns',
    'view-usage-record'
  ],
  props: {
    tableScroll: { type: Object, default: null },
    detailTab: Boolean,
    vmReadFailed: Boolean,
    viewportScroll: { type: Boolean, default: false },
    viewportScope: { type: [String, Number], default: undefined },
    standardList: { type: Boolean, default: undefined },
    kmsTable: { type: Boolean, default: false },
    resourcePath: { type: String, default: '' },
    resourceLink: { type: Function, default: null },
    selectionDisabled: { type: Function, default: () => false },
    usageTypeMap: { type: Object, default: () => ({}) },
    keyboardContextMenu: { type: Boolean, default: false },
    columns: {
      type: Array,
      required: true
    },
    columnKeys: {
      type: Array,
      default: () => []
    },
    selectedColumns: {
      type: Array,
      default: () => []
    },
    items: {
      type: Array,
      required: true
    },
    emptyText: {
      type: String,
      default: ''
    },
    loading: {
      type: Boolean,
      default: false
    },
    actions: {
      type: Array,
      default: () => []
    },
    inlineWebhookDelivery: { type: Boolean, default: false },
    explicitlyAllowRowSelection: {
      type: Boolean,
      default: false
    },
    currentPage: {
      type: Number
    },
    pageSize: {
      type: Number
    }
  },
  inject: {
    parentFetchData: { default: undefined },
    parentToggleLoading: { default: undefined },
    resourceViewportEnabled: { default: () => () => false }
  },
  data () {
    return {
      systemOfferingOrderBusy: false,
      systemOfferingTableSorted: false,
      selectedRowKeys: [],
      selectionAnchor: null,
      editableValueKey: null,
      editableValue: '',
      resourceIcon: '',
      thresholdMapping: {
        cpuused: {
          notification: 'cputhreshold',
          disable: 'cpudisablethreshold'
        },
        cpuallocated: {
          notification: 'cpuallocatedthreshold',
          disable: 'cpuallocateddisablethreshold'
        },
        memoryused: {
          notification: 'memorythreshold',
          disable: 'memorydisablethreshold'
        },
        memoryallocated: {
          notification: 'memoryallocatedthreshold',
          disable: 'memoryallocateddisablethreshold'
        },
        cpuusedghz: {
          notification: 'cputhreshold',
          disable: 'cpudisablethreshold'
        },
        cpuallocatedghz: {
          notification: 'cpuallocatedthreshold',
          disable: 'cpuallocateddisablethreshold'
        },
        memoryusedgb: {
          notification: 'memorythreshold',
          disable: 'memorydisablethreshold'
        },
        memoryallocatedgb: {
          notification: 'memoryallocatedthreshold',
          disable: 'memoryallocateddisablethreshold'
        },
        disksizeusedgb: {
          notification: 'storageusagethreshold',
          disable: 'storageusagedisablethreshold'
        },
        disksizeallocatedgb: {
          notification: 'storageallocatedthreshold',
          disable: 'storageallocateddisablethreshold'
        }
      },
      resourceIdToValidLinksMap: {},
      listDayOfWeek: ['sunday', 'monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday'],
      columnPickerVisible: false,
      contextQuickViewVisible: false,
      contextQuickViewRecord: null,
      contextQuickViewEntries: [],
      contextQuickViewPosition: {
        x: 0,
        y: 0
      }
    }
  },
  watch: {
    actions () { if (this.$route.name === 'snapshot') this.closeContextQuickView() },
    items: {
      deep: true,
      handler (newData, oldData) {
        if (newData === oldData) return
        const selected = new Set(this.selectedRowKeys)
        const current = this.standardTable ? this.standardRecords : this.items
        const rows = current.filter(record => selected.has(this.listRowKey(record)) && !this.selectionDisabled(record))
        if (selected.size) this.setSelection(rows.map(this.listRowKey))
        if (this.selectionAnchor !== null && !current.some(record => this.listRowKey(record) === this.selectionAnchor && !this.selectionDisabled(record))) {
          this.selectionAnchor = null
        }
        this.items.forEach(record => {
          this.resourceIdToValidLinksMap[record.id] = validateLinks(this.$router, false, record)
        })
      }
    },
    selectedRowKeys (newVal, oldVal) {
      if (newVal === oldVal) {
        return
      }
      // Close any open context menu when selection changes
      this.closeContextQuickView()
    },
    '$route.fullPath' () {
      if (this.scrollInViewport) {
        const viewport = this.$refs.tableViewport?.querySelector(tableScrollSelector)
        if (viewport) viewport.scrollTop = 0
      }
      this.columnPickerVisible = false
      // Clear selection when navigating between routes or revisiting list screens
      this.resetSelection()
      this.closeContextQuickView()
    }
  },
  computed: {
    scrollInViewport () { return this.viewportScroll || (this.detailTab && this.resourceViewportEnabled()) },
    detailTabScope () {
      if (!this.detailTab) return undefined
      return JSON.stringify([this.$route.path, this.items[0]?.id, this.items.at(-1)?.id])
    },
    tableScrollSelector () { return tableScrollSelector },
    isVmMainList () { return this.$route.path === '/vm' && !this.resourcePath },
    standardTable () {
      return this.standardList ?? Boolean(this.$route.name && this.$route.path !== '/dashboard' && !this.$route.params?.id && !this.resourcePath)
    },
    standardRecords () { return moldListRecords(this.items) },
    multipleSelection () {
      if (!this.standardTable) return this.explicitlyAllowRowSelection || this.enableGroupAction() || this.$route.name === 'event'
      if (snapshotCopyList(this.$route)) return false
      const apis = this.$store.getters.apis || {}
      return this.actions.some(action => action.groupAction && action.api in apis)
    },
    tableSelection () {
      if (!this.standardTable && !this.multipleSelection) return null
      return {
        selectedRowKeys: this.selectedRowKeys,
        onChange: this.onSelectChange,
        getCheckboxProps: record => ({ disabled: this.selectionDisabled(record) }),
        columnWidth: MOLD_SELECTION_WIDTH,
        hideSelectAll: this.standardTable && !this.multipleSelection
      }
    },
    tableColumns () {
      const columns = this.standardTable && this.tableSelection ? moldListColumnsWithFixedSelection(this.displayColumns) : this.displayColumns
      if (!(this.standardTable || this.isIsoMainList || this.isKubernetesIsoMainList || this.kmsTable || this.isUsageList)) return columns

      // Ant Design can evaluate headerCell slots outside Vue's render cycle on refresh.
      return columns.map(column => {
        if (this.isKubernetesIsoMainList && column.key === 'filtercolumn') {
          return {
            ...column,
            title: () => h(ListColumnPicker, {
              visible: this.columnPickerVisible,
              columns: this.columnKeys.map(name => ({
                key: this.getColumnKey(name),
                label: this.$t('label.' + String(this.getColumnTitle(name)).toLowerCase())
              })),
              selectedColumns: this.selectedColumns,
              onVisibility: this.columnPickerVisibility,
              onContentMounted: this.columnPickerContentMounted,
              onClose: this.closeColumnPicker,
              onToggle: this.updateSelectedColumns
            })
          }
        }
        const { title } = column
        if (typeof title !== 'string' || !title) return column
        if (this.isKubernetesIsoMainList) {
          return {
            ...column,
            title: () => h(KeyboardTooltip, { title }, {
              default: () => h('span', { tabindex: 0, class: 'kubernetes-iso-header-text' }, title)
            })
          }
        }
        if (this.isIsoMainList && column.sorter) {
          return {
            ...column,
            title: () => h(Tooltip, { title: this.$t('message.iso.search.sort.page'), trigger: ['hover', 'focus'] }, {
              default: () => h('span', { tabindex: 0 }, title)
            })
          }
        }
        if (this.standardTable || this.isUsageList || (this.kmsTable && column.key !== 'filtercolumn')) {
          return { ...column, title: () => h(TableOverflowText, { text: title }) }
        }
        return column
      })
    },
    standardTableScroll () {
      if (this.isVmMainList) return this.vmTableScroll
      return moldListScroll(this.displayColumns, this.tableScroll || this.kmsTableScroll || this.systemOfferingTableScroll ||
        this.kubernetesIsoTableScroll || this.isoTableScroll || this.templateTableScroll)
    },
    vmTextColumns () { return vmTextColumns },
    vmTableScroll () {
      return this.isVmMainList ? { x: this.displayColumns.reduce((total, column) => total + column.width, MOLD_SELECTION_WIDTH) } : null
    },
    isUsageList () { return this.$route.path === '/usage' && !this.resourcePath },
    isRuntimeCatalogList () { return this.$route.path === '/runtimebundle' && !this.resourcePath },
    emptyTableImage () { return Empty.PRESENTED_IMAGE_SIMPLE },
    fixedOrderControls () { return !this.resourcePath && ['/systemoffering', '/computeoffering', '/diskoffering', '/networkoffering', '/vpcoffering', '/template', '/iso', '/guestoscategory'].includes(this.$route.path) },
    systemOfferingOrder () { return this.$route.path === '/systemoffering' },
    systemOfferingOrderAvailable () { return !!this.$store.getters.apis.listConfigurations && canReorderSystemOffering(this.$route.query, this.systemOfferingTableSorted) },
    systemOfferingOrderDisabled () { return this.systemOfferingOrder && (!this.systemOfferingOrderAvailable || this.systemOfferingOrderBusy) },
    isProjectMainList () { return this.$route.meta?.name === 'project' && !this.$route.params?.id && !this.resourcePath },
    scrollRegionLabel () {
      if (this.isVmMainList) return this.$t('label.instances')
      if (this.isUsageList) return this.$t('label.usage')
      if (this.isRuntimeCatalogList) return this.$t('label.runtime.catalog')
      if (this.$route.meta?.name === 'oauthsetting') return this.$t('label.oauth.configuration')
      if (this.systemOfferingOrder) return this.$t('label.system.offerings')
      if (this.isProjectMainList) return this.$t('label.projects')
      if (this.$route.path === '/imagestore' && !this.resourcePath) return this.$t('label.secondary.storage')
      if (this.$route.meta?.name === 'secondarystorageselector' && !this.$route.params?.id) return this.$t('label.secondary.storage.selector')
      if (this.$route.meta?.name === 'guestvlans' && !this.$route.params?.id) return this.$t('label.guest.vlan')
      if (this.kmsTable) return this.$t(this.resourcePath === '/volume' ? 'label.volumes' : this.resourcePath === '/kmskey' ? 'label.kms.keys' : this.$route.meta.title)
      if (this.isKubernetesIsoMainList) return this.$t('label.kubernetes.isos')
      if (this.$route.meta?.name === 'vpnuser') return this.$t('label.vpn.users')
      return vpnConnectionListRoute(this.$route) ? this.$t('label.site.to.site.vpn.connections') : undefined
    },
    isKubernetesIsoMainList () { return this.$route.meta?.name === 'kubernetesiso' && !this.$route.params?.id && !this.resourcePath },
    templateReturnQuery () { return templateDetailQuery(this.$route.query, this.$store.getters) },
    isoReturnQuery () { return isoDetailQuery(this.$route.query, this.$store.getters) },
    kubernetesIsoReturnQuery () {
      return kubernetesIsoDetailQuery(this.$route.query, this.$store.getters, this.$store.state?.user?.token)
    },
    visibleColumnKeys () {
      return this.columnKeys.filter(column => backupColumnVisible(column, this.$store.getters, this.$route, this.items))
    },
    displayColumns () {
      const available = this.columns.filter(column => backupColumnVisible(column, this.$store.getters, this.$route, this.items))
      const columns = this.isOrderUpdatable() ? available : available.filter(column => column.dataIndex !== 'order')
      if (this.isVmMainList) return columns.map(column => ({ ...column, width: vmColumnWidths[column.key] || 112 }))
      if (this.kmsTable) return kmsTableColumns(columns)
      if (this.fixedOrderControls) {
        const widths = this.systemOfferingOrder ? {
          name: this.$store.getters.device === 'mobile' ? 188 : 330,
          state: 84,
          systemvmtype: 154,
          cpunumber: 76,
          cpuspeed: 96,
          memory: 88,
          storagetype: 114,
          offerha: 80
        } : {}
        return moldListColumns(columns).map(column => ({
          ...column,
          width: column.key === 'order' ? 132 : column.key === 'filtercolumn' ? 42 : widths[column.key] || column.width,
          ...(['order', 'filtercolumn'].includes(column.key) ? { fixed: 'right' } : {}),
          ...(column.key === 'order' ? { sorter: false } : {})
        }))
      }
      if (!this.isKubernetesIsoMainList) return this.standardTable ? moldListColumns(columns) : columns
      const widths = { name: this.$store.getters.device === 'mobile' ? 280 : 420, state: 112, semanticversion: 144, isostate: 128, mincpunumber: 128, minmemory: 168, arch: 128, zonename: 180, filtercolumn: 36 }
      return columns.map(column => ({
        ...column,
        width: widths[column.key] || 128,
        ellipsis: column.key === 'filtercolumn' ? false : { showTitle: false },
        ...(column.key === 'filtercolumn' ? { customFilterDropdown: false } : {}),
        customHeaderCell: (...args) => ({ ...(column.customHeaderCell?.(...args) || {}), title: typeof column.title === 'string' ? column.title : undefined })
      }))
    },
    kmsTableScroll () {
      return this.kmsTable ? { ...this.tableScroll, x: this.displayColumns.reduce((total, column) => total + column.width, 0) } : null
    },
    systemOfferingTableScroll () {
      if (!this.systemOfferingOrder) return null
      const selectionWidth = this.tableSelection ? MOLD_SELECTION_WIDTH : 0
      return { x: this.displayColumns.reduce((total, column) => total + column.width, selectionWidth) }
    },
    kubernetesIsoTableScroll () {
      return this.isKubernetesIsoMainList ? { x: this.displayColumns.reduce((total, column) => total + column.width, 0) } : null
    },
    isTemplateMainList () { return this.$route.meta?.name === 'template' && !this.resourcePath },
    isIsoMainList () { return this.$route.meta?.name === 'iso' && !this.resourcePath },
    isoTableScroll () {
      if (!this.isIsoMainList) return null
      const columns = this.isOrderUpdatable() ? this.columns : this.columns.filter(c => c.key !== 'order')
      return { x: Math.max(720, columns.filter(c => c.key !== 'name').reduce((sum, c) => sum + (Number(c.width) || 120), 0) + (columns.some(c => c.key === 'name') ? 420 : 0)) }
    },
    templateTableScroll () {
      if (this.$route.meta?.name !== 'template' || this.resourcePath) return null
      const columns = this.isOrderUpdatable() ? this.columns : this.columns.filter(column => column.key !== 'order')
      const auxiliaryWidth = columns.filter(column => column.key !== 'name').reduce((sum, column) => sum + (Number(column.width) || 64), 0)
      return { x: Math.max(720, auxiliaryWidth + 400) }
    },
    isSshKeyPairList () { return this.resourcePath ? this.resourcePath === '/ssh' : /^\/ssh(?:\/|$)/.test(this.$route.path) },
    selectedItems () {
      return this.selectionList
    },
    hasSelected () {
      return this.selectedRowKeys.length > 0
    },
    showContextQuickView () {
      return this.contextQuickViewVisible && (this.contextMenuActions.length > 0 || this.contextQuickViewEntries?.length > 0)
    },
    selectionList () {
      const selected = new Set(this.selectedRowKeys.map(String))
      const rows = this.standardTable ? this.standardRecords : this.items
      return rows.filter(record => selected.has(String(this.listRowKey(record))))
    },
    contextMenuActions () {
      if (!this.actions || this.actions.length === 0) {
        return []
      }
      if (this.selectedRowKeys.length > 1) {
        return this.actions.map(action => {
          if (!(action.api in this.$store.getters.apis)) {
            return null
          }
          if (!action.groupAction && !action.contextOnly) {
            return null
          }
          const canShow = action.contextOnly
            ? ('show' in action ? action.show(this.contextQuickViewRecord, this.$store.getters) : true)
            : (this.standardTable
              ? this.selectionList.length === this.selectedRowKeys.length && listGroupActionAvailable(action, this.selectionList, this.$store.getters)
              : ('groupShow' in action ? action.groupShow(this.selectionList, this.$store.getters) : true))
          if (!canShow) {
            return null
          }
          return { ...action, dataView: true }
        }).filter(Boolean)
      }
      const hasRecord = Object.keys(this.contextQuickViewRecord || {}).length > 0
      return this.actions.map(action => {
        if (!(action.api in this.$store.getters.apis)) {
          return null
        }
        if (!hasRecord && !action.contextOnly) {
          return null
        }
        const canShow = 'show' in action ? action.show(this.contextQuickViewRecord, this.$store.getters) : true
        if (!canShow) {
          return null
        }
        if (!action.dataView && !action.listView && !action.contextOnly) {
          return null
        }
        return { ...action, dataView: action.dataView || action.listView || action.contextOnly || false }
      }).filter(Boolean)
    },
    contextMenuTitle () {
      if (this.contextQuickViewEntries?.length) return this.contextQuickViewRecord?.name || this.contextQuickViewRecord?.displayname || ''
      if (this.selectedRowKeys.length > 1) {
        const first = this.getFirstSelectedItem()
        if (isVmIdentityRoute(this.$route)) return vmDisplayName(first)
        const firstName = first?.displayname || first?.name || first?.displaytext || first?.displaytext || first?.hostname || first?.vmname || first?.annotation || first?.hypervisor || first?.type || first?.username || first?.ipaddress || first?.uuid || first?.id || ''
        return firstName
      }
      return null
    }
  },
  methods: {
    isKbossBackupProvider,
    observationKey (record) { return observationKey(record, this.vmReadFailed) },
    observationTone,
    storageOperationLabel,
    allocationLabel,
    diskOfferingStorageLabel,
    gpuInventoryMode,
    profileVram,
    runtimeCatalogListQuery,
    dnsServerListQuery,
    systemOfferingListQuery,
    systemOfferingValue,
    zoneListQuery,
    hostListQuery,
    clusterListQuery,
    extensionListQuery,
    webhookListDetailQuery,
    primaryStorageListQuery,
    secondaryStorageListQuery,
    clusterStateLabel,
    zoneFeatureState,
    hostStatusColor,
    hostStatusLabel,
    zoneFeatureLabel,
    zoneMetricText,
    dnsZoneListQuery,
    ldapListQuery,
    oauthListQuery,
    ipv4SubnetListQuery,
    guestVlanNetworkLocation,
    guestVlanListQuery,
    isEventTimelineRoute,
    isEventDetailRoute,
    eventRowLocation (record) {
      return eventDetailLocation(record, this.$route, this.$store.getters, this.$store.state?.user?.token, this.$router.options.history.state)
    },
    vpnConnectionListRoute,
    vpnConnectionState,
    vpnConnectionDisplaySupported,
    s2sGatewayDetailLocation,
    vpnConnectionDetailLocation,
    vnfDetailLocation,
    publicIpDetailLocation,
    vmDisplayName,
    isVmIdentityRoute,
    projectDetailLocation,
    roleDetailLocation,
    accountDetailLocation,
    columnPickerContentMounted (vnode) {
      const input = vnode.el?.querySelector('input')
      if (this.columnPickerVisible && input) input.focus()
    },
    columnPickerVisibility (visible, getRefs = () => this.$refs) {
      this.columnPickerVisible = visible
      if (visible) {
        this.$nextTick(() => requestAnimationFrame(() => requestAnimationFrame(() => {
          const input = getRefs().columnPickerContent?.querySelector('input')
          if (this.columnPickerVisible && input) input.focus()
        })))
      }
    },
    closeColumnPicker (getRefs = () => this.$refs) {
      this.columnPickerVisible = false
      this.$nextTick(() => {
        const trigger = getRefs().columnPickerTrigger?.$el
        if (trigger) trigger.focus()
      })
    },
    scrollWideTable (event) {
      if (!this.scrollRegionLabel || event.target !== event.currentTarget || !['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return
      const scroller = event.currentTarget.querySelector(this.kmsTable ? '.ant-table-body, .ant-table-content' : '.ant-table-content')
      if (!scroller) return
      event.preventDefault()
      scroller.scrollLeft = event.key === 'Home' ? 0 : event.key === 'End' ? scroller.scrollWidth - scroller.clientWidth : scroller.scrollLeft + (event.key === 'ArrowRight' ? 120 : -120)
    },
    aclDisplayLabel,
    aclListDetailLocation,
    isAclListRoute,
    kmsListRoute,
    kmsDetailLocation,
    networkTypeLabel,
    policyVolumePath,
    policyInterval,
    policySchedule,
    policyScheduling,
    snapshotListSize,
    snapshotListSizeValue,
    snapshotListInterval,
    volumeVmPath,
    usageCellText (field, text, record) {
      switch (field) {
        case 'startdate':
        case 'enddate':
          return text ? this.$toLocaleDate(text.replace("'T'", ' ')) : ''
        case 'usageType':
          return this.usageTypeMap[record.usagetype] ?? record.usagetype ?? ''
        case 'account':
          return text?.startsWith('PrjAcct-')
            ? (record.projectname || record.project || text) + ' (' + this.$t('label.project') + ')'
            : text ?? ''
        case 'domain':
          return text || (this.$store.getters.userInfo.roletype !== 'User' ? record.domainid || '' : '')
        case 'zone':
          return text || (this.usageCellLocation(field, text, record) ? record.zoneid : '')
        case 'vpcname':
          return text || record.vpcid || ''
        case 'type':
          return this.translateEventType(text) ?? ''
        default:
          return text ?? ''
      }
    },
    usageCellLocation (field, text, record) {
      const canLinkScope = this.$store.getters.userInfo.roletype !== 'User'
      switch (field) {
        case 'account':
          if (!text || text.startsWith('PrjAcct-')) return null
          if (record.accountid) return { path: '/account/' + record.accountid }
          return canLinkScope ? { path: '/account', query: { name: text, domainid: record.domainid, dataView: true } } : null
        case 'domain':
          return canLinkScope && record.domainid ? { path: '/domain/' + record.domainid, query: { tab: 'details' } } : null
        case 'zone': {
          const path = '/zone/' + record.zoneid
          return record.zoneid && this.$router.resolve(path).matched[0]?.redirect !== '/exception/404' ? { path } : null
        }
        case 'virtualmachinename':
          return record.virtualmachineid ? { path: this.getVmRouteUsingType(record) + record.virtualmachineid } : null
        case 'templateid':
          return record.templateid ? { path: '/template/' + record.templateid } : null
        case 'project':
          return this.canLinkProject(record) ? { path: '/project/' + record.projectid } : null
        case 'vpcname':
          return record.vpcid ? { path: '/vpc/' + record.vpcid } : null
        default:
          return null
      }
    },
    kmsValue (field, value) {
      return kmsCellLabel(field, value, this.$t, this.$te, this.$bytesToHumanReadableSize, this.$store.getters.features)
    },
    kmsCellLink (field, row) {
      if (field === 'name' && row.id) {
        if (this.resourcePath) return this.resourceLink ? this.resourceLink(row) : { path: this.resourcePath + '/' + row.id }
        return kmsDetailLocation(this.$route, row, this.$store.getters, this.$store.state?.user?.token)
      }
      if (field === 'vmname') {
        const path = volumeVmPath(row, this.$router)
        return path ? { path } : null
      }
      const targets = {
        hsmprofile: ['hsmprofile', row.hsmprofileid, 'listHSMProfiles'],
        account: ['account', row.accountid, 'listAccounts'],
        domainpath: ['domain', row.domainid, 'listDomains'],
        project: ['project', row.projectid, 'listProjects'],
        zonename: ['zone', row.zoneid, 'listZones']
      }
      const [path, id, api] = targets[field] || []
      return id && api in this.$store.getters.apis ? { path: '/' + path + '/' + id } : null
    },
    cniDetailLink,
    networkDetailLocation,
    sshKeyPairLink,
    vmTextLocation (key, record) {
      if (key === 'project' && this.canLinkProject(record)) return { path: '/project/' + record.projectid }
      if (key === 'backupofferingname') return { path: '/backupoffering/' + record.backupofferingid }
      if (key === 'serviceofferingname') return { path: '/computeoffering/' + record.serviceofferingid }
      return null
    },
    vmZoneLocation (id) {
      if (!id) return null
      const path = ['/zone/', '/zones/'].map(prefix => prefix + id).find(path => {
        const record = this.$router.resolve(path).matched[0]
        return record && record.redirect !== '/exception/404'
      })
      return path ? { path } : null
    },
    vmAccountLocation (text, record) {
      if (text.startsWith('PrjAcct-')) return null
      if (record.accountid) return { path: '/account/' + record.accountid }
      if (this.$store.getters.userInfo.roletype !== 'User') {
        return { path: '/account', query: { name: record.account, domainid: record.domainid, dataView: true } }
      }
      return null
    },
    canLinkProject (record) {
      if (!record.projectid) return false
      const matched = this.$router.resolve('/project/' + record.projectid).matched
      return matched.length > 0 && matched[0].redirect !== '/exception/404'
    },
    handleTableChange (pagination, filters, sorter) {
      if (this.systemOfferingOrder) this.systemOfferingTableSorted = !!sorter?.order
      this.$emit('table-change', pagination, filters, sorter)
    },
    rowEvents (record) {
      if (!this.standardTable && !this.keyboardContextMenu && !['vmsnapshot', 'kubernetes', 'kubernetesiso'].includes(this.$route.name)) return {}
      return {
        tabindex: 0,
        ...(this.standardTable ? {
          'aria-selected': this.selectedRowKeys.includes(this.listRowKey(record)),
          onClick: event => this.selectListRow(event, record),
          onMousedown: event => {
            if (this.multipleSelection && event.shiftKey && isListRowClick(event) && !this.selectionDisabled(record)) event.preventDefault()
          }
        } : {}),
        onKeydown: event => {
          if (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) {
            const rect = event.currentTarget.getBoundingClientRect()
            this.handleGlobalContextMenu({ target: event.currentTarget, clientX: rect.left + 24, clientY: rect.top + 24, preventDefault: () => event.preventDefault(), stopPropagation: () => event.stopPropagation() })
          }
        }
      }
    },
    selectListRow (event, record) {
      if (!isListRowClick(event) || this.selectionDisabled(record)) return
      const { keys, anchor } = listSelectionForClick({
        current: this.selectedRowKeys,
        key: this.listRowKey(record),
        anchor: this.selectionAnchor,
        orderedKeys: event.shiftKey ? visibleListRowKeys(event.currentTarget, this.standardRecords, this.listRowKey, this.selectionDisabled) : [],
        event,
        multiple: this.multipleSelection
      })
      this.selectionAnchor = anchor
      this.setSelection(keys)
    },
    listRowKey (record) { return snapshotCopyList(this.$route) ? (record.copy?.id || listRowKey(record)) : listRowKey(record) },
    translateEventType (type) {
      if (this.$route.meta?.name === 'systemoffering' && ['CREATE', 'CLONE', 'EDIT', 'DELETE'].some(action => type === 'SERVICE.OFFERING.' + action)) {
        return this.$t('label.system.offering.event.' + type.split('.').at(-1).toLowerCase())
      }
      return eventTypeLabel(type, this.$t)
    },
    convertKB (val) {
      if (val < 1024) return `${Number(val).toFixed(2)} KB`
      if (val < 1024 * 1024) return `${(val / 1024).toFixed(2)} MB`
      if (val < 1024 * 1024 * 1024) return `${(val / 1024 / 1024).toFixed(2)} GB`
      if (val < 1024 * 1024 * 1024 * 1024) return `${(val / 1024 / 1024 / 1024).toFixed(2)} TB`
      return val
    },
    getFirstSelectedItem () {
      const list = this.selectionList || []
      if (list.length > 0) {
        return this.selectionList[0]
      }
      if (this.selectedRowKeys.length > 0 && this.items && this.items.length > 0) {
        const key = this.selectedRowKeys[0]
        return this.items.find(item => this.generateRowKeyValue(item) === key || String(this.generateRowKeyValue(item)) === String(key))
      }
      return null
    },
    handleGlobalContextMenu (event) {
      if (!event || !event.target) {
        return
      }
      const rowElement = event.target.closest('tr.ant-table-row')
      if (this.standardTable && rowElement) {
        this.handleListContextMenu(event, rowElement)
        return
      }
      // Allow context menu even when multiple items selected; fall back to first selected item
      const selectionCount = this.selectedRowKeys.length
      const hasSelection = this.$route.name === 'vmsnapshot' ? selectionCount > 1 : selectionCount > 0
      const hasListContextActions = this.actions.some(action => action.contextOnly && action.api in this.$store.getters.apis)
      if (!rowElement && !hasSelection && !hasListContextActions) {
        this.closeContextQuickView()
        return
      }
      if (!this.quickViewEnabled(this.actions) || !this.actions || this.actions.length === 0) {
        return
      }
      let record = null
      if (hasSelection) {
        record = this.getFirstSelectedItem() || {}
      }
      if (!record && rowElement) {
        const rowKey = rowElement.getAttribute('data-row-key')
        record = this.items.find(item => String(this.generateRowKeyValue(item)) === rowKey)
      }
      if (!record && hasListContextActions) record = {}
      if (!record) {
        this.closeContextQuickView()
        return
      }
      event.preventDefault()
      event.stopPropagation()
      this.openContextQuickView(record, { x: event.clientX, y: event.clientY })
    },
    handleListContextMenu (event, rowElement) {
      const rowKey = rowElement?.getAttribute('data-row-key')
      const record = rowKey == null ? null : this.standardRecords.find(item => String(this.listRowKey(item)) === rowKey)
      if (!record || this.selectionDisabled(record)) {
        this.closeContextQuickView()
        return
      }
      const key = this.listRowKey(record)
      this.selectionAnchor = key
      if (!this.selectedRowKeys.includes(key)) this.setSelection([key])
      event.preventDefault()
      event.stopPropagation()
      const selection = this.selectedRowKeys
      const path = this.$route.fullPath
      const position = { x: event.clientX, y: event.clientY }

      // The selection watcher closes the previous menu before the new one is opened.
      this.$nextTick(() => {
        if (this.$route.fullPath !== path || this.selectedRowKeys !== selection || !this.standardRecords.includes(record)) return
        const target = selection.length > 1 ? this.getFirstSelectedItem() || record : record
        this.openContextQuickView(target, position, rowElement)
      })
    },
    openContextQuickView (record, position, row = null) {
      this.contextQuickViewRecord = ['vmsnapshot', 'snapshot'].includes(this.$route.name) ? Object.freeze({ ...record }) : record
      this.contextQuickViewPosition = position
      this.contextQuickViewEntries = row && this.selectedRowKeys.length === 1 && !this.contextMenuActions.length
        ? defaultListContextEntries(row, String(record.displayname || record.name || record.title || record.id || ''), this.$router, this.$copyText)
        : []
      if (!this.contextMenuActions.length && !this.contextQuickViewEntries?.length) {
        this.closeContextQuickView()
        return
      }
      this.contextQuickViewVisible = true
    },
    closeContextQuickView () {
      this.contextQuickViewVisible = false
      this.contextQuickViewRecord = null
      this.contextQuickViewEntries = []
    },
    handleContextEntry (entry) {
      this.closeContextQuickView()
      if (entry.handler) entry.handler()
    },
    handleContextAction (action) {
      this.closeContextQuickView()
      this.$parent.execAction(action, action.groupAction && this.selectedRowKeys.length > 1)
    },
    generateRowKeyValue (record) {
      return record.uid || (record.metadata && record.metadata.rule_uid) || record.id || record.name || record.usageType
    },
    isTungstenPath () {
      return ['/tungstennetworkroutertable', '/tungstenpolicy', '/tungsteninterfaceroutertable',
        '/tungstenpolicyset', '/tungstenroutingpolicy', '/firewallrule', '/tungstenfirewallpolicy'].includes(this.$route.path)
    },
    createPathBasedOnVmType: createPathBasedOnVmType,
    quickViewEnabled (actions = this.actions, columns = null, key = null) {
      if (this.standardTable && columns) return false
      const hasActions = Array.isArray(actions) && actions.length > 0
      const matchesFirstColumn = !columns || !key || (columns[0] && key === columns[0].dataIndex)
      return hasActions &&
        matchesFirstColumn &&
        new RegExp(['/vm', '/desktop', '/kubernetes', '/ssh', '/userdata', '/vmgroup', '/affinitygroup', '/autoscalevmgroup',
          '/volume', '/snapshot', '/vmsnapshot', '/backup', '/event', '/publicip', '/comment', '/asnumbers', '/guestvlans',
          '/guestnetwork', '/vpc', '/vpncustomergateway', '/vnfapp', '/securitygroups', '/quotasummary',
          '/template', '/controllertemplate', '/mastertemplate', '/automationtemplate', '/automationcontroller', '/iso',
          '/project', '/account', 'buckets', 'objectstore', 'hypervisorcapability', 'role',
          '/zone', '/pod', '/cluster', '/host', '/storagepool', '/imagestore', '/systemvm', '/router', '/ilbvm', '/annotation',
          '/computeoffering', '/systemoffering', '/diskoffering', '/backupoffering', '/networkoffering', '/vpcoffering',
          '/tungstenfabric', '/oauthsetting', '/guestos', '/guestoshypervisormapping', '/webhook', 'webhookdeliveries', 'webhookfilters', '/quotatariff', '/sharedfs',
          '/ipv4subnets', '/disasterrecoverycluster', '/managementserver', '/gpucard', '/gpudevices', '/vgpuprofile', '/extension', '/snapshotpolicy', '/backupschedule', '/alertRules', '/alert', '/kmskey', '/hsmprofile', '/dnsserver', '/dnszone', ''].join('|'))
          .test(this.$route.path)
    },
    vpnUserDetailLocation (record) {
      return { path: '/vpnuser/' + record.id, query: vpnUserListQuery(this.$route.query, this.pageSize, this.$store.getters) }
    },
    enableGroupAction () {
      if (this.$route.name === 'snapshotpolicy') return this.actions.some(action => action.groupAction && action.api in this.$store.getters.apis)
      if (snapshotCopyList(this.$route)) return false
      if (this.resourcePath) return this.explicitlyAllowRowSelection
      return ['vm', 'alert', 'alertRules', 'vmgroup', 'ssh', 'userdata', 'cniconfiguration', 'affinitygroup', 'autoscalevmgroup', 'volume', 'snapshot',
        'vmsnapshot', 'backup', 'guestnetwork', 'vpc', 'publicip', 'vpnuser', 'vpncustomergateway', 'vnfapp',
        'project', 'account', 'systemvm', 'router', 'computeoffering', 'systemoffering',
        'diskoffering', 'backupoffering', 'networkoffering', 'vpcoffering', 'ilbvm', 'kubernetes', 'comment', 'buckets',
        'webhook', 'webhookdeliveries', 'sharedfs', 'ipv4subnets', 'asnumbers', 'guestos', 'gpucard', 'gpudevices', 'vgpuprofile',
        'quotatariff'].includes(this.$route.name)
    },
    getDateAtTimeZone (date, timezone) {
      return date ? moment(date).tz(timezone).format('YYYY-MM-DD HH:mm:ss') : null
    },
    getIntervalTypeText (intervaltype) {
      const types = { 0: 'HOURLY', 1: 'DAILY', 2: 'WEEKLY', 3: 'MONTHLY' }
      return types[intervaltype] || intervaltype
    },
    getTimeZone (timeZone) {
      return timeZoneName(timeZone)
    },
    fetchColumns () {
      if (this.isOrderUpdatable()) {
        return this.columns
      }
      return this.columns.filter(x => x.dataIndex !== 'order')
    },
    getRowClassName (record, index) {
      if (index % 2 === 0) {
        return 'light-row'
      }
      return 'dark-row'
    },
    setSelection (selection) {
      if (JSON.stringify(this.selectedRowKeys) !== JSON.stringify(selection)) this.selectedRowKeys = selection
      this.$emit('selection-change', this.selectedRowKeys)
    },
    resetSelection () {
      this.selectionAnchor = null
      this.setSelection([])
    },
    onSelectChange (selection) {
      const keys = this.standardTable && !this.multipleSelection ? selection.slice(-1) : selection
      if (this.standardTable) this.selectionAnchor = changedSelectionAnchor(this.selectedRowKeys, keys, this.selectionAnchor)
      this.setSelection(keys)
    },
    changeProject (project) {
      this.$store.dispatch('SetProject', project)
      this.$store.dispatch('ToggleTheme', project.id === undefined ? 'light' : 'dark')
      this.$message.success(this.$t('message.switch.to') + ' ' + project.name)
      this.$router.push({ name: 'dashboard' })
    },
    saveValue (record) {
      postAPI('updateConfiguration', {
        name: record.name,
        value: this.editableValue
      }).then(json => {
        this.editableValueKey = null
        this.$store.dispatch('RefreshFeatures')
        this.$messageConfigSuccess(`${this.$t('message.setting.updated')} ${record.name}`, record)
        this.$notifyConfigurationValueChange(json?.updateconfigurationresponse?.configuration || null)
      }).catch(error => {
        console.error(error)
        this.$message.error(this.$t('message.error.save.setting'))
      }).finally(() => {
        this.$emit('refresh')
      })
    },
    resetConfig (item) {
      postAPI('resetConfiguration', {
        name: item.name
      }).then(() => {
        this.$messageConfigSuccess(`${this.$t('label.setting')} ${item.name} ${this.$t('label.reset.config.value')}`, item)
      }).catch(error => {
        console.error(error)
        this.$message.error(this.$t('message.error.reset.config'))
        this.$notification.error({
          message: this.$t('label.error'),
          description: this.$t('message.error.reset.config')
        })
      }).finally(() => {
        this.$emit('refresh')
      })
    },
    editValue (record) {
      this.editableValueKey = record.key
      this.editableValue = record.value
    },
    getUpdateApi () {
      let apiCommand = ''
      switch (this.$route.name) {
        case 'template':
          apiCommand = 'updateTemplate'
          break
        case 'iso':
          apiCommand = 'updateIso'
          break
        case 'zone':
          apiCommand = 'updateZone'
          break
        case 'computeoffering':
        case 'systemoffering':
          apiCommand = 'updateServiceOffering'
          break
        case 'diskoffering':
          apiCommand = 'updateDiskOffering'
          break
        case 'networkoffering':
          apiCommand = 'updateNetworkOffering'
          break
        case 'vpcoffering':
          apiCommand = 'updateVPCOffering'
          break
        case 'guestoscategory':
          apiCommand = 'updateOsCategory'
          break
      }
      return apiCommand
    },
    isOrderUpdatable () {
      return this.getUpdateApi() in this.$store.getters.apis
    },
    async moveSystemOffering (record, direction) {
      if (!this.systemOfferingOrderAvailable || this.systemOfferingOrderBusy || !this.isOrderUpdatable()) return
      const context = this.$route.fullPath
      const isCurrent = () => context === this.$route.fullPath && this.systemOfferingOrderAvailable
      this.systemOfferingOrderBusy = true
      let saved = 0
      let planned = 0
      try {
        const { rows, ascending } = await readSystemOfferingOrder(getAPI)
        if (!isCurrent()) return
        const changes = systemOfferingOrderChanges(rows, record.id, direction, ascending)
        planned = changes.length
        for (const change of changes) {
          if (!isCurrent()) return
          const result = await postAPI('updateServiceOffering', change, { preserveOnFailure: true })
          if (result.updateserviceofferingresponse?.serviceoffering?.sortkey !== change.sortkey) throw new Error('order result unknown')
          saved++
        }
      } catch {
        this.$message.error(this.$t('message.system.offering.order.failure', [saved, planned]))
      } finally {
        this.systemOfferingOrderBusy = false
        if (context === this.$route.fullPath) await this.parentFetchData({ irefresh: true })
      }
    },
    handleUpdateOrder (id, index) {
      this.parentToggleLoading()
      const apiCommand = this.getUpdateApi()

      return new Promise((resolve, reject) => {
        postAPI(apiCommand, {
          id,
          sortKey: index
        }).then((response) => {
          resolve(response)
        }).catch((reason) => {
          reject(reason)
        })
      })
    },
    updateOrder (data) {
      const promises = []
      const previousSortKeys = this.pageSize && this.currentPage ? this.pageSize * (this.currentPage - 1) : 0
      data.forEach((item, index) => {
        promises.push(this.handleUpdateOrder(item.id, previousSortKeys + index + 1))
      })
      Promise.all(promises).catch((reason) => {
        console.log(reason)
      }).finally(() => {
        this.parentToggleLoading()
        this.parentFetchData()
      })
    },
    moveItemUp (record) {
      if (this.systemOfferingOrder) return this.moveSystemOffering(record, 'up')
      const data = this.items
      const index = data.findIndex(item => item.id === record.id)
      if (index === 0) return
      data.splice(index - 1, 0, data.splice(index, 1)[0])
      this.updateOrder(data)
    },
    moveItemDown (record) {
      if (this.systemOfferingOrder) return this.moveSystemOffering(record, 'down')
      const data = this.items
      const index = data.findIndex(item => item.id === record.id)
      if (index === data.length - 1) return
      data.splice(index + 1, 0, data.splice(index, 1)[0])
      this.updateOrder(data)
    },
    moveItemTop (record) {
      if (this.systemOfferingOrder) return this.moveSystemOffering(record, 'top')
      const data = this.items
      const index = data.findIndex(item => item.id === record.id)
      if (index === 0) return
      data.unshift(data.splice(index, 1)[0])
      this.updateOrder(data)
    },
    moveItemBottom (record) {
      if (this.systemOfferingOrder) return this.moveSystemOffering(record, 'bottom')
      const data = this.items
      const index = data.findIndex(item => item.id === record.id)
      if (index === data.length - 1) return
      data.push(data.splice(index, 1)[0])
      this.updateOrder(data)
    },
    editTariffValue (record) {
      this.$emit('edit-tariff-action', true, record)
    },
    ipAddress (text, record) {
      if (!record || !record.nic || record.nic.length === 0) {
        return text
      }

      return record.nic.filter(e => e.enabled !== false && e.ipaddress).map(e => e.ipaddress).join(', ')
    },
    ipV6Address (text, record) {
      if (!record || !record.nic || record.nic.length === 0) {
        return ''
      }

      return record.nic.filter(e => e.enabled !== false && e.ip6address).map(e => e.ip6address).join(', ') || text
    },
    generateCommentsPath (record) {
      if (this.entityTypeToPath(record.entitytype) === 'ssh') {
        return '/' + this.entityTypeToPath(record.entitytype) + '/' + record.entityname
      }
      return '/' + this.entityTypeToPath(record.entitytype) + '/' + record.entityid
    },
    generateHumanReadableEntityType (record) {
      switch (record.entitytype) {
        case 'VM' : return 'Virtual Machine'
        case 'HOST' : return 'Host'
        case 'VOLUME' : return 'Volume'
        case 'SNAPSHOT' : return 'Snapshot'
        case 'VM_SNAPSHOT' : return 'VM Snapshot'
        case 'INSTANCE_GROUP' : return 'Instance Group'
        case 'NETWORK' : return 'Network'
        case 'VPC' : return 'VPC'
        case 'PUBLIC_IP_ADDRESS' : return 'Public IP Address'
        case 'VPN_CUSTOMER_GATEWAY' : return 'VPC Customer Gateway'
        case 'TEMPLATE' : return 'Template'
        case 'ISO' : return 'ISO'
        case 'SSH_KEYPAIR' : return 'SSH Key Pair'
        case 'DOMAIN' : return 'Domain'
        case 'SERVICE_OFFERING' : return 'Service Offfering'
        case 'DISK_OFFERING' : return 'Disk Offering'
        case 'NETWORK_OFFERING' : return 'Network Offering'
        case 'POD' : return 'Pod'
        case 'ZONE' : return 'Zone'
        case 'CLUSTER' : return 'Cluster'
        case 'PRIMARY_STORAGE' : return 'Primary Storage'
        case 'SECONDARY_STORAGE' : return 'Secondary Storage'
        case 'VR' : return 'Virtual Router'
        case 'SYSTEM_VM' : return 'System VM'
        case 'KUBERNETES_CLUSTER': return 'Kubernetes Cluster'
        case 'AUTOSCALE_VM_GROUP': return 'AutoScale VM group'
        default: return record.entitytype.toLowerCase().replace('_', '')
      }
    },
    generateHumanReadableSchedule (schedule) {
      return cronstrue.toString(schedule, { locale: this.$i18n.locale === 'ko_KR' ? 'ko' : this.$i18n.locale })
    },
    entityTypeToPath (entitytype) {
      switch (entitytype) {
        case 'VM' : return 'vm'
        case 'HOST' : return 'host'
        case 'VOLUME' : return 'volume'
        case 'SNAPSHOT' : return 'snapshot'
        case 'VM_SNAPSHOT' : return 'vmsnapshot'
        case 'INSTANCE_GROUP' : return 'vmgroup'
        case 'NETWORK' : return 'guestnetwork'
        case 'VPC' : return 'vpc'
        case 'PUBLIC_IP_ADDRESS' : return 'publicip'
        case 'VPN_CUSTOMER_GATEWAY' : return 'vpncustomergateway'
        case 'TEMPLATE' : return 'template'
        case 'ISO' : return 'iso'
        case 'SSH_KEYPAIR' : return 'ssh'
        case 'DOMAIN' : return 'domain'
        case 'SERVICE_OFFERING' : return 'computeoffering'
        case 'DISK_OFFERING' : return 'diskoffering'
        case 'NETWORK_OFFERING' : return 'networkoffering'
        case 'POD' : return 'pod'
        case 'ZONE' : return 'zone'
        case 'CLUSTER' : return 'cluster'
        case 'PRIMARY_STORAGE' : return 'storagepool'
        case 'SECONDARY_STORAGE' : return 'imagestore'
        case 'VR' : return 'router'
        case 'SYSTEM_VM' : return 'systemvm'
        case 'KUBERNETES_CLUSTER': return 'kubernetes'
        case 'AUTOSCALE_VM_GROUP': return 'autoscalevmgroup'
        default: return entitytype.toLowerCase().replace('_', '')
      }
    },
    updateAdminsOnly (e) {
      postAPI('updateAnnotationVisibility', {
        id: e.target.value,
        adminsonly: e.target.checked
      }).finally(() => {
        const data = this.items
        const index = data.findIndex(item => item.id === e.target.value)
        const elem = data[index]
        elem.adminsonly = e.target.checked
      })
    },
    getHostState (host) {
      if (host && host.hypervisor === 'KVM' && host.state === 'Up' && host.details && host.details.secured !== 'true') {
        return 'Unsecure'
      }
      return host.state
    },
    getCloneFastStatus (record) {
      return String(record?.clonefaststatus || record?.details?.['clone.fast.status'] || '').toLowerCase()
    },
    getFastClonePhase,
    getFastClonePhaseColor,
    isFastCloneFlattenActive (record) {
      return !!getFastClonePhase(record) || ['pending', 'running'].includes(this.getCloneFastStatus(record))
    },
    getCloneFastStatusLabel (record) {
      const phaseLabel = getFastClonePhaseLabel(record)
      if (phaseLabel) return this.$t(phaseLabel)
      const status = this.getCloneFastStatus(record)
      if (status === 'running') {
        return this.$t('label.sharedmountpoint.clone.flatten.running')
      }
      if (status === 'pending') {
        return this.$t('label.sharedmountpoint.clone.flatten.pending')
      }
      return ''
    },
    getColumnKey (name) {
      if (typeof name !== 'object' || name === null) {
        return name
      }
      return name.field ?? name.customTitle ?? Object.keys(name)[0]
    },
    getColumnTitle (name) {
      if (this.$route?.meta?.name === 'publicip' && this.getColumnKey(name) === 'allocated') return 'public.ip.allocated'
      if (typeof name !== 'object' || name === null) {
        return name
      }
      return name.customTitle ?? name.field ?? Object.keys(name)[0]
    },
    isBackupStatusColumn () {
      return this.$route.path.split('/')[1] === 'backup'
    },
    handleResizeColumn (w, col) {
      col.width = w
    },
    updateSelectedColumns (name) {
      this.$emit('update-selected-columns', this.getColumnKey(name))
    },
    getVmRouteUsingType (record) {
      switch (record.virtualmachinetype) {
        case 'DomainRouter' : return '/router/'
        case 'ConsoleProxy' :
        case 'SecondaryStorageVm': return '/systemvm/'
        default: return '/vm/'
      }
    },
    getTrimmedText (text, length) {
      if (!text) {
        return ''
      }
      return (text.length <= length) ? text : (text.substring(0, length - 3) + '...')
    },
    getDuration (startdate, enddate) {
      if (!startdate || !enddate) {
        return ''
      }
      var duration = Date.parse(enddate) - Date.parse(startdate)
      return (duration > 0 ? duration / 1000.0 : 0) + ''
    },
    hasValue (value) {
      return value !== undefined && value !== null && value !== ''
    },
    formatAllocatedMemory,
    getRemainingLeaseText (leaseDuration) {
      if (leaseDuration > 0) {
        return leaseDuration + (leaseDuration === 1 ? ' day' : ' days')
      } else if (leaseDuration === 0) {
        return 'expiring today'
      } else {
        return 'over'
      }
    },
    getLeaseColor (leaseDuration) {
      if (leaseDuration >= 7) {
        return '#888'
      } else if (leaseDuration >= 0) {
        return '#ffbf00'
      } else {
        return '#fd7e14'
      }
    },
    formatOperator (op) {
      if (op == null) return ''
      const raw = String(op)
      if (raw.startsWith('label.operator.')) return this.$t(raw)
      const key = ({
        gt: 'label.operator.above',
        gte: 'label.operator.above',
        lt: 'label.operator.below',
        lte: 'label.operator.below',
        between: 'label.operator.within',
        within: 'label.operator.within',
        within_range: 'label.operator.within',
        outside: 'label.operator.outside',
        outside_range: 'label.operator.outside'
      })[raw.toLowerCase()]
      return key ? this.$t(key) : raw
    },
    formatThresholdLabel (op, t1, t2) {
      const o = op == null ? '' : String(op).toLowerCase()
      const v1 = t1 === null || t1 === undefined ? null : String(t1)
      const v2 = t2 === null || t2 === undefined ? null : String(t2)

      const above = this.$t('label.operator.above')
      const below = this.$t('label.operator.below')
      const within = this.$t('label.operator.within')
      const outside = this.$t('label.operator.outside')

      if (o === 'within_range' || o === 'between') {
        return v1 && v2 ? `${v1}-${v2} ${within}` : '—'
      }
      if (o === 'outside_range' || o === 'outside') {
        return v1 && v2 ? `${v1} ${below} 또는 ${v2} ${above}` : outside
      }

      if (!v1) return '—'
      if (o === 'gt' || o === '>') return `${v1} ${above}`
      if (o === 'gte' || o === '>=') return `${v1} ${above}`
      if (o === 'lt' || o === '<') return `${v1} ${below}`
      if (o === 'lte' || o === '<=') return `${v1} ${below}`

      return v2 ? `${v1}-${v2}` : v1
    },

    // 렌더 오류가 나도 페이지 전체가 죽지 않도록 방어
    formatThresholdLabelSafe (record) {
      try {
        return this.formatThresholdLabel(record?.operator, record?.threshold, record?.threshold2)
      } catch (e) {
        console.error('[threshold-render]', e)
        const v = record && record.threshold != null ? String(record.threshold) : '—'
        return v
      }
    }
  }
}
</script>

<style>
.vm-observation-link {
  display: block;
  min-width: 0;
  max-width: 100%;
  color: var(--ui-text-primary);
}
.vm-observation-link:focus-visible { outline: 2px solid var(--ui-focus); outline-offset: -2px; }
.vm-observation-link:hover .ant-badge-status-text { text-decoration: underline; }
.vm-observation-link .ant-badge-status-dot.ant-badge-status-default { background-color: var(--ui-text-secondary); }
.vm-observation-link .ant-badge-status-dot.ant-badge-status-success { background-color: var(--ui-success-text); }
.vm-observation-link .ant-badge-status-dot.ant-badge-status-warning { background-color: var(--ui-warning-text); }
.vm-observation-link .ant-badge-status-dot.ant-badge-status-error { background-color: var(--ui-error-text); }
.vm-display-name { display: inline-block; max-width: min(320px, 60vw); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; vertical-align: middle; }

:deep(.ant-table-thead) {
  background-color: #f9f9f9;
}

:deep(.ant-table-small) > .ant-table-content > .ant-table-body {
  margin: 0;
}

:deep(.ant-table-tbody)>tr>td, :deep(.ant-table-thead)>tr>th {
  overflow-wrap: anywhere;
}

.filter-dropdown .ant-menu-vertical {
  border: none;
}

.filter-dropdown .ant-menu:not(.ant-menu-horizontal) .ant-menu-item-selected {
  background-color: transparent;
}

</style>

<style scoped lang="scss">
.system-offering-name-cell {
  display: flex;
  align-items: center;
  gap: 8px;

  .table-overflow-text { flex: 0 1 auto; }
  .system-offering-default-tag { flex: none; margin: 0; }
  .system-offering-name-actions {
    display: flex;
    flex: none;
    margin-inline-start: auto;
  }
}

.vm-list-table {
  min-width: 0;
  max-width: 100%;

  :deep(.ant-table-tbody > tr.ant-table-row > td) {
    // Match the existing medium table header without increasing its height.
    box-sizing: border-box;
    height: 47px;
    padding-block: 0;
    vertical-align: middle;
  }

  :deep(th.ant-table-cell:not(.ant-table-selection-column)),
  :deep(td.ant-table-cell:not(.ant-table-selection-column)) {
    overflow: hidden;
    white-space: nowrap;
    overflow-wrap: normal;
    text-overflow: ellipsis;
  }

  :deep(.ant-table-column-title) {
    min-width: 0;
    overflow: hidden;
  }

  :deep(.ant-table-column-sorter),
  :deep(.ant-table-filter-trigger),
  :deep(.summary-more),
  :deep(.ant-badge-status-dot) {
    flex-shrink: 0;
  }

  :deep(.ant-badge-status) {
    display: inline-flex;
    align-items: center;
    max-width: 100%;
  }

  :deep(.ant-badge-status-text),
  :deep(.ant-tag) {
    min-width: 0;
    max-width: 100%;
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }

  :deep(.list-state-with-flatten) {
    max-width: 100%;

    > :first-child {
      min-width: 0;
    }
  }

  :deep(.resource-summary) {
    max-width: 100%;
  }

  :deep(.resource-item),
  :deep(.resource-value) {
    min-width: 0;
  }

  :deep(.resource-icon) {
    flex: none;
  }

  :deep(.resource-value) {
    overflow: hidden;
    text-overflow: ellipsis;
  }

  :deep(.guest-network-summary .primary-address) {
    flex: 0 1 auto;
  }

  :deep(tr:focus-visible) {
    outline: 2px solid var(--ui-focus);
    outline-offset: -2px;
  }
}

.vm-list-name {
  display: flex;
  align-items: center;
  gap: 5px;
  min-width: 0;

  .vm-list-name-icon {
    flex: none;
  }

  :deep(.vm-display-name) {
    min-width: 0;
    max-width: 100%;
  }
}

.list-state-with-flatten {
  display: inline-flex;
  align-items: center;
  gap: 5px;

  :deep(.clone-flatten-control) {
    margin-left: 0;
  }
}

  .shift-btns {
    display: flex;
    gap: 4px;

    > :deep(.ant-tooltip-disabled-compatible-wrapper),
    :deep(button.shift-btn) {
      flex: 0 0 24px;
      inline-size: 24px;
      block-size: 24px;
      min-inline-size: 0;
      margin: 0;
      padding: 0;
    }

    :deep(button.shift-btn) {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      font-size: 12px;
    }
  }

  .shift-btn--rotated {
    transform: rotate(90deg);
  }

  .alert-notification-threshold {
    background-color: rgba(255, 231, 175, 0.75);
    color: #e87900;
    padding: 10%;
  }

  .alert-disable-threshold {
    background-color: rgba(255, 190, 190, 0.75);
    color: #f50000;
    padding: 10%;
  }

  .custom-icon:before {
      font-size: 8px;
      position: absolute;
      top: 8px;
      left: 3.5px;
      color: #000;
      font-weight: 700;
      line-height: 1.7;
    }

    .icon-daily:before {
      content: "01";
      left: 5px;
      top: 7px;
      line-height: 1.9;
    }

    .icon-weekly:before {
      content: "1-7";
      left: 3px;
      line-height: 1.7;
    }

    .icon-monthly:before {
      content: "***";
    }

  .snapshot-policy-list-table {
    .custom-icon:before { color: currentColor; }
    :deep(.custom-icon path) { fill: currentColor; }
  }

  .resource-summary {
    display: inline-flex;
    align-items: center;
    gap: 10px;
    line-height: 20px;
    white-space: nowrap;
    color: inherit;

    .resource-item {
      display: inline-flex;
      align-items: center;
      gap: 4px;
    }

    .resource-icon {
      font-size: 13px;
    }

    .resource-item--cpu .resource-icon {
      color: #5b6b84;
    }

    .resource-item--memory .resource-icon {
      color: #68758a;
    }
  }

</style>

<style scoped>
.snapshot-list-table { max-width: 100%; min-width: 0; }
.snapshot-list-table :deep(th) { white-space: nowrap; }
.snapshot-list-table :deep(.ant-table-container) { overflow-x: auto; }
.snapshot-list-table :deep(tr:focus-visible) { outline: 2px solid var(--ui-link, #1890ff); outline-offset: -2px; }
</style>

<style scoped>
.template-name-cell { display: flex; align-items: center; width: 100%; }
.template-name-icon { display: inline-flex; flex: 0 0 24px; align-items: center; justify-content: center; width: 24px; }
.template-name-icon :deep(svg), .template-name-icon :deep(img), .template-name-icon :deep(.ant-avatar) { max-width: 24px; max-height: 24px; }
.template-primary-name { display: flex; flex: 1 1 0; align-items: center; min-width: 0; }
.template-primary-name :deep(.template-name-link) { display: block; flex: 1 1 0; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.template-name-comment { display: inline-flex; flex: 0 0 22px; align-items: center; justify-content: flex-end; width: 22px; }
</style>

<style scoped>
.kubernetes-iso-list-table { min-width:0; max-width:100%; }
.kubernetes-iso-list-table:focus-visible { outline:2px solid var(--ui-focus); outline-offset:2px; }
.kubernetes-iso-list-table :deep(th:last-child) { padding-left:4px; padding-right:4px; }
.kms-table { min-width: 0; max-width: 100%; }
.kms-table:focus-visible { outline: 2px solid var(--ui-focus); outline-offset: 2px; }
.kms-table :deep(.ant-table-cell) { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.kms-table :deep(.ant-table-column-title), .usage-records-list-table :deep(.ant-table-column-title) { min-width: 0; }
.kms-table :deep(a.table-overflow-text) { color: var(--ui-link); }
.kubernetes-iso-list-table :deep(.kubernetes-iso-header-text) { display:block; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.kubernetes-iso-list-table :deep(th), .kubernetes-iso-list-table :deep(td) { white-space:nowrap; }
.kubernetes-iso-list-table :deep(.ant-table-column-title) { min-width:0; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; }
.kubernetes-iso-list-table :deep(.ant-table-cell) { overflow:hidden; }

.vpn-user-name, .vpn-customer-gateway-name { overflow-wrap: anywhere; }
.vpn-customer-gateway-name > * + * { margin-inline-start: 8px; }
</style>
