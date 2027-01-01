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
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.cloudstack.storage.to.VolumeObjectTO;
import org.apache.cloudstack.utils.qemu.QemuImg.PhysicalDiskFormat;
import com.cloud.storage.Storage;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Creation-time GFS2 allocation. File blocks are an observation, never a persistent reservation. */
public class Gfs2VolumeAllocation {
    private static final org.apache.logging.log4j.Logger LOG = org.apache.logging.log4j.LogManager.getLogger(Gfs2VolumeAllocation.class);
    private static final int FALLOC_RETRIES = 2;
    static final String RECEIPT = "cloudstack.allocation.v1";
    interface Runner { String run(List<String> arguments, long timeout); }
    private final Runner runner;

    public Gfs2VolumeAllocation() {
        this(Gfs2AllocationCommandRunner::run);
    }
    Gfs2VolumeAllocation(Runner runner) { this.runner = runner; }

    /** Keep the Cloud RAW file format through the older default disk-definition path. */
    public static void configureFileDisk(com.cloud.hypervisor.kvm.resource.LibvirtVMDef.DiskDef disk,
            KVMPhysicalDisk physical, com.cloud.agent.api.to.DataTO data) {
        if (prepareRawPhysicalFile(physical, data)) {
            if (disk == null) { throw new CloudRuntimeException("GFS2_RAW_FILE_REQUIRED: disk definition missing"); }
            configurePhysicalFileDisk(disk, physical);
        }
    }

    /** Attach commands may carry only the actual format; never infer an allocation policy from it. */
    public static boolean prepareRawPhysicalFile(KVMPhysicalDisk physical, com.cloud.agent.api.to.DataTO data) {
        if (!(data instanceof VolumeObjectTO) || !(data.getDataStore() instanceof org.apache.cloudstack.storage.to.PrimaryDataStoreTO)) { return false; }
        VolumeObjectTO volume = (VolumeObjectTO) data;
        org.apache.cloudstack.storage.to.PrimaryDataStoreTO store = (org.apache.cloudstack.storage.to.PrimaryDataStoreTO) data.getDataStore();
        Map<String, String> intent = VolumeAllocationPolicy.validateStored(volume.getAllocation());
        boolean allocatedLocal = store.getPoolType() == Storage.StoragePoolType.Filesystem && !intent.isEmpty();
        if ((!allocatedLocal && store.getPoolType() != Storage.StoragePoolType.SharedMountPoint) ||
                (!"raw".equals(intent.get(VolumeAllocationPolicy.FORMAT)) && volume.getFormat() != Storage.ImageFormat.RAW)) { return false; }
        if (volume.getFormat() != Storage.ImageFormat.RAW || (!intent.isEmpty() && !"raw".equals(intent.get(VolumeAllocationPolicy.FORMAT))) ||
                physical == null || physical.getPool() == null || !store.getUuid().equals(physical.getPool().getUuid()) || physical.getPath() == null ||
                !Path.of(physical.getPath()).isAbsolute() || !Files.isRegularFile(Path.of(physical.getPath()), LinkOption.NOFOLLOW_LINKS) ||
                Files.isSymbolicLink(Path.of(physical.getPath()))) {
            throw new CloudRuntimeException("GFS2_RAW_FILE_REQUIRED: RAW must retain its actual file-backed format and pool identity");
        }
        physical.setFormat(PhysicalDiskFormat.RAW);
        return true;
    }

