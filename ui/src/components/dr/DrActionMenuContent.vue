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
  <resource-context-menu
    v-if="position && entries.length"
    :entries="entries"
    :groups="groups"
    :position="position"
    :titleOverride="resolvedTitle"
    @close="$emit('close')"
    @execute-entry="execute" />
  <resource-action-menu
    v-else-if="!position"
    :entries="entries"
    :groups="groups"
    @execute="execute" />
</template>

<script>
import ResourceActionMenu from '@/components/view/ResourceActionMenu'
import ResourceContextMenu from '@/components/view/ResourceContextMenu'
import { isDangerAction } from '@/utils/actionMenu'
import { drActionReasonMessageKey, resolveDrActionAvailability } from '@/utils/dr/actionAvailability'

const GROUPS = [
  { key: 'MULTI', label: 'label.dr.action.group.multiple' },
  { key: 'CURRENT', label: 'label.dr.action.group.current' },
  { key: 'PLAN', label: 'label.dr.action.group.plan' },
  { key: 'REPLICATION', label: 'label.dr.action.group.replication' },
  { key: 'TEST', label: 'label.dr.action.group.test' },
  { key: 'TRANSITION', label: 'label.dr.action.group.transition' },
  { key: 'ADVANCED', label: 'label.dr.action.group.advanced' },
  { key: 'PROTECTION_END', label: 'label.dr.action.group.protection.end' },
  { key: 'GENERAL', label: 'label.actions' }
]

export default {
  name: 'DrActionMenuContent',
  components: { ResourceActionMenu, ResourceContextMenu },
  props: {
    actions: {
      type: Array,
      default: () => []
    },
    resource: {
      type: Object,
      default: () => ({})
    },
    title: {
      type: String,
      default: ''
    },
    position: { type: Object, default: null }
  },
  emits: ['exec-action', 'close'],
  computed: {
    groups () { return GROUPS },
    resolvedTitle () {
      return this.title || this.resource?.name || this.resource?.displayname || ''
    },
    entries () {
      return this.actions.flatMap(action => {
        const state = resolveDrActionAvailability(action, this.resource, action.currentRun || {})
        if (!state.applicable) return []
        const apiMissing = action.api && !(action.api in this.$store.getters.apis)
        const disabled = !state.enabled || Boolean(apiMissing)
        const reason = apiMissing ? 'DR_ACTION_API_UNAVAILABLE' : state.reasonCode
        return [{
          key: action.key || action.api || action.contextAction,
          label: action.label,
          icon: action.icon,
          group: action.group || 'GENERAL',
          danger: isDangerAction(action),
          disabled,
          tooltip: disabled ? this.disabledReason(reason, apiMissing ? {} : state.reasonArgs) : '',
          action
        }]
      })
    }
  },
  methods: {
    disabledReason (reason, args) {
      const key = drActionReasonMessageKey(reason)
      return this.$te && this.$te(key)
        ? this.$t(key, args || {})
        : this.$t('message.dr.action.not.eligible')
    },
    execute (entry) {
      if (entry.disabled) return
      if (this.position) this.$emit('close')
      this.$emit('exec-action', { ...entry.action, resource: this.resource })
    }
  }
}
</script>
