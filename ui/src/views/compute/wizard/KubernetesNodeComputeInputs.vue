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
  <div class="mold-form-grid cks-node-compute" :data-node-compute-role="role">
    <a-form-item
      v-for="field in fields"
      :key="field.key"
      :label="$t(field.label) + (field.unit ? ' (' + field.unit + ')' : '')"
      :html-for="'cks-compute-' + role + '-' + field.key"
      :required="field.fixed == null"
      :validate-status="showErrors && !field.valid ? 'error' : undefined">
      <a-input
        v-if="field.fixed != null"
        :id="'cks-compute-' + role + '-' + field.key"
        :value="field.fixed"
        readonly />
      <a-input-number
        v-else
        :id="'cks-compute-' + role + '-' + field.key"
        :value="field.value"
        :min="field.min"
        :max="field.max"
        :precision="0"
        :aria-label="$t(field.label)"
        :aria-invalid="showErrors && !field.valid"
        @change="$emit('set-value', field.key, $event)" />
    </a-form-item>
  </div>
</template>

<script>
export default {
  name: 'KubernetesNodeComputeInputs',
  props: {
    role: { type: String, required: true },
    fields: { type: Array, required: true },
    showErrors: { type: Boolean, default: false }
  },
  emits: ['set-value']
}
</script>

<style scoped>
.cks-node-compute {
  grid-column: 1 / -1;
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 10rem), 1fr));
  column-gap: 12px;
  min-width: 0;
}

.cks-node-compute :deep(.ant-form-item) {
  min-width: 0;
}

.cks-node-compute :deep(.ant-input-number) {
  width: 100%;
}

@media (max-width: 600px) {
  .cks-node-compute :deep(.ant-form-item) {
    margin-bottom: 12px;
  }
}
</style>
