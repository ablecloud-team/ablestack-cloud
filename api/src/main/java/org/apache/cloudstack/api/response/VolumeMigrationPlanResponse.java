/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.cloudstack.api.response;

import java.util.List;

import org.apache.cloudstack.api.BaseResponse;

import com.google.gson.annotations.SerializedName;

public class VolumeMigrationPlanResponse extends BaseResponse {
    public static class Pool {
        @SerializedName("id")
        private final String id;
        @SerializedName("name")
        private final String name;

        public Pool(String id, String name) {
            this.id = id;
            this.name = name;
        }

        public String getName() {
            return name;
        }
    }

    @SerializedName("storagepool")
    private List<Pool> pools;
    @SerializedName("sourcepoolid")
    private final String sourcePoolId;
    @SerializedName("supported")
    private boolean supported;
    @SerializedName("reason")
    private String reason;
    @SerializedName("targetformat")
    private String targetFormat;
    @SerializedName("allocationpolicy")
    private String allocationPolicy;
    @SerializedName("offeringid")
    private String offeringId;
    @SerializedName("offeringname")
    private String offeringName;
    @SerializedName("convertformat")
    private boolean convertFormat;

    public VolumeMigrationPlanResponse(String sourcePoolId) {
        this.sourcePoolId = sourcePoolId;
    }

    public void setPools(List<Pool> pools) {
        this.pools = pools;
    }

    public void setPlacement(String format, String policy, String offeringId, String offeringName, boolean convertFormat) {
        this.targetFormat = format;
        this.allocationPolicy = policy;
        this.offeringId = offeringId;
        this.offeringName = offeringName;
        this.convertFormat = convertFormat;
        this.supported = true;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }
}
