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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Date;
import java.util.List;
import java.util.Map;

import org.apache.cloudstack.context.CallContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import com.cloud.dr.cluster.DrVolumeOperationGuard;
import com.cloud.dr.cluster.DrVolumeOperationGuard.Operation;
import com.cloud.dr.dao.DrPlanDao;
import com.cloud.dr.dao.DrReplicaDao;
import com.cloud.dr.dao.DrReplicaDiskDao;
import com.cloud.dr.dao.DrRunDao;
import com.cloud.dr.dao.DrTargetResourceClaimDao;
import com.cloud.dr.dao.DrTestDiskDao;
import com.cloud.dr.dao.DrTestSessionDao;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.user.Account;
import com.cloud.user.User;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;

@RunWith(MockitoJUnitRunner.Silent.class)
public class DrVolumeOperationPolicyTest {
    private static final long VOLUME = 21L;
    private static final long VM = 37L;
    private static final long PLAN = 40L;
    private static final long RUN = 54L;
    private static final String PLAN_UUID = "88eadbd8-46cc-46f2-a999-f8bd6477bb7e";

    @Mock private DrPlanDao planDao;
    @Mock private DrReplicaDao replicaDao;
    @Mock private DrReplicaDiskDao replicaDiskDao;
    @Mock private DrTestSessionDao testSessionDao;
    @Mock private DrTestDiskDao testDiskDao;
    @Mock private DrTargetResourceClaimDao claimDao;
    @Mock private DrRunDao runDao;
    @Mock private VolumeDao volumeDao;
    @Mock private VolumeDetailsDao volumeDetailsDao;
    @Mock private VMInstanceDao vmDao;
    @Mock private VMInstanceDetailsDao vmDetailsDao;

    @InjectMocks private DrVolumeOperationPolicy policy;
    @Mock private VolumeVO volume;
    @Mock private DrPlanVO plan;
    @Mock private Account account;

    @Before
    public void setup() {
        when(account.getType()).thenReturn(Account.Type.NORMAL);
        CallContext.register(mock(User.class), account);
        when(volumeDao.findById(VOLUME)).thenReturn(volume);
        when(planDao.findById(PLAN)).thenReturn(plan);
        when(plan.getId()).thenReturn(PLAN);
        when(plan.getUuid()).thenReturn(PLAN_UUID);
        when(plan.getActiveSide()).thenReturn(DrConstants.AUTHORITY_SIDE_SOURCE);
    }

    @After
    public void unregisterContext() {
        CallContext.unregister();
    }

    @Test
    public void filtersPlanReferenceByCallerAuthority() {
        protectDetachedReplica();
        assertFalse(policy.restrictions(VOLUME).containsKey("plan"));
        when(account.getType()).thenReturn(Account.Type.ADMIN);
        assertEquals(PLAN_UUID, policy.restrictions(VOLUME).get("plan"));
    }

    @Test
    public void sourcePlanProtectsEveryAttachedDiskAndRejectsAnIncomingDisk() {
        when(volume.getInstanceId()).thenReturn(VM);
        when(planDao.listActiveBySourceVmId(VM)).thenReturn(List.of(plan));

        assertEveryMutationBlocked("PROTECTED_SOURCE_VOLUME");
        assertEquals("PROTECTED_SOURCE_VOLUME", policy.restrictions(VOLUME).get("snapshot"));
        when(volume.getInstanceId()).thenReturn(null);
        assertTrue(policy.restrictions(VOLUME).isEmpty());
        assertBlocked(Operation.ATTACH, VM, "PROTECTED_SOURCE_VOLUME");
    }

    @Test
    public void detachedReplicaClaimProtectsTheDiskWithoutAnActiveVmAttachment() {
        protectDetachedReplica();
        assertEveryMutationBlocked("PROTECTED_REPLICA_VOLUME");
        assertEquals("PROTECTED_REPLICA_VOLUME", policy.restrictions(VOLUME).get("detach"));
    }

    @Test
    public void removedMappingAndDeletedVolumeDoNotBlockUnrelatedOperations() {
        DrReplicaDiskVO historical = mock(DrReplicaDiskVO.class);
        when(historical.getRemoved()).thenReturn(new Date());
        when(replicaDiskDao.listByTargetVolumeId(VOLUME)).thenReturn(List.of(historical));

        policy.check(VOLUME, null, Operation.MIGRATE, null);
        protectDetachedReplica();
        when(volume.getRemoved()).thenReturn(new Date());
        assertTrue(policy.restrictions(VOLUME).isEmpty());
    }

