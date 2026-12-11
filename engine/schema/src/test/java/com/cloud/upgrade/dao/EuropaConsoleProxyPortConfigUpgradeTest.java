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
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

public class EuropaConsoleProxyPortConfigUpgradeTest {

    private Connection mockConnectionWithRows(boolean hasMsHost, boolean hasDataCenter, boolean hasConsoleProxy,
            Map<String, String> insertedValues) throws SQLException {
        Connection conn = Mockito.mock(Connection.class);

        mockExistenceQuery(conn, "SELECT 1 FROM cloud.mshost LIMIT 1", hasMsHost);
        mockExistenceQuery(conn, "SELECT 1 FROM cloud.data_center LIMIT 1", hasDataCenter);
        mockExistenceQuery(conn, "SELECT 1 FROM cloud.console_proxy LIMIT 1", hasConsoleProxy);

        PreparedStatement insertStmt = Mockito.mock(PreparedStatement.class);
        String[] currentName = new String[1];
        Mockito.doAnswer(invocation -> {
            int idx = invocation.getArgument(0);
            String val = invocation.getArgument(1);
            if (idx == 1) {
                currentName[0] = val;
            } else if (idx == 2 && currentName[0] != null) {
                insertedValues.put(currentName[0], val);
            }
            return null;
        }).when(insertStmt).setString(Mockito.anyInt(), Mockito.anyString());

        Mockito.when(conn.prepareStatement(Mockito.startsWith("INSERT INTO cloud.configuration")))
                .thenReturn(insertStmt);
        return conn;
    }

    private void mockExistenceQuery(Connection conn, String sql, boolean hasRow) throws SQLException {
        PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
        ResultSet rs = Mockito.mock(ResultSet.class);
        Mockito.when(rs.next()).thenReturn(hasRow);
        Mockito.when(stmt.executeQuery()).thenReturn(rs);
        Mockito.when(conn.prepareStatement(sql)).thenReturn(stmt);
    }

    @Test
    public void freshDatabaseSkipsLegacyPortInsertion() throws SQLException {
        Map<String, String> inserted = new LinkedHashMap<>();
        Connection conn = mockConnectionWithRows(false, false, false, inserted);

        EuropaConsoleProxyPortConfigUpgrade.migrate(conn);

        Assert.assertTrue("Fresh DB should not insert legacy port overrides", inserted.isEmpty());
        Mockito.verify(conn, Mockito.never()).prepareStatement(Mockito.startsWith("INSERT INTO cloud.configuration"));
    }

    @Test
    public void existingMsHostPreservesLegacyPorts() throws SQLException {
        assertLegacyPortsInserted(true, false, false);
    }

    @Test
    public void existingDataCenterPreservesLegacyPorts() throws SQLException {
        assertLegacyPortsInserted(false, true, false);
    }

    @Test
    public void existingConsoleProxyPreservesLegacyPorts() throws SQLException {
        assertLegacyPortsInserted(false, false, true);
    }

    private void assertLegacyPortsInserted(boolean hasMsHost, boolean hasDataCenter, boolean hasConsoleProxy)
            throws SQLException {
        Map<String, String> inserted = new LinkedHashMap<>();
        Connection conn = mockConnectionWithRows(hasMsHost, hasDataCenter, hasConsoleProxy, inserted);

        EuropaConsoleProxyPortConfigUpgrade.migrate(conn);

        Assert.assertEquals(4, inserted.size());
        Assert.assertEquals("80", inserted.get("consoleproxy.http.port"));
        Assert.assertEquals("443", inserted.get("consoleproxy.https.port"));
        Assert.assertEquals("8080", inserted.get("consoleproxy.ws.port"));
        Assert.assertEquals("8443", inserted.get("consoleproxy.wss.port"));
    }
}
