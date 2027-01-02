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
package org.apache.cloudstack.storage.dataservice;

import java.util.Date;
import org.apache.cloudstack.framework.jobs.AsyncJob;
import org.apache.cloudstack.framework.jobs.dao.AsyncJobDao;
import org.apache.cloudstack.framework.jobs.impl.AsyncJobVO;
import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class StorageServiceRecoveryJobTest {
    @Test public void currentProcessRequiresTerminalJobBeforeReconciliation() {
        AsyncJobDao jobs = mock(AsyncJobDao.class);
        StorageServiceConfigurationCoordinator coordinator = new StorageServiceConfigurationCoordinator(
                null, null, null, null, null, null, null, null, null).withRecoveryJobs(jobs);
        StorageServiceConfigurationOperationVO op = mock(StorageServiceConfigurationOperationVO.class);
        when(op.getJobId()).thenReturn(17L);
        Date checkpoint = new Date();
        assertFalse(coordinator.dispatchSettled(op, checkpoint));
        AsyncJobVO job = mock(AsyncJobVO.class);
        when(jobs.findByIdIncludingRemoved(17L)).thenReturn(job);
        when(job.getStatus()).thenReturn(AsyncJob.Status.IN_PROGRESS);
        assertFalse(coordinator.dispatchSettled(op, new Date(0)));
        when(job.getStatus()).thenReturn(AsyncJob.Status.FAILED);
        assertTrue(coordinator.dispatchSettled(op, checkpoint));
        assertFalse(coordinator.dispatchSettled(op, null));
    }
}
