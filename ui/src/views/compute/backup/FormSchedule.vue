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

<template>
  <a-spin :spinning="loading" class="backup-schedule-form">
    <div class="form-layout">
      <label>
        {{ $t('label.header.backup.schedule') }}
      </label>
      <div class="form" v-ctrl-enter="handleSubmit">
        <a-alert v-if="resource.backupblockedreason" type="warning" show-icon :message="$t('message.backup.snapshot.backup.blocked')" style="margin-bottom: 16px" />
      <a-form
          :ref="formRef"
          :model="form"
          :rules="rules"
          layout="vertical"
          @finish="handleSubmit">
          <a-row :gutter="12">
            <a-col :md="24" :lg="24">
              <a-form-item :label="$t('label.intervaltype')" ref="intervaltype" name="intervaltype">
                <a-radio-group
                  v-model:value="form.intervaltype"
                  button-style="solid"
                  @change="handleChangeIntervalType">
                  <a-radio-button value="hourly" :disabled="isIntervalDisabled('hourly')">
                    {{ $t('label.hourly') }}
                  </a-radio-button>
                  <a-radio-button value="daily" :disabled="isIntervalDisabled('daily')">
                    {{ $t('label.daily') }}
                  </a-radio-button>
                  <a-radio-button value="weekly" :disabled="isIntervalDisabled('weekly')">
                    {{ $t('label.weekly') }}
                  </a-radio-button>
                  <a-radio-button value="monthly" :disabled="isIntervalDisabled('monthly')">
                    {{ $t('label.monthly') }}
                  </a-radio-button>
                </a-radio-group>
              </a-form-item>
            </a-col>
            <a-col :md="24" :lg="12" v-if="form.intervaltype==='hourly'">
              <a-form-item :label="$t('label.time')" ref="time" name="time">
                <a-input-number
                  style="width: 100%"
                  :disabled="isIntervalDisabled(form.intervaltype)"
                  v-model:value="form.time"
                  :placeholder="$t('label.minute.past.hour')"
                  :min="1"
                  :max="59"
                  v-focus="true" />
              </a-form-item>
            </a-col>
            <a-col :md="24" :lg="12" v-if="['daily', 'weekly', 'monthly'].includes(form.intervaltype)">
              <a-form-item
                class="custom-time-select"
                :label="$t('label.time')"
                ref="timeSelect"
                name="timeSelect">
                <a-time-picker
                  use12Hours
                  format="h:mm A"
                  :disabled="isIntervalDisabled(form.intervaltype)"
                  v-model:value="form.timeSelect"
                  style="width: 100%;" />
              </a-form-item>
            </a-col>
            <a-col :md="24" :lg="12" v-if="form.intervaltype==='weekly'">
              <a-form-item :label="$t('label.day.of.week')" ref="day-of-week" name="day-of-week">
                <a-select
                  v-model:value="form['day-of-week']"
                  showSearch
                  :disabled="isIntervalDisabled(form.intervaltype)"
                  optionFilterProp="label"
                  :filterOption="(input, option) => {
                    return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                  }" >
                  <a-select-option v-for="(opt, optIndex) in dayOfWeek" :key="optIndex" :label="opt.name || opt.description">
                    {{ opt.name || opt.description }}
                  </a-select-option>
                </a-select>
              </a-form-item>
            </a-col>
            <a-col :md="24" :lg="12" v-if="form.intervaltype==='monthly'">
              <a-form-item :label="$t('label.day.of.month')" ref="day-of-month" name="day-of-month">
                <a-select
                  v-model:value="form['day-of-month']"
                  showSearch
                  :disabled="isIntervalDisabled(form.intervaltype)"
                  optionFilterProp="label"
                  :filterOption="(input, option) => {
                    return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                  }">
                  <a-select-option v-for="opt in dayOfMonth" :key="opt.name" :label="opt.name || opt.description">
                    {{ opt.name }}
                  </a-select-option>
                </a-select>
              </a-form-item>
            </a-col>
            <a-col :md="24" :lg="12" v-if="backupProvider && !externalRetentionManaged">
              <a-form-item :label="$t('label.keep')" name="maxbackups" ref="maxbackups">
                <a-tooltip
                  placement="right"
                  :title="$t('label.maxbackups.to.retain')">
                  <a-input-number
                    style="width: 100%"
                    v-model:value="form.maxbackups"
                    :min="0" />
                </a-tooltip>
              </a-form-item>
              <a-alert
                v-if="backupChainRetentionMessage"
                class="backup-chain-retention-info"
                type="info"
                show-icon
                :message="backupChainRetentionMessage" />
            </a-col>
            <a-col :md="24" :lg="24">
              <a-form-item :label="$t('label.timezone')" ref="timezone" name="timezone">
                <a-select
                  showSearch
                  v-model:value="form.timezone"
                  optionFilterProp="label"
                  :filterOption="(input, option) => {
                    return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                  }"
                  :loading="fetching">
                  <a-select-option v-for="opt in timeZoneMap" :key="opt.id" :label="opt.name || opt.description">
                    {{ opt.name || opt.description }}
                  </a-select-option>
                </a-select>
              </a-form-item>
            </a-col>
            <a-col :md="24" :lg="12">
              <a-form-item v-if="isQuiesceVmSupported" name="quiescevm" ref="quiescevm">
                <a-switch v-model:checked="form.quiescevm"/>
                <template #label>
                  <tooltip-label :title="$t('label.quiescevm')" :tooltip="quiesceVmTooltip"/>
                </template>
              </a-form-item>
              <a-form-item v-if="backupProvider === 'kboss'" name="isolated" ref="isolated">
                <template #label>
                  <tooltip-label
                    :title="$t('label.isolated')"
                    :tooltip="apiParams.isolated?.description"
                  />
                </template>
                <a-switch v-model:checked="form.isolated" />
              </a-form-item>
            </a-col>
          </a-row>
          <div :span="24" class="action-button">
            <a-button
              :loading="actionLoading"
              @click="closeAction">
              {{ $t('label.cancel') }}
            </a-button>
            <a-button
              :loading="actionLoading"
              ref="submit"
              :disabled="!!resource.backupblockedreason"
              type="primary"
              htmlType="submit">
              {{ $t('label.ok') }}
            </a-button>
          </div>
        </a-form>
      </div>
    </div>
  </a-spin>
