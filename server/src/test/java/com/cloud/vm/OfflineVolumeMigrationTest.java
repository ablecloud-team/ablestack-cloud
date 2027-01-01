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
package com.cloud.vm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;

import org.junit.Test;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.Storage.ImageFormat;
import com.cloud.storage.Storage.StoragePoolType;
import com.cloud.storage.StoragePool;
import com.cloud.storage.VolumeAllocationPolicy;

public class OfflineVolumeMigrationTest {
    private final StoragePool local = pool(StoragePoolType.Filesystem);
    private final StoragePool gfs = pool(StoragePoolType.SharedMountPoint);
    private final StoragePool rbd = pool(StoragePoolType.RBD);

    private static StoragePool pool(StoragePoolType type) {
        StoragePool pool = mock(StoragePool.class);
        when(pool.getPoolType()).thenReturn(type);
        when(pool.isLocal()).thenReturn(type == StoragePoolType.Filesystem);
        when(pool.getStorageProviderName()).thenReturn("ABLESTACK");
        when(pool.getPath()).thenReturn("rbd");
        when(pool.getKrbdPath()).thenReturn("/dev/rbd");
        return pool;
    }

    private Map<String, String> evidence(StoragePool pool, String spec) {
        String policy = spec.split(":")[0];
        String method = pool == rbd ? ("full".equals(policy) ? "rbd-thick-create" : "rbd-thin") : "qemu-preallocation-" + policy;
        return VolumeAllocationPolicy.evidence(intent(spec), VolumeAllocationPolicy.executionBackend(pool.getPoolType()),
                "create", method, null, null, null);
    }

    private Map<String, String> intent(String spec) {
        return VolumeAllocationPolicy.request(spec.split(":")[0], spec.split(":")[1], null);
    }

    @Test
    public void everySupportedSourceCanSelectEverySupportedCopyTarget() {
        Map<StoragePool, String> matrix = Map.of(rbd, "off:raw full:raw", local, "off:raw metadata:qcow2",
                gfs, "off:raw falloc:raw full:raw metadata:qcow2 falloc:qcow2 full:qcow2");
        matrix.forEach((origin, sources) -> {
            for (String source : sources.split(" ")) {
                ImageFormat actual = source.endsWith(":raw") ? ImageFormat.RAW : ImageFormat.QCOW2;
                Map<String, String> details = evidence(origin, source);
                matrix.forEach((destination, targets) -> {
                    for (String target : targets.split(" ")) {
                        assertEquals(intent(target), UserVmManagerImpl.verifiedMigrationIntent(origin, destination, actual, null, details, intent(target)));
                    }
                    String fallback = destination == rbd ? (source.matches("(full|falloc):.*") ? "full:raw" : "off:raw")
                            : actual == ImageFormat.RAW ? "off:raw" : "metadata:qcow2";
                    assertEquals(intent(targets.contains(source) ? source : fallback),
                            UserVmManagerImpl.verifiedMigrationIntent(origin, destination, actual, null, details, null));
                });
            }
        });
    }

    @Test
    public void invalidSourceAndIncompatibleSelectionsAreRejected() {
        Map<String, String> details = evidence(rbd, "full:raw");
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(rbd, local, ImageFormat.RAW, null, details, intent("full:raw")));
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(rbd, gfs, ImageFormat.RAW, null, details, Map.of()));
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(rbd, gfs, ImageFormat.QCOW2, null, details, null));
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(rbd, gfs, ImageFormat.RAW, "luks", details, null));
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(gfs, local, ImageFormat.RAW, null, details, null));
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(rbd, local, ImageFormat.RAW, null, intent("full:raw"), null));
        when(gfs.isManaged()).thenReturn(true);
        assertThrows(InvalidParameterValueException.class, () ->
                UserVmManagerImpl.verifiedMigrationIntent(rbd, gfs, ImageFormat.RAW, null, details, null));
    }
}
