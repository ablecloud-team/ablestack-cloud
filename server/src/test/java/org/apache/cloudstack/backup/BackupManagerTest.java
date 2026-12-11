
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
package org.apache.cloudstack.backup;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.UUID;

import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.ServerApiException;
import org.apache.cloudstack.api.command.admin.backup.CloneBackupOfferingCmd;
import org.apache.cloudstack.api.command.admin.backup.ImportBackupOfferingCmd;
import org.apache.cloudstack.api.command.admin.backup.UpdateBackupOfferingCmd;
import org.apache.cloudstack.api.command.user.backup.CreateBackupCmd;
import org.apache.cloudstack.api.command.user.backup.CreateBackupOfferingCmd;
import org.apache.cloudstack.api.command.user.backup.CreateBackupScheduleCmd;
import org.apache.cloudstack.api.command.user.backup.DeleteBackupScheduleCmd;
import org.apache.cloudstack.api.command.user.backup.ListBackupOfferingsCmd;
import org.apache.cloudstack.api.command.user.backup.ListBackupScheduleCmd;
import org.apache.cloudstack.api.response.BackupResponse;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDetailsDao;
import org.apache.cloudstack.backup.dao.BackupScheduleDao;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.impl.ConfigDepotImpl;
import org.apache.cloudstack.framework.jobs.AsyncJobManager;
import org.apache.cloudstack.framework.jobs.impl.AsyncJobVO;
import org.apache.cloudstack.reservation.ReservationVO;
import org.apache.cloudstack.reservation.dao.ReservationDao;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.MockitoAnnotations;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;
import org.mockito.stubbing.Answer;
import org.springframework.test.util.ReflectionTestUtils;

import com.cloud.alert.AlertManager;
import com.cloud.agent.AgentManager;
import com.cloud.api.query.dao.UserVmJoinDao;
import com.cloud.api.query.vo.UserVmJoinVO;
import com.cloud.capacity.CapacityVO;
import com.cloud.configuration.Resource;
import com.cloud.dc.DataCenter;
import com.cloud.dc.DataCenterVO;
import com.cloud.dc.dao.DataCenterDao;
import com.cloud.domain.Domain;
import com.cloud.domain.DomainVO;
import com.cloud.domain.dao.DomainDao;
import com.cloud.event.ActionEventUtils;
import com.cloud.event.EventTypes;
import com.cloud.event.UsageEventUtils;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.host.HostVO;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor;
import com.cloud.network.Network;
import com.cloud.network.NetworkService;
import com.cloud.network.dao.NetworkDao;
import com.cloud.network.dao.NetworkVO;
import com.cloud.offering.DiskOffering;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.Storage;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeApiService;
import com.cloud.storage.VolumeDetailVO;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.GuestOSDao;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.AccountService;
import com.cloud.user.AccountVO;
import com.cloud.user.DomainManager;
import com.cloud.user.ResourceLimitService;
import com.cloud.user.User;
import com.cloud.user.dao.AccountDao;
import com.cloud.utils.DateUtil;
import com.cloud.utils.DomainHelper;
import com.cloud.utils.Pair;
import com.cloud.utils.db.DbUtil;
import com.cloud.utils.db.SearchBuilder;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.fsm.NoTransitionException;
import com.cloud.vm.VMInstanceDetailVO;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.VirtualMachineManager;
import com.cloud.vm.VmDiskInfo;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;
import com.google.gson.Gson;

@RunWith(MockitoJUnitRunner.class)
public class BackupManagerTest {
    @Spy
    @InjectMocks
    BackupManagerImpl backupManager = new BackupManagerImpl();

    @Mock
    private org.apache.cloudstack.backup.BackupVolumeGuard backupVolumeGuard;
    @Mock
    private BackupSnapshotGuard backupSnapshotGuard;
    @Mock
    private AblestackBackupOperationGuard ablestackBackupOperationGuard;

    @Mock private BackupVolumeAllocationService backupVolumeAllocationService;
    @Mock
    private AblestackBackupVmRemovalGuard ablestackBackupVmRemovalGuard;
    @Mock
    private AblestackRestoreInstanceCleanup ablestackRestoreInstanceCleanup;
    @Mock
    private ThirdPartyBackupVolumeService thirdPartyBackupVolumeService;
    @Mock
    private ThirdPartyBackupStagingService thirdPartyBackupStagingService;

    @Mock
    BackupOfferingDao backupOfferingDao;

    @Mock
    BackupDetailsDao backupDetailsDao;

    @Mock
    BackupProvider backupProvider;

    @Mock
    NetBackupRestoreCoordinator netBackupRestoreCoordinator;

    @Mock
    VirtualMachineManager virtualMachineManager;

    @Mock
    com.cloud.vm.UserVmManager userVmManager;

    @Mock
    VolumeApiService volumeApiService;

    @Mock
    private com.cloud.hypervisor.HypervisorGuruManager hypervisorGuruManager;

    @Mock
    private com.cloud.vm.snapshot.dao.VMSnapshotDao vmSnapshotDao;

    @Mock
    VolumeDao volumeDao;

    @Mock
    VolumeDetailsDao volumeDetailsDao;

    @Mock
    VMInstanceDao vmInstanceDao;

    @Mock
    AccountManager accountManager;

    @Mock
    DomainManager domainManager;

    @Mock
    ResourceLimitService resourceLimitMgr;

    @Mock
    BackupScheduleDao backupScheduleDao;

    @Mock
    BackupDao backupDao;

    @Mock
    DataCenterDao dataCenterDao;

    @Mock
    private AlertManager alertManagerMock;

    @Mock
    private Domain domainMock;

    @Mock
    private VMInstanceVO vmInstanceVOMock;

    @Mock
    private CreateBackupScheduleCmd createBackupScheduleCmdMock;

    @Mock
    private BackupOfferingVO backupOfferingVOMock;

    @Mock
    private AsyncJobVO asyncJobVOMock;

    @Mock
    private BackupScheduleVO backupScheduleVOMock;

    @Mock
    private AccountVO accountVOMock;

    @Mock
    private CallContext callContextMock;

    @Mock
    private DeleteBackupScheduleCmd deleteBackupScheduleCmdMock;

    @Mock
    DiskOfferingDao diskOfferingDao;

    @Mock
    ServiceOfferingDao serviceOfferingDao;

    @Mock
    VMTemplateDao vmTemplateDao;

    @Mock
    UserVmJoinDao userVmJoinDao;

    @Mock
    PrimaryDataStoreDao primaryDataStoreDao;

    @Mock
    HostDao hostDao;

    @Mock
    private NetworkDao networkDao;

    @Mock
    private NetworkService networkService;

    @Mock
    private VMInstanceDetailsDao vmInstanceDetailsDao;

    @Mock
    AccountDao accountDao;

    @Mock
    DomainDao domainDao;

    @Mock
    ReservationDao reservationDao;

    @Mock
    private GuestOSDao _guestOSDao;

    @Mock
    private BackupOfferingDetailsDao backupOfferingDetailsDao;

    @Mock
    DomainHelper domainHelper;

    @Mock
    AsyncJobManager asyncJobManager;

    @Mock
    AgentManager agentManager;

    @Mock
    private AccountService accountServiceMock;

    @Mock
    private DomainVO domainVOMock;

    private Gson gson;

    private String[] hostPossibleValues = {"127.0.0.1", "hostname"};
    private String[] datastoresPossibleValues = {"e9804933-8609-4de3-bccc-6278072a496c", "datastore-name"};
    private AutoCloseable closeable;
    private ConfigDepotImpl configDepotImpl;
    private ConfigKey backupFrameworkConfigKey = BackupManager.BackupFrameworkEnabled;
    private boolean updatedConfigKeyDepot = false;
    private MockedStatic<DbUtil> dbUtilMockedStatic;
    private final List<String> mockedGlobalLocks = new ArrayList<>();

    @Before
    public void setup() throws Exception {
        gson = new Gson();

        closeable = MockitoAnnotations.openMocks(this);
        when(backupOfferingDao.findById(null)).thenReturn(null);
        when(backupOfferingDao.findById(123l)).thenReturn(null);

        BackupOfferingVO offering = Mockito.spy(BackupOfferingVO.class);
        when(offering.getName()).thenCallRealMethod();
        when(offering.getDescription()).thenCallRealMethod();
        when(offering.isUserDrivenBackupAllowed()).thenCallRealMethod();

        BackupOfferingVO offeringUpdate = Mockito.spy(BackupOfferingVO.class);

        when(backupOfferingDao.findById(1234l)).thenReturn(offering);
        when(backupOfferingDao.createForUpdate(1234l)).thenReturn(offeringUpdate);
        when(backupOfferingDao.update(1234l, offeringUpdate)).thenAnswer(answer -> {
            offering.setName("New name");
            offering.setDescription("New description");
            offering.setUserDrivenBackupAllowed(true);
            return true;
        });

        backupProvider = mock(BackupProvider.class);
        when(backupProvider.getName()).thenReturn("testbackupprovider");
        Map<String, BackupProvider> backupProvidersMap = new HashMap<>();
        backupProvidersMap.put(backupProvider.getName().toLowerCase(), backupProvider);
        ReflectionTestUtils.setField(backupManager, "backupProvidersMap", backupProvidersMap);

        when(reservationDao.persist(any(ReservationVO.class)))
                .thenAnswer((Answer<ReservationVO>) invocation -> {
                    ReservationVO reservationVO = (ReservationVO)invocation.getArguments()[0];
                    ReflectionTestUtils.setField(reservationVO, "id", 10L);
                    return reservationVO;
                });
        dbUtilMockedStatic = Mockito.mockStatic(DbUtil.class);
        dbUtilMockedStatic.when(() -> DbUtil.getGlobalLock(anyString(), anyInt())).thenAnswer((Answer<Boolean>) invocation -> {
                String lockName = invocation.getArgument(0);
                if (!StringUtils.isBlank(lockName) && !mockedGlobalLocks.contains(lockName)) {
                    mockedGlobalLocks.add(lockName);
                    return true;
                }
                return false;
            });
        dbUtilMockedStatic.when(() -> DbUtil.releaseGlobalLock(anyString())).thenAnswer((Answer<Boolean>) invocation -> {
            String lockName = invocation.getArgument(0);
            if (!StringUtils.isBlank(lockName)) {
                mockedGlobalLocks.remove(lockName);
            }
            return true;
        });

        Account account = mock(Account.class);
        User user = mock(User.class);
        CallContext.register(user, account);
    }

    @After
    public void tearDown() throws Exception {
        dbUtilMockedStatic.close();
        closeable.close();
        if (updatedConfigKeyDepot) {
            ConfigKey configKey = BackupManager.BackupFrameworkEnabled;
            ReflectionTestUtils.setField(configKey, "s_depot", configDepotImpl);
            ReflectionTestUtils.setField(configKey, "_value", null);
            updatedConfigKeyDepot = false;
        }
        CallContext.unregister();
    }

    private void overrideBackupFrameworkConfigValue() {
        ConfigKey configKey = BackupManager.BackupFrameworkEnabled;
        this.configDepotImpl = (ConfigDepotImpl) ReflectionTestUtils.getField(configKey, "s_depot");
        ConfigDepotImpl configDepot = Mockito.mock(ConfigDepotImpl.class);
        ReflectionTestUtils.setField(configKey, "_value", null);
        Mockito.when(configDepot.getConfigStringValue(Mockito.eq(BackupManager.BackupFrameworkEnabled.key()),
                Mockito.eq(ConfigKey.Scope.Global), Mockito.isNull())).thenReturn("true");
        Mockito.when(configDepot.getConfigStringValue(Mockito.eq(BackupManager.BackupFrameworkEnabled.key()),
                Mockito.eq(ConfigKey.Scope.Zone), Mockito.anyLong())).thenReturn("true");
        Mockito.when(configDepot.getConfigStringValue(Mockito.eq(BackupManager.BackupProviderPlugin.key()),
                Mockito.eq(ConfigKey.Scope.Zone), Mockito.anyLong())).thenReturn("testbackupprovider");
        ReflectionTestUtils.setField(configKey, "s_depot", configDepot);
        updatedConfigKeyDepot = true;
    }

    @Test
    public void reportsExternalSelectionWithoutStartingRestoreOrChangingBackupState() {
        BackupVO backup = mock(BackupVO.class);
        HostVO host = mock(HostVO.class);
        Map<String, String> saved = new HashMap<>();
        String root = "/staging/ablestack-netbackup/i-2-25-VM/2026.11.02.10.00.00.000";
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.create("ablestack-netbackup", "backup-1", "i-2-25-VM",
                "2026.11.02.10.00.00.000", "FULL", "host-1", root, "QCOW2",
                List.of(new Backup.VolumeInfo("disk", "root.disk.qcow2", Volume.Type.ROOT, 1024L, 0L, null, null, null)), null, null);
        var metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.path = root;
        metadata.backupUuid = "backup-1";
        metadata.externalId = "host-1_123";
        manifest.setMetadata(metadata);
        saved.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        when(backup.getId()).thenReturn(1L);
        when(backup.getZoneId()).thenReturn(3L);
        when(backup.getDetail(anyString())).thenAnswer(call -> saved.get(call.getArgument(0)));
        when(backup.getDetails()).thenReturn(saved);
        when(backupDao.findById(1L)).thenReturn(backup);
        when(hostDao.findByName("host-1")).thenReturn(host);
        when(host.getDataCenterId()).thenReturn(3L);
        when(host.getHypervisorType()).thenReturn(Hypervisor.HypervisorType.KVM);
        when(backupDetailsDao.findDetails(eq(ThirdPartyBackupManifest.MODE_KEY), eq(ThirdPartyBackupManifest.VOLUME_MODE),
                ArgumentMatchers.isNull())).thenReturn(List.of(new BackupDetailVO(1L, ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE, false)));
        Mockito.doAnswer(call -> { saved.put(call.getArgument(1), call.getArgument(2)); return null; })
                .when(backupDetailsDao).addDetail(eq(1L), anyString(), anyString(), eq(false));
        ThirdPartyExternalRestore.Validation value = new ThirdPartyExternalRestore.Validation();
        value.provider = "ablestack-netbackup";
        value.jobid = "901";
        value.hostname = "host-1";
        value.state = "WAITING_SELECTION";
        value.code = "MULTIPLE_POINTS";
        value.reason = "untrusted path from another account";
        value.startedat = System.currentTimeMillis() - 10000L;
        value.endedat = System.currentTimeMillis();
        value.references = List.of(root, "/other-account/point");
        try (MockedStatic<CallContext> context = Mockito.mockStatic(CallContext.class)) {
            context.when(CallContext::current).thenReturn(callContextMock);
            backupManager.reportBackupArtifactRestoreValidation("901", gson.toJson(value));
            var recorded = gson.fromJson(saved.get(ThirdPartyExternalRestore.VALIDATION_LATEST_KEY), ThirdPartyExternalRestore.Validation.class);
            assertEquals(List.of(root), recorded.references);
            assertEquals("Select metadata for one VM and one restore point.", recorded.reason);
            assertEquals("901", recorded.jobid);
            // A later-arriving older Job must not hide the latest validation.
            value.jobid = "900";
            value.endedat -= 1000L;
            backupManager.reportBackupArtifactRestoreValidation("900", gson.toJson(value));
            assertEquals("901", gson.fromJson(saved.get(ThirdPartyExternalRestore.VALIDATION_LATEST_KEY), ThirdPartyExternalRestore.Validation.class).jobid);
            value.references = List.of("/other-account/point");
            value.jobid = "902";
            backupManager.reportBackupArtifactRestoreValidation("902", gson.toJson(value));
            assertFalse(saved.containsKey(ThirdPartyExternalRestore.VALIDATION_PREFIX + "902.validation"));
            value.references = List.of("/relocated/point", "host-1_123");
            backupManager.reportBackupArtifactRestoreValidation("902", gson.toJson(value));
            assertEquals(List.of("host-1_123"), gson.fromJson(saved.get(ThirdPartyExternalRestore.VALIDATION_PREFIX + "902.validation"),
                    ThirdPartyExternalRestore.Validation.class).references);
            // An older Host watcher must not attach selection warnings to the
            // exact metadata/volume Jobs already owned by Mold, even after completion.
            ThirdPartyBackupRestore.Record owned = new ThirdPartyBackupRestore.Record();
            owned.request = new ThirdPartyBackupRestore.Request();
            owned.request.jobId = "mold-restore-1";
            owned.result = new ThirdPartyBackupRestore.Result("904", true);
            owned.result.callbackJobIds = List.of("905");
            saved.put(ThirdPartyBackupRestore.recordKey(owned.request.jobId, 0), gson.toJson(owned));
            for (String managedJob : List.of("904", "905")) {
                value.jobid = managedJob;
                value.references = List.of(root);
                backupManager.reportBackupArtifactRestoreValidation(managedJob, gson.toJson(value));
                assertFalse(saved.containsKey(ThirdPartyExternalRestore.VALIDATION_PREFIX + managedJob + ".validation"));
            }
            assertEquals("902", gson.fromJson(saved.get(ThirdPartyExternalRestore.VALIDATION_LATEST_KEY), ThirdPartyExternalRestore.Validation.class).jobid);
            when(host.getDataCenterId()).thenReturn(4L);
            value.references = List.of(root);
            value.jobid = "903";
            backupManager.reportBackupArtifactRestoreValidation("903", gson.toJson(value));
            assertFalse(saved.containsKey(ThirdPartyExternalRestore.VALIDATION_PREFIX + "903.validation"));
        }
        Mockito.verifyNoInteractions(agentManager, thirdPartyBackupVolumeService, reservationDao);
        verify(backupDao, never()).update(anyLong(), any(BackupVO.class));
    }

    @Test
    public void testRestorePrimaryStorageBufferConfigKeyIsRegistered() {
        assertEquals("20", BackupManager.RestorePrimaryStorageCapacityBufferPercent.defaultValue());
        assertTrue(java.util.Arrays.stream(backupManager.getConfigKeys()).anyMatch(key ->
                "backup.restore.primary.storage.capacity.buffer.percent".equals(key.key())));
    }

    @Test
    public void testVeeamRuntimeConfigApiRegistrationFollowsBackupFrameworkAvailability() {
        overrideBackupFrameworkConfigValue();
        Class<?> runtime = org.apache.cloudstack.api.command.admin.backup.GetVeeamRuntimeConfigCmd.class;
        assertEquals(1L, backupManager.getCommands().stream().filter(runtime::equals).count());
        assertTrue(backupManager.getCommands().stream().anyMatch(command -> {
            org.apache.cloudstack.api.APICommand annotation = command.getAnnotation(org.apache.cloudstack.api.APICommand.class);
            return annotation != null && "getVeeamRuntimeConfig".equals(annotation.name());
        }));

        ReflectionTestUtils.setField(BackupManager.BackupFrameworkEnabled, "_value", false);
        assertFalse(backupManager.getCommands().contains(runtime));
    }

    @Test
    public void testThirdPartyStagingConfigKeysAreRegistered() {
        List<String> registeredKeys = new ArrayList<>();
        for (ConfigKey<?> configKey : backupManager.getConfigKeys()) {
            registeredKeys.add(configKey.key());
        }

        String[] stagingKeys = {
                "backup.thirdparty.staging.enable",
                "backup.thirdparty.staging.storage.type",
                "backup.thirdparty.staging.root.path",
                "backup.thirdparty.staging.mount.path",
                "backup.thirdparty.staging.nfs.source",
                "backup.thirdparty.staging.mount.options",
                "backup.thirdparty.staging.mount.timeout",
                "backup.thirdparty.staging.capacity.buffer.percent"
        };
        for (String stagingKey : stagingKeys) {
            assertTrue("Missing registered configuration key: " + stagingKey, registeredKeys.contains(stagingKey));
        }
    }

    @Test
    public void testExternalMetadataRestoreSupportsRbdAndQcow2WithExistingSafetyChecks() {
        overrideBackupFrameworkConfigValue();
        ConfigDepotImpl depot = (ConfigDepotImpl) ReflectionTestUtils.getField(BackupManager.ThirdPartyStagingEnable, "s_depot");
        when(depot.getConfigStringValue(eq(BackupManager.ThirdPartyStagingEnable.key()), eq(ConfigKey.Scope.Global), Mockito.isNull()))
                .thenReturn("true");
        BackupVO backup = mock(BackupVO.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        Map<String, String> details = new HashMap<>();
        when(backup.getId()).thenReturn(1L);
        when(backup.getUuid()).thenReturn("backup-1");
        when(backup.getVmId()).thenReturn(2L);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getDetail(anyString())).thenAnswer(invocation -> details.get(invocation.getArgument(0)));
        when(backupDao.findById(1L)).thenReturn(backup);
        List<BackupDetailVO> modes = new ArrayList<>();
        when(backupDetailsDao.findDetails(eq(ThirdPartyBackupManifest.MODE_KEY), eq(ThirdPartyBackupManifest.VOLUME_MODE),
                ArgumentMatchers.nullable(Boolean.class))).thenAnswer(invocation -> {
                    Boolean display = invocation.getArgument(2);
                    return modes.stream().filter(detail -> display == null || detail.isDisplay() == display)
                            .collect(java.util.stream.Collectors.toList());
                });
        when(backupDetailsDao.listDetails(1L)).thenReturn(Collections.emptyList());
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        when(vm.getUuid()).thenReturn("vm-2");
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        for (String provider : List.of("ablestack-netbackup", "ablestack-veeam")) {
            when(thirdPartyBackupStagingService.getStageRootPath(provider)).thenReturn("/new-staging/" + provider);
            for (String engine : List.of("RBD_DIFF", "QCOW2")) {
                for (String type : List.of("FULL", "INCREMENTAL")) {
                    ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.create(provider, "backup-1", "i-2-25-VM",
                            "2026.10.12.15.00.00.000", type, "host-1", "/staging/" + provider + "/i-2-25-VM/point",
                            engine, List.of(new Backup.VolumeInfo("volume-1", "ROOT.volume-1" + (engine.startsWith("RBD") ? ".raw" : ".qcow2"),
                                    Volume.Type.ROOT, 1073741824L, 0L, null, null, null)), null, null);
                    ThirdPartyBackupManifest.Artifact volume = manifest.getCurrentArtifacts().get(0);
                    volume.completed = true;
                    volume.jobId = "volume-job";
                    volume.externalId = "volume-point";
                    if ("INCREMENTAL".equals(type)) {
                        ThirdPartyBackupManifest.Artifact base = gson.fromJson(gson.toJson(volume), ThirdPartyBackupManifest.Artifact.class);
                        base.backupUuid = "parent-backup";
                        base.path = "/staging/parent/ROOT.volume-1" + (engine.startsWith("RBD") ? ".raw" : ".qcow2");
                        base.externalId = "parent-point";
                        manifest.getVolumes().get(0).chain.add(0, base);
                        volume.path = volume.path.replace(".raw", ".rbdiff");
                    }
                    ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
                    metadata.backupUuid = backup.getUuid();
                    metadata.path = "/staging/" + provider + "/i-2-25-VM/point";
                    metadata.jobId = "metadata-job";
                    metadata.externalId = "metadata-point";
                    metadata.completed = true;
                    metadata.restoreEntry = "MOLD-RESTORE.json";
                    manifest.setMetadata(metadata);
                    manifest.setComplete(true);
                    details.clear();
                    details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
                    for (boolean display : List.of(false, true)) {
                        modes.clear();
                        modes.add(new BackupDetailVO(1L, ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE, display));
                        details.remove(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY);
                        org.apache.cloudstack.api.response.BackupArtifactResolutionResponse resolved = backupManager.resolveBackupArtifact(
                                provider, metadata.externalId, "ablestack-netbackup".equals(provider) ? "123"
                                        : "b81acbeb-6cfa-424b-95b2-f4d26280a8c0", null);
                        assertTrue(provider + " " + engine + " " + type + " display=" + display, resolved.matched);
                        assertTrue(resolved.restoreallowed);
                        assertEquals("METADATA", resolved.artifacttype);
                        assertEquals("/new-staging/" + provider + "/i-2-25-VM/2026.10.12.15.00.00.000", resolved.metadatarestorepath);
                        assertEquals(metadata.path, resolved.metadatapath);
                        assertEquals("ablestack-netbackup".equals(provider) ? manifest.toJson() : null, resolved.manifest);
                        assertEquals("ablestack-netbackup".equals(provider), backupManager.resolveBackupArtifact(
                                provider, metadata.path + "/MOLD-RESTORE.json", null, null).matched);
                        assertTrue(backupManager.resolveBackupArtifact(provider, metadata.path + "/backup-manifest.json", null, null).matched);
                        assertTrue(backupManager.resolveBackupArtifact(provider, resolved.metadatarestorepath, null, null).restoreallowed);
                        assertFalse(backupManager.resolveBackupArtifact(provider, volume.externalId, null, null).restoreallowed);
                        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
                        resolved = backupManager.resolveBackupArtifact(provider, metadata.externalId, null, null);
                        assertTrue(resolved.matched);
                        assertFalse(resolved.restoreallowed);
                        assertEquals("The original VM must be Stopped before restoring metadata in the external UI", resolved.reason);
                        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
                        String rejectedJob = "ablestack-netbackup".equals(provider) ? "121" : "b81acbeb-6cfa-424b-95b2-f4d26280a8c0";
                        String rejectedKey = ThirdPartyExternalRestore.key(provider, rejectedJob);
                        details.put(rejectedKey, gson.toJson(Map.of("provider", provider, "jobId", rejectedJob, "backupUuid", "backup-1")));
                        assertTrue("A rejected Job remains claimed after the VM stops", backupManager.resolveBackupArtifact(
                                provider, metadata.externalId, rejectedJob, null).tracked);
                        details.remove(rejectedKey);
                        details.put(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, "Required Full artifact expired");
                        assertFalse(backupManager.resolveBackupArtifact(provider, metadata.externalId, null, null).restoreallowed);
                    }
                }
            }
        }
    }

