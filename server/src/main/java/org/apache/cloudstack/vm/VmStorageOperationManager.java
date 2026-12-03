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

package org.apache.cloudstack.vm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import javax.inject.Inject;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.domain.dao.DomainDao;
import com.cloud.user.dao.AccountDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;
import com.cloud.vm.VmDetailConstants;
import org.apache.cloudstack.command.LiveStorageMigrationJournal;
import org.apache.cloudstack.command.SameHostStorageMigrationJournal;
import org.apache.cloudstack.command.VmMigrationControlAnswer;
import org.apache.cloudstack.command.VmMigrationControlCommand;
import com.cloud.alert.AlertVO;
import com.cloud.alert.dao.AlertDao;
import com.cloud.event.EventVO;
import com.cloud.event.dao.EventDao;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.projects.Project.ListProjectResourcesCriteria;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.utils.Ternary;
import com.cloud.utils.component.PluggableService;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VmStorageOperationVO;
import com.cloud.vm.VmStorageOperationVO.Kind;
import com.cloud.vm.VmStorageOperationVO.Phase;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.dao.VmStorageOperationDao;

import org.apache.cloudstack.acl.SecurityChecker.AccessType;
import org.apache.cloudstack.api.ApiErrorCode;
import org.apache.cloudstack.api.ResponseGenerator;
import org.apache.cloudstack.api.ServerApiException;
import org.apache.cloudstack.api.command.user.vm.CancelVmStorageOperationCmd;
import org.apache.cloudstack.api.command.user.vm.ListVmStorageOperationsCmd;
import org.apache.cloudstack.api.response.ListResponse;
import org.apache.cloudstack.api.response.VmStorageOperationResponse;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.framework.jobs.VmStorageOperations;
import org.apache.cloudstack.framework.jobs.dao.AsyncJobDao;
import org.apache.cloudstack.framework.jobs.impl.AsyncJobVO;
import org.apache.cloudstack.jobs.JobInfo;

public class VmStorageOperationManager implements VmStorageOperationService, PluggableService {
    @Inject
    private VmStorageOperationDao operations;
    @Inject
    private VmStorageOperations tracker;
    @Inject
    private AsyncJobDao jobs;
    @Inject
    private VMInstanceDao vms;
    @Inject
    private VolumeDao volumes;
    @Inject
    private EventDao events;
    @Inject
    private AlertDao alerts;
    @Inject
    private AccountManager accounts;
    @Inject
    private ResponseGenerator responses;
    @Inject
    private AccountDao accountDao;
    @Inject
    private DomainDao domains;
    @Inject
    private AgentManager agent;
    @Inject
    private VMInstanceDetailsDao vmDetails;

    @Override
    public List<Class<?>> getCommands() {
        return List.of(ListVmStorageOperationsCmd.class, CancelVmStorageOperationCmd.class);
    }

    @Override
    public ListResponse<VmStorageOperationResponse> list(ListVmStorageOperationsCmd command) {
        Account caller = CallContext.current().getCallingAccount();
        boolean admin = accounts.isRootAdmin(caller.getId());
        List<Long> permitted = new ArrayList<>();
        Ternary<Long, Boolean, ListProjectResourcesCriteria> scope =
                new Ternary<>(command.getDomainId(), command.isRecursive(), null);
        accounts.buildACLSearchParameters(caller, null, command.getAccountName(), command.getProjectId(), permitted, scope,
                command.listAll(), false);
        Map<String, VmStorageOperationVO> results = new LinkedHashMap<>();
        if (command.includesActive()) {
            operations.listActive(permitted.isEmpty() ? null : permitted).forEach(row -> addCandidate(results, row, true));
        }
        List<Long> eventIds = command.getEventIds().stream().distinct().map(events::findByUuid)
                .filter(Objects::nonNull).filter(EventVO::isDisplay)
                .map(event -> event.getStartId() == 0 ? event.getId() : event.getStartId()).collect(Collectors.toList());
        operations.listByEvents(eventIds).forEach(row -> addCandidate(results, row, false));
        if (admin) {
            List<Long> alertIds = command.getAlertIds().stream().distinct().map(alerts::findByUuid)
                    .filter(Objects::nonNull).map(AlertVO::getId).collect(Collectors.toList());
            operations.listByAlerts(alertIds).forEach(row -> addCandidate(results, row, false));
        }
        List<VmStorageOperationResponse> visible = new ArrayList<>();
        results.values().stream().sorted(Comparator.comparing(VmStorageOperationVO::getUpdated).reversed()).forEach(operation -> {
            VMInstanceVO vm = operation.getVmId() == null ? null : vms.findByIdIncludingRemoved(operation.getVmId());
            VolumeVO volume = findOperationVolume(operation);
            if ((permitted.isEmpty() || permitted.contains(operation.getAccountId())) && canRead(caller, operation, vm, volume)
                    && matchesScope(operation.getAccountId(), volume != null ? volume.getDomainId() : vm.getDomainId(), scope)) {
                VmStorageOperationResponse response = response(caller, operation, vm);
                if (response != null) {
                    visible.add(response);
                }
            }
        });
        ListResponse<VmStorageOperationResponse> response = new ListResponse<>();
        response.setResponses(visible);
        return response;
    }

