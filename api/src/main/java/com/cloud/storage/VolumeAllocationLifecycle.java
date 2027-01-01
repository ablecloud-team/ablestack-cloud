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

import java.util.Map;
import java.util.Objects;

import com.cloud.exception.InvalidParameterValueException;

/** Guards allocation intent independently of offering identity and historical observations. */
public final class VolumeAllocationLifecycle {
    private VolumeAllocationLifecycle() { }

    public static Map<String, String> intent(Map<String, String> details) {
        Map<String, String> result = VolumeAllocationPolicy.validateStored(details);
        if (result.isEmpty() && details != null && details.keySet().stream().anyMatch(k -> k.startsWith("allocation."))) {
            throw new InvalidParameterValueException("ALLOCATION_CONTRACT_INVALID: allocation details without complete immutable intent");
        }
        return result;
    }

    /** Only for host-to-host copies with an explicitly selected destination offering. */
    public static boolean supportsLivePlacement(Map<String, String> details, Map<String, String> targetIntent,
            StoragePool source, StoragePool target, Storage.ImageFormat actualFormat, String encryption) {
        if (actualFormat == null || (encryption != null && !encryption.isBlank()) ||
                !isRbdLiveMigrationEndpoint(source) || !isRbdLiveMigrationEndpoint(target)) {
            return false;
        }
        Map<String, String> requested = intent(details);
        return acceptsPlacement(source, requested) && acceptsPlacement(target, targetIntent)
                && actualFormat.name().equalsIgnoreCase(requested.get(VolumeAllocationPolicy.FORMAT))
                && VolumeAllocationPolicy.executionBackend(source.getPoolType()).equals(details.get(VolumeAllocationPolicy.BACKEND))
                && "verified".equals(VolumeAllocationPolicy.describe(details, null, actualFormat.name()).get("evidence"));
    }

    private static boolean acceptsPlacement(StoragePool pool, Map<String, String> requested) {
        String format = requested.get(VolumeAllocationPolicy.FORMAT);
        String policy = requested.get(VolumeAllocationPolicy.POLICY);
        boolean raw = "raw".equals(format);
        if (isRbdLiveMigrationPool(pool)) {
            return raw && ("off".equals(policy) || "full".equals(policy));
        }
        if (!raw && !"qcow2".equals(format)) {
            return false;
        }
        return (raw ? "off" : "metadata").equals(policy) ||
                (pool.getPoolType() == Storage.StoragePoolType.SharedMountPoint && ("falloc".equals(policy) || "full".equals(policy)));
    }

    /** File-backed Local and shared GFS2 live migration preserves the verified format and policy. */
    public static boolean supportsLocalLiveMigration(Map<String, String> details, StoragePool source, StoragePool destination,
            Storage.ImageFormat actualFormat, String encryption) {
        if (!isFileMigrationEndpoint(source) || !isFileMigrationEndpoint(destination) || actualFormat == null
                || (encryption != null && !encryption.isBlank())) {
            return false;
        }
        Map<String, String> intent = intent(details);
        String policy = intent.get(VolumeAllocationPolicy.POLICY);
        String format = intent.get(VolumeAllocationPolicy.FORMAT);
        return actualFormat.name().equalsIgnoreCase(format) &&
                VolumeAllocationPolicy.executionBackend(source.getPoolType()).equals(details.get(VolumeAllocationPolicy.BACKEND))
                && ((actualFormat == Storage.ImageFormat.RAW && "off".equals(policy))
                    || (actualFormat == Storage.ImageFormat.QCOW2 && "metadata".equals(policy)))
                && "verified".equals(VolumeAllocationPolicy.describe(details, null, actualFormat.name()).get("evidence"));
    }

    public static boolean isRbdLiveMigrationPool(StoragePool pool) {
        return pool != null && !pool.isManaged() && pool.getPoolType() == Storage.StoragePoolType.RBD &&
                "ABLESTACK".equals(pool.getStorageProviderName()) && pool.getPath() != null &&
                pool.getPath().matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") &&
                "/dev/rbd".equals(pool.getKrbdPath());
    }

    public static boolean usesRbd(StoragePool source, StoragePool destination) {
        return (source != null && source.getPoolType() == Storage.StoragePoolType.RBD) ||
                (destination != null && destination.getPoolType() == Storage.StoragePoolType.RBD);
    }

    public static boolean supportsRbdLiveMigration(Map<String, String> details, StoragePool source, StoragePool destination,
            Storage.ImageFormat actualFormat, String encryption) {
        if (!usesRbd(source, destination) || !isRbdLiveMigrationEndpoint(source) || !isRbdLiveMigrationEndpoint(destination) ||
                actualFormat != Storage.ImageFormat.RAW || (encryption != null && !encryption.isBlank()) ||
                (isRbdLiveMigrationPool(source) && isRbdLiveMigrationPool(destination) &&
                        source.getPath().equals(destination.getPath()))) {
            return false;
        }
        Map<String, String> requested = intent(details);
        return "raw".equals(requested.get(VolumeAllocationPolicy.FORMAT)) &&
                "off".equals(requested.get(VolumeAllocationPolicy.POLICY)) &&
                VolumeAllocationPolicy.executionBackend(source.getPoolType()).equals(details.get(VolumeAllocationPolicy.BACKEND)) &&
                "verified".equals(VolumeAllocationPolicy.describe(details, null, actualFormat.name()).get("evidence"));
    }

