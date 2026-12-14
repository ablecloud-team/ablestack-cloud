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
package org.apache.cloudstack.utils.security;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.utils.PropertiesUtil;
import com.cloud.utils.server.ServerProperties;

/**
 * Issues TLS server certificates and JKS keystores for system VMs (SSVM/CPVM)
 * signed by the local Mold Root CA.
 */
public final class MoldRootCaCertIssuer {
    private static final Logger LOGGER = LogManager.getLogger(MoldRootCaCertIssuer.class);

    static final String DEFAULT_MANAGEMENT_CONF_DIR = "/etc/cloudstack/management";
    static final String ROOT_CA_CERT_FILENAME = "mold-root-ca.crt";
    static final String ROOT_CA_KEY_FILENAME = "mold-root-ca.key";
    static final String ROOT_CA_ALIAS = "mold-root-ca";
    static final int SERVER_CERT_VALIDITY_DAYS = 3650;
    static final int SERVER_KEY_SIZE = 2048;
    static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
    private static final Pattern SAFE_DNS_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    private MoldRootCaCertIssuer() {
    }

    public static final class IssuedCertificate {
        private final String privateKeyPem;
        private final String certificatePem;
        private final String caCertificatePem;
        private final PrivateKey privateKey;
        private final X509Certificate certificate;
        private final X509Certificate caCertificate;

        private IssuedCertificate(String privateKeyPem, String certificatePem, String caCertificatePem,
                PrivateKey privateKey, X509Certificate certificate, X509Certificate caCertificate) {
            this.privateKeyPem = privateKeyPem;
            this.certificatePem = certificatePem;
            this.caCertificatePem = caCertificatePem;
            this.privateKey = privateKey;
            this.certificate = certificate;
            this.caCertificate = caCertificate;
        }

        public String getPrivateKeyPem() {
            return privateKeyPem;
        }

        public String getCertificatePem() {
            return certificatePem;
        }

        public String getCaCertificatePem() {
            return caCertificatePem;
        }

        public PrivateKey getPrivateKey() {
            return privateKey;
        }

        public X509Certificate getCertificate() {
            return certificate;
        }

        public X509Certificate getCaCertificate() {
            return caCertificate;
        }
    }

    static Path resolveRootCaDir() {
        String keystoreFile = ServerProperties.getKeystoreFile();
        if (StringUtils.isNotBlank(keystoreFile)) {
            Path parent = Paths.get(keystoreFile.trim()).getParent();
            if (parent != null) {
                return parent;
            }
        }
        File propsFile = PropertiesUtil.findConfigFile("server.properties");
        if (propsFile != null && propsFile.isFile()) {
            Properties props = new Properties();
            try (InputStream is = new FileInputStream(propsFile)) {
                props.load(is);
                String propKeystore = props.getProperty(ServerProperties.KEYSTORE_FILE);
                if (StringUtils.isNotBlank(propKeystore)) {
                    Path parent = Paths.get(propKeystore.trim()).getParent();
                    if (parent != null) {
                        return parent;
                    }
                }
            } catch (IOException e) {
                LOGGER.debug("Unable to read server.properties at [{}]: {}", propsFile.getAbsolutePath(), e.getMessage());
            }
            Path propsParent = propsFile.toPath().getParent();
            if (propsParent != null) {
                return propsParent;
            }
        }
        return Paths.get(DEFAULT_MANAGEMENT_CONF_DIR);
    }

    /**
     * Returns true when the local Mold Root CA certificate and key files are present and readable.
     */
    public static boolean isAvailable() {
        Path caDir = resolveRootCaDir();
        return Files.isReadable(caDir.resolve(ROOT_CA_CERT_FILENAME))
                && Files.isReadable(caDir.resolve(ROOT_CA_KEY_FILENAME));
    }

    public static Path getRootCaCertificatePath() {
        return resolveRootCaDir().resolve(ROOT_CA_CERT_FILENAME);
    }

    /**
     * Issues a server certificate for the given system VM using the local Mold Root CA if available.
     */
    public static IssuedCertificate issueServerCertificate(String publicIp, String publicIp6, String hostName) {
        Path caDir = resolveRootCaDir();
        return issueServerCertificate(
                publicIp,
                publicIp6,
                hostName,
                caDir.resolve(ROOT_CA_CERT_FILENAME),
                caDir.resolve(ROOT_CA_KEY_FILENAME));
    }

