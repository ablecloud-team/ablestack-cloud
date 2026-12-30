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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.cloud.utils.db.TransactionLegacy;

/** Durable fence across management nodes. No JDBC transaction spans an Agent call. */
final class VolumeResizeJournal {
    enum Phase { RESERVED, DISPATCHED, VERIFYING, VERIFIED, ACCOUNTED, COMPLETED, CANCELLED, RECOVERY }
    enum Recovery { REVALIDATE, VERIFY_ONLY, ACCOUNT_ONLY, APPLY_QOS, MANUAL, FINISHED }

    interface Connections {
        Connection open() throws SQLException;
    }

    interface Accounting {
        void apply(Connection tx, Entry entry) throws SQLException;
    }

    static final class Entry {
        final UUID id;
        final long volumeId, poolId, original, target, offering, revision, attempt;
        final String image, format, policy, backend, request, evidence, reason;
        final Long observed;
        final Phase phase;

        private Entry(ResultSet row) throws SQLException {
            id = UUID.fromString(row.getString("operation_id"));
            volumeId = row.getLong("volume_id");
            poolId = row.getLong("pool_id");
            image = row.getString("image_id");
            original = row.getLong("original_bytes");
            target = row.getLong("target_bytes");
            offering = row.getLong("target_offering_id");
            format = row.getString("allocation_format");
            policy = row.getString("allocation_policy");
            backend = row.getString("backend");
            request = row.getString("request_json");
            phase = Phase.valueOf(row.getString("phase"));
            revision = row.getLong("revision");
            attempt = row.getLong("attempt");
            observed = row.getObject("observed_bytes", Long.class);
            evidence = row.getString("evidence_json");
            reason = row.getString("reason");
        }

        // An unchanged size alone is never proof that a timed-out worker stopped.
        Recovery reconcile(long actualPool, String actualImage, long bytes, boolean workerStopped) {
            if (phase == Phase.COMPLETED || phase == Phase.CANCELLED) {
                return Recovery.FINISHED;
            }
            if (poolId != actualPool || !image.equals(actualImage) || !workerStopped) {
                return Recovery.MANUAL;
            }
            if (phase == Phase.RESERVED && bytes == original) {
                return Recovery.REVALIDATE;
            }
            if (bytes != target || phase == Phase.RESERVED) {
                return Recovery.MANUAL;
            }
            if (phase == Phase.ACCOUNTED) {
                return Recovery.APPLY_QOS;
            }
            return phase == Phase.VERIFIED ? Recovery.ACCOUNT_ONLY : Recovery.VERIFY_ONLY;
        }
    }

    private final Connections connections;

    VolumeResizeJournal() {
        this(TransactionLegacy::getStandaloneConnectionWithException);
    }

    VolumeResizeJournal(Connections connections) {
        this.connections = connections;
    }

