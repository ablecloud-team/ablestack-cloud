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
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.hypervisor.kvm.resource.LibvirtStoragePoolDef;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.script.Script;

final class SecondaryNfsMount {
    private static final Logger LOGGER = LogManager.getLogger(SecondaryNfsMount.class);
    private static final Duration MOUNT_TIMEOUT = Duration.ofSeconds(12);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(15);

    private final ConcurrentMap<String, Long> retryAfter = new ConcurrentHashMap<>();

    boolean ensureMounted(String poolId, LibvirtStoragePoolDef definition, Path target) {
        if (definition == null || definition.getPoolType() != LibvirtStoragePoolDef.PoolType.NETFS
                || definition.getTargetPath() == null || !target.equals(Path.of(definition.getTargetPath()).normalize())
                || definition.getSourceHost() == null || definition.getSourceDir() == null) {
            throw new CloudRuntimeException("Cannot verify the configured NFS source for secondary pool " + poolId);
        }
        String source = nfsSource(definition.getSourceHost(), definition.getSourceDir());
        try {
            if (checkExisting(target, source)) {
                retryAfter.remove(poolId);
                return false;
            }
            long now = System.nanoTime();
            Long retry = retryAfter.get(poolId);
            if (retry != null && now - retry < 0) {
                throw new CloudRuntimeException("Secondary NFS pool " + poolId + " is waiting to retry its mount");
            }
            if (!target.toRealPath().equals(target)) {
                throw new CloudRuntimeException("Unexpected secondary NFS mount path " + target);
            }
            try (DirectoryStream<Path> contents = Files.newDirectoryStream(target)) {
                if (contents.iterator().hasNext()) {
                    throw new CloudRuntimeException("Secondary NFS mount directory is not empty: " + target);
                }
            }
            if (checkExisting(target, source)) {
                return false;
            }
            retryAfter.put(poolId, now + MOUNT_TIMEOUT.plus(RETRY_DELAY).toNanos());
            Script mount = new Script("/usr/bin/mount", MOUNT_TIMEOUT.toMillis(), LOGGER);
            mount.add("-t", "nfs");
            String options = String.join(",", definition.getNfsMountOpts());
            String port = definition.getSourcePort() > 0 ? ",port=" + definition.getSourcePort() : "";
            mount.add("-o", (options.isEmpty() ? "" : options + ",") + "fg,retry=0" + port);
            mount.add("--");
            mount.add(source);
            mount.add(target.toString());
            if (mount.execute() != null || !checkExisting(target, source)) {
                throw new CloudRuntimeException("Unable to mount secondary NFS pool " + poolId + " from " + source
                        + "; check the NFS server and export");
            }
            retryAfter.remove(poolId);
            LOGGER.info("Restored secondary NFS pool {} from {} at {}", poolId, source, target);
            return true;
        } catch (IOException e) {
            throw new CloudRuntimeException("Unable to verify secondary NFS pool " + poolId + " at " + target, e);
        }
    }

    static boolean checkExisting(Path target, String source) throws IOException {
        Optional<HostStorageMount.Entry> mount = HostStorageMount.find(target);
        if (mount.isEmpty()) {
            return false;
        }
        HostStorageMount.Entry entry = mount.get();
        if (!entry.isNfs() || !normalizeSource(source).equals(normalizeSource(entry.source))) {
            throw new CloudRuntimeException("Unexpected filesystem or export mounted at " + target);
        }
        return true;
    }

    static String nfsSource(String host, String path) {
        String server = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return normalizeSource(server + ":" + path);
    }

    private static String normalizeSource(String source) {
        int export = source.indexOf(":/");
        if (export < 0) {
            return source;
        }
        String host = source.substring(0, export);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        String path = Path.of(source.substring(export + 1)).normalize().toString();
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + path;
    }
}
