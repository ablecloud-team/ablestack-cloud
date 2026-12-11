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
package com.cloud.vm.process;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import javax.inject.Inject;

import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.framework.config.dao.ConfigurationDao;
import org.apache.cloudstack.storage.datastore.db.TemplateDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.TemplateDataStoreVO;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.EndPoint;
import org.apache.cloudstack.engine.subsystem.api.storage.EndPointSelector;
import org.apache.cloudstack.utils.security.ChecksumValue;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.ComputeChecksumCommand;
import com.cloud.dc.DataCenterDetailVO;
import com.cloud.dc.DataCenterVO;
import com.cloud.dc.dao.DataCenterDao;
import com.cloud.dc.dao.DataCenterDetailsDao;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.Storage.ImageFormat;
import com.cloud.storage.VMTemplateStorageResourceAssoc;
import com.cloud.storage.VMTemplateStorageResourceAssoc.Status;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.VMTemplateZoneVO;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.storage.dao.VMTemplateZoneDao;
import com.cloud.template.VirtualMachineTemplate.State;
import com.cloud.user.AccountManager;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Managed Tools media is stored with its zone; the legacy catalog remains readable during migration. */
public class VmProcessToolsIsoRegistry {
    private static final Logger LOGGER = LogManager.getLogger(VmProcessToolsIsoRegistry.class);
    private static final String PREFIX = "vm.process.tools.iso.x86_64.";
    private static final String LOCK = "vm.process.tools.iso.catalog";
    private static final Gson GSON = new Gson();
    private static final int METADATA_LIMIT = 65536;
    private static final int SLOT_LIMIT = 1024;

    @Inject private ConfigurationDao configDao;
    @Inject private DataCenterDao zones;
    @Inject private DataCenterDetailsDao details;
    @Inject private VMTemplateDao templates;
    @Inject private VMTemplateZoneDao templateZones;
    @Inject private TemplateDataStoreDao templateStores;
    @Inject private DataStoreManager stores;
    @Inject private EndPointSelector endpoints;
    @Inject private AccountManager accounts;

    static final class Release {
        private final String isoId;
        private final String sha256;
        private final long bytes;
        private final String sourceCommit;
        private final String runId;
        private final List<String> versions;
        private final String revision;

        Release(String isoId, String sha256, long bytes, String sourceCommit, String runId, List<String> versions, String revision) {
            this.isoId = isoId;
            this.sha256 = sha256;
            this.bytes = bytes;
            this.sourceCommit = sourceCommit;
            this.runId = runId;
            this.versions = versions;
            this.revision = revision;
        }

        String isoId() { return isoId; }
        String sha256() { return sha256; }
        long bytes() { return bytes; }
        List<String> versions() { return versions; }
        String revision() { return revision; }

        boolean supports(String version) {
            return versions.stream().anyMatch(entry -> entry.equals(version) || entry.equals("Server " + version)
                    || entry.endsWith(".x") && (version.equals(entry.substring(0, entry.length() - 2))
                            || version.startsWith(entry.substring(0, entry.length() - 1))));
        }

        Release activated() {
            return new Release(isoId, sha256, bytes, sourceCommit, runId, versions, UUID.randomUUID().toString());
        }
    }

    private static final class Slot {
        private final Release active;
        private final Release previous;

        Slot(Release active, Release previous) {
            this.active = active;
            this.previous = previous;
        }

        Release active() { return active; }
        Release previous() { return previous; }
    }

    String legacyConfig() {
        return configDao.getValue(VmProcessCapabilityServiceImpl.TOOLS_ISO_CATALOG.key());
    }

    Release active(long zoneId, String family) {
        return slot(zoneId, family).active();
    }

    private Slot slot(long zoneId, String family) {
        DataCenterDetailVO detail = details.findDetail(zoneId, PREFIX + family);
        if (detail == null) return new Slot(null, null);
        try {
            Slot slot = GSON.fromJson(detail.getValue(), Slot.class);
            if (slot == null || !valid(slot.active()) || (slot.previous() != null && !valid(slot.previous()))) {
                throw new IllegalArgumentException("Invalid Tools ISO record");
            }
            return slot;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid Tools ISO record", ex);
        }
    }

    private static boolean valid(Release release) {
        return release != null && release.isoId() != null && release.sha256() != null && release.bytes() > 0
                && release.revision() != null && release.versions() != null && !release.versions().isEmpty();
    }

    VmProcessToolsIsoCatalog.IsoMetadata metadata(long zoneId, String isoId) {
        return metadata(zoneId, templates.findByUuidIncludingRemoved(isoId));
    }

