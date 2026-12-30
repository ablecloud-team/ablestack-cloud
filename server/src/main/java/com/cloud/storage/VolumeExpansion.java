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
package com.cloud.storage;

import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.apache.cloudstack.engine.subsystem.api.storage.VolumeInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeService;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesAnswer;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesCommand;
import com.cloud.agent.api.storage.ExpandVolumeAnswer;
import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.storage.VolumeAllocationResizePlan.Mode;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.VirtualMachine;

/** Select the worker from the current placement, never from the last host of a running VM. */
final class VolumeExpansion {
    private final AgentManager agents;
    private final StoragePoolHostDao links;
    private final HostDao hosts;
    private final VolumeResizeJournal journal;

    VolumeExpansion(AgentManager agents, StoragePoolHostDao links, HostDao hosts, VolumeResizeJournal journal) {
        this.agents = agents;
        this.links = links;
        this.hosts = hosts;
        this.journal = journal;
    }

    long select(VolumeAllocationResizePlan plan, StoragePoolVO pool, Volume volume, VirtualMachine vm) {
        Mode mode = vm != null && vm.getState() == VirtualMachine.State.Running ? Mode.ONLINE : Mode.OFFLINE;
        var workers = workers(plan, pool, volume, vm);
        if (!workers.containsKey(mode)) {
            throw new InvalidParameterValueException(mode == Mode.ONLINE && workers.containsKey(Mode.OFFLINE)
                    ? "OFFLINE_RESIZE_REQUIRED" : "ALLOCATION_OPERATION_UNSUPPORTED");
        }
        return workers.get(mode);
    }

    Set<Mode> modes(VolumeAllocationResizePlan plan, StoragePoolVO pool, Volume volume, VirtualMachine vm) {
        return workers(plan, pool, volume, vm).keySet();
    }

    private java.util.Map<Mode, Long> workers(VolumeAllocationResizePlan plan, StoragePoolVO pool, Volume volume, VirtualMachine vm) {
        if (pool == null || pool.getStatus() != StoragePoolStatus.Up || pool.isManaged() || links == null
                || pool.getId() != plan.poolId || volume.getState() != Volume.State.Ready
                || volume.getPath() == null || volume.getPath().isBlank() || volume.getPassphraseId() != null
                || volume.getKmsKeyId() != null || volume.getEncryptFormat() != null
                || !Objects.equals(volume.getInstanceId(), vm == null ? null : vm.getId())) {
            throw new InvalidParameterValueException("ALLOCATION_RESIZE_STATE_UNKNOWN");
        }
        boolean online = vm != null && vm.getState() == VirtualMachine.State.Running;
        if (vm != null && (vm.getHypervisorType() != HypervisorType.KVM ||
                (online ? vm.getHostId() == null : vm.getState() != VirtualMachine.State.Stopped))) {
            throw new InvalidParameterValueException("ALLOCATION_RESIZE_VM_CHANGED");
        }
        List<StoragePoolHostVO> owners = links.listByPoolId(pool.getId());
        if ("LOCAL".equals(plan.backend) && (owners.size() != 1 || pool.getScope() != ScopeType.HOST
                || vm != null && !Objects.equals(owners.get(0).getHostId(), online ? vm.getHostId() : vm.getLastHostId()))) {
            throw new InvalidParameterValueException("ALLOCATION_RESIZE_LOCAL_OWNER_UNKNOWN");
        }
        var qualified = new java.util.EnumMap<Mode, Long>(Mode.class);
        boolean unavailable = false;
        boolean stale = false;
        for (StoragePoolHostVO link : owners) {
            if (online && !Objects.equals(vm.getHostId(), link.getHostId())) {
                continue;
            }
            var host = hosts.findById(link.getHostId());
            if (host == null || host.getStatus() != Status.Up || host.getHypervisorType() != HypervisorType.KVM
                    || host.getDataCenterId() != pool.getDataCenterId()) {
                unavailable = true;
                continue;
            }
            var query = new GetVolumeAllocationCapabilitiesCommand(pool.getUuid(), plan.format, "resize");
            var response = agents.easySend(host.getId(), query);
            if (!(response instanceof GetVolumeAllocationCapabilitiesAnswer) || !response.getResult()) {
                unavailable = true;
                continue;
            }
            var answer = (GetVolumeAllocationCapabilitiesAnswer) response;
            if (answer.getContractVersion() != 1 || !pool.getUuid().equals(answer.getPoolUuid())
                    || !plan.backend.equals(answer.getBackend()) || !plan.format.equals(answer.getFormat())
                    || !"resize".equals(answer.getOperation()) || answer.getMethods() == null) {
                stale = true;
                continue;
            }
            String key = plan.backend + "/" + plan.format + "/" + plan.policy + "/";
            for (Mode mode : List.of(Mode.ONLINE, Mode.OFFLINE)) {
                if (ExpandVolumeCommand.CAPABILITY.equals(answer.getMethods().get(key + mode))) {
                    plan.requireCapability(mode, Set.of(key + mode));
                    qualified.putIfAbsent(mode, host.getId());
                }
            }
        }
        if ((qualified.isEmpty() || "GFS2".equals(plan.backend) && !online) && (stale || unavailable)) {
            throw new InvalidParameterValueException(stale ? "RESIZE_CAPABILITY_STALE" : "RESIZE_AGENT_UNAVAILABLE");
        }
        return qualified;
    }

