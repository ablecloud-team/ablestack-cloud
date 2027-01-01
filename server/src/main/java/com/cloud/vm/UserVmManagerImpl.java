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
package com.cloud.vm;

import static com.cloud.event.EventTypes.EVENT_NIC_CREATE;
import static com.cloud.event.EventTypes.EVENT_NIC_DELETE;
import static com.cloud.event.EventTypes.EVENT_NIC_UPDATE;
import static com.cloud.event.EventTypes.EVENT_VM_UPDATE;
import static com.cloud.hypervisor.Hypervisor.HypervisorType.Functionality;
import static com.cloud.storage.Volume.IOPS_LIMIT;
import static com.cloud.utils.NumbersUtil.toHumanReadableSize;
import static com.cloud.vm.VirtualMachineManager.Topics.VM_ACTION;
import static com.cloud.vm.VirtualMachineManager.Topics.VM_LIFECYCLE_STATE;
import static org.apache.cloudstack.api.ApiConstants.MAX_IOPS;
import static org.apache.cloudstack.api.ApiConstants.MIN_IOPS;

import java.io.IOException;
import java.io.StringReader;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.Type;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.inject.Inject;
import javax.naming.ConfigurationException;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.ParserConfigurationException;

import com.cloud.serializer.GsonHelper;
import com.cloud.storage.SnapshotPolicyVO;
import com.cloud.storage.dao.SnapshotPolicyDao;
import com.cloud.resourcelimit.ReservationHelper;
import com.cloud.agent.api.StartCommand;
import com.cloud.network.NetworkService;
import com.cloud.vm.snapshot.dao.VMSnapshotDetailsDao;
import org.apache.cloudstack.acl.ControlledEntity;
import org.apache.cloudstack.acl.ControlledEntity.ACLType;
import org.apache.cloudstack.acl.SecurityChecker.AccessType;
import org.apache.cloudstack.affinity.AffinityGroupService;
import org.apache.cloudstack.affinity.AffinityGroupVMMapVO;
import org.apache.cloudstack.affinity.AffinityGroupVO;
import org.apache.cloudstack.affinity.dao.AffinityGroupDao;
import org.apache.cloudstack.affinity.dao.AffinityGroupVMMapDao;
import org.apache.cloudstack.annotation.AnnotationService;
import org.apache.cloudstack.annotation.dao.AnnotationDao;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.command.admin.vm.DeployVMVolumeCmdByAdmin;
import org.apache.cloudstack.api.BaseCmd;
import org.apache.cloudstack.api.BaseCmd.HTTPMethod;
import org.apache.cloudstack.api.command.admin.vm.AssignVMCmd;
import org.apache.cloudstack.api.command.admin.vm.CreateVMFromBackupCmdByAdmin;
import org.apache.cloudstack.api.command.admin.vm.DeployVMCmdByAdmin;
import org.apache.cloudstack.api.command.admin.vm.ExpungeVMCmd;
import org.apache.cloudstack.api.command.admin.vm.RecoverVMCmd;
import org.apache.cloudstack.api.command.user.network.CreateNetworkCmd;
import org.apache.cloudstack.api.command.user.vm.AddNicToVMCmd;
import org.apache.cloudstack.api.command.user.vm.AllocateVbmcToVMCmd;
import org.apache.cloudstack.api.command.user.vm.CloneVMCmd;
import org.apache.cloudstack.api.command.user.vm.BaseDeployVMCmd;
import org.apache.cloudstack.api.command.user.vm.CreateVMFromBackupCmd;
import org.apache.cloudstack.api.command.user.vm.CreateVMFromBxBackupCmd;
import org.apache.cloudstack.api.command.user.vm.DeployVMCmd;
import org.apache.cloudstack.api.command.user.vm.DeployVMVolumeCmd;
import org.apache.cloudstack.api.command.user.vm.DeployVnfApplianceCmd;
import org.apache.cloudstack.api.command.user.vm.DestroyVMCmd;
import org.apache.cloudstack.api.command.user.vm.RebootVMCmd;
import org.apache.cloudstack.api.command.user.vm.RemoveNicFromVMCmd;
import org.apache.cloudstack.api.command.user.vm.RemoveVbmcToVMCmd;
import org.apache.cloudstack.api.command.user.vm.ResetVMPasswordCmd;
import org.apache.cloudstack.api.command.user.vm.ResetVMSSHKeyCmd;
import org.apache.cloudstack.api.command.user.vm.ResetVMUserDataCmd;
import org.apache.cloudstack.api.command.user.vm.RestoreVMCmd;
import org.apache.cloudstack.api.command.user.vm.ScaleVMCmd;
import org.apache.cloudstack.api.command.user.vm.SecurityGroupAction;
import org.apache.cloudstack.api.command.user.vm.StartVMCmd;
import org.apache.cloudstack.api.command.user.vm.UpdateDefaultNicForVMCmd;
import org.apache.cloudstack.api.command.user.vm.UpdateVMCmd;
import org.apache.cloudstack.api.command.user.vm.UpdateVmNicCmd;
import org.apache.cloudstack.api.command.user.vm.UpdateVmNicIpCmd;
import org.apache.cloudstack.api.command.user.vm.UpgradeVMCmd;
import org.apache.cloudstack.api.command.user.vmgroup.CreateVMGroupCmd;
import org.apache.cloudstack.api.command.user.vmgroup.DeleteVMGroupCmd;
import org.apache.cloudstack.api.command.user.volume.ChangeOfferingForVolumeCmd;
import org.apache.cloudstack.api.command.user.volume.ResizeVolumeCmd;
import org.apache.cloudstack.backup.Backup;
import org.apache.cloudstack.backup.BackupManager;
import org.apache.cloudstack.backup.BackupProvider;
import org.apache.cloudstack.backup.BackupProviderNameUtils;
import org.apache.cloudstack.backup.BackupScheduleVO;
import org.apache.cloudstack.backup.BackupVO;
import org.apache.cloudstack.backup.InternalBackupService;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupScheduleDao;
import org.apache.cloudstack.schedule.ResourceScheduleManager;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.kms.KMSManager;
import org.apache.cloudstack.engine.cloud.entity.api.VirtualMachineEntity;
import org.apache.cloudstack.engine.cloud.entity.api.db.dao.VMNetworkMapDao;
import org.apache.cloudstack.command.ReconcileMigrateAnswer;
import org.apache.cloudstack.command.ReconcileMigrateCommand;
import org.apache.cloudstack.command.SameHostStorageMigrationAnswer;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand;
import org.apache.cloudstack.command.SameHostStorageMigrationJournal;
import org.apache.cloudstack.framework.jobs.VmStorageOperations;
import org.apache.cloudstack.storage.command.CreateObjectAnswer;
import org.apache.cloudstack.storage.command.CreateObjectCommand;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesAnswer;
import com.cloud.agent.api.GetVolumeAllocationCapabilitiesCommand;
import org.apache.cloudstack.engine.orchestration.service.NetworkOrchestrationService;
import org.apache.cloudstack.engine.orchestration.service.VolumeOrchestrationService;
import org.apache.cloudstack.engine.service.api.OrchestrationService;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreDriver;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreProvider;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreProviderManager;
import org.apache.cloudstack.engine.subsystem.api.storage.EndPoint;
import org.apache.cloudstack.engine.subsystem.api.storage.EndPointSelector;
import org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStoreDriver;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotDataFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotService;
import org.apache.cloudstack.engine.subsystem.api.storage.StorageStrategyFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeDataFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.ObjectInDataStoreStateMachine.Event;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeService;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeService.VolumeApiResult;
import org.apache.cloudstack.engine.subsystem.api.storage.ZoneScope;
import org.apache.cloudstack.extension.ExtensionHelper;
import org.apache.cloudstack.framework.async.AsyncCallFuture;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.Configurable;
import org.apache.cloudstack.framework.config.dao.ConfigurationDao;
import org.apache.cloudstack.framework.jobs.AsyncJob;
import org.apache.cloudstack.framework.jobs.AsyncJobExecutionContext;
import org.apache.cloudstack.framework.jobs.AsyncJobManager;
import org.apache.cloudstack.framework.jobs.dao.VmWorkJobDao;
import org.apache.cloudstack.framework.jobs.impl.AsyncJobVO;
import org.apache.cloudstack.framework.jobs.impl.VmWorkJobVO;
import org.apache.cloudstack.jobs.JobInfo;
import org.apache.cloudstack.framework.messagebus.MessageBus;
import org.apache.cloudstack.framework.messagebus.PublishScope;
import org.apache.cloudstack.managed.context.ManagedContextRunnable;
import org.apache.cloudstack.query.QueryService;
import org.apache.cloudstack.reservation.dao.ReservationDao;
import org.apache.cloudstack.resourcelimit.Reserver;
import org.apache.cloudstack.snapshot.SnapshotHelper;
import org.apache.cloudstack.storage.sharedfs.SharedFS;
import org.apache.cloudstack.storage.sharedfs.SharedFSVO;
import org.apache.cloudstack.storage.sharedfs.dao.SharedFSDao;
import org.apache.cloudstack.storage.command.DeleteCommand;
import org.apache.cloudstack.storage.command.CopyCommand;
import org.apache.cloudstack.storage.command.CopyCmdAnswer;
import org.apache.cloudstack.storage.command.DettachCommand;
import org.apache.cloudstack.storage.command.FlattenSharedMountPointCommand;
import org.apache.cloudstack.storage.command.PrepareSharedMountPointCloneCommand;
import org.apache.cloudstack.storage.command.CaptureRunningCloneSourceCommand;
import org.apache.cloudstack.storage.command.PrepareSharedMountPointCloneCommand.VolumeCloneSpec;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.apache.cloudstack.storage.datastore.db.TemplateDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.TemplateDataStoreVO;
import org.apache.cloudstack.storage.template.VnfTemplateManager;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import org.apache.cloudstack.storage.to.VolumeObjectTO;
import org.apache.cloudstack.storage.to.VolumeExport;
import org.apache.cloudstack.api.response.LiveVmStorageMigrationPlanResponse;
import org.apache.cloudstack.api.response.VolumeMigrationPlanResponse;
import org.apache.cloudstack.api.command.user.volume.MigrateVolumeCmd;
import org.apache.cloudstack.userdata.UserDataManager;
import org.apache.cloudstack.utils.bytescale.ByteScaleUtils;
import org.apache.cloudstack.utils.security.ParserUtils;
import org.apache.cloudstack.vm.UnmanagedVMsManager;
import org.apache.cloudstack.vm.lease.VMLeaseManager;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.collections.MapUtils;
import org.apache.commons.lang.math.NumberUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.builder.ToStringBuilder;
import org.apache.commons.lang3.builder.ToStringStyle;
import org.apache.logging.log4j.ThreadContext;
import org.apache.logging.log4j.util.Strings;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;
import com.cloud.agent.api.GetVmDiskStatsAnswer;
import com.cloud.agent.api.GetVmDiskStatsCommand;
import com.cloud.agent.api.GetVmIpAddressCommand;
import com.cloud.agent.api.GetVmNetworkStatsAnswer;
import com.cloud.agent.api.GetVmNetworkStatsCommand;
import com.cloud.agent.api.GetVolumeStatsAnswer;
import com.cloud.agent.api.GetVolumeStatsCommand;
import com.cloud.agent.api.ModifyTargetsCommand;
import com.cloud.agent.api.PvlanSetupCommand;
import com.cloud.agent.api.RbdLiveDiskCommand;
import com.cloud.agent.api.RestoreVMSnapshotAnswer;
import com.cloud.agent.api.RestoreVMSnapshotCommand;
import com.cloud.agent.api.StartAnswer;
import com.cloud.agent.api.VbmcCommand;
import com.cloud.agent.api.VmDiskStatsEntry;
import com.cloud.agent.api.VmNetworkStatsEntry;
import com.cloud.agent.api.VolumeStatsEntry;
import com.cloud.agent.api.to.DiskTO;
import com.cloud.agent.api.to.NicTO;
import com.cloud.agent.api.to.NfsTO;
import com.cloud.agent.api.to.VirtualMachineTO;
import com.cloud.agent.api.to.deployasis.OVFNetworkTO;
import com.cloud.agent.api.to.deployasis.OVFPropertyTO;
import com.cloud.agent.manager.Commands;
import com.cloud.alert.AlertManager;
import com.cloud.api.ApiDBUtils;
import com.cloud.api.query.dao.ServiceOfferingJoinDao;
import com.cloud.api.query.vo.ServiceOfferingJoinVO;
import com.cloud.capacity.Capacity;
import com.cloud.capacity.CapacityManager;
import com.cloud.configuration.Config;
import com.cloud.configuration.ConfigurationManager;
import com.cloud.configuration.ConfigurationManagerImpl;
import com.cloud.configuration.Resource.ResourceType;
import com.cloud.dc.DataCenter;
import com.cloud.dc.DataCenter.NetworkType;
import com.cloud.dc.DataCenterVO;
import com.cloud.dc.DedicatedResourceVO;
import com.cloud.dc.HostPodVO;
import com.cloud.dc.Pod;
import com.cloud.dc.Vlan;
import com.cloud.dc.Vlan.VlanType;
import com.cloud.dc.VlanVO;
import com.cloud.dc.dao.ClusterDao;
import com.cloud.dc.dao.DataCenterDao;
import com.cloud.dc.dao.DedicatedResourceDao;
import com.cloud.dc.dao.HostPodDao;
import com.cloud.dc.dao.VlanDao;
import com.cloud.deploy.DataCenterDeployment;
import com.cloud.deploy.DeployDestination;
import com.cloud.deploy.DeploymentPlan;
import com.cloud.deploy.DeploymentPlanner;
import com.cloud.deploy.DeploymentPlanner.ExcludeList;
import com.cloud.deploy.DeploymentPlanningManager;
import com.cloud.deploy.PlannerHostReservationVO;
import com.cloud.deploy.dao.PlannerHostReservationDao;
import com.cloud.deployasis.UserVmDeployAsIsDetailVO;
import com.cloud.deployasis.dao.TemplateDeployAsIsDetailsDao;
import com.cloud.deployasis.dao.UserVmDeployAsIsDetailsDao;
import com.cloud.domain.Domain;
import com.cloud.domain.DomainVO;
import com.cloud.domain.dao.DomainDao;
import com.cloud.dr.cluster.DisasterRecoveryHelper;
import com.cloud.dr.cluster.DrVmOperationGuard;
import com.cloud.dr.cluster.DrVmOperationGuard.Operation;
import com.cloud.dr.cluster.DrVolumeOperationGuard;
import com.cloud.event.ActionEvent;
import com.cloud.event.ActionEventUtils;
import com.cloud.event.EventTypes;
import com.cloud.event.UsageEventUtils;
import com.cloud.event.UsageEventVO;
import com.cloud.event.dao.UsageEventDao;
import com.cloud.exception.AffinityConflictException;
import com.cloud.exception.AgentUnavailableException;
import com.cloud.exception.CloudException;
import com.cloud.exception.ConcurrentOperationException;
import com.cloud.exception.InsufficientAddressCapacityException;
import com.cloud.exception.InsufficientCapacityException;
import com.cloud.exception.InsufficientServerCapacityException;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.ManagementServerException;
import com.cloud.exception.OperationTimedoutException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.exception.ResourceUnavailableException;
import com.cloud.exception.StorageUnavailableException;
import com.cloud.exception.UnsupportedServiceException;
import com.cloud.exception.VirtualMachineMigrationException;
import com.cloud.gpu.GPU;
import com.cloud.ha.HighAvailabilityManager;
import com.cloud.ftctl.FtctlLifecyclePolicy;
import com.cloud.host.Host;
import com.cloud.host.HostVO;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.hypervisor.Hypervisor.HypervisorType.Functionality;
import com.cloud.hypervisor.HypervisorGuruManager;
import com.cloud.hypervisor.dao.HypervisorCapabilitiesDao;
import com.cloud.hypervisor.kvm.dpdk.DpdkHelper;
import com.cloud.kubernetes.cluster.KubernetesServiceHelper;
import com.cloud.network.IpAddressManager;
import com.cloud.network.Network;
import com.cloud.network.Network.GuestType;
import com.cloud.network.Network.IpAddresses;
import com.cloud.network.Network.Provider;
import com.cloud.network.Network.Service;
import com.cloud.network.NetworkModel;
import com.cloud.network.Networks.TrafficType;
import com.cloud.network.PhysicalNetwork;
import com.cloud.network.as.AutoScaleManager;
import com.cloud.network.dao.FirewallRulesDao;
import com.cloud.network.dao.IPAddressDao;
import com.cloud.network.dao.IPAddressVO;
import com.cloud.network.dao.LoadBalancerVMMapDao;
import com.cloud.network.dao.LoadBalancerVMMapVO;
import com.cloud.network.dao.NetworkDao;
import com.cloud.network.dao.NetworkServiceMapDao;
import com.cloud.network.dao.NetworkVO;
import com.cloud.network.dao.NsxProviderDao;
import com.cloud.network.dao.PhysicalNetworkDao;
import com.cloud.network.element.NsxProviderVO;
import com.cloud.network.element.UserDataServiceProvider;
import com.cloud.network.guru.NetworkGuru;
import com.cloud.network.lb.LoadBalancingRulesManager;
import com.cloud.network.router.CommandSetupHelper;
import com.cloud.network.router.NetworkHelper;
import com.cloud.network.router.VpcVirtualNetworkApplianceManager;
import com.cloud.network.rules.FirewallManager;
import com.cloud.network.rules.FirewallRuleVO;
import com.cloud.network.rules.PortForwardingRuleVO;
import com.cloud.network.rules.RulesManager;
import com.cloud.network.rules.dao.PortForwardingRulesDao;
import com.cloud.network.security.SecurityGroup;
import com.cloud.network.security.SecurityGroupManager;
import com.cloud.network.security.SecurityGroupVO;
import com.cloud.network.security.SecurityGroupService;

import com.cloud.network.security.dao.SecurityGroupDao;
import com.cloud.network.vpc.VpcManager;
import com.cloud.offering.DiskOffering;
import com.cloud.offering.NetworkOffering;
import com.cloud.offering.NetworkOffering.Availability;
import com.cloud.offering.ServiceOffering;
import com.cloud.offerings.NetworkOfferingVO;
import com.cloud.offerings.dao.NetworkOfferingDao;
import com.cloud.org.Cluster;
import com.cloud.org.Grouping;
import com.cloud.resource.ResourceManager;
import com.cloud.resource.ResourceState;
import com.cloud.resourcelimit.CheckedReservation;
import com.cloud.server.ManagementServer;
import com.cloud.server.ManagementService;
import com.cloud.server.ResourceTag;
import com.cloud.server.StatsCollector;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.service.dao.ServiceOfferingDetailsDao;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.GuestOS;
import com.cloud.storage.GuestOSCategoryVO;
import com.cloud.storage.GuestOSVO;
import com.cloud.storage.LaunchPermissionVO;
import com.cloud.storage.ScopeType;
import com.cloud.storage.Snapshot;
import com.cloud.storage.SnapshotVO;
import com.cloud.storage.Storage;
import com.cloud.storage.Storage.ImageFormat;
import com.cloud.storage.Storage.StoragePoolType;
import com.cloud.storage.Storage.TemplateType;
import com.cloud.storage.StorageManager;
import com.cloud.storage.StoragePool;
import com.cloud.storage.StoragePoolStatus;
import com.cloud.storage.VMTemplateStorageResourceAssoc;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeAllocationLifecycle;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.storage.VolumeApiService;
import com.cloud.storage.VolumeDetailVO;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.clvm.ClvmPoolManager;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.storage.dao.GuestOSCategoryDao;
import com.cloud.storage.dao.GuestOSDao;
import com.cloud.storage.dao.LaunchPermissionDao;
import com.cloud.storage.dao.SnapshotDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.storage.dao.VMTemplateZoneDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.snapshot.SnapshotApiService;
import com.cloud.tags.ResourceTagVO;
import com.cloud.tags.dao.ResourceTagDao;
import com.cloud.template.TemplateApiService;
import com.cloud.template.TemplateManager;
import com.cloud.template.VirtualMachineTemplate;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.AccountService;
import com.cloud.user.AccountVO;
import com.cloud.user.ResourceLimitService;
import com.cloud.user.SSHKeyPairVO;
import com.cloud.user.User;
import com.cloud.user.UserData;
import com.cloud.user.UserStatisticsVO;
import com.cloud.user.UserVO;
import com.cloud.user.VmDiskStatisticsVO;
import com.cloud.user.dao.AccountDao;
import com.cloud.user.dao.SSHKeyPairDao;
import com.cloud.user.dao.UserDao;
import com.cloud.user.dao.UserDataDao;
import com.cloud.user.dao.UserStatisticsDao;
import com.cloud.user.dao.VmDiskStatisticsDao;
import com.cloud.uservm.UserVm;
import com.cloud.utils.DateUtil;
import com.cloud.utils.Journal;
import com.cloud.utils.NumbersUtil;
import com.cloud.utils.Pair;
import com.cloud.utils.StringUtils;
import com.cloud.utils.component.ComponentContext;
import com.cloud.utils.component.ManagerBase;
import com.cloud.utils.concurrency.NamedThreadFactory;
import com.cloud.utils.crypt.DBEncryptionUtil;
import com.cloud.utils.crypt.RSAHelper;
import com.cloud.utils.db.DB;
import com.cloud.utils.db.EntityManager;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.db.TransactionCallbackNoReturn;
import com.cloud.utils.db.TransactionCallbackWithException;
import com.cloud.utils.db.TransactionCallbackWithExceptionNoReturn;
import com.cloud.utils.db.TransactionStatus;
import com.cloud.utils.db.UUIDManager;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.exception.ExceptionProxyObject;
import com.cloud.utils.exception.ExecutionException;
import com.cloud.utils.fsm.NoTransitionException;
import com.cloud.utils.net.Ip;
import com.cloud.utils.net.NetUtils;
import com.cloud.vm.VirtualMachine.State;
import com.cloud.vm.dao.DomainRouterDao;
import com.cloud.vm.dao.InstanceGroupDao;
import com.cloud.vm.dao.InstanceGroupVMMapDao;
import com.cloud.vm.dao.NicDao;
import com.cloud.vm.dao.NicExtraDhcpOptionDao;
import com.cloud.vm.dao.UserVmDao;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.dao.VbmcDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;
import com.cloud.vm.dao.VmGuestNetworkStateDao;
import com.cloud.vm.dao.VmStatsDao;
import com.cloud.vm.snapshot.VMSnapshot;
import com.cloud.vm.snapshot.VMSnapshotDetailsVO;
import com.cloud.vm.snapshot.VMSnapshotManager;
import com.cloud.vm.snapshot.VMSnapshotVO;
import com.cloud.vm.snapshot.dao.VMSnapshotDao;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;


public class UserVmManagerImpl extends ManagerBase implements UserVmManager, VirtualMachineGuru, Configurable, VmWorkJobHandler {
    @Inject private VmCloneBatchManager cloneBatches;
    @Inject private org.apache.cloudstack.framework.jobs.VmStorageOperations storageOperations;
    @Inject private com.cloud.storage.VolumeAllocationService allocationService;
    @Inject private org.apache.cloudstack.storage.volume.VolumeImportUnmanageService volumeImportAllocationService;

    public static final String VM_WORK_JOB_HANDLER = UserVmManagerImpl.class.getSimpleName();
    private final VmWorkJobHandlerProxy fastCloneJobHandler = new VmWorkJobHandlerProxy(this);

    @Inject
    private com.cloud.storage.VmStorageSelectionService storageSelectionService;

    @Inject
    AsyncJobManager fastCloneJobManager;
    @Inject
    VmWorkJobDao fastCloneWorkJobDao;

    /**
     * The number of seconds to wait before timing out when trying to acquire a global lock.
     */
    private static final int ACQUIRE_GLOBAL_LOCK_TIMEOUT_FOR_COOPERATION = 3;

    private static final long GiB_TO_BYTES = 1024 * 1024 * 1024;
    private static final long DEFAULT_VM_IMPORT_TEMPLATE_SIZE = 1L * GiB_TO_BYTES;

    private static final String VM_IMPORT_DEFAULT_TEMPLATE_NAME = "system-default-vm-import-dummy-template.iso";
    private static final String KVM_VM_IMPORT_DEFAULT_TEMPLATE_NAME = "kvm-default-vm-import-dummy-template";
    private static final String KVM_STORAGE_SNAPSHOT_DETAIL = "kvmStorageSnapshot";
    private static final String KVM_FILE_BASED_STORAGE_SNAPSHOT_DETAIL = "kvmFileBasedStorageSnapshot";

    private boolean isDefaultVmImportTemplate(VirtualMachineTemplate template) {
        return template != null && StringUtils.isNotBlank(template.getName()) &&
                (KVM_VM_IMPORT_DEFAULT_TEMPLATE_NAME.equals(template.getName()) || VM_IMPORT_DEFAULT_TEMPLATE_NAME.equals(template.getName()));
    }

    private long getTemplateSizeForValidation(VMTemplateVO templateVO) {
        if (templateVO.getSize() != null) {
            return templateVO.getSize();
        }
        if (isDefaultVmImportTemplate(templateVO)) {
            return DEFAULT_VM_IMPORT_TEMPLATE_SIZE;
        }
        return 0L;
    }
    private static final String BACKUP_VALIDATION_NETWORK = "BackupValidationNetwork";
    private static final String DEFAULT_SHARED_NETWORK_OFFERING_WITH_NO_SERVICE = "DefaultSharedNetworkOfferingWithNoService";


    @Inject
    private EntityManager _entityMgr;
    @Inject
    private ResourceScheduleManager resourceScheduleManager;
    @Inject
    private HostDao _hostDao;
    @Inject
    private ServiceOfferingDao serviceOfferingDao;
    @Inject
    private DiskOfferingDao _diskOfferingDao;
    @Inject
    private StoragePoolHostDao cloneStoragePoolHostDao;
    @Inject
    private org.apache.cloudstack.resourcedetail.dao.DiskOfferingDetailsDao allocationDetailsDao;
    @Inject
    private VMTemplateDao _templateDao;
    @Inject
    private VMTemplateZoneDao _templateZoneDao;
    @Inject
    protected TemplateDataStoreDao _templateStoreDao;
    @Inject
    private DomainDao _domainDao;
    @Inject
    private UserVmDao _vmDao;

    @Inject
    private com.cloud.vm.dao.VmIsoMapDao deployIsoMapDao;

    private static final class DeployIsoSelection {
        final long primaryId;
        final List<Long> additionalIds;
        DeployIsoSelection(long primaryId, List<Long> additionalIds) {
            this.primaryId = primaryId;
            this.additionalIds = List.copyOf(additionalIds);
        }
    }

    protected void validateAdditionalDeployIsos(DeployVMCmd cmd, VirtualMachineTemplate template, Account owner) {
        if (cmd.getAdditionalIsoIds().isEmpty()) {
            return;
        }
        if (cmd.isVolumeOrSnapshotProvided() || cmd.isBlankInstance() || template.getFormat() != ImageFormat.ISO
                || !template.isBootable() || cmd.getHypervisor() != HypervisorType.KVM) {
            throw new InvalidParameterValueException("additionalisoids requires a bootable ISO deployment on KVM");
        }
        if (cmd.getAdditionalIsoIds().size() != 1 || cmd.getAdditionalIsoIds().contains(template.getId())) {
            throw new InvalidParameterValueException("Select one additional ISO distinct from the installation ISO");
        }
        String bootOrder = cmd.getDetails().get(VmDetailConstants.BOOT_ORDER);
        if (StringUtils.isNotBlank(bootOrder) && !"cdrom".equalsIgnoreCase(bootOrder)) {
            throw new InvalidParameterValueException("Additional ISO deployment requires bootOrder=cdrom");
        }
        for (Long id : cmd.getAdditionalIsoIds()) {
            VMTemplateVO iso = id == null ? null : _templateDao.findById(id);
            if (iso == null || iso.getRemoved() != null || iso.getFormat() != ImageFormat.ISO || iso.isBootable()) {
                throw new InvalidParameterValueException("Additional ISO must be an available non-bootable ISO");
            }
            _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, false, iso);
            _accountMgr.checkAccess(owner, null, false, iso);
            if (_templateZoneDao.findByZoneTemplate(cmd.getZoneId(), id) == null) {
                throw new InvalidParameterValueException("Additional ISO is not available in the deployment zone");
            }
        }
    }

    protected void validateAdditionalDeployIsoNetworks(DeployVMCmd cmd, List<Long> networkIds) {
        if (cmd.getAdditionalIsoIds().isEmpty() || CollectionUtils.isEmpty(networkIds)) {
            return;
        }
        for (Long networkId : networkIds) {
            if (_networkModel.isProviderForNetwork(Network.Provider.ConfigDrive, networkId)) {
                throw new InvalidParameterValueException("ConfigDrive reserves the second CD-ROM slot; remove the additional ISO or select a network without ConfigDrive before deployment");
            }
        }
    }

    @Inject
    private VolumeDao _volsDao;
    @Inject
    private DataCenterDao _dcDao;
    @Inject
    private FirewallRulesDao _rulesDao;
    @Inject
    private LoadBalancerVMMapDao _loadBalancerVMMapDao;
    @Inject
    private PortForwardingRulesDao _portForwardingDao;
    @Inject
    private IPAddressDao _ipAddressDao;
    @Inject
    private HostPodDao _podDao;
    @Inject
    private NetworkModel _networkModel;
    @Inject
    private NetworkOrchestrationService _networkMgr;
    @Inject
    private AgentManager _agentMgr;
    @Inject
    private ConfigurationManager _configMgr;
    @Inject
    private AccountDao _accountDao;
    @Inject
    private UserDao _userDao;
    @Inject
    private SnapshotDao _snapshotDao;
    @Inject
    private GuestOSDao _guestOSDao;
    @Inject
    private HighAvailabilityManager _haMgr;
    @Inject
    private AlertManager _alertMgr;
    @Inject
    private AccountManager _accountMgr;
    @Inject
    private KMSManager kmsManager;
    @Inject
    private AccountService _accountService;
    @Inject
    private ClusterDao _clusterDao;
    @Inject
    private PrimaryDataStoreDao _storagePoolDao;
    @Inject
    private SecurityGroupManager _securityGroupMgr;
    @Inject
    private NetworkOfferingDao _networkOfferingDao;
    @Inject
    private InstanceGroupDao _vmGroupDao;
    @Inject
    private InstanceGroupVMMapDao _groupVMMapDao;

    @Inject
    private VmInstanceGroupAssignment vmInstanceGroupAssignment;
    @Inject
    private VirtualMachineManager _itMgr;
    @Inject
    private NetworkDao _networkDao;
    @Inject
    private NicDao _nicDao;
    @Inject
    private SharedFSDao sharedFSDao;
    @Inject
    private RulesManager _rulesMgr;
    @Inject
    private LoadBalancingRulesManager _lbMgr;
    @Inject
    private SSHKeyPairDao _sshKeyPairDao;
    @Inject
    private VMInstanceDetailsDao vmInstanceDetailsDao;
    @Inject
    private HypervisorCapabilitiesDao _hypervisorCapabilitiesDao;
    @Inject
    private SecurityGroupDao _securityGroupDao;
    @Inject
    private CapacityManager _capacityMgr;
    @Inject
    private VMInstanceDao _vmInstanceDao;
    @Inject
    private ResourceLimitService _resourceLimitMgr;
    @Inject
    private FirewallManager _firewallMgr;
    @Inject
    private ResourceManager _resourceMgr;
    @Inject
    private NetworkServiceMapDao _ntwkSrvcDao;
    @Inject
    private PhysicalNetworkDao _physicalNetworkDao;
    @Inject
    private VpcManager _vpcMgr;
    @Inject
    private TemplateManager _templateMgr;
    @Inject
    private GuestOSCategoryDao _guestOSCategoryDao;
    @Inject
    private UsageEventDao _usageEventDao;
    @Inject
    private VmDiskStatisticsDao _vmDiskStatsDao;
    @Inject
    private VMSnapshotDao _vmSnapshotDao;
    @Inject
    private VMSnapshotDetailsDao vmSnapshotDetailsDao;
    @Inject
    private VMSnapshotManager _vmSnapshotMgr;
    @Inject
    private AffinityGroupVMMapDao _affinityGroupVMMapDao;
    @Inject
    private AffinityGroupDao _affinityGroupDao;
    @Inject
    private DedicatedResourceDao _dedicatedDao;
    @Inject
    private AffinityGroupService _affinityGroupService;
    @Inject
    private PlannerHostReservationDao _plannerHostReservationDao;
    @Inject
    private ServiceOfferingDetailsDao serviceOfferingDetailsDao;
    @Inject
    private UserStatisticsDao _userStatsDao;
    @Inject
    private VlanDao _vlanDao;
    @Inject
    private VolumeService _volService;
    @Inject
    private VolumeDataFactory volFactory;
    @Inject
    private UUIDManager _uuidMgr;
    @Inject
    private DeploymentPlanningManager _planningMgr;
    @Inject
    private VolumeApiService _volumeService;
    @Inject
    private DataStoreManager _dataStoreMgr;
    @Inject
    private StorageStrategyFactory migrationStorageStrategies;
    @Inject
    private EndPointSelector cloneStagingEndpoints;
    @Inject
    private VpcVirtualNetworkApplianceManager _virtualNetAppliance;
    @Inject
    private DomainRouterDao _routerDao;
    @Inject
    private VMNetworkMapDao _vmNetworkMapDao;
    @Inject
    private IpAddressManager _ipAddrMgr;
    @Inject
    private NicExtraDhcpOptionDao _nicExtraDhcpOptionDao;
    @Inject
    private TemplateApiService _tmplService;
    @Inject
    private ConfigurationDao _configDao;
    @Inject
    private DpdkHelper dpdkHelper;
    @Inject
    private ResourceTagDao resourceTagDao;
    @Inject
    private TemplateDeployAsIsDetailsDao templateDeployAsIsDetailsDao;
    @Inject
    private UserVmDeployAsIsDetailsDao userVmDeployAsIsDetailsDao;
    @Inject
    private DataStoreProviderManager _dataStoreProviderMgr;
    @Inject
    private StorageManager storageManager;
    @Inject
    private ServiceOfferingJoinDao serviceOfferingJoinDao;
    @Inject
    private BackupDao backupDao;
    @Inject
    private BackupManager backupManager;
    @Inject
    private org.apache.cloudstack.backup.AblestackBackupVmRemovalGuard ablestackBackupVmRemovalGuard;
    @Inject
    private org.apache.cloudstack.backup.AblestackRestoreInstanceCleanup ablestackRestoreInstanceCleanup;
    @Inject
    private org.apache.cloudstack.backup.AblestackBackupOperationGuard ablestackBackupOperationGuard;
    @Inject
    private FtctlLifecyclePolicy ftctlLifecyclePolicy;
    @Inject
    private ManagementServer _managementServer;
    @Inject
    private SnapshotApiService _snapshotService;
    @Inject
    private SnapshotService _snapService;
    @Inject
    private InternalBackupService internalBackupService;
    @Inject
    private AnnotationDao annotationDao;
    @Inject
    private VmStatsDao vmStatsDao;
    @Inject
    private VmGuestNetworkStateDao vmGuestNetworkStateDao;
    @Inject
    private DataCenterDao dataCenterDao;
    @Inject
    private MessageBus messageBus;
    @Inject
    protected CommandSetupHelper commandSetupHelper;
    @Autowired
    @Qualifier("networkHelper")
    protected NetworkHelper nwHelper;
    @Inject
    ReservationDao reservationDao;
    @Inject
    ResourceLimitService resourceLimitService;
    @Inject
    SnapshotPolicyDao snapshotPolicyDao;
    @Inject
    BackupScheduleDao backupScheduleDao;

    @Inject
    StatsCollector statsCollector;
    @Inject
    LaunchPermissionDao launchPermissionDao;
    @Inject
    private UserDataDao userDataDao;

    @Inject
    protected SnapshotHelper snapshotHelper;

    @Inject
    private AutoScaleManager autoScaleManager;

    @Inject
    NsxProviderDao nsxProviderDao;
    @Inject
    private HypervisorGuruManager _hvGuruMgr;
    @Inject
    VolumeDetailsDao volumeDetailsDao;

    @Inject
    NetworkService networkService;

    @Inject
    SnapshotDataFactory snapshotDataFactory;

    @Inject
    ExtensionHelper extensionHelper;

    @Inject
    ClvmPoolManager clvmPoolManager;

    private ScheduledExecutorService _executor = null;
    private ScheduledExecutorService _flattenExecutor = null;
    private ScheduledExecutorService _flattenProgressExecutor = null;
    private ScheduledExecutorService _vmIpFetchExecutor = null;
    private int _expungeInterval;
    private int _expungeDelay;
    private int _flattenInterval;
    private int _flattenProgressInterval;
    private boolean _dailyOrHourly = false;
    private int capacityReleaseInterval;
    private ExecutorService _vmIpFetchThreadExecutor;
    private List<KubernetesServiceHelper> kubernetesServiceHelpers;
    private List<DisasterRecoveryHelper> disasterRecoveryHelpers;


    private String _instance;
    private boolean _instanceNameFlag;
    private int _scaleRetry;
    private Map<Long, VmAndCountDetails> vmIdCountMap = new ConcurrentHashMap<>();

    protected static long ROOT_DEVICE_ID = 0;
    private static final String FAST_CLONE_STATUS = "clone.fast.status";
    private static final String FAST_CLONE_OPERATION_ID = "clone.fast.operation.id";
    private static final String FAST_CLONE_ROLE = "clone.fast.role";
    private static final String FAST_CLONE_ROLE_SOURCE = "source";
    private static final String FAST_CLONE_ROLE_CLONE = "clone";
    private static final String FAST_CLONE_SOURCE_VM_ID = "clone.fast.source.vm.id";
    private static final String FAST_CLONE_BACKING_PATH = "clone.fast.backing.path";
    private static final String FAST_CLONE_OVERLAY_PATH = "clone.fast.overlay.path";
    private static final String FAST_CLONE_FLATTEN_STATUS = "clone.fast.flatten.status";
    private static final String FAST_CLONE_FLATTEN_PENDING = "pending";
    private static final String FAST_CLONE_FLATTEN_RUNNING = "running";
    private static final String FAST_CLONE_FLATTEN_DONE = "done";
    private static final String FAST_CLONE_FLATTENED = "flattened";
    private static final String FAST_CLONE_FLATTEN_PROGRESS = "clone.fast.flatten.progress";
    private static final String FAST_CLONE_FLATTEN_RUNNING_DETAIL_PREFIX = FAST_CLONE_FLATTEN_RUNNING + ":";
    private static final String FAST_CLONE_HOST_ID = "clone.fast.host.id";
    private static final String FAST_CLONE_SOURCE_PREPARING = "preparing";
    private static final String FAST_CLONE_CAPTURE_JOB = "clone.fast.running.capture.job";
    private static final String FAST_CLONE_SOURCE_PREPARED = "prepared";
    private static final String FAST_CLONE_SOURCE_COMMITTING = "committing";
    private static final String FAST_CLONE_SOURCE_FAILED = "failed";

    private static final int MAX_HTTP_GET_LENGTH = 2 * MAX_USER_DATA_LENGTH_BYTES;
    private static final int NUM_OF_2K_BLOCKS = 512;
    private static final int MAX_HTTP_POST_LENGTH = NUM_OF_2K_BLOCKS * MAX_USER_DATA_LENGTH_BYTES;
    private final Type jobParamsType = new TypeToken<HashMap<String, String>>() {}.getType();

    public List<KubernetesServiceHelper> getKubernetesServiceHelpers() {
        return kubernetesServiceHelpers;
    }

    public void setKubernetesServiceHelpers(final List<KubernetesServiceHelper> kubernetesServiceHelpers) {
        this.kubernetesServiceHelpers = kubernetesServiceHelpers;
    }

    public List<DisasterRecoveryHelper> getDisasterRecoveryHelpers() {
        return disasterRecoveryHelpers;
    }

    public void setDisasterRecoveryHelpers(final List<DisasterRecoveryHelper> disasterRecoveryHelpers) {
        this.disasterRecoveryHelpers = disasterRecoveryHelpers;
    }


    @Inject
    private OrchestrationService _orchSrvc;

    @Inject
    private VolumeOrchestrationService volumeMgr;

    @Inject
    private ManagementService _mgr;

    @Inject
    private UserDataManager userDataManager;

    @Inject
    VnfTemplateManager vnfTemplateManager;

    @Inject
    VbmcDao vbmcDao;

    @Inject
    SnapshotDataFactory snapshotFactory;

    private static final ConfigKey<Integer> VmIpFetchWaitInterval = new ConfigKey<Integer>("Advanced", Integer.class, "externaldhcp.vmip.retrieval.interval", "180",
            "Wait Interval (in seconds) for shared network vm dhcp ip addr fetch for next iteration ", true);

    private static final ConfigKey<Integer> VmIpFetchTrialMax = new ConfigKey<Integer>("Advanced", Integer.class, "externaldhcp.vmip.max.retry", "10",
            "The max number of retrieval times for shared entwork vm dhcp ip fetch, in case of failures", true);

    private static final ConfigKey<Integer> VmIpFetchThreadPoolMax = new ConfigKey<Integer>("Advanced", Integer.class, "externaldhcp.vmipFetch.threadPool.max", "10",
            "number of threads for fetching vms ip address", true);

    private static final ConfigKey<Integer> VmIpFetchTaskWorkers = new ConfigKey<Integer>("Advanced", Integer.class, "externaldhcp.vmipfetchtask.workers", "10",
            "number of worker threads for vm ip fetch task ", true);

    private static final ConfigKey<Boolean> AllowDeployVmIfGivenHostFails = new ConfigKey<Boolean>("Advanced", Boolean.class, "allow.deploy.vm.if.deploy.on.given.host.fails", "false",
            "allow vm to deploy on different host if vm fails to deploy on the given host ", true);

    private static final ConfigKey<Boolean> EnableAdditionalVmConfig = new ConfigKey<>("Advanced", Boolean.class,
            "enable.additional.vm.configuration", "true", "allow additional arbitrary configuration to vm", true, ConfigKey.Scope.Account);

    private static final ConfigKey<String> KvmAdditionalConfigAllowList = new ConfigKey<>(String.class,
    "allow.additional.vm.configuration.list.kvm", "Advanced", "", "Comma separated list of allowed additional configuration options.", true, ConfigKey.Scope.Account, null, null, EnableAdditionalVmConfig.key(), null, null, ConfigKey.Kind.CSV, null);

    private static final ConfigKey<String> XenServerAdditionalConfigAllowList = new ConfigKey<>(String.class,
    "allow.additional.vm.configuration.list.xenserver", "Advanced", "", "Comma separated list of allowed additional configuration options", true, ConfigKey.Scope.Global, null, null, EnableAdditionalVmConfig.key(), null, null, ConfigKey.Kind.CSV, null);

    private static final ConfigKey<String> VmwareAdditionalConfigAllowList = new ConfigKey<>(String.class,
    "allow.additional.vm.configuration.list.vmware", "Advanced", "", "Comma separated list of allowed additional configuration options.", true, ConfigKey.Scope.Global, null, null, EnableAdditionalVmConfig.key(), null, null, ConfigKey.Kind.CSV, null);

    private static final ConfigKey<Boolean> VmDestroyForcestop = new ConfigKey<Boolean>("Advanced", Boolean.class, "vm.destroy.forcestop", "false",
            "On destroy, force-stop takes this value ", true);

    @Override
    public UserVmVO getVirtualMachine(long vmId) {
        return _vmDao.findById(vmId);
    }

    @Override
    public List<? extends UserVm> getVirtualMachines(long hostId) {
        return _vmDao.listByHostId(hostId);
    }

    protected void resourceCountIncrement(long accountId, Boolean displayVm, ServiceOffering serviceOffering, VirtualMachineTemplate template,
            Boolean countDisplayFalseInResourceCount) {
        if (!VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
            _resourceLimitMgr.incrementVmResourceCount(accountId, displayVm, serviceOffering, template, countDisplayFalseInResourceCount);
        }
    }

    protected void resourceCountDecrement(long accountId, Boolean displayVm, ServiceOffering serviceOffering, VirtualMachineTemplate template,
            Boolean enforceResourceLimitOnDisplayFalse) {
        if (!VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
            _resourceLimitMgr.decrementVmResourceCount(accountId, displayVm, serviceOffering, template, enforceResourceLimitOnDisplayFalse);
        }
    }

    public class VmAndCountDetails {
        long vmId;
        int  retrievalCount = VmIpFetchTrialMax.value();


        public VmAndCountDetails() {
        }

        public VmAndCountDetails (long vmId, int retrievalCount) {
            this.vmId = vmId;
            this.retrievalCount = retrievalCount;
        }

        public VmAndCountDetails (long vmId) {
            this.vmId = vmId;
        }

        public int getRetrievalCount() {
            return retrievalCount;
        }

        public void setRetrievalCount(int retrievalCount) {
            this.retrievalCount = retrievalCount;
        }

        public long getVmId() {
            return vmId;
        }

        public void setVmId(long vmId) {
            this.vmId = vmId;
        }

        public void decrementCount() {
            this.retrievalCount--;

        }
    }

    // A STATIC SharedFS owns its default NIC address. Generic L2 discovery can
    // report an alias and must never replace this explicit primary identity.
    protected boolean isStaticSharedFsPrimaryNic(final NicVO nic) {
        if (nic == null || !nic.isDefaultNic()) {
            return false;
        }
        final SharedFSVO sharedFS = sharedFSDao.findByVm(nic.getInstanceId());
        return sharedFS != null && Objects.equals(sharedFS.getVmId(), nic.getInstanceId())
                && sharedFS.getNetworkMode() == SharedFS.NetworkMode.STATIC;
    }

    private NicVO pendingNic(long nicId, VmAndCountDetails request) {
        if (request == null || vmIdCountMap.get(nicId) != request) {
            return null;
        }
        NicVO nic = _nicDao.findById(nicId);
        if (nic == null || nic.getRemoved() != null || !Objects.equals(nic.getInstanceId(), request.getVmId())) {
            if (vmIdCountMap.remove(nicId, request)) {
                logger.debug("Removed stale NIC [{}] from IP discovery for VM [{}]", nicId, request.getVmId());
            }
            return null;
        }
        return nic;
    }

    // Cover deletion between the post-agent lookup and the database write.
    private boolean updateActiveNic(NicVO nic) {
        SearchCriteria<NicVO> active = _nicDao.createSearchCriteria();
        active.addAnd("id", SearchCriteria.Op.EQ, nic.getId());
        active.addAnd("instanceId", SearchCriteria.Op.EQ, nic.getInstanceId());
        active.addAnd("removed", SearchCriteria.Op.NULL);
        return _nicDao.update(nic, active) == 1;
    }

    private class VmIpAddrFetchThread extends ManagedContextRunnable {
        private final VmAndCountDetails request;
        long nicId;
        long vmId;
        String vmName;
        String vmUuid;
        boolean isWindows;
        Long hostId;
        String networkCidr;
        String macAddress;

        public VmIpAddrFetchThread(long vmId, String vmUuid, long nicId, String instanceName, boolean windows, Long hostId, String networkCidr, String macAddress) {
            this.request = vmIdCountMap.get(nicId);
            this.vmId = vmId;
            this.vmUuid = vmUuid;
            this.nicId = nicId;
            this.vmName = instanceName;
            this.isWindows = windows;
            this.hostId = hostId;
            this.networkCidr = networkCidr;
            this.macAddress = macAddress;
        }

        @Override
        protected void runInContext() {
            GetVmIpAddressCommand cmd = new GetVmIpAddressCommand(vmName, networkCidr, isWindows, macAddress);
            boolean decrementCount = true;

            NicVO nic = pendingNic(nicId, request);
            if (nic == null) {
                return;
            }
            try {
                if (isStaticSharedFsPrimaryNic(nic)) {
                    decrementCount = false;
                    vmIdCountMap.remove(nicId, request);
                    logger.debug("Preserving STATIC SharedFS primary IPv4 for VM [{}] NIC [{}]; skipping generic IP discovery", vmId, nicId);
                    return;
                }
                logger.debug("Trying IP retrieval for Instance [ID: {}, UUID: {}, name: {}], NIC {}", vmId, vmUuid, vmName, nic);
                Answer answer = _agentMgr.send(hostId, cmd);
                // Recheck ownership after the agent call: the policy may have
                // become STATIC while the discovery response was in flight.
                nic = pendingNic(nicId, request);
                if (nic == null) {
                    decrementCount = false;
                    return;
                }
                if (isStaticSharedFsPrimaryNic(nic)) {
                    decrementCount = false;
                    vmIdCountMap.remove(nicId, request);
                    logger.debug("Preserving STATIC SharedFS primary IPv4 for VM [{}] NIC [{}]; discarding delayed IP discovery", vmId, nicId);
                    return;
                }
                if (answer.getResult()) {
                    String vmIp = answer.getDetails();
                    if (vmIp == null) {
                        // we got a valid response and the NIC does not have an IP assigned, as such we will update the database with null
                        if (nic.getIPv4Address() != null) {
                            nic.setIPv4Address(null);
                            updateActiveNic(nic);
                        }
                    } else if (NetUtils.isValidIp4(vmIp)) {
                        // set this vm ip addr in vm nic.
                        nic.setIPv4Address(vmIp);
                        if (updateActiveNic(nic)) {
                            logger.debug("Instance [ID: {}, UUID: {}, name: {}] - IP {} retrieved successfully", vmId, vmUuid, vmName, vmIp);
                            vmIdCountMap.remove(nicId, request);
                            decrementCount = false;
                            ActionEventUtils.onActionEvent(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM,
                                    Domain.ROOT_DOMAIN, EventTypes.EVENT_NETWORK_EXTERNAL_DHCP_VM_IPFETCH,
                                    String.format("Instance [ID: %d, UUID: %s, name: %s], NIC %s, IP address %s got fetched successfully",
                                            vmId, vmUuid, vmName, nic, vmIp), vmId, ApiCommandResourceType.VirtualMachine.toString());
                        }
                    }
                } else {
                    // since no changes are being done, we should not decrement IP usage
                    decrementCount = false;
                    if (answer.getDetails() != null) {
                        logger.debug("Failed to get Instance IP for Instance [ID: {}, UUID: {}, name: {}], details: {}",
                                vmId, vmUuid, vmName, answer.getDetails());
                    }
                }
            } catch (OperationTimedoutException e) {
                logger.warn("Timed Out", e);
            } catch (AgentUnavailableException e) {
                logger.warn("Agent Unavailable ", e);
            } finally {
                if (decrementCount) {
                    vmIdCountMap.computeIfPresent(nicId, (id, current) -> {
                        if (current == request) {
                            current.decrementCount();
                        }
                        return current;
                    });
                }
            }
        }
    }

    private void addVmUefiBootOptionsToParams(Map<VirtualMachineProfile.Param, Object> params, String bootType, String bootMode) {
        if (logger.isTraceEnabled()) {
            logger.trace(String.format("Adding boot options (%s, %s, %s) into the param map for Instance start as UEFI detail(%s=%s) found for the Instance",
                    VirtualMachineProfile.Param.UefiFlag.getName(),
                    VirtualMachineProfile.Param.BootType.getName(),
                    VirtualMachineProfile.Param.BootMode.getName(),
                    bootType,
                    bootMode));
        }
        params.put(VirtualMachineProfile.Param.UefiFlag, "Yes");
        params.put(VirtualMachineProfile.Param.BootType, bootType);
        params.put(VirtualMachineProfile.Param.BootMode, bootMode);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_RESETPASSWORD, eventDescription = "resetting Vm password", async = true)
    public UserVm resetVMPassword(ResetVMPasswordCmd cmd, String password) throws ResourceUnavailableException, InsufficientCapacityException {
        Account caller = CallContext.current().getCallingAccount();
        Long vmId = cmd.getId();
        UserVmVO userVm = _vmDao.findById(cmd.getId());

        // Do parameters input validation
        if (userVm == null) {
            throw new InvalidParameterValueException("unable to find an Instance with id " + cmd.getId());
        }

        _vmDao.loadDetails(userVm);

        if (userVm.getDetail(ConsoleBootstrap.KEY) != null) {
            throw new InvalidParameterValueException("This image supports first boot console initialization only");
        }
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(userVm.getTemplateId());
        if (template == null || !template.isEnablePassword()) {
            throw new InvalidParameterValueException("Fail to reset password for the Instance, the Template is not password enabled");
        }

        if (userVm.getState() == State.Error || userVm.getState() == State.Expunging) {
            logger.error("vm is not in the right state: {}", userVm);
            throw new InvalidParameterValueException(String.format("Vm %s is not in the right state", userVm));
        }

        if (userVm.getState() != State.Stopped) {
            logger.error("vm is not in the right state: {}", userVm);
            throw new InvalidParameterValueException(String.format("Vm %s should be stopped to do password reset", userVm));
        }

        _accountMgr.checkAccess(caller, null, true, userVm);

        boolean result = resetVMPasswordInternal(vmId, password);

        if (result) {
            userVm.setPassword(password);
        } else {
            throw new CloudRuntimeException("Failed to reset password for the Instance ");
        }

        return userVm;
    }

    private boolean resetVMPasswordInternal(Long vmId, String password) throws ResourceUnavailableException, InsufficientCapacityException {
        long userId = CallContext.current().getCallingUserId();
        VMInstanceVO vmInstance = _vmDao.findById(vmId);

        if (StringUtils.isEmpty(password)) {
            return false;
        }

        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());
        if (template.isEnablePassword()) {
            Nic defaultNic = _networkModel.getDefaultNic(vmId);
            if (defaultNic == null) {
                logger.error("Unable to reset password for Instance " + vmInstance + " as the Instance doesn't have default NIC");
                return false;
            }

            Network defaultNetwork = _networkDao.findById(defaultNic.getNetworkId());
            NicProfile defaultNicProfile = new NicProfile(defaultNic, defaultNetwork, null, null, null, _networkModel.isSecurityGroupSupportedInNetwork(defaultNetwork),
                    _networkModel.getNetworkTag(template.getHypervisorType(), defaultNetwork));
            VirtualMachineProfile vmProfile = new VirtualMachineProfileImpl(vmInstance);
            vmProfile.setParameter(VirtualMachineProfile.Param.VmPassword, password);

            UserDataServiceProvider element = _networkMgr.getPasswordResetProvider(defaultNetwork);
            if (element == null) {
                throw new CloudRuntimeException("Can't find network element for " + Service.UserData.getName() + " provider needed for password reset");
            }

            boolean result = element.savePassword(defaultNetwork, defaultNicProfile, vmProfile);

            // Need to reboot the virtual machine so that the password gets
            // redownloaded from the DomR, and reset on the VM
            if (!result) {
                logger.debug("Failed to reset password for the Instance; no need to reboot the Instance");
                return false;
            } else {
                final UserVmVO userVm = _vmDao.findById(vmId);
                _vmDao.loadDetails(userVm);
                // update the password in vm_details table too
                // Check if an SSH key pair was selected for the instance and if so
                // use it to encrypt & save the vm password
                encryptAndStorePassword(userVm, password);

                if (vmInstance.getState() == State.Stopped) {
                    logger.debug("Vm " + vmInstance + " is stopped, not rebooting it as a part of password reset");
                    return true;
                }

                if (rebootVirtualMachine(userId, vmId, false, false) == null) {
                    logger.warn("Failed to reboot the Instance " + vmInstance);
                    return false;
                } else {
                    logger.debug("Instance " + vmInstance + " is rebooted successfully as a part of password reset");
                    return true;
                }
            }
        } else {
            if (logger.isDebugEnabled()) {
                logger.debug("Reset password called for a Instance that is not using a password enabled Template");
            }
            return false;
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_RESETUSERDATA, eventDescription = "resetting VM userdata", async = true)
    public UserVm resetVMUserData(ResetVMUserDataCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException {

        Account caller = CallContext.current().getCallingAccount();
        Long vmId = cmd.getId();
        UserVmVO userVm = _vmDao.findById(cmd.getId());

        if (userVm == null) {
            throw new InvalidParameterValueException("unable to find an Instance by id" + cmd.getId());
        }
        if (UserVmManager.SHAREDFSVM.equals(userVm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }
        if (Hypervisor.HypervisorType.External.equals(userVm.getHypervisorType())) {
            logger.error("Reset VM userdata not supported for {} as it is {} hypervisor instance",
                    userVm, Hypervisor.HypervisorType.External.name());
            throw new InvalidParameterValueException(String.format("Operation not supported for instance: %s",
                    userVm.getName()));
        }
        _accountMgr.checkAccess(caller, null, true, userVm);

        userVm = _vmDao.acquireInLockTable(vmId, 1);
        if (userVm == null) {
            throw new CloudRuntimeException("Another operation is changing this instance; retry the user data reset after it finishes");
        }
        try {
            return resetVMUserDataLocked(cmd, userVm);
        } finally {
            _vmDao.releaseFromLockTable(vmId);
        }
    }

    protected UserVm resetVMUserDataLocked(ResetVMUserDataCmd cmd, UserVmVO userVm)
            throws ResourceUnavailableException, InsufficientCapacityException {
        Account caller = CallContext.current().getCallingAccount();
        Long vmId = userVm.getId();
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(userVm.getTemplateId());

        // Do parameters input validation

        if (userVm.getState() != State.Stopped) {
            logger.error("vm ({}) should be stopped to do UserData reset. current state: {}", userVm, userVm.getState());
            throw new InvalidParameterValueException(String.format("VM %s should be stopped to do UserData reset", userVm));
        }

        Long userDataId = cmd.getUserdataId();
        if (userDataId != null) {
            UserData userData = userDataDao.findById(userDataId);
            if (userData == null) {
                throw new InvalidParameterValueException("Unable to find user data with the specified ID.");
            }
            _accountMgr.checkAccess(caller, null, false, userData);
        }

        String userData = cmd.getUserData();
        String userDataDetails = null;
        if (MapUtils.isNotEmpty(cmd.getUserdataDetails())) {
            userDataDetails = cmd.getUserdataDetails().toString();
        }
        userData = finalizeUserData(userData, userDataId, template);
        userData = userDataManager.validateUserData(userData, cmd.getHttpMethod());

        List<Nic> targets = userDataResetTargets(userVm);
        String originalData = userVm.getUserData();
        Long originalId = userVm.getUserDataId();
        String originalDetails = userVm.getUserDataDetails();
        try {
            // Providers receive a candidate; failed requests must never create a
            // new library reference or publish an unaccepted body in Cloud DB.
            userVm.setUserDataId(userDataId);
            userVm.setUserData(userData);
            userVm.setUserDataDetails(userDataDetails);
            for (Nic nic : targets) {
                if (!applyUserData(userVm.getHypervisorType(), userVm, nic, true)) {
                    throw new CloudRuntimeException("User data provider rejected the update for NIC " + nic.getUuid());
                }
            }
            UserVmVO current = _vmDao.findById(vmId);
            if (current == null || current.getState() != State.Stopped) {
                throw new CloudRuntimeException("Instance state changed during user data reset");
            }
            UserVmVO change = _vmDao.createForUpdate(vmId);
            change.setUserDataId(userDataId);
            change.setUserData(userData);
            change.setUserDataDetails(userDataDetails);
            if (!_vmDao.update(vmId, change)) {
                throw new CloudRuntimeException("Unable to save the accepted user data");
            }
        } catch (ResourceUnavailableException | InsufficientCapacityException | RuntimeException failure) {
            userVm.setUserDataId(originalId);
            userVm.setUserData(originalData);
            userVm.setUserDataDetails(originalDetails);
            boolean restored = true;
            // Include the failing NIC: a timeout may follow a partial remote
            // write. Do not short-circuit restoration of the remaining NICs.
            for (Nic nic : targets) {
                try {
                    restored &= applyUserData(userVm.getHypervisorType(), userVm, nic, true);
                } catch (Exception restoreFailure) {
                    restored = false;
                    logger.warn("Could not restore userdata provider for VM {} NIC {}", vmId, nic.getId(), restoreFailure);
                }
            }
            throw new CloudRuntimeException("User data reset failed; Cloud data and library references were not changed. " +
                    (restored ? "Previous provider data was restored." :
                            "Provider restoration could not be confirmed; retry before starting the instance."), failure);
        }

        UserVmVO vm = _vmDao.findById(vmId);
        _vmDao.loadDetails(vm);
        return vm;
    }

    protected List<Nic> userDataResetTargets(UserVm vm) {
        List<? extends Nic> nics = _nicDao.listByVmId(vm.getId());
        List<Nic> targets = new ArrayList<>();
        if (nics != null) {
            for (Nic nic : nics) {
                Network network = _networkDao.findById(nic.getNetworkId());
                if (network == null || !_networkModel.areServicesSupportedByNetworkOffering(network.getNetworkOfferingId(), Service.UserData)) {
                    continue;
                }
                UserDataServiceProvider provider = _networkModel.getUserDataUpdateProvider(network);
                if (provider == null) {
                    throw new InvalidParameterValueException("UserData provider is unavailable for network " + network.getUuid());
                }
                // ConfigDrive is generated by the default NIC at next start.
                if (Provider.ConfigDrive.equals(provider.getProvider()) && !nic.isDefaultNic()) {
                    continue;
                }
                targets.add(nic);
            }
        }
        if (targets.isEmpty()) {
            throw new InvalidParameterValueException("User data reset is unsupported: no NIC has a UserData provider (ConfigDrive requires the default NIC). Cloud data was not changed.");
        }
        return targets;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_RESETSSHKEY, eventDescription = "resetting Vm SSHKey", async = true)
    public UserVm resetVMSSHKey(ResetVMSSHKeyCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException {
        Account caller = CallContext.current().getCallingAccount();
        Account owner = _accountMgr.finalizeOwner(caller, cmd.getAccountName(), cmd.getDomainId(), cmd.getProjectId());
        UserVmVO userVm = _vmDao.findById(cmd.getId());

        if (userVm == null) {
            throw new InvalidParameterValueException("unable to find an Instance by id" + cmd.getId());
        }
        if (UserVmManager.SHAREDFSVM.equals(userVm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }
        if (Hypervisor.HypervisorType.External.equals(userVm.getHypervisorType())) {
            logger.error("Reset VM SSH key not supported for {} as it is {} hypervisor instance",
                    userVm, Hypervisor.HypervisorType.External.name());
            throw new InvalidParameterValueException(String.format("Operation not supported for instance: %s",
                    userVm.getName()));
        }

        // Do parameters input validation
        if (userVm.getState() == State.Error || userVm.getState() == State.Expunging) {
            logger.error("vm ({}) is not in the right state: {}", userVm, userVm.getState());
            throw new InvalidParameterValueException("Vm with specified id is not in the right state");
        }
        if (userVm.getState() != State.Stopped) {
            logger.error(String.format("vm (%s) is not in the stopped state. current state: %s", userVm, userVm.getState()));
            throw new InvalidParameterValueException("Vm " + userVm + " should be stopped to do SSH Key reset");
        }

        List<String> names = cmd.getNames();
        if (CollectionUtils.isEmpty(names)) {
            throw new InvalidParameterValueException("'keypair' or 'keypairs' must be specified");
        }

        userVm = resetVMSSHKeyInternal(userVm, owner, names);
        return userVm;
    }

    private UserVmVO resetVMSSHKeyInternal(UserVmVO userVm, Account owner, List<String> names) throws ResourceUnavailableException, InsufficientCapacityException {
        Account caller = CallContext.current().getCallingAccount();

        String keypairnames = "";
        String sshPublicKeys = "";
        List<SSHKeyPairVO> pairs = new ArrayList<>();

        pairs = _sshKeyPairDao.findByNames(owner.getAccountId(), owner.getDomainId(), names);
        if (pairs == null || pairs.size() != names.size()) {
            throw new InvalidParameterValueException("Not all specified keypairs exist");
        }
        sshPublicKeys = pairs.stream().map(p -> p.getPublicKey()).collect(Collectors.joining("\n"));
        keypairnames = String.join(",", names);

        _accountMgr.checkAccess(caller, null, true, userVm);

        boolean result = resetVMSSHKeyInternal(userVm.getId(), sshPublicKeys, keypairnames);

        UserVmVO vm = _vmDao.findById(userVm.getId());
        _vmDao.loadDetails(vm);
        if (!result) {
            throw new CloudRuntimeException("Failed to reset SSH Key for the Instance ");
        }

        removeEncryptedPasswordFromUserVmVoDetails(userVm.getId());

        _vmDao.loadDetails(userVm);
        return userVm;
    }

    protected void removeEncryptedPasswordFromUserVmVoDetails(long vmId) {
        vmInstanceDetailsDao.removeDetail(vmId, VmDetailConstants.ENCRYPTED_PASSWORD);
    }

    private boolean resetVMSSHKeyInternal(Long vmId, String sshPublicKeys, String keypairnames) throws ResourceUnavailableException, InsufficientCapacityException {
        long userId = CallContext.current().getCallingUserId();
        VMInstanceVO vmInstance = _vmDao.findById(vmId);

        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());
        Nic defaultNic = _networkModel.getDefaultNic(vmId);
        if (defaultNic == null) {
            logger.error("Unable to reset SSH Key for Instance " + vmInstance + " as the Instance doesn't have default NIC");
            return false;
        }

        Network defaultNetwork = _networkDao.findById(defaultNic.getNetworkId());
        NicProfile defaultNicProfile = new NicProfile(defaultNic, defaultNetwork, null, null, null, _networkModel.isSecurityGroupSupportedInNetwork(defaultNetwork),
                _networkModel.getNetworkTag(template.getHypervisorType(), defaultNetwork));

        VirtualMachineProfile vmProfile = new VirtualMachineProfileImpl(vmInstance);

        UserDataServiceProvider element = _networkMgr.getSSHKeyResetProvider(defaultNetwork);
        if (element == null) {
            throw new CloudRuntimeException("Can't find network element for " + Service.UserData.getName() + " provider needed for SSH Key reset");
        }
        boolean result = element.saveSSHKey(defaultNetwork, defaultNicProfile, vmProfile, sshPublicKeys);
        // Need to reboot the Instance so that the password gets redownloaded from the DomR, and reset on the VM
        if (!result) {
            logger.debug("Failed to reset SSH Key for the Instance; no need to reboot the Instance");
            return false;
        } else {
            final UserVmVO userVm = _vmDao.findById(vmId);
            _vmDao.loadDetails(userVm);
            userVm.setDetail(VmDetailConstants.SSH_PUBLIC_KEY, sshPublicKeys);
            userVm.setDetail(VmDetailConstants.SSH_KEY_PAIR_NAMES, keypairnames);
            _vmDao.saveDetails(userVm);

            if (vmInstance.getState() == State.Stopped) {
                logger.debug("Vm " + vmInstance + " is stopped, not rebooting it as a part of SSH Key reset");
                return true;
            }
            if (rebootVirtualMachine(userId, vmId, false, false) == null) {
                logger.warn("Failed to reboot the vm " + vmInstance);
                return false;
            } else {
                logger.debug("Vm " + vmInstance + " is rebooted successfully as a part of SSH Key reset");
                return true;
            }
        }
    }

    @Override
    public boolean stopVirtualMachine(long userId, long vmId) {
        boolean status = false;
        UserVmVO vm = _vmDao.findById(vmId);
        if (logger.isDebugEnabled()) {
            logger.debug("Stopping vm {} with id {}", vm, vmId);
        }
        if (vm == null || vm.getRemoved() != null) {
            if (logger.isDebugEnabled()) {
                logger.debug("VM is either removed or deleted.");
            }
            return true;
        }

        _userDao.findById(userId);
        try {
            VirtualMachineEntity vmEntity = _orchSrvc.getVirtualMachine(vm.getUuid());
            status = vmEntity.stop(Long.toString(userId));
        } catch (ResourceUnavailableException e) {
            logger.debug("Unable to stop due to ", e);
            status = false;
        } catch (CloudException e) {
            throw new CloudRuntimeException("Unable to contact the agent to stop the Instance " + vm, e);
        }
        return status;
    }

    private UserVm rebootVirtualMachine(long userId, long vmId, boolean enterSetup, boolean forced) throws InsufficientCapacityException, ResourceUnavailableException {
        UserVmVO vm = _vmDao.findById(vmId);

        if (logger.isTraceEnabled()) {
            logger.trace("reboot {} with enterSetup set to {}", vm, Boolean.toString(enterSetup));
        }

        if (vm == null || vm.getState() == State.Destroyed || vm.getState() == State.Expunging || vm.getRemoved() != null) {
            logger.warn("Vm {} with id={} doesn't exist or is not in correct state", vm, vmId);
            return null;
        }

        if (vm.getState() == State.Running && vm.getHostId() != null) {
            collectVmDiskAndNetworkStatistics(vm, State.Running);

            if (forced) {
                Host vmOnHost = _hostDao.findById(vm.getHostId());
                if (vmOnHost == null || vmOnHost.getResourceState() != ResourceState.Enabled || vmOnHost.getStatus() != Status.Up ) {
                    throw new CloudRuntimeException("Unable to force reboot the VM as the host: " + vm.getHostId() + " is not in the right state");
                }
                return forceRebootVirtualMachine(vm, vm.getHostId(), enterSetup);
            }

            DataCenterVO dc = _dcDao.findById(vm.getDataCenterId());
            try {
                if (dc.getNetworkType() == DataCenter.NetworkType.Advanced) {
                    //List all networks of vm
                    List<Long> vmNetworks = _vmNetworkMapDao.getNetworks(vmId);
                    List<DomainRouterVO> routers = new ArrayList<DomainRouterVO>();
                    //List the stopped routers
                    for(long vmNetworkId : vmNetworks) {
                        List<DomainRouterVO> router = _routerDao.listStopped(vmNetworkId);
                        routers.addAll(router);
                    }
                    //A vm may not have many nics attached and even fewer routers might be stopped (only in exceptional cases)
                    //Safe to start the stopped router serially, this is consistent with the way how multiple networks are added to vm during deploy
                    //and routers are started serially ,may revisit to make this process parallel
                    for(DomainRouterVO routerToStart : routers) {
                        logger.warn("Trying to start router {} as part of vm: {} reboot", routerToStart, vm);
                        _virtualNetAppliance.startRouter(routerToStart.getId(),true);
                    }
                }
            } catch (ConcurrentOperationException e) {
                throw new CloudRuntimeException("Concurrent operations on starting router. " + e);
            } catch (Exception ex){
                throw new CloudRuntimeException("Router start failed due to" + ex);
            } finally {
                if (logger.isInfoEnabled()) {
                    logger.info("Rebooting vm {}{}.", vm, enterSetup ? " entering hardware setup menu" : " as is");
                }
                Map<VirtualMachineProfile.Param,Object> params = null;
                if (enterSetup) {
                    params = new HashMap();
                    params.put(VirtualMachineProfile.Param.BootIntoSetup, Boolean.TRUE);
                    if (logger.isTraceEnabled()) {
                        logger.trace(String.format("Adding %s to paramlist", VirtualMachineProfile.Param.BootIntoSetup));
                    }
                }
                _itMgr.reboot(vm.getUuid(), params);
            }
            return _vmDao.findById(vmId);
        } else {
            logger.error("Vm {} is not in Running state, failed to reboot", vm);
            return null;
        }
    }

    private UserVm forceRebootVirtualMachine(UserVmVO vm, long hostId, boolean enterSetup) {
        try {
            if (stopVirtualMachine(vm.getId(), false) != null) {
                Map<VirtualMachineProfile.Param,Object> params = new HashMap<>();
                if (enterSetup) {
                    params.put(VirtualMachineProfile.Param.BootIntoSetup, Boolean.TRUE);
                }
                return startVirtualMachine(vm.getId(), null, null, hostId, params, null, false, false).first();
            }
        } catch (CloudException e) {
            throw new CloudRuntimeException(String.format("Unable to reboot the VM: %s", vm), e);
        }
        return null;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_UPGRADE, eventDescription = "upgrading Vm")
    /*
     * TODO: cleanup eventually - Refactored API call
     */
    // This method will be deprecated as we use ScaleVMCmd for both stopped VMs and running VMs
    public UserVm upgradeVirtualMachine(UpgradeVMCmd cmd) throws ResourceAllocationException {
        Long vmId = cmd.getId();
        Long svcOffId = cmd.getServiceOfferingId();
        Account caller = CallContext.current().getCallingAccount();

        // Verify input parameters
        //UserVmVO vmInstance = _vmDao.findById(vmId);
        VMInstanceVO vmInstance = _vmInstanceDao.findById(vmId);
        if (vmInstance == null) {
            throw new InvalidParameterValueException("unable to find an Instance with id " + vmId);
        } else if (!(vmInstance.getState().equals(State.Stopped))) {
            throw new InvalidParameterValueException("Unable to upgrade Instance " + vmInstance + " " + " in state " + vmInstance.getState()
            + "; make sure the Instance is stopped");
        }

        _accountMgr.checkAccess(caller, null, true, vmInstance);

        try (var ft = ftctlLifecyclePolicy.enterVmOperation(vmId, "change the compute offering of")) {
            upgradeStoppedVirtualMachine(vmId, svcOffId, cmd.getDetails());
        }

        // Generate usage event for VM upgrade
        UserVmVO userVm = _vmDao.findById(vmId);
        generateUsageEvent( userVm, userVm.isDisplayVm(), EventTypes.EVENT_VM_UPGRADE);

        return userVm;
    }

    /**
     Updates the instance details map with the current values for absent details. This only applies to details {@value VmDetailConstants#CPU_SPEED},
     {@value VmDetailConstants#MEMORY}, and {@value VmDetailConstants#CPU_NUMBER}. This method only updates the map passed as parameter, not the database.
     @param details Map containing the instance details.
     @param vmInstance The virtual machine instance to retrieve the current values.
     @param newServiceOfferingId The ID of the new service offering.
     */

    protected void updateInstanceDetailsMapWithCurrentValuesForAbsentDetails(Map<String, String> details, VirtualMachine vmInstance, Long newServiceOfferingId) {
        ServiceOfferingVO currentServiceOffering = serviceOfferingDao.findByIdIncludingRemoved(vmInstance.getId(), vmInstance.getServiceOfferingId());
        ServiceOfferingVO newServiceOffering = serviceOfferingDao.findById(newServiceOfferingId);
        addCurrentDetailValueToInstanceDetailsMapIfNewValueWasNotSpecified(newServiceOffering.getSpeed(), details, VmDetailConstants.CPU_SPEED, currentServiceOffering.getSpeed());
        addCurrentDetailValueToInstanceDetailsMapIfNewValueWasNotSpecified(newServiceOffering.getRamSize(), details, VmDetailConstants.MEMORY, currentServiceOffering.getRamSize());
        addCurrentDetailValueToInstanceDetailsMapIfNewValueWasNotSpecified(newServiceOffering.getCpu(), details, VmDetailConstants.CPU_NUMBER, currentServiceOffering.getCpu());
    }

    /**
     * Adds the current detail value to the instance details map if a new value was not specified to it.
     *
     * @param newValue the new value to be set.
     * @param details a map of instance details.
     * @param detailKey the detail to be updated.
     * @param currentValue the current value of the detail constant.
     */

    protected void addCurrentDetailValueToInstanceDetailsMapIfNewValueWasNotSpecified(Integer newValue, Map<String, String> details, String detailKey, Integer currentValue) {
        if (newValue == null && details.get(detailKey) == null) {
            String currentValueString = String.valueOf(currentValue);
            logger.debug("{} was not specified, keeping the current value: {}.", detailKey, currentValueString);
            details.put(detailKey, currentValueString);
        }
    }


    private void validateOfferingMaxResource(ServiceOfferingVO offering) {
        Integer maxCPUCores = ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_CPU_CORES.value() == 0 ? Integer.MAX_VALUE: ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_CPU_CORES.value();
        if (offering.getCpu() > maxCPUCores) {
            throw new InvalidParameterValueException("Invalid cpu cores value, please choose another service offering with cpu cores between 1 and " + maxCPUCores);
        }
        Integer maxRAMSize = ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_RAM_SIZE.value() == 0 ? Integer.MAX_VALUE: ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_RAM_SIZE.value();
        if (offering.getRamSize() > maxRAMSize) {
            throw new InvalidParameterValueException("Invalid memory value, please choose another service offering with memory between 32 and " + maxRAMSize + " MB");
        }
    }

    @Override
    public void validateCustomParameters(ServiceOfferingVO serviceOffering, Map<String, String> customParameters) {
        if (MapUtils.isEmpty(customParameters) && serviceOffering.isDynamic()) {
            throw new InvalidParameterValueException("Need to specify custom parameter values cpu, cpu speed and memory when using custom offering");
        }
        Map<String, String> offeringDetails = serviceOfferingDetailsDao.listDetailsKeyPairs(serviceOffering.getId());
        if (serviceOffering.getCpu() == null) {
            int minCPU = NumbersUtil.parseInt(offeringDetails.get(ApiConstants.MIN_CPU_NUMBER), 1);
            int maxCPU = NumbersUtil.parseInt(offeringDetails.get(ApiConstants.MAX_CPU_NUMBER), Integer.MAX_VALUE);
            int cpuNumber = NumbersUtil.parseInt(customParameters.get(UsageEventVO.DynamicParameters.cpuNumber.name()), -1);
            int maxCPUCores = ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_CPU_CORES.value() == 0 ? Integer.MAX_VALUE: ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_CPU_CORES.value();
            if (cpuNumber < minCPU || cpuNumber > maxCPU || cpuNumber > maxCPUCores) {
                throw new InvalidParameterValueException(String.format("Invalid CPU cores value, specify a value between %d and %d", minCPU, Math.min(maxCPUCores, maxCPU)));
            }
        } else if (customParameters.containsKey(UsageEventVO.DynamicParameters.cpuNumber.name())) {
            throw new InvalidParameterValueException("The CPU cores of this offering id:" + serviceOffering.getUuid()
            + " is not customizable. This is predefined in the Template.");
        }

        if (serviceOffering.getSpeed() == null) {
            String cpuSpeed = customParameters.get(UsageEventVO.DynamicParameters.cpuSpeed.name());
            if ((cpuSpeed == null) || (NumbersUtil.parseInt(cpuSpeed, -1) <= 0)) {
                throw new InvalidParameterValueException("Invalid CPU speed value, specify a value between 1 and " + Integer.MAX_VALUE);
            }
        } else if (!serviceOffering.isCustomCpuSpeedSupported() && customParameters.containsKey(UsageEventVO.DynamicParameters.cpuSpeed.name())) {
            throw new InvalidParameterValueException(String.format("The CPU speed of this offering id:%s"
                    + " is not customizable. This is predefined as %d MHz.",
                    serviceOffering.getUuid(), serviceOffering.getSpeed()));
        }

        if (serviceOffering.getRamSize() == null) {
            int minMemory = NumbersUtil.parseInt(offeringDetails.get(ApiConstants.MIN_MEMORY), 32);
            int maxMemory = NumbersUtil.parseInt(offeringDetails.get(ApiConstants.MAX_MEMORY), Integer.MAX_VALUE);
            int memory = NumbersUtil.parseInt(customParameters.get(UsageEventVO.DynamicParameters.memory.name()), -1);
            int maxRAMSize = ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_RAM_SIZE.value() == 0 ? Integer.MAX_VALUE: ConfigurationManagerImpl.VM_SERVICE_OFFERING_MAX_RAM_SIZE.value();
            if (memory < minMemory || memory > maxMemory || memory > maxRAMSize) {
                throw new InvalidParameterValueException(String.format("Invalid memory value, specify a value between %d and %d", minMemory, Math.min(maxRAMSize, maxMemory)));
            }
        } else if (customParameters.containsKey(UsageEventVO.DynamicParameters.memory.name())) {
            throw new InvalidParameterValueException("The memory of this offering id:" + serviceOffering.getUuid() + " is not customizable. This is predefined in the Template.");
        }
    }

    private UserVm upgradeStoppedVirtualMachine(Long vmId, Long svcOffId, Map<String, String> customParameters) throws ResourceAllocationException {
        checkFastCloneOperationAllowed(vmId, "scale");

        VMInstanceVO vmInstance = _vmInstanceDao.findById(vmId);
        // Check resource limits for CPU and Memory.
        ServiceOfferingVO newServiceOffering = serviceOfferingDao.findById(svcOffId);
        if (newServiceOffering.getState() == ServiceOffering.State.Inactive) {
            throw new InvalidParameterValueException(String.format("Unable to upgrade Instance %s with an inactive service offering %s", vmInstance.getUuid(), newServiceOffering.getUuid()));
        }
        if (newServiceOffering.isDynamic()) {
            newServiceOffering.setDynamicFlag(true);
            validateCustomParameters(newServiceOffering, customParameters);
            newServiceOffering = serviceOfferingDao.getComputeOffering(newServiceOffering, customParameters);
        } else {
            validateOfferingMaxResource(newServiceOffering);
        }
        ServiceOfferingVO currentServiceOffering = serviceOfferingDao.findByIdIncludingRemoved(vmInstance.getId(), vmInstance.getServiceOfferingId());

        validateDiskOfferingChecks(currentServiceOffering, newServiceOffering);

        int newCpu = newServiceOffering.getCpu();
        int newMemory = newServiceOffering.getRamSize();
        int currentCpu = currentServiceOffering.getCpu();
        int currentMemory = currentServiceOffering.getRamSize();

        Account owner = _accountMgr.getActiveAccountById(vmInstance.getAccountId());
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());

        List<Reserver> reservations = new ArrayList<>();
        boolean changesStorage = customParameters.containsKey(ApiConstants.ROOT_DISK_SIZE)
                || customParameters.containsKey(ApiConstants.MIN_IOPS) || customParameters.containsKey(ApiConstants.MAX_IOPS)
                || Boolean.parseBoolean(customParameters.get(ApiConstants.AUTO_MIGRATE));
        try (var drOfferingChange = DrVmOperationGuard.beginOfferingChange(vmId, svcOffId, changesStorage)) {
        if (!VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
            _resourceLimitMgr.checkVmResourceLimitsForServiceOfferingChange(owner, vmInstance.isDisplay(), (long) currentCpu, (long) newCpu,
                    (long) currentMemory, (long) newMemory, currentServiceOffering, newServiceOffering, template, reservations);
        }

        // Check that the specified service offering ID is valid
        _itMgr.checkIfCanUpgrade(vmInstance, newServiceOffering);

        // Check if the new service offering can be applied to vm instance
        _accountMgr.checkAccess(owner, newServiceOffering, _dcDao.findById(vmInstance.getDataCenterId()));

        // resize and migrate the root volume if required
        if (!drOfferingChange.isComputeOnly()) {
            DiskOfferingVO newDiskOffering = _diskOfferingDao.findById(newServiceOffering.getDiskOfferingId());
            changeDiskOfferingForRootVolume(vmId, newDiskOffering, customParameters, vmInstance.getDataCenterId());
        }

        _itMgr.upgradeVmDb(vmId, newServiceOffering, currentServiceOffering);

        // Increment or decrement CPU and Memory count accordingly.
        if (!VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
            _resourceLimitMgr.updateVmResourceCountForServiceOfferingChange(owner.getAccountId(), vmInstance.isDisplay(), (long) currentCpu, (long) newCpu,
                    (long) currentMemory, (long) newMemory, currentServiceOffering, newServiceOffering, template);
        }

        drOfferingChange.complete();
        return _vmDao.findById(vmInstance.getId());

        } finally {
            ReservationHelper.closeAll(reservations);
        }
    }

    /**
     * Prepares the Resize Volume Command and verifies if the disk offering from the new service offering can be resized.
     * <br>
     * If the Service Offering was configured with a root disk size (size > 0) then it can only resize to an offering with a larger disk
     * or to an offering with a root size of zero, which is the default behavior.
     */
    protected ResizeVolumeCmd prepareResizeVolumeCmd(VolumeVO rootVolume, DiskOfferingVO currentRootDiskOffering, DiskOfferingVO newRootDiskOffering) {
        if (rootVolume == null) {
            throw new InvalidParameterValueException("Could not find Root volume for the VM while preparing the Resize Volume Command.");
        }
        if (currentRootDiskOffering == null) {
            throw new InvalidParameterValueException("Could not find Disk Offering matching the provided current Root Offering ID.");
        }
        if (newRootDiskOffering == null) {
            throw new InvalidParameterValueException("Could not find Disk Offering matching the provided Offering ID for resizing Root volume.");
        }

        ResizeVolumeCmd resizeVolumeCmd = new ResizeVolumeCmd(rootVolume.getId(), newRootDiskOffering.getMinIops(), newRootDiskOffering.getMaxIops());

        long newNewOfferingRootSizeInBytes = newRootDiskOffering.getDiskSize();
        long newNewOfferingRootSizeInGiB = newNewOfferingRootSizeInBytes / GiB_TO_BYTES;
        long currentRootDiskOfferingGiB = currentRootDiskOffering.getDiskSize() / GiB_TO_BYTES;
        if (newNewOfferingRootSizeInBytes > currentRootDiskOffering.getDiskSize()) {
            resizeVolumeCmd = new ResizeVolumeCmd(rootVolume.getId(), newRootDiskOffering.getMinIops(), newRootDiskOffering.getMaxIops(), newRootDiskOffering.getId());
            logger.debug("Preparing command to resize VM Root disk from {} GB to {} GB; current offering: {}, new offering: {}.",
                    currentRootDiskOfferingGiB, newNewOfferingRootSizeInGiB, currentRootDiskOffering, newRootDiskOffering);
        } else if (newNewOfferingRootSizeInBytes > 0l && newNewOfferingRootSizeInBytes < currentRootDiskOffering.getDiskSize()) {
            throw new InvalidParameterValueException(String.format(
                    "Failed to resize Root volume. The new Service Offering [%s] has a smaller disk size [%d GB] than the current disk [%d GB].",
                    newRootDiskOffering, newNewOfferingRootSizeInGiB, currentRootDiskOfferingGiB));
        }
        return resizeVolumeCmd;
    }

    @Override
    @ActionEvent(eventType = EVENT_NIC_CREATE, eventDescription = "Creating NIC", async = true)
    public UserVm addNicToVirtualMachine(AddNicToVMCmd cmd) throws InvalidParameterValueException, PermissionDeniedException, CloudRuntimeException {
        Long vmId = cmd.getVmId();
        Long networkId = cmd.getNetworkId();
        String ipAddress = cmd.getIpAddress();
        String macAddress = cmd.getMacAddress();
        Account caller = CallContext.current().getCallingAccount();

        UserVmVO vmInstance = _vmDao.findById(vmId);
        if (vmInstance == null) {
            throw new InvalidParameterValueException("Unable to find an Instance with ID " + vmId);
        }

        // Check that Vm does not have VM Snapshots
        if (_vmSnapshotDao.findByVm(vmId).size() > 0) {
            throw new InvalidParameterValueException("NIC cannot be added to Instance with Instance Snapshots");
        }

        NetworkVO network = _networkDao.findById(networkId);
        if (network == null) {
            throw new InvalidParameterValueException("Unable to find a Network with ID " + networkId);
        }

        if (UserVmManager.SHAREDFSVM.equals(vmInstance.getUserVmType()) &&  network.getGuestType() == Network.GuestType.Shared) {
            if ((network.getAclType() != ControlledEntity.ACLType.Account) ||
                    (network.getDomainId() != vmInstance.getDomainId()) ||
                    (network.getAccountId() != vmInstance.getAccountId())) {
                throw new InvalidParameterValueException("Shared network which is not Account scoped and not belonging to the same account can not be added to a Shared FileSystem Instance");
            }
        }

        Account vmOwner = _accountMgr.getAccount(vmInstance.getAccountId());
        _networkModel.checkNetworkPermissions(vmOwner, network);

        checkIfNetExistsForVM(vmInstance, network);

        macAddress = validateOrReplaceMacAddress(macAddress, network);

        if(_nicDao.findByNetworkIdAndMacAddress(networkId, macAddress) != null) {
            throw new CloudRuntimeException("A NIC with this MAC address exists for network: " + network.getUuid());
        }

        NicProfile profile = new NicProfile(ipAddress, null, macAddress);
        if (ipAddress != null) {
            if (!(NetUtils.isValidIp4(ipAddress) || NetUtils.isValidIp6(ipAddress))) {
                throw new InvalidParameterValueException("Invalid format for IP address parameter: " + ipAddress);
            }
        }

        // Perform permission check on VM
        _accountMgr.checkAccess(caller, null, true, vmInstance);
        DrVmOperationGuard.check(vmId, Operation.CHANGE_NIC);

        DataCenterVO dc = _dcDao.findById(vmInstance.getDataCenterId());
        validateVmZoneTypeForAddNic(vmInstance, dc);

        validatePvlanNetworkSupport(network, vmInstance.getHypervisorType(), vmInstance.getHostId());

        //ensure network belongs in zone
        if (network.getDataCenterId() != vmInstance.getDataCenterId()) {
            throw new CloudRuntimeException(String.format("%s is in zone: %s but %s is in zone: %s",
                    vmInstance, dc, network, dataCenterDao.findById(network.getDataCenterId())));
        }

        if(_networkModel.getNicInNetwork(vmInstance.getId(),network.getId()) != null){
            logger.debug("Instance {} already in network {} going to add another NIC", vmInstance, network);
        } else {
            //* get all vms hostNames in the network
            List<String> hostNames = _vmInstanceDao.listDistinctHostNames(network.getId());
            //* verify that there are no duplicates
            if (hostNames.contains(vmInstance.getHostName())) {
                throw new CloudRuntimeException("Network " + network.getName() + " already has an Instance with host name: " + vmInstance.getHostName());
            }
        }

        setNicAsDefaultIfNeeded(vmInstance, profile);

        NicProfile guestNic = null;
        boolean cleanUp = true;
        RuntimeException addFailure = null;

        try {
            guestNic = _itMgr.addVmToNetwork(vmInstance, network, profile);
            if (guestNic == null) {
                throw new CloudRuntimeException("NIC addition did not return a NIC; refresh the VM networks before retrying");
            }
            saveExtraDhcpOptions(guestNic.getId(), cmd.getDhcpOptionsMap());
            _networkMgr.configureExtraDhcpOptions(network, guestNic.getId(), cmd.getDhcpOptionsMap());
            cleanUp = false;
        } catch (ResourceUnavailableException | InsufficientCapacityException | ConcurrentOperationException error) {
            addFailure = new CloudRuntimeException("Unable to add NIC to " + vmInstance.getInstanceName() + ": " + error.getMessage(), error);
            throw addFailure;
        } catch (RuntimeException error) {
            addFailure = error;
            throw error;
        } finally {
            if (cleanUp && guestNic != null) {
                rollbackAddedNic(vmInstance, network, guestNic, addFailure);
            }
        }
        CallContext.current().putContextParameter(Nic.class, guestNic.getUuid());
        logger.debug(String.format("Successful addition of %s from %s through %s", network, vmInstance, guestNic));
        publishNicEventMessageBus(vmInstance.getId(), vmInstance.getAccountId(), guestNic.getId(), EVENT_NIC_CREATE);
        return _vmDao.findById(vmInstance.getId());
    }

    protected void rollbackAddedNic(UserVmVO vm, NetworkVO network, NicProfile added, RuntimeException original) {
        try {
            NicVO nic = _nicDao.findById(added.getId());
            if (nic == null || nic.getRemoved() != null) { return; }
            if (nic.getInstanceId() != vm.getId() || nic.getNetworkId() != network.getId()
                    || !Objects.equals(nic.getUuid(), added.getUuid())) {
                throw new CloudRuntimeException("NIC rollback identity changed; refresh the VM networks");
            }
            if (!_itMgr.removeNicFromVm(vm, nic)) {
                throw new CloudRuntimeException("NIC rollback did not complete; refresh the VM networks");
            }
        } catch (Exception cleanupError) {
            logger.warn("Unable to roll back newly added NIC {}", added.getId(), cleanupError);
            if (original == null) { throw new CloudRuntimeException("Unable to roll back newly added NIC", cleanupError); }
            original.addSuppressed(cleanupError);
        }
    }

    protected void validatePvlanNetworkSupport(NetworkVO network, HypervisorType hypervisor, Long hostId) {
        if (hypervisor != HypervisorType.KVM || network.getBroadcastDomainType() != com.cloud.network.Networks.BroadcastDomainType.Pvlan) {
            return;
        }
        com.cloud.network.NetworkServiceImpl.validateKvmPvlanSupport(_hostDao, network.getDataCenterId(),
                _networkModel.getNetworkTag(HypervisorType.KVM, network), hostId);
    }

    private void validateVmZoneTypeForAddNic(UserVmVO vmInstance, DataCenter dc) {
        if (!NetworkType.Basic.equals(dc.getNetworkType())) {
            return;
        }
        if (_nicDao.countByVmId(vmInstance.getId()) == 0) {
            return;
        }
        throw new CloudRuntimeException(String.format("Zone %s, has a NetworkType of Basic. Can't add a new NIC to a Instance on a Basic Network", dc));
    }

    private void publishVmLifecycleMessageBus(UserVm instance, @Nullable VirtualMachine.State oldState, VirtualMachine.State newState) {
        try {
            Map<String, Object> event = new HashMap<>();
            event.put(ApiConstants.EVENT_ID, UUID.randomUUID().toString());
            event.put(ApiConstants.INSTANCE_ID, instance.getId());
            event.put(ApiConstants.ACCOUNT_ID, instance.getAccountId());
            event.put(ApiConstants.OLD_STATE, oldState != null ? oldState : State.Unknown);
            event.put(ApiConstants.NEW_STATE, newState);
            event.put(ApiConstants.TIME_STAMP, System.currentTimeMillis());
            messageBus.publish(_name, VM_LIFECYCLE_STATE, PublishScope.GLOBAL, event);
        } catch (Exception ex) {
            logger.warn("Failed to publish lifecycle event for Instance: {}",  instance.getUuid(), ex);
        }
    }

    private void publishNicEventMessageBus(Long instanceId, Long accountId, Long nicId, String eventType) {
        try {
            Map<String, Object> event = new HashMap<>();
            event.put(ApiConstants.EVENT_ID, UUID.randomUUID().toString());
            event.put(ApiConstants.INSTANCE_ID, instanceId);
            event.put(ApiConstants.ACCOUNT_ID, accountId);
            event.put(ApiConstants.NIC_ID, nicId);
            event.put(ApiConstants.EVENT_TYPE, eventType); // NIC.CREATE, NIC.DELETE or NIC.UPDATE
            event.put(ApiConstants.TIME_STAMP, System.currentTimeMillis());

            messageBus.publish(_name, Nic.Topics.NIC_LIFECYCLE, PublishScope.GLOBAL, event);
        } catch (Exception ex) {
            logger.error("Failed to publish lifecycle event for NIC with ID: {}", nicId, ex);
        }
    }

    private void publishVmHostNameUpdateMessageBus(long instanceId, String oldHostName, String hostName) {
        if (Strings.isBlank(hostName) || oldHostName.equalsIgnoreCase(hostName)) {
            return;
        }
        try {
            Map<String, Object> event = new HashMap<>();
            event.put(ApiConstants.EVENT_ID, UUID.randomUUID().toString());
            event.put(ApiConstants.INSTANCE_ID, instanceId);
            event.put(ApiConstants.OLD_HOST_NAME, oldHostName);
            event.put(ApiConstants.HOST_NAME, hostName);
            event.put(ApiConstants.EVENT_TYPE, EVENT_VM_UPDATE);
            event.put(ApiConstants.TIME_STAMP, System.currentTimeMillis());
            messageBus.publish(_name, VM_ACTION, PublishScope.GLOBAL, event);
        } catch (Exception ex) {
            logger.error("Failed to publish Instance action event for ID: {}", instanceId, ex);
        }
    }

    /**
     * Set NIC as default if VM has no default NIC
     * @param vmInstance VM instance to be checked
     * @param nicProfile NIC profile to be updated
     */
    public void setNicAsDefaultIfNeeded(UserVmVO vmInstance, NicProfile nicProfile) {
        if (_networkModel.getDefaultNic(vmInstance.getId()) == null) {
            logger.debug(String.format("Setting NIC %s as default as Instance %s has no default NIC.", nicProfile.getName(), vmInstance.getName()));
            nicProfile.setDefaultNic(true);
        }
    }

    /**
     * duplicated in {@see VirtualMachineManagerImpl} for a {@see VMInstanceVO}
     */
    private void checkIfNetExistsForVM(VirtualMachine virtualMachine, Network network) {
        List<NicVO> allNics = _nicDao.listByVmId(virtualMachine.getId());
        for (NicVO nic : allNics) {
            if (nic.getNetworkId() == network.getId()) {
                throw new CloudRuntimeException("A NIC already exists for VM:" + virtualMachine.getInstanceName() + " in network: " + network.getUuid());
            }
        }
    }

    /**
     * If the given MAC address is invalid it replaces the given MAC with the next available MAC address
     */
    protected String validateOrReplaceMacAddress(String macAddress, NetworkVO network) {
        if (!NetUtils.isValidMac(macAddress)) {
            try {
                macAddress = _networkModel.getNextAvailableMacAddressInNetwork(network.getId());
            } catch (InsufficientAddressCapacityException e) {
                throw new CloudRuntimeException(String.format("A MAC address cannot be generated for this NIC in the network [%s] ", network));
            }
        }
        return macAddress;
    }

    private void saveExtraDhcpOptions(long nicId, Map<Integer, String> dhcpOptions) {
        List<NicExtraDhcpOptionVO> nicExtraDhcpOptionVOList = dhcpOptions
                .entrySet()
                .stream()
                .map(entry -> new NicExtraDhcpOptionVO(nicId, entry.getKey(), entry.getValue()))
                .collect(Collectors.toList());

        _nicExtraDhcpOptionDao.saveExtraDhcpOptions(nicExtraDhcpOptionVOList);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_NIC_DELETE, eventDescription = "Removing NIC", async = true)
    public UserVm removeNicFromVirtualMachine(RemoveNicFromVMCmd cmd) throws InvalidParameterValueException, PermissionDeniedException, CloudRuntimeException {
        Long vmId = cmd.getVmId();
        Long nicId = cmd.getNicId();
        Account caller = CallContext.current().getCallingAccount();

        UserVmVO vmInstance = _vmDao.findById(vmId);
        if (vmInstance == null) {
            throw new InvalidParameterValueException("Unable to find an Instance with ID " + vmId);
        }

        // Check that Vm does not have VM Snapshots
        if (_vmSnapshotDao.findByVm(vmId).size() > 0) {
            throw new InvalidParameterValueException("NIC cannot be removed from Instance with Instance Snapshots");
        }

        NicVO nic = _nicDao.findById(nicId);
        if (nic == null) {
            throw new InvalidParameterValueException("Unable to find a NIC with ID " + nicId);
        }

        NetworkVO network = _networkDao.findById(nic.getNetworkId());
        if (network == null) {
            throw new InvalidParameterValueException("Unable to find a Network with ID " + nic.getNetworkId());
        }

        // Perform permission check on VM
        _accountMgr.checkAccess(caller, null, true, vmInstance);
        DrVmOperationGuard.check(vmId, Operation.CHANGE_NIC);

        // Verify that zone is not Basic
        DataCenterVO dc = _dcDao.findById(vmInstance.getDataCenterId());
        if (dc.getNetworkType() == DataCenter.NetworkType.Basic) {
            throw new InvalidParameterValueException(String.format("Zone %s, has a NetworkType of Basic. Can't remove a NIC from a VM on a Basic Network", dc));
        }

        // check to see if nic is attached to VM
        if (nic.getInstanceId() != vmId) {
            throw new InvalidParameterValueException(nic + " is not a NIC on " + vmInstance);
        }

        // don't delete default NIC on a user VM
        if (nic.isDefaultNic() && vmInstance.getType() == VirtualMachine.Type.User) {
            throw new InvalidParameterValueException("Unable to remove NIC from " + vmInstance + " in " + network + ", NIC is default.");
        }

        // if specified nic is associated with PF/LB/Static NAT
        if (_rulesMgr.listAssociatedRulesForGuestNic(nic).size() > 0) {
            throw new InvalidParameterValueException("Unable to remove NIC from " + vmInstance + " in " + network + ", NIC has associated Port forwarding or Load balancer or Static NAT rules.");
        }

        boolean nicremoved = false;
        try {
            nicremoved = _itMgr.removeNicFromVm(vmInstance, nic);
        } catch (ResourceUnavailableException e) {
            throw new CloudRuntimeException("Unable to remove " + network + " from " + vmInstance + ": " + e);

        } catch (ConcurrentOperationException e) {
            throw new CloudRuntimeException("Concurrent operations on removing " + network + " from " + vmInstance + ": " + e);
        }

        if (!nicremoved) {
            throw new CloudRuntimeException("Unable to remove " + network + " from " + vmInstance);
        }

        logger.debug("Successful removal of " + network + " from " + vmInstance);
        publishNicEventMessageBus(vmInstance.getId(), vmInstance.getAccountId(), nic.getId(), EVENT_NIC_DELETE);
        return _vmDao.findById(vmInstance.getId());
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_NIC_UPDATE, eventDescription = "Creating NIC", async = true)
    public UserVm updateDefaultNicForVirtualMachine(UpdateDefaultNicForVMCmd cmd) throws InvalidParameterValueException, CloudRuntimeException {
        Long vmId = cmd.getVmId();
        Long nicId = cmd.getNicId();
        Account caller = CallContext.current().getCallingAccount();

        UserVmVO vmInstance = _vmDao.findById(vmId);
        if (vmInstance == null) {
            throw new InvalidParameterValueException("Unable to find an Instance with ID " + vmId);
        }

        // Check that Vm does not have VM Snapshots
        if (_vmSnapshotDao.findByVm(vmId).size() > 0) {
            throw new InvalidParameterValueException("NIC cannot be updated for Instance with Instance Snapshots");
        }

        NicVO nic = _nicDao.findById(nicId);
        if (nic == null) {
            throw new InvalidParameterValueException("Unable to find a NIC with ID " + nicId);
        }
        NetworkVO network = _networkDao.findById(nic.getNetworkId());
        if (network == null) {
            throw new InvalidParameterValueException("Unable to find a Network with ID " + nic.getNetworkId());
        }

        // Perform permission check on VM
        _accountMgr.checkAccess(caller, null, true, vmInstance);
        DrVmOperationGuard.check(vmId, Operation.CHANGE_NIC);

        // Verify that zone is not Basic
        DataCenterVO dc = _dcDao.findById(vmInstance.getDataCenterId());
        if (dc.getNetworkType() == DataCenter.NetworkType.Basic) {
            throw new CloudRuntimeException(String.format("Zone %s, has a NetworkType of Basic. Can't change default NIC on a Basic Network", dc));
        }

        // no need to check permissions for network, we'll enumerate the ones they already have access to
        Network existingdefaultnet = _networkModel.getDefaultNetworkForVm(vmId);

        //check to see if nic is attached to VM
        if (nic.getInstanceId() != vmId) {
            throw new InvalidParameterValueException(nic + " is not a NIC on  " + vmInstance);
        }
        // if current default equals chosen new default, Throw an exception
        if (nic.isDefaultNic()) {
            throw new CloudRuntimeException("refusing to set default NIC because chosen NIC is already the default");
        }

        //make sure the VM is Running or Stopped
        if ((vmInstance.getState() != State.Running) && (vmInstance.getState() != State.Stopped)) {
            throw new CloudRuntimeException("refusing to set default " + vmInstance + " is not Running or Stopped");
        }

        NicProfile existing = null;
        List<NicProfile> nicProfiles = _networkMgr.getNicProfiles(vmInstance);
        for (NicProfile nicProfile : nicProfiles) {
            if (nicProfile.isDefaultNic() && existingdefaultnet != null && nicProfile.getNetworkId() == existingdefaultnet.getId()) {
                existing = nicProfile;
            }
        }

        if (existing == null) {
            logger.warn("Failed to update default NIC, no NIC profile found for existing default Network");
            throw new CloudRuntimeException("Failed to find a NIC profile for the existing default Network. This is bad and probably means some sort of configuration corruption");
        }

        Network oldDefaultNetwork = null;
        oldDefaultNetwork = _networkModel.getDefaultNetworkForVm(vmId);
        String oldNicIdString = Long.toString(_networkModel.getDefaultNic(vmId).getId());
        long oldNetworkOfferingId = -1L;

        if (oldDefaultNetwork != null) {
            oldNetworkOfferingId = oldDefaultNetwork.getNetworkOfferingId();
        }
        NicVO existingVO = _nicDao.findById(existing.id);
        int chosenID = nic.getDeviceId();
        Integer existingID = existing.getDeviceId();

        Network newdefault = null;
        if (_itMgr.updateDefaultNicForVM(vmInstance, nic, existingVO)) {
            newdefault = _networkModel.getDefaultNetworkForVm(vmId);
        }

        if (newdefault == null) {
            nic.setDefaultNic(false);
            nic.setDeviceId(chosenID);
            existingVO.setDefaultNic(true);
            existingVO.setDeviceId(existingID);

            nic = _nicDao.persist(nic);
            _nicDao.persist(existingVO);

            newdefault = _networkModel.getDefaultNetworkForVm(vmId);
            if (newdefault.getId() == existingdefaultnet.getId()) {
                throw new CloudRuntimeException("Setting a default nic failed, and we had no default nic, but we were able to set it back to the original");
            }
            throw new CloudRuntimeException("Failed to change default nic to " + nic + " and now we have no default");
        } else if (newdefault.getId() == nic.getNetworkId()) {
            logger.debug("successfully set default network to " + network + " for " + vmInstance);
            String nicIdString = Long.toString(nic.getId());
            long newNetworkOfferingId = network.getNetworkOfferingId();
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_NETWORK_OFFERING_REMOVE, vmInstance.getAccountId(), vmInstance.getDataCenterId(), vmInstance.getId(),
                    oldNicIdString, oldNetworkOfferingId, null, 1L, VirtualMachine.class.getName(), vmInstance.getUuid(), vmInstance.isDisplay());
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_NETWORK_OFFERING_ASSIGN, vmInstance.getAccountId(), vmInstance.getDataCenterId(), vmInstance.getId(), nicIdString,
                    newNetworkOfferingId, null, 1L, VirtualMachine.class.getName(), vmInstance.getUuid(), vmInstance.isDisplay());
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_NETWORK_OFFERING_REMOVE, vmInstance.getAccountId(), vmInstance.getDataCenterId(), vmInstance.getId(), nicIdString,
                    newNetworkOfferingId, null, 0L, VirtualMachine.class.getName(), vmInstance.getUuid(), vmInstance.isDisplay());
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_NETWORK_OFFERING_ASSIGN, vmInstance.getAccountId(), vmInstance.getDataCenterId(), vmInstance.getId(),
                    oldNicIdString, oldNetworkOfferingId, null, 0L, VirtualMachine.class.getName(), vmInstance.getUuid(), vmInstance.isDisplay());

            if (vmInstance.getState() == State.Running) {
                try {
                    VirtualMachineProfile vmProfile = new VirtualMachineProfileImpl(vmInstance);
                    User callerUser = _accountMgr.getActiveUser(CallContext.current().getCallingUserId());
                    ReservationContext context = new ReservationContextImpl(null, null, callerUser, caller);
                    DeployDestination dest = new DeployDestination(dc, null, null, null);
                    _networkMgr.prepare(vmProfile, dest, context);
                } catch (final Exception e) {
                    logger.info("Got exception: ", e);
                }
            }

            return _vmDao.findById(vmInstance.getId());
        }

        throw new CloudRuntimeException(String.format("something strange happened, new default network(%s) is not null, and is not equal to the network(%d) of the chosen nic", newdefault, nic.getNetworkId()));
    }

    @Override
    public UserVm updateNicIpForVirtualMachine(UpdateVmNicIpCmd cmd) {
        Long nicId = cmd.getNicId();
        String ipaddr = cmd.getIpaddress();
        String macAddress = cmd.getMacAddress();
        Account caller = CallContext.current().getCallingAccount();

        //check whether the nic belongs to user vm.
        NicVO nicVO = _nicDao.findById(nicId);
        if (nicVO == null) {
            throw new InvalidParameterValueException("There is no nic for the " + nicId);
        }

        if (nicVO.getVmType() != VirtualMachine.Type.User) {
            throw new InvalidParameterValueException("The nic is not belongs to user vm");
        }

        UserVm vm = _vmDao.findById(nicVO.getInstanceId());
        if (vm == null) {
            throw new InvalidParameterValueException("There is no vm with the nic");
        }

        Network network = _networkDao.findById(nicVO.getNetworkId());
        if (network == null) {
            throw new InvalidParameterValueException("There is no network with the nic");
        }
        // Don't allow to update vm nic ip if network is not in Implemented/Setup/Allocated state
        if (!(network.getState() == Network.State.Allocated || network.getState() == Network.State.Implemented || network.getState() == Network.State.Setup)) {
            throw new InvalidParameterValueException("Network is not in the right state to update vm nic ip. Correct states are: " + Network.State.Allocated + ", " + Network.State.Implemented + ", "
                    + Network.State.Setup);
        }

        String currentNicIp = nicVO.getIPv4Address();
        String currentNicMac = nicVO.getMacAddress();
        boolean ipProvided = StringUtils.isNotBlank(ipaddr);
        boolean ipSameAsCurrent = ipProvided && StringUtils.equals(ipaddr, currentNicIp);
        boolean ipChangeRequested = !ipProvided || !ipSameAsCurrent;

        boolean macProvided = StringUtils.isNotBlank(macAddress);
        String normalizedMacAddress = null;
        boolean macSameAsCurrent = false;
        if (macProvided) {
            if (!NetUtils.isValidMac(macAddress)) {
                throw new InvalidParameterValueException(String.format("Invalid MAC address %s provided for network %s", macAddress, network.getUuid()));
            }
            normalizedMacAddress = NetUtils.standardizeMacAddress(macAddress);
            String currentNormalizedMac = StringUtils.isNotBlank(currentNicMac) ? NetUtils.standardizeMacAddress(currentNicMac) : null;
            macSameAsCurrent = StringUtils.equalsIgnoreCase(normalizedMacAddress, currentNormalizedMac);
        }

        if (!ipChangeRequested && (!macProvided || macSameAsCurrent)) {
            logger.debug("Requested IP/MAC values match current NIC configuration for NIC {}", nicVO.getUuid());
            return vm;
        }

        NetworkOfferingVO offering = _networkOfferingDao.findByIdIncludingRemoved(network.getNetworkOfferingId());
        if (offering == null) {
            throw new InvalidParameterValueException("There is no network offering with the network");
        }
        if (!_networkModel.listNetworkOfferingServices(offering.getId()).isEmpty() && vm.getState() != State.Stopped) {
            InvalidParameterValueException ex = new InvalidParameterValueException(
                    "VM is not Stopped, unable to update the vm nic having the specified id");
            ex.addProxyObject(vm.getUuid(), "vmId");
            throw ex;
        }

        // verify permissions
        _accountMgr.checkAccess(caller, null, true, vm);
        DrVmOperationGuard.check(vm.getId(), Operation.CHANGE_NIC);
        Account ipOwner = _accountDao.findByIdIncludingRemoved(vm.getAccountId());

        // verify ip address
        logger.debug("Calling the IP allocation ...");
        DataCenter dc = _dcDao.findById(network.getDataCenterId());
        if (dc == null) {
            throw new InvalidParameterValueException("There is no dc with the NIC");
        }
        if (!ipChangeRequested || network.getGuestType() == Network.GuestType.L2) {
            logger.debug("No managed IPv4 change for NIC {}", nicVO.getUuid());
        } else if (dc.getNetworkType() == NetworkType.Advanced && network.getGuestType() == Network.GuestType.Isolated) {
            try {
                ipaddr = _ipAddrMgr.allocateGuestIP(network, ipaddr);
            } catch (InsufficientAddressCapacityException e) {
                throw new InvalidParameterValueException(String.format("Allocating IP to guest NIC %s failed, for insufficient address capacity", nicVO));
            }
            if (ipaddr == null) {
                throw new InvalidParameterValueException(String.format("Allocating IP to guest NIC %s failed, please choose another IP", nicVO));
            }

            if (nicVO.getIPv4Address() != null) {
                updatePublicIpDnatVmIp(vm.getId(), network.getId(), nicVO.getIPv4Address(), ipaddr);
                updateLoadBalancerRulesVmIp(vm.getId(), network.getId(), nicVO.getIPv4Address(), ipaddr);
                updatePortForwardingRulesVmIp(vm.getId(), network.getId(), nicVO.getIPv4Address(), ipaddr);
            }
            nicVO.setIPv4Address(ipaddr);
        } else if (dc.getNetworkType() == NetworkType.Basic || network.getGuestType()  == Network.GuestType.Shared) {
            //handle the basic networks here
            //for basic zone, need to provide the podId to ensure proper ip alloation
            Long podId = null;
            if (dc.getNetworkType() == NetworkType.Basic) {
                podId = vm.getPodIdToDeployIn();
                if (podId == null) {
                    throw new InvalidParameterValueException("Instance Pod ID is null in Basic zone; can't decide the range for IP allocation");
                }
            }

            try {
                ipaddr = _ipAddrMgr.allocatePublicIpForGuestNic(network, podId, ipOwner, ipaddr);
                if (ipaddr == null) {
                    throw new InvalidParameterValueException("Allocating IP to guest NIC " + nicVO.getUuid() + " failed, please choose another IP");
                }

                try {
                    ipaddr = _ipAddrMgr.allocatePublicIpForGuestNic(network, podId, ipOwner, ipaddr);
                    if (ipaddr == null) {
                        throw new InvalidParameterValueException("Allocating ip to guest nic " + nicVO.getUuid() + " failed, please choose another ip");
                    }

                    final IPAddressVO newIp = _ipAddressDao.findByIpAndSourceNetworkId(network.getId(), ipaddr);
                    final Vlan vlan = _vlanDao.findById(newIp.getVlanId());
                    nicVO.setIPv4Gateway(vlan.getVlanGateway());
                    nicVO.setIPv4Netmask(vlan.getVlanNetmask());

                    final IPAddressVO ip = _ipAddressDao.findByIpAndSourceNetworkId(nicVO.getNetworkId(), nicVO.getIPv4Address());
                    if (ip != null) {
                        Transaction.execute(new TransactionCallbackNoReturn() {
                            @Override
                            public void doInTransactionWithoutResult(TransactionStatus status) {
                                _ipAddrMgr.markIpAsUnavailable(ip.getId());
                                _ipAddressDao.unassignIpAddress(ip.getId());
                            }
                        });
                    }
                } catch (InsufficientAddressCapacityException e) {
                    logger.error("Allocating ip to guest nic {} failed, for insufficient address capacity", nicVO);
                    return null;
                }
            } catch (InsufficientAddressCapacityException e) {
                logger.error("Allocating IP to guest NIC {} failed, for insufficient address capacity", nicVO);
                return null;
            }

            logger.debug("Updating IPv4 address of NIC " + nicVO + " to " + ipaddr + "/" + nicVO.getIPv4Netmask() + " with gateway " + nicVO.getIPv4Gateway());
            nicVO.setIPv4Address(ipaddr);
        }

        if (macProvided && !macSameAsCurrent) {
            logger.debug(String.format("Updating MAC address of NIC %s from %s to %s", nicVO.getUuid(), nicVO.getMacAddress(), normalizedMacAddress));
            nicVO.setMacAddress(normalizedMacAddress);
        }
        _nicDao.persist(nicVO);
        publishNicEventMessageBus(vm.getId(), vm.getAccountId(), nicVO.getId(), EVENT_NIC_UPDATE);
        return vm;
    }

    @Override
    public UserVm updateVirtualMachineNic(UpdateVmNicCmd cmd) {
        Long nicId = cmd.getNicId();
        Boolean isNicEnabled = cmd.isEnabled();
        Account caller = CallContext.current().getCallingAccount();

        NicVO nic = _nicDao.findById(nicId);
        if (nic == null) {
            throw new InvalidParameterValueException("Unable to find the specified NIC.");
        }

        UserVmVO vmInstance = _vmDao.findById(nic.getInstanceId());
        if (vmInstance == null) {
            throw new InvalidParameterValueException("Unable to find a virtual machine associated with the specified NIC.");
        }

        if (vmInstance.getHypervisorType() != HypervisorType.KVM) {
            throw new InvalidParameterValueException("Updating the VM NIC is only supported by the KVM hypervisor.");
        }

        NetworkVO network = _networkDao.findById(nic.getNetworkId());
        if (network == null) {
            throw new InvalidParameterValueException("Unable to find NIC's network.");
        }

        _accountMgr.checkAccess(caller, null, true, vmInstance);
        DrVmOperationGuard.check(vmInstance.getId(), Operation.CHANGE_NIC);

        if (isNicEnabled == null) {
            return vmInstance;
        }

        boolean success = false;
        try {
            success = _itMgr.updateVmNic(vmInstance, nic, isNicEnabled);
        } catch (ResourceUnavailableException e) {
            throw new CloudRuntimeException(String.format("Unable to update NIC %s of VM %s in network %s due to: %s.", nic, vmInstance, network.getUuid(), e.getMessage()));
        } catch (ConcurrentOperationException e) {
            throw new CloudRuntimeException(String.format("Concurrent operations while updating NIC %s for VM %s: %s.", nic, vmInstance, e.getMessage()));
        }

        if (!success) {
            throw new CloudRuntimeException(String.format("Failed to update NIC %s of VM %s in network %s.", nic, vmInstance, network.getUuid()));
        }

        logger.debug("Successfully updated NIC {} in network {} for VM {}.", nic, network.getUuid(), vmInstance);
        return vmInstance;
    }

    private void updatePublicIpDnatVmIp(long vmId, long networkId, String oldIp, String newIp) {
        if (!_networkModel.areServicesSupportedInNetwork(networkId, Service.StaticNat)) {
            return;
        }
        List<IPAddressVO> publicIps = _ipAddressDao.listByAssociatedVmId(vmId);
        for (IPAddressVO publicIp : publicIps) {
            if (oldIp.equals(publicIp.getVmIp()) && publicIp.getAssociatedWithNetworkId() == networkId) {
                publicIp.setVmIp(newIp);
                _ipAddressDao.persist(publicIp);
            }
        }
    }

    private void updateLoadBalancerRulesVmIp(long vmId, long networkId, String oldIp, String newIp) {
        if (!_networkModel.areServicesSupportedInNetwork(networkId, Service.Lb)) {
            return;
        }
        List<LoadBalancerVMMapVO> loadBalancerVMMaps = _loadBalancerVMMapDao.listByInstanceId(vmId);
        for (LoadBalancerVMMapVO map : loadBalancerVMMaps) {
            long lbId = map.getLoadBalancerId();
            FirewallRuleVO rule = _rulesDao.findById(lbId);
            if (oldIp.equals(map.getInstanceIp()) && networkId == rule.getNetworkId()) {
                map.setInstanceIp(newIp);
                _loadBalancerVMMapDao.persist(map);
            }
        }
    }

    private void updatePortForwardingRulesVmIp(long vmId, long networkId, String oldIp, String newIp) {
        if (!_networkModel.areServicesSupportedInNetwork(networkId, Service.PortForwarding)) {
            return;
        }
        List<PortForwardingRuleVO> firewallRules = _portForwardingDao.listByVm(vmId);
        for (PortForwardingRuleVO firewallRule : firewallRules) {
            FirewallRuleVO rule = _rulesDao.findById(firewallRule.getId());
            if (oldIp.equals(firewallRule.getDestinationIpAddress().toString()) && networkId == rule.getNetworkId()) {
                firewallRule.setDestinationIpAddress(new Ip(newIp));
                _portForwardingDao.persist(firewallRule);
            }
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_UPGRADE, eventDescription = "Upgrading VM", async = true)
    public UserVm upgradeVirtualMachine(ScaleVMCmd cmd) throws ResourceUnavailableException, ConcurrentOperationException, ManagementServerException,
    VirtualMachineMigrationException {

        Long vmId = cmd.getId();
        Long newServiceOfferingId = cmd.getServiceOfferingId();
        VirtualMachine vm = (VirtualMachine) this._entityMgr.findById(VirtualMachine.class, vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("Unable to find VM's UUID");
        }
        if (Hypervisor.HypervisorType.External.equals(vm.getHypervisorType())) {
            logger.error("Scale VM not supported for {} as it is {} hypervisor instance",
                    vm, Hypervisor.HypervisorType.External.name());
            throw new InvalidParameterValueException(String.format("Operation not supported for instance: %s",
                    vm.getName()));
        }
        if (vm instanceof UserVmVO && SHAREDFSVM.equals(((UserVmVO)vm).getUserVmType())) {
            throw new InvalidParameterValueException("Use the SharedFS compute operation to change this VM's offering");
        }
        CallContext.current().setEventDetails("Vm Id: " + vm.getUuid());

        Map<String, String> cmdDetails = cmd.getDetails();

        updateInstanceDetailsMapWithCurrentValuesForAbsentDetails(cmdDetails, vm, newServiceOfferingId);

        boolean result = upgradeVirtualMachine(vmId, newServiceOfferingId, cmdDetails);
        if (result) {
            UserVmVO vmInstance = _vmDao.findById(vmId);
            if (vmInstance.getState().equals(State.Stopped)) {
                // Generate usage event for VM upgrade
                generateUsageEvent(vmInstance, vmInstance.isDisplayVm(), EventTypes.EVENT_VM_UPGRADE);
            }
            return vmInstance;
        } else {
            throw new CloudRuntimeException("Failed to scale the VM");
        }
    }

    @Override
    public boolean upgradeVirtualMachine(Long vmId, Long newServiceOfferingId, Map<String, String> customParameters) throws ResourceUnavailableException,
    ConcurrentOperationException, ManagementServerException, VirtualMachineMigrationException {
        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        if (vm == null) {
            return false;
        }
        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, vm);
        try (var ft = ftctlLifecyclePolicy.enterVmOperation(vmId, "scale")) {
            return changeVirtualMachineOffering(vmId, newServiceOfferingId, customParameters);
        }
    }

    private boolean changeVirtualMachineOffering(Long vmId, Long newServiceOfferingId, Map<String, String> customParameters)
            throws ResourceUnavailableException, ConcurrentOperationException, ManagementServerException, VirtualMachineMigrationException {
        checkFastCloneOperationAllowed(vmId, "scale");

        VMInstanceVO vmInstance = _vmInstanceDao.findById(vmId);

        Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, vmInstance);
        DrVmOperationGuard.check(vmId, Operation.CHANGE_OFFERING);
        if (vmInstance == null) {
            logger.error(String.format("VM instance with id [%s] is null, it is not possible to upgrade a null VM.", vmId));
            return false;
        }

        if (State.Stopped.equals(vmInstance.getState())) {
            upgradeStoppedVirtualMachine(vmId, newServiceOfferingId, customParameters);
            return true;
        }

        if (State.Running.equals(vmInstance.getState())) {
            ServiceOfferingVO newServiceOfferingVO = serviceOfferingDao.findById(newServiceOfferingId);
            VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());
            HostVO instanceHost = _hostDao.findById(vmInstance.getHostId());
            _hostDao.loadHostTags(instanceHost);

            Set<String> strictHostTags = UserVmManager.getStrictHostTags();
            if (!instanceHost.checkHostServiceOfferingAndTemplateTags(newServiceOfferingVO, template, strictHostTags)) {
                logger.error("Cannot upgrade VM {} as the new service offering {} does not have the required host tags {}.",
                        vmInstance, newServiceOfferingVO,
                        instanceHost.getHostServiceOfferingAndTemplateMissingTags(newServiceOfferingVO, template, strictHostTags));
                return false;
            }
        }
        return upgradeRunningVirtualMachine(vmId, newServiceOfferingId, customParameters);
    }

    private boolean upgradeRunningVirtualMachine(Long vmId, Long newServiceOfferingId, Map<String, String> customParameters) throws ResourceUnavailableException,
    ConcurrentOperationException, ManagementServerException, VirtualMachineMigrationException {

        Account caller = CallContext.current().getCallingAccount();
        VMInstanceVO vmInstance = _vmInstanceDao.findById(vmId);
        Account owner = _accountDao.findById(vmInstance.getAccountId());

        Set<HypervisorType> supportedHypervisorTypes = new HashSet<>();
        supportedHypervisorTypes.add(HypervisorType.XenServer);
        supportedHypervisorTypes.add(HypervisorType.VMware);
        supportedHypervisorTypes.add(HypervisorType.Simulator);
        supportedHypervisorTypes.add(HypervisorType.KVM);

        HypervisorType vmHypervisorType = vmInstance.getHypervisorType();

        if (!supportedHypervisorTypes.contains(vmHypervisorType)) {
            String message = String.format("Scaling the VM dynamically is not supported for VMs running on Hypervisor [%s].", vmInstance.getHypervisorType());
            logger.info(message);
            throw new InvalidParameterValueException(message);
        }

        _accountMgr.checkAccess(caller, null, true, vmInstance);

        //Check if its a scale "up"
        ServiceOfferingVO newServiceOffering = serviceOfferingDao.findById(newServiceOfferingId);
        if (newServiceOffering.isDynamic()) {
            newServiceOffering.setDynamicFlag(true);
            validateCustomParameters(newServiceOffering, customParameters);
            newServiceOffering = serviceOfferingDao.getComputeOffering(newServiceOffering, customParameters);
        }

        // Check that the specified service offering ID is valid
        _itMgr.checkIfCanUpgrade(vmInstance, newServiceOffering);

        ServiceOfferingVO currentServiceOffering = serviceOfferingDao.findByIdIncludingRemoved(vmInstance.getId(), vmInstance.getServiceOfferingId());
        if (newServiceOffering.isDynamicScalingEnabled() != currentServiceOffering.isDynamicScalingEnabled()) {
            throw new InvalidParameterValueException("Unable to Scale VM: since dynamic scaling enabled flag is not same for new service offering and old service offering");
        }

        validateDiskOfferingChecks(currentServiceOffering, newServiceOffering);

        int newCpu = newServiceOffering.getCpu();
        int newMemory = newServiceOffering.getRamSize();
        int newSpeed = newServiceOffering.getSpeed();
        boolean cpuCapEnabledForTheNewOffering = newServiceOffering.getLimitCpuUse();
        int currentCpu = currentServiceOffering.getCpu();
        int currentMemory = currentServiceOffering.getRamSize();
        int currentSpeed = currentServiceOffering.getSpeed();
        boolean cpuCapEnabledForTheCurrentOffering = currentServiceOffering.getLimitCpuUse();
        int memoryDiff = newMemory - currentMemory;
        int cpuDiff = newCpu * newSpeed - currentCpu * currentSpeed;

        boolean scalingDown = newSpeed < currentSpeed || newMemory < currentMemory || newCpu < currentCpu;
        if (scalingDown) {
            throw new InvalidParameterValueException(String.format("Scaling down is not supported while the VM is running. The new service offering attributes " +
                    "{\"memory\": %s, \"CPU speed\": %s, \"vCPUs\": %s} must not be lower than the current values {\"memory\": %s, \"CPU speed\": %s, \"vCPUs\": %s}.",
                    newMemory, newSpeed, newCpu, currentMemory, currentSpeed, currentCpu));
        }

        boolean sameAmountOfResourcesAsThePreviousOffering = newSpeed == currentSpeed && newMemory == currentMemory && newCpu == currentCpu;
        boolean cpuCapChange = cpuCapEnabledForTheCurrentOffering != cpuCapEnabledForTheNewOffering;
        if (sameAmountOfResourcesAsThePreviousOffering && (vmHypervisorType != HypervisorType.KVM || !cpuCapChange)) {
            throw new InvalidParameterValueException("While the VM is running, scaling to a service offering with the same attributes (memory, CPU speed and vCPUs) " +
                    "is only allowed when the CPU cap is changed.");
        }

        serviceOfferingDao.loadDetails(currentServiceOffering);
        serviceOfferingDao.loadDetails(newServiceOffering);

        Map<String, String> currentDetails = currentServiceOffering.getDetails();
        Map<String, String> newDetails = newServiceOffering.getDetails();
        String currentVgpuType = currentDetails.get("vgpuType");
        String newVgpuType = newDetails.get("vgpuType");

        if (currentVgpuType != null && (newVgpuType == null || !newVgpuType.equalsIgnoreCase(currentVgpuType))) {
            throw new InvalidParameterValueException(String.format("Dynamic scaling of vGPU type is not supported. VM has vGPU Type: [%s].", currentVgpuType));
        }

        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());

        List<Reserver> reservations = new ArrayList<>();
        try {
        // Check resource limits
        _resourceLimitMgr.checkVmResourceLimitsForServiceOfferingChange(owner, vmInstance.isDisplay(), (long) currentCpu, (long) newCpu,
                (long) currentMemory, (long) newMemory, currentServiceOffering, newServiceOffering, template, reservations);

        // Dynamically upgrade the running vms
        boolean success = false;
        if (vmInstance.getState().equals(State.Running)) {
            int retry = _scaleRetry;
            ExcludeList excludes = new ExcludeList();

            // Check zone wide flag
            boolean enableDynamicallyScaleVm = EnableDynamicallyScaleVm.valueIn(vmInstance.getDataCenterId());
            if (!enableDynamicallyScaleVm) {
                throw new PermissionDeniedException("Dynamically scaling Instances is disabled for this zone, please contact your admin.");
            }

            // Check vm flag
            if (!vmInstance.isDynamicallyScalable()) {
                throw new CloudRuntimeException(String.format("Unable to scale %s as it does not have tools to support dynamic scaling.", vmInstance));
            }

            // Check disable threshold for cluster is not crossed
            HostVO host = _hostDao.findById(vmInstance.getHostId());
            _hostDao.loadDetails(host);
            if (_capacityMgr.checkIfClusterCrossesThreshold(host.getClusterId(), cpuDiff, memoryDiff)) {
                throw new CloudRuntimeException(String.format("Unable to scale %s due to insufficient resources.", vmInstance));
            }

            while (retry-- != 0) { // It's != so that it can match -1.
                try {
                    boolean existingHostHasCapacity = false;

                    // Increment CPU and Memory count accordingly.
                    _resourceLimitMgr.updateVmResourceCountForServiceOfferingChange(caller.getAccountId(), vmInstance.isDisplay(),
                            (long) currentCpu, (long) newCpu, (long) currentMemory, (long) newMemory,
                            currentServiceOffering, newServiceOffering, template);

                    // #1 Check existing host has capacity & and the correct tags
                    if (!excludes.shouldAvoid(ApiDBUtils.findHostById(vmInstance.getHostId()))) {
                        existingHostHasCapacity = _capacityMgr.checkIfHostHasCpuCapability(host, newCpu, newSpeed)
                                && _capacityMgr.checkIfHostHasCapacity(host, cpuDiff, ByteScaleUtils.mebibytesToBytes(memoryDiff), false,
                                        _capacityMgr.getClusterOverProvisioningFactor(host.getClusterId(), Capacity.CAPACITY_TYPE_CPU),
                                        _capacityMgr.getClusterOverProvisioningFactor(host.getClusterId(), Capacity.CAPACITY_TYPE_MEMORY), false)
                                && checkEnforceStrictHostTagCheck(vmInstance, host);
                        excludes.addHost(vmInstance.getHostId());
                    }

                    boolean autoMigrateVmToASuitableHost = AutoMigrateVmOnLiveScaleInsufficientCapacity.valueIn(host.getClusterId());
                    if (!existingHostHasCapacity && !autoMigrateVmToASuitableHost) {
                        logger.error("Unable to scale the VM [{}] because the host [{}] in which it is currently allocated does not " +
                                "have enough compute capacity to scale the instance and the VM should not be automatically migrated to another host " +
                                "([{}] setting is [false]).", vmInstance.getInstanceName(), host.getName(), AutoMigrateVmOnLiveScaleInsufficientCapacity.key());
                        return false;
                    }

                    // #2 migrate the vm if host doesn't have capacity or is in avoid set
                    if (!existingHostHasCapacity) {
                        logger.info("Host [{}] does not have enough compute capacity to scale the instance [{}]. Since the [{}] setting is " +
                                        "[true], the VM will be migrated to a suitable host and, if succeeded, the VM will be live scaled to the requested " +
                                        "compute offering.", host.getName(), vmInstance.getInstanceName(), AutoMigrateVmOnLiveScaleInsufficientCapacity.key());
                        _itMgr.findHostAndMigrate(vmInstance.getUuid(), newServiceOfferingId, customParameters, excludes);
                    }

                    // #3 resize or migrate the root volume if required
                    DiskOfferingVO newDiskOffering = _diskOfferingDao.findById(newServiceOffering.getDiskOfferingId());
                    changeDiskOfferingForRootVolume(vmId, newDiskOffering, customParameters, vmInstance.getDataCenterId());

                    // #4 scale the vm now
                    vmInstance = _vmInstanceDao.findById(vmId);
                    _itMgr.reConfigureVm(vmInstance.getUuid(), currentServiceOffering, newServiceOffering, customParameters, existingHostHasCapacity);
                    success = true;
                    return success;
                } catch (InsufficientCapacityException | ResourceUnavailableException | ConcurrentOperationException e) {
                    logger.error(String.format("Unable to scale %s due to [%s].", vmInstance, e.getMessage()), e);
                } finally {
                    if (!success) {
                        // Decrement CPU and Memory count accordingly.
                        _resourceLimitMgr.updateVmResourceCountForServiceOfferingChange(caller.getAccountId(), vmInstance.isDisplay(),
                                (long) newCpu, (long) currentCpu, (long) newMemory, (long) currentMemory,
                                newServiceOffering, currentServiceOffering, template);
                    }
                }
            }
        }
        return success;

        } finally {
            ReservationHelper.closeAll(reservations);
        }
    }

    protected void validateDiskOfferingChecks(ServiceOfferingVO currentServiceOffering, ServiceOfferingVO newServiceOffering) {
        if (currentServiceOffering.getDiskOfferingStrictness() != newServiceOffering.getDiskOfferingStrictness()) {
            throw new InvalidParameterValueException("Unable to Scale VM, since disk offering strictness flag is not same for new service offering and old service offering");
        }

        if (currentServiceOffering.getDiskOfferingStrictness() && !currentServiceOffering.getDiskOfferingId().equals(newServiceOffering.getDiskOfferingId())) {
            throw new InvalidParameterValueException("Unable to Scale VM, since disk offering id associated with the old service offering is not same for new service offering");
        }

        _volService.validateChangeDiskOfferingEncryptionType(currentServiceOffering.getDiskOfferingId(), newServiceOffering.getDiskOfferingId());
    }

    private void changeDiskOfferingForRootVolume(Long vmId, DiskOfferingVO newDiskOffering, Map<String, String> customParameters, Long zoneId) throws ResourceAllocationException {

        if (!AllowDiskOfferingChangeDuringScaleVm.valueIn(zoneId)) {
            if (logger.isDebugEnabled()) {
                logger.debug(String.format("Changing the disk offering of the root volume during the compute offering change operation is disabled. Please check the setting [%s].", AllowDiskOfferingChangeDuringScaleVm.key()));
            }
            return;
        }

        List<VolumeVO> vols = _volsDao.findReadyAndAllocatedRootVolumesByInstance(vmId);

        for (final VolumeVO rootVolumeOfVm : vols) {
            DiskOfferingVO currentRootDiskOffering = _diskOfferingDao.findById(rootVolumeOfVm.getDiskOfferingId());
            Long rootDiskSize= null;
            Long rootDiskSizeBytes = null;
            if (customParameters.containsKey(ApiConstants.ROOT_DISK_SIZE)) {
                rootDiskSize = Long.parseLong(customParameters.get(ApiConstants.ROOT_DISK_SIZE));
                rootDiskSizeBytes = rootDiskSize << 30;
            }
            if (currentRootDiskOffering.getId() == newDiskOffering.getId() &&
                    (!newDiskOffering.isCustomized() || (newDiskOffering.isCustomized() && Objects.equals(rootVolumeOfVm.getSize(), rootDiskSizeBytes)))) {
                if (logger.isDebugEnabled()) {
                    logger.debug("Volume {} is already having disk offering {}", rootVolumeOfVm, newDiskOffering);
                }
                continue;
            }
            HypervisorType hypervisorType = _volsDao.getHypervisorType(rootVolumeOfVm.getId());
            if (HypervisorType.Simulator != hypervisorType) {
                Long minIopsInNewDiskOffering = null;
                Long maxIopsInNewDiskOffering = null;
                boolean autoMigrate = false;
                boolean shrinkOk = false;
                if (customParameters.containsKey(MIN_IOPS)) {
                    minIopsInNewDiskOffering = Long.parseLong(customParameters.get(MIN_IOPS));
                }

                if (customParameters.containsKey(IOPS_LIMIT)) {
                    maxIopsInNewDiskOffering = Long.parseLong(customParameters.get(IOPS_LIMIT));
                } else if (customParameters.containsKey(MAX_IOPS)) {
                    maxIopsInNewDiskOffering = Long.parseLong(customParameters.get(MAX_IOPS));
                }
                if (customParameters.containsKey(ApiConstants.AUTO_MIGRATE)) {
                    autoMigrate = Boolean.parseBoolean(customParameters.get(ApiConstants.AUTO_MIGRATE));
                }
                if (customParameters.containsKey(ApiConstants.SHRINK_OK)) {
                    shrinkOk = Boolean.parseBoolean(customParameters.get(ApiConstants.SHRINK_OK));
                }
                ChangeOfferingForVolumeCmd changeOfferingForVolumeCmd = new ChangeOfferingForVolumeCmd(rootVolumeOfVm.getId(), newDiskOffering.getId(), minIopsInNewDiskOffering, maxIopsInNewDiskOffering, autoMigrate, shrinkOk);
                if (rootDiskSize != null) {
                    changeOfferingForVolumeCmd.setSize(rootDiskSize);
                }
                Volume result = _volumeService.changeDiskOfferingForVolume(changeOfferingForVolumeCmd);
                if (result == null) {
                    throw new CloudRuntimeException("Failed to change disk offering of the root volume");
                }
            } else if (newDiskOffering.getDiskSize() > 0 && currentRootDiskOffering.getDiskSize() != newDiskOffering.getDiskSize()) {
                throw new InvalidParameterValueException("Hypervisor " + hypervisorType + " does not support volume resize");
            }
        }
    }

    @Override
    public HashMap<String, VolumeStatsEntry> getVolumeStatistics(long clusterId, String poolUuid, StoragePoolType poolType,  int timeout) {
        StoragePoolVO storagePool = _storagePoolDao.findPoolByUUID(poolUuid);
        if (storagePool == null) {
            logger.debug("Unable to collect volume stats as storage pool {} was not found", poolUuid);
            return null;
        }
        List<HostVO> neighbors = _resourceMgr.listHostsInClusterByStatus(clusterId, Status.Up);
        if (CollectionUtils.isEmpty(neighbors)) {
            logger.debug("Unable to collect volume stats for storage pool {} as cluster {} has no Up hosts", poolUuid, clusterId);
            return null;
        }
        HashMap<String, VolumeStatsEntry> volumeStatsByUuid = new HashMap<>();

        for (HostVO neighbor : neighbors) {

            // - zone wide storage for specific hypervisortypes
            if ((ScopeType.ZONE.equals(storagePool.getScope()) && storagePool.getHypervisor() != neighbor.getHypervisorType())) {
                // skip this neighbour if their hypervisor type is not the same as that of the store
                continue;
            }

            List<String> volumeLocators = getVolumesByHost(neighbor, storagePool);
            if (!CollectionUtils.isEmpty(volumeLocators)) {

                GetVolumeStatsCommand cmd = new GetVolumeStatsCommand(poolType, poolUuid, volumeLocators);
                Answer answer = null;

                DataStoreProvider storeProvider = _dataStoreProviderMgr
                        .getDataStoreProvider(storagePool.getStorageProviderName());
                DataStoreDriver storeDriver = storeProvider != null ? storeProvider.getDataStoreDriver() : null;

                if (storeDriver instanceof PrimaryDataStoreDriver && ((PrimaryDataStoreDriver) storeDriver).canProvideVolumeStats()) {
                    // Get volume stats from the pool directly instead of sending cmd to host
                    answer = storageManager.getVolumeStats(storagePool, cmd);
                } else {
                    if (timeout > 0) {
                        cmd.setWait(timeout/1000);
                    }

                    answer = _agentMgr.easySend(neighbor.getId(), cmd);
                }

                if (answer != null && answer instanceof GetVolumeStatsAnswer){
                    GetVolumeStatsAnswer volstats = (GetVolumeStatsAnswer)answer;
                    if (volstats.getVolumeStats() != null) {
                        volumeStatsByUuid.putAll(volstats.getVolumeStats());
                    }
                }
            }
        }
        return volumeStatsByUuid.size() > 0 ? volumeStatsByUuid : null;
    }

    private List<String> getVolumesByHost(HostVO host, StoragePool pool) {
        List<Long> vmsPerHost = _vmInstanceDao.listIdsByHostIdForVolumeStats(host.getId());
        return vmsPerHost.stream()
                .flatMap(vmId -> _volsDao.findNonDestroyedVolumesByInstanceIdAndPoolId(vmId,pool.getId()).stream().map(vol ->
                vol.getState() == Volume.State.Ready ? (vol.getFormat() == ImageFormat.OVA ? vol.getChainInfo() : vol.getPath()) : null).filter(Objects::nonNull))
                .collect(Collectors.toList());
    }

    @Override
    @DB
    @ActionEvent(eventType = EventTypes.EVENT_VM_RECOVER, eventDescription = "Recovering VM")
    public UserVm recoverVirtualMachine(RecoverVMCmd cmd) throws ResourceAllocationException, CloudRuntimeException {

        final Long vmId = cmd.getId();
        Account caller = CallContext.current().getCallingAccount();
        final Long userId = caller.getAccountId();

        // Verify input parameters
        final UserVmVO vm = _vmDao.findById(vmId);

        if (vm == null) {
            throw new InvalidParameterValueException("Unable to find an Instance with id " + vmId);
        }
        if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }

        // When trying to expunge, permission is denied when the caller is not an admin and the AllowUserExpungeRecoverVm is false for the caller.
        if (!_accountMgr.isAdmin(userId) && !AllowUserExpungeRecoverVm.valueIn(userId)) {
            throw new PermissionDeniedException("Recovering a vm can only be done by an Admin. Or when the allow.user.expunge.recover.vm key is set.");
        }

        _accountMgr.checkAccess(caller, null, true, vm);
        DrVmOperationGuard.check(vmId, Operation.RESTORE);

        if (vm.getRemoved() != null) {
            if (logger.isDebugEnabled()) {
                logger.debug("Unable to find vm. vm is removed: {}", vm);
            }
            throw new InvalidParameterValueException("Unable to find vm by id " + vm.getUuid());
        }

        if (vm.getState() != State.Destroyed) {
            if (logger.isDebugEnabled()) {
                logger.debug("vm {} is not in the Destroyed state. current sate: {}", vm, vm.getState());
            }
            throw new InvalidParameterValueException("Vm with id " + vm.getUuid() + " is not in the right state");
        }

        if (logger.isDebugEnabled()) {
            logger.debug("Recovering vm {}", vm);
        }

        Transaction.execute(new TransactionCallbackWithExceptionNoReturn<ResourceAllocationException>() {
            @Override public void doInTransactionWithoutResult(TransactionStatus status) throws ResourceAllocationException {

                Account account = _accountDao.lockRow(vm.getAccountId(), true);

                // if the account is deleted, throw error
                if (account.getRemoved() != null) {
                    throw new CloudRuntimeException("Unable to recover Instance as the Account is deleted");
                }

                // Get serviceOffering for Virtual Machine
                ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
                VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());

                List<Reserver> reservations = new ArrayList<>();
                try {
                // First check that the maximum number of UserVMs, CPU and Memory limit for the given
                // accountId will not be exceeded
                if (!VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
                    resourceLimitService.checkVmResourceLimit(account, vm.isDisplayVm(), serviceOffering, template, reservations);
                }

                _haMgr.cancelDestroy(vm, vm.getHostId());

                try {
                    if (!_itMgr.stateTransitTo(vm, VirtualMachine.Event.RecoveryRequested, null)) {
                        logger.debug("Unable to recover the vm {} because it is not in the correct state. current state: {}", vm, vm.getState());
                        throw new InvalidParameterValueException(String.format("Unable to recover the vm %s because it is not in the correct state. current state: %s", vm, vm.getState()));
                    }
                } catch (NoTransitionException e) {
                    throw new InvalidParameterValueException(String.format("Unable to recover the vm %s because it is not in the correct state. current state: %s", vm, vm.getState()));
                }

                // Recover the VM's disks
                List<VolumeVO> volumes = _volsDao.findByInstance(vmId);
                for (VolumeVO volume : volumes) {
                    if (volume.getVolumeType().equals(Volume.Type.ROOT)) {
                        recoverRootVolume(volume, vmId);
                        break;
                    }
                }

                    //Update Resource Count for the given account
                    resourceCountIncrement(account.getId(), vm.isDisplayVm(), serviceOffering, template, null);

                } finally {
                    ReservationHelper.closeAll(reservations);
                }
            }
        });

        return _vmDao.findById(vmId);
    }

    protected void recoverRootVolume(VolumeVO volume, Long vmId) {
        if (Volume.State.Destroy.equals(volume.getState())) {
            _volumeService.recoverVolume(volume.getId());
            _volsDao.attachVolume(volume.getId(), vmId, ROOT_DEVICE_ID);
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_ATTACH, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(),
                    volume.getDiskOfferingId(), volume.getTemplateId(), volume.getSize(), Volume.class.getName(), volume.getUuid(), vmId, volume.isDisplay());
        } else {
            _volumeService.publishVolumeCreationUsageEvent(volume);
        }
    }

    @Override
    public boolean configure(String name, Map<String, Object> params) throws ConfigurationException {
        _name = name;

        if (_configDao == null) {
            throw new ConfigurationException("Unable to get the configuration dao.");
        }

        Map<String, String> configs = _configDao.getConfiguration("AgentManager", params);

        _instance = configs.get("instance.name");
        if (_instance == null) {
            _instance = "DEFAULT";
        }

        String workers = configs.get("expunge.workers");
        int wrks = NumbersUtil.parseInt(workers, 10);
        capacityReleaseInterval = NumbersUtil.parseInt(_configDao.getValue(Config.CapacitySkipcountingHours.key()), 3600);

        String time = configs.get("expunge.interval");
        _expungeInterval = NumbersUtil.parseInt(time, 86400);
        time = configs.get("expunge.delay");
        _expungeDelay = NumbersUtil.parseInt(time, _expungeInterval);

        _executor = Executors.newScheduledThreadPool(wrks, new NamedThreadFactory("UserVm-Scavenger"));

        int fwrks = NumbersUtil.parseInt(configs.get(FlattenWorkers.key()), Integer.parseInt(FlattenWorkers.defaultValue()));
        _flattenInterval = NumbersUtil.parseInt(configs.get(FlattenInterval.key()), Integer.parseInt(FlattenInterval.defaultValue()));
        _flattenProgressInterval = NumbersUtil.parseInt(configs.get(FlattenProgressInterval.key()), Integer.parseInt(FlattenProgressInterval.defaultValue()));

        _flattenExecutor = Executors.newScheduledThreadPool(fwrks, new NamedThreadFactory("FlattenCloneImage-Scavenger"));
        _flattenProgressExecutor = Executors.newScheduledThreadPool(1, new NamedThreadFactory("FlattenCloneProgress-Scavenger"));

        String vmIpWorkers = configs.get(VmIpFetchTaskWorkers.value());
        int vmipwrks = NumbersUtil.parseInt(vmIpWorkers, 10);

        _vmIpFetchExecutor =   Executors.newScheduledThreadPool(vmipwrks, new NamedThreadFactory("UserVm-ipfetch"));

        String aggregationRange = configs.get("usage.stats.job.aggregation.range");
        int _usageAggregationRange  = NumbersUtil.parseInt(aggregationRange, 1440);
        int HOURLY_TIME = 60;
        final int DAILY_TIME = 60 * 24;
        if (_usageAggregationRange == DAILY_TIME) {
            _dailyOrHourly = true;
        } else if (_usageAggregationRange == HOURLY_TIME) {
            _dailyOrHourly = true;
        } else {
            _dailyOrHourly = false;
        }

        _itMgr.registerGuru(VirtualMachine.Type.User, this);

        VirtualMachine.State.getStateMachine().registerListener(new UserVmStateListener(_usageEventDao, _networkDao, _nicDao, serviceOfferingDao, _vmDao, this, _configDao, vbmcDao));

        String value = _configDao.getValue(Config.SetVmInternalNameUsingDisplayName.key());
        _instanceNameFlag = (value == null) ? false : Boolean.parseBoolean(value);

        _scaleRetry = NumbersUtil.parseInt(configs.get(Config.ScaleRetry.key()), 2);

        _vmIpFetchThreadExecutor = Executors.newFixedThreadPool(VmIpFetchThreadPoolMax.value(), new NamedThreadFactory("vmIpFetchThread"));
        logger.info("User VM Manager is configured.");

        return true;
    }

    @Override
    public String getName() {
        return _name;
    }

    @Override
    public boolean start() {
        _executor.scheduleWithFixedDelay(new ManagedContextRunnable() {
            @Override protected void runInContext() {
                CallContext.register(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM);
                try { reconcileCloneVMSnapshots(); }
                catch (Exception e) { logger.warn("Clone snapshot cleanup scan failed", e); }
                finally { CallContext.unregister(); }
            }
        }, 30, 30, TimeUnit.SECONDS);
        _executor.scheduleWithFixedDelay(new ExpungeTask(), _expungeInterval, _expungeInterval, TimeUnit.SECONDS);
        _vmIpFetchExecutor.scheduleWithFixedDelay(new VmIpFetchTask(), VmIpFetchWaitInterval.value(), VmIpFetchWaitInterval.value(), TimeUnit.SECONDS);
        loadVmDetailsInMapForExternalDhcpIp();
        _flattenExecutor.scheduleWithFixedDelay(new FlattenTask(), _flattenInterval, _flattenInterval, TimeUnit.SECONDS);
        _flattenProgressExecutor.scheduleWithFixedDelay(new FlattenProgressTask(), _flattenProgressInterval, _flattenProgressInterval, TimeUnit.SECONDS);
        return true;
    }

    private void loadVmDetailsInMapForExternalDhcpIp() {

        List<NetworkVO> networks = _networkDao.listByGuestType(Network.GuestType.Shared);
        networks.addAll(_networkDao.listByGuestType(Network.GuestType.L2));

        for (NetworkVO network: networks) {
            if (GuestType.L2.equals(network.getGuestType()) || _networkModel.isSharedNetworkWithoutServices(network.getId())) {
                List<NicVO> nics = _nicDao.listByNetworkId(network.getId());

                for (NicVO nic : nics) {
                    if (nic.getIPv4Address() == null && !isStaticSharedFsPrimaryNic(nic)) {
                        long nicId = nic.getId();
                        long vmId = nic.getInstanceId();
                        VMInstanceVO vmInstance = _vmInstanceDao.findById(vmId);

                        // only load running vms. For stopped vms get loaded on starting
                        if (vmInstance != null && vmInstance.getState() == State.Running) {
                            VmAndCountDetails vmAndCount = new VmAndCountDetails(vmId, VmIpFetchTrialMax.value());
                            vmIdCountMap.put(nicId, vmAndCount);
                        }
                    }
                }
            }
        }
    }

    @Override
    public boolean stop() {
        _executor.shutdown();
        _vmIpFetchExecutor.shutdown();
        _flattenExecutor.shutdown();
        _flattenProgressExecutor.shutdown();
        return true;
    }

    public String getRandomPrivateTemplateName() {
        return UUID.randomUUID().toString();
    }

    @Override
    public boolean expunge(UserVmVO vm) {
        DrVmOperationGuard.check(vm.getId(), Operation.EXPUNGE);
        vm = _vmDao.acquireInLockTable(vm.getId());
        if (vm == null) {
            return false;
        }
        try {
            backupManager.checkAndRemoveBackupOfferingBeforeExpunge(vm);

            // Keep autoscale membership until expunge and resource cleanup succeed.
            // VM expunge 시 할당된 모든 디바이스 자동 해제
            try {
                _managementServer.deallocateAllDevicesOnVmDestroy(vm.getId());
            } catch (Exception e) {
                logger.error("Failed to deallocate devices for expunged VM {}: {}", vm.getId(), e.getMessage(), e);
            }
            resourceScheduleManager.removeSchedulesForResource(ApiCommandResourceType.VirtualMachine, vm.getId());

            releaseNetworkResourcesOnExpunge(vm.getId());

            List<VolumeVO> rootVol = _volsDao.findByInstanceAndType(vm.getId(), Volume.Type.ROOT);
            // expunge the vm
            _itMgr.advanceExpunge(vm.getUuid());
            for (VolumeVO volume : rootVol) {
                clvmPoolManager.clearClvmLockHostDetail(volume);
            }

            // Only if vm is not expunged already, cleanup it's resources
            if (vm.getRemoved() == null) {
                // Cleanup vm resources - all the PF/LB/StaticNat rules
                // associated with vm
                logger.debug("Starting cleaning up vm " + vm + " resources...");
                if (cleanupVmResources(vm)) {
                    logger.debug("Successfully cleaned up vm " + vm + " resources as a part of expunge process");
                } else {
                    logger.warn("Failed to cleanup resources as a part of vm " + vm + " expunge");
                    return false;
                }

                if (vm.getUserDataId() != null) {
                    vm.setUserDataId(null);
                    _vmDao.update(vm.getId(), vm);
                }

                _vmDao.remove(vm.getId());
                vmGuestNetworkStateDao.removeByVmId(vm.getId());
            }

            autoScaleManager.removeVmFromVmGroup(vm.getId());
            return true;

        } catch (ResourceUnavailableException e) {
            logger.warn("Unable to expunge  " + vm, e);
            return false;
        } catch (OperationTimedoutException e) {
            logger.warn("Operation time out on expunging " + vm, e);
            return false;
        } catch (ConcurrentOperationException e) {
            logger.warn("Concurrent operations on expunging " + vm, e);
            return false;
        } finally {
            _vmDao.releaseFromLockTable(vm.getId());
        }
    }

    private void transitionExpungingToError(long vmId) {
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm != null && vm.getState() == State.Expunging) {
            try {
                boolean transitioned = _itMgr.stateTransitTo(vm, VirtualMachine.Event.OperationFailedToError, null);
                if (transitioned) {
                    logger.info("Transitioned VM [{}] from Expunging to Error after failed expunge", vm.getUuid());
                } else {
                    logger.warn("Failed to persist transition of VM [{}] from Expunging to Error after failed expunge, possibly due to concurrent update", vm.getUuid());
                }
            } catch (NoTransitionException e) {
                logger.warn("Failed to transition VM {} to Error state: {}", vm, e.getMessage());
            }
        }
    }

    /**
     * Release network resources, it was done on vm stop previously.
     * @param id vm id
     * @throws ConcurrentOperationException
     * @throws ResourceUnavailableException
     */
    private void releaseNetworkResourcesOnExpunge(long id) throws ConcurrentOperationException, ResourceUnavailableException {
        final VMInstanceVO vmInstance = _vmDao.findById(id);
        if (vmInstance != null){
            final VirtualMachineProfile profile = new VirtualMachineProfileImpl(vmInstance);
            _networkMgr.release(profile, false);
        }
        else {
            logger.error("Couldn't find vm with id = " + id + ", unable to release network resources");
        }
    }

    private boolean cleanupVmResources(UserVmVO vm) {
        long vmId = vm.getId();
        boolean success = true;
        // Remove vm from security groups
        _securityGroupMgr.removeInstanceFromGroups(vm);

        // Remove vm from instance group
        removeInstanceFromInstanceGroup(vmId);

        // cleanup firewall rules
        if (_firewallMgr.revokeFirewallRulesForVm(vmId)) {
            logger.debug("Firewall rules are removed successfully as a part of vm {} expunge", vm);
        } else {
            success = false;
            logger.warn("Fail to remove firewall rules as a part of vm {} expunge", vm);
        }

        // cleanup port forwarding rules
        VMInstanceVO vmInstanceVO = _vmInstanceDao.findById(vmId);
        NsxProviderVO nsx = nsxProviderDao.findByZoneId(vmInstanceVO.getDataCenterId());
        if (Objects.isNull(nsx) || Objects.isNull(kubernetesServiceHelpers.get(0).findByVmId(vmId))) {
            if (_rulesMgr.revokePortForwardingRulesForVm(vmId)) {
                logger.debug("Port forwarding rules are removed successfully as a part of vm {} expunge", vm);
            } else {
                success = false;
                logger.warn("Fail to remove port forwarding rules as a part of vm {} expunge", vm);
            }
        }

        // cleanup load balancer rules
        if (_lbMgr.removeVmFromLoadBalancers(vmId)) {
            logger.debug("Removed vm {} from all load balancers as a part of expunge process", vm);
        } else {
            success = false;
            logger.warn("Fail to remove vm {} from load balancers as a part of expunge process", vm);
        }

        // If vm is assigned to static nat, disable static nat for the ip
        // address and disassociate ip if elasticIP is enabled
        List<IPAddressVO> ips = _ipAddressDao.findAllByAssociatedVmId(vmId);

        for (IPAddressVO ip : ips) {
            try {
                if (_rulesMgr.disableStaticNat(ip.getId(), _accountMgr.getAccount(Account.ACCOUNT_ID_SYSTEM), User.UID_SYSTEM, true)) {
                    logger.debug("Disabled 1-1 NAT for IP address {} as a part of Instance {} expunge", ip, vm);
                } else {
                    logger.warn("Failed to disable static NAT for IP address {} as a part of Instance {} expunge", ip, vm);
                    success = false;
                }
            } catch (ResourceUnavailableException e) {
                success = false;
                logger.warn("Failed to disable static NAT for IP address {} as a part of Instance {} expunge because resource is unavailable", ip, vm, e);
            }
        }

        return success;
    }

    @Override
    public void deletePrivateTemplateRecord(Long templateId) {
        if (templateId != null) {
            _templateDao.remove(templateId);
        }
    }

    // used for vm transitioning to error state
    private void updateVmStateForFailedVmCreation(Long vmId, Long hostId) {

        UserVmVO vm = _vmDao.findById(vmId);

        if (vm != null) {
            _vmDao.loadDetails(vm);
            if ("true".equals(vm.getDetail("vm.creation.source"))) {
                logger.warn("Preserving source-created VM [{}] and its disks after a start failure; retry the same VM", vm.getUuid());
                return;
            }
            if (vm.getState().equals(State.Stopped)) {
                HostVO host = _hostDao.findById(hostId);
                logger.debug("Destroying VM [{}] as it was unable to be deployed on Host: {}.", vm, host);
                try {
                    _itMgr.stateTransitTo(vm, VirtualMachine.Event.OperationFailedToError, null);
                } catch (NoTransitionException e1) {
                    logger.error("Error when transitioning state of [{}].", vm, e1);
                }
                // destroy associated volumes for vm in error state
                // get all volumes in non destroyed state
                logger.debug("Destroying associated volumes of [{}] as it was unable to be deployed.", vm);
                List<VolumeVO> volumesForThisVm = _volsDao.findUsableVolumesForInstance(vm.getId());
                for (VolumeVO volume : volumesForThisVm) {
                    if (volume.getState() != Volume.State.Destroy) {
                        logger.trace("Destroying volume [{}] as its VM was unable to be deployed.", volume);
                        volumeMgr.destroyVolume(volume);
                    }
                }
                String subject = String.format("Failed to deploy Instance [ID: %s]", vm.getUuid());
                String body = String.format("Failed to deploy [%s]%s. To troubleshoot, please check the logs with [logid:%s].",
                        vm,
                        hostId != null ? String.format(" on host [%s]", hostId) : "",
                        ThreadContext.get("logcontextid"));

                _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), subject, body);

                // Get serviceOffering and template for Virtual Machine
                ServiceOfferingVO offering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
                VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());

                // Update Resource Count for the given account
                resourceCountDecrement(vm.getAccountId(), vm.isDisplayVm(), offering, template, null);
            }
        }
    }

    void scheduleIpFetch(long nicId, VmAndCountDetails vmIdAndCount) {
        NicVO nicVo = pendingNic(nicId, vmIdAndCount);
        if (nicVo == null) {
            return;
        }
        long vmId = vmIdAndCount.getVmId();
        if (vmIdAndCount.getRetrievalCount() <= 0) {
            vmIdCountMap.remove(nicId, vmIdAndCount);
            logger.debug("Instance {} NIC {} count is zero .. removing Instance NIC from map ", vmId, nicId);
            ActionEventUtils.onActionEvent(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM,
                    Domain.ROOT_DOMAIN, EventTypes.EVENT_NETWORK_EXTERNAL_DHCP_VM_IPFETCH,
                    "Instance " + vmId + " NIC id "+ nicId + " IP addr fetch failed ", vmId, ApiCommandResourceType.VirtualMachine.toString());
            return;
        }
        UserVm userVm = _vmDao.findById(vmId);
        VMInstanceVO vmInstance = _vmInstanceDao.findById(vmId);
        NetworkVO network = _networkDao.findById(nicVo.getNetworkId());
        VirtualMachineProfile vmProfile = new VirtualMachineProfileImpl(userVm);
        VirtualMachine vm = vmProfile.getVirtualMachine();
        boolean isWindows = _guestOSCategoryDao.findById(_guestOSDao.findById(vm.getGuestOSId()).getCategoryId()).getName().equalsIgnoreCase("Windows");
        _vmIpFetchThreadExecutor.execute(new VmIpAddrFetchThread(vmId, vmInstance.getUuid(), nicId, vmInstance.getInstanceName(),
                isWindows, vm.getHostId(), network.getCidr(), nicVo.getMacAddress()));
    }

    private class VmIpFetchTask extends ManagedContextRunnable {

        @Override
        protected void runInContext() {
            GlobalLock scanLock = GlobalLock.getInternLock("vmIpFetch");
            try {
                if (scanLock.lock(ACQUIRE_GLOBAL_LOCK_TIMEOUT_FOR_COOPERATION)) {
                    try {
                        for (Entry<Long, VmAndCountDetails> entry : vmIdCountMap.entrySet()) {
                            try {
                                scheduleIpFetch(entry.getKey(), entry.getValue());
                            } catch (RuntimeException e) {
                                logger.error("Failed to schedule IP discovery for NIC [{}]", entry.getKey(), e);
                            }
                        }
                    } finally {
                        scanLock.unlock();
                    }
                }
            } finally {
                scanLock.releaseRef();
            }

        }
    }

    private class FlattenTask extends ManagedContextRunnable {
        public FlattenTask() {
        }

        @Override
        protected void runInContext() {
            GlobalLock scanLock = GlobalLock.getInternLock("FlattenFullCloneImage");
            try {
                if (scanLock.lock(ACQUIRE_GLOBAL_LOCK_TIMEOUT_FOR_COOPERATION)) {
                    try {
                        if (flattenOneSharedMountPointFastCloneVolume()) {
                            return;
                        }
                        List<SnapshotVO> snapshot = _snapshotDao.listFullCloneVolumesToFlatten().stream()
                                .filter(thisSnapshot -> !isCloneSnapshotCopyActive(thisSnapshot.getId())).collect(Collectors.toList());
                        if (logger.isInfoEnabled()) {
                            if (snapshot.size() == 0) {
                                logger.trace("Not Found volumes to flatten.");
                            } else {
                                logger.info("There is a total of " + snapshot.size() + " volume to flatten. The volume making the current flatten request is [id : " +snapshot.get(0).getVolumeId()+ "]");
                                try {
                                    VolumeInfo volume = volFactory.getVolume(snapshot.get(0).getVolumeId());
                                    DataStore dataStore = _dataStoreMgr.getDataStore(volume.getPoolId(), DataStoreRole.Primary);
                                    SnapshotInfo snapshotInfo = snapshotFactory.getSnapshot(snapshot.get(0).getId(), dataStore);
                                    boolean retCall = _snapService.flattenVolumeAsync(snapshotInfo, dataStore);
                                    if (retCall) {
                                        logger.info("Success to flatten command [VM snapshot name : " + snapshotInfo.getVmSnapshotName() + "]");
                                        SnapshotVO snap = _snapshotDao.findByIdIncludingRemoved(snapshot.get(0).getId());
                                        snap.setCloneType("full-flattened");
                                        _snapshotDao.update(snap.getId(), snap);
                                    }
                                } catch (Exception e) {
                                    logger.warn("Unable to flatten " + snapshot.get(0).getId(), e);
                                }
                            }
                        }
                    } catch (Exception e) {
                        logger.error("Caught the following Exception", e);
                    } finally {
                        scanLock.unlock();
                    }
                }
            } finally {
                scanLock.releaseRef();
            }
        }
    }

    private class FlattenProgressTask extends ManagedContextRunnable {
        public FlattenProgressTask() {
        }

        @Override
        protected void runInContext() {
            GlobalLock scanLock = GlobalLock.getInternLock("FlattenFullCloneImage");
            try {
                if (scanLock.lock(ACQUIRE_GLOBAL_LOCK_TIMEOUT_FOR_COOPERATION)) {
                    try {
                        checkOneRunningSharedMountPointFastCloneVolume();
                    } catch (Exception e) {
                        logger.error("Caught the following Exception while checking SharedMountPoint clone flatten progress", e);
                    } finally {
                        scanLock.unlock();
                    }
                }
            } finally {
                scanLock.releaseRef();
            }
        }
    }

    private class ExpungeTask extends ManagedContextRunnable {
        public ExpungeTask() {
        }

        @Override
        protected void runInContext() {
            GlobalLock scanLock = GlobalLock.getInternLock("UserVMExpunge");
            try {
                if (scanLock.lock(ACQUIRE_GLOBAL_LOCK_TIMEOUT_FOR_COOPERATION)) {
                    try {
                        List<UserVmVO> vms = _vmDao.findDestroyedVms(new Date(System.currentTimeMillis() - ((long)_expungeDelay << 10)));
                        if (logger.isInfoEnabled()) {
                            if (vms.size() == 0) {
                                logger.trace("Found " + vms.size() + " Instances to expunge.");
                            } else {
                                logger.info("Found " + vms.size() + " Instances to expunge.");
                            }
                        }
                        for (UserVmVO vm : vms) {
                            try {
                                expungeVm(vm.getId());
                            } catch (Exception e) {
                                logger.warn("Unable to expunge " + vm, e);
                            }
                        }
                    } catch (Exception e) {
                        logger.error("Caught the following Exception", e);
                    } finally {
                        scanLock.unlock();
                    }
                }
            } finally {
                scanLock.releaseRef();
            }
        }
    }

    protected void verifyVmLimits(UserVmVO vmInstance, Map<String, String> details) {
        Account owner = _accountDao.findById(vmInstance.getAccountId());
        if (owner == null) {
            throw new InvalidParameterValueException("The owner of " + vmInstance + " does not exist: " + vmInstance.getAccountId());
        }

        ServiceOfferingVO currentServiceOffering = serviceOfferingDao.findByIdIncludingRemoved(vmInstance.getId(), vmInstance.getServiceOfferingId());
        ServiceOfferingVO svcOffering = serviceOfferingDao.findById(vmInstance.getServiceOfferingId());
        if (!currentServiceOffering.isDynamic() && MapUtils.isNotEmpty(details)) {
            Map<String, String> existingDetails = vmInstanceDetailsDao.listDetailsKeyPairs(vmInstance.getId());
            Map<String, String> unchangedResources = new HashMap<>();
            for (String key : Arrays.asList(VmDetailConstants.CPU_NUMBER, VmDetailConstants.MEMORY, VmDetailConstants.CPU_SPEED)) {
                if (existingDetails != null && existingDetails.containsKey(key) && details.containsKey(key)
                        && Objects.equals(existingDetails.get(key), details.get(key))) {
                    unchangedResources.put(key, details.get(key));
                }
            }
            // Settings forms replace the whole map, including stale template resource values.
            normalizeVmResourceDetails(unchangedResources, currentServiceOffering);
            details.putAll(unchangedResources);
        }
        long currentCpu = getLongValue(currentServiceOffering.getCpu());
        long currentMemory = getLongValue(currentServiceOffering.getRamSize());
        long currentCpuSpeed = getLongValue(currentServiceOffering.getSpeed());
        long newCpu = getUpdatedVmResourceDetail(details, VmDetailConstants.CPU_NUMBER, currentCpu);
        long newMemory = getUpdatedVmResourceDetail(details, VmDetailConstants.MEMORY, currentMemory);
        long newCpuSpeed = getUpdatedVmResourceDetail(details, VmDetailConstants.CPU_SPEED, currentCpuSpeed);
        boolean cpuChanged = details != null && details.containsKey(VmDetailConstants.CPU_NUMBER) && newCpu != currentCpu;
        boolean memoryChanged = details != null && details.containsKey(VmDetailConstants.MEMORY) && newMemory != currentMemory;
        boolean cpuSpeedChanged = details != null && details.containsKey(VmDetailConstants.CPU_SPEED) && newCpuSpeed != currentCpuSpeed;
        if (!cpuChanged && !memoryChanged && !cpuSpeedChanged) {
            return;
        }
        boolean isDynamic = currentServiceOffering.isDynamic();
        if (isDynamic) {
            Map<String, String> customParameters = new HashMap<>();
            customParameters.put(VmDetailConstants.CPU_NUMBER, String.valueOf(newCpu));
            customParameters.put(VmDetailConstants.MEMORY, String.valueOf(newMemory));
            if (svcOffering.getSpeed() == null || cpuSpeedChanged) {
                customParameters.put(VmDetailConstants.CPU_SPEED, String.valueOf(newCpuSpeed));
            }
            validateCustomParameters(svcOffering, customParameters);
        } else {
            throw new InvalidParameterValueException("CPU number, Memory and CPU speed cannot be updated for a non-dynamic offering");
        }
        if (VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
            return;
        }
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());
        Long currentGpu = currentServiceOffering.getGpuCount() != null ? Long.valueOf(currentServiceOffering.getGpuCount()) : 0L;
        Long newGpu = svcOffering.getGpuCount() != null ? Long.valueOf(svcOffering.getGpuCount()) : 0L;
        List<Reserver> reservations = new ArrayList<>();
        try {
            _resourceLimitMgr.checkVmResourceLimitsForServiceOfferingChange(owner, vmInstance.isDisplay(), currentCpu, newCpu,
                    currentMemory, newMemory, currentServiceOffering, svcOffering, template, reservations);
            adjustVmLimits(owner, vmInstance, svcOffering, template, newCpu, currentCpu, newMemory, currentMemory, newGpu, currentGpu);
        } catch (ResourceAllocationException e) {
            logger.error(String.format("Failed to updated VM due to: %s", e.getLocalizedMessage()));
            throw new InvalidParameterValueException(e.getLocalizedMessage());
        } finally {
            ReservationHelper.closeAll(reservations);
        }
    }

    protected void normalizeVmResourceDetails(Map<String, String> details, ServiceOffering offering) {
        if (MapUtils.isEmpty(details)) { return; }
        normalizeVmResourceDetail(details, VmDetailConstants.CPU_NUMBER, offering.getCpu());
        normalizeVmResourceDetail(details, VmDetailConstants.MEMORY, offering.getRamSize());
        normalizeVmResourceDetail(details, VmDetailConstants.CPU_SPEED, offering.getSpeed());
    }

    private void normalizeVmResourceDetail(Map<String, String> details, String key, Integer value) {
        if (details.containsKey(key) && value != null) {
            details.put(key, String.valueOf(value));
        }
    }

    private long getUpdatedVmResourceDetail(Map<String, String> details, String detailName, long currentValue) {
        if (details == null || !details.containsKey(detailName)) {
            return currentValue;
        }
        return NumberUtils.toLong(details.get(detailName), currentValue);
    }

    private long getLongValue(Integer value) {
        return value != null ? value.longValue() : 0L;
    }

    private void adjustVmLimits(Account owner, UserVmVO vmInstance, ServiceOfferingVO svcOffering,
            VMTemplateVO template, Long newCpu, Long currentCpu, Long newMemory, Long currentMemory,
            Long newGpu, Long currentGpu
    ) {
        if (newCpu > currentCpu) {
            _resourceLimitMgr.incrementVmCpuResourceCount(owner.getAccountId(), vmInstance.isDisplay(), svcOffering, template, newCpu - currentCpu);
        } else if (newCpu > 0 && currentCpu > newCpu){
            _resourceLimitMgr.decrementVmCpuResourceCount(owner.getAccountId(), vmInstance.isDisplay(), svcOffering, template, currentCpu - newCpu);
        }
        if (newMemory > currentMemory) {
            _resourceLimitMgr.incrementVmMemoryResourceCount(owner.getAccountId(), vmInstance.isDisplay(), svcOffering, template, newMemory - currentMemory);
        } else if (newMemory > 0 && currentMemory > newMemory){
            _resourceLimitMgr.decrementVmMemoryResourceCount(owner.getAccountId(), vmInstance.isDisplay(), svcOffering, template, currentMemory - newMemory);
        }
        if (newGpu > currentGpu) {
            _resourceLimitMgr.incrementVmGpuResourceCount(owner.getAccountId(), vmInstance.isDisplay(), svcOffering, template, newGpu - currentGpu);
        } else if (newGpu > 0 && currentGpu > newGpu){
            _resourceLimitMgr.decrementVmGpuResourceCount(owner.getAccountId(), vmInstance.isDisplay(), svcOffering, template, currentGpu - newGpu);
        }
    }

    protected void updateVmExtraConfig(UserVmVO userVm, String extraConfig, boolean cleanupExtraConfig) {
        if (cleanupExtraConfig) {
            logger.info("Cleaning up extraconfig from user vm: {}", userVm.getUuid());
            vmInstanceDetailsDao.removeDetailsWithPrefix(userVm.getId(), ApiConstants.EXTRA_CONFIG);
            return;
        }
        if (StringUtils.isNotBlank(extraConfig)) {
            if (EnableAdditionalVmConfig.valueIn(userVm.getAccountId())) {
                logger.info("Adding extra configuration to user vm: {}", userVm.getUuid());
                addExtraConfig(userVm, extraConfig);
            } else {
                throw new InvalidParameterValueException("attempted setting extraconfig but enable.additional.vm.configuration is disabled");
            }
        }
    }

    @Override
    @ActionEvent(eventType = EVENT_VM_UPDATE, eventDescription = "updating Vm")
    public UserVm updateVirtualMachine(UpdateVMCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException {
        validateInputsAndPermissionForUpdateVirtualMachineCommand(cmd);
        cmd.validateGroupUpdateParameters();
        if (cmd.hasGroupUpdate()) {
            vmInstanceGroupAssignment.validate(cmd.getId(), cmd.getGroupId(), cmd.getGroup(), cmd.isClearGroup());
        }
        if (cmd.isGroupOnlyUpdate()) {
            UserVmVO vm = _vmDao.findById(cmd.getId());
            if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType()) || vm.getState() == State.Error || vm.getState() == State.Expunging) {
                throw new InvalidParameterValueException("The VM is not available for instance group assignment.");
            }
            vmInstanceGroupAssignment.apply(cmd.getId(), cmd.getGroupId(), cmd.getGroup(), cmd.isClearGroup());
            return _vmDao.findById(cmd.getId());
        }

        String displayName = cmd.getDisplayName();
        Boolean ha = cmd.getHaEnable();
        Boolean isDisplayVm = cmd.getDisplayVm();
        Long id = cmd.getId();
        Long osTypeId = cmd.getOsTypeId();
        Boolean isDynamicallyScalable = cmd.isDynamicallyScalable();
        String hostName = cmd.getHostName();
        Map<String,String> details = cmd.getDetails();
        if (details != null
                && details.keySet().stream()
                        .anyMatch(key -> (key.startsWith("migration.disk.controller.")||key.startsWith("migration.guest.config."))))
            throw new InvalidParameterValueException(
                    "Migration controller policy is immutable; create a new migration");
        if (cmd.isCleanupDetails()
                && vmInstanceDetailsDao.listDetailsKeyPairs(cmd.getId()).keySet().stream()
                        .anyMatch(key -> (key.startsWith("migration.disk.controller.")||key.startsWith("migration.guest.config."))))
            throw new InvalidParameterValueException(
                    "Migration controller evidence cannot be removed");
        List<Long> securityGroupIdList = getSecurityGroupIdList(cmd);
        boolean cleanupDetails = cmd.isCleanupDetails();
        String extraConfig = cmd.getExtraConfig();
        boolean cleanupExtraConfig = cmd.isCleanupExtraConfig();

        UserVmVO vmInstance = _vmDao.findById(cmd.getId());
        VMTemplateVO template = _templateDao.findById(vmInstance.getTemplateId());

        UserVmVO userVm = _vmDao.findById(cmd.getId());
        if (userVm != null && UserVmManager.SHAREDFSVM.equals(userVm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }

        String userData = cmd.getUserData();
        Long userDataId = cmd.getUserdataId();
        String userDataDetails = null;
        if (MapUtils.isNotEmpty(cmd.getUserdataDetails())) {
            userDataDetails = cmd.getUserdataDetails().toString();
        }
        userData = finalizeUserData(userData, userDataId, template);
        userData = userDataManager.validateUserData(userData, cmd.getHttpMethod());

        long accountId = vmInstance.getAccountId();

        if (isDisplayVm != null && isDisplayVm != vmInstance.isDisplay()) {
            updateDisplayVmFlag(isDisplayVm, id, vmInstance);
        }
        final Account caller = CallContext.current().getCallingAccount();
        final List<String> userDenyListedSettings = Stream.of(QueryService.UserVMDeniedDetails.value().split(","))
                .map(item -> (item).trim())
                .collect(Collectors.toList());
        userDenyListedSettings.addAll(QueryService.RootAdminOnlyVmSettings);
        if (template != null && template.getExtensionId() != null) {
            userDenyListedSettings.addAll(extensionHelper.getExtensionReservedResourceDetails(
                    template.getExtensionId()));
        }

        final List<String> userReadOnlySettings = Stream.of(QueryService.UserVMReadOnlyDetails.value().split(","))
                .map(item -> (item).trim())
                .collect(Collectors.toList());
        List<VMInstanceDetailVO> existingDetails = vmInstanceDetailsDao.listDetails(id);
        if (HypervisorType.KVM.equals(vmInstance.getHypervisorType())) {
            Map<String, String> tpmDetails = new HashMap<>();
            for (VMInstanceDetailVO detail : existingDetails) {
                tpmDetails.put(detail.getName(), detail.getValue());
            }
            KvmTpmConfig.validateUpdate(tpmDetails, details, cleanupDetails);
        }
        if (cleanupDetails){
            if (existingDetails.stream().anyMatch(detail -> detail != null && isVmComputeDetail(detail.getName()))) {
                try (var ft = ftctlLifecyclePolicy.enterVmOperation(id, "remove the compute configuration of")) {
                    removeVmDetailsOnRequest(id, template, caller, existingDetails, userDenyListedSettings, userReadOnlySettings);
                }
            } else {
                removeVmDetailsOnRequest(id, template, caller, existingDetails, userDenyListedSettings, userReadOnlySettings);
            }
        } else {
            if (MapUtils.isNotEmpty(details)) {
                // error out if lease related keys are passed in details
                if (details.containsKey(VmDetailConstants.INSTANCE_LEASE_EXECUTION)
                        || details.containsKey(VmDetailConstants.INSTANCE_LEASE_EXPIRY_DATE)
                        || details.containsKey(VmDetailConstants.INSTANCE_LEASE_EXPIRY_ACTION)) {
                    throw new InvalidParameterValueException("lease parameters should not be included in details as key");
                }

                if (details.containsKey("extraconfig")) {
                    throw new InvalidParameterValueException("'extraconfig' should not be included in details as key");
                }

                if (template != null && template.isDeployAsIs()) {
                    final List<String> vmwareAllowedDetailsFromOva = VmwareAdditionalDetailsFromOvaEnabled.valueIn(vmInstance.getDataCenterId()) ?
                            Stream.of(VmwareAllowedAdditionalDetailsFromOva.valueIn(vmInstance.getDataCenterId()).split(","))
                            .map(String::trim)
                            .collect(Collectors.toList()) : List.of();
                    for (String detailKey : details.keySet()) {
                        if (vmwareAllowedDetailsFromOva.contains(detailKey)) {
                            continue;
                        }
                        VMInstanceDetailVO detailVO = existingDetails.stream().filter(d -> Objects.equals(d.getName(), detailKey)).findFirst().orElse(null);
                        if (detailVO != null && ObjectUtils.allNotNull(detailVO.getValue(), details.get(detailKey)) && detailVO.getValue().equals(details.get(detailKey))) {
                            continue;
                        }
                        throw new InvalidParameterValueException("Detail settings are read from OVA, it cannot be changed by API call.");
                    }
                }

                details.entrySet().removeIf(detail -> isExtraConfig(detail.getKey()));

                // video.hardware와 video.ram을 개별적으로 처리 (자동 연동 제거)

                if (caller != null && caller.getType() != Account.Type.ADMIN) {
                    // Ensure denied or read-only detail is not passed by non-root-admin user
                    for (final String detailName : details.keySet()) {
                        if (userDenyListedSettings.contains(detailName)) {
                            throw new InvalidParameterValueException("You're not allowed to add or edit the restricted setting: " + detailName);
                        }
                        if (userReadOnlySettings.contains(detailName)) {
                            throw new InvalidParameterValueException("You're not allowed to add or edit the read-only setting: " + detailName);
                        }
                        if (existingDetails.stream().anyMatch(d -> Objects.equals(d.getName(), detailName) && !d.isDisplay())){
                            throw new InvalidParameterValueException("You're not allowed to add or edit the non-displayable setting: " + detailName);
                        }
                    }
                    // Add any existing user denied or read-only details. We do it here because admins would already provide these (or can delete them).
                    for (final VMInstanceDetailVO detail : existingDetails) {
                        if (userDenyListedSettings.contains(detail.getName()) || userReadOnlySettings.contains(detail.getName())) {
                            details.put(detail.getName(), detail.getValue());
                        }
                    }
                }

                // ensure details marked as non-displayable are maintained, regardless of admin or not
                for (final VMInstanceDetailVO existingDetail : existingDetails) {
                    if (!existingDetail.isDisplay()
                            || isExtraConfig(existingDetail.getName())
                            || (existingDetail.getName().startsWith("migration.disk.controller.")||existingDetail.getName().startsWith("migration.guest.config."))) {
                        details.put(existingDetail.getName(), existingDetail.getValue());
                    }
                }

                Map<String, String> proposedDetails = details;
                if (proposedDetails.entrySet().stream().anyMatch(entry -> isVmComputeDetail(entry.getKey())
                        && existingDetails.stream().noneMatch(detail -> Objects.equals(detail.getName(), entry.getKey())
                                && Objects.equals(detail.getValue(), entry.getValue())))
                        || existingDetails.stream().anyMatch(detail -> detail != null && isVmComputeDetail(detail.getName())
                                && !proposedDetails.containsKey(detail.getName()))) {
                    try (var ft = ftctlLifecyclePolicy.enterVmOperation(id, "change the compute configuration of")) {
                        saveVmDetails(vmInstance, details);
                    }
                } else {
                    saveVmDetails(vmInstance, details);
                }
            }
        }
        updateVmExtraConfig(userVm, extraConfig, cleanupExtraConfig);

        if (VMLeaseManager.InstanceLeaseEnabled.value() && cmd.getLeaseDuration() != null) {
            applyLeaseOnUpdateInstance(vmInstance, cmd.getLeaseDuration(), cmd.getLeaseExpiryAction());
        }

        UserVm result = updateVirtualMachine(id, displayName, null, ha, isDisplayVm,
                cmd.getDeleteProtection(), osTypeId, userData,
                userDataId, userDataDetails, isDynamicallyScalable, cmd.getHttpMethod(),
                cmd.getCustomId(), hostName, cmd.getInstanceName(), securityGroupIdList,
                cmd.getDhcpOptionsMap());
        if (cmd.hasGroupUpdate()) {
            vmInstanceGroupAssignment.apply(id, cmd.getGroupId(), cmd.getGroup(), cmd.isClearGroup());
        }
        return result;
    }

    private static boolean isVmComputeDetail(String name) {
        return VmDetailConstants.CPU_NUMBER.equals(name) || VmDetailConstants.CPU_SPEED.equals(name)
                || VmDetailConstants.MEMORY.equals(name);
    }

    private void saveVmDetails(UserVmVO vmInstance, Map<String, String> details) {
        verifyVmLimits(vmInstance, details);
        vmInstance.setDetails(details);
        _vmDao.saveDetails(vmInstance);
    }

    private void removeVmDetailsOnRequest(long id, VMTemplateVO template, Account caller, List<VMInstanceDetailVO> existingDetails,
            List<String> userDenyListedSettings, List<String> userReadOnlySettings) {
        if (template != null && template.isDeployAsIs()) {
            throw new InvalidParameterValueException("Detail settings are read from OVA, it cannot be cleaned up by API call.");
        }
        if (caller != null && caller.getType() == Account.Type.ADMIN) {
            for (final VMInstanceDetailVO detail : existingDetails) {
                if (detail != null && detail.isDisplay() && !isExtraConfig(detail.getName())) {
                    vmInstanceDetailsDao.removeDetail(id, detail.getName());
                }
            }
        } else {
            for (final VMInstanceDetailVO detail : existingDetails) {
                if (detail != null && !userDenyListedSettings.contains(detail.getName())
                        && !userReadOnlySettings.contains(detail.getName()) && detail.isDisplay()
                        && !isExtraConfig(detail.getName())) {
                    vmInstanceDetailsDao.removeDetail(id, detail.getName());
                }
            }
        }
    }

    private boolean isExtraConfig(String detailName) {
        return false;
    }

    protected void updateDisplayVmFlag(Boolean isDisplayVm, Long id, UserVmVO vmInstance) {
        vmInstance.setDisplayVm(isDisplayVm);

        // Resource limit changes
        ServiceOffering offering = serviceOfferingDao.findByIdIncludingRemoved(vmInstance.getId(), vmInstance.getServiceOfferingId());
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vmInstance.getTemplateId());
        if (isDisplayVm) {
            resourceCountIncrement(vmInstance.getAccountId(), true, offering, template, null);
        } else {
            resourceCountDecrement(vmInstance.getAccountId(), true, offering, template, null);
        }

        // Usage
        saveUsageEvent(vmInstance);

        // take care of the root volume as well.
        List<VolumeVO> rootVols = _volsDao.findByInstanceAndType(id, Volume.Type.ROOT);
        if (!rootVols.isEmpty()) {
            _volumeService.updateDisplay(rootVols.get(0), isDisplayVm);
        }

        // take care of the data volumes as well.
        List<VolumeVO> dataVols = _volsDao.findByInstanceAndType(id, Volume.Type.DATADISK);
        for (Volume dataVol : dataVols) {
            _volumeService.updateDisplay(dataVol, isDisplayVm);
        }
    }

    protected void validateInputsAndPermissionForUpdateVirtualMachineCommand(UpdateVMCmd cmd) {
        UserVmVO vmInstance = _vmDao.findById(cmd.getId());
        if (vmInstance == null) {
            throw new InvalidParameterValueException("unable to find virtual machine with id: " + cmd.getId());
        }
        validateGuestOsIdForUpdateVirtualMachineCommand(cmd);
        Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, vmInstance);
    }

    protected void validateGuestOsIdForUpdateVirtualMachineCommand(UpdateVMCmd cmd) {
        Long osTypeId = cmd.getOsTypeId();
        if (osTypeId != null) {
            GuestOSVO guestOS = _guestOSDao.findById(osTypeId);
            if (guestOS == null) {
                throw new InvalidParameterValueException("Please specify a valid guest OS ID.");
            }
        }
    }

    private void saveUsageEvent(UserVmVO vm) {

        // If vm not destroyed
        if( vm.getState() != State.Destroyed && vm.getState() != State.Expunging && vm.getState() != State.Error){

            if(vm.isDisplayVm()){
                //1. Allocated VM Usage Event
                generateUsageEvent(vm, true, EventTypes.EVENT_VM_CREATE);

                if(vm.getState() == State.Running || vm.getState() == State.Stopping){
                    //2. Running VM Usage Event
                    generateUsageEvent(vm, true, EventTypes.EVENT_VM_START);

                    // 3. Network offering usage
                    generateNetworkUsageForVm(vm, true, EventTypes.EVENT_NETWORK_OFFERING_ASSIGN);
                }

            }else {
                //1. Allocated VM Usage Event
                generateUsageEvent(vm, true, EventTypes.EVENT_VM_DESTROY);

                if(vm.getState() == State.Running || vm.getState() == State.Stopping){
                    //2. Running VM Usage Event
                    generateUsageEvent(vm, true, EventTypes.EVENT_VM_STOP);

                    // 3. Network offering usage
                    generateNetworkUsageForVm(vm, true, EventTypes.EVENT_NETWORK_OFFERING_REMOVE);
                }
            }
        }

    }

    private void generateNetworkUsageForVm(VirtualMachine vm, boolean isDisplay, String eventType){

        List<NicVO> nics = _nicDao.listByVmId(vm.getId());
        for (NicVO nic : nics) {
            NetworkVO network = _networkDao.findById(nic.getNetworkId());
            long isDefault = (nic.isDefaultNic()) ? 1 : 0;
            UsageEventUtils.publishUsageEvent(eventType, vm.getAccountId(), vm.getDataCenterId(), vm.getId(),
                    Long.toString(nic.getId()), network.getNetworkOfferingId(), null, isDefault, vm.getClass().getName(), vm.getUuid(), isDisplay);
        }

    }

    @Override
    public UserVm updateVirtualMachine(long id, String displayName, String group, Boolean ha,
                                       Boolean isDisplayVmEnabled, Boolean deleteProtection,
                                       Long osTypeId, String userData, Long userDataId,
                                       String userDataDetails, Boolean isDynamicallyScalable,
                                       HTTPMethod httpMethod, String customId, String hostName,
                                       String instanceName, List<Long> securityGroupIdList,
                                       Map<String, Map<Integer, String>> extraDhcpOptionsMap
    ) throws ResourceUnavailableException, InsufficientCapacityException {
        if (Boolean.TRUE.equals(ha) || instanceName != null) {
            checkVbmcOperationAllowed(id);
        }
        UserVmVO vm = _vmDao.findById(id);
        if (vm == null) {
            throw new CloudRuntimeException("Unable to find virtual machine with id " + id);
        }

        if(instanceName != null){
            VMInstanceVO vmInstance = _vmInstanceDao.findVMByInstanceName(instanceName);
            if(vmInstance != null && vmInstance.getId() != id){
                throw new CloudRuntimeException("Instance name : " + instanceName + " is not unique");
            }
        }

        if (vm.getState() == State.Error || vm.getState() == State.Expunging) {
            logger.error("vm {} is not in the correct state. current state: {}", vm, vm.getState());
            throw new InvalidParameterValueException(String.format("Vm %s is not in the right state", vm));
        }

        if (displayName == null) {
            displayName = vm.getDisplayName();
        }

        if (ha == null) {
            ha = vm.isHaEnabled();
        }

        ServiceOffering offering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
        if (!offering.isOfferHA() && ha) {
            throw new InvalidParameterValueException("Can't enable ha for the vm as it's created from the Service offering having HA disabled");
        }

        if (isDisplayVmEnabled == null) {
            isDisplayVmEnabled = vm.isDisplayVm();
        }

        if (deleteProtection == null) {
            deleteProtection = vm.isDeleteProtection();
        }

        boolean updateUserdata = false;
        if (userData != null) {
            // check and replace newlines
            userData = userData.replace("\\n", "");
            userData = userDataManager.validateUserData(userData, httpMethod);
            // update userData on domain router.
            updateUserdata = true;
        } else {
            userData = vm.getUserData();
        }

        if (userDataId == null) {
            userDataId = vm.getUserDataId();
        }

        if (userDataDetails == null) {
            userDataDetails = vm.getUserDataDetails();
        }

        if (osTypeId == null) {
            osTypeId = vm.getGuestOSId();
        }

        if (isDynamicallyScalable == null) {
            isDynamicallyScalable = vm.isDynamicallyScalable();
        } else {
            if (isDynamicallyScalable == true) {
                VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
                if (!template.isDynamicallyScalable()) {
                    throw new InvalidParameterValueException("Dynamic Scaling cannot be enabled for the Instance since its Template does not have dynamic scaling enabled");
                }
                if (!offering.isDynamicScalingEnabled()) {
                    throw new InvalidParameterValueException("Dynamic Scaling cannot be enabled for the Instance since its service offering does not have dynamic scaling enabled");
                }
                if (!UserVmManager.EnableDynamicallyScaleVm.valueIn(vm.getDataCenterId())) {
                    logger.debug("Dynamic Scaling cannot be enabled for the VM {} since the global setting enable.dynamic.scale.vm is set to false", vm);
                    throw new InvalidParameterValueException("Dynamic Scaling cannot be enabled for the VM since corresponding global setting is set to false");
                }
            }
        }

        List<? extends Nic> nics = _nicDao.listByVmId(vm.getId());
        if (hostName != null) {
            // Check is hostName is RFC compliant
            checkNameForRFCCompliance(hostName);

            if (vm.getHostName().equals(hostName)) {
                logger.debug("Vm " + vm + " is already set with the hostName specified: " + hostName);
                hostName = null;
            }

            // Verify that vm's hostName is unique

            List<NetworkVO> vmNtwks = new ArrayList<NetworkVO>(nics.size());
            for (Nic nic : nics) {
                vmNtwks.add(_networkDao.findById(nic.getNetworkId()));
            }
            checkIfHostNameUniqueInNtwkDomain(hostName, vmNtwks);
        }

        List<NetworkVO> networks = nics.stream()
                .map(nic -> _networkDao.findById(nic.getNetworkId()))
                .collect(Collectors.toList());

        verifyExtraDhcpOptionsNetwork(extraDhcpOptionsMap, networks);
        for (Nic nic : nics) {
            _networkMgr.saveExtraDhcpOptions(networks.stream()
                    .filter(network -> network.getId() == nic.getNetworkId())
                    .findFirst()
                    .get()
                    .getUuid(), nic.getId(), extraDhcpOptionsMap);
        }

        checkAndUpdateSecurityGroupForVM(securityGroupIdList, vm, networks);

        _vmDao.updateVM(id, displayName, ha, osTypeId, userData, userDataId,
                userDataDetails, isDisplayVmEnabled, isDynamicallyScalable,
                deleteProtection, customId, hostName, instanceName);

        if (updateUserdata) {
            updateUserData(vm);
        }

        if (State.Running == vm.getState()) {
            publishVmHostNameUpdateMessageBus(vm.getId(), vm.getHostName(), hostName);
            updateDns(vm, hostName);
        }

        if (group != null) {
            addInstanceToGroup(id, group);
        }
        return _vmDao.findById(id);
    }

    private void checkAndUpdateSecurityGroupForVM(List<Long> securityGroupIdList, UserVmVO vm, List<NetworkVO> networks) {
        boolean isVMware = (vm.getHypervisorType() == HypervisorType.VMware);

        if (securityGroupIdList != null && isVMware) {
            throw new InvalidParameterValueException("Security group feature is not supported for VMware hypervisor");
        } else if (securityGroupIdList != null) {
            DataCenterVO zone = _dcDao.findById(vm.getDataCenterId());
            List<Long> networkIds = new ArrayList<>();
            try {
                if (zone.getNetworkType() == NetworkType.Basic) {
                    // Get default guest network in Basic zone
                    Network defaultNetwork = _networkModel.getExclusiveGuestNetwork(zone.getId());
                    networkIds.add(defaultNetwork.getId());
                } else {
                    networkIds = networks.stream().map(Network::getId).collect(Collectors.toList());
                }
            } catch (InvalidParameterValueException e) {
                if(logger.isDebugEnabled()) {
                    logger.debug(e.getMessage(),e);
                }
            }

            if (_networkModel.checkSecurityGroupSupportForNetwork(
                            _accountMgr.getActiveAccountById(vm.getAccountId()),
                            zone, networkIds, securityGroupIdList)
            ) {
                updateSecurityGroup(vm, securityGroupIdList);
            }
        }
    }

    private void updateSecurityGroup(UserVmVO vm, List<Long> securityGroupIdList) {
        if (vm.getState() == State.Stopped) {
            // Remove instance from security groups
            _securityGroupMgr.removeInstanceFromGroups(vm);
            // Add instance in provided groups
            _securityGroupMgr.addInstanceToGroups(vm, securityGroupIdList);
        } else {
            throw new InvalidParameterValueException(String.format("VM %s must be stopped prior to update security groups", vm.getUuid()));
        }
    }

    protected void updateUserData(UserVm vm) throws ResourceUnavailableException, InsufficientCapacityException {
        boolean result = updateUserDataInternal(vm);
        if (result) {
            logger.debug("User data successfully updated for vm id:  {}", vm);
        } else {
            throw new CloudRuntimeException("Failed to reset userdata for the virtual machine ");
        }
    }

    private void updateDns(UserVmVO vm, String hostName) throws ResourceUnavailableException, InsufficientCapacityException {
        if (!StringUtils.isEmpty(hostName)) {
            vm.setHostName(hostName);
            try {
                List<NicVO> nicVOs = _nicDao.listByVmId(vm.getId());
                for (NicVO nic : nicVOs) {
                    List<DomainRouterVO> routers = _routerDao.findByNetwork(nic.getNetworkId());
                    for (DomainRouterVO router : routers) {
                        if (router.getState() != State.Running) {
                            logger.warn("Unable to update DNS for VM {}, as virtual router: {} is not in the right state: {} ", vm, router, router.getState());
                            continue;
                        }
                        Commands commands = new Commands(Command.OnError.Stop);
                        commandSetupHelper.createDhcpEntryCommand(router, vm, nic, false, commands);
                        if (!nwHelper.sendCommandsToRouter(router, commands)) {
                            throw new CloudRuntimeException(String.format("Unable to send commands to virtual router: %s", router.getHostId()));
                        }
                        Answer answer = commands.getAnswer("dhcp");
                        if (answer == null || !answer.getResult()) {
                            throw new CloudRuntimeException("Failed to update hostname");
                        }
                        updateUserData(vm);
                    }
                }
            } catch (CloudRuntimeException e) {
                throw new CloudRuntimeException(String.format("Failed to update hostname of VM %s to %s", vm.getInstanceName(), vm.getHostName()));
            }
        }
    }

    private boolean updateUserDataInternal(UserVm vm) throws ResourceUnavailableException, InsufficientCapacityException {
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());

        List<? extends Nic> nics = _nicDao.listByVmId(vm.getId());
        if (nics == null || nics.isEmpty()) {
            logger.error("unable to find any nics for vm {}", vm);
            return false;
        }

        boolean userDataApplied = false;
        for (Nic nic : nics) {
            userDataApplied |= applyUserData(template.getHypervisorType(), vm, nic);
        }
        return userDataApplied;
    }

    protected boolean applyUserData(HypervisorType hyperVisorType, UserVm vm, Nic nic) throws ResourceUnavailableException, InsufficientCapacityException {
        return applyUserData(hyperVisorType, vm, nic, false);
    }

    protected boolean applyUserData(HypervisorType hyperVisorType, UserVm vm, Nic nic, boolean resetCandidate) throws ResourceUnavailableException, InsufficientCapacityException {
        Network network = _networkDao.findById(nic.getNetworkId());
        NicProfile nicProfile = new NicProfile(nic, network, null, null, null, _networkModel.isSecurityGroupSupportedInNetwork(network), _networkModel.getNetworkTag(
                hyperVisorType, network));
        VirtualMachineProfile vmProfile = new VirtualMachineProfileImpl(vm);
        if (resetCandidate) {
            vmProfile.setParameter(com.cloud.network.rules.UserdataToRouterRules.RESET_CANDIDATE, Boolean.TRUE);
        }

        if (_networkModel.areServicesSupportedByNetworkOffering(network.getNetworkOfferingId(), Service.UserData)) {
            UserDataServiceProvider element = _networkModel.getUserDataUpdateProvider(network);
            if (element == null) {
                throw new CloudRuntimeException("Can't find network element for " + Service.UserData.getName() + " provider needed for UserData update");
            }
            boolean result = element.saveUserData(network, nicProfile, vmProfile);
            if (!result) {
                logger.error("Failed to update userdata for vm " + vm + " and nic " + nic);
            } else {
                return true;
            }
        } else {
            logger.debug("Not applying userdata for nic {} in vm {} because it is not supported in network {}", nic, vmProfile, network);
        }
        return false;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_START, eventDescription = "starting Vm", async = true)
    public UserVm startVirtualMachine(StartVMCmd cmd) throws ExecutionException, ConcurrentOperationException, ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        ftctlLifecyclePolicy.checkVmOperation(cmd.getId(), "start");
        Map<VirtualMachineProfile.Param, Object> additonalParams = new HashMap<>();
        if (cmd.getBootIntoSetup() != null) {
            if (logger.isTraceEnabled()) {
                logger.trace(String.format("Adding %s into the param map", VirtualMachineProfile.Param.BootIntoSetup.getName()));
            }
            additonalParams.put(VirtualMachineProfile.Param.BootIntoSetup, cmd.getBootIntoSetup());
        }
        VMInstanceDetailVO uefiDetail = vmInstanceDetailsDao.findDetail(cmd.getId(), ApiConstants.BootType.UEFI.toString());
        if (uefiDetail != null) {
            addVmUefiBootOptionsToParams(additonalParams, uefiDetail.getName(), uefiDetail.getValue());
        }
        if (cmd.getConsiderLastHost() != null) {
            additonalParams.put(VirtualMachineProfile.Param.ConsiderLastHost, cmd.getConsiderLastHost().toString());
        }


        VMInstanceDetailVO tpmDetail = vmInstanceDetailsDao.findDetail(cmd.getId(), ApiConstants.TPM_VERSION);
        if (tpmDetail != null){
            additonalParams.put(VirtualMachineProfile.Param.TpmVersion, tpmDetail.getValue());
        }
        UserVm started = startVirtualMachine(cmd.getId(), cmd.getPodId(), cmd.getClusterId(), cmd.getHostId(), additonalParams, cmd.getDeploymentPlanner()).first();
        recordImportedAllocationStarted(started.getId());
        return started;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_START, eventDescription = "starting Vm", async = true)
    public void startVirtualMachine(UserVm vm, DeploymentPlan plan) throws OperationTimedoutException, ResourceUnavailableException, InsufficientCapacityException {
        _itMgr.advanceStart(vm.getUuid(), null, plan, null);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_START, eventDescription = "restarting VM for HA", async = true)
    public void startVirtualMachineForHA(VirtualMachine vm, Map<VirtualMachineProfile.Param, Object> params,
           DeploymentPlanner planner) throws InsufficientCapacityException, ResourceUnavailableException,
            ConcurrentOperationException, OperationTimedoutException {
        ftctlLifecyclePolicy.checkVmOperation(vm.getId(), "restart");
        _itMgr.advanceStart(vm.getUuid(), params, planner);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_REBOOT, eventDescription = "rebooting Vm", async = true)
    public UserVm rebootVirtualMachine(RebootVMCmd cmd) throws InsufficientCapacityException, ResourceUnavailableException, ResourceAllocationException {
        Account caller = CallContext.current().getCallingAccount();
        Long vmId = cmd.getId();

        // Verify input parameters
        UserVmVO vmInstance = _vmDao.findById(vmId);
        if (vmInstance == null) {
            throw new InvalidParameterValueException("Unable to find a Instance with ID " + vmId);
        }
        checkFastCloneOperationAllowed(vmId, "reboot");

        if (vmInstance.getState() != State.Running) {
            throw new InvalidParameterValueException(String.format("The Instance %s (%s) is not running, unable to reboot it",
                    vmInstance.getUuid(), vmInstance.getDisplayNameOrHostName()));
        }

        _accountMgr.checkAccess(caller, null, true, vmInstance);
        DrVmOperationGuard.check(vmId, Operation.REBOOT);

        autoScaleManager.checkIfVmActionAllowed(vmId);

        checkIfHostOfVMIsInPrepareForMaintenanceState(vmInstance, "Reboot");

        // If the VM is Volatile in nature, on reboot discard the VM's root disk and create a new root disk for it: by calling restoreVM
        long serviceOfferingId = vmInstance.getServiceOfferingId();
        ServiceOfferingVO offering = serviceOfferingDao.findById(vmInstance.getId(), serviceOfferingId);
        if (offering != null && offering.getRemoved() == null) {
            if (offering.isVolatileVm()) {
                return restoreVMInternal(caller, vmInstance);
            }
        } else {
            throw new InvalidParameterValueException("Unable to find service offering: " + serviceOfferingId + " corresponding to the Instance");
        }

        Boolean enterSetup = cmd.getBootIntoSetup();
        if (enterSetup != null && enterSetup && !HypervisorType.VMware.equals(vmInstance.getHypervisorType())) {
            throw new InvalidParameterValueException("Booting into a hardware setup menu is not implemented on " + vmInstance.getHypervisorType());
        }

        UserVm userVm = rebootVirtualMachine(CallContext.current().getCallingUserId(), vmId, enterSetup == null ? false : cmd.getBootIntoSetup(), cmd.isForced());
        if (userVm != null ) {
            // update the vmIdCountMap if the vm is in advanced shared network with out services
            final List<NicVO> nics = _nicDao.listByVmId(vmId);
            for (NicVO nic : nics) {
                Network network = _networkModel.getNetwork(nic.getNetworkId());
                if ((GuestType.L2.equals(network.getGuestType()) || _networkModel.isSharedNetworkWithoutServices(network.getId()))
                        && !isStaticSharedFsPrimaryNic(nic)) {
                    logger.debug("Adding Instance " +vmId +" NIC ID "+ nic.getId() +" into vmIdCountMap as part of Instance " +
                            "reboot for Instance IP fetch ");
                    vmIdCountMap.put(nic.getId(), new VmAndCountDetails(nic.getInstanceId(), VmIpFetchTrialMax.value()));
                }
            }
            return  userVm;
        }
        return  null;
    }

    /**
     *  Encapsulates AllowUserExpungeRecoverVm so we can unit test checkExpungeVmPermission.
     */
    protected boolean getConfigAllowUserExpungeRecoverVm(Long accountId) {
        return AllowUserExpungeRecoverVm.valueIn(accountId);
    }

    protected void checkExpungeVmPermission(Account callingAccount, String apiKey) {
        logger.debug(String.format("Checking if [%s] has permission for expunging VMs.", callingAccount));
        if (!_accountMgr.isAdmin(callingAccount.getId()) && !getConfigAllowUserExpungeRecoverVm(callingAccount.getId())) {
            logger.error(String.format("Parameter [%s] can only be passed by Admin accounts or when the allow.user.expunge.recover.vm key is true.", ApiConstants.EXPUNGE));
            throw new PermissionDeniedException("Account does not have permission for expunging.");
        }
        try {
            _accountMgr.checkApiAccess(callingAccount, BaseCmd.getCommandNameByClass(ExpungeVMCmd.class), apiKey);
        } catch (PermissionDeniedException ex) {
            logger.error(String.format("Role [%s] of [%s] does not have permission for expunging VMs.", callingAccount.getRoleId(), callingAccount));
            throw new PermissionDeniedException("Account does not have permission for expunging.");
        }
    }

    protected void checkDisasterRecoveryIfVmCanBeDestroyed(long vmId) {
        try {
            DisasterRecoveryHelper disasterRecoveryHelper =
                    ComponentContext.getDelegateComponentOfType(DisasterRecoveryHelper.class);
                    disasterRecoveryHelper.checkVmCanBeDestroyed(vmId);
        } catch (NoSuchBeanDefinitionException ignored) {
            logger.debug("No DisasterRecoveryHelper bean found");
        }
    }

    protected void checkDisasterRecoveryIfVmCanBeStarted(long vmId) {
        try {
            DisasterRecoveryHelper disasterRecoveryHelper =
                    ComponentContext.getDelegateComponentOfType(DisasterRecoveryHelper.class);
                    disasterRecoveryHelper.checkVmCanBeStarted(vmId);
        } catch (NoSuchBeanDefinitionException ignored) {
            logger.debug("No DisasterRecoveryHelper bean found");
        }
    }

    protected void checkPluginsIfVmCanBeDestroyed(UserVm vm) {
        try {
            KubernetesServiceHelper kubernetesServiceHelper =
                    ComponentContext.getDelegateComponentOfType(KubernetesServiceHelper.class);
            kubernetesServiceHelper.checkVmCanBeDestroyed(vm);
        } catch (NoSuchBeanDefinitionException ignored) {
            logger.debug("No KubernetesServiceHelper bean found");
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_DESTROY, eventDescription = "destroying Vm", async = true)
    public UserVm destroyVm(DestroyVMCmd cmd, boolean checkExpunge) throws ResourceUnavailableException, ConcurrentOperationException {
        CallContext ctx = CallContext.current();
        long vmId = cmd.getId();
        boolean expunge = cmd.getExpunge();
        boolean forced = cmd.isForced();

        if (checkExpunge && expunge) {
            String jobParamsString = ((AsyncJobVO) cmd.getJob()).getCmdInfo();
            HashMap<String,String> jobParams = GsonHelper.getGson().fromJson(jobParamsString, jobParamsType);
            String apiKey = jobParams.entrySet().stream()
                    .filter(e -> ApiConstants.API_KEY.equalsIgnoreCase(e.getKey()))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
            checkExpungeVmPermission(ctx.getCallingAccount(), apiKey);
        }

        // check if VM exists
        UserVmVO vm = _vmDao.findById(vmId);

        if (vm == null || vm.getRemoved() != null) {
            throw new InvalidParameterValueException("unable to find a virtual machine with id " + vmId);
        }
        _accountMgr.checkAccess(ctx.getCallingAccount(), null, true, vm);
        DrVmOperationGuard.check(vmId, Operation.DESTROY);
        checkFastCloneOperationAllowed(vmId, "destroy");
        if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }

        if (Arrays.asList(State.Destroyed, State.Expunging).contains(vm.getState()) && !expunge) {
            logger.debug("Vm {} is already destroyed", vm);
            return vm;
        }

        validateVmDestroyAllowed(vm, forced);

        if (Boolean.parseBoolean(_configDao.getValue("cloud.dr.service.enabled"))) {
            checkDisasterRecoveryIfVmCanBeDestroyed(vmId);
        }

        // check if there are active volume snapshots tasks
        logger.debug("Checking if there are any ongoing Snapshots on the ROOT volumes associated with Instance {}", vm);
        if (checkStatusOfVolumeSnapshots(vm, Volume.Type.ROOT)) {
            throw new CloudRuntimeException("There is/are unbacked up Snapshot(s) on ROOT volume, Instance destroy is not permitted, please try again later.");
        }
        logger.debug("Found no ongoing Snapshots on volume of type ROOT, for the Instance {}", vm);

        List<VolumeVO> volumesToBeDeleted = getVolumesFromIds(cmd);

        // check if Shared Disk
        checkForSharedVolumes(vmId, volumesToBeDeleted);
        checkForUnattachedVolumes(vmId, volumesToBeDeleted);
        validateVolumes(volumesToBeDeleted);

        final ControlledEntity[] volumesToDelete = volumesToBeDeleted.toArray(new ControlledEntity[0]);
        _accountMgr.checkAccess(ctx.getCallingAccount(), null, true, volumesToDelete);

        if (expunge) {
            backupManager.checkAndRemoveBackupOfferingBeforeExpunge(vm);
        }

        stopVirtualMachine(vmId, VmDestroyForcestop.value());

        // Detach all data disks from VM
        List<VolumeVO> dataVols = _volsDao.findByInstanceAndType(vmId, Volume.Type.DATADISK);
        detachVolumesFromVm(vm, dataVols);

        UserVm destroyedVm = destroyVm(vmId, expunge);
        if (expunge) {
            boolean expunged = false;
            String errorMsg = "";
            try {
                expunged = expunge(vm);
            } catch (RuntimeException e) {
                logger.error("Failed to expunge VM [{}] due to: {}", vm, e.getMessage(), e);
                errorMsg = e.getMessage();
            }
            if (!expunged) {
                transitionExpungingToError(vm.getId());
                throw new CloudRuntimeException("Failed to expunge VM " + vm.getUuid() + (StringUtils.isNotBlank(errorMsg) ? " due to: " + errorMsg : ""));
            }
        }

        autoScaleManager.removeVmFromVmGroup(vmId);

        deleteVolumesFromVm(vm, volumesToBeDeleted, expunge);

        if (getDestroyRootVolumeOnVmDestruction(vm.getDomainId())) {
            VolumeVO rootVolume = _volsDao.getInstanceRootVolume(vm.getId());
            if (rootVolume != null) {
                _volService.destroyVolume(rootVolume.getId());
            } else {
                logger.warn("Tried to destroy ROOT volume for VM [{}], but couldn't retrieve it.", vm);
            }
        }
        publishVmLifecycleMessageBus(destroyedVm, vm.getState(), VirtualMachine.State.Destroyed);
        return destroyedVm;
    }

    private void validateVmDestroyAllowed(UserVmVO vm, boolean forced) {
        if (forced) {
            return;
        }
        if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }
        if (vm.isDeleteProtection()) {
            throw new InvalidParameterValueException(String.format(
                    "Instance [id = %s, name = %s] has delete protection enabled and cannot be deleted.",
                    vm.getUuid(), vm.getName()));
        }

        // check if vm belongs to AutoScale vm group in Disabled state
        autoScaleManager.checkIfVmActionAllowed(vm.getId());

        // check if vm belongs to any plugin resources
        checkPluginsIfVmCanBeDestroyed(vm);
    }

    private List<VolumeVO> getVolumesFromIds(DestroyVMCmd cmd) {
        List<VolumeVO> volumes = new ArrayList<>();
        if (cmd.getVolumeIds() != null) {
            for (Long volId : cmd.getVolumeIds()) {
                VolumeVO vol = _volsDao.findById(volId);

                if (vol == null) {
                    throw new InvalidParameterValueException("Unable to find volume with ID: " + volId);
                }
                volumes.add(vol);
            }
        }
        return volumes;
    }

    @Override
    @DB
    public InstanceGroupVO createVmGroup(CreateVMGroupCmd cmd) {
        Account caller = CallContext.current().getCallingAccount();
        Long domainId = cmd.getDomainId();
        String accountName = cmd.getAccountName();
        String groupName = cmd.getGroupName();
        Long projectId = cmd.getProjectId();

        Account owner = _accountMgr.finalizeOwner(caller, accountName, domainId, projectId);
        long accountId = owner.getId();

        return VmInstanceGroupNames.create(_vmGroupDao, _accountDao, accountId, groupName);
    }

    @Override
    public boolean deleteVmGroup(DeleteVMGroupCmd cmd) {
        Account caller = CallContext.current().getCallingAccount();
        Long groupId = cmd.getId();

        // Verify input parameters
        InstanceGroupVO group = _vmGroupDao.findById(groupId);
        if ((group == null) || (group.getRemoved() != null)) {
            throw new InvalidParameterValueException("unable to find a vm group with id " + groupId);
        }

        _accountMgr.checkAccess(caller, null, true, group);

        return deleteVmGroup(groupId);
    }

    @Override
    public boolean deleteVmGroup(long groupId) {
        return Transaction.execute((TransactionCallback<Boolean>) status -> {
            InstanceGroupVO group = _vmGroupDao.lockRow(groupId, true);
            if (group == null || group.getRemoved() != null) {
                throw new InvalidParameterValueException("Unable to find an active instance group.");
            }
            annotationDao.removeByEntityType(AnnotationService.EntityType.INSTANCE_GROUP.name(), group.getUuid());
            SearchCriteria<InstanceGroupVMMapVO> sc = _groupVMMapDao.createSearchCriteria();
            // A concurrent move must not cause deletion of the VM's new group mapping.
            sc.addAnd("groupId", SearchCriteria.Op.EQ, groupId);
            _groupVMMapDao.expunge(sc);
            if (!_vmGroupDao.remove(groupId)) {
                throw new CloudRuntimeException("Unable to remove the instance group.");
            }
            return true;
        });
    }

    @Override
    @DB
    public boolean addInstanceToGroup(final long userVmId, String groupName) {
        vmInstanceGroupAssignment.apply(userVmId, null, groupName, false);
        return true;
    }

    @Override
    public InstanceGroupVO getGroupForVm(long vmId) {
        // TODO - in future releases vm can be assigned to multiple groups; but
        // currently return just one group per vm
        try {
            List<InstanceGroupVMMapVO> groupsToVmMap = _groupVMMapDao.listByInstanceId(vmId);

            if (groupsToVmMap != null && groupsToVmMap.size() != 0) {
                InstanceGroupVO group = _vmGroupDao.findById(groupsToVmMap.get(0).getGroupId());
                return group;
            } else {
                return null;
            }
        } catch (Exception e) {
            logger.warn("Error trying to get group for a vm: ", e);
            return null;
        }
    }

    @Override
    public void removeInstanceFromInstanceGroup(long vmId) {
        try {
            List<InstanceGroupVMMapVO> groupVmMaps = _groupVMMapDao.listByInstanceId(vmId);
            for (InstanceGroupVMMapVO groupMap : groupVmMaps) {
                SearchCriteria<InstanceGroupVMMapVO> sc = _groupVMMapDao.createSearchCriteria();
                sc.addAnd("instanceId", SearchCriteria.Op.EQ, groupMap.getInstanceId());
                _groupVMMapDao.expunge(sc);
            }
        } catch (Exception e) {
            logger.warn("Error trying to remove vm from group: ", e);
        }
    }

    private boolean validPassword(String password) {
        if (password == null || password.length() == 0) {
            return false;
        }
        for (int i = 0; i < password.length(); i++) {
            if (password.charAt(i) == ' ') {
                return false;
            }
        }
        return true;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CREATE, eventDescription = "deploying Vm", create = true)
    public UserVm createBasicSecurityGroupVirtualMachine(DataCenter zone, ServiceOffering serviceOffering, VirtualMachineTemplate template, List<Long> securityGroupIdList,
                                                         Account owner, String hostName, String displayName, Long diskOfferingId, Long diskSize, List<VmDiskInfo> dataDiskInfoList, String group, HypervisorType hypervisor, HTTPMethod httpmethod,
                                                         String userData, Long userDataId, String userDataDetails, List<String> sshKeyPairs, Map<Long, IpAddresses> requestedIps, IpAddresses defaultIps, Boolean displayVm, String keyboard, List<Long> affinityGroupIdList,
                                                         Map<String, String> customParametes, String customId, Map<String, Map<Integer, String>> dhcpOptionMap,
                                                         Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap, Map<String, String> userVmOVFProperties, boolean dynamicScalingEnabled, Long overrideDiskOfferingId, Long rootDiskKmsKeyId, Volume volume, Snapshot snapshot) throws InsufficientCapacityException, ConcurrentOperationException, ResourceUnavailableException,
    StorageUnavailableException, ResourceAllocationException {

        Account caller = CallContext.current().getCallingAccount();
        List<NetworkVO> networkList = new ArrayList<NetworkVO>();

        // Verify that caller can perform actions in behalf of vm owner
        _accountMgr.checkAccess(caller, null, true, owner);

        // Verify that owner can use the service offering
        _accountMgr.checkAccess(owner, serviceOffering, zone);
        _accountMgr.checkAccess(owner, _diskOfferingDao.findById(diskOfferingId), zone);

        // Get default guest network in Basic zone
        Network defaultNetwork = _networkModel.getExclusiveGuestNetwork(zone.getId());

        if (defaultNetwork == null) {
            throw new InvalidParameterValueException("Unable to find a default network to start a vm");
        } else {
            if (!_itMgr.isBlankInstance(template)) {
                networkList.add(_networkDao.findById(defaultNetwork.getId()));
            }
        }


        boolean isVmWare = (template.getHypervisorType() == HypervisorType.VMware || (hypervisor != null && hypervisor == HypervisorType.VMware));

        securityGroupIdList = validateAndUpdateSecurityGroupsIfNeeded(securityGroupIdList, owner, isVmWare, defaultNetwork, template);

        return createVirtualMachine(zone, serviceOffering, template, hostName, displayName, owner, diskOfferingId, diskSize, dataDiskInfoList, networkList, securityGroupIdList, group, httpmethod,
                userData, userDataId, userDataDetails, sshKeyPairs, hypervisor, caller, requestedIps, defaultIps, displayVm, keyboard, affinityGroupIdList, customParametes, customId, dhcpOptionMap,
                dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, null, overrideDiskOfferingId, rootDiskKmsKeyId, volume, snapshot);
    }

    @Nullable
    private List<Long> validateAndUpdateSecurityGroupsIfNeeded(List<Long> securityGroupIdList, Account owner,
                                                               boolean isVmWare, Network defaultNetwork,
                                                               VirtualMachineTemplate template) {
        if (securityGroupIdList != null && isVmWare) {
            throw new InvalidParameterValueException("Security group feature is not supported for VMware hypervisor");
        } else if (!isVmWare && _networkModel.isSecurityGroupSupportedInNetwork(defaultNetwork) && _networkModel.canAddDefaultSecurityGroup()) {
            //add the default securityGroup only if no security group is specified
            if (CollectionUtils.isEmpty(securityGroupIdList) && !_itMgr.isBlankInstance(template)) {
                if (securityGroupIdList == null) {
                    securityGroupIdList = new ArrayList<Long>();
                }
                SecurityGroup defaultGroup = _securityGroupMgr.getDefaultSecurityGroup(owner.getId());
                if (defaultGroup != null) {
                    securityGroupIdList.add(defaultGroup.getId());
                } else {
                    // create default security group for the account
                    if (logger.isDebugEnabled()) {
                        logger.debug("Couldn't find default security group for the Account " + owner + " so creating a new one");
                    }
                    defaultGroup = _securityGroupMgr.createSecurityGroup(SecurityGroupManager.DEFAULT_GROUP_NAME, SecurityGroupManager.DEFAULT_GROUP_DESCRIPTION,
                            owner.getDomainId(), owner.getId(), owner.getAccountName());
                    securityGroupIdList.add(defaultGroup.getId());
                }
            }
        }
        return securityGroupIdList;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CREATE, eventDescription = "deploying Vm", create = true)
    public UserVm createAdvancedSecurityGroupVirtualMachine(DataCenter zone, ServiceOffering serviceOffering, VirtualMachineTemplate template, List<Long> networkIdList,
                                                            List<Long> securityGroupIdList, Account owner, String hostName, String displayName, Long diskOfferingId, Long diskSize, List<VmDiskInfo> dataDiskInfoList, String group, HypervisorType hypervisor,
                                                            HTTPMethod httpmethod, String userData, Long userDataId, String userDataDetails, List<String> sshKeyPairs, Map<Long, IpAddresses> requestedIps, IpAddresses defaultIps, Boolean displayVm, String keyboard,
                                                            List<Long> affinityGroupIdList, Map<String, String> customParameters, String customId, Map<String, Map<Integer, String>> dhcpOptionMap,
                                                            Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap, Map<String, String> userVmOVFProperties, boolean dynamicScalingEnabled, Long overrideDiskOfferingId, Long rootDiskKmsKeyId, String vmType, Volume volume, Snapshot snapshot) throws InsufficientCapacityException, ConcurrentOperationException, ResourceUnavailableException, StorageUnavailableException, ResourceAllocationException {

        Account caller = CallContext.current().getCallingAccount();
        List<NetworkVO> networkList = new ArrayList<NetworkVO>();
        boolean isSecurityGroupEnabledNetworkUsed = false;
        boolean isVmWare = (template.getHypervisorType() == HypervisorType.VMware || (hypervisor != null && hypervisor == HypervisorType.VMware));

        // Verify that caller can perform actions in behalf of vm owner
        _accountMgr.checkAccess(caller, null, true, owner);

        // Verify that owner can use the service offering
        _accountMgr.checkAccess(owner, serviceOffering, zone);
        _accountMgr.checkAccess(owner, _diskOfferingDao.findById(diskOfferingId), zone);

        // If no network is specified, find system security group enabled network
        if (_itMgr.isBlankInstance(template)) {
            logger.debug("Blank instance for {} hypervisor, skipping network allocation in an advanced security group enabled zone", hypervisor);
        } else if (networkIdList == null || networkIdList.isEmpty()) {
            Network networkWithSecurityGroup = _networkModel.getNetworkWithSGWithFreeIPs(owner, zone.getId());
            if (networkWithSecurityGroup == null) {
                throw new InvalidParameterValueException("No network with security enabled is found in zone id=" + zone.getUuid());
            }

            networkList.add(_networkDao.findById(networkWithSecurityGroup.getId()));
            isSecurityGroupEnabledNetworkUsed = true;

        } else if (securityGroupIdList != null && !securityGroupIdList.isEmpty()) {
            if (isVmWare) {
                throw new InvalidParameterValueException("Security group feature is not supported for VMware hypervisor");
            }
            // Only one network can be specified, and it should be security group enabled
            if (networkIdList.size() > 1 && template.getHypervisorType() != HypervisorType.KVM && hypervisor != HypervisorType.KVM) {
                throw new InvalidParameterValueException("Only support one network per VM if security group enabled");
            }

            for (Long networkId : networkIdList) {
                NetworkVO network = _networkDao.findById(networkId);
                NetworkOffering ntwkOffering = _networkOfferingDao.findById(network.getNetworkOfferingId());

                if (network == null) {
                    throw new InvalidParameterValueException("Unable to find network by id " + networkId);
                }

                if (!_networkModel.isSecurityGroupSupportedInNetwork(network) && (ntwkOffering.getGuestType() != GuestType.L2)) {
                    throw new InvalidParameterValueException(String.format("Network is not security group enabled or not L2 network: %s", network));
                }

                _accountMgr.checkAccess(owner, AccessType.UseEntry, false, network);

                networkList.add(network);
            }
            isSecurityGroupEnabledNetworkUsed = true;

        } else {
            // Verify that all the networks are Shared/Guest; can't create combination of SG enabled and disabled networks
            for (Long networkId : networkIdList) {
                NetworkVO network = _networkDao.findById(networkId);

                if (network == null) {
                    throw new InvalidParameterValueException("Unable to find network by id " + networkIdList.get(0).longValue());
                }

                boolean isSecurityGroupEnabled = _networkModel.isSecurityGroupSupportedInNetwork(network);
                if (isSecurityGroupEnabled) {
                    isSecurityGroupEnabledNetworkUsed = true;
                }

                if (network.getTrafficType() != TrafficType.Guest || !Arrays.asList(GuestType.Shared, GuestType.L2).contains(network.getGuestType())) {
                    throw new InvalidParameterValueException("Can specify only Shared or L2 Guest networks when deploy vm in Advance Security Group enabled zone");
                }

                _accountMgr.checkAccess(owner, AccessType.UseEntry, false, network);

                networkList.add(network);
            }
        }

        // if network is security group enabled, and no security group is specified, then add the default security group automatically
        if (isSecurityGroupEnabledNetworkUsed && !isVmWare && _networkModel.canAddDefaultSecurityGroup()) {

            //add the default securityGroup only if no security group is specified
            if (securityGroupIdList == null || securityGroupIdList.isEmpty()) {
                if (securityGroupIdList == null) {
                    securityGroupIdList = new ArrayList<Long>();
                }

                SecurityGroup defaultGroup = _securityGroupMgr.getDefaultSecurityGroup(owner.getId());
                if (defaultGroup != null) {
                    securityGroupIdList.add(defaultGroup.getId());
                } else {
                    // create default security group for the account
                    if (logger.isDebugEnabled()) {
                        logger.debug("Couldn't find default security group for the Account " + owner + " so creating a new one");
                    }
                    defaultGroup = _securityGroupMgr.createSecurityGroup(SecurityGroupManager.DEFAULT_GROUP_NAME, SecurityGroupManager.DEFAULT_GROUP_DESCRIPTION,
                            owner.getDomainId(), owner.getId(), owner.getAccountName());
                    messageBus.publish(_name, SecurityGroupService.MESSAGE_CREATE_TUNGSTEN_SECURITY_GROUP_EVENT,
                        PublishScope.LOCAL, defaultGroup);
                    securityGroupIdList.add(defaultGroup.getId());
                }
            }
        }

        return createVirtualMachine(zone, serviceOffering, template, hostName, displayName, owner, diskOfferingId, diskSize, dataDiskInfoList, networkList, securityGroupIdList, group, httpmethod,
                userData, userDataId, userDataDetails, sshKeyPairs, hypervisor, caller, requestedIps, defaultIps, displayVm, keyboard, affinityGroupIdList, customParameters, customId, dhcpOptionMap, dataDiskTemplateToDiskOfferingMap,
                userVmOVFProperties, dynamicScalingEnabled, vmType, overrideDiskOfferingId, rootDiskKmsKeyId, volume, snapshot);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CREATE, eventDescription = "deploying Vm", create = true)
    public UserVm createAdvancedVirtualMachine(DataCenter zone, ServiceOffering serviceOffering, VirtualMachineTemplate template, List<Long> networkIdList, Account owner,
                                               String hostName, String displayName, Long diskOfferingId, Long diskSize, List<VmDiskInfo> dataDiskInfoList, String group, HypervisorType hypervisor, HTTPMethod httpmethod, String userData,
                                               Long userDataId, String userDataDetails, List<String> sshKeyPairs, Map<Long, IpAddresses> requestedIps, IpAddresses defaultIps, Boolean displayvm, String keyboard, List<Long> affinityGroupIdList,
                                               Map<String, String> customParametrs, String customId, Map<String, Map<Integer, String>> dhcpOptionsMap, Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap,
                                               Map<String, String> userVmOVFPropertiesMap, boolean dynamicScalingEnabled, String vmType, Long overrideDiskOfferingId, Long rootDiskKmsKeyId, Volume volume, Snapshot snapshot) throws InsufficientCapacityException, ConcurrentOperationException, ResourceUnavailableException,
    StorageUnavailableException, ResourceAllocationException {

        Account caller = CallContext.current().getCallingAccount();
        List<NetworkVO> networkList = new ArrayList<NetworkVO>();

        // Verify that caller can perform actions in behalf of vm owner
        _accountMgr.checkAccess(caller, null, true, owner);

        // Verify that owner can use the service offering
        _accountMgr.checkAccess(owner, serviceOffering, zone);

        DiskOffering diskOffering =_diskOfferingDao.findById(diskOfferingId);
        _accountMgr.checkAccess(owner, diskOffering, zone);

        List<HypervisorType> vpcSupportedHTypes = _vpcMgr.getSupportedVpcHypervisors();
        if (_itMgr.isBlankInstance(template) && volume == null && snapshot == null) {
            logger.debug("Template is a dummy template for hypervisor {}, skipping network allocation in an advanced zone", hypervisor);
        } else if (networkIdList == null || networkIdList.isEmpty()) {
            NetworkVO defaultNetwork = getDefaultNetwork(zone, owner, false);
            if (defaultNetwork != null) {
                networkList.add(defaultNetwork);
            }
        } else {
            for (Long networkId : networkIdList) {
                NetworkVO network = _networkDao.findById(networkId);
                if (network == null) {
                    throw new InvalidParameterValueException("Unable to find network by id " + networkIdList.get(0).longValue());
                }
                if (network.getVpcId() != null) {
                    // Only ISOs, XenServer, KVM, and VmWare template types are
                    // supported for vpc networks
                    if (template.getFormat() != ImageFormat.ISO && !vpcSupportedHTypes.contains(template.getHypervisorType())) {
                        throw new InvalidParameterValueException("Can't create Instance from Template with hypervisor " + template.getHypervisorType() + " in VPC Network " + network);
                    } else if (template.getFormat() == ImageFormat.ISO && !vpcSupportedHTypes.contains(hypervisor)) {
                        // Only XenServer, KVM, and VMware hypervisors are supported
                        // for vpc networks
                        throw new InvalidParameterValueException("Can't create Instance of hypervisor type " + hypervisor + " in VPC Network");

                    }
                }

                _networkModel.checkNetworkPermissions(owner, network);

                // don't allow to use system networks
                NetworkOffering networkOffering = _entityMgr.findById(NetworkOffering.class, network.getNetworkOfferingId());
                if (networkOffering.isSystemOnly()) {
                    throw new InvalidParameterValueException(String.format("Network id=%s is system only and can't be used for vm deployment", network.getUuid()));
                }
                networkList.add(network);
            }
        }
        verifyExtraDhcpOptionsNetwork(dhcpOptionsMap, networkList);
        return createVirtualMachine(zone, serviceOffering, template, hostName, displayName, owner, diskOfferingId, diskSize, dataDiskInfoList, networkList, null, group, httpmethod, userData,
                userDataId, userDataDetails, sshKeyPairs, hypervisor, caller, requestedIps, defaultIps, displayvm, keyboard, affinityGroupIdList, customParametrs, customId, dhcpOptionsMap,
                dataDiskTemplateToDiskOfferingMap, userVmOVFPropertiesMap, dynamicScalingEnabled, vmType, overrideDiskOfferingId, rootDiskKmsKeyId, volume, snapshot);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CREATE, eventDescription = "deploying Vm")
    public UserVm finalizeCreateVirtualMachine(long vmId) {
        logger.info("Loading UserVm " + vmId + " from DB");
        UserVm userVm = getUserVm(vmId);
        if (userVm == null) {
            logger.warn("UserVm with {} does not exist in DB", vmId);
        } else {
            logger.info("Loaded UserVm {} from DB", userVm);
            ConsoleBootstrap.result(vmInstanceDetailsDao, userVm);
        }
        return userVm;
    }

    private NetworkVO getNetworkToAddToNetworkList(VirtualMachineTemplate template, Account owner, HypervisorType hypervisor,
            List<HypervisorType> vpcSupportedHTypes, Long networkId) {
        NetworkVO network = _networkDao.findById(networkId);
        if (network == null) {
            throw new InvalidParameterValueException("Unable to find network by id " + networkId);
        }
        if (network.getVpcId() != null) {
            // Only ISOs, XenServer, KVM, and VmWare template types are
            // supported for vpc networks
            if (template.getFormat() != ImageFormat.ISO && !vpcSupportedHTypes.contains(template.getHypervisorType())) {
                throw new InvalidParameterValueException("Can't create Instance from Template with hypervisor " + template.getHypervisorType() + " in VPC Network " + network);
            } else if (template.getFormat() == ImageFormat.ISO && !vpcSupportedHTypes.contains(hypervisor)) {
                // Only XenServer, KVM, and VMware hypervisors are supported
                // for vpc networks
                throw new InvalidParameterValueException("Can't create Instance of hypervisor type " + hypervisor + " in VPC Network");
            }
        }

        _networkModel.checkNetworkPermissions(owner, network);

        // don't allow to use system networks
        NetworkOffering networkOffering = _entityMgr.findById(NetworkOffering.class, network.getNetworkOfferingId());
        if (networkOffering.isSystemOnly()) {
            throw new InvalidParameterValueException(String.format("Network id=%s is system only and can't be used for vm deployment", network.getUuid()));
        }
        return network;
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

        List<NetworkOfferingVO> requiredOfferings = _networkOfferingDao.listByAvailability(Availability.Required, false);
        if (requiredOfferings.size() < 1) {
            throw new InvalidParameterValueException("Unable to find network offering with availability=" + Availability.Required
                    + " to automatically create the network as a part of vm creation");
        }

        if (requiredOfferings.get(0).getState() == NetworkOffering.State.Enabled) {
            // get Virtual networks
            List<? extends Network> virtualNetworks = _networkModel.listNetworksForAccount(owner.getId(), zone.getId(), Network.GuestType.Isolated);
            if (virtualNetworks == null) {
                throw new InvalidParameterValueException("No (virtual) networks are found for Account " + owner);
            }
            if (virtualNetworks.isEmpty()) {
                defaultNetwork = createDefaultNetworkForAccount(zone, owner, requiredOfferings);
            } else if (virtualNetworks.size() > 1 && !selectAny) {
                throw new InvalidParameterValueException("More than 1 default Isolated networks are found for Account " + owner + "; please specify networkIds");
            } else {
                defaultNetwork = _networkDao.findById(virtualNetworks.get(0).getId());
            }
        } else {
            throw new InvalidParameterValueException(String.format("Required network offering %s is not in %s", requiredOfferings.get(0), NetworkOffering.State.Enabled));
        }

        return defaultNetwork;
    }

    private NetworkVO createDefaultNetworkForAccount(DataCenter zone, Account owner, List<NetworkOfferingVO> requiredOfferings)
            throws InsufficientCapacityException, ResourceAllocationException {
        NetworkVO defaultNetwork = null;
        long physicalNetworkId = _networkModel.findPhysicalNetworkId(zone.getId(), requiredOfferings.get(0).getTags(), requiredOfferings.get(0).getTrafficType());
        // Validate physical network
        PhysicalNetwork physicalNetwork = _physicalNetworkDao.findById(physicalNetworkId);
        if (physicalNetwork == null) {
            throw new InvalidParameterValueException("Unable to find physical network with id: " + physicalNetworkId + " and tag: "
                    + requiredOfferings.get(0).getTags());
        }
        logger.debug("Creating Network for Account {} from the network offering {} as a part of deployVM process", owner, requiredOfferings.get(0));
        Network newNetwork = _networkMgr.createGuestNetwork(requiredOfferings.get(0).getId(), owner.getAccountName() + "-network", owner.getAccountName() + "-network",
                null, null, null, false, null, owner, null, physicalNetwork, zone.getId(), ACLType.Account, null, null, null, null, true, null, null,
                null, null, null, null, null, null, null, null, null);
        if (newNetwork != null) {
            defaultNetwork = _networkDao.findById(newNetwork.getId());
        }
        return defaultNetwork;
    }

    private void verifyExtraDhcpOptionsNetwork(Map<String, Map<Integer, String>> dhcpOptionsMap, List<NetworkVO> networkList) throws InvalidParameterValueException {
        if (dhcpOptionsMap != null) {
            for (String networkUuid : dhcpOptionsMap.keySet()) {
                boolean networkFound = false;
                for (NetworkVO network : networkList) {
                    if (network.getUuid().equals(networkUuid)) {
                        networkFound = true;
                        break;
                    }
                }

                if (!networkFound) {
                    throw new InvalidParameterValueException("VM does not has a nic in the Network (" + networkUuid + ") that is specified in the extra dhcp options.");
                }
            }
        }
    }

    public void checkNameForRFCCompliance(String name) {
        if (!NetUtils.verifyDomainNameLabel(name, true)) {
            throw new InvalidParameterValueException("Invalid name. Vm name can contain ASCII letters 'a' through 'z', the digits '0' through '9', "
                    + "and the hyphen ('-'), must be between 1 and 63 characters long, and can't start or end with \"-\" and can't start with digit");
        }
    }

    @DB
    private UserVm createVirtualMachine(DataCenter zone, ServiceOffering serviceOffering, VirtualMachineTemplate tmplt, String hostName, String displayName, Account owner,
                                        Long diskOfferingId, Long diskSize, List<VmDiskInfo> dataDiskInfoList, List<NetworkVO> networkList, List<Long> securityGroupIdList, String group, HTTPMethod httpmethod, String userData,
                                        Long userDataId, String userDataDetails, List<String> sshKeyPairs, HypervisorType hypervisor, Account caller, Map<Long, IpAddresses> requestedIps, IpAddresses defaultIps, Boolean isDisplayVm, String keyboard,
                                        List<Long> affinityGroupIdList, Map<String, String> customParameters, String customId, Map<String, Map<Integer, String>> dhcpOptionMap,
                                        Map<Long, DiskOffering> datadiskTemplateToDiskOfferringMap,
                                        Map<String, String> userVmOVFPropertiesMap, boolean dynamicScalingEnabled, String vmType, Long overrideDiskOfferingId, Long rootDiskKmsKeyId, Volume volume, Snapshot snapshot) throws InsufficientCapacityException, ResourceUnavailableException,
    ConcurrentOperationException, StorageUnavailableException, ResourceAllocationException {

        _accountMgr.checkAccess(caller, null, true, owner);

        if (owner.getState() == Account.State.DISABLED) {
            throw new PermissionDeniedException("The owner of vm to deploy is disabled: " + owner);
        }
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(tmplt.getId());
        if (template != null) {
            _templateDao.loadDetails(template);
        }
        HypervisorType hypervisorType = null;
        if (template.getHypervisorType() == null || template.getHypervisorType() == HypervisorType.None) {
            if (hypervisor == null || hypervisor == HypervisorType.None) {
                throw new InvalidParameterValueException("Hypervisor parameter is needed to deploy VM or the hypervisor parameter value passed is invalid");
            }
            hypervisorType = hypervisor;
        } else {
            if (hypervisor != null && hypervisor != HypervisorType.None && hypervisor != template.getHypervisorType()) {
                throw new InvalidParameterValueException("Hypervisor passed to the deployVm call, is different from the hypervisor type of the Template");
            }
            hypervisorType = template.getHypervisorType();
        }

        // Reject unsupported PVLANs before allocating a VM, disk, or NIC. The
        // selected agent repeats the check before creating an interface.
        for (NetworkVO network : networkList) {
            _accountMgr.checkAccess(owner, AccessType.UseEntry, false, network);
            validatePvlanNetworkSupport(network, hypervisorType, null);
        }

        long accountId = owner.getId();

        assert !(requestedIps != null && (defaultIps.getIp4Address() != null || defaultIps.getIp6Address() != null)) : "requestedIp list and defaultNetworkIp should never be specified together";

        if (Grouping.AllocationState.Disabled == zone.getAllocationState()
                && !_accountMgr.isRootAdmin(caller.getId())) {
            throw new PermissionDeniedException(
                    String.format("Cannot perform this operation, Zone is currently disabled: %s", zone));
        }

        // check if zone is dedicated
        DedicatedResourceVO dedicatedZone = _dedicatedDao.findByZoneId(zone.getId());
        if (dedicatedZone != null) {
            DomainVO domain = _domainDao.findById(dedicatedZone.getDomainId());
            if (domain == null) {
                throw new CloudRuntimeException("Unable to find the domain " + zone.getDomainId() + " for the zone: " + zone);
            }
            // check that caller can operate with domain
            _configMgr.checkZoneAccess(caller, zone);
            // check that vm owner can create vm in the domain
            _configMgr.checkZoneAccess(owner, zone);
        }

        ServiceOfferingVO offering = serviceOfferingDao.findById(serviceOffering.getId());

        if (offering.isDynamic()) {
            offering.setDynamicFlag(true);
            validateCustomParameters(offering, customParameters);
            offering = serviceOfferingDao.getComputeOffering(offering, customParameters);
        } else {
            validateOfferingMaxResource(offering);
        }
        // check if account/domain is with in resource limits to create a new vm
        boolean isIso = Storage.ImageFormat.ISO == template.getFormat();
        Long rootDiskOfferingId = offering.getDiskOfferingId();
        if (isIso) {
            if (diskOfferingId == null) {
                DiskOfferingVO diskOffering = _diskOfferingDao.findById(rootDiskOfferingId);
                if (diskOffering.isComputeOnly() && !_itMgr.isBlankInstance(template)) {
                    throw new InvalidParameterValueException("Installing from ISO requires a disk offering to be specified for the root disk.");
                }
            } else {
                rootDiskOfferingId = diskOfferingId;
                diskOfferingId = null;
            }

            if (!customParameters.containsKey(VmDetailConstants.ROOT_DISK_SIZE) && diskSize != null) {
                customParameters.put(VmDetailConstants.ROOT_DISK_SIZE, String.valueOf(diskSize));
            }
        }
        if (!offering.getDiskOfferingStrictness() && overrideDiskOfferingId != null) {
            rootDiskOfferingId = overrideDiskOfferingId;
        }

        DiskOfferingVO rootDiskOffering = importedRootOffering(_diskOfferingDao.findById(rootDiskOfferingId), owner, customParameters);
        if (!isAllocationImportRoot(customParameters)) validateAllocationOffering(rootDiskOffering, zone);
        if (volume != null || snapshot != null) {
            Map<String, String> sourceAllocation = volumeDetailsDao.listDetailsKeyPairs(volume != null ? volume.getId() : snapshot.getVolumeId());
            Map<String, String> targetAllocation = allocationDetailsDao.listDetailsKeyPairs(rootDiskOffering.getId());
            if (snapshot != null) {
                if (!com.cloud.storage.VolumeAllocationLifecycle.intent(sourceAllocation).equals(com.cloud.storage.VolumeAllocationLifecycle.intent(targetAllocation))) {
                    throw new InvalidParameterValueException("ALLOCATION_CONVERSION_UNSUPPORTED: snapshot ROOT policy must match the source");
                }
            } else if (!isAllocationImportRoot(customParameters) || sourceAllocation == null || !sourceAllocation.containsKey(com.cloud.storage.VolumeAllocationImport.REQUEST_ID)) {
                com.cloud.storage.VolumeAllocationClone.requireReusableRoot(sourceAllocation, targetAllocation,
                        volume.getFormat() == null ? null : volume.getFormat().name(), volume.getSize());
            } else {
                if (volumeImportAllocationService == null) throw new CloudRuntimeException("ALLOCATION_IMPORT_UNSUPPORTED");
                volumeImportAllocationService.verifyAllocationForAssembly(volume.getId());
            }
        }
        if (rootDiskKmsKeyId != null) {
            com.cloud.storage.VolumeAllocationPolicy.requireUnqualifiedLifecycle(allocationDetailsDao.listDetailsKeyPairs(rootDiskOffering.getId()), "encrypted root");
        }
        if (dataDiskInfoList != null) {
            for (VmDiskInfo diskInfo : dataDiskInfoList) {
                validateAllocationOffering(diskInfo.getDiskOffering(), zone);
            }
        }

        long volumesSize = configureCustomRootDiskSize(customParameters, template, hypervisorType, rootDiskOffering);

        if (rootDiskOffering.getEncrypt() && hypervisorType != HypervisorType.KVM) {
            throw new InvalidParameterValueException("Root volume encryption is not supported for hypervisor type " + hypervisorType);
        }

        kmsManager.checkKmsKeyForVolumeEncryption(owner, rootDiskKmsKeyId, zone.getId());
        if (dataDiskInfoList != null) {
            for (VmDiskInfo diskInfo : dataDiskInfoList) {
                kmsManager.checkKmsKeyForVolumeEncryption(owner, diskInfo.getKmsKeyId(), zone.getId());
            }
        }

        if (!MapUtils.isEmpty(customParameters) && customParameters.containsKey("volumeId")){
            Long volumeId = Long.valueOf(customParameters.get("volumeId"));
            VolumeVO vol = _volsDao.findById(volumeId);
            // Compute the size of the volume
            volumesSize = vol.getSize();
        }

        long additionalDiskSize = 0L;
        if (!isIso && diskOfferingId != null) {
            DiskOfferingVO diskOffering = _diskOfferingDao.findById(diskOfferingId);
            validateAllocationOffering(diskOffering, zone);
            additionalDiskSize = verifyAndGetDiskSize(diskOffering, diskSize);
        }
        UserVm vm = getCheckedUserVmResource(zone, hostName, displayName, owner, diskOfferingId, diskSize, dataDiskInfoList, networkList, securityGroupIdList, group, httpmethod, userData, userDataId, userDataDetails, sshKeyPairs, caller, requestedIps, defaultIps, isDisplayVm, keyboard, affinityGroupIdList, customParameters, customId, dhcpOptionMap, datadiskTemplateToDiskOfferringMap, userVmOVFPropertiesMap, dynamicScalingEnabled, vmType, template, hypervisorType, accountId, offering, isIso, rootDiskOfferingId, rootDiskKmsKeyId, volumesSize, additionalDiskSize, volume, snapshot);

        _securityGroupMgr.addInstanceToGroups(vm, securityGroupIdList);

        if (affinityGroupIdList != null && !affinityGroupIdList.isEmpty()) {
            _affinityGroupVMMapDao.updateMap(vm.getId(), affinityGroupIdList);
        }

        CallContext.current().putContextParameter(VirtualMachine.class, vm.getUuid());
        return vm;
    }

    private UserVm getCheckedUserVmResource(DataCenter zone, String hostName, String displayName, Account owner,
        Long diskOfferingId, Long diskSize, List<VmDiskInfo> dataDiskInfoList, List<NetworkVO> networkList, List<Long> securityGroupIdList, String group,
        HTTPMethod httpmethod, String userData, Long userDataId, String userDataDetails, List<String> sshKeyPairs,
        Account caller, Map<Long, IpAddresses> requestedIps, IpAddresses defaultIps, Boolean isDisplayVm,
        String keyboard, List<Long> affinityGroupIdList, Map<String, String> customParameters, String customId,
        Map<String, Map<Integer, String>> dhcpOptionMap, Map<Long, DiskOffering> datadiskTemplateToDiskOfferringMap,
        Map<String, String> userVmOVFPropertiesMap, boolean dynamicScalingEnabled, String vmType, VMTemplateVO template,
        HypervisorType hypervisorType, long accountId, ServiceOfferingVO offering, boolean isIso,
        Long rootDiskOfferingId, Long rootDiskKmsKeyId, long volumesSize, long additionalDiskSize, Volume volume, Snapshot snapshot) throws ResourceAllocationException {
        if (!VirtualMachineManager.ResourceCountRunningVMsonly.value() && !(VALIDATION_VM.equals(vmType) && !EnforceResourceLimitOnValidationVm.valueIn(accountId))) {
            List<String> resourceLimitHostTags = resourceLimitService.getResourceLimitHostTags(offering, template);
            try (CheckedReservation vmReservation = new CheckedReservation(owner, ResourceType.user_vm, resourceLimitHostTags, 1l, reservationDao, resourceLimitService);
                 CheckedReservation cpuReservation = new CheckedReservation(owner, ResourceType.cpu, resourceLimitHostTags, Long.valueOf(offering.getCpu()), reservationDao, resourceLimitService);
                 CheckedReservation memReservation = new CheckedReservation(owner, ResourceType.memory, resourceLimitHostTags, Long.valueOf(offering.getRamSize()), reservationDao, resourceLimitService);
                 CheckedReservation gpuReservation = offering.getGpuCount() != null && offering.getGpuCount() > 0 ?
                         new CheckedReservation(owner, ResourceType.gpu, resourceLimitHostTags, Long.valueOf(offering.getGpuCount()), reservationDao, resourceLimitService) : null;
            ) {
                return getUncheckedUserVmResource(zone, hostName, displayName, owner, diskOfferingId, diskSize, dataDiskInfoList, networkList, securityGroupIdList, group, httpmethod, userData, userDataId, userDataDetails, sshKeyPairs, caller, requestedIps, defaultIps, isDisplayVm, keyboard, affinityGroupIdList, customParameters, customId, dhcpOptionMap, datadiskTemplateToDiskOfferringMap, userVmOVFPropertiesMap, dynamicScalingEnabled, vmType, template, hypervisorType, accountId, offering, isIso, rootDiskOfferingId, rootDiskKmsKeyId, volumesSize, additionalDiskSize, volume, snapshot);
            } catch (ResourceAllocationException | CloudRuntimeException  e) {
                throw e;
            } catch (Exception e) {
                logger.error("error during resource reservation and allocation", e);
                throw new CloudRuntimeException(e);
            }

        } else {
            return getUncheckedUserVmResource(zone, hostName, displayName, owner, diskOfferingId, diskSize, dataDiskInfoList, networkList, securityGroupIdList, group, httpmethod, userData, userDataId, userDataDetails, sshKeyPairs, caller, requestedIps, defaultIps, isDisplayVm, keyboard, affinityGroupIdList, customParameters, customId, dhcpOptionMap, datadiskTemplateToDiskOfferringMap, userVmOVFPropertiesMap, dynamicScalingEnabled, vmType, template, hypervisorType, accountId, offering, isIso, rootDiskOfferingId, rootDiskKmsKeyId, volumesSize, additionalDiskSize, volume, snapshot);
        }
    }

    protected List<String> getResourceLimitStorageTags(long diskOfferingId) {
        DiskOfferingVO diskOfferingVO = _diskOfferingDao.findById(diskOfferingId);
        return resourceLimitService.getResourceLimitStorageTags(diskOfferingVO);
    }

    protected void reserveStorageResourcesForVm(List<Reserver> checkedReservations, Account owner, Long diskOfferingId,
                                              Long diskSize, List<VmDiskInfo> dataDiskInfoList, Long rootDiskOfferingId,
                                              ServiceOfferingVO offering, Long rootDiskSize, String vmType, boolean reuseRootVolume) throws ResourceAllocationException {
        if (VALIDATION_VM.equals(vmType) && !EnforceResourceLimitOnValidationVm.valueIn(owner.getAccountId())) {
            return;
        }

        // An adopted volume is already charged to the same validated owner.
        if (!reuseRootVolume) {
            List<String> rootResourceLimitStorageTags = getResourceLimitStorageTags(rootDiskOfferingId != null ? rootDiskOfferingId : offering.getDiskOfferingId());
            CheckedReservation rootVolumeReservation = new CheckedReservation(owner, ResourceType.volume, rootResourceLimitStorageTags, 1L, reservationDao, resourceLimitService);
            checkedReservations.add(rootVolumeReservation);
            CheckedReservation rootPrimaryStorageReservation = new CheckedReservation(owner, ResourceType.primary_storage, rootResourceLimitStorageTags, rootDiskSize, reservationDao, resourceLimitService);
            checkedReservations.add(rootPrimaryStorageReservation);
        }

        if (diskOfferingId != null) {
            List<String> additionalResourceLimitStorageTags = getResourceLimitStorageTags(diskOfferingId);
            DiskOfferingVO diskOffering = _diskOfferingDao.findById(diskOfferingId);
            Long size = verifyAndGetDiskSize(diskOffering, diskSize);
            CheckedReservation additionalVolumeReservation = new CheckedReservation(owner, ResourceType.volume, additionalResourceLimitStorageTags, 1L, reservationDao, resourceLimitService);
            checkedReservations.add(additionalVolumeReservation);
            CheckedReservation additionalPrimaryStorageReservation = new CheckedReservation(owner, ResourceType.primary_storage, additionalResourceLimitStorageTags, size, reservationDao, resourceLimitService);
            checkedReservations.add(additionalPrimaryStorageReservation);

        }

        if (dataDiskInfoList != null) {
            for (VmDiskInfo vmDiskInfo : dataDiskInfoList) {
                DiskOffering diskOffering = vmDiskInfo.getDiskOffering();
                List<String> additionalResourceLimitStorageTagsForDataDisk = getResourceLimitStorageTags(vmDiskInfo.getDiskOffering().getId());
                Long size = verifyAndGetDiskSize(diskOffering, vmDiskInfo.getSize());
                CheckedReservation additionalVolumeReservation = new CheckedReservation(owner, ResourceType.volume, additionalResourceLimitStorageTagsForDataDisk, 1L, reservationDao, resourceLimitService);
                checkedReservations.add(additionalVolumeReservation);
                CheckedReservation additionalPrimaryStorageReservation = new CheckedReservation(owner, ResourceType.primary_storage, additionalResourceLimitStorageTagsForDataDisk, size, reservationDao, resourceLimitService);
                checkedReservations.add(additionalPrimaryStorageReservation);
            }
        }
    }

    private UserVm getUncheckedUserVmResource(DataCenter zone, String hostName, String displayName, Account owner,
        Long diskOfferingId, Long diskSize, List<VmDiskInfo> dataDiskInfoList, List<NetworkVO> networkList, List<Long> securityGroupIdList, String group,
        HTTPMethod httpmethod, String userData, Long userDataId, String userDataDetails, List<String> sshKeyPairs,
        Account caller, Map<Long, IpAddresses> requestedIps, IpAddresses defaultIps, Boolean isDisplayVm,
        String keyboard, List<Long> affinityGroupIdList, Map<String, String> customParameters, String customId,
        Map<String, Map<Integer, String>> dhcpOptionMap, Map<Long, DiskOffering> datadiskTemplateToDiskOfferringMap,
        Map<String, String> userVmOVFPropertiesMap, boolean dynamicScalingEnabled, String vmType, VMTemplateVO template,
        HypervisorType hypervisorType, long accountId, ServiceOfferingVO offering, boolean isIso,
        Long rootDiskOfferingId, Long rootDiskKmsKeyId, long volumesSize, long additionalDiskSize, Volume volume, Snapshot snapshot) throws ResourceAllocationException {

        List<Reserver> checkedReservations = new ArrayList<>();

        if (group != null) {
            VmInstanceGroupNames.forExisting(group, _vmGroupDao.findByAccountAndName(owner.getId(), group));
        }


        try {
            reserveStorageResourcesForVm(checkedReservations, owner, diskOfferingId, diskSize, dataDiskInfoList, rootDiskOfferingId, offering, volumesSize, vmType, volume != null);
            if (volume != null && volume.getState() == Volume.State.Uploaded) {
                List<String> tags = getResourceLimitStorageTags(volume.getDiskOfferingId());
                checkedReservations.add(new CheckedReservation(owner, ResourceType.primary_storage, tags, volume.getSize(), reservationDao, resourceLimitService));
            }

            // verify security group ids
            if (securityGroupIdList != null) {
                for (Long securityGroupId : securityGroupIdList) {
                    SecurityGroup sg = _securityGroupDao.findById(securityGroupId);
                    if (sg == null) {
                        throw new InvalidParameterValueException("Unable to find security group by id " + securityGroupId);
                    } else {
                        // verify permissions
                        _accountMgr.checkAccess(caller, null, true, owner, sg);
                    }
                }
            }

            if (datadiskTemplateToDiskOfferringMap != null && !datadiskTemplateToDiskOfferringMap.isEmpty()) {
                for (Entry<Long, DiskOffering> datadiskTemplateToDiskOffering : datadiskTemplateToDiskOfferringMap.entrySet()) {
                    VMTemplateVO dataDiskTemplate = _templateDao.findById(datadiskTemplateToDiskOffering.getKey());
                    DiskOffering dataDiskOffering = datadiskTemplateToDiskOffering.getValue();

                    if (dataDiskTemplate == null
                            || (!dataDiskTemplate.getTemplateType().equals(TemplateType.DATADISK)) && (dataDiskTemplate.getState().equals(VirtualMachineTemplate.State.Active))) {
                        throw new InvalidParameterValueException("Invalid Template ID specified for Datadisk Template" + datadiskTemplateToDiskOffering.getKey());
                    }
                    long dataDiskTemplateId = datadiskTemplateToDiskOffering.getKey();
                    if (!dataDiskTemplate.getParentTemplateId().equals(template.getId())) {
                        throw new InvalidParameterValueException(String.format("Invalid Datadisk Template. Specified Datadisk Template %s doesn't belong to Template %s", dataDiskTemplate, template));
                    }
                    if (dataDiskOffering == null) {
                        throw new InvalidParameterValueException(String.format("Invalid disk offering %s specified for datadisk Template %s", datadiskTemplateToDiskOffering.getValue(), dataDiskTemplate));
                    }
                    if (dataDiskOffering.isCustomized()) {
                        throw new InvalidParameterValueException(String.format("Invalid disk offering %s specified for datadisk Template %s. Custom Disk offerings are not supported for Datadisk Templates", dataDiskOffering, dataDiskTemplate));
                    }
                    if (dataDiskOffering.getDiskSize() < dataDiskTemplate.getSize()) {
                        throw new InvalidParameterValueException(String.format("Invalid disk offering %s specified for datadisk Template %s. Disk offering size should be greater than or equal to the Template size", dataDiskOffering, dataDiskTemplate));
                    }
                    _templateDao.loadDetails(dataDiskTemplate);
                }
            }

            // check that the affinity groups exist
            if (affinityGroupIdList != null) {
                for (Long affinityGroupId : affinityGroupIdList) {
                    AffinityGroupVO ag = _affinityGroupDao.findById(affinityGroupId);
                    if (ag == null) {
                        throw new InvalidParameterValueException("Unable to find affinity group " + ag);
                    } else if (!_affinityGroupService.isAffinityGroupProcessorAvailable(ag.getType())) {
                        throw new InvalidParameterValueException("Affinity group type is not supported for group: " + ag + " ,type: " + ag.getType()
                                + " , Please try again after removing the affinity group");
                    } else {
                        // verify permissions
                        if (ag.getAclType() == ACLType.Domain) {
                            _accountMgr.checkAccess(caller, null, false, owner, ag);
                            // Root admin has access to both VM and AG by default,
                            // but
                            // make sure the owner of these entities is same
                            if (caller.getId() == Account.ACCOUNT_ID_SYSTEM || _accountMgr.isRootAdmin(caller.getId())) {
                                if (!_affinityGroupService.isAffinityGroupAvailableInDomain(ag.getId(), owner.getDomainId())) {
                                    throw new PermissionDeniedException("Affinity Group " + ag + " does not belong to the VM's domain");
                                }
                            }
                        } else {
                            _accountMgr.checkAccess(caller, null, true, owner, ag);
                            // Root admin has access to both VM and AG by default,
                            // but
                            // make sure the owner of these entities is same
                            if (caller.getId() == Account.ACCOUNT_ID_SYSTEM || _accountMgr.isRootAdmin(caller.getId())) {
                                if (ag.getAccountId() != owner.getAccountId()) {
                                    throw new PermissionDeniedException("Affinity Group " + ag + " does not belong to the VM's account");
                                }
                            }
                        }
                    }
                }
            }

            if (hypervisorType != HypervisorType.BareMetal && hypervisorType != HypervisorType.External) {
                // check if we have available pools for vm deployment
                long availablePools = _storagePoolDao.countPoolsByStatus(StoragePoolStatus.Up);
                if (availablePools < 1) {
                    throw new StorageUnavailableException("There are no available pools in the UP state for vm deployment", -1);
                }
            }

            if (TemplateType.SHAREDFS.equals(template.getTemplateType()) && !SHAREDFSVM.equals(vmType)) {
                throw new InvalidParameterValueException("This template can only be used to deploy a SharedFS VM");
            }
            if (TemplateType.SYSTEM.equals(template.getTemplateType()) && !CKS_NODE.equals(vmType) &&
                    !SHAREDFSVM.equals(vmType) && !_itMgr.isBlankInstance(template)) {
                throw new InvalidParameterValueException(String.format("Unable to use system template %s to deploy a user vm", template));
            }

            if (volume != null) {
                if (zone.getId() != volume.getDataCenterId()) {
                    throw new InvalidParameterValueException(String.format("The volume's zone [%s] is not the same as the provided zone [%s]", volume.getDataCenterId(), zone.getId()));
                }
            } else if (snapshot != null) {
                List<SnapshotInfo> snapshotsOnZone = snapshotDataFactory.getSnapshots(snapshot.getId(), zone.getId());
                if (CollectionUtils.isEmpty(snapshotsOnZone)) {
                    throw new InvalidParameterValueException("The snapshot does not exist on zone " + zone.getId());
                }
            }
            //    kvm-default-vm-import-dummy-template 을 이용한 가상머신 생성을 위해 임시 주석처리
            //    List<VMTemplateZoneVO> listZoneTemplate = _templateZoneDao.listByZoneTemplate(zone.getId(), template.getId());
            //    if (listZoneTemplate == null || listZoneTemplate.isEmpty()) {
            //        throw new InvalidParameterValueException("The template " + template.getId() + " is not available for use");
            //    }

            if (isIso && !template.isBootable()) {
                throw new InvalidParameterValueException(String.format("Installing from ISO requires an ISO that is bootable: %s", template));
            }

            // Check templates permissions
            _accountMgr.checkAccess(owner, AccessType.UseEntry, false, template);

            // check if the user data is correct
            userData = userDataManager.validateUserData(userData, httpmethod);

            // Find an SSH public key corresponding to the key pair name, if one is
            // given
            String sshPublicKeys = "";
            String keypairnames = "";
            if (sshKeyPairs != null && !sshKeyPairs.isEmpty()) {
                List<SSHKeyPairVO> pairs = _sshKeyPairDao.findByNames(owner.getAccountId(), owner.getDomainId(), sshKeyPairs);
                if (pairs == null || pairs.size() != sshKeyPairs.size()) {
                    throw new InvalidParameterValueException("Not all specified keypairs exist");
                }

                sshPublicKeys = pairs.stream().map(p -> p.getPublicKey()).collect(Collectors.joining("\n"));
                keypairnames = String.join(",", sshKeyPairs);
            }

            LinkedHashMap<String, List<NicProfile>> networkNicMap = new LinkedHashMap<>();

            short defaultNetworkNumber = 0;
            boolean securityGroupEnabled = false;
            int networkIndex = 0;
            for (NetworkVO network : networkList) {
                if ((network.getDataCenterId() != zone.getId())) {
                    if (!network.isStrechedL2Network()) {
                        throw new InvalidParameterValueException(String.format("Network %s doesn't belong to zone %s", network, zone));
                    }

                    NetworkOffering ntwkOffering = _networkOfferingDao.findById(network.getNetworkOfferingId());
                    long physicalNetworkId = _networkModel.findPhysicalNetworkId(zone.getId(), ntwkOffering.getTags(), ntwkOffering.getTrafficType());

                    String provider = _ntwkSrvcDao.getProviderForServiceInNetwork(network.getId(), Service.Connectivity);
                    if (!_networkModel.isProviderEnabledInPhysicalNetwork(physicalNetworkId, provider)) {
                        throw new InvalidParameterValueException("Network in which is VM getting deployed could not be" +
                                " streched to the zone, as we could not find a valid physical network");
                    }
                }

                _accountMgr.checkAccess(owner, AccessType.UseEntry, false, network);

                IpAddresses requestedIpPair = null;
                if (requestedIps != null && !requestedIps.isEmpty()) {
                    requestedIpPair = requestedIps.get(network.getId());
                }

                if (requestedIpPair == null) {
                    requestedIpPair = new IpAddresses(null, null);
                } else {
                    _networkModel.checkRequestedIpAddresses(network.getId(), requestedIpPair);
                }

                NicProfile profile = new NicProfile(requestedIpPair.getIp4Address(), requestedIpPair.getIp6Address(), requestedIpPair.getMacAddress());
                profile.setOrderIndex(networkIndex);
                if (defaultNetworkNumber == 0) {
                    defaultNetworkNumber++;
                    // if user requested specific ip for default network, add it
                    if (defaultIps.getIp4Address() != null || defaultIps.getIp6Address() != null) {
                        _networkModel.checkRequestedIpAddresses(network.getId(), defaultIps);
                        profile = new NicProfile(defaultIps.getIp4Address(), defaultIps.getIp6Address());
                    } else if (defaultIps.getMacAddress() != null) {
                        profile = new NicProfile(null, null, defaultIps.getMacAddress());
                    }
                    profile.setDefaultNic(true);
                    validateUserdataSupport(userData, vmType, template, network, sshPublicKeys);
                }
                profile.setEnabled(requestedIpPair.isEnabled());
                if (_networkModel.isSecurityGroupSupportedInNetwork(network)) {
                    securityGroupEnabled = true;
                }
                List<NicProfile> profiles = networkNicMap.get(network.getUuid());
                if (CollectionUtils.isEmpty(profiles)) {
                    profiles = new ArrayList<>();
                }
                profiles.add(profile);
                networkNicMap.put(network.getUuid(), profiles);
                networkIndex++;
            }

            if (CollectionUtils.isNotEmpty(securityGroupIdList) && !securityGroupEnabled) {
                throw new InvalidParameterValueException("Unable to deploy vm with security groups as SecurityGroup service is not enabled for the vm's network");
            }

            // Verify network information - network default network has to be set;
            // and vm can't have more than one default network
            // This is a part of business logic because default network is required
            // by Agent Manager in order to configure default
            // gateway for the vm
            if (defaultNetworkNumber == 0) {
                if (_itMgr.isBlankInstance(template) && volume == null && snapshot == null) {
                    logger.debug("Template is a dummy template for hypervisor {}, vm can be created without a default network", hypervisorType);
                } else {
                    throw new InvalidParameterValueException("At least 1 default network has to be specified for the vm");
                }
            } else if (defaultNetworkNumber > 1) {
                throw new InvalidParameterValueException("Only 1 default network per vm is supported");
            }

            long id = _vmDao.getNextInSequence(Long.class, "id");

            if (hostName != null) {
                // Check is hostName is RFC compliant
                checkNameForRFCCompliance(hostName);
            }

            String instanceName = null;
            String instanceSuffix = _instance;
            String uuidName = _uuidMgr.generateUuid(UserVm.class, customId);
            if (_instanceNameFlag && HypervisorType.VMware.equals(hypervisorType)) {
                if (StringUtils.isNotEmpty(hostName)) {
                    instanceSuffix = hostName;
                }
                if (hostName == null) {
                    if (displayName != null) {
                        hostName = displayName;
                    } else {
                        hostName = generateHostName(uuidName);
                    }
                }
                // If global config vm.instancename.flag is set to true, then CS will set guest VM's name as it appears on the hypervisor, to its hostname.
                // In case of VMware since VM name must be unique within a DC, check if VM with the same hostname already exists in the zone.
                VMInstanceVO vmByHostName = _vmInstanceDao.findVMByHostNameInZone(hostName, zone.getId());
                if (vmByHostName != null && vmByHostName.getState() != State.Expunging) {
                    throw new InvalidParameterValueException("There already exists a VM by the name: " + hostName + ".");
                }
            } else {
                if (hostName == null) {
                    //Generate name using uuid and instance.name global config
                    hostName = generateHostName(uuidName);
                }
            }

            if (hostName != null) {
                // Check is hostName is RFC compliant
                checkNameForRFCCompliance(hostName);
            }
            instanceName = VirtualMachineName.getVmName(id, owner.getId(), instanceSuffix);
            if (_instanceNameFlag && HypervisorType.VMware.equals(hypervisorType) && !instanceSuffix.equals(_instance)) {
                customParameters.put(VmDetailConstants.NAME_ON_HYPERVISOR, instanceName);
            }

            // Check if VM with instanceName already exists.
            VMInstanceVO vmObj = _vmInstanceDao.findVMByInstanceName(instanceName);
            if (vmObj != null && vmObj.getState() != State.Expunging) {
                throw new InvalidParameterValueException("There already exists a VM by the display name supplied");
            }

            checkIfHostNameUniqueInNtwkDomain(hostName, networkList);

            long userId = CallContext.current().getCallingUserId();
            if (CallContext.current().getCallingAccount().getId() != owner.getId()) {
                List<UserVO> userVOs = _userDao.listByAccount(owner.getAccountId());
                if (!userVOs.isEmpty()) {
                    userId = userVOs.get(0).getId();
                }
            }

            dynamicScalingEnabled = dynamicScalingEnabled && checkIfDynamicScalingCanBeEnabled(null, offering, template, zone.getId());

            UserVmVO vm = commitUserVm(zone, template, hostName, displayName, owner, diskOfferingId, diskSize, userData, userDataId, userDataDetails, caller, isDisplayVm, keyboard, accountId, userId, offering,
                    isIso, sshPublicKeys, networkNicMap, id, instanceName, uuidName, hypervisorType, customParameters, dhcpOptionMap,
                    datadiskTemplateToDiskOfferringMap, userVmOVFPropertiesMap, dynamicScalingEnabled, vmType, rootDiskOfferingId, rootDiskKmsKeyId, keypairnames, dataDiskInfoList, volume, snapshot);

            assignInstanceToGroup(group, id);
            return vm;
        } catch (ResourceAllocationException | CloudRuntimeException e) {
            throw e;
        } catch (Exception e) {
            logger.error("error during resource reservation and allocation", e);
            throw new CloudRuntimeException(e);
        } finally {
            ReservationHelper.closeAll(checkedReservations);
        }
    }

    /**
     * Validates that the network supports the necessary UserData-related features for the VM
     * <br/>
     * Validation VMs are not validated, these VMs should be in a no-service network regardless of the original VM's settings.
     * */
    private void validateUserdataSupport(String userData, String vmType, VMTemplateVO template, NetworkVO network, String sshPublicKeys) {
        if (VALIDATION_VM.equals(vmType)) {
            return;
        }
        if (!_networkModel.areServicesSupportedInNetwork(network.getId(), new Service[]{Service.UserData})) {
            if ((userData != null) && (!userData.isEmpty())) {
                throw new InvalidParameterValueException(String.format("Unable to deploy VM as UserData is provided while deploying the VM, but there is no support for %s service in the default network %s/%s.", Service.UserData.getName(), network.getName(), network.getUuid()));
            }

            if ((sshPublicKeys != null) && (!sshPublicKeys.isEmpty())) {
                throw new InvalidParameterValueException(String.format("Unable to deploy VM as SSH keypair is provided while deploying the VM, but there is no support for %s service in the default network %s/%s", Service.UserData.getName(), network.getName(), network.getUuid()));
            }

            if (template.isEnablePassword()) {
                throw new InvalidParameterValueException(String.format("Unable to deploy VM as template %s is password enabled, but there is no support for %s service in the default network %s/%s", template.getId(), Service.UserData.getName(), network.getName(), network.getUuid()));
            }
        }
    }

    private void assignInstanceToGroup(String group, long id) {
        // Assign instance to the group
        try {
            if (group != null) {
                boolean addToGroup = addInstanceToGroup(Long.valueOf(id), group);
                if (!addToGroup) {
                    throw new CloudRuntimeException("Unable to assign Vm to the group " + group);
                }
            }
        } catch (Exception ex) {
            throw new CloudRuntimeException("Unable to assign Vm to the group " + group);
        }
    }

    private void requireUnqualifiedVmAllocation(long vmId, String operation) {
        for (VolumeVO volume : _volsDao.findByInstance(vmId)) {
            com.cloud.storage.VolumeAllocationPolicy.requireUnqualifiedLifecycle(volumeDetailsDao.listDetailsKeyPairs(volume.getId()), operation);
        }
    }

    private void validateAllocationOffering(DiskOffering offering, DataCenter zone) {
        Map<String, String> intent = com.cloud.storage.VolumeAllocationPolicy.requireCreationIntent(allocationDetailsDao.listDetailsKeyPairs(offering.getId()));
        if (!intent.isEmpty()) {
            if (offering.getEncrypt()) {
                throw new InvalidParameterValueException("ALLOCATION_OPERATION_UNSUPPORTED: encryption is not qualified with explicit allocation");
            }
            allocationService.validateCreateForOffering(intent, offering.getProvisioningType(), zone.getId(), null,
                    offering.getTagsArray(), offering.isUseLocalStorage(), null);
        }
    }

    private long verifyAndGetDiskSize(DiskOffering diskOffering, Long diskSize) {
        long size = 0l;
        if (diskOffering == null) {
            throw new InvalidParameterValueException("Specified disk offering cannot be found");
        }
        com.cloud.storage.VolumeAllocationPolicy.requireCreationIntent(allocationDetailsDao.listDetailsKeyPairs(diskOffering.getId()));
        if (diskOffering.isCustomized() && !diskOffering.isComputeOnly()) {
            if (diskSize == null) {
                throw new InvalidParameterValueException("This disk offering requires a custom size specified");
            }
            _volumeService.validateCustomDiskOfferingSizeRange(diskSize);
            size = diskSize * GiB_TO_BYTES;
        } else {
            size = diskOffering.getDiskSize();
        }
        _volumeService.validateVolumeSizeInBytes(size);
        return size;
    }

    @Override
    public boolean checkIfDynamicScalingCanBeEnabled(VirtualMachine vm, ServiceOffering offering, VirtualMachineTemplate template, Long zoneId) {
        boolean canEnableDynamicScaling = (vm != null ? vm.isDynamicallyScalable() : true) && offering.isDynamicScalingEnabled() && template.isDynamicallyScalable() && UserVmManager.EnableDynamicallyScaleVm.valueIn(zoneId);
        if (!canEnableDynamicScaling) {
            logger.info("VM cannot be configured to be dynamically scalable if any of the service offering's dynamic scaling property, template's dynamic scaling property or global setting is false");
        }

        return canEnableDynamicScaling;
    }

    /**
     * Configures the Root disk size via User`s custom parameters.
     * If the Service Offering has the Root Disk size field configured then the User`s root disk custom parameter is overwritten by the service offering.
     */
    protected long configureCustomRootDiskSize(Map<String, String> customParameters, VMTemplateVO template, HypervisorType hypervisorType, DiskOfferingVO rootDiskOffering) {
        verifyIfHypervisorSupportsRootdiskSizeOverride(hypervisorType);
        Long rootDiskSizeCustomParam = null;
        if (customParameters.containsKey(VmDetailConstants.ROOT_DISK_SIZE)) {
            rootDiskSizeCustomParam = NumbersUtil.parseLong(customParameters.get(VmDetailConstants.ROOT_DISK_SIZE), -1);
            if (rootDiskSizeCustomParam <= 0) {
                throw new InvalidParameterValueException("Root disk size should be a positive number.");
            }
        }
        long rootDiskSizeInBytes = verifyAndGetDiskSize(rootDiskOffering, rootDiskSizeCustomParam);
        if (rootDiskSizeInBytes > 0) { //if the size at DiskOffering is not zero then the Service Offering had it configured, it holds priority over the User custom size
            _volumeService.validateVolumeSizeInBytes(rootDiskSizeInBytes);
            long rootDiskSizeInGiB = rootDiskSizeInBytes / GiB_TO_BYTES;
            customParameters.put(VmDetailConstants.ROOT_DISK_SIZE, String.valueOf(rootDiskSizeInGiB));
            return rootDiskSizeInBytes;
        }

        if (customParameters.containsKey(VmDetailConstants.ROOT_DISK_SIZE)) {
            long rootDiskSize = NumbersUtil.parseLong(customParameters.get(VmDetailConstants.ROOT_DISK_SIZE), -1);
            if (rootDiskSize <= 0) {
                throw new InvalidParameterValueException("Root disk size should be a positive number.");
            }
            rootDiskSize = rootDiskSizeCustomParam * GiB_TO_BYTES;
            _volumeService.validateVolumeSizeInBytes(rootDiskSize);
            return rootDiskSize;
        } else {
            if (!MapUtils.isEmpty(customParameters) && !customParameters.containsKey("volumeId")){
                // For baremetal, size can be 0 (zero)
                Long templateSize = _templateDao.findById(template.getId()).getSize();
                if (templateSize != null) {
                    return templateSize;
                }
            }
        }
        return 0;
    }

    /**
     * Only KVM, XenServer and VMware supports rootdisksize override
     * @throws InvalidParameterValueException if the hypervisor does not support rootdisksize override
     */
    protected void verifyIfHypervisorSupportsRootdiskSizeOverride(HypervisorType hypervisorType) {
        if (!hypervisorType.isFunctionalitySupported(Functionality.RootDiskSizeOverride)) {
            throw new InvalidParameterValueException("Hypervisor " + hypervisorType + " does not support rootdisksize override");
        }
    }

    private List<NetworkVO> getNetworksWithSameNetworkDomainInDomains(List<NetworkVO> networkList, boolean checkSubDomains) {
        Set<String> uniqueNtwkDomains = networkList.stream().map(NetworkVO::getNetworkDomain).collect(Collectors.toSet());
        Set<Long> domainIdList = new HashSet<>();
        for (Network network : networkList) {
            domainIdList.add(network.getDomainId());
        }
        Set<Long> finalDomainIdSet = new HashSet<>(domainIdList);
        if (checkSubDomains) {
            for (Long domainId : domainIdList) {
                DomainVO domain = _domainDao.findById(domainId);
                List<Long> childDomainIds = _domainDao.getDomainChildrenIds(domain.getPath());
                finalDomainIdSet.addAll(childDomainIds);
            }
        }
        return _networkDao.listByNetworkDomainsAndDomainIds(uniqueNtwkDomains, finalDomainIdSet);
    }

    private List<NetworkVO> getNetworksForCheckUniqueHostName(List<NetworkVO> networkList) {
        List<NetworkVO> finalNetworkList;
        Set<String> uniqueNtwkDomains;
        switch (VmDistinctHostNameScope.value()) {
            case "global":
                uniqueNtwkDomains = networkList.stream().map(NetworkVO::getNetworkDomain).collect(Collectors.toSet());
                finalNetworkList = _networkDao.listByNetworkDomains(uniqueNtwkDomains);
                break;
            case "domain":
                finalNetworkList = getNetworksWithSameNetworkDomainInDomains(networkList, false);
                break;
            case "subdomain":
                finalNetworkList = getNetworksWithSameNetworkDomainInDomains(networkList, true);
                break;
            case "account":
                uniqueNtwkDomains = networkList.stream().map(NetworkVO::getNetworkDomain).collect(Collectors.toSet());
                Set<Long> accountIds = networkList.stream().map(Network::getAccountId).collect(Collectors.toSet());
                finalNetworkList = _networkDao.listByNetworkDomainsAndAccountIds(uniqueNtwkDomains, accountIds);
                break;
            default:
                Set<Long> vpcIds = networkList.stream().map(Network::getVpcId).filter(Objects::nonNull).collect(Collectors.toSet());
                finalNetworkList = new ArrayList<>(networkList);
                for (Long vpcId : vpcIds) {
                    finalNetworkList.addAll(_networkDao.listByVpc(vpcId));
                }
                break;
        }
        return finalNetworkList;
    }

    private Map<String, Set<Long>> getNetworkIdPerNetworkDomain(List<NetworkVO> networkList) {
        Map<String, Set<Long>> ntwkDomains = new HashMap<>();

        List<NetworkVO> updatedNetworkList = getNetworksForCheckUniqueHostName(networkList);
        for (Network network : updatedNetworkList) {
            String ntwkDomain = network.getNetworkDomain();
            Set<Long> ntwkIds;
            if (!ntwkDomains.containsKey(ntwkDomain)) {
                ntwkIds = new HashSet<>();
            } else {
                ntwkIds = ntwkDomains.get(ntwkDomain);
            }
            ntwkIds.add(network.getId());
            ntwkDomains.put(ntwkDomain, ntwkIds);
        }
        return ntwkDomains;
    }

    private void checkIfHostNameUniqueInNtwkDomain(String hostName, List<NetworkVO> networkList) {
        // Check that hostName is unique
        Map<String, Set<Long>> ntwkDomains = getNetworkIdPerNetworkDomain(networkList);
        for (Entry<String, Set<Long>> ntwkDomain : ntwkDomains.entrySet()) {
            for (Long ntwkId : ntwkDomain.getValue()) {
                // * get all vms hostNames in the network
                List<String> hostNames = _vmInstanceDao.listDistinctHostNames(ntwkId);
                // * verify that there are no duplicates
                if (hostNames.contains(hostName)) {
                    throw new InvalidParameterValueException("The vm with hostName " + hostName + " already exists in the network domain: " + ntwkDomain.getKey() + "; network="
                            + ((_networkModel.getNetwork(ntwkId) != null) ? _networkModel.getNetwork(ntwkId).getName() : "<unknown>"));
                }
            }
        }
    }

    private String generateHostName(String uuidName) {
        return _instance + "-" + uuidName;
    }

    private UserVmVO commitUserVm(final boolean isImport, final DataCenter zone, final Host host, final Host lastHost, VirtualMachineTemplate template, final String hostName, final String displayName, final Account owner,
                                  final Long diskOfferingId, final Long diskSize, final String userData, Long userDataId, String userDataDetails, final Boolean isDisplayVm, final String keyboard,
                                  final long accountId, final long userId, final ServiceOffering offering, final boolean isIso, final Long guestOsId, final String sshPublicKeys, final LinkedHashMap<String, List<NicProfile>> networkNicMap,
                                  final long id, final String instanceName, final String uuidName, final HypervisorType hypervisorType, final Map<String, String> customParameters,
                                  final Map<String, Map<Integer, String>> extraDhcpOptionMap, final Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap,
                                  final Map<String, String> userVmOVFPropertiesMap, final VirtualMachine.PowerState powerState, final boolean dynamicScalingEnabled, String vmType, final Long rootDiskOfferingId, final Long rootDiskKmsKeyId, String sshkeypairs,
                                  List<VmDiskInfo> dataDiskInfoList, Volume volume, Snapshot snapshot) throws InsufficientCapacityException {
        Long creationSourceOsId = guestOsId;
        if ("true".equals(customParameters.get("vm.creation.source"))) {
            String osUuid = customParameters.get("vm.creation.source.osuuid");
            GuestOSVO recordedOs = osUuid == null ? _guestOSDao.findOneByDisplayName("Other (64-bit)") : _guestOSDao.findByUuidIncludingRemoved(osUuid);
            if (recordedOs == null) { throw new InvalidParameterValueException("SOURCE_OS_INVALID: execution OS profile does not exist"); }
            creationSourceOsId = recordedOs.getId();
        }
        long selectedGuestOsId = creationSourceOsId != null ? creationSourceOsId : template.getGuestOSId();
        UserVmVO vm = new UserVmVO(id, instanceName, displayName, template.getId(), hypervisorType, selectedGuestOsId, offering.isOfferHA(),
                offering.getLimitCpuUse(), owner.getDomainId(), owner.getId(), userId, offering.getId(), userData, userDataId, userDataDetails, hostName);
        vm.setUuid(uuidName);
        vm.setDynamicallyScalable(dynamicScalingEnabled);
        if (!MapUtils.isEmpty(customParameters) && customParameters.containsKey("volumeId")){
            template = _templateDao.findByIdIncludingRemoved(template.getId());
        }
        if (_itMgr.isBlankInstance(template)) {
            vm.setUpdateParameters(false);
        }

        boolean creationFromSource = "true".equals(customParameters.get("vm.creation.source"));
        Map<String, String> details = template.getDetails();
        if (creationFromSource && details != null) {
            details = new HashMap<>(details);
            for (String key : java.util.Arrays.asList("UEFI", VmDetailConstants.ROOT_DISK_CONTROLLER, "kvm.guest.os.machine.type", PciTopologyProfile.PROFILE_KEY, PciTopologyProfile.VERSION_KEY,
                    "video.hardware", "video.ram", VmDetailConstants.TPM_VERSION, VmDetailConstants.BOOT_ORDER, "deploy.additional.iso")) { details.remove(key); }
        }
        if (details != null && !details.isEmpty()) {
            vm.details.putAll(details);
        }

        if (StringUtils.isNotBlank(sshPublicKeys)) {
            vm.setDetail(VmDetailConstants.SSH_PUBLIC_KEY, sshPublicKeys);
        }

        if (StringUtils.isNotBlank(sshkeypairs)) {
            vm.setDetail(VmDetailConstants.SSH_KEY_PAIR_NAMES, sshkeypairs);
        }

        if (keyboard != null && !keyboard.isEmpty()) {
            vm.setDetail(VmDetailConstants.KEYBOARD, keyboard);
        }

        if (!isImport && isIso) {
            vm.setIsoId(template.getId());
        }

        GuestOSVO guestOS = _guestOSDao.findById(selectedGuestOsId);
        long guestOSCategoryId = guestOS.getCategoryId();
        GuestOSCategoryVO guestOSCategory = _guestOSCategoryDao.findById(guestOSCategoryId);
        if (hypervisorType.equals(HypervisorType.VMware)) {
            updateVMDiskController(vm, customParameters, guestOS);
        }

        Long rootDiskSize = null;
        // custom root disk size, resizes base template to larger size
        if (customParameters.containsKey(VmDetailConstants.ROOT_DISK_SIZE) && !customParameters.containsKey("volumeId")) {
            // already verified for positive number
            rootDiskSize = Long.parseLong(customParameters.get(VmDetailConstants.ROOT_DISK_SIZE));

            VMTemplateVO templateVO = template instanceof VMTemplateVO ? (VMTemplateVO) template : null;
            if (templateVO == null && template != null && template.getId() > 0) {
                final boolean useRemovedTemplateLookup = isImport && isDefaultVmImportTemplate(template);
                templateVO = useRemovedTemplateLookup ? _templateDao.findByIdIncludingRemoved(template.getId()) : _templateDao.findById(template.getId());
            }
            if (templateVO == null) {
                InvalidParameterValueException ipve = new InvalidParameterValueException("Unable to look up template by id " + template.getId());
                ipve.add(VirtualMachine.class, vm.getUuid());
                throw ipve;
            }
            validateRootDiskResize(hypervisorType, rootDiskSize, templateVO, vm, customParameters);
        }

        if (isDisplayVm != null) {
            vm.setDisplayVm(isDisplayVm);
        } else {
            vm.setDisplayVm(true);
        }

        setVmRequiredFieldsForImport(isImport, vm, zone, hypervisorType, host, lastHost, powerState);

        setVncPasswordForKvmIfAvailable(customParameters, vm);

        Map<String, String> normalizedTpm = HypervisorType.KVM.equals(hypervisorType) && !isImport
                ? KvmTpmConfig.forCreation(creationFromSource ? Collections.emptyMap() : template.getDetails(), customParameters) : null;

        vm.setUserVmType(vmType);
        _vmDao.persist(vm);
        for (String key : customParameters.keySet()) {
            if(key.startsWith(com.cloud.storage.MigrationGuestConfigurationPolicy.PREFIX)) {
                if(!key.equals(com.cloud.storage.MigrationGuestConfigurationPolicy.PLAN)||hypervisorType!=HypervisorType.KVM||customParameters.get("volumeId")==null||CallContext.current().getCallingAccount().getType()!=Account.Type.ADMIN)throw new InvalidParameterValueException("GUEST_CONFIG_RESERVED_DETAILS");
                var guestPlan=com.cloud.storage.MigrationGuestConfigurationPolicy.parse(customParameters.get(key));
                com.cloud.storage.MigrationDiskControllerPolicy.chunks(key,com.cloud.storage.MigrationGuestConfigurationPolicy.canonical(guestPlan)).forEach(vm::setDetail);continue;
            }
            if (key.startsWith("migration.disk.controller.")) {
                if (!key.equals(com.cloud.storage.MigrationDiskControllerPolicy.PLAN)
                        || hypervisorType != HypervisorType.KVM
                        || customParameters.get("volumeId") == null
                        || CallContext.current().getCallingAccount().getType()
                                != Account.Type.ADMIN)
                    throw new InvalidParameterValueException("DISK_CONTROLLER_RESERVED_DETAILS");
                var plan =
                        com.cloud.storage.MigrationDiskControllerPolicy.parse(
                                customParameters.get(key));
                com.cloud.storage.MigrationDiskControllerPolicy.chunks(
                                key,
                                com.cloud.storage.MigrationDiskControllerPolicy.canonical(plan))
                        .forEach(vm::setDetail);
                continue;
            }

            // BIOS was explicitly passed as the boot type, so honour it
            if (key.equalsIgnoreCase(ApiConstants.BootType.BIOS.toString())) {
                vm.details.remove(ApiConstants.BootType.UEFI.toString());
                continue;
            }

            // Deploy as is, Don't care about the boot type or template settings
            if (key.equalsIgnoreCase(ApiConstants.BootType.UEFI.toString()) && template.isDeployAsIs()) {
                vm.details.remove(ApiConstants.BootType.UEFI.toString());
                continue;
            }

            // Keep template-level TPM setting as first priority.
            // If the template does not define it, we fallback to the deploy-time value.
            if (key.equalsIgnoreCase(VmDetailConstants.TPM_VERSION) && StringUtils.isNotBlank(vm.getDetail(VmDetailConstants.TPM_VERSION))) {
                continue;
            }

            if (!hypervisorType.equals(HypervisorType.KVM)) {
                if (key.equalsIgnoreCase(VmDetailConstants.IOTHREADS)) {
                    vm.details.remove(VmDetailConstants.IOTHREADS);
                    continue;
                }
                if (key.equalsIgnoreCase(VmDetailConstants.IO_POLICY)) {
                    vm.details.remove(VmDetailConstants.IO_POLICY);
                    continue;
                }
            }

            if (key.equalsIgnoreCase(VmDetailConstants.CPU_NUMBER) ||
                    key.equalsIgnoreCase(VmDetailConstants.CPU_SPEED) ||
                    key.equalsIgnoreCase(VmDetailConstants.MEMORY)) {
                // handle double byte strings.
                vm.setDetail(key, Integer.toString(Integer.parseInt(customParameters.get(key))));
            } else {
                vm.setDetail(key, customParameters.get(key));
            }
        }
        if (normalizedTpm != null) {
            vm.details.keySet().removeIf(KvmTpmConfig::isKey);
            normalizedTpm.forEach((key, value) -> {
                if (KvmTpmConfig.isKey(key)) { vm.setDetail(key, value); }
            });
        }
        if (HypervisorType.KVM.equals(hypervisorType)) { normalizeVmResourceDetails(vm.details, offering); }
        vm.setDetail(VmDetailConstants.DEPLOY_VM, "true");

        persistVMDeployAsIsProperties(vm, userVmOVFPropertiesMap);

        List<String> hiddenDetails = new ArrayList<>();
        if (customParameters.containsKey(VmDetailConstants.NAME_ON_HYPERVISOR)) {
            hiddenDetails.add(VmDetailConstants.NAME_ON_HYPERVISOR);
        }
        for (String protectedKey : vm.details.keySet())
            if ((protectedKey.startsWith("migration.disk.controller.")||protectedKey.startsWith("migration.guest.config.")))
                hiddenDetails.add(protectedKey);
        _vmDao.saveDetails(vm, hiddenDetails);
        if (!isImport) {
            logger.debug("Allocating in the DB for vm");
            DataCenterDeployment plan = new DataCenterDeployment(zone.getId());

            List<String> computeTags = new ArrayList<String>();
            computeTags.add(offering.getHostTag());

            List<String> rootDiskTags = new ArrayList<String>();
            DiskOfferingVO rootDiskOfferingVO = _diskOfferingDao.findById(rootDiskOfferingId);
            rootDiskTags.add(rootDiskOfferingVO.getTags());

            orchestrateVirtualMachineCreate(vm, guestOSCategory, computeTags, rootDiskTags, plan, rootDiskSize, template, hostName, displayName, owner,
                    diskOfferingId, diskSize, offering, isIso,networkNicMap, hypervisorType, customParameters, extraDhcpOptionMap, dataDiskTemplateToDiskOfferingMap,
                    rootDiskOfferingId, rootDiskKmsKeyId, dataDiskInfoList, volume, snapshot);

        }
        CallContext.current().setEventDetails("Vm Id: " + vm.getUuid());

        if (!isImport) {
            if (!offering.isDynamic()) {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_CREATE, accountId, zone.getId(), vm.getId(), vm.getHostName(), offering.getId(), template.getId(),
                        hypervisorType.toString(), VirtualMachine.class.getName(), vm.getUuid(), vm.isDisplayVm());
            } else {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_CREATE, accountId, zone.getId(), vm.getId(), vm.getHostName(), offering.getId(), template.getId(),
                        hypervisorType.toString(), VirtualMachine.class.getName(), vm.getUuid(), customParameters, vm.isDisplayVm());
            }

            try {
                //Update Resource Count for the given account
                boolean countDisplayFalseInResourceCount = VALIDATION_VM.equals(vm.getUserVmType()) && EnforceResourceLimitOnValidationVm.valueIn(accountId);
                resourceCountIncrement(accountId, isDisplayVm, offering, template, countDisplayFalseInResourceCount);
            } catch (CloudRuntimeException cre) {
                ArrayList<ExceptionProxyObject> epoList =  cre.getIdProxyList();
                if (epoList == null || !epoList.stream().anyMatch( e -> e.getUuid().equals(vm.getUuid()))) {
                    cre.addProxyObject(vm.getUuid(), ApiConstants.VIRTUAL_MACHINE_ID);
                }
                throw cre;
            }
        }
        return vm;
    }

    private void orchestrateVirtualMachineCreate(UserVmVO vm, GuestOSCategoryVO guestOSCategory, List<String> computeTags, List<String> rootDiskTags, DataCenterDeployment plan, Long rootDiskSize, VirtualMachineTemplate template, String hostName, String displayName, Account owner,
                                        Long diskOfferingId, Long diskSize,
                                        ServiceOffering offering, boolean isIso, LinkedHashMap<String, List<NicProfile>> networkNicMap,
                                        HypervisorType hypervisorType,
                                        Map<String, String> customParameters, Map<String, Map<Integer, String>> extraDhcpOptionMap, Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap,
                                        Long rootDiskOfferingId, Long rootDiskKmsKeyId, List<VmDiskInfo> dataDiskInfoList, Volume volume, Snapshot snapshot) throws InsufficientCapacityException{
        try {
            if (isIso) {
                _orchSrvc.createVirtualMachineFromScratch(vm.getUuid(), Long.toString(owner.getAccountId()), vm.getIsoId().toString(), hostName, displayName,
                        hypervisorType.name(), guestOSCategory.getName(), offering.getCpu(), offering.getSpeed(), offering.getRamSize(), customParameters, diskSize, computeTags, rootDiskTags,
                        networkNicMap, plan, extraDhcpOptionMap, rootDiskOfferingId, rootDiskKmsKeyId, dataDiskInfoList, volume, snapshot);
            } else {
                _orchSrvc.createVirtualMachine(vm.getUuid(), Long.toString(owner.getAccountId()), Long.toString(template.getId()), hostName, displayName, hypervisorType.name(),
                        offering.getCpu(), offering.getSpeed(), offering.getRamSize(), customParameters, diskSize, computeTags, rootDiskTags, networkNicMap, plan, rootDiskSize, extraDhcpOptionMap,
                        dataDiskTemplateToDiskOfferingMap, diskOfferingId, rootDiskOfferingId, rootDiskKmsKeyId, dataDiskInfoList, volume, snapshot);
            }

            Object storageSelection = CallContext.current().getContextParameter(com.cloud.storage.VmStorageSelectionManager.Selection.class);
            if (storageSelection instanceof com.cloud.storage.VmStorageSelectionManager.Selection) {
                storageSelectionService.bind(_vmDao.findById(vm.getId()), ((com.cloud.storage.VmStorageSelectionManager.Selection) storageSelection).getPools());
            }

            if (logger.isDebugEnabled()) {
                logger.debug("Successfully allocated DB entry for " + vm);
            }
        } catch (CloudRuntimeException cre) {
            ArrayList<ExceptionProxyObject> epoList = cre.getIdProxyList();
            if (epoList == null || !epoList.stream().anyMatch(e -> e.getUuid().equals(vm.getUuid()))) {
                cre.addProxyObject(vm.getUuid(), ApiConstants.VIRTUAL_MACHINE_ID);

            }
            throw cre;
        } catch (InsufficientCapacityException ice) {
            ArrayList idList = ice.getIdProxyList();
            if (idList == null || !idList.stream().anyMatch(i -> i.equals(vm.getUuid()))) {
                ice.addProxyObject(vm.getUuid());
            }
            throw ice;
        }
    }

    protected void setVmRequiredFieldsForImport(boolean isImport, UserVmVO vm, DataCenter zone, HypervisorType hypervisorType,
                                                Host host, Host lastHost, VirtualMachine.PowerState powerState) {
        if (isImport) {
            vm.setDataCenterId(zone.getId());
            if (List.of(HypervisorType.VMware, HypervisorType.KVM).contains(hypervisorType) && host != null) {
                vm.setHostId(host.getId());
            }
            if (lastHost != null) {
                vm.setLastHostId(lastHost.getId());
            }
            vm.setPowerState(powerState);
            if (powerState == VirtualMachine.PowerState.PowerOn) {
                vm.setState(State.Running);
            }
        }
    }

    private void updateVMDiskController(UserVmVO vm, Map<String, String> customParameters, GuestOSVO guestOS) {
        // If hypervisor is vSphere and OS is OS X, set special settings.
        if (guestOS.getDisplayName().toLowerCase().contains("apple mac os")) {
            vm.setDetail(VmDetailConstants.SMC_PRESENT, "TRUE");
            vm.setDetail(VmDetailConstants.ROOT_DISK_CONTROLLER, "scsi");
            vm.setDetail(VmDetailConstants.DATA_DISK_CONTROLLER, "scsi");
            vm.setDetail(VmDetailConstants.FIRMWARE, "efi");
            logger.info("guestOS is OSX : overwrite root disk controller to scsi, use smc and efi");
        } else {
            String rootDiskControllerSetting = customParameters.get(VmDetailConstants.ROOT_DISK_CONTROLLER);
            String dataDiskControllerSetting = customParameters.get(VmDetailConstants.DATA_DISK_CONTROLLER);
            if (StringUtils.isNotEmpty(rootDiskControllerSetting)) {
                vm.setDetail(VmDetailConstants.ROOT_DISK_CONTROLLER, rootDiskControllerSetting);
            }

            if (StringUtils.isNotEmpty(dataDiskControllerSetting)) {
                vm.setDetail(VmDetailConstants.DATA_DISK_CONTROLLER, dataDiskControllerSetting);
            }

            // Don't override if VM already has root/data disk controller detail
            if (vm.getDetail(VmDetailConstants.ROOT_DISK_CONTROLLER) == null) {
                String vmwareRootDiskControllerTypeFromSetting = StringUtils.defaultIfEmpty(_configDao.getValue(Config.VmwareRootDiskControllerType.key()),
                        Config.VmwareRootDiskControllerType.getDefaultValue());
                vm.setDetail(VmDetailConstants.ROOT_DISK_CONTROLLER, vmwareRootDiskControllerTypeFromSetting);
            }

            if (vm.getDetail(VmDetailConstants.DATA_DISK_CONTROLLER) == null) {
                String finalRootDiskController = vm.getDetail(VmDetailConstants.ROOT_DISK_CONTROLLER);
                // Set the data disk controller detail same as the final scsi root disk controller if VM doesn't have data disk controller detail
                // This is to ensure the disk controller is available for the data disks, as all the SCSI controllers are created with same controller type
                String scsiControllerPattern = "(?i)\\b(scsi|lsilogic|lsilogicsas|lsisas1068|buslogic|pvscsi)\\b";
                if (finalRootDiskController.matches(scsiControllerPattern)) {
                    logger.info(String.format("Data disk controller was not defined, but root disk is using SCSI controller [%s]." +
                            "To ensure disk controllers are available for the data disks, the data disk controller is updated to match the root disk controller.", finalRootDiskController));
                    vm.setDetail(VmDetailConstants.DATA_DISK_CONTROLLER, finalRootDiskController);
                } else {
                    logger.info("Data disk controller was not defined; defaulting to 'osdefault'.");
                    vm.setDetail(VmDetailConstants.DATA_DISK_CONTROLLER, "osdefault");
                }
            }
        }
    }

    /**
     * take the properties and set them on the vm.
     * consider should we be complete, and make sure all default values are copied as well if known?
     * I.E. iterate over the template details as well to copy any that are not defined yet.
     */
    private void persistVMDeployAsIsProperties(UserVmVO vm, Map<String, String> userVmOVFPropertiesMap) {
        if (MapUtils.isNotEmpty(userVmOVFPropertiesMap)) {
            for (String key : userVmOVFPropertiesMap.keySet()) {
                String detailKey = key;
                String value = userVmOVFPropertiesMap.get(key);

                // Sanitize boolean values to expected format and encrypt passwords
                if (StringUtils.isNotBlank(value)) {
                    if (value.equalsIgnoreCase("True")) {
                        value = "True";
                    } else if (value.equalsIgnoreCase("False")) {
                        value = "False";
                    } else {
                        OVFPropertyTO propertyTO = templateDeployAsIsDetailsDao.findPropertyByTemplateAndKey(vm.getTemplateId(), key);
                        if (propertyTO != null && propertyTO.isPassword()) {
                            value = DBEncryptionUtil.encrypt(value);
                        }
                    }
                } else if (value == null) {
                    value = "";
                }
                if (logger.isTraceEnabled()) {
                    logger.trace(String.format("setting property '%s' as '%s' with value '%s'", key, detailKey, value));
                }
                UserVmDeployAsIsDetailVO detail = new UserVmDeployAsIsDetailVO(vm.getId(), detailKey, value);
                userVmDeployAsIsDetailsDao.persist(detail);
            }
        }
    }

    private UserVmVO commitUserVm(final DataCenter zone, final VirtualMachineTemplate template, final String hostName, final String displayName, final Account owner,
                                  final Long diskOfferingId, final Long diskSize, final String userData, Long userDataId, String userDataDetails, final Account caller, final Boolean isDisplayVm, final String keyboard,
                                  final long accountId, final long userId, final ServiceOfferingVO offering, final boolean isIso, final String sshPublicKeys, final LinkedHashMap<String, List<NicProfile>> networkNicMap,
                                  final long id, final String instanceName, final String uuidName, final HypervisorType hypervisorType, final Map<String, String> customParameters, final Map<String,
                                  Map<Integer, String>> extraDhcpOptionMap, final Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap,
                                  Map<String, String> userVmOVFPropertiesMap, final boolean dynamicScalingEnabled, String vmType, final Long rootDiskOfferingId, final Long rootDiskKmsKeyId, String sshkeypairs,
                                  List<VmDiskInfo> dataDiskInfoList, Volume volume, Snapshot snapshot) throws InsufficientCapacityException {
        Long guestOsId = getGuestOsIdIfNeeded(template);
        DeployIsoSelection selection = (DeployIsoSelection) CallContext.current().getContextParameter(DeployIsoSelection.class);
        if (selection == null) {
        return commitUserVm(false, zone, null, null, template, hostName, displayName, owner,
                diskOfferingId, diskSize, userData, userDataId, userDataDetails, isDisplayVm, keyboard,
                accountId, userId, offering, isIso, guestOsId, sshPublicKeys, networkNicMap,
                id, instanceName, uuidName, hypervisorType, customParameters,
                extraDhcpOptionMap, dataDiskTemplateToDiskOfferingMap,
                userVmOVFPropertiesMap, null, dynamicScalingEnabled, vmType, rootDiskOfferingId, rootDiskKmsKeyId, sshkeypairs, dataDiskInfoList, volume, snapshot);
        }
        if (!isIso || selection.primaryId != template.getId()) {
            throw new InvalidParameterValueException("Additional ISO selection does not match deployment source");
        }
        return Transaction.execute((TransactionCallbackWithException<UserVmVO, InsufficientCapacityException>) status -> {
            UserVmVO created = commitUserVm(false, zone, null, null, template, hostName, displayName, owner,
                    diskOfferingId, diskSize, userData, userDataId, userDataDetails, isDisplayVm, keyboard,
                    accountId, userId, offering, isIso, guestOsId, sshPublicKeys, networkNicMap,
                    id, instanceName, uuidName, hypervisorType, customParameters,
                    extraDhcpOptionMap, dataDiskTemplateToDiskOfferingMap,
                    userVmOVFPropertiesMap, null, dynamicScalingEnabled, vmType, rootDiskOfferingId, rootDiskKmsKeyId, sshkeypairs, dataDiskInfoList, volume, snapshot);
            int slot = TemplateManager.CDROM_PRIMARY_DEVICE_SEQ + 1;
            for (Long isoId : selection.additionalIds) {
                deployIsoMapDao.persist(new VmIsoMapVO(created.getId(), isoId, slot++));
            }
            created.setDetail(VmDetailConstants.BOOT_ORDER, "cdrom");
            created.setDetail("deploy.additional.iso", "true");
            _vmDao.saveDetails(created);
            return created;
        });
    }

    protected Long getGuestOsIdIfNeeded(VirtualMachineTemplate template) {
        Object volumeGuestOsId = CallContext.current().getContextParameter(DeployVMVolumeCmd.class);
        if (volumeGuestOsId instanceof Long) {
            return (Long) volumeGuestOsId;
        }
        if (!_itMgr.isBlankInstanceDefaultTemplate(template)) {
            return null;
        }
        Object obj = CallContext.current().getContextParameter(ApiConstants.OS_ID);
        if (!(obj instanceof GuestOS)) {
            return null;
        }
        return ((GuestOS)obj).getId();
    }

    public void validateRootDiskResize(final HypervisorType hypervisorType, Long rootDiskSize, VMTemplateVO templateVO, UserVmVO vm, final Map<String, String> customParameters) throws InvalidParameterValueException
    {
        // rootdisksize must be larger than template.
        boolean isIso = ImageFormat.ISO == templateVO.getFormat();
        long templateSize = getTemplateSizeForValidation(templateVO);
        if ((rootDiskSize << 30) < templateSize) {
            String error = String.format("Unsupported: rootdisksize override (%s GB) is smaller than template size %s", rootDiskSize, toHumanReadableSize(templateSize));
            logger.error(error);
            throw new InvalidParameterValueException(error);
        } else if ((rootDiskSize << 30) > templateSize) {
            if (hypervisorType == HypervisorType.VMware && (vm.getDetails() == null || vm.getDetails().get(VmDetailConstants.ROOT_DISK_CONTROLLER) == null)) {
                logger.warn("If Root disk controller parameter is not overridden, then Root disk resize may fail because current Root disk controller value is NULL.");
            } else if (hypervisorType == HypervisorType.VMware && vm.getDetails().get(VmDetailConstants.ROOT_DISK_CONTROLLER).toLowerCase().contains("ide") && !isIso) {
                String error = String.format("Found unsupported root disk controller [%s].", vm.getDetails().get(VmDetailConstants.ROOT_DISK_CONTROLLER));
                logger.error(error);
                throw new InvalidParameterValueException(error);
            } else {
                logger.debug("Rootdisksize override validation successful. Template root disk size " + toHumanReadableSize(templateSize) + " Root disk size specified " + rootDiskSize + " GB");
            }
        } else {
            logger.debug("Root disk size specified is " + toHumanReadableSize(rootDiskSize << 30) + " and Template root disk size is " + toHumanReadableSize(templateSize) + ". Both are equal so no need to override");
            customParameters.remove(VmDetailConstants.ROOT_DISK_SIZE);
        }
    }


    @Override
    public void generateUsageEvent(VirtualMachine vm, boolean isDisplay, String eventType){
        ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
        if (!serviceOffering.isDynamic()) {
            UsageEventUtils.publishUsageEvent(eventType, vm.getAccountId(), vm.getDataCenterId(), vm.getId(),
                    vm.getHostName(), serviceOffering.getId(), vm.getTemplateId(), vm.getHypervisorType().toString(),
                    VirtualMachine.class.getName(), vm.getUuid(), isDisplay);
        }
        else {
            Map<String, String> customParameters = new HashMap<String, String>();
            customParameters.put(UsageEventVO.DynamicParameters.cpuNumber.name(), serviceOffering.getCpu().toString());
            customParameters.put(UsageEventVO.DynamicParameters.cpuSpeed.name(), serviceOffering.getSpeed().toString());
            customParameters.put(UsageEventVO.DynamicParameters.memory.name(), serviceOffering.getRamSize().toString());
            UsageEventUtils.publishUsageEvent(eventType, vm.getAccountId(), vm.getDataCenterId(), vm.getId(),
                    vm.getHostName(), serviceOffering.getId(), vm.getTemplateId(), vm.getHypervisorType().toString(),
                    VirtualMachine.class.getName(), vm.getUuid(), customParameters, isDisplay);
        }
    }

    @Override
    public void collectVmNetworkStatistics (final UserVm userVm) {
        if (!userVm.getHypervisorType().equals(HypervisorType.KVM)) {
            return;
        }
        logger.debug("Collect vm network statistics from host before stopping Vm");
        long hostId = userVm.getHostId();
        List<String> vmNames = new ArrayList<String>();
        vmNames.add(userVm.getInstanceName());
        final HostVO host = _hostDao.findById(hostId);
        Account account = _accountMgr.getAccount(userVm.getAccountId());

        GetVmNetworkStatsAnswer networkStatsAnswer = null;
        try {
            networkStatsAnswer = (GetVmNetworkStatsAnswer) _agentMgr.easySend(hostId, new GetVmNetworkStatsCommand(vmNames, host.getGuid(), host.getName()));
        } catch (Exception e) {
            logger.warn("Error while collecting network stats for vm: {} from host: {}", userVm, host, e);
            return;
        }
        if (networkStatsAnswer != null) {
            if (!networkStatsAnswer.getResult()) {
                logger.warn("Error while collecting network stats vm: {} from host: {}; details: {}", userVm, host, networkStatsAnswer.getDetails());
                return;
            }
            try {
                final GetVmNetworkStatsAnswer networkStatsAnswerFinal = networkStatsAnswer;
                Transaction.execute(new TransactionCallbackNoReturn() {
                    @Override
                    public void doInTransactionWithoutResult(TransactionStatus status) {
                        HashMap<String, List<VmNetworkStatsEntry>> vmNetworkStatsByName = networkStatsAnswerFinal.getVmNetworkStatsMap();
                        if (vmNetworkStatsByName == null) {
                            return;
                        }
                        List<VmNetworkStatsEntry> vmNetworkStats = vmNetworkStatsByName.get(userVm.getInstanceName());
                        if (vmNetworkStats == null) {
                            return;
                        }

                        List<String> macAddresses = new ArrayList<>(vmNetworkStats.size());
                        for (VmNetworkStatsEntry entry : vmNetworkStats) {
                            macAddresses.add(entry.getMacAddress());
                        }
                        Map<String, NicVO> nicsByMac = new HashMap<>();
                        for (NicVO nic : _nicDao.listByMacAddresses(macAddresses)) {
                            nicsByMac.put(nic.getMacAddress(), nic);
                        }

                        Set<Long> networkIds = new HashSet<>();
                        for (NicVO nic : nicsByMac.values()) {
                            networkIds.add(nic.getNetworkId());
                        }
                        Map<Long, List<VlanVO>> vlansByNetwork = new HashMap<>();
                        for (VlanVO vlan : _vlanDao.listVlansByNetworkIds(new ArrayList<>(networkIds))) {
                            vlansByNetwork.computeIfAbsent(vlan.getNetworkId(), k -> new ArrayList<>()).add(vlan);
                        }

                        for (VmNetworkStatsEntry vmNetworkStat:vmNetworkStats) {
                            NicVO nic = nicsByMac.get(vmNetworkStat.getMacAddress());
                            if (nic == null) {
                                logger.warn("Unable to find nic for mac " + vmNetworkStat.getMacAddress());
                                continue;
                            }
                            List<VlanVO> vlan = vlansByNetwork.get(nic.getNetworkId());
                            if (vlan == null || vlan.size() == 0 || vlan.get(0).getVlanType() != VlanType.DirectAttached)
                            {
                                break; // only get network statistics for DirectAttached network (shared networks in Basic zone and Advanced zone with/without SG)
                            }
                            UserStatisticsVO previousvmNetworkStats = _userStatsDao.findBy(userVm.getAccountId(), userVm.getDataCenterId(), nic.getNetworkId(), nic.getIPv4Address(), userVm.getId(), "UserVm");
                            if (previousvmNetworkStats == null) {
                                previousvmNetworkStats = new UserStatisticsVO(userVm.getAccountId(), userVm.getDataCenterId(),nic.getIPv4Address(), userVm.getId(), "UserVm", nic.getNetworkId());
                                _userStatsDao.persist(previousvmNetworkStats);
                            }
                            UserStatisticsVO vmNetworkStat_lock = _userStatsDao.lock(userVm.getAccountId(), userVm.getDataCenterId(), nic.getNetworkId(), nic.getIPv4Address(), userVm.getId(), "UserVm");

                            if ((vmNetworkStat.getBytesSent() == 0) && (vmNetworkStat.getBytesReceived() == 0)) {
                                logger.debug("bytes sent and received are all 0. Not updating user_statistics");
                                continue;
                            }

                            if (vmNetworkStat_lock == null) {
                                logger.warn("unable to find vm network stats from host for account: {} with vm: {} and nic: {}", account, userVm, nic);
                                continue;
                            }

                            if (previousvmNetworkStats != null
                                    && ((previousvmNetworkStats.getCurrentBytesSent() != vmNetworkStat_lock.getCurrentBytesSent())
                                            || (previousvmNetworkStats.getCurrentBytesReceived() != vmNetworkStat_lock.getCurrentBytesReceived()))) {
                                logger.debug("vm network stats changed from the time GetNmNetworkStatsCommand was sent. " +
                                        "Ignoring current answer. Host: " + host  + " . VM: " + vmNetworkStat.getVmName() +
                                        " Sent(Bytes): " + toHumanReadableSize(vmNetworkStat.getBytesSent()) + " Received(Bytes): " + toHumanReadableSize(vmNetworkStat.getBytesReceived()));
                                continue;
                            }

                            if (vmNetworkStat_lock.getCurrentBytesSent() > vmNetworkStat.getBytesSent()) {
                                if (logger.isDebugEnabled()) {
                                   logger.debug("Sent # of bytes that's less than the last one.  Assuming something went wrong and persisting it. Host: {} . VM: {} Reported: {} Stored: {}",
                                           host, vmNetworkStat.getVmName(), toHumanReadableSize(vmNetworkStat.getBytesSent()), toHumanReadableSize(vmNetworkStat_lock.getCurrentBytesSent()));
                                }
                                vmNetworkStat_lock.setNetBytesSent(vmNetworkStat_lock.getNetBytesSent() + vmNetworkStat_lock.getCurrentBytesSent());
                            }
                            vmNetworkStat_lock.setCurrentBytesSent(vmNetworkStat.getBytesSent());

                            if (vmNetworkStat_lock.getCurrentBytesReceived() > vmNetworkStat.getBytesReceived()) {
                                if (logger.isDebugEnabled()) {
                                    logger.debug("Received # of bytes that's less than the last one.  Assuming something went wrong and persisting it. Host: {} . VM: {} Reported: {} Stored: {}",
                                            host, vmNetworkStat.getVmName(), toHumanReadableSize(vmNetworkStat.getBytesReceived()), toHumanReadableSize(vmNetworkStat_lock.getCurrentBytesReceived()));
                                }
                                vmNetworkStat_lock.setNetBytesReceived(vmNetworkStat_lock.getNetBytesReceived() + vmNetworkStat_lock.getCurrentBytesReceived());
                            }
                            vmNetworkStat_lock.setCurrentBytesReceived(vmNetworkStat.getBytesReceived());

                            if (! _dailyOrHourly) {
                                //update agg bytes
                                vmNetworkStat_lock.setAggBytesReceived(vmNetworkStat_lock.getNetBytesReceived() + vmNetworkStat_lock.getCurrentBytesReceived());
                                vmNetworkStat_lock.setAggBytesSent(vmNetworkStat_lock.getNetBytesSent() + vmNetworkStat_lock.getCurrentBytesSent());
                            }

                            _userStatsDao.update(vmNetworkStat_lock.getId(), vmNetworkStat_lock);
                        }
                    }
                });
            } catch (Exception e) {
                logger.warn("Unable to update vm network statistics for vm: {} from host: {}", userVm, host, e);
            }
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CREATE, eventDescription = "deploying Vm", async = true)
    public UserVm startVirtualMachine(DeployVMCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException, ConcurrentOperationException, ResourceAllocationException {
        long vmId = cmd.getEntityId();
        if (!cmd.getStartVm() || cmd.isBlankInstance()) {
            return getUserVm(vmId);
        }
        Long podId = null;
        Long clusterId = null;
        Long hostId = cmd.getHostId();
        Map<VirtualMachineProfile.Param, Object> additionalParams =  new HashMap<>();
        Map<Long, DiskOffering> diskOfferingMap = cmd.getDataDiskTemplateToDiskOfferingMap();
        if (cmd instanceof DeployVMCmdByAdmin) {
            DeployVMCmdByAdmin adminCmd = (DeployVMCmdByAdmin)cmd;
            podId = adminCmd.getPodId();
            clusterId = adminCmd.getClusterId();
        }
        VMInstanceDetailVO uefiDetail = vmInstanceDetailsDao.findDetail(cmd.getEntityId(), ApiConstants.BootType.UEFI.toString());
        if (uefiDetail != null) {
            addVmUefiBootOptionsToParams(additionalParams, uefiDetail.getName(), uefiDetail.getValue());
        }
        if (cmd.getBootIntoSetup() != null) {
            additionalParams.put(VirtualMachineProfile.Param.BootIntoSetup, cmd.getBootIntoSetup());
        }
        VMInstanceDetailVO tpmDetail = vmInstanceDetailsDao.findDetail(cmd.getEntityId(), ApiConstants.TPM_VERSION);
        if (tpmDetail != null){
            additionalParams.put(VirtualMachineProfile.Param.TpmVersion, tpmDetail.getValue());
        }

        if (!"mold".equals(cmd.getPasswordManagement()) && StringUtils.isNotBlank(cmd.getPassword())) {
            additionalParams.put(VirtualMachineProfile.Param.VmPassword, cmd.getPassword());
        }

        UserVm userVm = startVirtualMachine(vmId, podId, clusterId, hostId, diskOfferingMap, additionalParams, cmd.getDeploymentPlanner());
        if ("mold".equals(cmd.getPasswordManagement())) {
            ConsoleBootstrap.result(vmInstanceDetailsDao, userVm);
        }
        publishVmLifecycleMessageBus(userVm, null, VirtualMachine.State.Running);
        return userVm;
    }

    private UserVm startVirtualMachine(long vmId, Long podId, Long clusterId, Long hostId, Map<Long, DiskOffering> diskOfferingMap
            , Map<VirtualMachineProfile.Param, Object> additonalParams, String deploymentPlannerToUse)
            throws ResourceUnavailableException,
            InsufficientCapacityException, ConcurrentOperationException, ResourceAllocationException {
        UserVmVO vm = _vmDao.findById(vmId);
        Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> vmParamPair = null;

        try {
            vmParamPair = startVirtualMachine(vmId, podId, clusterId, hostId, additonalParams, deploymentPlannerToUse);
            vm = vmParamPair.first();

            // At this point VM should be in "Running" state
            UserVmVO tmpVm = _vmDao.findById(vm.getId());
            if (!tmpVm.getState().equals(State.Running)) {
                // Some other thread changed state of VM, possibly vmsync
                logger.error("VM " + tmpVm + " unexpectedly went to " + tmpVm.getState() + " state");
                throw new ConcurrentOperationException("Failed to deploy VM "+vm);
            }

            try {
                if (!diskOfferingMap.isEmpty()) {
                    List<VolumeVO> vols = _volsDao.findByInstance(tmpVm.getId());
                    for (VolumeVO vol : vols) {
                        if (vol.getVolumeType() == Volume.Type.DATADISK) {
                            DiskOffering doff =  _entityMgr.findById(DiskOffering.class, vol.getDiskOfferingId());
                            _volService.resizeVolumeOnHypervisor(vol.getId(), doff.getDiskSize(), tmpVm.getHostId(), vm.getInstanceName());
                        }
                    }
                }
            }
            catch (Exception e) {
                logger.fatal("Unable to resize the data disk for vm {} due to {}", vm, e.getMessage(), e);
            }

        } finally {
            updateVmStateForFailedVmCreation(vm.getId(), hostId);
        }

        // Check that the password was passed in and is valid
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
        if (template.isEnablePassword()) {
            // this value is not being sent to the backend; need only for api
            // display purposes
            vm.setPassword((String)vmParamPair.second().get(VirtualMachineProfile.Param.VmPassword));
        }

        return vm;
    }

    private void addUserVMCmdlineArgs(Long vmId, VirtualMachineProfile profile, DeployDestination dest, StringBuilder buf) {
        UserVmVO vm = _vmDao.findById(vmId);
        buf.append(" template=domP");
        buf.append(" name=").append(profile.getHostName());
        buf.append(" type=").append(vm.getUserVmType());
        for (NicProfile nic : profile.getNics()) {
            int deviceId = nic.getDeviceId();
            if (nic.getIPv4Address() == null) {
                buf.append(" eth").append(deviceId).append("ip=").append("0.0.0.0");
                buf.append(" eth").append(deviceId).append("mask=").append("0.0.0.0");
            } else {
                buf.append(" eth").append(deviceId).append("ip=").append(nic.getIPv4Address());
                buf.append(" eth").append(deviceId).append("mask=").append(nic.getIPv4Netmask());
            }

            if (nic.isDefaultNic()) {
                buf.append(" gateway=").append(nic.getIPv4Gateway());
            }

            if (nic.getTrafficType() == TrafficType.Management) {
                String mgmt_cidr = _configDao.getValue(Config.ManagementNetwork.key());
                if (NetUtils.isValidIp4Cidr(mgmt_cidr)) {
                    buf.append(" mgmtcidr=").append(mgmt_cidr);
                }
                buf.append(" localgw=").append(dest.getPod().getGateway());
            }
        }
        DataCenterVO dc = _dcDao.findById(profile.getVirtualMachine().getDataCenterId());
        buf.append(" internaldns1=").append(dc.getInternalDns1());
        if (dc.getInternalDns2() != null) {
            buf.append(" internaldns2=").append(dc.getInternalDns2());
        }
        buf.append(" dns1=").append(dc.getDns1());
        if (dc.getDns2() != null) {
            buf.append(" dns2=").append(dc.getDns2());
        }
        logger.info("cmdline details: "+ buf);
    }

    @Override
    public boolean finalizeVirtualMachineProfile(VirtualMachineProfile profile, DeployDestination dest, ReservationContext context) {
        UserVmVO vm = _vmDao.findById(profile.getId());
        Map<String, String> details = vmInstanceDetailsDao.listDetailsKeyPairs(vm.getId());
        vm.setDetails(details);
        StringBuilder buf = profile.getBootArgsBuilder();
        if (CKS_NODE.equals(vm.getUserVmType()) || SHAREDFSVM.equals(vm.getUserVmType())) {
            addUserVMCmdlineArgs(vm.getId(), profile, dest, buf);
        }
        // add userdata info into vm profile
        Nic defaultNic = _networkModel.getDefaultNic(vm.getId());
        if(defaultNic != null) {
            Network network = _networkModel.getNetwork(defaultNic.getNetworkId());
            if (_networkModel.isSharedNetworkWithoutServices(network.getId())) {
                final String serviceOffering = serviceOfferingDao.findByIdIncludingRemoved(vm.getId(), vm.getServiceOfferingId()).getDisplayText();
                boolean isWindows = _guestOSCategoryDao.findById(_guestOSDao.findById(vm.getGuestOSId()).getCategoryId()).getName().equalsIgnoreCase("Windows");
                String destHostname = VirtualMachineManager.getHypervisorHostname(dest.getHost() != null ? dest.getHost().getName() : "");
                List<String[]> vmData = _networkModel.generateVmData(vm.getUserData(), vm.getUserDataDetails(), serviceOffering, vm.getDataCenterId(), vm.getInstanceName(), vm.getHostName(), vm.getId(),
                        vm.getUuid(), defaultNic.getIPv4Address(), vm.getDetail(VmDetailConstants.SSH_PUBLIC_KEY), (String) profile.getParameter(VirtualMachineProfile.Param.VmPassword), isWindows, destHostname);
                String vmName = vm.getInstanceName();
                String configDriveIsoRootFolder = "/tmp";
                String isoFile = configDriveIsoRootFolder + "/" + vmName + "/configDrive/" + vmName + ".iso";
                profile.setVmData(vmData);
                profile.setConfigDriveLabel(VirtualMachineManager.VmConfigDriveLabel.value());
                profile.setConfigDriveIsoRootFolder(configDriveIsoRootFolder);
                profile.setConfigDriveIsoFile(isoFile);
            }
        }

        _templateMgr.prepareIsoForVmProfile(profile, dest);
        return true;
    }

    @Override
    public boolean setupVmForPvlan(boolean add, Long hostId, NicProfile nic) {
        if (nic == null) {
            logger.warn("Skipping PVLAN setup on host {} because NIC profile is null", hostId);
            return false;
        }

        if (nic.getBroadCastUri() == null) {
            logger.debug("Skipping PVLAN setup on host {} for NIC {} because broadcast URI is null", hostId, nic);
            return false;
        }

        String scheme = nic.getBroadCastUri().getScheme();
        if (!"pvlan".equalsIgnoreCase(scheme)) {
            logger.debug("Skipping PVLAN setup on host {} for NIC {} because broadcast URI scheme is {}", hostId, nic, scheme);
            return false;
        }
        String op = "add";
        if (!add) {
            // "delete" would remove all the rules(if using ovs) related to this vm
            op = "delete";
        }

        Host host = _hostDao.findById(hostId);
        if (host == null) {
            logger.warn("Host with id {} does not exist", hostId);
            return false;
        }

        Network network = _networkDao.findById(nic.getNetworkId());
        String networkTag = _networkModel.getNetworkTag(host.getHypervisorType(), network);
        PvlanSetupCommand cmd = PvlanSetupCommand.createVmSetup(op, nic.getBroadCastUri(), networkTag, nic.getMacAddress());
        Answer answer;
        try {
            answer = _agentMgr.send(hostId, cmd);
        } catch (OperationTimedoutException e) {
            logger.warn("Timed Out", e);
            return false;
        } catch (AgentUnavailableException e) {
            logger.warn("Agent Unavailable ", e);
            return false;
        }

        boolean result = true;
        if (answer == null || !answer.getResult()) {
            result = false;
        }
        return result;
    }

    @Override
    public boolean finalizeDeployment(Commands cmds, VirtualMachineProfile profile, DeployDestination dest, ReservationContext context) {
        UserVmVO userVm = _vmDao.findById(profile.getId());
        List<NicVO> nics = _nicDao.listByVmId(userVm.getId());
        for (NicVO nic : nics) {
            NetworkVO network = _networkDao.findById(nic.getNetworkId());
            if (network.getTrafficType() == TrafficType.Guest || network.getTrafficType() == TrafficType.Public) {
                userVm.setPrivateIpAddress(nic.getIPv4Address());
                userVm.setPrivateMacAddress(nic.getMacAddress());
                _vmDao.update(userVm.getId(), userVm);
            }
        }

        List<VolumeVO> volumes = _volsDao.findByInstance(userVm.getId());
        VmDiskStatisticsVO diskstats = null;
        for (VolumeVO volume : volumes) {
            diskstats = _vmDiskStatsDao.findBy(userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(), volume.getId());
            if (diskstats == null) {
                diskstats = new VmDiskStatisticsVO(userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(), volume.getId());
                _vmDiskStatsDao.persist(diskstats);
            }
        }

        finalizeCommandsOnStart(cmds, profile);
        return true;
    }

    @Override
    public boolean finalizeCommandsOnStart(Commands cmds, VirtualMachineProfile profile) {
        UserVmVO vm = _vmDao.findById(profile.getId());

        if (vm.getHypervisorType() == HypervisorType.KVM && VALIDATION_VM.equals(vm.getUserVmType())) {
            StartCommand startCommand = cmds.getCommand(StartCommand.class);
            startCommand.setSecondaryStorages(new ArrayList<>(internalBackupService.getSecondaryStorageUrls(vm)));
        }

        List<VMSnapshotVO> vmSnapshots = _vmSnapshotDao.findByVm(vm.getId());
        RestoreVMSnapshotCommand command = _vmSnapshotMgr.createRestoreCommand(vm, vmSnapshots);
        if (command != null) {
            cmds.addCommand("restoreVMSnapshot", command);
        }
        return true;
    }

    @Override
    public boolean finalizeStart(VirtualMachineProfile profile, long hostId, Commands cmds, ReservationContext context) {
        UserVmVO vm = _vmDao.findById(profile.getId());

        Answer[] answersToCmds = cmds.getAnswers();
        if (answersToCmds == null) {
            if (logger.isDebugEnabled()) {
                logger.debug("Returning from finalizeStart() since there are no answers to read");
            }
            return true;
        }
        Answer startAnswer = cmds.getAnswer(StartAnswer.class);
        String returnedIp = null;
        String originalIp = null;
        String originalVncPassword = profile.getVirtualMachine().getVncPassword();
        String returnedVncPassword = null;
        if (startAnswer != null) {
            StartAnswer startAns = (StartAnswer)startAnswer;
            VirtualMachineTO vmTO = startAns.getVirtualMachine();
            for (NicTO nicTO : vmTO.getNics()) {
                if (nicTO.getType() == TrafficType.Guest) {
                    returnedIp = nicTO.getIp();
                }
            }
            returnedVncPassword = vmTO.getVncPassword();
        }

        List<NicVO> nics = _nicDao.listByVmId(vm.getId());
        NicVO guestNic = null;
        NetworkVO guestNetwork = null;
        for (NicVO nic : nics) {
            NetworkVO network = _networkDao.findById(nic.getNetworkId());
            long isDefault = (nic.isDefaultNic()) ? 1 : 0;
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_NETWORK_OFFERING_ASSIGN, vm.getAccountId(), vm.getDataCenterId(), vm.getId(), Long.toString(nic.getId()),
                    network.getNetworkOfferingId(), null, isDefault, VirtualMachine.class.getName(), vm.getUuid(), vm.isDisplay());
            if (network.getTrafficType() == TrafficType.Guest) {
                originalIp = nic.getIPv4Address();
                guestNic = nic;
                guestNetwork = network;
                // In vmware, we will be effecting pvlan settings in portgroups in StartCommand.
                if (profile.getHypervisorType() != HypervisorType.VMware) {
                    if (nic.getBroadcastUri().getScheme().equals("pvlan")) {
                        NicProfile nicProfile = new NicProfile(nic, network, nic.getBroadcastUri(), nic.getIsolationUri(), 0, false, "pvlan-nic");
                        if (!setupVmForPvlan(true, hostId, nicProfile)) {
                            return false;
                        }
                    }
                }
            }
        }
        boolean ipChanged = false;
        if (originalIp != null && !originalIp.equalsIgnoreCase(returnedIp)) {
            if (returnedIp != null && guestNic != null) {
                guestNic.setIPv4Address(returnedIp);
                ipChanged = true;
            }
        }
        if (returnedIp != null && !returnedIp.equalsIgnoreCase(originalIp)) {
            if (guestNic != null) {
                guestNic.setIPv4Address(returnedIp);
                ipChanged = true;
            }
        }
        if (ipChanged) {
            _dcDao.findById(vm.getDataCenterId());
            UserVmVO userVm = _vmDao.findById(profile.getId());
            // dc.getDhcpProvider().equalsIgnoreCase(Provider.ExternalDhcpServer.getName())
            if (_ntwkSrvcDao.canProviderSupportServiceInNetwork(guestNetwork.getId(), Service.Dhcp, Provider.ExternalDhcpServer)) {
                _nicDao.update(guestNic.getId(), guestNic);
                userVm.setPrivateIpAddress(guestNic.getIPv4Address());
                _vmDao.update(userVm.getId(), userVm);

                logger.info("Detected that ip changed in the answer, updated nic in the db with new ip " + returnedIp);
            }
        }

        updateVncPasswordIfItHasChanged(originalVncPassword, returnedVncPassword, profile);

        // get system ip and create static nat rule for the vm
        try {
            _rulesMgr.getSystemIpAndEnableStaticNatForVm(profile.getVirtualMachine(), false);
        } catch (Exception ex) {
            logger.warn("Failed to get system ip and enable static nat for the vm " + profile.getVirtualMachine() + " due to exception ", ex);
            return false;
        }

        if (UserVmManager.VALIDATION_VM.equals(vm.getUserVmType())) {
            return true;
        }

        Answer answer = cmds.getAnswer("restoreVMSnapshot");
        if (answer != null && answer instanceof RestoreVMSnapshotAnswer) {
            RestoreVMSnapshotAnswer restoreVMSnapshotAnswer = (RestoreVMSnapshotAnswer) answer;
            if (restoreVMSnapshotAnswer == null || !restoreVMSnapshotAnswer.getResult()) {
                logger.warn("Unable to restore the Instance Snapshot from image file to the Instance: " + restoreVMSnapshotAnswer.getDetails());
            }
        }

        final VirtualMachineProfile vmProfile = profile;
        Transaction.execute(new TransactionCallbackNoReturn() {
            @Override
            public void doInTransactionWithoutResult(TransactionStatus status) {
                final UserVmVO vm = _vmDao.findById(vmProfile.getId());
                final List<NicVO> nics = _nicDao.listByVmId(vm.getId());
                for (NicVO nic : nics) {
                    Network network = _networkModel.getNetwork(nic.getNetworkId());
                    if ((GuestType.L2.equals(network.getGuestType()) || _networkModel.isSharedNetworkWithoutServices(network.getId()))
                        && !isStaticSharedFsPrimaryNic(nic)) {
                        vmIdCountMap.put(nic.getId(), new VmAndCountDetails(nic.getInstanceId(), VmIpFetchTrialMax.value()));
                    }
                }
            }
        });

        return true;
    }

    protected void updateVncPasswordIfItHasChanged(String originalVncPassword, String returnedVncPassword, VirtualMachineProfile profile) {
        if (returnedVncPassword != null && !originalVncPassword.equals(returnedVncPassword)) {
            UserVmVO userVm = _vmDao.findById(profile.getId());
            userVm.setVncPassword(returnedVncPassword);
            _vmDao.update(userVm.getId(), userVm);
        }
    }

    @Override
    public void finalizeExpunge(VirtualMachine vm) {
    }

    private void checkForceStopVmPermission(Account callingAccount) {
        if (!AllowUserForceStopVm.valueIn(callingAccount.getId())) {
            logger.error("Parameter [{}] can only be passed by Admin accounts or when the allow.user.force.stop.vm config is true for the account.", ApiConstants.FORCED);
            throw new PermissionDeniedException("Account does not have the permission to force stop the vm.");
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_STOP, eventDescription = "stopping Vm", async = true)
    public UserVm stopVirtualMachine(long vmId, boolean forced) throws ConcurrentOperationException {
        return stopVirtualMachine(vmId, forced, false);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_STOP, eventDescription = "stopping FT secondary VM", async = true)
    public UserVm stopFtctlSecondaryVm(long vmId) throws ConcurrentOperationException {
        return stopVirtualMachine(vmId, true, true);
    }

    private UserVm stopVirtualMachine(long vmId, boolean forced, boolean secondaryCleanup) throws ConcurrentOperationException {
        // Input validation
        Account caller = CallContext.current().getCallingAccount();
        long userId = CallContext.current().getCallingUserId();

        // if account is removed, return error
        if (caller != null && caller.getRemoved() != null) {
            throw new PermissionDeniedException("The account " + caller.getUuid() + " is removed");
        }

        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("unable to find a virtual machine with id " + vmId);
        }
        _accountMgr.checkAccess(caller, null, true, vm);
        DrVmOperationGuard.check(vmId, Operation.STOP);
        if (secondaryCleanup) {
            ftctlLifecyclePolicy.checkSecondaryCleanup(vmId);
        } else {
            ftctlLifecyclePolicy.checkVmOperation(vmId, "stop");
        }
        checkFastCloneOperationAllowed(vmId, "stop");

        if (forced) {
            checkForceStopVmPermission(caller);
        }

        // check if vm belongs to AutoScale vm group in Disabled state
        autoScaleManager.checkIfVmActionAllowed(vmId);

        boolean status = false;
        try {
            VirtualMachineEntity vmEntity = _orchSrvc.getVirtualMachine(vm.getUuid());

            if(forced) {
                status = vmEntity.stopForced(Long.toString(userId));
            } else {
                status = vmEntity.stop(Long.toString(userId));
            }
            if (status) {
                return _vmDao.findById(vmId);
            } else {
                return null;
            }
        } catch (ResourceUnavailableException e) {
            throw new CloudRuntimeException("Unable to contact the agent to stop the virtual machine " + vm, e);
        } catch (CloudException e) {
            throw new CloudRuntimeException("Unable to contact the agent to stop the virtual machine " + vm, e);
        }
    }

    @Override
    public void finalizeStop(VirtualMachineProfile profile, Answer answer) {
        VirtualMachine vm = profile.getVirtualMachine();
        // release elastic IP here
        IPAddressVO ip = _ipAddressDao.findByAssociatedVmId(profile.getId());
        if (ip != null && ip.getSystem()) {
            CallContext ctx = CallContext.current();
            try {
                long networkId = ip.getAssociatedWithNetworkId();
                Network guestNetwork = _networkDao.findById(networkId);
                NetworkOffering offering = _entityMgr.findById(NetworkOffering.class, guestNetwork.getNetworkOfferingId());
                assert (offering.isAssociatePublicIP() == true) : "User VM should not have system owned public IP associated with it when offering configured not to associate public IP.";
                _rulesMgr.disableStaticNat(ip.getId(), ctx.getCallingAccount(), ctx.getCallingUserId(), true);
            } catch (Exception ex) {
                logger.warn("Failed to disable static nat and release system ip " + ip + " as a part of vm " + profile.getVirtualMachine() + " stop due to exception ", ex);
            }
        }

        final List<NicVO> nics = _nicDao.listByVmId(vm.getId());
        for (final NicVO nic : nics) {
            final NetworkVO network = _networkDao.findById(nic.getNetworkId());
            if (network != null && network.getTrafficType() == TrafficType.Guest) {
                if (nic.getBroadcastUri() != null && nic.getBroadcastUri().getScheme().equals("pvlan")) {
                    NicProfile nicProfile = new NicProfile(nic, network, nic.getBroadcastUri(), nic.getIsolationUri(), 0, false, "pvlan-nic");
                    setupVmForPvlan(false, vm.getHostId(), nicProfile);
                }
            }
        }
    }

    @Override
    public Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> startVirtualMachine(long vmId, Long hostId, @NotNull Map<VirtualMachineProfile.Param, Object> additionalParams,
            String deploymentPlannerToUse, boolean quickRestore) throws ConcurrentOperationException, ResourceUnavailableException, InsufficientCapacityException,
            ResourceAllocationException {
        return startVirtualMachine(vmId, null, null, hostId, additionalParams, deploymentPlannerToUse, true, quickRestore);
    }

    @Override
    public Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> startVirtualMachine(long vmId, Long podId, Long clusterId, Long hostId,
            @NotNull Map<VirtualMachineProfile.Param, Object> additionalParams, String deploymentPlannerToUse, boolean isExplicitHost)
            throws ConcurrentOperationException, ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        return startVirtualMachine(vmId, podId, clusterId, hostId, additionalParams, deploymentPlannerToUse, isExplicitHost, false);
    }

    @Inject private com.cloud.storage.MigrationDiskControllerService migrationDiskControllerService;
    @Inject private com.cloud.storage.MigrationGuestConfigurationService migrationGuestConfigurationService;

    private boolean isAllocationImportRoot(Map<String, String> details) {
        if (details == null || details.get("volumeId") == null || volumeDetailsDao == null) return false;
        long volumeId;
        try { volumeId = Long.parseLong(details.get("volumeId")); }
        catch (NumberFormatException invalid) { throw new InvalidParameterValueException("Invalid imported volume identity"); }
        return volumeDetailsDao.findDetail(volumeId, com.cloud.storage.VolumeAllocationImport.REQUEST_ID) != null;
    }

    private DiskOfferingVO importedRootOffering(DiskOfferingVO proposed, Account owner, Map<String, String> details) {
        if (!isAllocationImportRoot(details)) return proposed;
        VolumeVO imported = _volsDao.findById(Long.parseLong(details.get("volumeId")));
        if (imported == null || imported.getAccountId() != owner.getId() || imported.getState() != Volume.State.Ready || imported.getInstanceId() != null) {
            throw new InvalidParameterValueException("ALLOCATION_POLICY_MISMATCH: imported root ownership/state differs");
        }
        Map<String, String> source = com.cloud.storage.VolumeAllocationPolicy.validateStored(volumeDetailsDao.listDetailsKeyPairs(imported.getId()));
        Map<String, String> target = com.cloud.storage.VolumeAllocationPolicy.validateStored(allocationDetailsDao.listDetailsKeyPairs(proposed.getId()));
        if (source.isEmpty() || (!target.isEmpty() && !target.equals(source))) {
            throw new InvalidParameterValueException("ALLOCATION_POLICY_MISMATCH: service offering cannot overwrite imported root intent");
        }
        if (volumeImportAllocationService == null) throw new CloudRuntimeException("ALLOCATION_IMPORT_UNSUPPORTED");
        volumeImportAllocationService.verifyAllocationForAssembly(imported.getId());
        DiskOfferingVO offering = _diskOfferingDao.findById(imported.getDiskOfferingId());
        if (offering == null || offering.getState() != DiskOffering.State.Active) throw new InvalidParameterValueException("Imported root offering is unavailable");
        return offering;
    }

    private boolean hasImportedAllocation(long vmId) {
        List<VolumeVO> volumes = _volsDao.findByInstance(vmId);
        if (volumes == null || volumeDetailsDao == null) return false;
        return volumes.stream().anyMatch(volume -> volumeDetailsDao.findDetail(volume.getId(), com.cloud.storage.VolumeAllocationImport.REQUEST_ID) != null);
    }

    private void verifyImportedAllocationBeforeStart(long vmId) {
        if (!hasImportedAllocation(vmId)) return;
        if (volumeImportAllocationService == null) throw new CloudRuntimeException("ALLOCATION_IMPORT_UNSUPPORTED: verification service unavailable");
        volumeImportAllocationService.verifyAllocationBeforeStart(vmId);
    }

    private void recordImportedAllocationStarted(long vmId) {
        if (!hasImportedAllocation(vmId)) return;
        if (volumeImportAllocationService == null) throw new CloudRuntimeException("ALLOCATION_EVIDENCE_REQUIRED: verification service unavailable");
        volumeImportAllocationService.recordAllocationStarted(vmId);
    }

    private Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> startVirtualMachineUnchecked(UserVmVO vm, VMTemplateVO template, Long podId,
            Long clusterId, Long hostId, @NotNull Map<VirtualMachineProfile.Param, Object> additionalParams, String deploymentPlannerToUse,
            boolean isExplicitHost, boolean isRootAdmin, boolean quickRestore) throws ResourceUnavailableException, InsufficientCapacityException {

        if (vmInstanceDetailsDao.listDetailsKeyPairs(vm.getId()).keySet().stream()
                .anyMatch(key -> (key.startsWith("migration.disk.controller.")||key.startsWith("migration.guest.config.")))) {
            if (migrationDiskControllerService == null)
                throw new CloudRuntimeException("DISK_CONTROLLER_SERVICE_UNAVAILABLE");
            migrationDiskControllerService.beforeStart(vm.getId());
        }
        if(vmInstanceDetailsDao.listDetailsKeyPairs(vm.getId()).keySet().stream().anyMatch(key->key.startsWith(com.cloud.storage.MigrationGuestConfigurationPolicy.PREFIX))) {
            if(migrationGuestConfigurationService==null)throw new CloudRuntimeException("GUEST_CONFIG_SERVICE_UNAVAILABLE");
            migrationGuestConfigurationService.beforeStart(vm.getId());
        }
        verifyImportedAllocationBeforeStart(vm.getId());

        // check if vm is disaster recovery cluster vm enabled
        final boolean disasterRecoveryEnabled = Boolean.parseBoolean(_configDao.getValue("cloud.dr.service.enabled"));
        if (disasterRecoveryEnabled) {
            checkDisasterRecoveryIfVmCanBeStarted(vm.getId());
        }

        // check if vm is security group enabled
        if (_securityGroupMgr.isVmSecurityGroupEnabled(vm.getId()) && _securityGroupMgr.getSecurityGroupsForVm(vm.getId()).isEmpty()
                && !_securityGroupMgr.isVmMappedToDefaultSecurityGroup(vm.getId()) && _networkModel.canAddDefaultSecurityGroup()) {
            // if vm is not mapped to security group, create a mapping
            if (logger.isDebugEnabled()) {
                logger.debug("Vm " + vm + " is security group enabled, but not mapped to default security group; creating the mapping automatically");
            }

            SecurityGroup defaultSecurityGroup = _securityGroupMgr.getDefaultSecurityGroup(vm.getAccountId());
            if (defaultSecurityGroup != null) {
                List<Long> groupList = new ArrayList<>();
                groupList.add(defaultSecurityGroup.getId());
                _securityGroupMgr.addInstanceToGroups(vm, groupList);
            }
        }

        // Choose deployment planner
        // Host takes 1st preference, Cluster takes 2nd preference and Pod takes 3rd
        // Default behaviour is invoked when host, cluster or pod are not specified
        Pod destinationPod = getDestinationPod(podId, isRootAdmin);
        Cluster destinationCluster = getDestinationCluster(clusterId, isRootAdmin);
        HostVO destinationHost = getDestinationHost(hostId, isRootAdmin, isExplicitHost, quickRestore);
        DataCenterDeployment plan = null;
        boolean deployOnGivenHost = false;
        if (destinationHost != null) {
            logger.debug("Destination Host to deploy the VM is specified, specifying a deployment plan to deploy the VM");
            _hostDao.loadHostTags(destinationHost);
            validateStrictHostTagCheck(vm, destinationHost);

            final ServiceOfferingVO offering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
            Pair<Boolean, Boolean> cpuCapabilityAndCapacity = _capacityMgr.checkIfHostHasCpuCapabilityAndCapacity(destinationHost, offering, false);
            if (!cpuCapabilityAndCapacity.first() || !cpuCapabilityAndCapacity.second()) {
                String errorMsg;
                if (!cpuCapabilityAndCapacity.first()) {
                    errorMsg = String.format("Cannot deploy the VM to specified host %s, requested CPU and speed is more than the host capability", destinationHost);
                } else {
                    errorMsg = String.format("Cannot deploy the VM to specified host %s, host does not have enough free CPU or RAM, please check the logs", destinationHost);
                }
                logger.info(errorMsg);
                if (!AllowDeployVmIfGivenHostFails.value()) {
                    throw new InvalidParameterValueException(errorMsg);
                }
            } else {
                plan = new DataCenterDeployment(vm.getDataCenterId(), destinationHost.getPodId(), destinationHost.getClusterId(), destinationHost.getId(), null, null);
                if (!AllowDeployVmIfGivenHostFails.value()) {
                    deployOnGivenHost = true;
                }
            }
        } else if (destinationCluster != null) {
            logger.debug("Destination Cluster to deploy the VM is specified, specifying a deployment plan to deploy the VM");
            plan = new DataCenterDeployment(vm.getDataCenterId(), destinationCluster.getPodId(), destinationCluster.getId(), null, null, null);
            if (!AllowDeployVmIfGivenHostFails.value()) {
                deployOnGivenHost = true;
            }
        } else if (destinationPod != null) {
            logger.debug("Destination Pod to deploy the VM is specified, specifying a deployment plan to deploy the VM");
            plan = new DataCenterDeployment(vm.getDataCenterId(), destinationPod.getId(), null, null, null, null);
            if (!AllowDeployVmIfGivenHostFails.value()) {
                deployOnGivenHost = true;
            }
        }

        // Set parameters
        Map<VirtualMachineProfile.Param, Object> params = null;
        if (vm.isUpdateParameters()) {
            _vmDao.loadDetails(vm);
            String password = getCurrentVmPasswordOrDefineNewPassword(String.valueOf(additionalParams.getOrDefault(VirtualMachineProfile.Param.VmPassword, "")), vm, template);
            if (!validPassword(password)) {
                throw new InvalidParameterValueException("A valid password for this virtual machine was not provided.");
            }
            // Check if an SSH key pair was selected for the instance and if so
            // use it to encrypt & save the vm password
            encryptAndStorePassword(vm, password);
            params = createParameterInParameterMap(params, additionalParams, VirtualMachineProfile.Param.VmPassword, password);
        }

        if (additionalParams.containsKey(VirtualMachineProfile.Param.BootIntoSetup)) {
            if (!HypervisorType.VMware.equals(vm.getHypervisorType())) {
                throw new InvalidParameterValueException(ApiConstants.BOOT_INTO_SETUP + " makes no sense for " + vm.getHypervisorType());
            }
            Object paramValue = additionalParams.get(VirtualMachineProfile.Param.BootIntoSetup);
            if (logger.isTraceEnabled()) {
                logger.trace("It was specified whether to enter setup mode: " + paramValue.toString());
            }
            params = createParameterInParameterMap(params, additionalParams, VirtualMachineProfile.Param.BootIntoSetup, paramValue);
        }

        VirtualMachineEntity vmEntity = _orchSrvc.getVirtualMachine(vm.getUuid());

        DeploymentPlanner planner = null;
        if (deploymentPlannerToUse != null) {
            // if set to null, the deployment planner would be later figured out either from global config var, or from
            // the service offering
            planner = _planningMgr.getDeploymentPlannerByName(deploymentPlannerToUse);
            if (planner == null) {
                throw new InvalidParameterValueException("Can't find a planner by name " + deploymentPlannerToUse);
            }
        }
        vmEntity.setParamsToEntity(additionalParams);

        UserVO callerUser = _userDao.findById(CallContext.current().getCallingUserId());
        String reservationId = vmEntity.reserve(planner, plan, new ExcludeList(), Long.toString(callerUser.getId()));
        vmEntity.deploy(reservationId, Long.toString(callerUser.getId()), params, deployOnGivenHost);

        Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> vmParamPair = new Pair(vm, params);
        if (vm.isUpdateParameters()) {
            // this value is not being sent to the backend; need only for api
            // display purposes
            if (template.isEnablePassword()) {
                if (vm.getDetail(VmDetailConstants.PASSWORD) != null) {
                    vmInstanceDetailsDao.removeDetail(vm.getId(), VmDetailConstants.PASSWORD);
                }
                vm.setUpdateParameters(false);
                _vmDao.update(vm.getId(), vm);
            }
        }
        return vmParamPair;
    }

    @Override
    public Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> startVirtualMachine(long vmId, Long podId, Long clusterId, Long hostId,
            @NotNull Map<VirtualMachineProfile.Param, Object> additionalParams, String deploymentPlannerToUse, boolean isExplicitHost, boolean quickRestore)
            throws ConcurrentOperationException, ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        // Input validation
        final Account callerAccount = CallContext.current().getCallingAccount();

        // if account is removed, return error
        if (callerAccount == null || callerAccount.getRemoved() != null) {
            throw new InvalidParameterValueException(String.format("The account %s is removed", callerAccount));
        }

        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("unable to find a virtual machine with id " + vmId);
        }
        checkFastCloneOperationAllowed(vmId, "start");

        if (vm.getState() == State.Running) {
            throw new InvalidParameterValueException(String.format("The virtual machine %s (%s) is already running",
                    vm.getUuid(), vm.getDisplayNameOrHostName()));
        }

        _accountMgr.checkAccess(callerAccount, null, true, vm);
        DrVmOperationGuard.check(vmId, Operation.START);

        Account owner = _accountDao.findById(vm.getAccountId());

        if (owner == null) {
            throw new InvalidParameterValueException("The owner of " + vm + " does not exist: " + vm.getAccountId());
        }

        if (owner.getState() == Account.State.DISABLED) {
            throw new PermissionDeniedException(String.format("The owner of %s is disabled: %s", vm, owner));
        }
        boolean isRootAdmin = _accountService.isRootAdmin(callerAccount.getId());

        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
        if (VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
            ServiceOfferingVO offering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
            List<String> resourceLimitHostTags = resourceLimitService.getResourceLimitHostTags(offering, template);
            try (CheckedReservation vmReservation = new CheckedReservation(owner, ResourceType.user_vm, resourceLimitHostTags, 1l, reservationDao, resourceLimitService);
                 CheckedReservation cpuReservation = new CheckedReservation(owner, ResourceType.cpu, resourceLimitHostTags, Long.valueOf(offering.getCpu()), reservationDao, resourceLimitService);
                 CheckedReservation memReservation = new CheckedReservation(owner, ResourceType.memory, resourceLimitHostTags, Long.valueOf(offering.getRamSize()), reservationDao, resourceLimitService);
                 CheckedReservation gpuReservation = offering.getGpuCount() != null && offering.getGpuCount() > 0 ?
                         new CheckedReservation(owner, ResourceType.gpu, resourceLimitHostTags, Long.valueOf(offering.getGpuCount()), reservationDao, resourceLimitService) : null;
            ) {
                return startVirtualMachineUnchecked(vm, template, podId, clusterId, hostId, additionalParams, deploymentPlannerToUse, isExplicitHost, isRootAdmin, quickRestore);
            } catch (ResourceAllocationException | CloudRuntimeException e) {
                throw e;
            } catch (Exception e) {
                logger.error("Failed to start VM {}: error during resource reservation and allocation", vm, e);
                throw new CloudRuntimeException(e);
            }
        } else {
            return startVirtualMachineUnchecked(vm, template, podId, clusterId, hostId, additionalParams, deploymentPlannerToUse, isExplicitHost, isRootAdmin, quickRestore);
        }
    }

    /**
     * If the template is password enabled and the VM already has a password, returns it.
     * If the template is password enabled and the VM does not have a password, sets the password to the password defined by the user and returns it. If no password is informed,
     * sets it to a random password and returns it.
     * If the template is not password enabled, returns saved_password.
     * @param newPassword The new password informed by the user in order to set the password of the VM.
     * @param vm The VM to retrieve the password from.
     * @param template The template to be checked if the password is enabled or not.
     * @return The password of the VM or saved_password.
     */
    protected String getCurrentVmPasswordOrDefineNewPassword(String newPassword, UserVmVO vm, VMTemplateVO template) {
        String password = "saved_password";

        if (template.isEnablePassword()) {
            if (vm.getDetail("password") != null) {
                logger.debug(String.format("Decrypting VM [%s] current password.", vm));
                password = DBEncryptionUtil.decrypt(vm.getDetail("password"));
            } else if (StringUtils.isNotBlank(newPassword)) {
                logger.debug(String.format("A password for VM [%s] was informed. Setting VM password to value defined by user.", vm));
                password = newPassword;
                vm.setPassword(password);
            } else {
                logger.debug(String.format("Setting VM [%s] password to a randomly generated password.", vm));
                password = _mgr.generateRandomPassword();
                vm.setPassword(password);
            }
        } else if (StringUtils.isNotBlank(newPassword)) {
            logger.debug(String.format("A password was informed; however, the template [%s] is not password enabled. Ignoring the parameter.", template));
        }

        return password;
    }

    private Map<VirtualMachineProfile.Param, Object> createParameterInParameterMap(Map<VirtualMachineProfile.Param, Object> params, Map<VirtualMachineProfile.Param, Object> parameterMap, VirtualMachineProfile.Param parameter,
            Object parameterValue) {
        if (logger.isTraceEnabled()) {
            logger.trace(String.format("createParameterInParameterMap(%s, %s)", parameter, parameterValue));
        }
        if (params == null) {
            if (logger.isTraceEnabled()) {
                logger.trace("creating new Parameter map");
            }
            params = new HashMap<>();
            if (parameterMap != null) {
                params.putAll(parameterMap);
            }
        }
        params.put(parameter, parameterValue);
        return params;
    }

    private Pod getDestinationPod(Long podId, boolean isRootAdmin) {
        Pod destinationPod = null;
        if (podId != null) {
            if (!isRootAdmin) {
                throw new PermissionDeniedException(
                        "Parameter " + ApiConstants.POD_ID + " can only be specified by a Root Admin, permission denied");
            }
            destinationPod = _podDao.findById(podId);
            if (destinationPod == null) {
                throw new InvalidParameterValueException("Unable to find the pod to deploy the VM, pod id=" + podId);
            }
        }
        return destinationPod;
    }

    private Cluster getDestinationCluster(Long clusterId, boolean isRootAdmin) {
        Cluster destinationCluster = null;
        if (clusterId != null) {
            if (!isRootAdmin) {
                throw new PermissionDeniedException(
                        "Parameter " + ApiConstants.CLUSTER_ID + " can only be specified by a Root Admin, permission denied");
            }
            destinationCluster = _clusterDao.findById(clusterId);
            if (destinationCluster == null) {
                throw new InvalidParameterValueException("Unable to find the cluster to deploy the VM, cluster id=" + clusterId);
            }
        }
        return destinationCluster;
    }

    private HostVO getDestinationHost(Long hostId, boolean isRootAdmin, boolean isExplicitHost, boolean quickRestore) {
        HostVO destinationHost = null;
        if (hostId != null) {
            if (isExplicitHost && !isRootAdmin && !quickRestore) {
                throw new PermissionDeniedException(
                        "Parameter " + ApiConstants.HOST_ID + " can only be specified by a Root Admin, permission denied");
            }
            destinationHost = _hostDao.findById(hostId);
            if (destinationHost == null) {
                throw new InvalidParameterValueException("Unable to find the host to deploy the VM, host id=" + hostId);
            } else if (destinationHost.getResourceState() != ResourceState.Enabled || destinationHost.getStatus() != Status.Up ) {
                throw new InvalidParameterValueException("Unable to deploy the VM as the host: " + destinationHost.getName() + " is not in the right state");
            }
        }
        return destinationHost;
    }

    @Override
    public UserVm destroyVm(long vmId, boolean expunge) throws ResourceUnavailableException, ConcurrentOperationException {
        // Verify input parameters
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null || vm.getRemoved() != null) {
            InvalidParameterValueException ex = new InvalidParameterValueException("Unable to find a virtual machine with specified vmId");
            throw ex;
        }

        if (vm.getState() == State.Destroyed || vm.getState() == State.Expunging) {
            logger.trace("Vm {} is already destroyed", vm);
            return vm;
        }

        DrVmOperationGuard.check(vmId, Operation.DESTROY);
        vmStatsDao.removeAllByVmId(vmId);

        boolean status;
        State vmState = vm.getState();

        Account owner = _accountMgr.getAccount(vm.getAccountId());

        ServiceOfferingVO offering = serviceOfferingDao.findByIdIncludingRemoved(vm.getId(), vm.getServiceOfferingId());

        try (CheckedReservation vmReservation = new CheckedReservation(owner, ResourceType.user_vm, vmId, null, -1L, reservationDao, resourceLimitService);
             CheckedReservation cpuReservation = new CheckedReservation(owner, ResourceType.cpu, vmId, null, -1 * Long.valueOf(offering.getCpu()), reservationDao, resourceLimitService);
             CheckedReservation memReservation = new CheckedReservation(owner, ResourceType.memory, vmId, null, -1 * Long.valueOf(offering.getRamSize()), reservationDao, resourceLimitService);
             CheckedReservation gpuReservation = offering.getGpuCount() != null && offering.getGpuCount() > 0 ?
                     new CheckedReservation(owner, ResourceType.gpu, vmId, null, -1 * Long.valueOf(offering.getGpuCount()), reservationDao, resourceLimitService) : null;
        ) {
            try {
                VirtualMachineEntity vmEntity = _orchSrvc.getVirtualMachine(vm.getUuid());
                status = vmEntity.destroy(expunge);
            } catch (CloudException e) {
                CloudRuntimeException ex = new CloudRuntimeException("Unable to destroy with specified vmId", e);
                ex.addProxyObject(vm.getUuid(), "vmId");
                throw ex;
            }

            if (status) {
                // VM 삭제 시 할당된 모든 디바이스 자동 해제
                try {
                    logger.info("Deallocating all devices for destroyed VM: {}", vmId);
                    _managementServer.deallocateAllDevicesOnVmDestroy(vmId);
                } catch (Exception e) {
                    logger.error("Failed to deallocate devices for destroyed VM {}: {}", vmId, e.getMessage(), e);
                    // 디바이스 해제 실패해도 VM 삭제는 계속 진행
                }

                // Mark the account's volumes as destroyed
                List<VolumeVO> volumes = _volsDao.findByInstance(vmId);
                for (VolumeVO volume : volumes) {
                    if (volume.getVolumeType().equals(Volume.Type.ROOT)) {
                        UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_DELETE, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(),
                                Volume.class.getName(), volume.getUuid(), volume.isDisplayVolume());
                    }
                }

                if (vmState != State.Error) {
                    // Get serviceOffering and template for Virtual Machine
                    VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
                    //Update Resource Count for the given account
                    resourceCountDecrement(vm.getAccountId(), vm.isDisplayVm(), offering, template,
                            (VALIDATION_VM.equals(vm.getUserVmType()) && EnforceResourceLimitOnValidationVm.valueIn(owner.getAccountId())));
                }
                return _vmDao.findById(vmId);
            } else {
                CloudRuntimeException ex = new CloudRuntimeException("Failed to destroy vm with specified vmId");
                ex.addProxyObject(vm.getUuid(), "vmId");
                throw ex;
            }
        } catch (Exception e) {
                throw new CloudRuntimeException("Failed to destroy vm with specified vmId", e);
        }

    }

    @Override
    public void collectVmDiskStatistics(final UserVm userVm) {
        // Only supported for KVM and VMware
        if (!(userVm.getHypervisorType().equals(HypervisorType.KVM) || userVm.getHypervisorType().equals(HypervisorType.VMware))) {
            return;
        }
        logger.debug("Collect vm disk statistics from host before stopping VM");
        if (userVm.getHostId() == null) {
            logger.error("Unable to collect vm disk statistics for VM as the host is null, skipping VM disk statistics collection");
            return;
        }
        long hostId = userVm.getHostId();
        List<String> vmNames = new ArrayList<String>();
        vmNames.add(userVm.getInstanceName());
        final HostVO host = _hostDao.findById(hostId);
        Account account = _accountMgr.getAccount(userVm.getAccountId());

        GetVmDiskStatsAnswer diskStatsAnswer = null;
        try {
            diskStatsAnswer = (GetVmDiskStatsAnswer)_agentMgr.easySend(hostId, new GetVmDiskStatsCommand(vmNames, host.getGuid(), host.getName()));
        } catch (Exception e) {
            logger.warn("Error while collecting disk stats for vm: {} from host: {}", userVm, host, e);
            return;
        }
        if (diskStatsAnswer != null) {
            if (!diskStatsAnswer.getResult()) {
                logger.warn("Error while collecting disk stats vm: {} from host: {}; details: {}", userVm, host, diskStatsAnswer.getDetails());
                return;
            }
            try {
                final GetVmDiskStatsAnswer diskStatsAnswerFinal = diskStatsAnswer;
                Transaction.execute(new TransactionCallbackNoReturn() {
                    @Override
                    public void doInTransactionWithoutResult(TransactionStatus status) {
                        HashMap<String, List<VmDiskStatsEntry>> vmDiskStatsByName = diskStatsAnswerFinal.getVmDiskStatsMap();
                        if (vmDiskStatsByName == null) {
                            return;
                        }
                        List<VmDiskStatsEntry> vmDiskStats = vmDiskStatsByName.get(userVm.getInstanceName());
                        if (vmDiskStats == null) {
                            return;
                        }

                        for (VmDiskStatsEntry vmDiskStat : vmDiskStats) {
                            SearchCriteria<VolumeVO> sc_volume = _volsDao.createSearchCriteria();
                            sc_volume.addAnd("path", SearchCriteria.Op.EQ, vmDiskStat.getPath());
                            List<VolumeVO> volumes = _volsDao.search(sc_volume, null);
                            if ((volumes == null) || (volumes.size() == 0)) {
                                break;
                            }
                            VolumeVO volume = volumes.get(0);
                            VmDiskStatisticsVO previousVmDiskStats = _vmDiskStatsDao.findBy(userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(), volume.getId());
                            VmDiskStatisticsVO vmDiskStat_lock = _vmDiskStatsDao.lock(userVm.getAccountId(), userVm.getDataCenterId(), userVm.getId(), volume.getId());

                            if ((vmDiskStat.getIORead() == 0) && (vmDiskStat.getIOWrite() == 0) && (vmDiskStat.getBytesRead() == 0) && (vmDiskStat.getBytesWrite() == 0)) {
                                logger.debug("Read/Write of IO and Bytes are both 0. Not updating vm_disk_statistics");
                                continue;
                            }

                            if (vmDiskStat_lock == null) {
                                logger.warn("unable to find vm disk stats from host for account: {} with vm: {} and volume: {}", account, userVm, volume);
                                continue;
                            }

                            if (previousVmDiskStats != null
                                    && ((previousVmDiskStats.getCurrentIORead() != vmDiskStat_lock.getCurrentIORead()) || ((previousVmDiskStats.getCurrentIOWrite() != vmDiskStat_lock
                                    .getCurrentIOWrite())
                                            || (previousVmDiskStats.getCurrentBytesRead() != vmDiskStat_lock.getCurrentBytesRead()) || (previousVmDiskStats
                                                    .getCurrentBytesWrite() != vmDiskStat_lock.getCurrentBytesWrite())))) {
                                logger.debug("vm disk stats changed from the time" +
                                        " GetVmDiskStatsCommand was sent. Ignoring current " +
                                        "answer. Host: {} . VM: {} IO Read: {} IO Write: {} " +
                                        "Bytes Read: {} Bytes Write: {}",
                                        host, vmDiskStat, vmDiskStat.getIORead(), vmDiskStat.getIOWrite(),
                                        vmDiskStat.getBytesRead(), vmDiskStat.getBytesWrite());
                                continue;
                            }

                            if (vmDiskStat_lock.getCurrentIORead() > vmDiskStat.getIORead()) {
                                if (logger.isDebugEnabled()) {
                                    logger.debug("Read # of IO that's less than " +
                                            "the last one.  Assuming something went wrong and " +
                                            "persisting it. Host: {} . VM: {} Reported: {} Stored: {}",
                                            host, vmDiskStat, vmDiskStat.getIORead(), vmDiskStat_lock.getCurrentIORead());
                                }
                                vmDiskStat_lock.setNetIORead(vmDiskStat_lock.getNetIORead() + vmDiskStat_lock.getCurrentIORead());
                            }
                            vmDiskStat_lock.setCurrentIORead(vmDiskStat.getIORead());
                            if (vmDiskStat_lock.getCurrentIOWrite() > vmDiskStat.getIOWrite()) {
                                if (logger.isDebugEnabled()) {
                                    logger.debug("Write # of IO that's less than " +
                                            "the last one. Assuming something went wrong and " +
                                            "persisting it. Host: {}. VM: {} Reported: {} Stored: {}",
                                            host, vmDiskStat, vmDiskStat.getIOWrite(), vmDiskStat_lock.getCurrentIOWrite());
                                }
                                vmDiskStat_lock.setNetIOWrite(vmDiskStat_lock.getNetIOWrite() + vmDiskStat_lock.getCurrentIOWrite());
                            }
                            vmDiskStat_lock.setCurrentIOWrite(vmDiskStat.getIOWrite());
                            if (vmDiskStat_lock.getCurrentBytesRead() > vmDiskStat.getBytesRead()) {
                                if (logger.isDebugEnabled()) {
                                    logger.debug("Read # of Bytes that's less " +
                                            "than the last one. Assuming something went wrong and" +
                                            " persisting it. Host: {} . VM: {} Reported: {} Stored: {}",
                                            host, vmDiskStat, toHumanReadableSize(vmDiskStat.getBytesRead()),
                                            toHumanReadableSize(vmDiskStat_lock.getCurrentBytesRead()));
                                }
                                vmDiskStat_lock.setNetBytesRead(vmDiskStat_lock.getNetBytesRead() + vmDiskStat_lock.getCurrentBytesRead());
                            }
                            vmDiskStat_lock.setCurrentBytesRead(vmDiskStat.getBytesRead());
                            if (vmDiskStat_lock.getCurrentBytesWrite() > vmDiskStat.getBytesWrite()) {
                                if (logger.isDebugEnabled()) {
                                    logger.debug("Write # of Bytes that's less " +
                                            "than the last one.  Assuming something went wrong " +
                                            "and persisting it. Host: {} . VM: {} Reported: {} Stored: {}",
                                            host, vmDiskStat, toHumanReadableSize(vmDiskStat.getBytesWrite()),
                                            toHumanReadableSize(vmDiskStat_lock.getCurrentBytesWrite()));
                                }
                                vmDiskStat_lock.setNetBytesWrite(vmDiskStat_lock.getNetBytesWrite() + vmDiskStat_lock.getCurrentBytesWrite());
                            }
                            vmDiskStat_lock.setCurrentBytesWrite(vmDiskStat.getBytesWrite());

                            if (!_dailyOrHourly) {
                                //update agg bytes
                                vmDiskStat_lock.setAggIORead(vmDiskStat_lock.getNetIORead() + vmDiskStat_lock.getCurrentIORead());
                                vmDiskStat_lock.setAggIOWrite(vmDiskStat_lock.getNetIOWrite() + vmDiskStat_lock.getCurrentIOWrite());
                                vmDiskStat_lock.setAggBytesRead(vmDiskStat_lock.getNetBytesRead() + vmDiskStat_lock.getCurrentBytesRead());
                                vmDiskStat_lock.setAggBytesWrite(vmDiskStat_lock.getNetBytesWrite() + vmDiskStat_lock.getCurrentBytesWrite());
                            }

                            _vmDiskStatsDao.update(vmDiskStat_lock.getId(), vmDiskStat_lock);
                        }
                    }
                });
            } catch (Exception e) {
                logger.warn("Unable to update VM disk statistics for {} from {}", userVm, host, e);
            }
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_EXPUNGE, eventDescription = "expunging Vm", async = true)
    public UserVm expungeVm(long vmId) throws ResourceUnavailableException, ConcurrentOperationException {
        Account caller = CallContext.current().getCallingAccount();
        Long callerId = caller.getId();

        // Verify input parameters
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            InvalidParameterValueException ex = new InvalidParameterValueException("Unable to find a virtual machine with specified vmId");
            ex.addProxyObject(String.valueOf(vmId), "vmId");
            throw ex;
        }
        if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }

        if (vm.getRemoved() != null) {
            logger.trace("Vm {} is already expunged", vm);
            return vm;
        }

        validateVmExpungeAllowed(vm);
        DrVmOperationGuard.check(vmId, Operation.EXPUNGE);

        if (!(vm.getState() == State.Destroyed || vm.getState() == State.Expunging || vm.getState() == State.Error)) {
            CloudRuntimeException ex = new CloudRuntimeException("Please destroy vm with specified vmId before expunge");
            ex.addProxyObject(String.valueOf(vmId), "vmId");
            throw ex;
        }

        // When trying to expunge, permission is denied when the caller is not an admin and the AllowUserExpungeRecoverVm is false for the caller.
        if (!_accountMgr.isAdmin(callerId) && !AllowUserExpungeRecoverVm.valueIn(callerId)) {
            throw new PermissionDeniedException("Expunging a vm can only be done by an Admin. Or when the allow.user.expunge.recover.vm key is set.");
        }

        // check if vm belongs to AutoScale vm group in Disabled state
        autoScaleManager.checkIfVmActionAllowed(vmId);

        _vmSnapshotMgr.deleteVMSnapshotsFromDB(vmId, false);

        boolean status;

        status = expunge(vm);
        if (status) {
            return _vmDao.findByIdIncludingRemoved(vmId);
        } else {
            CloudRuntimeException ex = new CloudRuntimeException("Failed to expunge vm with specified vmId");
            ex.addProxyObject(String.valueOf(vmId), "vmId");
            throw ex;
        }

    }

    private void validateVmExpungeAllowed(UserVmVO vm) {
        if (vm.getRemoved() == null && vm.isDeleteProtection()) {
            throw new InvalidParameterValueException(String.format(
                    "Instance [id = %s, name = %s] has delete protection enabled and cannot be expunged.",
                    vm.getUuid(), vm.getName()));
        }
    }

    @Override
    public HypervisorType getHypervisorTypeOfUserVM(long vmId) {
        UserVmVO userVm = _vmDao.findById(vmId);
        if (userVm == null) {
            InvalidParameterValueException ex = new InvalidParameterValueException("unable to find a virtual machine with specified id");
            ex.addProxyObject(String.valueOf(vmId), "vmId");
            throw ex;
        }

        return userVm.getHypervisorType();
    }

    @Override
    public String finalizeUserData(String userData, Long userDataId, VirtualMachineTemplate template) {
        if (StringUtils.isEmpty(userData) && userDataId == null && (template == null || template.getUserDataId() == null)) {
            return null;
        }

        if (userDataId != null && StringUtils.isNotEmpty(userData)) {
            throw new InvalidParameterValueException("Both userdata and userdata ID inputs are not allowed, please provide only one");
        }
        if (template != null && template.getUserDataId() != null) {
            switch (template.getUserDataOverridePolicy()) {
                case DENYOVERRIDE:
                    if (StringUtils.isNotEmpty(userData) || userDataId != null) {
                        String msg = String.format("UserData input is not allowed here since template %s is configured to deny any userdata", template.getName());
                        throw new CloudRuntimeException(msg);
                    }
                case ALLOWOVERRIDE:
                    if (userDataId != null) {
                        UserData apiUserDataVO = userDataDao.findById(userDataId);
                        return apiUserDataVO.getUserData();
                    } else if (StringUtils.isNotEmpty(userData)) {
                        return userData;
                    } else {
                        UserData templateUserDataVO = userDataDao.findById(template.getUserDataId());
                        if (templateUserDataVO == null) {
                            String msg = String.format("UserData linked to the template %s is not found", template.getName());
                            throw new CloudRuntimeException(msg);
                        }
                        return templateUserDataVO.getUserData();
                    }
                case APPEND:
                    UserData templateUserDataVO = userDataDao.findById(template.getUserDataId());
                    if (templateUserDataVO == null) {
                        String msg = String.format("UserData linked to the template %s is not found", template.getName());
                        throw new CloudRuntimeException(msg);
                    }
                    if (userDataId != null) {
                        UserData apiUserDataVO = userDataDao.findById(userDataId);
                        return userDataManager.concatenateUserData(templateUserDataVO.getUserData(), apiUserDataVO.getUserData(), null);
                    } else if (StringUtils.isNotEmpty(userData)) {
                        return userDataManager.concatenateUserData(templateUserDataVO.getUserData(), userData, null);
                    } else {
                        return templateUserDataVO.getUserData();
                    }
                default:
                    String msg = String.format("This userdataPolicy %s is not supported for use with this feature", template.getUserDataOverridePolicy().toString());
                    throw new CloudRuntimeException(msg);            }
        } else {
            if (userDataId != null) {
                UserData apiUserDataVO = userDataDao.findById(userDataId);
                return apiUserDataVO.getUserData();
            } else if (StringUtils.isNotEmpty(userData)) {
                return userData;
            }
        }
        return null;
    }

    private void verifyServiceOffering(BaseDeployVMCmd cmd, ServiceOffering serviceOffering) {
        if (ServiceOffering.State.Inactive.equals(serviceOffering.getState())) {
            throw new InvalidParameterValueException(String.format("Service offering is inactive: [%s].", serviceOffering.getUuid()));
        }

        Long overrideDiskOfferingId = cmd.getOverrideDiskOfferingId();
        if (serviceOffering.getDiskOfferingStrictness() && overrideDiskOfferingId != null) {
            throw new InvalidParameterValueException(String.format("Cannot override disk offering id %d since provided service offering is strictly mapped to its disk offering", overrideDiskOfferingId));
        }

        if (!serviceOffering.isDynamic()) {
            for(String detail: cmd.getDetails().keySet()) {
                if(detail.equalsIgnoreCase(VmDetailConstants.CPU_NUMBER) || detail.equalsIgnoreCase(VmDetailConstants.CPU_SPEED) || detail.equalsIgnoreCase(VmDetailConstants.MEMORY)) {
                    throw new InvalidParameterValueException("cpuNumber or cpuSpeed or memory should not be specified for static service offering");
                }
            }
        }
    }

    private void verifyTemplate(BaseDeployVMCmd cmd, VirtualMachineTemplate template, Long serviceOfferingId) {
        if (TemplateType.VNF.equals(template.getTemplateType())) {
            if (!_itMgr.isBlankInstance(template)) {
                vnfTemplateManager.validateVnfApplianceNics(template, cmd.getNetworkIds(), cmd.getVmNetworkMap());
            }
        } else if (cmd instanceof DeployVnfApplianceCmd) {
            throw new InvalidParameterValueException("Can't deploy VNF appliance from a non-VNF template");
        }

        ServiceOfferingJoinVO svcOffering = serviceOfferingJoinDao.findById(serviceOfferingId);

        if (template.isDeployAsIs()) {
            if (svcOffering != null && svcOffering.getRootDiskSize() != null && svcOffering.getRootDiskSize() > 0) {
                throw new InvalidParameterValueException("Failed to deploy Virtual Machine as a service offering with root disk size specified cannot be used with a deploy as-is template");
            }

            if (cmd.getDetails().get("rootdisksize") != null) {
                throw new InvalidParameterValueException("Overriding root disk size isn't supported for VMs deployed from deploy as-is Templates");
            }

            // Bootmode and boottype are not supported on VMWare dpeloy-as-is templates (since 4.15)
            if ((cmd.getBootMode() != null || cmd.getBootType() != null)) {
                throw new InvalidParameterValueException("Boot type and boot mode are not supported on VMware for Templates registered as deploy-as-is, as we honour what is defined in the template.");
            }
        }
    }

    @Override
    public UserVm createVirtualMachine(DeployVMCmd cmd) throws InsufficientCapacityException, ResourceUnavailableException, ConcurrentOperationException,
    StorageUnavailableException, ResourceAllocationException {
        //Verify that all objects exist before passing them to the service
        Account owner = _accountService.getActiveAccountById(cmd.getEntityOwnerId());

        verifyDetails(cmd.getDetails());

        Long zoneId = cmd.getZoneId();

        DataCenter zone = _entityMgr.findById(DataCenter.class, zoneId);
        if (zone == null) {
            throw new InvalidParameterValueException("Unable to find zone by id=" + zoneId);
        }

        Long serviceOfferingId = cmd.getServiceOfferingId();
        if (serviceOfferingId == null) {
            throw new InvalidParameterValueException("Unable to execute API command deployvirtualmachine due to missing parameter serviceofferingid");
        }
        Long overrideDiskOfferingId = cmd.getOverrideDiskOfferingId();

        ServiceOffering serviceOffering = _entityMgr.findById(ServiceOffering.class, serviceOfferingId);
        if (serviceOffering == null) {
            throw new InvalidParameterValueException("Unable to find service offering: " + serviceOffering.getId());
        }
        verifyServiceOffering(cmd, serviceOffering);

        Account caller = CallContext.current().getCallingAccount();
        Long callerId = caller.getId();

        Long templateId = cmd.getTemplateId();
        VolumeInfo volume = null;
        SnapshotVO snapshot = null;

        if (cmd.isVolumeOrSnapshotProvided()) {
            org.apache.cloudstack.api.response.VmCreationSourceResponse source = creationSourceService.validateDeployment(cmd);
            VMTemplateVO sourceTemplate = source.templateid == null ? getBlankInstanceTemplate() : _templateDao.findByUuidIncludingRemoved(source.templateid);
            templateId = sourceTemplate.getId();
            if (cmd.getVolumeId() != null) { volume = volFactory.getVolume(cmd.getVolumeId()); }
            else { snapshot = _snapshotDao.findById(cmd.getSnapshotId()); }
        }
        VirtualMachineTemplate template = cmd.isVolumeOrSnapshotProvided()
                ? _entityMgr.findByIdIncludingRemoved(VirtualMachineTemplate.class, templateId)
                : _entityMgr.findById(VirtualMachineTemplate.class, templateId);
        boolean blankInstance = cmd.isBlankInstance();
        if (blankInstance) {
            CallContext.current().putContextParameter(ApiConstants.BLANK_INSTANCE, true);
        }
        if (template == null && HypervisorType.KVM.equals(cmd.getHypervisor()) && blankInstance) {
            template = getBlankInstanceTemplate();
            logger.info("Creating launch permission for Dummy template");
            LaunchPermissionVO launchPermission = new LaunchPermissionVO(template.getId(), owner.getId());
            launchPermissionDao.persist(launchPermission);
        }
        // Make sure a valid template ID was specified
        if (template == null) {
            throw new InvalidParameterValueException("Unable to use template " + templateId);
        }
        verifyTemplate(cmd, template, serviceOfferingId);

        Long diskOfferingId = cmd.getDiskOfferingId();
        DiskOffering diskOffering = null;
        if (diskOfferingId != null) {
            diskOffering = _entityMgr.findById(DiskOffering.class, diskOfferingId);
            if (diskOffering == null) {
                throw new InvalidParameterValueException("Unable to find disk offering " + diskOfferingId);
            }
            if (diskOffering.isComputeOnly()) {
                throw new InvalidParameterValueException(String.format("The disk offering %s provided is directly mapped to a service offering, please provide an individual disk offering", diskOffering));
            }
        }

        List<VmDiskInfo> dataDiskInfoList = cmd.getDataDiskInfoList();
        if (dataDiskInfoList != null && diskOfferingId != null) {
            throw new InvalidParameterValueException("Cannot specify both disk offering id and data disk offering details");
        }

        if (!zone.isLocalStorageEnabled()) {
            DiskOffering diskOfferingMappedInServiceOffering = _entityMgr.findById(DiskOffering.class, serviceOffering.getDiskOfferingId());
            if (diskOfferingMappedInServiceOffering.isUseLocalStorage()) {
                throw new InvalidParameterValueException("Zone is not configured to use local storage but disk offering " + diskOfferingMappedInServiceOffering.getName() + " mapped in service offering uses it");
            }
            if (diskOffering != null && diskOffering.isUseLocalStorage()) {
                throw new InvalidParameterValueException("Zone is not configured to use local storage but disk offering " + diskOffering.getName() + " uses it");
            }
        }

        List<Long> networkIds = cmd.getNetworkIds();
        LinkedHashMap<Integer, Long> userVmNetworkMap = getVmOvfNetworkMapping(zone, owner, template, cmd.getVmNetworkMap());
        if (MapUtils.isNotEmpty(userVmNetworkMap)) {
            networkIds = new ArrayList<>(userVmNetworkMap.values());
        }

        if (template.getFormat() == ImageFormat.ISO && Boolean.TRUE.equals(serviceOffering.getDiskOfferingStrictness())
                && !serviceOffering.getDiskOfferingId().equals(cmd.getDiskOfferingId())) {
            throw new InvalidParameterValueException("The compute offering requires its mapped ISO root disk offering");
        }
        validateAdditionalDeployIsos(cmd, template, owner);
        validateAdditionalDeployIsoNetworks(cmd, networkIds);
        // Request-scoped, validated data; never read ISO IDs from user VM details.
        java.util.Map<Long, Long> selectedStorage = storageSelectionService.prepare(cmd, zone, owner, serviceOffering, template);
        Object previousStorageSelection = CallContext.current().getContextParameter(com.cloud.storage.VmStorageSelectionManager.Selection.class);
        Object previousSelection = CallContext.current().getContextParameter(DeployIsoSelection.class);
        try {
            CallContext.current().putContextParameter(com.cloud.storage.VmStorageSelectionManager.Selection.class,
                    new com.cloud.storage.VmStorageSelectionManager.Selection(selectedStorage));
            if (!cmd.getAdditionalIsoIds().isEmpty()) {
                CallContext.current().putContextParameter(DeployIsoSelection.class,
                        new DeployIsoSelection(template.getId(), cmd.getAdditionalIsoIds()));
            } else {
                CallContext.current().removeContextParameter(DeployIsoSelection.class);
            }
            CallContext.current().putContextParameter("vm.creation.snapshot.targetpool", !cmd.isVolumeOrSnapshotProvided() ? null : selectedStorage.get(0L));
            return createVirtualMachine(cmd, zone, owner, serviceOffering, template, cmd.getHypervisor(), diskOfferingId, cmd.getSize(), overrideDiskOfferingId, dataDiskInfoList,
                    networkIds, cmd.getIpToNetworkMap(), volume, snapshot);
        } finally {
            CallContext.current().removeContextParameter("vm.creation.snapshot.targetpool");
            CallContext.current().removeContextParameter(com.cloud.storage.VmStorageSelectionManager.Selection.class);
            if (previousStorageSelection != null) {
                CallContext.current().putContextParameter(com.cloud.storage.VmStorageSelectionManager.Selection.class, previousStorageSelection);
            }
            CallContext.current().removeContextParameter(DeployIsoSelection.class);
            if (previousSelection != null) {
                CallContext.current().putContextParameter(DeployIsoSelection.class, previousSelection);
            }
        }
    }

    private UserVm createVirtualMachine(BaseDeployVMCmd cmd, DataCenter zone, Account owner, ServiceOffering serviceOffering, VirtualMachineTemplate template,
                                        HypervisorType hypervisor, Long diskOfferingId, Long size, Long overrideDiskOfferingId, List<VmDiskInfo> dataDiskInfoList,
                                        List<Long> networkIds, Map<Long, IpAddresses> ipToNetworkMap, Volume volume, Snapshot snapshot) throws InsufficientCapacityException,
                                         ResourceUnavailableException, ConcurrentOperationException, ResourceAllocationException {

        ServiceOfferingJoinVO svcOffering = serviceOfferingJoinDao.findById(serviceOffering.getId());
        boolean isLeaseFeatureEnabled = VMLeaseManager.InstanceLeaseEnabled.value();
        if (isLeaseFeatureEnabled) {
            validateLeaseProperties(cmd.getLeaseDuration(), cmd.getLeaseExpiryAction());
        }

        ConsoleBootstrap bootstrap = null;
        String generatedPassword = null;
        String userData = null;
        Long userDataId = null;
        String userDataDetails = null;
        List<String> sshKeyPairNames = new ArrayList<String>();
        if (cmd instanceof CreateVMFromBackupCmd) {
            if (cmd.getUserData() != null) {
                throw new InvalidParameterValueException("User data not supported for instance created from backup");
            }
        } else {
            userData = cmd.getUserData();
            userDataId = cmd.getUserdataId();
            userDataDetails = null;
            if (MapUtils.isNotEmpty(cmd.getUserdataDetails())) {
                userDataDetails = cmd.getUserdataDetails().toString();
            }
            userData = (volume != null || snapshot != null) ? null : finalizeUserData(userData, userDataId, template);
            userData = userDataManager.validateUserData(userData, cmd.getHttpMethod());

            sshKeyPairNames = cmd.getSSHKeyPairNames();
        }

        if (cmd.getPasswordManagement() != null) {
            if (!(cmd instanceof DeployVMCmd) || volume != null || snapshot != null || template == null
                    || template.isEnablePassword() || template.getHypervisorType() != HypervisorType.KVM) {
                throw new InvalidParameterValueException("Initial console profiles require a KVM image without legacy password reset");
            }
            if ("mold".equals(cmd.getPasswordManagement())) {
                if (networkIds == null || networkIds.size() != 1 || template.getUserDataOverridePolicy() == UserData.UserDataOverridePolicy.DENYOVERRIDE) {
                    throw new InvalidParameterValueException("Select one UserData network and a template permitting user data");
                }
                VMTemplateVO source = _templateDao.findById(template.getId());
                _templateDao.loadDetails(source);
                String binding = source.getDetails().getOrDefault("consoleprofile", "");
                if (!_networkModel.areServicesSupportedInNetwork(networkIds.get(0), Service.UserData)) {
                    throw new InvalidParameterValueException("The default network must provide UserData for console initialization");
                }
                String provider = _ntwkSrvcDao.getProviderForServiceInNetwork(networkIds.get(0), Service.UserData);
                if (cmd.getPassword() == null) {
                    generatedPassword = _mgr.generateRandomPassword();
                    if (generatedPassword.length() < 12) {
                        generatedPassword = com.cloud.utils.PasswordGenerator.generateRandomPassword(16);
                    }
                }
                bootstrap = ConsoleBootstrap.prepare(binding, source.getChecksum(), provider,
                        generatedPassword == null ? cmd.getPassword() : generatedPassword, userData, cmd.confirmsUserData());
            } else if (!"userdata".equals(cmd.getPasswordManagement()) || cmd.getPassword() != null) {
                throw new InvalidParameterValueException("Specify mold or userdata without a simultaneous script password");
            }
        }

        Account caller = CallContext.current().getCallingAccount();
        Long callerId = caller.getId();

        boolean isRootAdmin = _accountService.isRootAdmin(callerId);

        Long hostId = cmd.getHostId();
        getDestinationHost(hostId, isRootAdmin, true, false);

        String ipAddress = cmd.getIpAddress();
        String ip6Address = cmd.getIp6Address();
        String macAddress = cmd.getMacAddress();
        String name = cmd.getName();
        String displayName = cmd.getDisplayName();
        UserVm vm = null;
        IpAddresses addrs = new IpAddresses(ipAddress, ip6Address, macAddress);
        boolean dynamicScalingEnabled = cmd.isDynamicScalingEnabled();
        String group = cmd.getGroup();
        Boolean displayVm = cmd.isDisplayVm();
        String keyboard = cmd.getKeyboard();
        Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap = cmd.getDataDiskTemplateToDiskOfferingMap();
        Map<String, String> userVmOVFProperties = cmd.getVmProperties();
        final String instanceType = cmd.getInstanceType();
        if (zone.getNetworkType() == NetworkType.Basic) {
            if (networkIds != null) {
                throw new InvalidParameterValueException("Can't specify network Ids in Basic zone");
            } else {
                vm = createBasicSecurityGroupVirtualMachine(zone, serviceOffering, template, getSecurityGroupIdList(cmd, zone, template, owner), owner, name, displayName, diskOfferingId,
                        size , dataDiskInfoList, group , hypervisor, cmd.getHttpMethod(), userData, userDataId, userDataDetails, sshKeyPairNames, ipToNetworkMap, addrs, displayVm , keyboard , cmd.getAffinityGroupIdList(),
                        cmd.getDetails(), cmd.getCustomId(), cmd.getDhcpOptionsMap(),
                        dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, overrideDiskOfferingId, cmd.getRootDiskKmsKeyId(), volume, snapshot);
            }
        } else {
            if (_networkModel.checkSecurityGroupSupportForNetwork(owner, zone, networkIds,
                    cmd.getSecurityGroupIdList()))  {
                vm = createAdvancedSecurityGroupVirtualMachine(zone, serviceOffering, template, networkIds, getSecurityGroupIdList(cmd, zone, template, owner), owner, name,
                        displayName, diskOfferingId, size, dataDiskInfoList, group, hypervisor, cmd.getHttpMethod(), userData, userDataId, userDataDetails, sshKeyPairNames, ipToNetworkMap, addrs, displayVm, keyboard,
                        cmd.getAffinityGroupIdList(), cmd.getDetails(), cmd.getCustomId(), cmd.getDhcpOptionsMap(),
                        dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, overrideDiskOfferingId, cmd.getRootDiskKmsKeyId(), instanceType, volume, snapshot);

            } else {
                if (cmd.getSecurityGroupIdList() != null && !cmd.getSecurityGroupIdList().isEmpty()) {
                    throw new InvalidParameterValueException("Can't create vm with security groups; security group feature is not enabled per zone");
                }
                vm = createAdvancedVirtualMachine(zone, serviceOffering, template, networkIds, owner, name, displayName, diskOfferingId, size, dataDiskInfoList, group,
                        hypervisor, cmd.getHttpMethod(), userData, userDataId, userDataDetails, sshKeyPairNames, ipToNetworkMap, addrs, displayVm, keyboard, cmd.getAffinityGroupIdList(), cmd.getDetails(),
                        cmd.getCustomId(), cmd.getDhcpOptionsMap(), dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, instanceType, overrideDiskOfferingId, cmd.getRootDiskKmsKeyId(), volume, snapshot);
                if (cmd instanceof DeployVnfApplianceCmd) {
                    vnfTemplateManager.createIsolatedNetworkRulesForVnfAppliance(zone, template, owner, vm, (DeployVnfApplianceCmd) cmd);
                }
            }
        }

        if (bootstrap != null) {
            bootstrap.save(vmInstanceDetailsDao, vm, generatedPassword);
        }

        // check if this templateId has a child ISO
        List<VMTemplateVO> child_templates = (volume != null || snapshot != null) ? Collections.emptyList() : _templateDao.listByParentTemplatetId(template.getId());
        for (VMTemplateVO tmpl: child_templates){
            if (tmpl.getFormat() == Storage.ImageFormat.ISO){
                logger.info("MDOV trying to attach disk {} to the VM {}", tmpl, vm);
                _tmplService.attachIso(tmpl.getId(), vm.getId(), true);
            }
        }

        // Add extraConfig to vm_instance_details table
        String extraConfig = cmd.getExtraConfig();
        if (StringUtils.isNotBlank(extraConfig)) {
            if (EnableAdditionalVmConfig.valueIn(callerId)) {
                logger.info("Adding extra configuration to user vm: {}", vm);
                addExtraConfig(vm, extraConfig);
            } else {
                throw new InvalidParameterValueException("attempted setting extraconfig but enable.additional.vm.configuration is disabled");
            }
        }

        if (cmd.getCopyImageTags()) {
            VMTemplateVO templateOrIso = _templateDao.findById(template.getId());
            if (templateOrIso != null) {
                final ResourceTag.ResourceObjectType templateType = (templateOrIso.getFormat() == ImageFormat.ISO) ? ResourceTag.ResourceObjectType.ISO : ResourceTag.ResourceObjectType.Template;
                final List<? extends ResourceTag> resourceTags = resourceTagDao.listBy(template.getId(), templateType);
                for (ResourceTag resourceTag : resourceTags) {
                    final ResourceTagVO copyTag = new ResourceTagVO(resourceTag.getKey(), resourceTag.getValue(), resourceTag.getAccountId(), resourceTag.getDomainId(), vm.getId(), ResourceTag.ResourceObjectType.UserVm, resourceTag.getCustomer(), vm.getUuid());
                    resourceTagDao.persist(copyTag);
                }
            }
        }
        if (isLeaseFeatureEnabled) {
            applyLeaseOnCreateInstance(vm, cmd.getLeaseDuration(), cmd.getLeaseExpiryAction(), svcOffering);
        }

        if (_itMgr.isBlankInstanceDefaultTemplate(template) && cmd instanceof DeployVMCmd && ((DeployVMCmd) cmd).isBlankInstance()) {
            logger.info("Revoking launch permission for Dummy template");
            launchPermissionDao.removePermissions(template.getId(), Collections.singletonList(owner.getId()));
        }

        return vm;
    }

    protected void validateLeaseProperties(Integer leaseDuration, VMLeaseManager.ExpiryAction leaseExpiryAction) {
        if (ObjectUtils.allNull(leaseDuration, leaseExpiryAction) // both are null
                || (leaseDuration != null && leaseDuration == -1)) { // special condition to disable lease for instance
            return;
        }

        // any one of them have value
        // validate leaseduration
        if (leaseDuration == null || leaseDuration < 1 || leaseDuration > VMLeaseManager.MAX_LEASE_DURATION_DAYS) {
            throw new InvalidParameterValueException("Invalid leaseduration: must be a natural number (>=1) or -1, max supported value is 36500");
        }

        if (leaseExpiryAction == null) {
            throw new InvalidParameterValueException("Provide values for both: leaseduration and leaseexpiryaction");
        }
    }

    /**
     * if lease feature is enabled
     * use leaseDuration and leaseExpiryAction passed in the cmd
     * get leaseDuration from service_offering if leaseDuration is not passed
     * @param vm
     * @param leaseDuration
     * @param leaseExpiryAction
     * @param serviceOfferingJoinVO
     */
    void applyLeaseOnCreateInstance(UserVm vm, Integer leaseDuration, VMLeaseManager.ExpiryAction leaseExpiryAction, ServiceOfferingJoinVO serviceOfferingJoinVO) {
        if (leaseDuration == null) {
            leaseDuration = serviceOfferingJoinVO.getLeaseDuration();
        }
        // if leaseDuration is null or < 1, instance will never expire, nothing to be done
        if  (leaseDuration == null || leaseDuration < 1) {
            return;
        }
        leaseExpiryAction = leaseExpiryAction != null ? leaseExpiryAction : serviceOfferingJoinVO.getLeaseExpiryAction();
        if (leaseExpiryAction == null) {
            return;
        }
        addLeaseDetailsForInstance(vm, leaseDuration, leaseExpiryAction);
    }

    protected void applyLeaseOnUpdateInstance(UserVm instance, Integer leaseDuration, VMLeaseManager.ExpiryAction leaseExpiryAction) {
        validateLeaseProperties(leaseDuration, leaseExpiryAction);
        String instanceUuid = instance.getUuid();

        // vm must have active lease associated during deployment
        Map<String, String> vmDetails = vmInstanceDetailsDao.listDetailsKeyPairs(instance.getId(),
                List.of(VmDetailConstants.INSTANCE_LEASE_EXPIRY_DATE, VmDetailConstants.INSTANCE_LEASE_EXECUTION));
        String leaseExecution = vmDetails.get(VmDetailConstants.INSTANCE_LEASE_EXECUTION);
        String leaseExpiryDate = vmDetails.get(VmDetailConstants.INSTANCE_LEASE_EXPIRY_DATE);

        if (StringUtils.isEmpty(leaseExpiryDate)) {
            String errorMsg = "Lease can't be applied on instance with id: " + instanceUuid + ", it doesn't have lease associated during deployment";
            logger.debug(errorMsg);
            throw new CloudRuntimeException(errorMsg);
        }

        if (!VMLeaseManager.LeaseActionExecution.PENDING.name().equals(leaseExecution)) {
            String errorMsg = "Lease can't be applied on instance with id: " + instanceUuid + ", it doesn't have active lease";
            logger.debug(errorMsg);
            throw new CloudRuntimeException(errorMsg);
        }

        // proceed if lease is yet to expire
        long leaseExpiryTimeDiff;
        try {
             leaseExpiryTimeDiff = DateUtil.getTimeDifference(
                     DateUtil.parseDateString(TimeZone.getTimeZone("UTC"), leaseExpiryDate), new Date());
        } catch (Exception ex) {
            logger.error("Error occurred computing time difference for instance lease expiry, " +
                            "will skip applying lease for vm with id: {}", instanceUuid, ex);
            return;
        }
        if (leaseExpiryTimeDiff < 0) {
            logger.debug("Lease has expired for instance with id: {}, can't modify lease information", instanceUuid);
            throw new CloudRuntimeException("Lease is not allowed to be redefined on expired leased instance");
        }

        if (leaseDuration < 1) {
            vmInstanceDetailsDao.addDetail(instance.getId(), VmDetailConstants.INSTANCE_LEASE_EXECUTION,
                    VMLeaseManager.LeaseActionExecution.DISABLED.name(), false);
            ActionEventUtils.onActionEvent(CallContext.current().getCallingUserId(), instance.getAccountId(), instance.getDomainId(),
                    EventTypes.VM_LEASE_DISABLED, "Disabling lease on the instance", instance.getId(), ApiCommandResourceType.VirtualMachine.toString());
            return;
        }
        addLeaseDetailsForInstance(instance, leaseDuration, leaseExpiryAction);
    }

    protected void addLeaseDetailsForInstance(UserVm vm, Integer leaseDuration, VMLeaseManager.ExpiryAction leaseExpiryAction) {
        if (ObjectUtils.anyNull(vm, leaseDuration) || leaseDuration < 1) {
            logger.debug("Lease can't be applied for given vm: {}, leaseduration: {} and leaseexpiryaction: {}", vm, leaseDuration, leaseExpiryAction);
            return;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        LocalDateTime leaseExpiryDateTime = now.plusDays(leaseDuration);
        Date leaseExpiryDate = Date.from(leaseExpiryDateTime.atZone(ZoneOffset.UTC).toInstant());
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        String formattedLeaseExpiryDate = sdf.format(leaseExpiryDate);
        vmInstanceDetailsDao.addDetail(vm.getId(), VmDetailConstants.INSTANCE_LEASE_EXPIRY_DATE, formattedLeaseExpiryDate, false);
        vmInstanceDetailsDao.addDetail(vm.getId(), VmDetailConstants.INSTANCE_LEASE_EXPIRY_ACTION, leaseExpiryAction.name(), false);
        vmInstanceDetailsDao.addDetail(vm.getId(), VmDetailConstants.INSTANCE_LEASE_EXECUTION, "PENDING", false);
        logger.debug("Instance lease for instanceId: {} is configured to expire on: {} with action: {}", vm.getUuid(), formattedLeaseExpiryDate, leaseExpiryAction);
    }

    @Inject private VmCreationSourceService creationSourceService;

    private VolumeInfo getVolume(long id, Long templateId, boolean isSnapshot) {
        VolumeInfo volume = volFactory.getVolume(id);
        if (volume != null) {
            if (!isSnapshot
                    && (volume.getDataStore() == null
                    || !ScopeType.ZONE.equals(volume.getDataStore().getScope().getScopeType()))) {
                throw new InvalidParameterValueException("Deployment of virtual machine is supported only for Zone-wide storage pools");
            }
            checkIfVolumeTemplateIsTheSameAsTheProvided(volume, templateId);
            if (volume.getInstanceId() != null && !isSnapshot) {
                throw new InvalidParameterValueException(String.format("The volume %s is already attached to a VM %s", volume, volume.getInstanceId()));
            }
        }
        return volume;
    }

    private void checkIfVolumeTemplateIsTheSameAsTheProvided(VolumeInfo volume, Long templateId) {
        if (volume.getTemplateId() != null) {
            if (templateId != null && !volume.getTemplateId().equals(templateId)) {
                throw new InvalidParameterValueException(String.format("The volume's template %s is not the same as the provided one %s", volume.getTemplateId(), templateId));
            }
        } else {
            throw new InvalidParameterValueException("The provided volume/snapshot doesn't have a template to deploy a VM");
        }
    }

    /**
     * Persist extra configuration data in the vm_instance_details table as key/value pair
     * @param decodedUrl String consisting of the extra config data to appended onto the vmx file for VMware instances
     */
    protected void persistExtraConfigVmware(String decodedUrl, UserVm vm) {
        boolean isValidConfig = isValidKeyValuePair(decodedUrl);
        if (isValidConfig) {
            String[] extraConfigs = decodedUrl.split("\\r?\\n+");
            for (String cfg : extraConfigs) {
                // Validate cfg against unsupported operations set by admin here
                String[] allowedKeyList = VmwareAdditionalConfigAllowList.value().split(",");
                boolean validXenOrVmwareConfiguration = isValidXenOrVmwareConfiguration(cfg, allowedKeyList);
                String[] paramArray = cfg.split("=");
                if (validXenOrVmwareConfiguration && paramArray.length == 2) {
                    vmInstanceDetailsDao.addDetail(vm.getId(), paramArray[0].trim(), paramArray[1].trim(), true);
                } else {
                    throw new CloudRuntimeException("Extra config " + cfg + " is not on the list of allowed keys for VMware hypervisor hosts.");
                }
            }
        } else {
            throw new CloudRuntimeException("The passed extra config string " + decodedUrl + "contains an invalid key/value pair pattern");
        }
    }

    /**
     * Used to persist extra configuration settings in vm_instance_details table for the XenServer hypervisor
     * persists config as key/value pair e.g key = extraconfig-1 , value="PV-bootloader=pygrub" and so on to extraconfig-N where
     * N denotes the number of extra configuration settings passed by user
     *
     * @param decodedUrl A string containing extra configuration settings as key/value pairs seprated by newline escape character
     *                   e.x PV-bootloader=pygrub\nPV-args=console\nHV-Boot-policy=""
     */
    protected void persistExtraConfigXenServer(String decodedUrl, UserVm vm) {
        boolean isValidConfig = isValidKeyValuePair(decodedUrl);
        if (isValidConfig) {
            String[] extraConfigs = decodedUrl.split("\\r?\\n+");
            int i = 1;
            String extraConfigKey = ApiConstants.EXTRA_CONFIG + "-";
            for (String cfg : extraConfigs) {
                // Validate cfg against unsupported operations set by admin here
                String[] allowedKeyList = XenServerAdditionalConfigAllowList.value().split(",");
                boolean validXenOrVmwareConfiguration = isValidXenOrVmwareConfiguration(cfg, allowedKeyList);
                if (validXenOrVmwareConfiguration) {
                    vmInstanceDetailsDao.addDetail(vm.getId(), extraConfigKey + String.valueOf(i), cfg, true);
                    i++;
                } else {
                    throw new CloudRuntimeException("Extra config " + cfg + " is not on the list of allowed keys for XenServer hypervisor hosts.");
                }
            }
        } else {
            String msg = String.format("The passed extra config string '%s' contains an invalid key/value pair pattern", decodedUrl);
            throw new CloudRuntimeException(msg);
        }
    }

    /**
     * Used to valid extraconfig keylvalue pair for Vmware and XenServer
     * Example of tested valid config for VMware as taken from VM instance vmx file
     * <p>
     * nvp.vm-uuid=34b3d5ea-1c25-4bb0-9250-8dc3388bfa9b
     * migrate.hostLog=i-2-67-VM-5130f8ab.hlog
     * ethernet0.address=02:00:5f:51:00:41
     * </p>
     * <p>
     * Examples of tested valid configs for XenServer
     * <p>
     * is-a-template=true\nHVM-boot-policy=\nPV-bootloader=pygrub\nPV-args=hvc0
     * </p>
     *
     * Allow the following character set {', ", -, ., =, a-z, 0-9, empty space, \n}
     *
     * @param decodedUrl String conprising of extra config key/value pairs for XenServer and Vmware
     * @return True if extraconfig is valid key/value pair
     */
    protected boolean isValidKeyValuePair(String decodedUrl) {
        // Valid pairs should look like "key-1=value1, param:key-2=value2, my.config.v0=False"
        Pattern pattern = Pattern.compile("^(?:[\\w-\\s\\.:]*=[\\w-\\s\\.'\":]*(?:\\s+|$))+$");
        Matcher matcher = pattern.matcher(decodedUrl);
        return matcher.matches();
    }

    /**
     * Validates key/value pair strings passed as extra configuration for XenServer and Vmware
     * @param cfg configuration key-value pair
     * @param allowedKeyList list of allowed configuration keys for XenServer and VMware
     * @return
     */
    protected boolean isValidXenOrVmwareConfiguration(String cfg, String[] allowedKeyList) {
        // This should be of minimum length 1
        // Value is ignored in case it is empty
        String[] cfgKeyValuePair = cfg.split("=");
        if (cfgKeyValuePair.length >= 1) {
            for (String allowedKey : allowedKeyList) {
                if (cfgKeyValuePair[0].equalsIgnoreCase(allowedKey.trim())) {
                    return true;
                }
            }
        } else {
            String msg = String.format("An incorrect configuration %s has been passed", cfg);
            throw new CloudRuntimeException(msg);
        }
        return false;
    }

    /**
     * Persist extra configuration data on KVM
     * persisted in the vm_instance_details DB as extraconfig-1, and so on depending on the number of configurations
     * For KVM, extra config is passed as XML
     * @param decodedUrl string containing xml configuration to be persisted into vm_instance_details table
     * @param vm
     */
    protected void persistExtraConfigKvm(String decodedUrl, UserVm vm) {
        // validate config against denied cfg commands
        validateKvmExtraConfig(decodedUrl, vm.getAccountId());
        String[] extraConfigs = decodedUrl.split("\n\n");
        int i = 1;
        for (String cfg : extraConfigs) {
            String[] cfgParts = cfg.split("\n");
            String extraConfigKey = ApiConstants.EXTRA_CONFIG;
            String extraConfigValue;
            if (cfgParts[0].matches("\\S+:$")) {
                extraConfigKey += "-" + cfgParts[0].substring(0, cfgParts[0].length() - 1);
                extraConfigValue = cfg.replace(cfgParts[0] + "\n", "");
            } else {
                extraConfigKey += "-" + String.valueOf(i);
                extraConfigValue = cfg;
            }
            vmInstanceDetailsDao.addDetail(vm.getId(), extraConfigKey, extraConfigValue, true);
            i++;
        }
    }
    /**
     * This method is used to validate if extra config is valid
     */
    @Override
    public void validateExtraConfig(long accountId, HypervisorType hypervisorType, String extraConfig) {
        if (!EnableAdditionalVmConfig.valueIn(accountId)) {
            throw new CloudRuntimeException("Additional VM configuration is not enabled for this account");
        }
        if (HypervisorType.KVM.equals(hypervisorType)) {
            validateKvmExtraConfig(extraConfig, accountId);
        }
    }

    /**
     * This method is called by the persistExtraConfigKvm
     * Validates passed extra configuration data for KVM and validates against deny-list of unwanted commands
     * controlled by Root admin
     * @param decodedUrl string containing xml configuration to be validated
     */
    protected void validateKvmExtraConfig(String decodedUrl, long accountId) {
        String[] allowedConfigOptionList = KvmAdditionalConfigAllowList.valueIn(accountId).split(",");
        // Skip allowed keys validation for DPDK
        if (!decodedUrl.contains(":")) {
            try {
                DocumentBuilder builder = ParserUtils.getSaferDocumentBuilderFactory().newDocumentBuilder();
                InputSource src = new InputSource();
                src.setCharacterStream(new StringReader(String.format("<config>\n%s\n</config>", decodedUrl)));
                Document doc = builder.parse(src);
                doc.getDocumentElement().normalize();
                NodeList nodeList=doc.getElementsByTagName("*");
                for (int i = 1; i < nodeList.getLength(); i++) { // First element is config so skip it
                    Element element = (Element)nodeList.item(i);
                    boolean isValidConfig = false;
                    String currentConfig = element.getNodeName().trim();
                    for (String tag : allowedConfigOptionList) {
                        if (currentConfig.equals(tag.trim()) || true) {
                            isValidConfig = true;
                        }
                    }
                    if (!isValidConfig) {
                        throw new CloudRuntimeException(String.format("Extra config '%s' is not on the list of allowed keys for KVM hypervisor hosts", currentConfig));
                    }
                }
            } catch (ParserConfigurationException | IOException | SAXException e) {
                throw new CloudRuntimeException("Failed to parse additional XML configuration: " + e.getMessage());
            }
        }
    }

    /**
     * Adds extra config data to guest VM instances
     * @param extraConfig Extra Configuration settings to be added in UserVm instances for KVM, XenServer and VMware
     */
    protected void addExtraConfig(UserVm vm, String extraConfig) {
        String decodedUrl = decodeExtraConfig(extraConfig);
        HypervisorType hypervisorType = vm.getHypervisorType();

        if (hypervisorType.equals(HypervisorType.XenServer)) {
            persistExtraConfigXenServer(decodedUrl, vm);
        } else if (hypervisorType.equals(HypervisorType.KVM)) {
            persistExtraConfigKvm(decodedUrl, vm);
        } else if (hypervisorType.equals(HypervisorType.VMware)) {
            persistExtraConfigVmware(decodedUrl, vm);
        } else {
            String msg = String.format("This hypervisor %s is not supported for use with this feature", hypervisorType);
            throw new CloudRuntimeException(msg);
        }
    }

    /**
     * Decodes an URL encoded string passed as extra configuration for guest VMs
     * @param encodeString URL encoded string
     * @return String result of decoded URL
     */
    protected String decodeExtraConfig(String encodeString) {
        String decodedUrl;
        try {
            decodedUrl = URLDecoder.decode(encodeString, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new CloudRuntimeException("Failed to provided decode URL string: " + e.getMessage());
        }
        return decodedUrl;
    }

    protected List<Long> getSecurityGroupIdList(SecurityGroupAction cmd) {
        if (cmd.getSecurityGroupNameList() != null && cmd.getSecurityGroupIdList() != null) {
            throw new InvalidParameterValueException("securitygroupids parameter is mutually exclusive with securitygroupnames parameter");
        }

        //transform group names to ids here
        if (cmd.getSecurityGroupNameList() != null) {
            List<Long> securityGroupIds = new ArrayList<Long>();
            for (String groupName : cmd.getSecurityGroupNameList()) {
                SecurityGroup sg = _securityGroupMgr.getSecurityGroup(groupName, cmd.getEntityOwnerId());
                if (sg == null) {
                    throw new InvalidParameterValueException("Unable to find group by name " + groupName);
                } else {
                    securityGroupIds.add(sg.getId());
                }
            }
            return securityGroupIds;
        } else {
            return cmd.getSecurityGroupIdList();
        }
    }

    protected List<Long> getSecurityGroupIdList(SecurityGroupAction cmd, DataCenter zone, VirtualMachineTemplate template, Account owner) {
        List<Long> securityGroupIdList = getSecurityGroupIdList(cmd);
        if (cmd instanceof DeployVnfApplianceCmd) {
            SecurityGroup securityGroup = vnfTemplateManager.createSecurityGroupForVnfAppliance(zone, template, owner, (DeployVnfApplianceCmd) cmd);
            if (securityGroup != null) {
                if (securityGroupIdList == null) {
                    securityGroupIdList = new ArrayList<>();
                }
                securityGroupIdList.add(securityGroup.getId());
            }
        }
        return securityGroupIdList;
    }

    // this is an opportunity to verify that parameters that came in via the Details Map are OK
    // for example, minIops and maxIops should either both be specified or neither be specified and,
    // if specified, minIops should be <= maxIops
    private void verifyDetails(Map<String,String> details) {
        if (details != null) {
            String minIops = details.get(MIN_IOPS);
            String maxIops = details.get(MAX_IOPS);

            verifyMinAndMaxIops(minIops, maxIops);

            minIops = details.get("minIopsDo");
            maxIops = details.get("maxIopsDo");

            verifyMinAndMaxIops(minIops, maxIops);

            if (details.containsKey("extraconfig")) {
                throw new InvalidParameterValueException("'extraconfig' should not be included in details as key");
            }

            for (String detailName : details.keySet()) {
                if (isExtraConfig(detailName)) {
                    throw new InvalidParameterValueException("detail name should not start with extraconfig");
                }
            }
        }
    }

    private void verifyMinAndMaxIops(String minIops, String maxIops) {
        if ((minIops != null && maxIops == null) || (minIops == null && maxIops != null)) {
            throw new InvalidParameterValueException("Either 'Min IOPS' and 'Max IOPS' must both be specified or neither be specified.");
        }

        long lMinIops;

        try {
            if (minIops != null) {
                lMinIops = Long.parseLong(minIops);
            }
            else {
                lMinIops = 0;
            }
        }
        catch (NumberFormatException ex) {
            throw new InvalidParameterValueException("'Min IOPS' must be a whole number.");
        }

        long lMaxIops;

        try {
            if (maxIops != null) {
                lMaxIops = Long.parseLong(maxIops);
            }
            else {
                lMaxIops = 0;
            }
        }
        catch (NumberFormatException ex) {
            throw new InvalidParameterValueException("'Max IOPS' must be a whole number.");
        }

        if (lMinIops > lMaxIops) {
            throw new InvalidParameterValueException("'Min IOPS' must be less than or equal to 'Max IOPS'.");
        }
    }

    @Override
    public UserVm getUserVm(long vmId) {
        return _vmDao.findById(vmId);
    }

    @Override
    public VirtualMachine getVm(long vmId) {
        return _vmInstanceDao.findById(vmId);
    }

    private VMInstanceVO preVmStorageMigrationCheck(Long vmId) {
        // access check - only root admin can migrate VM
        Account caller = CallContext.current().getCallingAccount();
        if (!_accountMgr.isRootAdmin(caller.getId())) {
            if (logger.isDebugEnabled()) {
                logger.debug("Caller is not a root admin, permission denied to migrate the VM");
            }
            throw new PermissionDeniedException("No permission to migrate VM, Only Root Admin can migrate a VM!");
        }

        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("Unable to find the VM by id=" + vmId);
        }

        ftctlLifecyclePolicy.checkVmOperation(vmId, "migrate");
        if (vm.getState() != State.Stopped) {
            InvalidParameterValueException ex = new InvalidParameterValueException("VM is not Stopped, unable to migrate the vm having the specified id");
            ex.addProxyObject(vm.getUuid(), "vmId");
            throw ex;
        }

        HypervisorType hypervisorType = vm.getHypervisorType();
        List<HypervisorType> supportedHypervisorsForNonUserVMStorageMigration = HypervisorType.getListOfHypervisorsSupportingFunctionality(Functionality.VmStorageMigration)
                .stream().filter(hypervisor -> !hypervisor.equals(HypervisorType.XenServer)).collect(Collectors.toList());
        if (vm.getType() != VirtualMachine.Type.User && !supportedHypervisorsForNonUserVMStorageMigration.contains(hypervisorType)) {
            throw new InvalidParameterValueException(String.format(
                    "Unable to migrate storage of non-user VMs for hypervisor [%s]. Operation only supported for the following hypervisors: [%s].",
                    hypervisorType, supportedHypervisorsForNonUserVMStorageMigration));
        }

        List<VolumeVO> vols = _volsDao.findByInstance(vm.getId());
        if (vols.size() > 1 &&
            !(HypervisorType.VMware.equals(hypervisorType) || HypervisorType.KVM.equals(hypervisorType))) {
               throw new InvalidParameterValueException("Data disks attached to the vm, can not migrate. Need to detach data disks first");
        }

        // Check that Vm does not have VM Snapshots
        if (_vmSnapshotDao.findByVm(vmId).size() > 0) {
            throw new InvalidParameterValueException("Instance's disk cannot be migrated, please remove all the Instance Snapshots for this Instance");
        }

        return vm;
    }

    private VirtualMachine findMigratedVm(long vmId, VirtualMachine.Type vmType) {
        if (VirtualMachine.Type.User.equals(vmType)) {
            return _vmDao.findById(vmId);
        }
        return _vmInstanceDao.findById(vmId);
    }

    @Override
    public VirtualMachine vmStorageMigration(Long vmId, StoragePool destPool) {
        VMInstanceVO vm = preVmStorageMigrationCheck(vmId);
        Map<Long, Long> volumeToPoolIds = new HashMap<>();
        checkDestinationHypervisorType(destPool, vm);
        checkIfDestinationPoolHasSameStorageAccessGroups(destPool, vm);
        List<VolumeVO> volumes = _volsDao.findByInstance(vm.getId());
        StoragePoolVO destinationPoolVo = _storagePoolDao.findById(destPool.getId());
        Long destPoolPodId = ScopeType.CLUSTER.equals(destinationPoolVo.getScope()) || ScopeType.HOST.equals(destinationPoolVo.getScope()) ?
                destinationPoolVo.getPodId() : null;
        for (VolumeVO volume : volumes) {
            snapshotHelper.checkKvmVolumeSnapshotsOnlyInPrimaryStorage(volume, vm.getHypervisorType());
            if (!VirtualMachine.Type.User.equals(vm.getType())) {
                // Migrate within same pod as source storage and same cluster for all disks only. Hypervisor check already done
                StoragePoolVO pool = _storagePoolDao.findById(volume.getPoolId());
                if (destPoolPodId != null &&
                        (ScopeType.CLUSTER.equals(pool.getScope()) || ScopeType.HOST.equals(pool.getScope())) &&
                        !destPoolPodId.equals(pool.getPodId())) {
                    throw new InvalidParameterValueException("Storage migration of non-user VMs cannot be done between storage pools of different pods");
                }
            }
            Pair<Boolean, String> checkResult = storageManager.checkIfReadyVolumeFitsInStoragePoolWithStorageAccessGroups(destPool, volume);
            if (!checkResult.first()) {
                throw new CloudRuntimeException(String.format("Storage suitability check failed for volume %s with error, %s", volume, checkResult.second()));
            }
            volumeToPoolIds.put(volume.getId(), destPool.getId());
        }
        for (VolumeVO volume : volumes) {
            DiskOffering dataOffering = _diskOfferingDao.findById(volume.getDiskOfferingId());
            if (dataOffering.getKvdoEnable()) {
                throw new InvalidParameterValueException("Live migration is not possible when using compressed deduplication volumes.");
            }
        }
        _itMgr.storageMigration(vm.getUuid(), volumeToPoolIds);
        return findMigratedVm(vm.getId(), vm.getType());
    }

    @Override
    public VirtualMachine vmStorageMigration(Long vmId, Map<String, String> volumeToPool) {
        VMInstanceVO vm = preVmStorageMigrationCheck(vmId);
        Map<String, String> fileOfferings = choosePreservedFileOfferings(vm, volumeToPool);
        if (!fileOfferings.isEmpty()) {
            return submitOfflineStoragePlacement(vm, volumeToPool, fileOfferings, true);
        }
        Map<Long, Long> volumeToPoolIds = new HashMap<>();
        Long poolClusterId = null;
        for (Map.Entry<String, String> entry : volumeToPool.entrySet()) {
            VolumeVO volume = _volsDao.findByUuid(entry.getKey());
            if (volume == null || !Objects.equals(volume.getInstanceId(), vmId)) {
                throw new InvalidParameterValueException("The selected volume must belong to the VM being migrated");
            }
            StoragePoolVO pool = _storagePoolDao.findPoolByUUID(entry.getValue());
            if (pool == null) {
                throw new InvalidParameterValueException("The selected destination storage pool does not exist");
            }
            snapshotHelper.checkKvmVolumeSnapshotsOnlyInPrimaryStorage(volume, vm.getHypervisorType());
            if (poolClusterId != null &&
                    (ScopeType.CLUSTER.equals(pool.getScope()) || ScopeType.HOST.equals(pool.getScope())) &&
                    !poolClusterId.equals(pool.getClusterId())) {
                throw new InvalidParameterValueException("VM's disk cannot be migrated, input destination storage pools belong to different clusters");
            }
            if (pool.getClusterId() != null) {
                poolClusterId = pool.getClusterId();
            }
            checkDestinationHypervisorType(pool, vm);
            Pair<Boolean, String> checkResult = storageManager.checkIfReadyVolumeFitsInStoragePoolWithStorageAccessGroups(pool, volume);
            if (!checkResult.first()) {
                throw new CloudRuntimeException(String.format("Storage suitability check failed for volume %s with error %s", volume, checkResult.second()));
            }

            volumeToPoolIds.put(volume.getId(), pool.getId());
        }
        _itMgr.storageMigration(vm.getUuid(), volumeToPoolIds);
        return findMigratedVm(vm.getId(), vm.getType());
    }

    private Map<String, String> choosePreservedFileOfferings(VMInstanceVO vm, Map<String, String> volumeToPool) {
        Map<String, String> result = new HashMap<>();
        if (vm.getHypervisorType() != HypervisorType.KVM || vm.getType() != VirtualMachine.Type.User || volumeToPool.isEmpty()) {
            return result;
        }
        Map<String, Map<String, String>> intents = new HashMap<>();
        Map<String, VolumeVO> sources = new HashMap<>();
        Map<String, StoragePoolVO> targets = new HashMap<>();
        for (Map.Entry<String, String> placement : volumeToPool.entrySet()) {
            VolumeVO source = _volsDao.findByUuid(placement.getKey());
            StoragePoolVO target = _storagePoolDao.findByUuid(placement.getValue());
            if (source == null || !Objects.equals(vm.getId(), source.getInstanceId()) || source.getPoolId() == null || target == null || Objects.equals(source.getPoolId(), target.getId())) {
                return Collections.emptyMap();
            }
            StoragePoolVO origin = _storagePoolDao.findById(source.getPoolId());
            Map<String, String> details = volumeDetailsDao.listDetailsKeyPairs(source.getId());
            if (!VolumeAllocationLifecycle.supportsLocalLiveMigration(details, origin, target, source.getFormat(), source.getEncryptFormat())) {
                return Collections.emptyMap();
            }
            sources.put(placement.getKey(), source);
            targets.put(placement.getKey(), target);
            intents.put(placement.getKey(), VolumeAllocationLifecycle.intent(details));
        }

        List<DiskOfferingVO> offerings = _diskOfferingDao.listAllActiveAndNonComputeDiskOfferings();
        for (Map.Entry<String, VolumeVO> entry : sources.entrySet()) {
            String volumeUuid = entry.getKey();
            VolumeVO volume = entry.getValue();
            StoragePoolVO target = targets.get(volumeUuid);
            List<String> poolTags = _storagePoolDao.searchForStoragePoolTags(target.getId());
            DiskOfferingVO offering = offerings.stream()
                    .filter(candidate -> candidate.isUseLocalStorage() == target.isLocal() && !candidate.getEncrypt()
                            && !candidate.getShareable() && !candidate.getKvdoEnable()
                            && (candidate.getDiskSize() == 0 || candidate.getDiskSize() == volume.getSize())
                            && intents.get(volumeUuid).equals(VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(candidate.getId())))
                            && (candidate.getTagsArray() == null || candidate.getTagsArray().length == 0 ||
                                poolTags != null && poolTags.containsAll(Arrays.asList(candidate.getTagsArray()))))
                    .min(Comparator.comparing((DiskOfferingVO candidate) -> candidate.getId() != volume.getDiskOfferingId())
                            .thenComparingLong(DiskOfferingVO::getId))
                    .orElseThrow(() -> new InvalidParameterValueException("OFFLINE_MIGRATION_ALLOCATION_OFFERING_UNAVAILABLE"));
            result.put(volumeUuid, offering.getUuid());
        }
        return result;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_MIGRATE, eventDescription = "converting VM storage", async = true)
    public VirtualMachine convertVmStorage(Long vmId, Map<String, String> volumeToPool, Map<String, String> conversionOfferings) {
        return submitOfflineStoragePlacement(preVmStorageMigrationCheck(vmId), volumeToPool, conversionOfferings, false);
    }

    private VirtualMachine submitOfflineStoragePlacement(VMInstanceVO vm, Map<String, String> volumeToPool,
            Map<String, String> targetOfferings, boolean preserveFormat) {
        return submitOfflineStoragePlacement(vm, volumeToPool, targetOfferings, preserveFormat, null);
    }

    private VirtualMachine submitOfflineStoragePlacement(VMInstanceVO vm, Map<String, String> volumeToPool,
            Map<String, String> targetOfferings, boolean preserveFormat, Long sourcePoolId) {
        AsyncJobExecutionContext context = AsyncJobExecutionContext.getCurrentExecutionContext();
        if (context.isJobDispatchedBy(VmWorkConstants.VM_WORK_JOB_DISPATCHER)) {
            throw new CloudRuntimeException("Cannot enqueue format conversion from a nested VM work job");
        }
        CallContext caller = CallContext.current();
        VmWorkRbdStorageConversion work = new VmWorkRbdStorageConversion(caller.getCallingUserId(), caller.getCallingAccountId(),
                vm.getId(), VM_WORK_JOB_HANDLER, volumeToPool, targetOfferings, preserveFormat, sourcePoolId);
        VmWorkJobVO job = submitVmStorageWork(work);
        AsyncJob result;
        try {
            result = waitForVmStorageWork(context, job);
        } catch (InsufficientCapacityException | ConcurrentOperationException | ResourceUnavailableException e) {
            throw new CloudRuntimeException("Unable to convert stopped VM storage", e);
        }
        if (result == null || result.getStatus() != JobInfo.Status.SUCCEEDED) {
            Object failure = result == null ? null : fastCloneJobManager.unmarshallResultObject(result);
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            throw new CloudRuntimeException("Unable to convert stopped VM storage", failure instanceof Throwable ? (Throwable) failure : null);
        }
        return findMigratedVm(vm.getId(), vm.getType());
    }

    @com.cloud.utils.ReflectionUse
    protected Pair<JobInfo.Status, String> orchestrateOfflineRbdConversion(VmWorkRbdStorageConversion work) throws Exception {
        VMInstanceVO vm = preVmStorageMigrationCheck(work.getVmId());
        try (org.apache.cloudstack.storage.sharedfs.SharedFSDeletionPowerGuard guard =
                org.apache.cloudstack.storage.sharedfs.SharedFSDeletionPowerGuard.enter(vm.getUuid())) {
            if (work.getSourcePoolId() == null) {
                performOfflineRbdConversion(work, vm);
            } else {
                String uuid = work.getVolumeToPool().keySet().iterator().next();
                VolumeVO source = _volsDao.findByUuid(uuid);
                StoragePoolVO target = _storagePoolDao.findByUuid(work.getVolumeToPool().get(uuid));
                DiskOfferingVO offering = _diskOfferingDao.findByUuid(work.getConversionOfferings().get(uuid));
                if (source == null || target == null || offering == null || !Objects.equals(source.getInstanceId(), vm.getId())
                        || !Objects.equals(source.getPoolId(), work.getSourcePoolId())) {
                    throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_CHANGED");
                }
                OfflineVolumePlacement placement = validateOfflineVolumePlacement(source, vm, target, offering.getId());
                if (work.isPreserveFormat() && requiresAllocationConversion(source, placement.disk)) {
                    throw new InvalidParameterValueException("VOLUME_MIGRATION_PLAN_CHANGED");
                }
                copyOfflineStoragePlacement(vm, placement.sourceHost, placement.targetHost, List.of(placement.disk));
            }
        }
        return new Pair<>(JobInfo.Status.SUCCEEDED, fastCloneJobManager.marshallResultObject(Boolean.TRUE));
    }

    private void performOfflineRbdConversion(VmWorkRbdStorageConversion work, VMInstanceVO vm) throws Exception {
        if (vm.getType() != VirtualMachine.Type.User || vm.getHypervisorType() != HypervisorType.KVM ||
                work.getConversionOfferings().isEmpty() || !work.getVolumeToPool().keySet().equals(work.getConversionOfferings().keySet())) {
            throw new InvalidParameterValueException("RBD_CONVERSION_SELECTION_UNSUPPORTED: select a pool and an offering for each disk to convert");
        }
        checkFastCloneOperationAllowed(vm.getId(), "migrate");
        if (CollectionUtils.isNotEmpty(backupDao.listByVmId(null, vm.getId()))) {
            throw new InvalidParameterValueException("RBD_CONVERSION_BACKUP_TRACKING_UNSUPPORTED");
        }
        List<VolumeVO> sources = getSharedMountPointCloneSourceVolumes(vm.getId());
        Set<String> known = sources.stream().map(VolumeVO::getUuid).collect(Collectors.toSet());
        if (!known.containsAll(work.getVolumeToPool().keySet())) {
            throw new InvalidParameterValueException("RBD_CONVERSION_SOURCE_CHANGED");
        }
        Set<StoragePoolVO> beforePools = new HashSet<>();
        Set<StoragePoolVO> afterPools = new HashSet<>();
        List<CloneStorageDisk> plan = new ArrayList<>();
        Account owner = _accountDao.findById(vm.getAccountId());
        DataCenter zone = _entityMgr.findById(DataCenter.class, vm.getDataCenterId());
        for (VolumeVO source : sources) {
            StoragePoolVO origin = source.getPoolId() == null ? null : _storagePoolDao.findById(source.getPoolId());
            beforePools.add(origin);
            if (!work.getConversionOfferings().containsKey(source.getUuid())) {
                afterPools.add(origin);
                continue;
            }
            StoragePoolVO target = _storagePoolDao.findByUuid(work.getVolumeToPool().get(source.getUuid()));
            DiskOfferingVO offering = _diskOfferingDao.findByUuid(work.getConversionOfferings().get(source.getUuid()));
            if (origin == null || target == null || target.getId() == origin.getId() ||
                    target.getStatus() != StoragePoolStatus.Up || target.getDataCenterId() != vm.getDataCenterId() ||
                    source.getState() != Volume.State.Ready || StringUtils.isBlank(source.getPath()) ||
                    source.getSize() == null || source.getSize() <= 0 ||
                    offering == null || offering.getRemoved() != null || offering.getState() != DiskOffering.State.Active ||
                    offering.isUseLocalStorage() != target.isLocal() || offering.getEncrypt() || offering.getShareable() ||
                    offering.getKvdoEnable() || (offering.getDiskSize() != 0 && offering.getDiskSize() != source.getSize())) {
                throw new InvalidParameterValueException("RBD_CONVERSION_TARGET_OFFERING_UNSUPPORTED");
            }
            _accountMgr.checkAccess(owner, offering, zone);
            Map<String, String> intent = VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(offering.getId()));
            Map<String, String> sourceDetails = volumeDetailsDao.listDetailsKeyPairs(source.getId());
            requireOfflineSourceOffering(source);
            if (source.getPassphraseId() != null || source.getKmsKeyId() != null ||
                    CollectionUtils.isNotEmpty(_snapshotDao.listByVolumeId(source.getId())) ||
                    CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vm.getId())) ||
                    (work.isPreserveFormat() && !VolumeAllocationLifecycle.intent(sourceDetails).equals(intent))) {
                throw new InvalidParameterValueException("OFFLINE_MIGRATION_ALLOCATION_UNSUPPORTED");
            }
            verifiedMigrationIntent(origin, target, source.getFormat(), source.getEncryptFormat(), sourceDetails, intent);
            DrVmOperationGuard.check(vm.getId(), Operation.MIGRATE);
            DrVolumeOperationGuard.check(source.getId(), null, DrVolumeOperationGuard.Operation.MIGRATE);
            ablestackBackupOperationGuard.checkLiveMigration(vm.getId());
            ablestackBackupOperationGuard.checkVolumeOperation(source, "migrate the volume");
            afterPools.add(target);
            plan.add(new CloneStorageDisk(source, target, offering, intent));
        }
        HostVO sourceHost = findOfflineConversionHost(vm, beforePools);
        HostVO targetHost = findOfflineConversionHost(vm, afterPools);
        validateStrictHostTagCheck(vm, targetHost);
        Set<String> verified = new HashSet<>();
        Map<Long, Long> targetBytes = new HashMap<>();
        for (CloneStorageDisk disk : plan) {
            StoragePoolVO origin = _storagePoolDao.findById(disk.source.getPoolId());
            requireRbdCopyAgents(sourceHost, origin, targetHost, disk.targetPool, verified);
            if (!storageManager.storagePoolHasEnoughSpace(
                    targetBytes.merge(disk.targetPool.getId(), disk.source.getSize(), Math::addExact), disk.targetPool)) {
                throw new InvalidParameterValueException("RBD_CONVERSION_TARGET_CAPACITY");
            }
            allocationService.validateCreateForOffering(disk.intent, disk.offering.getProvisioningType(), vm.getDataCenterId(),
                    disk.targetPool.getId(), disk.offering.getTagsArray(), disk.targetPool.isLocal(), targetHost.getId());
        }
        copyOfflineStoragePlacement(vm, sourceHost, targetHost, plan);
    }

    private void copyOfflineStoragePlacement(VMInstanceVO vm, HostVO sourceHost, HostVO targetHost,
            List<CloneStorageDisk> plan) throws Exception {
        DataStore staging = requireCloneStagingStore(sourceHost.getDataCenterId());
        List<VolumeVO> staged = new ArrayList<>();
        List<VolumeInfo> migratingSources = new ArrayList<>();
        Long vmId = vm == null ? null : vm.getId();
        boolean committed = false;
        try {
            if (storageOperations != null) {
                storageOperations.offlineConversionTransfer(sourceHost.getId());
            }
            for (CloneStorageDisk disk : plan) {
                VolumeInfo source = Transaction.execute((TransactionCallback<VolumeInfo>) status -> {
                    VolumeVO locked = _volsDao.lockRow(disk.source.getId(), true);
                    requireUnchangedMigrationSource(disk.source, locked, vmId, Volume.State.Ready);
                    VolumeInfo info = volFactory.getVolume(locked.getId());
                    info.processEvent(Event.MigrationRequested);
                    return info;
                });
                migratingSources.add(source);
            }
            for (CloneStorageDisk disk : plan) {
                if (storageOperations != null) {
                    storageOperations.offlineConversionTransfer(sourceHost.getId());
                }
                VolumeVO target = allocateOfflineConversionTarget(disk);
                staged.add(target);
                copyCloneDiskThroughImageStore(sourceHost, targetHost, disk.source, disk.source.getPath(), target, staging);
            }
            if (storageOperations != null) {
                storageOperations.checkpoint(com.cloud.vm.VmStorageOperationVO.Phase.VERIFYING,
                        com.cloud.vm.VmStorageOperationVO.Kind.OFFLINE_STORAGE_MIGRATION, sourceHost.getId());
            }
            switchOfflineConversionDisks(vm, targetHost, plan, staged);
            committed = true;
        } finally {
            if (!committed) {
                for (VolumeInfo source : migratingSources) {
                    source.processEvent(Event.OperationFailed);
                }
                for (VolumeVO target : staged) {
                    retireOfflineConversionVolume(target.getId());
                }
            }
        }
        for (CloneStorageDisk disk : plan) {
            retireOfflineConversionVolume(disk.source.getId());
        }
    }

    @Override
    public LiveVmStorageMigrationPlanResponse getSameHostVmStorageMigrationPlan(long vmId, long hostId, Map<String, String> mappings) {
        requireSameHostStorageAdmin();
        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        HostVO host = _hostDao.findById(hostId);
        if (vm == null || host == null) {
            throw new InvalidParameterValueException("SAME_HOST_VM_NOT_RUNNING");
        }
        var response = new LiveVmStorageMigrationPlanResponse(vm.getUuid(), host.getUuid());
        try {
            List<CloneStorageDisk> plan = validateSameHostStoragePlan(vm, host, mappings);
            for (CloneStorageDisk disk : plan) {
                response.addDisk(new LiveVmStorageMigrationPlanResponse.Disk(disk.source.getUuid(),
                        _storagePoolDao.findById(disk.source.getPoolId()).getUuid(), disk.targetPool.getUuid(),
                        disk.targetPool.getName(), true, null));
            }
            response.setResult(true, plan.isEmpty() ? "SAME_HOST_SELECT_STORAGE" : null);
        } catch (CloudRuntimeException error) {
            response.setResult(true, error.getMessage());
        }
        return response;
    }

    private void requireSameHostStorageAdmin() {
        if (!_accountMgr.isRootAdmin(CallContext.current().getCallingAccount().getId())) {
            throw new PermissionDeniedException("Only root administrators can move storage on the current host");
        }
    }

    @Override
    public VolumeMigrationPlanResponse getVolumeMigrationPlan(long volumeId, Long poolId, Long offeringId) {
        requireSameHostStorageAdmin();
        VolumeVO volume = requireMigrationVolume(volumeId);
        StoragePoolVO source = _storagePoolDao.findById(volume.getPoolId());
        VolumeMigrationPlanResponse response = new VolumeMigrationPlanResponse(source.getUuid());
        if (poolId == null) {
            response.setPools(_storagePoolDao.listByDataCenterId(volume.getDataCenterId()).stream()
                    .filter(pool -> pool.getId() != source.getId())
                    .filter(pool -> pool.getPoolType() == StoragePoolType.SharedMountPoint
                            || pool.isLocal() && pool.getPoolType() == StoragePoolType.Filesystem
                            || VolumeAllocationLifecycle.isRbdLiveMigrationPool(pool))
                    .map(pool -> new VolumeMigrationPlanResponse.Pool(pool.getUuid(), pool.getName()))
                    .sorted(Comparator.comparing(VolumeMigrationPlanResponse.Pool::getName)).collect(Collectors.toList()));
            return response;
        }
        VMInstanceVO vm = volume.getInstanceId() == null ? null : _vmInstanceDao.findById(volume.getInstanceId());
        try {
            CloneStorageDisk disk = validateIndividualVolumePlacement(volume, vm, poolId, offeringId);
            String format = disk.intent.get(VolumeAllocationPolicy.FORMAT);
            response.setPlacement(format, disk.intent.get(VolumeAllocationPolicy.POLICY), disk.offering.getUuid(), disk.offering.getName(),
                    requiresAllocationConversion(volume, disk));
        } catch (CloudRuntimeException error) {
            response.setReason(error.getMessage());
        }
        return response;
    }

    private VolumeVO requireMigrationVolume(long volumeId) {
        VolumeVO volume = _volsDao.findById(volumeId);
        if (volume == null || volume.getPoolId() == null || volume.getRemoved() != null
                || _storagePoolDao.findById(volume.getPoolId()) == null) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_CHANGED");
        }
        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, volume);
        if (VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(volume.getId())).isEmpty()) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_POLICY_REQUIRED");
        }
        return volume;
    }

    private CloneStorageDisk validateIndividualVolumePlacement(VolumeVO volume, VMInstanceVO vm, long poolId, Long offeringId) {
        StoragePoolVO target = _storagePoolDao.findById(poolId);
        if (target == null || target.getId() == volume.getPoolId() || target.getDataCenterId() != volume.getDataCenterId()
                || target.getStatus() != StoragePoolStatus.Up) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_TARGET_UNAVAILABLE");
        }
        if (vm == null || vm.getState() != State.Running) {
            return validateOfflineVolumePlacement(volume, vm, target, offeringId).disk;
        }
        DrVolumeOperationGuard.check(volume.getId(), null, DrVolumeOperationGuard.Operation.MIGRATE);
        ablestackBackupOperationGuard.checkVolumeOperation(volume, "migrate the volume");
        return validateSameHostStoragePlan(vm, vm.getHostId() == null ? null : _hostDao.findById(vm.getHostId()),
                Map.of(volume.getUuid(), target.getUuid()), offeringId, true).get(0);
    }

    @Override
    public Volume migrateAllocatedVolume(MigrateVolumeCmd cmd) {
        requireSameHostStorageAdmin();
        VolumeVO volume = requireMigrationVolume(cmd.getVolumeId());
        if (!Objects.equals(cmd.getSourcePoolId(), volume.getPoolId())) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_CHANGED");
        }
        VMInstanceVO vm = volume.getInstanceId() == null ? null : _vmInstanceDao.findById(volume.getInstanceId());
        CloneStorageDisk disk = validateIndividualVolumePlacement(volume, vm, cmd.getStoragePoolId(), cmd.getNewDiskOfferingId());
        boolean running = vm != null && vm.getState() == State.Running;
        boolean convert = requiresAllocationConversion(volume, disk);
        if (running != cmd.isLiveMigrate() || convert != cmd.isConvertFormat() || convert && cmd.getNewDiskOfferingId() == null) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_PLAN_CHANGED");
        }
        Map<String, String> mapping = Map.of(volume.getUuid(), disk.targetPool.getUuid());
        if (running) {
            submitSameHostStorageWork(vm.getId(), vm.getHostId(), mapping, volume.getPoolId(), disk.offering.getId());
        } else if (vm != null) {
            submitOfflineStoragePlacement(vm, mapping, Map.of(volume.getUuid(), disk.offering.getUuid()), !convert, volume.getPoolId());
        } else {
            OfflineVolumePlacement placement = validateOfflineVolumePlacement(volume, null, disk.targetPool, disk.offering.getId());
            try {
                copyOfflineStoragePlacement(null, placement.sourceHost, placement.targetHost, List.of(placement.disk));
            } catch (CloudRuntimeException error) {
                throw error;
            } catch (Exception error) {
                throw new CloudRuntimeException("VOLUME_MIGRATION_COPY_FAILED", error);
            }
        }
        return _volsDao.findByUuid(volume.getUuid());
    }

    private static final class OfflineVolumePlacement {
        private final CloneStorageDisk disk;
        private final HostVO sourceHost;
        private final HostVO targetHost;

        private OfflineVolumePlacement(CloneStorageDisk disk, HostVO sourceHost, HostVO targetHost) {
            this.disk = disk;
            this.sourceHost = sourceHost;
            this.targetHost = targetHost;
        }
    }

    private OfflineVolumePlacement validateOfflineVolumePlacement(VolumeVO source, VMInstanceVO vm, StoragePoolVO target, Long offeringId) {
        StoragePoolVO origin = _storagePoolDao.findById(source.getPoolId());
        if ((vm == null && (source.getInstanceId() != null || source.getVolumeType() != Volume.Type.DATADISK))
                || (vm != null && (vm.getState() != State.Stopped || vm.getType() != VirtualMachine.Type.User
                    || vm.getHypervisorType() != HypervisorType.KVM || !Objects.equals(source.getInstanceId(), vm.getId())))
                || source.getState() != Volume.State.Ready || StringUtils.isBlank(source.getPath())
                || source.getSize() == null || source.getSize() <= 0 || source.getPassphraseId() != null || source.getKmsKeyId() != null
                || CollectionUtils.isNotEmpty(_snapshotDao.listByVolumeId(source.getId()))) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_UNSUPPORTED");
        }
        requireOfflineSourceOffering(source);
        DrVolumeOperationGuard.check(source.getId(), null, DrVolumeOperationGuard.Operation.MIGRATE);
        ablestackBackupOperationGuard.checkVolumeOperation(source, "migrate the volume");
        if (vm != null) {
            checkFastCloneOperationAllowed(vm.getId(), "migrate");
            DrVmOperationGuard.check(vm.getId(), Operation.MIGRATE);
            ablestackBackupOperationGuard.checkLiveMigration(vm.getId());
            if (CollectionUtils.isNotEmpty(backupDao.listByVmId(null, vm.getId()))
                    || CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vm.getId()))) {
                throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_UNSUPPORTED");
            }
        }
        if (origin == null || target.getId() == origin.getId() || target.getDataCenterId() != source.getDataCenterId()
                || target.getStatus() != StoragePoolStatus.Up) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_TARGET_UNAVAILABLE");
        }
        Map<String, String> details = volumeDetailsDao.listDetailsKeyPairs(source.getId());
        Map<String, String> intent = verifiedMigrationIntent(origin, target, source.getFormat(), source.getEncryptFormat(), details,
                offeringId == null ? null : VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(offeringId)));

        Set<StoragePoolVO> after = new HashSet<>();
        after.add(target);
        if (vm != null) {
            getSharedMountPointCloneSourceVolumes(vm.getId()).stream().filter(other -> other.getId() != source.getId())
                    .map(other -> other.getPoolId() == null ? null : _storagePoolDao.findById(other.getPoolId())).forEach(after::add);
        }
        HostVO sourceHost = findOfflineVolumeHost(source.getDataCenterId(), vm, Set.of(origin));
        HostVO targetHost = findOfflineVolumeHost(source.getDataCenterId(), vm, after);
        if (vm != null) {
            validateStrictHostTagCheck(vm, targetHost);
        }
        requireRbdCopyAgents(sourceHost, origin, targetHost, target, new HashSet<>());
        requireCloneStagingStore(source.getDataCenterId());
        if (!storageManager.storagePoolHasEnoughSpace(source.getSize(), target)) {
            throw new InvalidParameterValueException("RBD_CONVERSION_TARGET_CAPACITY");
        }
        DiskOfferingVO offering = findVolumeMigrationOffering(source, target, targetHost, offeringId, intent);
        return new OfflineVolumePlacement(new CloneStorageDisk(source, target, offering, intent), sourceHost, targetHost);
    }

    private void requireOfflineSourceOffering(VolumeVO source) {
        DiskOfferingVO sourceOffering = _diskOfferingDao.findById(source.getDiskOfferingId());
        if (sourceOffering == null || sourceOffering.getEncrypt() || sourceOffering.getShareable() || sourceOffering.getKvdoEnable()) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_UNSUPPORTED");
        }
    }

    private boolean requiresAllocationConversion(VolumeVO volume, CloneStorageDisk disk) {
        return !VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(volume.getId())).equals(disk.intent);
    }

    // The allocation contract is shared. Host visibility, agent capabilities and the
    // copy protocol are checked separately for offline copies and live mirrors.
    static Map<String, String> verifiedMigrationIntent(StoragePool origin, StoragePool target, ImageFormat actualFormat,
            String encryption, Map<String, String> details, Map<String, String> selected) {
        Map<String, String> requested = VolumeAllocationLifecycle.intent(details);
        if (actualFormat == null || StringUtils.isNotBlank(encryption) || !supportsMigrationAllocation(origin, requested)
                || !actualFormat.name().equalsIgnoreCase(requested.get(VolumeAllocationPolicy.FORMAT))
                || !VolumeAllocationPolicy.executionBackend(origin.getPoolType()).equals(details.get(VolumeAllocationPolicy.BACKEND))
                || !"verified".equals(VolumeAllocationPolicy.describe(details, null, actualFormat.name()).get("evidence"))) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_UNSUPPORTED");
        }
        Map<String, String> result = selected == null ? requested : selected;
        if (selected == null && !supportsMigrationAllocation(target, requested)) {
            if (VolumeAllocationLifecycle.isRbdLiveMigrationPool(target)) {
                boolean thick = Set.of("falloc", "full").contains(requested.get(VolumeAllocationPolicy.POLICY));
                result = VolumeAllocationPolicy.request(thick ? "full" : "off", "raw", null);
            } else {
                result = actualFormat == ImageFormat.RAW ? VolumeAllocationPolicy.request("off", "raw", null)
                        : VolumeAllocationPolicy.request("metadata", "qcow2", null);
            }
        }
        if (!supportsMigrationAllocation(target, result)) {
            throw new InvalidParameterValueException("VOLUME_MIGRATION_TARGET_OFFERING_UNAVAILABLE");
        }
        return result;
    }

    private static boolean supportsMigrationAllocation(StoragePool pool, Map<String, String> intent) {
        if (pool == null || pool.isManaged() || intent.isEmpty()) {
            return false;
        }
        String policy = intent.get(VolumeAllocationPolicy.POLICY);
        boolean raw = "raw".equals(intent.get(VolumeAllocationPolicy.FORMAT));
        if (VolumeAllocationLifecycle.isRbdLiveMigrationPool(pool)) {
            return raw && ("off".equals(policy) || "full".equals(policy));
        }
        boolean fileDefault = raw ? "off".equals(policy) : "metadata".equals(policy);
        if (pool.getPoolType() == StoragePoolType.SharedMountPoint) {
            return fileDefault || "falloc".equals(policy) || "full".equals(policy);
        }
        return pool.getPoolType() == StoragePoolType.Filesystem && pool.isLocal() && fileDefault;
    }

    private DiskOfferingVO findVolumeMigrationOffering(VolumeVO source, StoragePoolVO pool, HostVO host, Long offeringId,
            Map<String, String> intent) {
        Account owner = _accountDao.findById(source.getAccountId());
        DataCenter zone = _entityMgr.findById(DataCenter.class, source.getDataCenterId());
        List<DiskOfferingVO> candidates = _diskOfferingDao.listAllActiveAndNonComputeDiskOfferings().stream()
                .filter(candidate -> offeringId == null || candidate.getId() == offeringId)
                .sorted(Comparator.comparing((DiskOfferingVO candidate) -> candidate.getId() != source.getDiskOfferingId())
                        .thenComparingLong(DiskOfferingVO::getId)).collect(Collectors.toList());
        for (DiskOfferingVO candidate : candidates) {
            if (candidate.isUseLocalStorage() != pool.isLocal() || candidate.getEncrypt() || candidate.getShareable()
                    || candidate.getKvdoEnable() || candidate.getDiskSize() != 0 && candidate.getDiskSize() != source.getSize()
                    || !intent.equals(VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(candidate.getId())))) {
                continue;
            }
            try {
                _accountMgr.checkAccess(owner, candidate, zone);
                allocationService.validateCreateForOffering(intent, candidate.getProvisioningType(), source.getDataCenterId(),
                        pool.getId(), candidate.getTagsArray(), pool.isLocal(), host.getId());
                return candidate;
            } catch (CloudRuntimeException incompatible) {
                logger.debug("Disk offering {} is unavailable for volume migration", candidate.getUuid(), incompatible);
            }
        }
        throw new InvalidParameterValueException("VOLUME_MIGRATION_TARGET_OFFERING_UNAVAILABLE");
    }

    private HostVO findOfflineVolumeHost(long zoneId, VMInstanceVO vm, Set<StoragePoolVO> pools) {
        if (vm != null) {
            return findOfflineConversionHost(vm, pools);
        }
        return _hostDao.listAllRoutingHostsByZoneAndHypervisorType(zoneId, HypervisorType.KVM).stream()
                .filter(host -> isAvailableCloneHost(host, zoneId) && pools.stream().allMatch(pool -> canAccessCloneCopyPool(pool, host, true)))
                .min(Comparator.comparingLong(HostVO::getId))
                .orElseThrow(() -> new InvalidParameterValueException("RBD_CONVERSION_POOL_ACCESS_MISMATCH"));
    }

    private List<CloneStorageDisk> validateSameHostStoragePlan(VMInstanceVO vm, HostVO host, Map<String, String> mappings) {
        return validateSameHostStoragePlan(vm, host, mappings, null, false);
    }

    private List<CloneStorageDisk> validateSameHostStoragePlan(VMInstanceVO vm, HostVO host, Map<String, String> mappings,
            Long offeringId, boolean allowConversion) {
        if (vm == null || vm.getType() != VirtualMachine.Type.User || vm.getHypervisorType() != HypervisorType.KVM
                || vm.getState() != State.Running || host == null || !Objects.equals(vm.getHostId(), host.getId())
                || !isAvailableCloneHost(host, vm.getDataCenterId())) {
            throw new InvalidParameterValueException("SAME_HOST_VM_NOT_RUNNING");
        }
        checkFastCloneOperationAllowed(vm.getId(), "migrate");
        DrVmOperationGuard.check(vm.getId(), Operation.MIGRATE);
        ftctlLifecyclePolicy.checkVmOperation(vm.getId(), "migrate");
        ablestackBackupOperationGuard.checkLiveMigration(vm.getId());
        ServiceOffering offering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
        if (offering == null || offering.isVolatileVm() || offering.getVgpuProfileId() != null ||
                CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vm.getId())) ||
                CollectionUtils.isNotEmpty(backupDao.listByVmId(null, vm.getId()))) {
            throw new InvalidParameterValueException("SAME_HOST_VM_STORAGE_UNSUPPORTED");
        }
        var probe = allowConversion ? SameHostStorageMigrationCommand.probeAllocation()
                : new SameHostStorageMigrationCommand(SameHostStorageMigrationCommand.Action.Probe, null, null, List.of());
        Answer capability = _agentMgr.easySend(host.getId(), probe);
        if (!(capability instanceof SameHostStorageMigrationAnswer) || !capability.getResult()) {
            throw new InvalidParameterValueException("SAME_HOST_AGENT_UNSUPPORTED");
        }
        boolean allocationAware = SameHostStorageMigrationCommand.ALLOCATION_CAPABILITY.equals(capability.getDetails());
        boolean mixedFormatAvailable = allocationAware || SameHostStorageMigrationCommand.FORMAT_CONVERSION_CAPABILITY.equals(capability.getDetails());
        boolean krbdAvailable = mixedFormatAvailable || SameHostStorageMigrationCommand.KRBD_CAPABILITY.equals(capability.getDetails());
        List<VolumeVO> volumes = getSharedMountPointCloneSourceVolumes(vm.getId());
        if (mappings.isEmpty()) {
            Set<String> verified = new HashSet<>();
            List<StoragePoolVO> pools = cloneStoragePoolHostDao.listByHostId(host.getId()).stream()
                    .map(ref -> _storagePoolDao.findById(ref.getPoolId()))
                    .filter(pool -> canAccessCloneCopyPool(pool, host, krbdAvailable)).collect(Collectors.toList());
            if (volumes.stream().noneMatch(source -> pools.stream().anyMatch(pool -> sameHostDiskSupported(source, pool, host, verified, krbdAvailable)))) {
                throw new InvalidParameterValueException("SAME_HOST_NO_ELIGIBLE_TARGET");
            }
            return List.of();
        }

        List<CloneStorageDisk> plan = new ArrayList<>();
        Set<String> verified = new HashSet<>();
        Map<Long, Long> targetBytes = new HashMap<>();
        for (VolumeVO source : volumes) {
            String targetUuid = mappings.get(source.getUuid());
            if (targetUuid == null) {
                continue;
            }
            StoragePoolVO pool = _storagePoolDao.findByUuid(targetUuid);
            StoragePoolVO origin = source.getPoolId() == null ? null : _storagePoolDao.findById(source.getPoolId());
            var details = volumeDetailsDao.listDetailsKeyPairs(source.getId());
            boolean mixed = allowConversion && (VolumeAllocationLifecycle.isRbdLiveMigrationPool(origin)
                    != VolumeAllocationLifecycle.isRbdLiveMigrationPool(pool));
            Map<String, String> intent;
            if (allowConversion && allocationAware) {
                if (!sameHostDiskPrerequisites(source, origin, pool, host, true)) {
                    throw new InvalidParameterValueException("SAME_HOST_DISK_OR_POOL_UNSUPPORTED");
                }
                intent = verifiedMigrationIntent(origin, pool, source.getFormat(), source.getEncryptFormat(), details,
                        offeringId == null ? null : VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(offeringId)));
                boolean endpointsReady = VolumeAllocationLifecycle.usesRbd(origin, pool)
                        ? verifyLiveRbdEndpoints(source, host.getId(), origin, host.getId(), pool, mixed, verified)
                        : verifySameHostFileEndpoint(origin, host, verified) && verifySameHostFileEndpoint(pool, host, verified);
                if (!endpointsReady) {
                    throw new InvalidParameterValueException("VOLUME_MIGRATION_LIVE_CONVERSION_UNAVAILABLE");
                }
            } else if (mixed) {
                intent = VolumeAllocationLifecycle.rbdFormatConversionTarget(pool);
                if (!mixedFormatAvailable || !sameHostDiskPrerequisites(source, origin, pool, host, true)
                        || !VolumeAllocationLifecycle.supportsRbdFormatConversion(details, intent, origin, pool,
                                source.getFormat(), source.getEncryptFormat())
                        || !verifyLiveRbdEndpoints(source, host.getId(), origin, host.getId(), pool, true, verified)) {
                    throw new InvalidParameterValueException("VOLUME_MIGRATION_LIVE_CONVERSION_UNAVAILABLE");
                }
            } else {
                if (!sameHostDiskSupported(source, pool, host, verified, krbdAvailable)) {
                    throw new InvalidParameterValueException("SAME_HOST_DISK_OR_POOL_UNSUPPORTED");
                }
                intent = VolumeAllocationLifecycle.intent(details);
            }
            DiskOfferingVO selected = findVolumeMigrationOffering(source, pool, host, offeringId, intent);
            if (!storageManager.storagePoolHasEnoughSpace(targetBytes.merge(pool.getId(), source.getSize(), Math::addExact), pool)) {
                throw new InvalidParameterValueException("SAME_HOST_TARGET_CAPACITY");
            }
            plan.add(new CloneStorageDisk(source, pool, selected, intent));
        }
        if (plan.size() != mappings.size()) {
            throw new InvalidParameterValueException("SAME_HOST_DISK_PLAN_INVALID");
        }
        return plan;
    }

    private boolean sameHostDiskSupported(VolumeVO volume, StoragePoolVO target, HostVO host, Set<String> verified, boolean krbdAvailable) {
        StoragePoolVO source = volume.getPoolId() == null ? null : _storagePoolDao.findById(volume.getPoolId());
        if (!sameHostDiskPrerequisites(volume, source, target, host, krbdAvailable)) {
            return false;
        }
        Map<String, String> details = volumeDetailsDao.listDetailsKeyPairs(volume.getId());
        if (VolumeAllocationLifecycle.usesRbd(source, target)) {
            return krbdAvailable && VolumeAllocationLifecycle.isRbdLiveMigrationPool(source)
                    && VolumeAllocationLifecycle.isRbdLiveMigrationPool(target)
                    && VolumeAllocationLifecycle.supportsRbdLiveMigration(details, source, target, volume.getFormat(), volume.getEncryptFormat())
                    && verifyLiveRbdEndpoints(volume, host.getId(), source, host.getId(), target, false, verified);
        }
        return volume.getFormat() == ImageFormat.QCOW2
                && VolumeAllocationLifecycle.supportsLocalLiveMigration(details, source, target, volume.getFormat(), volume.getEncryptFormat())
                && verifySameHostFileEndpoint(source, host, verified) && verifySameHostFileEndpoint(target, host, verified);
    }

    private boolean sameHostDiskPrerequisites(VolumeVO volume, StoragePoolVO source, StoragePoolVO target, HostVO host, boolean krbdAvailable) {
        if (!canAccessCloneCopyPool(source, host, krbdAvailable) || !canAccessCloneCopyPool(target, host, krbdAvailable)
                || source.getId() == target.getId() || Objects.equals(source.getPath(), target.getPath())
                || source.isLocal() && target.isLocal() || volume.getState() != Volume.State.Ready
                || volume.getSize() == null || volume.getSize() <= 0
                || StringUtils.isBlank(volume.getPath()) || volume.getPassphraseId() != null || volume.getKmsKeyId() != null
                || CollectionUtils.isNotEmpty(_snapshotDao.listByVolumeId(volume.getId()))) {
            return false;
        }
        DiskOfferingVO offering = _diskOfferingDao.findById(volume.getDiskOfferingId());
        return offering != null && !offering.getEncrypt() && !offering.getShareable() && !offering.getKvdoEnable();
    }

    private boolean verifySameHostFileEndpoint(StoragePoolVO pool, HostVO host, Set<String> verified) {
        if (pool.isLocal() || verified.contains(pool.getUuid())) {
            return true;
        }
        Answer response = _agentMgr.easySend(host.getId(), new GetVolumeAllocationCapabilitiesCommand(pool.getUuid(), "qcow2", "create"));
        if (!(response instanceof GetVolumeAllocationCapabilitiesAnswer) || !response.getResult()) {
            return false;
        }
        var capability = (GetVolumeAllocationCapabilitiesAnswer) response;
        return "GFS2".equals(capability.getBackend()) && pool.getUuid().equals(capability.getPoolUuid())
                && verified.add(pool.getUuid());
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_MIGRATE, eventDescription = "moving storage on the current host", async = true)
    public UserVm migrateVmStorageOnSameHost(long vmId, long hostId, Map<String, String> mappings) {
        requireSameHostStorageAdmin();
        if (mappings.isEmpty()) {
            throw new InvalidParameterValueException("SAME_HOST_SELECT_STORAGE");
        }
        submitSameHostStorageWork(vmId, hostId, mappings, null, null);
        return (UserVm)findMigratedVm(vmId, VirtualMachine.Type.User);
    }

    private void submitSameHostStorageWork(long vmId, long hostId, Map<String, String> mappings, Long sourcePoolId, Long offeringId) {
        AsyncJobExecutionContext context = AsyncJobExecutionContext.getCurrentExecutionContext();
        CallContext caller = CallContext.current();
        var work = new VmWorkSameHostStorageMigration(caller.getCallingUserId(), caller.getCallingAccountId(), vmId,
                VM_WORK_JOB_HANDLER, hostId, mappings, sourcePoolId, offeringId);
        AsyncJob result;
        try {
            result = waitForVmStorageWork(context, submitVmStorageWork(work));
        } catch (InsufficientCapacityException | ConcurrentOperationException | ResourceUnavailableException error) {
            throw new CloudRuntimeException("SAME_HOST_STORAGE_MIGRATION_FAILED", error);
        }
        if (result == null || result.getStatus() != JobInfo.Status.SUCCEEDED) {
            Object failure = result == null ? null : fastCloneJobManager.unmarshallResultObject(result);
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            throw new CloudRuntimeException("SAME_HOST_STORAGE_MIGRATION_FAILED", failure instanceof Throwable ? (Throwable) failure : null);
        }
    }

    @com.cloud.utils.ReflectionUse
    protected Pair<JobInfo.Status, String> orchestrateSameHostStorageMigration(VmWorkSameHostStorageMigration work) throws Exception {
        VMInstanceVO vm = _vmInstanceDao.findById(work.getVmId());
        if (vm == null) {
            throw new InvalidParameterValueException("SAME_HOST_VM_NOT_RUNNING");
        }
        try (org.apache.cloudstack.storage.sharedfs.SharedFSDeletionPowerGuard guard =
                org.apache.cloudstack.storage.sharedfs.SharedFSDeletionPowerGuard.enter(vm.getUuid())) {
            if (work.getSourcePoolId() != null) {
                VolumeVO source = _volsDao.findByUuid(work.getVolumeToPool().keySet().iterator().next());
                if (source == null || !Objects.equals(source.getPoolId(), work.getSourcePoolId())) {
                    throw new InvalidParameterValueException("VOLUME_MIGRATION_SOURCE_CHANGED");
                }
                DrVolumeOperationGuard.check(source.getId(), null, DrVolumeOperationGuard.Operation.MIGRATE);
                ablestackBackupOperationGuard.checkVolumeOperation(source, "migrate the volume");
            }
            runSameHostStorageMigration(vm, _hostDao.findById(work.getHostId()), work.getVolumeToPool(), work.getOfferingId(), work.getSourcePoolId() != null);
        }
        return new Pair<>(JobInfo.Status.SUCCEEDED, fastCloneJobManager.marshallResultObject(Boolean.TRUE));
    }

    private void runSameHostStorageMigration(VMInstanceVO vm, HostVO host, Map<String, String> mappings, Long offeringId, boolean allowConversion) throws Exception {
        List<CloneStorageDisk> plan = validateSameHostStoragePlan(vm, host, mappings, offeringId, allowConversion);
        String operation = storageOperations.currentOperation();
        if (operation == null || plan.isEmpty()) {
            throw new CloudRuntimeException("SAME_HOST_DISK_PLAN_INVALID");
        }
        Answer response = _agentMgr.easySend(host.getId(), new ReconcileMigrateCommand(vm.getInstanceName(), vm.getUuid()));
        if (!(response instanceof ReconcileMigrateAnswer)) {
            throw new CloudRuntimeException("SAME_HOST_WRITE_PATH_UNVERIFIED");
        }
        ReconcileMigrateAnswer runtime = (ReconcileMigrateAnswer) response;
        Map<String, SameHostStorageMigrationCommand.Disk> probes = new LinkedHashMap<>();
        for (CloneStorageDisk disk : plan) {
            StoragePoolVO source = _storagePoolDao.findById(disk.source.getPoolId());
            String path = VolumeAllocationLifecycle.liveMigrationDiskPath(source, disk.source.getPath());
            var live = runtime.findLiveDisk(path, disk.source.getFormat().name(), disk.source.getSize())
                    .orElseThrow(() -> new CloudRuntimeException("SAME_HOST_WRITE_PATH_UNVERIFIED"));
            String probePath = VolumeAllocationLifecycle.liveMigrationDiskPath(disk.targetPool, "same-host-probe-" + disk.source.getUuid());
            probes.put(disk.source.getUuid(), new SameHostStorageMigrationCommand.Disk(live.getDevice(), path, probePath, disk.source.getSize(),
                    VolumeAllocationLifecycle.isRbdLiveMigrationPool(source) ? source.getUuid() : null,
                    VolumeAllocationLifecycle.isRbdLiveMigrationPool(disk.targetPool) ? disk.targetPool.getUuid() : null,
                    disk.source.getFormat() == ImageFormat.RAW, "raw".equals(disk.intent.get(VolumeAllocationPolicy.FORMAT))));
        }
        Answer proof = _agentMgr.easySend(host.getId(), new SameHostStorageMigrationCommand(
                SameHostStorageMigrationCommand.Action.Inspect, vm.getInstanceName(), vm.getUuid(), new ArrayList<>(probes.values())));
        if (!(proof instanceof SameHostStorageMigrationAnswer) || !proof.getResult() ||
                ((SameHostStorageMigrationAnswer) proof).getDisks().size() != probes.size()
                || !allSameHostDisksInState(((SameHostStorageMigrationAnswer) proof).getDisks(), SameHostStorageMigrationCommand.State.SOURCE)) {
            throw new CloudRuntimeException("SAME_HOST_WRITE_PATH_UNVERIFIED");
        }
        SameHostStorageMigrationJournal journal = Transaction.execute((TransactionCallback<SameHostStorageMigrationJournal>) status -> {
            VMInstanceVO current = _vmInstanceDao.lockRow(vm.getId(), true);
            if (current == null || current.getState() != State.Running || !Objects.equals(current.getHostId(), host.getId())) {
                throw new CloudRuntimeException("SAME_HOST_VM_NOT_RUNNING");
            }
            List<SameHostStorageMigrationJournal.Move> moves = new ArrayList<>();
            for (CloneStorageDisk disk : plan) {
                VolumeVO source = _volsDao.lockRow(disk.source.getId(), true);
                if (source == null || source.getState() != Volume.State.Ready || !Objects.equals(source.getInstanceId(), vm.getId())
                        || !Objects.equals(source.getPath(), disk.source.getPath()) || !Objects.equals(source.getPoolId(), disk.source.getPoolId())) {
                    throw new CloudRuntimeException("SAME_HOST_DISK_PLAN_INVALID");
                }
                var verifiedDisk = probes.get(source.getUuid());
                VolumeVO target = allocateOfflineConversionTarget(disk);
                var migration = new SameHostStorageMigrationCommand.Disk(verifiedDisk.getDevice(), verifiedDisk.getSource(),
                        VolumeAllocationLifecycle.liveMigrationDiskPath(disk.targetPool, target.getPath()), source.getSize(),
                        verifiedDisk.getSourcePool(), verifiedDisk.getTargetPool(), verifiedDisk.isSourceRaw(), verifiedDisk.isTargetRaw());
                moves.add(new SameHostStorageMigrationJournal.Move(source.getId(), target.getId(), source.getUuid(), migration));
                volFactory.getVolume(source.getId()).processEvent(Event.MigrationRequested);
            }
            var state = new SameHostStorageMigrationJournal(operation, host.getId(), moves);
            saveSameHostStorageJournal(vm.getId(), state);
            return state;
        });

        try {
            for (int index = 0; index < plan.size(); index++) {
                if (storageOperations.cancellationRequested(operation)) {
                    throw new VmStorageOperations.OperationCancelledException();
                }
                createSameHostTarget(host, plan.get(index), journal.getMoves().get(index).getTargetId());
            }
            setSameHostStage(vm.getId(), journal, SameHostStorageMigrationJournal.Stage.COPYING);
            if (!storageOperations.enterPhase(operation, VmStorageOperationVO.Phase.TRANSFERRING,
                    VmStorageOperationVO.Kind.SAME_HOST_STORAGE_MIGRATION, host.getId())) {
                throw new VmStorageOperations.OperationCancelledException();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(StorageManager.KvmStorageOnlineMigrationWait.value());
            while (System.nanoTime() < deadline) {
                if (advanceSameHostStorage(vm, journal)) {
                    return;
                }
                Thread.sleep(1000);
            }
            throw new CloudRuntimeException("SAME_HOST_STORAGE_RECOVERY_REQUIRED");
        } catch (Exception error) {
            storageOperations.complete(operation, VmStorageOperationVO.Phase.RECOVERING, "SAME_HOST_STORAGE_RECOVERY_REQUIRED");
            if (journal.getStage() == SameHostStorageMigrationJournal.Stage.PREPARING ||
                    journal.getStage() == SameHostStorageMigrationJournal.Stage.COPYING) {
                try {
                    setSameHostStage(vm.getId(), journal, SameHostStorageMigrationJournal.Stage.ABORTING);
                    advanceSameHostStorage(vm, journal);
                } catch (RuntimeException recovery) {
                    logger.warn("Same-host storage abort awaits verified source disks for VM {}", vm.getUuid(), recovery);
                }
            }
            throw error;
        }
    }

    private void createSameHostTarget(HostVO host, CloneStorageDisk disk, long id) {
        var volume = volFactory.getVolume(id, _dataStoreMgr.getPrimaryDataStore(disk.targetPool.getId()));
        VolumeObjectTO target = (VolumeObjectTO) volume.getTO();
        target.setAllocation(disk.intent);
        Answer reply = _agentMgr.easySend(host.getId(), new CreateObjectCommand(target));
        if (!(reply instanceof CreateObjectAnswer) || !reply.getResult() || !(((CreateObjectAnswer) reply).getData() instanceof VolumeObjectTO)) {
            throw new CloudRuntimeException("SAME_HOST_TARGET_FILE_UNVERIFIED");
        }
        VolumeObjectTO created = (VolumeObjectTO)((CreateObjectAnswer) reply).getData();
        var receipt = created.getAllocation();
        boolean krbd = VolumeAllocationLifecycle.isRbdLiveMigrationPool(disk.targetPool);
        String observedSource = krbd ? "rbd-du-exact-image-used-size" : "stat-st-blocks-times-512";
        if (!Objects.equals(volume.getPath(), created.getPath()) || !Objects.equals(volume.getSize(), created.getSize())
                || created.getFormat() == null || !created.getFormat().name().equalsIgnoreCase(disk.intent.get(VolumeAllocationPolicy.FORMAT))
                || !disk.intent.equals(VolumeAllocationLifecycle.intent(receipt))
                || !(created.getDataStore() instanceof PrimaryDataStoreTO)
                || !disk.targetPool.getUuid().equals(((PrimaryDataStoreTO) created.getDataStore()).getUuid())
                || !VolumeAllocationPolicy.executionBackend(disk.targetPool.getPoolType()).equals(receipt.get(VolumeAllocationPolicy.BACKEND))
                || !"create".equals(receipt.get(VolumeAllocationPolicy.OPERATION))
                || !observedSource.equals(receipt.get(VolumeAllocationPolicy.OBSERVED_SOURCE))
                || !"verified".equals(VolumeAllocationPolicy.describe(receipt, null, created.getFormat().name()).get("evidence"))) {
            throw new CloudRuntimeException("SAME_HOST_TARGET_FILE_UNVERIFIED");
        }
        Transaction.execute((TransactionCallback<Void>) status -> {
            VolumeVO staged = _volsDao.lockRow(id, true);
            if (staged == null || staged.getState() != Volume.State.Allocated || staged.getInstanceId() != null) {
                throw new CloudRuntimeException("SAME_HOST_DISK_PLAN_INVALID");
            }
            receipt.forEach((key, value) -> volumeDetailsDao.addDetail(id, key, value, false));
            staged.setState(Volume.State.Ready);
            if (!_volsDao.update(id, staged)) {
                throw new CloudRuntimeException("SAME_HOST_TARGET_FILE_UNVERIFIED");
            }
            return null;
        });
    }

    private void saveSameHostStorageJournal(long vmId, SameHostStorageMigrationJournal journal) {
        vmInstanceDetailsDao.addDetail(vmId, VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL, journal.encode(), false);
    }

    private void setSameHostStage(long vmId, SameHostStorageMigrationJournal journal, SameHostStorageMigrationJournal.Stage stage) {
        journal.setStage(stage);
        saveSameHostStorageJournal(vmId, journal);
    }

    @Override
    public void reconcileSameHostStorageMigration(long vmId) {
        var detail = vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL);
        if (detail == null) {
            return;
        }
        SameHostStorageMigrationJournal journal = SameHostStorageMigrationJournal.decode(detail.getValue()).orElse(null);
        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        if (journal == null || vm == null) {
            return;
        }
        try {
            if (journal.getStage() == SameHostStorageMigrationJournal.Stage.PREPARING
                    || journal.getStage() == SameHostStorageMigrationJournal.Stage.COPYING) {
                setSameHostStage(vmId, journal, SameHostStorageMigrationJournal.Stage.ABORTING);
            }
            advanceSameHostStorage(vm, journal);
        } catch (RuntimeException error) {
            storageOperations.complete(journal.getOperationId(), VmStorageOperationVO.Phase.RECOVERING, "SAME_HOST_STORAGE_RECOVERY_REQUIRED");
            logger.debug("Same-host storage migration still needs runtime confirmation for VM {}", vm.getUuid(), error);
        }
    }

    private boolean advanceSameHostStorage(VMInstanceVO vm, SameHostStorageMigrationJournal journal) {
        if (journal.getStage() == SameHostStorageMigrationJournal.Stage.COMMITTED) {
            return finishSameHostStorage(vm, journal, true);
        }
        if (journal.getStage() == SameHostStorageMigrationJournal.Stage.COPYING && storageOperations.cancellationRequested(journal.getOperationId())) {
            throw new VmStorageOperations.OperationCancelledException();
        }
        Map<String, SameHostStorageMigrationAnswer.Observation> observed = sameHostStorageCommand(vm, journal, SameHostStorageMigrationCommand.Action.Inspect);
        if (journal.getStage() == SameHostStorageMigrationJournal.Stage.ABORTING) {
            observed = sameHostStorageCommand(vm, journal, SameHostStorageMigrationCommand.Action.Abort);
            if (!allSameHostDisksInState(observed, SameHostStorageMigrationCommand.State.SOURCE)) {
                return false;
            }
            for (var move : journal.getMoves()) {
                VolumeInfo source = volFactory.getVolume(move.getSourceId());
                if (source.getState() == Volume.State.Migrating) {
                    source.processEvent(Event.OperationFailed);
                }
            }
            return finishSameHostStorage(vm, journal, false);
        }
        if (observed.values().stream().anyMatch(state -> state.getState() == SameHostStorageMigrationCommand.State.SOURCE)) {
            observed = sameHostStorageCommand(vm, journal, SameHostStorageMigrationCommand.Action.Start);
        }
        if (journal.getStage() == SameHostStorageMigrationJournal.Stage.COPYING) {
            int progress = (int)(observed.values().stream().mapToDouble(SameHostStorageMigrationAnswer.Observation::fraction).average().orElse(0) * 100);
            storageOperations.recordSameHostProgress(journal.getOperationId(), Math.min(99, progress));
            if (!allSameHostDisksInState(observed, SameHostStorageMigrationCommand.State.READY)) {
                return false;
            }
            if (!storageOperations.enterPhase(journal.getOperationId(), VmStorageOperationVO.Phase.SWITCHING, null, null)) {
                throw new VmStorageOperations.OperationCancelledException();
            }
            setSameHostStage(vm.getId(), journal, SameHostStorageMigrationJournal.Stage.CUTOVER);
        }
        if (observed.values().stream().allMatch(state -> state.getState() == SameHostStorageMigrationCommand.State.READY
                || state.getState() == SameHostStorageMigrationCommand.State.TARGET)
                && !allSameHostDisksInState(observed, SameHostStorageMigrationCommand.State.TARGET)) {
            observed = sameHostStorageCommand(vm, journal, SameHostStorageMigrationCommand.Action.Pivot);
        }
        if (!allSameHostDisksInState(observed, SameHostStorageMigrationCommand.State.TARGET)) {
            return false;
        }
        publishSameHostStorage(vm, journal);
        return finishSameHostStorage(vm, journal, true);
    }

    private boolean allSameHostDisksInState(Map<String, SameHostStorageMigrationAnswer.Observation> disks, SameHostStorageMigrationCommand.State state) {
        return disks.values().stream().allMatch(disk -> disk.getState() == state);
    }

    private Map<String, SameHostStorageMigrationAnswer.Observation> sameHostStorageCommand(VMInstanceVO vm,
            SameHostStorageMigrationJournal journal, SameHostStorageMigrationCommand.Action action) {
        HostVO host = _hostDao.findById(journal.getHostId());
        if (vm.getState() != State.Running || !Objects.equals(vm.getHostId(), journal.getHostId())
                || !isAvailableCloneHost(host, vm.getDataCenterId())) {
            throw new CloudRuntimeException("SAME_HOST_STORAGE_RECOVERY_REQUIRED");
        }
        List<SameHostStorageMigrationCommand.Disk> disks = journal.getMoves().stream()
                .map(SameHostStorageMigrationJournal.Move::getDisk).collect(Collectors.toList());
        Answer answer = _agentMgr.easySend(journal.getHostId(), new SameHostStorageMigrationCommand(
                action, vm.getInstanceName(), vm.getUuid(), disks, journal.getOperationId()));
        if (!(answer instanceof SameHostStorageMigrationAnswer) || !answer.getResult()) {
            throw new CloudRuntimeException(answer == null ? "SAME_HOST_STORAGE_RECOVERY_REQUIRED" : answer.getDetails());
        }
        var states = ((SameHostStorageMigrationAnswer) answer).getDisks();
        if (states == null || !states.keySet().equals(disks.stream().map(SameHostStorageMigrationCommand.Disk::getDevice).collect(Collectors.toSet()))) {
            throw new CloudRuntimeException("SAME_HOST_WRITE_PATH_UNVERIFIED");
        }
        return states;
    }

    private void publishSameHostStorage(VMInstanceVO vm, SameHostStorageMigrationJournal journal) {
        Transaction.execute((TransactionCallback<Void>) status -> {
            VMInstanceVO current = _vmInstanceDao.lockRow(vm.getId(), true);
            if (current == null || current.getState() != State.Running || !Objects.equals(current.getHostId(), journal.getHostId())) {
                throw new CloudRuntimeException("SAME_HOST_STORAGE_RECOVERY_REQUIRED");
            }
            for (var move : journal.getMoves()) {
                VolumeVO source = _volsDao.lockRow(move.getSourceId(), true);
                VolumeVO target = _volsDao.lockRow(move.getTargetId(), true);
                if (source == null || target == null || !Objects.equals(source.getUuid(), move.getSourceUuid())
                        || !move.getDisk().getSource().equals(VolumeAllocationLifecycle.liveMigrationDiskPath(_storagePoolDao.findById(source.getPoolId()), source.getPath()))
                        || !move.getDisk().getTarget().equals(VolumeAllocationLifecycle.liveMigrationDiskPath(_storagePoolDao.findById(target.getPoolId()), target.getPath()))) {
                    throw new CloudRuntimeException("SAME_HOST_DISK_PLAN_INVALID");
                }
                publishConvertedVolume(vm.getId(), source, target);
            }
            setSameHostStage(vm.getId(), journal, SameHostStorageMigrationJournal.Stage.COMMITTED);
            return null;
        });
    }

    private boolean finishSameHostStorage(VMInstanceVO vm, SameHostStorageMigrationJournal journal, boolean switched) {
        if (journal.getMoves().stream().anyMatch(move -> move.getDisk().isKrbd())) {
            sameHostStorageCommand(vm, journal, switched ? SameHostStorageMigrationCommand.Action.ReleaseSources
                    : SameHostStorageMigrationCommand.Action.ReleaseTargets);
        }
        for (var move : journal.getMoves()) {
            if (!retireOfflineConversionVolume(switched ? move.getSourceId() : move.getTargetId())) {
                return false;
            }
        }
        vmInstanceDetailsDao.removeDetail(vm.getId(), VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL);
        if (switched) {
            storageOperations.complete(journal.getOperationId(), VmStorageOperationVO.Phase.SUCCEEDED, "DESTINATION_VERIFIED");
        } else {
            storageOperations.confirmedRollback(journal.getOperationId());
        }
        return true;
    }

    private HostVO findOfflineConversionHost(VMInstanceVO vm, Set<StoragePoolVO> pools) {
        return _hostDao.listAllRoutingHostsByZoneAndHypervisorType(vm.getDataCenterId(), HypervisorType.KVM).stream()
                .filter(host -> isAvailableCloneHost(host, vm.getDataCenterId()) &&
                        pools.stream().allMatch(pool -> canAccessCloneCopyPool(pool, host, true)))
                .min(Comparator.comparing((HostVO host) -> !Objects.equals(host.getId(), vm.getLastHostId())).thenComparingLong(HostVO::getId))
                .orElseThrow(() -> new InvalidParameterValueException("RBD_CONVERSION_POOL_ACCESS_MISMATCH"));
    }

    private VolumeVO allocateOfflineConversionTarget(CloneStorageDisk disk) {
        return Transaction.execute((TransactionCallback<VolumeVO>) status -> {
            VolumeVO target = new VolumeVO(disk.source);
            target.setUuid(_uuidMgr.generateUuid(Volume.class, null));
            target.setInstanceId(null);
            target.setLastId(disk.source.getId());
            target.setLastPoolId(disk.source.getPoolId());
            target.setPoolId(disk.targetPool.getId());
            target.setPoolType(disk.targetPool.getPoolType());
            target.setPodId(disk.targetPool.getPodId());
            target.setDiskOfferingId(disk.offering.getId());
            target.setProvisioningType(disk.offering.getProvisioningType());
            target.setFormat(ImageFormat.valueOf(disk.intent.get(VolumeAllocationPolicy.FORMAT).toUpperCase(Locale.ROOT)));
            target.setPath(target.getUuid());
            target.setFolder(null);
            target.setChainInfo(null);
            target = _volsDao.persist(target);
            long targetId = target.getId();
            disk.intent.forEach((key, value) -> volumeDetailsDao.addDetail(targetId, key, value, false));
            return target;
        });
    }

    private void switchOfflineConversionDisks(VMInstanceVO vm, HostVO targetHost, List<CloneStorageDisk> plan, List<VolumeVO> staged) {
        Transaction.execute((TransactionCallback<Void>) status -> {
            Long vmId = vm == null ? null : vm.getId();
            VMInstanceVO current = vm == null ? null : _vmInstanceDao.lockRow(vmId, true);
            if (vm != null && (current == null || current.getState() != State.Stopped)) {
                throw new CloudRuntimeException("RBD_CONVERSION_SOURCE_CHANGED");
            }
            for (int index = 0; index < plan.size(); index++) {
                VolumeVO original = plan.get(index).source;
                VolumeVO source = _volsDao.lockRow(original.getId(), true);
                VolumeVO target = _volsDao.lockRow(staged.get(index).getId(), true);
                requireUnchangedMigrationSource(original, source, vmId, Volume.State.Migrating);
                publishConvertedVolume(vmId, source, target);
            }
            if (current != null) {
                current.setLastHostId(targetHost.getId());
                if (!_vmInstanceDao.update(current.getId(), current)) {
                    throw new CloudRuntimeException("Unable to record the converted VM storage placement");
                }
            }
            return null;
        });
    }

    private void requireUnchangedMigrationSource(VolumeVO expected, VolumeVO current, Long vmId, Volume.State state) {
        if (current == null || current.getRemoved() != null || current.getState() != state
                || !Objects.equals(expected.getUuid(), current.getUuid()) || !Objects.equals(expected.getPath(), current.getPath())
                || !Objects.equals(expected.getPoolId(), current.getPoolId()) || !Objects.equals(current.getInstanceId(), vmId)
                || !Objects.equals(expected.getDiskOfferingId(), current.getDiskOfferingId())
                || !Objects.equals(expected.getSize(), current.getSize()) || expected.getFormat() != current.getFormat()) {
            throw new CloudRuntimeException("VOLUME_MIGRATION_SOURCE_CHANGED");
        }
    }

    private void publishConvertedVolume(Long vmId, VolumeVO source, VolumeVO target) {
        if (source == null || source.getState() != Volume.State.Migrating || !Objects.equals(source.getInstanceId(), vmId)
                || target == null || target.getState() != Volume.State.Ready || target.getInstanceId() != null
                || !Objects.equals(target.getLastId(), source.getId())) {
            throw new CloudRuntimeException("RBD_CONVERSION_SOURCE_OR_TARGET_CHANGED");
        }
        source.setState(Volume.State.Ready);
        if (!_volsDao.update(source.getId(), source) || !_volsDao.updateUuid(source.getId(), target.getId())) {
            throw new CloudRuntimeException("Unable to publish converted virtual disk");
        }
        if (vmId != null) {
            _volsDao.detachVolume(source.getId());
        }
    }

    private boolean retireOfflineConversionVolume(long volumeId) {
        try {
            VolumeVO current = _volsDao.findById(volumeId);
            if (current == null || current.getRemoved() != null) {
                return true;
            }
            if (current.getInstanceId() != null) {
                return false;
            }
            if (current.getState() != Volume.State.Destroy && current.getState() != Volume.State.Expunging) {
                _volService.destroyVolume(volumeId);
            }
            VolumeInfo disk = volFactory.getVolume(volumeId);
            if (disk == null || _volService.expungeVolumeAsync(disk).get().isSuccess()) {
                return true;
            }
            logger.warn("Converted volume {} requires expunge retry", volumeId);
        } catch (Exception e) {
            logger.warn("Unable to expunge converted volume {}", volumeId, e);
        }
        return false;
    }

    private void checkIfDestinationPoolHasSameStorageAccessGroups(StoragePool destPool, VMInstanceVO vm) {
        Long hostId = vm.getHostId();
        if (hostId != null) {
            Host host = _hostDao.findById(hostId);
            if (!storageManager.checkIfHostAndStoragePoolHasCommonStorageAccessGroups(host, destPool)) {
                throw new InvalidParameterValueException(String.format("Destination pool %s does not have matching storage access groups as host %s", destPool.getName(), host.getName()));
            }
        }
    }

    private void checkDestinationHypervisorType(StoragePool destPool, VMInstanceVO vm) {
        HypervisorType destHypervisorType = destPool.getHypervisor();
        if (destHypervisorType == null) {
            destHypervisorType = _clusterDao.findById(
                    destPool.getClusterId()).getHypervisorType();
        }

        if (vm.getHypervisorType() != destHypervisorType && destHypervisorType != HypervisorType.Any) {
            throw new InvalidParameterValueException("hypervisor is not compatible: dest: " + destHypervisorType.toString() + ", vm: " + vm.getHypervisorType().toString());
        }

    }

    @Override
    public boolean isVMUsingLocalStorage(VMInstanceVO vm) {
        List<VolumeVO> volumes = _volsDao.findByInstance(vm.getId());
        return isAnyVmVolumeUsingLocalStorage(volumes);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_MIGRATE, eventDescription = "migrating VM", async = true)
    public VirtualMachine migrateVirtualMachine(Long vmId, Host destinationHost) throws ResourceUnavailableException, ConcurrentOperationException, ManagementServerException,
    VirtualMachineMigrationException {
        checkFastCloneOperationAllowed(vmId, "migrate");
        // access check - only root admin can migrate VM
        Account caller = CallContext.current().getCallingAccount();
        if (!_accountMgr.isRootAdmin(caller.getId())) {
            if (logger.isDebugEnabled()) {
                logger.debug("Caller is not a root admin, permission denied to migrate the VM");
            }
            throw new PermissionDeniedException("No permission to migrate VM, Only Root Admin can migrate a VM!");
        }

        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        DrVmOperationGuard.check(vmId, Operation.MIGRATE);
        ftctlLifecyclePolicy.checkVmOperation(vmId, "migrate");
        if (vm == null) {
            throw new InvalidParameterValueException("Unable to find the VM by id=" + vmId);
        }
        // business logic
        if (vm.getState() != State.Running) {
            if (logger.isDebugEnabled()) {
                logger.debug("VM is not Running, unable to migrate the vm " + vm);
            }
            InvalidParameterValueException ex = new InvalidParameterValueException("VM is not Running, unable to migrate the vm with specified id");
            ex.addProxyObject(vm.getUuid(), "vmId");
            throw ex;
        }

        checkIfHostOfVMIsInPrepareForMaintenanceState(vm, "Migrate");

        final List<VolumeVO> volumes = _volsDao.findByInstance(vmId);
        for (VolumeVO volume : volumes) {
            DiskOffering dataOffering = _diskOfferingDao.findById(volume.getDiskOfferingId());
            if (dataOffering.getKvdoEnable()) {
                throw new InvalidParameterValueException("Live migration is not possible when using compressed deduplication volumes.");
            }
        }

        if(serviceOfferingDetailsDao.findDetail(vm.getServiceOfferingId(), GPU.Keys.pciDevice.toString()) != null) {
            throw new InvalidParameterValueException("Live Migration of GPU enabled VM is not supported");
        }

        if(serviceOfferingDetailsDao.findDetail(vm.getServiceOfferingId(), GPU.Keys.pciDevice.toString()) != null) {
            throw new InvalidParameterValueException("Live Migration of GPU enabled VM is not supported");
        }

        if (!isOnSupportedHypevisorForMigration(vm)) {
            logger.error(vm + " is not XenServer/VMware/KVM/Ovm/Hyperv, cannot migrate this VM from hypervisor type " + vm.getHypervisorType());
            throw new InvalidParameterValueException("Unsupported Hypervisor Type for VM migration, we support XenServer/VMware/KVM/Ovm/Hyperv/Ovm3 only");
        }

        if (vm.getType().equals(VirtualMachine.Type.User) && vm.getHypervisorType().equals(HypervisorType.LXC)) {
            throw new InvalidParameterValueException("Unsupported Hypervisor Type for User VM migration, we support XenServer/VMware/KVM/Ovm/Hyperv/Ovm3 only");
        }

        if (isVMUsingLocalStorage(vm)) {
            logger.error(vm + " is using Local Storage, cannot migrate this VM.");
            throw new InvalidParameterValueException("Unsupported operation, VM uses Local storage, cannot migrate");
        }

        // check if migrating to same host
        long srcHostId = vm.getHostId();
        Host srcHost = _resourceMgr.getHost(srcHostId);
        if (srcHost == null) {
            throw new InvalidParameterValueException("Cannot migrate VM, host with id: " + srcHostId + " for VM not found");
        }

        DeployDestination dest = null;
        if (destinationHost == null) {
            dest = chooseVmMigrationDestination(vm, srcHost, null);
        } else {
            dest = checkVmMigrationDestination(vm, srcHost, destinationHost);
        }

        // If no suitable destination found then throw exception
        if (dest == null) {
            throw new CloudRuntimeException("Unable to find suitable destination to migrate VM " + vm.getInstanceName());
        }

        if (vm.getType() == VirtualMachine.Type.User) {
            DrVmOperationGuard.checkLiveMigration(vmId, dest.getHost().getId());
        }

        logger.info("Starting migration of VM {} from host {} to host {} ", vm.getInstanceName(), srcHostId, dest.getHost().getId());
        collectVmDiskAndNetworkStatistics(vmId, State.Running);
        _itMgr.migrate(vm.getUuid(), srcHostId, dest);
        return findMigratedVm(vm.getId(), vm.getType());
    }

    private DeployDestination chooseVmMigrationDestination(VMInstanceVO vm, Host srcHost, Long poolId) {
        vm.setLastHostId(null); // Last host does not have higher priority in vm migration
        final ServiceOfferingVO offering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
        final VirtualMachineProfile profile = new VirtualMachineProfileImpl(vm, null, offering, null, null);
        final long srcHostId = srcHost.getId();
        final Host host = _hostDao.findById(srcHostId);
        ExcludeList excludes = new ExcludeList();
        excludes.addHost(srcHostId);
        final DataCenterDeployment plan = _itMgr.getMigrationDeployment(vm, host, poolId, excludes);
        try {
            return _planningMgr.planDeployment(profile, plan, excludes, null);
        } catch (final AffinityConflictException e2) {
            logger.warn("Unable to create deployment, affinity rules associated to the VM conflict", e2);
            throw new CloudRuntimeException("Unable to create deployment, affinity rules associated to the VM conflict");
        } catch (final InsufficientServerCapacityException e3) {
            throw new CloudRuntimeException("Unable to find a server to migrate the vm to");
        }
    }

    protected boolean checkEnforceStrictHostTagCheck(VMInstanceVO vm, HostVO host) {
        ServiceOffering serviceOffering = serviceOfferingDao.findByIdIncludingRemoved(vm.getServiceOfferingId());
        VirtualMachineTemplate template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
        return checkEnforceStrictHostTagCheck(host, serviceOffering, template);
    }

    private boolean checkEnforceStrictHostTagCheck(HostVO host, ServiceOffering serviceOffering, VirtualMachineTemplate template) {
        Set<String> strictHostTags = UserVmManager.getStrictHostTags();
        return host.checkHostServiceOfferingAndTemplateTags(serviceOffering, template, strictHostTags);
    }

    protected void validateStorageAccessGroupsOnHosts(Host srcHost, Host destinationHost) {
        String[] storageAccessGroupsOnSrcHost = storageManager.getStorageAccessGroups(null, null, null, srcHost.getId());
        String[] storageAccessGroupsOnDestHost = storageManager.getStorageAccessGroups(null, null, null, destinationHost.getId());

        List<String> srcHostStorageAccessGroupsList = storageAccessGroupsOnSrcHost != null ? Arrays.asList(storageAccessGroupsOnSrcHost) : Collections.emptyList();
        List<String> destHostStorageAccessGroupsList = storageAccessGroupsOnDestHost != null ? Arrays.asList(storageAccessGroupsOnDestHost) : Collections.emptyList();

        if (CollectionUtils.isEmpty(srcHostStorageAccessGroupsList)) {
            return;
        }

        if (CollectionUtils.isEmpty(destHostStorageAccessGroupsList)) {
            throw new CloudRuntimeException("Source host has storage access groups, but destination host has none.");
        }

        if (!destHostStorageAccessGroupsList.containsAll(srcHostStorageAccessGroupsList)) {
            throw new CloudRuntimeException("Storage access groups on the source and destination hosts did not match.");
        }
    }

    protected void validateStrictHostTagCheck(VMInstanceVO vm, HostVO host) {
        ServiceOffering serviceOffering = serviceOfferingDao.findByIdIncludingRemoved(vm.getServiceOfferingId());
        VirtualMachineTemplate template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());

        if (!checkEnforceStrictHostTagCheck(host, serviceOffering, template)) {
            Set<String> missingTags = host.getHostServiceOfferingAndTemplateMissingTags(serviceOffering, template, UserVmManager.getStrictHostTags());
            logger.error("Cannot deploy VM: {} to host : {} due to tag mismatch. host tags: {}, " +
                            "strict host tags: {} serviceOffering tags: {}, template tags: {}, missing tags: {}",
                    vm, host, host.getHostTags(), UserVmManager.getStrictHostTags(), serviceOffering.getHostTag(), template.getTemplateTag(), missingTags);
            throw new InvalidParameterValueException(String.format("Cannot deploy VM, destination host: %s " +
                    "is not compatible for the VM", host.getName()));
        }
    }

    private DeployDestination checkVmMigrationDestination(VMInstanceVO vm, Host srcHost, Host destinationHost) throws VirtualMachineMigrationException {
        if (destinationHost == null) {
            logger.error("Destination host is null for migration of VM: {}", vm.getInstanceName());
            return null;
        }
        if (destinationHost.getId() == srcHost.getId()) {
            throw new InvalidParameterValueException("Cannot migrate VM, VM is already present on this host, please specify valid destination host to migrate the VM");
        }

        // check if host is UP
        if (destinationHost.getState() != com.cloud.host.Status.Up || destinationHost.getResourceState() != ResourceState.Enabled) {
            throw new InvalidParameterValueException("Cannot migrate VM, destination host is not in correct state, has status: " + destinationHost.getState() + ", state: "
                    + destinationHost.getResourceState());
        }

        if (vm.getType() != VirtualMachine.Type.User) {
            // for System VMs check that the destination host is within the same pod
            if (srcHost.getPodId() != null && !srcHost.getPodId().equals(destinationHost.getPodId())) {
                throw new InvalidParameterValueException("Cannot migrate the VM, destination host is not in the same pod as current host of the VM");
            }
        }

        if (dpdkHelper.isVMDpdkEnabled(vm.getId()) && !dpdkHelper.isHostDpdkEnabled(destinationHost.getId())) {
            throw new CloudRuntimeException("Cannot migrate VM, VM is DPDK enabled VM but destination host is not DPDK enabled");
        }

        HostVO destinationHostVO = _hostDao.findById(destinationHost.getId());
        _hostDao.loadHostTags(destinationHostVO);
        validateStrictHostTagCheck(vm, destinationHostVO);
        validateStorageAccessGroupsOnHosts(srcHost, destinationHost);

        checkHostsDedication(vm, srcHost.getId(), destinationHost.getId());

        // call to core process
        DataCenterVO dcVO = _dcDao.findById(destinationHost.getDataCenterId());
        HostPodVO pod = _podDao.findById(destinationHost.getPodId());
        Cluster cluster = _clusterDao.findById(destinationHost.getClusterId());
        DeployDestination dest = new DeployDestination(dcVO, pod, cluster, destinationHost);

        // check max guest vm limit for the destinationHost
        if (_capacityMgr.checkIfHostReachMaxGuestLimit(destinationHostVO)) {
            if (logger.isDebugEnabled()) {
                logger.debug("Host: {} already has max Running VMs(count includes system VMs), cannot migrate to this host", destinationHost);
            }
            throw new VirtualMachineMigrationException(String.format("Destination host: %s already has max Running VMs(count includes system VMs), cannot migrate to this host", destinationHost));
        }
        //check if there are any ongoing volume snapshots on the volumes associated with the VM.
        Long vmId = vm.getId();
        logger.debug("Checking if there are any ongoing snapshots volumes associated with VM {}", vm);
        if (checkStatusOfVolumeSnapshots(vm, null)) {
            throw new CloudRuntimeException("There is/are unbacked up snapshot(s) on volume(s) attached to this VM, VM Migration is not permitted, please try again later.");
        }
        logger.debug("Found no ongoing snapshots on volumes associated with the vm {}", vm);

        return dest;
    }

    private boolean isOnSupportedHypevisorForMigration(VMInstanceVO vm) {
        return (vm.getHypervisorType().equals(HypervisorType.XenServer) ||
                vm.getHypervisorType().equals(HypervisorType.VMware) ||
                vm.getHypervisorType().equals(HypervisorType.KVM) ||
                vm.getHypervisorType().equals(HypervisorType.Ovm) ||
                vm.getHypervisorType().equals(HypervisorType.Hyperv) ||
                vm.getHypervisorType().equals(HypervisorType.LXC) ||
                vm.getHypervisorType().equals(HypervisorType.Simulator) ||
                vm.getHypervisorType().equals(HypervisorType.Ovm3));
    }

    private boolean checkIfHostIsDedicated(HostVO host) {
        long hostId = host.getId();
        DedicatedResourceVO dedicatedHost = _dedicatedDao.findByHostId(hostId);
        DedicatedResourceVO dedicatedClusterOfHost = _dedicatedDao.findByClusterId(host.getClusterId());
        DedicatedResourceVO dedicatedPodOfHost = _dedicatedDao.findByPodId(host.getPodId());
        if (dedicatedHost != null || dedicatedClusterOfHost != null || dedicatedPodOfHost != null) {
            return true;
        } else {
            return false;
        }
    }

    private void checkIfHostOfVMIsInPrepareForMaintenanceState(VirtualMachine vm, String operation) {
        long hostId = vm.getHostId();
        HostVO host = _hostDao.findById(hostId);
        if (host.getResourceState() != ResourceState.PrepareForMaintenance) {
            return;
        }

        logger.debug("Host is in PrepareForMaintenance state - {} VM operation on the VM: {} is not allowed", operation, vm);
        throw new InvalidParameterValueException(String.format("%s VM operation on the VM: %s is not allowed as host is preparing for maintenance mode", operation, vm));
    }

    private Long accountOfDedicatedHost(HostVO host) {
        long hostId = host.getId();
        DedicatedResourceVO dedicatedHost = _dedicatedDao.findByHostId(hostId);
        DedicatedResourceVO dedicatedClusterOfHost = _dedicatedDao.findByClusterId(host.getClusterId());
        DedicatedResourceVO dedicatedPodOfHost = _dedicatedDao.findByPodId(host.getPodId());
        if (dedicatedHost != null) {
            return dedicatedHost.getAccountId();
        }
        if (dedicatedClusterOfHost != null) {
            return dedicatedClusterOfHost.getAccountId();
        }
        if (dedicatedPodOfHost != null) {
            return dedicatedPodOfHost.getAccountId();
        }
        return null;
    }

    private Long domainOfDedicatedHost(HostVO host) {
        long hostId = host.getId();
        DedicatedResourceVO dedicatedHost = _dedicatedDao.findByHostId(hostId);
        DedicatedResourceVO dedicatedClusterOfHost = _dedicatedDao.findByClusterId(host.getClusterId());
        DedicatedResourceVO dedicatedPodOfHost = _dedicatedDao.findByPodId(host.getPodId());
        if (dedicatedHost != null) {
            return dedicatedHost.getDomainId();
        }
        if (dedicatedClusterOfHost != null) {
            return dedicatedClusterOfHost.getDomainId();
        }
        if (dedicatedPodOfHost != null) {
            return dedicatedPodOfHost.getDomainId();
        }
        return null;
    }

    public void checkHostsDedication(VMInstanceVO vm, long srcHostId, long destHostId) {
        HostVO srcHost = _hostDao.findById(srcHostId);
        HostVO destHost = _hostDao.findById(destHostId);
        boolean srcExplDedicated = checkIfHostIsDedicated(srcHost);
        boolean destExplDedicated = checkIfHostIsDedicated(destHost);
        //if srcHost is explicitly dedicated and destination Host is not
        if (srcExplDedicated && !destExplDedicated) {
            //raise an alert
            String msg = String.format("VM is being migrated from a explicitly dedicated host %s to non-dedicated host %s", srcHost, destHost);
            _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
            logger.warn(msg);
        }
        //if srcHost is non dedicated but destination Host is explicitly dedicated
        if (!srcExplDedicated && destExplDedicated) {
            //raise an alert
            String msg = String.format("VM is being migrated from a non dedicated host %s to a explicitly dedicated host %s", srcHost, destHost);
            _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
            logger.warn(msg);
        }

        //if hosts are dedicated to different account/domains, raise an alert
        if (srcExplDedicated && destExplDedicated) {
            if (!((accountOfDedicatedHost(srcHost) == null) || (accountOfDedicatedHost(srcHost).equals(accountOfDedicatedHost(destHost))))) {
                String msg = String.format("VM is being migrated from host %s explicitly dedicated to account %d to host %s explicitly dedicated to account %d",
                        srcHost, accountOfDedicatedHost(srcHost), destHost, accountOfDedicatedHost(destHost));
                _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
                logger.warn(msg);
            }
            if (!((domainOfDedicatedHost(srcHost) == null) || (domainOfDedicatedHost(srcHost).equals(domainOfDedicatedHost(destHost))))) {
                String msg = String.format("VM is being migrated from host %s explicitly dedicated to domain %d to host %s explicitly dedicated to domain %d",
                        srcHost, domainOfDedicatedHost(srcHost), destHost, domainOfDedicatedHost(destHost));
                _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
                logger.warn(msg);
            }
        }

        // Checks for implicitly dedicated hosts
        ServiceOfferingVO deployPlanner = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
        if (deployPlanner.getDeploymentPlanner() != null && deployPlanner.getDeploymentPlanner().equals("ImplicitDedicationPlanner")) {
            //VM is deployed using implicit planner
            long accountOfVm = vm.getAccountId();
            String msg = String.format("VM of account %d with implicit deployment planner being migrated to host %s", accountOfVm, destHost);
            //Get all vms on destination host
            boolean emptyDestination = false;
            List<VMInstanceVO> vmsOnDest = getVmsOnHost(destHostId);
            if (vmsOnDest == null || vmsOnDest.isEmpty()) {
                emptyDestination = true;
            }

            if (!emptyDestination) {
                //Check if vm is deployed using strict implicit planner
                if (!isServiceOfferingUsingPlannerInPreferredMode(vm.getServiceOfferingId())) {
                    //Check if all vms on destination host are created using strict implicit mode
                    if (!checkIfAllVmsCreatedInStrictMode(accountOfVm, vmsOnDest)) {
                        msg = String.format("Instance of Account %d with strict implicit deployment planner being migrated to host %s not having all Instances strict implicitly dedicated to Account %d", accountOfVm, destHost, accountOfVm);
                    }
                } else {
                    //If vm is deployed using preferred implicit planner, check if all vms on destination host must be
                    //using implicit planner and must belong to same account
                    for (VMInstanceVO vmsDest : vmsOnDest) {
                        ServiceOfferingVO destPlanner = serviceOfferingDao.findById(vm.getId(), vmsDest.getServiceOfferingId());
                        if (!((destPlanner.getDeploymentPlanner() != null && destPlanner.getDeploymentPlanner().equals("ImplicitDedicationPlanner")) && vmsDest.getAccountId() == accountOfVm)) {
                            msg = String.format("Instance of Account %d with preferred implicit deployment planner being migrated to host %s not having all Instances implicitly dedicated to Account %d", accountOfVm, destHost, accountOfVm);
                        }
                    }
                }
            }
            _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
            logger.warn(msg);

        } else {
            //VM is not deployed using implicit planner, check if it migrated between dedicated hosts
            List<PlannerHostReservationVO> reservedHosts = _plannerHostReservationDao.listAllDedicatedHosts();
            boolean srcImplDedicated = false;
            boolean destImplDedicated = false;
            String msg = null;
            for (PlannerHostReservationVO reservedHost : reservedHosts) {
                if (reservedHost.getHostId() == srcHostId) {
                    srcImplDedicated = true;
                }
                if (reservedHost.getHostId() == destHostId) {
                    destImplDedicated = true;
                }
            }
            if (srcImplDedicated) {
                if (destImplDedicated) {
                    msg = String.format("VM is being migrated from implicitly dedicated host %s to another implicitly dedicated host %s", srcHost, destHost);
                } else {
                    msg = String.format("VM is being migrated from implicitly dedicated host %s to shared host %s", srcHost, destHost);
                }
                _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
                logger.warn(msg);
            } else {
                if (destImplDedicated) {
                    msg = String.format("VM is being migrated from shared host %s to implicitly dedicated host %s", srcHost, destHost);
                    _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_USERVM, vm.getDataCenterId(), vm.getPodIdToDeployIn(), msg, msg);
                    logger.warn(msg);
                }
            }
        }
    }

    private List<VMInstanceVO> getVmsOnHost(long hostId) {
        List<VMInstanceVO> vms =  _vmInstanceDao.listUpByHostId(hostId);
        List<VMInstanceVO> vmsByLastHostId = _vmInstanceDao.listByLastHostId(hostId);
        if (vmsByLastHostId.size() > 0) {
            // check if any VMs are within skip.counting.hours, if yes we have to consider the host.
            for (VMInstanceVO stoppedVM : vmsByLastHostId) {
                long secondsSinceLastUpdate = (DateUtil.currentGMTTime().getTime() - stoppedVM.getUpdateTime().getTime()) / 1000;
                if (secondsSinceLastUpdate < capacityReleaseInterval) {
                    vms.add(stoppedVM);
                }
            }
        }

        return vms;
    }

    private boolean isServiceOfferingUsingPlannerInPreferredMode(long serviceOfferingId) {
        boolean preferred = false;
        Map<String, String> details = serviceOfferingDetailsDao.listDetailsKeyPairs(serviceOfferingId);
        if (details != null && !details.isEmpty()) {
            String preferredAttribute = details.get("ImplicitDedicationMode");
            if (preferredAttribute != null && preferredAttribute.equals("Preferred")) {
                preferred = true;
            }
        }
        return preferred;
    }

    private boolean checkIfAllVmsCreatedInStrictMode(Long accountId, List<VMInstanceVO> allVmsOnHost) {
        boolean createdByImplicitStrict = true;
        if (allVmsOnHost.isEmpty()) {
            return false;
        }
        for (VMInstanceVO vm : allVmsOnHost) {
            if (!isImplicitPlannerUsedByOffering(vm.getServiceOfferingId()) || vm.getAccountId() != accountId) {
                logger.info("Host {} for Instance {} found to be running an Instance created by a planner other than implicit, or running Instances of other Account",
                        _hostDao.findById(vm.getHostId()), vm);
                createdByImplicitStrict = false;
                break;
            } else if (isServiceOfferingUsingPlannerInPreferredMode(vm.getServiceOfferingId()) || vm.getAccountId() != accountId) {
                logger.info("Host {} for Instance {} found to be running an Instance created by an implicit planner in preferred mode, or running Instances of other Account",
                        _hostDao.findById(vm.getHostId()), vm);
                createdByImplicitStrict = false;
                break;
            }
        }
        return createdByImplicitStrict;
    }

    private boolean isImplicitPlannerUsedByOffering(long offeringId) {
        boolean implicitPlannerUsed = false;
        ServiceOfferingVO offering = serviceOfferingDao.findByIdIncludingRemoved(offeringId);
        if (offering == null) {
            logger.error("Couldn't retrieve the offering by the given id : " + offeringId);
        } else {
            String plannerName = offering.getDeploymentPlanner();
            if (plannerName != null) {
                if (plannerName.equals("ImplicitDedicationPlanner")) {
                    implicitPlannerUsed = true;
                }
            }
        }

        return implicitPlannerUsed;
    }

    protected boolean isAnyVmVolumeUsingLocalStorage(final List<VolumeVO> volumes) {
        for (VolumeVO vol : volumes) {
            DiskOfferingVO diskOffering = _diskOfferingDao.findById(vol.getDiskOfferingId());
            if (diskOffering.isUseLocalStorage()) {
                return true;
            }
            StoragePoolVO storagePool = _storagePoolDao.findById(vol.getPoolId());
            if (storagePool.isLocal()) {
                return true;
            }
        }
        return false;
    }

    protected boolean isAllVmVolumesOnZoneWideStore(final List<VolumeVO> volumes) {
        if (CollectionUtils.isEmpty(volumes)) {
            return false;
        }
        for (Volume volume : volumes) {
            if (volume == null || volume.getPoolId() == null) {
                return false;
            }
            StoragePoolVO pool = _storagePoolDao.findById(volume.getPoolId());
            if (pool == null || !ScopeType.ZONE.equals(pool.getScope())) {
                return false;
            }
        }
        return true;
    }

    private Pair<Host, Host> getHostsForMigrateVmWithStorage(VMInstanceVO vm, Host destinationHost) throws VirtualMachineMigrationException {
        long srcHostId = vm.getHostId();
        Host srcHost = _resourceMgr.getHost(srcHostId);

        if (srcHost == null) {
            throw new InvalidParameterValueException("Cannot migrate VM, host with ID: " + srcHostId + " for VM not found");
        }

        if (destinationHost == null) {
            return new Pair<>(srcHost, null);
        }

        // Check if source and destination hosts are valid and migrating to same host
        if (destinationHost.getId() == srcHostId) {
            throw new InvalidParameterValueException(String.format("Cannot migrate VM as it is already present on host %s (ID: %s), please specify valid destination host to migrate the VM",
                    destinationHost.getName(), destinationHost.getUuid()));
        }

        String srcHostVersion = srcHost.getHypervisorVersion();
        String destHostVersion = destinationHost.getHypervisorVersion();

        // Check if the source and destination hosts are of the same type and support storage motion.
        if (!srcHost.getHypervisorType().equals(destinationHost.getHypervisorType())) {
            throw new CloudRuntimeException("The source and destination hosts are not of the same type and version. Source hypervisor type and version: " +
                    srcHost.getHypervisorType().toString() + " " + srcHostVersion + ", Destination hypervisor type and version: " +
                    destinationHost.getHypervisorType().toString() + " " + destHostVersion);
        }

        if (!VirtualMachine.Type.User.equals(vm.getType())) {
            // for System VMs check that the destination host is within the same pod
            if (srcHost.getPodId() != null && !srcHost.getPodId().equals(destinationHost.getPodId())) {
                throw new InvalidParameterValueException("Cannot migrate the VM, destination host is not in the same pod as current host of the VM");
            }
        }

        if (HypervisorType.KVM.equals(srcHost.getHypervisorType())) {
            if (srcHostVersion == null) {
                srcHostVersion = "";
            }

            if (destHostVersion == null) {
                destHostVersion = "";
            }
        }

        if (!_hypervisorCapabilitiesDao.isStorageMotionSupported(srcHost.getHypervisorType(), srcHostVersion)) {
            throw new CloudRuntimeException(String.format("Migration with storage isn't supported for source host %s (ID: %s) on hypervisor %s with version %s", srcHost.getName(), srcHost.getUuid(), srcHost.getHypervisorType(), srcHost.getHypervisorVersion()));
        }

        if (srcHostVersion == null || !srcHostVersion.equals(destHostVersion)) {
            if (!_hypervisorCapabilitiesDao.isStorageMotionSupported(destinationHost.getHypervisorType(), destHostVersion)) {
                throw new CloudRuntimeException(String.format("Migration with storage isn't supported for target host %s (ID: %s) on hypervisor %s with version %s", destinationHost.getName(), destinationHost.getUuid(), destinationHost.getHypervisorType(), destinationHost.getHypervisorVersion()));
            }
        }

        // Check if destination host is up.
        if (destinationHost.getState() != com.cloud.host.Status.Up || destinationHost.getResourceState() != ResourceState.Enabled) {
            throw new CloudRuntimeException(String.format("Cannot migrate VM, destination host %s (ID: %s) is not in correct state, has status: %s, state: %s",
                    destinationHost.getName(), destinationHost.getUuid(), destinationHost.getState(), destinationHost.getResourceState()));
        }

        // Check max guest vm limit for the destinationHost.
        if (_capacityMgr.checkIfHostReachMaxGuestLimit(destinationHost)) {
            throw new VirtualMachineMigrationException(String.format("Cannot migrate Instance as destination host %s (ID: %s) already has max running Instances (count includes system VMs)",
                    destinationHost.getName(), destinationHost.getUuid()));
        }

        validateStorageAccessGroupsOnHosts(srcHost, destinationHost);

        return new Pair<>(srcHost, destinationHost);
    }

    private List<VolumeVO> getVmVolumesForMigrateVmWithStorage(VMInstanceVO vm) {
        List<VolumeVO> vmVolumes = _volsDao.findUsableVolumesForInstance(vm.getId());
        for (VolumeVO volume : vmVolumes) {
            if (volume.getState() != Volume.State.Ready) {
                throw new CloudRuntimeException(String.format("Volume %s (ID: %s) of the VM is not in Ready state. Cannot migrate the VM %s (ID: %s) with its volumes", volume.getName(), volume.getUuid(), vm.getInstanceName(), vm.getUuid()));
            }
        }
        return vmVolumes;
    }

    private Map<Long, Long> getVolumePoolMappingForMigrateVmWithStorage(VMInstanceVO vm, Map<String, String> volumeToPool) {
        Map<Long, Long> volToPoolObjectMap = new HashMap<Long, Long>();

        List<VolumeVO> vmVolumes = getVmVolumesForMigrateVmWithStorage(vm);

        if (MapUtils.isNotEmpty(volumeToPool)) {
            // Check if all the volumes and pools passed as parameters are valid.
            for (Map.Entry<String, String> entry : volumeToPool.entrySet()) {
                VolumeVO volume = _volsDao.findByUuid(entry.getKey());
                StoragePoolVO pool = _storagePoolDao.findByUuid(entry.getValue());
                if (volume == null) {
                    throw new InvalidParameterValueException("There is no volume present with the given id " + entry.getKey());
                } else if (pool == null) {
                    throw new InvalidParameterValueException("There is no storage pool present with the given id " + entry.getValue());
                } else if (pool.isInMaintenance()) {
                    throw new InvalidParameterValueException("Cannot migrate volume " + volume + "to the destination storage pool " + pool.getName() +
                            " as the storage pool is in maintenance mode.");
                } else {
                    // Verify the volume given belongs to the vm.
                    if (!vmVolumes.contains(volume)) {
                        throw new InvalidParameterValueException(String.format("Volume " + volume + " doesn't belong to the VM %s (ID: %s) that has to be migrated", vm.getInstanceName(), vm.getUuid()));
                    }
                    volToPoolObjectMap.put(volume.getId(), pool.getId());
                }
                HostVO host = _hostDao.findById(vm.getHostId());
                if (!storageManager.checkIfHostAndStoragePoolHasCommonStorageAccessGroups(host, pool)) {
                    throw new InvalidParameterValueException(String.format("Destination pool %s for the volume %s does not have matching storage access groups as host %s", pool.getName(), volume.getName(), host.getName()));
                }

                HypervisorType hypervisorType = _volsDao.getHypervisorType(volume.getId());
                try {
                    snapshotHelper.checkKvmVolumeSnapshotsOnlyInPrimaryStorage(volume, hypervisorType);
                } catch (CloudRuntimeException ex) {
                    throw new CloudRuntimeException(String.format("Unable to migrate %s to the destination storage pool [%s] due to [%s]", volume,
                            new ToStringBuilder(pool, ToStringStyle.JSON_STYLE).append("uuid", pool.getUuid()).append("name", pool.getName()).toString(), ex.getMessage()), ex);
                }

                if (hypervisorType.equals(HypervisorType.VMware)) {
                    try {
                        DiskOffering diskOffering = _diskOfferingDao.findById(volume.getDiskOfferingId());
                        DiskProfile diskProfile = new DiskProfile(volume, diskOffering, _volsDao.getHypervisorType(volume.getId()));
                        Pair<Volume, DiskProfile> volumeDiskProfilePair = new Pair<>(volume, diskProfile);
                        boolean isStoragePoolStoragepolicyCompliance = storageManager.isStoragePoolCompliantWithStoragePolicy(Arrays.asList(volumeDiskProfilePair), pool);
                        if (!isStoragePoolStoragepolicyCompliance) {
                            throw new CloudRuntimeException(String.format("Storage pool %s is not storage policy compliance with the volume %s", pool.getUuid(), volume.getUuid()));
                        }
                    } catch (StorageUnavailableException e) {
                        throw new CloudRuntimeException(String.format("Could not verify storage policy compliance against storage pool %s due to exception %s", pool.getUuid(), e.getMessage()));
                    }
                }
            }
        }
        return volToPoolObjectMap;
    }

    protected boolean isVmCanBeMigratedWithoutStorage(Host srcHost, Host destinationHost, List<VolumeVO> volumes,
          Map<String, String> volumeToPool) {
        return !isAnyVmVolumeUsingLocalStorage(volumes) &&
                MapUtils.isEmpty(volumeToPool) && destinationHost != null
                && (destinationHost.getClusterId().equals(srcHost.getClusterId()) || isAllVmVolumesOnZoneWideStore(volumes));
    }

    protected Host chooseVmMigrationDestinationUsingVolumePoolMap(VMInstanceVO vm, Host srcHost, Map<Long, Long> volToPoolObjectMap) {
        Long poolId = null;
        if (MapUtils.isNotEmpty(volToPoolObjectMap)) {
            poolId = new ArrayList<>(volToPoolObjectMap.values()).get(0);
        }
        DeployDestination deployDestination = chooseVmMigrationDestination(vm, srcHost, poolId);
        if (deployDestination == null || deployDestination.getHost() == null) {
            throw new CloudRuntimeException("Unable to find suitable destination to migrate VM " + vm.getInstanceName());
        }
        return deployDestination.getHost();
    }

    @Override
    public LiveVmStorageMigrationPlanResponse getLiveVmStorageMigrationPlan(long vmId, long hostId, Map<String, String> targets) {
        return getLiveVmStorageMigrationPlan(vmId, hostId, targets, Collections.emptyMap());
    }

    @Override
    public LiveVmStorageMigrationPlanResponse getLiveVmStorageMigrationPlan(long vmId, long hostId, Map<String, String> targets,
            Map<String, String> conversionOfferings) {
        Account caller = CallContext.current().getCallingAccount();
        if (!_accountMgr.isRootAdmin(caller.getId())) {
            throw new PermissionDeniedException("Only root administrators can inspect VM migration placement");
        }
        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        HostVO host = _hostDao.findById(hostId);
        if (vm == null || vm.getType() != VirtualMachine.Type.User || vm.getHypervisorType() != HypervisorType.KVM || host == null) {
            throw new InvalidParameterValueException("A KVM user VM and destination host are required");
        }
        LiveVmStorageMigrationPlanResponse response = new LiveVmStorageMigrationPlanResponse(vm.getUuid(), host.getUuid());
        if (vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL) != null) {
            response.setResult(false, "LIVE_MIGRATION_RECOVERY_REQUIRED");
            return response;
        }
        if (vm.getState() != State.Running || vm.getHostId() == null || !isAvailableCloneHost(host, vm.getDataCenterId())) {
            response.setResult(false, "LIVE_MIGRATION_HOST_UNAVAILABLE");
            return response;
        }
        if (vm.getHostId() == hostId) {
            response.setResult(true, "LIVE_MIGRATION_SAME_HOST_UNSUPPORTED");
            return response;
        }
        boolean storageRequired = false;
        try {
            DrVmOperationGuard.check(vmId, Operation.MIGRATE);
            ftctlLifecyclePolicy.checkVmOperation(vmId, "migrate");
            checkFastCloneOperationAllowed(vmId, "migrate");
            ablestackBackupOperationGuard.checkLiveMigration(vmId);
            Map<Long, Long> requested = getVolumePoolMappingForMigrateVmWithStorage(vm, targets);
            var candidates = requested.isEmpty()
                    ? _managementServer.listHostsForMigrationOfVM(vmId, 0L, 100L, host.getName())
                    : _managementServer.listHostsForMigrationOfVM(vmId, 0L, 100L, host.getName(), true);
            if (candidates.second() == null || candidates.second().stream().noneMatch(candidate -> candidate.getId() == hostId)) {
                response.setResult(false, "LIVE_MIGRATION_HOST_UNSUITABLE");
                return response;
            }
            storageRequired = candidates.third().entrySet().stream()
                    .anyMatch(entry -> entry.getKey().getId() == hostId && Boolean.TRUE.equals(entry.getValue()));
            Map<Volume, StoragePool> placement = storageRequired || !requested.isEmpty() ?
                    _itMgr.planLiveStorageMigration(vm, host, requested) : Collections.emptyMap();
            if (placement == null) {
                response.setResult(storageRequired, "LIVE_MIGRATION_STORAGE_UNRESOLVED");
                return response;
            }
            List<VolumeVO> volumes = getVmVolumesForMigrateVmWithStorage(vm);
            if (volumes.isEmpty()) {
                response.setResult(storageRequired, "LIVE_MIGRATION_STORAGE_UNRESOLVED");
                return response;
            }
            if (!conversionOfferings.isEmpty() && (!targets.keySet().containsAll(conversionOfferings.keySet()) ||
                    !volumes.stream().map(VolumeVO::getUuid).collect(Collectors.toSet()).containsAll(conversionOfferings.keySet()) ||
                    CollectionUtils.isNotEmpty(backupDao.listByVmId(null, vmId)))) {
                response.setResult(storageRequired, "LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID");
                return response;
            }
            boolean storageMotion = storageRequired || placement.entrySet().stream()
                    .anyMatch(entry -> !Objects.equals(entry.getKey().getPoolId(), entry.getValue().getId()));
            return buildLiveVmStorageMigrationPlan(response, vm, host, volumes, placement, storageMotion, conversionOfferings);
        } catch (PermissionDeniedException e) {
            throw e;
        } catch (CloudRuntimeException e) {
            response.setResult(storageRequired, e.getMessage());
            return response;
        }
    }

    private LiveVmStorageMigrationPlanResponse buildLiveVmStorageMigrationPlan(LiveVmStorageMigrationPlanResponse response,
            VMInstanceVO vm, HostVO host, List<VolumeVO> volumes, Map<Volume, StoragePool> placement, boolean storageMotion,
            Map<String, String> conversionOfferings) {
        Map<Long, StoragePool> targets = new HashMap<>();
        Map<Long, Long> bytesByPool = new HashMap<>();
        Map<VolumeInfo, DataStore> dataMotion = new HashMap<>();
        placement.forEach((volume, pool) -> {
            targets.put(volume.getId(), pool);
            if (!Objects.equals(volume.getPoolId(), pool.getId())) {
                bytesByPool.merge(pool.getId(), volume.getSize(), Math::addExact);
            }
            dataMotion.put(volFactory.getVolume(volume.getId()), _dataStoreMgr.getPrimaryDataStore(pool.getId()));
        });
        ReconcileMigrateAnswer runtime = null;
        boolean checkedFileDisks = false;
        Set<String> verifiedRbdEndpoints = new HashSet<>();
        for (VolumeVO volume : volumes) {
            StoragePoolVO source = volume.getPoolId() == null ? null : _storagePoolDao.findById(volume.getPoolId());
            StoragePool target = targets.getOrDefault(volume.getId(), source);
            boolean moves = source != null && target != null && source.getId() != target.getId();
            boolean usesRbd = VolumeAllocationLifecycle.usesRbd(source, target);
            String conversionOffering = conversionOfferings.get(volume.getUuid());
            String reason = null;
            if (source == null || target == null || cloneStoragePoolHostDao.findByPoolHost(target.getId(), host.getId()) == null ||
                    target.getStatus() != StoragePoolStatus.Up ||
                    !storageManager.checkIfHostAndStoragePoolHasCommonStorageAccessGroups(host, target)) {
                reason = "LIVE_MIGRATION_POOL_UNREACHABLE";
            } else if (conversionOffering != null && !moves) {
                reason = "LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID";
            } else if (moves && conversionOffering == null && !supportsLiveAllocationPlacement(volume, source, target)) {
                reason = usesRbd && volume.getFormat() != ImageFormat.RAW ? "LIVE_MIGRATION_RBD_FORMAT_CONVERSION_REQUIRED" :
                        usesRbd ? "LIVE_MIGRATION_RBD_ALLOCATION_UNSUPPORTED" : "LIVE_MIGRATION_EXPLICIT_ALLOCATION_PENDING";
            } else if (moves) {
                DiskOfferingVO offering = conversionOffering == null ? _diskOfferingDao.findById(volume.getDiskOfferingId()) :
                        requireLiveConversionOffering(vm, host, volume, source, target, conversionOffering);
                List<String> availableTags = _storagePoolDao.searchForStoragePoolTags(target.getId());
                String[] requiredTags = offering == null ? null : offering.getTagsArray();
                if (offering == null || (requiredTags != null && requiredTags.length > 0 &&
                        (availableTags == null || !availableTags.containsAll(Arrays.asList(requiredTags))))) {
                    reason = "LIVE_MIGRATION_POOL_TAGS";
                } else if (!storageManager.storagePoolHasEnoughSpace(bytesByPool.get(target.getId()), target)) {
                    reason = "LIVE_MIGRATION_POOL_CAPACITY";
                } else if (usesRbd && CollectionUtils.isNotEmpty(_snapshotDao.listByVolumeId(volume.getId()))) {
                    reason = "LIVE_MIGRATION_RBD_VOLUME_SNAPSHOTS";
                } else if (usesRbd && !verifyLiveRbdEndpoints(volume, vm.getHostId(), source, host.getId(), target,
                        conversionOffering != null, verifiedRbdEndpoints)) {
                    reason = "LIVE_MIGRATION_RBD_CAPABILITY_UNAVAILABLE";
                } else if (usesRbd || source.getPoolType() == StoragePoolType.Filesystem || source.getPoolType() == StoragePoolType.SharedMountPoint) {
                    if (!checkedFileDisks) {
                        Answer answer = _agentMgr.easySend(vm.getHostId(), new ReconcileMigrateCommand(vm.getInstanceName(), vm.getUuid()));
                        if (answer instanceof ReconcileMigrateAnswer) {
                            runtime = (ReconcileMigrateAnswer) answer;
                        }
                        checkedFileDisks = true;
                    }
                    if (!matchesLiveStorageDisk(runtime, source, volume)) {
                        reason = "LIVE_MIGRATION_SOURCE_DISK_UNVERIFIED";
                    }
                }
            }
            response.addDisk(new LiveVmStorageMigrationPlanResponse.Disk(volume.getUuid(), source == null ? null : source.getUuid(),
                    target == null ? null : target.getUuid(), target == null ? null : target.getName(), moves, reason));
        }
        String reason = null;
        if (storageMotion) {
            if (CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vm.getId()))) {
                reason = "LIVE_MIGRATION_VM_SNAPSHOTS";
            } else if (dataMotion.isEmpty() || migrationStorageStrategies.getDataMotionStrategy(dataMotion, _hostDao.findById(vm.getHostId()), host) == null) {
                reason = "LIVE_MIGRATION_STRATEGY_UNAVAILABLE";
            }
        }
        response.setResult(storageMotion, reason);
        return response;
    }

    private DiskOfferingVO requireLiveConversionOffering(VMInstanceVO vm, HostVO host, VolumeVO volume,
            StoragePool source, StoragePool target, String offeringUuid) {
        DiskOfferingVO offering = _diskOfferingDao.findByUuid(offeringUuid);
        if (volume.getState() != Volume.State.Ready || offering == null || offering.getRemoved() != null ||
                offering.getState() != DiskOffering.State.Active || offering.isUseLocalStorage() != target.isLocal() ||
                offering.getEncrypt() || offering.getShareable() || offering.getKvdoEnable() ||
                (offering.getDiskSize() != 0 && offering.getDiskSize() != volume.getSize())) {
            throw new InvalidParameterValueException("LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID");
        }
        _accountMgr.checkAccess(_accountDao.findById(vm.getAccountId()), offering, _entityMgr.findById(DataCenter.class, vm.getDataCenterId()));
        Map<String, String> intent = VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(offering.getId()));
        requireOfflineSourceOffering(volume);
        if (!VolumeAllocationLifecycle.supportsLivePlacement(volumeDetailsDao.listDetailsKeyPairs(volume.getId()), intent,
                source, target, volume.getFormat(), volume.getEncryptFormat()) || volume.getPassphraseId() != null ||
                volume.getKmsKeyId() != null || CollectionUtils.isNotEmpty(_snapshotDao.listByVolumeId(volume.getId())) ||
                CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vm.getId()))) {
            throw new InvalidParameterValueException("LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID");
        }
        DrVmOperationGuard.check(vm.getId(), Operation.MIGRATE);
        DrVolumeOperationGuard.check(volume.getId(), null, DrVolumeOperationGuard.Operation.MIGRATE);
        ablestackBackupOperationGuard.checkLiveMigration(vm.getId());
        ablestackBackupOperationGuard.checkVolumeOperation(volume, "migrate the volume");
        allocationService.validateCreateForOffering(intent, offering.getProvisioningType(), vm.getDataCenterId(), target.getId(),
                offering.getTagsArray(), target.isLocal(), host.getId());
        return offering;
    }

    private boolean matchesLiveStorageDisk(ReconcileMigrateAnswer runtime, StoragePool source, VolumeVO volume) {
        if (runtime == null || volume.getFormat() == null || StringUtils.isAnyBlank(source.getPath(), volume.getPath())) {
            return false;
        }
        String sourcePath = VolumeAllocationLifecycle.liveMigrationDiskPath(source, volume.getPath());
        return runtime.findLiveDisk(sourcePath, volume.getFormat().name(), volume.getSize()).isPresent();
    }

    private boolean verifyLiveRbdEndpoints(VolumeVO volume, long sourceHostId, StoragePool source, long targetHostId,
            StoragePool target, boolean conversion, Set<String> verified) {
        if (!verifyRbdLiveCapability(sourceHostId, source, conversion, verified) ||
                !verifyRbdLiveCapability(targetHostId, target, conversion, verified)) {
            return false;
        }
        if (source.getPoolType() == StoragePoolType.RBD) {
            VolumeObjectTO disk = (VolumeObjectTO) volFactory.getVolume(volume.getId()).getTO();
            Answer answer = _agentMgr.easySend(sourceHostId, new RbdLiveDiskCommand(RbdLiveDiskCommand.Action.Verify, source.getUuid(), disk));
            return answer != null && answer.getResult();
        }
        return true;
    }

    private boolean verifyRbdLiveCapability(long hostId, StoragePool pool, Set<String> verified) {
        return verifyRbdLiveCapability(hostId, pool, false, verified);
    }

    private boolean verifyRbdLiveCapability(long hostId, StoragePool pool, boolean formatConversion, Set<String> verified) {
        String key = hostId + ":" + pool.getId() + ":" + formatConversion;
        if (verified.contains(key)) {
            return true;
        }
        Answer answer = _agentMgr.easySend(hostId, new RbdLiveDiskCommand(RbdLiveDiskCommand.Action.Probe, pool.getUuid(), null, formatConversion));
        String expected = formatConversion ? "RBD_FORMAT_CONVERSION_READY" : "RAW_OFF_LIVE_DISK_READY";
        return answer != null && answer.getResult() && expected.equals(answer.getDetails()) && verified.add(key);
    }

    private boolean supportsLiveAllocationPlacement(VolumeVO volume, StoragePool source, StoragePool target) {
        Map<String, String> details = volumeDetailsDao.listDetailsKeyPairs(volume.getId());
        if (VolumeAllocationLifecycle.usesRbd(source, target)) {
            return volume.getPassphraseId() == null && volume.getKmsKeyId() == null &&
                    VolumeAllocationLifecycle.supportsRbdLiveMigration(details, source, target, volume.getFormat(), volume.getEncryptFormat());
        }
        return VolumeAllocationLifecycle.intent(details).isEmpty()
                || VolumeAllocationLifecycle.supportsLocalLiveMigration(details, source, target,
                    volume.getFormat(), volume.getEncryptFormat());
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_MIGRATE, eventDescription = "migrating VM", async = true)
    public VirtualMachine migrateVirtualMachineWithVolume(Long vmId, Host destinationHost, Map<String, String> volumeToPool) throws ResourceUnavailableException,
    ConcurrentOperationException, ManagementServerException, VirtualMachineMigrationException {
        return migrateVirtualMachineConvertingStorage(vmId, destinationHost, volumeToPool, Collections.emptyMap());
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_MIGRATE, eventDescription = "migrating VM", async = true)
    public VirtualMachine migrateVirtualMachineConvertingStorage(Long vmId, Host destinationHost, Map<String, String> volumeToPool,
            Map<String, String> conversionOfferings) throws ResourceUnavailableException, ConcurrentOperationException,
            ManagementServerException, VirtualMachineMigrationException {
        checkFastCloneOperationAllowed(vmId, "migrate");
        // Access check - only root administrator can migrate VM.
        Account caller = CallContext.current().getCallingAccount();
        if (!_accountMgr.isRootAdmin(caller.getId())) {
            if (logger.isDebugEnabled()) {
                logger.debug("Caller is not a root admin, permission denied to migrate the VM");
            }
            throw new PermissionDeniedException("No permission to migrate VM, Only Root Admin can migrate a VM!");
        }

        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        DrVmOperationGuard.check(vmId, Operation.MIGRATE);
        ftctlLifecyclePolicy.checkVmOperation(vmId, "migrate");
        if (vm == null) {
            throw new InvalidParameterValueException("Unable to find the VM by ID " + vmId);
        }
        if (vm.getHypervisorType() == HypervisorType.KVM && VirtualMachine.Type.User.equals(vm.getType())) {
            ablestackBackupOperationGuard.checkLiveMigration(vmId);
        } else {
            requireUnqualifiedVmAllocation(vmId, "VM storage migration");
        }

        // OfflineVmwareMigration: this would be it ;) if multiple paths exist: unify
        if (vm.getState() != State.Running) {
            // OfflineVmwareMigration: and not vmware
            if (logger.isDebugEnabled()) {
                logger.debug("VM is not Running, unable to migrate the vm " + vm);
            }
            CloudRuntimeException ex = new CloudRuntimeException(String.format("Unable to migrate the VM %s (ID: %s) as it is not in Running state", vm.getInstanceName(), vm.getUuid()));
            ex.addProxyObject(vm.getUuid(), "vmId");
            throw ex;
        }

        if(serviceOfferingDetailsDao.findDetail(vm.getServiceOfferingId(), GPU.Keys.pciDevice.toString()) != null) {
            throw new InvalidParameterValueException("Live Migration of GPU enabled VM is not supported");
        }

        if (!vm.getHypervisorType().isFunctionalitySupported(Functionality.VmStorageMigration)) {
            throw new InvalidParameterValueException(
                    String.format("Unsupported hypervisor: %s for VM migration, we support [%s] only",
                            vm.getHypervisorType(),
                            HypervisorType.getListOfHypervisorsSupportingFunctionality(Functionality.VmStorageMigration)));
        }

        if (!vm.getHypervisorType().isFunctionalitySupported(Functionality.VmStorageMigrationWithSnapshots) &&
                CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vmId))) {
            throw new InvalidParameterValueException("Instance with Instance Snapshots cannot be migrated with storage, please remove all Instance Snapshots");
        }

        Pair<Host, Host> sourceDestinationHosts = getHostsForMigrateVmWithStorage(vm, destinationHost);
        Host srcHost = sourceDestinationHosts.first();

        final List<VolumeVO> volumes = _volsDao.findCreatedByInstance(vm.getId());
        if (isVmCanBeMigratedWithoutStorage(srcHost, destinationHost, volumes, volumeToPool)) {
            // If volumes do not have to be migrated
            // call migrateVirtualMachine for non-user VMs else throw exception
            if (!VirtualMachine.Type.User.equals(vm.getType())) {
                return migrateVirtualMachine(vmId, destinationHost);
            }
            throw new InvalidParameterValueException(String.format("Migration of the VM: %s (ID: %s) from host %s (ID: %s) to destination host  %s (ID: %s) doesn't involve migrating the volumes",
                    vm.getInstanceName(), vm.getUuid(), srcHost.getName(), srcHost.getUuid(), destinationHost.getName(), destinationHost.getUuid()));
        }

        Map<Long, Long> volToPoolObjectMap = getVolumePoolMappingForMigrateVmWithStorage(vm, volumeToPool);

        if (destinationHost == null) {
            destinationHost = chooseVmMigrationDestinationUsingVolumePoolMap(vm, srcHost, volToPoolObjectMap);
        }

        checkHostsDedication(vm, srcHost.getId(), destinationHost.getId());

        if (conversionOfferings.isEmpty()) {
            _itMgr.migrateWithStorage(vm.getUuid(), srcHost.getId(), destinationHost.getId(), volToPoolObjectMap);
        } else {
            if (!getLiveVmStorageMigrationPlan(vmId, destinationHost.getId(), volumeToPool, conversionOfferings).isSupported()) {
                throw new InvalidParameterValueException("LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID");
            }
            Map<Long, Long> selected = new HashMap<>();
            for (VolumeVO volume : volumes) {
                String offering = conversionOfferings.get(volume.getUuid());
                if (offering != null) {
                    DiskOfferingVO target = _diskOfferingDao.findByUuid(offering);
                    if (target == null) {
                        throw new InvalidParameterValueException("LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID");
                    }
                    selected.put(volume.getId(), target.getId());
                }
            }
            if (selected.size() != conversionOfferings.size()) {
                throw new InvalidParameterValueException("LIVE_MIGRATION_RBD_FORMAT_SELECTION_INVALID");
            }
            _itMgr.migrateWithStorage(vm.getUuid(), srcHost.getId(), destinationHost.getId(), volToPoolObjectMap, selected);
        }
        return findMigratedVm(vm.getId(), vm.getType());
    }

    protected void checkVolumesLimits(Account account, List<VolumeVO> volumes, List<Reserver> reservations) throws ResourceAllocationException {
        Map<Long, List<String>> diskOfferingTagsMap = new HashMap<>();

        for (VolumeVO volume : volumes) {
            if (!volume.isDisplay()) {
                continue;
            }

            Long diskOfferingId = volume.getDiskOfferingId();
            if (!diskOfferingTagsMap.containsKey(diskOfferingId)) {
                DiskOffering diskOffering = _diskOfferingDao.findById(diskOfferingId);
                List<String> tagsForDiskOffering = _resourceLimitMgr.getResourceLimitStorageTags(diskOffering);
                diskOfferingTagsMap.put(diskOfferingId, tagsForDiskOffering);
            }

            List<String> tags = diskOfferingTagsMap.get(diskOfferingId);

            CheckedReservation volumeReservation = new CheckedReservation(account, ResourceType.volume, tags, 1L, reservationDao, resourceLimitService);
            reservations.add(volumeReservation);

            long size = ObjectUtils.defaultIfNull(volume.getSize(), 0L);
            CheckedReservation primaryStorageReservation = new CheckedReservation(account, ResourceType.primary_storage, tags, size, reservationDao, resourceLimitService);
            reservations.add(primaryStorageReservation);
        }
    }

    @DB
    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_MOVE, eventDescription = "move VM to another user", async = false)
    public UserVm moveVmToUser(final AssignVMCmd cmd) throws ResourceAllocationException, ConcurrentOperationException, ResourceUnavailableException, InsufficientCapacityException {
        Account caller = CallContext.current().getCallingAccount();
        Long callerId = caller.getId();
        logger.trace("Verifying if caller [{}] is root or domain admin.", caller);
        if (!_accountMgr.isRootAdmin(callerId) && !_accountMgr.isDomainAdmin(callerId)) {
            throw new InvalidParameterValueException(String.format("Only root or domain admins are allowed to assign VMs. Caller [%s] is of type [%s].", caller, caller.getType()));
        }

        Long vmId = cmd.getVmId();
        final UserVmVO vm = _vmDao.findById(vmId);
        validateIfVmSupportsMigration(vm, vmId);

        Long domainId = cmd.getDomainId();
        Long projectId = cmd.getProjectId();
        long oldAccountId = vm.getAccountId();
        String newAccountName = cmd.getAccountName();
        final Account oldAccount = _accountService.getActiveAccountById(oldAccountId);
        final Account newAccount = _accountMgr.finalizeOwner(caller, newAccountName, domainId, projectId);
        validateOldAndNewAccounts(oldAccount, newAccount, oldAccountId, newAccountName, domainId);

        checkCallerAccessToAccounts(caller, oldAccount, newAccount);

        logger.trace("Verifying if the provided domain ID [{}] is valid.", domainId);
        if (projectId != null && domainId == null) {
            throw new InvalidParameterValueException("Please provide a valid domain ID; cannot assign VM to a project if domain ID is NULL.");
        }

        validateIfVmHasNoRules(vm, vmId);

        final List<VolumeVO> volumes = _volsDao.findByInstance(vmId);
        validateIfVolumesHaveNoSnapshots(volumes);

        final ServiceOfferingVO offering = serviceOfferingDao.findByIdIncludingRemoved(vm.getId(), vm.getServiceOfferingId());
        VirtualMachineTemplate template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());

        validateIfNewOwnerHasAccessToTemplate(vm, newAccount, template);

        DomainVO domain = _domainDao.findById(domainId);
        logger.trace("Verifying if the new account [{}] has access to the specified domain [{}].", newAccount, domain);
        _accountMgr.checkAccess(newAccount, domain);

        List<Reserver> reservations = new ArrayList<>();
        try {
        verifyResourceLimitsForAccountAndStorage(newAccount, vm, offering, volumes, template, reservations);

        Network newNetwork = null;
        if (!cmd.isSkipNetwork()) {
            newNetwork = ensureDestinationNetwork(cmd, vm, newAccount);
        }
        try {
            Transaction.execute(new TransactionCallbackNoReturn() {
                @Override
                public void doInTransactionWithoutResult(TransactionStatus status) {
                    executeStepsToChangeOwnershipOfVm(cmd, caller, oldAccount, newAccount, vm, offering, volumes, template, domainId);
                }
            });
        } catch (Exception e) {
            if (newNetwork != null) {
                logger.debug("Cleaning up the created network.");
                networkService.deleteNetwork(newNetwork.getId(), false);
            }
            throw e;
        }

        } finally {
            ReservationHelper.closeAll(reservations);
        }

        logger.info("VM [{}] now belongs to account [{}].", vm.getInstanceName(), newAccountName);
        return vm;
    }

    protected void validateIfVmSupportsMigration(UserVmVO vm, Long vmId) {
        logger.trace("Validating if VM [{}] exists and is not in state [{}].", vmId, State.Running);

        if (vm == null) {
            throw new InvalidParameterValueException(String.format("There is no VM by ID [%s].", vmId));
        } else if (vm.getState() == State.Running) {
            throw new InvalidParameterValueException(String.format("Unable to move VM [%s] in [%s] state.", vm, vm.getState()));
        } else if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("Migration is not supported for Shared FileSystem Instances.");
        }
    }

    /**
     * Validates if the provided VM does not have any existing Port Forwarding, Load Balancer, Static Nat, and One to One Nat rules.
     * If any rules exist, throws a {@link InvalidParameterValueException}.
     * @param vm the VM to be checked for the rules.
     * @param vmId the ID of the VM to be checked.
     * @throws InvalidParameterValueException
     */
    protected void validateIfVmHasNoRules(UserVmVO vm, Long vmId) throws InvalidParameterValueException {
        logger.trace("Validating if VM [{}] has no Port Forwarding, Static Nat, Load Balancing or One to One Nat rules.", vm);

        List<PortForwardingRuleVO> portForwardingRules = _portForwardingDao.listByVm(vmId);
        if (CollectionUtils.isNotEmpty(portForwardingRules)) {
            throw new InvalidParameterValueException(String.format("Remove any Port Forwarding rules for VM [%s] before assigning it to another user.", vm));
        }

        List<FirewallRuleVO> staticNatRules = _rulesDao.listStaticNatByVmId(vmId);
        if (CollectionUtils.isNotEmpty(staticNatRules)) {
            throw new InvalidParameterValueException(String.format("Remove the StaticNat rules for VM [%s] before assigning it to another user.", vm));
        }

        List<LoadBalancerVMMapVO> loadBalancerVmMaps = _loadBalancerVMMapDao.listByInstanceId(vmId);
        if (CollectionUtils.isNotEmpty(loadBalancerVmMaps)) {
            throw new InvalidParameterValueException(String.format("Remove the Load Balancing rules for VM [%s] before assigning it to another user.", vm));
        }

        List<IPAddressVO> ips = _ipAddressDao.findAllByAssociatedVmId(vmId);
        for (IPAddressVO ip : ips) {
            if (ip.isOneToOneNat()) {
                throw new InvalidParameterValueException(String.format("Remove the One to One Nat rule for VM [%s] for IP [%s].", vm, ip));
            }
        }
    }

    protected void validateIfVolumesHaveNoSnapshots(List<VolumeVO> volumes) throws InvalidParameterValueException {
        logger.trace("Verifying if there are any snapshots for any of the VM volumes.");
        for (VolumeVO volume : volumes) {
            logger.trace("Verifying snapshots for volume [{}].", volume);
            List<SnapshotVO> snapshots = _snapshotDao.listByStatusNotIn(volume.getId(), Snapshot.State.Destroyed, Snapshot.State.Error);
            if (CollectionUtils.isNotEmpty(snapshots)) {
                throw new InvalidParameterValueException(String.format("Snapshots exist for volume [%s]. Detach volume or remove snapshots for the volume before assigning VM to "
                        + "another user.", volume.getName()));
            }
        }
    }

    /**
     * Verifies if the CPU, RAM and volume size do not exceed the account and the primary storage limit.
     * If any limit is exceeded, throws a {@link ResourceAllocationException}.
     * @param account The account to check if CPU and RAM limit has been exceeded.
     * @param vm The VM which can exceed resource limits.
     * @param offering The service offering which can exceed resource limits.
     * @param volumes The volumes whose total size can exceed resource limits.
     * @throws ResourceAllocationException
     */
    protected void verifyResourceLimitsForAccountAndStorage(Account account, UserVmVO vm, ServiceOfferingVO offering, List<VolumeVO> volumes, VirtualMachineTemplate template, List<Reserver> reservations)
            throws ResourceAllocationException {

        logger.trace("Verifying if CPU and RAM for VM [{}] do not exceed account [{}] limit.", vm, account);

        if (!countOnlyRunningVmsInResourceLimitation()) {
            resourceLimitService.checkVmResourceLimit(account, vm.isDisplayVm(), offering, template, reservations);
        }

        logger.trace("Verifying if volume size for VM [{}] does not exceed account [{}] limit.", vm, account);

        checkVolumesLimits(account, volumes, reservations);
    }

    protected boolean countOnlyRunningVmsInResourceLimitation() {
        return VirtualMachineManager.ResourceCountRunningVMsonly.value();
    }

    protected void validateIfNewOwnerHasAccessToTemplate(UserVmVO vm, Account newAccount, VirtualMachineTemplate template) {
        logger.trace("Validating if new owner [{}] has access to the template specified for VM [{}].", newAccount, vm);

        if (template == null) {
            throw new InvalidParameterValueException(String.format("Template for VM [%s] cannot be found.", vm.getUuid()));
        }

        logger.debug("Verifying if new owner [{}] has access to the template [{}].", newAccount, template.getUuid());
        try {
            _accountMgr.checkAccess(newAccount, AccessType.UseEntry, true, template);
        } catch (PermissionDeniedException e) {
            String newMsg = String.format("New owner [%s] does not have access to the template specified for VM [%s].", newAccount, vm);
            throw new PermissionDeniedException(newMsg, e);
        }
    }

    /**
     * This method will create an isolated network for the new account to allocate the virtual machine if:
     * <ul>
     * <li>no networks were specified to the command, AND</li>
     * <li>the zone uses advanced networks without security groups, AND</li>
     * <li>the VM does not belong to any shared or L2 network that the new owner can access, AND</li>
     * <li>the new owner does not have any isolated networks</li>
     * </ul>
     * @return the created isolated network, or null if it was not created.
     */
    protected Network ensureDestinationNetwork(AssignVMCmd cmd, UserVmVO vm, Account newAccount) throws InsufficientCapacityException, ResourceAllocationException {
        DataCenterVO zone = _dcDao.findById(vm.getDataCenterId());
        if (zone.getNetworkType() == NetworkType.Basic) {
            logger.debug("No need to ensure an isolated network for the VM because the zone uses basic networks.");
            return null;
        }

        List<Long> networkIdList = cmd.getNetworkIds();
        List<Long> securityGroupIdList = cmd.getSecurityGroupIdList();
        if (_networkModel.checkSecurityGroupSupportForNetwork(newAccount, zone, networkIdList, securityGroupIdList)) {
            logger.debug("No need to ensure an isolated network for the VM because security groups is enabled for this zone.");
            return null;
        }
        if (CollectionUtils.isNotEmpty(securityGroupIdList)) {
            throw new InvalidParameterValueException("Cannot move VM with security groups; security group feature is not enabled in this zone.");
        }

        LinkedHashSet<NetworkVO> applicableNetworks = new LinkedHashSet<>();
        addNetworksToNetworkIdList(vm, newAccount, networkIdList, applicableNetworks, new HashMap<>(), new HashMap<>());
        if (!applicableNetworks.isEmpty()) {
            logger.debug("No need to create an isolated network for the VM because there are other applicable networks.");
            return null;
        }

        List<? extends Network> virtualNetworks = _networkModel.listNetworksForAccount(newAccount.getId(), zone.getId(), Network.GuestType.Isolated);
        if (!virtualNetworks.isEmpty()) {
            logger.debug("No need create a new isolated network for the VM because the owner already has existing isolated networks.");
            return null;
        }

        return createApplicableNetworkToCreateVm(newAccount, zone);
    }

    /**
     * @return a network offering with required availability that will be used to create a new isolated network for the VM
     * assignment process.
     */
    protected NetworkOfferingVO getOfferingWithRequiredAvailabilityForNetworkCreation() {
        List<NetworkOfferingVO> requiredOfferings = _networkOfferingDao.listByAvailability(Availability.Required, false);
        if (CollectionUtils.isEmpty(requiredOfferings)) {
            throw new InvalidParameterValueException(String.format("Unable to find network offering with availability [%s] to automatically create the network as a part of VM "
                    + "creation.", Availability.Required));
        }
        NetworkOfferingVO firstRequiredOffering = requiredOfferings.get(0);
        if (firstRequiredOffering.getState() != NetworkOffering.State.Enabled) {
            throw new InvalidParameterValueException(String.format("Required network offering ID [%s] is not in [%s] state.", firstRequiredOffering.getId(),
                    NetworkOffering.State.Enabled));
        }
        return firstRequiredOffering;
    }

    /**
     * Executes all ownership steps necessary to assign a VM to another user:
     * generating a destroy VM event ({@link EventTypes}),
     * decrementing the old user resource count ({@link #resourceCountDecrement(long, Boolean, ServiceOffering, VirtualMachineTemplate, Boolean)}),
     * removing the VM from its instance group ({@link #removeInstanceFromInstanceGroup(long)}),
     * updating the VM owner to the new account ({@link #updateVmOwner(Account, UserVmVO, Long, Long)}),
     * updating the volumes to the new account ({@link #updateVolumesOwner(List, Account, Account, Long)}),
     * updating the network for the VM ({@link #updateVmNetwork(AssignVMCmd, Account, UserVmVO, Account, VirtualMachineTemplate)}),
     * incrementing the new user resource count ({@link #resourceCountIncrement(long, Boolean, ServiceOffering, VirtualMachineTemplate, Boolean)}),
     * and generating a create VM event ({@link EventTypes}).
     * @param cmd The assignVMCmd.
     * @param caller The account calling the assignVMCmd.
     * @param oldAccount The old account from whom the VM will be moved.
     * @param newAccount The new account to whom the VM will move.
     * @param vm The VM to be moved between accounts.
     * @param offering The service offering which will be used to decrement and increment resource counts.
     * @param volumes The volumes of the VM which will be assigned to another user.
     * @param template The template of the VM which will be assigned to another user.
     * @param domainId The ID of the domain where the VM which will be assigned to another user is.
     */
    protected void executeStepsToChangeOwnershipOfVm(AssignVMCmd cmd, Account caller, Account oldAccount, Account newAccount, UserVmVO vm, ServiceOfferingVO offering,
                                                     List<VolumeVO> volumes, VirtualMachineTemplate template, Long domainId) {

        logger.trace("Generating destroy event for VM [{}].", vm);
        UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_DESTROY, vm.getAccountId(), vm.getDataCenterId(), vm.getId(), vm.getHostName(), vm.getServiceOfferingId(),
                vm.getTemplateId(), vm.getHypervisorType().toString(), VirtualMachine.class.getName(), vm.getUuid(), vm.isDisplayVm());

        logger.trace("Decrementing old account [{}] resource count.", oldAccount);
        resourceCountDecrement(oldAccount.getAccountId(), vm.isDisplayVm(), offering, template, null);

        logger.trace("Removing VM [{}] from its instance group.", vm);
        removeInstanceFromInstanceGroup(vm.getId());

        Long newAccountId = newAccount.getAccountId();
        updateVmOwner(newAccount, vm, domainId, newAccountId);

        updateVolumesOwner(volumes, oldAccount, newAccount, newAccountId);

        updateSnapshotPolicyOwnership(volumes, newAccount);
        updateBackupScheduleOwnership(vm, newAccount);

        try {
            updateVmNetwork(cmd, caller, vm, newAccount, template);
        } catch (InsufficientCapacityException | ResourceAllocationException e) {
            throw new CloudRuntimeException(String.format("Unable to update networks when assigning VM [%s] due to [%s].", vm, e.getMessage()), e);
        }

        logger.trace(String.format("Incrementing new account [%s] resource count.", newAccount));
        if (!isResourceCountRunningVmsOnlyEnabled()) {
            resourceCountIncrement(newAccountId, vm.isDisplayVm(), offering, template, null);
        }

        logger.trace(String.format("Generating create event for VM [%s].", vm));
        UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_CREATE, vm.getAccountId(), vm.getDataCenterId(), vm.getId(), vm.getHostName(), vm.getServiceOfferingId(),
                vm.getTemplateId(), vm.getHypervisorType().toString(), VirtualMachine.class.getName(), vm.getUuid(), vm.isDisplayVm());
    }

    protected void updateVmOwner(Account newAccount, UserVmVO vm, Long domainId, Long newAccountId) {
        logger.debug("Updating VM [{}] owner to [{}].", vm, newAccount);

        vm.setAccountId(newAccountId);
        vm.setDomainId(domainId);

        _vmDao.persist(vm);
    }

    protected void updateVolumesOwner(final List<VolumeVO> volumes, Account oldAccount, Account newAccount, Long newAccountId) {
        logger.debug("Updating volumes owner from old account [{}] to new account [{}].", oldAccount, newAccount);

        for (VolumeVO volume : volumes) {
            logger.trace("Generating a delete volume event for volume [{}].", volume);
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_DELETE, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(),
                    Volume.class.getName(), volume.getUuid(), volume.isDisplayVolume());

            logger.trace("Decrementing volume [{}] and primary storage resource count for the old account [{}].", volume, oldAccount);
            DiskOfferingVO diskOfferingVO = _diskOfferingDao.findById(volume.getDiskOfferingId());
            _resourceLimitMgr.decrementVolumeResourceCount(oldAccount.getAccountId(), volume.isDisplay(), volume.getSize(), diskOfferingVO, null);

            logger.trace("Setting the new account [{}] and domain [{}] for volume [{}].", newAccount, newAccount.getDomainId(), volume);
            volume.setAccountId(newAccountId);
            volume.setDomainId(newAccount.getDomainId());

            _volsDao.persist(volume);

            logger.trace("Incrementing volume [{}] and primary storage resource count for the new account [{}].", volume, newAccount);
            _resourceLimitMgr.incrementVolumeResourceCount(newAccount.getAccountId(), volume.isDisplay(), volume.getSize(), diskOfferingVO);

            logger.trace("Generating a create volume event for volume [{}].", volume);
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_CREATE, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(),
                    volume.getDiskOfferingId(), volume.getTemplateId(), volume.getSize(), Volume.class.getName(), volume.getUuid(), volume.getInstanceId(), volume.isDisplayVolume());
        }
    }

    /**
     * Updates the network for a VM being assigned to a new account.
     * If the network type for the zone is basic, calls
     * {@link #updateBasicTypeNetworkForVm(UserVmVO, Account, VirtualMachineTemplate, VirtualMachineProfileImpl, DataCenterVO, List, List)}.
     * If the network type for the zone is advanced, calls
     * {@link #updateAdvancedTypeNetworkForVm(Account, UserVmVO, Account, VirtualMachineTemplate, VirtualMachineProfileImpl, DataCenterVO, List, List)}.
     * @param cmd The assignVMCmd.
     * @param caller The account calling the assignVMCmd.
     * @param vm The VM to be assigned to another user, which has to have networks updated.
     * @param newAccount The account to whom the VM will be assigned to.
     * @param template The template of the VM which will be assigned to another account.
     * @throws InsufficientCapacityException
     * @throws ResourceAllocationException
     */
    protected void updateVmNetwork(AssignVMCmd cmd, Account caller, UserVmVO vm, Account newAccount, VirtualMachineTemplate template)
            throws InsufficientCapacityException, ResourceAllocationException {
        if (cmd.isSkipNetwork()) {
            logger.trace("Skipping network update for {} as per command parameter.", vm);
            return;
        }

        logger.trace("Updating network for VM [{}].", vm);

        VirtualMachine vmoi = _itMgr.findById(vm.getId());
        VirtualMachineProfileImpl vmOldProfile = new VirtualMachineProfileImpl(vmoi);

        DataCenterVO zone = _dcDao.findById(vm.getDataCenterId());

        List<Long> networkIdList = cmd.getNetworkIds();
        List<Long> securityGroupIdList = cmd.getSecurityGroupIdList();

        if (zone.getNetworkType() == NetworkType.Basic) {
            updateBasicTypeNetworkForVm(vm, newAccount, template, vmOldProfile, zone, networkIdList, securityGroupIdList);
            return;
        }

        updateAdvancedTypeNetworkForVm(caller, vm, newAccount, template, vmOldProfile, zone, networkIdList, securityGroupIdList);
    }

    /**
     * Validates if the old account exists, the new account exists and is not disabled, and they are different from each other.
     * If any of the validations fail, throws a {@link InvalidParameterValueException}.
     * @param oldAccount The old account which will be checked if exists, and if it is different from the new account.
     * @param newAccount The new account which will be checked if exists, if it is different from the old account, and if it is not disabled.
     * @param oldAccountId The ID of the old account to be checked.
     * @param newAccountName The name of the new account to be checked.
     * @param domainId The domain where to validate the conditions.
     * @throws InvalidParameterValueException
     */
    protected void validateOldAndNewAccounts(Account oldAccount, Account newAccount, Long oldAccountId, String newAccountName, Long domainId)
            throws InvalidParameterValueException {

        logger.trace("Validating old [{}] and new accounts [{}].", oldAccount, newAccount);

        if (oldAccount == null) {
            throw new InvalidParameterValueException(String.format("Invalid old account [%s] for VM in domain [%s].", oldAccountId, domainId));
        }

        if (newAccount == null) {
            throw new InvalidParameterValueException(String.format("Invalid new account [%s] for VM in domain [%s].", newAccountName, domainId));
        }

        if (newAccount.getState() == Account.State.DISABLED) {
            throw new InvalidParameterValueException(String.format("The new account owner [%s] is disabled.", newAccount));
        }

        if (oldAccount.getAccountId() == newAccount.getAccountId()) {
            throw new InvalidParameterValueException(String.format("The new account [%s] is the same as the old account.", newAccount));
        }
    }

    protected void checkCallerAccessToAccounts(Account caller, Account oldAccount, Account newAccount) {
        logger.trace("Verifying if caller [{}] has access to old account [{}].", caller, oldAccount);
        _accountMgr.checkAccess(caller, null, true, oldAccount);

        logger.trace("Verifying if caller [{}] has access to new account [{}].", caller, newAccount);
        _accountMgr.checkAccess(caller, null, true, newAccount);
    }

    protected Boolean isResourceCountRunningVmsOnlyEnabled() {
        return VirtualMachineManager.ResourceCountRunningVMsonly.value();
    }

    /**
     * Updates a basic type network by:
     * cleaning up the old network ({@link #cleanupOfOldOwnerNicsForNetwork(VirtualMachineProfileImpl)}),
     * allocating all networks ({@link #allocateNetworksForVm(UserVmVO, LinkedHashMap)}),
     * and adding security groups to the VM ({@link #addSecurityGroupsToVm(Account, UserVmVO, VirtualMachineTemplate, List, Network)}).
     * If the network has network IDs, throws a {@link InvalidParameterValueException}.
     * @param vm The VM for which the networks are allocated.
     * @param newAccount The new account to which the VM will be assigned to.
     * @param template The template of the VM.
     * @param vmOldProfile The VM profile.
     * @param zone The zone where the network has to be allocated.
     * @param networkIdList The list of network IDs provided to the assignVMCmd.
     * @param securityGroupIdList The list of security groups provided to the assignVMCmd.
     * @throws InsufficientCapacityException
     */
    protected void updateBasicTypeNetworkForVm(UserVmVO vm, Account newAccount, VirtualMachineTemplate template, VirtualMachineProfileImpl vmOldProfile,
                                               DataCenterVO zone, List<Long> networkIdList, List<Long> securityGroupIdList) throws InsufficientCapacityException {

        if (networkIdList != null && !networkIdList.isEmpty()) {
            throw new InvalidParameterValueException("Cannot move VM with Network IDs; this is a basic zone VM.");
        }

        logger.trace("Cleanup of old security groups for VM [{}]. They will be recreated for the new account once the VM is started.", vm);
        _securityGroupMgr.removeInstanceFromGroups(vm);

        cleanupOfOldOwnerNicsForNetwork(vmOldProfile);

        List<NetworkVO> networkList = new ArrayList<>();
        Network defaultNetwork = _networkModel.getExclusiveGuestNetwork(zone.getId());
        addDefaultNetworkToNetworkList(networkList, defaultNetwork);

        LinkedHashMap<Network, List<? extends NicProfile>> networks = new LinkedHashMap<>();
        NicProfile profile = new NicProfile();
        profile.setDefaultNic(true);
        networks.put(networkList.get(0), new ArrayList<>(Arrays.asList(profile)));

        allocateNetworksForVm(vm, networks);

        addSecurityGroupsToVm(newAccount, vm, template, securityGroupIdList, defaultNetwork);
    }

    /**
     * Updates an advanced type network by:
     * adding NICs to the networks ({@link #addNicsToApplicableNetworksAndReturnDefaultNetwork(LinkedHashSet, Map, Map, LinkedHashMap)}),
     * allocating - if security groups are enabled ({@link #allocateNetworksForVm(UserVmVO, LinkedHashMap)}) -
     * or selecting applicable networks otherwise ({@link #selectApplicableNetworkToCreateVm(Account, DataCenterVO, Set)}),
     * and adding security groups to the VM ({@link #addSecurityGroupsToVm(Account, UserVmVO, VirtualMachineTemplate, List, Network)}) - if enabled in the zone.
     * If no applicable network is provided and the zone has security groups enabled, throws a {@link InvalidParameterValueException}.
     * If security groups are not enabled, but security groups have been provided, throws a {@link InvalidParameterValueException}.
     * @param caller The caller of the assignVMCmd.
     * @param vm The VM for which the networks are allocated or selected.
     * @param newAccount The new account to which the VM will be assigned to.
     * @param template The template of the VM.
     * @param vmOldProfile The VM profile.
     * @param zone The zone where the network has to be allocated or selected.
     * @param networkIdList The list of network IDs provided to the assignVMCmd.
     * @param securityGroupIdList The list of security groups provided to the assignVMCmd.
     * @throws InsufficientCapacityException
     * @throws ResourceAllocationException
     * @throws InvalidParameterValueException
     */
    protected void updateAdvancedTypeNetworkForVm(Account caller, UserVmVO vm, Account newAccount, VirtualMachineTemplate template,
                                                  VirtualMachineProfileImpl vmOldProfile, DataCenterVO zone, List<Long> networkIdList, List<Long> securityGroupIdList)
            throws InsufficientCapacityException, ResourceAllocationException, InvalidParameterValueException {

        LinkedHashSet<NetworkVO> applicableNetworks = new LinkedHashSet<>();
        Map<Long, String> requestedIPv4ForNics = new HashMap<>();
        Map<Long, String> requestedIPv6ForNics = new HashMap<>();
        LinkedHashMap<Network, List<? extends NicProfile>> networks = new LinkedHashMap<>();

        if (_networkModel.checkSecurityGroupSupportForNetwork(newAccount, zone, networkIdList, securityGroupIdList))  {
            logger.debug("Cleanup of old security groups for VM [{}]. They will be recreated for the new account once the VM is started.", vm);
            _securityGroupMgr.removeInstanceFromGroups(vm);

            addNetworksToNetworkIdList(vm, newAccount, networkIdList, applicableNetworks, requestedIPv4ForNics, requestedIPv6ForNics);
            cleanupOfOldOwnerNicsForNetwork(vmOldProfile);

            NetworkVO defaultNetwork = addNicsToApplicableNetworksAndReturnDefaultNetwork(applicableNetworks, requestedIPv4ForNics, requestedIPv6ForNics, networks);

            if (applicableNetworks.isEmpty()) {
                throw new InvalidParameterValueException("No network is specified, please specify one when you move the VM. For now, please add a network to VM on NICs tab.");
            } else {
                allocateNetworksForVm(vm, networks);
            }

            addSecurityGroupsToVm(newAccount, vm, template, securityGroupIdList, defaultNetwork);
            return;
        }

        if (securityGroupIdList != null && !securityGroupIdList.isEmpty()) {
            throw new InvalidParameterValueException("Cannot move VM with security groups; security group feature is not enabled in this zone.");
        }

        addNetworksToNetworkIdList(vm, newAccount, networkIdList, applicableNetworks, requestedIPv4ForNics, requestedIPv6ForNics);
        cleanupOfOldOwnerNicsForNetwork(vmOldProfile);

        if (applicableNetworks.isEmpty()) {
            selectApplicableNetworkToCreateVm(newAccount, zone, applicableNetworks);
        }

        addNicsToApplicableNetworksAndReturnDefaultNetwork(applicableNetworks, requestedIPv4ForNics, requestedIPv6ForNics, networks);

        allocateNetworksForVm(vm, networks);
        logger.debug("Adding [{}] networks to VM [{}].", networks.size(), vm.getInstanceName());
    }

    protected void cleanupOfOldOwnerNicsForNetwork(VirtualMachineProfileImpl vmOldProfile) {
        logger.trace("Cleanup of old owner network for VM [{}].", vmOldProfile);

        _networkMgr.cleanupNics(vmOldProfile);
        _networkMgr.removeNics(vmOldProfile);
    }

    protected void addDefaultNetworkToNetworkList(List<NetworkVO> networkList, Network defaultNetwork) {
        logger.trace("Adding default network to network list.");

        if (defaultNetwork == null) {
            throw new InvalidParameterValueException("Unable to find a default network to start a VM.");
        }

        networkList.add(_networkDao.findById(defaultNetwork.getId()));
    }

    protected void allocateNetworksForVm(UserVmVO vm, LinkedHashMap<Network, List<? extends NicProfile>> networks) throws InsufficientCapacityException {
        logger.trace("Allocating networks for VM [{}].", vm);

        VirtualMachine vmi = _itMgr.findById(vm.getId());
        VirtualMachineProfileImpl vmProfile = new VirtualMachineProfileImpl(vmi);
        _networkMgr.allocate(vmProfile, networks, null);
    }

    protected void addSecurityGroupsToVm(Account newAccount, UserVmVO vm, VirtualMachineTemplate template, List<Long> securityGroupIdList, Network defaultNetwork) {
        int securityIdList = securityGroupIdList != null ? securityGroupIdList.size() : 0;
        logger.debug("Adding security groups no " + securityIdList + " to " + vm.getInstanceName());

        boolean isVmWare = (template.getHypervisorType() == HypervisorType.VMware);
        if (securityGroupIdList != null && isVmWare) {
            throw new InvalidParameterValueException("Security group feature is not supported for VMWare hypervisor.");
        } else if (!isVmWare && (defaultNetwork == null || _networkModel.isSecurityGroupSupportedInNetwork(defaultNetwork)) && _networkModel.canAddDefaultSecurityGroup()) {
            if (securityGroupIdList == null) {
                securityGroupIdList = new ArrayList<>();
            }

            addDefaultSecurityGroupToSecurityGroupIdList(newAccount, securityGroupIdList);
        }

        _securityGroupMgr.addInstanceToGroups(vm, securityGroupIdList);
    }

    /**
     * Adds all networks to the list of network IDs by:
     * attempting to keep the shared network for the VM ({@link #keepOldSharedNetworkForVm(UserVmVO, Account, List, Set, Map, Map)}),
     * adding any additional applicable networks to the VM ({@link #addAdditionalNetworksToVm(UserVmVO, Account, List, Set, Map, Map)}),
     * @param vm The VM to add the networks to.
     * @param newAccount The account to access the networks.
     * @param networkIdList The network IDs which have to be added to the VM.
     * @param applicableNetworks The applicable networks which have to be added to the VM.
     * @param requestedIPv4ForNics All requested IPv4 for NICs.
     * @param requestedIPv6ForNics All requested IPv6 for NICs.
     */
    protected void addNetworksToNetworkIdList(UserVmVO vm, Account newAccount, List<Long> networkIdList, Set<NetworkVO> applicableNetworks,
                                              Map<Long, String> requestedIPv4ForNics, Map<Long, String> requestedIPv6ForNics) {

        logger.trace("Adding networks to network list.");

        keepOldSharedNetworkForVm(vm, newAccount, networkIdList, applicableNetworks, requestedIPv4ForNics, requestedIPv6ForNics);

        addAdditionalNetworksToVm(vm, newAccount, networkIdList, applicableNetworks, requestedIPv4ForNics, requestedIPv6ForNics);
    }

    /**
     * Adds NICs to the applicable networks. The first applicable network is considered the default network, and is associated to the default NIC.
     * @param applicableNetworks The applicable networks which will be associated with NICs.
     * @param requestedIPv4ForNics All requested IPv4 for NICs.
     * @param requestedIPv6ForNics All requested IPv6 for NICs.
     * @param networks The networks to which the networks and NICs have to be added.
     * @return The default network, if it exists. Otherwise, returns null.
     */
    @Nullable
    protected NetworkVO addNicsToApplicableNetworksAndReturnDefaultNetwork(LinkedHashSet<NetworkVO> applicableNetworks, Map<Long, String> requestedIPv4ForNics,
                                                                           Map<Long, String> requestedIPv6ForNics, LinkedHashMap<Network, List<? extends NicProfile>> networks) {

        logger.trace("Adding NICs to applicable networks.");

        NetworkVO defaultNetwork = null;

        if (!applicableNetworks.isEmpty()) {
            NicProfile defaultNic = new NicProfile();
            defaultNic.setDefaultNic(true);
            defaultNetwork = applicableNetworks.iterator().next();

            for (NetworkVO appNet : applicableNetworks) {
                defaultNic.setRequestedIPv4(requestedIPv4ForNics.get(appNet.getId()));
                defaultNic.setRequestedIPv6(requestedIPv6ForNics.get(appNet.getId()));
                networks.put(appNet, new ArrayList<>(Arrays.asList(defaultNic)));

                defaultNic = new NicProfile();
            }
        }
        return defaultNetwork;
    }

    /**
     * Selects the default network as the applicable network to be used to create the VM. If none exists, creates a new one.
     * If no network offerings are applicable, throws a {@link InvalidParameterValueException}.
     * If the network offering applicable is not enabled, throws a {@link InvalidParameterValueException}.
     * If more than one default isolated network is related to the account, throws a {@link InvalidParameterValueException}, since the ID of the network to be used has to be
     * specified.
     * @param newAccount The new account associated to the selected network.
     * @param zone The zone where the network is selected.
     * @param applicableNetworks The applicable networks to which the selected network has to be added to.
     * @throws InsufficientCapacityException
     * @throws ResourceAllocationException
     */
    protected void selectApplicableNetworkToCreateVm(Account newAccount, DataCenterVO zone, Set<NetworkVO> applicableNetworks)
            throws InsufficientCapacityException, ResourceAllocationException {

        logger.trace("Selecting the applicable network to create the VM.");

        NetworkVO defaultNetwork;
        List<? extends Network> virtualNetworks = _networkModel.listNetworksForAccount(newAccount.getId(), zone.getId(), Network.GuestType.Isolated);
        if (virtualNetworks.isEmpty()) {
            throw new CloudRuntimeException(String.format("Could not find an applicable network to create virtual machine for account [%s].", newAccount));
        } else if (virtualNetworks.size() > 1) {
            throw new InvalidParameterValueException(String.format("More than one default isolated network has been found for account [%s]; please specify networkIDs.",
                    newAccount));
        } else {
            defaultNetwork = _networkDao.findById(virtualNetworks.get(0).getId());
        }

        applicableNetworks.add(defaultNetwork);
    }

    /**
     * Adds the default security group to a security group ID list. If the default security group does not exist, creates a new one.
     * @param newAccount The account to be checked for the security groups.
     * @param securityGroupIdList The list of security group IDs.
     */
    protected void addDefaultSecurityGroupToSecurityGroupIdList(Account newAccount, List<Long> securityGroupIdList) {
        logger.debug("Adding default security group to security group list if not already in it.");

        long newAccountId = newAccount.getId();
        SecurityGroup defaultGroup = _securityGroupMgr.getDefaultSecurityGroup(newAccountId);
        boolean defaultGroupPresent = false;

        if (defaultGroup != null) {
            if (securityGroupIdList.contains(defaultGroup.getId())) {
                defaultGroupPresent = true;
            }
        } else {
            logger.debug("Could not find a default security group for account [{}]. Creating a new one.", newAccount);
            defaultGroup = _securityGroupMgr.createSecurityGroup(SecurityGroupManager.DEFAULT_GROUP_NAME, SecurityGroupManager.DEFAULT_GROUP_DESCRIPTION, newAccount.getDomainId(),
                    newAccountId, newAccount.getAccountName());
        }

        if (!defaultGroupPresent) {
            securityGroupIdList.add(defaultGroup.getId());
        }
    }

    /**
     * Attempts to keep the old shared network for the VM to be assigned to a new account by checking if:
     * any old shared network exists,
     * and the new account can use the old shared network.
     * @param vm The VM to be associated to the network.
     * @param newAccount The account which has to be able to access the old shared network.
     * @param networkIdList The IDs of the networks to be checked for.
     * @param applicableNetworks The applicable networks, which will contain the old shared network if applicable.
     * @param requestedIPv4ForNics All requested IPv4 for NICs.
     * @param requestedIPv6ForNics All requested IPv6 for NICs.
     */
    protected void keepOldSharedNetworkForVm(UserVmVO vm, Account newAccount, List<Long> networkIdList, Set<NetworkVO> applicableNetworks, Map<Long, String> requestedIPv4ForNics,
                                             Map<Long, String> requestedIPv6ForNics) {
        logger.trace("Attempting to keep old shared network for VM [{}].", vm);

        if (CollectionUtils.isNotEmpty(networkIdList)) {
            return;
        }

        NicVO defaultNicOld = _nicDao.findDefaultNicForVM(vm.getId());
        if (defaultNicOld == null) {
            return;
        }

        NetworkVO defaultNetworkOld = _networkDao.findById(defaultNicOld.getNetworkId());
        if (canAccountUseNetwork(newAccount, defaultNetworkOld)) {
            applicableNetworks.add(defaultNetworkOld);

            Long defaultNetworkOldId = defaultNetworkOld.getId();
            requestedIPv4ForNics.put(defaultNetworkOldId, defaultNicOld.getIPv4Address());
            requestedIPv6ForNics.put(defaultNetworkOldId, defaultNicOld.getIPv6Address());

            logger.debug("Using old shared network [{}] with old IP [{}] on default NIC of VM [{}].", defaultNicOld.getIPv4Address(), defaultNetworkOld, vm);
        }
    }

    /**
     * Adds any additional networks used by the VM assigned to another user.
     * If one of the networks does not exist, throws a {@link InvalidParameterValueException}.
     * If any of the network offerings is system only, throws a {@link InvalidParameterValueException}.
     * @param vm The VM to which the networks are associated to.
     * @param newAccount The new account which will access the VM.
     * @param networkIdList The list of network IDs to be checked if they can be added to the VM.
     * @param applicableNetworks The list of applicable networks to be added to the VM.
     * @param requestedIPv4ForNics All requested IPv4 for NICs.
     * @param requestedIPv6ForNics All requested IPv6 for NICs.
     */
    protected void addAdditionalNetworksToVm(UserVmVO vm, Account newAccount, List<Long> networkIdList, Set<NetworkVO> applicableNetworks, Map<Long, String> requestedIPv4ForNics,
                                             Map<Long, String> requestedIPv6ForNics) {
        logger.trace("Adding additional networks to VM [{}].", vm);

        if (CollectionUtils.isEmpty(networkIdList)) {
            return;
        }

        for (Long networkId : networkIdList) {
            NetworkVO network = _networkDao.findById(networkId);
            if (network == null) {
                InvalidParameterValueException ex = new InvalidParameterValueException("Unable to find specified Network ID.");
                ex.addProxyObject(networkId.toString(), "networkId");
                throw ex;
            }

            _networkModel.checkNetworkPermissions(newAccount, network);

            NetworkOffering networkOffering = _entityMgr.findById(NetworkOffering.class, network.getNetworkOfferingId());
            if (networkOffering.isSystemOnly()) {
                throw new InvalidParameterValueException(String.format("Specified network [%s] is system only and cannot be used for VM deployment.", network));
            }

            if (network.getGuestType() == Network.GuestType.Shared && network.getAclType() == ACLType.Domain) {
                NicVO nicOld = _nicDao.findByNtwkIdAndInstanceId(networkId, vm.getId());
                if (nicOld != null) {
                    requestedIPv4ForNics.put(networkId, nicOld.getIPv4Address());
                    requestedIPv6ForNics.put(networkId, nicOld.getIPv6Address());
                    logger.debug("Using old shared network [{}] with old IP [{}] on NIC of VM [{}].", network, nicOld.getIPv4Address(), vm);
                }
            }
            logger.debug("Added network [{}] to VM [{}].", network.getName(), vm.getId());
            applicableNetworks.add(network);
        }
    }

    protected void updateSnapshotPolicyOwnership(List<VolumeVO> volumes, Account newAccount) {
        logger.debug("Updating snapshot policy ownership for volumes of VM being assigned to account [{}]", newAccount);

        for (VolumeVO volume : volumes) {
            List<SnapshotPolicyVO> snapshotPolicies = snapshotPolicyDao.listByVolumeId(volume.getId());
            for (SnapshotPolicyVO policy : snapshotPolicies) {
                logger.trace("Updating snapshot policy [{}] ownership from account [{}] to account [{}]",
                        policy.getId(), policy.getAccountId(), newAccount.getAccountId());

                policy.setAccountId(newAccount.getAccountId());
                policy.setDomainId(newAccount.getDomainId());
                snapshotPolicyDao.update(policy.getId(), policy);
            }
        }
    }

    protected void updateBackupScheduleOwnership(UserVmVO vm, Account newAccount) {
        logger.debug("Updating backup schedule ownership for VM [{}] being assigned to account [{}]", vm, newAccount);

        List<BackupScheduleVO> backupSchedules = backupScheduleDao.listByVM(vm.getId());
        for (BackupScheduleVO schedule : backupSchedules) {
            logger.trace("Updating backup schedule [{}] ownership from account [{}] to account [{}]",
                    schedule.getId(), schedule.getAccountId(), newAccount.getAccountId());

            schedule.setAccountId(newAccount.getAccountId());
            schedule.setDomainId(newAccount.getDomainId());
            backupScheduleDao.update(schedule.getId(), schedule);
        }
    }

    /**
     * Attempts to create a network suitable for the creation of a VM ({@link NetworkOrchestrationService#createGuestNetwork}).
     * If no physical network is found, throws a {@link InvalidParameterValueException}.
     * @param caller The account which calls for the network creation.
     * @param newAccount The account to which the network will be created.
     * @param zone The zone where the network will be created.
     * @param requiredOffering The network offering required to create the network.
     * @return The NetworkVO for the network created.
     * @throws InsufficientCapacityException
     * @throws ResourceAllocationException
     */
    protected NetworkVO createApplicableNetworkToCreateVm(Account newAccount, DataCenterVO zone)
            throws InsufficientCapacityException, ResourceAllocationException {

        logger.trace("Creating an applicable network to create the VM.");

        NetworkVO defaultNetwork;
        long zoneId = zone.getId();
        Account caller = CallContext.current().getCallingAccount();
        NetworkOfferingVO requiredOffering = getOfferingWithRequiredAvailabilityForNetworkCreation();
        String requiredOfferingTags = requiredOffering.getTags();

        long physicalNetworkId = _networkModel.findPhysicalNetworkId(zoneId, requiredOfferingTags, requiredOffering.getTrafficType());

        PhysicalNetwork physicalNetwork = _physicalNetworkDao.findById(physicalNetworkId);
        if (physicalNetwork == null) {
            throw new InvalidParameterValueException(String.format("Unable to find physical network with ID [%s] and tag [%s].", physicalNetworkId, requiredOfferingTags));
        }

        long requiredOfferingId = requiredOffering.getId();
        logger.debug("Creating network for account [{}] from the network offering [{}] as a part of VM deployment process.", newAccount, requiredOfferingId);

        String networkName = String.format("%s-network", newAccount.getAccountName());
        Network newNetwork = _networkMgr.createGuestNetwork(requiredOfferingId, networkName, networkName, null, null, null,
                false, null, newAccount, null, physicalNetwork, zoneId, ACLType.Account, null, null, null, null, true, null,
                null, null, null, null, null, null, null, null, null, null);

        if (requiredOffering.isPersistent()) {
            newNetwork = implementNetwork(caller, zone, newNetwork);
        }

        defaultNetwork = _networkDao.findById(newNetwork.getId());
        return defaultNetwork;
    }

    protected Network implementNetwork(Account caller, DataCenterVO zone, Network newNetwork) {
        logger.trace("Implementing network [{}].", newNetwork);

        DeployDestination dest = new DeployDestination(zone, null, null, null);

        Journal journal = new Journal.LogJournal("Implementing " + newNetwork, logger);

        UserVO callerUser = _userDao.findById(CallContext.current().getCallingUserId());
        ReservationContext context = new ReservationContextImpl(UUID.randomUUID().toString(), journal, callerUser, caller);

        logger.debug("Implementing the network for account [{}] as a part of network provision for persistent networks.", newNetwork);

        try {
            Pair<? extends NetworkGuru, ? extends Network> implementedNetwork = _networkMgr.implementNetwork(newNetwork.getId(), dest, context);

            if (implementedNetwork == null || implementedNetwork.first() == null || implementedNetwork.second() == null) {
                logger.warn("Failed to implement network [{}].", newNetwork);
            } else {
                newNetwork = implementedNetwork.second();
            }
        } catch (Exception ex) {
            logger.warn("Failed to implement network [{}] elements and resources as a part of network provision for persistent network due to [{}].", newNetwork, ex.getMessage(), ex);
            throw new CloudRuntimeException(String.format("Failed to implement network [%s] elements and resources as a part of network provision.", newNetwork));
        }

        return newNetwork;
    }

    protected boolean canAccountUseNetwork(Account newAccount, Network network) {
        if (network != null && network.getAclType() == ACLType.Domain && (network.getGuestType() == Network.GuestType.Shared || network.getGuestType() == Network.GuestType.L2)) {
            try {
                _networkModel.checkNetworkPermissions(newAccount, network);
                return true;
            } catch (PermissionDeniedException e) {
                logger.debug("[{}] network [{}] cannot be used by new account [{}].", network.getGuestType(), network, newAccount);
                return false;
            }
        }
        return false;
    }

    private DiskOfferingVO validateAndGetDiskOffering(Long diskOfferingId, UserVmVO vm, Account caller) {
        DiskOfferingVO diskOffering = _diskOfferingDao.findById(diskOfferingId);
        if (diskOffering == null) {
            throw new InvalidParameterValueException("Cannot find disk offering with ID " + diskOfferingId);
        }
        DataCenterVO zone = dataCenterDao.findById(vm.getDataCenterId());
        _accountMgr.checkAccess(caller, diskOffering, zone);
        ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(vm.getServiceOfferingId());
        if (serviceOffering.getDiskOfferingStrictness() && !serviceOffering.getDiskOfferingId().equals(diskOfferingId)) {
            throw new InvalidParameterValueException("VM's service offering has a strict disk offering requirement, and the specified disk offering does not match");
        }
        return diskOffering;
    }

    @Override
    public UserVm restoreVM(RestoreVMCmd cmd) throws InsufficientCapacityException, ResourceUnavailableException, ResourceAllocationException {
        // Input validation
        Account caller = CallContext.current().getCallingAccount();

        long vmId = cmd.getVmId();
        Long newTemplateId = cmd.getTemplateId();
        Long rootDiskOfferingId = cmd.getRootDiskOfferingId();
        boolean expunge = cmd.getExpungeRootDisk();
        Map<String, String> details = cmd.getDetails();

        verifyDetails(details);

        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            InvalidParameterValueException ex = new InvalidParameterValueException("Cannot find VM with ID " + vmId);
            ex.addProxyObject(String.valueOf(vmId), "vmId");
            throw ex;
        }
        if (UserVmManager.SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("Operation not supported on Shared FileSystem Instance");
        }
        if (Hypervisor.HypervisorType.External.equals(vm.getHypervisorType())) {
            logger.error("Restore VM not supported for {} as it is {} hypervisor instance",
                    vm, Hypervisor.HypervisorType.External.name());
            throw new InvalidParameterValueException(String.format("Operation not supported for instance: %s",
                    vm.getName()));
        }
        if (isVMPartOfAnyCKSCluster(vm)) {
            throw new UnsupportedServiceException("Cannot restore VM with id = " + vm.getUuid() +
                    " as it belongs to a CKS cluster. Please remove the VM from the CKS cluster before restoring.");
        }
        _accountMgr.checkAccess(caller, null, true, vm);

        VMTemplateVO template;
        if (newTemplateId != null) {
            template = _templateDao.findById(newTemplateId);
            if (template == null) {
                throw new InvalidParameterValueException("Cannot find template with ID " + newTemplateId);
            }
        } else {
            template = _templateDao.findById(vm.getTemplateId());
            if (template == null) {
                throw new InvalidParameterValueException("Cannot find template linked with VM");
            }
        }
        DiskOffering diskOffering = rootDiskOfferingId != null ? validateAndGetDiskOffering(rootDiskOfferingId, vm, caller) : null;
        if (template.getSize() != null) {
            String rootDiskSize = details.get(VmDetailConstants.ROOT_DISK_SIZE);
            Long templateSize = template.getSize();
            if (StringUtils.isNumeric(rootDiskSize)) {
                if (Long.parseLong(rootDiskSize) * GiB_TO_BYTES < templateSize) {
                    throw new InvalidParameterValueException(String.format("Root disk size [%s] is smaller than the template size [%s]", rootDiskSize, templateSize));
                }
            } else if (diskOffering != null && diskOffering.getDiskSize() < templateSize) {
                throw new InvalidParameterValueException(String.format("Disk size for selected offering [%s] is less than the template's size [%s]", diskOffering.getDiskSize(), templateSize));
            }
        }

        if (HypervisorType.External.equals(vm.getHypervisorType())) {
            throw new InvalidParameterValueException("Restore VM instance operation is not allowed for External hypervisor type");
        }

        //check if there are any active snapshots on volumes associated with the VM
        logger.debug("Checking if there are any ongoing snapshots on the ROOT volumes associated with VM {}", vm);
        if (checkStatusOfVolumeSnapshots(vm, Volume.Type.ROOT)) {
            throw new CloudRuntimeException("There is/are unbacked up snapshot(s) on ROOT volume, Re-install VM is not permitted, please try again later.");
        }
        logger.debug("Found no ongoing snapshots on volume of type ROOT, for the vm {}", vm);
        return restoreVMInternal(caller, vm, newTemplateId, rootDiskOfferingId, expunge, details);
    }

    public UserVm restoreVMInternal(Account caller, UserVmVO vm, Long newTemplateId, Long rootDiskOfferingId, boolean expunge, Map<String, String> details) throws InsufficientCapacityException, ResourceUnavailableException, ResourceAllocationException {
        checkFastCloneOperationAllowed(vm.getId(), "restore");
        for (VolumeVO root : _volsDao.findByInstanceAndType(vm.getId(), Volume.Type.ROOT)) {
            DrVolumeOperationGuard.check(root.getId(), vm.getId(), DrVolumeOperationGuard.Operation.REPLACE_ROOT);
        }
        return _itMgr.restoreVirtualMachine(vm.getId(), newTemplateId, rootDiskOfferingId, expunge, details);
    }


    public UserVm restoreVMInternal(Account caller, UserVmVO vm) throws InsufficientCapacityException, ResourceUnavailableException, ResourceAllocationException {
        return restoreVMInternal(caller, vm, null, null, false, null);
    }

    // A removed source image cannot be reinstalled, but its metadata is still needed
    // to validate/account a replacement before any root disk is detached.
    protected VMTemplateVO getCurrentTemplateForRestore(UserVmVO vm) {
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
        if (template == null) {
            throw new InvalidParameterValueException("Cannot restore VM because original template metadata is unavailable");
        }
        return template;
    }

    private VMTemplateVO getRestoreVirtualMachineTemplate(Account caller, Long newTemplateId, List<VolumeVO> rootVols, UserVmVO vm) {
        VMTemplateVO template = null;
        if (CollectionUtils.isNotEmpty(rootVols)) {
            VolumeVO root = rootVols.get(0);
            Long templateId = root.getTemplateId();
            boolean isISO = false;
            if (templateId == null) {
                // Assuming that for a vm deployed using ISO, template ID is set to NULL
                isISO = true;
                templateId = vm.getIsoId();
            }
            //newTemplateId can be either template or ISO id. In the following snippet based on the vm deployment (from template or ISO) it is handled accordingly
            if (newTemplateId != null) {
                template = _templateDao.findById(newTemplateId);
                _accountMgr.checkAccess(caller, null, true, template);
                if (isISO) {
                    if (!template.getFormat().equals(ImageFormat.ISO)) {
                        throw new InvalidParameterValueException("VM has been created using an ISO therefore it can not be re-installed with a template");
                    }
                } else {
                    if (template.getFormat().equals(ImageFormat.ISO)) {
                        throw new InvalidParameterValueException("Invalid template id provided to restore the VM ");
                    }
                }
            } else {
                if (isISO && templateId == null) {
                    throw new CloudRuntimeException("Cannot restore the VM since there is no ISO attached to VM");
                }
                template = _templateDao.findById(templateId);
                if (template == null) {
                    InvalidParameterValueException ex = new InvalidParameterValueException("Cannot find template/ISO for specified volumeid and vmId");
                    ex.addProxyObject(vm.getUuid(), "vmId");
                    ex.addProxyObject(root.getUuid(), "volumeId");
                    throw ex;
                }
            }
        }

        return template;
    }

    @Override
    public UserVm restoreVirtualMachine(final Account caller, final long vmId, final Long newTemplateId,
            final Long rootDiskOfferingId,
            final boolean expunge, final Map<String, String> details) throws InsufficientCapacityException, ResourceUnavailableException {
        Long userId = caller.getId();
        _userDao.findById(userId);
        UserVmVO vm = _vmDao.findById(vmId);
        _accountMgr.checkAccess(caller, null, true, vm);
        DrVmOperationGuard.check(vmId, Operation.RESTORE);
        Account owner = _accountDao.findById(vm.getAccountId());
        boolean needRestart = false;

        // Input validation
        if (owner == null) {
            throw new InvalidParameterValueException("The owner of " + vm + " does not exist: " + vm.getAccountId());
        }

        if (owner.getState() == Account.State.DISABLED) {
            throw new PermissionDeniedException(String.format("The owner of %s is disabled: %s", vm, owner));
        }

        if (vm.getState() != VirtualMachine.State.Running && vm.getState() != VirtualMachine.State.Stopped) {
            throw new CloudRuntimeException("Vm " + vm.getUuid() + " currently in " + vm.getState() + " state, restore vm can only execute when VM in Running or Stopped");
        }

        if (vm.getState() == VirtualMachine.State.Running) {
            needRestart = true;
        }

        requireUnqualifiedVmAllocation(vmId, "VM restore");
        if (rootDiskOfferingId != null) {
            com.cloud.storage.VolumeAllocationPolicy.requireLegacyExecution(allocationDetailsDao.listDetailsKeyPairs(rootDiskOfferingId));
        }
        VMTemplateVO currentTemplate = getCurrentTemplateForRestore(vm);
        List<VolumeVO> rootVols = _volsDao.findByInstanceAndType(vmId, Volume.Type.ROOT);
        if (rootVols.isEmpty()) {
            InvalidParameterValueException ex = new InvalidParameterValueException("Can not find root volume for VM " + vm.getUuid());
            ex.addProxyObject(vm.getUuid(), "vmId");
            throw ex;
        }
        if (rootVols.size() > 1 && currentTemplate != null && !currentTemplate.isDeployAsIs()) {
            InvalidParameterValueException ex = new InvalidParameterValueException("There are " + rootVols.size() + " root volumes for VM " + vm.getUuid());
            ex.addProxyObject(vm.getUuid(), "vmId");
            throw ex;
        }

        // If target VM has associated VM snapshots then don't allow restore of VM
        List<VMSnapshotVO> vmSnapshots = _vmSnapshotDao.findByVm(vmId);
        if (vmSnapshots.size() > 0) {
            throw new InvalidParameterValueException("Unable to restore Instance, please remove Instance Snapshots before restoring Instance");
        }

        VMTemplateVO template = getRestoreVirtualMachineTemplate(caller, newTemplateId, rootVols, vm);
        DiskOffering diskOffering = rootDiskOfferingId != null ? _diskOfferingDao.findById(rootDiskOfferingId) : null;

        List<Reserver> reservations = new ArrayList<>();
        try {
        checkRestoreVmFromTemplate(vm, template, rootVols, diskOffering, details, reservations);

        if (needRestart) {
            try {
                _itMgr.stop(vm.getUuid());
                vm.setState(State.Stopped);
            } catch (ResourceUnavailableException e) {
                logger.debug("Stop vm {} failed", vm, e);
                CloudRuntimeException ex = new CloudRuntimeException("Stop vm failed for specified vmId");
                ex.addProxyObject(vm.getUuid(), "vmId");
                throw ex;
            }
        }

        for (VolumeVO root : rootVols) {
            if ( !Volume.State.Allocated.equals(root.getState()) || newTemplateId != null || diskOffering != null) {
                _volumeService.validateDestroyVolume(root, caller, Volume.State.Allocated.equals(root.getState()) || expunge, false);
                final UserVmVO userVm = vm;
                Pair<UserVmVO, Volume> vmAndNewVol = Transaction.execute(new TransactionCallbackWithException<Pair<UserVmVO, Volume>, CloudRuntimeException>() {
                    @Override
                    public Pair<UserVmVO, Volume> doInTransaction(final TransactionStatus status) throws CloudRuntimeException {
                        Long templateId = root.getTemplateId();
                        boolean isISO = false;
                        if (templateId == null) {
                            // Assuming that for a vm deployed using ISO, template ID is set to NULL
                            isISO = true;
                            templateId = userVm.getIsoId();
                        }

                        /* If new template/ISO is provided allocate a new volume from new template/ISO otherwise allocate new volume from original template/ISO */
                        Volume newVol = null;
                        if (newTemplateId != null) {
                            if (isISO) {
                                newVol = volumeMgr.allocateDuplicateVolume(root, diskOffering, null);
                                userVm.setIsoId(newTemplateId);
                                userVm.setGuestOSId(template.getGuestOSId());
                                userVm.setTemplateId(newTemplateId);
                            } else {
                                newVol = volumeMgr.allocateDuplicateVolume(root, diskOffering, newTemplateId);
                                userVm.setGuestOSId(template.getGuestOSId());
                                userVm.setTemplateId(newTemplateId);
                            }
                            // check and update VM if it can be dynamically scalable with the new template
                            updateVMDynamicallyScalabilityUsingTemplate(userVm, newTemplateId);
                        } else {
                            newVol = volumeMgr.allocateDuplicateVolume(root, diskOffering, null);
                        }

                        getRootVolumeSizeForVmRestore(newVol, template, userVm, diskOffering, details, true);
                        volumeMgr.saveVolumeDetails(newVol.getDiskOfferingId(), newVol.getId());
                        newVol = _volsDao.findById(newVol.getId());

                        // 1. Save usage event and update resource count for user vm volumes
                        try {
                            _resourceLimitMgr.incrementVolumeResourceCount(userVm.getAccountId(), newVol.isDisplay(),
                                    newVol.getSize(), diskOffering != null ? diskOffering : _diskOfferingDao.findById(newVol.getDiskOfferingId()));
                        } catch (final CloudRuntimeException e) {
                            throw e;
                        } catch (final Exception e) {
                            logger.error("Unable to restore VM {}", userVm, e);
                            throw new CloudRuntimeException(e);
                        }

                        // 2. Create Usage event for the newly created volume
                        UsageEventVO usageEvent = new UsageEventVO(EventTypes.EVENT_VOLUME_CREATE, newVol.getAccountId(), newVol.getDataCenterId(), newVol.getId(), newVol.getName(), newVol.getDiskOfferingId(), template.getId(), newVol.getSize());
                        _usageEventDao.persist(usageEvent);

                        return new Pair<>(userVm, newVol);
                    }
                });

                vm = vmAndNewVol.first();
                Volume newVol = vmAndNewVol.second();

                handleManagedStorage(vm, root);

                _volsDao.attachVolume(newVol.getId(), vmId, newVol.getDeviceId());
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_ATTACH, newVol.getAccountId(), newVol.getDataCenterId(), newVol.getId(), newVol.getName(),
                        newVol.getDiskOfferingId(), newVol.getTemplateId(), newVol.getSize(), Volume.class.getName(), newVol.getUuid(), vmId, newVol.isDisplay());

                // Detach, destroy and create the usage event for the old root volume.
                internalBackupService.prepareVolumeForDetach(root, vm);
                _volsDao.detachVolume(root.getId());
                destroyVolumeInContext(vm, Volume.State.Allocated.equals(root.getState()) || expunge, root);

                if (currentTemplate.getId() != template.getId() && VirtualMachine.Type.User.equals(vm.type) && !VirtualMachineManager.ResourceCountRunningVMsonly.value()) {
                    ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
                    _resourceLimitMgr.updateVmResourceCountForTemplateChange(vm.getAccountId(), vm.isDisplay(), serviceOffering, currentTemplate, template);
                }

                // For VMware hypervisor since the old root volume is replaced by the new root volume, force expunge old root volume if it has been created in storage
                if (vm.getHypervisorType() == HypervisorType.VMware) {
                    VolumeInfo volumeInStorage = volFactory.getVolume(root.getId());
                    if (volumeInStorage != null) {
                        logger.info("Expunging volume {} from primary data store", root);
                        AsyncCallFuture<VolumeApiResult> future = _volService.expungeVolumeAsync(volFactory.getVolume(root.getId()));
                        try {
                            future.get();
                        } catch (Exception e) {
                            logger.debug("Failed to expunge volume: {}", root, e);
                        }
                    }
                }
            }
        }

        Map<VirtualMachineProfile.Param, Object> params = null;
        String password = null;

        if (template.isEnablePassword()) {
            password = _mgr.generateRandomPassword();
            boolean result = resetVMPasswordInternal(vmId, password);
            if (!result) {
                throw new CloudRuntimeException("VM reset is completed but failed to reset password for the virtual machine ");
            }
            vm.setPassword(password);
        }
        if (needRestart) {
            try {
                if (Objects.nonNull(password)) {
                    params = new HashMap<>();
                    params.put(VirtualMachineProfile.Param.VmPassword, password);
                }
                _itMgr.start(vm.getUuid(), params);
                vm = _vmDao.findById(vmId);
                if (template.isEnablePassword()) {
                    // this value is not being sent to the backend; need only for api
                    // display purposes
                    vm.setPassword(password);
                    if (vm.isUpdateParameters()) {
                        vm.setUpdateParameters(false);
                        _vmDao.loadDetails(vm);
                        if (vm.getDetail(VmDetailConstants.PASSWORD) != null) {
                            vmInstanceDetailsDao.removeDetail(vm.getId(), VmDetailConstants.PASSWORD);
                        }
                        _vmDao.update(vm.getId(), vm);
                    }
                }
            } catch (Exception e) {
                logger.debug("Unable to start VM " + vm.getUuid(), e);
                CloudRuntimeException ex = new CloudRuntimeException("Unable to start VM with specified id" + e.getMessage());
                ex.addProxyObject(vm.getUuid(), "vmId");
                throw ex;
            }
        }

        logger.debug("Restore VM {} done successfully", vm);
        return vm;

        } catch (ResourceAllocationException e) {
            logger.error("Failed to restore VM {} due to {}", vm, e.getMessage(), e);
            throw new CloudRuntimeException("Failed to restore VM " + vm.getUuid() + " due to " + e.getMessage(), e);
        } finally {
            ReservationHelper.closeAll(reservations);
        }
    }

    Long getRootVolumeSizeForVmRestore(Volume vol, VMTemplateVO template, UserVmVO userVm, DiskOffering diskOffering, Map<String, String> details, boolean update) {
        VolumeVO resizedVolume = (VolumeVO) vol;
        Long size = null;
        if (template != null && template.getSize() != null) {
            VMInstanceDetailVO vmRootDiskSizeDetail = vmInstanceDetailsDao.findDetail(userVm.getId(), VmDetailConstants.ROOT_DISK_SIZE);
            if (vmRootDiskSizeDetail == null) {
                size = template.getSize();
            } else {
                long rootDiskSize = Long.parseLong(vmRootDiskSizeDetail.getValue()) * GiB_TO_BYTES;
                if (template.getSize() >= rootDiskSize) {
                    size = template.getSize();
                    if (update) {
                        vmInstanceDetailsDao.remove(vmRootDiskSizeDetail.getId());
                    }
                } else {
                    size = rootDiskSize;
                }
            }
            if (update) {
                resizedVolume.setSize(size);
            }
        }

        if (diskOffering != null) {
            if (update) {
                resizedVolume.setDiskOfferingId(diskOffering.getId());
            }
            // Size of disk offering should be greater than or equal to the template's size and this should be validated before this
            if (!diskOffering.isCustomized()) {
                size = diskOffering.getDiskSize();
                if (update) {
                    resizedVolume.setSize(diskOffering.getDiskSize());
                }
            }

            if (update) {
                if (diskOffering.getMinIops() != null) {
                    resizedVolume.setMinIops(diskOffering.getMinIops());
                }
                if (diskOffering.getMaxIops() != null) {
                    resizedVolume.setMaxIops(diskOffering.getMaxIops());
                }
            }
        }

        // Size of disk should be greater than or equal to the template's size and this should be validated before this
        if (MapUtils.isNotEmpty(details)) {
            if (StringUtils.isNumeric(details.get(VmDetailConstants.ROOT_DISK_SIZE))) {
                Long rootDiskSize = Long.parseLong(details.get(VmDetailConstants.ROOT_DISK_SIZE)) * GiB_TO_BYTES;
                size = rootDiskSize;
                if (update) {
                    resizedVolume.setSize(rootDiskSize);
                }
                VMInstanceDetailVO vmRootDiskSizeDetail = vmInstanceDetailsDao.findDetail(userVm.getId(), VmDetailConstants.ROOT_DISK_SIZE);
                if (update) {
                    if (vmRootDiskSizeDetail != null) {
                        vmRootDiskSizeDetail.setValue(details.get(VmDetailConstants.ROOT_DISK_SIZE));
                        vmInstanceDetailsDao.update(vmRootDiskSizeDetail.getId(), vmRootDiskSizeDetail);
                    } else {
                        vmInstanceDetailsDao.persist(new VMInstanceDetailVO(userVm.getId(), VmDetailConstants.ROOT_DISK_SIZE,
                                details.get(VmDetailConstants.ROOT_DISK_SIZE), true));
                    }
                }
            }
            if (update) {
                String minIops = details.get(MIN_IOPS);
                String maxIops = details.get(MAX_IOPS);

                if (StringUtils.isNumeric(minIops)) {
                    resizedVolume.setMinIops(Long.parseLong(minIops));
                }
                if (StringUtils.isNumeric(maxIops)) {
                    resizedVolume.setMinIops(Long.parseLong(maxIops));
                }
            }
        }
        if (update) {
            _volsDao.update(resizedVolume.getId(), resizedVolume);
        }
        return size;
    }

    private void updateVMDynamicallyScalabilityUsingTemplate(UserVmVO vm, Long newTemplateId) {
        ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(vm.getServiceOfferingId());
        VMTemplateVO newTemplate = _templateDao.findById(newTemplateId);
        boolean dynamicScalingEnabled = checkIfDynamicScalingCanBeEnabled(vm, serviceOffering, newTemplate, vm.getDataCenterId());
        vm.setDynamicallyScalable(dynamicScalingEnabled);
        _vmDao.update(vm.getId(), vm);
    }

    /**
     * Perform basic checkings to make sure restore is possible. If not, #InvalidParameterValueException is thrown.
     *
     * @param vm vm
     * @param template template
     * @throws InvalidParameterValueException if restore is not possible
     */
    private void checkRestoreVmFromTemplate(UserVmVO vm, VMTemplateVO template, List<VolumeVO> rootVolumes, DiskOffering newDiskOffering, Map<String,String> details, List<Reserver> reservations) throws ResourceAllocationException {
        if (TemplateType.SHAREDFS.equals(template.getTemplateType()) && !SHAREDFSVM.equals(vm.getUserVmType())) {
            throw new InvalidParameterValueException("This template can only be used to restore a SharedFS VM");
        }
        TemplateDataStoreVO tmplStore;
        if (!template.isDirectDownload()) {
            tmplStore = _templateStoreDao.findByTemplateZoneReady(template.getId(), vm.getDataCenterId());
            if (tmplStore == null) {
                throw new InvalidParameterValueException("Cannot restore the vm as the template " + template.getUuid() + " isn't available in the zone");
            }
        } else {
            tmplStore = _templateStoreDao.findByTemplate(template.getId(), DataStoreRole.Image);
            if (tmplStore == null || (tmplStore != null && !tmplStore.getDownloadState().equals(VMTemplateStorageResourceAssoc.Status.BYPASSED))) {
                throw new InvalidParameterValueException("Cannot restore the vm as the bypassed template " + template.getUuid() + " isn't available in the zone");
            }
        }

        AccountVO owner = _accountDao.findByIdIncludingRemoved(vm.getAccountId());
        if (vm.getTemplateId() != template.getId()) {
            ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(vm.getId(), vm.getServiceOfferingId());
            VMTemplateVO currentTemplate = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
            _resourceLimitMgr.checkVmResourceLimitsForTemplateChange(owner, vm.isDisplay(), serviceOffering, currentTemplate, template, reservations);
        }

        for (Volume vol : rootVolumes) {
            Long newSize = getRootVolumeSizeForVmRestore(vol, template, vm, newDiskOffering, details, false);
            if (newSize == null) {
                newSize = vol.getSize();
            }
            if (newDiskOffering != null || !vol.getSize().equals(newSize)) {
                DiskOffering currentOffering = _diskOfferingDao.findById(vol.getDiskOfferingId());
                _resourceLimitMgr.checkVolumeResourceLimitForDiskOfferingChange(owner, vol.isDisplay(),
                        vol.getSize(), newSize, currentOffering, newDiskOffering, reservations);
            }
        }
    }

    private void handleManagedStorage(UserVmVO vm, VolumeVO root) {
        if (Volume.State.Allocated.equals(root.getState())) {
            return;
        }

        StoragePoolVO storagePool = _storagePoolDao.findById(root.getPoolId());

        if (storagePool != null && storagePool.isManaged()) {
            Long hostId = vm.getHostId() != null ? vm.getHostId() : vm.getLastHostId();

            if (hostId != null) {
                Host host = _hostDao.findById(hostId);
                if (host == null) {
                    logger.warn("Host {} not found", hostId);
                    return;
                }

                VolumeInfo volumeInfo = volFactory.getVolume(root.getId());

                final Command cmd;

                if (host.getHypervisorType() == HypervisorType.XenServer) {
                    DiskTO disk = new DiskTO(volumeInfo.getTO(), root.getDeviceId(), root.getPath(), root.getVolumeType());

                    // it's OK in this case to send a detach command to the host for a root volume as this
                    // will simply lead to the SR that supports the root volume being removed
                    cmd = new DettachCommand(disk, vm.getInstanceName());

                    DettachCommand detachCommand = (DettachCommand)cmd;

                    detachCommand.setManaged(true);

                    detachCommand.setStorageHost(storagePool.getHostAddress());
                    detachCommand.setStoragePort(storagePool.getPort());

                    detachCommand.set_iScsiName(root.get_iScsiName());
                }
                else if (host.getHypervisorType() == HypervisorType.VMware) {
                    PrimaryDataStore primaryDataStore = (PrimaryDataStore)volumeInfo.getDataStore();
                    Map<String, String> details = primaryDataStore.getDetails();

                    if (details == null) {
                        details = new HashMap<>();

                        primaryDataStore.setDetails(details);
                    }

                    details.put(DiskTO.MANAGED, Boolean.TRUE.toString());

                    cmd = new DeleteCommand(volumeInfo.getTO());
                }
                else if (host.getHypervisorType() == HypervisorType.KVM) {
                    cmd = null;
                }
                else {
                    throw new CloudRuntimeException("This hypervisor type is not supported on managed storage for this command.");
                }

                if (cmd != null) {
                    Commands cmds = new Commands(Command.OnError.Stop);

                    cmds.addCommand(cmd);

                    try {
                        _agentMgr.send(hostId, cmds);
                    } catch (Exception ex) {
                        throw new CloudRuntimeException(ex.getMessage());
                    }

                    if (!cmds.isSuccessful()) {
                        for (Answer answer : cmds.getAnswers()) {
                            if (!answer.getResult()) {
                                logger.warn("Failed to reset vm {} due to: {}", vm, answer.getDetails());

                                throw new CloudRuntimeException("Unable to reset " + vm + " due to " + answer.getDetails());
                            }
                        }
                    }
                }

                // root.getPoolId() should be null if the VM we are detaching the disk from has never been started before
                DataStore dataStore = root.getPoolId() != null ? _dataStoreMgr.getDataStore(root.getPoolId(), DataStoreRole.Primary) : null;

                volumeMgr.revokeAccess(volFactory.getVolume(root.getId()), host, dataStore);

                if (dataStore != null) {
                    handleTargetsForVMware(host.getId(), storagePool.getHostAddress(), storagePool.getPort(), root.get_iScsiName());
                }
            }
        }
    }

    private void handleTargetsForVMware(long hostId, String storageAddress, int storagePort, String iScsiName) {
        HostVO host = _hostDao.findById(hostId);

        if (host.getHypervisorType() == HypervisorType.VMware) {
            ModifyTargetsCommand cmd = new ModifyTargetsCommand();

            List<Map<String, String>> targets = new ArrayList<>();

            Map<String, String> target = new HashMap<>();

            target.put(ModifyTargetsCommand.STORAGE_HOST, storageAddress);
            target.put(ModifyTargetsCommand.STORAGE_PORT, String.valueOf(storagePort));
            target.put(ModifyTargetsCommand.IQN, iScsiName);

            targets.add(target);

            cmd.setTargets(targets);
            cmd.setApplyToAllHostsInCluster(true);
            cmd.setAdd(false);
            cmd.setTargetTypeToRemove(ModifyTargetsCommand.TargetTypeToRemove.DYNAMIC);

            sendModifyTargetsCommand(cmd, host);
        }
    }

    private void sendModifyTargetsCommand(ModifyTargetsCommand cmd, HostVO host) {
        Answer answer = _agentMgr.easySend(host.getId(), cmd);

        if (answer == null) {
            String msg = "Unable to get an answer to the modify targets command";

            logger.warn(msg);
        }
        else if (!answer.getResult()) {
            String msg = String.format("Unable to modify target on the following host: %s", host);

            logger.warn(msg);
        }
    }

    @Override
    public void prepareStop(VirtualMachineProfile profile) {
        collectVmDiskAndNetworkStatistics(profile.getId(), State.Stopping);
    }

    @Override
    public void finalizeUnmanage(VirtualMachine vm) {
    }

    private void encryptAndStorePassword(UserVmVO vm, String password) {
        String sshPublicKeys = vm.getDetail(VmDetailConstants.SSH_PUBLIC_KEY);
        if (sshPublicKeys != null && !sshPublicKeys.equals("") && password != null && !password.equals("saved_password")) {
            if (!sshPublicKeys.startsWith("ssh-rsa")) {
                logger.warn("Only RSA public keys can be used to encrypt a vm password.");
                return;
            }
            String encryptedPasswd = RSAHelper.encryptWithSSHPublicKey(sshPublicKeys, password);
            if (encryptedPasswd == null) {
                throw new CloudRuntimeException("Error encrypting password");
            }

            vm.setDetail(VmDetailConstants.ENCRYPTED_PASSWORD, encryptedPasswd);
            _vmDao.saveDetails(vm);
        }
    }

    @Override
    public void persistDeviceBusInfo(UserVmVO vm, String rootDiskController) {
        String existingVmRootDiskController = vm.getDetail(VmDetailConstants.ROOT_DISK_CONTROLLER);
        if (StringUtils.isEmpty(existingVmRootDiskController) && StringUtils.isNotEmpty(rootDiskController)) {
            vm.setDetail(VmDetailConstants.ROOT_DISK_CONTROLLER, rootDiskController);
            _vmDao.saveDetails(vm);
            if (logger.isDebugEnabled()) {
                logger.debug("Persisted device bus information rootDiskController={} for vm: {}", rootDiskController, vm);
            }
        }
    }

    @Override
    public String getConfigComponentName() {
        return UserVmManager.class.getSimpleName();
    }

    @Override
    public ConfigKey<?>[] getConfigKeys() {
        return new ConfigKey<?>[] {EnableDynamicallyScaleVm, AllowDiskOfferingChangeDuringScaleVm, AllowUserExpungeRecoverVm, VmIpFetchWaitInterval, VmIpFetchTrialMax,
                VmIpFetchThreadPoolMax, VmIpFetchTaskWorkers, AllowDeployVmIfGivenHostFails, EnableAdditionalVmConfig, DisplayVMOVFProperties,
                KvmAdditionalConfigAllowList, XenServerAdditionalConfigAllowList, VmwareAdditionalConfigAllowList, DestroyRootVolumeOnVmDestruction,
                EnforceStrictResourceLimitHostTagCheck, StrictHostTags, AllowUserForceStopVm, EnableVmNetwokFilterAllowAllTraffic, VmDistinctHostNameScope,
                VmwareAdditionalDetailsFromOvaEnabled, VmwareAllowedAdditionalDetailsFromOva, AllowDifferentHostTagsOfferingsForVmScale,
                FlattenInterval, FlattenProgressInterval, FlattenWorkers, FlattenSharedMountPointBandwidth, AutoMigrateVmOnLiveScaleInsufficientCapacity, EnforceResourceLimitOnValidationVm};
    }

    @Override
    public String getVmUserData(long vmId) {
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("Unable to find virtual machine with id " + vmId);
        }

        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, vm);
        return vm.getUserData();
    }

    @Override
    public boolean isDisplayResourceEnabled(Long vmId) {
        UserVm vm = _vmDao.findById(vmId);
        if (vm != null) {
            return vm.isDisplayVm();
        }

        return true;
    }

    private boolean checkStatusOfVolumeSnapshots(VirtualMachine vm, Volume.Type type) {
        long vmId = vm.getId();
        List<VolumeVO> listVolumes = null;
        if (type == Volume.Type.ROOT) {
            listVolumes = _volsDao.findByInstanceAndType(vmId, type);
        } else if (type == Volume.Type.DATADISK) {
            listVolumes = _volsDao.findByInstanceAndType(vmId, type);
        } else {
            listVolumes = _volsDao.findByInstance(vmId);
        }
        logger.debug("Found {} no. of volumes of type {} for vm with VM ID {}", listVolumes.size(), type, vm);
        for (VolumeVO volume : listVolumes) {
            long volumeId = volume.getId();
            logger.debug("Checking status of snapshots for Volume: {}", volume);
            List<SnapshotVO> ongoingSnapshots = _snapshotDao.listByStatus(volumeId, Snapshot.State.Creating, Snapshot.State.CreatedOnPrimary, Snapshot.State.BackingUp);
            int ongoingSnapshotsCount = ongoingSnapshots.size();
            logger.debug("The count of ongoing Snapshots for VM {} and disk type {} is {}", vm, type, ongoingSnapshotsCount);
            if (ongoingSnapshotsCount > 0) {
                logger.debug("Found "+ongoingSnapshotsCount+" no. of snapshots, on volume of type "+type+", which snapshots are not yet backed up");
                return true;
            }
        }
        return false;
    }

    private void checkForSharedVolumes(long vmId, List<VolumeVO> volumes) {
        for (VolumeVO volume : volumes) {
            DiskOffering offering = _diskOfferingDao.findById(volume.getDiskOfferingId());
            if (volume.getVolumeType() == Volume.Type.DATADISK && offering.getShareable()) {
                volume.setPath("");
                _volsDao.update(volume.getId(), volume);
            }
        }
    }

    private void checkForUnattachedVolumes(long vmId, List<VolumeVO> volumes) {

        StringBuilder sb = new StringBuilder();

        for (VolumeVO volume : volumes) {
            if (volume.getInstanceId() == null || vmId != volume.getInstanceId() || volume.getVolumeType() != Volume.Type.DATADISK) {
                sb.append(volume + "; ");
            }
        }

        if (!StringUtils.isEmpty(sb.toString())) {
            throw new InvalidParameterValueException("The following supplied volumes are not DATADISK attached to the VM: " + sb);
        }
    }

    private void validateVolumes(List<VolumeVO> volumes) {

        for (VolumeVO volume : volumes) {
            if (!(volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK)) {
                throw new InvalidParameterValueException("Please specify volume of type " + Volume.Type.DATADISK + " or " + Volume.Type.ROOT);
            }
            if (volume.isDeleteProtection()) {
                throw new InvalidParameterValueException(String.format(
                        "Volume [id = %s, name = %s] has delete protection enabled and cannot be deleted",
                        volume.getUuid(), volume.getName()));
            }
        }
    }

    private void detachVolumesFromVm(UserVm vm, List<VolumeVO> volumes) {

        for (VolumeVO volume : volumes) {
            // Create new context and inject correct event resource type, id and details,
            // otherwise VOLUME.DETACH event will be associated with VirtualMachine and contain VM id and other information.
            CallContext volumeContext = CallContext.register(CallContext.current(), ApiCommandResourceType.Volume);
            volumeContext.setEventDetails("Volume Type: " + volume.getVolumeType() + " Volume ID: " + volume.getUuid() + " Instance ID: " + vm.getUuid());
            volumeContext.setEventResourceType(ApiCommandResourceType.Volume);
            volumeContext.setEventResourceId(volume.getId());

            Volume detachResult = null;
            try {
                detachResult = detachVolumeForVmRemoval(vm, volume);
            } finally {
                // Remove volumeContext and pop vmContext back
                CallContext.unregister();
            }

            if (detachResult == null) {
                logger.error("DestroyVM remove volume - failed to detach and delete volume {} from instance {}", volume, vm);
            }
        }
    }

    private void deleteVolumesFromVm(UserVmVO vm, List<VolumeVO> volumes, boolean expunge) {

        for (VolumeVO volume : volumes) {
            destroyVolumeInContext(vm, expunge, volume);
        }
    }

    private Volume detachVolumeForVmRemoval(UserVm vm, VolumeVO volume) {
        if (ablestackBackupVmRemovalGuard.supports(vm.getId())) {
            return _volumeService.detachVolumeForAblestackVmRemoval(vm.getId(), volume.getId());
        }
        return _volumeService.detachVolumeViaDestroyVM(volume.getInstanceId(), volume.getId());
    }

    private void destroyVolumeInContext(UserVmVO vm, boolean expunge, VolumeVO volume) {
        // Create new context and inject correct event resource type, id and details,
        // otherwise VOLUME.DESTROY event will be associated with VirtualMachine and contain VM id and other information.
        CallContext volumeContext = CallContext.register(CallContext.current(), ApiCommandResourceType.Volume);
        volumeContext.setEventDetails("Volume Type: " + volume.getVolumeType() + " Volume ID: " + volume.getUuid() + " Instance ID: " + vm.getUuid());
        volumeContext.setEventResourceType(ApiCommandResourceType.Volume);
        volumeContext.setEventResourceId(volume.getId());
        try {
            Volume result = _volumeService.destroyVolume(volume.getId(), CallContext.current().getCallingAccount(), expunge, false,
                    (VALIDATION_VM.equals(vm.getUserVmType()) && EnforceResourceLimitOnValidationVm.valueIn(volume.getAccountId())));

            if (result == null) {
                logger.error("DestroyVM remove volume - failed to delete volume {} from instance {}", volume, vm);
            }
        } finally {
            // Remove volumeContext and pop vmContext back
            CallContext.unregister();
        }
    }

    private String getInternalName(long accountId, long vmId) {
        String instanceSuffix = _configDao.getValue(Config.InstanceName.key());
        if (instanceSuffix == null) {
            instanceSuffix = "DEFAULT";
        }
        return VirtualMachineName.getVmName(vmId, accountId, instanceSuffix);
    }

    @Override
    public UserVm importVM(final DataCenter zone, final Host host, final VirtualMachineTemplate template, final String instanceNameInternal, final String displayName,
                           final Account owner, final String userData, final Account caller, final Boolean isDisplayVm, final String keyboard,
                           final long accountId, final long userId, final ServiceOffering serviceOffering, final String sshPublicKeys, final Long guestOsId,
                           final String hostName, final HypervisorType hypervisorType, final Map<String, String> customParameters,
                           final VirtualMachine.PowerState powerState, final LinkedHashMap<String, List<NicProfile>> networkNicMap) throws InsufficientCapacityException {
        return Transaction.execute((TransactionCallbackWithException<UserVm, InsufficientCapacityException>) status -> {
            if (zone == null) {
                throw new InvalidParameterValueException("Unable to import virtual machine with invalid zone");
            }
            if (host == null && hypervisorType == HypervisorType.VMware) {
                throw new InvalidParameterValueException("Unable to import virtual machine with invalid host");
            }

            final long id = _vmDao.getNextInSequence(Long.class, "id");
            String instanceName = StringUtils.isBlank(instanceNameInternal) ?
                    getInternalName(owner.getAccountId(), id) :
                    instanceNameInternal;

            if (hostName != null) {
                // Check is hostName is RFC compliant
                checkNameForRFCCompliance(hostName);
            }

            final String uuidName = _uuidMgr.generateUuid(UserVm.class, null);
            final Host lastHost = powerState != VirtualMachine.PowerState.PowerOn ? host : null;
            final boolean dynamicScalingEnabled = checkIfDynamicScalingCanBeEnabled(null, serviceOffering, template, zone.getId());
            return commitUserVm(true, zone, host, lastHost, template, hostName, displayName, owner,
                    null, null, userData, null, null, isDisplayVm, keyboard,
                    accountId, userId, serviceOffering, template.getFormat().equals(ImageFormat.ISO), guestOsId, sshPublicKeys, networkNicMap,
                    id, instanceName, uuidName, hypervisorType, customParameters,
                    null, null, null, powerState, dynamicScalingEnabled, null, serviceOffering.getDiskOfferingId(), null, null, null, null, null);
        });
    }

    @Override
    public Pair<Boolean, String> unmanageUserVM(Long vmId, Long paramHostId) {
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null || vm.getRemoved() != null) {
            throw new InvalidParameterValueException("Unable to find a VM with ID = " + vmId);
        }

        vm = _vmDao.acquireInLockTable(vm.getId());

        try {
            if (vm.getState() != State.Running && vm.getState() != State.Stopped) {
                String errorMsg = "Instance: " + vm.getName() + " is not running or stopped, cannot be unmanaged";
                logger.debug(errorMsg);
                throw new CloudRuntimeException(errorMsg);
            }

            if (!UnmanagedVMsManager.isSupported(vm.getHypervisorType())) {
                throw new UnsupportedServiceException("Unmanaging a VM is currently not supported on hypervisor " +
                        vm.getHypervisorType().toString());
            }

            List<VolumeVO> volumes = _volsDao.findByInstance(vm.getId());
            checkUnmanagingVMOngoingVolumeSnapshots(vm);
            checkUnmanagingVMVolumes(vm, volumes);

            Pair<Boolean, String> result = _itMgr.unmanage(vm.getUuid(), paramHostId);
            if (result.first()) {
                cleanupUnmanageVMResources(vm);
                unmanageVMFromDB(vm.getId());
                publishUnmanageVMUsageEvents(vm, volumes);
            } else {
                throw new CloudRuntimeException("Error while unmanaging VM: " + vm.getUuid());
            }
            return result;
        } catch (Exception e) {
            logger.error("Could not unmanage VM {}", vm, e);
            throw new CloudRuntimeException(e);
        } finally {
            _vmDao.releaseFromLockTable(vm.getId());
        }
    }

    private void updateDetailsWithRootDiskAttributes(Map<String, String> details, VmDiskInfo rootVmDiskInfo) {
        details.put(VmDetailConstants.ROOT_DISK_SIZE, rootVmDiskInfo.getSize().toString());
        if (rootVmDiskInfo.getMinIops() != null) {
            details.put(MIN_IOPS, rootVmDiskInfo.getMinIops().toString());
        }
        if (rootVmDiskInfo.getMaxIops() != null) {
            details.put(MAX_IOPS, rootVmDiskInfo.getMaxIops().toString());
        }
    }

    private void checkRootDiskSizeAgainstBackup(Long instanceVolumeSize,DiskOffering rootDiskOffering, Long backupVolumeSize) {
        long instanceRootDiskSize = rootDiskOffering.isCustomized() ? instanceVolumeSize : rootDiskOffering.getDiskSize() / GiB_TO_BYTES;
        if (instanceRootDiskSize < backupVolumeSize) {
            throw new InvalidParameterValueException(
                    String.format("Instance volume root disk size %d[GiB] cannot be less than the backed-up volume size %d[GiB].",
                            instanceVolumeSize, backupVolumeSize));
        }
    }

    void validateAblestackInstanceDiskSizes(Backup backup, VmDiskInfo backupRoot, Long rootSize,
            DiskOffering rootOffering, List<VmDiskInfo> dataDisks) {
        BackupProvider provider = backupManager.getBackupProviderForOffering(backup.getBackupOfferingId());
        if (provider == null || !(BackupProviderNameUtils.isNasFamily(provider.getName())
                || BackupProviderNameUtils.isVeeamFamily(provider.getName())
                || BackupProviderNameUtils.isCommvaultFamily(provider.getName())
                || BackupProviderNameUtils.isNetBackupFamily(provider.getName()))) {
            return;
        }
        final long effectiveRootSize = rootOffering != null && !rootOffering.isCustomized() && !rootOffering.isComputeOnly()
                ? rootOffering.getDiskSize() / GiB_TO_BYTES : rootSize;
        checkEqualRestoreDiskSize("root", effectiveRootSize, backupRoot.getSize());
        final List<VmDiskInfo> backupDataDisks = backupManager.getDataDiskInfoListFromBackup(backup);
        if (dataDisks.size() != backupDataDisks.size()) {
            throw new InvalidParameterValueException("The number of data disks must match the backup.");
        }
        for (int index = 0; index < dataDisks.size(); index++) {
            final VmDiskInfo disk = dataDisks.get(index);
            final long effectiveSize = disk.getDiskOffering().isCustomized()
                    ? disk.getSize() : disk.getDiskOffering().getDiskSize() / GiB_TO_BYTES;
            checkEqualRestoreDiskSize("data " + (index + 1), effectiveSize, backupDataDisks.get(index).getSize());
        }
    }

    private void checkEqualRestoreDiskSize(String disk, long requestedSize, long backupSize) {
        if (requestedSize != backupSize) {
            throw new InvalidParameterValueException(String.format(
                    "Creating an Instance from an ABLESTACK backup currently requires the same disk capacity as the backup. "
                            + "The %s disk must be %d GiB; requested %d GiB. Disk resizing during restore is not supported.",
                    disk, backupSize, requestedSize));
        }
    }

    @Override
    public UserVm allocateVMFromBackup(CreateVMFromBackupCmd cmd) throws InsufficientCapacityException, ResourceAllocationException, ResourceUnavailableException {
        BackupVO backup = backupDao.findById(cmd.getBackupId());
        if (backup == null) {
            throw new InvalidParameterValueException("Backup " + cmd.getBackupId() + " does not exist");
        }
        backupManager.validateBackupForZone(backup.getZoneId());

        if (!backupManager.canCreateInstanceFromBackup(cmd.getBackupId())) {
            throw new CloudRuntimeException("Create instance from backup is not supported for this provider.");
        }

        DataCenter targetZone = _dcDao.findById(cmd.getZoneId());
        if (targetZone == null) {
            throw new InvalidParameterValueException("Unable to find zone by id=" + cmd.getZoneId());
        }

        if (cmd.getZoneId() != backup.getZoneId() &&
            !backupManager.canCreateInstanceFromBackupAcrossZones(cmd.getBackupId())) {
            throw new CloudRuntimeException("Create Instance from Backup on another Zone is not supported by this provider or the Backup Repository.");
        }

        backupDao.loadDetails(backup);
        verifyDetails(cmd.getDetails());

        UserVmVO backupVm = _vmDao.findByIdIncludingRemoved(backup.getVmId());
        HypervisorType hypervisorType = backupVm.getHypervisorType();

        Long serviceOfferingId = cmd.getServiceOfferingId();
        ServiceOffering serviceOffering;
        if (serviceOfferingId != null) {
            serviceOffering = serviceOfferingDao.findById(serviceOfferingId);
            if (serviceOffering == null) {
                throw new InvalidParameterValueException("Unable to find service offering: " + serviceOffering.getId());
            }
        } else {
            String serviceOfferingUuid = backup.getDetail(ApiConstants.SERVICE_OFFERING_ID);
            if (serviceOfferingUuid == null) {
                throw new CloudRuntimeException("Backup doesn't contain a Service Offering UUID. Please specify a valid Service Offering while creating the Instance");
            }
            serviceOffering = serviceOfferingDao.findByUuid(serviceOfferingUuid);
            if (serviceOffering == null) {
                throw new CloudRuntimeException("Unable to find Service Offering with the UUID stored in the Backup. Please specify a valid Service Offering while creating the Instance");
            }
        }
        verifyServiceOffering(cmd, serviceOffering);

        VirtualMachineTemplate template;
        if (cmd.getTemplateId() != null) {
            Long templateId = cmd.getTemplateId();
            template = _templateDao.findById(templateId);
            if (template == null) {
                throw new InvalidParameterValueException("Unable to use template " + templateId);
            }
        } else {
            String templateUuid = backup.getDetail(ApiConstants.TEMPLATE_ID);
            if (templateUuid == null) {
                throw new CloudRuntimeException("Backup doesn't contain a Template UUID. Please specify a valid Template/ISO while creating the Instance");
            }
            template = _templateDao.findByUuid(templateUuid);
            if (template == null) {
                throw new CloudRuntimeException("Unable to find Template with the UUID stored in the Backup. Please specify a valid Template/ISO while creating the Instance");
            }
        }
        verifyTemplate(cmd, template, serviceOffering.getId());

        Long size = cmd.getSize();

        Long diskOfferingId = cmd.getDiskOfferingId();
        boolean isIso = template.getFormat().equals(ImageFormat.ISO);
        DiskOffering selectedRootOffering = null;
        if (diskOfferingId != null) {
            if (!isIso) {
                throw new InvalidParameterValueException(ApiConstants.DISK_OFFERING_ID + " parameter is supported for creating instance from backup only for ISO. For creating VMs with templates, please use the parameter " + ApiConstants.DATADISKS_DETAILS);
            }
            DiskOffering diskOffering = _diskOfferingDao.findById(diskOfferingId);
            if (diskOffering == null) {
                throw new InvalidParameterValueException("Unable to find disk offering " + diskOfferingId);
            }
            if (diskOffering.isComputeOnly()) {
                throw new InvalidParameterValueException(String.format("The disk offering %s provided is directly mapped to a service offering, please provide an individual disk offering", diskOffering));
            }
            selectedRootOffering = diskOffering;
        }

        Long overrideDiskOfferingId = cmd.getOverrideDiskOfferingId();

        VmDiskInfo rootVmDiskInfoFromBackup = backupManager.getRootDiskInfoFromBackup(backup);
        Map<String, String> backupRootDiskDetails = new HashMap<>();
        updateDetailsWithRootDiskAttributes(backupRootDiskDetails, rootVmDiskInfoFromBackup);
        String vmSettingsFromBackup = backup.getDetail(ApiConstants.VM_SETTINGS);
        cmd.setBackupRootDiskDetails(backupRootDiskDetails);

        if (isIso) {
            if (diskOfferingId == null) {
                diskOfferingId = rootVmDiskInfoFromBackup.getDiskOffering().getId();
                size = rootVmDiskInfoFromBackup.getSize();
                selectedRootOffering = rootVmDiskInfoFromBackup.getDiskOffering();
            } else {
                if (size == null && selectedRootOffering.isCustomized()) {
                    size = rootVmDiskInfoFromBackup.getSize();
                }
                checkRootDiskSizeAgainstBackup(size, selectedRootOffering, rootVmDiskInfoFromBackup.getSize());
            }
        } else {
            if (overrideDiskOfferingId == null) {
                overrideDiskOfferingId = serviceOffering.getDiskOfferingId();
                selectedRootOffering = overrideDiskOfferingId == null ? null : _diskOfferingDao.findById(overrideDiskOfferingId);
            } else {
                DiskOffering overrideDiskOffering = _diskOfferingDao.findById(overrideDiskOfferingId);
                selectedRootOffering = overrideDiskOffering;
                if (!overrideDiskOffering.isComputeOnly()) {
                    String diskSizeFromDetails = cmd.getDetails().get(VmDetailConstants.ROOT_DISK_SIZE);
                    Long rootDiskSize = diskSizeFromDetails == null ? null : Long.parseLong(diskSizeFromDetails);
                    checkRootDiskSizeAgainstBackup(rootDiskSize, overrideDiskOffering, rootVmDiskInfoFromBackup.getSize());
                }
            }
        }

        List<VmDiskInfo> dataDiskInfoList = cmd.getDataDiskInfoList();
        if (dataDiskInfoList != null) {
            backupManager.checkVmDisksSizeAgainstBackup(dataDiskInfoList, backup);
        } else {
            dataDiskInfoList = backupManager.getDataDiskInfoListFromBackup(backup);
        }
        final String requestedRootSize = cmd.getDetails().get(VmDetailConstants.ROOT_DISK_SIZE);
        final Long selectedRootSize = isIso ? size : requestedRootSize == null
                ? rootVmDiskInfoFromBackup.getSize() : Long.valueOf(requestedRootSize);
        validateAblestackInstanceDiskSizes(backup, rootVmDiskInfoFromBackup, selectedRootSize, selectedRootOffering, dataDiskInfoList);

        List<Long> networkIds = cmd.getNetworkIds();
        Account owner = _accountService.getActiveAccountById(cmd.getEntityOwnerId());
        LinkedHashMap<Integer, Long> userVmNetworkMap = getVmOvfNetworkMapping(targetZone, owner, template, cmd.getVmNetworkMap());
        if (MapUtils.isNotEmpty(userVmNetworkMap)) {
            networkIds = new ArrayList<>(userVmNetworkMap.values());
        }

        Map<Long, IpAddresses> ipToNetworkMap = cmd.getIpToNetworkMap();
        if (networkIds == null && ipToNetworkMap == null) {
            networkIds = new ArrayList<Long>();
            ipToNetworkMap = backupManager.getIpToNetworkMapFromBackup(backup, cmd.getPreserveIp(), networkIds);
        }

        UserVm vm = createVirtualMachine(cmd, targetZone, owner, serviceOffering, template, hypervisorType, diskOfferingId, size, overrideDiskOfferingId, dataDiskInfoList,
                networkIds, ipToNetworkMap, null, null);

        final Map<String, String> requestedDetails = cmd.getDetails();
        if (vm != null && (vmSettingsFromBackup != null || requestedDetails.containsKey(VmDetailConstants.IOTHREADS)
                || requestedDetails.containsKey(VmDetailConstants.NIC_PACKED_VIRTQUEUES_ENABLED)
                || requestedDetails.containsKey(ApiConstants.BootType.BIOS.toString()))) {
            UserVmVO vmVO = _vmDao.findById(vm.getId());
            Map<String, String> details = vmInstanceDetailsDao.listDetailsKeyPairs(vm.getId());
            // KVM enables IO threads by key presence. Normalize false only in the backup creation path.
            if ("false".equalsIgnoreCase(requestedDetails.get(VmDetailConstants.IOTHREADS))) {
                details.remove(VmDetailConstants.IOTHREADS);
            }
            if (requestedDetails.containsKey(ApiConstants.BootType.BIOS.toString())) {
                details.remove(ApiConstants.BootType.UEFI.toString());
            }
            if (vmSettingsFromBackup != null) {
                Type type = new TypeToken<Map<String, String>>(){}.getType();
                Map<String, String> vmDetailsFromBackup = new Gson().fromJson(vmSettingsFromBackup, type);
                for (Entry<String, String> entry : vmDetailsFromBackup.entrySet()) {
                    if (requestedDetails.containsKey(entry.getKey())
                            || (ApiConstants.BootType.UEFI.toString().equals(entry.getKey())
                                    && requestedDetails.containsKey(ApiConstants.BootType.BIOS.toString()))) {
                        continue;
                    }
                    details.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }
            vmVO.setDetails(details);
            _vmDao.saveDetails(vmVO);
        }

        PciTopologyDetails.inheritBackupProfile(vm, cmd.getBackupId(), backupDao, vmInstanceDetailsDao);
        if (vm != null && vm.getHypervisorType() == HypervisorType.KVM) {
            vmInstanceDetailsDao.addDetail(vm.getId(), VmDetailConstants.BACKUP_RESTORE_MACHINE_TYPE_CHECK, "true", false);
        }
        return vm;
    }

    protected void validateRestoreStartMachineType(long vmId, Long requestedHostId) {
        if (requestedHostId == null) { return; }
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null || vm.getHypervisorType() != HypervisorType.KVM) { return; }
        _vmDao.loadDetails(vm);
        String machine = vm.getDetail(VmDetailConstants.KVM_GUEST_OS_MACHINE_TYPE);
        if (StringUtils.isBlank(machine)) { return; }
        Answer answer = _agentMgr.easySend(requestedHostId, new com.cloud.agent.api.CheckVmMachineTypeCommand(machine, null));
        if (answer == null || !answer.getResult()) {
            throw new CloudRuntimeException("KVM_MACHINE_TYPE_UNSUPPORTED: Requested start host cannot provide inherited machine type "
                    + machine + ": " + (answer == null ? "capability verification unavailable" : answer.getDetails()));
        }
    }

    @Override
    public UserVm restoreVMFromBackup(CreateVMFromBackupCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        long vmId = cmd.getEntityId();
        UserVm vm;
        Map<Long, DiskOffering> diskOfferingMap = cmd.getDataDiskTemplateToDiskOfferingMap();
        Map<VirtualMachineProfile.Param, Object> additonalParams = new HashMap<>();
        additonalParams.put(VirtualMachineProfile.Param.ReturnAfterVolumePrepare, true);
        final Long podId = cmd instanceof CreateVMFromBackupCmdByAdmin ? ((CreateVMFromBackupCmdByAdmin)cmd).getPodId() : null;
        final Long clusterId = cmd instanceof CreateVMFromBackupCmdByAdmin ? ((CreateVMFromBackupCmdByAdmin)cmd).getClusterId() : null;
        final BackupManager.RestoreVmStartOptions startOptions = podId != null || clusterId != null || cmd.getHostId() != null
                || cmd.getDeploymentPlanner() != null || cmd.getBootIntoSetup() != null
                ? new BackupManager.RestoreVmStartOptions(podId, clusterId, cmd.getHostId(), cmd.getDeploymentPlanner(), cmd.getBootIntoSetup()) : null;

        try {
            ablestackRestoreInstanceCleanup.prepare(cmd.getBackupId(), vmId);
            // The requested host is used at final startup; reject an incompatible choice before preparing or copying volumes.
            if (cmd.getStartVm()) { validateRestoreStartMachineType(vmId, cmd.getHostId()); }
            Pair<UserVmVO, Map<VirtualMachineProfile.Param, Object>> vmParamPair = null;
            // Preserve provider-specific restore host selection; placement choices apply at final startup.
            vmParamPair = startVirtualMachine(vmId, null, null, null, additonalParams, null);
            vm = vmParamPair.first();

            Long isoId = vm.getIsoId();
            if (isoId != null) {
                UserVmVO vmVO = _vmDao.findById(vmId);
                vmVO.setIsoId(null);
                _vmDao.update(vm.getId(), vmVO);
            }

            Account owner = _accountService.getActiveAccountById(cmd.getEntityOwnerId());
            UserVmVO userVm = _vmDao.findById(vmId);
            List<String> sshKeyPairNames = cmd.getSSHKeyPairNames();
            if (sshKeyPairNames != null && !sshKeyPairNames.isEmpty()) {
                vm = resetVMSSHKeyInternal(userVm, owner, sshKeyPairNames);
            }

            BackupManager.RestoreRequestStatus restoreStatus = startOptions == null
                    ? backupManager.requestRestoreBackupToVM(cmd.getBackupId(), vmId, cmd.getQuickRestore(), cmd.getStartVm())
                    : backupManager.requestRestoreBackupToVM(cmd.getBackupId(), vmId, cmd.getQuickRestore(), cmd.getStartVm(), startOptions);
            if (BackupManager.RestoreRequestStatus.ACCEPTED.equals(restoreStatus)) {
                return _vmDao.findById(vmId);
            }

        } catch (CloudRuntimeException | ResourceUnavailableException | ResourceAllocationException | InsufficientCapacityException  e) {
            UserVmVO vmVO = _vmDao.findById(vmId);
            try {
                if (!ablestackRestoreInstanceCleanup.cleanup(cmd.getBackupId(), vmId)) {
                    expunge(vmVO);
                }
            } catch (Exception cleanupException) {
                logger.debug("Failed to cleanup Instance {} after create Instance from backup failed", vmId, cleanupException);
            }
            throw e;
        }

        ablestackRestoreInstanceCleanup.complete(cmd.getBackupId(), vmId);
        if (cmd.getStartVm() && !cmd.getQuickRestore()) {
            additonalParams.remove(VirtualMachineProfile.Param.ReturnAfterVolumePrepare);
            if (cmd.getBootIntoSetup() != null) {
                additonalParams.put(VirtualMachineProfile.Param.BootIntoSetup, cmd.getBootIntoSetup());
            }
            vm = startVirtualMachine(vmId, podId, clusterId, cmd.getHostId(), diskOfferingMap, additonalParams, cmd.getDeploymentPlanner());
        }
        return vm;
    }

    /*
        Generate usage events related to unmanaging a VM
     */
    void publishUnmanageVMUsageEvents(UserVmVO vm, List<VolumeVO> volumes) {
        postProcessingUnmanageVMVolumes(volumes, vm);
        postProcessingUnmanageVM(vm);
    }

    /*
        Cleanup the VM from resources and groups
     */
    void cleanupUnmanageVMResources(UserVmVO vm) {
        cleanupVmResources(vm);
        removeVMFromAffinityGroups(vm.getId());
    }

    void unmanageVMFromDB(long vmId) {
        VMInstanceVO vm = _vmInstanceDao.findById(vmId);
        vmInstanceDetailsDao.removeDetails(vmId);
        vm.setState(State.Expunging);
        vm.setRemoved(new Date());
        _vmInstanceDao.update(vm.getId(), vm);
    }

    /*
        Remove VM from affinity groups after unmanaging
     */
    private void removeVMFromAffinityGroups(long vmId) {
        List<AffinityGroupVMMapVO> affinityGroups = _affinityGroupVMMapDao.listByInstanceId(vmId);
        if (affinityGroups.size() > 0) {
            logger.debug("Cleaning up VM from affinity groups after unmanaging");
            for (AffinityGroupVMMapVO map : affinityGroups) {
                _affinityGroupVMMapDao.expunge(map.getId());
            }
        }
    }

    /*
        Decrement VM resources and generate usage events after unmanaging VM
     */
    private void postProcessingUnmanageVM(UserVmVO vm) {
        ServiceOfferingVO offering = serviceOfferingDao.findById(vm.getServiceOfferingId());
        VMTemplateVO template = _templateDao.findByIdIncludingRemoved(vm.getTemplateId());
        // First generate a VM stop event if the VM was not stopped already
        boolean resourceNotDecremented = true;
        if (vm.getState() != State.Stopped) {
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_STOP, vm.getAccountId(), vm.getDataCenterId(),
                    vm.getId(), vm.getHostName(), vm.getServiceOfferingId(), vm.getTemplateId(),
                    vm.getHypervisorType().toString(), VirtualMachine.class.getName(), vm.getUuid(), vm.isDisplayVm());

            resourceCountDecrement(vm.getAccountId(), vm.isDisplayVm(), offering, template, null);
            resourceNotDecremented = false;
        }
        // VM destroy usage event
        UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VM_DESTROY, vm.getAccountId(), vm.getDataCenterId(),
                vm.getId(), vm.getHostName(), vm.getServiceOfferingId(), vm.getTemplateId(),
                vm.getHypervisorType().toString(), VirtualMachine.class.getName(), vm.getUuid(), vm.isDisplayVm());
        if (resourceNotDecremented) {
            resourceCountDecrement(vm.getAccountId(), vm.isDisplayVm(), offering, template, null);
        }
    }

    /*
        Decrement resources for volumes and generate usage event for ROOT volume after unmanaging VM.
        Usage events for DATA disks are published by the transition listener: @see VolumeStateListener#postStateTransitionEvent
     */
    private void postProcessingUnmanageVMVolumes(List<VolumeVO> volumes, UserVmVO vm) {
        for (VolumeVO volume : volumes) {
            if (volume.getVolumeType() == Volume.Type.ROOT) {
                //
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_DELETE, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(),
                        Volume.class.getName(), volume.getUuid(), volume.isDisplayVolume());
            }
            _resourceLimitMgr.decrementVolumeResourceCount(vm.getAccountId(), volume.isDisplayVolume(),
                    volume.getSize(), _diskOfferingDao.findByIdIncludingRemoved(volume.getDiskOfferingId()), null);
        }
    }

    void checkUnmanagingVMOngoingVolumeSnapshots(UserVmVO vm) {
        logger.debug("Checking if there are any ongoing snapshots on the ROOT volumes associated with VM {}", vm);
        if (checkStatusOfVolumeSnapshots(vm, Volume.Type.ROOT)) {
            throw new CloudRuntimeException("There is/are unbacked up snapshot(s) on ROOT volume, vm unmanage is not permitted, please try again later.");
        }
        logger.debug("Found no ongoing snapshots on volume of type ROOT, for the vm {}", vm);
    }

    void checkUnmanagingVMVolumes(UserVmVO vm, List<VolumeVO> volumes) {
        for (VolumeVO volume : volumes) {
            if (volume.getInstanceId() == null || !volume.getInstanceId().equals(vm.getId())) {
                throw new CloudRuntimeException(String.format("Invalid state for volume %s of VM %s: it is not attached to VM", volume, vm));
            } else if (volume.getVolumeType() != Volume.Type.ROOT && volume.getVolumeType() != Volume.Type.DATADISK) {
                throw new CloudRuntimeException(String.format("Invalid type for volume %s: ROOT or DATADISK expected but got %s", volume, volume.getVolumeType()));
            }
        }
    }

    private LinkedHashMap<Integer, Long> getVmOvfNetworkMapping(DataCenter zone, Account owner, VirtualMachineTemplate template, Map<Integer, Long> vmNetworkMapping) throws InsufficientCapacityException, ResourceAllocationException {
        LinkedHashMap<Integer, Long> mapping = new LinkedHashMap<>();
        if (ImageFormat.OVA.equals(template.getFormat())) {
            List<OVFNetworkTO> OVFNetworkTOList =
                    templateDeployAsIsDetailsDao.listNetworkRequirementsByTemplateId(template.getId());
            if (CollectionUtils.isNotEmpty(OVFNetworkTOList)) {
                Network lastMappedNetwork = null;
                for (OVFNetworkTO OVFNetworkTO : OVFNetworkTOList) {
                    Long networkId = vmNetworkMapping.get(OVFNetworkTO.getInstanceID());
                    if (networkId == null && lastMappedNetwork == null) {
                        lastMappedNetwork = getNetworkForOvfNetworkMapping(zone, owner);
                    }
                    if (networkId == null) {
                        networkId = lastMappedNetwork.getId();
                    }
                    mapping.put(OVFNetworkTO.getInstanceID(), networkId);
                }
            }
        }
        return mapping;
    }

    private Network getNetworkForOvfNetworkMapping(DataCenter zone, Account owner) throws InsufficientCapacityException, ResourceAllocationException {
        Network network = null;
        if (zone.isSecurityGroupEnabled() || _networkModel.isSecurityGroupSupportedForZone(zone.getId())) {
            network = _networkModel.getNetworkWithSGWithFreeIPs(owner, zone.getId());
            if (network == null) {
                throw new InvalidParameterValueException("No network with security enabled is found in zone ID: " + zone.getUuid());
            }
        } else {
            network = getDefaultNetwork(zone, owner, true);
            if (network == null) {
                throw new InvalidParameterValueException(String.format("Default network not found for zone ID: %s and account ID: %s", zone.getUuid(), owner.getUuid()));
            }
        }
        return network;
    }

    private void collectVmDiskAndNetworkStatistics(Long vmId, State expectedState) {
        UserVmVO uservm = _vmDao.findById(vmId);
        if (uservm != null) {
            collectVmDiskAndNetworkStatistics(uservm, expectedState);
        } else {
            logger.info("Skip collecting vmId {} disk and network statistics as it is not user vm", vmId);
        }
    }

    private void collectVmDiskAndNetworkStatistics(UserVm vm, State expectedState) {
        if (expectedState == null || expectedState == vm.getState()) {
            collectVmDiskStatistics(vm);
            collectVmNetworkStatistics(vm);
        } else {
            logger.warn(String.format("Skip collecting vm %s disk and network statistics as the expected vm state is %s but actual state is %s", vm, expectedState, vm.getState()));
        }
    }

    @Override
    public Boolean getDestroyRootVolumeOnVmDestruction(Long domainId){
        return DestroyRootVolumeOnVmDestruction.valueIn(domainId);
    }

    private UserVmVO requireVbmcVm(long vmId) {
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("Cannot find virtual machine");
        }
        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, vm);
        return vm;
    }

    private void saveVbmc(VbmcVO endpoint, String status, String error) {
        endpoint.setStatus(status);
        endpoint.setLastError(error);
        endpoint.setLastChecked(new java.util.Date());
        if (!vbmcDao.update(endpoint.getId(), endpoint)) {
            throw new CloudRuntimeException("Unable to persist Virtual BMC state; port must remain reserved");
        }
    }

    private boolean sendVbmc(VbmcVO endpoint, String action, String password) {
        if (endpoint.getHostId() == null || endpoint.getToken() == null) {
            return false;
        }
        try {
            Answer answer = _agentMgr.send(endpoint.getHostId(), new VbmcCommand(action,
                    endpoint.getInstanceName(), Integer.toString(endpoint.getPort()), endpoint.getToken(),
                    endpoint.getAddress(), endpoint.getAllowedCidr(), password));
            return answer != null && answer.getResult();
        } catch (Exception e) {
            // Agent diagnostics may contain sensitive library messages. Return a fixed diagnostic.
            logger.warn("Virtual BMC {} could not be confirmed for allocation {}", action, endpoint.getId());
            return false;
        }
    }

    private void requireVbmcReadyVm(UserVmVO vm) {
        if (vm.getHypervisorType() != HypervisorType.KVM || vm.getState() != State.Running || vm.getHostId() == null) {
            throw new InvalidParameterValueException("Virtual BMC requires a running KVM VM on an assigned host");
        }
        if (vm.isHaEnabled()) {
            throw new InvalidParameterValueException("Disable VM HA before allocating Virtual BMC; external power control conflicts with HA");
        }
        HostVO host = _hostDao.findById(vm.getHostId());
        if (host == null || host.getStatus() != Status.Up || host.getResourceState() != ResourceState.Enabled) {
            throw new InvalidParameterValueException("Virtual BMC requires an enabled, connected host");
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_VBMC_ALLOCATE, eventDescription = "Allocate Virtual BMC", async = true)
    public UserVm allocateVbmcToVM(AllocateVbmcToVMCmd cmd) {
        requireVbmcVm(cmd.getVmId());
        String cidr = cmd.getAllowedCidr();
        if (!com.cloud.utils.net.NetUtils.isValidIp4Cidr(cidr)) {
            throw new InvalidParameterValueException("allowedcidr must be an IPv4 CIDR");
        }
        if (cmd.getPassword() == null || cmd.getPassword().contains("%") || !cmd.getPassword().matches("[!-~]{8,20}")) {
            throw new InvalidParameterValueException("IPMI password must contain 8-20 printable ASCII characters without spaces or percent signs");
        }
        GlobalLock lock = GlobalLock.getInternLock("cloud-vbmc-allocation");
        try {
            if (!lock.lock(30)) {
                throw new CloudRuntimeException("Virtual BMC operation in progress; retry later");
            }
            try {
                UserVmVO vm = requireVbmcVm(cmd.getVmId());
                requireVbmcReadyVm(vm);
                List<VbmcVO> existing = vbmcDao.listByVmId(vm.getId());
                if (!existing.isEmpty()) {
                    VbmcVO endpoint = existing.get(0);
                    if (existing.size() == 1 && "Ready".equals(endpoint.getStatus()) && sendVbmc(endpoint, "check", null)) {
                        saveVbmc(endpoint, "Ready", null);
                        return vm;
                    }
                    throw new InvalidParameterValueException("Virtual BMC is already reserved; check or remove it before allocating again");
                }
                List<VbmcVO> available = vbmcDao.findAblePort();
                if (available.isEmpty()) {
                    throw new InvalidParameterValueException("No Virtual BMC ports are available");
                }
                VbmcVO endpoint = available.get(0);
                endpoint.setVmId(vm.getId());
                endpoint.setHostId(vm.getHostId());
                endpoint.setInstanceName(vm.getInstanceName());
                endpoint.setToken(java.util.UUID.randomUUID().toString());
                endpoint.setAddress("127.0.0.1/32".equals(cidr) ? "127.0.0.1" : _hostDao.findById(vm.getHostId()).getPrivateIpAddress());
                endpoint.setAllowedCidr(cidr);
                saveVbmc(endpoint, "Allocating", null);
                if (!sendVbmc(endpoint, "start", cmd.getPassword())) {
                    saveVbmc(endpoint, "CleanupRequired", "Allocation could not be confirmed; remove to reconcile before retrying");
                    throw new CloudRuntimeException(endpoint.getLastError());
                }
                UserVmVO current = _vmDao.findById(vm.getId());
                if (current.getState() != State.Running || !endpoint.getHostId().equals(current.getHostId()) || current.isHaEnabled()) {
                    sendVbmc(endpoint, "delete", null);
                    saveVbmc(endpoint, "CleanupRequired", "VM changed during allocation; remove to confirm cleanup");
                    throw new CloudRuntimeException(endpoint.getLastError());
                }
                saveVbmc(endpoint, "Ready", null);
                return current;
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_VBMC_REMOVE, eventDescription = "Remove Virtual BMC", async = true)
    public UserVm removeVbmcToVM(RemoveVbmcToVMCmd cmd) {
        UserVmVO vm = requireVbmcVm(cmd.getVmId());
        GlobalLock lock = GlobalLock.getInternLock("cloud-vbmc-allocation");
        try {
            if (!lock.lock(30)) {
                throw new CloudRuntimeException("Virtual BMC operation in progress; retry later");
            }
            try {
                for (VbmcVO endpoint : vbmcDao.listByVmId(vm.getId())) {
                    saveVbmc(endpoint, "Removing", null);
                    if (!sendVbmc(endpoint, "delete", null)) {
                        saveVbmc(endpoint, "CleanupRequired", "Cleanup not confirmed on the original host; port remains reserved");
                        throw new CloudRuntimeException(endpoint.getLastError());
                    }
                    endpoint.setVmId(0);
                    endpoint.setHostId(null);
                    endpoint.setInstanceName(null);
                    endpoint.setToken(null);
                    endpoint.setAddress(null);
                    endpoint.setAllowedCidr(null);
                    saveVbmc(endpoint, "Unallocated", null);
                }
                return vm; // Repeated removal is idempotent.
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    @Override
    public UserVm checkVbmcToVM(org.apache.cloudstack.api.command.user.vm.CheckVbmcToVMCmd cmd) {
        UserVmVO vm = requireVbmcVm(cmd.getVmId());
        GlobalLock lock = GlobalLock.getInternLock("cloud-vbmc-allocation");
        try {
            if (!lock.lock(30)) {
                throw new CloudRuntimeException("Virtual BMC operation in progress; retry later");
            }
            try {
                for (VbmcVO endpoint : vbmcDao.listByVmId(vm.getId())) {
                    boolean onAssignedHost = vm.getState() == State.Running && Objects.equals(vm.getHostId(), endpoint.getHostId());
                    boolean stoppedOnAssignedHost = vm.getState() == State.Stopped && Objects.equals(vm.getLastHostId(), endpoint.getHostId());
                    boolean ready = (onAssignedHost || stoppedOnAssignedHost) && sendVbmc(endpoint, "check", null);
                    saveVbmc(endpoint, ready ? "Ready" : "CleanupRequired",
                            ready ? null : "Endpoint health could not be confirmed; remove and reallocate");
                }
                return vm;
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    private void checkVbmcOperationAllowed(long vmId) {
        if (!vbmcDao.listByVmId(vmId).isEmpty()) {
            throw new InvalidParameterValueException("Remove Virtual BMC before changing VM lifecycle, host, HA or instance name");
        }
    }

    public boolean isVMPartOfAnyCKSCluster(VMInstanceVO vm) {
        return kubernetesServiceHelpers.get(0).findByVmId(vm.getId()) != null;
    }

    private void setVncPasswordForKvmIfAvailable(Map<String, String> customParameters, UserVmVO vm) {
        if (customParameters.containsKey(VmDetailConstants.KVM_VNC_PASSWORD)) {
            vm.setVncPassword(StringUtils.defaultString(customParameters.get(VmDetailConstants.KVM_VNC_PASSWORD)));
        }
    }

    @Override
    public UserVm createVirtualMachineVolume(DeployVMVolumeCmd cmd) throws InsufficientCapacityException, ResourceUnavailableException, ConcurrentOperationException,
    StorageUnavailableException, ResourceAllocationException {
        //Verify that all objects exist before passing them to the service
        Account owner = _accountService.getActiveAccountById(cmd.getEntityOwnerId());

        verifyDetails(cmd.getDetails());

        Long zoneId = cmd.getZoneId();

        DataCenter zone = _entityMgr.findById(DataCenter.class, zoneId);
        if (zone == null) {
            throw new InvalidParameterValueException("Unable to find zone by id=" + zoneId);
        }

        Long serviceOfferingId = cmd.getServiceOfferingId();
        Long overrideDiskOfferingId = cmd.getOverrideDiskOfferingId();

        ServiceOffering serviceOffering = _entityMgr.findById(ServiceOffering.class, serviceOfferingId);
        if (serviceOffering == null) {
            throw new InvalidParameterValueException("Unable to find service offering: " + serviceOfferingId);
        }

        if (ServiceOffering.State.Inactive.equals(serviceOffering.getState())) {
            throw new InvalidParameterValueException(String.format("Service offering is inactive: [%s].", serviceOffering.getUuid()));
        }

        if (serviceOffering.getDiskOfferingStrictness() && overrideDiskOfferingId != null) {
            throw new InvalidParameterValueException(String.format("Cannot override disk offering id %d since provided service offering is strictly mapped to its disk offering", overrideDiskOfferingId));
        }

        if (!serviceOffering.isDynamic()) {
            for (String detail : cmd.getDetails().keySet()) {
                if (detail.equalsIgnoreCase(VmDetailConstants.CPU_NUMBER) || detail.equalsIgnoreCase(VmDetailConstants.CPU_SPEED) || detail.equalsIgnoreCase(VmDetailConstants.MEMORY)) {
                    throw new InvalidParameterValueException("cpuNumber or cpuSpeed or memory should not be specified for static service offering");
                }
            }
        }

        boolean dynamicScalingEnabled = cmd.isDynamicScalingEnabled();

        Long guestOsId = cmd.getGuestOsId();
        if (guestOsId != null && _guestOSDao.findById(guestOsId) == null) {
            throw new InvalidParameterValueException("The requested guest OS type is no longer available");
        }
        VMTemplateVO template = createDefaultDummyVmImportTemplates();


        // Make sure a valid template ID was specified
        Volume volume = _entityMgr.findById(Volume.class, cmd.getVolumeId());
        if (volume == null) {
            throw new InvalidParameterValueException("Unable to use volume ");
        }

        Long diskOfferingId = cmd.getDiskOfferingId();
        DiskOffering diskOffering = null;
        if (diskOfferingId != null) {
            diskOffering = _entityMgr.findById(DiskOffering.class, diskOfferingId);
            if (diskOffering == null) {
                throw new InvalidParameterValueException("Unable to find disk offering " + diskOfferingId);
            }
            if (diskOffering.isComputeOnly()) {
                throw new InvalidParameterValueException(String.format("The disk offering id %d provided is directly mapped to a service offering, please provide an individual disk offering", diskOfferingId));
            }
        }

        if (!zone.isLocalStorageEnabled()) {
            DiskOffering diskOfferingMappedInServiceOffering = _entityMgr.findById(DiskOffering.class, serviceOffering.getDiskOfferingId());
            if (diskOfferingMappedInServiceOffering.isUseLocalStorage()) {
                throw new InvalidParameterValueException("Zone is not configured to use local storage but disk offering " + diskOfferingMappedInServiceOffering.getName() + " mapped in service offering uses it");
            }
            if (diskOffering != null && diskOffering.isUseLocalStorage()) {
                throw new InvalidParameterValueException("Zone is not configured to use local storage but disk offering " + diskOffering.getName() + " uses it");
            }
        }

        List<Long> networkIds = cmd.getNetworkIds();

        String userData = cmd.getUserData();
        userData = userDataManager.validateUserData(userData, cmd.getHttpMethod());
        Long userDataId = cmd.getUserdataId();
        String userDataDetails = null;
        if (MapUtils.isNotEmpty(cmd.getUserdataDetails())) {
            userDataDetails = cmd.getUserdataDetails().toString();
        }

        Account caller = CallContext.current().getCallingAccount();
        Long callerId = caller.getId();

        boolean isRootAdmin = _accountService.isRootAdmin(callerId);

        Long hostId = cmd.getHostId();
        getDestinationHost(hostId, isRootAdmin, true, false);

        String ipAddress = cmd.getIpAddress();
        String ip6Address = cmd.getIp6Address();
        String macAddress = cmd.getMacAddress();
        String name = cmd.getName();
        String displayName = cmd.getDisplayName();
        UserVm vm = null;
        IpAddresses addrs = new IpAddresses(ipAddress, ip6Address, macAddress);
        Long size = cmd.getSize();
        String group = cmd.getGroup();
        List<String> sshKeyPairNames = cmd.getSSHKeyPairNames();
        Boolean displayVm = cmd.isDisplayVm();
        String keyboard = cmd.getKeyboard();
        Map<Long, DiskOffering> dataDiskTemplateToDiskOfferingMap = cmd.getDataDiskTemplateToDiskOfferingMap();
        Map<String, String> userVmOVFProperties = cmd.getVmProperties();
        Map<String, String> customParameters = cmd.getDetails();
        Long volumeId = cmd.getVolumeId();
        if (volumeId != null) {
            customParameters.put("volumeId", String.valueOf(volumeId));
        }
        VolumeVO volVO =_volsDao.findById(volumeId);
        volVO.setDeviceId(0L);
        volVO.setTemplateId(template.getId());
        _volsDao.update(volVO.getId(), volVO);

        if (guestOsId != null) {
            CallContext.current().putContextParameter(DeployVMVolumeCmd.class, guestOsId);
        }
        try {
            if (zone.getNetworkType() == NetworkType.Basic) {
                if (networkIds != null) {
                    throw new InvalidParameterValueException("Can't specify network Ids in Basic zone");
                } else {
                    vm = createBasicSecurityGroupVirtualMachine(zone, serviceOffering, template, getSecurityGroupIdList(cmd, zone, template, owner), owner, name, displayName, diskOfferingId,
                            size, null, group, cmd.getHypervisor(), cmd.getHttpMethod(), userData, userDataId, userDataDetails, sshKeyPairNames, cmd.getIpToNetworkMap(), addrs, displayVm, keyboard, cmd.getAffinityGroupIdList(),
                            cmd.getDetails(), cmd.getCustomId(), cmd.getDhcpOptionsMap(),
                            dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, overrideDiskOfferingId, null, null);
                }
            } else {
                if (zone.isSecurityGroupEnabled()) {
                    vm = createAdvancedSecurityGroupVirtualMachine(zone, serviceOffering, template, networkIds, getSecurityGroupIdList(cmd, zone, template, owner), owner, name,
                            displayName, diskOfferingId, size, null, group, cmd.getHypervisor(), cmd.getHttpMethod(), userData, userDataId, userDataDetails, sshKeyPairNames, cmd.getIpToNetworkMap(), addrs, displayVm, keyboard,
                            cmd.getAffinityGroupIdList(), cmd.getDetails(), cmd.getCustomId(), cmd.getDhcpOptionsMap(),
                            dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, overrideDiskOfferingId, null, null, null);

                } else {
                    if (cmd.getSecurityGroupIdList() != null && !cmd.getSecurityGroupIdList().isEmpty()) {
                        throw new InvalidParameterValueException("Can't create vm with security groups; security group feature is not enabled per zone");
                    }
                    vm = createAdvancedVirtualMachine(zone, serviceOffering, template, networkIds, owner, name, displayName, diskOfferingId, size, null, group,
                            cmd.getHypervisor(), cmd.getHttpMethod(), userData, userDataId, userDataDetails, sshKeyPairNames, cmd.getIpToNetworkMap(), addrs, displayVm, keyboard, cmd.getAffinityGroupIdList(), customParameters,
                            cmd.getCustomId(), cmd.getDhcpOptionsMap(), dataDiskTemplateToDiskOfferingMap, userVmOVFProperties, dynamicScalingEnabled, null, overrideDiskOfferingId, null, null);
                }
            }
        } finally {
            if (guestOsId != null) {
                CallContext.current().removeContextParameter(DeployVMVolumeCmd.class);
            }
        }

        // check if this templateId has a child ISO
        List<VMTemplateVO> child_templates = _templateDao.listByParentTemplatetId(template.getId());
        for (VMTemplateVO tmpl : child_templates) {
            if (tmpl.getFormat() == Storage.ImageFormat.ISO) {
                logger.info("MDOV trying to attach disk to the VM " + tmpl.getId() + " vmid=" + vm.getId());
                _tmplService.attachIso(tmpl.getId(), vm.getId(), true);
            }
        }

        // Add extraConfig to user_vm_details table
        String extraConfig = cmd.getExtraConfig();
        if (StringUtils.isNotBlank(extraConfig)) {
            if (EnableAdditionalVmConfig.valueIn(callerId)) {
                logger.info("Adding extra configuration to user vm: " + vm.getUuid());
                addExtraConfig(vm, extraConfig);
            } else {
                throw new InvalidParameterValueException("attempted setting extraconfig but enable.additional.vm.configuration is disabled");
            }
        }

        if (cmd.getCopyImageTags()) {
            VMTemplateVO templateOrIso = _templateDao.findById(template.getId());
            if (templateOrIso != null) {
                final ResourceTag.ResourceObjectType templateType = (templateOrIso.getFormat() == ImageFormat.ISO) ? ResourceTag.ResourceObjectType.ISO : ResourceTag.ResourceObjectType.Template;
                final List<? extends ResourceTag> resourceTags = resourceTagDao.listBy(template.getId(), templateType);
                for (ResourceTag resourceTag : resourceTags) {
                    final ResourceTagVO copyTag = new ResourceTagVO(resourceTag.getKey(), resourceTag.getValue(), resourceTag.getAccountId(), resourceTag.getDomainId(), vm.getId(), ResourceTag.ResourceObjectType.UserVm, resourceTag.getCustomer(), vm.getUuid());
                    resourceTagDao.persist(copyTag);
                }
            }
        }
        return vm;
    }

    private VMTemplateVO createDefaultDummyVmImportTemplates() {
        String templateName = KVM_VM_IMPORT_DEFAULT_TEMPLATE_NAME;
        VMTemplateVO existingTemplate = _templateDao.findByName(templateName);
        if (existingTemplate != null) {
            return existingTemplate;
        }
        VMTemplateVO template = null;
        try {
            template = VMTemplateVO.createSystemRaw(_templateDao.getNextInSequence(Long.class, "id"), templateName, templateName, true,
                    "", true, 64, Account.ACCOUNT_ID_SYSTEM, "",
                    "Glue Image Default Template", false, 1, HypervisorType.KVM);
            template.setState(VirtualMachineTemplate.State.Inactive);
            template.setDynamicallyScalable(true);
            template = _templateDao.persist(template);
            if (template == null) {
                return null;
            }
            _templateDao.remove(template.getId());
        } catch (Exception e) {
            logger.error("Unable to create default dummy template for VM import", e);
        }

        return template;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CREATE, eventDescription = "deploying Vm", async = true)
    public UserVm startVirtualMachineVolume(DeployVMVolumeCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException, ConcurrentOperationException, ResourceAllocationException {

        long vmId = cmd.getEntityId();
        if (!cmd.getStartVm()) {
            return getUserVm(vmId);
        }
        Long podId = null;
        Long clusterId = null;
        Long hostId = cmd.getHostId();
        Map<VirtualMachineProfile.Param, Object> additionalParams =  new HashMap<>();
        Map<Long, DiskOffering> diskOfferingMap = cmd.getDataDiskTemplateToDiskOfferingMap();
        if (cmd instanceof DeployVMVolumeCmdByAdmin) {
            DeployVMVolumeCmdByAdmin adminCmd = (DeployVMVolumeCmdByAdmin)cmd;
            podId = adminCmd.getPodId();
            clusterId = adminCmd.getClusterId();
        }
        VMInstanceDetailVO uefiDetail = vmInstanceDetailsDao.findDetail(cmd.getEntityId(), ApiConstants.BootType.UEFI.toString());
        if (uefiDetail != null) {
            addVmUefiBootOptionsToParams(additionalParams, uefiDetail.getName(), uefiDetail.getValue());
        }
        if (cmd.getBootIntoSetup() != null) {
            additionalParams.put(VirtualMachineProfile.Param.BootIntoSetup, cmd.getBootIntoSetup());
        }
        VMInstanceDetailVO tpmDetail = vmInstanceDetailsDao.findDetail(cmd.getEntityId(), ApiConstants.TPM_VERSION);
        if (tpmDetail != null){
            additionalParams.put(VirtualMachineProfile.Param.TpmVersion, tpmDetail.getValue());
        }

        if (StringUtils.isNotBlank(cmd.getPassword())) {
            additionalParams.put(VirtualMachineProfile.Param.VmPassword, cmd.getPassword());
        }

        UserVm started = startVirtualMachine(vmId, podId, clusterId, hostId, diskOfferingMap, additionalParams, cmd.getDeploymentPlanner());
        recordImportedAllocationStarted(started.getId());
        return started;
    }

    @Override
    public void validateCloneCondition(CloneVMCmd cmd) throws InvalidParameterValueException, ResourceUnavailableException, CloudRuntimeException, ResourceAllocationException {

        UserVm curVm = cmd.getTargetVM();
        validateCloneRequestScope(cmd, curVm);
        if (cloneBatches != null && cloneBatches.preflight(cmd, curVm)) {
            cmd.setEntityId(curVm.getId());cmd.setEntityUuid(curVm.getUuid());return;
        }
        validateCloneAllocation(cmd, curVm);
        validateCloneNames(cmd, curVm.getDataCenterId());
        checkNoActiveBackupForClone(curVm.getId());
        UserVmVO vmStatus = _vmDao.findById(cmd.getId());
        if (vmStatus.getHypervisorType() != HypervisorType.KVM && vmStatus.getHypervisorType() != HypervisorType.Simulator) {
            throw new CloudRuntimeException("The clone operation is only supported on KVM and Simulator!");
        }
        String kvmEnabled = _configDao.getValue("kvm.snapshot.enabled");
        if (cmd.getTargetHostId() == null && (kvmEnabled == null || !kvmEnabled.equalsIgnoreCase("true"))) {
            throw new CloudRuntimeException("Clone VM is not supported, as snapshots are disabled");
        }
        Long accountId = curVm.getAccountId();
        Account vmOwner = _accountDao.findById(accountId);
        if (vmOwner == null) {
            throw new CloudRuntimeException("This VM doesn't have an owner account, please assign one to it");
        }
        List<VolumeVO> volumes = _volsDao.findByInstanceAndType(cmd.getId(), Volume.Type.ROOT);
        if (CollectionUtils.isEmpty(volumes)) {
            throw new CloudRuntimeException("The VM to copy does not have a Volume attached!");
        }

        // verify that the VM doesn't expire
        Map<String, String> details = curVm.getDetails();
        verifyDetails(details);
        long zoneId = curVm.getDataCenterId();
        DataCenter zone = _entityMgr.findById(DataCenter.class, zoneId);
        if (zone == null) {
            throw new InvalidParameterValueException("Unable to find a zone in the current VM by zone id=" + zoneId);
        }
        // service offering check
        long serviceOfferingId = curVm.getServiceOfferingId();
        ServiceOffering serviceOffering = _entityMgr.findById(ServiceOffering.class, serviceOfferingId);
        if (serviceOffering == null) {
            throw new InvalidParameterValueException("Service offering Id for this VM: " + serviceOfferingId + " doesn't exist now");
        }
        if (!serviceOffering.isDynamic() && details != null) {
            for(String detail: details.keySet()) {
                if(detail.equalsIgnoreCase(VmDetailConstants.CPU_NUMBER) || detail.equalsIgnoreCase(VmDetailConstants.CPU_SPEED) || detail.equalsIgnoreCase(VmDetailConstants.MEMORY)) {
                    throw new InvalidParameterValueException("cpuNumber or cpuSpeed or memory should not be specified for static service offering");
                }
            }
        }
        // disk offering check
        VolumeVO rootDisk = volumes.get(0);
        Long diskOfferingID = rootDisk.getDiskOfferingId();
        DiskOfferingVO diskOffering =null;
        if (diskOfferingID != null) {
            diskOffering = _diskOfferingDao.findById(diskOfferingID);
            if (diskOffering == null) {
                throw new CloudRuntimeException("Unable to find disk offering " + diskOfferingID);
            }
        }
        if (!zone.isLocalStorageEnabled()) {
            if (diskOffering != null && diskOffering.isUseLocalStorage()) {
                throw new CloudRuntimeException("Zone is not configured to use local storage but disk offering " + diskOffering.getName() + " uses it");
            }
        }
        // resource limit checks & account check
        AccountVO activeOwner = _accountDao.findById(cmd.getEntityOwnerId());
        List<VolumeVO> totalVolumes = _volsDao.findByInstance(cmd.getId());
        _resourceLimitMgr.checkResourceLimit(activeOwner, ResourceType.volume, totalVolumes.size());
        Long totalSize = 0L;
        for (VolumeVO volumeToCheck : totalVolumes) {
            totalSize += volumeToCheck.getSize();
        }
        cmd.setEntityUuid(curVm.getUuid());
        cmd.setEntityId(curVm.getId());
        _resourceLimitMgr.checkResourceLimit(activeOwner, ResourceType.primary_storage, totalSize);
        if (cloneBatches != null) { cloneBatches.prepare(cmd, curVm); }
    }

    protected void validateCloneNames(CloneVMCmd cmd, long zoneId) {
        Integer count = cmd.getCount();
        if (count == null || count < 1 || count > CloneVMCmd.MAX_CLONE_COUNT) {
            throw new InvalidParameterValueException("count must be an integer from 1 to " + CloneVMCmd.MAX_CLONE_COUNT);
        }
        String name = cmd.getName();
        if (StringUtils.isBlank(name)) {
            throw new InvalidParameterValueException("Clone VM name is required");
        }
        checkNameForRFCCompliance(name);
        // Check the longest generated name before looking up any clone names.
        checkNameForRFCCompliance(name + (count > 1 ? "-" + count : ""));
        for (int index : cmd.getCloneIndices()) {
            String cloneName = name + (count > 1 ? "-" + index : "");
            VMInstanceVO existingVm = _vmInstanceDao.findVMByHostNameInZone(cloneName, zoneId);
            if (existingVm != null && existingVm.getState() != State.Expunging) {
                throw new InvalidParameterValueException("There already exists a VM by the name: " + cloneName + ".");
            }
        }
    }

    protected void validateCloneRequestScope(CloneVMCmd cmd, UserVm source) {
        if (source == null) {
            throw new InvalidParameterValueException("Source VM does not exist");
        }
        if (!List.of("full", "linked").contains(cmd.getType())) {
            throw new InvalidParameterValueException("clonetype must be full or linked");
        }
        if (cmd.getDomainId() != null && !Objects.equals(cmd.getDomainId(), source.getDomainId())) {
            throw new InvalidParameterValueException("Changing the source VM domain is not supported");
        }
        if (cmd.getAccountName() != null) {
            if (cmd.getDomainId() == null) {
                throw new InvalidParameterValueException("account requires the source VM domainid");
            }
            Account requested = _accountService.getActiveAccountByName(cmd.getAccountName(), cmd.getDomainId());
            if (requested == null || requested.getId() != source.getAccountId()
                    || requested.getType() == Account.Type.PROJECT || requested.getState() != Account.State.ENABLED) {
                throw new InvalidParameterValueException("Only the enabled source VM account is supported; changing ownership is not supported");
            }
        }
        if (cmd.getZoneIds() != null && (cmd.getZoneIds().size() != 1
                || !Objects.equals(cmd.getZoneIds().get(0), source.getDataCenterId()))) {
            throw new InvalidParameterValueException("zoneids must contain only the source VM zone; cross-zone cloning is not supported");
        }
        if ("linked".equals(cmd.getType())) {
            List<VolumeVO> volumes = _volsDao.findByInstance(source.getId());
            if (volumes.isEmpty()) {
                throw new InvalidParameterValueException("Linked cloning requires source disks on RBD");
            }
            for (VolumeVO volume : volumes) {
                StoragePoolVO pool = volume.getPoolId() == null ? null : _storagePoolDao.findById(volume.getPoolId());
                if (pool == null || pool.getPoolType() != StoragePoolType.RBD) {
                    throw new InvalidParameterValueException("Linked cloning requires all source disks on RBD; GFS2 supports only full");
                }
            }
        }
    }

    protected void checkNoActiveBackupForClone(long vmId) {
        ablestackBackupOperationGuard.checkClone(vmId);
        List<Backup> backups = backupDao.listByVmId(null, vmId);
        if (CollectionUtils.isEmpty(backups)) {
            return;
        }
        for (Backup backup : backups) {
            if (Backup.Status.BackingUp.equals(backup.getStatus())) {
                throw new CloudRuntimeException(String.format("Unable to clone VM while backup is currently in progress for VM [%s]. Please retry after backup completes.", vmId));
            }
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_CLONE, eventDescription = "VM CLONE", async = true)
    public Optional<UserVm> cloneVirtualMachine(CloneVMCmd cmd) throws ResourceAllocationException, ResourceUnavailableException, InsufficientCapacityException {
        try {
            if (cloneBatches != null && cmd.getBatchId() != null) {
                return cloneBatches.execute(cmd, () -> performTrackedCloneBatch(cmd));
            }
            validateCloneAllocation(cmd, cmd.getTargetVM());
            return performCloneVirtualMachine(cmd);
        } catch (ResourceAllocationException | ResourceUnavailableException | InsufficientCapacityException | RuntimeException e) {
            // The event interceptor records context details, not the thrown exception.
            CallContext context = CallContext.current();
            context.setEventType(EventTypes.EVENT_VM_CLONE);
            context.setEventDescription("cloning VM " + cmd.getId());
            context.setEventResourceId(cmd.getId());
            context.setEventResourceType(ApiCommandResourceType.VirtualMachine);
            context.setEventDetails("Failure: " + getCloneFailureMessage(e));
            throw e;
        }
    }


    @Override
    public org.apache.cloudstack.api.response.VmCloneBatchResponse queryVMCloneBatch(String requestId) {
        return cloneBatches.query(requestId);
    }

    @Override
    public org.apache.cloudstack.api.response.VmCloneBatchResponse cleanupVMCloneBatch(String requestId) {
        return cloneBatches.cleanup(requestId);
    }

    protected Optional<UserVm> performTrackedCloneBatch(CloneVMCmd cmd) throws ResourceAllocationException, ResourceUnavailableException, InsufficientCapacityException {
        UserVmVO source=_vmDao.findById(cmd.getId());
        List<Integer> create=new ArrayList<>();UserVm last=null;
        for(int index:cloneBatches.selected(cmd)) {
            String action=cloneBatches.retryAction(cmd,index);
            if("CREATE".equals(action)){create.add(index);continue;}
            if(!List.of("START","RESUME").contains(action))throw new InvalidParameterValueException("Target is not safe to retry: "+index);
            enterCloneTransfer(last != null);
            cmd.setBatchItemIndex(index);cmd.setName(cloneBatches.data(cmd).items.get(index-1).name);
            try {
                UserVmVO target=cloneBatches.target(cmd,index);
                if("RESUME".equals(action)) {
                    List<VolumeVO> disks=cloneBatches.preparedVolumes(cmd,index);
                    if(disks.size()!=cloneBatches.data(cmd).sourceDisks.size())throw new CloudRuntimeException("Prepared clone disks require reconciliation");
                    if(target==null) {
                        VMInstanceVO conflict=_vmInstanceDao.findVMByHostNameInZone(cmd.getName(),source.getDataCenterId());
                        if(conflict!=null&&conflict.getRemoved()==null)throw new InvalidParameterValueException("A different VM already uses the target name");
                        UserVm created=createCloneVM(cmd,disks.get(0).getId());
                        target=created==null?null:_vmDao.findById(created.getId());
                        if(target==null)throw new CloudRuntimeException("Prepared clone VM could not be created");
                        cloneBatches.vm(cmd,target);
                        if(!isStoppedAllocatedGfsClone(source)) {
                            markFastCloneVmStatus(target.getId(),FAST_CLONE_FLATTEN_PENDING,cloneBatches.data(cmd).operationId);
                            setFastCloneClonePhase(target.getId(),VmDetailConstants.FAST_CLONE_CLONE_PREPARING);
                            vmInstanceDetailsDao.addDetail(target.getId(),FAST_CLONE_SOURCE_VM_ID,String.valueOf(source.getId()),false);
                        }
                        VolumeVO root=_volsDao.findById(disks.get(0).getId());root.setTemplateId(target.getTemplateId());_volsDao.update(root.getId(),root);
                        VMInstanceVO instance=_vmInstanceDao.findById(target.getId());instance.setGuestOSId(source.getGuestOSId());_vmInstanceDao.update(instance.getId(),instance);
                    }
                    cmd.setEntityId(target.getId());cmd.setEntityUuid(target.getUuid());
                    for(VolumeVO disk:disks)if(disk.getVolumeType()!=Volume.Type.ROOT&&disk.getInstanceId()==null) {
                        Volume attached=_volumeService.attachVolumeToVM(target.getId(),disk.getId(),disk.getDeviceId(),false);
                        if(attached==null||!Objects.equals(attached.getInstanceId(),target.getId()))throw new CloudRuntimeException("Prepared DATA attach failed");
                    }
                    if(!isStoppedAllocatedGfsClone(source))setFastCloneClonePhase(target.getId(),VmDetailConstants.FAST_CLONE_CLONE_READY);
                    cloneBatches.created(cmd,target);
                }
                last=target;
                if(cmd.getStartVm()) {
                    cloneBatches.phase(cmd,"STARTING");
                    last=startCreatedClone(cmd, source, target);
                }
                cloneBatches.success(cmd,last);
            } catch(ResourceAllocationException|ResourceUnavailableException|InsufficientCapacityException|RuntimeException e) {cloneBatches.failure(cmd,e);throw e;}
        }
        cmd.setName(cloneBatches.data(cmd).name);cmd.setCloneIndices(create);
        if(create.isEmpty())return Optional.ofNullable(last);
        validateCloneAllocation(cmd,source);
        return performCloneVirtualMachine(cmd);
    }

    /** Disks are already created and attached; deploy rollback must never destroy them on start failure. */
    protected UserVm startCreatedClone(UserVmVO source, UserVm target)
            throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        return startVirtualMachine(target.getId(), source.getPodIdToDeployIn(), null, getFastCloneHostId(source),
                getCloneVmAdditionalParams(source), null, true, false).first();
    }

    private UserVm startCreatedClone(CloneVMCmd cmd, UserVmVO source, UserVm target)
            throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        if (cmd.getTargetHostId() == null) {
            return startCreatedClone(source, target);
        }
        HostVO host = _hostDao.findById(cmd.getTargetHostId());
        if (!isAvailableCloneHost(host, source.getDataCenterId())) {
            throw new InvalidParameterValueException("CLONE_PLACEMENT_HOST_UNAVAILABLE: the clone exists but the requested host is unavailable");
        }
        return startVirtualMachine(target.getId(), host.getPodId(), host.getClusterId(), host.getId(),
                getCloneVmAdditionalParams(source), null, true, false).first();
    }

    protected String getCloneFailureMessage(Throwable failure) {
        return StringUtils.abbreviate(StringUtils.defaultIfBlank(failure.getMessage(), failure.getClass().getSimpleName())
                .replaceAll("[\\r\\n\\t]+", " "), 800);
    }

    private static final class CloneStorageDisk {
        private final VolumeVO source;
        private final StoragePoolVO targetPool;
        private final DiskOfferingVO offering;
        private final Map<String, String> intent;

        private CloneStorageDisk(VolumeVO source, StoragePoolVO targetPool, DiskOfferingVO offering, Map<String, String> intent) {
            this.source = source;
            this.targetPool = targetPool;
            this.offering = offering;
            this.intent = intent;
        }
    }

    private List<CloneStorageDisk> validateCloneStoragePlacement(CloneVMCmd cmd, UserVm vm) {
        Account caller = CallContext.current().getCallingAccount();
        if (!_accountMgr.isRootAdmin(caller.getId())) {
            throw new PermissionDeniedException("Explicit clone host and storage placement requires a root administrator");
        }
        if (vm.getHypervisorType() != HypervisorType.KVM || (vm.getState() != State.Stopped && vm.getState() != State.Running)
                || !"full".equals(cmd.getType())) {
            throw new InvalidParameterValueException("CLONE_PLACEMENT_STATE_UNSUPPORTED: a running or stopped KVM source and Full are required");
        }
        if (cmd.getTargetHostId() == null || cmd.getDiskTargets().isEmpty()) {
            throw new InvalidParameterValueException("CLONE_PLACEMENT_INCOMPLETE: select a host and a pool for every source disk");
        }
        if (cmd.getCount() < 1 || cmd.getCount() > CloneVMCmd.MAX_CLONE_COUNT) {
            throw new InvalidParameterValueException("count must be an integer from 1 to " + CloneVMCmd.MAX_CLONE_COUNT);
        }
        Long sourceHostId = findExplicitCloneSourceHostId(vm, cmd.getTargetHostId());
        if (sourceHostId == null) {
            throw new InvalidParameterValueException("CLONE_SOURCE_HOST_UNAVAILABLE: no available host can access every source disk");
        }
        HostVO sourceHost = _hostDao.findById(sourceHostId);
        HostVO targetHost = _hostDao.findById(cmd.getTargetHostId());
        if (!isAvailableCloneHost(sourceHost, vm.getDataCenterId()) || !isAvailableCloneHost(targetHost, vm.getDataCenterId())) {
            throw new InvalidParameterValueException("CLONE_PLACEMENT_HOST_UNAVAILABLE: select an available KVM host in the source zone");
        }
        Long dedicatedAccount = accountOfDedicatedHost(targetHost);
        Long dedicatedDomain = domainOfDedicatedHost(targetHost);
        if ((dedicatedAccount != null && dedicatedAccount != vm.getAccountId()) ||
                (dedicatedDomain != null && dedicatedDomain != vm.getDomainId())) {
            throw new InvalidParameterValueException("CLONE_PLACEMENT_HOST_DEDICATED: the selected host is dedicated to another owner");
        }
        validateStrictHostTagCheck(_vmInstanceDao.findById(vm.getId()), targetHost);
        Account owner = _accountDao.findById(vm.getAccountId());
        DataCenter zone = _entityMgr.findById(DataCenter.class, vm.getDataCenterId());
        List<VolumeVO> sources = getSharedMountPointCloneSourceVolumes(vm.getId());
        if (vm.getState() == State.Running && !supportsRunningCrossPoolClone(sources)) {
            throw new InvalidParameterValueException("CLONE_RUNNING_SOURCE_UNSUPPORTED: stop the source to clone from this disk layout");
        }
        Map<String, CloneVMCmd.DiskTarget> targets = cmd.getDiskTargets();
        if (sources.stream().filter(v -> v.getVolumeType() == Volume.Type.ROOT).count() != 1 ||
                !targets.keySet().equals(sources.stream().map(VolumeVO::getUuid).collect(Collectors.toSet()))) {
            throw new InvalidParameterValueException("CLONE_PLACEMENT_INCOMPLETE: identify exactly one destination per attached ROOT and DATA disk");
        }
        Map<Long, Long> capacityByPool = new HashMap<>();
        Set<String> verifiedRbdEndpoints = new HashSet<>();
        List<CloneStorageDisk> plan = new ArrayList<>();
        for (VolumeVO source : sources) {
            CloneVMCmd.DiskTarget target = targets.get(source.getUuid());
            StoragePoolVO sourcePool = source.getPoolId() == null ? null : _storagePoolDao.findById(source.getPoolId());
            StoragePoolVO pool = _storagePoolDao.findByUuid(target.getPoolUuid());
            requireCloneCopyPool(sourcePool, sourceHost, vm.getState() == State.Stopped);
            requireCloneCopyPool(pool, targetHost, vm.getState() == State.Stopped || target.isConvertFormat());
            if (source.getState() != Volume.State.Ready || StringUtils.isBlank(source.getPath()) || source.getSize() == null || source.getSize() <= 0 ||
                    source.getPassphraseId() != null || source.getKmsKeyId() != null ||
                    (source.getFormat() != ImageFormat.RAW && source.getFormat() != ImageFormat.QCOW2)) {
                throw new InvalidParameterValueException("CLONE_SOURCE_DISK_UNAVAILABLE: each source disk must be Ready, unencrypted RAW or QCOW2");
            }
            boolean local = pool.getPoolType() == StoragePoolType.Filesystem;
            DiskOfferingVO offering = target.getOfferingUuid() == null ? _diskOfferingDao.findById(source.getDiskOfferingId()) :
                    _diskOfferingDao.findByUuid(target.getOfferingUuid());
            if (offering == null || offering.getRemoved() != null || offering.getState() != DiskOffering.State.Active ||
                    offering.isUseLocalStorage() != local || offering.getEncrypt() || (offering.getDiskSize() != 0 && offering.getDiskSize() != source.getSize())) {
                throw new InvalidParameterValueException("CLONE_TARGET_OFFERING_MISMATCH: select an unencrypted offering with compatible storage scope and disk size");
            }
            _accountMgr.checkAccess(owner, offering, zone);
            Map<String, String> intent = VolumeAllocationLifecycle.intent(allocationDetailsDao.listDetailsKeyPairs(offering.getId()));
            Map<String, String> sourceDetails = volumeDetailsDao.listDetailsKeyPairs(source.getId());
            Map<String, String> sourceIntent = VolumeAllocationLifecycle.intent(sourceDetails);
            if (target.isConvertFormat()) {
                requireRbdConversionSource(vm.getId(), source, sourcePool, pool, sourceDetails, intent);
                if (offering.getShareable() || offering.getKvdoEnable()) {
                    throw new InvalidParameterValueException("RBD_CONVERSION_TARGET_OFFERING_UNSUPPORTED");
                }
                requireRbdCopyAgents(sourceHost, sourcePool, targetHost, pool, verifiedRbdEndpoints);
            } else {
                if (!source.getFormat().toString().equalsIgnoreCase(intent.get(VolumeAllocationPolicy.FORMAT)) ||
                        (!sourceIntent.isEmpty() && !sourceIntent.equals(intent))) {
                    throw new InvalidParameterValueException("CLONE_TARGET_ALLOCATION_MISMATCH: select an explicit offering with the source format and allocation policy");
                }
                requireRbdClonePair(source, sourcePool, sourceHost, sourceIntent, pool, targetHost, intent, verifiedRbdEndpoints);
            }
            long requestedBytes = Math.multiplyExact(source.getSize(), cmd.getCloneIndices().size());
            long totalBytes = capacityByPool.merge(pool.getId(), requestedBytes, Math::addExact);
            if (totalBytes > pool.getCapacityBytes() - pool.getUsedBytes()) {
                throw new InvalidParameterValueException("CLONE_TARGET_CAPACITY_INSUFFICIENT: the selected pool cannot fit the requested copies");
            }
            allocationService.validateCreateForOffering(intent, offering.getProvisioningType(), vm.getDataCenterId(), pool.getId(),
                    offering.getTagsArray(), local, targetHost.getId());
            plan.add(new CloneStorageDisk(source, pool, offering, intent));
        }
        return plan;
    }

    private boolean supportsRunningCrossPoolClone(List<VolumeVO> disks) {
        if (disks.isEmpty()) {
            return false;
        }
        Long poolId = disks.get(0).getPoolId();
        StoragePoolVO pool = poolId == null ? null : _storagePoolDao.findById(poolId);
        return pool != null && pool.getPoolType() == StoragePoolType.SharedMountPoint && disks.stream().allMatch(disk ->
                Objects.equals(disk.getPoolId(), poolId) && disk.getFormat() == ImageFormat.QCOW2);
    }

    private boolean hasRecordedCloneCapture(VolumeVO disk, VolumeCloneSpec spec, String operation) {
        VolumeDetailVO owner = volumeDetailsDao.findDetail(disk.getId(), FAST_CLONE_OPERATION_ID);
        VolumeDetailVO backing = volumeDetailsDao.findDetail(disk.getId(), FAST_CLONE_BACKING_PATH);
        VolumeDetailVO overlay = volumeDetailsDao.findDetail(disk.getId(), FAST_CLONE_OVERLAY_PATH);
        return owner != null && operation.equals(owner.getValue()) && backing != null && overlay != null
                && spec.getSourceVolumePath().equals(backing.getValue()) && spec.getSourceOverlayPath().equals(overlay.getValue())
                && overlay.getValue().equals(disk.getPath());
    }

    private boolean isAvailableCloneHost(HostVO host, long zoneId) {
        return host != null && host.getDataCenterId() == zoneId && host.getStatus() == Status.Up &&
                host.getResourceState() == ResourceState.Enabled && host.getHypervisorType() == HypervisorType.KVM;
    }

    private Long findExplicitCloneSourceHostId(UserVm vm, long targetHostId) {
        Long knownHost = getFastCloneHostId(vm);
        if (knownHost != null || vm.getState() != State.Stopped) {
            return knownHost;
        }
        List<StoragePoolVO> pools = getSharedMountPointCloneSourceVolumes(vm.getId()).stream()
                .map(volume -> volume.getPoolId() == null ? null : _storagePoolDao.findById(volume.getPoolId()))
                .distinct().collect(Collectors.toList());
        if (pools.isEmpty() || pools.contains(null)) {
            return null;
        }
        return _hostDao.listAllRoutingHostsByZoneAndHypervisorType(vm.getDataCenterId(), HypervisorType.KVM).stream()
                .filter(host -> isAvailableCloneHost(host, vm.getDataCenterId()) &&
                        pools.stream().allMatch(pool -> canAccessCloneCopyPool(pool, host, true)))
                .min(Comparator.comparing((HostVO host) -> host.getId() != targetHostId).thenComparingLong(HostVO::getId))
                .map(HostVO::getId).orElse(null);
    }

    private void requireCloneCopyPool(StoragePoolVO pool, HostVO host, boolean allowRbd) {
        if (!canAccessCloneCopyPool(pool, host, allowRbd)) {
            throw new InvalidParameterValueException("CLONE_POOL_ACCESS_MISMATCH: host must be connected to the selected primary storage pool");
        }
    }

    private boolean canAccessCloneCopyPool(StoragePoolVO pool, HostVO host, boolean allowRbd) {
        return pool != null && pool.getDataCenterId() == host.getDataCenterId() && pool.getStatus() == StoragePoolStatus.Up && !pool.isManaged() &&
                (pool.getPoolType() == StoragePoolType.SharedMountPoint || (pool.getPoolType() == StoragePoolType.Filesystem && pool.isLocal()) ||
                        (allowRbd && pool.getPoolType() == StoragePoolType.RBD)) &&
                cloneStoragePoolHostDao.findByPoolHost(pool.getId(), host.getId()) != null &&
                storageManager.checkIfHostAndStoragePoolHasCommonStorageAccessGroups(host, pool);
    }

    private void requireRbdClonePair(VolumeVO source, StoragePool sourcePool, HostVO sourceHost, Map<String, String> sourceIntent,
            StoragePool targetPool, HostVO targetHost, Map<String, String> targetIntent, Set<String> verifiedRbdEndpoints) {
        boolean sourceRbd = sourcePool.getPoolType() == StoragePoolType.RBD;
        if (!sourceRbd && targetPool.getPoolType() != StoragePoolType.RBD) {
            return;
        }
        if (source.getFormat() != ImageFormat.RAW) {
            throw new InvalidParameterValueException("CLONE_RBD_FORMAT_CONVERSION_REQUIRED: this RBD copy requires RAW source and destination disks");
        }
        boolean legacyRbdThin = sourceRbd && sourceIntent.isEmpty() && source.getProvisioningType() == Storage.ProvisioningType.THIN;
        String targetPolicy = targetIntent.get(VolumeAllocationPolicy.POLICY);
        boolean compatiblePolicy = legacyRbdThin ? "off".equals(targetPolicy)
                : ("off".equals(targetPolicy) || "full".equals(targetPolicy)) && sourceIntent.equals(targetIntent);
        if (!compatiblePolicy || source.getEncryptFormat() != null) {
            throw new InvalidParameterValueException("CLONE_RBD_ALLOCATION_UNSUPPORTED: Full copy requires matching unencrypted RAW off or full policies");
        }
        requireRbdCopyAgents(sourceHost, sourcePool, targetHost, targetPool, verifiedRbdEndpoints);
    }

    private void requireRbdCopyAgents(HostVO sourceHost, StoragePool sourcePool, HostVO targetHost, StoragePool targetPool,
            Set<String> verifiedRbdEndpoints) {
        if (!verifyRbdLiveCapability(sourceHost.getId(), sourcePool, verifiedRbdEndpoints) ||
                !verifyRbdLiveCapability(targetHost.getId(), targetPool, verifiedRbdEndpoints)) {
            throw new InvalidParameterValueException("CLONE_RBD_COPY_CAPABILITY_UNVERIFIED: verify both hosts and their access to the selected pools");
        }
    }

    private void requireRbdConversionSource(long vmId, VolumeVO source, StoragePool sourcePool, StoragePool targetPool,
            Map<String, String> details, Map<String, String> targetIntent) {
        if (!VolumeAllocationLifecycle.supportsRbdFormatConversion(details, targetIntent, sourcePool, targetPool,
                source.getFormat(), source.getEncryptFormat()) || source.getPassphraseId() != null || source.getKmsKeyId() != null) {
            throw new InvalidParameterValueException("RBD_CONVERSION_ALLOCATION_UNSUPPORTED: select verified QCOW2 metadata and Glue Block RAW off");
        }
        DiskOfferingVO sourceOffering = _diskOfferingDao.findById(source.getDiskOfferingId());
        if (sourceOffering == null || sourceOffering.getShareable() || sourceOffering.getKvdoEnable() ||
                CollectionUtils.isNotEmpty(_snapshotDao.listByVolumeId(source.getId())) ||
                CollectionUtils.isNotEmpty(_vmSnapshotDao.findByVm(vmId))) {
            throw new InvalidParameterValueException("RBD_CONVERSION_SOURCE_UNSUPPORTED: snapshots, shared disks and KVDO are unsupported");
        }
        DrVmOperationGuard.check(vmId, Operation.MIGRATE);
        ablestackBackupOperationGuard.checkLiveMigration(vmId);
    }

    private DataStore requireCloneStagingStore(long zoneId) {
        return _dataStoreMgr.getImageStoresByScopeExcludingReadOnly(new ZoneScope(zoneId)).stream()
                .filter(store -> store.getTO() instanceof NfsTO)
                .findFirst().orElseThrow(() -> new InvalidParameterValueException(
                        "CLONE_STAGING_UNAVAILABLE: writable NFS secondary storage is required in the source zone"));
    }

    private Optional<UserVm> copyCloneToPools(CloneVMCmd cmd, UserVmVO sourceVm, Account owner, String batchName)
            throws ResourceAllocationException, ResourceUnavailableException, InsufficientCapacityException {
        List<CloneStorageDisk> plan = validateCloneStoragePlacement(cmd, sourceVm);
        boolean running = sourceVm.getState() == State.Running;
        checkNoActiveFastCloneOperation(sourceVm.getId());
        String operation = UUID.randomUUID().toString();
        beginFastCloneSourceOperation(sourceVm.getId(), operation, running ? AsyncJobExecutionContext.getOriginJobId() : null);
        UserVm last = null;
        try {
            for (int index : cmd.getCloneIndices()) {
                enterCloneTargetTransfer(cmd, index, last != null);
                cmd.setBatchItemIndex(index);
                cmd.setName(batchName + (cmd.getCount() > 1 ? "-" + index : ""));
                List<VolumeVO> disks = new ArrayList<>();
                UserVm targetVm = null;
                try {
                    List<VolumeCloneSpec> entries = new ArrayList<>();
                    for (CloneStorageDisk disk : plan) {
                        VolumeVO target = allocateCrossPoolCloneDisk(cmd, owner, sourceVm.getDataCenterId(), disk);
                        disks.add(target);
                        String overlay = running ? getFastCloneSourceOverlayPath(disk.source, operation) : null;
                        VolumeCloneSpec entry = new VolumeCloneSpec(disk.source.getId(), disk.source.getPath(), overlay,
                                target.getId(), target.getUuid(), disk.source.getSize());
                        entry.setSourceFormat(disk.source.getFormat().toString().toLowerCase(Locale.ROOT));
                        entries.add(entry);
                    }
                    CallContext caller = CallContext.current();
                    if (running && FAST_CLONE_SOURCE_PREPARING.equals(getFastCloneSourcePhase(sourceVm.getId()))) {
                        if (cloneBatches != null) { cloneBatches.phase(cmd, "CAPTURING_SOURCE"); }
                        VmWorkSharedMountPointClone capture = new VmWorkSharedMountPointClone(caller.getCallingUserId(),
                                caller.getCallingAccountId(), sourceVm.getId(), VM_WORK_JOB_HANDLER,
                                VmWorkSharedMountPointClone.Operation.CaptureSourceForCopy, operation, null, entries);
                        capture.setRunningSource(true);
                        capture.setTargetHostId(cmd.getTargetHostId());
                        executeFastCloneVmWork(capture);
                    }
                    VmWorkSharedMountPointClone work = new VmWorkSharedMountPointClone(caller.getCallingUserId(),
                            caller.getCallingAccountId(), sourceVm.getId(), VM_WORK_JOB_HANDLER,
                            VmWorkSharedMountPointClone.Operation.CopyToPools, operation, null, entries);
                    work.setTargetHostId(cmd.getTargetHostId());
                    work.setRunningSource(running);
                    if (cloneBatches != null && running) { cloneBatches.phase(cmd, "COPYING"); }
                    executeFastCloneVmWork(work);

                    targetVm = createCloneVM(cmd, disks.get(0).getId());
                    if (targetVm == null) {
                        throw new CloudRuntimeException("Unable to create a VM for the copied ROOT volume");
                    }
                    if (cloneBatches != null) { cloneBatches.vm(cmd, targetVm); }
                    cmd.setEntityUuid(targetVm.getUuid());
                    cmd.setEntityId(targetVm.getId());
                    for (VolumeVO disk : disks) {
                        if (disk.getVolumeType() == Volume.Type.DATADISK) {
                            Volume attached = _volumeService.attachVolumeToVM(targetVm.getId(), disk.getId(), disk.getDeviceId(), false);
                            if (attached == null || !Objects.equals(attached.getInstanceId(), targetVm.getId())) {
                                throw new CloudRuntimeException("Unable to attach the copied DATA disk");
                            }
                        }
                    }
                    if (cloneBatches != null) { cloneBatches.created(cmd, targetVm); }
                    last = targetVm;
                    if (cmd.getStartVm()) {
                        if (cloneBatches != null) { cloneBatches.phase(cmd, "STARTING"); }
                        last = startCreatedClone(cmd, sourceVm, targetVm);
                    }
                    if (cloneBatches != null) { cloneBatches.success(cmd, last); }
                } catch (Exception failure) {
                    if (cloneBatches != null) { cloneBatches.failure(cmd, failure); }
                    if (targetVm == null) {
                        List<VolumeVO> knownDisks = disks.stream().map(disk -> _volsDao.findById(disk.getId()))
                                .filter(Objects::nonNull).filter(disk -> disk.getInstanceId() == null && disk.getState() == Volume.State.Ready)
                                .collect(Collectors.toList());
                        cleanupFailedFastCloneVolumes(knownDisks);
                    }
                    throw new CloudRuntimeException("Full cross-pool clone failed for " + cmd.getName() + ": " + getCloneFailureMessage(failure), failure);
                }
                prepareNextCloneTarget(cmd, index, last != null);
            }
            return Optional.ofNullable(last);
        } finally {
            if (running) {
                finishRunningCrossPoolCapture(sourceVm, operation);
            } else {
                clearFastCloneVmStatus(sourceVm.getId());
            }
        }
    }

    private VolumeVO allocateCrossPoolCloneDisk(CloneVMCmd cmd, Account owner, long zoneId, CloneStorageDisk plan) {
        VolumeVO source = plan.source;
        String uuid = _uuidMgr.generateUuid(Volume.class, null);
        if (cloneBatches != null) { cloneBatches.volume(cmd, source, uuid, plan.targetPool.getId()); }
        return Transaction.execute((TransactionCallback<VolumeVO>) status -> {
            VolumeVO disk = cloneVolumeFromSnapToDB(owner, true, zoneId, plan.offering.getId(), plan.offering.getProvisioningType(),
                    source.getSize(), source.getMinIops(), source.getMaxIops(), source, cmd.getName() + "-" + source.getName(),
                    uuid, Collections.emptyMap(), source.getVolumeType(), source.getDeviceId());
            disk.setProvisioningType(plan.offering.getProvisioningType());
            disk.setPoolId(plan.targetPool.getId());
            disk.setFormat(ImageFormat.valueOf(plan.intent.get(VolumeAllocationPolicy.FORMAT).toUpperCase(Locale.ROOT)));
            disk.setPodId(plan.targetPool.getPodId());
            disk.setPath(uuid);
            if (!_volsDao.update(disk.getId(), disk)) {
                throw new CloudRuntimeException("Unable to record the allocated clone disk and pool");
            }
            plan.intent.forEach((key, value) -> volumeDetailsDao.addDetail(disk.getId(), key, value, false));
            volumeDetailsDao.addDetail(disk.getId(), com.cloud.storage.VolumeAllocationClone.TYPE, "full", false);
            return disk;
        });
    }

    private void orchestrateCopyClone(VmWorkSharedMountPointClone work) throws Exception {
        UserVmVO vm = _vmDao.findById(work.getVmId());
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(work.getVmId(), FAST_CLONE_OPERATION_ID);
        String phase = getFastCloneSourcePhase(work.getVmId());
        boolean capture = work.getOperation() == VmWorkSharedMountPointClone.Operation.CaptureSourceForCopy;
        String expectedPhase = work.isRunningSource() && !capture ? FAST_CLONE_SOURCE_PREPARED : FAST_CLONE_SOURCE_PREPARING;
        if (vm == null || vm.getState() != (work.isRunningSource() ? State.Running : State.Stopped)
                || operation == null || !Objects.equals(operation.getValue(), work.getOperationId())
                || !expectedPhase.equals(phase)) {
            throw new CloudRuntimeException("CLONE_SOURCE_CHANGED: the source placement or state changed before copy");
        }
        checkNoActiveBackupForClone(vm.getId());
        Long sourceHostId = findExplicitCloneSourceHostId(vm, work.getTargetHostId());
        HostVO sourceHost = sourceHostId == null ? null : _hostDao.findById(sourceHostId);
        HostVO targetHost = _hostDao.findById(work.getTargetHostId());
        if (!isAvailableCloneHost(sourceHost, vm.getDataCenterId()) || !isAvailableCloneHost(targetHost, vm.getDataCenterId())) {
            throw new CloudRuntimeException("CLONE_PLACEMENT_HOST_UNAVAILABLE: a selected host is no longer available");
        }
        Map<Long, VolumeVO> sources = getSharedMountPointCloneSourceVolumes(vm.getId()).stream()
                .collect(Collectors.toMap(VolumeVO::getId, volume -> volume));
        Set<Long> expected = work.getVolumeCloneSpecs().stream().map(VolumeCloneSpec::getSourceVolumeId).collect(Collectors.toSet());
        if (!sources.keySet().equals(expected)) {
            throw new CloudRuntimeException("CLONE_SOURCE_CHANGED: the attached disks changed before copy");
        }
        if (capture) {
            captureRunningCrossPoolClone(work, vm, sourceHost, sources);
            return;
        }
        DataStore stagingStore = requireCloneStagingStore(vm.getDataCenterId());
        Set<String> verifiedRbdEndpoints = new HashSet<>();
        for (VolumeCloneSpec spec : work.getVolumeCloneSpecs()) {
            VolumeVO source = sources.get(spec.getSourceVolumeId());
            VolumeVO target = _volsDao.findById(spec.getCloneVolumeId());
            boolean sourceVerified = work.isRunningSource() ? hasRecordedCloneCapture(source, spec, work.getOperationId())
                    : Objects.equals(source.getPath(), spec.getSourceVolumePath());
            if (source.getState() != Volume.State.Ready || !sourceVerified ||
                    !source.getSize().equals(spec.getSize()) || !source.getFormat().toString().equalsIgnoreCase(spec.getSourceFormat()) ||
                    target == null || target.getInstanceId() != null || target.getAccountId() != vm.getAccountId() ||
                    target.getState() != Volume.State.Allocated || !target.getUuid().equals(spec.getCloneVolumePath())) {
                throw new CloudRuntimeException("CLONE_SOURCE_OR_TARGET_CHANGED: verify the selected disks and repeat the request");
            }
            StoragePoolVO sourcePool = _storagePoolDao.findById(source.getPoolId());
            StoragePoolVO targetPool = _storagePoolDao.findById(target.getPoolId());
            boolean convertFormat = target.getFormat() != source.getFormat();
            requireCloneCopyPool(sourcePool, sourceHost, !work.isRunningSource());
            requireCloneCopyPool(targetPool, targetHost, !work.isRunningSource() || convertFormat);
            if (VolumeAllocationLifecycle.usesRbd(sourcePool, targetPool)) {
                Map<String, String> sourceDetails = volumeDetailsDao.listDetailsKeyPairs(source.getId());
                Map<String, String> targetIntent = VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(target.getId()));
                if (convertFormat) {
                    requireRbdConversionSource(vm.getId(), source, sourcePool, targetPool, sourceDetails, targetIntent);
                    requireRbdCopyAgents(sourceHost, sourcePool, targetHost, targetPool, verifiedRbdEndpoints);
                } else {
                    requireRbdClonePair(source, sourcePool, sourceHost, VolumeAllocationLifecycle.intent(sourceDetails),
                            targetPool, targetHost, targetIntent, verifiedRbdEndpoints);
                }
            } else if (convertFormat) {
                throw new CloudRuntimeException("CLONE_SOURCE_OR_TARGET_CHANGED: unexpected format conversion");
            }
            copyCloneDiskThroughImageStore(sourceHost, targetHost, source, spec.getSourceVolumePath(), target, stagingStore);
        }
    }

    private void captureRunningCrossPoolClone(VmWorkSharedMountPointClone work, UserVmVO vm, HostVO sourceHost,
            Map<Long, VolumeVO> sources) throws Exception {
        List<VolumeVO> disks = new ArrayList<>(sources.values());
        if (!supportsRunningCrossPoolClone(disks) || vmInstanceDetailsDao.findDetail(vm.getId(), FAST_CLONE_CAPTURE_JOB) == null) {
            throw new CloudRuntimeException("CLONE_RUNNING_SOURCE_UNSUPPORTED: stop the VM to clone from this disk layout");
        }
        Long poolId = disks.get(0).getPoolId();
        requireCloneCopyPool(_storagePoolDao.findById(poolId), sourceHost, false);
        for (VolumeCloneSpec spec : work.getVolumeCloneSpecs()) {
            VolumeVO disk = sources.get(spec.getSourceVolumeId());
            if (disk.getState() != Volume.State.Ready || !Objects.equals(disk.getPath(), spec.getSourceVolumePath())
                    || !Objects.equals(disk.getSize(), spec.getSize())
                    || !getFastCloneSourceOverlayPath(disk, work.getOperationId()).equals(spec.getSourceOverlayPath())) {
                throw new CloudRuntimeException("CLONE_RUNNING_SOURCE_CHANGED");
            }
        }
        // Record both paths before the Agent call so an interrupted capture can reconcile either runtime.
        Transaction.execute((TransactionCallback<Void>) status -> {
            for (VolumeCloneSpec spec : work.getVolumeCloneSpecs()) {
                recordFastCloneSourcePaths(sources.get(spec.getSourceVolumeId()), spec, work.getOperationId(), sourceHost.getId());
            }
            return null;
        });
        try {
            DataStore store = _dataStoreMgr.getDataStore(poolId, DataStoreRole.Primary);
            CaptureRunningCloneSourceCommand command = new CaptureRunningCloneSourceCommand((PrimaryDataStoreTO) store.getTO(),
                    vm.getInstanceName(), vm.getUuid(), work.getOperationId(), work.getVolumeCloneSpecs());
            Answer result = _agentMgr.send(sourceHost.getId(), command);
            if (result == null || !result.getResult() || !"sourceSnapshotCaptured".equals(result.getDetails())) {
                throw new CloudRuntimeException("CLONE_RUNNING_CAPTURE_UNVERIFIED");
            }
            Transaction.execute((TransactionCallback<Void>) status -> {
                for (VolumeCloneSpec spec : work.getVolumeCloneSpecs()) {
                    VolumeVO disk = sources.get(spec.getSourceVolumeId());
                    disk.setPath(spec.getSourceOverlayPath());
                    if (!_volsDao.update(disk.getId(), disk)) {
                        throw new CloudRuntimeException("Unable to record the captured source path");
                    }
                }
                setFastCloneSourcePhase(vm.getId(), FAST_CLONE_SOURCE_PREPARED);
                return null;
            });
        } catch (Exception e) {
            setFastCloneSourcePhase(vm.getId(), FAST_CLONE_SOURCE_FAILED);
            throw e;
        }
    }

    private void finishRunningCrossPoolCapture(UserVmVO vm, String operation) {
        String phase = getFastCloneSourcePhase(vm.getId());
        if (FAST_CLONE_SOURCE_PREPARED.equals(phase)) {
            setFastCloneSourcePhase(vm.getId(), VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY);
            if (storageOperations != null) {
                storageOperations.enterPhase(storageOperations.currentOperation(), com.cloud.vm.VmStorageOperationVO.Phase.VERIFYING, null, null);
            }
            CallContext caller = CallContext.current();
            try {
                executeFastCloneVmWork(new VmWorkSharedMountPointClone(caller.getCallingUserId(), caller.getCallingAccountId(),
                        vm.getId(), VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Commit, operation, null, null));
                if (vmInstanceDetailsDao.findDetail(vm.getId(), FAST_CLONE_CAPTURE_JOB) == null) {
                    return;
                }
                throw new CloudRuntimeException("CLONE_RUNNING_SOURCE_CLEANUP_REQUIRED");
            } catch (Exception e) {
                markRunningCloneRecovery(storageOperations == null ? null : storageOperations.currentOperation());
                throw new CloudRuntimeException("CLONE_RUNNING_SOURCE_CLEANUP_REQUIRED", e);
            }
        }
        if (FAST_CLONE_SOURCE_PREPARING.equals(phase)
                && CollectionUtils.isEmpty(volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operation, false))) {
            clearFastCloneVmStatus(vm.getId());
        } else if (FAST_CLONE_SOURCE_FAILED.equals(phase)) {
            markRunningCloneRecovery(storageOperations == null ? null : storageOperations.currentOperation());
        }
    }

    private void markRunningCloneRecovery(String operationId) {
        if (storageOperations != null && operationId != null) {
            storageOperations.complete(operationId, com.cloud.vm.VmStorageOperationVO.Phase.RECOVERING, "CLONE_RUNNING_SOURCE_CLEANUP_REQUIRED");
        }
    }

    private void copyCloneDiskThroughImageStore(HostVO sourceHost, HostVO targetHost, VolumeVO source, String copyPath, VolumeVO target, DataStore stagingStore) throws Exception {
        DataStore sourceStore = _dataStoreMgr.getDataStore(source.getPoolId(), DataStoreRole.Primary);
        DataStore targetStore = _dataStoreMgr.getDataStore(target.getPoolId(), DataStoreRole.Primary);
        VolumeObjectTO sourceTo = new VolumeObjectTO(volFactory.getVolume(source.getId(), sourceStore));
        sourceTo.setPath(copyPath);
        VolumeObjectTO targetTo = new VolumeObjectTO(volFactory.getVolume(target.getId(), targetStore));
        Map<String, String> intent = com.cloud.storage.VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(target.getId()));
        targetTo.setAllocation(intent);
        VolumeObjectTO stageTo = new VolumeObjectTO();
        stageTo.setDataStore(stagingStore.getTO());
        String directory = "clone-staging/" + target.getUuid();
        stageTo.setPath(directory);
        int wait = StorageManager.KvmStorageOfflineMigrationWait.value();
        CopyCommand export = new CopyCommand(sourceTo, stageTo, wait, false);
        export.setCloneStaging(true);
        VolumeObjectTO staged = requireCloneCopyAnswer(_agentMgr.send(sourceHost.getId(), export));
        VolumeExport.validate(sourceTo, staged);
        String name = staged.getPath();
        if (!name.startsWith(directory + "/") ||
                !name.substring(directory.length() + 1).matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.export-v1\\.qcow2")) {
            throw new CloudRuntimeException("CLONE_STAGING_PATH_INVALID: agent result was outside the allocated staging directory");
        }
        staged.setDataStore(stagingStore.getTO());
        CopyCommand copy = new CopyCommand(staged, targetTo, wait, false);
        Answer result = _agentMgr.send(targetHost.getId(), copy);
        try {
            VolumeObjectTO received = requireCloneCopyAnswer(result);
            if (!target.getUuid().equals(received.getPath()) || !target.getSize().equals(received.getSize()) || target.getFormat() != received.getFormat() ||
                    !(received.getDataStore() instanceof PrimaryDataStoreTO) || !targetStore.getUuid().equals(received.getDataStore().getUuid())) {
                throw new CloudRuntimeException("CLONE_ALLOCATION_EVIDENCE_INVALID: destination path, size, format or pool differs from the copy request");
            }
            String backend = com.cloud.storage.VolumeAllocationPolicy.executionBackend(((PrimaryDataStoreTO) targetTo.getDataStore()).getPoolType());
            Map<String, String> receipt = com.cloud.storage.VolumeAllocationClone.requireResult(intent, received.getAllocation(), backend, target.getSize());
            Transaction.execute((TransactionCallback<Void>) status -> {
                target.setState(Volume.State.Ready);
                if (!_volsDao.update(target.getId(), target)) {
                    throw new CloudRuntimeException("Unable to record the verified clone disk as Ready");
                }
                receipt.forEach((key, value) -> volumeDetailsDao.addDetail(target.getId(), key, value, false));
                volumeDetailsDao.addDetail(target.getId(), com.cloud.storage.VmStorageSelectionService.REQUIRED_POOL, targetStore.getUuid(), false);
                return null;
            });
        } finally {
            if (result != null) {
                cleanupCloneStagingFile(stagingStore, staged);
            }
        }
    }

    private VolumeObjectTO requireCloneCopyAnswer(Answer answer) {
        if (answer instanceof CopyCmdAnswer && answer.getResult() && ((CopyCmdAnswer) answer).getNewData() instanceof VolumeObjectTO) {
            return (VolumeObjectTO) ((CopyCmdAnswer) answer).getNewData();
        }
        throw new CloudRuntimeException(answer == null ? "Clone storage agent returned no result" : String.valueOf(answer.getDetails()));
    }

    private void cleanupCloneStagingFile(DataStore stagingStore, VolumeObjectTO staged) {
        try {
            EndPoint endpoint = cloneStagingEndpoints.select(stagingStore);
            Answer removed = endpoint == null ? null : endpoint.sendMessage(new DeleteCommand(staged));
            if (removed == null || !removed.getResult()) {
                logger.warn("Clone staging cleanup needs review for image store {} at {}", stagingStore.getUuid(), staged.getPath());
            }
        } catch (Exception failure) {
            logger.warn("Unable to clean clone staging path {} in image store {}", staged.getPath(), stagingStore.getUuid(), failure);
        }
    }

    protected void validateCloneAllocation(CloneVMCmd cmd, UserVm vm) {
        if (vm == null) { throw new InvalidParameterValueException("Source VM no longer exists"); }
        // The URL contains only the VM identifier. Validate stored data before copying any disks.
        String storedUserData = vm.getUserData();
        if (StringUtils.isNotBlank(storedUserData)) {
            userDataManager.validateUserData(storedUserData, HTTPMethod.POST);
        }
        if (cmd.getTargetHostId() != null || !cmd.getDiskTargets().isEmpty()) {
            validateCloneStoragePlacement(cmd, vm);
            requireCloneStagingStore(vm.getDataCenterId());
            return;
        }
        List<VolumeVO> volumes = getSharedMountPointCloneSourceVolumes(vm.getId());
        boolean explicit = volumes.stream().anyMatch(v -> !com.cloud.storage.VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(v.getId())).isEmpty());
        if (!explicit) { return; }
        if (vm.getState() != State.Stopped && vm.getState() != State.Running) {
            throw new InvalidParameterValueException("ALLOCATION_CLONE_STATE_INVALID: source VM must be Running or Stopped");
        }
        String type = StringUtils.defaultIfBlank(cmd.getType(), "full");
        if (!Arrays.asList("full", "linked").contains(type)) {
            throw new InvalidParameterValueException("Clone type must be full or linked");
        }
        checkNoActiveFastCloneOperation(vm.getId());
        for (VolumeVO volume : volumes) {
            StoragePoolVO pool = volume.getPoolId() == null ? null : _storagePoolDao.findById(volume.getPoolId());
            if (pool == null || volume.getState() != Volume.State.Ready || volume.getPassphraseId() != null || volume.getKmsKeyId() != null) {
                throw new InvalidParameterValueException("ALLOCATION_CLONE_SOURCE_INVALID: unencrypted Ready disks on an available pool are required");
            }
            Map<String, String> intent = com.cloud.storage.VolumeAllocationClone.validate(volumeDetailsDao.listDetailsKeyPairs(volume.getId()),
                    pool.getPoolType(), volume.getFormat() == null ? null : volume.getFormat().toString(), type);
            if (pool.getPoolType() == StoragePoolType.SharedMountPoint && volume.getFormat() == ImageFormat.RAW && vm.getState() != State.Stopped) {
                throw new InvalidParameterValueException("ALLOCATION_CLONE_REQUIRES_STOPPED: GFS2 RAW source must be stopped for a verified materialized copy");
            }
            allocationService.validateClone(intent, volume.getProvisioningType(), vm.getDataCenterId(), pool.getId(),
                    pool.getPoolType() == StoragePoolType.RBD && "linked".equals(type));
        }
    }

    protected Optional<UserVm> performCloneVirtualMachine(CloneVMCmd cmd) throws ResourceAllocationException, ResourceUnavailableException, InsufficientCapacityException {
        UserVmVO curVm = _vmDao.findById(cmd.getId());
        // Recheck when the async job runs, before snapshots, volumes or source state are changed.
        validateCloneRequestScope(cmd, curVm);
        validateCloneNames(cmd, curVm.getDataCenterId());
        checkNoActiveBackupForClone(curVm.getId());
        Account curVmAccount = _accountDao.findById(curVm.getAccountId());
        long zoneId = cmd.getTargetVM().getDataCenterId();
        String orgName = cmd.getName();

        Account owner = _accountService.getAccount(cmd.getEntityOwnerId());
        Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, owner);
        Long volumeId = _volsDao.findByInstanceAndType(cmd.getId(), Volume.Type.ROOT).get(0).getId();
        VolumeVO volume = _volsDao.findById(volumeId);
        if (volume == null) {
            throw new InvalidParameterValueException("Failed to create private template record, unable to find root volume " + volumeId);
        }
        _accountMgr.checkAccess(caller, null, true, volume);
        if (cmd.getTargetHostId() != null) {
            return copyCloneToPools(cmd, curVm, curVmAccount, orgName);
        }
        if (isSharedMountPointQcow2CloneCandidate(curVm.getId()) || isStoppedAllocatedGfsClone(curVm)) {
            enterCloneTransfer(false);
            return cloneVirtualMachineUsingSharedMountPointFastClone(cmd, curVm, curVmAccount, zoneId, orgName);
        }
        if (cmd.getCount() == null || cmd.getCount() < 1) {
            throw new InvalidParameterValueException("The number of VM clones must be at least one");
        }
        logger.info("Clone VM >> Creating snapshot for root and data volume creation");
        VMSnapshot vmSnapshot = null;
        boolean cloningStarted = false;
        UserVm lastCloneVm = null;
        try {
            enterCloneTransfer(false);
            vmSnapshot = _vmSnapshotMgr.allocVMSnapshot(curVm.getId(), null, null, false);
            if (vmSnapshot == null) {
                throw new CloudRuntimeException("Failed to allocate VM snapshot for cloning VM " + curVm.getId());
            }
            vmSnapshotDetailsDao.addDetail(vmSnapshot.getId(), CLONE_SNAPSHOT_CLEANUP, "active", false);
            vmSnapshotDetailsDao.addDetail(vmSnapshot.getId(), CLONE_SNAPSHOT_JOB, AsyncJobExecutionContext.getOriginJobId(), false);
            VMSnapshot createdSnapshot = _vmSnapshotMgr.createVMSnapshot(curVm.getId(), vmSnapshot.getId(), false);
            if (createdSnapshot == null) {
                throw new CloudRuntimeException("Failed to create VM snapshot for cloning VM " + curVm.getId());
            }
            vmSnapshot = createdSnapshot;
            if (cloneBatches != null && cmd.getBatchId() != null) cloneBatches.snapshot(cmd, vmSnapshot.getId());

            // Validate every disk before creating the first clone. VM snapshot details also
            // contain CPU, memory and firmware settings, which are not snapshot IDs.
            Map<VolumeVO, SnapshotVO> volumeSnapshots = getCloneVolumeSnapshots(curVm.getId(), vmSnapshot.getId());
            int count = cmd.getCount();
            List<Integer> cloneIndices = cmd.getCloneIndices();
            for (int index : cloneIndices) {
                enterCloneTargetTransfer(cmd, index, lastCloneVm != null);
                cmd.setBatchItemIndex(index);
                cmd.setName(orgName + (count > 1 ? "-" + index : ""));
                cloningStarted = true;
                lastCloneVm = cloneVmFromVolumeSnapshots(cmd, curVm, curVmAccount, zoneId, volumeSnapshots);
                if (cloneBatches != null) { cloneBatches.created(cmd, lastCloneVm); }

                if (index == cloneIndices.get(cloneIndices.size()-1)) {
                    // Copies are complete; cleanup may fail without destroying a valid clone.
                    if (!"linked".equals(cmd.getType())) {
                        cleanupCloneVMSnapshot(vmSnapshot.getId());
                    }
                }
                if (cmd.getStartVm()) {
                    if (cloneBatches != null) { cloneBatches.phase(cmd, "STARTING"); }
                    lastCloneVm = startCreatedClone(curVm, lastCloneVm);
                }
                if (cloneBatches != null) { cloneBatches.success(cmd, lastCloneVm); }
                prepareNextCloneTarget(cmd, index, lastCloneVm != null);
            }
            return Optional.ofNullable(lastCloneVm);
        } catch (ResourceAllocationException | ResourceUnavailableException | InsufficientCapacityException | RuntimeException e) {
            if (cloneBatches != null && cmd.getBatchItemIndex() > 0) { cloneBatches.failure(cmd, e); }
            if (vmSnapshot != null) {
                if (!cloningStarted) {
                    cleanupCloneVMSnapshot(vmSnapshot.getId());
                } else {
                    // RBD clones may still depend on their parent until flatten/expunge
                    // finishes. Do not delete their parent while rolling back a failed copy.
                    logger.warn("Clone of VM [{}] failed after volume creation started. Snapshot [{}] may still have dependent volumes; "
                            + "retain any remaining snapshot resources for recovery.", curVm.getId(), vmSnapshot.getId(), e);
                }
            }
            throw e;
        } finally {
            // This durable marker survives a lost response or management restart.
            // A worker also waits for the recorded origin Job to settle.
            if (vmSnapshot != null && _vmSnapshotDao.findById(vmSnapshot.getId()) != null
                    && vmSnapshotDetailsDao.findDetail(vmSnapshot.getId(), CLONE_SNAPSHOT_ATTEMPTS) == null) {
                vmSnapshotDetailsDao.addDetail(vmSnapshot.getId(), CLONE_SNAPSHOT_CLEANUP, "pending", false);
            }
        }
    }

    private void enterCloneTransfer(boolean completedTargets) {
        if (storageOperations != null) {
            storageOperations.checkpoint(com.cloud.vm.VmStorageOperationVO.Phase.TRANSFERRING,
                    com.cloud.vm.VmStorageOperationVO.Kind.CLONE, null, completedTargets);
        }
    }

    private void prepareNextCloneTarget(CloneVMCmd cmd, int index, boolean completedTargets) {
        List<Integer> indices = cmd.getCloneIndices();
        if (storageOperations != null && index != indices.get(indices.size() - 1)) {
            cmd.setBatchItemIndex(0);
            storageOperations.checkpoint(com.cloud.vm.VmStorageOperationVO.Phase.PREPARING,
                    com.cloud.vm.VmStorageOperationVO.Kind.CLONE, null, completedTargets);
        }
    }

    private void enterCloneTargetTransfer(CloneVMCmd cmd, int index, boolean completedTargets) {
        if (storageOperations != null) {
            List<Integer> indices = cmd.getCloneIndices();
            storageOperations.cloneTargetTransfer(completedTargets, index != indices.get(indices.size() - 1));
        }
    }

    protected Map<VolumeVO, SnapshotVO> getCloneVolumeSnapshots(long vmId, long vmSnapshotId) {
        List<VolumeVO> sourceVolumes = _volsDao.findByInstance(vmId).stream()
                .filter(volume -> volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK)
                .sorted((left, right) -> {
                    if (left.getVolumeType() != right.getVolumeType()) {
                        return left.getVolumeType() == Volume.Type.ROOT ? -1 : 1;
                    }
                    return Long.compare(left.getDeviceId() == null ? 0L : left.getDeviceId(), right.getDeviceId() == null ? 0L : right.getDeviceId());
                }).collect(Collectors.toList());
        if (sourceVolumes.stream().filter(volume -> volume.getVolumeType() == Volume.Type.ROOT).count() != 1) {
            throw new CloudRuntimeException("VM " + vmId + " must have exactly one ROOT volume to clone");
        }
        Map<Long, VolumeVO> sourceVolumesById = sourceVolumes.stream().collect(Collectors.toMap(VolumeVO::getId, volume -> volume));
        Map<Long, SnapshotVO> snapshotsByVolumeId = new HashMap<>();
        // RBD/legacy snapshots and file-based snapshots use different mapping keys.
        // The SharedMountPoint fast-clone branch bypasses this snapshot-based path.
        for (String detailName : Arrays.asList("kvmStorageSnapshot", "kvmFileBasedStorageSnapshot")) {
            List<VMSnapshotDetailsVO> details = vmSnapshotDetailsDao.findDetails(vmSnapshotId, detailName);
            if (details == null) {
                continue;
            }
            for (VMSnapshotDetailsVO detail : details) {
                long snapshotId;
                try {
                    snapshotId = Long.parseLong(detail.getValue());
                } catch (NumberFormatException e) {
                    throw new CloudRuntimeException("Invalid disk snapshot mapping for VM snapshot " + vmSnapshotId, e);
                }
                SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
                if (snapshot == null) {
                    throw new CloudRuntimeException("Could not find volume snapshot " + snapshotId + " mapped to VM snapshot " + vmSnapshotId);
                }
                if (!sourceVolumesById.containsKey(snapshot.getVolumeId())) {
                    throw new CloudRuntimeException("Snapshot " + snapshotId + " does not belong to a current ROOT or DATA volume of VM " + vmId);
                }
                if (snapshotsByVolumeId.putIfAbsent(snapshot.getVolumeId(), snapshot) != null) {
                    throw new CloudRuntimeException("Multiple snapshots mapped to volume " + snapshot.getVolumeId() + " in VM snapshot " + vmSnapshotId);
                }
            }
        }
        Map<VolumeVO, SnapshotVO> result = new LinkedHashMap<>();
        for (VolumeVO sourceVolume : sourceVolumes) {
            SnapshotVO snapshot = snapshotsByVolumeId.get(sourceVolume.getId());
            if (snapshot == null) {
                throw new CloudRuntimeException("Missing " + sourceVolume.getVolumeType() + " volume snapshot for volume "
                        + sourceVolume.getId() + " in VM snapshot " + vmSnapshotId + "; no VM clone was created");
            }
            result.put(sourceVolume, snapshot);
        }
        return result;
    }

    protected VolumeVO allocateSnapshotCloneVolume(CloneVMCmd cmd, Account owner, long zoneId, VolumeVO sourceVolume, SnapshotVO snapshot) {
        DiskOfferingVO diskOffering = _diskOfferingDao.findById(snapshot.getDiskOfferingId());
        if (diskOffering == null) {
            throw new CloudRuntimeException("Unable to find disk offering " + snapshot.getDiskOfferingId() + " for snapshot " + snapshot.getId());
        }
        String batchVolumeUuid = _uuidMgr.generateUuid(Volume.class, null);
        if (cloneBatches != null) { cloneBatches.volume(cmd, sourceVolume, batchVolumeUuid); }
        VolumeVO clone = cloneVolumeFromSnapToDB(owner, true, zoneId, snapshot.getDiskOfferingId(), diskOffering.getProvisioningType(), snapshot.getSize(),
                snapshot.getMinIops(), snapshot.getMaxIops(), sourceVolume, cmd.getName() + "-" + sourceVolume.getName(),
                batchVolumeUuid, new HashMap<>(), sourceVolume.getVolumeType(),
                sourceVolume.getVolumeType() == Volume.Type.ROOT ? 0L : sourceVolume.getDeviceId());
        volumeDetailsDao.addDetail(clone.getId(), com.cloud.storage.VolumeAllocationClone.TYPE, StringUtils.defaultIfBlank(cmd.getType(), "full"), false);
        return clone;
    }

    protected UserVm cloneVmFromVolumeSnapshots(CloneVMCmd cmd, UserVmVO sourceVm, Account owner, long zoneId,
            Map<VolumeVO, SnapshotVO> volumeSnapshots) throws ResourceAllocationException, ResourceUnavailableException, InsufficientCapacityException {
        List<VolumeVO> allocatedVolumes = new ArrayList<>();
        Long cloneVmId = null;
        UserVm cloneVm = null;
        try {
            for (Map.Entry<VolumeVO, SnapshotVO> entry : volumeSnapshots.entrySet()) {
                VolumeVO sourceVolume = entry.getKey();
                SnapshotVO snapshot = entry.getValue();
                if (StringUtils.isNotBlank(cmd.getType())) {
                    snapshot.setCloneType(cmd.getType());
                    _snapshotDao.update(snapshot.getId(), snapshot);
                }
                VolumeVO allocatedVolume = allocateSnapshotCloneVolume(cmd, owner, zoneId, sourceVolume, snapshot);
                if (allocatedVolume == null) {
                    throw new CloudRuntimeException("Unable to allocate clone volume for source volume " + sourceVolume.getId());
                }
                allocatedVolumes.add(allocatedVolume);
                VolumeVO clonedVolume = (VolumeVO) _volumeService.cloneVolumeFromSnapshot(allocatedVolume, snapshot.getId(), sourceVm.getId());
                if (clonedVolume == null) {
                    throw new CloudRuntimeException("Unable to clone " + sourceVolume.getVolumeType() + " volume " + sourceVolume.getId());
                }
                if (sourceVolume.getVolumeType() == Volume.Type.ROOT) {
                    cloneVm = createCloneVM(cmd, clonedVolume.getId());
                    if (cloneVm == null || cloneVm.getId() == sourceVm.getId()) {
                        throw new CloudRuntimeException("Unable to create a new VM for the cloned ROOT volume");
                    }
                    cloneVmId = cloneVm.getId();
                    if (cloneBatches != null) { cloneBatches.vm(cmd, cloneVm); }
                    cmd.setEntityUuid(cloneVm.getUuid());
                    cmd.setEntityId(cloneVmId);
                    VolumeVO rootVolume = _volsDao.findById(clonedVolume.getId());
                    if (rootVolume != null) {
                        rootVolume.setTemplateId(cloneVm.getTemplateId());
                        _volsDao.update(rootVolume.getId(), rootVolume);
                    }
                    VMInstanceVO vmInstance = _vmInstanceDao.findById(cloneVmId);
                    vmInstance.setGuestOSId(sourceVm.getGuestOSId());
                    _vmInstanceDao.update(cloneVmId, vmInstance);
                } else {
                    if (cloneVmId == null) {
                        throw new CloudRuntimeException("Cannot attach cloned DATA volume before creating the cloned VM");
                    }
                    Volume attachedVolume = _volumeService.attachVolumeToVM(cloneVmId, clonedVolume.getId(), sourceVolume.getDeviceId(), false);
                    if (attachedVolume == null || !Objects.equals(attachedVolume.getInstanceId(), cloneVmId)) {
                        throw new CloudRuntimeException("Failed to attach cloned DATA volume " + clonedVolume.getId() + " to VM " + cloneVmId);
                    }
                }
            }
            if (cloneVm == null) {
                throw new CloudRuntimeException("No ROOT volume was cloned for VM " + sourceVm.getId());
            }
            return cloneVm;
        } catch (ResourceAllocationException | ResourceUnavailableException | InsufficientCapacityException | RuntimeException e) {
            if (cloneVmId == null) {
                // VM allocation can persist the VM and attach ROOT before it throws.
                // Recover only through the ROOT allocated by this clone, never cmd.entityId.
                cloneVmId = findIncompleteSnapshotCloneVmId(sourceVm, allocatedVolumes);
            }
            cleanupFailedSnapshotClone(cloneVmId, allocatedVolumes, CallContext.current().getCallingAccount());
            throw e;
        }
    }

    protected Long findIncompleteSnapshotCloneVmId(UserVmVO sourceVm, List<VolumeVO> allocatedVolumes) {
        for (VolumeVO allocatedVolume : allocatedVolumes) {
            if (allocatedVolume.getVolumeType() != Volume.Type.ROOT) {
                continue;
            }
            try {
                VolumeVO rootVolume = _volsDao.findById(allocatedVolume.getId());
                if (rootVolume == null || rootVolume.getInstanceId() == null || rootVolume.getInstanceId() == sourceVm.getId()) {
                    continue;
                }
                UserVmVO incompleteVm = _vmDao.findById(rootVolume.getInstanceId());
                if (incompleteVm == null || incompleteVm.getRemoved() != null || incompleteVm.getAccountId() != sourceVm.getAccountId()
                        || (incompleteVm.getState() != State.Stopped && incompleteVm.getState() != State.Error)) {
                    continue;
                }
                List<VolumeVO> vmRootVolumes = _volsDao.findByInstanceAndType(incompleteVm.getId(), Volume.Type.ROOT);
                if (vmRootVolumes.size() == 1 && vmRootVolumes.get(0).getId() == allocatedVolume.getId()) {
                    return incompleteVm.getId();
                }
            } catch (Exception e) {
                logger.warn("Unable to identify incomplete cloned VM from ROOT volume [{}]. Manual cleanup may be required.", allocatedVolume.getId(), e);
            }
        }
        return null;
    }

    protected void cleanupFailedSnapshotClone(Long cloneVmId, List<VolumeVO> allocatedVolumes, Account caller) {
        if (cloneVmId != null) {
            try {
                destroyVm(cloneVmId, true);
                UserVmVO incompleteVm = _vmDao.findById(cloneVmId);
                if (incompleteVm != null && incompleteVm.getRemoved() == null) {
                    // destroyVm only schedules expunge. Finish it here so DATA volumes
                    // are detached before cleaning up this clone's allocated volumes.
                    if ((incompleteVm.getState() != State.Destroyed && incompleteVm.getState() != State.Expunging) || !expunge(incompleteVm)) {
                        logger.warn("Unable to expunge incomplete cloned VM [{}]. Manual cleanup may be required.", cloneVmId);
                    }
                }
            } catch (Exception e) {
                logger.warn("Unable to remove incomplete cloned VM [{}]. Manual cleanup may be required.", cloneVmId, e);
            }
        }
        for (VolumeVO allocatedVolume : allocatedVolumes) {
            try {
                VolumeVO volume = _volsDao.findById(allocatedVolume.getId());
                if (volume != null && volume.getInstanceId() != null) {
                    logger.warn("Incomplete clone volume [{}] is still attached to VM [{}]; preserve it until it can be safely detached.",
                            volume.getId(), volume.getInstanceId());
                    continue;
                }
                // Expunge deletes ROOT volumes but only detaches DATA volumes.
                // Delete only volumes allocated by this failed clone and now unattached.
                if (volume != null && volume.getState() != Volume.State.Expunged) {
                    if (_volumeService.destroyVolume(volume.getId(), caller, true, false) == null) {
                        logger.warn("Unable to remove incomplete clone volume [{}]. Manual cleanup may be required.", volume.getId());
                    }
                }
            } catch (Exception e) {
                logger.warn("Unable to remove incomplete clone volume [{}]. Manual cleanup may be required.", allocatedVolume.getId(), e);
            }
        }
    }

    static final String CLONE_SNAPSHOT_CLEANUP = "clone.vm.snapshot.cleanup";
    static final String CLONE_SNAPSHOT_JOB = "clone.vm.snapshot.job";
    static final String CLONE_SNAPSHOT_ATTEMPTS = "clone.vm.snapshot.cleanup.attempts";
    static final String CLONE_SNAPSHOT_NEXT = "clone.vm.snapshot.cleanup.next";
    static final int CLONE_SNAPSHOT_MAX_ATTEMPTS = 5;

    protected void cleanupCloneVMSnapshot(long vmSnapshotId) {
        vmSnapshotDetailsDao.addDetail(vmSnapshotId, CLONE_SNAPSHOT_CLEANUP, "pending", false);
        reconcileCloneVMSnapshot(vmSnapshotId, true);
    }

    protected boolean isCloneSnapshotJobActive(long id) {
        VMSnapshotDetailsVO job = vmSnapshotDetailsDao.findDetail(id, CLONE_SNAPSHOT_JOB);
        if (job == null || StringUtils.isBlank(job.getValue())) { return false; }
        AsyncJob origin = fastCloneJobManager.getAsyncJob(Long.parseLong(job.getValue()));
        // Missing job evidence is not permission to delete a possibly active parent.
        return origin == null || origin.getStatus() == JobInfo.Status.IN_PROGRESS;
    }

    protected boolean isCloneSnapshotCopyActive(long snapshotId) {
        for (VMSnapshotDetailsVO mapping : vmSnapshotDetailsDao.findDetails("kvmStorageSnapshot", String.valueOf(snapshotId), null)) {
            if (vmSnapshotDetailsDao.findDetail(mapping.getResourceId(), CLONE_SNAPSHOT_CLEANUP) != null
                    && isCloneSnapshotJobActive(mapping.getResourceId())) { return true; }
        }
        return false;
    }

    protected boolean hasLinkedCloneSnapshotReferences(long id) {
        for (VMSnapshotDetailsVO mapping : vmSnapshotDetailsDao.findDetails(id, "kvmStorageSnapshot")) {
            for (VolumeDetailVO ref : volumeDetailsDao.findDetails("linked.clone.backing.snapshot.id", mapping.getValue(), null)) {
                VolumeVO volume = _volsDao.findByIdIncludingRemoved(ref.getResourceId());
                if (volume == null || (volume.getRemoved() == null && volume.getState() != Volume.State.Expunged)) { return true; }
            }
        }
        return false;
    }

    protected void adoptLegacyCloneSnapshotCleanup() {
        // Older deletion failures converted GROUP disks to MANUAL and lost every
        // mapping. Adopt only a complete, uniquely identified legacy Full set
        // after the existing physical flatten worker has finished every disk.
        for (VMSnapshotVO snapshot : _vmSnapshotDao.listExpungingSnapshot()) {
            if (vmSnapshotDetailsDao.findDetail(snapshot.getId(), CLONE_SNAPSHOT_CLEANUP) != null
                    || !vmSnapshotDetailsDao.findDetails(snapshot.getId(), "kvmStorageSnapshot").isEmpty()
                    || !fastCloneJobManager.findInstancePendingAsyncJobs("VirtualMachine", snapshot.getAccountId()).isEmpty()) { continue; }
            List<SnapshotVO> disks = recoverableLegacyCloneDisks(snapshot);
            if (disks.isEmpty()) { continue; }
            Transaction.execute((TransactionCallback<Void>) status -> {
                for (SnapshotVO disk : disks) {
                    vmSnapshotDetailsDao.persist(new VMSnapshotDetailsVO(snapshot.getId(), "kvmStorageSnapshot", String.valueOf(disk.getId()), false));
                }
                vmSnapshotDetailsDao.addDetail(snapshot.getId(), CLONE_SNAPSHOT_CLEANUP, "pending", false);
                return null;
            });
            logger.info("Recovered storage mappings for legacy Full clone VM snapshot {}", snapshot.getId());
        }
    }

    protected List<SnapshotVO> recoverableLegacyCloneDisks(VMSnapshotVO snapshot) {
        List<SnapshotVO> result = new ArrayList<>();
        List<VolumeVO> volumes = _volsDao.findByInstance(snapshot.getVmId());
        if (volumes.isEmpty() || volumes.stream().filter(v -> v.getVolumeType() == Volume.Type.ROOT).count() != 1) { return List.of(); }
        for (VolumeVO volume : volumes) {
            StoragePoolVO pool = volume.getPoolId() == null ? null : _storagePoolDao.findById(volume.getPoolId());
            if (pool == null || pool.getPoolType() != StoragePoolType.RBD) { return List.of(); }
            List<SnapshotVO> matches = _snapshotDao.listByVolumeIdIncludingRemoved(volume.getId()).stream()
                    .filter(disk -> (snapshot.getId() + "_" + volume.getUuid()).equals(disk.getName())
                            && "full-flattened".equals(disk.getCloneType()) && disk.getHypervisorType() == HypervisorType.KVM)
                    .collect(Collectors.toList());
            if (matches.size() != 1) { return List.of(); }
            SnapshotVO disk = matches.get(0);
            SnapshotInfo info = snapshotFactory.getSnapshotOnPrimaryStore(disk.getId());
            if (info == null || !("rbd/" + volume.getPath() + "/" + snapshot.getName()).equals(info.getPath())) { return List.of(); }
            result.add(disk);
        }
        return result;
    }

    protected void reconcileCloneVMSnapshots() {
        GlobalLock scan = GlobalLock.getInternLock("vm-clone-snapshot-cleanup-scan");
        try {
            if (!scan.lock(1)) { return; }
            try {
                adoptLegacyCloneSnapshotCleanup();
                for (VMSnapshotDetailsVO detail : vmSnapshotDetailsDao.findDetails(CLONE_SNAPSHOT_CLEANUP)) {
                    try { reconcileCloneVMSnapshot(detail.getResourceId(), false); }
                    catch (Exception e) { logger.warn("Unable to reconcile clone snapshot {}", detail.getResourceId(), e); }
                }
            } finally { scan.unlock(); }
        } finally { scan.releaseRef(); }
    }

    protected void reconcileCloneVMSnapshot(long id, boolean ownerJob) {
        if (vmSnapshotDetailsDao.findDetail(id, CLONE_SNAPSHOT_CLEANUP) == null) { return; }
        VMSnapshotVO snapshot = _vmSnapshotDao.findById(id);
        if (snapshot == null) {
            for (String key : List.of(CLONE_SNAPSHOT_CLEANUP, CLONE_SNAPSHOT_JOB, CLONE_SNAPSHOT_ATTEMPTS, CLONE_SNAPSHOT_NEXT)) {
                vmSnapshotDetailsDao.removeDetail(id, key);
            }
            return;
        }
        if (!List.of(VMSnapshot.State.Ready, VMSnapshot.State.Error, VMSnapshot.State.Expunging).contains(snapshot.getState())
                || (!ownerJob && isCloneSnapshotJobActive(id)) || hasLinkedCloneSnapshotReferences(id)) { return; }
        GlobalLock lock = GlobalLock.getInternLock("vm-clone-snapshot-cleanup-" + snapshot.getVmId());
        try {
            if (!lock.lock(1)) { return; }
            try {
                runCloneSnapshotCleanup(id);
            } finally { lock.unlock(); }
        } finally { lock.releaseRef(); }
    }

    protected void runCloneSnapshotCleanup(long id) {
        VMSnapshotDetailsVO attempt = vmSnapshotDetailsDao.findDetail(id, CLONE_SNAPSHOT_ATTEMPTS);
        int attempts = attempt == null ? 0 : Integer.parseInt(attempt.getValue());
        VMSnapshotDetailsVO next = vmSnapshotDetailsDao.findDetail(id, CLONE_SNAPSHOT_NEXT);
        if (attempts >= CLONE_SNAPSHOT_MAX_ATTEMPTS || (next != null && Long.parseLong(next.getValue()) > System.currentTimeMillis())) { return; }
        // Charge before dispatch so a restart cannot retry forever. The
        // normal VM work queue serializes the actual delete with VM work.
        vmSnapshotDetailsDao.addDetail(id, CLONE_SNAPSHOT_ATTEMPTS, String.valueOf(attempts + 1), false);
        vmSnapshotDetailsDao.addDetail(id, CLONE_SNAPSHOT_NEXT, String.valueOf(System.currentTimeMillis() + 60000), false);
        try {
            if (!_vmSnapshotMgr.deleteVMSnapshot(id)) { throw new CloudRuntimeException("Storage deletion remains unsettled"); }
            vmSnapshotDetailsDao.removeDetail(id, CLONE_SNAPSHOT_CLEANUP);
            vmSnapshotDetailsDao.removeDetail(id, CLONE_SNAPSHOT_JOB);
            vmSnapshotDetailsDao.removeDetail(id, CLONE_SNAPSHOT_ATTEMPTS);
            vmSnapshotDetailsDao.removeDetail(id, CLONE_SNAPSHOT_NEXT);
            logger.info("Cleaned up temporary clone VM snapshot {}", id);
        } catch (Exception e) {
            String state = attempts + 1 >= CLONE_SNAPSHOT_MAX_ATTEMPTS ? "retry-exhausted" : "retry";
            vmSnapshotDetailsDao.addDetail(id, CLONE_SNAPSHOT_CLEANUP, state, false);
            logger.warn("Temporary clone snapshot {} cleanup {} (attempt {}/{}); preserve clones and retry through VM snapshot deletion",
                    id, state, attempts + 1, CLONE_SNAPSHOT_MAX_ATTEMPTS, e);
        }
    }

    protected Optional<UserVm> cloneVirtualMachineUsingSharedMountPointFastClone(CloneVMCmd cmd, UserVmVO curVm, Account curVmAccount, long zoneId, String orgName)
            throws ResourceAllocationException, ResourceUnavailableException, InsufficientCapacityException {
        checkNoActiveFastCloneOperation(curVm.getId());

        Long hostId = getFastCloneHostId(curVm);
        if (hostId == null) {
            throw new CloudRuntimeException("Unable to prepare SharedMountPoint linked clone because no source host is available.");
        }

        List<VolumeVO> sourceVolumes = getSharedMountPointCloneSourceVolumes(curVm.getId());
        StoragePoolVO storagePool = _storagePoolDao.findById(sourceVolumes.get(0).getPoolId());
        boolean materializedCopy = isStoppedAllocatedGfsClone(curVm);

        Integer countOfCloneVM = cmd.getCount();
        if (countOfCloneVM == null || countOfCloneVM < 1) {
            throw new InvalidParameterValueException("Clone count must be greater than zero.");
        }
        UserVm lastCloneVm = null;
        String operationId = UUID.randomUUID().toString();
        if (cloneBatches != null) { cloneBatches.preparation(cmd, operationId, false); }
        beginFastCloneSourceOperation(curVm.getId(), operationId);

        List<List<VolumeVO>> cloneVolumesByVm = new ArrayList<>();
        List<VolumeVO> cloneRootVolumes = new ArrayList<>();
        List<String> cloneVmNames = new ArrayList<>();
        List<VolumeVO> cloneVolumesToCleanup = new ArrayList<>();
        List<VolumeCloneSpec> volumeCloneSpecs = new ArrayList<>();
        boolean preparationSubmitted = false;
        boolean preparationCompleted = false;
        String stage = "allocate clone volumes";

        try {
            List<Integer> batchIndices = cmd.getCloneIndices();
            for (int cnt : batchIndices) {
                cmd.setBatchItemIndex(cnt);
                String cloneVmName = orgName + (countOfCloneVM > 1 ? "-" + cnt : "");
                cmd.setName(cloneVmName);
                cloneVmNames.add(cloneVmName);

                List<VolumeVO> cloneVolumes = new ArrayList<>();
                VolumeVO rootVolume = null;
                for (VolumeVO sourceVolume : sourceVolumes) {
                    VolumeVO cloneVolume = allocateFastCloneVolume(cmd, curVmAccount, zoneId, sourceVolume);
                    cloneVolumes.add(cloneVolume);
                    cloneVolumesToCleanup.add(cloneVolume);
                    if (sourceVolume.getVolumeType() == Volume.Type.ROOT) {
                        rootVolume = cloneVolume;
                    }
                    volumeCloneSpecs.add(new VolumeCloneSpec(sourceVolume.getId(), sourceVolume.getPath(), getFastCloneSourceOverlayPath(sourceVolume, operationId),
                            cloneVolume.getId(), cloneVolume.getUuid(), sourceVolume.getSize()));
                }

                cloneVolumesByVm.add(cloneVolumes);
                cloneRootVolumes.add(rootVolume);
            }

            preparationSubmitted = true;
            stage = "prepare source disks";
            prepareFastCloneThroughVmJobQueue(curVm.getId(), storagePool.getId(), operationId, volumeCloneSpecs);
            preparationCompleted = true;
            if (cloneBatches != null) { cloneBatches.preparation(cmd, operationId, true); }
            hostId = getFastCloneHostId(_vmDao.findById(curVm.getId()));

            for (int index = 0; index < cloneVolumesByVm.size(); index++) {
                cmd.setBatchItemIndex(batchIndices.get(index));
                cmd.setName(cloneVmNames.get(index));
                List<VolumeVO> cloneVolumes = cloneVolumesByVm.get(index);
                VolumeVO rootVolume = cloneRootVolumes.get(index);
                if (rootVolume == null) {
                    throw new CloudRuntimeException("Unable to find root volume for SharedMountPoint linked clone.");
                }

                stage = "create clone VM " + cmd.getName();
                UserVm cloneVM = createCloneVM(cmd, rootVolume.getId());
                if (cloneVM == null) {
                    throw new CloudRuntimeException("Unable to record the VM to DB!");
                }
                if (cloneBatches != null) { cloneBatches.vm(cmd, cloneVM); }
                cmd.setEntityUuid(cloneVM.getUuid());
                cmd.setEntityId(cloneVM.getId());
                if (!materializedCopy) {
                    markFastCloneVmStatus(cloneVM.getId(), FAST_CLONE_FLATTEN_PENDING, operationId);
                    setFastCloneClonePhase(cloneVM.getId(), VmDetailConstants.FAST_CLONE_CLONE_PREPARING);
                    vmInstanceDetailsDao.addDetail(cloneVM.getId(), FAST_CLONE_SOURCE_VM_ID, String.valueOf(curVm.getId()), false);
                }

                VolumeVO rootVolToUpdate = _volsDao.findById(rootVolume.getId());
                if (rootVolToUpdate != null) {
                    rootVolToUpdate.setTemplateId(cloneVM.getTemplateId());
                    _volsDao.update(rootVolume.getId(), rootVolToUpdate);
                }

                VMInstanceVO vmInstance = _vmInstanceDao.findById(cloneVM.getId());
                vmInstance.setGuestOSId(cmd.getTargetVM().getGuestOSId());
                _vmInstanceDao.update(cloneVM.getId(), vmInstance);

                stage = "attach clone disks to VM " + cloneVM.getUuid();
                attachFastCloneDataVolumes(cmd, cloneVolumes);
                if (!materializedCopy) { setFastCloneClonePhase(cloneVM.getId(), VmDetailConstants.FAST_CLONE_CLONE_READY); }
                cloneVolumesToCleanup.removeAll(cloneVolumes);
                if (cloneBatches != null) { cloneBatches.created(cmd, cloneVM); }

                stage = "start or retrieve clone VM " + cloneVM.getUuid();
                if (cloneBatches != null && cmd.getStartVm()) { cloneBatches.phase(cmd, "STARTING"); }
                lastCloneVm = cmd.getStartVm() ? startCreatedClone(curVm, cloneVM) : getUserVm(cmd.getEntityId());
                if (cloneBatches != null) { cloneBatches.success(cmd, lastCloneVm); }
            }
            stage = "complete source preparation";
            if (!FAST_CLONE_SOURCE_PREPARED.equals(getFastCloneSourcePhase(curVm.getId()))) {
                throw new CloudRuntimeException("Source clone preparation is no longer in the prepared phase.");
            }
            if (materializedCopy) { clearFastCloneVmStatus(curVm.getId()); }
            else { setFastCloneSourcePhase(curVm.getId(), VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY); }
        } catch (Exception e) {
            if (cloneBatches != null && cmd.getBatchItemIndex() > 0) { cloneBatches.failure(cmd, e); }
            if (!preparationSubmitted || (materializedCopy && preparationCompleted)) {
                cleanupFailedFastCloneVolumes(cloneVolumesToCleanup);
                clearFastCloneVmStatus(curVm.getId());
            } else if (preparationCompleted) {
                // Known prepared dependencies remain available for a targeted resume.
                setFastCloneSourcePhase(curVm.getId(), VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY);
            } else {
                // A lost answer may leave live overlays or an unfinished preparation job.
                // Keep all dependencies and block power operations until reconciled.
                setFastCloneSourcePhase(curVm.getId(), FAST_CLONE_SOURCE_FAILED);
                logger.error("SharedMountPoint clone [{}] requires recovery. Preserve source and clone volumes; preparation or VM creation did not complete.", operationId, e);
            }
            throw new CloudRuntimeException("SharedMountPoint clone failed at " + stage + " (operation " + operationId + "): " + getCloneFailureMessage(e), e);
        }

        return Optional.ofNullable(lastCloneVm);
    }

    protected void beginFastCloneSourceOperation(long vmId, String operationId) {
        beginFastCloneSourceOperation(vmId, operationId, null);
    }

    private void beginFastCloneSourceOperation(long vmId, String operationId, String captureJob) {
        Transaction.execute(new TransactionCallbackNoReturn() {
            @Override
            public void doInTransactionWithoutResult(TransactionStatus status) {
                if (_vmDao.lockRow(vmId, true) == null) {
                    throw new CloudRuntimeException("Source VM no longer exists: " + vmId);
                }
                checkNoActiveFastCloneOperation(vmId);
                markFastCloneVmStatus(vmId, FAST_CLONE_FLATTEN_RUNNING, operationId);
                setFastCloneSourcePhase(vmId, FAST_CLONE_SOURCE_PREPARING);
                if (captureJob != null) {
                    setFastCloneVmDetail(vmId, FAST_CLONE_CAPTURE_JOB, captureJob);
                }
            }
        });
    }

    protected String getFastCloneSourcePhase(long vmId) {
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.FAST_CLONE_SOURCE_PHASE);
        return detail == null ? null : detail.getValue();
    }

    protected void setFastCloneSourcePhase(long vmId, String value) {
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.FAST_CLONE_SOURCE_PHASE);
        if (detail == null) {
            vmInstanceDetailsDao.addDetail(vmId, VmDetailConstants.FAST_CLONE_SOURCE_PHASE, value, false);
        } else {
            detail.setValue(value);
            if (!vmInstanceDetailsDao.update(detail.getId(), detail)) {
                throw new CloudRuntimeException("Unable to persist clone source phase for VM " + vmId);
            }
        }
    }

    protected VmWorkJobVO submitFastCloneVmWork(VmWorkSharedMountPointClone work) {
        return submitVmStorageWork(work);
    }

    private VmWorkJobVO submitVmStorageWork(VmWork work) {
        VmWorkJobVO job = new VmWorkJobVO(CallContext.current().getContextId());
        job.setDispatcher(VmWorkConstants.VM_WORK_JOB_DISPATCHER);
        job.setCmd(work.getClass().getName());
        job.setAccountId(work.getAccountId());
        job.setUserId(work.getUserId());
        job.setStep(VmWorkJobVO.Step.Prepare);
        job.setVmType(VirtualMachine.Type.Instance);
        job.setVmInstanceId(work.getVmId());
        job.setRelated(AsyncJobExecutionContext.getOriginJobId());
        job.setCmdInfo(VmWorkSerializer.serialize(work));
        fastCloneJobManager.submitAsyncJob(job, VmWorkConstants.VM_WORK_QUEUE, work.getVmId());
        return job;
    }

    protected void prepareFastCloneThroughVmJobQueue(long vmId, long poolId, String operationId, List<VolumeCloneSpec> specs) throws Exception {
        CallContext caller = CallContext.current();
        executeFastCloneVmWork(new VmWorkSharedMountPointClone(caller.getCallingUserId(), caller.getCallingAccountId(), vmId,
                VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Prepare, operationId, poolId, specs));
    }

    protected void executeFastCloneVmWork(VmWorkSharedMountPointClone work) throws Exception {
        AsyncJobExecutionContext context = AsyncJobExecutionContext.getCurrentExecutionContext();
        if (context.isJobDispatchedBy(VmWorkConstants.VM_WORK_JOB_DISPATCHER)) {
            throw new CloudRuntimeException("Cannot enqueue SharedMountPoint clone work from a nested VM work job.");
        }
        VmWorkJobVO job = submitFastCloneVmWork(work);
        AsyncJob result = waitForVmStorageWork(context, job);
        if (result == null || result.getStatus() != JobInfo.Status.SUCCEEDED) {
            throw getFastCloneWorkFailure(work, job.getId(), result);
        }
    }

    private AsyncJob waitForVmStorageWork(AsyncJobExecutionContext context, VmWorkJobVO job)
            throws InsufficientCapacityException, ConcurrentOperationException, ResourceUnavailableException {
        context.joinJob(job.getId());
        try {
            fastCloneJobManager.waitAndCheck(job, new String[] {AsyncJob.Topics.JOB_STATE}, TimeUnit.SECONDS.toMillis(3), -1, () -> {
                AsyncJob current = fastCloneJobManager.getAsyncJob(job.getId());
                return current == null || current.getStatus() != JobInfo.Status.IN_PROGRESS;
            });
        } finally {
            context.disjoinJob(job.getId());
        }
        return fastCloneJobManager.getAsyncJob(job.getId());
    }

    protected CloudRuntimeException getFastCloneWorkFailure(VmWorkSharedMountPointClone work, long jobId, AsyncJob result) {
        String description = "SharedMountPoint clone " + work.getOperation() + " job failed (job " + jobId + ")";
        if (result == null || StringUtils.isBlank(result.getResult())) {
            return new CloudRuntimeException(description + ": no failure details returned");
        }
        Object failure;
        try {
            failure = fastCloneJobManager.unmarshallResultObject(result);
        } catch (RuntimeException e) {
            // Dispatcher failures can also return plain text instead of a serialized exception.
            return new CloudRuntimeException(description + ": " + StringUtils.abbreviate(result.getResult(), 800));
        }
        if (failure instanceof Throwable) {
            return new CloudRuntimeException(description + ": " + getCloneFailureMessage((Throwable) failure), (Throwable) failure);
        }
        return new CloudRuntimeException(description + ": " + StringUtils.abbreviate(String.valueOf(failure), 800));
    }

    @Override
    public Pair<JobInfo.Status, String> handleVmWorkJob(VmWork work) throws Exception {
        return fastCloneJobHandler.handleVmWorkJob(work);
    }

    @com.cloud.utils.ReflectionUse
    protected Pair<JobInfo.Status, String> orchestrateFastClone(VmWorkSharedMountPointClone work) throws Exception {
        if (work.getOperation() == VmWorkSharedMountPointClone.Operation.CopyToPools ||
                work.getOperation() == VmWorkSharedMountPointClone.Operation.CaptureSourceForCopy) {
            orchestrateCopyClone(work);
        } else if (work.getOperation() == VmWorkSharedMountPointClone.Operation.Prepare) {
            orchestrateFastClonePreparation(work);
        } else if (work.getOperation() == VmWorkSharedMountPointClone.Operation.Commit) {
            orchestrateFastCloneSourceCommit(work.getVmId(), work.getOperationId());
        } else if (work.getOperation() == VmWorkSharedMountPointClone.Operation.Flatten) {
            orchestrateFastCloneVolumeFlatten(work);
        } else if (work.getOperation() == VmWorkSharedMountPointClone.Operation.Bandwidth) {
            orchestrateFastCloneBandwidth(work);
        } else if (work.getOperation() == VmWorkSharedMountPointClone.Operation.Recover) {
            reconcileFastCloneSource(work.getVmId(), work.getOperationId());
            VMInstanceDetailVO sourceOperation = vmInstanceDetailsDao.findDetail(work.getVmId(), FAST_CLONE_OPERATION_ID);
            if (sourceOperation != null && work.getOperationId().equals(sourceOperation.getValue())
                    && FAST_CLONE_SOURCE_FAILED.equals(getFastCloneSourcePhase(work.getVmId()))) {
                throw new CloudRuntimeException("Source recovery remains blocked: source disk metadata or agent verification is incomplete.");
            }
            VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(work.getVmId(), FAST_CLONE_OPERATION_ID);
            VMInstanceDetailVO bandwidthStatus = vmInstanceDetailsDao.findDetail(work.getVmId(), VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS);
            if (operation != null && work.getOperationId().equals(operation.getValue()) && bandwidthStatus != null
                    && "applying".equals(bandwidthStatus.getValue())) {
                setFastCloneVmDetail(work.getVmId(), VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS, "failed");
            }
            if (operation != null && work.getOperationId().equals(operation.getValue())
                    && Arrays.asList(VmDetailConstants.FAST_CLONE_CLONE_CHECKING, VmDetailConstants.FAST_CLONE_CLONE_PAUSING,
                            VmDetailConstants.FAST_CLONE_CLONE_TRANSITIONING).contains(getFastCloneClonePhase(work.getVmId()))) {
                setFastCloneClonePhase(work.getVmId(), VmDetailConstants.FAST_CLONE_CLONE_FAILED);
                logger.warn("Interrupted clone operation for VM [{}] requires disk reconciliation.", work.getVmId());
            }
        } else {
            throw new CloudRuntimeException("Unsupported SharedMountPoint clone VM work operation.");
        }
        return new Pair<>(JobInfo.Status.SUCCEEDED, fastCloneJobManager.marshallResultObject(Boolean.TRUE));
    }

    protected void orchestrateFastClonePreparation(VmWorkSharedMountPointClone work) throws Exception {
        UserVmVO vm = _vmDao.findById(work.getVmId());
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(work.getVmId(), FAST_CLONE_OPERATION_ID);
        if (vm == null || vm.getRemoved() != null || (vm.getState() != State.Running && vm.getState() != State.Stopped)
                || operation == null || !work.getOperationId().equals(operation.getValue())
                || !FAST_CLONE_SOURCE_PREPARING.equals(getFastCloneSourcePhase(work.getVmId()))) {
            throw new CloudRuntimeException("Source VM is not ready for the queued clone preparation.");
        }
        Long hostId = getFastCloneHostId(vm);
        if (hostId == null) {
            throw new CloudRuntimeException("No source host is available for clone preparation.");
        }
        List<VolumeVO> sources = getSharedMountPointCloneSourceVolumes(vm.getId());
        Map<Long, VolumeVO> sourcesById = sources.stream().collect(Collectors.toMap(VolumeVO::getId, volume -> volume));
        Set<Long> requestedSources = work.getVolumeCloneSpecs().stream().map(VolumeCloneSpec::getSourceVolumeId).collect(Collectors.toSet());
        if (!sourcesById.keySet().equals(requestedSources)) {
            throw new CloudRuntimeException("Source disks changed before clone preparation.");
        }
        List<VolumeVO> clones = new ArrayList<>();
        DataStore cloneStore = _dataStoreMgr.getDataStore(work.getPoolId(), DataStoreRole.Primary);
        for (VolumeCloneSpec spec : work.getVolumeCloneSpecs()) {
            VolumeVO source = sourcesById.get(spec.getSourceVolumeId());
            VolumeVO clone = _volsDao.findById(spec.getCloneVolumeId());
            if (!Objects.equals(source.getPoolId(), work.getPoolId()) || !Objects.equals(source.getPath(), spec.getSourceVolumePath())
                    || !Objects.equals(source.getSize(), spec.getSize()) || source.getState() != Volume.State.Ready
                    || !getFastCloneSourceOverlayPath(source, work.getOperationId()).equals(spec.getSourceOverlayPath())
                    || clone == null || clone.getInstanceId() != null || !clone.getUuid().equals(spec.getCloneVolumePath())) {
                throw new CloudRuntimeException("Source or clone disk changed before clone preparation.");
            }
            clones.add(clone);
            spec.setSourceFormat(source.getFormat().toString().toLowerCase(Locale.ROOT));
            VolumeObjectTO request = new VolumeObjectTO(volFactory.getVolume(clone.getId(), cloneStore));
            request.setAllocation(com.cloud.storage.VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(clone.getId())));
            spec.setAllocatedClone(request);
        }
        PrimaryDataStoreTO store = (PrimaryDataStoreTO) cloneStore.getTO();
        boolean materializedCopy = isStoppedAllocatedGfsClone(vm);
        PrepareSharedMountPointCloneCommand command = new PrepareSharedMountPointCloneCommand(store, vm.getInstanceName(),
                vm.getState() == State.Running, work.getOperationId(), work.getVolumeCloneSpecs());
        command.setMaterializedCopy(materializedCopy);
        if (work.getVolumeCloneSpecs().stream().anyMatch(s -> !s.getAllocatedClone().getAllocation().isEmpty())) { command.setWait(3600); }
        try {
            Answer answer = _agentMgr.send(hostId, command);
            if (answer == null || !answer.getResult()) {
                throw new CloudRuntimeException(answer == null ? "No answer while preparing source overlays." : answer.getDetails());
            }
            Map<Long, VolumeObjectTO> allocationResults = validatePreparedCloneResults(answer, store, clones, materializedCopy);
            Transaction.execute(new TransactionCallbackNoReturn() {
                @Override
                public void doInTransactionWithoutResult(TransactionStatus status) {
                    persistPreparedFastCloneVolumes(work.getPoolId(), sources, clones, work.getVolumeCloneSpecs(), work.getOperationId(), hostId, allocationResults, materializedCopy);
                    setFastCloneSourcePhase(vm.getId(), FAST_CLONE_SOURCE_PREPARED);
                }
            });
        } catch (Exception e) {
            setFastCloneSourcePhase(vm.getId(), FAST_CLONE_SOURCE_FAILED);
            throw e;
        }
    }

    protected VolumeVO allocateFastCloneVolume(CloneVMCmd cmd, Account owner, long zoneId, VolumeVO sourceVolume) {
        DiskOfferingVO diskOffering = _diskOfferingDao.findById(sourceVolume.getDiskOfferingId());
        if (diskOffering == null) {
            throw new CloudRuntimeException("Unable to find disk offering " + sourceVolume.getDiskOfferingId());
        }
        String volumeName = cmd.getName() + "-" + sourceVolume.getName();
        String batchVolumeUuid = _uuidMgr.generateUuid(Volume.class, null);
        if (cloneBatches != null) { cloneBatches.volume(cmd, sourceVolume, batchVolumeUuid); }
        return cloneVolumeFromSnapToDB(owner, true, zoneId, sourceVolume.getDiskOfferingId(), diskOffering.getProvisioningType(), sourceVolume.getSize(),
                sourceVolume.getMinIops(), sourceVolume.getMaxIops(), sourceVolume, volumeName, batchVolumeUuid, new HashMap<>(),
                sourceVolume.getVolumeType(), sourceVolume.getDeviceId());
    }

    protected void persistPreparedFastCloneVolumes(long poolId, List<VolumeVO> sourceVolumes, List<VolumeVO> cloneVolumes, List<VolumeCloneSpec> volumeCloneSpecs,
            String operationId, long hostId) {
        persistPreparedFastCloneVolumes(poolId, sourceVolumes, cloneVolumes, volumeCloneSpecs, operationId, hostId, Collections.emptyMap(), false);
    }

    protected Map<Long, VolumeObjectTO> validatePreparedCloneResults(Answer answer, PrimaryDataStoreTO store, List<VolumeVO> clones, boolean materialized) {
        Map<Long, VolumeObjectTO> results = answer instanceof org.apache.cloudstack.storage.command.PrepareSharedMountPointCloneAnswer ?
                ((org.apache.cloudstack.storage.command.PrepareSharedMountPointCloneAnswer) answer).getAllocationResults() : Collections.emptyMap();
        if (results == null) { results = Collections.emptyMap(); }
        for (VolumeVO clone : clones) {
            Map<String, String> intent = com.cloud.storage.VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(clone.getId()));
            if (intent.isEmpty() && !materialized) { continue; }
            VolumeObjectTO result = results.get(clone.getId());
            if (result == null || !clone.getUuid().equals(result.getPath()) || !clone.getSize().equals(result.getSize()) ||
                    result.getFormat() != clone.getFormat() || !(result.getDataStore() instanceof PrimaryDataStoreTO) ||
                    !store.getUuid().equals(((PrimaryDataStoreTO) result.getDataStore()).getUuid())) {
                throw new CloudRuntimeException("ALLOCATION_EVIDENCE_INVALID: prepared clone identity, pool, size or format does not match");
            }
            if (!intent.isEmpty()) { com.cloud.storage.VolumeAllocationClone.requireResult(intent, result.getAllocation(), "GFS2", clone.getSize()); }
        }
        return results;
    }

    protected void persistPreparedFastCloneVolumes(long poolId, List<VolumeVO> sourceVolumes, List<VolumeVO> cloneVolumes, List<VolumeCloneSpec> volumeCloneSpecs,
            String operationId, long hostId, Map<Long, VolumeObjectTO> results, boolean materialized) {
        Map<Long, VolumeCloneSpec> specsBySourceVolumeId = volumeCloneSpecs.stream().collect(Collectors.toMap(VolumeCloneSpec::getSourceVolumeId, spec -> spec,
                (existing, replacement) -> existing));
        for (VolumeVO sourceVolume : sourceVolumes) {
            if (materialized) { continue; }
            VolumeCloneSpec spec = specsBySourceVolumeId.get(sourceVolume.getId());
            recordFastCloneSourcePaths(sourceVolume, spec, operationId, hostId);
            sourceVolume.setPath(spec.getSourceOverlayPath());
            if (!_volsDao.update(sourceVolume.getId(), sourceVolume)) {
                throw new CloudRuntimeException("Unable to persist source overlay path: " + sourceVolume.getId());
            }
        }

        Map<Long, VolumeCloneSpec> specsByCloneVolumeId = volumeCloneSpecs.stream().collect(Collectors.toMap(VolumeCloneSpec::getCloneVolumeId, spec -> spec));
        for (VolumeVO cloneVolume : cloneVolumes) {
            VolumeCloneSpec spec = specsByCloneVolumeId.get(cloneVolume.getId());
            cloneVolume.setPoolId(poolId);
            cloneVolume.setPath(spec.getCloneVolumePath());
            cloneVolume.setState(Volume.State.Ready);
            cloneVolume.setFormat(results.containsKey(cloneVolume.getId()) ? results.get(cloneVolume.getId()).getFormat() : ImageFormat.QCOW2);
            if (!_volsDao.update(cloneVolume.getId(), cloneVolume)) {
                throw new CloudRuntimeException("Unable to persist clone volume path: " + cloneVolume.getId());
            }
            if (results.containsKey(cloneVolume.getId())) {
                for (Map.Entry<String, String> entry : results.get(cloneVolume.getId()).getAllocation().entrySet()) {
                    volumeDetailsDao.addDetail(cloneVolume.getId(), entry.getKey(), entry.getValue(), false);
                }
            }
            if (materialized) { continue; }
            volumeDetailsDao.addDetail(cloneVolume.getId(), FAST_CLONE_ROLE, FAST_CLONE_ROLE_CLONE, false);
            volumeDetailsDao.addDetail(cloneVolume.getId(), FAST_CLONE_OPERATION_ID, operationId, false);
            volumeDetailsDao.addDetail(cloneVolume.getId(), FAST_CLONE_BACKING_PATH, spec.getSourceVolumePath(), false);
            volumeDetailsDao.addDetail(cloneVolume.getId(), FAST_CLONE_FLATTEN_STATUS, FAST_CLONE_FLATTEN_PENDING, false);
            volumeDetailsDao.addDetail(cloneVolume.getId(), FAST_CLONE_FLATTEN_PROGRESS, "0.00", false);
            volumeDetailsDao.addDetail(cloneVolume.getId(), FAST_CLONE_HOST_ID, String.valueOf(hostId), false);
        }
    }

    private void recordFastCloneSourcePaths(VolumeVO disk, VolumeCloneSpec spec, String operation, long hostId) {
        volumeDetailsDao.addDetail(disk.getId(), FAST_CLONE_ROLE, FAST_CLONE_ROLE_SOURCE, false);
        volumeDetailsDao.addDetail(disk.getId(), FAST_CLONE_OPERATION_ID, operation, false);
        volumeDetailsDao.addDetail(disk.getId(), FAST_CLONE_BACKING_PATH, spec.getSourceVolumePath(), false);
        volumeDetailsDao.addDetail(disk.getId(), FAST_CLONE_OVERLAY_PATH, spec.getSourceOverlayPath(), false);
        volumeDetailsDao.addDetail(disk.getId(), FAST_CLONE_HOST_ID, String.valueOf(hostId), false);
    }

    protected void attachFastCloneDataVolumes(CloneVMCmd cmd, List<VolumeVO> cloneVolumes) {
        for (VolumeVO cloneVolume : cloneVolumes) {
            if (cloneVolume.getVolumeType() == Volume.Type.DATADISK) {
                _volumeService.attachVolumeToVM(cmd.getEntityId(), cloneVolume.getId(), cloneVolume.getDeviceId(), false);
            }
        }
    }

    protected Map<VirtualMachineProfile.Param, Object> getCloneVmAdditionalParams(UserVmVO curVm) {
        Map<VirtualMachineProfile.Param, Object> additonalParams = new HashMap<>();
        if (MapUtils.isNotEmpty(curVm.getDetails()) && curVm.getDetails().containsKey(ApiConstants.BootType.UEFI.toString())) {
            Map<String, String> map = curVm.getDetails();
            additonalParams.put(VirtualMachineProfile.Param.UefiFlag, "Yes");
            additonalParams.put(VirtualMachineProfile.Param.BootType, ApiConstants.BootType.UEFI.toString());
            additonalParams.put(VirtualMachineProfile.Param.BootMode, map.get(ApiConstants.BootType.UEFI.toString()));
        }
        return additonalParams;
    }

    protected List<VolumeVO> getSharedMountPointCloneSourceVolumes(long vmId) {
        List<VolumeVO> volumes = _volsDao.findByInstance(vmId).stream()
                .filter(volume -> volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK)
                .sorted((left, right) -> {
                    if (left.getVolumeType() == right.getVolumeType()) {
                        return Long.compare(left.getDeviceId() == null ? 0L : left.getDeviceId(), right.getDeviceId() == null ? 0L : right.getDeviceId());
                    }
                    return left.getVolumeType() == Volume.Type.ROOT ? -1 : 1;
                }).collect(Collectors.toList());
        if (CollectionUtils.isEmpty(volumes)) {
            throw new CloudRuntimeException("No cloneable volumes found for VM " + vmId);
        }
        return volumes;
    }

    protected boolean isSharedMountPointQcow2CloneCandidate(long vmId) {
        List<VolumeVO> volumes = getSharedMountPointCloneSourceVolumes(vmId);
        Long poolId = volumes.get(0).getPoolId();
        if (poolId == null) {
            return false;
        }
        for (VolumeVO volume : volumes) {
            if (!Objects.equals(poolId, volume.getPoolId()) || !isSharedMountPointQcow2Volume(volume)) {
                return false;
            }
        }
        return true;
    }

    protected boolean isStoppedAllocatedGfsClone(UserVm vm) {
        if (vm.getState() != State.Stopped) { return false; }
        List<VolumeVO> volumes = getSharedMountPointCloneSourceVolumes(vm.getId());
        Long poolId = volumes.get(0).getPoolId();
        StoragePoolVO pool = poolId == null ? null : _storagePoolDao.findById(poolId);
        return pool != null && pool.getPoolType() == StoragePoolType.SharedMountPoint &&
                volumes.stream().allMatch(v -> Objects.equals(poolId, v.getPoolId()) && (v.getFormat() == ImageFormat.QCOW2 || v.getFormat() == ImageFormat.RAW)) &&
                volumes.stream().anyMatch(v -> !com.cloud.storage.VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(v.getId())).isEmpty());
    }

    protected String getFastCloneSourceOverlayPath(VolumeVO sourceVolume, String operationId) {
        return String.format("clone/overlay/%s-%s", sanitizePathToken(sourceVolume.getUuid()), sanitizePathToken(operationId));
    }

    protected Long getFastCloneHostId(UserVm vm) {
        if (vm.getState() == State.Running) {
            return vm.getHostId();
        }
        return vm.getHostId() != null ? vm.getHostId() : vm.getLastHostId();
    }

    protected void markFastCloneVmStatus(long vmId, String status, String operationId) {
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_STATUS);
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_OPERATION_ID);
        vmInstanceDetailsDao.addDetail(vmId, FAST_CLONE_STATUS, status, false);
        vmInstanceDetailsDao.addDetail(vmId, FAST_CLONE_OPERATION_ID, operationId, false);
        if (FAST_CLONE_FLATTEN_DONE.equalsIgnoreCase(status)) {
            setFastCloneVmFlattenProgress(vmId, "100.00");
        } else if (FAST_CLONE_FLATTEN_PENDING.equalsIgnoreCase(status) ||
                (FAST_CLONE_FLATTEN_RUNNING.equalsIgnoreCase(status) && vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_FLATTEN_PROGRESS) == null)) {
            setFastCloneVmFlattenProgress(vmId, "0.00");
        }
    }

    protected void clearFastCloneVmStatus(long vmId) {
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_CAPTURE_JOB);
        vmInstanceDetailsDao.removeDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH);
        vmInstanceDetailsDao.removeDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS);
        vmInstanceDetailsDao.removeDetail(vmId, VmDetailConstants.FAST_CLONE_CLONE_PHASE);
        vmInstanceDetailsDao.removeDetail(vmId, VmDetailConstants.FAST_CLONE_SOURCE_PHASE);
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_STATUS);
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_OPERATION_ID);
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_SOURCE_VM_ID);
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_FLATTEN_PROGRESS);
    }

    protected void checkNoActiveFastCloneOperation(long vmId) {
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_STATUS);
        if (detail != null && !FAST_CLONE_FLATTEN_DONE.equalsIgnoreCase(detail.getValue())) {
            throw new CloudRuntimeException("There is an active SharedMountPoint clone/flatten task on the VM, please try again later.");
        }
    }

    protected void checkFastCloneOperationAllowed(long vmId, String operation) {
        if (vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL) != null) {
            throw new CloudRuntimeException("LIVE_MIGRATION_RECOVERY_REQUIRED: confirm migration placement on both hosts");
        }
        checkVbmcOperationAllowed(vmId);
        VMInstanceDetailVO sourcePhase = vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.FAST_CLONE_SOURCE_PHASE);
        if (sourcePhase != null) {
            boolean powerOperation = Arrays.asList("start", "stop", "reboot").contains(operation);
            UserVmVO vm = _vmDao.findById(vmId);
            ServiceOfferingVO offering = vm != null ? serviceOfferingDao.findById(vmId, vm.getServiceOfferingId()) : null;
            if (powerOperation && VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY.equals(sourcePhase.getValue())
                    && offering != null && !offering.isVolatileVm()) {
                return;
            }
            throw new CloudRuntimeException(String.format("Unable to %s VM during SharedMountPoint clone source phase [%s].", operation, sourcePhase.getValue()));
        }
        String clonePhase = getFastCloneClonePhase(vmId);
        if (clonePhase != null) {
            if (Arrays.asList("start", "stop", "reboot").contains(operation) && isSharedMountPointClonePowerAllowed(vmId)) {
                return;
            }
            throw new CloudRuntimeException(String.format("Unable to %s VM during SharedMountPoint clone phase [%s].", operation, clonePhase));
        }
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_STATUS);
        if (detail == null) {
            return;
        }
        if (FAST_CLONE_FLATTEN_RUNNING.equalsIgnoreCase(detail.getValue())) {
            throw new CloudRuntimeException(String.format("Unable to %s VM while SharedMountPoint clone flatten is running.", operation));
        }
    }

    protected String getFastCloneClonePhase(long vmId) {
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.FAST_CLONE_CLONE_PHASE);
        return detail == null ? null : detail.getValue();
    }

    protected void setFastCloneClonePhase(long vmId, String value) {
        setFastCloneVmDetail(vmId, VmDetailConstants.FAST_CLONE_CLONE_PHASE, value);
    }

    protected void setFastCloneVmDetail(long vmId, String key, String value) {
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(vmId, key);
        if (detail == null) {
            vmInstanceDetailsDao.addDetail(vmId, key, value, false);
        } else {
            detail.setValue(value);
            if (!vmInstanceDetailsDao.update(detail.getId(), detail)) {
                throw new CloudRuntimeException("Unable to persist " + key + " for VM " + vmId);
            }
        }
    }

    protected boolean isFastCloneCloneStable(String phase) {
        return VmDetailConstants.FAST_CLONE_CLONE_READY.equals(phase) || VmDetailConstants.FAST_CLONE_CLONE_PAUSED.equals(phase);
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_VM_UPDATE, eventDescription = "updating clone flatten bandwidth", async = true)
    public void updateVmCloneFlattenBandwidth(long vmId, Integer bandwidth) {
        if (bandwidth == null || bandwidth < 0) {
            throw new InvalidParameterValueException("Flatten bandwidth must be a non-negative integer in MiB/s; zero means unlimited.");
        }
        requireFastCloneBandwidthVm(vmId);
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        if (operation == null || getTrackedFastCloneVolumes(vmId, operation.getValue()).isEmpty()) {
            throw new InvalidParameterValueException("No active SharedMountPoint clone operation exists for this VM.");
        }
        CallContext caller = CallContext.current();
        VmWorkSharedMountPointClone work = new VmWorkSharedMountPointClone(caller.getCallingUserId(), caller.getCallingAccountId(), vmId,
                VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Bandwidth, operation.getValue(), null, null);
        work.setBandwidth(bandwidth);
        try {
            executeFastCloneVmWork(work);
        } catch (Exception e) {
            throw new CloudRuntimeException("Unable to confirm clone flatten bandwidth update. Refresh the VM to check its current operation state.", e);
        }
    }

    protected UserVmVO requireFastCloneBandwidthVm(long vmId) {
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null || vm.getRemoved() != null) {
            throw new InvalidParameterValueException("Clone VM does not exist: " + vmId);
        }
        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, vm);
        if (vm.getHypervisorType() != HypervisorType.KVM || getFastCloneSourcePhase(vmId) != null
                || !isFastCloneCloneStable(getFastCloneClonePhase(vmId)) || !hasPendingFastCloneVolumesForVm(vmId)
                || (vm.getState() != State.Running && vm.getState() != State.Stopped)) {
            throw new InvalidParameterValueException("Bandwidth changes require a ready or paused SharedMountPoint clone VM.");
        }
        return vm;
    }

    protected void orchestrateFastCloneBandwidth(VmWorkSharedMountPointClone work) throws Exception {
        long vmId = work.getVmId();
        UserVmVO vm = requireFastCloneBandwidthVm(vmId);
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        if (work.getBandwidth() == null || work.getBandwidth() < 0 || operation == null
                || !work.getOperationId().equals(operation.getValue())) {
            throw new CloudRuntimeException("Clone operation changed before applying bandwidth.");
        }
        List<VolumeVO> volumes = getTrackedFastCloneVolumes(vmId, work.getOperationId());
        if (volumes.isEmpty()) {
            throw new CloudRuntimeException("No SharedMountPoint clone disks are available for bandwidth changes.");
        }
        Transaction.execute(new TransactionCallbackNoReturn() {
            @Override
            public void doInTransactionWithoutResult(TransactionStatus status) {
                UserVmVO locked = _vmDao.lockRow(vmId, true);
                VMInstanceDetailVO currentOperation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
                if (locked == null || locked.getRemoved() != null || locked.getState() != vm.getState()
                        || currentOperation == null || !work.getOperationId().equals(currentOperation.getValue())
                        || !isFastCloneCloneStable(getFastCloneClonePhase(vmId))) {
                    throw new CloudRuntimeException("Clone VM changed before saving the flatten bandwidth.");
                }
                setFastCloneVmDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH, String.valueOf(work.getBandwidth()));
                setFastCloneVmDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS, "applying");
            }
        });
        try {
            boolean applied = false;
            if (vm.getState() == State.Running) {
                for (VolumeVO volume : volumes) {
                    VolumeDetailVO status = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_FLATTEN_STATUS);
                    if (status != null && FAST_CLONE_FLATTEN_DONE.equals(status.getValue())) {
                        continue;
                    }
                    VolumeDetailVO backing = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_BACKING_PATH);
                    Answer answer = sendSharedMountPointFlattenCommand(volume, "setCloneFlattenBandwidth", backing.getValue());
                    if (answer == null || !answer.getResult()
                            || !("bandwidthApplied".equals(answer.getDetails()) || "bandwidthPending".equals(answer.getDetails()))) {
                        throw new CloudRuntimeException("Unable to verify flatten bandwidth for volume " + volume.getId()
                                + ": " + (answer == null ? "No agent answer" : answer.getDetails()));
                    }
                    applied = applied || "bandwidthApplied".equals(answer.getDetails());
                }
            }
            setFastCloneVmDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS, applied ? "applied" : "pending");
            logger.info("Clone VM [{}] flatten bandwidth set to [{}] MiB/s per disk, active jobs updated: [{}].", vmId, work.getBandwidth(), applied);
        } catch (Exception e) {
            // Speed failures cannot justify cancelling a job, deleting disks or unlocking a failed clone phase.
            setFastCloneVmDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS, "failed");
            logger.warn("Clone VM [{}] bandwidth update is unconfirmed. The requested value is retained for resume/retry.", vmId, e);
            throw e;
        }
    }

    protected List<VolumeVO> getTrackedFastCloneVolumes(long vmId, String operationId) {
        List<VolumeVO> result = new ArrayList<>();
        for (VolumeVO volume : _volsDao.findByInstance(vmId)) {
            VolumeDetailVO role = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_ROLE);
            if (role == null || !FAST_CLONE_ROLE_CLONE.equals(role.getValue())) {
                continue;
            }
            VolumeDetailVO operation = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_OPERATION_ID);
            VolumeDetailVO backing = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_BACKING_PATH);
            if (StringUtils.isBlank(operationId) || operation == null || !operationId.equals(operation.getValue())
                    || backing == null || StringUtils.isBlank(backing.getValue()) || !isSharedMountPointQcow2Volume(volume)
                    || volume.getState() != Volume.State.Ready || StringUtils.isBlank(volume.getPath())) {
                throw new CloudRuntimeException("SharedMountPoint clone disk metadata requires verification: " + volume.getId());
            }
            result.add(volume);
        }
        return result;
    }

    @Override
    public boolean isSharedMountPointClonePowerAllowed(long vmId) {
        if (!isFastCloneCloneStable(getFastCloneClonePhase(vmId))) {
            return false;
        }
        UserVmVO vm = _vmDao.findById(vmId);
        ServiceOfferingVO offering = vm != null ? serviceOfferingDao.findById(vmId, vm.getServiceOfferingId()) : null;
        if (vm == null || vm.getHypervisorType() != HypervisorType.KVM || offering == null || offering.isVolatileVm()) {
            return false;
        }
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        try {
            return operation != null && !getTrackedFastCloneVolumes(vmId, operation.getValue()).isEmpty();
        } catch (CloudRuntimeException e) {
            logger.debug("Clone power operations are blocked for VM [{}]: {}", vmId, e.getMessage());
            return false;
        }
    }

    @Override
    public String prepareSharedMountPointClonePower(long vmId, String operation) {
        UserVmVO vm = _vmDao.findById(vmId);
        if (vm == null || vm.getHypervisorType() != HypervisorType.KVM || getFastCloneSourcePhase(vmId) != null) {
            return null;
        }
        VMInstanceDetailVO operationDetail = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        String phase = getFastCloneClonePhase(vmId);
        if (phase == null && !hasPendingFastCloneVolumesForVm(vmId)) {
            return null;
        }
        if (!isSharedMountPointClonePowerAllowed(vmId) || operationDetail == null
                || (vm.getState() != State.Running && vm.getState() != State.Stopped)) {
            throw new CloudRuntimeException("Clone disk state must be verified before VM power operations. Phase: " + phase);
        }
        String operationId = operationDetail.getValue();
        // Persist the barrier before the first agent request. A lost answer must not resume flatten.
        setFastCloneClonePhase(vmId, VmDetailConstants.FAST_CLONE_CLONE_PAUSING);
        try {
            for (VolumeVO volume : getTrackedFastCloneVolumes(vmId, operationId)) {
                VolumeDetailVO backing = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_BACKING_PATH);
                Answer answer = sendSharedMountPointFlattenCommand(volume, "pauseCloneVolume", backing.getValue());
                if (answer == null || !answer.getResult() || !"paused".equals(answer.getDetails())) {
                    throw new CloudRuntimeException("Unable to confirm clone flatten pause for volume " + volume.getId()
                            + ": " + (answer == null ? "No agent answer" : answer.getDetails()));
                }
                VolumeDetailVO status = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_FLATTEN_STATUS);
                if (status == null || !FAST_CLONE_FLATTEN_DONE.equals(status.getValue())) {
                    setFastCloneVolumeDetail(volume.getId(), FAST_CLONE_FLATTEN_STATUS, FAST_CLONE_FLATTEN_PENDING);
                }
            }
            markFastCloneVmStatus(vmId, FAST_CLONE_FLATTEN_PENDING, operationId);
            setFastCloneClonePhase(vmId, VmDetailConstants.FAST_CLONE_CLONE_TRANSITIONING);
            logger.info("Paused all SharedMountPoint clone disks for VM [{}] before [{}].", vmId, operation);
            return operationId;
        } catch (Exception e) {
            setFastCloneClonePhase(vmId, VmDetailConstants.FAST_CLONE_CLONE_FAILED);
            throw new CloudRuntimeException("Clone flatten pause could not be confirmed. Power operation blocked; preserve all disks.", e);
        }
    }

    @Override
    public void completeSharedMountPointClonePower(long vmId, String token, String operation, boolean succeeded) {
        if (token == null) {
            return;
        }
        VMInstanceDetailVO current = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        if (current == null || !token.equals(current.getValue())) {
            return;
        }
        UserVmVO vm = _vmDao.findById(vmId);
        State expected = "stop".equals(operation) ? State.Stopped : State.Running;
        if (!succeeded || vm == null || vm.getState() != expected
                || !VmDetailConstants.FAST_CLONE_CLONE_TRANSITIONING.equals(getFastCloneClonePhase(vmId))) {
            setFastCloneClonePhase(vmId, VmDetailConstants.FAST_CLONE_CLONE_FAILED);
            logger.warn("Clone VM [{}] power operation [{}] needs reconciliation; flatten remains suspended.", vmId, operation);
            return;
        }
        setFastCloneClonePhase(vmId, expected == State.Stopped ? VmDetailConstants.FAST_CLONE_CLONE_PAUSED : VmDetailConstants.FAST_CLONE_CLONE_READY);
        logger.info("Clone VM [{}] completed [{}]; flatten will resume only on a running VM after disk verification.", vmId, operation);
    }

    protected void cleanupFailedFastCloneVolumes(List<VolumeVO> cloneVolumes) {
        Account caller = CallContext.current().getCallingAccount();
        for (VolumeVO cloneVolume : cloneVolumes) {
            try {
                VolumeVO volume = _volsDao.findById(cloneVolume.getId());
                if (volume == null) {
                    continue;
                }

                clearFastCloneVolumeDetails(volume.getId());
                if (volume.getInstanceId() != null) {
                    clearFastCloneVmStatus(volume.getInstanceId());
                }

                if (volume.getState() == Volume.State.Destroy || volume.getState() == Volume.State.Expunged) {
                    logger.debug("Skipping cleanup of SharedMountPoint clone volume [{}] because it is already in [{}] state.", volume, volume.getState());
                    continue;
                }

                if (volume.getInstanceId() != null) {
                    volumeMgr.destroyVolume(volume);
                    continue;
                }

                Volume result = _volumeService.destroyVolume(volume.getId(), caller, true, true);
                if (result == null) {
                    logger.warn("Failed to expunge unattached SharedMountPoint clone volume [{}] after clone failure.", volume);
                }
            } catch (Exception e) {
                logger.warn("Failed to cleanup clone volume [{}] after SharedMountPoint clone failure.", cloneVolume, e);
            }
        }
    }

    protected boolean flattenOneSharedMountPointFastCloneVolume() {
        markInterruptedClonePowerOperationsFailed();
        boolean recovered = recoverFastCloneSourceOverlayCommit();
        // Queued checks share the same VM queue as start/stop/reboot, including retries.
        boolean queued = queueFastCloneVolumeChecks(FAST_CLONE_FLATTEN_RUNNING);
        queued = queueFastCloneVolumeChecks(FAST_CLONE_FLATTEN_PENDING) || queued;
        return recovered || queued;
    }

    protected boolean recoverFastCloneSourceOverlayCommit() {
        markInterruptedRunningCloneCaptures();
        for (VMInstanceDetailVO detail : vmInstanceDetailsDao.findDetails(VmDetailConstants.FAST_CLONE_SOURCE_PHASE, FAST_CLONE_SOURCE_FAILED, false)) {
            long vmId = detail.getResourceId();
            VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
            if (operation != null && StringUtils.isNotBlank(operation.getValue())
                    && CollectionUtils.isEmpty(fastCloneWorkJobDao.listPendingWorkJobs(VirtualMachine.Type.Instance, vmId))) {
                submitFastCloneVmWork(new VmWorkSharedMountPointClone(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, vmId,
                        VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Recover, operation.getValue(), null, null));
            }
        }
        List<VolumeDetailVO> sourceDetails = volumeDetailsDao.findDetails(FAST_CLONE_ROLE, FAST_CLONE_ROLE_SOURCE, false);
        if (CollectionUtils.isEmpty(sourceDetails)) {
            return false;
        }

        Set<String> operationIds = new LinkedHashSet<>();
        for (VolumeDetailVO sourceDetail : sourceDetails) {
            VolumeDetailVO operationDetail = volumeDetailsDao.findDetail(sourceDetail.getResourceId(), FAST_CLONE_OPERATION_ID);
            if (operationDetail == null || StringUtils.isBlank(operationDetail.getValue())) {
                logger.warn("Found SharedMountPoint clone source volume detail [{}] without operation id. Skipping source overlay recovery.", sourceDetail);
                continue;
            }
            String operationId = operationDetail.getValue();
            if (!hasPendingFastCloneVolumes(operationId)) {
                operationIds.add(operationId);
            }
        }

        boolean recovered = false;
        for (String operationId : operationIds) {
            recovered = tryCommitFastCloneSourceOverlay(operationId) || recovered;
        }

        return recovered;
    }

    private void markInterruptedRunningCloneCaptures() {
        for (String phase : List.of(FAST_CLONE_SOURCE_PREPARING, FAST_CLONE_SOURCE_PREPARED)) {
            for (VMInstanceDetailVO detail : vmInstanceDetailsDao.findDetails(VmDetailConstants.FAST_CLONE_SOURCE_PHASE, phase, false)) {
                long vmId = detail.getResourceId();
                VMInstanceDetailVO capture = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_CAPTURE_JOB);
                if (capture == null || !capture.getValue().matches("[0-9]+")
                        || CollectionUtils.isNotEmpty(fastCloneWorkJobDao.listPendingWorkJobs(VirtualMachine.Type.Instance, vmId))) {
                    continue;
                }
                AsyncJob origin = fastCloneJobManager.getAsyncJob(Long.parseLong(capture.getValue()));
                if (origin != null && origin.getStatus() == JobInfo.Status.IN_PROGRESS) {
                    continue;
                }
                Transaction.execute((TransactionCallback<Void>) status -> {
                    if (_vmDao.lockRow(vmId, true) != null && phase.equals(getFastCloneSourcePhase(vmId))
                            && vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_CAPTURE_JOB) != null) {
                        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
                        if (operation != null && CollectionUtils.isEmpty(volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operation.getValue(), false))) {
                            clearFastCloneVmStatus(vmId);
                        } else {
                            setFastCloneSourcePhase(vmId, FAST_CLONE_SOURCE_FAILED);
                        }
                    }
                    return null;
                });
                if (origin != null && FAST_CLONE_SOURCE_FAILED.equals(getFastCloneSourcePhase(vmId))) {
                    markRunningCloneRecovery(origin.getUuid());
                }
            }
        }
    }

    protected boolean checkOneRunningSharedMountPointFastCloneVolume() {
        return queueFastCloneVolumeChecks(FAST_CLONE_FLATTEN_RUNNING);
    }

    protected void markInterruptedClonePowerOperationsFailed() {
        for (VMInstanceDetailVO detail : vmInstanceDetailsDao.findDetails(VmDetailConstants.FAST_CLONE_BANDWIDTH_STATUS, "applying", false)) {
            long vmId = detail.getResourceId();
            if (CollectionUtils.isEmpty(fastCloneWorkJobDao.listPendingWorkJobs(VirtualMachine.Type.Instance, vmId))) {
                VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
                if (operation != null) {
                    submitFastCloneVmWork(new VmWorkSharedMountPointClone(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, vmId,
                            VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Recover, operation.getValue(), null, null));
                }
            }
        }
        for (String phase : Arrays.asList(VmDetailConstants.FAST_CLONE_CLONE_CHECKING, VmDetailConstants.FAST_CLONE_CLONE_PAUSING,
                VmDetailConstants.FAST_CLONE_CLONE_TRANSITIONING)) {
            for (VMInstanceDetailVO detail : vmInstanceDetailsDao.findDetails(VmDetailConstants.FAST_CLONE_CLONE_PHASE, phase, false)) {
                long vmId = detail.getResourceId();
                if (phase.equals(getFastCloneClonePhase(vmId))
                        && CollectionUtils.isEmpty(fastCloneWorkJobDao.listPendingWorkJobs(VirtualMachine.Type.Instance, vmId))) {
                    VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
                    if (operation != null) {
                        // Recheck inside the queue so a completing power job cannot be overwritten by this scan.
                        submitFastCloneVmWork(new VmWorkSharedMountPointClone(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, vmId,
                                VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Recover, operation.getValue(), null, null));
                    }
                }
            }
        }
    }

    protected boolean queueFastCloneVolumeChecks(String status) {
        boolean queued = false;
        for (VolumeDetailVO detail : volumeDetailsDao.findDetails(FAST_CLONE_FLATTEN_STATUS, status, false)) {
            VolumeVO volume = _volsDao.findById(detail.getResourceId());
            if (volume == null || volume.getInstanceId() == null || !isSharedMountPointQcow2Volume(volume)) {
                continue;
            }
            UserVmVO vm = _vmDao.findById(volume.getInstanceId());
            if (vm == null || vm.getRemoved() != null || (vm.getState() != State.Running && vm.getState() != State.Stopped)) {
                continue;
            }
            String phase = getFastCloneClonePhase(vm.getId());
            if (phase != null && !isFastCloneCloneStable(phase)) {
                continue;
            }
            if (vm.getState() == State.Stopped && VmDetailConstants.FAST_CLONE_CLONE_PAUSED.equals(phase)) {
                continue;
            }
            if (CollectionUtils.isNotEmpty(fastCloneWorkJobDao.listPendingWorkJobs(VirtualMachine.Type.Instance, vm.getId(),
                    VmWorkSharedMountPointClone.class.getName()))) {
                continue;
            }
            VolumeDetailVO operation = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_OPERATION_ID);
            if (operation == null || StringUtils.isBlank(operation.getValue())) {
                continue;
            }
            VmWorkSharedMountPointClone work = new VmWorkSharedMountPointClone(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, vm.getId(),
                    VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Flatten, operation.getValue(), null, null);
            work.setVolumeId(volume.getId());
            submitFastCloneVmWork(work);
            queued = true;
        }
        return queued;
    }

    protected void orchestrateFastCloneVolumeFlatten(VmWorkSharedMountPointClone work) throws Exception {
        long vmId = work.getVmId();
        UserVmVO vm = _vmDao.findById(vmId);
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        String phase = getFastCloneClonePhase(vmId);
        if (vm == null || vm.getRemoved() != null || operation == null || !work.getOperationId().equals(operation.getValue())
                || (phase != null && !isFastCloneCloneStable(phase)) || getFastCloneSourcePhase(vmId) != null
                || (vm.getState() != State.Running && vm.getState() != State.Stopped)) {
            return;
        }
        setFastCloneClonePhase(vmId, VmDetailConstants.FAST_CLONE_CLONE_CHECKING);
        try {
            List<VolumeVO> volumes = getTrackedFastCloneVolumes(vmId, work.getOperationId());
            if (volumes.isEmpty()) {
                throw new CloudRuntimeException("No tracked clone disks remain for VM " + vmId);
            }
            Map<Long, String> answers = new HashMap<>();
            for (VolumeVO volume : volumes) {
                VolumeDetailVO status = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_FLATTEN_STATUS);
                if (status != null && FAST_CLONE_FLATTEN_DONE.equals(status.getValue())) {
                    continue;
                }
                // A stopped VM is checked without changing its backing chain or starting a job.
                if (vm.getState() == State.Running && !Objects.equals(volume.getId(), work.getVolumeId())) {
                    continue;
                }
                VolumeDetailVO backing = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_BACKING_PATH);
                String command = vm.getState() == State.Stopped ? "checkStoppedCloneVolume" : "checkFlattenCloneVolumeManaged";
                Answer answer = sendSharedMountPointFlattenCommand(volume, command, backing.getValue());
                if (answer == null || !answer.getResult()) {
                    throw new CloudRuntimeException(answer == null ? "No clone disk verification answer" : answer.getDetails());
                }
                boolean running = vm.getState() == State.Running && (FAST_CLONE_FLATTEN_RUNNING.equals(answer.getDetails())
                        || StringUtils.startsWith(answer.getDetails(), FAST_CLONE_FLATTEN_RUNNING_DETAIL_PREFIX));
                if (!FAST_CLONE_FLATTENED.equals(answer.getDetails()) && !running
                        && !(vm.getState() == State.Stopped && "paused".equals(answer.getDetails()))) {
                    throw new CloudRuntimeException("Unexpected clone disk verification answer: " + answer.getDetails());
                }
                answers.put(volume.getId(), answer.getDetails());
            }
            // Publish disk completion and VM state together before source cleanup can see independence.
            Transaction.execute(new TransactionCallbackNoReturn() {
                @Override
                public void doInTransactionWithoutResult(TransactionStatus status) {
                    if (_vmDao.lockRow(vmId, true) == null) {
                        throw new CloudRuntimeException("Clone VM disappeared before publishing disk verification.");
                    }
                    VMInstanceDetailVO currentOperation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
                    if (currentOperation == null || !work.getOperationId().equals(currentOperation.getValue())
                            || !VmDetailConstants.FAST_CLONE_CLONE_CHECKING.equals(getFastCloneClonePhase(vmId))) {
                        throw new CloudRuntimeException("Clone operation changed before publishing disk verification.");
                    }
                    for (Map.Entry<Long, String> answer : answers.entrySet()) {
                        long volumeId = answer.getKey();
                        if (FAST_CLONE_FLATTENED.equals(answer.getValue())) {
                            setFastCloneVolumeDetail(volumeId, FAST_CLONE_FLATTEN_STATUS, FAST_CLONE_FLATTEN_DONE);
                            setFastCloneVolumeDetail(volumeId, FAST_CLONE_FLATTEN_PROGRESS, "100.00");
                        } else {
                            setFastCloneVolumeDetail(volumeId, FAST_CLONE_FLATTEN_STATUS,
                                    vm.getState() == State.Running ? FAST_CLONE_FLATTEN_RUNNING : FAST_CLONE_FLATTEN_PENDING);
                            updateSharedMountPointFastCloneFlattenProgress(volumeId, vmId, answer.getValue());
                        }
                    }
                    if (!hasPendingFastCloneVolumesForVm(vmId)) {
                        markFastCloneVmStatus(vmId, FAST_CLONE_FLATTEN_DONE, work.getOperationId());
                        vmInstanceDetailsDao.removeDetail(vmId, VmDetailConstants.FAST_CLONE_CLONE_PHASE);
                    } else {
                        markFastCloneVmStatus(vmId, vm.getState() == State.Running ? FAST_CLONE_FLATTEN_RUNNING : FAST_CLONE_FLATTEN_PENDING,
                                work.getOperationId());
                        setFastCloneClonePhase(vmId, vm.getState() == State.Running
                                ? VmDetailConstants.FAST_CLONE_CLONE_READY : VmDetailConstants.FAST_CLONE_CLONE_PAUSED);
                    }
                }
            });
        } catch (Exception e) {
            setFastCloneClonePhase(vmId, VmDetailConstants.FAST_CLONE_CLONE_FAILED);
            logger.error("Clone VM [{}] requires disk reconciliation. Preserving all backing dependencies.", vmId, e);
            throw e;
        }
        try {
            tryCommitFastCloneSourceOverlay(work.getOperationId());
        } catch (Exception e) {
            logger.warn("Source finalization scheduling will be retried for clone operation [{}].", work.getOperationId(), e);
        }
    }

    protected void finishSharedMountPointFastCloneVolumeFlatten(VolumeVO volume, UserVmVO vm, String operationId) {
        setFastCloneVolumeDetail(volume.getId(), FAST_CLONE_FLATTEN_STATUS, FAST_CLONE_FLATTEN_DONE);
        setFastCloneVolumeDetail(volume.getId(), FAST_CLONE_FLATTEN_PROGRESS, "100.00");
        if (StringUtils.isNotBlank(operationId)) {
            markFastCloneVmStatus(vm.getId(), hasPendingFastCloneVolumesForVm(vm.getId()) ? FAST_CLONE_FLATTEN_PENDING : FAST_CLONE_FLATTEN_DONE, operationId);
        }
        logger.info("Flattened SharedMountPoint clone volume [{}].", volume);
        tryCommitFastCloneSourceOverlay(operationId);
    }

    protected void setFastCloneVolumeDetail(long volumeId, String key, String value) {
        volumeDetailsDao.removeDetail(volumeId, key);
        volumeDetailsDao.addDetail(volumeId, key, value, false);
    }

    protected void setFastCloneVmFlattenProgress(long vmId, String progress) {
        vmInstanceDetailsDao.removeDetail(vmId, FAST_CLONE_FLATTEN_PROGRESS);
        if (StringUtils.isNotBlank(progress)) {
            vmInstanceDetailsDao.addDetail(vmId, FAST_CLONE_FLATTEN_PROGRESS, progress, false);
        }
    }

    protected void updateSharedMountPointFastCloneFlattenProgress(long volumeId, long vmId, String details) {
        String progress = getSharedMountPointFastCloneFlattenProgress(details);
        if (StringUtils.isBlank(progress)) {
            return;
        }
        setFastCloneVolumeDetail(volumeId, FAST_CLONE_FLATTEN_PROGRESS, progress);
        setFastCloneVmFlattenProgress(vmId, progress);
    }

    protected String getSharedMountPointFastCloneFlattenProgress(String details) {
        if (!StringUtils.startsWithIgnoreCase(details, FAST_CLONE_FLATTEN_RUNNING_DETAIL_PREFIX)) {
            return null;
        }
        String progress = StringUtils.trim(StringUtils.substringAfter(details, FAST_CLONE_FLATTEN_RUNNING_DETAIL_PREFIX));
        if (!NumberUtils.isNumber(progress)) {
            return null;
        }
        double progressValue = NumberUtils.toDouble(progress, 0);
        progressValue = Math.max(0, Math.min(100, progressValue));
        return String.format(Locale.ROOT, "%.2f", progressValue);
    }

    protected Answer sendSharedMountPointFlattenCommand(VolumeVO volume, String operation, String backingPath) throws Exception {
        return sendSharedMountPointFlattenCommand(volume, operation, backingPath, null);
    }

    protected Answer sendSharedMountPointFlattenCommand(VolumeVO volume, String operation, String backingPath, String overlayPath) throws Exception {
        return sendSharedMountPointFlattenCommand(volume, operation, backingPath, overlayPath, Collections.emptyMap());
    }

    protected Answer sendSharedMountPointFlattenCommand(VolumeVO volume, String operation, String backingPath, String overlayPath,
            Map<String, String> verificationOptions) throws Exception {
        VolumeInfo volumeInfo = volFactory.getVolume(volume.getId());
        VolumeObjectTO volumeTO = new VolumeObjectTO(volumeInfo);
        if ("checkSourceOverlay".equals(operation) && verificationOptions.containsKey("plannedOverlay")) {
            volumeTO.setPath(overlayPath);
        }
        FlattenSharedMountPointCommand flattenCommand = new FlattenSharedMountPointCommand(volumeTO);
        Map<String, String> options = new HashMap<>();
        options.putAll(verificationOptions);
        options.put("operation", operation);
        options.put("bandwidth", String.valueOf(FlattenSharedMountPointBandwidth.value()));
        if (StringUtils.isNotBlank(backingPath)) {
            options.put("backingPath", backingPath);
        }
        if (StringUtils.isNotBlank(overlayPath)) {
            options.put("overlayPath", overlayPath);
        }
        Long vmId = volume.getInstanceId();
        UserVmVO vm = vmId != null ? _vmDao.findById(vmId) : null;
        Long hostId = vm != null ? getFastCloneHostId(vm) : null;
        boolean managedCloneOperation = Arrays.asList("pauseCloneVolume", "checkStoppedCloneVolume", "checkFlattenCloneVolumeManaged", "setCloneFlattenBandwidth").contains(operation);
        if (managedCloneOperation && (vm == null || (vm.getState() != State.Running && vm.getState() != State.Stopped)
                || (vm.getState() == State.Running && vm.getHostId() == null))) {
            throw new CloudRuntimeException("Clone VM must have a stable state and a current host before disk operations.");
        }
        if (managedCloneOperation) {
            options.put("cloneVmState", vm.getState().name());
            VMInstanceDetailVO bandwidth = vmInstanceDetailsDao.findDetail(vmId, VmDetailConstants.FAST_CLONE_BANDWIDTH);
            if (bandwidth != null) {
                int value = Integer.parseInt(bandwidth.getValue());
                if (value < 0) {
                    throw new CloudRuntimeException("Invalid stored clone flatten bandwidth.");
                }
                options.put("bandwidth", String.valueOf(value));
            }
        }
        if (hostId == null) {
            VolumeDetailVO hostDetail = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_HOST_ID);
            hostId = hostDetail != null ? Long.valueOf(hostDetail.getValue()) : null;
        }
        boolean sourceOperation = "commitSourceOverlayPreserveOverlay".equals(operation) || "cleanupSourceOverlay".equals(operation)
                || "checkSourceOverlay".equals(operation) || "checkUnpreparedCloneSource".equals(operation)
                || "checkLegacyUnpreparedCloneSource".equals(operation) || "checkLegacyCloneSourceWithCandidates".equals(operation);
        if (sourceOperation && (vm == null || (vm.getState() != State.Running && vm.getState() != State.Stopped)
                || (vm.getState() == State.Running && vm.getHostId() == null))) {
            throw new CloudRuntimeException("Source VM must be Running or Stopped before overlay finalization.");
        }
        if (sourceOperation) {
            options.put("sourceVmState", vm.getState().name());
        }
        if (vm != null && (vm.getState() == State.Running || sourceOperation || managedCloneOperation)) {
            options.put("vmName", vm.getInstanceName());
        }
        if (hostId == null) {
            throw new CloudRuntimeException("Unable to find host for SharedMountPoint flatten of volume " + volume);
        }
        flattenCommand.setOptions(options);
        return _agentMgr.send(hostId, flattenCommand);
    }

    protected void reconcileFastCloneSource(long vmId, String operationId) throws Exception {
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        UserVmVO vm = _vmDao.findById(vmId);
        if (operation == null || !operationId.equals(operation.getValue()) || vm == null || vm.getRemoved() != null
                || !FAST_CLONE_SOURCE_FAILED.equals(getFastCloneSourcePhase(vmId))
                || (vm.getState() != State.Running && vm.getState() != State.Stopped)) {
            return;
        }
        List<VolumeVO> sources = getSharedMountPointCloneSourceVolumes(vmId);
        if (sources.isEmpty()) {
            return;
        }
        if (sources.stream().allMatch(volume -> volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_ROLE) == null)) {
            reconcileUnpreparedFastCloneSource(vm, operationId, sources);
            return;
        }
        boolean plannedCapture = vm.getState() == State.Running && vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_CAPTURE_JOB) != null;
        boolean pendingClones = hasPendingFastCloneVolumes(operationId);
        Map<VolumeVO, String> verifiedPaths = new HashMap<>();
        for (VolumeVO volume : sources) {
            VolumeDetailVO role = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_ROLE);
            VolumeDetailVO diskOperation = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_OPERATION_ID);
            VolumeDetailVO backing = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_BACKING_PATH);
            VolumeDetailVO overlay = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_OVERLAY_PATH);
            // Missing preparation metadata cannot prove which disk contains the latest writes.
            if (!isSharedMountPointQcow2Volume(volume) || volume.getState() != Volume.State.Ready
                    || role == null || !FAST_CLONE_ROLE_SOURCE.equals(role.getValue())
                    || diskOperation == null || !operationId.equals(diskOperation.getValue())
                    || backing == null || StringUtils.isBlank(backing.getValue())
                    || overlay == null || StringUtils.isBlank(overlay.getValue())
                    || (!Objects.equals(volume.getPath(), overlay.getValue())
                        && (pendingClones || !Objects.equals(volume.getPath(), backing.getValue())))) {
                throw new CloudRuntimeException("Incomplete or inconsistent prepared clone metadata for source volume " + volume.getId());
            }
            Answer answer = plannedCapture
                    ? sendSharedMountPointFlattenCommand(volume, "checkSourceOverlay", backing.getValue(), overlay.getValue(), Map.of("plannedOverlay", "true"))
                    : sendSharedMountPointFlattenCommand(volume, "checkSourceOverlay", backing.getValue(), overlay.getValue());
            // Require an explicit read-only verification result, including with older agents.
            if (answer == null || !answer.getResult()) {
                throw new CloudRuntimeException("Prepared source verification failed for volume " + volume.getId() + ": "
                        + (answer == null ? "No agent answer" : answer.getDetails()));
            }
            if ("sourceCommitted".equals(answer.getDetails()) && !pendingClones) {
                verifiedPaths.put(volume, backing.getValue());
            } else if (!"sourceVerified".equals(answer.getDetails())) {
                throw new CloudRuntimeException("Unexpected prepared source verification result for volume " + volume.getId() + ": " + answer.getDetails());
            } else if (plannedCapture) {
                verifiedPaths.put(volume, overlay.getValue());
            }
        }
        // Reconcile lost pivot acknowledgements only after every source disk has been verified.
        for (Map.Entry<VolumeVO, String> entry : verifiedPaths.entrySet()) {
            entry.getKey().setPath(entry.getValue());
            if (!_volsDao.update(entry.getKey().getId(), entry.getKey())) {
                throw new CloudRuntimeException("Unable to reconcile committed source disk " + entry.getKey().getId());
            }
        }
        setFastCloneSourcePhase(vmId, VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY);
        logger.info("Verified all source disks for clone operation [{}] on VM [{}]; restored the ready phase.", operationId, vmId);
    }

    protected void reconcileUnpreparedFastCloneSource(UserVmVO vm, String operationId, List<VolumeVO> sources) throws Exception {
        // Prefer the original preparation manifest; old failed operations may predate durable jobs.
        SearchCriteria<VmWorkJobVO> criteria = fastCloneWorkJobDao.createSearchCriteria();
        criteria.addAnd("vmInstanceId", SearchCriteria.Op.EQ, vm.getId());
        criteria.addAnd("cmd", SearchCriteria.Op.EQ, VmWorkSharedMountPointClone.class.getName());
        VmWorkSharedMountPointClone preparation = null;
        for (VmWorkJobVO job : fastCloneWorkJobDao.search(criteria, null)) {
            VmWorkSharedMountPointClone work = VmWorkSerializer.deserialize(VmWorkSharedMountPointClone.class, job.getCmdInfo());
            if (work != null && operationId.equals(work.getOperationId()) && work.getOperation() == VmWorkSharedMountPointClone.Operation.Prepare) {
                if (job.getStatus() == JobInfo.Status.IN_PROGRESS || preparation != null) {
                    throw new CloudRuntimeException("Clone preparation is still running or multiple preparation jobs exist.");
                }
                preparation = work;
            }
        }
        boolean legacyRecovery = preparation == null || CollectionUtils.isEmpty(preparation.getVolumeCloneSpecs());
        if (legacyRecovery) {
            preparation = reconstructUnpreparedFastCloneSource(vm, operationId, sources);
        }
        if (CollectionUtils.isNotEmpty(volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operationId, false))) {
            throw new CloudRuntimeException("Clone volume metadata still exists for operation " + operationId);
        }
        if (preparation.getVolumeCloneSpecs().stream().map(VolumeCloneSpec::getCloneVolumeId).distinct().count()
                != preparation.getVolumeCloneSpecs().size()) {
            throw new CloudRuntimeException("Duplicate candidate IDs in clone recovery manifest.");
        }
        Set<Long> sourceIds = sources.stream().map(VolumeVO::getId).collect(Collectors.toSet());
        Set<Long> plannedIds = preparation.getVolumeCloneSpecs().stream().map(VolumeCloneSpec::getSourceVolumeId).collect(Collectors.toSet());
        if (!sourceIds.equals(plannedIds)) {
            throw new CloudRuntimeException("Source disk set differs from the clone preparation manifest.");
        }
        Map<Long, FastCloneRecoveryPaths> verifiedPaths = new HashMap<>();
        Set<String> independentPaths = new LinkedHashSet<>();
        for (VolumeVO source : sources) {
            FastCloneRecoveryPaths paths = getUnpreparedCloneVerificationPaths(source, operationId, preparation);
            verifiedPaths.put(source.getId(), paths);
            independentPaths.addAll(paths.independent);
        }
        for (VolumeVO source : sources) {
            FastCloneRecoveryPaths paths = verifiedPaths.get(source.getId());
            String verificationCommand = legacyRecovery ? "checkLegacyUnpreparedCloneSource" : "checkUnpreparedCloneSource";
            String expectedAnswer = legacyRecovery ? "legacyUnpreparedSourceVerified" : "unpreparedSourceVerified";
            Map<String, String> verificationOptions = new HashMap<>();
            verificationOptions.put("absentPaths", new Gson().toJson(paths.absent));
            if (!independentPaths.isEmpty()) {
                // A distinct operation/acknowledgement prevents older agents from skipping independence checks.
                verificationCommand = "checkLegacyCloneSourceWithCandidates";
                expectedAnswer = "legacySourceCandidatesVerified";
                verificationOptions.put("independentPaths", new Gson().toJson(independentPaths));
            }
            Answer answer = sendSharedMountPointFlattenCommand(source, verificationCommand, null, null, verificationOptions);
            if (answer == null || !answer.getResult() || !expectedAnswer.equals(answer.getDetails())) {
                logger.warn("Clone operation [{}], source volume [{}] remains blocked: [{}].", operationId, source.getId(),
                        answer == null ? "No agent answer" : answer.getDetails());
                throw new CloudRuntimeException("Source verification failed for volume " + source.getId() + ": "
                        + (answer == null ? "No agent answer" : answer.getDetails()));
            }
        }
        // All commands are read-only. Preserve files and allocated clone records for separate cleanup.
        final VmWorkSharedMountPointClone verifiedPreparation = preparation;
        Transaction.execute(new TransactionCallbackNoReturn() {
            @Override
            public void doInTransactionWithoutResult(TransactionStatus status) {
                UserVmVO current = _vmDao.lockRow(vm.getId(), true);
                VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vm.getId(), FAST_CLONE_OPERATION_ID);
                if (current == null || current.getRemoved() != null || current.getState() != vm.getState()
                        || !Objects.equals(current.getHostId(), vm.getHostId())
                        || operation == null || !operationId.equals(operation.getValue())
                        || !FAST_CLONE_SOURCE_FAILED.equals(getFastCloneSourcePhase(vm.getId()))) {
                    throw new CloudRuntimeException("Source VM changed during failed clone verification.");
                }
                // Both durable and reconstructed manifests must still match after agent verification.
                Set<Long> volumeIds = new java.util.TreeSet<>();
                for (VolumeCloneSpec spec : verifiedPreparation.getVolumeCloneSpecs()) {
                    volumeIds.add(spec.getSourceVolumeId());
                    volumeIds.add(spec.getCloneVolumeId());
                }
                for (Long volumeId : volumeIds) {
                    lockFastCloneRecoveryVolume(volumeId);
                }
                List<VolumeVO> currentSources = getSharedMountPointCloneSourceVolumes(vm.getId());
                if (!sourceIds.equals(currentSources.stream().map(VolumeVO::getId).collect(Collectors.toSet()))) {
                    throw new CloudRuntimeException("Source disk set changed during clone recovery.");
                }
                VmWorkSharedMountPointClone checked = legacyRecovery
                        ? reconstructUnpreparedFastCloneSource(current, operationId, currentSources) : verifiedPreparation;
                verifyFastCloneRecoveryPlanUnchanged(verifiedPreparation, checked);
                for (VolumeVO source : currentSources) {
                    FastCloneRecoveryPaths paths = getUnpreparedCloneVerificationPaths(source, operationId, checked);
                    if (!paths.sameAs(verifiedPaths.get(source.getId()))) {
                        throw new CloudRuntimeException("Clone file verification requirements changed for source volume " + source.getId());
                    }
                }
                clearFastCloneVmStatus(vm.getId());
            }
        });
        logger.info("Cleared failed clone state for VM [{}], operation [{}]: original disks verified; candidate files are absent or detached and independent.", vm.getId(), operationId);
    }

    protected VolumeVO lockFastCloneRecoveryVolume(long volumeId) {
        SearchCriteria<VolumeVO> criteria = _volsDao.createSearchCriteria();
        criteria.addAnd("id", SearchCriteria.Op.EQ, volumeId);
        // lockRow excludes removed rows. Deleted candidates must be locked and reread as well.
        List<VolumeVO> volumes = _volsDao.searchIncludingRemoved(criteria, null, true, false);
        if (volumes.size() != 1) {
            throw new CloudRuntimeException("Volume disappeared during clone recovery: " + volumeId);
        }
        return volumes.get(0);
    }

    protected enum FastCloneRecoveryCheck { ABSENT, INDEPENDENT }

    protected static class FastCloneRecoveryPaths {
        final Set<String> absent = new LinkedHashSet<>();
        final Set<String> independent = new LinkedHashSet<>();

        boolean sameAs(FastCloneRecoveryPaths other) {
            return other != null && absent.equals(other.absent) && independent.equals(other.independent);
        }
    }

    protected FastCloneRecoveryPaths getUnpreparedCloneVerificationPaths(VolumeVO source, String operationId,
            VmWorkSharedMountPointClone preparation) {
        if (!isSharedMountPointQcow2Volume(source) || source.getState() != Volume.State.Ready || source.getRemoved() != null
                || !Objects.equals(source.getInstanceId(), preparation.getVmId())
                || !Objects.equals(source.getPoolId(), preparation.getPoolId())
                || volumeDetailsDao.listDetails(source.getId()).stream().anyMatch(detail -> detail.getName().startsWith("clone.fast."))) {
            throw new CloudRuntimeException("Source disk metadata is not safe for recovery: " + source.getId());
        }
        FastCloneRecoveryPaths paths = new FastCloneRecoveryPaths();
        for (VolumeCloneSpec spec : preparation.getVolumeCloneSpecs()) {
            if (spec.getSourceVolumeId() != source.getId()) {
                continue;
            }
            VolumeVO clone = _volsDao.findByIdIncludingRemoved(spec.getCloneVolumeId());
            if (clone == null || !Objects.equals(source.getPath(), spec.getSourceVolumePath())
                    || source.getSize() != spec.getSize()
                    || !getFastCloneSourceOverlayPath(source, operationId).equals(spec.getSourceOverlayPath())) {
                throw new CloudRuntimeException("Clone preparation paths or ownership changed for volume " + spec.getCloneVolumeId());
            }
            FastCloneRecoveryCheck check = classifyFastCloneRecoveryCandidate(source, clone);
            String clonePath = clone.getPath() == null ? clone.getUuid() : clone.getPath();
            if (!Objects.equals(clonePath, spec.getCloneVolumePath())) {
                throw new CloudRuntimeException("Clone preparation path changed for volume " + spec.getCloneVolumeId());
            }
            paths.absent.add(spec.getSourceOverlayPath());
            if (check == FastCloneRecoveryCheck.INDEPENDENT) {
                paths.independent.add(clonePath);
            } else {
                paths.absent.add(clonePath);
            }
            if (check == FastCloneRecoveryCheck.ABSENT || !Objects.equals(clonePath, clone.getUuid())) {
                paths.absent.add(clone.getUuid());
            }
        }
        if (paths.absent.isEmpty()) {
            throw new CloudRuntimeException("No source overlay path planned for volume " + source.getId());
        }
        return paths;
    }

    /** Classify by lifecycle AND physical location. No state alone proves that a disk is safe. */
    protected FastCloneRecoveryCheck classifyFastCloneRecoveryCandidate(VolumeVO source, VolumeVO clone) {
        boolean identityMatches = StringUtils.isNotBlank(clone.getUuid()) && clone.getVolumeType() == source.getVolumeType()
                && clone.getAccountId() == source.getAccountId() && clone.getDataCenterId() == source.getDataCenterId()
                && clone.getCreated() != null && source.getCreated() != null && clone.getCreated().after(source.getCreated());
        boolean noLocation = clone.getPoolId() == null && clone.getPath() == null && clone.getInstanceId() == null;
        boolean localLocation = Objects.equals(clone.getPoolId(), source.getPoolId()) && StringUtils.isNotBlank(clone.getPath());
        boolean deleted = clone.getRemoved() != null
                && (clone.getState() == Volume.State.Destroy || clone.getState() == Volume.State.Expunged);
        if (identityMatches) {
            // Includes allocations deleted before provisioning (Destroy/Expunged with no location).
            // Keep the UUID in the agent request; null DB fields are not evidence of file absence.
            if (noLocation && ((clone.getState() == Volume.State.Allocated && clone.getRemoved() == null
                    && Objects.equals(clone.getSize(), source.getSize())
                    && Objects.equals(clone.getDiskOfferingId(), source.getDiskOfferingId())) || deleted)
                    && volumeDetailsDao.listDetails(clone.getId()).stream().noneMatch(detail -> detail.getName().startsWith("clone.fast."))) {
                return FastCloneRecoveryCheck.ABSENT;
            }
            // Destroy can be restored: require detachment and actual absence, never treat it as Expunged.
            // An Expunged row may retain historical VM ownership, but its physical paths still need checking.
            if (deleted && localLocation && (clone.getInstanceId() == null || clone.getState() == Volume.State.Expunged)) {
                return FastCloneRecoveryCheck.ABSENT;
            }
            if (clone.getState() == Volume.State.Ready && clone.getRemoved() == null && clone.getInstanceId() == null && localLocation) {
                return FastCloneRecoveryCheck.INDEPENDENT;
            }
        }
        throw new CloudRuntimeException("Cannot verify clone candidate " + clone.getId() + " for source volume " + source.getId()
                + " (state=" + clone.getState() + ", removed=" + clone.getRemoved() + ", vm=" + clone.getInstanceId()
                + ", pool=" + clone.getPoolId() + ", path=" + clone.getPath() + "). Candidate is active, incomplete, or inconsistent.");
    }

    protected String getLegacyCloneCandidatePath(VolumeVO source, VolumeVO clone) {
        classifyFastCloneRecoveryCandidate(source, clone);
        return clone.getPath() == null ? clone.getUuid() : clone.getPath();
    }

    protected void verifyFastCloneRecoveryPlanUnchanged(VmWorkSharedMountPointClone verified, VmWorkSharedMountPointClone current) {
        Map<Long, VolumeCloneSpec> currentSpecs = current.getVolumeCloneSpecs().stream()
                .collect(Collectors.toMap(VolumeCloneSpec::getCloneVolumeId, spec -> spec));
        if (currentSpecs.size() != verified.getVolumeCloneSpecs().size()
                || !Objects.equals(current.getPoolId(), verified.getPoolId())
                || CollectionUtils.isNotEmpty(volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, verified.getOperationId(), false))) {
            throw new CloudRuntimeException("Legacy clone disk set changed during source verification.");
        }
        for (VolumeCloneSpec spec : verified.getVolumeCloneSpecs()) {
            VolumeCloneSpec currentSpec = currentSpecs.get(spec.getCloneVolumeId());
            if (currentSpec == null || currentSpec.getSourceVolumeId() != spec.getSourceVolumeId()
                    || !Objects.equals(currentSpec.getSourceVolumePath(), spec.getSourceVolumePath())
                    || !Objects.equals(currentSpec.getSourceOverlayPath(), spec.getSourceOverlayPath())
                    || !Objects.equals(currentSpec.getCloneVolumePath(), spec.getCloneVolumePath())
                    || currentSpec.getSize() != spec.getSize()) {
                throw new CloudRuntimeException("Legacy clone metadata changed during verification of source volume "
                        + spec.getSourceVolumeId() + ", candidate " + spec.getCloneVolumeId());
            }
        }
    }

    /** Conservative recovery of all source disks without a durable preparation manifest. */
    protected VmWorkSharedMountPointClone reconstructUnpreparedFastCloneSource(UserVmVO vm, String operationId,
            List<VolumeVO> sources) {
        if (vm.getState() != State.Running || CollectionUtils.isEmpty(sources)
                || sources.stream().filter(volume -> volume.getVolumeType() == Volume.Type.ROOT).count() != 1) {
            throw new CloudRuntimeException("Missing preparation manifest: legacy recovery requires a running VM with one ROOT and optional DATA volumes.");
        }
        if (CollectionUtils.isNotEmpty(vmInstanceDetailsDao.findDetails(FAST_CLONE_SOURCE_VM_ID, String.valueOf(vm.getId()), false))) {
            throw new CloudRuntimeException("Missing preparation manifest: a clone VM still references this source.");
        }
        Long poolId = sources.get(0).getPoolId();
        Set<Long> sourceIds = new HashSet<>();
        Set<Long> cloneIds = new HashSet<>();
        List<VolumeCloneSpec> specs = new ArrayList<>();
        for (VolumeVO source : sources) {
            if (!sourceIds.add(source.getId())
                    || (source.getVolumeType() != Volume.Type.ROOT && source.getVolumeType() != Volume.Type.DATADISK)
                    || !Objects.equals(source.getInstanceId(), vm.getId()) || source.getRemoved() != null
                    || source.getState() != Volume.State.Ready || !isSharedMountPointQcow2Volume(source)
                    || !Objects.equals(source.getPath(), source.getUuid()) || StringUtils.isBlank(source.getUuid())
                    || poolId == null || !Objects.equals(source.getPoolId(), poolId) || StringUtils.isBlank(source.getName())
                    || volumeDetailsDao.listDetails(source.getId()).stream().anyMatch(detail -> detail.getName().startsWith("clone.fast."))) {
                throw new CloudRuntimeException("Missing preparation manifest: original disk cannot be verified: " + source.getId());
            }
            // The lost manifest cannot identify one attempt by name. Verify every matching candidate
            // instead of selecting the newest or assuming there is only one attempt per source disk.
            // Retain every candidate: prove unused/deleted files absent and detached Ready disks independent.
            SearchCriteria<VolumeVO> criteria = _volsDao.createSearchCriteria();
            criteria.addAnd("accountId", SearchCriteria.Op.EQ, source.getAccountId());
            criteria.addAnd("dataCenterId", SearchCriteria.Op.EQ, source.getDataCenterId());
            List<VolumeVO> candidates = _volsDao.searchIncludingRemoved(criteria, null, null, false).stream()
                    .filter(volume -> volume.getId() != source.getId() && volume.getName() != null
                            && volume.getName().endsWith("-" + source.getName()))
                    .collect(Collectors.toList());
            if (candidates.isEmpty()) {
                throw new CloudRuntimeException("Missing preparation manifest: no clone allocation found for source volume " + source.getId());
            }
            for (VolumeVO clone : candidates) {
                String clonePath = getLegacyCloneCandidatePath(source, clone);
                if (!cloneIds.add(clone.getId())) {
                    throw new CloudRuntimeException("Clone allocation matches multiple source volumes: " + clone.getId());
                }
                specs.add(new VolumeCloneSpec(source.getId(), source.getPath(), getFastCloneSourceOverlayPath(source, operationId),
                        clone.getId(), clonePath, source.getSize()));
            }
            logger.info("Verifying legacy failed clone [{}] for VM [{}], source [{}], candidate volumes [{}].",
                    operationId, vm.getId(), source.getId(), candidates.stream().map(VolumeVO::getId).collect(Collectors.toList()));
        }
        return new VmWorkSharedMountPointClone(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, vm.getId(), VM_WORK_JOB_HANDLER,
                VmWorkSharedMountPointClone.Operation.Prepare, operationId, poolId, specs);
    }

    protected boolean tryCommitFastCloneSourceOverlay(String operationId) {
        if (StringUtils.isBlank(operationId) || hasPendingFastCloneVolumes(operationId)) {
            return false;
        }
        Set<Long> sourceVmIds = new HashSet<>();
        List<VolumeDetailVO> operationDetails = volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operationId, false);
        for (VolumeDetailVO operationDetail : operationDetails) {
            long volumeId = operationDetail.getResourceId();
            VolumeDetailVO role = volumeDetailsDao.findDetail(volumeId, FAST_CLONE_ROLE);
            if (role == null || !FAST_CLONE_ROLE_SOURCE.equals(role.getValue())) {
                continue;
            }
            VolumeVO sourceVolume = _volsDao.findById(volumeId);
            if (sourceVolume == null || sourceVolume.getInstanceId() == null) {
                logger.warn("Preserving clone operation [{}]: source volume [{}] has no active VM.", operationId, volumeId);
                return false;
            }
            sourceVmIds.add(sourceVolume.getInstanceId());
        }
        if (sourceVmIds.size() != 1) {
            return false;
        }
        long vmId = sourceVmIds.iterator().next();
        String phase = getFastCloneSourcePhase(vmId);
        if (phase != null && !VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY.equals(phase) && !FAST_CLONE_SOURCE_COMMITTING.equals(phase)) {
            return false;
        }
        if (CollectionUtils.isNotEmpty(fastCloneWorkJobDao.listPendingWorkJobs(VirtualMachine.Type.Instance, vmId, VmWorkSharedMountPointClone.class.getName()))) {
            return false;
        }
        submitFastCloneVmWork(new VmWorkSharedMountPointClone(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, vmId,
                VM_WORK_JOB_HANDLER, VmWorkSharedMountPointClone.Operation.Commit, operationId, null, null));
        return true;
    }

    protected void orchestrateFastCloneSourceCommit(long vmId, String operationId) throws Exception {
        UserVmVO vm = _vmDao.findById(vmId);
        VMInstanceDetailVO operation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
        String phase = getFastCloneSourcePhase(vmId);
        if (vm == null || vm.getRemoved() != null || operation == null || !operationId.equals(operation.getValue())
                || (phase != null && !VmDetailConstants.FAST_CLONE_SOURCE_PHASE_READY.equals(phase) && !FAST_CLONE_SOURCE_COMMITTING.equals(phase))
                || hasPendingFastCloneVolumes(operationId)) {
            return;
        }
        if (vm.getState() != State.Running && vm.getState() != State.Stopped) {
            logger.info("Deferring source overlay finalization for VM [{}] in state [{}].", vmId, vm.getState());
            return;
        }
        setFastCloneSourcePhase(vmId, FAST_CLONE_SOURCE_COMMITTING);
        VMInstanceDetailVO capture = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_CAPTURE_JOB);
        try {
            List<Long> sourceIds = new ArrayList<>();
            for (VolumeDetailVO detail : volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operationId, false)) {
                VolumeDetailVO role = volumeDetailsDao.findDetail(detail.getResourceId(), FAST_CLONE_ROLE);
                if (role == null || !FAST_CLONE_ROLE_SOURCE.equals(role.getValue())) {
                    continue;
                }
                VolumeVO volume = _volsDao.findById(detail.getResourceId());
                VolumeDetailVO backing = volumeDetailsDao.findDetail(detail.getResourceId(), FAST_CLONE_BACKING_PATH);
                VolumeDetailVO overlay = volumeDetailsDao.findDetail(detail.getResourceId(), FAST_CLONE_OVERLAY_PATH);
                if (volume == null || !Objects.equals(volume.getInstanceId(), vmId) || volume.getState() != Volume.State.Ready
                        || backing == null || StringUtils.isBlank(backing.getValue()) || overlay == null || StringUtils.isBlank(overlay.getValue())) {
                    throw new CloudRuntimeException("Incomplete source disk metadata for clone operation " + operationId);
                }
                sourceIds.add(volume.getId());
                if (Objects.equals(volume.getPath(), overlay.getValue())) {
                    requireSuccessfulFastCloneAnswer(sendSharedMountPointFlattenCommand(volume, "commitSourceOverlayPreserveOverlay", backing.getValue()));
                    volume.setPath(backing.getValue());
                    if (!_volsDao.update(volume.getId(), volume)) {
                        throw new CloudRuntimeException("Unable to restore source volume path: " + volume.getId());
                    }
                } else if (!Objects.equals(volume.getPath(), backing.getValue())) {
                    throw new CloudRuntimeException("Source volume path changed during clone finalization: " + volume.getId());
                }
                // Keep the overlay until the DB points to the committed base, including on lost answers.
                requireSuccessfulFastCloneAnswer(sendSharedMountPointFlattenCommand(volume, "cleanupSourceOverlay", backing.getValue(), overlay.getValue()));
            }
            if (sourceIds.isEmpty()) {
                throw new CloudRuntimeException("No source disks found for clone finalization " + operationId);
            }
            Transaction.execute(new TransactionCallbackNoReturn() {
                @Override
                public void doInTransactionWithoutResult(TransactionStatus status) {
                    for (Long volumeId : sourceIds) {
                        clearFastCloneVolumeDetails(volumeId);
                    }
                    clearFastCloneVmStatus(vmId);
                    clearCompletedFastCloneCloneDetails(operationId);
                }
            });
            if (capture != null && capture.getValue().matches("[0-9]+") && storageOperations != null) {
                AsyncJob origin = fastCloneJobManager.getAsyncJob(Long.parseLong(capture.getValue()));
                if (origin != null && origin.getStatus() == JobInfo.Status.FAILED) {
                    storageOperations.complete(origin.getUuid(), com.cloud.vm.VmStorageOperationVO.Phase.FAILED, "SOURCE_RETAINED");
                }
            }
        } catch (Exception e) {
            setFastCloneSourcePhase(vmId, FAST_CLONE_SOURCE_FAILED);
            logger.error("Source overlay finalization failed for VM [{}], operation [{}]. Power operations remain blocked; reconcile the disk state before retrying.", vmId, operationId, e);
            recordFastCloneSourceCommitFailure(vm, operationId, e);
            throw e;
        }
    }

    protected void recordFastCloneSourceCommitFailure(UserVmVO vm, String operationId, Exception failure) {
        // Finalization runs after the clone API completes, outside its action-event interceptor.
        try {
            ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, vm.getAccountId(), com.cloud.event.EventVO.LEVEL_ERROR,
                    EventTypes.EVENT_VM_CLONE, true,
                    StringUtils.abbreviate("Clone source disk finalization failed for VM " + vm.getUuid()
                            + " (operation " + operationId + "): " + getCloneFailureMessage(failure), 1024),
                    vm.getId(), ApiCommandResourceType.VirtualMachine.toString(), 0);
        } catch (RuntimeException eventFailure) {
            logger.warn("Unable to record clone finalization failure event for VM [{}].", vm.getId(), eventFailure);
        }
    }

    protected void requireSuccessfulFastCloneAnswer(Answer answer) {
        if (answer == null || !answer.getResult()) {
            throw new CloudRuntimeException(answer == null ? "No answer from KVM agent during source overlay finalization." : answer.getDetails());
        }
    }

    protected boolean hasPendingFastCloneVolumes(String operationId) {
        List<VolumeDetailVO> operationDetails = volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operationId, false);
        for (VolumeDetailVO operationDetail : operationDetails) {
            long volumeId = operationDetail.getResourceId();
            VolumeDetailVO role = volumeDetailsDao.findDetail(volumeId, FAST_CLONE_ROLE);
            VolumeDetailVO status = volumeDetailsDao.findDetail(volumeId, FAST_CLONE_FLATTEN_STATUS);
            if (role != null && FAST_CLONE_ROLE_CLONE.equals(role.getValue())
                    && (status == null || !FAST_CLONE_FLATTEN_DONE.equals(status.getValue()))) {
                VolumeVO volume = _volsDao.findByIdIncludingRemoved(volumeId);
                if (volume != null && volume.getState() == Volume.State.Expunged) {
                    continue;
                }
                // Destroyed VMs, detached disks and missing records do not prove the backing dependency is gone.
                return true;
            }
        }
        return false;
    }

    protected boolean hasPendingFastCloneVolumesForVm(long vmId) {
        List<VolumeVO> volumes = _volsDao.findByInstance(vmId);
        if (CollectionUtils.isEmpty(volumes)) {
            return false;
        }
        for (VolumeVO volume : volumes) {
            VolumeDetailVO role = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_ROLE);
            VolumeDetailVO status = volumeDetailsDao.findDetail(volume.getId(), FAST_CLONE_FLATTEN_STATUS);
            if (role != null && FAST_CLONE_ROLE_CLONE.equals(role.getValue())
                    && (status == null || !FAST_CLONE_FLATTEN_DONE.equals(status.getValue()))) {
                return true;
            }
        }
        return false;
    }

    protected void clearCompletedFastCloneCloneDetails(String operationId) {
        List<VolumeDetailVO> operationDetails = volumeDetailsDao.findDetails(FAST_CLONE_OPERATION_ID, operationId, false);
        Set<Long> vmIds = new HashSet<>();
        for (VolumeDetailVO operationDetail : operationDetails) {
            long volumeId = operationDetail.getResourceId();
            VolumeVO volume = _volsDao.findById(volumeId);
            if (volume != null && volume.getInstanceId() != null) {
                _vmDao.lockRow(volume.getInstanceId(), true);
                vmIds.add(volume.getInstanceId());
            }
            VolumeDetailVO currentOperation = volumeDetailsDao.findDetail(volumeId, FAST_CLONE_OPERATION_ID);
            if (currentOperation != null && operationId.equals(currentOperation.getValue())) {
                clearFastCloneVolumeDetails(volumeId);
            }
        }
        for (Long vmId : vmIds) {
            VMInstanceDetailVO currentOperation = vmInstanceDetailsDao.findDetail(vmId, FAST_CLONE_OPERATION_ID);
            if (currentOperation != null && operationId.equals(currentOperation.getValue())) {
                clearFastCloneVmStatus(vmId);
            }
        }
    }

    protected void clearFastCloneVolumeDetails(long volumeId) {
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_ROLE);
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_OPERATION_ID);
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_BACKING_PATH);
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_OVERLAY_PATH);
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_FLATTEN_STATUS);
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_FLATTEN_PROGRESS);
        volumeDetailsDao.removeDetail(volumeId, FAST_CLONE_HOST_ID);
    }

    public UserVm createCloneVM(CloneVMCmd cmd, Long rootVolumeId) throws ConcurrentOperationException, ResourceAllocationException, InsufficientCapacityException, ResourceUnavailableException {
        //network configurations and check, then create the template
        UserVm curVm = cmd.getTargetVM();
        // check if host is available
        Long hostId = cmd.getTargetHostId() == null ? getFastCloneHostId(curVm) : cmd.getTargetHostId();
        getDestinationHost(hostId, true, false, false);
        Long zoneId = curVm.getDataCenterId();
        DataCenter dataCenter = _entityMgr.findById(DataCenter.class, zoneId);
        Map<String, String> customParameters = getCloneVmCustomParameters(curVm.getId());
        String keyboard = customParameters.get(VmDetailConstants.KEYBOARD);
        Long size = null; // mutual exclusive with disk offering id
        Long cloneRootOfferingId = null;
        if (rootVolumeId != null) {
            customParameters.put("volumeId", String.valueOf(rootVolumeId));
            VolumeVO vol = _volsDao.findById(rootVolumeId);
            if (vol == null || vol.getInstanceId() != null || vol.getState() != Volume.State.Ready || vol.getAccountId() != curVm.getAccountId()) {
                throw new CloudRuntimeException("Clone ROOT must be a new unattached Ready volume owned by the source account");
            }
            com.cloud.storage.VolumeAllocationClone.requireReusableRoot(volumeDetailsDao.listDetailsKeyPairs(vol.getId()),
                    allocationDetailsDao.listDetailsKeyPairs(vol.getDiskOfferingId()), vol.getFormat().toString(), vol.getSize());
            if (cmd.getTargetHostId() != null) {
                cloneRootOfferingId = vol.getDiskOfferingId();
            }
            size = vol.getSize();
            customParameters.put(VmDetailConstants.ROOT_DISK_SIZE, String.valueOf(size / GiB_TO_BYTES));
        }
        HypervisorType hypervisorType = curVm.getHypervisorType();
        Account curAccount = _accountDao.findById(curVm.getAccountId());
        String ipv6Address = null;
        String macAddress = null;
        IpAddresses addr = new IpAddresses(null, ipv6Address, macAddress);
        long serviceOfferingId = curVm.getServiceOfferingId();
        ServiceOfferingVO serviceOffering = serviceOfferingDao.findById(curVm.getId(), serviceOfferingId);
        ServiceOfferingVO baseOffering = serviceOfferingDao.findById(serviceOfferingId);

        if (!baseOffering.isDynamic() || baseOffering.getCpu() != null) {
            customParameters.remove(UsageEventVO.DynamicParameters.cpuNumber.name());
        }
        if (!baseOffering.isCustomCpuSpeedSupported()) {
            customParameters.remove(UsageEventVO.DynamicParameters.cpuSpeed.name());
        }
        if (!baseOffering.isDynamic() || baseOffering.getRamSize() != null) {
            customParameters.remove(UsageEventVO.DynamicParameters.memory.name());
        }

        List<SecurityGroupVO> securityGroupList = _securityGroupMgr.getSecurityGroupsForVm(curVm.getId());
        List<Long> securityGroupIdList = securityGroupList.stream().map(SecurityGroupVO::getId).collect(Collectors.toList());
        String name = cmd.getName();
        String displayName = cmd.getName();
        String userData = curVm.getUserData();
        // String sshKeyPair = null;
        Map<Long, IpAddresses> ipToNetoworkMap = null; // Since we've specified Ip
        boolean isDisplayVM = curVm.isDisplayVm();
        boolean dynamicScalingEnabled = curVm.isDynamicallyScalable();
        VMTemplateVO templateVo = createDefaultDummyVmImportTemplates();
        VirtualMachineTemplate template = _entityMgr.findByIdIncludingRemoved(VirtualMachineTemplate.class, templateVo.getId());
        if (template == null) {
            throw new CloudRuntimeException("the temporary template is not created, server error, contact your sys admin");
        }
        List<Long> networkIds = _networkModel.listNetworksUsedByVm(curVm.getId());
        String group = null;
        InstanceGroupVO groupVo = getGroupForVm(cmd.getId());
        if (groupVo != null) {
            group = groupVo.getName();
        }
        UserVm vmResult = null;
        List<Long> affinityGroupIdList = _affinityGroupDao.findByAccountAndNames(curAccount.getId(), curAccount.getAccountName())
                                        .stream().
                                        mapToLong(AffinityGroupVO::getId).
                                        boxed().
                                        collect(Collectors.toList());
        try {
            logger.info("Clone VM >> creating a clone virtual machine");
            if (dataCenter.getNetworkType() == NetworkType.Basic) {
                vmResult = createBasicSecurityGroupVirtualMachine(dataCenter, serviceOffering, template, securityGroupIdList, curAccount, name, displayName, null,
                        size, null, group, hypervisorType, HTTPMethod.POST, userData, null, null, null, ipToNetoworkMap, addr, isDisplayVM, keyboard, affinityGroupIdList,
                        customParameters, null, null,
                        null, new HashMap<>(), dynamicScalingEnabled, cloneRootOfferingId, null, null);
            } else {
                vmResult = createAdvancedVirtualMachine(dataCenter, serviceOffering, template, networkIds, curAccount, name, displayName, null, size, null, group,
                        hypervisorType, HTTPMethod.POST, userData, null, null, null, ipToNetoworkMap, addr, isDisplayVM, keyboard, affinityGroupIdList, customParameters,
                        null, new HashMap<>(), null, new HashMap<>(), dynamicScalingEnabled, null, cloneRootOfferingId, null, null, null);
            }
        } catch (CloudRuntimeException e) {
            logger.error("Clone VM >> createCloneVM() failed with {}: {}", e.getClass().getName(), e.getMessage(), e);
            throw new CloudRuntimeException("Clone VM >> createCloneVM() failed : " + e.getMessage(), e);
        }
        return vmResult;
    }

    protected Map<String, String> getCloneVmCustomParameters(long sourceVmId) {
        Map<String, String> parameters = new HashMap<>(vmInstanceDetailsDao.listDetailsKeyPairs(sourceVmId));
        UserVmVO source = _vmDao.findById(sourceVmId);
        if (source != null && source.getHypervisorType() == HypervisorType.KVM) {
            parameters.putAll(PciTopologyDetails.sourceProfile(parameters));
        }
        parameters.keySet().removeIf(key -> key.startsWith("clone.fast.") || key.equals(VmDetailConstants.LIVE_STORAGE_MIGRATION_JOURNAL));
        return parameters;
    }

    protected String sanitizePathToken(String value) {
        if (value == null) {
            return "unknown";
        }
        String sanitized = value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
        return sanitized.isEmpty() ? "unknown" : sanitized;
    }

    protected boolean isSharedMountPointQcow2Volume(VolumeVO volume) {
        if (volume == null || volume.getPoolId() == null || volume.getFormat() != ImageFormat.QCOW2) {
            return false;
        }
        StoragePoolVO storagePool = _storagePoolDao.findById(volume.getPoolId());
        return storagePool != null && StoragePoolType.SharedMountPoint == storagePool.getPoolType();
    }

    private VolumeVO cloneVolumeFromSnapToDB(final Account owner, final Boolean displayVolume, final Long zoneId, final Long diskOfferingId,
                                                    final Storage.ProvisioningType provisioningType, final Long size, final Long minIops, final Long maxIops,
                                                    final VolumeVO parentVolume, final String volumeName, final String uuid, final Map<String, String> details,
                                                    Volume.Type volType, final Long deviceId) {
        return Transaction.execute((TransactionCallback<VolumeVO>) status -> {
            VolumeVO volume = new VolumeVO(volumeName, -1, -1, -1, -1, Long.valueOf(-1), null, null,
                    parentVolume == null ? provisioningType : parentVolume.getProvisioningType(), 0, volType);
            volume.setPoolId(null);
            volume.setUuid(uuid);
            volume.setDataCenterId(zoneId);
            volume.setPodId(null);
            volume.setAccountId(owner.getId());
            volume.setDomainId(owner.getDomainId());
            volume.setDiskOfferingId(diskOfferingId);
            volume.setSize(size);
            volume.setMinIops(minIops);
            volume.setMaxIops(maxIops);
            volume.setInstanceId(null);
            volume.setUpdated(new Date());
            volume.setDisplayVolume(displayVolume);
            volume.setDeviceId(deviceId);

            if (parentVolume != null) {
                volume.setTemplateId(parentVolume.getTemplateId());
                volume.setFormat(parentVolume.getFormat());
            } else {
                volume.setTemplateId(null);
            }

            volume = _volsDao.persist(volume);
            if (parentVolume != null) {
                for (Map.Entry<String, String> entry : com.cloud.storage.VolumeAllocationLifecycle.intent(volumeDetailsDao.listDetailsKeyPairs(parentVolume.getId())).entrySet()) {
                    volumeDetailsDao.addDetail(volume.getId(), entry.getKey(), entry.getValue(), false);
                }
                volumeDetailsDao.addDetail(volume.getId(), com.cloud.storage.VolumeAllocationClone.SOURCE, Long.toString(parentVolume.getId()), false);
            }
            CallContext.current().setEventDetails("Volume Id: " + volume.getUuid());
            CallContext.current().putContextParameter(Volume.class, volume.getId());

            // Increment resource count during allocation; if actual creation fails,
            // decrement it
            _resourceLimitMgr.incrementVolumeResourceCount(volume.getAccountId(), displayVolume, volume.getSize(), _diskOfferingDao.findById(volume.getDiskOfferingId()));
            return volume;
        });
    }

    public static ConfigKey<Boolean> getEnableAdditionalVmConfig() {
        return EnableAdditionalVmConfig;
    }

    @Override
    public Pair<Boolean, String> restoreVMFromBxBackup(CreateVMFromBxBackupCmd cmd) throws ResourceUnavailableException, InsufficientCapacityException, ResourceAllocationException {
        BackupVO backup = backupDao.findById(cmd.getBackupId());
        if (backup == null) {
            throw new InvalidParameterValueException("Backup " + cmd.getBackupId() + " does not exist");
        }
        // backupManager.validateBackupForZone(backup.getZoneId());

        if (!backupManager.canCreateInstanceFromBackup(cmd.getBackupId())) {
            throw new CloudRuntimeException("Create instance from backup is not supported for this provider.");
        }

        BackupProvider backupProvider = backupManager.getBackupProviderForOffering(backup.getBackupOfferingId());
        Pair<Boolean, String> result = backupProvider.restoreBackupToVM(cmd.getBackupId(), cmd.getName());
        if (result == null || !Boolean.TRUE.equals(result.first())) {
            if (result != null && StringUtils.isNotEmpty(result.second())) {
                throw new CloudRuntimeException(String.format("Failed to create Instance from backup %s using bx provider. Error: %s", backup.getUuid(), result.second()));
            }
            throw new CloudRuntimeException(String.format("Failed to create Instance from backup %s using bx provider.", backup.getUuid()));
        }

        return result;
    }
    protected VMTemplateVO getBlankInstanceTemplate() {
        VMTemplateVO template = _templateDao.findByName(VirtualMachineManager.KVM_BLANK_VM_TEMPLATE_NAME);
        if (template != null) {
            return template;
        }
        template = VMTemplateVO.createSystemIso(_templateDao.getNextInSequence(Long.class, "id"),
                VirtualMachineManager.KVM_BLANK_VM_TEMPLATE_NAME, VirtualMachineManager.KVM_BLANK_VM_TEMPLATE_NAME, true,
                "", true, 64, Account.ACCOUNT_ID_SYSTEM, "",
                "Blank Template for KVM VM", false, 1);
        template.setState(VirtualMachineTemplate.State.Active);
        template.setFormat(ImageFormat.QCOW2);
        template.setHypervisorType(HypervisorType.KVM);
        template = _templateDao.persist(template);
        return template;
    }

    @Override
    public UserVm allocateVMForValidation(long backupId, HypervisorType hypervisor) throws InsufficientCapacityException, ResourceAllocationException, ResourceUnavailableException {
        BackupVO backup = backupDao.findById(backupId);
        if (backup == null) {
            throw new CloudRuntimeException(String.format("Backup [%s] was not found.", backupId));
        }

        DataCenter zone = _dcDao.findById(backup.getZoneId());
        if (zone == null) {
            throw new CloudRuntimeException(String.format("Unable to find zone [%s] of backup [%s].", backup.getZoneId(), backup.getUuid()));
        }

        backupManager.validateBackupForZone(backup.getZoneId());
        backupDao.loadDetails(backup);

        UserVmVO backupVm = _vmDao.findByIdIncludingRemoved(backup.getVmId());
        HypervisorType hypervisorType = backupVm.getHypervisorType();

        String serviceOfferingUuid = backup.getDetail(ApiConstants.SERVICE_OFFERING_ID);
        if (serviceOfferingUuid == null) {
            throw new CloudRuntimeException(String.format("Backup [%s] doesn't contain service offering UUID. Unable to validate it.", backup.getUuid()));
        }
        ServiceOffering serviceOffering = serviceOfferingDao.findByUuid(serviceOfferingUuid);
        if (serviceOffering == null) {
            throw new CloudRuntimeException(String.format("Unable to find service offering with the UUID stored in backup [%s]. Unable to validate the backup.", backup.getUuid()));
        }

        String templateUuid = backup.getDetail(ApiConstants.TEMPLATE_ID);
        if (templateUuid == null) {
            throw new CloudRuntimeException(String.format("Backup [%s] doesn't contain a template UUID. Unable to validate it.", backup.getUuid()));
        }
        VirtualMachineTemplate template = _templateDao.findByUuidIncludingRemoved(templateUuid);
        if (template == null) {
            throw new CloudRuntimeException(String.format("Unable to find template associated with the backup [%s]. Unable to validate it.", backup.getUuid()));
        }

        Map<String, String> details = new HashMap<>();

        VmDiskInfo rootVmDiskInfoFromBackup = backupManager.getRootDiskInfoFromBackup(backup);
        updateDetailsWithRootDiskAttributes(details, rootVmDiskInfoFromBackup);
        Long size = rootVmDiskInfoFromBackup.getSize();
        List<VmDiskInfo> dataDiskInfoList = backupManager.getDataDiskInfoListFromBackup(backup);

        List<Long> networkIds = new ArrayList<Long>();
        Network network = getValidationNetwork(zone.getId());
        networkIds.add(network.getId());

        Account owner = _accountService.getActiveAccountById(backup.getAccountId());
        CreateVMFromBackupCmd cmd = new CreateVMFromBackupCmdByAdmin(hypervisor.name(), VALIDATION_VM);
        String vmSettingsFromBackup = backup.getDetail(ApiConstants.VM_SETTINGS);
        UserVm vm = createVirtualMachine(cmd, zone, owner, serviceOffering, template, hypervisorType, null, size, null, dataDiskInfoList, networkIds, null, null, null);

        UserVmVO vmVO = null;
        if (vm != null) {
            vmVO = _vmDao.findById(vm.getId());
            Map<String, String> vmDetails = new HashMap<>();
            vmDetails.put(ApiConstants.BACKUP_ID, backup.getUuid());
            vmVO.setDetails(vmDetails);
        }
        if (vmVO != null && vmSettingsFromBackup != null) {
            Map<String, String> detailsFromBackup = vmInstanceDetailsDao.listDetailsKeyPairs(vm.getId());
            vmVO.getDetails().putAll(detailsFromBackup);

            Type type = new com.google.common.reflect.TypeToken<Map<String, String>>(){}.getType();
            Map<String, String> vmDetailsFromBackup = new Gson().fromJson(vmSettingsFromBackup, type);
            for (Entry<String, String> entry : vmDetailsFromBackup.entrySet()) {
                if (!detailsFromBackup.containsKey(entry.getKey())) {
                    vmVO.setDetail(entry.getKey(), entry.getValue());
                }
            }
        }
        if (vmVO != null) {
            _vmDao.saveDetails(vmVO);
        }

        PciTopologyDetails.inheritBackupProfile(vm, backupId, backupDao, vmInstanceDetailsDao);
        if (vm != null && vm.getHypervisorType() == HypervisorType.KVM) {
            vmInstanceDetailsDao.addDetail(vm.getId(), VmDetailConstants.BACKUP_RESTORE_MACHINE_TYPE_CHECK, "true", false);
        }
        return vm;
    }

    private Network getValidationNetwork(long zoneId) {
        NetworkVO networkVo = _networkDao.findByZoneIdAndAccountIdAndGuestTypeAndName(zoneId, Account.ACCOUNT_ID_SYSTEM, GuestType.Shared, BACKUP_VALIDATION_NETWORK);
        AccountVO accountVO = _accountDao.findById(Account.ACCOUNT_ID_SYSTEM);

        if (networkVo != null) {
            return networkVo;
        }

        NetworkOfferingVO offeringVo = _networkOfferingDao.findByUniqueName(DEFAULT_SHARED_NETWORK_OFFERING_WITH_NO_SERVICE);

        if (offeringVo == null) {
            offeringVo = new NetworkOfferingVO(DEFAULT_SHARED_NETWORK_OFFERING_WITH_NO_SERVICE,
                    "Default shared offering with no services.", TrafficType.Guest, false, false, null, null, true, Availability.Optional, null, GuestType.Shared, false, true,
                    false, false, false, false);
            offeringVo.setState(NetworkOffering.State.Enabled);
            offeringVo = _networkOfferingDao.persistDefaultNetworkOffering(offeringVo);
        }

        try {
            CreateNetworkCmd cmd = new CreateNetworkCmd(offeringVo.getId(), BACKUP_VALIDATION_NETWORK, "System network for validating backups", "192.168.0.1", "255.255.0.0",
                    "192.168.0.2", "192.168.255.255", accountVO.getDomainId(), accountVO.getAccountName(), zoneId, ACLType.Domain.name(), true, false);
            ComponentContext.inject(cmd);
            return networkService.createGuestNetwork(cmd);
        } catch (InsufficientCapacityException | ResourceAllocationException ex) {
            logger.error("Failed to create network for backup validation.", ex);
            throw new CloudRuntimeException(ex);
        }
    }
}
