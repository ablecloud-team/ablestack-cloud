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
  <ExternalKubernetesNodes v-if="registered && continueNodes" :resource="registered" @close-action="$emit('close-action')" />
  <a-form v-else ref="form" :model="form" layout="vertical" class="mold-form-dialog kubernetes-create-dialog create-wizard-scroll-layout" @finish="finishStep">
    <KubernetesWizardSteps :stages="['basic', 'external.options', 'review']" :current="wizardStep" />
    <div class="mold-form-content kubernetes-wizard-body">
      <div class="mold-form-grid kubernetes-wizard-main" v-scroll-activity="{ label: $t('label.vm.wizard.inputs'), scope: wizardStep }">
        <a-form-item v-show="wizardStep === 0" class="mold-form-full" :label="$t('label.clustertype')">
          <slot name="management-type"><a-tag>{{ $t('label.external.managed') }}</a-tag></slot>
        </a-form-item>
        <a-alert v-show="wizardStep === 0" class="mold-form-full mold-dialog-summary" type="info" show-icon :message="$t('message.kubernetes.external.registration')" />
        <section v-show="wizardStep === 0" class="mold-form-full">
          <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.identity') }}</h3>
          <div class="mold-form-grid">
            <a-form-item name="name" :label="$t('label.name')" :rules="[{ required: true, whitespace: true, message: $t('label.required') }]"><a-input v-model:value="form.name" :disabled="busy" /></a-form-item>
            <a-form-item name="description" :label="$t('label.description')"><a-textarea v-model:value="form.description" :disabled="busy" /></a-form-item>
          </div>
        </section>
        <section v-show="wizardStep === 0" class="mold-form-full">
          <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.placement') }}</h3>
          <div class="mold-form-grid">
            <a-form-item name="zoneid" :label="$t('label.zoneid')" :rules="[{ required: true, message: $t('label.required') }]">
                <a-select v-model:value="form.zoneid" :loading="loading" :disabled="busy" :options="zones.map(zone => ({ value: zone.id, label: zone.name }))" @change="zoneChanged" />
            </a-form-item>
            <ownership-selection v-if="isAdmin()" embedded class="kubernetes-owner-fields" @fetch-owner="ownerChanged" />
          </div>
        </section>
        <section v-show="wizardStep === 1" class="mold-form-full">
          <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.connection') }}</h3>
          <a-form-item name="networkid" :label="$t('label.networkid')" :extra="edgeZone ? $t('message.kubernetes.external.edge.network') : undefined" :rules="[{ required: edgeZone && wizardStep > 0, message: $t('label.required') }]">
              <a-select v-model:value="form.networkid" allow-clear :loading="loading" :disabled="busy || !form.zoneid" :options="networks.map(network => ({ value: network.id, label: network.name }))" />
          </a-form-item>
        </section>
        <section v-show="wizardStep === 1" class="mold-form-full">
          <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.optional.details') }}</h3>
          <div class="mold-form-grid">
            <a-form-item name="kubernetesversionid" :label="$t('label.kubernetesversionid')"><a-select v-model:value="form.kubernetesversionid" allow-clear :disabled="busy" :options="versions.map(version => ({ value: version.id, label: version.name }))" /></a-form-item>
            <a-form-item name="keypair" :label="$t('label.keypair')"><a-select v-model:value="form.keypair" allow-clear :disabled="busy" :options="keys.map(key => ({ value: key.name, label: key.name }))" /></a-form-item>
          </div>
        </section>
        <section v-show="wizardStep === 1" class="mold-form-full">
          <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.post.registration') }}</h3>
          <a-form-item>
            <a-checkbox v-model:checked="continueNodes" :disabled="busy">{{ $t('label.kubernetes.external.continue') }}</a-checkbox>
          </a-form-item>
        </section>
        <a-alert v-if="wizardStep === 1 && failed" type="error" show-icon class="mold-form-full" :message="$t('message.list.refresh.stale')" />
        <KubernetesCreateReview v-if="wizardStep === 2" class="mold-form-full" :name="form.name" :items="createSummary" />
      </div>
      <div class="resource-create-summary-viewport" v-scroll-activity="{ label: $t('label.kubernetes.ui.summary') }">
        <KubernetesCreateSummary :name="form.name" :items="createSummary" />
      </div>
    </div>
    <details class="kubernetes-summary-mobile">
      <summary>{{ $t('label.kubernetes.ui.summary') }}</summary>
      <div class="resource-create-mobile-summary" v-scroll-activity="{ label: $t('label.kubernetes.ui.summary') }">
        <KubernetesCreateSummary :name="form.name" :items="createSummary" />
      </div>
    </details>
    <div class="action-button">
      <a-button :disabled="busy" @click="$emit('close-action')">{{ $t('label.cancel') }}</a-button>
      <a-button v-if="wizardStep > 0" :disabled="busy" @click="wizardStep--">{{ $t('label.previous') }}</a-button>
      <a-button html-type="submit" type="primary" :loading="busy" :disabled="loading || failed">
        {{ $t(wizardStep === 2 ? 'label.kubernetes.ui.register' : 'label.next') }}
      </a-button>
    </div>
  </a-form>
