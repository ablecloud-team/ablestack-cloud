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
package org.apache.cloudstack.backup.ablestackveeam;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.ThirdPartyBackupRestore;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.cloud.utils.Pair;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;
import static org.junit.Assume.assumeTrue;

/** Run the actual transport scripts in PowerShell 7, with only the Veeam module stubbed. */
public class VeeamPowerShellScriptTransportTest {
    private static final String POWERSHELL = System.getProperty("veeam.powershell", "pwsh");
    private static final String PADDING = "\n# quoted 'text' 한글 & | $value\n".repeat(150);
    private static final String SESSION = "22222222-2222-4222-8222-222222222222";

    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @BeforeClass
    public static void requirePowerShell() throws Exception {
        try {
            Process process = new ProcessBuilder(POWERSHELL, "-NoProfile", "-NonInteractive", "-Command", "exit 0")
                    .directory(Path.of(System.getProperty("java.io.tmpdir")).toFile()).start();
            boolean exited = process.waitFor(20, TimeUnit.SECONDS);
            if (!exited) { process.destroyForcibly(); }
            assumeTrue("PowerShell 7 is required to exercise script transport", exited && process.exitValue() == 0);
        } catch (IOException e) {
            assumeNoException("PowerShell 7 is not installed", e);
        }
    }

    private class LocalTransport implements VeeamPowerShell.Executor {
        private final Path root = temporary.newFolder().toPath();
        private final Path remote = Files.createDirectory(root.resolve("remote temp ' 한글"));
        private final Path effects = root.resolve("actions.txt");
        private final List<String> commands = new ArrayList<>();
        private String setup = "";
        private String loseUpload;
        private String loseInvocation;
        private boolean corrupt;
        private boolean failCleanup;
        private int invocations;
        private int cleanupAttempts;

        LocalTransport() throws IOException { }

        String effect(String value) {
            return "Add-Content -LiteralPath '" + effects.toString().replace("'", "''") + "' -Value '" + value + "' -Encoding UTF8\n";
        }

        void assertClean() throws IOException {
            try (Stream<Path> files = Files.list(remote)) {
                assertEquals("Temporary script must be removed", 0, files.count());
            }
        }

        @Override
        public Pair<Boolean, String> execute(String command) throws Exception {
            commands.add(command);
            assertTrue("SSH command exceeds the Windows-safe transport limit: " + command.length(), command.length() <= 6000);
            String script = new String(Base64.getDecoder().decode(command.substring(command.lastIndexOf(' ') + 1)), StandardCharsets.UTF_16LE);
            boolean invocation = script.contains("[ScriptBlock]::Create");
            if (invocation) {
                invocations++;
                if (corrupt) {
                    try (Stream<Path> files = Files.list(remote)) {
                        Path staged = files.findFirst().orElseThrow();
                        byte[] bytes = Files.readAllBytes(staged);
                        bytes[0] ^= 1;
                        Files.write(staged, bytes);
                    }
                }
            }
            if (!invocation && script.contains("if (Test-Path -LiteralPath $path)")) {
                cleanupAttempts++;
                if (failCleanup) { throw new IOException("Cleanup SSH response lost"); }
            }
            String stub = "function Import-Module { [CmdletBinding()] param([string]$Name) }\n";
            String encoded = Base64.getEncoder().encodeToString((stub + setup + script).getBytes(StandardCharsets.UTF_16LE));
            Path output = root.resolve("output.txt");
            ProcessBuilder builder = new ProcessBuilder(POWERSHELL, "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
                    .directory(root.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().put("TMPDIR", remote.toString());
            builder.environment().put("TEMP", remote.toString());
            builder.environment().put("TMP", remote.toString());
            builder.environment().put("ProgramData", root.resolve("program data").toString());
            Process process = builder.start();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("PowerShell transport test timed out");
            }
            Pair<Boolean, String> result = new Pair<>(process.exitValue() == 0, Files.readString(output));
            if (script.contains("ABLESTACK_SCRIPT_STAGED:") && loseUpload != null) {
                if ("null".equals(loseUpload)) { return null; }
                if ("ack".equals(loseUpload)) { return new Pair<>(true, "Unrelated successful response"); }
                if ("throw".equals(loseUpload)) { throw new IOException("Upload SSH response lost"); }
                return new Pair<>(false, "Upload response unconfirmed");
            }
            if (invocation && loseInvocation != null) {
                if ("throw".equals(loseInvocation)) { throw new IOException("Invocation SSH response lost"); }
                return null;
            }
            return result;
        }
    }

    @Test
    public void longUnicodeScriptExecutesOnceAndPreservesOutput() throws Exception {
        LocalTransport transport = new LocalTransport();
        Pair<Boolean, String> result = VeeamPowerShell.execute(List.of(transport.effect("ONCE")
                + "Write-Output '한글 경로 & | $literal'" + PADDING), transport);
        assertTrue(result.second(), result.first());
        assertTrue(result.second().contains("한글 경로 & | $literal"));
        assertEquals(List.of("ONCE"), Files.readAllLines(transport.effects));
        assertEquals(1, transport.invocations);
        assertEquals(0, transport.cleanupAttempts);
        transport.assertClean();
    }

