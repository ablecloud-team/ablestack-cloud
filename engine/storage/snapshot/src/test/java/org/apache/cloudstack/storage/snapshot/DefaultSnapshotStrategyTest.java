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

package org.apache.cloudstack.storage.snapshot;

import java.util.ArrayList;
import java.util.List;

import com.cloud.hypervisor.Hypervisor;
import com.cloud.storage.StoragePool;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.engine.subsystem.api.storage.ObjectInDataStoreStateMachine;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotDataFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotService;
import org.apache.cloudstack.storage.datastore.db.SnapshotDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.SnapshotDataStoreVO;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.MockitoJUnitRunner;

import com.cloud.storage.DataStoreRole;
import com.cloud.storage.Snapshot;
import com.cloud.storage.SnapshotVO;
import com.cloud.storage.Storage;
import com.cloud.storage.VolumeDetailVO;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.SnapshotDao;
import com.cloud.storage.dao.SnapshotZoneDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.fsm.NoTransitionException;

@RunWith(MockitoJUnitRunner.class)
public class DefaultSnapshotStrategyTest {

    @InjectMocks
    DefaultSnapshotStrategy defaultSnapshotStrategySpy = Mockito.spy(DefaultSnapshotStrategy.class);

    @Mock
    SnapshotDataFactory snapshotDataFactoryMock;

    @Mock
    SnapshotInfo snapshotInfo1Mock, snapshotInfo2Mock;

    @Mock
    SnapshotObject snapshotObjectMock;

    @Mock
    SnapshotDao snapshotDaoMock;

    @Mock
    SnapshotVO snapshotVoMock;

    @Mock
    DataStore dataStoreMock;

    @Mock
    VolumeDetailsDao volumeDetailsDaoMock;

    @Mock
    private SnapshotDataStoreVO snapshotDataStoreVOMock;

    @Mock
    SnapshotZoneDao snapshotZoneDaoMock;

    @Mock
    SnapshotDataStoreDao snapshotDataStoreDao;

    @Mock
    DataStoreManager dataStoreManager;

    @Mock
    SnapshotService snapshotService;

    List<SnapshotInfo> mockSnapshotInfos = new ArrayList<>();

    @Before
    public void setup() {
        Mockito.lenient().when(snapshotVoMock.getState()).thenReturn(Snapshot.State.BackedUp);
        Mockito.lenient().when(snapshotInfo1Mock.getDataStoreRefId()).thenReturn(null);
        Mockito.lenient().when(snapshotInfo2Mock.getDataStoreRefId()).thenReturn(null);
        mockSnapshotInfos.add(snapshotInfo1Mock);
        mockSnapshotInfos.add(snapshotInfo2Mock);
    }

    @Test
    public void validateRetrieveSnapshotEntries() {
        Long snapshotId = 1l;
        Mockito.doReturn(mockSnapshotInfos).when(snapshotDataFactoryMock).getSnapshots(Mockito.anyLong(), Mockito.any());
        List<SnapshotInfo> result = defaultSnapshotStrategySpy.retrieveSnapshotEntries(snapshotId, null);

        Assert.assertTrue(result.contains(snapshotInfo1Mock));
        Assert.assertTrue(result.contains(snapshotInfo2Mock));
    }

    @Test
    public void updateEndOfChainIfNeededTestNotKvm() {
        Mockito.doReturn(Hypervisor.HypervisorType.VMware).when(snapshotVoMock).getHypervisorType();

        defaultSnapshotStrategySpy.updateEndOfChainIfNeeded(snapshotVoMock);

        Mockito.verify(snapshotDataStoreDao, Mockito.never()).findBySnapshotIdAndDataStoreRoleAndState(Mockito.anyLong(), Mockito.any(), Mockito.any());
    }

    @Test
    public void updateEndOfChainIfNeededTestKvmAndIsNotEndOfChain() {
        Mockito.doReturn(Hypervisor.HypervisorType.KVM).when(snapshotVoMock).getHypervisorType();
        Mockito.doReturn(2L).when(snapshotVoMock).getSnapshotId();

        SnapshotDataStoreVO snapshotDataStoreVO = new SnapshotDataStoreVO();
        snapshotDataStoreVO.setEndOfChain(false);
        Mockito.doReturn(snapshotDataStoreVO).when(snapshotDataStoreDao).findBySnapshotIdAndDataStoreRoleAndState(2, DataStoreRole.Image, ObjectInDataStoreStateMachine.State.Destroyed);

        defaultSnapshotStrategySpy.updateEndOfChainIfNeeded(snapshotVoMock);

        Mockito.verify(snapshotDataStoreDao, Mockito.never()).update(Mockito.anyLong(), Mockito.any());
    }

