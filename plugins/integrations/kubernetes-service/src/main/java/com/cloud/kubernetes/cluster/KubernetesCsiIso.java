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
package com.cloud.kubernetes.cluster;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.commons.codec.digest.DigestUtils;

import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Checks the CSI payload of registered media before CKS provisions nodes. */
final class KubernetesCsiIso {
    private static final int MAX_METADATA_BYTES = 1024 * 1024;

    private KubernetesCsiIso() {
    }

    static Path resolve(String storeUrl, String installPath) throws IOException, InterruptedException {
        URI store = URI.create(storeUrl);
        if (!"nfs".equalsIgnoreCase(store.getScheme()) || store.getHost() == null
                || store.getUserInfo() != null || store.getPath().isEmpty() || installPath == null) {
            throw new IOException("CSI ISO preflight requires accessible NFS secondary storage");
        }
        Path root = Path.of(store.getPath()).toRealPath();
        boolean local = false;
        for (InetAddress address : InetAddress.getAllByName(store.getHost())) {
            local |= address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address) != null;
        }
        if (!local) {
            String mountSource = new String(readCommand("findmnt", "-n", "-o", "SOURCE", "-T",
                    root.toString()), StandardCharsets.UTF_8).trim();
            if (!mountSource.equals(store.getHost() + ":" + store.getPath())) {
                throw new IOException("CSI ISO secondary storage is not mounted on the management server");
            }
        }
        Path media = root.resolve(installPath).toRealPath();
        if (!media.startsWith(root) || !Files.isRegularFile(media)) {
            throw new IOException("Registered CSI ISO path is invalid or unavailable");
        }
        return media;
    }

    static void verify(Path media, String registeredChecksum, String kubernetesVersion) {
        try {
            byte[] manifest = extract(media, "/manifest.json");
            byte[] profile = extract(media, "/csi-profile.json");
            byte[] deployment = extract(media, "/manifest.yaml");
            byte[] snapshots = extract(media, "/snapshot-crds.yaml");
            String imageList = new String(extract(media, "/docker/images.list"), StandardCharsets.UTF_8);
            Set<String> files = new HashSet<>(Arrays.asList(new String(readCommand("isoinfo", "-R",
                    "-i", media.toString(), "-f"), StandardCharsets.UTF_8).split("\\R")));
            verifyMetadata(manifest, profile, deployment, snapshots, imageList, files, kubernetesVersion);
            if (registeredChecksum == null) {
                throw new IOException("Register the CSI ISO with its SHA-256 checksum");
            }
            String expected = registeredChecksum.replaceFirst("(?i)^\\{SHA-256}", "").toLowerCase(Locale.ROOT);
            try (InputStream data = Files.newInputStream(media)) {
                if (!expected.matches("[a-f0-9]{64}") || !expected.equals(DigestUtils.sha256Hex(data))) {
                    throw new IOException("Registered CSI ISO checksum does not match the stored file");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloudRuntimeException("CSI ISO preflight was interrupted", e);
        } catch (IOException | IllegalArgumentException | IllegalStateException | NullPointerException e) {
            throw new CloudRuntimeException("CSI ISO preflight failed: " + e.getMessage(), e);
        }
    }

    static void verifyMetadata(byte[] manifest, byte[] profile, byte[] deployment, byte[] snapshots,
                               String imageList, Set<String> mediaFiles, String version) throws IOException {
        JsonObject iso = json(manifest);
        if (!"mold-cks-csi".equals(field(iso, "profile")) || !version.equals(field(iso, "kubernetes_version"))
                || !"amd64".equals(field(iso, "architecture"))) {
            throw new IOException("Select a mold-cks-csi ISO matching the Kubernetes version and architecture");
        }
        JsonObject csi = json(profile);
        if (csi.get("schemaVersion").getAsInt() != 1 || !"HmacSHA256".equals(field(csi, "apiSignature"))) {
            throw new IOException("CSI profile requires schema 1 and Mold HMAC-SHA256");
        }
        String minor = version.split("\\.", 3)[0] + "." + version.split("\\.", 3)[1];
        boolean supported = false;
        for (JsonElement support : csi.getAsJsonArray("kubernetesMinors")) {
            supported |= minor.equals(support.getAsString());
        }
        JsonObject hashes = csi.getAsJsonObject("files");
        if (!supported || deployment.length == 0 || snapshots.length == 0
                || !DigestUtils.sha256Hex(deployment).equals(field(hashes, "manifest.yaml"))
                || !DigestUtils.sha256Hex(snapshots).equals(field(hashes, "snapshot-crds.yaml"))) {
            throw new IOException("CSI profile version or manifest checksums do not match the ISO");
        }
        Set<String> images = new HashSet<>();
        for (Map.Entry<String, JsonElement> image : csi.getAsJsonObject("images").entrySet()) {
            String reference = image.getValue().getAsString();
            int separator = reference.lastIndexOf("@sha256:");
            if (separator < 1 || !reference.substring(separator + 8).matches("[a-f0-9]{64}")) {
                throw new IOException("CSI profile image must be pinned to a SHA-256 digest");
            }
            String archive = reference.substring(separator + 8) + ".tar";
            String indexEntry = archive + " " + reference.substring(0, separator);
            if (!mediaFiles.contains("/docker/" + archive) || !imageList.lines().anyMatch(indexEntry::equals)) {
                throw new IOException("CSI ISO is missing an image archive matching the profile digest");
            }
            images.add(reference);
        }
        String driver = field(csi, "driverImage");
        if (images.size() != 8 || !images.contains(driver)
                || !driver.matches("ghcr\\.io/[a-z0-9.-]+/ablestack-kubernetes-csi@sha256:[a-f0-9]{64}")) {
            throw new IOException("CSI ISO must contain the Mold driver and seven pinned sidecar images");
        }
    }

    private static JsonObject json(byte[] data) {
        return JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String field(JsonObject object, String name) {
        return object.has(name) && object.get(name).isJsonPrimitive() ? object.get(name).getAsString() : "";
    }

    private static byte[] extract(Path media, String file) throws IOException, InterruptedException {
        return readCommand("isoinfo", "-R", "-i", media.toString(), "-x", file);
    }

    private static byte[] readCommand(String... args) throws IOException, InterruptedException {
        String[] command = new String[args.length + 2];
        command[0] = "timeout";
        command[1] = "20s";
        System.arraycopy(args, 0, command, 2, args.length);
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (InputStream output = process.getInputStream()) {
            byte[] data = output.readNBytes(MAX_METADATA_BYTES + 1);
            if (data.length > MAX_METADATA_BYTES || process.waitFor() != 0) {
                throw new IOException("Could not read bounded ISO metadata");
            }
            return data;
        } finally {
            process.destroyForcibly();
        }
    }
}
