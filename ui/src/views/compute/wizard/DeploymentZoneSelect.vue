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
  <a-select
    show-search
    option-filter-prop="label"
    :placeholder="$t('label.zoneid')"
    class="deployment-zone-select">
    <a-select-option v-for="zone in zones" :key="zone.id" :value="zone.id" :label="zone.name || zone.description || zone.id">
      <resource-icon v-if="zone.icon" :image="zone.icon.base64image" size="1x" class="deployment-zone-icon" />
      <global-outlined v-else class="deployment-zone-icon" />
      {{ zone.name || zone.description || zone.id }}
    </a-select-option>
  </a-select>
</template>

<script>
import ResourceIcon from '@/components/view/ResourceIcon'

export default {
  name: 'DeploymentZoneSelect',
  components: { ResourceIcon },
  props: { zones: { type: Array, required: true } }
}
</script>

<style scoped>
.deployment-zone-select { width: 100%; }
.deployment-zone-icon { margin-inline-end: 5px; }
</style>