    @Test
    public void updateEndOfChainIfNeededTestKvmAndIsEndOfChain() {
        Mockito.doReturn(Hypervisor.HypervisorType.KVM).when(snapshotVoMock).getHypervisorType();
        Mockito.doReturn(2L).when(snapshotVoMock).getSnapshotId();

        SnapshotDataStoreVO snapshotDataStoreVO = new SnapshotDataStoreVO();
        snapshotDataStoreVO.setEndOfChain(true);
        snapshotDataStoreVO.setParentSnapshotId(8);
        Mockito.doReturn(snapshotDataStoreVO).when(snapshotDataStoreDao).findBySnapshotIdAndDataStoreRoleAndState(2, DataStoreRole.Image, ObjectInDataStoreStateMachine.State.Destroyed);

        Mockito.doReturn(ObjectInDataStoreStateMachine.State.Ready).when(snapshotDataStoreVOMock).getState();
        Mockito.doReturn(List.of(snapshotDataStoreVOMock)).when(snapshotDataStoreDao).listBySnapshotId(8);

        defaultSnapshotStrategySpy.updateEndOfChainIfNeeded(snapshotVoMock);

        Mockito.verify(snapshotDataStoreDao, Mockito.times(1)).listBySnapshotId(Mockito.anyLong());
        Mockito.verify(snapshotDataStoreVOMock).setEndOfChain(true);
        Mockito.verify(snapshotDataStoreDao, Mockito.times(1)).update(Mockito.anyLong(), Mockito.any());
    }

    @Test
    public void validateUpdateSnapshotToDestroyed() {
        Mockito.doReturn(true).when(snapshotDaoMock).update(Mockito.anyLong(), Mockito.any());
        defaultSnapshotStrategySpy.updateSnapshotToDestroyed(snapshotVoMock);

        Mockito.verify(snapshotVoMock).setState(Snapshot.State.Destroyed);
    }

    @Test
    public void validateDestroySnapshotEntriesAndFilesFailToDeleteReturnsFalse() {
        Mockito.doReturn(false).when(defaultSnapshotStrategySpy).deleteSnapshotInfos(Mockito.any(), Mockito.any());
        Assert.assertFalse(defaultSnapshotStrategySpy.destroySnapshotEntriesAndFiles(snapshotVoMock, null));
    }

    @Test
    public void validateDestroySnapshotEntriesAndFilesDeletesSuccessfullyReturnsTrue() {
        Mockito.doReturn(true).when(defaultSnapshotStrategySpy).deleteSnapshotInfos(Mockito.any(), Mockito.any());
        Mockito.doNothing().when(snapshotZoneDaoMock).removeSnapshotFromZones(Mockito.anyLong());
        Assert.assertTrue(defaultSnapshotStrategySpy.destroySnapshotEntriesAndFiles(snapshotVoMock, null));
    }

    @Test
    public void validateDeleteSnapshotInfosFailToDeleteReturnsFalse() {
        Mockito.when(snapshotDaoMock.acquireInLockTable(Mockito.anyLong())).thenReturn(snapshotVoMock);
        Mockito.doReturn(mockSnapshotInfos).when(defaultSnapshotStrategySpy).retrieveSnapshotEntries(Mockito.anyLong(), Mockito.any());
        Mockito.doReturn(false).when(defaultSnapshotStrategySpy).deleteSnapshotInfo(Mockito.any(), Mockito.any());
        Assert.assertFalse(defaultSnapshotStrategySpy.deleteSnapshotInfos(snapshotVoMock, null));
    }

    @Test
    public void validateDeleteSnapshotInfosDeletesSuccessfullyReturnsTrue() {
        Mockito.when(snapshotDaoMock.acquireInLockTable(Mockito.anyLong())).thenReturn(snapshotVoMock);
        Mockito.doReturn(mockSnapshotInfos).when(defaultSnapshotStrategySpy).retrieveSnapshotEntries(Mockito.anyLong(), Mockito.any());
        Mockito.doReturn(true).when(defaultSnapshotStrategySpy).deleteSnapshotInfo(Mockito.any(), Mockito.any());
        Assert.assertTrue(defaultSnapshotStrategySpy.deleteSnapshotInfos(snapshotVoMock, null));
    }

