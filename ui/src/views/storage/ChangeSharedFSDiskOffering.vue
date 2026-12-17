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
  <div class="form-layout">
    <a-spin :spinning="loadingOfferings || submitting">
      <a-form v-if="offeringOptions.length" layout="vertical" @submit="submit">
        <a-form-item :label="$t('label.diskofferingid')" required>
          <a-select
            v-model:value="offeringId"
            :options="offeringOptions"
            :placeholder="$t('label.diskofferingid')"
            option-filter-prop="label"
            show-search
            @change="resetCustomValues" />
        </a-form-item>
        <a-form-item v-if="selectedOffering?.iscustomized" :label="$t('label.sizegb')" required>
          <a-input-number v-model:value="size" :min="minimumSize" :precision="0" />
        </a-form-item>
        <template v-if="selectedOffering?.iscustomizediops">
          <a-form-item :label="$t('label.miniops')">
            <a-input-number v-model:value="minIops" :min="1" :precision="0" />
          </a-form-item>
          <a-form-item :label="$t('label.maxiops')">
            <a-input-number v-model:value="maxIops" :min="minIops || 1" :precision="0" />
          </a-form-item>
        </template>
        <div class="action-button">
          <a-button @click="$emit('close-action')">{{ $t('label.cancel') }}</a-button>
          <a-button html-type="submit" type="primary" :disabled="!canSubmit">{{ $t('label.ok') }}</a-button>
        </div>
      </a-form>
      <template v-else>
        <a-alert
          v-if="!loadingOfferings && !loadError"
          :message="$t('label.no.matching.offering')"
          type="info"
          show-icon />
        <div class="action-button">
          <a-button @click="$emit('close-action')">{{ $t('label.close') }}</a-button>
        </div>
      </template>
    </a-spin>
  </div>
</template>

<script>
import { api, postAPI } from '@/api'

export default {
  name: 'ChangeSharedFSDiskOffering',
  props: {
    resource: {
      type: Object,
      required: true
    }
  },
  emits: ['close-action'],
  data () {
    return {
      offerings: [],
      offeringId: null,
      size: null,
      minIops: null,
      maxIops: null,
      loadingOfferings: true,
      loadError: false,
      submitting: false
    }
  },
  computed: {
    selectedOffering () {
      return this.offerings.find(offering => offering.id === this.offeringId)
    },
    offeringOptions () {
      return this.offerings.map(offering => ({
        label: offering.displaytext || offering.name,
        value: offering.id
      }))
    },
    currentSizeGiB () {
      return Math.ceil(this.resource.size / (1024 ** 3)) || null
    },
    minimumSize () {
      return this.currentSizeGiB || 1
    },
    canSubmit () {
      return !this.loadingOfferings && !this.submitting && !!this.selectedOffering &&
        (!this.selectedOffering.iscustomized || (Number.isInteger(this.size) && this.size >= this.minimumSize)) &&
        (!this.selectedOffering.iscustomizediops ||
          ((this.minIops == null && this.maxIops == null) ||
            (Number.isInteger(this.minIops) && Number.isInteger(this.maxIops) && this.minIops > 0 && this.maxIops >= this.minIops)))
    }
  },
  async created () {
    try {
      if (!this.resource.volumeid) return
      const params = { zoneid: this.resource.zoneid, volumeid: this.resource.volumeid, listall: true }
      if (this.resource.projectid) {
        params.projectid = this.resource.projectid
      } else if (this.resource.account && this.resource.domainid) {
        params.account = this.resource.account
        params.domainid = this.resource.domainid
      }
      const response = await api('listDiskOfferings', params)
      this.offerings = (response.listdiskofferingsresponse?.diskoffering || []).filter(offering =>
        offering.id !== this.resource.diskofferingid &&
        (offering.iscustomized || offering.disksize >= this.minimumSize))
    } catch (error) {
      this.loadError = true
      this.$notifyError(error)
    } finally {
      this.loadingOfferings = false
    }
  },
  methods: {
    resetCustomValues () {
      this.size = this.currentSizeGiB
      this.minIops = null
      this.maxIops = null
    },
    async submit () {
      if (!this.canSubmit) return
      const params = { id: this.resource.id, diskofferingid: this.offeringId }
      if (this.selectedOffering.iscustomized) {
        params.size = this.size
      }
      if (this.selectedOffering.iscustomizediops && this.minIops != null) {
        params.miniops = this.minIops
        params.maxiops = this.maxIops
      }
      this.submitting = true
      try {
        const response = await postAPI('changeSharedFileSystemDiskOffering', params)
        this.$pollJob({
          jobId: response.changesharedfilesystemdiskofferingresponse.jobid,
          title: this.$t('label.change.disk.offering'),
          description: this.resource.name,
          successMessage: this.$t('message.change.offering.for.volume'),
          errorMessage: this.$t('message.change.disk.offering.sharedfs.failed'),
          loadingMessage: this.$t('message.change.disk.offering.sharedfs.processing'),
          catchMessage: this.$t('error.fetching.async.job.result')
        })
        this.$emit('close-action')
      } catch (error) {
        this.$notifyError(error)
      } finally {
        this.submitting = false
      }
    }
  }
}
</script>

<style lang="scss" scoped>
.form-layout {
  width: 85vw;

  @media (min-width: 1000px) {
    width: 35vw;
  }
}
</style>
