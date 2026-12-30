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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeService;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.agent.api.storage.ExpandVolumeAnswer;
import org.apache.cloudstack.framework.async.AsyncCallFuture;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesAnswer;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesCommand;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.host.HostVO;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.vm.VirtualMachine;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class VolumeExpansionTest {
    private final VolumeInfo volume = mock(VolumeInfo.class);
    private final AgentManager agents = mock(AgentManager.class);
    private final StoragePoolHostDao links = mock(StoragePoolHostDao.class);
    private final HostDao hosts = mock(HostDao.class);
    private final StoragePoolVO pool = mock(StoragePoolVO.class);
    private final VolumeResizeJournal journal = mock(VolumeResizeJournal.class);
    private final VolumeService storage = mock(VolumeService.class);
    private final VolumeExpansion expansion = new VolumeExpansion(agents, links, hosts, journal);
    private VolumeAllocationResizePlan plan;
    private final UUID job = UUID.randomUUID();

    @Before
    public void setup() {
        when(volume.getId()).thenReturn(1L);
        when(volume.getSize()).thenReturn(100L);
        when(volume.getPoolId()).thenReturn(2L);
        when(volume.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        when(volume.getState()).thenReturn(Volume.State.Ready);
        when(volume.getPath()).thenReturn("disk");
        when(volume.getInstanceId()).thenReturn(null);
        when(volume.getPassphraseId()).thenReturn(null);
        when(volume.getKmsKeyId()).thenReturn(null);
        when(pool.getUuid()).thenReturn("pool");
        when(pool.getId()).thenReturn(2L);
        when(pool.getStatus()).thenReturn(StoragePoolStatus.Up);
        var link = mock(StoragePoolHostVO.class);
        when(link.getHostId()).thenReturn(3L);
        when(links.listByPoolId(2L)).thenReturn(List.of(link));
        var host = mock(HostVO.class);
        when(host.getId()).thenReturn(3L);
        when(host.getStatus()).thenReturn(Status.Up);
        when(host.getHypervisorType()).thenReturn(HypervisorType.KVM);
        when(hosts.findById(3L)).thenReturn(host);
        var details = VolumeAllocationPolicy.evidence(VolumeAllocationPolicy.request("off", "raw", null),
                "RBD", "create", "rbd-thin", 0L, Instant.now(), "rbd-du");
        plan = new VolumeAllocationResizePlan(volume, details, 4L, 200, "RBD");
        when(agents.easySend(eq(3L), any(GetVolumeAllocationCapabilitiesCommand.class))).thenAnswer(inv ->
                new GetVolumeAllocationCapabilitiesAnswer(inv.getArgument(1), "RBD", Map.of("RBD/raw/off/OFFLINE", "expand-v1")));
    }

    @Test
    public void cannotUseOfflineOrDifferentHostForLiveVm() {
        VirtualMachine vm = mock(VirtualMachine.class);
        when(volume.getInstanceId()).thenReturn(10L);
        when(vm.getId()).thenReturn(10L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getHypervisorType()).thenReturn(HypervisorType.KVM);
        when(vm.getHostId()).thenReturn(3L);
        assertEquals("OFFLINE_RESIZE_REQUIRED", assertThrows(InvalidParameterValueException.class,
                () -> expansion.select(plan, pool, volume, vm)).getMessage());
        when(volume.getVolumeType()).thenReturn(com.cloud.storage.Volume.Type.ROOT);
        when(agents.easySend(eq(3L), any(GetVolumeAllocationCapabilitiesCommand.class))).thenAnswer(inv ->
                new GetVolumeAllocationCapabilitiesAnswer(inv.getArgument(1), "RBD", Map.of("RBD/raw/off/ONLINE", "expand-v1")));
        assertEquals(3L, expansion.select(plan, pool, volume, vm));
        when(vm.getHostId()).thenReturn(4L);
        assertThrows(InvalidParameterValueException.class, () -> expansion.select(plan, pool, volume, vm));
        verifyNoInteractions(storage, journal);
    }

    @Test
    public void noPhysicalCallWhenProbeFails() {
        assertThrows(InvalidParameterValueException.class,
                () -> expansion.execute(job, plan, pool, volume, null, storage, "{}"));
        verifyNoInteractions(storage, journal);
    }

    @Test
    public void verifiedProbeDispatchesOneExpansionAndRejectsMissingProof() throws Exception {
        when(agents.easySend(eq(3L), any(ExpandVolumeCommand.class))).thenAnswer(inv ->
                new ExpandVolumeAnswer(inv.getArgument(1), "image", 100, 100, "probe", null, false));
        var real = new VolumeResizeJournal(() -> java.sql.DriverManager.getConnection(
                "jdbc:h2:mem:" + job + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;INIT=SET SCHEMA cloud"));
        try (var db = java.sql.DriverManager.getConnection("jdbc:h2:mem:" + job + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE")) {
            db.createStatement().execute("CREATE SCHEMA cloud");
            com.cloud.upgrade.dao.EuropaVmStorageOperationUpgrade.addVolumeResizeOperations(db);
            var worker = new VolumeExpansion(agents, links, hosts, real);
            var future = new AsyncCallFuture<VolumeService.VolumeApiResult>();
            future.complete(new VolumeService.VolumeApiResult(volume));
            when(storage.resize(volume)).thenReturn(future);
            assertThrows(com.cloud.utils.exception.CloudRuntimeException.class,
                    () -> worker.execute(job, plan, pool, volume, null, storage, "{}"));
            assertEquals(VolumeResizeJournal.Phase.RECOVERY, real.active(1).phase);
            assertThrows(InvalidParameterValueException.class,
                    () -> worker.execute(job, plan, pool, volume, null, storage, "{}"));
            verify(storage).resize(volume);
        }
    }

    @Test
    public void sharedOfflineNeedsEveryPeerToConfirmSameUnusedImage() {
        var probe = new ExpandVolumeCommand(plan, "pool", 3L, "disk", null, false, job.toString(), 0, null);
        probe.backend = "GFS2";
        var peer = mock(StoragePoolHostVO.class);
        when(peer.getHostId()).thenReturn(4L);
        var first = links.listByPoolId(2L).get(0);
        when(links.listByPoolId(2L)).thenReturn(List.of(first, peer));
        assertThrows(InvalidParameterValueException.class, () -> expansion.verifyPeers(probe, 2L, "id"));
        var host = hosts.findById(3L);
        when(hosts.findById(4L)).thenReturn(host);
        assertThrows(InvalidParameterValueException.class, () -> expansion.verifyPeers(probe, 2L, "id"));
        when(agents.easySend(4L, probe)).thenReturn(new ExpandVolumeAnswer(probe, "id", 100, 100, "probe", null, false));
        assertThrows(InvalidParameterValueException.class, () -> expansion.verifyPeers(probe, 2L, "other"));
        expansion.verifyPeers(probe, 2L, "id");
        verifyNoInteractions(storage, journal);
    }
    @Test
    public void modeQueryIsReadOnlyAndRefreshesWorkerContract() {
        assertEquals(java.util.Set.of(VolumeAllocationResizePlan.Mode.OFFLINE), expansion.modes(plan, pool, volume, null));
        doReturn(null).when(agents).easySend(eq(3L), any(GetVolumeAllocationCapabilitiesCommand.class));
        assertEquals("RESIZE_AGENT_UNAVAILABLE", assertThrows(InvalidParameterValueException.class,
                () -> expansion.select(plan, pool, volume, null)).getMessage());
        var old = mock(GetVolumeAllocationCapabilitiesAnswer.class);
        when(old.getResult()).thenReturn(true);
        when(old.getContractVersion()).thenReturn(0);
        doReturn(old).when(agents).easySend(eq(3L), any(GetVolumeAllocationCapabilitiesCommand.class));
        assertEquals("RESIZE_CAPABILITY_STALE", assertThrows(InvalidParameterValueException.class,
                () -> expansion.modes(plan, pool, volume, null)).getMessage());
        verify(agents, never()).easySend(anyLong(), any(ExpandVolumeCommand.class));
        verifyNoInteractions(storage, journal);
    }

    @Test
    public void localVolumeRejectsWrongOwnerBeforeSendingRequests() {
        var details = VolumeAllocationPolicy.evidence(VolumeAllocationPolicy.request("off", "raw", null),
                "LOCAL", "create", "qemu-preallocation-off", 0L, Instant.now(), "stat");
        plan = new VolumeAllocationResizePlan(volume, details, 4L, 200, "LOCAL");
        when(pool.getScope()).thenReturn(ScopeType.HOST);
        VirtualMachine vm = mock(VirtualMachine.class);
        when(volume.getInstanceId()).thenReturn(10L);
        when(vm.getId()).thenReturn(10L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHypervisorType()).thenReturn(HypervisorType.KVM);
        when(vm.getLastHostId()).thenReturn(4L);
        assertEquals("ALLOCATION_RESIZE_LOCAL_OWNER_UNKNOWN", assertThrows(InvalidParameterValueException.class,
                () -> expansion.select(plan, pool, volume, vm)).getMessage());
        verifyNoInteractions(agents, journal, storage);
    }
}
