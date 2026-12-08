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
  props: ['percent', 'format'],
  template: '<output :data-percent="percent">{{ format(percent) }}</output>'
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
    physicalCompute: { CPU: { value: 5000, total: 20000 }, MEMORY: { value: 8 * gib, total: 32 * gib } },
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
  expect(compute.findAll('output').map(bar => bar.text())).toEqual(['25.00%', '60.00%', '25.00%', '50.00%', '25.00%'])
  expect(compute.text()).toContain('5.00 GHz label.used | 20.00 GHz label.capacity.admission.physical.total')
  expect(compute.text()).toContain('24.00 GHz label.allocated | 40.00 GHz label.capacity.admission.allocated.limit')
  expect(compute.text()).toContain('8.00 GiB label.used | 32.00 GiB label.capacity.admission.physical.total')
  expect(compute.text()).toContain('24.00 GiB label.allocated | 48.00 GiB label.capacity.admission.allocated.limit')
  expect(compute.text()).toContain('1 label.used | 4 label.total')
  expect(compute.find('a-switch').exists()).toBe(false)

  wrapper.vm.statsMap.GPU = { capacityused: 0, capacityallocated: 0, capacitytotal: 0 }
  await wrapper.vm.$nextTick()
  expect(compute.findAll('strong').map(label => label.text())).not.toContain('label.gpu')
  expect(compute.findAll('output')).toHaveLength(4)

  wrapper.vm.physicalCompute = null
  wrapper.vm.statsMap = { CPU: { capacityused: 9000, capacitytotal: 0 } }
  await wrapper.vm.$nextTick()
  expect(compute.text()).toContain('label.capacity.admission.state.missing')
  expect(compute.text()).not.toContain('9.00 GHz')
  expect(compute.findAll('output').map(bar => bar.text())).toEqual(['0%'])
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
  expect(vm.physicalCompute).toEqual({ CPU: { value: 30000, total: 100000 }, MEMORY: { value: 50000, total: 130000 } })
  expect(vm.summarizePhysicalCompute([first, { id: 'd', capacityadmission: { state: 'PARTIAL', eligiblehosts: 2 } }])).toBeNull()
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
