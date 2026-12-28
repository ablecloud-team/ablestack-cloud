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
import { api, postAPI } from '@/api'
import ChangeSharedFSDiskOffering from '@/views/storage/ChangeSharedFSDiskOffering'

jest.mock('@/api', () => ({ api: jest.fn(), postAPI: jest.fn() }))

const offering = { id: 'rbd-custom', name: 'rbd-custom', iscustomized: true, disksizestrictness: false }
const response = (...diskoffering) => ({ listdiskofferingsresponse: { diskoffering } })
const volumeResponse = size => ({ listvolumesresponse: { volume: [{ id: 'data-volume', size: size * (1024 ** 3) }] } })
const slot = { template: '<div><slot /></div>' }

function mountDialog (resource = {}) {
  return shallowMount(ChangeSharedFSDiskOffering, {
    props: {
      resource: {
        id: 'sharedfs',
        volumeid: 'data-volume',
        diskofferingid: offering.id,
        iscustomdiskoffering: true,
        size: 150 * (1024 ** 3),
        zoneid: 'zone',
        ...resource
      }
    },
    global: {
      mocks: {
        $t: (key, params) => params ? `${key} ${params.size}` : key,
        $message: { error: jest.fn() },
        $notifyError: jest.fn(),
        $pollJob: jest.fn()
      },
      stubs: {
        'a-spin': slot,
        'a-form': { template: '<form><slot /></form>' },
        'a-form-item': { props: ['help'], template: '<div><slot /><span v-if="help">{{ help }}</span></div>' },
        'a-select': true,
        'a-input': {
          props: ['value'],
          emits: ['update:value'],
          template: '<input :value="value" @input="$emit(\'update:value\', $event.target.value)" />'
        },
        'a-input-number': true,
        'a-alert': true,
        'a-button': slot
      }
    }
  })
}

describe('ChangeSharedFSDiskOffering', () => {
  beforeEach(() => {
    api.mockReset()
    postAPI.mockReset()
  })

  it('allows growth with the current custom offering when no other offering fits', async () => {
    api.mockResolvedValueOnce(response({ id: 'fixed-small', disksize: 32 }))
      .mockResolvedValueOnce(response(offering))
      .mockResolvedValueOnce(volumeResponse(150))
    postAPI.mockResolvedValue({ changesharedfilesystemdiskofferingresponse: { jobid: 'resize-job' } })
    const wrapper = mountDialog()
    await flushPromises()

    expect(api).toHaveBeenNthCalledWith(1, 'listDiskOfferings', expect.objectContaining({ volumeid: 'data-volume' }))
    expect(api).toHaveBeenNthCalledWith(2, 'listDiskOfferings', { id: offering.id, zoneid: 'zone', listall: true })
    expect(api).toHaveBeenNthCalledWith(3, 'listVolumes', { id: 'data-volume', listall: true })
    expect(wrapper.vm.offeringId).toBe(offering.id)
    const input = wrapper.get('input[type="number"]')
    expect(wrapper.vm.minimumSize).toBe(151)
    expect(input.attributes('min')).toBe('151')
    expect(input.element.value).toBe('150')

    const minimumSizeError = 'message.change.disk.offering.sharedfs.minimum.size 151'
    expect(wrapper.text()).not.toContain(minimumSizeError)
    await wrapper.get('form').trigger('submit')
    expect(wrapper.text()).toContain(minimumSizeError)
    expect(wrapper.vm.$message.error).toHaveBeenLastCalledWith(minimumSizeError)
    expect(postAPI).not.toHaveBeenCalled()

    for (const size of ['149', '150', '151.5']) {
      await input.setValue(size)
      expect(input.attributes('aria-invalid')).toBe('true')
      expect(wrapper.text()).toContain(minimumSizeError)
      await wrapper.get('form').trigger('submit')
      expect(wrapper.vm.$message.error).toHaveBeenLastCalledWith(minimumSizeError)
    }
    expect(postAPI).not.toHaveBeenCalled()

    await input.setValue('160')
    expect(wrapper.text()).not.toContain(minimumSizeError)
    await wrapper.get('form').trigger('submit')
    expect(postAPI).toHaveBeenCalledWith('changeSharedFileSystemDiskOffering', {
      id: 'sharedfs',
      diskofferingid: offering.id,
      size: 160
    })
    wrapper.unmount()
  })

  it('keeps a matching fixed-size alternative available at the same capacity', async () => {
    const fixed = { id: 'fixed-150', name: 'fixed-150', disksize: 150 }
    api.mockResolvedValueOnce(response(fixed))
      .mockResolvedValueOnce(response(offering))
      .mockResolvedValueOnce(volumeResponse(150))
    const wrapper = mountDialog()
    await flushPromises()

    await wrapper.setData({ offeringId: fixed.id })
    expect(wrapper.vm.minimumSize).toBe(150)
    expect(wrapper.vm.canSubmit).toBe(true)
    expect(wrapper.find('input[type="number"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('does not offer growth through the current offering when its size is strict', async () => {
    api.mockResolvedValueOnce(response())
      .mockResolvedValueOnce(response({ ...offering, disksizestrictness: true }))
      .mockResolvedValueOnce(volumeResponse(150))
    const wrapper = mountDialog()
    await flushPromises()

    expect(wrapper.vm.offeringOptions).toEqual([])
    expect(wrapper.find('a-alert-stub').attributes('message')).toBe('label.no.matching.offering')
    wrapper.unmount()
  })

  it('starts with the actual volume size when replacing a smaller fixed offering', async () => {
    const fixed = { id: 'fixed-32', name: 'fixed-32', disksize: 32 }
    const otherFixed = { ...fixed, id: 'another-fixed-32' }
    api.mockResolvedValueOnce(response(otherFixed, offering))
      .mockResolvedValueOnce(volumeResponse(100))
    const wrapper = mountDialog({
      diskofferingid: fixed.id,
      iscustomdiskoffering: false,
      size: 32 * (1024 ** 3)
    })
    await flushPromises()

    expect(wrapper.vm.offeringOptions.map(option => option.value)).toEqual([offering.id])
    await wrapper.setData({ offeringId: offering.id })
    wrapper.vm.resetCustomValues()
    await wrapper.vm.$nextTick()

    const input = wrapper.get('input[type="number"]')
    expect(input.element.value).toBe('100')
    expect(input.attributes('min')).toBe('100')

    await input.setValue('32')
    expect(input.attributes('aria-invalid')).toBe('true')
    await wrapper.get('form').trigger('submit')
    expect(postAPI).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('does not offer a change when the backing volume size is unavailable', async () => {
    api.mockResolvedValueOnce(response(offering))
      .mockResolvedValueOnce(response(offering))
      .mockResolvedValueOnce({ listvolumesresponse: { volume: [] } })
    const wrapper = mountDialog()
    await flushPromises()

    const alert = wrapper.get('a-alert-stub')
    expect(alert.attributes('message')).toBe('message.storage.service.resize.backing.volume.identity.unavailable')
    expect(wrapper.vm.canSubmit).toBe(false)
    wrapper.unmount()
  })
})
