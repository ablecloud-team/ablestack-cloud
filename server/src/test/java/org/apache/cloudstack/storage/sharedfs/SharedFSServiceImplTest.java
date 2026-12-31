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

package org.apache.cloudstack.storage.sharedfs;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.apache.cloudstack.api.ResponseObject;
import org.apache.cloudstack.api.command.user.storage.sharedfs.ChangeSharedFSDiskOfferingCmd;
import org.apache.cloudstack.api.command.user.storage.sharedfs.ChangeSharedFSServiceOfferingCmd;
import org.apache.cloudstack.api.command.user.storage.sharedfs.CreateSharedFSCmd;
import org.apache.cloudstack.api.command.user.storage.sharedfs.DestroySharedFSCmd;
import org.apache.cloudstack.api.command.user.storage.sharedfs.ListSharedFSCmd;
import org.apache.cloudstack.api.command.user.storage.sharedfs.UpdateSharedFSCmd;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.storage.sharedfs.dao.SharedFSDao;
import org.apache.cloudstack.storage.sharedfs.query.dao.SharedFSJoinDao;
import org.apache.cloudstack.storage.sharedfs.query.vo.SharedFSJoinVO;
import org.apache.cloudstack.storage.dataservice.StorageServiceGuestCommandDispatcher;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.test.util.ReflectionTestUtils;

import com.cloud.configuration.ConfigurationManager;
import com.cloud.dc.DataCenterVO;
import com.cloud.dc.dao.DataCenterDao;
import com.cloud.exception.InsufficientCapacityException;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.ManagementServerException;
import com.cloud.exception.OperationTimedoutException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.exception.ResourceUnavailableException;
import com.cloud.exception.VirtualMachineMigrationException;
import com.cloud.network.Network;
import com.cloud.network.NetworkModel;
import com.cloud.network.dao.NetworkDao;
import com.cloud.network.dao.NetworkVO;
import com.cloud.org.Grouping;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.VolumeApiService;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.utils.Pair;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.SearchBuilder;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.fsm.NoTransitionException;
import com.cloud.utils.fsm.StateMachine2;
import com.cloud.vm.NicVO;
import com.cloud.vm.dao.NicDao;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;

@RunWith(MockitoJUnitRunner.class)
public class SharedFSServiceImplTest {

    @Mock
    private AccountManager accountMgr;

    @Mock
    private SharedFSDao sharedFSDao;

    @Mock
    private SharedFSJoinDao sharedFSJoinDao;

    @Mock
    private SharedFSAllocationValidator allocationValidator;

    @Mock
    private DataCenterDao dataCenterDao;

    @Mock
    private DiskOfferingDao diskOfferingDao;

    @Mock
    VolumeDao volumeDao;

    @Mock
    PrimaryDataStoreDao storagePoolDao;

    @Mock
    NicDao nicDao;

    @Mock
    NetworkDao networkDao;

    @Mock
    NetworkModel networkModel;

    @Mock
    private ConfigurationManager configMgr;

    @Mock
    private VolumeApiService volumeApiService;

    @Mock
    private SharedFSProvider provider;

    @Mock
    private SharedFSLifeCycle lifeCycle;

    @Mock
    private StorageServiceGuestCommandDispatcher guestCommandDispatcher;

    @Mock private org.apache.cloudstack.storage.sharedfs.dao.SharedFSDeletionOperationDao deletionDao;
    @Mock private SharedFSCapacityService capacityService;

    @Spy
    @InjectMocks
    private SharedFSServiceImpl sharedFSServiceImpl;

    private static final long s_ownerId = 1L;
    private static final long s_zoneId = 2L;
    private static final long s_diskOfferingId = 3L;
    private static final long s_serviceOfferingId = 4L;
    private static final long s_domainId = 5L;
    private static final long s_volumeId = 6L;
    private static final long s_vmId = 7L;
    private static final long s_networkId = 8L;
    private static final long s_sharedFSId = 9L;
    private static final long s_storageId = 11L;
    private static final long s_size = 10L;
    private static final long s_minIops = 1000L;
    private static final long s_maxIops = 2000L;
    private static final String s_providerName = "SHAREDFSVM";
    private static final String s_fsFormat = "EXT4";
    private static final String s_name = "TestSharedFS";
    private static final String s_description = "Test Description";

    @Mock
    Account owner;
    @Mock
    protected StateMachine2<SharedFS.State, SharedFS.Event, SharedFS> _stateMachine;

    private MockedStatic<CallContext> callContextMocked;

    private AutoCloseable closeable;

