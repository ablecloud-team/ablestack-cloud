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
package org.apache.cloudstack.backup.dao;

import java.util.ArrayList;
import java.util.List;
import org.apache.cloudstack.backup.BackupOfferingVO;
import org.junit.Test;
import com.cloud.dc.dao.DataCenterDao;
import com.google.gson.Gson;
import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class BackupOfferingDaoImplTest {
    @Test public void offeringResponseDoesNotExposePlanRetention() {
        BackupOfferingDaoImpl dao = mock(BackupOfferingDaoImpl.class, CALLS_REAL_METHODS);
        dao.dataCenterDao = mock(DataCenterDao.class);
        dao.backupOfferingDetailsDao = mock(BackupOfferingDetailsDao.class);
        when(dao.backupOfferingDetailsDao.listDetails(0L)).thenAnswer(call -> new ArrayList<>());
        for (String provider : List.of("ablestack-commvault", "ABLESTACK-COMMVAULT", "ablestack-veeam", "ablestack-netbackup", "ablestack-nas", "veeam")) {
            BackupOfferingVO offering = new BackupOfferingVO(1L, "1", provider, "offering", "description", true, "7");
            assertEquals(provider, false, new Gson().toJsonTree(dao.newBackupOfferingResponse(offering, false)).getAsJsonObject().has("retentionperiod"));
            assertEquals("7", offering.getRetentionPeriod());
        }
    }
}