</template>

<script>
import { ref, reactive, toRaw } from 'vue'
import { getAPI, postAPI } from '@/api'
import { timeZone } from '@/utils/timezone'
import { mixinForm } from '@/utils/mixin'
import debounce from 'lodash/debounce'
import dayjs from 'dayjs'
import TooltipLabel from '@/components/widgets/TooltipLabel'
import { isExternalRetentionManaged } from '@/utils/backupOfferingOptions'

export default {
  name: 'FormSchedule',
  mixins: [mixinForm],
  components: {
    TooltipLabel
  },
  props: {
    loading: {
      type: Boolean,
      default: false
    },
    dataSource: {
      type: Array,
      required: true
    },
    resource: {
      type: Object,
      required: true
    },
    submitFn: {
      type: Function,
      default: null
    },
    editingSchedule: {
      type: Object,
      default: null
    }
  },
  data () {
    this.fetchTimeZone = debounce(this.fetchTimeZone, 800)

    return {
      dayOfWeek: [],
      dayOfMonth: [],
      timeZoneMap: [],
      fetching: false,
      backupProvider: null,
      kvmIncrementalBackupEnabled: false,
      backupChainSize: null,
      actionLoading: false,
      listDayOfWeek: ['sunday', 'monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday']
    }
  },
  beforeCreate () {
    this.apiParams = this.$getApiParams('createBackupSchedule')
  },
  created () {
    this.initForm()
    this.applyEditingSchedule()
    this.fetchTimeZone()
    this.fetchBackupOffering()
    this.fetchBackupChainConfiguration()
  },
  mounted () {
    if (this.form.intervaltype && this.isIntervalDisabled(this.form.intervaltype)) {
      const nextAvailable = this.getNextAvailableIntervalType(this.form.intervaltype)
      if (nextAvailable) {
        this.form.intervaltype = nextAvailable
        this.handleChangeIntervalType()
      }
    }
  },
  watch: {
    dataSource: {
      handler () {
        if (this.form.intervaltype && this.getNextAvailableIntervalType && this.isIntervalDisabled(this.form.intervaltype)) {
          const nextAvailable = this.getNextAvailableIntervalType(this.form.intervaltype)
          if (nextAvailable) {
            this.form.intervaltype = nextAvailable
            this.handleChangeIntervalType()
          }
        }
      },
      deep: true
    },
    editingSchedule () {
      this.applyEditingSchedule()
    },
    'form.intervaltype' (newVal) {
      if (newVal && this.getNextAvailableIntervalType && this.isIntervalDisabled(newVal)) {
        const nextAvailable = this.getNextAvailableIntervalType(newVal)
        if (nextAvailable) {
          this.form.intervaltype = nextAvailable
          this.handleChangeIntervalType()
        }
      }
    },
    'resource.id': {
      immediate: true,
      handler () {
        this.reinitializeForm()
      }
    }
  },
  inject: ['refreshSchedule', 'closeSchedule'],
  computed: {
    externalRetentionManaged () {
      return isExternalRetentionManaged(this.backupProvider)
    },
    isVeeamSchedule () {
      return this.backupProvider === 'ablestack-veeam'
    },
    isQuiesceVmSupported () {
      return this.$isBackupProviderSupportsQuiesceVm(this.backupProvider)
    },
    quiesceVmTooltip () {
      return ['ablestack-commvault', 'ablestack-netbackup', 'ablestack-veeam'].includes(this.backupProvider)
        ? this.$t('message.backup.volume.quiesce')
        : this.apiParams.quiescevm.description
    },
    backupChainRetentionMessage () {
      if (this.externalRetentionManaged) return null
      const maxBackups = Number(this.form.maxbackups)
      if (!Number.isFinite(maxBackups) || maxBackups <= 0) {
        return null
      }

      if (!this.kvmIncrementalBackupEnabled) {
        return this.$t('message.backup.retention.info').replace(/%x/g, maxBackups)
      }

      if (!this.backupChainSize) {
        return null
      }

      const chainSize = Number(this.backupChainSize)
      if (!Number.isFinite(chainSize) || chainSize <= 0) {
        return null
      }

      return this.$t('message.backup.chain.retention.info')
        .replace('%x', chainSize)
        .replace('%y', maxBackups)
    }
  },
  methods: {
    initForm () {
      this.formRef = ref()
      this.form = reactive({
        intervaltype: 'hourly',
        time: null,
        timeSelect: null,
        'day-of-week': null,
        'day-of-month': null,
        maxbackups: null,
        timezone: null,
        quiescevm: false,
        isolated: false
      })
      this.rules = {
        time: [{ type: 'number', required: true, message: this.$t('message.error.required.input') }],
        timeSelect: [{ type: 'object', required: true, message: this.$t('message.error.time') }],
        'day-of-week': [{ type: 'number', required: true, message: `${this.$t('message.error.select')}` }],
        'day-of-month': [{ required: true, message: `${this.$t('message.error.select')}` }],
        timezone: [{ required: true, message: `${this.$t('message.error.select')}` }]
      }
    },
    reinitializeForm () {
      this.dayOfWeek = []
      this.dayOfMonth = []
      this.backupProvider = null
      this.kvmIncrementalBackupEnabled = false
      this.backupChainSize = null

      this.form = {
        intervaltype: 'hourly',
        time: null,
        timeSelect: null,
        'day-of-week': null,
        'day-of-month': null,
        maxbackups: null,
        timezone: null,
        quiescevm: false,
        isolated: false
      }
      this.applyEditingSchedule()

      if (this.formRef && this.formRef.value && this.formRef.value.clearValidate) {
        this.formRef.value.clearValidate()
      }

      this.fetchBackupOffering()
      this.fetchBackupChainConfiguration()
    },
    applyEditingSchedule () {
      const schedule = this.editingSchedule
      if (!schedule || !this.form) return
      const intervaltype = schedule.intervaltype.toLowerCase()
      const parts = String(schedule.schedule).split(':')
      this.form.intervaltype = intervaltype
      this.form.time = intervaltype === 'hourly' ? Number(parts[0]) : null
      this.form.timeSelect = intervaltype === 'hourly'
        ? null
        : dayjs().hour(Number(parts[1])).minute(Number(parts[0])).second(0)
      this.form['day-of-week'] = intervaltype === 'weekly' ? Number(parts[2]) - 1 : null
      this.form['day-of-month'] = intervaltype === 'monthly' ? Number(parts[2]) : null
      this.form.maxbackups = schedule.maxbackups
      this.form.timezone = schedule.timezone
      this.form.quiescevm = !!schedule.quiescevm
      this.form.isolated = !!schedule.isolated
      this.handleChangeIntervalType()
    },
    fetchBackupChainConfiguration () {
      if (!('listConfigurations' in this.$store.getters.apis)) {
        return
      }

      const incrementalBackupParams = {
        name: 'kvm.incremental.backup'
      }
      const clusterId = this.resource?.clusterid
      if (clusterId) {
        incrementalBackupParams.clusterid = clusterId
      }
      const backupChainSizeParams = {
        name: 'kvm.backup.chain.size'
      }

      Promise.all([
        getAPI('listConfigurations', incrementalBackupParams),
        getAPI('listConfigurations', backupChainSizeParams)
      ]).then(([incrementalBackupResponse, backupChainSizeResponse]) => {
        const incrementalBackupValue = incrementalBackupResponse?.listconfigurationsresponse?.configuration?.[0]?.value
        const backupChainSizeValue = backupChainSizeResponse?.listconfigurationsresponse?.configuration?.[0]?.value
        this.kvmIncrementalBackupEnabled = String(incrementalBackupValue).toLowerCase() === 'true'
        this.backupChainSize = backupChainSizeValue
      }).catch(error => {
        this.$notifyError(error)
      })
    },
    fetchBackupOffering () {
      if (this.resource.backupoffering) {
        this.backupProvider = this.resource.backupoffering.provider
        return
      }
      getAPI('listBackupOfferings', { id: this.resource.backupofferingid }).then(json => {
        if (json.listbackupofferingsresponse && json.listbackupofferingsresponse.backupoffering) {
          const backupoffering = json.listbackupofferingsresponse.backupoffering[0]
          this.backupProvider = backupoffering.provider
        }
      }).catch(error => {
        this.$notifyError(error)
      })
    },
    fetchTimeZone (value) {
      this.timeZoneMap = []
      this.fetching = true

      timeZone(value).then(json => {
        this.timeZoneMap = json
        this.fetching = false
      })
    },
    fetchDayOfWeek () {
      this.dayOfWeek = []

      for (const index in this.listDayOfWeek) {
        const dayName = this.listDayOfWeek[index]
        this.dayOfWeek.push({
          id: dayName,
          name: this.$t('label.' + dayName)
        })
      }
    },
    fetchDayOfMonth () {
      this.dayOfMonth = []
      const maxDayOfMonth = 28
      for (let num = 1; num <= maxDayOfMonth; num++) {
        this.dayOfMonth.push({
          id: num,
          name: num
        })
      }
    },
    handleChangeIntervalType () {
      if (this.form.intervaltype === 'weekly') {
        this.fetchDayOfWeek()
      } else if (this.form.intervaltype === 'monthly') {
        this.fetchDayOfMonth()
      }
    },
    getNextAvailableIntervalType (currentIntervalType) {
      const intervalTypes = ['hourly', 'daily', 'weekly', 'monthly']
      const currentIndex = intervalTypes.indexOf(currentIntervalType ? currentIntervalType.toLowerCase() : '')
      const startIndex = currentIndex >= 0 ? currentIndex : -1

      for (let i = 1; i <= intervalTypes.length; i++) {
        const nextIndex = (startIndex + i) % intervalTypes.length
        const nextIntervalType = intervalTypes[nextIndex]

        if (!this.isIntervalDisabled(nextIntervalType)) {
          return nextIntervalType
        }
      }
      return null
    },
    isIntervalDisabled (intervalType) {
      intervalType = intervalType.toUpperCase()
      if (this.editingSchedule) {
        return this.editingSchedule.intervaltype !== intervalType
      }
      if (this.dataSource?.length === 0) {
        return false
      }
      const dataSource = this.dataSource.filter(item => item.intervaltype === intervalType)
      if (dataSource && dataSource.length > 0) {
        return true
      }
      return false
    },
    handleSubmit (e) {
      if (this.resource.backupblockedreason) return
      if (this.actionLoading) return
      this.formRef.value.validate().then(() => {
        const formRaw = toRaw(this.form)
        const values = this.handleRemoveFields(formRaw)
        const params = {}
        params.virtualmachineid = this.resource.id
        params.intervaltype = values.intervaltype.toUpperCase()
        if (!this.externalRetentionManaged) {
          params.maxbackups = formRaw.maxbackups
        }
        params.timezone = values.timezone
        if (this.isQuiesceVmSupported) {
          params.quiescevm = !!values.quiescevm
        }
        if (this.backupProvider === 'kboss') {
          params.isolated = !!values.isolated
        }
        switch (values.intervaltype) {
          case 'hourly':
            params.schedule = values.time
            break
          case 'daily':
            params.schedule = values.timeSelect.format('mm:HH')
            break
          case 'weekly':
            params.schedule = [values.timeSelect.format('mm:HH'), (values['day-of-week'] + 1)].join(':')
            break
          case 'monthly':
            params.schedule = [values.timeSelect.format('mm:HH'), values['day-of-month']].join(':')
            break
        }
        if (this.submitFn) {
          this.submitFn(params)
          this.resetForm()
          return
        }
        this.actionLoading = true
        postAPI(this.editingSchedule ? 'updateBackupSchedule' : 'createBackupSchedule', params).then(json => {
          this.$notification.success({
            message: this.$t('label.scheduled.backups'),
            description: this.$t('message.success.config.backup.schedule')
          })
          this.refreshSchedule()
          this.closeSchedule()
          this.resetForm()
        }).catch(error => {
          this.$notifyError(error)
        }).finally(() => {
          this.actionLoading = false
        })
      }).catch(error => {
        this.formRef.value.scrollToField(error.errorFields[0].name)
      })
    },
    resetForm () {
      this.form = {
        intervaltype: 'hourly',
        time: null,
        timeSelect: null,
        'day-of-week': null,
        'day-of-month': null,
        maxbackups: null,
        timezone: null,
        quiescevm: false,
        isolated: false
      }
      this.dayOfWeek = []
      this.dayOfMonth = []

      if (this.formRef && this.formRef.value && this.formRef.value.clearValidate) {
        this.formRef.value.clearValidate()
      }
    },
    closeAction () {
      this.closeSchedule()
    }
  }
}
</script>

<style scoped lang="less">
.form-layout {
  .ant-tag {
    margin-bottom: 10px;
  }

  :deep(.custom-time-select) .ant-time-picker {
    width: 100%;
  }

  :deep(.ant-divider-horizontal) {
    margin-top: 0;
  }
}

.form {
  margin: 10px 0;
}

.backup-chain-retention-info {
  margin-top: 8px;
}
</style>
