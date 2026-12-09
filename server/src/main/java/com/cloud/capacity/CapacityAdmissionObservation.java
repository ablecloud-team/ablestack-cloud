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

import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

import com.cloud.agent.api.PhysicalHostCapacity;
import com.cloud.agent.api.PhysicalStorageCapacity;
import com.cloud.host.Host;
import com.cloud.host.Status;
import com.cloud.resource.ResourceState;
import com.cloud.server.CapacitySample;
import com.cloud.server.CapacitySample.State;
import com.cloud.server.StatsCollector;
import com.cloud.storage.StoragePool;

/** Operator-facing observation. Legacy allocated capacity fields retain their existing units and meaning. */
public final class CapacityAdmissionObservation {
    private CapacityAdmissionObservation() {
    }

    public static Map<String, Object> host(long id, Long speed, Date disconnected, Long clusterId) {
        Map<String, Object> observation = summary();
        StatsCollector stats = StatsCollector.getInstance();
        CapacitySample<PhysicalHostCapacity> sample = stats == null ? null : stats.getHostCapacitySample(id);
        State state = hostState(stats, sample, disconnected);
        observation.put("state", state.name());
        observation.put("cputhreshold", CapacityAdmissionPolicy.HOST_CPU_LIMIT.value());
        observation.put("memorythreshold", CapacityAdmissionPolicy.HOST_MEMORY_LIMIT.value());
        if (clusterId != null) {
            observation.put("clustercputhreshold", CapacityAdmissionPolicy.CLUSTER_CPU_LIMIT.valueIn(clusterId));
            observation.put("clustermemorythreshold", CapacityAdmissionPolicy.CLUSTER_MEMORY_LIMIT.valueIn(clusterId));
        }
        if (sample != null) {
            observation.put("observedat", sample.getObservedAt());
        }
        if (state == State.READY && speed != null && speed > 0) {
            putCompute(observation, sample.getMeasurement(), speed);
        }
        return observation;
    }

    public static Map<String, Object> cluster(long clusterId, Collection<? extends Host> hosts) {
        Map<String, Object> observation = summary();
        observation.put("cputhreshold", CapacityAdmissionPolicy.CLUSTER_CPU_LIMIT.valueIn(clusterId));
        observation.put("memorythreshold", CapacityAdmissionPolicy.CLUSTER_MEMORY_LIMIT.valueIn(clusterId));
        StatsCollector stats = StatsCollector.getInstance();
        int eligible = 0;
        int measured = 0;
        boolean agentConnectionLost = false;
        long cpu = 0;
        long cpuUsed = 0;
        long ram = 0;
        long ramUsed = 0;
        long earliest = Long.MAX_VALUE;
        for (Host host : hosts) {
            if (host.getResourceState() != ResourceState.Enabled) {
                continue;
            }
            Status status = host.getStatus();
            if (status != Status.Up) {
                agentConnectionLost |= status == Status.Disconnected || status == Status.Alert || status == Status.Down;
                continue;
            }
            eligible++;
            CapacitySample<PhysicalHostCapacity> sample = stats == null ? null : stats.getHostCapacitySample(host.getId());
            if (hostState(stats, sample, host.getDisconnectedOn()) != State.READY || host.getSpeed() == null || host.getSpeed() <= 0) {
                continue;
            }
            PhysicalHostCapacity value = sample.getMeasurement();
            long hostCpu = value.getOnlineCpuCount() * host.getSpeed();
            cpu += hostCpu;
            cpuUsed += (long) Math.ceil(hostCpu * value.getCpuBusyFraction());
            ram += value.getMemoryTotalBytes();
            ramUsed += value.getMemoryTotalBytes() - value.getMemoryAvailableBytes();
            earliest = Math.min(earliest, sample.getObservedAt());
            measured++;
        }
        observation.put("state", measured == 0 ? "MISSING" : measured < eligible ? "PARTIAL" : "READY");
        observation.put("eligiblehosts", eligible);
        observation.put("measuredhosts", measured);
        if (agentConnectionLost) {
            observation.put("reason", "AGENT_CONNECTION_LOST");
        }
        if (measured > 0) {
            observation.put("physicalcpu", cpu);
            observation.put("physicalcpuused", cpuUsed);
            observation.put("physicalmemory", ram);
            observation.put("physicalmemoryused", ramUsed);
            observation.put("observedat", earliest);
        }
        return observation;
    }

    public static Map<String, Object> pool(StoragePool pool, long allocated, long reserved) {
        Map<String, Object> observation = summary();
        observation.put("allocated", allocated);
        observation.put("reserved", reserved);
        double factor = pool.getPoolType().supportsOverProvisioning()
                ? CapacityManager.StorageOverprovisioningFactor.valueIn(pool.getId()) : 1;
        observation.put("allocatedlimit", (long) (pool.getCapacityBytes() * factor));
        observation.put("storagethreshold", CapacityManager.StorageCapacityDisableThreshold.valueIn(pool.getId()));
        observation.put("allocatedthreshold", CapacityManager.StorageAllocatedCapacityDisableThreshold.valueIn(pool.getId()));
        StatsCollector stats = StatsCollector.getInstance();
        CapacitySample<PhysicalStorageCapacity> sample = stats == null ? null : stats.getPoolCapacitySample(pool.getId());
        State state = sample == null ? State.MISSING : sample.state(System.currentTimeMillis(), stats.getPoolCapacitySampleMaxAge(), 0);
        observation.put("state", state.name());
        if (sample != null) {
            observation.put("observedat", sample.getObservedAt());
        }
        if (state == State.READY) {
            PhysicalStorageCapacity physical = sample.getMeasurement();
            observation.put("physicalstorage", physical.getTotalBytes());
            observation.put("physicalstorageused", physical.getUsedBytes());
            observation.put("physicalstoragewritable", physical.getWritableBytes());
            observation.put("backendwritable", physical.isWritable());
        }
        return observation;
    }

    private static Map<String, Object> summary() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mode", CapacityAdmissionPolicy.currentMode().configValue());
        return result;
    }

    private static State hostState(StatsCollector stats, CapacitySample<PhysicalHostCapacity> sample, Date disconnected) {
        return sample == null ? State.MISSING : sample.state(System.currentTimeMillis(), stats.getHostCapacitySampleMaxAge(),
                disconnected == null ? 0 : disconnected.getTime());
    }

    private static void putCompute(Map<String, Object> observation, PhysicalHostCapacity value, long speed) {
        long nominalCpu = value.getOnlineCpuCount() * speed;
        observation.put("physicalcpu", nominalCpu);
        observation.put("physicalcpuused", (long) Math.ceil(nominalCpu * value.getCpuBusyFraction()));
        observation.put("physicalmemory", value.getMemoryTotalBytes());
        observation.put("physicalmemoryused", value.getMemoryTotalBytes() - value.getMemoryAvailableBytes());
    }
}
