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
package org.apache.cloudstack.backup.commvault;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.cloudstack.backup.Backup;
import org.apache.cloudstack.backup.BackupVO;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

public class CommvaultChainRetentionTest {
    private final AblestackCommvaultClient client = mock(AblestackCommvaultClient.class);
    private final BackupDao backups = mock(BackupDao.class);
    private final BackupDetailsDao details = mock(BackupDetailsDao.class);
    private final Map<String, BackupVO> points = new LinkedHashMap<>();
    private final Map<String, Long> expirations = new HashMap<>();
    private final Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    private final long early = now.plusSeconds(86400).getEpochSecond();
    private final long later = early + 7 * 86400;
    private MockedStatic<GlobalLock> locks;
    private final GlobalLock lock = mock(GlobalLock.class);

    @Before public void setup() {
        locks = mockStatic(GlobalLock.class);
        locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
        when(lock.lock(1)).thenReturn(true);
        when(lock.lock(CommvaultChainRetention.ACTIVE_LOCK_WAIT_SECONDS)).thenReturn(true);
        when(backups.findByUuid(anyString())).thenAnswer(call -> points.get(call.getArgument(0)));
        when(client.artifactRetention(any(), anyString())).thenAnswer(call -> {
            ThirdPartyBackupManifest.Artifact artifact = call.getArgument(0);
            Long until = expirations.get(artifact.externalId);
            if (until == null) throw new CloudRuntimeException("Required artifact is absent");
            AblestackCommvaultClient.ArtifactRetention result = new AblestackCommvaultClient.ArtifactRetention();
            result.jobId = artifact.jobId; result.storagePolicyId = "4"; result.copyId = "3"; result.commcellId = "7";
            result.retainedUntil = until;
            return result;
        });
        doAnswer(call -> {
            AblestackCommvaultClient.ArtifactRetention copy = call.getArgument(0);
            expirations.put(copy.jobId, call.getArgument(1));
            return null;
        }).when(client).retainArtifact(any(), anyLong());
    }

