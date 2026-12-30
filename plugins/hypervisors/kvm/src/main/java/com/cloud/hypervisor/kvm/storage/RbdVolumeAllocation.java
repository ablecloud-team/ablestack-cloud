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
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.cloudstack.storage.to.VolumeObjectTO;
import org.apache.cloudstack.utils.qemu.QemuImg.PhysicalDiskFormat;
import com.cloud.storage.Storage;
import com.cloud.agent.api.RbdLiveDiskCommand;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.script.OutputInterpreter;
import com.cloud.utils.script.Script;
import com.google.gson.JsonObject;
import com.cloud.agent.api.PhysicalStorageCapacity;
import com.google.gson.JsonParser;

/** RBD RAW creation-time allocation, never a persistent reservation or a COW clone. */
public class RbdVolumeAllocation {
    private static final Object KRBD_MAPPING_LOCK = new Object();
    static final String RECEIPT = "cloudstack.allocation.v1";
    private static final long DEFAULT_TIMEOUT = 3_600_000;

    interface Runner {
        String run(List<String> arguments, long timeout);
    }

    private final Runner runner;

    public RbdVolumeAllocation() {
        this((arguments, timeout) -> {
            Script script = new Script(arguments.get(0), timeout);
            script.setAvoidLoggingCommand(true);
            for (int i = 1; i < arguments.size(); i++) {
                script.add(arguments.get(i));
            }
            OutputInterpreter.AllLinesParser output = new OutputInterpreter.AllLinesParser();
            String error = script.execute(output);
            if (error != null) {
                throw new CloudRuntimeException("RBD_ALLOCATION_COMMAND_FAILED: " + error);
            }
            return output.getLines() == null ? "" : output.getLines();
        });
    }

    RbdVolumeAllocation(Runner runner) {
        this.runner = runner;
    }

    public PhysicalStorageCapacity readAdmissionCapacity(KVMStoragePool pool) throws IOException {
        try (Context context = new Context(pool, 4_000, true)) {
            String dataPool = pool.getDetails() == null ? null : pool.getDetails().get(KVMPhysicalDisk.RBD_DEFAULT_DATA_POOL);
            String poolName = dataPool == null || dataPool.isBlank() ? pool.getSourceDir() : dataPool;
            JsonObject usage = json(context.ceph("df", "detail", "--format", "json"));
            JsonObject health = json(context.ceph("status", "--format", "json"));
            return parseAdmissionCapacity(poolName, usage, health);
        }
    }

    static PhysicalStorageCapacity parseAdmissionCapacity(String pool, JsonObject usage, JsonObject status) {
        String fsid = status.get("fsid").getAsString();
        JsonObject health = status.getAsJsonObject("health");
        JsonObject checks = health.getAsJsonObject("checks");
        boolean full = checks.keySet().stream().anyMatch(check -> check.endsWith("_FULL") ||
                check.endsWith("_NEARFULL") || check.endsWith("_BACKFILLFULL"));
        for (com.google.gson.JsonElement item : usage.getAsJsonArray("pools")) {
            JsonObject entry = item.getAsJsonObject();
            if (!pool.equals(entry.get("name").getAsString())) {
                continue;
            }
            JsonObject stats = entry.getAsJsonObject("stats");
            long stored = stats.get("stored").getAsLong();
            long maxAvailable = stats.get("max_avail").getAsLong();
            long raw = stats.get("bytes_used").getAsLong();
            long quota = stats.get("quota_bytes").getAsLong();
            long available = quota == 0 ? maxAvailable : Math.min(maxAvailable, Math.max(0, quota - stored));
            return new PhysicalStorageCapacity(PhysicalStorageCapacity.Source.CEPH, fsid,
                    Math.addExact(stored, available), stored, available, quota, raw, !full);
        }
        throw new CloudRuntimeException("Ceph capacity is missing for the selected pool.");
    }

    void requireCloneVolumeAbsent(String uuid, KVMStoragePool pool) throws IOException {
        try (Context context = new Context(pool, 60_000)) {
            List<String> images = new com.google.gson.Gson().fromJson(context.rbd("ls", "--pool", pool.getSourceDir(), "--format", "json"),
                    new com.google.gson.reflect.TypeToken<List<String>>() { }.getType());
            if (images == null || images.stream().anyMatch(name -> name.contains(uuid)))
                throw new CloudRuntimeException("Clone image or temporary RBD image remains");
            com.google.gson.JsonArray trash = new JsonParser().parse(context.rbd("trash", "ls", pool.getSourceDir(), "--format", "json")).getAsJsonArray();
            for (com.google.gson.JsonElement entry : trash) {
                if (entry.getAsJsonObject().get("name").getAsString().contains(uuid))
                    throw new CloudRuntimeException("Clone image remains in RBD trash");
            }
            com.google.gson.JsonArray maps = new JsonParser().parse(context.rbd("device", "list", "--format", "json")).getAsJsonArray();
            for (com.google.gson.JsonElement entry : maps) {
                if (uuid.equals(entry.getAsJsonObject().get("name").getAsString()))
                    throw new CloudRuntimeException("Clone RBD device is still mapped");
            }
        }
    }

