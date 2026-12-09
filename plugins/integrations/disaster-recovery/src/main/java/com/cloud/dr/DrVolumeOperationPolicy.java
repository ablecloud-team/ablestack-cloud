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

package com.cloud.dr;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import javax.inject.Inject;

import org.apache.cloudstack.context.CallContext;

import com.cloud.dr.cluster.DrVmOperationGuard;
import com.cloud.dr.cluster.DrVolumeOperationGuard;
import com.cloud.dr.cluster.DrVolumeOperationGuard.CleanupGrant;
import com.cloud.dr.cluster.DrVolumeOperationGuard.Operation;
import com.cloud.dr.dao.DrPlanDao;
import com.cloud.dr.dao.DrReplicaDao;
import com.cloud.dr.dao.DrReplicaDiskDao;
import com.cloud.dr.dao.DrRunDao;
import com.cloud.dr.dao.DrTargetResourceClaimDao;
import com.cloud.dr.dao.DrTestDiskDao;
import com.cloud.dr.dao.DrTestSessionDao;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.Storage.StoragePoolType;
import com.cloud.storage.Volume;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.storage.VolumeVO;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.vm.VirtualMachine;
import com.cloud.storage.dao.VolumeDao;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.user.Account;
import com.cloud.vm.VMInstanceDetailVO;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;

/** Protects disks even when a replica or source disk has no current VM attachment. */
public class DrVolumeOperationPolicy {
    @Inject private DrPlanDao planDao;
    @Inject private DrReplicaDao replicaDao;
    @Inject private DrReplicaDiskDao replicaDiskDao;
    @Inject private DrTestSessionDao testSessionDao;
    @Inject private DrTestDiskDao testDiskDao;
    @Inject private DrTargetResourceClaimDao claimDao;
    @Inject private DrRunDao runDao;
    @Inject private VolumeDao volumeDao;
    @Inject private VolumeDetailsDao volumeDetailsDao;
    @Inject private VMInstanceDao vmDao;
    @Inject private VMInstanceDetailsDao vmDetailsDao;
    @Inject private PrimaryDataStoreDao poolDao;
    @Inject private DrVmSourceAuthorityService sourceAuthority;
    @Inject private DrUserSnapshotCheck snapshotCheck;

    private boolean sourceVolumeProtectionRecorded(long vmId, String key) {
        VMInstanceDetailVO binding = vmDetailsDao.findDetail(vmId, key);
        return binding != null && DrVolumeOperationGuard.SOURCE_PROTECTION_HELD.equals(binding.getValue())
                && volumeDao.findByInstance(vmId).stream()
                        .filter(volume -> volume.getRemoved() == null && volume.getState() == Volume.State.Ready)
                        .allMatch(volume -> {
                            var detail = volumeDetailsDao.findDetail(volume.getId(), key);
                            return detail != null && DrVolumeOperationGuard.SOURCE_PROTECTION_HELD.equals(detail.getValue());
                        });
    }

