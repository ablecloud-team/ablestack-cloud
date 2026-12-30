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

    @Override
    public Map<String, String> capabilities(KVMStoragePool pool, String format) {
        return storage.expansionCapabilities(pool, format);
    }

    @Override
    public Observation inspect(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        var snapshot = storage.inspectExpansion(pool, cmd.path, cmd.format);
        return new Observation(snapshot.identity, snapshot.bytes, snapshot.allocated, "qemu-preallocation-" + cmd.policy, false);
    }

    @Override
    public void expand(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        storage.expandOffline(pool, cmd);
    }
}
