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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import javax.inject.Inject;

import org.apache.cloudstack.context.CallContext;

import com.cloud.dr.cluster.DrVmOperationGuard;
import com.cloud.dr.cluster.DrVolumeOperationGuard;
import com.cloud.dr.cluster.DrVmOperationGuard.Grant;
import com.cloud.dr.cluster.DrVmOperationGuard.Operation;
import com.cloud.dr.cluster.DrVmOperationGuard.SourceAuthority;
import com.cloud.dr.dao.DrCutoverSessionDao;
import com.cloud.dr.dao.DrPlanDao;
import com.cloud.dr.dao.DrReplicaDao;
import com.cloud.dr.dao.DrRunDao;
import com.cloud.dr.dao.DrTargetResourceClaimDao;
import com.cloud.dr.dao.DrTestSessionDao;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.user.Account;
import com.cloud.vm.VMInstanceDetailVO;
import com.cloud.vm.VirtualMachine.State;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;

/** Uses local durable ownership and authority for ordinary VM operations. */
public class DrVmOperationPolicy {
    @Inject private DrPlanDao planDao;
    @Inject private DrReplicaDao replicaDao;
    @Inject private DrTestSessionDao testSessionDao;
    @Inject private DrTargetResourceClaimDao claimDao;
    @Inject private DrRunDao runDao;
    @Inject private DrCutoverSessionDao cutoverSessionDao;
    @Inject private VMInstanceDetailsDao detailsDao;
    @Inject private DrVolumeOperationPolicy volumePolicy;
    @Inject private DrVmSourceAuthorityService sourceAuthorityService;
    @Inject private DrCurrentAuthorityResolver authorityResolver;
    @Inject private VMInstanceDao vmDao;

    DrVmOperationGuard.RunnableScope targetGrant(DrPlanVO plan, long runId, long vmId,
            Operation operation, Operation... additionalOperations) {
        if (plan == null) {
            throw new InvalidParameterValueException("DR_VM_OPERATION_BLOCKED: DR plan is unavailable");
        }
        if (DrVmSourceAuthorityService.isAblestackDr(plan)) {
            return DrVmOperationGuard.internalAtGeneration(plan.getId(), runId, vmId,
                    authorityResolver.resolve(plan).getAuthoritySequence(), operation, additionalOperations);
        }
        return DrVmOperationGuard.internal(plan.getId(), runId, vmId, operation, additionalOperations);
    }

    public void check(long vmId, Operation operation, Grant grant) {
        if (isPowerOperation(operation) || isDestructiveOperation(operation) || snapshotOperation(operation) || operation == Operation.MIGRATE || operation == Operation.CHANGE_OFFERING) {
            for (SourceProtection source : sourceProtections(vmId)) {
                String reason = sourceReason(source, vmId, operation, grant);
                if (reason != null) {
                    throw blocked(vmId, operation, source.plan, reason);
                }
            }
        }
        Decision decision = evaluateTarget(vmId);
        String reason = targetReason(vmId, decision, operation);
        if (reason == null) {
            return;
        }
        if (grant != null && (decision.test != null
                ? allowsTestOperation(decision.plan, decision.test, vmId, operation, grant)
                : decision.replicaOwned && allowsReplicaOperation(decision.plan, vmId, operation, grant))) {
            return;
        }
        throw blocked(vmId, operation, decision.plan, reason);
    }