    public void recordRemoteSource(String planUuid, String sourceVmUuid, boolean release, boolean required) {
        String key;
        try {
            key = DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + UUID.fromString(planUuid).toString();
            UUID.fromString(sourceVmUuid);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new InvalidParameterValueException("DR_SOURCE_VOLUME_IDENTITY_INVALID: plan and source VM UUIDs are required");
        }
        VMInstanceVO vm = vmDao.findByUuidIncludingRemoved(sourceVmUuid);
        if (vm == null || vm.getType() != VirtualMachine.Type.User
                || !release && (vm.getRemoved() != null || vm.getState() == VirtualMachine.State.Destroyed
                        || vm.getState() == VirtualMachine.State.Expunging)) {
            if (!required) {
                return;
            }
            throw new InvalidParameterValueException("DR_SOURCE_VOLUME_IDENTITY_INVALID: source VM is unavailable");
        }
        if (!release && !required && sourceVolumeProtectionRecorded(vm.getId(), key)) {
            return;
        }
        try (var vmLock = DrVmOperationLocks.lockResource(vm.getId())) {
            VMInstanceDetailVO exists = vmDetailsDao.findDetail(vm.getId(), key);
            if (release && exists == null) {
                return;
            }
            if (exists != null && DrVolumeOperationGuard.SOURCE_PROTECTION_RELEASED.equals(exists.getValue())) {
                if (required && !release) {
                    throw new InvalidParameterValueException("DR_SOURCE_VOLUME_ALREADY_RELEASED: this plan cannot acquire source disks again");
                }
                return;
            }
            List<Long> volumeIds = release ? volumeDetailsDao.findDetails(key, DrVolumeOperationGuard.SOURCE_PROTECTION_HELD, false)
                    .stream().map(detail -> detail.getResourceId()).collect(Collectors.toList())
                    : volumeDao.findByInstance(vm.getId()).stream()
                            .filter(volume -> volume.getRemoved() == null && volume.getState() == Volume.State.Ready)
                            .map(VolumeVO::getId).collect(Collectors.toList());
            if (!release && volumeIds.isEmpty()) {
                if (required) {
                    throw new InvalidParameterValueException("DR_SOURCE_VOLUME_IDENTITY_INVALID: source disks must be ready");
                }
                return;
            }
            try (var diskLocks = DrVmOperationLocks.lockResources(List.of(), volumeIds)) {
                Transaction.execute((TransactionCallback<Void>) status -> {
                    String state = release ? DrVolumeOperationGuard.SOURCE_PROTECTION_RELEASED : DrVolumeOperationGuard.SOURCE_PROTECTION_HELD;
                    if (exists == null || !state.equals(exists.getValue())) {
                        vmDetailsDao.addDetail(vm.getId(), key, state, false);
                    }
                    for (long volumeId : volumeIds) {
                        var detail = volumeDetailsDao.findDetail(volumeId, key);
                        if (detail == null || !state.equals(detail.getValue())) {
                            volumeDetailsDao.addDetail(volumeId, key, state, false);
                        }
                    }
                    return null;
                });
            }
        }
    }

    public List<Long> vmIds(long volumeId, Long requestedVmId) {
        VolumeVO volume = volumeDao.findById(volumeId);
        Long currentVmId = volume != null ? volume.getInstanceId() : null;
        if (requestedVmId == null || Objects.equals(requestedVmId, currentVmId)) {
            return currentVmId != null ? List.of(currentVmId) : List.of();
        }
        return currentVmId == null ? List.of(requestedVmId) : List.of(currentVmId, requestedVmId);
    }

    public List<Long> vmVolumeIds(long vmId) {
        return volumeDao.findByInstance(vmId).stream().map(VolumeVO::getId).collect(Collectors.toList());
    }

    public void check(long volumeId, Long requestedVmId, Operation operation, CleanupGrant grant) {
        List<Decision> decisions = decisions(volumeId, requestedVmId);
        if (supportsOrdinarySnapshot(operation) && snapshotSource(volumeId, decisions) != null) {
            return;
        }
        for (Decision decision : decisions) {
            if (!canCleanUp(decision, volumeId, operation, grant)) {
                String planInfo = isRootAdministrator() && decision.planUuid != null ? " plan=" + decision.planUuid : "";
                throw new InvalidParameterValueException("DR_VOLUME_OPERATION_BLOCKED: operation=" + operationKey(operation)
                        + " volume=" + volumeId + planInfo + " reason=" + decision.reason
                        + ". Use the disaster recovery plan to manage storage or release protection.");
            }
        }
    }

