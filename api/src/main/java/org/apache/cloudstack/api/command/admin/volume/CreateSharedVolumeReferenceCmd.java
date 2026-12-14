//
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
//

package org.apache.cloudstack.api.command.admin.volume;

import javax.inject.Inject;

import com.cloud.event.EventTypes;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.storage.Volume;
import com.cloud.user.Account;
import org.apache.cloudstack.acl.RoleType;
import org.apache.cloudstack.api.APICommand;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.BaseAsyncCmd;
import org.apache.cloudstack.api.Parameter;
import org.apache.cloudstack.api.ResponseObject.ResponseView;
import org.apache.cloudstack.api.response.VolumeResponse;
import org.apache.cloudstack.storage.volume.SharedVolumeReferenceService;

@APICommand(name = "createSharedVolumeReference", description = "Create a reference to an existing shared RAW data volume",
        responseObject = VolumeResponse.class, authorized = {RoleType.Admin})
public class CreateSharedVolumeReferenceCmd extends BaseAsyncCmd {
    @Parameter(name = ApiConstants.ID, type = CommandType.UUID, entityType = VolumeResponse.class, required = true,
            description = "Source shared DATA volume ID")
    private Long sourceId;

    @Parameter(name = ApiConstants.NAME, type = CommandType.STRING, required = true, length = 255,
            description = "Name of the reference volume")
    private String name;

    @Inject
    private SharedVolumeReferenceService references;

    @Override
    public long getEntityOwnerId() {
        Volume volume = _entityMgr.findById(Volume.class, sourceId);
        return volume == null ? Account.ACCOUNT_ID_SYSTEM : volume.getAccountId();
    }

    @Override
    public ApiCommandResourceType getApiResourceType() {
        return ApiCommandResourceType.Volume;
    }

    @Override
    public String getEventType() {
        return EventTypes.EVENT_VOLUME_CREATE;
    }

    @Override
    public String getEventDescription() {
        return "creating a shared volume reference";
    }

    @Override
    public void execute() throws ResourceAllocationException {
        Volume volume = references.create(sourceId, name);
        VolumeResponse response = _responseGenerator.createVolumeResponse(ResponseView.Full, volume);
        response.setResponseName(getCommandName());
        setResponseObject(response);
    }
}
