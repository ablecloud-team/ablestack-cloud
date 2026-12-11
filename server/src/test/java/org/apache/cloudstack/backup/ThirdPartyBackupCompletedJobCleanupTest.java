// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.
package org.apache.cloudstack.backup;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;
import com.cloud.host.HostVO;
import com.cloud.host.dao.HostDao;
import com.cloud.storage.Volume;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.google.gson.Gson;
import org.apache.cloudstack.api.response.BackupStagingInfoResponse;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class ThirdPartyBackupCompletedJobCleanupTest {
    private final Map<String, String> details = new HashMap<>();
    private final Gson gson = new Gson();
    private ThirdPartyBackupVolumeServiceImpl service;
    private BackupVO backup;
    private BackupDao backups;
    private BackupDetailsDao detailDao;
    private AgentManager agent;
    private HostDao hosts;
    private HostVO host;
    private ThirdPartyBackupManifest manifest;
    private ThirdPartyBackupAdmission.Entry admission;

    @Before
    public void setup() throws Exception {
        service = new ThirdPartyBackupVolumeServiceImpl();
        backup = mock(BackupVO.class);
        backups = mock(BackupDao.class);
        detailDao = mock(BackupDetailsDao.class);
        agent = mock(AgentManager.class);
        hosts = mock(HostDao.class);
        host = mock(HostVO.class);
        when(host.getId()).thenReturn(4L);
        when(host.getName()).thenReturn("host-4");
        when(host.getStatus()).thenReturn(com.cloud.host.Status.Up);
        when(hosts.findById(4L)).thenReturn(host);
        when(backup.getId()).thenReturn(1L);
        when(backup.getUuid()).thenReturn("backup-1");
        when(backup.getHostId()).thenReturn(4L);
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(backup.getDetails()).thenReturn(details);
        when(backup.getDetail(anyString())).thenAnswer(call -> details.get(call.getArgument(0)));
        when(backups.findById(1L)).thenReturn(backup);
        when(backups.update(1L, backup)).thenReturn(true);
        doAnswer(call -> {
            when(backup.getStatus()).thenReturn(call.getArgument(0));
            return null;
        }).when(backup).setStatus(any());
        when(detailDao.findDetail(eq(1L), anyString())).thenAnswer(call -> {
            String key = call.getArgument(1);
            return details.containsKey(key) ? new BackupDetailVO(1L, key, details.get(key), false) : null;
        });
        doAnswer(call -> {
            details.put(call.getArgument(1), call.getArgument(2));
            return null;
        }).when(detailDao).addDetail(eq(1L), anyString(), anyString(), eq(false));
        doAnswer(call -> {
            details.remove(call.getArgument(1));
            return null;
        }).when(detailDao).removeDetail(eq(1L), anyString());
        when(agent.send(eq(4L), any(Command.class))).thenAnswer(call -> new Answer(call.getArgument(1), true, "cleaned"));
        ReflectionTestUtils.setField(service, "backupDao", backups);
        ReflectionTestUtils.setField(service, "backupDetailsDao", detailDao);
        ReflectionTestUtils.setField(service, "agentManager", agent);
        ReflectionTestUtils.setField(service, "hostDao", hosts);
        prepare("ablestack-commvault");
    }

    private void prepare(String provider) {
        manifest = ThirdPartyBackupManifest.create(provider, "backup-1", "vm-1", "2026.10.16.12.00.00", "FULL", "host-4",
                "/staging/" + provider + "/vm-1/2026.10.16.12.00.00", "QCOW2",
                Collections.singletonList(new Backup.VolumeInfo("volume-1", "root.qcow2", Volume.Type.ROOT, 1073741824L,
                        0L, null, null, null)), null, null);
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.backupUuid = "backup-1";
        metadata.sourceHost = "host-4";
        metadata.path = "/staging/" + provider + "/vm-1/2026.10.16.12.00.00";
        manifest.setMetadata(metadata);
        manifest.getOwnedArtifacts().forEach(artifact -> {
            artifact.completed = true;
            artifact.jobId = artifact.externalId = "1186";
        });
        manifest.setComplete(true);
        details.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        details.put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "COMPLETED");
        details.put(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY, "COMPLETED");
        details.put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING");
        admission = new ThirdPartyBackupAdmission.Entry();
        admission.jobId = "backup-1";
        admission.hostId = 4L;
        admission.operation = "BACKUP";
        admission.state = "RELEASED";
        details.put(ThirdPartyBackupAdmission.BACKUP_KEY, gson.toJson(admission));
    }

    private String prepareVeeamIncremental() {
        prepare("ablestack-veeam");
        manifest.setBackupType("INCREMENTAL");
        manifest.setParentBackupUuid("full-1");
        ThirdPartyBackupManifest.Artifact full = new ThirdPartyBackupManifest.Artifact();
        full.backupUuid = "full-1";
        full.path = "/staging/ablestack-veeam/vm-1/full.qcow2";
        full.sourceHost = "host-4";
        full.completed = true;
        full.jobId = full.externalId = "full-point";
        manifest.getVolumes().get(0).chain.add(0, full);
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        return full.path;
    }

    private void clean() {
        try (MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "cleanupSuccessfulBackupRecords", backup, host);
        }
    }

    private void cleanFailure() {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "reconcileFailedBackup", backup, host, manifest,
                    mock(ThirdPartyBackupVolumeService.Transfer.class));
        }
    }

    @Test
    public void cleanedNetBackupFailureRetiresItsRecordsBeforeReleasingTheParentDependency() throws Exception {
        prepare("ablestack-netbackup");
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        details.remove(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY);
        details.put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY,
                "{\"version\":2,\"backupUuid\":\"backup-1\",\"readersClosed\":true,\"leaseActive\":false}");
        assertTrue(ThirdPartyBackupVolumeService.needsBackupCleanup(backup));
        assertFalse(ThirdPartyBackupVolumeService.closedFailedNetBackupDependency(backup));
        cleanFailure();
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertFalse(ThirdPartyBackupVolumeService.needsBackupCleanup(backup));
        assertTrue(ThirdPartyBackupVolumeService.closedFailedNetBackupDependency(backup));
        verify(agent).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
        verify(agent, never()).send(eq(4L), any(AblestackVolumeStagingCommand.class));
    }

    @Test
    public void failedRecordCleanupRejectionKeepsTheParentProtectedUntilAConfirmedRetry() throws Exception {
        prepare("ablestack-netbackup");
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        details.remove(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY);
        details.put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY,
                "{\"version\":2,\"backupUuid\":\"backup-1\",\"readersClosed\":true,\"leaseActive\":false}");
        when(agent.send(eq(4L), any(AblestackBackupJobCleanupCommand.class)))
                .thenAnswer(call -> new Answer(call.getArgument(1), false, "Host cleanup not confirmed"))
                .thenAnswer(call -> new Answer(call.getArgument(1), true, "records cleaned"));
        cleanFailure();
        assertEquals("WAITING", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertFalse(ThirdPartyBackupVolumeService.closedFailedNetBackupDependency(backup));
        cleanFailure();
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        assertTrue(ThirdPartyBackupVolumeService.closedFailedNetBackupDependency(backup));
        verify(agent, Mockito.times(2)).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
        verify(agent, never()).send(eq(4L), any(AblestackVolumeStagingCommand.class));
    }

    @Test
    public void completedRecordsAreRemovedForAllThreeProvidersWithoutChangingRecoveryMetadata() throws Exception {
        for (String provider : new String[]{"ablestack-commvault", "ablestack-netbackup", "ablestack-veeam"}) {
            setup();
            prepare(provider);
            details.put("saved.checkpoint.xml", "<domaincheckpoint/>");
            String before = details.get(ThirdPartyBackupManifest.DETAIL_KEY);
            clean();
            assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
            assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
            assertEquals(before, details.get(ThirdPartyBackupManifest.DETAIL_KEY));
            assertEquals("<domaincheckpoint/>", details.get("saved.checkpoint.xml"));
            verify(agent).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
            verify(agent).send(eq(4L), Mockito.<Command>argThat(command -> command instanceof AblestackBackupJobCleanupCommand
                    && !((AblestackBackupJobCleanupCommand) command).isBackupDeleted()));
            verify(agent, never()).send(eq(4L), any(AblestackVolumeStagingCommand.class));
        }
    }

    @Test
    public void physicalFinalizationAndReservationReleaseMustPrecedeDeletion() {
        for (String key : new String[]{ThirdPartyBackupManifest.CLEANUP_STATE_KEY, ThirdPartyBackupManifest.FINALIZATION_STATE_KEY}) {
            details.put(key, "WAITING");
            clean();
            verifyNoInteractions(agent);
            details.put(key, "COMPLETED");
        }
        admission.state = "ADMITTED";
        details.put(ThirdPartyBackupAdmission.BACKUP_KEY, gson.toJson(admission));
        clean();
        verifyNoInteractions(agent);
        admission.state = "RELEASED";
        admission.jobId = "another-backup";
        details.put(ThirdPartyBackupAdmission.BACKUP_KEY, gson.toJson(admission));
        clean();
        verifyNoInteractions(agent);
    }

    @Test
    public void parentCleanupRetainsJobInputsUntilItsCompletion() throws Exception {
        manifest.getCurrentArtifacts().get(0).parentCheckpointName = "parent";
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        details.put(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY, "WAITING");
        clean();
        verifyNoInteractions(agent);
        details.put(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY, "COMPLETED");
        clean();
        verify(agent).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
    }

    @Test
    public void lostCleanupResponseRetriesOnlyRecordDeletion() throws Exception {
        when(agent.send(eq(4L), any(AblestackBackupJobCleanupCommand.class)))
                .thenReturn(null).thenAnswer(call -> new Answer(call.getArgument(1), true, "already cleaned"));
        clean();
        assertEquals("WAITING", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY));
        assertEquals(Backup.Status.BackedUp, backup.getStatus());
        clean();
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.JOB_CLEANUP_DETAILS_KEY));
        verify(agent, Mockito.times(2)).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
        verify(agent, never()).send(eq(4L), any(AblestackVolumeStagingCommand.class));
    }

    @Test
    public void sourceFailureAndOfflineHostAreExcludedFromSuccessfulCleanup() {
        for (Backup.Status status : new Backup.Status[]{Backup.Status.BackingUp, Backup.Status.Failed, Backup.Status.Error, Backup.Status.Canceled}) {
            when(backup.getStatus()).thenReturn(status);
            clean();
            verifyNoInteractions(agent);
        }
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        when(host.getStatus()).thenReturn(com.cloud.host.Status.Down);
        clean();
        assertEquals("WAITING", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void inspectionUsesDurableCompletionEvenAfterFilesAndHostAreGone() {
        when(hosts.findById(4L)).thenReturn(null);
        BackupStagingInfoResponse info = ReflectionTestUtils.invokeMethod(service, "inspectLocked", backup, "BACKUP");
        assertEquals("COMPLETED", info.hoststate);
        assertEquals("COMPLETED", info.step);
        assertEquals(Integer.valueOf(100), info.progress);
        assertEquals("RELEASED", info.reservationstate);
        assertEquals(Long.valueOf(0), info.reservedbytes);
        assertNull(info.hosterror);
        assertNull(info.reservationerror);
        assertEquals(2, info.artifact.size());
        verifyNoInteractions(agent);
    }

    @Test
    public void restartCanResumeRecordCleanupInterruptedInRunningState() throws Exception {
        details.put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "RUNNING");
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "reconcileSuccessfulBackupRecords", 1L);
        }
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        verify(agent).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
    }

    @Test
    public void catalogRefreshPreservesTheCompletedPhysicalCleanupState() {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> true, (artifact, metadata, ticket, expired) -> {
                throw new AssertionError("An available recovery point must not be deleted");
            });
        }
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertTrue(ThirdPartyBackupVolumeService.hasFinalizedBackupStaging(backup));
        verifyNoInteractions(agent);
    }

    @Test
    public void externalCatalogReadsAllowRestoreToAcquireTheVmLifecycleLease() {
        prepare("ablestack-veeam");
        AtomicBoolean held = new AtomicBoolean();
        AtomicInteger queries = new AtomicInteger();
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenAnswer(call -> held.compareAndSet(false, true));
        when(lock.unlock()).thenAnswer(call -> held.compareAndSet(true, false));
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> {
                assertFalse("Read-only Veeam queries must not block restore admission", held.get());
                try (ThirdPartyBackupVolumeService.Lease restore = service.acquireLifecycle(backup.getVmId())) {
                    assertTrue(held.get());
                    queries.incrementAndGet();
                }
                return true;
            }, (artifact, metadata, ticket, expired) -> { throw new AssertionError("Available backups must be retained"); });
        }
        assertEquals(2, queries.get());
        assertFalse(held.get());
        assertEquals("AVAILABLE", gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class).state);
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void catalogResponseIsDiscardedWhenRestoreStateChangesDuringTheQuery() {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> {
                details.put(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL, "new-restore");
                details.put(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "COMPLETED");
                return false;
            }, (artifact, metadata, ticket, expired) -> { throw new AssertionError("Restore changed the recorded state"); });
        }
        assertNull(details.get(ThirdPartyBackupManifest.CATALOG_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verify(backup, never()).setStatus(any());
        verifyNoInteractions(agent);
    }

    @Test
    public void catalogResponseCannotOverwriteChangedArtifactReferences() {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> {
                manifest.getMetadata().externalId = "reconciled-point";
                details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
                return false;
            }, (artifact, metadata, ticket, expired) -> { throw new AssertionError("Catalog result belongs to an older manifest"); });
        }
        assertNull(details.get(ThirdPartyBackupManifest.CATALOG_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verify(backup, never()).setStatus(any());
        verifyNoInteractions(agent);
    }

    @Test
    public void olderCatalogResponseCannotReplaceANewerConfirmedQuery() {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        ThirdPartyBackupManifest.Catalog newer = new ThirdPartyBackupManifest.Catalog();
        newer.state = "AVAILABLE";
        newer.attemptedAt = newer.checkedAt = System.currentTimeMillis() + 1000;
        String confirmed = gson.toJson(newer);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> {
                details.put(ThirdPartyBackupManifest.CATALOG_KEY, confirmed);
                return false;
            }, (artifact, metadata, ticket, expired) -> { throw new AssertionError("A newer query confirmed availability"); });
        }
        assertEquals(confirmed, details.get(ThirdPartyBackupManifest.CATALOG_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY));
        verify(backup, never()).setStatus(any());
        verifyNoInteractions(agent);
    }

    @Test
    public void missingMetadataStillBlocksRestoreWhenAnotherCatalogQueryFails() {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertThrows(CloudRuntimeException.class, () -> service.reconcileCatalog(backup, artifact -> {
                if (artifact.path.equals(manifest.getMetadata().path)) { return false; }
                throw new CloudRuntimeException("Catalog query temporarily unavailable");
            }, (artifact, metadata, ticket, expired) -> { throw new AssertionError("Unconfirmed artifacts must be retained"); }));
        }
        ThirdPartyBackupManifest.Catalog catalog = gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class);
        assertEquals("PARTIAL", catalog.state);
        assertEquals(Collections.singletonList(manifest.getMetadata().path), catalog.missing);
        assertEquals("Catalog query temporarily unavailable", catalog.error);
        assertEquals(0, catalog.expiredSince);
        assertEquals(Backup.Status.Failed, backup.getStatus());
        assertEquals("RETAINED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void partialCatalogExpirationRetainsSourceSnapshotsAndRemainingImages() {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> !artifact.path.equals(manifest.getMetadata().path),
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Retained images must not be expired by catalog synchronization"); });
        }
        assertEquals("PARTIAL", gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class).state);
        assertEquals("RETAINED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void confirmedMissingVeeamFullFailsIncrementalWithoutDeletingItsArtifacts() {
        String fullPath = prepareVeeamIncremental();
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> !fullPath.equals(artifact.path),
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam artifacts must be retained"); });
        }
        ThirdPartyBackupManifest.Catalog catalog = gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY),
                ThirdPartyBackupManifest.Catalog.class);
        assertEquals("PARTIAL", catalog.state);
        assertEquals(Collections.singletonList(fullPath), catalog.missing);
        assertEquals(Backup.Status.Failed, backup.getStatus());
        assertEquals("RETAINED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void previouslyExpiredVeeamIncrementalBecomesFailedWhenFullIsMissing() {
        String fullPath = prepareVeeamIncremental();
        when(backup.getStatus()).thenReturn(Backup.Status.Expired);
        details.put("veeam.mold.retention.expired", "true");
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> !fullPath.equals(artifact.path),
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam artifacts must be retained"); });
        }
        ThirdPartyBackupManifest.Catalog catalog = gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY),
                ThirdPartyBackupManifest.Catalog.class);
        assertEquals("PARTIAL", catalog.state);
        assertEquals(Backup.Status.Failed, backup.getStatus());
        assertEquals("RETAINED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void veeamFullExpiresWhenVerifiedJobRetentionElapses() {
        prepare("ablestack-veeam");
        manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 1));
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        details.put("veeam.mold.retention.managed", "true");
        details.put("veeam.mold.retention.completed.at", String.valueOf(System.currentTimeMillis() -
                java.util.concurrent.TimeUnit.DAYS.toMillis(2)));
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> true,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam retains physical artifacts"); });
            assertEquals(Backup.Status.Expired, backup.getStatus());
            assertEquals("true", details.get("veeam.mold.retention.expired"));
            assertEquals("AVAILABLE", gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY),
                    ThirdPartyBackupManifest.Catalog.class).state);
            service.reconcileCatalog(backup, artifact -> true,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam retains physical artifacts"); });
            assertEquals(Backup.Status.Expired, backup.getStatus());
        }
        verifyNoInteractions(agent);
    }

    @Test
    public void veeamGfs2Qcow2FullExpiresWhenVerifiedJobRetentionElapses() {
        assertGfs2FullRetentionElapsed("qcow2", "QCOW2");
    }

    @Test
    public void veeamGfs2RawFullExpiresWhenVerifiedJobRetentionElapses() {
        assertGfs2FullRetentionElapsed("raw", "SHARED_RAW");
    }

    private void assertGfs2FullRetentionElapsed(String format, String engine) {
        prepare("ablestack-veeam");
        ThirdPartyBackupManifest.Volume volume = manifest.getVolumes().get(0);
        volume.engine = engine;
        BackupVolumeAllocation allocation = new BackupVolumeAllocation();
        allocation.volumeUuid = volume.uuid;
        allocation.bytes = volume.provisionedBytes;
        allocation.backend = "GFS2";
        allocation.format = format;
        allocation.intent.putAll(com.cloud.storage.VolumeAllocationPolicy.request(
                "raw".equals(format) ? "off" : "metadata", format, null));
        volume.allocation = allocation;
        manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 1));
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        details.put("veeam.mold.retention.managed", "true");
        details.put("veeam.mold.retention.completed.at", String.valueOf(System.currentTimeMillis() -
                java.util.concurrent.TimeUnit.DAYS.toMillis(2)));
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> true,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam retains physical artifacts"); });
        }
        assertEquals(Backup.Status.Expired, backup.getStatus());
        assertEquals("true", details.get("veeam.mold.retention.expired"));
        assertEquals("AVAILABLE", gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY),
                ThirdPartyBackupManifest.Catalog.class).state);
        verifyNoInteractions(agent);
    }

    @Test
    public void veeamFullRemainsBackedUpBeforeVerifiedJobRetentionElapses() {
        prepare("ablestack-veeam");
        manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 2));
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        details.put("veeam.mold.retention.managed", "true");
        details.put("veeam.mold.retention.completed.at", String.valueOf(System.currentTimeMillis() -
                java.util.concurrent.TimeUnit.DAYS.toMillis(1)));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> true,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam retains physical artifacts"); });
        }
        assertEquals(Backup.Status.BackedUp, backup.getStatus());
        assertNull(details.get("veeam.mold.retention.expired"));
    }

    @Test
    public void veeamIncrementalExpiresWithItsFullRetention() {
        assertVeeamIncrementalExpiresWithItsFullRetention(false);
    }

    @Test
    public void veeamGfs2IncrementalExpiresWithItsFullRetention() {
        assertVeeamIncrementalExpiresWithItsFullRetention(true);
    }

    private void assertVeeamIncrementalExpiresWithItsFullRetention(boolean gfs2) {
        prepareVeeamIncremental();
        when(backup.getVmId()).thenReturn(9L);
        ThirdPartyBackupManifest.Artifact root = manifest.getVolumes().get(0).chain.get(0);
        root.setProviderNumber("retentionDays", 1);
        if (gfs2) {
            ThirdPartyBackupManifest.Volume volume = manifest.getVolumes().get(0);
            BackupVolumeAllocation allocation = new BackupVolumeAllocation();
            allocation.volumeUuid = volume.uuid;
            allocation.bytes = volume.provisionedBytes;
            allocation.backend = "GFS2";
            allocation.format = "qcow2";
            allocation.intent.putAll(com.cloud.storage.VolumeAllocationPolicy.request("metadata", "qcow2", null));
            volume.allocation = allocation;
        }
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        ThirdPartyBackupManifest fullManifest = ThirdPartyBackupManifest.create("ablestack-veeam", "full-1", "vm-1",
                "2026.10.16.11.00.00", "FULL", "host-4", "/staging/ablestack-veeam/vm-1/full", "QCOW2",
                Collections.singletonList(new Backup.VolumeInfo("volume-1", "root.qcow2", Volume.Type.ROOT,
                        1073741824L, 0L, null, null, null)), null, null);
        fullManifest.getVolumes().get(0).chain.set(0, root);
        if (gfs2) {
            fullManifest.getVolumes().get(0).allocation = manifest.getVolumes().get(0).allocation;
        }
        Map<String, String> fullDetails = new HashMap<>();
        fullDetails.put(ThirdPartyBackupManifest.DETAIL_KEY, fullManifest.toJson());
        fullDetails.put("veeam.mold.retention.managed", "true");
        fullDetails.put("veeam.mold.retention.completed.at", String.valueOf(System.currentTimeMillis() -
                java.util.concurrent.TimeUnit.DAYS.toMillis(2)));
        BackupVO full = mock(BackupVO.class);
        when(full.getVmId()).thenReturn(9L);
        when(full.getDetail(anyString())).thenAnswer(call -> fullDetails.get(call.getArgument(0)));
        when(backups.findByUuid("full-1")).thenReturn(full);
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> true,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam retains physical artifacts"); });
        }
        assertEquals(Backup.Status.Expired, backup.getStatus());
        assertEquals("true", details.get("veeam.mold.retention.expired"));
        verifyNoInteractions(agent);
    }

    @Test
    public void confirmedMissingVeeamBackupRemovesOnlyItsMoldRowAfterGrace() throws Exception {
        prepare("ablestack-veeam");
        expiredCatalog(240000, Backup.Status.Expired);
        when(backups.lockRow(1L, true)).thenReturn(backup);
        when(backups.remove(1L)).thenReturn(true);
        ReflectionTestUtils.setField(service, "resourceLimitService", mock(com.cloud.user.ResourceLimitService.class));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Do not re-delete from Veeam"); });
        }
        verify(backups).remove(1L);
        verify(detailDao).removeDetails(1L);
    }

    @Test
    public void missingVeeamFullMayBeRemovedAfterItsDependentIsConfirmedFailed() throws Exception {
        prepare("ablestack-veeam");
        expiredCatalog(240000, Backup.Status.Expired);
        BackupVO child = mock(BackupVO.class);
        when(child.getId()).thenReturn(2L);
        when(child.getStatus()).thenReturn(Backup.Status.BackedUp);
        ThirdPartyBackupManifest.Artifact root = manifest.getCurrentArtifacts().get(0);
        ThirdPartyBackupManifest dependentManifest = ThirdPartyBackupManifest.create("ablestack-veeam", "child-2", "vm-1",
                "2026.10.16.13.00.00", "INCREMENTAL", "host-4", "/staging/ablestack-veeam/vm-1/child", "QCOW2",
                Collections.singletonList(new Backup.VolumeInfo("volume-1", "root.qcow2", Volume.Type.ROOT,
                        1073741824L, 0L, null, null, null)), manifest.toJson(), manifest.getTimestamp());
        ThirdPartyBackupManifest.Catalog childCatalog = new ThirdPartyBackupManifest.Catalog();
        childCatalog.state = "PARTIAL";
        childCatalog.missing.add(root.path);
        Map<String, String> childDetails = new HashMap<>();
        childDetails.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        childDetails.put(ThirdPartyBackupManifest.DETAIL_KEY, dependentManifest.toJson());
        childDetails.put(ThirdPartyBackupManifest.CATALOG_KEY, gson.toJson(childCatalog));
        when(child.getDetail(anyString())).thenAnswer(call -> childDetails.get(call.getArgument(0)));
        when(backups.listByVmId(Mockito.isNull(), Mockito.any())).thenReturn(Collections.singletonList(child));
        when(backups.lockRow(1L, true)).thenReturn(backup);
        when(backups.remove(1L)).thenReturn(true);
        ReflectionTestUtils.setField(service, "resourceLimitService", mock(com.cloud.user.ResourceLimitService.class));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Do not re-delete from Veeam"); });
            verify(backups, never()).remove(1L);
            when(child.getStatus()).thenReturn(Backup.Status.Failed);
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Do not re-delete from Veeam"); });
        }
        verify(backups).remove(1L);
        assertEquals(Backup.Status.Failed, child.getStatus());
    }

    @Test
    public void missingVeeamFullWaitsForUnstartedFailedDependentCleanupBeforeRemovingItsRow() throws Exception {
        prepare("ablestack-veeam");
        expiredCatalog(240000, Backup.Status.Expired);
        BackupVO child = mock(BackupVO.class);
        when(child.getId()).thenReturn(2L);
        when(child.getStatus()).thenReturn(Backup.Status.Failed);
        ThirdPartyBackupManifest dependentManifest = ThirdPartyBackupManifest.create("ablestack-veeam", "child-2", "vm-1",
                "2026.10.16.13.00.00", "INCREMENTAL", "host-4", "/staging/ablestack-veeam/vm-1/child", "QCOW2",
                Collections.singletonList(new Backup.VolumeInfo("volume-1", "root.qcow2", Volume.Type.ROOT,
                        1073741824L, 0L, null, null, null)), manifest.toJson(), manifest.getTimestamp());
        Map<String, String> childDetails = new HashMap<>();
        childDetails.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        childDetails.put(ThirdPartyBackupManifest.DETAIL_KEY, dependentManifest.toJson());
        childDetails.put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "WAITING");
        when(child.getDetail(anyString())).thenAnswer(call -> childDetails.get(call.getArgument(0)));
        when(backups.listByVmId(Mockito.isNull(), Mockito.any())).thenReturn(Collections.singletonList(child));
        when(backups.lockRow(1L, true)).thenReturn(backup);
        when(backups.remove(1L)).thenReturn(true);
        ReflectionTestUtils.setField(service, "resourceLimitService", mock(com.cloud.user.ResourceLimitService.class));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Do not re-delete from Veeam"); });
            verify(backups, never()).remove(1L);
            childDetails.put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "COMPLETED");
            dependentManifest.getCurrentArtifacts().get(0).submissionPending = true;
            childDetails.put(ThirdPartyBackupManifest.DETAIL_KEY, dependentManifest.toJson());
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Do not re-delete from Veeam"); });
            verify(backups, never()).remove(1L);
            dependentManifest.getCurrentArtifacts().get(0).submissionPending = false;
            childDetails.put(ThirdPartyBackupManifest.DETAIL_KEY, dependentManifest.toJson());
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Do not re-delete from Veeam"); });
        }
        verify(backups).remove(1L);
        verify(detailDao).removeDetails(1L);
    }

    @Test
    public void missingVeeamFullRemainsFailedWhenAnotherArtifactQueryFails() {
        String fullPath = prepareVeeamIncremental();
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertThrows(CloudRuntimeException.class, () -> service.reconcileCatalog(backup, artifact -> {
                if (fullPath.equals(artifact.path)) { return false; }
                throw new CloudRuntimeException("Catalog query temporarily unavailable");
            }, (artifact, metadata, ticket, expired) -> { throw new AssertionError("Unconfirmed artifacts must be retained"); }));
        }
        ThirdPartyBackupManifest.Catalog catalog = gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY),
                ThirdPartyBackupManifest.Catalog.class);
        assertEquals("PARTIAL", catalog.state);
        assertEquals(Collections.singletonList(fullPath), catalog.missing);
        assertEquals(Backup.Status.Failed, backup.getStatus());
        assertEquals("RETAINED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void missingVeeamFullAndChildStillFailsIncrementalWithoutExpirationCleanup() {
        prepareVeeamIncremental();
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Veeam artifacts must be retained"); });
        }
        ThirdPartyBackupManifest.Catalog catalog = gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY),
                ThirdPartyBackupManifest.Catalog.class);
        assertEquals("PARTIAL", catalog.state);
        assertTrue(catalog.expiredSince > 0);
        assertEquals(Backup.Status.Failed, backup.getStatus());
        assertEquals("WAITING", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertNull(details.get(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void firstConfirmedAbsenceWaitsForReconfirmationBeforeDeletingSnapshots() {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Absence must be reconfirmed first"); });
        }
        assertEquals("EXPIRED", gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class).state);
        assertEquals(Backup.Status.Expired, backup.getStatus());
        assertEquals("WAITING", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verifyNoInteractions(agent);
    }

    private void expiredCatalog(long ageMillis, Backup.Status status) {
        when(backups.createForUpdate(1L)).thenReturn(backup);
        when(backup.getStatus()).thenReturn(status);
        ThirdPartyBackupManifest.Catalog catalog = new ThirdPartyBackupManifest.Catalog();
        catalog.state = "EXPIRED";
        catalog.expiredSince = System.currentTimeMillis() - ageMillis;
        catalog.missing.addAll(manifest.getOwnedArtifacts().stream().map(artifact -> artifact.path)
                .collect(java.util.stream.Collectors.toList()));
        details.put(ThirdPartyBackupManifest.CATALOG_KEY, gson.toJson(catalog));
        details.put(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, "Previously confirmed expired artifacts");
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        when(staging.getStageRootPath(manifest.getProvider())).thenReturn("/staging/" + manifest.getProvider());
        ReflectionTestUtils.setField(service, "stagingService", staging);
    }

    @Test
    public void legacyCatalogFailureBecomesExpiredWithoutRestartingTheThreeMinuteGrace() {
        expiredCatalog(120000, Backup.Status.Failed);
        String before = details.get(ThirdPartyBackupManifest.CATALOG_KEY);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Three-minute grace is still active"); });
        }
        assertEquals(180000, ThirdPartyBackupManifest.EXPIRATION_CONFIRMATION_MS);
        assertEquals(Backup.Status.Expired, backup.getStatus());
        assertEquals(gson.fromJson(before, ThirdPartyBackupManifest.Catalog.class).expiredSince,
                gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class).expiredSince);
        assertNull(details.get(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY));
        verifyNoInteractions(agent);
    }

    @Test
    public void expiredRecoveryPointIsAutomaticallyRemovedAfterThreeMinutesAndConfirmedCleanup() throws Exception {
        expiredCatalog(240000, Backup.Status.Expired);
        when(backups.lockRow(1L, true)).thenReturn(backup);
        when(backups.remove(1L)).thenReturn(true);
        ReflectionTestUtils.setField(service, "resourceLimitService", mock(com.cloud.user.ResourceLimitService.class));
        AtomicInteger deleted = new AtomicInteger();
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            service.reconcileCatalog(backup, artifact -> false, (artifact, metadata, ticket, expired) -> {
                assertTrue(expired);
                deleted.incrementAndGet();
                return new ThirdPartyBackupVolumeService.DeleteResult(true, null);
            });
        }
        assertEquals(manifest.getOwnedArtifacts().size(), deleted.get());
        verify(backups).remove(1L);
        verify(agent).send(eq(4L), any(AblestackDeleteBackupCommand.class));
        verify(agent).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
        verify(detailDao).removeDetails(1L);
    }

    @Test
    public void explicitDeletionOfExpiredBackupDoesNotWaitForAutomaticGrace() {
        expiredCatalog(1000, Backup.Status.Expired);
        AtomicInteger deleted = new AtomicInteger();
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.delete(backup, (artifact, metadata, ticket, expired) -> {
                assertFalse(expired);
                deleted.incrementAndGet();
                return new ThirdPartyBackupVolumeService.DeleteResult(true, null);
            }));
        }
        assertEquals(manifest.getOwnedArtifacts().size(), deleted.get());
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
    }

    @Test
    public void expirationStillPreservesAnActiveVmBackupAfterTheGracePeriod() {
        expiredCatalog(240000, Backup.Status.Expired);
        BackupVO active = mock(BackupVO.class);
        when(active.getStatus()).thenReturn(Backup.Status.BackingUp);
        when(backups.listByVmId(Mockito.isNull(), Mockito.any())).thenReturn(Collections.singletonList(active));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> false,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Active VM work must defer expiration cleanup"); });
        }
        assertEquals(Backup.Status.Expired, backup.getStatus());
        assertTrue(details.get(ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY).contains("still active"));
        assertNull(details.get(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY));
        verify(backups, never()).remove(1L);
        verifyNoInteractions(agent);
    }

    @Test
    public void anExpiredPointBecomesAvailableAgainOnlyAfterEveryRequiredArtifactIsConfirmed() {
        expiredCatalog(240000, Backup.Status.Expired);
        details.remove(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            service.reconcileCatalog(backup, artifact -> true,
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("Available artifacts must not be removed"); });
        }
        assertEquals(Backup.Status.BackedUp, backup.getStatus());
        assertNull(details.get(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY));
        assertEquals(0, gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class).expiredSince);
        verifyNoInteractions(agent);
    }

    @Test
    public void catalogQueryFailureNeverAuthorizesExpirationCleanupEvenAfterThreeMinutes() {
        expiredCatalog(240000, Backup.Status.Expired);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertThrows(CloudRuntimeException.class, () -> service.reconcileCatalog(backup,
                    artifact -> { throw new CloudRuntimeException("Catalog endpoint unavailable"); },
                    (artifact, metadata, ticket, expired) -> { throw new AssertionError("A failed query cannot confirm expiration"); }));
        }
        ThirdPartyBackupManifest.Catalog catalog = gson.fromJson(details.get(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class);
        assertEquals(Backup.Status.Expired, backup.getStatus());
        assertEquals("Catalog endpoint unavailable", catalog.error);
        assertEquals(0, catalog.expiredSince);
        assertEquals("RETAINED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verify(backups, never()).remove(1L);
        verifyNoInteractions(agent);
    }

    @Test
    public void rbdSnapshotCleanupUsesRecordedDisksAfterStagingAndJobFilesAreRemoved() throws Exception {
        prepare("ablestack-netbackup");
        details.put("netbackup.rbd.disk.paths", "rbd:pool/root,rbd:pool/data");
        details.put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "COMPLETED");
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        when(staging.getStageRootPath(manifest.getProvider())).thenReturn("/staging/" + manifest.getProvider());
        ReflectionTestUtils.setField(service, "stagingService", staging);
        ReflectionTestUtils.invokeMethod(service, "cleanupVolumeArtifacts", backup, manifest);
        verify(agent).send(eq(4L), Mockito.<Command>argThat(command -> command instanceof AblestackDeleteBackupCommand
                && "rbd:pool/root,rbd:pool/data".equals(((AblestackDeleteBackupCommand) command).getDiskPaths())
                && manifest.getTimestamp().equals(((AblestackDeleteBackupCommand) command).getCheckpointName())));
    }

    @Test
    public void recordedFinalizationCanRecoverTheCatalogOnlyNoneState() {
        details.put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "NONE");
        clean();
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
    }

    @Test
    public void deletionAfterRecordRemovalUsesStoredCheckpointInformation() throws Exception {
        details.put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "COMPLETED");
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        when(staging.getStageRootPath(manifest.getProvider())).thenReturn("/staging/" + manifest.getProvider());
        ReflectionTestUtils.setField(service, "stagingService", staging);
        ReflectionTestUtils.invokeMethod(service, "cleanupVolumeArtifacts", backup, manifest);
        verify(agent).send(eq(4L), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "CLEANUP_CHECK".equals(((AblestackVolumeStagingCommand) command).getAction())));
        verify(agent).send(eq(4L), Mockito.<Command>argThat(command -> command instanceof AblestackDeleteBackupCommand
                && manifest.getTimestamp().equals(((AblestackDeleteBackupCommand) command).getCheckpointName())));
        verify(agent, never()).send(eq(4L), any(AblestackBackupJobStatusCommand.class));
        verify(agent, never()).send(eq(4L), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "CLEANUP_FAILED".equals(((AblestackVolumeStagingCommand) command).getAction())));
        org.mockito.InOrder order = Mockito.inOrder(agent);
        order.verify(agent).send(eq(4L), any(AblestackDeleteBackupCommand.class));
        order.verify(agent).send(eq(4L), Mockito.<Command>argThat(command -> command instanceof AblestackBackupJobCleanupCommand
                && ((AblestackBackupJobCleanupCommand) command).isBackupDeleted()));
    }

    @Test
    public void deletionFailureRetainsTheHostReasonAndRetryDoesNotDeleteExternalArtifactsAgain() throws Exception {
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        when(staging.getStageRootPath(manifest.getProvider())).thenReturn("/staging/" + manifest.getProvider());
        ReflectionTestUtils.setField(service, "stagingService", staging);
        when(agent.send(eq(4L), any(AblestackBackupJobCleanupCommand.class)))
                .thenAnswer(call -> new Answer(call.getArgument(1), false, "Host job history helper is unavailable"))
                .thenAnswer(call -> new Answer(call.getArgument(1), true, "already cleaned"));
        ThirdPartyBackupVolumeService.ArtifactCleanup cleanup = mock(ThirdPartyBackupVolumeService.ArtifactCleanup.class);
        when(cleanup.delete(any(), Mockito.anyBoolean(), any(), Mockito.anyBoolean()))
                .thenReturn(new ThirdPartyBackupVolumeService.DeleteResult(true, null));
        CloudRuntimeException failure = assertThrows(CloudRuntimeException.class,
                () -> ReflectionTestUtils.invokeMethod(service, "deleteLocked", 1L, cleanup));
        assertEquals("Host backup job record cleanup remains pending: Host job history helper is unavailable", failure.getMessage());
        assertEquals("WAITING", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals(failure.getMessage(), details.get(ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY));
        assertEquals(Backup.Status.BackedUp, backup.getStatus());
        assertTrue(ReflectionTestUtils.<Boolean>invokeMethod(service, "deleteLocked", 1L, cleanup));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verify(cleanup, Mockito.times(manifest.getOwnedArtifacts().size())).delete(any(), Mockito.anyBoolean(), any(), Mockito.anyBoolean());
    }

    @Test
    public void failedLocalDeletionCannotAuthorizeRecordRemoval() throws Exception {
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        when(staging.getStageRootPath(manifest.getProvider())).thenReturn("/staging/" + manifest.getProvider());
        ReflectionTestUtils.setField(service, "stagingService", staging);
        when(agent.send(eq(4L), any(AblestackDeleteBackupCommand.class)))
                .thenAnswer(call -> new Answer(call.getArgument(1), false, "checkpoint deletion failed"));
        CloudRuntimeException failure = assertThrows(CloudRuntimeException.class,
                () -> ReflectionTestUtils.invokeMethod(service, "cleanupVolumeArtifacts", backup, manifest));
        assertTrue(failure.getMessage().contains("checkpoint deletion failed"));
        verify(agent, never()).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
    }

    @Test
    public void logicalCompletionMustBeCommittedBeforeExecutionRecordsAreRemoved() throws Exception {
        when(backup.getStatus()).thenReturn(Backup.Status.BackingUp);
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        when(staging.getStageRootPath(manifest.getProvider())).thenReturn("/staging/" + manifest.getProvider());
        ReflectionTestUtils.setField(service, "stagingService", staging);
        when(agent.send(eq(4L), any(AblestackVolumeStagingCommand.class))).thenAnswer(call -> new Answer(call.getArgument(1), true,
                "{\"backupUuid\":\"backup-1\",\"stagingCleanupState\":\"COMPLETED\"}"));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "finalizeBackup", backup, host, manifest,
                    mock(ThirdPartyBackupVolumeService.Transfer.class));
        }
        org.mockito.InOrder order = Mockito.inOrder(backups, detailDao, agent);
        order.verify(backups).update(1L, backup);
        order.verify(detailDao).addDetail(1L, ThirdPartyBackupManifest.FINALIZATION_STATE_KEY, "COMPLETED", false);
        order.verify(agent).send(eq(4L), any(AblestackBackupJobCleanupCommand.class));
        assertEquals("COMPLETED", details.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
    }

    @Test
    public void aCleanedFailureRemainsInspectableFromItsSavedState() {
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        details.remove(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY);
        details.put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "COMPLETED");
        BackupStagingInfoResponse info = ReflectionTestUtils.invokeMethod(service, "inspectLocked", backup, "BACKUP");
        assertEquals("FAILED", info.hoststate);
        assertEquals("RELEASED", info.reservationstate);
        assertFalse("COMPLETED".equals(info.hoststate));
        verifyNoInteractions(agent);
    }

    @Test
    public void catalogRetentionDoesNotRequeryRemovedHostExecutionFiles() {
        details.put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "COMPLETED");
        details.put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "RETAINED");
        details.put(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, "Required external artifact is unavailable");
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        BackupStagingInfoResponse info = ReflectionTestUtils.invokeMethod(service, "inspectLocked", backup, "BACKUP");
        assertEquals("COMPLETED", info.hoststate);
        assertEquals("RETAINED", info.cleanupstate);
        verifyNoInteractions(agent);
    }
}
