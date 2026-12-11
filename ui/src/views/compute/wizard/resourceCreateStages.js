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

const basic = 'label.vm.wizard.basic'
const image = 'label.vm.wizard.stage.image.compute'
const storage = 'label.storage'
const advancedGroup = 'label.vm.wizard.advanced'
const review = 'label.kubernetes.ui.step.review'

export const resourceCreateStages = {
  vm: [
    [0, basic, [0, 16]],
    [3, image, [2, 3, 4]],
    [6, storage, [5, 6, 7, 8, 9]],
    [10, 'label.vm.wizard.stage.network.access', [10, 11, 12]],
    [15, advancedGroup, [13, 14, 15]],
    [17, review, [17]]
  ],
  autoscale: [
    [0, basic, [0, 13]],
    [2, image, [1, 2, 3]],
    [15, storage, [15, 4, 5]],
    [6, 'label.vm.wizard.stage.network.lb', [6, 7, 8]],
    [10, 'label.vm.wizard.stage.scale.out', [10]],
    [11, 'label.vm.wizard.stage.scale.in', [11]],
    [12, advancedGroup, [9, 12]],
    [14, review, [14]]
  ],
  vnf: [
    [0, basic, [0, 11]],
    [2, image, [1, 2, 3]],
    [4, storage, [13, 4, 5]],
    [6, 'label.vm.wizard.stage.network.nic', [6, 7, 8]],
    [10, advancedGroup, [9, 10]],
    [12, review, [12]]
  ]
}

export function groupResourceCreateStages (kind, availableSections) {
  const available = new Set(availableSections.map(section => section.id))
  return resourceCreateStages[kind].map(([id, label, sections]) => ({
    id,
    label,
    sections: sections.filter(section => available.has(section))
  }))
}

export function resourceCreateReview ({ resource, architecture, networkGroup, location = [], pools = [], network = [], advanced = [], policies = [] }) {
  const rows = (group, items) => items
    .filter(([, value]) => value !== undefined && value !== null && value !== '')
    .map(([label, value]) => ({ group, label, value }))
  const disks = resource.disksizetotalgb
  return [
    ...rows('label.kubernetes.ui.step.basic', [['label.zoneid', resource.zonename], ...location]),
    ...rows(image, [
      ['label.arch', architecture || resource.arch],
      ['label.image', resource.isodisplaytext || resource.isoname || resource.templatename],
      ['label.ostypeid', resource.ostypename],
      ['label.serviceofferingid', resource.serviceofferingname]
    ]),
    ...rows(storage, [
      ['label.rootdisk', resource.rootdiskofferingdisplaytext],
      ['label.data.disk', resource.datadiskofferingdisplaytext || resource.diskofferingname],
      ['label.disk.size', typeof disks === 'number' ? disks + ' GB' : disks],
      ...pools
    ]),
    ...rows(networkGroup, [
      ['label.networks', (resource.networks || []).map(network => network.name).filter(Boolean).join(', ')],
      ...network
    ]),
    ...policies.flatMap(([group, items]) => rows(group, items)),
    ...rows(advancedGroup, advanced)
  ]
}
