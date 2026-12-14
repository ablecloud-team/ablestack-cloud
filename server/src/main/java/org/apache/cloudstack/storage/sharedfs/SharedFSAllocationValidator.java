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

package org.apache.cloudstack.storage.sharedfs;

import java.util.Map;

import javax.inject.Inject;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.offering.DiskOffering;
import com.cloud.storage.Storage;
import com.cloud.storage.StoragePoolStatus;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeAllocationLifecycle;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.storage.VolumeAllocationService;
import com.cloud.storage.dao.VolumeDetailsDao;
import org.apache.cloudstack.resourcedetail.dao.DiskOfferingDetailsDao;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;

/** SharedFS storage qualification, using the allocation contract of the requested operation. */
public class SharedFSAllocationValidator {
    @Inject DiskOfferingDetailsDao offeringDetails;
    @Inject VolumeDetailsDao volumeDetails;
    @Inject PrimaryDataStoreDao pools;
    @Inject VolumeAllocationService allocationService;

    public static boolean isLegacySupported(Storage.ProvisioningType type) {
        return type == Storage.ProvisioningType.SPARSE || type == Storage.ProvisioningType.FAT;
    }

    public void requireDataOffering(DiskOffering offering, long zoneId, Long poolId, boolean computeTemplate) {
        try {
            if (offering == null) {
                throw new InvalidParameterValueException("Disk offering is unavailable");
            }
            Map<String, String> intent = VolumeAllocationLifecycle.intent(offeringDetails.listDetailsKeyPairs(offering.getId()));
            if (intent.isEmpty()) {
                requireLegacy(offering.getProvisioningType());
                StoragePoolVO pool = poolId == null ? null : requireAvailablePool(zoneId, poolId);
                if (pool != null && pool.getPoolType() == Storage.StoragePoolType.RBD) {
                    VolumeAllocationPolicy.requireRbdLegacyThin(offering.getProvisioningType());
                }
            } else if (poolId == null) {
                requireAvailableOffering(offering, intent, zoneId, computeTemplate);
            } else {
                requireCreationPool(offering, intent, zoneId, poolId, computeTemplate);
            }
        } catch (InvalidParameterValueException unsupported) {
            throw new InvalidParameterValueException("COMPUTE_PROVISIONING_UNSUPPORTED: DATA. " + unsupported.getMessage());
        }
    }

    public void requireRootOffering(DiskOffering offering, Map<String, String> intent, long zoneId) {
        requireAvailableOffering(offering, intent, zoneId, true);
    }

    private void requireAvailableOffering(DiskOffering offering, Map<String, String> intent, long zoneId,
            boolean requireLegacyForOtherBackends) {
        if (pools.listByDataCenterId(zoneId).stream().noneMatch(pool ->
                supportsCreationPool(offering, intent, zoneId, pool.getId(), requireLegacyForOtherBackends))) {
            throw new InvalidParameterValueException("No qualified primary storage for the image format and allocation policy");
        }
    }

    public boolean supportsCreationPool(DiskOffering offering, Map<String, String> intent, long zoneId, long poolId,
            boolean requireLegacyForOtherBackends) {
        try {
            requireCreationPool(offering, intent, zoneId, poolId, requireLegacyForOtherBackends);
            return true;
        } catch (InvalidParameterValueException unsupported) {
            return false;
        }
    }

    private void requireCreationPool(DiskOffering offering, Map<String, String> intent, long zoneId, long poolId,
            boolean requireLegacyForOtherBackends) {
        StoragePoolVO pool = requireAvailablePool(zoneId, poolId);
        if (requireLegacyForOtherBackends && !isEuropaSharedPool(pool)) {
            requireLegacy(offering.getProvisioningType());
        }
        allocationService.validateCreateForOffering(intent, offering.getProvisioningType(), zoneId, poolId,
                offering.getTagsArray(), offering.isUseLocalStorage(), null);
    }

    private StoragePoolVO requireAvailablePool(long zoneId, long poolId) {
        StoragePoolVO pool = pools.findById(poolId);
        if (pool == null || pool.getDataCenterId() != zoneId || pool.getStatus() != StoragePoolStatus.Up) {
            throw new InvalidParameterValueException("Primary storage is unavailable in the selected zone");
        }
        return pool;
    }

    public Map<String, String> requireVolume(Volume volume, boolean requireLegacyForOtherBackends, String errorCode) {
        try {
            if (volume == null) {
                throw new InvalidParameterValueException("Volume is unavailable");
            }
            Map<String, String> details = volumeDetails.listDetailsKeyPairs(volume.getId());
            Map<String, String> intent = VolumeAllocationLifecycle.intent(details);
            StoragePoolVO pool = volume.getPoolId() == null ? null : pools.findById(volume.getPoolId());
            if (intent.isEmpty() || (requireLegacyForOtherBackends && !isEuropaSharedPool(pool))) {
                requireLegacy(volume.getProvisioningType());
            }
            if (intent.isEmpty()) {
                if (pool != null && pool.getPoolType() == Storage.StoragePoolType.RBD) {
                    VolumeAllocationPolicy.requireRbdLegacyThin(volume.getProvisioningType());
                }
                return intent;
            }
            String backend = pool == null ? null : VolumeAllocationPolicy.executionBackend(pool.getPoolType());
            if (backend == null || pool.getDataCenterId() != volume.getDataCenterId() || volume.getFormat() == null
                    || !backend.equals(details.get(VolumeAllocationPolicy.BACKEND))
                    || !"verified".equals(VolumeAllocationPolicy.describe(details, null, volume.getFormat().name()).get("evidence"))) {
                throw new InvalidParameterValueException("Actual storage or image format does not match verified allocation");
            }
            return intent;
        } catch (InvalidParameterValueException unsupported) {
            String role = volume == null ? "ROOT" : volume.getVolumeType().name();
            throw new InvalidParameterValueException(errorCode + ": " + role + ". " + unsupported.getMessage());
        }
    }

    private static void requireLegacy(Storage.ProvisioningType type) {
        if (!isLegacySupported(type)) {
            throw new InvalidParameterValueException("This storage requires SPARSE or FAT provisioning for SharedFS");
        }
    }

    private static boolean isEuropaSharedPool(StoragePoolVO pool) {
        return pool != null && (pool.getPoolType() == Storage.StoragePoolType.RBD
                || pool.getPoolType() == Storage.StoragePoolType.SharedMountPoint);
    }
}
