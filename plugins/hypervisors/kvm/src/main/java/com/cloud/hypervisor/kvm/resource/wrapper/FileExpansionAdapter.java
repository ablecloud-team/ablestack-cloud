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
package com.cloud.hypervisor.kvm.resource.wrapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.libvirt.Domain;

import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.hypervisor.kvm.resource.wrapper.LibvirtExpandVolumeCommandWrapper.Observation;
import com.cloud.hypervisor.kvm.storage.Gfs2VolumeAllocation;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;

final class FileExpansionAdapter implements LibvirtExpandVolumeCommandWrapper.Adapter {
    private final Gfs2VolumeAllocation storage;

    FileExpansionAdapter(KVMStoragePool pool) {
        storage = Gfs2VolumeAllocation.forFilePool(pool);
    }

    static boolean liveVersions(long libvirt, long qemu) {
        return libvirt >= 11010000L && qemu >= 11001004L;
    }

    private String liveLabel(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain, long size) throws Exception {
        if (!"raw".equals(cmd.format) || !"off".equals(cmd.policy) || domain == null || !cmd.vmName.equals(domain.getName())
                || domain.getInfo().state != org.libvirt.DomainInfo.DomainState.VIR_DOMAIN_RUNNING) {
            throw new IOException("Live allocation policy unavailable");
        }
        var parser = new com.cloud.hypervisor.kvm.resource.LibvirtDomainXMLParser();
        if (!parser.parseDomainXML(domain.getXMLDesc(0))) {
            throw new IOException("Live disk inventory unavailable");
        }
        String label = null;
        var path = Path.of(pool.getLocalPath(), cmd.path).toRealPath();
        for (var disk : parser.getDisks()) {
            if (path.toString().equals(disk.getDiskPath())) {
                if (label != null || !"RAW".equalsIgnoreCase(String.valueOf(disk.getDiskFormatType()))) {
                    throw new IOException("Ambiguous or non-RAW disk");
                }
                label = disk.getDiskLabel();
            }
        }
        if (label == null || label.isBlank() || domain.blockInfo(label).getCapacity() != size) {
            throw new IOException("Live disk mismatch");
        }
        var job = domain.getBlockJobInfo(label, 0);
        if (job != null && (job.type != 0 || job.end != 0 || job.cur != 0)) {
            throw new IOException("Live disk busy");
        }
        return label;
    }

    @Override
    public Map<String, String> capabilities(KVMStoragePool pool, String format) {
        var methods = new java.util.HashMap<>(storage.expansionCapabilities(pool, format));
        if (methods.containsKey("GFS2/raw/off/OFFLINE")) {
            methods.put("GFS2/raw/off/ONLINE", ExpandVolumeCommand.CAPABILITY);
        }
        return methods;
    }

    @Override
    public Observation inspect(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        if (cmd.online) {
            var live = storage.inspectLiveRaw(pool, cmd.path);
            liveLabel(pool, cmd, domain, live.bytes);
            return new Observation(live.identity, live.bytes, live.allocated, "libvirt-raw-sparse", true);
        }
        var snapshot = storage.inspectExpansion(pool, cmd.path, cmd.format);
        return new Observation(snapshot.identity, snapshot.bytes, snapshot.allocated, "qemu-preallocation-" + cmd.policy, false);
    }

    @Override
    public void expand(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        if (!cmd.online) {
            storage.expandOffline(pool, cmd);
            return;
        }
        try (var guard = com.cloud.hypervisor.kvm.resource.KvmVmOperationGuard.begin(domain, "volume-resize")) {
            var before = storage.inspectLiveRaw(pool, cmd.path);
            if (cmd.probe || !before.identity.equals(cmd.imageId) || before.bytes != cmd.currentBytes
                    || cmd.targetBytes <= before.bytes || cmd.targetBytes % 1024 != 0) {
                throw new IOException("Stale live disk");
            }
            String label = liveLabel(pool, cmd, domain, before.bytes);
            domain.blockResize(label, cmd.targetBytes >>> 10, 0);
            var after = storage.inspectLiveRaw(pool, cmd.path);
            if (!before.identity.equals(after.identity) || after.bytes != cmd.targetBytes
                    || !label.equals(liveLabel(pool, cmd, domain, after.bytes))) {
                throw new IOException("Live volume result unverified");
            }
        }
    }
}
