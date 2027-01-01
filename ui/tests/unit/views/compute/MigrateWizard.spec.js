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

import { flushPromises } from '@vue/test-utils'

import mockAxios from '../../../mock/mockAxios'
import common from '../../../common'
import mockData from '../../../mockData/MigrateWizard.mock'
import MigrateWizard from '@/views/compute/MigrateWizard'

jest.mock('axios', () => mockAxios)
jest.mock('@/vue-app', () => ({
  vueProps: {
    $localStorage: {
      set: jest.fn((key, value) => {}),
      get: jest.fn((key) => {
        return null
      })
    }
  }
}))

let i18n
let store
let mocks
let router
let wrapper
const originalFunc = {}

router = common.createMockRouter(mockData.routes)
i18n = common.createMockI18n('en', mockData.messages)
store = common.createMockStore()
mocks = {
  $message: {
    error: jest.fn((message) => {})
  },
  $notification: {
    error: jest.fn((option) => {
      return option
    }),
    info: jest.fn((option) => {
      return option
    }),
    success: jest.fn((option) => {
      return option
    }),
    warning: jest.fn((option) => {
      return option
    })
  },
  $pollJob: jest.fn((obj) => {
    switch (obj.jobId) {
      case 'test-job-id-case-1':
        if ('successMethod' in obj) {
          obj.successMethod()
        }
        break
      case 'test-job-id-case-2':
        if ('errorMethod' in obj) {
          obj.errorMethod()
        }
        break
      case 'test-job-id-case-3':
        if ('catchMethod' in obj) {
          obj.catchMethod()
        }
        break
    }
  }),
  $notifyError: jest.fn()
}

const factory = (opts = {}) => {
  router = opts.router || router
  i18n = opts.i18n || i18n
  store = opts.store || store
  mocks = opts.mocks || mocks

  return common.createFactory(MigrateWizard, {
    router,
    i18n,
    store,
    mocks,
    props: opts.props || {},
    data: opts.data || {}
  })
}

router.push('/')

it('reads the serialized live migration plan for the selected host and VM', async () => {
  const params = { hostid: 'target', virtualmachineid: 'source' }
  const plan = { ...params, supported: true, volume: [{ id: 'root' }, { id: 'data' }] }
  mockAxios.mockResolvedValue({ getlivevmstoragemigrationplanresponse: { livemigrationplan: plan } })

  await expect(MigrateWizard.methods.readLivePlan(params)).resolves.toEqual({
    ...plan,
    volume: [{ id: 'data' }, { id: 'root' }]
  })
})

it('keeps protected source moves on their existing storage', () => {
  const vm = {
    resource: { drvmoperationrestrictions: { migrate_storage: 'PROTECTED_SOURCE_STORAGE' } },
    hasLivePlan: true,
    selectedHost: { id: 'target' }
  }
  const { protectedSourceStorage, sameHostModeAvailable, useLivePlan } = MigrateWizard.computed
  vm.protectedSourceStorage = protectedSourceStorage.call(vm)
  expect(vm.protectedSourceStorage).toBe(true)
  expect(sameHostModeAvailable.call(vm)).toBe(false)
  expect(useLivePlan.call(vm)).toBe(false)
})

it('keeps the selected same-host destination visible when preflight rejects it', () => {
  const vm = {
    sameHostStorage: true,
    useLivePlan: true,
    volumeToPoolSelection: [{ volume: 'root', pool: 'rbd', poolName: 'RBD' }],
    migrationPlan: { reason: 'SAME_HOST_DISK_OR_POOL_UNSUPPORTED', supported: false, requiresstoragemotion: true, volume: [] }
  }
  const { reviewMappings, reviewUnresolvedTarget, showSameHostMoveGuidance } = MigrateWizard.computed
  expect(showSameHostMoveGuidance.call(vm)).toBe(true)
  expect(reviewMappings.call(vm)).toEqual(vm.volumeToPoolSelection)
  expect(reviewUnresolvedTarget.call(vm)).toBe('label.vm.storage.operation.unassigned')

  vm.migrationPlan = { supported: true, volume: [{ id: 'root', targetpoolid: 'gfs2', targetpool: 'GFS2' }] }
  expect(reviewMappings.call(vm)[0].poolName).toBe('GFS2')
  expect(reviewUnresolvedTarget.call(vm)).toBe('label.vm.storage.operation.keep')
})