    private VmProcessToolsIsoCatalog.IsoMetadata metadata(long zoneId, VMTemplateVO iso) {
        if (iso == null) return null;
        boolean active = iso.getRemoved() == null && iso.getState() == State.Active;
        VMTemplateZoneVO zoneRef = templateZones.findByZoneTemplate(zoneId, iso.getId());
        boolean inZone = zoneRef != null && zoneRef.getRemoved() == null;
        String status = active ? "MATCHED" : "DELETED";
        if (active && inZone && readyCopies(zoneId, iso.getId()).isEmpty()) {
            TemplateDataStoreVO ref = templateStores.findByTemplateZone(iso.getId(), zoneId, DataStoreRole.Image);
            if (ref != null && VMTemplateStorageResourceAssoc.ERROR_DOWNLOAD_STATES.contains(ref.getDownloadState())) {
                String error = ref.getErrorString();
                status = error != null && error.toLowerCase(java.util.Locale.ROOT).contains("checksum")
                        ? "CHECKSUM_MISMATCH" : "DOWNLOAD_FAILED";
            } else {
                status = "NOT_READY";
            }
        }
        return new VmProcessToolsIsoCatalog.IsoMetadata(iso.getName(), iso.getArch() == null ? null : iso.getArch().getType(),
                iso.getChecksum(), iso.getFormat() == ImageFormat.ISO, active, iso.isBootable(), inZone, status);
    }

    private List<TemplateDataStoreVO> readyCopies(long zoneId, long isoId) {
        return templateStores.listByTemplateZoneDownloadStatus(isoId, zoneId, Status.DOWNLOADED).stream()
                .filter(copy -> copy.getInstallPath() != null && !copy.getInstallPath().isBlank())
                .collect(java.util.stream.Collectors.toList());
    }

    private void requireAdmin() {
        if (!accounts.isRootAdmin(CallContext.current().getCallingAccount().getId())) {
            throw new PermissionDeniedException("Only a root administrator can manage Tools ISO media.");
        }
    }