    public Map<String, String> restrictions(long volumeId) {
        List<Decision> decisions = decisions(volumeId, null);
        if (decisions.isEmpty()) {
            return Map.of();
        }
        Decision decision = decisions.get(0);
        Map<String, String> reasons = new LinkedHashMap<>();
        boolean ordinarySnapshots = snapshotSource(volumeId, decisions) != null;
        for (Operation operation : Operation.values()) {
            if (!ordinarySnapshots || !supportsOrdinarySnapshot(operation)) {
                reasons.put(operationKey(operation), decision.reason);
            }
        }
        if (isRootAdministrator() && decision.planUuid != null) {
            reasons.put("plan", decision.planUuid);
        }
        return reasons;
    }

    private static boolean supportsOrdinarySnapshot(Operation operation) {
        return operation == Operation.SNAPSHOT || operation == Operation.SNAPSHOT_DELETE || operation == Operation.SNAPSHOT_POLICY;
    }

    private VolumeVO snapshotSource(long volumeId, List<Decision> decisions) {
        if (decisions.size() != 1) {
            return null;
        }
        Decision decision = decisions.get(0);
        if (!"PROTECTED_SOURCE_VOLUME".equals(decision.reason) || decision.plan == null && decision.planUuid == null
                || decision.plan != null && (!DrVmSourceAuthorityService.isAblestackDr(decision.plan)
                    || !DrConstants.AUTHORITY_SIDE_SOURCE.equals(decision.plan.getActiveSide()))) {
            return null;
        }
        VolumeVO volume = volumeDao.findById(volumeId);
        if (volume == null || volume.getPoolId() == null || volume.getInstanceId() == null
                || volume.getState() != Volume.State.Ready) {
            return null;
        }
        var pool = poolDao.findById(volume.getPoolId());
        VMInstanceVO vm = vmDao.findById(volume.getInstanceId());
        return pool != null && pool.getPoolType() == StoragePoolType.RBD && vm != null
                && vm.getState() == VirtualMachine.State.Running && vm.getHypervisorType() == HypervisorType.KVM
                && vm.getHostId() != null ? volume : null;
    }

    public void verifyUserSnapshot(long volumeId, Operation operation, String snapshotName) {
        List<Decision> decisions = decisions(volumeId, null);
        if (decisions.isEmpty() || operation == Operation.SNAPSHOT_DELETE && "".equals(snapshotName)) {
            return;
        }
        VolumeVO volume = snapshotSource(volumeId, decisions);
        if (volume == null) {
            throw new InvalidParameterValueException("DR_USER_SNAPSHOT_STORAGE_UNSUPPORTED: no eligible protected source volume");
        }
        Decision protection = decisions.get(0);
        VMInstanceVO vm = vmDao.findById(volume.getInstanceId());
        DrVmOperationGuard.SourceAuthority authority = protection.plan == null
                ? sourceAuthority.remote(vm.getId(), protection.planUuid)
                : sourceAuthority.withSnapshotCheckpoint(protection.plan, vm.getUuid());
        snapshotCheck.verify(volume, vm, poolDao.findById(volume.getPoolId()), authority, protection.planUuid, operation, snapshotName);
    }

