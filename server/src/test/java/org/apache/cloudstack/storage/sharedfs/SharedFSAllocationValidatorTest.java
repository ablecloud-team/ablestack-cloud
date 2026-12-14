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
// specific language govening permissions and limitations
// under the License.

package org.apache.cloudstack.storage.sharedfs;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.offering.DiskOffering;
import com.cloud.storage.Storage;
import com.cloud.storage.StoragePoolStatus;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.storage.VolumeAllocationService;
import com.cloud.storage.dao.VolumeDetailsDao;
import org.apache.cloudstack.resourcedetail.dao.DiskOfferingDetailsDao;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SharedFSAllocationValidatorTest {
    private static final long ZONE = 2L;
    private static final long POOL = 3L;
    private final SharedFSAllocationValidator validator = new SharedFSAllocationValidator();
    private final DiskOffering offering = mock(DiskOffering.class);
    private final StoragePoolVO pool = mock(StoragePoolVO.class);
    private final Volume volume = mock(Volume.class);

    @Before
    public void setup() {
        validator.offeringDetails = mock(DiskOfferingDetailsDao.class);
        validator.volumeDetails = mock(VolumeDetailsDao.class);
        validator.pools = mock(PrimaryDataStoreDao.class);
        validator.allocationService = mock(VolumeAllocationService.class);
        when(validator.pools.findById(POOL)).thenReturn(pool);
        when(validator.pools.listByDataCenterId(ZONE)).thenReturn(List.of(pool));
        when(pool.getId()).thenReturn(POOL);
        when(pool.getDataCenterId()).thenReturn(ZONE);
        when(pool.getStatus()).thenReturn(StoragePoolStatus.Up);
        when(volume.getId()).thenReturn(4L);
        when(volume.getVolumeType()).thenReturn(Volume.Type.ROOT);
        when(volume.getPoolId()).thenReturn(POOL);
        when(volume.getDataCenterId()).thenReturn(ZONE);
        when(volume.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        when(volume.getProvisioningType()).thenReturn(Storage.ProvisioningType.THIN);
        when(offering.getId()).thenReturn(1L);
        when(offering.getProvisioningType()).thenReturn(Storage.ProvisioningType.THIN);
    }

    @Test
    public void diploRequiresSparseOrFatAtBothDataAndVolumeChecks() {
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        assertThrows(InvalidParameterValueException.class, () -> validator.requireDataOffering(offering, ZONE, POOL, false));
        assertThrows(InvalidParameterValueException.class, () -> validator.requireVolume(volume, false, "COMPUTE_PROVISIONING_UNSUPPORTED"));
        for (Storage.ProvisioningType type : List.of(Storage.ProvisioningType.SPARSE, Storage.ProvisioningType.FAT)) {
            when(offering.getProvisioningType()).thenReturn(type);
            when(volume.getProvisioningType()).thenReturn(type);
            validator.requireDataOffering(offering, ZONE, POOL, false);
            assertEquals(Map.of(), validator.requireVolume(volume, true, "COMPUTE_ROOT_PROVISIONING_UNSUPPORTED"));
        }
    }

    @Test
    public void rbdThinIsQualifiedByExplicitIntentAndVerifiedOnActualPool() {
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        Map<String, String> intent = VolumeAllocationPolicy.request("off", "raw", null);
        when(validator.offeringDetails.listDetailsKeyPairs(1L)).thenReturn(intent);
        validator.requireRootOffering(offering, intent, ZONE);
        validator.requireDataOffering(offering, ZONE, POOL, true);
        when(validator.volumeDetails.listDetailsKeyPairs(4L)).thenReturn(VolumeAllocationPolicy.evidence(intent,
                "RBD", "copy", "rbd-thin", 0L, Instant.EPOCH, "rbd-du"));
        assertEquals(intent, validator.requireVolume(volume, true, "COMPUTE_ROOT_PROVISIONING_UNSUPPORTED"));
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        assertThrows(InvalidParameterValueException.class, () -> validator.requireVolume(volume, true, "COMPUTE_ROOT_PROVISIONING_UNSUPPORTED"));
    }

    @Test
    public void existingGfs2Qcow2OffUsesImportEvidenceButNewCreationStillRequiresCapability() {
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(volume.getFormat()).thenReturn(Storage.ImageFormat.QCOW2);
        Map<String, String> intent = VolumeAllocationPolicy.request("off", "qcow2", null);
        when(validator.volumeDetails.listDetailsKeyPairs(4L)).thenReturn(VolumeAllocationPolicy.evidence(intent,
                "GFS2", "import", "import-adopt-off", 0L, Instant.EPOCH, "stat"));
        assertEquals(intent, validator.requireVolume(volume, true, "COMPUTE_PROVISIONING_UNSUPPORTED"));
        when(validator.offeringDetails.listDetailsKeyPairs(1L)).thenReturn(intent);
        doThrow(new InvalidParameterValueException("Agent does not support create")).when(validator.allocationService)
                .validateCreateForOffering(intent, Storage.ProvisioningType.THIN, ZONE, POOL, null, false, null);
        assertThrows(InvalidParameterValueException.class, () -> validator.requireDataOffering(offering, ZONE, POOL, true));
        assertThrows(InvalidParameterValueException.class, () -> validator.requireRootOffering(offering, intent, ZONE));
    }
}
