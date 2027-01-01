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

package org.apache.cloudstack.command;

import java.util.List;

import com.cloud.agent.api.Command;

public final class SameHostStorageMigrationCommand extends Command {
    public enum Action { Probe, Inspect, Start, Pivot, Abort, ReleaseSources, ReleaseTargets }

    public static final String KRBD_CAPABILITY = "SAME_HOST_STORAGE_KRBD_V2";
    public static final String FORMAT_CONVERSION_CAPABILITY = "SAME_HOST_STORAGE_KRBD_CONVERSION_V3";

    public static final String ALLOCATION_CAPABILITY = "SAME_HOST_STORAGE_ALLOCATION_V4";

    public enum State { SOURCE, COPYING, READY, TARGET }

    private final Action action;
    private final String vmName;
    private final String vmUuid;
    private final List<Disk> disks;
    private final String operationId;
    private boolean probeConversion;
    private boolean probeAllocation;

    public SameHostStorageMigrationCommand(Action action, String vmName, String vmUuid, List<Disk> disks) {
        this(action, vmName, vmUuid, disks, null);
    }

    public SameHostStorageMigrationCommand(Action action, String vmName, String vmUuid, List<Disk> disks, String operationId) {
        this.action = action;
        this.vmName = vmName;
        this.vmUuid = vmUuid;
        this.disks = disks;
        this.operationId = operationId;
        setWait(45);
    }

    public static SameHostStorageMigrationCommand probeConversion() {
        var probe = new SameHostStorageMigrationCommand(Action.Probe, null, null, List.of());
        probe.probeConversion = true;
        return probe;
    }

    public static SameHostStorageMigrationCommand probeAllocation() {
        var probe = probeConversion();
        probe.probeAllocation = true;
        return probe;
    }

    public boolean isProbeAllocation() {
        return probeAllocation;
    }

    public boolean isProbeConversion() {
        return probeConversion;
    }

    @Override
    public boolean executeInSequence() {
        return false;
    }

    public Action getAction() {
        return action;
    }

    public String getVmName() {
        return vmName;
    }

    public String getVmUuid() {
        return vmUuid;
    }

    public String getOperationId() {
        return operationId;
    }

    public List<Disk> getDisks() {
        return disks;
    }

    public static final class Disk {
        private final String device;
        private final String source;
        private final String target;
        private final long capacity;
        private final String sourcePool;
        private final String targetPool;
        // Absent in older journals, where every file was QCOW2 and every KRBD device was RAW.
        private final boolean sourceRaw;
        private final boolean targetRaw;

        public Disk(String device, String source, String target, long capacity) {
            this(device, source, target, capacity, null, null);
        }

        public Disk(String device, String source, String target, long capacity, String sourcePool, String targetPool) {
            this(device, source, target, capacity, sourcePool, targetPool, false, false);
        }

        public Disk(String device, String source, String target, long capacity, String sourcePool, String targetPool,
                boolean sourceRaw, boolean targetRaw) {
            this.sourceRaw = sourceRaw;
            this.targetRaw = targetRaw;
            this.device = device;
            this.source = source;
            this.target = target;
            this.capacity = capacity;
            this.sourcePool = sourcePool;
            this.targetPool = targetPool;
        }

        public boolean isSourceRaw() {
            return isSourceKrbd() || sourceRaw;
        }

        public boolean isTargetRaw() {
            return isTargetKrbd() || targetRaw;
        }

        public String getDevice() {
            return device;
        }

        public String getSource() {
            return source;
        }

        public String getTarget() {
            return target;
        }

        public long getCapacity() {
            return capacity;
        }

        public String getSourcePool() {
            return sourcePool;
        }

        public String getTargetPool() {
            return targetPool;
        }

        public boolean isKrbd() {
            return isSourceKrbd() || isTargetKrbd();
        }

        public boolean isSourceKrbd() {
            return sourcePool != null;
        }

        public boolean isTargetKrbd() {
            return targetPool != null;
        }
    }
}