    public Map<String, String> ordinaryRestrictions(long vmId) {
        List<SourceProtection> sources = sourceProtections(vmId);
        Decision target = evaluateTarget(vmId);
        Map<String, String> restrictions = new LinkedHashMap<>();
        for (Operation operation : Operation.values()) {
            String reason = targetReason(vmId, target, operation);
            if (reason != null) {
                restrictions.put(operation.name().toLowerCase(Locale.ROOT), reason);
            }
        }
        if (target.allowsOperatingPower && DrVmSourceAuthorityService.isAblestackDr(target.plan)) {
            restrictions.put("migrate_storage", target.reason);
        }
        for (SourceProtection source : sources) {
            restrictions.putIfAbsent("migrate_storage", "PROTECTED_SOURCE_STORAGE");
            for (Operation operation : List.of(Operation.DESTROY, Operation.EXPUNGE, Operation.RESTORE)) {
                restrictions.putIfAbsent(operation.name().toLowerCase(Locale.ROOT), "PROTECTED_SOURCE_VM");
            }
            for (Operation operation : List.of(Operation.SNAPSHOT_DISK, Operation.SNAPSHOT_MEMORY,
                    Operation.SNAPSHOT_DELETE, Operation.SNAPSHOT_REVERT)) {
                restrictions.putIfAbsent(operation.name().toLowerCase(Locale.ROOT), "PROTECTED_SOURCE_VM_SNAPSHOT");
            }
            SourceAuthority sourceAuthority = readSourceAuthority(source, vmId, true);
            String offeringReason = sourceAuthorityReason(sourceAuthority, vmId, Operation.CHANGE_OFFERING, null);
            if (offeringReason != null) {
                restrictions.putIfAbsent("change_offering", offeringReason);
            }
            String powerReason = sourceAuthorityReason(sourceAuthority, vmId, Operation.START, null);
            if (powerReason != null) {
                restrictions.putIfAbsent("migrate", powerReason);
                for (Operation operation : List.of(Operation.START, Operation.STOP, Operation.REBOOT)) {
                    restrictions.putIfAbsent(operation.name().toLowerCase(Locale.ROOT), powerReason);
                }
            }
        }
        return restrictions;
    }

    public Map<String, String> snapshotRestrictions(long vmId) {
        Decision target = evaluateTarget(vmId);
        String reason = target.reasonFor(Operation.SNAPSHOT_DISK);
        if (reason == null && !sourceProtections(vmId).isEmpty()) {
            reason = "PROTECTED_SOURCE_VM_SNAPSHOT";
        }
        return reason == null ? Map.of() : Map.of("snapshot_disk", reason, "snapshot_memory", reason,
                "snapshot_delete", reason, "snapshot_revert", reason);
    }

    static final class SourceProtection {
        final String planUuid;
        final DrPlanVO plan;

        private SourceProtection(String planUuid, DrPlanVO plan) {
            this.planUuid = planUuid;
            this.plan = plan;
        }
    }

    List<SourceProtection> sourceProtections(long vmId) {
        Map<String, SourceProtection> sources = new LinkedHashMap<>();
        for (DrPlanVO plan : volumePolicy.sourcePlans(vmId)) {
            if (DrVmSourceAuthorityService.isAblestackDr(plan) && !volumePolicy.isReleased(plan)) {
                sources.put(plan.getUuid(), new SourceProtection(plan.getUuid(), plan));
            }
        }
        Map<String, String> details = detailsDao.listDetailsKeyPairs(vmId);
        if (details != null) {
            details.forEach((key, value) -> {
                if (DrVolumeOperationGuard.isSourceProtectionDetail(key)
                        && DrVolumeOperationGuard.SOURCE_PROTECTION_HELD.equals(value)) {
                    String planUuid = key.substring(DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX.length());
                    sources.putIfAbsent(planUuid, new SourceProtection(planUuid, null));
                }
            });
        }
        return new ArrayList<>(sources.values());
    }

    private String sourceReason(SourceProtection source, long vmId, Operation operation, Grant grant) {
        if (isDestructiveOperation(operation)) {
            return "PROTECTED_SOURCE_VM";
        }
        if (snapshotOperation(operation)) {
            return "PROTECTED_SOURCE_VM_SNAPSHOT";
        }
        return sourceAuthorityReason(readSourceAuthority(source, vmId, operation == Operation.CHANGE_OFFERING),
                vmId, operation, grant);
    }

    private SourceAuthority readSourceAuthority(SourceProtection source, long vmId, boolean includeCheckpoint) {
        if (source.plan == null) {
            return sourceAuthorityService.remote(vmId, source.planUuid);
        }
        return includeCheckpoint ? sourceAuthorityService.withSnapshotCheckpoint(source.plan, source.plan.getSourceExternalRef())
                : sourceAuthorityService.local(source.plan, source.plan.getSourceExternalRef());
    }

