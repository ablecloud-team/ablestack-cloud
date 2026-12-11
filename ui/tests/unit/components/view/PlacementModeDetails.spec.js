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
import { h } from 'vue'
import Details from '@/components/view/DetailsTab'
import clusters from '@/config/section/infra/clusters'
import hosts from '@/config/section/infra/hosts'
import primaryStorages from '@/config/section/infra/primaryStorages'

jest.mock('@/api', () => ({ getAPI: jest.fn().mockResolvedValue({}), postAPI: jest.fn() }))
jest.mock('@/store', () => ({ getters: { apis: {}, userInfo: { roletype: 'Admin' } } }))

const labels = {
  'label.capacity.admission.mode': 'Placement basis',
  'label.capacity.admission.mode.actual': 'Measured usage',
  'label.capacity.admission.mode.allocated': 'Allocated capacity'
}
const List = {
  props: ['dataSource'],
  setup: (props, { slots }) => () => h('div', props.dataSource.map(item => h('div', slots.renderItem({ item }))))
}
const Item = { template: '<div class="detail-row"><slot /></div>' }

test.each([clusters, hosts, primaryStorages].map(config => [config.name, config]))('%s shows the reported placement basis in details', async (name, config) => {
  expect(config.tabs[0].name).toBe('details')
  expect(config.tabs.some(tab => tab.name === 'capacity.admission')).toBe(false)
  const resource = { id: 'resource-id', name: 'Resource', details: {} }
  const wrapper = shallowMount(Details, {
    props: { resource: { ...resource, capacityadmission: { mode: 'actual', state: 'READY' } } },
    global: {
      mocks: {
        $t: key => labels[key] || key,
        $route: { path: '/' + name + '/resource-id', meta: { name, details: config.details } },
        $store: { getters: { apis: {} } }
      },
      stubs: { AList: List, AListItem: Item }
    }
  })
  const placementRow = () => wrapper.findAll('.detail-row').find(row => row.find('strong').exists() && row.find('strong').text() === 'Placement basis')
  expect(placementRow().text()).toBe('Placement basisMeasured usage')
  await wrapper.setProps({ resource: { ...resource, capacityadmission: { mode: 'allocated', state: 'READY' } } })
  expect(placementRow().text()).toBe('Placement basisAllocated capacity')
  await wrapper.setProps({ resource })
  expect(placementRow()).toBeUndefined()
  wrapper.unmount()
})
