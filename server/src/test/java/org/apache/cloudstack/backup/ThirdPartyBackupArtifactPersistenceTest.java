// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.
package org.apache.cloudstack.backup;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;
import com.cloud.host.HostVO;
import com.cloud.host.dao.HostDao;
import com.cloud.storage.Volume;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ThirdPartyBackupArtifactPersistenceTest {
    private static final long BACKUP_ID = 1L;
    private static final long HOST_ID = 14L;
    private static final String JOB_ID = "backup-id";
    private BackupDao backupDao;
    private BackupDetailsDao detailsDao;
    private AgentManager agentManager;
    private HostDao hostDao;
    private ThirdPartyBackupVolumeServiceImpl service;
    private BackupVO backup;
    private HostVO host;
    private ThirdPartyBackupManifest manifest;
    private Map<String, String> persisted;
    private Map<String, String> loaded;

    @Before
    public void setup() {
        backupDao = mock(BackupDao.class);
        detailsDao = mock(BackupDetailsDao.class);
        agentManager = mock(AgentManager.class);
        hostDao = mock(HostDao.class);
        service = new ThirdPartyBackupVolumeServiceImpl();
        ReflectionTestUtils.setField(service, "backupDao", backupDao);
        ReflectionTestUtils.setField(service, "backupDetailsDao", detailsDao);
        ReflectionTestUtils.setField(service, "agentManager", agentManager);
        ReflectionTestUtils.setField(service, "hostDao", hostDao);
        com.cloud.vm.dao.VMInstanceDao vms = mock(com.cloud.vm.dao.VMInstanceDao.class);
        com.cloud.vm.VMInstanceVO vm = mock(com.cloud.vm.VMInstanceVO.class);
        when(vm.getState()).thenReturn(com.cloud.vm.VirtualMachine.State.Running);
        when(vms.findById(anyLong())).thenReturn(vm);
        ReflectionTestUtils.setField(service, "vmDao", vms);
    }

    private void prepare(String provider) throws Exception {
        String root = "/staging/" + provider + "/vm/2026.10.12.13.04.55";
        manifest = ThirdPartyBackupManifest.create(provider, JOB_ID, "vm", "2026.10.12.13.04.55", "FULL", "host", root, "QCOW2",
                Collections.singletonList(new Backup.VolumeInfo("volume-id", "root.qcow2", Volume.Type.ROOT,
                        1073741824L, 0L, null, null, null)), null, null);
        ThirdPartyBackupAdmission.Entry admission = new ThirdPartyBackupAdmission.Entry();
        admission.jobId = JOB_ID;
        admission.operation = "BACKUP";
        admission.hostId = HOST_ID;
        admission.state = "ADMITTED";
        persisted = new HashMap<>();
        persisted.put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        persisted.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        persisted.put(ThirdPartyBackupAdmission.BACKUP_KEY, new Gson().toJson(admission));
        persisted.put(ThirdPartyBackupRestore.CLEANUP_STATE_KEY, "COMPLETED");
        loaded = new HashMap<>(persisted);
        backup = mock(BackupVO.class);
        when(backup.getId()).thenReturn(BACKUP_ID);
        when(backup.getUuid()).thenReturn(JOB_ID);
        when(backup.getHostId()).thenReturn(HOST_ID);
        when(backup.getStatus()).thenReturn(Backup.Status.BackingUp);
        when(backup.getExternalId()).thenReturn(root);
        when(backup.getDetails()).thenReturn(loaded);
        when(backup.getDetail(anyString())).thenAnswer(invocation -> loaded.get(invocation.getArgument(0)));
        when(backupDao.findById(BACKUP_ID)).thenReturn(backup);
        host = mock(HostVO.class);
        when(host.getId()).thenReturn(HOST_ID);
        when(hostDao.findById(HOST_ID)).thenReturn(host);
        when(detailsDao.findDetail(eq(BACKUP_ID), anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(1);
            String value = persisted.get(key);
            return value == null ? null : new BackupDetailVO(BACKUP_ID, key, value, false);
        });
        doAnswer(invocation -> {
            persisted.put(invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(detailsDao).addDetail(eq(BACKUP_ID), anyString(), anyString(), eq(false));
        doAnswer(invocation -> {
            persisted.remove(invocation.getArgument(1));
            return null;
        }).when(detailsDao).removeDetail(eq(BACKUP_ID), anyString());
        BackupAnswer status = mock(BackupAnswer.class);
        when(status.getResult()).thenReturn(true);
        when(status.getState()).thenReturn("RUNNING");
        ThirdPartyBackupManifest.Artifact artifact = manifest.getCurrentArtifacts().get(0);
        artifact.size = 65536;
        String request = new Gson().toJson(Map.of("index", 0, "metadata", false, "backupUuid", JOB_ID, "artifact", artifact));
        when(agentManager.send(eq(HOST_ID), any(Command.class))).thenAnswer(invocation -> {
            Command command = invocation.getArgument(1);
            if (command instanceof AblestackBackupJobStatusCommand) { return status; }
            String action = ((AblestackVolumeStagingCommand) command).getAction();
            return new Answer(command, true, "STATUS".equals(action) ? request : "ok");
        });
    }

    @Test
    public void artifactAcknowledgmentPersistsAndReturnsTheHostsActualQuiesceResult() throws Exception {
        prepare("ablestack-netbackup");
        loaded.put(AblestackBackupFrameworkUtils.BACKUP_QUIESCE_DETAIL, "true");
        ThirdPartyBackupManifest.Artifact artifact = manifest.getCurrentArtifacts().get(0);
        String request = new Gson().toJson(Map.of("index", 0, "metadata", false, "backupUuid", JOB_ID,
                "artifact", artifact, "guestQuiesce", Map.of("requested", true, "status", "VERIFIED")));
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation -> {
            AblestackVolumeStagingCommand command = invocation.getArgument(1);
            return new Answer(command, true, "STATUS".equals(command.getAction()) ? request : "ok");
        });
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.backup(any(), eq(false))).thenAnswer(invocation -> {
            assertEquals("VERIFIED", ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getGuestQuiesce().status);
            ThirdPartyBackupManifest.Artifact accepted = invocation.getArgument(0);
            accepted.jobId = "123";
            accepted.externalId = "point-123";
            accepted.completed = true;
            return accepted;
        });
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
        }
        ThirdPartyBackupManifest recovered = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY));
        assertTrue(recovered.getGuestQuiesce().requested);
        assertEquals("VERIFIED", recovered.getGuestQuiesce().status);
        verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())
                && "VERIFIED".equals(ThirdPartyBackupManifest.fromJson(((AblestackVolumeStagingCommand) command).getManifest())
                        .getGuestQuiesce().status)));
    }

    @Test
    public void backupPlanPersistsItsMountSnapshotBeforeHostDispatch() throws Exception {
        assertBackupPlanPersistence(com.cloud.vm.VirtualMachine.State.Running, "QCOW2");
    }

    @Test public void stoppedQcow2PersistsOriginalVmConfigurationBeforeDispatch() throws Exception {
        assertBackupPlanPersistence(com.cloud.vm.VirtualMachine.State.Stopped, "QCOW2");
    }

    @Test public void stoppedRbdPersistsOriginalVmConfigurationBeforeDispatch() throws Exception {
        assertBackupPlanPersistence(com.cloud.vm.VirtualMachine.State.Stopped, "RBD_DIFF");
    }

    @Test public void stoppedSharedRawKeepsItsDedicatedSourceProtection() throws Exception {
        assertBackupPlanPersistence(com.cloud.vm.VirtualMachine.State.Stopped, AblestackSharedRawBackup.ENGINE);
    }

    private void assertBackupPlanPersistence(com.cloud.vm.VirtualMachine.State state, String engine) throws Exception {
        prepare("ablestack-commvault");
        var vms = (com.cloud.vm.dao.VMInstanceDao) ReflectionTestUtils.getField(service, "vmDao");
        var vm = vms.findById(0L);
        when(vm.getState()).thenReturn(state);
        when(vm.getUuid()).thenReturn("original-vm-uuid");
        manifest.getVolumes().forEach(volume -> volume.engine = engine);
        loaded.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        ThirdPartyBackupStagingService.Snapshot configuration = new ThirdPartyBackupStagingService.Snapshot();
        configuration.type = "GFS2";
        configuration.mountPath = "/staging";
        configuration.rootPath = "/staging";
        when(staging.captureConfiguration()).thenReturn(configuration);
        ReflectionTestUtils.setField(service, "stagingService", staging);
        BackupVO current = mock(BackupVO.class);
        when(current.getId()).thenReturn(BACKUP_ID);
        when(current.getUuid()).thenReturn(JOB_ID);
        when(current.getStatus()).thenReturn(Backup.Status.BackingUp);
        when(current.getHostId()).thenReturn(HOST_ID);
        String backupPath = backup.getExternalId();
        when(current.getExternalId()).thenReturn(backupPath);
        when(backupDao.lockRow(BACKUP_ID, true)).thenReturn(current);
        BackupVO update = mock(BackupVO.class);
        when(backupDao.createForUpdate(BACKUP_ID)).thenReturn(update);
        when(backupDao.update(BACKUP_ID, update)).thenReturn(true);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(ThirdPartyBackupStagingService.CONFIGURATION_LOCK)).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            service.persistBackupPlan(backup);
        }
        verify(update).setDetails(Mockito.argThat(values -> values.containsKey(ThirdPartyBackupStagingService.SNAPSHOT_KEY)
                && new Gson().fromJson(values.get(ThirdPartyBackupStagingService.SNAPSHOT_KEY), ThirdPartyBackupStagingService.Snapshot.class)
                        .rootPath.equals("/staging")));
        verify(lock).unlock();
        verify(agentManager, never()).send(anyLong(), any(Command.class));
        var start = new Gson().fromJson(persisted.get(ThirdPartyBackupStart.DETAIL_KEY), ThirdPartyBackupStart.Operation.class);
        assertEquals(state == com.cloud.vm.VirtualMachine.State.Stopped && !AblestackSharedRawBackup.ENGINE.equals(engine), start.plan.protectStoppedSource);
        if (state == com.cloud.vm.VirtualMachine.State.Stopped) {
            assertEquals("original-vm-uuid", start.plan.manifest.getSourceVmUuid());
            assertEquals("original-vm-uuid", ThirdPartyBackupManifest.fromJson(loaded.get(ThirdPartyBackupManifest.DETAIL_KEY)).getSourceVmUuid());
        }
    }

    @Test
    public void backupPlanCannotPersistAPathSelectedBeforeTheConfigurationChanged() throws Exception {
        prepare("ablestack-commvault");
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        ThirdPartyBackupStagingService.Snapshot configuration = new ThirdPartyBackupStagingService.Snapshot();
        configuration.rootPath = "/different-stage";
        when(staging.captureConfiguration()).thenReturn(configuration);
        ReflectionTestUtils.setField(service, "stagingService", staging);
        assertThrows(com.cloud.utils.exception.CloudRuntimeException.class, () ->
                ReflectionTestUtils.invokeMethod(service, "persistBackupPlanLocked", backup));
        verify(backupDao, never()).lockRow(anyLong(), eq(true));
    }

    @Test
    public void unconfirmedHostStatusIsRetriedWithoutFailingOrCancellingBackup() throws Exception {
        for (String provider : Arrays.asList("ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            setup();
            prepare(provider);
            String reservation = persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY);
            String plannedManifest = persisted.get(ThirdPartyBackupManifest.DETAIL_KEY);
            AblestackBackupJobStatusCommand command = new AblestackBackupJobStatusCommand(JOB_ID);
            BackupAnswer running = new BackupAnswer(command, true, "Backup is running");
            running.setState("RUNNING");
            when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenReturn(
                    new Answer(command, false, "Host status temporarily unavailable"),
                    new Answer(command, true, "Unexpected generic response"),
                    null,
                    new BackupAnswer(command, false, "Status query failed"),
                    running);
            ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
            when(transfer.backup(any(), eq(false))).thenAnswer(invocation -> {
                ThirdPartyBackupManifest.Artifact accepted = invocation.getArgument(0);
                accepted.jobId = "123";
                accepted.externalId = "point-123";
                accepted.completed = true;
                return accepted;
            });
            GlobalLock lock = mock(GlobalLock.class);
            when(lock.lock(Mockito.anyInt())).thenReturn(true);
            try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
                locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
                for (int attempt = 0; attempt < 4; attempt++) {
                    assertTrue(service.reconcile(backup, host, transfer));
                    assertEquals(plannedManifest, persisted.get(ThirdPartyBackupManifest.DETAIL_KEY));
                    assertEquals(reservation, persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY));
                    verify(backup, never()).setStatus(any());
                    verify(backupDao, never()).update(anyLong(), any(BackupVO.class));
                    verify(transfer, never()).failed(any());
                    verify(transfer, never()).backup(any(), Mockito.anyBoolean());
                    verify(agentManager, never()).send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class));
                }
                assertTrue(service.reconcile(backup, host, transfer));
            }
            verify(transfer).backup(any(), eq(false));
            verify(backup, never()).setStatus(any());
            verify(transfer, never()).failed(any());
            verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(sent -> sent instanceof AblestackVolumeStagingCommand
                    && "CANCEL".equals(((AblestackVolumeStagingCommand) sent).getAction())));
            assertTrue(ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0).completed);
        }
    }

    @Test
    public void unchangedBackupRowDoesNotBlockIntentJobIdOrAcknowledgment() throws Exception {
        for (String provider : Arrays.asList("ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            setup();
            prepare(provider);
            String reservation = persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY);
            ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
            when(transfer.backup(any(), eq(false))).thenAnswer(invocation -> {
                assertTrue(ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                        .getCurrentArtifacts().get(0).submissionPending);
                ThirdPartyBackupManifest.Artifact accepted = invocation.getArgument(0);
                accepted.jobId = "123";
                accepted.externalId = "point-123";
                accepted.completed = true;
                return accepted;
            });
            GlobalLock lock = mock(GlobalLock.class);
            when(lock.lock(Mockito.anyInt())).thenReturn(true);
            try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
                locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
                assertTrue(service.reconcile(backup, host, transfer));
            }
            ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0);
            assertEquals("123", saved.jobId);
            assertTrue(saved.completed);
            assertFalse(saved.submissionPending);
            assertEquals(reservation, persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY));
            assertEquals("COMPLETED", persisted.get(ThirdPartyBackupRestore.CLEANUP_STATE_KEY));
            verify(backupDao, never()).update(anyLong(), any(BackupVO.class));
            verify(backup, never()).setStatus(any());
            verify(transfer, never()).failed(any());
            InOrder order = inOrder(detailsDao, transfer, agentManager);
            order.verify(detailsDao).addDetail(eq(BACKUP_ID), eq(ThirdPartyBackupManifest.DETAIL_KEY), anyString(), eq(false));
            order.verify(transfer).backup(any(), eq(false));
            order.verify(detailsDao).addDetail(eq(BACKUP_ID), eq(ThirdPartyBackupManifest.DETAIL_KEY), anyString(), eq(false));
            order.verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                    && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
        }
    }

    @Test
    public void closedPreparationGatePublishesTheSpecificWaitingJobWithoutStartingSourceIo() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.ready()).thenReturn(false);
        when(transfer.preparationWaitReason()).thenReturn("Waiting for NetBackup bootstrap Job 83 (ACTIVE)");
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                new Answer(invocation.getArgument(1), true, new Gson().toJson(Map.of("gate", true, "backupUuid", JOB_ID))));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
        }
        assertEquals("Waiting for NetBackup bootstrap Job 83 (ACTIVE)", persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY));
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "START".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    @Test
    public void retentionRenewalFailureDefersSourceWorkWithoutFailingOrCancelingTheBackup() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("NETBACKUP_RETENTION_UNCONFIRMED: catalog unavailable")).doNothing()
                .when(transfer).protectActiveBackup(backup);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                new Answer(invocation.getArgument(1), true, new Gson().toJson(Map.of("gate", true, "backupUuid", JOB_ID))));
        reconcileUnderLock(transfer);
        assertTrue(persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY).contains("catalog unavailable"));
        verify(agentManager).send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class));
        verify(transfer, never()).failed(any());
        reconcileUnderLock(transfer);
        verify(transfer, Mockito.times(2)).protectActiveBackup(backup);
        verify(transfer).ready();
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "CANCEL".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    @Test
    public void retentionFailureStillObservesTerminalHostStatus() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("NETBACKUP_RETENTION_UNCONFIRMED: expired ancestor"))
                .when(transfer).protectActiveBackup(backup);
        BackupAnswer status = mock(BackupAnswer.class);
        when(status.getResult()).thenReturn(true);
        when(status.getState()).thenReturn("FAILED");
        when(status.getDetails()).thenReturn("Source preparation timed out");
        when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenReturn(status);
        when(backupDao.update(BACKUP_ID, backup)).thenReturn(true);
        try (MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(call -> call.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            reconcileUnderLock(transfer);
        }
        verify(backup).setStatus(Backup.Status.Failed);
        verify(transfer).failed(backup);
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void retentionFailureStillDeliversAPreviouslyRequestedCancellation() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupStart.Operation start = new ThirdPartyBackupStart.Operation();
        start.plan = new ThirdPartyBackupStart.Plan();
        start.plan.jobId = JOB_ID;
        start.plan.hostId = HOST_ID;
        start.plan.backupPath = backup.getExternalId();
        start.plan.manifest = manifest;
        start.state = "STARTED";
        start.createdAt = System.currentTimeMillis();
        start.cancelRequestedAt = System.currentTimeMillis();
        persisted.put(ThirdPartyBackupStart.DETAIL_KEY, new Gson().toJson(start));
        loaded.putAll(persisted);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("NETBACKUP_RETENTION_UNCONFIRMED: expired ancestor"))
                .when(transfer).protectActiveBackup(backup);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation -> {
            AblestackVolumeStagingCommand command = invocation.getArgument(1);
            assertEquals("CANCEL", command.getAction());
            return new Answer(command, true, "Cancellation accepted");
        });
        reconcileUnderLock(transfer);
        ThirdPartyBackupStart.Operation saved = new Gson().fromJson(persisted.get(ThirdPartyBackupStart.DETAIL_KEY),
                ThirdPartyBackupStart.Operation.class);
        assertTrue(saved.cancelConfirmedAt > 0);
        verify(transfer, never()).ready();
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void retentionFailureStillRecoversThePersistedHostStartReceipt() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupStart.Operation start = new ThirdPartyBackupStart.Operation();
        start.plan = new ThirdPartyBackupStart.Plan();
        start.plan.jobId = JOB_ID;
        start.plan.hostId = HOST_ID;
        start.plan.backupPath = backup.getExternalId();
        start.plan.manifest = manifest;
        start.state = "SUBMISSION_PENDING";
        start.createdAt = System.currentTimeMillis() - 60000;
        start.submittedAt = start.createdAt;
        start.dispatchReturnedAt = start.createdAt + 1000;
        persisted.put(ThirdPartyBackupStart.DETAIL_KEY, new Gson().toJson(start));
        loaded.putAll(persisted);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("NETBACKUP_RETENTION_UNCONFIRMED: expired ancestor"))
                .when(transfer).protectActiveBackup(backup);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation -> {
            AblestackVolumeStagingCommand command = invocation.getArgument(1);
            assertEquals("BACKUP_START_STATUS", command.getAction());
            ThirdPartyBackupStart.Receipt receipt = new ThirdPartyBackupStart.Receipt();
            receipt.plan = start.plan;
            receipt.state = "STARTED";
            receipt.checkedAt = System.currentTimeMillis();
            return new Answer(command, true, new Gson().toJson(receipt));
        });
        reconcileUnderLock(transfer);
        ThirdPartyBackupStart.Operation saved = new Gson().fromJson(persisted.get(ThirdPartyBackupStart.DETAIL_KEY),
                ThirdPartyBackupStart.Operation.class);
        assertEquals("STARTED", saved.state);
        verify(transfer, never()).ready();
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void retentionFailureStillCancelsAnExpiredWaitingAdmission() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupAdmission.Entry entry = new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY),
                ThirdPartyBackupAdmission.Entry.class);
        entry.state = "WAITING";
        entry.deadline = System.currentTimeMillis() - 1000;
        persisted.put(ThirdPartyBackupAdmission.BACKUP_KEY, new Gson().toJson(entry));
        loaded.putAll(persisted);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("NETBACKUP_RETENTION_UNCONFIRMED: expired ancestor"))
                .when(transfer).protectActiveBackup(backup);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation -> {
            AblestackVolumeStagingCommand command = invocation.getArgument(1);
            assertEquals("ADMISSION_CANCEL", command.getAction());
            return new Answer(command, true, new Gson().toJson(Map.of("state", "CANCELED", "reason", "queue timeout")));
        });
        reconcileUnderLock(transfer);
        ThirdPartyBackupAdmission.Entry canceled = new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY),
                ThirdPartyBackupAdmission.Entry.class);
        assertEquals("CANCEL_REQUESTED", canceled.state);
        verify(transfer, never()).ready();
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void sourceProtectionMustBeConfirmedBeforeHostStartAndCanResumeWithoutSubmittingImages() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.ready()).thenReturn(true);
        doThrow(new CloudRuntimeException("NETBACKUP_RETENTION_UNCONFIRMED: approval pending")).doNothing()
                .when(transfer).beforeSourceStart(backup);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                new Answer(invocation.getArgument(1), true, new Gson().toJson(Map.of("gate", true, "backupUuid", JOB_ID))));
        reconcileUnderLock(transfer);
        assertTrue(persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY).contains("approval pending"));
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "START".equals(((AblestackVolumeStagingCommand) command).getAction())));
        reconcileUnderLock(transfer);
        InOrder order = inOrder(transfer, agentManager);
        order.verify(transfer, Mockito.times(2)).beforeSourceStart(backup);
        order.verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "START".equals(((AblestackVolumeStagingCommand) command).getAction())));
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void routingIsDurableBeforeSubmissionAndExactContainerIdsPrecedeDetachAndHostAck() throws Exception {
        prepare("ablestack-veeam");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doAnswer(call -> {
            ThirdPartyBackupManifest.Artifact artifact = call.getArgument(0);
            artifact.transferProtocol = "VEEAM_HOST_JOB_V1";
            artifact.externalJobName = "fixed-host-job";
            return null;
        }).when(transfer).prepare(any(), eq(false));
        when(transfer.backup(any(), eq(false))).thenAnswer(call -> {
            ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0);
            assertEquals("VEEAM_HOST_JOB_V1", saved.transferProtocol);
            assertEquals("fixed-host-job", saved.externalJobName);
            assertTrue(saved.submissionPending);
            ThirdPartyBackupManifest.Artifact requested = call.getArgument(0);
            ThirdPartyBackupManifest.Artifact result = new Gson().fromJson(new Gson().toJson(requested), ThirdPartyBackupManifest.Artifact.class);
            result.jobId = "session";
            result.externalJobId = "fixed-job-id";
            result.externalBackupId = "container-id";
            result.externalId = "point-id";
            result.completed = true;
            return result;
        });
        final int[] commits = {0};
        doAnswer(call -> {
            ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0);
            assertEquals("fixed-job-id", saved.externalJobId);
            assertEquals("container-id", saved.externalBackupId);
            assertEquals("point-id", saved.externalId);
            assertFalse(saved.submissionPending);
            if (commits[0]++ == 0) { throw new CloudRuntimeException("Detach response lost"); }
            return null;
        }).when(transfer).committed(eq(backup), any(), eq(false));
        reconcileUnderLock(transfer);
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
        reconcileUnderLock(transfer);
        verify(transfer).prepare(any(), eq(false));
        verify(transfer).backup(any(), eq(false));
        verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    @Test
    public void provenBusySubmissionClearsIntentAndWaitsWithoutFailingOrAcknowledging() throws Exception {
        prepare("ablestack-veeam");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.backup(any(), eq(false))).thenThrow(new ThirdPartyBackupTransferBusyException("Waiting for Detach"));
        reconcileUnderLock(transfer);
        ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                .getCurrentArtifacts().get(0);
        assertFalse(saved.submissionPending);
        assertEquals(0, saved.submittedAt);
        assertNull(saved.jobId);
        verify(backup, never()).setStatus(any());
        verify(transfer, never()).failed(any());
        verify(transfer, never()).committed(any(), any(), Mockito.anyBoolean());
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    @Test
    public void recoveredProofOfNoSubmissionAllowsNextPollToRetryAdmission() throws Exception {
        prepare("ablestack-veeam");
        manifest.getCurrentArtifacts().get(0).submissionPending = true;
        persisted.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        loaded.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.recover(any(), eq(false))).thenThrow(new ThirdPartyBackupTransferBusyException("No submission receipt exists"));
        reconcileUnderLock(transfer);
        assertFalse(ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY)).getCurrentArtifacts().get(0).submissionPending);
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
        reconcileUnderLock(transfer);
        verify(transfer).backup(any(), eq(false));
        verify(backup, never()).setStatus(any());
    }

    @Test
    public void unconfirmedPreparationQueryIsVisibleAndDoesNotCancelTheRunningPipeline() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.ready()).thenThrow(new CloudRuntimeException("NetBackup artifact query failed with status 401"));
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                new Answer(invocation.getArgument(1), true, new Gson().toJson(Map.of("gate", true, "backupUuid", JOB_ID))));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
        }
        assertTrue(persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY).contains("401"));
        verify(transfer, never()).failed(any());
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && ("START".equals(((AblestackVolumeStagingCommand) command).getAction())
                    || "CANCEL".equals(((AblestackVolumeStagingCommand) command).getAction()))));
    }

    @Test
    public void rejectedSourcePreparationFailsAndCancelsInsteadOfResumingWhenPolicyIsReenabled() throws Exception {
        prepare("ablestack-netbackup");
        ThirdPartyBackupStart.Operation start = new ThirdPartyBackupStart.Operation();
        start.plan = new ThirdPartyBackupStart.Plan();
        start.plan.jobId = JOB_ID;
        start.plan.hostId = HOST_ID;
        start.plan.backupPath = backup.getExternalId();
        start.plan.manifest = manifest;
        start.state = "STARTED";
        start.createdAt = System.currentTimeMillis();
        persisted.put(ThirdPartyBackupStart.DETAIL_KEY, new Gson().toJson(start));
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.ready()).thenThrow(new ThirdPartyBackupSubmissionException("NetBackup Host policy is inactive: host-policy"));
        persisted.put(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY, "Source preparation is unconfirmed");
        loaded.putAll(persisted);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                new Answer(invocation.getArgument(1), true, new Gson().toJson(Map.of("gate", true, "backupUuid", JOB_ID))));

        reconcileUnderLock(transfer);

        verify(backup).setStatus(Backup.Status.Failed);
        verify(backupDao).update(BACKUP_ID, backup);
        verify(transfer).failed(backup);
        assertNull(persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY));
        assertTrue(loaded.get("thirdparty.volume.failure").contains("inactive"));
        verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "CANCEL".equals(((AblestackVolumeStagingCommand) command).getAction())));
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "START".equals(((AblestackVolumeStagingCommand) command).getAction())));
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void exportAndTransferProgressClearThePreviousPreparationError() throws Exception {
        for (String step : Arrays.asList("RBD_EXPORT", "RBD_EXPORT_DIFF", "QCOW2_BACKUP", "OFFLINE_FULL_EXPORT", "VEEAM_TRANSFER")) {
            prepare("ablestack-veeam");
            persisted.put(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY, "Source preparation is not pending");
            loaded.putAll(persisted);
            BackupAnswer status = new BackupAnswer(null, true, "");
            status.setState("RUNNING");
            status.setStep(step);
            when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenReturn(status);
            when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                    new Answer(invocation.getArgument(1), true, ""));
            reconcileUnderLock(mock(ThirdPartyBackupVolumeService.Transfer.class));
            assertNull(step, persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY));
            assertNull(step, loaded.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY));
        }
    }

    @Test
    public void waitingAndUnconfirmedSourceStatusPreserveThePreparationError() throws Exception {
        for (String step : Arrays.asList("PREPARING", "WAITING", "RUNNING", null)) {
            prepare("ablestack-veeam");
            String reason = "Source preparation is unconfirmed: module import failed";
            persisted.put(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY, reason);
            loaded.putAll(persisted);
            BackupAnswer status = new BackupAnswer(null, step != null, "");
            status.setState("RUNNING");
            status.setStep(step);
            when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenReturn(status);
            when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                    new Answer(invocation.getArgument(1), true, ""));
            reconcileUnderLock(mock(ThirdPartyBackupVolumeService.Transfer.class));
            assertEquals(reason, persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY));
        }
    }

    @Test
    public void exactArtifactRequestClearsPreparationErrorWithoutRestartingTheSource() throws Exception {
        prepare("ablestack-veeam");
        persisted.put(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY, "Source preparation is not pending");
        loaded.putAll(persisted);
        reconcileUnderLock(mock(ThirdPartyBackupVolumeService.Transfer.class));
        assertNull(persisted.get(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY));
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "START".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    private void reconcileUnderLock(ThirdPartyBackupVolumeService.Transfer transfer) {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
        }
    }

    @Test
    public void temporaryJobRetirementFollowsCatalogCommitAndPrecedesHostAcknowledgment() throws Exception {
        prepare("ablestack-veeam");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.backup(any(), eq(false))).thenAnswer(invocation -> {
            ThirdPartyBackupManifest.Artifact accepted = invocation.getArgument(0);
            accepted.jobId = "session-123";
            accepted.externalId = "point-123";
            accepted.completed = true;
            return accepted;
        });
        doAnswer(invocation -> {
            ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0);
            assertTrue(saved.completed);
            assertEquals("session-123", saved.jobId);
            assertEquals("point-123", saved.externalId);
            return null;
        }).when(transfer).committed(any(), any(), eq(false));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
        }
        InOrder order = inOrder(transfer, agentManager);
        order.verify(transfer).committed(any(), any(), eq(false));
        order.verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    @Test
    public void unconfirmedJobRetirementRetriesWithoutResubmittingOrUnlinkingThePayload() throws Exception {
        prepare("ablestack-veeam");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.backup(any(), eq(false))).thenAnswer(invocation -> {
            ThirdPartyBackupManifest.Artifact accepted = invocation.getArgument(0);
            accepted.jobId = "session-123";
            accepted.externalId = "point-123";
            accepted.completed = true;
            return accepted;
        });
        doThrow(new CloudRuntimeException("Temporary Job removal is unconfirmed")).doNothing()
                .when(transfer).committed(any(), any(), eq(false));
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
            assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
            assertTrue(persisted.get(ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY).contains("Temporary Job removal is unconfirmed"));
            assertTrue(ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0).completed);
            verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                    && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
            assertTrue(service.reconcile(backup, host, transfer));
            assertEquals("NONE", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
            assertNull(persisted.get(ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY));
        }
        verify(transfer, Mockito.times(1)).backup(any(), eq(false));
        verify(transfer, Mockito.times(2)).committed(any(), any(), eq(false));
        verify(transfer, never()).failed(any());
        verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "ACK".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    @Test
    public void failedIntentWriteDoesNotPublishAPhantomSubmission() throws Exception {
        prepare("ablestack-commvault");
        String original = loaded.get(ThirdPartyBackupManifest.DETAIL_KEY);
        manifest.getCurrentArtifacts().get(0).submissionPending = true;
        doThrow(new CloudRuntimeException("DB unavailable")).when(detailsDao)
                .addDetail(eq(BACKUP_ID), eq(ThirdPartyBackupManifest.DETAIL_KEY), anyString(), eq(false));
        try {
            service.saveVolumeManifest(backup, manifest);
            fail("Failed DB write must propagate");
        } catch (CloudRuntimeException expected) {
            assertEquals("DB unavailable", expected.getMessage());
        }
        assertEquals(original, loaded.get(ThirdPartyBackupManifest.DETAIL_KEY));
        assertEquals(original, persisted.get(ThirdPartyBackupManifest.DETAIL_KEY));
    }

    @Test
    public void metadataReferencesAreWrittenInOneTransactionWithoutReplacingLoadedDetails() throws Exception {
        for (String provider : Arrays.asList("ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            setup();
            prepare(provider);
            ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
            metadata.path = backup.getExternalId();
            metadata.backupUuid = JOB_ID;
            metadata.jobId = "456";
            metadata.externalId = "point-456";
            metadata.backupTime = "1791778000";
            metadata.sourceHost = "host";
            metadata.completed = true;
            manifest.setMetadata(metadata);
            manifest.getCurrentArtifacts().forEach(artifact -> {
                artifact.jobId = "123";
                artifact.externalId = "point-123";
                artifact.completed = true;
            });
            BackupVO update = new BackupVO();
            when(backupDao.createForUpdate(BACKUP_ID)).thenReturn(update);
            when(backupDao.update(BACKUP_ID, update)).thenReturn(true);
            try (MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
                transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                        .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
                service.saveArtifactCatalogReference(backup, manifest, metadata, true);
                transactions.verify(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()));
            }
            assertTrue(ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY)).isComplete());
            if ("ablestack-commvault".equals(provider)) {
                assertEquals(metadata.path + ",456", update.getExternalId());
                assertNull(update.getDetails());
                verify(backupDao).update(BACKUP_ID, update);
            } else {
                verify(backupDao, never()).update(anyLong(), any(BackupVO.class));
                String key = "ablestack-netbackup".equals(provider) ? "netbackup.backup.id" : "ablestack.veeam.restore.point.id";
                assertEquals("point-456", persisted.get(key));
                if ("ablestack-netbackup".equals(provider)) { assertEquals(metadata.backupTime, persisted.get("netbackup.backup.time")); }
            }
            assertEquals("COMPLETED", persisted.get(ThirdPartyBackupRestore.CLEANUP_STATE_KEY));
        }
    }

    @Test
    public void recoveredCompletedMetadataPersistsTheLogicalBackupWithoutResubmission() throws Exception {
        prepare("ablestack-veeam");
        ThirdPartyBackupManifest.Artifact volume = manifest.getCurrentArtifacts().get(0);
        volume.jobId = "volume-session";
        volume.externalId = "volume-point";
        volume.completed = true;
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.backupUuid = JOB_ID;
        metadata.path = backup.getExternalId();
        metadata.sourceHost = "host";
        metadata.submissionPending = true;
        manifest.setMetadata(metadata);
        persisted.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        loaded.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        String request = new Gson().toJson(Map.of("index", 1, "metadata", true, "backupUuid", JOB_ID,
                "artifact", metadata));
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation -> {
            AblestackVolumeStagingCommand command = invocation.getArgument(1);
            return new Answer(command, true, "STATUS".equals(command.getAction()) ? request : "ok");
        });
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.ready()).thenReturn(true);
        when(transfer.recover(any(), eq(true))).thenAnswer(invocation -> {
            ThirdPartyBackupManifest.Artifact requested = invocation.getArgument(0);
            ThirdPartyBackupManifest.Artifact recovered = new Gson().fromJson(new Gson().toJson(requested),
                    ThirdPartyBackupManifest.Artifact.class);
            recovered.jobId = "metadata-session";
            recovered.externalId = "metadata-point";
            recovered.completed = true;
            recovered.externalTerminal = true;
            return recovered;
        });
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            assertTrue(service.reconcile(backup, host, transfer));
        }
        ThirdPartyBackupManifest saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY));
        verify(transfer).recover(any(), eq(true));
        assertTrue(saved.isComplete());
        saved.validate(true);
        assertEquals("metadata-point", persisted.get("ablestack.veeam.restore.point.id"));
        verify(transfer, never()).backup(any(), eq(true));
    }

    @Test
    public void failedMetadataTransactionDoesNotPublishCompletionOrExternalId() throws Exception {
        prepare("ablestack-commvault");
        String original = loaded.get(ThirdPartyBackupManifest.DETAIL_KEY);
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.path = backup.getExternalId();
        metadata.jobId = "456";
        metadata.completed = true;
        manifest.setMetadata(metadata);
        BackupVO update = new BackupVO();
        when(backupDao.createForUpdate(BACKUP_ID)).thenReturn(update);
        try (MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            try {
                service.saveArtifactCatalogReference(backup, manifest, metadata, true);
                fail("A failed metadata reference update must propagate");
            } catch (CloudRuntimeException expected) {
                assertTrue(expected.getMessage().contains("metadata job reference"));
            }
        }
        assertEquals(original, loaded.get(ThirdPartyBackupManifest.DETAIL_KEY));
        verify(backup, never()).setExternalId(anyString());
        verify(detailsDao, never()).addDetail(anyLong(), anyString(), anyString(), Mockito.anyBoolean());
    }

    @Test
    public void legacyPreSubmissionFailureClearsOnlyAnUnsentIntent() throws Exception {
        prepare("ablestack-commvault");
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        loaded.put("thirdparty.volume.failure", "Unable to persist external artifact submission intent");
        ThirdPartyBackupManifest.Artifact artifact = manifest.getCurrentArtifacts().get(0);
        artifact.submissionPending = true;
        artifact.submittedAt = 1;
        assertTrue(service.discardLegacyUnsubmittedIntent(backup, manifest));
        ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                .getCurrentArtifacts().get(0);
        assertFalse(saved.submissionPending);
        assertTrue(saved.externalTerminal);
        assertNull(saved.jobId);
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY));
        assertFalse(service.discardLegacyUnsubmittedIntent(backup, manifest));
    }

    @Test
    public void legacyRecoveryKeepsAcceptedJobsAndOtherFailureReasons() throws Exception {
        prepare("ablestack-commvault");
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        ThirdPartyBackupManifest.Artifact artifact = manifest.getCurrentArtifacts().get(0);
        artifact.submissionPending = true;
        artifact.submittedAt = 1;
        loaded.put("thirdparty.volume.failure", "Commvault task recovery returned an incomplete job list");
        assertFalse(service.discardLegacyUnsubmittedIntent(backup, manifest));
        loaded.put("thirdparty.volume.failure", "Unable to persist external artifact submission intent");
        artifact.jobId = "123";
        assertFalse(service.discardLegacyUnsubmittedIntent(backup, manifest));
        verify(detailsDao, never()).addDetail(anyLong(), anyString(), anyString(), Mockito.anyBoolean());
    }

    @Test
    public void recoveryQueryErrorsRetainTheJobForReadOnlyRetry() throws Exception {
        prepare("ablestack-commvault");
        ThirdPartyBackupManifest.Artifact artifact = manifest.getCurrentArtifacts().get(0);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.recover(artifact, false)).thenThrow(new CloudRuntimeException("incomplete job list")).thenReturn(artifact);
        assertNull(service.recoverPendingArtifact(backup, transfer, artifact, false));
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertTrue(persisted.get(ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY).contains("incomplete job list"));
        verify(backup, never()).setStatus(any());
        verify(agentManager, never()).send(anyLong(), any(Command.class));
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
        artifact.jobId = "789";
        assertEquals(artifact, service.recoverPendingArtifact(backup, transfer, artifact, false));
    }

    @Test
    public void pendingRecoveryIsRetriedWithoutCancellationOrDuplicateSubmission() throws Exception {
        prepare("ablestack-commvault");
        ThirdPartyBackupManifest.Artifact artifact = manifest.getCurrentArtifacts().get(0);
        artifact.submissionPending = true;
        artifact.submittedAt = 1;
        persisted.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        loaded.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.recover(any(), eq(false))).thenThrow(new CloudRuntimeException("incomplete job list"))
                .thenAnswer(invocation -> {
                    ThirdPartyBackupManifest.Artifact recovered = invocation.getArgument(0);
                    recovered.jobId = "789";
                    return recovered;
                });
        when(transfer.backup(any(), eq(false))).thenAnswer(invocation -> {
            ThirdPartyBackupManifest.Artifact recovered = invocation.getArgument(0);
            assertEquals("789", recovered.jobId);
            assertEquals("789", ThirdPartyBackupManifest.fromJson(persisted.get(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0).jobId);
            recovered.externalId = "point-789";
            recovered.completed = true;
            return recovered;
        });
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            assertTrue(service.reconcile(backup, host, transfer));
            verify(transfer, never()).backup(any(), Mockito.anyBoolean());
            assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
            assertTrue(service.reconcile(backup, host, transfer));
        }
        verify(backup, never()).setStatus(any());
        verify(transfer).backup(any(), eq(false));
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "CANCEL".equals(((AblestackVolumeStagingCommand) command).getAction())));
    }

    private void prepareFinalization() throws Exception {
        prepareFinalization("ablestack-commvault");
    }

    private void prepareFinalization(String provider) throws Exception {
        prepare(provider);
        manifest.getCurrentArtifacts().forEach(artifact -> {
            artifact.completed = true;
            artifact.jobId = "1127";
            artifact.externalId = "1127";
        });
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.backupUuid = JOB_ID;
        metadata.path = backup.getExternalId();
        metadata.sourceHost = "host";
        metadata.completed = true;
        metadata.jobId = "1129";
        metadata.externalId = "1129";
        manifest.setMetadata(metadata);
        manifest.setComplete(true);
        persisted.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        loaded.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
        ReflectionTestUtils.setField(service, "stagingService", staging);
        when(staging.getStageRootPath(provider)).thenReturn("/staging/" + provider);
        when(backupDao.update(BACKUP_ID, backup)).thenReturn(true);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(invocation ->
                new Answer(invocation.getArgument(1), true,
                        "{\"backupUuid\":\"backup-id\",\"stagingCleanupState\":\"COMPLETED\"}"));
    }

    @Test
    public void failedPipelineSavesRecoveredContainerIdsAndWaitsForProviderSettlementBeforeCleanup() throws Exception {
        prepare("ablestack-veeam");
        when(backup.getStatus()).thenReturn(Backup.Status.Failed);
        manifest.getCurrentArtifacts().get(0).submissionPending = true;
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.ready()).thenReturn(true);
        when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenAnswer(call -> {
            BackupAnswer stopped = new BackupAnswer(call.getArgument(1), true, "Engine terminated");
            stopped.setState("FAILED");
            return stopped;
        });
        when(transfer.recover(any(), eq(false))).thenAnswer(call -> {
            ThirdPartyBackupManifest.Artifact requested = call.getArgument(0);
            ThirdPartyBackupManifest.Artifact result = new Gson().fromJson(new Gson().toJson(requested), ThirdPartyBackupManifest.Artifact.class);
            result.jobId = "session";
            result.transferProtocol = "VEEAM_HOST_JOB_V1";
            result.externalJobName = "fixed-job";
            result.externalJobId = "job-id";
            result.externalBackupId = "container-id";
            result.externalTerminal = true;
            result.externalFailure = "Failed";
            return result;
        });
        doAnswer(call -> {
            ThirdPartyBackupManifest.Artifact saved = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY))
                    .getCurrentArtifacts().get(0);
            assertEquals("container-id", saved.externalBackupId);
            assertEquals("job-id", saved.externalJobId);
            assertEquals("fixed-job", saved.externalJobName);
            assertEquals("VEEAM_HOST_JOB_V1", saved.transferProtocol);
            throw new CloudRuntimeException("Detach is not confirmed");
        }).when(transfer).finalizeFailed(backup);
        ReflectionTestUtils.invokeMethod(service, "reconcileFailedBackup", backup, host, manifest, transfer);
        verify(transfer).finalizeFailed(backup);
        verify(transfer, never()).beforeSourceStart(any());
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "CLEANUP_FAILED".equals(((AblestackVolumeStagingCommand) command).getAction())));
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
    }

    @Test
    public void checkpointPersistencePrecedesHostDirectoryRemovalAndFailureBlocksDeletion() throws Exception {
        prepareFinalization();
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("Checkpoint DB write failed")).when(transfer).completed(backup);
        ReflectionTestUtils.invokeMethod(service, "finalizeBackup", backup, host, manifest, transfer);
        verify(agentManager, never()).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "FINALIZE_BACKUP".equals(((AblestackVolumeStagingCommand) command).getAction())));
        verify(backup, never()).setStatus(Backup.Status.BackedUp);
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
    }

    @Test
    public void completeDirectoryRemovalIsRequiredBeforeCompletionAndCapacityRelease() throws Exception {
        prepareFinalization();
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "finalizeBackup", backup, host, manifest, transfer);
        }
        InOrder order = inOrder(transfer, agentManager, backup);
        order.verify(transfer).completed(backup);
        order.verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "FINALIZE_BACKUP".equals(((AblestackVolumeStagingCommand) command).getAction())));
        order.verify(backup).setStatus(Backup.Status.BackedUp);
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals("RELEASED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
    }

    @Test public void completedCopyTrackingUsesItsOwnPoolWithoutAHostOrAnotherAdmission() throws Exception {
        prepare("ablestack-netbackup");
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        java.util.concurrent.ScheduledExecutorService source = mock(java.util.concurrent.ScheduledExecutorService.class);
        java.util.concurrent.ScheduledExecutorService copies = mock(java.util.concurrent.ScheduledExecutorService.class);
        java.util.concurrent.ScheduledFuture<?> future = mock(java.util.concurrent.ScheduledFuture.class);
        Mockito.doReturn(future).when(copies).scheduleWithFixedDelay(any(Runnable.class), eq(1L), eq(30L), eq(java.util.concurrent.TimeUnit.SECONDS));
        ReflectionTestUtils.setField(service, "executor", source);
        ReflectionTestUtils.setField(service, "copyExecutor", copies);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.needsCompletedReconciliation(backup)).thenReturn(true);
        when(transfer.reconcileCompleted(backup)).thenReturn(true, false);
        service.track(backup, null, transfer);
        service.track(backup, null, transfer);
        org.mockito.ArgumentCaptor<Runnable> task = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(copies).scheduleWithFixedDelay(task.capture(), eq(1L), eq(30L), eq(java.util.concurrent.TimeUnit.SECONDS));
        task.getValue().run();
        verify(future, never()).cancel(false);
        task.getValue().run();
        verify(future).cancel(false);
        verify(transfer, Mockito.times(2)).reconcileCompleted(backup);
        Mockito.verifyNoInteractions(source, agentManager);
        assertEquals("ADMITTED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
        verify(detailsDao, never()).addDetail(eq(BACKUP_ID), eq(ThirdPartyBackupAdmission.BACKUP_KEY), anyString(), eq(false));
    }

    @Test public void existingProvidersDoNotStartCompletedCopyPollingByDefault() throws Exception {
        prepare("ablestack-veeam");
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        java.util.concurrent.ScheduledExecutorService source = mock(java.util.concurrent.ScheduledExecutorService.class);
        java.util.concurrent.ScheduledExecutorService copies = mock(java.util.concurrent.ScheduledExecutorService.class);
        ReflectionTestUtils.setField(service, "executor", source);
        ReflectionTestUtils.setField(service, "copyExecutor", copies);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class, Mockito.CALLS_REAL_METHODS);
        service.track(backup, null, transfer);
        Mockito.verifyNoInteractions(source, copies, agentManager);
    }

    private void finalizeUnderLock(ThirdPartyBackupVolumeService.Transfer transfer) {
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "finalizeBackup", backup, host, manifest, transfer);
        }
    }

    @Test
    public void offsiteWaitReleasesOnlyConfirmedLocalStagingAndRetainsLogicalFinalization() throws Exception {
        prepareFinalization("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.prepareStagingRelease(backup)).thenReturn(true);
        doThrow(new CloudRuntimeException("NETBACKUP_SLP_PENDING: duplication is pending")).when(transfer).completed(backup);
        finalizeUnderLock(transfer);
        assertEquals("RELEASED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY));
        assertTrue(persisted.get(ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY).contains("NETBACKUP_SLP_PENDING"));
        verify(backup, never()).setStatus(Backup.Status.BackedUp);
        InOrder order = inOrder(transfer, agentManager, detailsDao);
        order.verify(transfer).prepareStagingRelease(backup);
        order.verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "FINALIZE_BACKUP".equals(((AblestackVolumeStagingCommand) command).getAction())));
        order.verify(detailsDao).addDetail(BACKUP_ID, ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY, "COMPLETED", false);
        order.verify(transfer).completed(backup);
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
    }

    @Test
    public void offsiteWaitResumesFromPersistedLocalCompletionWithoutContactingTheHost() throws Exception {
        prepareFinalization("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.prepareStagingRelease(backup)).thenReturn(true);
        doThrow(new CloudRuntimeException("NETBACKUP_SLP_PENDING: duplication is pending")).when(transfer).completed(backup);
        finalizeUnderLock(transfer);
        loaded.clear();
        loaded.putAll(persisted);
        Mockito.clearInvocations(agentManager);
        ThirdPartyBackupVolumeService.Transfer resumed = mock(ThirdPartyBackupVolumeService.Transfer.class);
        // A fresh service has no in-memory knowledge of the prior Host cleanup.
        ThirdPartyBackupVolumeServiceImpl restarted = new ThirdPartyBackupVolumeServiceImpl();
        ReflectionTestUtils.setField(restarted, "backupDao", backupDao);
        ReflectionTestUtils.setField(restarted, "backupDetailsDao", detailsDao);
        ReflectionTestUtils.setField(restarted, "agentManager", agentManager);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            assertTrue(restarted.reconcile(backup, null, resumed));
        }
        verify(resumed).completed(backup);
        verify(resumed, never()).prepareStagingRelease(any());
        verify(resumed, never()).backup(any(), Mockito.anyBoolean());
        Mockito.verifyNoInteractions(agentManager);
        verify(backup).setStatus(Backup.Status.BackedUp);
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY));
        assertEquals("RELEASED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
    }

    @Test
    public void checkpointFailureBeforeEarlyStagingReleaseKeepsTheSlot() throws Exception {
        prepareFinalization("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.prepareStagingRelease(backup)).thenThrow(new CloudRuntimeException("Checkpoint DB write failed"));
        finalizeUnderLock(transfer);
        Mockito.verifyNoInteractions(agentManager);
        verify(transfer, never()).completed(any());
        assertNull(persisted.get(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
        assertEquals("ADMITTED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
    }

    @Test
    public void earlyReleaseRequiresTheHostsDirectoryRemovalProof() throws Exception {
        prepareFinalization("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.prepareStagingRelease(backup)).thenReturn(true);
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class))).thenAnswer(call ->
                new Answer(call.getArgument(1), true, "{\"backupUuid\":\"backup-id\",\"stagingCleanupState\":\"WAITING\"}"));
        finalizeUnderLock(transfer);
        verify(transfer, never()).completed(any());
        assertNull(persisted.get(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals("ADMITTED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
    }

    @Test
    public void completedTransfersWithoutHostTerminationDoNotReleaseTheSlot() throws Exception {
        prepareFinalization("ablestack-netbackup");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        when(transfer.prepareStagingRelease(backup)).thenReturn(true);
        BackupAnswer running = new BackupAnswer(new AblestackBackupJobStatusCommand(JOB_ID), true, "Host is still finalizing");
        running.setState("RUNNING");
        running.setStep("FINALIZING");
        when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenReturn(running);
        reconcileUnderLock(transfer);
        verify(transfer, never()).prepareStagingRelease(any());
        verify(transfer, never()).completed(any());
        assertNull(persisted.get(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
        assertEquals("ADMITTED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
    }

    @Test
    public void veeamCompletionFailureDoesNotReleaseItsSlotOrRemoveItsStaging() throws Exception {
        prepareFinalization("ablestack-veeam");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        doThrow(new CloudRuntimeException("Veeam job retirement is pending")).when(transfer).completed(backup);
        finalizeUnderLock(transfer);
        verify(transfer).completed(backup);
        Mockito.verifyNoInteractions(agentManager);
        assertEquals("ADMITTED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertNull(persisted.get(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
        verify(backup, never()).setStatus(Backup.Status.BackedUp);
    }

    @Test
    public void veeamCompletionStillPrecedesHostCleanupAndSlotRelease() throws Exception {
        prepareFinalization("ablestack-veeam");
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        finalizeUnderLock(transfer);
        InOrder order = inOrder(transfer, agentManager, detailsDao, backup);
        order.verify(transfer).completed(backup);
        order.verify(agentManager).send(eq(HOST_ID), Mockito.<Command>argThat(command -> command instanceof AblestackVolumeStagingCommand
                && "FINALIZE_BACKUP".equals(((AblestackVolumeStagingCommand) command).getAction())));
        order.verify(detailsDao).addDetail(eq(BACKUP_ID), eq(ThirdPartyBackupAdmission.BACKUP_KEY), anyString(), eq(false));
        order.verify(backup).setStatus(Backup.Status.BackedUp);
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertNull(persisted.get(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
    }

    @Test
    public void qcow2IncrementalTracksParentSourceCleanupAfterSuccessfulFinalization() throws Exception {
        prepareFinalization();
        manifest.getCurrentArtifacts().forEach(artifact -> {
            artifact.checkpointName = "current";
            artifact.parentCheckpointName = "previous";
        });
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "finalizeBackup", backup, host, manifest,
                    mock(ThirdPartyBackupVolumeService.Transfer.class));
        }
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY));
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        verify(backup).setStatus(Backup.Status.BackedUp);
    }

    @Test
    public void legacyHostFinalizationWithoutDirectoryRemovalProofRemainsPending() throws Exception {
        prepareFinalization();
        when(agentManager.send(eq(HOST_ID), any(AblestackVolumeStagingCommand.class)))
                .thenAnswer(invocation -> new Answer(invocation.getArgument(1), true, "Host finalization completed"));
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        ReflectionTestUtils.invokeMethod(service, "finalizeBackup", backup, host, manifest, transfer);
        verify(backup, never()).setStatus(Backup.Status.BackedUp);
        assertEquals("WAITING", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        assertEquals("ADMITTED", new Gson().fromJson(persisted.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class).state);
    }

    @Test
    public void recheckCleansAnOlderCompletedBackupWithoutSubmittingAnotherTransfer() throws Exception {
        prepareFinalization();
        when(backup.getStatus()).thenReturn(Backup.Status.BackedUp);
        ThirdPartyBackupVolumeService.Transfer transfer = mock(ThirdPartyBackupVolumeService.Transfer.class);
        AblestackBackupJobStatusCommand statusCommand = new AblestackBackupJobStatusCommand(JOB_ID);
        BackupAnswer completed = new BackupAnswer(statusCommand, true, "Engine terminated");
        completed.setState("COMPLETED");
        when(agentManager.send(eq(HOST_ID), any(AblestackBackupJobStatusCommand.class))).thenReturn(completed);
        GlobalLock lock = mock(GlobalLock.class);
        when(lock.lock(Mockito.anyInt())).thenReturn(true);
        try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class);
                MockedStatic<Transaction> transactions = Mockito.mockStatic(Transaction.class)) {
            locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
            transactions.when(() -> Transaction.execute(Mockito.<TransactionCallback<Boolean>>any()))
                    .thenAnswer(invocation -> invocation.<TransactionCallback<Boolean>>getArgument(0).doInTransaction(null));
            ReflectionTestUtils.invokeMethod(service, "manageBackup", backup, host, "RECHECK", null, null, transfer);
        }
        verify(transfer).completed(backup);
        verify(transfer, never()).backup(any(), Mockito.anyBoolean());
        assertEquals("COMPLETED", persisted.get(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
    }
}
