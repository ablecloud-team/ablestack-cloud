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
import java.util.Set;

import org.junit.Test;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.VolumeAllocationResizePlan.Action;
import com.cloud.storage.VolumeAllocationResizePlan.Mode;

import static com.cloud.storage.VolumeAllocationResizePlan.bytesFromGiB;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class VolumeAllocationResizePlanTest {
    private static Volume source(String format) {
        Volume v = mock(Volume.class);
        when(v.getId()).thenReturn(19L);
        when(v.getPoolId()).thenReturn(5L);
        when(v.getDiskOfferingId()).thenReturn(2L);
        when(v.getSize()).thenReturn(bytesFromGiB(100));
        when(v.getFormat()).thenReturn(Storage.ImageFormat.valueOf(format.toUpperCase(java.util.Locale.ROOT)));
        return v;
    }

    private static Map<String, String> verified(String backend, String format, String policy) {
        String method = "RBD".equals(backend) ? ("off".equals(policy) ? "rbd-thin" : "rbd-thick-create") : "qemu-preallocation-" + policy;
        return VolumeAllocationPolicy.evidence(VolumeAllocationPolicy.request(policy, format, null),
                backend, "create", method, 1024L, Instant.now(), "test");
    }

    private static void rejected(String reason, Runnable operation) {
        try {
            operation.run();
            fail(reason);
        } catch (InvalidParameterValueException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(reason));
        }
    }

    @Test
    public void allQualifiedCombinationsRequireExactHostSupport() {
        for (String key : new String[]{"RBD/raw/off", "RBD/raw/full", "GFS2/raw/off", "GFS2/raw/falloc",
                "GFS2/raw/full", "GFS2/qcow2/metadata", "GFS2/qcow2/falloc", "GFS2/qcow2/full",
                "LOCAL/raw/off", "LOCAL/qcow2/metadata"}) {
            String[] fields = key.split("/");
            Volume volume = source(fields[1]);
            Map<String, String> details = verified(fields[0], fields[1], fields[2]);
            for (Long target : new Long[]{null, 3L}) {
                VolumeAllocationResizePlan plan = new VolumeAllocationResizePlan(volume, details, target, bytesFromGiB(200), fields[0]);
                assertEquals(Action.EXPAND, plan.action);
                assertEquals(target != null, plan.offeringChanged());
                assertEquals(bytesFromGiB(100), plan.extensionBytes());
                Set<String> offline = Set.of(key + "/OFFLINE");
                plan.requireCapability(Mode.OFFLINE, offline);
                plan.requireCapability(Mode.ONLINE, Set.of(key + "/ONLINE"));
                rejected("OFFLINE_RESIZE_REQUIRED", () -> plan.requireCapability(Mode.ONLINE, offline));
                rejected("STATE_UNKNOWN", () -> plan.requireCapability(Mode.UNKNOWN, offline));
                rejected("OPERATION_UNSUPPORTED", () -> plan.requireCapability(Mode.ONLINE, Set.of()));
                assertEquals(Action.METADATA, new VolumeAllocationResizePlan(volume, details, target, bytesFromGiB(100), null).action);
                rejected("SHRINK", () -> new VolumeAllocationResizePlan(volume, details, target, bytesFromGiB(50), fields[0]));
            }
        }
    }

    @Test
    public void rejectsMissingEvidenceWrongFormatAndIncompatibleBackend() {
        Volume v = source("raw");
        Map<String, String> details = verified("GFS2", "raw", "falloc");
        long size = bytesFromGiB(200);
        rejected("EVIDENCE", () -> new VolumeAllocationResizePlan(v, VolumeAllocationPolicy.request("off", "raw", null), null, size, "RBD"));
        rejected("EVIDENCE", () -> new VolumeAllocationResizePlan(source("qcow2"), details, null, size, "GFS2"));
        rejected("RESIZE_UNSUPPORTED", () -> new VolumeAllocationResizePlan(v, details, null, size, "RBD"));
        rejected("SIZE_INVALID", () -> new VolumeAllocationResizePlan(v, details, null, 0, "GFS2"));
        assertEquals(Action.LEGACY, new VolumeAllocationResizePlan(v, Map.of(), null, size, null).action);
    }

    @Test
    public void validatesBeforeConversion() {
        for (long invalid : new long[]{-1, 0, 1L << 33, (1L << 34) + 1, Long.MAX_VALUE}) {
            rejected("SIZE_INVALID", () -> bytesFromGiB(invalid));
        }
        assertEquals(Long.MAX_VALUE >>> 30, bytesFromGiB(Long.MAX_VALUE >>> 30) >>> 30);
    }
}
