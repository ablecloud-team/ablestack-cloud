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
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.codec.digest.DigestUtils;
import org.junit.Test;

import com.cloud.exception.InvalidParameterValueException;
import com.google.gson.JsonObject;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class KubernetesAirGapPreflightTest {
    private static final String API = "http://192.168.1.110:8080/client/api";

    @Test
    public void selectsPodNetworkOutsideGuestAndManagementNetworks() {
        assertEquals("172.28.0.0/16", KubernetesPodNetwork.select(null, "10.244.1.0/24",
                API, List.of("192.168.1.0/24")));
    }

    @Test
    public void rejectsExplicitPodNetworkOverlappingApiOrServiceNetwork() {
        for (String cidr : List.of("192.168.0.0/16", "10.96.1.0/24")) {
            assertThrows(InvalidParameterValueException.class, () -> KubernetesPodNetwork.select(cidr,
                    "10.219.1.0/24", API, List.of()));
        }
    }

    @Test
    public void verifiesCsiMetadataAndRejectsMissingImagesOrWrongVersion() throws IOException {
        JsonObject profile = new JsonObject();
        profile.addProperty("schemaVersion", 1);
        profile.addProperty("apiSignature", "HmacSHA256");
        com.google.gson.JsonArray versions = new com.google.gson.JsonArray();
        versions.add("1.37");
        profile.add("kubernetesMinors", versions);
        byte[] deployment = new byte[] {1};
        byte[] snapshots = new byte[] {2};
        JsonObject hashes = new JsonObject();
        hashes.addProperty("manifest.yaml", DigestUtils.sha256Hex(deployment));
        hashes.addProperty("snapshot-crds.yaml", DigestUtils.sha256Hex(snapshots));
        profile.add("files", hashes);
        JsonObject images = new JsonObject();
        Set<String> files = new HashSet<>();
        StringBuilder list = new StringBuilder();
        String driverArchive = "";
        for (int i = 0; i < 8; i++) {
            String repository = i == 0 ? "ghcr.io/test/ablestack-kubernetes-csi" : "registry.k8s.io/sidecar-" + i;
            String digest = String.format("%064x", i);
            String archive = digest + ".tar";
            String reference = repository + "@sha256:" + digest;
            if (i == 0) {
                profile.addProperty("driverImage", reference);
                driverArchive = archive;
            }
            images.addProperty(repository, reference);
            files.add("/docker/" + archive);
            list.append(archive).append(' ').append(repository).append('\n');
        }
        profile.add("images", images);
        byte[] manifest = "{\"profile\":\"mold-cks-csi\",\"kubernetes_version\":\"1.37.1\",\"architecture\":\"amd64\"}\n"
                .getBytes(StandardCharsets.UTF_8);
        byte[] profileBytes = profile.toString().getBytes(StandardCharsets.UTF_8);
        KubernetesCsiIso.verifyMetadata(manifest, profileBytes, deployment, snapshots, list.toString(), files, "1.37.1");
        assertThrows(IOException.class, () -> KubernetesCsiIso.verifyMetadata(manifest, profileBytes,
                deployment, snapshots, list.toString(), files, "1.37.2"));
        files.remove("/docker/" + driverArchive);
        assertThrows(IOException.class, () -> KubernetesCsiIso.verifyMetadata(manifest, profileBytes,
                deployment, snapshots, list.toString(), files, "1.37.1"));
    }
}
