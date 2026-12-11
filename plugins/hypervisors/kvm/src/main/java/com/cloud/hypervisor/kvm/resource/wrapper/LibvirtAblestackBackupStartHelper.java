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
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import com.cloud.agent.api.Command;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.common.collect.MapMaker;
import org.apache.cloudstack.backup.AblestackBackupFrameworkUtils;
import org.apache.cloudstack.backup.BackupAnswer;
import org.apache.cloudstack.backup.ThirdPartyBackupStart;
import org.apache.logging.log4j.Logger;

/** Stable start receipts survive deletion of the removable Host job directory. */
final class LibvirtAblestackBackupStartHelper {
    private static final Path ROOT = Path.of(AblestackBackupFrameworkUtils.BACKUP_START_ROOT);
    // Each operation holds a strong reference until unlock. Weak values let idle job
    // locks retire without sharing a stripe with an unrelated, potentially stuck job.
    private static final ConcurrentMap<String, ReentrantLock> LOCAL_LOCKS = new MapMaker().weakValues().makeMap();

    private LibvirtAblestackBackupStartHelper() { }

    private static ReentrantLock localLock(String jobId) {
        return LOCAL_LOCKS.computeIfAbsent(jobId, key -> new ReentrantLock());
    }

    private static void validate(ThirdPartyBackupStart.Plan plan) {
        if (plan != null && plan.nasSource != null) {
            if (!plan.validNasSource()) { throw new CloudRuntimeException("Invalid NAS backup source plan"); }
            return;
        }
        if (plan == null || plan.version != ThirdPartyBackupStart.VERSION || plan.jobId == null
                || !plan.jobId.matches("[A-Za-z0-9-]+") || plan.manifest == null
                || !plan.jobId.equals(plan.manifest.getBackupUuid()) || plan.hostId <= 0
                || plan.backupPath == null || !Path.of(plan.backupPath).isAbsolute()) {
            throw new CloudRuntimeException("Invalid volume backup start plan");
        }
        plan.manifest.validate(false);
        if (plan.manifest.getCurrentArtifacts().stream().anyMatch(artifact ->
                !Path.of(artifact.path).getParent().equals(Path.of(plan.backupPath)))) {
            throw new CloudRuntimeException("Backup start destination differs from its artifacts");
        }
    }

    static void validateVolumeCommand(String[] command, Path file) {
        if (command == null || java.util.Arrays.stream(command).anyMatch(java.util.Objects::isNull)) {
            throw new CloudRuntimeException("Prepared volume backup requires the fenced Python engine");
        }
        int engine = 0;
        if (command.length == 9) {
            Path script = Path.of(command[6]);
            if (!"python3".equals(command[0]) || !"--job-dir".equals(command[2])
                    || !file.getParent().equals(Path.of(command[3])) || !"--".equals(command[4])
                    || !script.resolveSibling("ablestack_backup_progress.py").equals(Path.of(command[1]))) {
                throw new CloudRuntimeException("Backup progress supervisor differs from its prepared source job");
            }
            engine = 5;
        } else if (command.length != 4) {
            throw new CloudRuntimeException("Prepared volume backup requires the fenced Python engine");
        }
        Path script = Path.of(command[engine + 1]);
        if (!"python3".equals(command[engine]) || !script.isAbsolute()
                || !script.endsWith("thirdparty_volume_backup.py")
                || !"--plan-file".equals(command[engine + 2]) || !file.equals(Path.of(command[engine + 3]))) {
            throw new CloudRuntimeException("Prepared volume backup requires the fenced Python engine");
        }
    }

    static ThirdPartyBackupStart.Plan nasPlan(org.apache.cloudstack.backup.AblestackNasTakeBackupCommand command) {
        ThirdPartyBackupStart.Plan plan = new Gson().fromJson(command.getSourceStartPlan(), ThirdPartyBackupStart.Plan.class);
        validate(plan);
        if (plan.nasSource == null || command.getOfflineGuard() != null || !plan.jobId.equals(command.getBackupJobId())
                || !plan.backupPath.equals(command.getBackupPath()) || !plan.sourceVmName().equals(command.getVmName())
                || !plan.nasSource.checkpointName.equals(command.getCheckpointName())
                || !plan.nasSource.backupType.equals(command.getBackupType())
                || !plan.nasSource.requestDigest.equals(command.sourceRequestDigest())) {
            throw new CloudRuntimeException("NAS command differs from its prepared source plan");
        }
        return plan;
    }