    /** RAW files on SharedMountPoint are files, including hot attach; RBD/LVM remain block/network. */
    public static void configurePhysicalFileDisk(com.cloud.hypervisor.kvm.resource.LibvirtVMDef.DiskDef disk, KVMPhysicalDisk physical) {
        if (disk == null || physical == null || physical.getPool() == null || physical.getFormat() != PhysicalDiskFormat.RAW ||
                !List.of(Storage.StoragePoolType.SharedMountPoint, Storage.StoragePoolType.Filesystem).contains(physical.getPool().getType()) || physical.getPath() == null ||
                !Files.isRegularFile(Path.of(physical.getPath()), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(Path.of(physical.getPath()))) { return; }
        com.cloud.hypervisor.kvm.resource.LibvirtVMDef.DiskDef.DiskCacheMode cache = disk.getCacheMode();
        disk.defFileBasedDisk(physical.getPath(), disk.getDiskLabel(), disk.getBusType(),
                com.cloud.hypervisor.kvm.resource.LibvirtVMDef.DiskDef.DiskFmtType.RAW);
        disk.setCacheMode(cache);
    }

    public static Gfs2VolumeAllocation forFilePool(KVMStoragePool pool) {
        return pool.getType() == Storage.StoragePoolType.Filesystem ? new LocalVolumeAllocation() : new Gfs2VolumeAllocation();
    }

    protected String backend() {
        return "GFS2";
    }

    protected Path root(KVMStoragePool pool) throws IOException {
        return requireStorageRoot(pool, Storage.StoragePoolType.SharedMountPoint, List.of("gfs2"));
    }

    protected Path requireStorageRoot(KVMStoragePool pool, Storage.StoragePoolType poolType, List<String> fileSystems) throws IOException {
        String prefix = backend() + "_ALLOCATION_BACKEND_UNSUPPORTED: ";
        if (pool == null || pool.getType() != poolType || pool.getLocalPath() == null) {
            throw new CloudRuntimeException(prefix + poolType + " pool required");
        }
        Path configured = Path.of(pool.getLocalPath());
        if (!configured.isAbsolute() || Files.isSymbolicLink(configured) || !Files.isDirectory(configured)) {
            throw new CloudRuntimeException(prefix + "absolute storage directory required");
        }
        Path real = configured.toRealPath();
        java.nio.file.FileStore fileStore = Files.getFileStore(real);
        if (!fileSystems.contains(fileStore.type().toLowerCase(Locale.ROOT)) ||
                !fileStore.supportsFileAttributeView(UserDefinedFileAttributeView.class)) {
            throw new CloudRuntimeException(prefix + "storage filesystem with user xattrs required: " + fileSystems);
        }
        return real;
    }

    protected Map<String, String> supportedMethods(String format, String operation) {
        return methods(format, operation);
    }

    static Map<String, String> methods(String format, String operation) {
        if (operation == null || !List.of("create", "copy", "clone").contains(operation)) { return Map.of(); }
        if ("qcow2".equals(format)) {
            return Map.of("metadata", "qemu-preallocation-metadata", "falloc", "qemu-preallocation-falloc", "full", "qemu-preallocation-full");
        }
        return "raw".equals(format) ? Map.of("off", "qemu-preallocation-off", "falloc", "qemu-preallocation-falloc", "full", "qemu-preallocation-full") : Map.of();
    }

    /** Read-only mounted-filesystem and installed-tool probe. Execution must still verify allocation. */
    public Map<String, String> capabilities(KVMStoragePool pool, String format, String operation) {
        Map<String, String> supported = supportedMethods(format, operation);
        if (supported.isEmpty()) { return supported; }
        try {
            root(pool);
            Context context = new Context(30_000);
            String help = context.run("qemu-img", "convert", "--help");
            String compare = context.run("qemu-img", "compare", "--help");
            String options = context.run("qemu-img", "create", "-f", format, "-o", "help");
            // RAW preallocation is a file-protocol option; do not infer its absence from raw format help.
            if (!help.contains("-n") || !help.contains("-S") || !compare.contains("-F") ||
                    ("qcow2".equals(format) && !options.contains("preallocation"))) { return Map.of(); }
            context.run("qemu-img", "measure", "--output=json", "-O", format, "--size", "1048576");
            return supported;
        } catch (IOException e) { throw new CloudRuntimeException("GFS2_ALLOCATION_CAPABILITY_UNAVAILABLE", e); }
    }

    public Map<String, String> expansionCapabilities(KVMStoragePool pool, String format) {
        try {
            root(pool);
            String help = new Context(15000).run("qemu-img", "resize", "--help");
            if (!help.contains("--preallocation") || !help.contains("--shrink")) {
                return Map.of();
            }
            Map<String, String> result = new java.util.LinkedHashMap<>();
            for (String policy : supportedMethods(format, "create").keySet()) {
                result.put(backend() + "/" + format + "/" + policy + "/OFFLINE",
                        com.cloud.agent.api.storage.ExpandVolumeCommand.CAPABILITY);
            }
            return result;
        } catch (IOException | RuntimeException unsupported) {
            return Map.of();
        }
    }

    public static final class FileObservation {
        public final String identity;
        public final long bytes;
        public final long allocated;

        FileObservation(String identity, long bytes, long allocated) {
            this.identity = identity;
            this.bytes = bytes;
            this.allocated = allocated;
        }
    }

    private Path expansionFile(KVMStoragePool pool, String name) throws IOException {
        if (name == null || !name.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,254}")) {
            throw new IOException("Invalid disk name");
        }
        Path directory = root(pool);
        Path image = directory.resolve(name);
        if (!Files.isRegularFile(image, LinkOption.NOFOLLOW_LINKS)
                || !image.equals(image.toRealPath()) || !Integer.valueOf(1).equals(Files.getAttribute(image, "unix:nlink"))
                || !Files.getFileStore(directory).equals(Files.getFileStore(image))) {
            throw new IOException("Image must be an independent file on the selected filesystem");
        }
        return image;
    }

