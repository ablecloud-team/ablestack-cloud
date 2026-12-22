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

import com.cloud.utils.Pair;
import com.google.gson.Gson;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;
import java.util.Set;
import org.apache.cloudstack.backup.AblestackVeeamTakeBackupCommand;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.apache.logging.log4j.LogManager;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class LibvirtAblestackAsyncBackupRunnerTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void statusDuringDetachedLaunchDoesNotReportAnInterruptedWorker() throws Exception {
        Path root = temporaryFolder.newFolder().toPath();
        var logger = LogManager.getLogger(getClass());
        String jobId = "restore-launch-status-race";
        String unit = "ablestack-backup-" + jobId;
        try (MockedStatic<LibvirtAblestackAsyncBackupRunner> runner =
                Mockito.mockStatic(LibvirtAblestackAsyncBackupRunner.class, Mockito.CALLS_REAL_METHODS)) {
            runner.when(LibvirtAblestackAsyncBackupRunner::getJobRoot).thenReturn(root);
            runner.when(() -> LibvirtAblestackAsyncBackupRunner.executeAndCapture(5000, "systemctl", "show",
                    "--property=ActiveState", "--value", unit)).thenReturn(new Pair<>(0, "inactive"));
            runner.when(() -> LibvirtAblestackAsyncBackupRunner.launchDetached(jobId, unit)).thenAnswer(invocation -> {
                // The status RPC arrives after RUNNING is persisted, before systemd accepts the unit.
                assertEquals("RUNNING", LibvirtAblestackAsyncBackupRunner.getJobState(jobId, logger));
                return new Pair<>(0, "");
            });
            assertTrue(LibvirtAblestackAsyncBackupRunner.startDetached(
                    new AblestackVeeamTakeBackupCommand("vm", "/staging"), logger, "test", "commvault",
                    jobId, "vm", "/staging", "RESTORE", new String[]{"/bin/true"}).getResult());
            // Launch protection ends when the launcher returns; a genuinely absent unit is still detected.
            assertEquals("INTERRUPTED", LibvirtAblestackAsyncBackupRunner.getJobState(jobId, logger));
        }
    }

    @Test
    public void failedDetachedLaunchDoesNotLeaveTheJobLocallyActive() throws Exception {
        Path root = temporaryFolder.newFolder().toPath();
        var logger = LogManager.getLogger(getClass());
        String jobId = "failed-detached-launch";
        String unit = "ablestack-backup-" + jobId;
        try (MockedStatic<LibvirtAblestackAsyncBackupRunner> runner =
                Mockito.mockStatic(LibvirtAblestackAsyncBackupRunner.class, Mockito.CALLS_REAL_METHODS)) {
            runner.when(LibvirtAblestackAsyncBackupRunner::getJobRoot).thenReturn(root);
            runner.when(() -> LibvirtAblestackAsyncBackupRunner.launchDetached(jobId, unit)).thenReturn(new Pair<>(1, "launch failed"));
            runner.when(() -> LibvirtAblestackAsyncBackupRunner.executeAndCapture(5000, "systemctl", "show",
                    "--property=ActiveState", "--value", unit)).thenReturn(new Pair<>(0, "inactive"));
            assertFalse(LibvirtAblestackAsyncBackupRunner.startDetached(
                    new AblestackVeeamTakeBackupCommand("vm", "/staging"), logger, "test", "commvault",
                    jobId, "vm", "/staging", "RESTORE", new String[]{"/bin/true"}).getResult());
            Properties properties = new Properties();
            try (InputStream input = Files.newInputStream(root.resolve(jobId + ".properties"))) {
                properties.load(input);
            }
            assertEquals("FAILED", properties.getProperty("state"));
            properties.setProperty("state", "RUNNING");
            try (OutputStream output = Files.newOutputStream(root.resolve(jobId + ".properties"))) {
                properties.store(output, "Simulate a subsequent reconciliation of the same job");
            }
            assertEquals("INTERRUPTED", LibvirtAblestackAsyncBackupRunner.getJobState(jobId, logger));
        }
    }

    @Test
    public void successfulThawCommandWithoutThawedStatusCannotReleaseFreezeReceipt() {
        int[] attempts = {0};
        assertFalse(LibvirtAblestackAsyncBackupRunner.thawGuest(action -> {
            if ("guest-fsfreeze-thaw".equals(action)) {
                attempts[0]++;
                return new Pair<>(0, "{\"return\":2}");
            }
            return new Pair<>(0, "{\"return\":\"frozen\"}");
        }, () -> false));
        assertEquals(3, attempts[0]);
    }

    @Test
    public void lostThawResponseIsRecoveredThroughStatusVerification() {
        boolean[] thawed = {false};
        int[] attempts = {0};
        assertTrue(LibvirtAblestackAsyncBackupRunner.thawGuest(action -> {
            if ("guest-fsfreeze-thaw".equals(action)) {
                attempts[0]++;
                thawed[0] = true;
                return new Pair<>(124, "response lost");
            }
            return new Pair<>(0, thawed[0] ? "{\"return\":\"thawed\"}" : "{\"return\":\"frozen\"}");
        }, () -> false));
        assertEquals(1, attempts[0]);
    }

    @Test
    public void unavailableStatusStillAttemptsOwnedThawAndRetainsUnconfirmedOwnership() {
        int[] attempts = {0};
        assertFalse(LibvirtAblestackAsyncBackupRunner.thawGuest(action -> {
            if ("guest-fsfreeze-thaw".equals(action)) { attempts[0]++; }
            return new Pair<>(124, "Guest Agent unavailable");
        }, () -> false));
        assertEquals(3, attempts[0]);
    }

    @Test
    public void confirmedShutdownAllowsClearingAnUnreachableGuestsFreezeReceipt() {
        assertTrue(LibvirtAblestackAsyncBackupRunner.thawGuest(action -> new Pair<>(124, "Guest Agent unavailable"), () -> true));
    }

    @Test
    public void restorePhasesRetainVolumeIdentityThroughCleanup() {
        Properties properties = new Properties();
        properties.setProperty("state", "RUNNING");
        assertTrue(LibvirtAblestackAsyncBackupRunner.applyRestoreStep(properties, "RESTORE_CONVERT", "DATA · -S 4k", 2, 2));
        assertTrue(LibvirtAblestackAsyncBackupRunner.applyRestoreStep(properties, "RESTORE_COMPARE", "DATA", 2, 2));
        assertEquals("RESTORE_COMPARE", properties.getProperty("step"));
        assertTrue(LibvirtAblestackAsyncBackupRunner.applyRestoreStep(properties, "CLEANUP_SOURCE", "", null, null));
        assertEquals("2", properties.getProperty("volumeIndex"));
        assertEquals("2", properties.getProperty("volumeCount"));
    }

    @Test
    public void cleanupCannotReviveAFailedOrCompletedRestore() {
        for (String state : Arrays.asList("FAILED", "COMPLETED", "CANCELED", "INTERRUPTED")) {
            Properties properties = new Properties();
            properties.setProperty("state", state);
            properties.setProperty("step", state);
            properties.setProperty("details", "original outcome");
            assertFalse(LibvirtAblestackAsyncBackupRunner.applyRestoreStep(properties, "CLEANUP_SOURCE", "cleanup", 2, 2));
            assertEquals(state, properties.getProperty("state"));
            assertEquals(state, properties.getProperty("step"));
            assertEquals("original outcome", properties.getProperty("details"));
        }
    }

    @Test
    public void offlineNasProgressReportsCopyPhaseWithoutChangingPipelineOrControls() throws Exception {
        Properties properties = new Properties();
        properties.setProperty("state", "RUNNING");
        properties.setProperty("operation", "BACKUP");
        properties.setProperty("progress", "5");
        Properties progress = new Properties();
        try (InputStream input = new java.io.ByteArrayInputStream(("step=RAW_COPY\nprogress=61\nvolumeIndex=2\n"
                + "volumeCount=2\ndetails=Copying RAW backup data\n").getBytes(StandardCharsets.US_ASCII))) {
            progress.load(input);
        }
        assertTrue(LibvirtAblestackAsyncBackupRunner.applyNasProgress(properties, progress));
        assertEquals("RAW_COPY", properties.getProperty("step"));
        assertEquals("61", properties.getProperty("progress"));
        assertEquals("2", properties.getProperty("volumeIndex"));
        assertEquals("2", properties.getProperty("volumeCount"));
        assertEquals("Copying RAW backup data", properties.getProperty("details"));
        assertFalse(Boolean.parseBoolean(properties.getProperty("volumePipeline")));
        Set<String> capabilities = Set.copyOf(Arrays.asList(properties.getProperty("capabilities").split(",")));
        assertTrue(capabilities.contains("cancel"));
        assertFalse(capabilities.contains("live-bandwidth"));

        progress.setProperty("progress", "20");
        assertTrue(LibvirtAblestackAsyncBackupRunner.applyNasProgress(properties, progress));
        assertEquals("61", properties.getProperty("progress"));
        progress.setProperty("step", "FINALIZING");
        progress.setProperty("progress", "100");
        assertTrue(LibvirtAblestackAsyncBackupRunner.applyNasProgress(properties, progress));
        assertEquals("FINALIZING", properties.getProperty("step"));
        assertEquals("99", properties.getProperty("progress"));
        assertFalse(Arrays.asList(properties.getProperty("capabilities").split(",")).contains("cancel"));
    }

    @Test
    public void staleNasProgressCannotOverwriteTerminalResultsOrRestorePhases() {
        Properties progress = new Properties();
        progress.setProperty("step", "RAW_COPY");
        progress.setProperty("progress", "50");
        for (String state : Arrays.asList("COMPLETED", "FAILED", "CANCELED", "INTERRUPTED")) {
            Properties properties = new Properties();
            properties.setProperty("state", state);
            properties.setProperty("operation", "BACKUP");
            properties.setProperty("step", state);
            assertFalse(LibvirtAblestackAsyncBackupRunner.applyNasProgress(properties, progress));
            assertEquals(state, properties.getProperty("step"));
        }
        Properties restore = new Properties();
        restore.setProperty("state", "RUNNING");
        restore.setProperty("operation", "RESTORE");
        restore.setProperty("step", "RESTORE_COMPARE");
        assertFalse(LibvirtAblestackAsyncBackupRunner.applyNasProgress(restore, progress));
        assertEquals("RESTORE_COMPARE", restore.getProperty("step"));
    }

    @Test
    public void qcow2SourceCleanupRequiresNewReceiptForTheExactParentAndDiskPaths() throws Exception {
        Path directory = temporaryFolder.newFolder().toPath();
        var plan = new Gson().fromJson("{\"rbd\":false,\"manifest\":{\"backupUuid\":\"job-1\"},"
                + "\"checkpointName\":\"current\",\"parentCheckpointName\":\"parent\",\"diskPaths\":[\"/primary/root\"]}",
                com.google.gson.JsonObject.class);
        Path receipt = directory.resolve("source-cleanup.json");
        Files.writeString(receipt, "{\"backupUuid\":\"job-1\",\"state\":\"COMPLETED\"}");
        assertFalse(LibvirtAblestackAsyncBackupRunner.sourceCleanupCompleted(directory, "job-1", plan));
        var completed = plan.deepCopy();
        completed.remove("rbd");
        completed.remove("manifest");
        completed.addProperty("version", 2);
        completed.addProperty("engine", "QCOW2");
        completed.addProperty("backupUuid", "job-1");
        completed.addProperty("state", "COMPLETED");
        completed.add("errors", new com.google.gson.JsonArray());
        Files.writeString(receipt, completed.toString());
        assertTrue(LibvirtAblestackAsyncBackupRunner.sourceCleanupCompleted(directory, "job-1", plan));
        completed.addProperty("parentCheckpointName", "another-parent");
        Files.writeString(receipt, completed.toString());
        assertFalse(LibvirtAblestackAsyncBackupRunner.sourceCleanupCompleted(directory, "job-1", plan));
        completed.addProperty("parentCheckpointName", "parent");
        completed.add("diskPaths", new Gson().toJsonTree(new String[]{"/primary/another-disk"}));
        Files.writeString(receipt, completed.toString());
        assertFalse(LibvirtAblestackAsyncBackupRunner.sourceCleanupCompleted(directory, "job-1", plan));
    }

    @Test
    public void missingJobIdDoesNotFailProgressCapabilityChecks() {
        Properties properties = volumeJob("ablestack-commvault", "QCOW2_BACKUP");
        properties.remove("jobId");
        assertTrue(LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties).contains("progress"));
    }

    @Test
    public void statusReadersRetainCompleteRecordDuringInterruptedWrite() throws Exception {
        Path path = temporaryFolder.getRoot().toPath().resolve("job.properties");
        Properties initial = volumeJob("ablestack-commvault", "QCOW2_BACKUP");
        initial.setProperty("state", "RUNNING");
        LibvirtAblestackAsyncBackupRunner.writeJobProperties(path, initial);
        String previous = Files.readString(path);
        Properties interrupted = new Properties() {
            @Override
            public void store(OutputStream output, String comments) throws IOException {
                output.write("state=FAILED\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                assertEquals(previous, Files.readString(path));
                throw new IOException("Interrupted status write");
            }
        };
        try {
            LibvirtAblestackAsyncBackupRunner.writeJobProperties(path, interrupted);
            fail("An interrupted write must not replace the status record");
        } catch (IOException expected) {
            assertEquals("Interrupted status write", expected.getMessage());
        }
        assertEquals(previous, Files.readString(path));
        assertEquals(1, temporaryFolder.getRoot().list().length);
        initial.setProperty("state", "COMPLETED");
        LibvirtAblestackAsyncBackupRunner.writeJobProperties(path, initial);
        Properties completed = new Properties();
        try (InputStream input = Files.newInputStream(path)) {
            completed.load(input);
        }
        assertEquals(initial.getProperty("jobId"), completed.getProperty("jobId"));
        assertEquals("COMPLETED", completed.getProperty("state"));
    }

    @Test
    public void qcow2VolumeControlsAreCommonToAllProviders() {
        for (String provider : Arrays.asList("ablestack-commvault", "ablestack-netbackup", "ablestack-veeam")) {
            Properties properties = volumeJob(provider, "QCOW2_BACKUP");
            Set<String> capabilities = Set.copyOf(Arrays.asList(LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties).split(",")));
            assertTrue(capabilities.contains("live-bandwidth"));
            assertTrue(capabilities.contains("cancel"));
        }
    }

    @Test
    public void externalTransferAndFinalizationDoNotExposeSourceControls() {
        for (String step : Arrays.asList("COMMVAULT_TRANSFER", "NETBACKUP_TRANSFER", "VEEAM_TRANSFER", "METADATA_TRANSFER", "FINALIZING")) {
            Properties properties = volumeJob("ablestack-commvault", step);
            properties.setProperty("liveBandwidthActive", "false");
            Set<String> capabilities = Set.copyOf(Arrays.asList(LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties).split(",")));
            assertFalse(capabilities.contains("live-bandwidth"));
            assertFalse(capabilities.contains("cancel"));
        }
    }

    @Test
    public void completedOrFinalizingNasBackupNeverExposesSourceControls() {
        for (String state : Arrays.asList("COMPLETED", "FAILED", "CANCELED", "INTERRUPTED", "CANCEL_PENDING")) {
            Properties properties = volumeJob("ablestack-nas", "RAW_COPY");
            properties.setProperty("volumePipeline", "false");
            properties.setProperty("state", state);
            String capabilities = LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties);
            assertFalse(Arrays.asList(capabilities.split(",")).contains("cancel"));
            assertFalse(Arrays.asList(capabilities.split(",")).contains("live-bandwidth"));
        }
        Properties properties = volumeJob("ablestack-nas", "FINALIZING");
        properties.setProperty("volumePipeline", "false");
        String capabilities = LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties);
        assertFalse(Arrays.asList(capabilities.split(",")).contains("cancel"));
        assertFalse(Arrays.asList(capabilities.split(",")).contains("live-bandwidth"));
    }

    @Test
    public void offlineFileExportCanBeCanceledWithoutLiveBandwidthChanges() {
        Properties properties = volumeJob("ablestack-netbackup", "OFFLINE_FULL_EXPORT");
        properties.setProperty("liveBandwidthSupported", "false");
        properties.setProperty("liveBandwidthActive", "false");
        String capabilities = LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties);
        assertTrue(Arrays.asList(capabilities.split(",")).contains("cancel"));
        assertFalse(Arrays.asList(capabilities.split(",")).contains("live-bandwidth"));
    }

    @Test
    public void rbdExportsSupportCancelWithoutLiveBandwidth() {
        for (String step : Arrays.asList("RBD_EXPORT", "RBD_EXPORT_DIFF")) {
            Properties properties = volumeJob("ablestack-netbackup", step);
            properties.setProperty("liveBandwidthSupported", "false");
            properties.setProperty("liveBandwidthActive", "false");
            Set<String> capabilities = Set.copyOf(Arrays.asList(LibvirtAblestackAsyncBackupRunner.resolveCapabilities(properties).split(",")));
            assertFalse(capabilities.contains("live-bandwidth"));
            assertTrue(capabilities.contains("cancel"));
        }
    }

    @Test
    public void veeamBandwidthSurvivesCommandSerializationAndDefaultsToUnlimited() {
        Gson gson = new Gson();
        AblestackVeeamTakeBackupCommand command = new AblestackVeeamTakeBackupCommand("vm", "/staging");
        command.setBandwidthLimitMbps(128);
        assertEquals(Integer.valueOf(128), gson.fromJson(gson.toJson(command), AblestackVeeamTakeBackupCommand.class).getBandwidthLimitMbps());
        assertEquals(Integer.valueOf(0), gson.fromJson("{}", AblestackVeeamTakeBackupCommand.class).getBandwidthLimitMbps());
    }

    private Properties volumeJob(String provider, String step) {
        Properties properties = new Properties();
        properties.setProperty("jobId", "qcow2-control-test");
        properties.setProperty("provider", provider);
        properties.setProperty("operation", "BACKUP");
        properties.setProperty("state", "RUNNING");
        properties.setProperty("volumePipeline", "true");
        properties.setProperty("step", step);
        properties.setProperty("liveBandwidthSupported", "true");
        properties.setProperty("liveBandwidthActive", "true");
        return properties;
    }

    @Test
    public void hungControlCommandReturnsUnconfirmed() {
        long started = System.nanoTime();
        Pair<Integer, String> result = LibvirtAblestackAsyncBackupRunner.executeAndCapture(150, "/bin/sh", "-c", "sleep 5");
        assertEquals(Integer.valueOf(124), result.first());
        assertTrue(result.second().contains("unconfirmed"));
        assertTrue("Control call must not wait for the data-operation budget", System.nanoTime() - started < 3000000000L);
    }

    @Test
    public void exitedCommandDoesNotWaitForChildToCloseOutput() {
        Pair<Integer, String> result = LibvirtAblestackAsyncBackupRunner.executeAndCapture(2000, "/bin/sh", "-c", "sleep 1 & printf accepted");
        assertEquals(Integer.valueOf(0), result.first());
        assertEquals("accepted", result.second());
    }

    @Test
    public void controlErrorsRetainExitCodeAndDiagnostics() {
        Pair<Integer, String> result = LibvirtAblestackAsyncBackupRunner.executeAndCapture(2000, "/bin/sh", "-c", "printf unavailable >&2; exit 7");
        assertEquals(Integer.valueOf(7), result.first());
        assertEquals("unavailable", result.second());
    }

    @Test
    public void successfulAbortIsNotProofThatDomainJobStopped() {
        assertFalse(LibvirtAblestackAsyncBackupRunner.hasNoDomainJob(new Pair<>(0, "Job type: Unbounded\nOperation: Backup")));
        assertFalse(LibvirtAblestackAsyncBackupRunner.hasNoDomainJob(new Pair<>(124, "Job type: None")));
        assertFalse(LibvirtAblestackAsyncBackupRunner.hasNoDomainJob(new Pair<>(0, "")));
        assertTrue(LibvirtAblestackAsyncBackupRunner.hasNoDomainJob(new Pair<>(0, "Job type: None\n")));
    }
}
