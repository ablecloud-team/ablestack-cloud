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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.inject.Inject;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.manager.Commands;
import com.cloud.host.Host;
import com.cloud.utils.component.ManagerBase;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.dao.VMInstanceDao;
import com.google.gson.Gson;
import org.apache.cloudstack.api.response.BackupStagingInfoResponse;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;

/** Every successful artifact is persisted before the Host is allowed to remove its staged image. */
public class ThirdPartyBackupVolumeServiceImpl extends ManagerBase implements ThirdPartyBackupVolumeService {
    // This is the start acknowledgment budget, independent of the engine's backup IO timeout.
    private static final int BACKUP_START_RESPONSE_WAIT_SECONDS = 15;
    private static final int RESTORE_ACK_REJECTION_LIMIT = 3;
    private static final long RESTORE_ACK_RETRY_MS = TimeUnit.SECONDS.toMillis(10);
    private static final long RESTORE_ACK_RESPONSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(5);
    private static final String VEEAM_RETENTION_MANAGED = "veeam.mold.retention.managed";
    private static final String VEEAM_RETENTION_COMPLETED_AT = "veeam.mold.retention.completed.at";
    private static final String VEEAM_RETENTION_EXPIRED = "veeam.mold.retention.expired";
    @Inject private AgentManager agentManager;
    @Inject private BackupDao backupDao;
    @Inject private BackupDetailsDao backupDetailsDao;
    @Inject private ThirdPartyBackupStagingService stagingService;
    @Inject private com.cloud.host.dao.HostDao hostDao;
    @Inject private com.cloud.storage.dao.StoragePoolHostDao poolHostDao;
    @Inject private VMInstanceDao vmDao;
    @Inject private com.cloud.storage.dao.VolumeDao volumeDao;
    @Inject private com.cloud.vm.dao.VMInstanceDetailsDao vmDetailsDao;
    @Inject private BackupVolumeAllocationService volumeAllocationService;
    @Inject private AblestackSharedRawBackupService sharedRaw;
    @Inject private com.cloud.user.ResourceLimitService resourceLimitService;
    private final Map<Long, java.util.concurrent.ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.ScheduledFuture<?>> restores = new ConcurrentHashMap<>();
    private final Map<Long, java.util.concurrent.ScheduledFuture<?>> sourceCleanups = new ConcurrentHashMap<>();
    private final Map<Long, java.util.concurrent.ScheduledFuture<?>> completedCopies = new ConcurrentHashMap<>();
    private ScheduledExecutorService executor;
    private ScheduledExecutorService restoreExecutor;
    private ScheduledExecutorService cleanupExecutor;
    private ScheduledExecutorService copyExecutor;
    private boolean recoveredCompletedJobRecords;

    private static final String MANUAL_INSPECTION_KEY = "thirdparty.staging.manual.inspection";

    private ThirdPartyExternalRestoreCleanup externalRestoreCleanup() {
        return new ThirdPartyExternalRestoreCleanup(backupDao, backupDetailsDao, hostDao, vmDao, agentManager, stagingService, this);
    }

    @Override
    public void rejectExternalRestore(Backup backup, String provider, String externalId, String jobId, String reason, String proof) {
        externalRestoreCleanup().record(backup, provider, externalId, jobId, reason, proof);
    }

    @Override
    public void trackExternalRestoreMetadata(Backup backup, String provider, String externalId, String jobId, String proof) {
        externalRestoreCleanup().trackAccepted(backup, provider, externalId, jobId, proof);
    }

    @Override
    public void persistBackupPlan(Backup backup) {
        withStagingConfigurationLock(() -> {
            persistBackupPlanLocked(backup);
            return null;
        });
    }