    // QEMU OFD locks may be local to a single GFS2 client. Every attached host must
    // check its own open descriptors, even if the VM is absent from management.
    static void requireUnused(Path image, Path processRoot) throws IOException {
        try (var processes = Files.newDirectoryStream(processRoot, "[0-9]*")) {
            for (Path process : processes) {
                try (var descriptors = Files.newDirectoryStream(process.resolve("fd"))) {
                    for (Path fd : descriptors) {
                        try {
                            if (Files.readSymbolicLink(fd).isAbsolute() && Files.isSameFile(fd, image)) {
                                throw new IOException("Image is open on this host");
                            }
                        } catch (java.nio.file.NoSuchFileException closed) {
                            // Descriptor closed during iteration.
                        }
                    }
                } catch (java.nio.file.NoSuchFileException exited) {
                    // Process exited.
                }
            }
        }
    }

    public AutoCloseable reserveLive(KVMStoragePool pool, long bytes, boolean thick) throws IOException {
        if (thick && Files.getFileStore(root(pool)).getUsableSpace() < bytes) {
            throw new IOException("Insufficient expansion capacity");
        }
        return () -> { };
    }

    public FileObservation inspectLiveRaw(KVMStoragePool pool, String name) throws IOException {
        Path image = expansionFile(pool, name);
        Context context = new Context(15000);
        String uuid = java.util.UUID.fromString(context.run("findmnt", "-n", "-o", "UUID", "--target", image.toString()).strip()).toString();
        long inode = (long) Files.getAttribute(image, "unix:ino");
        long allocated = Math.multiplyExact(512L, Long.parseLong(context.run("stat", "-c", "%b", image.toString()).strip()));
        if (!Long.valueOf(inode).equals(Files.getAttribute(image, "unix:ino"))) {
            throw new IOException("Live image changed");
        }
        return new FileObservation(backend().toLowerCase(Locale.ROOT) + ":" + uuid + ":" + inode, Files.size(image), allocated);
    }

    public FileObservation inspectIdlePeer(KVMStoragePool pool, String name) throws IOException {
        Path image = expansionFile(pool, name);
        FileObservation before = inspectLiveRaw(pool, name);
        requireUnused(image, Path.of("/proc"));
        FileObservation after = inspectLiveRaw(pool, name);
        if (!before.identity.equals(after.identity)) {
            throw new IOException("Peer image changed");
        }
        return after;
    }

    public FileObservation inspectExpansion(KVMStoragePool pool, String name, String format) throws IOException {
        Path image = expansionFile(pool, name);
        requireUnused(image, Path.of("/proc"));
        Context context = new Context(60000);
        String uuid = java.util.UUID.fromString(context.run("findmnt", "-n", "-o", "UUID", "--target", image.toString()).strip()).toString();
        Object inode = Files.getAttribute(image, "unix:ino");
        // Probe without forcing a format. A QCOW2 header interpreted as RAW would expose the wrong size.
        JsonObject actual = json(context.run("qemu-img", "info", "--output=json", image.toString()));
        requireStandalone(actual, format);
        if (actual.has("snapshots") || actual.has("dirty-flag") && actual.get("dirty-flag").getAsBoolean()
                || !inode.equals(Files.getAttribute(image, "unix:ino"))) {
            throw new IOException("Image is not stable for offline expansion");
        }
        long bytes = actual.get("virtual-size").getAsLong();
        long allocated = actual.get("actual-size").getAsLong();
        if (bytes <= 0 || allocated < 0) {
            throw new IOException("Missing volume size evidence");
        }
        return new FileObservation(backend().toLowerCase(Locale.ROOT) + ":" + uuid + ":" + inode, bytes, allocated);
    }

