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

import java.util.List;

import org.apache.cloudstack.api.command.user.offering.ListDiskOfferingsCmd;
import org.apache.cloudstack.api.command.user.volume.GetVolumeResizeCapabilitiesCmd;
import org.apache.cloudstack.api.response.DiskOfferingResponse;
import org.apache.cloudstack.api.response.ListResponse;
import org.apache.cloudstack.api.response.VolumeResizeCapabilityResponse;
import org.apache.cloudstack.query.QueryService;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class VolumeResizeCapabilityTest {
    @Test
    public void countsEveryVisibleCompatibleOfferingWithinProject() {
        var cmd = new GetVolumeResizeCapabilitiesCmd();
        ReflectionTestUtils.setField(cmd, "volumeId", 11L);
        ReflectionTestUtils.setField(cmd, "projectId", 22L);
        cmd._volumeService = mock(VolumeApiService.class);
        cmd._queryService = mock(QueryService.class);
        var caps = new VolumeResizeCapabilityResponse();
        caps.canchangeoffering = true;
        when(cmd._volumeService.getVolumeResizeCapabilities(11L, null)).thenReturn(caps);
        var item = new DiskOfferingResponse();
        var denied = new DiskOfferingResponse();
        denied.setResizeCompatibility("ALLOCATION_OFFERING_INCOMPATIBLE");
        when(cmd._queryService.searchForDiskOfferings(any())).thenAnswer(inv -> {
            ListDiskOfferingsCmd filter = inv.getArgument(0);
            assertEquals(Long.valueOf(11), filter.getVolumeId());
            assertEquals(Long.valueOf(22), filter.getProjectId());
            assertNull(filter.getPageSizeVal());
            var list = new ListResponse<DiskOfferingResponse>();
            list.setResponses(List.of(denied, item), 2);
            return list;
        });
        item.setResizeCompatibility("COMPATIBLE");
        cmd.execute();
        assertEquals(Integer.valueOf(1), caps.compatibleofferings);
        item.setResizeCompatibility("OFFLINE_RESIZE_REQUIRED");
        cmd.execute();
        assertTrue(caps.canchangeoffering);
        assertEquals(Integer.valueOf(0), caps.compatibleofferings);
        assertEquals("NO_COMPATIBLE_OFFERING", caps.offeringreason);
        verify(cmd._volumeService, times(2)).getVolumeResizeCapabilities(11L, null);
        verifyNoMoreInteractions(cmd._volumeService);
    }
}
