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
  <a-menu-item
    :key="itemKey"
    :disabled="disabled"
    :class="{ 'mold-menu-item--disabled': disabled }"
    :aria-label="disabled && label ? label + '. ' + tooltip : undefined">
    <a-tooltip v-if="disabled" placement="right" :trigger="['hover', 'focus']" :title="tooltip">
      <span
        class="mold-menu-item__tooltip-trigger"
        tabindex="0"
        :aria-description="tooltip"
        @keydown.enter.stop.prevent
        @keydown.space.stop.prevent>
        <slot />
      </span>
    </a-tooltip>
    <slot v-else />
  </a-menu-item>
</template>

<script>
import { getCurrentInstance } from 'vue'

export default {
  name: 'MoldMenuItem',
  props: {
    disabled: { type: Boolean, default: false },
    disabledReason: { type: String, default: '' },
    label: { type: String, default: '' }
  },
  setup () {
    return { itemKey: getCurrentInstance().vnode.key }
  },
  computed: {
    tooltip () {
      return this.disabledReason?.trim() || this.$t('message.action.menu.unavailable')
    }
  }
}
</script>

<style lang="less">
.mold-menu-item--disabled {
  padding: 0 !important;

  > .ant-menu-title-content,
  > .ant-dropdown-menu-title-content {
    display: block;
    width: 100%;
  }
}

.mold-menu-item__tooltip-trigger {
  display: block;
  width: 100%;
  padding: 5px 12px;
  pointer-events: auto;

  &:focus-visible {
    outline: 2px solid var(--ui-focus);
    outline-offset: -2px;
  }
}
</style>
