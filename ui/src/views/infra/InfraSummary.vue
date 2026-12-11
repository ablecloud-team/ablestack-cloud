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
  <a-row :gutter="12" class="infra-summary-root mold-workspace" :class="{ 'is-dark': isDarkMode }">
    <a-col :span="24" class="content-breadcrumb">
      <a-card class="breadcrumb-card breadcrumb-toolbar">
        <div class="breadcrumb-toolbar-row">
          <div class="breadcrumb-toolbar-path">
            <breadcrumb>
              <template #end>
                <a-button
                  :loading="loading"
                  size="small"
                  shape="round"
                  @click="fetchData()" >
                  <template #icon><ReloadOutlined /></template>
                  {{ $t('label.refresh') }}
                </a-button>
              </template>
            </breadcrumb>
          </div>
          <div class="breadcrumb-toolbar-actions">
            <a-button
              type="primary"
              shape="round"
              @click="sslFormVisible = true">
              <template #icon><SafetyCertificateOutlined /></template>
              {{ $t('label.sslcertificates') }}
            </a-button>
          </div>
        </div>
        <a-modal
            v-if="sslFormVisible"
            :title="$t('label.sslcertificates')"
            :visible="sslFormVisible"
            :footer="null"
            :maskClosable="false"
            @cancel="sslModalClose">
            <p>
              {{ $t('message.update.ssl') }}
            </p>
            <a-form
              layout="vertical"
              :ref="formRef"
              :model="form"
              :rules="rules"
              @finish="handleSslFormSubmit"
              v-ctrl-enter="handleSslFormSubmit"
             >
              <a-form-item name="root" ref="root" :required="true">
                <template #label>
                  <tooltip-label :title="$t('label.root.certificate')" :tooltip="apiParams.name.description" tooltipPlacement="bottom"/>
                </template>
                <a-textarea
                  id="rootCert"
                  rows="2"
                  :placeholder="apiParams.name.description"
                  v-focus="true"
                  name="rootCert"
                  v-model:value="form.root"
                ></a-textarea>
              </a-form-item>

              <transition-group name="fadeInUp" tag="div">
                <a-form-item
                  v-for="(item, index) in intermediateCertificates"
                  :key="`key-${index}`"
                  :name="`intermediate${index + 1}`"
                  :ref="`intermediate${index + 1}`"
                  class="intermediate-certificate">
                  <template #label>
                    <tooltip-label :title="$t('label.intermediate.certificate') + ` ${index + 1} `" :tooltip="apiParams.id.description" tooltipPlacement="bottom"/>
                  </template>
                  <a-textarea
                    :id="`intermediateCert${index}`"
                    rows="2"
                    :placeholder="$t('label.intermediate.certificate') + ` ${index + 1}`"
                    :name="`intermediateCert${index}`"
                    v-model:value="form[`intermediate${index + 1}`]"
                  ></a-textarea>
                </a-form-item>
              </transition-group>

              <a-form-item>
                <a-button @click="addIntermediateCert">
                  <plus-circle-outlined />
                  {{ $t('label.add.intermediate.certificate') }}
                </a-button>
              </a-form-item>

              <a-form-item name="server" ref="server" :required="true">
                <template #label>
                  <tooltip-label :title="$t('label.server.certificate')" :tooltip="apiParams.certificate.description" tooltipPlacement="bottom"/>
                </template>
                <a-textarea
                  id="serverCert"
                  rows="2"
                  :placeholder="apiParams.certificate.description"
                  name="serverCert"
                  v-model:value="form.server"
                ></a-textarea>
              </a-form-item>

              <a-form-item name="pkcs" ref="pkcs" :required="true">
                <template #label>
                  <tooltip-label :title="$t('label.pkcs.private.certificate')" :tooltip="apiParams.privatekey.description" tooltipPlacement="bottom"/>
                </template>
                <a-textarea
                  id="pkcsKey"
                  rows="2"
                  :placeholder="apiParams.privatekey.description"
                  name="pkcsKey"
                  v-model:value="form.pkcs"
                ></a-textarea>
              </a-form-item>

              <a-form-item name="dns" ref="dns" :required="true">
                <template #label>
                  <tooltip-label :title="$t('label.domain.suffix')" :tooltip="apiParams.domainsuffix.description" tooltipPlacement="bottom"/>
                </template>
                <a-input
                  id="dnsSuffix"
                  :placeholder="apiParams.domainsuffix.description"
                  name="dnsSuffix"
                  v-model:value="form.dns"
                ></a-input>
              </a-form-item>
              <div :span="24" class="action-button">
                <a-button @click="sslModalClose" class="close-button">
                  {{ $t('label.cancel' ) }}
                </a-button>
                <a-button type="primary" ref="submit" :loading="sslFormSubmitting" @click="handleSslFormSubmit">
                  {{ $t('label.submit' ) }}
                </a-button>
              </div>
            </a-form>
        </a-modal>
      </a-card>
    </a-col>
    <a-col :xs="24" class="workspace-panel" v-scroll-activity="{ label: $t('label.summary') }">
      <div
        ref="summaryLayout"
        class="infra-summary-layout"
        :class="{ 'is-rack-expanded': rackVisualizationExpanded, 'is-resizing': summaryResize }"
        :style="{ '--summary-pane-width': summaryWidth + '%' }"
      >
        <div
          v-show="!rackVisualizationExpanded"
          id="infra-summary-cards"
          class="summary-cards-pane"
          v-scroll-activity="{ label: $t('label.summary') }"
        >
          <h2 class="summary-pane-heading summary-cards-heading">{{ $t('label.summary') }}</h2>
          <div class="summary-cards-list">
            <div
              v-for="group in visibleSummaryGroups"
              :key="group.key"
              class="summary-group"
            >
              <div class="summary-group-header">
                <span class="summary-group-title">{{ getSummaryGroupTitle(group) }}</span>
              </div>
              <a-row :gutter="12">
                <a-col
                  v-for="section in group.items"
                  :key="section"
                  :xs="12"
                  :sm="8"
                  :md="8"
                  class="summary-mini-cell"
                  :style="{ marginBottom: '12px' }"
                >
                  <chart-card :loading="loading" class="summary-mini-card">
                    <div class="chart-card-inner">
                      <router-link :to="{ name: section === 'backuprepositories' ? 'backuprepository' : section.substring(0, section.length - 1) }">
                        <h2>{{ $t(routes[section].title) }}</h2>
                        <h2><render-icon :icon="routes[section].icon" /> {{ stats[section] }}</h2>
                      </router-link>
                    </div>
                  </chart-card>
                </a-col>
              </a-row>
            </div>
          </div>
        </div>
        <div
          v-show="!rackVisualizationExpanded"
          class="summary-pane-divider workspace-resize-handle"
          role="separator"
          tabindex="0"
          aria-orientation="vertical"
          aria-controls="infra-summary-cards"
          :aria-label="$t('label.summary')"
          :aria-valuemin="minSummaryWidth"
          :aria-valuemax="maxSummaryWidth"
          :aria-valuenow="Math.round(summaryWidth)"
          @pointerdown="startSummaryResize"
          @pointermove="resizeSummary"
          @lostpointercapture="summaryResize = null"
          @keydown="resizeSummaryWithKey"
        >
          <span class="workspace-resize-grip" aria-hidden="true"></span>
        </div>
        <div class="rack-visualization-pane" v-scroll-activity="{ label: $t('rackDiagram.title') }">
          <a-card :bordered="false" class="rack-visualization-card">
            <rack-diagram-tab @toggle-expand="rackVisualizationExpanded = $event">
              <template #heading>
                <h2 class="summary-pane-heading">{{ $t('rackDiagram.title') }}</h2>
              </template>
            </rack-diagram-tab>
          </a-card>
        </div>
      </div>
    </a-col>
  </a-row>
