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

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDao;
import org.apache.cloudstack.backup.dao.BackupScheduleDao;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.impl.ConfigDepotImpl;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import com.cloud.host.HostVO;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.Storage;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.vm.snapshot.dao.VMSnapshotDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.utils.Pair;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doThrow;

public class AblestackVeeamBackupModeTest {
    private final AblestackVeeamBackupProvider provider = new AblestackVeeamBackupProvider();
    private final BackupDao backups = mock(BackupDao.class);
    private final BackupOfferingDao offerings = mock(BackupOfferingDao.class);
    private final BackupScheduleDao schedules = mock(BackupScheduleDao.class);
    private final BackupDetailsDao details = mock(BackupDetailsDao.class);
    private final BackupDeletionService deletion = mock(BackupDeletionService.class);
    private final VolumeDao volumes = mock(VolumeDao.class);
    private final PrimaryDataStoreDao pools = mock(PrimaryDataStoreDao.class);
    private final HostDao hosts = mock(HostDao.class);
    private final DataStoreManager stores = mock(DataStoreManager.class);
    private final ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
    private final ThirdPartyBackupVolumeService jobs = mock(ThirdPartyBackupVolumeService.class);
    private final BackupManager manager = mock(BackupManager.class);
    private final ConfigDepotImpl depot = mock(ConfigDepotImpl.class);
    private final VMInstanceVO vm = mock(VMInstanceVO.class);
    private final VolumeVO root = mock(VolumeVO.class);
    private final StoragePoolVO pool = mock(StoragePoolVO.class);
    private final PrimaryDataStoreTO poolTo = mock(PrimaryDataStoreTO.class);
    private final HostVO host = mock(HostVO.class);
    private final BackupVolumeAllocationService allocation = mock(BackupVolumeAllocationService.class);
    private ConfigDepotImpl originalDepot;
    private Backup createdBackup;