    public void expandOffline(KVMStoragePool pool, com.cloud.agent.api.storage.ExpandVolumeCommand cmd) throws IOException {
        if (cmd.online || cmd.probe || cmd.currentBytes <= 0 || cmd.targetBytes <= cmd.currentBytes
                || !supportedMethods(cmd.format, "create").containsKey(cmd.policy)) {
            throw new IOException("Invalid offline expansion");
        }
        Path image = expansionFile(pool, cmd.path);
        FileObservation before = inspectExpansion(pool, cmd.path, cmd.format);
        if (!before.identity.equals(cmd.imageId) || before.bytes != cmd.currentBytes) {
            throw new IOException("Stale image");
        }
        boolean preallocate = List.of("falloc", "full").contains(cmd.policy);
        long increase = cmd.targetBytes - cmd.currentBytes;
        if (preallocate && Files.getFileStore(image).getUsableSpace() < increase) {
            throw new IOException("Insufficient expansion capacity");
        }
        Context context = new Context(3600000);
        // Keep QEMU's own exclusive image locking. Never use force-share, shrink or a second writer.
        context.run("qemu-img", "resize", "-f", cmd.format, "--preallocation", cmd.policy,
                image.toString(), Long.toString(cmd.targetBytes));
        FileObservation after = inspectExpansion(pool, cmd.path, cmd.format);
        if (!before.identity.equals(after.identity) || after.bytes != cmd.targetBytes
                || preallocate && after.allocated - before.allocated < increase) {
            throw new IOException("Expansion evidence mismatch");
        }
        if ("qcow2".equals(cmd.format)) {
            context.run("qemu-img", "check", "-f", "qcow2", "--output=json", image.toString());
        }
    }

