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
package org.apache.cloudstack.api.command.user.volume;

import org.apache.cloudstack.api.APICommand;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.BaseCmd;
import org.apache.cloudstack.api.Parameter;
import org.apache.cloudstack.api.response.VolumeResizeCapabilityResponse;
import org.apache.cloudstack.api.response.VolumeResponse;

@APICommand(name = "getVolumeResizeCapabilities", responseObject = VolumeResizeCapabilityResponse.class,
        description = "Checks explicit policy resize and offering eligibility on the current storage pool",
        since = "4.23.0", requestHasSensitiveInfo = false, responseHasSensitiveInfo = false)
public class GetVolumeResizeCapabilitiesCmd extends BaseCmd {
    @Parameter(name = ApiConstants.VOLUME_ID, type = CommandType.UUID, entityType = VolumeResponse.class,
            description = "Volume to check", required = true)
    private Long volumeId;

    @Parameter(name = ApiConstants.SIZE, type = CommandType.LONG, description = "Optional absolute target size in GiB")
    private Long size;

    @Parameter(name = ApiConstants.PROJECT_ID, type = CommandType.UUID,
            entityType = org.apache.cloudstack.api.response.ProjectResponse.class, description = "Project for offering lookup")
    private Long projectId;

    @Override
    public long getEntityOwnerId() {
        return org.apache.cloudstack.context.CallContext.current().getCallingAccountId();
    }

    @Override
    public void execute() {
        var response = _volumeService.getVolumeResizeCapabilities(volumeId, size);
        if (response.canchangeoffering) {
            var candidates = new org.apache.cloudstack.api.command.user.offering.ListDiskOfferingsCmd() {
                @Override public Long getVolumeId() { return GetVolumeResizeCapabilitiesCmd.this.volumeId; }
                @Override public Long getProjectId() { return GetVolumeResizeCapabilitiesCmd.this.projectId; }
                @Override public Long getPageSizeVal() { return null; }
            };
            response.compatibleofferings = (int) _queryService.searchForDiskOfferings(candidates).getResponses().stream()
                    .filter(org.apache.cloudstack.api.response.DiskOfferingResponse::isResizeCompatible).count();
            if (response.compatibleofferings == 0) {
                response.offeringreason = "NO_COMPATIBLE_OFFERING";
            }
        }
        response.setObjectName("volumeresizecapability");
        response.setResponseName(getCommandName());
        setResponseObject(response);
    }
}
