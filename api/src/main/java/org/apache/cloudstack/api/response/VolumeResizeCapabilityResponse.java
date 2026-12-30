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

import org.apache.cloudstack.api.BaseResponse;
import com.cloud.serializer.Param;
import com.google.gson.annotations.SerializedName;

public class VolumeResizeCapabilityResponse extends BaseResponse {
    @SerializedName("compatibleofferings") @Param(description = "Visible compatible offerings across pages") public Integer compatibleofferings;
    @SerializedName("currentbytes") @Param(description = "Volume resize currentbytes") public long currentbytes;
    @SerializedName("backend") @Param(description = "Volume resize backend") public String backend;
    @SerializedName("allocationformat") @Param(description = "Volume resize allocationformat") public String allocationformat;
    @SerializedName("allocationpolicy") @Param(description = "Volume resize allocationpolicy") public String allocationpolicy;
    @SerializedName("online") @Param(description = "Volume resize online") public boolean online;
    @SerializedName("offline") @Param(description = "Volume resize offline") public boolean offline;
    @SerializedName("canresize") @Param(description = "Volume resize canresize") public boolean canresize;
    @SerializedName("requiresstop") @Param(description = "Volume resize requiresstop") public boolean requiresstop;
    @SerializedName("canchangeoffering") @Param(description = "Volume resize canchangeoffering") public boolean canchangeoffering;
    @SerializedName("reason") @Param(description = "Volume resize reason") public String reason;
    @SerializedName("offeringreason") @Param(description = "Volume resize offeringreason") public String offeringreason;
    @SerializedName("qos") @Param(description = "Volume resize qos") public String qos;
    @SerializedName("lastresize") @Param(description = "Volume resize lastresize") public String lastresize;
    @SerializedName("checkedat") @Param(description = "Volume resize checkedat") public String checkedat;
    @SerializedName("recovery") @Param(description = "Volume resize recovery") public String recovery;
}