    @Test
    public void deleteSnapshotInfoTestReturnTrueIfCanDeleteTheSnapshotOnPrimaryStorage() throws NoTransitionException {
        Mockito.doReturn(dataStoreMock).when(snapshotInfo1Mock).getDataStore();
        Mockito.doReturn(snapshotObjectMock).when(defaultSnapshotStrategySpy).castSnapshotInfoToSnapshotObject(snapshotInfo1Mock);
        Mockito.doNothing().when(snapshotObjectMock).processEvent(Mockito.any(Snapshot.Event.class));
        Mockito.when(dataStoreMock.getRole()).thenReturn(DataStoreRole.Primary);

        Mockito.doReturn(true).when(defaultSnapshotStrategySpy).deleteSnapshotChain(Mockito.any(), Mockito.anyString());
        boolean result = defaultSnapshotStrategySpy.deleteSnapshotInfo(snapshotInfo1Mock, snapshotVoMock);
        Assert.assertTrue(result);
    }

    @Test
    public void deleteSnapshotInfoTestReturnTrueIfCanDeleteTheSnapshotChainForSecondaryStorage() throws NoTransitionException {
        Mockito.doReturn(dataStoreMock).when(snapshotInfo1Mock).getDataStore();
        Mockito.doReturn(snapshotObjectMock).when(defaultSnapshotStrategySpy).castSnapshotInfoToSnapshotObject(snapshotInfo1Mock);
        Mockito.doNothing().when(defaultSnapshotStrategySpy).verifyIfTheSnapshotIsBeingUsedByAnyVolume(snapshotObjectMock);
        Mockito.doNothing().when(snapshotObjectMock).processEvent(Mockito.any(Snapshot.Event.class));
        Mockito.doReturn(true).when(defaultSnapshotStrategySpy).deleteSnapshotChain(Mockito.any(), Mockito.anyString());
        Mockito.when(dataStoreMock.getRole()).thenReturn(DataStoreRole.Image);

        boolean result = defaultSnapshotStrategySpy.deleteSnapshotInfo(snapshotInfo1Mock, snapshotVoMock);
        Assert.assertTrue(result);
    }

    @Test
    public void deleteSnapshotInfoTestReturnTrueIfCannotDeleteTheSnapshotChainForSecondaryStorage() throws NoTransitionException {
        Mockito.doReturn(dataStoreMock).when(snapshotInfo1Mock).getDataStore();
        Mockito.doReturn(snapshotObjectMock).when(defaultSnapshotStrategySpy).castSnapshotInfoToSnapshotObject(snapshotInfo1Mock);
        Mockito.doNothing().when(defaultSnapshotStrategySpy).verifyIfTheSnapshotIsBeingUsedByAnyVolume(snapshotObjectMock);
        Mockito.doNothing().when(snapshotObjectMock).processEvent(Mockito.any(Snapshot.Event.class));
        Mockito.doReturn(false).when(defaultSnapshotStrategySpy).deleteSnapshotChain(Mockito.any(), Mockito.anyString());
        Mockito.when(dataStoreMock.getRole()).thenReturn(DataStoreRole.Image);

        boolean result = defaultSnapshotStrategySpy.deleteSnapshotInfo(snapshotInfo1Mock, snapshotVoMock);
        Assert.assertFalse(result);
    }

    @Test
    public void validateDeleteSnapshotInfoSnapshotProcessSnapshotEventThrowsNoTransitionExceptionReturnsFalse() throws NoTransitionException {
        Mockito.doReturn(dataStoreMock).when(snapshotInfo1Mock).getDataStore();
        Mockito.doReturn(snapshotObjectMock).when(defaultSnapshotStrategySpy).castSnapshotInfoToSnapshotObject(snapshotInfo1Mock);
        Mockito.doThrow(NoTransitionException.class).when(snapshotObjectMock).processEvent(Mockito.any(Snapshot.Event.class));
        Mockito.when(dataStoreMock.getRole()).thenReturn(DataStoreRole.Image);

        Assert.assertFalse(defaultSnapshotStrategySpy.deleteSnapshotInfo(snapshotInfo1Mock, snapshotVoMock));
    }