    private VolumeVO findOperationVolume(VmStorageOperationVO operation) {
        return operation == null || operation.getVolumeUuid() == null ? null : volumes.findByUuid(operation.getVolumeUuid());
    }

    private boolean matchesScope(long accountId, long domainId, Ternary<Long, Boolean, ListProjectResourcesCriteria> scope) {
        if (scope.first() != null && (Boolean.TRUE.equals(scope.second())
                ? !domains.isChildDomain(scope.first(), domainId) : scope.first().longValue() != domainId)) {
            return false;
        }
        if (scope.third() != ListProjectResourcesCriteria.SkipProjectResources
                && scope.third() != ListProjectResourcesCriteria.ListProjectResourcesOnly) {
            return true;
        }
        Account owner = accountDao.findByIdIncludingRemoved(accountId);
        return owner != null && (scope.third() == ListProjectResourcesCriteria.ListProjectResourcesOnly) == (owner.getType() == Account.Type.PROJECT);
    }

    private void addCandidate(Map<String, VmStorageOperationVO> results, VmStorageOperationVO operation, boolean activeOnly) {
        EventVO event = events.findById(operation.getStartEventId());
        if (event == null || !event.isDisplay() || activeOnly && (event.getArchived() || phase(operation).isTerminal())) {
            return;
        }
        results.put(operation.getUuid(), operation);
    }

    @Override
    public VmStorageOperationResponse cancel(String operationUuid, String attemptUuid) {
        if (operationUuid == null || !operationUuid.equals(attemptUuid)) {
            throw new InvalidParameterValueException("The exact VM storage operation attempt is required");
        }
        Account caller = CallContext.current().getCallingAccount();
        VmStorageOperationVO operation = operations.findByUuid(operationUuid);
        VMInstanceVO vm = operation == null || operation.getVmId() == null ? null : vms.findById(operation.getVmId());
        VolumeVO volume = findOperationVolume(operation);
        if (operation == null || !canRead(caller, operation, vm, volume) || !canOperate(caller, operation, vm)) {
            throw new PermissionDeniedException("The VM storage operation is unavailable to this account");
        }
        if (!tracker.requestPreparationCancellation(operationUuid)
                && !(operation.getKind() == Kind.LIVE_STORAGE_MIGRATION && tracker.requestTransferCancellation(operationUuid, () -> {
                    VmMigrationControlAnswer result = observeTransfer(operation, vm, true);
                    return result != null && result.getResult();
                }))) {
            throw new ServerApiException(ApiErrorCode.RESOURCE_IN_USE_ERROR, "VM_STORAGE_OPERATION_CANNOT_CANCEL");
        }
        return response(caller, operations.findByUuid(operationUuid), vm);
    }

    private boolean canRead(Account caller, VmStorageOperationVO operation, VMInstanceVO vm, VolumeVO volume) {
        if (operation.getVolumeUuid() != null) {
            if (volume == null || volume.getAccountId() != operation.getAccountId()) {
                return false;
            }
        } else if (vm == null || vm.getAccountId() != operation.getAccountId()) {
            return false;
        }
        try {
            if (volume != null) {
                accounts.checkAccess(caller, AccessType.ListEntry, false, volume);
            } else {
                accounts.checkAccess(caller, AccessType.ListEntry, false, vm);
            }
            return true;
        } catch (PermissionDeniedException e) {
            return false;
        }
    }

