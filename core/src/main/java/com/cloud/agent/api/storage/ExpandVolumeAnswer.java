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

import java.util.Objects;

import com.cloud.agent.api.Answer;

public final class ExpandVolumeAnswer extends Answer {
    private int version;
    private String operationId, poolUuid, format, policy, backend;
    private long attempt;
    private boolean probe, online, peerOnly;
    public String imageId, method;
    public long beforeBytes, afterBytes;
    public Long allocatedBytes;
    public boolean guestRescan;

    private ExpandVolumeAnswer() { }

    public ExpandVolumeAnswer(ExpandVolumeCommand cmd, String imageId, long before, long after, String method,
                              Long allocated, boolean guestRescan) {
        super(cmd, true, null);
        version = ExpandVolumeCommand.VERSION;
        operationId = cmd.operationId;
        attempt = cmd.attempt;
        poolUuid = cmd.poolUuid;
        format = cmd.format;
        policy = cmd.policy;
        backend = cmd.backend;
        probe = cmd.probe;
        online = cmd.online;
        peerOnly = cmd.peerOnly;
        this.imageId = imageId;
        beforeBytes = before;
        afterBytes = after;
        this.method = method;
        allocatedBytes = allocated;
        this.guestRescan = guestRescan;
    }

    public boolean matches(ExpandVolumeCommand cmd) {
        return getResult() && version == ExpandVolumeCommand.VERSION && version == cmd.version
                && operationId != null && operationId.equals(cmd.operationId) && attempt == cmd.attempt
                && probe == cmd.probe && online == cmd.online && peerOnly == cmd.peerOnly && cmd.poolUuid.equals(poolUuid)
                && cmd.format.equals(format) && cmd.policy.equals(policy) && cmd.backend.equals(backend)
                && imageId != null && !imageId.isBlank() && (probe || Objects.equals(cmd.imageId, imageId))
                && beforeBytes == cmd.currentBytes && afterBytes == (probe ? cmd.currentBytes : cmd.targetBytes)
                && (allocatedBytes == null || allocatedBytes >= 0) && method != null && !method.isBlank();
    }
}
