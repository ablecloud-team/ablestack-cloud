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

import java.util.List;

import com.cloud.storage.Volume;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class ThirdPartyBackupManifestRetentionSerializationTest {
    private final Gson gson = new Gson();

    private ThirdPartyBackupRestore.Plan plan(String provider) {
        ThirdPartyBackupRestore.Plan plan = new ThirdPartyBackupRestore.Plan();
        plan.jobId = "restore-1";
        plan.manifest = ThirdPartyBackupManifest.create(provider, "backup-1", "vm-1", "point", "FULL", "host-1",
                "/staging/" + provider + "/vm-1/point", "QCOW2",
                List.of(new Backup.VolumeInfo("volume-1", "root.qcow2", Volume.Type.ROOT, 1024L, 0L,
                                null, null, null),
                        new Backup.VolumeInfo("volume-2", "data.qcow2", Volume.Type.DATADISK, 2048L, 1L,
                                null, null, null)), null, null);
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.backupUuid = "backup-1";
        metadata.path = "/staging/" + provider + "/vm-1/point/backup-manifest.json";
        metadata.sourceHost = "host-1";
        plan.manifest.setMetadata(metadata);
        return plan;
    }

    private void addLegacyRetention(JsonObject manifest) {
        for (com.google.gson.JsonElement volume : manifest.getAsJsonArray("volumes")) {
            for (com.google.gson.JsonElement artifact : volume.getAsJsonObject().getAsJsonArray("chain")) {
                artifact.getAsJsonObject().addProperty("retentionDays", 0);
            }
        }
        manifest.getAsJsonObject("metadata").addProperty("retentionDays", 0);
    }

    @Test
    public void newNonVeeamRestorePlansDoNotSendRetentionDays() {
        for (String provider : List.of("ablestack-commvault", "ablestack-netbackup")) {
            ThirdPartyBackupRestore.Plan plan = plan(provider);
            plan.manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 0));
            String json = gson.toJson(plan);
            assertFalse(json.contains("retentionDays"));
            assertEquals(gson.fromJson(json, com.google.gson.JsonElement.class),
                    gson.toJsonTree(gson.fromJson(json, ThirdPartyBackupRestore.Plan.class)));

            ThirdPartyBackupRestore.Operation operation = new ThirdPartyBackupRestore.Operation();
            operation.plan = plan;
            assertFalse(gson.toJson(operation).contains("retentionDays"));
            ThirdPartyBackupRestore.StartReceipt receipt = new ThirdPartyBackupRestore.StartReceipt();
            receipt.plan = plan;
            assertFalse(gson.toJson(receipt).contains("retentionDays"));

            ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
            request.artifact = plan.manifest.getOwnedArtifacts().get(0);
            assertFalse(gson.toJson(request).contains("retentionDays"));

            plan.manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 7));
            assertFalse(gson.toJson(plan).contains("retentionDays"));
        }
    }

    @Test
    public void nonVeeamBackupStartAndReceiptsNeverStoreRetentionDays() {
        for (String provider : List.of("ablestack-commvault", "ablestack-netbackup")) {
            ThirdPartyBackupManifest manifest = plan(provider).manifest;
            manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 0));
            ThirdPartyBackupStart.Plan start = new ThirdPartyBackupStart.Plan();
            start.manifest = manifest;
            ThirdPartyBackupStart.Operation operation = new ThirdPartyBackupStart.Operation();
            operation.plan = start;
            ThirdPartyBackupStart.Receipt receipt = new ThirdPartyBackupStart.Receipt();
            receipt.plan = start;

            assertFalse(manifest.toJson().contains("retentionDays"));
            assertFalse(gson.toJson(start).contains("retentionDays"));
            assertFalse(gson.toJson(operation).contains("retentionDays"));
            assertFalse(gson.toJson(receipt).contains("retentionDays"));
            manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 7));
            assertFalse(gson.toJson(operation).contains("retentionDays"));
        }
    }

    @Test
    public void veeamRestorePlanKeepsVerifiedRetentionDays() {
        ThirdPartyBackupRestore.Plan plan = plan("ablestack-veeam");
        plan.manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 7));
        assertTrue(gson.toJson(plan).contains("\"retentionDays\":7"));
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        request.artifact = plan.manifest.getOwnedArtifacts().get(0);
        assertTrue(gson.toJson(request).contains("\"retentionDays\":7"));
        ThirdPartyBackupManifest restored = ThirdPartyBackupManifest.fromJson(plan.manifest.toJson());
        restored.getOwnedArtifacts().forEach(artifact -> assertEquals(Integer.valueOf(7), artifact.getProviderNumber("retentionDays")));
        assertEquals(JsonParser.parseString(plan.manifest.toJson()), JsonParser.parseString(restored.toJson()));
    }

    @Test
    public void legacyNonVeeamRestoreAcknowledgementsRetainTheirOriginalShape() {
        for (String provider : List.of("ablestack-commvault", "ablestack-netbackup")) {
            ThirdPartyBackupRestore.Plan oldPlan = plan(provider);
            String absentField = gson.toJson(oldPlan);
            assertFalse(gson.toJson(gson.fromJson(absentField, ThirdPartyBackupRestore.Plan.class)).contains("retentionDays"));

            JsonObject explicitZero = JsonParser.parseString(absentField).getAsJsonObject();
            JsonObject manifest = explicitZero.getAsJsonObject("manifest");
            addLegacyRetention(manifest);
            ThirdPartyBackupRestore.Plan legacy = gson.fromJson(explicitZero, ThirdPartyBackupRestore.Plan.class);
            assertEquals(JsonParser.parseString(absentField), gson.toJsonTree(legacy));
            assertFalse(gson.toJson(legacy).contains("retentionDays"));

            ThirdPartyBackupRestore.StartReceipt receipt = new ThirdPartyBackupRestore.StartReceipt();
            receipt.plan = legacy;
            assertEquals(gson.toJson(oldPlan), gson.toJson(receipt.plan));
        }
    }

    @Test
    public void legacyNonVeeamManifestDoesNotResendDefaultRetentionDays() {
        for (String provider : List.of("ablestack-commvault", "ablestack-netbackup")) {
            ThirdPartyBackupManifest manifest = plan(provider).manifest;
            manifest.getOwnedArtifacts().forEach(artifact -> artifact.setProviderNumber("retentionDays", 0));
            String json = manifest.toJson();
            assertFalse(json.contains("retentionDays"));
            assertEquals(Integer.valueOf(0), manifest.getOwnedArtifacts().get(0).getProviderNumber("retentionDays"));
            JsonObject legacy = JsonParser.parseString(json).getAsJsonObject();
            addLegacyRetention(legacy);
            ThirdPartyBackupManifest restored = ThirdPartyBackupManifest.fromJson(legacy.toString());
            restored.getOwnedArtifacts().forEach(artifact -> assertEquals(null, artifact.getProviderNumber("retentionDays")));
        }
    }

    @Test
    public void restoredNonVeeamMetadataMatchesOnlyTheSameVolumeCatalog() {
        for (String provider : List.of("ablestack-commvault", "ablestack-netbackup")) {
            ThirdPartyBackupManifest selected = plan(provider).manifest;
            JsonObject legacy = JsonParser.parseString(selected.toJson()).getAsJsonObject();
            addLegacyRetention(legacy);
            ThirdPartyBackupManifest restored = ThirdPartyBackupManifest.fromJson(legacy.toString());
            assertEquals(gson.toJson(selected.getVolumes()), gson.toJson(restored.getVolumes()));

            restored.getVolumes().get(0).chain.get(0).path += ".other";
            assertNotEquals(gson.toJson(selected.getVolumes()), gson.toJson(restored.getVolumes()));
        }
    }

    @Test
    public void oldStandaloneRestoreArtifactWithZeroIsNotResent() {
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        request.artifact = plan("ablestack-netbackup").manifest.getOwnedArtifacts().get(0);
        JsonObject legacy = JsonParser.parseString(gson.toJson(request)).getAsJsonObject();
        legacy.getAsJsonObject("artifact").addProperty("retentionDays", 0);
        ThirdPartyBackupRestore.Request restored = gson.fromJson(legacy, ThirdPartyBackupRestore.Request.class);
        assertEquals(null, restored.artifact.getProviderNumber("retentionDays"));
        assertFalse(gson.toJson(restored).contains("retentionDays"));
        assertTrue(ThirdPartyBackupRestore.matchesRequestJson(request, legacy.toString()));
        legacy.addProperty("sequence", request.sequence + 1);
        assertFalse(ThirdPartyBackupRestore.matchesRequestJson(request, legacy.toString()));
        legacy.addProperty("sequence", request.sequence);
        legacy.addProperty("unexpected", true);
        assertFalse(ThirdPartyBackupRestore.matchesRequestJson(request, legacy.toString()));
        assertFalse(ThirdPartyBackupRestore.matchesRequestJson(request, "not JSON"));
    }
}