    private List<Decision> decisions(long volumeId, Long requestedVmId) {
        Map<String, Decision> result = new LinkedHashMap<>();
        VolumeVO volume = volumeDao.findById(volumeId);
        if (volume == null || volume.getRemoved() != null) {
            return List.of();
        }

        DrTargetResourceClaimVO claim = claimDao.findActiveByResourceKey("VOLUME:" + volumeId);
        if (claim != null) {
            addLocal(result, targetPlan(claim.getPlanId()), "PROTECTED_REPLICA_VOLUME", null);
        }
        for (DrReplicaDiskVO disk : replicaDiskDao.listByTargetVolumeId(volumeId)) {
            if (disk.getRemoved() == null) {
                DrReplicaVO replica = replicaDao.findById(disk.getReplicaId());
                if (replica != null) {
                    addLocal(result, targetPlan(replica.getPlanId()), "PROTECTED_REPLICA_VOLUME", null);
                }
            }
        }
        for (DrTestDiskVO disk : testDiskDao.listActiveByTargetVolumeId(volumeId)) {
            DrTestSessionVO session = testSessionDao.findById(disk.getSessionId());
            if (session != null && !"CLEANED".equals(session.getState())) {
                addLocal(result, planDao.findById(session.getPlanId()), "ISOLATED_TEST_VOLUME", session);
            }
        }
        for (DrReplicaDiskVO disk : replicaDiskDao.listActiveBySourceVolumeId(volumeId)) {
            DrReplicaVO replica = replicaDao.findById(disk.getReplicaId());
            DrPlanVO plan = replica == null ? null : planDao.findById(replica.getPlanId());
            // Numeric volume IDs are meaningful only to the Cloud that owns that source.
            if (plan != null && plan.getSourceVmId() != null) {
                addLocal(result, plan, "PROTECTED_SOURCE_VOLUME", null);
            }
        }
        addRemote(result, volumeDetailsDao.listDetailsKeyPairs(volumeId));
        for (long vmId : vmIds(volumeId, requestedVmId)) {
            addVmProtection(result, vmId);
        }
        return List.copyOf(result.values());
    }

    private void addVmProtection(Map<String, Decision> result, long vmId) {
        for (DrTestSessionVO session : testSessionDao.listActiveByTargetVmId(vmId)) {
            if (!"CLEANED".equals(session.getState())) {
                addLocal(result, planDao.findById(session.getPlanId()), "ISOLATED_TEST_VOLUME", session);
            }
        }
        for (DrReplicaVO replica : replicaDao.listActiveByTargetVmId(vmId)) {
            addLocal(result, targetPlan(replica.getPlanId()), "PROTECTED_REPLICA_VOLUME", null);
        }
        VMInstanceDetailVO reserved = vmDetailsDao.findDetail(vmId, "dr.plan.id");
        if (reserved != null) {
            try {
                DrPlanVO plan = planDao.findById(Long.parseLong(reserved.getValue()));
                if (plan != null) {
                    addLocal(result, plan, "PROTECTED_REPLICA_VOLUME", null);
                }
            } catch (NumberFormatException invalid) {
                addLocal(result, null, "OWNERSHIP_NEEDS_RECONCILIATION", null);
            }
        }
        for (DrPlanVO plan : sourcePlans(vmId)) {
            addLocal(result, plan, "PROTECTED_SOURCE_VOLUME", null);
        }
        addRemote(result, vmDetailsDao.listDetailsKeyPairs(vmId));
    }

    List<DrPlanVO> sourcePlans(long vmId) {
        Map<Long, DrPlanVO> plans = new LinkedHashMap<>();
        for (DrPlanVO plan : planDao.listActiveBySourceVmId(vmId)) {
            plans.put(plan.getId(), plan);
        }
        VMInstanceVO vm = vmDao.findByIdIncludingRemoved(vmId);
        if (vm != null) {
            for (DrPlanVO plan : planDao.listActiveBySourceExternalRef(vm.getUuid())) {
                if (DrConstants.DIRECTION_KVM_TO_KVM.equals(plan.getDirection()) && plan.getSourceVmId() == null) {
                    plans.putIfAbsent(plan.getId(), plan);
                }
            }
        }
        return List.copyOf(plans.values());
    }

    private DrPlanVO targetPlan(long planId) {
        DrPlanVO plan = planDao.findById(planId);
        return plan != null ? plan : planDao.findByIdIncludingRemoved(planId);
    }

