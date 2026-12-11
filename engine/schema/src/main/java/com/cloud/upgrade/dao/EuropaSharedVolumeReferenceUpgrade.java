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

import com.cloud.utils.exception.CloudRuntimeException;

public final class EuropaSharedVolumeReferenceUpgrade {
    public static final String PHASE = "europa-4.23-shared-volume-reference-v1";

    private EuropaSharedVolumeReferenceUpgrade() {
    }

    public static void migrate(Connection connection) {
        String field = "shared_reference_source_id";
        try (ResultSet column = connection.getMetaData().getColumns(connection.getCatalog(), null, "volumes", field)) {
            if (column.next()) {
                return;
            }
        } catch (SQLException e) {
            throw new CloudRuntimeException("Unable to inspect the shared volume reference schema", e);
        }

        try (PreparedStatement ddl = connection.prepareStatement(
                "ALTER TABLE volumes ADD COLUMN shared_reference_source_id BIGINT UNSIGNED DEFAULT NULL,"
                + " ADD INDEX i_volumes__shared_reference (shared_reference_source_id, removed)")) {
            ddl.executeUpdate();
        } catch (SQLException e) {
            throw new CloudRuntimeException("Unable to add the shared volume reference schema", e);
        }
    }
}