</template>

<script>
import scrollActivity from '@/utils/scrollActivity'
import { ref, reactive, toRaw } from 'vue'
import { getAPI, postAPI } from '@/api'
import router from '@/router'

import Breadcrumb from '@/components/widgets/Breadcrumb'
import ChartCard from '@/components/widgets/ChartCard'
import TooltipLabel from '@/components/widgets/TooltipLabel'
import RackDiagramTab from '@/views/infra/zone/RackDiagramTab.vue'

export default {
  name: 'InfraSummary',
  directives: { scrollActivity },
  components: {
    Breadcrumb,
    ChartCard,
    TooltipLabel,
    RackDiagramTab
  },
  data () {
    return {
      loading: true,
      rackVisualizationExpanded: false,
      summaryWidth: 34,
      minSummaryWidth: 26,
      maxSummaryWidth: 46,
      summaryResize: null,
      routes: {},
      sections: ['zones', 'pods', 'clusters', 'hosts', 'storagepools', 'imagestores', 'backuprepositories', 'objectstores', 'systemvms', 'routers', 'cpusockets', 'managementservers', 'alerts', 'ilbvms', 'metrics'],
      summaryGroups: [
        { key: 'configuration', titleParts: ['label.infrastructure', 'label.configuration'], items: ['zones', 'pods', 'clusters'] },
        { key: 'compute', title: 'label.compute', items: ['hosts', 'cpusockets', 'systemvms', 'metrics'] },
        { key: 'network', title: 'label.network', items: ['routers', 'ilbvms'] },
        { key: 'storage', title: 'label.storage', items: ['storagepools', 'imagestores', 'backuprepositories', 'objectstores'] },
        { key: 'incident', title: 'label.alerts', items: ['alerts'] }
      ],
      sslFormVisible: false,
      stats: {},
      intermediateCertificates: [],
      sslFormSubmitting: false,
      maxCerts: 0
    }
  },
  beforeCreate () {
    this.apiParams = this.$getApiParams('uploadCustomCertificate')
  },
  created () {
    this.initForm()
    this.fetchData()
  },
  computed: {
    isDarkMode () {
      return !!this.$store.getters.darkMode
    },
    visibleSummaryGroups () {
      return this.summaryGroups
        .map(group => {
          const items = group.items.filter(section => this.routes[section])
          return { ...group, items }
        })
        .filter(group => group.items.length)
    }
  },
  methods: {
    startSummaryResize (event) {
      if (!event.isPrimary || event.button !== 0 || this.summaryResize) return
      event.preventDefault()
      event.currentTarget.focus({ preventScroll: true })
      event.currentTarget.setPointerCapture(event.pointerId)
      this.summaryResize = {
        pointerId: event.pointerId,
        startX: event.clientX,
        startWidth: this.summaryWidth,
        layoutWidth: this.$refs.summaryLayout.clientWidth
      }
    },
    resizeSummary (event) {
      if (this.summaryResize?.pointerId !== event.pointerId) return
      const { startX, startWidth, layoutWidth } = this.summaryResize
      this.setSummaryWidth(startWidth + (event.clientX - startX) / layoutWidth * 100)
    },
    resizeSummaryWithKey (event) {
      const widths = {
        ArrowLeft: this.summaryWidth - 2,
        ArrowRight: this.summaryWidth + 2,
        Home: this.minSummaryWidth,
        End: this.maxSummaryWidth
      }
      if (!Object.prototype.hasOwnProperty.call(widths, event.key)) return
      event.preventDefault()
      this.setSummaryWidth(widths[event.key])
    },
    setSummaryWidth (width) {
      this.summaryWidth = Math.min(this.maxSummaryWidth, Math.max(this.minSummaryWidth, width))
    },
    getSummaryGroupTitle (group) {
      if (group.titleParts) {
        return group.titleParts.map(key => this.$t(key)).join(' ')
      }
      return this.$t(group.title)
    },
    initForm () {
      this.formRef = ref()
      this.form = reactive({})
      this.rules = reactive({
        root: [{ required: true, message: this.$t('label.required') }],
        server: [{ required: true, message: this.$t('label.required') }],
        pkcs: [{ required: true, message: this.$t('label.required') }],
        dns: [{ required: true, message: this.$t('label.required') }]
      })
    },
    fetchData () {
      this.routes = {}
      for (const section of this.sections) {
        const route = section === 'backuprepositories' ? 'backuprepository' : section.substring(0, section.length - 1)
        // Skip sections the current user cannot access (route not registered)
        if (!router.hasRoute(route)) {
          continue
        }
        if (router.resolve('/' + route).matched[0].redirect === '/exception/404') {
          continue
        }
        const node = router.resolve({ name: route })
        this.routes[section] = {
          title: node.meta.title,
          icon: node.meta.icon
        }
      }
      this.listInfra()
    },
    listInfra () {
      this.loading = true
      getAPI('listInfrastructure').then(json => {
        this.stats = []
        if (json && json.listinfrastructureresponse && json.listinfrastructureresponse.infrastructure) {
          this.stats = json.listinfrastructureresponse.infrastructure
        }
      }).finally(f => {
        this.loading = false
      })
    },

    resetSslFormData () {
      this.formRef.value.resetFields()
      this.intermediateCertificates = []
      this.sslFormSubmitting = false
      this.sslFormVisible = false
    },

    sslModalClose () {
      this.resetSslFormData()
    },

    addIntermediateCert () {
      this.intermediateCertificates.push('')
    },

    pollActionCompletion (jobId, count) {
      getAPI('queryAsyncJobResult', { jobid: jobId }).then(json => {
        const result = json.queryasyncjobresultresponse
        if (result.jobstatus === 1 && this.maxCerts === count) {
          this.$message.success(`${this.$t('label.certificate.upload')}: ${result.jobresult.customcertificate.message}`)
          this.$notification.success({
            message: this.$t('label.certificate.upload'),
            description: result.jobresult.customcertificate.message || this.$t('message.success.certificate.upload')
          })
        } else if (result.jobstatus === 2) {
          this.$notification.error({
            message: this.$t('label.certificate.upload.failed'),
            description: result.jobresult.errortext || this.$t('label.certificate.upload.failed.description'),
            duration: 0
          })
        } else if (result.jobstatus === 0) {
          this.$message
            .loading(`${this.$t('message.certificate.upload.processing')}: ${count}`, 2)
            .then(() => this.pollActionCompletion(jobId, count))
        }
      }).catch(e => {
        console.log(this.$t('error.fetching.async.job.result') + e)
      })
    },

    handleSslFormSubmit () {
      if (this.sslFormSubmitting) return
      this.sslFormSubmitting = true

      this.formRef.value.validate().then(() => {
        const formValues = toRaw(this.form)

        this.maxCerts = 2 + Object.keys(formValues).length
        let count = 1
        let data = {
          id: count,
          certificate: formValues.root,
          domainsuffix: formValues.dns,
          name: 'root'
        }
        postAPI('uploadCustomCertificate', data).then(response => {
          this.pollActionCompletion(response.uploadcustomcertificateresponse.jobid, count)
        }).then(() => {
          this.sslModalClose()
        })

        Object.keys(formValues).forEach(key => {
          if (key.includes('intermediate')) {
            count = count + 1
            const data = {
              id: count,
              certificate: formValues[key],
              domainsuffix: formValues.dns,
              name: key
            }
            postAPI('uploadCustomCertificate', data).then(response => {
              this.pollActionCompletion(response.uploadcustomcertificateresponse.jobid, count)
            }).then(() => {
              this.sslModalClose()
            })
          }
        })

        count = count <= 2 ? 3 : count + 1
        data = {
          id: count,
          certificate: formValues.server,
          domainsuffix: formValues.dns,
          privatekey: formValues.pkcs
        }
        postAPI('uploadCustomCertificate', data).then(response => {
          this.pollActionCompletion(response.uploadcustomcertificateresponse.jobid, count)
        }).then(() => {
          this.sslModalClose()
        })
      }).catch(error => {
        this.formRef.value.scrollToField(error.errorFields[0].name)
      }).finally(() => { this.sslFormSubmitting = false })
    }
  }
}
</script>