    static IssuedCertificate issueServerCertificate(String publicIp, String publicIp6, String hostName,
            Path caCertPath, Path caKeyPath) {
        if (StringUtils.isAllBlank(publicIp, publicIp6)) {
            return null;
        }
        if (caCertPath == null || caKeyPath == null || !Files.isReadable(caCertPath) || !Files.isReadable(caKeyPath)) {
            LOGGER.debug("Mold Root CA files not available at [{}] / [{}]; falling back to default cert.", caCertPath, caKeyPath);
            return null;
        }
        try {
            String caCertPem = Files.readString(caCertPath, StandardCharsets.UTF_8);
            String caKeyPem = Files.readString(caKeyPath, StandardCharsets.UTF_8);
            List<X509Certificate> caCerts = CertUtils.pemToX509Certificates(caCertPem);
            if (caCerts.isEmpty()) {
                LOGGER.warn("Mold Root CA certificate file [{}] contains no X.509 certificates.", caCertPath);
                return null;
            }
            X509Certificate caCert = caCerts.get(0);
            PrivateKey caPrivateKey = CertUtils.loadPrivateKeyFromPem(caKeyPem);

            List<String> ipAddresses = new ArrayList<>();
            if (StringUtils.isNotBlank(publicIp)) {
                ipAddresses.add(publicIp.trim());
            }
            if (StringUtils.isNotBlank(publicIp6)) {
                ipAddresses.add(publicIp6.trim());
            }
            List<String> dnsNames = new ArrayList<>();
            if (StringUtils.isNotBlank(hostName) && SAFE_DNS_PATTERN.matcher(hostName.trim()).matches()) {
                dnsNames.add(hostName.trim());
            }

            String cn = StringUtils.isNotBlank(publicIp) ? publicIp.trim() : publicIp6.trim();
            String subject = String.format("CN=%s, OU=ABLESTACK, O=ABLECLOUD, C=KR", cn);

            KeyPair serverKeyPair = CertUtils.generateRandomKeyPair(SERVER_KEY_SIZE);
            X509Certificate serverCert = CertUtils.generateServerCertificate(
                    caCert,
                    caPrivateKey,
                    serverKeyPair.getPublic(),
                    subject,
                    SIGNATURE_ALGORITHM,
                    SERVER_CERT_VALIDITY_DAYS,
                    dnsNames,
                    ipAddresses);

            return new IssuedCertificate(
                    CertUtils.privateKeyToPem(serverKeyPair.getPrivate()),
                    CertUtils.x509CertificateToPem(serverCert),
                    caCertPem,
                    serverKeyPair.getPrivate(),
                    serverCert,
                    caCert);
        } catch (Exception e) {
            LOGGER.warn("Failed to issue Mold Root CA certificate for [{} / {}]: {}", hostName, publicIp, e.getMessage(), e);
            return null;
        }
    }

    /**
     * Issues a JKS keystore containing a Mold Root CA-signed server certificate chain.
     */
    public static byte[] issueServerKeystoreJks(String publicIp, String publicIp6, String hostName,
            String alias, String storePassword) {
        IssuedCertificate issued = issueServerCertificate(publicIp, publicIp6, hostName);
        if (issued == null) {
            return null;
        }
        try {
            char[] password = storePassword != null ? storePassword.toCharArray() : null;
            KeyStore ks = KeyStore.getInstance("JKS");
            ks.load(null, password);
            ks.setCertificateEntry(ROOT_CA_ALIAS, issued.getCaCertificate());
            ks.setKeyEntry(alias, issued.getPrivateKey(), password,
                    new Certificate[] {issued.getCertificate(), issued.getCaCertificate()});
            try (ByteArrayOutputStream os = new ByteArrayOutputStream()) {
                ks.store(os, password);
                return os.toByteArray();
            }
        } catch (Exception e) {
            LOGGER.warn("Failed to build JKS keystore for [{} / {}]: {}", hostName, publicIp, e.getMessage(), e);
            return null;
        }
    }
}