    private String sourceAuthorityReason(SourceAuthority authority, long vmId, Operation operation, Grant grant) {
        if (authority == null || authority.getGeneration() == null) {
            return "SOURCE_AUTHORITY_UNVERIFIED";
        }
        if (grant != null && grant.permits(vmId, operation)
                && authority.permits(grant.getSourcePlanUuid(), authority.getVmUuid(), grant.getSourceRunUuid(),
                        grant.getAuthorityGeneration(), operation)) {
            return null;
        }
        if (authority.getRunUuid() != null) {
            return "OPERATION_IN_PROGRESS";
        }
        if (DrConstants.AUTHORITY_SIDE_TARGET.equals(authority.getSide())) {
            return "PROTECTED_SOURCE_STANDBY";
        }
        if (!authority.isConfirmed() || !DrConstants.AUTHORITY_SIDE_SOURCE.equals(authority.getSide())) {
            return "SOURCE_AUTHORITY_UNVERIFIED";
        }
        if (operation == Operation.CHANGE_OFFERING) {
            return authority.getCheckpointRef() == null ? "PROTECTED_COMPUTE_CHECKPOINT_REQUIRED" : stoppedReason(vmId);
        }
        return null;
    }

    DrPlanVO protectedTargetPlan(long vmId) {
        return evaluateTarget(vmId).plan;
    }

    private String stoppedReason(long vmId) {
        var vm = vmDao.findById(vmId);
        return vm != null && vm.getRemoved() == null && vm.getState() == State.Stopped
                ? null : "PROTECTED_COMPUTE_REQUIRES_STOP";
    }

    private String targetReason(long vmId, Decision target, Operation operation) {
        if (operation == Operation.CHANGE_OFFERING && target.allowsOperatingPower
                && DrVmSourceAuthorityService.isAblestackDr(target.plan)) {
            var authority = authorityResolver.resolve(target.plan);
            DrCutoverSessionVO cutover = authority.getCurrentCutoverSession();
            DrRunVO run = cutover != null ? runDao.findById(cutover.getRunId()) : null;
            if (run == null || !DrRunTargetCompute.request(run.getRequestJson()).has(DrProtectedComputeChange.SOURCE_SPEC)) {
                return "PROTECTED_TARGET_SPEC_UNVERIFIED";
            }
            return stoppedReason(vmId);
        }
        return target.reasonFor(operation);
    }

    private static boolean snapshotOperation(Operation operation) {
        return operation == Operation.SNAPSHOT_DISK || operation == Operation.SNAPSHOT_MEMORY
                || operation == Operation.SNAPSHOT_DELETE || operation == Operation.SNAPSHOT_REVERT;
    }

    private static boolean isPowerOperation(Operation operation) {
        return operation == Operation.START || operation == Operation.STOP || operation == Operation.REBOOT;
    }

    private static boolean isDestructiveOperation(Operation operation) {
        return operation == Operation.DESTROY || operation == Operation.EXPUNGE || operation == Operation.RESTORE;
    }

