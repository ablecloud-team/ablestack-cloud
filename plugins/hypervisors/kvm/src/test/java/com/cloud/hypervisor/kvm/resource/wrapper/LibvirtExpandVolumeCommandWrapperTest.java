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
import org.junit.Before;
import org.junit.Test;
import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.agent.api.storage.ExpandVolumeAnswer;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.hypervisor.kvm.resource.wrapper.LibvirtExpandVolumeCommandWrapper.Adapter;
import com.cloud.hypervisor.kvm.resource.wrapper.LibvirtExpandVolumeCommandWrapper.Observation;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;
import com.cloud.hypervisor.kvm.storage.KVMStoragePoolManager;
import com.cloud.storage.Storage;
import com.google.gson.Gson;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class LibvirtExpandVolumeCommandWrapperTest {
    private final Adapter driver = mock(Adapter.class);
    private final LibvirtComputingResource resource = mock(LibvirtComputingResource.class);
    private final KVMStoragePool pool = mock(KVMStoragePool.class);
    private final LibvirtExpandVolumeCommandWrapper wrapper = new LibvirtExpandVolumeCommandWrapper(driver);
    private final Gson gson = new Gson();
    private final ExpandVolumeCommand cmd = gson.fromJson("{}", ExpandVolumeCommand.class);

    @Before
    public void setup() {
        cmd.version = 1;
        cmd.volumeId = 1;
        cmd.hostId = 2;
        cmd.attempt = 1;
        cmd.operationId = UUID.randomUUID().toString();
        cmd.poolUuid = "pool";
        cmd.backend = "RBD";
        cmd.path = "disk";
        cmd.imageId = "image";
        cmd.currentBytes = 100;
        cmd.targetBytes = 200;
        cmd.format = "raw";
        cmd.policy = "off";
        var pools = mock(KVMStoragePoolManager.class);
        when(resource.getStoragePoolMgr()).thenReturn(pools);
        when(pools.getStoragePoolByUuid("pool")).thenReturn(pool);
        when(pool.getUuid()).thenReturn("pool");
        when(pool.getType()).thenReturn(Storage.StoragePoolType.RBD);
        when(driver.capabilities(pool, "raw")).thenReturn(Map.of("RBD/raw/off/OFFLINE", "expand-v1"));
    }

    private Observation observation(long size) {
        return new Observation("image", size, 10L, "rbd-thin", false);
    }

    @Test
    public void verifiesImageAndRejectsDuplicateCommandAfterGrowth() throws Exception {
        when(driver.inspect(pool, cmd, null)).thenReturn(observation(100), observation(200), observation(200));
        var answer = (ExpandVolumeAnswer) wrapper.execute(cmd, resource);
        assertTrue(answer.matches(cmd));
        assertFalse(wrapper.execute(cmd, resource).getResult());
        verify(driver).expand(pool, cmd, null);
        var copy = gson.fromJson(gson.toJson(answer), ExpandVolumeAnswer.class);
        assertTrue(copy.matches(gson.fromJson(gson.toJson(cmd), ExpandVolumeCommand.class)));
        cmd.attempt++;
        assertFalse(copy.matches(cmd));
    }

    @Test
    public void preflightOnlyInspects() throws Exception {
        cmd.probe = true;
        cmd.imageId = null;
        cmd.attempt = 0;
        when(driver.inspect(pool, cmd, null)).thenReturn(observation(100));
        assertTrue(((ExpandVolumeAnswer) wrapper.execute(cmd, resource)).matches(cmd));
        verify(driver, never()).expand(any(), any(), any());
    }

    @Test
    public void unsupportedVersionWrongImageAndPathDoNotWrite() throws Exception {
        cmd.version = 0;
        assertFalse(wrapper.execute(cmd, resource).getResult());
        cmd.version = 1;
        cmd.path = "../disk";
        assertFalse(wrapper.execute(cmd, resource).getResult());
        cmd.path = "disk";
        cmd.imageId = "different";
        when(driver.inspect(pool, cmd, null)).thenReturn(observation(100));
        assertFalse(wrapper.execute(cmd, resource).getResult());
        cmd.policy = "full";
        assertFalse(wrapper.execute(cmd, resource).getResult());
        verify(driver, never()).expand(any(), any(), any());
    }

    @Test
    public void lookupFailureDoesNotSelectOfflineFallback() throws Exception {
        cmd.vmName = "guest";
        when(resource.getLibvirtUtilitiesHelper()).thenThrow(new IllegalStateException("private diagnostic"));
        var answer = wrapper.execute(cmd, resource);
        assertFalse(answer.getResult());
        assertEquals("RESIZE_DOMAIN_FAILED", answer.getDetails());
        verify(driver, never()).expand(any(), any(), any());
    }

    @Test
    public void mismatchAfterMutationIsNotSuccess() throws Exception {
        when(driver.inspect(pool, cmd, null)).thenReturn(observation(100), observation(150));
        assertEquals("RESIZE_RESULT_MISMATCH", wrapper.execute(cmd, resource).getDetails());
        verify(driver).expand(pool, cmd, null);
    }
    @Test
    public void onlineFileResizeRequiresQualifiedHypervisorAndLibrary() {
        assertFalse(FileExpansionAdapter.liveVersions(11009000L, 11001004L));
        assertFalse(FileExpansionAdapter.liveVersions(11010000L, 11001003L));
        assertTrue(FileExpansionAdapter.liveVersions(11010000L, 11001004L));
    }

    private com.google.gson.JsonArray inventory(String format, String device) {
        var image = Map.of("filename", "/pool/disk", "format", format, "virtual-size", 1024L);
        return new Gson().toJsonTree(java.util.List.of(Map.of("qdev", device,
                "inserted", Map.of("image", image, "ro", false)))).getAsJsonArray();
    }

    @Test
    public void liveBackendAcceptsRawProtocolAndQcow2OnlyOnExactPath() throws Exception {
        String virtio = "/machine/peripheral/virtio-disk0/virtio-backend";
        assertNotNull(LiveFileResize.find(inventory("file", virtio), "/pool/disk", "raw"));
        assertNotNull(LiveFileResize.find(inventory("qcow2", "scsi0-0-0"), "/pool/disk", "qcow2"));
        assertThrows(java.io.IOException.class, () -> LiveFileResize.find(inventory("file", virtio), "/pool/disk", "qcow2"));
        assertThrows(java.io.IOException.class, () -> LiveFileResize.find(inventory("file", virtio), "/pool/other", "raw"));
    }

    @Test
    public void ambiguousOrLayeredLiveBackendCannotGrow() {
        var duplicate = inventory("qcow2", "scsi0-0-0");
        duplicate.add(duplicate.get(0));
        assertThrows(java.io.IOException.class, () -> LiveFileResize.find(duplicate, "/pool/disk", "qcow2"));
        var backing = inventory("qcow2", "scsi0-0-0");
        backing.get(0).getAsJsonObject().getAsJsonObject("inserted").addProperty("backing_file_depth", 1);
        assertThrows(java.io.IOException.class, () -> LiveFileResize.find(backing, "/pool/disk", "qcow2"));
        assertThrows(java.io.IOException.class, () -> LiveFileResize.find(inventory("raw", "invalid id"), "/pool/disk", "raw"));
    }

    @Test
    public void peerChecksCannotMutateOrSubstituteForAnOwnerProbe() throws Exception {
        cmd.peerOnly = true;
        assertFalse(wrapper.execute(cmd, resource).getResult());
        verify(driver, never()).expand(any(), any(), any());
        cmd.probe = true;
        cmd.attempt = 0;
        cmd.imageId = null;
        var peer = new ExpandVolumeAnswer(cmd, "image", 100, 100, "peer-identity", 0L, false);
        assertTrue(peer.matches(cmd));
        cmd.peerOnly = false;
        assertFalse(peer.matches(cmd));
    }
}