    /** Credentials remain in a mode-0600 temporary config, never in the export receipt. */
    VolumeObjectTO exportVolume(VolumeObjectTO source, KVMStoragePool pool, Path directory, long timeout, boolean requireIdle) throws IOException {
        if (pool.getType() != Storage.StoragePoolType.RBD || source.getFormat() != Storage.ImageFormat.RAW ||
                source.getPath() == null || !source.getPath().matches("[A-Za-z0-9_.-]+")) {
            throw new CloudRuntimeException("VOLUME_EXPORT_RBD_SOURCE_INVALID");
        }
        VolumeObjectTO result = null;
        try (Context context = new Context(pool, timeout)) {
            String image = pool.getSourceDir() + "/" + source.getPath();
            JsonObject before = exportIdentity(context.rbd("info", image, "--format", "json"));
            if (requireIdle) {
                requireNoWatchers(context, image);
            }
            result = new VerifiedVolumeExport((command, remaining) -> context.run(command.toArray(new String[0])))
                    .export(source, pool.getUuid(), context.uri(image), directory, timeout);
            if (!before.equals(exportIdentity(context.rbd("info", image, "--format", "json")))) {
                throw new CloudRuntimeException("VOLUME_EXPORT_RBD_SOURCE_CHANGED");
            }
            if (requireIdle) {
                requireNoWatchers(context, image);
            }
            return result;
        } catch (RuntimeException | IOException failure) {
            if (result != null) { Files.deleteIfExists(directory.resolve(result.getPath())); }
            throw failure;
        }
    }

    private static void requireNoWatchers(Context context, String image) {
        JsonObject status = json(context.rbd("status", image, "--format", "json"));
        if (status.getAsJsonArray("watchers") == null || status.getAsJsonArray("watchers").size() != 0) {
            throw new CloudRuntimeException("CLONE_RBD_SOURCE_BUSY: stop active clients of the source image before copying");
        }
    }

    public void updateMigrationMapping(VolumeObjectTO volume, KVMStoragePool pool, RbdLiveDiskCommand.Action action) throws IOException {
        updateKrbdMapping(pool, volume.getPath(), volume.getSize(), action);
    }

    public String mapKrbdDisk(KVMPhysicalDisk disk) throws IOException {
        return updateKrbdMapping(disk.getPool(), disk.getName(), disk.getVirtualSize(), RbdLiveDiskCommand.Action.Map).toString();
    }

    public void unmapKrbdDisk(KVMPhysicalDisk disk) throws IOException {
        updateKrbdMapping(disk.getPool(), disk.getName(), disk.getVirtualSize(), RbdLiveDiskCommand.Action.Release);
    }

    public Path updateKrbdMapping(KVMStoragePool pool, String name, Long size, RbdLiveDiskCommand.Action action) throws IOException {
        if (name == null || !name.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") || size == null || size <= 0) {
            throw new CloudRuntimeException("KRBD_IMAGE_INVALID");
        }
        try (Context context = new Context(pool, 30_000)) {
            String image = pool.getSourceDir() + "/" + name;
            Path alias = Path.of("/dev/rbd", image);
            String fsid = UUID.fromString(context.run("ceph", "--conf", context.config.toString(), "--id", context.user, "fsid").trim()).toString();
            synchronized (KRBD_MAPPING_LOCK) {
                if (action == RbdLiveDiskCommand.Action.Map && Files.notExists(alias)) {
                    context.rbd("device", "map", image, "--device-type", "krbd");
                }
                if (action == RbdLiveDiskCommand.Action.Release && Files.notExists(alias)) {
                    return null;
                }
                Path mapped = alias.toRealPath();
                verifyKrbdMapping(pool.getSourceDir(), name, fsid, size, mapped);
                if (action == RbdLiveDiskCommand.Action.Release) {
                    context.rbd("device", "unmap", mapped.toString(), "--device-type", "krbd");
                    if (!Files.notExists(alias)) {
                        throw new CloudRuntimeException("KRBD_RELEASE_UNVERIFIED");
                    }
                }
                return mapped;
            }
        }
    }

    private static void verifyKrbdMapping(String pool, String image, String fsid, long size, Path mapped) throws IOException {
        String device = mapped.toString();
        if (!device.matches("/dev/rbd[0-9]+")) {
            throw new CloudRuntimeException("KRBD_DEVICE_INVALID");
        }
        Path sysfs = Path.of("/sys/bus/rbd/devices", device.substring("/dev/rbd".length()));
        if (!fsid.equals(Files.readString(sysfs.resolve("cluster_fsid")).trim()) ||
                !pool.equals(Files.readString(sysfs.resolve("pool")).trim()) ||
                !image.equals(Files.readString(sysfs.resolve("name")).trim()) ||
                !Files.readString(sysfs.resolve("pool_ns")).isBlank() ||
                !"-".equals(Files.readString(sysfs.resolve("current_snap")).trim()) ||
                size != Long.parseLong(Files.readString(sysfs.resolve("size")).trim())) {
            throw new CloudRuntimeException("KRBD_MAPPING_UNVERIFIED");
        }
    }

    public static final class ImportImage {
        private final String identity;
        private final long size;
        private final boolean hasWatchers;
        private final boolean hasParent;
        private final String sourceKey;

        ImportImage(String identity, long size, boolean hasWatchers, boolean hasParent, String sourceKey) {
            this.identity = identity;
            this.sourceKey = sourceKey;
            this.size = size;
            this.hasWatchers = hasWatchers;
            this.hasParent = hasParent;
        }

        public String identity() {
            return identity;
        }

        public long size() {
            return size;
        }

        public boolean hasWatchers() {
            return hasWatchers;
        }

        public String sourceKey() {
            return sourceKey;
        }

        public boolean hasParent() {
            return hasParent;
        }
    }

