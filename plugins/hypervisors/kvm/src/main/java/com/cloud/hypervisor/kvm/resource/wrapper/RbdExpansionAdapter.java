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
package com.cloud.hypervisor.kvm.resource.wrapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.libvirt.Domain;
import com.cloud.agent.api.storage.ExpandVolumeCommand;
import com.cloud.hypervisor.kvm.resource.LibvirtDomainXMLParser;
import com.cloud.hypervisor.kvm.resource.wrapper.LibvirtExpandVolumeCommandWrapper.Observation;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;
import com.cloud.hypervisor.kvm.storage.RbdVolumeAllocation;

final class RbdExpansionAdapter implements LibvirtExpandVolumeCommandWrapper.Adapter {
    private final RbdVolumeAllocation rbd = new RbdVolumeAllocation();

    @Override
    public Map<String, String> capabilities(KVMStoragePool pool, String format) {
        try {
            if ("raw".equals(format) && rbd.supportsThinExpansion(pool)) {
                var methods = new java.util.HashMap<String, String>();
                methods.put("RBD/raw/off/OFFLINE", ExpandVolumeCommand.CAPABILITY);
                methods.put("RBD/raw/off/ONLINE", ExpandVolumeCommand.CAPABILITY);
                if (rbd.supportsFullExpansion(pool)) {
                    methods.put("RBD/raw/full/OFFLINE", ExpandVolumeCommand.CAPABILITY);
                    methods.put("RBD/raw/full/ONLINE", ExpandVolumeCommand.CAPABILITY);
                }
                return methods;
            }
        } catch (IOException | RuntimeException unavailable) {
            return Map.of();
        }
        return Map.of();
    }

    private static final class Mapping {
        final String label;
        final Path sys;
        final Path device;
        final String watcher;

        Mapping(KVMStoragePool pool, String path, String identity, Domain domain) throws Exception {
            device = Path.of("/dev/rbd", pool.getSourceDir(), path).toRealPath();
            if (!device.toString().matches("/dev/rbd[0-9]+")) {
                throw new IOException("Not a kernel RBD device");
            }
            sys = Path.of("/sys/class/block", device.getFileName().toString(), "device").toRealPath();
            String key = "rbd:" + value("cluster_fsid") + ":" + value("pool") + ":default:" + value("image_id");
            if (!key.equals(identity) || !path.equals(value("name")) || !value("pool_ns").isEmpty()
                    || !"-".equals(value("current_snap"))) {
                throw new IOException("RBD mapping changed");
            }
            watcher = value("client_addr");
            LibvirtDomainXMLParser parser = new LibvirtDomainXMLParser();
            if (!parser.parseDomainXML(domain.getXMLDesc(0))) {
                throw new IOException("Cannot inspect active disks");
            }
            String match = null;
            for (var disk : parser.getDisks()) {
                String source = disk.getDiskPath();
                if (source != null && source.startsWith("/dev/rbd") && Files.isSameFile(Path.of(source), device)) {
                    if (match != null) {
                        throw new IOException("Ambiguous disk binding");
                    }
                    match = disk.getDiskLabel();
                }
            }
            var job = match == null || match.isBlank() ? null : domain.getBlockJobInfo(match, 0);
            if (match == null || match.isBlank() || job != null && (job.type != 0 || job.end != 0 || job.cur != 0)) {
                throw new IOException("Missing or busy domain disk");
            }
            label = match;
        }

        String value(String name) throws IOException {
            return Files.readString(sys.resolve(name)).trim();
        }

        long bytes() throws IOException {
            return Long.parseLong(value("size"));
        }
    }