    @Before public void setup() {
        originalDepot = (ConfigDepotImpl) ReflectionTestUtils.getField(BackupManager.KvmIncrementalBackup, "s_depot");
        ConfigKey.init(depot);
        ReflectionTestUtils.setField(provider, "backupDao", backups);
        ReflectionTestUtils.setField(provider, "backupOfferingDao", offerings);
        ReflectionTestUtils.setField(provider, "backupScheduleDao", schedules);
        ReflectionTestUtils.setField(provider, "backupDetailsDao", details);
        ReflectionTestUtils.setField(provider, "backupDeletionService", deletion);
        BackupOfferingVO offering = mock(BackupOfferingVO.class);
        when(offering.getProvider()).thenReturn(AblestackVeeamBackupProvider.PROVIDER_NAME);
        when(offerings.findById(0L)).thenReturn(offering);
        ReflectionTestUtils.setField(provider, "backupVolumeAllocationService", allocation);
        ReflectionTestUtils.setField(provider, "volumeDao", volumes);
        ReflectionTestUtils.setField(provider, "primaryDataStoreDao", pools);
        ReflectionTestUtils.setField(provider, "hostDao", hosts);
        ReflectionTestUtils.setField(provider, "dataStoreMgr", stores);
        ReflectionTestUtils.setField(provider, "thirdPartyBackupStagingService", staging);
        ReflectionTestUtils.setField(provider, "thirdPartyBackupVolumeService", jobs);
        ReflectionTestUtils.setField(provider, "backupManager", manager);
        ReflectionTestUtils.setField(provider, "diskOfferingDao", mock(DiskOfferingDao.class));
        ReflectionTestUtils.setField(provider, "vmSnapshotDao", mock(VMSnapshotDao.class));
        when(vm.getId()).thenReturn(10L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getHostId()).thenReturn(30L);
        when(vm.getLastHostId()).thenReturn(null);
        when(vm.getInstanceName()).thenReturn("i-2-10-VM");
        when(vm.getDataCenterId()).thenReturn(1L);
        when(vm.getBackupOfferingId()).thenReturn(2L);
        when(root.getUuid()).thenReturn("root-volume");
        when(root.getVolumeType()).thenReturn(Volume.Type.ROOT);
        when(root.getState()).thenReturn(Volume.State.Ready);
        when(root.getPoolId()).thenReturn(20L);
        when(root.getDeviceId()).thenReturn(0L);
        when(root.getSize()).thenReturn(10L << 30);
        when(root.getPath()).thenReturn("root-volume");
        when(volumes.findByInstance(10L)).thenAnswer(call -> new ArrayList<>(List.of(root)));
        when(volumes.getInstanceRootVolume(10L)).thenReturn(root);
        when(pools.findById(20L)).thenReturn(pool);
        when(pool.getId()).thenReturn(20L);
        when(pool.getClusterId()).thenReturn(40L);
        when(pool.getPath()).thenReturn("/mnt/primary");
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(poolTo.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        DataStore store = mock(DataStore.class);
        when(stores.getDataStore(20L, DataStoreRole.Primary)).thenReturn(store);
        when(store.getTO()).thenReturn(poolTo);
        when(hosts.findById(30L)).thenReturn(host);
        when(host.getId()).thenReturn(30L);
        when(host.getStatus()).thenReturn(Status.Up);
        when(host.getHypervisorType()).thenReturn(HypervisorType.KVM);
        when(host.getName()).thenReturn("host-test");
        when(staging.getStageRootPath("ablestack-veeam")).thenReturn("/mnt/staging/ablestack-veeam");
        when(staging.getAvailableBytes(eq(host), any())).thenReturn(Long.MAX_VALUE);
        when(staging.prepareBackupStart(eq(host), any())).thenReturn(Long.MAX_VALUE);
        when(manager.getBackupNameFromVM(vm)).thenReturn("backup-test");
        when(backups.persist(any(BackupVO.class))).thenAnswer(call -> call.getArgument(0));
        when(depot.getConfigStringValue("kvm.incremental.backup", ConfigKey.Scope.Cluster, 40L)).thenReturn("false");
        when(depot.getConfigStringValue("kvm.backup.chain.size", ConfigKey.Scope.Global, null)).thenReturn("8");
    }

    @After public void restoreConfigurationDepot() { ConfigKey.init(originalDepot); }

    @Test public void sourceOutageRejectsBeforeRegistrationReleasesTheLeaseAndAllowsRecovery() {
        ThirdPartyBackupVolumeService.Lease lease = mock(ThirdPartyBackupVolumeService.Lease.class);
        when(jobs.acquireLifecycle(10L)).thenReturn(lease);
        CloudRuntimeException unavailable = new CloudRuntimeException("BACKUP_START_DEFERRED: Source I/O error");
        doThrow(unavailable).doThrow(unavailable).doThrow(unavailable).doNothing().when(staging)
                .validateBackupSources(eq(host), any(), any());
        for (int attempt = 0; attempt < 3; attempt++) {
            assertTrue(assertThrows(CloudRuntimeException.class, () -> provider.takeBackup(vm, false, null, "source-policy"))
                    .getMessage().contains("BACKUP_START_DEFERRED"));
        }
        verify(backups, never()).persist(any(BackupVO.class));
        verify(jobs, never()).persistBackupPlan(any());
        verify(lease, times(3)).close();
        assertTrue(provider.takeBackup(vm, false, null, "source-policy").first());
        verify(backups).persist(any(BackupVO.class));
        verify(lease, times(4)).close();
    }

    @Test public void missingNfsRejectsBeforeAnyPointOrSourceProbeIsCreated() {
        when(staging.prepareBackupStart(eq(host), any())).thenThrow(new CloudRuntimeException("NFS unavailable"));
        for (int attempt = 0; attempt < 3; attempt++) {
            assertThrows(CloudRuntimeException.class, () -> provider.takeBackup(vm, false, null, "source-policy"));
        }
        verify(backups, never()).persist(any(BackupVO.class));
        verify(staging, never()).validateBackupSources(eq(host), any(), any());
    }

    @Test public void disconnectedHostRejectsBeforeRegistration() {
        when(host.getStatus()).thenReturn(Status.Disconnected);
        assertThrows(CloudRuntimeException.class, () -> provider.takeBackup(vm, false, null, "source-policy"));
        verify(backups, never()).persist(any(BackupVO.class));
    }

    @Test public void dispatchUncertaintyRetainsTheRegisteredAttempt() {
        doThrow(new CloudRuntimeException("Agent response timed out")).when(jobs).dispatchBackup(any(BackupVO.class), eq(host), any(), any());
        assertTrue(provider.takeBackup(vm, false, null, "source-policy").first());
        verify(backups).persist(any(BackupVO.class));
        verify(jobs).recordBackupStartUnconfirmed(any(BackupVO.class), eq("Agent response timed out"));
        verify(backups, never()).remove(any(Long.class));
    }

    @Test public void disabledIncrementalDispatchesStandaloneQcow2FullWithoutReadingHistory() {
        AblestackVeeamTakeBackupCommand command = start(false);
        assertFull(command, ".qcow2");
        verify(backups, never()).listByVmIdAndOffering(1L, 10L, 2L);
    }

    @Test public void disabledIncrementalDispatchesRawRbdFullWithoutAParentSnapshot() {
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        when(poolTo.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        assertFull(start(false), ".raw");
        verify(backups, never()).listByVmIdAndOffering(1L, 10L, 2L);
    }

    @Test public void enabledIncrementalStillStartsWithFullWhenNoParentExists() {
        enabled();
        assertFull(start(false), ".qcow2");
        verify(backups).listByVmIdAndOffering(1L, 10L, 2L);
    }

    @Test public void enabledIncrementalContinuesAHealthyChain() {
        enabled();
        BackupVO parent = parent();
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(parent));
        AblestackVeeamTakeBackupCommand command = start(false);
        assertEquals("INCREMENTAL", command.getBackupType());
        assertEquals("previous-point", command.getParentCheckpointName());
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(command.getVolumeStagingManifest());
        assertEquals(parent.getUuid(), manifest.getParentBackupUuid());
        assertEquals(2, manifest.getVolumes().get(0).chain.size());
    }

    @Test public void legacyVeeamExpiryStartsANewFullInsteadOfDependingOnItsParent() {
        enabled();
        BackupVO parent = parent();
        parent.getDetails().remove("veeam.mold.retention.managed");
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(parent));
        assertFull(start(false), ".qcow2");
    }

