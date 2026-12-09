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
package com.cloud.vm.process;

import java.util.Map;
import java.util.Objects;

import javax.inject.Inject;

import org.apache.cloudstack.acl.RoleType;
import org.apache.cloudstack.acl.SecurityChecker.AccessType;
import org.apache.cloudstack.api.APICommand;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.BaseCmd;
import org.apache.cloudstack.api.BaseResponse;
import org.apache.cloudstack.api.Parameter;
import org.apache.cloudstack.api.ResponseObject;
import org.apache.cloudstack.api.ResponseObject.ResponseView;
import org.apache.cloudstack.api.command.user.iso.AttachIsoCmd;
import org.apache.cloudstack.api.command.user.vm.DeployVMCmd;
import org.apache.cloudstack.api.response.TemplateResponse;
import org.apache.cloudstack.api.response.UserVmResponse;
import org.apache.cloudstack.api.response.VmProcessCapabilityResponse;
import org.apache.cloudstack.api.response.ZoneResponse;
import org.apache.cloudstack.context.CallContext;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.serializer.Param;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.dao.AccountDao;
import com.cloud.vm.UserVmVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.dao.UserVmDao;
import com.cloud.vm.dao.VmIsoMapDao;
import com.google.gson.annotations.SerializedName;

public final class VmProcessToolsIsoCommands {
    private VmProcessToolsIsoCommands() { }

    public static class CatalogResponse extends BaseResponse implements ResponseObject {
        @SerializedName("catalog")
        @Param(description = "Tools ISO catalog information")
        private final Map<String, Object> catalog;

        public CatalogResponse(Map<String, Object> catalog) {
            this.catalog = catalog;
            setObjectName("catalog");
        }
    }

    @APICommand(name = "listVmProcessToolsIsos", description = "Lists Tools ISO slots and legacy references for a zone.",
            responseObject = CatalogResponse.class, requestHasSensitiveInfo = false, responseHasSensitiveInfo = false,
            authorized = {RoleType.Admin}, since = "4.23.0")
    public static class ListCatalog extends BaseCmd {
        @Inject private VmProcessToolsIsoRegistry registry;
        @Parameter(name = ApiConstants.ZONE_ID, type = CommandType.UUID, entityType = ZoneResponse.class, required = true,
                description = "Zone to inspect")
        private Long zoneId;

        @Override
        public void execute() {
            CatalogResponse response = new CatalogResponse(registry.catalog(zoneId));
            response.setResponseName(getCommandName());
            setResponseObject(response);
        }

        @Override
        public long getEntityOwnerId() {
            return Account.ACCOUNT_ID_SYSTEM;
        }
    }

    @APICommand(name = "updateVmProcessToolsIso", description = "Validates, activates or restores a Tools ISO for a zone.",
            responseObject = CatalogResponse.class, requestHasSensitiveInfo = false, responseHasSensitiveInfo = false,
            authorized = {RoleType.Admin}, since = "4.23.0")
    public static class ChangeCatalog extends BaseCmd {
        @Inject private VmProcessToolsIsoRegistry registry;
        @Parameter(name = ApiConstants.ZONE_ID, type = CommandType.UUID, entityType = ZoneResponse.class, required = true,
                description = "Zone where the ISO will be used")
        private Long zoneId;
        @Parameter(name = "family", type = CommandType.STRING, required = true, description = "Guest OS family")
        private String family;
        @Parameter(name = "action", type = CommandType.STRING, required = true, description = "validate, activate, restore or forget")
        private String action;
        @Parameter(name = "revision", type = CommandType.STRING, description = "Current active slot revision")
        private String revision;
        @Parameter(name = ApiConstants.ID, type = CommandType.UUID, entityType = TemplateResponse.class, description = "Registered candidate ISO")
        private Long isoId;
        @Parameter(name = "manifest", type = CommandType.STRING, length = 65536, description = "Approved release manifest.json")
        private String manifest;
        @Parameter(name = "sha256sums", type = CommandType.STRING, length = 65536, description = "Approved release SHA256SUMS")
        private String sha256sums;

        @Override
        public void execute() {
            CatalogResponse response = new CatalogResponse(registry.change(zoneId, family, action, revision, isoId, manifest, sha256sums));
            response.setResponseName(getCommandName());
            setResponseObject(response);
        }

