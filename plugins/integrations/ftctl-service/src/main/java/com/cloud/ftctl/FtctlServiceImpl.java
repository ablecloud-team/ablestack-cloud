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
package com.cloud.ftctl;

import com.cloud.agent.AgentManager;
import com.cloud.capacity.CapacityManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.CheckVirtualMachineAnswer;
import com.cloud.agent.api.CheckVirtualMachineCommand;
import com.cloud.agent.api.FtctlActionAnswer;
import com.cloud.agent.api.FtctlActionCommand;
import com.cloud.agent.api.FtctlDrSshAccessCommand;
import com.cloud.agent.api.FtctlEventsAnswer;
import com.cloud.agent.api.FtctlEventsCommand;
import com.cloud.agent.api.FtctlRemotePreflightCommand;
import com.cloud.agent.api.FtctlStatusAnswer;
import com.cloud.agent.api.FtctlStatusCommand;
import com.cloud.agent.api.FtctlSyncAnswer;
import com.cloud.agent.api.FtctlSyncClusterCommand;
import com.cloud.agent.api.FtctlSyncProfileCommand;
import com.cloud.event.ActionEventUtils;
import com.cloud.event.EventTypes;
import com.cloud.event.EventVO;
import com.cloud.event.UsageEventVO;
import com.cloud.event.dao.EventDao;
import com.cloud.exception.AgentUnavailableException;
import com.cloud.exception.ConcurrentOperationException;
import com.cloud.exception.InsufficientCapacityException;
import com.cloud.exception.OperationTimedoutException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.exception.ResourceUnavailableException;
import com.cloud.ftctl.dao.FtctlProtectionDao;
import com.cloud.ftctl.dao.FtctlProtectionVolumeDao;
import com.cloud.host.Host;
import com.cloud.host.Status;
import com.cloud.host.DetailVO;
import com.cloud.host.HostVO;
import com.cloud.host.dao.HostDao;
import com.cloud.host.dao.HostDetailsDao;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.Storage;
import com.cloud.storage.StoragePoolStatus;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeApiService;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.dao.SnapshotPolicyDao;
import com.cloud.storage.SnapshotPolicyVO;
import com.cloud.storage.StoragePoolHostVO;
import com.cloud.user.Account;
import com.cloud.user.dao.AccountDao;
import com.cloud.projects.ProjectVO;
import com.cloud.projects.dao.ProjectDao;
import org.apache.cloudstack.storage.volume.VolumeImportUnmanageService;
import org.apache.cloudstack.api.command.admin.volume.ImportVolumeCmd;
import org.apache.cloudstack.api.ResponseGenerator;
import org.apache.cloudstack.api.ResponseObject;
import org.apache.cloudstack.api.response.VolumeResponse;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.user.User;
import com.cloud.utils.component.ManagerBase;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.fsm.NoTransitionException;
import com.cloud.vm.UserVmManager;
import com.cloud.vm.UserVmService;
import com.cloud.vm.VMInstanceDetailVO;
import com.cloud.vm.NicVO;
import com.cloud.vm.UserVmVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.VirtualMachineManager;
import com.cloud.vm.VirtualMachineProfile;
import com.cloud.vm.VmDetailConstants;
import com.cloud.vm.dao.NicDao;
import com.cloud.vm.dao.UserVmDao;
import com.cloud.vm.dao.VMInstanceDetailsDao;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.api.command.admin.ftctl.GetFtctlCheckCmd;
import org.apache.cloudstack.api.command.admin.ftctl.GetFtctlEventsCmd;
import org.apache.cloudstack.api.command.admin.ftctl.GetFtctlHealthCmd;
import org.apache.cloudstack.api.command.admin.ftctl.GetFtctlProtectionCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ExecuteFtctlDrSiteAgentCommandCmd;
import org.apache.cloudstack.api.command.admin.ftctl.FailbackFtctlDrReplicaCmd;
import org.apache.cloudstack.api.command.admin.ftctl.InstallFtctlDrRemoteSshKeyCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ListFtctlRemoteMoldHostsCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ListFtctlRemoteMoldNetworksCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ListFtctlRemoteMoldStoragePoolsCmd;
import org.apache.cloudstack.api.command.admin.ftctl.PrepareFtctlDrReplicaResourcesCmd;
import org.apache.cloudstack.api.command.admin.ftctl.PrepareFtctlDrRemoteSshAccessCmd;
import org.apache.cloudstack.api.command.admin.ftctl.RegisterFtctlProtectionCmd;
import org.apache.cloudstack.api.command.admin.ftctl.RelocateFtctlProtectionCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ReleaseFtctlProtectionCmd;
import org.apache.cloudstack.api.command.admin.ftctl.AdoptFtctlDrReplicaCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ReleaseFtctlDrReplicaProtectionCmd;
import org.apache.cloudstack.api.command.admin.ftctl.ValidateFtctlRemoteMoldConnectionCmd;
import org.apache.cloudstack.api.response.ftctl.FtctlRetentionResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlActionResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlChangePlanResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlMemoryRecoveryResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlCheckResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlDrReplicaResourcesResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlEventResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlEventsResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlHealthResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlProtectionResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlProtectionVolumeResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldConnectionResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldHostResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldHostsResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldNetworkResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldNetworksResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldStoragePoolResponse;
import org.apache.cloudstack.api.response.ftctl.FtctlRemoteMoldStoragePoolsResponse;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.managed.context.ManagedContextTimerTask;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.lang3.StringUtils;
import org.apache.cloudstack.api.response.OutOfBandManagementResponse;
import org.apache.cloudstack.outofbandmanagement.OutOfBandManagement;
import org.apache.cloudstack.outofbandmanagement.OutOfBandManagementService;
import org.apache.cloudstack.outofbandmanagement.dao.OutOfBandManagementDao;

import javax.inject.Inject;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.apache.cloudstack.utils.bytescale.ByteScaleUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

public class FtctlServiceImpl extends ManagerBase implements FtctlService {
    private static final int FAILBACK_ACTION_WAIT_SECONDS = 900;
    private static final int UNPROTECT_ACTION_WAIT_SECONDS = 240;
    private static final int FTCTL_ACTION_LOCK_EXIT_CODE = 20;
    private static final int FTCTL_ACTION_LOCK_RETRY_INTERVAL_MILLIS = 2000;
    private static final int FTCTL_ACTION_LOCK_RETRY_TIMEOUT_MILLIS = 90000;
    private static final long CLOUD_MANAGED_FAILBACK_MONITOR_DELAY_MILLIS = 10000L;
    private static final long CLOUD_MANAGED_FAILBACK_MONITOR_INTERVAL_MILLIS = 10000L;
    private static final long CLOUD_MANAGED_FAILBACK_CONTEXT_TTL_MILLIS = Duration.ofHours(2).toMillis();
    private static final long RUNTIME_STATE_SYNC_DELAY_MILLIS = 10000L;
    private static final long MIN_RUNTIME_STATE_SYNC_INTERVAL_MILLIS = 5000L;
    private static final long CLOUD_MANAGED_FAILOVER_MONITOR_DELAY_MILLIS = 10000L;
    private static final long MIN_CLOUD_MANAGED_FAILOVER_MONITOR_INTERVAL_MILLIS = 5000L;
    private static final long REMOTE_MOLD_VM_START_POLL_INTERVAL_MILLIS = 5000L;
    private static final long REMOTE_MOLD_VM_START_TIMEOUT_MILLIS = 300000L;

    public static final String DETAIL_ENABLED = "ftctl.enabled";
    public static final String DETAIL_MODE = "ftctl.mode";
    public static final String DETAIL_BACKEND_MODE = "ftctl.backend.mode";
    public static final String DETAIL_PROVISIONING_BACKEND = "ftctl.provisioning.backend";
    public static final String DETAIL_PROVISIONING_STATE = "ftctl.provisioning.state";
    public static final String DETAIL_TARGET_STORAGE_SCOPE = "ftctl.target.storage.scope";
    public static final String DETAIL_TARGET_STORAGE_POOL_ID = "ftctl.target.storage.pool.id";
    public static final String DETAIL_TARGET_STORAGE_POOL_NAME = "ftctl.target.storage.pool.name";
    public static final String DETAIL_TARGET_NETWORK_IDS = "ftctl.target.network.ids";
    public static final String DETAIL_DR_PEER_SITE_TYPE = "ftctl.dr.peer.site.type";
    public static final String DETAIL_REMOTE_MOLD_API_URL = "ftctl.dr.remote.mold.api.url";
    public static final String DETAIL_REMOTE_PEER_HOST_ID = "ftctl.dr.remote.peer.host.id";
    public static final String DETAIL_REMOTE_PEER_HOST_NAME = "ftctl.dr.remote.peer.host.name";
    public static final String DETAIL_REMOTE_PEER_HOST_ADDRESS = "ftctl.dr.remote.peer.host.address";
    public static final String DETAIL_REMOTE_PEER_HOST_BLOCKCOPY_ADDRESS = "ftctl.dr.remote.peer.host.blockcopy.address";
    public static final String DETAIL_REMOTE_PEER_SSH_USER = "ftctl.dr.remote.peer.ssh.user";
    public static final String DETAIL_REMOTE_PEER_SSH_PORT = "ftctl.dr.remote.peer.ssh.port";
    public static final String DETAIL_REMOTE_PEER_SSH_OVERRIDE = "ftctl.dr.remote.peer.ssh.override";
    public static final String DETAIL_REMOTE_PEER_SSH_AUTO_SETUP = "ftctl.dr.remote.peer.ssh.auto.setup";
    public static final String DETAIL_REMOTE_PEER_LIBVIRT_URI = "ftctl.dr.remote.peer.libvirt.uri";
    public static final String DETAIL_REMOTE_TARGET_STORAGE_POOL_ID = "ftctl.dr.remote.target.storage.pool.id";
    public static final String DETAIL_REMOTE_TARGET_STORAGE_POOL_NAME = "ftctl.dr.remote.target.storage.pool.name";
    public static final String DETAIL_REMOTE_TARGET_STORAGE_POOL_PATH = "ftctl.dr.remote.target.storage.pool.path";
    public static final String DETAIL_REMOTE_TARGET_STORAGE_POOL_TYPE = "ftctl.dr.remote.target.storage.pool.type";
    public static final String DETAIL_REMOTE_REPLICA_VM_ID = "ftctl.dr.remote.replica.vm.id";
    public static final String DETAIL_REMOTE_REPLICA_VM_NAME = "ftctl.dr.remote.replica.vm.name";
    public static final String DETAIL_REMOTE_REPLICA_VM_INSTANCE_NAME = "ftctl.dr.remote.replica.vm.instance.name";
    public static final String DETAIL_REMOTE_REPLICA_VM_STATE = "ftctl.dr.remote.replica.vm.state";
    public static final String DETAIL_REMOTE_REPLICA_VM_HOST_ID = "ftctl.dr.remote.replica.vm.host.id";
    public static final String DETAIL_REMOTE_REPLICA_VM_HOST_NAME = "ftctl.dr.remote.replica.vm.host.name";
    public static final String DETAIL_REMOTE_REPLICA_VM_STATE_UPDATED = "ftctl.dr.remote.replica.vm.state.updated";
    public static final String DETAIL_REMOTE_REPLICA_VOLUME_PREFIX = "ftctl.dr.remote.replica.volume.";
    public static final String DETAIL_REMOTE_STANDBY_VM = "ftctl.standby.vm";
    public static final String DETAIL_REMOTE_PRIMARY_VM_ID = "ftctl.primary.vm.id";
    public static final String DETAIL_REMOTE_MOLD_REPLICA_VM = "ftctl.remote.replica.vm";
    public static final String DETAIL_REMOTE_SOURCE_VM_UUID = "ftctl.remote.source.vm.uuid";
    public static final String DETAIL_REMOTE_SOURCE_VM_NAME = "ftctl.remote.source.vm.name";
    public static final String DETAIL_REMOTE_SOURCE_VM_INSTANCE_NAME = "ftctl.remote.source.vm.instance.name";
    public static final String DETAIL_DR_RECOVERY_SOURCE_MOLD_API_URL = "ftctl.dr.recovery.source.mold.api.url";
    public static final String DETAIL_DR_RECOVERY_SESSION_UUID = "ftctl.dr.recovery.session.uuid";
    public static final String DETAIL_DR_RECOVERY_ROLE = "ftctl.dr.recovery.role";
    public static final String DETAIL_DR_RECOVERY_RELEASED = "ftctl.dr.recovery.released";
    public static final String DETAIL_DR_RECOVERY_UPDATED = "ftctl.dr.recovery.updated";
    public static final String DETAIL_DR_RECOVERY_LAST_ERROR = "ftctl.dr.recovery.last.error";
    public static final String DETAIL_FENCING_POLICY = "ftctl.fencing.policy";
    public static final String DETAIL_FENCING_IPMI_PRIMARY_HOST = "ftctl.fencing.ipmi.primary.host";
    public static final String DETAIL_FENCING_IPMI_SECONDARY_HOST = "ftctl.fencing.ipmi.secondary.host";
    public static final String DETAIL_FENCING_IPMI_PRIMARY_PORT = "ftctl.fencing.ipmi.primary.port";
    public static final String DETAIL_FENCING_IPMI_SECONDARY_PORT = "ftctl.fencing.ipmi.secondary.port";
    public static final String DETAIL_FENCING_IPMI_PRIMARY_USER = "ftctl.fencing.ipmi.primary.user";
    public static final String DETAIL_FENCING_IPMI_SECONDARY_USER = "ftctl.fencing.ipmi.secondary.user";
    public static final String DETAIL_FENCING_IPMI_PRIMARY_INTERFACE = "ftctl.fencing.ipmi.primary.interface";
    public static final String DETAIL_FENCING_IPMI_SECONDARY_INTERFACE = "ftctl.fencing.ipmi.secondary.interface";
    public static final String DETAIL_PEER_HOST_ID = "ftctl.peer.host.id";
    public static final String DETAIL_SECONDARY_VM_NAME = "ftctl.secondary.vm.name";
    public static final String DETAIL_SECONDARY_TARGET_DIR = "ftctl.secondary.target.dir";
    public static final String DETAIL_REMOTE_NBD_EXPORT_ADDR = "ftctl.remote.nbd.export.addr";
    public static final String DETAIL_LAST_PROTECTION_STATE = "ftctl.last.protection.state";
    public static final String DETAIL_LAST_TRANSPORT_STATE = "ftctl.last.transport.state";
    public static final String DETAIL_LAST_ACTIVE_SIDE = "ftctl.last.active.side";
    private static final String DETAIL_FT_RUNTIME_OBSERVATION = "ftctl.last.runtime.observation";
    private static final String DETAIL_FT_FAILBACK_STAGE = "ftctl.failback.stage";
    private static final String DETAIL_FT_FAILBACK_RETRY = "ftctl.failback.retry";
    private static final String DETAIL_FT_SOURCE_INCIDENT = "ftctl.source.incident";
    private static final String DETAIL_FT_PROTECTED_GENERATION = "ftctl.last.protected.generation";
    private static final String DETAIL_FT_SECONDARY_OFFERING = "ftctl.secondary.service.offering";
    private static final String DETAIL_FT_PROMOTED_GENERATION = "ftctl.auto.promoted.generation";
    private static final String DETAIL_FT_FENCE_OPERATION = "ftctl.auto.promotion.operation";
    private static final String AUTO_FENCE_IN_PROGRESS = "automatic_in_progress";
    private static final String AUTO_FENCE_COMPLETED = "automatic_completed";
    private static final String FENCE_ATTENTION_REQUIRED = "attention_required";
    private static final String FT_FENCE_UNCONFIRMED = "xcolo_promotion_unconfirmed";
    private static final String DETAIL_FT_PROMOTION_BLOCKER = "ftctl.auto.promotion.blocker";
    private static final String FT_RUNTIME_OBSERVATION_UNAVAILABLE = "xcolo_runtime_observation_unavailable";
    public static final String DETAIL_LAST_ADMIN_STATE = "ftctl.last.admin.state";
    public static final String DETAIL_LAST_FENCING_STATE = "ftctl.last.fencing.state";
    public static final String DETAIL_LAST_ERROR = "ftctl.last.error";
    public static final String DETAIL_CHECK_RESULT = "ftctl.check.result";
    public static final String DETAIL_CHECK_INVENTORY_RESULT = "ftctl.check.inventory.result";
    public static final String DETAIL_CHECK_PRIMARY_RC = "ftctl.check.primary.rc";
    public static final String DETAIL_CHECK_PEER_RC = "ftctl.check.peer.rc";
    public static final String DETAIL_CHECK_PEER_DOMAIN_EXPECTED = "ftctl.check.peer.domain.expected";
    public static final String DETAIL_CHECK_STANDBY_DOMAIN_STATE = "ftctl.check.standby.domain.state";
    public static final String DETAIL_CHECK_UPDATED = "ftctl.check.updated";
    public static final String DETAIL_HEALTH_RESULT = "ftctl.health.result";
    public static final String DETAIL_HEALTH_URI = "ftctl.health.uri";
    public static final String DETAIL_HEALTH_RC = "ftctl.health.rc";
    public static final String DETAIL_HEALTH_UPDATED = "ftctl.health.updated";
    public static final String DETAIL_FAILOVER_READY = "ftctl.failover.ready";
    public static final String DETAIL_FAILOVER_READY_UPDATED = "ftctl.failover.ready.updated";
    public static final String DETAIL_AUTO_FAILOVER_FAILURE_COUNT = "ftctl.auto.failover.failure.count";
    public static final String DETAIL_AUTO_FAILOVER_UPDATED = "ftctl.auto.failover.updated";
    public static final String DETAIL_AUTO_FAILOVER_REASON = "ftctl.auto.failover.reason";
    public static final String DETAIL_FENCING_RESULT = "ftctl.fencing.result";
    public static final String DETAIL_FENCING_REASON = "ftctl.fencing.reason";
    public static final String DETAIL_NIC_IDENTITY_STATE = "ftctl.nic.identity.state";
    public static final String DETAIL_NIC_IDENTITY_PRIMARY_PREFIX = "ftctl.nic.identity.primary.";
    public static final String DETAIL_NIC_IDENTITY_SECONDARY_PREFIX = "ftctl.nic.identity.secondary.";
    public static final String DETAIL_LIFECYCLE_GUARD = "ftctl.lifecycle.guard";
    public static final String DETAIL_LIFECYCLE_GUARD_ORIGINAL_HA_ENABLED = "ftctl.lifecycle.guard.original.ha.enabled";
    public static final String DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID = "ftctl.lifecycle.guard.primary.host.id";
    public static final String DETAIL_LIFECYCLE_GUARD_STARTED = "ftctl.lifecycle.guard.started";
    public static final String HOST_DETAIL_ENABLED = "ftctl.enabled";
    public static final String HOST_DETAIL_MANAGEMENT_IP = "ftctl.management.ip";
    public static final String HOST_DETAIL_LIBVIRT_URI = "ftctl.libvirt.uri";
    public static final String HOST_DETAIL_BLOCKCOPY_IP = "ftctl.blockcopy.ip";
    public static final String HOST_DETAIL_XCOLO_CONTROL_IP = "ftctl.xcolo.control.ip";
    public static final String HOST_DETAIL_XCOLO_DATA_IP = "ftctl.xcolo.data.ip";
    private static final String FENCING_POLICY_IPMI = "ipmi";
    private static final String OOBM_DRIVER_IPMITOOL = "ipmitool";
    private static final String DEFAULT_IPMI_INTERFACE = "lanplus";
    private static final String DR_PEER_SITE_TYPE_LOCAL_MOLD = "local-mold";
    private static final String DR_PEER_SITE_TYPE_REMOTE_MOLD = "remote-mold";
    private static final String FAILBACK_TARGET_MOLD_CURRENT = "current";
    private static final String FAILBACK_TARGET_MOLD_ORIGINAL_PRIMARY = "original-primary";
    private static final String FAILBACK_TARGET_MOLD_NEW = "new";
    private static final String DEFAULT_REMOTE_PEER_SSH_USER = "root";
    private static final String DEFAULT_REMOTE_PEER_SSH_PORT = "22";
    private static final String FTCTL_DEFAULT_XCOLO_MACHINE_TYPE = "pc-i440fx-9.2";
    private static final String FTCTL_XCOLO_PORT_LOCK = "ftctl-xcolo-port-allocation";
    private static final int FTCTL_XCOLO_AUTO_SLOT_COUNT = 16;
    private static final int FTCTL_XCOLO_AUTO_PROXY_BASE = 9100;
    private static final int FTCTL_XCOLO_AUTO_COMPARE_LOCAL_BASE = 9101;
    private static final int FTCTL_XCOLO_AUTO_MIRROR_BASE = 9103;
    private static final int FTCTL_XCOLO_AUTO_COMPARE_BASE = 9104;
    private static final int FTCTL_XCOLO_AUTO_COMPARE_OUT_BASE = 9105;
    private static final int FTCTL_XCOLO_AUTO_PORT_STEP = 10;
    private static final int FTCTL_XCOLO_AUTO_MIGRATE_BASE = 9400;
    private static final int FTCTL_XCOLO_AUTO_REMOTE_NBD_BASE = 11809;
    private static final String LAST_ERROR_FT_UNSUPPORTED_MACHINE_TYPE = "ft_unsupported_machine_type";
    private static final String LAST_ERROR_CLOUD_MANAGED_FAILOVER_CANDIDATE = "cloud_managed_failover_candidate";
    private static final String LAST_ERROR_CLOUD_MANAGED_FAILOVER_SUSPECT = "cloud_managed_failover_suspect";
    private static final String LAST_ERROR_CLOUD_MANAGED_FAILOVER_MANUAL_REQUIRED = "cloud_managed_failover_manual_required";
    private static final String FENCING_RESULT_MANUAL_REQUIRED = "manual-required";
    private static final String FENCING_RESULT_IPMI_CONFIRMED = "ipmi_confirmed_fenced";
    private static final String FENCING_RESULT_IPMI_UNKNOWN_ASSUMED = "ipmi_unknown_assumed_fenced";
    private static final String FENCING_RESULT_IPMI_FAILED_ASSUMED = "ipmi_failed_assumed_fenced";
    private static final String[] LEGACY_PROGRESS_DETAIL_KEYS = {
            "ftctl.sync.progress.percent",
            "ftctl.sync.copied.bytes",
            "ftctl.sync.total.bytes",
            "ftctl.sync.ready",
            "ftctl.sync.direction",
            "ftctl.sync.updated",
            "ftctl.sync.progress.json",
            "ftctl.sync.progress.event.bucket",
            "ftctl.failover.ready.sync.percent",
            "ftctl.failover.ready.sync.json"
    };
    private static final ConcurrentMap<String, Object> VM_DETAIL_LOCKS = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Object> cloudManagedFailbackCutbackLocks = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, FailbackOperationContext> cloudManagedFailbackContexts = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Object> cloudManagedFailoverLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean runtimeStateSyncRunning = new AtomicBoolean(false);
    private final AtomicBoolean cloudManagedFailoverRunning = new AtomicBoolean(false);
    private Timer cloudManagedFailbackMonitorTimer;
    private Timer cloudManagedFailoverMonitorTimer;
    private Timer runtimeStateSyncTimer;
    private Timer retentionTimer;

    @Inject
    private VMInstanceDetailsDao vmInstanceDetailsDao;
    @Inject
    private UserVmDao userVmDao;
    @Inject
    private NicDao nicDao;
    @Inject
    private UserVmManager userVmManager;
    @Inject
    private VirtualMachineManager virtualMachineManager;
    @Inject
    private UserVmService userVmService;
    @Inject
    private AgentManager agentManager;
    @Inject
    private HostDetailsDao hostDetailsDao;
    @Inject
    private HostDao hostDao;
    @Inject
    private PrimaryDataStoreDao primaryDataStoreDao;
    @Inject
    private StoragePoolHostDao storagePoolHostDao;
    @Inject
    private CapacityManager shapeCapacityManager;

    @Inject
    private AccountDao recoveryAccountDao;
    @Inject
    private DiskOfferingDao recoveryDiskOfferingDao;
    @Inject
    private ServiceOfferingDao standbyOfferingDao;
    @Inject
    private SnapshotPolicyDao plannedSnapshotPolicyDao;
    @Inject
    private ProjectDao recoveryProjectDao;
    @Inject
    private ResponseGenerator recoveryResponses;
    @Inject
    private VolumeImportUnmanageService recoveryVolumes;
    @Inject
    private OutOfBandManagementDao outOfBandManagementDao;
    @Inject
    private OutOfBandManagementService outOfBandManagementService;
    @Inject
    private FtctlProtectionProvisioningService ftctlProtectionProvisioningService;
    @Inject
    private FtctlProtectionDao ftctlProtectionDao;
    @Inject
    private FtctlProtectionVolumeDao ftctlProtectionVolumeDao;
    @Inject
    private VolumeDao volumeDao;
    @Inject
    private VolumeApiService volumeApiService;
    @Inject
    private EventDao eventDao;
    @Inject
    private FtctlLifecyclePolicy ftctlLifecyclePolicy;

    @Inject
    private ServiceOfferingDao serviceOfferingDao;

    @Override
    public boolean start() {
        if (cloudManagedFailbackMonitorTimer == null) {
            TimerTask monitorTask = new ManagedContextTimerTask() {
                @Override
                protected void runInContext() {
                    try {
                        reconcileCloudManagedFailbacks();
                    } catch (RuntimeException e) {
                        logger.warn("Unable to run FTCTL cloud-managed failback monitor", e);
                    }
                }
            };
            cloudManagedFailbackMonitorTimer = new Timer("FtctlCloudManagedFailbackMonitor", true);
            cloudManagedFailbackMonitorTimer.schedule(monitorTask,
                    CLOUD_MANAGED_FAILBACK_MONITOR_DELAY_MILLIS,
                    CLOUD_MANAGED_FAILBACK_MONITOR_INTERVAL_MILLIS);
        }
        if (retentionTimer == null && FtctlServiceEnabled.value()) {
            retentionTimer = new Timer("FtctlFailbackRetention", true);
            retentionTimer.schedule(new TimerTask() {
                @Override
                public void run() {
                    try {
                        sweepRetention();
                    } catch (RuntimeException e) {
                        logger.warn("Unable to run FT failback retention", e);
                    }
                }
            }, 60_000L, 900_000L);
        }
        if (runtimeStateSyncTimer == null && FtctlRuntimeStateSyncEnabled.value()) {
            TimerTask syncTask = new ManagedContextTimerTask() {
                @Override
                protected void runInContext() {
                    syncActiveProtectionRuntimeStates();
                }
            };
            long intervalMillis = Math.max(MIN_RUNTIME_STATE_SYNC_INTERVAL_MILLIS,
                    FtctlRuntimeStateSyncInterval.value() * 1000L);
            runtimeStateSyncTimer = new Timer("FtctlRuntimeStateSync", true);
            runtimeStateSyncTimer.schedule(syncTask, RUNTIME_STATE_SYNC_DELAY_MILLIS, intervalMillis);
        }
        if (cloudManagedFailoverMonitorTimer == null && FtctlCloudManagedFailoverMonitorEnabled.value()) {
            TimerTask monitorTask = new ManagedContextTimerTask() {
                @Override
                protected void runInContext() {
                    reconcileCloudManagedFailovers();
                }
            };
            long intervalMillis = Math.max(MIN_CLOUD_MANAGED_FAILOVER_MONITOR_INTERVAL_MILLIS,
                    FtctlCloudManagedFailoverMonitorInterval.value() * 1000L);
            cloudManagedFailoverMonitorTimer = new Timer("FtctlCloudManagedFailoverMonitor", true);
            cloudManagedFailoverMonitorTimer.schedule(monitorTask, CLOUD_MANAGED_FAILOVER_MONITOR_DELAY_MILLIS, intervalMillis);
        }
        return true;
    }

    @Override
    public boolean stop() {
        if (cloudManagedFailbackMonitorTimer != null) {
            cloudManagedFailbackMonitorTimer.cancel();
            cloudManagedFailbackMonitorTimer = null;
        }
        if (retentionTimer != null) {
            retentionTimer.cancel();
            retentionTimer = null;
        }
        if (runtimeStateSyncTimer != null) {
            runtimeStateSyncTimer.cancel();
            runtimeStateSyncTimer = null;
        }
        if (cloudManagedFailoverMonitorTimer != null) {
            cloudManagedFailoverMonitorTimer.cancel();
            cloudManagedFailoverMonitorTimer = null;
        }
        cloudManagedFailbackContexts.clear();
        return true;
    }

    @Override
    public FtctlProtectionResponse getFtctlProtection(GetFtctlProtectionCmd cmd) throws CloudRuntimeException {
        UserVmVO userVm = validateVirtualMachineExists(cmd.getVirtualMachineId());
        if (cmd.isRefresh()) {
            FtctlProtectionVO registration = findActiveProtectionForVm(userVm.getId());
            if (isCloudManagedFtRuntime(registration)) {
                UserVmVO primary = userVmDao.findById(registration.getPrimaryVmId());
                if (primary != null) {
                    FtctlStatusAnswer runtime = fetchRuntimeStatus(primary);
                    if (runtime != null) {
                        persistRuntimeState(primary, runtime);
                    }
                }
            }
        }
        FtctlProtectionResponse response = buildProtectionResponse(userVm);
        boolean shaping = ftctlLifecyclePolicy.hasActiveShapePlan(userVm.getId());
        response.setShapePlanActive(shaping);
        response.setRecoveryCopiesAvailable(!recoveryCopies(userVm.getId()).isEmpty());
        if (shaping) {
            response.setChangePlanActive(true);
        }
        response.setObjectName("ftctlprotection");
        return response;
    }

    @Override
    public FtctlProtectionResponse relocateFtctlProtection(RelocateFtctlProtectionCmd cmd) {
        UserVmVO primary = validateVirtualMachineExists(cmd.getVirtualMachineId());
        validatePrimaryProtectionTarget(primary);
        ensureNoActiveChangePlan(primary.getId());
        FtctlProtectionVO previous = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        if (!"ft".equalsIgnoreCase(cmd.getMode()) || !isCloudManagedFtRuntime(previous)
                || !"primary".equals(previous.getActiveSide()) || !"active".equals(previous.getAdminState())
                || !"mirroring".equals(previous.getTransportState()) || primary.getState() != VirtualMachine.State.Running) {
            throw new CloudRuntimeException("FT relocation requires a running, healthy protected primary");
        }
        validateRegisterRequest(cmd);
        StoragePoolVO targetPool = validateTargetStoragePool(cmd, primary);
        validateFtStoragePlacement(cmd, primary, targetPool);
        HostVO newPeer = validateFtRelocationHost(cmd.getPeerHostId(), primary);
        HostVO newPrimary = cmd.getDestinationHostId() == null
                ? null : validateFtRelocationHost(cmd.getDestinationHostId(), primary);
        Long currentOffering = getSecondaryOffering(primary.getId());
        Long selectedOffering = cmd.useDefaultSecondaryOffering() ? null :
                cmd.getSecondaryServiceOfferingId() == null ? currentOffering : cmd.getSecondaryServiceOfferingId();
        if (newPrimary == null && Objects.equals(previous.getPeerHostId(), newPeer.getId())
                && Objects.equals(previous.getTargetStoragePoolId(), targetPool.getId())
                && Objects.equals(currentOffering, selectedOffering)) {
            throw new CloudRuntimeException("Select a different standby host, storage pool or compute offering");
        }
        if (newPrimary != null && (newPrimary.getId() == newPeer.getId()
                || Objects.equals(primary.getHostId(), newPrimary.getId()))) {
            throw new CloudRuntimeException("FT relocation requires a different host for each VM");
        }
        if (selectedOffering != null) {
            FtctlProtectionProvisioningRequest request = new FtctlProtectionProvisioningRequest(primary, newPeer.getId(), targetPool,
                    "ft", previous.getBackendMode(), previous.getProvisioningBackend(), previous.getFencingPolicy(), previous.getSecondaryVmName());
            request.setSecondaryOfferingId(selectedOffering);
            ftctlProtectionProvisioningService.validateStandbyOffering(request);
        }
        Map<String, String> volumePlacement = planPrimaryFtRelocation(cmd, primary, newPrimary);
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(previous.getId(), lock) != null) {
            throw new CloudRuntimeException(FT_OPERATION_IN_PROGRESS);
        }
        Long originalHostId = primary.getHostId();
        Long originalStandbyOffering = currentOffering;
        try {
            releaseFtctlProtection(primary.getId(), false);
            if (newPrimary != null) {
                var stopped = userVmService.stopVirtualMachine(primary.getId(), false);
                if (stopped == null || stopped.getState() != VirtualMachine.State.Stopped) {
                    throw new CloudRuntimeException("The primary VM must be stopped before planned relocation");
                }
                // A live QEMU process may still have a host-local COLO graph after unprotect.
                if (!volumePlacement.isEmpty()) {
                    userVmService.vmStorageMigration(primary.getId(), volumePlacement);
                }
                userVmManager.startVirtualMachine(primary.getId(), newPrimary.getId(), new HashMap<>(), null);
                UserVmVO migrated = validateVirtualMachineExists(primary.getId());
                if (migrated.getState() != VirtualMachine.State.Running || !Objects.equals(migrated.getHostId(), newPrimary.getId())) {
                    throw new CloudRuntimeException("Primary relocation was not confirmed on the requested host");
                }
            }
            registerFtctlProtection(cmd);
            UserVmVO relocated = validateVirtualMachineExists(primary.getId());
            FtctlProtectionVO replacement = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
            awaitFtMirroring(relocated, replacement, newPeer.getId(), null);
            return buildProtectionResponse(relocated);
        } catch (Exception failure) {
            boolean restored = recoverFtRelocationProtection(primary.getId(), previous, originalHostId, originalStandbyOffering);
            String result = restored ? "Previous FT placement was submitted for reprotection."
                    : "Verify the active VM and protection state before retrying.";
            throw new CloudRuntimeException("FT relocation did not complete. " + result, failure);
        } finally {
            cloudManagedFailoverLocks.remove(previous.getId(), lock);
        }
    }

    private HostVO validateFtRelocationHost(Long hostId, UserVmVO primary) {
        HostVO host = hostDao.findById(hostId);
        if (host == null || host.getStatus() != Status.Up || host.isInMaintenanceStates()
                || host.getDataCenterId() != primary.getDataCenterId() || host.getType() != Host.Type.Routing
                || host.getHypervisorType() != HypervisorType.KVM) {
            throw new CloudRuntimeException("The FT relocation host must be an available KVM host in the VM zone");
        }
        return host;
    }

    private Map<String, String> planPrimaryFtRelocation(RelocateFtctlProtectionCmd cmd, UserVmVO primary, HostVO destination) {
        if (destination == null) {
            if (cmd.getDestinationStoragePoolId() != null) {
                throw new CloudRuntimeException("Moving primary volumes requires a destination host");
            }
            return Collections.emptyMap();
        }
        List<VolumeVO> volumes = volumeDao.findByInstance(primary.getId());
        if (cmd.getDestinationStoragePoolId() == null) {
            for (VolumeVO volume : volumes) {
                if (volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK) {
                    validateFtPoolConnection(primaryDataStoreDao.findById(volume.getPoolId()), destination, "primary destination");
                }
            }
            return Collections.emptyMap();
        }
        StoragePoolVO pool = primaryDataStoreDao.findById(cmd.getDestinationStoragePoolId());
        validateFtPoolConnection(pool, destination, "primary destination");
        Map<String, String> placement = new LinkedHashMap<>();
        for (VolumeVO volume : volumes) {
            if (volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK) {
                placement.put(volume.getUuid(), pool.getUuid());
            }
        }
        return placement;
    }

    private boolean recoverFtRelocationProtection(long vmId, FtctlProtectionVO previous, Long originalHostId, Long originalStandbyOffering) {
        UserVmVO vm = userVmDao.findById(vmId);
        if (vm == null || ftctlProtectionDao.findActiveByPrimaryVmId(vmId) != null) {
            return false;
        }
        try {
            if (vm.getState() == VirtualMachine.State.Stopped && originalHostId != null) {
                HostVO original = validateFtRelocationHost(originalHostId, vm);
                for (VolumeVO volume : volumeDao.findByInstance(vm.getId())) {
                    if (volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK) {
                        validateFtPoolConnection(primaryDataStoreDao.findById(volume.getPoolId()), original, "original");
                    }
                }
                userVmManager.startVirtualMachine(vmId, originalHostId, new HashMap<>(), null);
                vm = validateVirtualMachineExists(vmId);
            }
            if (vm.getState() != VirtualMachine.State.Running || vm.getHostId() == null
                    || Objects.equals(vm.getHostId(), previous.getPeerHostId())) {
                return false;
            }
            registerFtctlProtection(new RegisterFtctlProtectionCmd() {
                @Override public Long getVirtualMachineId() { return vmId; }
                @Override public String getMode() { return "ft"; }
                @Override public Long getPeerHostId() { return previous.getPeerHostId(); }
                @Override public Long getTargetStoragePoolId() { return previous.getTargetStoragePoolId(); }
                @Override public String getProvisioningBackend() { return previous.getProvisioningBackend(); }
                @Override public String getSecondaryVmName() { return previous.getSecondaryVmName(); }
                @Override public String getFencingPolicy() { return previous.getFencingPolicy(); }
                @Override public String getXcoloPortAllocationMode() { return "auto"; }
                @Override public Long getSecondaryServiceOfferingId() { return originalStandbyOffering; }
                @Override public boolean useDefaultSecondaryOffering() { return originalStandbyOffering == null; }
            });
            return true;
        } catch (Exception recoveryFailure) {
            logger.warn("Unable to restore the previous FT placement for VM {}", vmId, recoveryFailure);
            return false;
        }
    }

    @Override
    public FtctlProtectionResponse registerFtctlProtection(RegisterFtctlProtectionCmd cmd) throws CloudRuntimeException {
        ftctlLifecyclePolicy.checkShapeRegistration(cmd.getVirtualMachineId());
        if (!"ft".equalsIgnoreCase(cmd.getMode())) {
            return registerProtection(cmd);
        }
        try (FtctlLifecyclePolicy.Lease protection = ftctlLifecyclePolicy.lockRegistration(cmd.getVirtualMachineId())) {
            return registerProtection(cmd);
        }
    }

    private FtctlProtectionResponse registerProtection(RegisterFtctlProtectionCmd cmd) {
        UserVmVO userVm = validateVirtualMachineExists(cmd.getVirtualMachineId());
        validatePrimaryProtectionTarget(userVm);
        validateProtectionRegistrationVmState(userVm);
        clearClosedReplicaRecoverySessionBeforeRegister(userVm.getId());
        validateRegisterRequest(cmd);
        boolean remoteMoldDr = isRemoteMoldDr(cmd);
        StoragePoolVO targetStoragePool = validateTargetStoragePool(cmd, userVm);
        String backendMode = resolveBackendMode(cmd, targetStoragePool);
        String targetStorageScope = resolveTargetStorageScope(cmd, targetStoragePool, backendMode);
        String provisioningBackend = resolveProvisioningBackend(cmd);
        String secondaryTargetDir = resolveSecondaryTargetDir(cmd, targetStoragePool, backendMode);
        String remoteNbdExportAddr = resolveRemoteNbdExportAddr(cmd, backendMode);
        String portAllocationMode = resolveXcoloPortAllocationMode(cmd, backendMode);
        String automaticXcoloPeer = "auto".equals(portAllocationMode) ? resolveXcoloPeerAddress(cmd) : null;
        XcoloPortAllocation xcoloPortAllocation = "manual".equals(portAllocationMode)
                ? resolveManualXcoloPortAllocation(cmd, remoteNbdExportAddr) : XcoloPortAllocation.disabled(remoteNbdExportAddr);
        remoteNbdExportAddr = xcoloPortAllocation.remoteNbdExportAddr;
        validateResolvedRegisterRequest(cmd, backendMode, targetStorageScope, secondaryTargetDir, remoteNbdExportAddr, automaticXcoloPeer != null);
        validateDrCloudManagedTargetNetworks(cmd, provisioningBackend);
        validateFtMachineTypeContractBeforeProvisioning(userVm, cmd);
        if ("ft".equalsIgnoreCase(cmd.getMode())) {
            validateFtStoragePlacement(cmd, userVm, targetStoragePool);
            reconcileFailedFtProvisioningBeforeRegistration(userVm);
        }
        FtctlIpmiFencingConfig ipmiFencingConfig = resolveIpmiFencingConfig(userVm, cmd);
        String remoteDrSshKeyFile = null;
        if (remoteMoldDr) {
            if (Boolean.TRUE.equals(cmd.getRemotePeerSshAutoSetup())) {
                remoteDrSshKeyFile = prepareRemoteDrSshAccess(userVm,
                        cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                        cmd.getRemotePeerHostUuid(), cmd.getRemotePeerHostAddress(), cmd.getRemotePeerSshUser(),
                        cmd.getRemotePeerSshPort(), cmd.getRemotePeerLibvirtUri(), secondaryTargetDir, remoteNbdExportAddr);
            } else {
                validateRemoteExecutionPath(userVm, cmd, secondaryTargetDir, remoteNbdExportAddr, null);
            }
        }
        FtctlProtectionProvisioningContext provisioningContext;
        try {
            provisioningContext = prepareProtection(userVm, cmd, targetStoragePool, backendMode, provisioningBackend);
            if (automaticXcoloPeer != null) {
                xcoloPortAllocation = reserveAutomaticXcoloPorts(userVm.getId(), automaticXcoloPeer);
                remoteNbdExportAddr = xcoloPortAllocation.remoteNbdExportAddr;
            } else {
                persistXcoloPortAllocation(userVm.getId(), xcoloPortAllocation);
            }
        } catch (RuntimeException failure) {
            if (!(failure instanceof CloudRuntimeException) && !"ft".equalsIgnoreCase(cmd.getMode())) {
                throw failure;
            }
            CloudRuntimeException e = failure instanceof CloudRuntimeException ?
                    (CloudRuntimeException) failure : new CloudRuntimeException("Unable to provision FT standby resources", failure);
            persistProvisioningFailure(cmd.getVirtualMachineId(), provisioningBackend, e);
            if ("ft".equalsIgnoreCase(cmd.getMode())) {
                try {
                    if (FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(provisioningBackend)) {
                        reconcileFailedFtProvisioningBeforeRegistration(userVm);
                    } else {
                        // No runtime command has been sent for this registration.
                        FtctlProtectionVO pending = ftctlProtectionDao.findActiveByPrimaryVmId(userVm.getId());
                        if (pending != null) {
                            markProtectionRowsRemoved(pending);
                        }
                    }
                } catch (RuntimeException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                    logger.warn("Unable to clean up partial FT protection of VM {}", userVm.getUuid(), cleanupFailure);
                }
            }
            throw e;
        }

        if ("ft".equalsIgnoreCase(cmd.getMode())) {
            removeVmDetail(userVm.getId(), DETAIL_FT_PROTECTED_GENERATION);
            removeVmDetail(userVm.getId(), DETAIL_FT_PROMOTED_GENERATION);
            removeVmDetail(userVm.getId(), DETAIL_FT_FENCE_OPERATION);
            removeVmDetail(userVm.getId(), DETAIL_FT_PROMOTION_BLOCKER);
        }
        putVmDetail(cmd.getVirtualMachineId(), DETAIL_ENABLED, String.valueOf(true));
        putVmDetail(cmd.getVirtualMachineId(), DETAIL_MODE, cmd.getMode());
        if (backendMode != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_BACKEND_MODE, backendMode);
        }
        putVmDetail(cmd.getVirtualMachineId(), DETAIL_PROVISIONING_BACKEND, provisioningContext.getProvisioningBackend());
        putVmDetail(cmd.getVirtualMachineId(), DETAIL_PROVISIONING_STATE, provisioningContext.getProvisioningState());
        if (targetStorageScope != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_TARGET_STORAGE_SCOPE, targetStorageScope);
        }
        if (targetStoragePool != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_TARGET_STORAGE_POOL_ID, targetStoragePool.getUuid());
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_TARGET_STORAGE_POOL_NAME, targetStoragePool.getName());
        }
        if (StringUtils.isNotBlank(cmd.getNetworkIds())) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_TARGET_NETWORK_IDS, cmd.getNetworkIds());
        }
        if (remoteMoldDr) {
            persistRemoteMoldDrDetails(cmd);
        } else if ("dr".equalsIgnoreCase(cmd.getMode())) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_DR_PEER_SITE_TYPE, DR_PEER_SITE_TYPE_LOCAL_MOLD);
        }
        if (cmd.getFencingPolicy() != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_FENCING_POLICY, cmd.getFencingPolicy());
        }
        if (ipmiFencingConfig != null) {
            persistIpmiFencingDetails(cmd.getVirtualMachineId(), ipmiFencingConfig);
        }
        if (cmd.getPeerHostId() != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_PEER_HOST_ID, String.valueOf(cmd.getPeerHostId()));
        }
        if (provisioningContext.getSecondaryVmName() != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_SECONDARY_VM_NAME, provisioningContext.getSecondaryVmName());
        }
        if (secondaryTargetDir != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_SECONDARY_TARGET_DIR, secondaryTargetDir);
        }
        if (remoteNbdExportAddr != null) {
            putVmDetail(cmd.getVirtualMachineId(), DETAIL_REMOTE_NBD_EXPORT_ADDR, remoteNbdExportAddr);
        }
        persistCloudManagedNicIdentities(userVm);

        Long hostId = getExecutionHostId(userVm);
        if (hostId != null) {
            boolean lifecycleGuardApplied = false;
            boolean protectStartDispatched = false;
            try {
                applyCloudManagedFtLifecycleGuard(userVm, provisioningContext);
                lifecycleGuardApplied = true;
                syncFtctlContext(userVm, cmd, targetStoragePool, targetStorageScope, backendMode, secondaryTargetDir, remoteNbdExportAddr, xcoloPortAllocation,
                        ipmiFencingConfig, provisioningContext, remoteDrSshKeyFile);
                String peerUri = remoteMoldDr ? resolveRemotePeerLibvirtUri(cmd) : resolvePeerUri(cmd.getPeerHostId());
                if (peerUri == null || peerUri.isBlank()) {
                    throw new CloudRuntimeException(String.format("Missing FTCTL peer libvirt URI on %s", remoteMoldDr ? "remote Mold host" : String.format("host %s", cmd.getPeerHostId())));
                }
                FtctlActionCommand actionCommand = new FtctlActionCommand(FtctlActionCommand.Action.PROTECT_START, userVm.getInstanceName());
                actionCommand.setMode(cmd.getMode());
                actionCommand.setPeerUri(peerUri);
                if (backendMode != null) {
                    actionCommand.setContextParam("ftctl.backend.mode", backendMode);
                }
                actionCommand.setContextParam("ftctl.provisioning.backend", provisioningContext.getProvisioningBackend());
                if (targetStorageScope != null) {
                    actionCommand.setContextParam("ftctl.target.storage.scope", targetStorageScope);
                }
                if (cmd.getFencingPolicy() != null) {
                    actionCommand.setContextParam("ftctl.fencing.policy", cmd.getFencingPolicy());
                }
                protectStartDispatched = true;
                Answer answer = agentManager.send(hostId, actionCommand);
                if (!(answer instanceof FtctlActionAnswer) || !answer.getResult()) {
                    throw new CloudRuntimeException(String.format("Unable to start FTCTL protection job for VM %s: %s",
                            userVm.getUuid(), answer != null ? answer.getDetails() : "no answer"));
                }
            } catch (CloudRuntimeException e) {
                if (lifecycleGuardApplied) {
                    releaseCloudManagedFtLifecycleGuard(userVm);
                }
                persistRegistrationFailure(userVm, e, protectStartDispatched ? null : xcoloPortAllocation);
                throw e;
            } catch (AgentUnavailableException | OperationTimedoutException e) {
                CloudRuntimeException failure = new CloudRuntimeException(String.format("Unable to execute FTCTL protection on host %s for VM %s",
                        hostId, userVm.getUuid()), e);
                if (lifecycleGuardApplied) {
                    releaseCloudManagedFtLifecycleGuard(userVm);
                }
                persistRegistrationFailure(userVm, failure, protectStartDispatched ? null : xcoloPortAllocation);
                throw failure;
            }
        }

        FtctlProtectionResponse response = buildProtectionResponse(userVm);
        populateRuntimeStateFromAgent(userVm, response, true);
        publishFtctlEvent(userVm, EventTypes.EVENT_FTCTL_PROTECTION_REGISTER,
                String.format("Registered FTCTL protection for VM %s", userVm.getUuid()));
        response.setObjectName("ftctlprotection");
        return response;
    }

    @Override
    public FtctlRemoteMoldConnectionResponse validateFtctlRemoteMoldConnection(ValidateFtctlRemoteMoldConnectionCmd cmd) throws CloudRuntimeException {
        JsonObject response = callRemoteMoldApi(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                "listCapabilities", Collections.emptyMap());
        FtctlRemoteMoldConnectionResponse result = new FtctlRemoteMoldConnectionResponse();
        result.setObjectName("ftctlremotemoldconnection");
        boolean success = response != null && response.has("listcapabilitiesresponse");
        result.setSuccess(success);
        result.setMessage(success ? "OK" : "Unable to validate remote Mold connection");
        return result;
    }

    @Override
    public FtctlRemoteMoldHostsResponse listFtctlRemoteMoldHosts(ListFtctlRemoteMoldHostsCmd cmd) throws CloudRuntimeException {
        Map<String, String> params = new HashMap<>();
        params.put("type", "Routing");
        params.put("state", "Up");
        params.put("details", "all");
        params.put("listall", "true");
        params.put("page", "1");
        params.put("pagesize", "500");
        putIfNotBlank(params, "zoneid", cmd.getZoneId());
        putIfNotBlank(params, "clusterid", cmd.getClusterId());
        JsonObject json = callRemoteMoldApi(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                "listHosts", params);
        JsonArray array = getResponseArray(json, "listhostsresponse", "host");
        List<FtctlRemoteMoldHostResponse> hosts = new ArrayList<>();
        if (array != null) {
            for (JsonElement element : array) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject object = element.getAsJsonObject();
                if (!"KVM".equalsIgnoreCase(getJsonString(object, "hypervisor"))) {
                    continue;
                }
                FtctlRemoteMoldHostResponse host = new FtctlRemoteMoldHostResponse();
                host.setObjectName("host");
                host.setId(getJsonString(object, "id"));
                host.setName(getJsonString(object, "name"));
                host.setIpAddress(getJsonString(object, "ipaddress"));
                host.setMigrationIp(getJsonString(object, "migrationip"));
                host.setClusterId(getJsonString(object, "clusterid"));
                host.setClusterName(getJsonString(object, "clustername"));
                host.setZoneId(getJsonString(object, "zoneid"));
                host.setZoneName(getJsonString(object, "zonename"));
                host.setHypervisor(getJsonString(object, "hypervisor"));
                hosts.add(host);
            }
        }
        FtctlRemoteMoldHostsResponse response = new FtctlRemoteMoldHostsResponse();
        response.setObjectName("ftctlremotemoldhosts");
        response.setHosts(hosts);
        return response;
    }

    @Override
    public FtctlRemoteMoldNetworksResponse listFtctlRemoteMoldNetworks(ListFtctlRemoteMoldNetworksCmd cmd) throws CloudRuntimeException {
        Map<String, String> params = new HashMap<>();
        params.put("listall", "true");
        params.put("page", "1");
        params.put("pagesize", "500");
        params.put("canusefordeploy", "true");
        params.put("traffictype", "Guest");
        params.put("type", "all");
        params.put("networkfilter", "all");
        putIfNotBlank(params, "zoneid", cmd.getZoneId());
        JsonObject json = callRemoteMoldApi(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                "listNetworks", params);
        JsonArray array = getResponseArray(json, "listnetworksresponse", "network");
        List<FtctlRemoteMoldNetworkResponse> networks = new ArrayList<>();
        if (array != null) {
            for (JsonElement element : array) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject object = element.getAsJsonObject();
                FtctlRemoteMoldNetworkResponse network = new FtctlRemoteMoldNetworkResponse();
                network.setObjectName("network");
                network.setId(getJsonString(object, "id"));
                network.setName(getJsonString(object, "name"));
                network.setDisplayText(getJsonString(object, "displaytext"));
                network.setZoneId(getJsonString(object, "zoneid"));
                network.setZoneName(getJsonString(object, "zonename"));
                network.setType(getJsonString(object, "type"));
                network.setTrafficType(getJsonString(object, "traffictype"));
                network.setState(getJsonString(object, "state"));
                network.setCidr(getJsonString(object, "cidr"));
                networks.add(network);
            }
        }
        FtctlRemoteMoldNetworksResponse response = new FtctlRemoteMoldNetworksResponse();
        response.setObjectName("ftctlremotemoldnetworks");
        response.setNetworks(networks);
        return response;
    }

    @Override
    public FtctlRemoteMoldStoragePoolsResponse listFtctlRemoteMoldStoragePools(ListFtctlRemoteMoldStoragePoolsCmd cmd) throws CloudRuntimeException {
        Map<String, String> params = new HashMap<>();
        params.put("listall", "true");
        params.put("page", "1");
        params.put("pagesize", "500");
        putIfNotBlank(params, "zoneid", cmd.getZoneId());
        putIfNotBlank(params, "clusterid", cmd.getClusterId());
        putIfNotBlank(params, "hostid", cmd.getHostId());
        JsonObject json = callRemoteMoldApi(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                "listStoragePools", params);
        JsonArray array = getResponseArray(json, "liststoragepoolsresponse", "storagepool");
        List<FtctlRemoteMoldStoragePoolResponse> storagePools = new ArrayList<>();
        if (array != null) {
            for (JsonElement element : array) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject object = element.getAsJsonObject();
                String state = getJsonString(object, "state");
                if (StringUtils.isNotBlank(state) && !"Up".equalsIgnoreCase(state)) {
                    continue;
                }
                FtctlRemoteMoldStoragePoolResponse storagePool = new FtctlRemoteMoldStoragePoolResponse();
                storagePool.setObjectName("storagepool");
                storagePool.setId(getJsonString(object, "id"));
                storagePool.setName(getJsonString(object, "name"));
                storagePool.setPath(StringUtils.defaultIfBlank(getJsonString(object, "path"), getJsonString(object, "url")));
                storagePool.setScope(getJsonString(object, "scope"));
                storagePool.setType(StringUtils.defaultIfBlank(getJsonString(object, "type"),
                        StringUtils.defaultIfBlank(getJsonString(object, "storagetype"), getJsonString(object, "pooltype"))));
                storagePool.setClusterId(getJsonString(object, "clusterid"));
                storagePool.setClusterName(getJsonString(object, "clustername"));
                storagePool.setState(state);
                storagePools.add(storagePool);
            }
        }
        FtctlRemoteMoldStoragePoolsResponse response = new FtctlRemoteMoldStoragePoolsResponse();
        response.setObjectName("ftctlremotemoldstoragepools");
        response.setStoragePools(storagePools);
        return response;
    }

    @Override
    public FtctlDrReplicaResourcesResponse prepareFtctlDrReplicaResources(PrepareFtctlDrReplicaResourcesCmd cmd) throws CloudRuntimeException {
        return ftctlProtectionProvisioningService.prepareDrReplicaResources(cmd);
    }

    @Override
    public FtctlActionResponse prepareFtctlDrRemoteSshAccess(PrepareFtctlDrRemoteSshAccessCmd cmd) throws CloudRuntimeException {
        UserVmVO userVm = validateVirtualMachineExists(cmd.getVirtualMachineId());
        validateProtectionRegistrationVmState(userVm);
        prepareRemoteDrSshAccess(userVm, cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                cmd.getRemotePeerHostUuid(), cmd.getRemotePeerHostAddress(), cmd.getRemotePeerSshUser(),
                cmd.getRemotePeerSshPort(), cmd.getRemotePeerLibvirtUri(), cmd.getSecondaryTargetDir(), cmd.getRemoteNbdExportAddr());

        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setVirtualMachineId(userVm.getId());
        response.setVmName(userVm.getInstanceName());
        response.setAction("prepare-dr-remote-ssh-access");
        response.setResult("ok");
        response.setExitCode(0);
        response.setOutput("FTCTL DR remote SSH access prepared");
        return response;
    }

    private String prepareRemoteDrSshAccess(UserVmVO userVm, String remoteMoldApiUrl, String remoteMoldApiKey, String remoteMoldSecretKey,
                                            String remotePeerHostUuid, String remotePeerHostAddress, String remotePeerSshUser,
                                            String remotePeerSshPort, String remotePeerLibvirtUri,
                                            String secondaryTargetDir, String remoteNbdExportAddr) {
        if (StringUtils.isAnyBlank(remotePeerHostUuid, remotePeerHostAddress)) {
            throw new CloudRuntimeException("FTCTL DR remote SSH preparation requires remote peer host UUID and address");
        }
        String resolvedSshPort = StringUtils.defaultIfBlank(StringUtils.trimToNull(remotePeerSshPort), DEFAULT_REMOTE_PEER_SSH_PORT);
        validateSshPort(resolvedSshPort);
        String resolvedSshUser = StringUtils.defaultIfBlank(StringUtils.trimToNull(remotePeerSshUser), DEFAULT_REMOTE_PEER_SSH_USER);
        String peerLibvirtUri = resolveRemotePeerLibvirtUri(remotePeerLibvirtUri, remotePeerHostAddress, resolvedSshUser, resolvedSshPort);
        Long sourceHostId = getExecutionHostId(userVm);
        if (sourceHostId == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve source host for FTCTL DR SSH preparation on VM %s", userVm.getUuid()));
        }

        FtctlDrSshAccessCommand ensureCommand = new FtctlDrSshAccessCommand(FtctlDrSshAccessCommand.Action.ENSURE_KEY, userVm.getInstanceName());
        FtctlSyncAnswer ensureAnswer = executeDrSshAccessCommand(sourceHostId, ensureCommand,
                String.format("Unable to prepare local FTCTL DR SSH key on host %s for VM %s", sourceHostId, userVm.getUuid()));
        JsonObject keyJson = parseFirstJsonObject(ensureAnswer.getOutput());
        String publicKey = getJsonString(keyJson, "public_key");
        String keyComment = getJsonString(keyJson, "key_comment");
        String privateKeyPath = getJsonString(keyJson, "private_key_path");
        if (StringUtils.isAnyBlank(publicKey, keyComment, privateKeyPath)) {
            throw new CloudRuntimeException(String.format("FTCTL DR SSH key preparation did not return a usable public key: %s",
                    ensureAnswer.getOutput()));
        }

        Map<String, String> params = new HashMap<>();
        params.put("hostid", remotePeerHostUuid);
        params.put("profile", userVm.getInstanceName());
        params.put("publickey", publicKey);
        params.put("keycomment", keyComment);
        params.put("sshuser", resolvedSshUser);
        params.put("applyfirewall", "true");
        callRemoteMoldApi(remoteMoldApiUrl, remoteMoldApiKey, remoteMoldSecretKey,
                InstallFtctlDrRemoteSshKeyCmd.APINAME, params);

        FtctlRemotePreflightCommand preflightCommand = new FtctlRemotePreflightCommand(
                userVm.getInstanceName(), "dr", peerLibvirtUri);
        preflightCommand.setSecondaryTargetDir(secondaryTargetDir);
        preflightCommand.setSecondarySshKeyFile(privateKeyPath);
        preflightCommand.setRemoteNbdExportAddr(remoteNbdExportAddr);
        try {
            Answer answer = agentManager.send(sourceHostId, preflightCommand);
            if (!(answer instanceof FtctlSyncAnswer) || !answer.getResult()) {
                throw new CloudRuntimeException(String.format("FTCTL DR remote SSH preparation preflight failed for VM %s on host %s: %s",
                        userVm.getUuid(), sourceHostId, answer != null ? answer.getDetails() : "no answer"));
            }
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(String.format("Unable to execute FTCTL DR remote SSH preparation preflight on host %s for VM %s",
                    sourceHostId, userVm.getUuid()), e);
        }

        return privateKeyPath;
    }

    @Override
    public FtctlActionResponse installFtctlDrRemoteSshKey(InstallFtctlDrRemoteSshKeyCmd cmd) throws CloudRuntimeException {
        HostVO host = hostDao.findById(cmd.getHostId());
        if (host == null) {
            throw new CloudRuntimeException(String.format("FTCTL DR remote SSH key install target host not found: %s", cmd.getHostId()));
        }
        FtctlDrSshAccessCommand installCommand = new FtctlDrSshAccessCommand(FtctlDrSshAccessCommand.Action.INSTALL_KEY, cmd.getProfile());
        installCommand.setPublicKey(cmd.getPublicKey());
        installCommand.setKeyComment(cmd.getKeyComment());
        installCommand.setSshUser(StringUtils.defaultIfBlank(StringUtils.trimToNull(cmd.getSshUser()), DEFAULT_REMOTE_PEER_SSH_USER));
        installCommand.setApplyFirewall(Boolean.TRUE.equals(cmd.getApplyFirewall()));
        FtctlSyncAnswer answer = executeDrSshAccessCommand(host.getId(), installCommand,
                String.format("Unable to install FTCTL DR SSH key on host %s", host.getUuid()));

        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setAction("install-dr-remote-ssh-key");
        response.setResult(StringUtils.defaultIfBlank(answer.getFtctlResult(), answer.getResult() ? "ok" : "fail"));
        response.setExitCode(answer.getExitCode());
        response.setOutput(answer.getOutput());
        return response;
    }

    private void putIfNotBlank(Map<String, String> params, String key, String value) {
        if (StringUtils.isNotBlank(value)) {
            params.put(key, value);
        }
    }

    private JsonArray getResponseArray(JsonObject json, String responseKey, String arrayKey) {
        if (json == null || !json.has(responseKey) || !json.get(responseKey).isJsonObject()) {
            return null;
        }
        JsonObject response = json.getAsJsonObject(responseKey);
        if (!response.has(arrayKey) || !response.get(arrayKey).isJsonArray()) {
            return null;
        }
        return response.getAsJsonArray(arrayKey);
    }

    private JsonObject getJsonObject(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull() || !object.get(key).isJsonObject()) {
            return null;
        }
        return object.getAsJsonObject(key);
    }

    private JsonObject callRemoteMoldApi(String apiUrl, String apiKey, String secretKey, String command, Map<String, String> params) {
        if (StringUtils.isAnyBlank(apiUrl, apiKey, secretKey, command)) {
            throw new CloudRuntimeException("Remote Mold API URL, API key, secret key, and command are required");
        }
        try {
            String requestUrl = buildRemoteMoldSignedUrl(apiUrl, apiKey, secretKey, command, params);
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(requestUrl))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new CloudRuntimeException(String.format("Remote Mold API %s failed with HTTP %s", command, response.statusCode()));
            }
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            JsonObject error = findRemoteMoldError(json);
            if (error != null) {
                String message = StringUtils.defaultIfBlank(getJsonString(error, "errortext"), getJsonString(error, "errorcode"));
                throw new CloudRuntimeException(String.format("Remote Mold API %s failed: %s", command, message));
            }
            return json;
        } catch (CloudRuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new CloudRuntimeException(String.format("Unable to call remote Mold API %s: %s", command, e.getMessage()), e);
        }
    }

    private JsonObject findRemoteMoldError(JsonObject json) {
        if (json == null) {
            return null;
        }
        for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
            if (entry.getKey().endsWith("response") && entry.getValue().isJsonObject()) {
                JsonObject object = entry.getValue().getAsJsonObject();
                if (object.has("errorcode") || object.has("errortext")) {
                    return object;
                }
            }
        }
        return null;
    }

    private String buildRemoteMoldSignedUrl(String apiUrl, String apiKey, String secretKey, String command, Map<String, String> params)
            throws UnsupportedEncodingException {
        Map<String, String> requestParams = new HashMap<>();
        requestParams.put("command", command);
        requestParams.put("response", "json");
        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                if (StringUtils.isNotBlank(entry.getKey()) && StringUtils.isNotBlank(entry.getValue())) {
                    requestParams.put(entry.getKey(), entry.getValue());
                }
            }
        }
        requestParams.put("apiKey", apiKey);
        String apiParams = buildQueryString(requestParams, false);
        String signatureBase = buildQueryString(requestParams, true);
        String signature = signRemoteMoldRequest(signatureBase, secretKey);
        String separator = apiUrl.contains("?") ? "&" : "?";
        return apiUrl + separator + apiParams + "&signature=" + encode(signature);
    }

    private String buildQueryString(Map<String, String> params, boolean lowerCaseForSignature) throws UnsupportedEncodingException {
        List<Map.Entry<String, String>> entries = new ArrayList<>(params.entrySet());
        entries.sort(Comparator.comparing(entry -> entry.getKey().toLowerCase(Locale.ROOT)));
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, String> entry : entries) {
            parts.add(entry.getKey() + "=" + encode(entry.getValue()));
        }
        String queryString = StringUtils.join(parts, "&");
        return lowerCaseForSignature ? queryString.toLowerCase(Locale.ROOT) : queryString;
    }

    private String signRemoteMoldRequest(String request, String secretKey) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(request.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new CloudRuntimeException("Unable to sign remote Mold API request", e);
        }
    }

    private String encode(String value) throws UnsupportedEncodingException {
        return URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20");
    }

    @Override
    public FtctlCheckResponse getFtctlCheck(GetFtctlCheckCmd cmd) throws CloudRuntimeException {
        UserVmVO requestedVm = validateVirtualMachineExists(cmd.getVirtualMachineId());
        if (isRemoteMoldReplicaStandbyVm(requestedVm.getId())) {
            return buildRemoteMoldStandbyCheckResponse(requestedVm);
        }
        FtctlProtectionVO protection = findActiveProtectionForVm(requestedVm.getId());
        UserVmVO runtimeVm = resolveRuntimeVmForProtectionView(requestedVm);
        Long sourceVmId = protection != null ? protection.getPrimaryVmId() : runtimeVm.getId();
        List<FtctlEventResponse> events = fetchRuntimeEventResponses(runtimeVm, 100);
        FtctlEventResponse latestInventoryCheck = findLatestEvent(events, "inventory.check");
        JsonObject latestInventoryCheckDetails = parseJsonObject(latestInventoryCheck != null ? latestInventoryCheck.getDetails() : null);
        FtctlEventResponse latestInventoryDisks = findLatestEvent(events, "inventory.disks");
        FtctlCheckResponse response = new FtctlCheckResponse();
        response.setObjectName("ftctlcheck");
        response.setVirtualMachineId(requestedVm.getId());
        response.setVmName(runtimeVm.getInstanceName());
        response.setResult(StringUtils.defaultIfBlank(latestInventoryCheck != null ? latestInventoryCheck.getResult() : null,
                StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_CHECK_RESULT), "not_available")));
        response.setInventoryResult(StringUtils.defaultIfBlank(latestInventoryDisks != null ? latestInventoryDisks.getResult() : null,
                StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_CHECK_INVENTORY_RESULT), "unknown")));
        response.setPrimaryRc(getJsonIntegerOrDefault(latestInventoryCheckDetails, "primary_rc", parseIntegerDetail(getDetailValue(sourceVmId, DETAIL_CHECK_PRIMARY_RC))));
        response.setPrimaryDomainState(StringUtils.defaultIfBlank(getJsonString(latestInventoryCheckDetails, "primary_domain_state"), null));
        response.setPeerRc(getJsonIntegerOrDefault(latestInventoryCheckDetails, "peer_rc", parseIntegerDetail(getDetailValue(sourceVmId, DETAIL_CHECK_PEER_RC))));
        response.setPeerDomainExpected(getJsonBooleanOrDefault(latestInventoryCheckDetails, "peer_domain_expected",
                parseBooleanDetail(getDetailValue(sourceVmId, DETAIL_CHECK_PEER_DOMAIN_EXPECTED))));
        response.setStandbyDomainState(StringUtils.defaultIfBlank(getJsonString(latestInventoryCheckDetails, "standby_domain_state"),
                getDetailValue(sourceVmId, DETAIL_CHECK_STANDBY_DOMAIN_STATE)));
        response.setProvisioningBackend(resolveFtctlCheckProvisioningBackend(protection, sourceVmId));
        return response;
    }

    private String resolveFtctlCheckSecondaryVmName(FtctlProtectionVO protection, Long sourceVmId) {
        if (protection == null) {
            return getDetailValue(sourceVmId, DETAIL_SECONDARY_VM_NAME);
        }
        String secondaryVmName = protection.getSecondaryVmName();
        if (StringUtils.isBlank(secondaryVmName) && protection.getSecondaryVmId() != null) {
            UserVmVO secondaryVm = userVmDao.findById(protection.getSecondaryVmId());
            secondaryVmName = secondaryVm != null ? secondaryVm.getInstanceName() : null;
        }
        return StringUtils.defaultIfBlank(secondaryVmName, getDetailValue(sourceVmId, DETAIL_SECONDARY_VM_NAME));
    }

    private String resolveFtctlCheckActiveSide(FtctlProtectionVO protection, Long sourceVmId) {
        return StringUtils.defaultIfBlank(protection != null ? protection.getActiveSide() : null,
                getDetailValue(sourceVmId, DETAIL_LAST_ACTIVE_SIDE));
    }

    private String resolveFtctlCheckProvisioningBackend(FtctlProtectionVO protection, Long sourceVmId) {
        return StringUtils.defaultIfBlank(protection != null ? protection.getProvisioningBackend() : null,
                getDetailValue(sourceVmId, DETAIL_PROVISIONING_BACKEND));
    }

    @Override
    public FtctlEventsResponse getFtctlEvents(GetFtctlEventsCmd cmd) throws CloudRuntimeException {
        UserVmVO requestedVm = validateVirtualMachineExists(cmd.getVirtualMachineId());
        if (isRemoteMoldReplicaStandbyVm(requestedVm.getId())) {
            return buildRemoteMoldStandbyEventsResponse(requestedVm);
        }
        UserVmVO runtimeVm = resolveRuntimeVmForProtectionView(requestedVm);
        FtctlEventsAnswer eventsAnswer = fetchRuntimeEvents(runtimeVm, cmd.getLimit());
        List<FtctlEventResponse> events = eventsAnswer != null ? parseEvents(eventsAnswer.getItemsJson()) : Collections.emptyList();
        JsonObject latestProgress = findLatestProgress(events);
        FtctlEventsResponse response = new FtctlEventsResponse();
        response.setObjectName("ftctlevents");
        response.setVirtualMachineId(requestedVm.getId());
        response.setVmName(eventsAnswer != null && StringUtils.isNotBlank(eventsAnswer.getVmName())
                ? eventsAnswer.getVmName() : runtimeVm.getInstanceName());
        response.setResult(eventsAnswer != null ? StringUtils.defaultIfBlank(eventsAnswer.getFtctlResult(), "ok") : "not_available");
        response.setCount(events.size());
        response.setEvents(events);
        applyLatestProgress(response, latestProgress);
        return response;
    }

    private void validateRegisterRequest(RegisterFtctlProtectionCmd cmd) {
        if (cmd.getMode() == null || cmd.getMode().isBlank()) {
            throw new CloudRuntimeException("FTCTL mode is required");
        }
        if (hasRemoteMoldParameters(cmd) && !"dr".equalsIgnoreCase(cmd.getMode())) {
            throw new CloudRuntimeException("FTCTL remote Mold parameters are allowed only for DR mode");
        }
        boolean remoteMoldDr = isRemoteMoldDr(cmd);
        if (remoteMoldDr) {
            validateRemoteMoldDrRegisterRequest(cmd);
            return;
        }
        if ("dr".equalsIgnoreCase(cmd.getMode()) && hasRemoteMoldParameters(cmd)) {
            throw new CloudRuntimeException("FTCTL DR remote Mold parameters require drpeersitetype=remote-mold");
        }
        if (isProtectionModeWithTargetStorage(cmd.getMode()) && cmd.getTargetStoragePoolId() == null) {
            throw new CloudRuntimeException("FTCTL target primary storage pool is required for HA/DR/FT");
        }
        if (("ha".equalsIgnoreCase(cmd.getMode()) || "dr".equalsIgnoreCase(cmd.getMode()) || "ft".equalsIgnoreCase(cmd.getMode()))
                && cmd.getPeerHostId() == null) {
            throw new CloudRuntimeException("FTCTL peer host is required for local Mold HA/DR/FT");
        }
        if ("ft".equalsIgnoreCase(cmd.getMode()) && isManualXcoloPortAllocation(cmd) &&
                (isBlank(cmd.getXcoloProxyEndpoint()) || isBlank(cmd.getXcoloNbdEndpoint()) || isBlank(cmd.getXcoloMigrateUri()))) {
            throw new CloudRuntimeException("FTCTL FT mode requires x-colo proxy, NBD, and migrate fields");
        }
    }

    private void validateResolvedRegisterRequest(RegisterFtctlProtectionCmd cmd, String backendMode, String targetStorageScope,
                                                String secondaryTargetDir, String remoteNbdExportAddr, boolean automaticXcolo) {
        if (isRemoteMoldDr(cmd) && !"remote-nbd".equalsIgnoreCase(backendMode)) {
            throw new CloudRuntimeException("FTCTL DR remote Mold requires remote-nbd backend mode");
        }
        if ("remote-nbd".equalsIgnoreCase(backendMode) && !"secondary-local".equalsIgnoreCase(targetStorageScope)) {
            throw new CloudRuntimeException("FTCTL remote-nbd requires target storage scope secondary-local");
        }
        if ("shared-blockcopy".equalsIgnoreCase(backendMode) && !"shared".equalsIgnoreCase(targetStorageScope)) {
            throw new CloudRuntimeException("FTCTL shared-blockcopy requires target storage scope shared");
        }
        if ("remote-nbd".equalsIgnoreCase(backendMode) && (isBlank(secondaryTargetDir) || (!automaticXcolo && isBlank(remoteNbdExportAddr)))) {
            throw new CloudRuntimeException("FTCTL remote-nbd requires secondary target directory and export address");
        }
        if ("ft".equalsIgnoreCase(cmd.getMode()) && cmd.getTargetStoragePoolId() == null) {
            throw new CloudRuntimeException("FTCTL FT mode requires a target primary storage pool");
        }
    }

    private void validateDrCloudManagedTargetNetworks(RegisterFtctlProtectionCmd cmd, String provisioningBackend) {
        if (!"dr".equalsIgnoreCase(cmd.getMode()) ||
                !FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(provisioningBackend)) {
            return;
        }
        if (StringUtils.isBlank(cmd.getNetworkIds())) {
            throw new CloudRuntimeException("FTCTL DR cloud-managed registration requires target network IDs for standby VM creation");
        }
    }

    private void validateFtMachineTypeContractBeforeProvisioning(UserVmVO userVm, RegisterFtctlProtectionCmd cmd) {
        if (!"ft".equalsIgnoreCase(cmd.getMode())) {
            return;
        }
        FtMachineTypeCompatibility compatibility = resolveFtMachineTypeCompatibility(userVm != null ? userVm.getId() : null);
        if (compatibility.compatible) {
            return;
        }
        String message = String.format("%s: %s", LAST_ERROR_FT_UNSUPPORTED_MACHINE_TYPE, compatibility.message);
        putVmDetail(userVm.getId(), DETAIL_LAST_ERROR, message);
        throw new CloudRuntimeException(message);
    }

    private boolean isRemoteMoldDr(RegisterFtctlProtectionCmd cmd) {
        return "dr".equalsIgnoreCase(cmd.getMode()) &&
                DR_PEER_SITE_TYPE_REMOTE_MOLD.equalsIgnoreCase(StringUtils.defaultIfBlank(cmd.getDrPeerSiteType(), DR_PEER_SITE_TYPE_LOCAL_MOLD));
    }

    private boolean hasRemoteMoldParameters(RegisterFtctlProtectionCmd cmd) {
        return DR_PEER_SITE_TYPE_REMOTE_MOLD.equalsIgnoreCase(StringUtils.trimToEmpty(cmd.getDrPeerSiteType())) ||
                hasAnyText(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                        cmd.getRemotePeerHostUuid(), cmd.getRemotePeerHostName(), cmd.getRemotePeerHostAddress(),
                        cmd.getRemotePeerHostBlockcopyAddress(), cmd.getRemotePeerSshUser(), cmd.getRemotePeerSshPort(),
                        cmd.getRemotePeerLibvirtUri(), cmd.getRemoteTargetStoragePoolUuid(),
                        cmd.getRemoteTargetStoragePoolName(), cmd.getRemoteTargetStoragePoolPath(), cmd.getRemoteTargetStoragePoolType());
    }

    private boolean hasAnyText(String... values) {
        if (values == null) {
            return false;
        }
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return true;
            }
        }
        return false;
    }

    private void validateRemoteMoldDrRegisterRequest(RegisterFtctlProtectionCmd cmd) {
        if (StringUtils.isAnyBlank(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey())) {
            throw new CloudRuntimeException("FTCTL DR remote Mold registration requires remote Mold API URL, API key, and secret key for Cloud-managed replica provisioning");
        }
        if (StringUtils.isAnyBlank(cmd.getRemotePeerHostUuid(), cmd.getRemotePeerHostAddress())) {
            throw new CloudRuntimeException("FTCTL DR remote Mold requires a resolved remote peer host UUID and address");
        }
        if (StringUtils.isAnyBlank(cmd.getRemoteTargetStoragePoolUuid(), cmd.getRemoteTargetStoragePoolPath())) {
            throw new CloudRuntimeException("FTCTL DR remote Mold requires a resolved remote target storage pool UUID and path");
        }
        validateRemotePeerSshPort(cmd);
        resolveRemotePeerLibvirtUri(cmd);
        if (StringUtils.isNotBlank(cmd.getBackendMode()) && !"remote-nbd".equalsIgnoreCase(cmd.getBackendMode())) {
            throw new CloudRuntimeException("FTCTL DR remote Mold supports only remote-nbd backend mode");
        }
        if (StringUtils.isNotBlank(cmd.getTargetStorageScope()) && !"secondary-local".equalsIgnoreCase(cmd.getTargetStorageScope())) {
            throw new CloudRuntimeException("FTCTL DR remote Mold requires target storage scope secondary-local");
        }
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private void validateRemotePeerSshPort(RegisterFtctlProtectionCmd cmd) {
        validateSshPort(resolveRemotePeerSshPort(cmd));
    }

    private void validateSshPort(String port) {
        try {
            int parsed = Integer.parseInt(port);
            if (parsed < 1 || parsed > 65535) {
                throw new NumberFormatException("out of range");
            }
        } catch (NumberFormatException e) {
            throw new CloudRuntimeException(String.format("FTCTL DR remote Mold SSH port must be a number from 1 to 65535: %s", port));
        }
    }

    private String resolveRemotePeerLibvirtUri(PrepareFtctlDrRemoteSshAccessCmd cmd) {
        String sshUser = StringUtils.defaultIfBlank(StringUtils.trimToNull(cmd.getRemotePeerSshUser()), DEFAULT_REMOTE_PEER_SSH_USER);
        String sshPort = StringUtils.defaultIfBlank(StringUtils.trimToNull(cmd.getRemotePeerSshPort()), DEFAULT_REMOTE_PEER_SSH_PORT);
        return resolveRemotePeerLibvirtUri(cmd.getRemotePeerLibvirtUri(), cmd.getRemotePeerHostAddress(), sshUser, sshPort);
    }

    private FtctlSyncAnswer executeDrSshAccessCommand(Long hostId, FtctlDrSshAccessCommand command, String failureMessage) {
        try {
            Answer answer = agentManager.send(hostId, command);
            if (!(answer instanceof FtctlSyncAnswer) || !answer.getResult()) {
                throw new CloudRuntimeException(String.format("%s: %s", failureMessage,
                        answer != null ? answer.getDetails() : "no answer"));
            }
            return (FtctlSyncAnswer) answer;
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(failureMessage, e);
        }
    }

    private String resolveRemotePeerSshUser(RegisterFtctlProtectionCmd cmd) {
        return StringUtils.defaultIfBlank(StringUtils.trimToNull(cmd.getRemotePeerSshUser()), DEFAULT_REMOTE_PEER_SSH_USER);
    }

    private String resolveRemotePeerSshPort(RegisterFtctlProtectionCmd cmd) {
        return StringUtils.defaultIfBlank(StringUtils.trimToNull(cmd.getRemotePeerSshPort()), DEFAULT_REMOTE_PEER_SSH_PORT);
    }

    private String resolveRemotePeerLibvirtUri(RegisterFtctlProtectionCmd cmd) {
        return resolveRemotePeerLibvirtUri(cmd.getRemotePeerLibvirtUri(), cmd.getRemotePeerHostAddress(),
                resolveRemotePeerSshUser(cmd), resolveRemotePeerSshPort(cmd));
    }

    private String resolveRemotePeerLibvirtUri(String remotePeerLibvirtUri, String remotePeerHostAddress, String remotePeerSshUser, String remotePeerSshPort) {
        String explicitUri = StringUtils.trimToNull(remotePeerLibvirtUri);
        if (explicitUri != null) {
            return explicitUri;
        }
        String host = StringUtils.trimToNull(remotePeerHostAddress);
        if (host == null) {
            throw new CloudRuntimeException("FTCTL DR remote Mold requires a remote peer host address");
        }
        return String.format("qemu+ssh://%s@%s:%s/system", remotePeerSshUser, host, remotePeerSshPort);
    }

    private void validateRemoteExecutionPath(UserVmVO userVm, RegisterFtctlProtectionCmd cmd,
                                             String secondaryTargetDir, String remoteNbdExportAddr, String secondarySshKeyFile) {
        Long hostId = getExecutionHostId(userVm);
        if (hostId == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve source host for FTCTL remote preflight on VM %s", userVm.getUuid()));
        }
        FtctlRemotePreflightCommand preflightCommand = new FtctlRemotePreflightCommand(
                userVm.getInstanceName(), cmd.getMode(), resolveRemotePeerLibvirtUri(cmd));
        preflightCommand.setSecondaryTargetDir(secondaryTargetDir);
        preflightCommand.setSecondarySshKeyFile(secondarySshKeyFile);
        preflightCommand.setRemoteNbdExportAddr(remoteNbdExportAddr);
        try {
            Answer answer = agentManager.send(hostId, preflightCommand);
            if (!(answer instanceof FtctlSyncAnswer) || !answer.getResult()) {
                throw new CloudRuntimeException(String.format("FTCTL remote execution preflight failed for VM %s on host %s: %s",
                        userVm.getUuid(), hostId, answer != null ? answer.getDetails() : "no answer"));
            }
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(String.format("Unable to execute FTCTL remote preflight on host %s for VM %s",
                    hostId, userVm.getUuid()), e);
        }
    }

    private boolean isProtectionModeWithTargetStorage(String mode) {
        return "ha".equalsIgnoreCase(mode) || "dr".equalsIgnoreCase(mode) || "ft".equalsIgnoreCase(mode);
    }

    private String resolveProvisioningBackend(RegisterFtctlProtectionCmd cmd) {
        if (isRemoteMoldDr(cmd)) {
            return FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED;
        }
        return StringUtils.defaultIfBlank(cmd.getProvisioningBackend(), FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED);
    }

    private FtctlProtectionProvisioningContext prepareProtection(UserVmVO userVm, RegisterFtctlProtectionCmd cmd, StoragePoolVO targetStoragePool,
                                                                String backendMode, String provisioningBackend) {
        if (isRemoteMoldDr(cmd) && FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(provisioningBackend)) {
            return prepareRemoteMoldCloudManagedProtection(userVm, cmd, backendMode);
        }
        FtctlProtectionProvisioningRequest request = new FtctlProtectionProvisioningRequest(
                userVm,
                cmd.getPeerHostId(),
                targetStoragePool,
                cmd.getMode(),
                backendMode,
                provisioningBackend,
                cmd.getFencingPolicy(),
                cmd.getSecondaryVmName(),
                cmd.getNetworkIds());
        boolean ft = "ft".equalsIgnoreCase(cmd.getMode());
        if ((!ft || !FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(provisioningBackend))
                && (cmd.getSecondaryServiceOfferingId() != null || cmd.useDefaultSecondaryOffering())) {
            throw new CloudRuntimeException("A standby compute offering is available for cloud-managed FT pairs");
        }
        if (cmd.getSecondaryServiceOfferingId() != null && cmd.useDefaultSecondaryOffering()) {
            throw new CloudRuntimeException("Choose a standby offering or the internal default");
        }
        Long offering = null;
        if (ft && !cmd.useDefaultSecondaryOffering()) {
            offering = cmd.getSecondaryServiceOfferingId() != null ? cmd.getSecondaryServiceOfferingId() : getSecondaryOffering(userVm.getId());
        }
        request.setSecondaryOfferingId(offering);
        FtctlProtectionProvisioningContext context = ftctlProtectionProvisioningService.prepareProtection(request);
        if (ft && cmd.useDefaultSecondaryOffering()) {
            removeVmDetail(userVm.getId(), DETAIL_FT_SECONDARY_OFFERING);
        } else if (offering != null) {
            putVmDetail(userVm.getId(), DETAIL_FT_SECONDARY_OFFERING, offering.toString());
        }
        return context;
    }

    private Long getSecondaryOffering(long vmId) {
        String stored = getDetailValue(vmId, DETAIL_FT_SECONDARY_OFFERING);
        return stored == null ? null : Long.valueOf(stored);
    }

    private FtctlProtectionProvisioningContext prepareRemoteMoldCloudManagedProtection(UserVmVO userVm, RegisterFtctlProtectionCmd cmd, String backendMode) {
        Map<String, String> params = new HashMap<>();
        params.put("sourcevirtualmachineid", userVm.getUuid());
        params.put("sourcevirtualmachinename", resolveVmDisplayName(userVm.getId()));
        params.put("sourcevirtualmachineinstancename", userVm.getInstanceName());
        params.put("secondaryvmname", resolveSecondaryVmName(userVm, cmd));
        params.put("remotepeerhostuuid", cmd.getRemotePeerHostUuid());
        params.put("remotetargetstoragepooluuid", cmd.getRemoteTargetStoragePoolUuid());
        params.put("sourcehypervisor", userVm.getHypervisorType() != null ? userVm.getHypervisorType().name() : "KVM");
        params.put("sourcevmdetails", buildSourceVmDetailsJson(userVm).toString());
        params.put("sourcevolumes", buildSourceVolumesJson(userVm).toString());
        params.put("networkids", cmd.getNetworkIds());

        JsonObject json = callRemoteMoldApi(cmd.getRemoteMoldApiUrl(), cmd.getRemoteMoldApiKey(), cmd.getRemoteMoldSecretKey(),
                PrepareFtctlDrReplicaResourcesCmd.APINAME, params);
        RemoteReplicaResources resources = parseRemoteReplicaResources(json);
        persistRemoteReplicaProtection(userVm, cmd, backendMode, resources);
        persistRemoteReplicaDetails(userVm.getId(), resources);
        return new FtctlProtectionProvisioningContext(FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED,
                FtctlProtectionProvisioningService.STATE_READY,
                StringUtils.defaultIfBlank(resources.instanceName, resources.name),
                resources.diskMap);
    }

    private JsonObject buildSourceVmDetailsJson(UserVmVO userVm) {
        JsonObject details = new JsonObject();
        if (userVm != null) {
            userVmDao.loadDetails(userVm);
            Map<String, String> vmDetails = userVm.getDetails();
            if (vmDetails != null) {
                for (Map.Entry<String, String> entry : vmDetails.entrySet()) {
                    if (StringUtils.isNotBlank(entry.getKey()) && StringUtils.isNotBlank(entry.getValue()) &&
                            !StringUtils.startsWith(entry.getKey(), "ftctl.")) {
                        details.addProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
            ServiceOfferingVO offering = serviceOfferingDao.findById(userVm.getServiceOfferingId());
            if (offering != null) {
                if (offering.getCpu() != null) {
                    details.addProperty(UsageEventVO.DynamicParameters.cpuNumber.name(), String.valueOf(offering.getCpu()));
                    details.addProperty(ApiConstants.CPU_NUMBER, String.valueOf(offering.getCpu()));
                }
                if (offering.getSpeed() != null) {
                    details.addProperty(UsageEventVO.DynamicParameters.cpuSpeed.name(), String.valueOf(offering.getSpeed()));
                    details.addProperty(ApiConstants.CPU_SPEED, String.valueOf(offering.getSpeed()));
                }
                if (offering.getRamSize() != null) {
                    details.addProperty(UsageEventVO.DynamicParameters.memory.name(), String.valueOf(offering.getRamSize()));
                    details.addProperty(ApiConstants.MEMORY, String.valueOf(offering.getRamSize()));
                }
            }
        }
        return details;
    }

    private JsonArray buildSourceVolumesJson(UserVmVO userVm) {
        List<VolumeVO> volumes = volumeDao.findByInstance(userVm.getId());
        if (volumes == null || volumes.isEmpty()) {
            throw new CloudRuntimeException(String.format("Unable to find source volumes for FTCTL DR remote Mold VM %s", userVm.getUuid()));
        }
        JsonArray array = new JsonArray();
        for (VolumeVO volume : volumes.stream()
                .filter(this::isProtectedVolumeType)
                .sorted((left, right) -> Long.compare(resolveDeviceIdForSort(left), resolveDeviceIdForSort(right)))
                .collect(Collectors.toList())) {
            JsonObject object = new JsonObject();
            object.addProperty("sourcevolumeid", String.valueOf(volume.getId()));
            object.addProperty("sourcevolumeuuid", volume.getUuid());
            object.addProperty("sourcedisktarget", resolveKvmDiskTarget(userVm.getId(), volume.getId()));
            object.addProperty("disklabel", resolveDiskLabel(volume));
            object.addProperty("type", volume.getVolumeType() != null ? volume.getVolumeType().name() : null);
            if (volume.getDeviceId() != null) {
                object.addProperty("deviceid", volume.getDeviceId());
            }
            object.addProperty("size", volume.getSize());
            Long minIops = normalizeFtctlIops(volume.getMinIops());
            Long maxIops = normalizeFtctlIops(volume.getMaxIops());
            if (minIops != null) {
                object.addProperty("miniops", minIops);
            }
            if (maxIops != null) {
                object.addProperty("maxiops", maxIops);
            }
            array.add(object);
        }
        if (array.size() == 0) {
            throw new CloudRuntimeException(String.format("FTCTL DR remote Mold VM %s has no protected ROOT/DATADISK volumes", userVm.getUuid()));
        }
        return array;
    }

    private Long normalizeFtctlIops(Long iops) {
        return iops != null && iops > 0 ? iops : null;
    }

    private String resolveSecondaryVmName(UserVmVO userVm, RegisterFtctlProtectionCmd cmd) {
        if (StringUtils.isNotBlank(cmd.getSecondaryVmName())) {
            return StringUtils.trim(cmd.getSecondaryVmName());
        }
        String baseName = stripFtctlReplicaRoleSuffix(StringUtils.defaultIfBlank(resolveVmDisplayName(userVm.getId()), userVm.getHostName()));
        if ("dr".equalsIgnoreCase(cmd.getMode())) {
            String targetSiteSuffix = resolveDrTargetSiteSuffix(cmd);
            if (StringUtils.isNotBlank(targetSiteSuffix)) {
                return String.format("%s-replica-%s", baseName, targetSiteSuffix);
            }
            return String.format("%s-replica", baseName);
        }
        return String.format("%s-standby", baseName);
    }

    private String stripFtctlReplicaRoleSuffix(String vmName) {
        String normalized = StringUtils.trimToEmpty(vmName);
        if (StringUtils.endsWithIgnoreCase(normalized, "-standby")) {
            return normalized.substring(0, normalized.length() - "-standby".length());
        }
        if (StringUtils.endsWithIgnoreCase(normalized, "-replica")) {
            return normalized.substring(0, normalized.length() - "-replica".length());
        }
        return normalized;
    }

    private String resolveDrTargetSiteSuffix(RegisterFtctlProtectionCmd cmd) {
        String address = isRemoteMoldDr(cmd) ? cmd.getRemotePeerHostAddress() : null;
        if (StringUtils.isBlank(address) && cmd.getPeerHostId() != null) {
            HostVO peerHost = hostDao.findById(cmd.getPeerHostId());
            if (peerHost != null) {
                address = StringUtils.defaultIfBlank(peerHost.getPrivateIpAddress(), peerHost.getName());
            }
        }
        return sanitizeReplicaNameSegment(extractSiteToken(address));
    }

    private String extractSiteToken(String value) {
        String normalized = StringUtils.trimToNull(value);
        if (normalized == null) {
            return null;
        }
        String[] parts = normalized.split("\\.");
        if (parts.length == 4 && StringUtils.isNumeric(parts[2])) {
            return parts[2];
        }
        return normalized;
    }

    private String sanitizeReplicaNameSegment(String value) {
        String normalized = StringUtils.lowerCase(StringUtils.trimToEmpty(value), Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+|-+$", "");
        return StringUtils.trimToNull(normalized);
    }

    private RemoteReplicaResources parseRemoteReplicaResources(JsonObject json) {
        JsonObject response = getResponseObject(json, "prepareftctldrreplicaresourcesresponse");
        if (response == null) {
            throw new CloudRuntimeException("Remote Mold did not return FTCTL DR replica resources");
        }
        JsonObject payload = unwrapRemoteReplicaResourcesPayload(response);
        RemoteReplicaResources resources = new RemoteReplicaResources();
        resources.vmId = getJsonString(payload, "remotevirtualmachineid");
        resources.name = getJsonString(payload, "remotevirtualmachinename");
        resources.instanceName = getJsonString(payload, "remotevirtualmachineinstancename");
        resources.state = getJsonString(payload, "remotevirtualmachinestate");
        resources.hostId = getJsonString(payload, "remotevirtualmachinehostid");
        resources.hostName = getJsonString(payload, "remotevirtualmachinehostname");
        resources.stateUpdated = getJsonString(payload, "remotevirtualmachinestateupdated");
        resources.diskMap = getJsonString(payload, "diskmap");
        JsonArray volumes = null;
        if (payload.has("volume") && payload.get("volume").isJsonArray()) {
            volumes = payload.getAsJsonArray("volume");
        }
        if (volumes != null) {
            for (JsonElement element : volumes) {
                if (element == null || !element.isJsonObject()) {
                    continue;
                }
                JsonObject object = unwrapRemoteReplicaVolumePayload(element.getAsJsonObject());
                RemoteReplicaVolume volume = new RemoteReplicaVolume();
                volume.id = getJsonString(object, "id");
                volume.name = getJsonString(object, "name");
                volume.path = getJsonString(object, "path");
                volume.state = getJsonString(object, "state");
                volume.diskLabel = getJsonString(object, "disklabel");
                volume.sourceVolumeId = getJsonString(object, "sourcevolumeid");
                volume.sourceDiskTarget = getJsonString(object, "sourcedisktarget");
                resources.volumes.add(volume);
            }
        }
        if (resources.volumes.isEmpty()) {
            throw new CloudRuntimeException("Remote Mold returned no FTCTL DR replica volumes");
        }
        validateRemoteReplicaVolumeMetadata(resources);
        if (StringUtils.isBlank(resources.diskMap)) {
            resources.diskMap = buildRemoteReplicaDiskMap(resources.volumes);
        }
        if (StringUtils.isAnyBlank(resources.vmId, resources.diskMap)) {
            throw new CloudRuntimeException("Remote Mold returned incomplete FTCTL DR replica resources");
        }
        return resources;
    }

    private JsonObject unwrapRemoteReplicaResourcesPayload(JsonObject response) {
        if (response != null && response.has("ftctldrreplicaresources") && response.get("ftctldrreplicaresources").isJsonObject()) {
            return response.getAsJsonObject("ftctldrreplicaresources");
        }
        return response;
    }

    private JsonObject unwrapRemoteReplicaVolumePayload(JsonObject volume) {
        if (volume != null && volume.has("ftctldrreplicavolume") && volume.get("ftctldrreplicavolume").isJsonObject()) {
            return volume.getAsJsonObject("ftctldrreplicavolume");
        }
        return volume;
    }

    private void validateRemoteReplicaVolumeMetadata(RemoteReplicaResources resources) {
        for (RemoteReplicaVolume volume : resources.volumes) {
            if (StringUtils.isAnyBlank(volume.sourceVolumeId, volume.path)) {
                throw new CloudRuntimeException("Remote Mold returned incomplete FTCTL DR replica volume metadata");
            }
            if (StringUtils.isBlank(resources.diskMap) && StringUtils.isBlank(volume.sourceDiskTarget)) {
                throw new CloudRuntimeException("Remote Mold returned incomplete FTCTL DR replica resources");
            }
        }
    }

    private String buildRemoteReplicaDiskMap(List<RemoteReplicaVolume> volumes) {
        List<String> diskMapEntries = new ArrayList<>();
        for (RemoteReplicaVolume volume : volumes) {
            diskMapEntries.add(String.format("%s=%s", volume.sourceDiskTarget, volume.path));
        }
        return StringUtils.join(diskMapEntries, ";");
    }

    private JsonObject getResponseObject(JsonObject json, String responseKey) {
        if (json == null || !json.has(responseKey) || !json.get(responseKey).isJsonObject()) {
            return null;
        }
        return json.getAsJsonObject(responseKey);
    }

    private void persistRemoteReplicaProtection(UserVmVO userVm, RegisterFtctlProtectionCmd cmd, String backendMode,
                                                RemoteReplicaResources resources) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(userVm.getId());
        boolean existingRecord = protection != null;
        if (protection == null) {
            protection = new FtctlProtectionVO(userVm.getId());
        }
        protection.setMode(cmd.getMode());
        protection.setBackendMode(backendMode);
        protection.setProvisioningBackend(FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED);
        protection.setProvisioningState(FtctlProtectionProvisioningService.STATE_READY);
        protection.setFencingPolicy(cmd.getFencingPolicy());
        protection.setPeerHostId(null);
        protection.setTargetStoragePoolId(null);
        protection.setSecondaryVmId(null);
        protection.setSecondaryVmName(StringUtils.defaultIfBlank(resources.instanceName, resources.name));
        protection.setLastError(null);
        protection.markUpdated();
        if (existingRecord) {
            ftctlProtectionDao.update(protection.getId(), protection);
        } else {
            protection = ftctlProtectionDao.persist(protection);
        }
        persistRemoteReplicaVolumeMappings(userVm, protection, resources);
    }

    private void persistXcoloPortAllocation(long primaryVmId, XcoloPortAllocation allocation) {
        if (allocation == null || !allocation.enabled) {
            return;
        }
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVmId);
        if (protection == null) {
            throw new CloudRuntimeException(String.format("Unable to persist FTCTL x-colo port allocation: active protection not found for VM %s", primaryVmId));
        }
        protection.setXcoloPortAllocationMode(allocation.mode);
        protection.setXcoloPortSlot(allocation.slot);
        protection.markUpdated();
        if (!ftctlProtectionDao.update(protection.getId(), protection)) {
            throw new CloudRuntimeException(String.format("Unable to persist FTCTL x-colo port allocation for VM %s", primaryVmId));
        }
    }

    private void persistRemoteReplicaVolumeMappings(UserVmVO userVm, FtctlProtectionVO protection, RemoteReplicaResources resources) {
        List<VolumeVO> primaryVolumes = volumeDao.findByInstance(userVm.getId());
        if (primaryVolumes == null || primaryVolumes.isEmpty()) {
            return;
        }
        Map<String, RemoteReplicaVolume> remoteVolumesByPrimaryId = new HashMap<>();
        for (RemoteReplicaVolume remoteVolume : resources.volumes) {
            if (StringUtils.isNotBlank(remoteVolume.sourceVolumeId)) {
                remoteVolumesByPrimaryId.put(remoteVolume.sourceVolumeId, remoteVolume);
            }
        }
        for (VolumeVO primaryVolume : primaryVolumes) {
            if (!isProtectedVolumeType(primaryVolume)) {
                continue;
            }
            RemoteReplicaVolume remoteVolume = remoteVolumesByPrimaryId.get(String.valueOf(primaryVolume.getId()));
            if (remoteVolume == null || StringUtils.isBlank(remoteVolume.path)) {
                throw new CloudRuntimeException(String.format("Remote Mold did not return a replica disk path for primary volume %s", primaryVolume.getUuid()));
            }
            FtctlProtectionVolumeVO protectionVolume = ftctlProtectionVolumeDao.findActiveByProtectionIdAndPrimaryVolumeId(protection.getId(), primaryVolume.getId());
            boolean existingRecord = protectionVolume != null;
            if (protectionVolume == null) {
                protectionVolume = new FtctlProtectionVolumeVO(protection.getId(), primaryVolume.getId());
            }
            protectionVolume.setPrimaryDiskPath(primaryVolume.getPath());
            protectionVolume.setDiskLabel(StringUtils.defaultIfBlank(remoteVolume.diskLabel, resolveDiskLabel(primaryVolume)));
            protectionVolume.setSecondaryVolumeId(null);
            protectionVolume.setSecondaryDiskPath(remoteVolume.path);
            protectionVolume.markUpdated();
            if (existingRecord) {
                ftctlProtectionVolumeDao.update(protectionVolume.getId(), protectionVolume);
            } else {
                ftctlProtectionVolumeDao.persist(protectionVolume);
            }
        }
    }

    private void persistRemoteReplicaDetails(Long virtualMachineId, RemoteReplicaResources resources) {
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_ID, resources.vmId);
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_NAME, resources.name);
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_INSTANCE_NAME, resources.instanceName);
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_STATE, resources.state);
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_HOST_ID, resources.hostId);
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_HOST_NAME, resources.hostName);
        if (hasRemoteReplicaStateSnapshot(resources)) {
            putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_REPLICA_VM_STATE_UPDATED,
                    StringUtils.defaultIfBlank(resources.stateUpdated, Instant.now().toString()));
        }
        for (RemoteReplicaVolume volume : resources.volumes) {
            if (StringUtils.isBlank(volume.sourceVolumeId)) {
                continue;
            }
            String prefix = DETAIL_REMOTE_REPLICA_VOLUME_PREFIX + volume.sourceVolumeId + ".";
            putVmDetailIfNotBlank(virtualMachineId, prefix + "id", volume.id);
            putVmDetailIfNotBlank(virtualMachineId, prefix + "name", volume.name);
            putVmDetailIfNotBlank(virtualMachineId, prefix + "path", volume.path);
            putVmDetailIfNotBlank(virtualMachineId, prefix + "state", volume.state);
            putVmDetailIfNotBlank(virtualMachineId, prefix + "disk.label", volume.diskLabel);
        }
    }

    private boolean hasRemoteReplicaStateSnapshot(RemoteReplicaResources resources) {
        return resources != null && (StringUtils.isNotBlank(resources.state) ||
                StringUtils.isNotBlank(resources.hostId) ||
                StringUtils.isNotBlank(resources.hostName));
    }

    private void persistProvisioningFailure(Long virtualMachineId, String provisioningBackend, CloudRuntimeException e) {
        putVmDetail(virtualMachineId, DETAIL_PROVISIONING_BACKEND, provisioningBackend);
        putVmDetail(virtualMachineId, DETAIL_PROVISIONING_STATE, FtctlProtectionProvisioningService.STATE_PROVISIONING_FAILED);
        putVmDetail(virtualMachineId, DETAIL_LAST_ERROR, e.getMessage());
    }

    private void persistRemoteMoldDrDetails(RegisterFtctlProtectionCmd cmd) {
        Long virtualMachineId = cmd.getVirtualMachineId();
        putVmDetail(virtualMachineId, DETAIL_DR_PEER_SITE_TYPE, DR_PEER_SITE_TYPE_REMOTE_MOLD);
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_MOLD_API_URL, cmd.getRemoteMoldApiUrl());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_HOST_ID, cmd.getRemotePeerHostUuid());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_HOST_NAME, cmd.getRemotePeerHostName());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_HOST_ADDRESS, cmd.getRemotePeerHostAddress());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_HOST_BLOCKCOPY_ADDRESS, cmd.getRemotePeerHostBlockcopyAddress());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_SSH_USER, resolveRemotePeerSshUser(cmd));
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_SSH_PORT, resolveRemotePeerSshPort(cmd));
        if (cmd.getRemotePeerSshOverride() != null) {
            putVmDetail(virtualMachineId, DETAIL_REMOTE_PEER_SSH_OVERRIDE, String.valueOf(cmd.getRemotePeerSshOverride()));
        }
        if (cmd.getRemotePeerSshAutoSetup() != null) {
            putVmDetail(virtualMachineId, DETAIL_REMOTE_PEER_SSH_AUTO_SETUP, String.valueOf(cmd.getRemotePeerSshAutoSetup()));
        }
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_PEER_LIBVIRT_URI, resolveRemotePeerLibvirtUri(cmd));
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_TARGET_STORAGE_POOL_ID, cmd.getRemoteTargetStoragePoolUuid());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_TARGET_STORAGE_POOL_NAME, cmd.getRemoteTargetStoragePoolName());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_TARGET_STORAGE_POOL_PATH, cmd.getRemoteTargetStoragePoolPath());
        putVmDetailIfNotBlank(virtualMachineId, DETAIL_REMOTE_TARGET_STORAGE_POOL_TYPE, cmd.getRemoteTargetStoragePoolType());
    }

    private void persistRegistrationFailure(UserVmVO userVm, CloudRuntimeException e, XcoloPortAllocation unusedAllocation) {
        if (userVm == null) {
            return;
        }
        String message = StringUtils.defaultIfBlank(e != null ? e.getMessage() : null, "FTCTL registration failed");
        Long virtualMachineId = userVm.getId();
        putVmDetail(virtualMachineId, DETAIL_LAST_PROTECTION_STATE, "error");
        putVmDetail(virtualMachineId, DETAIL_LAST_TRANSPORT_STATE, "failed");
        putVmDetail(virtualMachineId, DETAIL_LAST_ACTIVE_SIDE, "primary");
        putVmDetail(virtualMachineId, DETAIL_LAST_ADMIN_STATE, "active");
        putVmDetail(virtualMachineId, DETAIL_LAST_FENCING_STATE, "clear");
        putVmDetail(virtualMachineId, DETAIL_LAST_ERROR, message);

        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(virtualMachineId);
        if (protection != null) {
            // Keep a dispatched slot reserved until the host has confirmed runtime cleanup.
            if (unusedAllocation != null && unusedAllocation.slot != null &&
                    Objects.equals(unusedAllocation.slot, protection.getXcoloPortSlot())) {
                protection.setXcoloPortAllocationMode(null);
                protection.setXcoloPortSlot(null);
            }
            protection.setProtectionState("error");
            protection.setTransportState("failed");
            protection.setActiveSide("primary");
            protection.setAdminState("active");
            protection.setFencingState("clear");
            protection.setLastError(message);
            protection.markUpdated();
            ftctlProtectionDao.update(protection.getId(), protection);
        }
        publishFtctlEvent(userVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("FTCTL protection registration failed for VM %s: %s", userVm.getUuid(), message));
    }

    private void applyCloudManagedFtLifecycleGuard(UserVmVO userVm, FtctlProtectionProvisioningContext provisioningContext) {
        if (userVm == null || provisioningContext == null ||
                !"ft".equalsIgnoreCase(StringUtils.trimToEmpty(getDetailValue(userVm.getId(), DETAIL_MODE))) ||
                !FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(StringUtils.trimToEmpty(provisioningContext.getProvisioningBackend()))) {
            return;
        }

        if (StringUtils.isBlank(getDetailValue(userVm.getId(), DETAIL_LIFECYCLE_GUARD_ORIGINAL_HA_ENABLED))) {
            putVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD_ORIGINAL_HA_ENABLED, String.valueOf(userVm.isHaEnabled()));
        }
        putVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD, "ft-cloud-managed-protecting");
        putVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD_STARTED, Instant.now().toString());
        if (userVm.getHostId() != null) {
            putVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID, String.valueOf(userVm.getHostId()));
        }

        if (userVm.isHaEnabled()) {
            UserVmVO update = userVmDao.createForUpdate();
            update.setHaEnabled(false);
            userVmDao.update(userVm.getId(), update);
            userVm.setHaEnabled(false);
            logger.info(String.format("Temporarily disabled Cloud HA for FT cloud-managed lifecycle guard on VM %s", userVm.getUuid()));
        }
    }

    private void releaseCloudManagedFtLifecycleGuard(UserVmVO userVm) {
        if (userVm == null || StringUtils.isBlank(getDetailValue(userVm.getId(), DETAIL_LIFECYCLE_GUARD))) {
            return;
        }

        String originalHaEnabled = getDetailValue(userVm.getId(), DETAIL_LIFECYCLE_GUARD_ORIGINAL_HA_ENABLED);
        if (StringUtils.isNotBlank(originalHaEnabled)) {
            boolean restoreHa = Boolean.parseBoolean(originalHaEnabled);
            if (userVm.isHaEnabled() != restoreHa) {
                UserVmVO update = userVmDao.createForUpdate();
                update.setHaEnabled(restoreHa);
                userVmDao.update(userVm.getId(), update);
                userVm.setHaEnabled(restoreHa);
                logger.info(String.format("Restored Cloud HA=%s after FT lifecycle guard release on VM %s", restoreHa, userVm.getUuid()));
            }
        }

        removeVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD);
        removeVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD_ORIGINAL_HA_ENABLED);
        removeVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID);
        removeVmDetail(userVm.getId(), DETAIL_LIFECYCLE_GUARD_STARTED);
    }

    private StoragePoolVO validateTargetStoragePool(RegisterFtctlProtectionCmd cmd, UserVmVO userVm) {
        if (!isProtectionModeWithTargetStorage(cmd.getMode())) {
            return null;
        }
        if (isRemoteMoldDr(cmd)) {
            return null;
        }
        StoragePoolVO storagePool = primaryDataStoreDao.findById(cmd.getTargetStoragePoolId());
        if (storagePool == null) {
            throw new CloudRuntimeException(String.format("Unable to find FTCTL target primary storage pool with id %s", cmd.getTargetStoragePoolId()));
        }
        if (storagePool.getDataCenterId() != userVm.getDataCenterId()) {
            throw new CloudRuntimeException(String.format("FTCTL target primary storage pool %s is not in VM zone %s",
                    storagePool.getUuid(), userVm.getDataCenterId()));
        }
        return storagePool;
    }

    private void validateFtStoragePlacement(RegisterFtctlProtectionCmd cmd, UserVmVO primary, StoragePoolVO targetPool) {
        HostVO source = hostDao.findById(requireExecutionHostId(primary));
        HostVO peer = hostDao.findById(cmd.getPeerHostId());
        if (source == null || peer == null || source.getId() == peer.getId() ||
                peer.getDataCenterId() != primary.getDataCenterId() || peer.getStatus() != Status.Up ||
                peer.getType() != Host.Type.Routing || peer.getHypervisorType() != HypervisorType.KVM) {
            throw new CloudRuntimeException("FTCTL_FT_PEER_UNAVAILABLE: select a different, available KVM host in the VM zone");
        }
        validateFtPoolConnection(targetPool, peer, "target");
        List<VolumeVO> volumes = volumeDao.findByInstance(primary.getId());
        if (volumes == null || volumes.isEmpty()) {
            throw new CloudRuntimeException("FTCTL_FT_SOURCE_DISK_UNAVAILABLE: the VM needs an available root volume");
        }
        boolean rootVolumeFound = false;
        for (VolumeVO volume : volumes) {
            if (volume.getVolumeType() != Volume.Type.ROOT && volume.getVolumeType() != Volume.Type.DATADISK) {
                continue;
            }
            if (volume.getState() != Volume.State.Ready || volume.getPoolId() == null || StringUtils.isBlank(volume.getPath())) {
                throw new CloudRuntimeException("FTCTL_FT_SOURCE_DISK_UNAVAILABLE: volume " + volume.getUuid() + " is not ready");
            }
            validateFtPoolConnection(primaryDataStoreDao.findById(volume.getPoolId()), source, "source");
            rootVolumeFound |= volume.getVolumeType() == Volume.Type.ROOT;
        }
        if (!rootVolumeFound) {
            throw new CloudRuntimeException("FTCTL_FT_SOURCE_DISK_UNAVAILABLE: the VM needs an available root volume");
        }
    }

    private void validateFtPoolConnection(StoragePoolVO pool, HostVO host, String role) {
        if (pool == null || pool.getStatus() != StoragePoolStatus.Up ||
                storagePoolHostDao.findByPoolHost(pool.getId(), host.getId()) == null) {
            throw new CloudRuntimeException(String.format("FTCTL_FT_POOL_UNAVAILABLE: %s pool %s is not available on host %s",
                    role, pool == null ? "(missing)" : pool.getName(), host.getName()));
        }
    }

    private void reconcileFailedFtProvisioningBeforeRegistration(UserVmVO primary) {
        FtctlProtectionVO active = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        if (active == null) {
            return;
        }
        if (!isCloudManagedFtRuntime(active) ||
                !FtctlProtectionProvisioningService.STATE_PROVISIONING_FAILED.equals(getDetailValue(primary.getId(), DETAIL_PROVISIONING_STATE)) ||
                Boolean.parseBoolean(getDetailValue(primary.getId(), DETAIL_ENABLED))) {
            throw new CloudRuntimeException("FTCTL_FT_ALREADY_REGISTERED: release the existing protection before registering it again");
        }
        releaseCloudManagedStandbyResources(primary, active);
        markProtectionRowsRemoved(active);
    }

    private String resolveTargetStorageScope(RegisterFtctlProtectionCmd cmd, StoragePoolVO storagePool, String backendMode) {
        if ("remote-nbd".equalsIgnoreCase(backendMode)) {
            return "secondary-local";
        }
        if ("shared-blockcopy".equalsIgnoreCase(backendMode)) {
            return "shared";
        }
        if (storagePool != null && storagePool.getScope() != null) {
            switch (storagePool.getScope()) {
                case HOST:
                    return "secondary-local";
                case CLUSTER:
                case ZONE:
                    return "shared";
                default:
                    return storagePool.getScope().name().toLowerCase();
            }
        }
        return cmd.getTargetStorageScope();
    }

    private String resolveBackendMode(RegisterFtctlProtectionCmd cmd, StoragePoolVO storagePool) {
        if (isRemoteMoldDr(cmd)) {
            return "remote-nbd";
        }
        if ("ft".equalsIgnoreCase(StringUtils.trimToEmpty(cmd != null ? cmd.getMode() : null))) {
            String requestedBackendMode = StringUtils.trimToNull(cmd.getBackendMode());
            if (requestedBackendMode == null) {
                return "remote-nbd";
            }
            if (!"remote-nbd".equalsIgnoreCase(requestedBackendMode)) {
                throw new CloudRuntimeException("FTCTL FT mode requires remote-nbd backend mode");
            }
            return requestedBackendMode;
        }
        if (isHostScopedStoragePool(storagePool)) {
            return "remote-nbd";
        }
        if (!isBlank(cmd.getBackendMode())) {
            return cmd.getBackendMode();
        }
        return "shared-blockcopy";
    }

    private String resolveSecondaryTargetDir(RegisterFtctlProtectionCmd cmd, StoragePoolVO storagePool, String backendMode) {
        if (!isBlank(cmd.getSecondaryTargetDir())) {
            return cmd.getSecondaryTargetDir();
        }
        if (isRemoteMoldDr(cmd)) {
            return StringUtils.removeEnd(cmd.getRemoteTargetStoragePoolPath(), "/");
        }
        if (!"remote-nbd".equalsIgnoreCase(backendMode)) {
            return cmd.getSecondaryTargetDir();
        }
        if (storagePool == null || isBlank(storagePool.getPath())) {
            throw new CloudRuntimeException("FTCTL remote-nbd target storage pool path is required");
        }
        return storagePool.getPath().replaceAll("/+$", "");
    }

    private String resolveRemoteNbdExportAddr(RegisterFtctlProtectionCmd cmd, String backendMode) {
        if (!isBlank(cmd.getRemoteNbdExportAddr())) {
            return cmd.getRemoteNbdExportAddr();
        }
        if (!"remote-nbd".equalsIgnoreCase(backendMode)) {
            return cmd.getRemoteNbdExportAddr();
        }
        if ("ft".equalsIgnoreCase(cmd.getMode()) && !isManualXcoloPortAllocation(cmd)) {
            return null;
        }
        if (isRemoteMoldDr(cmd)) {
            String exportAddress = StringUtils.defaultIfBlank(cmd.getRemotePeerHostBlockcopyAddress(), cmd.getRemotePeerHostAddress());
            if (isBlank(exportAddress)) {
                throw new CloudRuntimeException("Unable to resolve FTCTL remote-nbd export address for remote Mold peer host");
            }
            return String.format("%s:10809", exportAddress);
        }
        HostVO peerHost = hostDao.findById(cmd.getPeerHostId());
        if (peerHost == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve FTCTL peer host %s", cmd.getPeerHostId()));
        }
        String exportAddress = resolveHostField(peerHost, HOST_DETAIL_BLOCKCOPY_IP, peerHost.getPrivateIpAddress());
        if (isBlank(exportAddress)) {
            throw new CloudRuntimeException(String.format("Unable to resolve FTCTL remote-nbd export address for peer host %s", cmd.getPeerHostId()));
        }
        return String.format("%s:10809", exportAddress);
    }

    private boolean isManualXcoloPortAllocation(RegisterFtctlProtectionCmd cmd) {
        return "manual".equalsIgnoreCase(StringUtils.trimToEmpty(cmd != null ? cmd.getXcoloPortAllocationMode() : null));
    }

    private String resolveXcoloPortAllocationMode(RegisterFtctlProtectionCmd cmd, String backendMode) {
        if (!"ft".equalsIgnoreCase(cmd.getMode())) {
            return null;
        }
        if (!"remote-nbd".equalsIgnoreCase(backendMode)) {
            throw new CloudRuntimeException("FTCTL FT mode requires remote-nbd backend mode");
        }
        String mode = StringUtils.defaultIfBlank(StringUtils.trimToNull(cmd.getXcoloPortAllocationMode()), "auto").toLowerCase(Locale.ROOT);
        if (!"auto".equals(mode) && !"manual".equals(mode)) {
            throw new CloudRuntimeException(String.format("Unsupported FTCTL x-colo port allocation mode: %s", mode));
        }
        return mode;
    }

    private XcoloPortAllocation resolveManualXcoloPortAllocation(RegisterFtctlProtectionCmd cmd, String remoteNbdExportAddr) {
        EndpointHostPort proxy = parseTcpEndpoint(cmd.getXcoloProxyEndpoint(), "x-colo proxy endpoint");
        EndpointHostPort nbd = parseTcpEndpoint(cmd.getXcoloNbdEndpoint(), "x-colo NBD endpoint");
        EndpointHostPort migrate = parseTcpEndpoint(cmd.getXcoloMigrateUri(), "x-colo migrate URI");
        EndpointHostPort remoteNbd = StringUtils.isBlank(remoteNbdExportAddr)
                ? nbd : parseHostPort(remoteNbdExportAddr, "remote NBD export address");
        if (!remoteNbd.equalsHostPort(nbd)) {
            throw new CloudRuntimeException(String.format("FTCTL remote NBD export address %s must match x-colo NBD endpoint %s",
                    remoteNbd.hostPort(), nbd.hostPort()));
        }
        return new XcoloPortAllocation("manual", null, remoteNbd.hostPort(), cmd.getXcoloProxyEndpoint(), cmd.getXcoloNbdEndpoint(),
                cmd.getXcoloMigrateUri(), 9003, 9004, 9001, 9005, migrate.port, proxy.port, true);
    }

    XcoloPortAllocation reserveAutomaticXcoloPorts(long primaryVmId, String peerAddress) {
        // Every management server uses the same lock and durable protection rows.
        // Hold it only until the slot is persisted, before sending any host commands.
        GlobalLock lock = GlobalLock.getInternLock(FTCTL_XCOLO_PORT_LOCK);
        try {
            if (!lock.lock(30)) {
                throw new CloudRuntimeException("FTCTL x-colo port reservation is busy, retry registration");
            }
            try {
                Set<Integer> usedSlots = collectActiveXcoloPortSlots(primaryVmId);
                for (int slot = 0; slot < FTCTL_XCOLO_AUTO_SLOT_COUNT; slot++) {
                    if (!usedSlots.contains(slot)) {
                        XcoloPortAllocation allocation = buildAutomaticXcoloPortAllocation(peerAddress, slot);
                        persistXcoloPortAllocation(primaryVmId, allocation);
                        return allocation;
                    }
                }
                throw new CloudRuntimeException(String.format("Unable to allocate FTCTL x-colo ports: all %s automatic slots are in use",
                        FTCTL_XCOLO_AUTO_SLOT_COUNT));
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    private XcoloPortAllocation buildAutomaticXcoloPortAllocation(String peerAddress, int slot) {
        int proxyPort = FTCTL_XCOLO_AUTO_PROXY_BASE + slot * FTCTL_XCOLO_AUTO_PORT_STEP;
        int compareLocalPort = FTCTL_XCOLO_AUTO_COMPARE_LOCAL_BASE + slot * FTCTL_XCOLO_AUTO_PORT_STEP;
        int mirrorPort = FTCTL_XCOLO_AUTO_MIRROR_BASE + slot * FTCTL_XCOLO_AUTO_PORT_STEP;
        int comparePort = FTCTL_XCOLO_AUTO_COMPARE_BASE + slot * FTCTL_XCOLO_AUTO_PORT_STEP;
        int compareOutPort = FTCTL_XCOLO_AUTO_COMPARE_OUT_BASE + slot * FTCTL_XCOLO_AUTO_PORT_STEP;
        int controlPort = FTCTL_XCOLO_AUTO_MIGRATE_BASE + slot;
        int remoteNbdPort = FTCTL_XCOLO_AUTO_REMOTE_NBD_BASE + slot;
        String remoteNbdExportAddr = String.format("%s:%s", peerAddress, remoteNbdPort);
        String proxyEndpoint = String.format("tcp:%s:%s", peerAddress, proxyPort);
        String nbdEndpoint = String.format("tcp:%s:%s", peerAddress, remoteNbdPort);
        String migrateUri = String.format("tcp:%s:%s", peerAddress, controlPort);
        return new XcoloPortAllocation("auto", slot, remoteNbdExportAddr, proxyEndpoint, nbdEndpoint, migrateUri,
                mirrorPort, comparePort, compareLocalPort, compareOutPort, controlPort, proxyPort, true);
    }

    private String resolveXcoloPeerAddress(RegisterFtctlProtectionCmd cmd) {
        if (isRemoteMoldDr(cmd)) {
            String address = StringUtils.defaultIfBlank(cmd.getRemotePeerHostBlockcopyAddress(), cmd.getRemotePeerHostAddress());
            if (StringUtils.isBlank(address)) {
                throw new CloudRuntimeException("Unable to resolve FTCTL x-colo peer address for remote Mold peer host");
            }
            return address;
        }
        HostVO peerHost = hostDao.findById(cmd.getPeerHostId());
        if (peerHost == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve FTCTL peer host %s", cmd.getPeerHostId()));
        }
        String address = StringUtils.defaultIfBlank(resolveHostField(peerHost, HOST_DETAIL_XCOLO_DATA_IP, null),
                resolveHostField(peerHost, HOST_DETAIL_BLOCKCOPY_IP, peerHost.getPrivateIpAddress()));
        if (StringUtils.isBlank(address)) {
            throw new CloudRuntimeException(String.format("Unable to resolve FTCTL x-colo peer address for host %s", cmd.getPeerHostId()));
        }
        return address;
    }

    private Set<Integer> collectActiveXcoloPortSlots(Long currentVmId) {
        Set<Integer> used = new HashSet<>();
        List<FtctlProtectionVO> protections = ftctlProtectionDao.listActive();
        if (protections == null) {
            return used;
        }
        for (FtctlProtectionVO protection : protections) {
            if (protection == null || (currentVmId != null && protection.getPrimaryVmId() == currentVmId)) {
                continue;
            }
            if (protection.getXcoloPortSlot() != null) {
                used.add(protection.getXcoloPortSlot());
            }
        }
        return used;
    }

    private EndpointHostPort parseTcpEndpoint(String endpoint, String fieldName) {
        String value = StringUtils.trimToEmpty(endpoint);
        if (!StringUtils.startsWithIgnoreCase(value, "tcp:")) {
            throw new CloudRuntimeException(String.format("FTCTL %s must use tcp:<host>:<port>", fieldName));
        }
        return parseHostPort(StringUtils.substring(value, 4), fieldName);
    }

    private EndpointHostPort parseHostPort(String endpoint, String fieldName) {
        String value = StringUtils.trimToEmpty(endpoint);
        int separator = value.lastIndexOf(':');
        if (separator <= 0 || separator == value.length() - 1) {
            throw new CloudRuntimeException(String.format("FTCTL %s must use <host>:<port>", fieldName));
        }
        String host = StringUtils.trimToEmpty(value.substring(0, separator));
        String portText = StringUtils.trimToEmpty(value.substring(separator + 1));
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new CloudRuntimeException(String.format("FTCTL %s port must be numeric: %s", fieldName, portText));
        }
        if (StringUtils.isBlank(host) || !isValidTcpPort(port)) {
            throw new CloudRuntimeException(String.format("FTCTL %s must use a valid host and TCP port", fieldName));
        }
        return new EndpointHostPort(host, port);
    }

    private boolean isValidTcpPort(int port) {
        return port > 0 && port <= 65535;
    }

    private static final class EndpointHostPort {
        private final String host;
        private final int port;

        private EndpointHostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }

        private String hostPort() {
            return String.format("%s:%s", host, port);
        }

        private boolean equalsHostPort(EndpointHostPort other) {
            return other != null && port == other.port && StringUtils.equalsIgnoreCase(host, other.host);
        }
    }

    private static final class XcoloPortAllocation {
        private final String mode;
        private final Integer slot;
        private final String remoteNbdExportAddr;
        private final String proxyEndpoint;
        private final String nbdEndpoint;
        private final String migrateUri;
        private final int mirrorPort;
        private final int comparePort;
        private final int compareLocalPort;
        private final int compareOutPort;
        private final int controlPort;
        private final int proxyPort;
        private final boolean enabled;

        private XcoloPortAllocation(String mode, Integer slot, String remoteNbdExportAddr, String proxyEndpoint, String nbdEndpoint, String migrateUri,
                                    int mirrorPort, int comparePort, int compareLocalPort, int compareOutPort,
                                    int controlPort, int proxyPort, boolean enabled) {
            this.mode = mode;
            this.slot = slot;
            this.remoteNbdExportAddr = remoteNbdExportAddr;
            this.proxyEndpoint = proxyEndpoint;
            this.nbdEndpoint = nbdEndpoint;
            this.migrateUri = migrateUri;
            this.mirrorPort = mirrorPort;
            this.comparePort = comparePort;
            this.compareLocalPort = compareLocalPort;
            this.compareOutPort = compareOutPort;
            this.controlPort = controlPort;
            this.proxyPort = proxyPort;
            this.enabled = enabled;
        }

        private static XcoloPortAllocation disabled(String remoteNbdExportAddr) {
            return new XcoloPortAllocation(null, null, remoteNbdExportAddr, null, null, null,
                    0, 0, 0, 0, 0, 0, false);
        }
    }

    private boolean isHostScopedStoragePool(StoragePoolVO storagePool) {
        return storagePool != null && storagePool.getScope() != null && "HOST".equalsIgnoreCase(storagePool.getScope().name());
    }

    @Override
    public FtctlHealthResponse getFtctlHealth(GetFtctlHealthCmd cmd) throws CloudRuntimeException {
        UserVmVO requestedVm = validateVirtualMachineExists(cmd.getVirtualMachineId());
        if (isRemoteMoldReplicaStandbyVm(requestedVm.getId())) {
            return buildRemoteMoldStandbyHealthResponse(requestedVm);
        }
        UserVmVO runtimeVm = resolveRuntimeVmForProtectionView(requestedVm);
        FtctlProtectionVO protection = findActiveProtectionForVm(requestedVm.getId());
        Long sourceVmId = protection != null ? protection.getPrimaryVmId() : runtimeVm.getId();
        Long hostId = getExecutionHostId(runtimeVm);
        List<FtctlEventResponse> events = fetchRuntimeEventResponses(runtimeVm, 100);
        FtctlEventResponse latestHealth = findLatestEvent(events, "libvirt.local");
        JsonObject latestHealthDetails = parseJsonObject(latestHealth != null ? latestHealth.getDetails() : null);
        FtctlHealthResponse response = new FtctlHealthResponse();
        response.setObjectName("ftctlhealth");
        response.setVirtualMachineId(requestedVm.getId());
        response.setHostId(hostId);
        response.setHostName(resolveHostName(hostId));
        response.setResult(StringUtils.defaultIfBlank(latestHealth != null ? latestHealth.getResult() : null,
                StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_HEALTH_RESULT), "not_available")));
        response.setUri(StringUtils.defaultIfBlank(getJsonString(latestHealthDetails, "uri"),
                StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_HEALTH_URI), resolvePeerUri(hostId))));
        response.setRc(latestHealth != null && latestHealth.getRc() != null
                ? latestHealth.getRc() : parseIntegerDetail(getDetailValue(sourceVmId, DETAIL_HEALTH_RC)));
        return response;
    }

    @Override
    public FtctlActionResponse executeFtctlAction(Long virtualMachineId, FtctlActionCommand.Action action, boolean force) throws CloudRuntimeException {
        UserVmVO userVm = validateVirtualMachineExists(virtualMachineId);
        validatePrimaryProtectionTarget(userVm);
        ensureNoActiveChangePlan(userVm.getId());
        if (action == FtctlActionCommand.Action.INCIDENT_RESET_GUEST) {
            return recoverFtGuest(userVm);
        }
        if (action == FtctlActionCommand.Action.INCIDENT_COLD_BOOT) {
            return coldRecoverFtGuest(userVm);
        }
        if (action == FtctlActionCommand.Action.PLANNED_STANDBY_MAINTENANCE) {
            return prepareFtctlStandbyMaintenance(userVm);
        }
        if (action == FtctlActionCommand.Action.PLANNED_STOP) {
            return executePlannedFtctlStop(userVm);
        }
        if (action == FtctlActionCommand.Action.PLANNED_SWITCHOVER) {
            return executePlannedFtctlSwitchover(userVm);
        }
        if (action == FtctlActionCommand.Action.FAILBACK) {
            FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(userVm.getId());
            if (isCloudManagedProvisioning(protection) && isCloudManagedFailbackMode(protection)) {
                return executeCloudManagedFailback(userVm, protection, null);
            }
        }
        if (action == FtctlActionCommand.Action.RESUME_PROTECTION) {
            String maintenance = getDetailValue(userVm.getId(), FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL);
            if (StringUtils.isNotBlank(maintenance)) {
                return resumePlannedFtctlStandbyMaintenance(userVm, maintenance);
            }
        }
        return executeFtctlAgentAction(userVm, action, force);
    }

    @Override
    public FtctlActionResponse failbackFtctlProtection(Long virtualMachineId, boolean force, String failbackTargetMoldType,
                                                       String remoteMoldApiUrl, String remoteMoldApiKey, String remoteMoldSecretKey,
                                                       String targetMoldApiUrl, String targetMoldApiKey, String targetMoldSecretKey)
            throws CloudRuntimeException {
        UserVmVO userVm = validateVirtualMachineExists(virtualMachineId);
        validatePrimaryProtectionTarget(userVm);
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(userVm.getId());
        if (isCloudManagedProvisioning(protection) && isCloudManagedFailbackMode(protection)) {
            FailbackTargetContext targetContext = buildFailbackTargetContext(userVm, protection, failbackTargetMoldType,
                    remoteMoldApiUrl, remoteMoldApiKey, remoteMoldSecretKey, targetMoldApiUrl, targetMoldApiKey, targetMoldSecretKey);
            return executeCloudManagedFailback(userVm, protection, targetContext);
        }
        return executeFtctlAgentAction(userVm, FtctlActionCommand.Action.FAILBACK, force);
    }

    @Override
    public FtctlActionResponse releaseFtctlProtection(Long virtualMachineId, boolean force) throws CloudRuntimeException {
        UserVmVO primaryVm = validateVirtualMachineExists(virtualMachineId);
        validatePrimaryProtectionTarget(primaryVm);
        ensureNoActiveChangePlan(primaryVm.getId());
        return releaseFtctlProtectionCore(primaryVm, force);
    }

    private FtctlActionResponse releaseFtctlProtectionCore(UserVmVO primaryVm, boolean force) {
        Long virtualMachineId = primaryVm.getId();
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (protection == null) {
            throw new CloudRuntimeException(String.format("Unable to find active FTCTL protection for VM %s", primaryVm.getUuid()));
        }
        validateReleaseProtectionState(primaryVm, protection, force);

        List<String> forceWarnings = new ArrayList<>();
        FtctlActionResponse response;
        try {
            response = executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.UNPROTECT, force);
        } catch (CloudRuntimeException e) {
            if (!force) {
                if (isCloudManagedFtRuntime(protection)) {
                    markProtectionReleaseFailed(primaryVm, protection, e.getMessage());
                }
                throw e;
            }
            addForcedReleaseWarning(primaryVm, forceWarnings,
                    String.format("Host-side FTCTL unprotect failed; continuing forced release cleanup: %s", e.getMessage()));
            response = buildForcedReleaseFallbackResponse(primaryVm, e.getMessage());
        }
        if (force) {
            try {
                validateUnprotectRuntimeRelease(primaryVm, protection, response);
            } catch (CloudRuntimeException e) {
                addForcedReleaseWarning(primaryVm, forceWarnings,
                        String.format("Host-side FTCTL unprotect cleanup could not be fully verified: %s", e.getMessage()));
            }
        } else {
            validateUnprotectRuntimeRelease(primaryVm, protection, response);
        }
        try {
            releaseCloudManagedStandbyResources(primaryVm, protection);
        } catch (CloudRuntimeException e) {
            if (!force) {
                if (isCloudManagedFtRuntime(protection)) {
                    markProtectionReleaseFailed(primaryVm, protection, e.getMessage());
                }
                throw e;
            }
            addForcedReleaseWarning(primaryVm, forceWarnings,
                    String.format("Cloud-managed standby cleanup failed during forced release: %s", e.getMessage()));
        }
        releaseCloudManagedFtLifecycleGuard(primaryVm);
        markProtectionRowsRemoved(protection);
        clearReleasedProtectionDetails(primaryVm.getId());
        applyForcedReleaseWarnings(response, forceWarnings);
        response.setAction(FtctlActionCommand.Action.UNPROTECT.name());
        response.setProtectionState("disabled");
        response.setTransportState("stopped");
        response.setActiveSide("primary");
        response.setAdminState("inactive");
        response.setFencingState("clear");
        response.setLastError(null);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_RELEASE,
                String.format("%s FTCTL protection for VM %s",
                        force ? "Force released" : "Released", primaryVm.getUuid()));
        return response;
    }

    private void clearReleasedProtectionDetails(long vmId) {
        vmInstanceDetailsDao.listDetails(vmId).stream().map(VMInstanceDetailVO::getName)
                .filter(name -> name.startsWith("ftctl.") && !name.startsWith(DETAIL_FT_RECOVERY)
                        && !FtctlLifecyclePolicy.SHAPE_PLAN_DETAIL.equals(name))
                .forEach(name -> vmInstanceDetailsDao.removeDetail(vmId, name));
    }

    @Override
    public FtctlActionResponse releaseFtctlDrReplicaProtection(Long virtualMachineId, boolean force, boolean cleanupTransport,
                                                               boolean abandonSource) throws CloudRuntimeException {
        UserVmVO replicaVm = validateRemoteMoldReplicaVmForSiteRecovery(virtualMachineId, false);
        List<String> warnings = new ArrayList<>();
        if (cleanupTransport) {
            cleanupReplicaSiteTransportState(replicaVm, force, warnings);
        }
        clearRemoteMoldReplicaSession(replicaVm);
        FtctlActionResponse response = buildReplicaSiteRecoveryActionResponse(replicaVm,
                ReleaseFtctlDrReplicaProtectionCmd.APINAME, warnings.isEmpty() ? "ok" : "warn",
                "Remote FTCTL DR replica protection released without deleting the replica VM or volumes");
        applyForcedReleaseWarnings(response, warnings);
        publishFtctlEvent(replicaVm, EventTypes.EVENT_FTCTL_PROTECTION_RELEASE,
                String.format("Released remote FTCTL DR replica protection for VM %s without deleting replica resources", replicaVm.getUuid()));
        return response;
    }

    @Override
    public FtctlActionResponse adoptFtctlDrReplica(Long virtualMachineId, boolean cleanupTransport) throws CloudRuntimeException {
        UserVmVO replicaVm = validateRemoteMoldReplicaVmForSiteRecovery(virtualMachineId, true);
        List<String> warnings = new ArrayList<>();
        if (cleanupTransport) {
            cleanupReplicaSiteTransportState(replicaVm, true, warnings);
        }
        clearRemoteMoldReplicaSession(replicaVm);
        FtctlActionResponse response = buildReplicaSiteRecoveryActionResponse(replicaVm,
                AdoptFtctlDrReplicaCmd.APINAME, warnings.isEmpty() ? "ok" : "warn",
                "Remote FTCTL DR replica adopted as an independent production VM");
        applyForcedReleaseWarnings(response, warnings);
        publishFtctlEvent(replicaVm, EventTypes.EVENT_FTCTL_PROTECTION_RELEASE,
                String.format("Adopted remote FTCTL DR replica VM %s as an independent production VM", replicaVm.getUuid()));
        return response;
    }

    @Override
    public FtctlActionResponse failbackFtctlDrReplica(Long virtualMachineId,
                                                      String targetMoldApiUrl, String targetMoldApiKey, String targetMoldSecretKey,
                                                      String replicaMoldApiUrl, String replicaMoldApiKey, String replicaMoldSecretKey)
            throws CloudRuntimeException {
        UserVmVO replicaVm = validateRemoteMoldReplicaVmForSiteRecovery(virtualMachineId, true);
        validateReplicaSiteDelegatedFailbackState(replicaVm);

        RemoteMoldCredentials targetMoldCredentials = buildRequiredRemoteMoldCredentials("target/source Mold",
                targetMoldApiUrl, targetMoldApiKey, targetMoldSecretKey);
        RemoteMoldCredentials replicaMoldCredentials = buildRequiredRemoteMoldCredentials("current replica Mold",
                replicaMoldApiUrl, replicaMoldApiKey, replicaMoldSecretKey);

        JsonObject sourceVm = resolveReplicaFailbackSourceVm(replicaVm, targetMoldCredentials);
        String sourceVmUuid = getJsonString(sourceVm, "id");
        validateDelegatedSourceProtection(replicaVm, targetMoldCredentials, sourceVmUuid);

        Map<String, String> params = new HashMap<>();
        params.put("virtualmachineid", sourceVmUuid);
        params.put("failbacktargetmoldtype", FAILBACK_TARGET_MOLD_ORIGINAL_PRIMARY);
        params.put("remotemoldapiurl", replicaMoldCredentials.apiUrl);
        params.put("remotemoldapikey", replicaMoldCredentials.apiKey);
        params.put("remotemoldsecretkey", replicaMoldCredentials.secretKey);
        JsonObject delegatedResponse = callRemoteMoldApi(targetMoldCredentials.apiUrl, targetMoldCredentials.apiKey,
                targetMoldCredentials.secretKey, "failbackFtctlProtection", params);

        String delegatedJobId = getRemoteMoldResponseString(delegatedResponse, "failbackftctlprotectionresponse", "jobid");
        FtctlActionResponse response = buildReplicaSiteDelegatedFailbackResponse(replicaVm, sourceVmUuid, delegatedJobId);
        publishFtctlEvent(replicaVm, EventTypes.EVENT_FTCTL_PROTECTION_FAILBACK,
                String.format("Delegated FTCTL DR replica failback for VM %s to source Mold VM %s%s",
                        replicaVm.getUuid(), sourceVmUuid,
                        StringUtils.isNotBlank(delegatedJobId) ? String.format(" with remote job %s", delegatedJobId) : ""));
        return response;
    }

    private UserVmVO validateRemoteMoldReplicaVmForSiteRecovery(Long virtualMachineId, boolean requireRunning) {
        UserVmVO replicaVm = validateVirtualMachineExists(virtualMachineId);
        if (!isRemoteMoldReplicaStandbyVm(replicaVm.getId())) {
            throw new CloudRuntimeException(String.format("VM %s is not an FTCTL remote DR replica recovery target", replicaVm.getUuid()));
        }
        if (requireRunning && replicaVm.getState() != VirtualMachine.State.Running) {
            throw new CloudRuntimeException(String.format("FTCTL DR replica site recovery requires VM %s to be Running, current state is %s",
                    replicaVm.getUuid(), replicaVm.getState()));
        }
        return replicaVm;
    }

    private void validateReplicaSiteDelegatedFailbackState(UserVmVO replicaVm) {
        if (replicaVm == null || replicaVm.getState() != VirtualMachine.State.Running) {
            throw new CloudRuntimeException("FTCTL DR replica-side failback requires the replica VM to be Running");
        }
    }

    private RemoteMoldCredentials buildRequiredRemoteMoldCredentials(String label, String apiUrl, String apiKey, String secretKey) {
        if (StringUtils.isAnyBlank(apiUrl, apiKey, secretKey)) {
            throw new CloudRuntimeException(String.format("%s API URL, API key, and secret key are required", label));
        }
        return new RemoteMoldCredentials(StringUtils.trim(apiUrl), StringUtils.trim(apiKey), StringUtils.trim(secretKey));
    }

    private JsonObject resolveReplicaFailbackSourceVm(UserVmVO replicaVm, RemoteMoldCredentials targetMoldCredentials) {
        String sourceVmUuid = StringUtils.trimToNull(getDetailValue(replicaVm.getId(), DETAIL_REMOTE_SOURCE_VM_UUID));
        String sourceVmName = StringUtils.trimToNull(getDetailValue(replicaVm.getId(), DETAIL_REMOTE_SOURCE_VM_NAME));
        String sourceVmInstanceName = StringUtils.trimToNull(getDetailValue(replicaVm.getId(), DETAIL_REMOTE_SOURCE_VM_INSTANCE_NAME));

        JsonObject sourceVm = fetchRemoteMoldVirtualMachine(targetMoldCredentials, sourceVmUuid);
        if (sourceVm == null && StringUtils.isNotBlank(sourceVmName)) {
            sourceVm = findRemoteMoldVirtualMachineByName(targetMoldCredentials, sourceVmName);
        }
        if (sourceVm == null && StringUtils.isNotBlank(sourceVmInstanceName)) {
            sourceVm = findRemoteMoldVirtualMachineByName(targetMoldCredentials, sourceVmInstanceName);
        }
        if (sourceVm == null) {
            throw new CloudRuntimeException(String.format(
                    "Replica-side FTCTL DR failback for VM %s requires an existing source VM and source protection row on the target/source Mold. New or rebuilt Mold failback is not available in this delegated build.",
                    replicaVm.getUuid()));
        }
        String resolvedUuid = getJsonString(sourceVm, "id");
        if (StringUtils.isBlank(resolvedUuid)) {
            throw new CloudRuntimeException(String.format("Target/source Mold returned a source VM without an id for replica VM %s",
                    replicaVm.getUuid()));
        }
        return sourceVm;
    }

    private JsonObject findRemoteMoldVirtualMachineByName(RemoteMoldCredentials credentials, String name) {
        if (StringUtils.isBlank(name)) {
            return null;
        }
        Map<String, String> params = new HashMap<>();
        params.put("name", name);
        params.put("listall", "true");
        JsonObject json = callRemoteMoldApi(credentials.apiUrl, credentials.apiKey, credentials.secretKey,
                "listVirtualMachines", params);
        JsonObject vm = extractFirstRemoteMoldVirtualMachine(json);
        if (vm != null) {
            return vm;
        }
        params.clear();
        params.put("keyword", name);
        params.put("listall", "true");
        json = callRemoteMoldApi(credentials.apiUrl, credentials.apiKey, credentials.secretKey,
                "listVirtualMachines", params);
        return extractFirstRemoteMoldVirtualMachine(json);
    }

    private JsonObject extractFirstRemoteMoldVirtualMachine(JsonObject json) {
        JsonArray vms = getResponseArray(json, "listvirtualmachinesresponse", "virtualmachine");
        if (vms == null || vms.size() == 0 || !vms.get(0).isJsonObject()) {
            return null;
        }
        return vms.get(0).getAsJsonObject();
    }

    private void validateDelegatedSourceProtection(UserVmVO replicaVm, RemoteMoldCredentials targetMoldCredentials, String sourceVmUuid) {
        Map<String, String> params = new HashMap<>();
        params.put("virtualmachineid", sourceVmUuid);
        JsonObject json = callRemoteMoldApi(targetMoldCredentials.apiUrl, targetMoldCredentials.apiKey,
                targetMoldCredentials.secretKey, "getFtctlProtection", params);
        JsonObject response = getResponseObject(json, "getftctlprotectionresponse");
        JsonObject protection = getJsonObject(response, "ftctlprotection");
        if (protection == null) {
            protection = response;
        }
        String role = getJsonString(protection, "protectionrole");
        String mode = getJsonString(protection, "mode");
        String enabled = getJsonString(protection, "enabled");
        if (!"primary".equalsIgnoreCase(StringUtils.trimToEmpty(role)) ||
                !"dr".equalsIgnoreCase(StringUtils.trimToEmpty(mode)) ||
                !"true".equalsIgnoreCase(StringUtils.trimToEmpty(enabled))) {
            throw new CloudRuntimeException(String.format(
                    "Replica-side FTCTL DR failback for VM %s can delegate only to a target/source Mold that still has the active source-side DR protection row for VM %s. Use the full replica-controller recovery workflow for a new or rebuilt Mold.",
                    replicaVm.getUuid(), sourceVmUuid));
        }
    }

    private FtctlActionResponse buildReplicaSiteDelegatedFailbackResponse(UserVmVO replicaVm, String sourceVmUuid, String delegatedJobId) {
        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setVirtualMachineId(replicaVm.getId());
        response.setVmName(replicaVm.getInstanceName());
        response.setAction(FailbackFtctlDrReplicaCmd.APINAME);
        response.setResult("delegated");
        response.setExitCode(0);
        response.setOutput(StringUtils.isNotBlank(delegatedJobId)
                ? String.format("Delegated failback to source Mold VM %s, remote job %s", sourceVmUuid, delegatedJobId)
                : String.format("Delegated failback to source Mold VM %s", sourceVmUuid));
        response.setMode("dr");
        response.setProtectionState("failed_over");
        response.setTransportState("failed_over");
        response.setActiveSide("secondary");
        response.setAdminState("active");
        response.setFencingState("clear");
        response.setLastError(null);
        return response;
    }

    private void cleanupReplicaSiteTransportState(UserVmVO replicaVm, boolean force, List<String> warnings) {
        Long hostId = getExecutionHostId(replicaVm);
        if (hostId == null) {
            String warning = String.format("Unable to resolve execution host for replica VM %s; skipped host-side FTCTL transport cleanup",
                    replicaVm.getUuid());
            if (force) {
                addReplicaSiteRecoveryWarning(replicaVm, warnings, warning);
                return;
            }
            throw new CloudRuntimeException(warning);
        }
        String profile = StringUtils.defaultIfBlank(getDetailValue(replicaVm.getId(), DETAIL_REMOTE_SOURCE_VM_INSTANCE_NAME),
                StringUtils.defaultIfBlank(getDetailValue(replicaVm.getId(), DETAIL_REMOTE_SOURCE_VM_NAME), replicaVm.getInstanceName()));
        try {
            FtctlActionCommand unprotectCommand = new FtctlActionCommand(FtctlActionCommand.Action.UNPROTECT, profile);
            unprotectCommand.setForce(true);
            unprotectCommand.setForceCleanup(true);
            unprotectCommand.setWait(UNPROTECT_ACTION_WAIT_SECONDS);
            Answer answer = agentManager.send(hostId, unprotectCommand);
            if (!(answer instanceof FtctlActionAnswer) || !answer.getResult()) {
                throw new CloudRuntimeException(answer != null ? answer.getDetails() : "no answer");
            }
        } catch (CloudRuntimeException | AgentUnavailableException | OperationTimedoutException e) {
            String warning = String.format("Host-side FTCTL replica transport cleanup failed on host %s for VM %s: %s",
                    hostId, replicaVm.getUuid(), e.getMessage());
            if (!force) {
                throw new CloudRuntimeException(warning, e);
            }
            addReplicaSiteRecoveryWarning(replicaVm, warnings, warning);
        }
        try {
            FtctlDrSshAccessCommand removeKeyCommand = new FtctlDrSshAccessCommand(FtctlDrSshAccessCommand.Action.REMOVE_KEY, profile);
            removeKeyCommand.setSshUser(DEFAULT_REMOTE_PEER_SSH_USER);
            Answer answer = agentManager.send(hostId, removeKeyCommand);
            if (!(answer instanceof FtctlSyncAnswer) || !answer.getResult()) {
                throw new CloudRuntimeException(answer != null ? answer.getDetails() : "no answer");
            }
        } catch (CloudRuntimeException | AgentUnavailableException | OperationTimedoutException e) {
            addReplicaSiteRecoveryWarning(replicaVm, warnings,
                    String.format("Replica host DR SSH key cleanup was best-effort and did not complete on host %s for VM %s: %s",
                            hostId, replicaVm.getUuid(), e.getMessage()));
        }
    }

    private void addReplicaSiteRecoveryWarning(UserVmVO replicaVm, List<String> warnings, String warning) {
        String message = StringUtils.abbreviate(StringUtils.defaultString(warning), 1024);
        warnings.add(message);
        logger.warn(message);
        putVmDetail(replicaVm.getId(), DETAIL_DR_RECOVERY_LAST_ERROR, message);
    }

    private void clearRemoteMoldReplicaSession(UserVmVO replicaVm) {
        vmInstanceDetailsDao.removeDetailsWithPrefix(replicaVm.getId(), "ftctl.");
    }

    private FtctlActionResponse buildReplicaSiteRecoveryActionResponse(UserVmVO replicaVm, String action, String result, String output) {
        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setVirtualMachineId(replicaVm.getId());
        response.setVmName(replicaVm.getInstanceName());
        response.setAction(action);
        response.setResult(result);
        response.setExitCode(0);
        response.setOutput(output);
        response.setMode("dr");
        response.setProtectionState("disabled");
        response.setTransportState("stopped");
        response.setActiveSide("primary");
        response.setAdminState("inactive");
        response.setFencingState("clear");
        response.setLastError(null);
        return response;
    }

    private FtctlActionResponse buildForcedReleaseFallbackResponse(UserVmVO primaryVm, String errorMessage) {
        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setVirtualMachineId(primaryVm.getId());
        response.setVmName(primaryVm.getInstanceName());
        response.setAction(FtctlActionCommand.Action.UNPROTECT.name());
        response.setResult("warn");
        response.setOutput(String.format("Forced release continued after host-side FTCTL unprotect failure: %s",
                StringUtils.abbreviate(StringUtils.defaultString(errorMessage), 1024)));
        return response;
    }

    private void addForcedReleaseWarning(UserVmVO primaryVm, List<String> warnings, String warning) {
        String message = StringUtils.abbreviate(StringUtils.defaultString(warning), 1024);
        warnings.add(message);
        logger.warn(message);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_RELEASE,
                String.format("FTCTL forced protection release warning for VM %s: %s",
                        primaryVm.getUuid(), StringUtils.abbreviate(message, 512)));
    }

    private void applyForcedReleaseWarnings(FtctlActionResponse response, List<String> warnings) {
        if (warnings.isEmpty()) {
            return;
        }
        response.setResult("warn");
        String warningOutput = String.format("Forced release warnings: %s", StringUtils.join(warnings, "; "));
        response.setOutput(StringUtils.trimToEmpty(response.getOutput()) + "\n" + warningOutput);
    }

    private void validateReleaseProtectionState(UserVmVO primaryVm, FtctlProtectionVO protection, boolean force) {
        if (force) {
            return;
        }
        String activeSide = StringUtils.trimToEmpty(protection.getActiveSide()).toLowerCase(Locale.ROOT);
        if (isCloudManagedFtRuntime(protection)) {
            String current = StringUtils.trimToEmpty(protection.getProtectionState()).toLowerCase(Locale.ROOT);
            String fence = StringUtils.trimToEmpty(protection.getFencingState()).toLowerCase(Locale.ROOT);
            if (!Set.of("", "primary", "unknown").contains(activeSide)) {
                throw new CloudRuntimeException("FT protection release requires the original VM to be authoritative. Fail back first.");
            }
            if (primaryVm.getState() != VirtualMachine.State.Running) {
                throw new CloudRuntimeException("FT protection release requires the original VM to be running.");
            }
            if (Set.of("pairing", "failover_required", "failing_over", "failed_over", "failing_back").contains(current)
                    || !Set.of("", "unknown", "clear", "cleared").contains(fence)) {
                throw new CloudRuntimeException("Finish the pending FT operation and clear fencing before releasing protection.");
            }
            return;
        }
        if (StringUtils.isNotBlank(activeSide) && !"primary".equals(activeSide)) {
            throw new CloudRuntimeException(String.format("FTCTL protection release for VM %s requires active side primary, current active side is %s. Fail back first.",
                    primaryVm.getUuid(), protection.getActiveSide()));
        }
    }

    private void validateUnprotectRuntimeRelease(UserVmVO primaryVm, FtctlProtectionVO protection, FtctlActionResponse response) {
        boolean managedFt = isCloudManagedFtRuntime(protection);
        boolean remoteNbd = "remote-nbd".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getBackendMode()));
        if (!managedFt && !remoteNbd) {
            return;
        }
        String output = StringUtils.trimToEmpty(response.getOutput());
        String reason = managedFt ? "ft_runtime_release_unverified" : "remote_nbd_release_unverified";
        try {
            JsonObject object = JsonParser.parseString(output).getAsJsonObject();
            if (managedFt && (!"ok".equals(getJsonString(object, "result"))
                    || !Objects.equals(primaryVm.getInstanceName(), getJsonString(object, "vm"))
                    || !Boolean.TRUE.equals(getJsonBoolean(object, "runtime_release_confirmed")))) {
                throw new IllegalArgumentException("Host confirmation for the original VM is missing");
            }
            if (remoteNbd && (!Boolean.TRUE.equals(getJsonBoolean(object, "remote_nbd_required"))
                    || !Boolean.TRUE.equals(getJsonBoolean(object, "remote_nbd_released")))) {
                throw new IllegalArgumentException("Remote NBD teardown was not confirmed");
            }
        } catch (RuntimeException e) {
            String message = String.format("%s for VM %s: %s", reason, primaryVm.getUuid(), e.getMessage());
            markProtectionReleaseFailed(primaryVm, protection, message);
            throw new CloudRuntimeException(message, e);
        }
    }

    private void markProtectionReleaseFailed(UserVmVO primaryVm, FtctlProtectionVO protection, String lastError) {
        protection.setProtectionState("error");
        protection.setTransportState("failed");
        protection.setLastError(StringUtils.abbreviate(lastError, 1024));
        ftctlProtectionDao.update(protection.getId(), protection);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_RELEASE,
                String.format("FTCTL protection release failed for VM %s: %s", primaryVm.getUuid(), StringUtils.abbreviate(lastError, 512)));
    }

    private void releaseCloudManagedStandbyResources(UserVmVO primaryVm, FtctlProtectionVO protection) {
        if (!isCloudManagedProvisioning(protection) ||
                (protection.getSecondaryVmId() == null && !isCloudManagedFtRuntime(protection))) {
            return;
        }
        List<Long> secondaryVolumeIds = collectSecondaryVolumeIdsForProtection(protection);
        UserVmVO secondaryVm = protection.getSecondaryVmId() == null ? null : userVmDao.findById(protection.getSecondaryVmId());
        if (secondaryVm == null || secondaryVm.getRemoved() != null) {
            destroySecondaryVolumes(primaryVm, secondaryVolumeIds);
            return;
        }
        if (secondaryVm.getState() == VirtualMachine.State.Running) {
            stopSecondaryVmForProtectionRelease(primaryVm, secondaryVm);
            secondaryVm = validateVirtualMachineExists(secondaryVm.getId());
        }
        try {
            userVmService.destroyVm(secondaryVm.getId(), true);
            UserVmVO destroyedSecondaryVm = userVmDao.findById(secondaryVm.getId());
            if (destroyedSecondaryVm != null && destroyedSecondaryVm.getRemoved() == null) {
                boolean expunged = userVmManager.expunge(destroyedSecondaryVm);
                if (!expunged) {
                    throw new CloudRuntimeException(String.format("Cloud-managed expunge returned false for FTCTL secondary VM %s", secondaryVm.getUuid()));
                }
            }
            destroySecondaryVolumes(primaryVm, secondaryVolumeIds);
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Destroyed and expunged FTCTL secondary VM %s during protection release for primary VM %s",
                            secondaryVm.getUuid(), primaryVm.getUuid()));
        } catch (ResourceUnavailableException | ConcurrentOperationException e) {
            throw new CloudRuntimeException(String.format("Unable to destroy FTCTL secondary VM %s for primary VM %s during protection release",
                    secondaryVm.getUuid(), primaryVm.getUuid()), e);
        }
    }

    private List<Long> collectSecondaryVolumeIdsForProtection(FtctlProtectionVO protection) {
        List<Long> secondaryVolumeIds = new ArrayList<>();
        List<FtctlProtectionVolumeVO> volumes = ftctlProtectionVolumeDao.listActiveByProtectionId(protection.getId());
        if (volumes != null) {
            for (FtctlProtectionVolumeVO volume : volumes) {
                if (volume.getSecondaryVolumeId() != null && !secondaryVolumeIds.contains(volume.getSecondaryVolumeId())) {
                    secondaryVolumeIds.add(volume.getSecondaryVolumeId());
                }
            }
        }
        if (protection.getSecondaryVmId() != null) {
            List<VolumeVO> attachedVolumes = volumeDao.findByInstance(protection.getSecondaryVmId());
            if (attachedVolumes != null) {
                for (VolumeVO volume : attachedVolumes) {
                    if (volume != null && !secondaryVolumeIds.contains(volume.getId())) {
                        secondaryVolumeIds.add(volume.getId());
                    }
                }
            }
        }
        return secondaryVolumeIds;
    }

    private void destroySecondaryVolumes(UserVmVO primaryVm, List<Long> secondaryVolumeIds) {
        if (secondaryVolumeIds == null || secondaryVolumeIds.isEmpty()) {
            return;
        }
        for (Long volumeId : secondaryVolumeIds) {
            VolumeVO volume = volumeId != null ? volumeDao.findById(volumeId) : null;
            if (volume == null || volume.getRemoved() != null || volume.getState() == Volume.State.Expunged) {
                continue;
            }
            if (volume.getInstanceId() != null) {
                volumeDao.detachVolume(volume.getId());
            }
            try {
                volumeApiService.destroyVolume(volume.getId(), CallContext.current().getCallingAccount(), true, true);
            } catch (RuntimeException e) {
                throw new CloudRuntimeException(String.format("Unable to destroy FTCTL secondary volume %s for primary VM %s during protection release",
                        volume.getUuid(), primaryVm.getUuid()), e);
            }
        }
    }

    private void stopSecondaryVmForProtectionRelease(UserVmVO primaryVm, UserVmVO secondaryVm) {
        try {
            userVmService.stopFtctlSecondaryVm(secondaryVm.getId());
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Stopped FTCTL secondary VM %s during protection release for primary VM %s",
                            secondaryVm.getUuid(), primaryVm.getUuid()));
        } catch (ConcurrentOperationException e) {
            throw new CloudRuntimeException(String.format("Unable to stop FTCTL secondary VM %s for primary VM %s during protection release",
                    secondaryVm.getUuid(), primaryVm.getUuid()), e);
        }
    }

    private void markProtectionRowsRemoved(FtctlProtectionVO protection) {
        List<FtctlProtectionVolumeVO> volumes = ftctlProtectionVolumeDao.listActiveByProtectionId(protection.getId());
        if (volumes != null) {
            for (FtctlProtectionVolumeVO volume : volumes) {
                volume.markRemoved();
                ftctlProtectionVolumeDao.update(volume.getId(), volume);
                ftctlProtectionVolumeDao.remove(volume.getId());
            }
        }
        protection.setProtectionState("disabled");
        protection.setTransportState("stopped");
        protection.setActiveSide("primary");
        protection.setAdminState("inactive");
        protection.setFencingState("clear");
        protection.setLastError(null);
        protection.markRemoved();
        ftctlProtectionDao.update(protection.getId(), protection);
        ftctlProtectionDao.remove(protection.getId());
    }

    private FtctlActionResponse executeFtctlAgentAction(UserVmVO userVm, FtctlActionCommand.Action action, boolean force) throws CloudRuntimeException {
        Long hostId = requireExecutionHostId(userVm);
        boolean managedFtFailback = action == FtctlActionCommand.Action.FAILBACK
                && isCloudManagedFtRuntime(ftctlProtectionDao.findActiveByPrimaryVmId(userVm.getId()));
        try {
            if (managedFtFailback) {
                validateAutomaticallyFencedFtFailback(userVm, hostId);
            }
            // A host without the live operation must fail instead of using the
            // legacy stop-and-restart path for a managed FT failback.
            FtctlActionCommand.Action agentAction = managedFtFailback ? FtctlActionCommand.Action.FAILBACK_LIVE : action;
            FtctlActionCommand actionCommand = new FtctlActionCommand(agentAction, userVm.getInstanceName());
            actionCommand.setForce(force || action == FtctlActionCommand.Action.FAILOVER || action == FtctlActionCommand.Action.FAILOVER_PREPARE ||
                    action == FtctlActionCommand.Action.FAILBACK ||
                    action == FtctlActionCommand.Action.FAILBACK_SYNC || action == FtctlActionCommand.Action.FAILBACK_FINALIZE ||
                    action == FtctlActionCommand.Action.FAILBACK_REPROTECT ||
                    action == FtctlActionCommand.Action.UNPROTECT);
            actionCommand.setForceCleanup(force && action == FtctlActionCommand.Action.UNPROTECT);
            if (action == FtctlActionCommand.Action.FAILBACK ||
                    action == FtctlActionCommand.Action.FAILBACK_FINALIZE || action == FtctlActionCommand.Action.FAILBACK_REPROTECT) {
                actionCommand.setWait(FAILBACK_ACTION_WAIT_SECONDS);
            } else if (action == FtctlActionCommand.Action.UNPROTECT || action == FtctlActionCommand.Action.PLANNED_STANDBY_MAINTENANCE) {
                actionCommand.setWait(UNPROTECT_ACTION_WAIT_SECONDS);
            }
            FtctlActionAnswer actionAnswer = managedFtFailback
                    ? sendManagedFtFailback(hostId, actionCommand, userVm)
                    : sendFtctlActionWithLockRetry(hostId, actionCommand, userVm);
            return buildFtctlActionResponse(userVm, action, actionAnswer);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(String.format("Unable to execute FTCTL action %s for VM %s", action, userVm.getUuid()), e);
        }
    }

    private FtctlActionAnswer sendManagedFtFailback(Long hostId, FtctlActionCommand command, UserVmVO primary)
            throws OperationTimedoutException, AgentUnavailableException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(FTCTL_ACTION_LOCK_RETRY_TIMEOUT_MILLIS);
        while (true) {
            Answer answer = agentManager.send(hostId, command);
            if (!(answer instanceof FtctlActionAnswer)) {
                break;
            }
            FtctlActionAnswer action = (FtctlActionAnswer) answer;
            if (action.getResult()) {
                return action;
            }
            if (!isRetryableFtctlLock(action)) {
                break;
            }
            String holder = getJsonString(parseJsonObject(action.getOutput()), "holder_command");
            // A periodic check can hold the VM lock briefly. Never queue behind another user failback.
            if (!"reconcile".equals(holder) || System.nanoTime() >= deadline) {
                throw new CloudRuntimeException("An FT operation is already running for this VM. Refresh its protection status.");
            }
            sleepBeforeFtctlLockRetry(command.getAction(), primary);
        }
        FtctlStatusAnswer status = fetchRuntimeStatus(primary);
        if (status != null) {
            persistRuntimeState(primary, status);
            if (StringUtils.isNotBlank(status.getLastError())) {
                throw new CloudRuntimeException(status.getLastError());
            }
        }
        throw new CloudRuntimeException("FT failback did not complete. Check the last operation in the protection tab.");
    }

    private void validateAutomaticallyFencedFtFailback(UserVmVO primary, Long hostId)
            throws AgentUnavailableException, OperationTimedoutException {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        if (!isCloudManagedFtRuntime(protection) ||
                !Set.of("ipmi-fenced", "vm-fenced").contains(StringUtils.trimToEmpty(protection.getFencingState()))) {
            return;
        }
        HostVO host = hostDao.findById(hostId);
        String originalHostId = getDetailValue(primary.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID);
        boolean originalHostReady = host != null && host.getStatus() == Status.Up && hostId.toString().equals(originalHostId);
        if (originalHostReady && "primary".equals(protection.getActiveSide())
                && "reprotect".equals(getDetailValue(primary.getId(), DETAIL_FT_FAILBACK_RETRY))) {
            return;
        }
        if (!originalHostReady || !"secondary".equals(protection.getActiveSide())
                || !"failed_over".equals(protection.getProtectionState()) || !"colo_failover".equals(protection.getTransportState())) {
            throw new CloudRuntimeException("FT failback requires the original host online and the original VM stopped after fencing.");
        }
        Answer answer = agentManager.send(hostId, new CheckVirtualMachineCommand(primary.getInstanceName()));
        if (!(answer instanceof CheckVirtualMachineAnswer) || !answer.getResult()
                || ((CheckVirtualMachineAnswer) answer).getState() != VirtualMachine.PowerState.PowerOff) {
            throw new CloudRuntimeException("FT failback could not verify that the original VM is stopped after fencing.");
        }
    }

    private FtctlActionAnswer sendFtctlActionWithLockRetry(Long hostId, FtctlActionCommand actionCommand, UserVmVO userVm)
            throws AgentUnavailableException, OperationTimedoutException {
        long deadline = System.currentTimeMillis() + FTCTL_ACTION_LOCK_RETRY_TIMEOUT_MILLIS;
        int attempt = 0;
        while (true) {
            attempt++;
            Answer answer = agentManager.send(hostId, actionCommand);
            if (!(answer instanceof FtctlActionAnswer)) {
                throw new CloudRuntimeException(String.format("Unexpected FTCTL action answer type for VM %s", userVm.getUuid()));
            }
            FtctlActionAnswer actionAnswer = (FtctlActionAnswer) answer;
            if (actionAnswer.getResult()) {
                if (attempt > 1) {
                    logger.info(String.format("FTCTL action %s for VM %s succeeded after %s lock retry attempt(s)",
                            actionCommand.getAction(), userVm.getUuid(), attempt - 1));
                }
                return actionAnswer;
            }
            if (!isRetryableFtctlLock(actionAnswer)) {
                throw new CloudRuntimeException(String.format("FTCTL action %s failed for VM %s: %s",
                        actionCommand.getAction(), userVm.getUuid(), actionAnswer.getDetails()));
            }
            if (isManualFailoverContinuationAction(actionCommand.getAction()) &&
                    isManualFailoverTerminalSuccess(ftctlProtectionDao.findActiveByPrimaryVmId(userVm.getId()))) {
                throw new FtctlActionLockedException(String.format("FTCTL action %s for VM %s was locked after final failover state had already converged: %s",
                        actionCommand.getAction(), userVm.getUuid(), actionAnswer.getDetails()), actionAnswer);
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new FtctlActionLockedException(String.format("FTCTL action %s for VM %s remained locked after %s ms: %s",
                        actionCommand.getAction(), userVm.getUuid(), FTCTL_ACTION_LOCK_RETRY_TIMEOUT_MILLIS,
                        actionAnswer.getDetails()), actionAnswer);
            }
            logger.info(String.format("FTCTL action %s for VM %s is locked by another ftctl process; retrying in %s ms",
                    actionCommand.getAction(), userVm.getUuid(), FTCTL_ACTION_LOCK_RETRY_INTERVAL_MILLIS));
            sleepBeforeFtctlLockRetry(actionCommand.getAction(), userVm);
        }
    }

    private void sleepBeforeFtctlLockRetry(FtctlActionCommand.Action action, UserVmVO userVm) {
        try {
            Thread.sleep(FTCTL_ACTION_LOCK_RETRY_INTERVAL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloudRuntimeException(String.format("Interrupted while waiting to retry FTCTL action %s for VM %s",
                    action, userVm.getUuid()), e);
        }
    }

    private boolean isRetryableFtctlLock(FtctlActionAnswer actionAnswer) {
        if (actionAnswer == null) {
            return false;
        }
        if (Integer.valueOf(FTCTL_ACTION_LOCK_EXIT_CODE).equals(actionAnswer.getExitCode())) {
            return true;
        }
        if ("locked".equalsIgnoreCase(StringUtils.trimToEmpty(actionAnswer.getFtctlResult()))) {
            return true;
        }
        String details = StringUtils.defaultString(actionAnswer.getDetails());
        String output = StringUtils.defaultString(actionAnswer.getOutput());
        return details.contains("\"result\":\"locked\"") || output.contains("\"result\":\"locked\"");
    }

    private boolean isManualFailoverContinuationAction(FtctlActionCommand.Action action) {
        return action == FtctlActionCommand.Action.FENCE_CONFIRM || action == FtctlActionCommand.Action.FAILOVER;
    }

    private FtctlActionResponse buildFtctlActionResponse(UserVmVO userVm, FtctlActionCommand.Action action, FtctlActionAnswer actionAnswer) {
        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setVirtualMachineId(userVm.getId());
        response.setVmName(userVm.getInstanceName());
        response.setAction(action.name());
        response.setResult(actionAnswer.getFtctlResult());
        response.setExitCode(actionAnswer.getExitCode());
        response.setOutput(actionAnswer.getOutput());
        FtctlStatusAnswer statusAnswer = fetchRuntimeStatus(userVm);
        if (statusAnswer != null) {
            response.setMode(statusAnswer.getMode());
            response.setProtectionState(statusAnswer.getProtectionState());
            response.setTransportState(statusAnswer.getTransportState());
            response.setActiveSide(statusAnswer.getActiveSide());
            response.setAdminState(statusAnswer.getAdminState());
            response.setFencingState(statusAnswer.getFencingState());
            response.setLastError(statusAnswer.getLastError());
            persistRuntimeState(userVm, statusAnswer);
            updateFailoverReadyMarker(userVm, action, statusAnswer);
        }
        publishFtctlEvent(userVm, resolveFtctlActionEventType(action),
                String.format("Executed FTCTL action %s for VM %s", action.name(), userVm.getUuid()));
        return response;
    }

    private boolean isCloudManagedProvisioning(FtctlProtectionVO protection) {
        return protection != null &&
                FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(StringUtils.trimToEmpty(protection.getProvisioningBackend()));
    }

    private FtctlActionResponse executeCloudManagedFailback(UserVmVO primaryVm, FtctlProtectionVO protection, FailbackTargetContext targetContext) {
        FtctlProtectionVO latestProtection = syncFailbackRuntimeStateAndRefreshProtection(primaryVm);
        if (isCloudManagedFailbackReverseReady(latestProtection)) {
            FailbackTargetContext effectiveContext = targetContext != null ? targetContext : loadCloudManagedFailbackContext(primaryVm, latestProtection);
            continueCloudManagedFailbackAfterReverseSync(primaryVm, latestProtection, effectiveContext, true);
            latestProtection = refreshProtection(primaryVm);
            return buildActionResponseFromProtection(primaryVm, FtctlActionCommand.Action.FAILBACK, latestProtection,
                    "cloud-managed failback cutback continued");
        }
        if (isCloudManagedFailbackInProgress(latestProtection)) {
            storeCloudManagedFailbackContext(primaryVm, latestProtection, targetContext);
            latestProtection = refreshProtection(primaryVm);
            return buildActionResponseFromProtection(primaryVm, FtctlActionCommand.Action.FAILBACK, latestProtection,
                    "cloud-managed failback already in progress");
        }

        storeCloudManagedFailbackContext(primaryVm, latestProtection, targetContext);
        try {
            FtctlActionResponse response = executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FAILBACK_SYNC, true);
            response.setAction(FtctlActionCommand.Action.FAILBACK.name());
            latestProtection = syncFailbackRuntimeStateAndRefreshProtection(primaryVm);
            if (isCloudManagedFailbackReverseReady(latestProtection)) {
                FailbackTargetContext effectiveContext = targetContext != null ? targetContext : loadCloudManagedFailbackContext(primaryVm, latestProtection);
                continueCloudManagedFailbackAfterReverseSync(primaryVm, latestProtection, effectiveContext, true);
                latestProtection = refreshProtection(primaryVm);
                return buildActionResponseFromProtection(primaryVm, FtctlActionCommand.Action.FAILBACK, latestProtection,
                        "cloud-managed failback cutback continued after reverse sync ready");
            }
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Started cloud-managed FTCTL failback reverse sync for VM %s", primaryVm.getUuid()));
            return response;
        } catch (RuntimeException e) {
            clearCloudManagedFailbackContext(latestProtection);
            throw e;
        }
    }

    private void reconcileCloudManagedFailbacks() {
        pruneExpiredCloudManagedFailbackContexts();
        List<FtctlProtectionVO> protections = ftctlProtectionDao.listActiveByProtectionState("failing_back");
        for (FtctlProtectionVO protection : protections) {
            UserVmVO primaryVm = protection != null ? userVmDao.findById(protection.getPrimaryVmId()) : null;
            if (primaryVm == null || primaryVm.getRemoved() != null) {
                continue;
            }
            try {
                reconcileCloudManagedFailback(primaryVm, protection);
            } catch (RuntimeException e) {
                logger.warn(String.format("Unable to reconcile cloud-managed FTCTL failback for VM %s", primaryVm.getUuid()), e);
            }
        }
    }

    private FtctlProtectionVO syncFailbackRuntimeStateAndRefreshProtection(UserVmVO primaryVm) {
        FtctlStatusAnswer statusAnswer = fetchRuntimeStatus(primaryVm);
        if (statusAnswer != null) {
            persistRuntimeState(primaryVm, statusAnswer);
        }
        return refreshProtection(primaryVm);
    }

    private void reconcileCloudManagedFailback(UserVmVO primaryVm, FtctlProtectionVO protection) {
        if (!isCloudManagedFailbackCandidate(protection)) {
            return;
        }
        FtctlStatusAnswer statusAnswer = fetchRuntimeStatus(primaryVm);
        if (statusAnswer != null) {
            persistRuntimeState(primaryVm, statusAnswer);
        }
        FtctlProtectionVO latestProtection = refreshProtection(primaryVm);
        if (isCloudManagedFailbackReverseReady(latestProtection)) {
            continueCloudManagedFailbackAfterReverseSync(primaryVm, latestProtection,
                    loadCloudManagedFailbackContext(primaryVm, latestProtection), false);
        } else if (isCloudManagedFailbackInProgress(latestProtection)) {
            touchCloudManagedFailbackContext(latestProtection);
        }
    }

    private void continueCloudManagedFailbackAfterReverseSync(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                             FailbackTargetContext targetContext, boolean operatorRequested) {
        Object marker = new Object();
        if (cloudManagedFailbackCutbackLocks.putIfAbsent(protection.getId(), marker) != null) {
            return;
        }
        try {
            FtctlProtectionVO latestProtection = refreshProtection(primaryVm);
            if (!isCloudManagedFailbackReverseReady(latestProtection)) {
                return;
            }
            if (isRemoteMoldDrProtection(primaryVm, latestProtection)) {
                continueRemoteMoldDrFailbackAfterReverseSync(primaryVm, latestProtection, targetContext, operatorRequested);
                return;
            }
            UserVmVO secondaryVm = resolveSecondaryVmForManualFailover(primaryVm, latestProtection);
            Long primaryHostId = requireExecutionHostId(primaryVm);

            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Stopping FTCTL secondary VM %s during cloud-managed failback for primary VM %s",
                            secondaryVm.getUuid(), primaryVm.getUuid()));
            stopSecondaryVmForCloudManagedFailback(primaryVm, secondaryVm);

            executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FAILBACK_FINALIZE, true);

            latestProtection = refreshProtection(primaryVm);
            secondaryVm = validateVirtualMachineExists(secondaryVm.getId());
            handoffNicIdentityToPrimary(primaryVm, secondaryVm, latestProtection);

            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Starting FTCTL primary VM %s during cloud-managed failback", primaryVm.getUuid()));
            startPrimaryVmForCloudManagedFailback(primaryVm, primaryHostId);

            UserVmVO refreshedPrimaryVm = validateVirtualMachineExists(primaryVm.getId());
            executeFtctlAgentAction(refreshedPrimaryVm, FtctlActionCommand.Action.FAILBACK_REPROTECT, true);
            publishFtctlEvent(refreshedPrimaryVm, EventTypes.EVENT_FTCTL_PROTECTION_FAILBACK,
                    String.format("Executed cloud-managed FTCTL failback for VM %s", refreshedPrimaryVm.getUuid()));
            clearCloudManagedFailbackContext(latestProtection);
        } catch (RuntimeException e) {
            clearCloudManagedFailbackContext(protection);
            markCloudManagedFailbackFailed(primaryVm, protection, e);
            throw e;
        } finally {
            cloudManagedFailbackCutbackLocks.remove(protection.getId(), marker);
        }
    }

    private void continueRemoteMoldDrFailbackAfterReverseSync(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                              FailbackTargetContext targetContext, boolean operatorRequested) {
        if (targetContext == null || targetContext.remoteMoldCredentials == null) {
            if (operatorRequested) {
                throw new CloudRuntimeException(String.format(
                        "FTCTL DR remote Mold failback for VM %s requires one-time remote Mold API URL, API key, and secret key",
                        primaryVm.getUuid()));
            }
            markCloudManagedFailbackCutbackRequired(primaryVm, protection, "cloud_managed_failback_context_required");
            logger.info(String.format("FTCTL DR remote Mold failback for VM %s is waiting for operator-provided target Mold credentials",
                    primaryVm.getUuid()));
            return;
        }
        if (FAILBACK_TARGET_MOLD_NEW.equals(targetContext.targetMoldType)) {
            throw new CloudRuntimeException(String.format(
                    "FTCTL DR failback to a new target Mold for VM %s requires target primary reprovisioning and is not available in this build",
                    primaryVm.getUuid()));
        }

        Long primaryHostId = requireExecutionHostId(primaryVm);
        RemoteMoldCredentials remoteMoldCredentials = targetContext.remoteMoldCredentials;

        try {
            stopRemoteMoldReplicaVmForCloudManagedFailback(primaryVm, remoteMoldCredentials);
        } catch (CloudRuntimeException e) {
            if (!operatorRequested && isRemoteMoldCutbackCredentialRetryable(e)) {
                markCloudManagedFailbackCutbackRequired(primaryVm, protection, "remote_mold_cutback_requires_operator_retry");
                clearCloudManagedFailbackContext(protection);
                logger.warn(String.format("FTCTL DR remote Mold failback for VM %s needs fresh operator credentials for cutback: %s",
                        primaryVm.getUuid(), StringUtils.abbreviate(e.getMessage(), 256)));
                return;
            }
            throw e;
        }

        executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FAILBACK_FINALIZE, true);

        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Starting FTCTL primary VM %s during DR remote Mold cloud-managed failback", primaryVm.getUuid()));
        startPrimaryVmForCloudManagedFailback(primaryVm, primaryHostId);

        UserVmVO refreshedPrimaryVm = validateVirtualMachineExists(primaryVm.getId());
        executeFtctlAgentAction(refreshedPrimaryVm, FtctlActionCommand.Action.FAILBACK_REPROTECT, true);
        publishFtctlEvent(refreshedPrimaryVm, EventTypes.EVENT_FTCTL_PROTECTION_FAILBACK,
                String.format("Executed DR remote Mold cloud-managed FTCTL failback for VM %s", refreshedPrimaryVm.getUuid()));
        clearCloudManagedFailbackContext(protection);
    }

    private void storeCloudManagedFailbackContext(UserVmVO primaryVm, FtctlProtectionVO protection, FailbackTargetContext targetContext) {
        if (targetContext == null || protection == null || protection.getId() <= 0) {
            return;
        }
        cloudManagedFailbackContexts.put(protection.getId(), new FailbackOperationContext(targetContext));
        logger.info(String.format("Stored transient FTCTL failback operation context for VM %s protection %s target Mold type %s",
                primaryVm != null ? primaryVm.getUuid() : "unknown", protection.getId(), targetContext.targetMoldType));
    }

    private FailbackTargetContext loadCloudManagedFailbackContext(UserVmVO primaryVm, FtctlProtectionVO protection) {
        if (protection == null || protection.getId() <= 0) {
            return null;
        }
        FailbackOperationContext context = cloudManagedFailbackContexts.get(protection.getId());
        if (context == null) {
            return null;
        }
        if (context.isExpired()) {
            cloudManagedFailbackContexts.remove(protection.getId(), context);
            logger.info(String.format("Expired transient FTCTL failback operation context for VM %s protection %s",
                    primaryVm != null ? primaryVm.getUuid() : "unknown", protection.getId()));
            return null;
        }
        context.touch();
        return context.targetContext;
    }

    private void touchCloudManagedFailbackContext(FtctlProtectionVO protection) {
        if (protection == null || protection.getId() <= 0) {
            return;
        }
        FailbackOperationContext context = cloudManagedFailbackContexts.get(protection.getId());
        if (context != null) {
            if (context.isExpired()) {
                cloudManagedFailbackContexts.remove(protection.getId(), context);
            } else {
                context.touch();
            }
        }
    }

    private void clearCloudManagedFailbackContext(FtctlProtectionVO protection) {
        if (protection != null && protection.getId() > 0) {
            cloudManagedFailbackContexts.remove(protection.getId());
        }
    }

    private void pruneExpiredCloudManagedFailbackContexts() {
        cloudManagedFailbackContexts.forEach((protectionId, context) -> {
            if (context == null || context.isExpired()) {
                cloudManagedFailbackContexts.remove(protectionId, context);
            }
        });
    }

    private boolean isRemoteMoldCutbackCredentialRetryable(CloudRuntimeException e) {
        String message = StringUtils.trimToEmpty(e != null ? e.getMessage() : null).toLowerCase(Locale.ROOT);
        return message.contains("remote mold api") &&
                (message.contains("http 401") || message.contains("http 403") || message.contains("unauthorized") ||
                        message.contains("forbidden") || message.contains("signature") || message.contains("api key") ||
                        message.contains("secret"));
    }

    private void markCloudManagedFailbackCutbackRequired(UserVmVO primaryVm, FtctlProtectionVO protection, String reason) {
        FtctlProtectionVO latestProtection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (latestProtection == null) {
            latestProtection = protection;
        }
        if (latestProtection == null) {
            return;
        }
        if ("reverse_sync_cutback_required".equalsIgnoreCase(StringUtils.trimToEmpty(latestProtection.getTransportState())) &&
                StringUtils.equals(StringUtils.trimToEmpty(latestProtection.getLastError()), reason)) {
            return;
        }
        latestProtection.setProtectionState("failing_back");
        latestProtection.setTransportState("reverse_sync_cutback_required");
        latestProtection.setActiveSide("secondary");
        latestProtection.setFencingState(StringUtils.defaultIfBlank(latestProtection.getFencingState(), "clear"));
        latestProtection.setLastError(reason);
        latestProtection.markUpdated();
        ftctlProtectionDao.update(latestProtection.getId(), latestProtection);
        putVmDetail(primaryVm.getId(), DETAIL_LAST_PROTECTION_STATE, "failing_back");
        putVmDetail(primaryVm.getId(), DETAIL_LAST_TRANSPORT_STATE, "reverse_sync_cutback_required");
        putVmDetail(primaryVm.getId(), DETAIL_LAST_ACTIVE_SIDE, "secondary");
        putVmDetail(primaryVm.getId(), DETAIL_LAST_FENCING_STATE, StringUtils.defaultIfBlank(latestProtection.getFencingState(), "clear"));
        putVmDetail(primaryVm.getId(), DETAIL_LAST_ERROR, reason);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("FTCTL DR failback for VM %s requires operator continuation after reverse sync ready: %s",
                        primaryVm.getUuid(), reason));
    }

    private FailbackTargetContext buildFailbackTargetContext(UserVmVO primaryVm, FtctlProtectionVO protection, String failbackTargetMoldType,
                                                            String remoteMoldApiUrl, String remoteMoldApiKey, String remoteMoldSecretKey,
                                                            String targetMoldApiUrl, String targetMoldApiKey, String targetMoldSecretKey) {
        String normalizedTargetType = normalizeFailbackTargetMoldType(failbackTargetMoldType);
        RemoteMoldCredentials remoteMoldCredentials = resolveFailbackRemoteMoldCredentials(primaryVm, protection,
                remoteMoldApiUrl, remoteMoldApiKey, remoteMoldSecretKey, targetMoldApiUrl, targetMoldApiKey, targetMoldSecretKey);
        RemoteMoldCredentials targetMoldCredentials = buildOptionalRemoteMoldCredentials(targetMoldApiUrl, targetMoldApiKey, targetMoldSecretKey);
        return new FailbackTargetContext(normalizedTargetType, remoteMoldCredentials, targetMoldCredentials);
    }

    private String normalizeFailbackTargetMoldType(String failbackTargetMoldType) {
        String value = StringUtils.trimToEmpty(failbackTargetMoldType).toLowerCase(Locale.ROOT);
        if (StringUtils.isBlank(value)) {
            return FAILBACK_TARGET_MOLD_ORIGINAL_PRIMARY;
        }
        if (FAILBACK_TARGET_MOLD_CURRENT.equals(value) || FAILBACK_TARGET_MOLD_ORIGINAL_PRIMARY.equals(value) ||
                FAILBACK_TARGET_MOLD_NEW.equals(value)) {
            return value;
        }
        throw new CloudRuntimeException(String.format("Unsupported FTCTL DR failback target Mold type: %s", failbackTargetMoldType));
    }

    private RemoteMoldCredentials resolveFailbackRemoteMoldCredentials(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                                       String remoteMoldApiUrl, String remoteMoldApiKey, String remoteMoldSecretKey,
                                                                       String targetMoldApiUrl, String targetMoldApiKey, String targetMoldSecretKey) {
        if (!isRemoteMoldDrProtection(primaryVm, protection)) {
            return null;
        }
        String resolvedApiUrl = StringUtils.defaultIfBlank(StringUtils.trimToNull(remoteMoldApiUrl),
                StringUtils.defaultIfBlank(StringUtils.trimToNull(targetMoldApiUrl), getDetailValue(primaryVm.getId(), DETAIL_REMOTE_MOLD_API_URL)));
        String resolvedApiKey = StringUtils.defaultIfBlank(StringUtils.trimToNull(remoteMoldApiKey), StringUtils.trimToNull(targetMoldApiKey));
        String resolvedSecretKey = StringUtils.defaultIfBlank(StringUtils.trimToNull(remoteMoldSecretKey), StringUtils.trimToNull(targetMoldSecretKey));
        if (StringUtils.isAnyBlank(resolvedApiUrl, resolvedApiKey, resolvedSecretKey)) {
            throw new CloudRuntimeException(String.format(
                    "FTCTL DR remote Mold failback for VM %s requires one-time remote Mold API URL, API key, and secret key",
                    primaryVm.getUuid()));
        }
        return new RemoteMoldCredentials(resolvedApiUrl, resolvedApiKey, resolvedSecretKey);
    }

    private RemoteMoldCredentials buildOptionalRemoteMoldCredentials(String apiUrl, String apiKey, String secretKey) {
        if (StringUtils.isAllBlank(apiUrl, apiKey, secretKey)) {
            return null;
        }
        if (StringUtils.isAnyBlank(apiUrl, apiKey, secretKey)) {
            throw new CloudRuntimeException("Target Mold API URL, API key, and secret key must be provided together");
        }
        return new RemoteMoldCredentials(StringUtils.trim(apiUrl), StringUtils.trim(apiKey), StringUtils.trim(secretKey));
    }

    private void stopRemoteMoldReplicaVmForCloudManagedFailback(UserVmVO primaryVm, RemoteMoldCredentials credentials) {
        String remoteVmUuid = StringUtils.trimToNull(getDetailValue(primaryVm.getId(), DETAIL_REMOTE_REPLICA_VM_ID));
        if (StringUtils.isBlank(remoteVmUuid)) {
            throw new CloudRuntimeException(String.format("FTCTL DR remote Mold failback for VM %s does not have a remote replica VM UUID",
                    primaryVm.getUuid()));
        }
        JsonObject remoteVm = fetchRemoteMoldVirtualMachine(credentials, remoteVmUuid);
        if (remoteVm != null) {
            persistRemoteMoldReplicaVmSnapshot(primaryVm, remoteVm);
            if ("stopped".equalsIgnoreCase(StringUtils.trimToEmpty(getJsonString(remoteVm, "state")))) {
                logger.info(String.format("FTCTL DR remote Mold replica VM %s is already stopped for primary VM %s failback",
                        remoteVmUuid, primaryVm.getUuid()));
                return;
            }
        }

        Map<String, String> params = new HashMap<>();
        params.put("id", remoteVmUuid);
        params.put("forced", "true");
        JsonObject stopResponse = callRemoteMoldApi(credentials.apiUrl, credentials.apiKey, credentials.secretKey,
                "stopVirtualMachine", params);
        JsonObject stoppedVm = extractRemoteMoldVmFromResponse(stopResponse, "stopvirtualmachineresponse");
        if (stoppedVm == null) {
            String jobId = getRemoteMoldResponseString(stopResponse, "stopvirtualmachineresponse", "jobid");
            if (StringUtils.isBlank(jobId)) {
                throw new CloudRuntimeException(String.format("Remote Mold stopVirtualMachine for FTCTL replica VM %s did not return a job ID",
                        remoteVmUuid));
            }
            stoppedVm = waitForRemoteMoldVmJob(credentials, jobId, remoteVmUuid, "stopVirtualMachine");
        }
        if (stoppedVm == null) {
            stoppedVm = fetchRemoteMoldVirtualMachine(credentials, remoteVmUuid);
        }
        persistRemoteMoldReplicaVmSnapshot(primaryVm, stoppedVm);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Stopped remote Mold FTCTL replica VM %s for primary VM %s during cloud-managed failback",
                        remoteVmUuid, primaryVm.getUuid()));
    }

    private boolean isCloudManagedFailbackCandidate(FtctlProtectionVO protection) {
        return isCloudManagedProvisioning(protection) &&
                isCloudManagedFailbackMode(protection) &&
                "failing_back".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getProtectionState())) &&
                "secondary".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getActiveSide()));
    }

    private boolean isCloudManagedFailbackMode(FtctlProtectionVO protection) {
        String mode = StringUtils.trimToEmpty(protection != null ? protection.getMode() : null).toLowerCase(Locale.ROOT);
        return "ha".equals(mode) || "dr".equals(mode);
    }

    private boolean isCloudManagedFailbackInProgress(FtctlProtectionVO protection) {
        if (!isCloudManagedFailbackCandidate(protection)) {
            return false;
        }
        String transportState = StringUtils.trimToEmpty(protection.getTransportState()).toLowerCase(Locale.ROOT);
        return "reverse_syncing".equals(transportState) ||
                "reverse_sync_ready".equals(transportState) ||
                "reverse_sync_cutback_required".equals(transportState) ||
                "secondary_stopping".equals(transportState) ||
                "finalizing".equals(transportState) ||
                "primary_restoring".equals(transportState);
    }

    private boolean isCloudManagedFailbackReverseReady(FtctlProtectionVO protection) {
        if (!isCloudManagedFailbackCandidate(protection)) {
            return false;
        }
        String transportState = StringUtils.trimToEmpty(protection.getTransportState()).toLowerCase(Locale.ROOT);
        return "reverse_sync_ready".equals(transportState) || "reverse_sync_cutback_required".equals(transportState);
    }

    private void markCloudManagedFailbackFailed(UserVmVO primaryVm, FtctlProtectionVO protection, RuntimeException cause) {
        FtctlProtectionVO latestProtection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (latestProtection == null) {
            latestProtection = protection;
        }
        String lastError = StringUtils.abbreviate(String.format("cloud_managed_failback_failed: %s", cause.getMessage()), 1024);
        latestProtection.setProtectionState("error");
        latestProtection.setTransportState("failback_failed");
        latestProtection.setLastError(lastError);
        latestProtection.markUpdated();
        ftctlProtectionDao.update(latestProtection.getId(), latestProtection);
        putVmDetail(primaryVm.getId(), DETAIL_LAST_PROTECTION_STATE, "error");
        putVmDetail(primaryVm.getId(), DETAIL_LAST_TRANSPORT_STATE, "failback_failed");
        putVmDetail(primaryVm.getId(), DETAIL_LAST_ERROR, lastError);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Cloud-managed FTCTL failback failed for VM %s: %s", primaryVm.getUuid(), StringUtils.abbreviate(cause.getMessage(), 512)));
    }

    private FtctlProtectionVO refreshProtection(UserVmVO primaryVm) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (protection == null) {
            throw new CloudRuntimeException(String.format("Unable to find active FTCTL protection for VM %s", primaryVm.getUuid()));
        }
        return protection;
    }

    private void stopSecondaryVmForCloudManagedFailback(UserVmVO primaryVm, UserVmVO secondaryVm) {
        UserVmVO currentSecondaryVm = validateVirtualMachineExists(secondaryVm.getId());
        if (currentSecondaryVm.getState() == VirtualMachine.State.Stopped) {
            logger.info(String.format("FTCTL secondary VM %s is already stopped for failback to primary VM %s",
                    currentSecondaryVm.getUuid(), primaryVm.getUuid()));
            return;
        }
        try {
            userVmService.stopFtctlSecondaryVm(currentSecondaryVm.getId());
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Stopped FTCTL secondary VM %s during cloud-managed failback for primary VM %s",
                            currentSecondaryVm.getUuid(), primaryVm.getUuid()));
        } catch (ConcurrentOperationException e) {
            throw new CloudRuntimeException(String.format("Unable to stop FTCTL secondary VM %s for primary VM %s during cloud-managed failback",
                    currentSecondaryVm.getUuid(), primaryVm.getUuid()), e);
        }
    }

    private void startPrimaryVmForCloudManagedFailback(UserVmVO primaryVm, Long primaryHostId) {
        UserVmVO currentPrimaryVm = validateVirtualMachineExists(primaryVm.getId());
        if (currentPrimaryVm.getState() == VirtualMachine.State.Running) {
            logger.info(String.format("FTCTL primary VM %s is already running during cloud-managed failback", currentPrimaryVm.getUuid()));
            return;
        }
        try {
            userVmManager.startVirtualMachine(currentPrimaryVm.getId(), primaryHostId, new HashMap<VirtualMachineProfile.Param, Object>(), null);
            publishFtctlEvent(currentPrimaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Started FTCTL primary VM %s during cloud-managed failback", currentPrimaryVm.getUuid()));
        } catch (ConcurrentOperationException | ResourceUnavailableException | InsufficientCapacityException | ResourceAllocationException e) {
            throw new CloudRuntimeException(String.format("Unable to start FTCTL primary VM %s on host %s during cloud-managed failback",
                    currentPrimaryVm.getUuid(), primaryHostId), e);
        }
    }

    void reconcileCloudManagedFailovers() {
        if (!FtctlServiceEnabled.value() || !FtctlCloudManagedFailoverMonitorEnabled.value() ||
                !cloudManagedFailoverRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            List<FtctlProtectionVO> protections = ftctlProtectionDao.listActive();
            if (protections == null || protections.isEmpty()) {
                return;
            }
            for (FtctlProtectionVO protection : protections) {
                reconcileCloudManagedFailover(protection);
            }
        } catch (RuntimeException e) {
            logger.warn("Unable to reconcile FTCTL cloud-managed failover candidates", e);
        } finally {
            cloudManagedFailoverRunning.set(false);
        }
    }

    private void reconcileCloudManagedFailover(FtctlProtectionVO protection) {
        if (isCloudManagedFtRuntime(protection)) {
            reconcileCloudManagedFtPromotion(protection);
            return;
        }
        if (!isCloudManagedAutomaticFailoverProtection(protection)) {
            return;
        }
        UserVmVO primaryVm = userVmDao.findById(protection.getPrimaryVmId());
        if (primaryVm == null || primaryVm.getRemoved() != null) {
            return;
        }
        Object marker = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), marker) != null) {
            return;
        }
        try {
            FtctlStatusAnswer statusAnswer = fetchRuntimeStatus(primaryVm);
            if (statusAnswer != null) {
                persistRuntimeState(primaryVm, statusAnswer);
            }
            FtctlProtectionVO latestProtection = refreshProtection(primaryVm);
            if (!isCloudManagedAutomaticFailoverProtection(latestProtection)) {
                clearCloudManagedFailoverCandidate(primaryVm.getId());
                return;
            }
            CloudManagedFailoverSignal signal = detectCloudManagedFailoverSignal(primaryVm, latestProtection, statusAnswer);
            if (!signal.candidate) {
                clearCloudManagedFailoverCandidate(primaryVm.getId());
                return;
            }
            int failureCount = incrementCloudManagedFailoverFailureCount(primaryVm.getId(), signal.reason);
            int requiredCount = Math.max(1, FtctlCloudManagedFailoverConfirmations.value());
            if (failureCount < requiredCount) {
                markCloudManagedFailoverSuspect(primaryVm, latestProtection, signal.reason, failureCount, requiredCount);
                return;
            }
            handleConfirmedCloudManagedFailover(primaryVm, latestProtection, signal, statusAnswer);
        } catch (RuntimeException e) {
            logger.warn(String.format("Unable to reconcile cloud-managed FTCTL failover candidate for VM %s", primaryVm.getUuid()), e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), marker);
        }
    }

    private void reconcileCloudManagedFtPromotion(FtctlProtectionVO protection) {
        String state = StringUtils.trimToEmpty(protection.getProtectionState()).toLowerCase(Locale.ROOT);
        if (("paused".equalsIgnoreCase(protection.getAdminState()) || "inactive".equalsIgnoreCase(protection.getAdminState())) ||
                "secondary".equalsIgnoreCase(protection.getActiveSide()) ||
                Set.of("failed_over", "failing_back", "disabled").contains(state)) {
            return;
        }
        UserVmVO primary = userVmDao.findById(protection.getPrimaryVmId());
        if (primary == null || primary.getRemoved() != null ||
                StringUtils.isNotBlank(getDetailValue(primary.getId(), FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL))) {
            // Until the new mirror is verified, an old standby generation cannot be promoted.
            return;
        }
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        if (!isFtProtectionGeneration(primary, generation) ||
                ("failing_over".equals(state) && !hasUnfinishedAutomaticFence(primary, protection))) {
            return;
        }
        String registeredHost = getDetailValue(primary.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID);
        Long sourceHostId = StringUtils.isNumeric(registeredHost) ? Long.valueOf(registeredHost) : getExecutionHostId(primary);
        HostVO source = sourceHostId == null ? null : hostDao.findById(sourceHostId);
        if (source == null) {
            return;
        }
        OutOfBandManagement sourceController = outOfBandManagementDao.findByHost(source.getId());
        boolean sourceUnavailable = source.getStatus() != null &&
                Set.of(Status.Disconnected, Status.Down, Status.Alert).contains(source.getStatus());
        // The independent controller can detect power loss before the agent heartbeat expires.
        // Its cached state only selects candidates. A fresh IPMI reply is still required for promotion.
        boolean reportedPowerOff = sourceController != null && sourceController.isEnabled() &&
                sourceController.getPowerState() == OutOfBandManagement.PowerState.Off;
        if (!sourceUnavailable && !reportedPowerOff) {
            clearCloudManagedFailoverCandidate(primary.getId());
            if (source.getStatus() == Status.Up) {
                reconcileFtSourceIncident(protection, primary, source, generation);
            }
            return;
        }
        UserVmVO secondary = protection.getSecondaryVmId() == null ? null : userVmDao.findById(protection.getSecondaryVmId());
        HostVO target = protection.getPeerHostId() == null ? null : hostDao.findById(protection.getPeerHostId());
        if (secondary == null || secondary.getRemoved() != null || target == null || target.getStatus() != Status.Up ||
                source.getId() == target.getId() || !Objects.equals(getExecutionHostId(secondary), target.getId())) {
            putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER, "xcolo_promotion_target_unavailable");
            return;
        }
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            return;
        }
        try {
            if (incrementCloudManagedFailoverFailureCount(primary.getId(), "ft_source_host_unavailable") <
                    Math.max(1, FtctlCloudManagedFailoverConfirmations.value())) {
                return;
            }
            if (!isUsableIpmiOobm(sourceController) || !outOfBandManagementService.isOutOfBandManagementEnabled(source)) {
                putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER, "xcolo_source_fence_unavailable");
                return;
            }
            OutOfBandManagementResponse fence = outOfBandManagementService.executePowerOperation(
                    source, OutOfBandManagement.PowerOperation.STATUS, null);
            if (fence == null || !Boolean.TRUE.equals(fence.getSuccess()) ||
                    !"Chassis Power is off".equalsIgnoreCase(StringUtils.trimToEmpty(fence.getResultDescription()))) {
                putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER, "xcolo_source_fence_unconfirmed");
                return;
            }
            JsonObject witness = new JsonObject();
            witness.addProperty("state", "confirmed_off");
            witness.addProperty("method", "out_of_band");
            witness.addProperty("source_host_uuid", source.getUuid());
            witness.addProperty("observed_at", Instant.now().getEpochSecond());
            promoteAutomaticFtSecondary(primary, secondary, source, target, protection, generation, witness);
        } catch (AgentUnavailableException | OperationTimedoutException | RuntimeException e) {
            putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER, "xcolo_promotion_unconfirmed");
            logger.warn("Unable to verify FT secondary promotion for VM {}", primary.getUuid(), e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private boolean isFtProtectionGeneration(UserVmVO primary, String generation) {
        return primary != null && generation != null && generation.startsWith("protect-" + primary.getInstanceName() + "-") &&
                generation.matches("[A-Za-z0-9_.-]{1,170}");
    }

    private void reconcileFtSourceIncident(FtctlProtectionVO protection, UserVmVO primary, HostVO source, String generation) {
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            return;
        }
        try {
            JsonObject observation = requestFtSourceIncident(primary, source, generation, FtctlActionCommand.Action.INCIDENT_OBSERVE);
            if (observation == null || !generation.equals(getJsonString(observation, "generation"))) {
                return;
            }
            saveFtSourceIncident(primary, observation);
            String kind = getJsonString(observation, "fault");
            if (!"qemu_crashed".equals(kind) || !observation.has("fence") || !observation.get("fence").isJsonObject()) {
                return;
            }
            FtctlProtectionVO current = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
            if (current == null || !Objects.equals(protection.getId(), current.getId()) ||
                    !"primary".equals(current.getActiveSide()) || !"active".equals(current.getAdminState()) ||
                    Set.of("failing_back", "disabled").contains(StringUtils.trimToEmpty(current.getProtectionState())) ||
                    ("failing_over".equals(current.getProtectionState()) && !hasUnfinishedAutomaticFence(primary, current)) ||
                    !generation.equals(getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION))) {
                return;
            }
            JsonObject fence = observation.getAsJsonObject("fence");
            if (!matchesLibvirtFence(primary, source, generation, fence)) {
                return;
            }
            UserVmVO secondary = current.getSecondaryVmId() == null ? null : userVmDao.findById(current.getSecondaryVmId());
            HostVO target = current.getPeerHostId() == null ? null : hostDao.findById(current.getPeerHostId());
            if (secondary == null || secondary.getRemoved() != null || target == null || target.getStatus() != Status.Up ||
                    source.getId() == target.getId() || !Objects.equals(getExecutionHostId(secondary), target.getId())) {
                putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER, "xcolo_promotion_target_unavailable");
                return;
            }
            promoteAutomaticFtSecondary(primary, secondary, source, target, current, generation, fence);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            logger.debug("Unable to reconcile FT VM incident for {}", primary.getUuid(), e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private JsonObject requestFtSourceIncident(UserVmVO primary, HostVO source, String generation, FtctlActionCommand.Action action)
            throws AgentUnavailableException, OperationTimedoutException {
        JsonObject request = new JsonObject();
        request.addProperty("source_vm_uuid", primary.getUuid());
        request.addProperty("source_host_uuid", source.getUuid());
        request.addProperty("generation", generation);
        FtctlActionCommand command = new FtctlActionCommand(action, primary.getInstanceName());
        command.setMode("ft");
        command.setWait(20);
        command.setContextParam(FtctlActionCommand.FT_SOURCE_INCIDENT_REQUEST, request.toString());
        if (action == FtctlActionCommand.Action.INCIDENT_RESET_GUEST) {
            FtctlActionAnswer answer = sendFtctlActionWithLockRetry(source.getId(), command, primary);
            return parseJsonObject(answer.getOutput());
        }
        Answer answer = agentManager.send(source.getId(), command);
        return answer instanceof FtctlActionAnswer && answer.getResult()
                ? parseJsonObject(((FtctlActionAnswer) answer).getOutput()) : null;
    }

    private static final String DETAIL_FT_CHANGE_PLAN = "ftctl.planned.change";
    private static final String DETAIL_FT_RECOVERY = "ftctl.recovery.";
    private static final String DETAIL_FT_RECOVERY_SNAPSHOT = DETAIL_FT_RECOVERY + "snapshot.";
    private static final String FT_OPERATION_IN_PROGRESS = "Another FT operation is already in progress";

    @Override
    public FtctlChangePlanResponse getFtctlChangePlan(long vmId) {
        UserVmVO primary = validateVirtualMachineExists(vmId);
        validatePrimaryProtectionTarget(primary);
        return changePlanResponse(primary, readChangePlan(vmId));
    }

    @Override
    public FtctlChangePlanResponse executeFtctlChangePlan(long vmId, Long volumeId, Long policyId, String operationId, String expectedGeneration, boolean confirmed,
            boolean includeMemory) {
        if (!confirmed) {
            throw new CloudRuntimeException("The planned FT protection gap must be acknowledged");
        }
        if (includeMemory && (volumeId != null || policyId != null)) {
            throw new CloudRuntimeException("A manual memory snapshot requires all of the protected VM disks");
        }
        if (policyId != null) {
            SnapshotPolicyVO policy = plannedSnapshotPolicyDao.findById(policyId);
            if (policy == null || volumeId == null || policy.getVolumeId() != volumeId || !policy.isActive() || !policy.isDisplay()
                    || !ftctlLifecyclePolicy.isScheduledSnapshotApproved(vmId, policyId, volumeId)) {
                throw new CloudRuntimeException("The scheduled FT snapshot approval is unavailable");
            }
        }
        String id;
        try {
            id = java.util.UUID.fromString(operationId).toString();
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CloudRuntimeException("Invalid FT change operation UUID");
        }
        try (var lease = ftctlLifecyclePolicy.lockRegistration(vmId)) {
            UserVmVO primary = validateVirtualMachineExists(vmId);
            validatePrimaryProtectionTarget(primary);
            if (ftctlLifecyclePolicy.hasActiveShapePlan(vmId)) {
                throw new CloudRuntimeException("A planned FT hardware change still owns this VM");
            }
            JsonObject plan = readChangePlan(vmId);
            if (plan != null && id.equals(changeField(plan, "operation_id"))) {
                if (!Objects.equals(volumeId == null ? null : volumeId.toString(), changeField(plan, "volume_db_id"))
                        || includeMemory != "true".equals(changeField(plan, "include_memory"))) {
                    throw new CloudRuntimeException("The approved FT snapshot target cannot change on retry");
                }
                if (!Objects.equals(expectedGeneration, changeField(plan, "generation"))) {
                    throw new CloudRuntimeException("FT change operation generation was changed");
                }
                if ("completed".equals(changeField(plan, "phase"))) {
                    return changePlanResponse(primary, plan);
                }
            } else {
                if (changeInProgress(plan)) {
                    throw new CloudRuntimeException("Another planned FT change is already in progress");
                }
                FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(vmId);
                if (!canApproveChange(primary, protection) || !Objects.equals(expectedGeneration,
                        getDetailValue(vmId, DETAIL_FT_PROTECTED_GENERATION))) {
                    throw new CloudRuntimeException("FT change approval no longer matches a healthy protection generation");
                }
                JsonObject capabilities = plannedSnapshotCapabilities(primary);
                if (!"true".equals(changeField(capabilities, "snapshot"))) {
                    throw new CloudRuntimeException("The current primary host cannot capture a planned FT disk snapshot");
                }
                if (includeMemory && !"true".equals(changeField(capabilities, "memory_snapshot"))) {
                    throw new CloudRuntimeException(StringUtils.defaultIfBlank(changeField(capabilities, "memory_reason"),
                            "The current primary host cannot capture and restore FT memory snapshots"));
                }
                HostVO source = hostDao.findById(primary.getHostId());
                HostVO target = hostDao.findById(protection.getPeerHostId());
                UserVmVO secondary = validateVirtualMachineExists(protection.getSecondaryVmId());
                if (source == null || target == null || source.getStatus() != Status.Up || target.getStatus() != Status.Up
                        || secondary.getState() != VirtualMachine.State.Running || !Objects.equals(target.getId(), secondary.getHostId())) {
                    throw new CloudRuntimeException("Both registered FT hosts and the standby must be available");
                }
                plan = new JsonObject();
                plan.addProperty("operation_id", id);
                plan.addProperty("operation", "snapshot");
                if (includeMemory) {
                    plan.addProperty("include_memory", true);
                }
                plan.addProperty("generation", expectedGeneration);
                plan.addProperty("source_vm_uuid", primary.getUuid());
                plan.addProperty("source_host_uuid", source.getUuid());
                plan.addProperty("target_vm_uuid", secondary.getUuid());
                plan.addProperty("target_host_uuid", target.getUuid());
                plan.addProperty("protection_id", protection.getId());
                plan.addProperty("approved_by", CallContext.current().getCallingUserId());
                plan.addProperty("approved_at", System.currentTimeMillis());
                addChangeSnapshotTargets(primary, protection, expectedGeneration, volumeId, plan);
                saveChangePhase(vmId, plan, "approved");
            }
            try {
                validateChangePlacement(primary, plan);
                return advanceChangePlan(primary, plan);
            } catch (RuntimeException e) {
                plan.addProperty("error", StringUtils.abbreviate(StringUtils.defaultIfBlank(e.getMessage(), "FT change must be retried"), 300));
                writeChangePlan(vmId, plan);
                throw e;
            }
        }
    }

    private FtctlChangePlanResponse advanceChangePlan(UserVmVO primary, JsonObject plan) {
        long vmId = primary.getId();
        if ("approved".equals(changeField(plan, "phase"))) {
            sendChangeProof(primary, plan, FtctlActionCommand.Action.CHANGE_BEGIN, "prepared");
            saveChangePhase(vmId, plan, "prepared");
        }
        if ("prepared".equals(changeField(plan, "phase"))) {
            if (StringUtils.isBlank(getDetailValue(vmId, FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL))) {
                runPlannedChangeTransition(() -> prepareFtctlStandbyMaintenance(primary));
            }
            sendChangeProof(primary, plan, FtctlActionCommand.Action.CHANGE_STANDALONE, "standalone");
            saveChangePhase(vmId, plan, "standalone");
        }
        if ("standalone".equals(changeField(plan, "phase"))) {
            JsonObject result = sendChangeProof(primary, plan, FtctlActionCommand.Action.CHANGE_SNAPSHOT, "standalone");
            JsonObject capture = result.getAsJsonObject("disk_snapshot");
            if (!"ready".equals(changeField(capture, "state")) || capture.getAsJsonObject("images") == null
                    || capture.getAsJsonObject("images").size() == 0) {
                throw new CloudRuntimeException("FT runtime did not confirm a complete disk capture");
            }
            JsonObject images = capture.getAsJsonObject("images");
            if (!images.keySet().equals(plan.getAsJsonObject("approved_volumes").keySet())) {
                throw new CloudRuntimeException("The captured disks differ from the approved volumes");
            }
            if ("true".equals(changeField(plan, "include_memory"))) {
                if (!capture.has("memory") || !capture.getAsJsonObject("memory").has("pause_ms")) {
                    throw new CloudRuntimeException("FT runtime did not confirm the requested memory capture");
                }
                plan.addProperty("memory_pause_ms", capture.getAsJsonObject("memory").get("pause_ms").getAsLong());
            }
            plan.add("images", images.deepCopy());
            plan.addProperty("captureddisks", images.size());
            saveChangePhase(vmId, plan, "reprotecting");
        }
        if ("reprotecting".equals(changeField(plan, "phase"))) {
            String maintenance = getDetailValue(vmId, FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL);
            if (StringUtils.isNotBlank(maintenance)) {
                runPlannedChangeTransition(() -> resumePlannedFtctlStandbyMaintenance(primary, maintenance));
            }
            String generation = getDetailValue(vmId, DETAIL_FT_PROTECTED_GENERATION);
            if (!isFtProtectionGeneration(primary, generation) || generation.equals(changeField(plan, "generation"))) {
                throw new CloudRuntimeException("The replacement FT generation is not ready");
            }
            plan.addProperty("replacement_generation", generation);
            sendChangeProof(primary, plan, FtctlActionCommand.Action.CHANGE_COMPLETE, "completed");
            archiveChangeSnapshot(primary, plan);
            saveChangePhase(vmId, plan, "completed");
        }
        return changePlanResponse(primary, plan);
    }

    @Override
    public void approveFtctlSnapshotPolicy(long vmId, long policyId, boolean enabled) {
        UserVmVO primary = validateVirtualMachineExists(vmId);
        validatePrimaryProtectionTarget(primary);
        String key = FtctlLifecyclePolicy.SNAPSHOT_POLICY_APPROVAL + policyId;
        if (!enabled) {
            vmInstanceDetailsDao.removeDetail(vmId, key);
            return;
        }
        SnapshotPolicyVO policy = plannedSnapshotPolicyDao.findById(policyId);
        FtctlProtectionVO registration = ftctlProtectionDao.findActiveByPrimaryVmId(vmId);
        if (policy == null || !policy.isActive() || !policy.isDisplay() || !canApproveChange(primary, registration)
                || !supportsPlannedDiskSnapshot(primary)
                || protectedSnapshotVolumes(vmId, registration).stream().noneMatch(volume -> volume.getId() == policy.getVolumeId())) {
            throw new CloudRuntimeException("Select an active policy for a protected volume on a supported host");
        }
        vmInstanceDetailsDao.addDetail(vmId, key, Long.toString(policy.getVolumeId()), false);
    }

    @Override
    public FtctlChangePlanResponse getFtctlShapePlan(long vmId) {
        UserVmVO primary = validateVirtualMachineExists(vmId);
        validatePrimaryProtectionTarget(primary);
        return shapePlanResponse(primary, readShapePlan(vmId));
    }

    @Override
    public FtctlChangePlanResponse executeFtctlShapePlan(long vmId, Long offering, Long attach, Long detach,
            String operationId, String expectedGeneration, boolean confirmed) {
        if (!confirmed || (offering == null && attach == null && detach == null) || attach != null && attach.equals(detach)) {
            throw new CloudRuntimeException("Confirm the planned shutdown and choose a hardware change");
        }
        String id = UUID.fromString(operationId).toString();
        GlobalLock lock = GlobalLock.getInternLock("ftctl.shape.plan." + vmId);
        try {
            if (!lock.lock(25)) {
                throw new CloudRuntimeException(FT_OPERATION_IN_PROGRESS);
            }
            try {
                UserVmVO primary = validateVirtualMachineExists(vmId);
                validatePrimaryProtectionTarget(primary);
                JsonObject plan = readShapePlan(vmId);
                if (plan != null && id.equals(changeField(plan, "operation_id"))) {
                    if (!Objects.equals(expectedGeneration, changeField(plan, "generation"))
                            || !Objects.equals(offering, optionalShapeId(plan, "offer"))
                            || !Objects.equals(attach, optionalShapeId(plan, "attach"))
                            || !Objects.equals(detach, optionalShapeId(plan, "detach"))) {
                        throw new CloudRuntimeException("The approved shape request cannot change on retry");
                    }
                    if ("completed".equals(changeField(plan, "phase"))) {
                        return shapePlanResponse(primary, plan);
                    }
                } else {
                    try (var registration = ftctlLifecyclePolicy.lockRegistration(vmId)) {
                        ensureNoActiveChangePlan(vmId);
                        plan = approveColdShape(primary, id, expectedGeneration, offering, attach, detach);
                        writeShapePhase(vmId, plan, "approved");
                    }
                }
                try {
                    advanceColdShape(primary, plan);
                    return shapePlanResponse(validateVirtualMachineExists(vmId), plan);
                } catch (Exception e) {
                    plan.addProperty("error", StringUtils.abbreviate(StringUtils.defaultIfBlank(e.getMessage(), "Retry the approved shape change"), 300));
                    storeShapePlan(vmId, plan);
                    throw new CloudRuntimeException("The planned FT shape change requires attention: " + plan.get("error").getAsString(), e);
                }
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    private JsonObject approveColdShape(UserVmVO primary, String id, String generation, Long offering, Long attach, Long detach) {
        long vmId = primary.getId();
        FtctlProtectionVO pair = ftctlProtectionDao.findActiveByPrimaryVmId(vmId);
        if (!canApproveChange(primary, pair) || !Objects.equals(getDetailValue(vmId, DETAIL_FT_PROTECTED_GENERATION), generation)) {
            throw new CloudRuntimeException("The proposed shape no longer matches a healthy FT pair");
        }
        ServiceOfferingVO current = standbyOfferingDao.findById(primary.getServiceOfferingId());
        ServiceOfferingVO desired = offering == null ? current : standbyOfferingDao.findById(offering);
        if (current == null || desired == null || desired.isSystemUse() || desired.getRemoved() != null
                || desired.getGpuCount() != null && desired.getGpuCount() > 0 || desired.getCpu() == null
                || desired.getRamSize() == null || desired.getSpeed() == null || current.getCpu() == null
                || current.getRamSize() == null || current.getSpeed() == null) {
            throw new CloudRuntimeException("Select a compatible fixed CPU and memory offering");
        }
        if (offering != null && getSecondaryOffering(vmId) != null
                && (!Objects.equals(current.getCpu(), desired.getCpu()) || !Objects.equals(current.getRamSize(), desired.getRamSize()))) {
            throw new CloudRuntimeException("Use the internal standby offering before changing guest CPU or memory");
        }
        HostVO source = validateFtRelocationHost(primary.getHostId(), primary);
        HostVO target = validateFtRelocationHost(pair.getPeerHostId(), primary);
        int cpu = Math.max(0, Math.multiplyExact(desired.getCpu(), desired.getSpeed()) - Math.multiplyExact(current.getCpu(), current.getSpeed()));
        long ram = Math.max(0, desired.getRamSize() - current.getRamSize()) * 1024L * 1024L;
        for (HostVO host : List.of(source, target)) {
            if (!shapeCapacityManager.checkIfHostHasCpuCapability(host, desired.getCpu(), desired.getSpeed())
                    || (cpu > 0 || ram > 0) && !shapeCapacityManager.checkIfHostHasCapacity(host, cpu, ram, false, 1.0f, 1.0f, true)) {
                throw new CloudRuntimeException("Insufficient capacity on a registered FT host for the proposed shape");
            }
        }
        VolumeVO added = attach == null ? null : volumeDao.findById(attach);
        VolumeVO removed = detach == null ? null : volumeDao.findById(detach);
        if (attach != null && (added == null || added.getVolumeType() != Volume.Type.DATADISK || added.getInstanceId() != null
                || added.getAccountId() != primary.getAccountId() || added.getDataCenterId() != primary.getDataCenterId())) {
            throw new CloudRuntimeException("Select an unattached data volume owned by the VM account in its zone");
        }
        if (detach != null && (removed == null || removed.getVolumeType() != Volume.Type.DATADISK || !Objects.equals(removed.getInstanceId(), vmId))) {
            throw new CloudRuntimeException("Select a data volume attached to the primary VM");
        }
        if (added != null) {
            StoragePoolVO peerStorage = primaryDataStoreDao.findById(pair.getTargetStoragePoolId());
            if (peerStorage == null || peerStorage.isInMaintenance() || peerStorage.getCapacityBytes() - peerStorage.getUsedBytes() < added.getSize()) {
                throw new CloudRuntimeException("Insufficient standby storage for the additional disk");
            }
        }
        JsonObject plan = new JsonObject();
        plan.addProperty("operation_id", id);
        plan.addProperty("generation", generation);
        plan.addProperty("source_host", source.getId());
        plan.addProperty("peer_host", pair.getPeerHostId());
        plan.addProperty("target_pool", pair.getTargetStoragePoolId());
        plan.addProperty("fencing", pair.getFencingPolicy());
        plan.addProperty("cpus", desired.getCpu());
        plan.addProperty("memory", desired.getRamSize());
        if (offering != null) {
            plan.addProperty("offer", offering);
            plan.addProperty("offer_uuid", desired.getUuid());
        }
        if (attach != null) {
            plan.addProperty("attach", attach);
            plan.addProperty("attach_uuid", added.getUuid());
        }
        if (detach != null) {
            plan.addProperty("detach", detach);
            plan.addProperty("detach_uuid", removed.getUuid());
        }
        return plan;
    }

    private void advanceColdShape(UserVmVO primary, JsonObject plan) throws Exception {
        long vmId = primary.getId();
        String id = changeField(plan, "operation_id");
        if ("approved".equals(changeField(plan, "phase"))) {
            if (!Objects.equals(primary.getHostId(), optionalShapeId(plan, "source_host"))
                    || !Objects.equals(getDetailValue(vmId, DETAIL_FT_PROTECTED_GENERATION), changeField(plan, "generation"))) {
                throw new CloudRuntimeException("The original protection generation changed before the planned shutdown");
            }
            if (StringUtils.isBlank(getDetailValue(vmId, FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL))) {
                runPlannedChangeTransition(() -> prepareFtctlStandbyMaintenance(primary));
            }
            writeShapePhase(vmId, plan, "releasing");
        }
        if ("releasing".equals(changeField(plan, "phase"))) {
            if (ftctlProtectionDao.findActiveByPrimaryVmId(vmId) != null) {
                releaseFtctlProtectionCore(primary, false);
            }
            writeShapePhase(vmId, plan, "released");
        }
        if ("released".equals(changeField(plan, "phase"))) {
            if (validateVirtualMachineExists(vmId).getState() != VirtualMachine.State.Stopped) {
                try (AutoCloseable ignored = ftctlLifecyclePolicy.authorizeShapeStep(vmId, id, null, "stop")) {
                    userVmService.stopVirtualMachine(vmId, false);
                }
            }
            if (validateVirtualMachineExists(vmId).getState() != VirtualMachine.State.Stopped) {
                throw new CloudRuntimeException("The primary must be stopped before changing its hardware");
            }
            writeShapePhase(vmId, plan, "stopped");
        }
        if ("stopped".equals(changeField(plan, "phase"))) {
            Long detach = optionalShapeId(plan, "detach");
            if (detach != null && Objects.equals(volumeDao.findById(detach).getInstanceId(), vmId)) {
                try (AutoCloseable ignored = ftctlLifecyclePolicy.authorizeShapeStep(vmId, id, detach, "detach")) {
                    volumeApiService.detachVolumeFromVM(new org.apache.cloudstack.api.command.user.volume.DetachVolumeCmd() {
                        @Override public Long getId() { return detach; }
                    });
                }
            }
            Long attach = optionalShapeId(plan, "attach");
            if (attach != null && !Objects.equals(volumeDao.findById(attach).getInstanceId(), vmId)) {
                try (AutoCloseable ignored = ftctlLifecyclePolicy.authorizeShapeStep(vmId, id, attach, "attach")) {
                    volumeApiService.attachVolumeToVM(vmId, attach, null, false);
                }
            }
            Long offering = optionalShapeId(plan, "offer");
            if (offering != null && !Objects.equals(validateVirtualMachineExists(vmId).getServiceOfferingId(), offering)) {
                try (AutoCloseable ignored = ftctlLifecyclePolicy.authorizeShapeStep(vmId, id, null, "scale")) {
                    userVmManager.upgradeVirtualMachine(vmId, offering, new HashMap<>());
                }
            }
            writeShapePhase(vmId, plan, "changed");
        }
        if ("changed".equals(changeField(plan, "phase"))) {
            if (validateVirtualMachineExists(vmId).getState() != VirtualMachine.State.Running) {
                try (AutoCloseable ignored = ftctlLifecyclePolicy.authorizeShapeStep(vmId, id, null, "start")) {
                    userVmManager.startVirtualMachine(vmId, optionalShapeId(plan, "source_host"), new HashMap<>(), null);
                }
            }
            UserVmVO running = validateVirtualMachineExists(vmId);
            if (running.getState() != VirtualMachine.State.Running || !Objects.equals(running.getHostId(), optionalShapeId(plan, "source_host"))) {
                throw new CloudRuntimeException("The original did not boot on the approved host");
            }
            writeShapePhase(vmId, plan, "reprotecting");
        }
        if ("reprotecting".equals(changeField(plan, "phase"))) {
            Long peer = optionalShapeId(plan, "peer_host");
            FtctlProtectionVO registration = ftctlProtectionDao.findActiveByPrimaryVmId(vmId);
            if (registration == null) {
                try (AutoCloseable ignored = ftctlLifecyclePolicy.authorizeShapeStep(vmId, id, null, "reprotect")) {
                    registerFtctlProtection(new RegisterFtctlProtectionCmd() {
                        @Override public Long getVirtualMachineId() { return vmId; }
                        @Override public String getMode() { return "ft"; }
                        @Override public Long getPeerHostId() { return peer; }
                        @Override public Long getTargetStoragePoolId() { return optionalShapeId(plan, "target_pool"); }
                        @Override public String getFencingPolicy() { return changeField(plan, "fencing"); }
                        @Override public String getXcoloPortAllocationMode() { return "auto"; }
                    });
                }
                registration = ftctlProtectionDao.findActiveByPrimaryVmId(vmId);
            } else {
                retryShapeProtection(validateVirtualMachineExists(vmId), registration, plan);
            }
            UserVmVO active = validateVirtualMachineExists(vmId);
            awaitFtMirroring(active, registration, peer, changeField(plan, "generation"));
            FtctlActionCommand command = new FtctlActionCommand(FtctlActionCommand.Action.CHANGE_DESCRIBE_SHAPE, active.getInstanceName());
            command.setMode("ft");
            command.setWait(60);
            JsonObject shape = parseJsonObject(sendFtctlActionWithLockRetry(active.getHostId(), command, active).getOutput());
            List<Long> attached = volumeDao.findByInstance(vmId).stream().map(VolumeVO::getId).collect(Collectors.toList());
            if (!"ok".equals(changeField(shape, "result")) || shape.getAsJsonObject("vcpus").get("current").getAsInt() != plan.get("cpus").getAsInt()
                    || shape.getAsJsonObject("memory").get("configured").getAsLong() != plan.get("memory").getAsLong() * 1024 * 1024
                    || plan.has("attach") && !attached.contains(optionalShapeId(plan, "attach"))
                    || plan.has("detach") && attached.contains(optionalShapeId(plan, "detach"))
                    || attached.size() != shape.getAsJsonObject("disks").size()) {
                throw new CloudRuntimeException("The new FT generation does not match the approved guest shape");
            }
            plan.addProperty("replacement_generation", getDetailValue(vmId, DETAIL_FT_PROTECTED_GENERATION));
            writeShapePhase(vmId, plan, "completed");
        }
    }

    private static Long optionalShapeId(JsonObject plan, String field) {
        return plan.has(field) ? plan.get(field).getAsLong() : null;
    }

    private JsonObject readShapePlan(long vmId) {
        return parseJsonObject(getDetailValue(vmId, FtctlLifecyclePolicy.SHAPE_PLAN_DETAIL));
    }

    private void writeShapePhase(long vmId, JsonObject plan, String phase) {
        plan.addProperty("phase", phase);
        plan.remove("error");
        storeShapePlan(vmId, plan);
    }

    private void storeShapePlan(long vmId, JsonObject plan) {
        String key = FtctlLifecyclePolicy.SHAPE_PLAN_DETAIL;
        VMInstanceDetailVO previous = vmInstanceDetailsDao.findDetail(vmId, key);
        if (previous == null) {
            if (vmInstanceDetailsDao.persist(new VMInstanceDetailVO(vmId, key, plan.toString(), false)) == null) {
                throw new CloudRuntimeException("Unable to create the approved hardware change");
            }
        } else {
            VMInstanceDetailVO update = vmInstanceDetailsDao.createForUpdate(previous.getId());
            update.setValue(plan.toString());
            if (!vmInstanceDetailsDao.update(previous.getId(), update)) {
                throw new CloudRuntimeException("Unable to store the hardware change status");
            }
        }
    }

    private void retryShapeProtection(UserVmVO source, FtctlProtectionVO registration, JsonObject plan) {
        FtctlStatusAnswer ready = fetchRuntimeStatus(source);
        JsonObject runtime = ready == null ? new JsonObject() : parseJsonObject(ready.getDetails());
        if (!"failed".equals(changeField(runtime, "protect_job_state"))) {
            return;
        }
        Long peer = optionalShapeId(plan, "peer_host");
        if (!isCloudManagedFtRuntime(registration) || !Objects.equals(registration.getPeerHostId(), peer)
                || !Objects.equals(source.getHostId(), optionalShapeId(plan, "source_host"))
                || source.getState() != VirtualMachine.State.Running || !"primary".equals(ready.getActiveSide())
                || !"clear".equals(ready.getFencingState())
                || !"restored_from_backup".equals(changeField(runtime, "xcolo_primary_safe_fail_recovery"))) {
            throw new CloudRuntimeException("FT runtime has not proved a safe standalone source for retry");
        }
        UserVmVO standby = validateVirtualMachineExists(registration.getSecondaryVmId());
        if (!standby.getInstanceName().equals(changeField(runtime, "secondary_vm_name"))) {
            throw new CloudRuntimeException("The runtime no longer identifies the approved standby");
        }
        FtctlActionCommand retry = new FtctlActionCommand(FtctlActionCommand.Action.PROTECT_START, source.getInstanceName());
        retry.setMode("ft");
        retry.setPeerUri(resolvePeerUri(peer));
        try {
            sendFtctlActionWithLockRetry(source.getHostId(), retry, source);
        } catch (OperationTimedoutException | AgentUnavailableException e) {
            throw new CloudRuntimeException("The FT host did not confirm the planned protection retry", e);
        }
    }

    private FtctlChangePlanResponse shapePlanResponse(UserVmVO primary, JsonObject plan) {
        Map<String, Object> display = new java.util.LinkedHashMap<>();
        if (plan != null) {
            for (Map.Entry<String, JsonElement> field : plan.entrySet()) {
                display.put(field.getKey(), field.getValue().getAsString());
            }
        }
        FtctlProtectionVO pair = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        boolean available = !changeInProgress(plan) && !changeInProgress(readChangePlan(primary.getId())) && canApproveChange(primary, pair);
        return new FtctlChangePlanResponse(primary.getUuid(), getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION),
                available, false, null, display, List.of(), List.of());
    }

    private List<VolumeVO> protectedSnapshotVolumes(long vmId, FtctlProtectionVO protection) {
        if (!isCloudManagedFtRuntime(protection)) {
            return List.of();
        }
        return ftctlProtectionVolumeDao.listActiveByProtectionId(protection.getId()).stream()
                .map(mapping -> volumeDao.findById(mapping.getPrimaryVolumeId()))
                .filter(volume -> volume != null && volume.getRemoved() == null && Volume.State.Ready.equals(volume.getState())
                        && Objects.equals(vmId, volume.getInstanceId()) && StringUtils.isNotBlank(volume.getPath()))
                .collect(Collectors.toList());
    }

    private void addChangeSnapshotTargets(UserVmVO primary, FtctlProtectionVO protection, String generation, Long selectedVolumeId, JsonObject plan) {
        List<VolumeVO> registered = protectedSnapshotVolumes(primary.getId(), protection);
        List<VolumeVO> scope = registered.stream().filter(volume -> selectedVolumeId == null || volume.getId() == selectedVolumeId)
                .collect(Collectors.toList());
        if (scope.isEmpty() || selectedVolumeId != null && scope.size() != 1) {
            throw new CloudRuntimeException("The selected volume does not belong to this fault protection pair");
        }
        FtctlStatusAnswer status = fetchRuntimeStatus(primary);
        JsonObject runtime = status == null ? null : parseJsonObject(status.getDetails());
        String map = changeField(runtime, "xcolo_disk_plan");
        if (StringUtils.isBlank(map) || !generation.equals(changeField(runtime, "xcolo_overlay_generation"))) {
            throw new CloudRuntimeException("The current generation does not contain a verified FT disk map");
        }
        Map<String, String> writers = new java.util.LinkedHashMap<>();
        for (String disk : map.split(";")) {
            String[] values = disk.split("\\|", 5);
            if (values.length != 5 || !values[0].matches("[a-zA-Z0-9_-]{1,10}") || !values[1].startsWith("/")
                    || writers.putIfAbsent(values[0], values[1]) != null) {
                throw new CloudRuntimeException("The current FT disk map is ambiguous");
            }
        }
        JsonObject approved = new JsonObject();
        for (VolumeVO volume : scope) {
            String volumePath = volume.getPath();
            List<String> targets = writers.entrySet().stream()
                    .filter(entry -> entry.getValue().equals(volumePath)
                            || ("/" + volumePath).equals(entry.getValue().substring(entry.getValue().lastIndexOf('/'))))
                    .map(Map.Entry::getKey).collect(Collectors.toList());
            if (targets.size() != 1 || approved.has(targets.get(0))) {
                throw new CloudRuntimeException("The active writer for volume " + volume.getUuid() + " is ambiguous");
            }
            JsonObject disk = new JsonObject();
            disk.addProperty("id", volume.getUuid());
            disk.addProperty("name", volume.getName());
            approved.add(targets.get(0), disk);
        }
        if (selectedVolumeId == null && !approved.keySet().equals(writers.keySet())) {
            throw new CloudRuntimeException("The registered volumes differ from the current FT writers");
        }
        if (selectedVolumeId != null) {
            com.google.gson.JsonArray targets = new com.google.gson.JsonArray();
            targets.add(approved.keySet().iterator().next());
            plan.add("disk_targets", targets);
            plan.addProperty("volume_db_id", selectedVolumeId);
            plan.addProperty("volumeid", scope.get(0).getUuid());
        }
        plan.add("approved_volumes", approved);
    }

    private void archiveChangeSnapshot(UserVmVO primary, JsonObject plan) {
        String key = DETAIL_FT_RECOVERY_SNAPSHOT + changeField(plan, "operation_id");
        if (vmInstanceDetailsDao.findDetail(primary.getId(), key) != null) {
            return;
        }
        JsonObject archive = new JsonObject();
        for (String field : List.of("operation_id", "source_host_uuid", "approved_at", "volumeid",
                "approved_volumes", "replacement_generation", "images", "memory_pause_ms")) {
            if (plan.has(field)) {
                archive.add(field, plan.get(field).deepCopy());
            }
        }
        if (vmInstanceDetailsDao.persist(new VMInstanceDetailVO(primary.getId(), key, archive.toString(), false)) == null) {
            throw new CloudRuntimeException("Unable to archive the FT recovery snapshot");
        }
    }

    private void runPlannedChangeTransition(Runnable transition) {
        final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(25);
        while (true) {
            try {
                transition.run();
                return;
            } catch (CloudRuntimeException busy) {
                if (!FT_OPERATION_IN_PROGRESS.equals(busy.getMessage()) || System.nanoTime() >= deadline) {
                    throw busy;
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CloudRuntimeException("Interrupted while waiting for the FT operation lock", e);
                }
            }
        }
    }

    private void validateChangePlacement(UserVmVO primary, JsonObject plan) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        HostVO source = primary.getHostId() == null ? null : hostDao.findById(primary.getHostId());
        HostVO peer = !isCloudManagedFtRuntime(protection) || protection.getPeerHostId() == null
                ? null : hostDao.findById(protection.getPeerHostId());
        UserVmVO secondary = peer == null || protection.getSecondaryVmId() == null
                ? null : userVmDao.findById(protection.getSecondaryVmId());
        if (source == null || peer == null || secondary == null || source.getStatus() != Status.Up || peer.getStatus() != Status.Up
                || primary.getState() != VirtualMachine.State.Running || !"primary".equals(protection.getActiveSide())
                || protection.getId() != plan.get("protection_id").getAsLong() || !primary.getUuid().equals(changeField(plan, "source_vm_uuid"))
                || !secondary.getUuid().equals(changeField(plan, "target_vm_uuid")) || !source.getUuid().equals(changeField(plan, "source_host_uuid"))
                || !peer.getUuid().equals(changeField(plan, "target_host_uuid"))) {
            throw new CloudRuntimeException("The approved FT pair or its active authority changed");
        }
    }

    private JsonObject sendChangeProof(UserVmVO primary, JsonObject plan, FtctlActionCommand.Action action, String expectedPhase) {
        FtctlActionCommand command = new FtctlActionCommand(action, primary.getInstanceName());
        command.setMode("ft");
        command.setWait(action == FtctlActionCommand.Action.CHANGE_SNAPSHOT ? 660 : 60);
        command.setContextParam(FtctlActionCommand.FT_PLANNED_CHANGE_REQUEST, plan.toString());
        FtctlActionAnswer answer;
        try {
            answer = sendFtctlActionWithLockRetry(primary.getHostId(), command, primary);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("The FT host reply is unavailable. Retry the same planned operation.", e);
        }
        JsonObject result = parseJsonObject(answer.getOutput());
        if (!"ok".equals(changeField(result, "result")) || !expectedPhase.equals(changeField(result, "phase"))
                || !changeField(plan, "operation_id").equals(changeField(result, "operation_id"))
                || !changeField(plan, "generation").equals(changeField(result, "generation"))) {
            throw new CloudRuntimeException("The FT host did not prove the requested planned change phase");
        }
        return result;
    }

    private boolean canApproveChange(UserVmVO primary, FtctlProtectionVO protection) {
        return isCloudManagedFtRuntime(protection) && primary.getState() == VirtualMachine.State.Running && primary.getHostId() != null
                && protection.getPeerHostId() != null && protection.getSecondaryVmId() != null
                && !Objects.equals(primary.getHostId(), protection.getPeerHostId()) && "primary".equals(protection.getActiveSide())
                && "mirroring".equals(protection.getTransportState()) && "clear".equals(protection.getFencingState())
                && StringUtils.isBlank(getDetailValue(primary.getId(), FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL))
                && isFtProtectionGeneration(primary, getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION));
    }

    private FtctlChangePlanResponse changePlanResponse(UserVmVO primary, JsonObject plan) {
        Map<String, Object> display = new java.util.LinkedHashMap<>();
        if (plan != null) {
            for (String name : List.of("operation_id", "operation", "phase", "generation",
                    "replacement_generation", "volumeid", "error")) {
                String value = changeField(plan, name);
                if (value != null) {
                    display.put(name, value);
                }
            }
            if (plan.has("include_memory")) {
                display.put("include_memory", plan.get("include_memory").getAsBoolean());
            }
            if (plan.has("memory_pause_ms")) {
                display.put("memory_pause_ms", plan.get("memory_pause_ms").getAsLong());
            }
            if (plan.has("captureddisks")) {
                display.put("captureddisks", plan.get("captureddisks").getAsInt());
            }
        }
        boolean eligible = !changeInProgress(plan)
                && canApproveChange(primary, ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId()));
        JsonObject capabilities = eligible ? plannedSnapshotCapabilities(primary) : new JsonObject();
        boolean available = "true".equals(changeField(capabilities, "snapshot"));
        boolean memory = available && "true".equals(changeField(capabilities, "memory_snapshot"));
        List<Map<String, String>> volumes = protectedSnapshotVolumes(primary.getId(), ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId()))
                .stream().map(volume -> Map.of("id", volume.getUuid(), "name", StringUtils.defaultIfBlank(volume.getName(), volume.getUuid())))
                .collect(Collectors.toList());
        return new FtctlChangePlanResponse(primary.getUuid(), getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION),
                available, memory, changeField(capabilities, "memory_reason"), display, volumes, recoveryCopies(primary.getId()));
    }

    private boolean supportsPlannedDiskSnapshot(UserVmVO primary) {
        return "true".equals(changeField(plannedSnapshotCapabilities(primary), "snapshot"));
    }

    private JsonObject plannedSnapshotCapabilities(UserVmVO primary) {
        FtctlActionCommand command = new FtctlActionCommand(FtctlActionCommand.Action.CHANGE_CAPABILITIES, primary.getInstanceName());
        command.setMode("ft");
        command.setWait(15);
        try {
            Answer raw = agentManager.send(primary.getHostId(), command);
            if (!(raw instanceof FtctlActionAnswer) || !raw.getResult()) {
                return new JsonObject();
            }
            JsonObject result = parseJsonObject(((FtctlActionAnswer) raw).getOutput());
            return "ok".equals(changeField(result, "result")) ? result : new JsonObject();
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            return new JsonObject();
        }
    }

    private List<FtctlChangePlanResponse.RecoveryCopy> recoveryCopies(long vmId) {
        List<JsonObject> copies = vmInstanceDetailsDao.listDetails(vmId).stream()
                .filter(detail -> detail.getName().startsWith(DETAIL_FT_RECOVERY_SNAPSHOT))
                .map(detail -> parseJsonObject(detail.getValue()))
                .filter(copy -> copy != null && copy.has("approved_at") && copy.has("approved_volumes") && copy.has("images"))
                .sorted((first, second) -> Long.compare(second.get("approved_at").getAsLong(), first.get("approved_at").getAsLong()))
                .collect(Collectors.toList());
        List<FtctlChangePlanResponse.RecoveryCopy> result = new ArrayList<>();
        for (JsonObject copy : copies) {
            List<FtctlChangePlanResponse.RecoveryDisk> disks = new ArrayList<>();
            JsonObject volumes = copy.getAsJsonObject("approved_volumes");
            JsonObject images = copy.getAsJsonObject("images");
            for (Map.Entry<String, JsonElement> disk : volumes.entrySet()) {
                JsonObject volume = disk.getValue().getAsJsonObject();
                JsonObject image = images.getAsJsonObject(disk.getKey());
                if (image != null) {
                    disks.add(new FtctlChangePlanResponse.RecoveryDisk(changeField(volume, "id"), changeField(volume, "name"),
                            image.get("virtual_size").getAsLong()));
                }
            }
            result.add(new FtctlChangePlanResponse.RecoveryCopy(changeField(copy, "operation_id"), copy.get("approved_at").getAsLong(),
                    disks, copy.has("volumeid") ? "volume" : "vm", copy.has("memory_pause_ms")));
        }
        return result;
    }

    @Override
    public FtctlMemoryRecoveryResponse restoreFtctlMemorySnapshot(long vmId, String snapshotId, String requestId) {
        String copyId = UUID.fromString(snapshotId).toString();
        String destinationId = UUID.fromString(requestId).toString();
        UserVmVO source = validateVirtualMachineExists(vmId);
        JsonObject archive = parseJsonObject(getDetailValue(vmId, DETAIL_FT_RECOVERY_SNAPSHOT + copyId));
        if (!copyId.equals(changeField(archive, "operation_id")) || !archive.has("memory_pause_ms")
                || destinationId.equals(source.getUuid())) {
            throw new CloudRuntimeException("The requested isolated FT memory recovery is unavailable");
        }
        HostVO host = hostDao.findByUuid(changeField(archive, "source_host_uuid"));
        if (host == null || host.getStatus() != Status.Up) {
            throw new CloudRuntimeException("The host retaining the FT memory recovery copy is unavailable");
        }
        JsonObject request = new JsonObject();
        request.addProperty("snapshot_id", copyId);
        request.addProperty("source_vm_uuid", source.getUuid());
        request.addProperty("destination_vm_uuid", destinationId);
        FtctlActionCommand command = new FtctlActionCommand(FtctlActionCommand.Action.CHANGE_RESTORE_MEMORY, source.getInstanceName());
        command.setMode("ft");
        command.setWait(750);
        command.setContextParam(FtctlActionCommand.FT_PLANNED_CHANGE_REQUEST, request.toString());
        JsonObject result;
        try {
            FtctlActionAnswer answer = sendFtctlActionWithLockRetry(host.getId(), command, source);
            result = parseJsonObject(answer.getOutput());
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("The memory recovery host reply is unavailable. Retry the same request.", e);
        }
        if (!"ok".equals(changeField(result, "result")) || !destinationId.equals(changeField(result, "destination_vm_uuid"))
                || !copyId.equals(changeField(result, "snapshot_id")) || !"true".equals(changeField(result, "restored_memory"))) {
            throw new CloudRuntimeException("The recovery host did not confirm the isolated memory recovery");
        }
        return new FtctlMemoryRecoveryResponse(destinationId, changeField(result, "destination_vm_name"), host.getName());
    }

    private static final String FT_RETENTION_POLICY = "ftctl.failback.retention.policy";

    @Inject
    private com.cloud.dc.ClusterDetailsDao retentionClusterDetails;
    @Inject
    private org.apache.cloudstack.storage.datastore.db.SnapshotDataStoreDao retentionSnapshotStoreDao;

    private HostVO retentionHost(UserVmVO vm) {
        return getExecutionHostId(vm) == null ? null : hostDao.findById(getExecutionHostId(vm));
    }

    private JsonObject retentionPolicy(HostVO host) {
        if (host == null || host.getClusterId() == null) {
            return new JsonObject();
        }
        var detail = retentionClusterDetails.findDetail(host.getClusterId(), FT_RETENTION_POLICY);
        return detail == null ? new JsonObject() : parseJsonObject(detail.getValue());
    }

    private void withRetentionPolicyLock(HostVO host, java.util.function.Consumer<JsonObject> operation) {
        GlobalLock lock = GlobalLock.getInternLock("ftctl.failback.retention." + host.getClusterId());
        try {
            if (!lock.lock(10)) {
                throw new CloudRuntimeException("Another failback retention operation is using the cluster policy");
            }
            try {
                operation.accept(retentionPolicy(host));
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    private List<HostVO> retentionHosts(HostVO host) {
        return host == null || host.getClusterId() == null ? List.of()
                : hostDao.listByClusterAndHypervisorType(host.getClusterId(), HypervisorType.KVM);
    }

    private int retentionValue(JsonObject policy, String key, int defaultValue) {
        return policy.has(key) ? policy.get(key).getAsInt() : defaultValue;
    }

    private JsonObject retentionRequest(UserVmVO vm, HostVO agent, List<HostVO> hosts, JsonObject policy, String action) {
        JsonObject req = new JsonObject();
        req.addProperty("source_vm_uuid", vm.getUuid());
        req.addProperty("action", action);
        req.addProperty("days", retentionValue(policy, "days", 30));
        req.addProperty("copies", retentionValue(policy, "copies", 3));
        JsonArray peers = new JsonArray();
        hosts.stream().filter(h -> h.getId() != agent.getId())
                .forEach(h -> peers.add("qemu+ssh://" + h.getPrivateIpAddress() + "/system"));
        req.add("peers", peers);
        return req;
    }

    private JsonObject retentionCall(UserVmVO vm, HostVO host, JsonObject request) {
        FtctlActionCommand command = new FtctlActionCommand(FtctlActionCommand.Action.FAILBACK_RETENTION, vm.getInstanceName());
        command.setMode("ft");
        command.setWait("list".equals(changeField(request, "action")) ? 30 : 1800);
        command.setContextParam(FtctlActionCommand.FT_PLANNED_CHANGE_REQUEST, request.toString());
        try {
            FtctlActionAnswer answer = sendFtctlActionWithLockRetry(host.getId(), command, vm);
            JsonObject output = parseJsonObject(answer.getOutput());
            if (!"ok".equals(changeField(output, "result"))) {
                throw new CloudRuntimeException(StringUtils.defaultIfBlank(changeField(output, "reason"),
                        "Host cannot prove the requested retention operation"));
            }
            return output;
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("FT retention host confirmation is unavailable", e);
        }
    }

    private static final class RetentionCopy {
        private final HostVO owner;
        private final JsonObject data;

        private RetentionCopy(HostVO owner, JsonObject data) {
            this.owner = owner;
            this.data = data;
        }
    }

    private List<RetentionCopy> retentionInventory(UserVmVO vm, List<HostVO> hosts, JsonObject policy, boolean requireAll) {
        List<RetentionCopy> result = new ArrayList<>();
        for (HostVO host : hosts) {
            if (host.getStatus() != Status.Up) {
                if (requireAll) {
                    throw new CloudRuntimeException("A cluster host cannot verify FT disk references");
                }
                continue;
            }
            JsonObject list = retentionCall(vm, host, retentionRequest(vm, host, hosts, policy, "list"));
            for (JsonElement item : list.getAsJsonArray("copies")) {
                JsonObject data = item.getAsJsonObject();
                if (list.has("local_used_percent")) {
                    data.add("local_used_percent", list.get("local_used_percent"));
                }
                result.add(new RetentionCopy(host, data));
            }
        }
        return result;
    }

    private void verifyRetentionAuthority(UserVmVO vm, List<HostVO> hosts) {
        ensureNoActiveChangePlan(vm.getId());
        if (hosts.size() < 2 || hosts.stream().anyMatch(h -> h.getStatus() != Status.Up)) {
            throw new CloudRuntimeException("All FT cluster hosts must be available for retention changes");
        }
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(vm.getId());
        FtctlStatusAnswer ready = fetchRuntimeStatus(vm);
        if (!isCloudManagedFtRuntime(protection) || ready == null || !"primary".equals(ready.getActiveSide())
                || !"clear".equals(ready.getFencingState()) || !"mirroring".equals(ready.getTransportState())) {
            throw new CloudRuntimeException("The original must be active and mirroring before retention changes");
        }
        persistRuntimeState(vm, ready);
        String generation = getJsonString(parseJsonObject(ready.getDetails()), "xcolo_overlay_generation");
        if (!isFtProtectionGeneration(vm, generation)) {
            throw new CloudRuntimeException("The current protection generation is unconfirmed");
        }
    }

    @Override
    public FtctlRetentionResponse getFtctlRetention(long vmId) {
        UserVmVO vm = validateVirtualMachineExists(vmId);
        validatePrimaryProtectionTarget(vm);
        HostVO host = retentionHost(vm);
        JsonObject policy = retentionPolicy(host);
        List<HostVO> hosts = retentionHosts(host);
        List<FtctlRetentionResponse.Copy> copies = new ArrayList<>();
        String reason = null;
        boolean localWarning = false;
        try {
            List<RetentionCopy> inventory = retentionInventory(vm, hosts, policy, false);
            localWarning = inventory.stream().anyMatch(item -> retentionValue(item.data, "local_used_percent", 0) >= 80);
            copies = inventory.stream()
                    .map(row -> new FtctlRetentionResponse.Copy(row.data, row.owner.getName())).collect(Collectors.toList());
        } catch (CloudRuntimeException e) {
            reason = e.getMessage();
        }
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(vmId);
        boolean ready = reason == null && canApproveChange(vm, protection) && hosts.size() >= 2
                && hosts.stream().allMatch(h -> h.getStatus() == Status.Up);
        String poolUuid = changeField(policy, "pool");
        StoragePoolVO pool = poolUuid == null ? null : primaryDataStoreDao.findByUuid(poolUuid);
        boolean poolWarning = pool != null && pool.getCapacityBytes() > 0 && 100.0 * pool.getUsedBytes() / pool.getCapacityBytes() >= 80;
        return new FtctlRetentionResponse(vm.getUuid(), poolUuid, retentionValue(policy, "days", 30),
                retentionValue(policy, "copies", 3), ready, localWarning || poolWarning, reason, copies);
    }

    @Override
    public FtctlRetentionResponse updateFtctlRetention(long vmId, String action, Long poolId, Integer days, Integer copies, String setId) {
        UserVmVO vm = validateVirtualMachineExists(vmId);
        validatePrimaryProtectionTarget(vm);
        try (var lease = ftctlLifecyclePolicy.lockRegistration(vmId)) {
            HostVO host = retentionHost(vm);
            if (host == null || host.getClusterId() == null) {
                throw new CloudRuntimeException("The FT cluster is unavailable");
            }
            List<HostVO> hosts = retentionHosts(host);
            withRetentionPolicyLock(host, policy -> {
                if ("configure".equals(action)) {
                    StoragePoolVO pool = poolId == null ? null : primaryDataStoreDao.findById(poolId);
                    if (hosts.size() < 2 || pool == null || pool.getPoolType() != Storage.StoragePoolType.SharedMountPoint || pool.isInMaintenance()
                            || !Objects.equals(pool.getClusterId(), host.getClusterId())
                            || hosts.stream().anyMatch(h -> storagePoolHostDao.findByPoolHost(poolId, h.getId()) == null)) {
                        throw new CloudRuntimeException("Select a shared GFS2 pool mounted on all FT cluster hosts");
                    }
                    if (days == null || days < 1 || days > 3650 || copies == null || copies < 1 || copies > 100) {
                        throw new CloudRuntimeException("Retention requires 1–3650 days and 1–100 copies");
                    }
                    for (HostVO peer : hosts) {
                        if (peer.getStatus() != Status.Up) {
                            throw new CloudRuntimeException("All FT cluster hosts must verify the GFS2 mount");
                        }
                        JsonObject probe = retentionRequest(vm, peer, hosts, policy, "probe");
                        probe.addProperty("archive_pool", pool.getUuid());
                        retentionCall(vm, peer, probe);
                    }
                    policy.addProperty("pool", pool.getUuid());
                    policy.addProperty("days", days);
                    policy.addProperty("copies", copies);
                    retentionClusterDetails.addDetail(host.getClusterId(), FT_RETENTION_POLICY, policy.toString(), false);
                    logger.info("FT failback retention policy updated for cluster {} from VM {}: pool {}, {} days and {} recent sets",
                            host.getClusterId(), vm.getUuid(), pool.getUuid(), days, copies);
                } else if ("maintain".equals(action)) {
                    maintainRetention(vm, hosts, policy);
                } else if (Set.of("pin", "unpin", "archive", "expire").contains(action)) {
                    if ("archive".equals(action) || "expire".equals(action)) {
                        verifyRetentionAuthority(vm, hosts);
                    }
                    RetentionCopy copy = findRetentionCopy(vm, hosts, policy, setId);
                    executeRetention(vm, hosts, policy, copy, action);
                } else {
                    throw new CloudRuntimeException("Unsupported FT failback retention action");
                }
            });
        }
        return getFtctlRetention(vmId);
    }

    private RetentionCopy findRetentionCopy(UserVmVO vm, List<HostVO> hosts, JsonObject policy, String setId) {
        String id = UUID.fromString(setId).toString();
        return retentionInventory(vm, hosts, policy, true).stream().filter(row -> id.equals(changeField(row.data, "id")))
                .findFirst().orElseThrow(() -> new CloudRuntimeException("The requested FT failback recovery set is unavailable"));
    }

    private void verifyRetentionStorageReferences(RetentionCopy copy, String action) {
        if (!copy.data.has("references")) {
            throw new CloudRuntimeException("The retention host did not return disk references for storage checks");
        }
        Set<String> candidates = new HashSet<>();
        if ("archive".equals(action)) {
            copy.data.getAsJsonArray("references").forEach(path -> candidates.add(path.getAsString()));
        } else {
            StoragePoolVO pool = primaryDataStoreDao.findByUuid(changeField(copy.data, "archive_pool"));
            StoragePoolHostVO mount = pool == null ? null : storagePoolHostDao.findByPoolHost(pool.getId(), copy.owner.getId());
            if (mount == null || StringUtils.isBlank(mount.getLocalPath())) {
                throw new CloudRuntimeException("The retention archive's storage association is unavailable");
            }
            String directory = changeField(copy.data, "archive_directory");
            Path base = StringUtils.isBlank(directory)
                    ? Path.of(mount.getLocalPath(), ".ft-failback-retention", changeField(copy.data, "id")) : Path.of(directory);
            copy.data.getAsJsonArray("disks").forEach(disk ->
                    candidates.add(base.resolve(changeField(disk.getAsJsonObject(), "target") + ".qcow2").toString()));
            candidates.add(base.resolve("nvram.qcow2").toString());
        }
        if (candidates.stream().anyMatch(path -> volumeDao.findByPath(path) != null)) {
            throw new CloudRuntimeException("A Mold volume references the retention member");
        }
        for (StoragePoolHostVO store : storagePoolHostDao.listByHostId(copy.owner.getId())) {
            if (StringUtils.isBlank(store.getLocalPath())) {
                continue;
            }
            Path mount = Path.of(store.getLocalPath()).normalize();
            List<String> paths = new ArrayList<>();
            for (String candidate : candidates) {
                Path path = Path.of(candidate).normalize();
                if (path.startsWith(mount)) {
                    paths.add(path.toString());
                    paths.add(mount.relativize(path).toString());
                }
            }
            if (!paths.isEmpty() && (!volumeDao.listByPoolIdAndPaths(store.getPoolId(), paths).isEmpty()
                    || !retentionSnapshotStoreDao.listByStoreAndInstallPaths(store.getPoolId(), DataStoreRole.Primary, paths).isEmpty())) {
                throw new CloudRuntimeException("A Mold volume or storage snapshot references the retention member");
            }
        }
    }

    private void executeRetention(UserVmVO vm, List<HostVO> hosts, JsonObject policy, RetentionCopy copy, String action) {
        if ("archive".equals(action) || "expire".equals(action)) {
            verifyRetentionStorageReferences(copy, action);
        }
        JsonObject request = retentionRequest(vm, copy.owner, hosts, policy, action);
        request.addProperty("id", changeField(copy.data, "id"));
        if ("archive".equals(action)) {
            String pool = StringUtils.defaultIfBlank(changeField(copy.data, "archive_pool"), changeField(policy, "pool"));
            if (pool == null) {
                throw new CloudRuntimeException("A failback retention GFS2 pool has not been configured");
            }
            request.addProperty("archive_pool", pool);
        }
        retentionCall(vm, copy.owner, request);
        logger.info("FT failback retention {} completed for VM {} set {} on {}",
                action, vm.getUuid(), changeField(copy.data, "id"), copy.owner.getName());
    }

    private void maintainRetention(UserVmVO vm, List<HostVO> hosts, JsonObject policy) {
        verifyRetentionAuthority(vm, hosts);
        if (!policy.has("pool")) {
            throw new CloudRuntimeException("A failback retention GFS2 pool has not been configured");
        }
        List<RuntimeException> deferred = new ArrayList<>();
        for (RetentionCopy copy : retentionInventory(vm, hosts, policy, true)) {
            String phase = changeField(copy.data, "state");
            if ("local".equals(phase) || "archived".equals(phase) && "true".equals(changeField(copy.data, "cleanup_pending"))) {
                maintainRetentionCopy(vm, hosts, policy, copy, "archive", deferred);
            }
        }
        for (RetentionCopy copy : retentionInventory(vm, hosts, policy, true)) {
            if ("true".equals(changeField(copy.data, "eligible")) || "expiring".equals(changeField(copy.data, "state"))) {
                maintainRetentionCopy(vm, hosts, policy, copy, "expire", deferred);
            }
        }
        if (!deferred.isEmpty()) {
            throw deferred.get(0);
        }
    }

    private void maintainRetentionCopy(UserVmVO vm, List<HostVO> hosts, JsonObject policy, RetentionCopy copy,
            String action, List<RuntimeException> deferred) {
        try {
            executeRetention(vm, hosts, policy, copy, action);
        } catch (RuntimeException e) {
            logger.warn("FT retention {} deferred for VM {} set {}: {}", action, vm.getUuid(), changeField(copy.data, "id"), e.getMessage());
            deferred.add(e);
        }
    }

    private void sweepRetention() {
        for (FtctlProtectionVO protection : ftctlProtectionDao.listActive()) {
            if (!isCloudManagedFtRuntime(protection)) {
                continue;
            }
            UserVmVO vm = userVmDao.findById(protection.getPrimaryVmId());
            if (vm == null) {
                continue;
            }
            HostVO host = retentionHost(vm);
            if (host == null || host.getClusterId() == null || !retentionPolicy(host).has("pool")) {
                continue;
            }
            try (var lease = ftctlLifecyclePolicy.lockRegistration(vm.getId())) {
                withRetentionPolicyLock(host, policy -> maintainRetention(vm, retentionHosts(host), policy));
            } catch (RuntimeException e) {
                logger.warn("Failback retention is deferred for VM {}: {}", vm.getUuid(), e.getMessage());
            }
        }
    }

    @Override
    public VolumeResponse restoreFtctlSnapshotVolume(long vmId, String snapshotId, String diskVolumeId, String requestId,
            long poolId, long offeringId, boolean failbackCopy) {
        String copyId = UUID.fromString(snapshotId).toString();
        String restoreId = UUID.fromString(requestId).toString();
        UserVmVO sourceVm = validateVirtualMachineExists(vmId);
        try (var lease = ftctlLifecyclePolicy.lockRegistration(vmId)) {
            HostVO host;
            String target;
            Long retentionDiskSize = null;
            if (failbackCopy) {
                List<HostVO> hosts = retentionHosts(retentionHost(sourceVm));
                RetentionCopy copy = findRetentionCopy(sourceVm, hosts, retentionPolicy(retentionHost(sourceVm)), copyId);
                if (!"archived".equals(changeField(copy.data, "state")) || !diskVolumeId.matches("[a-zA-Z0-9_-]{1,10}")) {
                    throw new CloudRuntimeException("The selected failback recovery disk is unavailable");
                }
                target = diskVolumeId;
                retentionDiskSize = StreamSupport.stream(copy.data.getAsJsonArray("disks").spliterator(), false)
                        .map(JsonElement::getAsJsonObject)
                        .filter(disk -> target.equals(changeField(disk, "target")))
                        .map(disk -> disk.get("size").getAsLong())
                        .findFirst().orElseThrow(() -> new CloudRuntimeException("The selected disk is not part of the failback recovery set"));
                host = copy.owner;
            } else {
                JsonObject archive = parseJsonObject(getDetailValue(vmId, DETAIL_FT_RECOVERY_SNAPSHOT + copyId));
                if (!copyId.equals(changeField(archive, "operation_id"))) {
                    throw new CloudRuntimeException("The requested FT recovery snapshot is unavailable");
                }
                target = archive.getAsJsonObject("approved_volumes").entrySet().stream()
                        .filter(disk -> diskVolumeId.equals(changeField(disk.getValue().getAsJsonObject(), "id")))
                        .map(Map.Entry::getKey).findFirst()
                        .orElseThrow(() -> new CloudRuntimeException("The selected disk is not part of this FT recovery snapshot"));
                host = hostDao.findByUuid(changeField(archive, "source_host_uuid"));
            }
            StoragePoolVO pool = primaryDataStoreDao.findById(poolId);
            StoragePoolHostVO mounted = host == null ? null : storagePoolHostDao.findByPoolHost(poolId, host.getId());
            DiskOfferingVO offering = recoveryDiskOfferingDao.findById(offeringId);
            if (host == null || host.getStatus() != Status.Up || pool == null || mounted == null
                    || pool.getDataCenterId() != sourceVm.getDataCenterId() || pool.isInMaintenance() || offering == null
                    || !Set.of(Storage.StoragePoolType.Filesystem, Storage.StoragePoolType.SharedMountPoint).contains(pool.getPoolType())
                    || !volumeApiService.doesStoragePoolSupportDiskOffering(pool, offering)) {
                throw new CloudRuntimeException("Select compatible file-based storage accessible from the recovery snapshot host");
            }
            if (retentionDiskSize != null && offering.isCustomized()) {
                volumeApiService.validateCustomDiskOfferingSizeRange(retentionDiskSize / ByteScaleUtils.GiB);
            }
            Account owner = recoveryAccountDao.findById(sourceVm.getAccountId());
            if (owner == null || owner.getRemoved() != null) {
                throw new CloudRuntimeException("The owner of the recovery volume is unavailable");
            }
            ProjectVO project = owner.getType() == Account.Type.PROJECT ?
                    recoveryProjectDao.findByProjectAccountId(owner.getId()) : null;
            if (owner.getType() == Account.Type.PROJECT && project == null) {
                throw new CloudRuntimeException("The project owning the recovery volume is unavailable");
            }
            String fileName = restoreId + ".qcow2";
            String requestKey = "ftctl.recovery.restore." + restoreId;
            String identity = copyId + "/" + target + "/" + poolId + "/" + offeringId;
            String previous = getDetailValue(vmId, requestKey);
            if (previous != null && !previous.equals(identity)) {
                throw new CloudRuntimeException("A recovery request cannot change its snapshot, disk or destination");
            }
            VolumeVO restored = volumeDao.findByPoolIdAndPath(poolId, fileName);
            if (restored != null) {
                if (previous == null || !Objects.equals(restored.getAccountId(), owner.getId()) || restored.getInstanceId() != null
                        || restored.getState() != Volume.State.Ready) {
                    throw new CloudRuntimeException("The isolated volume path is already in use");
                }
                return recoveryResponses.createVolumeResponse(ResponseObject.ResponseView.Full, restored);
            }
            if (previous == null && vmInstanceDetailsDao.persist(new VMInstanceDetailVO(vmId, requestKey, identity, false)) == null) {
                throw new CloudRuntimeException("Unable to record the recovery volume request");
            }
            JsonObject request = new JsonObject();
            request.addProperty("snapshot_id", copyId);
            if (failbackCopy) {
                request.addProperty("id", copyId);
                request.addProperty("action", "restore");
            }
            request.addProperty("restore_id", restoreId);
            request.addProperty("source_vm_uuid", sourceVm.getUuid());
            request.addProperty("disk_target", target);
            request.addProperty("pool_uuid", pool.getUuid());
            FtctlActionCommand command = new FtctlActionCommand(failbackCopy ? FtctlActionCommand.Action.FAILBACK_RETENTION
                    : FtctlActionCommand.Action.CHANGE_RESTORE, sourceVm.getInstanceName());
            command.setMode("ft");
            command.setWait(750);
            command.setContextParam(FtctlActionCommand.FT_PLANNED_CHANGE_REQUEST, request.toString());
            JsonObject result;
            try {
                FtctlActionAnswer answer = sendFtctlActionWithLockRetry(host.getId(), command, sourceVm);
                result = parseJsonObject(answer.getOutput());
            } catch (AgentUnavailableException | OperationTimedoutException e) {
                throw new CloudRuntimeException("The recovery host reply is unavailable. Retry the same restore request.", e);
            }
            if (!restoreId.equals(changeField(result, "restore_id")) || !"ok".equals(changeField(result, "result"))
                    || !pool.getUuid().equals(changeField(result, "pool_uuid"))
                    || !StringUtils.endsWith(changeField(result, "path"), "/" + fileName)) {
                throw new CloudRuntimeException("The recovery host did not confirm the isolated volume");
            }
            String name = "FT recovery " + restoreId.substring(0, 8);
            var importCommand = ImportVolumeCmd.forRecoveryCopy(fileName, name, poolId, offeringId,
                    project == null ? owner.getAccountName() : null, project == null ? owner.getDomainId() : null,
                    project == null ? null : project.getId());
            return recoveryVolumes.importVolume(importCommand);
        }
    }

    private static String changeField(JsonObject plan, String name) {
        return plan != null && plan.has(name) && plan.get(name).isJsonPrimitive() ? plan.get(name).getAsString() : null;
    }

    private static boolean changeInProgress(JsonObject plan) {
        return plan != null && !"completed".equals(changeField(plan, "phase"));
    }

    private void ensureNoActiveChangePlan(long vmId) {
        if (changeInProgress(readChangePlan(vmId)) || ftctlLifecyclePolicy.hasActiveShapePlan(vmId)) {
            throw new CloudRuntimeException("A planned FT change is in progress for this VM");
        }
    }

    private JsonObject readChangePlan(long vmId) {
        String stored = getDetailValue(vmId, DETAIL_FT_CHANGE_PLAN);
        if (stored == null) {
            return null;
        }
        JsonObject plan = parseJsonObject(stored);
        if (plan == null || changeField(plan, "operation_id") == null || changeField(plan, "phase") == null) {
            throw new CloudRuntimeException("Stored FT change plan is invalid");
        }
        return plan;
    }

    private void saveChangePhase(long vmId, JsonObject plan, String phase) {
        plan.addProperty("phase", phase);
        plan.remove("error");
        writeChangePlan(vmId, plan);
    }

    private void writeChangePlan(long vmId, JsonObject plan) {
        VMInstanceDetailVO previous = vmInstanceDetailsDao.findDetail(vmId, DETAIL_FT_CHANGE_PLAN);
        if (previous == null) {
            VMInstanceDetailVO detail = new VMInstanceDetailVO(vmId, DETAIL_FT_CHANGE_PLAN, plan.toString(), false);
            if (vmInstanceDetailsDao.persist(detail) == null) {
                throw new CloudRuntimeException("Unable to create the FT change plan");
            }
        } else {
            VMInstanceDetailVO update = vmInstanceDetailsDao.createForUpdate(previous.getId());
            update.setValue(plan.toString());
            if (!vmInstanceDetailsDao.update(previous.getId(), update)) {
                throw new CloudRuntimeException("Unable to update the FT change plan");
            }
        }
    }

    private FtctlActionResponse prepareFtctlStandbyMaintenance(UserVmVO primary) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        if (!isCloudManagedFtRuntime(protection) || !isFtProtectionGeneration(primary, generation) || !"primary".equals(protection.getActiveSide())
                || primary.getState() != VirtualMachine.State.Running
                || protection.getSecondaryVmId() == null || protection.getPeerHostId() == null) {
            throw new CloudRuntimeException("Planned standby maintenance requires a running FT primary");
        }
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            throw new CloudRuntimeException(FT_OPERATION_IN_PROGRESS);
        }
        try {
            UserVmVO secondary = validateVirtualMachineExists(protection.getSecondaryVmId());
            if (Objects.equals(primary.getHostId(), protection.getPeerHostId())
                    || (secondary.getState() != VirtualMachine.State.Stopped
                    && !Objects.equals(secondary.getHostId(), protection.getPeerHostId()))) {
                throw new CloudRuntimeException("The running FT VMs must be on separate registered hosts");
            }
            if (!"mirroring".equals(protection.getTransportState()) && !"standby_maintenance".equals(protection.getTransportState())) {
                throw new CloudRuntimeException("The FT replica must be mirroring before standby maintenance");
            }
            FtctlActionResponse response = executeFtctlAgentAction(primary, FtctlActionCommand.Action.PLANNED_STANDBY_MAINTENANCE, false);
            FtctlStatusAnswer detached = fetchRuntimeStatus(primary);
            if (detached == null || !"paused".equals(detached.getAdminState())
                    || !"standby_maintenance".equals(detached.getTransportState()) || !"primary".equals(detached.getActiveSide())) {
                throw new CloudRuntimeException("The FT engine did not confirm standalone execution of the primary");
            }
            if (secondary.getState() != VirtualMachine.State.Stopped) {
                var stopped = userVmService.stopFtctlSecondaryVm(secondary.getId());
                if (stopped == null || stopped.getState() != VirtualMachine.State.Stopped) {
                    throw new CloudRuntimeException("The FT standby stop could not be confirmed");
                }
            }
            putVmDetail(primary.getId(), FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL,
                    "peer:" + protection.getPeerHostId() + ":" + generation);
            return response;
        } catch (ConcurrentOperationException e) {
            throw new CloudRuntimeException("The FT standby maintenance operation must be retried", e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private FtctlActionResponse resumePlannedFtctlStandbyMaintenance(UserVmVO primary, String maintenance) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        String prefix = isCloudManagedFtRuntime(protection) ? "peer:" + protection.getPeerHostId() + ":" : "";
        String suspendedGeneration = maintenance.startsWith(prefix) ? maintenance.substring(prefix.length()) : null;
        if (prefix.isEmpty() || !isFtProtectionGeneration(primary, suspendedGeneration)
                || protection.getPeerHostId() == null || protection.getSecondaryVmId() == null
                || !"primary".equals(protection.getActiveSide()) || primary.getState() != VirtualMachine.State.Running
                || Objects.equals(primary.getHostId(), protection.getPeerHostId())) {
            throw new CloudRuntimeException("Planned FT resume requires the registered primary and standby");
        }
        validateFtRelocationHost(protection.getPeerHostId(), primary);
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            throw new CloudRuntimeException(FT_OPERATION_IN_PROGRESS);
        }
        try {
            FtctlStatusAnswer runtime = fetchRuntimeStatus(primary);
            if (runtime == null) {
                throw new CloudRuntimeException("Unable to verify FT runtime before resuming standby");
            }
            if ("failed".equals(runtime.getTransportState())) {
                executeFtctlAgentAction(primary, FtctlActionCommand.Action.PLANNED_STANDBY_MAINTENANCE, false);
                runtime = fetchRuntimeStatus(primary);
                if (runtime == null || !"standby_maintenance".equals(runtime.getTransportState())) {
                    throw new CloudRuntimeException("Unable to confirm safe FT runtime before retrying standby resume");
                }
            }
            if ("standby_maintenance".equals(runtime.getTransportState())) {
                executeFtctlAgentAction(primary, FtctlActionCommand.Action.RESUME_STANDBY_LIVE, false);
            }
            FtctlStatusAnswer ready = awaitFtMirroring(primary, protection, protection.getPeerHostId(), suspendedGeneration);
            removeVmDetail(primary.getId(), FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL);
            FtctlActionResponse response = new FtctlActionResponse();
            response.setAction("planned-standby-resume");
            response.setResult("ok");
            response.setProtectionState(ready.getProtectionState());
            response.setTransportState(ready.getTransportState());
            response.setActiveSide(ready.getActiveSide());
            response.setAdminState(ready.getAdminState());
            return response;
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private FtctlStatusAnswer awaitFtMirroring(UserVmVO primary, FtctlProtectionVO protection, long peerHostId, String suspendedGeneration) {
        if (!isCloudManagedFtRuntime(protection) || !Objects.equals(protection.getPeerHostId(), peerHostId)
                || protection.getSecondaryVmId() == null) {
            throw new CloudRuntimeException("The expected standby registration is missing");
        }
        UserVmVO secondary = validateVirtualMachineExists(protection.getSecondaryVmId());
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(420);
        long nextReconcile = System.nanoTime();
        do {
            FtctlStatusAnswer ready = fetchRuntimeStatus(primary);
            if (ready != null) {
                persistRuntimeState(primary, ready);
                JsonObject runtime = parseJsonObject(ready.getDetails());
                String generation = getJsonString(runtime, "xcolo_overlay_generation");
                if ("colo_running".equals(ready.getProtectionState()) && "mirroring".equals(ready.getTransportState())
                        && "primary".equals(ready.getActiveSide()) && "active".equals(ready.getAdminState())
                        && "clear".equals(ready.getFencingState()) && isFtProtectionGeneration(primary, generation)
                        && !Objects.equals(suspendedGeneration, generation)
                        && secondary.getInstanceName().equals(getJsonString(runtime, "secondary_vm_name"))
                        && verifyRunningFtStandby(secondary.getId(), peerHostId)) {
                    return ready;
                }
                if ("failed".equals(getJsonString(runtime, "protect_job_state")) || "failed".equals(ready.getTransportState())) {
                    throw new CloudRuntimeException("FT standby protection failed: " + StringUtils.defaultIfBlank(ready.getLastError(), "runtime error"));
                }
                if ("done".equals(getJsonString(runtime, "protect_job_state")) && System.nanoTime() >= nextReconcile) {
                    nextReconcile = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
                    try {
                        executeFtctlAgentAction(primary, FtctlActionCommand.Action.RECONCILE_FT_RUNTIME, false);
                    } catch (CloudRuntimeException e) {
                        logger.debug("FT runtime is still converging for VM {}", primary.getUuid(), e);
                    }
                }
            }
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CloudRuntimeException("Interrupted while verifying FT standby mirroring", e);
            }
        } while (System.nanoTime() < deadline);
        throw new CloudRuntimeException("Timed out waiting for verified FT standby mirroring. Check the protection state before retrying.");
    }

    private boolean verifyRunningFtStandby(long vmId, long peerHostId) {
        UserVmVO vm = validateVirtualMachineExists(vmId);
        try {
            Answer answer = agentManager.send(peerHostId, new CheckVirtualMachineCommand(vm.getInstanceName()));
            if (!(answer instanceof CheckVirtualMachineAnswer) || !answer.getResult()
                    || ((CheckVirtualMachineAnswer) answer).getState() != VirtualMachine.PowerState.PowerOn) {
                return false;
            }
            if (vm.getState() == VirtualMachine.State.Stopped) {
                virtualMachineManager.stateTransitTo(vm, VirtualMachine.Event.FollowAgentPowerOnReport, peerHostId);
                vm = validateVirtualMachineExists(vmId);
            }
            return vm.getState() == VirtualMachine.State.Running && Objects.equals(peerHostId, vm.getHostId());
        } catch (AgentUnavailableException | OperationTimedoutException | NoTransitionException e) {
            logger.debug("Unable to verify running FT standby {}", vm.getUuid(), e);
            return false;
        }
    }

    private FtctlActionResponse executePlannedFtctlStop(UserVmVO primary) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        if (!isCloudManagedFtRuntime(protection)) {
            throw new CloudRuntimeException("Planned stop requires a managed FT protection pair");
        }
        FtctlActionResponse response = releaseFtctlProtection(primary.getId(), false);
        try {
            var stopped = userVmService.stopVirtualMachine(primary.getId(), false);
            if (stopped == null || stopped.getState() != VirtualMachine.State.Stopped) {
                throw new CloudRuntimeException("FT was released but the VM stop could not be confirmed");
            }
            response.setAction("planned-stop");
            return response;
        } catch (ConcurrentOperationException e) {
            throw new CloudRuntimeException("FT was released but the VM could not be stopped", e);
        }
    }

    private FtctlActionResponse executePlannedFtctlSwitchover(UserVmVO primary) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        if (!isCloudManagedFtRuntime(protection) || !isFtProtectionGeneration(primary, generation)
                || !"primary".equals(protection.getActiveSide()) || !"active".equals(protection.getAdminState())) {
            throw new CloudRuntimeException("Planned switchover requires the active primary and a managed FT generation");
        }
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            throw new CloudRuntimeException(FT_OPERATION_IN_PROGRESS);
        }
        try {
            String registeredHost = getDetailValue(primary.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID);
            HostVO source = StringUtils.isNumeric(registeredHost) ? hostDao.findById(Long.valueOf(registeredHost)) : null;
            HostVO target = protection.getPeerHostId() == null ? null : hostDao.findById(protection.getPeerHostId());
            UserVmVO secondary = protection.getSecondaryVmId() == null ? null : userVmDao.findById(protection.getSecondaryVmId());
            if (source == null || target == null || secondary == null || secondary.getRemoved() != null
                    || source.getId() == target.getId() || source.getStatus() != Status.Up || target.getStatus() != Status.Up
                    || source.isInMaintenanceStates() || target.isInMaintenanceStates()
                    || !Objects.equals(getExecutionHostId(secondary), target.getId())
                    || !Objects.equals(getExecutionHostId(primary), source.getId())
                    || !Set.of(VirtualMachine.State.Running, VirtualMachine.State.Stopped).contains(primary.getState())
                    || (primary.getState() == VirtualMachine.State.Running && !"mirroring".equals(protection.getTransportState()))) {
                throw new CloudRuntimeException("Both registered hosts and the FT replica must be ready for planned switchover");
            }
            String plan = UUID.nameUUIDFromBytes(("ft-planned:" + protection.getId() + ":" + generation)
                    .getBytes(StandardCharsets.UTF_8)).toString();
            JsonObject request = new JsonObject();
            request.addProperty("operation_id", plan);
            request.addProperty("operation", "switchover");
            request.addProperty("generation", generation);
            request.addProperty("source_host_uuid", source.getUuid());
            request.addProperty("source_vm_uuid", primary.getUuid());
            request.addProperty("target_host_uuid", target.getUuid());
            request.addProperty("target_vm_uuid", secondary.getUuid());
            JsonObject prepared = requestPlannedFtctlAction(primary, source, FtctlActionCommand.Action.PLAN_BEGIN, request);
            String phase = getJsonString(prepared.getAsJsonObject("plan"), "phase");
            if (primary.getState() == VirtualMachine.State.Running) {
                if (!"prepared".equals(phase) || secondary.getState() != VirtualMachine.State.Running) {
                    throw new CloudRuntimeException("The planned operation and its receiver must be ready before stopping the source");
                }
                virtualMachineManager.stopForced(primary.getUuid());
            } else if (!Set.of("stopped", "fenced", "completed").contains(phase)) {
                throw new CloudRuntimeException("Retry requires matching planned source stop evidence");
            }
            JsonObject proof = requestPlannedFtctlAction(primary, source, FtctlActionCommand.Action.PLAN_FENCE, request);
            JsonObject witness = proof.has("fence") && proof.get("fence").isJsonObject() ? proof.getAsJsonObject("fence") : null;
            if (witness == null || !"vm_stopped_fenced".equals(getJsonString(witness, "state"))
                    || !source.getUuid().equals(getJsonString(witness, "source_host_uuid"))
                    || !primary.getUuid().equals(getJsonString(witness, "source_vm_uuid"))
                    || !generation.equals(getJsonString(witness, "generation"))) {
                throw new CloudRuntimeException("Planned source fencing could not be verified");
            }
            promoteFtSecondary(primary, secondary, source, target, protection, generation, witness);
            FtctlProtectionVO current = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
            if (current == null || !"secondary".equals(current.getActiveSide())) {
                throw new CloudRuntimeException("Planned switchover result is unconfirmed; retry to check the existing operation");
            }
            putVmDetail(primary.getId(), DETAIL_FENCING_REASON, "planned_switchover");
            try {
                requestPlannedFtctlAction(primary, source, FtctlActionCommand.Action.PLAN_COMPLETE, request);
            } catch (AgentUnavailableException | OperationTimedoutException | RuntimeException e) {
                logger.warn("Planned FT promotion completed but its source acknowledgement could not be recorded", e);
            }
            FtctlActionResponse response = new FtctlActionResponse();
            response.setResult("ok");
            response.setAction("planned-switchover");
            response.setOutput("Planned FT switchover completed");
            return response;
        } catch (ResourceUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("Planned FT operation lost contact with an assigned host; verify before retrying", e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private JsonObject requestPlannedFtctlAction(UserVmVO primary, HostVO source, FtctlActionCommand.Action action, JsonObject request)
            throws AgentUnavailableException, OperationTimedoutException {
        FtctlActionCommand command = new FtctlActionCommand(action, primary.getInstanceName());
        command.setMode("ft");
        command.setWait(30);
        command.setContextParam(FtctlActionCommand.FT_SOURCE_INCIDENT_REQUEST, request.toString());
        FtctlActionAnswer answer = sendFtctlActionWithLockRetry(source.getId(), command, primary);
        JsonObject result = parseJsonObject(answer.getOutput());
        JsonObject plan = result != null && result.has("plan") && result.get("plan").isJsonObject()
                ? result.getAsJsonObject("plan") : null;
        if (plan == null || !"ok".equals(getJsonString(result, "result"))
                || !getJsonString(request, "operation_id").equals(getJsonString(plan, "operation_id"))
                || !getJsonString(request, "generation").equals(getJsonString(result, "generation"))) {
            throw new CloudRuntimeException("The FT source did not confirm the planned operation identity");
        }
        return result;
    }

    private FtctlActionResponse recoverFtGuest(UserVmVO primary) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        if (!isCloudManagedFtRuntime(protection) || !isFtProtectionGeneration(primary, generation)) {
            throw new CloudRuntimeException("FT guest recovery requires an active managed FT protection generation");
        }
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            throw new CloudRuntimeException("An FT action is already running");
        }
        try {
            FtctlProtectionVO current = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
            Long hostId = getExecutionHostId(primary);
            HostVO source = hostId == null ? null : hostDao.findById(hostId);
            if (current == null || !Objects.equals(current.getId(), protection.getId()) || source == null ||
                    source.getStatus() != Status.Up || !"primary".equals(current.getActiveSide()) ||
                    !"active".equals(current.getAdminState()) || !"clear".equals(current.getFencingState()) ||
                    !generation.equals(getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION))) {
                throw new CloudRuntimeException("FT guest recovery requires an unfenced active primary on an available host");
            }
            JsonObject result = requestFtSourceIncident(primary, source, generation, FtctlActionCommand.Action.INCIDENT_RESET_GUEST);
            if (!"ok".equals(getJsonString(result, "result"))) {
                throw new CloudRuntimeException("FT guest reset was not accepted: " +
                        StringUtils.defaultIfBlank(getJsonString(result, "reason"), "unconfirmed guest or host state"));
            }
            publishFtctlEvent(primary, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("FT guest reset accepted by the source host for VM %s", primary.getUuid()));
            return buildActionResponseFromProtection(primary, FtctlActionCommand.Action.INCIDENT_RESET_GUEST,
                    current, "Guest reset accepted. Guest health remains pending until observed.");
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("Unable to confirm FT guest reset with the original host", e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private FtctlActionResponse coldRecoverFtGuest(UserVmVO primary) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
        if (!isCloudManagedFtRuntime(protection)) {
            throw new CloudRuntimeException("Cold recovery requires a managed FT replica");
        }
        Object lock = new Object();
        if (cloudManagedFailoverLocks.putIfAbsent(protection.getId(), lock) != null) {
            throw new CloudRuntimeException("An FT action is already running");
        }
        try {
            FtctlProtectionVO current = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
            String generation = getDetailValue(primary.getId(), DETAIL_FT_PROMOTED_GENERATION);
            String originalHostId = getDetailValue(primary.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID);
            HostVO source = StringUtils.isNumeric(originalHostId) ? hostDao.findById(Long.valueOf(originalHostId)) : null;
            HostVO target = current == null || current.getPeerHostId() == null ? null : hostDao.findById(current.getPeerHostId());
            if (current == null || !Objects.equals(protection.getId(), current.getId()) ||
                    !"secondary".equals(current.getActiveSide()) || !"active".equals(current.getAdminState()) ||
                    !"failed_over".equals(current.getProtectionState()) || !"vm-fenced".equals(current.getFencingState()) ||
                    !isFtProtectionGeneration(primary, generation) || source == null || source.getStatus() != Status.Up ||
                    target == null || target.getStatus() != Status.Up || source.getId() == target.getId() ||
                    StringUtils.isBlank(current.getSecondaryVmName())) {
                throw new CloudRuntimeException("Cold recovery requires an active VM-fenced replica and both hosts available");
            }
            JsonObject request = new JsonObject();
            request.addProperty("source_vm_uuid", primary.getUuid());
            request.addProperty("source_host_uuid", source.getUuid());
            request.addProperty("secondary_vm", current.getSecondaryVmName());
            request.addProperty("generation", generation);
            FtctlActionCommand command = new FtctlActionCommand(FtctlActionCommand.Action.INCIDENT_COLD_BOOT, primary.getInstanceName());
            command.setMode("ft");
            command.setWait(180);
            command.setContextParam(FtctlActionCommand.FT_SOURCE_INCIDENT_REQUEST, request.toString());
            FtctlActionAnswer answer = sendFtctlActionWithLockRetry(source.getId(), command, primary);
            if (!"ok".equals(getJsonString(parseJsonObject(answer.getOutput()), "result"))) {
                throw new CloudRuntimeException("Unable to confirm a fresh boot of the committed FT replica");
            }
            publishFtctlEvent(primary, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Cold-booted FT replica %s from verified volumes", current.getSecondaryVmName()));
            return buildActionResponseFromProtection(primary, FtctlActionCommand.Action.INCIDENT_COLD_BOOT,
                    current, "Replica has booted. Verify service health.");
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("Unable to confirm cold recovery with the original host", e);
        } finally {
            cloudManagedFailoverLocks.remove(protection.getId(), lock);
        }
    }

    private void saveFtSourceIncident(UserVmVO primary, JsonObject observation) {
        String kind = getJsonString(observation, "fault");
        String guest = getJsonString(observation, "guest");
        JsonObject previous = parseJsonObject(getDetailValue(primary.getId(), DETAIL_FT_SOURCE_INCIDENT));
        if (StringUtils.equals(getJsonString(observation, "generation"), getJsonString(previous, "generation")) &&
                StringUtils.equals(kind, getJsonString(previous, "kind")) && StringUtils.equals(guest, getJsonString(previous, "guest"))) {
            return;
        }
        JsonObject incident = new JsonObject();
        incident.addProperty("kind", kind);
        incident.addProperty("guest", guest);
        incident.addProperty("generation", getJsonString(observation, "generation"));
        incident.addProperty("observedAt", Instant.now().toString());
        putVmDetail(primary.getId(), DETAIL_FT_SOURCE_INCIDENT, incident.toString());
        if (Set.of("qemu_crashed", "guest_panicked", "guest_unresponsive", "vm_stop_unconfirmed").contains(StringUtils.trimToEmpty(kind))) {
            publishFtctlEvent(primary, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("FT source incident %s for VM %s", kind, primary.getUuid()));
        }
    }

    private void promoteAutomaticFtSecondary(UserVmVO primary, UserVmVO secondary, HostVO source, HostVO target,
                                             FtctlProtectionVO protection, String generation, JsonObject witness)
            throws AgentUnavailableException, OperationTimedoutException {
        GlobalLock lock = automaticFenceLock(primary.getId());
        try {
            if (!lock.lock(1)) {
                return;
            }
            try {
                FtctlProtectionVO current = ftctlProtectionDao.findActiveByPrimaryVmId(primary.getId());
                if (current == null || !Objects.equals(protection.getId(), current.getId()) ||
                        !Objects.equals(source.getId(), registeredFtSourceHostId(primary)) ||
                        !Objects.equals(secondary.getId(), current.getSecondaryVmId()) ||
                        !Objects.equals(target.getId(), current.getPeerHostId()) ||
                        !Objects.equals(getExecutionHostId(userVmDao.findById(secondary.getId())), target.getId()) ||
                        !generation.equals(getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION)) ||
                        !"primary".equals(current.getActiveSide()) || !"active".equals(current.getAdminState()) ||
                        Set.of("failing_back", "disabled").contains(StringUtils.trimToEmpty(current.getProtectionState()))) {
                    return;
                }
                JsonObject operation = readFenceOperation(primary.getId());
                String witnessId = getJsonString(witness, "fence_id");
                if (operation != null && (!matchesFenceOperation(primary, current, operation) ||
                        !Objects.equals(witnessId, getJsonString(operation, "witness")) ||
                        !Objects.equals(getJsonString(witness, "state"), getJsonString(operation, "fence")))) {
                    putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER, "xcolo_fence_identity_conflict");
                    return;
                }
                if ("failing_over".equals(current.getProtectionState()) && operation == null) {
                    return;
                }
                operation = storeFenceOperation(primary, current, witness, AUTO_FENCE_IN_PROGRESS, null);
                try {
                    boolean promoted = promoteFtSecondary(primary, secondary, source, target, current, generation, witness);
                    setFenceOutcome(primary.getId(), operation, promoted ? AUTO_FENCE_COMPLETED : FENCE_ATTENTION_REQUIRED,
                            promoted ? null : StringUtils.defaultIfBlank(getDetailValue(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER),
                                    FT_FENCE_UNCONFIRMED));
                } catch (AgentUnavailableException | OperationTimedoutException | RuntimeException e) {
                    setFenceOutcome(primary.getId(), operation, FENCE_ATTENTION_REQUIRED, FT_FENCE_UNCONFIRMED);
                    throw e;
                }
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    private boolean promoteFtSecondary(UserVmVO primary, UserVmVO secondary, HostVO source, HostVO target,
                                    FtctlProtectionVO protection, String generation, JsonObject witness)
            throws AgentUnavailableException, OperationTimedoutException {
        String operation = automaticFenceOperationId(protection, generation);
        JsonObject request = new JsonObject();
        request.addProperty("source_vm", primary.getInstanceName());
        request.addProperty("secondary_vm", secondary.getInstanceName());
        request.addProperty("secondary_uuid", primary.getUuid());
        request.addProperty("source_host_uuid", source.getUuid());
        request.addProperty("generation", generation);
        request.addProperty("operation_id", operation);
        boolean vmFenced = "vm_stopped_fenced".equals(getJsonString(witness, "state"));
        request.add("fence", witness);
        FtctlActionCommand command = new FtctlActionCommand(FtctlActionCommand.Action.FAILOVER, secondary.getInstanceName());
        command.setMode("ft");
        command.setWait(60);
        command.setContextParam(FtctlActionCommand.FT_TARGET_PROMOTION_REQUEST, request.toString());
        Answer answer = agentManager.send(target.getId(), command);
        JsonObject reply = answer instanceof FtctlActionAnswer ? parseJsonObject(((FtctlActionAnswer) answer).getOutput()) : null;
        if (answer == null || !answer.getResult() || !operation.equals(getJsonString(reply, "operation_id")) ||
                !"ok".equals(getJsonString(reply, "result")) || !"secondary".equals(getJsonString(reply, "active_side")) ||
                !"colo_failover".equals(getJsonString(reply, "transport_state"))) {
            putVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER,
                    StringUtils.defaultIfBlank(getJsonString(reply, "reason"), FT_FENCE_UNCONFIRMED));
            return false;
        }
        putVmDetail(primary.getId(), DETAIL_FT_PROMOTED_GENERATION, generation);
        putVmDetail(primary.getId(), DETAIL_FENCING_RESULT, vmFenced ? "vm-stopped-fenced" : FENCING_RESULT_IPMI_CONFIRMED);
        putVmDetail(primary.getId(), DETAIL_FENCING_REASON, vmFenced ? "source_qemu_crashed" : "source_power_confirmed_off");
        removeVmDetail(primary.getId(), DETAIL_FT_PROMOTION_BLOCKER);
        JsonObject observation = new JsonObject();
        observation.addProperty("xcolo_observed_at", Instant.now().toString());
        observation.addProperty("xcolo_observed_primary_domain_state", "not-found");
        observation.addProperty("xcolo_observed_secondary_domain_state", "running");
        persistRuntimeState(primary, new FtctlStatusAnswer(new FtctlStatusCommand(primary.getInstanceName()), true,
                observation.toString(), "ok", primary.getInstanceName(), "ft", "failed_over", "colo_failover", "secondary",
                "active", vmFenced ? "vm-fenced" : "ipmi-fenced", "", null, null, null));
        clearCloudManagedFailoverCandidate(primary.getId());
        publishFtctlEvent(primary, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("FT secondary promoted after verifying %s on host %s, operation %s",
                        vmFenced ? "source VM fence" : "source power off", source.getName(), operation));
        return true;
    }

    private boolean isCloudManagedAutomaticFailoverProtection(FtctlProtectionVO protection) {
        if (!isCloudManagedProvisioning(protection)) {
            return false;
        }
        String mode = StringUtils.trimToEmpty(protection.getMode()).toLowerCase(Locale.ROOT);
        if (!"ha".equals(mode) && !"dr".equals(mode)) {
            return false;
        }
        String activeSide = StringUtils.trimToEmpty(protection.getActiveSide()).toLowerCase(Locale.ROOT);
        if (StringUtils.isNotBlank(activeSide) && !"primary".equals(activeSide)) {
            return false;
        }
        String adminState = StringUtils.trimToEmpty(protection.getAdminState()).toLowerCase(Locale.ROOT);
        if ("paused".equals(adminState) || "inactive".equals(adminState)) {
            return false;
        }
        String protectionState = StringUtils.trimToEmpty(protection.getProtectionState()).toLowerCase(Locale.ROOT);
        return !"failed_over".equals(protectionState) && !"failing_back".equals(protectionState) &&
                !"disabled".equals(protectionState) && !"error".equals(protectionState);
    }

    private CloudManagedFailoverSignal detectCloudManagedFailoverSignal(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                                        FtctlStatusAnswer statusAnswer) {
        String detailLastError = getDetailValue(primaryVm.getId(), DETAIL_LAST_ERROR);
        if (isCloudManagedFailoverRuntimeCandidate(detailLastError) ||
                isCloudManagedFailoverRuntimeCandidate(protection.getLastError())) {
            return new CloudManagedFailoverSignal(true,
                    StringUtils.defaultIfBlank(getDetailValue(primaryVm.getId(), DETAIL_AUTO_FAILOVER_REASON), "primary_domain_missing"));
        }
        if (isCloudManagedFailoverSuspect(protection)) {
            return new CloudManagedFailoverSignal(true,
                    StringUtils.defaultIfBlank(getDetailValue(primaryVm.getId(), DETAIL_AUTO_FAILOVER_REASON), "previous_failover_suspect"));
        }
        if (primaryVm.getState() != VirtualMachine.State.Running) {
            return new CloudManagedFailoverSignal(true, "primary_vm_not_running");
        }
        HostVO sourceHost = resolveExecutionHost(primaryVm);
        if (sourceHost != null && sourceHost.getStatus() != null && sourceHost.getStatus().lostConnection()) {
            return new CloudManagedFailoverSignal(true, "primary_host_lost_connection");
        }
        if (statusAnswer == null && sourceHost != null && sourceHost.getStatus() != null && sourceHost.getStatus().lostConnection()) {
            return new CloudManagedFailoverSignal(true, "runtime_unavailable_and_primary_host_lost_connection");
        }
        return new CloudManagedFailoverSignal(false, null);
    }

    private boolean isCloudManagedFailoverRuntimeCandidate(String lastError) {
        String value = StringUtils.trimToEmpty(lastError);
        return LAST_ERROR_CLOUD_MANAGED_FAILOVER_CANDIDATE.equalsIgnoreCase(value) ||
                LAST_ERROR_CLOUD_MANAGED_FAILOVER_SUSPECT.equalsIgnoreCase(value);
    }

    private boolean isCloudManagedFailoverSuspect(FtctlProtectionVO protection) {
        return protection != null &&
                ("failover_suspect".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getProtectionState())) ||
                        LAST_ERROR_CLOUD_MANAGED_FAILOVER_SUSPECT.equalsIgnoreCase(StringUtils.trimToEmpty(protection.getLastError())));
    }

    private HostVO resolveExecutionHost(UserVmVO userVm) {
        Long hostId = getExecutionHostId(userVm);
        return hostId != null ? hostDao.findById(hostId) : null;
    }

    private int incrementCloudManagedFailoverFailureCount(Long virtualMachineId, String reason) {
        Integer current = parseIntegerDetail(getDetailValue(virtualMachineId, DETAIL_AUTO_FAILOVER_FAILURE_COUNT));
        int next = current != null ? current + 1 : 1;
        putVmDetail(virtualMachineId, DETAIL_AUTO_FAILOVER_FAILURE_COUNT, String.valueOf(next));
        putVmDetail(virtualMachineId, DETAIL_AUTO_FAILOVER_UPDATED, Instant.now().toString());
        putVmDetail(virtualMachineId, DETAIL_AUTO_FAILOVER_REASON, StringUtils.defaultIfBlank(reason, "unknown"));
        return next;
    }

    private void clearCloudManagedFailoverCandidate(Long virtualMachineId) {
        removeVmDetail(virtualMachineId, DETAIL_AUTO_FAILOVER_FAILURE_COUNT);
        removeVmDetail(virtualMachineId, DETAIL_AUTO_FAILOVER_UPDATED);
        removeVmDetail(virtualMachineId, DETAIL_AUTO_FAILOVER_REASON);
    }

    private void markCloudManagedFailoverSuspect(UserVmVO primaryVm, FtctlProtectionVO protection, String reason,
                                                 int failureCount, int requiredCount) {
        updateCloudManagedFailoverState(primaryVm, protection,
                "failover_suspect",
                StringUtils.defaultIfBlank(protection.getTransportState(), "mirroring"),
                "primary",
                StringUtils.defaultIfBlank(protection.getFencingState(), "clear"),
                LAST_ERROR_CLOUD_MANAGED_FAILOVER_SUSPECT,
                null,
                reason);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Cloud-managed FTCTL failover candidate observed for VM %s (%s/%s): %s",
                        primaryVm.getUuid(), failureCount, requiredCount, reason));
    }

    private void handleConfirmedCloudManagedFailover(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                     CloudManagedFailoverSignal signal, FtctlStatusAnswer statusAnswer) {
        String mode = StringUtils.trimToEmpty(protection.getMode()).toLowerCase(Locale.ROOT);
        if (isRemoteMoldDrProtection(primaryVm, protection)) {
            markCloudManagedFailoverManualRequired(primaryVm, protection,
                    "remote_mold_automatic_orchestration_requires_target_site_controller", signal.reason);
            return;
        }
        if ("ha".equals(mode)) {
            markCloudManagedFailoverManualRequired(primaryVm, protection,
                    "ha_cloud_managed_automatic_cutover_requires_cloud_ha_controller_integration", signal.reason);
            return;
        }
        if (!"dr".equals(mode)) {
            markCloudManagedFailoverManualRequired(primaryVm, protection, "unsupported_mode", signal.reason);
            return;
        }
        if (!FENCING_POLICY_IPMI.equalsIgnoreCase(StringUtils.trimToEmpty(protection.getFencingPolicy()))) {
            markCloudManagedFailoverManualRequired(primaryVm, protection, "automatic_fencing_requires_ipmi_policy", signal.reason);
            return;
        }
        CloudManagedFencingDecision decision = decideCloudManagedIpmiFencing(primaryVm);
        if (!decision.fenced) {
            markCloudManagedFailoverManualRequired(primaryVm, protection, "automatic_fencing_not_confirmed",
                    decision.result, decision.reason);
            return;
        }
        if (!FtctlCloudManagedFailoverStartEnabled.value()) {
            markCloudManagedFailoverManualRequired(primaryVm, protection, "automatic_start_disabled", decision.result, decision.reason);
            return;
        }
        if (statusAnswer == null) {
            markCloudManagedFailoverManualRequired(primaryVm, protection, "primary_host_agent_unavailable_for_qemu_cutover",
                    decision.result, decision.reason);
            return;
        }
        executeCloudManagedLocalMoldDrFailover(primaryVm, protection, decision);
    }

    private CloudManagedFencingDecision decideCloudManagedIpmiFencing(UserVmVO primaryVm) {
        Long hostId = getExecutionHostId(primaryVm);
        HostVO host = hostId != null ? hostDao.findById(hostId) : null;
        OutOfBandManagement oobm = hostId != null ? outOfBandManagementDao.findByHost(hostId) : null;
        if (!isUsableIpmiOobm(oobm)) {
            return new CloudManagedFencingDecision(true, FENCING_RESULT_IPMI_UNKNOWN_ASSUMED,
                    "source_host_oobm_unknown");
        }
        try {
            outOfBandManagementService.executePowerOperation(host, OutOfBandManagement.PowerOperation.OFF, null);
            return new CloudManagedFencingDecision(true, FENCING_RESULT_IPMI_CONFIRMED,
                    "source_host_power_off_requested");
        } catch (RuntimeException e) {
            logger.warn(String.format("FTCTL IPMI fencing command failed for VM %s on host %s; assuming fenced for DR disaster handling",
                    primaryVm.getUuid(), hostId), e);
            return new CloudManagedFencingDecision(true, FENCING_RESULT_IPMI_FAILED_ASSUMED,
                    StringUtils.abbreviate(StringUtils.defaultIfBlank(e.getMessage(), "ipmi_power_off_failed"), 512));
        }
    }

    private boolean isUsableIpmiOobm(OutOfBandManagement oobm) {
        return oobm != null && oobm.isEnabled() &&
                OOBM_DRIVER_IPMITOOL.equalsIgnoreCase(StringUtils.trimToEmpty(oobm.getDriver())) &&
                !StringUtils.isAnyBlank(oobm.getAddress(), oobm.getUsername(), oobm.getPassword());
    }

    private void markCloudManagedFailoverManualRequired(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                        String reason, String candidateReason) {
        putVmDetail(primaryVm.getId(), DETAIL_AUTO_FAILOVER_REASON, StringUtils.defaultIfBlank(candidateReason, reason));
        markCloudManagedFailoverManualRequired(primaryVm, protection, reason,
                FENCING_RESULT_MANUAL_REQUIRED,
                reason);
    }

    private void markCloudManagedFailoverManualRequired(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                        String reason, String fencingResult, String fencingReason) {
        putVmDetail(primaryVm.getId(), DETAIL_FENCING_RESULT, fencingResult);
        putVmDetail(primaryVm.getId(), DETAIL_FENCING_REASON, StringUtils.defaultIfBlank(fencingReason, reason));
        updateCloudManagedFailoverState(primaryVm, protection,
                "failover_required",
                StringUtils.defaultIfBlank(protection.getTransportState(), "mirroring"),
                "primary",
                "required",
                LAST_ERROR_CLOUD_MANAGED_FAILOVER_MANUAL_REQUIRED,
                fencingResult,
                StringUtils.defaultIfBlank(fencingReason, reason));
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_FAILOVER,
                String.format("Cloud-managed FTCTL failover for VM %s requires operator action: %s",
                        primaryVm.getUuid(), reason));
    }

    private void executeCloudManagedLocalMoldDrFailover(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                        CloudManagedFencingDecision decision) {
        try {
            executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FAILOVER, true);
            executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FENCE_CONFIRM, false);
            executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FAILOVER_PREPARE, true);
            FtctlProtectionVO latestProtection = refreshProtection(primaryVm);
            UserVmVO secondaryVm = resolveSecondaryVmForManualFailover(primaryVm, latestProtection);
            handoffNicIdentityToSecondaryIfNeeded(primaryVm, secondaryVm, latestProtection);
            startSecondaryVmForManualFailover(primaryVm, secondaryVm);
            FtctlActionResponse response = executeFtctlAgentAction(primaryVm, FtctlActionCommand.Action.FAILOVER, true);
            putVmDetail(primaryVm.getId(), DETAIL_FENCING_RESULT, decision.result);
            putVmDetail(primaryVm.getId(), DETAIL_FENCING_REASON, decision.reason);
            clearCloudManagedFailoverCandidate(primaryVm.getId());
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_FAILOVER,
                    String.format("Executed Cloud-managed FTCTL DR automatic failover for VM %s: %s",
                            primaryVm.getUuid(), response.getOutput()));
        } catch (RuntimeException e) {
            markCloudManagedFailoverManualRequired(primaryVm, protection,
                    "automatic_failover_execution_failed", FENCING_RESULT_MANUAL_REQUIRED,
                    StringUtils.abbreviate(StringUtils.defaultIfBlank(e.getMessage(), "automatic_failover_execution_failed"), 512));
            throw e;
        }
    }

    private void updateCloudManagedFailoverState(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                 String protectionState, String transportState, String activeSide,
                                                 String fencingState, String lastError, String fencingResult,
                                                 String reason) {
        if (protectionState != null) {
            protection.setProtectionState(protectionState);
            putVmDetail(primaryVm.getId(), DETAIL_LAST_PROTECTION_STATE, protectionState);
        }
        if (transportState != null) {
            protection.setTransportState(transportState);
            putVmDetail(primaryVm.getId(), DETAIL_LAST_TRANSPORT_STATE, transportState);
        }
        if (activeSide != null) {
            protection.setActiveSide(activeSide);
            putVmDetail(primaryVm.getId(), DETAIL_LAST_ACTIVE_SIDE, activeSide);
        }
        protection.setAdminState(StringUtils.defaultIfBlank(protection.getAdminState(), "active"));
        putVmDetail(primaryVm.getId(), DETAIL_LAST_ADMIN_STATE, protection.getAdminState());
        if (fencingState != null) {
            protection.setFencingState(fencingState);
            putVmDetail(primaryVm.getId(), DETAIL_LAST_FENCING_STATE, fencingState);
        }
        protection.setLastError(lastError);
        putVmDetail(primaryVm.getId(), DETAIL_LAST_ERROR, StringUtils.defaultString(lastError));
        if (StringUtils.isNotBlank(fencingResult)) {
            putVmDetail(primaryVm.getId(), DETAIL_FENCING_RESULT, fencingResult);
        }
        if (StringUtils.isNotBlank(reason)) {
            putVmDetail(primaryVm.getId(), DETAIL_FENCING_REASON, reason);
        }
        protection.markUpdated();
        ftctlProtectionDao.update(protection.getId(), protection);
    }

    @Override
    public FtctlActionResponse confirmFtctlFence(Long virtualMachineId) throws CloudRuntimeException {
        return confirmFtctlFence(virtualMachineId, null, null, null);
    }

    @Override
    public FtctlActionResponse confirmFtctlFence(Long virtualMachineId, String remoteMoldApiUrl,
                                                 String remoteMoldApiKey, String remoteMoldSecretKey) throws CloudRuntimeException {
        UserVmVO primaryVm = validateVirtualMachineExists(virtualMachineId);
        validatePrimaryProtectionTarget(primaryVm);
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (protection == null) {
            throw new CloudRuntimeException(String.format("Unable to find active FTCTL protection for VM %s", primaryVm.getUuid()));
        }
        validatePrimaryVmStoppedForManualFence(primaryVm);
        if (!isCloudManagedFtRuntime(protection)) {
            return confirmManualFence(primaryVm, protection, null, remoteMoldApiUrl, remoteMoldApiKey, remoteMoldSecretKey);
        }

        JsonObject expectedFence = fenceIdentity(primaryVm, protection);
        GlobalLock lock = automaticFenceLock(primaryVm.getId());
        try {
            if (!lock.lock(1)) {
                return reconcileFenceConfirmation(primaryVm, expectedFence, false);
            }
            try {
                FtctlActionResponse automatic = reconcileFenceConfirmation(primaryVm, expectedFence, true);
                if (automatic != null) {
                    return automatic;
                }
                try {
                    return confirmManualFence(primaryVm, protection, expectedFence, remoteMoldApiUrl, remoteMoldApiKey, remoteMoldSecretKey);
                } catch (CloudRuntimeException e) {
                    FtctlActionResponse reconciled = reconcileFenceConfirmation(primaryVm, expectedFence, true);
                    if (reconciled != null) {
                        return reconciled;
                    }
                    throw e;
                }
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    private FtctlActionResponse confirmManualFence(UserVmVO primaryVm, FtctlProtectionVO protection, JsonObject expectedFence,
            String remoteMoldApiUrl, String remoteMoldApiKey, String remoteMoldSecretKey) {
        if (isManualFailoverTerminalSuccess(protection)) {
            return buildActionResponseFromProtection(primaryVm, FtctlActionCommand.Action.FENCE_CONFIRM, protection,
                    "manual failover already completed");
        }
        RemoteMoldCredentials remoteMoldCredentials = resolveRemoteMoldCredentialsForManualFailover(primaryVm, protection,
                remoteMoldApiUrl, remoteMoldApiKey, remoteMoldSecretKey);

        try {
            executeFtctlAction(primaryVm.getId(), FtctlActionCommand.Action.FENCE_CONFIRM, false);
        } catch (FtctlActionLockedException e) {
            FtctlProtectionVO finalProtection = refreshProtection(primaryVm);
            if (!isManualFailoverTerminalSuccess(finalProtection)) {
                throw e;
            }
            logger.info(String.format("FTCTL manual fence confirmation for VM %s reached terminal failed-over state before confirm response returned; returning final persisted state",
                    primaryVm.getUuid()));
            return buildActionResponseFromProtection(primaryVm, FtctlActionCommand.Action.FENCE_CONFIRM, finalProtection,
                    "manual failover already completed after fence confirm lock retry exhaustion");
        }
        FtctlActionResponse automatic = recheckManagedFence(primaryVm, expectedFence);
        if (automatic != null) {
            return automatic;
        }
        executeFtctlAction(primaryVm.getId(), FtctlActionCommand.Action.FAILOVER_PREPARE, true);
        automatic = recheckManagedFence(primaryVm, expectedFence);
        if (automatic != null) {
            return automatic;
        }
        protection = validateManualFailoverTransportReadyOrMarker(primaryVm);
        if (remoteMoldCredentials != null) {
            startRemoteMoldSecondaryVmForManualFailover(primaryVm, remoteMoldCredentials);
        } else {
            UserVmVO secondaryVm = resolveSecondaryVmForManualFailover(primaryVm, protection);
            handoffNicIdentityToSecondaryIfNeeded(primaryVm, secondaryVm, protection);
            automatic = recheckManagedFence(primaryVm, expectedFence);
            if (automatic != null) {
                return automatic;
            }
            startSecondaryVmForManualFailover(primaryVm, secondaryVm);
        }
        automatic = recheckManagedFence(primaryVm, expectedFence);
        if (automatic != null) {
            return automatic;
        }
        FtctlActionResponse response;
        try {
            response = executeFtctlAction(primaryVm.getId(), FtctlActionCommand.Action.FAILOVER, true);
        } catch (FtctlActionLockedException e) {
            FtctlProtectionVO finalProtection = refreshProtection(primaryVm);
            if (!isManualFailoverTerminalSuccess(finalProtection)) {
                throw e;
            }
            logger.info(String.format("FTCTL manual fence confirmation for VM %s reached terminal failed-over state after a lock race; returning final persisted state",
                    primaryVm.getUuid()));
            response = buildActionResponseFromProtection(primaryVm, FtctlActionCommand.Action.FAILOVER, finalProtection,
                    "manual failover already completed after ftctl lock retry exhaustion");
        }
        response.setAction(FtctlActionCommand.Action.FENCE_CONFIRM.name());
        return response;
    }

    private GlobalLock automaticFenceLock(Long vmId) {
        return GlobalLock.getInternLock("ftctl.vm.fence." + vmId);
    }

    private String automaticFenceOperationId(FtctlProtectionVO protection, String generation) {
        return UUID.nameUUIDFromBytes(("ft:" + protection.getId() + ":" + generation).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private Long registeredFtSourceHostId(UserVmVO primary) {
        String registeredHost = getDetailValue(primary.getId(), DETAIL_LIFECYCLE_GUARD_PRIMARY_HOST_ID);
        return StringUtils.isNumeric(registeredHost) ? Long.valueOf(registeredHost) : getExecutionHostId(primary);
    }

    private JsonObject fenceIdentity(UserVmVO primary, FtctlProtectionVO protection) {
        JsonObject identity = new JsonObject();
        identity.addProperty("protection", protection.getId());
        identity.addProperty("generation", getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION));
        identity.addProperty("primary", primary.getUuid());
        identity.addProperty("source", registeredFtSourceHostId(primary));
        identity.addProperty("secondary", protection.getSecondaryVmId());
        identity.addProperty("target", protection.getPeerHostId());
        return identity;
    }

    private JsonObject readFenceOperation(Long vmId) {
        String stored = getDetailValue(vmId, DETAIL_FT_FENCE_OPERATION);
        JsonObject operation = parseJsonObject(stored);
        return operation == null && StringUtils.isNotBlank(stored) ? new JsonObject() : operation;
    }

    private boolean matchesFenceOperation(UserVmVO primary, FtctlProtectionVO protection, JsonObject operation) {
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        return operation != null && isFtProtectionGeneration(primary, generation) &&
                fenceIdentity(primary, protection).equals(operation.get("identity")) &&
                automaticFenceOperationId(protection, generation).equals(getJsonString(operation, "operation"));
    }

    private boolean hasUnfinishedAutomaticFence(UserVmVO primary, FtctlProtectionVO protection) {
        JsonObject operation = readFenceOperation(primary.getId());
        return matchesFenceOperation(primary, protection, operation) &&
                Set.of(AUTO_FENCE_IN_PROGRESS, FENCE_ATTENTION_REQUIRED).contains(StringUtils.trimToEmpty(getJsonString(operation, "outcome")));
    }

    private boolean matchesLibvirtFence(UserVmVO primary, HostVO source, String generation, JsonObject fence) {
        return "vm_stopped_fenced".equals(getJsonString(fence, "state")) &&
                "libvirt_hook".equals(getJsonString(fence, "method")) &&
                source.getUuid().equals(getJsonString(fence, "source_host_uuid")) &&
                primary.getUuid().equals(getJsonString(fence, "source_vm_uuid")) &&
                generation.equals(getJsonString(fence, "generation")) &&
                StringUtils.isNotBlank(getJsonString(fence, "fence_id"));
    }

    private JsonObject storeFenceOperation(UserVmVO primary, FtctlProtectionVO protection, JsonObject witness,
            String outcome, String reason) {
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        JsonObject operation = new JsonObject();
        operation.add("identity", fenceIdentity(primary, protection));
        operation.addProperty("operation", automaticFenceOperationId(protection, generation));
        operation.addProperty("witness", getJsonString(witness, "fence_id"));
        operation.addProperty("fence", getJsonString(witness, "state"));
        setFenceOutcome(primary.getId(), operation, outcome, reason);
        return operation;
    }

    private void setFenceOutcome(Long vmId, JsonObject operation, String outcome, String reason) {
        operation.addProperty("outcome", outcome);
        operation.addProperty("reason", reason);
        VMInstanceDetailVO stored = vmInstanceDetailsDao.findDetail(vmId, DETAIL_FT_FENCE_OPERATION);
        if (stored == null) {
            vmInstanceDetailsDao.addDetail(vmId, DETAIL_FT_FENCE_OPERATION, operation.toString(), false);
        } else {
            stored.setValue(operation.toString());
            if (!vmInstanceDetailsDao.update(stored.getId(), stored)) {
                throw new CloudRuntimeException("Unable to save the FT fence operation for VM " + vmId);
            }
        }
    }

    private boolean hasVerifiedAutomaticPromotion(UserVmVO primary, FtctlProtectionVO protection, JsonObject operation) {
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        String expectedFence = "vm_stopped_fenced".equals(getJsonString(operation, "fence")) ? "vm-fenced" : "ipmi-fenced";
        return matchesFenceOperation(primary, protection, operation) &&
                generation.equals(getDetailValue(primary.getId(), DETAIL_FT_PROMOTED_GENERATION)) &&
                "failed_over".equals(protection.getProtectionState()) && "colo_failover".equals(protection.getTransportState()) &&
                "secondary".equals(protection.getActiveSide()) && "active".equals(protection.getAdminState()) &&
                expectedFence.equals(protection.getFencingState()) && StringUtils.isBlank(protection.getLastError());
    }

    private FtctlActionResponse fenceConfirmationResult(UserVmVO primary, FtctlProtectionVO protection, JsonObject operation,
            String outcome, String reason) {
        FtctlActionResponse response = buildActionResponseFromProtection(primary, FtctlActionCommand.Action.FENCE_CONFIRM, protection, null);
        response.setFenceOutcome(outcome);
        response.setFenceGeneration(getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION));
        response.setFenceOperationId(getJsonString(operation, "operation"));
        response.setFenceReason(reason);
        if (!AUTO_FENCE_COMPLETED.equals(outcome)) {
            response.setResult(AUTO_FENCE_IN_PROGRESS.equals(outcome) ? "pending" : "blocked");
            response.setExitCode(null);
        }
        publishFtctlEvent(primary, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("FT fence confirmation: %s (generation=%s, operation=%s, reason=%s)", outcome,
                        getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION), getJsonString(operation, "operation"), reason));
        return response;
    }

    private FtctlActionResponse recheckManagedFence(UserVmVO primary, JsonObject expectedFence) {
        return expectedFence != null ? reconcileFenceConfirmation(primary, expectedFence, true) : null;
    }

    private FtctlActionResponse reconcileFenceConfirmation(UserVmVO primary, JsonObject expectedFence, boolean ownsLock) {
        FtctlProtectionVO current = refreshProtection(primary);
        String generation = getDetailValue(primary.getId(), DETAIL_FT_PROTECTED_GENERATION);
        if (!isFtProtectionGeneration(primary, generation) || !expectedFence.equals(fenceIdentity(primary, current))) {
            return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_fence_identity_conflict");
        }
        if (isManualFailoverTerminalSuccess(current)) {
            return buildActionResponseFromProtection(primary, FtctlActionCommand.Action.FENCE_CONFIRM, current,
                    "manual failover already completed");
        }
        JsonObject operation = readFenceOperation(primary.getId());
        if (operation != null) {
            if (!matchesFenceOperation(primary, current, operation)) {
                return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_fence_identity_conflict");
            }
            if (hasVerifiedAutomaticPromotion(primary, current, operation)) {
                return fenceConfirmationResult(primary, current, operation, AUTO_FENCE_COMPLETED, null);
            }
            String outcome = getJsonString(operation, "outcome");
            if (AUTO_FENCE_IN_PROGRESS.equals(outcome) && "primary".equals(current.getActiveSide())) {
                return fenceConfirmationResult(primary, current, operation, AUTO_FENCE_IN_PROGRESS, null);
            }
            return fenceConfirmationResult(primary, current, operation, FENCE_ATTENTION_REQUIRED,
                    StringUtils.defaultIfBlank(getJsonString(operation, "reason"), FT_FENCE_UNCONFIRMED));
        }
        if (!ownsLock || !"primary".equals(current.getActiveSide()) || !"active".equals(current.getAdminState())) {
            return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, FT_FENCE_UNCONFIRMED);
        }

        Long sourceHostId = registeredFtSourceHostId(primary);
        HostVO source = sourceHostId == null ? null : hostDao.findById(sourceHostId);
        if (source == null || current.getSecondaryVmId() == null || current.getPeerHostId() == null) {
            return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_fence_identity_conflict");
        }
        try {
            JsonObject observation = requestFtSourceIncident(primary, source, generation, FtctlActionCommand.Action.INCIDENT_OBSERVE);
            if (!generation.equals(getJsonString(observation, "generation")) ||
                    !expectedFence.equals(fenceIdentity(primary, refreshProtection(primary)))) {
                return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_fence_identity_conflict");
            }
            String fault = getJsonString(observation, "fault");
            if ("expected_stop".equals(fault)) {
                // The FTCTL host still validates and owns the manual fence.
                return null;
            }
            JsonObject witness = observation.has("fence") && observation.get("fence").isJsonObject()
                    ? observation.getAsJsonObject("fence") : null;
            if (!"qemu_crashed".equals(fault) || !matchesLibvirtFence(primary, source, generation, witness)) {
                return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_source_fence_unconfirmed");
            }
            UserVmVO peer = userVmDao.findById(current.getSecondaryVmId());
            HostVO target = hostDao.findById(current.getPeerHostId());
            if (peer == null || peer.getRemoved() != null || target == null || target.getStatus() != Status.Up ||
                    Objects.equals(source.getId(), target.getId()) || !Objects.equals(getExecutionHostId(peer), target.getId())) {
                return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_promotion_target_unavailable");
            }
            operation = storeFenceOperation(primary, current, witness, AUTO_FENCE_IN_PROGRESS, null);
            return fenceConfirmationResult(primary, current, operation, AUTO_FENCE_IN_PROGRESS, null);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            return fenceConfirmationResult(primary, current, null, FENCE_ATTENTION_REQUIRED, "xcolo_source_fence_unavailable");
        }
    }

    private RemoteMoldCredentials resolveRemoteMoldCredentialsForManualFailover(UserVmVO primaryVm, FtctlProtectionVO protection,
                                                                                String remoteMoldApiUrl, String remoteMoldApiKey,
                                                                                String remoteMoldSecretKey) {
        if (!isRemoteMoldDrProtection(primaryVm, protection)) {
            return null;
        }
        String resolvedApiUrl = StringUtils.defaultIfBlank(StringUtils.trimToNull(remoteMoldApiUrl),
                getDetailValue(primaryVm.getId(), DETAIL_REMOTE_MOLD_API_URL));
        String resolvedApiKey = StringUtils.trimToNull(remoteMoldApiKey);
        String resolvedSecretKey = StringUtils.trimToNull(remoteMoldSecretKey);
        if (StringUtils.isAnyBlank(resolvedApiUrl, resolvedApiKey, resolvedSecretKey)) {
            throw new CloudRuntimeException(String.format(
                    "FTCTL DR remote Mold fence confirmation for VM %s requires remote Mold API URL, API key, and secret key",
                    primaryVm.getUuid()));
        }
        return new RemoteMoldCredentials(resolvedApiUrl, resolvedApiKey, resolvedSecretKey);
    }

    private boolean isRemoteMoldDrProtection(UserVmVO primaryVm, FtctlProtectionVO protection) {
        if (primaryVm == null || protection == null) {
            return false;
        }
        String mode = StringUtils.defaultIfBlank(protection.getMode(), getDetailValue(primaryVm.getId(), DETAIL_MODE));
        return "dr".equalsIgnoreCase(StringUtils.trimToEmpty(mode)) &&
                DR_PEER_SITE_TYPE_REMOTE_MOLD.equalsIgnoreCase(getDetailValue(primaryVm.getId(), DETAIL_DR_PEER_SITE_TYPE));
    }

    private void handoffNicIdentityToSecondaryIfNeeded(UserVmVO primaryVm, UserVmVO secondaryVm, FtctlProtectionVO protection) {
        if (!isCloudManagedProvisioning(protection)) {
            return;
        }
        if (secondaryVm.getState() == VirtualMachine.State.Running) {
            logger.info(String.format("Skipping FTCTL NIC identity handoff for primary VM %s because secondary VM %s is already running",
                    primaryVm.getUuid(), secondaryVm.getUuid()));
            return;
        }
        handoffNicIdentityToSecondary(primaryVm, secondaryVm, protection);
    }

    private boolean isManualFailoverTerminalSuccess(FtctlProtectionVO protection) {
        return protection != null &&
                "failed_over".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getProtectionState())) &&
                "failed_over".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getTransportState())) &&
                "secondary".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getActiveSide())) &&
                "active".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getAdminState())) &&
                "manual-fenced".equalsIgnoreCase(StringUtils.trimToEmpty(protection.getFencingState())) &&
                StringUtils.isBlank(protection.getLastError());
    }

    private FtctlActionResponse buildActionResponseFromProtection(UserVmVO userVm, FtctlActionCommand.Action action,
                                                                  FtctlProtectionVO protection, String output) {
        FtctlActionResponse response = new FtctlActionResponse();
        response.setObjectName("ftctlaction");
        response.setVirtualMachineId(userVm.getId());
        response.setVmName(userVm.getInstanceName());
        response.setAction(action.name());
        response.setResult("ok");
        response.setExitCode(0);
        response.setOutput(output);
        response.setMode(protection.getMode());
        response.setProtectionState(protection.getProtectionState());
        response.setTransportState(protection.getTransportState());
        response.setActiveSide(protection.getActiveSide());
        response.setAdminState(protection.getAdminState());
        response.setFencingState(protection.getFencingState());
        response.setLastError(protection.getLastError());
        return response;
    }

    private FtctlProtectionVO validateManualFailoverTransportReady(UserVmVO primaryVm) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (protection == null) {
            throw new CloudRuntimeException(String.format("Unable to find active FTCTL protection for VM %s", primaryVm.getUuid()));
        }
        if (!requiresManualFailoverTransportReady(protection)) {
            return protection;
        }
        String transportState = StringUtils.trimToEmpty(protection.getTransportState()).toLowerCase(Locale.ROOT);
        if (!"mirroring".equals(transportState) && !"failed_over".equals(transportState)) {
            throw new CloudRuntimeException(String.format(
                    "FTCTL manual fence confirmation requires transport state mirroring or failed_over before starting secondary VM for primary VM %s, current state is %s",
                    primaryVm.getUuid(), StringUtils.defaultIfBlank(protection.getTransportState(), "unknown")));
        }
        return protection;
    }

    private FtctlProtectionVO validateManualFailoverTransportReadyOrMarker(UserVmVO primaryVm) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (protection == null) {
            throw new CloudRuntimeException(String.format("Unable to find active FTCTL protection for VM %s", primaryVm.getUuid()));
        }
        if (hasFailoverReadyMarker(primaryVm, protection)) {
            logger.info(String.format("FTCTL manual fence confirmation for VM %s is continuing with cached failover-ready marker after primary stop",
                    primaryVm.getUuid()));
            return protection;
        }
        return validateManualFailoverTransportReady(primaryVm);
    }

    private boolean requiresManualFailoverTransportReady(FtctlProtectionVO protection) {
        String mode = StringUtils.trimToEmpty(protection.getMode()).toLowerCase(Locale.ROOT);
        String backendMode = StringUtils.trimToEmpty(protection.getBackendMode()).toLowerCase(Locale.ROOT);
        return ("ha".equals(mode) || "dr".equals(mode)) && ("shared-blockcopy".equals(backendMode) || "remote-nbd".equals(backendMode));
    }

    private boolean hasFailoverReadyMarker(UserVmVO primaryVm, FtctlProtectionVO protection) {
        if (!requiresManualFailoverTransportReady(protection)) {
            return true;
        }
        return "true".equalsIgnoreCase(StringUtils.trimToEmpty(getDetailValue(primaryVm.getId(), DETAIL_FAILOVER_READY)));
    }

    private void updateFailoverReadyMarker(UserVmVO userVm, FtctlActionCommand.Action action, FtctlStatusAnswer statusAnswer) {
        if (userVm == null || action == null || statusAnswer == null) {
            return;
        }
        if (action == FtctlActionCommand.Action.FAILOVER && isManualFailoverReadyStatus(statusAnswer)) {
            Long virtualMachineId = userVm.getId();
            putVmDetail(virtualMachineId, DETAIL_FAILOVER_READY, String.valueOf(true));
            putVmDetail(virtualMachineId, DETAIL_FAILOVER_READY_UPDATED, String.valueOf(System.currentTimeMillis()));
            publishFtctlEvent(userVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Recorded FTCTL failover-ready marker for VM %s before manual fencing", userVm.getUuid()));
            return;
        }
        if (action == FtctlActionCommand.Action.FAILBACK || isManualFailoverTerminalStatus(statusAnswer)) {
            clearFailoverReadyMarker(userVm.getId());
        }
    }

    private boolean isManualFailoverReadyStatus(FtctlStatusAnswer statusAnswer) {
        String mode = statusAnswer != null ? StringUtils.trimToEmpty(statusAnswer.getMode()) : "";
        return statusAnswer != null &&
                ("ha".equalsIgnoreCase(mode) || "dr".equalsIgnoreCase(mode)) &&
                "failing_over".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getProtectionState())) &&
                "mirroring".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getTransportState())) &&
                "primary".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getActiveSide())) &&
                "required".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getFencingState())) &&
                "manual_fencing_required".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getLastError()));
    }

    private boolean isManualFailoverTerminalStatus(FtctlStatusAnswer statusAnswer) {
        return statusAnswer != null &&
                "failed_over".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getProtectionState())) &&
                "failed_over".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getTransportState())) &&
                "secondary".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getActiveSide())) &&
                "manual-fenced".equalsIgnoreCase(StringUtils.trimToEmpty(statusAnswer.getFencingState())) &&
                StringUtils.isBlank(statusAnswer.getLastError());
    }

    private void clearFailoverReadyMarker(Long virtualMachineId) {
        removeVmDetail(virtualMachineId, DETAIL_FAILOVER_READY);
        removeVmDetail(virtualMachineId, DETAIL_FAILOVER_READY_UPDATED);
        purgeLegacyProgressDetails(virtualMachineId);
    }

    private void validatePrimaryVmStoppedForManualFence(UserVmVO primaryVm) {
        VirtualMachine.State state = primaryVm.getState();
        if (state != VirtualMachine.State.Stopped) {
            throw new CloudRuntimeException(String.format("FTCTL manual fence confirmation requires primary VM %s to be Stopped, current state is %s",
                    primaryVm.getUuid(), state));
        }
    }

    private UserVmVO resolveSecondaryVmForManualFailover(UserVmVO primaryVm, FtctlProtectionVO protection) {
        Long secondaryVmId = protection.getSecondaryVmId();
        if (secondaryVmId == null) {
            throw new CloudRuntimeException(String.format("FTCTL protection for VM %s does not have a secondary VM", primaryVm.getUuid()));
        }
        UserVmVO secondaryVm = userVmDao.findById(secondaryVmId);
        if (secondaryVm == null) {
            throw new CloudRuntimeException(String.format("Unable to find FTCTL secondary VM %s for primary VM %s", secondaryVmId, primaryVm.getUuid()));
        }
        return secondaryVm;
    }

    private void startSecondaryVmForManualFailover(UserVmVO primaryVm, UserVmVO secondaryVm) {
        if (secondaryVm.getState() == VirtualMachine.State.Running) {
            logger.info(String.format("FTCTL secondary VM %s is already running for primary VM %s", secondaryVm.getUuid(), primaryVm.getUuid()));
            return;
        }
        Long peerHostId = resolvePeerHostId(primaryVm.getId());
        try {
            userVmManager.startVirtualMachine(secondaryVm.getId(), peerHostId, new HashMap<VirtualMachineProfile.Param, Object>(), null);
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Started FTCTL secondary VM %s for primary VM %s after manual fence confirmation",
                            secondaryVm.getUuid(), primaryVm.getUuid()));
        } catch (ConcurrentOperationException | ResourceUnavailableException | InsufficientCapacityException | ResourceAllocationException e) {
            repairSecondaryVmStateAfterFailedStart(primaryVm, secondaryVm);
            throw new CloudRuntimeException(String.format("Unable to start FTCTL secondary VM %s for primary VM %s",
                    secondaryVm.getUuid(), primaryVm.getUuid()), e);
        }
    }

    private void startRemoteMoldSecondaryVmForManualFailover(UserVmVO primaryVm, RemoteMoldCredentials credentials) {
        String remoteVmUuid = StringUtils.trimToNull(getDetailValue(primaryVm.getId(), DETAIL_REMOTE_REPLICA_VM_ID));
        if (StringUtils.isBlank(remoteVmUuid)) {
            throw new CloudRuntimeException(String.format("FTCTL DR remote Mold protection for VM %s does not have a remote replica VM UUID",
                    primaryVm.getUuid()));
        }
        String remoteHostUuid = StringUtils.trimToNull(getDetailValue(primaryVm.getId(), DETAIL_REMOTE_PEER_HOST_ID));
        JsonObject remoteVm = fetchRemoteMoldVirtualMachine(credentials, remoteVmUuid);
        if (remoteVm != null) {
            persistRemoteMoldReplicaVmSnapshot(primaryVm, remoteVm);
            if ("running".equalsIgnoreCase(StringUtils.trimToEmpty(getJsonString(remoteVm, "state")))) {
                logger.info(String.format("FTCTL DR remote Mold replica VM %s is already running for primary VM %s",
                        remoteVmUuid, primaryVm.getUuid()));
                return;
            }
        }

        Map<String, String> params = new HashMap<>();
        params.put("id", remoteVmUuid);
        putIfNotBlank(params, "hostid", remoteHostUuid);
        JsonObject startResponse = callRemoteMoldApi(credentials.apiUrl, credentials.apiKey, credentials.secretKey,
                "startVirtualMachine", params);
        JsonObject startedVm = extractRemoteMoldVmFromResponse(startResponse, "startvirtualmachineresponse");
        if (startedVm == null) {
            String jobId = getRemoteMoldResponseString(startResponse, "startvirtualmachineresponse", "jobid");
            if (StringUtils.isBlank(jobId)) {
                throw new CloudRuntimeException(String.format("Remote Mold startVirtualMachine for FTCTL replica VM %s did not return a job ID",
                        remoteVmUuid));
            }
            startedVm = waitForRemoteMoldVmStartJob(credentials, jobId, remoteVmUuid);
        }
        if (startedVm == null) {
            startedVm = fetchRemoteMoldVirtualMachine(credentials, remoteVmUuid);
        }
        persistRemoteMoldReplicaVmSnapshot(primaryVm, startedVm);
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Started remote Mold FTCTL replica VM %s for primary VM %s after manual fence confirmation",
                        remoteVmUuid, primaryVm.getUuid()));
    }

    private JsonObject fetchRemoteMoldVirtualMachine(RemoteMoldCredentials credentials, String remoteVmUuid) {
        if (StringUtils.isBlank(remoteVmUuid)) {
            return null;
        }
        Map<String, String> params = new HashMap<>();
        params.put("id", remoteVmUuid);
        params.put("listall", "true");
        JsonObject json = callRemoteMoldApi(credentials.apiUrl, credentials.apiKey, credentials.secretKey,
                "listVirtualMachines", params);
        JsonArray vms = getResponseArray(json, "listvirtualmachinesresponse", "virtualmachine");
        if (vms == null || vms.size() == 0 || !vms.get(0).isJsonObject()) {
            return null;
        }
        return vms.get(0).getAsJsonObject();
    }

    private JsonObject waitForRemoteMoldVmStartJob(RemoteMoldCredentials credentials, String jobId, String remoteVmUuid) {
        return waitForRemoteMoldVmJob(credentials, jobId, remoteVmUuid, "startVirtualMachine");
    }

    private JsonObject waitForRemoteMoldVmJob(RemoteMoldCredentials credentials, String jobId, String remoteVmUuid, String actionName) {
        long deadline = System.currentTimeMillis() + REMOTE_MOLD_VM_START_TIMEOUT_MILLIS;
        while (System.currentTimeMillis() <= deadline) {
            Map<String, String> params = new HashMap<>();
            params.put("jobid", jobId);
            JsonObject json = callRemoteMoldApi(credentials.apiUrl, credentials.apiKey, credentials.secretKey,
                    "queryAsyncJobResult", params);
            JsonObject response = getResponseObject(json, "queryasyncjobresultresponse");
            Integer jobStatus = getJsonInteger(response, "jobstatus");
            if (jobStatus != null && jobStatus == 1) {
                JsonObject jobResult = getJsonObject(response, "jobresult");
                JsonObject vm = getJsonObject(jobResult, "virtualmachine");
                return vm != null ? vm : fetchRemoteMoldVirtualMachine(credentials, remoteVmUuid);
            }
            if (jobStatus != null && jobStatus == 2) {
                JsonObject jobResult = getJsonObject(response, "jobresult");
                String errorText = StringUtils.defaultIfBlank(getJsonString(jobResult, "errortext"),
                        StringUtils.defaultIfBlank(getJsonString(response, "jobresultcode"), "remote Mold VM action failed"));
                throw new CloudRuntimeException(String.format("Remote Mold %s failed for FTCTL replica VM %s: %s",
                        actionName, remoteVmUuid, errorText));
            }
            sleepRemoteMoldPollInterval(jobId, remoteVmUuid);
        }
        throw new CloudRuntimeException(String.format("Timed out waiting for remote Mold %s job %s for FTCTL replica VM %s",
                actionName, jobId, remoteVmUuid));
    }

    private void sleepRemoteMoldPollInterval(String jobId, String remoteVmUuid) {
        try {
            Thread.sleep(REMOTE_MOLD_VM_START_POLL_INTERVAL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloudRuntimeException(String.format("Interrupted while waiting for remote Mold startVirtualMachine job %s for FTCTL replica VM %s",
                    jobId, remoteVmUuid), e);
        }
    }

    private JsonObject extractRemoteMoldVmFromResponse(JsonObject json, String responseKey) {
        JsonObject response = getResponseObject(json, responseKey);
        return getJsonObject(response, "virtualmachine");
    }

    private String getRemoteMoldResponseString(JsonObject json, String responseKey, String key) {
        return getJsonString(getResponseObject(json, responseKey), key);
    }

    private void persistRemoteMoldReplicaVmSnapshot(UserVmVO primaryVm, JsonObject remoteVm) {
        if (primaryVm == null || remoteVm == null) {
            return;
        }
        Long sourceVmId = primaryVm.getId();
        putVmDetailIfNotBlank(sourceVmId, DETAIL_REMOTE_REPLICA_VM_ID, getJsonString(remoteVm, "id"));
        putVmDetailIfNotBlank(sourceVmId, DETAIL_REMOTE_REPLICA_VM_NAME,
                StringUtils.defaultIfBlank(getJsonString(remoteVm, "displayname"), getJsonString(remoteVm, "name")));
        putVmDetailIfNotBlank(sourceVmId, DETAIL_REMOTE_REPLICA_VM_INSTANCE_NAME,
                StringUtils.defaultIfBlank(getJsonString(remoteVm, "instancename"), getJsonString(remoteVm, "name")));
        putVmDetailIfNotBlank(sourceVmId, DETAIL_REMOTE_REPLICA_VM_STATE, getJsonString(remoteVm, "state"));
        putVmDetailIfNotBlank(sourceVmId, DETAIL_REMOTE_REPLICA_VM_HOST_ID, getJsonString(remoteVm, "hostid"));
        putVmDetailIfNotBlank(sourceVmId, DETAIL_REMOTE_REPLICA_VM_HOST_NAME, getJsonString(remoteVm, "hostname"));
        putVmDetail(sourceVmId, DETAIL_REMOTE_REPLICA_VM_STATE_UPDATED, Instant.now().toString());
    }

    private void repairSecondaryVmStateAfterFailedStart(UserVmVO primaryVm, UserVmVO secondaryVm) {
        if (secondaryVm == null) {
            return;
        }
        UserVmVO refreshedSecondaryVm = userVmDao.findById(secondaryVm.getId());
        if (refreshedSecondaryVm == null || refreshedSecondaryVm.getState() != VirtualMachine.State.Running) {
            return;
        }
        try {
            userVmService.stopFtctlSecondaryVm(refreshedSecondaryVm.getId());
            publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Stopped FTCTL secondary VM %s after failed Cloud-managed manual failover start reconciliation",
                            refreshedSecondaryVm.getUuid()));
        } catch (ConcurrentOperationException e) {
            logger.warn(String.format("Unable to reconcile FTCTL secondary VM %s after failed manual failover start",
                    refreshedSecondaryVm.getUuid()), e);
        }
    }

    private void handoffNicIdentityToSecondary(UserVmVO primaryVm, UserVmVO secondaryVm, FtctlProtectionVO protection) {
        if (!FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(StringUtils.trimToEmpty(protection.getProvisioningBackend()))) {
            return;
        }
        if (secondaryVm.getState() != VirtualMachine.State.Stopped) {
            failNicIdentityHandoff(primaryVm, protection, String.format("secondary VM %s must be Stopped before NIC identity handoff, current state is %s",
                    secondaryVm.getUuid(), secondaryVm.getState()));
        }

        List<NicVO> primaryNics = nicDao.listByVmIdOrderByDeviceId(primaryVm.getId());
        List<NicVO> secondaryNics = nicDao.listByVmIdOrderByDeviceId(secondaryVm.getId());
        if (primaryNics == null || primaryNics.isEmpty()) {
            failNicIdentityHandoff(primaryVm, protection, String.format("primary VM %s has no NICs to hand off", primaryVm.getUuid()));
        }
        if (secondaryNics == null || secondaryNics.isEmpty()) {
            failNicIdentityHandoff(primaryVm, protection, String.format("secondary VM %s has no NICs to receive identity", secondaryVm.getUuid()));
        }
        persistCanonicalNicIdentities(primaryVm, secondaryVm, protection, false);

        int handoffCount = 0;
        for (NicVO primaryNic : primaryNics) {
            NicVO secondaryNic = findMatchingSecondaryNic(primaryNic, secondaryNics);
            if (secondaryNic == null) {
                failNicIdentityHandoff(primaryVm, protection, String.format(
                        "secondary VM %s does not have a matching NIC for primary network %s device %s",
                        secondaryVm.getUuid(), primaryNic.getNetworkId(), primaryNic.getDeviceId()));
            }
            NicIdentity primaryIdentity = requireStoredNicIdentity(primaryVm, protection, DETAIL_NIC_IDENTITY_PRIMARY_PREFIX, primaryNic);
            NicIdentity secondaryIdentity = requireStoredNicIdentity(primaryVm, protection, DETAIL_NIC_IDENTITY_SECONDARY_PREFIX, primaryNic);
            secondaryIdentity.applyTo(primaryNic);
            primaryIdentity.applyTo(secondaryNic);
            nicDao.update(primaryNic.getId(), primaryNic);
            nicDao.update(secondaryNic.getId(), secondaryNic);
            handoffCount++;
        }

        putVmDetail(primaryVm.getId(), DETAIL_NIC_IDENTITY_STATE, "secondary-owned");
        publishFtctlEvent(primaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Handed off FTCTL NIC identity from primary VM %s to secondary VM %s for %s NIC(s)",
                        primaryVm.getUuid(), secondaryVm.getUuid(), handoffCount));
    }

    private void handoffNicIdentityToPrimary(UserVmVO primaryVm, UserVmVO secondaryVm, FtctlProtectionVO protection) {
        if (!isCloudManagedProvisioning(protection)) {
            return;
        }
        String nicIdentityState = StringUtils.trimToEmpty(getDetailValue(primaryVm.getId(), DETAIL_NIC_IDENTITY_STATE));
        if (!"secondary-owned".equalsIgnoreCase(nicIdentityState)) {
            logger.info(String.format("FTCTL NIC identity for primary VM %s is already primary-owned or unset: %s",
                    primaryVm.getUuid(), nicIdentityState));
            return;
        }

        UserVmVO currentPrimaryVm = validateVirtualMachineExists(primaryVm.getId());
        UserVmVO currentSecondaryVm = validateVirtualMachineExists(secondaryVm.getId());
        if (currentPrimaryVm.getState() != VirtualMachine.State.Stopped) {
            failNicIdentityHandoff(currentPrimaryVm, protection, String.format("primary VM %s must be Stopped before NIC identity failback, current state is %s",
                    currentPrimaryVm.getUuid(), currentPrimaryVm.getState()));
        }
        if (currentSecondaryVm.getState() != VirtualMachine.State.Stopped) {
            failNicIdentityHandoff(currentPrimaryVm, protection, String.format("secondary VM %s must be Stopped before NIC identity failback, current state is %s",
                    currentSecondaryVm.getUuid(), currentSecondaryVm.getState()));
        }

        List<NicVO> primaryNics = nicDao.listByVmIdOrderByDeviceId(currentPrimaryVm.getId());
        List<NicVO> secondaryNics = nicDao.listByVmIdOrderByDeviceId(currentSecondaryVm.getId());
        if (primaryNics == null || primaryNics.isEmpty()) {
            failNicIdentityHandoff(currentPrimaryVm, protection, String.format("primary VM %s has no NICs to restore", currentPrimaryVm.getUuid()));
        }
        if (secondaryNics == null || secondaryNics.isEmpty()) {
            failNicIdentityHandoff(currentPrimaryVm, protection, String.format("secondary VM %s has no NICs to return identity", currentSecondaryVm.getUuid()));
        }

        int handoffCount = 0;
        for (NicVO primaryNic : primaryNics) {
            NicVO secondaryNic = findMatchingSecondaryNic(primaryNic, secondaryNics);
            if (secondaryNic == null) {
                failNicIdentityHandoff(currentPrimaryVm, protection, String.format(
                        "secondary VM %s does not have a matching NIC for primary network %s device %s",
                        currentSecondaryVm.getUuid(), primaryNic.getNetworkId(), primaryNic.getDeviceId()));
            }
            NicIdentity primaryIdentity = requireStoredNicIdentity(currentPrimaryVm, protection, DETAIL_NIC_IDENTITY_PRIMARY_PREFIX, primaryNic);
            NicIdentity secondaryIdentity = requireStoredNicIdentity(currentPrimaryVm, protection, DETAIL_NIC_IDENTITY_SECONDARY_PREFIX, primaryNic);
            primaryIdentity.applyTo(primaryNic);
            secondaryIdentity.applyTo(secondaryNic);
            nicDao.update(primaryNic.getId(), primaryNic);
            nicDao.update(secondaryNic.getId(), secondaryNic);
            handoffCount++;
        }

        putVmDetail(currentPrimaryVm.getId(), DETAIL_NIC_IDENTITY_STATE, "primary-owned");
        publishFtctlEvent(currentPrimaryVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                String.format("Returned FTCTL NIC identity from secondary VM %s to primary VM %s for %s NIC(s)",
                        currentSecondaryVm.getUuid(), currentPrimaryVm.getUuid(), handoffCount));
    }

    private NicVO findMatchingSecondaryNic(NicVO primaryNic, List<NicVO> secondaryNics) {
        NicVO deviceMatch = null;
        for (NicVO secondaryNic : secondaryNics) {
            if (Objects.equals(secondaryNic.getNetworkId(), primaryNic.getNetworkId()) &&
                    Objects.equals(secondaryNic.getDeviceId(), primaryNic.getDeviceId())) {
                return secondaryNic;
            }
            if (Objects.equals(secondaryNic.getDeviceId(), primaryNic.getDeviceId())) {
                deviceMatch = secondaryNic;
            }
        }
        return deviceMatch;
    }

    private void persistCloudManagedNicIdentities(UserVmVO primaryVm) {
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVm.getId());
        if (!isCloudManagedProvisioning(protection) || protection.getSecondaryVmId() == null) {
            return;
        }
        UserVmVO secondaryVm = userVmDao.findById(protection.getSecondaryVmId());
        if (secondaryVm == null) {
            throw new CloudRuntimeException(String.format("Unable to find FTCTL secondary VM %s for primary VM %s",
                    protection.getSecondaryVmId(), primaryVm.getUuid()));
        }
        persistCanonicalNicIdentities(primaryVm, secondaryVm, protection, true);
        String nicIdentityState = StringUtils.trimToEmpty(getDetailValue(primaryVm.getId(), DETAIL_NIC_IDENTITY_STATE));
        if (StringUtils.isBlank(nicIdentityState)) {
            putVmDetail(primaryVm.getId(), DETAIL_NIC_IDENTITY_STATE, "primary-owned");
        }
    }

    private void persistCanonicalNicIdentities(UserVmVO primaryVm, UserVmVO secondaryVm, FtctlProtectionVO protection, boolean overwriteSecondary) {
        List<NicVO> primaryNics = nicDao.listByVmIdOrderByDeviceId(primaryVm.getId());
        List<NicVO> secondaryNics = nicDao.listByVmIdOrderByDeviceId(secondaryVm.getId());
        if (primaryNics == null || primaryNics.isEmpty()) {
            failNicIdentityHandoff(primaryVm, protection, String.format("primary VM %s has no NICs to persist identity", primaryVm.getUuid()));
        }
        if (secondaryNics == null || secondaryNics.isEmpty()) {
            failNicIdentityHandoff(primaryVm, protection, String.format("secondary VM %s has no NICs to persist identity", secondaryVm.getUuid()));
        }

        for (NicVO primaryNic : primaryNics) {
            NicVO secondaryNic = findMatchingSecondaryNic(primaryNic, secondaryNics);
            if (secondaryNic == null) {
                failNicIdentityHandoff(primaryVm, protection, String.format(
                        "secondary VM %s does not have a matching NIC for primary network %s device %s",
                        secondaryVm.getUuid(), primaryNic.getNetworkId(), primaryNic.getDeviceId()));
            }
            persistNicIdentityIfMissing(primaryVm.getId(), DETAIL_NIC_IDENTITY_PRIMARY_PREFIX, primaryNic, false);
            persistNicIdentityIfMissing(primaryVm.getId(), DETAIL_NIC_IDENTITY_SECONDARY_PREFIX, primaryNic, secondaryNic, overwriteSecondary);
        }
    }

    private void persistNicIdentityIfMissing(Long primaryVmId, String prefix, NicVO keyNic, boolean overwrite) {
        persistNicIdentityIfMissing(primaryVmId, prefix, keyNic, keyNic, overwrite);
    }

    private void persistNicIdentityIfMissing(Long primaryVmId, String prefix, NicVO keyNic, NicVO sourceNic, boolean overwrite) {
        String key = buildNicIdentityDetailKey(prefix, keyNic);
        if (!overwrite && StringUtils.isNotBlank(getDetailValue(primaryVmId, key))) {
            return;
        }
        putVmDetail(primaryVmId, key, new NicIdentity(sourceNic).toJson());
    }

    private NicIdentity requireStoredNicIdentity(UserVmVO primaryVm, FtctlProtectionVO protection, String prefix, NicVO keyNic) {
        String key = buildNicIdentityDetailKey(prefix, keyNic);
        String value = getDetailValue(primaryVm.getId(), key);
        if (StringUtils.isBlank(value)) {
            failNicIdentityHandoff(primaryVm, protection, String.format("missing stored NIC identity %s for network %s device %s",
                    key, keyNic.getNetworkId(), keyNic.getDeviceId()));
        }
        try {
            return NicIdentity.fromJson(value);
        } catch (RuntimeException e) {
            failNicIdentityHandoff(primaryVm, protection, String.format("invalid stored NIC identity %s for network %s device %s",
                    key, keyNic.getNetworkId(), keyNic.getDeviceId()));
            return null;
        }
    }

    private String buildNicIdentityDetailKey(String prefix, NicVO nic) {
        return String.format(Locale.ROOT, "%s%s.%s", prefix, nic.getNetworkId(), nic.getDeviceId());
    }

    private void failNicIdentityHandoff(UserVmVO primaryVm, FtctlProtectionVO protection, String reason) {
        String lastError = String.format("nic_identity_handoff_failed: %s", reason);
        protection.setLastError(lastError);
        protection.markUpdated();
        ftctlProtectionDao.update(protection.getId(), protection);
        putVmDetail(primaryVm.getId(), DETAIL_LAST_ERROR, lastError);
        throw new CloudRuntimeException(String.format("FTCTL NIC identity handoff failed for VM %s: %s", primaryVm.getUuid(), reason));
    }

    private static final class NicIdentity {
        private final String ipv4Address;
        private final String ipv4Gateway;
        private final String ipv4Netmask;
        private final String ipv6Address;
        private final String ipv6Gateway;
        private final String ipv6Cidr;
        private final String macAddress;

        private NicIdentity(NicVO nic) {
            ipv4Address = nic.getIPv4Address();
            ipv4Gateway = nic.getIPv4Gateway();
            ipv4Netmask = nic.getIPv4Netmask();
            ipv6Address = nic.getIPv6Address();
            ipv6Gateway = nic.getIPv6Gateway();
            ipv6Cidr = nic.getIPv6Cidr();
            macAddress = nic.getMacAddress();
        }

        private NicIdentity(String ipv4Address, String ipv4Gateway, String ipv4Netmask, String ipv6Address,
                            String ipv6Gateway, String ipv6Cidr, String macAddress) {
            this.ipv4Address = ipv4Address;
            this.ipv4Gateway = ipv4Gateway;
            this.ipv4Netmask = ipv4Netmask;
            this.ipv6Address = ipv6Address;
            this.ipv6Gateway = ipv6Gateway;
            this.ipv6Cidr = ipv6Cidr;
            this.macAddress = macAddress;
        }

        private static NicIdentity fromJson(String value) {
            JsonObject object = JsonParser.parseString(value).getAsJsonObject();
            return new NicIdentity(
                    getNullableJsonString(object, "ipv4Address"),
                    getNullableJsonString(object, "ipv4Gateway"),
                    getNullableJsonString(object, "ipv4Netmask"),
                    getNullableJsonString(object, "ipv6Address"),
                    getNullableJsonString(object, "ipv6Gateway"),
                    getNullableJsonString(object, "ipv6Cidr"),
                    getNullableJsonString(object, "macAddress"));
        }

        private String toJson() {
            JsonObject object = new JsonObject();
            object.addProperty("ipv4Address", ipv4Address);
            object.addProperty("ipv4Gateway", ipv4Gateway);
            object.addProperty("ipv4Netmask", ipv4Netmask);
            object.addProperty("ipv6Address", ipv6Address);
            object.addProperty("ipv6Gateway", ipv6Gateway);
            object.addProperty("ipv6Cidr", ipv6Cidr);
            object.addProperty("macAddress", macAddress);
            return object.toString();
        }

        private static String getNullableJsonString(JsonObject object, String key) {
            if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
                return null;
            }
            return object.get(key).getAsString();
        }

        private void applyTo(NicVO nic) {
            nic.setIPv4Address(ipv4Address);
            nic.setIPv4Gateway(ipv4Gateway);
            nic.setIPv4Netmask(ipv4Netmask);
            nic.setIPv6Address(ipv6Address);
            nic.setIPv6Gateway(ipv6Gateway);
            nic.setIPv6Cidr(ipv6Cidr);
            nic.setMacAddress(macAddress);
        }
    }

    private Long resolvePeerHostId(Long primaryVmId) {
        String peerHostId = getDetailValue(primaryVmId, DETAIL_PEER_HOST_ID);
        if (StringUtils.isBlank(peerHostId)) {
            return null;
        }
        try {
            return Long.parseLong(peerHostId);
        } catch (NumberFormatException e) {
            throw new CloudRuntimeException(String.format("Invalid FTCTL peer host id %s for VM %s", peerHostId, primaryVmId), e);
        }
    }

    private UserVmVO validateVirtualMachineExists(Long virtualMachineId) {
        UserVmVO userVm = virtualMachineId != null ? userVmDao.findById(virtualMachineId) : null;
        if (userVm == null) {
            throw new CloudRuntimeException(String.format("Unable to find virtual machine with id %s", virtualMachineId));
        }
        return userVm;
    }

    private void validatePrimaryProtectionTarget(UserVmVO userVm) {
        if (userVm == null) {
            return;
        }
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveBySecondaryVmId(userVm.getId());
        if (protection != null) {
            throw new CloudRuntimeException(String.format("FTCTL standby VM %s is managed from primary VM %s",
                    userVm.getUuid(), protection.getPrimaryVmId()));
        }
    }

    private void validateProtectionRegistrationVmState(UserVmVO userVm) {
        if (userVm == null) {
            return;
        }
        if (userVm.getState() != VirtualMachine.State.Running) {
            throw new CloudRuntimeException(String.format("FTCTL protection registration requires VM %s to be Running, current state is %s",
                    userVm.getUuid(), userVm.getState()));
        }
    }

    private FtctlProtectionResponse buildProtectionResponse(UserVmVO requestedVm) {
        Long requestedVmId = requestedVm != null ? requestedVm.getId() : null;
        FtctlProtectionVO protection = findActiveProtectionForVm(requestedVmId);
        if (protection == null && isClosedReplicaRecoverySession(requestedVmId)) {
            return buildUnconfiguredProtectionResponse(requestedVm);
        }
        if (protection == null && isRemoteMoldReplicaStandbyVm(requestedVmId)) {
            return buildRemoteMoldStandbyProtectionResponse(requestedVm);
        }
        boolean standbyView = isStandbyProtectionVm(requestedVmId, protection);
        Long primaryVmId = protection != null ? protection.getPrimaryVmId() : requestedVmId;
        Long sourceVmId = primaryVmId;
        FtctlProtectionResponse response = new FtctlProtectionResponse();
        response.setVirtualMachineId(requestedVmId);
        response.setProtectionRole(standbyView ? "standby" : protection != null ? "primary" : null);
        response.setPrimaryVirtualMachineId(primaryVmId);
        response.setPrimaryVirtualMachineName(resolveVmDisplayName(primaryVmId));
        response.setPrimaryVirtualMachineUuid(resolveVmUuid(primaryVmId));
        response.setPrimaryVirtualMachineState(resolveVmState(primaryVmId));
        response.setPrimaryVirtualMachineHostId(resolveVmHostId(primaryVmId));
        response.setPrimaryVirtualMachineHostName(resolveVmHostName(primaryVmId));
        Long secondaryVmId = protection != null ? protection.getSecondaryVmId() : null;
        response.setSecondaryVirtualMachineId(secondaryVmId);
        response.setSecondaryVirtualMachineUuid(resolveVmUuid(secondaryVmId));
        response.setSecondaryVirtualMachineDisplayName(resolveVmDisplayName(secondaryVmId));
        response.setSecondaryVirtualMachineState(resolveVmState(secondaryVmId));
        response.setSecondaryVirtualMachineHostId(resolveVmHostId(secondaryVmId));
        response.setSecondaryVirtualMachineHostName(resolveVmHostName(secondaryVmId));
        response.setEnabled(getDetailValue(sourceVmId, DETAIL_ENABLED));
        response.setChangePlanActive(isCloudManagedFtRuntime(protection) && changeInProgress(readChangePlan(sourceVmId)));
        if (isCloudManagedFtRuntime(protection)) {
            Long selected = getSecondaryOffering(sourceVmId);
            ServiceOfferingVO offering = selected == null ? null : standbyOfferingDao.findById(selected);
            if (offering != null) {
                response.setSecondaryServiceOfferingId(offering.getUuid());
            }
        }
        response.setPlannedStandbyMaintenance(isCloudManagedFtRuntime(protection)
                && StringUtils.isNotBlank(getDetailValue(sourceVmId, FtctlLifecyclePolicy.PLANNED_STANDBY_DETAIL)));
        response.setMode(getDetailValue(sourceVmId, DETAIL_MODE));
        response.setBackendMode(getDetailValue(sourceVmId, DETAIL_BACKEND_MODE));
        response.setProvisioningBackend(getDetailValue(sourceVmId, DETAIL_PROVISIONING_BACKEND));
        response.setProvisioningState(getDetailValue(sourceVmId, DETAIL_PROVISIONING_STATE));
        response.setTargetStorageScope(getDetailValue(sourceVmId, DETAIL_TARGET_STORAGE_SCOPE));
        String drPeerSiteType = getDetailValue(sourceVmId, DETAIL_DR_PEER_SITE_TYPE);
        response.setDrPeerSiteType(drPeerSiteType);
        response.setRemoteMoldApiUrl(getDetailValue(sourceVmId, DETAIL_REMOTE_MOLD_API_URL));
        boolean remoteMoldDr = DR_PEER_SITE_TYPE_REMOTE_MOLD.equalsIgnoreCase(drPeerSiteType);
        if (remoteMoldDr && secondaryVmId == null) {
            populateRemoteReplicaVmSnapshot(sourceVmId, response);
        }
        response.setTargetStoragePoolId(StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_TARGET_STORAGE_POOL_ID),
                remoteMoldDr ? getDetailValue(sourceVmId, DETAIL_REMOTE_TARGET_STORAGE_POOL_ID) : null));
        response.setTargetStoragePoolName(StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_TARGET_STORAGE_POOL_NAME),
                remoteMoldDr ? getDetailValue(sourceVmId, DETAIL_REMOTE_TARGET_STORAGE_POOL_NAME) : null));
        response.setFencingPolicy(getDetailValue(sourceVmId, DETAIL_FENCING_POLICY));
        String peerHostId = StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_PEER_HOST_ID),
                remoteMoldDr ? getDetailValue(sourceVmId, DETAIL_REMOTE_PEER_HOST_ID) : null);
        response.setPeerHostId(peerHostId);
        response.setPeerHostName(remoteMoldDr ? getDetailValue(sourceVmId, DETAIL_REMOTE_PEER_HOST_NAME) : resolvePeerHostName(peerHostId));
        response.setSecondaryVmName(StringUtils.defaultIfBlank(protection != null ? protection.getSecondaryVmName() : null,
                getDetailValue(sourceVmId, DETAIL_SECONDARY_VM_NAME)));
        response.setSecondaryTargetDir(getDetailValue(sourceVmId, DETAIL_SECONDARY_TARGET_DIR));
        populateCloudManagedDiskDetails(sourceVmId, protection, response);
        populateXcoloPortAllocationDetails(sourceVmId, protection, response);
        populateFtMachineCompatibility(sourceVmId, response);
        response.setProtectionState(getDetailValue(sourceVmId, DETAIL_LAST_PROTECTION_STATE));
        response.setTransportState(getDetailValue(sourceVmId, DETAIL_LAST_TRANSPORT_STATE));
        response.setActiveSide(getDetailValue(sourceVmId, DETAIL_LAST_ACTIVE_SIDE));
        response.setAdminState(getDetailValue(sourceVmId, DETAIL_LAST_ADMIN_STATE));
        response.setFencingState(getDetailValue(sourceVmId, DETAIL_LAST_FENCING_STATE));
        response.setFencingResult(getDetailValue(sourceVmId, DETAIL_FENCING_RESULT));
        response.setFencingReason(getDetailValue(sourceVmId, DETAIL_FENCING_REASON));
        response.setLastError(getDetailValue(sourceVmId, DETAIL_LAST_ERROR));
        applyFtRuntimeObservation(protection, response);
        JsonObject incident = parseJsonObject(getDetailValue(sourceVmId, DETAIL_FT_SOURCE_INCIDENT));
        if (isCloudManagedFtRuntime(protection) && isFtProtectionGeneration(userVmDao.findById(sourceVmId),
                getJsonString(incident, "generation"))) {
            response.setIncident(getJsonString(incident, "kind"), getJsonString(incident, "guest"),
                    getJsonString(incident, "observedAt"));
        }
        purgeLegacyProgressDetails(sourceVmId);
        return response;
    }

    private void populateXcoloPortAllocationDetails(Long sourceVmId, FtctlProtectionVO protection, FtctlProtectionResponse response) {
        response.setRemoteNbdExportAddr(getDetailValue(sourceVmId, DETAIL_REMOTE_NBD_EXPORT_ADDR));
        XcoloPortAllocation allocation = resolveStoredXcoloPortAllocation(sourceVmId, protection);
        if (allocation == null || !allocation.enabled) {
            return;
        }
        response.setRemoteNbdExportAddr(allocation.remoteNbdExportAddr);
        response.setXcoloProxyEndpoint(allocation.proxyEndpoint);
        response.setXcoloNbdEndpoint(allocation.nbdEndpoint);
        response.setXcoloMigrateUri(allocation.migrateUri);
    }

    private XcoloPortAllocation resolveStoredXcoloPortAllocation(Long sourceVmId, FtctlProtectionVO protection) {
        if (protection == null || !"auto".equalsIgnoreCase(protection.getXcoloPortAllocationMode()) || protection.getXcoloPortSlot() == null) {
            return XcoloPortAllocation.disabled(getDetailValue(sourceVmId, DETAIL_REMOTE_NBD_EXPORT_ADDR));
        }
        String peerAddress = resolveStoredXcoloPeerAddress(sourceVmId, protection);
        if (StringUtils.isBlank(peerAddress)) {
            logger.debug("Unable to resolve stored FTCTL x-colo peer address for VM [{}] protection [{}]", sourceVmId, protection.getId());
            return XcoloPortAllocation.disabled(getDetailValue(sourceVmId, DETAIL_REMOTE_NBD_EXPORT_ADDR));
        }
        return buildAutomaticXcoloPortAllocation(peerAddress, protection.getXcoloPortSlot());
    }

    private String resolveStoredXcoloPeerAddress(Long sourceVmId, FtctlProtectionVO protection) {
        String drPeerSiteType = getDetailValue(sourceVmId, DETAIL_DR_PEER_SITE_TYPE);
        if (DR_PEER_SITE_TYPE_REMOTE_MOLD.equalsIgnoreCase(drPeerSiteType)) {
            return StringUtils.defaultIfBlank(getDetailValue(sourceVmId, DETAIL_REMOTE_PEER_HOST_BLOCKCOPY_ADDRESS),
                    getDetailValue(sourceVmId, DETAIL_REMOTE_PEER_HOST_ADDRESS));
        }
        Long peerHostId = protection != null ? protection.getPeerHostId() : null;
        if (peerHostId == null) {
            peerHostId = parseLongOrNull(getDetailValue(sourceVmId, DETAIL_PEER_HOST_ID));
        }
        if (peerHostId == null) {
            return null;
        }
        HostVO peerHost = hostDao.findById(peerHostId);
        if (peerHost == null) {
            return null;
        }
        return StringUtils.defaultIfBlank(resolveHostField(peerHost, HOST_DETAIL_XCOLO_DATA_IP, null),
                resolveHostField(peerHost, HOST_DETAIL_BLOCKCOPY_IP, peerHost.getPrivateIpAddress()));
    }

    private Long parseLongOrNull(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        try {
            return Long.valueOf(StringUtils.trim(value));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private FtctlProtectionResponse buildUnconfiguredProtectionResponse(UserVmVO requestedVm) {
        FtctlProtectionResponse response = new FtctlProtectionResponse();
        Long requestedVmId = requestedVm != null ? requestedVm.getId() : null;
        response.setVirtualMachineId(requestedVmId);
        response.setPrimaryVirtualMachineId(requestedVmId);
        response.setPrimaryVirtualMachineName(resolveVmDisplayName(requestedVmId));
        response.setPrimaryVirtualMachineUuid(resolveVmUuid(requestedVmId));
        response.setPrimaryVirtualMachineState(resolveVmState(requestedVmId));
        response.setPrimaryVirtualMachineHostId(resolveVmHostId(requestedVmId));
        response.setPrimaryVirtualMachineHostName(resolveVmHostName(requestedVmId));
        populateFtMachineCompatibility(requestedVmId, response);
        return response;
    }

    private FtctlProtectionResponse buildRemoteMoldStandbyProtectionResponse(UserVmVO standbyVm) {
        FtctlProtectionResponse response = new FtctlProtectionResponse();
        Long standbyVmId = standbyVm != null ? standbyVm.getId() : null;
        boolean runningReplica = standbyVm != null && standbyVm.getState() == VirtualMachine.State.Running;
        String recoveryRole = StringUtils.defaultIfBlank(getDetailValue(standbyVmId, DETAIL_DR_RECOVERY_ROLE),
                runningReplica ? "active-replica" : "standby");
        response.setVirtualMachineId(standbyVmId);
        response.setProtectionRole("standby");
        response.setPrimaryVirtualMachineUuid(StringUtils.defaultIfBlank(getDetailValue(standbyVmId, DETAIL_REMOTE_SOURCE_VM_UUID),
                getDetailValue(standbyVmId, DETAIL_REMOTE_PRIMARY_VM_ID)));
        response.setPrimaryVirtualMachineName(StringUtils.defaultIfBlank(getDetailValue(standbyVmId, DETAIL_REMOTE_SOURCE_VM_NAME),
                getDetailValue(standbyVmId, DETAIL_REMOTE_SOURCE_VM_INSTANCE_NAME)));
        response.setSecondaryVirtualMachineId(standbyVmId);
        response.setSecondaryVirtualMachineUuid(standbyVm != null ? standbyVm.getUuid() : null);
        response.setSecondaryVirtualMachineDisplayName(standbyVm != null ? StringUtils.defaultIfBlank(standbyVm.getDisplayName(), standbyVm.getHostName()) : null);
        response.setSecondaryVirtualMachineState(standbyVm != null && standbyVm.getState() != null ? standbyVm.getState().toString() : null);
        Long hostId = getExecutionHostId(standbyVm);
        response.setSecondaryVirtualMachineHostId(hostId);
        response.setSecondaryVirtualMachineHostName(resolveHostName(hostId));
        response.setEnabled("true");
        response.setMode("dr");
        response.setBackendMode("remote-nbd");
        response.setProvisioningBackend(FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED);
        response.setProvisioningState(FtctlProtectionProvisioningService.STATE_READY);
        response.setDrPeerSiteType(DR_PEER_SITE_TYPE_REMOTE_MOLD);
        response.setRemoteMoldApiUrl(getDetailValue(standbyVmId, DETAIL_DR_RECOVERY_SOURCE_MOLD_API_URL));
        response.setProtectionState(runningReplica ? "failed_over" : "protected");
        response.setTransportState(runningReplica ? "failed_over" : "not_available");
        response.setActiveSide(runningReplica ? "secondary" : "primary");
        response.setAdminState(runningReplica ? "active" : "read-only");
        response.setFencingState(runningReplica ? "clear" : "not_available");
        response.setFencingResult(getDetailValue(standbyVmId, DETAIL_FENCING_RESULT));
        response.setFencingReason(StringUtils.defaultIfBlank(getDetailValue(standbyVmId, DETAIL_FENCING_REASON), recoveryRole));
        response.setLastError(getDetailValue(standbyVmId, DETAIL_DR_RECOVERY_LAST_ERROR));
        response.setSecondaryVmName(standbyVm != null ? standbyVm.getInstanceName() : null);
        populateRemoteMoldStandbyVolumes(standbyVmId, response);
        return response;
    }

    private FtctlCheckResponse buildRemoteMoldStandbyCheckResponse(UserVmVO standbyVm) {
        FtctlCheckResponse response = new FtctlCheckResponse();
        response.setObjectName("ftctlcheck");
        response.setVirtualMachineId(standbyVm != null ? standbyVm.getId() : null);
        response.setVmName(standbyVm != null ? standbyVm.getInstanceName() : null);
        response.setResult("not_available");
        response.setInventoryResult("not_available");
        response.setStandbyDomainState("not_available");
        response.setProvisioningBackend(FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED);
        return response;
    }

    private FtctlHealthResponse buildRemoteMoldStandbyHealthResponse(UserVmVO standbyVm) {
        FtctlHealthResponse response = new FtctlHealthResponse();
        response.setObjectName("ftctlhealth");
        response.setVirtualMachineId(standbyVm != null ? standbyVm.getId() : null);
        Long hostId = getExecutionHostId(standbyVm);
        response.setHostId(hostId);
        response.setHostName(resolveHostName(hostId));
        response.setResult("not_available");
        return response;
    }

    private FtctlEventsResponse buildRemoteMoldStandbyEventsResponse(UserVmVO standbyVm) {
        FtctlEventsResponse response = new FtctlEventsResponse();
        response.setObjectName("ftctlevents");
        response.setVirtualMachineId(standbyVm != null ? standbyVm.getId() : null);
        response.setVmName(standbyVm != null ? standbyVm.getInstanceName() : null);
        response.setResult("not_available");
        response.setCount(0);
        response.setEvents(Collections.emptyList());
        return response;
    }

    private boolean isRemoteMoldReplicaStandbyVm(Long virtualMachineId) {
        return isTrueDetail(virtualMachineId, DETAIL_REMOTE_MOLD_REPLICA_VM) &&
                isTrueDetail(virtualMachineId, DETAIL_REMOTE_STANDBY_VM);
    }

    private boolean isClosedReplicaRecoverySession(Long virtualMachineId) {
        if (!isTrueDetail(virtualMachineId, DETAIL_DR_RECOVERY_RELEASED)) {
            return false;
        }
        String role = StringUtils.trimToEmpty(getDetailValue(virtualMachineId, DETAIL_DR_RECOVERY_ROLE)).toLowerCase(Locale.ROOT);
        return "adopted".equals(role) || "released".equals(role);
    }

    private void clearClosedReplicaRecoverySessionBeforeRegister(Long virtualMachineId) {
        if (findActiveProtectionForVm(virtualMachineId) == null && isClosedReplicaRecoverySession(virtualMachineId)) {
            vmInstanceDetailsDao.removeDetailsWithPrefix(virtualMachineId, "ftctl.");
        }
    }

    private boolean isTrueDetail(Long virtualMachineId, String key) {
        return "true".equalsIgnoreCase(StringUtils.trimToEmpty(getDetailValue(virtualMachineId, key)));
    }

    private void populateRemoteMoldStandbyVolumes(Long standbyVmId, FtctlProtectionResponse response) {
        if (standbyVmId == null || response == null) {
            return;
        }
        List<VolumeVO> volumes = volumeDao.findByInstance(standbyVmId);
        if (volumes == null || volumes.isEmpty()) {
            return;
        }
        List<FtctlProtectionVolumeResponse> secondaryVolumes = new ArrayList<>();
        List<String> secondaryDiskEntries = new ArrayList<>();
        volumes.stream()
                .filter(volume -> volume != null && volume.getRemoved() == null && isProtectedVolumeType(volume))
                .sorted(Comparator.comparingLong(this::resolveDeviceIdForSort))
                .forEach(volume -> {
                    FtctlProtectionVolumeResponse volumeResponse = new FtctlProtectionVolumeResponse();
                    volumeResponse.setObjectName("ftctlprotectionvolume");
                    volumeResponse.setId(volume.getUuid());
                    volumeResponse.setName(resolveVolumeDisplayName(volume));
                    volumeResponse.setPath(volume.getPath());
                    volumeResponse.setState(volume.getState() != null ? volume.getState().toString() : null);
                    volumeResponse.setDiskLabel(resolveDiskLabel(volume));
                    secondaryVolumes.add(volumeResponse);
                    if (StringUtils.isNotBlank(volume.getPath())) {
                        secondaryDiskEntries.add(String.format("%s=%s", resolveDiskLabel(volume), volume.getPath()));
                    }
                });
        if (!secondaryVolumes.isEmpty()) {
            response.setSecondaryVolumes(secondaryVolumes);
        }
        if (!secondaryDiskEntries.isEmpty()) {
            response.setSecondaryTargetDisk(secondaryDiskEntries.stream().collect(Collectors.joining(";")));
        }
    }

    private FtctlProtectionVO findActiveProtectionForVm(Long virtualMachineId) {
        if (virtualMachineId == null) {
            return null;
        }
        FtctlProtectionVO protection = ftctlProtectionDao.findActiveByPrimaryVmId(virtualMachineId);
        return protection != null ? protection : ftctlProtectionDao.findActiveBySecondaryVmId(virtualMachineId);
    }

    private boolean isStandbyProtectionVm(Long virtualMachineId, FtctlProtectionVO protection) {
        return virtualMachineId != null && protection != null && protection.getSecondaryVmId() != null &&
                protection.getSecondaryVmId().equals(virtualMachineId);
    }

    private UserVmVO resolveRuntimeVmForProtectionView(UserVmVO requestedVm) {
        if (requestedVm == null) {
            return null;
        }
        FtctlProtectionVO protection = findActiveProtectionForVm(requestedVm.getId());
        if (isStandbyProtectionVm(requestedVm.getId(), protection)) {
            return userVmDao.findById(protection.getPrimaryVmId());
        }
        return requestedVm;
    }

    private String resolveVmDisplayName(Long virtualMachineId) {
        UserVmVO vm = virtualMachineId != null ? userVmDao.findById(virtualMachineId) : null;
        return vm != null ? StringUtils.defaultIfBlank(vm.getDisplayName(), vm.getHostName()) : null;
    }

    private String resolveVmUuid(Long virtualMachineId) {
        UserVmVO vm = virtualMachineId != null ? userVmDao.findById(virtualMachineId) : null;
        return vm != null ? vm.getUuid() : null;
    }

    private String resolveVmState(Long virtualMachineId) {
        UserVmVO vm = virtualMachineId != null ? userVmDao.findById(virtualMachineId) : null;
        return vm != null && vm.getState() != null ? vm.getState().toString() : null;
    }

    private Long resolveVmHostId(Long virtualMachineId) {
        UserVmVO vm = virtualMachineId != null ? userVmDao.findById(virtualMachineId) : null;
        return vm != null ? vm.getHostId() : null;
    }

    private String resolveVmHostName(Long virtualMachineId) {
        Long hostId = resolveVmHostId(virtualMachineId);
        return resolveHostName(hostId);
    }

    private void populateCloudManagedDiskDetails(Long primaryVmId, FtctlProtectionVO protection, FtctlProtectionResponse response) {
        if (protection == null && primaryVmId != null) {
            protection = ftctlProtectionDao.findActiveByPrimaryVmId(primaryVmId);
        }
        if (protection == null) {
            return;
        }
        List<FtctlProtectionVolumeVO> volumes = ftctlProtectionVolumeDao.listActiveByProtectionId(protection.getId());
        if (volumes == null || volumes.isEmpty()) {
            return;
        }
        StoragePoolVO targetStoragePool = protection.getTargetStoragePoolId() != null ? primaryDataStoreDao.findById(protection.getTargetStoragePoolId()) : null;
        List<String> secondaryDiskEntries = new ArrayList<>();
        List<String> diskMapEntries = new ArrayList<>();
        List<FtctlProtectionVolumeResponse> secondaryVolumes = new ArrayList<>();
        for (FtctlProtectionVolumeVO volume : volumes) {
            String secondaryPath = resolveFtctlSecondaryDiskPath(targetStoragePool, volume.getSecondaryDiskPath());
            VolumeVO secondaryVolume = volume.getSecondaryVolumeId() != null ? volumeDao.findById(volume.getSecondaryVolumeId()) : null;
            String remoteVolumePrefix = DETAIL_REMOTE_REPLICA_VOLUME_PREFIX + volume.getPrimaryVolumeId() + ".";
            String remoteVolumeId = primaryVmId != null ? getDetailValue(primaryVmId, remoteVolumePrefix + "id") : null;
            if (secondaryVolume != null || StringUtils.isNotBlank(remoteVolumeId)) {
                FtctlProtectionVolumeResponse volumeResponse = new FtctlProtectionVolumeResponse();
                volumeResponse.setObjectName("ftctlprotectionvolume");
                volumeResponse.setId(secondaryVolume != null ? secondaryVolume.getUuid() : remoteVolumeId);
                volumeResponse.setName(secondaryVolume != null ? resolveVolumeDisplayName(secondaryVolume.getId()) : getDetailValue(primaryVmId, remoteVolumePrefix + "name"));
                volumeResponse.setPath(StringUtils.defaultIfBlank(secondaryPath,
                        secondaryVolume != null ? secondaryVolume.getPath() : getDetailValue(primaryVmId, remoteVolumePrefix + "path")));
                volumeResponse.setState(secondaryVolume != null && secondaryVolume.getState() != null ?
                        secondaryVolume.getState().toString() : getDetailValue(primaryVmId, remoteVolumePrefix + "state"));
                volumeResponse.setDiskLabel(volume.getDiskLabel());
                secondaryVolumes.add(volumeResponse);
            }
            if (StringUtils.isNotBlank(secondaryPath)) {
                String label = StringUtils.defaultIfBlank(volume.getDiskLabel(), resolveVolumeDisplayName(volume.getPrimaryVolumeId()));
                secondaryDiskEntries.add(String.format("%s=%s", label, secondaryPath));
                diskMapEntries.add(String.format("%s=%s", resolveKvmDiskTarget(primaryVmId, volume.getPrimaryVolumeId()), secondaryPath));
            }
        }
        if (!secondaryDiskEntries.isEmpty()) {
            response.setSecondaryTargetDisk(secondaryDiskEntries.stream().collect(Collectors.joining(";")));
            response.setDiskMap(diskMapEntries.stream().collect(Collectors.joining(";")));
        }
        if (!secondaryVolumes.isEmpty()) {
            response.setSecondaryVolumes(secondaryVolumes);
        }
    }

    private void populateRemoteReplicaVmSnapshot(Long sourceVmId, FtctlProtectionResponse response) {
        if (sourceVmId == null || response == null) {
            return;
        }
        response.setSecondaryVirtualMachineUuid(getDetailValue(sourceVmId, DETAIL_REMOTE_REPLICA_VM_ID));
        response.setSecondaryVirtualMachineDisplayName(getDetailValue(sourceVmId, DETAIL_REMOTE_REPLICA_VM_NAME));
        response.setSecondaryVirtualMachineState(getDetailValue(sourceVmId, DETAIL_REMOTE_REPLICA_VM_STATE));
        response.setSecondaryVirtualMachineHostId(parseOptionalLong(getDetailValue(sourceVmId, DETAIL_REMOTE_REPLICA_VM_HOST_ID)));
        response.setSecondaryVirtualMachineHostName(getDetailValue(sourceVmId, DETAIL_REMOTE_REPLICA_VM_HOST_NAME));
    }

    private Long parseOptionalLong(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String resolveFtctlSecondaryDiskPath(StoragePoolVO targetStoragePool, String secondaryDiskPath) {
        String normalizedPath = StringUtils.trimToNull(secondaryDiskPath);
        if (normalizedPath == null || StringUtils.startsWithAny(normalizedPath, "/dev/", "rbd:")) {
            return normalizedPath;
        }
        if (targetStoragePool == null) {
            return normalizedPath;
        }
        if (!Storage.StoragePoolType.RBD.equals(targetStoragePool.getPoolType())) {
            if (StringUtils.startsWith(normalizedPath, "/") || StringUtils.isBlank(targetStoragePool.getPath())) {
                return normalizedPath;
            }
            return String.format("%s/%s", StringUtils.removeEnd(targetStoragePool.getPath(), "/"), StringUtils.removeStart(normalizedPath, "/"));
        }

        String poolName = resolveRbdPoolName(targetStoragePool.getPath());
        if (StringUtils.isBlank(poolName)) {
            return normalizedPath;
        }
        String imageName = StringUtils.stripStart(normalizedPath, "/");
        String poolPrefix = poolName + "/";
        if (imageName.startsWith(poolPrefix)) {
            imageName = imageName.substring(poolPrefix.length());
        }
        return StringUtils.isNotBlank(imageName) ? String.format("/dev/rbd/%s/%s", poolName, imageName) : normalizedPath;
    }

    private String resolveRbdPoolName(String poolPath) {
        String normalizedPath = StringUtils.stripEnd(StringUtils.trimToEmpty(poolPath), "/");
        if (normalizedPath.startsWith("rbd://")) {
            normalizedPath = normalizedPath.substring("rbd://".length());
        }
        int lastSlash = normalizedPath.lastIndexOf('/');
        if (lastSlash >= 0) {
            normalizedPath = normalizedPath.substring(lastSlash + 1);
        }
        return normalizedPath;
    }

    private String resolveVolumeDisplayName(long volumeId) {
        VolumeVO volume = volumeDao.findById(volumeId);
        if (volume == null) {
            return String.valueOf(volumeId);
        }
        return resolveVolumeDisplayName(volume);
    }

    private String resolveVolumeDisplayName(VolumeVO volume) {
        if (volume == null) {
            return null;
        }
        return StringUtils.defaultIfBlank(volume.getName(), StringUtils.defaultIfBlank(volume.getPath(), String.valueOf(volume.getId())));
    }

    private boolean isProtectedVolumeType(VolumeVO volume) {
        return volume != null && (volume.getVolumeType() == Volume.Type.ROOT || volume.getVolumeType() == Volume.Type.DATADISK);
    }

    private long resolveDeviceIdForSort(VolumeVO volume) {
        return volume != null && volume.getDeviceId() != null ? volume.getDeviceId() : Long.MAX_VALUE;
    }

    private String resolveDiskLabel(VolumeVO volume) {
        String volumeType = "volume";
        if (volume.getVolumeType() == Volume.Type.ROOT) {
            volumeType = "root";
        } else if (volume.getVolumeType() == Volume.Type.DATADISK) {
            volumeType = "data";
        } else if (volume.getVolumeType() != null) {
            volumeType = volume.getVolumeType().name().toLowerCase(Locale.ROOT);
        }
        String deviceId = volume.getDeviceId() != null ? String.valueOf(volume.getDeviceId()) : String.valueOf(volume.getId());
        return String.format("%s-%s", volumeType, deviceId);
    }

    private String resolveKvmDiskTarget(Long virtualMachineId, long volumeId) {
        VolumeVO volume = volumeDao.findById(volumeId);
        Long deviceId = volume != null ? volume.getDeviceId() : null;
        if (deviceId == null) {
            return String.valueOf(volumeId);
        }
        String prefix = resolveKvmDiskPrefix(virtualMachineId, volume);
        if (deviceId < 0 || deviceId > 25) {
            return String.format("%s%s", prefix, deviceId);
        }
        return String.format("%s%c", prefix, (char) ('a' + deviceId));
    }

    private String resolveKvmDiskPrefix(Long virtualMachineId, VolumeVO volume) {
        String controller = resolveDiskController(virtualMachineId, volume);
        String normalizedController = StringUtils.defaultString(controller).toLowerCase(Locale.ROOT);
        if (normalizedController.contains("scsi") || normalizedController.contains("sata")) {
            return "sd";
        }
        if (normalizedController.contains("ide")) {
            return "hd";
        }
        return "sd";
    }

    private String resolveDiskController(Long virtualMachineId, VolumeVO volume) {
        if (virtualMachineId == null || volume == null) {
            return null;
        }
        UserVmVO primaryVm = userVmDao.findById(virtualMachineId);
        if (primaryVm == null) {
            return null;
        }
        userVmDao.loadDetails(primaryVm);
        Map<String, String> details = primaryVm.getDetails();
        if (details == null || details.isEmpty()) {
            return "scsi";
        }
        if (volume.getVolumeType() == Volume.Type.ROOT) {
            return details.get(VmDetailConstants.ROOT_DISK_CONTROLLER);
        }
        if (volume.getVolumeType() == Volume.Type.DATADISK) {
            return StringUtils.defaultIfBlank(details.get(VmDetailConstants.DATA_DISK_CONTROLLER),
                    details.get(VmDetailConstants.ROOT_DISK_CONTROLLER));
        }
        return StringUtils.defaultIfBlank(details.get(VmDetailConstants.DATA_DISK_CONTROLLER),
                details.get(VmDetailConstants.ROOT_DISK_CONTROLLER));
    }

    private String resolvePeerHostName(String peerHostId) {
        if (peerHostId == null || peerHostId.isBlank()) {
            return null;
        }
        try {
            return resolveHostName(Long.parseLong(peerHostId));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String resolveHostName(Long hostId) {
        HostVO host = hostId != null ? hostDao.findById(hostId) : null;
        return host != null ? host.getName() : null;
    }

    private String getDetailValue(Long virtualMachineId, String key) {
        if (virtualMachineId == null || StringUtils.isBlank(key)) {
            return null;
        }
        VMInstanceDetailVO detail = vmInstanceDetailsDao.findDetail(virtualMachineId, key);
        return detail != null ? detail.getValue() : null;
    }

    private void populateFtMachineCompatibility(Long virtualMachineId, FtctlProtectionResponse response) {
        if (response == null) {
            return;
        }
        FtMachineTypeCompatibility compatibility = resolveFtMachineTypeCompatibility(virtualMachineId);
        response.setFtMachineType(compatibility.machineType);
        response.setFtMachineCompatible(compatibility.compatible);
        response.setFtMachineCompatibilityMessage(compatibility.message);
    }

    private FtMachineTypeCompatibility resolveFtMachineTypeCompatibility(Long virtualMachineId) {
        String machineType = StringUtils.trimToNull(getDetailValue(virtualMachineId, VmDetailConstants.KVM_GUEST_OS_MACHINE_TYPE));
        if (StringUtils.isBlank(machineType)) {
            return new FtMachineTypeCompatibility(null, false,
                    String.format("FT requires an explicit source VM machine type contract. Create the VM with FT compatibility (%s).",
                            FTCTL_DEFAULT_XCOLO_MACHINE_TYPE));
        }
        String normalizedMachineType = StringUtils.lowerCase(machineType, Locale.ROOT);
        if (StringUtils.startsWith(normalizedMachineType, "pc-i440fx-")) {
            return new FtMachineTypeCompatibility(machineType, true,
                    String.format("FT-compatible machine type: %s", machineType));
        }
        return new FtMachineTypeCompatibility(machineType, false,
                String.format("FT supports only pc-i440fx machine types for this QEMU version. Current configured machine type: %s.",
                        machineType));
    }

    private static final class FtMachineTypeCompatibility {
        private final String machineType;
        private final boolean compatible;
        private final String message;

        private FtMachineTypeCompatibility(String machineType, boolean compatible, String message) {
            this.machineType = machineType;
            this.compatible = compatible;
            this.message = message;
        }
    }

    private void putVmDetail(Long virtualMachineId, String key, String value) {
        if (virtualMachineId == null || StringUtils.isBlank(key)) {
            return;
        }
        Object lock = VM_DETAIL_LOCKS.computeIfAbsent(String.format("%s:%s", virtualMachineId, key), ignored -> new Object());
        synchronized (lock) {
            vmInstanceDetailsDao.removeDetail(virtualMachineId, key);
            vmInstanceDetailsDao.addDetail(virtualMachineId, key, value, true);
        }
    }

    private void putVmDetailIfNotBlank(Long virtualMachineId, String key, String value) {
        if (StringUtils.isNotBlank(value)) {
            putVmDetail(virtualMachineId, key, value);
        }
    }

    private void removeVmDetail(Long virtualMachineId, String key) {
        if (virtualMachineId == null || StringUtils.isBlank(key)) {
            return;
        }
        Object lock = VM_DETAIL_LOCKS.computeIfAbsent(String.format("%s:%s", virtualMachineId, key), ignored -> new Object());
        synchronized (lock) {
            vmInstanceDetailsDao.removeDetail(virtualMachineId, key);
        }
    }

    private Long getExecutionHostId(UserVmVO userVm) {
        if (userVm == null) {
            return null;
        }
        return userVm.getHostId() != null ? userVm.getHostId() : userVm.getLastHostId();
    }

    private Long requireExecutionHostId(UserVmVO userVm) {
        Long hostId = getExecutionHostId(userVm);
        if (hostId == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve execution host for VM %s", userVm != null ? userVm.getUuid() : "unknown"));
        }
        return hostId;
    }

    private String resolvePeerUri(Long peerHostId) {
        if (peerHostId == null) {
            return null;
        }
        DetailVO detail = hostDetailsDao.findDetail(peerHostId, HOST_DETAIL_LIBVIRT_URI);
        if (detail != null && detail.getValue() != null && !detail.getValue().isBlank()) {
            return detail.getValue();
        }
        HostVO host = hostDao.findById(peerHostId);
        if (host == null || host.getPrivateIpAddress() == null || host.getPrivateIpAddress().isBlank()) {
            return null;
        }
        return String.format("qemu+ssh://%s/system", host.getPrivateIpAddress());
    }

    private void populateRuntimeStateFromAgent(UserVmVO userVm, FtctlProtectionResponse response, boolean persistState) {
        FtctlStatusAnswer statusAnswer = fetchRuntimeStatus(userVm);
        if (statusAnswer == null) {
            return;
        }
        response.setEnabled("true");
        if (statusAnswer.getMode() != null && !statusAnswer.getMode().isBlank()) {
            response.setMode(statusAnswer.getMode());
        }
        response.setProtectionState(statusAnswer.getProtectionState());
        response.setTransportState(statusAnswer.getTransportState());
        response.setActiveSide(statusAnswer.getActiveSide());
        response.setAdminState(statusAnswer.getAdminState());
        response.setFencingState(statusAnswer.getFencingState());
        response.setLastError(statusAnswer.getLastError());
        if (persistState) {
            persistRuntimeState(userVm, statusAnswer);
        }
    }

    private FtctlStatusAnswer fetchRuntimeStatus(UserVmVO userVm) {
        Long hostId = getExecutionHostId(userVm);
        if (hostId == null || userVm == null) {
            return null;
        }
        try {
            Answer answer = agentManager.send(hostId, new FtctlStatusCommand(userVm.getInstanceName()));
            if (!(answer instanceof FtctlStatusAnswer) || !answer.getResult()) {
                return null;
            }
            return (FtctlStatusAnswer) answer;
        } catch (AgentUnavailableException | OperationTimedoutException ignored) {
            return null;
        }
    }

    private FtctlEventsAnswer fetchRuntimeEvents(UserVmVO userVm, Integer limit) {
        Long hostId = getExecutionHostId(userVm);
        if (hostId == null || userVm == null) {
            return null;
        }
        try {
            Answer answer = agentManager.send(hostId, new FtctlEventsCommand(userVm.getInstanceName(), limit));
            if (!(answer instanceof FtctlEventsAnswer) || !answer.getResult()) {
                return null;
            }
            return (FtctlEventsAnswer) answer;
        } catch (AgentUnavailableException | OperationTimedoutException ignored) {
            return null;
        }
    }

    private List<FtctlEventResponse> fetchRuntimeEventResponses(UserVmVO userVm, Integer limit) {
        FtctlEventsAnswer answer = fetchRuntimeEvents(userVm, limit);
        return answer != null ? parseEvents(answer.getItemsJson()) : Collections.emptyList();
    }

    void syncActiveProtectionRuntimeStates() {
        if (!FtctlServiceEnabled.value() || !FtctlRuntimeStateSyncEnabled.value() ||
                !runtimeStateSyncRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            List<FtctlProtectionVO> protections = ftctlProtectionDao.listActive();
            if (protections == null || protections.isEmpty()) {
                return;
            }
            for (FtctlProtectionVO protection : protections) {
                syncProtectionRuntimeState(protection);
            }
        } catch (RuntimeException e) {
            logger.warn("Unable to sync FTCTL runtime state", e);
        } finally {
            runtimeStateSyncRunning.set(false);
        }
    }

    private void syncProtectionRuntimeState(FtctlProtectionVO protection) {
        if (protection == null) {
            return;
        }
        UserVmVO primaryVm = userVmDao.findById(protection.getPrimaryVmId());
        if (primaryVm == null) {
            return;
        }
        FtctlStatusAnswer statusAnswer = fetchRuntimeStatus(primaryVm);
        if (statusAnswer == null) {
            if (isCloudManagedFtRuntime(protection)) {
                removeVmDetail(primaryVm.getId(), DETAIL_FT_RUNTIME_OBSERVATION);
            }
            logger.debug(String.format("Skipping FTCTL runtime sync for VM %s because no agent runtime state was available",
                    primaryVm.getUuid()));
            return;
        }
        persistRuntimeState(primaryVm, statusAnswer);
        try {
            FtctlProtectionVO latestProtection = refreshProtection(primaryVm);
            if (isCloudManagedFailbackReverseReady(latestProtection)) {
                continueCloudManagedFailbackAfterReverseSync(primaryVm, latestProtection,
                        loadCloudManagedFailbackContext(primaryVm, latestProtection), false);
            }
        } catch (RuntimeException e) {
            logger.warn(String.format("Unable to continue cloud-managed FTCTL failback after runtime sync for VM %s",
                    primaryVm.getUuid()), e);
        }
    }

    private boolean persistRuntimeState(UserVmVO userVm, FtctlStatusAnswer statusAnswer) {
        if (userVm == null || statusAnswer == null) {
            return false;
        }
        Long virtualMachineId = userVm.getId();
        FtctlProtectionVO protection = findActiveProtectionForVm(virtualMachineId);
        if ("ft".equalsIgnoreCase(statusAnswer.getMode()) && isCloudManagedFtRuntime(protection)) {
            JsonObject runtime = parseJsonObject(statusAnswer.getDetails());
            String generation = getJsonString(runtime, "xcolo_overlay_generation");
            String stage = getJsonString(runtime, "xcolo_failback_stage");
            String promotedGeneration = getDetailValue(virtualMachineId, DETAIL_FT_PROMOTED_GENERATION);
            String failbackGeneration = getJsonString(runtime, "xcolo_failback_from_generation");
            boolean recordedPromotion = Set.of("ipmi-fenced", "vm-fenced").contains(StringUtils.trimToEmpty(statusAnswer.getFencingState())) &&
                    "secondary".equals(statusAnswer.getActiveSide()) && "failed_over".equals(statusAnswer.getProtectionState()) &&
                    "not-found".equals(getJsonString(runtime, "xcolo_observed_primary_domain_state"));
            if (StringUtils.isNotBlank(promotedGeneration) && !recordedPromotion &&
                    (!promotedGeneration.equals(failbackGeneration) || StringUtils.isBlank(stage))) {
                return false;
            }
            recordFtRuntimeObservation(virtualMachineId, statusAnswer);
            updateFtFailbackDetails(userVm, runtime, stage);
            if (isFtProtectionGeneration(userVm, generation) && "colo_running".equals(statusAnswer.getProtectionState()) &&
                    "mirroring".equals(statusAnswer.getTransportState()) && "primary".equals(statusAnswer.getActiveSide())) {
                String previousGeneration = getDetailValue(virtualMachineId, DETAIL_FT_PROTECTED_GENERATION);
                if (!generation.equals(previousGeneration)) {
                    putVmDetail(virtualMachineId, DETAIL_FT_PROTECTED_GENERATION, generation);
                    removeVmDetail(virtualMachineId, DETAIL_FT_FENCE_OPERATION);
                }
                if (StringUtils.isNotBlank(promotedGeneration) && "complete".equals(stage) && !promotedGeneration.equals(generation)
                        && "clear".equals(statusAnswer.getFencingState())) {
                    removeVmDetail(virtualMachineId, DETAIL_FT_PROMOTED_GENERATION);
                }
                reconcileRunningFtPrimary(userVm, protection);
            }
        }
        if (statusAnswer.getProtectionState() != null) {
            putVmDetail(virtualMachineId, DETAIL_LAST_PROTECTION_STATE, statusAnswer.getProtectionState());
        }
        if (statusAnswer.getTransportState() != null) {
            putVmDetail(virtualMachineId, DETAIL_LAST_TRANSPORT_STATE, statusAnswer.getTransportState());
        }
        if (statusAnswer.getActiveSide() != null) {
            putVmDetail(virtualMachineId, DETAIL_LAST_ACTIVE_SIDE, statusAnswer.getActiveSide());
        }
        if (statusAnswer.getAdminState() != null) {
            putVmDetail(virtualMachineId, DETAIL_LAST_ADMIN_STATE, statusAnswer.getAdminState());
        }
        if (statusAnswer.getFencingState() != null) {
            putVmDetail(virtualMachineId, DETAIL_LAST_FENCING_STATE, statusAnswer.getFencingState());
        }
        if (statusAnswer.getLastError() != null) {
            putVmDetail(virtualMachineId, DETAIL_LAST_ERROR, statusAnswer.getLastError());
        }
        if (statusAnswer.getMode() != null) {
            putVmDetail(virtualMachineId, DETAIL_MODE, statusAnswer.getMode());
        }
        purgeLegacyProgressDetails(virtualMachineId);
        boolean changed = persistProtectionRuntimeState(userVm, statusAnswer);
        if (changed) {
            publishFtctlEvent(userVm, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("Updated FTCTL runtime state for VM %s: protection=%s, transport=%s, activeSide=%s, admin=%s, fencing=%s",
                            userVm.getUuid(), statusAnswer.getProtectionState(), statusAnswer.getTransportState(),
                            statusAnswer.getActiveSide(), statusAnswer.getAdminState(), statusAnswer.getFencingState()));
        }
        return changed;
    }

    private void updateFtFailbackDetails(UserVmVO primary, JsonObject runtime, String stage) {
        String retry = getJsonString(runtime, "xcolo_failback_retry");
        String normalizedRetry = Set.of("cutback", "reprotect", "operator").contains(StringUtils.defaultString(retry)) ? retry : null;
        if (Objects.equals(stage, getDetailValue(primary.getId(), DETAIL_FT_FAILBACK_STAGE))
                && Objects.equals(normalizedRetry, getDetailValue(primary.getId(), DETAIL_FT_FAILBACK_RETRY))) {
            return;
        }
        if (StringUtils.isBlank(stage)) {
            removeVmDetail(primary.getId(), DETAIL_FT_FAILBACK_STAGE);
        } else {
            putVmDetail(primary.getId(), DETAIL_FT_FAILBACK_STAGE, stage);
            publishFtctlEvent(primary, EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE,
                    String.format("FT failback stage %s, retry %s for VM %s", stage, StringUtils.defaultString(normalizedRetry, "none"), primary.getUuid()));
        }
        if (normalizedRetry == null) {
            removeVmDetail(primary.getId(), DETAIL_FT_FAILBACK_RETRY);
        } else {
            putVmDetail(primary.getId(), DETAIL_FT_FAILBACK_RETRY, normalizedRetry);
        }
    }

    private void reconcileRunningFtPrimary(UserVmVO primaryVm, FtctlProtectionVO protection) {
        Long hostId = getExecutionHostId(primaryVm);
        if (primaryVm.getState() != VirtualMachine.State.Stopped || hostId == null || hostId.equals(protection.getPeerHostId())) {
            return;
        }
        try {
            Answer answer = agentManager.send(hostId, new CheckVirtualMachineCommand(primaryVm.getInstanceName()));
            if (!(answer instanceof CheckVirtualMachineAnswer) || !answer.getResult()
                    || ((CheckVirtualMachineAnswer) answer).getState() != VirtualMachine.PowerState.PowerOn) {
                return;
            }
            virtualMachineManager.stateTransitTo(primaryVm, VirtualMachine.Event.FollowAgentPowerOnReport, hostId);
        } catch (AgentUnavailableException | OperationTimedoutException | NoTransitionException e) {
            logger.debug("Unable to reconcile running FT original {}", primaryVm.getUuid(), e);
        }
    }

    private boolean isCloudManagedFtRuntime(FtctlProtectionVO protection) {
        return isCloudManagedProvisioning(protection) && "ft".equalsIgnoreCase(protection.getMode());
    }

    private void recordFtRuntimeObservation(Long vmId, FtctlStatusAnswer answer) {
        JsonObject status = parseJsonObject(answer.getDetails());
        JsonObject observation = new JsonObject();
        observation.addProperty("observedAt", StringUtils.defaultIfBlank(
                getJsonString(status, "xcolo_observed_at"), Instant.now().toString()));
        observation.addProperty("primaryState", getJsonString(status, "xcolo_observed_primary_domain_state"));
        observation.addProperty("secondaryState", getJsonString(status, "xcolo_observed_secondary_domain_state"));
        putVmDetail(vmId, DETAIL_FT_RUNTIME_OBSERVATION, observation.toString());
    }

    private void applyFtRuntimeObservation(FtctlProtectionVO protection, FtctlProtectionResponse response) {
        if (!isCloudManagedFtRuntime(protection)) {
            return;
        }
        long primaryVmId = protection.getPrimaryVmId();
        String failbackStage = getDetailValue(primaryVmId, DETAIL_FT_FAILBACK_STAGE);
        response.setFailbackStage(failbackStage);
        response.setFailbackRetry(getDetailValue(primaryVmId, DETAIL_FT_FAILBACK_RETRY));
        response.setFenceGeneration(getDetailValue(primaryVmId, DETAIL_FT_PROTECTED_GENERATION));
        JsonObject fenceOperation = readFenceOperation(primaryVmId);
        if (fenceOperation != null) {
            UserVmVO primary = userVmDao.findById(primaryVmId);
            if (primary != null && matchesFenceOperation(primary, protection, fenceOperation)) {
                String outcome = getJsonString(fenceOperation, "outcome");
                if (hasVerifiedAutomaticPromotion(primary, protection, fenceOperation)) {
                    response.setFenceOutcome(AUTO_FENCE_COMPLETED);
                    response.setFenceOperationId(getJsonString(fenceOperation, "operation"));
                } else if ("primary".equals(protection.getActiveSide()) &&
                        Set.of(AUTO_FENCE_IN_PROGRESS, FENCE_ATTENTION_REQUIRED).contains(StringUtils.trimToEmpty(outcome))) {
                    response.setFenceOutcome(outcome);
                    response.setFenceOperationId(getJsonString(fenceOperation, "operation"));
                    response.setFenceReason(getJsonString(fenceOperation, "reason"));
                }
            }
        }
        String blocker = getDetailValue(primaryVmId, DETAIL_FT_PROMOTION_BLOCKER);
        if (StringUtils.isNotBlank(blocker) && !"secondary".equalsIgnoreCase(protection.getActiveSide())) {
            response.setLastError(blocker);
        }
        JsonObject observation = parseJsonObject(getDetailValue(primaryVmId, DETAIL_FT_RUNTIME_OBSERVATION));
        if (isFreshFtRuntimeObservation(getJsonString(observation, "observedAt"))) {
            String primaryState = getObservedFtVmState(getJsonString(observation, "primaryState"));
            String secondaryState = getObservedFtVmState(getJsonString(observation, "secondaryState"));
            if (primaryState != null) {
                response.setPrimaryVirtualMachineState(primaryState);
            }
            if (secondaryState != null) {
                response.setSecondaryVirtualMachineState(secondaryState);
            }
            return;
        }
        if ("colo_running".equalsIgnoreCase(protection.getProtectionState()) &&
                "mirroring".equalsIgnoreCase(protection.getTransportState())) {
            response.setProtectionState("error");
            response.setTransportState("unknown");
            response.setActiveSide("unknown");
            // Runtime freshness gates VM actions independently of the recorded failback fence.
            boolean completedFailbackFence = "complete".equals(failbackStage) && "primary".equalsIgnoreCase(protection.getActiveSide()) &&
                    "clear".equalsIgnoreCase(protection.getFencingState()) &&
                    StringUtils.isNotBlank(getDetailValue(primaryVmId, DETAIL_FT_PROTECTED_GENERATION)) &&
                    StringUtils.isBlank(getDetailValue(primaryVmId, DETAIL_FT_PROMOTED_GENERATION));
            response.setFencingState(completedFailbackFence ? "clear" : "unknown");
            response.setLastError(StringUtils.defaultIfBlank(blocker, FT_RUNTIME_OBSERVATION_UNAVAILABLE));
            response.setPrimaryVirtualMachineState("Unknown");
            response.setSecondaryVirtualMachineState("Unknown");
        }
    }

    private boolean isFreshFtRuntimeObservation(String value) {
        if (StringUtils.isBlank(value)) {
            return false;
        }
        try {
            Instant observed = OffsetDateTime.parse(value).toInstant();
            Instant now = Instant.now();
            long syncInterval = FtctlRuntimeStateSyncInterval.value();
            long maxAge = Math.max(15L, 3L * syncInterval);
            return !observed.isBefore(now.minusSeconds(maxAge)) && !observed.isAfter(now.plusSeconds(syncInterval));
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private String getObservedFtVmState(String state) {
        switch (StringUtils.trimToEmpty(state)) {
            case "running":
            case "idle":
            case "blocked":
                return "Running";
            case "paused":
                return "Paused";
            case "not-found":
            case "shut off":
                return "Stopped";
            case "unknown":
            case "unreachable":
                return "Unknown";
            default:
                return null;
        }
    }

    private void purgeLegacyProgressDetails(Long virtualMachineId) {
        if (virtualMachineId == null) {
            return;
        }
        for (String key : LEGACY_PROGRESS_DETAIL_KEYS) {
            removeVmDetail(virtualMachineId, key);
        }
    }

    private Integer parseIntegerDetail(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Boolean parseBooleanDetail(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        return Boolean.valueOf(value);
    }

    private boolean persistProtectionRuntimeState(UserVmVO userVm, FtctlStatusAnswer statusAnswer) {
        FtctlProtectionVO protection = findActiveProtectionForVm(userVm.getId());
        if (protection == null) {
            return false;
        }
        boolean changed = isProtectionRuntimeStateChanged(protection, statusAnswer);
        if (!changed) {
            return false;
        }
        if (statusAnswer.getMode() != null) {
            protection.setMode(statusAnswer.getMode());
        }
        if (statusAnswer.getAdminState() != null) {
            protection.setAdminState(statusAnswer.getAdminState());
        }
        if (statusAnswer.getProtectionState() != null) {
            protection.setProtectionState(statusAnswer.getProtectionState());
        }
        if (statusAnswer.getTransportState() != null) {
            protection.setTransportState(statusAnswer.getTransportState());
        }
        if (statusAnswer.getActiveSide() != null) {
            protection.setActiveSide(statusAnswer.getActiveSide());
        }
        if (statusAnswer.getFencingState() != null) {
            protection.setFencingState(statusAnswer.getFencingState());
        }
        if (statusAnswer.getLastError() != null) {
            protection.setLastError(statusAnswer.getLastError());
        }
        protection.markUpdated();
        ftctlProtectionDao.update(protection.getId(), protection);
        return true;
    }

    private boolean isProtectionRuntimeStateChanged(FtctlProtectionVO protection, FtctlStatusAnswer statusAnswer) {
        if (protection == null || statusAnswer == null) {
            return false;
        }
        return isChanged(protection.getMode(), statusAnswer.getMode()) ||
                isChanged(protection.getAdminState(), statusAnswer.getAdminState()) ||
                isChanged(protection.getProtectionState(), statusAnswer.getProtectionState()) ||
                isChanged(protection.getTransportState(), statusAnswer.getTransportState()) ||
                isChanged(protection.getActiveSide(), statusAnswer.getActiveSide()) ||
                isChanged(protection.getFencingState(), statusAnswer.getFencingState()) ||
                isChanged(protection.getLastError(), statusAnswer.getLastError());
    }

    private boolean isChanged(String existing, String incoming) {
        return incoming != null && !StringUtils.equals(existing, incoming);
    }

    private String resolveFtctlActionEventType(FtctlActionCommand.Action action) {
        if (action == null) {
            return EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE;
        }
        switch (action) {
            case PROTECT:
                return EventTypes.EVENT_FTCTL_PROTECTION_REGISTER;
            case PAUSE_PROTECTION:
                return EventTypes.EVENT_FTCTL_PROTECTION_PAUSE;
            case RESUME_PROTECTION:
                return EventTypes.EVENT_FTCTL_PROTECTION_RESUME;
            case FAILOVER:
            case FAILOVER_PREPARE:
                return EventTypes.EVENT_FTCTL_PROTECTION_FAILOVER;
            case FAILBACK:
                return EventTypes.EVENT_FTCTL_PROTECTION_FAILBACK;
            case FAILBACK_SYNC:
            case FAILBACK_FINALIZE:
            case FAILBACK_REPROTECT:
                return EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE;
            case UNPROTECT:
                return EventTypes.EVENT_FTCTL_PROTECTION_RELEASE;
            case FENCE_CONFIRM:
                return EventTypes.EVENT_FTCTL_PROTECTION_FENCE_CONFIRM;
            case FENCE_CLEAR:
                return EventTypes.EVENT_FTCTL_PROTECTION_FENCE_CLEAR;
            default:
                return EventTypes.EVENT_FTCTL_PROTECTION_STATE_UPDATE;
        }
    }

    private void publishFtctlEvent(UserVmVO userVm, String eventType, String description) {
        if (userVm == null || StringUtils.isBlank(eventType)) {
            return;
        }
        try {
            ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, userVm.getAccountId(), EventVO.LEVEL_INFO, eventType,
                    description, userVm.getId(), ApiCommandResourceType.VirtualMachine.toString(), 0);
        } catch (RuntimeException e) {
            logger.warn(String.format("Unable to publish FTCTL event %s for VM %s", eventType, userVm.getUuid()), e);
        }
    }

    private void syncFtctlContext(UserVmVO userVm, RegisterFtctlProtectionCmd cmd, StoragePoolVO targetStoragePool,
                                  String targetStorageScope, String backendMode, String secondaryTargetDir,
                                  String remoteNbdExportAddr, XcoloPortAllocation xcoloPortAllocation, FtctlIpmiFencingConfig ipmiFencingConfig,
                                  FtctlProtectionProvisioningContext provisioningContext, String remoteDrSshKeyFile) {
        Long localHostId = requireExecutionHostId(userVm);
        HostVO localHost = hostDao.findById(localHostId);
        if (localHost == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve local host for VM %s", userVm.getUuid()));
        }
        boolean remoteMoldDr = isRemoteMoldDr(cmd);
        HostVO peerHost = remoteMoldDr ? null : hostDao.findById(cmd.getPeerHostId());
        if (!remoteMoldDr && peerHost == null) {
            throw new CloudRuntimeException(String.format("Unable to resolve peer host for VM %s", userVm.getUuid()));
        }
        if (remoteMoldDr) {
            validateLocalFtctlHost(localHost, userVm);
        } else {
            validateFtctlHosts(localHost, peerHost, userVm);
        }

        FtctlSyncClusterCommand clusterCommand = new FtctlSyncClusterCommand();
        clusterCommand.setClusterName(buildClusterName(localHost, userVm));
        clusterCommand.setLocalHostId(String.valueOf(localHostId));
        clusterCommand.setLocalRole("primary");
        clusterCommand.setLocalManagementIp(resolveHostField(localHost, HOST_DETAIL_MANAGEMENT_IP, localHost.getPrivateIpAddress()));
        clusterCommand.setLocalLibvirtUri(resolveHostField(localHost, HOST_DETAIL_LIBVIRT_URI,
                String.format("qemu+ssh://%s/system", localHost.getPrivateIpAddress())));
        clusterCommand.setLocalBlockcopyIp(resolveHostField(localHost, HOST_DETAIL_BLOCKCOPY_IP, localHost.getPrivateIpAddress()));
        clusterCommand.setLocalXcoloControlIp(resolveHostField(localHost, HOST_DETAIL_XCOLO_CONTROL_IP, localHost.getPrivateIpAddress()));
        clusterCommand.setLocalXcoloDataIp(resolveHostField(localHost, HOST_DETAIL_XCOLO_DATA_IP, localHost.getPrivateIpAddress()));
        String peerLibvirtUri;
        if (remoteMoldDr) {
            String peerAddress = cmd.getRemotePeerHostAddress();
            String peerBlockcopyAddress = StringUtils.defaultIfBlank(cmd.getRemotePeerHostBlockcopyAddress(), peerAddress);
            peerLibvirtUri = resolveRemotePeerLibvirtUri(cmd);
            clusterCommand.setPeerHostId(cmd.getRemotePeerHostUuid());
            clusterCommand.setPeerRole("secondary");
            clusterCommand.setPeerManagementIp(peerAddress);
            clusterCommand.setPeerLibvirtUri(peerLibvirtUri);
            clusterCommand.setPeerBlockcopyIp(peerBlockcopyAddress);
            clusterCommand.setPeerXcoloControlIp(peerAddress);
            clusterCommand.setPeerXcoloDataIp(peerBlockcopyAddress);
        } else {
            clusterCommand.setPeerHostId(String.valueOf(cmd.getPeerHostId()));
            clusterCommand.setPeerRole("secondary");
            clusterCommand.setPeerManagementIp(resolveHostField(peerHost, HOST_DETAIL_MANAGEMENT_IP, peerHost.getPrivateIpAddress()));
            peerLibvirtUri = resolveHostField(peerHost, HOST_DETAIL_LIBVIRT_URI,
                    String.format("qemu+ssh://%s/system", peerHost.getPrivateIpAddress()));
            clusterCommand.setPeerLibvirtUri(peerLibvirtUri);
            clusterCommand.setPeerBlockcopyIp(resolveHostField(peerHost, HOST_DETAIL_BLOCKCOPY_IP, peerHost.getPrivateIpAddress()));
            clusterCommand.setPeerXcoloControlIp(resolveHostField(peerHost, HOST_DETAIL_XCOLO_CONTROL_IP, peerHost.getPrivateIpAddress()));
            clusterCommand.setPeerXcoloDataIp(resolveHostField(peerHost, HOST_DETAIL_XCOLO_DATA_IP, peerHost.getPrivateIpAddress()));
        }

        FtctlSyncProfileCommand profileCommand = new FtctlSyncProfileCommand(userVm.getInstanceName(), cmd.getMode(), peerLibvirtUri);
        profileCommand.setProfileName(userVm.getUuid());
        profileCommand.setBackendMode(backendMode);
        profileCommand.setProvisioningBackend(provisioningContext.getProvisioningBackend());
        profileCommand.setProvisioningState(provisioningContext.getProvisioningState());
        profileCommand.setTargetStorageScope(targetStorageScope);
        if (targetStoragePool != null) {
            profileCommand.setTargetStoragePoolId(targetStoragePool.getUuid());
            profileCommand.setTargetStoragePoolName(targetStoragePool.getName());
            profileCommand.setTargetStoragePoolPath(targetStoragePool.getPath());
            if (targetStoragePool.getPoolType() != null) {
                profileCommand.setTargetStoragePoolType(targetStoragePool.getPoolType().name());
            }
        } else if (remoteMoldDr) {
            profileCommand.setTargetStoragePoolId(cmd.getRemoteTargetStoragePoolUuid());
            profileCommand.setTargetStoragePoolName(cmd.getRemoteTargetStoragePoolName());
            profileCommand.setTargetStoragePoolPath(cmd.getRemoteTargetStoragePoolPath());
            profileCommand.setTargetStoragePoolType(cmd.getRemoteTargetStoragePoolType());
        }
        String diskMap = provisioningContext.getDiskMap();
        validateCloudManagedDiskMap(provisioningContext, backendMode, diskMap);
        profileCommand.setDiskMap(diskMap);
        profileCommand.setSecondaryVmName(provisioningContext.getSecondaryVmName());
        profileCommand.setFencingPolicy(cmd.getFencingPolicy());
        profileCommand.setSecondaryTargetDir(secondaryTargetDir);
        profileCommand.setSecondarySshKeyFile(remoteDrSshKeyFile);
        profileCommand.setRemoteNbdExportAddr(remoteNbdExportAddr);
        if (xcoloPortAllocation != null && xcoloPortAllocation.enabled) {
            profileCommand.setXcoloProxyEndpoint(xcoloPortAllocation.proxyEndpoint);
            profileCommand.setXcoloNbdEndpoint(xcoloPortAllocation.nbdEndpoint);
            profileCommand.setXcoloMigrateUri(xcoloPortAllocation.migrateUri);
            profileCommand.setXcoloMirrorPort(String.valueOf(xcoloPortAllocation.mirrorPort));
            profileCommand.setXcoloComparePort(String.valueOf(xcoloPortAllocation.comparePort));
            profileCommand.setXcoloCompareLocalPort(String.valueOf(xcoloPortAllocation.compareLocalPort));
            profileCommand.setXcoloCompareOutPort(String.valueOf(xcoloPortAllocation.compareOutPort));
            profileCommand.setXcoloControlPort(String.valueOf(xcoloPortAllocation.controlPort));
        }
        if (ipmiFencingConfig != null) {
            ipmiFencingConfig.applyTo(profileCommand);
        }

        executeSyncCommand(localHostId, clusterCommand, "cluster");
        executeSyncCommand(localHostId, profileCommand, "profile");
    }

    private void validateCloudManagedDiskMap(FtctlProtectionProvisioningContext provisioningContext, String backendMode, String diskMap) {
        if (provisioningContext == null ||
                !FtctlProtectionProvisioningService.BACKEND_CLOUD_MANAGED.equalsIgnoreCase(provisioningContext.getProvisioningBackend())) {
            return;
        }
        if (StringUtils.isBlank(diskMap) || "auto".equalsIgnoreCase(StringUtils.trim(diskMap))) {
            throw new CloudRuntimeException("FTCTL cloud-managed provisioning requires an explicit disk map");
        }
        String[] entries = StringUtils.split(diskMap, ';');
        if (entries == null || entries.length == 0) {
            throw new CloudRuntimeException("FTCTL cloud-managed provisioning resolved an empty disk map");
        }
        for (String entry : entries) {
            String[] parts = StringUtils.split(entry, "=", 2);
            if (parts == null || parts.length != 2 || StringUtils.isAnyBlank(parts[0], parts[1])) {
                throw new CloudRuntimeException(String.format("FTCTL cloud-managed provisioning resolved an invalid disk map entry: %s", entry));
            }
            if ("remote-nbd".equalsIgnoreCase(backendMode) && !StringUtils.startsWith(parts[1], "/")) {
                throw new CloudRuntimeException(String.format("FTCTL cloud-managed remote-nbd target %s must use an absolute Cloud-managed path: %s", parts[0], parts[1]));
            }
        }
    }

    private void executeSyncCommand(Long hostId, com.cloud.agent.api.Command command, String syncType) {
        try {
            sendFtctlSyncWithLockRetry(hostId, command, syncType);
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException(String.format("Unable to execute FTCTL %s sync on host %s", syncType, hostId), e);
        }
    }

    private FtctlSyncAnswer sendFtctlSyncWithLockRetry(Long hostId, com.cloud.agent.api.Command command, String syncType)
            throws AgentUnavailableException, OperationTimedoutException {
        long deadline = System.currentTimeMillis() + FTCTL_ACTION_LOCK_RETRY_TIMEOUT_MILLIS;
        int attempt = 0;
        while (true) {
            attempt++;
            Answer answer = agentManager.send(hostId, command);
            if (!(answer instanceof FtctlSyncAnswer)) {
                throw new CloudRuntimeException(String.format("Unexpected FTCTL %s sync answer type on host %s", syncType, hostId));
            }
            FtctlSyncAnswer syncAnswer = (FtctlSyncAnswer) answer;
            if (syncAnswer.getResult()) {
                if (attempt > 1) {
                    logger.info(String.format("FTCTL %s sync on host %s succeeded after %s lock retry attempt(s)",
                            syncType, hostId, attempt - 1));
                }
                return syncAnswer;
            }
            if (!isRetryableFtctlLock(syncAnswer)) {
                throw new CloudRuntimeException(String.format("FTCTL %s sync failed on host %s: %s",
                        syncType, hostId, syncAnswer.getDetails()));
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new CloudRuntimeException(String.format("FTCTL %s sync on host %s remained locked after %s ms: %s",
                        syncType, hostId, FTCTL_ACTION_LOCK_RETRY_TIMEOUT_MILLIS, syncAnswer.getDetails()));
            }
            logger.info(String.format("FTCTL %s sync on host %s is locked by another ftctl process; retrying in %s ms",
                    syncType, hostId, FTCTL_ACTION_LOCK_RETRY_INTERVAL_MILLIS));
            sleepBeforeFtctlLockRetry(syncType, hostId);
        }
    }

    private void sleepBeforeFtctlLockRetry(String syncType, Long hostId) {
        try {
            Thread.sleep(FTCTL_ACTION_LOCK_RETRY_INTERVAL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CloudRuntimeException(String.format("Interrupted while waiting to retry FTCTL %s sync on host %s",
                    syncType, hostId), e);
        }
    }

    private boolean isRetryableFtctlLock(FtctlSyncAnswer syncAnswer) {
        if (syncAnswer == null) {
            return false;
        }
        if (Integer.valueOf(FTCTL_ACTION_LOCK_EXIT_CODE).equals(syncAnswer.getExitCode())) {
            return true;
        }
        if ("locked".equalsIgnoreCase(StringUtils.trimToEmpty(syncAnswer.getFtctlResult()))) {
            return true;
        }
        String details = StringUtils.defaultString(syncAnswer.getDetails());
        String output = StringUtils.defaultString(syncAnswer.getOutput());
        return details.contains("\"result\":\"locked\"") || output.contains("\"result\":\"locked\"");
    }

    private String buildClusterName(HostVO localHost, UserVmVO userVm) {
        if (localHost != null && localHost.getClusterId() > 0) {
            return String.format("cluster-%s", localHost.getClusterId());
        }
        if (userVm.getDataCenterId() > 0) {
            return String.format("zone-%s", userVm.getDataCenterId());
        }
        return "ftctl-cluster";
    }

    private String resolveHostField(HostVO host, String key, String fallback) {
        if (host == null) {
            return fallback;
        }
        DetailVO detail = hostDetailsDao.findDetail(host.getId(), key);
        if (detail != null && detail.getValue() != null && !detail.getValue().isBlank()) {
            return detail.getValue();
        }
        return fallback;
    }

    private void validateFtctlHosts(HostVO localHost, HostVO peerHost, UserVmVO userVm) {
        if (localHost.getId() == peerHost.getId()) {
            throw new CloudRuntimeException(String.format("FTCTL peer host must differ from execution host for VM %s", userVm.getUuid()));
        }
        validateLocalFtctlHost(localHost, userVm);
        if (localHost.getType() != Host.Type.Routing || peerHost.getType() != Host.Type.Routing) {
            throw new CloudRuntimeException(String.format("FTCTL requires routing hosts for VM %s", userVm.getUuid()));
        }
        if (!"KVM".equalsIgnoreCase(String.valueOf(peerHost.getHypervisorType()))) {
            throw new CloudRuntimeException(String.format("FTCTL requires KVM hosts for VM %s", userVm.getUuid()));
        }
    }

    private void validateLocalFtctlHost(HostVO localHost, UserVmVO userVm) {
        if (localHost.getType() != Host.Type.Routing) {
            throw new CloudRuntimeException(String.format("FTCTL requires a routing execution host for VM %s", userVm.getUuid()));
        }
        if (!"KVM".equalsIgnoreCase(String.valueOf(localHost.getHypervisorType()))) {
            throw new CloudRuntimeException(String.format("FTCTL requires a KVM execution host for VM %s", userVm.getUuid()));
        }
    }

    private FtctlIpmiFencingConfig resolveIpmiFencingConfig(UserVmVO userVm, RegisterFtctlProtectionCmd cmd) {
        if (!FENCING_POLICY_IPMI.equalsIgnoreCase(StringUtils.trimToEmpty(cmd.getFencingPolicy()))) {
            return null;
        }
        Long localHostId = requireExecutionHostId(userVm);
        FtctlIpmiEndpoint primary = resolveIpmiEndpoint(localHostId, "primary");
        FtctlIpmiEndpoint secondary;
        if (isRemoteMoldDr(cmd)) {
            secondary = unknownIpmiEndpoint();
        } else {
            Long peerHostId = cmd.getPeerHostId();
            if (peerHostId == null) {
                throw new CloudRuntimeException("FTCTL IPMI fencing requires a peer host");
            }
            secondary = resolveIpmiEndpoint(peerHostId, "peer");
        }
        return new FtctlIpmiFencingConfig(primary, secondary);
    }

    private FtctlIpmiEndpoint resolveIpmiEndpoint(Long hostId, String role) {
        OutOfBandManagement oobm = hostId == null ? null : outOfBandManagementDao.findByHost(hostId);
        if (oobm == null) {
            logger.warn(String.format("FTCTL IPMI fencing has no OOBM configuration on %s host %s; recording IPMI UNKNOWN", role, hostId));
            return unknownIpmiEndpoint();
        }
        if (!oobm.isEnabled()) {
            logger.warn(String.format("FTCTL IPMI fencing has disabled OOBM on %s host %s; recording IPMI UNKNOWN", role, hostId));
            return unknownIpmiEndpoint();
        }
        if (!OOBM_DRIVER_IPMITOOL.equalsIgnoreCase(StringUtils.trimToEmpty(oobm.getDriver()))) {
            logger.warn(String.format("FTCTL IPMI fencing requires ipmitool OOBM driver on %s host %s; recording IPMI UNKNOWN", role, hostId));
            return unknownIpmiEndpoint();
        }
        if (StringUtils.isAnyBlank(oobm.getAddress(), oobm.getUsername(), oobm.getPassword())) {
            logger.warn(String.format("FTCTL IPMI fencing has incomplete OOBM address, username, or password on %s host %s; recording IPMI UNKNOWN",
                    role, hostId));
            return unknownIpmiEndpoint();
        }
        return new FtctlIpmiEndpoint(
                oobm.getAddress(),
                StringUtils.trimToNull(oobm.getPort()),
                oobm.getUsername(),
                oobm.getPassword(),
                DEFAULT_IPMI_INTERFACE);
    }

    private FtctlIpmiEndpoint unknownIpmiEndpoint() {
        return new FtctlIpmiEndpoint("UNKNOWN", null, "", "", DEFAULT_IPMI_INTERFACE);
    }

    private void persistIpmiFencingDetails(Long virtualMachineId, FtctlIpmiFencingConfig config) {
        putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_PRIMARY_HOST, config.primary.host);
        putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_SECONDARY_HOST, config.secondary.host);
        if (config.primary.port != null) {
            putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_PRIMARY_PORT, config.primary.port);
        }
        if (config.secondary.port != null) {
            putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_SECONDARY_PORT, config.secondary.port);
        }
        putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_PRIMARY_USER, config.primary.user);
        putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_SECONDARY_USER, config.secondary.user);
        putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_PRIMARY_INTERFACE, config.primary.ipmiInterface);
        putVmDetail(virtualMachineId, DETAIL_FENCING_IPMI_SECONDARY_INTERFACE, config.secondary.ipmiInterface);
    }

    private static class FtctlIpmiFencingConfig {
        private final FtctlIpmiEndpoint primary;
        private final FtctlIpmiEndpoint secondary;

        private FtctlIpmiFencingConfig(FtctlIpmiEndpoint primary, FtctlIpmiEndpoint secondary) {
            this.primary = primary;
            this.secondary = secondary;
        }

        private void applyTo(FtctlSyncProfileCommand command) {
            command.setFencingIpmiPrimaryHost(primary.host);
            command.setFencingIpmiPrimaryPort(primary.port);
            command.setFencingIpmiPrimaryUser(primary.user);
            command.setFencingIpmiPrimaryPassword(primary.password);
            command.setFencingIpmiPrimaryInterface(primary.ipmiInterface);
            command.setFencingIpmiSecondaryHost(secondary.host);
            command.setFencingIpmiSecondaryPort(secondary.port);
            command.setFencingIpmiSecondaryUser(secondary.user);
            command.setFencingIpmiSecondaryPassword(secondary.password);
            command.setFencingIpmiSecondaryInterface(secondary.ipmiInterface);
        }
    }

    private static class FtctlIpmiEndpoint {
        private final String host;
        private final String port;
        private final String user;
        private final String password;
        private final String ipmiInterface;

        private FtctlIpmiEndpoint(String host, String port, String user, String password, String ipmiInterface) {
            this.host = host;
            this.port = port;
            this.user = user;
            this.password = password;
            this.ipmiInterface = ipmiInterface;
        }
    }

    private static final class RemoteMoldCredentials {
        private final String apiUrl;
        private final String apiKey;
        private final String secretKey;

        private RemoteMoldCredentials(String apiUrl, String apiKey, String secretKey) {
            this.apiUrl = apiUrl;
            this.apiKey = apiKey;
            this.secretKey = secretKey;
        }
    }

    private static final class FailbackTargetContext {
        private final String targetMoldType;
        private final RemoteMoldCredentials remoteMoldCredentials;
        private final RemoteMoldCredentials targetMoldCredentials;

        private FailbackTargetContext(String targetMoldType, RemoteMoldCredentials remoteMoldCredentials,
                                      RemoteMoldCredentials targetMoldCredentials) {
            this.targetMoldType = targetMoldType;
            this.remoteMoldCredentials = remoteMoldCredentials;
            this.targetMoldCredentials = targetMoldCredentials;
        }
    }

    private static final class FailbackOperationContext {
        private final String sessionUuid;
        private final FailbackTargetContext targetContext;
        private final long createdAtMillis;
        private final long expiresAtMillis;
        private volatile long lastAccessMillis;

        private FailbackOperationContext(FailbackTargetContext targetContext) {
            long now = System.currentTimeMillis();
            this.sessionUuid = UUID.randomUUID().toString();
            this.targetContext = targetContext;
            this.createdAtMillis = now;
            this.lastAccessMillis = now;
            this.expiresAtMillis = now + CLOUD_MANAGED_FAILBACK_CONTEXT_TTL_MILLIS;
        }

        private void touch() {
            this.lastAccessMillis = System.currentTimeMillis();
        }

        private boolean isExpired() {
            return System.currentTimeMillis() > expiresAtMillis;
        }
    }

    private static final class RemoteReplicaResources {
        private String vmId;
        private String name;
        private String instanceName;
        private String state;
        private String hostId;
        private String hostName;
        private String stateUpdated;
        private String diskMap;
        private final List<RemoteReplicaVolume> volumes = new ArrayList<>();
    }

    private static final class RemoteReplicaVolume {
        private String id;
        private String name;
        private String path;
        private String state;
        private String diskLabel;
        private String sourceVolumeId;
        private String sourceDiskTarget;
    }

    private List<FtctlEventResponse> parseEvents(String itemsJson) {
        List<FtctlEventResponse> events = new ArrayList<>();
        if (itemsJson == null || itemsJson.isBlank()) {
            return events;
        }
        try {
            JsonElement element = JsonParser.parseString(itemsJson);
            if (!element.isJsonArray()) {
                return events;
            }
            JsonArray array = element.getAsJsonArray();
            for (JsonElement entry : array) {
                if (!entry.isJsonObject()) {
                    continue;
                }
                JsonObject object = entry.getAsJsonObject();
                FtctlEventResponse response = new FtctlEventResponse();
                response.setObjectName("ftctlevent");
                response.setTimestamp(getJsonString(object, "ts"));
                response.setScanId(getJsonString(object, "scan_id"));
                response.setVmName(getJsonString(object, "vm"));
                response.setStage(getJsonString(object, "stage"));
                response.setEvent(getJsonString(object, "event"));
                response.setResult(getJsonString(object, "result"));
                response.setRc(getJsonInteger(object, "rc"));
                response.setDetails(object.has("details") && object.get("details").isJsonObject()
                        ? object.getAsJsonObject("details").toString() : null);
                events.add(response);
            }
        } catch (RuntimeException ignored) {
            // Keep empty list when events payload cannot be parsed.
        }
        return events;
    }

    private JsonObject findLatestProgress(List<FtctlEventResponse> events) {
        if (events == null || events.isEmpty()) {
            return null;
        }
        for (int i = events.size() - 1; i >= 0; i--) {
            FtctlEventResponse event = events.get(i);
            if (!isProgressEvent(event)) {
                continue;
            }
            JsonObject progress = parseProgressDetails(event);
            if (progress != null && progress.has("percent")) {
                return progress;
            }
        }
        return null;
    }

    private FtctlEventResponse findLatestEvent(List<FtctlEventResponse> events, String eventName) {
        if (events == null || events.isEmpty() || StringUtils.isBlank(eventName)) {
            return null;
        }
        String normalizedEventName = StringUtils.lowerCase(eventName, Locale.ROOT);
        for (int i = events.size() - 1; i >= 0; i--) {
            FtctlEventResponse event = events.get(i);
            if (event != null && normalizedEventName.equals(StringUtils.lowerCase(event.getEvent(), Locale.ROOT))) {
                return event;
            }
        }
        return null;
    }

    private boolean isProgressEvent(FtctlEventResponse event) {
        if (event == null || StringUtils.isBlank(event.getEvent())) {
            return false;
        }
        String eventName = StringUtils.lowerCase(event.getEvent(), Locale.ROOT);
        return "blockcopy.progress".equals(eventName) || "reverse_sync.progress".equals(eventName);
    }

    private JsonObject parseProgressDetails(FtctlEventResponse event) {
        JsonObject details = parseJsonObject(event.getDetails());
        if (details == null) {
            return null;
        }
        JsonObject progress = details.deepCopy();
        if (!progress.has("direction") || progress.get("direction").isJsonNull()) {
            progress.addProperty("direction", "reverse_sync.progress".equals(StringUtils.lowerCase(event.getEvent(), Locale.ROOT))
                    ? "reverse" : "forward");
        }
        if ((!progress.has("updated") || progress.get("updated").isJsonNull()) && StringUtils.isNotBlank(event.getTimestamp())) {
            progress.addProperty("updated", event.getTimestamp());
        }
        if ((!progress.has("stage") || progress.get("stage").isJsonNull()) && StringUtils.isNotBlank(event.getStage())) {
            progress.addProperty("stage", event.getStage());
        }
        return progress;
    }

    private JsonObject parseJsonObject(String json) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            JsonElement element = JsonParser.parseString(json);
            return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private JsonObject parseFirstJsonObject(String output) {
        if (StringUtils.isBlank(output)) {
            return null;
        }
        String trimmed = output.trim();
        JsonObject object = parseJsonObject(trimmed);
        if (object != null) {
            return object;
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return parseJsonObject(trimmed.substring(start, end + 1));
        }
        return null;
    }

    private void applyLatestProgress(FtctlEventsResponse response, JsonObject latestProgress) {
        if (response == null || latestProgress == null) {
            return;
        }
        response.setLatestProgress(latestProgress.toString());
        response.setSyncProgressJson(latestProgress.toString());
        response.setSyncProgressPercent(getJsonDouble(latestProgress, "percent"));
        response.setSyncCopiedBytes(getJsonLong(latestProgress, "copied_bytes"));
        response.setSyncTotalBytes(getJsonLong(latestProgress, "total_bytes"));
        response.setSyncReady(getJsonBoolean(latestProgress, "ready"));
        response.setSyncDirection(getJsonString(latestProgress, "direction"));
        response.setSyncUpdated(getJsonString(latestProgress, "updated"));
    }

    private String getJsonString(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        return object.get(key).getAsString();
    }

    private Integer getJsonInteger(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        try {
            return object.get(key).getAsInt();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Integer getJsonIntegerOrDefault(JsonObject object, String key, Integer defaultValue) {
        Integer value = getJsonInteger(object, key);
        return value != null ? value : defaultValue;
    }

    private Long getJsonLong(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        try {
            return object.get(key).getAsLong();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Double getJsonDouble(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        try {
            return object.get(key).getAsDouble();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Boolean getJsonBoolean(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        try {
            return object.get(key).getAsBoolean();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Boolean getJsonBooleanOrDefault(JsonObject object, String key, Boolean defaultValue) {
        Boolean value = getJsonBoolean(object, key);
        return value != null ? value : defaultValue;
    }

    @Override
    public List<Class<?>> getCommands() {
        List<Class<?>> cmdList = new ArrayList<>();
        if (!FtctlServiceEnabled.value()) {
            return cmdList;
        }
        cmdList.add(GetFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.GetFtctlRetentionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.UpdateFtctlRetentionCmd.class);
        cmdList.add(RegisterFtctlProtectionCmd.class);
        cmdList.add(ValidateFtctlRemoteMoldConnectionCmd.class);
        cmdList.add(ListFtctlRemoteMoldHostsCmd.class);
        cmdList.add(ListFtctlRemoteMoldNetworksCmd.class);
        cmdList.add(ListFtctlRemoteMoldStoragePoolsCmd.class);
        cmdList.add(PrepareFtctlDrReplicaResourcesCmd.class);
        cmdList.add(PrepareFtctlDrRemoteSshAccessCmd.class);
        cmdList.add(InstallFtctlDrRemoteSshKeyCmd.class);
        cmdList.add(GetFtctlCheckCmd.class);
        cmdList.add(GetFtctlEventsCmd.class);
        cmdList.add(GetFtctlHealthCmd.class);
        cmdList.add(ExecuteFtctlDrSiteAgentCommandCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.PauseFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ResumeFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.FailoverFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.RecoverFtctlGuestCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ColdRecoverFtctlGuestCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.PlannedStopFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.RelocateFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.PlannedSwitchoverFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.PlannedStandbyFtctlMaintenanceCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.GetFtctlChangePlanCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ExecuteFtctlChangePlanCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ExecuteFtctlShapePlanCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.RestoreFtctlSnapshotVolumeCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.RestoreFtctlMemorySnapshotCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ApproveFtctlSnapshotPolicyCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.host.PrepareForFtctlHostMaintenanceCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.FailbackFtctlProtectionCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ConfirmFtctlFenceCmd.class);
        cmdList.add(org.apache.cloudstack.api.command.admin.ftctl.ClearFtctlFenceCmd.class);
        cmdList.add(ReleaseFtctlProtectionCmd.class);
        cmdList.add(ReleaseFtctlDrReplicaProtectionCmd.class);
        cmdList.add(AdoptFtctlDrReplicaCmd.class);
        cmdList.add(FailbackFtctlDrReplicaCmd.class);
        return cmdList;
    }

    @Override
    public String getConfigComponentName() {
        return FtctlService.class.getSimpleName();
    }

    @Override
    public ConfigKey<?>[] getConfigKeys() {
        return new ConfigKey<?>[] {
                FtctlServiceEnabled,
                FtctlRuntimeStateSyncEnabled,
                FtctlRuntimeStateSyncInterval,
                FtctlCloudManagedFailoverMonitorEnabled,
                FtctlCloudManagedFailoverMonitorInterval,
                FtctlCloudManagedFailoverConfirmations,
                FtctlCloudManagedFailoverStartEnabled
        };
    }

    private static final class CloudManagedFailoverSignal {
        private final boolean candidate;
        private final String reason;

        private CloudManagedFailoverSignal(boolean candidate, String reason) {
            this.candidate = candidate;
            this.reason = reason;
        }
    }

    private static final class CloudManagedFencingDecision {
        private final boolean fenced;
        private final String result;
        private final String reason;

        private CloudManagedFencingDecision(boolean fenced, String result, String reason) {
            this.fenced = fenced;
            this.result = result;
            this.reason = reason;
        }
    }

    private static final class FtctlActionLockedException extends CloudRuntimeException {
        private final FtctlActionAnswer actionAnswer;

        private FtctlActionLockedException(String message, FtctlActionAnswer actionAnswer) {
            super(message);
            this.actionAnswer = actionAnswer;
        }

        private FtctlActionAnswer getActionAnswer() {
            return actionAnswer;
        }
    }
}
