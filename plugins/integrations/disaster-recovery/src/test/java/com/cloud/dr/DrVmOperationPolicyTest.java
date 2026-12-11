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

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.cloudstack.context.CallContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.springframework.test.util.ReflectionTestUtils;

import com.cloud.dr.cluster.DrVmOperationGuard;
import com.cloud.dr.cluster.DrVolumeOperationGuard;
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
import com.cloud.user.User;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine.State;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.VmWork;
import com.cloud.vm.VmWorkSerializer;
import com.cloud.vm.dao.VMInstanceDetailsDao;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@RunWith(MockitoJUnitRunner.class)
public class DrVmOperationPolicyTest {
    private static final long VM_ID = 61L;
    private static final long PLAN_ID = 7L;
    private static final long RUN_ID = 58L;
    private static final String PLAN_UUID = "b2cf8ed9-386d-4d37-91d1-db51209bcd05";

    @Mock private DrPlanDao planDao;
    @Mock private DrReplicaDao replicaDao;
    @Mock private DrTestSessionDao testSessionDao;
    @Mock private DrTargetResourceClaimDao claimDao;
    @Mock private DrRunDao runDao;
    @Mock private DrCutoverSessionDao cutoverSessionDao;
    @Mock private VMInstanceDetailsDao detailsDao;
    @Mock private DrVolumeOperationPolicy volumePolicy;
    @Mock private DrVmSourceAuthorityService sourceAuthorityService;
    @Mock private VMInstanceDao vmDao;
    @Mock private DrCurrentAuthorityResolver authorityResolver;
    @InjectMocks private DrVmOperationPolicy policy;

    @Before
    public void setUp() {
        User user = mock(User.class);
        Account account = mock(Account.class);
        lenient().when(account.getType()).thenReturn(Account.Type.NORMAL);
        CallContext.register(user, account);
    }

    @After
    public void after() {
        CallContext.unregister();
    }

    @Test
    public void standbyAndPausedTargetAreBlockedAcrossOrdinaryVmChanges() {
        DrPlanVO plan = replicaPlan(DrConstants.AUTHORITY_SIDE_SOURCE);
        for (String state : List.of(DrConstants.PLAN_STATE_READY, DrConstants.PLAN_STATE_PAUSED)) {
            plan.setState(state);
            for (Operation operation : Operation.values()) {
                assertDenied(operation, "PROTECTED_STANDBY");
            }
            assertEquals(Operation.values().length, policy.ordinaryRestrictions(VM_ID).size());
        }
    }

    @Test
    public void operatingTargetMayUsePowerUntilNewRunIsAdmitted() {
        replicaPlan(DrConstants.AUTHORITY_SIDE_TARGET);
        for (Operation operation : List.of(Operation.START, Operation.STOP, Operation.REBOOT)) {
            policy.check(VM_ID, operation, null);
        }
        assertDenied(Operation.DESTROY, "FAILBACK_RESOURCES_PROTECTED");
        assertEquals("FAILBACK_RESOURCES_PROTECTED", policy.ordinaryRestrictions(VM_ID).get("migrate_storage"));
        when(runDao.findActiveByPlanId(PLAN_ID)).thenReturn(new DrRunVO(PLAN_ID, DrConstants.RUN_TYPE_FAILBACK));
        assertDenied(Operation.STOP, "OPERATION_IN_PROGRESS");
        assertEquals("OPERATION_IN_PROGRESS", policy.ordinaryRestrictions(VM_ID).get("start"));
    }

    @Test
    public void explicitlyReleasedOrUnprotectedVmKeepsGeneralOperations() {
        policy.check(VM_ID, Operation.DESTROY, null);
        assertTrue(policy.ordinaryRestrictions(VM_ID).isEmpty());
        DrPlanVO plan = replicaPlan(DrConstants.AUTHORITY_SIDE_TARGET);
        plan.setState(DrConstants.PLAN_STATE_UNPROTECTED);
        plan.setAdminState(DrConstants.ADMIN_STATE_DISABLED);
        policy.check(VM_ID, Operation.CHANGE_OFFERING, null);
        assertTrue(policy.ordinaryRestrictions(VM_ID).isEmpty());
    }

