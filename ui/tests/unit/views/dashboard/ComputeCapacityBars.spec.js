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

import { shallowMount } from '@vue/test-utils'
import CapacityDashboard from '@/views/dashboard/CapacityDashboard.vue'

jest.mock('@/api', () => ({ getAPI: jest.fn() }))

const Dashboard = {
  extends: CapacityDashboard,
  methods: {
    fetchData () {},
    fetchAdmissionMode () {}
  }
}
const Chart = { template: '<section><slot name="title" /><slot /></section>' }
const Slot = { template: '<div><slot /></div>' }
const Progress = {
  props: ['percent', 'format', 'showInfo'],
  template: '<output :data-percent="percent"><template v-if="showInfo !== false">{{ format(percent) }}</template></output>'
}

test('switches the original resource rows between used and allocated capacity', async () => {
  const gib = 1024 ** 3
  const wrapper = shallowMount(Dashboard, {
    global: {
      mocks: {
        $t: key => key,
        $config: { theme: {} },
        $route: { name: 'dashboard' },
        $store: { state: {}, getters: {} }
      },
      components: { ARow: Slot, ACol: Slot, AProgress: Progress },
      stubs: { ChartCard: Chart, ARow: Slot, ACol: Slot, AProgress: Progress, RouterLink: Slot }
    }
  })
  await wrapper.setData({
    statsMap: {
      CPU: { capacityused: 9000, capacityallocated: 24000, capacitytotal: 40000 },
      MEMORY: { capacityused: 14 * gib, capacityallocated: 24 * gib, capacitytotal: 48 * gib },
      CPU_CORE: { capacityused: 9, capacityallocated: 4, capacitytotal: 8 },
      GPU: { capacityused: 1, capacityallocated: 1, capacitytotal: 4 }
    }
  })
  const compute = wrapper.findAll('section').find(card => card.find('h3').exists() && card.find('h3').text() === 'label.compute')
  const bars = () => compute.findAll('.capacity-dashboard-compute-bar')
  const tracks = () => bars().map(bar => bar.find('output').element)
  const ratios = () => bars().map(bar => bar.find('output').text())
  const descriptions = () => bars().map(bar => bar.find('.capacity-dashboard-compute-details').text())
  const originalTracks = tracks()

  expect(bars().map(bar => bar.find('strong').text())).toEqual(['label.memory', 'label.cpu', 'label.cpunumber', 'label.gpu'])
  expect(ratios()).toEqual(['29.17%', '22.50%', '112.50%', '25.00%'])
  expect(descriptions()).toEqual([
    '14.00 GiB label.used | 48.00 GiB label.total',
    '9.00 GHz label.used | 40.00 GHz label.total',
    '9 label.used | 8 label.total',
    '1 label.used | 4 label.total'
  ])

  await wrapper.setData({ displayAllocatedCompute: true })
  tracks().forEach((track, index) => expect(track).toBe(originalTracks[index]))
  expect(ratios()).toEqual(['50.00%', '60.00%', '50.00%', '25.00%'])
  expect(descriptions()).toEqual([
    '24.00 GiB label.allocated | 48.00 GiB label.total',
    '24.00 GHz label.allocated | 40.00 GHz label.total',
    '4 label.allocated | 8 label.total',
    '1 label.allocated | 4 label.total'
  ])

  await wrapper.setData({ displayAllocatedCompute: false })
  tracks().forEach((track, index) => expect(track).toBe(originalTracks[index]))
  expect(ratios()).toEqual(['29.17%', '22.50%', '112.50%', '25.00%'])

  wrapper.vm.statsMap.CPU.capacityused = 0
  wrapper.vm.statsMap.GPU = { capacityused: 0, capacityallocated: 0, capacitytotal: 4 }
  await wrapper.vm.$nextTick()
  expect(ratios()).toEqual(['29.17%', '0.00%', '112.50%', '0.00%'])
  expect(descriptions()[1]).toBe('0.00 GHz label.used | 40.00 GHz label.total')

  wrapper.vm.statsMap.CPU = { capacitytotal: 40000 }
  await wrapper.setData({ displayAllocatedCompute: true })
  expect(ratios()[1]).toBe('')
  expect(descriptions()[1]).toBe('label.dashboard.compute.capacity.unavailable')
  expect(ratios()[3]).toBe('0.00%')

  wrapper.vm.statsMap.GPU = { capacityused: 0, capacityallocated: 0, capacitytotal: 0 }
  await wrapper.vm.$nextTick()
  expect(bars()).toHaveLength(3)

  wrapper.vm.statsMap = {}
  await wrapper.setData({ displayAllocatedCompute: false })
  expect(bars()).toHaveLength(0)
  wrapper.unmount()
})

test('adds already overprovisioned zone totals once and ignores tag-specific and stale responses', async () => {
  const vm = { statsMap: {} }
  const scope = vm.statsMap
  const request = CapacityDashboard.methods.listCapacity
  vm.readDashboard = jest.fn(async (command, args, apply) => {
    const total = args.zoneid === 'zone-a' ? 40000 : 90000
    apply({
      listcapacityresponse: {
        capacity: [
          { name: 'CPU', capacitytotal: total, capacityallocated: 12000 },
          { name: 'CPU', tag: 'network', capacitytotal: 10000, capacityallocated: 4000 }
        ]
      }
    })
  })
  await request.call(vm, { id: 'zone-a' }, false, scope)
  await request.call(vm, { id: 'zone-b' }, false, scope)
  expect(scope.CPU).toMatchObject({ capacitytotal: 130000, capacityallocated: 24000 })
  vm.statsMap = {}
  await request.call(vm, { id: 'zone-a' }, false, scope)
  expect(vm.statsMap).toEqual({})
  expect(scope.CPU.capacitytotal).toBe(130000)
})

test('reads the cluster count for the current dashboard scope from a single page', async () => {
  const vm = {
    statsMap: {},
    data: { clusters: 0 },
    readDashboard: jest.fn(async (command, args, apply) => apply({
      listclustersresponse: { count: 130, cluster: [{ id: 'cluster' }] }
    }))
  }
  const request = CapacityDashboard.methods.listClusterCount
  await request.call(vm, { id: 'old' }, {})
  expect(vm.data.clusters).toBe(0)
  await request.call(vm, { id: 'current' }, vm.statsMap)
  expect(vm.readDashboard).toHaveBeenLastCalledWith('listClusters', { zoneid: 'current', page: 1, pagesize: 1 }, expect.any(Function))
  expect(vm.data.clusters).toBe(130)
})
