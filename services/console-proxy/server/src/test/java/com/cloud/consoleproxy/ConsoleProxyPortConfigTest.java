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
package com.cloud.consoleproxy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

public class ConsoleProxyPortConfigTest {

    @After
    public void resetStaticState() {
        ConsoleProxy.httpListenPort = 80;
        ConsoleProxy.configuredVncPort = null;
        ConsoleProxy.vncSslEnabled = null;
        ConsoleProxy.ksBits = null;
        ConsoleProxy.ksPassword = null;
    }

    @Test
    public void legacyFallbackDefaultsWorkWithoutNewProperties() {
        Properties conf = new Properties();
        conf.setProperty("consoleproxy.httpListenPort", "80");
        conf.setProperty("vncport", "8080");

        ConsoleProxy.configProxy(conf);
        Assert.assertEquals(80, ConsoleProxy.httpListenPort);

        ConsoleProxyNoVNCServer server = ConsoleProxy.getNoVNCServer();
        Assert.assertEquals(8080, server.getListenPort());
        ServerConnector connector = (ServerConnector) server.getServer().getConnectors()[0];
        Assert.assertEquals(8080, connector.getPort());
        Assert.assertNull(connector.getConnectionFactory(SslConnectionFactory.class));

        Properties sslConf = new Properties();
        sslConf.setProperty("premium", "true");
        ConsoleProxy.configProxy(sslConf);
        Assert.assertEquals(443, ConsoleProxy.httpListenPort);
    }

    @Test
    public void freshInstallConfiguredPortsAreHonored() {
        Properties conf = new Properties();
        conf.setProperty("consoleproxy.httpListenPort", "80");
        conf.setProperty("httpport", "10088");
        conf.setProperty("httpsport", "10443");
        conf.setProperty("vncport", "18080");
        conf.setProperty("vncssl", "false");

        ConsoleProxy.configProxy(conf);
        Assert.assertEquals(10088, ConsoleProxy.httpListenPort);

        ConsoleProxyNoVNCServer server = ConsoleProxy.getNoVNCServer();
        Assert.assertEquals(18080, server.getListenPort());
        ServerConnector connector = (ServerConnector) server.getServer().getConnectors()[0];
        Assert.assertEquals(18080, connector.getPort());
        Assert.assertNull(connector.getConnectionFactory(SslConnectionFactory.class));

        conf.setProperty("premium", "true");
        ConsoleProxy.configProxy(conf);
        Assert.assertEquals(10443, ConsoleProxy.httpListenPort);
    }

    @Test
    public void sslVncServerUsesConfiguredWssPorts() throws Exception {
        byte[] ksBits = generateTestJks("changeit");
        ConsoleProxy.ksBits = ksBits;
        ConsoleProxy.ksPassword = "changeit";

        assertSslConnectorPort("18443", 18443);
        assertSslConnectorPort("8443", 8443);
    }

    private void assertSslConnectorPort(String vncPort, int expectedPort) {
        Properties conf = new Properties();
        conf.setProperty("vncport", vncPort);
        conf.setProperty("vncssl", "true");
        ConsoleProxy.configProxy(conf);

        ConsoleProxyNoVNCServer server = ConsoleProxy.getNoVNCServer();
        Assert.assertEquals(expectedPort, server.getListenPort());
        Connector[] connectors = server.getServer().getConnectors();
        Assert.assertEquals(1, connectors.length);
        ServerConnector connector = (ServerConnector) connectors[0];
        Assert.assertEquals(expectedPort, connector.getPort());
        Assert.assertNotNull(connector.getConnectionFactory(SslConnectionFactory.class));
    }

    private byte[] generateTestJks(String password) throws Exception {
        Path tmpDir = Files.createTempDirectory("cpvm-jks-test");
        Path ksPath = tmpDir.resolve("test.jks");
        try {
            String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            ProcessBuilder pb = new ProcessBuilder(
                    keytool, "-genkeypair",
                    "-alias", "test",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-dname", "CN=localhost",
                    "-keystore", ksPath.toString(),
                    "-storetype", "JKS",
                    "-storepass", password,
                    "-keypass", password,
                    "-validity", "1"
            );
            Process process = pb.start();
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                throw new IllegalStateException("keytool exited with code " + exitCode);
            }
            return Files.readAllBytes(ksPath);
        } finally {
            Files.deleteIfExists(ksPath);
            Files.deleteIfExists(tmpDir);
        }
    }
}