    @Test
    public void completedReleaseSupportsOldRowsAfterTheReplicaWasRemoved() {
        DrPlanVO plan = plan(DrConstants.AUTHORITY_SIDE_TARGET);
        plan.setState(DrConstants.PLAN_STATE_UNPROTECTED);
        plan.setAdminState(DrConstants.ADMIN_STATE_DISABLED);
        DrTargetResourceClaimVO claim = new DrTargetResourceClaimVO(PLAN_ID, 4L, null, null, "VM", VM_ID, null,
                null, 1L, "VM:" + VM_ID, "target");
        when(claimDao.findActiveByResourceKey("VM:" + VM_ID)).thenReturn(claim);
        DrRunVO release = new DrRunVO(PLAN_ID, DrConstants.RUN_TYPE_RELEASE);
        when(runDao.findLatestByPlanId(PLAN_ID)).thenReturn(release);
        assertDenied(Operation.START, "PROTECTED_STANDBY");
        release.setCompleted(new Date());
        release.setState(DrConstants.RUN_STATE_SUCCEEDED);
        policy.check(VM_ID, Operation.START, null);
        assertTrue(policy.ordinaryRestrictions(VM_ID).isEmpty());
    }

    @Test
    public void activeClaimFailsClosedEvenWhenReplicaProjectionIsMissing() {
        DrTargetResourceClaimVO claim = mock(DrTargetResourceClaimVO.class);
        when(claim.getPlanId()).thenReturn(PLAN_ID);
        when(claimDao.findActiveByResourceKey("VM:" + VM_ID)).thenReturn(claim);

        assertDenied(Operation.START, "OWNERSHIP_NEEDS_RECONCILIATION");
    }

    @Test
    public void removedPlanRetainsOwnershipUntilReleaseIsVerified() {
        DrPlanVO archived = new DrPlanVO("Archived plan", 1L, 2L, DrConstants.DIRECTION_KVM_TO_KVM);
        archived.markRemoved();
        when(planDao.findByIdIncludingRemoved(PLAN_ID)).thenReturn(archived);
        DrTargetResourceClaimVO claim = new DrTargetResourceClaimVO(PLAN_ID, 4L, null, null, "VM", VM_ID, null,
                null, 1L, "VM:" + VM_ID, "target");
        when(claimDao.findActiveByResourceKey("VM:" + VM_ID)).thenReturn(claim);

        assertDenied(Operation.START, "REMOVED_PLAN_OWNERSHIP_HELD");
        assertEquals("REMOVED_PLAN_OWNERSHIP_HELD", policy.ordinaryRestrictions(VM_ID).get("start"));

        when(volumePolicy.isReleased(archived)).thenReturn(true);
        assertTrue(policy.ordinaryRestrictions(VM_ID).isEmpty());
        policy.check(VM_ID, Operation.START, null);

        when(testSessionDao.findActiveByPlanId(PLAN_ID))
                .thenReturn(new DrTestSessionVO(PLAN_ID, RUN_ID, DrTestSessionState.ACTIVE));
        assertDenied(Operation.START, "REMOVED_PLAN_OWNERSHIP_HELD");
    }

    @Test
    public void testGrantRequiresTheExactRunVmAndOperationAfterQueueSerialization() {
        plan(DrConstants.AUTHORITY_SIDE_SOURCE);
        when(testSessionDao.listActiveByTargetVmId(VM_ID)).thenReturn(List.of(new DrTestSessionVO(PLAN_ID, RUN_ID, DrTestSessionState.ACTIVE)));
        DrRunVO run = mock(DrRunVO.class);
        when(run.getPlanId()).thenReturn(PLAN_ID);
        when(run.getId()).thenReturn(RUN_ID);
        when(run.getRunType()).thenReturn(DrConstants.RUN_TYPE_TEST_FAILOVER);
        when(runDao.findById(RUN_ID)).thenReturn(run);

        assertDenied(Operation.STOP, "ISOLATED_TEST_VM");
        VmWork work;
        try (var scope = DrVmOperationGuard.internalAtGeneration(PLAN_ID, RUN_ID, VM_ID, 7L, Operation.START)) {
            assertNull(DrVmOperationGuard.grantFor(VM_ID + 1L));
            work = VmWorkSerializer.deserialize(VmWork.class, VmWorkSerializer.serialize(new VmWork(1L, 1L, VM_ID, "test")));
        }
        assertNull(DrVmOperationGuard.grantFor(VM_ID));
        assertFalse(work.getDrVmGrant().permits(VM_ID, Operation.STOP));
        policy.check(VM_ID, Operation.START, work.getDrVmGrant());

        when(run.getCompleted()).thenReturn(new Date());
        try {
            policy.check(VM_ID, Operation.START, work.getDrVmGrant());
            fail("Completed test run must not authorize queued work");
        } catch (InvalidParameterValueException expected) {
            assertTrue(expected.getMessage().contains("ISOLATED_TEST_VM"));
        }
    }

