// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements.  See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership.  The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License.  You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.

package org.apache.cloudstack.storage.dataservice;

import java.util.List;
import java.util.Set;

import org.apache.cloudstack.api.command.user.storage.dataservice.ResizeStorageServiceBackingVolumeCmd;
import org.apache.cloudstack.storage.dataservice.dao.StorageFileShareDao;
import org.apache.cloudstack.storage.sharedfs.SharedFS;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import com.cloud.storage.Volume;
import com.cloud.storage.VolumeVO;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.NicVO;
import com.cloud.vm.dao.NicDao;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public class StorageServiceManagerImplTest {
    private final StorageServiceManagerImpl manager = new StorageServiceManagerImpl();

    @Test
    public void blockRuntimeKeyNormalizesIqnAndDefaultsLun() {
        Assert.assertEquals("iqn.2026-07.local.storage:test|0",
                manager.blockRuntimeKey(" IQN.2026-07.LOCAL.STORAGE:TEST ", null));
        Assert.assertEquals("iqn.2026-07.local.storage:test|2",
                manager.blockRuntimeKey("iqn.2026-07.local.storage:test", " 2 "));
    }

    @Test
    public void unavailableObservationIsNotReportedAsUnmapped() {
        final StorageServiceManagerImpl.RuntimeObservationSnapshot snapshot = new StorageServiceManagerImpl.RuntimeObservationSnapshot();

        final JsonObject observation = manager.unavailableRuntimeObservation(snapshot);

        Assert.assertEquals("UNAVAILABLE", observation.get("mappingStatus").getAsString());
    }

    @Test
    public void storageServiceTimeoutUsesSharedFSFeatureGate() {
        Assert.assertEquals(SharedFS.SharedFSFeatureEnabled.key(), StorageServiceInstance.StorageServiceCommandTimeout.parent());
    }

    @Test
    public void backingVolumeExpansionRescansTheMountedVolumeAfterGrowingIt() {
        verifyBackingVolumeExpansion(220L);
    }

    @Test
    public void backingVolumeExpansionCanRetryAfterDiskResizeCompleted() {
        verifyBackingVolumeExpansion(230L);
    }

    private void verifyBackingVolumeExpansion(final long currentSizeGiB) {
        final long gib = 1024L * 1024L * 1024L;
        final long targetSizeGiB = 230L;
        final StorageServiceManagerImpl managerSpy = Mockito.spy(new StorageServiceManagerImpl());
        final StorageServiceInstanceVO instance = Mockito.mock(StorageServiceInstanceVO.class);
        final StorageFileShareDao fileShareDao = Mockito.mock(StorageFileShareDao.class);
        final StorageFileShareVO export = Mockito.mock(StorageFileShareVO.class);
        final StorageServiceGuestCommandDispatcher dispatcher = Mockito.mock(StorageServiceGuestCommandDispatcher.class);
        final ResizeStorageServiceBackingVolumeCmd request = Mockito.mock(ResizeStorageServiceBackingVolumeCmd.class);
        final VolumeVO originalVolume = Mockito.mock(VolumeVO.class);
        final VolumeVO resizedVolume = Mockito.mock(VolumeVO.class);
        final String mountRoot = "/srv/ablestack-storage/volumes/data-volume";
        final Set<StorageServiceInstance.Protocol> protocols = Set.of(StorageServiceInstance.Protocol.NFS);
        ReflectionTestUtils.setField(managerSpy, "storageFileShareDao", fileShareDao);
        ReflectionTestUtils.setField(managerSpy, "guestCommandDispatcher", dispatcher);
        Mockito.when(request.getInstanceId()).thenReturn(1L);
        Mockito.when(request.getVolumeId()).thenReturn(2L);
        Mockito.when(request.getSize()).thenReturn(targetSizeGiB);
        Mockito.when(instance.getId()).thenReturn(1L);
        Mockito.when(instance.getVmId()).thenReturn(3L);
        Mockito.when(originalVolume.getId()).thenReturn(2L);
        Mockito.when(originalVolume.getInstanceId()).thenReturn(3L);
        Mockito.when(originalVolume.getVolumeType()).thenReturn(Volume.Type.DATADISK);
        Mockito.when(originalVolume.getSize()).thenReturn(currentSizeGiB * gib);
        Mockito.when(resizedVolume.getId()).thenReturn(2L);
        Mockito.when(resizedVolume.getSize()).thenReturn(targetSizeGiB * gib);
        Mockito.when(export.getVolumeId()).thenReturn(2L);
        Mockito.when(export.getConfigJson()).thenReturn("{\"volumeMountPath\":\"" + mountRoot + "\"}");
        Mockito.when(fileShareDao.listByInstanceIdAndProtocol(1L, StorageServiceInstance.Protocol.NFS)).thenReturn(List.of(export));
        Mockito.when(dispatcher.dispatch(Mockito.any()))
                .thenReturn(new StorageServiceGuestCommandResult(true, "rescan complete", "{\"status\":\"ok\"}"));
        Mockito.doReturn(instance).when(managerSpy).requireInstance(1L);
        Mockito.doReturn(originalVolume, resizedVolume).when(managerSpy).requireVolume(2L);
        Mockito.doReturn(protocols).when(managerSpy).findProtocolsForBackingVolume(instance, 2L);
        Mockito.doNothing().when(managerSpy).resizeBackingVolume(Mockito.anyLong(), Mockito.anyLong());
        Mockito.doNothing().when(managerSpy).reapplyDesiredStateForBackingVolume(instance, 2L, protocols);

        managerSpy.resizeStorageServiceBackingVolume(request);

        Mockito.verify(managerSpy, Mockito.times(currentSizeGiB < targetSizeGiB ? 1 : 0)).resizeBackingVolume(2L, targetSizeGiB);
        final ArgumentCaptor<StorageServiceGuestCommand> command = ArgumentCaptor.forClass(StorageServiceGuestCommand.class);
        Mockito.verify(dispatcher).dispatch(command.capture());
        Assert.assertEquals("volume rescan", command.getValue().getOperation());
        final JsonObject payload = new JsonParser().parse(command.getValue().getPayload()).getAsJsonObject();
        Assert.assertEquals(mountRoot, payload.get("mountPath").getAsString());
        Assert.assertEquals(targetSizeGiB * gib, payload.get("volumeSizeBytes").getAsLong());
        Mockito.verify(managerSpy).reapplyDesiredStateForBackingVolume(instance, 2L, protocols);
    }

    @Test
    public void reconcileProtocolListenNicIdentityPersistsObservedPrimaryIp() {
        final StorageServiceManagerImpl managerSpy = Mockito.spy(new StorageServiceManagerImpl());
        final NicDao nicDao = Mockito.mock(NicDao.class);
        final StorageServiceInstanceVO instance = Mockito.mock(StorageServiceInstanceVO.class);
        final NicVO targetNic = Mockito.mock(NicVO.class);
        final NicVO reconciledNic = Mockito.mock(NicVO.class);
        ReflectionTestUtils.setField(managerSpy, "nicDao", nicDao);
        Mockito.when(targetNic.getId()).thenReturn(38L);
        Mockito.when(targetNic.getIPv4Address()).thenReturn(null);
        Mockito.when(reconciledNic.getIPv4Address()).thenReturn("10.10.254.71");
        Mockito.when(nicDao.updatePrimaryIpAddress(38L, "10.10.254.71", null)).thenReturn(true);
        Mockito.when(nicDao.findById(38L)).thenReturn(reconciledNic);
        Mockito.doReturn("10.10.254.71").when(managerSpy).observeRuntimePrimaryIp(instance);

        Assert.assertSame(reconciledNic, managerSpy.reconcileProtocolListenNicIdentity(instance, targetNic));
        Mockito.verify(nicDao).updatePrimaryIpAddress(38L, "10.10.254.71", null);
    }

    @Test
    public void reconcileProtocolListenNicIdentityKeepsPersistedPrimaryIp() {
        final StorageServiceManagerImpl managerSpy = Mockito.spy(new StorageServiceManagerImpl());
        final NicDao nicDao = Mockito.mock(NicDao.class);
        final StorageServiceInstanceVO instance = Mockito.mock(StorageServiceInstanceVO.class);
        final NicVO targetNic = Mockito.mock(NicVO.class);
        ReflectionTestUtils.setField(managerSpy, "nicDao", nicDao);
        Mockito.when(targetNic.getIPv4Address()).thenReturn("10.10.254.71");

        Assert.assertSame(targetNic, managerSpy.reconcileProtocolListenNicIdentity(instance, targetNic));
        Mockito.verifyNoInteractions(nicDao);
        Mockito.verify(managerSpy, Mockito.never()).observeRuntimePrimaryIp(Mockito.any());
    }

    @Test(expected = CloudRuntimeException.class)
    public void reconcileProtocolListenNicIdentityRejectsUnavailableRuntimePrimaryIp() {
        final StorageServiceManagerImpl managerSpy = Mockito.spy(new StorageServiceManagerImpl());
        final StorageServiceInstanceVO instance = Mockito.mock(StorageServiceInstanceVO.class);
        final NicVO targetNic = Mockito.mock(NicVO.class);
        Mockito.when(targetNic.getIPv4Address()).thenReturn(null);
        Mockito.doReturn(null).when(managerSpy).observeRuntimePrimaryIp(instance);

        managerSpy.reconcileProtocolListenNicIdentity(instance, targetNic);
    }
}