    @Test
    public void testExceptionWhenUpdateWithNullId() {
        try {
            Long id = null;

            UpdateBackupOfferingCmd cmd = Mockito.spy(UpdateBackupOfferingCmd.class);
            when(cmd.getId()).thenReturn(id);

            backupManager.updateBackupOffering(cmd);
        } catch (InvalidParameterValueException e) {
            assertEquals("Unable to find Backup Offering with id: [null].", e.getMessage());
        }
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testExceptionWhenUpdateWithNonExistentId() {
        Long id = 123l;

        UpdateBackupOfferingCmd cmd = Mockito.spy(UpdateBackupOfferingCmd.class);
        when(cmd.getId()).thenReturn(id);

        backupManager.updateBackupOffering(cmd);
    }

    @Test(expected = ServerApiException.class)
    public void testExceptionWhenUpdateWithoutChanges() {
        UpdateBackupOfferingCmd cmd = Mockito.spy(UpdateBackupOfferingCmd.class);
        when(cmd.getName()).thenReturn(null);
        when(cmd.getDescription()).thenReturn(null);
        when(cmd.getAllowUserDrivenBackups()).thenReturn(null);

        Mockito.doCallRealMethod().when(cmd).execute();

        cmd.execute();
    }

    @Test
    public void testUpdateBackupOfferingSuccess() {
        Long id = 1234l;

        UpdateBackupOfferingCmd cmd = Mockito.spy(UpdateBackupOfferingCmd.class);
        when(cmd.getId()).thenReturn(id);
        when(cmd.getName()).thenReturn("New name");
        when(cmd.getDescription()).thenReturn("New description");
        when(cmd.getAllowUserDrivenBackups()).thenReturn(true);
        when(backupOfferingDetailsDao.findDomainIds(id)).thenReturn(Collections.emptyList());

        BackupOffering updated = backupManager.updateBackupOffering(cmd);
        assertEquals("New name", updated.getName());
        assertEquals("New description", updated.getDescription());
        assertEquals(true, updated.isUserDrivenBackupAllowed());
    }

    @Test
    public void restoreBackedUpVolumeTestHostIpAndDatastoreUuid() {
        BackupVO backupVO = new BackupVO();
        VMInstanceVO vm = mock(VMInstanceVO.class);
        String volumeUuid = "5f4ed903-ac23-4f8a-b595-69c73c40593f";
        String vmName = "i-2-3-VM";
        VirtualMachine.State vmState = VirtualMachine.State.Running;
        Mockito.when(vm.getName()).thenReturn(vmName);
        Mockito.when(vm.getState()).thenReturn(vmState);
        Pair<String, VirtualMachine.State> vmNameAndState = new Pair<>(vmName, vmState);

        Backup.VolumeInfo volumeInfo = mock(Backup.VolumeInfo.class);
        when(volumeInfo.getUuid()).thenReturn(volumeUuid);

        doReturn(new Pair<Boolean, String>(Boolean.TRUE, "Success"))
            .when(backupProvider).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
                any(String.class), any(String.class), any(Pair.class), any(), any(Boolean.class));

        Pair<Boolean, String> restoreBackedUpVolume = backupManager.restoreBackedUpVolume(volumeInfo, backupVO, backupProvider, hostPossibleValues, datastoresPossibleValues, vm,
                false);

        assertEquals(Boolean.TRUE, restoreBackedUpVolume.first());
        assertEquals("Success", restoreBackedUpVolume.second());

        verify(backupProvider, atLeastOnce()).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
            any(String.class), any(String.class), any(Pair.class), any(), Mockito.anyBoolean());
    }

    @Test
    public void restoreBackedUpVolumeTestHostIpAndDatastoreName() {
        BackupVO backupVO = new BackupVO();
        VMInstanceVO vm = mock(VMInstanceVO.class);
        String volumeUuid = "5f4ed903-ac23-4f8a-b595-69c73c40593f";
        String vmName = "i-2-3-VM";
        VirtualMachine.State vmState = VirtualMachine.State.Running;
        Mockito.when(vm.getName()).thenReturn(vmName);
        Mockito.when(vm.getState()).thenReturn(vmState);
        Pair<String, VirtualMachine.State> vmNameAndState = new Pair<>(vmName, vmState);

        Backup.VolumeInfo volumeInfo = mock(Backup.VolumeInfo.class);
        when(volumeInfo.getUuid()).thenReturn(volumeUuid);

        doReturn(new Pair<Boolean, String>(Boolean.TRUE, "Success2"))
            .when(backupProvider).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
                any(String.class), any(String.class), any(Pair.class), any(), any(Boolean.class));

        Pair<Boolean, String> restoreBackedUpVolume = backupManager.restoreBackedUpVolume(volumeInfo, backupVO, backupProvider, hostPossibleValues, datastoresPossibleValues, vm,
                false);

        assertEquals(Boolean.TRUE, restoreBackedUpVolume.first());
        assertEquals("Success2", restoreBackedUpVolume.second());

        verify(backupProvider, atLeastOnce()).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
            any(String.class), any(String.class), any(Pair.class), any(), Mockito.anyBoolean());
    }

    @Test
    public void restoreBackedUpVolumeTestHostNameAndDatastoreUuid() {
        BackupVO backupVO = new BackupVO();
        VMInstanceVO vm = mock(VMInstanceVO.class);
        String volumeUuid = "5f4ed903-ac23-4f8a-b595-69c73c40593f";
        String vmName = "i-2-3-VM";
        VirtualMachine.State vmState = VirtualMachine.State.Running;
        Mockito.when(vm.getName()).thenReturn(vmName);
        Mockito.when(vm.getState()).thenReturn(vmState);
        Pair<String, VirtualMachine.State> vmNameAndState = new Pair<>(vmName, vmState);

        Backup.VolumeInfo volumeInfo = mock(Backup.VolumeInfo.class);
        when(volumeInfo.getUuid()).thenReturn(volumeUuid);

        doReturn(new Pair<Boolean, String>(Boolean.TRUE, "Success3"))
            .when(backupProvider).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
                any(String.class), any(String.class), any(Pair.class), any(), any(Boolean.class));

        Pair<Boolean, String> restoreBackedUpVolume = backupManager.restoreBackedUpVolume(volumeInfo, backupVO, backupProvider, hostPossibleValues, datastoresPossibleValues, vm,
                false);

        assertEquals(Boolean.TRUE, restoreBackedUpVolume.first());
        assertEquals("Success3", restoreBackedUpVolume.second());

        verify(backupProvider, atLeastOnce()).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
            any(String.class), any(String.class), any(Pair.class), any(), Mockito.anyBoolean());
    }

    @Test
    public void restoreBackedUpVolumeTestHostAndDatastoreName() {
        BackupVO backupVO = new BackupVO();
        VMInstanceVO vm = mock(VMInstanceVO.class);
        String volumeUuid = "5f4ed903-ac23-4f8a-b595-69c73c40593f";
        String vmName = "i-2-3-VM";
        VirtualMachine.State vmState = VirtualMachine.State.Running;
        Mockito.when(vm.getName()).thenReturn(vmName);
        Mockito.when(vm.getState()).thenReturn(vmState);
        Pair<String, VirtualMachine.State> vmNameAndState = new Pair<>(vmName, vmState);

        Backup.VolumeInfo volumeInfo = mock(Backup.VolumeInfo.class);
        when(volumeInfo.getUuid()).thenReturn(volumeUuid);

        doReturn(new Pair<Boolean, String>(Boolean.TRUE, "Success4"))
            .when(backupProvider).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
                any(String.class), any(String.class), any(Pair.class), any(), any(Boolean.class));

        Pair<Boolean, String> restoreBackedUpVolume = backupManager.restoreBackedUpVolume(volumeInfo, backupVO, backupProvider, hostPossibleValues, datastoresPossibleValues, vm,
                false);

        assertEquals(Boolean.TRUE, restoreBackedUpVolume.first());
        assertEquals("Success4", restoreBackedUpVolume.second());

        verify(backupProvider, atLeastOnce()).restoreBackedUpVolume(any(Backup.class), any(Backup.VolumeInfo.class),
            any(String.class), any(String.class), any(Pair.class), any(), any(Boolean.class));
    }

    @Test
    public void tryRestoreVMTestRestoreSucceeded() throws NoTransitionException {
        BackupOffering offering = mock(BackupOffering.class);
        VolumeVO volumeVO = mock(VolumeVO.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        BackupVO backup = mock(BackupVO.class);

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            Mockito.when(ActionEventUtils.onStartedActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.eq(true), Mockito.eq(0))).thenReturn(1L);
            Mockito.when(ActionEventUtils.onCompletedActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.eq(0))).thenReturn(2L);

            Mockito.when(volumeDao.findIncludingRemovedByInstanceAndType(1L, null)).thenReturn(Collections.singletonList(volumeVO));
            Mockito.when(virtualMachineManager.stateTransitTo(Mockito.eq(vm), Mockito.eq(VirtualMachine.Event.RestoringRequested), Mockito.any())).thenReturn(true);
            Mockito.when(volumeApiService.stateTransitTo(Mockito.eq(volumeVO), Mockito.eq(Volume.Event.RestoreRequested))).thenReturn(true);

            Mockito.when(vm.getId()).thenReturn(1L);
            Mockito.when(offering.getProvider()).thenReturn("veeam");
            Mockito.doReturn(backupProvider).when(backupManager).getBackupProvider("veeam");
            Mockito.when(backupProvider.restoreVMFromBackup(vm, backup, false, null)).thenReturn(true);

            backupManager.tryRestoreVM(backup, vm, offering, "Nothing to write here.", false, null);
        }
    }

    @Test
    public void tryRestoreVMTestRestoreFails() throws NoTransitionException {
        BackupOffering offering = mock(BackupOffering.class);
        VolumeVO volumeVO = mock(VolumeVO.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        BackupVO backup = mock(BackupVO.class);

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            Mockito.when(ActionEventUtils.onStartedActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.eq(true), Mockito.eq(0))).thenReturn(1L);
            Mockito.when(ActionEventUtils.onCompletedActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.eq(0))).thenReturn(2L);

            Mockito.when(volumeDao.findIncludingRemovedByInstanceAndType(1L, null)).thenReturn(Collections.singletonList(volumeVO));
            Mockito.when(virtualMachineManager.stateTransitTo(Mockito.eq(vm), Mockito.eq(VirtualMachine.Event.RestoringRequested), Mockito.any())).thenReturn(true);
            Mockito.when(volumeApiService.stateTransitTo(Mockito.eq(volumeVO), Mockito.eq(Volume.Event.RestoreRequested))).thenReturn(true);
            Mockito.when(virtualMachineManager.stateTransitTo(Mockito.eq(vm), Mockito.eq(VirtualMachine.Event.RestoringFailed), Mockito.any())).thenReturn(true);
            Mockito.when(volumeApiService.stateTransitTo(Mockito.eq(volumeVO), Mockito.eq(Volume.Event.RestoreFailed))).thenReturn(true);

            Mockito.when(vm.getId()).thenReturn(1L);
            Mockito.when(offering.getProvider()).thenReturn("veeam");
            Mockito.doReturn(backupProvider).when(backupManager).getBackupProvider("veeam");
            Mockito.when(backupProvider.restoreVMFromBackup(vm, backup, false, null)).thenReturn(false);
            try {
                backupManager.tryRestoreVM(backup, vm, offering, "Checking message error.", false, null);
                fail("An exception is needed.");
            } catch (CloudRuntimeException e) {
                assertEquals("Error restoring Instance from Backup [Checking message error.].", e.getMessage());
            }
        }
    }

    @Test
    public void testConfigureBackupSchedule() {
        Long vmId = 1L;
        Long zoneId = 2L;
        Long accountId = 3L;
        Long domainId = 4L;
        Long backupOfferingId = 5L;

        CreateBackupScheduleCmd cmd = Mockito.mock(CreateBackupScheduleCmd.class);
        when(cmd.getVmId()).thenReturn(vmId);
        when(cmd.getTimezone()).thenReturn("GMT");
        when(cmd.getIntervalType()).thenReturn(DateUtil.IntervalType.DAILY);
        when(cmd.getMaxBackups()).thenReturn(8);
        when(cmd.getSchedule()).thenReturn("00:00:00");
        when(cmd.getQuiesceVM()).thenReturn(null);

        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        when(vm.getDataCenterId()).thenReturn(zoneId);
        when(vm.getAccountId()).thenReturn(accountId);
        when(vm.getBackupOfferingId()).thenReturn(backupOfferingId);

        overrideBackupFrameworkConfigValue();

        Account account = Mockito.mock(Account.class);
        when(accountManager.getAccount(accountId)).thenReturn(account);
        when(account.getDomainId()).thenReturn(domainId);
        Domain domain = Mockito.mock(Domain.class);
        when(domainManager.getDomain(domainId)).thenReturn(domain);
        when(resourceLimitMgr.findCorrectResourceLimitForAccount(account, Resource.ResourceType.backup, null)).thenReturn(8L);
        when(resourceLimitMgr.findCorrectResourceLimitForDomain(domain, Resource.ResourceType.backup, null)).thenReturn(8L);

        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.findById(backupOfferingId)).thenReturn(offering);
        when(offering.isUserDrivenBackupAllowed()).thenReturn(true);
        when(offering.getProvider()).thenReturn("test");

        BackupScheduleVO schedule = mock(BackupScheduleVO.class);
        when(backupScheduleDao.findByVMAndIntervalType(vmId, DateUtil.IntervalType.DAILY)).thenReturn(schedule);

        backupManager.configureBackupSchedule(cmd);

        verify(schedule, times(1)).setScheduleType((short) DateUtil.IntervalType.DAILY.ordinal());
        verify(schedule, times(1)).setSchedule("00:00:00");
        verify(schedule, times(1)).setTimezone(TimeZone.getTimeZone("GMT").getID());
        verify(schedule, times(1)).setMaxBackups(8);
    }

    @Test
    public void configureBackupScheduleTestEnsureLimitCheckIsPerformed() {
        long vmId = 1L;
        long zoneId = 2L;
        long accountId = 3L;
        long domainId = 4L;
        long backupOfferingId = 5L;

        when(createBackupScheduleCmdMock.getVmId()).thenReturn(vmId);
        when(createBackupScheduleCmdMock.getTimezone()).thenReturn("GMT");
        when(createBackupScheduleCmdMock.getIntervalType()).thenReturn(DateUtil.IntervalType.DAILY);
        when(createBackupScheduleCmdMock.getMaxBackups()).thenReturn(8);

        when(vmInstanceDao.findById(vmId)).thenReturn(vmInstanceVOMock);
        when(vmInstanceVOMock.getDataCenterId()).thenReturn(zoneId);
        when(vmInstanceVOMock.getAccountId()).thenReturn(accountId);
        when(vmInstanceVOMock.getBackupOfferingId()).thenReturn(backupOfferingId);

        when(backupOfferingDao.findById(backupOfferingId)).thenReturn(backupOfferingVOMock);
        when(backupOfferingVOMock.isUserDrivenBackupAllowed()).thenReturn(true);

        overrideBackupFrameworkConfigValue();

        when(accountManager.getAccount(accountId)).thenReturn(accountVOMock);
        when(accountVOMock.getDomainId()).thenReturn(domainId);
        when(domainManager.getDomain(domainId)).thenReturn(domainMock);
        when(resourceLimitMgr.findCorrectResourceLimitForAccount(accountVOMock, Resource.ResourceType.backup, null)).thenReturn(10L);
        when(resourceLimitMgr.findCorrectResourceLimitForDomain(domainMock, Resource.ResourceType.backup, null)).thenReturn(1L);

        InvalidParameterValueException exception = Assert.assertThrows(InvalidParameterValueException.class,
                () -> backupManager.configureBackupSchedule(createBackupScheduleCmdMock));
        Assert.assertEquals("'maxbackups' should not exceed the domain/account backup limit.", exception.getMessage());
    }

    @Test
    public void createBackupTestCreateScheduledBackup() throws ResourceAllocationException {
        Long vmId = 1L;
        Long zoneId = 2L;
        Long scheduleId = 3L;
        Long backupOfferingId = 4L;
        Long accountId = 5L;
        Long backupId = 6L;
        Long oldestBackupId = 7L;
        Long newBackupSize = 1000000000L;
        Long oldBackupSize = 400000000L;
        long domainId = 101L;

        when(vmInstanceDao.findById(vmId)).thenReturn(vmInstanceVOMock);
        when(vmInstanceVOMock.getDataCenterId()).thenReturn(zoneId);
        when(vmInstanceVOMock.getBackupOfferingId()).thenReturn(backupOfferingId);
        when(vmInstanceVOMock.getAccountId()).thenReturn(accountId);

        overrideBackupFrameworkConfigValue();
        when(backupOfferingDao.findById(backupOfferingId)).thenReturn(backupOfferingVOMock);
        when(backupOfferingVOMock.isUserDrivenBackupAllowed()).thenReturn(true);
        when(backupOfferingVOMock.getProvider()).thenReturn("testbackupprovider");

        Mockito.doReturn(scheduleId).when(backupManager).getBackupScheduleId(asyncJobVOMock);

        when(accountManager.getAccount(accountId)).thenReturn(accountVOMock);
        when(accountVOMock.getDomainId()).thenReturn(domainId);

        BackupScheduleVO schedule = mock(BackupScheduleVO.class);
        when(backupScheduleDao.findById(scheduleId)).thenReturn(schedule);
        when(schedule.getMaxBackups()).thenReturn(2);

        VolumeVO volume = mock(VolumeVO.class);
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(volume));
        when(volume.getState()).thenReturn(Volume.State.Ready);
        when(volumeApiService.getVolumePhysicalSize(null, null, null)).thenReturn(newBackupSize);

        BackupProvider backupProvider = mock(BackupProvider.class);
        Backup backup = mock(Backup.class);
        when(backup.getId()).thenReturn(backupId);
        when(backup.getSize()).thenReturn(newBackupSize);
        when(backupProvider.getName()).thenReturn("testbackupprovider");
        when(backupProvider.takeBackup(vmInstanceVOMock, null, false, scheduleId)).thenReturn(new Pair<>(true, backup));
        Map<String, BackupProvider> backupProvidersMap = new HashMap<>();
        backupProvidersMap.put(backupProvider.getName().toLowerCase(), backupProvider);
        ReflectionTestUtils.setField(backupManager, "backupProvidersMap", backupProvidersMap);

        BackupVO backupVO = mock(BackupVO.class);
        when(backupVO.getId()).thenReturn(backupId);
        BackupVO oldestBackupVO = mock(BackupVO.class);

        when(backupDao.findById(backupId)).thenReturn(backupVO);
        List<BackupVO> backups = new ArrayList<>(List.of(oldestBackupVO));
        when(backupDao.listBySchedule(scheduleId)).thenReturn(backups);

        CreateBackupCmd cmd = Mockito.mock(CreateBackupCmd.class);
        when(cmd.getVmId()).thenReturn(vmId);
        when(cmd.getName()).thenReturn("new-backup1");
        when(cmd.getQuiesceVM()).thenReturn(null);

        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            Mockito.when(ActionEventUtils.onActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(),
                    Mockito.anyLong(), Mockito.anyString())).thenReturn(1L);

            assertTrue(backupManager.createBackup(cmd, asyncJobVOMock));

            Mockito.verify(resourceLimitMgr, times(1))
                    .checkResourceLimitWithTag(accountVOMock, accountVOMock.getDomainId(), true, Resource.ResourceType.backup, null, 1L);
            Mockito.verify(resourceLimitMgr, times(1))
                    .checkResourceLimitWithTag(accountVOMock, accountVOMock.getDomainId(), true, Resource.ResourceType.backup_storage, null, newBackupSize);

            Mockito.verify(resourceLimitMgr, times(1)).incrementResourceCount(accountId, Resource.ResourceType.backup);
            Mockito.verify(resourceLimitMgr, times(1)).incrementResourceCount(accountId, Resource.ResourceType.backup_storage, newBackupSize);
            Mockito.verify(backupDao, times(1)).update(backupVO.getId(), backupVO);
            Mockito.verify(backupManager, times(1)).deleteOldestBackupFromScheduleIfRequired(vmId, scheduleId);
        }
    }

    @Test
    public void createBackupFailsWhenFastCloneFlattenIsActive() {
        Long vmId = 1L;
        Long zoneId = 2L;
        Long backupOfferingId = 4L;

        when(vmInstanceDao.findById(vmId)).thenReturn(vmInstanceVOMock);
        when(vmInstanceVOMock.getDataCenterId()).thenReturn(zoneId);
        when(vmInstanceVOMock.getBackupOfferingId()).thenReturn(backupOfferingId);

        overrideBackupFrameworkConfigValue();
        when(backupOfferingDao.findById(backupOfferingId)).thenReturn(backupOfferingVOMock);
        when(backupOfferingVOMock.isUserDrivenBackupAllowed()).thenReturn(true);
        when(backupOfferingVOMock.getProvider()).thenReturn("testbackupprovider");

        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.getName()).thenReturn("testbackupprovider");
        Map<String, BackupProvider> backupProvidersMap = new HashMap<>();
        backupProvidersMap.put(backupProvider.getName().toLowerCase(), backupProvider);
        ReflectionTestUtils.setField(backupManager, "backupProvidersMap", backupProvidersMap);

        VolumeVO volume = mock(VolumeVO.class);
        when(volume.getId()).thenReturn(11L);
        when(volume.getUuid()).thenReturn("volume-uuid");
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(volume));
        when(volumeDetailsDao.findDetail(11L, "clone.fast.flatten.status"))
                .thenReturn(new VolumeDetailVO(11L, "clone.fast.flatten.status", "pending", false));

        CreateBackupCmd cmd = Mockito.mock(CreateBackupCmd.class);
        when(cmd.getVmId()).thenReturn(vmId);
        when(cmd.getQuiesceVM()).thenReturn(null);

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.createBackup(cmd, asyncJobVOMock));

        assertTrue(exception.getMessage().contains("SharedMountPoint clone flatten is pending"));
        verify(backupProvider, never()).takeBackup(any(), any(), any());
    }

    @Test(expected = ResourceAllocationException.class)
    public void createBackupTestResourceLimitReached() throws ResourceAllocationException {
        Long vmId = 1L;
        Long zoneId = 2L;
        Long scheduleId = 3L;
        Long backupOfferingId = 4L;
        Long accountId = 5L;
        long domainId = 101L;

        when(vmInstanceDao.findById(vmId)).thenReturn(vmInstanceVOMock);
        when(vmInstanceVOMock.getDataCenterId()).thenReturn(zoneId);
        when(vmInstanceVOMock.getBackupOfferingId()).thenReturn(backupOfferingId);
        when(vmInstanceVOMock.getAccountId()).thenReturn(accountId);

        overrideBackupFrameworkConfigValue();
        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.findById(backupOfferingId)).thenReturn(offering);
        when(offering.isUserDrivenBackupAllowed()).thenReturn(true);
        when(offering.getProvider()).thenReturn("testbackupprovider");

        Account account = Mockito.mock(Account.class);
        when(accountManager.getAccount(accountId)).thenReturn(account);
        when(account.getDomainId()).thenReturn(domainId);
        Mockito.doThrow(new ResourceAllocationException("", Resource.ResourceType.backup)).when(resourceLimitMgr)
                .checkResourceLimitWithTag(account, domainId, true, Resource.ResourceType.backup, null, 1L);

        CreateBackupCmd cmd = Mockito.mock(CreateBackupCmd.class);
        when(cmd.getVmId()).thenReturn(vmId);
        when(cmd.getQuiesceVM()).thenReturn(null);

        String jobParams = "{}";
        when(asyncJobVOMock.getCmdInfo()).thenReturn(jobParams);
        when(asyncJobVOMock.getId()).thenReturn(1L);

        backupManager.createBackup(cmd, asyncJobVOMock);

        String msg = "Backup storage space resource limit exceeded for account id : " + accountId + ". Failed to create backup";
        Mockito.verify(alertManagerMock, times(1)).sendAlert(AlertManager.AlertType.ALERT_TYPE_UPDATE_RESOURCE_COUNT, 0L, 0L, msg, "Backup resource limit exceeded for account id : " + accountId
                + ". Failed to create backups; please use updateResourceLimit to increase the limit");
    }

    @Test (expected = ResourceAllocationException.class)
    public void testCreateBackupStorageLimitReached() throws ResourceAllocationException {
        Long vmId = 1L;
        Long zoneId = 2L;
        Long scheduleId = 3L;
        Long backupOfferingId = 4L;
        Long accountId = 5L;
        long domainId = 101L;
        long size = 10000L;

        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        when(vm.getDataCenterId()).thenReturn(zoneId);
        when(vm.getBackupOfferingId()).thenReturn(backupOfferingId);
        when(vm.getAccountId()).thenReturn(accountId);

        VolumeVO volume = mock(VolumeVO.class);
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(volume));
        when(volume.getState()).thenReturn(Volume.State.Ready);
        when(volumeApiService.getVolumePhysicalSize(null, null, null)).thenReturn(size);

        overrideBackupFrameworkConfigValue();
        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.findById(backupOfferingId)).thenReturn(offering);
        when(offering.isUserDrivenBackupAllowed()).thenReturn(true);
        when(offering.getProvider()).thenReturn("testbackupprovider");

        Mockito.doReturn(scheduleId).when(backupManager).getBackupScheduleId(asyncJobVOMock);

        Account account = Mockito.mock(Account.class);
        when(accountManager.getAccount(accountId)).thenReturn(account);
        when(account.getDomainId()).thenReturn(domainId);
        Mockito.doThrow(new ResourceAllocationException("", Resource.ResourceType.backup_storage))
                .when(resourceLimitMgr)
                .checkResourceLimitWithTag(account, domainId, true, Resource.ResourceType.backup_storage, null, size);

        CreateBackupCmd cmd = Mockito.mock(CreateBackupCmd.class);
        when(cmd.getVmId()).thenReturn(vmId);
        when(cmd.getQuiesceVM()).thenReturn(null);

        backupManager.createBackup(cmd, asyncJobVOMock);

        String msg = "Backup storage space resource limit exceeded for account id : " + accountId + ". Failed to create backup";
        Mockito.verify(alertManagerMock, times(1)).sendAlert(AlertManager.AlertType.ALERT_TYPE_UPDATE_RESOURCE_COUNT, 0L, 0L, msg, "Backup storage space resource limit exceeded for account id : " + accountId
                + ". Failed to create backups; please use updateResourceLimit to increase the limit");
    }

    @Test
    public void testBackupSyncTask() {
        Long dataCenterId = 1L;
        Long vmId = 2L;
        Long accountId = 3L;
        Long backup2Id = 4L;
        String restorePoint1ExternalId = "1234";
        Long backup1Size = 1 * Resource.ResourceType.bytesToGiB;
        Long backup2Size = 2 * Resource.ResourceType.bytesToGiB;
        Long newBackupSize = 3 * Resource.ResourceType.bytesToGiB;
        Long restorePointSize = 4 * Resource.ResourceType.bytesToGiB;

        overrideBackupFrameworkConfigValue();

        DataCenterVO dataCenter = mock(DataCenterVO.class);
        when(dataCenter.getId()).thenReturn(dataCenterId);
        when(dataCenterDao.listAllZones()).thenReturn(List.of(dataCenter));

        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.getName()).thenReturn("testbackupprovider");
        when(backupProvider.supportsBackgroundSync()).thenReturn(true);
        when(backupProvider.supportsOutOfBandBackupSync()).thenReturn(true);
        backupManager.setBackupProviders(List.of(backupProvider));
        backupManager.start();

        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getAccountId()).thenReturn(accountId);
        when(vm.getBackupOfferingId()).thenReturn(1L);
        List<Long> vmIds = List.of(vmId);
        when(backupDao.listVmIdsWithBackupsInZone(dataCenterId)).thenReturn(vmIds);
        when(vmInstanceDao.listByZoneAndBackupOffering(dataCenterId, null)).thenReturn(List.of(vm));
        BackupOfferingVO backupOffering = mock(BackupOfferingVO.class);
        when(backupOffering.getProvider()).thenReturn("testbackupprovider");
        when(backupOfferingDao.findById(1L)).thenReturn(backupOffering);

        Backup.RestorePoint restorePoint1 = new Backup.RestorePoint(restorePoint1ExternalId, DateUtil.now(), "Full", restorePointSize, 0L);
        Backup.RestorePoint restorePoint2 = new Backup.RestorePoint("12345", DateUtil.now(), "Full", restorePointSize, 0L);
        List<Backup.RestorePoint> restorePoints = new ArrayList<>(List.of(restorePoint1, restorePoint2));
        when(backupProvider.listRestorePoints(vm)).thenReturn(restorePoints);

        BackupVO backupInDb1 = new BackupVO();
        backupInDb1.setDetails(new HashMap<>());
        backupInDb1.setSize(backup1Size);
        backupInDb1.setAccountId(accountId);
        backupInDb1.setExternalId(restorePoint1ExternalId);

        BackupVO backupInDb2 = new BackupVO();
        backupInDb2.setDetails(new HashMap<>());
        backupInDb2.setSize(backup2Size);
        backupInDb2.setAccountId(accountId);
        backupInDb2.setExternalId(null);
        ReflectionTestUtils.setField(backupInDb2, "id", backup2Id);
        when(backupDao.findById(backup2Id)).thenReturn(backupInDb2);

        when(backupDao.listByVmId(null, vmId)).thenReturn(List.of(backupInDb1, backupInDb2));

        BackupVO newBackupEntry = new BackupVO();
        newBackupEntry.setSize(newBackupSize);
        when(backupProvider.createNewBackupEntryForRestorePoint(restorePoint2, vm)).thenReturn(newBackupEntry);

        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            Mockito.when(ActionEventUtils.onActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(),
                    Mockito.anyLong(), Mockito.anyString())).thenReturn(1L);

            try (MockedStatic<UsageEventUtils> ignored2 = Mockito.mockStatic(UsageEventUtils.class)) {

                BackupManagerImpl.BackupSyncTask backupSyncTask = backupManager.new BackupSyncTask(backupManager);
                backupSyncTask.runInContext();

                verify(resourceLimitMgr, times(1)).decrementResourceCount(accountId, Resource.ResourceType.backup_storage, backup1Size);
                verify(resourceLimitMgr, times(1)).incrementResourceCount(accountId, Resource.ResourceType.backup_storage, restorePointSize);
                Assert.assertEquals(backupInDb1.getSize(), restorePointSize);

                verify(resourceLimitMgr, times(1)).incrementResourceCount(accountId, Resource.ResourceType.backup);
                verify(resourceLimitMgr, times(1)).incrementResourceCount(accountId, Resource.ResourceType.backup_storage, newBackupSize);

                verify(resourceLimitMgr, times(1)).decrementResourceCount(accountId, Resource.ResourceType.backup);
                verify(resourceLimitMgr, times(1)).decrementResourceCount(accountId, Resource.ResourceType.backup_storage, backup2Size);
            }
        }
    }

    @Test
    public void checkCallerAccessToBackupScheduleVmTestExecuteAccessCheckMethods() {
        long vmId = 1L;
        long dataCenterId = 2L;

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            Mockito.when(vmInstanceDao.findById(vmId)).thenReturn(vmInstanceVOMock);
            Mockito.when(vmInstanceVOMock.getDataCenterId()).thenReturn(dataCenterId);
            Mockito.when(backupManager.isDisabled(dataCenterId)).thenReturn(false);

            mockedCallContext.when(CallContext::current).thenReturn(callContextMock);
            Mockito.when(callContextMock.getCallingAccount()).thenReturn(accountVOMock);
            Mockito.doNothing().when(accountManager).checkAccess(accountVOMock, null, true, vmInstanceVOMock);
            backupManager.checkCallerAccessToBackupScheduleVm(vmId);

            verify(accountManager, times(1)).checkAccess(accountVOMock, null, true, vmInstanceVOMock);
        }
    }

    @Test
    public void deleteAllVmBackupSchedulesTestReturnSuccessWhenAllSchedulesAreDeleted() {
        long vmId = 1L;
        List<BackupScheduleVO> backupSchedules = List.of(Mockito.mock(BackupScheduleVO.class), Mockito.mock(BackupScheduleVO.class));
        Mockito.when(backupScheduleDao.listByVM(vmId)).thenReturn(backupSchedules);
        Mockito.when(backupSchedules.get(0).getId()).thenReturn(2L);
        Mockito.when(backupSchedules.get(1).getId()).thenReturn(3L);
        Mockito.when(backupScheduleDao.remove(Mockito.anyLong())).thenReturn(true);

        boolean success = backupManager.deleteAllVmBackupSchedules(vmId);
        assertTrue(success);
        Mockito.verify(backupScheduleDao, times(2)).remove(Mockito.anyLong());
    }

    @Test
    public void deleteAllVmBackupSchedulesTestReturnFalseWhenAnyDeletionFails() {
        long vmId = 1L;
        List<BackupScheduleVO> backupSchedules = List.of(Mockito.mock(BackupScheduleVO.class), Mockito.mock(BackupScheduleVO.class));
        Mockito.when(backupScheduleDao.listByVM(vmId)).thenReturn(backupSchedules);
        Mockito.when(backupSchedules.get(0).getId()).thenReturn(2L);
        Mockito.when(backupSchedules.get(1).getId()).thenReturn(3L);
        Mockito.when(backupScheduleDao.remove(2L)).thenReturn(true);
        Mockito.when(backupScheduleDao.remove(3L)).thenReturn(false);

        boolean success = backupManager.deleteAllVmBackupSchedules(vmId);
        assertFalse(success);
        Mockito.verify(backupScheduleDao, times(2)).remove(Mockito.anyLong());
    }

    @Test(expected = InvalidParameterValueException.class)
    public void deleteBackupScheduleTestThrowExceptionWhenVmIdAndScheduleIdAreNull() {
        when(deleteBackupScheduleCmdMock.getVmId()).thenReturn(null);
        when(deleteBackupScheduleCmdMock.getId()).thenReturn(null);

        backupManager.deleteBackupSchedule(deleteBackupScheduleCmdMock);
    }

    @Test
    public void deleteBackupScheduleTestDeleteVmSchedulesWhenVmIdIsSpecified() {
        long vmId = 1L;

        when(deleteBackupScheduleCmdMock.getId()).thenReturn(null);
        when(deleteBackupScheduleCmdMock.getVmId()).thenReturn(vmId);
        Mockito.doNothing().when(backupManager).checkCallerAccessToBackupScheduleVm(vmId);
        Mockito.doReturn(true).when(backupManager).deleteAllVmBackupSchedules(vmId);

        boolean success = backupManager.deleteBackupSchedule(deleteBackupScheduleCmdMock);
        assertTrue(success);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void deleteBackupScheduleTestThrowExceptionWhenSpecificScheduleIsNotFound() {
        long id = 1L;
        when(deleteBackupScheduleCmdMock.getId()).thenReturn(id);
        backupManager.deleteBackupSchedule(deleteBackupScheduleCmdMock);
    }

    @Test
    public void deleteBackupScheduleTestDeleteSpecificScheduleWhenItsIdIsSpecified() {
        long id = 1L;
        long vmId = 2L;
        when(deleteBackupScheduleCmdMock.getId()).thenReturn(id);
        when(deleteBackupScheduleCmdMock.getVmId()).thenReturn(null);
        when(backupScheduleDao.findById(id)).thenReturn(backupScheduleVOMock);
        when(backupScheduleVOMock.getVmId()).thenReturn(vmId);
        Mockito.doNothing().when(backupManager).checkCallerAccessToBackupScheduleVm(vmId);
        when(backupScheduleVOMock.getId()).thenReturn(id);
        when(backupScheduleDao.remove(id)).thenReturn(true);

        boolean success = backupManager.deleteBackupSchedule(deleteBackupScheduleCmdMock);
        assertTrue(success);
    }

    @Test
    public void testGetBackupDetailsFromVM() {
        Long vmId = 1L;
        VirtualMachine vm = mock(VirtualMachine.class);
        when(vm.getServiceOfferingId()).thenReturn(1L);
        when(vm.getTemplateId()).thenReturn(2L);
        when(vm.getId()).thenReturn(vmId);

        ServiceOfferingVO serviceOffering = mock(ServiceOfferingVO.class);
        when(serviceOffering.getUuid()).thenReturn("service-offering-uuid");
        when(serviceOfferingDao.findById(1L)).thenReturn(serviceOffering);
        VMTemplateVO template = mock(VMTemplateVO.class);
        when(template.getUuid()).thenReturn("template-uuid");
        when(vmTemplateDao.findById(2L)).thenReturn(template);

        VMInstanceDetailVO vmInstanceDetail = mock(VMInstanceDetailVO.class);
        when(vmInstanceDetail.getName()).thenReturn("mocked-detail-name");
        when(vmInstanceDetail.getValue()).thenReturn("mocked-detail-value");
        List<VMInstanceDetailVO> vmDetails = Collections.singletonList(vmInstanceDetail);
        when(vmInstanceDetailsDao.listDetails(vmId)).thenReturn(vmDetails);

        UserVmJoinVO userVmJoinVO = mock(UserVmJoinVO.class);
        when(userVmJoinVO.getNetworkUuid()).thenReturn("mocked-network-uuid");
        List<UserVmJoinVO> userVmJoinVOs = Collections.singletonList(userVmJoinVO);
        when(userVmJoinDao.searchByIds(vmId)).thenReturn(userVmJoinVOs);

        Map<String, String> details = backupManager.getBackupDetailsFromVM(vm);

        assertEquals("service-offering-uuid", details.get(ApiConstants.SERVICE_OFFERING_ID));
        assertEquals("[{\"networkid\":\"mocked-network-uuid\"}]", details.get(ApiConstants.NICS));
        assertEquals("{\"mocked-detail-name\":\"mocked-detail-value\"}", details.get(ApiConstants.VM_SETTINGS));
    }

    @Test
    public void getDataDiskInfoListFromBackup() {
        Long size1 = 5L * 1024 * 1024 * 1024;
        Long size2 = 10L * 1024 * 1024 * 1024;
        Backup backup = mock(Backup.class);

        Backup.VolumeInfo volumeInfo0 = mock(Backup.VolumeInfo.class);
        when(volumeInfo0.getType()).thenReturn(Volume.Type.ROOT);
        Backup.VolumeInfo volumeInfo1 = mock(Backup.VolumeInfo.class);
        when(volumeInfo1.getDiskOfferingId()).thenReturn("disk-offering-uuid-1");
        when(volumeInfo1.getSize()).thenReturn(size1);
        when(volumeInfo1.getMinIops()).thenReturn(100L);
        when(volumeInfo1.getMaxIops()).thenReturn(300L);
        when(volumeInfo1.getType()).thenReturn(Volume.Type.DATADISK);
        when(volumeInfo1.getDeviceId()).thenReturn(1L);
        Backup.VolumeInfo volumeInfo2 = mock(Backup.VolumeInfo.class);
        when(volumeInfo2.getDiskOfferingId()).thenReturn("disk-offering-uuid-2");
        when(volumeInfo2.getSize()).thenReturn(size2);
        when(volumeInfo2.getMinIops()).thenReturn(200L);
        when(volumeInfo2.getMaxIops()).thenReturn(400L);
        when(volumeInfo2.getType()).thenReturn(Volume.Type.DATADISK);
        when(volumeInfo2.getDeviceId()).thenReturn(2L);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(volumeInfo0, volumeInfo1, volumeInfo2));

        DiskOfferingVO diskOffering1 = mock(DiskOfferingVO.class);
        when(diskOffering1.getUuid()).thenReturn("disk-offering-uuid-1");
        when(diskOffering1.getState()).thenReturn(DiskOffering.State.Active);

        DiskOfferingVO diskOffering2 = mock(DiskOfferingVO.class);
        when(diskOffering2.getUuid()).thenReturn("disk-offering-uuid-2");
        when(diskOffering2.getState()).thenReturn(DiskOffering.State.Active);

        when(diskOfferingDao.findByUuid("disk-offering-uuid-1")).thenReturn(diskOffering1);
        when(diskOfferingDao.findByUuid("disk-offering-uuid-2")).thenReturn(diskOffering2);

        List<VmDiskInfo> vmDiskInfoList = backupManager.getDataDiskInfoListFromBackup(backup);

        assertEquals(2, vmDiskInfoList.size());
        assertEquals("disk-offering-uuid-1", vmDiskInfoList.get(0).getDiskOffering().getUuid());
        assertEquals(Long.valueOf(5), vmDiskInfoList.get(0).getSize());
        assertEquals(Long.valueOf(1), vmDiskInfoList.get(0).getDeviceId());
        assertEquals(Long.valueOf(100), vmDiskInfoList.get(0).getMinIops());
        assertEquals(Long.valueOf(300), vmDiskInfoList.get(0).getMaxIops());

        assertEquals("disk-offering-uuid-2", vmDiskInfoList.get(1).getDiskOffering().getUuid());
        assertEquals(Long.valueOf(10), vmDiskInfoList.get(1).getSize());
        assertEquals(Long.valueOf(2), vmDiskInfoList.get(1).getDeviceId());
        assertEquals(Long.valueOf(200), vmDiskInfoList.get(1).getMinIops());
        assertEquals(Long.valueOf(400), vmDiskInfoList.get(1).getMaxIops());
    }

    @Test
    public void getDataDiskInfoListFromBackupNullIops() {
        Long size = 5L * 1024 * 1024 * 1024;
        Backup backup = mock(Backup.class);
        Backup.VolumeInfo volumeInfo1 = mock(Backup.VolumeInfo.class);
        when(volumeInfo1.getDiskOfferingId()).thenReturn("disk-offering-uuid-1");
        when(volumeInfo1.getSize()).thenReturn(size);
        when(volumeInfo1.getMinIops()).thenReturn(null);
        when(volumeInfo1.getMaxIops()).thenReturn(null);
        when(volumeInfo1.getType()).thenReturn(Volume.Type.DATADISK);
        when(volumeInfo1.getDeviceId()).thenReturn(1L);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(volumeInfo1));

        DiskOfferingVO diskOffering = mock(DiskOfferingVO.class);
        when(diskOffering.getUuid()).thenReturn("disk-offering-uuid-1");
        when(diskOffering.getState()).thenReturn(DiskOffering.State.Active);

        when(diskOfferingDao.findByUuid("disk-offering-uuid-1")).thenReturn(diskOffering);

        List<VmDiskInfo> vmDiskInfoList = backupManager.getDataDiskInfoListFromBackup(backup);

        assertEquals(1, vmDiskInfoList.size());
        assertEquals("disk-offering-uuid-1", vmDiskInfoList.get(0).getDiskOffering().getUuid());
        assertEquals(Long.valueOf(5), vmDiskInfoList.get(0).getSize());
        assertEquals(Long.valueOf(1), vmDiskInfoList.get(0).getDeviceId());
        assertNull(vmDiskInfoList.get(0).getMinIops());
        assertNull(vmDiskInfoList.get(0).getMaxIops());
    }

    @Test (expected = InvalidParameterValueException.class)
    public void testCheckVmDisksSizeAgainstBackup() {
        Long sizeInBackup = 5L * 1024 * 1024 * 1024;
        Long sizeInCmd = 2L;
        Backup backup = mock(Backup.class);
        Backup.VolumeInfo volumeInfo = mock(Backup.VolumeInfo.class);
        when(volumeInfo.getDiskOfferingId()).thenReturn("disk-offering-uuid-1");
        when(volumeInfo.getSize()).thenReturn(sizeInBackup);
        when(volumeInfo.getType()).thenReturn(Volume.Type.DATADISK);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(volumeInfo));

        DiskOfferingVO diskOffering = mock(DiskOfferingVO.class);
        when(diskOffering.getState()).thenReturn(DiskOffering.State.Active);
        when(diskOfferingDao.findByUuid("disk-offering-uuid-1")).thenReturn(diskOffering);
        List<VmDiskInfo> vmDiskInfoList = List.of(new VmDiskInfo(diskOffering, sizeInCmd, 1L, null, null));

        backupManager.checkVmDisksSizeAgainstBackup(vmDiskInfoList, backup);
    }

    @Test
    public void testGetRootDiskInfoFromBackup() {
        Long size = 5L * 1024 * 1024 * 1024;
        Backup backup = mock(Backup.class);
        Backup.VolumeInfo volumeInfo = mock(Backup.VolumeInfo.class);
        when(volumeInfo.getDiskOfferingId()).thenReturn("root-disk-offering-uuid");
        when(volumeInfo.getSize()).thenReturn(size);
        when(volumeInfo.getType()).thenReturn(Volume.Type.ROOT);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(volumeInfo));

        DiskOfferingVO diskOffering = mock(DiskOfferingVO.class);
        when(diskOffering.getUuid()).thenReturn("root-disk-offering-uuid");
        when(diskOfferingDao.findByUuid("root-disk-offering-uuid")).thenReturn(diskOffering);

        VmDiskInfo VmDiskInfo = backupManager.getRootDiskInfoFromBackup(backup);

        assertEquals("root-disk-offering-uuid", VmDiskInfo.getDiskOffering().getUuid());
        assertEquals(Long.valueOf(5), VmDiskInfo.getSize());
        assertNull(VmDiskInfo.getDeviceId());
    }

    private BackupProvider nasProvider(final String name) {
        BackupProvider provider = mock(BackupProvider.class);
        when(provider.getName()).thenReturn(name);
        return provider;
    }

    @Test
    public void testListBackupProvidersKeepsBothNasPlugins() {
        BackupProvider nas = nasProvider("nas");
        BackupProvider ablestackNas = nasProvider("ablestack-nas");
        backupManager.setBackupProviders(List.of(nas, ablestackNas, nas));

        assertEquals(List.of(nas, ablestackNas), backupManager.listBackupProviders());
    }

    @Test
    public void testZoneProviderListKeepsBothNasPlugins() {
        overrideBackupFrameworkConfigValue();
        ConfigDepotImpl depot = (ConfigDepotImpl) ReflectionTestUtils.getField(BackupManager.BackupProviderPlugin, "s_depot");
        when(depot.getConfigStringValue(BackupManager.BackupProviderPlugin.key(), ConfigKey.Scope.Zone, 1L))
                .thenReturn("nas, ablestack-nas, nas");
        BackupProvider nas = nasProvider("nas");
        BackupProvider ablestackNas = nasProvider("ablestack-nas");
        ReflectionTestUtils.setField(backupManager, "backupProvidersMap", Map.of("nas", nas, "ablestack-nas", ablestackNas));

        assertEquals(List.of(nas, ablestackNas), backupManager.getBackupProvidersForZone(1L));
    }

    @Test
    public void testNasProviderLookupDoesNotFallBackToOtherPlugin() {
        for (String registered : List.of("nas", "ablestack-nas")) {
            BackupProvider provider = nasProvider(registered);
            ReflectionTestUtils.setField(backupManager, "backupProvidersMap", Map.of(registered, provider));
            assertEquals(provider, backupManager.getBackupProvider(registered));
            String missing = "nas".equals(registered) ? "ablestack-nas" : "nas";
            try {
                backupManager.getBackupProvider(missing);
                fail("A different NAS plugin must not be used as a fallback");
            } catch (CloudRuntimeException e) {
                assertTrue(e.getMessage().contains(missing));
            }
        }
    }

    @Test
    public void testExternalNasOfferingsOnlyUseRequestedPlugin() {
        doNothing().when(backupManager).validateBackupForZone(1L);
        Account caller = CallContext.current().getCallingAccount();
        when(accountServiceMock.isRootAdmin(caller.getId())).thenReturn(true);
        BackupProvider nas = nasProvider("nas");
        BackupProvider ablestackNas = nasProvider("ablestack-nas");
        BackupOffering nasOffering = mock(BackupOffering.class);
        BackupOffering ablestackOffering = mock(BackupOffering.class);
        doReturn(List.of(nas, ablestackNas)).when(backupManager).getBackupProvidersForZone(1L);
        when(nas.listBackupOfferings(1L)).thenReturn(List.of(nasOffering));
        when(ablestackNas.listBackupOfferings(1L)).thenReturn(List.of(ablestackOffering));

        assertEquals(List.of(nasOffering), backupManager.listBackupProviderOfferings(1L, "nas"));
        assertEquals(List.of(ablestackOffering), backupManager.listBackupProviderOfferings(1L, "ablestack-nas"));
        verify(nas, times(1)).listBackupOfferings(1L);
        verify(ablestackNas, times(1)).listBackupOfferings(1L);
    }

    @Test
    public void testImportNasOfferingRejectsOtherEnabledPlugin() {
        doNothing().when(backupManager).validateBackupForZone(1L);
        for (String enabled : List.of("nas", "ablestack-nas")) {
            BackupProvider provider = nasProvider(enabled);
            doReturn(List.of(provider)).when(backupManager).getBackupProvidersForZone(1L);
            ImportBackupOfferingCmd cmd = mock(ImportBackupOfferingCmd.class);
            when(cmd.getZoneId()).thenReturn(1L);
            when(cmd.getProvider()).thenReturn("nas".equals(enabled) ? "ablestack-nas" : "nas");
            try {
                backupManager.importBackupOffering(cmd);
                fail("An offering must use the requested plugin");
            } catch (CloudRuntimeException e) {
                assertTrue(e.getMessage().contains("is not enabled for zone"));
            }
        }
        verify(backupOfferingDao, never()).persist(any(BackupOfferingVO.class));
    }

    @Test
    public void testImportNasOfferingPersistsActualPluginName() {
        doNothing().when(backupManager).validateBackupForZone(1L);
        BackupProvider nas = nasProvider("nas");
        BackupProvider ablestackNas = nasProvider("ablestack-nas");
        doReturn(List.of(nas, ablestackNas)).when(backupManager).getBackupProvidersForZone(1L);
        when(backupOfferingDao.persist(any(BackupOfferingVO.class))).thenAnswer(invocation -> invocation.getArgument(0));
        for (BackupProvider provider : List.of(nas, ablestackNas)) {
            String providerName = provider.getName();
            ImportBackupOfferingCmd cmd = mock(ImportBackupOfferingCmd.class);
            when(cmd.getZoneId()).thenReturn(1L);
            when(cmd.getProvider()).thenReturn(providerName);
            when(cmd.getExternalId()).thenReturn("external-" + providerName);
            when(cmd.getName()).thenReturn("offering-" + providerName);
            when(provider.isValidProviderOffering(1L, cmd.getExternalId())).thenReturn(true);
            when(provider.checkBackupAgent(1L)).thenReturn(true);
            when(provider.importBackupPlan(1L, null, cmd.getExternalId())).thenReturn(true);

            BackupOffering offering = backupManager.importBackupOffering(cmd);

            assertEquals(provider.getName(), offering.getProvider());
            verify(provider).isValidProviderOffering(1L, cmd.getExternalId());
        }
    }

    @Test
    public void testImportBackupOffering() {
        ImportBackupOfferingCmd cmd = Mockito.mock(ImportBackupOfferingCmd.class);
        when(cmd.getZoneId()).thenReturn(1L);
        when(cmd.getExternalId()).thenReturn("external-id");
        when(cmd.getProvider()).thenReturn("testbackupprovider");
        when(cmd.getName()).thenReturn("Test Offering");
        when(cmd.getDescription()).thenReturn("Test Description");
        when(cmd.getUserDrivenBackups()).thenReturn(true);

        overrideBackupFrameworkConfigValue();

        when(backupOfferingDao.findByExternalId("external-id", 1L)).thenReturn(null);
        when(backupOfferingDao.findByName("Test Offering", 1L)).thenReturn(null);

        BackupOfferingVO offering = new BackupOfferingVO(1L, "external-id", "testbackupprovider", "Test Offering", "Test Description", true, null);
        when(backupOfferingDao.persist(any(BackupOfferingVO.class))).thenReturn(offering);
        when(backupProvider.isValidProviderOffering(cmd.getZoneId(), cmd.getExternalId())).thenReturn(true);
        when(backupProvider.checkBackupAgent(cmd.getZoneId())).thenReturn(true);
        when(backupProvider.importBackupPlan(cmd.getZoneId(), null, cmd.getExternalId())).thenReturn(true);

        BackupOffering result = backupManager.importBackupOffering(cmd);

        assertEquals("Test Offering", result.getName());
        assertEquals("Test Description", result.getDescription());
        assertTrue(result.isUserDrivenBackupAllowed());
        assertEquals("external-id", result.getExternalId());
        assertEquals("testbackupprovider", result.getProvider());
    }

    @Test
    public void testCreateVolumeInfoFromVolumes() {
        Long diskOfferingId = 5L;
        DiskOfferingVO diskOffering = Mockito.mock(DiskOfferingVO.class);
        Mockito.when(diskOffering.getUuid()).thenReturn("disk-offering-uuid");
        Mockito.when(diskOfferingDao.findById(diskOfferingId)).thenReturn(diskOffering);

        List<VolumeVO> volumes = new ArrayList<>();
        VolumeVO volume1 = new VolumeVO(Volume.Type.ROOT, "vol1", 1L, 2L, 3L,
                diskOfferingId, null, 1024L, null, null, null);
        volume1.setUuid("uuid1");
        volume1.setPath("path1");
        volume1.setDeviceId(0L);
        volume1.setVolumeType(Volume.Type.ROOT);
        volumes.add(volume1);

        VolumeVO volume2 = new VolumeVO(Volume.Type.ROOT, "vol2", 1L, 2L, 3L,
                diskOfferingId, null, 2048L, 1000L, 2000L, null);
        volume2.setUuid("uuid2");
        volume2.setPath("path2");
        volume2.setDeviceId(1L);
        volume2.setVolumeType(Volume.Type.DATADISK);
        volumes.add(volume2);

        String expectedJson = "[{\"uuid\":\"uuid1\",\"type\":\"ROOT\",\"size\":1024,\"path\":\"path1\",\"deviceId\":0,\"diskOfferingId\":\"disk-offering-uuid\"},{\"uuid\":\"uuid2\",\"type\":\"DATADISK\",\"size\":2048,\"path\":\"path2\",\"deviceId\":1,\"diskOfferingId\":\"disk-offering-uuid\",\"minIops\":1000,\"maxIops\":2000}]";
        String actualJson = backupManager.createVolumeInfoFromVolumes(new ArrayList<>(volumes));

        assertEquals(expectedJson, actualJson);
    }

    @Test
    public void testAssignVMToBackupOffering() {
        Long vmId = 1L;
        Long offeringId = 2L;

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        Account owner = mock(Account.class);


        overrideBackupFrameworkConfigValue();

        when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        when(backupOfferingDao.findById(offeringId)).thenReturn(offering);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getDataCenterId()).thenReturn(1L);
        when(vm.getBackupOfferingId()).thenReturn(null);
        when(offering.getProvider()).thenReturn("testbackupprovider");
        when(backupProvider.assignVMToBackupOffering(vm, offering)).thenReturn(true);
        when(vm.getAccountId()).thenReturn(3L);
        when(accountManager.getAccount(vm.getAccountId())).thenReturn(owner);
        when(vmInstanceDao.update(1L, vm)).thenReturn(true);

        try (MockedStatic<UsageEventUtils> ignored2 = Mockito.mockStatic(UsageEventUtils.class)) {
            boolean result = backupManager.assignVMToBackupOffering(vmId, offeringId);

            assertTrue(result);
            verify(vmInstanceDao, times(1)).findById(vmId);
            verify(backupOfferingDao, times(1)).findById(offeringId);
            verify(backupManager, times(1)).getBackupProvider("testbackupprovider");
        }
    }

    @Test
    public void testRunningGfs2RawVmCanAssignOfferingButCannotExecuteOfflineBackup() {
        Long vmId = 1L;
        Long offeringId = 2L;
        String provider = "ablestack-nas";
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getHypervisorType()).thenReturn(Hypervisor.HypervisorType.KVM);
        when(vm.getBackupOfferingId()).thenReturn(null);
        when(vm.getDataCenterId()).thenReturn(1L);
        when(vm.getAccountId()).thenReturn(3L);
        when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        when(vmInstanceDao.update(vmId, vm)).thenReturn(true);
        when(accountManager.getAccount(3L)).thenReturn(mock(Account.class));

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getId()).thenReturn(offeringId);
        when(offering.getProvider()).thenReturn(provider);
        when(backupOfferingDao.findById(offeringId)).thenReturn(offering);
        doReturn(backupProvider).when(backupManager).getBackupProvider(provider);
        doNothing().when(backupManager).validateBackupForZone(1L);
        when(backupProvider.assignVMToBackupOffering(vm, offering)).thenReturn(true);

        VolumeVO volume = new VolumeVO(Volume.Type.ROOT, "raw-root", 3L, 1L, 1L,
                5L, null, 1024L, null, null, null);
        volume.setFormat(Storage.ImageFormat.RAW);
        volume.setPoolId(10L);
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(volume));
        DiskOfferingVO diskOffering = mock(DiskOfferingVO.class);
        when(diskOffering.getUuid()).thenReturn("raw-disk-offering");
        when(diskOfferingDao.findById(5L)).thenReturn(diskOffering);
        StoragePoolVO pool = mock(StoragePoolVO.class);
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(primaryDataStoreDao.findById(10L)).thenReturn(pool);

        AblestackSharedRawBackupService sharedRaw = mock(AblestackSharedRawBackupService.class);
        doThrow(new CloudRuntimeException("BACKUP_VM_NOT_STOPPED")).when(sharedRaw).checkSources(vmId);
        ReflectionTestUtils.setField(backupSnapshotGuard, "vmDao", vmInstanceDao);
        ReflectionTestUtils.setField(backupSnapshotGuard, "volumeDao", volumeDao);
        ReflectionTestUtils.setField(backupSnapshotGuard, "poolDao", primaryDataStoreDao);
        ReflectionTestUtils.setField(backupSnapshotGuard, "sharedRaw", sharedRaw);
        Mockito.doCallRealMethod().when(backupSnapshotGuard).checkBackupSource(vmId, provider);

        try (MockedStatic<UsageEventUtils> ignored = Mockito.mockStatic(UsageEventUtils.class)) {
            assertTrue(backupManager.assignVMToBackupOffering(vmId, offeringId));
        }
        verify(vm).setBackupOfferingId(offeringId);
        verify(vmInstanceDao).update(vmId, vm);

        when(vm.getBackupOfferingId()).thenReturn(offeringId);
        CreateBackupCmd cmd = mock(CreateBackupCmd.class);
        when(cmd.getVmId()).thenReturn(vmId);
        CloudRuntimeException error = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.createBackup(cmd, asyncJobVOMock));
        assertEquals("BACKUP_VM_NOT_STOPPED", error.getMessage());
        verify(backupProvider, never()).takeBackup(any(), any(), ArgumentMatchers.anyBoolean(), any());
    }

    private VMInstanceVO commvaultOfferingRemovalVm() {
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(1L);
        when(vm.getBackupOfferingId()).thenReturn(3L);
        when(vmInstanceDao.findByIdIncludingRemoved(1L)).thenReturn(vm);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-commvault");
        when(offering.getId()).thenReturn(3L);
        when(backupOfferingDao.findById(3L)).thenReturn(offering);
        doReturn(backupProvider).when(backupManager).getBackupProvider("ablestack-commvault");
        doNothing().when(backupManager).validateBackupForZone(any());
        return vm;
    }

    @Test
    public void testAblestackCommvaultOfferingRemovalRejectsActiveOperationsEvenWhenForced() {
        VMInstanceVO vm = commvaultOfferingRemovalVm();
        doThrow(new CloudRuntimeException("Backup or restore is active")).when(ablestackBackupVmRemovalGuard).checkOfferingRemoval(1L);
        assertFalse(backupManager.removeVMFromBackupOffering(1L, false));
        assertFalse(backupManager.removeVMFromBackupOffering(1L, true));
        verify(backupProvider, never()).removeVMFromBackupOffering(vm);
        verify(vmInstanceDao, never()).update(anyLong(), any());
        verify(backupDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackCommvaultFailedOfferingRemovalRetainsAssignmentAndBackupsEvenWhenForced() {
        VMInstanceVO vm = commvaultOfferingRemovalVm();
        when(backupProvider.removeVMFromBackupOffering(vm)).thenReturn(false);
        assertFalse(backupManager.removeVMFromBackupOffering(1L, true));
        verify(vm, never()).setBackupOfferingId(null);
        verify(vmInstanceDao, never()).update(anyLong(), any());
        verify(backupDao, never()).remove(anyLong());
        verify(backupScheduleDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackCommvaultOfferingRemovalPreservesAllHistoryWithOrWithoutForce() {
        VMInstanceVO vm = commvaultOfferingRemovalVm();
        when(backupProvider.removeVMFromBackupOffering(vm)).thenReturn(true);
        when(vmInstanceDao.update(1L, vm)).thenReturn(true);
        BackupVO commvault = mock(BackupVO.class);
        when(commvault.getId()).thenReturn(10L);
        BackupVO nas = mock(BackupVO.class);
        when(nas.getId()).thenReturn(11L);
        when(backupDao.listByVmId(null, 1L)).thenReturn(List.of(commvault, nas));
        BackupScheduleVO schedule = mock(BackupScheduleVO.class);
        when(schedule.getId()).thenReturn(61L);
        when(backupScheduleDao.listByVM(1L)).thenReturn(List.of(schedule));
        try (MockedStatic<UsageEventUtils> usage = Mockito.mockStatic(UsageEventUtils.class)) {
            assertTrue(backupManager.removeVMFromBackupOffering(1L, false));
            assertTrue(backupManager.removeVMFromBackupOffering(1L, true));
        }
        verify(backupDao, never()).remove(anyLong());
        verify(vm, times(2)).setBackupOfferingId(null);
        verify(backupScheduleDao, times(2)).remove(61L);
        verify(ablestackBackupVmRemovalGuard, times(2)).checkOfferingRemoval(1L);
    }

    @Test
    public void testAblestackCommvaultOfferingRemovalWaitsForPendingRestoreRequests() {
        VMInstanceVO vm = commvaultOfferingRemovalVm();
        BackupVO backup = mock(BackupVO.class);
        when(backup.getUuid()).thenReturn("backup-uuid");
        when(backupDao.listByVmId(null, 1L)).thenReturn(List.of(backup));
        when(asyncJobManager.countPendingJobs(eq("backup-uuid"), any(String[].class))).thenReturn(1L);

        assertFalse(backupManager.removeVMFromBackupOffering(1L, true));

        verify(backupProvider, never()).removeVMFromBackupOffering(vm);
        verify(backupScheduleDao, never()).remove(anyLong());
        verify(vmInstanceDao, never()).update(anyLong(), any());
    }

    @Test
    public void testAblestackCommvaultImportRejectsAnotherOfferingInTheSameZone() {
        ImportBackupOfferingCmd cmd = mock(ImportBackupOfferingCmd.class);
        when(cmd.getZoneId()).thenReturn(1L);
        when(cmd.getProvider()).thenReturn("ablestack-commvault");
        when(cmd.getExternalId()).thenReturn("different-plan");
        when(backupOfferingDao.listAll()).thenReturn(List.of(new BackupOfferingVO(1L, "original-plan", "ablestack-commvault",
                "existing", "existing", true, null)));
        doNothing().when(backupManager).validateBackupForZone(1L);

        CloudRuntimeException error = Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.importBackupOffering(cmd));

        assertTrue(error.getMessage().contains("Only one"));
        verify(backupOfferingDao, never()).persist(any(BackupOfferingVO.class));
        verify(backupProvider, never()).importBackupPlan(any(), any(), any());
    }

    @Test
    public void testAblestackCommvaultImportAllowsOtherZonesAndProviders() {
        ImportBackupOfferingCmd cmd = mock(ImportBackupOfferingCmd.class);
        when(cmd.getZoneId()).thenReturn(1L);
        when(cmd.getProvider()).thenReturn("ablestack-commvault");
        when(cmd.getExternalId()).thenReturn("plan-1");
        when(cmd.getName()).thenReturn("Commvault");
        when(backupOfferingDao.listAll()).thenReturn(List.of(
                new BackupOfferingVO(2L, "plan-2", "ablestack-commvault", "other-zone", "", true, null),
                new BackupOfferingVO(1L, "nas", "ablestack-nas", "other-provider", "", true, null)));
        doNothing().when(backupManager).validateBackupForZone(1L);
        BackupProvider provider = nasProvider("ablestack-commvault");
        doReturn(List.of(provider)).when(backupManager).getBackupProvidersForZone(1L);
        when(provider.isValidProviderOffering(1L, "plan-1")).thenReturn(true);
        when(provider.checkBackupAgent(1L)).thenReturn(true);
        when(provider.importBackupPlan(1L, null, "plan-1")).thenReturn(true);
        when(backupOfferingDao.persist(any(BackupOfferingVO.class))).thenAnswer(call -> call.getArgument(0));

        BackupOffering imported = backupManager.importBackupOffering(cmd);

        assertEquals("plan-1", imported.getExternalId());
        assertEquals("ablestack-commvault", imported.getProvider());
    }

    @Test
    public void testAblestackCommvaultOfferingCloneIsUnavailable() {
        when(backupOfferingDao.findById(3L)).thenReturn(new BackupOfferingVO(1L, "plan-1", "ablestack-commvault",
                "Commvault", "", true, null));
        CloneBackupOfferingCmd cmd = mock(CloneBackupOfferingCmd.class);
        when(cmd.getSourceOfferingId()).thenReturn(3L);
        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.cloneBackupOffering(cmd));
        verify(backupOfferingDao, never()).persist(any(BackupOfferingVO.class));
    }

    @Test
    public void testAblestackCommvaultOfferingDefinitionCannotBeDeletedWhileBackupsRemain() {
        when(backupOfferingDao.findById(3L)).thenReturn(new BackupOfferingVO(1L, "plan-1", "ablestack-commvault",
                "Commvault", "", true, null));
        when(backupDao.listByOfferingId(anyLong())).thenReturn(List.of(mock(BackupVO.class)));
        CloudRuntimeException error = Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.deleteBackupOffering(3L));
        assertTrue(error.getMessage().contains("backups associated"));
        verify(backupOfferingDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackRetainedCatalogSyncUsesSavedProviderAfterVmRemoval() {
        DataCenterVO zone = mock(DataCenterVO.class);
        when(zone.getId()).thenReturn(1L);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(2L);
        when(vm.getBackupOfferingId()).thenReturn(null);
        when(vm.getRemoved()).thenReturn(new Date());
        when(backupDao.listVmIdsWithBackupsInZone(1L)).thenReturn(List.of(2L));
        when(vmInstanceDao.listByIdsIncludingRemoved(List.of(2L))).thenReturn(List.of(vm));
        BackupVO saved = mock(BackupVO.class);
        when(saved.getBackupOfferingId()).thenReturn(3L);
        when(backupDao.listByVmId(1L, 2L)).thenReturn(List.of(saved));
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(backupOfferingDao.findByIdIncludingRemoved(3L)).thenReturn(offering);
        BackupManagerImpl.BackupSyncTask task = backupManager.new BackupSyncTask(backupManager);
        for (String providerName : List.of("ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            BackupProvider provider = nasProvider(providerName);
            when(offering.getProvider()).thenReturn(providerName);
            task.syncAblestackRetainedBackups(provider, zone);
            verify(provider).syncBackups(vm);
        }
        verify(backupDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackRetainedCatalogSyncSkipsOtherProvidersAndAlreadyAssignedVms() {
        DataCenterVO zone = mock(DataCenterVO.class);
        when(zone.getId()).thenReturn(1L);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(2L);
        when(vm.getBackupOfferingId()).thenReturn(null);
        when(backupDao.listVmIdsWithBackupsInZone(1L)).thenReturn(List.of(2L));
        when(vmInstanceDao.listByIdsIncludingRemoved(List.of(2L))).thenReturn(List.of(vm));
        BackupVO saved = mock(BackupVO.class);
        when(saved.getBackupOfferingId()).thenReturn(3L);
        when(backupDao.listByVmId(1L, 2L)).thenReturn(List.of(saved));
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-netbackup");
        when(backupOfferingDao.findByIdIncludingRemoved(3L)).thenReturn(offering);
        BackupProvider provider = nasProvider("ablestack-commvault");
        BackupManagerImpl.BackupSyncTask task = backupManager.new BackupSyncTask(backupManager);
        task.syncAblestackRetainedBackups(provider, zone);

        when(vm.getBackupOfferingId()).thenReturn(3L);
        when(offering.getProvider()).thenReturn("ablestack-commvault");
        when(backupOfferingDao.findById(3L)).thenReturn(offering);
        task.syncAblestackRetainedBackups(provider, zone);

        verify(provider, never()).syncBackups(vm);
    }

    private BackupProvider commvaultOfferingDeletionProvider() {
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getId()).thenReturn(3L);
        when(offering.getZoneId()).thenReturn(1L);
        when(offering.getProvider()).thenReturn("ablestack-commvault");
        when(backupOfferingDao.findById(3L)).thenReturn(offering);
        doNothing().when(backupManager).validateBackupForZone(1L);
        BackupProvider provider = mock(BackupProvider.class,
                Mockito.withSettings().extraInterfaces(AblestackBackupOfferingLifecycle.class));
        doReturn(provider).when(backupManager).getBackupProvider("ablestack-commvault");
        return provider;
    }

    @Test
    public void testAblestackCommvaultOfferingDefinitionDeletionCleansBackupSetsBeforeRemovingTheOffering() {
        BackupProvider provider = commvaultOfferingDeletionProvider();
        when(((AblestackBackupOfferingLifecycle) provider).cleanupBackupOffering(any())).thenReturn(true);
        when(backupOfferingDao.remove(3L)).thenReturn(true);

        assertTrue(backupManager.deleteBackupOffering(3L));

        org.mockito.InOrder order = Mockito.inOrder(provider, backupOfferingDao);
        order.verify((AblestackBackupOfferingLifecycle) provider).cleanupBackupOffering(any());
        order.verify(backupOfferingDao).remove(3L);
        verify(backupDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackCommvaultOfferingDefinitionRemainsWhenBackupSetCleanupFails() {
        BackupProvider provider = commvaultOfferingDeletionProvider();
        when(((AblestackBackupOfferingLifecycle) provider).cleanupBackupOffering(any())).thenReturn(false);

        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.deleteBackupOffering(3L));

        verify(backupOfferingDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackCommvaultOfferingDefinitionDeletionIsBlockedByAssignedVms() {
        BackupProvider provider = commvaultOfferingDeletionProvider();
        when(vmInstanceDao.listByZoneAndBackupOffering(1L, 3L)).thenReturn(List.of(mock(VMInstanceVO.class)));

        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.deleteBackupOffering(3L));

        verify((AblestackBackupOfferingLifecycle) provider, never()).cleanupBackupOffering(any());
        verify(backupOfferingDao, never()).remove(anyLong());
    }

    @Test
    public void testAblestackCommvaultOfferingDefinitionDeletionRechecksProtectionUnderTheLock() {
        BackupProvider provider = commvaultOfferingDeletionProvider();
        when(backupDao.listByOfferingId(3L)).thenReturn(List.of(), List.of(mock(Backup.class)));

        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.deleteBackupOffering(3L));

        verify((AblestackBackupOfferingLifecycle) provider, never()).cleanupBackupOffering(any());
        verify(backupOfferingDao, never()).remove(anyLong());
    }

    @Test
    public void testRemoveVMFromBackupOffering() {
        Long vmId = 1L;
        Long accountId = 2L;
        Long zoneId = 3L;
        Long offeringId = 4L;
        Long backupScheduleId = 5L;
        String vmHostName = "vm1";
        String vmUuid = "uuid1";
        String resourceName = "Backup-" + vmHostName + "-" + vmUuid;

        boolean forced = true;

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getDataCenterId()).thenReturn(1L);
        when(vm.getBackupOfferingId()).thenReturn(offeringId);
        when(vm.getAccountId()).thenReturn(accountId);
        when(vm.getDataCenterId()).thenReturn(zoneId);
        when(vm.getHostName()).thenReturn(vmHostName);
        when(vm.getUuid()).thenReturn(vmUuid);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(vmInstanceDao.update(vmId, vm)).thenReturn(true);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(backupOfferingDao.findById(vm.getBackupOfferingId())).thenReturn(offering);
        when(offering.getProvider()).thenReturn("testbackupprovider");
        when(backupProvider.removeVMFromBackupOffering(vm)).thenReturn(true);
        when(backupProvider.willDeleteBackupsOnOfferingRemoval()).thenReturn(true);
        when(backupDao.listByVmId(null, vmId)).thenReturn(new ArrayList<>());

        BackupScheduleVO backupSchedule = new BackupScheduleVO();
        ReflectionTestUtils.setField(backupSchedule, "id", backupScheduleId);
        when(backupScheduleDao.listByVM(vmId)).thenReturn(List.of(backupSchedule));

        overrideBackupFrameworkConfigValue();

        try (MockedStatic<UsageEventUtils> usageEventUtilsMocked = Mockito.mockStatic(UsageEventUtils.class)) {
            boolean result = backupManager.removeVMFromBackupOffering(vmId, forced);

            assertTrue(result);
            verify(vmInstanceDao, times(1)).findByIdIncludingRemoved(vmId);
            verify(backupOfferingDao, times(1)).findById(vm.getBackupOfferingId());
            verify(backupManager, times(1)).getBackupProvider("testbackupprovider");
            verify(backupScheduleDao, times(1)).remove(backupScheduleId);
            usageEventUtilsMocked.verify(() -> UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_BACKUP_OFFERING_REMOVED_AND_BACKUPS_DELETED, accountId, zoneId, vmId, resourceName,
                    offeringId, null, null, Backup.class.getSimpleName(), vmUuid));
        }
    }

    @Test
    public void testDeleteBackupScheduleByVmId() {
        Long vmId = 1L;
        Long scheduleId = 2L;
        DeleteBackupScheduleCmd cmd = new DeleteBackupScheduleCmd();
        ReflectionTestUtils.setField(cmd, "vmId", vmId);

        overrideBackupFrameworkConfigValue();

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        BackupScheduleVO schedule = mock(BackupScheduleVO.class);
        when(schedule.getId()).thenReturn(scheduleId);
        when(backupScheduleDao.listByVM(vmId)).thenReturn(List.of(schedule));
        when(backupScheduleDao.remove(scheduleId)).thenReturn(true);

        boolean result = backupManager.deleteBackupSchedule(cmd);
        assertTrue(result);
    }

    @Test
    public void testRestoreBackupToVM() throws NoTransitionException {
        Long backupId = 1L;
        Long vmId = 2L;
        Long hostId = 3L;
        Long offeringId = 4L;
        Long poolId = 5L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(backupId);
        when(backup.getBackupOfferingId()).thenReturn(offeringId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(mock(Backup.VolumeInfo.class)));

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(hostId);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.getName()).thenReturn("testbackupprovider");
        when(backupProvider.supportsInstanceFromBackup()).thenReturn(true);

        overrideBackupFrameworkConfigValue();

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(backupOfferingDao.findByIdIncludingRemoved(offeringId)).thenReturn(offering);
        when(offering.getProvider()).thenReturn("testbackupprovider");
        doReturn(backupProvider).when(backupManager).getBackupProvider("testbackupprovider");
        when(virtualMachineManager.stateTransitTo(vm, VirtualMachine.Event.RestoringRequested, hostId)).thenReturn(true);
        when(virtualMachineManager.stateTransitTo(vm, VirtualMachine.Event.RestoringSuccess, hostId)).thenReturn(true);

        VolumeVO rootVolume = mock(VolumeVO.class);
        when(rootVolume.getPoolId()).thenReturn(poolId);
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(rootVolume));
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, null)).thenReturn(List.of(rootVolume));
        when(volumeApiService.stateTransitTo(any(VolumeVO.class), any(Volume.Event.class))).thenReturn(true);
        HostVO host = mock(HostVO.class);
        when(hostDao.findById(hostId)).thenReturn(host);
        StoragePoolVO pool = mock(StoragePoolVO.class);
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, Volume.Type.ROOT)).thenReturn(List.of(rootVolume));
        when(primaryDataStoreDao.findById(poolId)).thenReturn(pool);
        when(rootVolume.getPoolId()).thenReturn(poolId);
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, Volume.Type.ROOT)).thenReturn(List.of(rootVolume));
        when(primaryDataStoreDao.findById(poolId)).thenReturn(pool);
        when(backupProvider.restoreBackupToVM(vm, backup, null, null, false)).thenReturn(new Pair<>(true, null));

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            utils.when(() -> ActionEventUtils.onStartedActionEvent(anyLong(), anyLong(), anyString(), anyString(),
                    anyLong(), anyString(), eq(true), eq(0))).thenReturn(1L);
            boolean result = backupManager.restoreBackupToVM(backupId, vmId, false);

            assertTrue(result);
            verify(backupProvider, times(1)).restoreBackupToVM(vm, backup, null, null, false);
            verify(virtualMachineManager, times(1)).stateTransitTo(vm, VirtualMachine.Event.RestoringRequested, hostId);
            verify(virtualMachineManager, times(1)).stateTransitTo(vm, VirtualMachine.Event.RestoringSuccess, hostId);
        } catch (CloudRuntimeException e) {
            fail("Test failed due to exception" + e);
        }
    }

    @Test
    public void testRequestRestoreBackupToVMReturnsAcceptedForDetachedProvider() throws NoTransitionException {
        Long backupId = 1L;
        Long vmId = 2L;
        Long hostId = 3L;
        Long offeringId = 4L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(backupId);
        when(backup.getBackupOfferingId()).thenReturn(offeringId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(mock(Backup.VolumeInfo.class)));

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(hostId);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-veeam");
        when(backupProvider.supportsInstanceFromBackup()).thenReturn(true);
        when(backupProvider.supportsDetachedRestoreOrchestration()).thenReturn(true);

        VolumeVO rootVolume = mock(VolumeVO.class);
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(rootVolume));
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, Volume.Type.ROOT)).thenReturn(List.of(rootVolume));
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, null)).thenReturn(List.of(rootVolume));
        when(volumeApiService.stateTransitTo(any(VolumeVO.class), any(Volume.Event.class))).thenReturn(true);

        overrideBackupFrameworkConfigValue();
        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(backupOfferingDao.findByIdIncludingRemoved(offeringId)).thenReturn(offering);
        doReturn(backupProvider).when(backupManager).getBackupProvider("ablestack-veeam");
        when(virtualMachineManager.stateTransitTo(vm, VirtualMachine.Event.RestoringRequested, hostId)).thenReturn(true);
        when(backupProvider.startRestoreBackupToVM(vm, backup, null, null, false)).thenReturn(new Pair<>(true, null));

        final BackupManager.RestoreVmStartOptions startOptions = new BackupManager.RestoreVmStartOptions(10L, 20L, 30L, "FirstFitPlanner", null);
        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            BackupManager.RestoreRequestStatus result = backupManager.requestRestoreBackupToVM(backupId, vmId, false, true, startOptions);

            assertEquals(BackupManager.RestoreRequestStatus.ACCEPTED, result);
            verify(backupProvider).startRestoreBackupToVM(vm, backup, null, null, false);
            verify(backupProvider, never()).restoreBackupToVM(vm, backup, null, null, false);
            verify(virtualMachineManager, never()).stateTransitTo(vm, VirtualMachine.Event.RestoringSuccess, hostId);
            verify(backupDetailsDao).addDetail(backupId, AblestackBackupFrameworkUtils.RESTORE_START_VM_DETAIL, "true", false);
            verify(backupDetailsDao).addDetail(backupId, AblestackBackupFrameworkUtils.RESTORE_EVENT_ID_DETAIL, "0", false);
            verify(backupDetailsDao).addDetail(backupId, AblestackBackupFrameworkUtils.RESTORE_VM_START_OPTIONS_DETAIL,
                    new Gson().toJson(startOptions), false);
        }
    }

    @Test
    public void testVolumeStagingCreateInstanceLetsEachProviderSelectItsWorker() throws NoTransitionException {
        for (String provider : List.of("ablestack-netbackup", "ablestack-veeam", "ablestack-commvault")) {
            BackupVO backup = mock(BackupVO.class);
            when(backup.getId()).thenReturn(1L);
            when(backup.getBackupOfferingId()).thenReturn(4L);
            when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
            when(backup.getDetail(ThirdPartyBackupManifest.MODE_KEY)).thenReturn(ThirdPartyBackupManifest.VOLUME_MODE);
            when(backup.getBackedUpVolumes()).thenReturn(List.of(mock(Backup.VolumeInfo.class)));
            VMInstanceVO vm = mock(VMInstanceVO.class);
            when(vm.getId()).thenReturn(2L);
            when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
            BackupOfferingVO offering = mock(BackupOfferingVO.class);
            when(offering.getProvider()).thenReturn(provider);
            BackupProvider selectedProvider = mock(BackupProvider.class);
            when(selectedProvider.supportsInstanceFromBackup()).thenReturn(true);
            when(selectedProvider.supportsDetachedRestoreOrchestration()).thenReturn(true);
            when(backupDao.findById(1L)).thenReturn(backup);
            when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
            when(backupOfferingDao.findByIdIncludingRemoved(4L)).thenReturn(offering);
            doReturn(selectedProvider).when(backupManager).getBackupProvider(provider);
            VolumeVO root = mock(VolumeVO.class);
            when(volumeDao.findByInstance(2L)).thenReturn(List.of(root));
            when(volumeDao.findIncludingRemovedByInstanceAndType(2L, null)).thenReturn(List.of(root));
            when(volumeApiService.stateTransitTo(any(VolumeVO.class), any(Volume.Event.class))).thenReturn(true);
            when(virtualMachineManager.stateTransitTo(eq(vm), eq(VirtualMachine.Event.RestoringRequested), any())).thenReturn(true);
            when(selectedProvider.startRestoreBackupToVM(vm, backup, null, null, false)).thenReturn(new Pair<>(true, null));
            overrideBackupFrameworkConfigValue();
            try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
                assertEquals(BackupManager.RestoreRequestStatus.ACCEPTED,
                        backupManager.requestRestoreBackupToVM(1L, 2L, false, false));
                verify(selectedProvider).startRestoreBackupToVM(vm, backup, null, null, false);
            }
        }
        // No legacy first-Host lookup may preempt the providers' admission-aware selection.
        verify(hostDao, never()).findByClusterId(anyLong());
        verify(hostDao, never()).findByDataCenterId(anyLong());
    }

    @Test
    public void testFinalizeDetachedCreateInstanceStartsVmWhenRequested() throws Exception {
        BackupVO backup = mock(BackupVO.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        BackupOffering offering = mock(BackupOffering.class);

        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_START_VM_DETAIL)).thenReturn("true");
        when(vm.getId()).thenReturn(2L);
        when(vm.getUuid()).thenReturn("vm-uuid");
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        when(volumeDao.findIncludingRemovedByInstanceAndType(2L, null)).thenReturn(Collections.emptyList());
        VMInstanceVO startedVm = mock(VMInstanceVO.class);
        when(startedVm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vmInstanceDao.findById(2L)).thenReturn(startedVm);

        BackupManagerImpl.BackupSyncTask backupSyncTask = backupManager.new BackupSyncTask(backupManager);
        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            backupSyncTask.finalizeDetachedRestoreOperation(backupProvider, offering, backup, vm,
                    AblestackBackupFrameworkUtils.RESTORE_OPERATION_CREATE_INSTANCE);
        }

        verify(virtualMachineManager).start("vm-uuid", Collections.emptyMap());
    }

    @Test
    public void testFinalizeDetachedCreateInstanceUsesPersistedStartupOptions() throws Exception {
        BackupVO backup = mock(BackupVO.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        BackupOffering offering = mock(BackupOffering.class);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_START_VM_DETAIL)).thenReturn("true");
        BackupManager.RestoreVmStartOptions options = new BackupManager.RestoreVmStartOptions(10L, 20L, 30L, "FirstFitPlanner", false);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_VM_START_OPTIONS_DETAIL)).thenReturn(new Gson().toJson(options));
        when(vm.getId()).thenReturn(2L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        when(volumeDao.findIncludingRemovedByInstanceAndType(2L, null)).thenReturn(Collections.emptyList());
        VMInstanceVO startedVm = mock(VMInstanceVO.class);
        when(startedVm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vmInstanceDao.findById(2L)).thenReturn(startedVm);
        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            backupManager.new BackupSyncTask(backupManager).finalizeDetachedRestoreOperation(backupProvider, offering, backup, vm,
                    AblestackBackupFrameworkUtils.RESTORE_OPERATION_CREATE_INSTANCE);
        }
        verify(userVmManager).startVirtualMachine(2L, 10L, 20L, 30L,
                Collections.singletonMap(com.cloud.vm.VirtualMachineProfile.Param.BootIntoSetup, false), "FirstFitPlanner", true);
        verify(virtualMachineManager, never()).start(anyString(), Mockito.anyMap());
    }

    @Test
    public void testFailedDetachedVolumeRestoreStopsTrackingAfterSingleCleanupAttempt() throws Exception {
        final long backupId = 1L;
        final long vmId = 2L;
        final long hostId = 3L;
        final long offeringId = 4L;
        final String restoreJobId = "restore-job-id";
        final String restoredVolumeUuid = "restored-volume-uuid";
        final String failureReason = "Failed to attach volume to VM";

        final BackupVO backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(backupId);
        when(backup.getUuid()).thenReturn("backup-uuid");
        when(backup.getZoneId()).thenReturn(1L);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getBackupOfferingId()).thenReturn(offeringId);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL)).thenReturn(restoreJobId);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_OPERATION_TYPE_DETAIL))
                .thenReturn(AblestackBackupFrameworkUtils.RESTORE_OPERATION_VOLUME_ATTACH);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_TARGET_VM_ID_DETAIL)).thenReturn(String.valueOf(vmId));
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_HOST_ID_DETAIL)).thenReturn(String.valueOf(hostId));
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_TARGET_VOLUME_UUID_DETAIL)).thenReturn(restoredVolumeUuid);

        final BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-nas");
        when(backupProvider.getName()).thenReturn("ablestack-nas");

        final DataCenter dataCenter = mock(DataCenter.class);
        when(dataCenter.getId()).thenReturn(1L);
        final VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getAccountId()).thenReturn(5L);
        when(vm.getInstanceName()).thenReturn("i-2-202-VM");
        final HostVO host = mock(HostVO.class);
        when(host.getId()).thenReturn(hostId);
        when(host.getName()).thenReturn("ablecube4");

        final BackupAnswer restoreAnswer = mock(BackupAnswer.class);
        when(restoreAnswer.getState()).thenReturn("FAILED");
        when(restoreAnswer.getStep()).thenReturn("FAILED");
        when(restoreAnswer.getDetails()).thenReturn(failureReason);

        final VolumeVO restoredVolume = mock(VolumeVO.class);
        when(restoredVolume.getId()).thenReturn(6L);
        when(restoredVolume.getAccountId()).thenReturn(5L);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(backupOfferingDao.findById(offeringId)).thenReturn(offering);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(hostDao.findById(hostId)).thenReturn(host);
        when(volumeDao.findByUuid(restoredVolumeUuid)).thenReturn(restoredVolume);
        when(agentManager.send(eq(hostId), any(AblestackRestoreJobStatusCommand.class))).thenReturn(restoreAnswer);

        final BackupManagerImpl.BackupSyncTask backupSyncTask = backupManager.new BackupSyncTask(backupManager);
        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            backupSyncTask.reconcileInterruptedRestoreJob(backupProvider, dataCenter, backupId);
        }

        verify(volumeApiService, times(1)).deleteVolume(eq(restoredVolume.getId()), any());
        verify(backupDetailsDao).addDetail(backupId,
                AblestackBackupFrameworkUtils.RESTORE_JOB_FAILURE_REASON_DETAIL, failureReason, false);
        verify(backupDetailsDao).removeDetail(backupId, AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL);
    }

    @Test
    public void testDetachedVolumeRestoreRequestReportsAcceptance() throws Exception {
        for (String provider : List.of("ablestack-netbackup", "ablestack-veeam", "ablestack-commvault")) {
            BackupVO backup = volumeRestoreEventBackup(provider);
            CallContext.current().setStartEventId(11L);
            try (MockedStatic<ActionEventUtils> events = Mockito.mockStatic(ActionEventUtils.class)) {
                assertTrue(backupManager.restoreBackupVolumeAndAttachToVM("source-volume", 1L, 2L, false, null));
                assertTrue(CallContext.current().getEventDescription().contains("submitting a background volume restore and attach request"));
                assertTrue(CallContext.current().getEventDescription().contains("accepted; restoration is still in progress"));
                assertEquals("11", backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_EVENT_ID_DETAIL));
                events.verifyNoInteractions();
            }
        }
        verify(hypervisorGuruManager, never()).getGuru(any());
        verify(vmInstanceDetailsDao, never()).addDetail(anyLong(), eq(com.cloud.vm.PciTopologyProfile.PROFILE_KEY), anyString(), ArgumentMatchers.anyBoolean());
        verify(vmInstanceDetailsDao, never()).addDetail(anyLong(), eq(com.cloud.vm.PciTopologyProfile.VERSION_KEY), anyString(), ArgumentMatchers.anyBoolean());
    }

    @Test
    public void testDetachedVolumeRestoreCompletionEventAfterAttachment() throws Exception {
        for (String provider : List.of("ablestack-netbackup", "ablestack-veeam", "ablestack-commvault", "ablestack-nas")) {
            BackupVO backup = volumeRestoreEventBackup(provider);
            VMInstanceVO vm = vmInstanceDao.findById(2L);
            com.cloud.hypervisor.HypervisorGuru guru = mock(com.cloud.hypervisor.HypervisorGuru.class);
            when(hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.KVM)).thenReturn(guru);
            VolumeVO restored = mock(VolumeVO.class);
            when(volumeDao.findByUuid("restored-volume")).thenReturn(restored);
            when(guru.attachRestoredVolumeToVirtualMachine(eq(1L), eq("restored-volume"), any(), eq(vm), eq(8L), eq(backup), eq(backupProvider)))
                    .thenAnswer(call -> {
                        when(restored.getInstanceId()).thenReturn(2L);
                        return true;
                    });
            try (MockedStatic<ActionEventUtils> events = Mockito.mockStatic(ActionEventUtils.class)) {
                events.when(() -> ActionEventUtils.onCompletedActionEvent(eq(User.UID_SYSTEM), eq(5L), eq("INFO"),
                        eq(EventTypes.EVENT_VM_BACKUP_RESTORE_VOLUME_TO_VM), anyString(), eq(2L), eq("VirtualMachine"), eq(11L)))
                        .thenAnswer(call -> {
                            assertEquals(Long.valueOf(2L), restored.getInstanceId());
                            verify(backupVolumeAllocationService, atLeastOnce()).completeRestore(backup);
                            return 12L;
                        });
                BackupManagerImpl.BackupSyncTask task = backupManager.new BackupSyncTask(backupManager);
                task.finalizeDetachedRestoreOperation(backupProvider, backupOfferingDao.findById(4L), backup, vm,
                        AblestackBackupFrameworkUtils.RESTORE_OPERATION_VOLUME_ATTACH);
                // Reconciliation after a restart or while cleanup is pending must not repeat the event.
                task.finalizeDetachedRestoreOperation(backupProvider, backupOfferingDao.findById(4L), backup, vm,
                        AblestackBackupFrameworkUtils.RESTORE_OPERATION_VOLUME_ATTACH);
                events.verify(() -> ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, 5L, "INFO",
                        EventTypes.EVENT_VM_BACKUP_RESTORE_VOLUME_TO_VM,
                        "Successfully restored Volume restored-volume from Backup backup-1 and attached it to Instance i-2-330-VM (source Volume source-volume)",
                        2L, "VirtualMachine", 11L), times(1));
                events.verifyNoMoreInteractions();
            }
            verify(guru, times(1)).attachRestoredVolumeToVirtualMachine(eq(1L), eq("restored-volume"), any(), eq(vm), eq(8L), eq(backup), eq(backupProvider));
        }
    }

    @Test
    public void testDetachedVolumeRestoreFinalizationFailureEventIsNotRepeated() throws Exception {
        BackupVO backup = volumeRestoreEventBackup("ablestack-veeam");
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL, "restore-job");
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESTORE_HOST_ID_DETAIL, "7");
        backup.getDetails().put(ThirdPartyBackupRestore.PLAN_KEY, "{\"jobId\":\"restore-job\"}");
        com.cloud.hypervisor.HypervisorGuru guru = mock(com.cloud.hypervisor.HypervisorGuru.class);
        when(hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.KVM)).thenReturn(guru);
        HostVO host = mock(HostVO.class);
        when(host.getId()).thenReturn(7L);
        when(hostDao.findById(7L)).thenReturn(host);
        when(thirdPartyBackupVolumeService.getWorkerHost(backup, "RESTORE")).thenReturn(host);
        BackupAnswer answer = mock(BackupAnswer.class);
        when(answer.getState()).thenReturn("COMPLETED");
        when(agentManager.send(eq(7L), any(AblestackRestoreJobStatusCommand.class))).thenReturn(answer);
        try (MockedStatic<ActionEventUtils> events = Mockito.mockStatic(ActionEventUtils.class)) {
            BackupManagerImpl.BackupSyncTask task = backupManager.new BackupSyncTask(backupManager);
            task.reconcileInterruptedRestoreJob(backupProvider, restoreZone(), 1L);
            task.reconcileInterruptedRestoreJob(backupProvider, restoreZone(), 1L);
            events.verify(() -> ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, 5L, "ERROR",
                    EventTypes.EVENT_VM_BACKUP_RESTORE_VOLUME_TO_VM,
                    "Backup volume restore and attach failed for Instance i-2-330-VM (Backup backup-1, source Volume source-volume): Failed to attach restored volume [restored-volume] to Instance [i-2-330-VM]",
                    2L, "VirtualMachine", 11L), times(1));
            events.verifyNoMoreInteractions();
        }
    }

    @Test
    public void testRunningDetachedVolumeRestoreDoesNotPublishCompletion() throws Exception {
        BackupVO backup = volumeRestoreEventBackup("ablestack-veeam");
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL, "restore-job");
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESTORE_HOST_ID_DETAIL, "7");
        backup.getDetails().put(ThirdPartyBackupRestore.PLAN_KEY, "{\"jobId\":\"restore-job\"}");
        HostVO host = mock(HostVO.class);
        when(host.getId()).thenReturn(7L);
        when(hostDao.findById(7L)).thenReturn(host);
        when(thirdPartyBackupVolumeService.getWorkerHost(backup, "RESTORE")).thenReturn(host);
        BackupAnswer answer = mock(BackupAnswer.class);
        when(answer.getState()).thenReturn("RUNNING");
        when(agentManager.send(eq(7L), any(AblestackRestoreJobStatusCommand.class))).thenReturn(answer);
        try (MockedStatic<ActionEventUtils> events = Mockito.mockStatic(ActionEventUtils.class)) {
            backupManager.new BackupSyncTask(backupManager).reconcileInterruptedRestoreJob(backupProvider, restoreZone(), 1L);
            events.verifyNoInteractions();
        }
        verify(hypervisorGuruManager, never()).getGuru(any());
    }

    @Test
    public void testNativeVolumeRestoreRequestKeepsEventDescription() throws Exception {
        volumeRestoreEventBackup("veeam");
        CallContext.current().setEventDescription("restoring Volume from Backup to Instance");
        assertTrue(backupManager.restoreBackupVolumeAndAttachToVM("source-volume", 1L, 2L, false, null));
        assertEquals("restoring Volume from Backup to Instance", CallContext.current().getEventDescription());
        verify(backupDetailsDao, never()).addDetail(eq(1L), eq(AblestackBackupFrameworkUtils.RESTORE_EVENT_ID_DETAIL), anyString(), eq(false));
    }

    private BackupVO volumeRestoreEventBackup(String provider) {
        BackupVO backup = mock(BackupVO.class);
        Map<String, String> details = new HashMap<>();
        details.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        details.put(AblestackBackupFrameworkUtils.RESTORE_OPERATION_TYPE_DETAIL, AblestackBackupFrameworkUtils.RESTORE_OPERATION_VOLUME_ATTACH);
        details.put(AblestackBackupFrameworkUtils.RESTORE_SOURCE_VOLUME_UUID_DETAIL, "source-volume");
        details.put(AblestackBackupFrameworkUtils.RESTORE_TARGET_VOLUME_UUID_DETAIL, "restored-volume");
        details.put(AblestackBackupFrameworkUtils.RESTORE_TARGET_VM_ID_DETAIL, "2");
        details.put(AblestackBackupFrameworkUtils.RESTORE_TARGET_DATASTORE_UUID_DETAIL, "pool-8");
        details.put(AblestackBackupFrameworkUtils.RESTORE_EVENT_ID_DETAIL, "11");
        when(backup.getId()).thenReturn(1L);
        when(backup.getUuid()).thenReturn("backup-1");
        when(backup.getVmId()).thenReturn(2L);
        when(backup.getZoneId()).thenReturn(1L);
        when(backup.getBackupOfferingId()).thenReturn(4L);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getDetails()).thenReturn(details);
        when(backup.getDetail(anyString())).thenAnswer(call -> details.get(call.getArgument(0)));
        when(backupDetailsDao.findDetail(eq(1L), anyString())).thenAnswer(call -> {
            String key = call.getArgument(1);
            return details.containsKey(key) ? new BackupDetailVO(1L, key, details.get(key), false) : null;
        });
        Mockito.doAnswer(call -> { details.put(call.getArgument(1), call.getArgument(2)); return null; })
                .when(backupDetailsDao).addDetail(eq(1L), anyString(), anyString(), eq(false));
        Mockito.doAnswer(call -> { details.remove(call.getArgument(1)); return null; })
                .when(backupDetailsDao).removeDetail(eq(1L), anyString());
        Backup.VolumeInfo selection = mock(Backup.VolumeInfo.class);
        when(selection.getUuid()).thenReturn("source-volume");
        when(backup.getBackedUpVolumes()).thenReturn(List.of(selection));
        when(backupDao.findById(1L)).thenReturn(backup);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(2L);
        when(vm.getUuid()).thenReturn("vm-2");
        when(vm.getInstanceName()).thenReturn("i-2-330-VM");
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getPowerState()).thenReturn(VirtualMachine.PowerState.PowerOff);
        when(vm.getDataCenterId()).thenReturn(1L);
        when(vm.getAccountId()).thenReturn(5L);
        when(vm.getBackupOfferingId()).thenReturn(null);
        when(vm.getHostId()).thenReturn(7L);
        when(vm.getHypervisorType()).thenReturn(Hypervisor.HypervisorType.KVM);
        when(vmInstanceDao.findById(2L)).thenReturn(vm);
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn(provider);
        when(backupOfferingDao.findById(4L)).thenReturn(offering);
        when(backupOfferingDao.findByIdIncludingRemoved(4L)).thenReturn(offering);
        when(backupProvider.getName()).thenReturn(provider);
        when(backupProvider.supportsDetachedRestoreOrchestration()).thenReturn(true);
        doReturn(backupProvider).when(backupManager).getBackupProvider(provider);
        VolumeVO root = mock(VolumeVO.class);
        when(root.getPoolId()).thenReturn(8L);
        when(volumeDao.findIncludingRemovedByInstanceAndType(2L, Volume.Type.ROOT)).thenReturn(List.of(root));
        StoragePoolVO pool = mock(StoragePoolVO.class);
        when(pool.getId()).thenReturn(8L);
        when(pool.getUuid()).thenReturn("pool-8");
        when(primaryDataStoreDao.findById(8L)).thenReturn(pool);
        when(primaryDataStoreDao.findByUuid("pool-8")).thenReturn(pool);
        HostVO host = mock(HostVO.class);
        when(host.getId()).thenReturn(7L);
        when(hostDao.findById(7L)).thenReturn(host);
        doNothing().when(backupManager).validateBackupForZone(1L);
        doReturn(new Pair<>(true, "restored-volume")).when(backupManager).restoreBackedUpVolume(
                any(), eq(backup), eq(backupProvider), any(), any(), eq(vm), eq(false), eq(true));
        return backup;
    }

    @Test
    public void testFailedDetachedCreateInstanceUsesTrackedResourceCleanup() {
        BackupVO backup = mock(BackupVO.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(backup.getId()).thenReturn(1L);
        when(vm.getId()).thenReturn(2L);
        backupManager.new BackupSyncTask(backupManager).cleanupFailedDetachedCreateInstance(backup, vm,
                AblestackBackupFrameworkUtils.RESTORE_OPERATION_CREATE_INSTANCE);
        verify(ablestackRestoreInstanceCleanup).cleanup(1L, 2L);
    }

    @Test
    public void testRemovedRestoreTargetStopsTrackingWithoutFinalizationOrProviderResume() throws Exception {
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(2L);
        when(vm.getRemoved()).thenReturn(new Date());
        deletedRestoreTargetBackup(vm);

        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            backupManager.new BackupSyncTask(backupManager).reconcileInterruptedRestoreJob(backupProvider, restoreZone(), 1L);
        }

        verify(ablestackRestoreInstanceCleanup).cleanup(1L, 2L);
        verify(backupProvider, never()).reconcileRestoreJob(any());
        verify(agentManager, never()).send(anyLong(), any(AblestackRestoreJobStatusCommand.class));
        verify(backupDetailsDao).removeDetail(1L, AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL);
        verify(backupDetailsDao).addDetail(1L, AblestackBackupFrameworkUtils.RESTORE_JOB_FAILURE_REASON_DETAIL,
                "Restore target instance was deleted: 2", false);
    }

    @Test
    public void testMissingRestoreTargetStopsTrackingWithoutProviderResume() throws Exception {
        deletedRestoreTargetBackup(null);
        try (MockedStatic<ActionEventUtils> ignored = Mockito.mockStatic(ActionEventUtils.class)) {
            backupManager.new BackupSyncTask(backupManager).reconcileInterruptedRestoreJob(backupProvider, restoreZone(), 1L);
        }
        verify(backupProvider, never()).reconcileRestoreJob(any());
        verify(backupDetailsDao).removeDetail(1L, AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL);
    }

    @Test
    public void testDestroyedRestoreTargetCannotBeFinalizedOrStarted() throws Exception {
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getState()).thenReturn(VirtualMachine.State.Destroyed);
        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.new BackupSyncTask(backupManager)
                .finalizeDetachedRestoreOperation(backupProvider, mock(BackupOffering.class), mock(BackupVO.class), vm,
                        AblestackBackupFrameworkUtils.RESTORE_OPERATION_CREATE_INSTANCE));
        verify(backupProvider, never()).runPostRestoreMaintenance(any(), any(), Mockito.anyBoolean());
        verify(virtualMachineManager, never()).start(anyString(), Mockito.anyMap());
    }

    @Test
    public void testRestoreTargetRemovedAfterHostCompletionCannotBeFinalized() throws Exception {
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(2L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        VMInstanceVO removed = mock(VMInstanceVO.class);
        when(removed.getRemoved()).thenReturn(new Date());
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(removed);
        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.new BackupSyncTask(backupManager)
                .finalizeDetachedRestoreOperation(backupProvider, mock(BackupOffering.class), mock(BackupVO.class), vm,
                        AblestackBackupFrameworkUtils.RESTORE_OPERATION_CREATE_INSTANCE));
        verify(backupProvider, never()).runPostRestoreMaintenance(any(), any(), Mockito.anyBoolean());
        verify(virtualMachineManager, never()).start(anyString(), Mockito.anyMap());
    }

    private BackupVO deletedRestoreTargetBackup(VMInstanceVO vm) {
        BackupVO backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(1L);
        when(backup.getZoneId()).thenReturn(1L);
        when(backup.getBackupOfferingId()).thenReturn(4L);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL)).thenReturn("deleted-target-restore");
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_OPERATION_TYPE_DETAIL))
                .thenReturn(AblestackBackupFrameworkUtils.RESTORE_OPERATION_CREATE_INSTANCE);
        when(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_TARGET_VM_ID_DETAIL)).thenReturn("2");
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-nas");
        when(backupProvider.getName()).thenReturn("ablestack-nas");
        when(backupDao.findById(1L)).thenReturn(backup);
        when(backupOfferingDao.findById(4L)).thenReturn(offering);
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        return backup;
    }

    private DataCenter restoreZone() {
        DataCenter zone = mock(DataCenter.class);
        when(zone.getId()).thenReturn(1L);
        return zone;
    }

    @Test
    public void testCreateInstanceIsBlockedBeforeAllocationWhileCleanupIsPending() {
        BackupVO backup = mock(BackupVO.class);
        when(backup.getBackupOfferingId()).thenReturn(3L);
        when(backupDao.findById(1L)).thenReturn(backup);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-nas");
        when(backupOfferingDao.findByIdIncludingRemoved(3L)).thenReturn(offering);
        when(ablestackRestoreInstanceCleanup.isPending(1L)).thenReturn(true);
        Assert.assertThrows(CloudRuntimeException.class, () -> backupManager.canCreateInstanceFromBackup(1L));
    }

    @Test
    public void testRestoreBackupToVMException() throws NoTransitionException {
        Long backupId = 1L;
        Long vmId = 2L;
        Long hostId = 3L;
        Long offeringId = 4L;
        Long poolId = 5L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getBackupOfferingId()).thenReturn(offeringId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(mock(Backup.VolumeInfo.class)));

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(hostId);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.supportsInstanceFromBackup()).thenReturn(true);

        overrideBackupFrameworkConfigValue();

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(backupOfferingDao.findByIdIncludingRemoved(offeringId)).thenReturn(offering);
        when(offering.getProvider()).thenReturn("testbackupprovider");
        when(backupManager.getBackupProvider("testbackupprovider")).thenReturn(backupProvider);
        when(virtualMachineManager.stateTransitTo(vm, VirtualMachine.Event.RestoringRequested, hostId)).thenReturn(true);
        when(virtualMachineManager.stateTransitTo(vm, VirtualMachine.Event.RestoringFailed, hostId)).thenReturn(true);

        VolumeVO rootVolume = mock(VolumeVO.class);
        when(rootVolume.getPoolId()).thenReturn(poolId);
        when(volumeDao.findByInstance(vmId)).thenReturn(List.of(rootVolume));
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, null)).thenReturn(List.of(rootVolume));
        when(volumeApiService.stateTransitTo(any(VolumeVO.class), any(Volume.Event.class))).thenReturn(true);
        HostVO host = mock(HostVO.class);
        when(hostDao.findById(hostId)).thenReturn(host);
        StoragePoolVO pool = mock(StoragePoolVO.class);
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, Volume.Type.ROOT)).thenReturn(List.of(rootVolume));
        when(primaryDataStoreDao.findById(poolId)).thenReturn(pool);
        when(rootVolume.getPoolId()).thenReturn(poolId);
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, Volume.Type.ROOT)).thenReturn(List.of(rootVolume));
        when(primaryDataStoreDao.findById(poolId)).thenReturn(pool);
        when(backupProvider.restoreBackupToVM(vm, backup, null, null, false)).thenReturn(new Pair<>(false, null));

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                    () -> backupManager.restoreBackupToVM(backupId, vmId, false));

            verify(backupProvider, times(1)).restoreBackupToVM(vm, backup, null, null, false);
            verify(virtualMachineManager, times(1)).stateTransitTo(vm, VirtualMachine.Event.RestoringRequested, hostId);
            verify(virtualMachineManager, times(1)).stateTransitTo(vm, VirtualMachine.Event.RestoringFailed, hostId);
        }
    }

    @Test
    public void testGetBackupStorageUsedStats() {
        Long zoneId = 1L;
        String providerName = "testbackupprovider";
        overrideBackupFrameworkConfigValue();
        when(backupManager.getBackupProvider(providerName)).thenReturn(backupProvider);
        when(backupProvider.getBackupStorageStats(zoneId)).thenReturn(new Pair<>(100L, 200L));

        CapacityVO capacity = backupManager.getBackupStorageUsedStats(zoneId);

        Assert.assertNotNull(capacity);
        Assert.assertEquals(Optional.ofNullable(Long.valueOf(100)), Optional.ofNullable(capacity.getUsedCapacity()));
        Assert.assertEquals(Optional.ofNullable(Long.valueOf(200)), Optional.ofNullable(capacity.getTotalCapacity()));
        Assert.assertEquals(CapacityVO.CAPACITY_TYPE_BACKUP_STORAGE, capacity.getCapacityType());
    }

    @Test
    public void testCheckAndRemoveBackupOfferingBeforeExpunge() {
        Long vmId = 1L;
        Long zoneId = 2L;
        Long offeringId = 3L;
        String vmUuid = "uuid1";
        String instanceName = "i-2-1-VM";
        String backupExternalId = "backup-external-id";

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getUuid()).thenReturn(vmUuid);
        when(vm.getBackupOfferingId()).thenReturn(offeringId);
        when(vm.getInstanceName()).thenReturn(instanceName);
        when(vm.getBackupExternalId()).thenReturn(backupExternalId);
        when(vm.getDataCenterId()).thenReturn(zoneId);
        Backup backup = mock(Backup.class);
        when(backupDao.listByVmIdAndOffering(zoneId, vmId, offeringId)).thenReturn(List.of(backup));

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.checkAndRemoveBackupOfferingBeforeExpunge(vm));
        Assert.assertEquals("This Instance [uuid: uuid1, name: i-2-1-VM] has a "
                        + "Backup Offering [id: 3, external id: backup-external-id] with 1 backups. Please, remove the backup offering "
                        + "before proceeding to VM exclusion!", exception.getMessage());
    }

    @Test
    public void testGetIpToNetworkMapFromBackup() {
        Long networkId1 = 1L;
        Long networkId2 = 2L;
        String networkUuid1 = "network-uuid-1";
        String networkUuid2 = "network-uuid-2";
        String ip1 = "10.1.1.1";
        String ip2 = "10.1.1.2";
        String ipv61 = "2001:db8::1";
        String ipv62 = "2001:db8::2";
        String mac1 = "00:11:22:33:44:55";
        String mac2 = "00:11:22:33:44:56";

        // Test case 1: Missing network information
        Backup backup1 = mock(Backup.class);
        List<Long> networkIds1 = new ArrayList<>();
        try {
            backupManager.getIpToNetworkMapFromBackup(backup1, true, networkIds1);
            fail("Expected CloudRuntimeException for missing network information");
        } catch (CloudRuntimeException e) {
            assertEquals("Backup doesn't contain network information. Please specify at least one valid network while creating instance", e.getMessage());
        }

        // Test case 2: IP preservation enabled with IP information
        Backup backup2 = mock(Backup.class);
        String nicsJson = String.format("[{\"networkid\":\"%s\",\"ipaddress\":\"%s\",\"ip6address\":\"%s\",\"macaddress\":\"%s\"}," +
                        "{\"networkid\":\"%s\",\"ipaddress\":\"%s\",\"ip6address\":\"%s\",\"macaddress\":\"%s\"}]",
                        networkUuid1, ip1, ipv61, mac1, networkUuid2, ip2, ipv62, mac2);
        when(backup2.getDetail(ApiConstants.NICS)).thenReturn(nicsJson);

        NetworkVO network1 = mock(NetworkVO.class);
        NetworkVO network2 = mock(NetworkVO.class);
        when(networkDao.findByUuid(networkUuid1)).thenReturn(network1);
        when(networkDao.findByUuid(networkUuid2)).thenReturn(network2);
        when(network1.getId()).thenReturn(networkId1);
        when(network2.getId()).thenReturn(networkId2);

        Network.IpAddresses ipAddresses1 = mock(Network.IpAddresses.class);
        Network.IpAddresses ipAddresses2 = mock(Network.IpAddresses.class);
        when(networkService.getIpAddressesFromIps(ip1, ipv61, mac1)).thenReturn(ipAddresses1);
        when(networkService.getIpAddressesFromIps(ip2, ipv62, mac2)).thenReturn(ipAddresses2);

        List<Long> networkIds2 = new ArrayList<>();
        Map<Long, Network.IpAddresses> result2 = backupManager.getIpToNetworkMapFromBackup(backup2, true, networkIds2);

        assertEquals(2, result2.size());
        assertEquals(ipAddresses1, result2.get(networkId1));
        assertEquals(ipAddresses2, result2.get(networkId2));
        assertEquals(2, networkIds2.size());
        assertTrue(networkIds2.contains(networkId1));
        assertTrue(networkIds2.contains(networkId2));

        // Test case 3: IP preservation enabled but missing IP information
        Backup backup3 = mock(Backup.class);
        nicsJson = String.format("[{\"networkid\":\"%s\"}]", networkUuid1);
        when(backup3.getDetail(ApiConstants.NICS)).thenReturn(nicsJson);

        List<Long> networkIds3 = new ArrayList<>();
        Map<Long, Network.IpAddresses> result3 = backupManager.getIpToNetworkMapFromBackup(backup3, true, networkIds3);

        assertEquals(1, result3.size());
        assertNull(result3.get(networkId1));
        assertEquals(1, networkIds3.size());
        assertTrue(networkIds3.contains(networkId1));

        // Test case 4: IP preservation disabled
        Backup backup4 = mock(Backup.class);
        nicsJson = String.format("[{\"networkid\":\"%s\"}]", networkUuid1);
        when(backup4.getDetail(ApiConstants.NICS)).thenReturn(nicsJson);

        List<Long> networkIds4 = new ArrayList<>();
        Map<Long, Network.IpAddresses> result4 = backupManager.getIpToNetworkMapFromBackup(backup4, false, networkIds4);

        assertEquals(1, result4.size());
        assertNull(result4.get(networkId1));
        assertEquals(1, networkIds4.size());
        assertTrue(networkIds4.contains(networkId1));
    }

    @Test
    public void testDeleteBackupVmNotFound() throws ResourceAllocationException {
        Long backupId = 1L;
        Long vmId = 2L;
        Long zoneId = 3L;
        Long accountId = 4L;
        Long backupOfferingId = 5L;
        String vmHostName = "vm1";
        String vmUuid = "uuid1";
        String resourceName = "Backup-" + vmHostName + "-" + vmUuid;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(backupId);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getZoneId()).thenReturn(zoneId);
        when(backup.getAccountId()).thenReturn(accountId);
        when(accountManager.getAccount(accountId)).thenReturn(accountVOMock);
        when(backup.getBackupOfferingId()).thenReturn(backupOfferingId);
        when(backup.getSize()).thenReturn(100L);
        when(backup.getUuid()).thenReturn("backup-uuid");

        overrideBackupFrameworkConfigValue();

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getAccountId()).thenReturn(accountId);
        when(vm.getBackupOfferingId()).thenReturn(10L);
        when(vm.getDataCenterId()).thenReturn(zoneId);
        when(vm.getHostName()).thenReturn(vmHostName);
        when(vm.getUuid()).thenReturn(vmUuid);
        when(backupDao.findByIdIncludingRemoved(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(backupDao.listByVmIdAndOffering(zoneId, vmId, backupOfferingId)).thenReturn(new ArrayList<>());

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(backupOfferingDao.findByIdIncludingRemoved(backupOfferingId)).thenReturn(offering);
        when(offering.getProvider()).thenReturn("testbackupprovider");

        when(backupProvider.deleteBackup(backup, false)).thenReturn(true);

        when(backupDao.remove(backupId)).thenReturn(true);

        try (MockedStatic<UsageEventUtils> usageEventUtilsMocked = Mockito.mockStatic(UsageEventUtils.class)) {
            boolean result = backupManager.deleteBackup(backupId, false);

            assertTrue(result);
            verify(backupProvider).deleteBackup(backup, false);
            verify(resourceLimitMgr).decrementResourceCount(accountId, Resource.ResourceType.backup);
            verify(resourceLimitMgr).decrementResourceCount(accountId, Resource.ResourceType.backup_storage, backup.getSize());
            verify(backupDao).remove(backupId);
            usageEventUtilsMocked.verify(() -> UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_BACKUP_OFFERING_REMOVED_AND_BACKUPS_DELETED, accountId, zoneId, vmId, resourceName,
                    backupOfferingId, null, null, Backup.class.getSimpleName(), vmUuid));
        }
    }

    @Test(expected = CloudRuntimeException.class)
    public void testDeleteBackupBlockedByPendingJobs() throws ResourceAllocationException {
        Long backupId = 1L;
        Long vmId = 2L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getUuid()).thenReturn("backup-uuid");
        when(backup.getZoneId()).thenReturn(1L);
        when(backupDao.findByIdIncludingRemoved(backupId)).thenReturn(backup);

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);

        overrideBackupFrameworkConfigValue();

        when(asyncJobManager.countPendingJobs("backup-uuid",
                "org.apache.cloudstack.api.command.user.vm.CreateVMFromBackupCmd",
                "org.apache.cloudstack.api.command.admin.vm.CreateVMFromBackupCmdByAdmin",
                "org.apache.cloudstack.api.command.user.backup.RestoreBackupCmd",
                "org.apache.cloudstack.api.command.user.backup.RestoreVolumeFromBackupAndAttachToVMCmd")).thenReturn(1L);

        backupManager.deleteBackup(backupId, false);
    }

    @Test
    public void testNewBackupResponse() {
        Long vmId = 1L;
        Long accountId = 2L;
        Long domainId = 3L;
        Long zoneId = 4L;
        Long vmOfferingId = 5L;
        Long backupOfferingId = 6L;
        Long backupId = 7L;
        Long templateId = 8L;
        String templateUuid = "template-uuid1";
        String serviceOfferingUuid = "service-offering-uuid1";

        BackupVO backup = new BackupVO();
        ReflectionTestUtils.setField(backup, "id", backupId);
        ReflectionTestUtils.setField(backup, "uuid", "backup-uuid");
        backup.setVmId(vmId);
        backup.setAccountId(accountId);
        backup.setDomainId(domainId);
        backup.setZoneId(zoneId);
        backup.setBackupOfferingId(backupOfferingId);
        backup.setType("Full");
        backup.setBackupScheduleId(null);
        backup.setDetails(new HashMap<>());

        VMInstanceVO vm = new VMInstanceVO(vmId, 0L, "test-vm", "test-vm", VirtualMachine.Type.User,
                0L, Hypervisor.HypervisorType.Simulator, 0L, domainId, accountId, 0L, false);
        vm.setDataCenterId(zoneId);
        vm.setBackupOfferingId(vmOfferingId);
        vm.setTemplateId(templateId);

        AccountVO account = new AccountVO();
        account.setUuid("account-uuid");
        account.setAccountName("test-account");

        DomainVO domain = new DomainVO();
        domain.setUuid("domain-uuid");
        domain.setName("test-domain");

        DataCenterVO zone = new DataCenterVO(1L, "test-zone", null, null, null, null, null, null, null, null, DataCenter.NetworkType.Advanced, null, null);
        zone.setUuid("zone-uuid");

        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        Mockito.when(offering.getUuid()).thenReturn("offering-uuid");
        Mockito.when(offering.getName()).thenReturn("test-offering");

        Mockito.when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        Mockito.when(accountDao.findByIdIncludingRemoved(accountId)).thenReturn(account);
        Mockito.when(domainDao.findByIdIncludingRemoved(domainId)).thenReturn(domain);
        Mockito.when(dataCenterDao.findByIdIncludingRemoved(zoneId)).thenReturn(zone);
        Mockito.when(backupOfferingDao.findByIdIncludingRemoved(backupOfferingId)).thenReturn(offering);

        VMTemplateVO template = mock(VMTemplateVO.class);
        when(template.getFormat()).thenReturn(Storage.ImageFormat.QCOW2);
        when(template.getName()).thenReturn("template1");
        when(vmTemplateDao.findByUuid(templateUuid)).thenReturn(template);
        Map<String, String> details = new HashMap<>();
        details.put(ApiConstants.TEMPLATE_ID, templateUuid);

        ServiceOfferingVO serviceOffering = mock(ServiceOfferingVO.class);
        when(serviceOffering.getName()).thenReturn("service-offering1");
        when(serviceOfferingDao.findByUuid(serviceOfferingUuid)).thenReturn(serviceOffering);
        details.put(ApiConstants.SERVICE_OFFERING_ID, serviceOfferingUuid);

        NetworkVO network = mock(NetworkVO.class);
        when(network.getName()).thenReturn("network1");
        when(networkDao.findByUuid("network-uuid1")).thenReturn(network);
        details.put(ApiConstants.NICS, "[{\"networkid\":\"network-uuid1\"}]");

        Mockito.when(backupDetailsDao.listDetailsKeyPairs(backup.getId(), true)).thenReturn(details);

        BackupResponse response = backupManager.createBackupResponse(backup, true);

        Assert.assertEquals("backup-uuid", response.getId());
        Assert.assertEquals("test-vm", response.getVmName());
        Assert.assertEquals("account-uuid", response.getAccountId());
        Assert.assertEquals("test-account", response.getAccount());
        Assert.assertEquals("domain-uuid", response.getDomainId());
        Assert.assertEquals("test-domain", response.getDomain());
        Assert.assertEquals("zone-uuid", response.getZoneId());
        Assert.assertEquals("test-zone", response.getZone());
        Assert.assertEquals("offering-uuid", response.getBackupOfferingId());
        Assert.assertEquals("test-offering", response.getBackupOffering());
        Assert.assertEquals("MANUAL", response.getIntervalType());
        Assert.assertEquals("{serviceofferingid=service-offering-uuid1, isiso=false, hypervisor=Simulator, " +
                "nics=[{\"networkid\":\"network-uuid1\",\"networkname\":\"network1\"}], serviceofferingname=service-offering1, " +
                "templatename=template1, templateid=template-uuid1}", response.getVmDetails().toString());
        Assert.assertEquals(true, response.getVmOfferingRemoved());
    }

    private BackupVO cleanedFailedVolumeBackup(Map<String, String> storedDetails) {
        BackupVO backup = new BackupVO();
        ReflectionTestUtils.setField(backup, "id", 2049L);
        ReflectionTestUtils.setField(backup, "uuid", "fcb132ed-e0be-4e2a-8fea-80e32ab3f754");
        backup.setVmId(336L);
        backup.setStatus(Backup.Status.Failed);
        backup.setBackedUpVolumes("[]");
        backup.setDetails(new HashMap<>());
        Mockito.doAnswer(invocation -> {
            backup.setDetails(storedDetails);
            return null;
        }).when(backupDao).loadDetails(backup);
        return backup;
    }

    @Test
    public void testBackupResponseOmitsHistoricalWarningsForManagedFileRestoreJobsOnly() {
        Map<String, String> details = new HashMap<>();
        details.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        ThirdPartyExternalRestore.Validation validation = new ThirdPartyExternalRestore.Validation();
        validation.provider = "ablestack-netbackup";
        validation.jobid = "1814";
        validation.state = "WAITING_SELECTION";
        validation.code = "UNKNOWN_FILES";
        ThirdPartyBackupRestore.Record owned = new ThirdPartyBackupRestore.Record();
        owned.request = new ThirdPartyBackupRestore.Request();
        owned.request.jobId = "mold-restore-1";
        owned.result = new ThirdPartyBackupRestore.Result("1814", true);
        owned.result.callbackJobIds = List.of("1815");
        details.put(ThirdPartyBackupRestore.recordKey(owned.request.jobId, 0), gson.toJson(owned));
        BackupVO backup = cleanedFailedVolumeBackup(details);
        backup.setStatus(Backup.Status.BackedUp);
        for (String jobId : List.of("1814", "1815", "1816")) {
            validation.jobid = jobId;
            details.put(ThirdPartyExternalRestore.VALIDATION_LATEST_KEY, gson.toJson(validation));
            BackupResponse response = backupManager.createBackupResponse(backup, false);
            com.google.gson.JsonObject json = gson.toJsonTree(response).getAsJsonObject();
            if ("1816".equals(jobId)) {
                assertEquals(jobId, json.getAsJsonObject("externalrestorevalidation").get("jobid").getAsString());
            } else {
                assertFalse(json.has("externalrestorevalidation"));
            }
            assertEquals(gson.toJson(validation), details.get(ThirdPartyExternalRestore.VALIDATION_LATEST_KEY));
        }
    }

    @Test
    public void testBackupResponseIncludesHiddenVolumeFailureAfterCleanup() {
        String reason = "Volume backup failed: [Errno 9] Bad file descriptor";
        Map<String, String> storedDetails = Map.of(
                ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE,
                ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "COMPLETED",
                "thirdparty.volume.failure", reason);
        BackupVO backup = cleanedFailedVolumeBackup(storedDetails);
        when(backupDetailsDao.listDetailsKeyPairs(2049L)).thenReturn(storedDetails);

        BackupResponse response = backupManager.createBackupResponse(backup, false);

        assertEquals(reason, response.getBackupJobDetails());
        com.google.gson.JsonObject json = gson.toJsonTree(response).getAsJsonObject();
        assertEquals("PENDING", json.get("catalogstate").getAsString());
        assertEquals("COMPLETED", json.get("cleanupstate").getAsString());
    }

    @Test
    public void testExpiredBackupResponseKeepsExpirationSeparateFromExecutionFailure() {
        long expiredAt = System.currentTimeMillis() - 1000;
        Map<String, String> details = new HashMap<>();
        details.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        details.put(ThirdPartyBackupManifest.CATALOG_KEY, gson.toJson(Map.of("state", "EXPIRED", "expiredSince", expiredAt)));
        details.put(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, "Required backup artifacts are absent");
        details.put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "WAITING");
        BackupVO backup = cleanedFailedVolumeBackup(details);
        backup.setStatus(Backup.Status.Expired);

        BackupResponse response = backupManager.createBackupResponse(backup, false);

        com.google.gson.JsonObject json = gson.toJsonTree(response).getAsJsonObject();
        assertEquals("Expired", json.get("status").getAsString());
        assertEquals("EXPIRED", json.get("catalogstate").getAsString());
        assertFalse(json.get("restoreavailable").getAsBoolean());
        Assert.assertNotNull(json.get("catalogexpiredsince"));
        Assert.assertNotNull(json.get("catalogcleanupafter"));
        assertNull(response.getBackupJobDetails());
        assertEquals(new Date(expiredAt), ReflectionTestUtils.getField(response, "catalogExpiredSince"));
        assertEquals(new Date(expiredAt + 180000), ReflectionTestUtils.getField(response, "catalogCleanupAfter"));
    }

    @Test
    public void testConfirmedMissingFullReportsPartialCatalogDespiteAnotherQueryError() {
        Map<String, String> details = new HashMap<>();
        details.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        details.put(ThirdPartyBackupManifest.CATALOG_KEY, gson.toJson(Map.of(
                "state", "PARTIAL", "missing", List.of("/staging/full.qcow2"),
                "error", "Another artifact query is unavailable")));
        details.put(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, "Required Full image is missing");
        BackupVO backup = cleanedFailedVolumeBackup(details);

        BackupResponse response = backupManager.createBackupResponse(backup, false);

        com.google.gson.JsonObject json = gson.toJsonTree(response).getAsJsonObject();
        assertEquals("Failed", json.get("status").getAsString());
        assertEquals("PARTIAL", json.get("catalogstate").getAsString());
        assertFalse(json.get("restoreavailable").getAsBoolean());
    }

    @Test
    public void testLegacySyncCannotRemoveExpiredVolumeBackupBeforeCoordinatorCleanup() {
        Map<String, String> details = Map.of(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        BackupVO backup = cleanedFailedVolumeBackup(details);
        backup.setBackupOfferingId(8L);
        when(backupDao.findById(2049L)).thenReturn(backup);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("ablestack-netbackup");
        when(backupOfferingDao.findById(8L)).thenReturn(offering);
        BackupManagerImpl.BackupSyncTask task = backupManager.new BackupSyncTask(backupManager);
        for (Backup.Status status : List.of(Backup.Status.Expired, Backup.Status.BackedUp, Backup.Status.Failed)) {
            backup.setStatus(status);
            ReflectionTestUtils.invokeMethod(task, "processRemoveList", List.of(2049L), mock(VMInstanceVO.class));
        }
        verify(backupDao, never()).remove(2049L);
        verify(resourceLimitMgr, never()).decrementResourceCount(anyLong(), any(Resource.ResourceType.class));
        verify(resourceLimitMgr, never()).decrementResourceCount(anyLong(), any(Resource.ResourceType.class), anyLong());
    }

    @Test
    public void testTerminalBackupStatusPreservesVolumeFailureAndExistingReasonPriority() {
        String reason = "Volume backup failed: [Errno 9] Bad file descriptor";
        Map<String, String> storedDetails = new HashMap<>();
        storedDetails.put("thirdparty.volume.failure", reason);
        storedDetails.put("netbackup.restore.failure.reason", "An earlier restore failed");
        BackupVO backup = cleanedFailedVolumeBackup(storedDetails);
        when(backupDao.findById(2049L)).thenReturn(backup);

        for (Backup.Status status : List.of(Backup.Status.Failed, Backup.Status.Error)) {
            backup.setStatus(status);
            assertEquals(reason, backupManager.getBackupJobStatus(2049L, null, null).getDetails());
        }
        storedDetails.put(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, "Required artifact is missing");
        assertEquals("Required artifact is missing", backupManager.getBackupJobStatus(2049L, null, null).getDetails());
        storedDetails.remove(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY);
        storedDetails.put("thirdparty.volume.failure", " ");
        storedDetails.put("netbackup.failure.reason", "Legacy provider failure");
        assertEquals("Legacy provider failure", backupManager.getBackupJobStatus(2049L, null, null).getDetails());
        storedDetails.remove("netbackup.failure.reason");
        assertNull(backupManager.getBackupJobStatus(2049L, null, null).getDetails());
        storedDetails.put("thirdparty.volume.failure", reason);
        backup.setStatus(Backup.Status.BackedUp);
        assertNull(backupManager.getBackupJobStatus(2049L, null, null).getDetails());
    }

    private Map<String, String> pendingBackupStartDetails(boolean nasSource) {
        ThirdPartyBackupStart.Operation start = new ThirdPartyBackupStart.Operation();
        start.state = "PREPARING";
        start.plan = new ThirdPartyBackupStart.Plan();
        if (nasSource) {
            start.plan.nasSource = new ThirdPartyBackupStart.NasSource();
        }
        Map<String, String> details = new HashMap<>();
        details.put(ThirdPartyBackupStart.DETAIL_KEY, gson.toJson(start));
        return details;
    }

    @Test
    public void testNasSourcePreparationDoesNotMaskHostProgressAndControls() throws Exception {
        Map<String, String> details = pendingBackupStartDetails(true);
        BackupVO backup = cleanedFailedVolumeBackup(details);
        backup.setStatus(Backup.Status.BackingUp);
        backup.setHostId(2L);
        when(backupDao.findById(2049L)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(336L)).thenReturn(mock(VMInstanceVO.class));
        HostVO host = mock(HostVO.class);
        when(host.getId()).thenReturn(2L);
        when(hostDao.findById(2L)).thenReturn(host);
        BackupAnswer answer = new BackupAnswer(null, true, null);
        answer.setState("RUNNING");
        answer.setStep("QCOW2_BACKUP");
        answer.setProgress(37);
        answer.setCapabilities("cancel,live-bandwidth,events,log,progress");
        when(agentManager.send(eq(2L), any(AblestackBackupJobStatusCommand.class))).thenReturn(answer);

        ThirdPartyBackupStart.Operation start = gson.fromJson(details.get(ThirdPartyBackupStart.DETAIL_KEY), ThirdPartyBackupStart.Operation.class);
        for (String state : List.of("PREPARING", "PREPARED", "SUBMISSION_PENDING")) {
            start.state = state;
            String recorded = gson.toJson(start);
            details.put(ThirdPartyBackupStart.DETAIL_KEY, recorded);
            var response = backupManager.getBackupJobStatus(2049L, null, null);
            assertEquals("RUNNING", response.getState());
            assertEquals("QCOW2_BACKUP", response.getStep());
            assertEquals(Integer.valueOf(37), response.getProgress());
            assertEquals(answer.getCapabilities(), response.getCapabilities());
            assertEquals(recorded, details.get(ThirdPartyBackupStart.DETAIL_KEY));
        }
        verify(agentManager, times(3)).send(eq(2L), any(AblestackBackupJobStatusCommand.class));
    }

    @Test
    public void testVolumeStartConfirmationStillWaitsForDurableReceipt() {
        Map<String, String> details = pendingBackupStartDetails(false);
        BackupVO backup = cleanedFailedVolumeBackup(details);
        backup.setStatus(Backup.Status.BackingUp);
        when(backupDao.findById(2049L)).thenReturn(backup);
        ThirdPartyBackupStart.Operation start = gson.fromJson(details.get(ThirdPartyBackupStart.DETAIL_KEY), ThirdPartyBackupStart.Operation.class);
        for (String state : List.of("PREPARING", "PREPARED", "SUBMISSION_PENDING")) {
            start.state = state;
            details.put(ThirdPartyBackupStart.DETAIL_KEY, gson.toJson(start));
            var response = backupManager.getBackupJobStatus(2049L, null, null);
            assertEquals("START_CONFIRMATION", response.getStep());
            assertEquals(Integer.valueOf(0), response.getProgress());
            assertEquals("", response.getCapabilities());
        }
        start.cancelRequestedAt = System.currentTimeMillis();
        details.put(ThirdPartyBackupStart.DETAIL_KEY, gson.toJson(start));
        assertEquals("CANCEL_PENDING", backupManager.getBackupJobStatus(2049L, null, null).getStep());
        Mockito.verifyNoInteractions(agentManager);
    }

    @Test
    public void testNasCancellationPendingStillHidesControls() {
        Map<String, String> details = pendingBackupStartDetails(true);
        details.put(AblestackBackupFrameworkUtils.BACKUP_CANCEL_REQUESTED_DETAIL, "true");
        BackupVO backup = cleanedFailedVolumeBackup(details);
        backup.setStatus(Backup.Status.BackingUp);
        when(backupDao.findById(2049L)).thenReturn(backup);
        var response = backupManager.getBackupJobStatus(2049L, null, null);
        assertEquals("CANCEL_PENDING", response.getState());
        assertEquals("CANCEL_PENDING", response.getStep());
        assertEquals("", response.getCapabilities());
        Mockito.verifyNoInteractions(agentManager);
    }

    @Test
    public void testCompletedNasWorkerRemainsFinalizingWithoutControlsUntilLogicalCompletion() throws Exception {
        BackupVO backup = cleanedFailedVolumeBackup(pendingBackupStartDetails(true));
        backup.setStatus(Backup.Status.BackingUp);
        backup.setHostId(2L);
        when(backupDao.findById(2049L)).thenReturn(backup);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmInstanceDao.findByIdIncludingRemoved(336L)).thenReturn(vm);
        HostVO host = mock(HostVO.class);
        when(host.getId()).thenReturn(2L);
        when(hostDao.findById(2L)).thenReturn(host);
        BackupAnswer answer = new BackupAnswer(null, true, "Source data saved; finalization pending");
        answer.setState("COMPLETED");
        answer.setStep("COMPLETED");
        answer.setProgress(100);
        answer.setCapabilities("cancel,live-bandwidth");
        when(agentManager.send(eq(2L), any(AblestackBackupJobStatusCommand.class))).thenReturn(answer);

        var response = backupManager.getBackupJobStatus(2049L, null, null);
        assertEquals("RUNNING", response.getState());
        assertEquals("FINALIZING", response.getStep());
        assertEquals(Integer.valueOf(99), response.getProgress());
        assertEquals("", response.getCapabilities());
    }

    @Test
    public void testNewBackupResponseWhenBackupOfferingMissing() {
        Long vmId = 1L;
        Long accountId = 2L;
        Long domainId = 3L;
        Long zoneId = 4L;
        Long backupOfferingId = 6L;
        Long backupId = 7L;

        BackupVO backup = new BackupVO();
        ReflectionTestUtils.setField(backup, "id", backupId);
        ReflectionTestUtils.setField(backup, "uuid", "backup-uuid");
        backup.setVmId(vmId);
        backup.setAccountId(accountId);
        backup.setDomainId(domainId);
        backup.setZoneId(zoneId);
        backup.setBackupOfferingId(backupOfferingId);
        backup.setType("Full");
        backup.setBackupScheduleId(null);
        backup.setDetails(new HashMap<>());

        VMInstanceVO vm = new VMInstanceVO(vmId, 0L, "test-vm", "test-vm", VirtualMachine.Type.User,
                0L, Hypervisor.HypervisorType.Simulator, 0L, domainId, accountId, 0L, false);
        vm.setDataCenterId(zoneId);
        vm.setBackupOfferingId(backupOfferingId);

        AccountVO account = new AccountVO();
        account.setUuid("account-uuid");
        account.setAccountName("test-account");

        DomainVO domain = new DomainVO();
        domain.setUuid("domain-uuid");
        domain.setName("test-domain");

        DataCenterVO zone = new DataCenterVO(1L, "test-zone", null, null, null, null, null, null, null, null, DataCenter.NetworkType.Advanced, null, null);
        zone.setUuid("zone-uuid");

        Mockito.when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        Mockito.when(accountDao.findByIdIncludingRemoved(accountId)).thenReturn(account);
        Mockito.when(domainDao.findByIdIncludingRemoved(domainId)).thenReturn(domain);
        Mockito.when(dataCenterDao.findByIdIncludingRemoved(zoneId)).thenReturn(zone);
        Mockito.when(backupOfferingDao.findByIdIncludingRemoved(backupOfferingId)).thenReturn(null);

        BackupResponse response = backupManager.createBackupResponse(backup, false);

        Assert.assertEquals("backup-uuid", response.getId());
        Assert.assertEquals("test-vm", response.getVmName());
        Assert.assertNull(response.getBackupOfferingId());
        Assert.assertNull(response.getBackupOffering());
        Assert.assertTrue(response.getVmOfferingRemoved());
        Assert.assertEquals("account-uuid", response.getAccountId());
        Assert.assertEquals("domain-uuid", response.getDomainId());
        Assert.assertEquals("zone-uuid", response.getZoneId());
    }

    @Test
    public void validateAndGetDefaultBackupRetentionIfRequiredTestReturnZeroAsDefaultValue() {
        int retention = backupManager.validateAndGetDefaultBackupRetentionIfRequired(null, backupOfferingVOMock, null);
        assertEquals(0, retention);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void validateAndGetDefaultBackupRetentionIfRequiredTestThrowExceptionWhenBackupOfferingProviderIsVeeam() {
        Mockito.when(backupOfferingVOMock.getProvider()).thenReturn("veeam");
        backupManager.validateAndGetDefaultBackupRetentionIfRequired(1, backupOfferingVOMock, vmInstanceVOMock);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void validateAndGetDefaultBackupRetentionIfRequiredTestThrowExceptionWhenMaxBackupsIsLessThanZero() {
        backupManager.validateAndGetDefaultBackupRetentionIfRequired(-1, backupOfferingVOMock, vmInstanceVOMock);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void validateAndGetDefaultBackupRetentionIfRequiredTestThrowExceptionWhenMaxBackupsExceedsAccountLimit() {
        int maxBackups = 6;
        long accountId = 1L;
        long accountLimit = 5L;
        long domainId = 10L;
        long domainLimit = -1L;

        when(vmInstanceVOMock.getAccountId()).thenReturn(accountId);
        when(accountManager.getAccount(accountId)).thenReturn(accountVOMock);
        when(resourceLimitMgr.findCorrectResourceLimitForAccount(accountVOMock, Resource.ResourceType.backup, null)).thenReturn(accountLimit);
        when(accountVOMock.getDomainId()).thenReturn(domainId);
        when(domainManager.getDomain(domainId)).thenReturn(domainMock);
        when(resourceLimitMgr.findCorrectResourceLimitForDomain(domainMock, Resource.ResourceType.backup, null)).thenReturn(domainLimit);
        when(accountVOMock.getId()).thenReturn(accountId);
        when(accountManager.isRootAdmin(accountId)).thenReturn(false);

        backupManager.validateAndGetDefaultBackupRetentionIfRequired(maxBackups, backupOfferingVOMock, vmInstanceVOMock);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void validateAndGetDefaultBackupRetentionIfRequiredTestThrowExceptionWhenMaxBackupsExceedsDomainLimit() {
        int maxBackups = 6;
        long accountId = 1L;
        long accountLimit = -1L;
        long domainId = 10L;
        long domainLimit = 5L;

        when(vmInstanceVOMock.getAccountId()).thenReturn(accountId);
        when(accountManager.getAccount(accountId)).thenReturn(accountVOMock);
        when(resourceLimitMgr.findCorrectResourceLimitForAccount(accountVOMock, Resource.ResourceType.backup, null)).thenReturn(accountLimit);
        when(accountVOMock.getDomainId()).thenReturn(domainId);
        when(domainManager.getDomain(domainId)).thenReturn(domainMock);
        when(resourceLimitMgr.findCorrectResourceLimitForDomain(domainMock, Resource.ResourceType.backup, null)).thenReturn(domainLimit);
        when(accountVOMock.getId()).thenReturn(accountId);
        when(accountManager.isRootAdmin(accountId)).thenReturn(false);

        backupManager.validateAndGetDefaultBackupRetentionIfRequired(maxBackups, backupOfferingVOMock, vmInstanceVOMock);
    }

    @Test
    public void validateAndGetDefaultBackupRetentionIfRequiredTestIgnoreLimitCheckWhenAccountIsRootAdmin() {
        int maxBackups = 6;
        long accountId = 1L;
        long accountLimit = 5L;
        long domainId = 10L;
        long domainLimit = 5L;

        when(vmInstanceVOMock.getAccountId()).thenReturn(accountId);
        when(accountManager.getAccount(accountId)).thenReturn(accountVOMock);
        when(resourceLimitMgr.findCorrectResourceLimitForAccount(accountVOMock, Resource.ResourceType.backup, null)).thenReturn(accountLimit);
        when(accountVOMock.getDomainId()).thenReturn(domainId);
        when(domainManager.getDomain(domainId)).thenReturn(domainMock);
        when(resourceLimitMgr.findCorrectResourceLimitForDomain(domainMock, Resource.ResourceType.backup, null)).thenReturn(domainLimit);
        when(accountVOMock.getId()).thenReturn(accountId);
        when(accountManager.isRootAdmin(accountId)).thenReturn(true);

        int retention = backupManager.validateAndGetDefaultBackupRetentionIfRequired(maxBackups, backupOfferingVOMock, vmInstanceVOMock);
        assertEquals(maxBackups, retention);
    }

    @Test
    public void getBackupScheduleTestReturnNullWhenBackupIsManual() {
        String jobParams = "{}";
        when(asyncJobVOMock.getCmdInfo()).thenReturn(jobParams);
        when(asyncJobVOMock.getId()).thenReturn(1L);

        Long backupScheduleId = backupManager.getBackupScheduleId(asyncJobVOMock);
        assertNull(backupScheduleId);
    }

    @Test
    public void getBackupScheduleTestReturnNullWhenJobParametersAreMissing() {
        when(asyncJobVOMock.getId()).thenReturn(1L);

        Long backupScheduleId = backupManager.getBackupScheduleId(asyncJobVOMock);

        assertNull(backupScheduleId);
    }

    @Test
    public void getBackupScheduleTestReturnBackupScheduleIdWhenBackupIsScheduled() {
        Map<String, String> params = Map.of(
                ApiConstants.SCHEDULE_ID, "100"
        );
        String jobParams = gson.toJson(params);
        when(asyncJobVOMock.getCmdInfo()).thenReturn(jobParams);
        when(asyncJobVOMock.getId()).thenReturn(1L);

        Long backupScheduleId = backupManager.getBackupScheduleId(asyncJobVOMock);
        assertEquals(Long.valueOf("100"), backupScheduleId);
    }

    @Test
    public void getBackupScheduleTestReturnNullWhenSpecifiedBackupScheduleIdIsNotALongValue() {
        Map<String, String> params = Map.of(
                ApiConstants.SCHEDULE_ID, "InvalidValue"
        );
        String jobParams = gson.toJson(params);
        when(asyncJobVOMock.getCmdInfo()).thenReturn(jobParams);
        when(asyncJobVOMock.getId()).thenReturn(1L);

        Long backupScheduleId = backupManager.getBackupScheduleId(asyncJobVOMock);
        assertNull(backupScheduleId);
    }

    @Test
    public void deleteOldestBackupFromScheduleIfRequiredTestSkipDeletionWhenBackupScheduleIsNotFound() throws ResourceAllocationException {
        backupManager.deleteOldestBackupFromScheduleIfRequired(1L, 1L);
        Mockito.verify(backupManager, Mockito.never()).deleteExcessBackups(Mockito.anyList(), Mockito.anyInt(), Mockito.anyLong());
    }

    @Test
    public void deleteOldestBackupFromScheduleIfRequiredTestSkipDeletionWhenRetentionIsEqualToZero() throws ResourceAllocationException {
        Mockito.when(backupScheduleDao.findById(1L)).thenReturn(backupScheduleVOMock);
        Mockito.when(backupScheduleVOMock.getMaxBackups()).thenReturn(0);
        backupManager.deleteOldestBackupFromScheduleIfRequired(1L, 1L);
        Mockito.verify(backupManager, Mockito.never()).deleteExcessBackups(Mockito.anyList(), Mockito.anyInt(), Mockito.anyLong());
    }

    @Test
    public void deleteOldestBackupFromScheduleIfRequiredTestSkipDeletionWhenAmountOfBackupsToBeDeletedIsLessThanOne() throws ResourceAllocationException {
        List<BackupVO> backups = List.of(Mockito.mock(BackupVO.class), Mockito.mock(BackupVO.class));
        when(backups.get(0).getUuid()).thenReturn("backup-1");
        when(backups.get(1).getUuid()).thenReturn("backup-2");
        when(backups.get(0).getDate()).thenReturn(new Date(1L));
        when(backups.get(1).getDate()).thenReturn(new Date(2L));
        Mockito.when(backupScheduleDao.findById(1L)).thenReturn(backupScheduleVOMock);
        Mockito.when(backupScheduleVOMock.getMaxBackups()).thenReturn(2);
        Mockito.when(backupDao.listBySchedule(1L)).thenReturn(backups);
        backupManager.deleteOldestBackupFromScheduleIfRequired(1L, 1L);
        Mockito.verify(backupManager, Mockito.never()).deleteExcessBackups(Mockito.anyList(), Mockito.anyInt(), Mockito.anyLong());
    }

    @Test
    public void deleteOldestBackupFromScheduleIfRequiredTestDeleteBackupsWhenRequired() throws ResourceAllocationException {
        List<BackupVO> backups = List.of(Mockito.mock(BackupVO.class), Mockito.mock(BackupVO.class));
        when(backups.get(0).getUuid()).thenReturn("backup-1");
        when(backups.get(1).getUuid()).thenReturn("backup-2");
        when(backups.get(0).getDate()).thenReturn(new Date(1L));
        when(backups.get(1).getDate()).thenReturn(new Date(2L));
        Mockito.when(backupScheduleDao.findById(1L)).thenReturn(backupScheduleVOMock);
        Mockito.when(backupScheduleVOMock.getMaxBackups()).thenReturn(1);
        Mockito.when(backupDao.listBySchedule(1L)).thenReturn(backups);
        Mockito.doNothing().when(backupManager).deleteExcessBackups(Mockito.anyList(), Mockito.anyInt(), Mockito.anyLong());
        backupManager.deleteOldestBackupFromScheduleIfRequired(1L, 1L);
        Mockito.verify(backupManager).deleteExcessBackups(Mockito.anyList(), Mockito.anyInt(), Mockito.anyLong());
    }

    @Test
    public void deleteExcessBackupsTestEnsureBackupsAreDeletedWhenMethodIsCalled() throws ResourceAllocationException {
        try (MockedStatic<ActionEventUtils> actionEventUtils = Mockito.mockStatic(ActionEventUtils.class)) {
            BackupVO backup1 = Mockito.mock(BackupVO.class);
            BackupVO backup2 = Mockito.mock(BackupVO.class);
            BackupVO backup3 = Mockito.mock(BackupVO.class);
            List<BackupVO> chain = List.of(backup1, backup2, backup3);
            List<List<BackupVO>> backupChains = List.of(chain);

            Mockito.when(backup1.getId()).thenReturn(1L);
            Mockito.when(backup2.getId()).thenReturn(2L);
            Mockito.when(backup3.getId()).thenReturn(3L);
            Mockito.when(backup1.getUuid()).thenReturn("full-1");
            Mockito.when(backup2.getUuid()).thenReturn("inc-1");
            Mockito.when(backup3.getUuid()).thenReturn("inc-2");
            Mockito.when(backup1.getDate()).thenReturn(new Date(1L));
            Mockito.when(backup2.getDate()).thenReturn(new Date(2L));
            Mockito.when(backup3.getDate()).thenReturn(new Date(3L));
            Mockito.when(backup1.getAccountId()).thenReturn(1L);
            Mockito.when(backup2.getAccountId()).thenReturn(2L);
            Mockito.when(backup3.getAccountId()).thenReturn(3L);
            Mockito.when(backup1.getVmId()).thenReturn(1L);
            Mockito.when(backup2.getVmId()).thenReturn(1L);
            Mockito.when(backup3.getVmId()).thenReturn(1L);
            Mockito.doAnswer(invocation -> {
                BackupVO backup = invocation.getArgument(0);
                if ("full-1".equals(backup.getUuid())) {
                    backup.setDetails(Map.of());
                } else if ("inc-1".equals(backup.getUuid())) {
                    backup.setDetails(Map.of("test.parent.backup.uuid", "full-1"));
                } else {
                    backup.setDetails(Map.of("test.parent.backup.uuid", "inc-1"));
                }
                return null;
            }).when(backupDao).loadDetails(Mockito.any(BackupVO.class));
            Mockito.doReturn(true).when(backupManager).deleteBackup(Mockito.anyLong(), Mockito.eq(false));

            actionEventUtils.when(() -> ActionEventUtils.onStartedActionEvent(
                    Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.anyString(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.anyBoolean(), Mockito.anyInt())).thenReturn(1L);
            actionEventUtils.when(() -> ActionEventUtils.onCompletedActionEvent(
                    Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyInt())).thenReturn(2L);

            backupManager.deleteExcessBackups(backupChains, 1, 1L);
            Mockito.verify(backupManager, times(3)).deleteBackup(Mockito.anyLong(), Mockito.eq(false));
        }
    }

    @Test
    public void sendExceededBackupLimitAlertTestSendAlertForBackupResourceType() {
        String accountUuid = UUID.randomUUID().toString();
        String expectedMessage = "Failed to create backup: backup resource limit exceeded for account with ID: " + accountUuid + ".";
        String expectedAlertDetails = expectedMessage + " Please, use the 'updateResourceLimit' API to increase the backup limit.";

        backupManager.sendExceededBackupLimitAlert(accountUuid, Resource.ResourceType.backup);
        verify(alertManagerMock).sendAlert(
                AlertManager.AlertType.ALERT_TYPE_UPDATE_RESOURCE_COUNT,
                0L,
                0L,
                expectedMessage,
                expectedAlertDetails
        );
    }

    @Test
    public void sendExceededBackupLimitAlertTestSendAlertForBackupStorageResourceType() {
        String accountUuid = UUID.randomUUID().toString();
        String expectedMessage = "Failed to create backup: backup storage space resource limit exceeded for account with ID: " + accountUuid + ".";
        String expectedAlertDetails = expectedMessage + " Please, use the 'updateResourceLimit' API to increase the backup limit.";

        backupManager.sendExceededBackupLimitAlert(accountUuid, Resource.ResourceType.backup_storage);
        verify(alertManagerMock).sendAlert(
                AlertManager.AlertType.ALERT_TYPE_UPDATE_RESOURCE_COUNT,
                0L,
                0L,
                expectedMessage,
                expectedAlertDetails
        );
    }

    @Test
    public void testListBackupSchedulesAsRootAdmin() {
        long vmId = 1L;
        ListBackupScheduleCmd cmd = Mockito.mock(ListBackupScheduleCmd.class);
        Mockito.when(cmd.getVmId()).thenReturn(vmId);
        Mockito.when(cmd.getId()).thenReturn(1L);
        Mockito.when(cmd.getQuiesceVM()).thenReturn(null);

        // Mock VM for validation
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        Mockito.when(vm.getDataCenterId()).thenReturn(1L);
        overrideBackupFrameworkConfigValue();
        Mockito.doNothing().when(accountManager).checkAccess(Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any());

        BackupScheduleVO schedule1 = Mockito.mock(BackupScheduleVO.class);
        BackupScheduleVO schedule2 = Mockito.mock(BackupScheduleVO.class);
        List<BackupScheduleVO> schedules = List.of(schedule1, schedule2);

        SearchBuilder<BackupScheduleVO> searchBuilder = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupScheduleVO> searchCriteria = Mockito.mock(SearchCriteria.class);
        BackupScheduleVO entity = Mockito.mock(BackupScheduleVO.class);

        Mockito.when(backupScheduleDao.createSearchBuilder()).thenReturn(searchBuilder);
        Mockito.when(searchBuilder.entity()).thenReturn(entity);
        Mockito.when(searchBuilder.and(Mockito.anyString(), (Object) any(), Mockito.any())).thenReturn(searchBuilder);
        Mockito.when(searchBuilder.create()).thenReturn(searchCriteria);

        Mockito.when(backupScheduleDao.searchAndCount(Mockito.any(), Mockito.any())).thenReturn(new Pair<>(schedules, schedules.size()));
        List<BackupSchedule> result = backupManager.listBackupSchedules(cmd);

        assertEquals(2, result.size());
        assertTrue(result.contains(schedule1));
        assertTrue(result.contains(schedule2));
    }

    @Test
    public void testListBackupSchedulesAsNonAdmin() {
        long vmId = 1L;
        ListBackupScheduleCmd cmd = Mockito.mock(ListBackupScheduleCmd.class);
        Mockito.when(cmd.getVmId()).thenReturn(vmId);
        Mockito.when(cmd.getId()).thenReturn(1L);
        Mockito.when(cmd.getQuiesceVM()).thenReturn(null);

        // Mock VM for validation
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(vmInstanceDao.findById(vmId)).thenReturn(vm);
        Mockito.when(vm.getDataCenterId()).thenReturn(1L);
        overrideBackupFrameworkConfigValue();
        Mockito.doNothing().when(accountManager).checkAccess(Mockito.any(), Mockito.any(), Mockito.anyBoolean(), Mockito.any());

        BackupScheduleVO schedule = Mockito.mock(BackupScheduleVO.class);
        List<BackupScheduleVO> schedules = List.of(schedule);

        SearchBuilder<BackupScheduleVO> searchBuilder = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupScheduleVO> searchCriteria = Mockito.mock(SearchCriteria.class);
        BackupScheduleVO entity = Mockito.mock(BackupScheduleVO.class);

        Mockito.when(backupScheduleDao.createSearchBuilder()).thenReturn(searchBuilder);
        Mockito.when(searchBuilder.create()).thenReturn(searchCriteria);
        Mockito.when(searchBuilder.entity()).thenReturn(entity);
        Mockito.when(searchBuilder.and(Mockito.anyString(), (Object) any(), Mockito.any())).thenReturn(searchBuilder);
        Mockito.lenient().when(backupScheduleDao.search(Mockito.eq(searchCriteria), Mockito.any())).thenReturn(schedules);

        Mockito.doNothing().when(accountManager).buildACLSearchBuilder(Mockito.any(), Mockito.anyLong(), Mockito.anyBoolean(), Mockito.anyList(), Mockito.any());
        Mockito.doNothing().when(accountManager).buildACLSearchCriteria(Mockito.any(), Mockito.anyLong(), Mockito.anyBoolean(), Mockito.anyList(), Mockito.any());

        Mockito.when(backupScheduleDao.searchAndCount(Mockito.any(), Mockito.any())).thenReturn(new Pair<>(schedules, schedules.size()));
        List<BackupSchedule> result = backupManager.listBackupSchedules(cmd);

        assertEquals(1, result.size());
        assertTrue(result.contains(schedule));
    }

    @Test
    public void testCompareBackupSchedulesSortsWeeklySchedulesByDayAndTime() {
        BackupScheduleVO saturdayAtSixFirst = createBackupSchedule(5L, DateUtil.IntervalType.WEEKLY, "00:18:7");
        BackupScheduleVO sundayAtSix = createBackupSchedule(2L, DateUtil.IntervalType.WEEKLY, "00:18:1");
        BackupScheduleVO saturdayAtFive = createBackupSchedule(4L, DateUtil.IntervalType.WEEKLY, "00:17:7");
        BackupScheduleVO saturdayAtSixSecond = createBackupSchedule(6L, DateUtil.IntervalType.WEEKLY, "00:18:7");

        List<BackupSchedule> schedules = new ArrayList<>(List.of(
                saturdayAtSixFirst, sundayAtSix, saturdayAtFive, saturdayAtSixSecond));
        schedules.sort(backupManager::compareBackupSchedules);

        assertEquals(List.of(sundayAtSix, saturdayAtFive, saturdayAtSixFirst, saturdayAtSixSecond), schedules);
    }

    @Test
    public void testCompareBackupSchedulesSortsDailySchedulesByHourAndMinute() {
        BackupScheduleVO sixThirty = createBackupSchedule(1L, DateUtil.IntervalType.DAILY, "30:06");
        BackupScheduleVO six = createBackupSchedule(2L, DateUtil.IntervalType.DAILY, "00:06");
        BackupScheduleVO midnightThirty = createBackupSchedule(3L, DateUtil.IntervalType.DAILY, "30:00");

        List<BackupSchedule> schedules = new ArrayList<>(List.of(sixThirty, six, midnightThirty));
        schedules.sort(backupManager::compareBackupSchedules);

        assertEquals(List.of(midnightThirty, six, sixThirty), schedules);
    }

    private BackupScheduleVO createBackupSchedule(long id, DateUtil.IntervalType intervalType, String schedule) {
        BackupScheduleVO backupSchedule = new BackupScheduleVO();
        ReflectionTestUtils.setField(backupSchedule, "id", id);
        backupSchedule.setScheduleType((short) intervalType.ordinal());
        backupSchedule.setSchedule(schedule);
        return backupSchedule;
    }

    @Test
    public void testCanCreateInstanceFromBackupAcrossZonesSuccess() {
        Long backupId = 1L;
        Long backupOfferingId = 2L;
        String providerName = "testbackupprovider";

        BackupVO backup = mock(BackupVO.class);
        when(backup.getBackupOfferingId()).thenReturn(backupOfferingId);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn(providerName);

        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.crossZoneInstanceCreationEnabled(offering)).thenReturn(true);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(backupOfferingDao.findByIdIncludingRemoved(backupOfferingId)).thenReturn(offering);
        when(backupManager.getBackupProvider(providerName)).thenReturn(backupProvider);

        Boolean result = backupManager.canCreateInstanceFromBackupAcrossZones(backupId);

        assertTrue(result);
        verify(backupDao, times(1)).findById(backupId);
        verify(backupOfferingDao, times(1)).findByIdIncludingRemoved(backupOfferingId);
        verify(backupManager, times(1)).getBackupProvider(providerName);
        verify(backupProvider, times(1)).crossZoneInstanceCreationEnabled(offering);
    }

    @Test
    public void testCanCreateInstanceFromBackupAcrossZonesFalse() {
        Long backupId = 1L;
        Long backupOfferingId = 2L;
        String providerName = "testbackupprovider";

        BackupVO backup = mock(BackupVO.class);
        when(backup.getBackupOfferingId()).thenReturn(backupOfferingId);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn(providerName);

        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.crossZoneInstanceCreationEnabled(offering)).thenReturn(false);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(backupOfferingDao.findByIdIncludingRemoved(backupOfferingId)).thenReturn(offering);
        when(backupManager.getBackupProvider(providerName)).thenReturn(backupProvider);

        Boolean result = backupManager.canCreateInstanceFromBackupAcrossZones(backupId);

        assertFalse(result);
        verify(backupDao, times(1)).findById(backupId);
        verify(backupOfferingDao, times(1)).findByIdIncludingRemoved(backupOfferingId);
        verify(backupManager, times(1)).getBackupProvider(providerName);
        verify(backupProvider, times(1)).crossZoneInstanceCreationEnabled(offering);
    }

    @Test
    public void testCanCreateInstanceFromBackupAcrossZonesOfferingNotFound() {
        Long backupId = 1L;
        Long backupOfferingId = 2L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getBackupOfferingId()).thenReturn(backupOfferingId);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(backupOfferingDao.findByIdIncludingRemoved(backupOfferingId)).thenReturn(null);

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.canCreateInstanceFromBackupAcrossZones(backupId));

        assertEquals("Failed to find backup offering", exception.getMessage());
        verify(backupDao, times(1)).findById(backupId);
        verify(backupOfferingDao, times(1)).findByIdIncludingRemoved(backupOfferingId);
        verify(backupManager, never()).getBackupProvider(any(String.class));
    }

    @Test
    public void testRestoreBackupSuccess() throws NoTransitionException {
        Long backupId = 1L;
        Long vmId = 2L;
        Long zoneId = 3L;
        Long accountId = 4L;
        Long domainId = 5L;
        Long userId = 6L;
        Long offeringId = 7L;
        String vmInstanceName = "test-vm";
        Hypervisor.HypervisorType hypervisorType = Hypervisor.HypervisorType.KVM;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getZoneId()).thenReturn(zoneId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getBackupOfferingId()).thenReturn(offeringId);
        Backup.VolumeInfo volumeInfo = new Backup.VolumeInfo("uuid", "path", Volume.Type.ROOT, 1024L, 0L, "disk-offering-uuid", 1000L, 2000L);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(volumeInfo));
        when(backup.getUuid()).thenReturn("backup-uuid");

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getDataCenterId()).thenReturn(zoneId);
        when(vm.getDomainId()).thenReturn(domainId);
        when(vm.getAccountId()).thenReturn(accountId);
        when(vm.getUserId()).thenReturn(userId);
        when(vm.getInstanceName()).thenReturn(vmInstanceName);
        when(vm.getHypervisorType()).thenReturn(hypervisorType);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getRemoved()).thenReturn(null);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn("testbackupprovider");

        VolumeVO volume = mock(VolumeVO.class);
        when(volumeDao.findByInstance(vmId)).thenReturn(Collections.singletonList(volume));

        BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.restoreVMFromBackup(vm, backup, false, null)).thenReturn(true);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(backupOfferingDao.findByIdIncludingRemoved(offeringId)).thenReturn(offering);
        when(backupManager.getBackupProvider("testbackupprovider")).thenReturn(backupProvider);
        doReturn(true).when(backupManager).importRestoredVM(zoneId, domainId, accountId, userId, vmInstanceName, hypervisorType, backup, offering);
        doNothing().when(backupManager).validateBackupForZone(any());
        when(virtualMachineManager.stateTransitTo(any(), any(), any())).thenReturn(true);

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            Mockito.when(ActionEventUtils.onStartedActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.eq(true), Mockito.eq(0))).thenReturn(1L);

            boolean result = backupManager.restoreBackup(backupId, false, null);

            assertTrue(result);
            verify(backupDao, times(1)).findById(backupId);
            verify(vmInstanceDao, times(1)).findByIdIncludingRemoved(vmId);
            verify(backupOfferingDao, times(1)).findByIdIncludingRemoved(offeringId);
            verify(backupProvider, times(1)).restoreVMFromBackup(vm, backup, false, null);
            verify(backupProvider, never()).startRestoreVMFromBackup(vm, backup, false, null);
            verify(backupManager, times(1)).importRestoredVM(zoneId, domainId, accountId, userId, vmInstanceName, hypervisorType, backup, offering);
        }
    }

    @Test
    public void testRestoreBackupReturnsAfterDetachedRestoreIsAccepted() throws NoTransitionException {
        Long backupId = 1L;
        Long vmId = 2L;
        Long zoneId = 3L;
        Long offeringId = 4L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(backupId);
        when(backup.getUuid()).thenReturn("backup-uuid");
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getZoneId()).thenReturn(zoneId);
        when(backup.getBackupOfferingId()).thenReturn(offeringId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getBackedUpVolumes()).thenReturn(List.of(mock(Backup.VolumeInfo.class)));

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getRemoved()).thenReturn(null);

        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn(BackupProviderNameUtils.ABLESTACK_NAS);

        VolumeVO volume = mock(VolumeVO.class);
        when(volumeDao.findByInstance(vmId)).thenReturn(Collections.singletonList(volume));
        when(volumeDao.findIncludingRemovedByInstanceAndType(vmId, null)).thenReturn(Collections.singletonList(volume));

        BackupProvider detachedProvider = mock(BackupProvider.class);
        when(detachedProvider.supportsDetachedRestoreOrchestration()).thenReturn(true);
        when(detachedProvider.startRestoreVMFromBackup(vm, backup, false, null)).thenReturn(true);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        when(backupOfferingDao.findByIdIncludingRemoved(offeringId)).thenReturn(offering);
        doReturn(detachedProvider).when(backupManager).getBackupProvider(BackupProviderNameUtils.ABLESTACK_NAS);
        when(virtualMachineManager.stateTransitTo(any(), any(), any())).thenReturn(true);
        when(volumeApiService.stateTransitTo(any(), any())).thenReturn(true);
        doNothing().when(backupManager).validateBackupForZone(any());

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            when(ActionEventUtils.onStartedActionEvent(anyLong(), anyLong(), anyString(), anyString(), anyLong(),
                    anyString(), eq(true), eq(0))).thenReturn(1L);

            assertTrue(backupManager.restoreBackup(backupId, false, null));

            verify(detachedProvider).startRestoreVMFromBackup(vm, backup, false, null);
            verify(detachedProvider, never()).restoreVMFromBackup(vm, backup, false, null);
            verify(backupManager, never()).importRestoredVM(anyLong(), anyLong(), anyLong(), anyLong(), anyString(),
                    any(), any(), any());
        }
    }

    @Test
    public void testRestoreBackupBackupNotFound() {
        Long backupId = 1L;

        when(backupDao.findById(backupId)).thenReturn(null);

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.restoreBackup(backupId, false, null));

        assertEquals("Backup " + backupId + " does not exist", exception.getMessage());
        verify(backupDao, times(1)).findById(backupId);
        verify(vmInstanceDao, never()).findByIdIncludingRemoved(any());
    }

    @Test
    public void testRestoreBackupBackupNotBackedUp() {
        Long backupId = 1L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getStatus()).thenReturn(Backup.Status.BackingUp);

        when(backupDao.findById(backupId)).thenReturn(backup);

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.restoreBackup(backupId, false, null));

        assertEquals("Backup should be in BackedUp state", exception.getMessage());
        verify(backupDao, times(1)).findById(backupId);
        verify(vmInstanceDao, never()).findByIdIncludingRemoved(any());
    }

    @Test
    public void testRestoreBackupVmExpunging() {
        Long backupId = 1L;
        Long vmId = 2L;
        Long zoneId = 3L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getZoneId()).thenReturn(zoneId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getState()).thenReturn(VirtualMachine.State.Expunging);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        doNothing().when(backupManager).validateBackupForZone(any());

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.restoreBackup(backupId, false, null));

        assertEquals("The Instance from which the backup was taken could not be found.", exception.getMessage());
        verify(backupDao, times(1)).findById(backupId);
        verify(vmInstanceDao, times(1)).findByIdIncludingRemoved(vmId);
    }

    @Test
    public void testAblestackRestoreRejectsRemovedOriginalVmBeforeProviderInvocation() {
        BackupVO backup = mock(BackupVO.class);
        when(backup.getVmId()).thenReturn(2L);
        when(backup.getBackupOfferingId()).thenReturn(3L);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backupDao.findById(1L)).thenReturn(backup);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getRemoved()).thenReturn(new Date());
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        doNothing().when(backupManager).validateBackupForZone(any());
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(backupOfferingDao.findByIdIncludingRemoved(3L)).thenReturn(offering);
        for (String provider : List.of("ablestack-nas", "ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            when(offering.getProvider()).thenReturn(provider);
            CloudRuntimeException failure = Assert.assertThrows(CloudRuntimeException.class,
                    () -> backupManager.restoreBackup(1L, false, null));
            assertTrue(failure.getMessage().contains("original Instance has been expunged"));
        }
        verify(backupManager, never()).getBackupProvider(anyString());
    }

    @Test
    public void testAblestackResponseSeparatesOriginalVmAndRetainedBackupAvailability() {
        BackupVO backup = new BackupVO();
        backup.setVmId(2L);
        backup.setBackupOfferingId(3L);
        backup.setStatus(Backup.Status.BackedUp);
        backup.setDetails(new HashMap<>());
        backup.setBackedUpVolumes("[]");
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmInstanceDao.findByIdIncludingRemoved(2L)).thenReturn(vm);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(backupOfferingDao.findByIdIncludingRemoved(3L)).thenReturn(offering);
        for (String provider : List.of("ablestack-nas", "ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            when(offering.getProvider()).thenReturn(provider);
            when(vm.getRemoved()).thenReturn(new Date());
            BackupResponse removed = backupManager.createBackupResponse(backup, false);
            assertFalse(removed.getVmRestoreAvailable());
            assertNull(ReflectionTestUtils.getField(removed, "restoreAvailable"));
            when(vm.getRemoved()).thenReturn(null);
            when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
            assertTrue(backupManager.createBackupResponse(backup, false).getVmRestoreAvailable());
            when(vm.getState()).thenReturn(VirtualMachine.State.Destroyed);
            assertTrue(backupManager.createBackupResponse(backup, false).getVmRestoreAvailable());
        }
        when(offering.getProvider()).thenReturn("nas");
        assertNull(backupManager.createBackupResponse(backup, false).getVmRestoreAvailable());
    }

    @Test
    public void testAblestackRetainedVolumeRestoreUsesTargetStorageWithoutSourceVolume() {
        VMInstanceVO target = mock(VMInstanceVO.class);
        when(target.getId()).thenReturn(2L);
        when(target.getHostId()).thenReturn(7L);
        VolumeVO root = mock(VolumeVO.class);
        when(root.getPoolId()).thenReturn(8L);
        when(volumeDao.findIncludingRemovedByInstanceAndType(2L, Volume.Type.ROOT)).thenReturn(List.of(root));
        StoragePoolVO targetPool = mock(StoragePoolVO.class);
        when(primaryDataStoreDao.findById(8L)).thenReturn(targetPool);
        HostVO targetHost = mock(HostVO.class);
        when(hostDao.findById(7L)).thenReturn(targetHost);
        Pair<HostVO, StoragePoolVO> result = ReflectionTestUtils.invokeMethod(backupManager,
                "getAblestackRetainedVolumeRestoreTarget", target);
        assertEquals(targetHost, result.first());
        assertEquals(targetPool, result.second());
        verify(volumeDao, never()).findByUuidIncludingRemoved(anyString());
    }

    @Test
    public void testRestoreBackupVmNotStopped() {
        Long backupId = 1L;
        Long vmId = 2L;
        Long zoneId = 3L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getZoneId()).thenReturn(zoneId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getRemoved()).thenReturn(null);

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        doNothing().when(backupManager).validateBackupForZone(any());

        CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                () -> backupManager.restoreBackup(backupId, false, null));

        assertEquals("Existing Instance should be stopped before being restored from Backup", exception.getMessage());
        verify(backupDao, times(1)).findById(backupId);
        verify(vmInstanceDao, times(1)).findByIdIncludingRemoved(vmId);
    }

    @Test
    public void testRestoreBackupVolumeMismatch() {
        Long backupId = 1L;
        Long vmId = 2L;
        Long zoneId = 3L;

        BackupVO backup = mock(BackupVO.class);
        when(backup.getVmId()).thenReturn(vmId);
        when(backup.getZoneId()).thenReturn(zoneId);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getBackedUpVolumes()).thenReturn(Collections.emptyList());

        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(vmId);
        when(vm.getState()).thenReturn(VirtualMachine.State.Destroyed);
        when(vm.getRemoved()).thenReturn(null);
        when(vm.getBackupVolumeList()).thenReturn(Collections.emptyList());

        VolumeVO volume = mock(VolumeVO.class);
        when(volumeDao.findByInstance(vmId)).thenReturn(Collections.singletonList(volume));

        when(backupDao.findById(backupId)).thenReturn(backup);
        when(vmInstanceDao.findByIdIncludingRemoved(vmId)).thenReturn(vm);
        doNothing().when(backupManager).validateBackupForZone(any());
        doReturn(new BackupOfferingVO()).when(backupOfferingDao).findByIdIncludingRemoved(Mockito.anyLong());
        doReturn(backupProvider).when(backupManager).getBackupProvider(Mockito.nullable(String.class));

        try (MockedStatic<ActionEventUtils> utils = Mockito.mockStatic(ActionEventUtils.class)) {
            Mockito.when(ActionEventUtils.onStartedActionEvent(Mockito.anyLong(), Mockito.anyLong(),
                    Mockito.anyString(), Mockito.anyString(), Mockito.anyLong(), Mockito.anyString(),
                    Mockito.eq(true), Mockito.eq(0))).thenReturn(1L);
            CloudRuntimeException exception = Assert.assertThrows(CloudRuntimeException.class,
                    () -> backupManager.restoreBackup(backupId, false, null));

            assertEquals("Unable to restore Instance with the current Backup as the Backup has different number of disks to the Instance", exception.getMessage());
        }
        verify(backupDao, times(1)).findById(backupId);
        verify(vmInstanceDao, times(1)).findByIdIncludingRemoved(vmId);
        verify(volumeDao, times(1)).findByInstance(vmId);
    }

    @Test
    public void getBackupOfferingDomainsTestOfferingNotFound() {
        Long offeringId = 1L;
        when(backupOfferingDao.findById(offeringId)).thenReturn(null);

        InvalidParameterValueException exception = Assert.assertThrows(InvalidParameterValueException.class,
                () -> backupManager.getBackupOfferingDomains(offeringId));
        assertEquals("Unable to find backup offering for id: " + offeringId, exception.getMessage());
    }

    @Test
    public void getBackupOfferingDomainsTestReturnsDomains() {
        Long offeringId = 1L;
        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.findById(offeringId)).thenReturn(offering);
        when(backupOfferingDetailsDao.findDomainIds(offeringId)).thenReturn(List.of(10L, 20L));

        List<Long> result = backupManager.getBackupOfferingDomains(offeringId);

        assertEquals(2, result.size());
        assertTrue(result.contains(10L));
        assertTrue(result.contains(20L));
    }

    @Test
    public void testUpdateBackupOfferingThrowsWhenDomainIdInvalid() {
        Long id = 1234L;
        UpdateBackupOfferingCmd cmd = Mockito.spy(UpdateBackupOfferingCmd.class);
        when(cmd.getId()).thenReturn(id);
        when(cmd.getDomainIds()).thenReturn(List.of(99L));

        when(domainDao.findById(99L)).thenReturn(null);

        InvalidParameterValueException exception = Assert.assertThrows(InvalidParameterValueException.class,
                () -> backupManager.updateBackupOffering(cmd));
        assertEquals("Please specify a valid domain id", exception.getMessage());
    }

    @Test
    public void testUpdateBackupOfferingPersistsDomainDetailsWhenProvided() {
        Long id = 1234L;
        Long domainId = 11L;
        UpdateBackupOfferingCmd cmd = Mockito.spy(UpdateBackupOfferingCmd.class);
        when(cmd.getId()).thenReturn(id);
        when(cmd.getDomainIds()).thenReturn(List.of(domainId));

        DomainVO domain = Mockito.mock(DomainVO.class);
        when(domainDao.findById(domainId)).thenReturn(domain);

        when(domainHelper.filterChildSubDomains(List.of(domainId))).thenReturn(new ArrayList<>(List.of(domainId)));
        when(backupOfferingDetailsDao.findDomainIds(id)).thenReturn(new ArrayList<>());

        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        BackupOfferingVO offeringUpdate = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.findById(id)).thenReturn(offering);
        when(backupOfferingDao.createForUpdate(id)).thenReturn(offeringUpdate);
        when(backupOfferingDao.update(id, offeringUpdate)).thenReturn(true);

        BackupOffering updated = backupManager.updateBackupOffering(cmd);

        verify(backupOfferingDetailsDao, times(1)).updateBackupOfferingDomainIdsDetail(id, List.of(domainId));
    }

    @Test
    public void testListBackupOfferingsWithDomainFilteringIncludesGlobalOfferings() {
        Long requestedDomainId = 3L;

        ListBackupOfferingsCmd cmd =
            Mockito.mock(ListBackupOfferingsCmd.class);
        when(cmd.getOfferingId()).thenReturn(null);
        when(cmd.getDomainId()).thenReturn(requestedDomainId);
        when(cmd.getStartIndex()).thenReturn(0L);
        when(cmd.getPageSizeVal()).thenReturn(20L);

        BackupOfferingVO globalOffering = createMockOffering(1L, "Global Offering");
        BackupOfferingVO domainOffering = createMockOffering(2L, "Domain Offering");

        List<BackupOfferingVO> allOfferings = List.of(globalOffering, domainOffering);

        SearchBuilder<BackupOfferingVO> sb = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupOfferingVO> sc = Mockito.mock(SearchCriteria.class);
        BackupOfferingVO entityMock = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.createSearchBuilder()).thenReturn(sb);
        when(sb.entity()).thenReturn(entityMock);
        when(sb.and(Mockito.anyString(), Mockito.any(), Mockito.any(SearchCriteria.Op.class))).thenReturn(sb);
        when(sb.create()).thenReturn(sc);
        when(backupOfferingDao.searchAndCount(Mockito.any(), Mockito.any()))
            .thenReturn(new Pair<>(allOfferings, allOfferings.size()));

        when(backupOfferingDetailsDao.findDomainIds(1L)).thenReturn(Collections.emptyList());
        when(backupOfferingDetailsDao.findDomainIds(2L)).thenReturn(List.of(2L));

        Account account = Mockito.mock(Account.class);
        when(account.getType()).thenReturn(Account.Type.NORMAL);

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            CallContext contextMock = Mockito.mock(CallContext.class);
            mockedCallContext.when(CallContext::current).thenReturn(contextMock);
            when(contextMock.getCallingAccount()).thenReturn(account);

            Pair<List<BackupOffering>, Integer> result = backupManager.listBackupOfferings(cmd);

            assertEquals(1, result.first().size());
            assertEquals("Global Offering", result.first().get(0).getName());
        }
    }

    @Test
    public void testListBackupOfferingsWithDomainFilteringIncludesDirectDomainMapping() {
        Long requestedDomainId = 3L;

        ListBackupOfferingsCmd cmd =
            Mockito.mock(ListBackupOfferingsCmd.class);
        when(cmd.getOfferingId()).thenReturn(null);
        when(cmd.getDomainId()).thenReturn(requestedDomainId);
        when(cmd.getStartIndex()).thenReturn(0L);
        when(cmd.getPageSizeVal()).thenReturn(20L);

        BackupOfferingVO directDomainOffering = createMockOffering(1L, "Direct Domain Offering");
        BackupOfferingVO otherDomainOffering = createMockOffering(2L, "Other Domain Offering");

        List<BackupOfferingVO> allOfferings = List.of(directDomainOffering, otherDomainOffering);

        SearchBuilder<BackupOfferingVO> sb = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupOfferingVO> sc = Mockito.mock(SearchCriteria.class);
        BackupOfferingVO entityMock = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.createSearchBuilder()).thenReturn(sb);
        when(sb.entity()).thenReturn(entityMock);
        when(sb.and(Mockito.anyString(), Mockito.any(), Mockito.any(SearchCriteria.Op.class))).thenReturn(sb);
        when(sb.create()).thenReturn(sc);
        when(backupOfferingDao.searchAndCount(Mockito.any(), Mockito.any()))
            .thenReturn(new Pair<>(allOfferings, allOfferings.size()));

        when(backupOfferingDetailsDao.findDomainIds(1L)).thenReturn(List.of(requestedDomainId));
        when(backupOfferingDetailsDao.findDomainIds(2L)).thenReturn(List.of(5L));

        Account account = Mockito.mock(Account.class);
        when(account.getType()).thenReturn(Account.Type.NORMAL);

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            CallContext contextMock = Mockito.mock(CallContext.class);
            mockedCallContext.when(CallContext::current).thenReturn(contextMock);
            when(contextMock.getCallingAccount()).thenReturn(account);

            Pair<List<BackupOffering>, Integer> result = backupManager.listBackupOfferings(cmd);

            assertEquals(1, result.first().size());
            assertEquals("Direct Domain Offering", result.first().get(0).getName());
        }
    }

    @Test
    public void testListBackupOfferingsWithDomainFilteringIncludesParentDomainOfferings() {
        Long parentDomainId = 1L;
        Long childDomainId = 3L;

        ListBackupOfferingsCmd cmd =
            Mockito.mock(ListBackupOfferingsCmd.class);
        when(cmd.getOfferingId()).thenReturn(null);
        when(cmd.getDomainId()).thenReturn(childDomainId);
        when(cmd.getStartIndex()).thenReturn(0L);
        when(cmd.getPageSizeVal()).thenReturn(20L);

        BackupOfferingVO parentDomainOffering = createMockOffering(1L, "Parent Domain Offering");
        BackupOfferingVO siblingDomainOffering = createMockOffering(2L, "Sibling Domain Offering");

        List<BackupOfferingVO> allOfferings = List.of(parentDomainOffering, siblingDomainOffering);

        SearchBuilder<BackupOfferingVO> sb = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupOfferingVO> sc = Mockito.mock(SearchCriteria.class);
        BackupOfferingVO entityMock = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.createSearchBuilder()).thenReturn(sb);
        when(sb.entity()).thenReturn(entityMock);
        when(sb.and(Mockito.anyString(), Mockito.any(), Mockito.any(SearchCriteria.Op.class))).thenReturn(sb);
        when(sb.create()).thenReturn(sc);
        when(backupOfferingDao.searchAndCount(Mockito.any(), Mockito.any()))
            .thenReturn(new Pair<>(allOfferings, allOfferings.size()));

        when(backupOfferingDetailsDao.findDomainIds(1L)).thenReturn(List.of(parentDomainId));
        when(backupOfferingDetailsDao.findDomainIds(2L)).thenReturn(List.of(4L));

        when(domainDao.isChildDomain(parentDomainId, childDomainId)).thenReturn(true);
        when(domainDao.isChildDomain(4L, childDomainId)).thenReturn(false);

        Account account = Mockito.mock(Account.class);
        when(account.getType()).thenReturn(Account.Type.NORMAL);

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            CallContext contextMock = Mockito.mock(CallContext.class);
            mockedCallContext.when(CallContext::current).thenReturn(contextMock);
            when(contextMock.getCallingAccount()).thenReturn(account);

            Pair<List<BackupOffering>, Integer> result = backupManager.listBackupOfferings(cmd);

            assertEquals(1, result.first().size());
            assertEquals("Parent Domain Offering", result.first().get(0).getName());
        }
    }

    @Test
    public void testListBackupOfferingsWithDomainFilteringExcludesSiblingDomainOfferings() {
        Long requestedDomainId = 3L;
        Long siblingDomainId = 4L;

        ListBackupOfferingsCmd cmd =
            Mockito.mock(ListBackupOfferingsCmd.class);
        when(cmd.getOfferingId()).thenReturn(null);
        when(cmd.getDomainId()).thenReturn(requestedDomainId);
        when(cmd.getStartIndex()).thenReturn(0L);
        when(cmd.getPageSizeVal()).thenReturn(20L);

        BackupOfferingVO siblingOffering = createMockOffering(1L, "Sibling Domain Offering");
        List<BackupOfferingVO> allOfferings = List.of(siblingOffering);

        SearchBuilder<BackupOfferingVO> sb = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupOfferingVO> sc = Mockito.mock(SearchCriteria.class);
        BackupOfferingVO entityMock = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.createSearchBuilder()).thenReturn(sb);
        when(sb.entity()).thenReturn(entityMock);
        when(sb.and(Mockito.anyString(), Mockito.any(), Mockito.any(SearchCriteria.Op.class))).thenReturn(sb);
        when(sb.create()).thenReturn(sc);
        when(backupOfferingDao.searchAndCount(Mockito.any(), Mockito.any()))
            .thenReturn(new Pair<>(allOfferings, allOfferings.size()));

        when(backupOfferingDetailsDao.findDomainIds(1L)).thenReturn(List.of(siblingDomainId));
        when(domainDao.isChildDomain(siblingDomainId, requestedDomainId)).thenReturn(false);

        Account account = Mockito.mock(Account.class);
        when(account.getType()).thenReturn(Account.Type.NORMAL);

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            CallContext contextMock = Mockito.mock(CallContext.class);
            mockedCallContext.when(CallContext::current).thenReturn(contextMock);
            when(contextMock.getCallingAccount()).thenReturn(account);

            Pair<List<BackupOffering>, Integer> result = backupManager.listBackupOfferings(cmd);

            assertEquals(0, result.first().size());
        }
    }

    @Test
    public void testListBackupOfferingsWithDomainFilteringMultipleDomainMappings() {
        Long requestedDomainId = 5L;
        Long parentDomainId1 = 1L;
        Long parentDomainId2 = 2L;
        Long unrelatedDomainId = 8L;

        ListBackupOfferingsCmd cmd =
            Mockito.mock(ListBackupOfferingsCmd.class);
        when(cmd.getOfferingId()).thenReturn(null);
        when(cmd.getDomainId()).thenReturn(requestedDomainId);
        when(cmd.getStartIndex()).thenReturn(0L);
        when(cmd.getPageSizeVal()).thenReturn(20L);

        BackupOfferingVO multiDomainOffering = createMockOffering(1L, "Multi-Domain Offering");
        List<BackupOfferingVO> allOfferings = List.of(multiDomainOffering);

        SearchBuilder<BackupOfferingVO> sb = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupOfferingVO> sc = Mockito.mock(SearchCriteria.class);
        BackupOfferingVO entityMock = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.createSearchBuilder()).thenReturn(sb);
        when(sb.entity()).thenReturn(entityMock);
        when(sb.and(Mockito.anyString(), Mockito.any(), Mockito.any(SearchCriteria.Op.class))).thenReturn(sb);
        when(sb.create()).thenReturn(sc);
        when(backupOfferingDao.searchAndCount(Mockito.any(), Mockito.any()))
            .thenReturn(new Pair<>(allOfferings, allOfferings.size()));

        when(backupOfferingDetailsDao.findDomainIds(1L))
            .thenReturn(List.of(parentDomainId1, unrelatedDomainId, parentDomainId2));

        when(domainDao.isChildDomain(parentDomainId1, requestedDomainId)).thenReturn(false);
        when(domainDao.isChildDomain(unrelatedDomainId, requestedDomainId)).thenReturn(false);
        when(domainDao.isChildDomain(parentDomainId2, requestedDomainId)).thenReturn(true);

        Account account = Mockito.mock(Account.class);
        when(account.getType()).thenReturn(Account.Type.NORMAL);

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            CallContext contextMock = Mockito.mock(CallContext.class);
            mockedCallContext.when(CallContext::current).thenReturn(contextMock);
            when(contextMock.getCallingAccount()).thenReturn(account);

            Pair<List<BackupOffering>, Integer> result = backupManager.listBackupOfferings(cmd);

            assertEquals(1, result.first().size());
            assertEquals("Multi-Domain Offering", result.first().get(0).getName());
        }
    }

    @Test
    public void testListBackupOfferingsNormalUserDefaultsToDomainFiltering() {
        Long userDomainId = 7L;

        ListBackupOfferingsCmd cmd =
            Mockito.mock(ListBackupOfferingsCmd.class);
        when(cmd.getOfferingId()).thenReturn(null);
        when(cmd.getDomainId()).thenReturn(null); // User didn't pass domain filter
        when(cmd.getStartIndex()).thenReturn(0L);
        when(cmd.getPageSizeVal()).thenReturn(20L);

        BackupOfferingVO globalOffering = createMockOffering(1L, "Global Offering");
        BackupOfferingVO userDomainOffering = createMockOffering(2L, "User Domain Offering");
        BackupOfferingVO otherDomainOffering = createMockOffering(3L, "Other Domain Offering");

        List<BackupOfferingVO> allOfferings = List.of(globalOffering, userDomainOffering, otherDomainOffering);

        SearchBuilder<BackupOfferingVO> sb = Mockito.mock(SearchBuilder.class);
        SearchCriteria<BackupOfferingVO> sc = Mockito.mock(SearchCriteria.class);
        BackupOfferingVO entityMock = Mockito.mock(BackupOfferingVO.class);
        when(backupOfferingDao.createSearchBuilder()).thenReturn(sb);
        when(sb.entity()).thenReturn(entityMock);
        when(sb.and(Mockito.anyString(), Mockito.any(), Mockito.any(SearchCriteria.Op.class))).thenReturn(sb);
        when(sb.create()).thenReturn(sc);
        when(backupOfferingDao.searchAndCount(Mockito.any(), Mockito.any()))
            .thenReturn(new Pair<>(allOfferings, allOfferings.size()));

        when(backupOfferingDetailsDao.findDomainIds(1L)).thenReturn(Collections.emptyList()); // Global
        when(backupOfferingDetailsDao.findDomainIds(2L)).thenReturn(List.of(userDomainId)); // User's domain
        when(backupOfferingDetailsDao.findDomainIds(3L)).thenReturn(List.of(99L)); // Other domain

        when(domainDao.isChildDomain(99L, userDomainId)).thenReturn(false);

        Account account = Mockito.mock(Account.class);
        when(account.getType()).thenReturn(Account.Type.NORMAL);
        when(account.getDomainId()).thenReturn(userDomainId);

        try (MockedStatic<CallContext> mockedCallContext = Mockito.mockStatic(CallContext.class)) {
            CallContext contextMock = Mockito.mock(CallContext.class);
            mockedCallContext.when(CallContext::current).thenReturn(contextMock);
            when(contextMock.getCallingAccount()).thenReturn(account);

            Pair<List<BackupOffering>, Integer> result = backupManager.listBackupOfferings(cmd);

            assertEquals(2, result.first().size());
            assertTrue(result.first().stream().anyMatch(o -> o.getName().equals("Global Offering")));
            assertTrue(result.first().stream().anyMatch(o -> o.getName().equals("User Domain Offering")));
        }
    }

    private BackupOfferingVO createMockOffering(Long id, String name) {
        BackupOfferingVO offering = Mockito.mock(BackupOfferingVO.class);
        when(offering.getId()).thenReturn(id);
        when(offering.getName()).thenReturn(name);
        return offering;
    }

    @Test
    public void testCloneBackupOfferingUsesProvidedDomainIds() {
        Long sourceOfferingId = 1L;
        Long zoneId = 10L;
        Long savedOfferingId = 2L;
        String externalId = UUID.randomUUID().toString();
        List<Long> providedDomainIds = List.of(11L);

        // command
        CloneBackupOfferingCmd cmd = Mockito.mock(CloneBackupOfferingCmd.class);
        when(cmd.getSourceOfferingId()).thenReturn(sourceOfferingId);
        when(cmd.getName()).thenReturn("Cloned Offering");
        when(cmd.getDescription()).thenReturn(null);
        when(cmd.getExternalId()).thenReturn(null);
        when(cmd.getUserDrivenBackups()).thenReturn(null);
        when(cmd.getZoneId()).thenReturn(null);
        when(cmd.getDomainIds()).thenReturn(providedDomainIds);

        // source offering
        BackupOfferingVO sourceOffering = Mockito.mock(BackupOfferingVO.class);
        when(sourceOffering.getZoneId()).thenReturn(zoneId);
        when(sourceOffering.getExternalId()).thenReturn(externalId);
        when(sourceOffering.getProvider()).thenReturn("testbackupprovider");
        when(sourceOffering.getDescription()).thenReturn("src desc");
        when(sourceOffering.isUserDrivenBackupAllowed()).thenReturn(true);
        when(sourceOffering.getName()).thenReturn("Source Offering");

        when(backupOfferingDao.findById(sourceOfferingId)).thenReturn(sourceOffering);
        when(backupOfferingDao.findByName(cmd.getName(), zoneId)).thenReturn(null);

        BackupOfferingVO savedOffering = Mockito.mock(BackupOfferingVO.class);
        when(savedOffering.getId()).thenReturn(savedOfferingId);
        when(backupOfferingDao.persist(any(BackupOfferingVO.class))).thenReturn(savedOffering);

        DomainVO domain = Mockito.mock(DomainVO.class);
        when(domainDao.findById(11L)).thenReturn(domain);

        overrideBackupFrameworkConfigValue();

        BackupOffering result = backupManager.cloneBackupOffering(cmd);

        assertEquals(savedOffering, result);

        ArgumentCaptor<List> captor = ArgumentCaptor.forClass(List.class);
        verify(backupOfferingDetailsDao, times(1)).saveDetails(captor.capture());
        List<BackupOfferingDetailsVO> savedDetails = captor.getValue();
        assertEquals(1, savedDetails.size());
        assertEquals(String.valueOf(11L), savedDetails.get(0).getValue());
    }

    @Test
    public void testCloneBackupOfferingInheritsDomainIdsFromSource() {
        Long sourceOfferingId = 3L;
        Long zoneId = 20L;
        Long savedOfferingId = 4L;
        List<Long> sourceDomainIds = List.of(21L, 22L);

        CloneBackupOfferingCmd cmd = Mockito.mock(CloneBackupOfferingCmd.class);
        when(cmd.getSourceOfferingId()).thenReturn(sourceOfferingId);
        when(cmd.getName()).thenReturn("Cloned Inherit Offering");
        when(cmd.getDescription()).thenReturn(null);
        when(cmd.getExternalId()).thenReturn(null);
        when(cmd.getUserDrivenBackups()).thenReturn(null);
        when(cmd.getZoneId()).thenReturn(null);
        // Simulate resolver having provided the source offering domains (the real cmd#getDomainIds() would do this)
        when(cmd.getDomainIds()).thenReturn(sourceDomainIds);

        BackupOfferingVO sourceOffering = Mockito.mock(BackupOfferingVO.class);
        when(sourceOffering.getZoneId()).thenReturn(zoneId);
        when(sourceOffering.getExternalId()).thenReturn("ext-src-2");
        when(sourceOffering.getProvider()).thenReturn("testbackupprovider");
        when(sourceOffering.getDescription()).thenReturn("src desc 2");
        when(sourceOffering.isUserDrivenBackupAllowed()).thenReturn(false);
        when(sourceOffering.getName()).thenReturn("Source Offering 2");

        when(backupOfferingDao.findById(sourceOfferingId)).thenReturn(sourceOffering);
        when(backupOfferingDao.findByName(cmd.getName(), zoneId)).thenReturn(null);

        BackupOfferingVO savedOffering = Mockito.mock(BackupOfferingVO.class);
        when(savedOffering.getId()).thenReturn(savedOfferingId);
        when(backupOfferingDao.persist(any(BackupOfferingVO.class))).thenReturn(savedOffering);

        // domain handling
        DomainVO domain21 = Mockito.mock(DomainVO.class);
        DomainVO domain22 = Mockito.mock(DomainVO.class);
        when(domainDao.findById(21L)).thenReturn(domain21);
        when(domainDao.findById(22L)).thenReturn(domain22);
        when(domainHelper.filterChildSubDomains(sourceDomainIds)).thenReturn(new ArrayList<>(sourceDomainIds));

        overrideBackupFrameworkConfigValue();

        BackupOffering result = backupManager.cloneBackupOffering(cmd);
        assertEquals(savedOffering, result);

        ArgumentCaptor<List> captor = ArgumentCaptor.forClass(List.class);
        verify(backupOfferingDetailsDao, times(1)).saveDetails(captor.capture());
        List<BackupOfferingDetailsVO> savedDetails = captor.getValue();
        assertEquals(2, savedDetails.size());
        List<String> values = new ArrayList<>();
        for (BackupOfferingDetailsVO d : savedDetails) {
            values.add(d.getValue());
        }
        assertTrue(values.contains(String.valueOf(21L)));
        assertTrue(values.contains(String.valueOf(22L)));
    }

    @Test (expected = CloudRuntimeException.class)
    public void createBackupOfferingTestOfferingAlreadyExists() {
        long zoneId = 1L;
        String offeringName = "name";

        doNothing().when(backupManager).validateBackupForZone(zoneId);
        doReturn(backupOfferingVOMock).when(backupOfferingDao).findByName(offeringName, zoneId);
        CreateBackupOfferingCmd cmd = Mockito.mock(CreateBackupOfferingCmd.class);
        doReturn(zoneId).when(cmd).getZoneId();
        doReturn(offeringName).when(cmd).getName();

        backupManager.createBackupOffering(cmd);

        verify(backupManager).validateBackupForZone(zoneId);
    }

    @Test (expected = InvalidParameterValueException.class)
    public void createBackupOfferingTestInvalidDomainId() {
        long zoneId = 1L;
        String offeringName = "name";
        long domainId = 3L;

        doNothing().when(backupManager).validateBackupForZone(zoneId);
        doReturn(null).when(backupOfferingDao).findByName(offeringName, zoneId);
        CreateBackupOfferingCmd cmd = Mockito.mock(CreateBackupOfferingCmd.class);
        doReturn(zoneId).when(cmd).getZoneId();
        doReturn(offeringName).when(cmd).getName();
        doReturn(List.of(domainId)).when(cmd).getDomainIds();
        doReturn(null).when(domainDao).findById(domainId);

        backupManager.createBackupOffering(cmd);

        verify(backupManager).validateBackupForZone(zoneId);
    }

    @Test (expected = InvalidParameterValueException.class)
    public void createBackupOfferingTestInvalidBackupProvider() {
        long zoneId = 1L;
        String offeringName = "name";

        doNothing().when(backupManager).validateBackupForZone(zoneId);
        doReturn(null).when(backupOfferingDao).findByName(offeringName, zoneId);
        CreateBackupOfferingCmd cmd = Mockito.mock(CreateBackupOfferingCmd.class);
        doReturn(zoneId).when(cmd).getZoneId();
        doReturn(offeringName).when(cmd).getName();
        doReturn(List.of(backupProvider)).when(backupManager).getBackupProvidersForZone(zoneId);
        doReturn("dummy").when(backupProvider).getName();

        backupManager.createBackupOffering(cmd);

        verify(backupManager).validateBackupForZone(zoneId);
    }

    @Test (expected = CloudRuntimeException.class)
    public void createBackupOfferingTestInvalidProviderOffering() {
        long zoneId = 1L;
        String offeringName = "name";

        doNothing().when(backupManager).validateBackupForZone(zoneId);
        doReturn(null).when(backupOfferingDao).findByName(offeringName, zoneId);
        CreateBackupOfferingCmd cmd = Mockito.mock(CreateBackupOfferingCmd.class);
        doReturn(zoneId).when(cmd).getZoneId();
        doReturn(offeringName).when(cmd).getName();
        doReturn(List.of(backupProvider)).when(backupManager).getBackupProvidersForZone(zoneId);
        doReturn("kboss").when(backupProvider).getName();
        doReturn(false).when(backupProvider).isValidProviderOffering(zoneId, null);

        backupManager.createBackupOffering(cmd);

        verify(backupManager).validateBackupForZone(zoneId);
    }

    @Test
    public void createBackupOfferingTestAddsDetails() {
        long zoneId = 1L;
        String offeringName = "name";
        long domainId = 3L;

        doNothing().when(backupManager).validateBackupForZone(zoneId);
        doReturn(null).when(backupOfferingDao).findByName(offeringName, zoneId);
        CreateBackupOfferingCmd cmd = Mockito.mock(CreateBackupOfferingCmd.class);
        doReturn(zoneId).when(cmd).getZoneId();
        doReturn(List.of(domainId)).when(cmd).getDomainIds();
        doReturn(domainVOMock).when(domainDao).findById(domainId);
        doReturn(offeringName).when(cmd).getName();
        doReturn(List.of(backupProvider)).when(backupManager).getBackupProvidersForZone(zoneId);
        doReturn(backupOfferingVOMock).when(backupOfferingDao).persist(any());
        doReturn("kboss").when(backupProvider).getName();
        doReturn(true).when(backupProvider).isValidProviderOffering(zoneId, null);
        doReturn(true).when(cmd).isCompress();
        doReturn(true).when(cmd).isValidate();
        doReturn(true).when(cmd).isAllowExtractFile();
        doReturn(true).when(cmd).isAllowQuickRestore();
        doReturn(3).when(cmd).getBackupChainSize();
        doReturn(Backup.CompressionLibrary.zlib).when(cmd).getCompressionLibrary();
        doReturn("execute_command").when(cmd).getValidationSteps();

        backupManager.createBackupOffering(cmd);

        verify(backupManager).validateBackupForZone(zoneId);
        verify(backupOfferingDao).persist(any());
        ArrayList<String> detailsToBeSaved = new ArrayList<>(List.of(ApiConstants.DOMAIN_ID, ApiConstants.COMPRESS, ApiConstants.VALIDATE, ApiConstants.ALLOW_EXTRACT_FILE,
                ApiConstants.ALLOW_QUICK_RESTORE, ApiConstants.BACKUP_CHAIN_SIZE, ApiConstants.COMPRESSION_LIBRARY, ApiConstants.VALIDATION_STEPS));
        verify(backupOfferingDetailsDao).saveDetails(ArgumentMatchers.argThat( detailList -> {
            if (CollectionUtils.isEmpty(detailList) || detailList.size() < 8) {
                return false;
            }
            for (BackupOfferingDetailsVO detailsVO : detailList) {
                detailsToBeSaved.removeIf(detailName -> detailsVO.getName().equals(detailName));
            }

            return detailsToBeSaved.isEmpty();
        }));
    }

    @Test
    public void createBackupOfferingTestAddsNoDetails() {
        long zoneId = 1L;
        String offeringName = "name";

        doNothing().when(backupManager).validateBackupForZone(zoneId);
        doReturn(null).when(backupOfferingDao).findByName(offeringName, zoneId);
        CreateBackupOfferingCmd cmd = Mockito.mock(CreateBackupOfferingCmd.class);
        doReturn(zoneId).when(cmd).getZoneId();
        doReturn(offeringName).when(cmd).getName();
        doReturn(List.of(backupProvider)).when(backupManager).getBackupProvidersForZone(zoneId);
        doReturn(backupOfferingVOMock).when(backupOfferingDao).persist(any());
        doReturn("kboss").when(backupProvider).getName();
        doReturn(true).when(backupProvider).isValidProviderOffering(zoneId, null);
        doReturn(false).when(cmd).isCompress();
        doReturn(false).when(cmd).isValidate();
        doReturn(false).when(cmd).isAllowExtractFile();
        doReturn(false).when(cmd).isAllowQuickRestore();
        doReturn(null).when(cmd).getBackupChainSize();
        doReturn(null).when(cmd).getCompressionLibrary();
        doReturn(null).when(cmd).getValidationSteps();

        backupManager.createBackupOffering(cmd);

        verify(backupManager).validateBackupForZone(zoneId);
        verify(backupOfferingDao).persist(any());
        verify(backupOfferingDetailsDao, never()).saveDetails(any());
    }
    private BackupVO recoveryBackup(boolean canceled) {
        BackupVO backup = new BackupVO();
        backup.setStatus(Backup.Status.Error);
        backup.setHostId(42L);
        Map<String, String> details = new HashMap<>();
        details.put(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "WAITING");
        details.put(AblestackBackupFrameworkUtils.BACKUP_FULL_RETRY_STATE_DETAIL, "WAITING");
        if (canceled) details.put(AblestackBackupFrameworkUtils.BACKUP_CANCEL_REQUESTED_DETAIL, "true");
        backup.setDetails(details);
        when(backupProvider.getName()).thenReturn("ablestack-nas");
        when(backupDao.findById(backup.getId())).thenReturn(backup);
        return backup;
    }

    @Test
    public void testRecoveryRetainsJobEvidenceWhileAbortOrCleanupUnconfirmed() {
        BackupVO backup = recoveryBackup(false);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        verify(backupProvider).cleanupCanceledBackup(vm, backup);
        verifyNoRecoverySubmission(vm, backup);
        verify(backupDetailsDao, never()).addDetail(anyLong(), eq(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL), eq("COMPLETED"), eq(false));
    }

    private void verifyNoRecoverySubmission(VMInstanceVO vm, BackupVO backup) {
        verify(backupProvider, never()).retryFailedBackupAsFull(eq(vm), eq(backup), any());
        Mockito.verifyNoInteractions(agentManager);
    }

    @Test
    public void testRecoveryCannotStartFullWhenJobRecordCleanupFails() throws Exception {
        BackupVO backup = recoveryBackup(false);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(backupProvider.cleanupCanceledBackup(vm, backup)).thenReturn(true);
        when(agentManager.send(eq(42L), any(AblestackBackupJobCleanupCommand.class)))
                .thenAnswer(call -> new com.cloud.agent.api.Answer(call.getArgument(1), false, "Worker not stopped"));
        assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        verify(backupProvider, never()).retryFailedBackupAsFull(eq(vm), eq(backup), any());
        verify(backupDetailsDao).addDetail(backup.getId(), AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "ARTIFACTS_REMOVED", false);
    }

    @Test
    public void testCanceledBackupDoesNotStartFullAfterCleanup() throws Exception {
        BackupVO backup = recoveryBackup(true);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(backupProvider.cleanupCanceledBackup(vm, backup)).thenReturn(true);
        when(agentManager.send(eq(42L), any(AblestackBackupJobCleanupCommand.class)))
                .thenAnswer(call -> new com.cloud.agent.api.Answer(call.getArgument(1), true, "Stopped and cleaned"));
        assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        assertEquals(Backup.Status.Canceled, backup.getStatus());
        verify(backupProvider, never()).retryFailedBackupAsFull(eq(vm), eq(backup), any());
    }

    @Test
    public void testRecoveryCleanupStateIsNotOverwrittenByStatusUpdate() throws Exception {
        for (String providerName : List.of("ablestack-nas", "ablestack-veeam", "ablestack-commvault", "ablestack-netbackup")) {
            for (String cleanupState : List.of("WAITING", "ARTIFACTS_REMOVED")) {
                for (boolean canceled : new boolean[] {false, true}) {
                    assertRecoveryPersistsCompletedCleanup(providerName, cleanupState, canceled);
                }
            }
        }
    }

    private void assertRecoveryPersistsCompletedCleanup(String providerName, String cleanupState, boolean canceled) throws Exception {
        BackupVO backup = recoveryBackup(canceled);
        backup.getDetails().put(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, cleanupState);
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL, "true");
        Map<String, String> persistedDetails = new HashMap<>(backup.getDetails());
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(backupProvider.getName()).thenReturn(providerName);
        when(backupProvider.cleanupCanceledBackup(vm, backup)).thenReturn(true);
        when(agentManager.send(eq(42L), any(AblestackBackupJobCleanupCommand.class)))
                .thenAnswer(call -> new com.cloud.agent.api.Answer(call.getArgument(1), true, "Stopped and cleaned"));
        Mockito.doAnswer(call -> {
            persistedDetails.put(call.getArgument(1), call.getArgument(2));
            return null;
        }).when(backupDetailsDao).addDetail(eq(backup.getId()), anyString(), anyString(), eq(false));
        Mockito.doAnswer(call -> {
            ((BackupVO) call.getArgument(0)).setDetails(new HashMap<>(persistedDetails));
            return null;
        }).when(backupDao).loadDetails(backup);
        Mockito.doAnswer(call -> {
            // BackupDaoImpl.update saves the object's details after updating its status.
            persistedDetails.clear();
            persistedDetails.putAll(((BackupVO) call.getArgument(1)).getDetails());
            return true;
        }).when(backupDao).update(eq(backup.getId()), eq(backup));

        assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        assertEquals(providerName + "/" + cleanupState + "/" + canceled, "COMPLETED",
                persistedDetails.get(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL));
        assertEquals(canceled ? Backup.Status.Canceled : Backup.Status.Failed, backup.getStatus());
        assertEquals("true", persistedDetails.get(AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL));
        if (canceled) {
            assertEquals("Backup canceled; termination and cleanup confirmed",
                    persistedDetails.get(AblestackBackupFrameworkUtils.BACKUP_CANCELLATION_DETAIL));
        }
        // Completed cleanup must not query missing worker records or delete artifacts again.
        Mockito.clearInvocations(backupProvider, agentManager);
        if (canceled) {
            assertFalse(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        } else {
            assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        }
        verify(backupProvider, never()).cleanupCanceledBackup(any(), any());
        Mockito.verifyNoInteractions(agentManager);
    }

    @Test
    public void testRecoveryDoesNotChangeOtherBackupProviders() {
        BackupVO backup = new BackupVO();
        backup.setDetails(Collections.singletonMap(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "WAITING"));
        assertFalse(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, mock(VMInstanceVO.class)));
        verify(backupProvider, never()).cleanupCanceledBackup(any(), any());
    }

    @Test
    public void testRecoveryAbortStillActiveWaitsAcrossFourAblestackProviders() {
        BackupVO backup = recoveryBackup(true);
        backup.setStatus(Backup.Status.BackingUp);
        backup.getDetails().remove(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL);
        backup.getDetails().remove(AblestackBackupFrameworkUtils.BACKUP_FULL_RETRY_STATE_DETAIL);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        for (String name : List.of("ablestack-nas", "ablestack-veeam", "ablestack-commvault", "ablestack-netbackup")) {
            when(backupProvider.getName()).thenReturn(name);
            assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
            assertEquals(Backup.Status.BackingUp, backup.getStatus());
        }
        verify(backupProvider, times(4)).cancelBackup(vm, backup);
        verify(backupProvider, never()).cleanupCanceledBackup(vm, backup);
        verifyNoRecoverySubmission(vm, backup);
    }

    @Test
    public void testRecoveryFullSubmissionIsDeferredUntilHealthyAndAttemptedOnce() {
        BackupVO backup = recoveryBackup(false);
        backup.getDetails().put(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "COMPLETED");
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getHostId()).thenReturn(77L);
        com.cloud.host.HostVO host = mock(com.cloud.host.HostVO.class);
        when(hostDao.findById(77L)).thenReturn(host);
        when(host.getStatus()).thenReturn(com.cloud.host.Status.Down, com.cloud.host.Status.Up);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        Mockito.doAnswer(call -> {
            backup.getDetails().put(call.getArgument(1), call.getArgument(2));
            return null;
        }).when(backupDetailsDao).addDetail(eq(backup.getId()), anyString(), anyString(), eq(false));
        when(backupProvider.retryFailedBackupAsFull(eq(vm), eq(backup), any())).thenReturn(true);
        assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        verify(backupProvider, never()).retryFailedBackupAsFull(eq(vm), eq(backup), any());
        assertTrue(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        assertFalse(backupManager.reconcileAblestackBackupRecovery(backupProvider, backup, vm));
        verify(backupProvider, times(1)).retryFailedBackupAsFull(eq(vm), eq(backup), any());
    }

    @Test
    public void testRecoveryHistoryDoesNotEvictValidRetentionChains() {
        BackupVO valid = new BackupVO();
        valid.setStatus(Backup.Status.BackedUp);
        valid.setDate(new Date());
        valid.setDetails(Collections.emptyMap());
        BackupVO failed = new BackupVO();
        failed.setStatus(Backup.Status.Failed);
        failed.setDate(new Date());
        failed.setDetails(Collections.singletonMap(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "COMPLETED"));
        BackupVO pending = new BackupVO();
        pending.setStatus(Backup.Status.Error);
        pending.setDate(new Date());
        pending.setDetails(Collections.singletonMap(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "WAITING"));
        List<List<BackupVO>> chains = ReflectionTestUtils.invokeMethod(backupManager, "getBackupChainsForSchedule", List.of(valid, failed, pending));
        assertEquals(1, chains.size());
        assertEquals(Collections.singletonList(valid), chains.get(0));
    }

    private BackupVO offlineFull(long id, Backup.Status status) {
        BackupVO backup = new BackupVO();
        ReflectionTestUtils.setField(backup, "id", id);
        ReflectionTestUtils.setField(backup, "uuid", "offline-full-" + id); backup.setVmId(1L); backup.setZoneId(1L);
        backup.setBackupOfferingId(1L); backup.setBackupScheduleId(10L);
        backup.setDate(new Date(id)); backup.setType("FULL"); backup.setStatus(status);
        backup.setDetails(new HashMap<>());
        when(backupDetailsDao.findDetail(id, AblestackSharedRawBackup.BACKUP_KEY))
                .thenReturn(new BackupDetailVO(id, AblestackSharedRawBackup.BACKUP_KEY, "{}", false));
        return backup;
    }

    @Test public void offlineFullRetentionKeepsTwoEvenWhenGlobalIncrementalIsEnabled() throws Exception {
        Object previous = ReflectionTestUtils.getField(BackupManager.KvmIncrementalBackup, "_value");
        ReflectionTestUtils.setField(BackupManager.KvmIncrementalBackup, "_value", Boolean.TRUE);
        try (MockedStatic<ActionEventUtils> events = Mockito.mockStatic(ActionEventUtils.class)) {
            assertTrue(BackupManager.KvmIncrementalBackup.value());
            BackupVO oldest = offlineFull(1, Backup.Status.BackedUp);
            BackupVO second = offlineFull(2, Backup.Status.BackedUp);
            BackupVO third = offlineFull(3, Backup.Status.BackedUp);
            when(backupScheduleDao.findById(10L)).thenReturn(backupScheduleVOMock);
            when(backupScheduleVOMock.getMaxBackups()).thenReturn(2);
            when(backupDao.listBySchedule(10L)).thenReturn(List.of(third, oldest, second));
            doReturn(true).when(backupManager).deleteBackup(1L, false);
            backupManager.deleteOldestBackupFromScheduleIfRequired(1L, 10L);
            verify(backupManager).deleteBackup(1L, false);
            verify(backupManager, never()).deleteBackup(2L, false);
            verify(backupManager, never()).deleteBackup(3L, false);
        } finally { ReflectionTestUtils.setField(BackupManager.KvmIncrementalBackup, "_value", previous); }
    }

    @Test public void offlineReplacementDoesNotEvictUsableBackupsBeforeSuccess() throws Exception {
        for (Backup.Status state : List.of(Backup.Status.BackingUp, Backup.Status.Failed, Backup.Status.Canceled)) {
            Mockito.reset(backupDetailsDao);
            BackupVO first = offlineFull(1, Backup.Status.BackedUp);
            BackupVO second = offlineFull(2, Backup.Status.BackedUp);
            BackupVO replacement = offlineFull(3, state);
            when(backupScheduleDao.findById(10L)).thenReturn(backupScheduleVOMock);
            when(backupScheduleVOMock.getMaxBackups()).thenReturn(2);
            when(backupDao.listBySchedule(10L)).thenReturn(List.of(first, second, replacement));
            backupManager.deleteOldestBackupFromScheduleIfRequired(1L, 10L);
        }
        verify(backupManager, never()).deleteBackup(anyLong(), eq(false));
    }

    @Test public void offlineRetentionRunsAfterAsynchronousCompletionAndRetriesDeferredExpiration() throws Exception {
        BackupVO backup = offlineFull(3, Backup.Status.BackedUp);
        when(backupDao.findById(3L)).thenReturn(backup);
        when(backupDetailsDao.findDetails(AblestackSharedRawBackup.RETENTION_PENDING, "true", false))
                .thenReturn(List.of(new BackupDetailVO(3L, AblestackSharedRawBackup.RETENTION_PENDING, "true", false)));
        when(backupOfferingDao.findByIdIncludingRemoved(1L)).thenReturn(backupOfferingVOMock);
        when(backupOfferingVOMock.getProvider()).thenReturn("ablestack-netbackup");
        BackupProvider provider = mock(BackupProvider.class); when(provider.getName()).thenReturn("ablestack-netbackup");
        DataCenter zone = mock(DataCenter.class); when(zone.getId()).thenReturn(1L);
        when(backupScheduleDao.findById(10L)).thenReturn(backupScheduleVOMock);
        when(backupScheduleVOMock.getMaxBackups()).thenReturn(2);
        BackupVO oldest = offlineFull(1, Backup.Status.Restoring);
        BackupVO second = offlineFull(2, Backup.Status.BackedUp);
        when(backupDao.listBySchedule(10L)).thenReturn(List.of(oldest, second, backup));
        doReturn(false).when(backupManager).deleteBackup(1L, false);
        BackupManagerImpl.BackupSyncTask task = backupManager.new BackupSyncTask(backupManager);
        task.reconcileAblestackOfflineRetention(provider, zone);
        verify(backupDetailsDao, never()).removeDetail(3L, AblestackSharedRawBackup.RETENTION_PENDING);
        when(backupDao.listBySchedule(10L)).thenReturn(List.of(second, backup));
        task.reconcileAblestackOfflineRetention(provider, zone);
        verify(backupDetailsDao).removeDetail(3L, AblestackSharedRawBackup.RETENTION_PENDING);
    }

}