    private Decision evaluateTarget(long vmId) {
        DrTargetResourceClaimVO claim = claimDao.findActiveByResourceKey("VM:" + vmId);
        List<DrReplicaVO> replicas = replicaDao.listActiveByTargetVmId(vmId);
        List<DrTestSessionVO> tests = testSessionDao.listActiveByTargetVmId(vmId);
        if (replicas.size() > 1 || tests.size() > 1
                || !tests.isEmpty() && (claim != null || !replicas.isEmpty())) {
            return Decision.restricted(null, "INCONSISTENT_OWNERSHIP");
        }
        DrReplicaVO replica = replicas.isEmpty() ? null : replicas.get(0);
        if (claim != null && replica != null && (claim.getPlanId() != replica.getPlanId() || claim.getReplicaId() != replica.getId())) {
            return Decision.restricted(null, "INCONSISTENT_OWNERSHIP");
        }
        if (!tests.isEmpty()) {
            DrTestSessionVO test = tests.get(0);
            return new Decision(planDao.findById(test.getPlanId()), test, false, false, "ISOLATED_TEST_VM");
        }
        if (claim == null && replica == null) {
            return evaluateMaterializingVm(vmId);
        }
        long planId = claim != null ? claim.getPlanId() : replica.getPlanId();
        DrPlanVO plan = planDao.findById(planId);
        if (plan == null || plan.getRemoved() != null) {
            DrPlanVO archived = plan == null ? planDao.findByIdIncludingRemoved(planId) : plan;
            if (archived == null || archived.getRemoved() == null) {
                return Decision.restricted(null, "OWNERSHIP_NEEDS_RECONCILIATION");
            }
            // Force unregister preserves ownership. Only a completed release with
            // no live replica, test or run can make an archived claim harmless.
            if (replica == null && testSessionDao.findActiveByPlanId(planId) == null && volumePolicy.isReleased(archived)) {
                return Decision.UNRESTRICTED;
            }
            return Decision.restricted(null, "REMOVED_PLAN_OWNERSHIP_HELD");
        }
        DrRunVO currentRun = runDao.findActiveByPlanId(plan.getId());
        if (currentRun == null && protectionReleased(plan, claim, replica)) {
            return Decision.UNRESTRICTED;
        }
        if (currentRun != null) {
            return new Decision(plan, null, true, false, "OPERATION_IN_PROGRESS");
        }
        if (replica != null && DrConstants.AUTHORITY_SIDE_TARGET.equals(plan.getActiveSide())) {
            if (DrVmSourceAuthorityService.isAblestackDr(plan)) {
                DrCurrentAuthorityProjection authority = authorityResolver.resolve(plan);
                if (!authority.isConsistent() || authority.getAuthoritySequence() == null || authority.getTransitionRunUuid() != null
                        || !DrConstants.AUTHORITY_SIDE_TARGET.equals(authority.getAuthoritySide())) {
                    return new Decision(plan, null, true, false, "TARGET_AUTHORITY_UNVERIFIED");
                }
            }
            return new Decision(plan, null, true, true, "FAILBACK_RESOURCES_PROTECTED");
        }
        return new Decision(plan, null, true, false, "PROTECTED_STANDBY");
    }

    private boolean protectionReleased(DrPlanVO plan, DrTargetResourceClaimVO claim, DrReplicaVO replica) {
        if (!DrConstants.PLAN_STATE_UNPROTECTED.equals(plan.getState())
                || !DrConstants.ADMIN_STATE_DISABLED.equals(plan.getAdminState())) {
            return false;
        }
        if (claim == null) {
            return true;
        }
        if (replica != null) {
            return false;
        }
        // Older releases could remove the replica but leave the claim unchanged.
        DrRunVO latest = runDao.findLatestByPlanId(plan.getId());
        return DrTargetResourceOwnershipService.hasCompletedRelease(latest);
    }

    private Decision evaluateMaterializingVm(long vmId) {
        VMInstanceDetailVO detail = detailsDao.findDetail(vmId, "dr.plan.id");
        if (detail == null) {
            return Decision.UNRESTRICTED;
        }
        // Reserved deployment details exist before the replica or test-session row is linked.
        DrPlanVO plan;
        try {
            plan = planDao.findById(Long.parseLong(detail.getValue()));
        } catch (NumberFormatException invalid) {
            return Decision.restricted(null, "OWNERSHIP_NEEDS_RECONCILIATION");
        }
        if (plan == null || plan.getRemoved() != null || DrConstants.PLAN_STATE_UNPROTECTED.equals(plan.getState())) {
            return Decision.UNRESTRICTED;
        }
        return Decision.restricted(plan, "MATERIALIZING_TARGET");
    }

    private static final class Decision {
        private static final Decision UNRESTRICTED = restricted(null, null);
        private final DrPlanVO plan;
        private final DrTestSessionVO test;
        private final boolean replicaOwned;
        private final boolean allowsOperatingPower;
        private final String reason;

        private Decision(DrPlanVO plan, DrTestSessionVO test, boolean replicaOwned, boolean allowsOperatingPower, String reason) {
            this.plan = plan;
            this.test = test;
            this.replicaOwned = replicaOwned;
            this.allowsOperatingPower = allowsOperatingPower;
            this.reason = reason;
        }

        private static Decision restricted(DrPlanVO plan, String reason) {
            return new Decision(plan, null, false, false, reason);
        }