    private void addLocal(Map<String, Decision> result, DrPlanVO plan, String reason, DrTestSessionVO session) {
        if (plan == null) {
            result.putIfAbsent("unknown", new Decision(null, null, "OWNERSHIP_NEEDS_RECONCILIATION", null));
            return;
        }
        if (plan.getRemoved() != null) {
            if (session == null && testSessionDao.findActiveByPlanId(plan.getId()) == null && isReleased(plan)) {
                return;
            }
            result.putIfAbsent(plan.getUuid(), new Decision(null, plan.getUuid(), "REMOVED_PLAN_OWNERSHIP_HELD", null));
            return;
        }
        if (isReleased(plan)) {
            return;
        }
        result.putIfAbsent(plan.getUuid(), new Decision(plan, plan.getUuid(), reason, session));
    }

    boolean isReleased(DrPlanVO plan) {
        if (!DrConstants.PLAN_STATE_UNPROTECTED.equals(plan.getState()) || !DrConstants.ADMIN_STATE_DISABLED.equals(plan.getAdminState())
                || runDao.findActiveByPlanId(plan.getId()) != null || !replicaDao.listActiveByPlanId(plan.getId()).isEmpty()) {
            return false;
        }
        DrRunVO run = runDao.findLatestByPlanId(plan.getId());
        return DrTargetResourceOwnershipService.hasCompletedRelease(run);
    }

    private void addRemote(Map<String, Decision> result, Map<String, String> details) {
        if (details == null) {
            return;
        }
        details.forEach((key, state) -> {
            if (key.startsWith(DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX) && DrVolumeOperationGuard.SOURCE_PROTECTION_HELD.equals(state)) {
                String planUuid = key.substring(DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX.length());
                result.putIfAbsent(planUuid, new Decision(null, planUuid, "PROTECTED_SOURCE_VOLUME", null));
            }
        });
    }

    private boolean canCleanUp(Decision decision, long volumeId, Operation operation, CleanupGrant grant) {
        if (operation != Operation.DESTROY && operation != Operation.EXPUNGE && operation != Operation.DETACH
                || decision.plan == null
                || "PROTECTED_SOURCE_VOLUME".equals(decision.reason)) {
            return false;
        }
        Long runId = grant != null && grant.getPlanId() == decision.plan.getId() ? grant.getRunId() : null;
        VolumeVO volume = runId == null ? volumeDao.findById(volumeId) : null;
        if (volume != null && volume.getInstanceId() != null) {
            long vmId = volume.getInstanceId();
            DrVmOperationGuard.Grant vmGrant = DrVmOperationGuard.grantFor(vmId);
            if (vmGrant != null && vmGrant.getPlanId() == decision.plan.getId()
                    && (vmGrant.permits(vmId, DrVmOperationGuard.Operation.DESTROY)
                            || vmGrant.permits(vmId, DrVmOperationGuard.Operation.EXPUNGE))) {
                runId = vmGrant.getRunId();
            }
        }
        DrRunVO run = runId == null ? null : runDao.findById(runId);
        if (run == null || run.getPlanId() != decision.plan.getId() || run.getCompleted() != null || run.getRemoved() != null) {
            return false;
        }
        if (decision.test != null) {
            return DrConstants.RUN_TYPE_TEST_CLEANUP.equals(run.getRunType()) && Objects.equals(runId, decision.test.getCleanupRunId());
        }
        return DrConstants.RUN_TYPE_RELEASE.equals(run.getRunType())
                && !DrConstants.AUTHORITY_SIDE_TARGET.equals(decision.plan.getActiveSide());
    }

    private static String operationKey(Operation operation) {
        return operation.name().toLowerCase(Locale.ROOT);
    }

    private static boolean isRootAdministrator() {
        CallContext context = CallContext.current();
        Account account = context == null ? null : context.getCallingAccount();
        return account != null && account.getType() == Account.Type.ADMIN;
    }

    private static final class Decision {
        private final DrPlanVO plan;
        private final String planUuid;
        private final String reason;
        private final DrTestSessionVO test;

        private Decision(DrPlanVO plan, String planUuid, String reason, DrTestSessionVO test) {
            this.plan = plan;
            this.planUuid = planUuid;
            this.reason = reason;
            this.test = test;
        }

    }
}
