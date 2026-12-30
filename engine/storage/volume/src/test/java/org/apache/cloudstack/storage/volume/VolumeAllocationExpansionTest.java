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
package org.apache.cloudstack.storage.volume;

import java.time.Instant;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.ObjectInDataStoreStateMachine.Event;
import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.agent.api.storage.ExpandVolumeAnswer;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.Storage;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.storage.VolumeAllocationResizePlan;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.vm.VirtualMachine;
import static org.mockito.Mockito.*;
import static org.junit.Assert.*;

@RunWith(MockitoJUnitRunner.Silent.class)
public class VolumeAllocationExpansionTest {
    @InjectMocks private VolumeServiceImpl service;
    @Mock private VolumeDao volDao;
    @Mock private VolumeDao _volumeDao;
    @Mock private VolumeDetailsDao details;
    @Mock private VolumeInfo volume;
    @Mock private VolumeVO original;
    @Mock private PrimaryDataStore pool;
    @Mock private AgentManager agentMgr;
    private ExpandVolumeCommand command;

    @Before
    public void setup() {
        when(volume.getId()).thenReturn(1L);
        when(volume.getDataStore()).thenReturn(pool);
        when(pool.getId()).thenReturn(2L);
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        when(pool.getUuid()).thenReturn("pool");
        when(volDao.findById(1L)).thenReturn(original);
        when(original.getId()).thenReturn(1L);
        when(original.getPoolId()).thenReturn(2L);
        when(original.getPath()).thenReturn("disk");
        when(original.getSize()).thenReturn(100L);
        when(original.getState()).thenReturn(Volume.State.Ready);
        when(original.getInstanceId()).thenReturn(null);
        when(original.getPassphraseId()).thenReturn(null);
        when(original.getKmsKeyId()).thenReturn(null);
        when(original.getSharedReferenceSourceId()).thenReturn(null);
        when(original.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        var policy = VolumeAllocationPolicy.evidence(VolumeAllocationPolicy.request("off", "raw", null),
                "RBD", "create", "rbd-thin", 1L, Instant.now(), "test");
        when(details.listDetailsKeyPairs(1L)).thenReturn(policy);
        var plan = new VolumeAllocationResizePlan(original, policy, null, 200L, "RBD");
        command = new ExpandVolumeCommand(plan, "pool", 3L, "disk", null, false, "op", 1, "image");
        when(volume.getpayload()).thenReturn(command);
    }

    @Test
    public void submitsOnceAndDefersDbUpdate() throws Exception {
        var answer = new ExpandVolumeAnswer(command, "image", 100, 200, "rbd-thin", 1L, false);
        when(agentMgr.send(3L, command)).thenReturn(answer);
        assertFalse(service.resize(volume).get().isFailed());
        verify(agentMgr).send(3L, command);
        verify(volume).addPayload(answer);
        verify(volume).processEvent(Event.ResizeRequested);
        verify(volume, never()).processEvent(Event.OperationSucceeded);
        verify(pool, never()).getDriver();
    }

    @Test
    public void rejectsUnqualifiedReplies() throws Exception {
        for (Answer reply : new Answer[]{null, new Answer(command, true, "legacy"),
                new ExpandVolumeAnswer(command, "image", 100, 150, "rbd-thin", 1L, false),
                new ExpandVolumeAnswer(command, "other", 100, 200, "rbd-thin", 1L, false)}) {
            when(agentMgr.send(3L, command)).thenReturn(reply);
            assertTrue(service.resize(volume).get().isFailed());
        }
        verify(volume, never()).addPayload(any());
        verify(volume, never()).processEvent(Event.OperationSucceeded);
    }

    @Test
    public void rejectsStaleSizePolicyAndVmPlacement() {
        when(original.getSize()).thenReturn(150L);
        assertThrows(InvalidParameterValueException.class, () -> service.resize(volume));
        when(original.getSize()).thenReturn(100L);
        command.policy = "full";
        assertThrows(InvalidParameterValueException.class, () -> service.resize(volume));
        command.policy = "off";
        command.online = true;
        command.vmName = "vm";
        var vm = mock(VirtualMachine.class);
        when(vm.getInstanceName()).thenReturn("vm");
        when(vm.getId()).thenReturn(10L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getHostId()).thenReturn(4L);
        when(original.getInstanceId()).thenReturn(10L);
        when(volume.getAttachedVM()).thenReturn(vm);
        assertThrows(InvalidParameterValueException.class, () -> service.resize(volume));
        verifyNoInteractions(agentMgr);
    }

    @Test
    public void staleAttachmentAndFlattenCannotRaceTheWrite() throws Exception {
        when(volume.getAttachedVM()).thenReturn(mock(VirtualMachine.class));
        assertThrows(InvalidParameterValueException.class, () -> service.resize(volume));
        when(volume.getAttachedVM()).thenReturn(null);
        var active = new java.util.HashMap<>(details.listDetailsKeyPairs(1L));
        active.put("clone.fast.flatten.status", "pending");
        when(details.listDetailsKeyPairs(1L)).thenReturn(active);
        assertThrows(InvalidParameterValueException.class, () -> service.resize(volume));
        verify(volume, never()).processEvent(Event.ResizeRequested);
        verifyNoInteractions(agentMgr);
    }
}