it('uses a volume-level format rejection to explain a blocked host migration', () => {
  const reason = 'LIVE_MIGRATION_RBD_FORMAT_CONVERSION_REQUIRED'
  const vm = { sameHostStorage: false, migrationPlan: { supported: false, volume: [{ reason }, { reason: null }] } }
  expect(MigrateWizard.computed.migrationBlockReason.call(vm)).toBe(reason)
  expect(MigrateWizard.computed.showFormatMoveGuidance.call(vm)).toBe(true)
  expect(MigrateWizard.computed.showSameHostMoveGuidance.call(vm)).toBe(false)

  vm.migrationPlan.reason = 'LIVE_MIGRATION_STRATEGY_UNAVAILABLE'
  expect(MigrateWizard.computed.migrationBlockReason.call(vm)).toBe(vm.migrationPlan.reason)
  expect(MigrateWizard.computed.showFormatMoveGuidance.call(vm)).toBe(true)
})

it('submits the selected conversion for each moved volume and omits volumes staying in place', async () => {
  const plan = {
    supported: true,
    requiresstoragemotion: true,
    volume: [
      { id: 'root', targetpoolid: 'new-pool', move: true },
      { id: 'data', targetpoolid: 'current-pool', move: false }
    ]
  }
  const vm = {
    formSubmitAllowed: true,
    useLivePlan: true,
    isUserVm: true,
    planRequest: 1,
    readLivePlan: jest.fn().mockResolvedValue(plan),
    migrationPlan: plan,
    livePlanParams: { hostid: 'target', virtualmachineid: 'source' },
    selectedHost: { id: 'target' },
    resource: { id: 'source', name: 'Test VM' },
    volumeToPoolSelection: [{ volume: 'root', pool: 'new-pool', convertsFormat: true, targetOffering: { id: 'raw-off' } }],
    requiresStorageMigration: () => true,
    migrationMappingParams: MigrateWizard.methods.migrationMappingParams,
    $t: key => key,
    $pollJob: jest.fn(),
    closeModal: jest.fn()
  }
  mockAxios.mockResolvedValue({ migratevirtualmachinewithvolumeresponse: { jobid: 'migration-job' } })
  await MigrateWizard.methods.submitForm.call(vm)
  await flushPromises()
  const params = mockAxios.mock.calls[mockAxios.mock.calls.length - 1][0].data
  expect(params.get('migrateto[0].volume')).toBe('root')
  expect(params.get('migrateto[0].convertformat')).toBe('true')
  expect(params.get('migrateto[0].diskofferingid')).toBe('raw-off')
  expect(params.get('migrateto[1].volume')).toBeNull()
})

it('searches for explicit storage placement without offering automatic migration', async () => {
  const host = { id: 'target', name: 'Compute host', suitableformigration: true, requiresStorageMotion: true }
  const vm = {
    hostRequest: 0,
    resource: { id: 'vm' },
    selectedHost: { id: -1 },
    volumeToPoolSelection: [],
    explicitStoragePlacementAvailable: true,
    migrateWithStorage: true,
    isUserVm: true,
    $store: { getters: { apis: { migrateVirtualMachineWithVolume: { params: [{ name: 'autoselect' }] } } } },
    $t: key => key
  }
  mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 1, host: [host] } })
  MigrateWizard.methods.fetchHostsForMigration.call(vm, true)
  await flushPromises()
  expect(mockAxios.mock.calls[mockAxios.mock.calls.length - 1][0].params.explicitstorageplacement).toBe(true)
  expect(vm.hosts).toEqual([host])
  expect(vm.selectedHost).toEqual({})

  vm.migrateWithStorage = false
  MigrateWizard.methods.fetchHostsForMigration.call(vm, true)
  await flushPromises()
  expect(mockAxios.mock.calls[mockAxios.mock.calls.length - 1][0].params).not.toHaveProperty('explicitstorageplacement')
  expect(vm.hosts[0].id).toBe(-1)
})

it('requires the operator to review a changed placement before submitting', async () => {
  const original = { supported: true, volume: [{ id: 'root', targetpoolid: 'first', move: true }] }
  const rechecked = { supported: true, volume: [{ id: 'root', targetpoolid: 'second', move: true }] }
  const vm = {
    formSubmitAllowed: true,
    useLivePlan: true,
    planRequest: 1,
    readLivePlan: jest.fn().mockResolvedValue(rechecked),
    migrationPlan: original,
    $t: key => key
  }
  mockAxios.mockClear()
  await MigrateWizard.methods.submitForm.call(vm)
  expect(mockAxios).not.toHaveBeenCalled()
  expect(vm.planError).toBe('message.live.migration.changed')
  expect(vm.migrationPlan).toEqual(rechecked)
})