    @Test
    public void verifyIfTheSnapshotIsBeingUsedByAnyVolumeTestDetailsIsEmptyDoNothing() throws NoTransitionException {
        Mockito.doReturn(new ArrayList<>()).when(volumeDetailsDaoMock).findDetails(Mockito.any(), Mockito.any(), Mockito.any());
        defaultSnapshotStrategySpy.verifyIfTheSnapshotIsBeingUsedByAnyVolume(snapshotObjectMock);
        Mockito.verify(snapshotObjectMock, Mockito.never()).processEvent(Mockito.any(Snapshot.Event.class));
    }

    @Test
    public void verifyIfTheSnapshotIsBeingUsedByAnyVolumeTestDetailsIsNullDoNothing() throws NoTransitionException {
        Mockito.doReturn(null).when(volumeDetailsDaoMock).findDetails(Mockito.any(), Mockito.any(), Mockito.any());
        defaultSnapshotStrategySpy.verifyIfTheSnapshotIsBeingUsedByAnyVolume(snapshotObjectMock);
        Mockito.verify(snapshotObjectMock, Mockito.never()).processEvent(Mockito.any(Snapshot.Event.class));
    }

    @Test(expected = CloudRuntimeException.class)
    public void verifyIfTheSnapshotIsBeingUsedByAnyVolumeTestDetailsIsNotEmptyThrowCloudRuntimeException() throws NoTransitionException {
        Mockito.doReturn(List.of(new VolumeDetailVO())).when(volumeDetailsDaoMock).findDetails(Mockito.any(), Mockito.any(), Mockito.any());
        defaultSnapshotStrategySpy.verifyIfTheSnapshotIsBeingUsedByAnyVolume(snapshotObjectMock);
    }

    @Test
    public void testGetSnapshotImageStoreRefNull() {
        Assert.assertNull(defaultSnapshotStrategySpy.getSnapshotImageStoreRef(1L, 1L));
    }

    @Test
    public void testGetSnapshotImageStoreRefNotNull() {
        SnapshotDataStoreVO ref1 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(ref1.getDataStoreId()).thenReturn(1L);
        Mockito.when(ref1.getRole()).thenReturn(DataStoreRole.Image);
        Mockito.when(snapshotDataStoreDao.listBySnapshotIdAndDataStoreRoleAndStateIn(Mockito.anyLong(), Mockito.any(DataStoreRole.class), Mockito.any(), Mockito.any())).thenReturn(List.of(ref1));
        Mockito.when(dataStoreManager.getStoreZoneId(1L, DataStoreRole.Image)).thenReturn(1L);
        Assert.assertNotNull(defaultSnapshotStrategySpy.getSnapshotImageStoreRef(1L, 1L));
    }

