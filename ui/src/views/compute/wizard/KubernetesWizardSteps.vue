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
  <div ref="viewport" class="kubernetes-wizard-step-viewport" v-scroll-activity="{ label: $t('label.vm.wizard.steps') }" @wheel="scrollSteps">
    <a-steps class="kubernetes-wizard-steps" size="small" :current="current">
      <a-step v-for="stage in stages" :key="stage" :title="$t('label.kubernetes.ui.step.' + stage)" />
    </a-steps>
  </div>
</template>

<script>
import scrollActivity from '@/utils/scrollActivity'

export default {
  name: 'KubernetesWizardSteps',
  directives: { scrollActivity },
  props: {
    current: { type: Number, required: true },
    stages: { type: Array, required: true }
  },
  watch: {
    current: { flush: 'post', handler: 'revealStep' }
  },
  methods: {
    revealStep () {
      const viewport = this.$refs.viewport
      const step = viewport?.querySelector('.ant-steps-item-process')
      if (!step) return
      const frame = viewport.getBoundingClientRect()
      const item = step.getBoundingClientRect()
      if (viewport.scrollWidth > viewport.clientWidth) {
        if (item.left < frame.left) viewport.scrollLeft += item.left - frame.left
        if (item.right > frame.left + viewport.clientWidth) viewport.scrollLeft += item.right - frame.left - viewport.clientWidth
      }
      if (viewport.scrollHeight > viewport.clientHeight) {
        if (item.top < frame.top) viewport.scrollTop += item.top - frame.top
        if (item.bottom > frame.top + viewport.clientHeight) viewport.scrollTop += item.bottom - frame.top - viewport.clientHeight
      }
    },
    scrollSteps (event) {
      const viewport = this.$refs.viewport
      if (event.ctrlKey || event.shiftKey || !event.deltaY || event.deltaX || viewport.scrollWidth <= viewport.clientWidth) return
      const unit = event.deltaMode === 1 ? 16 : (event.deltaMode === 2 ? viewport.clientWidth : 1)
      viewport.scrollLeft += event.deltaY * unit
      event.preventDefault()
    }
  }
}
</script>
