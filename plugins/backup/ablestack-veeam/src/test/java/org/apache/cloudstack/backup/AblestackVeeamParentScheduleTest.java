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

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.apache.cloudstack.backup.ablestackveeam.AblestackVeeamSshClient;
import org.junit.Test;

import com.cloud.host.Host;
import com.cloud.utils.exception.CloudRuntimeException;

public class AblestackVeeamParentScheduleTest {
    @Test
    public void defaultOfferingSelectsOnlyTheMatchingHostJob() {
        AblestackVeeamBackupProvider provider = spy(new AblestackVeeamBackupProvider());
        AblestackVeeamSshClient client = mock(AblestackVeeamSshClient.class);
        doReturn(client).when(provider).getSshClient(1L);
        when(client.listBackupJobNames()).thenReturn(List.of("unrelated", "veeam-ablecube1"));
        Host host = mock(Host.class);
        when(host.getName()).thenReturn("ablecube1");
        when(host.getDataCenterId()).thenReturn(1L);
        BackupOffering offering = mock(BackupOffering.class);
        when(offering.getExternalId()).thenReturn("veeam");

        provider.ensureVmScheduleParentJob(host, offering, 19);

        verify(client).ensureHourlyParentJobSchedule("veeam-ablecube1", 19);
    }

    @Test
    public void ambiguousDefaultHostJobDoesNotChangeAnySchedule() {
        AblestackVeeamBackupProvider provider = spy(new AblestackVeeamBackupProvider());
        AblestackVeeamSshClient client = mock(AblestackVeeamSshClient.class);
        doReturn(client).when(provider).getSshClient(1L);
        when(client.listBackupJobNames()).thenReturn(List.of("ablecube1", "veeam-ablecube1"));
        Host host = mock(Host.class);
        when(host.getName()).thenReturn("ablecube1");
        when(host.getDataCenterId()).thenReturn(1L);
        BackupOffering offering = mock(BackupOffering.class);
        when(offering.getExternalId()).thenReturn("veeam");

        assertThrows(CloudRuntimeException.class, () -> provider.ensureVmScheduleParentJob(host, offering, 19));
        verify(client, never()).ensureHourlyParentJobSchedule(anyString(), anyInt());
    }

    @Test
    public void customOfferingUsesItsExactJobName() {
        AblestackVeeamBackupProvider provider = spy(new AblestackVeeamBackupProvider());
        AblestackVeeamSshClient client = mock(AblestackVeeamSshClient.class);
        doReturn(client).when(provider).getSshClient(1L);
        Host host = mock(Host.class);
        when(host.getDataCenterId()).thenReturn(1L);
        BackupOffering offering = mock(BackupOffering.class);
        when(offering.getExternalId()).thenReturn("custom-veeam-job");

        provider.ensureVmScheduleParentJob(host, offering, 19);

        verify(client).ensureHourlyParentJobSchedule("custom-veeam-job", 19);
        verify(client, never()).listBackupJobNames();
    }
}