    @Before
    public void setUp() {
        closeable = MockitoAnnotations.openMocks(this);
        callContextMocked = mockStatic(CallContext.class);
        CallContext callContextMock = mock(CallContext.class);
        callContextMocked.when(CallContext::current).thenReturn(callContextMock);
        when(callContextMock.getCallingAccount()).thenReturn(owner);
        when(accountMgr.getActiveAccountById(s_ownerId)).thenReturn(owner);

        Map<String, SharedFSProvider> mockProviderMap = new HashMap<>();
        mockProviderMap.put(s_providerName, provider);
        ReflectionTestUtils.setField(sharedFSServiceImpl, "sharedFSProviderMap", mockProviderMap);
        when(sharedFSServiceImpl.getSharedFSProvider(s_providerName)).thenReturn(provider);
        when(provider.getSharedFSLifeCycle()).thenReturn(lifeCycle);
        ReflectionTestUtils.setField(sharedFSServiceImpl, "sharedFSStateMachine", _stateMachine);
    }

    @After
    public void tearDown() throws Exception {
        callContextMocked.close();
        closeable.close();
    }

    private CreateSharedFSCmd getMockCreateSharedFSCmd() {
        CreateSharedFSCmd cmd = mock(CreateSharedFSCmd.class);
        when(cmd.getVolumeId()).thenReturn(null);
        when(cmd.getEntityOwnerId()).thenReturn(s_ownerId);
        when(cmd.getZoneId()).thenReturn(s_zoneId);
        when(cmd.getDiskOfferingId()).thenReturn(s_diskOfferingId);
        when(cmd.getStorageId()).thenReturn(s_storageId);
        when(cmd.getSize()).thenReturn(s_size);
        when(cmd.getMinIops()).thenReturn(s_minIops);
        when(cmd.getMaxIops()).thenReturn(s_maxIops);
        when(cmd.getSharedFSProviderName()).thenReturn(s_providerName);
        when(cmd.getServiceOfferingId()).thenReturn(s_serviceOfferingId);
        when(cmd.getNetworkId()).thenReturn(s_networkId);
        when(cmd.getFsFormat()).thenReturn(s_fsFormat);
        when(cmd.getNetworkMode()).thenReturn(SharedFS.NetworkMode.DHCP);
        when(cmd.getCustomComputeParameters()).thenReturn(java.util.Collections.emptyMap());
        return cmd;
    }

    private SharedFSVO getMockSharedFS() {
        SharedFSVO sharedFS = new SharedFSVO(s_name, s_description, s_domainId, s_ownerId, s_zoneId,
                s_providerName, SharedFS.Protocol.NFS, SharedFS.FileSystemType.valueOf(s_fsFormat), s_serviceOfferingId);
        return sharedFS;
    }

