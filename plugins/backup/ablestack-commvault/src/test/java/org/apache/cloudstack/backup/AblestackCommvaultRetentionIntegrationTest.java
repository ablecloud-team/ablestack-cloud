// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

package org.apache.cloudstack.backup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.apache.cloudstack.backup.commvault.AblestackCommvaultClient;
import org.apache.cloudstack.backup.commvault.CommvaultChainRetention;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import com.cloud.host.Host;
import com.cloud.storage.Volume;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.VirtualMachine;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class AblestackCommvaultRetentionIntegrationTest {
    private final List<String> calls = new ArrayList<>();
    private final AblestackCommvaultClient client = mock(AblestackCommvaultClient.class);
    private boolean reject;
    private boolean busy;
    private boolean unavailable;
    private final AblestackCommvaultBackupProvider provider = new AblestackCommvaultBackupProvider() {
        @Override protected void protectVolumeRetention(Backup backup, boolean active, boolean complete) {
            calls.add(active + ":" + complete);
            if (busy) throw new CommvaultChainRetention.Busy();
            if (unavailable) throw new CloudRuntimeException("Retention check is unconfirmed",
                    new AblestackCommvaultClient.CatalogUnavailable("Catalog timed out", new java.net.SocketTimeoutException()));
            if (reject) throw new CloudRuntimeException("Required Full is absent");
        }
        @Override AblestackCommvaultClient getOrCreateClient(Long zoneId, ClientSettings settings) { return client; }
    };
    private BackupVO backup() {
        BackupVO result = new BackupVO();result.setZoneId(1L);result.setDetails(new HashMap<>());
        Backup.VolumeInfo disk = new Backup.VolumeInfo("root", "root.raw", Volume.Type.ROOT, 1024L, 0L, null, null, null);
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.create("ablestack-commvault", result.getUuid(), "i-2-1-VM",
                "point", "FULL", "host", "/staging/point", "RBD_DIFF", List.of(disk), null, null);
        result.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
        return result;
    }
    @Test public void backupProtectionRunsBeforeSourceWorkAtCommitAndBeforeSuccess() {
        BackupVO backup = backup();
        ThirdPartyBackupVolumeService.Transfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeTransfer",
                mock(VirtualMachine.class), backup, mock(Host.class));
        transfer.beforeSourceStart(backup);transfer.protectActiveBackup(backup);transfer.committed(backup, null, false);
        assertTrue(transfer.prepareStagingRelease(backup));
        transfer.completed(backup);
        assertEquals(List.of("true:false", "true:false", "true:false", "false:true"), calls);
    }
    @Test public void missingFullBlocksANewExternalRestoreBeforeAnySubmission() {
        reject = true;
        ThirdPartyBackupVolumeService.RestoreTransfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeRestoreTransfer", backup(), mock(Host.class));
        ThirdPartyBackupSubmissionException error = assertThrows(ThirdPartyBackupSubmissionException.class,
                () -> transfer.restore(new ThirdPartyBackupRestore.Request(), new ThirdPartyBackupRestore.Result()));
        assertTrue(error.getMessage().contains("preflight failed"));
        verifyNoInteractions(client);
    }
    @Test public void aSubmittedRestoreRemainsPollableWhenRetentionCannotBeVerified() {
        reject = true;
        Host host = mock(Host.class);when(host.getName()).thenReturn("host");
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        ThirdPartyBackupRestore.Result saved = new ThirdPartyBackupRestore.Result("123", false);
        when(client.restoreVolumeArtifact(request, "host", saved)).thenReturn(saved);
        ThirdPartyBackupVolumeService.RestoreTransfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeRestoreTransfer", backup(), host);
        assertSame(saved, transfer.restore(request, saved));
        assertSame(saved, transfer.restore(request, saved));
        assertTrue(calls.isEmpty());
        verify(client, times(2)).restoreVolumeArtifact(request, "host", saved);
    }

    @Test public void anUnknownSubmittedRestoreRemainsRecoverableWhenRetentionIsBusy() {
        busy = true;
        Host host = mock(Host.class);when(host.getName()).thenReturn("host");
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        ThirdPartyBackupRestore.Result saved = new ThirdPartyBackupRestore.Result();
        saved.recoveryOnly = true;
        when(client.restoreVolumeArtifact(request, "host", saved)).thenReturn(saved);
        ThirdPartyBackupVolumeService.RestoreTransfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeRestoreTransfer", backup(), host);
        assertSame(saved, transfer.restore(request, saved));
        assertTrue(calls.isEmpty());
        verify(client).restoreVolumeArtifact(request, "host", saved);
    }

    @Test public void aNewRestoreProtectsRetentionBeforePosting() {
        Host host = mock(Host.class);when(host.getName()).thenReturn("host");
        ThirdPartyBackupRestore.Request request = new ThirdPartyBackupRestore.Request();
        ThirdPartyBackupRestore.Result saved = new ThirdPartyBackupRestore.Result();
        when(client.restoreVolumeArtifact(request, "host", saved)).thenAnswer(invocation -> {
            assertEquals(List.of("true:true"), calls);
            return saved;
        });
        ThirdPartyBackupVolumeService.RestoreTransfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeRestoreTransfer", backup(), host);
        assertSame(saved, transfer.restore(request, saved));
        verify(client).restoreVolumeArtifact(request, "host", saved);
    }

    @Test public void retentionLockContentionWaitsBeforeSubmittingANewRestore() {
        busy = true;
        ThirdPartyBackupVolumeService.RestoreTransfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeRestoreTransfer", backup(), mock(Host.class));
        assertThrows(ThirdPartyBackupTransferBusyException.class,
                () -> transfer.restore(new ThirdPartyBackupRestore.Request(), new ThirdPartyBackupRestore.Result()));
        verifyNoInteractions(client);
    }

    @Test public void admissionQueuesRetentionContentionBeforeTheWorkerChecksAgain() {
        busy = true;
        provider.preflightRestoreRetention(backup());
        assertEquals(List.of("true:true"), calls);
        verifyNoInteractions(client);
    }

    @Test public void admissionQueuesNestedCatalogTransportFailure() {
        unavailable = true;
        provider.preflightRestoreRetention(backup());
        assertEquals(List.of("true:true"), calls);
        verifyNoInteractions(client);
    }

    @Test public void admissionStillRejectsConfirmedRetentionFailures() {
        reject = true;
        assertThrows(CloudRuntimeException.class, () -> provider.preflightRestoreRetention(backup()));
        verifyNoInteractions(client);
    }

    @Test public void catalogTransportFailureWaitsWithoutPostingAnyRestore() {
        unavailable = true;
        ThirdPartyBackupVolumeService.RestoreTransfer transfer = ReflectionTestUtils.invokeMethod(provider, "volumeRestoreTransfer", backup(), mock(Host.class));
        assertThrows(ThirdPartyBackupTransferBusyException.class,
                () -> transfer.restore(new ThirdPartyBackupRestore.Request(), new ThirdPartyBackupRestore.Result()));
        verifyNoInteractions(client);
    }
}
