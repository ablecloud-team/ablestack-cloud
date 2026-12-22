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
package org.apache.cloudstack.backup;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;
import com.cloud.host.HostVO;
import com.cloud.storage.Volume;
import com.cloud.utils.db.GlobalLock;
import com.google.gson.Gson;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.impl.ConfigDepotImpl;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ThirdPartyBackupAdmissionCompatibilityTest {
    private static final long GIB = 1024L * 1024 * 1024;
    private static final long HOST = 14L;
    private static final String JOB = "backup-job";
    private static final List<String> PROVIDERS = List.of("ablestack-commvault", "ablestack-netbackup", "ablestack-veeam");
    private ConfigDepotImpl previousDepot;

    @Before
    public void enableStaging() {
        previousDepot = (ConfigDepotImpl) ReflectionTestUtils.getField(ConfigKey.class, "s_depot");
        ConfigDepotImpl depot = mock(ConfigDepotImpl.class);
        when(depot.getConfigStringValue(BackupManager.ThirdPartyStagingEnable.key(), ConfigKey.Scope.Global, null)).thenReturn("true");
        for (ConfigKey<Integer> key : List.of(BackupManager.ThirdPartyStagingConcurrentHost,
                BackupManager.ThirdPartyStagingConcurrentCluster, BackupManager.ThirdPartyStagingConcurrentTotal)) {
            when(depot.getConfigStringValue(key.key(), ConfigKey.Scope.Global, null)).thenReturn("4");
        }
        ConfigKey.init(depot);
    }

    @After
    public void restoreConfiguration() {
        ConfigKey.init(previousDepot);
    }

    @Test
    public void activeOfflineReservationIsCountedWithoutBlockingAsLegacyCapacity() throws Exception {
        Fixture fixture = new Fixture("ablestack-veeam", "RBD_DIFF", false);
        fixture.other(AblestackSharedRawBackup.ENGINE, true, true);
        fixture.available = 25 * GIB;
        ThirdPartyBackupAdmission.Entry entry = fixture.admit(0);
        assertEquals("ADMITTED", entry.state);
        assertEquals(13 * GIB, entry.effectiveAvailableBytes);
    }

    @Test
    public void unknownActiveReservationsAndQcow2WithoutClaimsRemainBlocked() throws Exception {
        for (boolean known : List.of(false, true)) {
            Fixture fixture = new Fixture("ablestack-netbackup", "RBD_DIFF", false);
            fixture.other("QCOW2", false, known);
            ThirdPartyBackupAdmission.Entry entry = fixture.admit(0);
            assertEquals("WAITING", entry.state);
            assertEquals("LEGACY_CAPACITY_RESERVATION_UNCONFIRMED", entry.reason);
            assertTrue(fixture.actions.isEmpty());
        }
        for (String engine : List.of("QCOW2", AblestackSharedRawBackup.ENGINE)) {
            Fixture fixture = new Fixture("ablestack-commvault", engine, false);
            ThirdPartyBackupAdmission.Entry entry = fixture.admit(0);
            assertEquals("LEGACY_CAPACITY_RESERVATION_UNCONFIRMED", entry.reason);
            assertTrue(fixture.actions.isEmpty());
        }
    }

    @Test
    public void qcow2BackupsContinueToReservePrimaryScratch() throws Exception {
        for (String provider : PROVIDERS) {
            Fixture fixture = new Fixture(provider, "QCOW2", false);
            ThirdPartyBackupAdmission.Entry entry = fixture.admit(1);
            assertEquals("ADMITTED", entry.state);
            assertEquals(1, entry.capacityVersion);
            assertEquals(20 * GIB, entry.primaryClaims.get(0).requiredBytes);
            assertEquals(List.of("BACKUP_PRIMARY_CAPACITY", "ADMISSION"), fixture.actions);
        }
    }

    private static ThirdPartyBackupManifest manifest(String provider, String job, String engine, boolean offline) {
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.create(provider, job, "vm", "2026.12.21", "FULL", "host",
                "/staging/" + provider + "/vm/2026.12.21", engine,
                List.of(new Backup.VolumeInfo("root", "root.image", Volume.Type.ROOT, 10 * GIB, 0L, null, null, null)), null, null);
        if (offline) {
            AblestackSharedRawBackup.Plan plan = new AblestackSharedRawBackup.Plan();
            plan.jobId = job;
            plan.operation = "BACKUP";
            plan.vmUuid = "source-vm";
            manifest.setOfflineGuard(plan);
        }
        return manifest;
    }

    private static final class Fixture {
        private final ThirdPartyBackupVolumeServiceImpl service = new ThirdPartyBackupVolumeServiceImpl();
        private final BackupDetailsDao details = mock(BackupDetailsDao.class);
        private final BackupDao backups = mock(BackupDao.class);
        private final BackupVO backup = mock(BackupVO.class);
        private final HostVO host = mock(HostVO.class);
        private final Map<String, String> saved = new HashMap<>();
        private final List<BackupDetailVO> others = new ArrayList<>();
        private final List<String> actions = new ArrayList<>();
        private final String provider;
        private long available = 30 * GIB;
        private RuntimeException validationFailure;

        private Fixture(String provider, String engine, boolean offline) throws Exception {
            this.provider = provider;
            ThirdPartyBackupStagingService staging = mock(ThirdPartyBackupStagingService.class);
            AgentManager agents = mock(AgentManager.class);
            ReflectionTestUtils.setField(service, "backupDetailsDao", details);
            ReflectionTestUtils.setField(service, "backupDao", backups);
            ReflectionTestUtils.setField(service, "stagingService", staging);
            ReflectionTestUtils.setField(service, "agentManager", agents);
            when(backup.getId()).thenReturn(1L);
            when(backup.getUuid()).thenReturn(JOB);
            when(backup.getDetail(anyString())).thenAnswer(call -> saved.get(call.getArgument(0)));
            when(host.getId()).thenReturn(HOST);
            when(host.getClusterId()).thenReturn(3L);
            when(staging.getStageRootPath(provider)).thenReturn("/staging/" + provider);
            when(staging.getAvailableBytes(eq(host), anyString())).thenAnswer(call -> {
                if (validationFailure != null) { throw validationFailure; }
                return available;
            });
            when(details.findDetail(eq(1L), anyString())).thenAnswer(call -> {
                String key = call.getArgument(1);
                return saved.containsKey(key) ? new BackupDetailVO(1L, key, saved.get(key), false) : null;
            });
            when(details.findDetails(anyString())).thenAnswer(call -> {
                String key = call.getArgument(0);
                List<BackupDetailVO> result = new ArrayList<>();
                if (saved.containsKey(key)) { result.add(new BackupDetailVO(1L, key, saved.get(key), false)); }
                others.stream().filter(detail -> key.equals(detail.getName())).forEach(result::add);
                return result;
            });
            doAnswer(call -> { saved.put(call.getArgument(1), call.getArgument(2)); return null; })
                    .when(details).addDetail(eq(1L), anyString(), anyString(), eq(false));
            when(agents.send(eq(HOST), any(Command.class))).thenAnswer(call -> {
                AblestackVolumeStagingCommand command = call.getArgument(1);
                actions.add(command.getAction());
                Object result;
                if ("ADMISSION".equals(command.getAction())) {
                    result = Map.of("state", "ADMITTED");
                } else {
                    ThirdPartyBackupAdmission.PrimaryCapacity capacity = new ThirdPartyBackupAdmission.PrimaryCapacity();
                    capacity.jobId = JOB;
                    capacity.stagingStorageKey = "staging";
                    ThirdPartyBackupAdmission.PrimaryClaim claim = new ThirdPartyBackupAdmission.PrimaryClaim();
                    claim.storageKey = "file:primary";
                    claim.volumeBytes = 10 * GIB;
                    claim.requiredBytes = 20 * GIB;
                    claim.availableBytes = 30 * GIB;
                    capacity.primaryClaims.add(claim);
                    result = capacity;
                }
                return new Answer(command, true, new Gson().toJson(result));
            });
            saved.put(ThirdPartyBackupManifest.DETAIL_KEY, manifest(provider, JOB, engine, offline).toJson());
            ThirdPartyBackupAdmission.Entry entry = new ThirdPartyBackupAdmission.Entry();
            entry.jobId = JOB;
            entry.operation = "BACKUP";
            entry.hostId = HOST;
            entry.clusterId = 3L;
            entry.state = "WAITING";
            entry.deadline = System.currentTimeMillis() + 60000;
            saved.put(ThirdPartyBackupAdmission.BACKUP_KEY, new Gson().toJson(entry));
        }

        private void other(String engine, boolean offline, boolean known) {
            ThirdPartyBackupAdmission.Entry entry = new ThirdPartyBackupAdmission.Entry();
            entry.jobId = "other-job";
            entry.operation = "BACKUP";
            entry.hostId = HOST;
            entry.clusterId = 3L;
            entry.state = "ADMITTED";
            entry.stagingStorageKey = "staging";
            entry.requiredBytes = 12 * GIB;
            others.add(new BackupDetailVO(2L, ThirdPartyBackupAdmission.BACKUP_KEY, new Gson().toJson(entry), false));
            BackupVO other = mock(BackupVO.class);
            when(other.getId()).thenReturn(2L);
            when(backups.findByUuid("other-job")).thenReturn(other);
            if (known) {
                when(details.findDetail(2L, ThirdPartyBackupManifest.DETAIL_KEY)).thenReturn(
                        new BackupDetailVO(2L, ThirdPartyBackupManifest.DETAIL_KEY, manifest(provider, "other-job", engine, offline).toJson(), false));
            }
        }

        private ThirdPartyBackupAdmission.Entry admit(int version) {
            GlobalLock lock = mock(GlobalLock.class);
            when(lock.lock(anyInt())).thenReturn(true);
            try (MockedStatic<GlobalLock> locks = Mockito.mockStatic(GlobalLock.class)) {
                locks.when(() -> GlobalLock.getInternLock(anyString())).thenReturn(lock);
                ReflectionTestUtils.invokeMethod(service, "reconcileAdmission", backup, host, JOB, "BACKUP",
                        Map.of("jobId", JOB, "operation", "BACKUP", "requiredBytes", 12 * GIB,
                                "stagingStorageKey", "staging", "capacityVersion", version, "bufferPercent", 20));
            }
            return new Gson().fromJson(saved.get(ThirdPartyBackupAdmission.BACKUP_KEY), ThirdPartyBackupAdmission.Entry.class);
        }
    }
}
