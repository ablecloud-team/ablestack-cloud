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
package org.apache.cloudstack.api.response;

import java.util.Date;

import org.apache.cloudstack.api.BaseResponse;

import com.cloud.serializer.Param;
import com.google.gson.annotations.SerializedName;

public class VmStorageOperationResponse extends BaseResponse {
    @SerializedName("id")
    @Param(description = "The async job UUID for this operation and attempt")
    private final String id;

    @SerializedName("virtualmachineid")
    @Param(description = "The source virtual machine")
    private final String vmId;

    @SerializedName("volumeid")
    @Param(description = "The single selected volume, when applicable")
    private String volumeId;

    public void setVolumeId(String volumeId) {
        this.volumeId = volumeId;
    }

    @SerializedName("kind")
    @Param(description = "The clone or migration operation")
    private final String kind;

    @SerializedName("phase")
    @Param(description = "The latest confirmed phase of the operation")
    private final String phase;

    @SerializedName("updated")
    @Param(description = "The last confirmed state update")
    private final Date updated;

    @SerializedName("progress")
    @Param(description = "Observed progress percentage when available")
    private final Integer progress;

    @SerializedName("reason")
    @Param(description = "A reason code for the latest state")
    private final String reason;

    @SerializedName("cancelable")
    @Param(description = "Whether this caller can request cancellation now")
    private final boolean cancelable;

    @SerializedName("cancelreason")
    @Param(description = "Why cancellation is currently unavailable")
    private final String cancelReason;

    @SerializedName("alertid")
    @Param(description = "The linked operational alert, when one was issued")
    private final String alertId;

    @SerializedName("event")
    @Param(description = "The existing event which started the operation")
    private final EventResponse event;

    @SerializedName("batchid")
    @Param(description = "The related clone batch UUID when available")
    private final String batchId;

    public VmStorageOperationResponse(String id, String vmId, String kind, String phase, Date updated, Integer progress,
            String reason, boolean cancelable, String cancelReason, String alertId, EventResponse event, String batchId) {
        this.id = id;
        this.vmId = vmId;
        this.kind = kind;
        this.phase = phase;
        this.updated = updated;
        this.progress = progress;
        this.reason = reason;
        this.cancelable = cancelable;
        this.cancelReason = cancelReason;
        this.alertId = alertId;
        this.event = event;
        this.batchId = batchId;
        setObjectName("vmstorageoperation");
    }
}