</template>
<script>
import KubernetesCreateSummary from '@/components/view/KubernetesCreateSummary'
import KubernetesCreateReview from '@/components/view/KubernetesCreateReview'
import KubernetesWizardSteps from '@/views/compute/wizard/KubernetesWizardSteps'
import scrollActivity from '@/utils/scrollActivity'
import { getAPI, postAPI } from '@/api'
import { isAdmin } from '@/role'
import { externalClusterParams } from '@/utils/kubernetesClusterActions'
import OwnershipSelection from '@/views/compute/wizard/OwnershipSelection'
import ExternalKubernetesNodes from '@/views/compute/ExternalKubernetesNodes'
export default {
  directives: { scrollActivity },
  name: 'ExternalKubernetesCluster',
  components: { KubernetesCreateSummary, KubernetesCreateReview, KubernetesWizardSteps, OwnershipSelection, ExternalKubernetesNodes },
  emits: ['close-action'],
  inject: { parentFetchData: { default: () => {} } },
  data () { return { wizardStep: 0, form: {}, owner: {}, zones: [], networks: [], versions: [], keys: [], loading: false, failed: false, busy: false, continueNodes: false, registered: null, request: 0, createJob: null } },
  computed: {
    createSummary () {
      return [
        { label: 'label.zoneid', group: 'label.kubernetes.ui.step.basic', value: this.zones.find(zone => zone.id === this.form.zoneid)?.name },
        { label: 'label.clustertype', group: 'label.kubernetes.ui.step.basic', value: this.$t('label.external.managed') },
        { label: 'label.networkid', group: 'label.kubernetes.ui.step.external.options', value: this.networks.find(network => network.id === this.form.networkid)?.name },
        { label: 'label.kubernetesversionid', group: 'label.kubernetes.ui.step.external.options', value: this.versions.find(version => version.id === this.form.kubernetesversionid)?.name },
        { label: 'label.instances', group: 'label.kubernetes.ui.group.post.registration', value: this.$t('label.kubernetes.ui.not.deployed') },
        { label: 'label.kubernetes.node.control', group: 'label.kubernetes.ui.group.post.registration', value: this.$t('label.kubernetes.ui.operator.managed') },
        { label: 'label.kubernetes.external.continue', group: 'label.kubernetes.ui.group.post.registration', value: this.$t(this.continueNodes ? 'label.yes' : 'label.no') }
      ]
    },
    edgeZone () { return this.zones.find(zone => zone.id === this.form.zoneid)?.zonetype === 'Edge' }
  },
  created () { this.fetchOptions() },
  beforeUnmount () { this.request++ },
  methods: {
    isAdmin,
    async finishStep () {
      if (this.wizardStep === 2) return this.submit()
      const fields = this.wizardStep === 0 ? ['name', 'zoneid'] : ['networkid']
      try { await this.$refs.form.validateFields(fields); this.wizardStep++ } catch (error) { if (error.errorFields?.length) this.$refs.form.scrollToField(error.errorFields[0].name) }
    },
    ownerChanged (owner) { this.owner = owner; this.form.networkid = undefined; this.fetchOptions() },
    zoneChanged () { this.form.networkid = undefined; this.fetchOptions() },
    async fetchOptions () {
      const token = ++this.request
      this.loading = true; this.failed = false
      const scope = this.owner.projectid ? { projectid: this.owner.projectid } : this.owner.account ? { account: this.owner.account, domainid: this.owner.domainid } : {}
      try {
        const result = await Promise.all([
          getAPI('listZones', { available: true }),
          this.form.zoneid ? getAPI('listNetworks', { ...scope, zoneid: this.form.zoneid, listall: true }) : Promise.resolve({ listnetworksresponse: {} }),
          getAPI('listKubernetesSupportedVersions', {}), getAPI('listSSHKeyPairs', scope)
        ])
        if (token !== this.request) return
        this.zones = result[0].listzonesresponse.zone || []
        this.networks = (result[1].listnetworksresponse.network || []).filter(network => network.type !== 'L2')
        this.versions = result[2].listkubernetessupportedversionsresponse.kubernetessupportedversion || []
        this.keys = result[3].listsshkeypairsresponse.sshkeypair || []
      } catch (error) { if (token === this.request) { this.failed = true; this.$notifyError(error) } } finally { if (token === this.request) this.loading = false }
    },
    async submit () {
      if (this.busy || !this.$store.getters.apis.createKubernetesCluster) return
      this.busy = true
      try {
        if (!this.createJob) {
          const response = await postAPI('createKubernetesCluster', externalClusterParams(this.form, this.owner))
          const body = response.createkubernetesclusterresponse
          if (!body?.jobid) throw new Error('Missing creation job')
          this.createJob = { id: body.id, jobid: body.jobid }
        }
        const result = await this.$pollJob({ jobId: this.createJob.jobid, title: this.$t('label.kubernetes.cluster.create'), description: this.form.name, catchMessage: this.$t('error.fetching.async.job.result') })
        if (result.jobstatus === 2) { this.createJob = null; return }
        if (result.jobstatus !== 1) return
        const response = await getAPI('listKubernetesClusters', { id: this.createJob.id })
        this.registered = response.listkubernetesclustersresponse.kubernetescluster?.[0]
        if (!this.registered) throw new Error('Registered cluster is unavailable')
        this.parentFetchData()
        if (!this.continueNodes) this.$emit('close-action')
      } catch (error) { this.$notifyError(error) } finally { this.busy = false }
    }
  }
}
</script>