    @Test
    public void businessFailurePreservesNonzeroStatusWithoutResubmission() throws Exception {
        LocalTransport transport = new LocalTransport();
        Pair<Boolean, String> result = VeeamPowerShell.execute(List.of(transport.effect("ONCE")
                + "throw 'Child submission failed'" + PADDING), transport);
        assertFalse(result.first());
        assertTrue(result.second().contains("Child submission failed"));
        assertEquals(List.of("ONCE"), Files.readAllLines(transport.effects));
        assertEquals(1, transport.invocations);
        assertEquals(0, transport.cleanupAttempts);
        transport.assertClean();
    }

    @Test
    public void missingUploadConfirmationNeverInvokesTheAction() throws Exception {
        for (String failure : List.of("null", "ack", "false", "throw")) {
            LocalTransport transport = new LocalTransport();
            transport.loseUpload = failure;
            if ("throw".equals(failure)) {
                assertThrows(IOException.class, () -> VeeamPowerShell.execute(List.of(transport.effect("UNSAFE") + PADDING), transport));
            } else {
                Pair<Boolean, String> result = VeeamPowerShell.execute(List.of(transport.effect("UNSAFE") + PADDING), transport);
                assertFalse(result.first());
                assertTrue(result.second().contains("the action was not executed"));
            }
            assertEquals(0, transport.invocations);
            assertFalse(Files.exists(transport.effects));
            assertEquals(1, transport.cleanupAttempts);
            transport.assertClean();
        }
    }

    @Test
    public void corruptScriptCannotExecuteEvenWhenAllWritesWereAcknowledged() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.corrupt = true;
        Pair<Boolean, String> result = VeeamPowerShell.execute(List.of(transport.effect("UNSAFE") + PADDING), transport);
        assertFalse(result.first());
        assertTrue(result.second().contains("verification failed"));
        assertFalse(Files.exists(transport.effects));
        assertEquals(0, transport.cleanupAttempts);
        transport.assertClean();
    }

    @Test
    public void lostInvocationResponseCannotSubmitTheActionTwice() throws Exception {
        for (String failure : List.of("null", "throw")) {
            LocalTransport transport = new LocalTransport();
            transport.loseInvocation = failure;
            if ("throw".equals(failure)) {
                assertThrows(IOException.class, () -> VeeamPowerShell.execute(List.of(transport.effect("ONCE") + PADDING), transport));
            } else {
                assertNull(VeeamPowerShell.execute(List.of(transport.effect("ONCE") + PADDING), transport));
            }
            assertEquals(List.of("ONCE"), Files.readAllLines(transport.effects));
            assertEquals(1, transport.invocations);
            assertEquals(0, transport.cleanupAttempts);
            transport.assertClean();
        }
    }