    @After public void close() { locks.close(); }
    private CommvaultChainRetention at(Instant time) {
        return new CommvaultChainRetention(client, backups, details, Clock.fixed(time, ZoneOffset.UTC));
    }
    private void protect(Backup backup) { at(now).protect(backup, false, true); }
    private ThirdPartyBackupManifest manifest(Backup backup) {
        return ThirdPartyBackupManifest.fromJson(backup.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
    }
    private CommvaultChainRetention.State state(Backup backup) {
        return new Gson().fromJson(backup.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY), CommvaultChainRetention.State.class);
    }
    private BackupVO point(long id, BackupVO parent, long expiration) {
        BackupVO backup = new BackupVO();
        ReflectionTestUtils.setField(backup, "id", id);
        backup.setVmId(10L); backup.setZoneId(1L); backup.setStatus(Backup.Status.BackedUp);
        backup.setDetails(new HashMap<>());
        String path = "/mnt/staging/ablestack-commvault/i-2-10-VM/point-" + id;
        List<Backup.VolumeInfo> volumes = new ArrayList<>();
        for (int index = 0; index < 2; index++) {
            volumes.add(new Backup.VolumeInfo("volume-" + index, "disk-" + index + ".raw",
                    index == 0 ? Volume.Type.ROOT : Volume.Type.DATADISK, 100L << 30, (long) index, null, null, null));
        }
        ThirdPartyBackupManifest m = ThirdPartyBackupManifest.create("ablestack-commvault", backup.getUuid(), "i-2-10-VM", "point-" + id,
                parent == null ? "FULL" : "INCREMENTAL", "host", path, "RBD_DIFF", volumes,
                parent == null ? null : manifest(parent).toJson(), parent == null ? null : manifest(parent).getTimestamp());
        ThirdPartyBackupManifest.Artifact metadata = new ThirdPartyBackupManifest.Artifact();
        metadata.backupUuid = backup.getUuid(); metadata.path = path; m.setMetadata(metadata);
        int index = 0;
        for (ThirdPartyBackupManifest.Artifact artifact : m.getOwnedArtifacts()) {
            artifact.completed = true; artifact.sourceHost = "host";
            artifact.jobId = artifact.externalId = String.valueOf(id * 10 + index++);
            expirations.put(artifact.externalId, expiration);
        }
        m.setComplete(true);
        backup.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, m.toJson());
        points.put(backup.getUuid(), backup);
        return backup;
    }

    @Test public void fullAndIntermediateFilesAndMetadataOutliveTheLatestDependentPoint() {
        BackupVO full = point(1, null, early);
        BackupVO intermediate = point(2, full, early + 86400);
        BackupVO leaf = point(3, intermediate, later);
        protect(leaf);
        assertTrue(expirations.values().stream().allMatch(value -> value == later));
        assertEquals("COMPLETED", state(leaf).state);
        verify(client, times(6)).retainArtifact(any(), eq(later));
    }

    @Test public void independentFullDoesNotExtendAnyEarlierChain() {
        point(1, null, early);
        BackupVO full = point(2, null, later);
        protect(full);
        assertEquals(Long.valueOf(early), expirations.get("10"));
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void preparationOfANewFullDoesNotRequireOldExpiredFiles() {
        point(1, null, early);
        BackupVO full = point(2, null, later);
        ThirdPartyBackupManifest m = manifest(full);
        m.getOwnedArtifacts().forEach(a -> { a.completed = false; a.externalId = null; a.jobId = null; });
        m.setComplete(false); full.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, m.toJson());
        expirations.clear();
        at(now).protect(full, true, false);
        verifyNoInteractions(client);
    }

    @Test public void nativeDatesAreSavedBeforeTheFirstExternalMutation() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        doAnswer(call -> {
            assertEquals(3, state(full).copies.size());
            assertEquals(3, state(leaf).copies.size());
            assertTrue(state(full).copies.values().stream().allMatch(copy -> copy.original == early));
            AblestackCommvaultClient.ArtifactRetention copy = call.getArgument(0);
            expirations.put(copy.jobId, call.getArgument(1));
            return null;
        }).when(client).retainArtifact(any(), anyLong());
        protect(leaf);
    }

    @Test public void temporaryLeasesDoNotBecomeNativeDatesOrExtendOnEveryPoll() {
        BackupVO full = point(1, null, now.plusSeconds(300).getEpochSecond());
        at(now).protect(full, true, false);
        at(now.plusSeconds(60)).protect(full, false, true);
        at(now.plusSeconds(4000)).protect(full, false, true);
        assertTrue(state(full).copies.values().stream().allMatch(copy -> copy.original == now.plusSeconds(300).getEpochSecond()));
        assertTrue(expirations.values().stream().allMatch(value -> value == now.plusSeconds(1800).getEpochSecond()));
        verify(client, times(3)).retainArtifact(any(), anyLong());
    }

    @Test public void onlyAnActiveReaderRenewsTheLease() {
        BackupVO full = point(1, null, now.plusSeconds(300).getEpochSecond());
        at(now).protect(full, true, false);
        at(now.plusSeconds(1250)).protect(full, true, false);
        assertTrue(expirations.values().stream().allMatch(value -> value == now.plusSeconds(3050).getEpochSecond()));
        verify(client, times(6)).retainArtifact(any(), anyLong());
    }

    @Test public void acceptedButUnreflectedRetentionSurvivesRestartWithoutAnotherPost() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        doNothing().when(client).retainArtifact(any(), anyLong());
        assertThrows(CloudRuntimeException.class, () -> protect(leaf));
        assertTrue(state(full).copies.values().stream().anyMatch(copy -> copy.pending == later));
        assertThrows(CloudRuntimeException.class, () -> at(now.plusSeconds(60)).protect(leaf, false, true));
        verify(client).retainArtifact(any(), anyLong());
        expirations.replaceAll((key, value) -> later);
        protect(leaf);
        assertTrue(state(full).copies.values().stream().allMatch(copy -> copy.pending == 0));
        verify(client).retainArtifact(any(), anyLong());
    }

    @Test public void siblingCannotRepeatAnotherPointsUnconfirmedParentUpdate() {
        BackupVO full = point(1, null, early);
        BackupVO first = point(2, full, later);
        BackupVO sibling = point(3, full, later + 86400);
        doThrow(new CloudRuntimeException("Response lost")).when(client).retainArtifact(any(), anyLong());
        assertThrows(CloudRuntimeException.class, () -> protect(first));
        assertThrows(CloudRuntimeException.class, () -> protect(sibling));
        verify(client).retainArtifact(any(), anyLong());
    }

    @Test public void confirmedRejectionCanBeRetriedAfterPermissionIsFixed() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        doThrow(new AblestackCommvaultClient.RetentionRejected("Forbidden")).when(client).retainArtifact(any(), anyLong());
        assertThrows(CloudRuntimeException.class, () -> protect(leaf));
        assertTrue(state(full).copies.values().stream().allMatch(copy -> copy.pending == 0));
        doAnswer(call -> { expirations.put(((AblestackCommvaultClient.ArtifactRetention)call.getArgument(0)).jobId, call.getArgument(1)); return null; })
                .when(client).retainArtifact(any(), anyLong());
        protect(leaf);
        assertEquals("COMPLETED", state(leaf).state);
    }

    @Test public void unsupportedApiUsesPresenceMonitoringAndStillBlocksAnExpiredFull() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        doThrow(new AblestackCommvaultClient.RetentionUnsupported("HTTP 404")).when(client).retainArtifact(any(), anyLong());
        protect(leaf);
        assertEquals("MONITOR_ONLY", state(leaf).mode);
        assertEquals(Instant.ofEpochSecond(early).toString(), state(leaf).protectedUntil);
        protect(leaf);
        verify(client).retainArtifact(any(), anyLong());
        expirations.remove("10");
        assertThrows(CloudRuntimeException.class, () -> protect(leaf));
        assertEquals("WAITING", state(leaf).state);
    }

    @Test public void aMissingParentNeverTriggersAnExtensionOrAllowsRestore() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        expirations.remove("10");
        assertThrows(CloudRuntimeException.class, () -> protect(leaf));
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void anotherVmOrAnAlteredParentArtifactCannotBeRetained() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        full.setVmId(99L);
        assertThrows(CloudRuntimeException.class, () -> protect(leaf));
        full.setVmId(10L);
        ThirdPartyBackupManifest m = manifest(leaf);
        m.getRequiredArtifacts().get(0).path += ".other";
        leaf.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, m.toJson());
        assertThrows(CloudRuntimeException.class, () -> protect(leaf));
        verifyNoInteractions(client);
    }

    @Test public void copyIdentityChangeCannotExtendAnotherStorageCopy() {
        BackupVO full = point(1, null, early);
        protect(full);
        CommvaultChainRetention.State state = state(full);
        state.copies.get("10").copyId = "88";
        full.getDetails().put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY, new Gson().toJson(state));
        assertThrows(CloudRuntimeException.class, () -> protect(full));
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void concurrentProtectionDoesNotReadOrWriteTheExternalCatalog() {
        BackupVO full = point(1, null, early);
        when(lock.lock(1)).thenReturn(false);
        assertThrows(CloudRuntimeException.class, () -> protect(full));
        verifyNoInteractions(client);
        verify(lock, never()).unlock();
        verify(lock).releaseRef();
    }

    @Test public void activeRestoreWaitsForCatalogReconciliationBeforeCheckingArtifacts() {
        BackupVO full = point(1, null, early);
        when(lock.lock(1)).thenReturn(false);
        at(now).protectAvailable(full, true, true);
        assertEquals("COMPLETED", state(full).state);
        verify(lock).lock(CommvaultChainRetention.ACTIVE_LOCK_WAIT_SECONDS);
        verify(lock, never()).lock(1);
        verify(client, times(3)).artifactRetention(any(), anyString());
        verify(lock).unlock();
        verify(lock).releaseRef();
    }

    @Test public void activeRestoreStillFailsClosedIfReconciliationDoesNotFinish() {
        BackupVO full = point(1, null, early);
        when(lock.lock(CommvaultChainRetention.ACTIVE_LOCK_WAIT_SECONDS)).thenReturn(false);
        assertThrows(CloudRuntimeException.class, () -> at(now).protectAvailable(full, true, true));
        verifyNoInteractions(client);
        verify(backups, never()).loadDetails(any(BackupVO.class));
        verify(lock, never()).unlock();
        verify(lock).releaseRef();
    }
    @Test public void expiredButPresentPointCannotBeExtendedByStartingARestore() {
        BackupVO full = point(1, null, now.minusSeconds(60).getEpochSecond());
        assertThrows(CloudRuntimeException.class, () -> at(now).protect(full, true, true));
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void expirationUsesTheVerifiedDateIncludingAnEarlierChainExtension() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        protect(leaf);
        protect(full);
        assertEquals(later, state(full).ownedUntil);
        assertEquals(later, state(leaf).ownedUntil);
    }

    @Test public void anExpiredNativeDateDoesNotInvalidateAStillProtectedParent() {
        BackupVO full = point(1, null, now.minusSeconds(60).getEpochSecond());
        BackupVO leaf = point(2, full, later);
        protect(leaf);
        at(now).protect(full, true, true);
        assertEquals(later, state(full).ownedUntil);
    }

    @Test public void anUnstartedIncrementalCannotResurrectAnExpiredParent() {
        BackupVO full = point(1, null, now.minusSeconds(60).getEpochSecond());
        BackupVO child = point(2, full, later);
        ThirdPartyBackupManifest pending = manifest(child);
        pending.getOwnedArtifacts().forEach(a -> { a.completed = false; a.externalId = null; a.jobId = null; });
        pending.setComplete(false);
        child.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, pending.toJson());
        assertThrows(CloudRuntimeException.class, () -> at(now).protect(child, true, false));
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void expirationCannotBeOverwrittenByAnotherProtectionPass() {
        BackupVO full = point(1, null, early);
        protect(full);
        CommvaultChainRetention.State receipt = state(full);
        receipt.expired = true;
        full.getDetails().put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY, new Gson().toJson(receipt));
        clearInvocations(client, details);
        assertThrows(CloudRuntimeException.class, () -> protect(full));
        verifyNoInteractions(client, details);
        assertTrue(CommvaultChainRetention.isExpired(full));
    }

    @Test public void chainProtectionPreservesExistingManifestSerialization() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        String originalFull = full.getDetail(ThirdPartyBackupManifest.DETAIL_KEY);
        String originalLeaf = leaf.getDetail(ThirdPartyBackupManifest.DETAIL_KEY);
        protect(leaf);
        assertEquals(originalFull, full.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        assertEquals(originalLeaf, leaf.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        verify(details, never()).addDetail(anyLong(), eq(ThirdPartyBackupManifest.DETAIL_KEY), anyString(), anyBoolean());
    }

    @Test public void otherProviderManifestsAreNeverQueriedOrModified() {
        for (String provider : List.of("ablestack-veeam", "ablestack-netbackup")) {
            BackupVO full = point(1, null, early);
            String json = full.getDetail(ThirdPartyBackupManifest.DETAIL_KEY).replace("ablestack-commvault", provider);
            full.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, json);
            assertThrows(CloudRuntimeException.class, () -> protect(full));
            assertEquals(json, full.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
        }
        verifyNoInteractions(client, details);
    }

    @Test public void externallyShortenedAndExpiredRetentionIsNotExtendedBackToTheOldReceipt() {
        BackupVO full = point(1, null, early);
        BackupVO leaf = point(2, full, later);
        protect(leaf);
        expirations.replaceAll((key, value) -> now.minusSeconds(60).getEpochSecond());
        clearInvocations(client);
        protect(leaf);
        assertEquals("COMPLETED", state(leaf).state);
        assertTrue(state(leaf).ownedUntil < now.getEpochSecond());
        verify(client, never()).retainArtifact(any(), anyLong());
        assertThrows(CloudRuntimeException.class, () -> at(now).protect(leaf, true, true));
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void externalExpiryIsHonoredEvenWhenMoldNeverExtendedTheJob() {
        BackupVO full = point(1, null, early);
        protect(full);
        expirations.replaceAll((key, value) -> now.minusSeconds(60).getEpochSecond());
        protect(full);
        assertEquals("COMPLETED", state(full).state);
        assertTrue(state(full).ownedUntil < now.getEpochSecond());
        verify(client, never()).retainArtifact(any(), anyLong());
    }

    @Test public void extensionFailureIsAWarningWhileTheWholeChainIsStillAvailable() {
        BackupVO full=point(1,null,early), child=point(2,full,later);
        doThrow(new CloudRuntimeException("HTTP 500")).when(client).retainArtifact(any(),anyLong());
        at(now).protectAvailable(child,false,true);
        assertEquals("WARNING",state(child).state);
        assertTrue(state(child).reason.contains("HTTP 500"));
        assertEquals(Instant.ofEpochSecond(early).toString(),state(child).protectedUntil);
        assertFalse(state(child).leaseActive);
        verify(client).retainArtifact(any(),anyLong());
        at(now.plusSeconds(30)).protectAvailable(child,false,true);
        verify(client).retainArtifact(any(),anyLong());
        at(now.plusSeconds(301)).protectAvailable(child,false,true);
        verify(client,times(2)).retainArtifact(any(),anyLong());
    }

    @Test public void aLaterSynchronizationObservesAnAcceptedExtensionBeforeResubmitting() {
        BackupVO full=point(1,null,early), child=point(2,full,later);
        doThrow(new CloudRuntimeException("Response lost")).when(client).retainArtifact(any(),anyLong());
        at(now).protectAvailable(child,false,true);
        expirations.replaceAll((key,value)->later);
        at(now.plusSeconds(301)).protectAvailable(child,false,true);
        assertEquals("COMPLETED",state(child).state);
        verify(client).retainArtifact(any(),anyLong());
    }

    @Test public void anExpiredDependencyCannotBeResurrectedByBestEffortRetention() {
        BackupVO full=point(1,null,now.minusSeconds(1).getEpochSecond()), child=point(2,full,later);
        at(now).protectAvailable(child,false,true);
        assertTrue(CommvaultChainRetention.isExpired(child));
        assertEquals("EXPIRED",state(child).state);
        assertThrows(CloudRuntimeException.class,()->at(now).protectAvailable(child,true,true));
        verify(client,never()).retainArtifact(any(),anyLong());
    }

    @Test public void failedQueriesAreNotTreatedAsAvailableRecoveryPoints() {
        BackupVO full=point(1,null,early), child=point(2,full,later);
        expirations.remove("10");
        assertThrows(CloudRuntimeException.class,()->at(now).protectAvailable(child,false,true));
        assertEquals("WAITING",state(child).state);
        verify(client,never()).retainArtifact(any(),anyLong());
    }

    @Test public void anExpiredCompletedTransferCannotBeFinalizedAsABackedUpWarning() {
        BackupVO full=point(1,null,now.minusSeconds(60).getEpochSecond());
        full.setStatus(Backup.Status.BackingUp);
        assertThrows(CloudRuntimeException.class,()->at(now).protectAvailable(full,false,true));
        verify(client,never()).retainArtifact(any(),anyLong());
    }

    @Test public void expiryWhileAnExtensionFailsDoesNotBecomeAnAvailableWarning() {
        BackupVO full=point(1,null,early), child=point(2,full,later);
        doAnswer(call->{expirations.replaceAll((key,value)->now.minusSeconds(1).getEpochSecond());throw new CloudRuntimeException("HTTP 500");})
                .when(client).retainArtifact(any(),anyLong());
        assertThrows(CloudRuntimeException.class,()->at(now).protectAvailable(child,false,true));
        assertEquals("WAITING",state(child).state);
    }

    @Test public void committingMetadataDoesNotRepeatTheSameBackupsFailedExtension() {
        BackupVO full=point(1,null,early), child=point(2,full,later);
        ThirdPartyBackupManifest pending=manifest(child);
        String metadataId=pending.getMetadata().externalId;
        pending.getMetadata().completed=false;pending.getMetadata().externalId=null;pending.setComplete(false);
        child.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY,pending.toJson());
        doThrow(new CloudRuntimeException("HTTP 500")).when(client).retainArtifact(any(),anyLong());
        at(now).protectAvailable(child,true,false);
        pending.getMetadata().completed=true;pending.getMetadata().externalId=metadataId;pending.setComplete(true);
        expirations.put(metadataId,later+60);
        child.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY,pending.toJson());
        at(now.plusSeconds(30)).protectAvailable(child,false,true);
        assertEquals("WARNING",state(child).state);
        verify(client).retainArtifact(any(),anyLong());
    }

}