describe('Views > compute > MigrateWizard.vue', () => {
  beforeEach(() => {
    jest.clearAllMocks()
    jest.spyOn(console, 'warn').mockImplementation(() => {})

    if (!wrapper) {
      mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
      wrapper = factory({
        props: { resource: {} }
      })
    }

    wrapper.vm.hostLookupError = ''
    wrapper.vm.volumeLookupError = ''
    if (i18n.global.locale !== 'en') i18n.global.locale = 'en'
  })

  afterEach(() => {
    if (wrapper) {
      wrapper.vm.searchQuery = ''
      wrapper.vm.page = 1
      wrapper.vm.pageSize = 10
      wrapper.vm.selectedHost = {}
    }

    if (Object.keys(originalFunc).length > 0) {
      Object.keys(originalFunc).forEach(key => {
        switch (key) {
          case 'fetchHostsForMigration':
            wrapper.vm.fetchHostsForMigration = originalFunc[key]
            break
          default:
            break
        }
      })
    }
  })

  describe('Methods', () => {
    describe('fetchHostsForMigration()', () => {
      it('API should be called with resource is empty and searchQuery is empty', async (done) => {
        await mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
        await wrapper.setProps({ resource: {} })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'GET',
          preserveOnFailure: true,
          params: {
            command: 'findHostsForMigration',
            virtualmachineid: undefined,
            keyword: '',
            page: 1,
            pagesize: 10,
            response: 'json'
          }
        })
        done()
      })

      it('API should be called with resource.id is empty and searchQuery is empty', async (done) => {
        await mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
        await wrapper.setProps({ resource: { id: null } })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'GET',
          preserveOnFailure: true,
          params: {
            command: 'findHostsForMigration',
            virtualmachineid: null,
            keyword: '',
            page: 1,
            pagesize: 10,
            response: 'json'
          }
        })
        done()
      })

      it('API should be called with resource.id is not empty and searchQuery is empty', async (done) => {
        await mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
        await wrapper.setProps({ resource: { id: 'test-id-value' } })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'GET',
          preserveOnFailure: true,
          params: {
            command: 'findHostsForMigration',
            virtualmachineid: 'test-id-value',
            keyword: '',
            page: 1,
            pagesize: 10,
            response: 'json'
          }
        })
        done()
      })

      it('API should be called with resource.id is not empty and searchQuery is not empty', async (done) => {
        await mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
        await wrapper.setProps({ resource: { id: 'test-id-value' } })
        await wrapper.setData({ searchQuery: 'test-query-value' })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'GET',
          preserveOnFailure: true,
          params: {
            command: 'findHostsForMigration',
            virtualmachineid: 'test-id-value',
            keyword: 'test-query-value',
            page: 1,
            pagesize: 10,
            response: 'json'
          }
        })
        done()
      })

      it('API should be called with params assign by resource, searchQuery, page, pageSize', async (done) => {
        await mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
        await wrapper.setProps({ resource: { id: 'test-id-value' } })
        await wrapper.setData({
          searchQuery: 'test-query-value',
          page: 2,
          pageSize: 20
        })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'GET',
          preserveOnFailure: true,
          params: {
            command: 'findHostsForMigration',
            virtualmachineid: 'test-id-value',
            keyword: 'test-query-value',
            page: 1,
            pagesize: 20,
            response: 'json'
          }
        })
        done()
      })

      it('check hosts, totalCount when api is called with response result is empty', async (done) => {
        await mockAxios.mockResolvedValue({ findhostsformigrationresponse: { count: 0, host: [] } })
        await wrapper.setProps({ resource: {} })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(wrapper.vm.hosts).toEqual([])
        expect(wrapper.vm.totalCount).toEqual(0)
        done()
      })

      it('check hosts, totalCount when api is called with response result is empty', async (done) => {
        await mockAxios.mockResolvedValue({
          findhostsformigrationresponse: {
            count: 1,
            host: [{
              id: 'test-host-id',
              name: 'test-host-name',
              suitability: 'test-host-suitability',
              cpuused: 'test-host-cpuused',
              memused: 'test-host-memused',
              select: 'test-host-select'
            }]
          }
        })
        await wrapper.setProps({ resource: {} })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(wrapper.vm.hosts).toEqual([{
          id: 'test-host-id',
          name: 'test-host-name',
          suitability: 'test-host-suitability',
          cpuused: 'test-host-cpuused',
          memused: 'test-host-memused',
          select: 'test-host-select'
        }])
        expect(wrapper.vm.totalCount).toEqual(1)
        done()
      })

      it('shows the vTPM eligibility reason instead of HTTP 431', async () => {
        const errortext = 'vTPM: source requires TPM 2.0 and encrypted KVM migration support'
        mockAxios.mockRejectedValue({ message: 'Request failed with status code 431', response: { data: { findhostsformigrationresponse: { errortext } } } })
        await wrapper.setProps({ resource: {} })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()
        expect(wrapper.vm.hostLookupError).toBe(errortext)
        expect(wrapper.emitted('close-action')).toBeUndefined()
      })

      it('shows an inline host lookup error and keeps the dialog open', async (done) => {
        const mockError = 'Error: throw error message'

        await mockAxios.mockRejectedValue(mockError)
        await wrapper.setProps({ resource: {} })
        await wrapper.vm.fetchHostsForMigration()
        await flushPromises()

        expect(wrapper.vm.hostLookupError).toBe(i18n.global.t('message.vm.storage.operation.lookup.failed'))
        expect(wrapper.emitted('close-action')).toBeUndefined()
        done()
      })
    })

    describe('submitForm()', () => {
      it('API should be called with selectedHost.requiresStorageMotion is true', async (done) => {
        const mockData = {
          migratevirtualmachineresponse: {
            jobid: 'test-job-id'
          },
          queryasyncjobresultresponse: {
            jobstatus: 1,
            jobresult: {
              name: 'test-name-value'
            }
          }
        }

        await router.push({ name: 'testRouter1' })
        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: true,
            id: 'test-host-id',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'POST',
          preserveOnFailure: true,
          data: common.createDataParams({
            command: 'migrateVirtualMachineWithVolume',
            response: 'json',
            hostid: 'test-host-id',
            virtualmachineid: 'test-resource-id'
          })
        })
        done()
      })

      it('API should be called with selectedHost.requiresStorageMotion is false', async (done) => {
        const mockData = {
          migratevirtualmachineresponse: {
            jobid: 'test-job-id'
          },
          queryasyncjobresultresponse: {
            jobstatus: 1,
            jobresult: {
              name: 'test-name-value'
            }
          }
        }

        await router.push({ name: 'testRouter2' })
        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: false,
            id: 'test-host-id',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'POST',
          preserveOnFailure: true,
          data: common.createDataParams({
            command: 'migrateVirtualMachine',
            response: 'json',
            hostid: 'test-host-id',
            virtualmachineid: 'test-resource-id'
          })
        })
        done()
      })

      it('API should be called with $route.meta.name not equals `vm`', async (done) => {
        const mockData = {
          migratesystemvmresponse: {
            jobid: 'test-job-id'
          },
          queryasyncjobresultresponse: {
            jobstatus: 1,
            jobresult: {
              name: 'test-name-value'
            }
          }
        }

        await router.push({ name: 'testRouter3' })
        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: false,
            id: 'test-host-id',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mockAxios).toHaveBeenCalled()
        expect(mockAxios).toHaveBeenLastCalledWith({
          url: '/',
          method: 'POST',
          preserveOnFailure: true,
          data: common.createDataParams({
            command: 'migrateSystemVm',
            response: 'json',
            hostid: 'test-host-id',
            virtualmachineid: 'test-resource-id'
          })
        })
        done()
      })

      it('$pollJob have successMethod() should be called with requiresStorageMotion is true', async (done) => {
        const mockData = {
          migratevirtualmachinewithvolumeresponse: {
            jobid: 'test-job-id-case-1'
          },
          queryasyncjobresultresponse: {
            jobstatus: 1,
            jobresult: {
              name: 'test-name-value'
            }
          }
        }

        await router.push({ name: 'testRouter4' })
        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: true,
            id: 'test-host-id',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mocks.$pollJob).toHaveBeenCalled()
        expect(wrapper.emitted()['close-action'][0]).toEqual([])
        done()
      })

      it('$pollJob have successMethod() should be called with requiresStorageMotion is false', async (done) => {
        const mockData = {
          migratevirtualmachineresponse: {
            jobid: 'test-job-id-case-2'
          },
          queryasyncjobresultresponse: {
            jobstatus: 1,
            jobresult: {
              name: 'test-name-value'
            }
          }
        }

        await router.push({ name: 'testRouter5' })
        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: false,
            id: 'test-host-id',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mocks.$pollJob).toHaveBeenCalled()
        expect(wrapper.emitted()['close-action'][0]).toEqual([])
        done()
      })

      it('$pollJob have errorMethod() should be called', async (done) => {
        const mockData = {
          migratevirtualmachinewithvolumeresponse: {
            jobid: 'test-job-id-case-3'
          },
          queryasyncjobresultresponse: {
            jobstatus: 2,
            jobresult: {
              errortext: 'test-error-message'
            }
          }
        }

        await router.push({ name: 'testRouter6' })
        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id-err',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: true,
            id: 'test-host-id-err',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mocks.$pollJob).toHaveBeenCalled()
        expect(wrapper.emitted()['close-action'][0]).toEqual([])
        done()
      })

      it('$pollJob have catchMethod() should be called', async (done) => {
        const mockData = {
          migratevirtualmachinewithvolumeresponse: {
            jobid: 'test-job-id-case-4'
          }
        }

        await mockAxios.mockResolvedValue(mockData)
        await wrapper.setProps({
          resource: {
            id: 'test-resource-id-catch',
            name: 'test-resource-name'
          }
        })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: true,
            id: 'test-host-id-catch',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mocks.$pollJob).toHaveBeenCalled()
        expect(wrapper.emitted()['close-action'][0]).toEqual([])
        done()
      })

      it('$message.error should be called when api is called with throw error', async (done) => {
        const mockError = { message: 'Error: throw error message' }

        await mockAxios.mockRejectedValue(mockError)
        await wrapper.setProps({ resource: {} })
        await wrapper.setData({
          selectedHost: {
            requiresStorageMotion: true,
            id: 'test-host-id-no-res',
            name: 'test-host-name'
          }
        })
        await wrapper.vm.submitForm()
        await flushPromises()

        expect(mocks.$notification.error).toHaveBeenCalled()
        expect(mocks.$notification.error).toHaveBeenCalledWith({
          message: i18n.global.t('message.request.failed'),
          description: 'Error: throw error message',
          duration: 0
        })
        done()
      })
    })

    describe('handleChangePage()', () => {
      it('check page, pageSize and fetchHostsForMigration() when handleChangePage() is called', async (done) => {
        originalFunc.fetchHostsForMigration = wrapper.vm.fetchHostsForMigration
        wrapper.vm.fetchHostsForMigration = jest.fn()

        const fetchHostsForMigration = jest.spyOn(wrapper.vm, 'fetchHostsForMigration').mockImplementation(() => {})
        await wrapper.setProps({ resource: {} })
        await wrapper.setData({
          page: 1,
          pageSize: 10
        })
        await wrapper.vm.handleChangePage(2, 20)
        await flushPromises()

        expect(wrapper.vm.page).toEqual(2)
        expect(wrapper.vm.pageSize).toEqual(20)
        expect(fetchHostsForMigration).toBeCalled()
        done()
      })
    })

    describe('handleChangePageSize()', () => {
      it('check page, pageSize and fetchHostsForMigration() when handleChangePageSize() is called', async (done) => {
        originalFunc.fetchHostsForMigration = wrapper.vm.fetchHostsForMigration
        wrapper.vm.fetchHostsForMigration = jest.fn()

        const fetchHostsForMigration = jest.spyOn(wrapper.vm, 'fetchHostsForMigration').mockImplementation(() => {})
        await wrapper.setProps({ resource: {} })
        await wrapper.setData({
          page: 1,
          pageSize: 10
        })
        await wrapper.vm.handleChangePage(2, 20)
        await flushPromises()

        expect(wrapper.vm.page).toEqual(2)
        expect(wrapper.vm.pageSize).toEqual(20)
        expect(fetchHostsForMigration).toBeCalled()
        done()
      })
    })
  })
})

