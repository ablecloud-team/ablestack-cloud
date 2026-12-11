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
  <a-spin :spinning="fetchLoading">
    <NetworkRulesToolbar class="acl-rules-toolbar" :can-add="can('add')" :loading="fetchLoading" @add="openRule('add')" @refresh="reload">
      <template #actions>
        <a-button v-if="can('import')" @click="openDialog('import')"><template #icon><upload-outlined /></template>{{ $t('label.acl.import') }}</a-button>
        <a-dropdown :trigger="['click']" @visibleChange="prepareAclExport">
          <a-button :disabled="!target || fetchLoading" :loading="exporting">
            <template #icon><download-outlined /></template>{{ $t('label.acl.export') }}
          </a-button>
          <template #overlay>
            <a-menu @click="({ key }) => exportAclList(key)">
              <MoldMenuItem key="all" :disabled="!exportTotals.all" :disabled-reason="$t('message.action.menu.export.empty')">
                {{ $t('label.acl.csv.export.all', { count: exportTotals.all ?? '…' }) }}
              </MoldMenuItem>
              <MoldMenuItem key="search" :disabled="!exportTotals.search" v-if="hasRuleSearch" :disabled-reason="$t('message.action.menu.export.empty')">
                {{ $t('label.acl.csv.export.search', { count: exportTotals.search ?? '…' }) }}
              </MoldMenuItem>
            </a-menu>
          </template>
        </a-dropdown>
      </template>
      <a-select
        v-if="canFilterDisplay"
        class="acl-rule-display-filter"
        :aria-label="$t('label.acl.rule.display.filter')"
        :value="ruleDisplay"
        :disabled="!target || busy || pending?.action === 'move'"
        @change="changeRuleDisplay">
        <template #suffixIcon><filter-outlined /></template>
        <a-select-option value="all">{{ $t('label.all') }}</a-select-option>
        <a-select-option value="true">{{ $t('label.acl.display.visible') }}</a-select-option>
        <a-select-option value="false">{{ $t('label.acl.display.hidden') }}</a-select-option>
      </a-select>
      <a-input-search
        class="network-rules-search"
        :placeholder="$t('label.acl.rule.search.keyword')"
        :aria-label="$t('label.acl.rule.search.keyword')"
        :title="$t('message.acl.rule.search.cidr')"
        v-model:value="searchQuery"
        allow-clear
        :disabled="busy || pending?.action === 'move'"
        @search="fetchData">
        <template v-if="ruleFilterFields.length" #addonBefore>
          <a-popover placement="bottomRight" trigger="click" :visible="ruleFilterOpen" @visibleChange="openRuleFilters">
            <template #content>
              <a-form
                v-if="ruleFilterOpen"
                class="acl-rule-filter-form"
                layout="vertical"
                :model="ruleFilterForm"
                @finish="applyRuleFilters"
                @keydown.esc.stop.prevent="ruleFilterOpen = false">
                <a-form-item v-for="field in ruleFilterFields" :key="field" :label="$t('label.' + field)" :html-for="'acl-rule-search-' + field">
                  <a-auto-complete
                    v-if="field === 'protocol'"
                    id="acl-rule-search-protocol"
                    v-model:value="ruleFilterForm.protocol"
                    allow-clear
                    :placeholder="$t('label.acl.rule.search.protocol')"
                    :options="ruleProtocols"
                    :filter-option="(query, option) => option.value.includes(query.toLowerCase())" />
                  <a-select
                    v-else
                    :id="'acl-rule-search-' + field"
                    v-model:value="ruleFilterForm[field]"
                    allow-clear
                    :placeholder="$t('label.all')">
                    <a-select-option v-for="value in ruleFilterOptions[field]" :key="value" :value="value">{{ $t('label.' + value) }}</a-select-option>
                  </a-select>
                </a-form-item>
                <p class="acl-rule-filter-help">{{ $t('message.acl.rule.search.cidr') }}</p>
                <div class="filter-group-button">
                  <a-button class="filter-group-button-clear" size="small" @click="resetRuleFilters">{{ $t('label.reset') }}</a-button>
                  <a-button class="filter-group-button-search" type="primary" size="small" html-type="submit">{{ $t('label.search') }}</a-button>
                </div>
              </a-form>
            </template>
            <a-button
              class="filter-button"
              :aria-label="$t('label.advanced.search')"
              :aria-expanded="ruleFilterOpen"
              size="small"
              :disabled="busy || pending?.action === 'move'">
              <filter-two-tone v-if="hasRuleSearch" />
              <filter-outlined v-else />
            </a-button>
          </a-popover>
        </template>
      </a-input-search>
    </NetworkRulesToolbar>
    <div v-if="Object.keys(appliedRuleFilters).length" class="acl-rule-filter-conditions">
      <a-tag v-for="(value, key) in appliedRuleFilters" :key="key">
        {{ $t('label.' + key) }} · {{ key === 'protocol' ? value : $t('label.' + value) }}
      </a-tag>
    </div>
    <p v-if="ruleCount !== null" class="acl-rule-count" role="status">
      {{ $t('label.acl.rule.result.count', { count: ruleCount }) }}
    </p>

    <a-alert v-if="notice" class="acl-access-notice" show-icon :type="notice.type" :message="$t(notice.message)">
      <template v-if="notice.detail || notice.retry || notice.recheck" #description>
        <p v-if="notice.detail">{{ notice.detail }}</p>
        <a-button v-if="notice.recheck" size="small" :loading="busy" @click="recheck">{{ $t('label.vmvolume.check') }}</a-button>
        <a-button v-else-if="notice.retry" size="small" @click="reload">{{ $t('label.retry') }}</a-button>
      </template>
    </a-alert>

    <p v-if="moveHint" class="acl-order-hint">{{ $t(moveHint) }}</p>

    <template v-if="acls.length">
      <p class="acl-rule-scroll-hint">{{ $t('message.acl.rule.scroll') }}</p>
      <div class="acl-rule-table-scroll" tabindex="0" role="region" :aria-label="$t('label.acl.rules')">
        <table class="acl-rule-table" :aria-label="$t('label.acl.rules')">
          <thead>
            <tr>
              <th scope="col">{{ $t('label.rule.number') }}</th>
              <th scope="col">{{ $t('label.traffictype') }}</th>
              <th scope="col">{{ $t('label.action') }}</th>
              <th scope="col">{{ $t('label.protocol') }}</th>
              <th scope="col" class="acl-rule-cidr">{{ $t('label.cidrlist') }}</th>
              <th v-if="canFilterDisplay" scope="col">{{ $t('label.acl.rule.display.filter') }}</th>
              <th scope="col">{{ $t('label.description') }}</th>
              <th scope="col" class="acl-rule-actions">{{ $t('label.actions') }}</th>
            </tr>
          </thead>
          <draggable
            v-model="acls"
            tag="tbody"
            :disabled="!canMove"
            @start="dragRead = canMove ? ruleRead : null"
            @change="changeOrder"
            handle=".drag-handle"
            animation="200"
            ghost-class="drag-ghost"
            item-key="id">
            <template #item="{ element, index }">
              <tr :data-acl-rule-id="element.id" tabindex="-1" :aria-label="$t('label.rule.number') + ' ' + element.number">
                <th scope="row">
                  <div class="acl-rule-number">
                    <span v-if="canMove && acls.length > 1" class="drag-handle" aria-hidden="true"><drag-outlined /></span>
                    {{ element.number }}
                  </div>
                </th>
                <td>{{ element.traffictype ? $t('label.' + element.traffictype.toLowerCase()) : '—' }}</td>
                <td><a-tag v-if="element.action">{{ $t('label.' + element.action.toLowerCase()) }}</a-tag><span v-else>—</span></td>
                <td>
                  {{ element.protocol }}
                  <small v-if="element.startport != null" class="acl-rule-protocol">
                    {{ $t('label.port.range') }} {{ element.startport }}–{{ element.endport ?? element.startport }}
                  </small>
                  <small v-if="element.icmptype != null" class="acl-rule-protocol">{{ $t('label.icmptype') }} {{ element.icmptype }}</small>
                  <small v-if="element.icmpcode != null" class="acl-rule-protocol">{{ $t('label.icmpcode') }} {{ element.icmpcode }}</small>
                </td>
                <td class="acl-rule-cidr">
                  <div v-if="element.cidrlist" class="acl-rule-cidr-value">
                    <ul>
                      <li v-for="cidr in cidrValues(element.cidrlist)" :key="cidr"><code>{{ cidr }}</code></li>
                    </ul>
                    <tooltip-button
                      :tooltip="$t('label.acl.copy.cidrs')"
                      icon="copy-outlined"
                      size="small"
                      :copyResource="String(element.cidrlist)"
                      @copy-success="$message.success($t('label.copied.clipboard'))" />
                  </div>
                  <span v-else>—</span>
                </td>
                <td v-if="canFilterDisplay">
                  <a-tag v-if="typeof element.fordisplay === 'boolean'">{{ $t(aclDisplayLabel(element.fordisplay)) }}</a-tag>
                  <span v-else>—</span>
                </td>
                <td class="acl-rule-description">{{ element.reason || '—' }}</td>
                <td class="acl-rule-actions">
                  <div class="acl-rule-row-actions">
                    <a-button v-if="can('edit')" size="small" @click="openRule('edit', element)">{{ $t('label.edit') }}</a-button>
                    <tooltip-button
                      :tooltip="$t('label.copyid')"
                      icon="barcode-outlined"
                      size="small"
                      :copyResource="element.id"
                      @copy-success="$message.success($t('label.copied.clipboard'))" />
                    <template v-if="showMoveActions">
                      <tooltip-button
                        v-for="action in moveActions"
                        :key="action.position"
                        :tooltip="$t(action.label)"
                        :icon="action.icon"
                        :button-class="'acl-move-' + action.position"
                        size="small"
                        :disabled="!canMove || moveIndex(index, action.position) === index"
                        @onClick="moveRule(element.id, moveIndex(index, action.position), action.position)" />
                    </template>
                    <tooltip-button v-if="can('readTags')" :tooltip="$t('label.tags')" icon="tag-outlined" size="small" @onClick="openTags(element)" />
                    <tooltip-button
                      v-if="can('remove')"
                      :tooltip="$t('label.delete')"
                      icon="delete-outlined"
                      size="small"
                      danger
                      @onClick="openDialog('remove', element)" />
                  </div>
                </td>
              </tr>
            </template>
          </draggable>
        </table>
      </div>
    </template>
    <a-empty v-else-if="!fetchLoading && (!notice || notice.type === 'info')" :description="$t(hasRuleSearch ? 'message.acl.rule.search.empty' : 'message.acl.rule.empty')" />

    <MoldDialog
      v-if="dialog && dialog.mode !== 'import'"
      :key="dialog.mode"
      size="md"
      focus-guard
      :title="dialogTitle"
      :closable="!busy"
      :keyboard="!busy"
      @cancel="closeDialog">
      <dl class="acl-dialog-context">
        <dt>{{ $t('label.add.acl.name') }}</dt><dd>{{ target?.row.name }}</dd>
        <template v-if="dialog.item">
          <dt>{{ $t('label.rule.number') }}</dt><dd>{{ dialog.item.number }}</dd>
        </template>
      </dl>
      <a-form
        v-if="['add', 'edit'].includes(dialog.mode)"
        ref="ruleForm"
        :model="form"
        :rules="rules"
        layout="vertical"
        :disabled="busy || blocked || !!pending"
        @finish="submitRule"
        v-ctrl-enter="submitRule">
        <a-form-item :label="$t('label.number')" ref="number" name="number">
          <a-input-number v-focus="true" style="width: 100%" v-model:value="form.number" />
        </a-form-item>
        <a-form-item :label="$t('label.cidrlist')" ref="cidrlist" name="cidrlist">
          <a-input v-model:value="form.cidrlist" />
        </a-form-item>
        <a-form-item :label="$t('label.action')" ref="action" name="action">
          <a-select
            v-model:value="form.action"
            showSearch
            optionFilterProp="label"
            :filterOption="(input, option) => {
              return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
            }" >
            <a-select-option value="allow" :label="$t('label.allow')">{{ $t('label.allow') }}</a-select-option>
            <a-select-option value="deny" :label="$t('label.deny')">{{ $t('label.deny') }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item :label="$t('label.protocol')" ref="protocol" name="protocol">
          <a-select
           v-model:value="form.protocol"
            showSearch
            optionFilterProp="label"
            :filterOption="(input, option) => {
              return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
            }" >
            <a-select-option value="tcp" :label="$t('label.tcp')">{{ capitalise($t('label.tcp')) }}</a-select-option>
            <a-select-option value="udp" :label="$t('label.udp')">{{ capitalise($t('label.udp')) }}</a-select-option>
            <a-select-option value="icmp" :label="$t('label.icmp')">{{ capitalise($t('label.icmp')) }}</a-select-option>
            <a-select-option value="all" :label="$t('label.all')">{{ $t('label.all') }}</a-select-option>
            <a-select-option value="protocolnumber" :label="$t('label.protocol.number')">{{ $t('label.protocol.number') }}</a-select-option>
          </a-select>
        </a-form-item>

        <a-form-item
          v-if="form.protocol === 'protocolnumber'"
          :label="$t('label.protocolnumber')"
          ref="protocolnumber"
          name="protocolnumber">
          <a-select
            v-model:value="form.protocolnumber"
            showSearch
            optionFilterProp="label"
            :filterOption="(input, option) => {
              return option.label.toLowerCase().includes(input.toLowerCase())
            }" >
            <a-select-option v-for="(opt, optIndex) in protocolNumbers" :key="optIndex" :value="opt.index" :label="opt.name">
              {{ opt.index + ' - ' + opt.name }}
            </a-select-option>
          </a-select>
        </a-form-item>

        <div v-if="form.protocol === 'icmp' || (form.protocol === 'protocolnumber' && form.protocolnumber === 1)">
          <a-form-item :label="$t('label.icmptype')" ref="icmptype" name="icmptype">
            <a-select
              v-model:value="form.icmptype"
              @change="val => { updateIcmpCodes(val) }"
              showSearch
              optionFilterProp="label"
              :filterOption="(input, option) => {
              return option.label.toLowerCase().includes(input.toLowerCase())
            }" >
              <a-select-option v-for="(opt) in icmpTypes" :key="opt.index" :value="opt.index" :label="opt.description">
                {{ opt.index + ' - ' + opt.description }}
              </a-select-option>
            </a-select>
          </a-form-item>
          <a-form-item :label="$t('label.icmpcode')" ref="icmpcode" name="icmpcode">
            <a-select
              v-model:value="form.icmpcode"
              showSearch
              optionFilterProp="label"
              :filterOption="(input, option) => {
              return option.label.toLowerCase().includes(input.toLowerCase())
            }" >
              <a-select-option v-for="(opt) in icmpCodes" :key="opt.code" :value="opt.code" :label="opt.description">
                {{ opt.code + ' - ' + opt.description }}
              </a-select-option>
            </a-select>
          </a-form-item>
        </div>

        <div v-if="['tcp', 'udp', 'protocolnumber'].includes(form.protocol) && !(form.protocol === 'protocolnumber' && form.protocolnumber === 1)">
          <a-form-item :label="$t('label.startport')" ref="startport" name="startport">
            <a-input-number style="width: 100%" v-model:value="form.startport" />
          </a-form-item>
          <a-form-item :label="$t('label.endport')" ref="endport" name="endport">
            <a-input-number style="width: 100%" v-model:value="form.endport" />
          </a-form-item>
        </div>

        <a-form-item :label="$t('label.traffictype')" ref="traffictype" name="traffictype">
          <a-select
            v-model:value="form.traffictype"
            showSearch
            optionFilterProp="label"
            :filterOption="(input, option) => {
              return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
            }" >
            <a-select-option value="ingress" :label="$t('label.ingress')">{{ $t('label.ingress') }}</a-select-option>
            <a-select-option value="egress" :label="$t('label.egress')">{{ $t('label.egress') }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item :label="$t('label.description')" ref="reason" name="reason">
          <a-textarea
            v-model:value="form.reason"
            :autoSize="{ minRows: 2 }"
            :placeholder="$t('label.acl.reason.description')" />
        </a-form-item>
        <a-form-item v-if="canSetDisplay" :label="$t('label.acl.rule.display')" name="fordisplay">
          <a-switch v-model:checked="form.fordisplay" :aria-label="$t('label.acl.rule.display')" />
        </a-form-item>
      </a-form>
      <template v-else-if="dialog.mode === 'tags'">
        <a-form
          v-if="can('addTag')"
          layout="vertical"
          :disabled="busy || blocked || !!pending"
          @finish="addTag"
          v-ctrl-enter="addTag">
          <a-form-item :label="$t('label.key')"><a-input v-focus="true" v-model:value="tagForm.key" /></a-form-item>
          <a-form-item :label="$t('label.value')"><a-input v-model:value="tagForm.value" /></a-form-item>
        </a-form>
        <a-spin :spinning="tagsLoading">
          <a-space wrap>
            <a-tag v-for="tag in tags" :key="tag.key" :closable="can('removeTag') && !busy && !blocked && !pending" @close="removeTag($event, tag)">
              {{ tag.key }} = {{ tag.value }}
            </a-tag>
          </a-space>
          <a-empty v-if="!tagsLoading && !tags.length" />
        </a-spin>
      </template>
      <p v-else>{{ $t('message.delete.acl.rule') }}</p>
      <a-alert v-if="dialogError" class="acl-access-notice" show-icon type="error" :message="$t(dialogError.message)" :description="dialogError.detail" />
      <template #footer>
        <a-button :disabled="busy" @click="closeDialog">{{ $t(dialog.mode === 'tags' ? 'label.close' : 'label.cancel') }}</a-button>
        <a-button v-if="blocked" type="primary" @click="reload">{{ $t('label.refresh') }}</a-button>
        <a-button v-else-if="pending" type="primary" :loading="busy" @click="recheck">{{ $t('label.vmvolume.check') }}</a-button>
        <a-button v-else-if="dialog.mode === 'tags' && can('addTag')" type="primary" :loading="busy" :disabled="!tagForm.key.trim() || !tagForm.value.trim()" @click="addTag">{{ $t('label.add') }}</a-button>
        <a-button v-else-if="dialog.mode !== 'tags'" type="primary" :danger="dialog.mode === 'remove'" :loading="busy" @click="submitRule">
          {{ $t(dialog.mode === 'remove' ? 'label.delete' : dialogError ? 'label.retry' : 'label.ok') }}
        </a-button>
      </template>
    </MoldDialog>
    <ImportNetworkACL
      v-if="dialog?.mode === 'import'"
      :resource="target.row"
      :project-args="target.params"
      :can-write="canImport"
      @imported="refreshAfterImport"
      @close-action="closeDialog"
      @refresh-access="reload" />
  </a-spin>
</template>

<script>
import MoldMenuItem from '@/components/view/MoldMenuItem'
import { Empty } from 'ant-design-vue'
import NetworkRulesToolbar from '@/components/view/NetworkRulesToolbar'
import MoldDialog from '@/components/view/MoldDialog'
import { getAPI, postAPI } from '@/api'
import draggable from 'vuedraggable'
import TooltipButton from '@/components/widgets/TooltipButton'
import { networkCollection, networkError } from '@/utils/networkLifecycle'
import { formatAclCsv } from '@/utils/aclCsv'
import { aclCommands, aclDisplayLabel, aclDisplaySupported, aclDisplayValue, aclDenied, aclHasParam, aclOrderConflict, aclOrderHash, aclRequestOptions, aclResponse, discoverAclAccess, resolveAclScope, runAclWrite } from '@/utils/vpcAclAccess'
import ImportNetworkACL from './ImportNetworkACL'

const moveActions = [
  { position: 'top', label: 'label.move.to.top', icon: 'vertical-align-top-outlined' },
  { position: 'up', label: 'label.move.up.row', icon: 'up-outlined' },
  { position: 'down', label: 'label.move.down.row', icon: 'down-outlined' },
  { position: 'bottom', label: 'label.move.to.bottom', icon: 'vertical-align-bottom-outlined' }
]

const messages = {
  add: 'message.success.add.rule',
  edit: 'message.success.edit.acl',
  remove: 'message.success.delete.acl.rule',
  addTag: 'message.success.add.tag',
  removeTag: 'message.success.delete.tag'
}

export default {
  name: 'AclListRulesTab',
  components: { MoldMenuItem, AEmpty: Empty, NetworkRulesToolbar, MoldDialog, draggable, TooltipButton, ImportNetworkACL },
  props: {
    resource: { type: Object, required: true },
    loading: { type: Boolean, default: false }
  },
  data: () => ({
    active: true,
    epoch: 0,
    ruleRead: 0,
    target: null,
    access: null,
    notice: null,
    exportTotals: {},
    exporting: false,
    searchQuery: '',
    appliedSearch: '',
    ruleDisplay: 'all',
    appliedRuleDisplay: 'all',
    ruleFilterOpen: false,
    ruleFilterForm: {},
    ruleFilters: {},
    appliedRuleFilters: {},
    ruleFilterOptions: { traffictype: ['ingress', 'egress'], action: ['allow', 'deny'] },
    ruleProtocols: ['tcp', 'udp', 'icmp', 'all'].map(value => ({ value })),
    ruleCount: null,
    acls: [],
    lastRules: [],
    fetchLoading: false,
    protocolNumbers: [],
    icmpTypes: [],
    icmpCodes: [],
    tags: [],
    tagsLoading: false,
    dialog: null,
    form: {},
    tagForm: {},
    rules: {},
    busy: false,
    blocked: false,
    pending: null,
    dialogError: null,
    dragRead: null,
    orderHash: null,
    moveActions
  }),
  computed: {
    scope () {
      const getters = this.$store.getters
      return JSON.stringify([this.$route.fullPath, getters.token, getters.userInfo?.id, getters.project?.id,
        this.$store.state.user?.discoveryGeneration, this.resource.id, this.resource.vpcid, this.resource.projectid])
    },
    dialogTitle () {
      return this.$t(({ add: 'label.add.rule', edit: 'label.edit.rule', tags: 'label.tags', remove: 'label.delete' })[this.dialog?.mode])
    },
    ruleFilterFields () {
      return ['traffictype', 'protocol', 'action'].filter(field => aclHasParam(this.$store.getters, 'listNetworkACLs', field))
    },
    hasRuleSearch () {
      return !!this.appliedSearch || this.appliedRuleDisplay !== 'all' || Object.keys(this.appliedRuleFilters).length > 0
    },
    canFilterDisplay () {
      return aclDisplaySupported(this.$store.getters, 'listNetworkACLs')
    },
    canSetDisplay () {
      if (this.access?.scope !== this.scope) return false
      if (this.dialog?.mode === 'add') return this.access.flags.addDisplay
      return this.dialog?.mode === 'edit' && this.access.flags.editDisplay && typeof this.dialog.item.fordisplay === 'boolean'
    },
    showMoveActions () {
      return this.access?.scope === this.scope && this.access.flags.move && this.lastRules.length > 1
    },
    canMove () {
      return this.showMoveActions && this.can('move') && !!this.orderHash &&
        !this.searchQuery && !this.hasRuleSearch && this.ruleDisplay === 'all' && !Object.keys(this.ruleFilters).length && !this.dialog && !this.busy && !this.pending
    },
    moveHint () {
      if (!this.can('move') || this.notice || this.busy) return ''
      if (this.searchQuery || this.hasRuleSearch || this.ruleDisplay !== 'all' || Object.keys(this.ruleFilters).length) return 'message.acl.order.clear.filters'
      if (!this.orderHash) return 'message.acl.order.full.required'
      return ''
    },
    canImport () {
      const dialog = this.dialog
      return () => dialog?.mode === 'import' && this.dialog === dialog && dialog.scope === this.scope && this.can('import')
    }
  },
  watch: {
    scope: {
      handler () {
        this.searchQuery = ''
        this.ruleDisplay = 'all'
        this.ruleFilterOpen = false
        this.ruleFilters = {}
        this.reset()
        this.$nextTick(() => { if (this.active && !this.loading) this.reload() })
      },
      flush: 'sync'
    },
    loading (loading) { if (!loading && this.active) this.reload() },
    '$store.getters.apis': { handler () { this.reset(); this.$nextTick(() => { if (this.active && !this.loading) this.reload() }) }, flush: 'sync' }
  },
  mounted () { if (!this.loading) this.reload() },
  activated () { if (!this.active) { this.active = true; this.reload() } },
  deactivated () { this.active = false; this.reset() },
  beforeUnmount () { this.active = false; this.reset() },
  methods: {
    aclDisplayLabel,
    cidrValues (value) { return [...new Set(String(value).split(',').map(cidr => cidr.trim()).filter(Boolean))] },
    reset () {
      this.epoch++
      this.target = null
      this.access = null
      this.acls = []
      this.lastRules = []
      this.appliedSearch = ''
      this.appliedRuleDisplay = 'all'
      this.appliedRuleFilters = {}
      this.ruleCount = null
      this.exportTotals = {}
      this.exporting = false
      this.fetchLoading = false
      this.notice = null
      this.dragRead = null
      this.orderHash = null
      this.protocolNumbers = []
      this.icmpTypes = []
      this.closeDialog(true)
    },
    live (scope, epoch) {
      return this.active && scope === this.scope && epoch === this.epoch
    },
    can (action) {
      return this.active && !this.loading && this.access?.scope === this.scope &&
        this.access.flags[action] && (action === 'readTags' || (!this.blocked && !this.fetchLoading))
    },
    async reload () {
      if (!this.active || this.loading || !this.resource.id || this.busy || this.pending?.action === 'move' ||
        (this.$route.name === 'acllist' && this.$route.params.id !== this.resource.id)) return
      this.reset()
      const scope = this.scope
      const epoch = this.epoch
      const current = () => this.live(scope, epoch)
      const project = this.$store.getters.project?.id
      const resource = { ...this.resource }
      this.fetchLoading = true
      try {
        const target = await resolveAclScope(getAPI, resource, project, aclDisplaySupported(this.$store.getters), current)
        if (!current()) return
        if (!target) {
          this.notice = { type: 'warning', message: 'message.acl.scope.unavailable' }
          return
        }
        this.target = target
        const read = this.fetchData()
        try {
          const flags = await discoverAclAccess(getAPI, target, this.$store.getters.userInfo?.roletype === 'Admin')
          if (await read && current()) {
            this.access = { scope, flags }
            if (!Object.keys(flags).some(key => key !== 'readTags' && flags[key]) && !this.notice) {
              this.notice = { type: 'info', message: 'message.acl.access.readonly' }
            }
          }
        } catch (error) {
          if (current()) this.notice = { type: 'warning', message: 'message.acl.access.failed', retry: true }
        }
        await read
      } catch (error) {
        if (current()) this.notice = { type: 'warning', message: aclDenied(error) ? 'message.acl.scope.unavailable' : 'message.acl.access.failed', retry: !aclDenied(error) }
      } finally {
        if (current()) this.fetchLoading = false
      }
    },
    openRuleFilters (open) {
      if (open) this.ruleFilterForm = { ...this.ruleFilters }
      this.ruleFilterOpen = open
    },
    applyRuleFilters () {
      this.ruleFilters = Object.fromEntries(this.ruleFilterFields.map(field => [field, this.ruleFilterForm[field]?.trim().toLowerCase()]).filter(([, value]) => value))
      this.ruleFilterOpen = false
      return this.fetchData()
    },
    resetRuleFilters () {
      this.ruleFilters = {}
      this.ruleFilterOpen = false
      this.searchQuery = ''
      this.ruleDisplay = 'all'
      return this.fetchData()
    },
    changeRuleDisplay (value) {
      if (!this.canFilterDisplay || (value !== 'all' && !aclDisplayValue(value))) return
      this.ruleDisplay = value
      return this.fetchData()
    },
    ruleDisplayParams (mode) {
      const display = this.canFilterDisplay && aclDisplayValue(mode)
      return display ? { fordisplay: display } : {}
    },
    async fetchData () {
      if (!this.target || !this.active || this.pending?.action === 'move') return
      const scope = this.scope
      const epoch = this.epoch
      const read = ++this.ruleRead
      const current = () => this.live(scope, epoch) && read === this.ruleRead
      const keyword = this.searchQuery?.trim() || ''
      const filters = Object.fromEntries(this.ruleFilterFields.filter(field => this.ruleFilters[field]).map(field => [field, this.ruleFilters[field]]))
      const displayParams = this.ruleDisplayParams(this.ruleDisplay)
      const params = { ...this.target.params, aclid: this.target.row.id, ...displayParams, ...filters }
      const unfiltered = !keyword && params.fordisplay == null && !Object.keys(filters).length
      this.fetchLoading = true
      this.orderHash = null
      try {
        const criteria = { ...params, keyword }
        const json = await getAPI('listNetworkACLs', criteria, aclRequestOptions)
        const body = aclResponse(json, 'listnetworkaclsresponse')
        let rows = body.networkacl || []
        if (!Array.isArray(rows)) throw new Error('Invalid ACL rules')
        const count = Number(body.count ?? (rows.length ? NaN : 0))
        if (rows.length < count && current()) {
          // Keep the first page if the remaining pages cannot be verified.
          try {
            rows = await networkCollection((api, args) => {
              if (!current()) throw new Error('ACL rule scope changed')
              return getAPI(api, args, aclRequestOptions)
            }, 'listNetworkACLs', 'networkacl', criteria)
          } catch { /* The original result can still be viewed. */ }
        }
        if (current()) {
          this.appliedSearch = keyword
          this.appliedRuleDisplay = displayParams.fordisplay || 'all'
          this.appliedRuleFilters = filters
          this.ruleCount = Number.isSafeInteger(count) && count >= rows.length ? count : null
          this.lastRules = rows.slice().sort((a, b) => a.number - b.number)
          this.orderHash = unfiltered ? aclOrderHash(this.lastRules, count, params.aclid) : null
          this.acls = this.lastRules.slice()
          return true
        }
      } catch (error) {
        if (current()) {
          this.access = null
          this.notice = { type: 'warning', message: 'message.acl.access.failed', retry: true }
        }
      } finally {
        if (current()) this.fetchLoading = false
      }
    },
    openDialog (mode, item) {
      const action = mode === 'tags' ? 'readTags' : mode
      if (this.dialog || this.busy || this.pending || !this.can(action) || (item && !this.acls.some(row => row.id === item.id))) return false
      this.dialog = { mode, item, scope: this.scope }
      return true
    },
    closeDialog (force = false) {
      if (this.busy && force !== true) return
      this.dialog = null
      this.form = {}
      this.tagForm = {}
      this.tags = []
      this.tagsLoading = false
      this.pending = null
      this.dialogError = null
      this.blocked = false
      this.busy = false
    },
    async openRule (mode, item) {
      if (!this.openDialog(mode, item)) return
      const protocol = String(item?.protocol || 'tcp').toLowerCase()
      const custom = !['tcp', 'udp', 'icmp', 'all'].includes(protocol)
      const dialog = this.dialog
      this.form = {
        number: item?.number,
        cidrlist: item?.cidrlist,
        action: item?.action?.toLowerCase() || 'allow',
        protocol: custom ? 'protocolnumber' : protocol,
        protocolnumber: custom ? Number(protocol) : undefined,
        startport: item?.startport,
        endport: item?.endport,
        icmptype: item?.icmptype ?? -1,
        icmpcode: item?.icmpcode ?? -1,
        traffictype: item?.traffictype?.toLowerCase() || 'ingress',
        reason: item?.reason,
        fordisplay: item ? item.fordisplay : true
      }
      this.rules = { protocolnumber: [{ required: true, message: this.$t('label.required') }] }
      if (!('listNetworkProtocols' in this.$store.getters.apis)) return
      try {
        const [protocols, icmp] = await Promise.all(['protocolnumber', 'icmptype'].map(option =>
          getAPI('listNetworkProtocols', { ...this.target.params, option }, aclRequestOptions)))
        if (this.dialog !== dialog || dialog.scope !== this.scope) return
        this.protocolNumbers = protocols.listnetworkprotocolsresponse?.networkprotocol || []
        this.icmpTypes = [{ index: -1, description: this.$t('label.all') }, ...(icmp.listnetworkprotocolsresponse?.networkprotocol || [])]
        this.setIcmpCodes(this.form.icmptype)
      } catch { /* TCP, UDP and existing rule values remain available. */ }
    },
    setIcmpCodes (type) {
      const details = this.icmpTypes.find(row => row.index === type)?.details || {}
      this.icmpCodes = [{ code: -1, description: this.$t('label.all') }, ...Object.entries(details).map(([code, description]) => ({ code: Number(code), description }))]
    },
    updateIcmpCodes (type) {
      this.form.icmpcode = -1
      this.setIcmpCodes(type)
    },
    getDataFromForm (values) {
      const data = {
        cidrlist: values.cidrlist || '',
        number: values.number || '',
        protocol: values.protocol || '',
        traffictype: values.traffictype || '',
        action: values.action || '',
        reason: values.reason || ''
      }

      if (values.protocol === 'tcp' || values.protocol === 'udp' || (values.protocol === 'protocolnumber' && values.protocolnumber !== 1)) {
        data.startport = values.startport || ''
        data.endport = values.endport || ''
      }

      if (values.protocol === 'icmp' || (values.protocol === 'protocolnumber' && values.protocolnumber === 1)) {
        data.icmptype = values.icmptype
        data.icmpcode = values.icmpcode
      }

      if (values.protocol === 'protocolnumber') {
        data.protocol = values.protocolnumber
      }

      return data
    },
    async submitRule () {
      const dialog = this.dialog
      if (!dialog || dialog.scope !== this.scope || this.busy || this.pending || !this.can(dialog.mode)) return
      if (dialog.mode === 'remove') return this.write(dialog.mode, { id: dialog.item.id })
      if (!['add', 'edit'].includes(dialog.mode)) return
      this.busy = true
      try {
        await this.$refs.ruleForm.validate()
        if (this.dialog !== dialog || !this.can(dialog.mode)) return
        const data = this.getDataFromForm(this.form)
        const display = this.form.fordisplay
        if (this.canSetDisplay && typeof display === 'boolean' && display !== dialog.item?.fordisplay) {
          data.fordisplay = display
        }
        this.busy = false
        return await this.write(dialog.mode, dialog.mode === 'edit'
          ? { ...data, id: dialog.item.id, partialupgrade: false }
          : { ...data, aclid: this.target.row.id })
      } catch (error) {
        if (this.dialog === dialog && error.errorFields?.length && this.$refs.ruleForm) {
          this.$refs.ruleForm.scrollToField(error.errorFields[0].name)
        }
      } finally {
        if (this.dialog === dialog) this.busy = false
      }
    },
    openTags (item) {
      if (!this.openDialog('tags', item)) return
      this.tagForm = { key: '', value: '' }
      this.fetchTags()
    },
    async fetchTags () {
      const dialog = this.dialog
      if (dialog?.mode !== 'tags' || !this.can('readTags')) return
      this.tagsLoading = true
      try {
        const json = await getAPI('listTags', { ...this.target.params, resourceId: dialog.item.id, resourceType: 'NetworkACL', listAll: true }, aclRequestOptions)
        if (this.dialog === dialog && dialog.scope === this.scope) this.tags = aclResponse(json, 'listtagsresponse').tag || []
      } catch (error) {
        if (this.dialog === dialog) this.recordError(error)
      } finally {
        if (this.dialog === dialog) this.tagsLoading = false
      }
    },
    addTag () {
      if (this.dialog?.mode !== 'tags' || !this.tagForm.key.trim() || !this.tagForm.value.trim()) return
      return this.writeTag('addTag', this.tagForm)
    },
    removeTag (event, tag) {
      event.preventDefault()
      if (this.dialog?.mode !== 'tags' || !this.tags.includes(tag)) return
      return this.writeTag('removeTag', tag)
    },
    writeTag (action, tag) {
      if (this.dialog?.mode !== 'tags') return
      return this.write(action, { 'tags[0].key': tag.key, 'tags[0].value': tag.value, resourceIds: this.dialog.item.id, resourceType: 'NetworkACL' })
    },
    recordError (error) {
      this.blocked = aclDenied(error)
      this.dialogError = {
        message: this.blocked ? 'message.acl.access.changed' : this.pending ? 'message.acl.job.pending' : 'message.acl.write.failed',
        detail: networkError(error).text
      }
      if (this.blocked) this.access = null
    },
    async write (action, params, receipt = null) {
      if (this.busy || !this.can(action) || (this.pending && !receipt) ||
        this.dialog?.mode !== (action.endsWith('Tag') ? 'tags' : action)) return
      const scope = this.scope
      const epoch = this.epoch
      const dialog = this.dialog
      const current = () => this.live(scope, epoch) && this.dialog === dialog && this.can(action)
      const tag = action === 'addTag' || action === 'removeTag'
      this.busy = true
      this.dialogError = null
      try {
        const ok = await runAclWrite({
          get: getAPI,
          post: postAPI,
          command: aclCommands[action],
          params: { ...params, ...this.target.params },
          pending: receipt,
          current,
          accepted: jobId => { this.pending = jobId ? { jobId, action } : null }
        })
        if (!ok || !current()) return
        this.$message.success(this.$t(messages[action]))
        if (tag) {
          this.tagForm = { key: '', value: '' }
          await this.fetchTags()
        } else {
          this.closeDialog(true)
          await this.fetchData()
        }
      } catch (error) {
        if (!current()) return
        this.recordError(error)
      } finally {
        if (this.live(scope, epoch)) this.busy = false
      }
    },
    recheck () {
      if (!this.pending) return
      const { action, jobId, focus } = this.pending
      if (action === 'move') return this.writeMove({}, focus, jobId)
      return this.write(action, {}, jobId)
    },
    changeOrder ({ moved }) {
      const read = this.dragRead
      this.dragRead = null
      this.acls = this.lastRules.slice()
      if (moved && read === this.ruleRead) return this.moveRule(moved.element.id, moved.newIndex)
    },
    moveIndex (index, position) {
      if (position === 'top') return 0
      if (position === 'bottom') return this.lastRules.length - 1
      if (position === 'up') return Math.max(0, index - 1)
      return Math.min(this.lastRules.length - 1, index + 1)
    },
    moveRule (id, index, position) {
      if (!this.canMove || !Number.isInteger(index) || index < 0 || index >= this.lastRules.length) return
      const from = this.lastRules.findIndex(row => row.id === id)
      if (from < 0 || from === index) return
      const neighbors = this.lastRules.filter(row => row.id !== id)
      return this.writeMove({
        id,
        previousaclruleid: neighbors[index - 1]?.id,
        nextaclruleid: neighbors[index]?.id,
        aclconsistencyhash: this.orderHash
      }, position ? { id, position } : null)
    },
    async writeMove (params, focus, receipt) {
      if (this.busy || this.dialog || !this.can('move') || (receipt ? this.pending?.jobId !== receipt : !this.canMove)) return
      const scope = this.scope
      const epoch = this.epoch
      const current = () => this.live(scope, epoch) && this.can('move') && !this.dialog
      this.busy = true
      this.notice = null
      try {
        const ok = await runAclWrite({
          get: getAPI,
          post: postAPI,
          command: aclCommands.move,
          params: { ...params, ...this.target.params },
          pending: receipt,
          current,
          accepted: jobId => { this.pending = jobId ? { jobId, action: 'move', focus } : null }
        })
        if (ok && current() && await this.fetchData() && this.live(scope, epoch)) {
          this.$message.success(this.$t('message.success.move.acl.order'))
        }
      } catch (error) {
        if (!current()) return
        if (aclDenied(error)) {
          this.pending = null
          this.access = null
          this.orderHash = null
          this.notice = { type: 'warning', message: 'message.acl.access.changed', retry: true }
        } else if (this.pending?.action === 'move') {
          this.notice = { type: 'warning', message: 'message.acl.job.pending', recheck: true }
        } else if (await this.fetchData() && this.live(scope, epoch)) {
          this.notice = aclOrderConflict(error)
            ? { type: 'warning', message: 'message.acl.order.conflict' }
            : { type: 'warning', message: 'message.acl.order.failed', detail: networkError(error).text, retry: true }
        }
      } finally {
        if (this.live(scope, epoch)) {
          this.busy = false
          if (focus && !this.pending) {
            await this.$nextTick()
            if (this.live(scope, epoch)) this.focusMovedRule(focus)
          }
        }
      }
    },
    focusMovedRule ({ id, position }) {
      const row = Array.from(this.$el.querySelectorAll('[data-acl-rule-id]')).find(item => item.dataset.aclRuleId === id)
      if (!row) return
      const sameAction = row.querySelector('button.acl-move-' + position + ':enabled')
      const otherAction = row.querySelector('button[class*="acl-move-"]:enabled')
      const focusTarget = sameAction || otherAction || row
      focusTarget.focus()
    },
    async prepareAclExport (open) {
      if (!open || !this.target || !this.active || this.fetchLoading || this.exporting) return
      const scope = this.scope
      const epoch = this.epoch
      const read = this.ruleRead
      const current = () => this.live(scope, epoch) && read === this.ruleRead
      const params = { ...this.target.params, aclid: this.target.row.id, page: 1, pagesize: 1 }
      const keyword = this.appliedSearch
      this.exportTotals = {}
      const count = async filters => {
        const json = await getAPI('listNetworkACLs', { ...params, ...filters }, aclRequestOptions)
        const body = aclResponse(json, 'listnetworkaclsresponse')
        const total = Number(body.count ?? 0)
        if (!Number.isSafeInteger(total) || total < 0) throw new Error('Invalid ACL export count')
        return total
      }
      try {
        const [all, search] = await Promise.all([count(), this.hasRuleSearch
          ? count({ ...this.appliedRuleFilters, ...(keyword ? { keyword } : {}), ...this.ruleDisplayParams(this.appliedRuleDisplay) })
          : 0])
        if (current()) this.exportTotals = { all, search }
      } catch {
        if (current()) this.$message.error(this.$t('message.acl.csv.export.failed'))
      }
    },
    async exportAclList (range) {
      if (!this.target || !this.active || this.fetchLoading || this.exporting ||
          !['all', 'search'].includes(range) || !this.exportTotals[range]) return
      const scope = this.scope
      const epoch = this.epoch
      const read = this.ruleRead
      const { id, name } = this.target.row
      const current = () => this.live(scope, epoch) && read === this.ruleRead
      const params = { ...this.target.params, aclid: id }
      if (range === 'search') {
        if (this.appliedSearch) params.keyword = this.appliedSearch
        Object.assign(params, this.appliedRuleFilters, this.ruleDisplayParams(this.appliedRuleDisplay))
      }
      const count = this.exportTotals[range]
      this.exporting = true
      try {
        const rows = await networkCollection((api, args) => {
          if (!current()) throw new Error('ACL export scope changed')
          return getAPI(api, args, aclRequestOptions)
        }, 'listNetworkACLs', 'networkacl', params)
        if (!current()) return
        if (rows.length !== count || rows.some(row => row.aclid !== id)) throw new Error('ACL export data changed')
        const csv = formatAclCsv(rows.sort((a, b) => a.number - b.number))
        const url = URL.createObjectURL(new Blob([csv], { type: 'text/csv;charset=utf-8' }))
        try {
          const download = document.createElement('a')
          download.href = url
          download.download = 'AclRules-' + name + '-' + id + '-' + range + '.csv'
          download.click()
        } finally {
          setTimeout(() => URL.revokeObjectURL(url), 1000)
        }
        this.$message.success(this.$t('message.acl.csv.export.success', { count: rows.length }))
      } catch {
        if (current()) this.$message.error(this.$t('message.acl.csv.export.failed'))
      } finally {
        if (this.live(scope, epoch)) this.exporting = false
      }
    },

    refreshAfterImport () {
      if (!this.canImport()) return
      this.closeDialog(true)
      this.fetchData()
    },
    capitalise (value) { return value.toUpperCase() }
  }
}
</script>

<style lang="scss" scoped>
.acl-rule-display-filter { min-width: 9rem; }
.acl-rule-count { margin: 8px 0; }
.acl-rule-filter-form { width: min(18rem, calc(100vw - 64px)); }
.acl-rule-filter-form .filter-group-button { display: flex; justify-content: space-between; gap: 8px; }
.acl-rule-filter-help { color: var(--ui-text-secondary); }
.acl-rule-filter-conditions { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 8px; }

.acl-access-notice { margin: 12px 0; }
.acl-order-hint { margin: 12px 0 0; color: var(--ui-text-secondary); }
.acl-rule-table-scroll {
  overflow: auto;
  max-width: 100%;
  border: 1px solid var(--ui-border);
  border-radius: 6px;
}
.acl-rule-table {
  width: 100%;
  min-width: 52rem;
  border-collapse: collapse;
  background: var(--ui-bg-surface);
  color: var(--ui-text-primary);

  th, td { padding: 8px; vertical-align: top; border-bottom: 1px solid var(--ui-border); text-align: start; }
  thead th { background: var(--ui-bg-elevated); color: var(--ui-text-secondary); white-space: nowrap; }
  tbody tr:last-child > * { border-bottom: 0; }
  tbody tr:hover > *, tbody tr:focus-within > * { background: var(--ui-bg-hover); }
  tbody tr:focus { outline: 2px solid var(--ui-focus); outline-offset: -2px; }
  :deep(.ant-tag) { margin-inline-end: 0; }
}
.acl-rule-number { display: flex; align-items: center; gap: 4px; }
.acl-rule-protocol { display: block; white-space: nowrap; color: var(--ui-text-secondary); }
.acl-rule-cidr-value { display: flex; align-items: flex-start; gap: 8px; }
.acl-rule-cidr-value ul { margin: 0; padding: 0; list-style: none; }
.acl-rule-cidr-value code { color: inherit; white-space: nowrap; }
.acl-rule-description { min-width: 8rem; white-space: pre-wrap; overflow-wrap: anywhere; }
.acl-rule-actions { min-width: 11rem; }
.acl-rule-row-actions { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
.acl-rule-scroll-hint { margin: 8px 0; color: var(--ui-text-secondary); }
.acl-rule-table-scroll:focus-visible,
.acl-rule-table-scroll :deep(.ant-btn:focus-visible),
.acl-rules-toolbar :deep(.ant-btn:focus-visible) { outline: 2px solid var(--ui-focus); outline-offset: 2px; }
.acl-rules-toolbar :deep(.network-rules-search) { min-width: 0; }
.acl-rules-toolbar :deep(.ant-btn-primary:not(:disabled)) {
  color: var(--ui-action-primary-text);
  background: var(--ui-action-primary-bg);
  border-color: var(--ui-action-primary-bg);
}
.acl-rules-toolbar :deep(.ant-btn-primary:not(:disabled):hover) {
  background: var(--ui-action-primary-hover);
  border-color: var(--ui-action-primary-hover);
}
.drag-handle { cursor: grab; padding: 4px; }
.drag-ghost { opacity: 0.6; background: var(--ui-bg-elevated); }
.acl-dialog-context {
  display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 4px 16px;
  padding: 12px; background: var(--ui-bg-elevated); border: 1px solid var(--ui-border);
  border-radius: 8px; color: var(--ui-text-primary);
  dd { margin: 0; overflow-wrap: anywhere; font-weight: 600; }
}
@media (max-width: 767px) {
  .acl-rule-table { min-width: 48rem; }
}
</style>
