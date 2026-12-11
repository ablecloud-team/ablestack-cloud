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

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class EuropaVeeamScheduleRetentionUpgradeTest {
    @Test
    public void migrationSqlIsPackagedWithBothScheduleColumns() throws Exception {
        try (InputStream input = EuropaVeeamScheduleRetentionUpgrade.class.getClassLoader().getResourceAsStream(
                "META-INF/db/schema-europa-4.23-veeam-schedule-retention.sql")) {
            assertNotNull(input);
            String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains("ADD COLUMN veeam_full_retention_days INT DEFAULT NULL"));
            assertTrue(sql.contains("ADD COLUMN veeam_incremental_retention_days INT DEFAULT NULL"));
        }
    }
}