    Map<String, Object> catalog(long zoneId) {
        requireAdmin();
        DataCenterVO zone = requireZone(zoneId);
        String legacy = legacyConfig();
        List<Map<String, Object>> entries = new ArrayList<>();
        for (String family : VmProcessToolsIsoCatalog.FAMILIES) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("family", family);
            row.put("arch", "x86_64");
            try {
                Slot slot = slot(zoneId, family);
                Release active = slot.active();
                if (active == null) {
                    row.putAll(VmProcessToolsIsoCatalog.legacySelection(legacy, zone.getUuid(), family, id -> metadata(zoneId, id)));
                } else {
                    row.putAll(VmProcessToolsIsoCatalog.selection(zone.getUuid(), family, active.isoId(),
                            metadata(zoneId, active.isoId()), active.revision()));
                    row.put("isoId", active.isoId());
                    row.put("release", active);
                    row.put("previous", slot.previous());
                }
                row.put("revision", active == null ? "" : active.revision());
            } catch (IllegalArgumentException ex) {
                row.put("status", "INVALID_CONFIG");
            }
            entries.add(row);
        }
        List<Map<String, String>> legacyRows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        String legacyStatus = "OK";
        try {
            for (String id : VmProcessToolsIsoCatalog.legacyIds(legacy, true)) {
                VmProcessToolsIsoCatalog.IsoMetadata metadata = metadata(zoneId, id);
                String family = metadata == null ? null : VmProcessToolsIsoCatalog.isoFamily(metadata.name);
                String status = !seen.add(id) ? "DUPLICATE" : metadata == null ? "DELETED" : family == null ? "INVALID_MEDIA"
                        : VmProcessToolsIsoCatalog.selection(zone.getUuid(), family, id, metadata, "").get("status");
                legacyRows.add(Map.of("isoId", id, "status", status, "name", metadata == null ? "" : metadata.name));
            }
        } catch (RuntimeException ex) {
            legacyStatus = "INVALID_CONFIG";
        }
        return Map.of("zoneId", zone.getUuid(), "entries", entries, "legacy", legacyRows, "legacyStatus", legacyStatus);
    }

    Map<String, Object> change(long zoneId, String family, String action, String revision, Long isoId, String manifest, String sums) {
        requireAdmin();
        DataCenterVO zone = requireZone(zoneId);
        if (!VmProcessToolsIsoCatalog.FAMILIES.contains(family)) throw new InvalidParameterValueException("Unsupported Tools ISO family.");
        Slot original = slot(zoneId, family);
        checkRevision(original, revision);
        Release candidate;
        switch (action) {
            case "restore":
                candidate = original.previous();
                if (candidate == null) throw new InvalidParameterValueException("No previous Tools ISO is retained.");
                break;
            case "forget":
                candidate = null;
                break;
            case "validate":
            case "activate":
                VMTemplateVO iso = isoId == null ? null : templates.findById(isoId);
                if (iso == null) throw new InvalidParameterValueException("Select a registered Tools ISO.");
                candidate = fromManifest(iso.getUuid(), family, manifest, sums);
                break;
            default:
                throw new InvalidParameterValueException("Unknown Tools ISO operation.");
        }
        if (candidate != null) verifyCopies(zone, family, candidate);
        if ("validate".equals(action)) return Map.of("status", "VERIFIED", "candidate", candidate);
        return withLock(() -> {
            Slot current = slot(zoneId, family);
            checkRevision(current, revision);
            Release previous = current.active();
            if (candidate == null && previous == null) throw new InvalidParameterValueException("No Tools ISO is active.");
            Release next = candidate == null ? previous.activated() : candidate.activated();
            if (candidate != null) {
                Map<String, String> currentMedia = VmProcessToolsIsoCatalog.selection(zone.getUuid(), family, next.isoId(),
                        metadata(zoneId, next.isoId()), next.revision());
                requireAvailable(currentMedia);
            }
            Release retained = candidate == null ? null
                    : previous != null && previous.isoId().equals(next.isoId()) ? current.previous() : previous;
            String value = GSON.toJson(new Slot(next, retained));
            if (value.length() > SLOT_LIMIT) throw new InvalidParameterValueException("Tools ISO release metadata is too large.");
            Transaction.execute((TransactionCallback<Void>) status -> {
                String key = PREFIX + family;
                details.persist(zoneId, key, value);
                DataCenterDetailVO saved = details.findDetail(zoneId, key);
                if (saved == null || !value.equals(saved.getValue())) {
                    throw new CloudRuntimeException("Could not persist the complete Tools ISO record.");
                }
                return null;
            });
            LOGGER.info("Tools ISO catalog {}: zone={}, family={}, ISO={}, previous={}, user={}", action, zone.getUuid(),
                    family, next.isoId(), retained == null ? null : retained.isoId(), CallContext.current().getCallingUserId());
            return Map.of("status", "UPDATED", "release", next);
        });
    }

    private static void checkRevision(Slot slot, String requested) {
        String actual = slot.active() == null ? "" : slot.active().revision();
        if (!actual.equals(requested == null ? "" : requested)) {
            throw new InvalidParameterValueException("Tools ISO catalog changed. Refresh it and try again.");
        }
    }

    private DataCenterVO requireZone(long zoneId) {
        DataCenterVO zone = zones.findById(zoneId);
        if (zone == null) throw new InvalidParameterValueException("Zone not found.");
        return zone;
    }

    static Release fromManifest(String id, String family, String manifest, String sums) {
        if (manifest == null || sums == null || manifest.length() > METADATA_LIMIT || sums.length() > METADATA_LIMIT) {
            throw new InvalidParameterValueException("Provide the release manifest.json and SHA256SUMS.");
        }
        try {
            JsonObject root = JsonParser.parseString(manifest).getAsJsonObject();
            String source = root.get("sourceCommit").getAsString();
            String run = root.get("workflowRunId").getAsString();
            if (root.get("schemaVersion").getAsInt() != 1 || !source.matches("[0-9a-f]{40}") || !run.matches("[0-9]{1,20}")) {
                throw new IllegalArgumentException("Invalid release provenance");
            }
            Release release = null;
            for (var entry : root.getAsJsonArray("artifacts")) {
                JsonObject artifact = entry.getAsJsonObject();
                if (!family.equals(artifact.get("family").getAsString()) || !"x86_64".equals(artifact.get("arch").getAsString())) continue;
                String path = artifact.get("path").getAsString();
                String sha256 = artifact.get("sha256").getAsString();
                long bytes = artifact.get("bytes").getAsLong();
                if (release != null || !sha256.matches("[0-9a-f]{64}") || bytes <= 0
                        || !path.matches("[A-Za-z0-9._-]{1,160}\\.iso")
                        || sums.lines().filter(line -> line.equals(sha256 + "  " + path)).count() != 1) {
                    throw new IllegalArgumentException("Artifact does not match SHA256SUMS");
                }
                List<String> versions = new ArrayList<>();
                artifact.getAsJsonArray("versions").forEach(version -> {
                    String scope = version.getAsString();
                    if (!scope.matches("(?:Server )?[0-9]{1,4}(?:\\.(?:[0-9]{1,2}|x)){0,2}")) {
                        throw new IllegalArgumentException("Invalid guest version");
                    }
                    versions.add(scope);
                });
                if (versions.isEmpty() || versions.size() > 8) throw new IllegalArgumentException("Missing guest versions");
                release = new Release(id, sha256, bytes, source, run, List.copyOf(versions), "");
            }
            if (release != null) return release;
        } catch (RuntimeException ex) {
            throw new InvalidParameterValueException("Tools ISO manifest and SHA256SUMS do not describe a valid release.");
        }
        throw new InvalidParameterValueException("Tools ISO manifest contains no artifact for this OS family and architecture.");
    }

    private void verifyCopies(DataCenterVO zone, String family, Release candidate) {
        requireAvailable(VmProcessToolsIsoCatalog.selection(zone.getUuid(), family, candidate.isoId(),
                metadata(zone.getId(), candidate.isoId()), ""));
        VMTemplateVO iso = templates.findByUuid(candidate.isoId());
        if (iso == null) throw new InvalidParameterValueException("Tools ISO was deleted during validation.");
        List<TemplateDataStoreVO> copies = readyCopies(zone.getId(), iso.getId());
        if (copies.isEmpty()) throw new InvalidParameterValueException("Tools ISO has no Ready copy in the selected zone.");
        for (TemplateDataStoreVO copy : copies) {
            DataStore store = stores.getDataStore(copy.getDataStoreId(), DataStoreRole.Image);
            EndPoint endpoint = store == null ? null : endpoints.select(store);
            if (endpoint == null) throw new InvalidParameterValueException("Tools ISO image store is not reachable for verification.");
            if (copy.getSize() != candidate.bytes()) throw new InvalidParameterValueException("Tools ISO byte size does not match the manifest.");
            ComputeChecksumCommand command = new ComputeChecksumCommand(store.getTO(), copy.getInstallPath(), "SHA-256");
            command.setWait(60);
            Answer answer = endpoint.sendMessage(command);
            if (answer == null || !answer.getResult() || !matchesSha256(candidate.sha256(), answer.getDetails())) {
                throw new InvalidParameterValueException("Tools ISO checksum could not be verified against the manifest.");
            }
        }
    }

    static boolean matchesSha256(String expected, String reported) {
        ChecksumValue checksum = new ChecksumValue(reported);
        return "SHA-256".equalsIgnoreCase(checksum.getAlgorithm()) && expected.equalsIgnoreCase(checksum.getChecksum());
    }

    static void requireAvailable(Map<String, String> media) {
        if (!"MATCHED".equals(media.get("status"))) {
            throw new InvalidParameterValueException("Tools ISO is unavailable: " + media.get("status"));
        }
    }

    Map<String, String> currentSelection(long zoneId, String family) {
        DataCenterVO zone = requireZone(zoneId);
        Release release = active(zoneId, family);
        if (release == null) {
            return VmProcessToolsIsoCatalog.legacySelection(legacyConfig(), zone.getUuid(), family, id -> metadata(zoneId, id));
        }
        return VmProcessToolsIsoCatalog.selection(zone.getUuid(), family, release.isoId(),
                metadata(zoneId, release.isoId()), release.revision());
    }

    public <T> T withLock(Supplier<T> operation) {
        GlobalLock lock = GlobalLock.getInternLock(LOCK);
        try {
            if (!lock.lock(10)) throw new CloudRuntimeException("Tools ISO catalog is busy. Try again.");
            try {
                return operation.get();
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    public void checkDeletion(VMTemplateVO iso, Long zoneId) {
        String legacy = legacyConfig();
        String legacyFamily = VmProcessToolsIsoCatalog.isoFamily(iso.getName());
        List<DataCenterVO> checkZones = zoneId == null ? zones.listAll() : List.of(requireZone(zoneId));
        for (DataCenterVO zone : checkZones) {
            long id = zone.getId();
            for (String family : VmProcessToolsIsoCatalog.FAMILIES) {
                Slot slot = slot(id, family);
                if (references(slot.active(), iso) || references(slot.previous(), iso)
                        || slot.active() == null && family.equals(legacyFamily)
                        && iso.getUuid().equals(VmProcessToolsIsoCatalog.legacySelection(legacy, zone.getUuid(), family,
                                key -> metadata(id, key)).get("isoId"))) {
                    LOGGER.info("Tools ISO deletion rejected: zone={}, family={}, ISO={}, user={}",
                            zone.getUuid(), family, iso.getUuid(), CallContext.current().getCallingUserId());
                    throw new InvalidParameterValueException("Tools ISO is protected in " + zone.getName() + " (" + family
                            + "). Activate a replacement and release the retained ISO in Tools ISO Management before deleting it.");
                }
            }
        }
    }

    private static boolean references(Release release, VMTemplateVO iso) {
        return release != null && iso.getUuid().equals(release.isoId());
    }
}