    /** Revert only after the replacement has passed the same allocation and content checks as a full copy. */
    public void revert(VolumeObjectTO volume, KVMStoragePool pool, String snapshotPath, Long snapshotSize) {
        Map<String, String> intent = VolumeAllocationPolicy.requireCreationIntent(volume.getAllocation());
        String format = intent.get(VolumeAllocationPolicy.FORMAT);
        String policy = intent.get(VolumeAllocationPolicy.POLICY);
        if (intent.isEmpty() || volume.requiresEncryption() || volume.getEncryptFormat() != null || snapshotSize == null || snapshotSize <= 0
                || volume.getFormat() == null || !volume.getFormat().name().equalsIgnoreCase(format)
                || !supportedMethods(format, "copy").containsKey(policy) || volume.getUuid() == null
                || !volume.getUuid().matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}") || !volume.getUuid().equals(volume.getPath())) {
            throw new CloudRuntimeException("ALLOCATION_REVERT_INVALID: volume identity, format or policy mismatch");
        }
        try {
            Path directory = root(pool);
            Path target = directory.resolve(volume.getUuid());
            BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || before.fileKey() == null || Files.isSameFile(target, Path.of(snapshotPath))) {
                throw new CloudRuntimeException("ALLOCATION_REVERT_INVALID: distinct regular files required");
            }
            org.apache.cloudstack.storage.formatinspector.SnapshotImageMetadata image =
                    org.apache.cloudstack.storage.formatinspector.SnapshotImageMetadata.inspect(new java.io.File(snapshotPath), snapshotSize);
            KVMPhysicalDisk source = new KVMPhysicalDisk(snapshotPath, Path.of(snapshotPath).getFileName().toString(), pool);
            source.setFormat(PhysicalDiskFormat.valueOf(image.getFormat().name()));
            source.setVirtualSize(image.getVirtualSize());
            source.setSize(image.getFileSize());
            volume.setSize(snapshotSize);
            allocate(volume, pool, source, intent, directory, new Context(0), true, format, policy, "copy", before);
        } catch (IOException failure) {
            throw new CloudRuntimeException("ALLOCATION_REVERT_FAILED: " + failure.getMessage(), failure);
        }
    }

    public VolumeObjectTO create(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source, long timeout) {
        Map<String, String> intent = VolumeAllocationPolicy.requireCreationIntent(volume.getAllocation());
        String format = intent.get(VolumeAllocationPolicy.FORMAT), policy = intent.get(VolumeAllocationPolicy.POLICY);
        if (intent.isEmpty() || !supportedMethods(format, "create").containsKey(policy) || volume.getSize() == null || volume.getSize() <= 0 ||
                volume.requiresEncryption() || volume.getEncryptFormat() != null || volume.getMigrationOptions() != null ||
                volume.getUuid() == null || !volume.getUuid().matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_REQUEST_UNSUPPORTED: unencrypted qualified format/policy creation or template copy only");
        }
        try { return execute(volume, pool, source, intent, root(pool), new Context(timeout), true); }
        catch (IOException e) { throw new CloudRuntimeException("GFS2_ALLOCATION_IO_FAILED: " + e.getMessage(), e); }
    }

    public VolumeObjectTO verifyCopy(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source, long timeout) {
        Map<String, String> intent = VolumeAllocationPolicy.requireCreationIntent(volume.getAllocation());
        if (source == null || intent.isEmpty() || volume.getSize() == null || volume.getSize() <= 0 ||
                volume.getUuid() == null || !volume.getUuid().matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_VERIFICATION_FAILED: owned copy request required");
        }
        try { return execute(volume, pool, source, intent, root(pool), new Context(timeout), false); }
        catch (IOException failure) { throw new CloudRuntimeException("GFS2_ALLOCATION_IO_FAILED", failure); }
    }

    private VolumeObjectTO execute(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source,
            Map<String, String> intent, Path directory, Context context, boolean allowCreate) throws IOException {
        String format = intent.get(VolumeAllocationPolicy.FORMAT), policy = intent.get(VolumeAllocationPolicy.POLICY);
        String operation = source == null ? "create" : "copy";
        context.request = backend() + " volume=" + volume.getUuid() + " bytes=" + volume.getSize()
                + " format=" + format + " policy=" + policy + " operation=" + operation;
        try {
            return allocate(volume, pool, source, intent, directory, context, allowCreate, format, policy, operation, null);
        } catch (IOException | RuntimeException failure) {
            LOG.warn("Allocation failed {} stage={} elapsedMs={} budgetMs={} error={}", context.request,
                    context.stage, context.elapsed(), context.budget, failure.getClass().getSimpleName());
            throw failure;
        }
    }

    private VolumeObjectTO allocate(VolumeObjectTO volume, KVMStoragePool pool, KVMPhysicalDisk source,
            Map<String, String> intent, Path directory, Context context, boolean allowCreate,
            String format, String policy, String operation, BasicFileAttributes replace) throws IOException {
        Path original = null;
        BasicFileAttributes sourceBefore = null;
        String sourceFormat = "raw";
        if (source != null) {
            if (source.getFormat() != PhysicalDiskFormat.RAW && source.getFormat() != PhysicalDiskFormat.QCOW2) {
                throw new CloudRuntimeException("GFS2_ALLOCATION_SOURCE_UNSUPPORTED: RAW/QCOW2 template required");
            }
            original = Path.of(source.getPath());
            if (!original.isAbsolute() || !Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(original)) {
                throw new CloudRuntimeException("GFS2_ALLOCATION_SOURCE_UNSUPPORTED: regular local template required");
            }
            original = original.toRealPath();
            sourceFormat = source.getFormat().toString().toLowerCase(Locale.ROOT);
            JsonObject info = info(context, original, sourceFormat);
            if (info.get("virtual-size").getAsLong() > volume.getSize()) {
                throw new CloudRuntimeException("GFS2_ALLOCATION_TARGET_TOO_SMALL");
            }
            requireStandalone(info, sourceFormat);
            sourceBefore = Files.readAttributes(original, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        }
        String identity = pool.getUuid() + "/" + volume.getUuid() + "/" + volume.getVolumeId() + "/" + volume.getAccountId() + "/" +
                volume.getVolumeType() + "/" + volume.getSize() + "/" + intent.get(VolumeAllocationPolicy.VERSION) + "/" + format + "/" + policy + "/" + operation + "/" +
                (source == null ? "zero" : original + "/" + sourceFormat + "/" + sourceBefore.size() + "/" + sourceBefore.lastModifiedTime());
        String fingerprint = digest(identity);
        boolean blankGfsData = source == null && "GFS2".equals(backend())
                && volume.getVolumeType() == Volume.Type.DATADISK;
        Path target = directory.resolve(volume.getUuid());
        if (replace == null && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            context.stage = "receipt";
            requireReceipt(target, fingerprint);
            long used = blankGfsData ? verifyBlankData(context, target, format, policy, volume.getSize())
                    : verify(context, target, original, sourceFormat, format, policy, volume.getSize());
            requireSourceUnchanged(original, sourceBefore);
            return result(volume, intent, operation, used);
        }
        if (!allowCreate) throw new CloudRuntimeException("GFS2_ALLOCATION_TARGET_MISSING: verification cannot create or repair an image");
        String options = "preallocation=" + policy;
        boolean sparseRoot = source != null && volume.getVolumeType() == Volume.Type.ROOT && "GFS2".equals(backend())
                && "qcow2".equals(format) && "qcow2".equals(sourceFormat) && "falloc".equals(policy)
                && context.run("qemu-img", "convert", "--help").contains("--target-is-zero")
                && context.run("qemu-img", "create", "-f", "qcow2", "-o", "help").contains("extended_l2");
        if (sparseRoot || (blankGfsData && "qcow2".equals(format) && "falloc".equals(policy))) {
            // Unwritten subclusters must read as zero without reading the file's old contents.
            options += ",compat=1.1,cluster_size=65536,extended_l2=on";
        }
        JsonObject measured = json(context.run("qemu-img", "measure", "--output=json", "-O", format, "-o", options,
                "--size", volume.getSize().toString()));
        long needed = measured.get((source != null || List.of("falloc", "full").contains(policy)) ? "fully-allocated" : "required").getAsLong();
        int attempts = !blankGfsData && "falloc".equals(policy) ? FALLOC_RETRIES + 1 : 1;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            requireSourceUnchanged(original, sourceBefore);
            if (needed < 0 || Math.min(pool.getAvailable(), available(directory)) < needed) {
                throw new CloudRuntimeException("GFS2_ALLOCATION_INSUFFICIENT_CAPACITY: image and format overhead exceed usable filesystem space; not a reservation");
            }
            Path work = Files.createTempDirectory(directory, volume.getUuid() + ".allocation-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path stage = work.resolve("image");
            RuntimeException pending = null;
            try {
                context.run("qemu-img", "create", "-f", format, "-o", options, stage.toString(), volume.getSize().toString());
                if (source == null && volume.getVolumeType() == Volume.Type.ROOT && "GFS2".equals(backend()) && "falloc".equals(policy)) {
                    // A live mirror starts with a private, blank target. Reserved GFS2 extents alone
                    // cannot prove zero contents. Write the entire range without discarding blocks.
                    Path zero = work.resolve("mirror-zero.raw");
                    try {
                        Files.createFile(zero, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                        try (RandomAccessFile file = new RandomAccessFile(zero.toFile(), "rw")) {
                            file.setLength(volume.getSize());
                        }
                        context.run("qemu-img", "convert", "-n", "-S", "0", "-f", "raw", "-O", format, zero.toString(), stage.toString());
                    } finally {
                        Files.deleteIfExists(zero);
                    }
                } else if (sparseRoot && freshZeroTarget(context, stage, volume.getSize())) {
                    // The private, newly created image has no backing and its entire logical map reads zero.
                    // Omitting --target-is-zero would discard preallocated clusters on sparse writes.
                    context.run("qemu-img", "convert", "-n", "--target-is-zero", "-S", "4096",
                            "-f", sourceFormat, "-O", format, original.toString(), stage.toString());
                } else if (source != null) {
                    // Preserve fully allocated targets. Falloc copy may write zero data; only Full promises eager initialization.
                    context.run("qemu-img", "convert", "-n", "-S", List.of("falloc", "full").contains(policy) ? "0" : "4096",
                            "-f", sourceFormat, "-O", format, original.toString(), stage.toString());
                }
                long used;
                try {
                    used = blankGfsData ? verifyBlankData(context, stage, format, policy, volume.getSize())
                            : verify(context, stage, original, sourceFormat, format, policy, volume.getSize(), work);
                } catch (Gfs2AllocationFailureEvidence.ContentMismatch failure) {
                    String evidence = Gfs2AllocationFailureEvidence.preserve(work, directory, fingerprint,
                            volume.getUuid(), format, policy, volume.getSize(), sourceFormat, original, failure);
                    org.apache.logging.log4j.LogManager.getLogger(Gfs2VolumeAllocation.class).warn("GFS2 allocation content mismatch: volume={}, format={}, policy={}, attempt={}/{}, {}",
                            volume.getUuid(), format, policy, attempt, attempts, evidence);
                    requireSourceUnchanged(original, sourceBefore);
                    if (attempt < attempts) {
                        // The finally block removes only this attempt's remaining files before the next fresh stage.
                        // The same Context retains the original deadline. Never repair or publish a failed inode.
                        continue;
                    }
                    throw new CloudRuntimeException("GFS2_ALLOCATION_CONTENT_MISMATCH: image was not published after " + attempt +
                            " attempt(s); " + evidence, failure);
                }
                requireSourceUnchanged(original, sourceBefore);
                context.stage = "publish";
                attributes(stage).write(RECEIPT, ByteBuffer.wrap(fingerprint.getBytes(StandardCharsets.UTF_8)));
                try (FileChannel image = FileChannel.open(stage, StandardOpenOption.WRITE)) { image.force(true); }
                if (replace == null) {
                    Files.createLink(target, stage);
                } else {
                    java.nio.file.attribute.PosixFileAttributes owner = Files.readAttributes(target,
                            java.nio.file.attribute.PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    Files.setOwner(stage, owner.owner());
                    Files.getFileAttributeView(stage, java.nio.file.attribute.PosixFileAttributeView.class).setGroup(owner.group());
                    Files.setPosixFilePermissions(stage, owner.permissions());
                    requireSourceUnchanged(target, replace);
                    Files.move(stage, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                try (FileChannel parent = FileChannel.open(directory, StandardOpenOption.READ)) { parent.force(true); }
                LOG.info("Allocation published {} elapsedMs={} allocatedBytes={}", context.request, context.elapsed(), used);
                return result(volume, intent, operation, used);
            } catch (RuntimeException failure) { pending = failure; throw failure; }
            finally {
                try {
                    try (var remaining = Files.list(work)) {
                        for (Path owned : remaining.collect(java.util.stream.Collectors.toList())) { Files.delete(owned); }
                    }
                    Files.delete(work);
                } catch (IOException cleanup) {
                    CloudRuntimeException failure = new CloudRuntimeException("GFS2_ALLOCATION_CLEANUP_REQUIRED: owned temporary directory " + work, cleanup);
                    if (pending != null) { failure.addSuppressed(pending); }
                    throw failure;
                }
            }
        }
        throw new IllegalStateException("Allocation attempts exhausted without a result");
    }

    protected long available(Path directory) throws IOException { return Files.getFileStore(directory).getUsableSpace(); }

    private boolean freshZeroTarget(Context context, Path stage, long size) {
        JsonObject target = info(context, stage, "qcow2");
        requireStandalone(target, "qcow2");
        if (target.get("virtual-size").getAsLong() != size || !target.has("format-specific")) {
            return false;
        }
        JsonObject data = target.getAsJsonObject("format-specific").getAsJsonObject("data");
        if (data == null || !data.has("extended-l2") || !data.get("extended-l2").getAsBoolean()) {
            return false;
        }
        // Inspect only allocation metadata, never scan the payload for zeroes.
        long next = 0;
        String map = context.run("qemu-img", "map", "--output=json", "-f", "qcow2", stage.toString());
        for (var entry : new JsonParser().parse(map).getAsJsonArray()) {
            JsonObject extent = entry.getAsJsonObject();
            if (extent.get("start").getAsLong() != next || !extent.get("zero").getAsBoolean()
                    || extent.get("data").getAsBoolean() || extent.get("length").getAsLong() <= 0) {
                return false;
            }
            next = Math.addExact(next, extent.get("length").getAsLong());
        }
        return next == size;
    }

    private long verifyImageProperties(Context context, Path image, String format, String policy, long expected) throws IOException {
        if (!Files.isRegularFile(image, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(image)) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_VERIFICATION_FAILED: regular owned image required");
        }
        JsonObject info = info(context, image, format);
        requireStandalone(info, format);
        String[] stat = context.run("stat", "--format=%b:%s", "--", image.toString()).trim().split(":");
        long used = Math.multiplyExact(Long.parseLong(stat[0]), 512L), length = Long.parseLong(stat[1]);
        if (info.get("virtual-size").getAsLong() != expected || length != Files.size(image) || used < 0 ||
                !info.has("actual-size") || info.get("actual-size").getAsLong() != used ||
                (List.of("falloc", "full").contains(policy) && (used < expected || length < expected))) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_VERIFICATION_FAILED: format, size or preallocated file blocks do not match");
        }
        return used;
    }

    private long verifyBlankData(Context context, Path image, String format, String policy, long expected) throws IOException {
        long used = verifyImageProperties(context, image, format, policy, expected);
        // RAW has no qemu-img consistency checker. Never request repair or compare disk contents.
        if ("qcow2".equals(format)) {
            context.run("qemu-img", "check", "--output=json", "-f", format, image.toString());
        }
        return used;
    }

    private long verify(Context context, Path image, Path original, String sourceFormat, String format, String policy, long expected) throws IOException {
        return verify(context, image, original, sourceFormat, format, policy, expected, null);
    }

    private long verify(Context context, Path image, Path original, String sourceFormat, String format, String policy, long expected,
            Path evidenceDirectory) throws IOException {
        long used = verifyImageProperties(context, image, format, policy, expected);
        if (original == null) {
            Path zero = evidenceDirectory == null
                    ? Files.createTempFile("cloudstack-allocation-zero-", ".raw", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : Files.createTempFile(evidenceDirectory, "zero-", ".raw", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            boolean retainReference = false;
            try {
                try (RandomAccessFile file = new RandomAccessFile(zero.toFile(), "rw")) { file.setLength(expected); }
                compare(context, "raw", format, zero, image);
            } catch (Gfs2AllocationFailureEvidence.ContentMismatch failure) {
                retainReference = evidenceDirectory != null;
                throw failure;
            } finally { if (!retainReference) { Files.deleteIfExists(zero); } }
        } else {
            // Without -s, a larger destination tail must read as zero as well.
            compare(context, sourceFormat, format, original, image);
        }
        return used;
    }

    private void compare(Context context, String sourceFormat, String format, Path original, Path image) {
        try {
            context.run("qemu-img", "compare", "-f", sourceFormat, "-F", format, original.toString(), image.toString());
        } catch (Gfs2AllocationCommandRunner.CommandFailure failure) {
            // qemu-img compare: 1 means content mismatch; 2+ means command/open/read errors.
            if (failure.exitCode() != 1) { throw failure; }
            throw new Gfs2AllocationFailureEvidence.ContentMismatch(failure);
        }
    }

    private static void requireStandalone(JsonObject info, String format) {
        if (!format.equals(info.get("format").getAsString()) || info.has("backing-filename") || info.has("full-backing-filename") ||
                (info.has("encrypted") && info.get("encrypted").getAsBoolean()) || info.toString().contains("\"data-file\"")) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_VERIFICATION_FAILED: unexpected format, backing, external data or encryption");
        }
    }
    private static void requireSourceUnchanged(Path original, BasicFileAttributes before) throws IOException {
        if (original == null) { return; }
        BasicFileAttributes after = Files.readAttributes(original, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || after.size() != before.size() || !after.lastModifiedTime().equals(before.lastModifiedTime()) ||
                !java.util.Objects.equals(after.fileKey(), before.fileKey())) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_SOURCE_CHANGED: template must remain immutable during copy");
        }
    }
    private static UserDefinedFileAttributeView attributes(Path path) {
        UserDefinedFileAttributeView view = Files.getFileAttributeView(path, UserDefinedFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) { throw new CloudRuntimeException("GFS2_ALLOCATION_RECEIPT_UNAVAILABLE"); }
        return view;
    }
    private static void requireReceipt(Path path, String fingerprint) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_TARGET_EXISTS: regular verified image required");
        }
        UserDefinedFileAttributeView view = attributes(path);
        if (!view.list().contains(RECEIPT) || view.size(RECEIPT) != 64) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_TARGET_EXISTS: existing image has no owned request receipt");
        }
        ByteBuffer receipt = ByteBuffer.allocate(64); view.read(RECEIPT, receipt); receipt.flip();
        if (!fingerprint.equals(StandardCharsets.UTF_8.decode(receipt).toString())) {
            throw new CloudRuntimeException("GFS2_ALLOCATION_TARGET_EXISTS: image belongs to a different request");
        }
    }
    private VolumeObjectTO result(VolumeObjectTO request, Map<String, String> intent, String operation, long used) {
        VolumeObjectTO result = new VolumeObjectTO(); result.setPath(request.getUuid()); result.setSize(request.getSize());
        result.setFormat(Storage.ImageFormat.valueOf(intent.get(VolumeAllocationPolicy.FORMAT).toUpperCase(Locale.ROOT)));
        result.setDataStore(request.getDataStore());
        result.setAllocation(VolumeAllocationPolicy.evidence(intent, backend(), operation, "qemu-preallocation-" + intent.get(VolumeAllocationPolicy.POLICY),
                used, Instant.now(), "stat-st-blocks-times-512"));
        return result;
    }
    private static JsonObject info(Context context, Path image, String format) {
        return json(context.run("qemu-img", "info", "--output=json", "-f", format, image.toString()));
    }
    private static JsonObject json(String value) { return new JsonParser().parse(value).getAsJsonObject(); }
    private static String digest(String value) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))) { hex.append(String.format("%02x", b & 0xff)); }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private final class Context {
        private final long started = System.nanoTime();
        private final long budget;
        private String request;
        private String stage = "prepare";

        Context(long timeout) {
            budget = Math.max(1, Math.min(timeout > 0 ? timeout : 3_600_000, 3_600_000));
        }

        long elapsed() {
            return (System.nanoTime() - started) / 1_000_000;
        }

        String run(String... arguments) {
            stage = "qemu-img".equals(arguments[0]) ? arguments[1] : arguments[0];
            long remaining = budget - elapsed();
            if (remaining <= 0) { throw new CloudRuntimeException("GFS2_ALLOCATION_TIMEOUT: " + stage); }
            long start = elapsed();
            boolean ok = false;
            try {
                String output = runner.run(List.of(arguments), remaining);
                ok = true;
                return output;
            } finally {
                if (request != null) {
                    LOG.info("Allocation {} command={} stage={} success={} elapsedMs={} remainingAtStartMs={} budgetMs={}",
                            request, arguments[0], stage, ok, elapsed() - start, remaining, budget);
                }
            }
        }
    }
}
