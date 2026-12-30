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

/** Idempotent, absolute libvirt throttle settings. No disk size or storage mutation. */
public final class ApplyVolumeQosCommand extends Command {
    public String poolUuid, path, vmName;
    public long readBytes, writeBytes, readIops, writeIops;

    private ApplyVolumeQosCommand() { }

    public ApplyVolumeQosCommand(String poolUuid, String path, String vmName, long readBytes,
                                 long writeBytes, long readIops, long writeIops) {
        this.poolUuid = poolUuid;
        this.path = path;
        this.vmName = vmName;
        this.readBytes = readBytes;
        this.writeBytes = writeBytes;
        this.readIops = readIops;
        this.writeIops = writeIops;
    }

    @Override
    public boolean executeInSequence() {
        return true;
    }
}
