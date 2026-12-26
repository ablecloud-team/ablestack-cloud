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
package com.cloud.upgrade.dao;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.apache.commons.codec.digest.DigestUtils;

import com.cloud.utils.db.ScriptRunner;
import com.cloud.utils.exception.CloudRuntimeException;

/** Explicit migrations for Europa installations already reporting the upstream version. */
public final class EuropaSchemaUpgrade {
    public static final String LEGACY_HOOKS = "europa-4.23-legacy-hooks";
    private static final String DIPLO_SCHEMA_REPLAY = "diplo-42100";
    private static final String LEGACY_DIPLO_SCHEMA_REPLAY = "europa-4.23-diplo-schema-replay-v1";
    public static final String S4 = "europa-4.23-s4-v1";
    public static final String UBUNTU_2604_GUEST_OS = "europa-4.23-ubuntu-26.04-guest-os-v1";
    public static final String ALMALINUX_GUEST_OS = "europa-4.23-almalinux-guest-os-v1";
    public static final String ORACLELINUX_GUEST_OS = "europa-4.23-oraclelinux-guest-os-v1";
    public static final String CENTOS_STREAM_GUEST_OS = "europa-4.23-centosstream-guest-os-v1";
    public static final String FEDORA_GUEST_OS = "europa-4.23-fedora-guest-os-v1";
    public static final String FREEBSD_GUEST_OS = "europa-4.23-freebsd-guest-os-v1";
    public static final String S5A = "europa-4.23-s5a-v1";
    public static final String S5B = "europa-4.23-s5b-v1";
    public static final String S5C = "europa-4.23-s5c-v1";
    public static final String S6 = "europa-4.23-s6-v1";
    public static final String S7 = "europa-4.23-s7-v1";
    public static final String S8 = "europa-4.23-s8-v1";
    public static final String S9 = "europa-4.23-s9-v3";
    public static final String S11 = "europa-4.23-s11-vm-process-config-v1";

    public static final String ASYNC_JOB_RESULT = "europa-4.23-async-job-result-v1";

    private EuropaSchemaUpgrade() {
    }

    public static void initialize(Connection conn) throws SQLException {
        try (Statement statement = conn.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS cloud.ablestack_schema_migration (" +
                    "name VARCHAR(191) NOT NULL PRIMARY KEY, state VARCHAR(16) NOT NULL, " +
                    "updated DATETIME NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        }
    }

    public static boolean hasState(Connection conn, String name, String state) throws SQLException {
        return state.equals(getState(conn, name));
    }

    private static String getState(Connection conn, String name) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(
                "SELECT state FROM cloud.ablestack_schema_migration WHERE name = ?")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    public static void begin(Connection conn, String name) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(
                "INSERT INTO cloud.ablestack_schema_migration (name, state, updated) VALUES (?, 'Pending', NOW()) " +
                        "ON DUPLICATE KEY UPDATE name = VALUES(name)")) {
            statement.setString(1, name);
            statement.executeUpdate();
        }
        if (!conn.getAutoCommit()) {
            conn.commit();
        }
    }

