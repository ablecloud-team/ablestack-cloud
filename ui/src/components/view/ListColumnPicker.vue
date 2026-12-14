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
  <a-popover
    :visible="visible"
    trigger="click"
    placement="bottomRight"
    @update:visible="$emit('visibility', $event, getRefs)">
    <template #content>
      <div
        ref="columnPickerContent"
        class="column-picker"
        role="group"
        :aria-label="$t('label.select.columns')"
        @vue:mounted="$emit('content-mounted', $event)"
        @keydown.esc.stop.prevent="$emit('close', getRefs)">
        <a-checkbox
          v-for="column in columns"
          :key="column.key"
          :checked="selectedColumns.includes(column.key)"
          @change="$emit('toggle', column.key)">
          {{ column.label }}
        </a-checkbox>
      </div>
    </template>
    <a-button
      ref="columnPickerTrigger"
      type="text"
      size="small"
      class="column-picker-trigger"
      :aria-expanded="visible"
      :aria-label="$t('label.select.columns')"
      @keydown.esc.stop.prevent="$emit('close', getRefs)">
      <filter-outlined />
    </a-button>
  </a-popover>
</template>

<script>
export default {
  name: 'ListColumnPicker',
  props: {
    visible: Boolean,
    columns: { type: Array, required: true },
    selectedColumns: { type: Array, required: true }
  },
  emits: ['visibility', 'content-mounted', 'close', 'toggle'],
  methods: {
    getRefs () { return this.$refs }
  }
}
</script>

<style scoped>
.column-picker { display:grid; gap:8px; min-width:180px; max-width:calc(100vw - 48px); }
.column-picker :deep(.ant-checkbox-wrapper) { margin-left:0; }
.column-picker-trigger { width:24px; min-width:24px; padding:0; color:var(--ui-text-secondary); }
</style>
