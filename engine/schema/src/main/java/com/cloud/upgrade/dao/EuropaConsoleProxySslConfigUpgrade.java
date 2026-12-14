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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.utils.exception.CloudRuntimeException;

/**
 * Enables console proxy SSL by default on fresh installations while preserving
 * existing installations' consoleproxy.sslEnabled setting on upgrade.
 */
public final class EuropaConsoleProxySslConfigUpgrade {
    private static final Logger LOGGER = LogManager.getLogger(EuropaConsoleProxySslConfigUpgrade.class);
    public static final String PHASE = "europa-4.23-console-proxy-ssl-v1";

    private static final String FRESH_INSTALL_SQL =
            "INSERT INTO cloud.configuration (category, instance, component, name, value, description, default_value, is_dynamic, scope) "
                    + "VALUES ('Advanced', 'DEFAULT', 'ConsoleProxyManager', 'consoleproxy.sslEnabled', 'true', 'Enable SSL for console proxy', 'true', 0, 2) "
                    + "ON DUPLICATE KEY UPDATE value = 'true', default_value = 'true'";

    private static final String EXISTING_INSTALL_SQL =
            "INSERT INTO cloud.configuration (category, instance, component, name, value, description, default_value, is_dynamic, scope) "
                    + "VALUES ('Advanced', 'DEFAULT', 'ConsoleProxyManager', 'consoleproxy.sslEnabled', 'false', 'Enable SSL for console proxy', 'true', 0, 2) "
                    + "ON DUPLICATE KEY UPDATE value = IF(value IS NULL OR value = '', 'false', value), default_value = 'true'";

    private EuropaConsoleProxySslConfigUpgrade() {
    }

    public static void migrate(Connection conn) {
        try {
            boolean existing = EuropaConsoleProxyPortConfigUpgrade.isExistingInstallation(conn);
            String sql = existing ? EXISTING_INSTALL_SQL : FRESH_INSTALL_SQL;
            if (existing) {
                LOGGER.info("Existing installation detected; preserving existing consoleproxy.sslEnabled setting.");
            } else {
                LOGGER.info("Fresh installation detected; enabling consoleproxy.sslEnabled=true by default.");
            }
            try (PreparedStatement statement = conn.prepareStatement(sql)) {
                statement.executeUpdate();
            }
        } catch (SQLException e) {
            throw new CloudRuntimeException("Unable to configure consoleproxy.sslEnabled migration", e);
        }
    }
}
