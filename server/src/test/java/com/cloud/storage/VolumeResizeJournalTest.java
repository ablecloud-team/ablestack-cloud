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
package com.cloud.storage;

import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.cloud.storage.VolumeResizeJournal.Entry;
import com.cloud.storage.VolumeResizeJournal.Phase;
import com.cloud.storage.VolumeResizeJournal.Recovery;
import com.cloud.upgrade.dao.EuropaVmStorageOperationUpgrade;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class VolumeResizeJournalTest {
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
    private final UUID id = UUID.randomUUID();
    private final VolumeResizeJournal journal = new VolumeResizeJournal(this::open);
    private Connection db;
    private VolumeAllocationResizePlan plan;

    private Connection open() throws SQLException {
        Connection connection = DriverManager.getConnection(url);
        connection.setSchema("cloud");
        return connection;
    }

    @Before
    public void setup() throws Exception {
        db = DriverManager.getConnection(url);
        db.createStatement().execute("CREATE SCHEMA cloud");
        db.setSchema("cloud");
        EuropaVmStorageOperationUpgrade.addVolumeResizeOperations(db);
        EuropaVmStorageOperationUpgrade.addVolumeResizeOperations(db);
        db.createStatement().execute("CREATE TABLE usage_test(bytes BIGINT)");
        db.createStatement().execute("INSERT INTO usage_test VALUES(100)");
        Volume volume = mock(Volume.class);
        when(volume.getId()).thenReturn(2L);
        when(volume.getPoolId()).thenReturn(3L);
        when(volume.getSize()).thenReturn(100L);
        when(volume.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        plan = new VolumeAllocationResizePlan(volume, VolumeAllocationPolicy.evidence(
                VolumeAllocationPolicy.request("off", "raw", null), "RBD", "create", "rbd-thin",
                0L, Instant.now(), "test"), 4L, 200L, "RBD");
    }

    @After
    public void close() throws SQLException {
        db.close();
    }

    private Entry start() throws SQLException {
        return journal.reserve(id, plan, "image", "{}");
    }

    private long usage() throws SQLException {
        try (var rows = db.createStatement().executeQuery("SELECT bytes FROM usage_test")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    @Test
    public void duplicateRequestsHaveOneDispatcher() throws Exception {
        var threads = Executors.newFixedThreadPool(2);
        try {
            var a = threads.submit(this::start);
            var b = threads.submit(() -> journal.reserve(UUID.randomUUID(), plan, "image", "{}"));
            Entry first = a.get();
            Entry second = b.get();
            assertEquals(first.id, second.id);
            assertThrows(SQLException.class, () -> journal.reserve(UUID.randomUUID(), plan, "other", "{}"));
            journal.dispatch(first);
            assertThrows(SQLException.class, () -> journal.dispatch(second));
            assertEquals(1L, journal.active(2).attempt);
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    public void restartCannotReplayAnAmbiguousPhysicalWrite() throws Exception {
        Entry reserved = start();
        VolumeResizeJournal restarted = new VolumeResizeJournal(this::open);
        assertEquals(Recovery.REVALIDATE, restarted.pending(0, 10).get(0).reconcile(3, "image", 100, true));
        Entry sent = journal.dispatch(reserved);
        Entry uncertain = restarted.uncertain(restarted.active(2), null, "TIMEOUT");
        assertEquals(Recovery.MANUAL, uncertain.reconcile(3, "image", 100, true));
        assertEquals(Recovery.MANUAL, uncertain.reconcile(3, "image", 150, true));
        assertEquals(Recovery.MANUAL, uncertain.reconcile(3, "image", 200, false));
        assertEquals(Recovery.MANUAL, uncertain.reconcile(3, "different", 200, true));
        assertEquals(Recovery.VERIFY_ONLY, uncertain.reconcile(3, "image", 200, true));
        assertThrows(IllegalStateException.class, () -> restarted.dispatch(uncertain));
        assertThrows(SQLException.class, () -> journal.verifyOnly(sent, 3, "image", 200));
        assertEquals(Phase.RECOVERY, restarted.verifyOnly(uncertain, 3, "image", 150).phase);
        assertEquals(100L, usage());
    }

    @Test
    public void commitsUsageOnceEvenAfterRestartAndLostResponse() throws Exception {
        Entry pending = journal.verifyOnly(journal.dispatch(start()), 3, "image", 200);
        assertThrows(IllegalArgumentException.class, () -> journal.verified(pending, ""));
        Entry checked = journal.verified(pending, "{\"verified\":true}");
        VolumeResizeJournal.Accounting apply = (tx, op) -> tx.createStatement().executeUpdate("UPDATE usage_test SET bytes=bytes+100");
        assertThrows(SQLException.class, () -> journal.account(checked, (tx, op) -> {
            apply.apply(tx, op);
            throw new SQLException("simulated crash before commit");
        }));
        assertEquals(100L, usage());
        var restarted = new VolumeResizeJournal(this::open);
        assertEquals(Recovery.ACCOUNT_ONLY, restarted.active(2).reconcile(3, "image", 200, true));
        Entry accounted = restarted.account(checked, apply);
        assertThrows(SQLException.class, () -> journal.account(checked, apply));
        assertEquals(200L, usage());
        assertThrows(SQLException.class, () -> restarted.complete(accounted, (tx, op) -> {
            throw new SQLException("offering unavailable");
        }));
        assertEquals(Recovery.APPLY_QOS, journal.active(2).reconcile(3, "image", 200, true));
        journal.complete(accounted, (tx, op) -> assertEquals(200L, op.target));
        assertNull(journal.active(2));
        assertEquals(Phase.COMPLETED, start().phase);
        assertEquals(200L, usage());
    }

    @Test
    public void cancellationOnlyReleasesUndispatchedWork() throws Exception {
        Entry pending = start();
        journal.cancelBeforeDispatch(pending, "STALE_PLAN");
        assertNull(journal.active(2));
        assertThrows(SQLException.class, () -> journal.dispatch(pending));
        Entry dispatched = journal.dispatch(journal.reserve(UUID.randomUUID(), plan, "image", "{}"));
        assertThrows(IllegalStateException.class, () -> journal.cancelBeforeDispatch(dispatched, "TIMEOUT"));
        assertEquals(Phase.DISPATCHED, journal.active(2).phase);
    }

    @Test
    public void interruptedExpansionPreservesOriginalAndGuestWritesOnRecheck() throws Exception {
        var file = Files.createTempFile("resize-journal", ".raw");
        var digest = MessageDigest.getInstance("SHA-256");
        try (var image = new RandomAccessFile(file.toFile(), "rw")) {
            image.setLength(100);
            image.seek(97);
            image.write(new byte[]{1, 2, 3});
            byte[] before = digest.digest(Files.readAllBytes(file));
            Entry dispatched = journal.dispatch(start());
            image.setLength(200);
            image.seek(100);
            image.write(new byte[]{4, 5, 6});
            byte[] after = digest.digest(Files.readAllBytes(file));
            VolumeResizeJournal restarted = new VolumeResizeJournal(this::open);
            Entry saved = restarted.active(2);
            assertEquals(Recovery.VERIFY_ONLY, saved.reconcile(3, "image", image.length(), true));
            Entry recheck = restarted.verifyOnly(saved, 3, "image", image.length());
            assertThrows(SQLException.class, () -> journal.uncertain(dispatched, null, "LATE"));
            assertThrows(IllegalStateException.class, () -> restarted.dispatch(recheck));
            assertArrayEquals(before, digest.digest(java.util.Arrays.copyOf(Files.readAllBytes(file), 100)));
            assertArrayEquals(after, digest.digest(Files.readAllBytes(file)));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void recoverySkipsLiveOwnersAndOnlyProbesTheOriginalImage() throws Exception {
        Entry sent = journal.dispatch(start());
        var jobs = mock(org.apache.cloudstack.framework.jobs.dao.AsyncJobDao.class);
        var job = mock(org.apache.cloudstack.framework.jobs.impl.AsyncJobVO.class);
        when(jobs.findByUuid(sent.id.toString())).thenReturn(job);
        when(job.getStatus()).thenReturn(org.apache.cloudstack.jobs.JobInfo.Status.IN_PROGRESS,
                org.apache.cloudstack.jobs.JobInfo.Status.FAILED);
        var volumes = mock(com.cloud.storage.dao.VolumeDao.class);
        var volume = mock(VolumeVO.class);
        when(volumes.findById(2L)).thenReturn(volume);
        when(volume.getPoolId()).thenReturn(3L);
        when(volume.getPath()).thenReturn("disk");
        var pools = mock(org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao.class);
        var pool = mock(org.apache.cloudstack.storage.datastore.db.StoragePoolVO.class);
        when(pools.findById(3L)).thenReturn(pool);
        when(pool.getPoolType()).thenReturn(Storage.StoragePoolType.RBD);
        var links = mock(com.cloud.storage.dao.StoragePoolHostDao.class);
        var link = mock(StoragePoolHostVO.class);
        when(link.getHostId()).thenReturn(7L);
        when(links.listByPoolId(3L)).thenReturn(java.util.List.of(link));
        var agents = mock(com.cloud.agent.AgentManager.class);
        when(agents.easySend(eq(7L), any(com.cloud.agent.api.CheckVolumeCommand.class))).thenAnswer(inv ->
                new com.cloud.agent.api.CheckVolumeAnswer(inv.getArgument(1), "disk", 200L, java.util.Map.of(
                        org.apache.cloudstack.storage.volume.VolumeOnStorageTO.Detail.RBD_SOURCE_KEY, "image",
                        org.apache.cloudstack.storage.volume.VolumeOnStorageTO.Detail.FILE_FORMAT, "RAW")));
        var scanner = new VolumeResizeRecovery(new VolumeResizeJournal(this::open), jobs, volumes, pools, links, agents);
        scanner.run();
        assertEquals(Phase.DISPATCHED, journal.active(2).phase);
        verifyNoInteractions(agents);
        scanner.run();
        scanner.run();
        verify(agents).easySend(eq(7L), any(com.cloud.agent.api.CheckVolumeCommand.class));
        verifyNoMoreInteractions(agents);
        assertEquals("RESIZE_VERIFY_ONLY", journal.active(2).reason);
        assertEquals(Long.valueOf(200), journal.active(2).observed);
        assertEquals(100, usage());
    }

    @Test
    public void accountingAndOfferingCommitTogetherWithTheCloudTransaction() throws Exception {
        Entry verified = journal.verified(journal.verifyOnly(journal.dispatch(start()), 3, "image", 200), "{}");
        VolumeResizeJournal.Accounting account = (tx, op) -> tx.createStatement().executeUpdate("UPDATE usage_test SET bytes=bytes+100");
        assertThrows(SQLException.class, () -> journal.finishInTransaction(db, verified, account, account));
        try (Connection tx = open()) {
            tx.setAutoCommit(false);
            assertThrows(SQLException.class, () -> journal.finishInTransaction(tx, verified, account, (conn, op) -> {
                throw new SQLException("transaction interrupted");
            }));
            tx.rollback();
            assertEquals(100L, usage());
            assertEquals(Phase.VERIFIED, journal.active(2).phase);
            journal.finishInTransaction(tx, verified, account, (conn, op) -> assertEquals(Phase.ACCOUNTED, op.phase));
            tx.commit();
            assertEquals(200L, usage());
            assertNull(journal.active(2));
            assertThrows(SQLException.class, () -> journal.finishInTransaction(tx, verified, account, account));
            tx.rollback();
            assertEquals(200L, usage());
        }
    }

    @Test
    public void committedGrowthSurvivesOfferingFailureAndRetry() throws Exception {
        Entry verified = journal.verified(journal.verifyOnly(journal.dispatch(start()), 3, "image", 200), "{}");
        try (Connection tx = open()) {
            tx.setAutoCommit(false);
            Entry accounted = journal.accountInTransaction(tx, verified, (conn, op) ->
                    conn.createStatement().executeUpdate("UPDATE usage_test SET bytes=bytes+100"));
            tx.commit();
            assertThrows(SQLException.class, () -> journal.completeInTransaction(tx, accounted, (conn, op) -> {
                throw new SQLException("QoS failed");
            }));
            tx.rollback();
            assertEquals(200L, usage());
            assertEquals(Phase.ACCOUNTED, journal.active(2).phase);
            journal.completeInTransaction(tx, journal.active(2), (conn, op) -> assertEquals(200L, op.target));
            tx.commit();
            assertNull(journal.active(2));
            assertEquals(200L, usage());
        }
    }

    @Test
    public void conflictingTargetCannotTakeOverActiveOperation() throws Exception {
        var existing = journal.dispatch(start());
        Volume other = mock(Volume.class);
        when(other.getId()).thenReturn(2L);
        when(other.getPoolId()).thenReturn(3L);
        when(other.getSize()).thenReturn(100L);
        when(other.getFormat()).thenReturn(Storage.ImageFormat.RAW);
        var different = new VolumeAllocationResizePlan(other, VolumeAllocationPolicy.evidence(
                VolumeAllocationPolicy.request("off", "raw", null), "RBD", "create", "rbd-thin",
                0L, Instant.now(), "test"), 4L, 300L, "RBD");
        assertThrows(SQLException.class, () -> journal.reserve(UUID.randomUUID(), different, "image", "{}"));
        assertEquals(existing.id, journal.active(2).id);
        assertEquals(200L, journal.active(2).target);
        assertEquals(100L, usage());
    }
}