    @Test
    public void testDeploySharedFS() throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException, NoTransitionException, OperationTimedoutException {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();
        DataCenterVO creationZone = mock(DataCenterVO.class);
        when(creationZone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(creationZone);
        when(lifeCycle.checkCreationPrerequisites(creationZone, s_serviceOfferingId, java.util.Collections.emptyMap()))
                .thenReturn(java.util.Collections.emptyMap());

        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(0L)).thenReturn(sharedFS);

        Pair<Long, Long> result = new Pair<>(s_volumeId, s_vmId);
        when(lifeCycle.deploySharedFS(sharedFS, s_networkId, s_diskOfferingId, s_storageId, s_size, s_minIops, s_maxIops, java.util.Collections.emptyMap())).thenReturn(result);
        when(sharedFSDao.update(sharedFS.getId(), sharedFS)).thenReturn(true);

        Assert.assertEquals(sharedFSServiceImpl.deploySharedFS(cmd), sharedFS);
        Assert.assertEquals(Optional.ofNullable(sharedFS.getVmId()), Optional.ofNullable(s_vmId));
        Assert.assertEquals(Optional.ofNullable(sharedFS.getVolumeId()), Optional.ofNullable(s_volumeId));
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationSucceeded, null, sharedFSDao);
    }

    @Test
    public void testDeploySharedFSException() throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException, NoTransitionException, OperationTimedoutException {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();
        DataCenterVO creationZone = mock(DataCenterVO.class);
        when(creationZone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(creationZone);
        when(lifeCycle.checkCreationPrerequisites(creationZone, s_serviceOfferingId, java.util.Collections.emptyMap()))
                .thenReturn(java.util.Collections.emptyMap());

        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(0L)).thenReturn(sharedFS);

        when(lifeCycle.deploySharedFS(sharedFS, s_networkId, s_diskOfferingId, s_storageId, s_size, s_minIops, s_maxIops, java.util.Collections.emptyMap())).thenThrow(new CloudRuntimeException(""));

        Assert.assertThrows(CloudRuntimeException.class, () -> sharedFSServiceImpl.deploySharedFS(cmd));
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationFailed, null, sharedFSDao);
        verify(_stateMachine, never()).transitTo(sharedFS, SharedFS.Event.OperationSucceeded, null, sharedFSDao);
    }

    @Test
    public void testAllocSharedFS() throws NoTransitionException {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();

        when(dataCenterDao.findById(s_zoneId)).thenReturn(null);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getId()).thenReturn(s_zoneId);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        DiskOfferingVO diskOfferingVO = mock(DiskOfferingVO.class);
        when(diskOfferingDao.findById(s_diskOfferingId)).thenReturn(diskOfferingVO);
        when(diskOfferingVO.isCustomized()).thenReturn(true);
        when(diskOfferingVO.isCustomizedIops()).thenReturn(true);
        StoragePoolVO storagePool = mock(StoragePoolVO.class);
        when(storagePoolDao.findById(s_storageId)).thenReturn(storagePool);
        when(storagePool.getDataCenterId()).thenReturn(s_zoneId);
        when(volumeApiService.doesStoragePoolSupportDiskOffering(storagePool, diskOfferingVO)).thenReturn(true);

        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);

        when(cmd.getNetworkId()).thenReturn(s_networkId);
        NetworkVO networkVO = mock(NetworkVO.class);
        when(networkVO.getId()).thenReturn(s_networkId);
        when(networkVO.getGuestType()).thenReturn(Network.GuestType.Isolated);
        when(networkDao.findById(s_networkId)).thenReturn(networkVO);
        when(networkModel.areServicesSupportedInNetwork(s_networkId, Network.Service.UserData)).thenReturn(true);

        sharedFSServiceImpl.allocSharedFS(cmd);
        Assert.assertEquals(Optional.ofNullable(sharedFS.getAccountId()), Optional.ofNullable(s_ownerId));
        Assert.assertEquals(Optional.ofNullable(sharedFS.getDataCenterId()), Optional.ofNullable(s_zoneId));
        Assert.assertEquals(Optional.ofNullable(sharedFS.getServiceOfferingId()), Optional.ofNullable(s_serviceOfferingId));
    }

    @Test
    public void testAllocSharedFSInvalidZone() {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();

        when(dataCenterDao.findById(s_zoneId)).thenReturn(null);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Disabled);
        Assert.assertThrows(PermissionDeniedException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);
        when(zone.isSecurityGroupEnabled()).thenReturn(true);
        Assert.assertThrows(PermissionDeniedException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));
    }

    @Test
    public void tesAllocSharedFSInvalidDiskOffering() {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        DiskOfferingVO diskOfferingVO = mock(DiskOfferingVO.class);
        when(diskOfferingDao.findById(s_diskOfferingId)).thenReturn(diskOfferingVO);
        when(diskOfferingVO.isCustomized()).thenReturn(false);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        when(diskOfferingVO.isCustomized()).thenReturn(true);
        when(diskOfferingVO.isCustomizedIops()).thenReturn(false);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));
    }

    @Test
    public void testAllocSharedFSInvalidCustomizedIops() {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        DiskOfferingVO diskOfferingVO = mock(DiskOfferingVO.class);
        when(diskOfferingDao.findById(s_diskOfferingId)).thenReturn(diskOfferingVO);
        when(diskOfferingVO.isCustomized()).thenReturn(true);
        when(diskOfferingVO.isCustomizedIops()).thenReturn(true);

        when(cmd.getMinIops()).thenReturn(s_minIops);
        when(cmd.getMaxIops()).thenReturn(null);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        when(cmd.getMinIops()).thenReturn(null);
        when(cmd.getMaxIops()).thenReturn(s_maxIops);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        when(cmd.getMinIops()).thenReturn(0L);
        when(cmd.getMaxIops()).thenReturn(s_maxIops);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));

        when(cmd.getMinIops()).thenReturn(s_maxIops);
        when(cmd.getMaxIops()).thenReturn(s_minIops);
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));
    }

    @Test
    public void testSharedFSStorageServiceReconciliationEligibility() {
        SharedFSVO ready = mock(SharedFSVO.class);
        when(ready.getVmId()).thenReturn(s_vmId);
        when(ready.getVolumeId()).thenReturn(s_volumeId);
        when(ready.getState()).thenReturn(SharedFS.State.Ready);
        Assert.assertTrue(sharedFSServiceImpl.shouldReconcileSharedFSToStorageService(ready));

        SharedFSVO destroyed = mock(SharedFSVO.class);
        when(destroyed.getVmId()).thenReturn(s_vmId);
        when(destroyed.getVolumeId()).thenReturn(s_volumeId);
        when(destroyed.getState()).thenReturn(SharedFS.State.Destroyed);
        Assert.assertFalse(sharedFSServiceImpl.shouldReconcileSharedFSToStorageService(destroyed));

        SharedFSVO unbound = mock(SharedFSVO.class);
        when(unbound.getVmId()).thenReturn(s_vmId);
        when(unbound.getVolumeId()).thenReturn(null);
        Assert.assertFalse(sharedFSServiceImpl.shouldReconcileSharedFSToStorageService(unbound));
    }

    @Test
    public void testAllocSharedFSInvalidFsFormat() {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getId()).thenReturn(s_zoneId);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        DiskOfferingVO diskOfferingVO = mock(DiskOfferingVO.class);
        when(diskOfferingDao.findById(s_diskOfferingId)).thenReturn(diskOfferingVO);
        when(diskOfferingVO.isCustomized()).thenReturn(true);
        when(diskOfferingVO.isCustomizedIops()).thenReturn(true);

        StoragePoolVO storagePool = mock(StoragePoolVO.class);
        when(storagePoolDao.findById(s_storageId)).thenReturn(storagePool);
        when(storagePool.getDataCenterId()).thenReturn(s_zoneId);
        when(volumeApiService.doesStoragePoolSupportDiskOffering(storagePool, diskOfferingVO)).thenReturn(true);

        NetworkVO networkVO = mock(NetworkVO.class);
        when(networkVO.getId()).thenReturn(s_networkId);
        when(networkDao.findById(s_networkId)).thenReturn(networkVO);
        when(networkModel.areServicesSupportedInNetwork(s_networkId, Network.Service.UserData)).thenReturn(true);

        when(cmd.getFsFormat()).thenReturn("ext2");
        Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));
    }

    @Test
    public void testAllocSharedFSNetworkMustSupportUserData() {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getId()).thenReturn(s_zoneId);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        DiskOfferingVO diskOfferingVO = mock(DiskOfferingVO.class);
        when(diskOfferingDao.findById(s_diskOfferingId)).thenReturn(diskOfferingVO);
        when(diskOfferingVO.isCustomized()).thenReturn(true);
        when(diskOfferingVO.isCustomizedIops()).thenReturn(true);

        StoragePoolVO storagePool = mock(StoragePoolVO.class);
        when(storagePoolDao.findById(s_storageId)).thenReturn(storagePool);
        when(storagePool.getDataCenterId()).thenReturn(s_zoneId);
        when(volumeApiService.doesStoragePoolSupportDiskOffering(storagePool, diskOfferingVO)).thenReturn(true);

        NetworkVO networkVO = mock(NetworkVO.class);
        when(networkVO.getId()).thenReturn(s_networkId);
        when(networkVO.getUuid()).thenReturn("network-without-userdata");
        when(networkDao.findById(s_networkId)).thenReturn(networkVO);
        when(networkModel.areServicesSupportedInNetwork(s_networkId, Network.Service.UserData)).thenReturn(false);

        InvalidParameterValueException exception = Assert.assertThrows(InvalidParameterValueException.class, () -> sharedFSServiceImpl.allocSharedFS(cmd));
        Assert.assertEquals("Network network-without-userdata does not support UserData or ConfigDrive. Select STATIC network mode and provide ipcidr for this L2 SharedFS network.",
                exception.getMessage());
    }

    @Test
    public void testStaticNetworkAllowsOptionalGatewayAndDns() {
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();
        when(cmd.getNetworkMode()).thenReturn(SharedFS.NetworkMode.STATIC);
        when(cmd.getIpCidr()).thenReturn("10.10.1.201/24");
        when(cmd.getGateway()).thenReturn(null);
        when(cmd.getDns1()).thenReturn(null);
        when(cmd.getDns2()).thenReturn(null);

        NetworkVO network = mock(NetworkVO.class);
        when(network.getId()).thenReturn(s_networkId);
        when(network.getGuestType()).thenReturn(Network.GuestType.L2);

        SharedFSServiceImpl.StaticNetworkConfiguration configuration = sharedFSServiceImpl.validateStaticNetworkConfiguration(cmd, network);
        Assert.assertEquals("10.10.1.201", configuration.ipAddress);
        Assert.assertEquals("10.10.1.0/24", configuration.networkCidr);
    }

    @Test
    public void testStaticNetworkRejectsGatewayBeforeAllocatingResources() {
        NetworkVO network = mock(NetworkVO.class);
        when(network.getGuestType()).thenReturn(Network.GuestType.L2);
        for (String gateway : new String[]{"10.10.1.201", "10.10.1.0", "10.10.1.255", "10.10.2.1", "224.0.0.1", "0.0.0.0"}) {
            CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();
            when(cmd.getNetworkMode()).thenReturn(SharedFS.NetworkMode.STATIC);
            when(cmd.getIpCidr()).thenReturn("10.10.1.201/24");
            when(cmd.getGateway()).thenReturn(gateway);
            Assert.assertThrows(InvalidParameterValueException.class,
                    () -> sharedFSServiceImpl.validateStaticNetworkConfiguration(cmd, network));
        }
    }

    @Test
    public void testStaticNetworkAllows31PeerAnd32WithoutGateway() {
        NetworkVO network = mock(NetworkVO.class);
        when(network.getId()).thenReturn(s_networkId);
        when(network.getGuestType()).thenReturn(Network.GuestType.L2);
        CreateSharedFSCmd cmd = getMockCreateSharedFSCmd();
        when(cmd.getNetworkMode()).thenReturn(SharedFS.NetworkMode.STATIC);
        when(cmd.getIpCidr()).thenReturn("10.10.1.200/31");
        when(cmd.getGateway()).thenReturn("10.10.1.201");
        Assert.assertNotNull(sharedFSServiceImpl.validateStaticNetworkConfiguration(cmd, network));
        when(cmd.getIpCidr()).thenReturn("10.10.1.200/32");
        when(cmd.getGateway()).thenReturn(null);
        Assert.assertNotNull(sharedFSServiceImpl.validateStaticNetworkConfiguration(cmd, network));
    }

    @Test
    public void testStaticNetworkNormalizesHostPrefixToNetworkCidr() {
        SharedFSServiceImpl.StaticNetworkConfiguration configuration = sharedFSServiceImpl.parseStaticIpCidr("10.10.15.211/16");

        Assert.assertEquals("10.10.15.211", configuration.ipAddress);
        Assert.assertEquals("10.10.0.0/16", configuration.networkCidr);
    }

    @Test
    public void testStaticNetworkAcceptsHostPrefix() {
        SharedFSServiceImpl.StaticNetworkConfiguration configuration = sharedFSServiceImpl.parseStaticIpCidr("10.10.1.211/32");

        Assert.assertEquals("10.10.1.211", configuration.ipAddress);
        Assert.assertEquals("10.10.1.211/32", configuration.networkCidr);
    }

    @Test
    public void testStaticNetworkRejectsInvalidIpPrefix() {
        Assert.assertThrows(InvalidParameterValueException.class,
                () -> sharedFSServiceImpl.parseStaticIpCidr("10.10.1.211/33"));
    }

    @Test
    public void testStartSharedFS() throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException, OperationTimedoutException, NoTransitionException {
        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);

        Assert.assertEquals(sharedFSServiceImpl.startSharedFS(s_sharedFSId), sharedFS);
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.StartRequested, null, sharedFSDao);
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationSucceeded, null, sharedFSDao);
    }

    @Test
    public void testStartSharedFSException() throws ResourceUnavailableException, InsufficientCapacityException, OperationTimedoutException, NoTransitionException {
        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        doThrow(CloudRuntimeException.class).when(lifeCycle).startSharedFS(sharedFS);

        Assert.assertThrows(CloudRuntimeException.class, () -> sharedFSServiceImpl.startSharedFS(s_sharedFSId));
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.StartRequested, null, sharedFSDao);
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationFailed, null, sharedFSDao);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testStartSharedFSInvalidState() throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException, OperationTimedoutException {
        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Ready);
        sharedFSServiceImpl.startSharedFS(s_sharedFSId);
    }

    @Test
    public void testStopSharedFS() throws NoTransitionException {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(1)).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock("sharedfs-deletion-" + s_sharedFSId)).thenReturn(lock);
            SharedFSVO sharedFS = getMockSharedFS();
            when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
            ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Ready);
            Assert.assertEquals(sharedFSServiceImpl.stopSharedFS(s_sharedFSId, false), sharedFS);
            verify(lifeCycle, Mockito.times(1)).stopSharedFS(any(), any());
            verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.StopRequested, null, sharedFSDao);
            verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationSucceeded, null, sharedFSDao);
        }
    }

    @Test
    public void testStopSharedFSException() throws NoTransitionException {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(1)).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock("sharedfs-deletion-" + s_sharedFSId)).thenReturn(lock);
            SharedFSVO sharedFS = getMockSharedFS();
            when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
            ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Ready);
            doThrow(CloudRuntimeException.class).when(lifeCycle).stopSharedFS(sharedFS, false);

            Assert.assertThrows(CloudRuntimeException.class, () -> sharedFSServiceImpl.stopSharedFS(s_sharedFSId, false));
            verify(lifeCycle, Mockito.times(1)).stopSharedFS(any(), any());
            verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.StopRequested, null, sharedFSDao);
            verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationFailed, null, sharedFSDao);
        }
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testStopSharedFSInvalidState() {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(1)).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock("sharedfs-deletion-" + s_sharedFSId)).thenReturn(lock);
            SharedFSVO sharedFS = getMockSharedFS();
            when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
            ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);
            sharedFSServiceImpl.stopSharedFS(s_sharedFSId, false);
        }
    }

    @Test
    public void testRestartSharedFSWithoutCleanup() throws OperationTimedoutException, ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException, NoTransitionException {
        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        sharedFSServiceImpl.restartSharedFS(s_sharedFSId, false);
        verify(lifeCycle, never()).stopSharedFS(any(), any());
        verify(lifeCycle, Mockito.times(1)).startSharedFS(any());
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.StartRequested, null, sharedFSDao);
        verify(_stateMachine, times(1)).transitTo(sharedFS, SharedFS.Event.OperationSucceeded, null, sharedFSDao);
    }

    @Test
    public void testRestartSharedFSWithCleanup() throws OperationTimedoutException, ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException, NoTransitionException {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(1)).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock("sharedfs-deletion-" + s_sharedFSId)).thenReturn(lock);
            SharedFSVO sharedFS = getMockSharedFS();
            ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);
            ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Ready);
            when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);

            DataCenterVO zone = mock(DataCenterVO.class);

            when(lifeCycle.reDeploySharedFS(sharedFS)).thenReturn(true);
            sharedFSServiceImpl.restartSharedFS(s_sharedFSId, true);
            verify(lifeCycle, never()).stopSharedFS(any(), any());
        }
    }

    @Test
    public void testUpdateSharedFS() {
        String newName = "New SharedFS";
        String newDescription = "New SharedFS Description";
        UpdateSharedFSCmd cmd = mock(UpdateSharedFSCmd.class);
        when(cmd.getId()).thenReturn(s_sharedFSId);
        when(cmd.getName()).thenReturn(newName);
        when(cmd.getDescription()).thenReturn(newDescription);

        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);

        sharedFSServiceImpl.updateSharedFS(cmd);
        Assert.assertEquals(sharedFS.getName(), newName);
        Assert.assertEquals(sharedFS.getDescription(), newDescription);
    }

    @Test
    public void testChangeSharedFSDiskOffering() throws ResourceAllocationException {
        Long newSize = 200L;
        Long newMinIops = 2000L;
        Long newMaxIops = 4000L;
        Long newDiskOfferingId = 10L;
        ChangeSharedFSDiskOfferingCmd cmd = mock(ChangeSharedFSDiskOfferingCmd.class);
        when(cmd.getId()).thenReturn(s_sharedFSId);
        when(cmd.getDiskOfferingId()).thenReturn(newDiskOfferingId);
        when(cmd.getSize()).thenReturn(newSize);
        when(cmd.getMinIops()).thenReturn(newMinIops);
        when(cmd.getMaxIops()).thenReturn(newMaxIops);

        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Ready);
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        DiskOfferingVO diskOfferingVO = mock(DiskOfferingVO.class);
        when(diskOfferingDao.findById(newDiskOfferingId)).thenReturn(diskOfferingVO);
        when(diskOfferingVO.isCustomized()).thenReturn(true);
        when(diskOfferingVO.isCustomizedIops()).thenReturn(true);

        sharedFSServiceImpl.changeSharedFSDiskOffering(cmd);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testChangeSharedFSDiskOfferingInvalidState() throws ResourceAllocationException {
        ChangeSharedFSDiskOfferingCmd cmd = mock(ChangeSharedFSDiskOfferingCmd.class);
        when(cmd.getId()).thenReturn(s_sharedFSId);

        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Destroyed);
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        sharedFSServiceImpl.changeSharedFSDiskOffering(cmd);
    }

    @Test
    public void testChangeSharedFSServiceOffering() throws ResourceUnavailableException, InsufficientCapacityException, ManagementServerException, OperationTimedoutException, NoTransitionException, VirtualMachineMigrationException {
        ChangeSharedFSServiceOfferingCmd cmd = mock(ChangeSharedFSServiceOfferingCmd.class);
        Long newServiceOfferingId = 100L;
        when(cmd.getServiceOfferingId()).thenReturn(newServiceOfferingId);
        when(cmd.getId()).thenReturn(s_sharedFSId);

        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);

        DataCenterVO zone = mock(DataCenterVO.class);
        when(dataCenterDao.findById(s_zoneId)).thenReturn(zone);
        when(zone.getAllocationState()).thenReturn(Grouping.AllocationState.Enabled);

        when(lifeCycle.changeSharedFSServiceOffering(sharedFS, newServiceOfferingId)).thenReturn(true);

        sharedFSServiceImpl.changeSharedFSServiceOffering(cmd);
        Assert.assertEquals(Optional.ofNullable(sharedFS.getServiceOfferingId()), Optional.ofNullable(newServiceOfferingId));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testChangeSharedFSServiceOfferingInvalidState() throws ResourceUnavailableException, InsufficientCapacityException, ManagementServerException, OperationTimedoutException, VirtualMachineMigrationException {
        ChangeSharedFSServiceOfferingCmd cmd = mock(ChangeSharedFSServiceOfferingCmd.class);
        Long newServiceOfferingId = 100L;
        when(cmd.getId()).thenReturn(s_sharedFSId);

        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Starting);
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);

        sharedFSServiceImpl.changeSharedFSServiceOffering(cmd);
    }

    @Test
    public void testDestroySharedFS() {
        DestroySharedFSCmd cmd=mock(DestroySharedFSCmd.class);
        com.google.gson.JsonObject result=new com.google.gson.JsonObject();result.addProperty("success",true);
        Mockito.doReturn(result).when(sharedFSServiceImpl).deleteSharedFS(cmd,false);
        Assert.assertTrue(sharedFSServiceImpl.destroySharedFS(cmd));
        verify(lifeCycle,never()).deleteSharedFS(any());
        verify(sharedFSServiceImpl).deleteSharedFS(cmd,false);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testDestroySharedFSInvalidState() {
        DestroySharedFSCmd cmd = mock(DestroySharedFSCmd.class);
        when(cmd.getId()).thenReturn(s_sharedFSId);
        when(cmd.isExpunge()).thenReturn(false);
        when(cmd.isForced()).thenReturn(false);

        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Ready);

        sharedFSServiceImpl.destroySharedFS(cmd);
    }

    @Test
    public void testRecoverSharedFS() throws NoTransitionException {
        SharedFSVO sharedFS = getMockSharedFS();when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS,"state",SharedFS.State.Destroyed);
        when(_stateMachine.transitTo(sharedFS,SharedFS.Event.RecoveryRequested,null,sharedFSDao)).thenReturn(true);
        com.cloud.utils.db.GlobalLock lock=mock(com.cloud.utils.db.GlobalLock.class);when(lock.lock(1)).thenReturn(true);
        try(MockedStatic<com.cloud.utils.db.GlobalLock> locks=mockStatic(com.cloud.utils.db.GlobalLock.class)) {
            locks.when(()->com.cloud.utils.db.GlobalLock.getInternLock("sharedfs-deletion-"+s_sharedFSId)).thenReturn(lock);
            Assert.assertEquals(sharedFSServiceImpl.recoverSharedFS(s_sharedFSId),sharedFS);
            verify(_stateMachine).transitTo(sharedFS,SharedFS.Event.RecoveryRequested,null,sharedFSDao);
            verify(lock).unlock();verify(lock).releaseRef();
        }
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testRecoverSharedFSInvalidState() {
        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Expunged);
        sharedFSServiceImpl.recoverSharedFS(s_sharedFSId);
    }

    @Test
    public void testDeleteSharedFS() throws NoTransitionException {
        SharedFSVO fs=getMockSharedFS();when(sharedFSDao.findById(s_sharedFSId)).thenReturn(fs);
        ReflectionTestUtils.setField(fs,"state",SharedFS.State.Destroyed);
        Mockito.doReturn(new com.google.gson.JsonObject()).when(sharedFSServiceImpl).beginDefaultPreserveDeletion(fs);
        sharedFSServiceImpl.deleteSharedFS(s_sharedFSId);
        verify(sharedFSServiceImpl).beginDefaultPreserveDeletion(fs);
        verify(lifeCycle,never()).deleteSharedFS(any());
        verify(_stateMachine,never()).transitTo(fs,SharedFS.Event.ExpungeOperation,null,sharedFSDao);
    }

    @Test
    public void testDeleteSharedFSTransitionException() throws NoTransitionException {
        // A caller must not advance to Expunging before a durable preservation plan exists.
        SharedFSVO fs=getMockSharedFS();when(sharedFSDao.findById(s_sharedFSId)).thenReturn(fs);
        ReflectionTestUtils.setField(fs,"state",SharedFS.State.Destroyed);
        doThrow(new CloudRuntimeException("PLAN_PERSIST_FAILED")).when(sharedFSServiceImpl).beginDefaultPreserveDeletion(fs);
        try {sharedFSServiceImpl.deleteSharedFS(s_sharedFSId);Assert.fail("plan failure expected");} catch(CloudRuntimeException expected) { }
        verify(lifeCycle,never()).deleteSharedFS(any());
        verify(_stateMachine,never()).transitTo(fs,SharedFS.Event.ExpungeOperation,null,sharedFSDao);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testDeleteSharedFSInvalidState() {
        SharedFSVO sharedFS = getMockSharedFS();
        when(sharedFSDao.findById(s_sharedFSId)).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);
        sharedFSServiceImpl.deleteSharedFS(s_sharedFSId);
    }

    private ListSharedFSCmd getMockListSharedFSCmd() {
        ListSharedFSCmd cmd = mock(ListSharedFSCmd.class);
        when(cmd.getId()).thenReturn(s_sharedFSId);
        when(cmd.getName()).thenReturn(s_name);
        when(cmd.getZoneId()).thenReturn(s_zoneId);
        when(cmd.getDiskOfferingId()).thenReturn(s_diskOfferingId);
        when(cmd.getServiceOfferingId()).thenReturn(s_serviceOfferingId);
        when(cmd.getAccountName()).thenReturn("account");
        when(cmd.getDomainId()).thenReturn(s_domainId);
        when(cmd.getNetworkId()).thenReturn(s_networkId);
        return cmd;
    }

    @Test
    public void testSearchForSharedFS() {
        SearchBuilder<SharedFSVO> sb = mock(SearchBuilder.class);
        when(sharedFSDao.createSearchBuilder()).thenReturn(sb);

        SharedFSVO sharedFS = getMockSharedFS();
        when(sb.entity()).thenReturn(sharedFS);
        ReflectionTestUtils.setField(sharedFS, "id", s_sharedFSId);

        VolumeVO volume = mock(VolumeVO.class);
        SearchBuilder<VolumeVO> volumeSb = mock(SearchBuilder.class);
        when(volumeSb.entity()).thenReturn(volume);
        when(volumeDao.createSearchBuilder()).thenReturn(volumeSb);

        NicVO nic = mock(NicVO.class);
        SearchBuilder<NicVO> nicSb = mock(SearchBuilder.class);
        when(nicSb.entity()).thenReturn(nic);
        when(nicDao.createSearchBuilder()).thenReturn(nicSb);

        SearchCriteria<SharedFSVO> sc = mock(SearchCriteria.class);
        Mockito.when(sb.create()).thenReturn(sc);

        Pair<List<SharedFSVO>, Integer> result = new Pair<>(List.of(sharedFS), 1);
        when(sharedFSDao.searchAndCount(any(), any())).thenReturn(result);
        SharedFSJoinVO sharedFSJoinVO = mock(SharedFSJoinVO.class);
        when(sharedFSJoinDao.searchByIds(List.of(s_sharedFSId).toArray(new Long[0]))).thenReturn(List.of(sharedFSJoinVO));

        when(owner.getId()).thenReturn(s_ownerId);
        when(accountMgr.isRootAdmin(any())).thenReturn(true);
        when(sharedFSJoinDao.createSharedFSResponses(any(), any())).thenReturn(null);

        ListSharedFSCmd cmd = getMockListSharedFSCmd();
        sharedFSServiceImpl.searchForSharedFS(ResponseObject.ResponseView.Restricted, cmd);

        verify(sc, times(1)).setParameters("id", s_sharedFSId);
        verify(sc, times(1)).setParameters("name", s_name);
        verify(sc, times(1)).setParameters("dataCenterId", s_zoneId);
        verify(sc, times(1)).setParameters("serviceOfferingId", s_serviceOfferingId);
        verify(sc, times(1)).setJoinParameters("volSearch", "diskOfferingId", s_diskOfferingId);
        verify(sc, times(1)).setJoinParameters("nicSearch", "networkId", s_networkId);
        verify(sharedFSDao, times(1)).searchAndCount(any(), any());
    }

    @Test
    public void testCleanupSharedFS() throws NoTransitionException {
        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Destroyed);
        when(sharedFSDao.listSharedFSToBeDestroyed(any(Date.class))).thenReturn(List.of(sharedFS));
        try (MockedStatic<GlobalLock> globalLockMocked = Mockito.mockStatic(GlobalLock.class)) {
            GlobalLock scanlock = mock(GlobalLock.class);
            when(GlobalLock.getInternLock("sharedfsservice.cleanup")).thenReturn(scanlock);
            when(scanlock.lock(30)).thenReturn(true);
            sharedFSServiceImpl.cleanupSharedFS(true);
            verify(_stateMachine, never()).transitTo(sharedFS, SharedFS.Event.ExpungeOperation, null, sharedFSDao);
            verify(_stateMachine, never()).transitTo(sharedFS, SharedFS.Event.OperationFailed, null, sharedFSDao);
        }
    }

    @Test
    public void testCleanupSharedFSInvalidState() throws NoTransitionException {
        SharedFSVO sharedFS = getMockSharedFS();
        ReflectionTestUtils.setField(sharedFS, "state", SharedFS.State.Stopped);
        when(sharedFSDao.listSharedFSToBeDestroyed(any(Date.class))).thenReturn(List.of(sharedFS));
        try (MockedStatic<GlobalLock> globalLockMocked = Mockito.mockStatic(GlobalLock.class)) {
            GlobalLock scanlock = mock(GlobalLock.class);
            when(GlobalLock.getInternLock("sharedfsservice.cleanup")).thenReturn(scanlock);
            when(scanlock.lock(30)).thenReturn(true);
            sharedFSServiceImpl.cleanupSharedFS(true);
            verify(_stateMachine, never()).transitTo(sharedFS, SharedFS.Event.ExpungeOperation, null, sharedFSDao);
            verify(_stateMachine, never()).transitTo(sharedFS, SharedFS.Event.OperationFailed, null, sharedFSDao);
        }
    }
}