    /** Inspect an existing image and its current watchers without mapping or modifying it. */
    public ImportImage inspectImportImage(KVMStoragePool pool, String name) {
        if (pool.getType() != Storage.StoragePoolType.RBD || name == null || !name.matches("[A-Za-z0-9_.-]+")) {
            throw new CloudRuntimeException("Unsupported RBD import source");
        }
        try (Context context = new Context(pool, 30_000, true)) {
            String image = pool.getSourceDir() + "/" + name;
            JsonObject info = json(context.rbd("info", image, "--format", "json"));
            String id = info.get("id").getAsString();
            long size = info.get("size").getAsLong();
            if (!id.matches("[a-zA-Z0-9_-]+") || size <= 0) {
                throw new CloudRuntimeException("RBD image identity or size is unavailable");
            }
            JsonObject status = json(context.rbd("status", image, "--format", "json"));
            boolean active = status.getAsJsonArray("watchers").size() > 0;
            JsonObject current = json(context.rbd("info", image, "--format", "json"));
            if (!id.equals(current.get("id").getAsString()) || size != current.get("size").getAsLong()) {
                throw new CloudRuntimeException("RBD image changed during inspection");
            }
            String key = null;
            try {
                String fsid = java.util.UUID.fromString(
                        context.run("ceph", "--conf", context.config.toString(), "--id", context.user, "fsid").trim()).toString();
                key = "rbd:" + fsid + ":" + pool.getSourceDir() + ":default:" + id;
            } catch (RuntimeException unavailable) {
                // Legacy volume inspection remains usable when this client cannot query the FSID.
            }
            return new ImportImage("rbd:" + id, size, active, info.has("parent") && !info.get("parent").isJsonNull(), key);
        } catch (IOException | RuntimeException error) {
            if ("RBD image changed during inspection".equals(error.getMessage())) {
                throw new CloudRuntimeException(error.getMessage());
            }
            throw new CloudRuntimeException("Unable to inspect the RBD source or its active clients");
        }
    }

    private static JsonObject exportIdentity(String value) {
        JsonObject info = json(value);
        info.remove("access_timestamp"); // Read access is expected and does not modify image contents.
        return info;
    }

    /** Read-only offline inspection using the pool's credentials, never a fabricated local RBD path. */
    public com.google.gson.JsonElement inspectOfflineRawImage(VolumeObjectTO volume, KVMStoragePool pool) {
        if (pool.getType() != Storage.StoragePoolType.RBD || volume.getFormat() != Storage.ImageFormat.RAW ||
                volume.requiresEncryption() || volume.getEncryptFormat() != null || volume.getSize() == null ||
                volume.getSize() <= 0 || volume.getPath() == null || !volume.getPath().matches("[A-Za-z0-9_.-]+")) {
            throw new CloudRuntimeException("RBD_TRACKING_INSPECTION_UNSUPPORTED: known unencrypted RAW image required");
        }
        try (Context context = new Context(pool, 30_000)) {
            String image = pool.getSourceDir() + "/" + volume.getPath();
            JsonObject rbdInfo = json(context.rbd("info", image, "--format", "json"));
            if (rbdInfo.get("size").getAsLong() != volume.getSize()) {
                throw new CloudRuntimeException("RBD_TRACKING_INSPECTION_FAILED: image size mismatch");
            }
            com.google.gson.JsonElement chain = new JsonParser().parse(context.run("qemu-img", "info", "--output=json",
                    "--backing-chain", "-f", "raw", context.uri(image)));
            if (!chain.isJsonArray() || chain.getAsJsonArray().size() != 1) {
                throw new CloudRuntimeException("RBD_TRACKING_INSPECTION_FAILED: invalid RAW backing chain");
            }
            JsonObject info = chain.getAsJsonArray().get(0).getAsJsonObject();
            if (!"raw".equals(info.get("format").getAsString()) || info.get("virtual-size").getAsLong() != volume.getSize()) {
                throw new CloudRuntimeException("RBD_TRACKING_INSPECTION_FAILED: invalid RAW image");
            }
            return chain;
        } catch (IOException e) {
            throw new CloudRuntimeException("RBD_TRACKING_INSPECTION_FAILED: cannot create authenticated context", e);
        }
    }

    /** Non-mutating tool and pool authentication probe. Each operation must still verify its result. */
    public boolean supportsThinExpansion(KVMStoragePool pool) throws IOException {
        try (Context context = new Context(pool, 30_000)) {
            return context.run("rbd", "help", "resize").contains("--size")
                    && context.run("rbd", "help", "du").contains("--exact");
        }
    }

    public long inspectExpansion(KVMStoragePool pool, String name, String identity, String watcher, long size) throws IOException {
        try (Context context = new Context(pool, 60_000)) {
            String image = pool.getSourceDir() + "/" + name;
            if (watcher == null) {
                requireNoWatchers(context, image);
            } else {
                var watchers = json(context.rbd("status", image, "--format", "json")).getAsJsonArray("watchers");
                if (watchers.size() != 1 || !watcher.equals(watchers.get(0).getAsJsonObject().get("address").getAsString())) {
                    throw new CloudRuntimeException("RBD_RESIZE_WATCHER_MISMATCH");
                }
            }
            return expansionUsage(context.rbd("du", "--exact", image, "--format", "json"), name, identity, size);
        }
    }

