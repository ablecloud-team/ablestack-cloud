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

import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.BaseResponseWithTagInformation;
import org.apache.cloudstack.api.EntityReference;
import org.apache.cloudstack.storage.sharedfs.SharedFS;

import com.cloud.serializer.Param;
import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.List;


@EntityReference(value = SharedFS.class)
public class SharedFSResponse extends BaseResponseWithTagInformation implements ControlledViewEntityResponse {
    @SerializedName("bootrecovery")
    @Param(description = "Cached boot recovery summary; open the recovery tab for current observations")
    private com.google.gson.JsonObject bootRecovery;
    public void setBootRecovery(com.google.gson.JsonObject value) { bootRecovery = value; }


    @SerializedName(ApiConstants.ID)
    @Param(description = "ID of the shared filesystem")
    private String id;
    public String getId() { return id; }

    @SerializedName(ApiConstants.NAME)
    @Param(description = "name of the shared filesystem")
    private String name;

    @SerializedName(ApiConstants.DESCRIPTION)
    @Param(description = "description of the shared filesystem")
    private String description;

    @SerializedName(ApiConstants.ZONE_ID)
    @Param(description = "ID of the availability zone")
    private String zoneId;

    @SerializedName(ApiConstants.ZONE_NAME)
    @Param(description = "Name of the availability zone")
    private String zoneName;

    @SerializedName(ApiConstants.VIRTUAL_MACHINE_ID)
    @Param(description = "ID of the storage fs vm")
    private String virtualMachineId;

    @SerializedName(ApiConstants.VIRTUAL_MACHINE_STATE)
    @Param(description = "ID of the storage fs vm")
    private String virtualMachineState;

    @SerializedName(ApiConstants.VOLUME_NAME)
    @Param(description = "name of the storage fs data volume")
    private String volumeName;

    @SerializedName(ApiConstants.VOLUME_ID)
    @Param(description = "ID of the storage fs data volume")
    private String volumeId;

    @SerializedName(ApiConstants.STORAGE)
    @Param(description = "name of the storage pool hosting the data volume")
    private String storagePoolName;

    @SerializedName(ApiConstants.STORAGE_ID)
    @Param(description = "ID of the storage pool hosting the data volume")
    private String storagePoolId;

    @SerializedName("capacity")
    @Param(description = "Unique attached DATA provisioning and observed filesystem usage")
    private SharedFSCapacityResponse capacity;
    public void setCapacity(SharedFSCapacityResponse value) { capacity = value; }

    @SerializedName(ApiConstants.SIZE)
    @Param(description = "size of the shared filesystem")
    private Long size;

    @SerializedName(ApiConstants.SIZEGB)
    @Param(description = "size of the shared filesystem in GiB")
    private String sizeGB;

    @SerializedName(ApiConstants.DISK_OFFERING_ID)
    @Param(description = "disk offering ID for the shared filesystem")
    private String diskOfferingId;

    @SerializedName("diskofferingname")
    @Param(description = "disk offering for the shared filesystem")
    private String diskOfferingName;

    @SerializedName("iscustomdiskoffering")
    @Param(description = "disk offering for the shared filesystem has custom size")
    private Boolean isCustomDiskOffering;

    @SerializedName("diskofferingdisplaytext")
    @Param(description = "disk offering display text for the shared filesystem")
    private String diskOfferingDisplayText;

    @SerializedName(ApiConstants.SERVICE_OFFERING_ID)
    @Param(description = "service offering ID for the shared filesystem")
    private String serviceOfferingId;

    @SerializedName("serviceofferingname")
    @Param(description = "service offering for the shared filesystem")
    private String serviceOfferingName;

    @SerializedName(ApiConstants.NETWORK_ID)
    @Param(description = "Network ID of the shared filesystem")
    private String networkId;

    @SerializedName(ApiConstants.NETWORK_NAME)
    @Param(description = "Network name of the shared filesystem")
    private String networkName;

    @SerializedName("networkmode")
    @Param(description = "SharedFS VM network addressing mode")
    private String networkMode;

    @SerializedName("ipcidr")
    @Param(description = "requested static IPv4 address and prefix")
    private String ipCidr;

    @SerializedName(ApiConstants.IP_ADDRESS)
    @Param(description = "requested static IPv4 address")
    private String ipAddress;

    @SerializedName(ApiConstants.CIDR)
    @Param(description = "requested static IPv4 CIDR")
    private String cidr;

    @SerializedName(ApiConstants.GATEWAY)
    @Param(description = "requested static IPv4 gateway")
    private String gateway;

    @SerializedName(ApiConstants.DNS1)
    @Param(description = "requested primary DNS server")
    private String dns1;

    @SerializedName(ApiConstants.DNS2)
    @Param(description = "requested secondary DNS server")
    private String dns2;

