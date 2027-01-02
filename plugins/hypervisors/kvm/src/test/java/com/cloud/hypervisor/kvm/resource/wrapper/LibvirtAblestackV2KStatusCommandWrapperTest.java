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
package com.cloud.hypervisor.kvm.resource.wrapper;

import com.cloud.agent.api.AblestackV2KStatusAnswer;
import com.cloud.agent.api.AblestackV2KStatusCommand;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class LibvirtAblestackV2KStatusCommandWrapperTest {
    @Rule
    public TemporaryFolder work = new TemporaryFolder();

    @Test
    public void transferBytesAreIndependentOfLogicalProgress() throws Exception {
        var result = statusWithRegistrationCheckpoint("target-vm");
        var sample = com.google.gson.JsonParser.parseString("{\"transfer\":{\"bytes\":8589934592,"
                + "\"phase\":\"final\",\"average\":2048,\"bytespersecond\":0,\"sampledms\":1798897000000},\"sync_progress\":{\"done_bytes\":123}}").getAsJsonObject();
        ReflectionTestUtils.invokeMethod(new LibvirtAblestackV2KStatusCommandWrapper(), "applyStructuredProgress", result, sample);
        Assert.assertEquals("final", result.getTransferPhase());
        Assert.assertEquals(Long.valueOf(2048), result.getTransferAverageBytesPerSecond());
        Assert.assertEquals(Long.valueOf(8589934592L), result.getTransferBytes());
        Assert.assertEquals(Long.valueOf(0), result.getTransferBytesPerSecond());
        Assert.assertEquals(Long.valueOf(123), result.getSyncDoneBytes());
    }

    @Test
    public void verifiesCloudCompletionFromTheMatchingWorkdirCheckpoint() throws Exception {
        AblestackV2KStatusAnswer result = statusWithRegistrationCheckpoint("target-vm");
        Assert.assertEquals("target-vm", result.getCloudVmId());
        Assert.assertTrue(result.isCloudCompletionVerified());
        Assert.assertTrue(result.isRegistrationOnlyComplete());
    }

    @Test
    public void doesNotVerifyCloudCompletionForAMismatchedCheckpointVm() throws Exception {
        AblestackV2KStatusAnswer result = statusWithRegistrationCheckpoint("other-target");
        Assert.assertFalse(result.isCloudCompletionVerified());
        Assert.assertFalse(result.isRegistrationOnlyComplete());
    }

    private AblestackV2KStatusAnswer statusWithRegistrationCheckpoint(String checkpointVmId) throws Exception {
        Path folder = work.newFolder().toPath();
        String manifest = "{\"target\":{\"provider\":\"ablestack-cloud\","
                + "\"guest_config_completion\":\"registration_only\",\"guest_config_policy\":\"off\"},"
                + "\"runtime\":{\"cloud\":{\"provider\":\"ablestack-cloud\",\"vm_id\":\"target-vm\","
                + "\"complete\":true,\"validated\":true,\"registration_only\":true,\"registered_vm_state\":\"Stopped\","
                + "\"guest_configuration_status\":\"SKIPPED\",\"guest_configuration_verified\":false,"
                + "\"checkpoint\":{\"complete\":true,\"started\":false,\"vm_id\":\"" + checkpointVmId + "\"}}}}";
        Files.writeString(folder.resolve("manifest.json"), manifest, StandardCharsets.UTF_8);
        AblestackV2KStatusCommand command = new AblestackV2KStatusCommand("source-vm", folder.toString());
        return ReflectionTestUtils.invokeMethod(new LibvirtAblestackV2KStatusCommandWrapper(), "buildStatusAnswer",
                command, "OK", "phase2", "done", "DONE", "100%", folder.toString());
    }
}