        private String reasonFor(Operation operation) {
            if (allowsOperatingPower && isPowerOperation(operation)) {
                return null;
            }
            return reason;
        }
    }

    private boolean allowsTestOperation(DrPlanVO plan, DrTestSessionVO test, long vmId,
            Operation operation, Grant grant) {
        DrRunVO run = authorizedRun(plan, vmId, operation, grant);
        if (run == null || run.getCompleted() != null) {
            return false;
        }
        if (DrConstants.RUN_TYPE_TEST_FAILOVER.equals(run.getRunType()) && run.getId() == test.getRunId()) {
            return operation == Operation.START || operation == Operation.CHANGE_NIC
                    || (operation == Operation.CHANGE_OFFERING && DrTestSessionState.CLOUD_VM_CREATING.equals(test.getState())
                    && DrRunTargetCompute.fromRun(run) != null);
        }
        return DrConstants.RUN_TYPE_TEST_CLEANUP.equals(run.getRunType())
                && Objects.equals(run.getId(), test.getCleanupRunId()) && isCleanupOperation(operation);
    }

    private boolean allowsReplicaOperation(DrPlanVO plan, long vmId, Operation operation, Grant grant) {
        DrRunVO run = authorizedRun(plan, vmId, operation, grant);
        if (run == null) {
            return false;
        }
        if (DrConstants.RUN_TYPE_RELEASE.equals(run.getRunType())) {
            return run.getCompleted() == null && !DrConstants.AUTHORITY_SIDE_TARGET.equals(plan.getActiveSide())
                    && isCleanupOperation(operation);
        }
        if (DrConstants.RUN_TYPE_FAILOVER.equals(run.getRunType())) {
            if (run.getCompleted() == null) {
                if (operation == Operation.START) {
                    return true;
                }
                if (operation == Operation.CHANGE_OFFERING && DrConstants.AUTHORITY_SIDE_SOURCE.equals(plan.getActiveSide())
                        && DrRunTargetCompute.fromRun(run) != null) {
                    return true;
                }
            }
            DrCutoverSessionVO cutover = cutoverSessionDao.findActiveByRunId(run.getId());
            return cutover != null && cutover.getPlanId() == plan.getId()
                    && (operation == Operation.STOP && "ABORTING".equals(cutover.getState())
                            || operation == Operation.START && "COMMITTED".equals(cutover.getCommitState())
                            && cutover.getAuthorityEndedAt() == null
                            && DrConstants.AUTHORITY_SIDE_TARGET.equals(plan.getActiveSide()));
        }
        return DrConstants.RUN_TYPE_FAILBACK.equals(run.getRunType()) && run.getCompleted() == null
                && (operation == Operation.START || operation == Operation.STOP);
    }

    private DrRunVO authorizedRun(DrPlanVO plan, long vmId, Operation operation, Grant grant) {
        if (plan == null || plan.getRemoved() != null || grant == null
                || grant.getPlanId() != plan.getId() || !grant.permits(vmId, operation)) {
            return null;
        }
        if (DrVmSourceAuthorityService.isAblestackDr(plan) && (!grant.isGenerationScoped()
                || !Objects.equals(grant.getAuthorityGeneration(), authorityResolver.resolve(plan).getAuthoritySequence()))) {
            return null;
        }
        DrRunVO run = runDao.findById(grant.getRunId());
        return run != null && run.getRemoved() == null && run.getPlanId() == plan.getId() ? run : null;
    }

    private boolean isCleanupOperation(Operation operation) {
        return operation == Operation.STOP || operation == Operation.DESTROY || operation == Operation.EXPUNGE;
    }

    private InvalidParameterValueException blocked(long vmId, Operation operation, DrPlanVO plan, String reason) {
        CallContext context = CallContext.current();
        Account account = context != null ? context.getCallingAccount() : null;
        String planRef = plan != null && account != null && account.getType() == Account.Type.ADMIN
                ? " plan=" + plan.getUuid() : "";
        return new InvalidParameterValueException("DR_VM_OPERATION_BLOCKED: operation="
                + operation.name().toLowerCase(Locale.ROOT) + " vm=" + vmId + planRef + " reason=" + reason
                + ". Use the disaster recovery plan to manage this VM or release protection.");
    }
}