        @Override
        public long getEntityOwnerId() {
            return Account.ACCOUNT_ID_SYSTEM;
        }
    }

    @APICommand(name = "attachVmProcessToolsIso", description = "Attaches the current verified Tools ISO to a running KVM instance.",
            responseObject = UserVmResponse.class, responseView = ResponseView.Restricted, requestHasSensitiveInfo = false,
            responseHasSensitiveInfo = true, authorized = {RoleType.Admin, RoleType.ResourceAdmin, RoleType.DomainAdmin, RoleType.User},
            since = "4.23.0")
    public static class Attach extends AttachIsoCmd {
        @Inject private VmProcessCapabilityServiceImpl capabilities;
        @Inject private VmProcessToolsIsoRegistry registry;
        @Inject private UserVmDao vms;
        @Inject private VmIsoMapDao isoSlots;
        @Inject private VMTemplateDao templates;
        @Inject private AccountManager accounts;
        @Inject private AccountDao accountDao;
        @Parameter(name = "revision", type = CommandType.STRING, required = true, description = "Selected Tools ISO catalog revision")
        private String revision;
        @Parameter(name = "osconfirmed", type = CommandType.BOOLEAN, description = "Caller verified the actual guest OS in the VM console")
        private Boolean osConfirmed;

        @Override
        public String getCommandName() {
            return "attachvmprocesstoolsisoresponse";
        }

        @Override
        public Boolean isForced() {
            return false;
        }

        @Override
        public void execute() {
            UserVmVO vm = vms.findById(getVirtualMachineId());
            if (vm == null || vm.getState() != VirtualMachine.State.Running) {
                throw new InvalidParameterValueException("Tools ISO installation requires a running VM.");
            }
            accounts.checkAccess(CallContext.current().getCallingAccount(), AccessType.OperateEntry, true, vm);
            VmProcessCapabilityResponse observation = capabilities.getCapabilities(vm.getId());
            Map<String, String> selected = observation.getToolsIso();
            if (selected == null) throw new InvalidParameterValueException("Tools ISO capabilities are unavailable.");
            VmProcessToolsIsoRegistry.requireAvailable(selected);
            if ("REGISTERED_OS".equals(selected.get("selectionSource")) && !Boolean.TRUE.equals(osConfirmed)) {
                throw new InvalidParameterValueException("Confirm the actual guest OS before attaching Tools.");
            }
            registry.withLock(() -> {
                UserVmVO currentVm = vms.findById(vm.getId());
                if (currentVm == null || currentVm.getState() != VirtualMachine.State.Running
                        || currentVm.getDataCenterId() != vm.getDataCenterId() || !Objects.equals(currentVm.getGuestOSId(), vm.getGuestOSId())
                        || !Objects.equals(currentVm.getHostId(), vm.getHostId())) {
                    throw new InvalidParameterValueException("VM placement or guest OS changed. Refresh Tools ISO information.");
                }
                VMTemplateVO iso = templates.findById(getId());
                Map<String, String> latest = registry.currentSelection(vm.getDataCenterId(), selected.get("isoFamily"));
                if (iso == null || !iso.getUuid().equals(selected.get("isoId")) || !iso.getUuid().equals(latest.get("isoId"))
                        || !revision.equals(selected.get("revision")) || !revision.equals(latest.get("revision"))) {
                    throw new InvalidParameterValueException("Tools ISO catalog changed. Refresh it and try again.");
                }
                accounts.checkAccess(CallContext.current().getCallingAccount(), null, false, iso, currentVm);
                accounts.checkAccess(accountDao.findById(currentVm.getAccountId()), null, false, iso, currentVm);
                var additional = isoSlots.listByVmId(currentVm.getId());
                if (getId().equals(currentVm.getIsoId()) || additional.stream().anyMatch(row -> getId().equals(row.getIsoId()))) {
                    UserVmResponse response = _responseGenerator.createUserVmResponse(getResponseView(), "virtualmachine", currentVm).get(0);
                    response.setResponseName(DeployVMCmd.getResultObjectName());
                    setResponseObject(response);
                } else {
                    super.execute();
                }
                return null;
            });
        }
    }
}