    @SerializedName(ApiConstants.NIC)
    @Param(description = "the list of nics associated with the shared filesystem", responseObject = NicResponse.class)
    private List<NicResponse> nics;

    @SerializedName(ApiConstants.PATH)
    @Param(description = "path to mount the shared filesystem")
    private String path;

    @SerializedName(ApiConstants.STATE)
    @Param(description = "the state of the shared filesystem")
    private String state;

    @SerializedName(ApiConstants.PROVIDER)
    @Param(description = "the shared filesystem provider")
    private String provider;

    @SerializedName(ApiConstants.FILESYSTEM)
    @Param(description = "the filesystem format")
    private String filesystem;

    @SerializedName(ApiConstants.ACCOUNT)
    @Param(description = "the account associated with the shared filesystem")
    private String accountName;

    @SerializedName(ApiConstants.PROJECT_ID)
    @Param(description = "the project ID of the shared filesystem")
    private String projectId;

    @SerializedName(ApiConstants.PROJECT)
    @Param(description = "the project name of the shared filesystem")
    private String projectName;

    @SerializedName(ApiConstants.DOMAIN_ID)
    @Param(description = "the ID of the domain associated with the shared filesystem")
    private String domainId;

    @SerializedName(ApiConstants.DOMAIN)
    @Param(description = "the domain associated with the shared filesystem")
    private String domainName;

    @SerializedName(ApiConstants.DOMAIN_PATH)
    @Param(description = "path of the domain to which the shared filesystem")
    private String domainPath;

    @SerializedName(ApiConstants.PROVISIONINGTYPE)
    @Param(description = "provisioning type used in the shared filesystem")
    private String provisioningType;

    @SerializedName(ApiConstants.DISK_IO_READ)
    @Param(description = "the read (IO) of disk on the shared filesystem")
    private Long diskIORead;

    @SerializedName(ApiConstants.DISK_IO_WRITE)
    @Param(description = "the write (IO) of disk on the shared filesystem")
    private Long diskIOWrite;

    @SerializedName(ApiConstants.DISK_KBS_READ)
    @Param(description = "the shared filesystem's disk read in KiB")
    private Long diskKbsRead;

    @SerializedName(ApiConstants.DISK_KBS_WRITE)
    @Param(description = "the shared filesystem's disk write in KiB")
    private Long diskKbsWrite;

    @SerializedName(ApiConstants.VIRTUAL_SIZE)
    @Param(description = "the bytes allocated")
    private Long virtualSize;

    @SerializedName(ApiConstants.PHYSICAL_SIZE)
    @Param(description = "the bytes actually consumed on disk")
    private Long physicalSize;

    @SerializedName(ApiConstants.UTILIZATION)
    @Param(description = "the disk utilization")
    private String utilization;

    @SerializedName("creationrequestid") @Param(description = "Owner-scoped initial creation request UUID")
    private String creationRequestId;
    @SerializedName("creationstage") @Param(description = "Durable initial allocation stage")
    private String creationStage;
    @SerializedName("backingmode") @Param(description = "NEW or EXISTING initial backing")
    private String backingMode;
    @SerializedName("expectedfilesystem") @Param(description = "Requested format expectation")
    private String expectedFilesystem;
    @SerializedName("observedfilesystem") @Param(description = "Filesystem verified with its UUID and volume identity")
    private String observedFilesystem;
    @SerializedName("creationjobid") @Param(description = "Latest initial preparation job UUID")
    private String creationJobId;
    @SerializedName("creationerrorcode") @Param(description = "Safe initial preparation error code")
    private String creationErrorCode;
    @SerializedName("preparation") @Param(description="Last observed initial DATA preparation snapshot")
    private java.util.Map<String,Object> preparation;
    @SerializedName("csievidence")
    @Param(description = "JSON evidence of CSI creation and committed DATA mappings. Does not attest client I/O.")
    private String csiEvidence;

    public void setCsiEvidence(String value) {
        csiEvidence = value;
    }

    public void setCreation(SharedFS sharedFS) {
        if (sharedFS == null || sharedFS.getCreationContext() == null) return;
        creationRequestId = sharedFS.getCreationRequestId();
        try {
            org.apache.cloudstack.storage.sharedfs.SharedFSCreationContext c = org.apache.cloudstack.storage.sharedfs.SharedFSCreationContext.read(sharedFS.getCreationContext());
            if (c == null) return;
            if (c.preparation != null) preparation = new com.google.gson.Gson().fromJson(c.preparation, java.util.Map.class);
            creationStage = c.phase;
            backingMode = c.existing ? "EXISTING" : "NEW";
            creationJobId = c.lastJobUuid;
            expectedFilesystem = c.expectedFilesystem; observedFilesystem = c.observedFilesystem; creationErrorCode = c.errorCode;
        } catch (org.apache.cloudstack.storage.sharedfs.SharedFSCreationContext.InvalidJournalException e) {
            creationStage = "CORRUPT";
            creationErrorCode = org.apache.cloudstack.storage.sharedfs.SharedFSCreationContext.INVALID_JOURNAL;
        }
    }

