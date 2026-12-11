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

package com.cloud.upgrade.dao;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class EuropaThirdPartyRetentionCompatibilityUpgradeTest {
    @Test
    public void removesOnlyArtifactRetentionFromNonVeeamDetails() {
        String manifest = "{\"provider\":\"ablestack-netbackup\"}";
        String detail = "{\"plan\":{\"manifest\":{\"metadata\":{\"backupUuid\":\"backup-1\",\"path\":\"metadata\",\"retentionDays\":0},"
                + "\"volumes\":[{\"chain\":[{\"backupUuid\":\"backup-1\",\"path\":\"root\",\"retentionDays\":0}]}]}},"
                + "\"policy\":{\"retentionDays\":14}}";
        String normalized = EuropaThirdPartyRetentionCompatibilityUpgrade.sanitizeDetail(manifest, detail);
        JsonObject result = JsonParser.parseString(normalized).getAsJsonObject();
        JsonObject nested = result.getAsJsonObject("plan").getAsJsonObject("manifest");
        assertFalse(nested.getAsJsonObject("metadata").has("retentionDays"));
        assertFalse(nested.getAsJsonArray("volumes").get(0).getAsJsonObject()
                .getAsJsonArray("chain").get(0).getAsJsonObject().has("retentionDays"));
        assertEquals(14, result.getAsJsonObject("policy").get("retentionDays").getAsInt());
        assertEquals(normalized, EuropaThirdPartyRetentionCompatibilityUpgrade.sanitizeDetail(manifest, normalized));
    }

    @Test
    public void leavesVeeamRetentionUntouched() {
        String detail = "{\"metadata\":{\"backupUuid\":\"backup-1\",\"path\":\"metadata\",\"retentionDays\":7}}";
        assertEquals(detail, EuropaThirdPartyRetentionCompatibilityUpgrade.sanitizeDetail(
                "{\"provider\":\"ablestack-veeam\"}", detail));
        assertTrue(EuropaThirdPartyRetentionCompatibilityUpgrade.sanitizeDetail(
                "{\"provider\":\"ablestack-commvault\"}", detail).contains("\"path\":\"metadata\""));
    }
}