    @Test public void syncDoesNotDeleteBackupsBecauseAMoldDeadlineElapsed() {
        BackupVO expired = new BackupVO();
        expired.setStatus(Backup.Status.BackedUp);
        expired.setDetails(new HashMap<>());
        expired.getDetails().put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        expired.getDetails().put("veeam.mold.retention.days", "1");
        expired.getDetails().put("veeam.mold.retention.completed.at", "1");
        expired.getDetails().put("veeam.mold.retention.managed", "true");
        when(backups.listByVmId(1L, 10L)).thenReturn(List.of(expired));

        provider.syncBackups(vm);

        verify(deletion, never()).delete(eq(expired), eq(false), eq(null), any(BackupDeletionService.Cleanup.class));
    }

    @Test public void scheduledFullDoesNotAssignMoldRetentionDays() {
        BackupScheduleVO schedule = veeamSchedule();
        when(schedules.findById(5L)).thenReturn(schedule);
        assertTrue(provider.takeBackup(vm, false, 5L, "source-job").first());
        ArgumentCaptor<BackupVO> registered = ArgumentCaptor.forClass(BackupVO.class);
        verify(backups).persist(registered.capture());
        assertNull(registered.getValue().getDetail("veeam.mold.retention.days"));
        assertEquals(Long.valueOf(5L), registered.getValue().getBackupScheduleId());
    }

    @Test public void scheduledChainRetentionCapturesKeepCountAndChainSizeWithoutDayInputs() {
        when(depot.getConfigStringValue("kvm.incremental.backup", ConfigKey.Scope.Cluster, 40L)).thenReturn("true");
        when(depot.getConfigStringValue("kvm.backup.chain.size", ConfigKey.Scope.Global, null)).thenReturn("7");
        BackupScheduleVO schedule = veeamSchedule();
        schedule.setMaxBackups(2);
        when(schedules.findById(5L)).thenReturn(schedule);

        assertTrue(provider.takeBackup(vm, false, 5L, "source-job").first());
        ArgumentCaptor<BackupVO> registered = ArgumentCaptor.forClass(BackupVO.class);
        verify(backups).persist(registered.capture());
        assertNull(registered.getValue().getDetail("veeam.mold.retention.days"));
        assertEquals("2", registered.getValue().getDetail("veeam.mold.retention.keep.chains"));
        assertEquals("7", registered.getValue().getDetail("veeam.mold.retention.chain.size"));
    }

