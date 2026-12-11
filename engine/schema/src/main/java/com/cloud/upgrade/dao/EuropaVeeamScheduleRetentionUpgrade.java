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

import com.cloud.utils.db.ScriptRunner;
import com.cloud.utils.exception.CloudRuntimeException;

public final class EuropaVeeamScheduleRetentionUpgrade {
    public static final String PHASE = "europa-4.23-veeam-schedule-retention-v1";

    private EuropaVeeamScheduleRetentionUpgrade() {
    }

    public static void migrate(Connection connection) {
        String path = "META-INF/db/schema-europa-4.23-veeam-schedule-retention.sql";
        try (InputStream input = EuropaVeeamScheduleRetentionUpgrade.class.getClassLoader().getResourceAsStream(path)) {
            if (input == null) {
                throw new CloudRuntimeException("Missing Veeam schedule retention migration");
            }
            new ScriptRunner(connection, false, true).runScript(new InputStreamReader(input, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new CloudRuntimeException("Unable to add Veeam schedule retention settings", e);
        }
    }
}
