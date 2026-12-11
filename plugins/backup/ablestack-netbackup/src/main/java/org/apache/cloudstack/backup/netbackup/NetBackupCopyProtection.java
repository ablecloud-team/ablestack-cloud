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
package org.apache.cloudstack.backup.netbackup;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import org.apache.cloudstack.backup.Backup;
import org.apache.cloudstack.backup.BackupVO;
import org.apache.cloudstack.backup.ThirdPartyBackupCopies;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupVolumeService;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;

/** Observe native duplication independently of a verified, usable primary recovery point. */
public final class NetBackupCopyProtection {
    private static final long POLL_SECONDS = 30;
    private final AblestackNetBackupClient client;
    private final BackupDao backups;
    private final BackupDetailsDao details;
    private final Clock clock;

    public NetBackupCopyProtection(AblestackNetBackupClient client, BackupDao backups, BackupDetailsDao details) {
        this(client, backups, details, Clock.systemUTC());
    }

    NetBackupCopyProtection(AblestackNetBackupClient client, BackupDao backups, BackupDetailsDao details, Clock clock) {
        this.client = client; this.backups = backups; this.details = details; this.clock = clock;
    }

    public static boolean needsPolling(Backup backup) {
        try {
            ThirdPartyBackupCopies.State state = ThirdPartyBackupCopies.read(backup);
            return state == null || state.nextCheckAt > 0;
        } catch (RuntimeException e) { return true; }
    }

    public ThirdPartyBackupCopies.State refresh(Backup backup, boolean force) {
        GlobalLock lock = GlobalLock.getInternLock("backup.netbackup.copies." + backup.getUuid());
        if (!lock.lock(1)) { lock.releaseRef(); throw new CloudRuntimeException("NetBackup copy outcomes are being reconciled; retry shortly"); }
        try {
            if (backup instanceof BackupVO) { backups.loadDetails((BackupVO) backup); }
            if (ThirdPartyBackupVolumeService.isDeletionPending(backup)) {
                throw new CloudRuntimeException("NetBackup copy reconciliation cannot change a backup pending deletion");
            }
            ThirdPartyBackupCopies.State previous = ThirdPartyBackupCopies.read(backup);
            if (!force && previous != null && previous.nextCheckAt > clock.millis()
                    && (!previous.restoreAvailable || previous.verifiedUntil != null
                        && Instant.parse(previous.verifiedUntil).isAfter(clock.instant()))) { return previous; }
            return refreshLocked(backup, previous);
        } finally { lock.unlock(); lock.releaseRef(); }
    }

