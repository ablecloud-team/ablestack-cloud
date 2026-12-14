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

package org.apache.cloudstack.backup;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDao;
import org.apache.cloudstack.backup.dao.BackupScheduleDao;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.springframework.test.util.ReflectionTestUtils;
import com.cloud.dc.DataCenter;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.dao.VMInstanceDao;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@RunWith(Parameterized.class)
public class ExternalRetentionPolicyTest {
    @Parameterized.Parameters(name = "{0}") public static Collection<Object[]> providers() {
        return Arrays.asList(new Object[][] {{"ablestack-netbackup"}, {"ablestack-veeam"}, {"ablestack-commvault"}});
    }
    private final String provider;
    private final BackupManagerImpl manager = spy(new BackupManagerImpl());
    private final BackupDao backups = mock(BackupDao.class);
    private final BackupDetailsDao details = mock(BackupDetailsDao.class);
    private final BackupScheduleDao schedules = mock(BackupScheduleDao.class);
    private final BackupOfferingDao offerings = mock(BackupOfferingDao.class);
    private final BackupOfferingVO offering = mock(BackupOfferingVO.class);
    private final BackupProvider external = mock(BackupProvider.class);
    private final DataCenter zone = mock(DataCenter.class);
    public ExternalRetentionPolicyTest(String provider) { this.provider = provider; }
    @Before public void setup() {
        ReflectionTestUtils.setField(manager, "backupDao", backups);
        ReflectionTestUtils.setField(manager, "backupDetailsDao", details);
        ReflectionTestUtils.setField(manager, "backupScheduleDao", schedules);
        ReflectionTestUtils.setField(manager, "backupOfferingDao", offerings);
        VMInstanceDao vms = mock(VMInstanceDao.class);
        VMInstanceVO vm = mock(VMInstanceVO.class);
        when(vm.getBackupOfferingId()).thenReturn(2L);
        when(vms.findById(10L)).thenReturn(vm);
        ReflectionTestUtils.setField(manager, "vmInstanceDao", vms);
        when(offering.getProvider()).thenReturn(provider);
        when(offerings.findById(2L)).thenReturn(offering);
        when(offerings.findByIdIncludingRemoved(2L)).thenReturn(offering);
        when(external.getName()).thenReturn(provider);
        when(zone.getId()).thenReturn(1L);
    }
    @Test public void apiAcceptsOmittedOrZeroCountWithoutConsultingResourceLimits() {
        assertEquals(0, manager.validateAndGetDefaultBackupRetentionIfRequired(null, offering, null));
        assertEquals(0, manager.validateAndGetDefaultBackupRetentionIfRequired(0, offering, null));
    }
    @Test public void apiRejectsPositiveAndNegativeCountSettings() {
        for (int count : List.of(-1, 1, 2, 100)) {
            assertThrows(InvalidParameterValueException.class,
                    () -> manager.validateAndGetDefaultBackupRetentionIfRequired(count, offering, null));
        }
    }
    @Test public void existingPositiveScheduleCannotDeleteBackupsOnCompletion() throws Exception {
        BackupScheduleVO schedule = new BackupScheduleVO(); schedule.setMaxBackups(2);
        when(schedules.findById(5L)).thenReturn(schedule);
        manager.deleteOldestBackupFromScheduleIfRequired(10L, 5L);
        verifyNoInteractions(backups);
        verify(manager, never()).deleteBackup(anyLong(), anyBoolean());
    }
    @Test public void backgroundSyncDoesNotRunCountRetentionForOldSchedules() {
        manager.new BackupSyncTask(manager).reconcileBackupScheduleRetention(external, zone);
        verifyNoInteractions(schedules, backups);
    }
    @Test public void offlineRawClearsTheOldCountRetentionFlagWithoutDeletingAChain() throws Exception {
        BackupVO backup = new BackupVO();
        ReflectionTestUtils.setField(backup, "id", 3L);
        backup.setZoneId(1L); backup.setVmId(10L); backup.setBackupOfferingId(2L);
        backup.setStatus(Backup.Status.BackedUp); backup.setBackupScheduleId(5L);
        when(backups.findById(3L)).thenReturn(backup);
        when(details.findDetails(AblestackSharedRawBackup.RETENTION_PENDING, "true", false))
                .thenReturn(List.of(new BackupDetailVO(3L, AblestackSharedRawBackup.RETENTION_PENDING, "true", false)));
        manager.new BackupSyncTask(manager).reconcileAblestackOfflineRetention(external, zone);
        verify(details).removeDetail(3L, AblestackSharedRawBackup.RETENTION_PENDING);
        verify(backups, never()).listBySchedule(anyLong());
        verify(manager, never()).deleteBackup(anyLong(), anyBoolean());
    }
    @Test public void legacyProviderNamesAreOutsideThisPolicy() {
        for (String name : Arrays.asList("netbackup", "commvault", "veeam", "ablestack-nas", "nas", null)) {
            assertFalse(BackupProviderNameUtils.isExternalRetentionManaged(name));
        }
    }
}
