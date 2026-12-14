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

import { flushPromises, shallowMount } from '@vue/test-utils'
import { h } from 'vue'
import DetailsTab from '@/components/view/DetailsTab'
import ListView from '@/components/view/ListView'
import storage from '@/config/section/storage'

jest.mock('@/api', () => ({ getAPI: jest.fn().mockResolvedValue({}) }))
jest.mock('@/store', () => ({ getters: { apis: {}, userInfo: { roletype: 'Admin' }, metrics: true } }))
jest.mock('vue-code-highlight/src/CodeHighlight.vue', () => ({}), { virtual: true })
jest.mock('vue-code-highlight/themes/prism-okaidia.css', () => ({}), { virtual: true })

const volume = storage.children.find(section => section.name === 'volume')
const resource = { id: 'volume-1', physicalsize: 1073741824, utilization: '25.0%', usedfsbytes: 8589934592, savingrate: '87.5%' }
const help = 'message.volume.physicalsize.meaning'
const mocks = { $t: key => key, $store: { getters: { apis: {}, userInfo: { roletype: 'Admin' } } } }

test('volume detail displays physical allocation help and utilization without obsolete API fields', async () => {
  const wrapper = shallowMount(DetailsTab, {
    props: { resource },
    global: {
      mocks: { ...mocks, $route: { path: '/volume/volume-1', meta: { name: 'volume', details: volume.details } } },
      stubs: {
        'a-list': { props: ['dataSource'], render () { return h('ul', this.dataSource.map(item => this.$slots.renderItem({ item }))) } },
        'a-list-item': { template: '<li><slot /></li>' }
      }
    }
  })
  await flushPromises()
  expect(wrapper.find('a-tooltip-stub[title="' + help + '"]').exists()).toBe(true)
  expect(wrapper.text()).toContain('1.00 GiB')
  expect(wrapper.text()).toContain(resource.utilization)
  expect(wrapper.text()).not.toMatch(/usedfsbytes|savingrate|87.5%/)
  wrapper.unmount()
})

test('volume metrics list keeps physical size and utilization with help only on physical size', () => {
  const fields = volume.columns()
  expect(fields).not.toEqual(expect.arrayContaining(['usedfsbytes']))
  expect(fields).not.toEqual(expect.arrayContaining(['savingrate']))
  const wrapper = shallowMount(ListView, {
    props: { items: [resource], columns: fields.map(key => ({ key, dataIndex: key, title: 'label.' + key })) },
    global: {
      provide: { parentFetchData: jest.fn(), parentToggleLoading: jest.fn() },
      mocks: { ...mocks, $route: { path: '/volume', name: 'volume', meta: { name: 'volume' } } },
      stubs: {
        'a-table': { props: ['columns'], render () { return h('div', this.columns.map(column => h('div', [typeof column.title === 'function' ? column.title() : column.title]))) } },
        KeyboardTooltip: { props: ['title'], template: '<span :title="title"><slot /></span>' }
      }
    }
  })
  expect(wrapper.get('[title="' + help + '"] button').attributes('aria-label')).toBe(help)
  expect(wrapper.text()).not.toMatch(/usedfsbytes|savingrate/)
  expect(fields).toEqual(expect.arrayContaining(['physicalsize', 'utilization']))
  wrapper.unmount()
})

test('volume details and the create action preserve shared volume references', () => {
  const action = volume.actions.find(action => action.api === 'createSharedVolumeReference')
  const origin = { type: 'DATADISK', state: 'Ready', cachemode: 'none', allocation: { evidence: 'verified', actualformat: 'raw', requestedpolicy: 'falloc' } }

  expect(volume.details).toContain('sharedreferencesourceid')
  expect(action.show(origin)).toBe(true)
  expect(action.show({ ...origin, sharedreferencesourceid: 'source-volume' })).toBe(false)
  expect(action.show({ ...origin, allocation: { ...origin.allocation, actualformat: 'qcow2' } })).toBe(false)
})
