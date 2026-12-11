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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;

import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupRestore;
import org.apache.cloudstack.backup.ThirdPartyBackupStart;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Removes a Veeam-only artifact field written to earlier non-Veeam database details. */
public final class EuropaThirdPartyRetentionCompatibilityUpgrade {
    public static final String PHASE = "europa-4.23-thirdparty-retention-compat-v1";
    private static final Logger LOGGER = LogManager.getLogger(EuropaThirdPartyRetentionCompatibilityUpgrade.class);

    private EuropaThirdPartyRetentionCompatibilityUpgrade() {
    }

    public static void migrate(Connection connection) {
        String select = "SELECT d.id, d.value, m.value FROM backup_details d "
                + "JOIN backup_details m ON m.backup_id = d.backup_id AND m.name = ? "
                + "WHERE (d.name = ? OR d.name = ? OR d.name = ? OR d.name LIKE ?) AND d.value LIKE ?";
        String update = "UPDATE backup_details SET value = ? WHERE id = ? AND value = ?";
        int changed = 0;
        int skipped = 0;
        try (PreparedStatement read = connection.prepareStatement(select);
                PreparedStatement write = connection.prepareStatement(update)) {
            read.setString(1, ThirdPartyBackupManifest.DETAIL_KEY);
            read.setString(2, ThirdPartyBackupManifest.DETAIL_KEY);
            read.setString(3, ThirdPartyBackupStart.DETAIL_KEY);
            read.setString(4, ThirdPartyBackupRestore.PLAN_KEY);
            read.setString(5, ThirdPartyBackupRestore.HISTORY_PREFIX + "%");
            read.setString(6, "%retentionDays%");
            try (ResultSet rows = read.executeQuery()) {
                while (rows.next()) {
                    long id = rows.getLong(1);
                    String original = rows.getString(2);
                    String manifestJson = rows.getString(3);
                    String sanitized;
                    try {
                        sanitized = sanitizeDetail(manifestJson, original);
                    } catch (RuntimeException e) {
                        LOGGER.warn("Skipping malformed third-party backup detail [{}] during retention compatibility upgrade", id, e);
                        skipped++;
                        continue;
                    }
                    if (!original.equals(sanitized)) {
                        write.setString(1, sanitized);
                        write.setLong(2, id);
                        write.setString(3, original);
                        changed += write.executeUpdate();
                    }
                }
            }
        } catch (SQLException | IllegalStateException e) {
            throw new CloudRuntimeException("Unable to normalize non-Veeam backup details", e);
        }
        LOGGER.info("Normalized [{}] non-Veeam backup detail JSON rows; skipped [{}] malformed rows", changed, skipped);
    }

    static String sanitizeDetail(String manifestJson, String json) {
        JsonObject manifest = JsonParser.parseString(manifestJson).getAsJsonObject();
        JsonElement provider = manifest.get("provider");
        if (provider == null || !provider.isJsonPrimitive() || "ablestack-veeam".equals(provider.getAsString())) {
            return json;
        }
        JsonElement root = JsonParser.parseString(json);
        return removeArtifactRetention(root) ? root.toString() : json;
    }

    private static boolean removeArtifactRetention(JsonElement element) {
        if (element == null || element.isJsonNull() || element.isJsonPrimitive()) {
            return false;
        }
        boolean changed = false;
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) {
                changed |= removeArtifactRetention(child);
            }
        } else {
            JsonObject object = element.getAsJsonObject();
            if (object.has("backupUuid") && object.has("path")) {
                changed = object.remove("retentionDays") != null;
            }
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                changed |= removeArtifactRetention(entry.getValue());
            }
        }
        return changed;
    }
}
