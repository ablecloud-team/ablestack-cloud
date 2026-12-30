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
import java.util.UUID;

import org.libvirt.Domain;
import org.libvirt.DomainInfo;
import org.libvirt.Error.ErrorNumber;
import org.libvirt.LibvirtException;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.storage.ExpandVolumeAnswer;
import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;
import com.cloud.resource.CommandWrapper;
import com.cloud.resource.ResourceWrapper;
import com.cloud.storage.VolumeAllocationPolicy;

@ResourceWrapper(handles = ExpandVolumeCommand.class)
public final class LibvirtExpandVolumeCommandWrapper extends CommandWrapper<ExpandVolumeCommand, Answer, LibvirtComputingResource> {
    interface Adapter {
        Map<String, String> capabilities(KVMStoragePool pool, String format);
        Observation inspect(KVMStoragePool pool, ExpandVolumeCommand command, Domain domain) throws Exception;
        void expand(KVMStoragePool pool, ExpandVolumeCommand command, Domain domain) throws Exception;
    }

    static final class Observation {
        final String identity;
        final long bytes;
        final Long allocated;
        final String method;
        final boolean rescan;

        Observation(String identity, long bytes, Long allocated, String method, boolean rescan) {
            this.identity = identity;
            this.bytes = bytes;
            this.allocated = allocated;
            this.method = method;
            this.rescan = rescan;
        }
    }

    private final Adapter injected;

    public LibvirtExpandVolumeCommandWrapper() {
        this(null);
    }

    LibvirtExpandVolumeCommandWrapper(Adapter injected) {
        this.injected = injected;
    }

    private static Adapter adapter(KVMStoragePool pool) {
        if (pool.getType() == com.cloud.storage.Storage.StoragePoolType.RBD) {
            return new RbdExpansionAdapter();
        }
        if (pool.getType() == com.cloud.storage.Storage.StoragePoolType.SharedMountPoint
                || pool.getType() == com.cloud.storage.Storage.StoragePoolType.Filesystem) {
            return new FileExpansionAdapter(pool);
        }
        return null;
    }

    static Map<String, String> capabilities(KVMStoragePool pool, String format) {
        Adapter driver = adapter(pool);
        return driver == null ? Map.of() : driver.capabilities(pool, format);
    }

    private static boolean valid(ExpandVolumeCommand cmd) {
        if (cmd.peerOnly && (!cmd.probe || cmd.online || cmd.vmName != null || !"GFS2".equals(cmd.backend))) {
            return false;
        }
        return cmd.version == ExpandVolumeCommand.VERSION && cmd.volumeId > 0 && cmd.hostId > 0
                && cmd.operationId != null && UUID.fromString(cmd.operationId).toString().equals(cmd.operationId)
                && cmd.poolUuid != null && !cmd.poolUuid.isBlank() && cmd.path != null
                && cmd.path.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,254}")
                && (cmd.probe ? cmd.attempt == 0 && cmd.imageId == null : cmd.attempt > 0 && cmd.imageId != null && !cmd.imageId.isBlank())
                && cmd.currentBytes > 0 && cmd.targetBytes > cmd.currentBytes
                && (!cmd.online || cmd.vmName != null && !cmd.vmName.isBlank());
    }

    @Override
    public Answer execute(ExpandVolumeCommand cmd, LibvirtComputingResource resource) {
        Domain domain = null;
        String stage = "REQUEST";
        try {
            if (!valid(cmd)) {
                return new Answer(cmd, false, "RESIZE_INVALID_REQUEST");
            }
            stage = "POOL";
            KVMStoragePool pool = resource.getStoragePoolMgr().getStoragePoolByUuid(cmd.poolUuid);
            if (pool == null || !cmd.poolUuid.equals(pool.getUuid()) || cmd.backend == null
                    || !cmd.backend.equals(VolumeAllocationPolicy.executionBackend(pool.getType()))) {
                return new Answer(cmd, false, "RESIZE_POOL_CHANGED");
            }
            Adapter driver = injected == null ? adapter(pool) : injected;
            String key = cmd.backend + "/" + cmd.format + "/" + cmd.policy + (cmd.online ? "/ONLINE" : "/OFFLINE");
            if (driver == null || !ExpandVolumeCommand.CAPABILITY.equals(driver.capabilities(pool, cmd.format).get(key))) {
                return new Answer(cmd, false, "RESIZE_CAPABILITY_UNAVAILABLE");
            }
            if (cmd.online && "GFS2".equals(cmd.backend)
                    && !FileExpansionAdapter.liveVersions(resource.getHypervisorLibvirtVersion(), resource.getHypervisorQemuVersion())) {
                return new Answer(cmd, false, "OFFLINE_RESIZE_REQUIRED");
            }
            stage = "DOMAIN";
            if (cmd.vmName != null) {
                try {
                    domain = resource.getLibvirtUtilitiesHelper().getConnectionByVmName(cmd.vmName).domainLookupByName(cmd.vmName);
                    if (domain == null || (cmd.online ? domain.getInfo().state != DomainInfo.DomainState.VIR_DOMAIN_RUNNING
                            : domain.getInfo().state != DomainInfo.DomainState.VIR_DOMAIN_SHUTOFF)) {
                        return new Answer(cmd, false, "RESIZE_DOMAIN_CHANGED");
                    }
                } catch (LibvirtException e) {
                    if (cmd.online || domain != null || e.getError() == null || e.getError().getCode() != ErrorNumber.VIR_ERR_NO_DOMAIN) {
                        throw e;
                    }
                }
            }
            stage = "PREFLIGHT";
            Observation before = driver.inspect(pool, cmd, domain);
            if (before.identity == null || before.identity.isBlank() || before.bytes != cmd.currentBytes
                    || !cmd.probe && !before.identity.equals(cmd.imageId)) {
                return new Answer(cmd, false, "RESIZE_SOURCE_CHANGED");
            }
            if (cmd.probe) {
                return new ExpandVolumeAnswer(cmd, before.identity, before.bytes, before.bytes,
                        ExpandVolumeCommand.PROBE, before.allocated, false);
            }
            stage = "EXPAND";
            driver.expand(pool, cmd, domain);
            stage = "VERIFY";
            Observation after = driver.inspect(pool, cmd, domain);
            if (after.bytes != cmd.targetBytes || !before.identity.equals(after.identity)
                    || after.method == null || after.method.isBlank()) {
                return new Answer(cmd, false, "RESIZE_RESULT_MISMATCH");
            }
            return new ExpandVolumeAnswer(cmd, after.identity, before.bytes, after.bytes, after.method, after.allocated, after.rescan);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // External tool diagnostics can include storage credentials.
            return new Answer(cmd, false, "RESIZE_" + stage + "_FAILED");
        } finally {
            if (domain != null) {
                try {
                    domain.free();
                } catch (LibvirtException ignored) {
                    // A disconnected domain cannot be freed again.
                }
            }
        }
    }
}