    @Test
    public void releaseGrantRequiresMatchingRunAndSourceAuthority() {
        DrPlanVO plan = replicaPlan(DrConstants.AUTHORITY_SIDE_SOURCE);
        DrRunVO release = new DrRunVO(PLAN_ID, DrConstants.RUN_TYPE_RELEASE);
        when(runDao.findById(RUN_ID)).thenReturn(release);
        try (var scope = DrVmOperationGuard.internalAtGeneration(PLAN_ID, RUN_ID, VM_ID, 7L, Operation.DESTROY)) {
            policy.check(VM_ID, Operation.DESTROY, DrVmOperationGuard.grantFor(VM_ID));
            plan.setActiveSide(DrConstants.AUTHORITY_SIDE_TARGET);
            try {
                policy.check(VM_ID, Operation.DESTROY, DrVmOperationGuard.grantFor(VM_ID));
                fail("Release must preserve the operating target");
            } catch (InvalidParameterValueException expected) {
                assertTrue(expected.getMessage().contains("FAILBACK_RESOURCES_PROTECTED"));
            }
        }
    }

    @Test
    public void remoteProtectedSourceBlocksDestructiveLifecycleUntilRelease() {
        String protectionKey = DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + PLAN_UUID;
        when(detailsDao.listDetailsKeyPairs(VM_ID)).thenReturn(
                Map.of(protectionKey, DrVolumeOperationGuard.SOURCE_PROTECTION_HELD));
        assertDenied(Operation.DESTROY, "PROTECTED_SOURCE_VM");
        assertDenied(Operation.EXPUNGE, "PROTECTED_SOURCE_VM");
        assertDenied(Operation.RESTORE, "PROTECTED_SOURCE_VM");
        assertEquals("PROTECTED_SOURCE_VM", policy.ordinaryRestrictions(VM_ID).get("restore"));

        when(detailsDao.listDetailsKeyPairs(VM_ID)).thenReturn(
                Map.of(protectionKey, DrVolumeOperationGuard.SOURCE_PROTECTION_RELEASED));
        policy.check(VM_ID, Operation.DESTROY, null);
        assertTrue(policy.ordinaryRestrictions(VM_ID).isEmpty());
    }

    @Test
    public void releasedLocalPlanCannotOverrideAnotherSourceProtection() {
        DrPlanVO released = new DrPlanVO("Released plan", 1L, 2L, DrConstants.DIRECTION_KVM_TO_KVM);
        DrPlanVO protectedPlan = new DrPlanVO("Protected plan", 1L, 3L, DrConstants.DIRECTION_KVM_TO_KVM);
        released.setEngineType(DrConstants.ENGINE_TYPE_FTCTL_DR);
        protectedPlan.setEngineType(DrConstants.ENGINE_TYPE_FTCTL_DR);
        when(volumePolicy.sourcePlans(VM_ID)).thenReturn(List.of(released, protectedPlan));
        when(volumePolicy.isReleased(released)).thenReturn(true);
        assertDenied(Operation.DESTROY, "PROTECTED_SOURCE_VM");

        when(volumePolicy.isReleased(protectedPlan)).thenReturn(true);
        policy.check(VM_ID, Operation.DESTROY, null);
    }