    static BackupAnswer launchNas(org.apache.cloudstack.backup.AblestackNasTakeBackupCommand command, Logger logger,
            Supplier<BackupAnswer> dispatch) {
        try {
            ThirdPartyBackupStart.Plan plan = nasPlan(command);
            if (LibvirtAblestackJobHistory.closed(plan.jobId)) { return new BackupAnswer(command, false, "NAS backup attempt is already retired"); }
            ReentrantLock local = localLock(plan.jobId);
            if (!local.tryLock()) { throw new CloudRuntimeException("NAS backup start control is busy; dispatch is unconfirmed"); }
            try {
                try (FileChannel channel = FileChannel.open(ROOT.resolve(plan.jobId + ".lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
                    if (lock == null) { throw new CloudRuntimeException("NAS backup start control is busy; dispatch is unconfirmed"); }
                    ThirdPartyBackupStart.Receipt receipt = read(plan);
                    if (receipt == null) { throw new CloudRuntimeException("NAS backup source has not been prepared"); }
                    if ("START_FAILED".equals(receipt.state)) { return new BackupAnswer(command, false, receipt.reason); }
                    if (!"PREPARED".equals(receipt.state)) { return new BackupAnswer(command, true, "The same NAS backup was already dispatched"); }
                    receipt.state = "DISPATCHED";
                    write(receipt);
                    return dispatch.get();
                }
            } finally { local.unlock(); }
        } catch (IOException | RuntimeException e) {
            logger.warn("NAS backup dispatch is unconfirmed for job [{}]", command.getBackupJobId(), e);
            return new BackupAnswer(command, false, e.getMessage());
        }
    }

    // Older Agents omitted retentionDays from a PREPARED receipt. Accept only that additive difference for control.
    static boolean legacyPreparedReceipt(JsonObject stored, ThirdPartyBackupStart.Plan plan) {
        if (stored == null || !stored.has("state") || !"PREPARED".equals(stored.get("state").getAsString())
                || !stored.has("plan") || !stored.get("plan").isJsonObject()) { return false; }
        JsonObject expected = new Gson().toJsonTree(plan).getAsJsonObject();
        if (!expected.has("manifest") || !expected.get("manifest").isJsonObject()) { return false; }
        JsonObject manifest = expected.getAsJsonObject("manifest");
        if (!manifest.has("volumes") || !manifest.get("volumes").isJsonArray()) { return false; }
        JsonArray volumes = manifest.getAsJsonArray("volumes");
        boolean omitted = false;
        for (int i = 0; i < volumes.size(); i++) {
            JsonObject volume = volumes.get(i).getAsJsonObject();
            if (!volume.has("chain") || !volume.get("chain").isJsonArray()) { return false; }
            JsonArray chain = volume.getAsJsonArray("chain");
            for (int j = 0; j < chain.size(); j++) {
                JsonObject artifact = chain.get(j).getAsJsonObject();
                omitted |= artifact.remove("retentionDays") != null;
            }
        }
        if (manifest.has("metadata") && manifest.get("metadata").isJsonObject()) {
            omitted |= manifest.getAsJsonObject("metadata").remove("retentionDays") != null;
        }
        return omitted && expected.equals(stored.getAsJsonObject("plan"));
    }

    private static ThirdPartyBackupStart.Receipt read(ThirdPartyBackupStart.Plan plan) throws IOException {
        return read(plan, false);
    }

    private static ThirdPartyBackupStart.Receipt read(ThirdPartyBackupStart.Plan plan, boolean allowLegacyPrepared) throws IOException {
        Path file = ROOT.resolve(plan.jobId + ".json");
        JsonObject history = LibvirtAblestackJobHistory.read(plan.jobId);
        String json;
        if (history != null) {
            if (!history.has("startReceipt") || history.get("startReceipt").isJsonNull()) { return null; }
            json = history.get("startReceipt").toString();
        } else {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) { return null; }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { throw new IOException("Backup start receipt is not a regular file"); }
            json = Files.readString(file);
        }
        ThirdPartyBackupStart.Receipt receipt = new Gson().fromJson(json, ThirdPartyBackupStart.Receipt.class);
        if (receipt == null || receipt.version != ThirdPartyBackupStart.VERSION || receipt.plan == null
                || !Set.of("PREPARED", "DISPATCHED", "STARTED", "START_FAILED").contains(receipt.state)) {
            throw new CloudRuntimeException("Backup start receipt differs from the exact dispatch plan");
        }
        if (!new Gson().toJsonTree(plan).equals(new Gson().toJsonTree(receipt.plan))) {
            if (!allowLegacyPrepared || !legacyPreparedReceipt(JsonParser.parseString(json).getAsJsonObject(), plan)) {
                throw new CloudRuntimeException("Backup start receipt differs from the exact dispatch plan");
            }
            receipt.plan = plan;
        }
        return receipt;
    }

    private static void write(ThirdPartyBackupStart.Receipt receipt) throws IOException {
        receipt.checkedAt = System.currentTimeMillis();
        LibvirtAblestackVolumeRestoreHelper.atomic(ROOT.resolve(receipt.plan.jobId + ".json"), new Gson().toJson(receipt));
        try (FileChannel directory = FileChannel.open(ROOT, StandardOpenOption.READ)) { directory.force(true); }
    }

    static ThirdPartyBackupStart.Receipt recorded(String jobId) throws IOException {
        if (jobId == null || !jobId.matches("[A-Za-z0-9-]+")) { return null; }
        Path file = ROOT.resolve(jobId + ".json");
        JsonObject history = LibvirtAblestackJobHistory.read(jobId);
        ThirdPartyBackupStart.Receipt receipt;
        if (history != null && history.has("startReceipt") && !history.get("startReceipt").isJsonNull()) {
            receipt = new Gson().fromJson(history.get("startReceipt"), ThirdPartyBackupStart.Receipt.class);
        } else {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) { return null; }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { throw new IOException("Backup start receipt is not a regular file"); }
            receipt = new Gson().fromJson(Files.readString(file), ThirdPartyBackupStart.Receipt.class);
        }
        validate(receipt == null ? null : receipt.plan);
        if (!jobId.equals(receipt.plan.jobId)) { throw new CloudRuntimeException("Backup start receipt belongs to another job"); }
        return read(receipt.plan);
    }

