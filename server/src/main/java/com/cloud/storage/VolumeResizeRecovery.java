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

import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

import org.apache.cloudstack.framework.jobs.dao.AsyncJobDao;
import org.apache.cloudstack.jobs.JobInfo;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.volume.VolumeOnStorageTO;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.CheckVolumeAnswer;
import com.cloud.agent.api.CheckVolumeCommand;
import com.cloud.agent.api.to.StorageFilerTO;
import com.cloud.storage.VolumeResizeJournal.Entry;
import com.cloud.storage.VolumeResizeJournal.Phase;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.storage.dao.VolumeDao;

/** A stopped async job is not evidence of a stopped Agent. Never issue writes from the restart scanner. */
final class VolumeResizeRecovery implements Runnable {
    private static final Logger LOG = LogManager.getLogger(VolumeResizeRecovery.class);
    private final VolumeResizeJournal journal;
    private final AsyncJobDao jobs;
    private final VolumeDao volumes;
    private final PrimaryDataStoreDao pools;
    private final StoragePoolHostDao links;
    private final AgentManager agents;

    VolumeResizeRecovery(VolumeResizeJournal journal, AsyncJobDao jobs, VolumeDao volumes,
                         PrimaryDataStoreDao pools, StoragePoolHostDao links, AgentManager agents) {
        this.journal = journal;
        this.jobs = jobs;
        this.volumes = volumes;
        this.pools = pools;
        this.links = links;
        this.agents = agents;
    }

    @Override
    public void run() {
        long cursor = 0;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                List<Entry> batch = journal.pending(cursor, 50);
                if (batch.isEmpty()) {
                    return;
                }
                for (Entry entry : batch) {
                    cursor = entry.volumeId;
                    try {
                        inspect(entry);
                    } catch (SQLException | RuntimeException e) {
                        LOG.warn("Cannot reconcile resize {} for volume {}. Keeping reservation.", entry.id, entry.volumeId, e);
                    }
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOG.warn("Unable to scan outstanding volume resize operations", e);
        }
    }

    private void inspect(Entry entry) throws SQLException {
        var owner = jobs.findByUuid(entry.id.toString());
        if (owner != null && owner.getStatus() == JobInfo.Status.IN_PROGRESS) {
            return;
        }
        if (entry.phase == Phase.RESERVED) {
            // CAS against dispatch: a queued worker cannot send after successful cancellation.
            journal.cancelBeforeDispatch(entry, "JOB_ENDED_BEFORE_DISPATCH");
            return;
        }
        if (entry.phase == Phase.ACCOUNTED || entry.phase == Phase.VERIFIED || entry.phase == Phase.RECOVERY) {
            LOG.debug("Resize {} awaiting recovery at {} for volume {}", entry.id, entry.phase, entry.volumeId);
            return;
        }
        VolumeVO volume = volumes.findById(entry.volumeId);
        var pool = pools.findById(entry.poolId);
        if (volume == null || pool == null || !Objects.equals(volume.getPoolId(), entry.poolId)
                || volume.getPath() == null || !entry.backend.equals(VolumeAllocationPolicy.executionBackend(pool.getPoolType()))) {
            journal.uncertain(entry, null, "RESIZE_SOURCE_CHANGED");
            return;
        }
        for (var link : links.listByPoolId(entry.poolId)) {
            CheckVolumeCommand probe = new CheckVolumeCommand();
            probe.setStorageFilerTO(new StorageFilerTO(pool));
            probe.setSrcFile(volume.getPath());
            probe.setSharedReferenceProbe(true);
            var result = agents.easySend(link.getHostId(), probe);
            if (!(result instanceof CheckVolumeAnswer) || !result.getResult()) {
                continue;
            }
            CheckVolumeAnswer answer = (CheckVolumeAnswer) result;
            var details = answer.getVolumeDetails();
            var key = "RBD".equals(entry.backend) ? VolumeOnStorageTO.Detail.RBD_SOURCE_KEY : VolumeOnStorageTO.Detail.SHARED_REFERENCE_KEY;
            if (details == null || !entry.image.equals(details.get(key)) || !volume.getPath().equals(answer.getSourcePath())
                    || !entry.format.equalsIgnoreCase(details.get(VolumeOnStorageTO.Detail.FILE_FORMAT))) {
                journal.uncertain(entry, null, "RESIZE_IDENTITY_UNVERIFIED");
                return;
            }
            String reason = answer.getSize() == entry.target ? "RESIZE_VERIFY_ONLY" : "RESIZE_MANUAL_CHECK";
            journal.uncertain(entry, answer.getSize(), reason);
            LOG.warn("Resize {} retained for recovery: {} (observed {}, target {})", entry.id, reason, answer.getSize(), entry.target);
            return;
        }
        LOG.warn("No worker available for read-only verification of resize {}", entry.id);
    }
}