    private boolean canOperate(Account caller, VmStorageOperationVO operation, VMInstanceVO vm) {
        if (operation.getVolumeUuid() != null) {
            return accounts.isRootAdmin(caller.getId()) && (operation.getVmId() == null || vm != null && vm.getRemoved() == null);
        }
        if (vm == null || vm.getRemoved() != null) {
            return false;
        }
        if (accounts.isRootAdmin(caller.getId())) {
            return true;
        }
        if (operation.getKind() != Kind.CLONE) {
            return false;
        }
        try {
            accounts.checkAccess(caller, AccessType.OperateEntry, true, vm);
            return true;
        } catch (PermissionDeniedException e) {
            return false;
        }
    }

    private Phase phase(VmStorageOperationVO operation) {
        Phase recorded = operation.getPhase();
        if (recorded.isTerminal() || recorded == Phase.RECOVERING) {
            return recorded;
        }
        AsyncJobVO job = jobs.findByUuidIncludingRemoved(operation.getUuid());
        if (job != null && job.getStatus() == JobInfo.Status.SUCCEEDED) {
            return Phase.SUCCEEDED;
        }
        if (job != null && job.getStatus() == JobInfo.Status.FAILED) {
            if (operation.getVmId() != null && (operation.getKind() == Kind.LIVE_STORAGE_MIGRATION
                    || operation.getKind() == Kind.SAME_HOST_STORAGE_MIGRATION)) {
                var detail = vmDetails.findDetail(operation.getVmId(), VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL);
                if (detail != null && (LiveStorageMigrationJournal.decode(detail.getValue()).filter(journal -> operation.getUuid().equals(journal.getOperationId())).isPresent()
                        || SameHostStorageMigrationJournal.decode(detail.getValue()).filter(journal -> operation.getUuid().equals(journal.getOperationId())).isPresent())) {
                    return Phase.RECOVERING;
                }
            }
            return Phase.FAILED;
        }
        return recorded;
    }

    private VmMigrationControlAnswer observeTransfer(VmStorageOperationVO operation, VMInstanceVO vm, boolean cancel) {
        if (vm == null || operation.getSourceHostId() == null
                || operation.getKind() != Kind.LIVE_STORAGE_MIGRATION && operation.getKind() != Kind.HOST_MIGRATION) {
            return null;
        }
        Answer reply = agent.easySend(operation.getSourceHostId(),
                new VmMigrationControlCommand(operation.getUuid(), vm.getInstanceName(), vm.getUuid(), cancel));
        return reply instanceof VmMigrationControlAnswer ? (VmMigrationControlAnswer) reply : null;
    }

    private VmStorageOperationResponse response(Account caller, VmStorageOperationVO operation, VMInstanceVO vm) {
        EventVO event = events.findById(operation.getStartEventId());
        if (event == null || !event.isDisplay()) {
            return null;
        }
        Phase phase = phase(operation);
        boolean allowed = canOperate(caller, operation, vm);
        VmMigrationControlAnswer transfer = phase == Phase.TRANSFERRING ? observeTransfer(operation, vm, false) : null;
        boolean measured = transfer != null && transfer.getResult();
        boolean cooperative = phase == Phase.TRANSFERRING && tracker.acceptsCooperativeCancellation(operation);
        boolean cancelable = allowed && (tracker.acceptsPreparationCancellation(phase) || cooperative || measured && transfer.isCancelable());
        String cancelReason = null;
        if (!allowed) {
            cancelReason = "PERMISSION";
        } else if (!cancelable) {
            cancelReason = phase == Phase.RECOVERING ? "RECONCILIATION" : "UNSAFE_PHASE";
        }
        AlertVO alert = operation.getAlertId() == null || !accounts.isRootAdmin(caller.getId()) ? null : alerts.findById(operation.getAlertId());
        var response = new VmStorageOperationResponse(operation.getUuid(), vm == null ? null : vm.getUuid(), operation.getKind().name(), phase.name(),
                measured ? new Date() : operation.getUpdated(), measured ? transfer.getProgressPercent() : operation.getProgressPercent(),
                operation.getReason(), cancelable, cancelReason, alert == null ? null : alert.getUuid(),
                responses.createEventResponse(event), operation.getBatchUuid());
        response.setVolumeId(operation.getVolumeUuid());
        return response;
    }
}