    @Override
    public void setAccountName(String accountName) {
        this.accountName = accountName;
    }

    @Override
    public void setProjectId(String projectId) {
        this.projectId = projectId;
    }

    @Override
    public void setProjectName(String projectName) {
        this.projectName = projectName;
    }

    @Override
    public void setDomainId(String domainId) {
        this.domainId = domainId;
    }

    @Override
    public void setDomainName(String domainName) {
        this.domainName = domainName;
    }

    @Override
    public void setDomainPath(String domainPath) {
        this.domainPath = domainPath;
    }

    public void setId(String id) {
        this.id = id;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setZoneId(String zoneId) {
        this.zoneId = zoneId;
    }

    public void setZoneName(String zoneName) {
        this.zoneName = zoneName;
    }

    public void setVirtualMachineId(String virtualMachineId) {
        this.virtualMachineId = virtualMachineId;
    }

    public void setState(String state) {
        this.state = state;
    }

    public void setVolumeId(String volumeId) {
        this.volumeId = volumeId;
    }

    public void setNetworkId(String networkId) {
        this.networkId = networkId;
    }

    public void setNetworkName(String networkName) {
        this.networkName = networkName;
    }

    public void setNetworkMode(String networkMode) {
        this.networkMode = networkMode;
    }

    public void setIpCidr(String ipCidr) {
        this.ipCidr = ipCidr;
    }

    public void setIpAddress(String ipAddress) {
        this.ipAddress = ipAddress;
    }

    public void setCidr(String cidr) {
        this.cidr = cidr;
    }

    public void setGateway(String gateway) {
        this.gateway = gateway;
    }

    public void setDns1(String dns1) {
        this.dns1 = dns1;
    }

    public void setDns2(String dns2) {
        this.dns2 = dns2;
    }

    public List<NicResponse> getNics() {
        return nics;
    }

    public void addNic(NicResponse nic) {
        if (this.nics == null) {
            this.nics = new ArrayList<>();
        }
        this.nics.add(nic);
    }

    public void setSize(Long size) {
        this.size = size;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public void setVolumeName(String volumeName) {
        this.volumeName = volumeName;
    }

    public void setStoragePoolName(String storagePoolName) {
        this.storagePoolName = storagePoolName;
    }

    public void setStoragePoolId(String storagePoolId) {
        this.storagePoolId = storagePoolId;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public void setFilesystem(String filesystem) {
        this.filesystem = filesystem;
    }

    public void setSizeGB(Long size) {
        if (size != null) {
            this.sizeGB = String.format("%.2f GiB", size / (1024.0 * 1024.0 * 1024.0));
        }
    }

    public void setDiskOfferingId(String diskOfferingId) {
        this.diskOfferingId = diskOfferingId;
    }

    public void setDiskOfferingName(String diskOfferingName) {
        this.diskOfferingName = diskOfferingName;
    }

    public void setDiskOfferingDisplayText(String diskOfferingDisplayText) {
        this.diskOfferingDisplayText = diskOfferingDisplayText;
    }

    public void setServiceOfferingId(String serviceOfferingId) {
        this.serviceOfferingId = serviceOfferingId;
    }

    public void setServiceOfferingName(String serviceOfferingName) {
        this.serviceOfferingName = serviceOfferingName;
    }

    public void setProvisioningType(String provisioningType) {
        this.provisioningType = provisioningType;
    }

    public void setDiskIORead(Long diskIORead) {
        this.diskIORead = diskIORead;
    }

    public void setDiskIOWrite(Long diskIOWrite) {
        this.diskIOWrite = diskIOWrite;
    }

    public void setDiskKbsRead(Long diskKbsRead) {
        this.diskKbsRead = diskKbsRead;
    }

    public void setDiskKbsWrite(Long diskKbsWrite) {
        this.diskKbsWrite = diskKbsWrite;
    }

    public void setVirtualSize(Long virtualSize) {
        this.virtualSize = virtualSize;
    }

    public void setPhysicalSize(Long physicalSize) {
        this.physicalSize = physicalSize;
    }

    public void setUtilization(String utilization) {
        this.utilization = utilization;
    }

    public void setIsCustomDiskOffering(Boolean isCustomDiskOffering) {
        this.isCustomDiskOffering = isCustomDiskOffering;
    }

    public void setVirtualMachineState(String virtualMachineState) {
        this.virtualMachineState = virtualMachineState;
    }
}
