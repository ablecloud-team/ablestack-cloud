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
import java.util.Set;

import com.cloud.exception.InvalidParameterValueException;

/** Immutable decision shared by offering changes and direct resizes. Never accept policy from a caller. */
public final class VolumeAllocationResizePlan {
    public enum Action { LEGACY, METADATA, EXPAND }
    public enum Mode { OFFLINE, ONLINE, UNKNOWN }

    private static final Map<String, Set<String>> POLICIES = Map.of(
            "RBD/raw", Set.of("off", "full"),
            "GFS2/raw", Set.of("off", "falloc", "full"),
            "GFS2/qcow2", Set.of("metadata", "falloc", "full"),
            "LOCAL/raw", Set.of("off"),
            "LOCAL/qcow2", Set.of("metadata"));

    public final long volumeId;
    public final Long poolId;
    public final Long currentOfferingId;
    public final Long targetOfferingId;
    public final long currentBytes;
    public final long targetBytes;
    public final String backend;
    public final String format;
    public final String policy;
    public final Action action;

    public static long bytesFromGiB(long gib) {
        if (gib <= 0 || gib > (Long.MAX_VALUE >>> 30)) {
            throw new InvalidParameterValueException("ALLOCATION_SIZE_INVALID: positive GiB within signed byte range required");
        }
        return gib << 30;
    }

    public VolumeAllocationResizePlan(Volume volume, Map<String, String> details, Long offeringId,
                                     long targetBytes, String backend) {
        volumeId = volume.getId();
        poolId = volume.getPoolId();
        currentOfferingId = volume.getDiskOfferingId();
        targetOfferingId = offeringId == null ? currentOfferingId : offeringId;
        currentBytes = volume.getSize();
        this.targetBytes = targetBytes;
        this.backend = backend;
        Map<String, String> intent = VolumeAllocationLifecycle.intent(details);
        format = intent.get(VolumeAllocationPolicy.FORMAT);
        policy = intent.get(VolumeAllocationPolicy.POLICY);
        if (intent.isEmpty()) {
            action = Action.LEGACY;
            return;
        }
        if (currentBytes <= 0 || targetBytes <= 0) {
            throw new InvalidParameterValueException("ALLOCATION_SIZE_INVALID");
        }
        if (targetBytes < currentBytes) {
            throw new InvalidParameterValueException("ALLOCATION_SHRINK_UNSUPPORTED");
        }
        VolumeAllocationLifecycle.requireMetadataOnly(details, currentBytes, currentBytes,
                volume.getFormat() == null ? null : volume.getFormat().toString());
        action = currentBytes == targetBytes ? Action.METADATA : Action.EXPAND;
        if (action == Action.EXPAND && (poolId == null ||
                !POLICIES.getOrDefault(backend + "/" + format, Set.of()).contains(policy))) {
            throw new InvalidParameterValueException("ALLOCATION_RESIZE_UNSUPPORTED: incompatible pool, format or policy");
        }
    }

    public boolean offeringChanged() {
        return !Objects.equals(currentOfferingId, targetOfferingId);
    }

    public long extensionBytes() {
        return action == Action.EXPAND ? targetBytes - currentBytes : 0;
    }

    /** Only capabilities for the current host and pool may be supplied here. */
    public void requireCapability(Mode mode, Set<String> capabilities) {
        if (action != Action.EXPAND) {
            return;
        }
        String key = backend + "/" + format + "/" + policy + "/";
        if (mode == null || mode == Mode.UNKNOWN || capabilities == null) {
            throw new InvalidParameterValueException("ALLOCATION_RESIZE_STATE_UNKNOWN");
        }
        if (!capabilities.contains(key + mode)) {
            if (mode == Mode.ONLINE && capabilities.contains(key + Mode.OFFLINE)) {
                throw new InvalidParameterValueException("OFFLINE_RESIZE_REQUIRED");
            }
            throw new InvalidParameterValueException("ALLOCATION_OPERATION_UNSUPPORTED: physical resize");
        }
    }
}
