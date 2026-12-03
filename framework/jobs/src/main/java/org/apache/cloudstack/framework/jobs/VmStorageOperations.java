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
package org.apache.cloudstack.framework.jobs;

import java.util.Date;
import java.util.function.Function;

import javax.inject.Inject;

import com.cloud.alert.AlertVO;
import com.cloud.alert.dao.AlertDao;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.vm.VmStorageOperationVO;
import com.cloud.vm.VmStorageOperationVO.Kind;
import com.cloud.vm.VmStorageOperationVO.Phase;
import com.cloud.vm.dao.VmStorageOperationDao;
import com.cloud.vm.dao.VMInstanceDao;

import org.apache.cloudstack.alert.AlertService.AlertType;
import org.apache.cloudstack.api.command.admin.vm.MigrateVMCmd;
import org.apache.cloudstack.api.command.admin.vm.MigrateVirtualMachineWithVolumeCmd;
import org.apache.cloudstack.api.command.admin.vm.MigrateVmStorageOnSameHostCmd;
import org.apache.cloudstack.api.command.admin.volume.MigrateVolumeCmdByAdmin;
import org.apache.cloudstack.api.command.user.volume.MigrateVolumeCmd;
import org.apache.cloudstack.api.command.user.vm.CloneVMCmd;
import org.apache.cloudstack.framework.jobs.dao.AsyncJobDao;
import org.apache.cloudstack.framework.jobs.impl.AsyncJobVO;
import org.apache.cloudstack.jobs.JobInfo;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class VmStorageOperations {
    private static final Logger LOGGER = LogManager.getLogger(VmStorageOperations.class);
    private static final String VM_WORK_DISPATCHER = "VmWorkJobDispatcher";
    private static final String STOP_BEFORE_NEXT_CLONE = "STOP_BEFORE_NEXT_CLONE";
    private static final String STOP_BEFORE_CONVERSION_SWITCH = "STOP_BEFORE_CONVERSION_SWITCH";
    @Inject
    private VmStorageOperationDao operations;
    @Inject
    private AsyncJobDao jobs;
    @Inject
    private AlertDao alerts;
    @Inject
    private VMInstanceDao vms;
    @Inject
    private VolumeDao volumes;

    public static boolean tracks(AsyncJob job) {
        String command = job.getCmd();
        return CloneVMCmd.class.getName().equals(command) || MigrateVMCmd.class.getName().equals(command)
                || MigrateVirtualMachineWithVolumeCmd.class.getName().equals(command)
                || MigrateVmStorageOnSameHostCmd.class.getName().equals(command)
                || MigrateVolumeCmd.class.getName().equals(command) || MigrateVolumeCmdByAdmin.class.getName().equals(command);
    }

    public void register(String uuid, long vmId, long accountId, long userId, long eventId, Kind kind, String batchUuid) {
        register(uuid, vmId, accountId, userId, eventId, kind, batchUuid, null);
    }

    public void register(String uuid, Long vmId, long accountId, long userId, long eventId, Kind kind, String batchUuid, String volumeUuid) {
        operations.persist(new VmStorageOperationVO(uuid, vmId, accountId, userId, eventId, kind, batchUuid, volumeUuid));
    }

    public String currentOperation() {
        AsyncJobExecutionContext context = AsyncJobExecutionContext.getCurrent();
        if (context == null) {
            return null;
        }
        AsyncJob job = context.getJob();
        for (int depth = 0; job != null && depth < 8; depth++) {
            if (operations.findByUuid(job.getUuid()) != null) {
                return job.getUuid();
            }
            if (!VM_WORK_DISPATCHER.equals(job.getDispatcher()) || job.getRelated() == null || !job.getRelated().matches("[0-9]+")) {
                return null;
            }
            job = jobs.findByIdIncludingRemoved(Long.valueOf(job.getRelated()));
        }
        return null;
    }

    public boolean begin(String uuid) {
        return withOperation(uuid, true, operation -> {
            if (operation.getPhase() == Phase.CANCEL_REQUESTED) {
                save(operation, Phase.CANCELLED, null);
                return false;
            }
            if (operation.getPhase() == Phase.QUEUED) {
                save(operation, Phase.PREPARING, null);
                return true;
            }
            return !operation.getPhase().isTerminal();
        });
    }

    public boolean enterPhase(String uuid, Phase next, Kind kind, Long sourceHost) {
        return enterPhase(uuid, next, kind, sourceHost, null);
    }

    private boolean enterPhase(String uuid, Phase next, Kind kind, Long sourceHost, String reason) {
        return withOperation(uuid, true, operation -> {
            if (operation.getPhase() == Phase.CANCEL_REQUESTED || operation.getPhase().isTerminal()) {
                return false;
            }
            if (kind != null) {
                operation.setKind(kind);
            }
            if (sourceHost != null) {
                operation.setSourceHostId(sourceHost);
            }
            save(operation, next, reason);
            return true;
        });
    }

    public boolean acceptsPreparationCancellation(Phase phase) {
        return phase == Phase.QUEUED || phase == Phase.PREPARING;
    }

    public boolean acceptsCooperativeCancellation(VmStorageOperationVO operation) {
        return operation.getPhase() == Phase.TRANSFERRING &&
                ((operation.getKind() == Kind.CLONE && STOP_BEFORE_NEXT_CLONE.equals(operation.getReason())) ||
                 (operation.getKind() == Kind.OFFLINE_STORAGE_MIGRATION && STOP_BEFORE_CONVERSION_SWITCH.equals(operation.getReason()))
                 || operation.getKind() == Kind.SAME_HOST_STORAGE_MIGRATION);
    }

    public boolean requestPreparationCancellation(String uuid) {
        return withOperation(uuid, false, operation -> {
            AsyncJobVO job = jobs.findByUuidIncludingRemoved(uuid);
            if (job == null || job.getStatus() != JobInfo.Status.IN_PROGRESS) {
                return false;
            }
            if (operation.getPhase() == Phase.CANCEL_REQUESTED) {
                return true;
            }
            if (!acceptsPreparationCancellation(operation.getPhase()) && !acceptsCooperativeCancellation(operation)) {
                return false;
            }
            save(operation, Phase.CANCEL_REQUESTED, null);
            return true;
        });
    }

    public void checkpoint(Phase phase, Kind kind, Long sourceHost) {
        checkpoint(phase, kind, sourceHost, false);
    }

    public void checkpoint(Phase phase, Kind kind, Long sourceHost, boolean completedTargets) {
        checkpoint(phase, kind, sourceHost, completedTargets, null);
    }

    public void cloneTargetTransfer(boolean completedTargets, boolean hasNextTarget) {
        checkpoint(Phase.TRANSFERRING, Kind.CLONE, null, completedTargets, hasNextTarget ? STOP_BEFORE_NEXT_CLONE : null);
    }

    public void offlineConversionTransfer(Long sourceHost) {
        checkpoint(Phase.TRANSFERRING, Kind.OFFLINE_STORAGE_MIGRATION, sourceHost, false, STOP_BEFORE_CONVERSION_SWITCH);
    }

    private void checkpoint(Phase phase, Kind kind, Long sourceHost, boolean completedTargets, String reason) {
        String uuid = currentOperation();
        if (!enterPhase(uuid, phase, kind, sourceHost, reason)) {
            complete(uuid, completedTargets ? Phase.PARTIAL : Phase.CANCELLED, "CANCELLED_AT_CHECKPOINT");
            throw new OperationCancelledException();
        }
    }

    public void recordSameHostProgress(String uuid, int percent) {
        withOperation(uuid, false, operation -> {
            if (operation.getKind() == Kind.SAME_HOST_STORAGE_MIGRATION && operation.getPhase() == Phase.TRANSFERRING
                    && !java.util.Objects.equals(operation.getProgressPercent(), percent)) {
                operation.setProgressPercent(percent);
                update(operation);
            }
            return true;
        });
    }

    public boolean cancellationRequested(String uuid) {
        VmStorageOperationVO operation = uuid == null ? null : operations.findByUuid(uuid);
        return operation != null && (operation.getPhase() == Phase.CANCEL_REQUESTED
                || "CANCEL_RECOVERY_PENDING".equals(operation.getReason()));
    }

    public void confirmedRollback(String uuid) {
        complete(uuid, cancellationRequested(uuid) ? Phase.CANCELLED : Phase.FAILED, "SOURCE_RETAINED");
    }

    public boolean requestTransferCancellation(String uuid, java.util.function.BooleanSupplier abort) {
        return withOperation(uuid, false, operation -> {
            AsyncJobVO job = jobs.findByUuidIncludingRemoved(uuid);
            if (job == null || job.getStatus() != JobInfo.Status.IN_PROGRESS) {
                return false;
            }
            if (operation.getPhase() == Phase.CANCEL_REQUESTED) {
                return true;
            }
            if (operation.getPhase() != Phase.TRANSFERRING || !abort.getAsBoolean()) {
                return false;
            }
            save(operation, Phase.CANCEL_REQUESTED, null);
            return true;
        });
    }

    public void complete(String uuid, Phase phase, String reason) {
        try {
            withOperation(uuid, false, operation -> {
                if (!operation.getPhase().isTerminal()
                        && !(operation.getPhase() == Phase.RECOVERING && "JOB_FAILED".equals(reason))) {
                    Transaction.execute((TransactionCallback<Void>) status -> {
                        recordAlert(operation, phase);
                        String confirmedReason = phase == Phase.RECOVERING && (operation.getPhase() == Phase.CANCEL_REQUESTED
                                || "CANCEL_RECOVERY_PENDING".equals(operation.getReason())) ? "CANCEL_RECOVERY_PENDING" : reason;
                        save(operation, phase, confirmedReason);
                        return null;
                    });
                }
                return true;
            });
        } catch (RuntimeException e) {
            LOGGER.warn("Unable to record the confirmed outcome of VM storage operation {}", uuid, e);
        }
    }

    private void recordAlert(VmStorageOperationVO operation, Phase phase) {
        if ((phase != Phase.RECOVERING && phase != Phase.FAILED) || operation.getAlertId() != null) {
            return;
        }
        var vm = operation.getVmId() == null ? null : vms.findByIdIncludingRemoved(operation.getVmId());
        var volume = vm != null || operation.getVolumeUuid() == null ? null : volumes.findByUuid(operation.getVolumeUuid());
        if (vm == null && volume == null) {
            return;
        }
        AlertType type = operation.getKind() == Kind.CLONE ? AlertType.ALERT_TYPE_STORAGE_MISC : AlertType.ALERT_TYPE_USERVM_MIGRATE;
        AlertVO alert = new AlertVO();
        alert.setType(type.getType());
        alert.setName(type.getName());
        alert.setDataCenterId(vm == null ? volume.getDataCenterId() : vm.getDataCenterId());
        alert.setPodId(vm == null ? volume.getPodId() : vm.getPodIdToDeployIn());
        String resource = operation.getVolumeUuid() == null ? "VM operation " : "Volume migration ";
        alert.setSubject(resource + (phase == Phase.RECOVERING ? "recovery pending: " : "failed: ") + operation.getUuid());
        alert.setCreatedDate(new Date());
        alert.setLastSent(alert.getCreatedDate());
        operation.setAlertId(alerts.persist(alert).getId());
    }

    public static final class OperationCancelledException extends CloudRuntimeException {
        public OperationCancelledException() {
            super("VM_STORAGE_OPERATION_CANCELLED");
        }
    }

    private void save(VmStorageOperationVO operation, Phase phase, String reason) {
        operation.setPhase(phase);
        operation.setReason(reason);
        operation.setProgressPercent(null);
        update(operation);
    }

    private void update(VmStorageOperationVO operation) {
        operation.setUpdated(new Date());
        if (!operations.update(operation.getId(), operation)) {
            throw new CloudRuntimeException("Unable to store the VM operation state");
        }
    }

    private <T> T withOperation(String uuid, T missing, Function<VmStorageOperationVO, T> action) {
        if (uuid == null) {
            return missing;
        }
        GlobalLock lock = GlobalLock.getInternLock("vm-storage-operation-" + uuid);
        try {
            if (!lock.lock(5)) {
                throw new CloudRuntimeException("VM storage operation state is busy");
            }
            try {
                VmStorageOperationVO operation = operations.findByUuid(uuid);
                return operation == null ? missing : action.apply(operation);
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }
}