    @Test
    public void pendingReleaseRetainsOwnershipUntilTheTerminalRunHasCompleted() {
        protectDetachedReplica();
        when(plan.getState()).thenReturn(DrConstants.PLAN_STATE_UNPROTECTED);
        when(plan.getAdminState()).thenReturn(DrConstants.ADMIN_STATE_DISABLED);
        DrRunVO release = releaseRun();
        when(runDao.findActiveByPlanId(PLAN)).thenReturn(release);
        assertBlocked(Operation.DETACH, null, "PROTECTED_REPLICA_VOLUME");

        when(runDao.findActiveByPlanId(PLAN)).thenReturn(null);
        when(runDao.findLatestByPlanId(PLAN)).thenReturn(release);
        when(release.getState()).thenReturn(DrConstants.RUN_STATE_SUCCEEDED);
        when(release.getCompleted()).thenReturn(new Date());
        assertTrue(policy.restrictions(VOLUME).isEmpty());
        policy.check(VOLUME, null, Operation.DETACH, null);
    }

    @Test
    public void archivedVolumeClaimRequiresCompletedRelease() {
        protectDetachedReplica();
        when(planDao.findById(PLAN)).thenReturn(null);
        when(planDao.findByIdIncludingRemoved(PLAN)).thenReturn(plan);
        when(plan.getRemoved()).thenReturn(new Date());
        when(plan.getState()).thenReturn(DrConstants.PLAN_STATE_UNPROTECTED);
        when(plan.getAdminState()).thenReturn(DrConstants.ADMIN_STATE_DISABLED);
        assertBlocked(Operation.MIGRATE, null, "REMOVED_PLAN_OWNERSHIP_HELD");

        DrRunVO run = releaseRun();
        when(run.getState()).thenReturn(DrConstants.RUN_STATE_SUCCEEDED);
        when(run.getCompleted()).thenReturn(new Date());
        when(runDao.findLatestByPlanId(PLAN)).thenReturn(run);
        assertTrue(policy.restrictions(VOLUME).isEmpty());
        policy.check(VOLUME, null, Operation.MIGRATE, null);
    }

    @Test
    public void aRemoteDiskRemainsProtectedWithoutACurrentAttachment() {
        String key = DrVolumeOperationGuard.SOURCE_PROTECTION_DETAIL_PREFIX + PLAN_UUID;
        when(volumeDetailsDao.listDetailsKeyPairs(VOLUME)).thenReturn(Map.of(key, DrVolumeOperationGuard.SOURCE_PROTECTION_HELD));
        assertEveryMutationBlocked("PROTECTED_SOURCE_VOLUME");

        when(volumeDetailsDao.listDetailsKeyPairs(VOLUME)).thenReturn(Map.of(key, DrVolumeOperationGuard.SOURCE_PROTECTION_RELEASED));
        assertTrue(policy.restrictions(VOLUME).isEmpty());
    }

    @Test
    public void unknownOwnershipIsReportedInsteadOfAllowingDataChanges() {
        protectDetachedReplica();
        when(planDao.findById(PLAN)).thenReturn(null);
        assertBlocked(Operation.REVERT, null, "OWNERSHIP_NEEDS_RECONCILIATION");
    }

    @Test
    public void considersCurrentAndRequestedVmWhenTakingDiskOperationLocks() {
        when(volume.getInstanceId()).thenReturn(VM);
        assertEquals(List.of(VM, VM + 1), policy.vmIds(VOLUME, VM + 1));
        assertEquals(List.of(VM), policy.vmIds(VOLUME, VM));
        when(volume.getInstanceId()).thenReturn(null);
        assertEquals(List.of(VM + 1), policy.vmIds(VOLUME, VM + 1));
        assertFalse(policy.vmIds(VOLUME, VM + 1).contains(VM));
    }

    private void assertEveryMutationBlocked(String reason) {
        for (Operation operation : Operation.values()) {
            assertBlocked(operation, null, reason);
        }
    }

    private void assertBlocked(Operation operation, Long vmId, String reason) {
        InvalidParameterValueException error = assertThrows(InvalidParameterValueException.class,
                () -> policy.check(VOLUME, vmId, operation, null));
        assertTrue(error.getMessage().contains("DR_VOLUME_OPERATION_BLOCKED"));
        assertTrue(error.getMessage().contains(reason));
    }

    private DrRunVO releaseRun() {
        DrRunVO run = mock(DrRunVO.class);
        when(run.getId()).thenReturn(RUN);
        when(run.getPlanId()).thenReturn(PLAN);
        when(run.getRunType()).thenReturn(DrConstants.RUN_TYPE_RELEASE);
        return run;
    }

    private void protectDetachedReplica() {
        DrTargetResourceClaimVO claim = mock(DrTargetResourceClaimVO.class);
        when(claim.getPlanId()).thenReturn(PLAN);
        when(claimDao.findActiveByResourceKey("VOLUME:" + VOLUME)).thenReturn(claim);
    }
}
