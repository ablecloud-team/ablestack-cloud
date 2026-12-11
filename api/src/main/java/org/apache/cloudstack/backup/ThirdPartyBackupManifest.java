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

package org.apache.cloudstack.backup;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;

/** Catalog for one logical VM backup. Image payloads are transferred independently of this metadata. */
@JsonAdapter(ThirdPartyBackupManifest.ProviderRetentionAdapterFactory.class)
public class ThirdPartyBackupManifest {
    public static final int VERSION = 1;
    public static final String FILE_NAME = "backup-manifest.json";
    public static final String DETAIL_KEY = "thirdparty.volume.manifest";
    public static final String MODE_KEY = "thirdparty.staging.mode";
    public static final String PREPARATION_DETAILS_KEY = "thirdparty.volume.preparation.details";
    public static final String VOLUME_MODE = "VOLUME";
    public static final String DELETE_PROGRESS_KEY = "thirdparty.volume.delete.progress";
    public static final String CATALOG_FAILURE_KEY = "thirdparty.volume.catalog.failure";
    public static final String CATALOG_KEY = "thirdparty.volume.catalog";
    public static final long EXPIRATION_CONFIRMATION_MS = java.util.concurrent.TimeUnit.MINUTES.toMillis(3);
    public static final String CLEANUP_STATE_KEY = "thirdparty.volume.cleanup.state";
    public static final String CLEANUP_DETAILS_KEY = "thirdparty.volume.cleanup.details";
    public static final String SOURCE_CLEANUP_STATE_KEY = "thirdparty.volume.source.cleanup.state";
    public static final String SOURCE_CLEANUP_DETAILS_KEY = "thirdparty.volume.source.cleanup.details";
    public static final String JOB_CLEANUP_STATE_KEY = "thirdparty.volume.job.cleanup.state";
    public static final String JOB_CLEANUP_DETAILS_KEY = "thirdparty.volume.job.cleanup.details";
    public static final String FINALIZATION_STATE_KEY = "thirdparty.volume.finalization.state";
    public static final String FINALIZATION_DETAILS_KEY = "thirdparty.volume.finalization.details";
    public static final String LOCAL_FINALIZATION_STATE_KEY = "thirdparty.volume.local.finalization.state";
    public static final String RETENTION_PROTECTION_KEY = "thirdparty.volume.retention.protection";

    /** A failed query keeps the last confirmed inventory; it is never evidence of expiration. */
    public static class Catalog {
        public String state;
        public long checkedAt;
        public long attemptedAt;
        public long expiredSince;
        public List<String> missing = new ArrayList<>();
        public String error;
    }

    private int version = VERSION;
    private String provider;
    private String backupUuid;
    private String vmName;
    private String timestamp;
    private String backupType;
    private String parentBackupUuid;
    private boolean complete;
    private AblestackSharedRawBackup.Plan offlineGuard;
    private SourceConfiguration sourceConfiguration;
    private GuestQuiesce guestQuiesce;
    private List<Volume> volumes = new ArrayList<>();
    private Artifact metadata;

    /** Source identity and Mold hardware/network settings, independent of a temporary QEMU domain. */
    public static class SourceConfiguration {
        public String vmUuid;
        public java.util.Map<String, String> details = new java.util.LinkedHashMap<>();
    }

    /** Actual filesystem quiesce outcome; absent in backups created by older Agents. */
    public static class GuestQuiesce {
        public boolean requested;
        public String status;
    }

    @JsonAdapter(ThirdPartyBackupManifest.ArtifactRetentionAdapterFactory.class)
    public static class Artifact {
        /** Optional additive entry for NetBackup UI file restores; older metadata directories remain supported. */
        public String restoreEntry;
        public String backupUuid;
        public String path;
        public String sourceHost;
        public String externalId;
        public String jobId;
        /** Provider protocol and exact container/configuration identities; jobId remains the execution session. */
        public String transferProtocol;
        public String externalBackupId;
        public String externalJobId;
        public String externalJobName;
        public String backupTime;
        private transient java.util.Map<String, Integer> providerNumbers;

        public Integer getProviderNumber(String name) {
            return providerNumbers == null ? null : providerNumbers.get(name);
        }