    private <T> T withStagingConfigurationLock(java.util.function.Supplier<T> action) {
        GlobalLock lock = GlobalLock.getInternLock(ThirdPartyBackupStagingService.CONFIGURATION_LOCK);
        boolean acquired = false;
        try {
            acquired = lock.lock(10);
            if (!acquired) { throw new CloudRuntimeException("Staging configuration is being changed; retry the operation"); }
            return action.get();
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private void persistBackupPlanLocked(Backup backup) {
        if (!ThirdPartyBackupManifest.VOLUME_MODE.equals(backup.getDetail(ThirdPartyBackupManifest.MODE_KEY))) {
            throw new CloudRuntimeException("The backup does not contain a volume staging plan");
        }
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        manifest.validate(false);
        if (!backup.getUuid().equals(manifest.getBackupUuid())) {
            throw new CloudRuntimeException("The volume staging plan belongs to a different backup");
        }
        stagingService.requireEnabled();
        ThirdPartyBackupStagingService.Snapshot configuration = stagingService.captureConfiguration();
        java.nio.file.Path recorded = java.nio.file.Path.of(manifest.getCurrentArtifacts().get(0).path)
                .getParent().getParent().getParent();
        if (configuration == null || !recorded.equals(java.nio.file.Path.of(configuration.rootPath, manifest.getProvider()))) {
            throw new CloudRuntimeException("Staging configuration changed before the backup plan was persisted; retry the backup");
        }
        backup.getDetails().put(ThirdPartyBackupStagingService.SNAPSHOT_KEY, new Gson().toJson(configuration));
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            BackupVO current = backupDao.lockRow(backup.getId(), true);
            if (current == null || current.getRemoved() != null || current.getStatus() != Backup.Status.BackingUp
                    || !current.getUuid().equals(backup.getUuid())) {
                throw new CloudRuntimeException("The backup is no longer available for initial Host dispatch");
            }
            VMInstanceVO sourceVm = vmDao.findById(current.getVmId());
            if (sourceVm == null || (sourceVm.getState() != VirtualMachine.State.Running
                    && sourceVm.getState() != VirtualMachine.State.Stopped)) {
                throw new CloudRuntimeException("VM state changed before backup source protection was registered; retry the backup");
            }
            if (sourceVm.getState() == VirtualMachine.State.Stopped) {
                ThirdPartyBackupManifest.SourceConfiguration source = new ThirdPartyBackupManifest.SourceConfiguration();
                source.vmUuid = sourceVm.getUuid();
                for (String key : java.util.List.of(org.apache.cloudstack.api.ApiConstants.SERVICE_OFFERING_ID,
                        org.apache.cloudstack.api.ApiConstants.TEMPLATE_ID, org.apache.cloudstack.api.ApiConstants.OS_TYPE_ID,
                        org.apache.cloudstack.api.ApiConstants.OS_NAME, org.apache.cloudstack.api.ApiConstants.NICS,
                        org.apache.cloudstack.api.ApiConstants.VM_SETTINGS)) {
                    String value = backup.getDetail(key);
                    if (value != null) { source.details.put(key, value); }
                }
                manifest.setSourceConfiguration(source);
                backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
            }
            backupDao.loadDetails(current);
            if (StringUtils.isNotBlank(current.getDetail(ThirdPartyBackupManifest.MODE_KEY))) {
                throw new CloudRuntimeException("The initial volume backup plan is already persisted");
            }
            for (Backup other : backupDao.listByVmId(current.getZoneId(), current.getVmId())) {
                if (other.getId() == current.getId()) { continue; }
                backupDao.loadDetails((BackupVO) other);
                if (ThirdPartyBackupManifest.VOLUME_MODE.equals(other.getDetail(ThirdPartyBackupManifest.MODE_KEY))
                        && (other.getStatus() == Backup.Status.BackingUp
                                || (isFailedPipeline(other) && ThirdPartyBackupVolumeService.needsBackupCleanup(other)))) {
                    throw new CloudRuntimeException("The previous volume backup must confirm termination and staging cleanup before another attempt");
                }
            }
            BackupVO update = backupDao.createForUpdate(current.getId());
            update.setBackedUpVolumes(new Gson().toJson(backup.getBackedUpVolumes()));
            update.setDetails(new java.util.HashMap<>(backup.getDetails()));
            if (!backupDao.update(current.getId(), update)) {
                throw new CloudRuntimeException("Unable to persist the volume backup plan");
            }
            backupDetailsDao.addDetail(current.getId(), AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL,
                    Boolean.TRUE.toString(), false);
            ThirdPartyBackupStart.Operation start = new ThirdPartyBackupStart.Operation();
            start.plan = new ThirdPartyBackupStart.Plan();
            start.plan.jobId = current.getUuid();
            if (current.getHostId() == null) { throw new CloudRuntimeException("Backup Worker Host is missing"); }
            start.plan.hostId = current.getHostId();
            start.plan.backupPath = current.getExternalId().split(",", 2)[0];
            start.plan.manifest = new Gson().fromJson(manifest.toJson(), ThirdPartyBackupManifest.class);
            start.plan.protectStoppedSource = sourceVm.getState() == VirtualMachine.State.Stopped && manifest.getOfflineGuard() == null
                    && manifest.getVolumes().stream().noneMatch(volume -> AblestackSharedRawBackup.ENGINE.equals(volume.engine));
            start.state = "PREPARING";
            start.createdAt = System.currentTimeMillis();
            saveBackupStart(current.getId(), start);
            return true;
        });
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL, Boolean.TRUE.toString());
    }

    private ThirdPartyBackupStart.Operation readBackupStart(long id) {
        BackupDetailVO detail = backupDetailsDao.findDetail(id, ThirdPartyBackupStart.DETAIL_KEY);
        if (detail == null) { return null; }
        ThirdPartyBackupStart.Operation start = new Gson().fromJson(detail.getValue(), ThirdPartyBackupStart.Operation.class);
        if (start == null || start.plan == null || start.plan.version != ThirdPartyBackupStart.VERSION
                || (start.plan.nasSource != null ? !start.plan.validNasSource() : start.plan.manifest == null
                        || !java.util.Objects.equals(start.plan.jobId, start.plan.manifest.getBackupUuid()))
                || StringUtils.isBlank(start.plan.jobId) || start.plan.hostId <= 0
                || StringUtils.isBlank(start.plan.backupPath) || start.createdAt <= 0
                || start.cancelRequestedAt < 0 || start.cancelConfirmedAt < 0
                || (start.cancelConfirmedAt > 0 && start.cancelRequestedAt == 0)
                || !java.util.Set.of("PREPARING", "PREPARED", "SUBMISSION_PENDING", "STARTED", "START_FAILED")
                        .contains(StringUtils.defaultString(start.state))) {
            throw new CloudRuntimeException("Persisted backup start ownership is unconfirmed");
        }
        return start;
    }

    private void saveBackupStart(long id, ThirdPartyBackupStart.Operation start) {
        backupDetailsDao.addDetail(id, ThirdPartyBackupStart.DETAIL_KEY, new Gson().toJson(start), false);
    }

    @Override
    public void prepareNasBackupSource(Backup backup, ThirdPartyBackupStart.Plan plan) {
        if (plan == null || !plan.validNasSource() || !backup.getUuid().equals(plan.jobId)
                || !java.util.Objects.equals(backup.getHostId(), plan.hostId) || !backup.getExternalId().equals(plan.backupPath)) {
            throw new CloudRuntimeException("NAS source protection differs from its backup request");
        }
        VMInstanceVO vm = vmDao.findById(backup.getVmId());
        if (vm == null || vm.getState() != VirtualMachine.State.Stopped || !vm.getInstanceName().equals(plan.sourceVmName())) {
            throw new CloudRuntimeException("Stopped NAS source VM changed before backup preparation");
        }
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            BackupVO current = backupDao.lockRow(backup.getId(), true);
            if (current == null || current.getRemoved() != null || current.getStatus() != Backup.Status.BackingUp
                    || !current.getUuid().equals(plan.jobId) || !java.util.Objects.equals(current.getHostId(), plan.hostId)) {
                throw new CloudRuntimeException("NAS backup is no longer available for source preparation");
            }
            ThirdPartyBackupStart.Operation existing = readBackupStart(backup.getId());
            if (existing != null) {
                if (!new Gson().toJsonTree(existing.plan).equals(new Gson().toJsonTree(plan))) {
                    throw new CloudRuntimeException("NAS source protection is already registered for a different request");
                }
                return true;
            }
            ThirdPartyBackupStart.Operation start = new ThirdPartyBackupStart.Operation();
            start.plan = plan;
            start.state = "PREPARING";
            start.createdAt = System.currentTimeMillis();
            saveBackupStart(backup.getId(), start);
            return true;
        });
        if (backup instanceof BackupVO) {
            Map<String, String> local = new java.util.HashMap<>(backup.getDetails() == null ? Map.of() : backup.getDetails());
            local.put(ThirdPartyBackupStart.DETAIL_KEY, new Gson().toJson(readBackupStart(backup.getId())));
            ((BackupVO) backup).setDetails(local);
        }
        try {
            ThirdPartyBackupStart.Receipt receipt = backupStartControl(hostDao.findById(plan.hostId), plan, "BACKUP_START_PREPARE");
            if (!"PREPARED".equals(receipt.state)) { throw new CloudRuntimeException("NAS backup start was already dispatched or fenced"); }
        } catch (Exception e) { throw new CloudRuntimeException("Stopped NAS source preparation is unconfirmed", e); }
    }

    @Override
    public boolean isNasBackupSourceReleased(Backup backup) {
        try {
            ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
            if (start == null || start.plan.nasSource == null) { return true; }
            requireSourceReleased(backup, start.plan);
            return true;
        } catch (Exception e) { logger.debug("NAS backup [{}] source release is pending", backup.getUuid(), e); return false; }
    }

    @Override
    public boolean cleanupNasBackupSource(Backup backup) {
        try {
            ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
            if (start == null || start.plan.nasSource == null) { return true; }
            // Cancellation/failure cleanup removes Host job files after source release is verified.
            // Reuse that exact release proof on deletion instead of requiring the removed worker state.
            boolean terminalCleanupComplete = (backup.getStatus() == Backup.Status.Canceled
                    || backup.getStatus() == Backup.Status.Failed || backup.getStatus() == Backup.Status.Error)
                    && "COMPLETED".equals(backup.getDetail(AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL));
            if ((backup.getStatus() == Backup.Status.BackedUp || terminalCleanupComplete)
                    && isNasBackupSourceReleased(backup)) { return true; }
            Host host = hostDao.findById(start.plan.hostId);
            ThirdPartyBackupStart.Receipt receipt = backupStartControl(host, start.plan, "BACKUP_START_PREPARE");
            if (!"STARTED".equals(receipt.state)) {
                receipt = backupStartControl(host, start.plan, "BACKUP_START_ABORT");
            }
            if ("STARTED".equals(receipt.state)) {
                AblestackVolumeStagingCommand cleanup = new AblestackVolumeStagingCommand(start.plan.jobId,
                        "NAS_SOURCE_CLEANUP", -1, new Gson().toJson(start.plan));
                cleanup.setWait(300);
                Answer answer = agentManager.send(start.plan.hostId, cleanup);
                if (answer == null || !answer.getResult()) { return false; }
            } else if (!"START_FAILED".equals(receipt.state)) { return false; }
            requireSourceReleased(backup, start.plan);
            return true;
        } catch (Exception e) { logger.warn("NAS backup [{}] source cleanup remains unconfirmed", backup.getUuid(), e); return false; }
    }

    private void saveBackupStartReason(long id, String reason) {
        ThirdPartyBackupStart.Operation start = readBackupStart(id);
        if (start == null || "STARTED".equals(start.state) || "START_FAILED".equals(start.state)) { return; }
        start.reason = StringUtils.defaultIfBlank(reason, "Backup start confirmation is pending");
        saveBackupStart(id, start);
    }

    @Override
    public void recordBackupStartUnconfirmed(Backup backup, String reason) {
        recordBackupDispatchResponse(backup, reason, false);
    }

    private void recordBackupDispatchReturned(Backup backup) {
        recordBackupDispatchResponse(backup, null, true);
    }

    private void recordBackupDispatchResponse(Backup backup, String reason, boolean returned) {
        GlobalLock lock = GlobalLock.getInternLock("backup.volume." + backup.getUuid());
        GlobalLock admission = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
        boolean acquired = false;
        boolean admissionAcquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Backup dispatch response will be reconciled"); }
            // Queue cancellation writes the same start record under the admission lock. Read it
            // again while holding both locks so a late response cannot erase its cancel intent.
            admissionAcquired = admission.lock(5);
            if (!admissionAcquired) { throw new CloudRuntimeException("Backup dispatch response is waiting for staging admission"); }
            ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
            if (start == null || "STARTED".equals(start.state) || "START_FAILED".equals(start.state)) { return; }
            if (returned) {
                if (!"SUBMISSION_PENDING".equals(start.state)) { return; }
                start.dispatchReturnedAt = System.currentTimeMillis();
            } else {
                start.reason = StringUtils.defaultIfBlank(reason, "Backup start confirmation is pending");
            }
            saveBackupStart(backup.getId(), start);
        } finally {
            if (admissionAcquired) { admission.unlock(); }
            admission.releaseRef();
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private ThirdPartyBackupStart.Receipt backupStartControl(Host host, ThirdPartyBackupStart.Plan plan, String action)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        if (host == null || host.getId() != plan.hostId) { throw new CloudRuntimeException("Backup start Worker Host differs from the recorded attempt"); }
        AblestackVolumeStagingCommand command = new AblestackVolumeStagingCommand(plan.jobId, action, -1, new Gson().toJson(plan));
        command.setWait(BACKUP_START_RESPONSE_WAIT_SECONDS);
        Answer answer = agentManager.send(host.getId(), command);
        if (answer == null || !answer.getResult() || StringUtils.isBlank(answer.getDetails())) {
            throw new CloudRuntimeException(answer == null ? "Host did not confirm backup start control" : answer.getDetails());
        }
        ThirdPartyBackupStart.Receipt receipt = new Gson().fromJson(answer.getDetails(), ThirdPartyBackupStart.Receipt.class);
        if (receipt == null || receipt.version != ThirdPartyBackupStart.VERSION || receipt.plan == null || receipt.checkedAt <= 0
                || !new Gson().toJsonTree(plan).equals(new Gson().toJsonTree(receipt.plan))
                || !java.util.Set.of("PREPARED", "DISPATCHED", "STARTED", "START_FAILED").contains(StringUtils.defaultString(receipt.state))) {
            throw new CloudRuntimeException("Host backup start proof differs from the recorded dispatch");
        }
        return receipt;
    }

    @Override
    public void dispatchBackup(Backup backup, Host host, com.cloud.agent.api.Command command, Transfer transfer) {
        GlobalLock lock = GlobalLock.getInternLock("backup.volume." + backup.getUuid());
        boolean acquired = false;
        boolean prepared = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Backup dispatch is being reconciled; no new command was sent"); }
            ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
            if (start == null || !backup.getUuid().equals(start.plan.jobId) || !"PREPARING".equals(start.state)) {
                throw new CloudRuntimeException("Backup dispatch is already recorded or permanently blocked");
            }
            if (start.cancelRequestedAt > 0) { throw new CloudRuntimeException("Backup cancellation is pending; no start command was sent"); }
            requireBackupWorker(backup, host);
            if (start.plan.manifest.getVolumes().stream().anyMatch(volume -> volume.allocation != null
                    && "GFS2".equals(volume.allocation.backend) && "raw".equals(volume.allocation.format))) {
                java.util.List<com.cloud.storage.VolumeVO> currentVolumes = new java.util.ArrayList<>(volumeDao.findByInstance(backup.getVmId()));
                currentVolumes.sort(java.util.Comparator.comparing(com.cloud.storage.Volume::getDeviceId));
                if (currentVolumes.size() != start.plan.manifest.getVolumes().size()) throw new CloudRuntimeException("Offline RAW source disk inventory changed");
                for (int i = 0; i < currentVolumes.size(); i++) {
                    var current = currentVolumes.get(i); var recorded = start.plan.manifest.getVolumes().get(i);
                    if (!current.getUuid().equals(recorded.uuid) || current.getSize() != recorded.provisionedBytes
                            || !java.util.Objects.equals(current.getDeviceId(), recorded.deviceId))
                        throw new CloudRuntimeException("Offline RAW source disk identity changed");
                }
                start.plan.manifest.setOfflineGuard(volumeAllocationService.protectBackup(backup, host, currentVolumes));
                // Offline RAW owns the existing shared-file guard; it does not enter the QCOW2/RBD source fence.
                start.plan.protectStoppedSource = false;
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.DETAIL_KEY, start.plan.manifest.toJson(), false);
                saveBackupStart(backup.getId(), start);
            }
            registerAdmission(backup.getId(), host, backup.getUuid(), "BACKUP");
            ThirdPartyBackupStart.Receipt receipt = backupStartControl(host, start.plan, "BACKUP_START_PREPARE");
            if (!"PREPARED".equals(receipt.state)) { throw new CloudRuntimeException("Backup start preparation was not accepted"); }
            start.state = "PREPARED";
            start.checkedAt = receipt.checkedAt;
            saveBackupStart(backup.getId(), start);
            String json = new Gson().toJson(start.plan);
            if (command instanceof AblestackCommvaultTakeBackupCommand) { ((AblestackCommvaultTakeBackupCommand) command).setVolumeStagingManifest(start.plan.manifest.toJson()); }
            else if (command instanceof AblestackNetBackupTakeBackupCommand) { ((AblestackNetBackupTakeBackupCommand) command).setVolumeStagingManifest(start.plan.manifest.toJson()); }
            else if (command instanceof AblestackVeeamTakeBackupCommand) { ((AblestackVeeamTakeBackupCommand) command).setVolumeStagingManifest(start.plan.manifest.toJson()); }
            if (command instanceof AblestackCommvaultTakeBackupCommand) { ((AblestackCommvaultTakeBackupCommand) command).setVolumeBackupStartPlan(json); }
            else if (command instanceof AblestackNetBackupTakeBackupCommand) { ((AblestackNetBackupTakeBackupCommand) command).setVolumeBackupStartPlan(json); }
            else if (command instanceof AblestackVeeamTakeBackupCommand) { ((AblestackVeeamTakeBackupCommand) command).setVolumeBackupStartPlan(json); }
            else { throw new CloudRuntimeException("Unsupported volume backup dispatch command"); }
            start.state = "SUBMISSION_PENDING";
            start.submittedAt = System.currentTimeMillis();
            start.reason = null;
            // Persist the intent before sending anything that can initialize the Host engine.
            saveBackupStart(backup.getId(), start);
            prepared = true;
        } catch (Exception e) {
            if (acquired) {
                try { saveBackupStartReason(backup.getId(), e.getMessage()); }
                catch (RuntimeException saveFailure) { logger.warn("Unable to persist backup start confirmation reason [{}]", backup.getUuid(), saveFailure); }
            }
            logger.warn("Backup start is unconfirmed [{}]; the same attempt will be reconciled: {}", backup.getUuid(), e.getMessage());
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
        try { track(backup, host, transfer); }
        catch (RuntimeException e) { logger.warn("Backup start tracking will resume during provider reconciliation [{}]", backup.getUuid(), e); }
        if (prepared) {
            // A Host may be stuck in storage IO. Leave the coordinator lock available to
            // cancellation/reconciliation; its durable Host fence rejects a delayed start.
            try {
                Answer[] answers = agentManager.send(host.getId(), new Commands(command), BACKUP_START_RESPONSE_WAIT_SECONDS);
                Answer answer = answers == null || answers.length == 0 ? null : answers[0];
                if (answer == null || !answer.getResult()) {
                    recordBackupStartUnconfirmed(backup, answer == null ? "Host start response was not received" : answer.getDetails());
                }
            } catch (Exception e) {
                try { recordBackupStartUnconfirmed(backup, e.getMessage()); }
                catch (RuntimeException saveFailure) { logger.warn("Unable to persist backup start confirmation reason [{}]", backup.getUuid(), saveFailure); }
                logger.warn("Backup start is unconfirmed [{}]; the same attempt will be reconciled: {}", backup.getUuid(), e.getMessage());
            } finally {
                try { recordBackupDispatchReturned(backup); }
                catch (RuntimeException e) { logger.warn("Backup dispatch response will be reconciled [{}]", backup.getUuid(), e); }
            }
        }
    }

    @Override
    public void reconcileResourceCounts(Backup backup) {
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            // Deletion and other Management Servers lock this same row before accounting.
            BackupVO current = backupDao.lockRow(backup.getId(), true);
            if (current == null || current.getRemoved() != null || current.getStatus() != Backup.Status.BackedUp) { return false; }
            backupDao.loadDetails(current);
            if (!ThirdPartyBackupManifest.VOLUME_MODE.equals(current.getDetail(ThirdPartyBackupManifest.MODE_KEY))
                    || !Boolean.parseBoolean(current.getDetail(AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL))) {
                return false;
            }
            long size = current.getSize() == null ? 0L : current.getSize();
            if (size < 0L) { throw new CloudRuntimeException("The completed backup has an invalid size"); }
            resourceLimitService.incrementResourceCount(current.getAccountId(), com.cloud.configuration.Resource.ResourceType.backup);
            resourceLimitService.incrementResourceCount(current.getAccountId(), com.cloud.configuration.Resource.ResourceType.backup_storage, size);
            backupDetailsDao.removeDetail(current.getId(), AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL);
            return true;
        });
    }

    private BackupVO stagingBackup(long id) {
        BackupVO backup = backupDao.findById(id);
        if (backup == null) { throw new CloudRuntimeException("Selected backup no longer exists"); }
        backupDao.loadDetails(backup);
        if (!ThirdPartyBackupManifest.VOLUME_MODE.equals(backup.getDetail(ThirdPartyBackupManifest.MODE_KEY))) {
            throw new CloudRuntimeException("This backup does not use the third-party volume staging pipeline");
        }
        return backup;
    }

    private ThirdPartyBackupRestore.Plan restorePlan(Backup backup) {
        ThirdPartyBackupRestore.Plan plan = new Gson().fromJson(backup.getDetail(ThirdPartyBackupRestore.PLAN_KEY),
                ThirdPartyBackupRestore.Plan.class);
        if (plan == null || StringUtils.isBlank(plan.jobId)) { throw new CloudRuntimeException("No staged restore attempt is recorded"); }
        return plan;
    }

    @Override
    public Host getWorkerHost(Backup backup, String operation) {
        admissionKey(operation);
        BackupVO current = stagingBackup(backup.getId());
        if ("RESTORE".equals(operation)) {
            ThirdPartyBackupRestore.Plan plan = restorePlan(current);
            ThirdPartyBackupAdmission.Entry entry = readAdmission(current.getId(), operation);
            String recordedHost = current.getDetail(AblestackBackupFrameworkUtils.RESTORE_HOST_ID_DETAIL);
            String recordedJob = current.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL);
            String cleanupJob = current.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_CLEANUP_ID_DETAIL);
            if (plan.hostId <= 0 || plan.manifest == null || !current.getUuid().equals(plan.manifest.getBackupUuid())
                    || (StringUtils.isNotBlank(recordedHost) && !String.valueOf(plan.hostId).equals(recordedHost))
                    || (StringUtils.isNotBlank(recordedJob) && !plan.jobId.equals(recordedJob))
                    || (StringUtils.isNotBlank(cleanupJob) && !plan.jobId.equals(cleanupJob))
                    || (entry != null && (!operation.equals(entry.operation)
                            || (plan.jobId.equals(entry.jobId) ? entry.hostId != plan.hostId : !"RELEASED".equals(entry.state))))) {
                throw new CloudRuntimeException("Restore plan, tracking and admission Worker Host or attempt disagree");
            }
            return hostDao.findById(plan.hostId);
        }
        ThirdPartyBackupStart.Operation start = readBackupStart(current.getId());
        Long hostId = current.getHostId();
        if (start != null) {
            if (!current.getUuid().equals(start.plan.jobId) || (hostId != null && hostId.longValue() != start.plan.hostId)) {
                throw new CloudRuntimeException("Backup start and recorded Worker Host disagree");
            }
            hostId = start.plan.hostId;
        }
        ThirdPartyBackupAdmission.Entry entry = readAdmission(current.getId(), operation);
        if (entry != null) {
            if (!current.getUuid().equals(entry.jobId) || !"BACKUP".equals(entry.operation) || entry.hostId <= 0
                    || (hostId != null && hostId.longValue() != entry.hostId)) {
                throw new CloudRuntimeException("Backup admission and recorded Worker Host disagree");
            }
            hostId = entry.hostId;
        }
        if (hostId != null) { return hostDao.findById(hostId); }
        // Legacy volume jobs may record only the original Host name/address. Never use the VM's current Host.
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(current.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        String source = manifest.getCurrentArtifacts().get(0).sourceHost;
        Host recorded = hostDao.findByName(source);
        return recorded != null ? recorded : hostDao.findByIp(source);
    }

    private void requireBackupWorker(Backup backup, Host host) {
        Host recorded = getWorkerHost(backup, "BACKUP");
        if (recorded == null || host == null || recorded.getId() != host.getId()) {
            throw new CloudRuntimeException("The recorded backup Worker Host is unavailable or differs from this request; reservations are retained");
        }
    }

    private void requireRestoreWorker(Backup backup, Host host, ThirdPartyBackupRestore.Plan plan) {
        Host recorded = getWorkerHost(backup, "RESTORE");
        if (recorded == null || host == null || recorded.getId() != host.getId() || host.getId() != plan.hostId
                || !new Gson().toJson(plan).equals(new Gson().toJson(restorePlan(stagingBackup(backup.getId()))))) {
            throw new CloudRuntimeException("The recorded restore Worker Host or plan differs from this request; reservations are retained");
        }
    }

    private String stagingAttempt(Backup backup, String operation) {
        admissionKey(operation);
        return "RESTORE".equals(operation) ? restorePlan(backup).jobId : backup.getUuid();
    }

    private boolean hostTerminal(Host host, String operation, String jobId) throws Exception {
        Answer answer = agentManager.send(host.getId(), "RESTORE".equals(operation)
                ? new AblestackRestoreJobStatusCommand(jobId, null, 0) : new AblestackBackupJobStatusCommand(jobId));
        return answer instanceof BackupAnswer && answer.getResult()
                && java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED")
                        .contains(StringUtils.defaultString(((BackupAnswer) answer).getState()));
    }

    @Override
    public BackupStagingInfoResponse inspect(Backup backup, String operation, String stagingJobId) {
        BackupVO current = stagingBackup(backup.getId());
        String jobId = stagingAttempt(current, operation);
        if ("BACKUP".equals(operation) && StringUtils.isNotBlank(stagingJobId) && !jobId.equals(stagingJobId)) {
            throw new CloudRuntimeException("Backup staging attempt does not match the selected backup");
        }
        GlobalLock lock = GlobalLock.getInternLock("RESTORE".equals(operation)
                ? ThirdPartyBackupRestore.lockName(jobId) : "backup.volume." + jobId);
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Staging job is being reconciled; retry shortly"); }
            current = stagingBackup(backup.getId());
            if (!jobId.equals(stagingAttempt(current, operation))) { throw new CloudRuntimeException("Staging attempt changed; refresh its details"); }
            return inspectLocked(current, operation, stagingJobId);
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private ThirdPartyBackupRestore.Operation recordedRestoreOperation(Backup backup, String jobId) {
        BackupDetailVO detail = backupDetailsDao.findDetail(backup.getId(), ThirdPartyBackupRestore.operationKey(jobId));
        if (detail == null) { throw new CloudRuntimeException("Selected restore attempt has no recorded history"); }
        ThirdPartyBackupRestore.Operation operation = new Gson().fromJson(detail.getValue(), ThirdPartyBackupRestore.Operation.class);
        if (operation == null || operation.plan == null || !jobId.equals(operation.plan.jobId)) {
            throw new CloudRuntimeException("Restore history does not match the selected attempt");
        }
        return readRestoreOperation(backup, operation.plan);
    }

    private java.util.List<BackupStagingInfoResponse.RestoreAttemptInfo> restoreAttempts(Backup backup, ThirdPartyBackupRestore.Plan current) {
        java.util.List<BackupStagingInfoResponse.RestoreAttemptInfo> attempts = new java.util.ArrayList<>();
        for (BackupDetailVO detail : backupDetailsDao.listDetails(backup.getId())) {
            if (detail.getName().startsWith(ThirdPartyExternalRestore.PREFIX)) { continue; }
            if (!detail.getName().startsWith(ThirdPartyBackupRestore.HISTORY_PREFIX) || !detail.getName().endsWith(".operation")) { continue; }
            ThirdPartyBackupRestore.Operation operation = new Gson().fromJson(detail.getValue(), ThirdPartyBackupRestore.Operation.class);
            if (operation == null || operation.plan == null || StringUtils.isBlank(operation.plan.jobId)
                    || !detail.getName().equals(ThirdPartyBackupRestore.operationKey(operation.plan.jobId))) {
                throw new CloudRuntimeException("Invalid restore operation history key");
            }
            operation = readRestoreOperation(backup, operation.plan);
            BackupStagingInfoResponse.RestoreAttemptInfo attempt = new BackupStagingInfoResponse.RestoreAttemptInfo();
            attempt.stagingjobid = operation.plan.jobId;
            attempt.hostname = operation.plan.hostName;
            attempt.createdat = historyDate(operation.createdAt);
            attempt.cleanupstate = operation.cleanupState;
            attempt.hoststate = operation.hostState;
            attempt.vmrestoreoutcome = operation.vmResult == null ? "NOT_RECORDED" : operation.vmResult.outcome;
            attempt.current = current.jobId.equals(attempt.stagingjobid);
            attempts.add(attempt);
        }
        if (attempts.stream().noneMatch(attempt -> attempt.current)) {
            BackupStagingInfoResponse.RestoreAttemptInfo attempt = new BackupStagingInfoResponse.RestoreAttemptInfo();
            attempt.stagingjobid = current.jobId;
            attempt.hostname = current.hostName;
            attempt.cleanupstate = backup.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY);
            attempt.current = true;
            attempts.add(attempt);
        }
        attempts.sort(java.util.Comparator.comparing((BackupStagingInfoResponse.RestoreAttemptInfo attempt) -> attempt.current).reversed()
                .thenComparing(attempt -> attempt.createdat, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())));
        return attempts;
    }

    private BackupStagingInfoResponse inspectLocked(BackupVO backup, String operation) {
        return inspectLocked(backup, operation, null);
    }

    private BackupStagingInfoResponse inspectLocked(BackupVO backup, String operation, String stagingJobId) {
        BackupStagingInfoResponse info = new BackupStagingInfoResponse();
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        ThirdPartyBackupRestore.Plan plan = "RESTORE".equals(operation) ? restorePlan(backup) : null;
        ThirdPartyBackupRestore.Operation recorded = null;
        if (plan != null) {
            info.restoreattempt = restoreAttempts(backup, plan);
            info.historical = StringUtils.isNotBlank(stagingJobId) && !plan.jobId.equals(stagingJobId);
            recorded = info.historical ? recordedRestoreOperation(backup, stagingJobId) : readRestoreOperation(backup, plan);
            if (recorded != null) { plan = recorded.plan; }
            manifest = plan.manifest;
        }
        info.id = backup.getUuid();
        info.deletionpending = ThirdPartyBackupVolumeService.isDeletionPending(backup);
        info.operation = operation;
        info.stagingjobid = plan == null ? backup.getUuid() : plan.jobId;
        info.provider = manifest.getProvider();
        info.vmname = manifest.getVmName();
        info.targetvmname = plan == null ? null : plan.targetVmName;
        info.timestamp = manifest.getTimestamp();
        info.checkedat = new java.util.Date();
        if (recorded != null) {
            info.startstate = recorded.startState;
            info.startreason = recorded.startFailureReason;
            info.startsubmittedat = historyDate(recorded.startSubmittedAt);
            info.startcheckedat = historyDate(recorded.startCheckedAt);
            info.cancelrequestedat = historyDate(recorded.cancelRequestedAt);
            info.cancelconfirmedat = historyDate(recorded.cancelConfirmedAt);
            info.cancelreason = recorded.cancelReason;
        } else if (plan == null) {
            ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
            if (start != null) {
                info.startstate = start.state;
                info.startreason = start.reason;
                info.startsubmittedat = historyDate(start.submittedAt);
                info.startcheckedat = historyDate(start.checkedAt);
                info.cancelrequestedat = historyDate(start.cancelRequestedAt);
                info.cancelconfirmedat = historyDate(start.cancelConfirmedAt);
                info.cancelreason = start.cancelReason;
            }
        }
        if (plan != null) {
            info.vmrestore = new BackupStagingInfoResponse.VmRestoreInfo(recorded == null ? null : recorded.vmResult,
                    recorded == null ? 0 : recorded.vmResultCheckedAt, recorded == null ? null : recorded.vmResultError);
        }
        info.destination = plan == null ? java.nio.file.Path.of(manifest.getCurrentArtifacts().get(0).path).getParent().toString() : plan.destination;
        info.cleanupstate = info.historical ? recorded.cleanupState : backup.getDetail(
                plan == null ? ThirdPartyBackupManifest.CLEANUP_STATE_KEY : ThirdPartyBackupRestore.CLEANUP_STATE_KEY);
        info.cleanupreason = info.historical ? recorded.cleanupReason : backup.getDetail(
                plan == null ? ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY : ThirdPartyBackupRestore.CLEANUP_DETAILS_KEY);
        if (plan == null) {
            info.sourcecleanupstate = backup.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY);
            info.sourcecleanupreason = backup.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_DETAILS_KEY);
            info.jobcleanupstate = backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY);
            info.jobcleanupreason = backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_DETAILS_KEY);
            info.finalizationstate = backup.getDetail(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY);
            info.finalizationreason = backup.getDetail(ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY);
            String retentionJson = backup.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY);
            if (StringUtils.isNotBlank(retentionJson)) {
                try {
                    com.google.gson.JsonObject retention = new Gson().fromJson(retentionJson, com.google.gson.JsonObject.class);
                    info.retentionstate = retention.has("state") ? retention.get("state").getAsString() : "UNKNOWN";
                    info.retentionreason = retention.has("reason") ? retention.get("reason").getAsString() : null;
                    info.retentionuntil = retention.has("protectedUntil") ? retention.get("protectedUntil").getAsString() : null;
                } catch (RuntimeException e) {
                    info.retentionstate = "UNKNOWN";
                    info.retentionreason = "NetBackup retention protection record cannot be read";
                }
            }
            try {
                ThirdPartyBackupCopies.State copies = ThirdPartyBackupCopies.read(backup);
                if (copies != null) { info.copystatus = new org.apache.cloudstack.api.response.BackupCopyStatusResponse(copies); }
            } catch (RuntimeException e) {
                ThirdPartyBackupCopies.State unknown = new ThirdPartyBackupCopies.State();
                unknown.primaryReason = e.getMessage(); unknown.offsiteReason = e.getMessage();
                info.copystatus = new org.apache.cloudstack.api.response.BackupCopyStatusResponse(unknown);
            }
        }
        ThirdPartyBackupAdmission.Entry entry = info.historical ? null : readAdmission(backup.getId(), operation);
        if (entry != null && info.stagingjobid.equals(entry.jobId)) {
            info.stagingqueue = new org.apache.cloudstack.api.response.BackupStagingQueueResponse(entry);
        }
        BackupStagingInfoResponse previous = new Gson().fromJson(
                backup.getDetail(MANUAL_INSPECTION_KEY + "." + operation), BackupStagingInfoResponse.class);
        if (previous != null && !info.stagingjobid.equals(previous.stagingjobid)) { previous = null; }
        if (previous != null) { info.reconciliationerror = previous.reconciliationerror; }
        java.util.List<ThirdPartyBackupManifest.Volume> selectedVolumes = new java.util.ArrayList<>();
        if (plan == null) {
            selectedVolumes.addAll(manifest.getVolumes());
            for (int index = 0; index < selectedVolumes.size(); index++) {
                ThirdPartyBackupManifest.Volume volume = selectedVolumes.get(index);
                for (ThirdPartyBackupManifest.Artifact artifact : volume.chain) {
                    info.artifact.add(artifactInfo(artifact, volume.uuid, backup.getUuid().equals(artifact.backupUuid) ? index : null,
                            false, backup.getUuid(), previous));
                }
            }
            if (manifest.getMetadata() != null) {
                info.artifact.add(artifactInfo(manifest.getMetadata(), null, manifest.getVolumes().size(), true, backup.getUuid(), previous));
            }
        } else {
            for (String uuid : plan.volumeUuids) {
                selectedVolumes.add(manifest.getVolumes().stream().filter(volume -> uuid.equals(volume.uuid)).findFirst().orElseThrow());
            }
            Map<Integer, ThirdPartyBackupRestore.Record> records = new java.util.HashMap<>();
            for (ThirdPartyBackupRestore.Record record : restoreRecords(backup, plan)) { records.put(record.request.sequence, record); }
            ThirdPartyBackupRestore.Result legacy = recorded == null ? new Gson().fromJson(
                    backup.getDetail(ThirdPartyBackupRestore.TRANSFER_KEY), ThirdPartyBackupRestore.Result.class) : null;
            for (ThirdPartyBackupRestore.Request request : restoreRequests(plan)) {
                String volume = request.metadata ? null : selectedVolumes.get(request.volumeIndex).uuid;
                BackupStagingInfoResponse.ArtifactInfo artifact = artifactInfo(request.artifact, volume, request.sequence,
                        request.metadata, backup.getUuid(), previous);
                applyRestoreHistory(artifact, request, records.get(request.sequence), recorded, legacy);
                info.artifact.add(artifact);
            }
        }
        info.hoststate = "UNKNOWN";
        info.reservationstate = "UNKNOWN";
        boolean archivedBackup = plan == null && "COMPLETED".equals(info.jobcleanupstate)
                && "COMPLETED".equals(info.finalizationstate) && ThirdPartyBackupManifest.hasCompletedTransfers(backup)
                && entry != null && info.stagingjobid.equals(entry.jobId) && "BACKUP".equals(entry.operation) && "RELEASED".equals(entry.state);
        if (plan == null && (ThirdPartyBackupVolumeService.hasFinalizedBackupStaging(backup)
                        || archivedBackup
                        || ("COMPLETED".equals(info.jobcleanupstate) && isFailedPipeline(backup) && "COMPLETED".equals(info.cleanupstate)
                                && entry != null && info.stagingjobid.equals(entry.jobId) && "RELEASED".equals(entry.state)))) {
            Host worker = getWorkerHost(backup, operation);
            info.hostname = worker == null ? manifest.getCurrentArtifacts().get(0).sourceHost : worker.getName();
            info.hoststate = archivedBackup || ThirdPartyBackupVolumeService.hasFinalizedBackupStaging(backup) ? "COMPLETED"
                    : backup.getStatus() == Backup.Status.Canceled ? "CANCELED" : "FAILED";
            info.step = info.hoststate;
            if ("COMPLETED".equals(info.hoststate)) { info.progress = 100; }
            info.reservationstate = "RELEASED";
            info.reservedbytes = 0L;
            return info;
        }
        boolean restoreCleaned = recorded != null && "COMPLETED".equals(info.cleanupstate)
                && (entry == null || (info.stagingjobid.equals(entry.jobId) && "RELEASED".equals(entry.state)));
        if (info.historical || restoreCleaned) {
            info.hostname = plan.hostName;
            info.hoststate = recordedRestoreState(recorded);
            info.step = info.hoststate.equals(recorded.hostState)
                    ? StringUtils.defaultIfBlank(recorded.hostStep, info.hoststate) : info.hoststate;
            info.hostcheckedat = historyDate(recorded.hostCheckedAt);
            info.hosterror = info.historical ? recorded.hostError : null;
            info.reservationstate = info.historical ? "NOT_QUERIED" : "RELEASED";
            info.reservedbytes = info.historical ? null : 0L;
            if ("COMPLETED".equals(info.hoststate)) { info.progress = 100; }
            // Terminal staging cleanup permits removal of Host job/admission files.
            // Inspect the durable attempt instead of querying those removed files again.
            return info;
        }
        Host host = getWorkerHost(backup, operation);
        if (host == null) { info.hostname = plan == null ? null : plan.hostName; info.hosterror = "Worker Host is no longer registered"; return info; }
        info.hostname = host.getName();
        try {
            Answer answer = agentManager.send(host.getId(), plan == null ? new AblestackBackupJobStatusCommand(info.stagingjobid)
                    : new AblestackRestoreJobStatusCommand(info.stagingjobid, null, 0));
            if (!(answer instanceof BackupAnswer) || !answer.getResult()) {
                throw new CloudRuntimeException(answer == null ? "Host did not respond" : answer.getDetails());
            }
            BackupAnswer status = (BackupAnswer) answer;
            if (plan != null) {
                recordRestoreHost(backup, plan, status, null);
                recorded = readRestoreOperation(backup, plan);
                info.vmrestore = new BackupStagingInfoResponse.VmRestoreInfo(recorded.vmResult, recorded.vmResultCheckedAt, recorded.vmResultError);
                for (BackupStagingInfoResponse.ArtifactInfo artifact : info.artifact) {
                    ThirdPartyBackupRestore.Record record = readRestoreRecord(backup, plan, artifact.index);
                    if (record != null) { applyRestoreHistory(artifact, record.request, record, recorded, null); }
                }
            }
            info.hoststate = status.getState();
            info.hostcheckedat = new java.util.Date();
            info.step = status.getStep();
            info.progress = status.getProgress();
            info.volumeindex = status.getVolumeIndex();
            info.volumecount = status.getVolumeCount();
            if (info.volumeindex != null && info.volumeindex > 0 && info.volumeindex <= selectedVolumes.size()) {
                info.currentvolumeid = selectedVolumes.get(info.volumeindex - 1).uuid;
            }
        } catch (Exception e) {
            info.hosterror = e.getMessage();
            if (plan != null) {
                recordRestoreHost(backup, plan, null, e.getMessage());
                recorded = readRestoreOperation(backup, plan);
                info.vmrestore = new BackupStagingInfoResponse.VmRestoreInfo(recorded.vmResult, recorded.vmResultCheckedAt, recorded.vmResultError);
            }
        }
        try {
            Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(info.stagingjobid, "ADMISSION_INSPECT", -1, null));
            if (answer == null || !answer.getResult()) {
                throw new CloudRuntimeException(answer == null ? "Host reservation query did not respond" : answer.getDetails());
            }
            Map<?, ?> reservation = new Gson().fromJson(answer.getDetails(), Map.class);
            info.reservationstate = (String) reservation.get("state");
            info.reservedbytes = ((Number) reservation.get("reservedBytes")).longValue();
        } catch (Exception e) { info.reservationerror = e.getMessage(); }
        return info;
    }

    private String recordedRestoreState(ThirdPartyBackupRestore.Operation operation) {
        String state = StringUtils.defaultIfBlank(operation.hostState, "UNKNOWN");
        if (java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED").contains(state)) { return state; }
        // Older inspections may have replaced the terminal engine state with UNKNOWN
        // after job-file removal. Recover the display only from a validated final receipt;
        // never use this fallback to authorize cleanup, release or another restore.
        if ("COMPLETED".equals(operation.cleanupState) && operation.vmResult != null) {
            ThirdPartyBackupRestore.VmResult result = operation.vmResult;
            result.validate(operation.plan);
            if ("COMMITTED".equals(result.outcome) && "COMPLETED".equals(result.phase)
                    && "COMPLETED".equals(result.primaryCleanupState)) { return "COMPLETED"; }
            if (("ROLLED_BACK".equals(result.outcome) && "COMPLETED".equals(result.primaryCleanupState))
                    || ("FAILED".equals(result.outcome) && "NOT_REQUIRED".equals(result.primaryCleanupState))) {
                return operation.cancelConfirmedAt > 0 ? "CANCELED" : "FAILED";
            }
        }
        return state;
    }

    private BackupStagingInfoResponse.ArtifactInfo artifactInfo(ThirdPartyBackupManifest.Artifact artifact,
            String volumeId, Integer index, boolean metadata, String backupId, BackupStagingInfoResponse previous) {
        BackupStagingInfoResponse.ArtifactInfo info = new BackupStagingInfoResponse.ArtifactInfo();
        info.index = index;
        info.volumeid = volumeId;
        info.path = artifact.path;
        info.backupid = artifact.backupUuid;
        info.owned = backupId.equals(artifact.backupUuid);
        info.metadata = metadata;
        info.externalid = artifact.externalId;
        info.backuptime = artifact.backupTime;
        info.externaljobid = artifact.jobId;
        info.completed = artifact.completed;
        info.terminal = artifact.externalTerminal || artifact.completed;
        info.submissionpending = artifact.submissionPending;
        info.failure = artifact.externalFailure;
        if (previous != null) {
            previous.artifact.stream().filter(old -> info.path.equals(old.path) && java.util.Objects.equals(info.externalid, old.externalid))
                    .findFirst().ifPresent(old -> {
                        info.availability = old.availability;
                        info.availabilityerror = old.availabilityerror;
                        info.availabilitycheckedat = old.availabilitycheckedat;
                    });
        }
        return info;
    }

    private static java.util.Date historyDate(long timestamp) { return timestamp > 0 ? new java.util.Date(timestamp) : null; }

    private void applyRestoreHistory(BackupStagingInfoResponse.ArtifactInfo info, ThirdPartyBackupRestore.Request request,
            ThirdPartyBackupRestore.Record record, ThirdPartyBackupRestore.Operation operation, ThirdPartyBackupRestore.Result legacy) {
        ThirdPartyBackupRestore.Result result = record == null ? (legacy != null && legacy.sequence == request.sequence ? legacy : null) : record.result;
        info.chainindex = request.metadata ? null : request.chainIndex;
        info.destination = record == null ? request.destination : record.request.destination;
        info.requestrecorded = record != null;
        info.externaljobid = result == null ? null : result.jobId;
        info.completed = result != null && result.completed;
        info.terminal = result != null && (result.externalTerminal || result.completed);
        info.submissionpending = result != null && result.submissionPending;
        info.failure = result == null ? null : result.failure;
        int legacyThrough = operation == null ? (legacy == null ? -1 : legacy.sequence) : operation.legacyThroughSequence;
        info.restorestate = result != null && result.notSubmitted ? "NOT_SUBMITTED" : info.completed ? "COMPLETED" : info.terminal ? "FAILED" : info.submissionpending ? "UNCONFIRMED"
                : StringUtils.isNotBlank(info.externaljobid) ? "RUNNING" : record != null ? "RECORDED"
                : request.sequence <= legacyThrough ? "NOT_RECORDED" : "NOT_STARTED";
        info.submittedat = result == null ? null : historyDate(result.submittedAt);
        if (record != null) {
            info.recordedat = historyDate(record.recordedAt);
            info.completedat = historyDate(record.completedAt);
            info.terminalat = historyDate(record.terminalAt);
            info.acknowledgedat = historyDate(record.acknowledgedAt);
            if (result != null && result.completed) {
                boolean stopped = operation != null && java.util.Set.of("FAILED", "INTERRUPTED", "CANCELED")
                        .contains(StringUtils.defaultString(operation.hostState));
                stopped = stopped || (operation != null && operation.vmResult != null
                        && java.util.Set.of("FAILED", "ROLLED_BACK").contains(StringUtils.defaultString(operation.vmResult.outcome)));
                info.acknowledgmentstate = record.acknowledgmentAbortRequestedAt > 0 ? stopped ? "FAILED" : "STOPPING"
                        : StringUtils.isNotBlank(record.acknowledgmentError) ? "RETRYING"
                        : record.acknowledgedAt > 0 ? "ACKNOWLEDGED" : "WAITING";
                info.acknowledgmenterror = record.acknowledgmentError;
                info.acknowledgmentattempts = record.acknowledgmentFailures;
                info.acknowledgmentretryat = historyDate(record.acknowledgmentRetryAt);
            }
            info.checkedat = historyDate(record.checkedAt);
            info.queryerror = record.queryError;
        }
    }

    @Override
    public BackupStagingInfoResponse manage(Backup backup, Host workerHost, String operation, String jobId,
            String action, Integer artifactIndex, String externalJobId, Transfer transfer, RestoreTransfer restoreTransfer, ArtifactInventory inventory) {
        admissionKey(operation);
        if (!java.util.Set.of("RECHECK", "LINK_JOB", "RETRY_CLEANUP").contains(StringUtils.defaultString(action))) {
            throw new CloudRuntimeException("Staging action must be RECHECK, LINK_JOB or RETRY_CLEANUP");
        }
        if ("LINK_JOB".equals(action) && (artifactIndex == null || StringUtils.isBlank(externalJobId))) {
            throw new CloudRuntimeException("LINK_JOB requires an artifact index and an external Job ID");
        }
        GlobalLock lock = GlobalLock.getInternLock("RESTORE".equals(operation)
                ? ThirdPartyBackupRestore.lockName(jobId) : "backup.volume." + backup.getUuid());
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Staging job is being reconciled; retry shortly"); }
            try (Lease lease = acquireLifecycle(backup.getVmId())) {
                BackupVO current = stagingBackup(backup.getId());
                if (!jobId.equals(stagingAttempt(current, operation))) { throw new CloudRuntimeException("Stale staging attempt; refresh its details"); }
                if ("RETRY_CLEANUP".equals(action) && ("BACKUP".equals(operation)
                        ? !ThirdPartyBackupVolumeService.needsBackupCleanup(current)
                        : "COMPLETED".equals(current.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY)))) {
                    return inspectLocked(current, operation);
                }
                if (ThirdPartyBackupVolumeService.isDeletionPending(current)) {
                    throw new CloudRuntimeException("This backup is being deleted; resume its existing deletion instead");
                }
                Host host = getWorkerHost(current, operation);
                if (host == null && !"RECHECK".equals(action)) { throw new CloudRuntimeException("Worker Host is no longer registered"); }
                if (host != null && (workerHost == null || host.getId() != workerHost.getId())) {
                    throw new CloudRuntimeException("Worker Host changed; refresh the operation before retrying");
                }
                String requeryError = null;
                try {
                    if ("BACKUP".equals(operation)) {
                        manageBackup(current, host, action, artifactIndex, externalJobId, transfer);
                    } else {
                        manageRestore(current, host, action, artifactIndex, externalJobId, restoreTransfer);
                    }
                } catch (Exception e) {
                    if ("RECHECK".equals(action)) { requeryError = e.getMessage(); }
                    else {
                        if ("RETRY_CLEANUP".equals(action)) {
                            if ("RESTORE".equals(operation)) { saveRestoreCleanup(current.getId(), jobId, "WAITING", e.getMessage()); }
                            else if (isFailedPipeline(current)) { saveCleanupState(current.getId(), "WAITING", e.getMessage()); }
                        }
                        throw e;
                    }
                }
                current = stagingBackup(backup.getId());
                BackupStagingInfoResponse info = inspectLocked(current, operation);
                info.reconciliationerror = requeryError;
                if ("RECHECK".equals(action)) {
                    ThirdPartyBackupAdmission.Entry entry = readAdmission(current.getId(), operation);
                    if (entry != null && jobId.equals(entry.jobId) && "ADMITTING".equals(entry.state)
                            && "RESERVED".equals(info.reservationstate)) {
                        observeAdmitted(current.getId(), host, jobId, operation);
                        info.stagingqueue = new org.apache.cloudstack.api.response.BackupStagingQueueResponse(readAdmission(current.getId(), operation));
                    }
                    ThirdPartyBackupManifest manifest = "RESTORE".equals(operation) ? restorePlan(current).manifest
                            : ThirdPartyBackupManifest.fromJson(current.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
                    for (BackupStagingInfoResponse.ArtifactInfo artifact : info.artifact) {
                        artifact.availability = "UNKNOWN";
                        artifact.availabilityerror = null;
                        artifact.availabilitycheckedat = new java.util.Date();
                        ThirdPartyBackupManifest.Artifact source = manifest.getRequiredArtifacts().stream()
                                .filter(value -> value.path.equals(artifact.path)).findFirst().orElseThrow();
                        if (!source.completed || StringUtils.isBlank(source.externalId)) {
                            artifact.availabilityerror = "The backup artifact has no confirmed external catalog reference";
                            continue;
                        }
                        try { artifact.availability = inventory.exists(source) ? "AVAILABLE" : "MISSING"; }
                        catch (RuntimeException e) { artifact.availabilityerror = e.getMessage(); }
                    }
                }
                if ("RESTORE".equals(operation)) {
                    ThirdPartyBackupRestore.Operation recorded = readRestoreOperation(current, restorePlan(current));
                    if (recorded != null) {
                        if (info.hostcheckedat != null && StringUtils.isBlank(info.hosterror)) {
                            recorded.hostState = info.hoststate;
                            recorded.hostCheckedAt = info.hostcheckedat.getTime();
                        }
                        recorded.hostError = info.hosterror;
                        writeRestoreOperation(current.getId(), recorded);
                    }
                }
                // History is already saved per sequence. Do not duplicate it in the inventory cache.
                BackupStagingInfoResponse cached = new BackupStagingInfoResponse();
                cached.stagingjobid = info.stagingjobid;
                cached.reconciliationerror = info.reconciliationerror;
                for (BackupStagingInfoResponse.ArtifactInfo artifact : info.artifact) {
                    BackupStagingInfoResponse.ArtifactInfo inventoryInfo = new BackupStagingInfoResponse.ArtifactInfo();
                    inventoryInfo.path = artifact.path;
                    inventoryInfo.externalid = artifact.externalid;
                    inventoryInfo.availability = artifact.availability;
                    inventoryInfo.availabilityerror = artifact.availabilityerror;
                    inventoryInfo.availabilitycheckedat = artifact.availabilitycheckedat;
                    cached.artifact.add(inventoryInfo);
                }
                backupDetailsDao.addDetail(current.getId(), MANUAL_INSPECTION_KEY + "." + operation, new Gson().toJson(cached), false);
                return info;
            }
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new CloudRuntimeException("Staging reconciliation could not be confirmed: " + e.getMessage(), e); }
        finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private void manageBackup(BackupVO backup, Host host, String action, Integer index, String jobId, Transfer transfer) throws Exception {
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        if ("RECHECK".equals(action) && backup.getStatus() == Backup.Status.BackingUp
                && localFinalizationCompleted(backup) && ThirdPartyBackupManifest.hasCompletedTransfers(backup)) {
            finalizeBackup(backup, host, manifest, transfer);
            return;
        }
        if (!"LINK_JOB".equals(action) && backup.getStatus() == Backup.Status.BackedUp
                && ThirdPartyBackupManifest.hasCompletedTransfers(backup)
                && "COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY))
                && java.util.Set.of("COMPLETED", "NONE").contains(StringUtils.defaultString(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY)))) {
            if ("WAITING".equals(backup.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY))) { trackSourceCleanup(backup.getId()); }
            cleanupSuccessfulBackupRecords(backup, host);
            return;
        }
        if (!"LINK_JOB".equals(action) && host != null
                && (backup.getStatus() == Backup.Status.BackingUp || isFailedPipeline(backup))
                && reconcileBackupStart(backup, host, manifest)) { return; }
        if ("RECHECK".equals(action) && host != null && requestPendingBackupCancellation(backup, host)) { return; }
        java.util.List<ThirdPartyBackupManifest.Artifact> owned = manifest.getOwnedArtifacts();
        if ("LINK_JOB".equals(action)) {
            if (index < 0 || index >= owned.size()) { throw new CloudRuntimeException("Selected owned artifact is unavailable"); }
            ThirdPartyBackupManifest.Artifact artifact = owned.get(index);
            if (artifact.completed || artifact.externalTerminal || artifact.submittedAt <= 0
                    || (!artifact.submissionPending && StringUtils.isBlank(artifact.jobId))) {
                throw new CloudRuntimeException("Only a submitted, unresolved artifact can be connected to an external job");
            }
            if (StringUtils.isNotBlank(artifact.jobId) && !artifact.jobId.startsWith("policy:") && !jobId.equals(artifact.jobId)) {
                throw new CloudRuntimeException("This artifact is already connected to a different external job");
            }
            ThirdPartyBackupManifest.Artifact result = transfer.link(copyArtifact(artifact), artifact == manifest.getMetadata(), jobId);
            if (result == null || !jobId.equals(result.jobId)) { throw new CloudRuntimeException("External Job ID verification failed"); }
            applyRecoveredArtifact(backup, manifest, artifact, result);
        } else if ("RECHECK".equals(action)) {
            java.util.List<String> errors = new java.util.ArrayList<>();
            for (ThirdPartyBackupManifest.Artifact artifact : owned) {
                if (artifact.completed || artifact.externalTerminal || (!artifact.submissionPending && StringUtils.isBlank(artifact.jobId))) { continue; }
                try {
                    ThirdPartyBackupManifest.Artifact result = transfer.recover(copyArtifact(artifact), artifact == manifest.getMetadata());
                    if (result != null && StringUtils.isNotBlank(result.jobId)) { applyRecoveredArtifact(backup, manifest, artifact, result); }
                    else { errors.add("External submission remains unconfirmed: " + artifact.path); }
                } catch (RuntimeException e) { errors.add(artifact.path + ": " + e.getMessage()); }
            }
            if (!errors.isEmpty()) { throw new CloudRuntimeException(String.join("; ", errors)); }
            if (host != null && ThirdPartyBackupManifest.hasCompletedTransfers(backup)
                    && java.util.Set.of(Backup.Status.BackingUp, Backup.Status.BackedUp).contains(backup.getStatus())
                    && !"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))) {
                if (!hostTerminal(host, "BACKUP", backup.getUuid())) {
                    throw new CloudRuntimeException("Host engine termination is unconfirmed; completed staging cleanup remains pending");
                }
                // manage already owns the pipeline/lifecycle locks; do not acquire
                // reconcile's pipeline lock again while repairing an older completion.
                finalizeBackup(backup, host, manifest, transfer);
            }
        } else {
            if (!isFailedPipeline(backup)) { throw new CloudRuntimeException("Only a failed or canceled source pipeline permits staging cleanup retry"); }
            if (!"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))
                    && !hostTerminal(host, "BACKUP", backup.getUuid())) {
                throw new CloudRuntimeException("Host engine termination is unconfirmed; staging reservation is retained");
            }
            reconcileFailedBackup(backup, host, manifest, transfer);
        }
    }

    private ThirdPartyBackupManifest.Artifact copyArtifact(ThirdPartyBackupManifest.Artifact artifact) {
        return new Gson().fromJson(new Gson().toJson(artifact), ThirdPartyBackupManifest.Artifact.class);
    }

    private void applyRecoveredArtifact(BackupVO backup, ThirdPartyBackupManifest manifest,
            ThirdPartyBackupManifest.Artifact artifact, ThirdPartyBackupManifest.Artifact result) {
        if (!artifact.path.equals(result.path) || !artifact.backupUuid.equals(result.backupUuid)
                || !java.util.Objects.equals(artifact.sha256, result.sha256)) {
            throw new CloudRuntimeException("External result does not match the selected volume artifact");
        }
        if (StringUtils.isNotBlank(artifact.jobId) && !artifact.jobId.startsWith("policy:") && !artifact.jobId.equals(result.jobId)) {
            throw new CloudRuntimeException("Recovered external Job ID conflicts with the persisted artifact reference");
        }
        artifact.jobId = result.jobId;
        artifact.sourceHost = result.sourceHost;
        artifact.externalId = result.externalId;
        artifact.backupTime = result.backupTime;
        artifact.setProviderNumber("retentionDays", "ablestack-veeam".equals(manifest.getProvider()) ? result.getProviderNumber("retentionDays") : null);
        artifact.completed = result.completed;
        artifact.externalTerminal = result.externalTerminal || result.completed;
        artifact.externalFailure = result.externalFailure;
        artifact.submissionPending = false;
        artifact.transferProtocol = result.transferProtocol;
        artifact.externalBackupId = result.externalBackupId;
        artifact.externalJobId = result.externalJobId;
        artifact.externalJobName = result.externalJobName;
        backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson(), false);
        backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
    }

    private void manageRestore(BackupVO backup, Host host, String action, Integer index, String jobId, RestoreTransfer transfer) throws Exception {
        ThirdPartyBackupRestore.Plan plan = restorePlan(backup);
        ensureRestoreOperation(backup, plan);
        if (!"LINK_JOB".equals(action) && host != null && reconcilePendingRestoreCancellation(backup, host, plan, transfer)) { return; }
        if ("LINK_JOB".equals(action)) {
            ThirdPartyBackupRestore.Record record = index == null ? null : readRestoreRecord(backup, plan, index);
            if (record == null || !unresolvedRestore(record)) {
                throw new CloudRuntimeException("Only a recorded, submitted and unresolved restore request can be connected");
            }
            if (StringUtils.isNotBlank(record.result.jobId) && !jobId.equals(record.result.jobId)) {
                throw new CloudRuntimeException("This restore request is already connected to a different external job");
            }
            try {
                ThirdPartyBackupRestore.Result result = transfer.link(record.request, copyRestoreResult(record.result), jobId);
                if (result == null || !jobId.equals(result.jobId)) { throw new CloudRuntimeException("External restore Job ID verification failed"); }
                saveRestoreResult(backup, plan, record, result);
            } catch (RuntimeException e) {
                record.checkedAt = System.currentTimeMillis();
                record.queryError = e.getMessage();
                persistRestoreRecord(backup, plan, record);
                throw e;
            }
        } else {
            recoverRestoreRecords(backup, plan, transfer);
            if ("RECHECK".equals(action)) {
                java.util.List<String> errors = new java.util.ArrayList<>();
                for (ThirdPartyBackupRestore.Record record : restoreRecords(backup, plan)) {
                    if (StringUtils.isNotBlank(record.queryError)) { errors.add("Sequence " + record.request.sequence + ": " + record.queryError); }
                    if (StringUtils.isNotBlank(record.acknowledgmentError)) {
                        errors.add("Sequence " + record.request.sequence + ": " + record.acknowledgmentError);
                    }
                }
                if (!errors.isEmpty()) { throw new CloudRuntimeException(String.join("; ", errors)); }
            }
        }
        if ("RETRY_CLEANUP".equals(action)) {
            Answer answer = agentManager.send(host.getId(), new AblestackRestoreJobStatusCommand(plan.jobId, null, 0));
            BackupAnswer status = answer instanceof BackupAnswer && answer.getResult() ? (BackupAnswer) answer : null;
            recordRestoreHost(backup, plan, status, status == null ? "Host restore engine status is unconfirmed" : null);
            if (status != null && "UNKNOWN".equals(status.getState()) && finishUnstartedRestore(backup, host, plan, true)) { return; }
            if (status == null || !java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED")
                    .contains(StringUtils.defaultString(status.getState()))) {
                throw new CloudRuntimeException("Host restore engine termination is unconfirmed; reservation is retained");
            }
            requireRestoreWritersTerminated(backup, plan);
            cleanupRestore(backup, host, plan, transfer);
        }
    }

    private String admissionKey(String operation) {
        if ("BACKUP".equals(operation)) { return ThirdPartyBackupAdmission.BACKUP_KEY; }
        if ("RESTORE".equals(operation)) { return ThirdPartyBackupAdmission.RESTORE_KEY; }
        throw new CloudRuntimeException("Staging operation must be BACKUP or RESTORE");
    }

    private ThirdPartyBackupAdmission.Entry readAdmission(long backupId, String operation) {
        BackupDetailVO detail = backupDetailsDao.findDetail(backupId, admissionKey(operation));
        return detail == null ? null : new Gson().fromJson(detail.getValue(), ThirdPartyBackupAdmission.Entry.class);
    }

    private void saveAdmission(long backupId, ThirdPartyBackupAdmission.Entry entry) {
        backupDetailsDao.addDetail(backupId, admissionKey(entry.operation), new Gson().toJson(entry), false);
    }

    private ThirdPartyBackupAdmission.Entry createAdmission(long backupId, Host host, String jobId, String operation) {
        ThirdPartyBackupAdmission.Entry entry = readAdmission(backupId, operation);
        if (entry != null && jobId.equals(entry.jobId)) {
            if (entry.hostId != host.getId() || !operation.equals(entry.operation)) {
                throw new CloudRuntimeException("Staging registration differs from the recorded Worker Host or operation");
            }
            return entry;
        }
        if (entry != null && !"RELEASED".equals(entry.state)) {
            throw new CloudRuntimeException("The previous staging attempt has not completed cleanup");
        }
        entry = new ThirdPartyBackupAdmission.Entry();
        entry.jobId = jobId;
        entry.operation = operation;
        entry.hostId = host.getId();
        entry.clusterId = host.getClusterId();
        entry.queuedAt = System.currentTimeMillis();
        entry.deadline = entry.queuedAt + TimeUnit.SECONDS.toMillis(BackupManager.ThirdPartyStagingQueueTimeout.value());
        entry.state = "WAITING";
        entry.reason = "PREPARING_ADMISSION";
        saveAdmission(backupId, entry);
        return entry;
    }

    private java.util.List<ThirdPartyBackupAdmission.Entry> admissionEntries() {
        java.util.List<ThirdPartyBackupAdmission.Entry> entries = new java.util.ArrayList<>();
        for (String key : java.util.List.of(ThirdPartyBackupAdmission.BACKUP_KEY, ThirdPartyBackupAdmission.RESTORE_KEY)) {
            for (BackupDetailVO detail : backupDetailsDao.findDetails(key)) {
                entries.add(new Gson().fromJson(detail.getValue(), ThirdPartyBackupAdmission.Entry.class));
            }
        }
        return entries;
    }

    private void registerAdmission(long backupId, Host host, String jobId, String operation) {
        GlobalLock lock = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Staging queue registration will be retried"); }
            createAdmission(backupId, host, jobId, operation);
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private void observeAdmitted(long backupId, Host host, String jobId, String operation) {
        GlobalLock lock = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Staging admission receipt will be reconciled shortly"); }
            ThirdPartyBackupAdmission.Entry entry = createAdmission(backupId, host, jobId, operation);
            // A normal artifact request proves the Host passed admission, even if its
            // grant response was lost before the controller saved ADMITTED.
            if ("WAITING".equals(entry.state) || "ADMITTING".equals(entry.state)) {
                if ("RESTORE".equals(operation)) {
                    BackupDetailVO detail = backupDetailsDao.findDetail(backupId, ThirdPartyBackupRestore.PLAN_KEY);
                    ThirdPartyBackupRestore.Plan plan = detail == null ? null : new Gson().fromJson(detail.getValue(), ThirdPartyBackupRestore.Plan.class);
                    if (plan != null && plan.primaryCapacityVersion == 1
                            && (entry.capacityVersion != 1 || entry.primaryClaims == null || entry.primaryClaims.isEmpty())) {
                        throw new CloudRuntimeException("Restore primary capacity reservation is unconfirmed; no external transfer is allowed");
                    }
                }
                entry.state = "ADMITTED";
                entry.reason = null;
                saveAdmission(backupId, entry);
            }
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private String slotReason(ThirdPartyBackupAdmission.Entry entry, java.util.List<ThirdPartyBackupAdmission.Entry> entries) {
        long host = entries.stream().filter(e -> e.occupiesSlot() && e.hostId == entry.hostId).count();
        long cluster = entries.stream().filter(e -> e.occupiesSlot() && java.util.Objects.equals(e.clusterId, entry.clusterId)).count();
        long total = entries.stream().filter(ThirdPartyBackupAdmission.Entry::occupiesSlot).count();
        if (host >= BackupManager.ThirdPartyStagingConcurrentHost.value()) { return "HOST_CONCURRENCY_LIMIT"; }
        if (cluster >= BackupManager.ThirdPartyStagingConcurrentCluster.value()) { return "CLUSTER_CONCURRENCY_LIMIT"; }
        if (total >= BackupManager.ThirdPartyStagingConcurrentTotal.value()) { return "STAGING_CONCURRENCY_LIMIT"; }
        return null;
    }

    private void reconcileAdmission(BackupVO backup, Host host, String jobId, String operation, Map<String, Object> request)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        if (!jobId.equals(request.get("jobId")) || !operation.equals(request.get("operation"))) {
            throw new CloudRuntimeException("Host staging admission belongs to another operation");
        }
        if ("RESTORE".equals(operation)) { confirmRestoreStarted(backup, restorePlan(backup)); }
        GlobalLock lock = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
        boolean acquired = false;
        try {
            acquired = lock.lock(1);
            if (!acquired) { return; }
            ThirdPartyBackupAdmission.Entry entry = createAdmission(backup.getId(), host, jobId, operation);
            if (entry.hostId != host.getId()) { throw new CloudRuntimeException("Staging Worker Host changed"); }
            if ("ADMITTED".equals(entry.state) || "RELEASED".equals(entry.state)
                    || "CANCEL_REQUESTED".equals(entry.state) || "CANCEL_PENDING".equals(entry.state)) { return; }
            long requestedBytes = ((Number) request.get("requiredBytes")).longValue();
            if (entry.requiredBytes > 0 && entry.requiredBytes != requestedBytes) {
                throw new CloudRuntimeException("Staging capacity requirement changed during admission");
            }
            entry.requiredBytes = requestedBytes;
            if (entry.requiredBytes <= 0) { throw new CloudRuntimeException("Invalid staging capacity request"); }
            if ("ADMITTING".equals(entry.state)) {
                // Read the durable Host receipt before counting a lost response as a free slot.
                Answer receipt = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(jobId, "ADMISSION_STATUS", -1,
                        entry.admissionToken == null ? null : new Gson().toJson(Map.of("token", entry.admissionToken))));
                if (receipt == null || !receipt.getResult()) { return; }
                @SuppressWarnings("unchecked")
                Map<String, Object> result = new Gson().fromJson(receipt.getDetails(), Map.class);
                if ("ADMITTED".equals(result.get("state"))) {
                    entry.state = "ADMITTED";
                    entry.reason = null;
                    saveAdmission(backup.getId(), entry);
                    return;
                }
                if (!"WAITING".equals(result.get("state"))) { return; }
                if (entry.admissionToken != null && !entry.admissionToken.equals(result.get("fencedToken"))) { return; }
                entry.state = "WAITING";
                // Only the exact Host WAITING receipt proves an uncertain grant never started.
                saveAdmission(backup.getId(), entry);
            }
            entry.capacityReady = false;
            if (System.currentTimeMillis() >= entry.deadline) {
                cancelAdmission(backup.getId(), entry, "Staging queue timeout expired");
                return;
            }
            if (!BackupManager.ThirdPartyStagingEnable.value()) {
                entry.reason = "STAGING_DISABLED";
                saveAdmission(backup.getId(), entry);
                return;
            }
            java.util.List<ThirdPartyBackupAdmission.Entry> entries = admissionEntries();
            String reason = slotReason(entry, entries);
            if (reason != null) {
                entry.reason = reason;
                saveAdmission(backup.getId(), entry);
                return;
            }
            // Recheck the configured mount before creating a reservation on the Host.
            ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
            java.nio.file.Path providerRoot = java.nio.file.Path.of(stagingService.getStageRootPath(manifest.getProvider()));
            java.nio.file.Path savedRoot;
            if ("RESTORE".equals(operation)) {
                ThirdPartyBackupRestore.Plan plan = new Gson().fromJson(backup.getDetail(ThirdPartyBackupRestore.PLAN_KEY),
                        ThirdPartyBackupRestore.Plan.class);
                if (plan == null || !jobId.equals(plan.jobId)) { throw new CloudRuntimeException("Restore admission plan changed"); }
                savedRoot = java.nio.file.Path.of(plan.stageRoot);
            } else {
                savedRoot = java.nio.file.Path.of(manifest.getCurrentArtifacts().get(0).path).getParent().getParent().getParent().getParent();
            }
            if (!providerRoot.getParent().equals(savedRoot)) {
                entry.reason = "STAGING_CONFIGURATION_CHANGED";
                saveAdmission(backup.getId(), entry);
                return;
            }
            long stagingAvailable = stagingService.getAvailableBytes(host, providerRoot.toString());
            String requestedKey = (String) request.get("stagingStorageKey");
            if (entry.stagingStorageKey != null && !entry.stagingStorageKey.equals(requestedKey)) {
                throw new CloudRuntimeException("Staging capacity identity changed during admission");
            }
            entry.stagingStorageKey = requestedKey;
            // Older active jobs lack a reliable cross-Host accounting identity.
            // Require their cleanup before admitting any new consumer of capacity.
            if (entries.stream().anyMatch(e -> e.occupiesSlot() && !e.jobId.equals(jobId)
                    && (e.stagingStorageKey == null || (needsPrimaryClaims(e) && e.capacityVersion != 1)))) {
                entry.reason = "LEGACY_CAPACITY_RESERVATION_UNCONFIRMED";
                saveAdmission(backup.getId(), entry);
                return;
            }
            boolean primaryRequired = "RESTORE".equals(operation) ? restorePlan(backup).primaryCapacityVersion == 1
                    : backupNeedsPrimaryClaims(manifest);
            if (primaryRequired) {
                if ("BACKUP".equals(operation) && ((Number) request.getOrDefault("capacityVersion", 0)).intValue() != 1) {
                    entry.reason = "LEGACY_CAPACITY_RESERVATION_UNCONFIRMED";
                    saveAdmission(backup.getId(), entry);
                    return;
                }
                Answer capacity = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(jobId,
                        "RESTORE".equals(operation) ? "RESTORE_PRIMARY_CAPACITY" : "BACKUP_PRIMARY_CAPACITY", -1, null));
                if (capacity == null || !capacity.getResult()) {
                    entry.reason = "PRIMARY_CAPACITY_UNCONFIRMED";
                    saveAdmission(backup.getId(), entry);
                    return;
                }
                ThirdPartyBackupAdmission.PrimaryCapacity current = new Gson().fromJson(capacity.getDetails(), ThirdPartyBackupAdmission.PrimaryCapacity.class);
                if ("RESTORE".equals(operation)) {
                    long allocationBytes = 0;
                    var allocation = backupDetailsDao.findDetail(backup.getId(), BackupVolumeAllocation.restoreKey(entry.jobId));
                    if (allocation != null) {
                        var allocationRequest = new Gson().fromJson(allocation.getValue(), BackupVolumeAllocation.Result.class);
                        if (!entry.jobId.equals(allocationRequest.jobId)) throw new CloudRuntimeException("Allocation capacity owner differs from the restore job");
                        for (var policy : allocationRequest.policies.values()) { policy.validate(); allocationBytes = Math.addExact(allocationBytes, policy.bytes); }
                    }
                    validatePrimaryClaims(entry, restorePlan(backup), current, allocationBytes);
                }
                else {
                    int buffer = ((Number) request.getOrDefault("bufferPercent", 0)).intValue();
                    if (buffer < 0 || buffer > 100) { throw new CloudRuntimeException("Invalid backup staging buffer"); }
                    validatePrimaryClaims(entry, current, manifest.getVolumes().stream().mapToLong(volume -> volume.provisionedBytes)
                            .reduce(0, Math::addExact), manifest.getVolumes().stream().mapToLong(volume -> volume.provisionedBytes).max().orElseThrow(),
                            buffer, BackupRestoreCapacity.DEFAULT_BUFFER_PERCENT);
                }
                entry.capacityVersion = 1;
                entry.primaryClaims = current.primaryClaims;
                for (ThirdPartyBackupAdmission.PrimaryClaim claim : entry.primaryClaims) {
                    claim.effectiveAvailableBytes = Math.max(0, claim.availableBytes - capacityReserved(claim.storageKey, jobId, entries));
                    long required = claim.storageKey.equals(entry.stagingStorageKey) ? entry.requiredBytes : claim.requiredBytes;
                    if (required > claim.effectiveAvailableBytes) {
                        entry.reason = "PRIMARY_STORAGE_CAPACITY";
                        saveAdmission(backup.getId(), entry);
                        return;
                    }
                }
            }
            if (entry.stagingStorageKey != null) {
                entry.effectiveAvailableBytes = Math.max(0, stagingAvailable - capacityReserved(entry.stagingStorageKey, jobId, entries));
                if (entry.requiredBytes > entry.effectiveAvailableBytes) {
                    entry.reason = "STAGING_CAPACITY";
                    saveAdmission(backup.getId(), entry);
                    return;
                }
            }
            entry.capacityReady = true;
            entry.capacityCheckedAt = System.currentTimeMillis();
            // FIFO applies to ready jobs competing for the same Host or capacity domain.
            // An undersized/misconfigured storage domain must not block unrelated workers.
            if (entries.stream().anyMatch(e -> "WAITING".equals(e.state) && e.capacityReady
                    && e.capacityCheckedAt >= System.currentTimeMillis() - TimeUnit.SECONDS.toMillis(15)
                    && e.deadline > System.currentTimeMillis() && !e.jobId.equals(entry.jobId)
                    && (e.queuedAt < entry.queuedAt || (e.queuedAt == entry.queuedAt && e.jobId.compareTo(entry.jobId) < 0))
                    && competesForCapacity(entry, e) && slotReason(e, entries) == null)) {
                entry.reason = "EARLIER_WAITING_JOB";
                saveAdmission(backup.getId(), entry);
                return;
            }
            // Persist every primary claim before sending a grant. The same global DB lock
            // protects capacity checks, reservations, grant recovery and release across Hosts.
            entry.state = "ADMITTING";
            entry.reason = "HOST_ADMISSION_UNCONFIRMED";
            entry.admissionToken = java.util.UUID.randomUUID().toString();
            saveAdmission(backup.getId(), entry);
            Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(jobId, "ADMISSION", -1,
                    new Gson().toJson(Map.of("token", entry.admissionToken))));
            if (answer == null || !answer.getResult()) { return; }
            @SuppressWarnings("unchecked")
            Map<String, Object> result = new Gson().fromJson(answer.getDetails(), Map.class);
            if ("ADMITTED".equals(result.get("state"))) {
                entry.state = "ADMITTED";
                entry.reason = null;
            } else if ("WAITING".equals(result.get("state"))) {
                if (!entry.admissionToken.equals(result.get("fencedToken"))) { return; }
                entry.state = "WAITING";
                entry.reason = (String) result.get("reason");
                entry.effectiveAvailableBytes = ((Number) result.get("effectiveAvailableBytes")).longValue();
            } else if ("CANCELED".equals(result.get("state"))) {
                entry.state = "CANCEL_REQUESTED";
                entry.reason = (String) result.get("reason");
            }
            saveAdmission(backup.getId(), entry);
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private boolean competesForCapacity(ThirdPartyBackupAdmission.Entry first, ThirdPartyBackupAdmission.Entry second) {
        if (first.hostId == second.hostId || java.util.Objects.equals(first.clusterId, second.clusterId)) { return true; }
        java.util.Set<String> keys = new java.util.HashSet<>();
        if (first.stagingStorageKey != null) { keys.add(first.stagingStorageKey); }
        if (first.primaryClaims != null) { first.primaryClaims.forEach(claim -> keys.add(claim.storageKey)); }
        return keys.contains(second.stagingStorageKey) || (second.primaryClaims != null
                && second.primaryClaims.stream().anyMatch(claim -> keys.contains(claim.storageKey)));
    }

    private long capacityReserved(String storageKey, String jobId, java.util.List<ThirdPartyBackupAdmission.Entry> entries) {
        long reserved = 0;
        for (ThirdPartyBackupAdmission.Entry other : entries) {
            if (!other.occupiesSlot() || jobId.equals(other.jobId)) { continue; }
            if (storageKey.equals(other.stagingStorageKey)) { reserved = Math.addExact(reserved, other.requiredBytes); }
            if (other.primaryClaims == null) { continue; }
            for (ThirdPartyBackupAdmission.PrimaryClaim claim : other.primaryClaims) {
                // Shared primary scratch is already included in that job's staging reservation.
                if (storageKey.equals(claim.storageKey) && !storageKey.equals(other.stagingStorageKey)) {
                    reserved = Math.addExact(reserved, claim.requiredBytes);
                }
            }
        }
        return reserved;
    }

    private void validatePrimaryClaims(ThirdPartyBackupAdmission.Entry entry, ThirdPartyBackupRestore.Plan plan,
            ThirdPartyBackupAdmission.PrimaryCapacity current) {
        validatePrimaryClaims(entry, plan, current, 0);
    }

    private void validatePrimaryClaims(ThirdPartyBackupAdmission.Entry entry, ThirdPartyBackupRestore.Plan plan,
            ThirdPartyBackupAdmission.PrimaryCapacity current, long allocationBytes) {
        long expected = allocationBytes;
        long largest = 0;
        for (int i = 0; i < plan.volumeUuids.size(); i++) {
            String uuid = plan.volumeUuids.get(i);
            ThirdPartyBackupManifest.Volume volume = plan.manifest.getVolumes().stream().filter(v -> uuid.equals(v.uuid)).findFirst().orElseThrow();
            long bytes = plan.targetVolumeBytes == null ? volume.provisionedBytes : plan.targetVolumeBytes.get(i);
            expected = Math.addExact(expected, bytes);
            largest = Math.max(largest, volume.provisionedBytes);
        }
        validatePrimaryClaims(entry, current, expected, largest, plan.bufferPercent, plan.getPrimaryStorageCapacityBufferPercent());
    }

    private boolean needsPrimaryClaims(ThirdPartyBackupAdmission.Entry entry) {
        if ("RESTORE".equals(entry.operation)) { return true; }
        BackupDetailVO detail = backupDetailsDao.findDetail(admissionBackupId(entry), ThirdPartyBackupManifest.DETAIL_KEY);
        return detail == null || backupNeedsPrimaryClaims(ThirdPartyBackupManifest.fromJson(detail.getValue()));
    }

    private boolean backupNeedsPrimaryClaims(ThirdPartyBackupManifest manifest) {
        // An existing offline copy uses staging, without QCOW2 pull scratch on primary storage.
        // Keep its staging reservation accounted for while cleanup is still pending.
        return manifest.getOfflineGuard() == null && manifest.getVolumes().stream()
                .anyMatch(volume -> !volume.engine.startsWith("RBD"));
    }

    private long admissionBackupId(ThirdPartyBackupAdmission.Entry entry) {
        // Backup attempts use the logical backup UUID as their job ID.
        Backup backup = backupDao.findByUuid(entry.jobId);
        if (backup == null) { throw new CloudRuntimeException("Admission backup is missing; capacity ownership is unconfirmed"); }
        return backup.getId();
    }

    private void validatePrimaryClaims(ThirdPartyBackupAdmission.Entry entry, ThirdPartyBackupAdmission.PrimaryCapacity current,
            long expected, long largest, int bufferPercent, int primaryBufferPercent) {
        if (current == null || current.version != 1 || !entry.jobId.equals(current.jobId)
                || current.stagingStorageKey == null || !current.stagingStorageKey.equals(entry.stagingStorageKey)
                || current.primaryClaims == null || current.primaryClaims.isEmpty()) {
            throw new CloudRuntimeException("Host primary capacity report differs from the admission plan");
        }
        java.util.Set<String> keys = new java.util.HashSet<>();
        long volumeBytes = 0;
        long shared = 0;
        for (ThirdPartyBackupAdmission.PrimaryClaim claim : current.primaryClaims) {
            if (claim.storageKey == null || !keys.add(claim.storageKey) || claim.volumeBytes <= 0 || claim.availableBytes < 0
                    || claim.requiredBytes != BackupRestoreCapacity.requiredBytes(claim.volumeBytes, primaryBufferPercent)) {
                throw new CloudRuntimeException("Invalid primary storage capacity claim");
            }
            volumeBytes = Math.addExact(volumeBytes, claim.volumeBytes);
            if (claim.storageKey.equals(current.stagingStorageKey)) { shared = claim.requiredBytes; }
        }
        long staged = Math.addExact(largest, Math.floorDiv(Math.addExact(Math.multiplyExact(largest, bufferPercent), 99), 100));
        if (volumeBytes != expected || entry.requiredBytes != Math.addExact(staged, shared)) {
            throw new CloudRuntimeException("Primary/staging capacity request does not match the selected volumes");
        }
        if (entry.capacityVersion == 1) {
            if (entry.primaryClaims == null || entry.primaryClaims.size() != current.primaryClaims.size()) {
                throw new CloudRuntimeException("Primary storage reservation identity changed");
            }
            for (ThirdPartyBackupAdmission.PrimaryClaim claim : current.primaryClaims) {
                if (entry.primaryClaims.stream().noneMatch(old -> claim.storageKey.equals(old.storageKey)
                        && claim.volumeBytes == old.volumeBytes && claim.requiredBytes == old.requiredBytes)) {
                    throw new CloudRuntimeException("Primary storage reservation identity or size changed");
                }
            }
        }
    }

    private boolean cancelAdmission(long backupId, ThirdPartyBackupAdmission.Entry entry, String reason)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        Answer answer = agentManager.send(entry.hostId, new AblestackVolumeStagingCommand(entry.jobId, "ADMISSION_CANCEL", -1, reason));
        if (answer == null || !answer.getResult()) { return false; }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = new Gson().fromJson(answer.getDetails(), Map.class);
        if ("CANCELED".equals(result.get("state"))) {
            entry.state = "CANCEL_REQUESTED";
            entry.reason = (String) result.get("reason");
            saveAdmission(backupId, entry);
            return true;
        }
        if ("ADMITTED".equals(result.get("state"))) {
            entry.state = "ADMITTED";
            entry.reason = null;
            saveAdmission(backupId, entry);
        }
        return false;
    }

    @Override
    public boolean cancelWaiting(Backup backup, String operation, String jobId) {
        GlobalLock lock = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Staging admission is in progress; retry cancellation shortly"); }
            ThirdPartyBackupAdmission.Entry entry = readAdmission(backup.getId(), operation);
            if (entry == null || !entry.jobId.equals(jobId)) { throw new CloudRuntimeException("Staging queue attempt changed; refresh before canceling"); }
            ThirdPartyBackupStart.Operation start = "BACKUP".equals(operation) ? readBackupStart(backup.getId()) : null;
            if ("RESTORE".equals(operation)) {
                BackupVO current = stagingBackup(backup.getId());
                ThirdPartyBackupRestore.Plan plan = restorePlan(current);
                if (plan.startProtocolVersion == ThirdPartyBackupRestore.START_PROTOCOL_VERSION) {
                    ThirdPartyBackupRestore.Operation restore = ensureRestoreOperation(current, plan);
                    // Validate recorded ownership; saving intent still permits an absent Worker Host.
                    getWorkerHost(current, operation);
                    if (!jobId.equals(plan.jobId) || !operation.equals(entry.operation) || entry.hostId != plan.hostId) {
                        throw new CloudRuntimeException("Cancellation differs from the recorded restore Worker Host or attempt");
                    }
                    if (restore.cancelRequestedAt > 0) { return true; }
                    if (!"WAITING".equals(entry.state) || "COMPLETED".equals(restore.cleanupState)
                            || !restoreRecords(current, plan).isEmpty()) {
                        throw new CloudRuntimeException("Only waiting restore jobs with no external transfer requests can be canceled");
                    }
                    restore.cancelRequestedAt = System.currentTimeMillis();
                    restore.cancelReason = "Restore cancellation requested; waiting for Host termination and staging cleanup";
                    entry.state = "CANCEL_PENDING";
                    entry.reason = restore.cancelReason;
                    com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                        writeRestoreOperation(current.getId(), restore);
                        saveAdmission(current.getId(), entry);
                        backupDetailsDao.addDetail(current.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "RUNNING", false);
                        backupDetailsDao.addDetail(current.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL, "CANCEL_PENDING", false);
                        backupDetailsDao.addDetail(current.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_PROGRESS_DETAIL, "0", false);
                        return true;
                    });
                    return true;
                }
            }
            if (start != null) {
                BackupVO current = stagingBackup(backup.getId());
                if (!current.getUuid().equals(jobId) || !jobId.equals(start.plan.jobId) || !"BACKUP".equals(entry.operation)
                        || entry.hostId != start.plan.hostId
                        || (current.getHostId() != null && current.getHostId().longValue() != start.plan.hostId)) {
                    throw new CloudRuntimeException("Cancellation differs from the recorded backup Worker Host or attempt");
                }
                if (start.cancelRequestedAt > 0) { return true; }
                if (current.getStatus() != Backup.Status.BackingUp || !"WAITING".equals(entry.state)) {
                    throw new CloudRuntimeException("Only waiting staging jobs can be canceled");
                }
                ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(current.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
                if (hasOwnedTransferAttempt(manifest)) {
                    throw new CloudRuntimeException("External artifact transfers have started; queued cancellation is unavailable");
                }
                start.cancelRequestedAt = System.currentTimeMillis();
                start.cancelReason = "Backup cancellation requested; waiting for Host termination and staging cleanup";
                entry.state = "CANCEL_PENDING";
                entry.reason = start.cancelReason;
                com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                    saveBackupStart(current.getId(), start);
                    saveAdmission(current.getId(), entry);
                    backupDetailsDao.addDetail(current.getId(), AblestackBackupFrameworkUtils.BACKUP_CANCELLATION_DETAIL,
                            start.cancelReason, false);
                    return true;
                });
                // No Host call is needed to accept the intent. The same coordinator fences an
                // unstarted dispatch or stops the initialized engine, retaining capacity until cleanup.
                return true;
            }
            if ("CANCEL_REQUESTED".equals(entry.state)) { return true; }
            if (!"WAITING".equals(entry.state)) { throw new CloudRuntimeException("Only waiting staging jobs can be canceled"); }
            if (!cancelAdmission(backup.getId(), entry, "Staging queue canceled by operator")) {
                throw new CloudRuntimeException("Host did not confirm queue cancellation; refresh and retry");
            }
            return true;
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
            throw new CloudRuntimeException("Worker Host is unavailable; queue cancellation is unconfirmed", e);
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private void releaseAdmission(long backupId, String operation, String jobId) {
        GlobalLock lock = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Staging slot release will be retried"); }
            ThirdPartyBackupAdmission.Entry entry = readAdmission(backupId, operation);
            if (entry != null && entry.jobId.equals(jobId)) {
                entry.state = "RELEASED";
                saveAdmission(backupId, entry);
            }
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private static class DeleteProgress {
        java.util.Set<String> completed = new java.util.LinkedHashSet<>();
        Map<String, String> pendingTickets = new java.util.LinkedHashMap<>();
        boolean complete;
        boolean policyExpiration;
        String failure;
    }

    @Override
    public Lease guardVmStart(long vmId) {
        VMInstanceVO vm = vmDao.findById(vmId);
        if (vm == null || vm.getType() != VirtualMachine.Type.User
                || vm.getHypervisorType() != com.cloud.hypervisor.Hypervisor.HypervisorType.KVM) { return () -> {}; }
        Lease lease = acquireLifecycle(vmId);
        try {
            for (Backup backup : backupDao.listByVmId(vm.getDataCenterId(), vmId)) {
                ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
                if (start == null || !start.plan.protectStoppedSource
                        || (start.plan.manifest != null && start.plan.manifest.getOfflineGuard() != null)) { continue; }
                try {
                    requireSourceReleased(backup, start.plan);
                } catch (Exception e) {
                    throw new CloudRuntimeException("VM start is blocked by backup " + backup.getUuid()
                            + ": source snapshot preparation or dummy cleanup must be confirmed first", e);
                }
            }
            return lease;
        } catch (RuntimeException e) { lease.close(); throw e; }
    }

    private void requireSourceReleased(Backup backup, ThirdPartyBackupStart.Plan plan)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        String identity = new Gson().toJson(plan);
        BackupDetailVO released = backupDetailsDao.findDetail(backup.getId(), ThirdPartyBackupStart.SOURCE_RELEASED_KEY);
        if (released != null && identity.equals(released.getValue())) { return; }
        AblestackVolumeStagingCommand command = new AblestackVolumeStagingCommand(plan.jobId, "BACKUP_SOURCE_STATUS", -1, identity);
        command.setWait(BACKUP_START_RESPONSE_WAIT_SECONDS);
        Answer answer = agentManager.send(plan.hostId, command);
        if (answer == null || !answer.getResult() || StringUtils.isBlank(answer.getDetails())) {
            throw new CloudRuntimeException("Backup source release is unconfirmed");
        }
        ThirdPartyBackupStart.SourceProof proof = new Gson().fromJson(answer.getDetails(), ThirdPartyBackupStart.SourceProof.class);
        if (proof == null || proof.version != ThirdPartyBackupStart.VERSION || !proof.released || proof.plan == null
                || !new Gson().toJsonTree(plan).equals(new Gson().toJsonTree(proof.plan))
                || !("SOURCE_CLEANED".equals(proof.phase) || "UNSTARTED_FENCED".equals(proof.phase)
                        || (plan.sourceIsRbd() && "SNAPSHOTS_COMPLETE".equals(proof.phase)))) {
            throw new CloudRuntimeException("Stopped backup source is still protected");
        }
        backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupStart.SOURCE_RELEASED_KEY, identity, false);
    }

    @Override
    public Lease acquireLifecycle(long vmId) {
        return acquireLifecycle(vmId, false);
    }

    @Override
    public Lease acquireBackupPreparation(long vmId) {
        return acquireLifecycle(vmId, true);
    }

    private Lease acquireLifecycle(long vmId, boolean preparingBackup) {
        GlobalLock lock = GlobalLock.getInternLock("backup.volume.lifecycle." + vmId);
        if (!lock.lock(5)) {
            lock.releaseRef();
            if (preparingBackup) { throw new BackupPreparation.Busy(vmId); }
            throw new CloudRuntimeException("Backup creation or artifact cleanup is in progress for this VM");
        }
        return () -> { try { lock.unlock(); } finally { lock.releaseRef(); } };
    }

    @Override
    public Lease acquireRestorePlacement() {
        GlobalLock lock = GlobalLock.getInternLock("backup.thirdparty.restore.placement");
        if (!lock.lock(30)) {
            lock.releaseRef();
            throw new CloudRuntimeException("Restore Worker placement is being prepared; retry the request shortly");
        }
        return () -> { try { lock.unlock(); } finally { lock.releaseRef(); } };
    }

    @Override
    public boolean delete(Backup backup, ArtifactCleanup cleanup) {
        try (Lease lease = acquireLifecycle(backup.getVmId())) {
            return deleteLocked(backup.getId(), cleanup);
        }
    }

    @Override
    public boolean deleteOwnedArtifacts(Backup backup, ArtifactCleanup cleanup) {
        return deleteLocked(backup.getId(), cleanup);
    }

    private boolean deleteLocked(long backupId, ArtifactCleanup cleanup) {
        return deleteLocked(backupId, cleanup, null);
    }

    private boolean deleteLocked(long backupId, ArtifactCleanup cleanup, ArtifactInventory inventory) {
        BackupVO tracked = backupDao.findById(backupId);
        if (tracked == null) { return true; }
        backupDao.loadDetails(tracked);
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(tracked.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        DeleteProgress progress = new Gson().fromJson(tracked.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY), DeleteProgress.class);
        if (progress == null) { progress = new DeleteProgress(); }
        if (progress.complete) {
            retireRestoreHistoryForDeletion(tracked);
            return true;
        }
        validateDeletion(tracked, manifest);
        ThirdPartyBackupStart.Operation start = readBackupStart(tracked.getId());
        if (start != null && "START_FAILED".equals(start.state)) {
            if (!confirmedUnstartedBackupCleanup(tracked, manifest, start) || !progress.pendingTickets.isEmpty()) {
                throw new CloudRuntimeException("Unstarted backup cleanup and reservation release must finish before deleting its records");
            }
            retireRestoreHistoryForDeletion(tracked);
            // The acknowledged Host start fence proves this job never acquired staging/source
            // resources. Its cleanup and accounting evidence survive Host removal/config changes.
            for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
                progress.completed.add(artifact.path);
            }
            progress.complete = true;
            progress.failure = null;
            final DeleteProgress completed = progress;
            com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                saveDeleteProgress(tracked, completed);
                saveCleanupState(tracked.getId(), "COMPLETED", null);
                return true;
            });
            return true;
        }
        if (progress.policyExpiration && inventory == null) {
            // Explicit operator deletion may remove retained owned images after an expiration attempt.
            progress.policyExpiration = false;
        }
        progress.failure = null;
        saveDeleteProgress(tracked, progress);
        saveCleanupState(tracked.getId(), "RUNNING", null);
        try {
            // Keep every attempt's Host ownership in DB until its receipt cleanup is acknowledged.
            retireRestoreHistoryForDeletion(tracked);
            for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
                String key = artifact.path;
                if (progress.completed.contains(key)) { continue; }
                if (progress.policyExpiration && inventory.exists(artifact)) {
                    throw new CloudRuntimeException("Artifact is still retained by the external policy; expiration cleanup is waiting: " + key);
                }
                if (progress.policyExpiration && "ablestack-veeam".equals(manifest.getProvider())) {
                    // Catalog-confirmed absence needs local cleanup only; never issue another Veeam delete.
                    progress.completed.add(key);
                    saveDeleteProgress(tracked, progress);
                    continue;
                }
                if (artifact.submissionPending && StringUtils.isBlank(artifact.jobId)) {
                    throw new CloudRuntimeException("An external artifact submission is unconfirmed; reconcile it before deleting this backup");
                }
                if (StringUtils.isBlank(artifact.jobId) && StringUtils.isBlank(artifact.externalId)) {
                    // This volume never reached the external provider.
                    progress.completed.add(key);
                } else {
                    DeleteResult result = cleanup.delete(artifact, artifact == manifest.getMetadata(), progress.pendingTickets.get(key),
                            progress.policyExpiration);
                    if (result == null) { throw new CloudRuntimeException("External artifact deletion returned no result"); }
                    if (StringUtils.isNotBlank(result.pendingTicket)) { progress.pendingTickets.put(key, result.pendingTicket); }
                    saveDeleteProgress(tracked, progress);
                    if (!result.completed) {
                        throw new CloudRuntimeException("External artifact deletion is pending or failed: " + key
                                + (result.pendingTicket == null ? "" : " (approval ticket: " + result.pendingTicket + ")"));
                    }
                    progress.completed.add(key);
                    progress.pendingTickets.remove(key);
                }
                saveDeleteProgress(tracked, progress);
            }
            cleanupVolumeArtifacts(tracked, manifest);
            progress.complete = true;
            saveDeleteProgress(tracked, progress);
            saveCleanupState(tracked.getId(), "COMPLETED", null);
            return true;
        } catch (RuntimeException e) {
            progress.failure = StringUtils.defaultString(e.getMessage());
            saveDeleteProgress(tracked, progress);
            saveCleanupState(tracked.getId(), "WAITING", progress.failure);
            throw e;
        }
    }

    private void saveDeleteProgress(BackupVO backup, DeleteProgress progress) {
        backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.DELETE_PROGRESS_KEY, new Gson().toJson(progress), false);
    }

    private void retireRestoreHistoryForDeletion(BackupVO backup) {
        try {
            if (StringUtils.isNotBlank(backup.getDetail(AblestackRestoreInstanceCleanup.PENDING_KEY))) {
                throw new CloudRuntimeException("Failed restore instance cleanup must finish before deleting restore history");
            }
            java.util.Map<String, ThirdPartyBackupRestore.Operation> attempts = new java.util.LinkedHashMap<>();
            for (BackupDetailVO detail : backupDetailsDao.listDetails(backup.getId())) {
                if (detail.getName().startsWith(ThirdPartyExternalRestore.PREFIX)) {
                    if (detail.getName().startsWith(ThirdPartyExternalRestore.PREFIX + "external-restore-")) {
                        ThirdPartyExternalRestore.Attempt external = new Gson().fromJson(detail.getValue(), ThirdPartyExternalRestore.Attempt.class);
                        if (external == null || external.version != 1 || !backup.getUuid().equals(external.backupUuid)
                                || !detail.getName().equals(ThirdPartyExternalRestore.key(external.provider, external.jobId))
                                || !"COMPLETED".equals(external.cleanupState)) {
                            throw new CloudRuntimeException("External metadata restore cleanup must finish before deleting its history");
                        }
                    }
                    continue;
                }
                if (!detail.getName().startsWith(ThirdPartyBackupRestore.HISTORY_PREFIX) || !detail.getName().endsWith(".operation")) { continue; }
                ThirdPartyBackupRestore.Operation operation = new Gson().fromJson(detail.getValue(), ThirdPartyBackupRestore.Operation.class);
                if (operation == null || operation.plan == null || StringUtils.isBlank(operation.plan.jobId)
                        || !detail.getName().equals(ThirdPartyBackupRestore.operationKey(operation.plan.jobId))) {
                    throw new CloudRuntimeException("Invalid restore history ownership; its records are retained");
                }
                attempts.put(operation.plan.jobId, operation);
            }
            String currentJson = backup.getDetail(ThirdPartyBackupRestore.PLAN_KEY);
            if (StringUtils.isNotBlank(currentJson)) {
                ThirdPartyBackupRestore.Plan current = new Gson().fromJson(currentJson, ThirdPartyBackupRestore.Plan.class);
                if (current == null || StringUtils.isBlank(current.jobId)) { throw new CloudRuntimeException("Invalid current restore plan"); }
                attempts.put(current.jobId, ensureRestoreOperation(backup, current));
                ThirdPartyBackupAdmission.Entry admission = readAdmission(backup.getId(), "RESTORE");
                if (admission != null && (!current.jobId.equals(admission.jobId) || !"RELEASED".equals(admission.state))) {
                    throw new CloudRuntimeException("Restore capacity reservation release is unconfirmed");
                }
            }
            for (ThirdPartyBackupRestore.Operation operation : attempts.values()) {
                ThirdPartyBackupRestore.Plan plan = operation.plan;
                if (plan.manifest == null || !backup.getUuid().equals(plan.manifest.getBackupUuid())
                        || !"COMPLETED".equals(operation.cleanupState)) {
                    throw new CloudRuntimeException("Restore cleanup or backup ownership is unconfirmed: " + plan.jobId);
                }
                requireRestoreWritersTerminated(backup, plan);
            }
            for (ThirdPartyBackupRestore.Operation operation : attempts.values()) {
                ThirdPartyBackupRestore.Plan plan = operation.plan;
                GlobalLock lock = GlobalLock.getInternLock(ThirdPartyBackupRestore.lockName(plan.jobId));
                boolean acquired = false;
                try {
                    acquired = lock.lock(5);
                    if (!acquired) { throw new CloudRuntimeException("Restore history is being reconciled; retry deletion shortly"); }
                    operation = readRestoreOperation(backup, plan);
                    if (operation == null || !"COMPLETED".equals(operation.cleanupState)) {
                        throw new CloudRuntimeException("Restore history cleanup changed; retry deletion after reconciliation");
                    }
                    requireRestoreWritersTerminated(backup, plan);
                    if (operation.hostRecordsRetiredAt > 0) { continue; }
                    var host = hostDao.findById(plan.hostId);
                    if (host == null || !com.cloud.host.Status.Up.equals(host.getStatus()) || StringUtils.isBlank(plan.hostName)
                            || !plan.hostName.equals(host.getName())) {
                        throw new CloudRuntimeException("Restore history Host is unavailable: " + plan.hostName);
                    }
                    Answer answer = agentManager.send(plan.hostId, new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_RETIRE", -1,
                            new Gson().toJson(plan)));
                    com.google.gson.JsonObject receipt = answer == null || !answer.getResult() ? null
                            : new Gson().fromJson(answer.getDetails(), com.google.gson.JsonObject.class);
                    if (receipt == null || !receipt.has("version") || receipt.get("version").getAsInt() != 1
                            || !receipt.has("kind") || !"RESTORE".equals(receipt.get("kind").getAsString())
                            || !receipt.has("jobId") || !plan.jobId.equals(receipt.get("jobId").getAsString())
                            || !receipt.has("sourceBackupUuid") || !backup.getUuid().equals(receipt.get("sourceBackupUuid").getAsString())
                            || !receipt.has("targetVmName") || !plan.targetVmName.equals(receipt.get("targetVmName").getAsString())) {
                        throw new CloudRuntimeException("Host restore record deletion is unconfirmed for " + plan.jobId + ": "
                                + (answer == null ? "no Host response" : StringUtils.defaultString(answer.getDetails())));
                    }
                    operation.hostRecordsRetiredAt = System.currentTimeMillis();
                    writeRestoreOperation(backup.getId(), operation);
                } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
                    throw new CloudRuntimeException("Host restore record deletion remains pending: " + plan.jobId, e);
                } finally {
                    if (acquired) { lock.unlock(); }
                    lock.releaseRef();
                }
            }
        } catch (RuntimeException e) {
            saveCleanupState(backup.getId(), "WAITING", StringUtils.defaultString(e.getMessage()));
            throw e;
        }
    }

    private boolean confirmedUnstartedBackupCleanup(BackupVO backup, ThirdPartyBackupManifest manifest, ThirdPartyBackupStart.Operation start) {
        if (!java.util.Set.of(Backup.Status.Failed, Backup.Status.Error, Backup.Status.Canceled).contains(backup.getStatus())
                || !backup.getUuid().equals(start.plan.jobId) || start.checkedAt <= 0
                || (backup.getHostId() != null && backup.getHostId().longValue() != start.plan.hostId)
                || !new Gson().toJsonTree(start.plan.manifest).equals(new Gson().toJsonTree(manifest))
                || hasOwnedTransferAttempt(manifest)
                || !"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))
                || !"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY))
                || !Boolean.TRUE.toString().equals(backup.getDetail(AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL))) { return false; }
        ThirdPartyBackupAdmission.Entry entry = readAdmission(backup.getId(), "BACKUP");
        return entry == null || (backup.getUuid().equals(entry.jobId) && "BACKUP".equals(entry.operation)
                && entry.hostId == start.plan.hostId && "RELEASED".equals(entry.state));
    }

    private void saveCleanupState(long backupId, String state, String details) {
        backupDetailsDao.addDetail(backupId, ThirdPartyBackupManifest.CLEANUP_STATE_KEY, state, false);
        if (StringUtils.isBlank(details)) {
            backupDetailsDao.removeDetail(backupId, ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY);
        } else {
            backupDetailsDao.addDetail(backupId, ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY, details, false);
        }
    }

    private void validateDeletion(BackupVO backup, ThirdPartyBackupManifest manifest) {
        if ("WAITING".equals(backup.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY))) {
            trackSourceCleanup(backup.getId());
            throw new CloudRuntimeException("Source snapshot cleanup must finish before deleting its job records");
        }
        if (!backup.getUuid().equals(manifest.getBackupUuid())) {
            throw new CloudRuntimeException("Backup manifest does not belong to this recovery point");
        }
        for (Backup candidate : backupDao.listByVmId(null, backup.getVmId())) {
            BackupVO current = (BackupVO) candidate;
            backupDao.loadDetails(current);
            if (Backup.Status.BackingUp.equals(current.getStatus()) || Backup.Status.Restoring.equals(current.getStatus())
                    || java.util.Set.of("STARTING", "RUNNING").contains(StringUtils.defaultString(
                            current.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL)))) {
                throw new CloudRuntimeException("A backup or restore is still active for this VM");
            }
            if (current.getId() == backup.getId() || !ThirdPartyBackupManifest.VOLUME_MODE.equals(
                    current.getDetail(ThirdPartyBackupManifest.MODE_KEY))) { continue; }
            ThirdPartyBackupManifest other = ThirdPartyBackupManifest.fromJson(current.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
            if (!manifest.getProvider().equals(other.getProvider())) { continue; }
            if ("ablestack-netbackup".equals(other.getProvider())
                    && ThirdPartyBackupVolumeService.closedFailedNetBackupDependency(current)) { continue; }
            DeleteProgress otherProgress = new Gson().fromJson(current.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY), DeleteProgress.class);
            if ((otherProgress == null || !otherProgress.complete) && other.references(backup.getUuid())
                    && !veeamDependentAlreadyUnrestorable(backup, manifest, current, other)) {
                throw new CloudRuntimeException("Another backup still requires this Full/incremental artifact; delete dependent recovery points first");
            }
        }
    }

    private boolean veeamDependentAlreadyUnrestorable(BackupVO backup, ThirdPartyBackupManifest manifest,
            BackupVO dependent, ThirdPartyBackupManifest dependentManifest) {
        if (!"ablestack-veeam".equals(manifest.getProvider()) || !Backup.Status.Failed.equals(dependent.getStatus())) {
            return false;
        }
        if (!dependentManifest.isComplete()
                && "COMPLETED".equals(dependent.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))
                && !ThirdPartyBackupVolumeService.needsBackupCleanup(dependent)
                && !java.util.Set.of("WAITING", "RUNNING").contains(StringUtils.defaultString(
                        dependent.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY)))
                && !dependentManifest.getOwnedArtifacts().isEmpty()
                && dependentManifest.getOwnedArtifacts().stream().allMatch(artifact -> !artifact.completed
                        && !artifact.submissionPending && !artifact.externalTerminal
                        && StringUtils.isBlank(artifact.jobId) && StringUtils.isBlank(artifact.externalId)
                        && StringUtils.isBlank(artifact.externalBackupId) && StringUtils.isBlank(artifact.externalJobId))) {
            return true;
        }
        ThirdPartyBackupManifest.Catalog catalog = new Gson().fromJson(
                dependent.getDetail(ThirdPartyBackupManifest.CATALOG_KEY), ThirdPartyBackupManifest.Catalog.class);
        if (catalog == null || !"PARTIAL".equals(catalog.state) || catalog.missing == null) { return false; }
        return manifest.getOwnedArtifacts().stream().anyMatch(artifact -> catalog.missing.contains(artifact.path)
                && dependentManifest.getRequiredArtifacts().stream().anyMatch(required ->
                        backup.getUuid().equals(required.backupUuid) && artifact.path.equals(required.path)));
    }

    private void cleanupVolumeArtifacts(BackupVO backup, ThirdPartyBackupManifest manifest) {
        Host host = getWorkerHost(backup, "BACKUP");
        if (host == null || !com.cloud.host.Status.Up.equals(host.getStatus())) {
            throw new CloudRuntimeException("Source Host is unavailable; checkpoint and staging cleanup remains pending");
        }
        String path = manifest.getMetadata() == null ? java.nio.file.Path.of(manifest.getCurrentArtifacts().get(0).path)
                .getParent().toString() : manifest.getMetadata().path;
        AblestackDeleteBackupCommand command = new AblestackDeleteBackupCommand(path, null, null, null, true);
        command.setBackupProvider(manifest.getProvider());
        command.setVmName(manifest.getVmName());
        command.setCheckpointName(manifest.getTimestamp());
        command.setCleanupCheckpointNames(manifest.getTimestamp());
        backup.getDetails().entrySet().stream().filter(entry -> entry.getKey().endsWith("rbd.disk.paths"))
                .map(Map.Entry::getValue).findFirst().ifPresent(command::setDiskPaths);
        try {
            validateCleanupMount(backup, host, manifest);
            Answer guard = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "CLEANUP_CHECK", -1, manifest.toJson()));
            if (guard != null && !guard.getResult()) {
                // Every owned external artifact was already confirmed deleted before this local cleanup step.
                Answer failedCleanup = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "CLEANUP_FAILED", -1, manifest.toJson()));
                if (failedCleanup != null && failedCleanup.getResult()) {
                    guard = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "CLEANUP_CHECK", -1, manifest.toJson()));
                }
            }
            if (guard == null || !guard.getResult()) {
                throw new CloudRuntimeException("Backup engine cleanup is unconfirmed: " + (guard == null ? "no Host response" : guard.getDetails()));
            }
            Answer answer = agentManager.send(host.getId(), command);
            if (answer == null || !answer.getResult()) {
                throw new CloudRuntimeException("Volume backup checkpoint and staging cleanup failed: "
                        + (answer == null ? "no Host response" : answer.getDetails()));
            }
            // All owned external artifacts and the local checkpoint/staging were deleted.
            // Record cleanup must not require finalization receipts for a retained recovery point.
            Answer records = agentManager.send(host.getId(), new AblestackBackupJobCleanupCommand(backup.getUuid(), true));
            if (records == null || !records.getResult()) {
                throw new CloudRuntimeException("Host backup job record cleanup remains pending: "
                        + (records == null ? "no Host response" : StringUtils.defaultIfBlank(records.getDetails(), "Host returned no cleanup details")));
            }
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
            throw new CloudRuntimeException("Volume backup checkpoint and staging cleanup remains pending", e);
        }
    }

    @Override
    public void reconcileCatalog(Backup backup, ArtifactInventory inventory, ArtifactCleanup cleanup) {
        final ThirdPartyBackupManifest manifest;
        final String manifestJson;
        final Backup.Status originalStatus;
        final String restoreJobId;
        final String restoreState;
        final long attemptedAt;
        try (Lease lease = acquireLifecycle(backup.getVmId())) {
            BackupVO tracked = backupDao.findById(backup.getId());
            if (tracked == null) { return; }
            backupDao.loadDetails(tracked);
            // Operator requests are resumed by their provider's deletion coordinator, including their accepted scope.
            if (BackupDeletionService.isPending(tracked)) { return; }
            if (StringUtils.isNotBlank(tracked.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY))) {
                try {
                    if (deleteLocked(tracked.getId(), cleanup, inventory)) {
                        removeDeletedBackupLocked(tracked.getId());
                    }
                } catch (RuntimeException e) {
                    saveCleanupState(tracked.getId(), "WAITING", e.getMessage());
                    logger.debug("Volume backup [{}] cleanup is pending: {}", tracked.getUuid(), e.getMessage());
                }
                return;
            }
            manifestJson = tracked.getDetail(ThirdPartyBackupManifest.DETAIL_KEY);
            manifest = ThirdPartyBackupManifest.fromJson(manifestJson);
            if (!manifest.isComplete() || (!Backup.Status.BackedUp.equals(tracked.getStatus())
                    && !Backup.Status.Expired.equals(tracked.getStatus())
                    && StringUtils.isBlank(tracked.getDetail(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY)))) { return; }
            manifest.validate(true);
            originalStatus = tracked.getStatus();
            restoreJobId = tracked.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL);
            restoreState = tracked.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL);
            attemptedAt = System.currentTimeMillis();
        }
        // Provider queries may involve many SSH calls. Do not hold the VM mutation lease
        // while reading a completed backup's external catalog: restore admission needs it too.
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        java.util.Set<String> available = new java.util.LinkedHashSet<>();
        RuntimeException queryFailure = null;
        for (ThirdPartyBackupManifest.Artifact artifact : manifest.getRequiredArtifacts()) {
            try {
                if (!inventory.exists(artifact)) { missing.add(artifact.path); }
                else { available.add(artifact.path); }
            } catch (RuntimeException e) {
                // An unavailable query must not hide a confirmed expiration of a different required image.
                if (queryFailure == null) { queryFailure = e; }
            }
        }
        try (Lease lease = acquireLifecycle(backup.getVmId())) {
            BackupVO tracked = backupDao.findById(backup.getId());
            if (tracked == null) { return; }
            backupDao.loadDetails(tracked);
            // Discard a snapshot overtaken by deletion, artifact reconciliation or a restore.
            if (BackupDeletionService.isPending(tracked)
                    || StringUtils.isNotBlank(tracked.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY))
                    || tracked.getStatus() != originalStatus
                    || !java.util.Objects.equals(manifestJson, tracked.getDetail(ThirdPartyBackupManifest.DETAIL_KEY))
                    || !java.util.Objects.equals(restoreJobId, tracked.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL))
                    || !java.util.Objects.equals(restoreState, tracked.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL))) { return; }
            ThirdPartyBackupManifest.Catalog catalog = new Gson().fromJson(tracked.getDetail(ThirdPartyBackupManifest.CATALOG_KEY),
                    ThirdPartyBackupManifest.Catalog.class);
            if (catalog == null) { catalog = new ThirdPartyBackupManifest.Catalog(); }
            if (catalog.attemptedAt > attemptedAt) { return; }
            catalog.attemptedAt = attemptedAt;
            if (queryFailure != null) {
                catalog.expiredSince = 0;
                java.util.Set<String> confirmed = new java.util.LinkedHashSet<>(catalog.missing);
                confirmed.removeAll(available);
                confirmed.addAll(missing);
                catalog.missing = new java.util.ArrayList<>(confirmed);
                if (!confirmed.isEmpty()) {
                    // A confirmed missing image is enough to block restore, even when another query fails.
                    catalog.state = veeamFullMissing(manifest, confirmed) ? "PARTIAL"
                            : "EXPIRED".equals(catalog.state) ? "EXPIRED" : "PARTIAL";
                    markCatalogUnavailable(tracked, catalog.state, confirmed);
                    saveCleanupState(tracked.getId(), "RETAINED", "Remaining artifact availability is unconfirmed; no expiration cleanup was requested");
                }
                catalog.error = StringUtils.defaultString(queryFailure.getMessage(), "External catalog query could not be confirmed");
                backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupManifest.CATALOG_KEY, new Gson().toJson(catalog), false);
                // Keep the last confirmed availability and every artifact on transient failures.
                throw queryFailure;
            }
            catalog.checkedAt = catalog.attemptedAt;
            catalog.error = null;
            catalog.missing = new java.util.ArrayList<>(missing);
            boolean ownedExpired = manifest.getOwnedArtifacts().stream().allMatch(artifact -> missing.contains(artifact.path));
            boolean veeamIncrementalFullMissing = veeamFullMissing(manifest, missing);
            if (!ownedExpired) { catalog.expiredSince = 0; }
            else if (catalog.expiredSince <= 0) { catalog.expiredSince = catalog.attemptedAt; }
            catalog.state = missing.isEmpty() ? "AVAILABLE"
                    : veeamIncrementalFullMissing ? "PARTIAL" : ownedExpired ? "EXPIRED" : "PARTIAL";
            backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupManifest.CATALOG_KEY, new Gson().toJson(catalog), false);
            if (missing.isEmpty()) {
                boolean retentionExpired = Boolean.parseBoolean(tracked.getDetail(VEEAM_RETENTION_EXPIRED))
                        || veeamRetentionElapsed(tracked, manifest, catalog.checkedAt);
                if (retentionExpired) {
                    backupDetailsDao.addDetail(tracked.getId(), VEEAM_RETENTION_EXPIRED, Boolean.TRUE.toString(), false);
                    backupDetailsDao.removeDetail(tracked.getId(), ThirdPartyBackupManifest.CATALOG_FAILURE_KEY);
                    if (!Backup.Status.Expired.equals(tracked.getStatus())) {
                        BackupVO update = backupDao.createForUpdate(tracked.getId());
                        update.setStatus(Backup.Status.Expired);
                        backupDao.update(tracked.getId(), update);
                    }
                    saveCleanupState(tracked.getId(), "RETAINED", "Veeam Job retention elapsed; external artifacts remain under Veeam control");
                    return;
                }
                if (Backup.Status.Expired.equals(tracked.getStatus())
                        || StringUtils.isNotBlank(tracked.getDetail(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY))) {
                    backupDetailsDao.removeDetail(tracked.getId(), ThirdPartyBackupManifest.CATALOG_FAILURE_KEY);
                    BackupVO update = backupDao.createForUpdate(tracked.getId());
                    update.setStatus(Backup.Status.BackedUp);
                    backupDao.update(tracked.getId(), update);
                }
                saveCleanupState(tracked.getId(), "COMPLETED".equals(tracked.getDetail(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY))
                        ? "COMPLETED" : "NONE", null);
                return;
            }
            markCatalogUnavailable(tracked, catalog.state, missing);
            if (ownedExpired) {
                if (catalog.attemptedAt - catalog.expiredSince < ThirdPartyBackupManifest.EXPIRATION_CONFIRMATION_MS) {
                    saveCleanupState(tracked.getId(), "WAITING", "External artifact absence will be reconfirmed before expiration cleanup");
                    return;
                }
                saveCleanupState(tracked.getId(), "WAITING", "External artifacts have expired; local artifacts and job records await cleanup");
                try {
                    // Persist expiration intent only after checking dependencies. Do not turn it into an operator deletion.
                    validateDeletion(tracked, manifest);
                    DeleteProgress progress = new DeleteProgress();
                    progress.policyExpiration = true;
                    saveDeleteProgress(tracked, progress);
                    if (deleteLocked(tracked.getId(), cleanup, inventory)) {
                        removeDeletedBackupLocked(tracked.getId());
                    }
                } catch (RuntimeException e) {
                    saveCleanupState(tracked.getId(), "WAITING", e.getMessage());
                    logger.debug("Expired volume backup [{}] is retained for cleanup: {}", tracked.getUuid(), e.getMessage());
                }
            } else {
                saveCleanupState(tracked.getId(), "RETAINED", "Remaining external artifacts follow their provider retention policy; explicit deletion is available");
            }
        }
    }

    private boolean veeamRetentionElapsed(BackupVO backup, ThirdPartyBackupManifest manifest, long checkedAt) {
        if (!"ablestack-veeam".equals(manifest.getProvider()) || manifest.getVolumes().isEmpty()
                || manifest.getVolumes().get(0).chain.isEmpty()) { return false; }
        String fullUuid = manifest.getVolumes().get(0).chain.get(0).backupUuid;
        if (manifest.getVolumes().stream().anyMatch(volume -> volume.chain.isEmpty()
                || !fullUuid.equals(volume.chain.get(0).backupUuid))) { return false; }
        BackupVO full = backup.getUuid().equals(fullUuid) ? backup : backupDao.findByUuid(fullUuid);
        if (full == null || !java.util.Objects.equals(full.getVmId(), backup.getVmId())) { return false; }
        backupDao.loadDetails(full);
        if (!Boolean.parseBoolean(full.getDetail(VEEAM_RETENTION_MANAGED))) { return false; }
        long completedAt = NumberUtils.toLong(full.getDetail(VEEAM_RETENTION_COMPLETED_AT), 0L);
        if (completedAt <= 0 || completedAt > checkedAt) { return false; }
        if (StringUtils.isBlank(full.getDetail(ThirdPartyBackupManifest.DETAIL_KEY))) { return false; }
        ThirdPartyBackupManifest fullManifest = ThirdPartyBackupManifest.fromJson(full.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        if (!"ablestack-veeam".equals(fullManifest.getProvider()) || !"FULL".equalsIgnoreCase(fullManifest.getBackupType())) {
            return false;
        }
        if (fullManifest.getOwnedArtifacts().stream().anyMatch(artifact -> artifact.getProviderNumber("retentionDays") == null)) { return false; }
        int[] days = fullManifest.getOwnedArtifacts().stream().mapToInt(artifact -> artifact.getProviderNumber("retentionDays")).distinct().toArray();
        return days.length == 1 && days[0] >= 1 && days[0] <= 730
                && checkedAt - completedAt >= TimeUnit.DAYS.toMillis(days[0]);
    }

    static boolean veeamFullMissing(ThirdPartyBackupManifest manifest, java.util.Set<String> missing) {
        if (!"ablestack-veeam".equals(manifest.getProvider())
                || !"INCREMENTAL".equalsIgnoreCase(manifest.getBackupType())) {
            return false;
        }
        return manifest.getVolumes().stream()
                .filter(volume -> volume.chain != null && !volume.chain.isEmpty())
                .map(volume -> volume.chain.get(0))
                .anyMatch(root -> !manifest.getBackupUuid().equals(root.backupUuid) && missing.contains(root.path));
    }

    private void markCatalogUnavailable(BackupVO tracked, String catalogState, java.util.Set<String> missing) {
        String reason = "Required backup artifacts are absent from the external catalog: " + String.join(", ", missing);
        Backup.Status status = "EXPIRED".equals(catalogState) ? Backup.Status.Expired : Backup.Status.Failed;
        if (!reason.equals(tracked.getDetail(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY))
                || status != tracked.getStatus()) {
            backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupManifest.CATALOG_FAILURE_KEY, reason, false);
            tracked.setStatus(status);
            // Update status without replacing details concurrently saved by restore tracking.
            BackupVO update = backupDao.createForUpdate(tracked.getId());
            update.setStatus(status);
            backupDao.update(tracked.getId(), update);
            logger.warn("Volume backup [{}] cannot be restored: {}", tracked.getUuid(), reason);
        }
    }

    @Override
    public void removeDeletedBackup(Backup backup) {
        try (Lease lease = acquireLifecycle(backup.getVmId())) { removeDeletedBackupLocked(backup.getId()); }
    }

    private void removeDeletedBackupLocked(long id) {
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            BackupVO tracked = backupDao.lockRow(id, true);
            if (tracked == null || tracked.getRemoved() != null) { return true; }
            backupDao.loadDetails(tracked);
            DeleteProgress progress = new Gson().fromJson(tracked.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY), DeleteProgress.class);
            if (progress == null || !progress.complete) { throw new CloudRuntimeException("Logical backup cleanup has not completed"); }
            if (!backupDao.remove(id)) { throw new CloudRuntimeException("Unable to remove cleaned up logical backup"); }
            if (!Boolean.parseBoolean(tracked.getDetail(AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL))) {
                resourceLimitService.decrementResourceCount(tracked.getAccountId(), com.cloud.configuration.Resource.ResourceType.backup);
                resourceLimitService.decrementResourceCount(tracked.getAccountId(), com.cloud.configuration.Resource.ResourceType.backup_storage,
                        tracked.getSize() == null ? 0L : tracked.getSize());
            }
            backupDetailsDao.removeDetails(id);
            return true;
        });
    }

    @Override
    public Host selectBackupHost(com.cloud.vm.VirtualMachine vm, String provider, java.util.List<Long> poolIds, long requiredBytes) {
        return selectWorkerHost(vm, provider, poolIds, null, requiredBytes, "backup");
    }

    static final String HOST_POLICY_PLACEMENT_PREFIX = "backup.host.policy.";

    static class HostPolicyPlacement {
        int version = 1;
        String vmUuid;
        String provider;
        Long offeringId;
        long hostId;
        String policy;
    }

    @Override
    public Host resolveHostPolicyBackupHost(com.cloud.vm.VirtualMachine vm, String provider, String policy,
            Host requestingHost, java.util.function.Predicate<Host> eligible) {
        Long historical = AblestackBackupFrameworkUtils.getHostPolicyBackupHostId(vm);
        if (historical != null) { return hostDao.findById(historical); }
        if (vm.getState() != com.cloud.vm.VirtualMachine.State.Stopped) { return null; }
        // Only discovery may claim a first Host. Execution reads the recorded choice under its existing lifecycle lease.
        if (requestingHost == null) { return resolveHostlessPolicyBackup(vm, provider, policy, null, eligible); }
        com.cloud.utils.db.GlobalLock placementLock = com.cloud.utils.db.GlobalLock.getInternLock("backup.volume.lifecycle." + vm.getId());
        boolean acquired = false;
        try {
            acquired = placementLock.lock(1);
            if (!acquired) { return null; }
            var current = vmDao.findById(vm.getId());
            if (current == null || current.getRemoved() != null || current.getState() != com.cloud.vm.VirtualMachine.State.Stopped
                    || current.getLastHostId() != null || !java.util.Objects.equals(vm.getBackupOfferingId(), current.getBackupOfferingId())) {
                return null;
            }
            return resolveHostlessPolicyBackup(current, provider, policy, requestingHost, eligible);
        } finally {
            if (acquired) { placementLock.unlock(); }
            placementLock.releaseRef();
        }
    }

    private Host resolveHostlessPolicyBackup(com.cloud.vm.VirtualMachine vm, String provider, String policy,
            Host requestingHost, java.util.function.Predicate<Host> eligible) {
        Backup previous = vm.getBackupOfferingId() == null ? null
                : backupDao.listByVmIdAndOffering(vm.getDataCenterId(), vm.getId(), vm.getBackupOfferingId()).stream()
                        .filter(backup -> backup.getStatus() == Backup.Status.BackedUp)
                        .max(java.util.Comparator.comparing(Backup::getDate).thenComparingLong(Backup::getId)).orElse(null);
        if (previous != null) {
            if (!(previous instanceof BackupVO)) { throw new CloudRuntimeException("BACKUP_HOST_UNCONFIRMED: Cannot load the previous backup"); }
            backupDao.loadDetails((BackupVO) previous);
            Host host = previous.getHostId() == null ? null : hostDao.findById(previous.getHostId());
            ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(previous.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
            manifest.validate(true);
            String source = manifest.getCurrentArtifacts().get(0).sourceHost;
            if (host == null && previous.getHostId() == null) { host = hostDao.findByName(source); }
            final Host recorded = host;
            if (recorded == null || !previous.getUuid().equals(manifest.getBackupUuid())
                    || !provider.equals(manifest.getProvider()) || !vm.getInstanceName().equals(manifest.getVmName())
                    || manifest.getCurrentArtifacts().stream().anyMatch(artifact -> !recorded.getName().equals(artifact.sourceHost))) {
                throw new CloudRuntimeException("BACKUP_HOST_UNCONFIRMED: Previous backup Host and manifest disagree; no new Worker was selected");
            }
            String recordedPolicy = previous.getDetail(AblestackBackupFrameworkUtils.getHostPolicyBackupPolicyKey(provider));
            if (StringUtils.isBlank(recordedPolicy)) { throw new CloudRuntimeException("BACKUP_HOST_UNCONFIRMED: Previous backup policy is missing"); }
            return policy == null || policy.equals(recordedPolicy) ? recorded : null;
        }
        var detail = vmDetailsDao.findDetail(vm.getId(), HOST_POLICY_PLACEMENT_PREFIX + provider);
        if (detail != null) {
            HostPolicyPlacement saved = new Gson().fromJson(detail.getValue(), HostPolicyPlacement.class);
            if (saved == null || saved.version != 1 || saved.hostId <= 0 || !vm.getUuid().equals(saved.vmUuid)
                    || !provider.equals(saved.provider) || StringUtils.isBlank(saved.policy)
                    || (saved.offeringId != null && !saved.offeringId.equals(vm.getBackupOfferingId()))) {
                throw new CloudRuntimeException("BACKUP_HOST_UNCONFIRMED: Saved policy placement is invalid; no new Worker was selected");
            }
            return policy == null || policy.equals(saved.policy) ? hostDao.findById(saved.hostId) : null;
        }
        if (requestingHost == null) {
            throw new CloudRuntimeException("BACKUP_HOST_UNCONFIRMED: Run the configured Host policy to select the first backup Worker");
        }
        var disks = volumeDao.findByInstance(vm.getId());
        if (disks == null || disks.isEmpty() || disks.stream().anyMatch(disk -> disk.getState() != com.cloud.storage.Volume.State.Ready
                || disk.getPoolId() == null || StringUtils.isBlank(disk.getPath()) || disk.getSize() <= 0)) { return null; }
        if (vm.getBackupOfferingId() != null) {
            for (Backup prior : backupDao.listByVmIdAndOffering(vm.getDataCenterId(), vm.getId(), vm.getBackupOfferingId())) {
                if (prior.getStatus() == Backup.Status.BackingUp || prior.getStatus() == Backup.Status.Restoring) { return null; }
                if (prior instanceof BackupVO) { backupDao.loadDetails((BackupVO) prior); }
                if (isFailedPipeline(prior) && ThirdPartyBackupVolumeService.needsBackupCleanup(prior)) {
                    throw new CloudRuntimeException("BACKUP_HOST_UNCONFIRMED: Previous attempt cleanup must complete before selecting a Worker");
                }
            }
        }
        Host selected;
        try {
            selected = selectWorkerHost(vm, provider, disks.stream().map(com.cloud.storage.VolumeVO::getPoolId)
                    .collect(java.util.stream.Collectors.toList()), requestingHost.getName(),
                    disks.stream().mapToLong(com.cloud.storage.VolumeVO::getSize).max().orElseThrow(), "backup", eligible);
        } catch (CloudRuntimeException e) {
            logger.warn("Hostless VM [{}] is not eligible for Host [{}] policy [{}]: {}", vm.getUuid(), requestingHost.getId(), policy, e.getMessage());
            return null;
        }
        HostPolicyPlacement placement = new HostPolicyPlacement();
        placement.vmUuid = vm.getUuid();
        placement.provider = provider;
        placement.offeringId = vm.getBackupOfferingId();
        placement.hostId = selected.getId();
        placement.policy = policy;
        vmDetailsDao.addDetail(vm.getId(), HOST_POLICY_PLACEMENT_PREFIX + provider, new Gson().toJson(placement), false);
        return selected;
    }

    @Override
    public void validateHostPolicyBackupChain(com.cloud.vm.VirtualMachine vm, Backup parent, Host host, String policy,
            com.cloud.agent.api.Command inspection) {
        if (!(inspection instanceof CheckBackupIncrementalSourceCommand)) { throw new CloudRuntimeException("Invalid incremental source inspection"); }
        var command = (CheckBackupIncrementalSourceCommand) inspection;
        String checkpointName = command.getCheckpointName();
        var paths = command.getPaths();
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(parent.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        manifest.validate(true);
        if (StringUtils.isBlank(checkpointName) || paths == null || paths.size() != manifest.getVolumes().size()
                || !vm.getInstanceName().equals(manifest.getVmName()) || !vm.getInstanceName().equals(command.getVmName())
                || !command.isStopped() || vm.getState() != com.cloud.vm.VirtualMachine.State.Stopped
                || manifest.getVolumes().stream().anyMatch(volume -> !command.getEngine().equals(volume.engine))
                || manifest.getCurrentArtifacts().stream().anyMatch(artifact -> !checkpointName.equals(artifact.checkpointName))) {
            throw new CloudRuntimeException("BACKUP_INCREMENTAL_SOURCE_UNCONFIRMED: Source inspection differs from the recorded baseline");
        }
        if ((parent.getHostId() != null && parent.getHostId() != host.getId())
                || manifest.getCurrentArtifacts().stream().anyMatch(artifact -> !host.getName().equals(artifact.sourceHost))
                || !parent.getUuid().equals(manifest.getBackupUuid())
                || !policy.equals(parent.getDetail(AblestackBackupFrameworkUtils.getHostPolicyBackupPolicyKey(manifest.getProvider())))) {
            throw new CloudRuntimeException("BACKUP_CHAIN_HOST_MISMATCH: Previous backup Host or policy differs; incremental backup is deferred");
        }
        try {
            Answer answer = agentManager.send(host.getId(), command);
            var proof = answer == null || !answer.getResult() ? null : new Gson().fromJson(answer.getDetails(), com.google.gson.JsonObject.class);
            if (proof == null || !proof.has("version") || proof.get("version").getAsInt() != 1
                    || !proof.has("validated") || !proof.get("validated").getAsBoolean()
                    || !proof.has("vmName") || !proof.has("checkpointName") || !proof.has("volumeCount")
                    || !vm.getInstanceName().equals(proof.get("vmName").getAsString())
                    || !checkpointName.equals(proof.get("checkpointName").getAsString())
                    || paths.size() != proof.get("volumeCount").getAsInt()) {
                throw new CloudRuntimeException("BACKUP_INCREMENTAL_SOURCE_UNCONFIRMED: Parent snapshot/bitmap verification failed; no Full fallback was started"
                        + (answer == null || answer.getResult() ? "" : ": " + answer.getDetails()));
            }
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
            throw new CloudRuntimeException("BACKUP_INCREMENTAL_SOURCE_UNCONFIRMED: Unable to inspect the previous baseline", e);
        }
    }

    @Override
    public Host selectRestoreHost(com.cloud.vm.VirtualMachine vm, String provider, java.util.List<Long> poolIds,
            String hostIdentifier, long requiredBytes) {
        return selectRestoreHost(vm, provider, poolIds, hostIdentifier, requiredBytes, host -> true);
    }

    @Override
    public Host selectRestoreHost(com.cloud.vm.VirtualMachine vm, String provider, java.util.List<Long> poolIds,
            String hostIdentifier, long requiredBytes, java.util.function.Predicate<Host> eligible) {
        return selectWorkerHost(vm, provider, poolIds, hostIdentifier, requiredBytes, "restore", eligible);
    }

    private Host selectWorkerHost(com.cloud.vm.VirtualMachine vm, String provider, java.util.List<Long> poolIds,
            String hostIdentifier, long requiredBytes, String operation) {
        return selectWorkerHost(vm, provider, poolIds, hostIdentifier, requiredBytes, operation, host -> true);
    }

    private Host selectWorkerHost(com.cloud.vm.VirtualMachine vm, String provider, java.util.List<Long> poolIds,
            String hostIdentifier, long requiredBytes, String operation, java.util.function.Predicate<Host> eligible) {
        stagingService.requireEnabled();
        java.util.List<Long> connected = poolHostDao.findHostsConnectedToPools(poolIds.stream().distinct()
                .collect(java.util.stream.Collectors.toList()));
        java.util.List<com.cloud.host.HostVO> candidates = new java.util.ArrayList<>();
        if (StringUtils.isNotBlank(hostIdentifier)) {
            com.cloud.host.HostVO host = hostDao.findByName(hostIdentifier);
            if (host == null) { host = hostDao.findByIp(hostIdentifier); }
            if (host != null) { candidates.add(host); }
        } else if (com.cloud.vm.VirtualMachine.State.Running.equals(vm.getState())) {
            com.cloud.host.HostVO host = vm.getHostId() == null ? null : hostDao.findById(vm.getHostId());
            if (host != null) { candidates.add(host); }
        } else {
            connected.forEach(id -> {
                com.cloud.host.HostVO host = hostDao.findById(id);
                if (host != null) { candidates.add(host); }
            });
            Long preferred = vm.getHostId() != null ? vm.getHostId() : vm.getLastHostId();
            java.util.List<ThirdPartyBackupAdmission.Entry> jobs = admissionEntries();
            candidates.sort(java.util.Comparator.comparingInt((com.cloud.host.HostVO host) -> restorePlacementSlotRank(host, jobs))
                    .thenComparingLong(host -> jobs.stream()
                    .filter(entry -> entry.hostId == host.getId() && (entry.occupiesSlot() || "WAITING".equals(entry.state))).count())
                    .thenComparingInt(host -> java.util.Objects.equals(preferred, host.getId()) ? 0 : 1).thenComparingLong(Host::getId));
        }
        long required = Math.addExact(requiredBytes, stagingService.getCapacityBufferBytes(requiredBytes));
        com.cloud.host.HostVO waitingHost = null;
        for (com.cloud.host.HostVO host : candidates) {
            if (host.getDataCenterId() != vm.getDataCenterId() || !connected.contains(host.getId())
                    || poolIds.stream().anyMatch(poolId -> poolHostDao.findByPoolHost(poolId, host.getId()) == null)
                    || !com.cloud.host.Status.Up.equals(host.getStatus())
                    || host.getRemoved() != null || host.getResourceState() != com.cloud.resource.ResourceState.Enabled
                    || !com.cloud.hypervisor.Hypervisor.HypervisorType.KVM.equals(host.getHypervisorType())
                    || (com.cloud.vm.VirtualMachine.State.Running.equals(vm.getState())
                            && !java.util.Objects.equals(vm.getHostId(), host.getId()))) { continue; }
            try {
                if (!eligible.test(host)) { continue; }
                if (stagingService.getAvailableBytes(host, java.nio.file.Path.of(stagingService.getStageRootPath(provider))
                        .resolve(operation).toString()) >= required) { return host; }
                if (waitingHost == null) { waitingHost = host; }
            } catch (RuntimeException e) {
                logger.debug("{} staging is unavailable on Host [{}]: {}", operation, host.getId(), e.getMessage());
            }
        }
        if (waitingHost != null) { return waitingHost; }
        throw new CloudRuntimeException("No available KVM Worker Host can access every " + operation + " datastore and the configured staging storage");
    }

    private int restorePlacementSlotRank(Host host, java.util.List<ThirdPartyBackupAdmission.Entry> jobs) {
        ThirdPartyBackupAdmission.Entry candidate = new ThirdPartyBackupAdmission.Entry();
        candidate.hostId = host.getId();
        candidate.clusterId = host.getClusterId();
        return slotReason(candidate, jobs) == null ? 0 : 1;
    }

    @Override
    public boolean start() {
        executor = Executors.newScheduledThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "thirdparty-volume-transfer");
            thread.setDaemon(true);
            return thread;
        });
        restoreExecutor = Executors.newScheduledThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "thirdparty-volume-restore");
            thread.setDaemon(true);
            return thread;
        });
        cleanupExecutor = Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "thirdparty-source-cleanup");
            thread.setDaemon(true);
            return thread;
        });
        copyExecutor = Executors.newScheduledThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "thirdparty-copy-status");
            thread.setDaemon(true);
            return thread;
        });
        cleanupExecutor.scheduleWithFixedDelay(() -> {
            try {
                externalRestoreCleanup().resumePending();
                if (!recoveredCompletedJobRecords) {
                    for (BackupDetailVO detail : backupDetailsDao.findDetails(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY, "COMPLETED", false)) {
                        BackupVO backup = backupDao.findById(detail.getResourceId());
                        if (backup == null) { continue; }
                        backupDao.loadDetails(backup);
                        if (backup.getStatus() == Backup.Status.BackedUp
                                && !"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY))) {
                            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
                        }
                    }
                    recoveredCompletedJobRecords = true;
                }
                for (BackupDetailVO detail : backupDetailsDao.findDetails(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY, "WAITING", false)) {
                    trackSourceCleanup(detail.getResourceId());
                }
                for (String state : java.util.List.of("WAITING", "RUNNING")) {
                    for (BackupDetailVO detail : backupDetailsDao.findDetails(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, state, false)) {
                        reconcileSuccessfulBackupRecords(detail.getResourceId());
                    }
                }
            } catch (RuntimeException e) { logger.warn("Source cleanup recovery is temporarily unavailable", e); }
        }, 1, 30, TimeUnit.SECONDS);
        return true;
    }

    @Override
    public boolean stop() {
        if (executor != null) { executor.shutdownNow(); }
        if (restoreExecutor != null) { restoreExecutor.shutdownNow(); }
        if (cleanupExecutor != null) { cleanupExecutor.shutdownNow(); }
        if (copyExecutor != null) { copyExecutor.shutdownNow(); }
        pending.clear();
        restores.clear();
        sourceCleanups.clear();
        completedCopies.clear();
        return true;
    }

    @Override
    public void track(Backup backup, Host host, Transfer transfer) {
        if (backup == null || executor == null) { return; }
        if (backup.getStatus() == Backup.Status.BackedUp) {
            if (transfer.needsCompletedReconciliation(backup)) { trackCompletedCopies(backup.getId(), transfer); }
            return;
        }
        if (host == null && !localFinalizationCompleted(backup)) { return; }
        if (host != null) { requireBackupWorker(backup, host); }
        if (!localFinalizationCompleted(backup)) { registerAdmission(backup.getId(), host, backup.getUuid(), "BACKUP"); }
        pending.computeIfAbsent(backup.getId(), id -> executor.scheduleWithFixedDelay(() -> {
            try {
                BackupVO current = backupDao.findById(backup.getId());
                if (current == null) {
                    finishBackupTracking(backup.getId());
                } else {
                    backupDao.loadDetails(current);
                    boolean cleanupReleased = !ThirdPartyBackupVolumeService.needsBackupCleanup(current);
                    if (current.getStatus() == Backup.Status.BackedUp && transfer.needsCompletedReconciliation(current)) {
                        trackCompletedCopies(current.getId(), transfer);
                    }
                    if (current.getStatus() != Backup.Status.BackingUp && (!isFailedPipeline(current) || cleanupReleased)) {
                        finishBackupTracking(backup.getId());
                        return;
                    }
                    reconcile(current, host, transfer);
                }
            } catch (RuntimeException e) { logger.warn("Volume job reconciliation failed for backup [{}]", backup.getId(), e); }
        }, 1, 5, TimeUnit.SECONDS));
    }

    private void finishBackupTracking(long backupId) {
        java.util.concurrent.ScheduledFuture<?> task = pending.remove(backupId);
        if (task != null) { task.cancel(false); }
    }

    private void trackCompletedCopies(long backupId, Transfer transfer) {
        if (copyExecutor == null) { return; }
        completedCopies.computeIfAbsent(backupId, id -> copyExecutor.scheduleWithFixedDelay(() -> {
            try {
                BackupVO backup = backupDao.findById(id);
                if (backup != null) { backupDao.loadDetails(backup); }
                if (backup == null || backup.getStatus() != Backup.Status.BackedUp
                        || ThirdPartyBackupVolumeService.isDeletionPending(backup) || !transfer.reconcileCompleted(backup)) {
                    java.util.concurrent.ScheduledFuture<?> task = completedCopies.remove(id);
                    if (task != null) { task.cancel(false); }
                }
            } catch (RuntimeException e) { logger.warn("Secondary copy inspection remains pending for backup [{}]: {}", id, e.getMessage()); }
        }, 1, 30, TimeUnit.SECONDS));
    }

    private void trackSourceCleanup(long backupId) {
        if (cleanupExecutor == null) { return; }
        sourceCleanups.computeIfAbsent(backupId, id -> cleanupExecutor.scheduleWithFixedDelay(() -> {
            GlobalLock lock = null;
            boolean acquired = false;
            try {
                BackupVO backup = backupDao.findById(id);
                if (backup == null) { finishSourceCleanup(id); return; }
                lock = GlobalLock.getInternLock("backup.volume." + backup.getUuid());
                acquired = lock.lock(1);
                if (!acquired) { return; }
                backupDao.loadDetails(backup);
                if (!"WAITING".equals(backup.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY))) {
                    finishSourceCleanup(id); return;
                }
                if (backup.getStatus() == Backup.Status.BackingUp) { return; }
                ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
                manifest.validate(true);
                Host host = getWorkerHost(backup, "BACKUP");
                if (host == null || !com.cloud.host.Status.Up.equals(host.getStatus())) {
                    throw new CloudRuntimeException("Source Host is unavailable; parent checkpoint cleanup remains pending");
                }
                Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "CLEANUP_COMPLETED", -1, manifest.toJson()));
                if (answer == null || !answer.getResult()) {
                    throw new CloudRuntimeException(answer == null ? "No source cleanup response" : answer.getDetails());
                }
                backupDetailsDao.addDetail(id, ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY, "COMPLETED", false);
                backupDetailsDao.removeDetail(id, ThirdPartyBackupManifest.SOURCE_CLEANUP_DETAILS_KEY);
                backupDao.loadDetails(backup);
                cleanupSuccessfulBackupRecords(backup, host);
                finishSourceCleanup(id);
            } catch (Exception e) {
                try { backupDetailsDao.addDetail(id, ThirdPartyBackupManifest.SOURCE_CLEANUP_DETAILS_KEY, StringUtils.defaultString(e.getMessage()), false); }
                catch (RuntimeException failure) { logger.warn("Unable to persist snapshot cleanup failure for backup [{}]", id, failure); }
                logger.debug("Source parent checkpoint cleanup remains pending for backup [{}]: {}", id, e.getMessage());
            } finally {
                if (acquired) { lock.unlock(); }
                if (lock != null) { lock.releaseRef(); }
            }
        }, 1, 30, TimeUnit.SECONDS));
    }

    private void finishSourceCleanup(long id) {
        java.util.concurrent.ScheduledFuture<?> task = sourceCleanups.remove(id);
        if (task != null) { task.cancel(false); }
    }

    @Override
    public ThirdPartyBackupRestore.Plan prepareRestore(Backup backup, Host host, java.util.List<String> volumeUuids,
            java.util.List<Long> targetVolumeBytes, String targetVmName, int timeout) {
        try (Lease lease = acquireLifecycle(backup.getVmId())) {
            BackupVO current = backupDao.findById(backup.getId());
            if (current == null) { throw new CloudRuntimeException("Backup no longer exists"); }
            backupDao.loadDetails(current);
            if (BackupDeletionService.isPending(current)) { throw new CloudRuntimeException("Backup deletion is pending"); }
            return prepareRestoreWithLock(backup, host, volumeUuids, targetVolumeBytes, targetVmName, timeout);
        }
    }

    private ThirdPartyBackupRestore.Plan prepareRestoreWithLock(Backup backup, Host host, java.util.List<String> volumeUuids,
            java.util.List<Long> targetVolumeBytes, String targetVmName, int timeout) {
        GlobalLock lock = GlobalLock.getInternLock(ThirdPartyBackupRestore.prepareLockName(backup.getUuid()));
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Another restore is being prepared for this backup"); }
            return withStagingConfigurationLock(() ->
                    prepareRestoreLocked(backup, host, volumeUuids, targetVolumeBytes, targetVmName, timeout));
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private ThirdPartyBackupRestore.Plan prepareRestoreLocked(Backup backup, Host host, java.util.List<String> volumeUuids,
            java.util.List<Long> targetVolumeBytes, String targetVmName, int timeout) {
        stagingService.requireEnabled();
        BackupVO tracked = backupDao.findById(backup.getId());
        if (tracked == null) { throw new CloudRuntimeException("Selected backup no longer exists"); }
        backupDao.loadDetails(tracked);
        if (StringUtils.isNotBlank(tracked.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY))
                || StringUtils.isNotBlank(tracked.getDetail(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY))) {
            throw new CloudRuntimeException("This logical backup is being deleted or has missing external artifacts");
        }
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(tracked.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        manifest.validate(true);
        String previousJson = tracked.getDetail(ThirdPartyBackupRestore.PLAN_KEY);
        if (StringUtils.isNotBlank(previousJson)) {
            ThirdPartyBackupRestore.Plan previous = new Gson().fromJson(previousJson, ThirdPartyBackupRestore.Plan.class);
            if (!"COMPLETED".equals(tracked.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY))) {
                throw new CloudRuntimeException("The previous restore must finish external reconciliation and staging cleanup before another attempt");
            }
            ensureRestoreOperation(tracked, previous);
            requireRestoreWritersTerminated(tracked, previous);
            ThirdPartyBackupAdmission.Entry previousAdmission = readAdmission(tracked.getId(), "RESTORE");
            if (previousAdmission != null && !"RELEASED".equals(previousAdmission.state)) {
                throw new CloudRuntimeException("The previous restore capacity reservation has not been released");
            }
            if (previous.jobId.equals(tracked.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL))) {
                try {
                    Answer answer = agentManager.send(previous.hostId, new AblestackRestoreJobStatusCommand(previous.jobId, null, 0));
                    boolean storedTerminal = java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED")
                            .contains(StringUtils.defaultString(tracked.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL)));
                    boolean missing = answer instanceof BackupAnswer && (StringUtils.isBlank(((BackupAnswer) answer).getState())
                            || "UNKNOWN".equals(((BackupAnswer) answer).getState()));
                    if (!(answer instanceof BackupAnswer) || !answer.getResult()
                            || (!(missing && storedTerminal) && !java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED")
                                    .contains(StringUtils.defaultString(((BackupAnswer) answer).getState())))) {
                        throw new CloudRuntimeException("The previous restore is active or its outcome cannot be confirmed");
                    }
                } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
                    throw new CloudRuntimeException("Cannot confirm the previous restore before starting another", e);
                }
            }
        }
        if (!Backup.Status.BackedUp.equals(tracked.getStatus()) || host == null || volumeUuids == null || volumeUuids.isEmpty()
                || new java.util.HashSet<>(volumeUuids).size() != volumeUuids.size()
                || targetVolumeBytes == null || targetVolumeBytes.size() != volumeUuids.size()
                || targetVmName == null || !targetVmName.matches("[A-Za-z0-9_.-]+")) {
            throw new CloudRuntimeException("Invalid volume restore selection");
        }
        for (int index = 0; index < volumeUuids.size(); index++) {
            String uuid = volumeUuids.get(index);
            ThirdPartyBackupManifest.Volume volume = manifest.getVolumes().stream().filter(v -> v.uuid.equals(uuid))
                    .findFirst().orElseThrow(() -> new CloudRuntimeException("Selected volume is absent from the backup manifest"));
            if (targetVolumeBytes.get(index) == null || targetVolumeBytes.get(index) < volume.provisionedBytes) {
                throw new CloudRuntimeException("Restore destination is smaller than the backed up volume");
            }
        }
        ThirdPartyBackupRestore.Plan plan = new ThirdPartyBackupRestore.Plan();
        // A new attempt must never consume acknowledgement files left by an earlier restore.
        plan.jobId = AblestackBackupFrameworkUtils.createRestoreJobId(manifest.getProvider(), backup.getUuid(), manifest.getVmName(),
                volumeUuids.size() == 1 ? volumeUuids.get(0) : null) + "-" + java.util.UUID.randomUUID();
        plan.hostId = host.getId();
        plan.hostName = host.getName();
        java.nio.file.Path providerRoot = java.nio.file.Path.of(stagingService.getStageRootPath(manifest.getProvider()));
        plan.stageRoot = providerRoot.getParent().toString();
        plan.stagingConfiguration = stagingService.captureConfiguration();
        plan.destination = providerRoot.resolve("restore").resolve(plan.jobId).toString();
        plan.bufferPercent = stagingService.getCapacityBufferPercent();
        plan.primaryStorageCapacityBufferPercent = BackupManager.RestorePrimaryStorageCapacityBufferPercent.value();
        plan.timeout = timeout;
        plan.queueTimeout = BackupManager.ThirdPartyStagingQueueTimeout.value();
        plan.startProtocolVersion = ThirdPartyBackupRestore.START_PROTOCOL_VERSION;
        plan.primaryCapacityVersion = 1;
        plan.vmResultVersion = 1;
        plan.manifest = manifest;
        if (!"ablestack-veeam".equals(manifest.getProvider())) {
            // Old manifests may contain a default 0; do not put it in new restore requests.
            plan.manifest.getRequiredArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", null));
        }
        plan.volumeUuids = new java.util.ArrayList<>(volumeUuids);
        plan.targetVolumeBytes = new java.util.ArrayList<>(targetVolumeBytes);
        plan.targetVmName = targetVmName;
        // This also mounts/validates the configured staging filesystem on the chosen Worker Host.
        stagingService.getAvailableBytes(host, providerRoot.resolve("restore").toString());
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            backupDetailsDao.addDetail(tracked.getId(), ThirdPartyExternalRestore.STARTED_KEY, String.valueOf(System.currentTimeMillis()), false);
            backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupRestore.PLAN_KEY, new Gson().toJson(plan), false);
            ThirdPartyBackupRestore.Operation operation = new ThirdPartyBackupRestore.Operation();
            operation.plan = new Gson().fromJson(new Gson().toJson(plan), ThirdPartyBackupRestore.Plan.class);
            operation.createdAt = System.currentTimeMillis();
            operation.hostState = "STARTING";
            operation.startState = "PREPARING";
            operation.cleanupState = "WAITING";
            operation.cleanupReason = "Restore job has not finished";
            writeRestoreOperation(tracked.getId(), operation);
            backupDetailsDao.removeDetail(tracked.getId(), ThirdPartyBackupRestore.TRANSFER_KEY);
            backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupRestore.CLEANUP_STATE_KEY, "WAITING", false);
            backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupRestore.CLEANUP_DETAILS_KEY, "Restore job has not finished", false);
            backupDetailsDao.addDetail(tracked.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL, plan.jobId, false);
            backupDetailsDao.addDetail(tracked.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "STARTING", false);
            backupDetailsDao.addDetail(tracked.getId(), AblestackBackupFrameworkUtils.RESTORE_HOST_ID_DETAIL, String.valueOf(plan.hostId), false);
            backupDetailsDao.addDetail(tracked.getId(), AblestackBackupFrameworkUtils.RESTORE_HOST_NAME_DETAIL, plan.hostName, false);
            return true;
        });
        prepareRestoreStart(tracked, host, plan);
        return plan;
    }

    private void prepareRestoreStart(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan) {
        GlobalLock lock = GlobalLock.getInternLock(ThirdPartyBackupRestore.lockName(plan.jobId));
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Restore start preparation is being reconciled"); }
            ThirdPartyBackupRestore.Operation operation = readRestoreOperation(backup, plan);
            if (operation == null || !"PREPARING".equals(operation.startState)) {
                throw new CloudRuntimeException("Restore preparation has already been completed or blocked");
            }
            if (operation.cancelRequestedAt > 0) { throw new CloudRuntimeException("Restore cancellation is pending; no preparation command was sent"); }
            requireRestoreWorker(backup, host, plan);
            try {
                registerAdmission(backup.getId(), host, plan.jobId, "RESTORE");
                ThirdPartyBackupRestore.StartReceipt receipt = restoreStartControl(host, plan, "RESTORE_START_PREPARE");
                if (!"PREPARED".equals(receipt.state)) { throw new CloudRuntimeException("Restore start preparation was not accepted"); }
                operation.startState = "PREPARED";
                operation.startCheckedAt = receipt.checkedAt;
                writeRestoreOperation(backup.getId(), operation);
            } catch (Exception e) {
                // No engine dispatch follows a failed preparation. Background reconciliation closes it with a Host fence.
                operation.startFailureReason = "Restore start preparation is unconfirmed: " + e.getMessage();
                writeRestoreOperation(backup.getId(), operation);
                throw new CloudRuntimeException(operation.startFailureReason, e);
            }
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    @Override
    public void markRestoreDispatch(Backup backup, ThirdPartyBackupRestore.Plan plan) {
        GlobalLock lock = GlobalLock.getInternLock(ThirdPartyBackupRestore.lockName(plan.jobId));
        boolean acquired = false;
        try {
            acquired = lock.lock(5);
            if (!acquired) { throw new CloudRuntimeException("Restore dispatch is being reconciled; dispatch was not sent"); }
            BackupVO current = stagingBackup(backup.getId());
            if (!plan.jobId.equals(restorePlan(current).jobId)) { throw new CloudRuntimeException("Restore dispatch attempt changed"); }
            if (isRestoreTargetDeleted(current)) { throw new CloudRuntimeException("Restore target instance was deleted; dispatch was not sent"); }
            ThirdPartyBackupRestore.Operation operation = readRestoreOperation(current, plan);
            if (operation == null || !"PREPARED".equals(operation.startState)) {
                throw new CloudRuntimeException("Restore start is unprepared, already dispatched or permanently blocked");
            }
            if (operation.cancelRequestedAt > 0) { throw new CloudRuntimeException("Restore cancellation is pending; no dispatch is allowed"); }
            operation.startState = "SUBMISSION_PENDING";
            operation.startSubmittedAt = System.currentTimeMillis();
            writeRestoreOperation(current.getId(), operation);
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private ThirdPartyBackupRestore.StartReceipt restoreStartControl(Host host, ThirdPartyBackupRestore.Plan plan, String action)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        if (host == null || host.getId() != plan.hostId) { throw new CloudRuntimeException("Restore start Worker Host differs from the recorded attempt"); }
        Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, action, -1, new Gson().toJson(plan)));
        if (answer == null || !answer.getResult() || StringUtils.isBlank(answer.getDetails())) {
            throw new CloudRuntimeException(answer == null ? "Host did not confirm restore start control" : answer.getDetails());
        }
        ThirdPartyBackupRestore.StartReceipt receipt = new Gson().fromJson(answer.getDetails(), ThirdPartyBackupRestore.StartReceipt.class);
        if (receipt == null || receipt.version != ThirdPartyBackupRestore.START_PROTOCOL_VERSION || receipt.plan == null
                || !new Gson().toJson(plan).equals(new Gson().toJson(receipt.plan)) || receipt.checkedAt <= 0
                || !java.util.Set.of("PREPARED", "INITIALIZED", "START_FAILED").contains(StringUtils.defaultString(receipt.state))) {
            throw new CloudRuntimeException("Host restore start proof differs from the recorded attempt");
        }
        return receipt;
    }

    /** Absence alone is insufficient: a durable Host fence must also reject every delayed start. */
    private boolean finishUnstartedRestore(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan, boolean explicit)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        if (plan.startProtocolVersion != ThirdPartyBackupRestore.START_PROTOCOL_VERSION) { return false; }
        ThirdPartyBackupRestore.Operation operation = ensureRestoreOperation(backup, plan);
        if ("STARTED".equals(operation.startState) || !restoreRecords(backup, plan).isEmpty()) { return false; }
        long submittedAt = operation.startSubmittedAt > 0 ? operation.startSubmittedAt : operation.createdAt;
        if (!explicit && !"START_FAILED".equals(operation.startState) && StringUtils.isBlank(operation.startFailureReason)
                && System.currentTimeMillis() < submittedAt + TimeUnit.SECONDS.toMillis(60)) { return false; }
        if ("PREPARING".equals(operation.startState)) {
            // Preparation alone cannot create an engine or reserve data capacity; repeat only this control handshake.
            ThirdPartyBackupRestore.StartReceipt prepared = restoreStartControl(host, plan, "RESTORE_START_PREPARE");
            if ("INITIALIZED".equals(prepared.state)) {
                operation.startState = "STARTED";
                operation.startCheckedAt = prepared.checkedAt;
                writeRestoreOperation(backup.getId(), operation);
                return false;
            }
        }
        ThirdPartyBackupRestore.StartReceipt receipt = restoreStartControl(host, plan, "RESTORE_START_ABORT");
        operation.startCheckedAt = receipt.checkedAt;
        if (!"START_FAILED".equals(receipt.state)) {
            if ("INITIALIZED".equals(receipt.state)) { operation.startState = "STARTED"; }
            writeRestoreOperation(backup.getId(), operation);
            return false;
        }
        operation.startState = "START_FAILED";
        operation.startFailureReason = receipt.reason;
        operation.hostState = operation.cancelRequestedAt > 0 ? "CANCELED" : "FAILED";
        operation.hostStep = operation.cancelRequestedAt > 0 ? "CANCELED" : "START_FAILED";
        if (operation.cancelRequestedAt > 0) {
            operation.cancelConfirmedAt = receipt.checkedAt;
            operation.cancelReason = "Restore canceled before Host engine initialization; no VM volumes were changed";
        }
        operation.hostCheckedAt = receipt.checkedAt;
        operation.hostError = null;
        if (plan.vmResultVersion == 1) {
            if (operation.vmResult != null && (operation.vmResult.transactionId != null || !"START_FAILED".equals(operation.vmResult.phase))) {
                throw new CloudRuntimeException("VM transaction receipt conflicts with the restore start failure proof");
            }
            ThirdPartyBackupRestore.VmResult result = new ThirdPartyBackupRestore.VmResult();
            result.jobId = plan.jobId;
            result.sourceBackupUuid = plan.manifest.getBackupUuid();
            result.provider = plan.manifest.getProvider();
            result.targetVmName = plan.targetVmName;
            result.phase = "START_FAILED";
            result.outcome = "FAILED";
            result.primaryCleanupState = "NOT_REQUIRED";
            result.failure = receipt.reason;
            result.revision = 1;
            result.updatedAt = receipt.checkedAt;
            for (int i = 0; i < plan.volumeUuids.size(); i++) {
                ThirdPartyBackupRestore.VmVolumeResult volume = new ThirdPartyBackupRestore.VmVolumeResult();
                volume.index = i;
                volume.volumeUuid = plan.volumeUuids.get(i);
                volume.prepareState = volume.switchState = "NOT_STARTED";
                volume.rollbackState = volume.cleanupState = "NOT_REQUIRED";
                result.volumes.add(volume);
            }
            mergeVmRestoreResult(operation, result);
            operation.vmResultCheckedAt = receipt.checkedAt;
            operation.vmResultError = null;
        }
        writeRestoreOperation(backup.getId(), operation);
        if (backupDetailsDao.findDetail(backup.getId(), AblestackSharedRawBackup.restoreKey(plan.jobId)) != null)
            sharedRaw.release(backup, plan.jobId, "RESTORE");
        releaseAdmission(backup.getId(), "RESTORE", plan.jobId);
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, operation.hostState, false);
            backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL,
                    operation.cancelRequestedAt > 0 ? "CANCELED" : "START_FAILED", false);
            backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_PROGRESS_DETAIL, "0", false);
            backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_FAILURE_REASON_DETAIL,
                    operation.cancelRequestedAt > 0 ? operation.cancelReason : StringUtils.defaultIfBlank(receipt.reason, "Restore engine did not start"), false);
            saveRestoreCleanup(backup.getId(), plan.jobId, "COMPLETED", null);
            return true;
        });
        finishRestoreTracking(plan.jobId);
        return true;
    }

    private void confirmRestoreStarted(BackupVO backup, ThirdPartyBackupRestore.Plan plan) {
        if (plan.startProtocolVersion != ThirdPartyBackupRestore.START_PROTOCOL_VERSION) { return; }
        ThirdPartyBackupRestore.Operation operation = ensureRestoreOperation(backup, plan);
        if ("START_FAILED".equals(operation.startState)) { throw new CloudRuntimeException("Host request conflicts with a confirmed restore start fence"); }
        if (!"STARTED".equals(operation.startState)) {
            operation.startState = "STARTED";
            operation.startCheckedAt = System.currentTimeMillis();
            writeRestoreOperation(backup.getId(), operation);
        }
    }

    @Override
    public void trackRestore(Backup backup, Host host, RestoreTransfer transfer) {
        BackupVO tracked = backupDao.findById(backup.getId());
        if (tracked == null || host == null || restoreExecutor == null) { return; }
        backupDao.loadDetails(tracked);
        String json = tracked.getDetail(ThirdPartyBackupRestore.PLAN_KEY);
        if (StringUtils.isBlank(json)) { return; }
        ThirdPartyBackupRestore.Plan plan = new Gson().fromJson(json, ThirdPartyBackupRestore.Plan.class);
        if (!matchesRestoreTracking(tracked, plan.jobId)) { return; }
        if ("COMPLETED".equals(tracked.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY))) { return; }
        requireRestoreWorker(tracked, host, plan);
        restores.computeIfAbsent(plan.jobId, id -> restoreExecutor.scheduleWithFixedDelay(
                () -> reconcileRestore(backup.getId(), host, plan, transfer), 1, 5, TimeUnit.SECONDS));
    }

    private boolean matchesRestoreTracking(Backup backup, String jobId) {
        String active = backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL);
        return jobId.equals(active) || (StringUtils.isBlank(active)
                && jobId.equals(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_CLEANUP_ID_DETAIL)));
    }

    private java.util.List<ThirdPartyBackupRestore.Request> restoreRequests(ThirdPartyBackupRestore.Plan plan) {
        java.util.List<ThirdPartyBackupRestore.Request> requests = new java.util.ArrayList<>();
        if (plan == null || plan.manifest == null || plan.manifest.getMetadata() == null || plan.volumeUuids == null) {
            throw new CloudRuntimeException("Restore plan has no exact catalog selections");
        }
        requests.add(restoreRequest(plan, 0, -1, -1, true, plan.manifest.getMetadata()));
        for (int index = 0; index < plan.volumeUuids.size(); index++) {
            String uuid = plan.volumeUuids.get(index);
            ThirdPartyBackupManifest.Volume volume = plan.manifest.getVolumes().stream()
                    .filter(value -> uuid.equals(value.uuid)).findFirst().orElseThrow();
            for (int chain = 0; chain < volume.chain.size(); chain++) {
                requests.add(restoreRequest(plan, requests.size(), index, chain, false, volume.chain.get(chain)));
            }
        }
        return requests;
    }

    private ThirdPartyBackupRestore.Request restoreRequest(ThirdPartyBackupRestore.Plan plan, int sequence, int volume,
            int chain, boolean metadata, ThirdPartyBackupManifest.Artifact artifact) {
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        request.jobId = plan.jobId;
        request.sequence = sequence;
        request.volumeIndex = volume;
        request.chainIndex = chain;
        request.metadata = metadata;
        request.artifact = copyArtifact(artifact);
        request.destination = java.nio.file.Path.of(plan.destination).resolve(metadata ? "metadata" : "payload")
                .resolve(java.nio.file.Path.of(artifact.path).getFileName()).toString();
        return request;
    }

    private ThirdPartyBackupRestore.Operation readRestoreOperation(Backup backup, ThirdPartyBackupRestore.Plan plan) {
        BackupDetailVO detail = backupDetailsDao.findDetail(backup.getId(), ThirdPartyBackupRestore.operationKey(plan.jobId));
        if (detail == null) { return null; }
        ThirdPartyBackupRestore.Operation operation = new Gson().fromJson(detail.getValue(), ThirdPartyBackupRestore.Operation.class);
        if (operation == null || operation.version != ThirdPartyBackupRestore.HISTORY_VERSION || operation.plan == null || operation.plan.manifest == null
                || !new Gson().toJson(plan).equals(new Gson().toJson(operation.plan))
                || !backup.getUuid().equals(operation.plan.manifest.getBackupUuid())
                || operation.cancelRequestedAt < 0 || operation.cancelConfirmedAt < 0
                || (operation.cancelConfirmedAt > 0 && operation.cancelRequestedAt == 0)) {
            throw new CloudRuntimeException("Persisted restore history belongs to a different plan");
        }
        return operation;
    }

    private void writeRestoreOperation(long backupId, ThirdPartyBackupRestore.Operation operation) {
        operation.updatedAt = System.currentTimeMillis();
        backupDetailsDao.addDetail(backupId, ThirdPartyBackupRestore.operationKey(operation.plan.jobId), new Gson().toJson(operation), false);
    }

    /** Existing operations retain only their known last transfer; earlier outcomes are never invented. */
    private ThirdPartyBackupRestore.Operation ensureRestoreOperation(BackupVO backup, ThirdPartyBackupRestore.Plan plan) {
        ThirdPartyBackupRestore.Operation existing = readRestoreOperation(backup, plan);
        if (existing != null) { return existing; }
        ThirdPartyBackupRestore.Operation operation = new ThirdPartyBackupRestore.Operation();
        operation.plan = new Gson().fromJson(new Gson().toJson(plan), ThirdPartyBackupRestore.Plan.class);
        operation.legacy = true;
        operation.hostState = backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL);
        operation.hostStep = backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL);
        operation.cleanupState = backup.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY);
        operation.cleanupReason = backup.getDetail(ThirdPartyBackupRestore.CLEANUP_DETAILS_KEY);
        ThirdPartyBackupRestore.Result previous = new Gson().fromJson(backup.getDetail(ThirdPartyBackupRestore.TRANSFER_KEY), ThirdPartyBackupRestore.Result.class);
        ThirdPartyBackupRestore.Record record = null;
        if (previous != null) {
            java.util.List<ThirdPartyBackupRestore.Request> requests = restoreRequests(plan);
            if (previous.sequence < 0 || previous.sequence >= requests.size()) {
                throw new CloudRuntimeException("Legacy restore result is outside its persisted plan");
            }
            record = new ThirdPartyBackupRestore.Record();
            record.request = requests.get(previous.sequence);
            record.result = previous;
            record.legacy = true;
            record.updatedAt = System.currentTimeMillis();
            operation.latestSequence = previous.sequence;
            operation.legacyThroughSequence = previous.sequence;
        }
        final ThirdPartyBackupRestore.Record legacyRecord = record;
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            writeRestoreOperation(backup.getId(), operation);
            if (legacyRecord != null) {
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupRestore.recordKey(plan.jobId, legacyRecord.request.sequence),
                        new Gson().toJson(legacyRecord), false);
            }
            return true;
        });
        return operation;
    }

    private ThirdPartyBackupRestore.Record readRestoreRecord(Backup backup, ThirdPartyBackupRestore.Plan plan, int sequence) {
        BackupDetailVO detail = backupDetailsDao.findDetail(backup.getId(), ThirdPartyBackupRestore.recordKey(plan.jobId, sequence));
        if (detail == null) { return null; }
        return parseRestoreRecord(detail, plan, sequence);
    }

    private ThirdPartyBackupRestore.Record parseRestoreRecord(BackupDetailVO detail, ThirdPartyBackupRestore.Plan plan, int sequence) {
        ThirdPartyBackupRestore.Record record = new Gson().fromJson(detail.getValue(), ThirdPartyBackupRestore.Record.class);
        if (record == null || record.version != ThirdPartyBackupRestore.HISTORY_VERSION || record.request == null || record.result == null
                || record.request.sequence != sequence || record.result.sequence != sequence) {
            throw new CloudRuntimeException("Invalid persisted restore request/result history");
        }
        validateRestoreRequest(plan, record.request);
        return record;
    }

    private java.util.List<ThirdPartyBackupRestore.Record> restoreRecords(Backup backup, ThirdPartyBackupRestore.Plan plan) {
        java.util.List<ThirdPartyBackupRestore.Record> records = new java.util.ArrayList<>();
        String prefix = ThirdPartyBackupRestore.historyPrefix(plan.jobId);
        String allocationKey = BackupVolumeAllocation.restoreKey(plan.jobId);
        String sharedRawKey = AblestackSharedRawBackup.restoreKey(plan.jobId);
        java.util.Set<String> controlKeys = java.util.Set.of(ThirdPartyBackupRestore.operationKey(plan.jobId),
                allocationKey, allocationKey + ".completed", sharedRawKey, sharedRawKey + ".prepareFailed", sharedRawKey + ".released");
        for (BackupDetailVO detail : backupDetailsDao.listDetails(backup.getId())) {
            // Lifecycle metadata shares this attempt's namespace, but is not a transfer sequence.
            if (controlKeys.contains(detail.getName())) { continue; }
            if (!detail.getName().startsWith(prefix)) { continue; }
            String sequence = detail.getName().substring(prefix.length());
            if (!sequence.matches("[0-9]+")) { throw new CloudRuntimeException("Invalid restore history sequence key"); }
            records.add(parseRestoreRecord(detail, plan, Integer.parseInt(sequence)));
        }
        records.sort(java.util.Comparator.comparingInt(record -> record.request.sequence));
        return records;
    }

    private boolean externalRestoreStarted(ThirdPartyBackupRestore.Result result) {
        return result != null && (result.submissionPending || StringUtils.isNotBlank(result.jobId) || result.submittedAt > 0);
    }

    private boolean unresolvedRestore(ThirdPartyBackupRestore.Record record) {
        return externalRestoreStarted(record.result) && !record.result.completed && !record.result.externalTerminal;
    }

    private void persistRestoreRecord(BackupVO backup, ThirdPartyBackupRestore.Plan plan, ThirdPartyBackupRestore.Record record) {
        validateRestoreRequest(plan, record.request);
        ThirdPartyBackupRestore.Operation operation = readRestoreOperation(backup, plan);
        if (operation == null) { throw new CloudRuntimeException("Restore operation must be recorded before its transfer"); }
        record.updatedAt = System.currentTimeMillis();
        boolean current = record.request.sequence >= operation.latestSequence;
        operation.latestSequence = Math.max(operation.latestSequence, record.request.sequence);
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupRestore.recordKey(plan.jobId, record.request.sequence), new Gson().toJson(record), false);
            writeRestoreOperation(backup.getId(), operation);
            // Kept as a compatibility mirror; per-sequence records are authoritative.
            if (current && record.result != null) {
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupRestore.TRANSFER_KEY, new Gson().toJson(record.result), false);
            }
            return true;
        });
    }

    private ThirdPartyBackupRestore.Record observeRestoreRequest(BackupVO backup, ThirdPartyBackupRestore.Plan plan,
            ThirdPartyBackupRestore.Request request) {
        validateRestoreRequest(plan, request);
        confirmRestoreStarted(backup, plan);
        ThirdPartyBackupRestore.Operation operation = ensureRestoreOperation(backup, plan);
        ThirdPartyBackupRestore.Record record = readRestoreRecord(backup, plan, request.sequence);
        if (record != null) {
            if (request.sequence < operation.latestSequence) { throw new CloudRuntimeException("Host restore request regressed to an earlier sequence"); }
            return record;
        }
        if (request.sequence != operation.latestSequence + 1) {
            throw new CloudRuntimeException("Host restore request skipped or repeated an unrecorded sequence");
        }
        for (ThirdPartyBackupRestore.Record previous : restoreRecords(backup, plan)) {
            if (previous.request.sequence < request.sequence && (previous.result == null || !previous.result.completed)) {
                throw new CloudRuntimeException("Host advanced the restore request before the previous artifact completed");
            }
            if (previous.request.sequence < request.sequence && previous.acknowledgedAt == 0) {
                // Advancing the exact worker's request also proves an ACK whose RPC response was lost.
                confirmRestoreAcknowledgment(backup, plan, previous);
            }
        }
        record = new ThirdPartyBackupRestore.Record();
        record.request = new Gson().fromJson(new Gson().toJson(request), ThirdPartyBackupRestore.Request.class);
        record.result = new ThirdPartyBackupRestore.Result();
        record.result.sequence = request.sequence;
        record.recordedAt = System.currentTimeMillis();
        // This immutable request is committed before a submission intent or an external call.
        persistRestoreRecord(backup, plan, record);
        return record;
    }

    private ThirdPartyBackupRestore.Result copyRestoreResult(ThirdPartyBackupRestore.Result result) {
        return new Gson().fromJson(new Gson().toJson(result), ThirdPartyBackupRestore.Result.class);
    }

    private void saveRestoreResult(BackupVO backup, ThirdPartyBackupRestore.Plan plan, ThirdPartyBackupRestore.Record record,
            ThirdPartyBackupRestore.Result result) {
        if (result == null || (StringUtils.isBlank(result.jobId) && !(result.notSubmitted && result.externalTerminal && !result.completed))) {
            throw new CloudRuntimeException("External restore reference is unconfirmed");
        }
        ThirdPartyBackupRestore.Result saved = record.result;
        if (saved != null && StringUtils.isNotBlank(saved.jobId) && !saved.jobId.equals(result.jobId)) {
            throw new CloudRuntimeException("Recovered external restore Job ID conflicts with its persisted request");
        }
        if (saved != null && ((saved.completed && !result.completed) || (saved.externalTerminal && !result.externalTerminal && !result.completed))) {
            throw new CloudRuntimeException("External restore reconciliation would regress a confirmed terminal result");
        }
        if (result.submissionProtocol != null && saved != null && !java.util.Objects.equals(saved.submissionProtocol, result.submissionProtocol)) {
            throw new CloudRuntimeException("External restore reconciliation would change its recorded submission protocol");
        }
        result.submissionProtocol = saved == null ? null : saved.submissionProtocol;
        result.sequence = record.request.sequence;
        result.submittedAt = saved == null ? 0 : saved.submittedAt;
        result.submissionPending = false;
        result.recoveryOnly = false;
        result.externalTerminal = result.externalTerminal || result.completed;
        record.result = copyRestoreResult(result);
        record.checkedAt = System.currentTimeMillis();
        record.queryError = null;
        if (result.completed && record.completedAt == 0) { record.completedAt = record.checkedAt; }
        if (result.externalTerminal && record.terminalAt == 0) { record.terminalAt = record.checkedAt; }
        persistRestoreRecord(backup, plan, record);
    }

    /** Recover every issued transfer from its DB request, including when the Host request file is gone. */
    private void recoverRestoreRecords(BackupVO backup, ThirdPartyBackupRestore.Plan plan, RestoreTransfer transfer) {
        for (ThirdPartyBackupRestore.Record record : restoreRecords(backup, plan)) {
            if (!unresolvedRestore(record)) { continue; }
            try {
                ThirdPartyBackupRestore.Result result = transfer.recover(record.request, copyRestoreResult(record.result));
                saveRestoreResult(backup, plan, record, result);
            } catch (RuntimeException e) {
                if (e instanceof ThirdPartyBackupSubmissionException && !(e instanceof ThirdPartyBackupTransferBusyException)
                        && StringUtils.isBlank(record.result.jobId)) {
                    saveRestoreResult(backup, plan, record, ThirdPartyBackupRestore.Result.notSubmitted(e.getMessage()));
                    continue;
                }
                record.checkedAt = System.currentTimeMillis();
                record.queryError = StringUtils.defaultString(e.getMessage(), "External restore query was not confirmed");
                persistRestoreRecord(backup, plan, record);
            }
        }
    }

    private void requireRestoreWritersTerminated(Backup backup, ThirdPartyBackupRestore.Plan plan) {
        for (ThirdPartyBackupRestore.Record record : restoreRecords(backup, plan)) {
            if (unresolvedRestore(record)) {
                throw new CloudRuntimeException("External restore writer termination is unconfirmed at sequence "
                        + record.request.sequence + ": " + StringUtils.defaultString(record.result.jobId, "UNCONFIRMED"));
            }
        }
    }

    private void confirmRestoreAcknowledgment(BackupVO backup, ThirdPartyBackupRestore.Plan plan, ThirdPartyBackupRestore.Record record) {
        String previousError = record.acknowledgmentError;
        if (record.acknowledgedAt == 0) { record.acknowledgedAt = System.currentTimeMillis(); }
        record.acknowledgmentError = null;
        record.acknowledgmentRetryAt = 0;
        record.acknowledgmentRejections = 0;
        record.acknowledgmentFirstFailureAt = 0;
        record.acknowledgmentAbortRequestedAt = 0;
        record.acknowledgmentAbortConfirmedAt = 0;
        persistRestoreRecord(backup, plan, record);
        BackupDetailVO cleanup = backupDetailsDao.findDetail(backup.getId(), ThirdPartyBackupRestore.CLEANUP_STATE_KEY);
        BackupDetailVO reason = backupDetailsDao.findDetail(backup.getId(), ThirdPartyBackupRestore.CLEANUP_DETAILS_KEY);
        if (StringUtils.isNotBlank(previousError) && cleanup != null && "WAITING".equals(cleanup.getValue())
                && reason != null && StringUtils.contains(reason.getValue(), previousError)) {
            saveRestoreCleanup(backup.getId(), plan.jobId, "WAITING", null);
        }
    }

    private void acknowledgeRestore(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan, ThirdPartyBackupRestore.Record record) {
        long now = System.currentTimeMillis();
        if (now < record.acknowledgmentRetryAt) { return; }
        if (record.acknowledgmentAbortRequestedAt > 0) {
            abortRestoreAcknowledgment(backup, host, plan, record);
            return;
        }
        Answer acknowledgment = null;
        String error;
        try {
            acknowledgment = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_ACK",
                    record.request.sequence, new Gson().toJson(record.request)));
            if (acknowledgment != null && acknowledgment.getResult()) {
                confirmRestoreAcknowledgment(backup, plan, record);
                return;
            }
            error = acknowledgment == null ? "Host response is unconfirmed"
                    : StringUtils.defaultIfBlank(acknowledgment.getDetails(), "Host rejected receipt confirmation");
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
            error = "Host response is unconfirmed: " + StringUtils.defaultString(e.getMessage());
        }
        record.acknowledgmentFailures++;
        long failedAt = System.currentTimeMillis();
        boolean rejected = acknowledgment != null && !StringUtils.startsWith(error, "RESTORE_ACK_STALE:");
        record.acknowledgmentRejections = rejected ? record.acknowledgmentRejections + 1 : 0;
        if (record.acknowledgmentFirstFailureAt == 0) { record.acknowledgmentFirstFailureAt = now; }
        record.acknowledgmentRetryAt = failedAt + RESTORE_ACK_RETRY_MS;
        record.acknowledgmentError = (rejected ? "RESTORE_ACK_REJECTED: " : "RESTORE_ACK_UNCONFIRMED: ")
                + host.getName() + "; sequence " + record.request.sequence + "; " + error;
        if (record.acknowledgmentRejections >= RESTORE_ACK_REJECTION_LIMIT
                || failedAt - record.acknowledgmentFirstFailureAt >= RESTORE_ACK_RESPONSE_TIMEOUT_MS) {
            // Commit the stop decision before its RPC; restart/reconnect must never resume ACKs behind it.
            record.acknowledgmentAbortRequestedAt = failedAt;
        }
        persistRestoreRecord(backup, plan, record);
        saveRestoreCleanup(backup.getId(), plan.jobId, "WAITING", record.acknowledgmentError);
        if (record.acknowledgmentAbortRequestedAt > 0) { abortRestoreAcknowledgment(backup, host, plan, record); }
    }

    private void abortRestoreAcknowledgment(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan, ThirdPartyBackupRestore.Record record) {
        if (record.acknowledgmentAbortConfirmedAt > 0) { return; }
        // A completed external file request is retained as successful. Only the still-pending Host
        // confirmation may be stopped, after every issued external writer is confirmed terminal.
        requireRestoreWritersTerminated(backup, plan);
        record.acknowledgmentRetryAt = System.currentTimeMillis() + RESTORE_ACK_RETRY_MS;
        persistRestoreRecord(backup, plan, record);
        String reason = StringUtils.defaultIfBlank(record.acknowledgmentError, "Restore receipt confirmation failed")
                + "; receipt confirmation could not complete; check Management/Host versions and request identity";
        try {
            Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId,
                    ThirdPartyBackupRestore.ACK_ABORT_ACTION, record.request.sequence,
                    new Gson().toJson(java.util.Map.of("request", record.request, "message", reason))));
            if (answer != null && answer.getResult()) {
                var result = com.google.gson.JsonParser.parseString(answer.getDetails()).getAsJsonObject();
                if (result.has("state") && "ACKNOWLEDGED".equals(result.get("state").getAsString())) {
                    confirmRestoreAcknowledgment(backup, plan, record);
                    return;
                }
                if (result.has("state") && "STOPPING".equals(result.get("state").getAsString())) {
                    record.acknowledgmentAbortConfirmedAt = System.currentTimeMillis();
                }
            }
            // Missing/old Host support is not permission to send an unfenced failure or release capacity.
            String details = answer == null ? "Host termination response is unconfirmed" : StringUtils.defaultString(answer.getDetails());
            saveRestoreCleanup(backup.getId(), plan.jobId, "WAITING", reason + "; confirming Host termination and cleanup; " + details);
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException | RuntimeException e) {
            saveRestoreCleanup(backup.getId(), plan.jobId, "WAITING", reason + "; Host termination is unconfirmed: " + e.getMessage());
        }
        record.acknowledgmentRetryAt = System.currentTimeMillis() + RESTORE_ACK_RETRY_MS;
        persistRestoreRecord(backup, plan, record);
    }

    private void recordRestoreHost(BackupVO backup, ThirdPartyBackupRestore.Plan plan, BackupAnswer status, String error) {
        ThirdPartyBackupRestore.Operation operation = ensureRestoreOperation(backup, plan);
        if (status != null) {
            operation.hostState = status.getState();
            operation.hostStep = status.getStep();
            operation.hostCheckedAt = System.currentTimeMillis();
        }
        operation.hostError = error;
        if (status != null && StringUtils.isNotBlank(status.getVmRestoreResult())) {
            try {
                mergeVmRestoreResult(operation, new Gson().fromJson(status.getVmRestoreResult(), ThirdPartyBackupRestore.VmResult.class));
                operation.vmResultError = status.getVmRestoreResultError();
            } catch (RuntimeException e) { operation.vmResultError = e.getMessage(); }
            operation.vmResultCheckedAt = System.currentTimeMillis();
        } else if (error != null || (status != null && StringUtils.isNotBlank(status.getVmRestoreResultError()))
                || (plan.vmResultVersion == 1 && "STARTED".equals(operation.startState))) {
            operation.vmResultError = error != null ? error : status == null ? "VM restore result is unconfirmed"
                    : StringUtils.defaultIfBlank(status.getVmRestoreResultError(), "Host did not return a VM volume transaction result");
            operation.vmResultCheckedAt = System.currentTimeMillis();
        }
        writeRestoreOperation(backup.getId(), operation);
        if (status != null && "COMPLETED".equals(status.getState()) && (plan.vmResultVersion != 1
                || (operation.vmResult != null && "COMMITTED".equals(operation.vmResult.outcome)
                        && StringUtils.isBlank(operation.vmResultError)))) {
            // Completing the exact worker proves its final ACK as well; there is no later
            // request from which to recover a lost response after the last artifact.
            for (ThirdPartyBackupRestore.Record record : restoreRecords(backup, plan)) {
                if (record.result != null && record.result.completed && (record.acknowledgedAt == 0
                        || StringUtils.isNotBlank(record.acknowledgmentError) || record.acknowledgmentAbortRequestedAt > 0)) {
                    confirmRestoreAcknowledgment(backup, plan, record);
                }
            }
        }
    }

    private void mergeVmRestoreResult(ThirdPartyBackupRestore.Operation operation, ThirdPartyBackupRestore.VmResult result) {
        ThirdPartyBackupRestore.Plan plan = operation.plan;
        if (result == null) { throw new CloudRuntimeException("VM volume result is unavailable"); }
        result.validate(plan);
        ThirdPartyBackupRestore.VmResult previous = operation.vmResult;
        if (previous != null) {
            if (previous.transactionId != null && !previous.transactionId.equals(result.transactionId)) {
                throw new CloudRuntimeException("VM volume transaction ID changed within the same restore attempt");
            }
            if (previous.revision > result.revision) { return; }
            if (previous.revision == result.revision && !new Gson().toJson(previous).equals(new Gson().toJson(result))) {
                throw new CloudRuntimeException("VM volume result changed without advancing its receipt revision");
            }
            if (java.util.Set.of("COMMITTED", "ROLLED_BACK").contains(previous.outcome) && !previous.outcome.equals(result.outcome)) {
                throw new CloudRuntimeException("A confirmed VM transaction outcome cannot be replaced by another outcome");
            }
        }
        operation.vmResult = result;
    }

    /** A saved queued cancellation never submits or acknowledges another external restore request. */
    private boolean reconcilePendingRestoreCancellation(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan, RestoreTransfer transfer)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        ThirdPartyBackupRestore.Operation operation = ensureRestoreOperation(backup, plan);
        if (operation.cancelRequestedAt <= 0) { return false; }
        requireRestoreWorker(backup, host, plan);
        if ("COMPLETED".equals(operation.cleanupState)) { return true; }
        if (!restoreRecords(backup, plan).isEmpty()) {
            throw new CloudRuntimeException("Queued restore cancellation conflicts with external transfer records; reservations are retained");
        }
        if (finishUnstartedRestore(backup, host, plan, true)) { return true; }
        Answer answer = agentManager.send(host.getId(), new AblestackRestoreJobStatusCommand(plan.jobId, null, 0));
        if (!(answer instanceof BackupAnswer) || !answer.getResult()) {
            recordRestoreHost(backup, plan, null, "Queued restore cancellation is waiting for Host termination confirmation");
            return true;
        }
        BackupAnswer status = (BackupAnswer) answer;
        recordRestoreHost(backup, plan, status, null);
        operation = ensureRestoreOperation(backup, plan);
        if ("COMPLETED".equals(status.getState())
                || StringUtils.contains(status.getDetails(), AblestackBackupFrameworkUtils.RESTORE_ROLLBACK_REQUIRED)
                || (operation.vmResult != null && "RECOVERY_REQUIRED".equals(operation.vmResult.outcome))) {
            throw new CloudRuntimeException("Host VM restore outcome conflicts with queued cancellation; termination and primary cleanup must be reconciled");
        }
        if (java.util.Set.of("FAILED", "INTERRUPTED", "CANCELED").contains(StringUtils.defaultString(status.getState()))) {
            if (operation.cancelConfirmedAt == 0) { operation.cancelConfirmedAt = System.currentTimeMillis(); }
            operation.hostState = "CANCELED";
            operation.cancelReason = "Restore engine termination confirmed; staging cleanup and capacity release are pending";
            final ThirdPartyBackupRestore.Operation canceled = operation;
            com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) transaction -> {
                writeRestoreOperation(backup.getId(), canceled);
                backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "CANCELED", false);
                backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL, "CANCELED", false);
                backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_PROGRESS_DETAIL, "0", false);
                backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_FAILURE_REASON_DETAIL, canceled.cancelReason, false);
                return true;
            });
            cleanupRestore(backup, host, plan, transfer);
            return true;
        }
        Answer cancel = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_CANCEL", -1, new Gson().toJson(plan)));
        if (cancel != null && cancel.getResult() && operation.cancelConfirmedAt == 0) {
            operation.cancelConfirmedAt = System.currentTimeMillis();
            writeRestoreOperation(backup.getId(), operation);
        }
        // A missing response is not completion. Replay this owned marker after reconnect/restart.
        return true;
    }

    private boolean isRestoreTargetDeleted(Backup backup) {
        long vmId = NumberUtils.toLong(backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_TARGET_VM_ID_DETAIL), backup.getVmId());
        VMInstanceVO vm = vmDao.findByIdIncludingRemoved(vmId);
        return vm == null || vm.getRemoved() != null || vm.getState() == VirtualMachine.State.Destroyed
                || vm.getState() == VirtualMachine.State.Expunging;
    }

    private void reconcileDeletedRestoreTarget(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan, RestoreTransfer transfer)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        String reason = "Restore target instance was deleted";
        backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "FAILED", false);
        backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL, "TARGET_REMOVED", false);
        backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.RESTORE_JOB_FAILURE_REASON_DETAIL, reason, false);
        saveRestoreCleanup(backup.getId(), plan.jobId, "WAITING", reason + "; confirming writer termination and cleanup");
        // Recover only issued requests. Never submit another transfer or acknowledge a new artifact.
        recoverRestoreRecords(backup, plan, transfer);
        if (finishUnstartedRestore(backup, host, plan, true)) { return; }
        Answer answer = agentManager.send(host.getId(), new AblestackRestoreJobStatusCommand(plan.jobId, null, 0));
        if (!(answer instanceof BackupAnswer) || !answer.getResult()) {
            recordRestoreHost(backup, plan, null, "Deleted restore target is waiting for Host termination confirmation");
            return;
        }
        BackupAnswer status = (BackupAnswer) answer;
        recordRestoreHost(backup, plan, status, null);
        if (java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED").contains(StringUtils.defaultString(status.getState()))) {
            cleanupRestore(backup, host, plan, transfer);
            return;
        }
        agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_CANCEL", -1, new Gson().toJson(plan)));
    }

    private void reconcileRestore(long backupId, Host host, ThirdPartyBackupRestore.Plan plan, RestoreTransfer transfer) {
        GlobalLock lock = GlobalLock.getInternLock(ThirdPartyBackupRestore.lockName(plan.jobId));
        boolean acquired = false;
        try {
            acquired = lock.lock(1);
            if (!acquired) { return; }
            BackupVO tracked = backupDao.findById(backupId);
            if (tracked == null) { finishRestoreTracking(plan.jobId); return; }
            backupDao.loadDetails(tracked);
            ThirdPartyBackupRestore.Plan savedPlan = new Gson().fromJson(tracked.getDetail(ThirdPartyBackupRestore.PLAN_KEY), ThirdPartyBackupRestore.Plan.class);
            if (savedPlan == null || !plan.jobId.equals(savedPlan.jobId) || !matchesRestoreTracking(tracked, plan.jobId)
                    || "COMPLETED".equals(tracked.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY))) {
                finishRestoreTracking(plan.jobId); return;
            }
            requireRestoreWorker(tracked, host, savedPlan);
            ensureRestoreOperation(tracked, savedPlan);
            if (isRestoreTargetDeleted(tracked)) {
                reconcileDeletedRestoreTarget(tracked, host, savedPlan, transfer);
                return;
            }
            if (reconcilePendingRestoreCancellation(tracked, host, savedPlan, transfer)) { return; }
            Answer statusAnswer = agentManager.send(host.getId(), new AblestackRestoreJobStatusCommand(plan.jobId, null, 0));
            if (!(statusAnswer instanceof BackupAnswer) || !statusAnswer.getResult()) {
                recordRestoreHost(tracked, savedPlan, null, "Restore Worker Host did not confirm its engine state");
                recoverRestoreRecords(tracked, savedPlan, transfer);
                return;
            }
            BackupAnswer hostStatus = (BackupAnswer) statusAnswer;
            recordRestoreHost(tracked, savedPlan, hostStatus, null);
            boolean terminal = java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED")
                    .contains(StringUtils.defaultString(hostStatus.getState()));
            if ("UNKNOWN".equals(hostStatus.getState()) && finishUnstartedRestore(tracked, host, savedPlan, false)) { return; }
            Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_STATUS", -1, null));
            if (answer == null || !answer.getResult()) {
                // The immutable DB request still permits discovery/polling, never a fresh submission.
                recoverRestoreRecords(tracked, savedPlan, transfer);
                if (terminal) { cleanupRestore(tracked, host, savedPlan, transfer); }
                else { saveRestoreCleanup(backupId, plan.jobId, "WAITING", "Host request is unavailable; recorded external transfers are being reconciled"); }
                return;
            }
            if (StringUtils.isBlank(answer.getDetails())) {
                recoverRestoreRecords(tracked, savedPlan, transfer);
                if (terminal) { cleanupRestore(tracked, host, savedPlan, transfer); }
                return;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> control = new Gson().fromJson(answer.getDetails(), Map.class);
            if (Boolean.TRUE.equals(control.get("admission"))) {
                requireRestoreWritersTerminated(tracked, savedPlan);
                if (terminal) { cleanupRestore(tracked, host, savedPlan, transfer); }
                else { reconcileAdmission(tracked, host, plan.jobId, "RESTORE", control); }
                return;
            }
            ThirdPartyBackupRestore.Request request = new Gson().fromJson(answer.getDetails(), ThirdPartyBackupRestore.Request.class);
            ThirdPartyBackupRestore.Record record = observeRestoreRequest(tracked, savedPlan, request);
            observeAdmitted(backupId, host, plan.jobId, "RESTORE");
            ThirdPartyBackupRestore.Result saved = record.result;
            if (!saved.completed && !saved.externalTerminal) {
                boolean recover = externalRestoreStarted(saved) || terminal;
                if (!externalRestoreStarted(saved)) {
                    if (terminal) { cleanupRestore(tracked, host, savedPlan, transfer); return; }
                    if (!"RUNNING".equals(hostStatus.getState())) { return; }
                    if (isRestoreTargetDeleted(tracked)) {
                        reconcileDeletedRestoreTarget(tracked, host, savedPlan, transfer);
                        return;
                    }
                    saved.submissionPending = true;
                    saved.submittedAt = System.currentTimeMillis();
                    saved.submissionProtocol = transfer.submissionProtocol();
                    persistRestoreRecord(tracked, savedPlan, record);
                }
                try {
                    ThirdPartyBackupRestore.Result result = recover
                            ? transfer.recover(record.request, copyRestoreResult(saved))
                            : transfer.restore(record.request, copyRestoreResult(saved));
                    saveRestoreResult(tracked, savedPlan, record, result);
                } catch (RuntimeException e) {
                    if (e instanceof ThirdPartyBackupTransferBusyException) {
                        // Only a fresh call can prove that its submission intent was never posted.
                        // Keep uncertain or accepted external requests fenced for recovery instead.
                        if (!recover && StringUtils.isBlank(saved.jobId)
                                && (saved.callbackJobIds == null || saved.callbackJobIds.isEmpty())) {
                            saved.submissionPending = false;
                            saved.submittedAt = 0;
                        }
                        record.checkedAt = System.currentTimeMillis();
                        record.queryError = e.getMessage();
                        persistRestoreRecord(tracked, savedPlan, record);
                        saveRestoreCleanup(backupId, plan.jobId, "WAITING", "Sequence " + request.sequence + ": " + record.queryError);
                        return;
                    }
                    if (e instanceof ThirdPartyBackupSubmissionException && StringUtils.isBlank(saved.jobId)) {
                        saveRestoreResult(tracked, savedPlan, record, ThirdPartyBackupRestore.Result.notSubmitted(e.getMessage()));
                    } else {
                        record.checkedAt = System.currentTimeMillis();
                        record.queryError = StringUtils.defaultString(e.getMessage(), "External restore submission or query is unconfirmed");
                        persistRestoreRecord(tracked, savedPlan, record);
                        saveRestoreCleanup(backupId, plan.jobId, "WAITING", "Sequence " + request.sequence + ": " + record.queryError);
                        return;
                    }
                }
                saved = record.result;
            }
            if (terminal) {
                recoverRestoreRecords(tracked, savedPlan, transfer);
                cleanupRestore(tracked, host, savedPlan, transfer);
                return;
            }
            if (saved.externalTerminal && !saved.completed) {
                agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_FAIL", -1,
                        new Gson().toJson(java.util.Map.of("message", StringUtils.defaultIfBlank(saved.failure, "External artifact restore failed"), "terminal", true))));
                return;
            }
            if (saved.completed) {
                acknowledgeRestore(tracked, host, savedPlan, record);
            }
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
            BackupVO tracked = backupDao.findById(backupId);
            if (tracked != null) {
                backupDao.loadDetails(tracked);
                if (plan.jobId.equals(stagingAttempt(tracked, "RESTORE"))) {
                    try {
                        recordRestoreHost(tracked, plan, null, "Restore Worker Host is unavailable");
                        recoverRestoreRecords(tracked, plan, transfer);
                    } catch (RuntimeException recoveryError) {
                        logger.debug("Restore history reconciliation is pending [{}]: {}", plan.jobId, recoveryError.getMessage());
                    }
                }
            }
            saveRestoreCleanup(backupId, plan.jobId, "WAITING", "Restore Worker Host is unavailable; its termination and cleanup remain unconfirmed");
        } catch (RuntimeException e) {
            saveRestoreCleanup(backupId, plan.jobId, "WAITING", StringUtils.defaultString(e.getMessage()));
            logger.debug("Volume restore reconciliation is pending for job [{}]: {}", plan.jobId, e.getMessage());
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private void cleanupRestore(BackupVO backup, Host host, ThirdPartyBackupRestore.Plan plan, RestoreTransfer transfer)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        requireRestoreWorker(backup, host, plan);
        ensureRestoreOperation(backup, plan);
        requireRestoreWritersTerminated(backup, plan);
        if (finishUnstartedRestore(backup, host, plan, true)) { return; }
        String providerRoot = java.nio.file.Path.of(plan.stageRoot, plan.manifest.getProvider()).toString();
        // Mount validation creates its requested directory. Do not recreate an unowned
        // restore destination when the worker failed before admission or already removed it.
        if (plan.stagingConfiguration == null) {
            if (!providerRoot.equals(stagingService.getStageRootPath(plan.manifest.getProvider()))) {
                throw new CloudRuntimeException("Legacy restore has no recorded staging configuration; restore the original mount before cleanup");
            }
            stagingService.prepareCleanup(host, providerRoot);
        } else {
            if (!plan.stageRoot.equals(plan.stagingConfiguration.rootPath)) {
                throw new CloudRuntimeException("Restore cleanup differs from the recorded staging root");
            }
            stagingService.prepareCleanup(host, providerRoot, plan.stagingConfiguration);
        }
        saveRestoreCleanup(backup.getId(), plan.jobId, "RUNNING", null);
        Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(plan.jobId, "RESTORE_CLEANUP", -1,
                new Gson().toJson(plan)));
        boolean done = answer != null && answer.getResult();
        if (done) {
            if (plan.vmResultVersion == 1) {
                ThirdPartyBackupRestore.Operation operation = ensureRestoreOperation(backup, plan);
                mergeVmRestoreResult(operation, new Gson().fromJson(answer.getDetails(), ThirdPartyBackupRestore.VmResult.class));
                operation.vmResultCheckedAt = System.currentTimeMillis();
                operation.vmResultError = null;
                writeRestoreOperation(backup.getId(), operation);
                ThirdPartyBackupRestore.VmResult result = operation.vmResult;
                if ((result.transactionId != null && (!java.util.Set.of("COMMITTED", "ROLLED_BACK").contains(result.outcome)
                        || !"COMPLETED".equals(result.primaryCleanupState)))
                        || (result.transactionId == null && !"FAILED".equals(result.outcome))) {
                    throw new CloudRuntimeException("Host did not confirm a terminal VM outcome and primary cleanup; reservations are retained");
                }
            }
            // Every external request is recorded before its call. A canceled queue with no
            // requests never created provider receipts and needs no external-service cleanup.
            if (ensureRestoreOperation(backup, plan).cancelRequestedAt == 0 || !restoreRecords(backup, plan).isEmpty()) {
                transfer.cleanup(plan);
            }
            if (backupDetailsDao.findDetail(backup.getId(), AblestackSharedRawBackup.restoreKey(plan.jobId)) != null)
                sharedRaw.release(backup, plan.jobId, "RESTORE");
            releaseAdmission(backup.getId(), "RESTORE", plan.jobId);
        }
        saveRestoreCleanup(backup.getId(), plan.jobId, done ? "COMPLETED" : "WAITING", done ? null
                : answer == null ? "Restore cleanup returned no Host response" : answer.getDetails());
        if (done) { finishRestoreTracking(plan.jobId); }
    }

    private void saveRestoreCleanup(long backupId, String jobId, String state, String details) {
        BackupDetailVO active = backupDetailsDao.findDetail(backupId, ThirdPartyBackupRestore.PLAN_KEY);
        if (active == null) { return; }
        ThirdPartyBackupRestore.Plan plan = new Gson().fromJson(active.getValue(), ThirdPartyBackupRestore.Plan.class);
        if (plan == null || !jobId.equals(plan.jobId)) { return; }
        BackupVO backup = stagingBackup(backupId);
        ThirdPartyBackupRestore.Operation operation = readRestoreOperation(backup, plan);
        if (operation != null) {
            operation.cleanupState = state;
            operation.cleanupReason = details;
            if (operation.cancelRequestedAt > 0 && "COMPLETED".equals(state)) {
                operation.cancelReason = "Restore canceled; staging and capacity reservations cleaned";
            }
        }
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            backupDetailsDao.addDetail(backupId, ThirdPartyBackupRestore.CLEANUP_STATE_KEY, state, false);
            if (StringUtils.isBlank(details)) { backupDetailsDao.removeDetail(backupId, ThirdPartyBackupRestore.CLEANUP_DETAILS_KEY); }
            else { backupDetailsDao.addDetail(backupId, ThirdPartyBackupRestore.CLEANUP_DETAILS_KEY, details, false); }
            if (operation != null) { writeRestoreOperation(backupId, operation); }
            return true;
        });
    }

    private void finishRestoreTracking(String id) {
        java.util.concurrent.ScheduledFuture<?> task = restores.remove(id);
        if (task != null) { task.cancel(false); }
    }

    private void validateRestoreRequest(ThirdPartyBackupRestore.Plan plan, ThirdPartyBackupRestore.Request request) {
        if (plan == null || plan.manifest == null || plan.volumeUuids == null || request == null || request.sequence < 0) {
            throw new CloudRuntimeException("Restore request has no persisted plan or sequence");
        }
        ThirdPartyBackupRestore.Request expected = null;
        if (request.sequence == 0 && plan.manifest.getMetadata() != null) {
            expected = restoreRequest(plan, 0, -1, -1, true, plan.manifest.getMetadata());
        } else if (request.volumeIndex >= 0 && request.volumeIndex < plan.volumeUuids.size() && request.chainIndex >= 0) {
            int sequence = 1;
            for (int index = 0; index <= request.volumeIndex; index++) {
                String uuid = plan.volumeUuids.get(index);
                ThirdPartyBackupManifest.Volume volume = plan.manifest.getVolumes().stream()
                        .filter(value -> uuid.equals(value.uuid)).findFirst().orElseThrow();
                if (index == request.volumeIndex && request.chainIndex < volume.chain.size()) {
                    expected = restoreRequest(plan, sequence + request.chainIndex, index, request.chainIndex, false, volume.chain.get(request.chainIndex));
                }
                sequence += volume.chain.size();
            }
        }
        if (expected == null || !new Gson().toJson(expected).equals(new Gson().toJson(request))) {
            throw new CloudRuntimeException("Restore request differs from the persisted VM, volume, chain, sequence or destination plan");
        }
    }

    /** Never replay the start command: only the stable Host receipt can settle dispatch uncertainty. */
    private boolean reconcileBackupStart(BackupVO backup, Host host, ThirdPartyBackupManifest manifest)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
        if (start == null) { return false; }
        if (!backup.getUuid().equals(start.plan.jobId) || host.getId() != start.plan.hostId) {
            throw new CloudRuntimeException("Backup start receipt belongs to a different Worker Host or job");
        }
        if ("STARTED".equals(start.state)) { return false; }
        if ("START_FAILED".equals(start.state)
                && "COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))) { return false; }
        long submittedAt = start.submittedAt > 0 ? start.submittedAt : start.createdAt;
        if ("SUBMISSION_PENDING".equals(start.state) && start.dispatchReturnedAt == 0
                && start.cancelRequestedAt == 0 && !isFailedPipeline(backup)
                && System.currentTimeMillis() < submittedAt + TimeUnit.SECONDS.toMillis(BACKUP_START_RESPONSE_WAIT_SECONDS)) {
            // Polling before the initial send returns can take the Host lock before the launch itself.
            // Persisted timestamps protect other Management Servers too; a lost dispatcher expires this wait.
            return true;
        }
        // A lost PREPARE response is safe to recover: it cannot launch an engine.
        String action = java.util.Set.of("PREPARING", "PREPARED").contains(start.state)
                ? "BACKUP_START_PREPARE" : "BACKUP_START_STATUS";
        ThirdPartyBackupStart.Receipt receipt = backupStartControl(host, start.plan, action);
        start.checkedAt = receipt.checkedAt;
        if ("STARTED".equals(receipt.state)) {
            if ("START_FAILED".equals(start.state)) { throw new CloudRuntimeException("Host engine conflicts with the recorded start fence"); }
            start.state = "STARTED";
            start.reason = null;
            saveBackupStart(backup.getId(), start);
            return false;
        }
        if (!"START_FAILED".equals(receipt.state) && start.cancelRequestedAt == 0
                && !isFailedPipeline(backup)
                && System.currentTimeMillis() < submittedAt + TimeUnit.SECONDS.toMillis(60)) {
            // A transient negative response is not a confirmed failure. Keep the existing grace
            // even when its reason is recorded; only a Host start fence permits early failure.
            saveBackupStart(backup.getId(), start);
            return true;
        }
        if (hasOwnedTransferAttempt(manifest)) {
            throw new CloudRuntimeException("External transfers conflict with the unstarted backup receipt");
        }
        // Host lock also covers Python's first action. ABORT seals delayed Agent and Python starts
        // before acknowledging that no staging/source IO occurred and admission is closed.
        receipt = backupStartControl(host, start.plan, "BACKUP_START_ABORT");
        start.checkedAt = receipt.checkedAt;
        if ("STARTED".equals(receipt.state)) {
            start.state = "STARTED";
            start.reason = null;
            saveBackupStart(backup.getId(), start);
            return false;
        }
        if (!"START_FAILED".equals(receipt.state)) { throw new CloudRuntimeException("Host did not confirm the backup start fence"); }
        start.state = "START_FAILED";
        start.reason = StringUtils.defaultIfBlank(start.reason, receipt.reason);
        if (start.cancelRequestedAt > 0) {
            start.cancelConfirmedAt = receipt.checkedAt;
            start.cancelReason = "Host start blocked; capacity release and Host job record cleanup are pending";
        }
        backup.setStatus(start.cancelRequestedAt > 0 || backup.getStatus() == Backup.Status.Canceled ? Backup.Status.Canceled : Backup.Status.Failed);
        backup.getDetails().put("thirdparty.volume.failure", start.cancelRequestedAt > 0
                ? "Backup canceled before Host engine initialization" : start.reason);
        final ThirdPartyBackupStart.Operation failedStart = start;
        if (backupDetailsDao.findDetail(backup.getId(), AblestackSharedRawBackup.BACKUP_KEY) != null)
            volumeAllocationService.releaseBackup(backup);
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) transaction -> {
            if (!backupDao.update(backup.getId(), backup)) { throw new CloudRuntimeException("Unable to persist confirmed backup start failure"); }
            saveBackupStart(backup.getId(), failedStart);
            releaseAdmission(backup.getId(), "BACKUP", backup.getUuid());
            saveCleanupState(backup.getId(), "COMPLETED", null);
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
            return true;
        });
        backupDao.loadDetails(backup);
        cleanupTerminalBackupRecords(backup, host);
        return true;
    }

    private boolean hasOwnedTransferAttempt(ThirdPartyBackupManifest manifest) {
        return manifest.getOwnedArtifacts().stream().anyMatch(artifact -> artifact.submissionPending || artifact.completed
                || artifact.submittedAt > 0 || artifact.size > 0
                || StringUtils.isNotBlank(artifact.jobId) || StringUtils.isNotBlank(artifact.externalId));
    }

    /** A queued cancellation blocks grants and external submissions until the engine confirms termination. */
    private boolean requestPendingBackupCancellation(BackupVO backup, Host host)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
        if (start == null || start.cancelRequestedAt <= 0 || backup.getStatus() != Backup.Status.BackingUp) { return false; }
        if (!"STARTED".equals(start.state) || hasOwnedTransferAttempt(
                ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY)))) {
            throw new CloudRuntimeException("Queued cancellation has conflicting engine or external transfer records");
        }
        Answer answer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "CANCEL", -1, null));
        if (answer != null && answer.getResult() && start.cancelConfirmedAt == 0) {
            start.cancelConfirmedAt = System.currentTimeMillis();
            saveBackupStart(backup.getId(), start);
        }
        // Retry the idempotent marker while the engine is active, including after response loss/restart.
        return true;
    }

    @Override
    public boolean reconcile(Backup backup, Host host, Transfer transfer) {
        BackupVO tracked = backupDao.findById(backup.getId());
        if (tracked == null) {
            return false;
        }
        backupDao.loadDetails(tracked);
        if (!ThirdPartyBackupManifest.VOLUME_MODE.equals(tracked.getDetail(ThirdPartyBackupManifest.MODE_KEY))) {
            return false;
        }
        if (host == null && !localFinalizationCompleted(tracked)) {
            return true;
        }
        // Check ownership before entering the failure handler: a wrong Host must never fail/cancel this pipeline.
        if (host != null) { requireBackupWorker(tracked, host); }
        GlobalLock lock = GlobalLock.getInternLock("backup.volume." + tracked.getUuid());
        boolean acquired = false;
        try {
            acquired = lock.lock(1);
            if (!acquired) {
                return true;
            }
            tracked = backupDao.findById(backup.getId());
            if (tracked == null) {
                return true;
            }
            backupDao.loadDetails(tracked);
            ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(tracked.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
            if (tracked.getStatus() == Backup.Status.BackingUp && localFinalizationCompleted(tracked)
                    && ThirdPartyBackupManifest.hasCompletedTransfers(tracked)) {
                finalizeBackup(tracked, host, manifest, transfer);
                return true;
            }
            RuntimeException retentionFailure = null;
            if (tracked.getStatus() == Backup.Status.BackingUp && !ThirdPartyBackupManifest.hasCompletedTransfers(tracked)) {
                try {
                    transfer.protectActiveBackup(tracked);
                } catch (RuntimeException protectionFailure) {
                    backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY,
                            protectionFailure.getMessage(), false);
                    logger.warn("Volume backup [{}] retention protection is unconfirmed; reconciliation will retry: {}",
                            tracked.getUuid(), protectionFailure.getMessage());
                    // Keep observing engine termination and cancellation even when no new source IO is safe.
                    retentionFailure = protectionFailure;
                }
            }
            if ((tracked.getStatus() == Backup.Status.BackingUp || isFailedPipeline(tracked))
                    && reconcileBackupStart(tracked, host, manifest)) { return true; }
            if (isFailedPipeline(tracked)) {
                try (Lease lease = acquireLifecycle(tracked.getVmId())) {
                    reconcileFailedBackup(tracked, host, manifest, transfer);
                }
                return true;
            }
            // Older completed backups kept staging metadata. A recheck can finish
            // their cleanup using the saved manifest and checkpoint without a new transfer.
            boolean completedCleanupPending = tracked.getStatus() == Backup.Status.BackedUp
                    && ThirdPartyBackupManifest.hasCompletedTransfers(tracked)
                    && StringUtils.isBlank(tracked.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY))
                    && !"COMPLETED".equals(tracked.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
            if (tracked.getStatus() != Backup.Status.BackingUp && !completedCleanupPending) { return true; }
            if (ThirdPartyBackupManifest.hasCompletedTransfers(tracked)) {
                saveFinalizationWaiting(tracked, StringUtils.defaultIfBlank(
                        tracked.getDetail(ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY),
                        "Waiting for Host finalization and logical backup completion"));
            }
            Answer statusAnswer = agentManager.send(host.getId(), new AblestackBackupJobStatusCommand(tracked.getUuid()));
            if (!(statusAnswer instanceof BackupAnswer) || !statusAnswer.getResult()) {
                // A failed status query does not prove that the backup engine failed.
                logger.warn("Host backup status is unconfirmed for backup [{}], host [{}]: responseType=[{}], details=[{}]; reconciliation will retry",
                        tracked.getUuid(), host.getId(), statusAnswer == null ? "none" : statusAnswer.getClass().getSimpleName(),
                        statusAnswer == null ? "No response" : StringUtils.defaultString(statusAnswer.getDetails()));
                return true;
            }
            BackupAnswer status = (BackupAnswer) statusAnswer;
            if ("RUNNING".equals(status.getState()) && java.util.Set.of("RBD_EXPORT", "RBD_EXPORT_DIFF", "QCOW2_BACKUP",
                    "OFFLINE_FULL_EXPORT", "NETBACKUP_TRANSFER", "VEEAM_TRANSFER", "COMMVAULT_TRANSFER", "METADATA_TRANSFER", "FINALIZING")
                    .contains(StringUtils.defaultString(status.getStep()))) {
                clearBackupPreparationDetails(tracked);
            }
            if (ThirdPartyBackupManifest.hasCompletedTransfers(tracked)
                    && java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED").contains(StringUtils.defaultString(status.getState()))) {
                // Engine exit only proves termination. Exact persisted catalog references
                // decide success; a cleanup IO error cannot invalidate completed transfers.
                finalizeBackup(tracked, host, manifest, transfer);
                return true;
            }
            if ("FAILED".equals(status.getState()) || "INTERRUPTED".equals(status.getState()) || "CANCELED".equals(status.getState())) {
                ThirdPartyBackupStart.Operation start = readBackupStart(tracked.getId());
                boolean cancellationRequested = start != null && start.cancelRequestedAt > 0;
                notifyFailure(transfer, tracked);
                tracked.setStatus(cancellationRequested || "CANCELED".equals(status.getState()) ? Backup.Status.Canceled : Backup.Status.Failed);
                tracked.getDetails().put("thirdparty.volume.failure", StringUtils.defaultString(status.getDetails()));
                BackupVO terminalBackup = tracked;
                com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) transaction -> {
                    if (!backupDao.update(terminalBackup.getId(), terminalBackup)) { throw new CloudRuntimeException("Unable to persist terminal backup state"); }
                    if (Backup.Status.Canceled.equals(terminalBackup.getStatus())) {
                        // Queue cancellation also uses the common cleanup and record deletion sequence.
                        backupDetailsDao.addDetail(terminalBackup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
                        if (cancellationRequested) {
                            if (start.cancelConfirmedAt == 0) { start.cancelConfirmedAt = System.currentTimeMillis(); }
                            start.cancelReason = "Host engine termination confirmed; staging cleanup and capacity release are pending";
                            saveBackupStart(terminalBackup.getId(), start);
                        }
                    } else if ("ablestack-netbackup".equals(manifest.getProvider())) {
                        scheduleFailedBackupRecordCleanup(terminalBackup);
                    }
                    return true;
                });
                return true;
            }
            if ("COMPLETED".equals(status.getState())) {
                manifest.validate(true);
                finalizeBackup(tracked, host, manifest, transfer);
                return true;
            }
            if (requestPendingBackupCancellation(tracked, host)) { return true; }
            if (retentionFailure != null) {
                GlobalLock admissionLock = GlobalLock.getInternLock("backup.thirdparty.staging.admission");
                boolean admissionAcquired = false;
                try {
                    admissionAcquired = admissionLock.lock(1);
                    if (!admissionAcquired) { return true; }
                    ThirdPartyBackupAdmission.Entry entry = readAdmission(tracked.getId(), "BACKUP");
                    if (entry != null && tracked.getUuid().equals(entry.jobId) && "WAITING".equals(entry.state)
                            && entry.deadline > 0 && System.currentTimeMillis() >= entry.deadline) {
                        cancelAdmission(tracked.getId(), entry, "Staging queue timeout expired while source retention was unconfirmed");
                    }
                } finally {
                    if (admissionAcquired) { admissionLock.unlock(); }
                    admissionLock.releaseRef();
                }
                return true;
            }
            Answer requestAnswer = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(tracked.getUuid(), "STATUS", -1, null));
            if (requestAnswer == null || !requestAnswer.getResult() || StringUtils.isBlank(requestAnswer.getDetails())) {
                return true;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> request = new Gson().fromJson(requestAnswer.getDetails(), Map.class);
            if (Boolean.TRUE.equals(request.get("admission"))) {
                reconcileAdmission(tracked, host, tracked.getUuid(), "BACKUP", request);
                return true;
            }
            if (Boolean.TRUE.equals(request.get("gate"))) {
                if (!tracked.getUuid().equals(request.get("backupUuid"))) {
                    throw new CloudRuntimeException("Source preparation belongs to another backup");
                }
                observeAdmitted(tracked.getId(), host, tracked.getUuid(), "BACKUP");
                try {
                    if (transfer.ready()) {
                        transfer.beforeSourceStart(tracked);
                        Answer started = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(tracked.getUuid(), "START", -1, null));
                        if (started == null || !started.getResult()) {
                            throw new CloudRuntimeException(started == null ? "Host source start response is missing" : started.getDetails());
                        }
                        clearBackupPreparationDetails(tracked);
                    } else {
                        backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY,
                                StringUtils.defaultIfBlank(transfer.preparationWaitReason(), "Waiting for the external parent backup Job to finish"), false);
                    }
                } catch (ThirdPartyBackupSubmissionException e) {
                    // A confirmed rejection must terminate this attempt, rather than resume it
                    // when the policy is later re-enabled. Transient queries still retry below.
                    clearBackupPreparationDetails(tracked);
                    throw e;
                } catch (RuntimeException e) {
                    backupDetailsDao.addDetail(tracked.getId(), ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY,
                            "Source preparation is unconfirmed: " + e.getMessage(), false);
                }
                return true;
            }
            int index = ((Number) request.get("index")).intValue();
            boolean metadata = Boolean.TRUE.equals(request.get("metadata"));
            if (!tracked.getUuid().equals(request.get("backupUuid")) || index < 0
                    || metadata != (index == manifest.getVolumes().size()) || index > manifest.getVolumes().size()) {
                throw new CloudRuntimeException("Host requested an invalid logical backup artifact");
            }
            observeAdmitted(tracked.getId(), host, tracked.getUuid(), "BACKUP");
            ThirdPartyBackupManifest.Artifact requested = new Gson().fromJson(new Gson().toJson(request.get("artifact")),
                    ThirdPartyBackupManifest.Artifact.class);
            if (requested == null || requested.size < 0) {
                throw new CloudRuntimeException("Host requested an invalid backup artifact size");
            }
            ThirdPartyBackupManifest.Artifact artifact;
            if (metadata) {
                manifest.getCurrentArtifacts().forEach(current -> {
                    if (!current.completed || StringUtils.isBlank(current.externalId)) {
                        throw new CloudRuntimeException("Metadata cannot be transferred before every volume completes");
                    }
                });
                if (!tracked.getUuid().equals(requested.backupUuid) || !requested.path.equals(tracked.getExternalId().split(",", 2)[0])) {
                    throw new CloudRuntimeException("Metadata request belongs to another backup");
                }
                artifact = manifest.getMetadata();
                if (artifact == null) {
                    artifact = new Gson().fromJson(new Gson().toJson(requested), ThirdPartyBackupManifest.Artifact.class);
                    manifest.setMetadata(artifact);
                } else if (!java.util.Objects.equals(artifact.path, requested.path)
                        || !java.util.Objects.equals(artifact.backupUuid, requested.backupUuid)) {
                    throw new CloudRuntimeException("Host metadata differs from its saved transfer request");
                }
            } else {
                artifact = manifest.getCurrentArtifacts().get(index);
                if (!artifact.path.equals(requested.path) || !artifact.backupUuid.equals(requested.backupUuid)) {
                    throw new CloudRuntimeException("Host requested an artifact outside its saved volume plan");
                }
                artifact.size = requested.size;
            }
            String requestedQuiesce = tracked.getDetail(AblestackBackupFrameworkUtils.BACKUP_QUIESCE_DETAIL);
            if (mergeGuestQuiesce(manifest, StringUtils.isBlank(requestedQuiesce) ? null : Boolean.valueOf(requestedQuiesce),
                    request.get("guestQuiesce"))) {
                saveVolumeManifest(tracked, manifest);
            }
            // An exact artifact request also proves the preparation gate was passed,
            // including older Agents that do not report a specific export step.
            clearBackupPreparationDetails(tracked);
            if (!artifact.completed) {
                if (StringUtils.isBlank(artifact.jobId)) {
                    if (artifact.submissionPending) {
                        ThirdPartyBackupManifest.Artifact recovered;
                        try { recovered = recoverPendingArtifact(tracked, transfer, artifact, metadata); }
                        catch (ThirdPartyBackupTransferBusyException e) {
                            artifact.submissionPending = false;
                            artifact.submittedAt = 0;
                            saveVolumeManifest(tracked, manifest);
                            saveCleanupState(tracked.getId(), "WAITING", e.getMessage());
                            return true;
                        } catch (ThirdPartyBackupSubmissionException e) {
                            artifact.submissionPending = false;
                            artifact.externalTerminal = true;
                            artifact.externalFailure = e.getMessage();
                            saveVolumeManifest(tracked, manifest);
                            throw e;
                        }
                        if (recovered == null) { return true; }
                        if (!artifact.path.equals(recovered.path) || !artifact.backupUuid.equals(recovered.backupUuid)
                                || (!metadata && artifact.size != recovered.size)) {
                            throw new CloudRuntimeException("Recovered external job differs from the saved artifact");
                        }
                        // Keep the descriptor attached to the manifest, even when a provider returns a copy.
                        artifact.jobId = recovered.jobId;
                        artifact.externalId = recovered.externalId;
                        artifact.backupTime = recovered.backupTime;
                        artifact.setProviderNumber("retentionDays", "ablestack-veeam".equals(manifest.getProvider()) ? recovered.getProviderNumber("retentionDays") : null);
                        artifact.completed = recovered.completed;
                        artifact.externalTerminal = recovered.externalTerminal;
                        artifact.externalFailure = recovered.externalFailure;
                        artifact.transferProtocol = recovered.transferProtocol;
                        artifact.externalBackupId = recovered.externalBackupId;
                        artifact.externalJobId = recovered.externalJobId;
                        artifact.externalJobName = recovered.externalJobName;
                        artifact.submissionPending = false;
                        if (artifact.completed) {
                            if (StringUtils.isBlank(artifact.jobId) || StringUtils.isBlank(artifact.externalId)
                                    || StringUtils.isNotBlank(artifact.externalFailure)) {
                                throw new CloudRuntimeException("Recovered external artifact has an invalid completed reference");
                            }
                            saveArtifactCatalogReference(tracked, manifest, artifact, metadata);
                            return true;
                        }
                        saveVolumeManifest(tracked, manifest);
                    } else {
                        // A controller restart after an accepted request must not silently submit it again.
                        transfer.prepare(artifact, metadata);
                        artifact.submissionPending = true;
                        artifact.submittedAt = System.currentTimeMillis();
                        saveVolumeManifest(tracked, manifest);
                    }
                }
                // Save an accepted child job before polling it. Only a confirmed catalog reference permits unlink.
                ThirdPartyBackupManifest.Artifact result;
                try { result = transfer.backup(artifact, metadata); }
                catch (ThirdPartyBackupTransferBusyException e) {
                    if (StringUtils.isNotBlank(artifact.jobId)) { throw new CloudRuntimeException("Busy proof conflicts with an accepted Job ID", e); }
                    artifact.submissionPending = false;
                    artifact.submittedAt = 0;
                    saveVolumeManifest(tracked, manifest);
                    saveCleanupState(tracked.getId(), "WAITING", e.getMessage());
                    return true;
                }
                catch (ThirdPartyBackupSubmissionException e) {
                    if (StringUtils.isNotBlank(artifact.jobId)) { throw new CloudRuntimeException("Submission proof conflicts with an accepted Job ID", e); }
                    artifact.submissionPending = false;
                    artifact.externalTerminal = true;
                    artifact.externalFailure = e.getMessage();
                    saveVolumeManifest(tracked, manifest);
                    throw e;
                }
                catch (RuntimeException e) {
                    saveCleanupState(tracked.getId(), "WAITING", "External artifact request or poll is unconfirmed: " + e.getMessage());
                    return true;
                }
                if (result == null) {
                    return true;
                }
                if (StringUtils.isBlank(result.jobId) || (result.completed && StringUtils.isBlank(result.externalId))
                        || !artifact.path.equals(result.path) || !artifact.backupUuid.equals(result.backupUuid)
                        || (!metadata && artifact.size != result.size)) {
                    throw new CloudRuntimeException("Invalid external artifact job reference");
                }
                artifact.externalId = result.externalId;
                artifact.jobId = result.jobId;
                artifact.backupTime = result.backupTime;
                artifact.setProviderNumber("retentionDays", "ablestack-veeam".equals(manifest.getProvider()) ? result.getProviderNumber("retentionDays") : null);
                artifact.completed = result.completed;
                artifact.submissionPending = false;
                artifact.externalTerminal = result.externalTerminal || result.completed;
                artifact.externalFailure = result.externalFailure;
                artifact.transferProtocol = result.transferProtocol;
                artifact.externalBackupId = result.externalBackupId;
                artifact.externalJobId = result.externalJobId;
                artifact.externalJobName = result.externalJobName;
                saveArtifactCatalogReference(tracked, manifest, artifact, metadata);
                if (StringUtils.isNotBlank(artifact.externalFailure)) { throw new CloudRuntimeException(artifact.externalFailure); }
                saveCleanupState(tracked.getId(), "NONE", null);
                if (!artifact.completed) {
                    return true;
                }
            }
            // A provider may detach its backup or retire temporary configuration after the catalog reference is durable.
            // Retry cleanup without submitting another transfer or releasing the staged payload.
            try {
                transfer.committed(tracked, artifact, metadata);
            } catch (RuntimeException e) {
                saveCleanupState(tracked.getId(), "WAITING", "Artifact is saved; external transfer finalization is pending: " + e.getMessage());
                return true;
            }
            // A successful retry settles the prior artifact's finalization error before the Host advances.
            saveCleanupState(tracked.getId(), "NONE", null);
            if (metadata && artifact.completed) {
                manifest.validate(true);
                saveFinalizationWaiting(tracked, "Waiting for Host finalization and logical backup completion");
            }
            Answer ack = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(tracked.getUuid(), "ACK", index, manifest.toJson()));
            if (ack == null || !ack.getResult()) {
                logger.warn("Artifact was persisted but Host acknowledgment is pending for backup [{}], volume [{}]", tracked.getUuid(), index);
            }
        } catch (com.cloud.exception.AgentUnavailableException | com.cloud.exception.OperationTimedoutException e) {
            saveBackupStartReason(tracked.getId(), "Host is temporarily unavailable; backup start confirmation is pending");
            if (ThirdPartyBackupManifest.hasCompletedTransfers(tracked)) {
                saveFinalizationWaiting(tracked, "Host is temporarily unavailable; completed transfers are retained");
            }
            logger.warn("Volume pipeline Host is temporarily unavailable for backup [{}]", backup.getUuid());
        } catch (RuntimeException e) {
            ThirdPartyBackupStart.Operation start = readBackupStart(tracked.getId());
            if (start != null && !"STARTED".equals(start.state)) {
                saveBackupStartReason(tracked.getId(), e.getMessage());
                logger.warn("Backup start confirmation remains pending [{}]: {}", tracked.getUuid(), e.getMessage());
                return true;
            }
            if (ThirdPartyBackupManifest.hasCompletedTransfers(tracked)) {
                saveFinalizationWaiting(tracked, e.getMessage());
                logger.warn("Logical backup [{}] transfers are complete; finalization will be retried: {}", tracked.getUuid(), e.getMessage());
                return true;
            }
            // Preserve staged artifacts and confirmed child references; do not pretend a partial VM backup completed.
            notifyFailure(transfer, tracked);
            tracked.getDetails().put("thirdparty.volume.failure", StringUtils.defaultString(e.getMessage()));
            tracked.setStatus(Backup.Status.Failed);
            backupDao.update(tracked.getId(), tracked);
            try {
                agentManager.send(host.getId(), new AblestackVolumeStagingCommand(tracked.getUuid(), "CANCEL", -1, null));
            } catch (Exception cancelFailure) {
                logger.warn("Unable to notify Host of a failed volume pipeline [{}]", tracked.getUuid());
            }
            logger.warn("Logical backup [{}] failed during volume transfer: {}", tracked.getUuid(), e.getMessage());
        } finally {
            if (acquired) {
                lock.unlock();
            }
            lock.releaseRef();
        }
        return true;
    }

    private void clearBackupPreparationDetails(BackupVO backup) {
        if (StringUtils.isNotBlank(backup.getDetail(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY))) {
            backupDetailsDao.removeDetail(backup.getId(), ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY);
            backup.getDetails().remove(ThirdPartyBackupManifest.PREPARATION_DETAILS_KEY);
        }
    }

    /** Preserve the actual Host result across artifact acknowledgments and controller recovery. */
    static boolean mergeGuestQuiesce(ThirdPartyBackupManifest manifest, Boolean requested, Object value) {
        if (value == null) { return false; } // Existing Agents do not send this optional evidence.
        ThirdPartyBackupManifest.GuestQuiesce reported = new Gson().fromJson(new Gson().toJson(value),
                ThirdPartyBackupManifest.GuestQuiesce.class);
        if (reported == null || (requested != null && requested.booleanValue() != reported.requested)
                || (reported.requested ? !java.util.Set.of("VERIFIED", "NOT_APPLICABLE").contains(StringUtils.defaultString(reported.status))
                        : !"NOT_REQUESTED".equals(reported.status))) {
            throw new CloudRuntimeException("Host guest quiesce result differs from the backup request");
        }
        ThirdPartyBackupManifest.GuestQuiesce previous = manifest.getGuestQuiesce();
        if (previous != null) {
            if (previous.requested != reported.requested || !java.util.Objects.equals(previous.status, reported.status)) {
                throw new CloudRuntimeException("Host guest quiesce result changed between backup artifacts");
            }
            return false;
        }
        manifest.setGuestQuiesce(reported);
        return true;
    }

    /** Detail-only writes must not depend on an UPDATE of the unchanged backups row. */
    void saveVolumeManifest(BackupVO backup, ThirdPartyBackupManifest manifest) {
        String json = manifest.toJson();
        backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.DETAIL_KEY, json, false);
        // Publish only persisted evidence: a failed intent write must not be saved later as an accepted request.
        backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, json);
    }

    /** The old failure occurred before transfer.backup: do not query a phantom external submission. */
    boolean discardLegacyUnsubmittedIntent(BackupVO backup, ThirdPartyBackupManifest manifest) {
        if (!Backup.Status.Failed.equals(backup.getStatus())
                || !"Unable to persist external artifact submission intent".equals(backup.getDetail("thirdparty.volume.failure"))) {
            return false;
        }
        java.util.List<ThirdPartyBackupManifest.Artifact> pendingArtifacts = manifest.getOwnedArtifacts().stream()
                .filter(artifact -> artifact.submissionPending).collect(java.util.stream.Collectors.toList());
        if (pendingArtifacts.size() != 1) { return false; }
        ThirdPartyBackupManifest.Artifact artifact = pendingArtifacts.get(0);
        if (artifact.completed || artifact.externalTerminal || artifact.submittedAt <= 0
                || StringUtils.isNotBlank(artifact.jobId) || StringUtils.isNotBlank(artifact.externalId)
                || StringUtils.isNotBlank(artifact.backupTime) || StringUtils.isNotBlank(artifact.externalFailure)) {
            return false;
        }
        artifact.submissionPending = false;
        artifact.submittedAt = 0;
        artifact.externalTerminal = true;
        artifact.externalFailure = "External submission was never sent: legacy intent persistence failed";
        if (!"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY))) {
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
            backup.getDetails().put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING");
        }
        saveVolumeManifest(backup, manifest);
        logger.info("Cleared an unsent legacy artifact intent for failed backup [{}] after Host termination", backup.getUuid());
        return true;
    }

    ThirdPartyBackupManifest.Artifact recoverPendingArtifact(BackupVO backup, Transfer transfer,
            ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        ThirdPartyBackupManifest.Artifact recovered;
        try {
            recovered = transfer.recover(artifact, metadata);
        } catch (ThirdPartyBackupSubmissionException e) {
            throw e;
        } catch (RuntimeException e) {
            saveCleanupState(backup.getId(), "WAITING", "External artifact recovery is unconfirmed: " + StringUtils.defaultString(e.getMessage()));
            logger.debug("External artifact recovery remains pending for backup [{}]: {}", backup.getUuid(), e.getMessage());
            return null;
        }
        if (recovered != null && StringUtils.isNotBlank(recovered.jobId)) { return recovered; }
        saveCleanupState(backup.getId(), "WAITING", "External submission is unconfirmed; waiting for an exact artifact job reference");
        return null;
    }

    /** A metadata completion and its provider restore-point reference are one DB commit. */
    void saveArtifactCatalogReference(BackupVO backup, ThirdPartyBackupManifest manifest,
            ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        if (!metadata || !artifact.completed) {
            saveVolumeManifest(backup, manifest);
            return;
        }
        manifest.setComplete(true);
        Map<String, String> details = new java.util.HashMap<>();
        details.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        String externalId = "ablestack-commvault".equals(manifest.getProvider()) ? artifact.path + "," + artifact.jobId : null;
        if ("ablestack-netbackup".equals(manifest.getProvider())) {
            details.put("netbackup.backup.id", artifact.externalId);
            if (artifact.backupTime != null) { details.put("netbackup.backup.time", artifact.backupTime); }
        } else if ("ablestack-veeam".equals(manifest.getProvider())) {
            details.put("ablestack.veeam.restore.point.id", artifact.externalId);
        }
        com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            if (externalId != null) {
                // Do not save the stale loaded detail map when updating the Commvault external ID.
                BackupVO update = backupDao.createForUpdate(backup.getId());
                update.setExternalId(externalId);
                if (!backupDao.update(backup.getId(), update)) {
                    throw new CloudRuntimeException("Unable to persist the Commvault metadata job reference");
                }
            }
            details.forEach((key, value) -> backupDetailsDao.addDetail(backup.getId(), key, value, false));
            return true;
        });
        if (externalId != null) { backup.setExternalId(externalId); }
        backup.getDetails().putAll(details);
    }

    /** All transfers are confirmed; failures here retry finalization, never submit or delete artifacts. */
    private void finalizeBackup(BackupVO backup, Host host, ThirdPartyBackupManifest manifest, Transfer transfer) {
        boolean locallyCompleted = localFinalizationCompleted(backup);
        try {
            manifest.validate(true);
            long size = manifest.getCurrentArtifacts().stream().mapToLong(artifact -> artifact.size).reduce(0L, Math::addExact);
            if (!locallyCompleted) {
                validateCleanupMount(backup, host, manifest);
                // Opted-in providers persist their checkpoint first and may then wait for
                // server-side copies without retaining the Host's staging execution slot.
                boolean releaseBeforeCompletion = transfer.prepareStagingRelease(backup);
                if (!releaseBeforeCompletion) { transfer.completed(backup); }
                finalizeStaging(backup, host, manifest);
                if (releaseBeforeCompletion) {
                    com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                        saveCleanupState(backup.getId(), "COMPLETED", null);
                        backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY, "COMPLETED", false);
                        return true;
                    });
                    backup.getDetails().put(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY, "COMPLETED");
                    backup.getDetails().put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "COMPLETED");
                    locallyCompleted = true;
                    transfer.completed(backup);
                }
            } else {
                transfer.completed(backup);
            }
            com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                backup.setStatus(Backup.Status.BackedUp);
                backup.setSize(size);
                if (!backupDao.update(backup.getId(), backup)) { throw new CloudRuntimeException("Unable to persist logical backup completion"); }
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.FINALIZATION_STATE_KEY, "COMPLETED", false);
                backupDetailsDao.removeDetail(backup.getId(), ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY);
                saveCleanupState(backup.getId(), "COMPLETED", null);
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
                reconcileResourceCounts(backup);
                return true;
            });
        } catch (Exception e) {
            // Keep completed transfers and the durable checkpoint available for
            // retries, including repairs of an older BackedUp record. Never replay a child transfer.
            saveFinalizationWaiting(backup, e.getMessage());
            if (!locallyCompleted) { saveCleanupState(backup.getId(), "WAITING", e.getMessage()); }
            logger.warn("Logical backup [{}] transfers are complete; finalization will be retried: {}", backup.getUuid(), e.getMessage());
            return;
        }
        // Record deletion failures do not reopen physical finalization or replay transfers.
        backupDao.loadDetails(backup);
        cleanupSuccessfulBackupRecords(backup, host);
    }

    private boolean localFinalizationCompleted(Backup backup) {
        return "COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.LOCAL_FINALIZATION_STATE_KEY));
    }

    private void finalizeStaging(BackupVO backup, Host host, ThirdPartyBackupManifest manifest)
            throws com.cloud.exception.AgentUnavailableException, com.cloud.exception.OperationTimedoutException {
        Answer finalized = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "FINALIZE_BACKUP", -1, manifest.toJson()));
        if (finalized == null || !finalized.getResult()) {
            throw new CloudRuntimeException(finalized == null ? "Host finalization returned no response" : finalized.getDetails());
        }
        com.google.gson.JsonObject result = new Gson().fromJson(finalized.getDetails(), com.google.gson.JsonObject.class);
        if (result == null || !result.has("backupUuid") || !backup.getUuid().equals(result.get("backupUuid").getAsString())
                || !result.has("stagingCleanupState") || !"COMPLETED".equals(result.get("stagingCleanupState").getAsString())) {
            throw new CloudRuntimeException("Host has not confirmed complete staging directory removal");
        }
        if (manifest.getVolumes().stream().anyMatch(volume ->
                StringUtils.isNotBlank(volume.chain.get(volume.chain.size() - 1).parentCheckpointName))
                && !"COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY))) {
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.SOURCE_CLEANUP_STATE_KEY, "WAITING", false);
            trackSourceCleanup(backup.getId());
        }
        if (manifest.getOfflineGuard() != null || backupDetailsDao.findDetail(backup.getId(), AblestackSharedRawBackup.BACKUP_KEY) != null)
            volumeAllocationService.releaseBackup(backup);
        releaseAdmission(backup.getId(), "BACKUP", backup.getUuid());
    }

    private void reconcileSuccessfulBackupRecords(long id) {
        BackupVO current = backupDao.findById(id);
        if (current == null) { return; }
        GlobalLock lock = GlobalLock.getInternLock("backup.volume." + current.getUuid());
        boolean acquired = false;
        try {
            acquired = lock.lock(1);
            if (!acquired) { return; }
            BackupVO backup = backupDao.findById(id);
            if (backup == null) { return; }
            backupDao.loadDetails(backup);
            cleanupSuccessfulBackupRecords(backup, getWorkerHost(backup, "BACKUP"));
        } catch (RuntimeException e) {
            logger.debug("Completed backup job record cleanup remains pending [{}]", id, e);
        } finally {
            if (acquired) { lock.unlock(); }
            lock.releaseRef();
        }
    }

    private void cleanupSuccessfulBackupRecords(BackupVO backup, Host host) {
        if (backup.getStatus() != Backup.Status.BackedUp
                || StringUtils.isNotBlank(backup.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY))
                || "COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY))) { return; }
        // A catalog refresh must not erase the independent physical completion.
        if ("NONE".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))
                && "COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY))
                && ThirdPartyBackupManifest.hasCompletedTransfers(backup)) {
            ThirdPartyBackupAdmission.Entry entry = readAdmission(backup.getId(), "BACKUP");
            if (entry != null && backup.getUuid().equals(entry.jobId) && "BACKUP".equals(entry.operation) && "RELEASED".equals(entry.state)) {
                saveCleanupState(backup.getId(), "COMPLETED", null);
                backup.getDetails().put(ThirdPartyBackupManifest.CLEANUP_STATE_KEY, "COMPLETED");
            }
        }
        if (!ThirdPartyBackupVolumeService.hasFinalizedBackupStaging(backup)) { return; }
        if (!java.util.Set.of("WAITING", "RUNNING").contains(StringUtils.defaultString(
                backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY)))) {
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
            backup.getDetails().put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING");
        }
        if (host == null || !com.cloud.host.Status.Up.equals(host.getStatus())) {
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_DETAILS_KEY,
                    "Worker Host is unavailable; completed job record cleanup remains pending", false);
            return;
        }
        cleanupTerminalBackupRecords(backup, host);
    }

    private void saveFinalizationWaiting(BackupVO backup, String reason) {
        String details = StringUtils.defaultIfBlank(reason, "Logical backup finalization is pending");
        if ("WAITING".equals(backup.getDetail(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY))
                && details.equals(backup.getDetail(ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY))) { return; }
        try {
            com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.FINALIZATION_STATE_KEY, "WAITING", false);
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY, details, false);
                return true;
            });
            backup.getDetails().put(ThirdPartyBackupManifest.FINALIZATION_STATE_KEY, "WAITING");
            backup.getDetails().put(ThirdPartyBackupManifest.FINALIZATION_DETAILS_KEY, details);
        } catch (RuntimeException saveFailure) {
            logger.warn("Unable to persist finalization retry for backup [{}]: {}", backup.getUuid(), saveFailure.getMessage());
        }
    }

    private boolean isFailedPipeline(Backup backup) {
        return java.util.Set.of(Backup.Status.Failed, Backup.Status.Error, Backup.Status.Canceled).contains(backup.getStatus())
                && StringUtils.isBlank(backup.getDetail(ThirdPartyBackupManifest.CATALOG_FAILURE_KEY))
                && StringUtils.isBlank(backup.getDetail(ThirdPartyBackupManifest.DELETE_PROGRESS_KEY));
    }

    private void reconcileFailedBackup(BackupVO backup, Host host, ThirdPartyBackupManifest manifest, Transfer transfer) {
        boolean physicalCleanupCompleted = "COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY));
        try {
            if ("ablestack-netbackup".equals(manifest.getProvider())) { scheduleFailedBackupRecordCleanup(backup); }
            if (Backup.Status.Canceled.equals(backup.getStatus()) && StringUtils.isBlank(backup.getDetail("thirdparty.volume.failure"))) {
                notifyFailure(transfer, backup);
                backupDetailsDao.addDetail(backup.getId(), "thirdparty.volume.failure", "Backup canceled by operator", false);
            }
            if ("COMPLETED".equals(backup.getDetail(ThirdPartyBackupManifest.CLEANUP_STATE_KEY))) {
                // Recover older completions interrupted between physical cleanup and DB release.
                if (manifest.getOfflineGuard() != null || backupDetailsDao.findDetail(backup.getId(), AblestackSharedRawBackup.BACKUP_KEY) != null)
                volumeAllocationService.releaseBackup(backup);
                releaseAdmission(backup.getId(), "BACKUP", backup.getUuid());
                cleanupTerminalBackupRecords(backup, host);
                return;
            }
            Answer state = agentManager.send(host.getId(), new AblestackBackupJobStatusCommand(backup.getUuid()));
            if (!(state instanceof BackupAnswer) || !state.getResult()
                    || !java.util.Set.of("COMPLETED", "FAILED", "INTERRUPTED", "CANCELED").contains(StringUtils.defaultString(((BackupAnswer) state).getState()))) {
                agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "CANCEL", -1, null));
                saveCleanupState(backup.getId(), "WAITING", "Backup engine termination is not yet confirmed");
                return;
            }
            discardLegacyUnsubmittedIntent(backup, manifest);
            boolean sourceNotStarted = false;
            if (manifest.getOwnedArtifacts().stream().noneMatch(artifact -> artifact.submissionPending || artifact.completed
                    || artifact.submittedAt > 0 || artifact.size > 0
                    || StringUtils.isNotBlank(artifact.jobId) || StringUtils.isNotBlank(artifact.externalId))) {
                Answer start = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(), "SOURCE_START_STATUS", -1, null));
                if (start != null && start.getResult()) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> receipt = new Gson().fromJson(start.getDetails(), Map.class);
                    sourceNotStarted = receipt != null && receipt.get("version") instanceof Number
                            && ((Number) receipt.get("version")).doubleValue() == 1
                            && backup.getUuid().equals(receipt.get("backupUuid")) && "NOT_STARTED".equals(receipt.get("state"));
                }
            }
            // A missing template/invalid settings must not prevent cleanup when
            // the terminated Host engine proves no source IO or child transfer began.
            if (!sourceNotStarted && !transfer.ready()) {
                saveCleanupState(backup.getId(), "WAITING", "External parent backup and its hooks have not confirmed termination");
                return;
            }
            for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
                if (artifact.completed || artifact.externalTerminal) { continue; }
                if (StringUtils.isBlank(artifact.jobId) && !artifact.submissionPending) { continue; }
                ThirdPartyBackupManifest.Artifact result;
                try { result = transfer.recover(artifact, artifact == manifest.getMetadata()); }
                catch (ThirdPartyBackupSubmissionException e) {
                    if (StringUtils.isNotBlank(artifact.jobId)) { throw e; }
                    artifact.submissionPending = false;
                    artifact.externalTerminal = true;
                    artifact.externalFailure = e.getMessage();
                    backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson(), false);
                    backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
                    continue;
                }
                if (result != null && StringUtils.isNotBlank(result.jobId)) {
                    if (!artifact.path.equals(result.path) || !backup.getUuid().equals(result.backupUuid)) {
                        throw new CloudRuntimeException("Recovered external job does not belong to this backup artifact");
                    }
                    artifact.jobId = result.jobId;
                    artifact.sourceHost = result.sourceHost;
                    artifact.externalId = result.externalId;
                    artifact.backupTime = result.backupTime;
                    artifact.setProviderNumber("retentionDays", "ablestack-veeam".equals(manifest.getProvider()) ? result.getProviderNumber("retentionDays") : null);
                    artifact.completed = result.completed;
                    artifact.externalTerminal = result.externalTerminal || result.completed;
                    artifact.externalFailure = result.externalFailure;
                    artifact.submissionPending = false;
                    artifact.transferProtocol = result.transferProtocol;
                    artifact.externalBackupId = result.externalBackupId;
                    artifact.externalJobId = result.externalJobId;
                    artifact.externalJobName = result.externalJobName;
                    backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson(), false);
                    backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
                }
                if (!artifact.completed && !artifact.externalTerminal) {
                    saveCleanupState(backup.getId(), "WAITING", "External artifact reader is active or unconfirmed: " + artifact.path);
                    return;
                }
            }
            transfer.finalizeFailed(backup);
            saveCleanupState(backup.getId(), "RUNNING", null);
            validateCleanupMount(backup, host, manifest);
            Answer cleanup = agentManager.send(host.getId(), new AblestackVolumeStagingCommand(backup.getUuid(),
                    sourceNotStarted ? "CLEANUP_UNSTARTED" : "CLEANUP_FAILED", -1, manifest.toJson()));
            if (cleanup == null || !cleanup.getResult()) {
                throw new CloudRuntimeException(cleanup == null ? "Host cleanup returned no response" : cleanup.getDetails());
            }
            // Physical cleanup has proved that no reader/writer retains capacity.
            if (manifest.getOfflineGuard() != null || backupDetailsDao.findDetail(backup.getId(), AblestackSharedRawBackup.BACKUP_KEY) != null)
                volumeAllocationService.releaseBackup(backup);
            // Persist release before completion so a restart still schedules a retry.
            releaseAdmission(backup.getId(), "BACKUP", backup.getUuid());
            saveCleanupState(backup.getId(), "COMPLETED", null);
            physicalCleanupCompleted = true;
            cleanupTerminalBackupRecords(backup, host);
        } catch (Exception e) {
            if (physicalCleanupCompleted) {
                // A temporary DB slot-release failure cannot invalidate already
                // confirmed physical cleanup, especially after job records were removed.
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.CLEANUP_DETAILS_KEY,
                        StringUtils.defaultString(e.getMessage()), false);
            } else {
                saveCleanupState(backup.getId(), "WAITING", StringUtils.defaultString(e.getMessage()));
            }
            logger.debug("Failed volume backup [{}] cleanup is pending: {}", backup.getUuid(), e.getMessage());
        }
    }

    private void scheduleFailedBackupRecordCleanup(BackupVO backup) {
        if (StringUtils.isBlank(backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY))) {
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
            backup.getDetails().put(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING");
        }
    }

    private void cleanupTerminalBackupRecords(BackupVO backup, Host host) {
        if (!java.util.Set.of("WAITING", "RUNNING").contains(StringUtils.defaultString(
                backup.getDetail(ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY)))) { return; }
        try {
            ThirdPartyBackupAdmission.Entry admission = readAdmission(backup.getId(), "BACKUP");
            if (admission != null && (!backup.getUuid().equals(admission.jobId) || !"RELEASED".equals(admission.state))) {
                throw new CloudRuntimeException("Capacity reservation release must be confirmed before deleting Host job records");
            }
            backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "RUNNING", false);
            Answer answer = agentManager.send(host.getId(), new AblestackBackupJobCleanupCommand(backup.getUuid()));
            if (answer == null || !answer.getResult()) {
                throw new CloudRuntimeException(answer == null ? "Host job record cleanup returned no response" : answer.getDetails());
            }
            com.cloud.utils.db.Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "COMPLETED", false);
                backupDetailsDao.removeDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_DETAILS_KEY);
                if (backup.getStatus() == Backup.Status.Canceled) {
                    backupDetailsDao.addDetail(backup.getId(), AblestackBackupFrameworkUtils.BACKUP_CANCELLATION_DETAIL,
                            "Backup canceled; staging, capacity reservations and Host job records cleaned", false);
                    ThirdPartyBackupStart.Operation start = readBackupStart(backup.getId());
                    if (start != null && start.cancelRequestedAt > 0) {
                        start.cancelReason = "Backup canceled; staging, capacity reservations and Host job records cleaned";
                        saveBackupStart(backup.getId(), start);
                    }
                }
                return true;
            });
        } catch (Exception e) {
            // Physical cleanup stays COMPLETED even if the response to record deletion
            // was lost. The deletion is idempotent and retries independently.
            try {
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_STATE_KEY, "WAITING", false);
                backupDetailsDao.addDetail(backup.getId(), ThirdPartyBackupManifest.JOB_CLEANUP_DETAILS_KEY,
                        StringUtils.defaultIfBlank(e.getMessage(), "Host job record cleanup is pending"), false);
            } catch (RuntimeException saveFailure) {
                logger.warn("Unable to persist terminal backup record cleanup retry [{}]: {}", backup.getUuid(), saveFailure.getMessage());
            }
            logger.debug("Terminal backup [{}] Host job record cleanup remains pending: {}", backup.getUuid(), e.getMessage());
        }
    }

    private void validateCleanupMount(Backup backup, Host host, ThirdPartyBackupManifest manifest) {
        java.nio.file.Path recordedRoot = java.nio.file.Path.of(manifest.getCurrentArtifacts().get(0).path).getParent().getParent().getParent();
        String json = backup.getDetail(ThirdPartyBackupStagingService.SNAPSHOT_KEY);
        if (StringUtils.isNotBlank(json)) {
            ThirdPartyBackupStagingService.Snapshot configuration = new Gson().fromJson(json, ThirdPartyBackupStagingService.Snapshot.class);
            if (configuration == null || !recordedRoot.equals(java.nio.file.Path.of(configuration.rootPath, manifest.getProvider()))) {
                throw new CloudRuntimeException("Backup cleanup differs from its recorded staging configuration");
            }
            stagingService.prepareCleanup(host, recordedRoot.toString(), configuration);
        } else {
            if (!recordedRoot.toString().equals(stagingService.getStageRootPath(manifest.getProvider()))) {
                throw new CloudRuntimeException("Legacy backup has no recorded staging configuration; restore the original settings before cleanup");
            }
            stagingService.prepareCleanup(host, recordedRoot.toString());
        }
    }

    private void notifyFailure(Transfer transfer, Backup backup) {
        try {
            transfer.failed(backup);
        } catch (RuntimeException e) {
            logger.warn("Unable to seal the incremental source after volume backup failure [{}]", backup.getUuid(), e);
        }
    }
}
