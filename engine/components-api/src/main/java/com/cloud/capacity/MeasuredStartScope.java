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

/** Matches only the synchronous capacity accounting callback for this VM start attempt.
 * The final resource decision remains the atomic measured reservation before agent dispatch.
 */
public final class MeasuredStartScope implements AutoCloseable {
    private static final ThreadLocal<MeasuredStartScope> CURRENT = new ThreadLocal<>();
    private final MeasuredStartScope previous;
    private final long vmId;
    private final long hostId;
    private final boolean measured;

    private MeasuredStartScope(long vmId, long hostId, boolean measured) {
        previous = CURRENT.get();
        this.vmId = vmId;
        this.hostId = hostId;
        this.measured = measured;
        CURRENT.set(this);
    }

    public static MeasuredStartScope enter(long vmId, long hostId, boolean measured) {
        return new MeasuredStartScope(vmId, hostId, measured);
    }

    public static boolean matches(long vmId, long hostId) {
        MeasuredStartScope scope = CURRENT.get();
        return scope != null && scope.measured && scope.vmId == vmId && scope.hostId == hostId;
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