    private static Entry lookup(Connection tx, String predicate, Object key) throws SQLException {
        try (PreparedStatement query = tx.prepareStatement("SELECT * FROM volume_resize_operation WHERE " + predicate + "=?")) {
            query.setObject(1, key);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? new Entry(rows) : null;
            }
        }
    }

    Entry active(long volumeId) throws SQLException {
        try (Connection tx = connections.open()) {
            return lookup(tx, "active_volume_id", volumeId);
        }
    }

    List<Entry> pending(long afterVolumeId, int limit) throws SQLException {
        List<Entry> result = new ArrayList<>();
        try (Connection tx = connections.open(); PreparedStatement query = tx.prepareStatement(
                "SELECT * FROM volume_resize_operation WHERE active_volume_id>? ORDER BY active_volume_id LIMIT ?")) {
            query.setLong(1, afterVolumeId);
            query.setInt(2, limit);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    result.add(new Entry(rows));
                }
            }
        }
        return result;
    }

    /** The caller must win dispatch() before sending a command, including after duplicate reserve(). */
    Entry reserve(UUID id, VolumeAllocationResizePlan plan, String image, String request) throws SQLException {
        if (plan.action != VolumeAllocationResizePlan.Action.EXPAND || plan.targetOfferingId == null ||
                image == null || image.isBlank() || request == null || request.isBlank()) {
            throw new IllegalArgumentException("Invalid resize reservation");
        }
        try (Connection tx = connections.open()) {
            tx.setAutoCommit(true);
            try (PreparedStatement insert = tx.prepareStatement("INSERT INTO volume_resize_operation "
                    + "(operation_id,volume_id,active_volume_id,pool_id,image_id,target_offering_id,original_bytes,"
                    + "target_bytes,allocation_format,allocation_policy,backend,request_json,phase,attempt,revision)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,'RESERVED',0,0)")) {
                insert.setString(1, id.toString());
                insert.setLong(2, plan.volumeId);
                insert.setLong(3, plan.volumeId);
                insert.setLong(4, plan.poolId);
                insert.setString(5, image);
                insert.setLong(6, plan.targetOfferingId);
                insert.setLong(7, plan.currentBytes);
                insert.setLong(8, plan.targetBytes);
                insert.setString(9, plan.format);
                insert.setString(10, plan.policy);
                insert.setString(11, plan.backend);
                insert.setString(12, request);
                insert.executeUpdate();
            } catch (SQLException e) {
                if (!"23505".equals(e.getSQLState()) && e.getErrorCode() != 1062) {
                    throw e;
                }
                Entry previous = lookup(tx, "operation_id", id.toString());
                if (previous == null) {
                    previous = lookup(tx, "active_volume_id", plan.volumeId);
                }
                if (previous == null || previous.volumeId != plan.volumeId || previous.poolId != plan.poolId
                        || previous.original != plan.currentBytes || previous.target != plan.targetBytes
                        || previous.offering != plan.targetOfferingId || !previous.image.equals(image)
                        || !previous.policy.equals(plan.policy) || !previous.format.equals(plan.format)
                        || !previous.backend.equals(plan.backend) || !previous.request.equals(request)) {
                    throw new SQLException("VOLUME_RESIZE_CONFLICT", e);
                }
                return previous;
            }
            return lookup(tx, "operation_id", id.toString());
        }
    }

    Entry dispatch(Entry entry) throws SQLException {
        require(entry, Phase.RESERVED);
        return advance(entry, Phase.DISPATCHED, null, null, null, null);
    }

    Entry cancelBeforeDispatch(Entry entry, String reason) throws SQLException {
        require(entry, Phase.RESERVED);
        return advance(entry, Phase.CANCELLED, null, null, reason, null);
    }

    Entry uncertain(Entry entry, Long bytes, String reason) throws SQLException {
        require(entry, Phase.DISPATCHED, Phase.VERIFYING, Phase.RECOVERY);
        return advance(entry, Phase.RECOVERY, bytes, null, Objects.requireNonNull(reason), null);
    }

    Entry verifyOnly(Entry entry, long pool, String image, long bytes) throws SQLException {
        require(entry, Phase.DISPATCHED, Phase.RECOVERY, Phase.VERIFYING);
        if (entry.poolId != pool || !entry.image.equals(image) || bytes != entry.target) {
            return uncertain(entry, bytes, "RESIZE_OBSERVATION_MISMATCH");
        }
        return advance(entry, Phase.VERIFYING, bytes, null, null, null);
    }

    Entry verified(Entry entry, String evidence) throws SQLException {
        require(entry, Phase.VERIFYING);
        if (evidence == null || evidence.isBlank() || !Objects.equals(entry.observed, entry.target)) {
            throw new IllegalArgumentException("Missing verified resize observation");
        }
        return advance(entry, Phase.VERIFIED, entry.observed, evidence, null, null);
    }

    Entry account(Entry entry, Accounting accounting) throws SQLException {
        require(entry, Phase.VERIFIED);
        return advance(entry, Phase.ACCOUNTED, entry.observed, entry.evidence, null, Objects.requireNonNull(accounting));
    }

    Entry complete(Entry entry, Accounting offering) throws SQLException {
        require(entry, Phase.ACCOUNTED);
        return advance(entry, Phase.COMPLETED, entry.observed, entry.evidence, null, Objects.requireNonNull(offering));
    }

    private static void require(Entry entry, Phase... permitted) {
        for (Phase phase : permitted) {
            if (entry.phase == phase) {
                return;
            }
        }
        throw new IllegalStateException("Invalid resize transition from " + entry.phase);
    }

    private Entry advance(Entry entry, Phase next, Long bytes, String evidence, String reason, Accounting action) throws SQLException {
        try (Connection tx = connections.open()) {
            tx.setAutoCommit(false);
            try {
                Entry result = update(tx, entry, next, bytes, evidence, reason, action);
                tx.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        }
    }

    // Use the caller's Cloud transaction so DAO changes and the durable completion fence commit together.
    void finishInTransaction(Connection tx, Entry entry, Accounting accounting, Accounting offering) throws SQLException {
        completeInTransaction(tx, accountInTransaction(tx, entry, accounting), offering);
    }

    Entry accountInTransaction(Connection tx, Entry entry, Accounting accounting) throws SQLException {
        require(entry, Phase.VERIFIED);
        if (tx.getAutoCommit()) {
            throw new SQLException("Volume accounting requires an active transaction");
        }
        return update(tx, entry, Phase.ACCOUNTED, entry.observed, entry.evidence, null, accounting);
    }

    void completeInTransaction(Connection tx, Entry entry, Accounting offering) throws SQLException {
        require(entry, Phase.ACCOUNTED);
        if (tx.getAutoCommit()) {
            throw new SQLException("Offering changes require an active transaction");
        }
        update(tx, entry, Phase.COMPLETED, entry.observed, entry.evidence, null, offering);
    }

    private Entry update(Connection tx, Entry entry, Phase next, Long bytes, String evidence, String reason,
                         Accounting action) throws SQLException {
        boolean terminal = next == Phase.COMPLETED || next == Phase.CANCELLED;
        try (PreparedStatement update = tx.prepareStatement("UPDATE volume_resize_operation SET phase=?,"
                + "active_volume_id=?,observed_bytes=?,evidence_json=?,reason=?,revision=revision+1,attempt=attempt+?,"
                + "updated=CURRENT_TIMESTAMP(3) WHERE operation_id=? AND revision=? AND phase=? AND attempt=?")) {
            update.setString(1, next.name());
            update.setObject(2, terminal ? null : entry.volumeId);
            update.setObject(3, bytes);
            update.setString(4, evidence);
            update.setString(5, reason);
            update.setInt(6, next == Phase.DISPATCHED || next == Phase.VERIFYING ? 1 : 0);
            update.setString(7, entry.id.toString());
            update.setLong(8, entry.revision);
            update.setString(9, entry.phase.name());
            update.setLong(10, entry.attempt);
            if (update.executeUpdate() != 1) {
                throw new SQLException("STALE_RESIZE_ATTEMPT");
            }
            if (action != null) {
                action.apply(tx, entry);
            }
            return lookup(tx, "operation_id", entry.id.toString());
        }
    }
}
