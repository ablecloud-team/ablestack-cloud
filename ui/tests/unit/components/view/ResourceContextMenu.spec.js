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

import MoldMenuItem from '@/components/view/MoldMenuItem'
import ResourceContextMenu from '@/components/view/ResourceContextMenu'
import { mount, shallowMount } from '@vue/test-utils'

describe('Components > View > ResourceContextMenu.vue', () => {
  it('passes the selection suffix independently of the resource title', () => {
    const wrapper = shallowMount(ResourceContextMenu, {
      props: { titleOverride: 'nas-rbd-2026-11-05T05:19:53+0000', titleSuffix: '외 4개 항목' },
      global: { stubs: { teleport: true } }
    })
    const actionButton = wrapper.findComponent({ name: 'ActionButton' })
    expect(actionButton.props('titleOverride')).toBe('nas-rbd-2026-11-05T05:19:53+0000')
    expect(actionButton.props('titleSuffix')).toBe('외 4개 항목')
    wrapper.unmount()
  })

  describe('handleWindowScroll()', () => {
    it('keeps the menu open while its own scroll container scrolls', () => {
      const close = jest.fn()
      const menu = { contains: jest.fn(() => true) }
      const vm = { $refs: { menu }, close }
      const event = { target: document.createElement('div') }

      ResourceContextMenu.methods.handleWindowScroll.call(vm, event)

      expect(menu.contains).toHaveBeenCalledWith(event.target)
      expect(close).not.toHaveBeenCalled()
    })

    it('closes the menu when an ancestor scrolls', () => {
      const close = jest.fn()
      const menu = { contains: jest.fn(() => false) }
      const vm = { $refs: { menu }, close }
      const event = { target: document.createElement('div') }

      ResourceContextMenu.methods.handleWindowScroll.call(vm, event)

      expect(menu.contains).toHaveBeenCalledWith(event.target)
      expect(close).toHaveBeenCalledTimes(1)
    })
  })
})

describe('MoldMenuItem', () => {
  const tooltip = { props: ['title', 'trigger'], template: '<span><slot /></span>' }
  const global = {
    mocks: { $t: key => key },
    components: {
      'a-menu-item': { template: '<li><slot /></li>' },
      'a-tooltip': tooltip
    }
  }

  it('shows a specific reason only in the tooltip with hover and focus triggers', () => {
    const wrapper = mount(MoldMenuItem, {
      props: { disabled: true, disabledReason: 'Specific restriction', label: 'Start' },
      slots: { default: 'Start' },
      global
    })
    expect(wrapper.findComponent(tooltip).props()).toEqual({
      title: 'Specific restriction',
      trigger: ['hover', 'focus']
    })
    expect(wrapper.find('[tabindex="0"]').attributes('aria-description')).toBe('Specific restriction')
    expect(wrapper.text()).toBe('Start')
  })

  it('supplies a fallback for a disabled row without a reason and removes it when enabled', async () => {
    const wrapper = mount(MoldMenuItem, {
      props: { disabled: true },
      slots: { default: 'Start' },
      global
    })
    expect(wrapper.findComponent(tooltip).props('title')).toBe('message.action.menu.unavailable')
    await wrapper.setProps({ disabled: false })
    expect(wrapper.findComponent(tooltip).exists()).toBe(false)
    expect(wrapper.text()).toBe('Start')
  })
})