    @Test
    public void acceptedActionDoesNotStartASecondCleanupCommand() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.failCleanup = true;
        Pair<Boolean, String> result = VeeamPowerShell.execute(List.of(transport.effect("ONCE") + "Write-Output 'accepted'" + PADDING), transport);
        assertTrue(result.second(), result.first());
        assertTrue(result.second().contains("accepted"));
        assertEquals(List.of("ONCE"), Files.readAllLines(transport.effects));
        assertEquals(1, transport.invocations);
        assertEquals(0, transport.cleanupAttempts);
        transport.assertClean();
    }

    @Test
    public void stagingFailureIsNotReplacedByItsCleanupFailure() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.loseUpload = "false";
        transport.failCleanup = true;
        Pair<Boolean, String> result = VeeamPowerShell.execute(List.of(transport.effect("UNSAFE") + PADDING), transport);
        assertFalse(result.first());
        assertTrue(result.second().contains("the action was not executed"));
        assertEquals(0, transport.invocations);
        assertEquals(1, transport.cleanupAttempts);
    }

    @Test
    public void originalHostRestorePersistsSuccessWithoutManagedServerRegistrationOrResubmission() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = restoreSetup(transport);
        AblestackVeeamSshClient client = localClient(transport);
        ThirdPartyBackupRestore.Request request = restoreRequest();

        ThirdPartyBackupRestore.Result result = client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
        assertEquals(SESSION, result.jobId);
        assertTrue(result.completed);
        assertTrue(result.externalTerminal);
        assertNull(result.failure);

        Path receiptPath = restoreReceiptPath(transport, request);
        JSONObject receipt = new JSONObject(Files.readString(receiptPath));
        assertEquals(request.jobId, receipt.getString("requestId"));
        assertEquals(SESSION, receipt.getString("jobId"));
        assertTrue(receipt.getBoolean("terminal"));
        assertTrue(receipt.getBoolean("completed"));
        assertFalse(Files.exists(Path.of(receiptPath + ".tmp")));

        assertTrue(client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", true).completed);
        assertEquals(List.of("RESTORE", "STOP"), Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void qcow2SourceReadFailureRetriesOnceAndRetainsBothCallbackOwners() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = failingRestoreSetup(transport, "root.qcow2", "POSIX: Failed to read data", false);
        AblestackVeeamSshClient client = localClient(transport);
        ThirdPartyBackupRestore.Request request = dataRestoreRequest("root.qcow2");

        ThirdPartyBackupRestore.Result result = client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
        assertTrue(result.completed);
        assertTrue(result.externalTerminal);
        assertNull(result.failure);
        assertTrue(result.callbackJobIds.contains(SESSION));
        assertTrue(result.callbackJobIds.contains("33333333-3333-4333-8333-333333333333"));
        assertEquals(List.of("RESTORE", "STOP", "RESTORE", "STOP"), Files.readAllLines(transport.effects));

        assertTrue(client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", true).completed);
        assertEquals(List.of("RESTORE", "STOP", "RESTORE", "STOP"), Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void persistentSourceReadFailureStopsAfterTwoCopies() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = failingRestoreSetup(transport, "root.qcow2", "POSIX: Failed to read data", true);
        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(dataRestoreRequest("root.qcow2"), "ablecube1", "192.0.2.1", false);
        assertFalse(result.completed);
        assertTrue(result.externalTerminal);
        assertTrue(result.failure.contains("POSIX: Failed to read data"));
        assertEquals(List.of("RESTORE", "STOP", "RESTORE", "STOP"), Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void metadataRawFilesAndUnrelatedFailuresAreNotRetried() throws Exception {
        for (String scenario : List.of("metadata", "raw", "unrelated")) {
            String name = "raw".equals(scenario) ? "root.raw" : "root.qcow2";
            String reason = "unrelated".equals(scenario) ? "Permission denied" : "POSIX: Failed to read data";
            LocalTransport transport = new LocalTransport();
            transport.setup = failingRestoreSetup(transport, name, reason, true);
            ThirdPartyBackupRestore.Request request = dataRestoreRequest(name);
            request.metadata = "metadata".equals(scenario);
            ThirdPartyBackupRestore.Result result = localClient(transport)
                    .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
            assertFalse(result.completed);
            assertTrue(result.externalTerminal);
            assertTrue(result.failure.contains(reason));
            assertEquals(List.of("RESTORE", "STOP"), Files.readAllLines(transport.effects));
            transport.assertClean();
        }
    }

    @Test
    public void restoreWorkerInventoryMatchesNamesAndAddressesAndRejectsAmbiguity() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = "function Get-VBRDiscoveredComputer { [CmdletBinding()] param(); "
                + "[pscustomobject]@{ObjectID='" + SESSION + "';Name='worker';IPAddress=@('192.0.2.1')}; "
                + "[pscustomobject]@{ObjectID='" + SESSION + "';Name='worker';IPAddress=@('192.0.2.1')}; "
                + "[pscustomobject]@{ObjectID='33333333-3333-4333-8333-333333333333';Name='192.0.2.2';IpAddresses=@('192.0.2.3')}; "
                + "[pscustomobject]@{ObjectID='44444444-4444-4444-8444-444444444444';Name='other';IPAddress=@('192.0.2.4')} }\n";
        AblestackVeeamSshClient.RestoreWorkerInventory workers = localClient(transport).listRestoreWorkers();
        assertTrue(workers.containsUnique("WORKER", "192.0.2.1"));
        assertTrue(workers.containsUnique("alias", "192.0.2.2"));
        assertTrue(workers.containsUnique("alias", "192.0.2.3"));
        assertFalse(workers.containsUnique("worker", "192.0.2.4"));
        assertFalse(workers.containsUnique("missing", "192.0.2.99"));
        transport.assertClean();
    }

    private ThirdPartyBackupRestore.Request dataRestoreRequest(String name) {
        ThirdPartyBackupRestore.Request request = restoreRequest();
        request.sequence = 1;
        request.metadata = false;
        request.volumeIndex = 0;
        request.chainIndex = 0;
        request.artifact.path = "/mnt/staging/ablestack-veeam/vm/" + name;
        request.destination = "/mnt/staging/ablestack-veeam/restore/restore-test/payload/" + name;
        return request;
    }

    private String failingRestoreSetup(LocalTransport transport, String name, String reason, boolean permanent) {
        return restoreSetup(transport, "ablecube1", name) + "$script:copyAttempt=0\n"
                + "function Start-VBRLinuxGuestItemRestore { param($LinuxFlrObject,$Item,$TargetAgentMachine,$TargetDirectory,[switch]$Overwrite); "
                + "$script:copyAttempt++; " + transport.effect("RESTORE")
                + "$status=if ($script:copyAttempt -eq 1 -or " + (permanent ? "$true" : "$false") + ") { 'Failed' } else { 'Success' }; "
                + "$id=if ($script:copyAttempt -eq 1) { '" + SESSION + "' } else { '33333333-3333-4333-8333-333333333333' }; "
                + "[pscustomobject]@{Id=$id;JobSessId=$id;Status=$status;Info=[pscustomobject]@{Reason='" + reason + "'}} }\n";
    }

    @Test
    public void originalHostConnectionFailureReplacesTheIntentWithTheOriginalError() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = restoreSetup(transport)
                + "function Start-VBRLinuxFileRestore { [CmdletBinding()] param($RestorePoint,[switch]$MountToOriginalHost); "
                + "throw 'Original backup Host is unavailable' }\n";
        ThirdPartyBackupRestore.Request request = restoreRequest();

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
        assertTrue(result.externalTerminal);
        assertFalse(result.completed);
        assertEquals("Original backup Host is unavailable", result.failure);

        Path receiptPath = restoreReceiptPath(transport, request);
        JSONObject receipt = new JSONObject(Files.readString(receiptPath));
        assertEquals(result.jobId, receipt.getString("jobId"));
        assertTrue(receipt.getBoolean("terminal"));
        assertFalse(receipt.getBoolean("completed"));
        assertEquals(result.failure, receipt.getString("failure"));
        assertFalse(Files.exists(Path.of(receiptPath + ".tmp")));
        assertFalse(Files.exists(transport.effects));
        transport.assertClean();
    }

    @Test
    public void originalHostVolumeRestoreCanCopyToAnotherWorker() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = restoreSetup(transport, "restore-worker", "root.raw");
        ThirdPartyBackupRestore.Request request = restoreRequest();
        request.sequence = 1;
        request.metadata = false;
        request.volumeIndex = 0;
        request.chainIndex = 0;
        request.artifact.path = "/mnt/staging/ablestack-veeam/vm/root.raw";
        request.destination = "/mnt/staging/ablestack-veeam/restore/restore-test/payload/root.raw";

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(request, "restore-worker", "192.0.2.1", false);
        assertTrue(result.completed);
        assertTrue(new JSONObject(Files.readString(restoreReceiptPath(transport, request))).getBoolean("completed"));
        assertEquals(List.of("RESTORE", "STOP"), Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void qcow2SourceReadFailureRetriesWithAFreshFlrSession() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = qcow2RestoreSetup(transport, "POSIX: Failed to read data from the file", true);
        ThirdPartyBackupRestore.Request request = qcow2RestoreRequest();

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);

        assertTrue(result.failure, result.completed);
        assertEquals(SESSION, result.jobId);
        assertEquals(List.of("MOUNT", "RESTORE", "STOP", "MOUNT", "RESTORE", "STOP"),
                Files.readAllLines(transport.effects));
        assertTrue(new JSONObject(Files.readString(restoreReceiptPath(transport, request))).getBoolean("completed"));
        transport.assertClean();
    }

    @Test
    public void qcow2NonSourceReadFailureDoesNotRetry() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = qcow2RestoreSetup(transport, "Target directory access denied", true);
        ThirdPartyBackupRestore.Request request = qcow2RestoreRequest();

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);

        assertFalse(result.completed);
        assertTrue(result.failure, result.failure.contains("Target directory access denied"));
        assertEquals(List.of("MOUNT", "RESTORE", "STOP"), Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void qcow2RepeatedSourceReadFailureStopsAfterOneRetry() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = qcow2RestoreSetup(transport, "POSIX: Failed to read data from the file", false);
        ThirdPartyBackupRestore.Request request = qcow2RestoreRequest();

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);

        assertFalse(result.completed);
        assertTrue(result.failure, result.failure.contains("POSIX: Failed to read data"));
        assertEquals(List.of("MOUNT", "RESTORE", "STOP", "MOUNT", "RESTORE", "STOP"),
                Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void qcow2SourceReadInLoggerRetriesEvenWhenReasonIsLong() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = qcow2RestoreSetup(transport, "Other failure", true)
                + "function Start-VBRLinuxGuestItemRestore { param($LinuxFlrObject,$Item,$TargetAgentMachine,$TargetDirectory,[switch]$Overwrite); "
                + "$script:restoreAttempt++; " + transport.effect("RESTORE")
                + "if ($script:restoreAttempt -eq 1) { "
                + "$logger=[pscustomobject]@{}; $logger | Add-Member -MemberType ScriptMethod -Name GetLog "
                + "-Value { [pscustomobject]@{UpdatedRecords=@([pscustomobject]@{Title='Worker failed';"
                + "Description='POSIX: Failed to read data from the file';Status='Info'})} }; "
                + "[pscustomobject]@{Id='11111111-1111-4111-8111-111111111111';JobSessId='" + SESSION + "';Status='Failed';"
                + "Info=[pscustomobject]@{Reason=('x'*3000)};Logger=$logger} "
                + "} else { [pscustomobject]@{Id='" + SESSION + "';JobSessId='" + SESSION + "';Status='Success'} } }\n";

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(qcow2RestoreRequest(), "ablecube1", "192.0.2.1", false);

        assertTrue(result.failure, result.completed);
        assertEquals(List.of("MOUNT", "RESTORE", "STOP", "MOUNT", "RESTORE", "STOP"),
                Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    @Test
    public void rawSourceReadFailureDoesNotRetry() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = qcow2RestoreSetup(transport, "POSIX: Failed to read data from the file", false);
        ThirdPartyBackupRestore.Request request = qcow2RestoreRequest();
        request.artifact.path = "/mnt/staging/ablestack-veeam/vm/root.raw";
        request.destination = "/mnt/staging/ablestack-veeam/restore/restore-test/root.raw";

        ThirdPartyBackupRestore.Result result = localClient(transport)
                .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);

        assertFalse(result.completed);
        assertEquals(List.of("MOUNT", "RESTORE", "STOP"), Files.readAllLines(transport.effects));
        transport.assertClean();
    }

    private ThirdPartyBackupRestore.Request qcow2RestoreRequest() {
        ThirdPartyBackupRestore.Request request = restoreRequest();
        request.metadata = false;
        request.volumeIndex = 0;
        request.chainIndex = 0;
        request.artifact.path = "/mnt/staging/ablestack-veeam/vm/root.qcow2";
        request.destination = "/mnt/staging/ablestack-veeam/restore/restore-test/root.qcow2";
        return request;
    }

    private String qcow2RestoreSetup(LocalTransport transport, String failure, boolean secondSucceeds) {
        return restoreSetup(transport, "ablecube1", "root.qcow2")
                + "$script:restoreAttempt=0\n"
                + "function Start-VBRLinuxFileRestore { [CmdletBinding()] param($RestorePoint,[switch]$MountToOriginalHost); "
                + transport.effect("MOUNT") + "[pscustomobject]@{Id='" + SESSION + "'} }\n"
                + "function Start-VBRLinuxGuestItemRestore { param($LinuxFlrObject,$Item,$TargetAgentMachine,$TargetDirectory,[switch]$Overwrite); "
                + "$script:restoreAttempt++; " + transport.effect("RESTORE")
                + "if ($script:restoreAttempt -eq 1 -or " + (secondSucceeds ? "$false" : "$true") + ") { "
                + "[pscustomobject]@{Id='11111111-1111-4111-8111-111111111111';JobSessId='" + SESSION + "';Status='Failed';"
                + "Info=[pscustomobject]@{Reason='" + failure + "'}} } else { "
                + "[pscustomobject]@{Id='" + SESSION + "';JobSessId='" + SESSION + "';Status='Success'} } }\n";
    }

    @Test
    public void exactArtifactLookupRestoresTimestampDirectoryAndBothVolumeFiles() throws Exception {
        String backupPath = "/mnt/backup-staging/ablestack-veeam/i-2-352-VM/2026.11.02.09.22.34.213";
        List<String> paths = List.of(backupPath, backupPath + "/root.de42ff24-f04d-4d91-a8be-f58a4d1d48c2.raw",
                backupPath + "/datadisk.aa51c281-53db-4338-b9db-dd45e414fa32.raw");
        for (int index = 0; index < paths.size(); index++) {
            LocalTransport transport = new LocalTransport();
            ThirdPartyBackupRestore.Request request = restoreRequest();
            request.sequence = index;
            request.metadata = index == 0;
            request.volumeIndex = index - 1;
            request.chainIndex = index == 0 ? -1 : 0;
            request.artifact.path = paths.get(index);
            String name = Path.of(request.artifact.path).getFileName().toString();
            request.destination = "/mnt/backup-staging/ablestack-veeam/restore/restore-test/" + name;
            transport.setup = restoreSetup(transport, "ablecube1", name);

            ThirdPartyBackupRestore.Result result = localClient(transport)
                    .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
            assertTrue(result.failure, result.completed);
            assertTrue(result.externalTerminal);
            assertEquals(List.of("RESTORE", "STOP"), Files.readAllLines(transport.effects));
            transport.assertClean();
        }
    }

    @Test
    public void recoveryPublishesTheExactPreSubmissionFailureLeftByTheOldReceiptWriter() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = restoreSetup(transport)
                + "function Start-VBRLinuxFileRestore { [CmdletBinding()] param($RestorePoint,[switch]$MountToOriginalHost); "
                + "throw 'Veeam infrastructure must provide one available Linux FLR mount server' }\n";
        AblestackVeeamSshClient client = localClient(transport);
        ThirdPartyBackupRestore.Request request = restoreRequest();
        ThirdPartyBackupRestore.Result failed = client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
        Path pendingPath = stageReceiptBehindIntent(transport, request);

        ThirdPartyBackupRestore.Result recovered = client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", true);
        assertEquals(failed.jobId, recovered.jobId);
        assertEquals(failed.failure, recovered.failure);
        assertTrue(recovered.externalTerminal);
        assertFalse(recovered.completed);
        assertFalse(Files.exists(pendingPath));
        assertTrue(new JSONObject(Files.readString(restoreReceiptPath(transport, request))).getBoolean("terminal"));
        assertFalse(Files.exists(transport.effects));
        transport.assertClean();
    }

    @Test
    public void recoveryCannotPublishAnotherRequestsFailureOrAnUnconfirmedSuccessfulCopy() throws Exception {
        for (String mismatch : List.of("binding", "success")) {
            LocalTransport transport = new LocalTransport();
            transport.setup = restoreSetup(transport)
                    + "function Start-VBRLinuxFileRestore { [CmdletBinding()] param($RestorePoint,[switch]$MountToOriginalHost); "
                    + "throw 'Original backup Host is unavailable' }\n";
            AblestackVeeamSshClient client = localClient(transport);
            ThirdPartyBackupRestore.Request request = restoreRequest();
            client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
            Path pendingPath = stageReceiptBehindIntent(transport, request);
            JSONObject pending = new JSONObject(Files.readString(pendingPath));
            if ("binding".equals(mismatch)) {
                pending.put("binding", pending.getString("binding") + "another-request");
            } else {
                pending.put("jobId", SESSION).put("completed", true).put("result", "Success").put("failure", JSONObject.NULL);
            }
            Files.writeString(pendingPath, pending.toString());

            assertNull(client.restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", true));
            assertTrue(Files.exists(pendingPath));
            assertTrue(new JSONObject(Files.readString(restoreReceiptPath(transport, request))).isNull("jobId"));
            assertFalse(Files.exists(transport.effects));
            transport.assertClean();
        }
    }

    private Path stageReceiptBehindIntent(LocalTransport transport, ThirdPartyBackupRestore.Request request) throws IOException {
        Path receiptPath = restoreReceiptPath(transport, request);
        JSONObject receipt = new JSONObject(Files.readString(receiptPath));
        Path pendingPath = Path.of(receiptPath + ".tmp");
        Files.move(receiptPath, pendingPath);
        JSONObject intent = new JSONObject().put("binding", receipt.getString("binding")).put("requestId", request.jobId)
                .put("jobId", JSONObject.NULL).put("completed", false).put("terminal", false).put("failure", JSONObject.NULL);
        Files.writeString(receiptPath, intent.toString());
        return pendingPath;
    }

    private AblestackVeeamSshClient localClient(LocalTransport transport) {
        return new AblestackVeeamSshClient("test", "test", "test") {
            @Override protected Pair<Boolean, String> executePowerShellCommands(List<String> commands) {
                try { return VeeamPowerShell.execute(commands, transport); }
                catch (Exception e) { throw new IllegalStateException(e); }
            }
        };
    }

    @Test
    public void missingOrAmbiguousArtifactsReportTheExactPathAndPointWithoutCopying() throws Exception {
        for (boolean duplicate : List.of(false, true)) {
            LocalTransport transport = new LocalTransport();
            transport.setup = restoreSetup(transport) + "function Get-VBRLinuxGuestItem { param($LinuxFlrObject,$Path); "
                    + (duplicate ? "[pscustomobject]@{Name='metadata';Path=$Path}; [pscustomobject]@{Name='metadata';Path=$Path}" : "") + " }\n";
            ThirdPartyBackupRestore.Request request = restoreRequest();
            ThirdPartyBackupRestore.Result result = localClient(transport).restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
            assertTrue(result.externalTerminal);
            assertFalse(result.completed);
            assertTrue(result.failure, result.failure.contains("expected=" + request.artifact.path));
            assertTrue(result.failure, result.failure.contains("restorePoint=" + request.artifact.externalId));
            assertTrue(result.failure, result.failure.contains("matches=" + (duplicate ? "2" : "0")));
            assertTrue(result.failure, result.failure.contains("returnedItems=" + (duplicate ? "2" : "0")));
            assertEquals(List.of("STOP"), Files.readAllLines(transport.effects));
            transport.assertClean();
        }
    }

    @Test
    public void matchingBasenameCannotRestoreAnUnverifiedOrDifferentLinuxPath() throws Exception {
        for (String item : List.of("@{Name='metadata'}", "@{Name='metadata';Path='/another-backup/metadata'}",
                "@{Name='metadata';Path='/mnt/staging/ablestack-veeam/VM/metadata'}", "@{Name='METADATA';Path=$Path}")) {
            LocalTransport transport = new LocalTransport();
            transport.setup = restoreSetup(transport) + "function Get-VBRLinuxGuestItem { param($LinuxFlrObject,$Path); "
                    + "[pscustomobject]" + item + " }\n";
            ThirdPartyBackupRestore.Request request = restoreRequest();
            ThirdPartyBackupRestore.Result result = localClient(transport)
                    .restoreVolumeArtifact(request, "ablecube1", "192.0.2.1", false);
            assertTrue(result.externalTerminal);
            assertFalse(result.completed);
            assertTrue(result.failure, result.failure.contains("expected=" + request.artifact.path));
            assertTrue(result.failure, result.failure.contains("matches=0"));
            assertTrue(result.failure, result.failure.contains("returnedItems=1"));
            assertTrue(result.failure, result.failure.contains("paths=["));
            assertEquals(List.of("STOP"), Files.readAllLines(transport.effects));
            transport.assertClean();
        }
    }

    private ThirdPartyBackupRestore.Request restoreRequest() {
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        request.jobId = "restore-test";
        request.sequence = 0;
        request.metadata = true;
        request.volumeIndex = -1;
        request.chainIndex = -1;
        request.artifact = new ThirdPartyBackupManifest.Artifact();
        request.artifact.externalId = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";
        request.artifact.sourceHost = "source-kvm";
        request.artifact.path = "/mnt/staging/ablestack-veeam/vm/metadata";
        request.destination = "/mnt/staging/ablestack-veeam/restore/restore-test/metadata/metadata";
        return request;
    }

    private Path restoreReceiptPath(LocalTransport transport, ThirdPartyBackupRestore.Request request) {
        return transport.root.resolve("program data/ABLESTACK/Mold/volume-restore/" + request.jobId + "-" + request.sequence + ".json");
    }

    private String restoreSetup(LocalTransport transport) {
        return restoreSetup(transport, "ablecube1", "metadata");
    }

    private String restoreSetup(LocalTransport transport, String workerName, String itemName) {
        return "function Get-VBRBackup { [pscustomobject]@{Id='backup'} }\n"
                + "function Get-VBRRestorePoint { [CmdletBinding()] param([Parameter(ValueFromPipeline=$true)]$Backup); "
                + "process { [pscustomobject]@{Id='aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';Name='source-kvm'} } }\n"
                + "function Get-VBRDiscoveredComputer { [CmdletBinding()] param(); "
                + "[pscustomobject]@{ObjectID='aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';Name='" + workerName + "';IPAddress=@('192.0.2.1')} }\n"
                + "function Get-VBRServer { param($Name); throw 'Managed server registration must not be required' }\n"
                + "function Start-VBRLinuxFileRestore { [CmdletBinding()] param($RestorePoint,[switch]$MountToOriginalHost); "
                + "if (!$MountToOriginalHost) { throw 'Restore must use the original backup Host' }; "
                + "[pscustomobject]@{Id='" + SESSION + "'} }\n"
                // VBR 13 returns the requested item itself, with Path (not FullName or FullPath).
                + "function Get-VBRLinuxGuestItem { param($LinuxFlrObject,$Path); "
                + "[pscustomobject]@{Name=($Path -split '/')[-1];Path=$Path;Type='" + (itemName.endsWith(".raw") ? "File" : "Directory") + "'} }\n"
                + "function Start-VBRLinuxGuestItemRestore { param($LinuxFlrObject,$Item,$TargetAgentMachine,$TargetDirectory,[switch]$Overwrite); "
                + "if ($TargetAgentMachine.Name -ne '" + workerName + "') { throw 'Wrong restore Worker' }; "
                + "if (@($Item).Count -ne 1 -or $Item[0].Name -cne '" + itemName + "') { throw 'Wrong restore item' }; "
                + transport.effect("RESTORE") + "[pscustomobject]@{Id='" + SESSION + "';JobSessId='" + SESSION + "';Status='Success'} }\n"
                + "function Stop-VBRLinuxFileRestore { param($LinuxFlrObject); " + transport.effect("STOP") + "}\n";
    }

    @Test
    public void restoreWorkerInventoryDeduplicatesObjectsAndRejectsAmbiguousHosts() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = "function Get-VBRDiscoveredComputer { [CmdletBinding()] param(); "
                + "[pscustomobject]@{ObjectID='aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';Name='ablecube1';IPAddress=@('192.0.2.1')}; "
                + "[pscustomobject]@{ObjectID='aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';Name='ablecube1';IPAddress=@('192.0.2.1')}; "
                + "[pscustomobject]@{ObjectID='bbbbbbbb-bbbb-4ccc-8ddd-eeeeeeeeeeee';Name='ablecube2';IPAddress=@('192.0.2.2')}; "
                + "[pscustomobject]@{ObjectID='cccccccc-bbbb-4ccc-8ddd-eeeeeeeeeeee';Name='another';IPAddress=@('192.0.2.2')} }\n";
        AblestackVeeamSshClient client = new AblestackVeeamSshClient("test", "test", "test") {
            @Override protected Pair<Boolean, String> executePowerShellCommands(List<String> commands) {
                try { return VeeamPowerShell.execute(commands, transport); }
                catch (Exception e) { throw new IllegalStateException(e); }
            }
        };
        AblestackVeeamSshClient.RestoreWorkerInventory workers = client.listRestoreWorkers();
        assertTrue(workers.containsUnique("ablecube1", "192.0.2.1"));
        assertFalse(workers.containsUnique("ablecube2", "192.0.2.2"));
        assertFalse(workers.containsUnique("missing", "192.0.2.9"));
        transport.assertClean();
    }

    @Test
    public void reportedRootArtifactCreatesConfiguresAndStartsOneChildJob() throws Exception {
        assertArtifactCreatesOneChildJob(false);
    }

    @Test
    public void metadataArtifactCreatesConfiguresAndStartsOneChildJob() throws Exception {
        assertArtifactCreatesOneChildJob(true);
    }

    private void assertArtifactCreatesOneChildJob(boolean metadata) throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = "function Get-VBRComputerBackupJob { [CmdletBinding()] param($Name); "
                + "if ($Name -eq 'veeam-ablecube1') { [pscustomobject]@{Id='parent'} } else { $script:child } }\n"
                + "function Get-VBRDiscoveredComputer { [CmdletBinding()] param(); "
                + "$computer=[pscustomobject]@{ObjectID='aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee';IPAddress=@('192.168.1.21')}; $computer; $computer }\n"
                + "function New-VBRSelectedFilesBackupOptions { param($OSPlatform,[switch]$BackupSelectedFiles,$SelectedFiles,$IncludeMask); @{} }\n"
                + "function New-VBRJobScriptOptions { @{} }\n"
                + "function Copy-VBRComputerBackupJob { param($Job,$Name,$Description); " + transport.effect("COPY")
                + "if ($Name.Length -gt 50) { throw 'Job name is too long. Maximum allowed length is 50 symbols.' }; "
                + "$script:child=[pscustomobject]@{Id='child';Name=$Name} }\n"
                + "function Set-VBRComputerBackupJob { param($Job,$BackupObject,$BackupType,$SelectedFilesOptions,$ScriptOptions,"
                + "[switch]$EnableSchedule,[switch]$UseSnapshotlessFileLevelBackup); " + transport.effect("SET") + "}\n"
                + "function Get-VBRComputerBackupJobSession { [CmdletBinding()] param(); $script:sessions }\n"
                + "function Start-VBRComputerBackupJob { param($Job,[switch]$FullBackup,[switch]$RunAsync); " + transport.effect("START")
                + "$script:sessions=[pscustomobject]@{Id='" + SESSION + "';JobId='child';State='Working'}; $script:sessions }\n";
        AblestackVeeamSshClient client = new AblestackVeeamSshClient("test", "test", "test") {
            @Override protected Pair<Boolean, String> executePowerShellCommands(List<String> commands) {
                try { return VeeamPowerShell.execute(commands, transport); }
                catch (Exception e) { throw new IllegalStateException(e); }
            }
        };
        ThirdPartyBackupManifest.Artifact artifact = new ThirdPartyBackupManifest.Artifact();
        artifact.backupUuid = "cbdd161d-2f89-4888-9691-6ef5ca2cd86b";
        artifact.path = "/mnt/backup-staging/ablestack-veeam/i-2-319-VM/2026.10.28.10.17.44.609/"
                + "root.98e97366-3548-4f6e-a03f-8482776f1987.raw";
        if (metadata) { artifact.path = Path.of(artifact.path).getParent().toString(); }
        ThirdPartyBackupManifest.Artifact accepted = client.backupVolumeArtifact("veeam-ablecube1", "192.168.1.21", artifact, metadata);
        assertEquals(SESSION, accepted.jobId);
        assertFalse(accepted.completed);
        assertEquals(List.of("COPY", "SET", "START"), Files.readAllLines(transport.effects));
        assertEquals(1, transport.invocations);
        transport.assertClean();
    }

    @Test
    public void legacyJobIsRecoveredWithoutCloningAnotherJob() throws Exception {
        LocalTransport transport = new LocalTransport();
        transport.setup = "function Get-VBRComputerBackupJob { [CmdletBinding()] param(); "
                + "[pscustomobject]@{Id='legacy';Name=$names[1]} }\n"
                + "function Get-VBRComputerBackupJobSession { [CmdletBinding()] param(); "
                + "[pscustomobject]@{Id='" + SESSION + "';JobId='legacy';State='Working'} }\n";
        AblestackVeeamSshClient client = new AblestackVeeamSshClient("test", "test", "test") {
            @Override protected Pair<Boolean, String> executePowerShellCommands(List<String> commands) {
                try { return VeeamPowerShell.execute(commands, transport); }
                catch (Exception e) { throw new IllegalStateException(e); }
            }
        };
        ThirdPartyBackupManifest.Artifact artifact = new ThirdPartyBackupManifest.Artifact();
        artifact.backupUuid = "79052427-e010-4dda-b30d-0565456ed4b2";
        artifact.path = "/mnt/staging/long-vm-name/root.raw";
        assertEquals(SESSION, client.recoverVolumeArtifact(artifact, false).jobId);
        assertFalse(Files.exists(transport.effects));
        transport.assertClean();
    }
}