        public void setProviderNumber(String name, Integer value) {
            if (providerNumbers == null) {
                providerNumbers = new java.util.HashMap<>();
            }
            if (value == null) {
                providerNumbers.remove(name);
            } else {
                providerNumbers.put(name, value);
            }
        }
        public String checkpointName;
        public String parentCheckpointName;
        public long size;
        public String sha256;
        public boolean completed;
        public boolean submissionPending;
        public boolean externalTerminal;
        public String externalFailure;
        public long submittedAt;
    }

    public static class ArtifactRetentionAdapterFactory implements TypeAdapterFactory {
        @Override
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (type.getRawType() != Artifact.class) {
                return null;
            }
            TypeAdapter<T> delegate = gson.getDelegateAdapter(this, type);
            return new TypeAdapter<T>() {
                @Override
                public void write(JsonWriter out, T value) throws IOException {
                    JsonElement tree = delegate.toJsonTree(value);
                    Integer days = value == null ? null : ((Artifact) value).getProviderNumber("retentionDays");
                    if (tree != null && tree.isJsonObject() && days != null && days != 0) {
                        tree.getAsJsonObject().addProperty("retentionDays", days);
                    }
                    gson.toJson(tree, out);
                }

                @Override
                public T read(JsonReader in) throws IOException {
                    JsonElement tree = JsonParser.parseReader(in);
                    Integer days = extractRetention(tree);
                    T value = delegate.fromJsonTree(tree);
                    if (value != null && days != null) {
                        ((Artifact) value).setProviderNumber("retentionDays", days);
                    }
                    return value;
                }
            };
        }