    @Test
    public void testIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeNull() {
        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSameZoneStoreForQCOW2Volume(Mockito.mock(Snapshot.class), null));
    }

    @Test
    public void testIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeVHD() {
        VolumeVO volumeVO = Mockito.mock((VolumeVO.class));
        Mockito.when(volumeVO.getFormat()).thenReturn(Storage.ImageFormat.VHD);
        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSameZoneStoreForQCOW2Volume(Mockito.mock(Snapshot.class), volumeVO));
    }

    private void prepareMocksForIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeTest(Long matchingZoneId) {
        SnapshotDataStoreVO ref1 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(ref1.getDataStoreId()).thenReturn(201L);
        Mockito.when(ref1.getRole()).thenReturn(DataStoreRole.Image);
        SnapshotDataStoreVO ref2 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(ref2.getDataStoreId()).thenReturn(202L);
        Mockito.when(ref2.getRole()).thenReturn(DataStoreRole.Image);
        SnapshotDataStoreVO ref3 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(ref3.getDataStoreId()).thenReturn(203L);
        Mockito.when(ref3.getRole()).thenReturn(DataStoreRole.Image);
        Mockito.when(snapshotDataStoreDao.listBySnapshotIdAndState(1L, ObjectInDataStoreStateMachine.State.Ready)).thenReturn(List.of(ref1, ref2, ref3));
        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(111L);
        Mockito.when(dataStoreManager.getStoreZoneId(202L, DataStoreRole.Image)).thenReturn(matchingZoneId != null ? matchingZoneId : 112L);
        Mockito.when(dataStoreManager.getStoreZoneId(203L, DataStoreRole.Image)).thenReturn(113L);

    }

    @Test
    public void testIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeNoRef() {
        Snapshot snapshot = Mockito.mock((Snapshot.class));
        Mockito.when(snapshot.getId()).thenReturn(1L);
        VolumeVO volumeVO = Mockito.mock((VolumeVO.class));
        Mockito.when(volumeVO.getFormat()).thenReturn(Storage.ImageFormat.QCOW2);
        Mockito.when(snapshotDataStoreDao.listBySnapshotIdAndState(1L, ObjectInDataStoreStateMachine.State.Ready)).thenReturn(new ArrayList<>());
        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSameZoneStoreForQCOW2Volume(snapshot, volumeVO));

        prepareMocksForIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeTest(null);
        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSameZoneStoreForQCOW2Volume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeHasRef() {
        Snapshot snapshot = Mockito.mock((Snapshot.class));
        Mockito.when(snapshot.getId()).thenReturn(1L);
        VolumeVO volumeVO = Mockito.mock((VolumeVO.class));
        Mockito.when(volumeVO.getFormat()).thenReturn(Storage.ImageFormat.QCOW2);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(100L);
        prepareMocksForIsSnapshotStoredOnSameZoneStoreForQCOW2VolumeTest(100L);
        Assert.assertTrue(defaultSnapshotStrategySpy.isSnapshotStoredOnSameZoneStoreForQCOW2Volume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_NullVolume() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, null));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_NullPoolId() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(null);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_NullPool() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn(null);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_NonCLVMPool() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.NetworkFilesystem);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_RBDPool() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolNoSnapshotStores() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image)).thenReturn(new ArrayList<>());

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolSnapshotInDifferentZone() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(100L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        SnapshotDataStoreVO snapshotStore1 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore1.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotStore1.getRole()).thenReturn(DataStoreRole.Image);

        SnapshotDataStoreVO snapshotStore2 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore2.getDataStoreId()).thenReturn(202L);
        Mockito.when(snapshotStore2.getRole()).thenReturn(DataStoreRole.Image);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image))
            .thenReturn(List.of(snapshotStore1, snapshotStore2));

        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(111L);
        Mockito.when(dataStoreManager.getStoreZoneId(202L, DataStoreRole.Image)).thenReturn(112L);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolSnapshotInSameZone() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(100L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        SnapshotDataStoreVO snapshotStore = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotStore.getRole()).thenReturn(DataStoreRole.Image);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image))
            .thenReturn(List.of(snapshotStore));

        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(100L);

        Assert.assertTrue(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolMultipleSnapshotsOneMatches() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(100L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        SnapshotDataStoreVO snapshotStore1 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore1.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotStore1.getRole()).thenReturn(DataStoreRole.Image);

        SnapshotDataStoreVO snapshotStore2 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore2.getDataStoreId()).thenReturn(202L);
        Mockito.when(snapshotStore2.getRole()).thenReturn(DataStoreRole.Image);

        SnapshotDataStoreVO snapshotStore3 = Mockito.mock(SnapshotDataStoreVO.class);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image))
            .thenReturn(List.of(snapshotStore1, snapshotStore2, snapshotStore3));

        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(111L);
        Mockito.when(dataStoreManager.getStoreZoneId(202L, DataStoreRole.Image)).thenReturn(100L);

        Assert.assertTrue(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolNullZoneIds() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(100L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        SnapshotDataStoreVO snapshotStore = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotStore.getRole()).thenReturn(DataStoreRole.Image);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image))
            .thenReturn(List.of(snapshotStore));

        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(null);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolVolumeNullDataCenter() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(1L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        SnapshotDataStoreVO snapshotStore = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotStore.getRole()).thenReturn(DataStoreRole.Image);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image))
            .thenReturn(List.of(snapshotStore));

        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(100L);

        Assert.assertFalse(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }

    @Test
    public void testIsSnapshotStoredOnSecondaryForCLVMVolume_CLVMPoolMultipleSnapshotsAllInSameZone() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getId()).thenReturn(1L);

        VolumeVO volumeVO = Mockito.mock(VolumeVO.class);
        Mockito.when(volumeVO.getPoolId()).thenReturn(10L);
        Mockito.when(volumeVO.getDataCenterId()).thenReturn(100L);

        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.CLVM);
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);

        SnapshotDataStoreVO snapshotStore1 = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(snapshotStore1.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotStore1.getRole()).thenReturn(DataStoreRole.Image);

        SnapshotDataStoreVO snapshotStore2 = Mockito.mock(SnapshotDataStoreVO.class);

        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image))
            .thenReturn(List.of(snapshotStore1, snapshotStore2));

        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(100L);

        Assert.assertTrue(defaultSnapshotStrategySpy.isSnapshotStoredOnSecondaryForCLVMVolume(snapshot, volumeVO));
    }
    @Test
    public void partialReferenceFailureIsNotSuccess() {
        Mockito.when(snapshotDaoMock.acquireInLockTable(Mockito.anyLong())).thenReturn(snapshotVoMock);
        Mockito.doReturn(mockSnapshotInfos).when(defaultSnapshotStrategySpy).retrieveSnapshotEntries(Mockito.anyLong(), Mockito.any());
        Mockito.doReturn(true).when(defaultSnapshotStrategySpy).deleteSnapshotInfo(snapshotInfo1Mock, snapshotVoMock);
        Mockito.doReturn(false).when(defaultSnapshotStrategySpy).deleteSnapshotInfo(snapshotInfo2Mock, snapshotVoMock);
        Assert.assertFalse(defaultSnapshotStrategySpy.deleteSnapshotInfos(snapshotVoMock, null));
        Mockito.verify(snapshotDaoMock).releaseFromLockTable(Mockito.anyLong());
    }

    @Test
    public void destroyedSnapshotStillProcessesResidualReferences() {
        Mockito.when(snapshotDaoMock.findById(19L)).thenReturn(snapshotVoMock);
        Mockito.when(snapshotVoMock.getState()).thenReturn(Snapshot.State.Destroyed);
        Mockito.doReturn(false).when(defaultSnapshotStrategySpy).destroySnapshotEntriesAndFiles(snapshotVoMock, null);
        Assert.assertFalse(defaultSnapshotStrategySpy.deleteSnapshot(19L, null));
        Mockito.verify(defaultSnapshotStrategySpy).destroySnapshotEntriesAndFiles(snapshotVoMock, null);
    }

    @Test
    public void noReferencesIsIdempotentSuccess() {
        Mockito.doReturn(List.of()).when(defaultSnapshotStrategySpy).retrieveSnapshotEntries(Mockito.anyLong(), Mockito.any());
        Assert.assertTrue(defaultSnapshotStrategySpy.deleteSnapshotInfos(snapshotVoMock, null));
    }


    @Test
    public void rawFileRevertRequiresExplicitPolicyAndSameZoneBackup() {
        Snapshot snapshot = Mockito.mock(Snapshot.class);
        Mockito.when(snapshot.getHypervisorType()).thenReturn(Hypervisor.HypervisorType.KVM);
        Mockito.when(snapshot.getId()).thenReturn(1L);
        VolumeVO volume = Mockito.mock(VolumeVO.class);
        Mockito.when(volume.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        Mockito.when(volume.getPassphraseId()).thenReturn(null);
        Mockito.when(volume.getKmsKeyId()).thenReturn(null);
        Mockito.when(volume.getPoolId()).thenReturn(10L);
        Mockito.when(volume.getDataCenterId()).thenReturn(3L);
        StoragePool pool = Mockito.mock(StoragePool.class, Mockito.withSettings().extraInterfaces(DataStore.class));
        Mockito.when(dataStoreManager.getDataStore(10L, DataStoreRole.Primary)).thenReturn((DataStore) pool);
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        SnapshotDataStoreVO backup = Mockito.mock(SnapshotDataStoreVO.class);
        Mockito.when(backup.getRole()).thenReturn(DataStoreRole.Image);
        Mockito.when(backup.getDataStoreId()).thenReturn(201L);
        Mockito.when(snapshotDataStoreDao.listReadyBySnapshot(1L, DataStoreRole.Image)).thenReturn(java.util.List.of(backup));
        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(3L);
        Assert.assertFalse(defaultSnapshotStrategySpy.isAllocatedRawFileBackup(snapshot, volume));
        Mockito.when(volumeDetailsDaoMock.listDetailsKeyPairs(volume.getId())).thenReturn(com.cloud.storage.VolumeAllocationPolicy.request("off", "raw", null));
        Assert.assertTrue(defaultSnapshotStrategySpy.isAllocatedRawFileBackup(snapshot, volume));
        Mockito.when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.Filesystem);
        Assert.assertTrue(defaultSnapshotStrategySpy.isAllocatedRawFileBackup(snapshot, volume));
        Mockito.when(dataStoreManager.getStoreZoneId(201L, DataStoreRole.Image)).thenReturn(4L);
        Assert.assertFalse(defaultSnapshotStrategySpy.isAllocatedRawFileBackup(snapshot, volume));
    }
}
