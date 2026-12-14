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

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.cloudstack.backup.commvault.AblestackCommvaultClient;
import org.apache.cloudstack.backup.commvault.CommvaultChainRetention;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;
import com.cloud.storage.Volume;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AblestackCommvaultExpirationTest {
    private final AblestackCommvaultClient client = mock(AblestackCommvaultClient.class);
    private final BackupDao backups = mock(BackupDao.class);
    private final BackupDetailsDao details = mock(BackupDetailsDao.class);
    private final ThirdPartyBackupVolumeService volumes = mock(ThirdPartyBackupVolumeService.class);
    private final AblestackCommvaultBackupProvider provider = new AblestackCommvaultBackupProvider();
    private final BackupVO backup = new BackupVO();
    private final Map<String, Long> dates = new LinkedHashMap<>();
    private final long expired = Instant.now().minusSeconds(120).getEpochSecond();
    private final long future = Instant.now().plusSeconds(86400).getEpochSecond();
    private final AtomicBoolean lifecycleHeld = new AtomicBoolean();
    private final AtomicBoolean retentionHeld = new AtomicBoolean();
    private final GlobalLock lock = mock(GlobalLock.class);
    private MockedStatic<GlobalLock> locks;
    private ThirdPartyBackupManifest manifest;
    private String originalManifest;

    @Before public void setup() {
        locks = mockStatic(GlobalLock.class);
        locks.when(() -> GlobalLock.getInternLock("backup.commvault.retention.20")).thenReturn(lock);
        when(lock.lock(1)).thenAnswer(call -> { retentionHeld.set(true);return true; });
        doAnswer(call -> {retentionHeld.set(false);return null;}).when(lock).unlock();
        ReflectionTestUtils.setField(provider, "backupDao", backups);
        ReflectionTestUtils.setField(provider, "backupDetailsDao", details);
        ReflectionTestUtils.setField(provider, "thirdPartyBackupVolumeService", volumes);
        ReflectionTestUtils.setField(backup, "id", 10L);
        backup.setVmId(20L);backup.setZoneId(1L);backup.setStatus(Backup.Status.BackedUp);
        backup.setDetails(new HashMap<>());
        Backup.VolumeInfo root = new Backup.VolumeInfo("root", "root.raw", Volume.Type.ROOT, 1024L, 0L, null, null, null);
        manifest = ThirdPartyBackupManifest.create("ablestack-commvault", backup.getUuid(), "i-2-20-VM", "point", "FULL", "host", "/staging/point", "RBD_DIFF", List.of(root), null, null);
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.backupUuid=backup.getUuid();metadata.path="/staging/point/metadata";manifest.setMetadata(metadata);
        int id=100;
        for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
            artifact.jobId=artifact.externalId=String.valueOf(id++);artifact.completed=true;artifact.sourceHost="host";
            dates.put(artifact.externalId, expired);
        }
        manifest.setComplete(true);manifest.validate(true);
        originalManifest=manifest.toJson();
        backup.getDetails().put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY,originalManifest);
        when(backups.findById(10L)).thenReturn(backup);
        when(backups.listByVmId(null,20L)).thenReturn(List.of(backup));
        when(backups.createForUpdate(10L)).thenAnswer(call -> new BackupVO());
        when(backups.update(eq(10L),any(BackupVO.class))).thenReturn(true);
        when(volumes.acquireLifecycle(20L)).thenAnswer(call -> {
            assertFalse(lifecycleHeld.getAndSet(true));
            return (ThirdPartyBackupVolumeService.Lease)() -> lifecycleHeld.set(false);
        });
        when(client.artifactRetention(any(),eq("i-2-20-VM"))).thenAnswer(call -> snapshot(call.getArgument(0)));
        when(client.deleteVolumeArtifact(any(),eq("i-2-20-VM"))).thenReturn(true);
        when(volumes.deleteOwnedArtifacts(eq(backup),any())).thenAnswer(call -> {
            assertTrue(lifecycleHeld.get());assertTrue(retentionHeld.get());
            ThirdPartyBackupVolumeService.ArtifactCleanup cleanup=call.getArgument(1);
            for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
                if (!cleanup.delete(artifact,artifact==manifest.getMetadata(),null,false).completed) return false;
            }
            return true;
        });
        doAnswer(call -> {
            assertFalse(lifecycleHeld.get());assertFalse(retentionHeld.get());return null;
        }).when(volumes).removeDeletedBackup(backup);
        receipt(expired);
    }
    @After public void close() {locks.close();}
    private AblestackCommvaultClient.ArtifactRetention snapshot(ThirdPartyBackupManifest.Artifact artifact) {
        AblestackCommvaultClient.ArtifactRetention value=new AblestackCommvaultClient.ArtifactRetention();
        value.jobId=artifact.jobId;value.storagePolicyId="4";value.copyId="3";value.commcellId="2";
        value.retainedUntil=dates.get(artifact.externalId);return value;
    }
    private void receipt(long until) {
        CommvaultChainRetention.State state=new CommvaultChainRetention.State();
        state.backupUuid=backup.getUuid();state.state="COMPLETED";state.ownedUntil=until;
        state.checkedAt=System.currentTimeMillis();state.checkedManifest=DigestUtils.sha256Hex(originalManifest+":false:true");
        for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
            CommvaultChainRetention.Copy copy=new CommvaultChainRetention.Copy();
            copy.jobId=artifact.jobId;copy.path=artifact.path;copy.sourceHost=artifact.sourceHost;
            copy.policyId="4";copy.copyId="3";copy.commcellId="2";copy.original=until;
            state.copies.put(artifact.externalId,copy);
        }
        backup.getDetails().put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY,new Gson().toJson(state));
    }
    private void expire() {
        ReflectionTestUtils.invokeMethod(provider,"expireVolumeBackup",backup,client,
                (ThirdPartyBackupVolumeService.ArtifactInventory)artifact -> true);
    }
    private void assertUnchangedManifest() {
        assertEquals(originalManifest,backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        verify(details,never()).addDetail(anyLong(),eq(ThirdPartyBackupManifest.DETAIL_KEY),anyString(),anyBoolean());
    }

    @Test public void expiryErasesCatalogPathsWithoutWaitingForDataAgingAndThenRemovesTheMoldPoint() {
        expire();
        assertEquals(Backup.Status.Expired,backup.getStatus());
        assertTrue(CommvaultChainRetention.isExpired(backup));
        verify(client,times(2)).deleteVolumeArtifact(any(),eq("i-2-20-VM"));
        verify(volumes).removeDeletedBackup(backup);
        assertUnchangedManifest();
    }
    @Test public void futureOrUnconfirmedProofCannotStartDeletion() {
        receipt(future);expire();
        receipt(expired);
        CommvaultChainRetention.State state=new Gson().fromJson(backup.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY),CommvaultChainRetention.State.class);
        state.checkedManifest="another manifest";
        backup.getDetails().put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY,new Gson().toJson(state));expire();
        verify(volumes,never()).deleteOwnedArtifacts(any(),any());
        verify(client,never()).deleteVolumeArtifact(any(),anyString());
        assertEquals(Backup.Status.BackedUp,backup.getStatus());
    }
    @Test public void anExternalExtensionBeforeExpirationKeepsThePointAvailable() {
        dates.replaceAll((key,value)->future);expire();
        assertEquals(Backup.Status.BackedUp,backup.getStatus());assertFalse(CommvaultChainRetention.isExpired(backup));
        verify(volumes,never()).deleteOwnedArtifacts(any(),any());
    }
    @Test public void futureMetadataDefersEveryEraseAndTheSavedExpiryResumesWithoutASecondProtectionPass() {
        dates.put(manifest.getMetadata().externalId,future);expire();
        assertEquals(Backup.Status.Expired,backup.getStatus());assertTrue(CommvaultChainRetention.isExpired(backup));
        verify(client,never()).deleteVolumeArtifact(any(),anyString());
        dates.replaceAll((key,value)->expired);expire();
        verify(client,times(2)).deleteVolumeArtifact(any(),anyString());
        verify(volumes).removeDeletedBackup(backup);assertUnchangedManifest();
    }
    @Test public void queryFailureOrChangedCopyCannotExpireThePoint() {
        when(client.artifactRetention(any(),anyString())).thenThrow(new CloudRuntimeException("Query unavailable"));expire();
        assertFalse(CommvaultChainRetention.isExpired(backup));
        doAnswer(call->{
            AblestackCommvaultClient.ArtifactRetention result=snapshot(call.getArgument(0));result.copyId="88";return result;
        }).when(client).artifactRetention(any(),anyString());expire();
        assertFalse(CommvaultChainRetention.isExpired(backup));
        verify(volumes,never()).deleteOwnedArtifacts(any(),any());
    }
    @Test public void theSharedDeletionGuardMustAcceptDependenciesBeforeAnyCatalogErase() {
        when(volumes.deleteOwnedArtifacts(any(),any())).thenThrow(new CloudRuntimeException("A dependent incremental still requires this Full"));
        expire();
        assertTrue(CommvaultChainRetention.isExpired(backup));
        verify(client,never()).deleteVolumeArtifact(any(),anyString());
        verify(volumes,never()).removeDeletedBackup(any());assertUnchangedManifest();
    }
    @Test public void anExtensionAfterThePreflightStopsTheFirstErase() {
        AtomicInteger calls=new AtomicInteger();
        when(client.artifactRetention(any(),anyString())).thenAnswer(call->{
            AblestackCommvaultClient.ArtifactRetention result=snapshot(call.getArgument(0));
            if(calls.incrementAndGet()>manifest.getOwnedArtifacts().size()) result.retainedUntil=future;
            return result;
        });expire();
        verify(client,never()).deleteVolumeArtifact(any(),anyString());
        verify(volumes,never()).removeDeletedBackup(any());
    }
    @Test public void currentOrOtherRestoreReadersDeferExpiration() {
        backup.getDetails().put(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL,"RUNNING");expire();
        backup.getDetails().remove(AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL);
        BackupVO other=new BackupVO();other.setVmId(20L);other.setStatus(Backup.Status.Restoring);other.setDetails(new HashMap<>());
        when(backups.listByVmId(null,20L)).thenReturn(List.of(backup,other));expire();
        assertEquals(Backup.Status.BackedUp,backup.getStatus());
        verify(volumes,never()).deleteOwnedArtifacts(any(),any());
    }
    @Test public void concurrentRetentionRenewalPreventsExpiration() {
        when(lock.lock(1)).thenReturn(false);expire();
        verify(client,never()).artifactRetention(any(),anyString());
        verify(volumes,never()).deleteOwnedArtifacts(any(),any());
        assertFalse(lifecycleHeld.get());
    }
    @Test public void expiredStatusCannotBeUsedToRestoreEvenWhenTheFilesStillExist() {
        expire();
        backup.setStatus(Backup.Status.BackedUp); // Simulate an older status snapshot.
        assertThrows(CloudRuntimeException.class,()->ReflectionTestUtils.invokeMethod(provider,"validateRestoreChainIntegrity",backup));
        assertUnchangedManifest();
    }
}