    void verifyPeers(ExpandVolumeCommand probe, long poolId, String image) {
        if (probe.online || !"GFS2".equals(probe.backend)) {
            return;
        }
        var owners = links.listByPoolId(poolId);
        boolean found = false;
        for (var owner : owners) {
            long peer = owner.getHostId();
            if (peer == probe.hostId) {
                found = true;
                continue;
            }
            var host = hosts.findById(peer);
            if (host == null || host.getStatus() != Status.Up || host.getHypervisorType() != HypervisorType.KVM) {
                throw new InvalidParameterValueException("RESIZE_PEER_UNAVAILABLE");
            }
            var result = agents.easySend(peer, probe);
            if (!(result instanceof ExpandVolumeAnswer) || !((ExpandVolumeAnswer) result).matches(probe)
                    || !image.equals(((ExpandVolumeAnswer) result).imageId)) {
                throw new InvalidParameterValueException("RESIZE_PEER_UNVERIFIED");
            }
        }
        if (!found) {
            throw new InvalidParameterValueException("RESIZE_POOL_CHANGED");
        }
    }

    VolumeResizeJournal.Entry execute(UUID job, VolumeAllocationResizePlan plan, StoragePoolVO pool,
            VolumeInfo volume, VirtualMachine vm, VolumeService service, String request) throws Exception {
        long host = select(plan, pool, volume, vm);
        boolean online = vm != null && vm.getState() == VirtualMachine.State.Running;
        String name = vm == null ? null : vm.getInstanceName();
        var probe = new ExpandVolumeCommand(plan, pool.getUuid(), host, volume.getPath(), name, online, job.toString(), 0, null);
        var response = agents.easySend(host, probe);
        if (!(response instanceof ExpandVolumeAnswer) || !((ExpandVolumeAnswer) response).matches(probe)) {
            throw new InvalidParameterValueException("RESIZE_PREFLIGHT_FAILED");
        }
        String image = ((ExpandVolumeAnswer) response).imageId;
        // Peers must prove the same inode is idle locally. Only the owner inspects the active domain.
        var peerProbe = online && "GFS2".equals(plan.backend)
                ? new ExpandVolumeCommand(plan, pool.getUuid(), host, volume.getPath(), null, false, job.toString(), 0, null) : probe;
        peerProbe.peerOnly = peerProbe != probe;
        verifyPeers(peerProbe, pool.getId(), image);
        var reserved = journal.reserve(job, plan, image, request);
        if (!job.equals(reserved.id) || reserved.phase != VolumeResizeJournal.Phase.RESERVED) {
            throw new InvalidParameterValueException("RESIZE_ALREADY_REQUESTED: " + reserved.id);
        }
        var sent = journal.dispatch(reserved);
        var cmd = new ExpandVolumeCommand(plan, pool.getUuid(), host, volume.getPath(), name, online, job.toString(), sent.attempt, image);
        volume.addPayload(cmd);
        try {
            var result = service.resize(volume).get();
            Object payload = volume.getpayload();
            if (result == null || result.isFailed() || !(payload instanceof ExpandVolumeAnswer)
                    || !((ExpandVolumeAnswer) payload).matches(cmd)) {
                throw new CloudRuntimeException("ALLOCATION_RESIZE_UNVERIFIED: " + job);
            }
            var answer = (ExpandVolumeAnswer) payload;
            var checking = journal.verifyOnly(sent, pool.getId(), answer.imageId, answer.afterBytes);
            var evidence = new com.google.gson.JsonObject();
            evidence.addProperty("operationid", job.toString());
            evidence.addProperty("previoussize", answer.beforeBytes);
            evidence.addProperty("currentsize", answer.afterBytes);
            evidence.addProperty("extendedbytes", plan.extensionBytes());
            evidence.addProperty("appliedmethod", answer.method);
            evidence.addProperty("previousallocatedbytes", ((ExpandVolumeAnswer) response).allocatedBytes);
            evidence.addProperty("observedallocatedbytes", answer.allocatedBytes);
            evidence.addProperty("guestrescan", answer.guestRescan);
            evidence.addProperty("observedat", java.time.Instant.now().toString());
            return journal.verified(checking, evidence.toString());
        } catch (Exception failure) {
            try {
                journal.uncertain(sent, null, "RESIZE_RESULT_UNKNOWN");
            } catch (SQLException stale) {
                failure.addSuppressed(stale);
            }
            throw failure;
        }
    }
}
