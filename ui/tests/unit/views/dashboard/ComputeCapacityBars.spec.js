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

test('uses measured physical capacity and overprovisioned allocated capacity independently', async () => {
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
    physicalCompute: { totals: { CPU: { value: 5000, total: 20000 }, MEMORY: { value: 8 * gib, total: 32 * gib } } },
    statsMap: {
      CPU: { capacityused: 9000, capacityallocated: 24000, capacitytotal: 40000 },
      MEMORY: { capacityused: 14 * gib, capacityallocated: 24 * gib, capacitytotal: 48 * gib },
      CPU_CORE: { capacityused: 1, capacityallocated: 4, capacitytotal: 8 },
      GPU: { capacityused: 1, capacityallocated: 3, capacitytotal: 4 }
    }
  })
  const compute = wrapper.findAll('section').find(card => card.find('h3').exists() && card.find('h3').text() === 'label.compute')
  expect(compute.findAll('strong').map(label => label.text())).toEqual([
    'label.cpuusedghz', 'label.cpuallocatedghz', 'label.memory.used', 'label.memoryallocated', 'label.gpu'
  ])
  expect(compute.findAll('.capacity-dashboard-compute-track').map(bar => bar.text())).toEqual(['25.00%', '60.00%', '25.00%', '50.00%', '25.00%'])
  expect(compute.text()).toContain('5.00 GHz label.used | 20.00 GHz label.capacity.admission.physical.total')
  expect(compute.text()).toContain('24.00 GHz label.allocated | 40.00 GHz label.capacity.admission.allocated.limit')
  expect(compute.text()).toContain('8.00 GiB label.used | 32.00 GiB label.capacity.admission.physical.total')
  expect(compute.text()).toContain('24.00 GiB label.allocated | 48.00 GiB label.capacity.admission.allocated.limit')
  expect(compute.text()).toContain('1 label.used | 4 label.total')
  expect(compute.find('a-switch').exists()).toBe(false)

  const visibleRatios = () => compute.findAll('.capacity-dashboard-compute-bar')
    .filter(bar => bar.isVisible())
    .map(bar => bar.find('.capacity-dashboard-compute-track').text())
  expect(visibleRatios()).toEqual(['25.00%', '25.00%', '25.00%'])
  await wrapper.setData({ displayAllocatedCompute: true })
  expect(visibleRatios()).toEqual(['60.00%', '50.00%', '25.00%'])
  await wrapper.setData({ displayAllocatedCompute: false })
  expect(visibleRatios()).toEqual(['25.00%', '25.00%', '25.00%'])

  wrapper.vm.statsMap.GPU = { capacityused: 0, capacityallocated: 0, capacitytotal: 0 }
  await wrapper.vm.$nextTick()
  expect(compute.findAll('strong').map(label => label.text())).not.toContain('label.gpu')
  expect(compute.findAll('output')).toHaveLength(4)

  const bars = () => compute.findAll('.capacity-dashboard-compute-bar')
  const tracks = () => bars().map(bar => bar.find('output').element)
  const ratios = () => bars().map(bar => bar.find('.capacity-dashboard-compute-track').text())
  const descriptions = () => bars().map(bar => bar.find('.capacity-dashboard-compute-details').text())
  const originalTracks = tracks()
  wrapper.vm.physicalCompute = { reason: 'label.dashboard.compute.agent.connection.failed' }
  await wrapper.vm.$nextTick()
  tracks().forEach((track, index) => expect(track).toBe(originalTracks[index]))
  expect(ratios()).toEqual(['', '60.00%', '', '50.00%'])
  expect(visibleRatios()).toEqual(['', ''])
  await wrapper.setData({ displayAllocatedCompute: true })
  expect(visibleRatios()).toEqual(['60.00%', '50.00%'])
  await wrapper.setData({ displayAllocatedCompute: false })
  expect(bars().map(bar => bar.find('output').attributes('data-percent'))).toEqual(['0', '60', '0', '50'])
  expect(descriptions()[0]).toBe('label.dashboard.compute.agent.connection.failed')
  expect(descriptions()[2]).toBe(descriptions()[0])
  expect(compute.text()).not.toContain('9.00 GHz')

  wrapper.vm.physicalCompute = { totals: { CPU: { value: 0, total: 20000 }, MEMORY: { value: 8 * gib, total: 32 * gib } } }
  await wrapper.vm.$nextTick()
  tracks().forEach((track, index) => expect(track).toBe(originalTracks[index]))
  expect(ratios()).toEqual(['0.00%', '60.00%', '25.00%', '50.00%'])
  expect(descriptions()[0]).toBe('0.00 GHz label.used | 20.00 GHz label.capacity.admission.physical.total')

  wrapper.vm.physicalCompute = null
  wrapper.vm.statsMap = {}
  await wrapper.vm.$nextTick()
  expect(bars()).toHaveLength(2)
  expect(ratios()).toEqual(['', ''])
  expect(descriptions()).toEqual(Array(2).fill('label.capacity.admission.state.missing'))
  wrapper.unmount()
})

