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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.utils.exception.CloudRuntimeException;

/** Preserves legacy console proxy ports (80/443/8080/8443) for existing installations on upgrade. */
public final class EuropaConsoleProxyPortConfigUpgrade {
    private static final Logger LOGGER = LogManager.getLogger(EuropaConsoleProxyPortConfigUpgrade.class);
    public static final String PHASE = "europa-4.23-console-proxy-ports-v1";

    private static final String[] EXISTENCE_CHECKS = {
        "SELECT 1 FROM cloud.mshost LIMIT 1",
        "SELECT 1 FROM cloud.data_center LIMIT 1",
        "SELECT 1 FROM cloud.console_proxy LIMIT 1"
    };

    private static final String INSERT_SQL =
            "INSERT INTO cloud.configuration (category, instance, component, name, value, description, default_value, is_dynamic, scope) "
                    + "VALUES ('Console Proxy', 'DEFAULT', 'ConsoleProxyManager', ?, ?, ?, ?, 1, 2) "
                    + "ON DUPLICATE KEY UPDATE name = VALUES(name)";

    private static final List<PortConfig> LEGACY_PORT_CONFIGS = List.of(
            new PortConfig("consoleproxy.http.port", "80", "10088", "HTTP port used by console proxy VM viewer"),
            new PortConfig("consoleproxy.https.port", "443", "10443", "HTTPS port used by console proxy VM viewer when SSL is enabled"),
            new PortConfig("consoleproxy.ws.port", "8080", "18080", "WebSocket (WS) port used by console proxy VM noVNC server"),
            new PortConfig("consoleproxy.wss.port", "8443", "18443", "Secure WebSocket (WSS) port used by console proxy VM noVNC server when SSL is enabled")
    );

    private EuropaConsoleProxyPortConfigUpgrade() {
    }

    public static void migrate(Connection conn) {
        try {
            if (!isExistingInstallation(conn)) {
                LOGGER.info("Fresh installation detected; console proxy port defaults (10088/10443/18080/18443) will apply.");
                return;
            }
            LOGGER.info("Existing installation detected; preserving legacy console proxy ports (80/443/8080/8443).");
            try (PreparedStatement statement = conn.prepareStatement(INSERT_SQL)) {
                for (PortConfig config : LEGACY_PORT_CONFIGS) {
                    statement.setString(1, config.name);
                    statement.setString(2, config.legacyValue);
                    statement.setString(3, config.description);
                    statement.setString(4, config.defaultValue);
                    statement.executeUpdate();
                }
            }
        } catch (SQLException e) {
            throw new CloudRuntimeException("Unable to preserve legacy console proxy port settings", e);
        }
    }

    static boolean isExistingInstallation(Connection conn) throws SQLException {
        for (String sql : EXISTENCE_CHECKS) {
            if (hasAnyRow(conn, sql)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnyRow(Connection conn, String sql) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(sql);
                ResultSet rows = statement.executeQuery()) {
            return rows.next();
        }
    }

    private static final class PortConfig {
        private final String name;
        private final String legacyValue;
        private final String defaultValue;
        private final String description;

        private PortConfig(String name, String legacyValue, String defaultValue, String description) {
            this.name = name;
            this.legacyValue = legacyValue;
            this.defaultValue = defaultValue;
            this.description = description;
        }
    }
}
