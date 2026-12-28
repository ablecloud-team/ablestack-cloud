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
      <a-form v-if="offeringOptions.length" layout="vertical" novalidate @submit="submit">
        <a-form-item :label="$t('label.diskofferingid')" required>
          <a-select
            v-model:value="offeringId"
            :options="offeringOptions"
            :placeholder="$t('label.diskofferingid')"
            option-filter-prop="label"
            show-search
            @change="resetCustomValues" />
        </a-form-item>
        <a-form-item
          v-if="selectedOffering?.iscustomized"
          :label="$t('label.sizegb')"
          :validate-status="sizeFeedback ? 'error' : undefined"
          :help="sizeFeedback || undefined"
          required>
          <a-input
            v-model:value="size"
            class="disk-size-input"
            type="number"
            :min="minimumSize"
            :step="1"
            :aria-label="$t('label.sizegb')"
            :aria-invalid="sizeFeedback ? 'true' : undefined"
            @update:value="sizeEdited = true" />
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
          :message="$t(currentSizeGiB ? 'label.no.matching.offering' : 'message.storage.service.resize.backing.volume.identity.unavailable')"
          :type="currentSizeGiB ? 'info' : 'warning'"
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

const bytesPerGiB = 1024 ** 3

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
      currentVolumeSizeBytes: null,
      size: null,
      sizeEdited: false,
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
    currentOfferingSelected () {
      return !!this.offeringId && this.offeringId === this.resource.diskofferingid
    },
    offeringOptions () {
      return this.offerings.map(offering => {
        const name = offering.displaytext || offering.name
        return {
          label: offering.id === this.resource.diskofferingid ? `${name} (${this.$t('label.current')})` : name,
          value: offering.id
        }
      })
    },
    currentSizeGiB () {
      return this.currentVolumeSizeBytes === null ? null : Math.ceil(this.currentVolumeSizeBytes / bytesPerGiB)
    },
    minimumSize () {
      if (this.currentOfferingSelected) {
        return Math.floor(this.currentVolumeSizeBytes / bytesPerGiB) + 1
      }
      return this.currentSizeGiB
    },
    sizeError () {
      if (!this.selectedOffering?.iscustomized || this.size == null || this.size === '') return ''
      const size = Number(this.size)
      if (!Number.isSafeInteger(size) || size < this.minimumSize) {
        return this.$t('message.change.disk.offering.sharedfs.minimum.size', { size: this.minimumSize })
      }
      return ''
    },
    sizeFeedback () {
      return this.sizeEdited ? this.sizeError : ''
    },
    canSubmit () {
      return !this.loadingOfferings && !this.submitting && this.currentVolumeSizeBytes !== null && !!this.selectedOffering &&
        (!this.selectedOffering.iscustomizediops ||
          ((this.minIops == null && this.maxIops == null) ||
            (Number.isInteger(this.minIops) && Number.isInteger(this.maxIops) && this.minIops > 0 && this.maxIops >= this.minIops)))
    }
  },
  async created () {
    try {
      if (!this.resource.volumeid) return
      const params = { zoneid: this.resource.zoneid, listall: true }
      if (this.resource.projectid) {
        params.projectid = this.resource.projectid
      } else if (this.resource.account && this.resource.domainid) {
        params.account = this.resource.account
        params.domainid = this.resource.domainid
      }
      const alternatives = api('listDiskOfferings', { ...params, volumeid: this.resource.volumeid })
      // The volume-scoped list excludes the volume's current offering.
      const current = this.resource.iscustomdiskoffering && this.resource.diskofferingid
        ? api('listDiskOfferings', { ...params, id: this.resource.diskofferingid }).catch(error => {
          this.$notifyError(error)
        })
        : null
      const volume = api('listVolumes', { id: this.resource.volumeid, listall: true })
      const [response, currentResponse, volumeResponse] = await Promise.all([alternatives, current, volume])
      // A fixed offering's configured size can differ from the backing volume's current size.
      const backingVolume = volumeResponse?.listvolumesresponse?.volume?.find(item => item.id === this.resource.volumeid)
      const volumeSize = Number(backingVolume?.size)
      if (!Number.isSafeInteger(volumeSize) || volumeSize <= 0) return
      this.currentVolumeSizeBytes = volumeSize
      this.offerings = (response.listdiskofferingsresponse?.diskoffering || []).filter(offering =>
        offering.id !== this.resource.diskofferingid &&
        (offering.iscustomized || offering.disksize >= this.currentSizeGiB))
      const currentOffering = currentResponse?.listdiskofferingsresponse?.diskoffering?.find(offering =>
        offering.id === this.resource.diskofferingid && offering.iscustomized && !offering.disksizestrictness)
      if (currentOffering) {
        this.offerings.unshift(currentOffering)
        this.offeringId = currentOffering.id
        this.resetCustomValues()
      }
    } catch (error) {
      this.loadError = true
      this.$notifyError(error)
    } finally {
      this.loadingOfferings = false
    }
  },
  methods: {
    resetCustomValues () {
      this.size = this.currentOfferingSelected ? this.currentVolumeSizeBytes / bytesPerGiB : this.currentSizeGiB
      this.sizeEdited = false
      this.minIops = null
      this.maxIops = null
    },
    async submit () {
      if (!this.canSubmit) return
      const params = { id: this.resource.id, diskofferingid: this.offeringId }
      if (this.selectedOffering.iscustomized) {
        const error = this.size == null || this.size === ''
          ? this.$t('message.error.custom.disk.size')
          : this.sizeError
        if (error) {
          this.sizeEdited = true
          this.$message.error(error)
          return
        }
        params.size = Number(this.size)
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
.disk-size-input {
  width: 100px;
}

.form-layout {
  width: 85vw;

  @media (min-width: 1000px) {
    width: 35vw;
  }
}
</style>
