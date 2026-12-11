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
  <div class="kubernetes-create-review">
    <section v-for="[title, rows] in sections" :key="title">
      <h3 v-if="title" class="network-form-group-label">{{ $t(title) }}</h3>
      <a-descriptions :column="1" bordered size="small">
        <a-descriptions-item v-for="item in rows" :key="item.label" :label="$t(item.label)">{{ item.value === 0 ? 0 : item.value || '—' }}</a-descriptions-item>
      </a-descriptions>
    </section>
  </div>
</template>

<script>
export default {
  name: 'KubernetesCreateReview',
  props: { name: String, items: { type: Array, default: () => [] } },
  computed: {
    sections () {
      const sections = new Map()
      if (this.name) {
        sections.set('label.kubernetes.ui.step.basic', [{ label: 'label.name', value: this.name }])
      }
      for (const item of this.items) {
        const group = item.group || ''
        if (!sections.has(group)) sections.set(group, [])
        sections.get(group).push(item)
      }
      return [...sections]
    }
  }
}
</script>
