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

package org.apache.cloudstack.storage.dataservice;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.apache.cloudstack.storage.dataservice.dao.StorageServiceConfigurationOperationDao;
import org.junit.Before;
import org.junit.Test;

import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.JsonObject;

public class StorageConfigurationPowerGuardTest {
    private final StorageServiceInstanceVO instance = mock(StorageServiceInstanceVO.class);
    private final StorageServiceConfigurationOperationVO op = mock(StorageServiceConfigurationOperationVO.class);
    private final StorageServiceConfigurationOperationDao dao = mock(StorageServiceConfigurationOperationDao.class);
    private final StorageServiceGuestCommandDispatcher guest = mock(StorageServiceGuestCommandDispatcher.class);
    private final JsonObject status = new JsonObject();

    @Before
    public void setup() {
        when(instance.getId()).thenReturn(1L);
        when(instance.getActiveConfigurationOperationId()).thenReturn(null);
        when(instance.getVmId()).thenReturn(9L);
        when(instance.getUuid()).thenReturn("fs");
        when(instance.getConfigurationRevision()).thenReturn(3L);
        when(op.getId()).thenReturn(4L);
        when(op.getUuid()).thenReturn("op");
        when(op.getBaseRevision()).thenReturn(2L);
        when(op.getTargetRevision()).thenReturn(3L);
        when(op.getState()).thenReturn("COMMITTED");
        when(dao.listByInstance(1L)).thenReturn(List.of(op));
        status.addProperty("instanceUuid", "fs");
        status.addProperty("operationid", "op");
        status.addProperty("baseRevision", 2);
        status.addProperty("targetRevision", 3);
        status.addProperty("state", "VERIFIED");
        when(op.getGuestObservationJson()).thenReturn(status.toString());
    }

    private StorageServiceGuestCommandResult result(String state) {
        status.addProperty("state", state);
        return new StorageServiceGuestCommandResult(true, null, status.toString());
    }

    @Test
    public void activeReservationBlocksPower() {
        when(instance.getActiveConfigurationOperationId()).thenReturn(4L);
        assertThrows(CloudRuntimeException.class, () -> StorageConfigurationPowerGuard.beforePower(instance, dao, guest, true));
    }

    @Test
    public void verifiedRequiresSameCommittedReceipt() {
        when(guest.dispatch(any())).thenReturn(result("VERIFIED"), result("COMMITTED"));
        StorageConfigurationPowerGuard.beforePower(instance, dao, guest, true);
        verify(guest, times(2)).dispatch(any());
    }

    @Test
    public void mismatchedGuestCannotBeCommitted() {
        status.addProperty("instanceUuid", "another");
        when(guest.dispatch(any())).thenReturn(result("VERIFIED"));
        assertThrows(CloudRuntimeException.class, () -> StorageConfigurationPowerGuard.beforePower(instance, dao, guest, true));
        verify(guest).dispatch(any());
    }

    @Test
    public void unconfirmedCommitBlocksPower() {
        when(guest.dispatch(any())).thenReturn(result("VERIFIED"));
        assertThrows(CloudRuntimeException.class, () -> StorageConfigurationPowerGuard.beforePower(instance, dao, guest, true));
    }

    @Test
    public void onlyInactiveMatchingWorkerCanRecover() {
        when(instance.getActiveConfigurationOperationId()).thenReturn(4L);
        when(instance.getConfigurationRevision()).thenReturn(2L);
        when(op.getState()).thenReturn("RECOVERY_REQUIRED");
        status.addProperty("state", "RUNNING");
        assertFalse(StorageConfigurationPowerGuard.interrupted(instance, op, status));
        status.addProperty("workerActive", true);
        assertFalse(StorageConfigurationPowerGuard.interrupted(instance, op, status));
        status.addProperty("workerActive", false);
        assertTrue(StorageConfigurationPowerGuard.interrupted(instance, op, status));
        status.addProperty("targetRevision", 5);
        assertFalse(StorageConfigurationPowerGuard.interrupted(instance, op, status));
    }
}