<style lang="scss" scoped>

  .infra-summary-root.mold-workspace {
    flex-flow: column nowrap;
  }

  .infra-summary-root > .workspace-panel {
    flex: 1 1 0;
  }

  .breadcrumb-card {
    margin-left: -24px;
    margin-right: -24px;
    margin-top: -16px;
    margin-bottom: 12px;
  }

  .infra-summary-layout {
    display: grid;
    grid-template-columns: var(--summary-pane-width) 12px minmax(0, 1fr);
  }

  .infra-summary-layout.is-rack-expanded {
    grid-template-columns: minmax(0, 1fr);
  }

  .summary-cards-pane {
    min-width: 0;
    border-radius: 12px;
    border: 1px solid #dfe3e8;
    background: linear-gradient(180deg, #f8f9fb 0%, #f3f5f8 100%);
    box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.65);
  }

  .summary-pane-heading {
    margin: 0;
    padding: 9px 16px;
    border-bottom: 1px solid var(--ui-border);
    border-radius: 11px 11px 0 0;
    background: var(--summary-pane-heading-background, #f8f9fb);
    color: var(--ui-text-primary);
    font-size: 14px;
    font-weight: 600;
    line-height: 20px;
  }

  .summary-cards-heading {
    position: sticky;
    top: 0;
    z-index: 2;
  }

  .summary-cards-list {
    container: summary-cards / inline-size;
    padding: 10px;
  }

  @container summary-cards (max-width: 440px) {
    .summary-mini-cell {
      flex: 0 0 50%;
      max-width: 50%;
    }
  }

  .summary-pane-divider {
    cursor: col-resize;
    touch-action: none;

    &:focus-visible {
      outline: none;
    }

    &:focus-visible > .workspace-resize-grip {
      outline: 2px solid var(--ui-focus);
      outline-offset: 2px;
    }
  }

  .infra-summary-layout.is-resizing {
    cursor: col-resize;
    user-select: none;
  }

  @media (min-width: 1201px) {
    .infra-summary-root > .workspace-panel {
      overflow: hidden;
    }

    .infra-summary-layout {
      height: 100%;
      grid-template-rows: minmax(0, 1fr);
    }

    .summary-cards-pane,
    .rack-visualization-pane {
      overflow: auto;
      min-height: 0;
      overscroll-behavior: contain;
    }
  }

  .summary-group {
    padding: 10px 10px 0;
    border: 1px solid rgba(31, 41, 55, 0.08);
    border-radius: 10px;
    background: rgba(255, 255, 255, 0.54);
  }
  .summary-group + .summary-group {
    margin-top: 12px;
  }
  .summary-group-header {
    display: flex;
    align-items: center;
    margin: -2px 2px 10px;
    padding-bottom: 8px;
    border-bottom: 1px solid rgba(31, 41, 55, 0.06);
    color: #111827;
    font-weight: 700;
    font-size: 13px;
    line-height: 18px;
  }
  .summary-group-title {
    position: relative;
    padding-left: 9px;
  }
  .summary-group-title::before {
    content: '';
    position: absolute;
    left: 0;
    top: 4px;
    width: 3px;
    height: 11px;
    border-radius: 2px;
    background: #c7d2df;
  }
  .infra-summary-root.is-dark {
    .summary-cards-pane {
      border-color: #334155;
      background: linear-gradient(180deg, #17202b 0%, #131b24 100%);
      box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.04);
    }
    .summary-cards-heading {
      --summary-pane-heading-background: #17202b;
    }
    .summary-group {
      border-color: rgba(148, 163, 184, 0.18);
      background: rgba(15, 23, 42, 0.46);
    }
    .summary-group-header {
      border-bottom-color: rgba(148, 163, 184, 0.18);
      color: rgba(255, 255, 255, 0.88);
    }
    .summary-group-title::before {
      background: #4f8df7;
    }
    .rack-visualization-card {
      --rack-content-background: #151b24;
      --rack-content-inset: 4px;
      --rack-toolbar-top: 4px;
      --rack-content-bottom: 4px;
      border-color: #334155;
      background: #151b24;
      box-shadow: 0 3px 10px rgba(0, 0, 0, 0.24);
    }
  }
  .rack-visualization-pane {
    min-width: 0;
  }
  .chart-card-inner {
    text-align: center;
    white-space: nowrap;
    overflow: hidden;
  }
  .summary-mini-card :deep(.ant-card-body) {
    padding: 12px 14px 6px !important;
  }
  .summary-mini-card :deep(.chart-card-content) {
    margin-top: -28px;
    margin-bottom: 4px;
  }
  .summary-mini-card :deep(.chart-card-total) {
    margin-top: 2px;
    font-size: 22px;
    line-height: 26px;
    height: 26px;
  }
  .summary-mini-card .chart-card-inner h2 {
    margin: 0;
    line-height: 1.2;
  }
  .summary-mini-card .chart-card-inner h2:first-child {
    font-size: 20px;
  }
  .summary-mini-card .chart-card-inner h2:last-child {
    margin-top: 4px;
    font-size: 28px;
  }
  .rack-visualization-card > :deep(.ant-card-body) {
    padding: 0;
    background: var(--rack-content-background);
    border-radius: inherit;
  }
  .rack-visualization-card {
    --rack-content-background: #f6f8fb;
    --summary-pane-heading-background: var(--rack-content-background);
    --rack-content-inset: 12px;
    --rack-toolbar-top: 10px;
    --rack-content-bottom: 12px;
    border: 1px solid #dfe3e8;
    border-radius: 12px;
    box-shadow: 0 3px 10px rgba(15, 23, 42, 0.05);
  }
  @media (max-width: 1200px) {
    .infra-summary-layout {
      grid-template-columns: minmax(0, 1fr);
      gap: 12px;
    }

    .summary-pane-divider {
      display: none;
    }
  }

  .intermediate-certificate {
    opacity: 1;
    transform: none;
    transition: opacity 0.2s ease 0s, transform 0.5s ease;
    will-change: transform;
  }
  .intermediate-certificate.fadeInUp-enter-active {
    opacity: 0;
    transform: translateY(10px);
    transition: none;
  }
  .controls {
    display: flex;
    justify-content: flex-end;
  }
  .close-button {
    margin-right: 20px;
  }
  .ant-form-item {
    margin-bottom: 10px;
  }
</style>
