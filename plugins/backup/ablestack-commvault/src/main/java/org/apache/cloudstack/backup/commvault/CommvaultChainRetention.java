// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.
package org.apache.cloudstack.backup.commvault;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.apache.cloudstack.backup.Backup;
import org.apache.cloudstack.backup.BackupVO;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupRestore;
import org.apache.cloudstack.backup.ThirdPartyBackupVolumeService;
import org.apache.cloudstack.backup.ThirdPartyExternalRestore;
import org.apache.cloudstack.backup.AblestackBackupFrameworkUtils;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.StringUtils;

import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;

/** Extend required files to the dependent point's native expiry, without changing the shared Plan. */
public final class CommvaultChainRetention {
    static final long LEASE_SECONDS = 1800;
    private static final long RENEW_BEFORE_SECONDS = 600;
    private static final long RECHECK_SECONDS = 300;
    static final int ACTIVE_LOCK_WAIT_SECONDS = 120;
    public static final class Busy extends CloudRuntimeException {
        public Busy() { super("Commvault retention is being reconciled; retry shortly"); }
    }
    private final AblestackCommvaultClient client;
    private final BackupDao backups;
    private final BackupDetailsDao details;
    private final Clock clock;

    public static final class Copy {
        public String jobId;
        public String path;
        public String sourceHost;
        public String policyId;
        public String copyId;
        public String commcellId;
        public long original;
        public long managed;
        public long pending;
        public long retryAt;
        public long requesterBackupId;
    }

    public static final class State {
        public int version = 1;
        public String backupUuid;
        public String state;
        public String mode = "RETAIN";
        public String reason;
        public String protectedUntil;
        public long ownedUntil;
        public boolean expired;
        public boolean leaseActive;
        public long preparationUntil;
        public long checkedAt;
        public long nextCheckAt;
        public String checkedManifest;
        public Map<String, Copy> copies = new LinkedHashMap<>();
    }

    private static final class Point {
        private final Backup backup;
        private final ThirdPartyBackupManifest manifest;
        private final State state;

        private Point(Backup backup) {
            this.backup = backup;
            manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
            if (!"ablestack-commvault".equals(manifest.getProvider()) || !backup.getUuid().equals(manifest.getBackupUuid())) {
                throw new CloudRuntimeException("Commvault retention manifest belongs to another backup");
            }
            if (ThirdPartyBackupVolumeService.isDeletionPending(backup)) {
                throw new CloudRuntimeException("Commvault retention cannot change a backup pending deletion");
            }
            state = readState(backup);
            if (state.expired) {
                throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: the recovery point has already expired");
            }
        }
    }

    private static final class Reference {
        private final Point owner;
        private final ThirdPartyBackupManifest.Artifact artifact;
        private final AblestackCommvaultClient.ArtifactRetention observed;
        private final Copy copy;

        private Reference(Point owner, ThirdPartyBackupManifest.Artifact artifact,
                AblestackCommvaultClient.ArtifactRetention observed, Copy copy) {
            this.owner = owner;
            this.artifact = artifact;
            this.observed = observed;
            this.copy = copy;
        }
    }

    public CommvaultChainRetention(AblestackCommvaultClient client, BackupDao backups, BackupDetailsDao details) {
        this(client, backups, details, Clock.systemUTC());
    }

    CommvaultChainRetention(AblestackCommvaultClient client, BackupDao backups, BackupDetailsDao details, Clock clock) {
        this.client = client;
        this.backups = backups;
        this.details = details;
        this.clock = clock;
    }

    /** Expiration and renewal serialize on the same VM lock across management servers. */
    public static final class Guard implements AutoCloseable {
        private final GlobalLock lock;
        private Guard(GlobalLock lock) { this.lock = lock; }
        @Override public void close() { lock.unlock(); lock.releaseRef(); }
    }

    public static Guard acquire(long vmId) {
        return acquire(vmId, 1);
    }

    private static Guard acquire(long vmId, int timeoutSeconds) {
        GlobalLock lock = GlobalLock.getInternLock("backup.commvault.retention." + vmId);
        if (!lock.lock(timeoutSeconds)) {
            lock.releaseRef();
            throw new Busy();
        }
        return new Guard(lock);
    }

