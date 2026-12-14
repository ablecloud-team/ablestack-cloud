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

import { mount, shallowMount } from '@vue/test-utils'
import { nextTick } from 'vue'
import AdvancedGuestTrafficForm from '@/views/infra/zone/AdvancedGuestTrafficForm.vue'
import ZoneWizardAddResources from '@/views/infra/zone/ZoneWizardAddResources.vue'
import StaticInputsForm from '@/views/infra/zone/StaticInputsForm.vue'
import ZoneWizard from '@/views/infra/zone/ZoneWizard.vue'

jest.mock('@/api', () => ({ getAPI: jest.fn(() => Promise.resolve({})) }))
jest.mock('@/store', () => ({ getters: { customHypervisorName: 'Custom' } }))

describe('Zone Wizard UI Fixes', () => {
  const wrappers = []

  afterEach(() => {
    while (wrappers.length > 0) {
      const wrapper = wrappers.pop()
      if (wrapper.exists()) wrapper.unmount()
    }
  })

  it('focuses vlanRangeStart on mount and moves focus cleanly on Tab / Shift+Tab', async () => {
    const wrapper = mount(AdvancedGuestTrafficForm, {
      attachTo: document.body,
      props: {
        description: '',
        prefillContent: {
          physicalNetworks: [{ isolationMethod: 'VLAN' }],
          vlanRangeStart: 101
        }
      },
      global: {
        mocks: {
          $t: key => key
        },
        stubs: {
          MoldDialogActions: { template: '<div><slot /></div>' }
        }
      }
    })
    wrappers.push(wrapper)
    await nextTick()

    const startItem = wrapper.findComponent({ ref: 'vlanRangeStart' })
    const endItem = wrapper.findComponent({ ref: 'vlanRangeEnd' })
    expect(startItem.attributes('validate-status') || startItem.props('validateStatus')).toBe('error')
    expect(endItem.attributes('validate-status') || endItem.props('validateStatus')).toBe('error')

    const startInput = wrapper.findAll('input.ant-input-number-input')[0]
    const endInput = wrapper.findAll('input.ant-input-number-input')[1]
    expect(startInput.exists()).toBe(true)
    expect(endInput.exists()).toBe(true)
    expect(document.activeElement).toBe(startInput.element)

    await startInput.trigger('keydown.tab')
    await nextTick()
    expect(document.activeElement).toBe(endInput.element)

    await endInput.trigger('keydown.shift.tab')
    await nextTick()
    expect(document.activeElement).toBe(startInput.element)
  })

  it('hides managed, capacityBytes, capacityIops, and url for ABLESTACK Glue Block and Glue FileSystem', () => {
    const fields = ZoneWizardAddResources.computed.primaryStorageFields.call({
      primaryStorageScopes: [],
      primaryStorageProviders: [],
      primaryStorageProtocols: []
    })

    const byKey = Object.fromEntries(fields.map(field => [field.key, field]))

    for (const protocol of ['Glue Block', 'Glue FileSystem']) {
      const wrapper = shallowMount(StaticInputsForm, {
        props: {
          fields,
          description: '',
          prefillContent: {
            provider: 'ABLESTACK',
            primaryStorageProtocol: protocol
          }
        },
        global: {
          mocks: { $t: key => key },
          stubs: { MoldDialogActions: { template: '<div><slot /></div>' } }
        }
      })
      wrappers.push(wrapper)

      expect(wrapper.vm.isDisplayInput(byKey.managed)).toBe(false)
      expect(wrapper.vm.isDisplayInput(byKey.capacityBytes)).toBe(false)
      expect(wrapper.vm.isDisplayInput(byKey.capacityIops)).toBe(false)
      expect(wrapper.vm.isDisplayInput(byKey.url)).toBe(false)
      if (protocol === 'Glue Block') {
        expect(wrapper.vm.isDisplayInput(byKey.primaryStorageRADOSPath)).toBe(true)
      }
      expect(wrapper.vm.isDisplayInput(byKey.primaryStorageTags)).toBe(true)
    }

    const otherWrapper = shallowMount(StaticInputsForm, {
      props: {
        fields,
        description: '',
        prefillContent: {
          provider: 'SolidFire',
          primaryStorageProtocol: 'custom'
        }
      },
      global: {
        mocks: { $t: key => key },
        stubs: { MoldDialogActions: { template: '<div><slot /></div>' } }
      }
    })
    wrappers.push(otherWrapper)

    expect(otherWrapper.vm.isDisplayInput(byKey.managed)).toBe(true)
    expect(otherWrapper.vm.isDisplayInput(byKey.capacityBytes)).toBe(true)
    expect(otherWrapper.vm.isDisplayInput(byKey.capacityIops)).toBe(true)
    expect(otherWrapper.vm.isDisplayInput(byKey.url)).toBe(true)
  })

  it('accepts single-value VLAN range such as 1-1 while still rejecting invalid ranges', () => {
    const wrapper = mount(AdvancedGuestTrafficForm, {
      props: {
        description: '',
        prefillContent: {
          physicalNetworks: [{ isolationMethod: 'VLAN' }],
          vlanRangeStart: 1,
          vlanRangeEnd: 1
        }
      },
      global: {
        mocks: { $t: key => key },
        stubs: { MoldDialogActions: { template: '<div><slot /></div>' } }
      }
    })
    wrappers.push(wrapper)

    expect(wrapper.vm.validStatus).toBe('success')
    expect(wrapper.vm.validMessage).toBe('')
    expect(wrapper.vm.checkFromTo(1, 1)).toBe(true)
    expect(wrapper.vm.checkFromTo(100, 200)).toBe(true)
    expect(wrapper.vm.checkFromTo(10, 5)).toBe(false)
    expect(wrapper.vm.checkFromTo(0, 1)).toBe(false)
    expect(wrapper.vm.checkFromTo(1, 4095)).toBe(false)
    expect(wrapper.vm.checkFromTo(1, null)).toBe(false)
    expect(wrapper.vm.checkFromTo(null, 1)).toBe(false)
  })

  it('omits registerTemplate step for KVM zones in ZoneWizard', () => {
    for (const zoneSuperType of ['Core', 'Edge']) {
      const state = ZoneWizard.data.call({ $t: key => key })
      const steps = ZoneWizard.computed.zoneSteps.call({
        ...state,
        zoneConfig: { hypervisor: 'KVM', zoneSuperType }
      })
      expect(steps.some(step => step.name === 'registerTemplate')).toBe(false)
    }
  })
})