    @Override
    public Observation inspect(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        var image = rbd.inspectImportImage(pool, cmd.path);
        if (image.sourceKey() == null || image.hasParent() || image.hasWatchers() != cmd.online) {
            throw new IOException("Unqualified RBD image");
        }
        Mapping mapping = cmd.online ? new Mapping(pool, cmd.path, image.sourceKey(), domain) : null;
        if (mapping != null && (mapping.bytes() != image.size() || domain.blockInfo(mapping.label).getCapacity() != image.size())) {
            throw new IOException("Domain or mapping size mismatch");
        }
        long used = rbd.inspectExpansion(pool, cmd.path, image.identity(), mapping == null ? null : mapping.watcher, image.size());
        return new Observation(image.sourceKey(), image.size(), used, "full".equals(cmd.policy) ? "rbd-thick-range" : "rbd-thin", cmd.online);
    }

    @Override
    public void expand(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        if (cmd.online) {
            try (var guard = com.cloud.hypervisor.kvm.resource.KvmVmOperationGuard.begin(domain, "volume-resize")) {
                resize(pool, cmd, domain);
            }
        } else {
            resize(pool, cmd, domain);
        }
    }

    private void resize(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain) throws Exception {
        Mapping mapping = cmd.online ? new Mapping(pool, cmd.path, cmd.imageId, domain) : null;
        if (mapping != null && (mapping.bytes() != cmd.currentBytes
                || domain.blockInfo(mapping.label).getCapacity() != cmd.currentBytes)) {
            throw new IOException("Stale live RBD disk");
        }
        String watcher = mapping == null ? null : mapping.watcher;
        boolean full = "full".equals(cmd.policy);
        if (full && mapping == null) {
            rbd.expandFull(pool, cmd.path, cmd.imageId, cmd.currentBytes, cmd.targetBytes);
            return;
        }
        if (full) {
            rbd.requireLiveCapacity(pool, cmd.targetBytes - cmd.currentBytes);
        } else if (!"off".equals(cmd.policy)) {
            throw new IOException("Unsupported RBD expansion");
        }
        rbd.expandThin(pool, cmd.path, cmd.imageId, cmd.currentBytes, cmd.targetBytes, watcher);
        if (mapping != null) {
            for (int i = 0; i < 100 && mapping.bytes() != cmd.targetBytes; i++) {
                Thread.sleep(100);
            }
            Mapping fresh = new Mapping(pool, cmd.path, cmd.imageId, domain);
            if (fresh.bytes() != cmd.targetBytes || !mapping.label.equals(fresh.label) || !mapping.sys.equals(fresh.sys)) {
                throw new IOException("RBD device did not converge");
            }
            if (full) {
                // A second exclusive librbd client can cause guest EROFS. Keep the
                // sole KRBD mapping and populate only the not-yet-published range.
                populate(pool, cmd, domain, fresh);
                rbd.proveLiveRange(pool, cmd.path, cmd.imageId, cmd.currentBytes, cmd.targetBytes);
            }
            domain.blockResize(fresh.label, cmd.targetBytes >>> 10, 0);
        }
    }

    private void populate(KVMStoragePool pool, ExpandVolumeCommand cmd, Domain domain, Mapping mapping) throws Exception {
        try (var device = java.nio.channels.FileChannel.open(mapping.device, java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            var zeros = java.nio.ByteBuffer.allocateDirect(4 << 20);
            long offset = cmd.currentBytes;
            while (offset < cmd.targetBytes) {
                var now = new Mapping(pool, cmd.path, cmd.imageId, domain);
                if (!mapping.device.equals(now.device) || !mapping.watcher.equals(now.watcher) || !mapping.label.equals(now.label)
                        || now.bytes() != cmd.targetBytes || domain.blockInfo(now.label).getCapacity() != cmd.currentBytes) {
                    throw new IOException("Live RBD binding changed before allocation");
                }
                long end = offset + Math.min(64L << 20, cmd.targetBytes - offset);
                while (offset < end) {
                    zeros.clear().limit((int) Math.min(end - offset, zeros.capacity()));
                    int written = device.write(zeros, offset);
                    if (written <= 0) {
                        throw new IOException("Incomplete RBD write");
                    }
                    offset += written;
                }
                device.force(false);
            }
        }
    }
}