    private ThirdPartyBackupCopies.State refreshLocked(Backup backup, ThirdPartyBackupCopies.State previous) {
        ThirdPartyBackupCopies.State state = new ThirdPartyBackupCopies.State();
        state.backupUuid = backup.getUuid(); state.provider = "ablestack-netbackup"; state.checkedAt = clock.millis();
        Map<String, AblestackNetBackupClient.CopyInspection> inspections = new LinkedHashMap<>();
        final Map<String, Backup> owners;
        try { owners = owners(backup); }
        catch (RuntimeException e) {
            state.offsiteConfigured = previous == null ? null : previous.offsiteConfigured;
            state.primaryReason = e.getMessage(); state.offsiteReason = e.getMessage();
            state.nextCheckAt = clock.instant().plusSeconds(POLL_SECONDS).toEpochMilli();
            save(backup, state);
            return state;
        }
        boolean nativePending = false;
        boolean unknown = false;
        boolean configured = false;
        boolean inspectedOwn = false;
        for (Backup owner : owners.values()) {
            ThirdPartyBackupManifest manifest = manifest(owner);
            String policy = "USER_BACKUP".equals(owner.getDetail("netbackup.transfer.mode")) ? owner.getDetail("netbackup.policy.name") : null;
            for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
                if (inspections.containsKey(artifact.externalId)) { throw new CloudRuntimeException("NetBackup image is shared by different copy owners"); }
                try {
                    AblestackNetBackupClient.CopyInspection inspection = client.inspectImageCopies(artifact, artifact == manifest.getMetadata(), policy);
                    inspections.put(artifact.externalId, inspection);
                    for (ThirdPartyBackupCopies.Copy copy : inspection.copies.values()) {
                        retainConfirmedCancellation(copy, inspection, previous);
                        copy.owned = backup.getUuid().equals(owner.getUuid());
                        state.copies.add(copy);
                    }
                    if (backup.getUuid().equals(owner.getUuid())) {
                        inspectedOwn = true;
                        configured |= Boolean.TRUE.equals(inspection.offsiteConfigured);
                        unknown |= inspection.offsiteConfigured == null;
                        nativePending |= inspection.image != null && !inspection.image.slpComplete;
                        if (inspection.error != null) { state.offsiteReason = inspection.error; }
                    }
                } catch (RuntimeException e) {
                    unknown = true;
                    state.primaryReason = e.getMessage(); state.offsiteReason = e.getMessage();
                    inspections.put(artifact.externalId, new AblestackNetBackupClient.CopyInspection());
                }
            }
        }
        state.offsiteConfigured = configured ? Boolean.TRUE : unknown || !inspectedOwn ? previous == null ? null : previous.offsiteConfigured : Boolean.FALSE;
        Set<String> common = commonScopes(inspections, null);
        Set<String> primary = commonScopes(inspections, "PRIMARY");
        List<String> ordered = new ArrayList<>(common);
        ordered.sort(Comparator.comparingInt(scope -> primary.contains(scope) ? 0 : 1));
        Set<String> protectedScopes = new LinkedHashSet<>();
        Map<String, String> failures = new LinkedHashMap<>();
        Set<String> extensionWarnings = new LinkedHashSet<>();
        for (String scope : ordered) {
            try {
                NetBackupChainRetention retention = new NetBackupChainRetention(client, backups, details, clock);
                retention.protectAvailableRecovery(backup, 0, true, scope);
                NetBackupChainRetention.State receipt = new Gson().fromJson(
                        backup.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY), NetBackupChainRetention.State.class);
                if (receipt == null || receipt.verifiedUntil == null || !Instant.parse(receipt.verifiedUntil).isAfter(clock.instant())) {
                    throw new CloudRuntimeException("NetBackup recovery scope has no confirmed future expiration");
                }
                if ("WARNING".equals(receipt.state)) {
                    extensionWarnings.add(scope);
                    failures.put(scope, receipt.reason);
                } else { protectedScopes.add(scope); }
                if (!state.restoreAvailable) {
                    state.restoreAvailable = true; state.restoreScope = scope; state.verifiedUntil = receipt.verifiedUntil;
                }
            } catch (RuntimeException e) { failures.put(scope, e.getMessage()); }
        }
        state.primaryState = protectedScopes.stream().anyMatch(primary::contains) ? "VERIFIED"
                : !primary.isEmpty() ? "UNPROTECTED" : state.copies.stream().anyMatch(copy -> "PRIMARY".equals(copy.role)
                        && copy.expiration != null && !Instant.parse(copy.expiration).isAfter(clock.instant())) ? "EXPIRED" : "UNAVAILABLE";
        if (!"VERIFIED".equals(state.primaryState) && state.primaryReason == null) {
            state.primaryReason = failures.entrySet().stream().filter(entry -> primary.contains(entry.getKey())).map(Map.Entry::getValue)
                    .findFirst().orElse("The complete primary image chain is not available");
        }
        if (unknown) { state.offsiteState = "UNKNOWN"; }
        else { summarizeOffsite(state, common, protectedScopes, failures); }
        // Native SLP processing owns its retries. Maintain ancestor leases while copies are pending,
        // without undoing the independently verified usability of the primary chain.
        if (Boolean.TRUE.equals(state.offsiteConfigured) && nativePending) {
            try { new NetBackupChainRetention(client, backups, details, clock).protect(backup, 0, true); }
            catch (RuntimeException e) {
                if (state.offsiteReason == null) { state.offsiteReason = e.getMessage(); }
            }
        }
        if ((nativePending && !Boolean.FALSE.equals(state.offsiteConfigured)) || unknown
                || (!state.restoreAvailable && !failures.isEmpty()) || "VERIFYING".equals(state.offsiteState)) {
            state.nextCheckAt = clock.instant().plusSeconds(POLL_SECONDS).toEpochMilli();
        }
        if (!extensionWarnings.isEmpty()) {
            state.nextCheckAt = clock.instant().plusSeconds(300).toEpochMilli();
            if (state.verifiedUntil != null) { state.nextCheckAt = Math.min(state.nextCheckAt, Instant.parse(state.verifiedUntil).toEpochMilli()); }
        }
        for (Backup owner : owners.values()) {
            NetBackupChainRetention.State receipt = new Gson().fromJson(owner.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY),
                    NetBackupChainRetention.State.class);
            if (receipt == null || !owner.getUuid().equals(receipt.backupUuid)) { continue; }
            for (ThirdPartyBackupCopies.Copy copy : state.copies) {
                NetBackupChainRetention.CopyState managed = receipt.copies.get(copy.imageId + ":" + copy.number);
                if (copy.backupUuid.equals(owner.getUuid()) && managed != null && !managed.externallyChanged
                        && managed.managed != null && Objects.equals(copy.scope, managed.scope) && Objects.equals(copy.copyDate, managed.copyDate)) {
                    copy.expiration = managed.managed;
                }
            }
            if (receipt.nextCheckAt > 0 && (state.nextCheckAt == 0 || receipt.nextCheckAt < state.nextCheckAt)) {
                state.nextCheckAt = Math.max(clock.millis() + POLL_SECONDS * 1000, receipt.nextCheckAt);
            }
        }
        save(backup, state);
        return state;
    }

    private void retainConfirmedCancellation(ThirdPartyBackupCopies.Copy copy, AblestackNetBackupClient.CopyInspection inspection,
            ThirdPartyBackupCopies.State previous) {
        // NetBackup may purge a canceled SLP copy when a manual copy is added. Keep
        // the confirmed outcome only while its native record and catalog copy are absent.
        if (previous == null || inspection.error != null || inspection.image == null || !inspection.image.slpComplete
                || !copy.expected || !"OFFSITE".equals(copy.role) || copy.available || copy.nativeState != null
                || !"FAILED".equals(copy.state) || copy.expiration != null || copy.copyDate != null) { return; }
        for (ThirdPartyBackupCopies.Copy prior : previous.copies) {
            if (Objects.equals(copy.backupUuid, prior.backupUuid) && Objects.equals(copy.imageId, prior.imageId)
                    && copy.number == prior.number && copy.metadata == prior.metadata && prior.expected
                    && "OFFSITE".equals(prior.role) && "CANCELED".equals(prior.state) && "CANCELLED".equals(prior.nativeState)) {
                copy.state = prior.state; copy.nativeState = prior.nativeState; copy.error = prior.error;
                copy.jobId = prior.jobId; copy.jobState = prior.jobState; copy.jobStatus = prior.jobStatus;
                copy.retryCount = prior.retryCount; copy.lastRetryAt = prior.lastRetryAt;
                return;
            }
        }
    }

    private void save(Backup backup, ThirdPartyBackupCopies.State state) {
        String json = new Gson().toJson(state);
        details.addDetail(backup.getId(), ThirdPartyBackupCopies.DETAIL_KEY, json, false);
        if (backup.getDetails() != null) { backup.getDetails().put(ThirdPartyBackupCopies.DETAIL_KEY, json); }
    }

    private Set<String> commonScopes(Map<String, AblestackNetBackupClient.CopyInspection> inspections, String role) {
        Set<String> common = null;
        for (AblestackNetBackupClient.CopyInspection image : inspections.values()) {
            Set<String> available = new LinkedHashSet<>();
            for (ThirdPartyBackupCopies.Copy copy : image.copies.values()) {
                if (copy.available && copy.scope != null && (role == null || role.equals(copy.role))) { available.add(copy.scope); }
            }
            if (common == null) { common = available; }
            else { common.retainAll(available); }
        }
        return common == null ? Set.of() : common;
    }

    private void summarizeOffsite(ThirdPartyBackupCopies.State state, Set<String> common,
            Set<String> protectedScopes, Map<String, String> failures) {
        if (Boolean.FALSE.equals(state.offsiteConfigured)) { state.offsiteState = "NOT_CONFIGURED"; return; }
        List<ThirdPartyBackupCopies.Copy> expected = new ArrayList<>();
        for (ThirdPartyBackupCopies.Copy copy : state.copies) {
            if (copy.owned && copy.expected && "OFFSITE".equals(copy.role)) { expected.add(copy); }
        }
        if (expected.isEmpty()) { state.offsiteState = "UNKNOWN"; return; }
        if (expected.stream().allMatch(copy -> copy.available && protectedScopes.contains(copy.scope))) {
            state.offsiteState = "COMPLETED"; return;
        }
        if (expected.stream().allMatch(copy -> copy.available)) {
            boolean completeChain = expected.stream().allMatch(copy -> common.contains(copy.scope));
            state.offsiteState = completeChain ? "VERIFYING" : "PARTIAL";
            state.offsiteReason = expected.stream().map(copy -> failures.get(copy.scope)).filter(Objects::nonNull).findFirst()
                    .orElse("Secondary images do not have a complete protected parent chain on the same destination");
            return;
        }
        for (String candidate : List.of("CANCELED", "FAILED", "UNKNOWN", "PAUSED", "RETRYING", "RUNNING", "VERIFYING", "EXPIRED", "PENDING")) {
            ThirdPartyBackupCopies.Copy matching = expected.stream().filter(copy -> candidate.equals(copy.state)).findFirst().orElse(null);
            if (matching != null) {
                state.offsiteState = candidate;
                if (matching.error != null) { state.offsiteReason = matching.error; }
                return;
            }
        }
        state.offsiteState = "PENDING";
    }

    private Map<String, Backup> owners(Backup backup) {
        Map<String, Backup> owners = new LinkedHashMap<>();
        owners.put(backup.getUuid(), backup);
        ThirdPartyBackupManifest manifest = manifest(backup);
        for (ThirdPartyBackupManifest.Artifact artifact : manifest.getRequiredArtifacts()) {
            if (owners.containsKey(artifact.backupUuid)) { continue; }
            BackupVO parent = backups.findByUuid(artifact.backupUuid);
            if (parent == null || parent.getStatus() != Backup.Status.BackedUp || parent.getAccountId() != backup.getAccountId()
                    || !Objects.equals(parent.getVmId(), backup.getVmId()) || !Objects.equals(parent.getZoneId(), backup.getZoneId())) {
                throw new CloudRuntimeException("NetBackup copy ancestor ownership or status is unconfirmed");
            }
            backups.loadDetails(parent);
            if (ThirdPartyBackupVolumeService.isDeletionPending(parent)) { throw new CloudRuntimeException("NetBackup copy ancestor is pending deletion"); }
            manifest(parent);
            owners.put(parent.getUuid(), parent);
        }
        return owners;
    }

    private ThirdPartyBackupManifest manifest(Backup backup) {
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        manifest.validate(true);
        if (!backup.getUuid().equals(manifest.getBackupUuid()) || !"ablestack-netbackup".equals(manifest.getProvider())) {
            throw new CloudRuntimeException("NetBackup copy manifest ownership is unconfirmed");
        }
        return manifest;
    }
}