    public static void complete(Connection conn, String name) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(
                "UPDATE cloud.ablestack_schema_migration SET state = 'Complete', updated = NOW() WHERE name = ?")) {
            statement.setString(1, name);
            statement.executeUpdate();
        }
        if (!conn.getAutoCommit()) {
            conn.commit();
        }
    }

    public static void migrate(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-s4.sql");
            EuropaSecuritySchemaUpgrade.migrate(conn);
            new Upgrade42030to42040().performDataMigration(conn);
            ensureVolumeUsageIndex(conn);
        } catch (Exception e) {
            throw new CloudRuntimeException("Unable to apply Europa S4 schema migration", e);
        }
    }

    public static void migrateUbuntu2604GuestOs(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-ubuntu-26.04-guest-os.sql");
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply the Ubuntu 26.04 LTS guest OS migration", e);
        }
    }

    public static void migrateAlmaLinuxGuestOs(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-almalinux-guest-os.sql");
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply the AlmaLinux guest OS migration", e);
        }
    }
    public static void migrateOracleLinuxGuestOs(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-oraclelinux-guest-os.sql");
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply the Oracle Linux guest OS migration", e);
        }
    }

    public static void migrateCentosStreamGuestOs(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-centosstream-guest-os.sql");
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply the CentOS Stream guest OS migration", e);
        }
    }

    public static void migrateFedoraGuestOs(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-fedora-guest-os.sql");
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply the Fedora Linux guest OS migration", e);
        }
    }

    public static void migrateFreeBsdGuestOs(Connection conn) {
        try {
            runMigrationScript(conn, "schema-europa-4.23-freebsd-guest-os.sql");
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply the FreeBSD guest OS migration", e);
        }
    }

    public static String loadDiploSchemaScript() {
        try (InputStream script = openMigration(Upgrade42040to42100.SCHEMA_FILE)) {
            return new String(script.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new CloudRuntimeException("Unable to read Diplo schema migration", e);
        }
    }

    public static String diploSchemaPhase(Connection conn, String script) throws SQLException {
        String digest = DigestUtils.sha256Hex(script);
        String legacyName = LEGACY_DIPLO_SCHEMA_REPLAY + "-" + digest;
        String legacyState = getState(conn, legacyName);
        if ("Complete".equals(legacyState) || "Pending".equals(legacyState)) {
            return legacyName;
        }
        return DIPLO_SCHEMA_REPLAY + "-" + digest.substring(0, 16);
    }

    public static void migrateDiploSchema(Connection conn, String script) {
        try {
            new ScriptRunner(conn, false, true).runScript(new StringReader(script));
        } catch (IOException | SQLException e) {
            throw new CloudRuntimeException("Unable to apply Diplo schema migration: " + e.getMessage(), e);
        }
    }

    private static void runMigrationScript(Connection conn, String fileName) throws IOException, SQLException {
        try (InputStream input = openMigration(fileName)) {
            new ScriptRunner(conn, false, true).runScript(new InputStreamReader(input, StandardCharsets.UTF_8));
        }
    }

    private static InputStream openMigration(String fileName) throws IOException {
        String path = "META-INF/db/" + fileName;
        InputStream input = EuropaSchemaUpgrade.class.getClassLoader().getResourceAsStream(path);
        if (input == null) {
            throw new IOException("Missing Europa migration: " + path);
        }
        return input;
    }

    public static void migrateAsyncJobResult(Connection conn) {
        try {
            final String collation;
            try (Statement statement = conn.createStatement();
                    ResultSet column = statement.executeQuery("SELECT DATA_TYPE, COLLATION_NAME FROM information_schema.COLUMNS "
                            + "WHERE TABLE_SCHEMA = 'cloud' AND TABLE_NAME = 'async_job' AND COLUMN_NAME = 'job_result'")) {
                if (!column.next()) {
                    throw new CloudRuntimeException("Missing cloud.async_job.job_result column");
                }
                String type = column.getString(1);
                if ("mediumtext".equalsIgnoreCase(type) || "longtext".equalsIgnoreCase(type)) {
                    return;
                }
                collation = column.getString(2);
            }
            try (Statement statement = conn.createStatement()) {
                statement.execute("ALTER TABLE cloud.async_job MODIFY COLUMN job_result MEDIUMTEXT COLLATE "
                        + collation + " NULL COMMENT 'job result info'");
            }
        } catch (SQLException e) {
            throw new CloudRuntimeException("Unable to enlarge Europa async job result storage", e);
        }
    }

    static void ensureVolumeUsageIndex(Connection conn) throws SQLException {
        List<String> columns = new ArrayList<>();
        boolean unique = true;
        try (PreparedStatement statement = conn.prepareStatement("SELECT COLUMN_NAME, NON_UNIQUE FROM information_schema.statistics " +
                "WHERE TABLE_SCHEMA = 'cloud_usage' AND TABLE_NAME = 'usage_volume' AND INDEX_NAME = 'id' ORDER BY SEQ_IN_INDEX");
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                columns.add(result.getString(1));
                unique &= result.getInt(2) == 0;
            }
        }
        if (unique && columns.equals(List.of("volume_id", "created", "vm_id"))) {
            return;
        }
        try (Statement statement = conn.createStatement()) {
            // One ALTER keeps the old key when a conflicting row makes the new key invalid.
            statement.execute("ALTER TABLE cloud_usage.usage_volume " + (columns.isEmpty() ? "" : "DROP INDEX id, ") +
                    "ADD UNIQUE INDEX id (volume_id, created, vm_id)");
        }
    }
}