        private static Integer extractRetention(JsonElement tree) {
            if (tree == null || !tree.isJsonObject()) {
                return null;
            }
            JsonObject artifact = tree.getAsJsonObject();
            JsonElement days = artifact.remove("retentionDays");
            return days == null || days.isJsonNull() || "0".equals(days.getAsString()) ? null : days.getAsInt();
        }
    }

    public static class Volume {
        public BackupVolumeAllocation allocation;
        public String uuid;
        public long deviceId;
        public long provisionedBytes;
        public String engine;
        public List<Artifact> chain = new ArrayList<>();
    }

    public static class ProviderRetentionAdapterFactory implements TypeAdapterFactory {
        @Override
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (type.getRawType() != ThirdPartyBackupManifest.class) {
                return null;
            }
            TypeAdapter<T> delegate = gson.getDelegateAdapter(this, type);
            return new TypeAdapter<T>() {
                @Override
                public void write(JsonWriter out, T value) throws IOException {
                    JsonElement tree = delegate.toJsonTree(value);
                    stripNonVeeamRetention(tree);
                    gson.toJson(tree, out);
                }

                @Override
                public T read(JsonReader in) throws IOException {
                    JsonElement tree = JsonParser.parseReader(in);
                    stripNonVeeamRetention(tree);
                    return delegate.fromJsonTree(tree);
                }
            };
        }

        private static void stripNonVeeamRetention(JsonElement tree) {
            if (tree == null || !tree.isJsonObject()) {
                return;
            }
            JsonObject manifest = tree.getAsJsonObject();
            JsonElement provider = manifest.get("provider");
            if (provider != null && provider.isJsonPrimitive() && "ablestack-veeam".equals(provider.getAsString())) {
                return;
            }
            JsonElement metadata = manifest.get("metadata");
            if (metadata != null && metadata.isJsonObject()) {
                metadata.getAsJsonObject().remove("retentionDays");
            }
            JsonElement volumes = manifest.get("volumes");
            if (volumes == null || !volumes.isJsonArray()) {
                return;
            }
            for (JsonElement volume : volumes.getAsJsonArray()) {
                if (volume == null || !volume.isJsonObject()) {
                    continue;
                }
                JsonElement chain = volume.getAsJsonObject().get("chain");
                if (chain == null || !chain.isJsonArray()) {
                    continue;
                }
                for (JsonElement artifact : chain.getAsJsonArray()) {
                    if (artifact != null && artifact.isJsonObject()) {
                        artifact.getAsJsonObject().remove("retentionDays");
                    }
                }
            }
        }
    }

    public static ThirdPartyBackupManifest fromJson(String json) {
        final ThirdPartyBackupManifest result = new Gson().fromJson(json, ThirdPartyBackupManifest.class);
        if (result == null) {
            throw new CloudRuntimeException("Missing third-party backup manifest");
        }
        result.validate(false);
        return result;
    }

    public String toJson() {
        validate(false);
        return new Gson().toJson(this);
    }

    /** Durable exact catalog references prove transfer completion even without a Host response. */
    public static boolean hasCompletedTransfers(Backup backup) {
        if (backup == null || !VOLUME_MODE.equals(backup.getDetail(MODE_KEY))) { return false; }
        try {
            ThirdPartyBackupManifest manifest = fromJson(backup.getDetail(DETAIL_KEY));
            manifest.validate(true);
            return backup.getUuid().equals(manifest.backupUuid)
                    && manifest.getOwnedArtifacts().stream().allMatch(artifact -> backup.getUuid().equals(artifact.backupUuid));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Added, removed, resized or replaced disks require a new Full chain. */
    public static boolean canContinue(Backup parent, String provider, String vmName, String engine,
            List<? extends com.cloud.storage.Volume> sourceVolumes) {
        if (parent == null || BackupDeletionService.isPending(parent) || blank(parent.getDetail(DETAIL_KEY)) || !blank(parent.getDetail(DELETE_PROGRESS_KEY))
                || !blank(parent.getDetail(CATALOG_FAILURE_KEY))) {
            return false;
        }
        try {
            ThirdPartyBackupManifest manifest = fromJson(parent.getDetail(DETAIL_KEY));
            manifest.validate(true);
            return manifest.offlineGuard == null && provider.equals(manifest.provider) && vmName.equals(manifest.vmName)
                    && sourceVolumes.size() == manifest.volumes.size()
                    && sourceVolumes.stream().allMatch(source -> manifest.volumes.stream().anyMatch(volume ->
                            volume.uuid.equals(source.getUuid()) && volume.deviceId == source.getDeviceId()
                                    && volume.provisionedBytes == source.getSize() && engine.equals(volume.engine)));
        } catch (CloudRuntimeException e) {
            return false;
        }
    }

    /** Details must be loaded. Cleanup still validates ownership and dependencies before deleting anything. */
    public static List<Backup> orderBackupsForCleanup(List<Backup> backups) {
        Map<String, Backup> remaining = new LinkedHashMap<>();
        Map<String, Set<String>> ancestors = new HashMap<>();
        Map<String, Set<String>> dependents = new HashMap<>();
        for (Backup backup : backups) { remaining.put(backup.getUuid(), backup); }
        for (Backup backup : backups) {
            Set<String> references = new LinkedHashSet<>();
            if (VOLUME_MODE.equals(backup.getDetail(MODE_KEY))) {
                try {
                    fromJson(backup.getDetail(DETAIL_KEY)).getRequiredArtifacts().stream()
                            .map(artifact -> artifact.backupUuid).filter(uuid -> uuid != null && !uuid.isBlank())
                            .forEach(references::add);
                } catch (RuntimeException e) {
                    // Malformed points still reach their provider's validation and cannot authorize deletion.
                }
            }
            for (String key : List.of("nas.parent.backup.uuid", "commvault.parent.backup.uuid", "netbackup.parent.backup.uuid",
                    "ablestack.veeam.parent.backup.uuid", "veeam.parent.backup.uuid")) {
                String parent = backup.getDetail(key);
                if (parent != null && !parent.isBlank()) { references.add(parent); }
            }
            for (String parent : references) {
                if (backup.getUuid().equals(parent) || !remaining.containsKey(parent)) { continue; }
                ancestors.computeIfAbsent(backup.getUuid(), key -> new LinkedHashSet<>()).add(parent);
                dependents.computeIfAbsent(parent, key -> new HashSet<>()).add(backup.getUuid());
            }
        }
        ArrayDeque<Backup> ready = new ArrayDeque<>();
        for (Backup backup : backups) {
            if (!dependents.containsKey(backup.getUuid())) { ready.addLast(backup); }
        }
        List<Backup> ordered = new ArrayList<>();
        while (!ready.isEmpty()) {
            Backup backup = ready.removeFirst();
            remaining.remove(backup.getUuid());
            ordered.add(backup);
            for (String parent : ancestors.getOrDefault(backup.getUuid(), Collections.emptySet())) {
                Set<String> waiting = dependents.get(parent);
                waiting.remove(backup.getUuid());
                if (waiting.isEmpty()) { ready.addLast(remaining.get(parent)); }
            }
        }
        // Cyclic points remain protected by the coordinator; unrelated chains can still be cleaned.
        ordered.addAll(remaining.values());
        return ordered;
    }

    public static ThirdPartyBackupManifest create(String provider, String backupUuid, String vmName, String timestamp,
            String backupType, String sourceHost, String backupPath, String engine, List<Backup.VolumeInfo> volumeInfos,
            String parentJson, String parentCheckpoint) {
        ThirdPartyBackupManifest manifest = new ThirdPartyBackupManifest();
        manifest.provider = provider;
        manifest.backupUuid = backupUuid;
        manifest.vmName = vmName;
        manifest.timestamp = timestamp;
        manifest.backupType = backupType;
        ThirdPartyBackupManifest parent = parentJson == null ? null : fromJson(parentJson);
        if (parent != null) {
            parent.validate(true);
            if (!provider.equals(parent.provider) || !vmName.equals(parent.vmName)
                    || parent.volumes.size() != volumeInfos.size()) {
                throw new CloudRuntimeException("Incremental manifest does not match the VM volume plan");
            }
            manifest.parentBackupUuid = parent.backupUuid;
        }
        for (Backup.VolumeInfo info : volumeInfos) {
            Volume volume = new Volume();
            volume.uuid = info.getUuid();
            volume.deviceId = info.getDeviceId();
            volume.provisionedBytes = info.getSize();
            volume.engine = engine;
            volume.allocation = info.getAllocation();
            if (parent != null) {
                Volume previous = parent.volumes.stream().filter(v -> v.uuid.equals(info.getUuid())).findFirst()
                        .orElseThrow(() -> new CloudRuntimeException("Incremental volume has no parent artifact"));
                if (previous.provisionedBytes != info.getSize() || previous.deviceId != info.getDeviceId()
                        || !engine.equals(previous.engine) || (previous.allocation != null && volume.allocation != null
                            && (!previous.allocation.intent.equals(volume.allocation.intent) || !previous.allocation.format.equals(volume.allocation.format)))) {
                    throw new CloudRuntimeException("Incremental source volume changed since its parent backup");
                }
                volume.chain.addAll(previous.chain);
            }
            Artifact artifact = new Artifact();
            artifact.backupUuid = backupUuid;
            artifact.path = backupPath + "/" + info.getPath();
            artifact.sourceHost = sourceHost;
            artifact.checkpointName = timestamp;
            artifact.parentCheckpointName = parentCheckpoint;
            volume.chain.add(artifact);
            manifest.volumes.add(volume);
        }
        manifest.validate(false);
        return manifest;
    }

    public void validate(boolean requireComplete) {
        if (sourceConfiguration != null && (blank(sourceConfiguration.vmUuid) || sourceConfiguration.details == null
                || (offlineGuard != null && !java.util.Objects.equals(sourceConfiguration.vmUuid, offlineGuard.vmUuid)))) {
            throw new CloudRuntimeException("Original VM configuration identity is unconfirmed");
        }
        if (offlineGuard != null && (!"FULL".equalsIgnoreCase(backupType) || parentBackupUuid != null
                || offlineGuard.version != 1 || !java.util.Objects.equals(backupUuid, offlineGuard.jobId) || !"BACKUP".equals(offlineGuard.operation))) {
            throw new CloudRuntimeException("GFS2_RAW_INCREMENTAL_UNSUPPORTED: offline shared RAW requires an independent FULL backup");
        }
        if (version != VERSION || !ThirdPartyBackupStagingService.isStagingProvider(provider)
                || blank(backupUuid) || blank(vmName) || blank(timestamp) || volumes == null || volumes.isEmpty()) {
            throw new CloudRuntimeException("Invalid third-party volume backup manifest");
        }
        final Set<String> ids = new HashSet<>();
        final Set<Long> devices = new HashSet<>();
        for (Volume volume : volumes) {
            if (volume == null || blank(volume.uuid) || !ids.add(volume.uuid) || !devices.add(volume.deviceId)
                    || volume.provisionedBytes <= 0 || blank(volume.engine) || volume.chain == null || volume.chain.isEmpty()) {
                throw new CloudRuntimeException("Invalid or duplicate volume in backup manifest");
            }
            if (volume.allocation != null) {
                volume.allocation.validate();
                if (!volume.uuid.equals(volume.allocation.volumeUuid) || volume.provisionedBytes != volume.allocation.bytes) {
                    throw new CloudRuntimeException("Backup allocation differs from the source volume");
                }
            }
            final Set<String> paths = new HashSet<>();
            for (Artifact artifact : volume.chain) {
                if (artifact == null || blank(artifact.path) || !artifact.path.startsWith("/")
                        || !paths.add(artifact.path) || artifact.path.indexOf('\n') >= 0 || artifact.path.indexOf('\r') >= 0
                        || blank(artifact.backupUuid)) {
                    throw new CloudRuntimeException("Invalid volume artifact in backup manifest");
                }
                if (requireComplete && (!artifact.completed || artifact.submissionPending || blank(artifact.jobId)
                        || blank(artifact.externalId) || blank(artifact.sourceHost))) {
                    throw new CloudRuntimeException("A volume artifact has not been confirmed by the backup provider");
                }
            }
        }
        if (requireComplete && (!complete || metadata == null || !metadata.completed || metadata.submissionPending
                || blank(metadata.jobId) || blank(metadata.externalId))) {
            throw new CloudRuntimeException("The logical backup metadata job has not completed");
        }
    }

    /** Peak image staging is one artifact, including every required Full/incremental step. */
    public long getRequiredStagingBytes() {
        validate(false);
        return volumes.stream().mapToLong(volume -> volume.provisionedBytes).max().orElseThrow();
    }

    public List<Artifact> getCurrentArtifacts() {
        final List<Artifact> result = new ArrayList<>();
        for (Volume volume : volumes) {
            Artifact current = volume.chain.get(volume.chain.size() - 1);
            if (!backupUuid.equals(current.backupUuid)) {
                throw new CloudRuntimeException("Volume manifest leaf belongs to another logical backup");
            }
            result.add(current);
        }
        return Collections.unmodifiableList(result);
    }

    /** Only these artifacts belong to this recovery point; ancestors remain owned by their original backup. */
    public List<Artifact> getOwnedArtifacts() {
        List<Artifact> result = new ArrayList<>(getCurrentArtifacts());
        if (metadata != null) {
            if (!backupUuid.equals(metadata.backupUuid)) {
                throw new CloudRuntimeException("Metadata belongs to another logical backup");
            }
            result.add(metadata);
        }
        return Collections.unmodifiableList(result);
    }

    public List<Artifact> getRequiredArtifacts() {
        List<Artifact> result = new ArrayList<>();
        volumes.forEach(volume -> result.addAll(volume.chain));
        if (metadata != null) { result.add(metadata); }
        return Collections.unmodifiableList(result);
    }

    public boolean references(String uuid) {
        return volumes.stream().flatMap(volume -> volume.chain.stream()).anyMatch(artifact -> uuid.equals(artifact.backupUuid));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    public String getProvider() { return provider; }
    public void setProvider(String value) { provider = value; }
    public String getBackupUuid() { return backupUuid; }
    public void setBackupUuid(String value) { backupUuid = value; }
    public String getVmName() { return vmName; }
    public SourceConfiguration getSourceConfiguration() { return sourceConfiguration; }
    public void setSourceConfiguration(SourceConfiguration value) { sourceConfiguration = value; }
    public GuestQuiesce getGuestQuiesce() { return guestQuiesce; }
    public void setGuestQuiesce(GuestQuiesce value) { guestQuiesce = value; }
    public String getSourceVmUuid() { return sourceConfiguration == null ? offlineGuard == null ? null : offlineGuard.vmUuid : sourceConfiguration.vmUuid; }
    public void setVmName(String value) { vmName = value; }
    public String getTimestamp() { return timestamp; }
    public void setTimestamp(String value) { timestamp = value; }
    public String getBackupType() { return backupType; }
    public AblestackSharedRawBackup.Plan getOfflineGuard() { return offlineGuard; }
    public void setOfflineGuard(AblestackSharedRawBackup.Plan guard) { offlineGuard = guard; }
    public void setBackupType(String value) { backupType = value; }
    public String getParentBackupUuid() { return parentBackupUuid; }
    public void setParentBackupUuid(String value) { parentBackupUuid = value; }
    public List<Volume> getVolumes() { return volumes; }
    public void setVolumes(List<Volume> value) { volumes = value; }
    public Artifact getMetadata() { return metadata; }
    public void setMetadata(Artifact value) { metadata = value; }
    public boolean isComplete() { return complete; }
    public void setComplete(boolean value) { complete = value; }
}
