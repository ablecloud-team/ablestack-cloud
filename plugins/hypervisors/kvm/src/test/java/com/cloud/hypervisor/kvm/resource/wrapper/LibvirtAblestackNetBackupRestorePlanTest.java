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

import java.util.LinkedHashMap;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupRestore;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LibvirtAblestackNetBackupRestorePlanTest {
    @Test
    public void acceptsLegacyZeroButRejectsChangedSubmissionSelection() {
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        request.jobId = "restore-1";
        request.destination = "/staging/restore-1/volume";
        request.artifact = new ThirdPartyBackupManifest.Artifact();
        request.artifact.backupUuid = "backup-1";
        request.artifact.path = "/staging/backup-1/volume";
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("request", request);
        plan.put("server", "netbackup-1");
        plan.put("destinationClient", "ablecube-1");

        JsonObject legacy = JsonParser.parseString(new Gson().toJson(plan)).getAsJsonObject();
        legacy.getAsJsonObject("request").getAsJsonObject("artifact").addProperty("retentionDays", 0);
        assertTrue(LibvirtAblestackVolumeStagingCommandWrapper.matchesNetBackupRestorePlan(legacy.toString(), plan));

        legacy.addProperty("destinationClient", "another-host");
        assertFalse(LibvirtAblestackVolumeStagingCommandWrapper.matchesNetBackupRestorePlan(legacy.toString(), plan));
        legacy.addProperty("destinationClient", "ablecube-1");
        legacy.getAsJsonObject("request").addProperty("unexpected", true);
        assertFalse(LibvirtAblestackVolumeStagingCommandWrapper.matchesNetBackupRestorePlan(legacy.toString(), plan));
    }
}
