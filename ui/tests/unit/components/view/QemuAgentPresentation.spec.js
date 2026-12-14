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
import compute from '@/config/section/compute'

jest.mock('@/api', () => ({ getAPI: jest.fn().mockResolvedValue({}) }))
jest.mock('@/store', () => ({ getters: { apis: {}, userInfo: { roletype: 'Admin' } } }))
jest.mock('vue-code-highlight/src/CodeHighlight.vue', () => ({}), { virtual: true })
jest.mock('vue-code-highlight/themes/prism-okaidia.css', () => ({}), { virtual: true })

const vm = compute.children.find(section => section.name === 'vm')
const mocks = { $t: key => key, $store: { getters: { apis: {}, userInfo: { roletype: 'Admin' } } } }
const route = { name: 'vm', path: '/vm', meta: { name: 'vm' } }

test('the VM list shows installation status and labels missing versions without a row tooltip', () => {
  const field = vm.columns().find(column => column.field === 'qemuagentversion')
  expect(field.customTitle).toBe('qemuagentstatus')
  const column = { key: field.field, dataIndex: field.field, title: 'label.' + field.customTitle }
  const items = [
    { id: 'vm-installed', qemuagentversion: '8.2.0' },
    { id: 'vm-uninstalled', qemuagentversion: 'Not Installed' },
    { id: 'vm-unreported' }
  ]
  const wrapper = shallowMount(ListView, {
    props: { columns: [column], items },
    global: {
      provide: { parentFetchData: jest.fn(), parentToggleLoading: jest.fn() },
      mocks: { ...mocks, $route: route },
      stubs: {
        'a-table': {
          props: ['columns', 'dataSource'],
          render () {
            return h('div', [
              ...this.columns.filter(column => typeof column.title === 'function').map(column => column.title()),
              ...this.dataSource.map(record => h('div', { 'data-vm': record.id }, this.$slots.bodyCell({ column, record, text: record.qemuagentversion })))
            ])
          }
        },
        'a-badge': { props: ['text', 'status'], template: '<span :data-status="status">{{ text }}</span>' },
        KeyboardTooltip: { props: ['title'], template: '<span :title="title"><slot /></span>' }
      }
    }
  })
  const installed = wrapper.get('[data-vm="vm-installed"]')
  expect(installed.get('[data-status="success"]').text()).toBe('label.state.qemuagentversion.installed')
  expect(installed.find('[title]').exists()).toBe(false)
  expect(wrapper.get('[data-vm="vm-uninstalled"] [data-status="error"]').text()).toBe('label.state.qemuagentversion.notinstalled')
  expect(wrapper.get('[data-vm="vm-uninstalled"]').find('[title]').exists()).toBe(false)
  expect(wrapper.get('[data-vm="vm-unreported"]').text()).toBe('label.state.qemuagentversion.noversion')
  expect(wrapper.get('[data-vm="vm-unreported"]').find('[title]').exists()).toBe(false)
  expect(wrapper.text()).not.toContain('8.2.0')
  expect(wrapper.find('[title="message.qemuagentstatus.description"]').exists()).toBe(true)
  wrapper.unmount()
})

test('the VM detail still shows the collected version and its version tooltip', async () => {
  const wrapper = shallowMount(DetailsTab, {
    props: { resource: { id: 'vm-installed', qemuagentversion: '8.2.0' } },
    global: {
      mocks: { ...mocks, $route: { ...route, path: '/vm/vm-installed', meta: { ...route.meta, details: ['qemuagentversion'] } } },
      stubs: {
        'a-list': { props: ['columns', 'dataSource'], render () { return h('ul', this.dataSource.map(item => this.$slots.renderItem({ item }))) } },
        'a-list-item': { template: '<li><slot /></li>' }
      }
    }
  })
  await flushPromises()
  expect(wrapper.text()).toContain('8.2.0')
  expect(wrapper.find('a-tooltip-stub[title="message.qemuagentversion.description"]').exists()).toBe(true)
  wrapper.unmount()
})
