// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information.
// The ASF licenses this file under the Apache License, Version 2.0.
// You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
// Unless required by law or agreed in writing, software is distributed
// on an AS IS BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND.

const GiB = 1024 ** 3

// File quotas are limits within the filesystem, never additional allocations.
export function sharedFsVolumePlan (form, primaryBytes, offering, blockBytes) {
  const selected = new Set(form.services || [])
  const files = ['NFS', 'SMB'].filter(p => selected.has(p))
  const blocks = ['ISCSI', 'NVME_OF'].filter(p => selected.has(p))
  const primary = files.length ? files.join(' + ') : blocks.shift()
  const rows = [{ protocol: primary, size: primaryBytes / GiB, existing: !!form.useexistingvolume }]
  for (const protocol of blocks) {
    const requested = blockBytes[protocol] || primaryBytes
    const size = offering?.iscustomized ? Math.ceil(requested / GiB) : Number(offering?.disksize)
    rows.push({ protocol, size, dedicated: true })
  }
  const issue = rows.some(r => !Number.isFinite(r.size) || r.size <= 0)
    ? 'capacity'
    : rows.some(r => blockBytes[r.protocol] > r.size * GiB) ? 'undersized' : ''
  const bytes = rows.reduce((sum, row) => sum + row.size * GiB, 0)
  return { rows, issue, bytes, additional: bytes - (form.useexistingvolume ? primaryBytes : 0) }
}

export function availableBacking (volume, owner, zoneId) {
  return volume?.type === 'DATADISK' && volume.state === 'Ready' &&
    !volume.virtualmachineid && !volume.vmname && !volume.attached &&
    volume.zoneid === zoneId && (owner.projectid
    ? volume.projectid === owner.projectid
    : !volume.projectid && (!owner.account || volume.account === owner.account) &&
        (!owner.domainid || volume.domainid === owner.domainid))
}

// Matches ensure_local_smb_user / ensure_local_smb_group in ablestack-storagectl.
export function validLocalSmbName (value) {
  return typeof value === 'string' && /^[A-Za-z0-9_.-]{1,64}$/.test(value)
}
