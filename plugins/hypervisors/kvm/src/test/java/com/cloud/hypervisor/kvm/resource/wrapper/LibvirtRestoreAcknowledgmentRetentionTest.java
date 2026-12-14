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
package com.cloud.hypervisor.kvm.resource.wrapper;

import java.nio.file.Files;
import java.nio.file.Path;
import com.cloud.agent.api.Answer;
import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.cloudstack.backup.AblestackVolumeStagingCommand;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupRestore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LibvirtRestoreAcknowledgmentRetentionTest {
    @Rule public TemporaryFolder directory=new TemporaryFolder();

    private JsonObject request(int days) {
        ThirdPartyBackupRestore.Request request=new ThirdPartyBackupRestore.Request();
        request.jobId="restore-veeam-test";request.sequence=0;request.metadata=true;
        request.volumeIndex=-1;request.chainIndex=-1;request.destination="/stage/metadata/point";
        request.artifact=new ThirdPartyBackupManifest.Artifact();
        request.artifact.path="/stage/point";request.artifact.backupUuid="backup";
        request.artifact.setProviderNumber("retentionDays",days);
        JsonObject payload=new Gson().toJsonTree(request).getAsJsonObject();
        payload.getAsJsonObject("artifact").addProperty("retentionDays",days);
        return payload;
    }

    @Test public void veeamRetentionDaysSurviveParsingAndExactAcknowledgment() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject payload=request(1);
        Files.writeString(root.resolve("volume-restore-request.json"),payload.toString());
        Answer answer=LibvirtAblestackVolumeStagingCommandWrapper.restoreAcknowledgment(
                new AblestackVolumeStagingCommand("restore-veeam-test","RESTORE_ACK",0,payload.toString()),root);
        assertTrue(answer.getDetails(),answer.getResult());
        JsonObject saved=JsonParser.parseString(Files.readString(root.resolve("volume-restore-ack-0.json"))).getAsJsonObject();
        assertEquals(payload,saved);assertEquals(1,saved.getAsJsonObject("artifact").get("retentionDays").getAsInt());
    }

    @Test public void aChangedPositiveRetentionValueStillRejectsAcknowledgment() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject payload=request(1);
        Files.writeString(root.resolve("volume-restore-request.json"),payload.toString());
        payload.getAsJsonObject("artifact").addProperty("retentionDays",2);
        Answer answer=LibvirtAblestackVolumeStagingCommandWrapper.restoreAcknowledgment(
                new AblestackVolumeStagingCommand("restore-veeam-test","RESTORE_ACK",0,payload.toString()),root);
        assertFalse(answer.getResult());assertFalse(Files.exists(root.resolve("volume-restore-ack-0.json")));
    }

    @Test public void legacyZeroRetentionIsAcknowledgedWithoutChangingItsOriginalJson() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject payload=request(0);
        Files.writeString(root.resolve("volume-restore-request.json"),payload.toString());
        Answer answer=LibvirtAblestackVolumeStagingCommandWrapper.restoreAcknowledgment(
                new AblestackVolumeStagingCommand("restore-veeam-test","RESTORE_ACK",0,payload.toString()),root);
        assertTrue(answer.getDetails(),answer.getResult());
        assertEquals(payload,JsonParser.parseString(Files.readString(root.resolve("volume-restore-ack-0.json"))));
    }

    @Test public void originalRequestWithoutRetentionRemainsCompatible() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject payload=request(0);
        payload.getAsJsonObject("artifact").remove("retentionDays");
        assertAcknowledged(root,payload);
    }

    @Test public void legacyExplicitNullIsPreservedInExactAcknowledgment() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject payload=request(0);
        payload.getAsJsonObject("artifact").add("retentionDays",JsonNull.INSTANCE);
        assertAcknowledged(root,payload);
    }

    @Test public void changedArtifactIdentityStillRejectsAcknowledgment() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject original=request(1);
        Files.writeString(root.resolve("volume-restore-request.json"),original.toString());
        for (String field:new String[]{"path","backupUuid","sha256"}) {
            JsonObject changed=original.deepCopy();
            changed.getAsJsonObject("artifact").addProperty(field,"different");
            Answer answer=LibvirtAblestackVolumeStagingCommandWrapper.restoreAcknowledgment(
                    new AblestackVolumeStagingCommand("restore-veeam-test","RESTORE_ACK",0,changed.toString()),root);
            assertFalse(field,answer.getResult());
            assertFalse(Files.exists(root.resolve("volume-restore-ack-0.json")));
        }
    }

    @Test public void acknowledgedPositiveRetentionRequestCanBeRepeated() throws Exception {
        Path root=directory.getRoot().toPath();JsonObject payload=request(1);
        assertAcknowledged(root,payload);
        Answer repeated=LibvirtAblestackVolumeStagingCommandWrapper.restoreAcknowledgment(
                new AblestackVolumeStagingCommand("restore-veeam-test","RESTORE_ACK",0,payload.toString()),root);
        assertTrue(repeated.getDetails(),repeated.getResult());
    }

    private void assertAcknowledged(Path root,JsonObject payload) throws Exception {
        Files.writeString(root.resolve("volume-restore-request.json"),payload.toString());
        Answer answer=LibvirtAblestackVolumeStagingCommandWrapper.restoreAcknowledgment(
                new AblestackVolumeStagingCommand("restore-veeam-test","RESTORE_ACK",0,payload.toString()),root);
        assertTrue(answer.getDetails(),answer.getResult());
        assertEquals(payload,JsonParser.parseString(Files.readString(root.resolve("volume-restore-ack-0.json"))));
    }
}
