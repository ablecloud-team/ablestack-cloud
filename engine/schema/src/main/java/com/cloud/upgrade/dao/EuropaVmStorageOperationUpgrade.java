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

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;

import com.cloud.utils.db.ScriptRunner;
import com.cloud.utils.exception.CloudRuntimeException;

public final class EuropaVmStorageOperationUpgrade {
    private EuropaVmStorageOperationUpgrade() {
    }

    public static void addVolumeOperations(Connection connection) {
        String lookup = "SELECT 1 FROM information_schema.columns WHERE table_schema='cloud'"
                + " AND table_name='vm_storage_operation' AND column_name='volume_uuid'";
        try (Statement statement = connection.createStatement()) {
            boolean exists;
            try (var columns = statement.executeQuery(lookup)) {
                exists = columns.next();
            }
            if (!exists) {
                statement.executeUpdate("ALTER TABLE cloud.vm_storage_operation MODIFY vm_id BIGINT UNSIGNED NULL,"
                        + " ADD COLUMN volume_uuid VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL");
            }
        } catch (Exception e) {
            throw new CloudRuntimeException("Unable to add volume storage operation tracking", e);
        }
    }

    public static void migrate(Connection connection) {
        apply(connection, "META-INF/db/schema-europa-4.23-vm-storage-operation.sql");
    }

    public static void addVolumeResizeOperations(Connection connection) {
        apply(connection, "META-INF/db/schema-europa-4.23-volume-resize.sql");
    }

    private static void apply(Connection connection, String script) {
        try (InputStream input = EuropaVmStorageOperationUpgrade.class.getClassLoader().getResourceAsStream(script)) {
            if (input == null) {
                throw new CloudRuntimeException("Missing Europa VM storage operation migration");
            }
            new ScriptRunner(connection, false, true).runScript(new InputStreamReader(input, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new CloudRuntimeException("Unable to apply Europa VM storage operation migration " + script, e);
        }
    }
}