    static long expansionUsage(String output, String name, String identity, long size) throws IOException {
        // Script merges stderr into stdout. Only this exact image-specific diagnostic is benign.
        String warning = "warning: fast-diff map is not enabled for " + name + ". operation may be slow.";
        String text = output.strip();
        if (text.startsWith(warning + "\n") || text.startsWith(warning + "\r\n")) {
            text = text.substring(warning.length()).stripLeading();
        }
        try (var reader = new com.google.gson.stream.JsonReader(new java.io.StringReader(text))) {
            var images = com.google.gson.internal.Streams.parse(reader).getAsJsonObject().getAsJsonArray("images");
            if (reader.peek() != com.google.gson.stream.JsonToken.END_DOCUMENT || images == null || images.size() != 1) {
                throw new IOException("RBD_RESIZE_USAGE_AMBIGUOUS");
            }
            var usage = images.get(0).getAsJsonObject();
            if (!name.equals(usage.get("name").getAsString()) || !identity.equals("rbd:" + usage.get("id").getAsString())
                    || usage.get("provisioned_size").getAsBigDecimal().longValueExact() != size
                    || usage.get("used_size").getAsBigDecimal().longValueExact() < 0) {
                throw new IOException("RBD_RESIZE_USAGE_INVALID");
            }
            return usage.get("used_size").getAsLong();
        } catch (RuntimeException invalid) {
            throw new IOException("RBD_RESIZE_USAGE_INVALID", invalid);
        }
    }

    private static final String THICK_EXPANSION = String.join("\n",
            "import sys, rados, rbd",
            "config,user,pool,name,identity,previous,target = sys.argv[1:]",
            "previous,target = int(previous),int(target)",
            "def require(ok):",
            "    if not ok:",
            "        raise RuntimeError('unverified RBD expansion')",
            "with rados.Rados(conffile=config, rados_id=user) as cluster, cluster.open_ioctx(pool) as io, rbd.Image(io,name) as image:",
            "    require('rbd:'+cluster.get_fsid()+':'+pool+':default:'+image.id() == identity)",
            "    require(image.features() & rbd.RBD_FEATURE_EXCLUSIVE_LOCK)",
            "    require(len(list(image.watchers_list())) == 1)",
            "    image.lock_acquire(rbd.RBD_LOCK_MODE_EXCLUSIVE)",
            "    def owned(size):",
            "        require(image.is_exclusive_lock_owner() and image.size() == size)",
            "        require(len(list(image.watchers_list())) == 1 and not list(image.list_snaps()))",
            "    owned(previous)",
            "    require(0 < previous < target)",
            "    image.resize(target, False)",
            "    pos = previous",
            "    while pos < target:",
            "        owned(target)",
            "        length = min(target-pos, 64 << 20)",
            "        image.write_zeroes(pos, length, rbd.RBD_WRITE_ZEROES_FLAG_THICK_PROVISION)",
            "        image.flush()",
            "        def extent(offset, count, exists):",
            "            global pos",
            "            require(exists and pos == offset and count > 0)",
            "            pos += count",
            "        end = pos + length",
            "        image.diff_iterate(pos, length, None, extent, whole_object=False)",
            "        require(pos == end)",
            "    owned(target)",
            "    print('allocated='+str(pos-previous))");

