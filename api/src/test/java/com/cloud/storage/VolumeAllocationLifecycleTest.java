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
package com.cloud.storage;

import java.time.Instant;
import java.util.Map;
import java.util.LinkedHashMap;
import org.junit.Test;
import com.cloud.exception.InvalidParameterValueException;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class VolumeAllocationLifecycleTest {
    private static Map<String, String> intent(String policy, String format) {
        return VolumeAllocationPolicy.request(policy, format, null);
    }
    private static Map<String, String> verified(String backend, String policy, String format) {
        String method = "RBD".equals(backend) ? ("off".equals(policy) ? "rbd-thin" : "rbd-thick-create") : "qemu-preallocation-" + policy;
        return VolumeAllocationPolicy.evidence(intent(policy, format), backend, "create", method, 1024L, Instant.parse("2026-10-20T00:00:00Z"), "test");
    }
    private static void rejected(Runnable action, String code) {
        try { action.run(); fail("Must reject an unqualified transition"); }
        catch (InvalidParameterValueException e) { assertTrue(e.getMessage(), e.getMessage().contains(code)); }
    }
    @Test public void samePolicyOfferingPreservesAllEightBackendCombinationsAndHistoricalEvidence() {
        for (String backend : new String[]{"GFS2", "RBD"}) {
            for (String format : new String[]{"qcow2", "raw"}) {
                if ("RBD".equals(backend) && "qcow2".equals(format)) continue;
                String[] policies = "RBD".equals(backend) ? new String[]{"off", "full"} : new String[]{"raw".equals(format) ? "off" : "metadata", "falloc", "full"};
                for (String policy : policies) {
                    Map<String, String> source = verified(backend, policy, format);
                    Map<String, String> before = new LinkedHashMap<>(source);
                    VolumeAllocationLifecycle.requireCompatibleOffering(source, intent(policy, format), Storage.ProvisioningType.FAT, Storage.ProvisioningType.FAT);
                    VolumeAllocationLifecycle.requireMetadataOnly(source, 1024L, 1024L, format);
                    assertEquals(before, source);
                    assertEquals("creation-or-copy-time", VolumeAllocationPolicy.describe(source, "fat", format).get("evidencescope"));
                }
            }
        }
    }
    @Test public void explicitToLegacyCannotRemoveGuarantees() { rejected(() -> VolumeAllocationLifecycle.requireCompatibleOffering(intent("full", "raw"), Map.of(), Storage.ProvisioningType.FAT, Storage.ProvisioningType.FAT), "ALLOCATION_CONVERSION_UNSUPPORTED"); }

    @Test
    public void localLiveMigrationRequiresVerifiedPreservedFormatAndPolicy() {
        StoragePool source = mock(StoragePool.class);
        StoragePool destination = mock(StoragePool.class);
        when(source.isLocal()).thenReturn(true);
        when(destination.isLocal()).thenReturn(true);
        when(source.getPoolType()).thenReturn(Storage.StoragePoolType.Filesystem);
        when(destination.getPoolType()).thenReturn(Storage.StoragePoolType.Filesystem);
        Map<String, String> metadata = verified("LOCAL", "metadata", "qcow2");

        assertTrue(VolumeAllocationLifecycle.supportsLocalLiveMigration(metadata, source, destination, Storage.ImageFormat.QCOW2, null));
        assertTrue(VolumeAllocationLifecycle.supportsLocalLiveMigration(verified("LOCAL", "off", "raw"), source, destination, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsLocalLiveMigration(intent("metadata", "qcow2"), source, destination, Storage.ImageFormat.QCOW2, null));
        assertFalse(VolumeAllocationLifecycle.supportsLocalLiveMigration(metadata, source, destination, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsLocalLiveMigration(metadata, source, destination, Storage.ImageFormat.QCOW2, "luks"));
        when(destination.isLocal()).thenReturn(false);
        assertFalse(VolumeAllocationLifecycle.supportsLocalLiveMigration(metadata, source, destination, Storage.ImageFormat.QCOW2, null));
    }

    @Test
    public void gfsAndHostLocalPreserveVerifiedQcow2InBothDirections() {
        StoragePool local = mock(StoragePool.class);
        StoragePool gfs = mock(StoragePool.class);
        when(local.isLocal()).thenReturn(true);
        when(local.getPoolType()).thenReturn(Storage.StoragePoolType.Filesystem);
        when(gfs.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(gfs.isLocal()).thenReturn(false);
        assertTrue(VolumeAllocationLifecycle.supportsLocalLiveMigration(verified("LOCAL", "metadata", "qcow2"),
                local, gfs, Storage.ImageFormat.QCOW2, null));
        assertTrue(VolumeAllocationLifecycle.supportsLocalLiveMigration(verified("GFS2", "metadata", "qcow2"),
                gfs, local, Storage.ImageFormat.QCOW2, null));
        assertFalse(VolumeAllocationLifecycle.supportsLocalLiveMigration(verified("LOCAL", "metadata", "qcow2"),
                gfs, local, Storage.ImageFormat.QCOW2, null));
    }

    @Test
    public void rbdLiveMigrationRequiresVerifiedRawOffAndAnExactKrbdPoolPath() {
        StoragePool file = mock(StoragePool.class);
        StoragePool rbd = mock(StoragePool.class);
        when(file.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(rbd.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        when(rbd.getStorageProviderName()).thenReturn("ABLESTACK");
        when(rbd.getPath()).thenReturn("qa-pool");
        when(rbd.getKrbdPath()).thenReturn("/dev/rbd");

        assertTrue(VolumeAllocationLifecycle.supportsRbdLiveMigration(verified("GFS2", "off", "raw"), file, rbd, Storage.ImageFormat.RAW, null));
        assertTrue(VolumeAllocationLifecycle.supportsRbdLiveMigration(verified("RBD", "off", "raw"), rbd, file, Storage.ImageFormat.RAW, null));
        assertEquals("/dev/rbd/qa-pool/test-image", VolumeAllocationLifecycle.liveMigrationDiskPath(rbd, "test-image"));
        assertFalse(VolumeAllocationLifecycle.supportsRbdLiveMigration(verified("RBD", "full", "raw"), rbd, file, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsRbdLiveMigration(verified("GFS2", "metadata", "qcow2"), file, rbd, Storage.ImageFormat.QCOW2, null));
        assertFalse(VolumeAllocationLifecycle.supportsRbdLiveMigration(verified("RBD", "off", "raw"), rbd, rbd, Storage.ImageFormat.RAW, null));
        rejected(() -> VolumeAllocationLifecycle.liveMigrationDiskPath(rbd, "../foreign"), "LIVE_MIGRATION_RBD_PATH_UNSUPPORTED");
        when(rbd.getPath()).thenReturn("qa-pool/nondefault-namespace");
        assertFalse(VolumeAllocationLifecycle.supportsRbdLiveMigration(verified("RBD", "off", "raw"), rbd, file, Storage.ImageFormat.RAW, null));
    }
    @Test
    public void livePlacementChecksBothEndsAndPreservesLegacyGuard() {
        StoragePool file = mock(StoragePool.class);
        StoragePool rbd = mock(StoragePool.class);
        when(file.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(rbd.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        when(rbd.getStorageProviderName()).thenReturn("ABLESTACK");
        when(rbd.getPath()).thenReturn("qa-pool");
        when(rbd.getKrbdPath()).thenReturn("/dev/rbd");

        StoragePool local = mock(StoragePool.class);
        when(local.getPoolType()).thenReturn(Storage.StoragePoolType.Filesystem);
        when(local.isLocal()).thenReturn(true);
        Map<String, String> full = verified("RBD", "full", "raw");
        Map<String, String> sparse = intent("off", "raw");
        Map<String, String> thick = intent("full", "raw");
        assertTrue(VolumeAllocationLifecycle.supportsLivePlacement(full, sparse, rbd, local, Storage.ImageFormat.RAW, null));
        assertTrue(VolumeAllocationLifecycle.supportsLivePlacement(verified("LOCAL", "off", "raw"), thick, local, rbd, Storage.ImageFormat.RAW, null));
        assertTrue(VolumeAllocationLifecycle.supportsLivePlacement(full, intent("falloc", "qcow2"), rbd, file, Storage.ImageFormat.RAW, null));
        assertTrue(VolumeAllocationLifecycle.supportsLivePlacement(verified("LOCAL", "metadata", "qcow2"), sparse, local, local, Storage.ImageFormat.QCOW2, null));
        assertFalse(VolumeAllocationLifecycle.supportsLivePlacement(full, thick, rbd, local, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsLivePlacement(full, sparse, rbd, local, Storage.ImageFormat.RAW, "luks"));
        assertFalse(VolumeAllocationLifecycle.supportsLivePlacement(thick, sparse, rbd, local, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsLivePlacement(full, sparse, rbd, local, Storage.ImageFormat.QCOW2, null));
        assertFalse(VolumeAllocationLifecycle.supportsLivePlacement(full, sparse, file, local, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsRbdLiveMigration(full, rbd, local, Storage.ImageFormat.RAW, null));
    }

    @Test
    public void rbdFormatConversionRequiresEvidenceAndExplicitDestinationPolicyInBothDirections() {
        StoragePool file = mock(StoragePool.class);
        StoragePool rbd = mock(StoragePool.class);
        when(file.getPoolType()).thenReturn(Storage.StoragePoolType.SharedMountPoint);
        when(rbd.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        when(rbd.getStorageProviderName()).thenReturn("ABLESTACK");
        when(rbd.getPath()).thenReturn("qa-pool");
        when(rbd.getKrbdPath()).thenReturn("/dev/rbd");

        Map<String, String> qcow = verified("GFS2", "metadata", "qcow2");
        Map<String, String> raw = verified("RBD", "off", "raw");
        assertTrue(VolumeAllocationLifecycle.supportsRbdFormatConversion(qcow, intent("off", "raw"), file, rbd, Storage.ImageFormat.QCOW2, null));
        assertTrue(VolumeAllocationLifecycle.supportsRbdFormatConversion(raw, intent("metadata", "qcow2"), rbd, file, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsRbdFormatConversion(qcow, intent("full", "raw"), file, rbd, Storage.ImageFormat.QCOW2, null));
        assertFalse(VolumeAllocationLifecycle.supportsRbdFormatConversion(verified("RBD", "full", "raw"),
                intent("metadata", "qcow2"), rbd, file, Storage.ImageFormat.RAW, null));
        assertFalse(VolumeAllocationLifecycle.supportsRbdFormatConversion(raw, intent("metadata", "qcow2"), rbd, file, Storage.ImageFormat.RAW, "luks"));
        assertFalse(VolumeAllocationLifecycle.supportsRbdFormatConversion(intent("metadata", "qcow2"),
                intent("off", "raw"), file, rbd, Storage.ImageFormat.QCOW2, null));
    }
    @Test public void legacyToExplicitCannotInventEvidence() { rejected(() -> VolumeAllocationLifecycle.requireCompatibleOffering(Map.of(), intent("full", "raw"), Storage.ProvisioningType.FAT, Storage.ProvisioningType.FAT), "ALLOCATION_CONVERSION_UNSUPPORTED"); }
    @Test public void policyChangeCannotMasqueradeAsMetadata() { rejected(() -> VolumeAllocationLifecycle.requireCompatibleOffering(intent("falloc", "raw"), intent("full", "raw"), Storage.ProvisioningType.FAT, Storage.ProvisioningType.FAT), "ALLOCATION_CONVERSION_UNSUPPORTED"); }
    @Test public void imageFormatChangeCannotMasqueradeAsMetadata() { rejected(() -> VolumeAllocationLifecycle.requireCompatibleOffering(intent("full", "qcow2"), intent("full", "raw"), Storage.ProvisioningType.FAT, Storage.ProvisioningType.FAT), "ALLOCATION_CONVERSION_UNSUPPORTED"); }
    @Test public void legacySparseToFatDoesNotClaimPhysicalConversion() { rejected(() -> VolumeAllocationLifecycle.requireCompatibleOffering(Map.of(), Map.of(), Storage.ProvisioningType.SPARSE, Storage.ProvisioningType.FAT), "ALLOCATION_CONVERSION_UNSUPPORTED"); }
    @Test public void sameLegacyOfferingAndNormalThinExpansionRetainExistingPath() {
        VolumeAllocationLifecycle.requireCompatibleOffering(Map.of(), Map.of(), Storage.ProvisioningType.THIN, Storage.ProvisioningType.THIN);
        VolumeAllocationLifecycle.requireMetadataOnly(Map.of(), 1024L, 2048L, "raw");
    }
    @Test public void rbdFullExpansionAndShrinkAreRejectedBeforeAnyMutation() {
        Map<String, String> source=verified("RBD", "full", "raw");
        rejected(() -> VolumeAllocationLifecycle.requireMetadataOnly(source, 1024L, 2048L, "raw"), "ALLOCATION_OPERATION_UNSUPPORTED");
        rejected(() -> VolumeAllocationLifecycle.requireMetadataOnly(source, 1024L, 512L, "raw"), "ALLOCATION_OPERATION_UNSUPPORTED");
    }
    @Test public void explicitThinNeedsItsOwnQualifiedResizeAdapterRatherThanLegacyFallback() { rejected(() -> VolumeAllocationLifecycle.requireMetadataOnly(verified("RBD", "off", "raw"), 1024L, 2048L, "raw"), "ALLOCATION_OPERATION_UNSUPPORTED"); }
    @Test public void missingEvidenceCannotAuthorizeMetadataUpdate() { rejected(() -> VolumeAllocationLifecycle.requireMetadataOnly(intent("full", "raw"), 1024L, 1024L, "raw"), "ALLOCATION_EVIDENCE_REQUIRED"); }
    @Test public void actualFormatMismatchCannotAuthorizeMetadataUpdate() { rejected(() -> VolumeAllocationLifecycle.requireMetadataOnly(verified("GFS2", "full", "raw"), 1024L, 1024L, "qcow2"), "ALLOCATION_EVIDENCE_REQUIRED"); }
    @Test public void orphanedEvidenceIsNotLegacy() {
        Map<String, String> broken=Map.of(VolumeAllocationPolicy.EVIDENCE_VERSION,"1");
        rejected(() -> VolumeAllocationLifecycle.intent(broken), "ALLOCATION_CONTRACT_INVALID");
        rejected(() -> VolumeAllocationPolicy.requireUnqualifiedLifecycle(broken,"migrate"), "ALLOCATION_CONTRACT_INVALID");
    }
    @Test public void malformedIntentFailsClosed() { rejected(() -> VolumeAllocationLifecycle.intent(Map.of(VolumeAllocationPolicy.VERSION,"99")), "Unknown allocation contract version"); }
}
