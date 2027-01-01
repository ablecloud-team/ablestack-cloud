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

import java.util.Map;

import com.cloud.agent.api.Answer;

public final class SameHostStorageMigrationAnswer extends Answer {
    private final Map<String, Observation> disks;

    public SameHostStorageMigrationAnswer(SameHostStorageMigrationCommand command, Map<String, Observation> disks) {
        this(command, disks, false);
    }

    public SameHostStorageMigrationAnswer(SameHostStorageMigrationCommand command, Map<String, Observation> disks, boolean allocationAware) {
        super(command, true, allocationAware && command.isProbeAllocation() ? SameHostStorageMigrationCommand.ALLOCATION_CAPABILITY
                : command.isProbeConversion() ? SameHostStorageMigrationCommand.FORMAT_CONVERSION_CAPABILITY
                : SameHostStorageMigrationCommand.KRBD_CAPABILITY);
        this.disks = disks;
    }

    public Map<String, Observation> getDisks() {
        return disks;
    }

    public static final class Observation {
        private final SameHostStorageMigrationCommand.State state;
        private final long copied;
        private final long total;

        public Observation(SameHostStorageMigrationCommand.State state, long copied, long total) {
            this.state = state;
            this.copied = copied;
            this.total = total;
        }

        public SameHostStorageMigrationCommand.State getState() {
            return state;
        }

        public double fraction() {
            if (state == SameHostStorageMigrationCommand.State.TARGET || state == SameHostStorageMigrationCommand.State.READY) {
                return 1;
            }
            return total > 0 ? Math.min(1, (double) copied / total) : 0;
        }
    }
}
