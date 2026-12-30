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
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesAnswer;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesCommand;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;
import com.cloud.hypervisor.kvm.storage.RbdVolumeAllocation;
import com.cloud.hypervisor.kvm.storage.Gfs2VolumeAllocation;
import com.cloud.resource.CommandWrapper;
import com.cloud.resource.ResourceWrapper;
import com.cloud.storage.VolumeAllocationPolicy;

@ResourceWrapper(handles = GetVolumeAllocationCapabilitiesCommand.class)
public final class LibvirtGetVolumeAllocationCapabilitiesCommandWrapper extends
        CommandWrapper<GetVolumeAllocationCapabilitiesCommand, Answer, LibvirtComputingResource> {
    @Override public Answer execute(GetVolumeAllocationCapabilitiesCommand command, LibvirtComputingResource resource) {
        try {
            KVMStoragePool pool = resource.getStoragePoolMgr().getStoragePoolByUuid(command.getPoolUuid());
            String backend = VolumeAllocationPolicy.executionBackend(pool.getType());
            if (backend == null) {
                return new Answer(command, false, "ALLOCATION_RUNTIME_POOL_UNSUPPORTED");
            }
            String operation = command.getOperation();
            if ("resize".equals(operation)) {
                Map<String, String> supported = LibvirtExpandVolumeCommandWrapper.capabilities(pool, command.getFormat());
                if ("GFS2".equals(backend) && !FileExpansionAdapter.liveVersions(resource.getHypervisorLibvirtVersion(), resource.getHypervisorQemuVersion())) {
                    supported = new java.util.HashMap<>(supported);
                    supported.keySet().removeIf(key -> key.endsWith("/ONLINE"));
                }
                if (command.getContractVersion() != 1 || !command.getPoolUuid().equals(pool.getUuid()) || supported.isEmpty()) {
                    return new Answer(command, false, "RESIZE_CAPABILITY_UNAVAILABLE");
                }
                return new GetVolumeAllocationCapabilitiesAnswer(command, backend, supported);
            }
            Map<String, String> methods;
            switch (pool.getType()) {
                case Filesystem:
                    methods = Gfs2VolumeAllocation.forFilePool(pool).capabilities(pool, command.getFormat(), operation);
                    break;
                case SharedMountPoint:
                    methods = "import".equals(operation)
                            ? new com.cloud.hypervisor.kvm.storage.Gfs2VolumeImportAllocation().importCapabilities(pool, command.getFormat())
                            : new Gfs2VolumeAllocation().capabilities(pool, command.getFormat(), operation);
                    break;
                case RBD:
                    methods = new RbdVolumeAllocation().capabilities(pool, command.getFormat(), operation);
                    break;
                default:
                    methods = Map.of();
            }
            if (command.getContractVersion() != 1 || methods.isEmpty()) {
                return new Answer(command, false, "ALLOCATION_CAPABILITY_UNAVAILABLE: qualified Local, GFS2 or RBD create/copy requires a prepared pool and installed tools");
            }
            return new GetVolumeAllocationCapabilitiesAnswer(command, backend, methods);
        } catch (Exception e) {
            return new Answer(command, false, "ALLOCATION_CAPABILITY_UNAVAILABLE: " + e.getMessage());
        }
    }
}
