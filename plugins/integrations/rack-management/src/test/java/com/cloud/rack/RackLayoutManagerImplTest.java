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

package com.cloud.rack;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import org.apache.cloudstack.api.ServerApiException;
import org.apache.cloudstack.api.command.admin.rack.UpdateRackLayoutCmd;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import com.cloud.dc.dao.DataCenterDao;
import com.cloud.exception.InvalidParameterValueException;

@RunWith(MockitoJUnitRunner.class)
public class RackLayoutManagerImplTest {
    private static final String EXISTING_LAYOUT = "[{\"name\":\"랙\",\"room\":\"legacy\",\"items\":[{\"type\":\"gap\",\"height\":42}]}]";

    @Mock
    private RackLayoutDao rackLayoutDao;
    @Mock
    private DataCenterDao dataCenterDao;
    @Mock
    private UpdateRackLayoutCmd command;
    @Mock
    private RackLayoutVO savedLayout;
    @InjectMocks
    private RackLayoutManagerImpl manager;

    @Before
    public void setUp() {
        when(command.getZoneId()).thenReturn(1L);
        when(command.getName()).thenReturn("default");
    }

    @Test
    public void createsLayoutAndReturnsPersistedContent() {
        when(command.getContent()).thenReturn(EXISTING_LAYOUT);
        when(rackLayoutDao.persist(any(RackLayoutVO.class))).thenAnswer(invocation -> {
            RackLayoutVO layout = invocation.getArgument(0);
            assertEquals(EXISTING_LAYOUT, layout.getContent());
            when(savedLayout.getContent()).thenReturn(layout.getContent());
            return savedLayout;
        });

        assertEquals(EXISTING_LAYOUT, manager.updateRackLayout(command).getContent());
    }

    @Test
    public void savesAnEmptyRackList() {
        when(command.getContent()).thenReturn("[]");
        when(rackLayoutDao.findByZoneAndName(1L, "default")).thenReturn(savedLayout);
        when(savedLayout.getContent()).thenReturn(EXISTING_LAYOUT, "[]");
        when(savedLayout.getId()).thenReturn(1L);
        when(rackLayoutDao.update(1L, savedLayout)).thenReturn(true);

        assertEquals("[]", manager.updateRackLayout(command).getContent());
        verify(savedLayout).setContent("[]");
    }

    @Test
    public void rejectsMalformedLayoutsBeforeAnyDaoOperation() {
        for (String invalid : new String[] {"", "{}", "[null]", "[{\"items\":[null]}]", "[{items:[]}]", "[{\"items\":[]}] []"}) {
            when(command.getContent()).thenReturn(invalid);
            assertThrows(invalid, InvalidParameterValueException.class, () -> manager.updateRackLayout(command));
        }
        verifyNoInteractions(rackLayoutDao);
    }

    @Test
    public void rejectsContentOverLimitInUtf8Bytes() {
        when(command.getContent()).thenReturn("[{\"items\":[],\"name\":\"" + "한".repeat(UpdateRackLayoutCmd.MAX_CONTENT_BYTES / 3) + "\"}]");

        assertThrows(InvalidParameterValueException.class, () -> manager.updateRackLayout(command));
        verifyNoInteractions(rackLayoutDao);
    }

    @Test
    public void failedUpdateDoesNotReturnSuccess() {
        when(command.getContent()).thenReturn("[]");
        when(rackLayoutDao.findByZoneAndName(1L, "default")).thenReturn(savedLayout);
        when(savedLayout.getContent()).thenReturn(EXISTING_LAYOUT);

        assertThrows(ServerApiException.class, () -> manager.updateRackLayout(command));
        verifyNoInteractions(dataCenterDao);
    }
}
