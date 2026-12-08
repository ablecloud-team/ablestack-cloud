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

test('shows CPU and memory usage and allocation in the same compute card as the existing GPU bar', async () => {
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
      CPU: { capacityused: 5000, capacityallocated: 24000, capacitytotal: 20000 },
      MEMORY: { capacityused: 8 * gib, capacityallocated: 24 * gib, capacitytotal: 32 * gib },
      CPU_CORE: { capacityused: 1, capacityallocated: 4, capacitytotal: 8 },
      GPU: { capacityused: 1, capacityallocated: 3, capacitytotal: 4 }
    }
  })
  const compute = wrapper.findAll('section').find(card => card.find('h3').exists() && card.find('h3').text() === 'label.compute')
  expect(compute.findAll('strong').map(label => label.text())).toEqual([
    'label.cpuusedghz', 'label.cpuallocatedghz', 'label.memory.used', 'label.memoryallocated', 'label.gpu'
  ])
  expect(compute.findAll('output').map(bar => bar.text())).toEqual(['25.00%', '120.00%', '25.00%', '75.00%', '25.00%'])
  expect(compute.text()).toContain('5.00 GHz label.used | 20.00 GHz label.total')
  expect(compute.text()).toContain('24.00 GHz label.allocated | 20.00 GHz label.total')
  expect(compute.text()).toContain('8.00 GiB label.used | 32.00 GiB label.total')
  expect(compute.text()).toContain('24.00 GiB label.allocated | 32.00 GiB label.total')
  expect(compute.text()).toContain('1 label.used | 4 label.total')
  expect(compute.find('a-switch').exists()).toBe(false)

  wrapper.vm.statsMap.GPU = { capacityused: 0, capacityallocated: 0, capacitytotal: 0 }
  await wrapper.vm.$nextTick()
  expect(compute.findAll('strong').map(label => label.text())).not.toContain('label.gpu')
  expect(compute.findAll('output')).toHaveLength(4)

  wrapper.vm.statsMap = { CPU: { capacitytotal: 0 } }
  await wrapper.vm.$nextTick()
  expect(compute.findAll('output').map(bar => bar.text())).toEqual(['0%', '0%'])
  wrapper.unmount()
})
