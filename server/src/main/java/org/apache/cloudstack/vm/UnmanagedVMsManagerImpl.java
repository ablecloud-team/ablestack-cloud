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

package org.apache.cloudstack.vm;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.AblestackN2KCleanupCommand;
import com.cloud.agent.api.AblestackSourceGuestCredentials;
import com.cloud.agent.api.AblestackN2KConvertInstanceCommand;
import com.cloud.agent.api.AblestackN2KStatusAnswer;
import com.cloud.agent.api.AblestackN2KStatusCommand;
import com.cloud.agent.api.AblestackV2KConvertInstanceCommand;
import com.cloud.agent.api.AblestackV2KListVmwareVmsAnswer;
import com.cloud.agent.api.AblestackV2KListVmwareVmsCommand;
import com.cloud.agent.api.AblestackV2KStatusAnswer;
import com.cloud.agent.api.AblestackV2KStatusCommand;
import com.cloud.agent.api.AblestackV2KUndefineDomainCommand;
import com.cloud.agent.api.CheckConvertInstanceAnswer;
import com.cloud.agent.api.CheckConvertInstanceCommand;
import com.cloud.agent.api.CheckVolumeAnswer;
import com.cloud.agent.api.CheckVolumeCommand;
import com.cloud.agent.api.Command;
import com.cloud.agent.api.CleanupConvertedInstanceDisksCommand;
import com.cloud.agent.api.ConvertInstanceAnswer;
import com.cloud.agent.api.ConvertInstanceCommand;
import com.cloud.agent.api.CopyRemoteVolumeAnswer;
import com.cloud.agent.api.CopyRemoteVolumeCommand;
import com.cloud.agent.api.GetRemoteVmsAnswer;
import com.cloud.agent.api.GetRemoteVmsCommand;
import com.cloud.agent.api.GetUnmanagedInstancesAnswer;
import com.cloud.agent.api.GetUnmanagedInstancesCommand;
import com.cloud.agent.api.ImportConvertedInstanceAnswer;
import com.cloud.agent.api.ImportConvertedInstanceCommand;
import com.cloud.agent.api.PrepareUnmanageVMInstanceAnswer;
import com.cloud.agent.api.PrepareUnmanageVMInstanceCommand;
import com.cloud.agent.api.to.DataStoreTO;
import com.cloud.agent.api.to.RemoteInstanceTO;
import com.cloud.agent.api.to.StorageFilerTO;
import com.cloud.configuration.Config;
import com.cloud.configuration.Resource;
import com.cloud.dc.DataCenter;
import com.cloud.domain.DomainVO;
import com.cloud.domain.dao.DomainDao;
import com.cloud.dc.DataCenterVO;
import com.cloud.dc.VmwareDatacenterVO;
import com.cloud.dc.dao.ClusterDao;
import com.cloud.dc.dao.DataCenterDao;
import com.cloud.dc.dao.VmwareDatacenterDao;
import com.cloud.deploy.DataCenterDeployment;
import com.cloud.deploy.DeployDestination;
import com.cloud.deploy.DeploymentPlanner;
import com.cloud.deploy.DeploymentPlanningManager;
import com.cloud.event.ActionEvent;
import com.cloud.event.ActionEventUtils;
import com.cloud.event.EventTypes;
import com.cloud.event.EventVO;
import com.cloud.event.UsageEventUtils;
import com.cloud.exception.AgentUnavailableException;
import com.cloud.exception.InsufficientAddressCapacityException;
import com.cloud.exception.InsufficientCapacityException;
import com.cloud.exception.InsufficientVirtualNetworkCapacityException;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.OperationTimedoutException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.exception.UnsupportedServiceException;
import com.cloud.host.Host;
import com.cloud.host.HostVO;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor;
import com.cloud.hypervisor.HypervisorGuru;
import com.cloud.hypervisor.HypervisorGuruManager;
import com.cloud.network.Network;
import com.cloud.network.NetworkModel;
import com.cloud.network.Networks;
import com.cloud.network.PhysicalNetwork;
import com.cloud.network.dao.NetworkDao;
import com.cloud.network.dao.NetworkVO;
import com.cloud.network.dao.PhysicalNetworkDao;
import com.cloud.offering.DiskOffering;
import com.cloud.offering.NetworkOffering;
import com.cloud.offering.ServiceOffering;
import com.cloud.offerings.NetworkOfferingVO;
import com.cloud.offerings.dao.NetworkOfferingDao;
import com.cloud.resourcelimit.CheckedReservation;
import com.cloud.resourcelimit.ReservationHelper;
import org.apache.cloudstack.resourcelimit.Reserver;
import com.cloud.org.Cluster;
import com.cloud.resource.ResourceManager;
import com.cloud.resource.ResourceState;
import com.cloud.serializer.GsonHelper;
import com.cloud.server.ManagementService;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.GuestOS;
import com.cloud.storage.GuestOSHypervisor;
import com.cloud.storage.GuestOSVO;
import com.cloud.storage.ScopeType;
import com.cloud.storage.Snapshot;
import com.cloud.storage.SnapshotVO;
import com.cloud.storage.Storage;
import com.cloud.storage.StoragePool;
import com.cloud.storage.StoragePoolStatus;
import com.cloud.storage.VMTemplateStoragePoolVO;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeApiService;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.StoragePoolTagsDao;
import com.cloud.storage.dao.GuestOSDao;
import com.cloud.storage.dao.GuestOSHypervisorDao;
import com.cloud.storage.dao.SnapshotDao;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.storage.dao.VMTemplatePoolDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.template.VirtualMachineTemplate;
import com.cloud.user.Account;
import com.cloud.user.AccountService;
import com.cloud.user.ResourceLimitService;
import com.cloud.user.UserVO;
import com.cloud.user.dao.UserDao;
import com.cloud.uservm.UserVm;
import com.cloud.utils.LogUtils;
import com.cloud.utils.Pair;
import com.cloud.utils.UuidUtils;
import com.cloud.utils.DateUtil;
import com.cloud.utils.concurrency.NamedThreadFactory;
import com.cloud.utils.db.EntityManager;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.ImportVMTaskVO;
import com.cloud.utils.net.NetUtils;
import com.cloud.utils.server.ServerProperties;
import com.cloud.vm.DiskProfile;
import com.cloud.vm.NicProfile;
import com.cloud.vm.NicVO;
import com.cloud.vm.UserVmManager;
import com.cloud.vm.UserVmVO;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.VirtualMachineManager;
import com.cloud.vm.VirtualMachineProfile;
import com.cloud.vm.VirtualMachineProfileImpl;
import com.cloud.vm.VmDetailConstants;
import com.cloud.vm.dao.NicDao;
import com.cloud.vm.dao.ImportVMTaskDao;
import com.cloud.vm.dao.UserVmDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;
import com.cloud.vm.dao.VMInstanceDao;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import org.apache.cloudstack.acl.ControlledEntity;
import org.apache.cloudstack.acl.apikeypair.ApiKeyPair;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.ApiErrorCode;
import org.apache.cloudstack.api.ResponseGenerator;
import org.apache.cloudstack.api.ResponseObject;
import org.apache.cloudstack.api.ServerApiException;
import org.apache.cloudstack.config.ApiServiceConfiguration;
import org.apache.cloudstack.api.command.admin.vm.ExecuteImportVMTaskActionCmd;
import org.apache.cloudstack.api.command.admin.vm.ImportUnmanagedInstanceCmd;
import org.apache.cloudstack.api.command.admin.vm.AblestackMigrationImportCmd;
import org.apache.cloudstack.api.command.admin.vm.ImportUnmanagedInstanceForAblestackN2KCmd;
import org.apache.cloudstack.api.command.admin.vm.ImportUnmanagedInstanceForAblestackV2KCmd;
import org.apache.cloudstack.api.command.admin.vm.ImportVmCmd;
import org.apache.cloudstack.api.command.admin.vm.ListImportVMTaskEventsCmd;
import org.apache.cloudstack.api.command.admin.vm.ListImportVMTasksCmd;
import org.apache.cloudstack.api.command.admin.vm.ListImportWorkspaceTasksCmd;
import org.apache.cloudstack.api.command.admin.vm.ListMigrationSourceCredentialsCmd;
import org.apache.cloudstack.api.command.admin.vm.RegisterMigrationSourceCredentialCmd;
import org.apache.cloudstack.api.command.admin.vm.UpdateMigrationSourceCredentialCmd;
import org.apache.cloudstack.api.command.admin.vm.TestMigrationSourceCredentialCmd;
import org.apache.cloudstack.api.command.admin.vm.DeleteMigrationSourceCredentialCmd;
import org.apache.cloudstack.api.command.admin.vm.ListUnmanagedInstancesCmd;
import org.apache.cloudstack.api.command.admin.vm.ListVmsForImportCmd;
import org.apache.cloudstack.api.command.admin.vm.PreflightAblestackVmImportCmd;
import org.apache.cloudstack.api.command.admin.vm.UnmanageVMInstanceCmd;
import org.apache.cloudstack.api.response.AblestackVmImportPreflightResponse;
import org.apache.cloudstack.api.response.ListResponse;
import org.apache.cloudstack.api.response.UnmanagedInstanceResponse;
import org.apache.cloudstack.api.response.UserVmResponse;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.managed.context.ManagedContextRunnable;
import org.apache.cloudstack.reservation.dao.ReservationDao;
import org.apache.cloudstack.engine.orchestration.service.NetworkOrchestrationService;
import org.apache.cloudstack.engine.orchestration.service.VolumeOrchestrationService;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.dao.ConfigurationDao;
import org.apache.cloudstack.storage.datastore.db.ImageStoreDao;
import org.apache.cloudstack.storage.datastore.db.ImageStoreVO;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import org.apache.cloudstack.storage.volume.VolumeOnStorageTO;
import org.apache.cloudstack.storage.volume.VolumeImportSourceLock;
import org.apache.cloudstack.storage.volume.VolumeImportUnmanageService;
import org.apache.cloudstack.utils.security.MoldRootCaCertIssuer;
import org.apache.cloudstack.utils.volume.VirtualMachineDiskInfo;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.collections.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.inject.Inject;
import java.io.File;
import java.lang.reflect.Type;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.apache.cloudstack.api.ApiConstants.MAX_IOPS;
import static org.apache.cloudstack.api.ApiConstants.MIN_IOPS;
import static org.apache.cloudstack.storage.volume.VolumeImportUnmanageService.AllowImportVolumeWithBackingFile;
import static org.apache.cloudstack.vm.ImportVmTask.Step.CloningInstance;
import static org.apache.cloudstack.vm.ImportVmTask.Step.Completed;
import static org.apache.cloudstack.vm.ImportVmTask.Step.ConvertingInstance;
import static org.apache.cloudstack.vm.ImportVmTask.Step.Importing;

public class UnmanagedVMsManagerImpl implements UnmanagedVMsManager {
    @Inject
    private MigrationSourceProfiles sourceProfiles;

    @Override
    public void verifyMigrationSourceConnection(MigrationSourceCredential credential, Long zoneId) {
        if ("nutanix".equals(credential.getProvider())) {
            sourceAdapter(credential).listVms(credential.getEndpoint(), credential.getUsername(), credential.getPassword(), "v3", credential.isInsecure());
            return;
        }
        Long zone = zoneId;
        if (zone == null) {
            zone = dataCenterDao.listAll().stream().map(DataCenterVO::getId).findFirst()
                    .orElseThrow(() -> new InvalidParameterValueException("Select a destination zone"));
        }
        if (dataCenterDao.findById(zone) == null) throw new InvalidParameterValueException("Select a destination zone");
        if ("vmware".equals(credential.getProvider())) {
            HostVO worker = selectAblestackV2KInventoryHost(null, zone);
            VmwareSourceConnection connection = new VmwareSourceConnection(credential.getEndpoint(), credential.getDatacenter(),
                    credential.getUsername(), credential.getPassword(), credential);
            listVmwareVmsWithAblestackV2K(worker, connection, null, null, 0L, 1L);
        } else {
            getRemoteVmsOnKVMHost(zone, credential.getEndpoint(), credential.getUsername(), credential.getPassword(), credential);
        }
    }

    private NutanixSourceAdapter sourceAdapter(MigrationSourceCredential credential) {
        return credential == null ? new NutanixSourceAdapter() : new NutanixSourceAdapter(credential.getTrust());
    }

    protected Logger logger = LogManager.getLogger(UnmanagedVMsManagerImpl.class);
    private static final long OTHER_LINUX_64_GUEST_OS_ID = 99;
    private static final List<Hypervisor.HypervisorType> importUnmanagedInstancesSupportedHypervisors =
            Arrays.asList(Hypervisor.HypervisorType.VMware, Hypervisor.HypervisorType.KVM);

    private static final List<Storage.StoragePoolType> forceConvertToPoolAllowedTypes =
            Arrays.asList(Storage.StoragePoolType.NetworkFilesystem, Storage.StoragePoolType.Filesystem,
                    Storage.StoragePoolType.SharedMountPoint, Storage.StoragePoolType.RBD);
    private static final String DETAIL_VDDK_TRANSPORTS = "vddk.transports";
    private static final String DETAIL_VDDK_THUMBPRINT = "vddk.thumbprint";
    protected static final long ABLESTACK_V2K_STATUS_POLL_INTERVAL_MS = 10_000L;
    private static final String ABLESTACK_V2K_TARGET_DISK_TIMESTAMP_FORMAT = "yyyyMMddHHmm";
    private static final String ABLESTACK_N2K_WORKDIR_TIMESTAMP_FORMAT = "yyyyMMddHHmmss";
    private static final String V2K_STATUS_PREFIX = "[V2K] ";
    private static final String N2K_STATUS_PREFIX = "[N2K] ";
    private static final String ABLESTACK_CLOUD_TARGET_PROVIDER = "ablestack-cloud";
    private static final String DEFAULT_CLOUD_CPU_SPEED = "1000";
    private static final long ABLESTACK_N2K_DEFAULT_RETENTION_SECONDS = 1_209_600L;
    private static final String TASK_ACTION_PHASE2 = ImportVmTask.Action.Phase2.getValue();
    private static final String TASK_ACTION_RESUME = ImportVmTask.Action.Resume.getValue();
    private static final String TASK_ACTION_RETRY_FROM_START = ImportVmTask.Action.RetryFromStart.getValue();
    private final ExecutorService ablestackV2KPhase2MonitorExecutor =
            Executors.newCachedThreadPool(new NamedThreadFactory("AblestackV2K-Phase2-Monitor"));
    private final Set<String> ablestackV2KPhase2MonitoringTasks = ConcurrentHashMap.newKeySet();
    private final Set<String> ablestackN2KPhase2MonitoringTasks = ConcurrentHashMap.newKeySet();
    private final Set<String> ablestackV2KImportFinalizationInProgressTasks = ConcurrentHashMap.newKeySet();

    ConfigKey<Boolean> ConvertVmwareInstanceToKvmExtraParamsAllowed = new ConfigKey<>(Boolean.class,
            "convert.vmware.instance.to.kvm.extra.params.allowed",
            "Advanced",
            "false",
            "Disabled by default. If enabled, allows extra parameters to be passed to the virt-v2v binary on KVM conversion hosts",
            true,
            ConfigKey.Scope.Global,
            null);

    ConfigKey<String> ConvertVmwareInstanceToKvmExtraParamsAllowedList = new ConfigKey<>(ConfigKey.CATEGORY_ADVANCED,
            String.class,
            "convert.vmware.instance.to.kvm.extra.params.allowed.list",
            "",
            "Comma separated list of allowed extra parameters to be passed to the virt-v2v binary on KVM conversion hosts",
            true,
            ConfigKey.Kind.CSV,
            null);

    @Inject
    private AgentManager agentManager;
    @Inject
    private DataCenterDao dataCenterDao;
    @Inject
    private DomainDao domainDao;
    @Inject
    private ClusterDao clusterDao;
    @Inject
    private HostDao hostDao;
    @Inject
    private AccountService accountService;
    @Inject
    private UserDao userDao;
    @Inject
    private VMTemplateDao templateDao;
    @Inject
    private VMTemplatePoolDao templatePoolDao;
    @Inject
    private VolumeImportUnmanageService volumeImportService;
    @Inject
    private ServiceOfferingDao serviceOfferingDao;
    @Inject
    private ImportVMTaskDao importVMTaskDao;
    @Inject
    private DiskOfferingDao diskOfferingDao;
    @Inject
    private StoragePoolTagsDao storagePoolTagsDao;
    @Inject
    private ResourceManager resourceManager;
    @Inject
    private ResourceLimitService resourceLimitService;
    @Inject
    private ReservationDao reservationDao;
    @Inject
    private VMInstanceDetailsDao vmInstanceDetailsDao;
    @Inject
    private UserVmManager userVmManager;
    @Inject
    private ResponseGenerator responseGenerator;
    @Inject
    private VolumeOrchestrationService volumeManager;
    @Inject
    private VolumeDao volumeDao;
    @Inject
    private PrimaryDataStoreDao primaryDataStoreDao;
    @Inject
    private NetworkDao networkDao;
    @Inject
    private NetworkOrchestrationService networkOrchestrationService;
    @Inject
    private VMInstanceDao vmDao;
    @Inject
    private VolumeApiService volumeApiService;
    @Inject
    private DeploymentPlanningManager deploymentPlanningManager;
    @Inject
    private VirtualMachineManager virtualMachineManager;
    @Inject
    private ManagementService managementService;
    @Inject
    private NicDao nicDao;
    @Inject
    private NetworkModel networkModel;
    @Inject
    private ConfigurationDao configurationDao;
    @Inject
    private GuestOSDao guestOSDao;
    @Inject
    private GuestOSHypervisorDao guestOSHypervisorDao;
    @Inject
    private SnapshotDao snapshotDao;
    @Inject
    private UserVmDao userVmDao;
    @Inject
    private NetworkOfferingDao networkOfferingDao;
    @Inject
    EntityManager entityMgr;
    @Inject
    private NetworkOrchestrationService networkMgr;
    @Inject
    private PhysicalNetworkDao physicalNetworkDao;
    @Inject
    private StoragePoolHostDao storagePoolHostDao;
    @Inject
    private HypervisorGuruManager hypervisorGuruManager;
    @Inject
    private VmwareDatacenterDao vmwareDatacenterDao;
    @Inject
    private ImageStoreDao imageStoreDao;
    @Inject
    private DataStoreManager dataStoreManager;
    @Inject
    private ImportVmTasksManager importVmTasksManager;

    protected Gson gson;

    public UnmanagedVMsManagerImpl() {
        gson = GsonHelper.getGsonLogger();
    }

    private VMTemplateVO createDefaultDummyVmImportTemplate(boolean isKVM) {
        String templateName = (isKVM) ? KVM_VM_IMPORT_DEFAULT_TEMPLATE_NAME : VM_IMPORT_DEFAULT_TEMPLATE_NAME;
        VMTemplateVO template = null;
        try {
            template = VMTemplateVO.createSystemRaw(templateDao.getNextInSequence(Long.class, "id"), templateName, templateName, true,
                    "", true, 64, Account.ACCOUNT_ID_SYSTEM, "",
                    "VM Import Default Template", false, OTHER_LINUX_64_GUEST_OS_ID, Hypervisor.HypervisorType.KVM);
            template.setState(VirtualMachineTemplate.State.Inactive);
            template.setDynamicallyScalable(true);
            template = templateDao.persist(template);
            if (template == null) {
                return null;
            }
            templateDao.remove(template.getId());
            template = templateDao.findByName(templateName);
        } catch (Exception e) {
            logger.error("Unable to create default dummy template for VM import", e);
        }
        return template;
    }

    private List<String> getAdditionalNameFilters(Cluster cluster) {
        List<String> additionalNameFilter = new ArrayList<>();
        if (cluster == null) {
            return additionalNameFilter;
        }
        if (cluster.getHypervisorType() == Hypervisor.HypervisorType.VMware) {
            // VMWare considers some templates as VM and they are not filtered by VirtualMachineMO.isTemplate()
            List<VMTemplateStoragePoolVO> templates = templatePoolDao.listAll();
            for (VMTemplateStoragePoolVO template : templates) {
                additionalNameFilter.add(template.getInstallPath());
            }

            // VMWare considers some removed volumes as VM
            List<VolumeVO> volumes = volumeDao.findIncludingRemovedByZone(cluster.getDataCenterId());
            for (VolumeVO volumeVO : volumes) {
                if (volumeVO.getRemoved() == null) {
                    continue;
                }
                if (StringUtils.isEmpty(volumeVO.getChainInfo())) {
                    continue;
                }
                List<String> volumeFileNames = new ArrayList<>();
                try {
                    VirtualMachineDiskInfo diskInfo = gson.fromJson(volumeVO.getChainInfo(), VirtualMachineDiskInfo.class);
                    String[] files = diskInfo.getDiskChain();
                    if (files.length == 1) {
                        continue;
                    }
                    boolean firstFile = true;
                    for (final String file : files) {
                        if (firstFile) {
                            firstFile = false;
                            continue;
                        }
                        String path = file;
                        String[] split = path.split(" ");
                        path = split[split.length - 1];
                        split = path.split("/");
                        path = split[split.length - 1];
                        split = path.split("\\.");
                        path = split[0];
                        if (StringUtils.isNotEmpty(path)) {
                            if (!additionalNameFilter.contains(path)) {
                                volumeFileNames.add(path);
                            }
                            if (path.contains("-")) {
                                split = path.split("-");
                                path = split[0];
                                if (StringUtils.isNotEmpty(path) && !path.equals("ROOT") && !additionalNameFilter.contains(path)) {
                                    volumeFileNames.add(path);
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    logger.warn("Unable to find volume file name for volume: {} while adding filters unmanaged VMs", volumeVO, e);
                }
                if (!volumeFileNames.isEmpty()) {
                    additionalNameFilter.addAll(volumeFileNames);
                }
            }
        }
        return additionalNameFilter;
    }

    private List<String> getHostsManagedVms(List<HostVO> hosts) {
        if (CollectionUtils.isEmpty(hosts)) {
            return new ArrayList<>();
        }
        List<VMInstanceVO> instances = vmDao.listByHostOrLastHostOrHostPod(hosts.stream().map(HostVO::getId).collect(Collectors.toList()), hosts.get(0).getPodId());
        List<String> managedVms = instances.stream().map(VMInstanceVO::getInstanceName).collect(Collectors.toList());
        return managedVms;
    }

    private boolean hostSupportsServiceOfferingAndTemplate(HostVO host, ServiceOffering serviceOffering, VirtualMachineTemplate template) {
        if (StringUtils.isAllEmpty(serviceOffering.getHostTag(), template.getTemplateTag())) {
            return true;
        }
        hostDao.loadHostTags(host);
        return host.checkHostServiceOfferingAndTemplateTags(serviceOffering, template, UserVmManager.getStrictHostTags());
    }

    private boolean storagePoolSupportsDiskOffering(StoragePool pool, DiskOffering diskOffering) {
        if (pool == null) {
            return false;
        }
        if (diskOffering == null) {
            return false;
        }
        return volumeApiService.doesStoragePoolSupportDiskOffering(pool, diskOffering);
    }

    private ServiceOfferingVO getUnmanagedInstanceServiceOffering(final UnmanagedInstanceTO instance, ServiceOfferingVO serviceOffering, final Account owner, final DataCenter zone, final Map<String, String> details, Hypervisor.HypervisorType hypervisorType)
            throws ServerApiException, PermissionDeniedException, ResourceAllocationException {
        if (instance == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, "Cannot find VM to import.");
        }
        if (serviceOffering == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Cannot find service offering used to import VM [%s].", instance.getName()));
        }
        accountService.checkAccess(owner, serviceOffering, zone);
        final Integer cpu = instance.getCpuCores();
        final Integer memory = instance.getMemory();
        Integer cpuSpeed = instance.getCpuSpeed() == null ? 0 : instance.getCpuSpeed();

        if (cpu == null || cpu == 0) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("CPU cores [%s] is not valid for importing VM [%s].", cpu, instance.getName()));
        }
        if (memory == null || memory == 0) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Memory [%s] is not valid for importing VM [%s].", memory, instance.getName()));
        }

        if (serviceOffering.isDynamic()) {
            if (details.containsKey(VmDetailConstants.CPU_SPEED)) {
                try {
                    cpuSpeed = Integer.parseInt(details.get(VmDetailConstants.CPU_SPEED));
                } catch (Exception e) {
                    logger.error("Failed to get CPU speed for importing VM [{}] due to [{}].", instance, e.getMessage(), e);
                }
            }
            Map<String, String> parameters = new HashMap<>();
            parameters.put(VmDetailConstants.CPU_NUMBER, String.valueOf(cpu));
            parameters.put(VmDetailConstants.MEMORY, String.valueOf(memory));
            if (serviceOffering.getSpeed() == null && cpuSpeed > 0) {
                parameters.put(VmDetailConstants.CPU_SPEED, String.valueOf(cpuSpeed));
            }
            serviceOffering.setDynamicFlag(true);
            userVmManager.validateCustomParameters(serviceOffering, parameters);
            serviceOffering = serviceOfferingDao.getComputeOffering(serviceOffering, parameters);
        } else {
            if (!cpu.equals(serviceOffering.getCpu()) && !instance.getPowerState().equals(UnmanagedInstanceTO.PowerState.PowerOff)) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Service offering (%s) %d CPU cores do not match VM CPU cores %d and VM is not in powered off state (Power state: %s)", serviceOffering.getUuid(), serviceOffering.getCpu(), cpu, instance.getPowerState()));
            }
            if (!memory.equals(serviceOffering.getRamSize()) && !instance.getPowerState().equals(UnmanagedInstanceTO.PowerState.PowerOff)) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Service offering (%s) %dMB memory does not match VM memory %dMB and VM is not in powered off state (Power state: %s)", serviceOffering.getUuid(), serviceOffering.getRamSize(), memory, instance.getPowerState()));
            }
            if (hypervisorType == Hypervisor.HypervisorType.VMware && cpuSpeed != null && cpuSpeed > 0 && !cpuSpeed.equals(serviceOffering.getSpeed()) && !instance.getPowerState().equals(UnmanagedInstanceTO.PowerState.PowerOff)) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Service offering (%s) %dMHz CPU speed does not match VM CPU speed %dMHz and VM is not in powered off state (Power state: %s)", serviceOffering.getUuid(), serviceOffering.getSpeed(), cpuSpeed, instance.getPowerState()));
            }
        }
        return serviceOffering;
    }

    private Map<String, Network.IpAddresses> getNicIpAddresses(final List<UnmanagedInstanceTO.Nic> nics, final Map<String, Network.IpAddresses> callerNicIpAddressMap) {
        Map<String, Network.IpAddresses> nicIpAddresses = new HashMap<>();
        for (UnmanagedInstanceTO.Nic nic : nics) {
            Network.IpAddresses ipAddresses = null;
            if (MapUtils.isNotEmpty(callerNicIpAddressMap) && callerNicIpAddressMap.containsKey(nic.getNicId())) {
                ipAddresses = callerNicIpAddressMap.get(nic.getNicId());
            }
            // If IP is set to auto-assign, check NIC doesn't have more that one IP from SDK
            if (ipAddresses != null && ipAddresses.getIp4Address() != null && ipAddresses.getIp4Address().equals("auto") && !CollectionUtils.isEmpty(nic.getIpAddress())) {
                if (nic.getIpAddress().size() > 1) {
                    throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Multiple IP addresses (%s, %s) present for nic ID: %s. IP address cannot be assigned automatically, only single IP address auto-assigning supported", nic.getIpAddress().get(0), nic.getIpAddress().get(1), nic.getNicId()));
                }
                String address = nic.getIpAddress().get(0);
                if (NetUtils.isValidIp4(address)) {
                    ipAddresses.setIp4Address(address);
                }
            }
            if (ipAddresses != null) {
                nicIpAddresses.put(nic.getNicId(), ipAddresses);
            }
        }
        return nicIpAddresses;
    }

    private StoragePool getStoragePool(final UnmanagedInstanceTO.Disk disk, final DataCenter zone, final Cluster cluster, DiskOffering diskOffering) {
        StoragePool storagePool = null;
        final String dsHost = disk.getDatastoreHost();
        final String dsPath = disk.getDatastorePath();
        final String dsType = disk.getDatastoreType();
        final String dsName = disk.getDatastoreName();
        final String rbdPoolName = getRbdPoolName(dsType, dsPath, dsName);
        logger.debug(String.format("### DataStore [Host:%s, Path:%s, Type:%s, Name:%s]" , dsHost, dsPath, dsType, dsName));
        if (dsName != null) {
            List<StoragePoolVO> pools = primaryDataStoreDao.listPoolsByCluster(cluster.getId());
            pools.addAll(primaryDataStoreDao.listByDataCenterId(zone.getId()));
            for (StoragePool pool : pools) {
                if (pool.getUuid().equals(dsName) || pool.getName().equals(dsName)) {
                    logger.debug(String.format("Matched datastore %s to storage pool id:%s (uuid:%s name:%s)",
                            dsName, pool.getId(), pool.getUuid(), pool.getName()));
                    storagePool = pool;
                    break;
                }
            }
        }
        if (storagePool == null && StringUtils.isNotBlank(rbdPoolName)) {
            List<StoragePoolVO> pools = primaryDataStoreDao.listPoolsByCluster(cluster.getId());
            pools.addAll(primaryDataStoreDao.listByDataCenterId(zone.getId()));
            for (StoragePool pool : pools) {
                if ((pool.getPoolType() == Storage.StoragePoolType.RBD || StringUtils.contains(pool.getPath(), rbdPoolName)) &&
                        (pool.getName().equals(rbdPoolName) || pool.getUuid().equals(rbdPoolName) || StringUtils.contains(pool.getPath(), rbdPoolName)) &&
                        volumeApiService.doesStoragePoolSupportDiskOffering(pool, diskOffering)) {
                    storagePool = pool;
                    break;
                }
            }
        }
        if (storagePool == null) {
            List<StoragePoolVO> pools = primaryDataStoreDao.listPoolByHostPath(dsHost, dsPath);
            for (StoragePool pool : pools) {
                if (pool.getDataCenterId() == zone.getId() &&
                        (pool.getClusterId() == null || pool.getClusterId().equals(cluster.getId())) &&
                        volumeApiService.doesStoragePoolSupportDiskOffering(pool, diskOffering)) {
                    storagePool = pool;
                    break;
                }
            }
        }

        if (storagePool == null) {
            Set<StoragePoolVO> pools = new HashSet<>(primaryDataStoreDao.listPoolsByCluster(cluster.getId()));
            pools.addAll(primaryDataStoreDao.listByDataCenterId(zone.getId()));
            boolean isNameUuid = StringUtils.isNotBlank(dsName) && UuidUtils.isUuid(dsName);
            for (StoragePool pool : pools) {
                String searchPoolParam = StringUtils.isNotBlank(dsPath) ? dsPath : dsName;
                if ((StringUtils.contains(pool.getPath(), searchPoolParam) || isNameUuid && pool.getUuid().equals(dsName)) &&
                        volumeApiService.doesStoragePoolSupportDiskOffering(pool, diskOffering)) {
                    storagePool = pool;
                    break;
                }
            }
        }
        if (storagePool == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Storage pool for disk %s(%s) with datastore: %s not found in zone ID: %s", disk.getLabel(), disk.getDiskId(), disk.getDatastoreName(), zone.getUuid()));
        }
        return storagePool;
    }

    protected String getRbdPoolName(String datastoreType, String datastorePath, String datastoreName) {
        if (!StringUtils.equalsIgnoreCase(datastoreType, "block")) {
            return null;
        }
        String candidate = StringUtils.startsWith(datastorePath, "/dev/rbd/") ? datastorePath : datastoreName;
        if (!StringUtils.startsWith(candidate, "/dev/rbd/")) {
            return null;
        }
        String[] parts = StringUtils.split(candidate, '/');
        if (parts == null || parts.length < 3) {
            return null;
        }
        return parts[2];
    }

    private Pair<UnmanagedInstanceTO.Disk, List<UnmanagedInstanceTO.Disk>> getRootAndDataDisks(
            List<UnmanagedInstanceTO.Disk> disks,
            final Map<String, Long> dataDiskOfferingMap) {
        UnmanagedInstanceTO.Disk rootDisk = null;
        List<UnmanagedInstanceTO.Disk> dataDisks = new ArrayList<>();

        Set<String> callerDiskIds = dataDiskOfferingMap.keySet();
        if (callerDiskIds.size() != disks.size() - 1) {
            String msg = String.format("VM has total %d disks for which %d disk offering mappings provided. %d disks need a disk offering for import", disks.size(), callerDiskIds.size(), disks.size() - 1);
            logger.error(String.format("%s. %s parameter can be used to provide disk offerings for the disks", msg, ApiConstants.DATADISK_OFFERING_LIST));
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, msg);
        }
        List<String> diskIdsWithoutOffering = new ArrayList<>();
        for (UnmanagedInstanceTO.Disk disk : disks) {
            String diskId = disk.getDiskId();
            if (!callerDiskIds.contains(diskId)) {
                diskIdsWithoutOffering.add(diskId);
                rootDisk = disk;
            } else {
                dataDisks.add(disk);
                DiskOffering diskOffering = diskOfferingDao.findById(dataDiskOfferingMap.getOrDefault(disk.getDiskId(), null));
                if ((disk.getCapacity() == null || disk.getCapacity() <= 0) && diskOffering != null) {
                    disk.setCapacity(diskOffering.getDiskSize());
                }
            }
        }
        if (diskIdsWithoutOffering.size() > 1 || rootDisk == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM has total %d disks, disk offering mapping not provided for %d disks. Disk IDs that may need a disk offering - %s", disks.size(), diskIdsWithoutOffering.size() - 1, String.join(", ", diskIdsWithoutOffering)));
        }

        return new Pair<>(rootDisk, dataDisks);
    }

    private void checkUnmanagedDiskAndOfferingForImport(String instanceName, UnmanagedInstanceTO.Disk disk, DiskOffering diskOffering, ServiceOffering serviceOffering, final Account owner, final DataCenter zone, final Cluster cluster, final boolean migrateAllowed, List<Reserver> reservations)
            throws ServerApiException, PermissionDeniedException, ResourceAllocationException {
        if (serviceOffering == null && diskOffering == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Disk offering for disk ID [%s] not found during VM [%s] import.", disk.getDiskId(), instanceName));
        }
        if (diskOffering != null) {
            accountService.checkAccess(owner, diskOffering, zone);
        }
        if (disk.getCapacity() == null || disk.getCapacity() == 0) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Size of disk(ID: %s) is found invalid during VM import", disk.getDiskId()));
        }
        if (diskOffering != null && !diskOffering.isCustomized() && diskOffering.getDiskSize() == 0) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Size of fixed disk offering(ID: %s) is found invalid during VM import", diskOffering.getUuid()));
        }
        if (diskOffering != null && !diskOffering.isCustomized() && diskOffering.getDiskSize() < disk.getCapacity()) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Size of disk offering(ID: %s) %dGB is found less than the size of disk(ID: %s) %dGB during VM import", diskOffering.getUuid(), (diskOffering.getDiskSize() / Resource.ResourceType.bytesToGiB), disk.getDiskId(), (disk.getCapacity() / (Resource.ResourceType.bytesToGiB))));
        }
        diskOffering = diskOffering != null ? diskOffering : diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
        StoragePool storagePool = getStoragePool(disk, zone, cluster, diskOffering);
        if (diskOffering != null && !migrateAllowed && !storagePoolSupportsDiskOffering(storagePool, diskOffering)) {
            throw new InvalidParameterValueException(String.format("Disk offering: %s is not compatible with storage pool: %s of unmanaged disk: %s", diskOffering.getUuid(), storagePool.getUuid(), disk.getDiskId()));
        }
        resourceLimitService.checkVolumeResourceLimit(owner, true, disk.getCapacity(), diskOffering, reservations);
    }

    private void checkUnmanagedDiskAndOfferingForImport(String intanceName, List<UnmanagedInstanceTO.Disk> disks, final Map<String, Long> diskOfferingMap, final Account owner, final DataCenter zone, final Cluster cluster, final boolean migrateAllowed, List<Reserver> reservations)
            throws ServerApiException, PermissionDeniedException, ResourceAllocationException {
        String diskController = null;
        for (UnmanagedInstanceTO.Disk disk : disks) {
            if (disk == null) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Unable to retrieve disk details for VM [%s].", intanceName));
            }
            if (!diskOfferingMap.containsKey(disk.getDiskId())) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Disk offering for disk ID [%s] not found during VM import.", disk.getDiskId()));
            }
            if (StringUtils.isEmpty(diskController)) {
                diskController = disk.getController();
            } else {
                if (!diskController.equals(disk.getController())) {
                    throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Multiple data disk controllers of different type (%s, %s) are not supported for import. Please make sure that all data disk controllers are of the same type", diskController, disk.getController()));
                }
            }
            checkUnmanagedDiskAndOfferingForImport(intanceName, disk, diskOfferingDao.findById(diskOfferingMap.get(disk.getDiskId())), null, owner, zone, cluster, migrateAllowed, reservations);
        }
    }

    private void checkUnmanagedNicAndNetworkForImport(String instanceName, UnmanagedInstanceTO.Nic nic, Network network, final DataCenter zone, final Account owner, final boolean autoAssign, Hypervisor.HypervisorType hypervisorType) throws ServerApiException {
        basicNetworkChecks(instanceName, nic, network);
        if (network.getDataCenterId() != zone.getId()) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Network(ID: %s) for nic(ID: %s) belongs to a different zone than VM to be imported", network.getUuid(), nic.getNicId()));
        }
        networkModel.checkNetworkPermissions(owner, network);
        if (!autoAssign && network.getGuestType().equals(Network.GuestType.Isolated)) {
            return;
        }
        checksOnlyNeededForVmware(nic, network, hypervisorType);
    }

    private void checksOnlyNeededForVmware(UnmanagedInstanceTO.Nic nic, Network network, final Hypervisor.HypervisorType hypervisorType) {
        if (hypervisorType == Hypervisor.HypervisorType.VMware) {
            String networkBroadcastUri = network.getBroadcastUri() == null ? null : network.getBroadcastUri().toString();
            if (nic.getVlan() != null && nic.getVlan() != 0 && nic.getPvlan() == null &&
                    (StringUtils.isEmpty(networkBroadcastUri) ||
                            !networkBroadcastUri.equals(String.format("vlan://%d", nic.getVlan())))) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VLAN of network(ID: %s) %s is found different from the VLAN of nic(ID: %s) vlan://%d during VM import", network.getUuid(), networkBroadcastUri, nic.getNicId(), nic.getVlan()));
            }
            String pvLanType = nic.getPvlanType() == null ? "" : nic.getPvlanType().toLowerCase().substring(0, 1);
            if (nic.getVlan() != null && nic.getVlan() != 0 && nic.getPvlan() != null && nic.getPvlan() != 0 &&
                    (StringUtils.isEmpty(networkBroadcastUri) || !String.format("pvlan://%d-%s%d", nic.getVlan(), pvLanType, nic.getPvlan()).equals(networkBroadcastUri))) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("PVLAN of network(ID: %s) %s is found different from the VLAN of nic(ID: %s) pvlan://%d-%s%d during VM import", network.getUuid(), networkBroadcastUri, nic.getNicId(), nic.getVlan(), pvLanType, nic.getPvlan()));
            }
        }
    }

    private void basicNetworkChecks(String instanceName, UnmanagedInstanceTO.Nic nic, Network network) {
        if (nic == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Unable to retrieve the NIC details used by VM [%s] from VMware. Please check if this VM have NICs in VMWare.", instanceName));
        }
        if (network == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Network for nic ID: %s not found during VM import.", nic.getNicId()));
        }
    }

    private void checkUnmanagedNicAndNetworkHostnameForImport(String instanceName, UnmanagedInstanceTO.Nic nic, Network network, final String hostName) throws ServerApiException {
        basicNetworkChecks(instanceName, nic, network);
        // Check for duplicate hostname in network, get all vms hostNames in the network
        List<String> hostNames = vmDao.listDistinctHostNames(network.getId());
        if (CollectionUtils.isNotEmpty(hostNames) && hostNames.contains(hostName)) {
            throw new InvalidParameterValueException(String.format("VM with Name [%s] already exists in the network [%s] domain [%s]. Cannot import another VM with the same name. Please try again with a different name.", hostName, network, network.getNetworkDomain()));
        }
    }

    private void checkUnmanagedNicIpAndNetworkForImport(String instanceName, UnmanagedInstanceTO.Nic nic, Network network, final Network.IpAddresses ipAddresses) throws ServerApiException {
        basicNetworkChecks(instanceName, nic, network);
        // Check IP is assigned for non L2 networks
        if (!network.getGuestType().equals(Network.GuestType.L2) && (ipAddresses == null || StringUtils.isEmpty(ipAddresses.getIp4Address()))) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("NIC(ID: %s) needs a valid IP address for it to be associated with network(ID: %s). %s parameter of API can be used for this", nic.getNicId(), network.getUuid(), ApiConstants.NIC_IP_ADDRESS_LIST));
        }
        // If network is non L2, IP v4 is assigned and not set to auto-assign, check it is available for network
        if (!network.getGuestType().equals(Network.GuestType.L2) && ipAddresses != null && StringUtils.isNotEmpty(ipAddresses.getIp4Address()) && !ipAddresses.getIp4Address().equals("auto")) {
            Set<Long> ips = networkModel.getAvailableIps(network, ipAddresses.getIp4Address());
            if (CollectionUtils.isEmpty(ips) || !ips.contains(NetUtils.ip2Long(ipAddresses.getIp4Address()))) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("IP address %s for NIC(ID: %s) is not available in network(ID: %s)", ipAddresses.getIp4Address(), nic.getNicId(), network.getUuid()));
            }
        }
    }

    private Map<String, Long> getUnmanagedNicNetworkMap(String instanceName, List<UnmanagedInstanceTO.Nic> nics, final Map<String, Long> callerNicNetworkMap,
                                                        final Map<String, Network.IpAddresses> callerNicIpAddressMap, final DataCenter zone, final String hostName,
                                                        final Account owner, Hypervisor.HypervisorType hypervisorType) throws ServerApiException {
        Map<String, Long> nicNetworkMap = new HashMap<>();
        String nicAdapter = null;
        for (int i = 0; i < nics.size(); i++) {
            UnmanagedInstanceTO.Nic nic = nics.get(i);
            if (StringUtils.isEmpty(nicAdapter)) {
                nicAdapter = nic.getAdapterType();
            } else {
                if (!nicAdapter.equals(nic.getAdapterType())) {
                    throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Multiple network adapter of different type (%s, %s) are not supported for import. Please make sure that all network adapters are of the same type", nicAdapter, nic.getAdapterType()));
                }
            }
            Network network = null;
            Network.IpAddresses ipAddresses = null;
            if (MapUtils.isNotEmpty(callerNicIpAddressMap) && callerNicIpAddressMap.containsKey(nic.getNicId())) {
                ipAddresses = callerNicIpAddressMap.get(nic.getNicId());
            } else {
                ipAddresses = getMapValueByIndex(callerNicIpAddressMap, i);
                if (ipAddresses != null) {
                    logger.debug("Using index-based NIC IP fallback for unmanaged NIC {} at index {} during VM import", nic.getNicId(), i);
                }
            }
            Long selectedNetworkId = callerNicNetworkMap.get(nic.getNicId());
            if (selectedNetworkId == null) {
                selectedNetworkId = getMapValueByIndex(callerNicNetworkMap, i);
                if (selectedNetworkId != null) {
                    logger.debug("Using index-based NIC network fallback for unmanaged NIC {} at index {} during VM import", nic.getNicId(), i);
                }
            }
            if (selectedNetworkId == null) {
                if (nic.getVlan() != null && nic.getVlan() != 0) {
                    // Find a suitable network
                    List<NetworkVO> networks = networkDao.listByZone(zone.getId());
                    for (NetworkVO networkVO : networks) {
                        if (networkVO.getTrafficType() == Networks.TrafficType.None || Networks.TrafficType.isSystemNetwork(networkVO.getTrafficType())) {
                            continue;
                        }
                        try {
                            checkUnmanagedNicAndNetworkForImport(instanceName, nic, networkVO, zone, owner, true, hypervisorType);
                            network = networkVO;
                        } catch (Exception e) {
                            logger.error(String.format("Error when checking NIC [%s] of unmanaged instance to import due to [%s].", nic.getNicId(), e.getMessage()), e);
                        }
                        if (network != null) {
                            checkUnmanagedNicAndNetworkHostnameForImport(instanceName, nic, network, hostName);
                            checkUnmanagedNicIpAndNetworkForImport(instanceName, nic, network, ipAddresses);
                            break;
                        }
                    }
                }
            } else {
                network = networkDao.findById(selectedNetworkId);
                boolean autoImport = false;
                if (hypervisorType == Hypervisor.HypervisorType.KVM) {
                    autoImport = ipAddresses != null && ipAddresses.getIp4Address() != null && ipAddresses.getIp4Address().equalsIgnoreCase("auto");
                }
                checkUnmanagedNicAndNetworkForImport(instanceName, nic, network, zone, owner, autoImport, hypervisorType);
                checkUnmanagedNicAndNetworkHostnameForImport(instanceName, nic, network, hostName);
                checkUnmanagedNicIpAndNetworkForImport(instanceName, nic, network, ipAddresses);
            }
            if (network == null) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Suitable network for nic(ID: %s) not found during VM import", nic.getNicId()));
            }
            nicNetworkMap.put(nic.getNicId(), network.getId());
        }
        return nicNetworkMap;
    }

    private <T> T getMapValueByIndex(final Map<String, T> map, final int index) {
        if (MapUtils.isEmpty(map) || index < 0 || index >= map.size()) {
            return null;
        }
        int current = 0;
        for (Map.Entry<String, T> entry : map.entrySet()) {
            if (current == index) {
                return entry.getValue();
            }
            current++;
        }
        return null;
    }

    private Pair<DiskProfile, StoragePool> importExternalDisk(UnmanagedInstanceTO.Disk disk, VirtualMachine vm, DeployDestination dest, DiskOffering diskOffering,
                                                              Volume.Type type, VirtualMachineTemplate template,Long deviceId, String remoteUrl, String username, String password,
                                                              String tmpPath, DiskProfile diskProfile, MigrationSourceCredential savedSource) {
        final String path = StringUtils.isEmpty(disk.getDatastorePath()) ? disk.getImagePath() : disk.getDatastorePath();
        String chainInfo = disk.getChainInfo();
        if (StringUtils.isEmpty(chainInfo)) {
            VirtualMachineDiskInfo diskInfo = new VirtualMachineDiskInfo();
            diskInfo.setDiskDeviceBusName(String.format("%s%d:%d", disk.getController(), disk.getControllerUnit(), disk.getPosition()));
            diskInfo.setDiskChain(new String[]{disk.getImagePath()});
            chainInfo = gson.toJson(diskInfo);
        }
        Map<Volume, StoragePool> storage = dest.getStorageForDisks();
        Volume volume = volumeDao.findById(diskProfile.getVolumeId());
        StoragePool storagePool = storage.get(volume);
        CopyRemoteVolumeCommand copyRemoteVolumeCommand = new CopyRemoteVolumeCommand();
        copyRemoteVolumeCommand.setRemoteIp(remoteUrl);
        copyRemoteVolumeCommand.setUsername(username);
        copyRemoteVolumeCommand.setPassword(password);
        if (savedSource != null) copyRemoteVolumeCommand.setSourceTrust(savedSource.getSshPort(), savedSource.getTrust());
        copyRemoteVolumeCommand.setSrcFile(path);
        StorageFilerTO storageTO = new StorageFilerTO(storagePool);
        copyRemoteVolumeCommand.setStorageFilerTO(storageTO);
        if(tmpPath == null || tmpPath.length() < 1) {
            tmpPath = "/tmp/";
        } else {
            // Add / if path doesn't end with /
            if(tmpPath.charAt(tmpPath.length() - 1) != '/') {
                tmpPath += "/";
            }
        }
        copyRemoteVolumeCommand.setTempPath(tmpPath);
        int copyTimeout = UnmanagedVMsManager.RemoteKvmInstanceDisksCopyTimeout.value();
        if (copyTimeout <= 0) {
            copyTimeout = Integer.valueOf(UnmanagedVMsManager.RemoteKvmInstanceDisksCopyTimeout.defaultValue());
        }
        int copyTimeoutInSecs = copyTimeout * 60;
        copyRemoteVolumeCommand.setWait(copyTimeoutInSecs);
        logger.error(String.format("Initiating copy remote volume %s from %s, timeout %d secs", path, remoteUrl, copyTimeoutInSecs));
        Answer answer = agentManager.easySend(dest.getHost().getId(), copyRemoteVolumeCommand);
        if (!(answer instanceof CopyRemoteVolumeAnswer)) {
            throw new CloudRuntimeException("Error while copying volume of remote instance: " + answer.getDetails());
        }
        CopyRemoteVolumeAnswer copyRemoteVolumeAnswer = (CopyRemoteVolumeAnswer) answer;
        checkVolume(copyRemoteVolumeAnswer.getVolumeDetails());
        if (!copyRemoteVolumeAnswer.getResult()) {
            throw new CloudRuntimeException("Unable to copy volume of remote instance");
        }
        diskProfile.setSize(copyRemoteVolumeAnswer.getSize());
        DiskProfile profile = volumeManager.updateImportedVolume(type, diskOffering, vm, template, deviceId,
                storagePool.getId(), storagePool.getPoolType(), copyRemoteVolumeAnswer.getFilename(), chainInfo, diskProfile);

        return new Pair<>(profile, storagePool);
    }

    private Pair<DiskProfile, StoragePool> importDisk(UnmanagedInstanceTO.Disk disk, VirtualMachine vm, Cluster cluster, DiskOffering diskOffering,
                                                      Volume.Type type, String name, Long diskSize, Long minIops, Long maxIops, VirtualMachineTemplate template,
                                                      Account owner, Long deviceId, String stoppedKvmSourceUuid) {
        final DataCenter zone = dataCenterDao.findById(vm.getDataCenterId());
        final String path = getImportedDiskPath(disk);
        String chainInfo = disk.getChainInfo();
        if (vm.getHypervisorType() == Hypervisor.HypervisorType.VMware && StringUtils.isEmpty(chainInfo)) {
            VirtualMachineDiskInfo diskInfo = new VirtualMachineDiskInfo();
            diskInfo.setDiskDeviceBusName(String.format("%s%d:%d", disk.getController(), disk.getControllerUnit(), disk.getPosition()));
            diskInfo.setDiskChain(new String[]{disk.getImagePath()});
            chainInfo = gson.toJson(diskInfo);
        }
        StoragePool storagePool = getStoragePool(disk, zone, cluster, diskOffering);
        DiskProfile profile = stoppedKvmSourceUuid == null
                ? volumeManager.importVolume(type, name, diskOffering, diskSize, minIops, maxIops, vm.getDataCenterId(),
                        vm.getHypervisorType(), vm, template, owner, deviceId, storagePool.getId(), storagePool.getPoolType(), path, chainInfo)
                : volumeManager.importUnmanagedKvmVolume(type, name, diskOffering, minIops, maxIops, vm, template, owner,
                        deviceId, storagePool, path, stoppedKvmSourceUuid, disk);

        return new Pair<DiskProfile, StoragePool>(profile, storagePool);
    }

    private NicProfile importNic(UnmanagedInstanceTO.Nic nic, VirtualMachine vm, Network network, Network.IpAddresses ipAddresses, int deviceId, boolean isDefaultNic, boolean forced) throws InsufficientVirtualNetworkCapacityException, InsufficientAddressCapacityException {
        DataCenterVO dataCenterVO = dataCenterDao.findById(network.getDataCenterId());
        Pair<NicProfile, Integer> result = networkOrchestrationService.importNic(nic.getMacAddress(), deviceId, network, isDefaultNic, vm, ipAddresses, dataCenterVO, forced);
        if (result == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("NIC ID: %s import failed", nic.getNicId()));
        }
        return result.first();
    }

    private void cleanupFailedImportVM(final UserVm userVm) {
        if (userVm == null) {
            return;
        }
        VirtualMachineProfile profile = new VirtualMachineProfileImpl(userVm);
        // Remove all volumes
        volumeDao.deleteVolumesByInstance(userVm.getId());
        // Remove all nics
        try {
            networkOrchestrationService.release(profile, true);
        } catch (Exception e) {
            logger.error("Unable to release NICs for unsuccessful import unmanaged VM: {}", userVm, e);
            nicDao.removeNicsForInstance(userVm.getId());
        }
        // Remove vm
        vmDao.remove(userVm.getId());
    }

    private UserVm migrateImportedVM(HostVO sourceHost, VirtualMachineTemplate template, ServiceOfferingVO serviceOffering, UserVm userVm, final Account owner, List<Pair<DiskProfile, StoragePool>> diskProfileStoragePoolList) {
        UserVm vm = userVm;
        if (vm == null) {
            logger.error(String.format("Failed to check migrations need during VM import"));
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to check migrations need during VM import"));
        }
        if (sourceHost == null || serviceOffering == null || diskProfileStoragePoolList == null) {
            logger.error(String.format("Failed to check migrations need during import, VM: %s", userVm));
            cleanupFailedImportVM(vm);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to check migrations need during import, VM: %s", userVm.getInstanceName()));
        }
        if (!hostSupportsServiceOfferingAndTemplate(sourceHost, serviceOffering, template)) {
            logger.debug("VM {} needs to be migrated", vm);
            final VirtualMachineProfile profile = new VirtualMachineProfileImpl(vm, template, serviceOffering, owner, null);
            profile.setServiceOffering(serviceOfferingDao.findById(vm.getId(), serviceOffering.getId()));
            DeploymentPlanner.ExcludeList excludeList = new DeploymentPlanner.ExcludeList();
            excludeList.addHost(sourceHost.getId());
            final DataCenterDeployment plan = new DataCenterDeployment(sourceHost.getDataCenterId(), sourceHost.getPodId(), sourceHost.getClusterId(), null, null, null);
            DeployDestination dest = null;
            try {
                dest = deploymentPlanningManager.planDeployment(profile, plan, excludeList, null);
            } catch (Exception e) {
                String errorMsg = String.format("VM import failed for Unmanaged VM [%s] during VM migration, cannot find deployment destination due to [%s].", vm, e.getMessage());
                logger.warn(errorMsg, e);
                cleanupFailedImportVM(vm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, errorMsg);
            }
            if (dest == null) {
                cleanupFailedImportVM(vm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed for unmanaged vm: %s during vm migration, no deployment destination found", vm.getInstanceName()));
            }
            try {
                if (vm.getState().equals(VirtualMachine.State.Stopped)) {
                    VMInstanceVO vmInstanceVO = vmDao.findById(userVm.getId());
                    vmInstanceVO.setHostId(dest.getHost().getId());
                    vmInstanceVO.setLastHostId(dest.getHost().getId());
                    vmDao.update(vmInstanceVO.getId(), vmInstanceVO);
                } else {
                    virtualMachineManager.migrate(vm.getUuid(), sourceHost.getId(), dest);
                }
                vm = userVmManager.getUserVm(vm.getId());
            } catch (Exception e) {
                String errorMsg = String.format("VM import failed for Unmanaged VM [%s] during VM migration due to [%s].", vm, e.getMessage());
                logger.error(errorMsg, e);
                cleanupFailedImportVM(vm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, errorMsg);
            }
        }
        for (Pair<DiskProfile, StoragePool> diskProfileStoragePool : diskProfileStoragePoolList) {
            if (diskProfileStoragePool == null ||
                    diskProfileStoragePool.first() == null ||
                    diskProfileStoragePool.second() == null) {
                continue;
            }
            DiskProfile profile = diskProfileStoragePool.first();
            DiskOffering dOffering = diskOfferingDao.findById(profile.getDiskOfferingId());
            if (dOffering == null) {
                continue;
            }
            VolumeVO volumeVO = volumeDao.findById(profile.getVolumeId());
            if (volumeVO == null) {
                continue;
            }
            boolean poolSupportsOfferings = storagePoolSupportsDiskOffering(diskProfileStoragePool.second(), dOffering);
            if (poolSupportsOfferings) {
                continue;
            }
            logger.debug("Volume {} needs to be migrated", volumeVO);
            Pair<List<? extends StoragePool>, List<? extends StoragePool>> poolsPair = managementService.listStoragePoolsForSystemMigrationOfVolume(profile.getVolumeId(), null, null, null, null, false, true);
            if (CollectionUtils.isEmpty(poolsPair.first()) && CollectionUtils.isEmpty(poolsPair.second())) {
                cleanupFailedImportVM(vm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed for unmanaged vm: %s during volume ID: %s migration as no suitable pool(s) found", userVm.getInstanceName(), volumeVO.getUuid()));
            }
            List<? extends StoragePool> storagePools = poolsPair.second();
            StoragePool storagePool = null;
            if (CollectionUtils.isNotEmpty(storagePools)) {
                for (StoragePool pool : storagePools) {
                    if (diskProfileStoragePool.second().getId() != pool.getId() &&
                            storagePoolSupportsDiskOffering(pool, dOffering)
                    ) {
                        storagePool = pool;
                        break;
                    }
                }
            }
            // For zone-wide pools, at times, suitable storage pools are not returned therefore consider all pools.
            if (storagePool == null && CollectionUtils.isNotEmpty(poolsPair.first())) {
                storagePools = poolsPair.first();
                for (StoragePool pool : storagePools) {
                    if (diskProfileStoragePool.second().getId() != pool.getId() &&
                            storagePoolSupportsDiskOffering(pool, dOffering)
                    ) {
                        storagePool = pool;
                        break;
                    }
                }
            }
            if (storagePool == null) {
                cleanupFailedImportVM(vm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed for unmanaged vm: %s during volume ID: %s migration as no suitable pool found", userVm.getInstanceName(), volumeVO.getUuid()));
            } else {
                logger.debug("Found storage pool {} for migrating the volume {} to", storagePool, volumeVO);
            }
            try {
                Volume volume = null;
                if (vm.getState().equals(VirtualMachine.State.Running)) {
                    volume = volumeManager.liveMigrateVolume(volumeVO, storagePool);
                } else {
                    volume = volumeManager.migrateVolume(volumeVO, storagePool);
                }
                if (volume == null) {
                    String msg = "";
                    if (vm.getState().equals(VirtualMachine.State.Running)) {
                        msg = String.format("Live migration for volume: %s to destination pool: %s failed", volumeVO, storagePool);
                    } else {
                        msg = String.format("Migration for volume: %s to destination pool: %s failed", volumeVO, storagePool);
                    }
                    logger.error(msg);
                    throw new CloudRuntimeException(msg);
                }
            } catch (Exception e) {
                logger.error("VM import failed for unmanaged vm: {} during volume migration", vm, e);
                cleanupFailedImportVM(vm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed for unmanaged vm: %s during volume migration. %s", userVm.getInstanceName(), StringUtils.defaultString(e.getMessage())));
            }
        }
        return userVm;
    }

    private void publishVMUsageUpdateResourceCount(final UserVm userVm, ServiceOfferingVO serviceOfferingVO, VirtualMachineTemplate templateVO) {
        if (userVm == null || serviceOfferingVO == null) {
            logger.error("Failed to publish usage records during VM import because VM [{}] or ServiceOffering [{}] is null.", userVm, serviceOfferingVO);
            cleanupFailedImportVM(userVm);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, "VM import failed for Unmanaged VM during publishing Usage Records.");
        }
        try {
            if (!serviceOfferingVO.isDynamic()) {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_CREATE, userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(), userVm.getHostName(), serviceOfferingVO.getId(), userVm.getTemplateId(),
                        userVm.getHypervisorType().toString(), VirtualMachine.class.getName(), userVm.getUuid(), userVm.isDisplayVm());
            } else {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_CREATE, userVm.getAccountId(), userVm.getAccountId(), userVm.getDataCenterId(), userVm.getHostName(), serviceOfferingVO.getId(), userVm.getTemplateId(),
                        userVm.getHypervisorType().toString(), VirtualMachine.class.getName(), userVm.getUuid(), userVm.getDetails(), userVm.isDisplayVm());
            }
            if (userVm.getState() == VirtualMachine.State.Running) {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_START, userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(), userVm.getHostName(), serviceOfferingVO.getId(), userVm.getTemplateId(),
                        userVm.getHypervisorType().toString(), VirtualMachine.class.getName(), userVm.getUuid(), userVm.isDisplayVm());
            }
        } catch (Exception e) {
            logger.error("Failed to publish usage records during VM import for unmanaged VM [{}] due to [{}].", userVm, e.getMessage(), e);
            cleanupFailedImportVM(userVm);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed for unmanaged vm %s during publishing usage records", userVm.getInstanceName()));
        }
        resourceLimitService.incrementVmResourceCount(userVm.getAccountId(), userVm.isDisplayVm(), serviceOfferingVO, templateVO, null);
        // Save usage event and update resource count for user vm volumes
        List<VolumeVO> volumes = volumeDao.findByInstance(userVm.getId());
        for (VolumeVO volume : volumes) {
            try {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_CREATE, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(), volume.getDiskOfferingId(), null, volume.getSize(),
                        Volume.class.getName(), volume.getUuid(), volume.isDisplayVolume());
            } catch (Exception e) {
                logger.error("Failed to publish volume ID: {} usage records during VM import", volume, e);
            }
            resourceLimitService.incrementVolumeResourceCount(userVm.getAccountId(), volume.isDisplayVolume(),
                    volume.getSize(), diskOfferingDao.findById(volume.getDiskOfferingId()));
        }

        List<NicVO> nics = nicDao.listByVmId(userVm.getId());
        for (NicVO nic : nics) {
            try {
                NetworkVO network = networkDao.findById(nic.getNetworkId());
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_NETWORK_OFFERING_ASSIGN, userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(),
                        Long.toString(nic.getId()), network.getNetworkOfferingId(), null, 1L, VirtualMachine.class.getName(), userVm.getUuid(), userVm.isDisplay());
            } catch (Exception e) {
                logger.error(String.format("Failed to publish network usage records during VM import. %s", StringUtils.defaultString(e.getMessage())));
            }
        }
    }

    private String getPreviouslyManagedStoppedKvmUuid(UnmanagedInstanceTO instance, Cluster cluster, Account owner,
            boolean sameHypervisor) {
        String uuid = instance.getStoppedKvmDomainUuid();
        if (!sameHypervisor || cluster.getHypervisorType() != Hypervisor.HypervisorType.KVM
                || instance.getPowerState() != UnmanagedInstanceTO.PowerState.PowerOff || StringUtils.isBlank(uuid)) {
            return null;
        }
        VMInstanceVO source = vmDao.findByUuidIncludingRemoved(uuid);
        if (source == null || source.getRemoved() == null || source.getHypervisorType() != Hypervisor.HypervisorType.KVM
                || source.getAccountId() != owner.getId() || source.getDataCenterId() != cluster.getDataCenterId()
                || !source.getInstanceName().equals(instance.getName())) {
            return null;
        }
        return uuid;
    }

    private UserVm importVirtualMachineInternal(final UnmanagedInstanceTO unmanagedInstance, final String instanceNameInternal, final DataCenter zone, final Cluster cluster, final HostVO host,
                                                final VirtualMachineTemplate template, final String displayName, final String hostName, final Account caller, final Account owner, final Long userId,
                                                final ServiceOfferingVO serviceOffering, final Map<String, Long> dataDiskOfferingMap,
                                                final Map<String, Long> nicNetworkMap, final Map<String, Network.IpAddresses> callerNicIpAddressMap, final Long guestOsId,
                                                final Map<String, String> details, final boolean migrateAllowed, final boolean forced, final boolean isImportUnmanagedFromSameHypervisor) {
        logger.debug(LogUtils.logGsonWithoutException("Trying to import VM [%s] with name [%s], in zone [%s], cluster [%s], and host [%s], using template [%s], service offering [%s], disks map [%s], NICs map [%s] and details [%s].",
                unmanagedInstance, displayName, zone, cluster, host, template, serviceOffering, dataDiskOfferingMap, nicNetworkMap, details));
        UserVm userVm = null;
        ServiceOfferingVO validatedServiceOffering = null;
        try {
            validatedServiceOffering = getUnmanagedInstanceServiceOffering(unmanagedInstance, serviceOffering, owner, zone, details, cluster.getHypervisorType());
        } catch (Exception e) {
            String errorMsg = String.format("Failed to import Unmanaged VM [%s] because the service offering [%s] is not compatible due to [%s].", unmanagedInstance, serviceOffering, StringUtils.defaultIfEmpty(e.getMessage(), ""));
            logger.error(errorMsg, e);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, errorMsg);
        }

        String internalCSName = unmanagedInstance.getInternalCSName();
        if (StringUtils.isEmpty(internalCSName)) {
            internalCSName = instanceNameInternal;
        }
        Map<String, String> allDetails = new HashMap<>(details);
        allDetails.remove(VmDetailConstants.KVM_UNMANAGED_SOURCE);
        String stoppedKvmSourceUuid = getPreviouslyManagedStoppedKvmUuid(unmanagedInstance, cluster, owner,
                isImportUnmanagedFromSameHypervisor);
        if (stoppedKvmSourceUuid != null && migrateAllowed) {
            throw new InvalidParameterValueException("Start the re-registered KVM instance on its original host before migrating it");
        }
        if (validatedServiceOffering.isDynamic()) {
            allDetails.put(VmDetailConstants.CPU_NUMBER, String.valueOf(validatedServiceOffering.getCpu()));
            allDetails.put(VmDetailConstants.MEMORY, String.valueOf(validatedServiceOffering.getRamSize()));
            if (serviceOffering.getSpeed() == null) {
                allDetails.put(VmDetailConstants.CPU_SPEED, String.valueOf(validatedServiceOffering.getSpeed()));
            }
        }

        if (!migrateAllowed && host != null && !hostSupportsServiceOfferingAndTemplate(host, validatedServiceOffering, template)) {
            throw new InvalidParameterValueException(String.format("Service offering: %s or template: %s is not compatible with host: %s of unmanaged VM: %s", serviceOffering.getUuid(), template.getUuid(), host.getUuid(), displayName));
        }
        // Check disks and supplied disk offerings
        List<UnmanagedInstanceTO.Disk> unmanagedInstanceDisks = unmanagedInstance.getDisks();
        if (CollectionUtils.isEmpty(unmanagedInstanceDisks)) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("No attached disks found for the unmanaged VM: %s", displayName));
        }
        Pair<UnmanagedInstanceTO.Disk, List<UnmanagedInstanceTO.Disk>> rootAndDataDisksPair = getRootAndDataDisks(unmanagedInstanceDisks, dataDiskOfferingMap);
        final UnmanagedInstanceTO.Disk rootDisk = rootAndDataDisksPair.first();
        final List<UnmanagedInstanceTO.Disk> dataDisks = rootAndDataDisksPair.second();
        if (rootDisk == null || StringUtils.isEmpty(rootDisk.getController())) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed. Unable to retrieve root disk details for VM: %s ", displayName));
        }
        if (cluster.getHypervisorType() == Hypervisor.HypervisorType.KVM) {
            Long rootDiskOfferingId = validatedServiceOffering.getDiskOfferingId();
            DiskOffering rootDiskOffering = diskOfferingDao.findById(rootDiskOfferingId);
            if ((rootDisk.getCapacity() == null || rootDisk.getCapacity() <= 0) && rootDiskOffering != null) {
                rootDisk.setCapacity(rootDiskOffering.getDiskSize());
            }
        }
        allDetails.put(VmDetailConstants.ROOT_DISK_CONTROLLER, rootDisk.getController());
        if (cluster.getHypervisorType() == Hypervisor.HypervisorType.KVM && isImportUnmanagedFromSameHypervisor) {
            long size = Double.valueOf(Math.ceil((double)rootDisk.getCapacity() / Resource.ResourceType.bytesToGiB)).longValue();
            allDetails.put(VmDetailConstants.ROOT_DISK_SIZE, String.valueOf(size));
        }

        List<Reserver> reservations = new ArrayList<>();
        try {
        checkUnmanagedDiskAndOfferingForImport(unmanagedInstance.getName(), rootDisk, null, validatedServiceOffering, owner, zone, cluster, migrateAllowed, reservations);
        if (CollectionUtils.isNotEmpty(dataDisks)) { // Data disk(s) present
            checkUnmanagedDiskAndOfferingForImport(unmanagedInstance.getName(), dataDisks, dataDiskOfferingMap, owner, zone, cluster, migrateAllowed, reservations);
            allDetails.put(VmDetailConstants.DATA_DISK_CONTROLLER, dataDisks.get(0).getController());
        }

        // Check NICs and supplied networks
        Map<String, Network.IpAddresses> nicIpAddressMap = getNicIpAddresses(unmanagedInstance.getNics(), callerNicIpAddressMap);
        Map<String, Long> allNicNetworkMap = getUnmanagedNicNetworkMap(unmanagedInstance.getName(), unmanagedInstance.getNics(), nicNetworkMap, nicIpAddressMap, zone, hostName, owner, cluster.getHypervisorType());
        if (!CollectionUtils.isEmpty(unmanagedInstance.getNics())) {
            allDetails.put(VmDetailConstants.NIC_ADAPTER, unmanagedInstance.getNics().get(0).getAdapterType());
        }

        if (cluster.getHypervisorType() == Hypervisor.HypervisorType.KVM && isImportUnmanagedFromSameHypervisor
                && StringUtils.isBlank(unmanagedInstance.getVncPassword())) {
            allDetails.put(VmDetailConstants.KVM_VNC_PASSWORD, StringUtils.EMPTY);
        } else if (StringUtils.isNotEmpty(unmanagedInstance.getVncPassword())) {
            allDetails.put(VmDetailConstants.KVM_VNC_PASSWORD, unmanagedInstance.getVncPassword());
        }

        addImportingVMBootTypeAndModeDetails(unmanagedInstance.getBootType(), unmanagedInstance.getBootMode(), allDetails);

        VirtualMachine.PowerState powerState = VirtualMachine.PowerState.PowerOff;
        if (unmanagedInstance.getPowerState().equals(UnmanagedInstanceTO.PowerState.PowerOn)) {
            powerState = VirtualMachine.PowerState.PowerOn;
        }

        try {
            userVm = userVmManager.importVM(zone, host, template, internalCSName, displayName, owner,
                    null, caller, true, null, owner.getAccountId(), userId,
                    validatedServiceOffering, null, guestOsId, hostName,
                    cluster.getHypervisorType(), allDetails, powerState, null);
        } catch (InsufficientCapacityException ice) {
            String errorMsg = String.format("Failed to import VM [%s] due to [%s].", displayName, ice.getMessage());
            logger.error(errorMsg, ice);
            throw new ServerApiException(ApiErrorCode.INSUFFICIENT_CAPACITY_ERROR, errorMsg);
        }

        if (userVm == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import vm name: %s", displayName));
        }
        List<Pair<DiskProfile, StoragePool>> diskProfileStoragePoolList = new ArrayList<>();
        try {
            if (rootDisk.getCapacity() == null || rootDisk.getCapacity() == 0) {
                throw new InvalidParameterValueException(String.format("Root disk ID: %s size is invalid", rootDisk.getDiskId()));
            }
            Long minIops = null;
            if (details.containsKey(MIN_IOPS)) {
                minIops = Long.parseLong(details.get(MIN_IOPS));
            }
            Long maxIops = null;
            if (details.containsKey(MAX_IOPS)) {
                maxIops = Long.parseLong(details.get(MAX_IOPS));
            }
            DiskOfferingVO diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
            diskProfileStoragePoolList.add(importDisk(rootDisk, userVm, cluster, diskOffering, Volume.Type.ROOT, String.format("ROOT-%d", userVm.getId()),
                    rootDisk.getCapacity(), minIops, maxIops, template, owner, null, stoppedKvmSourceUuid));
            long deviceId = 1L;
            for (UnmanagedInstanceTO.Disk disk : dataDisks) {
                if (disk.getCapacity() == null || disk.getCapacity() == 0) {
                    throw new InvalidParameterValueException(String.format("Disk ID: %s size is invalid", rootDisk.getDiskId()));
                }
                DiskOffering offering = diskOfferingDao.findById(dataDiskOfferingMap.get(disk.getDiskId()));
                diskProfileStoragePoolList.add(importDisk(disk, userVm, cluster, offering, Volume.Type.DATADISK, String.format("DATA-%d-%s", userVm.getId(), disk.getDiskId()),
                        disk.getCapacity(), offering.getMinIops(), offering.getMaxIops(),
                        template, owner, deviceId, stoppedKvmSourceUuid));
                deviceId++;
            }
        } catch (Exception e) {
            logger.error(String.format("Failed to import volumes while importing vm: %s", displayName), e);
            cleanupFailedImportVM(userVm);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import volumes while importing vm: %s. %s", displayName, StringUtils.defaultString(e.getMessage())));
        }
        try {
            int nicIndex = 0;
            for (UnmanagedInstanceTO.Nic nic : unmanagedInstance.getNics()) {
                Network network = networkDao.findById(allNicNetworkMap.get(nic.getNicId()));
                Network.IpAddresses ipAddresses = nicIpAddressMap.get(nic.getNicId());
                importNic(nic, userVm, network, ipAddresses, nicIndex, nicIndex == 0, forced);
                nicIndex++;
            }
            if (stoppedKvmSourceUuid != null) {
                vmInstanceDetailsDao.addDetail(userVm.getId(), VmDetailConstants.KVM_UNMANAGED_SOURCE,
                        stoppedKvmSourceUuid + ":" + host.getId(), false);
            }
        } catch (Exception e) {
            logger.error(String.format("Failed to import NICs while importing vm: %s", displayName), e);
            cleanupFailedImportVM(userVm);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import NICs while importing vm: %s. %s", displayName, StringUtils.defaultString(e.getMessage())));
        }
        if (migrateAllowed) {
            userVm = migrateImportedVM(host, template, validatedServiceOffering, userVm, owner, diskProfileStoragePoolList);
        }
        publishVMUsageUpdateResourceCount(userVm, validatedServiceOffering, template);
        return userVm;

        } catch (ResourceAllocationException e) { // This will be thrown by checkUnmanagedDiskAndOfferingForImport, so the VM was not imported yet
            logger.error("Volume resource allocation error for owner: {}", owner, e);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Volume resource allocation error for owner: %s. %s", owner.getUuid(), StringUtils.defaultString(e.getMessage())));
        } finally {
            ReservationHelper.closeAll(reservations);
        }
    }

    private void addImportingVMBootTypeAndModeDetails(String bootType, String bootMode, Map<String, String> allDetails) {
        if (StringUtils.isNotBlank(bootType) && bootType.equalsIgnoreCase("uefi") && StringUtils.isNotBlank(bootMode)) {
            allDetails.put("UEFI", bootMode);
        }
    }

    private HashMap<String, UnmanagedInstanceTO> getUnmanagedInstancesForHost(HostVO host, String instanceName, List<String> managedVms) {
        HashMap<String, UnmanagedInstanceTO> unmanagedInstances = new HashMap<>();
        if (host.isInMaintenanceStates()) {
            return unmanagedInstances;
        }

        GetUnmanagedInstancesCommand command = new GetUnmanagedInstancesCommand();
        command.setInstanceName(instanceName);
        command.setManagedInstancesNames(managedVms);
        Answer answer = agentManager.easySend(host.getId(), command);
        if (!(answer instanceof GetUnmanagedInstancesAnswer) || !answer.getResult()) {
            return unmanagedInstances;
        }
        GetUnmanagedInstancesAnswer unmanagedInstancesAnswer = (GetUnmanagedInstancesAnswer) answer;
        unmanagedInstances = unmanagedInstancesAnswer.getUnmanagedInstances();
        return unmanagedInstances;
    }

    protected Cluster basicAccessChecks(Long clusterId) {
        final Account caller = CallContext.current().getCallingAccount();
        if (caller.getType() != Account.Type.ADMIN) {
            throw new PermissionDeniedException(String.format("Cannot perform this operation, caller account [%s] is not ROOT Admin.", caller.getUuid()));
        }
        if (clusterId == null) {
            throw new InvalidParameterValueException("Cluster ID cannot be null.");
        }
        final Cluster cluster = clusterDao.findById(clusterId);
        if (cluster == null) {
            throw new InvalidParameterValueException(String.format("Cluster with ID [%d] cannot be found.", clusterId));
        }

        if (!importUnmanagedInstancesSupportedHypervisors.contains(cluster.getHypervisorType())) {
            throw new InvalidParameterValueException(String.format("VM import is currently not supported for hypervisor [%s].", cluster.getHypervisorType().toString()));
        }
        return cluster;
    }

    @Override
    public ListResponse<UnmanagedInstanceResponse> listUnmanagedInstances(ListUnmanagedInstancesCmd cmd) {
        Long clusterId = cmd.getClusterId();
        Cluster cluster = basicAccessChecks(clusterId);
        String keyword = cmd.getKeyword();
        if (StringUtils.isNotEmpty(keyword)) {
            keyword = keyword.toLowerCase();
        }
        List<HostVO> hosts = resourceManager.listHostsInClusterByStatus(clusterId, Status.Up);
        List<String> additionalNameFilters = getAdditionalNameFilters(cluster);
        List<String> managedVms = new ArrayList<>(additionalNameFilters);
        managedVms.addAll(getHostsManagedVms(hosts));
        List<UnmanagedInstanceResponse> responses = new ArrayList<>();
        for (HostVO host : hosts) {
            HashMap<String, UnmanagedInstanceTO> unmanagedInstances = getUnmanagedInstancesForHost(host, cmd.getName(), managedVms);
            Set<String> keys = unmanagedInstances.keySet();
            for (String key : keys) {
                UnmanagedInstanceTO instance = unmanagedInstances.get(key);
                if (StringUtils.isNotEmpty(keyword) &&
                        !instance.getName().toLowerCase().contains(keyword)) {
                    continue;
                }
                responses.add(responseGenerator.createUnmanagedInstanceResponse(instance, cluster, host));
            }
        }
        ListResponse<UnmanagedInstanceResponse> listResponses = new ListResponse<>();
        listResponses.setResponses(responses, responses.size());
        return listResponses;
    }

    @Override
    public UserVmResponse importUnmanagedInstance(ImportUnmanagedInstanceCmd cmd) {
        return baseImportInstance(cmd);
    }

    /**
     * Base logic for import virtual machines (unmanaged, external) into CloudStack
     * @param cmd importVM or importUnmanagedInstance command
     * @return imported user vm
     */
    private UserVmResponse baseImportInstance(ImportUnmanagedInstanceCmd cmd) {
        basicParametersCheckForImportInstance(cmd.getName(), cmd.getDomainId(), cmd.getAccountName());

        final String instanceName = cmd.getName();
        Long clusterId = cmd.getClusterId();
        Cluster cluster = basicAccessChecks(clusterId);

        if (!cluster.getAllocationState().equals(Cluster.AllocationState.Enabled)) {
            throw new InvalidParameterValueException(String.format("Cluster [%s] is not enabled.", cluster));
        }

        final Account caller = CallContext.current().getCallingAccount();
        final DataCenter zone = dataCenterDao.findById(cluster.getDataCenterId());
        final Account owner = accountService.getActiveAccountById(cmd.getEntityOwnerId());
        long userId = getUserIdForImportInstance(owner);

        VMTemplateVO template = getTemplateForImportInstance(cmd.getTemplateId(), cluster.getHypervisorType());
        ServiceOfferingVO serviceOffering = getServiceOfferingForImportInstance(cmd.getServiceOfferingId(), owner, zone);

        checkResourceLimitForImportInstance(owner);

        String displayName = getDisplayNameForImportInstance(cmd.getDisplayName(), instanceName);
        String hostName = getHostNameForImportInstance(cmd.getHostName(), cluster.getHypervisorType(), instanceName, displayName);

        checkVmwareInstanceNameForImportInstance(cluster.getHypervisorType(), instanceName, hostName, zone);
        final Map<String, Long> nicNetworkMap = cmd.getNicNetworkList();
        final Map<String, Network.IpAddresses> nicIpAddressMap = cmd.getNicIpAddressList();
        final Map<String, Long> dataDiskOfferingMap = cmd.getDataDiskToDiskOfferingList();
        final Map<String, String> details = cmd.getDetails();
        final boolean forced = cmd.isForced();
        List<HostVO> hosts = resourceManager.listHostsInClusterByStatus(clusterId, Status.Up);
        UserVm userVm = null;
        List<String> additionalNameFilters = getAdditionalNameFilters(cluster);
        List<String> managedVms = new ArrayList<>(additionalNameFilters);
        managedVms.addAll(getHostsManagedVms(hosts));

        try {
            ActionEventUtils.onStartedActionEvent(userId, owner.getId(), EventTypes.EVENT_VM_IMPORT,
                cmd.getEventDescription(), null, null, true, 0);

        if (cmd instanceof ImportVmCmd) {
            ImportVmCmd importVmCmd = (ImportVmCmd) cmd;
            if (StringUtils.isBlank(importVmCmd.getImportSource())) {
                throw new CloudRuntimeException("Please provide an import source for importing the VM");
            }
            String source = importVmCmd.getImportSource().toUpperCase();
            ImportSource importSource = Enum.valueOf(ImportSource.class, source);
            if (ImportSource.VMWARE == importSource) {
                userVm = importUnmanagedInstanceFromVmwareToKvm(zone, cluster,
                        template, instanceName, displayName, hostName, caller, owner, userId,
                        serviceOffering, dataDiskOfferingMap,
                        nicNetworkMap, nicIpAddressMap,
                        details, importVmCmd, forced);
            }
        } else {
            if (List.of(Hypervisor.HypervisorType.VMware, Hypervisor.HypervisorType.KVM).contains(cluster.getHypervisorType())) {
                userVm = importUnmanagedInstanceFromHypervisor(zone, cluster, hosts, additionalNameFilters,
                        template, instanceName, displayName, hostName, caller, owner, userId,
                        serviceOffering, dataDiskOfferingMap,
                        nicNetworkMap, nicIpAddressMap,
                        details, cmd.getMigrateAllowed(), managedVms, forced);
            }
        }
        } catch (ResourceAllocationException e) {
            logger.error(String.format("VM resource allocation error for account: %s", owner.getUuid()), e);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR,
                    String.format("VM resource allocation error for account: %s. %s", owner.getUuid(), StringUtils.defaultString(e.getMessage())));
        }

        if (userVm == null) {
            ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_ERROR, EventTypes.EVENT_VM_IMPORT,
                    cmd.getEventDescription(), null, null, 0);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to find unmanaged vm with name: %s in cluster: %s", instanceName, cluster.getUuid()));
        }
        ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_INFO, EventTypes.EVENT_VM_IMPORT,
                cmd.getEventDescription(), userVm.getId(), ApiCommandResourceType.VirtualMachine.toString(), 0);
        return responseGenerator.createUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVm).get(0);
    }

    protected void checkExtraParamsAllowed(String extraParams) {
        if (StringUtils.isBlank(extraParams)) {
            return;
        }
        if (BooleanUtils.isFalse(ConvertVmwareInstanceToKvmExtraParamsAllowed.value())) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    "Extra parameters for Vmware to KVM conversion are disabled by the administrator");
        }
        String allowedParamsStr = ConvertVmwareInstanceToKvmExtraParamsAllowedList.value();
        if (StringUtils.isBlank(allowedParamsStr)) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    "Extra parameters for Vmware to KVM conversion are enabled but the allowed list of parameters is empty");
        }
        List<String> allowedParams = Arrays.asList(allowedParamsStr.split(","));
        List<String> sanitizedParams = Arrays.asList(extraParams.split(" "))
                .stream()
                .filter(x -> x.startsWith("-"))
                .map(s -> s.replaceFirst("^-+", "").trim()) //Remove the starting hyphens as in --X or -x
                .collect(Collectors.toList());
        for (String param : sanitizedParams) {
            if (!allowedParams.contains(param)) {
                throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                        String.format("The parameter %s is not allowed by the administrator", param));
            }
        }
    }

    private long getUserIdForImportInstance(Account owner) {
        long userId = CallContext.current().getCallingUserId();
        List<UserVO> userVOs = userDao.listByAccount(owner.getAccountId());
        if (CollectionUtils.isNotEmpty(userVOs)) {
            userId = userVOs.get(0).getId();
        }
        return userId;
    }

    protected void basicParametersCheckForImportInstance(String name, Long domainId, String accountName) {
        if (StringUtils.isEmpty(name)) {
            throw new InvalidParameterValueException("Instance name cannot be empty");
        }
        if (domainId != null && StringUtils.isEmpty(accountName)) {
            throw new InvalidParameterValueException(String.format("%s parameter must be specified with %s parameter", ApiConstants.DOMAIN_ID, ApiConstants.ACCOUNT));
        }
    }

    private void checkVmwareInstanceNameForImportInstance(Hypervisor.HypervisorType hypervisorType, String instanceName, String hostName, DataCenter zone) {
        if (hypervisorType.equals(Hypervisor.HypervisorType.VMware) &&
                Boolean.parseBoolean(configurationDao.getValue(Config.SetVmInternalNameUsingDisplayName.key()))) {
            // If global config vm.instancename.flag is set to true, then CS will set guest VM's name as it appears on the hypervisor, to its hostname.
            // In case of VMware since VM name must be unique within a DC, check if VM with the same hostname already exists in the zone.
            VMInstanceVO vmByHostName = vmDao.findVMByHostNameInZone(hostName, zone.getId());
            if (vmByHostName != null && vmByHostName.getState() != VirtualMachine.State.Expunging) {
                throw new InvalidParameterValueException(String.format("Failed to import VM: %s. There already exists a VM by the hostname: %s in zone: %s", instanceName, hostName, zone.getUuid()));
            }
        }
    }

    private String getHostNameForImportInstance(String hostName, Hypervisor.HypervisorType hypervisorType,
                                                String instanceName, String displayName) {
        if (StringUtils.isEmpty(hostName)) {
            hostName = hypervisorType == Hypervisor.HypervisorType.VMware ? instanceName : displayName;
            if (!NetUtils.verifyDomainNameLabel(hostName, true)) {
                throw new InvalidParameterValueException("Please provide a valid hostname for the VM. VM name contains unsupported characters that cannot be used as hostname.");
            }
        }
        if (!NetUtils.verifyDomainNameLabel(hostName, true)) {
            throw new InvalidParameterValueException("Invalid VM hostname. VM hostname can contain ASCII letters 'a' through 'z', the digits '0' through '9', "
                    + "and the hyphen ('-'), must be between 1 and 63 characters long, and can't start or end with \"-\" and can't start with digit");
        }
        return hostName;
    }

    private String getDisplayNameForImportInstance(String displayName, String instanceName) {
        return StringUtils.isEmpty(displayName) ? instanceName : displayName;
    }

    private void checkResourceLimitForImportInstance(Account owner) {
        try {
            resourceLimitService.checkResourceLimit(owner, Resource.ResourceType.user_vm, 1);
        } catch (ResourceAllocationException e) {
            logger.error("VM resource allocation error for account: {}", owner, e);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM resource allocation error for account: %s. %s", owner.getUuid(), StringUtils.defaultString(e.getMessage())));
        }
    }

    private ServiceOfferingVO getServiceOfferingForImportInstance(Long serviceOfferingId, Account owner, DataCenter zone) {
        if (serviceOfferingId == null) {
            throw new InvalidParameterValueException("Service offering ID cannot be null");
        }
        final ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(serviceOfferingId);
        if (serviceOffering == null) {
            throw new InvalidParameterValueException(String.format("Service offering ID: %d cannot be found", serviceOfferingId));
        }
        accountService.checkAccess(owner, serviceOffering, zone);
        return serviceOffering;
    }

    protected VMTemplateVO getTemplateForImportInstance(Long templateId, Hypervisor.HypervisorType hypervisorType) {
        VMTemplateVO template;
        if (templateId == null) {
            boolean isKVMHypervisor = Hypervisor.HypervisorType.KVM.equals(hypervisorType);
            String templateName = (isKVMHypervisor) ? KVM_VM_IMPORT_DEFAULT_TEMPLATE_NAME : VM_IMPORT_DEFAULT_TEMPLATE_NAME;
            template = templateDao.findByName(templateName);
            if (template == null) {
                template = createDefaultDummyVmImportTemplate(isKVMHypervisor);
                if (template == null) {
                    throw new InvalidParameterValueException(String.format("Default VM import template with unique name: %s for hypervisor: %s cannot be created. Please use templateid parameter for import", templateName, hypervisorType.toString()));
                }
            }
        } else {
            template = templateDao.findById(templateId);
        }
        if (template == null) {
            throw new InvalidParameterValueException(String.format("Template ID: %d cannot be found", templateId));
        }
        return template;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_IMPORT, eventDescription = "importing VM", async = true)
    public UserVmResponse importVm(ImportVmCmd cmd) {
        String source = cmd.getImportSource().toUpperCase();
        ImportSource importSource = Enum.valueOf(ImportSource.class, source);
        if (ImportSource.VMWARE == importSource  || ImportSource.UNMANAGED == importSource) {
            checkExtraParamsAllowed(cmd.getExtraParams());
            return baseImportInstance(cmd);
        } else {
            return importKvmInstance(cmd);
        }
    }

    private UserVm importUnmanagedInstanceFromHypervisor(DataCenter zone, Cluster cluster,
                                                         List<HostVO> hosts, List<String> additionalNameFilters,
                                                         VMTemplateVO template, String instanceName, String displayName,
                                                         String hostName, Account caller, Account owner, long userId,
                                                         ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap,
                                                         Map<String, Long> nicNetworkMap, Map<String, Network.IpAddresses> nicIpAddressMap,
                                                         Map<String, String> details, Boolean migrateAllowed, List<String> managedVms, boolean forced) throws ResourceAllocationException {
        return importUnmanagedInstanceFromHypervisor(zone, cluster, hosts, additionalNameFilters, template, instanceName, displayName,
                hostName, caller, owner, userId, serviceOffering, dataDiskOfferingMap, nicNetworkMap, nicIpAddressMap, details,
                migrateAllowed, managedVms, forced, null);
    }

    private UserVm importUnmanagedInstanceFromHypervisor(DataCenter zone, Cluster cluster,
                                                         List<HostVO> hosts, List<String> additionalNameFilters,
                                                         VMTemplateVO template, String instanceName, String displayName,
                                                         String hostName, Account caller, Account owner, long userId,
                                                         ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap,
                                                         Map<String, Long> nicNetworkMap, Map<String, Network.IpAddresses> nicIpAddressMap,
                                                         Map<String, String> details, Boolean migrateAllowed, List<String> managedVms,
                                                         boolean forced, StoragePoolVO targetStoragePoolOverride) throws ResourceAllocationException {
        UserVm userVm = null;
        for (HostVO host : hosts) {
            HashMap<String, UnmanagedInstanceTO> unmanagedInstances = getUnmanagedInstancesForHost(host, instanceName, managedVms);
            if (MapUtils.isEmpty(unmanagedInstances)) {
                continue;
            }
            Set<String> names = unmanagedInstances.keySet();
            for (String name : names) {
                if (!instanceName.equals(name)) {
                    continue;
                }
                UnmanagedInstanceTO unmanagedInstance = unmanagedInstances.get(name);
                if (unmanagedInstance == null) {
                    throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Unable to retrieve details for unmanaged VM: %s", name));
                }
                applyTargetStoragePoolToUnmanagedInstanceDisks(unmanagedInstance, targetStoragePoolOverride);

                if (isDefaultVmImportTemplate(template, cluster.getHypervisorType())) {
                    String osName = unmanagedInstance.getOperatingSystem();
                    String osId = unmanagedInstance.getOperatingSystemId();
                    GuestOS guestOS = null;
                    if (StringUtils.isNotEmpty(osName)) {
                        guestOS = guestOSDao.findOneByDisplayName(osName);
                    }

                    GuestOSHypervisor guestOSHypervisor = null;
                    if (guestOS != null) {
                        guestOSHypervisor = guestOSHypervisorDao.findByOsIdAndHypervisor(guestOS.getId(), host.getHypervisorType().toString(), host.getHypervisorVersion());
                    }
                    if (guestOSHypervisor == null && StringUtils.isNotEmpty(osId)) {
                        guestOSHypervisor = guestOSHypervisorDao.findByOsNameAndHypervisor(osId, host.getHypervisorType().toString(), host.getHypervisorVersion());
                    }
                    if (guestOSHypervisor == null) {
                        if (cluster.getHypervisorType().equals(Hypervisor.HypervisorType.KVM) && StringUtils.isBlank(osName) && StringUtils.isBlank(osId)) {
                            logger.warn("Unable to retrieve guest OS details for unmanaged KVM VM: {}. Proceeding with default import template guest OS ID: {}", name, template.getGuestOSId());
                        } else
                        if (guestOS != null) {
                            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Unable to find hypervisor guest OS ID: %s details for unmanaged VM: %s for hypervisor: %s version: %s. templateid parameter can be used to assign template for VM", guestOS.getUuid(), name, host.getHypervisorType().toString(), host.getHypervisorVersion()));
                        } else {
                            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Unable to retrieve guest OS details for unmanaged VM: %s with OS name: %s, OS ID: %s for hypervisor: %s version: %s. templateid parameter can be used to assign template for VM", name, osName, osId, host.getHypervisorType().toString(), host.getHypervisorVersion()));
                        }
                    }

                    if (guestOSHypervisor != null) {
                        template.setGuestOSId(guestOSHypervisor.getGuestOsId());
                    }
                }

                List<CheckedReservation> reservations = new ArrayList<>();
                try {
                    checkVmResourceLimitsForUnmanagedInstanceImport(owner, unmanagedInstance, serviceOffering, template, reservations);
                    userVm = importVirtualMachineInternal(unmanagedInstance, instanceName, zone, cluster, host,
                            template, displayName, hostName, CallContext.current().getCallingAccount(), owner, userId,
                            serviceOffering, dataDiskOfferingMap,
                            nicNetworkMap, nicIpAddressMap, null,
                            details, migrateAllowed, forced, true);
                } finally {
                    closeReservations(reservations);
                }
                break;
            }
            if (userVm != null) {
                break;
            }
        }
        return userVm;
    }

    private void applyTargetStoragePoolToUnmanagedInstanceDisks(UnmanagedInstanceTO unmanagedInstance, StoragePoolVO targetStoragePool) {
        if (unmanagedInstance == null || targetStoragePool == null || CollectionUtils.isEmpty(unmanagedInstance.getDisks())) {
            return;
        }
        for (UnmanagedInstanceTO.Disk disk : unmanagedInstance.getDisks()) {
            if (disk == null) {
                continue;
            }
            disk.setDatastoreName(targetStoragePool.getUuid());
            disk.setDatastoreHost(targetStoragePool.getHostAddress());
            disk.setDatastorePath(targetStoragePool.getPath());
            if (targetStoragePool.getPoolType() != null) {
                disk.setDatastoreType(targetStoragePool.getPoolType().name());
            }
        }
    }

    protected void checkVmResourceLimitsForUnmanagedInstanceImport(Account owner, UnmanagedInstanceTO unmanagedInstance, ServiceOfferingVO serviceOffering, VMTemplateVO template, List<CheckedReservation> reservations) throws ResourceAllocationException {
        // When importing an unmanaged instance, the amount of CPUs and memory is obtained from the hypervisor unless powered off
        // and not using a dynamic offering, unlike the external VM import that always obtains it from the compute offering
        Integer cpu = serviceOffering.getCpu();
        Integer memory = serviceOffering.getRamSize();

        if (serviceOffering.isDynamic() || !UnmanagedInstanceTO.PowerState.PowerOff.equals(unmanagedInstance.getPowerState())) {
            cpu = unmanagedInstance.getCpuCores();
            memory = unmanagedInstance.getMemory();
        }

        if (cpu == null || cpu == 0) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("CPU cores [%s] is not valid for importing VM [%s].", cpu, unmanagedInstance.getName()));
        }
        if (memory == null || memory == 0) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Memory [%s] is not valid for importing VM [%s].", memory, unmanagedInstance.getName()));
        }

        List<String> resourceLimitHostTags = resourceLimitService.getResourceLimitHostTags(serviceOffering, template);

        CheckedReservation vmReservation = new CheckedReservation(owner, Resource.ResourceType.user_vm, resourceLimitHostTags, 1L, reservationDao, resourceLimitService);
        reservations.add(vmReservation);

        CheckedReservation cpuReservation = new CheckedReservation(owner, Resource.ResourceType.cpu, resourceLimitHostTags, cpu.longValue(), reservationDao, resourceLimitService);
        reservations.add(cpuReservation);

        CheckedReservation memReservation = new CheckedReservation(owner, Resource.ResourceType.memory, resourceLimitHostTags, memory.longValue(), reservationDao, resourceLimitService);
        reservations.add(memReservation);
    }

    private Pair<UnmanagedInstanceTO, Boolean> getSourceVmwareUnmanagedInstance(String vcenter, String datacenterName, String username,
                                                                                String password, String clusterName, String sourceHostName,
                                                                                String sourceVM, ServiceOfferingVO serviceOffering) {
        HypervisorGuru vmwareGuru = hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.VMware);

        Map<String, String> params = createParamsForTemplateFromVmwareVmMigration(vcenter, datacenterName,
                username, password, clusterName, sourceHostName, sourceVM);
        addServiceOfferingDetailsToParams(params, serviceOffering);

        return vmwareGuru.getHypervisorVMOutOfBandAndCloneIfRequired(sourceHostName, sourceVM, params);
    }

    /**
     * Add the minimum resources to check on the hypervisor source VM before converting the instance against the selected offering resources
     * @param params sets the minimum CPU number, CPU speed and memory to be checked against the source VM
     * @param serviceOffering service offering for the converted VM
     */
    protected void addServiceOfferingDetailsToParams(Map<String, String> params, ServiceOfferingVO serviceOffering) {
        if (serviceOffering != null) {
            serviceOfferingDao.loadDetails(serviceOffering);
            Map<String, String> serviceOfferingDetails = serviceOffering.getDetails();

            if (serviceOffering.getCpu() != null) {
                params.put(VmDetailConstants.CPU_NUMBER, String.valueOf(serviceOffering.getCpu()));
            } else if (MapUtils.isNotEmpty(serviceOfferingDetails) && serviceOfferingDetails.containsKey(ApiConstants.MIN_CPU_NUMBER)) {
                params.put(VmDetailConstants.CPU_NUMBER, serviceOfferingDetails.get(ApiConstants.MIN_CPU_NUMBER));
            }

            if (serviceOffering.getSpeed() != null) {
                params.put(VmDetailConstants.CPU_SPEED, String.valueOf(serviceOffering.getSpeed()));
            }

            if (serviceOffering.getRamSize() != null) {
                params.put(VmDetailConstants.MEMORY, String.valueOf(serviceOffering.getRamSize()));
            } else if (MapUtils.isNotEmpty(serviceOfferingDetails) && serviceOfferingDetails.containsKey(ApiConstants.MIN_MEMORY)) {
                params.put(VmDetailConstants.MEMORY, serviceOfferingDetails.get(ApiConstants.MIN_MEMORY));
            }
        }
    }

    private String createOvfTemplateOfSourceVmwareUnmanagedInstance(String vcenter, String datacenterName, String username,
                                                                    String password, String clusterName, String sourceHostName,
                                                                    String sourceVMwareInstanceName, DataStoreTO convertLocation, int threadsCountToExportOvf) {
        HypervisorGuru vmwareGuru = hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.VMware);

        Map<String, String> params = createParamsForTemplateFromVmwareVmMigration(vcenter, datacenterName,
                username, password, clusterName, sourceHostName, sourceVMwareInstanceName);

        return vmwareGuru.createVMTemplateOutOfBand(sourceHostName, sourceVMwareInstanceName, params, convertLocation, threadsCountToExportOvf);
    }

    protected UserVm importUnmanagedInstanceFromVmwareToKvm(DataCenter zone, Cluster destinationCluster, VMTemplateVO template,
                                                            String sourceVMName, String displayName, String hostName,
                                                            Account caller, Account owner, long userId,
                                                            ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap,
                                                            Map<String, Long> nicNetworkMap, Map<String, Network.IpAddresses> nicIpAddressMap,
                                                            Map<String, String> details, ImportVmCmd cmd, boolean forced) throws ResourceAllocationException {
        Long existingVcenterId = cmd.getExistingVcenterId();
        String vcenter = cmd.getVcenter();
        String datacenterName = cmd.getDatacenterName();
        String username = cmd.getUsername();
        String password = cmd.getPassword();
        String clusterName = cmd.getClusterName();
        String sourceHostName = cmd.getHostIp();
        Long convertInstanceHostId = cmd.getConvertInstanceHostId();
        Long importInstanceHostId = cmd.getImportInstanceHostId();
        Long convertStoragePoolId = cmd.getConvertStoragePoolId();
        String extraParams = cmd.getExtraParams();
        boolean forceConvertToPool = cmd.getForceConvertToPool();
        Long guestOsId = cmd.getGuestOsId();
        boolean forceMsToImportVmFiles = Boolean.TRUE.equals(cmd.getForceMsToImportVmFiles());
        boolean useVddk = cmd.getUseVddk();

        if ((existingVcenterId == null && vcenter == null) || (existingVcenterId != null && vcenter != null)) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    "Please provide an existing vCenter ID or a vCenter IP/Name, parameters are mutually exclusive");
        }
        if (existingVcenterId == null && (StringUtils.isAnyBlank(vcenter, username, password)
                || (cmd.getBoundSourceCredential() == null && StringUtils.isBlank(datacenterName)))) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    "Please set all the information for a vCenter IP/Name, datacenter, username and password");
        }
        if (forceMsToImportVmFiles && useVddk) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    String.format("Parameters %s and %s are mutually exclusive",
                            ApiConstants.FORCE_MS_TO_IMPORT_VM_FILES, ApiConstants.USE_VDDK));
        }

        checkConversionStoragePool(convertStoragePoolId, forceConvertToPool);
        validateSelectedConversionStoragePoolForVddk(useVddk, convertStoragePoolId, serviceOffering, dataDiskOfferingMap);

        checkExtraParamsAllowed(extraParams);

        if (existingVcenterId != null) {
            VmwareDatacenterVO existingDC = vmwareDatacenterDao.findById(existingVcenterId);
            if (existingDC == null) {
                String err = String.format("Cannot find any existing VMware DC with ID %s", existingVcenterId);
                logger.error(err);
                throw new CloudRuntimeException(err);
            }
            vcenter = existingDC.getVcenterHost();
            datacenterName = existingDC.getVmwareDatacenterName();
            username = existingDC.getUser();
            password = existingDC.getPassword();
        }

        boolean isClonedInstance = false;
        UnmanagedInstanceTO sourceVMwareInstance = null;
        DataStoreTO temporaryConvertLocation = null;
        String ovfTemplateOnConvertLocation = null;
        ImportVmTask importVMTask = null;
        List<CheckedReservation> reservations = new ArrayList<>();
        try {
            HostVO convertHost = selectKVMHostForConversionInCluster(destinationCluster, convertInstanceHostId, useVddk);
            HostVO importHost = (useVddk && importInstanceHostId == null)
                    ? convertHost
                    : selectKVMHostForImportingInCluster(destinationCluster, importInstanceHostId);

            boolean isOvfExportSupported = false;
            CheckConvertInstanceAnswer conversionSupportAnswer = checkConversionSupportOnHost(convertHost, sourceVMName, false, useVddk, details);
            if (!useVddk) {
                isOvfExportSupported = conversionSupportAnswer.isOvfExportSupported();
            }
            logger.debug("The host {}  is selected to execute the conversion of the " +
                    "instance {} from VMware to KVM ", convertHost, sourceVMName);

            long importStartTime = System.currentTimeMillis();
            importVMTask = importVmTasksManager.createImportVMTaskRecord(zone, owner, userId, displayName, vcenter, datacenterName, sourceVMName,
                    convertHost, importHost);

            temporaryConvertLocation = selectInstanceConversionTemporaryLocation(
                    destinationCluster, convertHost, importHost, convertStoragePoolId, forceConvertToPool);
            List<StoragePoolVO> convertStoragePools = findInstanceConversionDestinationStoragePoolsInCluster(destinationCluster, serviceOffering, dataDiskOfferingMap, temporaryConvertLocation, forceConvertToPool);

            importVmTasksManager.updateImportVMTaskStep(importVMTask, zone, owner, convertHost, importHost, null, CloningInstance);

            // sourceVMwareInstance could be a cloned instance from sourceVMName, of the sourceVMName itself if its powered off.
            // isClonedInstance indicates if the VM is a clone of sourceVMName

            Pair<UnmanagedInstanceTO, Boolean> sourceInstanceDetails = getSourceVmwareUnmanagedInstance(vcenter, datacenterName, username, password, clusterName, sourceHostName, sourceVMName, serviceOffering);
            sourceVMwareInstance = sourceInstanceDetails.first();
            isClonedInstance = sourceInstanceDetails.second();

            // Ensure that the configured resource limits will not be exceeded before beginning the conversion process
            checkVmResourceLimitsForUnmanagedInstanceImport(owner, sourceVMwareInstance, serviceOffering, template, reservations);
            boolean isWindowsVm = sourceVMwareInstance.getOperatingSystem().toLowerCase().contains("windows");
            if (isWindowsVm) {
                checkConversionSupportOnHost(convertHost, sourceVMName, true, useVddk, details);
            }

            checkNetworkingBeforeConvertingVmwareInstance(zone, owner, displayName, hostName, sourceVMwareInstance, nicNetworkMap, nicIpAddressMap, forced);
            UnmanagedInstanceTO convertedInstance;
            if (!useVddk && (forceMsToImportVmFiles || !isOvfExportSupported)) {
                // Uses MS for OVF export to temporary conversion location
                int noOfThreads = UnmanagedVMsManager.ThreadsOnMSToImportVMwareVMFiles.value();
                importVmTasksManager.updateImportVMTaskStep(importVMTask, zone, owner, convertHost, importHost, null, ConvertingInstance);
                ovfTemplateOnConvertLocation = createOvfTemplateOfSourceVmwareUnmanagedInstance(
                        vcenter, datacenterName, username, password, clusterName, sourceHostName,
                        sourceVMwareInstance.getName(), temporaryConvertLocation, noOfThreads);
                convertedInstance = convertVmwareInstanceToKVMWithOVFOnConvertLocation(sourceVMName,
                        sourceVMwareInstance, convertHost, importHost, convertStoragePools,
                        serviceOffering, dataDiskOfferingMap, temporaryConvertLocation,
                        ovfTemplateOnConvertLocation, forceConvertToPool, extraParams);
            } else {
                // Uses KVM Host for direct conversion using VDDK, or for OVF export to temporary conversion location through ovftool
                importVmTasksManager.updateImportVMTaskStep(importVMTask, zone, owner, convertHost, importHost, null, ConvertingInstance);
                convertedInstance = convertVmwareInstanceToKVMUsingVDDKOrAfterExportingOVFToConvertLocation(
                        sourceVMName, sourceVMwareInstance, convertHost, importHost,
                        convertStoragePools, serviceOffering, dataDiskOfferingMap,
                        temporaryConvertLocation, vcenter, username, password, datacenterName, forceConvertToPool, extraParams, useVddk, details);
            }

            sanitizeConvertedInstance(convertedInstance, sourceVMwareInstance);
            importVmTasksManager.updateImportVMTaskStep(importVMTask, zone, owner, convertHost, importHost, null, Importing);
            UserVm userVm = importVirtualMachineInternal(convertedInstance, null, zone, destinationCluster, null,
                    template, displayName, hostName, caller, owner, userId,
                    serviceOffering, dataDiskOfferingMap,
                    nicNetworkMap, nicIpAddressMap, guestOsId,
                    details, false, forced, false);
            long timeElapsedInSecs = (System.currentTimeMillis() - importStartTime) / 1000;
            logger.debug(String.format("VMware VM %s imported successfully to CloudStack instance %s (%s), Time taken: %d secs, OVF files imported from %s, Source VMware VM details - OS: %s, PowerState: %s, Disks: %s, NICs: %s",
                    sourceVMName, displayName, displayName, timeElapsedInSecs, (ovfTemplateOnConvertLocation != null)? "MS" : "KVM Host", sourceVMwareInstance.getOperatingSystem(), sourceVMwareInstance.getPowerState(), sourceVMwareInstance.getDisks(), sourceVMwareInstance.getNics()));
            importVmTasksManager.updateImportVMTaskStep(importVMTask, zone, owner, convertHost, importHost, userVm.getId(), Completed);
            return userVm;
        } catch (CloudRuntimeException e) {
            logger.error(String.format("Error importing VM: %s", e.getMessage()), e);
            importVmTasksManager.updateImportVMTaskErrorState(importVMTask, ImportVmTask.TaskState.Failed, e.getMessage());
            ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_ERROR, EventTypes.EVENT_VM_IMPORT,
                    cmd.getEventDescription(), null, null, 0);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, e.getMessage());
        } finally {
            if (isClonedInstance && sourceVMwareInstance != null) {
                removeClonedInstance(vcenter, datacenterName, username, password, sourceHostName, sourceVMwareInstance.getName(), sourceVMName);
            }
            if (temporaryConvertLocation != null  && StringUtils.isNotBlank(ovfTemplateOnConvertLocation)) {
                removeTemplate(temporaryConvertLocation, ovfTemplateOnConvertLocation);
            }
            closeReservations(reservations);
        }
    }

    /**
     * Check whether the conversion storage pool exists and is suitable for the conversion or not.
     * Secondary storage is only allowed when forceConvertToPool is false.
     * @param convertStoragePoolId the ID of the storage pool (primary or secondary)
     * @param forceConvertToPool when true, only primary storage pool must be allowed
     * @throws CloudRuntimeException in case these requirements are not met
     */
    protected void checkConversionStoragePool(Long convertStoragePoolId, boolean forceConvertToPool) {
        if (forceConvertToPool && convertStoragePoolId == null) {
            String msg = "The parameter forceconverttopool is set to true, but a primary storage pool has not been provided for conversion";
            logFailureAndThrowException(msg);
        }
        if (convertStoragePoolId != null) {
            StoragePoolVO selectedStoragePool = primaryDataStoreDao.findById(convertStoragePoolId);
            if (selectedStoragePool == null) {
                logFailureAndThrowException(String.format("Cannot find a storage pool with ID %s", convertStoragePoolId));
            }
            if (forceConvertToPool && !forceConvertToPoolAllowedTypes.contains(selectedStoragePool.getPoolType())) {
                logFailureAndThrowException(String.format("The selected storage pool %s does not support direct conversion " +
                        "as its type %s", selectedStoragePool.getName(), selectedStoragePool.getPoolType().name()));
            }
        }
    }

    protected void validateSelectedConversionStoragePoolForVddk(boolean useVddk, Long convertStoragePoolId,
                                                                ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap) {
        if (!useVddk || convertStoragePoolId == null) {
            return;
        }

        StoragePoolVO selectedStoragePool = primaryDataStoreDao.findById(convertStoragePoolId);
        if (selectedStoragePool == null) {
            return;
        }

        if (serviceOffering.getDiskOfferingId() != null) {
            DiskOfferingVO rootDiskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
            if (rootDiskOffering == null) {
                throw new InvalidParameterValueException(String.format("Cannot find disk offering with ID %s that belongs to the service offering %s",
                        serviceOffering.getDiskOfferingId(), serviceOffering.getName()));
            }
            if (!volumeApiService.doesStoragePoolSupportDiskOffering(selectedStoragePool, rootDiskOffering)) {
                throw new InvalidParameterValueException(String.format("The root disk offering '%s' is not supported by the selected conversion storage pool '%s'. " +
                                "When using VDDK, all selected disk offerings must be compatible with the conversion storage pool, as it will become the primary storage for the imported volumes.",
                        rootDiskOffering.getName(), selectedStoragePool.getName()));
            }
        }

        if (MapUtils.isNotEmpty(dataDiskOfferingMap)) {
            for (Long diskOfferingId : dataDiskOfferingMap.values()) {
                DiskOfferingVO diskOffering = diskOfferingDao.findById(diskOfferingId);
                if (diskOffering == null) {
                    throw new InvalidParameterValueException(String.format("Cannot find disk offering with ID %s", diskOfferingId));
                }
                if (!volumeApiService.doesStoragePoolSupportDiskOffering(selectedStoragePool, diskOffering)) {
                    throw new InvalidParameterValueException(String.format("The data disk offering '%s' is not supported by the selected conversion storage pool '%s'. " +
                                    "When using VDDK, all selected disk offerings must be compatible with the conversion storage pool, as it will become the primary storage for the imported volumes.",
                            diskOffering.getName(), selectedStoragePool.getName()));
                }
            }
        }
    }

    private void checkNetworkingBeforeConvertingVmwareInstance(DataCenter zone, Account owner, String displayName,
                                                               String hostName, UnmanagedInstanceTO sourceVMwareInstance,
                                                               Map<String, Long> nicNetworkMap,
                                                               Map<String, Network.IpAddresses> nicIpAddressMap,
                                                               boolean forced) {
        List<UnmanagedInstanceTO.Nic> nics = sourceVMwareInstance.getNics();
        List<Long> networkIds = new ArrayList<>(nicNetworkMap.values());
        if (nics.size() != networkIds.size()) {
            String msg = String.format("Different number of nics found on instance %s: %s vs %s nics provided",
                    sourceVMwareInstance.getName(), nics.size(), networkIds.size());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }

        for (UnmanagedInstanceTO.Nic nic : nics) {
            Long networkId = nicNetworkMap.get(nic.getNicId());
            NetworkVO network = networkDao.findById(networkId);
            if (network == null) {
                String err = String.format("Cannot find a network with id = %s", networkId);
                logger.error(err);
                throw new CloudRuntimeException(err);
            }
            Network.IpAddresses ipAddresses = null;
            if (MapUtils.isNotEmpty(nicIpAddressMap) && nicIpAddressMap.containsKey(nic.getNicId())) {
                ipAddresses = nicIpAddressMap.get(nic.getNicId());
            }
            boolean autoImport = ipAddresses != null && ipAddresses.getIp4Address() != null && ipAddresses.getIp4Address().equalsIgnoreCase("auto");
            checkUnmanagedNicAndNetworkMacAddressForImport(network, nic, forced);
            checkUnmanagedNicAndNetworkForImport(displayName, nic, network, zone, owner, autoImport, Hypervisor.HypervisorType.KVM);
            checkUnmanagedNicAndNetworkHostnameForImport(displayName, nic, network, hostName);
            checkUnmanagedNicIpAndNetworkForImport(displayName, nic, network, ipAddresses);
        }
    }

    private void checkUnmanagedNicAndNetworkMacAddressForImport(NetworkVO network, UnmanagedInstanceTO.Nic nic, boolean forced) {
        NicVO existingNic = nicDao.findByNetworkIdAndMacAddress(network.getId(), nic.getMacAddress());
        if (existingNic != null && !forced) {
            String err = String.format("NIC %s with MAC address %s already exists on network %s and forced flag is disabled. " +
                    "Retry with forced flag enabled if a new MAC address to be generated.", nic, nic.getMacAddress(), network);
            logger.error(err);
            throw new CloudRuntimeException(err);
        }
    }

    private void sanitizeConvertedInstance(UnmanagedInstanceTO convertedInstance, UnmanagedInstanceTO sourceVMwareInstance) {
        convertedInstance.setCpuCores(sourceVMwareInstance.getCpuCores());
        convertedInstance.setCpuSpeed(sourceVMwareInstance.getCpuSpeed());
        convertedInstance.setCpuCoresPerSocket(sourceVMwareInstance.getCpuCoresPerSocket());
        convertedInstance.setMemory(sourceVMwareInstance.getMemory());
        convertedInstance.setPowerState(UnmanagedInstanceTO.PowerState.PowerOff);
        List<UnmanagedInstanceTO.Disk> convertedInstanceDisks = convertedInstance.getDisks();
        List<UnmanagedInstanceTO.Disk> sourceVMwareInstanceDisks = sourceVMwareInstance.getDisks();
        for (int i = 0; i < convertedInstanceDisks.size(); i++) {
            UnmanagedInstanceTO.Disk disk = convertedInstanceDisks.get(i);
            disk.setDiskId(sourceVMwareInstanceDisks.get(i).getDiskId());
        }
        List<UnmanagedInstanceTO.Nic> convertedInstanceNics = convertedInstance.getNics();
        List<UnmanagedInstanceTO.Nic> sourceVMwareInstanceNics = sourceVMwareInstance.getNics();
        if (CollectionUtils.isEmpty(convertedInstanceNics) && CollectionUtils.isNotEmpty(sourceVMwareInstanceNics)) {
            for (UnmanagedInstanceTO.Nic nic : sourceVMwareInstanceNics) {
                // In case the NICs information is not parsed from the converted XML domain, use the cloned instance NICs with virtio adapter
                nic.setAdapterType("virtio");
            }
            convertedInstance.setNics(sourceVMwareInstanceNics);
            for (int i = 0; i < convertedInstanceNics.size(); i++) {
                UnmanagedInstanceTO.Nic nic = convertedInstanceNics.get(i);
                nic.setNicId(sourceVMwareInstanceNics.get(i).getNicId());
            }
        } else if (CollectionUtils.isNotEmpty(convertedInstanceNics) && CollectionUtils.isNotEmpty(sourceVMwareInstanceNics)
                && convertedInstanceNics.size() == sourceVMwareInstanceNics.size()) {
            for (int i = 0; i < convertedInstanceNics.size(); i++) {
                UnmanagedInstanceTO.Nic nic = convertedInstanceNics.get(i);
                nic.setNicId(sourceVMwareInstanceNics.get(i).getNicId());
                if (nic.getMacAddress() == null) {
                    nic.setMacAddress(sourceVMwareInstanceNics.get(i).getMacAddress());
                }
            }
        }
    }

    private void removeClonedInstance(String vcenter, String datacenterName, String username, String password,
                                      String sourceHostName, String clonedInstanceName, String sourceVM) {
        HypervisorGuru vmwareGuru = hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.VMware);
        Map<String, String> params = createParamsForRemoveClonedInstance(vcenter, datacenterName, username, password, sourceVM);
        boolean result = vmwareGuru.removeClonedHypervisorVMOutOfBand(sourceHostName, clonedInstanceName, params);
        if (!result) {
            String msg = String.format("Could not properly remove the cloned instance %s from VMware datacenter %s:%s",
                    clonedInstanceName, vcenter, datacenterName);
            logger.warn(msg);
            return;
        }
        logger.debug(String.format("Removed the cloned instance %s from VMWare datacenter %s/%s",
                clonedInstanceName, vcenter, datacenterName));
    }

    private void removeTemplate(DataStoreTO convertLocation, String ovfTemplateOnConvertLocation) {
        HypervisorGuru vmwareGuru = hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.VMware);
        boolean result = vmwareGuru.removeVMTemplateOutOfBand(convertLocation, ovfTemplateOnConvertLocation);
        if (!result) {
            String msg = String.format("Could not remove the template file %s on datastore %s",
                    ovfTemplateOnConvertLocation, convertLocation.getUrl());
            logger.warn(msg);
            return;
        }
        logger.debug(String.format("Removed the template file %s on datastore %s",
                ovfTemplateOnConvertLocation, convertLocation.getUrl()));
    }

    private Map<String, String> createParamsForRemoveClonedInstance(String vcenter, String datacenterName, String username,
                                                                    String password, String sourceVM) {
        Map<String, String> params = new HashMap<>();
        params.put(VmDetailConstants.VMWARE_VCENTER_HOST, vcenter);
        params.put(VmDetailConstants.VMWARE_DATACENTER_NAME, datacenterName);
        params.put(VmDetailConstants.VMWARE_VCENTER_USERNAME, username);
        params.put(VmDetailConstants.VMWARE_VCENTER_PASSWORD, password);
        return params;
    }

    HostVO selectKVMHostForImportingInCluster(Cluster destinationCluster, Long importInstanceHostId) {
        if (importInstanceHostId != null) {
            String err = null;
            HostVO selectedHost = hostDao.findById(importInstanceHostId);
            if (selectedHost == null) {
                err = String.format("Cannot find host with ID %s to import the instance",
                        importInstanceHostId);
            } else if (selectedHost.getResourceState() != ResourceState.Enabled) {
                err = String.format(
                        "Cannot import the converted instance on the host %s as it is not in Enabled state",
                        selectedHost);
            } else if (selectedHost.getStatus() != Status.Up) {
                err = String.format(
                        "Cannot import the converted instance on the host %s as it is not running",
                        selectedHost);
            } else if (selectedHost.getType() != Host.Type.Routing) {
                err = String.format(
                        "Cannot import the converted instance on the host %s as it is not a routing host",
                        selectedHost);
            } else if (destinationCluster.getId() != selectedHost.getClusterId()) {
                err = String.format(
                        "Cannot import the converted instance on the host %s as it is not in the same cluster as the destination cluster",
                        selectedHost);
            }

            if (err != null) {
                logger.error(err);
                throw new CloudRuntimeException(err);
            }
            return selectedHost;
        }

        List<HostVO> hosts = hostDao.listByClusterAndHypervisorType(destinationCluster.getId(), destinationCluster.getHypervisorType());
        if (CollectionUtils.isNotEmpty(hosts)) {
            return hosts.get(new Random().nextInt(hosts.size()));
        }

        String err = String.format(
                "Could not find any suitable %s host in cluster %s to import the converted instance",
                destinationCluster.getHypervisorType(), destinationCluster);
        logger.error(err);
        throw new CloudRuntimeException(err);
    }

    HostVO selectKVMHostForConversionInCluster(Cluster destinationCluster, Long convertInstanceHostId, boolean useVddk) {
        if (convertInstanceHostId != null) {
            HostVO selectedHost = hostDao.findById(convertInstanceHostId);
            String err = null;
            if (selectedHost == null) {
                err = String.format("Cannot find host with ID %s for conversion",
                        convertInstanceHostId);
            } else if (!List.of(ResourceState.Enabled, ResourceState.Disabled).contains(selectedHost.getResourceState())) {
                err = String.format(
                        "Cannot perform the conversion on the host %s as the host is in %s state",
                        selectedHost, selectedHost.getResourceState());
            } else if (selectedHost.getStatus() != Status.Up) {
                err = String.format(
                        "Cannot perform the conversion on the host %s as it is not running",
                        selectedHost);
            } else if (selectedHost.getType() != Host.Type.Routing) {
                err = String.format(
                        "Cannot perform the conversion on the host %s as it is not a routing host",
                        selectedHost);
            } else if (destinationCluster.getDataCenterId() != selectedHost.getDataCenterId()) {
                err = String.format(
                        "Cannot perform the conversion on the host %s as it is not in the same zone as the destination cluster",
                        selectedHost);
            }
            if (err != null) {
                logger.error(err);
                throw new CloudRuntimeException(err);
            }
            return selectedHost;
        }

        // Auto select host with conversion capability
        List<HostVO> hosts = hostDao.listByClusterHypervisorTypeAndHostCapability(destinationCluster.getId(), destinationCluster.getHypervisorType(), Host.HOST_INSTANCE_CONVERSION);
        if (CollectionUtils.isNotEmpty(hosts)) {
            if (useVddk) {
                List<HostVO> vddkHosts = filterHostsWithVddkSupport(hosts);
                if (CollectionUtils.isNotEmpty(vddkHosts)) {
                    hosts = vddkHosts;
                }
            }
            if (CollectionUtils.isNotEmpty(hosts)) {
                return hosts.get(new Random().nextInt(hosts.size()));
            }
        }

        // Try without host capability check
        hosts = hostDao.listByClusterAndHypervisorType(destinationCluster.getId(), destinationCluster.getHypervisorType());
        if (CollectionUtils.isNotEmpty(hosts)) {
            if (useVddk) {
                List<HostVO> vddkHosts = filterHostsWithVddkSupport(hosts);
                if (CollectionUtils.isNotEmpty(vddkHosts)) {
                    hosts = vddkHosts;
                }
            }
            if (CollectionUtils.isNotEmpty(hosts)) {
                return hosts.get(new Random().nextInt(hosts.size()));
            }
        }

        String err = useVddk
                ? String.format("Could not find any suitable %s host in cluster %s with '%s' configured to perform the VDDK-based instance conversion",
                destinationCluster.getHypervisorType(), destinationCluster, Host.HOST_VDDK_SUPPORT)
                : String.format("Could not find any suitable %s host in cluster %s to perform the instance conversion",
                destinationCluster.getHypervisorType(), destinationCluster);
        logger.error(err);
        throw new CloudRuntimeException(err);
    }

    private List<HostVO> filterHostsWithVddkSupport(List<HostVO> hosts) {
        return hosts.stream().filter(h -> {
            hostDao.loadDetails(h);
            return Boolean.parseBoolean(h.getDetail(Host.HOST_VDDK_SUPPORT));
        }).collect(Collectors.toList());
    }

    private CheckConvertInstanceAnswer checkConversionSupportOnHost(HostVO convertHost, String sourceVM,
                                                                    boolean checkWindowsGuestConversionSupport,
                                                                    boolean useVddk, Map<String, String> details) {
        logger.debug(String.format("Checking the %s%s conversion support on the host %s",
                useVddk ? "VDDK " : "",
                checkWindowsGuestConversionSupport ? "windows guest " : "",
                convertHost));
        CheckConvertInstanceCommand cmd = new CheckConvertInstanceCommand(checkWindowsGuestConversionSupport, useVddk);
        if (MapUtils.isNotEmpty(details)) {
            cmd.setVddkLibDir(StringUtils.trimToNull(details.get(Host.HOST_VDDK_LIB_DIR)));
        }
        int timeoutSeconds = 60;
        cmd.setWait(timeoutSeconds);

        CheckConvertInstanceAnswer checkConvertInstanceAnswer;
        try {
            checkConvertInstanceAnswer = (CheckConvertInstanceAnswer) agentManager.send(convertHost.getId(), cmd);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            String err = String.format("Failed to check %s conversion support on the host %s for converting instance %s from VMware to KVM due to: %s",
                    checkWindowsGuestConversionSupport? "windows guest" : "", convertHost, sourceVM, e.getMessage());
            logger.error(err);
            throw new CloudRuntimeException(err);
        }

        if (!checkConvertInstanceAnswer.getResult()) {
            String err = String.format("The host %s doesn't support conversion of instance %s from VMware to KVM due to: %s",
                    convertHost, sourceVM, checkConvertInstanceAnswer.getDetails());
            logger.error(err);
            throw new CloudRuntimeException(err);
        }

        return checkConvertInstanceAnswer;
    }

    private UnmanagedInstanceTO convertVmwareInstanceToKVMWithOVFOnConvertLocation(
            String sourceVM, UnmanagedInstanceTO sourceVMwareInstance, HostVO convertHost,
            HostVO importHost, List<StoragePoolVO> convertStoragePools,
            ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap,
            DataStoreTO temporaryConvertLocation, String ovfTemplateDirConvertLocation,
            boolean forceConvertToPool, String extraParams) {

        logger.debug("Delegating the conversion of instance {} from VMware to KVM to the host {} using OVF {} on conversion datastore",
                sourceVM, convertHost, ovfTemplateDirConvertLocation);

        RemoteInstanceTO remoteInstanceTO = new RemoteInstanceTO(sourceVM, sourceVMwareInstance.getClusterName(), sourceVMwareInstance.getHostName());
        List<String> destinationStoragePools = selectInstanceConversionStoragePools(convertStoragePools, sourceVMwareInstance.getDisks(), serviceOffering, dataDiskOfferingMap);
        ConvertInstanceCommand cmd = new ConvertInstanceCommand(remoteInstanceTO,
                Hypervisor.HypervisorType.KVM, temporaryConvertLocation,
                ovfTemplateDirConvertLocation, false, false, sourceVM);
        if (StringUtils.isNotBlank(extraParams)) {
            cmd.setExtraParams(extraParams);
        }
        int timeoutSeconds = UnmanagedVMsManager.ConvertVmwareInstanceToKvmTimeout.value() * 60 * 60;
        cmd.setWait(timeoutSeconds);

        return convertAndImportToKVM(cmd, convertHost, importHost, sourceVM,
                remoteInstanceTO, destinationStoragePools, temporaryConvertLocation, forceConvertToPool);
    }

    private UnmanagedInstanceTO convertVmwareInstanceToKVMUsingVDDKOrAfterExportingOVFToConvertLocation(
            String sourceVM, UnmanagedInstanceTO sourceVMwareInstance, HostVO convertHost,
            HostVO importHost, List<StoragePoolVO> convertStoragePools,
            ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap,
            DataStoreTO temporaryConvertLocation, String vcenterHost, String vcenterUsername,
            String vcenterPassword, String datacenterName, boolean forceConvertToPool, String extraParams,
            boolean useVddk, Map<String, String> details) {
        logger.debug("Delegating the conversion of instance {} from VMware to KVM to the host {} after OVF export through ovftool", sourceVM, convertHost);

        RemoteInstanceTO remoteInstanceTO = new RemoteInstanceTO(sourceVMwareInstance.getName(), sourceVMwareInstance.getPath(), vcenterHost, vcenterUsername, vcenterPassword, datacenterName, sourceVMwareInstance.getClusterName(), sourceVMwareInstance.getHostName());
        List<String> destinationStoragePools = selectInstanceConversionStoragePools(convertStoragePools, sourceVMwareInstance.getDisks(), serviceOffering, dataDiskOfferingMap);
        ConvertInstanceCommand cmd = new ConvertInstanceCommand(remoteInstanceTO,
                Hypervisor.HypervisorType.KVM, temporaryConvertLocation, null, false, true, sourceVM);
        int timeoutSeconds = UnmanagedVMsManager.ConvertVmwareInstanceToKvmTimeout.value() * 60 * 60;
        cmd.setWait(timeoutSeconds);
        int noOfThreads = UnmanagedVMsManager.ThreadsOnKVMHostToImportVMwareVMFiles.value();
        if (noOfThreads == 0) {
            // Use no. of threads as the disks count
            noOfThreads = sourceVMwareInstance.getDisks().size();
        }
        cmd.setThreadsCountToExportOvf(noOfThreads);
        if (StringUtils.isNotBlank(extraParams)) {
            cmd.setExtraParams(extraParams);
        }
        cmd.setUseVddk(useVddk);
        applyVddkOverridesFromDetails(cmd, details);
        return convertAndImportToKVM(cmd, convertHost, importHost, sourceVM,
                remoteInstanceTO, destinationStoragePools, temporaryConvertLocation, forceConvertToPool);
    }

    private void applyVddkOverridesFromDetails(ConvertInstanceCommand cmd, Map<String, String> details) {
        if (MapUtils.isEmpty(details)) {
            return;
        }

        cmd.setVddkLibDir(StringUtils.trimToNull(details.get(Host.HOST_VDDK_LIB_DIR)));
        cmd.setVddkTransports(StringUtils.trimToNull(details.get(DETAIL_VDDK_TRANSPORTS)));
        cmd.setVddkThumbprint(StringUtils.trimToNull(details.get(DETAIL_VDDK_THUMBPRINT)));
    }

    private UnmanagedInstanceTO convertAndImportToKVM(ConvertInstanceCommand convertInstanceCommand, HostVO convertHost, HostVO importHost,
                                                      String sourceVM,
                                                      RemoteInstanceTO remoteInstanceTO,
                                                      List<String> destinationStoragePools,
                                                      DataStoreTO temporaryConvertLocation,
                                                      boolean forceConvertToPool) {
        Answer convertAnswer;
        try {
            convertAnswer = agentManager.send(convertHost.getId(), convertInstanceCommand);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            String err = String.format("Could not send the convert instance command to host %s due to: %s",
                    convertHost, e.getMessage());
            logger.error(err, e);
            throw new CloudRuntimeException(err);
        }

        if (!(convertAnswer instanceof ConvertInstanceAnswer) || !convertAnswer.getResult()) {
            String err = String.format("The convert process failed for instance %s from VMware to KVM on host %s: %s",
                    sourceVM, convertHost, convertAnswer == null ? "No answer" : convertAnswer.getDetails());
            logger.error(err);
            throw new CloudRuntimeException(err);
        }

        boolean cleanupConvertedDisks = false;
        String convertedDisksPrefix = null;
        Answer importAnswer;
        try {
            convertedDisksPrefix = ((ConvertInstanceAnswer)convertAnswer).getTemporaryConvertUuid();
            ImportConvertedInstanceCommand importCmd = new ImportConvertedInstanceCommand(
                    remoteInstanceTO, destinationStoragePools, temporaryConvertLocation,
                    convertedDisksPrefix, forceConvertToPool);
            importAnswer = agentManager.send(importHost.getId(), importCmd);

            if (!(importAnswer instanceof ImportConvertedInstanceAnswer) || !importAnswer.getResult()) {
                cleanupConvertedDisks = true;
                String err = String.format(
                        "The import process failed for instance %s from VMware to KVM on host %s: %s",
                        sourceVM, importHost, importAnswer == null ? "No answer" : importAnswer.getDetails());
                logger.error(err);
                throw new CloudRuntimeException(err);
            }
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            cleanupConvertedDisks = true;
            String err = String.format(
                    "Could not send the import converted instance command to host %s due to: %s",
                    importHost, e.getMessage());
            logger.error(err, e);
            throw new CloudRuntimeException(err);
        } finally {
            if (cleanupConvertedDisks) {
                cleanupConvertedDisks(sourceVM, convertHost, temporaryConvertLocation, convertedDisksPrefix);
            }
        }

        return ((ImportConvertedInstanceAnswer) importAnswer).getConvertedInstance();
    }

    private void cleanupConvertedDisks(String sourceVM, HostVO convertHost, DataStoreTO temporaryConvertLocation, String convertedDisksPrefix) {
        logger.debug("Cleaning up the converted disks for the VM {} through the conversion host {}", sourceVM, convertHost.getName());
        CleanupConvertedInstanceDisksCommand cleanupCommand =
                new CleanupConvertedInstanceDisksCommand(temporaryConvertLocation, convertedDisksPrefix);
        try {
            Answer cleanupAnswer = agentManager.send(convertHost.getId(), cleanupCommand);
            if (cleanupAnswer == null || !cleanupAnswer.getResult()) {
                logger.warn("Failed to cleanup the converted disks for the VM {} through " +
                        "the conversion host {}: {}", sourceVM, convertHost.getName(), cleanupAnswer == null ? "No answer" : cleanupAnswer.getDetails());
            }
        } catch (AgentUnavailableException | OperationTimedoutException | RuntimeException e) {
            logger.error("Error cleaning up converted disks for VM {} through the conversion host {}",
                    sourceVM, convertHost.getName(), e);
        }
    }

    private List<StoragePoolVO> findInstanceConversionDestinationStoragePoolsInCluster(
            Cluster destinationCluster, ServiceOfferingVO serviceOffering,
            Map<String, Long> dataDiskOfferingMap,
            DataStoreTO temporaryConvertLocation, boolean forceConvertToPool) {
        List<StoragePoolVO> poolsList = new ArrayList<>();
        if (!forceConvertToPool) {
            // Try to find pools based on disk offering tags
            Set<Long> candidatePoolIds = new HashSet<>();
            if (serviceOffering.getDiskOfferingId() != null) {
                DiskOfferingVO diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
                if (diskOffering != null && StringUtils.isNotBlank(diskOffering.getTags())) {
                    String tag = diskOffering.getTags();
                    List<Long> ids = storagePoolTagsDao.listPoolIdsByTag(tag);
                    if (ids != null) {
                        candidatePoolIds.addAll(ids);
                    }
                }
            }

            if (!candidatePoolIds.isEmpty()) {
                for (Long poolid : candidatePoolIds) {
                    StoragePoolVO pool = primaryDataStoreDao.findById(poolid);
                    if (pool == null) {
                        continue;
                    }
                    poolsList.add(pool);
                }
            }
            logger.info("find poolsList : " + poolsList);

            // Fallback to previous behavior if no tagged pools found
            if (poolsList.isEmpty()) {
                Set<StoragePoolVO> pools = new HashSet<>(primaryDataStoreDao.listPoolsByCluster(destinationCluster.getId()));
                pools.addAll(primaryDataStoreDao.findZoneWideStoragePoolsByHypervisor(destinationCluster.getDataCenterId(), Hypervisor.HypervisorType.KVM));
                if (pools.isEmpty()) {
                    String msg = String.format("Cannot find suitable storage pools in the cluster %s for the conversion", destinationCluster.getName());
                    logger.error(msg);
                    throw new CloudRuntimeException(msg);
                }
                poolsList.addAll(pools);
            }
        } else {
            DataStore dataStore = dataStoreManager.getDataStore(temporaryConvertLocation.getUuid(), temporaryConvertLocation.getRole());
            poolsList = Collections.singletonList(primaryDataStoreDao.findById(dataStore.getId()));
        }

        if (serviceOffering.getDiskOfferingId() != null) {
            DiskOfferingVO diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
            if (diskOffering == null) {
                String msg = String.format("Cannot find disk offering with ID %s that belongs to the service offering %s", serviceOffering.getDiskOfferingId(), serviceOffering.getName());
                logger.error(msg);
                throw new CloudRuntimeException(msg);
            }
            if (getStoragePoolWithTags(poolsList, diskOffering.getTags()) == null) {
                String msg = String.format("Cannot find suitable storage pool for disk offering %s that belongs to the service offering %s", diskOffering.getName(), serviceOffering.getName());
                logger.error(msg);
                throw new CloudRuntimeException(msg);
            }
        }
        for (Long diskOfferingId : dataDiskOfferingMap.values()) {
            DiskOfferingVO diskOffering = diskOfferingDao.findById(diskOfferingId);
            if (diskOffering == null) {
                String msg = String.format("Cannot find disk offering with ID %s", diskOfferingId);
                logger.error(msg);
                throw new CloudRuntimeException(msg);
            }
            if (getStoragePoolWithTags(poolsList, diskOffering.getTags()) == null) {
                String msg = String.format("Cannot find suitable storage pool for disk offering %s", diskOffering.getName());
                logger.error(msg);
                throw new CloudRuntimeException(msg);
            }
        }

        return poolsList;
    }

    private StoragePoolVO getStoragePoolWithTags(List<StoragePoolVO> pools, String tags) {
        if (StringUtils.isEmpty(tags)) {
            return pools.get(0);
        }
        for (StoragePoolVO pool : pools) {
            if (volumeApiService.doesStoragePoolSupportDiskOfferingTags(pool, tags)) {
                return pool;
            }
        }
        return null;
    }

    private List<String> selectInstanceConversionStoragePools(
            List<StoragePoolVO> pools, List<UnmanagedInstanceTO.Disk> disks,
            ServiceOfferingVO serviceOffering, Map<String, Long> dataDiskOfferingMap
    ) {
        List<String> storagePools = new ArrayList<>(disks.size());
        Set<String> dataDiskIds = dataDiskOfferingMap.keySet();
        for (UnmanagedInstanceTO.Disk disk : disks) {
            Long diskOfferingId = null;
            if (dataDiskIds.contains(disk.getDiskId())) {
                diskOfferingId = dataDiskOfferingMap.get(disk.getDiskId());
            } else {
                diskOfferingId = serviceOffering.getDiskOfferingId();
            }

            //TODO: Choose pools by capacity
            if (diskOfferingId == null) {
                storagePools.add(pools.get(0).getUuid());
            } else {
                DiskOfferingVO diskOffering = diskOfferingDao.findById(diskOfferingId);
                StoragePoolVO pool = getStoragePoolWithTags(pools, diskOffering.getTags());
                storagePools.add(pool.getUuid());
            }
        }
        return storagePools;
    }

    private void logFailureAndThrowException(String msg) {
        logger.error(msg);
        throw new CloudRuntimeException(msg);
    }

    private void checkBeforeSelectingTemporaryConversionStoragePool(StoragePoolVO selectedStoragePool, Long convertStoragePoolId, Cluster destinationCluster, HostVO convertHost) {
        if (selectedStoragePool == null) {
            logFailureAndThrowException(String.format("Cannot find a storage pool with ID %s", convertStoragePoolId));
        }
        if ((selectedStoragePool.getScope() == ScopeType.CLUSTER && selectedStoragePool.getClusterId() != destinationCluster.getId()) ||
                (selectedStoragePool.getScope() == ScopeType.ZONE && selectedStoragePool.getDataCenterId() != destinationCluster.getDataCenterId())) {
            logFailureAndThrowException(String.format("Cannot use the storage pool %s for the instance conversion as " +
                    "it is not in the scope of the cluster %s", selectedStoragePool.getName(), destinationCluster.getName()));
        }
        if (convertHost != null && selectedStoragePool.getScope() == ScopeType.CLUSTER && !selectedStoragePool.getClusterId().equals(convertHost.getClusterId())) {
            logFailureAndThrowException(String.format("Cannot use the storage pool %s for the instance conversion as " +
                    "the host %s for conversion is in a different cluster", selectedStoragePool.getName(), convertHost.getName()));
        }
    }

    private DataStoreTO getImageStoreOnDestinationZoneForTemporaryConversion(Cluster destinationCluster, boolean forceConvertToPool) {
        if (forceConvertToPool) {
            logFailureAndThrowException("Please select a primary storage pool when the parameter forceconverttopool is set to true");
        }
        long zoneId = destinationCluster.getDataCenterId();
        ImageStoreVO imageStore = imageStoreDao.findOneByZoneAndProtocol(zoneId, "nfs");
        if (imageStore == null) {
            logFailureAndThrowException(String.format("Could not find an NFS secondary storage pool on zone %s to use as a temporary location " +
                    "for instance conversion", zoneId));
        }
        DataStore dataStore = dataStoreManager.getDataStore(imageStore.getId(), DataStoreRole.Image);
        return dataStore.getTO();
    }

    private void checkDestinationOrTemporaryStoragePoolForConversion(StoragePoolVO selectedStoragePool, boolean forceConvertToPool, HostVO convertHost, HostVO importHost) {
        if (selectedStoragePool.getScope() == ScopeType.HOST && (ObjectUtils.anyNull(convertHost, importHost) ||
                ObjectUtils.allNotNull(convertHost, importHost) && convertHost.getId() != importHost.getId() ||
                !forceConvertToPool) ) {
            logFailureAndThrowException("Please select the same host as convert and importing host and " +
                    "set forceconvertopool to true to use a local storage pool for conversion");
        }
        if (!forceConvertToPool && selectedStoragePool.getPoolType() != Storage.StoragePoolType.NetworkFilesystem) {
            logFailureAndThrowException(String.format("The storage pool %s is not supported for temporary conversion location," +
                    "only NFS storage pools are supported when forceconverttopool is set to false", selectedStoragePool.getName()));
        }
    }

    protected DataStoreTO selectInstanceConversionTemporaryLocation(Cluster destinationCluster,
                                                                    HostVO convertHost, HostVO importHost,
                                                                    Long convertStoragePoolId, boolean forceConvertToPool) {
        if (convertStoragePoolId == null) {
            String msg = String.format("No convert storage pool has been provided, " +
                    "selecting an NFS secondary storage pool from the destination cluster (%s) zone", destinationCluster.getName());
            logger.debug(msg);
            return getImageStoreOnDestinationZoneForTemporaryConversion(destinationCluster, forceConvertToPool);
        }

        StoragePoolVO selectedStoragePool = primaryDataStoreDao.findById(convertStoragePoolId);
        checkBeforeSelectingTemporaryConversionStoragePool(selectedStoragePool, convertStoragePoolId, destinationCluster, convertHost);
        checkDestinationOrTemporaryStoragePoolForConversion(selectedStoragePool, forceConvertToPool, convertHost, importHost);

        return dataStoreManager.getPrimaryDataStore(convertStoragePoolId).getTO();
    }

    protected Map<String, String> createParamsForTemplateFromVmwareVmMigration(String vcenterHost, String datacenterName,
                                                                               String username, String password,
                                                                               String clusterName, String sourceHostName,
                                                                               String sourceVMName) {
        Map<String, String> params = new HashMap<>();
        params.put(VmDetailConstants.VMWARE_VCENTER_HOST, vcenterHost);
        params.put(VmDetailConstants.VMWARE_DATACENTER_NAME, datacenterName);
        params.put(VmDetailConstants.VMWARE_VCENTER_USERNAME, username);
        params.put(VmDetailConstants.VMWARE_VCENTER_PASSWORD, password);
        params.put(VmDetailConstants.VMWARE_CLUSTER_NAME, clusterName);
        params.put(VmDetailConstants.VMWARE_HOST_NAME, sourceHostName);
        params.put(VmDetailConstants.VMWARE_VM_NAME, sourceVMName);
        return params;
    }

    @Override
    public List<Class<?>> getCommands() {
        final List<Class<?>> cmdList = new ArrayList<Class<?>>();
        cmdList.add(ListUnmanagedInstancesCmd.class);
        cmdList.add(ImportUnmanagedInstanceCmd.class);
        cmdList.add(UnmanageVMInstanceCmd.class);
        cmdList.add(ListVmsForImportCmd.class);
        cmdList.add(ImportVmCmd.class);
        cmdList.add(ImportUnmanagedInstanceForAblestackV2KCmd.class);
        cmdList.add(ImportUnmanagedInstanceForAblestackN2KCmd.class);
        cmdList.add(ListImportVMTasksCmd.class);
        cmdList.add(ListImportWorkspaceTasksCmd.class);
        cmdList.add(ListMigrationSourceCredentialsCmd.class);
        cmdList.add(RegisterMigrationSourceCredentialCmd.class);
        cmdList.add(UpdateMigrationSourceCredentialCmd.class);
        cmdList.add(TestMigrationSourceCredentialCmd.class);
        cmdList.add(DeleteMigrationSourceCredentialCmd.class);
        cmdList.add(ListImportVMTaskEventsCmd.class);
        cmdList.add(ExecuteImportVMTaskActionCmd.class);
        cmdList.add(PreflightAblestackVmImportCmd.class);
        return cmdList;
    }

    /**
     * Perform validations before attempting to unmanage a VM from CloudStack:
     * - VM must not have any associated volume snapshot
     * - VM must not have an attached ISO
     * - VM must not belong to any CKS cluster
     * @throws UnsupportedServiceException in case any of the validations above fail
     */
    void performUnmanageVMInstancePrechecks(VMInstanceVO vmVO) {
        if (hasVolumeSnapshotsPriorToUnmanageVM(vmVO)) {
            throw new UnsupportedServiceException("Cannot unmanage VM with id = " + vmVO.getUuid() +
                    " as there are volume snapshots for its volume(s). Please remove snapshots before unmanaging.");
        }

        if (hasISOAttached(vmVO)) {
            throw new UnsupportedServiceException("Cannot unmanage VM with id = " + vmVO.getUuid() +
                    " as there is an ISO attached. Please detach ISO before unmanaging.");
        }

        if (userVmManager.isVMPartOfAnyCKSCluster(vmVO)) {
            throw new UnsupportedServiceException("Cannot unmanage VM with id = " + vmVO.getUuid() +
                    " as it belongs to a CKS cluster. Please remove the VM from the CKS cluster before unmanaging.");
        }
    }

    private boolean hasVolumeSnapshotsPriorToUnmanageVM(VMInstanceVO vmVO) {
        List<VolumeVO> volumes = volumeDao.findByInstance(vmVO.getId());
        for (VolumeVO volume : volumes) {
            List<SnapshotVO> snaps = snapshotDao.listByVolumeId(volume.getId());
            if (CollectionUtils.isNotEmpty(snaps)) {
                for (SnapshotVO snap : snaps) {
                    if (snap.getState() != Snapshot.State.Destroyed && snap.getRemoved() == null) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean hasISOAttached(VMInstanceVO vmVO) {
        UserVmVO userVM = userVmDao.findById(vmVO.getId());
        if (userVM == null) {
            throw new InvalidParameterValueException("Could not find user VM with ID = " + vmVO.getUuid());
        }
        return userVM.getIsoId() != null;
    }

    /**
     * Find a suitable host within the scope of the VM to unmanage to verify the VM exists
     */
    private Long findSuitableHostId(VMInstanceVO vmVO) {
        Long hostId = vmVO.getHostId();
        if (hostId == null) {
            long zoneId = vmVO.getDataCenterId();
            List<HostVO> hosts = hostDao.listAllHostsUpByZoneAndHypervisor(zoneId, vmVO.getHypervisorType());
            for (HostVO host : hosts) {
                if (host.isInMaintenanceStates() || host.getState() != Status.Up || host.getStatus() != Status.Up) {
                    continue;
                }
                hostId = host.getId();
                break;
            }
        }

        if (hostId == null) {
            throw new CloudRuntimeException(String.format("Cannot find a host to verify if the VM [%s] exists. Thus we are unable to unmanage it.", vmVO.getUuid()));
        }
        return hostId;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_UNMANAGE, eventDescription = "unmanaging VM", async = true)
    public Pair<Boolean, String> unmanageVMInstance(long vmId, Long paramHostId, boolean isForced) {
        VMInstanceVO vmVO = vmDao.findById(vmId);
        if (vmVO == null || vmVO.getRemoved() != null) {
            throw new InvalidParameterValueException("Could not find VM to unmanage, it is either removed or not existing VM");
        } else if (vmVO.getState() != VirtualMachine.State.Running && vmVO.getState() != VirtualMachine.State.Stopped) {
            throw new InvalidParameterValueException("VM with id = " + vmVO.getUuid() + " must be running or stopped to be unmanaged");
        } else if (!UnmanagedVMsManager.isSupported(vmVO.getHypervisorType())) {
            throw new UnsupportedServiceException("Unmanage VM is currently not allowed for hypervisor " +
                    vmVO.getHypervisorType().toString());
        } else if (vmVO.getType() != VirtualMachine.Type.User) {
            throw new UnsupportedServiceException("Unmanage VM is currently allowed for guest VMs only");
        } else if (paramHostId != null &&
                (vmVO.getHypervisorType() != Hypervisor.HypervisorType.KVM || vmVO.getState() != VirtualMachine.State.Stopped)) {
            throw new UnsupportedServiceException("Param hostid is only supported for KVM hypervisor for stopped Instances.");
        } else if (!isForced && vmVO.getHypervisorType() == Hypervisor.HypervisorType.KVM
                && vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.CONFIG_DRIVE_LOCATION) != null) {
            throw new UnsupportedServiceException("Config drive is attached to Instance, use forced param true from API to unmanage it.");
        }

        if (vmVO.getType().equals(VirtualMachine.Type.User)) {
            UserVmVO userVm = userVmDao.findById(vmId);
            if (UserVmManager.SHAREDFSVM.equals(userVm.getUserVmType())) {
                throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
            }
        }

        performUnmanageVMInstancePrechecks(vmVO);

        boolean isKvmVmStopped = VirtualMachine.State.Stopped.equals(vmVO.getState()) && vmVO.getHypervisorType() == Hypervisor.HypervisorType.KVM;
        Long hostId = isKvmVmStopped ? vmVO.getLastHostId() : findSuitableHostId(vmVO);
        String instanceName = vmVO.getInstanceName();

        if (!isKvmVmStopped && !existsVMToUnmanage(instanceName, hostId)) {
            throw new CloudRuntimeException(String.format("VM %s is not found in the hypervisor", vmVO));
        }

        return userVmManager.unmanageUserVM(vmId, paramHostId);
    }

    /**
     * Verify the VM to unmanage exists on the hypervisor
     */
    private boolean existsVMToUnmanage(String instanceName, Long hostId) {
        PrepareUnmanageVMInstanceCommand command = new PrepareUnmanageVMInstanceCommand();
        command.setInstanceName(instanceName);
        Answer ans = agentManager.easySend(hostId, command);
        if (!(ans instanceof PrepareUnmanageVMInstanceAnswer)) {
            throw new CloudRuntimeException(String.format("Error communicating with host %s", hostDao.findById(hostId)));
        }
        PrepareUnmanageVMInstanceAnswer answer = (PrepareUnmanageVMInstanceAnswer) ans;
        if (!answer.getResult()) {
            logger.error("Error verifying VM {} exists on host {}: {}", instanceName::toString, () -> hostDao.findById(hostId), answer::getDetails);
        }
        return answer.getResult();
    }

    private UserVmResponse importKvmInstance(ImportVmCmd cmd) {
        final Account caller = CallContext.current().getCallingAccount();
        if (caller.getType() != Account.Type.ADMIN) {
            throw new PermissionDeniedException(String.format("Cannot perform this operation, Calling account is not root admin: %s", caller.getUuid()));
        }
        final Long zoneId = cmd.getZoneId();
        final DataCenterVO zone = dataCenterDao.findById(zoneId);
        if (zone == null) {
            throw new InvalidParameterValueException("Please specify a valid zone.");
        }
        final String hypervisorType = cmd.getHypervisor();
        if (!Hypervisor.HypervisorType.KVM.toString().equalsIgnoreCase(hypervisorType)) {
            throw new InvalidParameterValueException(String.format("VM import is currently not supported for hypervisor: %s", hypervisorType));
        }

        final ImportSource importSource = Enum.valueOf(ImportSource.class, cmd.getImportSource().toUpperCase());
        final Cluster targetCluster = validateKvmImportTargetCluster(cmd.getClusterId(), zoneId);
        final String instanceName = cmd.getName();
        if (StringUtils.isEmpty(instanceName)) {
            throw new InvalidParameterValueException(String.format("Instance name cannot be empty"));
        }
        if (cmd.getDomainId() != null && StringUtils.isEmpty(cmd.getAccountName())) {
            throw new InvalidParameterValueException("domainid parameter must be specified with account parameter");
        }
        final Account owner = accountService.getActiveAccountById(cmd.getEntityOwnerId());
        long userId = CallContext.current().getCallingUserId();
        List<UserVO> userVOs = userDao.listByAccount(owner.getAccountId());
        if (CollectionUtils.isNotEmpty(userVOs)) {
            userId = userVOs.get(0).getId();
        }
        VMTemplateVO template = getTemplateForImportInstance(cmd.getTemplateId(), Hypervisor.HypervisorType.KVM);
        final Long serviceOfferingId = cmd.getServiceOfferingId();
        if (serviceOfferingId == null) {
            throw new InvalidParameterValueException(String.format("Service offering ID cannot be null"));
        }
        final ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(serviceOfferingId);
        if (serviceOffering == null) {
            throw new InvalidParameterValueException(String.format("Service offering ID: %d cannot be found", serviceOfferingId));
        }
        accountService.checkAccess(owner, serviceOffering, zone);
        try {
            resourceLimitService.checkResourceLimit(owner, Resource.ResourceType.user_vm, 1);
        } catch (ResourceAllocationException e) {
            logger.error("VM resource allocation error for account: {}", owner, e);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM resource allocation error for account: %s. %s", owner.getUuid(), StringUtils.defaultString(e.getMessage())));
        }
        String displayName = cmd.getDisplayName();
        if (StringUtils.isEmpty(displayName)) {
            displayName = instanceName;
        }
        String hostName = cmd.getHostName();
        if (StringUtils.isEmpty(hostName)) {
            if (!NetUtils.verifyDomainNameLabel(instanceName, true)) {
                throw new InvalidParameterValueException(String.format("Please provide hostname for the VM. VM name contains unsupported characters for it to be used as hostname"));
            }
            hostName = instanceName;
        }
        if (!NetUtils.verifyDomainNameLabel(hostName, true)) {
            throw new InvalidParameterValueException("Invalid VM hostname. VM hostname can contain ASCII letters 'a' through 'z', the digits '0' through '9', "
                    + "and the hyphen ('-'), must be between 1 and 63 characters long, and can't start or end with \"-\" and can't start with digit");
        }

        final Map<String, Long> nicNetworkMap = cmd.getNicNetworkList();
        final Map<String, Network.IpAddresses> nicIpAddressMap = cmd.getNicIpAddressList();
        final Map<String, Long> dataDiskOfferingMap = cmd.getDataDiskToDiskOfferingList();
        final Map<String, String> details = cmd.getDetails();

        MigrationSourceCredential savedSource = cmd.getSourceCredentialId() == null ? null : sourceProfiles.bind(cmd, null);
        String remoteUrl = cmd.getHost();
        String diskPath = cmd.getDiskPath();
        Long hostId = cmd.getHostId();
        Long poolId = cmd.getStoragePoolId();
        Long networkId = cmd.getNetworkId();

        UnmanagedInstanceTO unmanagedInstanceTO = null;
        if (ImportSource.EXTERNAL == importSource) {
            if (StringUtils.isBlank(cmd.getUsername())) {
                throw new InvalidParameterValueException("Username need to be provided.");
            }

            HashMap<String, UnmanagedInstanceTO> instancesMap = getRemoteVmsOnKVMHost(zoneId, remoteUrl, cmd.getUsername(), cmd.getPassword(), savedSource);
            unmanagedInstanceTO = instancesMap.get(cmd.getName());
            if (unmanagedInstanceTO == null) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM with name: %s not found on remote host %s", instanceName, remoteUrl));
            }
        }

        if (ImportSource.SHARED == importSource || ImportSource.LOCAL == importSource) {
            if (StringUtils.isBlank(diskPath)) {
                throw new InvalidParameterValueException("Disk Path is required for Import from shared/local storage");
            }

            if (networkId == null) {
                throw new InvalidParameterValueException("Network is required for Import from shared/local storage");
            }

            if (poolId == null) {
                throw new InvalidParameterValueException("Storage Pool is required for Import from shared/local storage");
            }

            StoragePoolVO storagePool = primaryDataStoreDao.findById(poolId);
            if (storagePool == null || !StoragePoolStatus.Up.equals(storagePool.getStatus()) || storagePool.getDataCenterId() != zoneId) {
                throw new InvalidParameterValueException("The selected storage pool must be available in the selected zone");
            }
            boolean rbd = Storage.StoragePoolType.RBD.equals(storagePool.getPoolType());
            boolean supportedFilePool = List.of(Storage.StoragePoolType.Filesystem, Storage.StoragePoolType.SharedMountPoint,
                    Storage.StoragePoolType.NetworkFilesystem).contains(storagePool.getPoolType());
            if (storagePool.isLocal() != (ImportSource.LOCAL == importSource)
                    || !(supportedFilePool || rbd && ImportSource.SHARED == importSource)) {
                throw new InvalidParameterValueException("Select a file or Ceph RBD storage pool in the requested scope");
            }
            boolean sharedScope = ScopeType.CLUSTER.equals(storagePool.getScope()) || ScopeType.ZONE.equals(storagePool.getScope());
            if (rbd && (!sharedScope || !StringUtils.startsWith(cmd.getSourceIdentity(), "rbd:"))) {
                throw new InvalidParameterValueException("Select and verify a Ceph RBD image in a cluster or zone scoped pool");
            }

            if (ScopeType.CLUSTER.equals(storagePool.getScope()) && !Objects.equals(storagePool.getClusterId(), targetCluster.getId())) {
                throw new InvalidParameterValueException("Select a storage pool accessible to the selected KVM cluster");
            }

            if (volumeDao.findByPoolIdAndPath(poolId, diskPath) != null) {
                throw new InvalidParameterValueException("Disk image is already in use");
            }

            DiskOffering diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());

            if (rbd && (diskOffering == null || diskOffering.getState() != DiskOffering.State.Active
                    || diskOffering.isUseLocalStorage() || Boolean.TRUE.equals(diskOffering.getEncrypt()))) {
                throw new InvalidParameterValueException("Select a compute offering with an active shared, unencrypted root disk offering");
            }
            if (diskOffering != null && !storagePoolSupportsDiskOffering(storagePool, diskOffering)) {
                throw new InvalidParameterValueException(String.format("Service offering: %s storage tags are not compatible with selected storage pool: %s", serviceOffering.getUuid(), storagePool.getUuid()));
            }
        }

        if (ImportSource.LOCAL == importSource) {
            if (hostId == null) {
                throw new InvalidParameterValueException("Host is required for Import from local storage");
            }

            HostVO host = hostDao.findById(hostId);
            if (host == null || host.getType() != Host.Type.Routing || host.getStatus() != Status.Up
                    || host.getResourceState() != ResourceState.Enabled || host.getDataCenterId() != zoneId
                    || !Objects.equals(host.getClusterId(), targetCluster.getId())
                    || host.getHypervisorType() != Hypervisor.HypervisorType.KVM) {
                throw new InvalidParameterValueException("Select an available KVM host in the selected cluster");
            }

            if(storagePoolHostDao.findByPoolHost(poolId, hostId) == null) {
                throw new InvalidParameterValueException("Specified Local Storage Pool not found on Host");
            }
        }

        UserVm userVm = null;

        try {
        if (ImportSource.EXTERNAL == importSource) {
            String username = cmd.getUsername();
            String password = cmd.getPassword();
            String tmpPath = cmd.getTmpPath();
            userVm = importExternalKvmVirtualMachine(unmanagedInstanceTO, instanceName, zone, targetCluster,
                    template, displayName, hostName, caller, owner, userId,
                    serviceOffering, dataDiskOfferingMap,
                    nicNetworkMap, nicIpAddressMap, remoteUrl, username, password, tmpPath, details, savedSource);
        } else if (ImportSource.SHARED == importSource || ImportSource.LOCAL == importSource) {
            try {
                userVm = importKvmVirtualMachineFromDisk(instanceName, zone, targetCluster, template, displayName, hostName, caller, owner, userId,
                        serviceOffering, networkId, hostId, poolId, diskPath, cmd.getSourceIdentity(), details);
            } catch (InsufficientCapacityException e) {
                throw new RuntimeException(e);
            } catch (ResourceAllocationException e) {
                throw new RuntimeException(e);
            }
        }
        } catch (ResourceAllocationException e) {
            logger.error(String.format("VM resource allocation error for account: %s", owner.getUuid()), e);
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR,
                    String.format("VM resource allocation error for account: %s. %s", owner.getUuid(), StringUtils.defaultString(e.getMessage())));
        }
        if (userVm == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import Vm with name: %s ", instanceName));
        }

        CallContext.current().setEventResourceId(userVm.getId());
        CallContext.current().setEventResourceType(ApiCommandResourceType.VirtualMachine);
        return responseGenerator.createUserVmResponse(ResponseObject.ResponseView.Full, "virtualmachine", userVm).get(0);
    }

    private Cluster validateKvmImportTargetCluster(Long clusterId, long zoneId) {
        Cluster cluster = basicAccessChecks(clusterId);
        if (cluster.getDataCenterId() != zoneId || cluster.getHypervisorType() != Hypervisor.HypervisorType.KVM
                || cluster.getAllocationState() != Cluster.AllocationState.Enabled) {
            throw new InvalidParameterValueException("Select an enabled KVM cluster in the selected zone.");
        }
        return cluster;
    }

    private UserVm importExternalKvmVirtualMachine(final UnmanagedInstanceTO unmanagedInstance, final String instanceName, final DataCenter zone,
                                                   final Cluster targetCluster, final VirtualMachineTemplate template, final String displayName, final String hostName, final Account caller, final Account owner, final Long userId,
                                                   final ServiceOfferingVO serviceOffering, final Map<String, Long> dataDiskOfferingMap,
                                                   final Map<String, Long> nicNetworkMap, final Map<String, Network.IpAddresses> callerNicIpAddressMap,
                                                   final String remoteUrl, String username, String password, String tmpPath, final Map<String, String> details, MigrationSourceCredential savedSource) throws ResourceAllocationException {
        UserVm userVm = null;

        Map<String, String> allDetails = new HashMap<>(details);
        // Check disks and supplied disk offerings
        List<UnmanagedInstanceTO.Disk> unmanagedInstanceDisks = unmanagedInstance.getDisks();

        if (CollectionUtils.isEmpty(unmanagedInstanceDisks)) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("No attached disks found for the unmanaged VM: %s", instanceName));
        }

        Pair<UnmanagedInstanceTO.Disk, List<UnmanagedInstanceTO.Disk>> rootAndDataDisksPair = getRootAndDataDisks(unmanagedInstanceDisks, dataDiskOfferingMap);
        final UnmanagedInstanceTO.Disk rootDisk = rootAndDataDisksPair.first();
        final List<UnmanagedInstanceTO.Disk> dataDisks = rootAndDataDisksPair.second();
        if (rootDisk == null || StringUtils.isEmpty(rootDisk.getController())) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("VM import failed. Unable to retrieve root disk details for VM: %s ", instanceName));
        }
        allDetails.put(VmDetailConstants.ROOT_DISK_CONTROLLER, rootDisk.getController());

        DiskOfferingVO diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
        List<CheckedReservation> reservations = new ArrayList<>();
        try {
            checkVmResourceLimitsForExternalKvmVmImport(owner, serviceOffering, (VMTemplateVO) template, details, reservations);
            checkVolumeResourceLimitsForExternalKvmVmImport(owner, rootDisk, dataDisks, diskOffering, dataDiskOfferingMap, reservations);

            Map<String, Network.IpAddresses> nicIpAddressMap = getNicIpAddresses(unmanagedInstance.getNics(), callerNicIpAddressMap);
            Map<String, Long> allNicNetworkMap = getUnmanagedNicNetworkMap(unmanagedInstance.getName(), unmanagedInstance.getNics(), nicNetworkMap, nicIpAddressMap, zone, hostName, owner, Hypervisor.HypervisorType.KVM);
            if (!CollectionUtils.isEmpty(unmanagedInstance.getNics())) {
                allDetails.put(VmDetailConstants.NIC_ADAPTER, unmanagedInstance.getNics().get(0).getAdapterType());
            }
            VirtualMachine.PowerState powerState = VirtualMachine.PowerState.PowerOff;

            try {
                userVm = userVmManager.importVM(zone, null, template, null, displayName, owner,
                        null, caller, true, null, owner.getAccountId(), userId,
                        serviceOffering, null, null, hostName,
                        Hypervisor.HypervisorType.KVM, allDetails, powerState, null);
            } catch (InsufficientCapacityException ice) {
                logger.error(String.format("Failed to import vm name: %s", instanceName), ice);
                throw new ServerApiException(ApiErrorCode.INSUFFICIENT_CAPACITY_ERROR, ice.getMessage());
            }
            if (userVm == null) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import vm name: %s", instanceName));
            }
            String rootVolumeName = String.format("ROOT-%s", userVm.getId());
            DiskProfile diskProfile = volumeManager.allocateRawVolume(Volume.Type.ROOT, rootVolumeName, diskOffering, null, null, null, userVm, template, owner, null, null, false);

            DiskProfile[] dataDiskProfiles = new DiskProfile[dataDisks.size()];
            int diskSeq = 0;
            for (UnmanagedInstanceTO.Disk disk : dataDisks) {
                DiskOffering offering = diskOfferingDao.findById(dataDiskOfferingMap.get(disk.getDiskId()));
                DiskProfile dataDiskProfile = volumeManager.allocateRawVolume(Volume.Type.DATADISK, String.format("DATA-%d-%s", userVm.getId(), disk.getDiskId()), offering, null, null, null, userVm, template, owner, null, null, false);
                dataDiskProfiles[diskSeq++] = dataDiskProfile;
            }

            final VirtualMachineProfile profile = new VirtualMachineProfileImpl(userVm, template, serviceOffering, owner, null);
            ServiceOfferingVO dummyOffering = serviceOfferingDao.findById(userVm.getId(), serviceOffering.getId());
            profile.setServiceOffering(dummyOffering);
            DeploymentPlanner.ExcludeList excludeList = new DeploymentPlanner.ExcludeList();
            final DataCenterDeployment plan = new DataCenterDeployment(zone.getId(), targetCluster.getPodId(), targetCluster.getId(), null, null, null);
            DeployDestination dest = null;
            try {
                dest = deploymentPlanningManager.planDeployment(profile, plan, excludeList, null);
            } catch (Exception e) {
                logger.warn("Import failed for Vm: {} while finding deployment destination", userVm, e);
                cleanupFailedImportVM(userVm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Import failed for Vm: %s while finding deployment destination", userVm.getInstanceName()));
            }
            if (dest == null || dest.getHost() == null || !Objects.equals(dest.getHost().getClusterId(), targetCluster.getId())) {
                cleanupFailedImportVM(userVm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Import failed for VM %s: no suitable host in the selected cluster", userVm.getInstanceName()));
            }
            logger.info("Copying disks for remote KVM import of VM {} into cluster {} on host {}",
                    userVm.getDisplayName(), targetCluster.getName(), dest.getHost().getName());

            List<Pair<DiskProfile, StoragePool>> diskProfileStoragePoolList = new ArrayList<>();
            try {
                diskProfileStoragePoolList.add(importExternalDisk(rootDisk, userVm, dest, diskOffering, Volume.Type.ROOT,
                        template, null, remoteUrl, username, password, tmpPath, diskProfile, savedSource));

                long deviceId = 1L;
                diskSeq = 0;
                for (UnmanagedInstanceTO.Disk disk : dataDisks) {
                    DiskProfile dataDiskProfile = dataDiskProfiles[diskSeq++];
                    DiskOffering offering = diskOfferingDao.findById(dataDiskOfferingMap.get(disk.getDiskId()));
                    diskProfileStoragePoolList.add(importExternalDisk(disk, userVm, dest, offering, Volume.Type.DATADISK,
                            template, deviceId, remoteUrl, username, password, tmpPath, dataDiskProfile, savedSource));
                    deviceId++;
                }
            } catch (Exception e) {
                logger.error(String.format("Failed to import volumes while importing vm: %s", instanceName), e);
                cleanupFailedImportVM(userVm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import volumes while importing vm: %s. %s", instanceName, StringUtils.defaultString(e.getMessage())));
            }
            try {
                int nicIndex = 0;
                for (UnmanagedInstanceTO.Nic nic : unmanagedInstance.getNics()) {
                    Network network = networkDao.findById(allNicNetworkMap.get(nic.getNicId()));
                    Network.IpAddresses ipAddresses = nicIpAddressMap.get(nic.getNicId());
                    importNic(nic, userVm, network, ipAddresses, nicIndex, nicIndex == 0, true);
                    nicIndex++;
                }
            } catch (Exception e) {
                logger.error(String.format("Failed to import NICs while importing vm: %s", instanceName), e);
                cleanupFailedImportVM(userVm);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import NICs while importing vm: %s. %s", instanceName, StringUtils.defaultString(e.getMessage())));
            }
            publishVMUsageUpdateResourceCount(userVm, dummyOffering, template);
            return userVm;
        } finally {
            closeReservations(reservations);
        }
    }

    private UserVm importKvmVirtualMachineFromDisk(final String instanceName, final DataCenter zone, final Cluster targetCluster,
                                                   final VirtualMachineTemplate template, final String displayName, final String hostName, final Account caller, final Account owner, final Long userId,
                                                   final ServiceOfferingVO serviceOffering, final Long networkId, final Long hostId, final Long poolId, final String diskPath,
                                                   final String expectedIdentity, final Map<String, String> details) throws InsufficientCapacityException, ResourceAllocationException {

        UserVm userVm = null;

        Map<String, String> allDetails = new HashMap<>(details);

        VirtualMachine.PowerState powerState = VirtualMachine.PowerState.PowerOff;

        NetworkVO network = networkDao.findById(networkId);
        if (network == null) {
            throw new InvalidParameterValueException("Unable to find network by id " + networkId);
        }

        networkModel.checkNetworkPermissions(owner, network);

        // don't allow to use system networks
        NetworkOffering networkOffering = entityMgr.findById(NetworkOffering.class, network.getNetworkOfferingId());
        if (networkOffering.isSystemOnly()) {
            throw new InvalidParameterValueException("Network id=" + networkId + " is system only and can't be used for vm deployment");
        }

        LinkedHashMap<String, List<NicProfile>> networkNicMap = new LinkedHashMap<>();

        if ((network.getDataCenterId() != zone.getId())) {
            if (!network.isStrechedL2Network()) {
                throw new InvalidParameterValueException("Network id=" + network.getId() +
                        " doesn't belong to zone " + zone.getId());
            }
        }

        String macAddress = networkModel.getNextAvailableMacAddressInNetwork(networkId);

        String ipAddress = network.getGuestType() != Network.GuestType.L2 ? "auto" : null;

        Network.IpAddresses requestedIpPair = new Network.IpAddresses(ipAddress, null, macAddress);

        NicProfile nicProfile = new NicProfile(requestedIpPair.getIp4Address(), requestedIpPair.getIp6Address(), requestedIpPair.getMacAddress());
        nicProfile.setOrderIndex(0);

        boolean securityGroupEnabled = false;
        if (networkModel.isSecurityGroupSupportedInNetwork(network)) {
            securityGroupEnabled = true;
        }
        List<NicProfile> profiles = networkNicMap.get(network.getUuid());
        if (CollectionUtils.isEmpty(profiles)) {
            profiles = new ArrayList<>();
        }
        profiles.add(nicProfile);
        networkNicMap.put(network.getUuid(), profiles);

        List<CheckedReservation> reservations = new ArrayList<>();
        try {
            checkVmResourceLimitsForExternalKvmVmImport(owner, serviceOffering, (VMTemplateVO) template, details, reservations);
            userVm = userVmManager.importVM(zone, null, template, null, displayName, owner,
                    null, caller, true, null, owner.getAccountId(), userId,
                    serviceOffering, null, null, hostName,
                    Hypervisor.HypervisorType.KVM, allDetails, powerState, networkNicMap);
            if (userVm == null) {
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Failed to import vm name: %s", instanceName));
            }

            DiskOfferingVO diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
            List<String> resourceLimitStorageTags = resourceLimitService.getResourceLimitStorageTagsForResourceCountOperation(true, diskOffering, null);
            CheckedReservation volumeReservation = new CheckedReservation(owner, Resource.ResourceType.volume, resourceLimitStorageTags,
                    CollectionUtils.isNotEmpty(resourceLimitStorageTags) ? 1L : 0L, reservationDao, resourceLimitService);
            reservations.add(volumeReservation);

            String rootVolumeName = String.format("ROOT-%s", userVm.getId());
            DiskProfile diskProfile = volumeManager.allocateRawVolume(Volume.Type.ROOT, rootVolumeName, diskOffering, null, null, null, userVm, template, owner, null, null, false);

            final VirtualMachineProfile profile = new VirtualMachineProfileImpl(userVm, template, serviceOffering, owner, null);
            ServiceOfferingVO dummyOffering = serviceOfferingDao.findById(userVm.getId(), serviceOffering.getId());
            profile.setServiceOffering(dummyOffering);
            DeploymentPlanner.ExcludeList excludeList = new DeploymentPlanner.ExcludeList();
            final DataCenterDeployment plan = new DataCenterDeployment(zone.getId(), targetCluster.getPodId(), targetCluster.getId(), hostId, poolId, null);
            DeployDestination dest = null;
            try {
                dest = deploymentPlanningManager.planDeployment(profile, plan, excludeList, null);
            } catch (Exception e) {
                logger.warn("Import failed for Vm: {} while finding deployment destination", userVm, e);
                throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, String.format("Import failed for Vm: %s while finding deployment destination", userVm.getInstanceName()));
            }
            if (dest == null || dest.getHost() == null || !Objects.equals(dest.getHost().getClusterId(), targetCluster.getId())
                    || (hostId != null && dest.getHost().getId() != hostId)) {
                throw new CloudRuntimeException("No eligible host in the selected KVM cluster for the image source");
            }

            StoragePool storagePool = dest.getStorageForDisks().get(volumeDao.findById(diskProfile.getVolumeId()));
            if (storagePool == null || storagePool.getId() != poolId) {
                throw new CloudRuntimeException("The deployment planner did not select the requested pool");
            }

            if (Storage.StoragePoolType.RBD.equals(storagePool.getPoolType())
                    && storagePoolHostDao.findByPoolHost(poolId, dest.getHost().getId()) == null) {
                throw new InvalidParameterValueException("The selected KVM cluster cannot access this Ceph RBD pool");
            }
            CheckVolumeAnswer initial = inspectKvmImportDisk(dest.getHost().getId(), storagePool, diskPath);
            String sourcePath = StringUtils.defaultIfBlank(initial.getSourcePath(), diskPath);
            String rbdSourceKey = initial.getVolumeDetails() == null ? null :
                    initial.getVolumeDetails().get(VolumeOnStorageTO.Detail.RBD_SOURCE_KEY);
            GlobalLock sourceLock = getKvmImageSourceLock(storagePool, sourcePath);
            boolean acquired = false;
            try {
                if (!(acquired = sourceLock.lock(30))) {
                    throw new CloudRuntimeException("Image source is busy. Retry after the current operation completes.");
                }
                try (VolumeImportSourceLock.RbdLock ignored = VolumeImportSourceLock.acquireRbd(rbdSourceKey)) {
                    if (volumeDao.findByPoolIdAndPath(poolId, sourcePath) != null) {
                        throw new InvalidParameterValueException("Disk image is already in use");
                    }
                    CheckVolumeAnswer checked = inspectKvmImportDisk(dest.getHost().getId(), storagePool, sourcePath);
                    Storage.ImageFormat format = verifyKvmImportDisk(initial, checked, expectedIdentity);
                    if (Storage.StoragePoolType.RBD.equals(storagePool.getPoolType())) {
                        volumeImportService.validateRbdImportSource(poolId, sourcePath, rbdSourceKey);
                    }
                    diskProfile.setSize(checked.getSize());
                    CheckedReservation primaryStorageReservation = new CheckedReservation(owner, Resource.ResourceType.primary_storage, resourceLimitStorageTags,
                            CollectionUtils.isNotEmpty(resourceLimitStorageTags) ? diskProfile.getSize() : 0L, reservationDao, resourceLimitService);
                    reservations.add(primaryStorageReservation);

                    DiskProfile imported = volumeManager.updateImportedVolume(Volume.Type.ROOT, diskOffering, userVm, template, 0L,
                            storagePool.getId(), storagePool.getPoolType(), sourcePath, null, diskProfile);
                    VolumeVO rootVolume = volumeDao.findById(imported.getVolumeId());
                    rootVolume.setFormat(format);
                    if (!volumeDao.update(rootVolume.getId(), rootVolume)) {
                        throw new CloudRuntimeException("Failed to record the inspected root disk format");
                    }
                    if (rbdSourceKey != null) {
                        volumeImportService.recordRbdImportSource(rootVolume.getId(), rbdSourceKey);
                    }
                }
            } finally {
                if (acquired) {
                    sourceLock.unlock();
                }
                sourceLock.releaseRef();
            }

            if (networkOrchestrationService.importNic(macAddress, 0, network, true, userVm, requestedIpPair, zone, true) == null) {
                throw new CloudRuntimeException("Unable to register the instance network interface");
            }
            publishVMUsageUpdateResourceCount(userVm, dummyOffering, template);
            return userVm;
        } catch (RuntimeException | ResourceAllocationException | InsufficientCapacityException e) {
            cleanupFailedImportVM(userVm);
            throw e;
        } finally {
            closeReservations(reservations);
        }
    }

    protected GlobalLock getKvmImageSourceLock(StoragePool pool, String path) {
        return VolumeImportSourceLock.get(pool, path);
    }

    private CheckVolumeAnswer inspectKvmImportDisk(long hostId, StoragePool pool, String path) {
        CheckVolumeCommand command = new CheckVolumeCommand();
        command.setSrcFile(path);
        command.setStorageFilerTO(new StorageFilerTO(pool));
        Answer answer = agentManager.easySend(hostId, command);
        if (!(answer instanceof CheckVolumeAnswer) || !answer.getResult()) {
            throw new InvalidParameterValueException(answer == null || StringUtils.isBlank(answer.getDetails())
                    ? "Disk not found or is invalid" : answer.getDetails());
        }
        CheckVolumeAnswer inspection = (CheckVolumeAnswer) answer;
        Map<VolumeOnStorageTO.Detail, String> details = inspection.getVolumeDetails();
        if (Storage.StoragePoolType.RBD.equals(pool.getPoolType())) {
            if (details == null || !StringUtils.startsWith(details.get(VolumeOnStorageTO.Detail.SOURCE_IDENTITY), "rbd:")
                    || StringUtils.isBlank(details.get(VolumeOnStorageTO.Detail.RBD_SOURCE_KEY))) {
                throw new InvalidParameterValueException("Unable to verify the Ceph RBD source identity");
            }
            if (StringUtils.isNotBlank(details.get(VolumeOnStorageTO.Detail.BACKING_FILE))) {
                throw new InvalidParameterValueException("RBD images with a parent snapshot cannot be adopted as root disks");
            }
        }
        checkVolume(details);
        return inspection;
    }

    protected Storage.ImageFormat verifyKvmImportDisk(CheckVolumeAnswer initial, CheckVolumeAnswer current, String expectedIdentity) {
        Map<VolumeOnStorageTO.Detail, String> details = current.getVolumeDetails();
        if (details == null || current.getSize() <= 0) {
            throw new InvalidParameterValueException("The image format and size could not be verified");
        }
        Map<VolumeOnStorageTO.Detail, String> initialDetails = initial.getVolumeDetails();
        String identity = details.get(VolumeOnStorageTO.Detail.SOURCE_IDENTITY);
        String format = details.get(VolumeOnStorageTO.Detail.FILE_FORMAT);
        if (initialDetails == null || initial.getSize() != current.getSize()
                || !java.util.Objects.equals(initial.getSourcePath(), current.getSourcePath())
                || !StringUtils.equals(initialDetails.get(VolumeOnStorageTO.Detail.FILE_FORMAT), format)
                || !StringUtils.equals(initialDetails.get(VolumeOnStorageTO.Detail.SOURCE_IDENTITY), identity)
                || !StringUtils.equals(initialDetails.get(VolumeOnStorageTO.Detail.RBD_SOURCE_KEY), details.get(VolumeOnStorageTO.Detail.RBD_SOURCE_KEY))
                || (StringUtils.isNotBlank(expectedIdentity) && !StringUtils.equals(expectedIdentity, identity))) {
            throw new InvalidParameterValueException("The image source changed after inspection. Refresh and retry.");
        }
        if ("raw".equalsIgnoreCase(format)) {
            return Storage.ImageFormat.RAW;
        }
        if ("qcow2".equalsIgnoreCase(format)) {
            return Storage.ImageFormat.QCOW2;
        }
        throw new InvalidParameterValueException("The source file must be a QCOW2 or RAW image");
    }

    protected void checkVolumeResourceLimitsForExternalKvmVmImport(Account owner, UnmanagedInstanceTO.Disk rootDisk,
                                                                   List<UnmanagedInstanceTO.Disk> dataDisks, DiskOfferingVO rootDiskOffering,
                                                                   Map<String, Long> dataDiskOfferingMap, List<CheckedReservation> reservations) throws ResourceAllocationException {
        if (rootDisk.getCapacity() == null || rootDisk.getCapacity() == 0) {
            throw new InvalidParameterValueException(String.format("Root disk ID: %s size is invalid", rootDisk.getDiskId()));
        }
        addVolumeReservations(owner, rootDisk.getCapacity(), rootDiskOffering, reservations);

        if (CollectionUtils.isEmpty(dataDisks)) {
            return;
        }
        for (UnmanagedInstanceTO.Disk disk : dataDisks) {
            if (disk.getCapacity() == null || disk.getCapacity() == 0) {
                throw new InvalidParameterValueException(String.format("Data disk ID: %s size is invalid", disk.getDiskId()));
            }
            DiskOffering offering = diskOfferingDao.findById(dataDiskOfferingMap.get(disk.getDiskId()));
            addVolumeReservations(owner, disk.getCapacity(), offering, reservations);
        }
    }

    protected void checkVmResourceLimitsForExternalKvmVmImport(Account owner, ServiceOfferingVO serviceOffering, VMTemplateVO template, Map<String, String> details, List<CheckedReservation> reservations) throws ResourceAllocationException {
        // When importing an external VM, the amount of CPUs and memory is always obtained from the compute offering,
        // unlike the unmanaged instance import that obtains it from the hypervisor unless the VM is powered off and the offering is fixed
        Integer cpu = serviceOffering.getCpu();
        Integer memory = serviceOffering.getRamSize();

        if (serviceOffering.isDynamic()) {
            cpu = getDetailAsInteger(VmDetailConstants.CPU_NUMBER, details);
            memory = getDetailAsInteger(VmDetailConstants.MEMORY, details);
        }

        List<String> resourceLimitHostTags = resourceLimitService.getResourceLimitHostTags(serviceOffering, template);

        CheckedReservation vmReservation = new CheckedReservation(owner, Resource.ResourceType.user_vm, resourceLimitHostTags, 1L, reservationDao, resourceLimitService);
        reservations.add(vmReservation);

        CheckedReservation cpuReservation = new CheckedReservation(owner, Resource.ResourceType.cpu, resourceLimitHostTags, cpu.longValue(), reservationDao, resourceLimitService);
        reservations.add(cpuReservation);

        CheckedReservation memReservation = new CheckedReservation(owner, Resource.ResourceType.memory, resourceLimitHostTags, memory.longValue(), reservationDao, resourceLimitService);
        reservations.add(memReservation);
    }

    protected void addVolumeReservations(Account owner, Long size, DiskOffering diskOffering, List<CheckedReservation> reservations) throws ResourceAllocationException {
        List<String> resourceLimitStorageTags = resourceLimitService.getResourceLimitStorageTagsForResourceCountOperation(true, diskOffering);

        CheckedReservation volumeReservation = new CheckedReservation(owner, Resource.ResourceType.volume, resourceLimitStorageTags, 1L, reservationDao, resourceLimitService);
        reservations.add(volumeReservation);

        CheckedReservation primaryStorageReservation = new CheckedReservation(owner, Resource.ResourceType.primary_storage, resourceLimitStorageTags, size, reservationDao, resourceLimitService);
        reservations.add(primaryStorageReservation);
    }

    protected void closeReservations(List<CheckedReservation> reservations) {
        for (CheckedReservation reservation : reservations) {
            try {
                reservation.close();
            } catch (Exception e) {
                logger.warn("Failed to close resource reservation cleanly", e);
            }
        }
        reservations.clear();
    }

    protected Integer getDetailAsInteger(String key, Map<String, String> details) {
        String detail = details.get(key);
        if (detail == null) {
            throw new InvalidParameterValueException(String.format("Detail '%s' must be provided.", key));
        }
        try {
            return Integer.valueOf(detail);
        } catch (NumberFormatException e) {
            throw new InvalidParameterValueException(String.format("Please provide a valid integer value for detail '%s'.", key));
        }
    }

    private void checkVolume(Map<VolumeOnStorageTO.Detail, String> volumeDetails) {
        if (MapUtils.isEmpty(volumeDetails)) {
            return;
        }

        if (volumeDetails.containsKey(VolumeOnStorageTO.Detail.IS_LOCKED)) {
            String isLocked = volumeDetails.get(VolumeOnStorageTO.Detail.IS_LOCKED);
            if (Boolean.parseBoolean(isLocked)) {
                logFailureAndThrowException("Locked volume cannot be imported or unmanaged.");
            }
        }
        if (volumeDetails.containsKey(VolumeOnStorageTO.Detail.IS_ENCRYPTED)) {
            String isEncrypted = volumeDetails.get(VolumeOnStorageTO.Detail.IS_ENCRYPTED);
            if (Boolean.parseBoolean(isEncrypted)) {
                logFailureAndThrowException("Encrypted volume cannot be imported or unmanaged.");
            }
        }
        if (volumeDetails.containsKey(VolumeOnStorageTO.Detail.BACKING_FILE)) {
            String backingFile = volumeDetails.get(VolumeOnStorageTO.Detail.BACKING_FILE);
            if (StringUtils.isNotBlank(backingFile) && !AllowImportVolumeWithBackingFile.value()) {
                logFailureAndThrowException("Volume with backing file cannot be imported or unmanaged.");
            }
        }
    }

    private NetworkVO getDefaultNetwork(DataCenter zone, Account owner, boolean selectAny) throws InsufficientCapacityException, ResourceAllocationException {
        NetworkVO defaultNetwork = null;

        // if no network is passed in
        // Check if default virtual network offering has
        // Availability=Required. If it's true, search for corresponding
        // network
        // * if network is found, use it. If more than 1 virtual network is
        // found, throw an error
        // * if network is not found, create a new one and use it

        List<NetworkOfferingVO> requiredOfferings = networkOfferingDao.listByAvailability(NetworkOffering.Availability.Required, false);
        if (requiredOfferings.size() < 1) {
            throw new InvalidParameterValueException("Unable to find network offering with availability=" + NetworkOffering.Availability.Required
                    + " to automatically create the network as a part of vm creation");
        }

        if (requiredOfferings.get(0).getState() == NetworkOffering.State.Enabled) {
            // get Virtual networks
            List<? extends Network> virtualNetworks = networkModel.listNetworksForAccount(owner.getId(), zone.getId(), Network.GuestType.Isolated);
            if (virtualNetworks == null) {
                throw new InvalidParameterValueException("No (virtual) networks are found for account " + owner);
            }
            if (virtualNetworks.isEmpty()) {
                defaultNetwork = createDefaultNetworkForAccount(zone, owner, requiredOfferings);
            } else if (virtualNetworks.size() > 1 && !selectAny) {
                throw new InvalidParameterValueException("More than 1 default Isolated networks are found for account " + owner + "; please specify networkIds");
            } else {
                defaultNetwork = networkDao.findById(virtualNetworks.get(0).getId());
            }
        } else {
            throw new InvalidParameterValueException("Required network offering id=" + requiredOfferings.get(0).getId() + " is not in " + NetworkOffering.State.Enabled);
        }

        return defaultNetwork;
    }

    private NetworkVO createDefaultNetworkForAccount(DataCenter zone, Account owner, List<NetworkOfferingVO> requiredOfferings)
            throws InsufficientCapacityException, ResourceAllocationException {
        NetworkVO defaultNetwork = null;
        long physicalNetworkId = networkModel.findPhysicalNetworkId(zone.getId(), requiredOfferings.get(0).getTags(), requiredOfferings.get(0).getTrafficType());
        // Validate physical network
        PhysicalNetwork physicalNetwork = physicalNetworkDao.findById(physicalNetworkId);
        if (physicalNetwork == null) {
            throw new InvalidParameterValueException("Unable to find physical network with id: " + physicalNetworkId + " and tag: "
                    + requiredOfferings.get(0).getTags());
        }
        logger.debug("Creating network for account {} from the network offering {} as a part of deployVM process", owner, requiredOfferings.get(0));
        Network newNetwork = networkMgr.createGuestNetwork(requiredOfferings.get(0).getId(), owner.getAccountName() + "-network", owner.getAccountName() + "-network",
                null, null, null, false, null, owner, null, physicalNetwork, zone.getId(), ControlledEntity.ACLType.Account, null, null, null, null, true, null, null,
                null, null, null, null, null, null, null, null, null);
        if (newNetwork != null) {
            defaultNetwork = networkDao.findById(newNetwork.getId());
        }
        return defaultNetwork;
    }

    public ListResponse<UnmanagedInstanceResponse> listVmsForImport(ListVmsForImportCmd cmd) {
        final Account caller = CallContext.current().getCallingAccount();
        if (caller.getType() != Account.Type.ADMIN) {
            throw new PermissionDeniedException(String.format("Cannot perform this operation, Calling account is not root admin: %s", caller.getUuid()));
        }
        final Long zoneId = cmd.getZoneId();
        final DataCenterVO zone = dataCenterDao.findById(zoneId);
        if (zone == null) {
            throw new InvalidParameterValueException("Please specify a valid zone.");
        }
        if (cmd.getSourceCredentialId() != null) sourceProfiles.bind(cmd, null);
        final String hypervisorType = cmd.getHypervisor();
        if (isVmwareImportSource(cmd.getSourceProvider(), hypervisorType)) {
            return listVmwareVmsForImport(cmd, zone);
        }
        if (isNutanixImportSource(cmd.getSourceProvider(), hypervisorType)) {
            return listNutanixVmsForImport(cmd);
        }
        if (!Hypervisor.HypervisorType.KVM.toString().equalsIgnoreCase(hypervisorType)) {
            throw new InvalidParameterValueException(String.format("VM Import is currently not supported for hypervisor: %s", hypervisorType));
        }
        if (StringUtils.isBlank(cmd.getHost())) {
            throw new InvalidParameterValueException("host is required for KVM VM import inventory");
        }

        String keyword = cmd.getKeyword();
        if (StringUtils.isNotEmpty(keyword)) {
            keyword = keyword.toLowerCase();
        }

        List<UnmanagedInstanceResponse> responses = new ArrayList<>();
        HashMap<String, UnmanagedInstanceTO> vmMap = getRemoteVmsOnKVMHost(zoneId, cmd.getHost(), cmd.getUsername(), cmd.getPassword(), cmd.getBoundSourceCredential());
        for (String key : vmMap.keySet()) {
            UnmanagedInstanceTO instance = vmMap.get(key);
            if (StringUtils.isNotEmpty(keyword) &&
                    !instance.getName().toLowerCase().contains(keyword)) {
                continue;
            }
            responses.add(responseGenerator.createUnmanagedInstanceResponse(instance, null, null));
        }
        ListResponse<UnmanagedInstanceResponse> listResponses = new ListResponse<>();
        listResponses.setResponses(responses, responses.size());
        return listResponses;
    }

    private ListResponse<UnmanagedInstanceResponse> listVmwareVmsForImport(ListVmsForImportCmd cmd, DataCenter zone) {
        VmwareSourceConnection sourceConnection = resolveVmwareSourceConnection(cmd);
        HostVO inventoryHost = selectAblestackV2KInventoryHost(cmd.getClusterId(), zone.getId());
        String keyword = StringUtils.lowerCase(StringUtils.trimToNull(cmd.getKeyword()));
        AblestackV2KListVmwareVmsAnswer listAnswer = listVmwareVmsWithAblestackV2K(inventoryHost, sourceConnection, cmd.getInstanceName(),
                keyword, cmd.getStartIndex(), cmd.getPageSizeVal());
        List<UnmanagedInstanceTO> instances = ObjectUtils.defaultIfNull(listAnswer.getUnmanagedInstances(), Collections.emptyList());
        List<UnmanagedInstanceResponse> responses = new ArrayList<>();
        for (UnmanagedInstanceTO instance : instances) {
            if (StringUtils.isNotBlank(keyword) && !StringUtils.containsIgnoreCase(instance.getName(), keyword) &&
                    !StringUtils.containsIgnoreCase(instance.getPath(), keyword)) {
                continue;
            }
            responses.add(responseGenerator.createUnmanagedInstanceResponse(instance, null, null));
        }
        ListResponse<UnmanagedInstanceResponse> listResponses = new ListResponse<>();
        listResponses.setResponses(responses, ObjectUtils.defaultIfNull(listAnswer.getCount(), responses.size()));
        return listResponses;
    }

    private VmwareSourceConnection resolveVmwareSourceConnection(ListVmsForImportCmd cmd) {
        Long existingVcenterId = cmd.getExistingVcenterId();
        String vcenter = StringUtils.defaultIfBlank(cmd.getVcenter(), cmd.getHost());
        String datacenterName = cmd.getDatacenterName();
        String username = cmd.getUsername();
        String password = cmd.getPassword();
        if (existingVcenterId != null) {
            VmwareDatacenterVO existingDC = vmwareDatacenterDao.findById(existingVcenterId);
            if (existingDC == null) {
                throw new InvalidParameterValueException(String.format("Cannot find any existing VMware DC with ID %s", existingVcenterId));
            }
            vcenter = existingDC.getVcenterHost();
            datacenterName = existingDC.getVmwareDatacenterName();
            username = existingDC.getUser();
            password = existingDC.getPassword();
        }
        if ((StringUtils.isAnyBlank(vcenter, username, password) || (cmd.getBoundSourceCredential() == null && StringUtils.isBlank(datacenterName)))) {
            throw new InvalidParameterValueException("vCenter, datacenter, username and password are required for VMware v2k source inventory");
        }
        return new VmwareSourceConnection(vcenter, datacenterName, username, password, cmd.getBoundSourceCredential());
    }

    private HostVO selectAblestackV2KInventoryHost(Long clusterId, long zoneId) {
        if (clusterId != null) {
            Cluster cluster = basicAccessChecks(clusterId);
            if (!cluster.getAllocationState().equals(Cluster.AllocationState.Enabled)) {
                throw new InvalidParameterValueException(String.format("Cluster [%s] is not enabled.", cluster));
            }
            return selectKVMHostForConversionInCluster(cluster, null, false);
        }
        List<HostVO> hosts = resourceManager.listAllUpAndEnabledHostsInOneZoneByHypervisor(Hypervisor.HypervisorType.KVM, zoneId);
        if (CollectionUtils.isEmpty(hosts)) {
            throw new CloudRuntimeException("No KVM hosts available to list VMware source VMs with ablestack-v2k");
        }
        return hosts.get(0);
    }

    private List<UnmanagedInstanceTO> listVmwareVmsWithAblestackV2K(HostVO inventoryHost, VmwareSourceConnection sourceConnection, String instanceName) {
        AblestackV2KListVmwareVmsAnswer listAnswer = listVmwareVmsWithAblestackV2K(inventoryHost, sourceConnection, instanceName, null, null, null);
        return ObjectUtils.defaultIfNull(listAnswer.getUnmanagedInstances(), Collections.emptyList());
    }

    private AblestackV2KListVmwareVmsAnswer listVmwareVmsWithAblestackV2K(HostVO inventoryHost, VmwareSourceConnection sourceConnection,
                                                                          String instanceName, String keyword, Long startIndex, Long pageSize) {
        AblestackV2KListVmwareVmsCommand command = new AblestackV2KListVmwareVmsCommand(sourceConnection.vcenter, sourceConnection.datacenterName,
                sourceConnection.username, sourceConnection.password, instanceName, keyword, startIndex, pageSize);
        if (sourceConnection.credential != null) command.setSourceTrust(!sourceConnection.credential.isInsecure(), sourceConnection.credential.getTrust());
        command.setWait(300);
        Answer answer = agentManager.easySend(inventoryHost.getId(), command);
        if (!(answer instanceof AblestackV2KListVmwareVmsAnswer) || !answer.getResult()) {
            throw new CloudRuntimeException(String.format("Failed to list VMware source VMs on host %s: %s",
                    inventoryHost.getName(), answer != null ? answer.getDetails() : "no answer"));
        }
        return (AblestackV2KListVmwareVmsAnswer) answer;
    }

    private ListResponse<UnmanagedInstanceResponse> listNutanixVmsForImport(ListVmsForImportCmd cmd) {
        if (StringUtils.isBlank(cmd.getHost())) {
            throw new InvalidParameterValueException("host is required for Nutanix VM import inventory");
        }
        NutanixSourceAdapter.NutanixVmInventory inventory = sourceAdapter(cmd.getBoundSourceCredential()).listVms(cmd.getHost(),
                cmd.getUsername(), cmd.getPassword(), cmd.getSourceApi(), cmd.isInsecure());
        String keyword = StringUtils.lowerCase(StringUtils.trimToNull(cmd.getKeyword()));
        List<UnmanagedInstanceResponse> responses = new ArrayList<>();
        for (UnmanagedInstanceTO instance : inventory.getInstances()) {
            if (StringUtils.isNotBlank(keyword) && !StringUtils.containsIgnoreCase(instance.getName(), keyword) &&
                    !StringUtils.containsIgnoreCase(instance.getInternalCSName(), keyword)) {
                continue;
            }
            responses.add(responseGenerator.createUnmanagedInstanceResponse(instance, null, null));
        }
        ListResponse<UnmanagedInstanceResponse> listResponses = new ListResponse<>();
        listResponses.setResponses(responses, responses.size());
        return listResponses;
    }

    private boolean isVmwareImportSource(String sourceProvider, String hypervisorType) {
        return StringUtils.equalsIgnoreCase(sourceProvider, ImportVmTask.SourceProvider.VMware.getValue()) ||
                StringUtils.equalsIgnoreCase(hypervisorType, Hypervisor.HypervisorType.VMware.toString());
    }

    private boolean isNutanixImportSource(String sourceProvider, String hypervisorType) {
        return StringUtils.equalsIgnoreCase(sourceProvider, ImportVmTask.SourceProvider.Nutanix.getValue()) ||
                StringUtils.equalsIgnoreCase(hypervisorType, "NUTANIX") ||
                StringUtils.equalsIgnoreCase(hypervisorType, "AHV");
    }

    private static class VmwareSourceConnection {
        private final String vcenter;
        private final String datacenterName;
        private final String username;
        private final String password;

        private final MigrationSourceCredential credential;

        private VmwareSourceConnection(String vcenter, String datacenterName, String username, String password, MigrationSourceCredential credential) {
            this.credential = credential;
            this.vcenter = vcenter;
            this.datacenterName = datacenterName;
            this.username = username;
            this.password = password;
        }
    }

    @Override
    public AblestackVmImportPreflightResponse preflightAblestackVmImport(PreflightAblestackVmImportCmd cmd) {
        final Account caller = CallContext.current().getCallingAccount();
        if (caller.getType() != Account.Type.ADMIN) {
            throw new PermissionDeniedException(String.format("Cannot perform this operation, Calling account is not root admin: %s",
                    caller.getUuid()));
        }
        DataCenterVO zone = dataCenterDao.findById(cmd.getZoneId());
        if (zone == null) {
            throw new InvalidParameterValueException("Please specify a valid zone.");
        }
        if (!StringUtils.equalsIgnoreCase(cmd.getSourceProvider(), ImportVmTask.SourceProvider.Nutanix.getValue())) {
            throw new InvalidParameterValueException("preflightAblestackVmImport currently supports sourceprovider=nutanix");
        }

        if (cmd.getSourceCredentialId() != null) {
            sourceProfiles.bind(cmd, null);
        } else if (StringUtils.isBlank(cmd.getHost()) || StringUtils.isBlank(cmd.getUsername()) || StringUtils.isEmpty(cmd.getPassword())) {
            throw new InvalidParameterValueException("Specify a saved Nutanix credential or the source host, username and password.");
        }

        AblestackVmImportPreflightResponse response = new AblestackVmImportPreflightResponse();
        response.setObjectName("ablestackvmimportpreflight");
        response.setMigrationTool(StringUtils.defaultIfBlank(cmd.getMigrationTool(), ImportVmTask.MigrationTool.AblestackN2K.getValue()));
        response.setSourceProvider(ImportVmTask.SourceProvider.Nutanix.getValue());
        response.setTargetProvider(ImportVmTask.TargetProvider.Cloud.getValue());

        try {
            NutanixSourceAdapter.NutanixVmInventory inventory = sourceAdapter(cmd.getBoundSourceCredential()).listVms(cmd.getHost(),
                    cmd.getUsername(), cmd.getPassword(), cmd.getSourceApi(), cmd.isInsecure());
            UnmanagedInstanceTO matchedInstance = findNutanixSourceVm(inventory.getInstances(), cmd.getSourceVmName());
            response.setSourceApi(inventory.getSourceApi());
            response.setSourceVmCount(inventory.getInstances().size());
            response.setSourceVmName(matchedInstance != null ? matchedInstance.getName() : null);

            Map<String, String> details = new LinkedHashMap<>();
            details.put("zone", zone.getUuid());
            details.put("sourceApi", inventory.getSourceApi());
            details.put("sourceVmMatched", String.valueOf(matchedInstance != null || StringUtils.isBlank(cmd.getSourceVmName())));
            preflightAblestackN2KTarget(cmd, details, response);
            response.setSuccess(true);
            response.setMessage("Nutanix source inventory and n2k Cloud target preflight passed");
            response.setDetails(gson.toJson(details));
        } catch (RuntimeException e) {
            response.setSuccess(false);
            response.setMessage(StringUtils.defaultIfBlank(e.getMessage(), "Nutanix n2k preflight failed"));
        }
        return response;
    }

    private UnmanagedInstanceTO findNutanixSourceVm(List<UnmanagedInstanceTO> instances, String sourceVmName) {
        if (StringUtils.isBlank(sourceVmName)) {
            return null;
        }
        for (UnmanagedInstanceTO instance : instances) {
            if (StringUtils.equalsIgnoreCase(instance.getName(), sourceVmName) ||
                    StringUtils.equalsIgnoreCase(instance.getInternalCSName(), sourceVmName)) {
                return instance;
            }
        }
        throw new CloudRuntimeException(String.format("Unable to find Nutanix source VM %s", sourceVmName));
    }

    private void preflightAblestackN2KTarget(PreflightAblestackVmImportCmd cmd, Map<String, String> details,
                                             AblestackVmImportPreflightResponse response) {
        if (cmd.getClusterId() != null) {
            Cluster cluster = basicAccessChecks(cmd.getClusterId());
            details.put("cluster", cluster.getUuid());
            HostVO convertHost = selectKVMHostForConversionInCluster(cluster, cmd.getConvertInstanceHostId(), false);
            details.put("convertHost", convertHost.getUuid());
        }
        if (cmd.getTargetStoragePoolId() == null) {
            response.setTargetStorage("auto");
            response.setTargetFormat("auto");
            return;
        }
        StoragePoolVO targetStoragePool = primaryDataStoreDao.findById(cmd.getTargetStoragePoolId());
        if (targetStoragePool == null) {
            throw new InvalidParameterValueException(String.format("Unable to find target storage pool with ID %s",
                    cmd.getTargetStoragePoolId()));
        }
        Pair<String, String> targetPlan = resolveAblestackN2KTargetStorage(targetStoragePool);
        response.setTargetStorage(targetPlan.first());
        response.setTargetFormat(targetPlan.second());
        details.put("targetStoragePool", targetStoragePool.getUuid());
        details.put("targetStoragePoolType", targetStoragePool.getPoolType().name());
    }

    private Pair<String, String> resolveAblestackN2KTargetStorage(StoragePoolVO targetStoragePool) {
        Storage.StoragePoolType poolType = targetStoragePool.getPoolType();
        if (Storage.StoragePoolType.RBD.equals(poolType)) {
            return new Pair<>("rbd", "raw");
        }
        if (Storage.StoragePoolType.SharedMountPoint.equals(poolType) ||
                Storage.StoragePoolType.Filesystem.equals(poolType) ||
                Storage.StoragePoolType.NetworkFilesystem.equals(poolType)) {
            return new Pair<>("file", "qcow2");
        }
        throw new CloudRuntimeException(String.format("Primary storage pool type %s is not supported for n2k Cloud preflight. " +
                "Select RBD or file-backed primary storage.", poolType));
    }

    private HashMap<String, UnmanagedInstanceTO> getRemoteVmsOnKVMHost(long zoneId, String remoteHostUrl, String username,
            String password, MigrationSourceCredential savedSource) {
        //ToDo: add option to list one Vm by name
        List<HostVO> hosts = resourceManager.listAllUpAndEnabledHostsInOneZoneByHypervisor(Hypervisor.HypervisorType.KVM, zoneId);
        if (hosts.size() < 1) {
            throw new CloudRuntimeException("No hosts available to list VMs on remote host " + remoteHostUrl);
        }
        HostVO host = hosts.get(0);
        GetRemoteVmsCommand getRemoteVmsCommand = new GetRemoteVmsCommand(remoteHostUrl, username, password);
        if (savedSource != null) {
            getRemoteVmsCommand.setSourceTrust(savedSource.getSshPort(), savedSource.getTrust());
            getRemoteVmsCommand.setWait(30);
        }
        Answer answer = agentManager.easySend(host.getId(), getRemoteVmsCommand);
        if (!(answer instanceof GetRemoteVmsAnswer)) {
            throw new CloudRuntimeException("Failed to list remote KVM VMs: " + (answer == null ? "no agent response" : answer.getDetails()));
        }
        GetRemoteVmsAnswer getRemoteVmsAnswer = (GetRemoteVmsAnswer) answer;
        return getRemoteVmsAnswer.getUnmanagedInstances();
    }

    private void startVmwareToKvmConversionWithAblestackV2K(DataCenter zone, Cluster destinationCluster,
                                                            String sourceVMName, String displayName, String hostName,
                                                            Account owner, long userId,
                                                            ServiceOfferingVO serviceOffering,
                                                            Map<String, Long> nicNetworkMap,
                                                            Map<String, Network.IpAddresses> nicIpAddressMap,
                                                            Map<String, String> serviceOfferingDetails,
                                                            ImportUnmanagedInstanceForAblestackV2KCmd cmd,
                                                            boolean forced) {
        String guestMode = validateV2KGuestConfigurationMode(cmd, null);
        Long existingVcenterId = cmd.getExistingVcenterId();
        String vcenter = cmd.getVcenter();
        String datacenterName = cmd.getDatacenterName();
        String username = cmd.getUsername();
        String password = cmd.getPassword();
        String clusterName = cmd.getClusterName();
        String sourceHostName = cmd.getHostIp();
        Long convertInstanceHostId = cmd.getConvertInstanceHostId();
        Long convertStoragePoolId = cmd.getConvertStoragePoolId();

        if ((existingVcenterId == null && vcenter == null) || (existingVcenterId != null && vcenter != null)) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    "Please provide an existing vCenter ID or a vCenter IP/Name, parameters are mutually exclusive");
        }
        if (existingVcenterId == null && StringUtils.isAnyBlank(vcenter, datacenterName, username, password)) {
            throw new ServerApiException(ApiErrorCode.PARAM_ERROR,
                    "Please set all the information for a vCenter IP/Name, datacenter, username and password");
        }

        if (existingVcenterId != null) {
            VmwareDatacenterVO existingDC = vmwareDatacenterDao.findById(existingVcenterId);
            if (existingDC == null) {
                String err = String.format("Cannot find any existing VMware DC with ID %s", existingVcenterId);
                logger.error(err);
                throw new CloudRuntimeException(err);
            }
            vcenter = existingDC.getVcenterHost();
            datacenterName = existingDC.getVmwareDatacenterName();
            username = existingDC.getUser();
            password = existingDC.getPassword();
        }

        UnmanagedInstanceTO sourceVMwareInstance = null;
        ImportVmTask importVMTask = null;
        try {
            HostVO convertHost = selectKVMHostForConversionInCluster(destinationCluster, convertInstanceHostId, false);
            HostVO importHost = convertHost;
            logger.debug("The host {} is selected to execute the ablestack-v2k conversion of the instance {} from VMware to KVM",
                    convertHost, sourceVMName);

            StoragePoolVO targetStoragePool = selectAblestackV2KTargetStoragePool(
                    destinationCluster, convertHost, importHost, serviceOffering, convertStoragePoolId);
            DataStoreTO targetStorageLocation = getPrimaryStorageLocationTO(targetStoragePool);

            importVMTask = importVmTasksManager.createImportVMTaskRecord(zone, owner, userId, displayName, vcenter, datacenterName,
                    sourceVMName, convertHost, importHost);
            ImportVMTaskVO persistedImportTask = getImportTaskWithCreatedTimestamp(importVMTask, sourceVMName);
            importVMTask = persistedImportTask;
            if (existingVcenterId == null) {
                importVmTasksManager.storeImportVMTaskSourceCredential(persistedImportTask, ImportVmTask.SourceProvider.VMware.getValue(),
                        "basic", vcenter, username, password);
            }
            sourceVMwareInstance = getSourceVmwareUnmanagedInstanceWithAblestackV2K(convertHost, vcenter, datacenterName,
                    username, password, sourceVMName, cmd.getBoundSourceCredential());
            clusterName = StringUtils.defaultIfBlank(sourceVMwareInstance.getClusterName(), clusterName);
            sourceHostName = StringUtils.defaultIfBlank(sourceVMwareInstance.getHostName(), sourceHostName);

            checkNetworkingBeforeConvertingVmwareInstance(zone, owner, displayName, hostName, sourceVMwareInstance,
                    nicNetworkMap, nicIpAddressMap, forced);
            AblestackV2KTargetStoragePlan targetStoragePlan = resolveAblestackV2KTargetStoragePlan(sourceVMName,
                    sourceVMwareInstance, targetStorageLocation, persistedImportTask.getCreated());
            String workdir = buildAblestackV2KWorkdir(sourceVMName, persistedImportTask.getCreated());
            importVmTasksManager.updateImportVMTaskV2KContext(importVMTask, destinationCluster.getId(), serviceOffering.getId(),
                    targetStoragePool.getId(), clusterName, sourceHostName, existingVcenterId, username, null, serviceOfferingDetails,
                    buildNicSelectionMap(nicNetworkMap, nicIpAddressMap, sourceVMwareInstance, forced), targetStoragePlan.getTargetProfile(),
                    targetStoragePlan.getTargetFormat(), targetStoragePlan.getTargetStorage(), displayName,
                    workdir, importTargetContext(targetStoragePlan, guestMode, Boolean.TRUE.equals(cmd.getKeepSourceVmRunning()), cmd, owner, sourceVMwareInstance, null));
            // The timestamp lookup returned a separate VO before the context was persisted.
            persistedImportTask.setNicNetworkMap(((ImportVMTaskVO) importVMTask).getNicNetworkMap());
            importVmTasksManager.updateImportVMTaskV2KStep(importVMTask, ImportVmTask.V2KStep.Phase1_In_Progress);
            startVmwareInstanceToKVMUsingAblestackV2K(sourceVMName, sourceVMwareInstance, convertHost, targetStorageLocation,
                    vcenter, username, password, cmd.getSplitMode(), persistedImportTask.getCreated(), workdir, targetStoragePlan,
                    persistedImportTask, zone, owner, serviceOffering, targetStoragePool, nicNetworkMap, hostName, displayName, false, getSourceGuestCredentials(cmd), cmd.getBoundSourceCredential());
        } catch (CloudRuntimeException e) {
            logger.error(String.format("Error starting ablestack-v2k conversion for VM: %s", e.getMessage()), e);
            if (importVMTask != null) {
                importVmTasksManager.updateImportVMTaskErrorState(importVMTask, ImportVmTask.TaskState.Failed, e.getMessage());
            }
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, e.getMessage());
        }
    }

    private String validateV2KGuestConfigurationMode(ImportUnmanagedInstanceForAblestackV2KCmd cmd, ImportVMTaskVO task) {
        String requested = cmd.getGuestConfigurationMode();
        String preserve = ImportUnmanagedInstanceForAblestackV2KCmd.GUEST_PRESERVE;
        String registerOnly = ImportUnmanagedInstanceForAblestackV2KCmd.GUEST_REGISTER_ONLY;
        if (requested != null && !StringUtils.equalsAny(requested, preserve, registerOnly)) {
            throw new InvalidParameterValueException("guestconfigurationmode must be preserve or registeronly");
        }
        String mode = task == null ? StringUtils.defaultIfBlank(requested, preserve)
                : AblestackV2KTargetStoragePlan.guestConfigurationMode(task.getTargetContextJson());
        if (task != null && requested != null && !mode.equals(requested)) {
            throw new InvalidParameterValueException("The guest configuration mode is fixed for this migration task.");
        }
        Boolean keepPower = cmd.getKeepSourceVmRunning();
        if (Boolean.TRUE.equals(keepPower) && !registerOnly.equals(mode)) {
            throw new InvalidParameterValueException("Keeping the VMware source powered requires Mold registration only.");
        }
        if (task != null && keepPower != null && keepPower != AblestackV2KTargetStoragePlan.keepSourceVmRunning(task.getTargetContextJson())) {
            throw new InvalidParameterValueException("The VMware source power policy is fixed for this migration task.");
        }
        if (registerOnly.equals(mode) && (cmd.getSourceGuestUsername() != null || cmd.getSourceGuestPassword() != null)) {
            throw new InvalidParameterValueException("Mold registration only does not accept guest credentials.");
        }
        return mode;
    }

    private boolean isV2KRegistrationOnly(ImportVMTaskVO task) {
        return ImportUnmanagedInstanceForAblestackV2KCmd.GUEST_REGISTER_ONLY.equals(
                AblestackV2KTargetStoragePlan.guestConfigurationMode(task.getTargetContextJson()));
    }

    private AblestackSourceGuestCredentials getSourceGuestCredentials(AblestackMigrationImportCmd cmd) {
        if (cmd.getSourceGuestPassword() == null) {
            return null;
        }
        if (cmd instanceof ImportUnmanagedInstanceForAblestackN2KCmd) {
            ImportUnmanagedInstanceForAblestackN2KCmd n2k = (ImportUnmanagedInstanceForAblestackN2KCmd) cmd;
            return new AblestackSourceGuestCredentials(n2k.getSourceGuestUsername(), n2k.getSourceGuestPassword(),
                    n2k.getSourceGuestOs(), n2k.getSourceGuestHost(), n2k.getSourceGuestHostKeySha256());
        }
        return new AblestackSourceGuestCredentials(cmd.getSourceGuestUsername(), cmd.getSourceGuestPassword(), null, null, null);
    }

    Map<String, Map<String, String>> buildNicSelectionMap(Map<String, Long> nicNetworkMap,
                                                                  Map<String, Network.IpAddresses> nicIpAddressMap,
                                                                  UnmanagedInstanceTO source, boolean forced) {
        if (MapUtils.isEmpty(nicNetworkMap)) {
            return Collections.emptyMap();
        }

        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : nicNetworkMap.entrySet()) {
            Map<String, String> nicSelection = new LinkedHashMap<>();
            NetworkVO network = networkDao.findById(entry.getValue());
            if (network == null) {
                throw new CloudRuntimeException(String.format("Unable to find selected network %s for NIC %s while storing import task context",
                        entry.getValue(), entry.getKey()));
            }
            // Persist the selected destination network UUID with its canonical key.
            nicSelection.put(VmDetailConstants.NETWORK, network.getUuid());
            if (forced) {
                UnmanagedInstanceTO.Nic nic = source.getNics().stream()
                        .filter(candidate -> entry.getKey().equals(candidate.getNicId())).findFirst()
                        .orElseThrow(() -> new CloudRuntimeException("Cannot map source NIC " + entry.getKey()));
                String mac = nic.getMacAddress();
                if (StringUtils.isNotBlank(mac) && nicDao.findByNetworkIdAndMacAddress(network.getId(), mac) != null) {
                    try {
                        String target = networkModel.getNextAvailableMacAddressInNetwork(network.getId());
                        if (StringUtils.isBlank(target) || mac.equalsIgnoreCase(target)) {
                            throw new CloudRuntimeException("Unable to allocate a distinct MAC for NIC " + entry.getKey());
                        }
                        nicSelection.put("sourcemac", mac);
                        nicSelection.put("targetmac", target);
                    } catch (InsufficientAddressCapacityException e) {
                        throw new CloudRuntimeException("Cannot allocate a replacement MAC on " + network.getUuid(), e);
                    }
                }
            }
            if (network.getGuestType() != Network.GuestType.L2 && MapUtils.isNotEmpty(nicIpAddressMap) && nicIpAddressMap.containsKey(entry.getKey())) {
                Network.IpAddresses ipAddresses = nicIpAddressMap.get(entry.getKey());
                if (ipAddresses != null && StringUtils.isNotBlank(ipAddresses.getIp4Address())) {
                    nicSelection.put("ip4address", ipAddresses.getIp4Address());
                }
            }
            result.put(entry.getKey(), nicSelection);
        }
        return result;
    }

    private void startVmwareInstanceToKVMUsingAblestackV2K(
            String sourceVM, UnmanagedInstanceTO sourceVmwareInstance, HostVO convertHost, DataStoreTO targetStorageLocation,
            String vcenterHost, String vcenterUsername,
            String vcenterPassword, String splitMode, Date importTaskCreatedTime, String workdir,
            AblestackV2KTargetStoragePlan targetStoragePlan, ImportVMTaskVO importTask, DataCenter zone, Account owner,
            ServiceOfferingVO serviceOffering, StoragePoolVO targetStoragePool, Map<String, Long> nicNetworkMap,
            String hostName, String displayName, boolean resume, AblestackSourceGuestCredentials guestCredentials, MigrationSourceCredential savedSource) {
        logger.debug("Delegating the conversion of instance {} from VMware to KVM to the host {} using ablestack-v2k", sourceVM, convertHost);

        List<String> missingParams = new ArrayList<>();
        if (StringUtils.isBlank(sourceVM)) {
            missingParams.add("vmName");
        }
        if (StringUtils.isBlank(vcenterHost)) {
            missingParams.add("vcenter");
        }
        if (StringUtils.isBlank(vcenterUsername)) {
            missingParams.add("username");
        }
        if (StringUtils.isBlank(vcenterPassword)) {
            missingParams.add("password");
        }
        if (targetStorageLocation == null) {
            missingParams.add("targetStorageLocation");
        }
        if (!missingParams.isEmpty()) {
            String err = String.format("Missing required parameter(s) before sending ablestack-v2k command for VM %s on host %s: %s",
                    sourceVM, convertHost, String.join(", ", missingParams));
            logger.error(err);
            throw new CloudRuntimeException(err);
        }

        if (targetStoragePlan == null) {
            targetStoragePlan = resolveAblestackV2KTargetStoragePlan(sourceVM, sourceVmwareInstance, targetStorageLocation, importTaskCreatedTime);
        }

        String conversionVcenter = savedSource == null ? vcenterHost : URI.create(savedSource.getEndpoint()).getHost();
        AblestackV2KConvertInstanceCommand cmd = new AblestackV2KConvertInstanceCommand(sourceVM, conversionVcenter, vcenterUsername, vcenterPassword,
                targetStorageLocation, splitMode);
        if (savedSource != null) {
            cmd.setSourceTrust(!savedSource.isInsecure(), savedSource.getTrust());
            sourceProfiles.attachTask(importTask.getUuid(), savedSource);
        }
        cmd.setResume(resume);
        cmd.setSourceGuestCredentials(guestCredentials);
        cmd.setWorkdir(StringUtils.defaultIfBlank(workdir, buildAblestackV2KWorkdir(sourceVM, importTaskCreatedTime)));
        cmd.setTargetFormat(targetStoragePlan.getTargetFormat());
        cmd.setTargetStorage(targetStoragePlan.getTargetStorage());
        cmd.setTargetMapJson(targetStoragePlan.getTargetMapJson());
        cmd.setTargetDestinationPath(targetStoragePlan.getDestinationPath());
        cmd.setTargetProfile(targetStoragePlan.getTargetProfile());
        cmd.setTargetProvider(targetStoragePlan.getTargetProvider());
        configureAblestackV2KCloudTarget(cmd, targetStoragePlan, importTask, zone, owner, serviceOffering,
                targetStoragePool, convertHost, nicNetworkMap, hostName, displayName, sourceVmwareInstance);
        int timeoutSeconds = UnmanagedVMsManager.ConvertVmwareInstanceToKvmTimeout.value() * 60 * 60;
        cmd.setWait(timeoutSeconds);

        startAblestackV2KConversionProcess(cmd, convertHost, sourceVM);
    }

    String importTargetContext(AblestackV2KTargetStoragePlan target, String guestMode, boolean keepSourceRunning, ImportVmCmd cmd,
                               Account owner, UnmanagedInstanceTO source, String previousContext) {
        Map<String, String> context = target.toContextMap(guestMode, keepSourceRunning);
        if (ABLESTACK_CLOUD_TARGET_PROVIDER.equals(target.getTargetProvider())) {
            String guestOsId = AblestackV2KTargetStoragePlan.guestOsId(previousContext);
            if (guestOsId == null) {
                guestOsId = resolveImportGuestOs(cmd.getGuestOsId(), cmd.getTemplateId(), owner, source).getUuid();
            }
            context.put(AblestackV2KTargetStoragePlan.GUEST_OS_ID, guestOsId);
        }
        return gson.toJson(context);
    }

    GuestOSVO resolveImportGuestOs(Long guestOsId, Long templateId, Account owner, UnmanagedInstanceTO source) {
        if (guestOsId == null && templateId != null) {
            VMTemplateVO template = getTemplateForImportInstance(templateId, Hypervisor.HypervisorType.KVM);
            accountService.checkAccess(owner, org.apache.cloudstack.acl.SecurityChecker.AccessType.UseEntry, false, template);
            guestOsId = template.getGuestOSId();
        }
        if (guestOsId != null) {
            GuestOSVO selected = guestOSDao.findById(guestOsId);
            if (selected == null) {
                throw new InvalidParameterValueException("The selected guest OS type is no longer available");
            }
            return selected;
        }

        GuestOSVO detected = null;
        if (source != null && StringUtils.isNotBlank(source.getOperatingSystem())) {
            detected = guestOSDao.findOneByDisplayName(source.getOperatingSystem());
        }
        if (detected == null && source != null && StringUtils.isNoneBlank(
                source.getOperatingSystemId(), source.getHypervisorType(), source.getHostHypervisorVersion())) {
            GuestOSHypervisor mapping = guestOSHypervisorDao.findByOsNameAndHypervisor(
                    source.getOperatingSystemId(), source.getHypervisorType(), source.getHostHypervisorVersion());
            if (mapping != null) {
                detected = guestOSDao.findById(mapping.getGuestOsId());
            }
        }
        if (detected != null) {
            return detected;
        }
        GuestOSVO fallback = guestOSDao.findOneByDisplayName("Other (64-bit)");
        if (fallback == null) {
            throw new CloudRuntimeException("The default guest OS type Other (64-bit) is unavailable");
        }
        return fallback;
    }

    private String cloudImportGuestOsId(ImportVMTaskVO task, UnmanagedInstanceTO source) {
        String stored = AblestackV2KTargetStoragePlan.guestOsId(task.getTargetContextJson());
        return stored == null ? resolveImportGuestOs(null, null, null, source).getUuid() : stored;
    }

    private void configureAblestackV2KCloudTarget(AblestackV2KConvertInstanceCommand cmd, AblestackV2KTargetStoragePlan targetStoragePlan,
                                                  ImportVMTaskVO importTask, DataCenter zone, Account owner, ServiceOfferingVO serviceOffering,
                                                  StoragePoolVO targetStoragePool, HostVO convertHost, Map<String, Long> nicNetworkMap,
                                                  String hostName, String displayName, UnmanagedInstanceTO source) {
        if (targetStoragePlan == null || !StringUtils.equals(targetStoragePlan.getTargetProvider(), ABLESTACK_CLOUD_TARGET_PROVIDER)) {
            return;
        }
        if (importTask == null) {
            throw new CloudRuntimeException("Import VM task is required for ablestack-v2k Cloud target configuration");
        }
        if (zone == null || owner == null || serviceOffering == null || targetStoragePool == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s is missing zone, owner, service offering, or target storage context",
                    importTask.getUuid()));
        }

        String[] cloudKeys = resolveAblestackCloudApiKeys(importTask.getUserId());
        String cloudEndpoint = resolveAblestackCloudApiEndpoint();
        cmd.setCloudEndpoint(cloudEndpoint);
        cmd.setCloudCaCertificate(readMoldApiCaCertificate(cloudEndpoint));
        cmd.setCloudApiKey(cloudKeys[0]);
        cmd.setCloudSecretKey(cloudKeys[1]);
        cmd.setCloudZoneId(zone.getUuid());
        cmd.setCloudServiceOfferingId(serviceOffering.getUuid());
        cmd.setCloudNetworkIds(buildAblestackCloudNetworkIds(nicNetworkMap, importTask));
        cmd.setCloudStorageId(targetStoragePool.getUuid());
        cmd.setCloudHostId(resolveAblestackCloudHostId(targetStoragePool, convertHost));
        cmd.setCloudAccount(owner.getAccountName());
        cmd.setCloudDomainId(resolveAblestackCloudDomainUuid(owner));
        cmd.setCloudName(getHostNameForImportInstance(hostName, Hypervisor.HypervisorType.KVM, cmd.getVmName(),
                StringUtils.defaultIfBlank(displayName, cmd.getVmName())));
        cmd.setCloudDisplayName(StringUtils.defaultIfBlank(displayName, cmd.getVmName()));
        cmd.setCloudCpuSpeed(DEFAULT_CLOUD_CPU_SPEED);
        cmd.setCloudNicSelectionJson(importTask.getNicNetworkMap());
        cmd.setCloudGuestOsId(cloudImportGuestOsId(importTask, source));
        cmd.setRegisterOnly(isV2KRegistrationOnly(importTask));
        cmd.setKeepSourceVmRunning(cmd.isRegisterOnly() && AblestackV2KTargetStoragePlan.keepSourceVmRunning(importTask.getTargetContextJson()));
    }

    private String[] resolveAblestackCloudApiKeys(long userId) {
        ApiKeyPair keyPair = accountService.getLatestUserKeyPair(userId);
        if (keyPair != null && StringUtils.isNoneBlank(keyPair.getApiKey(), keyPair.getSecretKey())) {
            return new String[] {keyPair.getApiKey(), keyPair.getSecretKey()};
        }
        logger.info("Creating CloudStack API key pair for user {} to execute ablestack-v2k Cloud target cutover", userId);
        String[] createdKeys = accountService.createApiKeyAndSecretKey(userId);
        if (createdKeys == null || createdKeys.length < 2 || StringUtils.isAnyBlank(createdKeys[0], createdKeys[1])) {
            throw new CloudRuntimeException(String.format("Unable to resolve CloudStack API keys for user %s required by ablestack-v2k Cloud target cutover", userId));
        }
        return createdKeys;
    }

    String explicitIpv4ByNetwork(ImportVMTaskVO task) {
        Map<String, String> addresses = new LinkedHashMap<>();
        for (Map<String, String> selection : getTaskNicSelectionMap(task).values()) {
            String ip = StringUtils.defaultIfBlank(selection.get(VmDetailConstants.IP4_ADDRESS), selection.get("ip4address"));
            if (StringUtils.isBlank(ip) || "auto".equalsIgnoreCase(ip)) {
                continue;
            }
            String network = StringUtils.defaultIfBlank(selection.get(VmDetailConstants.NETWORK), selection.get(VmDetailConstants.NIC));
            if (StringUtils.isBlank(network) || addresses.putIfAbsent(network, ip) != null) {
                throw new CloudRuntimeException("Missing or duplicate destination network for explicit IPv4 assignment");
            }
        }
        return addresses.isEmpty() ? null : gson.toJson(addresses);
    }

    private void configureAblestackN2KCloudTarget(AblestackN2KConvertInstanceCommand cmd, AblestackV2KTargetStoragePlan targetStoragePlan,
                                                  ImportVMTaskVO importTask, DataCenter zone, Account owner, ServiceOfferingVO serviceOffering,
                                                  StoragePoolVO targetStoragePool, HostVO convertHost, Map<String, Long> nicNetworkMap,
                                                  String hostName, String displayName, UnmanagedInstanceTO source) {
        if (targetStoragePlan == null || !StringUtils.equals(targetStoragePlan.getTargetProvider(), ABLESTACK_CLOUD_TARGET_PROVIDER)) {
            return;
        }
        if (importTask == null) {
            throw new CloudRuntimeException("Import VM task is required for ablestack-n2k Cloud target configuration");
        }
        if (zone == null || owner == null || serviceOffering == null || targetStoragePool == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s is missing zone, owner, service offering, or target storage context",
                    importTask.getUuid()));
        }

        String[] cloudKeys = resolveAblestackCloudApiKeys(importTask.getUserId());
        String cloudEndpoint = resolveAblestackCloudApiEndpoint();
        cmd.setCloudEndpoint(cloudEndpoint);
        cmd.setCloudCaCertificate(readMoldApiCaCertificate(cloudEndpoint));
        cmd.setCloudApiKey(cloudKeys[0]);
        cmd.setCloudSecretKey(cloudKeys[1]);
        cmd.setCloudZoneId(zone.getUuid());
        cmd.setCloudServiceOfferingId(serviceOffering.getUuid());
        cmd.setCloudNetworkIds(buildAblestackCloudNetworkIds(nicNetworkMap, importTask));
        cmd.setCloudIpv4ByNetwork(explicitIpv4ByNetwork(importTask));
        if (getTaskNicSelectionMap(importTask).values().stream().anyMatch(selection -> selection.containsKey("targetmac"))) {
            cmd.setCloudNicSelectionJson(importTask.getNicNetworkMap());
        }
        cmd.setCloudStorageId(targetStoragePool.getUuid());
        cmd.setCloudHostId(resolveAblestackCloudHostId(targetStoragePool, convertHost));
        cmd.setCloudAccount(owner.getAccountName());
        cmd.setCloudDomainId(resolveAblestackCloudDomainUuid(owner));
        cmd.setCloudName(getHostNameForImportInstance(hostName, Hypervisor.HypervisorType.KVM, cmd.getVmName(),
                StringUtils.defaultIfBlank(displayName, cmd.getVmName())));
        cmd.setCloudDisplayName(StringUtils.defaultIfBlank(displayName, cmd.getVmName()));
        cmd.setCloudCpuSpeed(DEFAULT_CLOUD_CPU_SPEED);
        cmd.setCloudGuestOsId(cloudImportGuestOsId(importTask, source));
    }

    private String readMoldApiCaCertificate(String endpoint) {
        if (!StringUtils.startsWithIgnoreCase(endpoint, "https://")) {
            return null;
        }
        Path certificate = MoldRootCaCertIssuer.getRootCaCertificatePath();
        if (Files.notExists(certificate)) {
            return null;
        }
        try {
            return Files.readString(certificate, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new CloudRuntimeException("Unable to read the Mold API CA certificate", e);
        }
    }

    private String resolveAblestackCloudApiEndpoint() {
        String endpoint = StringUtils.trimToNull(ApiServiceConfiguration.getApiServletPathValue());
        if (StringUtils.isNotBlank(endpoint) && !isLocalCloudApiEndpoint(endpoint)) {
            return normalizeAblestackCloudApiEndpoint(endpoint);
        }

        String managementHosts = ApiServiceConfiguration.ManagementServerAddresses.value();
        String firstHost = StringUtils.trimToNull(StringUtils.substringBefore(managementHosts, ","));
        if (StringUtils.isBlank(firstHost) || isLocalCloudApiEndpoint(firstHost)) {
            throw new CloudRuntimeException(String.format("Global setting %s must point to a management API endpoint reachable from KVM hosts",
                    ApiServiceConfiguration.ApiServletPath.key()));
        }
        if (StringUtils.contains(firstHost, "://")) {
            return normalizeAblestackCloudApiEndpoint(firstHost);
        }
        String scheme = ServerProperties.isHttpsEnabled() ? "https" : "http";
        int port = ServerProperties.isHttpsEnabled() ? ServerProperties.getHttpsPort() : ServerProperties.getHttpPort();
        if ("https".equals(scheme) && firstHost.indexOf(':') != firstHost.lastIndexOf(':')
                && !firstHost.startsWith("[")) {
            firstHost = "[" + firstHost + "]";
        }
        return String.format("%s://%s:%d/client/api", scheme, firstHost, port);
    }

    private String normalizeAblestackCloudApiEndpoint(String endpoint) {
        String normalized = StringUtils.removeEnd(endpoint, "/");
        if (!StringUtils.startsWithIgnoreCase(normalized, "https://")) {
            return normalized;
        }
        try {
            URI uri = new URI(normalized);
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new CloudRuntimeException("The Mold HTTPS API address must have a host and no credentials, query or fragment");
            }
            return StringUtils.isEmpty(uri.getRawPath()) ? normalized + "/client/api" : normalized;
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException("Invalid Mold HTTPS API address");
        }
    }

    private boolean isLocalCloudApiEndpoint(String endpoint) {
        return StringUtils.containsIgnoreCase(endpoint, "localhost")
                || StringUtils.contains(endpoint, "127.0.0.1")
                || StringUtils.contains(endpoint, "[::1]");
    }

    private String buildAblestackCloudNetworkIds(Map<String, Long> nicNetworkMap, ImportVMTaskVO importTask) {
        if (MapUtils.isEmpty(nicNetworkMap)) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have selected target networks for ablestack-v2k Cloud cutover",
                    importTask.getUuid()));
        }
        List<String> networkUuids = new ArrayList<>();
        for (Long networkId : nicNetworkMap.values()) {
            NetworkVO network = networkDao.findById(networkId);
            if (network == null) {
                throw new CloudRuntimeException(String.format("Unable to find target network %s for import VM task %s",
                        networkId, importTask.getUuid()));
            }
            networkUuids.add(network.getUuid());
        }
        return networkUuids.stream().distinct().collect(Collectors.joining(","));
    }

    private String resolveAblestackCloudHostId(StoragePoolVO targetStoragePool, HostVO convertHost) {
        if (targetStoragePool != null && ScopeType.HOST.equals(targetStoragePool.getScope()) && convertHost != null) {
            return convertHost.getUuid();
        }
        return null;
    }

    private String resolveAblestackCloudDomainUuid(Account owner) {
        DomainVO domain = domainDao.findById(owner.getDomainId());
        if (domain == null) {
            throw new CloudRuntimeException(String.format("Unable to find domain %s for account %s", owner.getDomainId(), owner.getAccountName()));
        }
        return domain.getUuid();
    }

    protected DataStoreTO selectAblestackV2KTargetStorageLocation(Cluster destinationCluster, HostVO convertHost,
                                                                  HostVO importHost, ServiceOfferingVO serviceOffering,
                                                                  Long targetStoragePoolId) {
        return getPrimaryStorageLocationTO(selectAblestackV2KTargetStoragePool(destinationCluster, convertHost, importHost, serviceOffering, targetStoragePoolId));
    }

    protected StoragePoolVO selectAblestackV2KTargetStoragePool(Cluster destinationCluster, HostVO convertHost,
                                                                HostVO importHost, ServiceOfferingVO serviceOffering,
                                                                Long targetStoragePoolId) {
        if (targetStoragePoolId != null) {
            StoragePoolVO selectedStoragePool = primaryDataStoreDao.findById(targetStoragePoolId);
            checkBeforeSelectingTemporaryConversionStoragePool(selectedStoragePool, targetStoragePoolId, destinationCluster, convertHost);
            checkDestinationOrTemporaryStoragePoolForConversion(selectedStoragePool, true, convertHost, importHost);
            validateAblestackV2KTargetStoragePool(serviceOffering, selectedStoragePool);
            return selectedStoragePool;
        }

        Set<StoragePoolVO> candidatePools = new HashSet<>(primaryDataStoreDao.listPoolsByCluster(destinationCluster.getId()));
        candidatePools.addAll(primaryDataStoreDao.findZoneWideStoragePoolsByHypervisor(destinationCluster.getDataCenterId(), Hypervisor.HypervisorType.KVM));
        if (candidatePools.isEmpty()) {
            String msg = String.format("Cannot find suitable primary storage pools in the cluster %s for ablestack-v2k conversion", destinationCluster.getName());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }

        List<StoragePoolVO> supportedCandidatePools = new ArrayList<>();
        AblestackV2KTargetStorageResolver targetStorageResolver = new AblestackV2KTargetStorageResolver(gson);
        for (StoragePoolVO candidatePool : candidatePools) {
            if (targetStorageResolver.canCreateRunnablePlan(candidatePool.getPoolType())) {
                supportedCandidatePools.add(candidatePool);
            }
        }
        if (supportedCandidatePools.isEmpty()) {
            String msg = String.format("Cannot find RBD or file-backed primary storage pool in the cluster %s for ablestack-v2k conversion",
                    destinationCluster.getName());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }

        StoragePoolVO selectedStoragePool = getStoragePoolWithTags(supportedCandidatePools, getServiceOfferingStorageTags(serviceOffering));
        if (selectedStoragePool == null) {
            String msg = String.format("Cannot find suitable primary storage pool for service offering %s used by ablestack-v2k conversion", serviceOffering.getName());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }

        checkDestinationOrTemporaryStoragePoolForConversion(selectedStoragePool, true, convertHost, importHost);
        return selectedStoragePool;
    }

    protected void continueAblestackV2KVmImport(ImportUnmanagedInstanceForAblestackV2KCmd cmd) {
        ImportVMTaskVO task = importVMTaskDao.findByUuid(cmd.getImportVmTaskId());
        if (task == null) {
            throw new InvalidParameterValueException(String.format("Unable to find import VM task with ID %s", cmd.getImportVmTaskId()));
        }
        if (isCompletedV2KImport(task) || importVmTasksManager.recoverCompletedV2KCloudTask(task)) {
            return;
        }
        if (!StringUtils.equals(task.getV2kStep(), ImportVmTask.V2KStep.Phase1_Completed.name())) {
            throw new InvalidParameterValueException(String.format("Import VM task %s is not ready for phase2 execution", cmd.getImportVmTaskId()));
        }
        validateV2KGuestConfigurationMode(cmd, task);
        HostVO convertHost = hostDao.findById(task.getConvertHostId());
        if (convertHost == null || convertHost.getStatus() != Status.Up) {
            throw new CloudRuntimeException(String.format("Original conversion host for task %s is unavailable", cmd.getImportVmTaskId()));
        }
        if (task.getV2kTargetStoragePoolId() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have a stored ablestack-v2k target storage pool", cmd.getImportVmTaskId()));
        }
        StoragePoolVO targetStoragePool = primaryDataStoreDao.findById(task.getV2kTargetStoragePoolId());
        if (targetStoragePool == null) {
            throw new CloudRuntimeException(String.format("Unable to find stored target storage pool for import VM task %s", cmd.getImportVmTaskId()));
        }

        Long existingVcenterId = ObjectUtils.defaultIfNull(cmd.getExistingVcenterId(), task.getVcenterId());
        String vcenter = StringUtils.defaultIfBlank(cmd.getVcenter(), task.getVcenter());
        String username = StringUtils.defaultIfBlank(cmd.getUsername(), task.getVcenterUsername());
        String password = cmd.getPassword();
        if (existingVcenterId != null) {
            VmwareDatacenterVO existingDC = vmwareDatacenterDao.findById(existingVcenterId);
            if (existingDC == null) {
                throw new InvalidParameterValueException(String.format("Cannot find any existing VMware DC with ID %s", existingVcenterId));
            }
            vcenter = existingDC.getVcenterHost();
            username = existingDC.getUser();
            password = existingDC.getPassword();
        } else {
            ImportVmTaskSourceCredential storedCredential = importVmTasksManager.getImportVMTaskSourceCredential(task);
            if (storedCredential != null) {
                vcenter = StringUtils.defaultIfBlank(vcenter, storedCredential.getEndpoint());
                username = StringUtils.defaultIfBlank(username, storedCredential.getUsername());
                password = StringUtils.defaultIfBlank(password, storedCredential.getPassword());
            }
            password = StringUtils.defaultIfBlank(password, task.getVcenterPassword());
            if (StringUtils.isAnyBlank(vcenter, username, password)) {
                throw new InvalidParameterValueException(
                        "For phase2 on an external vCenter, vCenter/username/password are required either in the request or encrypted import VM task credential context");
            }
            if (StringUtils.isNotBlank(cmd.getPassword())) {
                importVmTasksManager.storeImportVMTaskSourceCredential(task, ImportVmTask.SourceProvider.VMware.getValue(), "basic", vcenter, username, password);
            }
        }

        ServiceOfferingVO serviceOffering = task.getServiceOfferingId() != null ? serviceOfferingDao.findById(task.getServiceOfferingId()) : null;
        DataCenter zone = dataCenterDao.findById(task.getZoneId());
        Account owner = accountService.getActiveAccountById(task.getAccountId());
        Map<String, Long> nicNetworkMap = getTaskNicNetworkMap(task);
        String targetVmName = StringUtils.defaultIfBlank(task.getTargetVMName(), task.getDisplayName());
        task = claimV2KPhase2(task);
        boolean launchAccepted = false;
        try {
            if (task.getCreated() == null) {
                throw new CloudRuntimeException(String.format("Import VM task %s does not have created timestamp required for stable ablestack-v2k target disk naming",
                        task.getUuid()));
            }
            UnmanagedInstanceTO sourceInstance = getSourceVmwareUnmanagedInstanceWithAblestackV2K(convertHost, vcenter, task.getDatacenter(),
                    username, password, task.getSourceVMName(), cmd.getBoundSourceCredential());
            DataStoreTO targetStorageLocation = getPrimaryStorageLocationTO(targetStoragePool);
            AblestackV2KTargetStoragePlan targetStoragePlan = resolveAblestackV2KTargetStoragePlan(task.getSourceVMName(),
                    sourceInstance, targetStorageLocation, task.getCreated());
            startVmwareInstanceToKVMUsingAblestackV2K(task.getSourceVMName(), sourceInstance, convertHost,
                    targetStorageLocation, vcenter, username, password, "phase2", task.getCreated(), task.getWorkdir(), targetStoragePlan,
                    task, zone, owner, serviceOffering, targetStoragePool, nicNetworkMap, targetVmName, targetVmName, false, getSourceGuestCredentials(cmd), cmd.getBoundSourceCredential());
            launchAccepted = true;
            triggerAblestackV2KPhase2MonitoringInBackground(task.getUuid());
        } catch (RuntimeException e) {
            logger.error(String.format("Error while executing ablestack-v2k phase2 workflow for task %s", task.getUuid()), e);
            if (!isV2KRegistrationOnly(task)) {
                cleanupAblestackV2KDomain(task, convertHost);
            }
            if (!launchAccepted) {
                task.setV2kStep(ImportVmTask.V2KStep.Phase1_Completed.name());
                task.setCurrentPhase(ImportVmTask.MigrationPhase.Phase1.getValue());
                task.setMigrationStep(ImportVmTask.V2KStep.Phase1_Completed.name());
            }
            importVmTasksManager.updateImportVMTaskErrorState(task, ImportVmTask.TaskState.Failed, StringUtils.defaultIfBlank(e.getMessage(), "ablestack-v2k phase2 workflow failed"));
            throw e;
        }
    }

    private boolean isCompletedV2KImport(ImportVMTaskVO task) {
        return ImportVmTask.MigrationTool.AblestackV2K.getValue().equals(task.getMigrationTool())
                && task.getState() == ImportVmTask.TaskState.Completed && task.getVmId() != null;
    }

    protected ImportVMTaskVO claimV2KPhase2(ImportVMTaskVO observed) {
        return Transaction.execute((TransactionCallback<ImportVMTaskVO>) transaction -> {
            ImportVMTaskVO task = importVMTaskDao.lockRow(observed.getId(), true);
            if (task == null || task.getRemoved() != null || task.getVmId() != null
                    || !StringUtils.equals(task.getWorkdir(), observed.getWorkdir())
                    || !ImportVmTask.V2KStep.Phase1_Completed.name().equals(task.getV2kStep())
                    || (task.getState() != ImportVmTask.TaskState.Running && task.getState() != ImportVmTask.TaskState.Failed)) {
                throw new InvalidParameterValueException("The import task is no longer ready for phase2 execution");
            }
            task.setState(ImportVmTask.TaskState.Running);
            task.setErrorCode(null);
            task.setDescription("Starting ablestack-v2k phase2");
            importVmTasksManager.updateImportVMTaskV2KStep(task, ImportVmTask.V2KStep.Phase2_In_Progress);
            return task;
        });
    }

    protected void resumeAblestackV2KVmImport(ImportUnmanagedInstanceForAblestackV2KCmd cmd) {
        reenterAblestackV2KVmImport(cmd, true);
    }

    protected void retryAblestackV2KVmImportFromStart(ImportUnmanagedInstanceForAblestackV2KCmd cmd) {
        reenterAblestackV2KVmImport(cmd, false);
    }

    private void reenterAblestackV2KVmImport(ImportUnmanagedInstanceForAblestackV2KCmd cmd, boolean resume) {
        ImportVMTaskVO task = importVMTaskDao.findByUuid(cmd.getImportVmTaskId());
        if (task == null) {
            throw new InvalidParameterValueException(String.format("Unable to find import VM task with ID %s", cmd.getImportVmTaskId()));
        }
        if (!StringUtils.equals(task.getMigrationTool(), ImportVmTask.MigrationTool.AblestackV2K.getValue())) {
            throw new InvalidParameterValueException(String.format("Import VM task %s is not an ablestack-v2k task", cmd.getImportVmTaskId()));
        }
        if (isCompletedV2KImport(task) || importVmTasksManager.recoverCompletedV2KCloudTask(task)) {
            return;
        }
        String guestMode = validateV2KGuestConfigurationMode(cmd, task);
        if (resume && StringUtils.isBlank(task.getWorkdir())) {
            throw new InvalidParameterValueException(String.format("Import VM task %s does not have a workdir to resume", cmd.getImportVmTaskId()));
        }
        HostVO convertHost = hostDao.findById(task.getConvertHostId());
        if (convertHost == null || convertHost.getStatus() != Status.Up) {
            throw new CloudRuntimeException(String.format("Original conversion host for task %s is unavailable", cmd.getImportVmTaskId()));
        }
        if (task.getV2kTargetStoragePoolId() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have a stored ablestack-v2k target storage pool", cmd.getImportVmTaskId()));
        }
        StoragePoolVO targetStoragePool = primaryDataStoreDao.findById(task.getV2kTargetStoragePoolId());
        if (targetStoragePool == null) {
            throw new CloudRuntimeException(String.format("Unable to find stored target storage pool for import VM task %s", cmd.getImportVmTaskId()));
        }

        Long existingVcenterId = ObjectUtils.defaultIfNull(cmd.getExistingVcenterId(), task.getVcenterId());
        String vcenter = StringUtils.defaultIfBlank(cmd.getVcenter(), task.getVcenter());
        String username = StringUtils.defaultIfBlank(cmd.getUsername(), task.getVcenterUsername());
        String password = cmd.getPassword();
        if (existingVcenterId != null) {
            VmwareDatacenterVO existingDC = vmwareDatacenterDao.findById(existingVcenterId);
            if (existingDC == null) {
                throw new InvalidParameterValueException(String.format("Cannot find any existing VMware DC with ID %s", existingVcenterId));
            }
            vcenter = existingDC.getVcenterHost();
            username = existingDC.getUser();
            password = existingDC.getPassword();
        } else {
            ImportVmTaskSourceCredential storedCredential = importVmTasksManager.getImportVMTaskSourceCredential(task);
            if (storedCredential != null) {
                vcenter = StringUtils.defaultIfBlank(vcenter, storedCredential.getEndpoint());
                username = StringUtils.defaultIfBlank(username, storedCredential.getUsername());
                password = StringUtils.defaultIfBlank(password, storedCredential.getPassword());
            }
            password = StringUtils.defaultIfBlank(password, task.getVcenterPassword());
            if (StringUtils.isAnyBlank(vcenter, username, password)) {
                throw new InvalidParameterValueException(
                        "vCenter/username/password are required either in the request or encrypted import VM task credential context");
            }
            if (StringUtils.isNotBlank(cmd.getPassword())) {
                importVmTasksManager.storeImportVMTaskSourceCredential(task, ImportVmTask.SourceProvider.VMware.getValue(), "basic", vcenter, username, password);
            }
        }

        ServiceOfferingVO serviceOffering = task.getServiceOfferingId() != null ? serviceOfferingDao.findById(task.getServiceOfferingId()) : null;
        DataCenter zone = dataCenterDao.findById(task.getZoneId());
        Account owner = accountService.getActiveAccountById(task.getAccountId());
        Map<String, Long> nicNetworkMap = getTaskNicNetworkMap(task);
        String targetVmName = StringUtils.defaultIfBlank(task.getTargetVMName(), task.getDisplayName());
        String splitMode = resume ? getAblestackTaskResumeSplitMode(task) : "phase1";
        Date taskRunDate = resume ? task.getCreated() : DateUtil.now();
        String workdir = resume ? task.getWorkdir() : buildAblestackV2KWorkdir(task.getSourceVMName(), taskRunDate);

        try {
            if (!resume) {
                cleanupAblestackV2KDomain(task, convertHost);
            }
            UnmanagedInstanceTO sourceInstance = getSourceVmwareUnmanagedInstanceWithAblestackV2K(convertHost, vcenter, task.getDatacenter(),
                    username, password, task.getSourceVMName(), cmd.getBoundSourceCredential());
            DataStoreTO targetStorageLocation = getPrimaryStorageLocationTO(targetStoragePool);
            AblestackV2KTargetStoragePlan targetStoragePlan = resolveAblestackV2KTargetStoragePlan(task.getSourceVMName(),
                    sourceInstance, targetStorageLocation, taskRunDate);
            importVmTasksManager.updateImportVMTaskV2KContext(task, task.getClusterId(), task.getServiceOfferingId(),
                    targetStoragePool.getId(), task.getSourceClusterName(), task.getSourceHostName(), existingVcenterId, username, null,
                    getTaskServiceOfferingDetails(task), getTaskNicSelectionMap(task), targetStoragePlan.getTargetProfile(),
                    targetStoragePlan.getTargetFormat(), targetStoragePlan.getTargetStorage(), targetVmName, workdir,
                    importTargetContext(targetStoragePlan, guestMode,
                            AblestackV2KTargetStoragePlan.keepSourceVmRunning(task.getTargetContextJson()),
                            cmd, owner, sourceInstance, task.getTargetContextJson()));
            task.setState(ImportVmTask.TaskState.Running);
            task.setVmId(null);
            task.setUpdated(DateUtil.now());
            importVMTaskDao.update(task.getId(), task);
            importVmTasksManager.updateImportVMTaskV2KStep(task, StringUtils.equalsIgnoreCase(splitMode, "phase2") ?
                    ImportVmTask.V2KStep.Phase2_In_Progress : ImportVmTask.V2KStep.Phase1_In_Progress);
            startVmwareInstanceToKVMUsingAblestackV2K(task.getSourceVMName(), sourceInstance, convertHost,
                    targetStorageLocation, vcenter, username, password, splitMode, taskRunDate, workdir, targetStoragePlan,
                    task, zone, owner, serviceOffering, targetStoragePool, nicNetworkMap, targetVmName, targetVmName, resume, getSourceGuestCredentials(cmd), cmd.getBoundSourceCredential());
            if (StringUtils.equalsIgnoreCase(splitMode, "phase2")) {
                triggerAblestackV2KPhase2MonitoringInBackground(task.getUuid());
            }
        } catch (RuntimeException e) {
            logger.error(String.format("Error while %s ablestack-v2k workflow for task %s",
                    resume ? "resuming" : "retrying", task.getUuid()), e);
            importVmTasksManager.updateImportVMTaskErrorState(task, ImportVmTask.TaskState.Failed,
                    StringUtils.defaultIfBlank(e.getMessage(), resume ? "ablestack-v2k resume failed" : "ablestack-v2k retry failed"));
            throw e;
        }
    }

    private void triggerAblestackV2KPhase2MonitoringInBackground(String taskUuid) {
        if (StringUtils.isBlank(taskUuid)) {
            return;
        }
        if (!ablestackV2KPhase2MonitoringTasks.add(taskUuid)) {
            logger.debug("ablestack-v2k phase2 background monitor already running for task {}", taskUuid);
            return;
        }
        try {
            ablestackV2KPhase2MonitorExecutor.submit(new ManagedContextRunnable() {
                @Override
                protected void runInContext() {
                    try {
                        ImportVMTaskVO task = importVMTaskDao.findByUuid(taskUuid);
                        if (task == null || task.getVmId() != null || task.getState() != ImportVmTask.TaskState.Running) {
                            return;
                        }
                        HostVO convertHost = hostDao.findById(task.getConvertHostId());
                        if (convertHost == null || convertHost.getStatus() != Status.Up) {
                            throw new CloudRuntimeException(String.format(
                                    "Original conversion host for task %s is unavailable while monitoring phase2 completion", taskUuid));
                        }
                        AblestackV2KStatusAnswer completedStatus = waitForAblestackV2KPhase2Completion(task, convertHost);
                        ImportVMTaskVO latestTask = importVMTaskDao.findByUuid(taskUuid);
                        if (latestTask == null || latestTask.getVmId() != null || latestTask.getState() != ImportVmTask.TaskState.Running) {
                            return;
                        }
                        importVmTasksManager.updateImportVMTaskV2KStep(latestTask, ImportVmTask.V2KStep.Phase2_Completed);
                        if (isAblestackV2KCloudTarget(completedStatus)) {
                            completeAblestackV2KCloudTask(latestTask, completedStatus);
                        } else {
                            finalizeAblestackV2KTask(taskUuid);
                        }
                    } catch (RuntimeException e) {
                        logger.error(String.format("Error while monitoring ablestack-v2k phase2 completion for task %s", taskUuid), e);
                        ImportVMTaskVO latestTask = importVMTaskDao.findByUuid(taskUuid);
                        if (latestTask != null && latestTask.getVmId() == null && latestTask.getState() == ImportVmTask.TaskState.Running) {
                            String errorMessage = StringUtils.defaultIfBlank(e.getMessage(), "ablestack-v2k phase2 background monitoring failed");
                            String description = buildDescriptionWithV2KStatusPrefix(latestTask.getDescription(), errorMessage);
                            // Registration can be resumed with the same workdir and registered volumes.
                            if (!isV2KRegistrationOnly(latestTask)) {
                                cleanupAblestackV2KDomain(latestTask);
                            }
                            importVmTasksManager.updateImportVMTaskErrorState(latestTask, ImportVmTask.TaskState.Failed, description);
                        }
                    } finally {
                        ablestackV2KPhase2MonitoringTasks.remove(taskUuid);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            ablestackV2KPhase2MonitoringTasks.remove(taskUuid);
            throw new CloudRuntimeException(String.format("Could not start ablestack-v2k phase2 background monitor for task %s", taskUuid), e);
        }
    }

    private boolean isAblestackV2KCloudTarget(AblestackV2KStatusAnswer status) {
        return status != null && (StringUtils.equals(status.getTargetProvider(), ABLESTACK_CLOUD_TARGET_PROVIDER)
                || StringUtils.isNotBlank(status.getCloudVmId()));
    }

    private void completeAblestackV2KCloudTask(ImportVMTaskVO task, AblestackV2KStatusAnswer status) {
        String cloudVmUuid = status != null ? status.getCloudVmId() : null;
        if (StringUtils.isBlank(cloudVmUuid)) {
            throw new CloudRuntimeException(String.format("ablestack-v2k Cloud cutover completed for task %s but no Cloud VM id was recorded",
                    task.getUuid()));
        }
        UserVmVO importedVm = userVmDao.findByUuid(cloudVmUuid);
        if (importedVm == null) {
            throw new CloudRuntimeException(String.format("ablestack-v2k Cloud cutover returned VM id %s but the VM was not found", cloudVmUuid));
        }
        if (isV2KRegistrationOnly(task) && (!status.isRegistrationOnlyComplete() || importedVm.getState() != VirtualMachine.State.Stopped)) {
            throw new CloudRuntimeException("Mold registration only requires a verified registration of a stopped VM.");
        }
        markAblestackV2KTaskCompleted(task, importedVm.getId());
    }

    @Override
    public void finalizeAblestackV2KTask(String importVmTaskUuid) {
        if (StringUtils.isBlank(importVmTaskUuid)) {
            return;
        }
        if (!ablestackV2KImportFinalizationInProgressTasks.add(importVmTaskUuid)) {
            return;
        }
        try {
            ImportVMTaskVO task = importVMTaskDao.findByUuid(importVmTaskUuid);
            if (task == null || task.getVmId() != null || task.getState() != ImportVmTask.TaskState.Running) {
                return;
            }
            if (!StringUtils.equals(task.getV2kStep(), ImportVmTask.V2KStep.Phase2_Completed.name())) {
                return;
            }
            HostVO convertHost = hostDao.findById(task.getConvertHostId());
            try {
                UserVm importedVm = importAblestackV2KConvertedInstance(task, Collections.emptyMap());
                markAblestackV2KTaskCompleted(task, importedVm.getId());
                cleanupAblestackV2KDomain(task, convertHost);
            } catch (RuntimeException e) {
                logger.error(String.format("Error while finalizing ablestack-v2k import workflow for task %s", task.getUuid()), e);
                ImportVMTaskVO latestTask = importVMTaskDao.findById(task.getId());
                String errorMessage = StringUtils.defaultIfBlank(e.getMessage(), "ablestack-v2k finalization failed");
                String description = buildDescriptionWithV2KStatusPrefix(
                        latestTask != null ? latestTask.getDescription() : task.getDescription(), errorMessage);
                cleanupAblestackV2KDomain(latestTask != null ? latestTask : task, convertHost);
                importVmTasksManager.updateImportVMTaskErrorState(task, ImportVmTask.TaskState.Failed, description);
                throw e;
            }
        } finally {
            ablestackV2KImportFinalizationInProgressTasks.remove(importVmTaskUuid);
        }
    }

    protected AblestackV2KStatusAnswer waitForAblestackV2KPhase2Completion(ImportVMTaskVO task, HostVO convertHost) {
        long timeoutMs = TimeUnit.HOURS.toMillis(ConvertVmwareInstanceToKvmTimeout.value());
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            AblestackV2KStatusAnswer status = getAblestackV2KStatus(convertHost, task.getSourceVMName(), task.getWorkdir());
            if (status != null) {
                if (isFailedV2KMigrationState(status.getMigrationState())
                        && !"phase1".equalsIgnoreCase(status.getPhase())) {
                    throw new CloudRuntimeException(String.format("ablestack-v2k phase2 failed for task %s: %s / %s / %s",
                            task.getUuid(), status.getPhase(), status.getMigrationState(), status.getMigrationStep()));
                }
                if (isCompletedV2KMigrationState(status.getMigrationState())
                        && StringUtils.containsIgnoreCase(status.getPhase(), "phase2")) {
                    if (isV2KRegistrationOnly(task) && !status.isRegistrationOnlyComplete()) {
                        throw new CloudRuntimeException("The V2K worker did not confirm completion of Mold registration only.");
                    }
                    return status;
                }
            }
            sleepAblestackV2KStatusPoll(task.getUuid());
        }
        throw new CloudRuntimeException(String.format("Timed out waiting for ablestack-v2k phase2 completion for task %s", task.getUuid()));
    }

    protected AblestackV2KStatusAnswer getAblestackV2KStatus(HostVO host, String vmName, String workdir) {
        AblestackV2KStatusCommand statusCommand = new AblestackV2KStatusCommand(vmName, workdir);
        statusCommand.setWait(30);
        try {
            Answer answer = agentManager.send(host.getId(), statusCommand);
            if (!(answer instanceof AblestackV2KStatusAnswer) || !answer.getResult()) {
                logger.debug("Unable to retrieve ablestack-v2k status for VM {} on host {}: {}",
                        vmName, host.getName(), answer != null ? answer.getDetails() : "no answer");
                return null;
            }
            return (AblestackV2KStatusAnswer) answer;
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(String.format("Could not retrieve ablestack-v2k status for VM %s on host %s due to: %s",
                    vmName, host.getName(), e.getMessage()), e);
        }
    }

    protected UserVm importAblestackV2KConvertedInstance(ImportVMTaskVO task, Map<String, Long> dataDiskOfferingMapInPhase2Request) {
        if (task.getClusterId() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have destination cluster information", task.getUuid()));
        }
        if (task.getServiceOfferingId() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have service offering information", task.getUuid()));
        }

        Cluster cluster = basicAccessChecks(task.getClusterId());
        if (!cluster.getAllocationState().equals(Cluster.AllocationState.Enabled)) {
            throw new CloudRuntimeException(String.format("Cluster [%s] is not enabled.", cluster));
        }

        DataCenter zone = dataCenterDao.findById(task.getZoneId());
        if (zone == null) {
            throw new CloudRuntimeException(String.format("Unable to find zone %s for import task %s", task.getZoneId(), task.getUuid()));
        }

        Account owner = accountService.getActiveAccountById(task.getAccountId());
        if (owner == null) {
            throw new CloudRuntimeException(String.format("Unable to find owner account %s for import task %s", task.getAccountId(), task.getUuid()));
        }

        VMTemplateVO template = getTemplateForImportInstance(null, cluster.getHypervisorType());
        ServiceOfferingVO serviceOffering = getServiceOfferingForImportInstance(task.getServiceOfferingId(), owner, zone);
        String displayName = getDisplayNameForImportInstance(task.getDisplayName(), task.getSourceVMName());
        String hostName = getHostNameForImportInstance(null, cluster.getHypervisorType(), task.getSourceVMName(), displayName);

        Map<String, Long> nicNetworkMap = getTaskNicNetworkMap(task);
        Map<String, Network.IpAddresses> nicIpAddressMap = getTaskNicIpAddressMap(task);
        Map<String, String> details = getTaskServiceOfferingDetails(task);
        Map<String, Long> dataDiskOfferingMap = MapUtils.isNotEmpty(dataDiskOfferingMapInPhase2Request) ?
                dataDiskOfferingMapInPhase2Request : Collections.emptyMap();

        List<HostVO> hosts = resourceManager.listHostsInClusterByStatus(cluster.getId(), Status.Up);
        List<String> additionalNameFilters = getAdditionalNameFilters(cluster);
        List<String> managedVms = new ArrayList<>(additionalNameFilters);
        managedVms.addAll(getHostsManagedVms(hosts));
        StoragePoolVO targetStoragePool = task.getV2kTargetStoragePoolId() != null ? primaryDataStoreDao.findById(task.getV2kTargetStoragePoolId()) : null;
        if (MapUtils.isEmpty(dataDiskOfferingMap)) {
            dataDiskOfferingMap = getAutoDataDiskOfferingMapForAblestackV2K(task, owner, zone, cluster, hosts, managedVms, targetStoragePool);
        }

        UserVm importedVm;
        try {
            importedVm = importUnmanagedInstanceFromHypervisor(zone, cluster, hosts, additionalNameFilters,
                    template, task.getSourceVMName(), displayName, hostName, CallContext.current().getCallingAccount(), owner, task.getUserId(),
                    serviceOffering, dataDiskOfferingMap, nicNetworkMap, nicIpAddressMap, details, false, managedVms, false,
                    targetStoragePool);
        } catch (ResourceAllocationException e) {
            throw new CloudRuntimeException(String.format("Failed to reserve resources while importing converted KVM VM %s for task %s",
                    task.getSourceVMName(), task.getUuid()), e);
        }

        if (importedVm == null) {
            throw new CloudRuntimeException(String.format("Failed to import converted KVM VM %s for task %s",
                    task.getSourceVMName(), task.getUuid()));
        }
        return importedVm;
    }

    protected Map<String, String> getTaskServiceOfferingDetails(ImportVMTaskVO task) {
        Map<String, String> details = deserializeMap(task.getServiceOfferingDetails(), new TypeToken<Map<String, String>>() {
        }.getType());
        return details != null ? details : new HashMap<>();
    }

    protected Map<String, Long> getAutoDataDiskOfferingMapForAblestackV2K(ImportVMTaskVO task, Account owner, DataCenter zone, Cluster cluster,
                                                                           List<HostVO> hosts, List<String> managedVms, StoragePoolVO targetStoragePool) {
        UnmanagedInstanceTO convertedInstance = null;
        for (HostVO host : hosts) {
            HashMap<String, UnmanagedInstanceTO> unmanagedInstances = getUnmanagedInstancesForHost(host, task.getSourceVMName(), managedVms);
            if (MapUtils.isEmpty(unmanagedInstances)) {
                continue;
            }
            convertedInstance = unmanagedInstances.get(task.getSourceVMName());
            if (convertedInstance != null) {
                break;
            }
        }
        if (convertedInstance == null || CollectionUtils.isEmpty(convertedInstance.getDisks()) || convertedInstance.getDisks().size() <= 1) {
            return Collections.emptyMap();
        }

        List<UnmanagedInstanceTO.Disk> disks = new ArrayList<>(convertedInstance.getDisks());
        disks.sort((left, right) -> {
            Integer leftPosition = left != null ? left.getPosition() : null;
            Integer rightPosition = right != null ? right.getPosition() : null;
            if (leftPosition == null && rightPosition == null) {
                return 0;
            }
            if (leftPosition == null) {
                return 1;
            }
            if (rightPosition == null) {
                return -1;
            }
            return Integer.compare(leftPosition, rightPosition);
        });
        UnmanagedInstanceTO.Disk rootDisk = disks.get(0);

        Map<String, Long> autoSelectedDataDiskOfferingMap = new HashMap<>();
        for (UnmanagedInstanceTO.Disk disk : disks) {
            if (disk == rootDisk) {
                continue;
            }
            Long diskOfferingId = getAutoMatchedDiskOfferingIdForAblestackV2KDataDisk(task, disk, owner, zone, cluster, targetStoragePool);
            autoSelectedDataDiskOfferingMap.put(disk.getDiskId(), diskOfferingId);
        }
        logger.info("Auto-selected {} data disk offering mappings for ablestack-v2k task {}",
                autoSelectedDataDiskOfferingMap.size(), task.getUuid());
        return autoSelectedDataDiskOfferingMap;
    }

    protected Long getAutoMatchedDiskOfferingIdForAblestackV2KDataDisk(ImportVMTaskVO task, UnmanagedInstanceTO.Disk disk, Account owner,
                                                                       DataCenter zone, Cluster cluster, StoragePoolVO targetStoragePool) {
        List<DiskOfferingVO> offerings = diskOfferingDao.listAllActiveAndNonComputeDiskOfferings();
        if (CollectionUtils.isEmpty(offerings)) {
            throw new CloudRuntimeException(String.format("No active disk offerings found while auto-assigning offering for data disk %s in task %s",
                    disk.getDiskId(), task.getUuid()));
        }

        long diskSize = ObjectUtils.defaultIfNull(disk.getCapacity(), 0L);
        List<DiskOfferingVO> fixedOfferings = offerings.stream()
                .filter(offering -> offering != null && !offering.isCustomized() && offering.getDiskSize() >= diskSize)
                .sorted((left, right) -> Long.compare(left.getDiskSize(), right.getDiskSize()))
                .collect(Collectors.toList());
        List<DiskOfferingVO> customizedOfferings = offerings.stream()
                .filter(offering -> offering != null && offering.isCustomized())
                .collect(Collectors.toList());

        List<DiskOfferingVO> orderedCandidates = new ArrayList<>(fixedOfferings);
        orderedCandidates.addAll(customizedOfferings);
        List<String> rejectedReasons = new ArrayList<>();

        for (DiskOfferingVO candidate : orderedCandidates) {
            try {
                if (targetStoragePool != null) {
                    checkConvertedDiskOfferingForTargetStoragePool(task, disk, candidate, owner, zone, targetStoragePool);
                } else {
                    List<Reserver> candidateReservations = new ArrayList<>();
                    try {
                        checkUnmanagedDiskAndOfferingForImport(task.getSourceVMName(), disk, candidate, null, owner, zone, cluster, false, candidateReservations);
                    } finally {
                        ReservationHelper.closeAll(candidateReservations);
                    }
                }
                return candidate.getId();
            } catch (Exception e) {
                String reason = String.format("%s: %s", e.getClass().getSimpleName(),
                        StringUtils.defaultIfBlank(e.getMessage(), e.getClass().getSimpleName()));
                rejectedReasons.add(String.format("%s(%s)", candidate.getUuid(), reason));
                logger.debug("Skipping auto-selection candidate disk offering {} for disk {} in task {} due to: {}",
                        candidate.getUuid(), disk.getDiskId(), task.getUuid(), reason);
            }
        }
        int maxReasons = 5;
        String rejectedSummary = rejectedReasons.stream().limit(maxReasons).collect(Collectors.joining(" | "));
        if (rejectedReasons.size() > maxReasons) {
            rejectedSummary = rejectedSummary + String.format(" | ... and %d more", rejectedReasons.size() - maxReasons);
        }
        throw new CloudRuntimeException(String.format("Unable to auto-select disk offering for data disk %s (size=%s) in %s task %s. Rejected offerings: %s",
                disk.getDiskId(), disk.getCapacity(), getImportTaskMigrationToolLabel(task), task.getUuid(),
                StringUtils.defaultIfBlank(rejectedSummary, "none")));
    }

    private void checkConvertedDiskOfferingForTargetStoragePool(ImportVMTaskVO task, UnmanagedInstanceTO.Disk disk, DiskOfferingVO diskOffering,
                                                                Account owner, DataCenter zone, StoragePoolVO targetStoragePool) {
        if (diskOffering == null) {
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR,
                    String.format("Disk offering candidate is null while importing task %s", task.getUuid()));
        }
        accountService.checkAccess(owner, diskOffering, zone);
        long diskSize = ObjectUtils.defaultIfNull(disk.getCapacity(), 0L);
        if (!diskOffering.isCustomized() && diskOffering.getDiskSize() < diskSize) {
            throw new InvalidParameterValueException(String.format("Disk offering %s size is smaller than data disk %s",
                    diskOffering.getUuid(), disk.getDiskId()));
        }
        if (!volumeApiService.doesStoragePoolSupportDiskOffering(targetStoragePool, diskOffering)) {
            throw new InvalidParameterValueException(String.format("Disk offering %s is not compatible with target storage pool %s",
                    diskOffering.getUuid(), targetStoragePool.getUuid()));
        }
    }

    private String getImportTaskMigrationToolLabel(ImportVMTaskVO task) {
        if (task == null || StringUtils.isBlank(task.getMigrationTool())) {
            return "ablestack-v2k";
        }
        return task.getMigrationTool();
    }

    private boolean isFailedV2KMigrationState(String migrationState) {
        String state = StringUtils.lowerCase(StringUtils.trimToEmpty(migrationState));
        return state.contains("fail") || state.contains("error") || state.contains("abort") || state.contains("cancel");
    }

    private boolean isCompletedV2KMigrationState(String migrationState) {
        String state = StringUtils.lowerCase(StringUtils.trimToEmpty(migrationState));
        return state.contains("complete") || state.contains("success") || "done".equals(state) || "finished".equals(state);
    }

    protected void sleepAblestackV2KStatusPoll(String taskUuid) {
        try {
            Thread.sleep(ABLESTACK_V2K_STATUS_POLL_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloudRuntimeException(String.format("Interrupted while waiting for ablestack-v2k status on task %s", taskUuid), e);
        }
    }

    private void validateAblestackV2KTargetStoragePool(ServiceOfferingVO serviceOffering, StoragePoolVO storagePool) {
        String serviceOfferingTags = getServiceOfferingStorageTags(serviceOffering);
        if (StringUtils.isBlank(serviceOfferingTags)) {
            return;
        }
        if (!volumeApiService.doesStoragePoolSupportDiskOfferingTags(storagePool, serviceOfferingTags)) {
            String msg = String.format("Service offering %s storage tags are not compatible with selected storage pool %s for ablestack-v2k conversion",
                    serviceOffering.getUuid(), storagePool.getUuid());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }
    }

    private String getServiceOfferingStorageTags(ServiceOfferingVO serviceOffering) {
        if (serviceOffering == null || serviceOffering.getDiskOfferingId() == null) {
            return null;
        }
        DiskOfferingVO diskOffering = diskOfferingDao.findById(serviceOffering.getDiskOfferingId());
        if (diskOffering == null) {
            String msg = String.format("Cannot find disk offering with ID %s that belongs to the service offering %s",
                    serviceOffering.getDiskOfferingId(), serviceOffering.getName());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }
        return diskOffering.getTags();
    }

    private DataStoreTO getPrimaryStorageLocationTO(StoragePoolVO storagePool) {
        DataStore dataStore = dataStoreManager.getPrimaryDataStore(storagePool.getId());
        if (dataStore == null) {
            String msg = String.format("Cannot resolve primary datastore for storage pool %s (%s) used by ablestack-v2k conversion",
                    storagePool.getName(), storagePool.getUuid());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }
        DataStoreTO dataStoreTO = dataStore.getTO();
        if (dataStoreTO == null) {
            String msg = String.format("Primary datastore TO is null for storage pool %s (%s) used by ablestack-v2k conversion",
                    storagePool.getName(), storagePool.getUuid());
            logger.error(msg);
            throw new CloudRuntimeException(msg);
        }
        return dataStoreTO;
    }

    private AblestackV2KTargetStoragePlan resolveAblestackV2KTargetStoragePlan(String vmName,
                                                                               UnmanagedInstanceTO sourceVmwareInstance,
                                                                               DataStoreTO targetStorageLocation,
                                                                               Date importTaskCreatedTime) {
        return new AblestackV2KTargetStorageResolver(gson).resolve(vmName, sourceVmwareInstance, targetStorageLocation, importTaskCreatedTime);
    }

    protected String getAblestackV2KTargetFormat(DataStoreTO targetStorageLocation) {
        return new AblestackV2KTargetStorageResolver(gson).getTargetFormat(targetStorageLocation);
    }

    protected String getAblestackV2KTargetStorage(DataStoreTO targetStorageLocation) {
        return new AblestackV2KTargetStorageResolver(gson).getTargetStorage(targetStorageLocation);
    }

    protected String getAblestackN2KNfsHost(String prismEndpoint) {
        if (StringUtils.isBlank(prismEndpoint)) {
            return null;
        }
        String trimmedEndpoint = StringUtils.trim(prismEndpoint);
        String endpointWithScheme = StringUtils.startsWithIgnoreCase(trimmedEndpoint, "http://") ||
                StringUtils.startsWithIgnoreCase(trimmedEndpoint, "https://") ? trimmedEndpoint : "nfs://" + trimmedEndpoint;
        try {
            URI uri = new URI(endpointWithScheme);
            String host = uri.getHost();
            if (StringUtils.isBlank(host)) {
                throw new URISyntaxException(trimmedEndpoint, "missing host");
            }
            return host;
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new CloudRuntimeException("Invalid Nutanix Prism endpoint for NFS source host resolution: " + prismEndpoint, e);
        }
    }

    protected String getAblestackN2KStoredExplicitNfsHost(Map<String, String> sourceContext, String prismEndpoint) {
        String nfsHost = sourceContext != null ? StringUtils.trimToNull(sourceContext.get("nfsHost")) : null;
        if (StringUtils.isBlank(nfsHost)) {
            return null;
        }
        String prismHost = getAblestackN2KNfsHost(prismEndpoint);
        if (StringUtils.equalsIgnoreCase(nfsHost, prismHost)) {
            return null;
        }
        return nfsHost;
    }

    protected String buildAblestackV2KTargetMapJson(String vmName, UnmanagedInstanceTO sourceVmwareInstance,
                                                    DataStoreTO targetStorageLocation, Date importTaskCreatedTime) {
        return new AblestackV2KTargetStorageResolver(gson).buildTargetMapJson(vmName, sourceVmwareInstance,
                targetStorageLocation, importTaskCreatedTime);
    }

    private String getAblestackV2KTargetDiskTimestamp(Date importTaskCreatedTime, String vmName) {
        if (importTaskCreatedTime == null) {
            throw new CloudRuntimeException(String.format("Import VM task created timestamp is null while building ablestack-v2k target map for VM %s",
                    vmName));
        }
        return DateUtil.getDateDisplayString(TimeZone.getDefault(), importTaskCreatedTime, ABLESTACK_V2K_TARGET_DISK_TIMESTAMP_FORMAT);
    }

    private ImportVMTaskVO getImportTaskWithCreatedTimestamp(ImportVmTask importVMTask, String vmName) {
        if (importVMTask == null) {
            throw new CloudRuntimeException(String.format("Import VM task is null while preparing ablestack-v2k conversion for VM %s", vmName));
        }
        ImportVMTaskVO persistedTask = importVMTaskDao.findById(importVMTask.getId());
        if (persistedTask == null) {
            throw new CloudRuntimeException(String.format("Unable to find persisted import VM task with ID %s while preparing ablestack-v2k conversion for VM %s",
                    importVMTask.getId(), vmName));
        }
        if (persistedTask.getCreated() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have created timestamp required for stable ablestack-v2k target disk naming",
                    persistedTask.getUuid()));
        }
        return persistedTask;
    }

    protected String getAblestackV2KWorkingDirectory(String vmName) {
        return "/var/lib/libvirt/images" + File.separator + vmName;
    }

    private Storage.StoragePoolType getAblestackV2KPoolType(DataStoreTO targetStorageLocation) {
        if (!(targetStorageLocation instanceof PrimaryDataStoreTO)) {
            throw new CloudRuntimeException("Ablestack-v2k conversion requires a primary datastore target");
        }
        return ((PrimaryDataStoreTO) targetStorageLocation).getPoolType();
    }

    private String getAblestackV2KRbdPoolName(DataStoreTO targetStorageLocation) {
        PrimaryDataStoreTO primaryDataStoreTO = (PrimaryDataStoreTO) targetStorageLocation;
        String poolName = StringUtils.defaultIfBlank(primaryDataStoreTO.getPath(), primaryDataStoreTO.getUuid());
        return StringUtils.removeStart(poolName, File.separator);
    }

    String validateN2KGuestConfigurationMode(ImportUnmanagedInstanceForAblestackN2KCmd cmd, ImportVMTaskVO task) {
        String requested = cmd.getGuestConfigurationMode();
        String preserve = ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_PRESERVE;
        String registerOnly = ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_REGISTER_ONLY;
        if (requested != null && !StringUtils.equalsAny(requested, preserve, registerOnly)) {
            throw new InvalidParameterValueException("guestconfigurationmode must be preserve or registeronly");
        }
        String stored = task == null ? preserve : AblestackV2KTargetStoragePlan.guestConfigurationMode(task.getTargetContextJson());
        if (task != null && requested != null && !stored.equals(requested)) {
            throw new InvalidParameterValueException("Guest configuration mode cannot change for an existing Nutanix import task");
        }
        String mode = task == null ? StringUtils.defaultIfBlank(requested, preserve) : stored;
        Boolean keepPower = cmd.getKeepSourceVmRunning();
        if (Boolean.TRUE.equals(keepPower) && !registerOnly.equals(mode)) {
            throw new InvalidParameterValueException("Keeping the Nutanix source powered requires Mold registration only");
        }
        if (task != null && keepPower != null && keepPower != AblestackV2KTargetStoragePlan.keepSourceVmRunning(task.getTargetContextJson())) {
            throw new InvalidParameterValueException("Source power policy cannot change for an existing Nutanix import task");
        }
        if (registerOnly.equals(mode) && (cmd.hasSourceGuestConfigurationInput() || Boolean.TRUE.equals(cmd.getRequestedStartTargetVm()))) {
            throw new InvalidParameterValueException("Mold registration only does not accept guest credentials or starttargetvm=true");
        }
        return mode;
    }

    protected void startAblestackN2KVmImport(ImportUnmanagedInstanceForAblestackN2KCmd cmd) {
        if (sourceProfiles != null) sourceProfiles.bind(cmd, cmd.getImportVmTaskId());
        if (StringUtils.isNotBlank(cmd.getImportVmTaskId()) && StringUtils.equalsIgnoreCase(cmd.getTaskAction(), TASK_ACTION_RESUME)) {
            resumeAblestackN2KVmImport(cmd);
            return;
        }
        if (StringUtils.isNotBlank(cmd.getImportVmTaskId()) && StringUtils.equalsIgnoreCase(cmd.getTaskAction(), TASK_ACTION_RETRY_FROM_START)) {
            retryAblestackN2KVmImportFromStart(cmd);
            return;
        }
        if (StringUtils.equalsIgnoreCase(cmd.getSplitMode(), "phase2") && StringUtils.isNotBlank(cmd.getImportVmTaskId())) {
            continueAblestackN2KVmImport(cmd);
            return;
        }
        if (!StringUtils.equalsIgnoreCase(cmd.getSplitMode(), "phase1") && !StringUtils.equalsIgnoreCase(cmd.getSplitMode(), "full")) {
            throw new InvalidParameterValueException("ablestack-n2k initial import supports split=phase1 or split=full");
        }
        String guestMode = validateN2KGuestConfigurationMode(cmd, null);
        if (!StringUtils.equalsIgnoreCase(cmd.getSourceApi(), "v3")) {
            throw new InvalidParameterValueException("ablestack-n2k Cloud-managed execution currently requires sourceapi=v3");
        }
        if (!StringUtils.equalsIgnoreCase(cmd.getImportSource(), ImportSource.EXTERNAL.toString()) && !StringUtils.equalsIgnoreCase(cmd.getImportSource(), "nutanix")) {
            throw new InvalidParameterValueException("importsource must be external or nutanix for importUnmanagedInstanceForAblestackN2K");
        }
        if (StringUtils.isAnyBlank(cmd.getHost(), cmd.getUsername(), cmd.getPassword())) {
            throw new InvalidParameterValueException("Nutanix Prism host, username and password are required for ablestack-n2k phase1");
        }

        basicParametersCheckForImportInstance(cmd.getName(), cmd.getDomainId(), cmd.getAccountName());

        final String instanceName = cmd.getName();
        Cluster cluster = basicAccessChecks(cmd.getClusterId());
        if (!cluster.getAllocationState().equals(Cluster.AllocationState.Enabled)) {
            throw new InvalidParameterValueException(String.format("Cluster [%s] is not enabled.", cluster));
        }

        final DataCenter zone = dataCenterDao.findById(cluster.getDataCenterId());
        final Account owner = accountService.getActiveAccountById(cmd.getEntityOwnerId());
        long userId = getUserIdForImportInstance(owner);

        ServiceOfferingVO serviceOffering = getServiceOfferingForImportInstance(cmd.getServiceOfferingId(), owner, zone);
        String displayName = getDisplayNameForImportInstance(cmd.getDisplayName(), instanceName);
        String hostName = getHostNameForImportInstance(cmd.getHostName(), cluster.getHypervisorType(), instanceName, displayName);
        checkVmwareInstanceNameForImportInstance(cluster.getHypervisorType(), instanceName, hostName, zone);
        Map<String, Long> nicNetworkMap = cmd.getNicNetworkList();
        Map<String, Network.IpAddresses> nicIpAddressMap = cmd.getNicIpAddressList();
        Map<String, String> serviceOfferingDetails = cmd.getDetails();

        ActionEventUtils.onStartedActionEvent(userId, owner.getId(), EventTypes.EVENT_VM_IMPORT,
                cmd.getEventDescription(), null, null, true, 0);
        try {
            startNutanixToKvmConversionWithAblestackN2K(zone, cluster, instanceName, displayName, hostName, owner, userId,
                    serviceOffering, nicNetworkMap, nicIpAddressMap, serviceOfferingDetails, cmd, guestMode, cmd.isForced());
            ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_INFO, EventTypes.EVENT_VM_IMPORT,
                    cmd.getEventDescription(), null, ApiCommandResourceType.VirtualMachine.toString(), 0);
        } catch (RuntimeException e) {
            ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_ERROR, EventTypes.EVENT_VM_IMPORT,
                    cmd.getEventDescription(), null, null, 0);
            throw e;
        }
    }

    private void startNutanixToKvmConversionWithAblestackN2K(DataCenter zone, Cluster destinationCluster,
                                                             String sourceVMName, String displayName, String hostName,
                                                             Account owner, long userId,
                                                             ServiceOfferingVO serviceOffering,
                                                             Map<String, Long> nicNetworkMap,
                                                             Map<String, Network.IpAddresses> nicIpAddressMap,
                                                             Map<String, String> serviceOfferingDetails,
                                                             ImportUnmanagedInstanceForAblestackN2KCmd cmd,
                                                             String guestMode, boolean forced) {
        ImportVmTask importVMTask = null;
        try {
            HostVO convertHost = selectKVMHostForConversionInCluster(destinationCluster, cmd.getConvertInstanceHostId(), false);
            HostVO importHost = convertHost;
            logger.debug("The host {} is selected to execute the ablestack-n2k conversion of the instance {} from Nutanix to KVM",
                    convertHost, sourceVMName);

            StoragePoolVO targetStoragePool = selectAblestackV2KTargetStoragePool(
                    destinationCluster, convertHost, importHost, serviceOffering, cmd.getConvertStoragePoolId());
            DataStoreTO targetStorageLocation = getPrimaryStorageLocationTO(targetStoragePool);

            NutanixSourceAdapter.NutanixVmInventory inventory = sourceAdapter(cmd.getBoundSourceCredential()).listVms(cmd.getHost(), cmd.getUsername(),
                    cmd.getPassword(), cmd.getSourceApi(), cmd.isInsecure());
            UnmanagedInstanceTO sourceNutanixInstance = findNutanixSourceInstance(inventory, sourceVMName);
            checkNetworkingBeforeConvertingVmwareInstance(zone, owner, displayName, hostName, sourceNutanixInstance,
                    nicNetworkMap, nicIpAddressMap, forced);

            importVMTask = importVmTasksManager.createImportVMTaskRecord(zone, owner, userId, displayName, cmd.getHost(), "Nutanix",
                    sourceVMName, convertHost, importHost);
            ImportVMTaskVO persistedImportTask = getImportTaskWithCreatedTimestamp(importVMTask, sourceVMName);
            importVMTask = persistedImportTask;
            importVmTasksManager.storeImportVMTaskSourceCredential(persistedImportTask, ImportVmTask.SourceProvider.Nutanix.getValue(),
                    "basic", cmd.getHost(), cmd.getUsername(), cmd.getPassword());

            AblestackV2KTargetStoragePlan targetStoragePlan = resolveAblestackV2KTargetStoragePlan(sourceVMName,
                    sourceNutanixInstance, targetStorageLocation, persistedImportTask.getCreated());
            String workdir = buildAblestackN2KWorkdir(sourceVMName, persistedImportTask.getCreated());
            String nfsHost = null;
            long retentionSeconds = getAblestackN2KRetentionSeconds(cmd, null);
            Map<String, String> sourceContext = new LinkedHashMap<>();
            sourceContext.put("sourceApi", cmd.getSourceApi());
            sourceContext.put("resolvedSourceApi", inventory.getSourceApi());
            boolean startTargetVm = !ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_REGISTER_ONLY.equals(guestMode)
                    && getAblestackN2KStartTargetVm(cmd, sourceContext);
            sourceContext.put("insecure", Boolean.toString(cmd.isInsecure()));
            sourceContext.put("retentionSeconds", Long.toString(retentionSeconds));
            sourceContext.put("startTargetVm", Boolean.toString(startTargetVm));
            importVmTasksManager.updateImportVMTaskN2KContext(importVMTask, destinationCluster.getId(), serviceOffering.getId(),
                    targetStoragePool.getId(), cmd.getHost(), cmd.getSourceApi(), gson.toJson(sourceNutanixInstance),
                    serviceOfferingDetails, buildNicSelectionMap(nicNetworkMap, nicIpAddressMap, sourceNutanixInstance, forced), targetStoragePlan.getTargetProfile(),
                    targetStoragePlan.getTargetFormat(), targetStoragePlan.getTargetStorage(), displayName, workdir,
                    cmd.getSplitMode(), gson.toJson(sourceContext),
                    importTargetContext(targetStoragePlan, guestMode, Boolean.TRUE.equals(cmd.getKeepSourceVmRunning()), cmd, owner, sourceNutanixInstance, null));
            // The timestamp lookup returned a separate VO before the context was persisted.
            persistedImportTask.setNicNetworkMap(((ImportVMTaskVO) importVMTask).getNicNetworkMap());
            importVmTasksManager.updateImportVMTaskV2KStep(importVMTask, ImportVmTask.V2KStep.Phase1_In_Progress);
            startNutanixInstanceToKVMUsingAblestackN2K(sourceVMName, sourceNutanixInstance, convertHost, targetStorageLocation, cmd.getHost(),
                    cmd.getUsername(), cmd.getPassword(), cmd.getSplitMode(), cmd.getSourceApi(), cmd.isInsecure(), workdir,
                    nfsHost, targetStoragePlan, persistedImportTask, zone, owner, serviceOffering, targetStoragePool, nicNetworkMap,
                    hostName, displayName, retentionSeconds, false, startTargetVm, getSourceGuestCredentials(cmd), cmd.getBoundSourceCredential());
            if (StringUtils.equalsIgnoreCase(cmd.getSplitMode(), "full")) {
                AblestackN2KStatusAnswer status = refreshImportVMTaskWithAblestackN2KStatus(persistedImportTask, convertHost);
                importVmTasksManager.updateImportVMTaskV2KStep(persistedImportTask, ImportVmTask.V2KStep.Phase2_Completed);
                completeOrFinalizeAblestackN2KTask(persistedImportTask, status);
            }
        } catch (CloudRuntimeException e) {
            logger.error(String.format("Error starting ablestack-n2k conversion for VM: %s", e.getMessage()), e);
            if (importVMTask != null) {
                importVmTasksManager.updateImportVMTaskErrorState(importVMTask, ImportVmTask.TaskState.Failed, e.getMessage());
            }
            throw new ServerApiException(ApiErrorCode.INTERNAL_ERROR, e.getMessage());
        }
    }

    protected void continueAblestackN2KVmImport(ImportUnmanagedInstanceForAblestackN2KCmd cmd) {
        ImportVMTaskVO task = importVMTaskDao.findByUuid(cmd.getImportVmTaskId());
        if (task == null) {
            throw new InvalidParameterValueException(String.format("Unable to find import VM task with ID %s", cmd.getImportVmTaskId()));
        }
        if (!StringUtils.equals(task.getMigrationTool(), ImportVmTask.MigrationTool.AblestackN2K.getValue())) {
            throw new InvalidParameterValueException(String.format("Import VM task %s is not an ablestack-n2k task", cmd.getImportVmTaskId()));
        }
        String guestMode = validateN2KGuestConfigurationMode(cmd, task);
        HostVO convertHost = hostDao.findById(task.getConvertHostId());
        if (convertHost == null || convertHost.getStatus() != Status.Up) {
            throw new CloudRuntimeException(String.format("Original conversion host for task %s is unavailable", cmd.getImportVmTaskId()));
        }
        task = ensureAblestackN2KTaskReadyForPhase2(cmd.getImportVmTaskId(), task, convertHost);
        if (task.getV2kTargetStoragePoolId() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have a stored ablestack-n2k target storage pool", cmd.getImportVmTaskId()));
        }
        StoragePoolVO targetStoragePool = primaryDataStoreDao.findById(task.getV2kTargetStoragePoolId());
        if (targetStoragePool == null) {
            throw new CloudRuntimeException(String.format("Unable to find stored target storage pool for import VM task %s", cmd.getImportVmTaskId()));
        }

        ServiceOfferingVO serviceOffering = task.getServiceOfferingId() != null ? serviceOfferingDao.findById(task.getServiceOfferingId()) : null;
        DataCenter zone = dataCenterDao.findById(task.getZoneId());
        Account owner = accountService.getActiveAccountById(task.getAccountId());
        Map<String, Long> nicNetworkMap = getTaskNicNetworkMap(task);
        String targetVmName = StringUtils.defaultIfBlank(task.getTargetVMName(), task.getDisplayName());
        Map<String, String> sourceContext = getTaskSourceContextMap(task);
        long retentionSeconds = getAblestackN2KRetentionSeconds(cmd, sourceContext);
        boolean startTargetVm = !ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_REGISTER_ONLY.equals(guestMode)
                && getAblestackN2KStartTargetVm(cmd, sourceContext);
        sourceContext.put("retentionSeconds", Long.toString(retentionSeconds));
        sourceContext.put("startTargetVm", Boolean.toString(startTargetVm));

        ImportVmTaskSourceCredential storedCredential = importVmTasksManager.getImportVMTaskSourceCredential(task);
        String prismEndpoint = StringUtils.defaultIfBlank(cmd.getHost(), task.getSourceEndpoint());
        String username = cmd.getUsername();
        String password = cmd.getPassword();
        if (storedCredential != null) {
            prismEndpoint = StringUtils.defaultIfBlank(prismEndpoint, storedCredential.getEndpoint());
            username = StringUtils.defaultIfBlank(username, storedCredential.getUsername());
            password = StringUtils.defaultIfBlank(password, storedCredential.getPassword());
        }
        if (StringUtils.isAnyBlank(prismEndpoint, username, password)) {
            throw new InvalidParameterValueException(
                    "For ablestack-n2k phase2, Prism endpoint/username/password are required either in the request or encrypted import VM task credential context");
        }
        if (StringUtils.isNotBlank(cmd.getPassword())) {
            importVmTasksManager.storeImportVMTaskSourceCredential(task, ImportVmTask.SourceProvider.Nutanix.getValue(), "basic",
                    prismEndpoint, username, password);
        }

        try {
            importVmTasksManager.updateImportVMTaskV2KStep(task, ImportVmTask.V2KStep.Phase2_In_Progress);
            DataStoreTO targetStorageLocation = getPrimaryStorageLocationTO(targetStoragePool);
            UnmanagedInstanceTO sourceInstance = getNutanixSourceInstanceForTask(task, prismEndpoint, username, password, cmd.isInsecure(), cmd.getBoundSourceCredential());
            AblestackV2KTargetStoragePlan targetStoragePlan = resolveAblestackV2KTargetStoragePlan(task.getSourceVMName(),
                    sourceInstance, targetStorageLocation, task.getCreated());
            String nfsHost = null;
            startNutanixInstanceToKVMUsingAblestackN2K(task.getSourceVMName(), sourceInstance, convertHost, targetStorageLocation,
                    prismEndpoint, username, password, "phase2", "v3", cmd.isInsecure(), task.getWorkdir(), nfsHost,
                    targetStoragePlan, task, zone, owner, serviceOffering, targetStoragePool, nicNetworkMap, targetVmName, targetVmName,
                    retentionSeconds, false, startTargetVm, getSourceGuestCredentials(cmd), cmd.getBoundSourceCredential());
            triggerAblestackN2KPhase2MonitoringInBackground(task.getUuid());
        } catch (RuntimeException e) {
            logger.error(String.format("Error while executing ablestack-n2k phase2 workflow for task %s", task.getUuid()), e);
            cleanupAblestackN2KWorkdir(task, convertHost);
            task.setMigrationStep("phase2_failed");
            importVmTasksManager.updateImportVMTaskErrorState(task, ImportVmTask.TaskState.Failed,
                    StringUtils.defaultIfBlank(e.getMessage(), "ablestack-n2k phase2 workflow failed"));
            throw e;
        }
    }

    private ImportVMTaskVO ensureAblestackN2KTaskReadyForPhase2(String taskUuid, ImportVMTaskVO task, HostVO convertHost) {
        if (isAblestackN2KTaskReadyForPhase2(task)) {
            return task;
        }

        refreshImportVMTaskWithAblestackN2KStatus(task, convertHost);
        ImportVMTaskVO latestTask = importVMTaskDao.findById(task.getId());
        if (latestTask != null) {
            task = latestTask;
        }
        if (isAblestackN2KTaskReadyForPhase2(task)) {
            return task;
        }

        throw new InvalidParameterValueException(String.format(
                "Import VM task %s is not ready for phase2 execution. Current state: v2kStep=%s, phase=%s, migrationState=%s, migrationStep=%s, workdir=%s",
                taskUuid, task != null ? task.getV2kStep() : null, task != null ? task.getCurrentPhase() : null,
                task != null ? task.getMigrationState() : null, task != null ? task.getMigrationStep() : null,
                task != null ? task.getWorkdir() : null));
    }

    private boolean isAblestackN2KTaskReadyForPhase2(ImportVMTaskVO task) {
        if (task == null) {
            return false;
        }
        if (StringUtils.equals(task.getV2kStep(), ImportVmTask.V2KStep.Phase1_Completed.name())) {
            return true;
        }
        if (StringUtils.equalsIgnoreCase(task.getCurrentPhase(), ImportVmTask.MigrationPhase.Phase1.getValue()) &&
                StringUtils.equalsIgnoreCase(task.getMigrationState(), ImportVmTask.MigrationState.Completed.getValue())) {
            return true;
        }
        if (StringUtils.containsIgnoreCase(task.getMigrationStep(), ImportVmTask.V2KStep.Phase1_Completed.name()) ||
                StringUtils.containsIgnoreCase(task.getMigrationStep(), "phase1_done")) {
            return true;
        }
        String description = StringUtils.defaultString(task.getDescription());
        return StringUtils.containsIgnoreCase(description, "[N2K] PHASE: phase1") &&
                (StringUtils.containsIgnoreCase(description, "STATE: completed") ||
                        StringUtils.containsIgnoreCase(description, "STATE: done"));
    }

    protected void resumeAblestackN2KVmImport(ImportUnmanagedInstanceForAblestackN2KCmd cmd) {
        reenterAblestackN2KVmImport(cmd, true);
    }

    protected void retryAblestackN2KVmImportFromStart(ImportUnmanagedInstanceForAblestackN2KCmd cmd) {
        reenterAblestackN2KVmImport(cmd, false);
    }

    private void reenterAblestackN2KVmImport(ImportUnmanagedInstanceForAblestackN2KCmd cmd, boolean resume) {
        ImportVMTaskVO task = importVMTaskDao.findByUuid(cmd.getImportVmTaskId());
        if (task == null) {
            throw new InvalidParameterValueException(String.format("Unable to find import VM task with ID %s", cmd.getImportVmTaskId()));
        }
        if (!StringUtils.equals(task.getMigrationTool(), ImportVmTask.MigrationTool.AblestackN2K.getValue())) {
            throw new InvalidParameterValueException(String.format("Import VM task %s is not an ablestack-n2k task", cmd.getImportVmTaskId()));
        }
        String guestMode = validateN2KGuestConfigurationMode(cmd, task);
        if (resume && StringUtils.isBlank(task.getWorkdir())) {
            throw new InvalidParameterValueException(String.format("Import VM task %s does not have a workdir to resume", cmd.getImportVmTaskId()));
        }
        HostVO convertHost = hostDao.findById(task.getConvertHostId());
        if (convertHost == null || convertHost.getStatus() != Status.Up) {
            throw new CloudRuntimeException(String.format("Original conversion host for task %s is unavailable", cmd.getImportVmTaskId()));
        }
        if (task.getV2kTargetStoragePoolId() == null) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not have a stored ablestack-n2k target storage pool", cmd.getImportVmTaskId()));
        }
        StoragePoolVO targetStoragePool = primaryDataStoreDao.findById(task.getV2kTargetStoragePoolId());
        if (targetStoragePool == null) {
            throw new CloudRuntimeException(String.format("Unable to find stored target storage pool for import VM task %s", cmd.getImportVmTaskId()));
        }

        ImportVmTaskSourceCredential storedCredential = importVmTasksManager.getImportVMTaskSourceCredential(task);
        String prismEndpoint = StringUtils.defaultIfBlank(cmd.getHost(), task.getSourceEndpoint());
        String username = cmd.getUsername();
        String password = cmd.getPassword();
        if (storedCredential != null) {
            prismEndpoint = StringUtils.defaultIfBlank(prismEndpoint, storedCredential.getEndpoint());
            username = StringUtils.defaultIfBlank(username, storedCredential.getUsername());
            password = StringUtils.defaultIfBlank(password, storedCredential.getPassword());
        }
        if (StringUtils.isAnyBlank(prismEndpoint, username, password)) {
            throw new InvalidParameterValueException(
                    "Prism endpoint/username/password are required either in the request or encrypted import VM task credential context");
        }
        if (StringUtils.isNotBlank(cmd.getPassword())) {
            importVmTasksManager.storeImportVMTaskSourceCredential(task, ImportVmTask.SourceProvider.Nutanix.getValue(), "basic",
                    prismEndpoint, username, password);
        }

        ServiceOfferingVO serviceOffering = task.getServiceOfferingId() != null ? serviceOfferingDao.findById(task.getServiceOfferingId()) : null;
        DataCenter zone = dataCenterDao.findById(task.getZoneId());
        Account owner = accountService.getActiveAccountById(task.getAccountId());
        Map<String, Long> nicNetworkMap = getTaskNicNetworkMap(task);
        String targetVmName = StringUtils.defaultIfBlank(task.getTargetVMName(), task.getDisplayName());
        String splitMode = resume ? getAblestackTaskResumeSplitMode(task) : "phase1";
        Date taskRunDate = resume ? task.getCreated() : DateUtil.now();
        String workdir = resume ? task.getWorkdir() : buildAblestackN2KWorkdir(task.getSourceVMName(), taskRunDate);
        Map<String, String> sourceContext = getTaskSourceContextMap(task);
        String sourceApi = StringUtils.defaultIfBlank(cmd.getSourceApi(), StringUtils.defaultIfBlank(sourceContext.get("sourceApi"), "v3"));
        boolean insecure = cmd.isInsecure();
        long retentionSeconds = getAblestackN2KRetentionSeconds(cmd, sourceContext);
        boolean startTargetVm = !ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_REGISTER_ONLY.equals(guestMode)
                && getAblestackN2KStartTargetVm(cmd, sourceContext);

        try {
            if (!resume) {
                cleanupAblestackN2KWorkdir(task, convertHost, true);
            }
            DataStoreTO targetStorageLocation = getPrimaryStorageLocationTO(targetStoragePool);
            UnmanagedInstanceTO sourceInstance = getNutanixSourceInstanceForTask(task, prismEndpoint, username, password, insecure, cmd.getBoundSourceCredential());
            AblestackV2KTargetStoragePlan targetStoragePlan = resolveAblestackV2KTargetStoragePlan(task.getSourceVMName(),
                    sourceInstance, targetStorageLocation, taskRunDate);
            String nfsHost = getAblestackN2KStoredExplicitNfsHost(sourceContext, prismEndpoint);
            sourceContext.put("sourceApi", sourceApi);
            if (StringUtils.isNotBlank(nfsHost)) {
                sourceContext.put("nfsHost", nfsHost);
            } else {
                sourceContext.remove("nfsHost");
            }
            sourceContext.put("insecure", Boolean.toString(insecure));
            sourceContext.put("retentionSeconds", Long.toString(retentionSeconds));
            sourceContext.put("startTargetVm", Boolean.toString(startTargetVm));
            importVmTasksManager.updateImportVMTaskN2KContext(task, task.getClusterId(), task.getServiceOfferingId(),
                    targetStoragePool.getId(), prismEndpoint, sourceApi, gson.toJson(sourceInstance),
                    getTaskServiceOfferingDetails(task), getTaskNicSelectionMap(task), targetStoragePlan.getTargetProfile(),
                    targetStoragePlan.getTargetFormat(), targetStoragePlan.getTargetStorage(), targetVmName, workdir,
                    splitMode, gson.toJson(sourceContext), importTargetContext(targetStoragePlan, guestMode,
                            AblestackV2KTargetStoragePlan.keepSourceVmRunning(task.getTargetContextJson()),
                            cmd, owner, sourceInstance, task.getTargetContextJson()));
            task.setState(ImportVmTask.TaskState.Running);
            task.setVmId(null);
            task.setUpdated(DateUtil.now());
            importVMTaskDao.update(task.getId(), task);
            importVmTasksManager.updateImportVMTaskV2KStep(task, StringUtils.equalsIgnoreCase(splitMode, "phase2") ?
                    ImportVmTask.V2KStep.Phase2_In_Progress : ImportVmTask.V2KStep.Phase1_In_Progress);
            startNutanixInstanceToKVMUsingAblestackN2K(task.getSourceVMName(), sourceInstance, convertHost, targetStorageLocation,
                    prismEndpoint, username, password, splitMode, sourceApi, insecure, workdir, nfsHost,
                    targetStoragePlan, task, zone, owner, serviceOffering, targetStoragePool, nicNetworkMap, targetVmName, targetVmName,
                    retentionSeconds, resume, startTargetVm, getSourceGuestCredentials(cmd), cmd.getBoundSourceCredential());
            if (StringUtils.equalsIgnoreCase(splitMode, "phase2")) {
                triggerAblestackN2KPhase2MonitoringInBackground(task.getUuid());
            }
        } catch (RuntimeException e) {
            logger.error(String.format("Error while %s ablestack-n2k workflow for task %s",
                    resume ? "resuming" : "retrying", task.getUuid()), e);
            importVmTasksManager.updateImportVMTaskErrorState(task, ImportVmTask.TaskState.Failed,
                    StringUtils.defaultIfBlank(e.getMessage(), resume ? "ablestack-n2k resume failed" : "ablestack-n2k retry failed"));
            throw e;
        }
    }

    private void startNutanixInstanceToKVMUsingAblestackN2K(String sourceVM, UnmanagedInstanceTO source, HostVO convertHost,
                                                            DataStoreTO targetStorageLocation,
                                                            String prismEndpoint, String username, String password,
                                                            String splitMode, String sourceApi, boolean insecure,
                                                            String workdir, String nfsHost, AblestackV2KTargetStoragePlan targetStoragePlan,
                                                            ImportVMTaskVO importTask, DataCenter zone, Account owner,
                                                            ServiceOfferingVO serviceOffering, StoragePoolVO targetStoragePool,
                                                            Map<String, Long> nicNetworkMap, String hostName, String displayName,
                                                            long retentionSeconds, boolean resume, boolean startTargetVm,
                                                            AblestackSourceGuestCredentials guestCredentials, MigrationSourceCredential savedSource) {
        logger.debug("Delegating the conversion of instance {} from Nutanix to KVM to the host {} using ablestack-n2k", sourceVM, convertHost);

        List<String> missingParams = new ArrayList<>();
        if (StringUtils.isBlank(sourceVM)) {
            missingParams.add("vmName");
        }
        if (StringUtils.isBlank(prismEndpoint)) {
            missingParams.add("prismEndpoint");
        }
        if (StringUtils.isBlank(username)) {
            missingParams.add("username");
        }
        if (StringUtils.isBlank(password)) {
            missingParams.add("password");
        }
        if (StringUtils.isBlank(workdir)) {
            missingParams.add("workdir");
        }
        if (targetStorageLocation == null) {
            missingParams.add("targetStorageLocation");
        }
        if (!missingParams.isEmpty()) {
            String err = String.format("Missing required parameter(s) before sending ablestack-n2k command for VM %s on host %s: %s",
                    sourceVM, convertHost, String.join(", ", missingParams));
            logger.error(err);
            throw new CloudRuntimeException(err);
        }

        AblestackN2KConvertInstanceCommand cmd = new AblestackN2KConvertInstanceCommand(sourceVM, prismEndpoint, username, password,
                targetStorageLocation, splitMode, sourceApi, insecure, workdir);
        if (savedSource != null) {
            cmd.setSourceTrust(!savedSource.isInsecure(), savedSource.getTrust());
            sourceProfiles.attachTask(importTask.getUuid(), savedSource);
        }
        cmd.setResume(resume);
        cmd.setSourceGuestCredentials(guestCredentials);
        cmd.setStartTargetVm(startTargetVm);
        cmd.setRegistrationOnly(ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_REGISTER_ONLY.equals(
                AblestackV2KTargetStoragePlan.guestConfigurationMode(importTask.getTargetContextJson())));
        cmd.setKeepSourceVmRunning(cmd.isRegistrationOnly()
                && AblestackV2KTargetStoragePlan.keepSourceVmRunning(importTask.getTargetContextJson()));
        cmd.setNfsHost(nfsHost);
        cmd.setRetentionSeconds(retentionSeconds);
        cmd.setTargetFormat(targetStoragePlan.getTargetFormat());
        cmd.setTargetStorage(targetStoragePlan.getTargetStorage());
        cmd.setTargetMapJson(targetStoragePlan.getTargetMapJson());
        cmd.setTargetDestinationPath(targetStoragePlan.getDestinationPath());
        cmd.setTargetProvider(targetStoragePlan.getTargetProvider());
        configureAblestackN2KCloudTarget(cmd, targetStoragePlan, importTask, zone, owner, serviceOffering,
                targetStoragePool, convertHost, nicNetworkMap, hostName, displayName, source);
        int timeoutSeconds = UnmanagedVMsManager.ConvertVmwareInstanceToKvmTimeout.value() * 60 * 60;
        cmd.setWait(timeoutSeconds);

        startAblestackN2KConversionProcess(cmd, convertHost, sourceVM);
    }

    protected void startAblestackN2KConversionProcess(Command convertInstanceCommand, HostVO convertHost, String sourceVM) {
        Answer convertAnswer;
        try {
            convertAnswer = agentManager.send(convertHost.getId(), convertInstanceCommand);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            String err = String.format("Could not send the ablestack-n2k convert instance command to host %s due to: %s",
                    convertHost, e.getMessage());
            logger.error(err, e);
            throw new CloudRuntimeException(err);
        }

        if (convertAnswer == null || !convertAnswer.getResult()) {
            String err = String.format("The ablestack-n2k convert process failed for instance %s on host %s: %s",
                    sourceVM, convertHost, convertAnswer == null ? "No answer" : convertAnswer.getDetails());
            logger.error(err);
            throw new CloudRuntimeException(err);
        }
    }

    protected AblestackN2KStatusAnswer getAblestackN2KStatus(HostVO host, String vmName, String workdir) {
        AblestackN2KStatusCommand statusCommand = new AblestackN2KStatusCommand(vmName, workdir);
        statusCommand.setWait(30);
        try {
            Answer answer = agentManager.send(host.getId(), statusCommand);
            if (!(answer instanceof AblestackN2KStatusAnswer) || !answer.getResult()) {
                logger.debug("Unable to retrieve ablestack-n2k status for VM {} on host {}: {}",
                        vmName, host.getName(), answer != null ? answer.getDetails() : "no answer");
                return null;
            }
            return (AblestackN2KStatusAnswer) answer;
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(String.format("Could not retrieve ablestack-n2k status for VM %s on host %s due to: %s",
                    vmName, host.getName(), e.getMessage()), e);
        }
    }

    protected AblestackN2KStatusAnswer refreshImportVMTaskWithAblestackN2KStatus(ImportVMTaskVO task, HostVO convertHost) {
        if (task == null || StringUtils.isBlank(task.getWorkdir())) {
            return null;
        }
        AblestackN2KStatusAnswer status = getAblestackN2KStatus(convertHost, task.getSourceVMName(), task.getWorkdir());
        if (status == null) {
            return null;
        }
        ImportVMTaskVO latestTask = importVMTaskDao.findById(task.getId());
        if (latestTask == null) {
            return status;
        }
        ImportVmTaskStatus normalizedStatus = normalizeAblestackN2KStatusForTask(latestTask, status);
        String description = buildDescriptionWithN2KStatusPrefix(latestTask.getDescription(),
                buildAblestackN2KStatusMessage(normalizedStatus));
        importVmTasksManager.updateImportVMTaskRuntimeStatus(latestTask, normalizedStatus, status.getStatusJson(), description);
        return status;
    }

    private ImportVmTaskStatus normalizeAblestackN2KStatusForTask(ImportVMTaskVO task, AblestackN2KStatusAnswer status) {
        ImportVmTaskStatus normalizedStatus = new ImportVmTaskStatus(StringUtils.trimToNull(status.getPhase()),
                StringUtils.trimToNull(status.getMigrationState()), StringUtils.trimToNull(status.getMigrationStep()),
                StringUtils.trimToNull(status.getWorkdir()), StringUtils.trimToNull(status.getSyncPhysical()));
        if (task == null || isFailedV2KMigrationState(normalizedStatus.getMigrationState())) {
            return normalizedStatus;
        }

        String workdir = StringUtils.defaultIfBlank(normalizedStatus.getWorkdir(), task.getWorkdir());
        String v2kStep = StringUtils.trimToNull(task.getV2kStep());
        if (task.getState() == ImportVmTask.TaskState.Completed || ImportVmTask.V2KStep.Completed.name().equals(v2kStep)) {
            return new ImportVmTaskStatus(ImportVmTask.MigrationPhase.Completed.getValue(),
                    ImportVmTask.MigrationState.Completed.getValue(), ImportVmTask.V2KStep.Completed.name(), workdir, "100%");
        }
        if (ImportVmTask.V2KStep.Phase2_In_Progress.name().equals(v2kStep)) {
            return new ImportVmTaskStatus(ImportVmTask.MigrationPhase.Phase2.getValue(),
                    ImportVmTask.MigrationState.Running.getValue(), ImportVmTask.V2KStep.Phase2_In_Progress.name(),
                    workdir, normalizedStatus.getSyncPhysical());
        }
        if (ImportVmTask.V2KStep.Phase2_Completed.name().equals(v2kStep)) {
            return new ImportVmTaskStatus(ImportVmTask.MigrationPhase.Phase2.getValue(),
                    ImportVmTask.MigrationState.Completed.getValue(), ImportVmTask.V2KStep.Phase2_Completed.name(),
                    workdir, StringUtils.defaultIfBlank(normalizedStatus.getSyncPhysical(), "100%"));
        }
        return normalizedStatus;
    }

    private void triggerAblestackN2KPhase2MonitoringInBackground(String taskUuid) {
        if (StringUtils.isBlank(taskUuid)) {
            return;
        }
        if (!ablestackN2KPhase2MonitoringTasks.add(taskUuid)) {
            logger.debug("ablestack-n2k phase2 background monitor already running for task {}", taskUuid);
            return;
        }
        try {
            ablestackV2KPhase2MonitorExecutor.submit(new ManagedContextRunnable() {
                @Override
                protected void runInContext() {
                    try {
                        ImportVMTaskVO task = importVMTaskDao.findByUuid(taskUuid);
                        if (task == null || task.getVmId() != null || task.getState() != ImportVmTask.TaskState.Running) {
                            return;
                        }
                        HostVO convertHost = hostDao.findById(task.getConvertHostId());
                        if (convertHost == null || convertHost.getStatus() != Status.Up) {
                            throw new CloudRuntimeException(String.format(
                                    "Original conversion host for task %s is unavailable while monitoring phase2 completion", taskUuid));
                        }
                        AblestackN2KStatusAnswer completedStatus = waitForAblestackN2KPhase2Completion(task, convertHost);
                        ImportVMTaskVO latestTask = importVMTaskDao.findByUuid(taskUuid);
                        if (latestTask == null || latestTask.getVmId() != null || latestTask.getState() != ImportVmTask.TaskState.Running) {
                            return;
                        }
                        importVmTasksManager.updateImportVMTaskV2KStep(latestTask, ImportVmTask.V2KStep.Phase2_Completed);
                        completeOrFinalizeAblestackN2KTask(latestTask, completedStatus);
                    } catch (RuntimeException e) {
                        logger.error(String.format("Error while monitoring ablestack-n2k phase2 completion for task %s", taskUuid), e);
                        ImportVMTaskVO latestTask = importVMTaskDao.findByUuid(taskUuid);
                        if (latestTask != null && latestTask.getVmId() == null && latestTask.getState() == ImportVmTask.TaskState.Running) {
                            String errorMessage = StringUtils.defaultIfBlank(e.getMessage(), "ablestack-n2k phase2 background monitoring failed");
                            String description = buildDescriptionWithN2KStatusPrefix(latestTask.getDescription(), errorMessage);
                            cleanupAblestackN2KWorkdir(latestTask, hostDao.findById(latestTask.getConvertHostId()));
                            importVmTasksManager.updateImportVMTaskErrorState(latestTask, ImportVmTask.TaskState.Failed, description);
                        }
                    } finally {
                        ablestackN2KPhase2MonitoringTasks.remove(taskUuid);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            ablestackN2KPhase2MonitoringTasks.remove(taskUuid);
            throw new CloudRuntimeException(String.format("Could not start ablestack-n2k phase2 background monitor for task %s", taskUuid), e);
        }
    }

    protected AblestackN2KStatusAnswer waitForAblestackN2KPhase2Completion(ImportVMTaskVO task, HostVO convertHost) {
        long timeoutMs = TimeUnit.HOURS.toMillis(ConvertVmwareInstanceToKvmTimeout.value());
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            AblestackN2KStatusAnswer status = refreshImportVMTaskWithAblestackN2KStatus(task, convertHost);
            if (status != null) {
                if (isFailedV2KMigrationState(status.getMigrationState())) {
                    throw new CloudRuntimeException(String.format("ablestack-n2k phase2 failed for task %s: %s / %s / %s",
                            task.getUuid(), status.getPhase(), status.getMigrationState(), status.getMigrationStep()));
                }
                if (isCompletedV2KMigrationState(status.getMigrationState())
                        && StringUtils.containsIgnoreCase(status.getPhase(), "phase2")) {
                    return status;
                }
            }
            sleepAblestackV2KStatusPoll(task.getUuid());
        }
        throw new CloudRuntimeException(String.format("Timed out waiting for ablestack-n2k phase2 completion for task %s", task.getUuid()));
    }

    private void completeOrFinalizeAblestackN2KTask(ImportVMTaskVO task, AblestackN2KStatusAnswer status) {
        if (isAblestackN2KCloudTarget(task, status)) {
            completeAblestackN2KCloudTask(task, status);
            cleanupAblestackN2KWorkdir(task, hostDao.findById(task.getConvertHostId()), false);
        } else {
            finalizeAblestackN2KTask(task.getUuid());
        }
    }

    private boolean isAblestackN2KCloudTarget(ImportVMTaskVO task, AblestackN2KStatusAnswer status) {
        return task != null && (StringUtils.equals(task.getTargetProvider(), ImportVmTask.TargetProvider.Cloud.getValue())
                || isAblestackN2KCloudTarget(status)
                || StringUtils.containsIgnoreCase(task.getTargetContextJson(), ABLESTACK_CLOUD_TARGET_PROVIDER));
    }

    private boolean isAblestackN2KCloudTarget(AblestackN2KStatusAnswer status) {
        return status != null && (StringUtils.equals(status.getTargetProvider(), ABLESTACK_CLOUD_TARGET_PROVIDER)
                || StringUtils.isNotBlank(status.getCloudVmId()));
    }

    private void completeAblestackN2KCloudTask(ImportVMTaskVO task, AblestackN2KStatusAnswer status) {
        String cloudVmUuid = status != null ? status.getCloudVmId() : null;
        if (StringUtils.isBlank(cloudVmUuid)) {
            throw new CloudRuntimeException(String.format("ablestack-n2k Cloud cutover completed for task %s but no Cloud VM id was recorded",
                    task.getUuid()));
        }
        UserVmVO importedVm = userVmDao.findByUuid(cloudVmUuid);
        if (importedVm == null) {
            throw new CloudRuntimeException(String.format("ablestack-n2k Cloud cutover returned VM id %s but the VM was not found", cloudVmUuid));
        }
        if (ImportUnmanagedInstanceForAblestackN2KCmd.GUEST_REGISTER_ONLY.equals(
                AblestackV2KTargetStoragePlan.guestConfigurationMode(task.getTargetContextJson()))
                && (!status.isStoppedRegistrationComplete() || importedVm.getState() != VirtualMachine.State.Stopped)) {
            throw new CloudRuntimeException("Mold registration requires verified registration of a stopped Nutanix VM");
        }
        markAblestackN2KTaskCompleted(task, importedVm.getId());
    }

    protected void finalizeAblestackN2KTask(String importVmTaskUuid) {
        if (StringUtils.isBlank(importVmTaskUuid)) {
            return;
        }
        ImportVMTaskVO task = importVMTaskDao.findByUuid(importVmTaskUuid);
        if (task == null || task.getVmId() != null || task.getState() != ImportVmTask.TaskState.Running) {
            return;
        }
        if (!StringUtils.equals(task.getV2kStep(), ImportVmTask.V2KStep.Phase2_Completed.name())) {
            return;
        }
        HostVO convertHost = hostDao.findById(task.getConvertHostId());
        try {
            UserVm importedVm = importAblestackV2KConvertedInstance(task, Collections.emptyMap());
            markAblestackN2KTaskCompleted(task, importedVm.getId());
            cleanupAblestackN2KWorkdir(task, convertHost, false);
        } catch (RuntimeException e) {
            logger.error(String.format("Error while finalizing ablestack-n2k import workflow for task %s", task.getUuid()), e);
            ImportVMTaskVO latestTask = importVMTaskDao.findById(task.getId());
            String errorMessage = StringUtils.defaultIfBlank(e.getMessage(), "ablestack-n2k finalization failed");
            String description = buildDescriptionWithN2KStatusPrefix(
                    latestTask != null ? latestTask.getDescription() : task.getDescription(), errorMessage);
            cleanupAblestackN2KWorkdir(latestTask != null ? latestTask : task, convertHost);
            importVmTasksManager.updateImportVMTaskErrorState(task, ImportVmTask.TaskState.Failed, description);
            throw e;
        }
    }

    protected void markAblestackN2KTaskCompleted(ImportVMTaskVO task, Long vmId) {
        ImportVMTaskVO latestTask = importVMTaskDao.findById(task.getId());
        if (latestTask == null) {
            throw new CloudRuntimeException(String.format("Unable to find import VM task %s while marking completion", task.getUuid()));
        }
        Date updatedDate = DateUtil.now();
        latestTask.setVmId(vmId);
        latestTask.setV2kStep(ImportVmTask.V2KStep.Completed.name());
        latestTask.setState(ImportVmTask.TaskState.Completed);
        latestTask.setCurrentPhase(ImportVmTask.MigrationPhase.Completed.getValue());
        latestTask.setMigrationState(ImportVmTask.MigrationState.Completed.getValue());
        latestTask.setMigrationStep(ImportVmTask.V2KStep.Completed.name());
        latestTask.setUpdated(updatedDate);
        latestTask.setDescription(buildDescriptionWithN2KStatusPrefix(latestTask.getDescription(),
                String.format("%s%nManaged instance import succeeded (vmId=%s)",
                        buildAblestackN2KStatusMessage(new ImportVmTaskStatus(ImportVmTask.MigrationPhase.Completed.getValue(),
                                ImportVmTask.MigrationState.Completed.getValue(), ImportVmTask.V2KStep.Completed.name(),
                                latestTask.getWorkdir(), "100%")),
                        vmId)));
        if (latestTask.getCreated() != null) {
            latestTask.setDuration(Duration.between(latestTask.getCreated().toInstant(), updatedDate.toInstant()).toMillis());
        }
        importVMTaskDao.update(latestTask.getId(), latestTask);
    }

    protected void cleanupAblestackN2KWorkdir(ImportVMTaskVO task, HostVO convertHost) {
        cleanupAblestackN2KWorkdir(task, convertHost, true);
    }

    protected void cleanupAblestackN2KWorkdir(ImportVMTaskVO task, HostVO convertHost, boolean keepSourcePoints) {
        if (task == null || convertHost == null || StringUtils.isBlank(task.getWorkdir())) {
            return;
        }
        AblestackN2KCleanupCommand cleanupCommand = new AblestackN2KCleanupCommand(task.getWorkdir(), keepSourcePoints, true);
        cleanupCommand.setWait(300);
        try {
            Answer answer = agentManager.send(convertHost.getId(), cleanupCommand);
            if (answer == null || !answer.getResult()) {
                logger.warn("Unable to cleanup ablestack-n2k workdir {} on host {}: {}",
                        task.getWorkdir(), convertHost.getName(), answer != null ? answer.getDetails() : "no answer");
                return;
            }
            logger.debug("Successfully cleaned up ablestack-n2k workdir {} on host {}",
                    task.getWorkdir(), convertHost.getName());
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            logger.warn("Could not cleanup ablestack-n2k workdir {} on host {} due to: {}",
                    task.getWorkdir(), convertHost.getName(), e.getMessage());
        }
    }

    private UnmanagedInstanceTO getNutanixSourceInstanceForTask(ImportVMTaskVO task, String prismEndpoint, String username,
                                                                String password, boolean insecure, MigrationSourceCredential savedSource) {
        if (StringUtils.isNotBlank(task.getSourceInventoryJson())) {
            try {
                UnmanagedInstanceTO sourceInstance = gson.fromJson(task.getSourceInventoryJson(), UnmanagedInstanceTO.class);
                if (sourceInstance != null && StringUtils.isNotBlank(sourceInstance.getName())) {
                    return sourceInstance;
                }
            } catch (JsonSyntaxException e) {
                logger.warn("Stored Nutanix source inventory JSON for import VM task {} is invalid; refreshing from Prism inventory: {}",
                        task.getUuid(), e.getMessage());
            }
        }
        NutanixSourceAdapter.NutanixVmInventory inventory = sourceAdapter(savedSource).listVms(prismEndpoint, username, password,
                "v3", insecure);
        return findNutanixSourceInstance(inventory, task.getSourceVMName());
    }

    private UnmanagedInstanceTO findNutanixSourceInstance(NutanixSourceAdapter.NutanixVmInventory inventory, String sourceVMName) {
        if (inventory == null || CollectionUtils.isEmpty(inventory.getInstances())) {
            throw new CloudRuntimeException("Nutanix inventory does not contain any VM");
        }
        for (UnmanagedInstanceTO instance : inventory.getInstances()) {
            if (instance == null) {
                continue;
            }
            if (StringUtils.equalsIgnoreCase(instance.getName(), sourceVMName) ||
                    StringUtils.equalsIgnoreCase(instance.getInternalCSName(), sourceVMName)) {
                return instance;
            }
        }
        throw new CloudRuntimeException(String.format("Unable to find Nutanix source VM %s in Prism inventory", sourceVMName));
    }

    private String buildAblestackN2KWorkdir(String sourceVMName, Date created) {
        String timestamp = created != null ?
                DateUtil.getDateDisplayString(TimeZone.getDefault(), created, ABLESTACK_N2K_WORKDIR_TIMESTAMP_FORMAT) :
                DateUtil.getDateDisplayString(TimeZone.getDefault(), DateUtil.now(), ABLESTACK_N2K_WORKDIR_TIMESTAMP_FORMAT);
        return "/var/lib/ablestack-n2k" + File.separator + sanitizeAblestackN2KPathSegment(sourceVMName) + File.separator + timestamp + "-cloud";
    }

    private String buildAblestackV2KWorkdir(String sourceVMName, Date created) {
        String timestamp = created != null ?
                DateUtil.getDateDisplayString(TimeZone.getDefault(), created, ABLESTACK_N2K_WORKDIR_TIMESTAMP_FORMAT) :
                DateUtil.getDateDisplayString(TimeZone.getDefault(), DateUtil.now(), ABLESTACK_N2K_WORKDIR_TIMESTAMP_FORMAT);
        return "/var/lib/ablestack-v2k" + File.separator + sanitizeAblestackN2KPathSegment(sourceVMName) + File.separator + timestamp + "-cloud";
    }

    private String sanitizeAblestackN2KPathSegment(String name) {
        String safeName = StringUtils.defaultIfBlank(name, "vm").trim();
        safeName = safeName.replaceAll("[/\\\\]+", "_");
        safeName = safeName.replaceAll("\\s+", "_");
        safeName = safeName.replaceAll("[^A-Za-z0-9_.-]", "_");
        safeName = safeName.replaceAll("_+", "_");
        safeName = safeName.replaceAll("^\\.+", "");
        return StringUtils.defaultIfBlank(safeName, "vm");
    }

    private String buildDescriptionWithN2KStatusPrefix(String currentDescription, String message) {
        String statusLine = getN2KStatusLine(currentDescription);
        String normalizedMessage = StringUtils.trimToNull(message);
        String prefixedMessage = normalizedMessage != null && !StringUtils.startsWith(normalizedMessage, N2K_STATUS_PREFIX) ?
                N2K_STATUS_PREFIX + normalizedMessage : normalizedMessage;
        if (StringUtils.startsWith(prefixedMessage, N2K_STATUS_PREFIX)) {
            return prefixedMessage;
        }
        if (StringUtils.isBlank(statusLine)) {
            return StringUtils.defaultString(prefixedMessage);
        }
        if (prefixedMessage == null) {
            return statusLine;
        }
        return String.format("%s%n%s", statusLine, prefixedMessage);
    }

    private String getN2KStatusLine(String description) {
        String normalized = StringUtils.defaultString(description);
        if (StringUtils.isBlank(normalized)) {
            return null;
        }
        for (String line : normalized.split("\\R")) {
            String trimmedLine = StringUtils.trimToEmpty(line);
            if (StringUtils.startsWith(trimmedLine, N2K_STATUS_PREFIX)) {
                return trimmedLine;
            }
        }
        return null;
    }

    private String buildAblestackN2KStatusMessage(ImportVmTaskStatus status) {
        return String.format("%sPHASE: %s | STATE: %s | STEP: %s | SYNC(Physical): %s | WORKDIR: %s",
                N2K_STATUS_PREFIX,
                StringUtils.defaultString(status.getCurrentPhase(), "-"),
                StringUtils.defaultString(status.getMigrationState(), "-"),
                StringUtils.defaultString(status.getMigrationStep(), "-"),
                StringUtils.defaultString(status.getSyncPhysical(), "-"),
                StringUtils.defaultString(status.getWorkdir(), "-"));
    }

    protected void startAblestackV2KConversionProcess(Command convertInstanceCommand, HostVO convertHost, String sourceVM) {
        Answer convertAnswer;
        try {
            convertAnswer = agentManager.send(convertHost.getId(), convertInstanceCommand);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            String err = String.format("Could not send the ablestack-v2k convert instance command to host %s due to: %s",
                    convertHost, e.getMessage());
            logger.error(err, e);
            throw new CloudRuntimeException(err);
        }

        if (convertAnswer == null || !convertAnswer.getResult()) {
            String err = String.format("The ablestack-v2k convert process failed to start for instance %s on host %s: %s",
                    sourceVM, convertHost, convertAnswer == null ? "No answer" : convertAnswer.getDetails());
            logger.error(err);
            throw new CloudRuntimeException(err);
        }
    }

    protected Map<String, Long> getTaskNicNetworkMap(ImportVMTaskVO task) {
        Map<String, Map<String, String>> nicSelectionMap = getTaskNicSelectionMap(task);
        if (MapUtils.isEmpty(nicSelectionMap)) {
            throw new CloudRuntimeException(String.format("Import VM task %s does not include NIC/network selection context from phase1", task.getUuid()));
        }

        Map<String, Long> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, String>> entry : nicSelectionMap.entrySet()) {
            String nicId = entry.getKey();
            Map<String, String> selection = entry.getValue();
            String networkUuid = selection != null ? StringUtils.defaultIfBlank(selection.get(VmDetailConstants.NETWORK), selection.get(VmDetailConstants.NIC)) : null;
            if (StringUtils.isBlank(networkUuid)) {
                throw new CloudRuntimeException(String.format("Missing network mapping for NIC %s in import task %s", nicId, task.getUuid()));
            }
            NetworkVO network = networkDao.findByUuid(networkUuid);
            if (network == null) {
                throw new CloudRuntimeException(String.format("Cannot find network %s for NIC %s in import task %s", networkUuid, nicId, task.getUuid()));
            }
            result.put(nicId, network.getId());
        }
        return result;
    }

    protected Map<String, Map<String, String>> getTaskNicSelectionMap(ImportVMTaskVO task) {
        Map<String, Map<String, String>> nicSelectionMap = deserializeMap(task.getNicNetworkMap(),
                new TypeToken<Map<String, Map<String, String>>>() {
                }.getType());
        return MapUtils.isNotEmpty(nicSelectionMap) ? nicSelectionMap : Collections.emptyMap();
    }

    protected Map<String, String> getTaskSourceContextMap(ImportVMTaskVO task) {
        Map<String, String> sourceContext = deserializeMap(task.getSourceContextJson(),
                new TypeToken<Map<String, String>>() {
                }.getType());
        return MapUtils.isNotEmpty(sourceContext) ? new LinkedHashMap<>(sourceContext) : new LinkedHashMap<>();
    }

    protected long getAblestackN2KRetentionSeconds(ImportUnmanagedInstanceForAblestackN2KCmd cmd, Map<String, String> sourceContext) {
        Long requestedRetentionSeconds = cmd != null ? cmd.getRequestedRetentionSeconds() : null;
        if (requestedRetentionSeconds != null) {
            if (requestedRetentionSeconds <= 0) {
                throw new InvalidParameterValueException("retentionseconds must be greater than 0");
            }
            return requestedRetentionSeconds;
        }

        String storedRetentionSeconds = sourceContext != null ? StringUtils.trimToNull(sourceContext.get("retentionSeconds")) : null;
        if (StringUtils.isNotBlank(storedRetentionSeconds)) {
            try {
                long parsedRetentionSeconds = Long.parseLong(storedRetentionSeconds);
                if (parsedRetentionSeconds <= 0) {
                    throw new InvalidParameterValueException("Stored retentionseconds must be greater than 0");
                }
                return parsedRetentionSeconds;
            } catch (NumberFormatException e) {
                throw new InvalidParameterValueException("Stored retentionseconds is invalid: " + storedRetentionSeconds);
            }
        }

        return ABLESTACK_N2K_DEFAULT_RETENTION_SECONDS;
    }

    protected boolean getAblestackN2KStartTargetVm(ImportUnmanagedInstanceForAblestackN2KCmd cmd, Map<String, String> sourceContext) {
        Boolean requestedStartTargetVm = cmd != null ? cmd.getRequestedStartTargetVm() : null;
        if (requestedStartTargetVm != null) {
            return BooleanUtils.toBoolean(requestedStartTargetVm);
        }

        String storedStartTargetVm = sourceContext != null ? StringUtils.trimToNull(sourceContext.get("startTargetVm")) : null;
        if (StringUtils.isNotBlank(storedStartTargetVm)) {
            return BooleanUtils.toBoolean(storedStartTargetVm);
        }

        return true;
    }

    protected String getAblestackTaskResumeSplitMode(ImportVMTaskVO task) {
        String phase = StringUtils.lowerCase(StringUtils.defaultString(task != null ? task.getCurrentPhase() : null));
        String step = StringUtils.defaultString(task != null ? StringUtils.defaultIfBlank(task.getMigrationStep(), task.getV2kStep()) : null);
        if (StringUtils.containsIgnoreCase(phase, "phase2") || StringUtils.containsIgnoreCase(step, "phase2")) {
            return "phase2";
        }
        return "phase1";
    }

    protected Map<String, Network.IpAddresses> getTaskNicIpAddressMap(ImportVMTaskVO task) {
        Map<String, Map<String, String>> nicSelectionMap = deserializeMap(task.getNicNetworkMap(),
                new TypeToken<Map<String, Map<String, String>>>() {
                }.getType());
        Map<String, Network.IpAddresses> result = new LinkedHashMap<>();
        if (MapUtils.isEmpty(nicSelectionMap)) {
            return result;
        }
        for (Map.Entry<String, Map<String, String>> entry : nicSelectionMap.entrySet()) {
            String nicId = entry.getKey();
            Map<String, String> selection = entry.getValue();
            String ipAddress = selection != null ? StringUtils.defaultIfBlank(selection.get(VmDetailConstants.IP4_ADDRESS), selection.get("ip4address")) : null;
            if (StringUtils.isBlank(ipAddress)) {
                continue;
            }
            result.put(nicId, new Network.IpAddresses(ipAddress, null));
        }
        return result;
    }

    protected <T> T deserializeMap(String serializedMap, Type type) {
        if (StringUtils.isBlank(serializedMap)) {
            return null;
        }
        return gson.fromJson(serializedMap, type);
    }

    protected void markAblestackV2KTaskCompleted(ImportVMTaskVO task, Long vmId) {
        ImportVMTaskVO latestTask = importVMTaskDao.findById(task.getId());
        if (latestTask == null) {
            throw new CloudRuntimeException(String.format("Unable to find import VM task %s while marking completion", task.getUuid()));
        }
        Date updatedDate = DateUtil.now();
        latestTask.setVmId(vmId);
        latestTask.setV2kStep(ImportVmTask.V2KStep.Completed.name());
        latestTask.setState(ImportVmTask.TaskState.Completed);
        latestTask.setUpdated(updatedDate);
        latestTask.setDescription(buildDescriptionWithV2KStatusPrefix(latestTask.getDescription(),
                String.format("Managed instance import succeeded (vmId=%s)", vmId)));
        if (latestTask.getCreated() != null) {
            latestTask.setDuration(Duration.between(latestTask.getCreated().toInstant(), updatedDate.toInstant()).toMillis());
        }
        importVMTaskDao.update(latestTask.getId(), latestTask);
    }

    private String buildDescriptionWithV2KStatusPrefix(String currentDescription, String message) {
        String statusLine = getV2KStatusLine(currentDescription);
        String normalizedMessage = StringUtils.trimToNull(message);
        if (StringUtils.isBlank(statusLine)) {
            return StringUtils.defaultString(normalizedMessage);
        }
        if (normalizedMessage == null) {
            return statusLine;
        }
        return String.format("%s%n%s", statusLine, normalizedMessage);
    }

    private String getV2KStatusLine(String description) {
        String normalized = StringUtils.defaultString(description);
        if (StringUtils.isBlank(normalized)) {
            return null;
        }
        for (String line : normalized.split("\\R")) {
            String trimmedLine = StringUtils.trimToEmpty(line);
            if (StringUtils.startsWith(trimmedLine, V2K_STATUS_PREFIX)) {
                return trimmedLine;
            }
        }
        return null;
    }

    protected void cleanupAblestackV2KDomain(ImportVMTaskVO task, HostVO convertHost) {
        if (task == null || convertHost == null || StringUtils.isBlank(task.getSourceVMName())) {
            return;
        }

        AblestackV2KUndefineDomainCommand cleanupCommand = new AblestackV2KUndefineDomainCommand(task.getSourceVMName(), true);
        cleanupCommand.setWait(60);
        try {
            Answer answer = agentManager.send(convertHost.getId(), cleanupCommand);
            if (answer == null || !answer.getResult()) {
                logger.warn("Unable to cleanup ablestack-v2k domain {} on host {}: {}",
                        task.getSourceVMName(), convertHost.getName(), answer != null ? answer.getDetails() : "no answer");
                return;
            }
            logger.debug("Successfully cleaned up ablestack-v2k domain {} on host {}",
                    task.getSourceVMName(), convertHost.getName());
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            logger.warn("Could not cleanup ablestack-v2k domain {} on host {} due to: {}",
                    task.getSourceVMName(), convertHost.getName(), e.getMessage());
        }
    }

    protected void cleanupAblestackV2KDomain(ImportVMTaskVO task) {
        if (task == null || task.getConvertHostId() <= 0) {
            return;
        }
        HostVO convertHost = hostDao.findById(task.getConvertHostId());
        cleanupAblestackV2KDomain(task, convertHost);
    }
    private boolean isDefaultVmImportTemplate(VirtualMachineTemplate template, Hypervisor.HypervisorType hypervisorType) {
        if (template == null || StringUtils.isBlank(template.getName())) {
            return false;
        }
        if (Hypervisor.HypervisorType.KVM.equals(hypervisorType)) {
            return KVM_VM_IMPORT_DEFAULT_TEMPLATE_NAME.equals(template.getName());
        }
        return VM_IMPORT_DEFAULT_TEMPLATE_NAME.equals(template.getName());
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_IMPORT, eventDescription = "importing VM through ablestack-v2k", async = true)
    public UserVmResponse importVmForAblestackV2K(ImportUnmanagedInstanceForAblestackV2KCmd cmd) {
        if (cmd == null) {
            throw new InvalidParameterValueException("Import command cannot be null");
        }
        if (!ImportSource.VMWARE.toString().equalsIgnoreCase(cmd.getImportSource())) {
            throw new InvalidParameterValueException("importsource must be VMWARE for importUnmanagedInstanceForAblestackV2K");
        }
        return createAblestackVmMigrationManager().importVm(AblestackVmMigrationRequest.forAblestackV2K(cmd));
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_IMPORT, eventDescription = "importing VM through ablestack-n2k", async = true)
    public UserVmResponse importVmForAblestackN2K(ImportUnmanagedInstanceForAblestackN2KCmd cmd) {
        if (cmd == null) {
            throw new InvalidParameterValueException("Import command cannot be null");
        }
        return createAblestackVmMigrationManager().importVm(AblestackVmMigrationRequest.forAblestackN2K(cmd));
    }

    protected AblestackVmMigrationManager createAblestackVmMigrationManager() {
        return new AblestackVmMigrationManagerImpl(Arrays.asList(new AblestackV2KAdapter(this), new AblestackN2KAdapter(this)));
    }

    protected void startAblestackV2KVmImport(ImportUnmanagedInstanceForAblestackV2KCmd cmd) {
        if (sourceProfiles != null) sourceProfiles.bind(cmd, cmd.getImportVmTaskId());
        if (StringUtils.isNotBlank(cmd.getImportVmTaskId()) && StringUtils.equalsIgnoreCase(cmd.getTaskAction(), TASK_ACTION_RESUME)) {
            resumeAblestackV2KVmImport(cmd);
            return;
        }
        if (StringUtils.isNotBlank(cmd.getImportVmTaskId()) && StringUtils.equalsIgnoreCase(cmd.getTaskAction(), TASK_ACTION_RETRY_FROM_START)) {
            retryAblestackV2KVmImportFromStart(cmd);
            return;
        }
        if (StringUtils.equalsIgnoreCase(cmd.getSplitMode(), "phase2") && StringUtils.isNotBlank(cmd.getImportVmTaskId())) {
            continueAblestackV2KVmImport(cmd);
            return;
        }
        basicParametersCheckForImportInstance(cmd.getName(), cmd.getDomainId(), cmd.getAccountName());

        final String instanceName = cmd.getName();
        Cluster cluster = basicAccessChecks(cmd.getClusterId());
        if (!cluster.getAllocationState().equals(Cluster.AllocationState.Enabled)) {
            throw new InvalidParameterValueException(String.format("Cluster [%s] is not enabled.", cluster));
        }

        final DataCenter zone = dataCenterDao.findById(cluster.getDataCenterId());
        final Account owner = accountService.getActiveAccountById(cmd.getEntityOwnerId());
        long userId = getUserIdForImportInstance(owner);

        ServiceOfferingVO serviceOffering = getServiceOfferingForImportInstance(cmd.getServiceOfferingId(), owner, zone);
        String displayName = getDisplayNameForImportInstance(cmd.getDisplayName(), instanceName);
        String hostName = getHostNameForImportInstance(cmd.getHostName(), cluster.getHypervisorType(), instanceName, displayName);
        checkVmwareInstanceNameForImportInstance(cluster.getHypervisorType(), instanceName, hostName, zone);
        Map<String, Long> nicNetworkMap = cmd.getNicNetworkList();
        Map<String, Network.IpAddresses> nicIpAddressMap = cmd.getNicIpAddressList();
        Map<String, String> serviceOfferingDetails = cmd.getDetails();

        ActionEventUtils.onStartedActionEvent(userId, owner.getId(), EventTypes.EVENT_VM_IMPORT,
                cmd.getEventDescription(), null, null, true, 0);
        try {
            startVmwareToKvmConversionWithAblestackV2K(zone, cluster, instanceName, displayName, hostName, owner, userId,
                    serviceOffering, nicNetworkMap, nicIpAddressMap, serviceOfferingDetails, cmd, cmd.isForced());
            ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_INFO, EventTypes.EVENT_VM_IMPORT,
                    cmd.getEventDescription(), null, ApiCommandResourceType.VirtualMachine.toString(), 0);
        } catch (RuntimeException e) {
            ActionEventUtils.onCompletedActionEvent(userId, owner.getId(), EventVO.LEVEL_ERROR, EventTypes.EVENT_VM_IMPORT,
                    cmd.getEventDescription(), null, null, 0);
            throw e;
        }
    }

    protected String getImportedDiskPath(UnmanagedInstanceTO.Disk disk) {
        String fileBaseName = StringUtils.trimToNull(disk.getFileBaseName());
        if (fileBaseName != null) {
            return fileBaseName;
        }

        String imagePath = StringUtils.trimToNull(disk.getImagePath());
        if (imagePath == null) {
            return null;
        }

        String normalizedPath = imagePath;
        if (StringUtils.startsWithIgnoreCase(normalizedPath, "rbd:")) {
            normalizedPath = StringUtils.substringAfter(normalizedPath, "rbd:");
        }
        normalizedPath = StringUtils.removeEnd(normalizedPath, "/");

        String imageName = StringUtils.substringAfterLast(normalizedPath, "/");
        imageName = StringUtils.substringBefore(imageName, "@");
        if (StringUtils.isNotBlank(imageName)) {
            return imageName;
        }

        return normalizedPath;
    }

    private UnmanagedInstanceTO getSourceVmwareUnmanagedInstanceWithoutClone(String vcenter, String datacenterName, String username,
                                                                             String password, String clusterName, String sourceHostName,
                                                                             String sourceVM, ServiceOfferingVO serviceOffering) {
        HypervisorGuru vmwareGuru = hypervisorGuruManager.getGuru(Hypervisor.HypervisorType.VMware);

        Map<String, String> params = createParamsForTemplateFromVmwareVmMigration(vcenter, datacenterName,
                username, password, clusterName, sourceHostName, sourceVM);
        addServiceOfferingDetailsToParams(params, serviceOffering);

        return vmwareGuru.getHypervisorVMOutOfBand(sourceHostName, sourceVM, params);
    }

    private UnmanagedInstanceTO getSourceVmwareUnmanagedInstanceWithAblestackV2K(HostVO inventoryHost, String vcenter, String datacenterName,
                                                                                String username, String password, String sourceVM, MigrationSourceCredential credential) {
        List<UnmanagedInstanceTO> instances = listVmwareVmsWithAblestackV2K(inventoryHost,
                new VmwareSourceConnection(vcenter, datacenterName, username, password, credential), sourceVM);
        if (CollectionUtils.isEmpty(instances)) {
            throw new CloudRuntimeException(String.format("Unable to find VMware source VM %s using ablestack-v2k inventory", sourceVM));
        }
        return instances.get(0);
    }

    @Override
    public String getConfigComponentName() {
        return UnmanagedVMsManagerImpl.class.getSimpleName();
    }

    @Override
    public ConfigKey<?>[] getConfigKeys() {
        return new ConfigKey<?>[]{
                UnmanageVMPreserveNic,
                RemoteKvmInstanceDisksCopyTimeout,
                ConvertVmwareInstanceToKvmTimeout,
                ThreadsOnMSToImportVMwareVMFiles,
                ThreadsOnKVMHostToImportVMwareVMFiles,
                ConvertVmwareInstanceToKvmExtraParamsAllowed,
                ConvertVmwareInstanceToKvmExtraParamsAllowedList
        };
    }
}
