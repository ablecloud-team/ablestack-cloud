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

import java.util.Objects;

import org.apache.cloudstack.storage.dataservice.dao.StorageServiceConfigurationOperationDao;
import org.apache.cloudstack.storage.sharedfs.SharedFS;
import org.apache.cloudstack.storage.sharedfs.SharedFSVO;
import org.apache.cloudstack.storage.sharedfs.dao.SharedFSDao;

import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.JsonObject;

/** Serialize guest writes through the final acknowledgement with SharedFS power transitions. */
public final class StorageConfigurationPowerGuard implements AutoCloseable {
    private final GlobalLock lock;

    private StorageConfigurationPowerGuard(GlobalLock lock) {
        this.lock = lock;
    }

    public static StorageConfigurationPowerGuard acquire(Long id) {
        GlobalLock lock = GlobalLock.getInternLock("sharedfs-deletion-" + id);
        if (!lock.lock(1)) {
            lock.releaseRef();
            throw new CloudRuntimeException("SHAREDFS_CONFIGURATION_OR_LIFECYCLE_ACTIVE");
        }
        return new StorageConfigurationPowerGuard(lock);
    }

    static StorageConfigurationPowerGuard configuration(SharedFSDao dao, StorageServiceInstanceVO instance) {
        SharedFSVO fs = instance.getVmId() == null ? null : dao.findByVm(instance.getVmId());
        if (fs == null) return new StorageConfigurationPowerGuard(null);
        StorageConfigurationPowerGuard guard = acquire(fs.getId());
        try {
            SharedFSVO current = dao.findById(fs.getId());
            if (current == null || current.getState() != SharedFS.State.Ready
                    || !Objects.equals(instance.getVmId(), current.getVmId())) {
                throw new CloudRuntimeException("SHAREDFS_CONFIGURATION_REQUIRES_READY");
            }
            return guard;
        } catch (RuntimeException e) {
            guard.close();
            throw e;
        }
    }

    @Override
    public void close() {
        if (lock != null) {
            try {
                lock.unlock();
            } finally {
                lock.releaseRef();
            }
        }
    }

    static boolean sameRevision(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op, JsonObject status) {
        return op.getUuid().equals(field(status, "operationid"))
                && instance.getUuid().equals(field(status, "instanceUuid"))
                && Long.toString(op.getBaseRevision()).equals(field(status, "baseRevision"))
                && Long.toString(op.getTargetRevision()).equals(field(status, "targetRevision"));
    }

    private static String field(JsonObject status, String key) {
        return status.has(key) && status.get(key).isJsonPrimitive() ? status.get(key).getAsString() : null;
    }

    static boolean interrupted(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op, JsonObject status) {
        return "RECOVERY_REQUIRED".equals(op.getState()) && "RUNNING".equals(field(status, "state"))
                && status.has("workerActive") && status.get("workerActive").isJsonPrimitive()
                && status.getAsJsonPrimitive("workerActive").isBoolean() && !status.get("workerActive").getAsBoolean()
                && Objects.equals(instance.getActiveConfigurationOperationId(), op.getId())
                && instance.getConfigurationRevision() == op.getBaseRevision() && sameRevision(instance, op, status);
    }

    public static void beforePower(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationDao operations,
            StorageServiceGuestCommandDispatcher guest, boolean running) {
        if (instance == null) return;
        if (instance.getActiveConfigurationOperationId() != null) {
            throw new CloudRuntimeException("SHAREDFS_CONFIGURATION_ACTIVE_OR_RECOVERY_REQUIRED");
        }
        if (!running || instance.getConfigurationRevision() == 0) return;
        for (StorageServiceConfigurationOperationVO op : operations.listByInstance(instance.getId())) {
            if (!"COMMITTED".equals(op.getState()) || op.getTargetRevision() != instance.getConfigurationRevision()) continue;
            JsonObject saved = StorageServiceConfigurationCoordinator.parsed(op.getGuestObservationJson());
            // A metadata-only revision has no guest journal. Never replay a candidate.
            if (!"VERIFIED".equals(field(saved, "state"))) return;
            JsonObject query = StorageServiceConfigurationCoordinator.identity(op, instance);
            JsonObject current = observe(guest, instance, op, query, "show");
            if ("VERIFIED".equals(field(current, "state"))) {
                current = observe(guest, instance, op, query, "commit");
            }
            if (!"COMMITTED".equals(field(current, "state"))) {
                throw new CloudRuntimeException("SHAREDFS_CONFIGURATION_ACK_REQUIRED");
            }
            return;
        }
    }

    private static JsonObject observe(StorageServiceGuestCommandDispatcher guest, StorageServiceInstanceVO instance,
            StorageServiceConfigurationOperationVO op, JsonObject query, String action) {
        StorageServiceGuestCommandResult result = guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                "configuration operation " + action, query.toString(), 20, java.util.Collections.emptySet()));
        JsonObject status = StorageServiceConfigurationCoordinator.parsed(result.getResultJson());
        if (!result.isSuccess() || !sameRevision(instance, op, status)) {
            throw new CloudRuntimeException("SHAREDFS_CONFIGURATION_ACK_UNCONFIRMED");
        }
        return status;
    }
}
