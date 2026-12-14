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
  <a-form ref="form" :model="form" layout="vertical" @finish="submit" v-ctrl-enter="submit">
    <a-descriptions :column="1" size="small" bordered>
      <a-descriptions-item :label="$t('label.sharedreferencesourceid')">{{ resource.name }}</a-descriptions-item>
      <a-descriptions-item :label="$t('label.storage')">{{ resource.storage }}</a-descriptions-item>
      <a-descriptions-item :label="$t('label.provisioningtype')">{{ resource.allocation?.requestedpolicy }} · {{ resource.allocation?.actualformat?.toUpperCase() }}</a-descriptions-item>
      <a-descriptions-item :label="$t('label.cachemode')">{{ resource.cachemode }}</a-descriptions-item>
      <a-descriptions-item :label="$t('label.account')">{{ resource.project || resource.account }}</a-descriptions-item>
    </a-descriptions>
    <a-alert v-if="error" type="error" show-icon :message="error" class="form-row" />
    <a-form-item
      name="name"
      :label="$t('label.name')"
      :rules="[{ required: true, whitespace: true, max: 255, message: $t('message.volume.shared.reference.name') }]"
      class="form-row">
      <a-input v-model:value="form.name" :disabled="busy || !!jobId" :maxlength="255" />
    </a-form-item>
    <MoldDialogActions :busy="busy">
      <a-button :disabled="busy" @click="$emit('close-action')">{{ $t('label.cancel') }}</a-button>
      <a-button type="primary" :loading="busy" @click="submit">{{ $t(jobId ? 'message.volume.edit.check.result' : 'label.ok') }}</a-button>
    </MoldDialogActions>
  </a-form>
</template>

<script>
import { postAPI } from '@/api'
import MoldDialogActions from '@/components/view/MoldDialogActions'

export default {
  name: 'CreateSharedVolumeReference',
  components: { MoldDialogActions },
  props: { resource: { type: Object, required: true } },
  emits: ['refresh-data', 'close-action'],
  data () { return { form: { name: '' }, busy: false, error: '', jobId: null } },
  methods: {
    async submit () {
      if (this.busy) return
      const title = this.$t('label.volume.shared.reference.create')
      this.busy = true
      this.error = ''
      try {
        if (!this.jobId) {
          await this.$refs.form.validate()
          const response = await postAPI('createSharedVolumeReference', { id: this.resource.id, name: this.form.name.trim() }, { preserveOnFailure: true })
          this.jobId = response?.createsharedvolumereferenceresponse?.jobid
          if (!this.jobId) throw new Error(this.$t('message.volume.edit.unknown'))
        }
        const result = await this.$pollJob({
          jobId: this.jobId,
          batchKey: this.jobId,
          retry: true,
          title,
          description: this.form.name
        })
        if (result.jobstatus === 1) {
          this.$emit('refresh-data')
          this.$emit('close-action')
        } else if (result.jobstatus === 2) {
          this.jobId = null
          this.error = result.jobresult?.errortext || this.$t('message.request.failed')
        } else {
          this.error = this.$t('message.volume.edit.unknown')
        }
      } catch (error) {
        if (!error.errorFields) {
          const body = error.response?.data
          this.error = Object.values(body || {}).find(value => value?.errortext)?.errortext || error.message || this.$t('message.request.failed')
        }
      } finally {
        this.busy = false
      }
    }
  }
}
</script>

<style scoped>
.form-row {
  margin-top: 16px;
}
</style>
