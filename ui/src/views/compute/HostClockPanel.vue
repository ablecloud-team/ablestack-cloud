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
  <section v-if="status" class="host-clock-panel" aria-live="polite">
    <div class="line">
      <strong>{{ ko ? '호스트 시간 동기화' : 'Host clock synchronization' }}</strong>
      <a-tag :color="healthy ? 'green' : 'orange'">{{ label(current) }}</a-tag>
      <span>{{ status.source }} · {{ ko ? '편차' : 'Offset' }} {{ ms(status.offset_ms) }} · RTT {{ ms(status.rtt_ms) }}</span>
    </div>
    <div class="line">
      <span>{{ ko ? '측정' : 'Sample' }} {{ stamp(status.at) }}</span>
      <span>{{ ko ? '마지막 정상' : 'Last healthy' }} {{ stamp(status.last_good) }}</span>
    </div>
    <details v-if="status.events?.length">
      <summary>{{ ko ? '상태 변경 이력' : 'Status history' }}</summary>
      <div v-for="(entry, index) in status.events" :key="index">{{ stamp(entry[0]) }} · {{ label(entry[1]) }}</div>
    </details>
  </section>
</template>
<script>
import { getAPI } from '@/api'
export default {
  name: 'HostClockPanel',
  props: { resource: { type: Object, required: true } },
  data () { return { status: null, timer: null, revision: 0, now: Date.now() } },
  computed: {
    ko () { return String(this.$i18n.locale).startsWith('ko') },
    current () { return Math.abs(this.now / 1000 - this.status.at) > 75 ? 'stale' : this.status.result },
    healthy () { return ['corrected', 'in-sync'].includes(this.current) }
  },
  watch: {
    'resource.id': {
      immediate: true,
      handler (id) {
        clearTimeout(this.timer)
        this.status = null
        this.read(id, ++this.revision)
      }
    }
  },
  beforeUnmount () { this.revision++; clearTimeout(this.timer) },
  methods: {
    async read (id, revision) {
      if (!id) return
      try {
        const r = await getAPI('listVirtualMachines', { id, details: 'all' }, { optionalDiscovery: true })
        if (revision !== this.revision) return
        const vm = r.listvirtualmachinesresponse?.virtualmachine?.[0]
        const s = JSON.parse(vm?.details?.['hostclock.status'] || 'null')
        this.status = s?.uuid === id && Array.isArray(s.events) && Number.isFinite(s.at) ? s : null
      } catch { /* Let old measurements expire on API failure. */ }
      if (revision !== this.revision) return
      this.now = Date.now()
      this.timer = setTimeout(() => this.read(id, revision), 15000)
    },
    ms (v) { return Number.isFinite(v) ? v.toFixed(3) + ' ms' : '—' },
    stamp (v) { return v ? new Date(v * 1000).toLocaleString() : '—' },
    label (v) {
      if (!this.ko) return v
      return ({ 'in-sync': '정상', corrected: '보정 완료', stale: '측정 지연', unavailable: '게스트 연결 대기', 'unsafe-step': '허용 편차 초과', 'host-unsynchronized': '호스트 시각 비정상', 'not-running-or-busy': '실행 상태 대기', 'high-rtt': '응답 지연', 'clock-conflict': '다른 시각 원본 사용 중', 'set-failed-check-rtc': '시계 설정 부분 실패', 'verify-failed': '재측정 실패', unsupported: '미지원', pending: '측정 대기', observe: '관찰', disabled: '중지', Migrating: '이동 중', Stopped: '정지', Starting: '시작 중', Paused: '일시정지' })[v] || v
    }
  }
}
</script>
<style scoped>
.host-clock-panel { border: 1px solid var(--ant-color-border, #9aa8b655); border-radius: 6px; padding: 12px 16px; margin: 0 0 12px; }
.line { display: flex; gap: 12px; flex-wrap: wrap; align-items: center; margin-bottom: 5px; }
summary { cursor: pointer; }
</style>