    @Test public void scheduledIncrementalDoesNotAssignMoldRetentionDays() {
        enabled();
        BackupVO parent = parent();
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(parent));
        when(backups.listBySchedule(5L)).thenReturn(List.of(parent));
        when(schedules.findById(5L)).thenReturn(veeamSchedule());
        assertTrue(provider.takeBackup(vm, false, 5L, "source-job").first());
        ArgumentCaptor<BackupVO> registered = ArgumentCaptor.forClass(BackupVO.class);
        verify(backups).persist(registered.capture());
        assertEquals("INCREMENTAL", registered.getValue().getType());
        assertNull(registered.getValue().getDetail("veeam.mold.retention.days"));
    }

    @Test public void scheduleWithZeroKeepDoesNotPromiseMoldExpiration() {
        BackupScheduleVO schedule = veeamSchedule();
        schedule.setMaxBackups(0);
        when(schedules.findById(5L)).thenReturn(schedule);

        assertTrue(provider.takeBackup(vm, false, 5L, "source-job").first());
        ArgumentCaptor<BackupVO> registered = ArgumentCaptor.forClass(BackupVO.class);
        verify(backups).persist(registered.capture());
        assertNull(registered.getValue().getDetail("veeam.mold.retention.intent"));
        assertNull(registered.getValue().getDetail("veeam.mold.retention.days"));
    }

    @Test public void unscheduledBackupDoesNotPromiseMoldExpiration() {
        assertTrue(provider.takeBackup(vm, false, null, "source-job").first());
        ArgumentCaptor<BackupVO> registered = ArgumentCaptor.forClass(BackupVO.class);
        verify(backups).persist(registered.capture());
        assertNull(registered.getValue().getDetail("veeam.mold.retention.intent"));
        assertNull(registered.getValue().getDetail("veeam.mold.retention.days"));
    }

    private BackupScheduleVO veeamSchedule() {
        BackupScheduleVO schedule = new BackupScheduleVO();
        schedule.setVmId(10L);
        schedule.setMaxBackups(2);
        return schedule;
    }

    @Test public void reachingTheChainLimitStartsANewFullWithoutParentReferences() {
        enabled();
        when(depot.getConfigStringValue("kvm.backup.chain.size", ConfigKey.Scope.Global, null)).thenReturn("1");
        BackupVO parent = parent();
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(parent));
        assertFull(start(false), ".qcow2");
    }

    @Test public void sealedParentStartsANewFullEvenWhenIncrementalIsEnabled() {
        enabled();
        BackupVO parent = parent();
        parent.getDetails().put("veeam.chain.sealed", "true");
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(parent));
        assertFull(start(false), ".qcow2");
    }

    @Test public void fullModeCanReuseThePreviousJobWithoutLinkingItsBackupChain() {
        BackupVO parent = parent();
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(parent));
        AblestackVeeamTakeBackupCommand command = start(true);
        assertFull(command, ".qcow2");
        assertEquals("source-job", createdBackup.getDetails().get(AblestackVeeamBackupProvider.DETAIL_VEEAM_JOB_NAME));
    }

    @Test public void offlineRawStartsIndependentRawFullDespiteEnabledIncremental() {
        enabled();
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(30L);
        when(root.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        when(allocation.requiresOfflineFull(any())).thenReturn(true);
        BackupVO previous = parent();
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(previous));
        assertFull(start(false), ".raw");
    }

    @Test public void stoppedRbdHostJobKeepsTheLastHostInsteadOfSelectingAnotherWorker() {
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(30L);
        when(poolTo.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        assertFull(start(false), ".raw");
        verify(jobs, never()).selectBackupHost(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test public void stoppedQcow2HostJobBacksUpWithoutACurrentVmHost() {
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(30L);
        assertFull(start(false), ".qcow2");
    }

    @Test public void hostlessVmUsesTheRecordedWorkerForItsFirstFull() {
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(jobs.resolveHostPolicyBackupHost(eq(vm), eq("ablestack-veeam"), any(), any(), any())).thenReturn(host);
        assertFull(start(false), ".qcow2");
    }

    @Test public void stoppedIncrementalSourceFailureDoesNotStartAnIndependentFull() {
        enabled();
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(30L);
        BackupVO previous = parent();
        when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(previous));
        doThrow(new CloudRuntimeException("BACKUP_INCREMENTAL_SOURCE_UNCONFIRMED"))
                .when(jobs).validateHostPolicyBackupChain(any(), any(), any(), any(), any());
        assertThrows(CloudRuntimeException.class, () -> provider.takeBackup(vm, false, null, "source-job"));
        verify(backups, never()).persist(any(BackupVO.class));
        verify(jobs, never()).dispatchBackup(any(), any(), any(), any());
    }

    private void enabled() {
        when(depot.getConfigStringValue("kvm.incremental.backup", ConfigKey.Scope.Cluster, 40L)).thenReturn("true");
    }

    @Test public void runningVmUsesIncrementalWithGlobalFalseAndClusterTrue() {
        assertIncrementalWithGlobalDisabled(false);
    }

    @Test public void stoppedVmUsesIncrementalWithGlobalFalseAndClusterTrue() {
        assertIncrementalWithGlobalDisabled(true);
    }

    private void assertIncrementalWithGlobalDisabled(boolean stopped) {
        Object originalGlobal = ReflectionTestUtils.getField(BackupManager.KvmIncrementalBackup, "_value");
        try {
            ReflectionTestUtils.setField(BackupManager.KvmIncrementalBackup, "_value", null);
            when(depot.getConfigStringValue("kvm.incremental.backup", ConfigKey.Scope.Global, null)).thenReturn("false");
            assertFalse(BackupManager.KvmIncrementalBackup.value());
            enabled();
            if (stopped) {
                when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
                when(vm.getHostId()).thenReturn(null);
                when(vm.getLastHostId()).thenReturn(30L);
            }
            BackupVO previous = parent();
            previous.setHostId(30L);
            when(backups.listByVmIdAndOffering(1L, 10L, 2L)).thenReturn(List.of(previous));

            AblestackVeeamTakeBackupCommand command = start(false);

            assertEquals("INCREMENTAL", command.getBackupType());
            assertEquals("previous-point", command.getParentCheckpointName());
            assertEquals(previous.getExternalId(), command.getParentBackupPath());
            ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(command.getVolumeStagingManifest());
            assertEquals(previous.getUuid(), manifest.getParentBackupUuid());
            assertEquals("INCREMENTAL", manifest.getBackupType());
            verify(jobs, times(stopped ? 1 : 0)).validateHostPolicyBackupChain(eq(vm), eq(previous), eq(host), eq("source-job"), any());
        } finally {
            ReflectionTestUtils.setField(BackupManager.KvmIncrementalBackup, "_value", originalGlobal);
        }
    }

    private AblestackVeeamTakeBackupCommand start(boolean mold) {
        Pair<Boolean, Backup> result = mold ? provider.takeBackup(vm, false, null, null) : provider.takeBackup(vm, false, null, "source-job");
        assertTrue(result.first());
        createdBackup = result.second();
        ArgumentCaptor<AblestackVeeamTakeBackupCommand> command = ArgumentCaptor.forClass(AblestackVeeamTakeBackupCommand.class);
        verify(jobs).dispatchBackup(any(BackupVO.class), eq(host), command.capture(), any());
        return command.getValue();
    }

    private void assertFull(AblestackVeeamTakeBackupCommand command, String suffix) {
        assertEquals("FULL", command.getBackupType());
        assertNull(command.getParentCheckpointName());
        assertNull(command.getParentBackupPath());
        assertNull(command.getParentCheckpointXml());
        assertTrue(command.getBackupFiles().get(0).endsWith(suffix));
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(command.getVolumeStagingManifest());
        assertEquals("FULL", manifest.getBackupType());
        assertNull(manifest.getParentBackupUuid());
        assertEquals(1, manifest.getVolumes().get(0).chain.size());
        assertNull(manifest.getVolumes().get(0).chain.get(0).parentCheckpointName);
    }

    private BackupVO parent() {
        BackupVO parent = new BackupVO();
        parent.setDate(new Date());
        parent.setStatus(Backup.Status.BackedUp);
        parent.setType("FULL");
        parent.setExternalId("/mnt/staging/ablestack-veeam/i-2-10-VM/previous-point");
        parent.setDetails(new HashMap<>());
        parent.getDetails().put("ablestack.veeam.job.name", "source-job");
        parent.getDetails().put("veeam.mold.retention.managed", "true");
        parent.getDetails().put("ablestack.veeam.backup.engine", "QCOW2");
        parent.getDetails().put("ablestack.veeam.checkpoint.name", "previous-point");
        parent.getDetails().put("ablestack.veeam.checkpoint.path", parent.getExternalId() + "/checkpoints/previous-point.xml");
        parent.getDetails().put("ablestack.veeam.checkpoint.xml", "<domaincheckpoint><name>previous-point</name></domaincheckpoint>");
        Backup.VolumeInfo info = new Backup.VolumeInfo(root.getUuid(), "root.root-volume.qcow2", Volume.Type.ROOT, root.getSize(), 0L, null, null, null);
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.create("ablestack-veeam", parent.getUuid(), vm.getInstanceName(),
                "previous-point", "FULL", host.getName(), parent.getExternalId(), "QCOW2", List.of(info), null, null);
        manifest.setComplete(true);
        manifest.setMetadata(new ThirdPartyBackupManifest.Artifact());
        manifest.getMetadata().completed = true;
        manifest.getMetadata().jobId = "metadata-job";
        manifest.getMetadata().externalId = "metadata-id";
        for (ThirdPartyBackupManifest.Volume volume : manifest.getVolumes()) {
            for (ThirdPartyBackupManifest.Artifact artifact : volume.chain) {
                artifact.completed = true;
                artifact.jobId = "volume-job";
                artifact.externalId = "volume-id";
            }
        }
        parent.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        return parent;
    }
}
