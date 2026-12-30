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
package com.cloud.hypervisor.kvm.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.cloud.storage.Storage;

public final class LocalVolumeAllocation extends Gfs2VolumeAllocation {
    // Distinct local pools can point into the same filesystem on one Agent.
    private static final Map<Long, Long> RESERVED = new java.util.HashMap<>();

    static synchronized void reserve(long device, long free, long bytes) throws IOException {
        long existing = RESERVED.getOrDefault(device, 0L);
        if (bytes <= 0 || free < existing || free - existing < bytes) {
            throw new IOException("LOCAL_RESIZE_CAPACITY");
        }
        RESERVED.put(device, existing + bytes);
    }

    static synchronized void release(long device, long bytes) {
        RESERVED.compute(device, (key, total) -> total == bytes ? null : total - bytes);
    }

    @Override
    public AutoCloseable reserveLive(KVMStoragePool pool, long bytes, boolean thick) throws IOException {
        Path directory = root(pool);
        long device = (long) Files.getAttribute(directory, "unix:dev");
        reserve(device, Files.getFileStore(directory).getUsableSpace(), bytes);
        return () -> release(device, bytes);
    }

    @Override
    public void expandOffline(KVMStoragePool pool, com.cloud.agent.api.storage.ExpandVolumeCommand cmd) throws IOException {
        Path directory = root(pool);
        long device = (long) Files.getAttribute(directory, "unix:dev");
        long bytes = Math.subtractExact(cmd.targetBytes, cmd.currentBytes);
        reserve(device, Files.getFileStore(directory).getUsableSpace(), bytes);
        try {
            super.expandOffline(pool, cmd);
        } finally {
            release(device, bytes);
        }
    }

    @Override
    protected String backend() {
        return "LOCAL";
    }

    @Override
    protected Path root(KVMStoragePool pool) throws IOException {
        return requireStorageRoot(pool, Storage.StoragePoolType.Filesystem, List.of("xfs", "ext4"));
    }

    @Override
    protected Map<String, String> supportedMethods(String format, String operation) {
        if (!List.of("create", "copy").contains(operation)) {
            return Map.of();
        }
        if ("raw".equals(format)) {
            return Map.of("off", "qemu-preallocation-off");
        }
        if ("qcow2".equals(format)) {
            return Map.of("metadata", "qemu-preallocation-metadata");
        }
        return Map.of();
    }
}