    /** A VM lock also serializes sibling points that need to extend the same parent Job. */
    public void protect(Backup backup, boolean active, boolean complete) {
        protect(backup, active, complete, false);
    }

    public void protectAvailable(Backup backup, boolean active, boolean complete) {
        protect(backup, active, complete, true);
    }

    private void protect(Backup backup, boolean active, boolean complete, boolean allowExtensionWarning) {
        // Catalog reconciliation can hold this lock across several native requests.
        // Foreground operations wait for it; periodic reconciliation can retry next poll.
        try (Guard guard = acquire(backup.getVmId(), active ? ACTIVE_LOCK_WAIT_SECONDS : 1)) {
            if (backup instanceof BackupVO) { backups.loadDetails((BackupVO) backup); }
            Point current = new Point(backup);
            try {
                current.manifest.validate(complete);
                active = active || hasRestoreReaders(backup);
                String signature = DigestUtils.sha256Hex(current.manifest.toJson() + ":" + active + ":" + complete);
                long now = clock.instant().getEpochSecond();
                if (active && "COMPLETED".equals(current.state.state) && signature.equals(current.state.checkedManifest)
                        && clock.millis() - current.state.checkedAt < 60000
                        && current.state.preparationUntil > now + RENEW_BEFORE_SECONDS) { return; }
                protectLocked(current, active, complete, signature, now, allowExtensionWarning);
            } catch (RuntimeException error) {
                current.state.state = "WAITING";
                current.state.reason = "COMMVAULT_RETENTION_UNCONFIRMED: " + error.getMessage();
                save(current);
                throw new CloudRuntimeException(current.state.reason, error);
            }
        }
    }