    @Test
    public void remoteSourcePowerRequiresFreshSourceAuthorityAndNeverUsesVolumeMarkerAsProof() {
        when(detailsDao.listDetailsKeyPairs(VM_ID)).thenReturn(Map.of(
                DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + PLAN_UUID, DrVolumeOperationGuard.SOURCE_PROTECTION_HELD));
        assertDenied(Operation.START, "SOURCE_AUTHORITY_UNVERIFIED");

        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "SOURCE", 3L, true, null, Set.of()));
        policy.check(VM_ID, Operation.START, null);
        policy.check(VM_ID, Operation.STOP, null);
        policy.check(VM_ID, Operation.REBOOT, null);
        assertDenied(Operation.DESTROY, "PROTECTED_SOURCE_VM");

        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "TARGET", 4L, false, null, Set.of()));
        assertDenied(Operation.START, "PROTECTED_SOURCE_STANDBY");
        assertEquals("PROTECTED_SOURCE_STANDBY", policy.ordinaryRestrictions(VM_ID).get("start"));
    }

    @Test
    public void sourceLiveMigrationRequiresWriteAuthorityAndKeepsStorageMigrationRestricted() {
        when(detailsDao.listDetailsKeyPairs(VM_ID)).thenReturn(Map.of(
                DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + PLAN_UUID,
                DrVolumeOperationGuard.SOURCE_PROTECTION_HELD));
        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "SOURCE", 3L, true, null, Set.of()));
        policy.check(VM_ID, Operation.MIGRATE, null);
        assertEquals("PROTECTED_SOURCE_STORAGE", policy.ordinaryRestrictions(VM_ID).get("migrate_storage"));
        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "SOURCE", 4L, false, "failover", Set.of()));
        assertEquals("OPERATION_IN_PROGRESS", policy.ordinaryRestrictions(VM_ID).get("migrate"));
        assertThrows(InvalidParameterValueException.class, () -> policy.check(VM_ID, Operation.MIGRATE, null));
    }

    @Test
    public void sourceOfferingChangeRequiresStoppedVmAndAnAcknowledgedCheckpoint() {
        when(detailsDao.listDetailsKeyPairs(VM_ID)).thenReturn(Map.of(
                DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + PLAN_UUID, DrVolumeOperationGuard.SOURCE_PROTECTION_HELD));
        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "SOURCE", 3L, true, null, Set.of()));
        assertDenied(Operation.CHANGE_OFFERING, "PROTECTED_COMPUTE_CHECKPOINT_REQUIRED");

        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "SOURCE", 3L, true, null, Set.of(), "ftctl:plan:run:12"));
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vmDao.findById(VM_ID)).thenReturn(vm);
        when(vm.getState()).thenReturn(State.Running, State.Stopped);
        assertDenied(Operation.CHANGE_OFFERING, "PROTECTED_COMPUTE_REQUIRES_STOP");
        policy.check(VM_ID, Operation.CHANGE_OFFERING, null);
        assertEquals("PROTECTED_SOURCE_STORAGE", policy.ordinaryRestrictions(VM_ID).get("migrate_storage"));
    }

    @Test
    public void sourceRunGrantIsRecheckedAfterSerializationAndCannotCrossGeneration() {
        when(detailsDao.listDetailsKeyPairs(VM_ID)).thenReturn(Map.of(
                DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + PLAN_UUID, DrVolumeOperationGuard.SOURCE_PROTECTION_HELD));
        SourceAuthority transition = new SourceAuthority(PLAN_UUID, "vm", "TARGET", 3L, false, "failback", Set.of(Operation.START));
        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID)).thenReturn(transition);
        assertDenied(Operation.START, "OPERATION_IN_PROGRESS");

        VmWork work;
        try (var scope = DrVmOperationGuard.sourceInternal(VM_ID, transition, Operation.START)) {
            work = VmWorkSerializer.deserialize(VmWork.class, VmWorkSerializer.serialize(new VmWork(1L, 1L, VM_ID, "test")));
        }
        policy.check(VM_ID, Operation.START, work.getDrVmGrant());
        when(sourceAuthorityService.remote(VM_ID, PLAN_UUID))
                .thenReturn(new SourceAuthority(PLAN_UUID, "vm", "TARGET", 4L, false, "failback", Set.of(Operation.START)));
        try {
            policy.check(VM_ID, Operation.START, work.getDrVmGrant());
            fail("An old source power grant must not be reused after the authority generation changes");
        } catch (InvalidParameterValueException expected) {
            assertTrue(expected.getMessage().contains("OPERATION_IN_PROGRESS"));
        }
    }

    private DrPlanVO replicaPlan(String side) {
        when(replicaDao.listActiveByTargetVmId(VM_ID)).thenReturn(List.of(new DrReplicaVO(PLAN_ID, 2L)));
        return plan(side);
    }

    private DrPlanVO plan(String side) {
        DrPlanVO plan = new DrPlanVO("VM guard test plan", 1L, 2L, DrConstants.DIRECTION_KVM_TO_KVM);
        ReflectionTestUtils.setField(plan, "id", PLAN_ID);
        ReflectionTestUtils.setField(plan, "uuid", PLAN_UUID);
        plan.setActiveSide(side);
        plan.setEngineType(DrConstants.ENGINE_TYPE_FTCTL_DR);
        plan.setState(DrConstants.PLAN_STATE_READY);
        lenient().when(authorityResolver.resolve(plan)).thenAnswer(invocation ->
                new DrCurrentAuthorityProjection(plan.getActiveSide(), plan.getState(), 7L, true, null, null, null));
        when(planDao.findById(PLAN_ID)).thenReturn(plan);
        return plan;
    }

    private void assertDenied(Operation operation, String reason) {
        try {
            policy.check(VM_ID, operation, null);
            fail("Expected operation to be blocked: " + operation);
        } catch (InvalidParameterValueException expected) {
            assertTrue(expected.getMessage().contains("DR_VM_OPERATION_BLOCKED"));
            assertTrue(expected.getMessage().contains(reason));
            assertFalse(expected.getMessage().contains(PLAN_UUID));
        }
    }
}
