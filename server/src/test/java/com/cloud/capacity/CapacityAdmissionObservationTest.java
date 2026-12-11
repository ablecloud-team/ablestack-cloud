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
package com.cloud.capacity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import org.junit.Test;
import org.mockito.MockedStatic;

import com.cloud.agent.api.PhysicalHostCapacity;
import com.cloud.host.Host;
import com.cloud.host.Status;
import com.cloud.resource.ResourceState;
import com.cloud.server.CapacitySample;
import com.cloud.server.StatsCollector;

public class CapacityAdmissionObservationTest {
    @Test
    public void disconnectedEnabledHostsHaveAnExplicitReasonWithoutChangingCapacityEligibility() {
        for (Status status : List.of(Status.Disconnected, Status.Alert, Status.Down)) {
            Map<String, Object> observation = CapacityAdmissionObservation.cluster(1L,
                    List.of(host(status, ResourceState.Enabled)));
            assertEquals("MISSING", observation.get("state"));
            assertEquals(0, observation.get("eligiblehosts"));
            assertEquals("AGENT_CONNECTION_LOST", observation.get("reason"));
        }
    }

    @Test
    public void maintenanceAndUnmeasuredHostsDoNotImplyAgentConnectionLoss() {
        try (MockedStatic<StatsCollector> stats = mockStatic(StatsCollector.class)) {
            Map<String, Object> observation = CapacityAdmissionObservation.cluster(1L, List.of(
                    host(Status.Disconnected, ResourceState.Maintenance),
                    host(Status.Connecting, ResourceState.Enabled),
                    host(Status.Up, ResourceState.Enabled)));
            assertEquals("MISSING", observation.get("state"));
            assertEquals(1, observation.get("eligiblehosts"));
            assertFalse(observation.containsKey("reason"));
        }
    }

    @Test
    public void recoveringAnAgentClearsTheReasonAndReturnsItsPhysicalCapacity() {
        Host offline = host(Status.Disconnected, ResourceState.Enabled);
        when(offline.getId()).thenReturn(2L);
        Host online = host(Status.Up, ResourceState.Enabled);
        when(online.getId()).thenReturn(1L);
        StatsCollector collector = mock(StatsCollector.class);
        when(collector.getHostCapacitySampleMaxAge()).thenReturn(60_000L);
        CapacitySample<PhysicalHostCapacity> sample = new CapacitySample<>(true,
                new PhysicalHostCapacity(0, 8, 16_000, 20_000_000_000L, 10_000_000_000L, 1), System.currentTimeMillis());
        when(collector.getHostCapacitySample(1L)).thenReturn(sample);
        when(collector.getHostCapacitySample(2L)).thenReturn(sample);
        try (MockedStatic<StatsCollector> stats = mockStatic(StatsCollector.class)) {
            stats.when(StatsCollector::getInstance).thenReturn(collector);
            Map<String, Object> degraded = CapacityAdmissionObservation.cluster(1L, List.of(online, offline));
            assertEquals("READY", degraded.get("state"));
            assertEquals(1, degraded.get("eligiblehosts"));
            assertEquals("AGENT_CONNECTION_LOST", degraded.get("reason"));

            when(offline.getStatus()).thenReturn(Status.Up);
            Map<String, Object> recovered = CapacityAdmissionObservation.cluster(1L, List.of(online, offline));
            assertEquals("READY", recovered.get("state"));
            assertEquals(2, recovered.get("eligiblehosts"));
            assertEquals(0L, recovered.get("physicalcpuused"));
            assertEquals(32_000L, recovered.get("physicalcpu"));
            assertFalse(recovered.containsKey("reason"));
        }
    }

    private Host host(Status status, ResourceState state) {
        Host host = mock(Host.class);
        when(host.getStatus()).thenReturn(status);
        when(host.getResourceState()).thenReturn(state);
        when(host.getSpeed()).thenReturn(2_000L);
        return host;
    }
}