    public boolean supportsFullExpansion(KVMStoragePool pool) throws IOException {
        try (Context context = new Context(pool, 15000)) {
            return "ready".equals(context.run("python3", "-c", "import rados,rbd; "
                    + "print('ready' if rbd.RBD_WRITE_ZEROES_FLAG_THICK_PROVISION and "
                    + "all(hasattr(rbd.Image,m) for m in ('write_zeroes','diff_iterate','watchers_list','lock_acquire','is_exclusive_lock_owner')) else '')").strip());
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    // Hold the same image handle and exclusive lock across resize and allocation. Never
    // re-enter a partially grown image: pre-existing bytes may now contain guest data.
    public void expandFull(KVMStoragePool pool, String name, String expectedKey, long current, long target) throws IOException {
        if (current <= 0 || target <= current || target % (1L << 20) != 0) {
            throw new IOException("RBD_RESIZE_SIZE_INVALID");
        }
        try (Context context = new Context(pool, 3600000)) {
            ImportImage before = inspectImportImage(pool, name);
            if (before.hasParent() || before.hasWatchers() || before.size() != current || !expectedKey.equals(before.sourceKey())) {
                throw new IOException("RBD_RESIZE_SOURCE_CHANGED");
            }
            if (context.poolAvailable(pool.getSourceDir()) < target - current) {
                throw new IOException("RBD_RESIZE_CAPACITY");
            }
            long used = inspectExpansion(pool, name, before.identity(), null, current);
            String result = context.run("python3", "-c", THICK_EXPANSION, context.config.toString(), context.user,
                    pool.getSourceDir(), name, expectedKey, Long.toString(current), Long.toString(target));
            if (!("allocated=" + (target - current)).equals(result.strip())
                    || inspectExpansion(pool, name, before.identity(), null, target) - used < target - current) {
                throw new IOException("RBD_RESIZE_ALLOCATION_UNVERIFIED");
            }
        }
    }

    public void requireLiveCapacity(KVMStoragePool pool, long increase) throws IOException {
        try (Context context = new Context(pool, 60_000)) {
            if (increase <= 0 || context.poolAvailable(pool.getSourceDir()) < increase) {
                throw new IOException("RBD_RESIZE_CAPACITY");
            }
        }
    }

    private static final String PROVE_RANGE = String.join("\n",
            "import sys,rados,rbd",
            "config,user,pool,name,identity,start,end = sys.argv[1:]",
            "pos,end = int(start),int(end)",
            "with rados.Rados(conffile=config, rados_id=user) as cluster, cluster.open_ioctx(pool) as io, rbd.Image(io,name,read_only=True) as image:",
            "    if 'rbd:'+cluster.get_fsid()+':'+pool+':default:'+image.id() != identity or image.size()!=end:",
            "        raise RuntimeError('RBD image changed')",
            "    def extent(offset,count,exists):",
            "        global pos",
            "        if not exists or offset!=pos or count<=0: raise RuntimeError('Missing RBD extent')",
            "        pos += count",
            "    image.diff_iterate(pos,end-pos,None,extent,whole_object=False)",
            "    if pos==end: print('verified')");

    public void proveLiveRange(KVMStoragePool pool, String name, String identity, long start, long end) throws IOException {
        try (Context context = new Context(pool, 3600000)) {
            String result = context.run("python3", "-c", PROVE_RANGE, context.config.toString(), context.user,
                    pool.getSourceDir(), name, identity, Long.toString(start), Long.toString(end));
            if (!"verified".equals(result.strip())) {
                throw new IOException("RBD_RESIZE_ALLOCATION_UNVERIFIED");
            }
        }
    }

    public void expandThin(KVMStoragePool pool, String name, String expectedKey, long current, long target,
                           String watcher) throws IOException {
        if (target <= current || target % (1L << 20) != 0) {
            throw new CloudRuntimeException("RBD_RESIZE_SIZE_INVALID");
        }
        try (Context context = new Context(pool, 120_000)) {
            ImportImage before = inspectImportImage(pool, name);
            if (before.hasParent() || before.size() != current || !expectedKey.equals(before.sourceKey())) {
                throw new CloudRuntimeException("RBD_RESIZE_SOURCE_CHANGED");
            }
            inspectExpansion(pool, name, before.identity(), watcher, current);
            // No --allow-shrink. A stale request cannot truncate an image grown by another writer.
            context.rbd("resize", pool.getSourceDir() + "/" + name, "--size", (target >>> 20) + "M", "--no-progress");
        }
    }

    public Map<String, String> capabilities(KVMStoragePool pool, String format, String operation) {
        if (pool.getType() != Storage.StoragePoolType.RBD || !"raw".equals(format) ||
                !List.of("create", "copy", "clone").contains(operation)) {
            return Map.of();
        }
        try (Context context = new Context(pool, 30_000)) {
            String createHelp = context.run("rbd", "help", "create");
            String duHelp = context.run("rbd", "help", "du");
            String qemuHelp = context.run("qemu-img", "convert", "--help");
            String compareHelp = context.run("qemu-img", "compare", "--help");
            if (!createHelp.contains("--thick-provision") || !duHelp.contains("--exact") ||
                    !qemuHelp.contains("-S") || !qemuHelp.contains("-n") || !compareHelp.contains("-F")) {
                return Map.of();
            }
            context.rbd("pool", "stats", "--pool", pool.getSourceDir(), "--format", "json");
            if ("clone".equals(operation)) {
                return context.run("rbd", "help", "clone").contains("--image-feature") ? Map.of("off", "rbd-cow-clone") : Map.of();
            }
            try {
                context.poolAvailable(pool.getSourceDir());
                return Map.of("off", "rbd-thin", "full", "create".equals(operation) ? "rbd-thick-create" : "rbd-thick-convert-n-S0");
            } catch (RuntimeException unavailable) {
                // Thin does not need a Full capacity claim. Never infer usable space from raw cluster bytes.
                return Map.of("off", "rbd-thin");
            }
        } catch (IOException e) {
            throw new CloudRuntimeException("RBD_ALLOCATION_CAPABILITY_UNAVAILABLE", e);
        }
    }

    /** A linked clone has its own receipt and observed usage, and retains its exact protected parent. */
    public VolumeObjectTO cloneSnapshot(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source, long timeout) {
        Map<String, String> intent = com.cloud.storage.VolumeAllocationClone.validate(volume.getAllocation(), pool.getType(), "raw", "linked");
        if (intent.isEmpty() || !"off".equals(intent.get(VolumeAllocationPolicy.POLICY)) ||
                source == null || source.getPool() == null || !pool.getUuid().equals(source.getPool().getUuid()) ||
                source.getFormat() != PhysicalDiskFormat.RAW || volume.requiresEncryption() || volume.getEncryptFormat() != null ||
                volume.getSize() == null || volume.getSize() <= 0 || volume.getUuid() == null ||
                !volume.getUuid().matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new CloudRuntimeException("RBD_ALLOCATION_CLONE_UNSUPPORTED: matching unencrypted raw off snapshot required");
        }
        synchronized ((pool.getUuid() + "/" + volume.getUuid()).intern()) {
            try (Context context = new Context(pool, timeout)) {
                String parent = source.getPath();
                if (!parent.startsWith(pool.getSourceDir() + "/") || !parent.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+@[A-Za-z0-9_.-]+")) {
                    throw new CloudRuntimeException("RBD_ALLOCATION_CLONE_SOURCE_INVALID: exact same-pool snapshot identity required");
                }
                String[] identity = parent.substring(parent.indexOf('/') + 1).split("@", -1);
                String finalImage = pool.getSourceDir() + "/" + volume.getUuid();
                String fingerprint = digest("linked/" + pool.getUuid() + "/" + volume.getUuid() + "/" + volume.getVolumeId() + "/" +
                        volume.getAccountId() + "/" + volume.getVolumeType() + "/" + volume.getSize() + "/" + parent + "/" + intent);
                List<String> images = new com.google.gson.Gson().fromJson(context.rbd("ls", "--format", "json", pool.getSourceDir()),
                        new com.google.gson.reflect.TypeToken<List<String>>() { }.getType());
                if (images.contains(volume.getUuid())) {
                    if (!fingerprint.equals(context.rbd("image-meta", "get", finalImage, RECEIPT).trim())) {
                        throw new CloudRuntimeException("RBD_ALLOCATION_TARGET_EXISTS: preserve image not owned by this clone request");
                    }
                    return linkedResult(volume, intent, verifyLinked(context, finalImage, parent, identity, volume.getSize()));
                }
                com.google.gson.JsonArray snapshots = new JsonParser().parse(context.rbd("snap", "ls", pool.getSourceDir() + "/" + identity[0], "--format", "json")).getAsJsonArray();
                boolean found = false;
                for (com.google.gson.JsonElement entry : snapshots) {
                    JsonObject row = entry.getAsJsonObject();
                    if (identity[1].equals(row.get("name").getAsString())) {
                        found = true;
                        if (!row.has("protected") || !row.get("protected").getAsBoolean()) { context.rbd("snap", "protect", parent); }
                    }
                }
                if (!found) { throw new CloudRuntimeException("RBD_ALLOCATION_CLONE_SOURCE_MISSING: snapshot no longer exists"); }
                String stage = pool.getSourceDir() + "/" + volume.getUuid() + ".allocation-" + UUID.randomUUID();
                boolean published = false;
                try {
                    context.rbd("clone", "--image-feature", "layering,exclusive-lock,object-map,fast-diff,deep-flatten", parent, stage);
                    long used = verifyLinked(context, stage, parent, identity, volume.getSize());
                    context.rbd("image-meta", "set", stage, RECEIPT, fingerprint);
                    context.rbd("rename", stage, finalImage);
                    published = true;
                    return linkedResult(volume, intent, used);
                } finally {
                    if (!published) { context.removeStage(stage); }
                }
            } catch (IOException e) { throw new CloudRuntimeException("RBD_ALLOCATION_CONTEXT_FAILED", e); }
        }
    }

    private long verifyLinked(Context context, String image, String source, String[] identity, long expected) {
        JsonObject info = json(context.rbd("info", image, "--format", "json"));
        JsonObject parent = info.has("parent") ? info.getAsJsonObject("parent") : null;
        if (info.get("size").getAsLong() != expected || parent == null ||
                !source.substring(0, source.indexOf('/')).equals(parent.get("pool").getAsString()) ||
                !identity[0].equals(parent.get("image").getAsString()) || !identity[1].equals(parent.get("snapshot").getAsString())) {
            throw new CloudRuntimeException("RBD_ALLOCATION_VERIFICATION_FAILED: linked clone size or parent does not match");
        }
        context.run("qemu-img", "compare", "-f", "raw", "-F", "raw", context.uri(source), context.uri(image));
        JsonObject du = json(context.rbd("du", "--exact", image, "--format", "json"));
        if (!du.has("images") || du.getAsJsonArray("images").size() != 1) { throw new CloudRuntimeException("RBD_ALLOCATION_VERIFICATION_FAILED: image usage missing"); }
        JsonObject usage = du.getAsJsonArray("images").get(0).getAsJsonObject();
        long used = usage.get("used_size").getAsLong();
        if (used < 0 || usage.get("provisioned_size").getAsLong() != expected) { throw new CloudRuntimeException("RBD_ALLOCATION_VERIFICATION_FAILED: invalid image usage"); }
        return used;
    }

    private VolumeObjectTO linkedResult(VolumeObjectTO request, Map<String, String> intent, long used) {
        VolumeObjectTO result = new VolumeObjectTO();
        result.setPath(request.getUuid()); result.setSize(request.getSize()); result.setFormat(Storage.ImageFormat.RAW); result.setDataStore(request.getDataStore());
        result.setAllocation(VolumeAllocationPolicy.evidence(intent, "RBD", "clone", "rbd-cow-clone", used, Instant.now(), "rbd-du-exact-image-used-size"));
        return result;
    }

    /** A temporary image is verified before an atomic, non-overwriting rename publishes the volume. */
    public VolumeObjectTO create(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source, long timeout) {
        Map<String, String> intent = VolumeAllocationPolicy.requireCreationIntent(volume.getAllocation());
        if (intent.isEmpty() || !"raw".equals(intent.get(VolumeAllocationPolicy.FORMAT)) ||
                !List.of("off", "full").contains(intent.get(VolumeAllocationPolicy.POLICY)) || pool.getType() != Storage.StoragePoolType.RBD || volume.getSize() == null || volume.getSize() <= 0 ||
                volume.requiresEncryption() || volume.getEncryptFormat() != null || volume.getMigrationOptions() != null ||
                volume.getUuid() == null || !volume.getUuid().matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new CloudRuntimeException("RBD_ALLOCATION_REQUEST_UNSUPPORTED: unencrypted RAW creation or materialized template copy only");
        }
        synchronized ((pool.getUuid() + "/" + volume.getUuid()).intern()) {
            try (Context context = new Context(pool, timeout)) {
                return execute(volume, pool, source, intent, context);
            } catch (IOException e) {
                throw new CloudRuntimeException("RBD_ALLOCATION_CONTEXT_FAILED", e);
            }
        }
    }

    private VolumeObjectTO execute(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source,
            Map<String, String> intent, Context context) throws IOException {
        boolean full = "full".equals(intent.get(VolumeAllocationPolicy.POLICY));
        String operation = source == null ? "create" : "copy";
        String method = full ? (source == null ? "rbd-thick-create" : "rbd-thick-convert-n-S0") : "rbd-thin";
        String sourceName = source == null ? "zero" : source.getPath();
        String fingerprint = digest(pool.getUuid() + "/" + volume.getUuid() + "/" + volume.getVolumeId() + "/" +
                volume.getAccountId() + "/" + volume.getVolumeType() + "/" + volume.getSize() + "/" +
                intent.get(VolumeAllocationPolicy.VERSION) + "/" + intent.get(VolumeAllocationPolicy.FORMAT) + "/" +
                intent.get(VolumeAllocationPolicy.POLICY) + "/" + operation + "/" + sourceName);
        String finalImage = pool.getSourceDir() + "/" + volume.getUuid();
        String sourceUri;
        String sourceFormat;
        if (source == null) {
            Path zero = context.directory.resolve("zero.raw");
            try (RandomAccessFile file = new RandomAccessFile(zero.toFile(), "rw")) {
                file.setLength(volume.getSize());
            }
            sourceUri = zero.toString();
            sourceFormat = "raw";
        } else {
            if (source.getFormat() != PhysicalDiskFormat.RAW &&
                    source.getFormat() != PhysicalDiskFormat.QCOW2) {
                throw new CloudRuntimeException("RBD_ALLOCATION_SOURCE_UNSUPPORTED");
            }
            if (source.getPool().getType() == Storage.StoragePoolType.RBD) {
                if (!pool.getUuid().equals(source.getPool().getUuid()) || source.getFormat() != PhysicalDiskFormat.RAW) {
                    throw new CloudRuntimeException("RBD_ALLOCATION_SOURCE_UNSUPPORTED: cross-pool or non-RAW RBD template");
                }
                sourceUri = context.uri(source.getPath());
            } else {
                if (!Path.of(source.getPath()).isAbsolute() || !Files.isRegularFile(Path.of(source.getPath()))) {
                    throw new CloudRuntimeException("RBD_ALLOCATION_SOURCE_UNSUPPORTED: regular local template file required");
                }
                sourceUri = source.getPath();
            }
            sourceFormat = source.getFormat().toString().toLowerCase(java.util.Locale.ROOT);
            JsonObject info = json(context.run("qemu-img", "info", "--output=json", "-f", sourceFormat, sourceUri));
            if (info.get("virtual-size").getAsLong() > volume.getSize()) {
                throw new CloudRuntimeException("RBD_ALLOCATION_TARGET_TOO_SMALL");
            }
        }

        // Only a receipt from this exact immutable request permits a lost-answer retry.
        List<String> images = new com.google.gson.Gson().fromJson(context.rbd("ls", "--format", "json", pool.getSourceDir()),
                new com.google.gson.reflect.TypeToken<List<String>>() { }.getType());
        if (images.contains(volume.getUuid())) {
            String receipt;
            try {
                receipt = context.rbd("image-meta", "get", finalImage, RECEIPT).trim();
            } catch (RuntimeException missingReceipt) {
                throw new CloudRuntimeException("RBD_ALLOCATION_TARGET_EXISTS: existing image has no verified request receipt", missingReceipt);
            }
            if (!fingerprint.equals(receipt)) {
                throw new CloudRuntimeException("RBD_ALLOCATION_TARGET_EXISTS: existing image is not owned by this request");
            }
            long used = verify(context, finalImage, volume.getSize(), full, sourceUri, sourceFormat);
            return result(volume, intent, operation, method, used);
        }
        if (full && Math.min(pool.getAvailable(), context.poolAvailable(pool.getSourceDir())) < volume.getSize()) {
            throw new CloudRuntimeException("RBD_ALLOCATION_INSUFFICIENT_CAPACITY: Ceph pool max_avail cannot cover the Full virtual size; this check is not a reservation");
        }
        // This unpredictable stage name belongs exclusively to this invocation, even on create timeout.
        String stage = pool.getSourceDir() + "/" + volume.getUuid() + ".allocation-" + UUID.randomUUID();
        boolean published = false;
        try {
            List<String> create = new ArrayList<>(List.of("create", "--size", volume.getSize() + "B", "--image-format", "2",
                    "--image-feature", "layering,exclusive-lock,object-map,fast-diff,deep-flatten", "--no-progress"));
            if (full) {
                create.add("--thick-provision");
            }
            create.add(stage);
            context.rbd(create.toArray(new String[0]));
            if (source != null) {
                context.run("qemu-img", "convert", "-n", "-S", full ? "0" : "4096", "-f", sourceFormat,
                        "-O", "raw", sourceUri, context.uri(stage));
            }
            long used = verify(context, stage, volume.getSize(), full, sourceUri, sourceFormat);
            context.rbd("image-meta", "set", stage, RECEIPT, fingerprint);
            context.rbd("rename", stage, finalImage);
            published = true;
            return result(volume, intent, operation, method, used);
        } catch (RuntimeException failure) {
            if (!published) {
                try {
                    // Cleanup has its own bounded timeout, including when the work budget has expired.
                    context.removeStage(stage);
                } catch (RuntimeException cleanupFailure) {
                    throw new CloudRuntimeException("RBD_ALLOCATION_FAILED: owned temporary image requires cleanup: " + stage, failure);
                }
            }
            throw failure;
        }
    }

    private long verify(Context context, String image, long expected, boolean full, String source, String format) {
        JsonObject info = json(context.rbd("info", image, "--format", "json"));
        if (info.get("size").getAsLong() != expected || info.has("parent")) {
            throw new CloudRuntimeException("RBD_ALLOCATION_VERIFICATION_FAILED: size mismatch or COW parent");
        }
        // Without -s, compare also verifies that any larger target tail reads as zero.
        context.run("qemu-img", "compare", "-f", format, "-F", "raw", source, context.uri(image));
        JsonObject du = json(context.rbd("du", "--exact", image, "--format", "json"));
        if (!du.has("images") || du.getAsJsonArray("images").size() != 1) {
            throw new CloudRuntimeException("RBD_ALLOCATION_VERIFICATION_FAILED: image-specific usage is missing");
        }
        JsonObject usage = du.getAsJsonArray("images").get(0).getAsJsonObject();
        long used = usage.get("used_size").getAsLong();
        if (usage.get("provisioned_size").getAsLong() != expected || used < 0 || (full && used < expected)) {
            throw new CloudRuntimeException("RBD_ALLOCATION_VERIFICATION_FAILED: requested Full is not fully allocated");
        }
        return used;
    }

    private VolumeObjectTO result(VolumeObjectTO request, Map<String, String> intent, String operation, String method, long used) {
        VolumeObjectTO result = new VolumeObjectTO();
        result.setPath(request.getUuid());
        result.setSize(request.getSize());
        result.setFormat(Storage.ImageFormat.RAW);
        result.setDataStore(request.getDataStore());
        result.setAllocation(VolumeAllocationPolicy.evidence(intent, "RBD", operation, method, used, Instant.now(), "rbd-du-exact-image-used-size"));
        return result;
    }

    private static JsonObject json(String value) {
        return new JsonParser().parse(value).getAsJsonObject();
    }

    private static String digest(String value) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private final class Context implements AutoCloseable {
        private final Path directory;
        private final Path config;
        private final String user;
        private final long deadline;

        Context(KVMStoragePool pool, long timeout) throws IOException {
            this(pool, timeout, false);
        }

        Context(KVMStoragePool pool, long timeout, boolean readOnly) throws IOException {
            Map<String, String> details = pool.getDetails();
            if (!pool.getSourceDir().matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}") || pool.getAuthUserName() == null ||
                    !pool.getAuthUserName().matches("[A-Za-z0-9_.-]+") || pool.getAuthSecret() == null ||
                    !pool.getAuthSecret().matches("[A-Za-z0-9+/=]+") || pool.getSourceHost() == null ||
                    !pool.getSourceHost().matches("[A-Za-z0-9.,:;\\[\\]-]+") ||
                    (!readOnly && details != null && details.get(KVMPhysicalDisk.RBD_DEFAULT_DATA_POOL) != null)) {
                throw new CloudRuntimeException("RBD_ALLOCATION_POOL_UNSUPPORTED: authenticated replicated RAW pool configuration required");
            }
            user = pool.getAuthUserName();
            directory = Files.createTempDirectory("cloudstack-rbd-allocation-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            config = directory.resolve("ceph.conf");
            String monitors = pool.getSourceHost().replace(';', ',');
            if (pool.getSourcePort() > 0) {
                monitors = java.util.Arrays.stream(monitors.split(",")).map(host -> host + ":" + pool.getSourcePort()).collect(java.util.stream.Collectors.joining(","));
            }
            Files.writeString(config, "[global]\nmon_host = " + monitors + "\nclient_mount_timeout = 30\n[client." + user + "]\nkey = " + pool.getAuthSecret() + "\n",
                    StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"));
            deadline = System.nanoTime() + Math.min(timeout > 0 ? timeout : DEFAULT_TIMEOUT, 14_400_000) * 1_000_000L;
        }

        String run(String... arguments) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                throw new CloudRuntimeException("RBD_ALLOCATION_TIMEOUT");
            }
            return runner.run(List.of(arguments), remaining);
        }

        String rbd(String... arguments) {
            List<String> command = new ArrayList<>(List.of("rbd", "--conf", config.toString(), "--id", user));
            command.addAll(List.of(arguments));
            return run(command.toArray(new String[0]));
        }

        String ceph(String... arguments) {
            List<String> command = new ArrayList<>(List.of("ceph", "--conf", config.toString(), "--id", user));
            command.addAll(List.of(arguments));
            return run(command.toArray(new String[0]));
        }

        long poolAvailable(String pool) {
            try {
                JsonObject df = json(run("ceph", "--conf", config.toString(), "--id", user, "df", "--format", "json"));
                for (com.google.gson.JsonElement entry : df.getAsJsonArray("pools")) {
                    JsonObject row = entry.getAsJsonObject();
                    if (pool.equals(row.get("name").getAsString())) {
                        long available = row.getAsJsonObject("stats").get("max_avail").getAsLong();
                        if (available >= 0) {
                            return available;
                        }
                    }
                }
            } catch (RuntimeException unavailable) {
                throw new CloudRuntimeException("RBD_ALLOCATION_CAPACITY_UNVERIFIED: authenticated Ceph pool max_avail is required for Full", unavailable);
            }
            throw new CloudRuntimeException("RBD_ALLOCATION_CAPACITY_UNVERIFIED: target pool max_avail is missing");
        }

        String uri(String image) {
            if (!image.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*/[A-Za-z0-9_.@-]+")) {
                throw new CloudRuntimeException("RBD_ALLOCATION_IMAGE_IDENTITY_INVALID");
            }
            return "rbd:" + image + ":id=" + user + ":conf=" + config;
        }

        void removeStage(String image) {
            try {
                runner.run(List.of("rbd", "--conf", config.toString(), "--id", user, "rm", image, "--no-progress"), 30_000);
            } catch (RuntimeException cleanup) {
                String pool = image.substring(0, image.indexOf('/'));
                String name = image.substring(image.indexOf('/') + 1);
                String listed = runner.run(List.of("rbd", "--conf", config.toString(), "--id", user, "ls", "--pool", pool, "--format", "json"), 30_000);
                List<String> remaining = new com.google.gson.Gson().fromJson(listed, new com.google.gson.reflect.TypeToken<List<String>>() { }.getType());
                if (remaining.contains(name)) {
                    throw cleanup;
                }
            }
        }

        @Override public void close() throws IOException {
            Files.deleteIfExists(directory.resolve("zero.raw"));
            Files.deleteIfExists(config);
            Files.deleteIfExists(directory);
        }
    }
}