    static boolean unstartedFenced(String jobId) throws IOException {
        ThirdPartyBackupStart.Receipt receipt = recorded(jobId);
        if (receipt == null || !"START_FAILED".equals(receipt.state)
                || !Files.isRegularFile(Path.of(AblestackBackupFrameworkUtils.STAGING_ADMISSION_CLOSED_ROOT, jobId + ".closed"))) { return false; }
        Path job = Path.of(AblestackBackupFrameworkUtils.ASYNC_BACKUP_JOB_ROOT, jobId);
        for (String file : Set.of("volume-source-start.json", "volume-engine.json", "staging-admission-plan.json",
                "staging-admission-request.json", "volume-request.json", "volume-transfer-complete.json")) {
            if (Files.exists(job.resolve(file), LinkOption.NOFOLLOW_LINKS)) {
                throw new CloudRuntimeException("Host IO records conflict with an unstarted backup fence");
            }
        }
        return Files.isRegularFile(job.resolve("volume-cleanup.json"));
    }

    static ThirdPartyBackupStart.Receipt control(ThirdPartyBackupStart.Plan plan, String action, Logger logger) throws IOException {
        validate(plan);
        if (LibvirtAblestackJobHistory.closed(plan.jobId)) {
            ThirdPartyBackupStart.Receipt receipt = read(plan);
            if (receipt == null) { throw new CloudRuntimeException("Retired backup cannot be prepared again"); }
            return receipt;
        }
        // Serialize local threads before opening the lock file. POSIX record locks
        // can be released by closing another descriptor for this file in the same process.
        ReentrantLock local = localLock(plan.jobId);
        if (!local.tryLock()) { throw new CloudRuntimeException("Backup launch is being reconciled; retry shortly"); }
        try {
            Files.createDirectories(ROOT);
            // FileLock and Python lockf use the same POSIX record lock, unlike Python flock.
            try (FileChannel channel = FileChannel.open(ROOT.resolve(plan.jobId + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
                if (lock == null) { throw new CloudRuntimeException("Backup launch is being reconciled; retry shortly"); }
                ThirdPartyBackupStart.Receipt receipt = read(plan, true);
                if (LibvirtAblestackJobHistory.closed(plan.jobId)) {
                    if (receipt == null) { throw new CloudRuntimeException("Retired backup cannot be prepared again"); }
                    return receipt;
                }
                if (receipt == null) {
                    if (!"BACKUP_START_PREPARE".equals(action)) { throw new CloudRuntimeException("Backup start preparation is unconfirmed"); }
                    Path job = Path.of(AblestackBackupFrameworkUtils.ASYNC_BACKUP_JOB_ROOT, plan.jobId);
                    if (Files.exists(job.resolve("volume-plan.json"))
                            || !"UNKNOWN".equals(LibvirtAblestackAsyncBackupRunner.getJobState(plan.jobId, logger))) {
                        throw new CloudRuntimeException("Existing Host artifacts lack a matching backup start receipt");
                    }
                    receipt = new ThirdPartyBackupStart.Receipt();
                    receipt.plan = plan;
                    receipt.state = "PREPARED";
                    LibvirtAblestackStoppedBackupGuard.prepare(plan);
                    write(receipt);
                }
                if ("BACKUP_START_ABORT".equals(action) && !"STARTED".equals(receipt.state)) {
                    Path job = Path.of(AblestackBackupFrameworkUtils.ASYNC_BACKUP_JOB_ROOT, plan.jobId);
                    for (String file : Set.of("volume-source-start.json", "volume-engine.json", "staging-admission-plan.json",
                            "staging-admission-request.json", "volume-request.json", "volume-transfer-complete.json")) {
                        if (Files.exists(job.resolve(file), LinkOption.NOFOLLOW_LINKS)) {
                            throw new CloudRuntimeException("Host IO records conflict with an unstarted backup receipt");
                        }
                    }
                    // This write fences delayed Agent commands and Python workers before any source or staging IO.
                    receipt.state = "START_FAILED";
                    receipt.reason = "Backup engine did not initialize; this attempt is permanently blocked from starting";
                    write(receipt);
                    Path closed = Path.of(AblestackBackupFrameworkUtils.STAGING_ADMISSION_CLOSED_ROOT);
                    Files.createDirectories(closed);
                    LibvirtAblestackVolumeRestoreHelper.atomic(closed.resolve(plan.jobId + ".closed"), receipt.reason + "\n");
                    try (FileChannel directory = FileChannel.open(closed, StandardOpenOption.READ)) { directory.force(true); }
                    Files.createDirectories(job);
                    LibvirtAblestackStoppedBackupGuard.abort(plan);
                    LibvirtAblestackVolumeRestoreHelper.atomic(job.resolve("volume-cleanup.json"), "{\"state\":\"COMPLETED\"}");
                    LibvirtAblestackAsyncBackupRunner.markBackupStartFailed(plan, receipt.reason, logger);
                }
                return receipt;
            }
        } finally { local.unlock(); }
    }

    static BackupAnswer launch(Command command, Logger logger, String trace, String provider, String jobId, String vmName,
            String backupPath, String backupType, String planJson, Supplier<String[]> commandSupplier) {
        try {
            ThirdPartyBackupStart.Plan plan = new Gson().fromJson(planJson, ThirdPartyBackupStart.Plan.class);
            validate(plan);
            if (!plan.jobId.equals(jobId) || !plan.backupPath.equals(backupPath) || !plan.manifest.getVmName().equals(vmName)
                    || !plan.manifest.getBackupType().equalsIgnoreCase(backupType)
                    || !plan.manifest.getProvider().equals("ablestack-" + provider.toLowerCase(java.util.Locale.ROOT))) {
                throw new CloudRuntimeException("Backup command differs from its prepared start plan");
            }
            if (LibvirtAblestackJobHistory.closed(jobId)) { return new BackupAnswer(command, false, "Backup attempt is already retired"); }
            ReentrantLock local = localLock(plan.jobId);
            if (!local.tryLock()) { throw new CloudRuntimeException("Backup start control is busy; dispatch is unconfirmed"); }
            try {
                Files.createDirectories(ROOT);
                try (FileChannel channel = FileChannel.open(ROOT.resolve(jobId + ".lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE); FileLock lock = channel.tryLock()) {
                    if (lock == null) { throw new CloudRuntimeException("Backup start control is busy; dispatch is unconfirmed"); }
                    ThirdPartyBackupStart.Receipt receipt = read(plan);
                    if (receipt == null) { throw new CloudRuntimeException("Backup start has not been prepared"); }
                    if ("START_FAILED".equals(receipt.state)) { return new BackupAnswer(command, false, receipt.reason); }
                    if (!"PREPARED".equals(receipt.state)) { return new BackupAnswer(command, true, "The same backup start was already dispatched"); }
                    String[] scriptCommand = commandSupplier.get();
                    Path file = Path.of(AblestackBackupFrameworkUtils.ASYNC_BACKUP_JOB_ROOT, jobId, "volume-plan.json");
                    validateVolumeCommand(scriptCommand, file);
                    JsonObject sourcePlan = new Gson().fromJson(Files.readString(file), JsonObject.class);
                    if (sourcePlan == null || !new Gson().toJsonTree(plan.manifest).equals(sourcePlan.get("manifest"))) {
                        throw new CloudRuntimeException("Prepared source manifest differs from the backup start plan");
                    }
                    sourcePlan.add("backupStartPlan", new Gson().toJsonTree(plan));
                    LibvirtAblestackVolumeRestoreHelper.atomic(file, new Gson().toJson(sourcePlan));
                    receipt.state = "DISPATCHED";
                    write(receipt);
                    return LibvirtAblestackAsyncBackupRunner.startDetached(command, logger, trace, provider, jobId,
                            vmName, backupPath, backupType, scriptCommand, false);
                }
            } finally { local.unlock(); }
        } catch (IOException | RuntimeException e) {
            logger.warn("Volume backup start is unconfirmed for job [{}]: {}", jobId, e.getMessage(), e);
            return new BackupAnswer(command, false, e.getMessage());
        }
    }
}