it('keeps a selected offering for same-format storage changes', () => {
  const params = MigrateWizard.methods.migrationMappingParams([
    { volume: 'root', pool: 'local', convertsFormat: false, targetOffering: { id: 'local-off' } },
    { volume: 'data', pool: 'shared' }
  ])
  expect(params['migrateto[0].diskofferingid']).toBe('local-off')
  expect(params['migrateto[0].convertformat']).toBe(true)
  expect(params['migrateto[1].diskofferingid']).toBeUndefined()
})

it('explains CPU compatibility across clusters without relying on duplicate cluster names', () => {
  const ctx = { useLivePlan: true, resource: { clusterid: 'a', clustername: 'same' }, selectedHost: { clusterid: 'b', clustername: 'same' } }
  const warn = () => MigrateWizard.computed.crossClusterPlacement.call(ctx)
  expect(warn()).toBe(true)
  ctx.selectedHost.clusterid = 'a'
  expect(warn()).toBe(false)
  ctx.selectedHost = { clustername: 'other' }
  expect(warn()).toBe(true)
  ctx.resource = { hostid: 'src' }
  ctx.selectedHost = { clusterid: 'b' }
  expect(warn()).toBe(true)
  ctx.sourceHost = { id: 'src', clusterid: 'b' }
  expect(warn()).toBe(false)
  ctx.sourceHost.id = 'stale'
  expect(warn()).toBe(true)
  ctx.sameHostStorage = true
  expect(warn()).toBe(false)
})
