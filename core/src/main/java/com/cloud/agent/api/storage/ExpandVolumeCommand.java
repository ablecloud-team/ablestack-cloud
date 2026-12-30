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
package com.cloud.agent.api.storage;

import com.cloud.agent.api.Command;
import com.cloud.storage.VolumeAllocationResizePlan;

/** Separate wire type: an older Agent must never interpret a policy-preserving request as a legacy resize. */
public final class ExpandVolumeCommand extends Command {
    public static final int VERSION = 1;
    public static final String CAPABILITY = "expand-v1";
    public static final String PROBE = "probe-v1";

    public int version;
    public String operationId, poolUuid, path, imageId, vmName, backend, format, policy;
    public long attempt, hostId, volumeId, currentBytes, targetBytes;
    public boolean online, probe;
    // A non-owner GFS2 host can verify the inode and local descriptors only.
    public boolean peerOnly;

    private ExpandVolumeCommand() { }

    public ExpandVolumeCommand(VolumeAllocationResizePlan plan, String poolUuid, long hostId, String path,
                               String vmName, boolean online, String operationId, long attempt, String imageId) {
        version = VERSION;
        this.poolUuid = poolUuid;
        this.hostId = hostId;
        this.path = path;
        this.vmName = vmName;
        this.online = online;
        this.operationId = operationId;
        this.attempt = attempt;
        this.imageId = imageId;
        probe = imageId == null;
        volumeId = plan.volumeId;
        backend = plan.backend;
        format = plan.format;
        policy = plan.policy;
        currentBytes = plan.currentBytes;
        targetBytes = plan.targetBytes;
    }

    @Override public boolean executeInSequence() { return true; }
}
