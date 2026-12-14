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
  <div class="form-layout" v-ctrl-enter="handleSubmit">
    <ExternalKubernetesCluster v-if="clusterType === 'ExternalManaged'" @close-action="closeAction"><template #management-type><a-radio-group v-model:value="clusterType"><a-radio-button value="CloudManaged">{{ $t('label.cloud.managed') }}</a-radio-button><a-radio-button value="ExternalManaged">{{ $t('label.external.managed') }}</a-radio-button></a-radio-group></template></ExternalKubernetesCluster>
    <a-spin v-else :spinning="loading">
      <a-form
        :ref="formRef"
        :model="form"
        :rules="rules"
        @finish="handleSubmit"
        layout="vertical"
        class="mold-form-dialog kubernetes-create-dialog create-wizard-scroll-layout">
        <KubernetesWizardSteps :stages="['basic', 'nodes', 'network', 'options', 'review']" :current="wizardStep" />
        <div class="mold-form-content kubernetes-wizard-body">
          <div class="mold-form-grid kubernetes-wizard-main" v-scroll-activity="{ label: $t('label.vm.wizard.inputs'), scope: wizardStep }">
            <a-form-item v-show="wizardStep === 0" class="mold-form-full" :label="$t('label.clustertype')">
              <a-radio-group v-model:value="clusterType" :disabled="loading">
                <a-radio-button value="CloudManaged">{{ $t('label.cloud.managed') }}</a-radio-button>
                <a-radio-button value="ExternalManaged">{{ $t('label.external.managed') }}</a-radio-button>
              </a-radio-group>
            </a-form-item>
            <section v-show="wizardStep === 0" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.identity') }}</h3>
              <div class="mold-form-grid">
                <a-form-item name="name" ref="name">
                    <template #label>
                      <tooltip-label :title="$t('label.name')" :tooltip="apiParams.name.description"/>
                    </template>
                    <a-input
                      v-model:value="form.name"
                      :placeholder="$t('label.name')"
                      v-focus="true" />
                </a-form-item>
                <a-form-item name="description" ref="description">
                    <template #label>
                      <tooltip-label :title="$t('label.description')" :tooltip="apiParams.description.description"/>
                    </template>
                    <a-input
                      v-model:value="form.description"
                      :placeholder="$t('label.description')"/>
                </a-form-item>
              </div>
            </section>
            <section v-show="wizardStep === 0" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.placement') }}</h3>
              <div class="mold-form-grid">
                <a-form-item name="zoneid" ref="zoneid">
                    <template #label>
                      <tooltip-label :title="$t('label.zoneid')" :tooltip="apiParams.zoneid.description"/>
                    </template>
                    <a-select
                      id="zone-selection"
                      v-model:value="form.zoneid"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => {
                        return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                      }"
                      :loading="zoneLoading"
                      :placeholder="$t('label.zoneid')"
                      @change="val => { handleZoneChange(this.zones[val]) }">
                      <a-select-option v-for="(opt, optIndex) in zones" :key="optIndex" :label="opt.name || opt.description">
                        <span>
                          <resource-icon v-if="opt.icon" :image="opt.icon.base64image" size="1x" style="margin-right: 5px"/>
                          <global-outlined v-else style="margin-right: 5px" />
                          {{ opt.name || opt.description }}
                        </span>
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <ownership-selection v-if="isAdmin()" embedded class="kubernetes-owner-fields" @fetch-owner="fetchOwnerOptions" />
              </div>
            </section>
            <section v-show="wizardStep === 0" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.runtime') }}</h3>
              <div class="mold-form-grid">
                <a-form-item ref="hypervisor" name="hypervisor">
                    <template #label>
                      <tooltip-label :title="$t('label.hypervisor')" :tooltip="apiParams.hypervisor.description"/>
                    </template>
                    <a-select
                      v-model:value="form.hypervisor"
                      :loading="hypervisorLoading"
                      :placeholder="$t('label.hypervisor')"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => {
                        return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                      }"
                      @change="val => { handleZoneHypervisorChange(val) }">
                      <a-select-option v-for="(opt, optIndex) in selectedZoneHypervisors" :key="optIndex" :label="opt.name || opt.description">
                        {{ opt.name || opt.description }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <a-form-item name="kubernetesversionid" ref="kubernetesversionid">
                    <template #label>
                      <tooltip-label :title="$t('label.kubernetesversionid')" :tooltip="apiParams.kubernetesversionid.description"/>
                    </template>
                    <a-select
                      id="version-selection"
                      v-model:value="form.kubernetesversionid"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => {
                        return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                      }"
                      :loading="kubernetesVersionLoading"
                      :placeholder="$t('label.kubernetesversionid')"
                      @change="val => { handleKubernetesVersionChange(kubernetesVersions[val]) }">
                      <a-select-option v-for="(opt, optIndex) in kubernetesVersions" :key="optIndex" :label="opt.name || opt.description">
                        {{ opt.name || opt.description }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
              </div>
            </section>
            <section v-show="wizardStep === 1" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.compute') }}</h3>
              <div class="mold-form-grid">
                <a-form-item name="serviceofferingid" ref="serviceofferingid">
                    <template #label>
                      <tooltip-label :title="$t('label.serviceofferingid')" :tooltip="apiParams.serviceofferingid.description"/>
                    </template>
                    <a-select
                      id="offering-selection"
                      v-model:value="form.serviceofferingid"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => {
                        return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                      }"
                      :loading="serviceOfferingLoading"
                      :placeholder="$t('label.serviceofferingid')">
                      <a-select-option v-for="(opt, optIndex) in serviceOfferings" :key="optIndex" :label="opt.name || opt.description">
                        {{ opt.name || opt.description }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <a-form-item name="noderootdisksize" ref="noderootdisksize">
                    <template #label>
                      <tooltip-label :title="$t('label.noderootdisksize')" :tooltip="apiParams.noderootdisksize.description"/>
                    </template>
                    <a-input
                      v-model:value="form.noderootdisksize"
                      :placeholder="$t('label.noderootdisksize')"/>
                </a-form-item>
              </div>
            </section>
            <section v-show="wizardStep === 1" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.scale') }}</h3>
              <div class="mold-form-grid">
                <a-form-item class="mold-form-full" name="haenable" ref="haenable" v-if="selectedKubernetesVersion != null && selectedKubernetesVersion !== undefined && selectedKubernetesVersion.supportsha === true">
                    <template #label>
                      <tooltip-label :title="$t('label.haenable')" :tooltip="apiParams.haenable?.description || ''"/>
                    </template>
                    <a-switch v-model:checked="form.haenable" />
                </a-form-item>
                <a-form-item v-if="form.haenable" name="controlnodes" ref="controlnodes">
                    <template #label>
                      <tooltip-label :title="$t('label.controlnodes')" :tooltip="apiParams.controlnodes.description"/>
                    </template>
                    <a-input
                      v-model:value="form.controlnodes"
                      :placeholder="$t('label.controlnodes')"/>
                </a-form-item>
                <a-form-item name="size" ref="size">
                    <template #label>
                      <tooltip-label :title="$t('label.cks.cluster.size')" :tooltip="apiParams.size.description"/>
                    </template>
                    <a-input
                      v-model:value="form.size"
                      :placeholder="$t('label.cks.cluster.size')"/>
                </a-form-item>
              </div>
            </section>
            <section v-show="wizardStep === 1" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.advanced.roles') }}</h3>
              <a-form-item name="advancedmode" ref="advancedmode">
                  <template #label>
                    <tooltip-label :title="$t('label.isadvanced')" />
                  </template>
                  <a-switch v-model:checked="form.advancedmode" />
              </a-form-item>
              <div v-if="form.advancedmode || customComputeRoles.length">
                <section>
                  <h4 class="network-form-group-label">{{ $t('label.kubernetes.node.control') }}</h4>
                  <div class="mold-form-grid">
                    <a-form-item v-if="form.advancedmode" name="controlofferingid" ref="controlofferingid">
                        <template #label>
                          <tooltip-label :title="$t('label.cks.cluster.control.nodes.offeringid')" :tooltip="$t('label.cks.cluster.control.nodes.offeringid')"/>
                        </template>
                        <a-select
                          id="control-offering-selection"
                          v-model:value="form.controlofferingid"
                          showSearch
                          optionFilterProp="label"
                          :filterOption="(input, option) => {
                            return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                          }"
                          :loading="serviceOfferingLoading"
                          :placeholder="$t('label.cks.cluster.control.nodes.offeringid')">
                          <a-select-option v-for="(opt, optIndex) in serviceOfferings" :key="optIndex" :label="opt.name || opt.description">
                            {{ opt.name || opt.description }}
                          </a-select-option>
                        </a-select>
                    </a-form-item>
                    <a-form-item v-if="form.advancedmode" name="controltemplateid" ref="controltemplateid">
                        <template #label>
                          <tooltip-label :title="$t('label.cks.cluster.control.nodes.templateid')" :tooltip="$t('label.cks.cluster.control.nodes.templateid')"/>
                        </template>
                        <a-select
                          id="control-template-selection"
                          v-model:value="form.controltemplateid"
                          showSearch
                          optionFilterProp="label"
                          :filterOption="(input, option) => {
                            return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                          }"
                          :loading="serviceOfferingLoading"
                          :placeholder="$t('label.cks.cluster.control.nodes.templateid')">
                          <a-select-option v-for="(opt, optIndex) in templates" :key="optIndex" :label="opt.name || opt.description">
                            {{ opt.name || opt.description }}
                          </a-select-option>
                        </a-select>
                    </a-form-item>
                    <KubernetesNodeComputeInputs
                      v-if="customComputeRoles.includes('control')"
                      role="control"
                      :fields="nodeComputeFields('control')"
                      :show-errors="nodeComputeErrors"
                      @set-value="(key, value) => setNodeComputeValue('control', key, value)" />
                  </div>
                </section>
                <section>
                  <h4 class="network-form-group-label">{{ $t('label.kubernetes.node.worker') }}</h4>
                  <div class="mold-form-grid">
                    <a-form-item v-if="form.advancedmode" name="workerofferingid" ref="workerofferingid">
                        <template #label>
                          <tooltip-label :title="$t('label.cks.cluster.worker.nodes.offeringid')" :tooltip="$t('label.cks.cluster.worker.nodes.offeringid')"/>
                        </template>
                        <a-select
                          id="worker-offering-selection"
                          v-model:value="form.workerofferingid"
                          showSearch
                          optionFilterProp="label"
                          :filterOption="(input, option) => {
                            return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                          }"
                          :loading="serviceOfferingLoading"
                          :placeholder="$t('label.cks.cluster.worker.nodes.offeringid')">
                          <a-select-option v-for="(opt, optIndex) in serviceOfferings" :key="optIndex" :label="opt.name || opt.description">
                            {{ opt.name || opt.description }}
                          </a-select-option>
                        </a-select>
                    </a-form-item>
                    <a-form-item v-if="form.advancedmode" name="workertemplateid" ref="workertemplateid">
                        <template #label>
                          <tooltip-label :title="$t('label.cks.cluster.worker.nodes.templateid')" :tooltip="$t('label.cks.cluster.worker.nodes.templateid')"/>
                        </template>
                        <a-select
                          id="worker-template-selection"
                          v-model:value="form.workertemplateid"
                          showSearch
                          optionFilterProp="label"
                          :filterOption="(input, option) => {
                            return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                          }"
                          :loading="serviceOfferingLoading"
                          :placeholder="$t('label.cks.cluster.worker.nodes.templateid')">
                          <a-select-option v-for="(opt, optIndex) in templates" :key="optIndex" :label="opt.name || opt.description">
                            {{ opt.name || opt.description }}
                          </a-select-option>
                        </a-select>
                    </a-form-item>
                    <KubernetesNodeComputeInputs
                      v-if="customComputeRoles.includes('worker')"
                      role="worker"
                      :fields="nodeComputeFields('worker')"
                      :show-errors="nodeComputeErrors"
                      @set-value="(key, value) => setNodeComputeValue('worker', key, value)" />
                  </div>
                </section>
                <section v-if="form.advancedmode">
                  <h4 class="network-form-group-label">{{ $t('label.kubernetes.node.etcd') }}</h4>
                  <div class="mold-form-grid">
                    <div class="mold-form-full">
                      <a-form-item v-if="form.advancedmode" name="etcdnodes" ref="etcdnodes">
                          <template #label>
                            <tooltip-label :title="$t('label.cks.cluster.etcd.nodes')" :tooltip="apiParams.etcdnodes.description"/>
                          </template>
                          <a-input
                            v-model:value="form.etcdnodes"
                            :placeholder="$t('label.cks.cluster.etcd.nodes')"/>
                      </a-form-item>
                    </div>
                    <a-form-item v-if="form.advancedmode && form.etcdnodes && form.etcdnodes > 0" name="etcdofferingid" ref="etcdofferingid">
                        <template #label>
                          <tooltip-label :title="$t('label.cks.cluster.etcd.nodes.offeringid')" :tooltip="$t('label.cks.cluster.etcd.nodes.offeringid')"/>
                        </template>
                        <a-select
                          id="etcd-offering-selection"
                          v-model:value="form.etcdofferingid"
                          showSearch
                          optionFilterProp="label"
                          :filterOption="(input, option) => {
                            return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                          }"
                          :loading="serviceOfferingLoading"
                          :placeholder="$t('label.cks.cluster.etcd.nodes.offeringid')">
                          <a-select-option v-for="(opt, optIndex) in serviceOfferings" :key="optIndex" :label="opt.name || opt.description">
                            {{ opt.name || opt.description }}
                          </a-select-option>
                        </a-select>
                    </a-form-item>
                    <a-form-item v-if="form.advancedmode && form.etcdnodes && form.etcdnodes > 0" name="etcdtemplateid" ref="etcdtemplateid">
                        <template #label>
                          <tooltip-label :title="$t('label.cks.cluster.etcd.nodes.templateid')" :tooltip="$t('label.cks.cluster.etcd.nodes.templateid')"/>
                        </template>
                        <a-select
                          id="etcd-template-selection"
                          v-model:value="form.etcdtemplateid"
                          showSearch
                          optionFilterProp="label"
                          :filterOption="(input, option) => {
                            return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                          }"
                          :loading="serviceOfferingLoading"
                          :placeholder="$t('label.cks.cluster.etcd.nodes.templateid')">
                          <a-select-option v-for="(opt, optIndex) in templates" :key="optIndex" :label="opt.name || opt.description">
                            {{ opt.name || opt.description }}
                          </a-select-option>
                        </a-select>
                    </a-form-item>
                    <KubernetesNodeComputeInputs
                      v-if="customComputeRoles.includes('etcd')"
                      role="etcd"
                      :fields="nodeComputeFields('etcd')"
                      :show-errors="nodeComputeErrors"
                      @set-value="(key, value) => setNodeComputeValue('etcd', key, value)" />
                  </div>
                </section>
              </div>
            </section>
            <div v-show="wizardStep === 1" class="mold-form-full">
              <KubernetesStoragePreflight
                :offerings="storageNodeOfferings"
                :network="networks[form.networkid] || null"
                :defaultNetworkOffering="cksNetworkOffering" />
            </div>
            <section v-show="wizardStep === 2" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.network') }}</h3>
              <div class="mold-form-grid">
                <a-form-item name="networkid" ref="networkid">
                    <template #label>
                      <tooltip-label :title="$t('label.networkid')" :tooltip="apiParams.networkid.description"/>
                    </template>
                    <a-select
                      id="network-selection"
                      v-model:value="form.networkid"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => {
                        return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                      }"
                      :loading="networkLoading"
                      :placeholder="$t('label.networkid')">
                      <a-select-option v-for="(opt, optIndex) in networks" :key="optIndex" :label="opt.name || opt.description || ''">
                        {{ opt.name || opt.description }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <a-form-item v-if="form.advancedmode && isASNumberRequired() && !form.networkid" name="asnumber" ref="asnumber">
                    <template #label>
                        <tooltip-label :title="$t('label.asnumber')" :tooltip="apiParams.asnumber.description"/>
                      </template>
                      <a-select
                       v-model:value="form.asnumber"
                        showSearch
                        optionFilterProp="label"
                        :filterOption="(input, option) => {
                          return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                        }"
                        :loading="asNumberLoading"
                        :placeholder="$t('label.asnumber')"
                        @change="val => { handleASNumberChange(val) }">
                        <a-select-option v-for="(opt, optIndex) in asNumbersZone" :key="optIndex" :label="opt.asnumber">
                          {{ opt.asnumber }}
                        </a-select-option>
                      </a-select>
                </a-form-item>
              </div>
            </section>
            <section v-show="wizardStep === 2" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.access') }}</h3>
              <div class="mold-form-grid">
                <a-form-item name="keypair" ref="keypair">
                    <template #label>
                      <tooltip-label :title="$t('label.keypair')" :tooltip="apiParams.keypair.description"/>
                    </template>
                    <a-select
                      id="keypair-selection"
                      v-model:value="form.keypair"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => {
                        return option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0
                      }"
                      :loading="keyPairLoading"
                      :placeholder="$t('label.keypair')">
                      <a-select-option v-for="(opt, optIndex) in keyPairs" :key="optIndex" :label="opt.name || opt.description || ''">
                        {{ opt.name || opt.description }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <a-form-item v-if="form.haenable && !selectedZone.isnsxenabled" name="externalloadbalanceripaddress" ref="externalloadbalanceripaddress">
                    <template #label>
                      <tooltip-label :title="$t('label.externalloadbalanceripaddress')" :tooltip="apiParams.externalloadbalanceripaddress.description"/>
                    </template>
                    <a-input
                      v-model:value="form.externalloadbalanceripaddress"
                      :placeholder="$t('label.externalloadbalanceripaddress')"/>
                </a-form-item>
              </div>
            </section>
            <section v-if="form.advancedmode" v-show="wizardStep === 2" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.affinity') }}</h3>
              <div class="mold-form-grid">
                <a-form-item v-if="form.advancedmode" name="controlaffinitygroupids" ref="controlaffinitygroupids">
                    <template #label>
                      <tooltip-label :title="$t('label.cks.cluster.control.nodes.affinitygroupid')" :tooltip="$t('label.cks.cluster.control.nodes.affinitygroupid')"/>
                    </template>
                    <a-select
                      v-model:value="controlAffinityGroups"
                      mode="multiple"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0"
                      :loading="affinityGroupLoading"
                      :placeholder="$t('label.cks.cluster.control.nodes.affinitygroupid')">
                      <a-select-option v-for="opt in affinityGroups" :key="opt.id" :label="opt.name">
                        {{ opt.name }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <a-form-item v-if="form.advancedmode" name="workeraffinitygroupids" ref="workeraffinitygroupids">
                    <template #label>
                      <tooltip-label :title="$t('label.cks.cluster.worker.nodes.affinitygroupid')" :tooltip="$t('label.cks.cluster.worker.nodes.affinitygroupid')"/>
                    </template>
                    <a-select
                      v-model:value="workerAffinityGroups"
                      mode="multiple"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0"
                      :loading="affinityGroupLoading"
                      :placeholder="$t('label.cks.cluster.worker.nodes.affinitygroupid')">
                      <a-select-option v-for="opt in affinityGroups" :key="opt.id" :label="opt.name">
                        {{ opt.name }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
                <a-form-item v-if="form.advancedmode && form.etcdnodes && form.etcdnodes > 0" name="etcdaffinitygroupids" ref="etcdaffinitygroupids">
                    <template #label>
                      <tooltip-label :title="$t('label.cks.cluster.etcd.nodes.affinitygroupid')" :tooltip="$t('label.cks.cluster.etcd.nodes.affinitygroupid')"/>
                    </template>
                    <a-select
                      v-model:value="etcdAffinityGroups"
                      mode="multiple"
                      showSearch
                      optionFilterProp="label"
                      :filterOption="(input, option) => option.label.toLowerCase().indexOf(input.toLowerCase()) >= 0"
                      :loading="affinityGroupLoading"
                      :placeholder="$t('label.cks.cluster.etcd.nodes.affinitygroupid')">
                      <a-select-option v-for="opt in affinityGroups" :key="opt.id" :label="opt.name">
                        {{ opt.name }}
                      </a-select-option>
                    </a-select>
                </a-form-item>
              </div>
            </section>
            <section v-if="form.advancedmode" v-show="wizardStep === 3" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.cniconfiguration') }}</h3>
              <a-form-item  v-if="form.advancedmode" name="cniconfigurationid" ref="cniconfigurationid" class="mold-form-full">
                  <template #label>
                    <tooltip-label :title="$t('label.cniconfiguration')" :tooltip="$t('label.cniconfiguration')"/>
                  </template>
                    <user-data-selection
                      resource-kind="cni"
                      :scope="cniOwner"
                      :value="form.cniconfigurationid || '0'"
                      :zoneId="selectedZone.id || ''"
                      :disabled="loading"
                      :showSearch="false"
                      @ready="cniSelectionReady = $event"
                      @select-user-data-item="updateCniConfig"
                    />
                    <div v-if="cniConfigParams.length > 0">
                      <a-input-group>
                        <a-table
                          size="small"
                          style="overflow-y: auto"
                          :columns="userDataParamCols"
                          :dataSource="cniConfigParams"
                          :pagination="false"
                          :rowKey="record => record.key">
                          <template #bodyCell="{ column, record }">
                            <template v-if="column.key === 'value'">
                              <div v-if="record.key === 'AS_NUMBER'">
                                <a-input style="width: 100%;text-wrap: wrap;" :disabled="true" :value="$t('label.automatic')" />
                              </div>
                              <a-textarea v-else v-model:value="cniConfigValues[record.key]" :auto-size="{ minRows: 1, maxRows: 4 }" :status="cniVariableErrors && cniConfigValues[record.key] === undefined ? 'error' : undefined" />
                            </template>
                          </template>
                        </a-table>
                      </a-input-group>
                    </div>
                    <div v-if="selectedCni" class="detail-tab-toolbar"><CniVariableTools :resource="selectedCni" :values="cniConfigValues" :scope="cniScopeKey" :network-id="networks[form.networkid]?.id || ''" :as-number="form.asnumber" :disabled="loading || !cniSelectionReady" /></div>
              </a-form-item>
            </section>
            <section v-if="form.advancedmode" v-show="wizardStep === 3" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.kubernetes.ui.group.persistent.storage') }}</h3>
              <a-form-item v-if="form.advancedmode" name="enablecsi" ref="enablecsi" :label="$t('label.enable.csi')">
                  <template #label>
                    <tooltip-label :title="$t('label.enable.csi')" :tooltip="apiParams.enablecsi.description"/>
                  </template>
                  <a-switch v-model:checked="form.enablecsi" />
              </a-form-item>
              <a-form-item v-if="apiParams.nvidiaaddonmode" name="nvidiaaddonmode" :label="$t('label.kubernetes.nvidia.addon')">
                <a-select v-model:value="form.nvidiaaddonmode" :placeholder="$t('label.kubernetes.nvidia.auto')">
                  <a-select-option value="default">{{ $t('label.kubernetes.nvidia.auto') }}</a-select-option>
                  <a-select-option value="external">{{ $t('label.kubernetes.nvidia.external') }}</a-select-option>
                  <a-select-option value="off">{{ $t('label.disabled') }}</a-select-option>
                </a-select>
              </a-form-item>
            </section>
            <section v-if="$store.getters.features.kubernetesclusterexperimentalfeaturesenabled" v-show="wizardStep === 3" class="mold-form-full">
              <h3 class="network-form-group-label">{{ $t('label.private.registry') }}</h3>
              <a-form-item name="privateregistry" ref="privateregistry" :label="$t('label.private.registry')">
                  <template #label>
                    <tooltip-label :title="$t('label.private.registry')" :tooltip="apiParams.dockerregistryurl?.description || ''"/>
                  </template>
                  <a-switch v-model:checked="form.privateregistry" />
              </a-form-item>
              <div v-if="form.privateregistry" class="mold-form-grid mold-form-full">
                <a-form-item class="mold-form-full" name="dockerregistryurl" ref="dockerregistryurl">
                    <template #label>
                      <tooltip-label :title="$t('label.url')" :tooltip="apiParams.dockerregistryurl.description"/>
                    </template>
                    <a-input
                      v-model:value="form.dockerregistryurl"
                      :placeholder="$t('label.url')"/>
                </a-form-item>
                <a-form-item name="dockerregistryusername" ref="dockerregistryusername">
                    <template #label>
                      <tooltip-label :title="$t('label.username')" :tooltip="apiParams.dockerregistryusername.description"/>
                    </template>
                    <a-input
                      v-model:value="form.dockerregistryusername"
                      :placeholder="$t('label.username')"/>
                </a-form-item>
                <a-form-item name="dockerregistrypassword" ref="dockerregistrypassword">
                    <template #label>
                      <tooltip-label :title="$t('label.password')" :tooltip="apiParams.dockerregistrypassword.description"/>
                    </template>
                    <a-input-password
                      v-model:value="form.dockerregistrypassword"
                      :placeholder="$t('label.password')"/>
                </a-form-item>
              </div>
            </section>
            <a-alert v-if="wizardStep === 3 && !form.advancedmode" class="mold-form-full" type="info" show-icon :message="$t('message.kubernetes.ui.options')" />
            <KubernetesCreateReview v-if="wizardStep === 4" class="mold-form-full" :name="form.name" :items="createSummary" />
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
        <div :span="24" class="action-button">
          <a-button @click="closeAction">{{ $t('label.cancel') }}</a-button>
          <a-button v-if="wizardStep > 0" :disabled="loading" @click="wizardStep--">{{ $t('label.previous') }}</a-button>
          <a-button :loading="loading" :disabled="wizardStep >= 3 && cniSelectionBlocked" ref="submit" type="primary" @click="handleSubmit">
            {{ $t(wizardStep === 4 ? 'label.kubernetes.ui.create' : 'label.next') }}
          </a-button>
        </div>
      </a-form>
    </a-spin>
  </div>
</template>

<script>
import KubernetesCreateSummary from '@/components/view/KubernetesCreateSummary'
import KubernetesCreateReview from '@/components/view/KubernetesCreateReview'
import KubernetesWizardSteps from '@/views/compute/wizard/KubernetesWizardSteps'
import scrollActivity from '@/utils/scrollActivity'
import { ref, reactive, toRaw } from 'vue'
import { getAPI, postAPI } from '@/api'
import { mixinForm } from '@/utils/mixin'
import ResourceIcon from '@/components/view/ResourceIcon'
import TooltipLabel from '@/components/widgets/TooltipLabel'
import UserDataSelection from '@views/compute/wizard/UserDataSelection'
import CniVariableTools from './CniVariableTools'
import OwnershipSelection from '@/views/compute/wizard/OwnershipSelection'
import ExternalKubernetesCluster from '@/views/compute/ExternalKubernetesCluster'
import KubernetesStoragePreflight from '@/views/compute/KubernetesStoragePreflight'
import KubernetesNodeComputeInputs from '@/views/compute/wizard/KubernetesNodeComputeInputs'

export default {
  directives: { scrollActivity },
  name: 'CreateKubernetesCluster',
  mixins: [mixinForm],
  components: {
    KubernetesCreateSummary,
    KubernetesCreateReview,
    KubernetesWizardSteps,
    KubernetesStoragePreflight,
    KubernetesNodeComputeInputs,
    ExternalKubernetesCluster,
    TooltipLabel,
    ResourceIcon,
    UserDataSelection,
    CniVariableTools,
    OwnershipSelection
  },
  props: {},
  data () {
    return {
      form: {},
      clusterType: 'CloudManaged',
      wizardStep: 0,
      zones: [],
      zoneLoading: false,
      selectedZone: {},
      kubernetesVersions: [],
      kubernetesVersionLoading: false,
      selectedKubernetesVersion: {},
      serviceOfferings: [],
      nodeComputeValues: { control: {}, worker: {}, etcd: {} },
      nodeComputeErrors: false,
      serviceOfferingLoading: false,
      networks: [],
      networkLoading: false,
      keyPairs: [],
      keyPairLoading: false,
      loading: false,
      templates: [],
      templateLoading: false,
      selectedZoneHypervisors: [],
      hypervisorLoading: false,
      configLoading: false,
      cniSelectionReady: false,
      selectedCni: null,
      cniConfigParams: [],
      cniConfigValues: {},
      cniVariableErrors: false,
      userDataParamCols: [
        {
          title: this.$t('label.key'),
          dataIndex: 'key'
        },
        {
          title: this.$t('label.value'),
          dataIndex: 'value',
          key: 'value'
        }
      ],
      cksNetworkOfferingName: null,
      cksNetworkOffering: null,
      asNumbersZone: [],
      asNumberLoading: false,
      selectedAsNumber: 0,
      affinityGroups: [],
      affinityGroupLoading: false,
      controlAffinityGroups: [],
      workerAffinityGroups: [],
      etcdAffinityGroups: [],
      owner: {}
    }
  },
  beforeCreate () {
    this.apiParams = this.$getApiParams('createKubernetesCluster')
  },
  created () {
    this.emptyEntry = {
      id: null,
      name: ''
    }
    this.networks = [this.emptyEntry]
    this.keyPairs = [this.emptyEntry]
    this.initForm()
    this.fetchData()
  },
  computed: {
    cniOwner () {
      return this.isAdmin() ? this.owner : { ...this.$store.getters.userInfo, projectid: this.$store.getters.project?.id }
    },
    cniScopeKey () {
      const owner = this.cniOwner
      return JSON.stringify([owner.account, owner.domainid, owner.projectid, this.selectedZone?.id, Boolean(this.form.advancedmode)])
    },
    cniMissingValues () { return this.cniConfigParams.filter(row => row.key !== 'AS_NUMBER' && this.cniConfigValues[row.key] === undefined).map(row => row.key) },
    cniSelectionBlocked () {
      return Boolean(this.form.advancedmode && this.form.cniconfigurationid &&
        (!this.cniSelectionReady || !this.$store.getters.apis?.listCniConfiguration))
    },
    customComputeRoles () {
      if (!this.apiParams.nodecomputespecs) return []
      const roles = ['control', 'worker']
      if (this.form.advancedmode && Number(this.form.etcdnodes) > 0) roles.push('etcd')
      return roles.filter(role => this.effectiveNodeOffering(role)?.iscustomized)
    },
    createSummary () {
      const f = this.form
      const base = this.serviceOfferings[f.serviceofferingid]
      const counts = { control: f.haenable ? Number(f.controlnodes || 3) : 1, worker: Number(f.size || 1), etcd: f.advancedmode ? Number(f.etcdnodes || 0) : 0 }
      let cpu = 0
      let memory = 0
      const custom = []
      for (const [role, count] of Object.entries(counts)) {
        const offering = this.effectiveNodeOffering(role)
        const fields = this.customComputeRoles.includes(role) ? this.nodeComputeFields(role) : []
        const shape = fields.length ? Object.fromEntries(fields.map(field => [field.key, field.value])) : offering
        cpu += Number(shape?.cpunumber || 0) * count
        memory += Number(shape?.memory || 0) * count
        if (fields.length) {
          const label = 'label.kubernetes.node.' + role
          custom.push({
            label,
            group: 'label.kubernetes.ui.step.nodes',
            value: fields.every(field => field.valid)
              ? `${offering.name} · ${shape.cpunumber} vCPU · ${shape.cpuspeed} MHz · ${shape.memory} MB`
              : '—'
          })
        }
      }
      return [
        { label: 'label.kubernetesversionid', group: 'label.kubernetes.ui.step.basic', value: this.selectedKubernetesVersion?.name },
        { label: 'label.zoneid', group: 'label.kubernetes.ui.step.basic', value: this.selectedZone?.name },
        { label: 'label.clustertype', group: 'label.kubernetes.ui.step.basic', value: this.$t('label.cloud.managed') },
        { label: 'label.serviceofferingid', group: 'label.kubernetes.ui.step.nodes', value: base?.name },
        { label: 'label.size', group: 'label.kubernetes.ui.step.nodes', value: this.$t('label.kubernetes.node.control') + ': ' + counts.control + ' / ' + this.$t('label.kubernetes.node.worker') + ': ' + counts.worker + ' / etcd: ' + counts.etcd },
        ...custom,
        { label: 'label.cks.cluster.total.allocated.resources', group: 'label.kubernetes.ui.step.nodes', value: cpu + ' vCPU · ' + memory.toLocaleString() + ' MB' },
        { label: 'label.noderootdisksize', group: 'label.kubernetes.ui.step.nodes', value: (f.noderootdisksize || 8) + ' GiB × ' + (counts.control + counts.worker + counts.etcd) },
        { label: 'label.networkid', group: 'label.kubernetes.ui.step.network', value: this.networks[f.networkid]?.name || this.$t('label.automatic') },
        { label: 'label.enable.csi', group: 'label.kubernetes.ui.step.options', value: this.$t(f.enablecsi ? 'label.enabled' : 'label.disabled') },
        { label: 'label.cniconfiguration', group: 'label.kubernetes.ui.step.options', value: f.advancedmode && this.selectedCni ? this.selectedCni.name : this.$t('label.noselect') }
      ]
    },
    storageNodeOfferings () {
      const base = this.serviceOfferings[this.form.serviceofferingid]
      const roles = this.form.advancedmode
        ? [['control', 'controlofferingid'], ['worker', 'workerofferingid'], ...(this.form.etcdnodes > 0 ? [['etcd', 'etcdofferingid']] : [])]
        : [['control/worker', 'serviceofferingid']]
      return roles.map(([role, field]) => ({ role, offering: this.serviceOfferings[this.form[field]] || base })).filter(item => item.offering)
    }
  },
  watch: {
    cniScopeKey () {
      this.cniSelectionReady = false
      this.updateCniConfig('0')
    }
  },
  methods: {
    initForm () {
      this.formRef = ref()
      this.form = reactive({
        controlnodes: 3,
        size: 1,
        noderootdisksize: 8,
        hypervisor: null
      })
      this.rules = reactive({
        name: [{ required: true, message: this.$t('message.error.kubecluster.name') }],
        zoneid: [{ required: true, message: this.$t('message.error.zone.for.cluster') }],
        kubernetesversionid: [{ required: true, message: this.$t('message.error.version.for.cluster') }],
        serviceofferingid: [{ required: true, message: this.$t('message.error.serviceoffering.for.cluster') }],
        noderootdisksize: [
          {
            validator: async (rule, value) => {
              if (value && (isNaN(value) || value < 8)) {
                return Promise.reject(this.$t('message.validate.min').replace('{0}', '8GB'))
              }
              return Promise.resolve()
            }
          }
        ],
        size: [
          {
            required: true,
            message: this.$t('message.error.size.for.cluster')
          },
          { type: 'number', validator: this.validateNumber }
        ],
        dockerregistryusername: [{ required: true, message: this.$t('label.required') }],
        dockerregistrypassword: [{ required: true, message: this.$t('label.required') }],
        dockerregistryurl: [{ required: true, message: this.$t('label.required') }],
        controlnodes: [
          { required: true, message: this.$t('message.error.input.value') },
          {
            validator: async (rule, value) => {
              if (value && (isNaN(value) || value < 2)) {
                return Promise.reject(this.$t('message.validate.number'))
              }
              return Promise.resolve()
            }
          }
        ]
      })
    },
    fetchData () {
      this.fetchZoneData()
      if (!this.isAdmin()) {
        this.fetchKeyPairData()
      }
      this.fetchCksTemplates()
      this.fetchCKSNetworkOfferingName()
    },
    fetchAffinityGroups () {
      this.affinityGroups = []
      this.controlAffinityGroups = []
      this.workerAffinityGroups = []
      this.etcdAffinityGroups = []
      const params = {}
      if (!this.isObjectEmpty(this.selectedZone)) {
        params.zoneid = this.selectedZone.id
      }
      if (this.owner.account) {
        params.account = this.owner.account
        params.domainid = this.owner.domainid
      } else if (this.owner.projectid) {
        params.projectid = this.owner.projectid
      }
      this.affinityGroupLoading = true
      getAPI('listAffinityGroups', params).then(json => {
        const groups = json.listaffinitygroupsresponse.affinitygroup
        if (this.arrayHasItems(groups)) {
          this.affinityGroups = groups.filter(group => group.type !== 'ExplicitDedication')
        }
      }).finally(() => {
        this.affinityGroupLoading = false
      })
    },
    isValidValueForKey (obj, key) {
      return key in obj && obj[key] != null
    },
    isASNumberRequired () {
      return !this.isObjectEmpty(this.cksNetworkOffering) && this.cksNetworkOffering.specifyasnumber && this.cksNetworkOffering.routingmode && this.cksNetworkOffering.routingmode.toLowerCase() === 'dynamic'
    },
    arrayHasItems (array) {
      return array !== null && array !== undefined && Array.isArray(array) && array.length > 0
    },
    isObjectEmpty (obj) {
      return !(obj !== null && obj !== undefined && Object.keys(obj).length > 0 && obj.constructor === Object)
    },
    isUserAllowedToListCniConfig () {
      return Boolean('listCniConfiguration' in this.$store.getters.apis)
    },
    fetchZoneData () {
      const params = {}
      this.zoneLoading = true
      params.showicon = true
      getAPI('listZones', params).then(json => {
        var listZones = json.listzonesresponse.zone
        if (listZones) {
          listZones = listZones.filter(x => x.allocationstate === 'Enabled')
          this.zones = this.zones.concat(listZones)
        }
      }).finally(() => {
        this.zoneLoading = false
        if (this.arrayHasItems(this.zones)) {
          this.form.zoneid = 0
          this.handleZoneChange(this.zones[0])
        }
      })
    },
    handleZoneChange (zone) {
      this.selectedZone = zone
      this.fetchKubernetesVersionData()
      this.fetchZoneHypervisors()
      this.fetchZoneASNumbers()
      if (!this.isAdmin()) {
        this.fetchNetworkData()
        this.fetchAffinityGroups()
      }
    },
    handleASNumberChange (selectedIndex) {
      this.selectedAsNumber = this.asNumbersZone[selectedIndex].asnumber
      this.form.asnumber = this.selectedAsNumber
    },
    fetchKubernetesVersionData () {
      this.kubernetesVersions = []
      const params = {}
      if (!this.isObjectEmpty(this.selectedZone)) {
        params.zoneid = this.selectedZone.id
      }
      this.kubernetesVersionLoading = true
      getAPI('listKubernetesSupportedVersions', params).then(json => {
        const versionObjs = json.listkubernetessupportedversionsresponse.kubernetessupportedversion
        if (this.arrayHasItems(versionObjs)) {
          for (var i = 0; i < versionObjs.length; i++) {
            if (versionObjs[i].state === 'Enabled' && versionObjs[i].isostate === 'Ready') {
              this.kubernetesVersions.push(versionObjs[i])
            }
          }
        }
      }).finally(() => {
        this.kubernetesVersionLoading = false
        if (this.arrayHasItems(this.kubernetesVersions)) {
          this.form.kubernetesversionid = 0
          this.handleKubernetesVersionChange(this.kubernetesVersions[0])
        }
      })
    },
    handleKubernetesVersionChange (version) {
      this.selectedKubernetesVersion = version
      this.fetchServiceOfferingData()
    },
    effectiveNodeOffering (role) {
      const base = this.serviceOfferings[this.form.serviceofferingid]
      return this.form.advancedmode ? this.serviceOfferings[this.form[role + 'offeringid']] || base : base
    },
    nodeComputeFields (role) {
      const offering = this.effectiveNodeOffering(role)
      if (!offering) return []
      const stored = this.nodeComputeValues[role]
      const values = stored.offeringId === offering.id ? stored : {}
      const version = this.selectedKubernetesVersion
      const fields = [
        { key: 'cpunumber', label: 'label.cpunumber', min: Math.max(2, version?.mincpunumber || 0, offering.mincpunumber || 0), max: Number(offering.maxcpunumber) || 2147483647 },
        { key: 'cpuspeed', label: 'label.cpuspeed', min: 1, max: 2147483647 },
        { key: 'memory', label: 'label.memory', unit: 'MB', min: Math.max(2048, version?.minmemory || 0, offering.minmemory || 0), max: Number(offering.maxmemory) || 2147483647 }
      ]
      return fields.map(field => {
        const fixed = Number(offering[field.key]) || null
        const value = fixed ?? values[field.key]
        const valid = Number.isInteger(value) && value >= field.min && value <= field.max
        return { ...field, fixed, value, valid }
      })
    },
    setNodeComputeValue (role, key, value) {
      const offeringId = this.effectiveNodeOffering(role).id
      const previous = this.nodeComputeValues[role]
      this.nodeComputeValues[role] = { ...(previous.offeringId === offeringId ? previous : {}), offeringId, [key]: value }
    },
    validateNodeCompute () {
      const valid = this.customComputeRoles.every(role => this.nodeComputeFields(role).every(field => field.valid))
      this.nodeComputeErrors = !valid
      if (!valid) this.$message.error(this.$t('message.kubernetes.custom.compute.invalid'))
      return valid
    },
    fetchServiceOfferingData () {
      this.serviceOfferings = []
      const params = {}
      params.kvdoenable = false
      this.serviceOfferingLoading = true
      getAPI('listServiceOfferings', params).then(json => {
        var items = json.listserviceofferingsresponse.serviceoffering
        const minCpu = Math.max(2, this.selectedKubernetesVersion?.mincpunumber || 0)
        const minMemory = Math.max(2048, this.selectedKubernetesVersion?.minmemory || 0)
        this.serviceOfferings = (items || []).filter(offering => {
          if (offering.iscustomized === false) {
            return offering.cpunumber >= minCpu && offering.memory >= minMemory
          }
          if (!this.apiParams.nodecomputespecs || !offering.iscustomized) return false
          const cpu = offering.cpunumber || offering.maxcpunumber || Infinity
          const memory = offering.memory || offering.maxmemory || Infinity
          return cpu >= minCpu && memory >= minMemory
        })
      }).finally(() => {
        this.serviceOfferingLoading = false
        if (this.arrayHasItems(this.serviceOfferings)) {
          this.form.serviceofferingid = 0
          this.form.controlofferingid = undefined
          this.form.workerofferingid = undefined
          this.form.etcdofferingid = undefined
        }
      })
    },
    isAdmin () {
      return this.$store.getters.userInfo.roletype === 'Admin'
    },
    isAdminOrDomainAdmin () {
      return ['Admin', 'DomainAdmin'].includes(this.$store.getters.userInfo.roletype)
    },
    fetchOwnerOptions (ownerOptions) {
      this.owner = {}
      if (ownerOptions.selectedAccountType === 'Account') {
        if (!ownerOptions.selectedAccount) {
          return
        }
        this.owner.account = ownerOptions.selectedAccount
        this.owner.domainid = ownerOptions.selectedDomain
      } else if (ownerOptions.selectedAccountType === 'Project') {
        if (!ownerOptions.selectedProject) {
          return
        }
        this.owner.projectid = ownerOptions.selectedProject
      }
      this.fetchNetworkData()
      this.fetchKeyPairData()
      this.fetchAffinityGroups()
    },
    fetchCksTemplates () {
      var filters = []
      if (this.isAdminOrDomainAdmin()) {
        filters = ['all']
      } else {
        filters = ['self', 'featured', 'community']
      }
      this.templateLoading = true
      this.templates = []
      return Promise.all(filters.map(templatefilter => getAPI('listTemplates', {
        templatefilter,
        forcks: true,
        isready: true
      }))).then(responses => {
        const seen = new Set()
        this.templates = responses.flatMap(json => json?.listtemplatesresponse?.template || [])
          .filter(template => {
            if (seen.has(template.id)) return false
            seen.add(template.id)
            return true
          })
      }).catch(() => {
        this.templates = []
      }).finally(() => {
        this.templateLoading = false
      })
    },
    fetchNetworkData () {
      const params = {}
      if (!this.isObjectEmpty(this.selectedZone)) {
        params.zoneid = this.selectedZone.id
      }
      if (this.owner.account) {
        params.account = this.owner.account
        params.domainid = this.owner.domainid
      } else if (this.owner.projectid) {
        params.projectid = this.owner.projectid
      }
      this.networkLoading = true
      this.networks = []
      getAPI('listNetworks', params).then(json => {
        var listNetworks = json.listnetworksresponse.network
        if (this.arrayHasItems(listNetworks)) {
          listNetworks = listNetworks.filter(n => n.type !== 'L2')
          this.networks = listNetworks
        }
      }).finally(() => {
        this.networkLoading = false
        this.networks = [this.emptyEntry].concat(this.networks)
        if (this.arrayHasItems(this.networks)) {
          this.form.networkid = 0
        }
      })
    },
    fetchKeyPairData () {
      const params = {}
      if (this.owner.account) {
        params.account = this.owner.account
        params.domainid = this.owner.domainid
      } else if (this.owner.projectid) {
        params.projectid = this.owner.projectid
      }
      this.keyPairLoading = true
      this.keyPairs = [this.emptyEntry]
      getAPI('listSSHKeyPairs', params).then(json => {
        const listKeyPairs = json.listsshkeypairsresponse.sshkeypair
        if (this.arrayHasItems(listKeyPairs)) {
          for (var i = 0; i < listKeyPairs.length; i++) {
            this.keyPairs.push({
              id: listKeyPairs[i].id,
              name: listKeyPairs[i].name,
              description: listKeyPairs[i].name
            })
          }
        }
      }).finally(() => {
        this.keyPairLoading = false
        if (this.arrayHasItems(this.keyPairs)) {
          this.form.keypair = 0
        }
      })
    },
    fetchZoneHypervisors () {
      const params = {
        zoneid: this.selectedZone.id
      }
      this.hypervisorLoading = true

      return getAPI('listHypervisors', params).then(json => {
        const listResponse = json.listhypervisorsresponse.hypervisor || []
        this.selectedZoneHypervisors = listResponse.filter(hypervisor => hypervisor.name !== 'External')
        if (this.form.hypervisor == null && this.selectedZoneHypervisors.length === 1) this.form.hypervisor = 0
      }).finally(() => {
        this.hypervisorLoading = false
      })
    },
    handleZoneHypervisorChange (index) {
      this.form.hypervisor = index
    },
    fetchCKSNetworkOfferingName () {
      const params = {
        name: 'cloud.kubernetes.cluster.network.offering'
      }
      this.configLoading = true
      getAPI('listConfigurations', params).then(json => {
        if (json.listconfigurationsresponse.configuration !== null) {
          const config = json.listconfigurationsresponse.configuration[0]
          if (config && config.name === params.name) {
            this.cksNetworkOfferingName = config.value
          }
        }
      }).then(() => {
        this.fetchCKSNetworkOffering(this.cksNetworkOfferingName)
      }).finally(() => {
        this.configLoading = false
      })
    },
    fetchCKSNetworkOffering (offeringName) {
      return new Promise((resolve, reject) => {
        const args = {
          name: offeringName
        }

        getAPI('listNetworkOfferings', args).then(json => {
          const listNetworkOfferings = json.listnetworkofferingsresponse.networkoffering || []
          resolve(listNetworkOfferings)
          this.cksNetworkOffering = listNetworkOfferings[0] || {}
        }).catch(error => {
          resolve(error)
        })
      })
    },
    fetchZoneASNumbers () {
      const params = {}
      params.zoneid = this.selectedZone.id
      params.isallocated = false
      getAPI('listASNumbers', params).then(json => {
        this.asNumbersZone = json.listasnumbersresponse.asnumber
      })
    },
    updateCniConfig (id, item) {
      this.form.cniconfigurationid = id && id !== '0' && item?.id === id ? id : undefined
      this.selectedCni = this.form.cniconfigurationid ? item : null
      this.cniConfigParams = []
      this.cniVariableErrors = false
      this.cniConfigValues = Object.create(null)
      const keys = typeof this.selectedCni?.params === 'string'
        ? [...new Set(this.selectedCni.params.split(',').map(key => key.trim()).filter(Boolean))] : []
      this.cniConfigParams = keys.map((key, index) => ({ id: index, key }))
    },
    validateCniValues () {
      if (!this.form.advancedmode || !this.form.cniconfigurationid || !this.cniMissingValues.length) return true
      this.cniVariableErrors = true; this.$message.error(this.$t('message.cni.variables.missing', { names: this.cniMissingValues.join(', ') })); return false
    },
    async nextWizardStep () {
      if (this.wizardStep === 1 && !this.validateNodeCompute()) return
      if (this.wizardStep === 3 && (this.cniSelectionBlocked || !this.validateCniValues())) return
      const fields = [
        ['name', 'zoneid', 'hypervisor', 'kubernetesversionid'],
        ['serviceofferingid', 'noderootdisksize', 'controlnodes', 'size', 'controlofferingid', 'workerofferingid', 'etcdnodes', 'etcdofferingid'],
        ['networkid', 'asnumber', 'externalloadbalanceripaddress'],
        ['cniconfigurationid']
      ][this.wizardStep]
      try { await this.formRef.value.validateFields(fields); this.wizardStep++ } catch (error) { if (error.errorFields?.length) this.formRef.value.scrollToField(error.errorFields[0].name) }
    },
    handleSubmit (e) {
      if (e && e.preventDefault) e.preventDefault()
      if (this.wizardStep < 4) { this.nextWizardStep(); return }
      if (this.loading) return
      if (this.cniSelectionBlocked || !this.validateCniValues() || !this.validateNodeCompute()) return
      const selectionScope = this.cniScopeKey
      const selectedId = this.form.cniconfigurationid
      this.loading = true
      return this.formRef.value.validate().then(() => {
        if (selectionScope !== this.cniScopeKey || selectedId !== this.form.cniconfigurationid || this.cniSelectionBlocked) {
          throw new Error(this.$t('message.userdata.selection.missing'))
        }
        const formRaw = toRaw(this.form)
        const values = this.handleRemoveFields(formRaw)
        this.loading = true
        const params = {
          name: values.name,
          description: values.description,
          zoneid: this.zones[values.zoneid].id,
          kubernetesversionid: this.kubernetesVersions[values.kubernetesversionid].id,
          serviceofferingid: this.serviceOfferings[values.serviceofferingid].id,
          size: values.size,
          clustertype: 'CloudManaged'
        }
        if (this.owner.account) {
          params.account = this.owner.account
          params.domainid = this.owner.domainid
        } else if (this.owner.projectid) {
          params.projectid = this.owner.projectid
        }
        if (values.hypervisor !== null) {
          params.hypervisor = this.selectedZoneHypervisors[values.hypervisor].name.toLowerCase()
        }
        this.customComputeRoles.forEach((role, index) => {
          params[`nodecomputespecs[${index}].node`] = role
          for (const field of this.nodeComputeFields(role)) {
            params[`nodecomputespecs[${index}].${field.key}`] = field.value
          }
        })
        var advancedOfferings = 0
        if (this.isValidValueForKey(values, 'advancedmode') && values.advancedmode && this.isValidValueForKey(values, 'controlofferingid') && this.arrayHasItems(this.serviceOfferings) && this.serviceOfferings[values.controlofferingid].id != null) {
          params['nodeofferings[' + advancedOfferings + '].node'] = 'control'
          params['nodeofferings[' + advancedOfferings + '].offering'] = this.serviceOfferings[values.controlofferingid].id
          advancedOfferings++
        }
        if (this.isValidValueForKey(values, 'advancedmode') && values.advancedmode && this.isValidValueForKey(values, 'workerofferingid') && this.arrayHasItems(this.serviceOfferings) && this.serviceOfferings[values.workerofferingid].id != null) {
          params['nodeofferings[' + advancedOfferings + '].node'] = 'worker'
          params['nodeofferings[' + advancedOfferings + '].offering'] = this.serviceOfferings[values.workerofferingid].id
          advancedOfferings++
        }
        if (this.isValidValueForKey(values, 'advancedmode') && values.advancedmode && this.isValidValueForKey(values, 'etcdnodes') && values.etcdnodes > 0) {
          params.etcdnodes = values.etcdnodes
          if (this.isValidValueForKey(values, 'etcdofferingid') && this.arrayHasItems(this.serviceOfferings) && this.serviceOfferings[values.etcdofferingid].id != null) {
            params['nodeofferings[' + advancedOfferings + '].node'] = 'etcd'
            params['nodeofferings[' + advancedOfferings + '].offering'] = this.serviceOfferings[values.etcdofferingid].id
            advancedOfferings++
          }
        }
        var advancedTemplates = 0
        if (this.isValidValueForKey(values, 'advancedmode') && values.advancedmode && this.isValidValueForKey(values, 'controltemplateid') && this.arrayHasItems(this.templates) && this.templates[values.controltemplateid].id != null) {
          params['nodetemplates[' + advancedTemplates + '].node'] = 'control'
          params['nodetemplates[' + advancedTemplates + '].template'] = this.templates[values.controltemplateid].id
          advancedTemplates++
        }
        if (this.isValidValueForKey(values, 'advancedmode') && values.advancedmode && this.isValidValueForKey(values, 'workertemplateid') && this.arrayHasItems(this.templates) && this.templates[values.workertemplateid].id != null) {
          params['nodetemplates[' + advancedTemplates + '].node'] = 'worker'
          params['nodetemplates[' + advancedTemplates + '].template'] = this.templates[values.workertemplateid].id
          advancedTemplates++
        }
        if (this.isValidValueForKey(values, 'advancedmode') && values.advancedmode && this.isValidValueForKey(values, 'etcdnodes') && values.etcdnodes > 0) {
          params.etcdnodes = values.etcdnodes
          if (this.isValidValueForKey(values, 'etcdtemplateid') && this.arrayHasItems(this.templates) && this.templates[values.etcdtemplateid].id != null) {
            params['nodetemplates[' + advancedTemplates + '].node'] = 'etcd'
            params['nodetemplates[' + advancedTemplates + '].template'] = this.templates[values.etcdtemplateid].id
            advancedTemplates++
          }
        }
        if (values.advancedmode) {
          let affinityIndex = 0
          const addAffinityGroups = (nodeType, groups) => {
            if (groups && groups.length > 0) {
              params[`nodeaffinitygroups[${affinityIndex}].node`] = nodeType
              params[`nodeaffinitygroups[${affinityIndex}].affinitygroup`] = groups.join(',')
              affinityIndex++
            }
          }
          addAffinityGroups('control', this.controlAffinityGroups)
          addAffinityGroups('worker', this.workerAffinityGroups)
          if (values.etcdnodes > 0) {
            addAffinityGroups('etcd', this.etcdAffinityGroups)
          }
        }
        if (this.isValidValueForKey(values, 'noderootdisksize') && values.noderootdisksize > 0) {
          params.noderootdisksize = values.noderootdisksize
        }
        if (this.isValidValueForKey(values, 'haenable') && values.haenable &&
          this.isValidValueForKey(values, 'controlnodes') && values.controlnodes > 0) {
          params.controlnodes = values.controlnodes
        }
        if (this.isValidValueForKey(values, 'externalloadbalanceripaddress') && values.externalloadbalanceripaddress !== '') {
          params.externalloadbalanceripaddress = values.externalloadbalanceripaddress
        }
        if (this.isValidValueForKey(values, 'networkid') && this.arrayHasItems(this.networks) && this.networks[values.networkid].id != null) {
          params.networkid = this.networks[values.networkid].id
        }
        if (this.isValidValueForKey(values, 'keypair') && this.arrayHasItems(this.keyPairs) && this.keyPairs[values.keypair].id != null && this.keyPairs[values.keypair].id !== '') {
          params.keypairid = this.keyPairs[values.keypair].id
          params.keypair = this.keyPairs[values.keypair].name
        }
        if (values.privateregistry) {
          params.dockerregistryusername = values.dockerregistryusername
          params.dockerregistrypassword = values.dockerregistrypassword
          params.dockerregistryurl = values.dockerregistryurl
        }

        if (values.advancedmode && values.cniconfigurationid) {
          params.cniconfigurationid = values.cniconfigurationid
        }

        if (values.enablecsi) {
          params.enablecsi = values.enablecsi
        }
        if (this.apiParams.nvidiaaddonmode && values.advancedmode &&
            ['external', 'off'].includes(values.nvidiaaddonmode)) {
          params.nvidiaaddonmode = values.nvidiaaddonmode
        }

        var idx = 0
        if (values.advancedmode && values.cniconfigurationid) {
          for (const { key } of this.cniConfigParams) {
            const value = this.cniConfigValues[key]
            if (value === undefined || key === 'AS_NUMBER') continue
            params['cniconfigdetails[' + idx + '].' + `${key}`] = value
            idx++
          }
        }
        if ('asnumber' in values && this.isASNumberRequired()) {
          params.asnumber = values.asnumber
        }

        return postAPI('createKubernetesCluster', params).then(json => {
          const jobId = json.createkubernetesclusterresponse.jobid
          this.$pollJob({
            jobId,
            title: this.$t('label.kubernetes.cluster.create'),
            description: values.name,
            loadingMessage: `${this.$t('label.kubernetes.cluster.create')} ${values.name} ${this.$t('label.in.progress')}`,
            catchMessage: this.$t('error.fetching.async.job.result'),
            successMessage: this.$t('message.success.create.kubernetes.cluster') + ' ' + values.name
          })
          this.closeAction()
        }).catch(error => {
          this.$notifyError(error)
        }).finally(() => {
          this.loading = false
        })
      }).catch(error => {
        this.loading = false
        if (error.errorFields?.length) this.formRef.value.scrollToField(error.errorFields[0].name)
        else this.$notifyError(error)
      })
    },
    closeAction () {
      this.$emit('close-action')
    },
    async validateNumber (rule, value) {
      if (value && (isNaN(value) || value <= 0)) {
        return Promise.reject(this.$t('message.validate.number'))
      }
      return Promise.resolve()
    }
  }
}
</script>

<style scoped lang="less">
.form-layout { width: 100%; }
</style>