    public static Map<String, String> rbdFormatConversionTarget(StoragePool target) {
        return isRbdLiveMigrationPool(target) ? VolumeAllocationPolicy.request("off", "raw", null)
                : VolumeAllocationPolicy.request("metadata", "qcow2", null);
    }

    /** Only the verified QCOW2 metadata and Glue Block RAW off contracts can explicitly convert. */
    public static boolean supportsRbdFormatConversion(Map<String, String> sourceDetails, Map<String, String> targetIntent,
            StoragePool source, StoragePool target, Storage.ImageFormat actualFormat, String encryption) {
        if (!isRbdLiveMigrationEndpoint(source) || !isRbdLiveMigrationEndpoint(target) ||
                isRbdLiveMigrationPool(source) == isRbdLiveMigrationPool(target) || actualFormat == null ||
                (encryption != null && !encryption.isBlank())) {
            return false;
        }
        boolean fromRbd = isRbdLiveMigrationPool(source);
        String sourceFormat = fromRbd ? "raw" : "qcow2";
        String targetFormat = fromRbd ? "qcow2" : "raw";
        Map<String, String> sourceIntent = intent(sourceDetails);
        return actualFormat.name().equalsIgnoreCase(sourceFormat) &&
                sourceFormat.equals(sourceIntent.get(VolumeAllocationPolicy.FORMAT)) &&
                (fromRbd ? "off" : "metadata").equals(sourceIntent.get(VolumeAllocationPolicy.POLICY)) &&
                targetFormat.equals(targetIntent.get(VolumeAllocationPolicy.FORMAT)) &&
                (fromRbd ? "metadata" : "off").equals(targetIntent.get(VolumeAllocationPolicy.POLICY)) &&
                VolumeAllocationPolicy.executionBackend(source.getPoolType()).equals(sourceDetails.get(VolumeAllocationPolicy.BACKEND)) &&
                "verified".equals(VolumeAllocationPolicy.describe(sourceDetails, null, sourceFormat).get("evidence"));
    }

    private static boolean isFileMigrationEndpoint(StoragePool pool) {
        return pool != null && !pool.isManaged() && ((pool.isLocal() && pool.getPoolType() == Storage.StoragePoolType.Filesystem) ||
                pool.getPoolType() == Storage.StoragePoolType.SharedMountPoint);
    }

    private static boolean isRbdLiveMigrationEndpoint(StoragePool pool) {
        return isRbdLiveMigrationPool(pool) || isFileMigrationEndpoint(pool);
    }

    public static String liveMigrationDiskPath(StoragePool pool, String image) {
        if (pool.getPoolType() == Storage.StoragePoolType.RBD) {
            if (!isRbdLiveMigrationPool(pool) || image == null || !image.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) {
                throw new InvalidParameterValueException("LIVE_MIGRATION_RBD_PATH_UNSUPPORTED");
            }
            return pool.getKrbdPath() + "/" + pool.getPath() + "/" + image;
        }
        return java.nio.file.Path.of(pool.getPath()).resolve(image).normalize().toString();
    }

    /** Changing an offering never performs an allocation conversion. */
    public static void requireCompatibleOffering(Map<String, String> sourceDetails, Map<String, String> targetDetails,
            Storage.ProvisioningType sourceLegacy, Storage.ProvisioningType targetLegacy) {
        Map<String, String> source = intent(sourceDetails);
        Map<String, String> target = intent(targetDetails);
        if (!source.equals(target) || (source.isEmpty() && !Objects.equals(sourceLegacy, targetLegacy))) {
            throw new InvalidParameterValueException("ALLOCATION_CONVERSION_UNSUPPORTED: changing an offering cannot convert allocation policy or image format; source and evidence are preserved");
        }
    }

    /** Until a backend resize adapter is qualified, explicit contracts allow only unchanged logical size. */
    public static void requireMetadataOnly(Map<String, String> details, long currentSize, long newSize, String actualFormat) {
        if (intent(details).isEmpty()) {
            return; // Preserve the established legacy resize path, including ordinary Thin expansion.
        }
        if (currentSize != newSize) {
            VolumeAllocationPolicy.requireUnqualifiedLifecycle(details, "physical resize");
        }
        if (actualFormat == null || !"verified".equals(VolumeAllocationPolicy.describe(details, null, actualFormat).get("evidence"))) {
            throw new InvalidParameterValueException("ALLOCATION_EVIDENCE_REQUIRED: metadata-only changes require verified creation/copy evidence");
        }
    }
}