    private void protectLocked(Point current, boolean active, boolean complete, String signature, long now, boolean allowExtensionWarning) {
        Map<String, Point> owners = new LinkedHashMap<>();
        owners.put(current.backup.getUuid(), current);
        // Every referenced parent must still belong to this VM and expose the exact saved artifact.
        for (ThirdPartyBackupManifest.Artifact required : current.manifest.getRequiredArtifacts()) {
            if (current.backup.getUuid().equals(required.backupUuid)) { continue; }
            Point parent = owners.get(required.backupUuid);
            if (parent == null) {
                BackupVO backup = backups.findByUuid(required.backupUuid);
                if (backup == null || !Objects.equals(backup.getVmId(), current.backup.getVmId())
                        || !Objects.equals(backup.getZoneId(), current.backup.getZoneId())
                        || backup.getAccountId() != current.backup.getAccountId()
                        || (backup.getStatus() != Backup.Status.BackedUp && backup.getStatus() != Backup.Status.Restoring)) {
                    throw new CloudRuntimeException("Commvault retention ancestor ownership/state is unconfirmed: " + required.backupUuid);
                }
                backups.loadDetails(backup);
                parent = new Point(backup);
                parent.manifest.validate(true);
                if (!parent.manifest.getVmName().equals(current.manifest.getVmName())) {
                    throw new CloudRuntimeException("Commvault retention ancestor VM name differs");
                }
                owners.put(backup.getUuid(), parent);
            }
            if (parent.manifest.getCurrentArtifacts().stream().noneMatch(artifact -> sameArtifact(artifact, required))) {
                throw new CloudRuntimeException("Commvault retention ancestor artifact differs from its owner");
            }
        }
        Map<String, Reference> references = new LinkedHashMap<>();
        long nativeUntil = 0;
        boolean monitorOnly = false;
        boolean retentionReduced = false;
        for (Point owner : owners.values()) {
            monitorOnly |= "MONITOR_ONLY".equals(owner.state.mode);
            for (ThirdPartyBackupManifest.Artifact artifact : owner.manifest.getOwnedArtifacts()) {
                if (!artifact.completed || StringUtils.isBlank(artifact.externalId)) {
                    if (owner != current || complete) { throw new CloudRuntimeException("Commvault required artifact is incomplete"); }
                    continue;
                }
                AblestackCommvaultClient.ArtifactRetention observed = client.artifactRetention(artifact, owner.manifest.getVmName());
                Copy copy = owner.state.copies.get(artifact.externalId);
                if (copy == null) {
                    copy = new Copy();
                    copy.jobId = observed.jobId;
                    copy.path = artifact.path;
                    copy.sourceHost = artifact.sourceHost;
                    copy.policyId = observed.storagePolicyId;
                    copy.copyId = observed.copyId;
                    copy.commcellId = observed.commcellId;
                    copy.original = observed.retainedUntil;
                    owner.state.copies.put(artifact.externalId, copy);
                }
                validateCopy(copy, observed, artifact);
                Reference reference = new Reference(owner, artifact, observed, copy);
                if (references.putIfAbsent(observed.commcellId + ":" + observed.jobId, reference) != null) {
                    throw new CloudRuntimeException("One Commvault Job cannot own multiple Mold artifacts");
                }
                // Resolve a durable request before any other backup can submit an overlapping one.
                if (copy.pending > 0) {
                    if (observed.retainedUntil < copy.pending && !allowExtensionWarning) {
                        throw new CloudRuntimeException("Commvault retention acceptance is pending for Job " + copy.jobId);
                    }
                    if (observed.retainedUntil >= copy.pending) {
                        copy.managed = copy.pending;
                        copy.pending = 0;
                        copy.retryAt = 0;
                    }
                }
                retentionReduced |= observed.retainedUntil < Math.max(copy.original, copy.managed);
                if (observed.retainedUntil > Math.max(copy.original, copy.managed)) {
                    copy.original = observed.retainedUntil;
                }
                nativeUntil = Math.max(nativeUntil, copy.original);
            }
        }
        long ownedUntil = references.values().stream().filter(reference -> reference.owner == current)
                .mapToLong(reference -> reference.observed.retainedUntil).min().orElse(0);
        long observedUntil = references.values().stream().mapToLong(reference -> reference.observed.retainedUntil).min().orElse(0);
        if (allowExtensionWarning && !complete && observedUntil > 0 && observedUntil <= now) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: a required chain artifact has expired");
        }
        if (allowExtensionWarning && complete && observedUntil > 0 && observedUntil <= now) {
            // An expired dependency cannot be revived by retrying a retention request.
            current.state.ownedUntil = ownedUntil;
            current.state.leaseActive = false;
            current.state.preparationUntil = 0;
            current.state.checkedAt = clock.millis();
            current.state.checkedManifest = signature;
            current.state.protectedUntil = Instant.ofEpochSecond(observedUntil).toString();
            current.state.state = "COMPLETED";
            current.state.reason = "Commvault effective chain retention elapsed";
            if (ownedUntil > now) { current.state.expired = true; current.state.state = "EXPIRED"; }
            owners.values().forEach(this::save);
            if (active || current.backup.getStatus() == Backup.Status.BackingUp) { throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: a required chain artifact has expired"); }
            return;
        }
        if (active && !references.isEmpty() && ((complete && ownedUntil > 0 && ownedUntil <= now)
                || (!complete && ownedUntil == 0 && observedUntil <= now))) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: the selected recovery point has expired");
        }
        if (retentionReduced) {
            if (active || !complete || ownedUntil == 0 || ownedUntil > now) {
                throw new CloudRuntimeException("Commvault retention was reduced externally; chain protection is unconfirmed");
            }
            // An operator may shorten retention outside Mold. Confirmed expired files
            // must reach expiration cleanup rather than being extended back to an old receipt.
            current.state.leaseActive = false;
            current.state.preparationUntil = 0;
            current.state.ownedUntil = ownedUntil;
            current.state.protectedUntil = Instant.ofEpochSecond(observedUntil).toString();
            current.state.state = "COMPLETED";
            current.state.reason = "Commvault effective retention elapsed after an external change";
            current.state.checkedAt = clock.millis();
            current.state.checkedManifest = signature;
            owners.values().forEach(this::save);
            return;
        }
        current.state.leaseActive = active;
        if (!active) { current.state.preparationUntil = 0; }
        else if (current.state.preparationUntil <= now + RENEW_BEFORE_SECONDS) {
            current.state.preparationUntil = now + LEASE_SECONDS;
        }
        long target = Math.max(nativeUntil, current.state.preparationUntil);
        target = Math.max(target, references.values().stream().mapToLong(reference -> reference.copy.pending).max().orElse(0));
        // Persist originals for every owner before the first external write.
        owners.values().forEach(this::save);
        long verifiedUntil = Long.MAX_VALUE;
        boolean extensionAttempted = false;
        try {
            if (allowExtensionWarning && !monitorOnly && "WARNING".equals(current.state.state) && current.state.nextCheckAt > clock.millis()) {
                throw new CloudRuntimeException("Commvault retention extension will be checked at the next synchronization");
            }
            for (Reference reference : references.values()) {
                if (!monitorOnly && reference.observed.retainedUntil < target) {
                    Copy copy = reference.copy;
                    if (allowExtensionWarning && copy.pending > 0 && copy.retryAt > clock.millis()
                            && current.backup.getId() <= copy.requesterBackupId) {
                        throw new CloudRuntimeException("Commvault retention extension will be checked at the next synchronization");
                    }
                    copy.pending = target;
                    copy.retryAt = clock.instant().plusSeconds(RECHECK_SECONDS).toEpochMilli();
                    copy.requesterBackupId = current.backup.getId();
                    save(reference.owner);
                    try {
                        extensionAttempted = true;
                        client.retainArtifact(reference.observed, target);
                    } catch (AblestackCommvaultClient.RetentionUnsupported error) {
                        copy.pending = 0;
                        reference.owner.state.mode = "MONITOR_ONLY";
                        save(reference.owner);
                        monitorOnly = true;
                    } catch (AblestackCommvaultClient.RetentionRejected error) {
                        if (!allowExtensionWarning) { copy.pending = 0; }
                        save(reference.owner);
                        throw error;
                    }
                    if (!monitorOnly) {
                        AblestackCommvaultClient.ArtifactRetention verified = client.artifactRetention(
                                reference.artifact, reference.owner.manifest.getVmName());
                        validateCopy(copy, verified, reference.artifact);
                        if (verified.retainedUntil < target) {
                            throw new CloudRuntimeException("Commvault accepted retention but the actual expiration is not confirmed: " + copy.jobId);
                        }
                        copy.managed = target;
                        copy.pending = 0;
                        reference.observed.retainedUntil = verified.retainedUntil;
                        save(reference.owner);
                    }
                }
                verifiedUntil = Math.min(verifiedUntil, reference.observed.retainedUntil);
            }
        } catch (RuntimeException extensionFailure) {
            if (!allowExtensionWarning) { throw extensionFailure; }
            long availableUntil = Long.MAX_VALUE;
            long availableOwnedUntil = Long.MAX_VALUE;
            for (Reference reference : references.values()) {
                AblestackCommvaultClient.ArtifactRetention actual = client.artifactRetention(reference.artifact, reference.owner.manifest.getVmName());
                validateCopy(reference.copy, actual, reference.artifact);
                if (actual.retainedUntil <= now) { throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: a required chain artifact has expired"); }
                availableUntil = Math.min(availableUntil, actual.retainedUntil);
                if (reference.owner == current) { availableOwnedUntil = Math.min(availableOwnedUntil, actual.retainedUntil); }
            }
            if (availableUntil == Long.MAX_VALUE) { throw extensionFailure; }
            current.state.state = "WARNING";
            if (extensionAttempted) { current.state.nextCheckAt = clock.instant().plusSeconds(RECHECK_SECONDS).toEpochMilli(); }
            else if (current.state.nextCheckAt <= clock.millis()) {
                current.state.nextCheckAt = references.values().stream().filter(reference -> reference.copy.pending > 0)
                        .mapToLong(reference -> reference.copy.retryAt).filter(time -> time > clock.millis()).min()
                        .orElse(clock.instant().plusSeconds(RECHECK_SECONDS).toEpochMilli());
            }
            current.state.reason = "COMMVAULT_RETENTION_EXTENSION_FAILED: " + extensionFailure.getMessage();
            current.state.ownedUntil = availableOwnedUntil == Long.MAX_VALUE ? 0 : availableOwnedUntil;
            current.state.protectedUntil = Instant.ofEpochSecond(availableUntil).toString();
            current.state.leaseActive = false;
            current.state.preparationUntil = 0;
            current.state.checkedAt = clock.millis();
            current.state.checkedManifest = signature;
            owners.values().forEach(this::save);
            return;
        }
        current.state.mode = monitorOnly ? "MONITOR_ONLY" : "RETAIN";
        current.state.ownedUntil = references.values().stream().filter(reference -> reference.owner == current)
                .mapToLong(reference -> reference.observed.retainedUntil).min().orElse(0);
        if (active && complete && verifiedUntil <= now) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: a required chain artifact has expired");
        }
        current.state.state = allowExtensionWarning && monitorOnly && verifiedUntil < target ? "WARNING" : "COMPLETED";
        current.state.nextCheckAt = "WARNING".equals(current.state.state) ? clock.instant().plusSeconds(RECHECK_SECONDS).toEpochMilli() : 0;
        current.state.reason = monitorOnly ? "Commvault Job retention API is unavailable; restore requires every chain artifact to remain present" : null;
        current.state.protectedUntil = verifiedUntil == Long.MAX_VALUE ? null : Instant.ofEpochSecond(verifiedUntil).toString();
        current.state.checkedAt = clock.millis();
        current.state.checkedManifest = signature;
        owners.values().forEach(this::save);
    }

    public static boolean hasRestoreReaders(Backup backup) {
        return backup.getStatus() == Backup.Status.Restoring
                || java.util.Set.of("STARTING", "RUNNING").contains(StringUtils.defaultString(
                        backup.getDetail(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL)))
                || StringUtils.isNotBlank(backup.getDetail(ThirdPartyExternalRestore.PENDING_KEY))
                || (StringUtils.isNotBlank(backup.getDetail(ThirdPartyBackupRestore.PLAN_KEY))
                    && !"COMPLETED".equals(backup.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY)));
    }

    public static boolean isExpired(Backup backup) {
        return readState(backup).expired;
    }

    private static boolean sameArtifact(ThirdPartyBackupManifest.Artifact first, ThirdPartyBackupManifest.Artifact second) {
        return Objects.equals(first.externalId, second.externalId) && Objects.equals(first.jobId, second.jobId)
                && Objects.equals(first.path, second.path) && Objects.equals(first.sourceHost, second.sourceHost)
                && Objects.equals(first.sha256, second.sha256);
    }

    private static void validateCopy(Copy copy, AblestackCommvaultClient.ArtifactRetention observed, ThirdPartyBackupManifest.Artifact artifact) {
        if (observed == null || observed.retainedUntil <= 0 || copy.original <= 0
                || !Objects.equals(copy.jobId, observed.jobId) || !Objects.equals(copy.path, artifact.path)
                || !Objects.equals(copy.sourceHost, artifact.sourceHost) || !Objects.equals(copy.policyId, observed.storagePolicyId)
                || !Objects.equals(copy.copyId, observed.copyId) || !Objects.equals(copy.commcellId, observed.commcellId)) {
            throw new CloudRuntimeException("Commvault retention Job/copy identity changed");
        }
    }

    private static State readState(Backup backup) {
        String json = backup.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY);
        if (StringUtils.isBlank(json)) {
            State result = new State();
            result.backupUuid = backup.getUuid();
            return result;
        }
        State result = new Gson().fromJson(json, State.class);
        if (result == null || result.version != 1 || !backup.getUuid().equals(result.backupUuid) || result.copies == null) {
            throw new CloudRuntimeException("Commvault retention receipt is invalid");
        }
        return result;
    }

    private void save(Point point) {
        String json = new Gson().toJson(point.state);
        details.addDetail(point.backup.getId(), ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY, json, false);
        point.backup.getDetails().put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY, json);
    }
}
