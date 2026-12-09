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
  <a-spin :spinning="loading">
    <div class="form" v-ctrl-enter="submitData">
      <a-alert type="warning" style="margin-bottom: 20px">
        <template #message>
          <label v-html="$t('message.assign.instance.another')"></label>
        </template>
      </a-alert>

      <ownership-selection @fetch-owner="fetchOwnerOptions"/>

      <div class="form__item">
        <p class="form__label">{{ $t('label.network') }}</p>
        <a-select
          v-model:value="selectedNetwork"
          showSearch
          optionFilterProp="label"
          :filterOption="(input, option) => {
            return  option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
          }" >
          <a-select-option v-for="network in networks" :key="network.id" :value="network.id" :label="network.name ? network.name : '-'">
            <span>
              <resource-icon v-if="network && network.icon" :image="network.icon.base64image" size="1x" style="margin-right: 5px"/>
              <apartment-outlined v-else style="margin-right: 5px" />
              {{ network.name ? network.name : '-' }}
            </span>
          </a-select-option>
        </a-select>
      </div>

    </div>
  </a-spin>
  <MoldDialogActions :busy="submitting">
    <a-button @click="closeAction">{{ $t('label.cancel') }}</a-button>
    <a-button type="primary" :loading="submitting" :disabled="!canSubmit" @click="submitData">
      {{ $t('label.submit') }}
    </a-button>
  </MoldDialogActions>
</template>

<script>
import { getAPI, postAPI } from '@/api'
import ResourceIcon from '@/components/view/ResourceIcon'
import MoldDialogActions from '@/components/view/MoldDialogActions'
import OwnershipSelection from '@views/compute/wizard/OwnershipSelection'

export default {
  name: 'AssignInstance',
  props: {
    resource: {
      type: Object,
      required: true
    }
  },
  components: {
    ResourceIcon,
    MoldDialogActions,
    OwnershipSelection
  },
  inject: ['parentFetchData'],
  data () {
    return {
      networks: [],
      selectedAccountType: 'Account',
      selectedDomain: null,
      selectedAccount: null,
      selectedProject: null,
      selectedNetwork: null,
      loading: false,
      submitting: false,
      networkRead: 0
    }
  },
  computed: {
    canSubmit () {
      const owner = this.selectedAccountType === 'Project' ? this.selectedProject : this.selectedAccount
      return Boolean(this.selectedDomain && owner && !this.loading && !this.submitting)
    }
  },
  beforeUnmount () { this.networkRead++ },
  methods: {
    fetchOwnerOptions (selectedOptions) {
      this.selectedAccountType = selectedOptions.selectedAccountType
      this.selectedAccount = selectedOptions.selectedAccount
      this.selectedDomain = selectedOptions.selectedDomain
      this.selectedProject = selectedOptions.selectedProject
      this.fetchNetworks()
    },
    fetchNetworks () {
      const read = ++this.networkRead
      this.selectedNetwork = null
      this.networks = []
      const owner = this.selectedAccountType === 'Project' ? this.selectedProject : this.selectedAccount
      this.loading = Boolean(this.selectedDomain && owner)
      if (!this.loading) return
      const params = {
        domainId: this.selectedDomain,
        listAll: true,
        isrecursive: false,
        showicon: true
      }
      if (this.selectedAccountType === 'Project') {
        params.projectid = this.selectedProject
      } else {
        params.account = this.selectedAccount
        params.ignoreproject = true
      }
      getAPI('listNetworks', params).then(response => {
        if (this.networkRead === read) this.networks = response.listnetworksresponse.network || []
      }).catch(error => {
        if (this.networkRead === read) this.$notifyError(error)
      }).finally(() => {
        if (this.networkRead === read) this.loading = false
      })
    },
    closeAction () {
      this.$emit('close-action')
    },
    submitData () {
      if (!this.canSubmit) return

      const isProject = this.selectedAccountType === 'Project'
      const owner = isProject ? { projectid: this.selectedProject } : { account: this.selectedAccount }
      this.submitting = true
      postAPI('assignVirtualMachine', {
        response: 'json',
        virtualmachineid: this.resource.id,
        domainid: this.selectedDomain,
        ...owner,
        networkids: this.selectedNetwork
      }).then(() => {
        this.$notification.success({
          message: this.$t('label.success')
        })
        this.$emit('close-action')
        if (this.$store.getters.project?.id) {
          this.$router.push({ path: '/vm' })
        } else {
          this.parentFetchData()
        }
      }).catch(error => {
        this.$notifyError(error)
      }).finally(() => {
        this.submitting = false
      })
    }
  }
}
</script>

<style scoped lang="scss">
  .form {
    display: flex;
    flex-direction: column;

    &__item {
      display: flex;
      flex-direction: column;
      width: 100%;
      margin-bottom: 10px;
    }

    &__label {
      display: flex;
      font-weight: bold;
      margin-bottom: 5px;
    }

  }
</style>
