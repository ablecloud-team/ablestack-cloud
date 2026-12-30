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
  <section v-if="capability || job" aria-live="polite" class="expansion">
    <strong v-if="job">{{ $t('message.volume.resize.tracking', { job }) }}</strong>
    <template v-if="capability">
      <div>{{ capability.backend }} · {{ capability.allocationformat.toUpperCase() }} · {{ capability.allocationpolicy }}</div>
      <div v-if="delta !== null && delta >= 0">
        {{ capability.currentbytes / 1073741824 }} → {{ capability.currentbytes / 1073741824 + delta }} GiB (+{{ delta }} GiB)
      </div>
      <template v-if="delta > 0">
        <div>{{ $t(['full', 'falloc'].includes(capability.allocationpolicy) ? 'message.volume.resize.reserve' : 'message.volume.resize.sparse', { size: delta }) }}</div>
        <div>{{ $t('message.volume.resize.guest') }}</div>
      </template>
      <div v-if="offering">
        <div v-for="key in rates" :key="key">
          {{ $t('label.' + key.toLowerCase()) }} {{ volume[key] ?? volume[key.toLowerCase()] ?? '—' }} → {{ offering[key] ?? offering[key.toLowerCase()] ?? '—' }}
        </div>
      </div>
      <strong v-if="capability.recovery">{{ $t('message.volume.resize.recovery') }} · {{ capability.recovery }}</strong>
      <div v-if="capability.qos === 'RESTART_REQUIRED'">{{ $t('message.volume.resize.restart') }}</div>
      <div v-if="rescan">{{ $t('message.volume.resize.guest') }}</div>
    </template>
  </section>
</template>
<script>
export default {
  name: 'VolumeExpansionInfo',
  props: { volume: Object, capability: Object, delta: Number, job: String, offering: Object },
  computed: {
    rates () { return ['diskIopsReadRate', 'diskIopsWriteRate', 'diskBytesReadRate', 'diskBytesWriteRate'] },
    rescan () {
      try { return JSON.parse(this.capability?.lastresize || '{}').guestrescan === true } catch { return false }
    }
  }
}
</script>
<style scoped>
.expansion { margin: 12px 0; padding: 10px 14px; line-height: 1.65; border-inline-start: 3px solid var(--ant-primary-color, #4088d4); background: rgba(64, 136, 212, 0.08); overflow-wrap: anywhere; }
</style>