const measuredCluster = (id, values) => ({ id, allocationstate: 'Enabled', capacityadmission: { state: 'READY', eligiblehosts: 1, ...values } })

test('adds physical measurements across all cluster pages without using observations from disabled clusters', async () => {
  const first = measuredCluster('a', { physicalcpu: 40000, physicalcpuused: 5000, physicalmemory: 50000, physicalmemoryused: 10000 })
  const second = measuredCluster('b', { physicalcpu: 60000, physicalcpuused: 25000, physicalmemory: 80000, physicalmemoryused: 40000 })
  const disabled = { id: 'c', allocationstate: 'Disabled' }
  const responses = [[first], [second, disabled]]
  const vm = {
    statsMap: {},
    data: {},
    readDashboard: jest.fn(async (command, args, apply) => apply({ listclustersresponse: { count: 3, cluster: responses[args.page - 1] } })),
    summarizePhysicalCompute: CapacityDashboard.methods.summarizePhysicalCompute
  }
  await CapacityDashboard.methods.listClusterCapacity.call(vm, { id: 'zone' }, vm.statsMap)
  expect(vm.readDashboard).toHaveBeenNthCalledWith(2, 'listClusters', { zoneid: 'zone', pagesize: 100, page: 2 }, expect.any(Function))
  expect(vm.data.clusters).toBe(3)
  expect(vm.physicalCompute).toEqual({ totals: { CPU: { value: 30000, total: 100000 }, MEMORY: { value: 50000, total: 130000 } } })
  expect(vm.summarizePhysicalCompute([first, { id: 'd', capacityadmission: { state: 'PARTIAL', eligiblehosts: 2 } }]))
    .toEqual({ reason: 'label.capacity.admission.state.partial' })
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

test.each([
  [{ state: 'MISSING', eligiblehosts: 0, reason: 'AGENT_CONNECTION_LOST' }, 'label.dashboard.compute.agent.connection.failed'],
  [{ state: 'READY', eligiblehosts: 2, reason: 'AGENT_CONNECTION_LOST' }, 'label.dashboard.compute.agent.connection.failed'],
  [{ state: 'MISSING', eligiblehosts: 2, reason: 'UNRECOGNIZED' }, 'label.capacity.admission.state.missing'],
  [{ state: 'MISSING', eligiblehosts: 2 }, 'label.capacity.admission.state.missing']
])('reports the reason from the selected cluster observation %#', (observation, reason) => {
  const result = CapacityDashboard.methods.summarizePhysicalCompute([{ allocationstate: 'Enabled', capacityadmission: observation }])
  expect(result).toEqual({ reason })
})

test('records a cluster request failure only for the current zone', async () => {
  const vm = {
    statsMap: {},
    physicalCompute: null,
    readDashboard: jest.fn(async () => {})
  }
  const request = CapacityDashboard.methods.listClusterCapacity
  await request.call(vm, { id: 'old' }, {})
  expect(vm.physicalCompute).toBeNull()
  await request.call(vm, { id: 'current' }, vm.statsMap)
  expect(vm.physicalCompute).toEqual({ reason: 'label.dashboard.compute.read.failed' })
})
