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
package org.apache.cloudstack.backup;

import com.cloud.agent.AgentManager;
import com.google.gson.Gson;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;
import com.cloud.exception.AgentUnavailableException;
import com.cloud.exception.OperationTimedoutException;
import com.cloud.dc.dao.ClusterDao;
import com.cloud.host.Host;
import com.cloud.host.HostVO;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor;
import com.cloud.offering.DiskOffering;
import com.cloud.resource.ResourceManager;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.ScopeType;
import com.cloud.storage.Storage;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeApiServiceImpl;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.SnapshotDao;
import com.cloud.storage.dao.SnapshotDetailsDao;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.user.User;
import com.cloud.user.Account;
import com.cloud.user.AccountService;
import com.cloud.utils.Pair;
import com.cloud.utils.Ternary;
import com.cloud.utils.component.AdapterBase;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.event.ActionEventUtils;
import com.cloud.event.EventTypes;
import com.cloud.event.EventVO;
import com.cloud.event.dao.EventDao;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.snapshot.VMSnapshot;
import com.cloud.vm.snapshot.VMSnapshotDetailsVO;
import com.cloud.vm.snapshot.VMSnapshotVO;
import com.cloud.vm.snapshot.dao.VMSnapshotDao;
import com.cloud.vm.snapshot.dao.VMSnapshotDetailsDao;
import org.apache.cloudstack.api.response.BackupStagingInfoResponse;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.apache.cloudstack.storage.datastore.db.SnapshotDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.to.PrimaryDataStoreTO;
import org.apache.cloudstack.backup.commvault.AblestackCommvaultClient;
import org.apache.cloudstack.backup.commvault.CommvaultChainRetention;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupDetailsDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDetailsDao;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.Configurable;
import org.apache.cloudstack.framework.config.dao.ConfigurationDao;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.LogManager;
import org.apache.xml.utils.URI;
import org.json.JSONException;
import org.json.JSONObject;
import java.net.URISyntaxException;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.Collections;
import java.util.Comparator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import javax.inject.Inject;

import static org.apache.cloudstack.backup.BackupManager.KvmBackupChainSize;
import static org.apache.cloudstack.backup.BackupManager.BackupDataOperationTimeout;
import static org.apache.cloudstack.backup.BackupManager.BackupQosBandwidthLimitMbps;
import static org.apache.cloudstack.backup.BackupManager.KvmIncrementalBackup;

public class AblestackCommvaultBackupProvider extends AdapterBase implements BackupProvider, Configurable, AblestackBackupOfferingLifecycle {
    @Inject private BackupVolumeAllocationService backupVolumeAllocationService;
    @Inject private com.cloud.hypervisor.dao.HypervisorCapabilitiesDao hypervisorCapabilitiesDao;
    @Inject private com.cloud.vm.dao.VMInstanceDetailsDao vmInstanceDetailsDao;

    private static final Logger LOG = LogManager.getLogger(AblestackCommvaultBackupProvider.class);
    private final ThreadLocal<Boolean> detachedRestoreStart = ThreadLocal.withInitial(() -> false);
    private final Map<String, String> primaryCopyIdsByStoragePolicy = new ConcurrentHashMap<>();
    private final Map<Long, CachedClient> clientsByZone = new ConcurrentHashMap<>();
    private static final String BACKUP_TYPE_FULL = "FULL";
    private static final String BACKUP_TYPE_INCREMENTAL = "INCREMENTAL";
    private static final String BACKUP_ENGINE_QCOW2 = "QCOW2";
    private static final String BACKUP_ENGINE_RBD_DIFF = "RBD_DIFF";
    private static final String MANAGED_BACKUP_SET_PREFIX = "commvault.managed.backupset.";
    private static final long COMMVAULT_INSTALL_JOB_POLL_INTERVAL_MS = TimeUnit.SECONDS.toMillis(30);
    private static final long COMMVAULT_INSTALL_JOB_WAIT_TIMEOUT_MS = TimeUnit.HOURS.toMillis(12);
    private static final String DETAIL_CHECKPOINT_NAME = "commvault.checkpoint.name";
    private static final String DETAIL_CHECKPOINT_PATH = "commvault.checkpoint.path";
    private static final String DETAIL_CHECKPOINT_XML = "commvault.checkpoint.xml";
    private static final String DETAIL_PARENT_BACKUP_UUID = "commvault.parent.backup.uuid";
    private static final String DETAIL_PARENT_BACKUP_PATH = "commvault.parent.backup.path";
    private static final String DETAIL_PARENT_CHECKPOINT_NAME = "commvault.parent.checkpoint.name";
    private static final String DETAIL_PARENT_CHECKPOINT_PATH = "commvault.parent.checkpoint.path";
    private static final String DETAIL_BACKUP_ENGINE = "commvault.backup.engine";
    private static final String DETAIL_RBD_DISK_PATHS = "commvault.rbd.disk.paths";
    private static final String BACKUP_TRACE = AblestackBackupFrameworkUtils.buildTracePrefix("commvault", AblestackBackupFrameworkUtils.OPERATION_BACKUP);
    private static final String RESTORE_TRACE = AblestackBackupFrameworkUtils.buildTracePrefix("commvault", AblestackBackupFrameworkUtils.OPERATION_RESTORE);
    private static final String DETAIL_STAGE_HOST = "commvault.stage.host";
    private static final String DETAIL_BACKUPSET_HOST = "commvault.backupset.host";
    private static final String DETAIL_RESTORE_SOURCE_PATHS = "commvault.restore.source.paths";
    private static final String DETAIL_CHAIN_SEALED = "commvault.chain.sealed";
    private static final String DETAIL_CHAIN_SEAL_REASON = "commvault.chain.seal.reason";
    private static final String DETAIL_FALLBACK_VOLUME_UUIDS = "commvault.fallback.volume.uuids";
    private static final String DETAIL_ERROR_REASON = "commvault.error.reason";
    private static final String DETAIL_FAILURE_PHASE = "commvault.failure.phase";
    private static final String DETAIL_FAILURE_REASON = "commvault.failure.reason";
    private static final String ERROR_REASON_METADATA_FINALIZE = "metadata-finalize";
    private static final String COMMVAULT_PERMANENT_INSTALL_FAILURE_MESSAGE = "Commvault backup agent automatic installation cannot continue because required install media is missing in the Commvault Software Cache.";
    private static final int BASE_MAJOR = 11;
    private static final int BASE_FR = 44;
    private static final int BASE_MT = 20;
    private static final Pattern VERSION_PATTERN = Pattern.compile("^(\\d+)\\s*SP\\s*(\\d+)\\.(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final long BACKING_UP_SYNC_GRACE_PERIOD_MS = 24L * 60L * 60L * 1000L;

    public ConfigKey<String> CommvaultUrl = new ConfigKey<>("Advanced", String.class,
            "backup.plugin.commvault.url", "https://localhost/commandcenter/api",
            "Commvault Command Center API URL.", true, ConfigKey.Scope.Zone);

    private ConfigKey<String> CommvaultUsername = new ConfigKey<>("Advanced", String.class,
            "backup.plugin.commvault.username", "admin",
            "Commvault Command Center API username.", true, ConfigKey.Scope.Zone);

    private ConfigKey<String> CommvaultPassword = new ConfigKey<>("Secure", String.class,
            "backup.plugin.commvault.password", "password",
            "Commvault Command Center API password.", true, ConfigKey.Scope.Zone);

    private ConfigKey<Boolean> CommvaultValidateSSLSecurity = new ConfigKey<>("Advanced", Boolean.class,
            "backup.plugin.commvault.validate.ssl", "false",
            "Validate the SSL certificate when connecting to Commvault Command Center API service.", true, ConfigKey.Scope.Zone);

    private ConfigKey<Integer> CommvaultApiRequestTimeout = new ConfigKey<>("Advanced", Integer.class,
            "backup.plugin.commvault.request.timeout", "300",
            "Commvault Command Center API request timeout in seconds.", true, ConfigKey.Scope.Zone);

    @Inject
    private BackupDeletionService backupDeletionService;

    @Inject
    private BackupDao backupDao;

    @Inject
    private ThirdPartyBackupStagingService thirdPartyBackupStagingService;
    @Inject
    private ThirdPartyBackupVolumeService thirdPartyBackupVolumeService;

    @Inject
    private BackupDetailsDao backupDetailsDao;

    @Inject
    private BackupOfferingDao backupOfferingDao;

    @Inject
    private BackupOfferingDetailsDao backupOfferingDetailsDao;

    @Inject
    private HostDao hostDao;

    @Inject
    private ClusterDao clusterDao;

    @Inject
    private VolumeDao volumeDao;

    @Inject
    private SnapshotDao snapshotDao;
    @Inject
    private SnapshotDetailsDao snapshotDetailsDao;

    @Inject
    private SnapshotDataStoreDao snapshotStoreDao;

    @Inject
    private StoragePoolHostDao storagePoolHostDao;

    @Inject
    private VMInstanceDao vmInstanceDao;

    @Inject
    private AccountService accountService;

    @Inject
    DataStoreManager dataStoreMgr;

    @Inject
    private AgentManager agentManager;

    @Inject
    private VMSnapshotDao vmSnapshotDao;

    @Inject
    private VMSnapshotDetailsDao vmSnapshotDetailsDao;

    @Inject
    private PrimaryDataStoreDao primaryDataStoreDao;

    @Inject
    private ConfigurationDao configDao;

    @Inject
    private BackupManager backupManager;

    @Inject
    ResourceManager resourceManager;

    @Inject
    private DiskOfferingDao diskOfferingDao;

    @Inject
    private EventDao eventDao;


    private Long getClusterIdFromRootVolume(VirtualMachine vm) {
        VolumeVO rootVolume = volumeDao.getInstanceRootVolume(vm.getId());
        if (rootVolume != null) {
            StoragePoolVO rootDiskPool = primaryDataStoreDao.findById(rootVolume.getPoolId());
            if (rootDiskPool != null && rootDiskPool.getClusterId() != null) {
                return rootDiskPool.getClusterId();
            }
        }

        if (vm.getHostId() != null) {
            HostVO host = hostDao.findById(vm.getHostId());
            if (host != null && host.getClusterId() != null) {
                return host.getClusterId();
            }
        }

        if (vm.getLastHostId() != null) {
            HostVO host = hostDao.findById(vm.getLastHostId());
            if (host != null) {
                return host.getClusterId();
            }
        }

        return null;
    }

    protected Host getVMHypervisorHost(VirtualMachine vm) {
        Long hostId = vm.getLastHostId();
        Long clusterId = null;

        if (hostId != null) {
            Host host = hostDao.findById(hostId);
            if (host.getStatus() == Status.Up) {
                return host;
            }
            // Try to find any Up host in the same cluster
            clusterId = host.getClusterId();
        } else {
            // Try to find any Up host in the same cluster as the root volume
            clusterId = getClusterIdFromRootVolume(vm);
        }

        if (clusterId != null) {
            for (final Host hostInCluster : hostDao.findHypervisorHostInCluster(clusterId)) {
                if (hostInCluster.getStatus() == Status.Up) {
                    LOG.debug("Found Host {} in cluster {}", hostInCluster, clusterId);
                    return hostInCluster;
                }
            }
        }

        // Try to find any Host in the zone
        return resourceManager.findOneRandomRunningHostByHypervisor(Hypervisor.HypervisorType.KVM, vm.getDataCenterId());
    }

    private Host getVMHypervisorHostForOfferingAssignment(VirtualMachine vm) {
        Long hostId = vm.getHostId();
        if (hostId == null && VirtualMachine.State.Stopped.equals(vm.getState())) {
            hostId = vm.getLastHostId();
            if (hostId == null) {
                return null;
            }
        }
        if (hostId == null) {
            throw new CloudRuntimeException(String.format("Unable to find the hypervisor host for %s. Make sure the virtual machine is running", vm.getName()));
        }
        final Host host = hostDao.findById(hostId);
        if (host == null || !Status.Up.equals(host.getStatus()) || !Hypervisor.HypervisorType.KVM.equals(host.getHypervisorType())) {
            throw new CloudRuntimeException("Unable to contact backend control plane to initiate backup");
        }
        return host;
    }

    protected Host getVMHypervisorHostForBackup(VirtualMachine vm) {
        if (VirtualMachine.State.Stopped.equals(vm.getState())) {
            final List<VolumeVO> disks = volumeDao.findByInstance(vm.getId());
            if (!disks.isEmpty() && areAllVolumesOnRbdPool(getVolumePoolsAndPaths(disks).first())) {
                return thirdPartyBackupVolumeService.selectBackupHost(vm, getName(),
                        disks.stream().map(VolumeVO::getPoolId).collect(java.util.stream.Collectors.toList()),
                        disks.stream().mapToLong(VolumeVO::getSize).max().orElseThrow());
            }
        }
        Long hostId = vm.getHostId();
        if (hostId == null && VirtualMachine.State.Running.equals(vm.getState())) {
            throw new CloudRuntimeException(String.format("Unable to find the hypervisor host for %s. Make sure the virtual machine is running", vm.getName()));
        }
        if (VirtualMachine.State.Stopped.equals(vm.getState())) {
            hostId = vm.getLastHostId();
        }
        if (hostId == null) {
            throw new CloudRuntimeException(String.format("Unable to find the hypervisor host for stopped VM: %s", vm));
        }
        final Host host = hostDao.findById(hostId);
        if (host == null || !Status.Up.equals(host.getStatus()) || !Hypervisor.HypervisorType.KVM.equals(host.getHypervisorType())) {
            throw new CloudRuntimeException("Unable to contact backend control plane to initiate backup");
        }
        return host;
    }

    @Override
    public Pair<Boolean, Backup> takeBackup(VirtualMachine vm, Boolean quiesceVM) {
        return takeBackup(vm, quiesceVM, null);
    }

    @Override
    public Pair<Boolean, Backup> takeBackup(VirtualMachine vm, Boolean quiesceVM, boolean isolated, Long backupScheduleId) {
        try (ThirdPartyBackupVolumeService.Lease lease = thirdPartyBackupVolumeService.acquireLifecycle(vm.getId())) {
            return takeVolumeBackup(vm, quiesceVM, backupScheduleId);
        }
    }

    private Pair<Boolean, Backup> takeVolumeBackup(VirtualMachine vm, Boolean quiesceVM, Long backupScheduleId) {
        thirdPartyBackupStagingService.requireEnabled();
        final List<VolumeVO> vmVolumes = volumeDao.findByInstance(vm.getId());
        if (CollectionUtils.isEmpty(vmVolumes)) {
            throw new CloudRuntimeException(String.format("Unable to back up VM [%s] because it has no volumes", vm.getInstanceName()));
        }
        for (VolumeVO volume : vmVolumes) {
            if (volume.getPoolId() == null || StringUtils.isBlank(volume.getPath())) {
                throw new CloudRuntimeException(String.format("Unable to back up VM [%s] because volume [%s] is not yet provisioned. "
                        + "Start the VM to provision its disks before taking a backup.", vm.getInstanceName(), volume.getUuid()));
            }
        }
        final Host vmHost = getVMHypervisorHostForBackup(vm);
        final HostVO vmHostVO = hostDao.findById(vmHost.getId());
        validateNoKvmFileBasedVmSnapshots(vm);

        try {
            String commvaultServer = getUrlDomain(CommvaultUrl.value());
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException(String.format("Failed to convert API to HOST : %s", e));
        }
        // 백업 중인 작업 조회
        final AblestackCommvaultClient client = getClient(vm.getDataCenterId());
        boolean activeJob = client.getActiveJob(vm.getInstanceName());
        if (activeJob) {
            throw new CloudRuntimeException("There are backup jobs running on the virtual machine. Please try again later.");
        }

        BackupOfferingVO vmBackupOffering = backupOfferingDao.findById(vm.getBackupOfferingId());
        String planId = vmBackupOffering.getExternalId();

        if (!prepareManagedBackupSet(client, vmHost, vm, vmBackupOffering)) {
            throw new CloudRuntimeException("Unable to prepare the Commvault VM BackupSet with the selected Plan");
        }

        final String backupPath = buildBackupPath(vm);
        final String backupContentPath = buildBackupContentPath(vm);
        vmVolumes.sort(Comparator.comparing(Volume::getDeviceId));
        Pair<List<PrimaryDataStoreTO>, List<String>> volumePoolsAndPaths = getVolumePoolsAndPaths(vmVolumes);
        validateVolumePoolTypes(volumePoolsAndPaths.first());
        final Backup latestBackup = getLatestBackedUpBackup(vm, backupScheduleId);
        final boolean incrementalBackup = !backupVolumeAllocationService.requiresOfflineFull(vmVolumes) && shouldUseIncrementalBackup(vm, latestBackup, vmHost, vmVolumes, backupScheduleId)
                && ThirdPartyBackupManifest.canContinue(latestBackup, getName(), vm.getInstanceName(),
                        areAllVolumesOnRbdPool(volumePoolsAndPaths.first()) ? BACKUP_ENGINE_RBD_DIFF : BACKUP_ENGINE_QCOW2, vmVolumes);
        BackupExecutionResult result = executeBackup(vm, quiesceVM, vmHost, vmHostVO, client, planId, backupPath, backupContentPath, vmVolumes, volumePoolsAndPaths,
                latestBackup, incrementalBackup, incrementalBackup);
        if (!result.success && incrementalBackup) {
            final Backup failedIncrementalBackup = result.backup;
            final String fallbackReason = result.details;
            if (!cleanupFailedBackupForFullRetry(failedIncrementalBackup)) {
                return new Pair<>(false, failedIncrementalBackup);
            }
            LOG.warn("{} phase=[INCREMENTAL_FALLBACK_TO_FULL], vmId=[{}], vmName=[{}], failedBackupUuid=[{}], reason=[{}]",
                    BACKUP_TRACE, vm.getId(), vm.getInstanceName(), failedIncrementalBackup != null ? failedIncrementalBackup.getUuid() : null,
                    fallbackReason);
            LOG.warn("Incremental backup failed for VM [{}] due to [{}]. Retrying as full backup.", vm, fallbackReason);
            String fallbackBackupPath = buildBackupPath(vm);
            String fallbackBackupContentPath = buildBackupContentPath(vm);
            result = executeBackup(vm, quiesceVM, vmHost, vmHostVO, client, planId, fallbackBackupPath, fallbackBackupContentPath, vmVolumes, volumePoolsAndPaths,
                    null, false, false);
            recordIncrementalFallback(result.backup, failedIncrementalBackup, fallbackReason);
        }
        return new Pair<>(result.success, result.backup);
    }

    private Backup getLatestBackedUpBackup(VirtualMachine vm, Long backupScheduleId) {
        List<Backup> backups = backupDao.listByVmId(null, vm.getId());
        return backups.stream()
                .filter(BackupVO.class::isInstance)
                .map(BackupVO.class::cast)
                .filter(b -> Backup.Status.BackedUp.equals(b.getStatus()))
                .filter(backup -> Objects.equals(backup.getBackupScheduleId(), backupScheduleId))
                .peek(backupDao::loadDetails)
                .max(Comparator.comparing(BackupVO::getDate))
                .orElse(null);
    }

    private boolean shouldUseIncrementalBackup(VirtualMachine vm, Backup latestBackup, Host vmHost, List<VolumeVO> vmVolumes, Long backupScheduleId) {
        if (latestBackup == null) {
            return false;
        }
        loadBackupDetailsIfNeeded(latestBackup);

        if (StringUtils.isBlank(getBackupDetail(latestBackup, ThirdPartyBackupManifest.DETAIL_KEY))) {
            return false; // Begin a new Full chain when migrating legacy VM-level backups.
        }

        if (Boolean.parseBoolean(getBackupDetail(latestBackup, DETAIL_CHAIN_SEALED))) {
            LOG.info("Commvault backup for VM [{}] will be FULL: backup chain [{}] is sealed ({})",
                    vm.getInstanceName(), latestBackup.getUuid(), getBackupDetail(latestBackup, DETAIL_CHAIN_SEAL_REASON));
            return false;
        }

        Long clusterId = getClusterIdFromRootVolume(vm);
        if (clusterId == null) {
            return false;
        }

        if (!Boolean.TRUE.equals(KvmIncrementalBackup.valueIn(clusterId))) {
            return false;
        }

        if (!hasHealthyIncrementalSource(latestBackup)) {
            markVolumeFallbackAndSeal(latestBackup, "unhealthy-chain");
            return false;
        }
        if (!canContinueIncrementalChain(vm, latestBackup, vmHost)) {
            sealBackupChain(latestBackup, "stage-host-mismatch");
            return false;
        }
        if (getBackupChainSize(vm, latestBackup) >= KvmBackupChainSize.value()) {
            sealBackupChain(latestBackup, "chain-size-limit");
            return false;
        }
        return true;
    }

    private boolean canContinueIncrementalChain(VirtualMachine vm, Backup latestBackup, Host vmHost) {
        final String backupEngine = getBackupDetail(latestBackup, DETAIL_BACKUP_ENGINE);
        if (BACKUP_ENGINE_RBD_DIFF.equals(backupEngine)) {
            LOG.debug("Allowing Commvault incremental backup for VM [{}] on host [{}] using RBD chain from previous stage host [{}]",
                    vm.getInstanceName(), vmHost.getName(), getBackupDetail(latestBackup, DETAIL_STAGE_HOST));
            return true;
        }

        return hasMatchingQcow2StageHostChain(vm, latestBackup, vmHost);
    }

    private boolean hasMatchingQcow2StageHostChain(VirtualMachine vm, Backup latestBackup, Host vmHost) {
        final String currentHostName = vmHost.getName();
        Backup current = latestBackup;
        while (current != null) {
            loadBackupDetailsIfNeeded(current);
            final String stageHost = getBackupDetail(current, DETAIL_STAGE_HOST);
            if (!Objects.equals(stageHost, currentHostName)) {
                LOG.debug("Commvault QCOW2 incremental backup for VM [{}] cannot continue on host [{}] because backup [{}] belongs to stage host [{}]",
                        vm.getInstanceName(), currentHostName, current.getUuid(), stageHost);
                return false;
            }
            final String checkpointXml = getBackupDetail(current, DETAIL_CHECKPOINT_XML);
            if (StringUtils.isBlank(checkpointXml)) {
                LOG.debug("Commvault QCOW2 incremental backup for VM [{}] cannot continue because backup [{}] is missing [{}] detail",
                        vm.getInstanceName(), current.getUuid(), DETAIL_CHECKPOINT_XML);
                return false;
            }
            final String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (StringUtils.isBlank(parentBackupUuid)) {
                break;
            }
            current = backupDao.findByUuid(parentBackupUuid);
        }
        return true;
    }

    private int getBackupChainSize(VirtualMachine vm, Backup latestBackup) {
        List<BackupVO> backups = backupDao.listByVmId(null, vm.getId()).stream()
                .filter(BackupVO.class::isInstance)
                .map(BackupVO.class::cast)
                .filter(backup -> Backup.Status.BackedUp.equals(backup.getStatus()))
                .peek(backupDao::loadDetails)
                .collect(Collectors.toList());
        Map<String, Backup> backupsByUuid = backups.stream().collect(Collectors.toMap(BackupVO::getUuid, backup -> (Backup) backup, (left, right) -> left));
        return AblestackBackupFrameworkUtils.getBackupChainSize(latestBackup, backupsByUuid,
                current -> getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID));
    }

    private boolean hasHealthyIncrementalSource(Backup latestBackup) {
        try {
            return AblestackBackupFrameworkUtils.hasUsableVolumeChainStates(getVolumeChainStates(latestBackup.getBackedUpVolumes(), latestBackup));
        } catch (Exception e) {
            LOG.warn("Latest Commvault backup chain [{}] is not healthy enough for incremental reuse: {}", latestBackup.getUuid(), e.getMessage());
            return false;
        }
    }

    private void markVolumeFallbackAndSeal(Backup latestBackup, String reason) {
        List<String> unhealthyVolumeUuids = listUnhealthyVolumeUuids(latestBackup);
        if (!unhealthyVolumeUuids.isEmpty()) {
            updateBackupDetail(latestBackup, DETAIL_FALLBACK_VOLUME_UUIDS, String.join(",", unhealthyVolumeUuids));
        }
        sealBackupChain(latestBackup, reason);
    }

    private List<String> listUnhealthyVolumeUuids(Backup backup) {
        List<String> unhealthy = new ArrayList<>();
        if (backup == null || CollectionUtils.isEmpty(backup.getBackedUpVolumes())) {
            return unhealthy;
        }
        for (Backup.VolumeInfo volumeInfo : backup.getBackedUpVolumes()) {
            List<String> chainFiles = AblestackBackupFrameworkUtils.sanitizeChainFiles(getBackupChain(volumeInfo, backup));
            if (chainFiles.isEmpty()) {
                unhealthy.add(volumeInfo.getUuid());
            }
        }
        return unhealthy;
    }

    private void sealBackupChain(Backup backup, String reason) {
        updateBackupDetail(backup, DETAIL_CHAIN_SEALED, "true");
        updateBackupDetail(backup, DETAIL_CHAIN_SEAL_REASON, reason);
    }

    private void updateBackupDetail(Backup backup, String key, String value) {
        if (backup == null || StringUtils.isBlank(key)) {
            return;
        }
        backupDetailsDao.removeDetail(backup.getId(), key);
        backupDetailsDao.addDetail(backup.getId(), key, value, false);
        if (backup instanceof BackupVO) {
            backupDao.loadDetails((BackupVO) backup);
        }
    }

    private void trackRestoreJob(Backup backup, String restoreJobId, Host host) {
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_ID_DETAIL, restoreJobId);
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_HOST_ID_DETAIL, host != null ? String.valueOf(host.getId()) : null);
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_HOST_NAME_DETAIL, host != null ? host.getName() : null);
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "STARTING");
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL, "QUEUED");
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_PROGRESS_DETAIL, "10");
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_TRACKED_AT_DETAIL, String.valueOf(System.currentTimeMillis()));
    }

    private BackupAnswer sendAndWaitForRestore(final Long hostId, final Command restoreCommand, final String restoreJobId)
            throws AgentUnavailableException, OperationTimedoutException {
        final Answer startAnswer = agentManager.send(hostId, restoreCommand);
        if (!(startAnswer instanceof BackupAnswer) || !startAnswer.getResult()) {
            return startAnswer instanceof BackupAnswer ? (BackupAnswer) startAnswer
                    : new BackupAnswer(restoreCommand, false, "Unexpected restore start response");
        }
        if (Boolean.TRUE.equals(detachedRestoreStart.get())) {
            return (BackupAnswer) startAnswer;
        }
        return AblestackRestoreJobPoller.waitForStagedCompletion(restoreJobId, BackupDataOperationTimeout.value(),
                BackupManager.ThirdPartyStagingQueueTimeout.value(),
                () -> agentManager.send(hostId, new AblestackRestoreJobStatusCommand(restoreJobId, null, 5)));
    }

    private void markBackupFailure(Backup backup, String phase, String reason) {
        if (backup == null) {
            return;
        }
        if (StringUtils.isNotBlank(getBackupDetail(backup, DETAIL_FAILURE_PHASE))) {
            return;
        }
        final String safeReason = StringUtils.defaultIfBlank(reason, "Unknown failure");
        updateBackupDetail(backup, DETAIL_FAILURE_PHASE, phase);
        updateBackupDetail(backup, DETAIL_FAILURE_REASON, StringUtils.abbreviate(safeReason, 1024));
        LOG.warn("Recorded Commvault backup failure context [backupId: {}, backupUuid: {}, phase: {}, reason: {}]",
                backup.getId(), backup.getUuid(), phase, safeReason);
    }

    private void removeBackupWithDetails(long backupId) {
        backupDetailsDao.removeDetails(backupId);
        backupDao.remove(backupId);
    }

    @Override
    public boolean supportsProviderManagedBackupAgents() {
        return true;
    }

    @Override
    public boolean supportsRetentionPlanUpdate() {
        return false;
    }

    private boolean hasDependentBackups(Backup backup) {
        List<Backup> backups = backupDao.listByVmId(null, backup.getVmId());
        return backups.stream()
                .filter(BackupVO.class::isInstance)
                .map(BackupVO.class::cast)
                .filter(candidate -> !Objects.equals(candidate.getId(), backup.getId()))
                .peek(backupDao::loadDetails)
                .filter(candidate -> !"COMPLETED".equals(getBackupDetail(candidate, AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL)))
                .anyMatch(candidate -> Objects.equals(getBackupDetail(candidate, DETAIL_PARENT_BACKUP_UUID), backup.getUuid()));
    }

    private String getUnreferencedQcow2CheckpointNamesAfterDelete(Backup backup) {
        loadBackupDetailsIfNeeded(backup);
        if (!BACKUP_ENGINE_QCOW2.equals(getBackupDetail(backup, DETAIL_BACKUP_ENGINE))) {
            return null;
        }

        final Set<String> cleanupCandidates = new LinkedHashSet<>();
        addIfNotBlank(cleanupCandidates, getBackupDetail(backup, DETAIL_CHECKPOINT_NAME));
        addIfNotBlank(cleanupCandidates, getBackupDetail(backup, DETAIL_PARENT_CHECKPOINT_NAME));
        if (cleanupCandidates.isEmpty()) {
            return null;
        }

        final Set<String> remainingReferences = new HashSet<>();
        backupDao.listByVmId(null, backup.getVmId()).stream()
                .filter(BackupVO.class::isInstance)
                .map(BackupVO.class::cast)
                .filter(candidate -> !Objects.equals(candidate.getId(), backup.getId()))
                .filter(this::isBackupManagedByThisProvider)
                .forEach(candidate -> {
                    backupDao.loadDetails(candidate);
                    // Completed failed/canceled cleanup leaves history, but no source checkpoint dependency.
                    if ("COMPLETED".equals(getBackupDetail(candidate, AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL))) { return; }
                    addIfNotBlank(remainingReferences, getBackupDetail(candidate, DETAIL_CHECKPOINT_NAME));
                    addIfNotBlank(remainingReferences, getBackupDetail(candidate, DETAIL_PARENT_CHECKPOINT_NAME));
                });

        cleanupCandidates.removeAll(remainingReferences);
        return cleanupCandidates.isEmpty() ? null : StringUtils.join(cleanupCandidates, ",");
    }

    private void addIfNotBlank(Set<String> values, String value) {
        if (StringUtils.isNotBlank(value)) {
            values.add(value);
        }
    }

    private BackupVO createBackupObject(VirtualMachine vm, Long hostId, String backupPath, String backupType, Map<String, String> details) {
        BackupVO backup = new BackupVO();
        backup.setVmId(vm.getId());
        backup.setHostId(hostId);
        backup.setExternalId(backupPath);
        backup.setType(backupType);
        backup.setDate(new Date());
        long virtualSize = 0L;
        for (final Volume volume: volumeDao.findByInstance(vm.getId())) {
            if (Volume.State.Ready.equals(volume.getState())) {
                virtualSize += volume.getSize();
            }
        }
        backup.setProtectedSize(virtualSize);
        backup.setStatus(Backup.Status.BackingUp);
        backup.setBackupOfferingId(vm.getBackupOfferingId());
        backup.setAccountId(vm.getAccountId());
        backup.setDomainId(vm.getDomainId());
        backup.setZoneId(vm.getDataCenterId());
        backup.setName(backupManager.getBackupNameFromVM(vm));
        backup.setDetails(details);

        final BackupVO persistedBackup = backupDao.persist(backup);
        persistedBackup.setHostId(hostId);
        backupDao.update(persistedBackup.getId(), persistedBackup);
        backupDao.saveDetails(persistedBackup);
        return persistedBackup;
    }

    private Map<String, String> getBackupDetails(VirtualMachine vm, String backupPath, String checkpointName, String backupEngine, Backup latestBackup,
                                                 boolean incrementalBackup, String stageHost) {
        Map<String, String> details = backupManager.getBackupDetailsFromVM(vm);
        details.put(DETAIL_BACKUP_ENGINE, backupEngine);
        details.put(DETAIL_STAGE_HOST, stageHost);
        details.put(DETAIL_CHECKPOINT_NAME, checkpointName);
        details.put(DETAIL_CHECKPOINT_PATH, getCheckpointPath(backupPath, checkpointName, backupEngine));
        if (BACKUP_ENGINE_RBD_DIFF.equals(backupEngine)) {
            details.put(DETAIL_RBD_DISK_PATHS, String.join(",", getVolumePoolsAndPaths(volumeDao.findByInstance(vm.getId())).second()));
        }
        if (!incrementalBackup) {
            return details;
        }

        details.put(DETAIL_PARENT_BACKUP_UUID, latestBackup.getUuid());
        details.put(DETAIL_PARENT_BACKUP_PATH, latestBackup.getExternalId().substring(0, latestBackup.getExternalId().lastIndexOf(',')));
        details.put(DETAIL_PARENT_CHECKPOINT_NAME, getBackupDetail(latestBackup, DETAIL_CHECKPOINT_NAME));
        details.put(DETAIL_PARENT_CHECKPOINT_PATH, getBackupDetail(latestBackup, DETAIL_CHECKPOINT_PATH));
        return details;
    }

    private String getBackupPathFromExternalId(final Backup backup) {
        return backup == null ? null : parseExternalId(backup.getExternalId()).first();
    }

    private String getCheckpointPath(String backupPath, String checkpointName, String backupEngine) {
        if (BACKUP_ENGINE_RBD_DIFF.equals(backupEngine)) {
            return String.format("%s/checkpoints/%s.meta", backupPath, checkpointName);
        }
        return String.format("%s/checkpoints/%s.xml", backupPath, checkpointName);
    }

    private String getBackupDetail(Backup backup, String key) {
        return backup == null ? null : backup.getDetail(key);
    }

    private String getBackupDetail(Backup backup, String key, String defaultValue) {
        String value = getBackupDetail(backup, key);
        return value == null ? defaultValue : value;
    }

    private Pair<String, String> parseExternalId(String externalId) {
        if (StringUtils.isBlank(externalId)) {
            throw new CloudRuntimeException("Backup externalId is empty");
        }

        final int separatorIndex = externalId.lastIndexOf(',');
        if (separatorIndex < 0) {
            throw new CloudRuntimeException(String.format("Invalid Commvault backup externalId format: [%s]", externalId));
        }

        final String path = externalId.substring(0, separatorIndex);
        final String jobId = externalId.substring(separatorIndex + 1).trim();
        if (StringUtils.isAnyBlank(path, jobId)) {
            throw new CloudRuntimeException(String.format("Invalid Commvault backup externalId format: [%s]", externalId));
        }
        return new Pair<>(path, jobId);
    }

    private BackupExecutionResult executeBackup(VirtualMachine vm, Boolean quiesceVM, Host vmHost, HostVO vmHostVO, AblestackCommvaultClient client,
                                                String planId, String backupPath, String backupContentPath, List<VolumeVO> vmVolumes,
                                                Pair<List<PrimaryDataStoreTO>, List<String>> volumePoolsAndPaths, Backup latestBackup,
                                                boolean incrementalBackup, boolean retryAsFullOnFailure) {
        final String checkpointName = backupPath.substring(backupPath.lastIndexOf("/") + 1);
        final String backupEngine = backupVolumeAllocationService.requiresOfflineFull(vmVolumes) ? AblestackSharedRawBackup.ENGINE
                : areAllVolumesOnRbdPool(volumePoolsAndPaths.first()) ? BACKUP_ENGINE_RBD_DIFF : BACKUP_ENGINE_QCOW2;
        final String requestedBackupType = incrementalBackup ? BACKUP_TYPE_INCREMENTAL : BACKUP_TYPE_FULL;
        validateBackupStageCapacity(vmHostVO, getBackupStageRootPath(), vmVolumes, vm.getInstanceName(), requestedBackupType, backupEngine, true);
        thirdPartyBackupStagingService.validateBackupSources(vmHost, volumePoolsAndPaths.second(),
                volumePoolsAndPaths.first().stream().map(pool -> pool == null ? null : pool.getPoolType()).collect(Collectors.toList()));
        final List<String> backupFiles = buildBackupFileNames(vmVolumes, backupEngine, incrementalBackup);
        final Map<String, String> backupDetails = getBackupDetails(vm, backupPath, checkpointName, backupEngine, latestBackup,
                BACKUP_TYPE_INCREMENTAL.equalsIgnoreCase(requestedBackupType), vmHost.getName());
        backupDetails.put(AblestackBackupFrameworkUtils.BACKUP_QUIESCE_DETAIL,
                String.valueOf(Boolean.TRUE.equals(quiesceVM)));

        BackupVO backupVO = createBackupObject(vm, vmHost.getId(), backupPath, requestedBackupType, backupDetails);
        boolean planPersisted = false;
        try {
            backupVO.setBackedUpVolumes(createVolumeInfoFromVolumes(vmVolumes, backupFiles));
            final ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.create(getName(), backupVO.getUuid(), vm.getInstanceName(),
                    checkpointName, requestedBackupType, vmHost.getName(), backupPath, backupEngine, backupVO.getBackedUpVolumes(),
                    incrementalBackup ? getBackupDetail(latestBackup, ThirdPartyBackupManifest.DETAIL_KEY) : null,
                    incrementalBackup ? getBackupDetail(latestBackup, DETAIL_CHECKPOINT_NAME) : null);
            backupVO.getDetails().put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
            backupVO.getDetails().put(ThirdPartyBackupManifest.DETAIL_KEY, manifest.toJson());
            thirdPartyBackupVolumeService.persistBackupPlan(backupVO);
            planPersisted = true;
            AblestackCommvaultTakeBackupCommand command = new AblestackCommvaultTakeBackupCommand(vm.getInstanceName(), backupPath);
            command.setVolumeStagingManifest(manifest.toJson());
            command.setStagingQueueTimeout(BackupManager.ThirdPartyStagingQueueTimeout.value());
            command.setStagingBufferPercent(thirdPartyBackupStagingService.getCapacityBufferPercent());
            command.setTimeout(BackupDataOperationTimeout.value());
            command.setBackupJobId(backupVO.getUuid());
            command.setQuiesce(quiesceVM);
            command.setVolumePools(volumePoolsAndPaths.first());
            command.setVolumePaths(volumePoolsAndPaths.second());
            command.setBackupType(requestedBackupType);
            command.setCheckpointName(checkpointName);
            command.setBackupFiles(backupFiles);
            command.setWaitForCompletion(false);
            command.setBandwidthLimitMbps(BackupQosBandwidthLimitMbps.value());
            if (incrementalBackup && latestBackup != null) {
                command.setParentBackupPath(getBackupPathFromExternalId(latestBackup));
                command.setParentCheckpointName(getBackupDetail(latestBackup, DETAIL_CHECKPOINT_NAME));
                command.setParentCheckpointPath(getBackupDetail(latestBackup, DETAIL_CHECKPOINT_PATH));
                command.setParentCheckpointXml(getBackupDetail(latestBackup, DETAIL_CHECKPOINT_XML));
                command.setParentCheckpointXmlChain(getParentCheckpointXmlChain(latestBackup));
            }

            LOG.info("{} phase=[START], backupId=[{}], backupUuid=[{}], vmId=[{}], vmName=[{}], backupType=[{}], backupEngine=[{}], parentBackupUuid=[{}], hostId=[{}], hostName=[{}], backupPath=[{}], timeoutSeconds=[{}]",
                    BACKUP_TRACE, backupVO.getId(), backupVO.getUuid(), vm.getId(), vm.getInstanceName(), requestedBackupType, backupEngine,
                    latestBackup != null ? latestBackup.getUuid() : null, vmHost.getId(), vmHost.getName(), backupPath, command.getTimeout());
            LOG.info("Submitting Commvault backup staging command for VM [{}] on host [{}] with backup [{}], path [{}], state [{}], timeout [{}] seconds, volumes [{}]",
                    vm.getInstanceName(), vmHost.getName(), backupVO.getUuid(), backupPath, vm.getState(), command.getTimeout(), vmVolumes.size());
            thirdPartyBackupVolumeService.dispatchBackup(backupVO, vmHost, command, volumeTransfer(vm, backupVO, vmHost));
            LOG.info("Volume backup start submitted for reconciliation, backup [{}], VM [{}]", backupVO.getUuid(), vm.getInstanceName());
            return BackupExecutionResult.success(backupVO);
        } catch (RuntimeException e) {
            if (planPersisted) {
                // Persisted intent owns this attempt even when command construction or dispatch confirmation fails.
                // Do not delete it, force cleanup or launch a Full retry while the Host outcome is unknown.
                try {
                    thirdPartyBackupVolumeService.recordBackupStartUnconfirmed(backupVO, e.getMessage());
                    thirdPartyBackupVolumeService.track(backupVO, vmHost, volumeTransfer(vm, backupVO, vmHost));
                } catch (RuntimeException trackingFailure) {
                    LOG.warn("Backup start tracking will resume during provider reconciliation [{}]", backupVO.getUuid(), trackingFailure);
                }
                LOG.warn("Backup start is unconfirmed [{}]; the same attempt is retained", backupVO.getUuid(), e);
                return BackupExecutionResult.success(backupVO);
            }
            // No Host command can be sent before the initial plan is durably persisted.
            backupVO.getDetails().remove(ThirdPartyBackupManifest.MODE_KEY);
            backupVO.getDetails().remove(ThirdPartyBackupManifest.DETAIL_KEY);
            markBackupFailure(backupVO, "backup-plan", e.getMessage());
            backupVO.setStatus(Backup.Status.Failed);
            backupDao.update(backupVO.getId(), backupVO);
            throw e;
        }
    }

    private boolean cleanupFailedBackupForFullRetry(Backup backup) {
        if (backup == null) {
            return false;
        }
        if (Backup.Status.Error.equals(backup.getStatus())) {
            return false;
        }
        removeBackupWithDetails(backup.getId());
        return true;
    }

    private void recordIncrementalFallback(final Backup fullBackup, final Backup failedIncrementalBackup, final String reason) {
        if (fullBackup == null) {
            return;
        }
        updateBackupDetail(fullBackup, AblestackBackupFrameworkUtils.INCREMENTAL_FALLBACK_REASON_DETAIL,
                StringUtils.defaultString(reason, "Incremental backup failed"));
        if (failedIncrementalBackup != null) {
            updateBackupDetail(fullBackup, AblestackBackupFrameworkUtils.INCREMENTAL_FALLBACK_BACKUP_UUID_DETAIL,
                    failedIncrementalBackup.getUuid());
        }
    }

    private static final class BackupExecutionResult {
        private final boolean success;
        private final Backup backup;
        private final String details;

        private BackupExecutionResult(boolean success, Backup backup, String details) {
            this.success = success;
            this.backup = backup;
            this.details = details;
        }

        private static BackupExecutionResult success(Backup backup) {
            return new BackupExecutionResult(true, backup, null);
        }

        private static BackupExecutionResult failure(String details, Backup backup) {
            return new BackupExecutionResult(false, backup, details);
        }
    }

    private String buildBackupPath(VirtualMachine vm) {
        return String.format("%s/%s/%s", getBackupStageRootPath(), vm.getInstanceName(),
                new SimpleDateFormat("yyyy.MM.dd.HH.mm.ss.SSS").format(new Date()));
    }

    private String buildBackupContentPath(VirtualMachine vm) {
        return String.format("%s/%s", getBackupStageRootPath(), vm.getInstanceName());
    }

    private String getBackupStageRootPath() {
        return thirdPartyBackupStagingService.getStageRootPath(getName());
    }

    private void validateVolumePoolTypes(List<PrimaryDataStoreTO> volumePools) {
        boolean hasRbd = volumePools.stream().anyMatch(pool -> pool.getPoolType() == Storage.StoragePoolType.RBD);
        boolean hasNonRbd = volumePools.stream().anyMatch(pool -> pool.getPoolType() != Storage.StoragePoolType.RBD);
        if (hasRbd && hasNonRbd) {
            throw new CloudRuntimeException("Commvault incremental backup does not support VMs with mixed RBD and non-RBD volumes");
        }
    }

    private boolean areAllVolumesOnRbdPool(List<PrimaryDataStoreTO> volumePools) {
        return volumePools.stream().allMatch(pool -> pool.getPoolType() == Storage.StoragePoolType.RBD);
    }

    private List<String> buildBackupFileNames(List<VolumeVO> volumes, String backupEngine, boolean incrementalBackup) {
        List<String> backupFiles = new ArrayList<>();
        for (VolumeVO volume : volumes) {
            String diskPrefix = Volume.Type.ROOT.equals(volume.getVolumeType()) ? "root" : "datadisk";
            if (BACKUP_ENGINE_RBD_DIFF.equals(backupEngine)) {
                String suffix = incrementalBackup ? ".rbdiff" : ".raw";
                backupFiles.add(String.format("%s.%s%s", diskPrefix, volume.getUuid(), suffix));
            } else if (AblestackSharedRawBackup.ENGINE.equals(backupEngine) && volume.getFormat() == Storage.ImageFormat.RAW) {
                backupFiles.add(String.format("%s.%s.raw", diskPrefix, volume.getUuid()));
            } else {
                backupFiles.add(String.format("%s.%s.qcow2", diskPrefix, volume.getUuid()));
            }
        }
        return backupFiles;
    }

    private String createVolumeInfoFromVolumes(List<VolumeVO> volumes, List<String> backupFiles) {
        List<Backup.VolumeInfo> infoList = new ArrayList<>();
        for (int i = 0; i < volumes.size(); i++) {
            VolumeVO vol = volumes.get(i);
            DiskOffering diskOffering = diskOfferingDao.findById(vol.getDiskOfferingId());
            String diskOfferingUuid = diskOffering != null ? diskOffering.getUuid() : null;
            Backup.VolumeInfo info = new Backup.VolumeInfo(vol.getUuid(), backupFiles.get(i), vol.getVolumeType(), vol.getSize(),
                    vol.getDeviceId(), diskOfferingUuid, vol.getMinIops(), vol.getMaxIops());
            info.setAllocation(backupVolumeAllocationService.capture(vol));
            infoList.add(info);
        }
        return new com.google.gson.Gson().toJson(infoList.toArray(), Backup.VolumeInfo[].class);
    }

    private List<String> getBackupFileChains(List<Backup.VolumeInfo> backupVolumes, Backup backup) {
        return AblestackBackupFrameworkUtils.buildRestoreBackupFileChains(backupVolumes, volume -> getBackupChain(volume, backup));
    }

    private String getBackupFileChain(Backup.VolumeInfo backupVolume, Backup backup) {
        loadBackupDetailsIfNeeded(backup);
        return AblestackBackupFrameworkUtils.buildRestoreBackupFileChain(backupVolume, volume -> getBackupChain(volume, backup));
    }

    private List<BackupVolumeChainState> getVolumeChainStates(List<Backup.VolumeInfo> backupVolumes, Backup backup) {
        String backupEngine = getBackupDetail(backup, DETAIL_BACKUP_ENGINE);
        return AblestackBackupFrameworkUtils.buildRestoreVolumeChainStates(backupVolumes, backupEngine,
                volume -> getBackupChain(volume, backup));
    }

    private BackupRestorePlan createRestorePlan(boolean attachRequired) {
        return AblestackBackupFrameworkUtils.createRestorePlan(attachRequired, true);
    }

    @Override
    public boolean supportsVolumeLevelChainState() {
        return true;
    }

    @Override
    public boolean supportsRestorePlan() {
        return true;
    }

    @Override
    public boolean supportsRestoreChainValidation() {
        return true;
    }

    @Override
    public boolean supportsPostRestoreMaintenance() {
        return true;
    }

    @Override
    public void runPostRestoreMaintenance(VirtualMachine vm, Backup backup, boolean volumeOnly) {
        if (backup == null || CollectionUtils.isEmpty(backup.getBackedUpVolumes())) {
            return;
        }
        loadBackupDetailsIfNeeded(backup);
        final List<BackupVolumeChainState> chainStates = getVolumeChainStates(backup.getBackedUpVolumes(), backup);
        AblestackBackupFrameworkUtils.validateVolumeChainStates(chainStates);
        cleanupTrackedRestoreSourcePaths(backup);
        LOG.debug("Completed Commvault post-restore maintenance for VM [{}], backup [{}], volumeOnly=[{}]", vm != null ? vm.getInstanceName() : null,
                backup.getUuid(), volumeOnly);
    }

    @Override
    public void onVmRestoreCompleted(final VirtualMachine vm, final Backup backup) {
        sealActiveBackupChainsAfterRestore(vm);
    }

    private void sealActiveBackupChainsAfterRestore(final VirtualMachine vm) {
        if (vm == null || vm.getBackupOfferingId() == null) {
            return;
        }
        final Map<Long, Backup> latestBackupsBySchedule = new HashMap<>();
        for (final Backup candidate : backupDao.listByVmId(vm.getDataCenterId(), vm.getId())) {
            if (!Backup.Status.BackedUp.equals(candidate.getStatus())
                    || !Objects.equals(candidate.getBackupOfferingId(), vm.getBackupOfferingId())
                    || !isBackupManagedByThisProvider(candidate)) {
                continue;
            }
            final Long scheduleId = candidate.getBackupScheduleId();
            final Backup current = latestBackupsBySchedule.get(scheduleId);
            if (current == null || candidate.getDate().after(current.getDate())) {
                latestBackupsBySchedule.put(scheduleId, candidate);
            }
        }
        final String reason = "vm-restore-completed";
        for (final Backup latestBackup : latestBackupsBySchedule.values()) {
            loadBackupDetailsIfNeeded(latestBackup);
            if (Boolean.parseBoolean(getBackupDetail(latestBackup, DETAIL_CHAIN_SEALED))) {
                continue;
            }
            sealBackupChain(latestBackup, reason);
            LOG.info("Sealed Commvault backup chain [{}] for VM [{}] after successful VM restore.",
                    latestBackup.getUuid(), vm.getInstanceName());
        }
    }

    private void trackRestoreSourcePaths(final Backup backup, final HostVO restoreHost,
            final List<String> restoreSourcePaths, final Map<String, List<String>> additionalSourceHostPaths,
            final HostVO commandHost, final String commandHostPath) {
        if (!Boolean.TRUE.equals(detachedRestoreStart.get())) {
            return;
        }
        final Map<String, List<String>> hostPaths = new LinkedHashMap<>();
        if (restoreHost != null && CollectionUtils.isNotEmpty(restoreSourcePaths)) {
            hostPaths.put(restoreHost.getName(), new ArrayList<>(restoreSourcePaths));
        }
        if (additionalSourceHostPaths != null) {
            additionalSourceHostPaths.forEach((host, paths) ->
                    hostPaths.computeIfAbsent(host, key -> new ArrayList<>()).addAll(paths));
        }
        if (commandHost != null && StringUtils.isNotBlank(commandHostPath)) {
            hostPaths.computeIfAbsent(commandHost.getName(), key -> new ArrayList<>()).add(commandHostPath);
        }
        updateBackupDetail(backup, DETAIL_RESTORE_SOURCE_PATHS, new com.google.gson.Gson().toJson(hostPaths));
    }

    private void cleanupTrackedRestoreSourcePaths(final Backup backup) {
        final String trackedPaths = getBackupDetail(backup, DETAIL_RESTORE_SOURCE_PATHS);
        if (StringUtils.isBlank(trackedPaths)) {
            return;
        }
        final java.lang.reflect.Type type = new com.google.gson.reflect.TypeToken<Map<String, List<String>>>() { }.getType();
        final Map<String, List<String>> hostPaths = new com.google.gson.Gson().fromJson(trackedPaths, type);
        if (hostPaths != null) {
            hostPaths.forEach((hostName, paths) -> cleanupBackupPathsOnHost(hostDao.findByName(hostName), paths));
        }
        backupDetailsDao.removeDetail(backup.getId(), DETAIL_RESTORE_SOURCE_PATHS);
    }

    @Override
    public boolean supportsBackgroundChainValidation() {
        return true;
    }

    @Override
    public void validateChains(Long zoneId) {
        final List<Long> vmIdsWithBackups = backupDao.listVmIdsWithBackupsInZone(zoneId);
        if (CollectionUtils.isEmpty(vmIdsWithBackups)) {
            return;
        }
        for (final Long vmId : vmIdsWithBackups) {
            final Backup latestBackup = getLatestBackedUpBackupForProvider(zoneId, vmId);
            if (latestBackup == null) {
                continue;
            }
            loadBackupDetailsIfNeeded(latestBackup);
            if (Boolean.parseBoolean(getBackupDetail(latestBackup, DETAIL_CHAIN_SEALED))) {
                continue;
            }
            if (!hasHealthyIncrementalSource(latestBackup)) {
                markVolumeFallbackAndSeal(latestBackup, "background-chain-validation");
                LOG.warn("Sealed Commvault backup chain [{}] during background validation in zone [{}]", latestBackup.getUuid(), zoneId);
            }
        }
    }

    private Backup getLatestBackedUpBackupForProvider(Long zoneId, Long vmId) {
        return backupDao.listByVmId(zoneId, vmId).stream()
                .filter(BackupVO.class::isInstance)
                .map(BackupVO.class::cast)
                .filter(backup -> Backup.Status.BackedUp.equals(backup.getStatus()))
                .filter(this::isBackupManagedByThisProvider)
                .peek(backupDao::loadDetails)
                .max(Comparator.comparing(BackupVO::getDate))
                .orElse(null);
    }

    private boolean isBackupManagedByThisProvider(Backup backup) {
        BackupOffering offering = backupOfferingDao.findByIdIncludingRemoved(backup.getBackupOfferingId());
        return offering != null && Objects.equals(getName(), offering.getProvider());
    }

    private List<String> getBackupChain(Backup.VolumeInfo backupVolume, Backup backup) {
        loadBackupDetailsIfNeeded(backup);
        List<String> chain = new ArrayList<>();
        Backup current = backup;
        while (current != null) {
            loadBackupDetailsIfNeeded(current);
            Backup.VolumeInfo currentVolumeInfo = current.getBackedUpVolumes().stream()
                    .filter(volume -> Objects.equals(volume.getUuid(), backupVolume.getUuid()))
                    .findFirst()
                    .orElse(null);
            if (currentVolumeInfo == null) {
                break;
            }
            chain.add(0, getRestoreBackupFilePath(current, currentVolumeInfo));
            if (StringUtils.endsWith(currentVolumeInfo.getPath(), ".raw")) {
                break;
            }
            String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (parentBackupUuid == null) {
                break;
            }
            current = backupDao.findByUuid(parentBackupUuid);
        }
        if (chain.isEmpty()) {
            chain.add(backupVolume.getPath());
        }
        return chain;
    }

    private LinkedHashMap<String, Backup> getBackupChainStageHosts(Backup backup) {
        LinkedHashMap<String, Backup> stageHosts = new LinkedHashMap<>();
        Backup current = backup;
        while (current != null) {
            loadBackupDetailsIfNeeded(current);
            String stageHost = getBackupDetail(current, DETAIL_STAGE_HOST);
            if (StringUtils.isNotBlank(stageHost)) {
                stageHosts.putIfAbsent(stageHost, current);
            }
            String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (parentBackupUuid == null) {
                break;
            }
            current = backupDao.findByUuid(parentBackupUuid);
        }
        return stageHosts;
    }

    private List<String> getRestoreSourcePathsForStageHost(Backup backup, String stageHost) {
        List<String> restoreSourcePaths = new ArrayList<>();
        Backup current = backup;
        while (current != null) {
            loadBackupDetailsIfNeeded(current);
            String currentStageHost = getBackupDetail(current, DETAIL_STAGE_HOST);
            if (Objects.equals(currentStageHost, stageHost)) {
                String backupPath = parseExternalId(current.getExternalId()).first();
                if (!restoreSourcePaths.contains(backupPath)) {
                    restoreSourcePaths.add(0, backupPath);
                }
            }
            String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (parentBackupUuid == null) {
                break;
            }
            current = backupDao.findByUuid(parentBackupUuid);
        }

        if (restoreSourcePaths.isEmpty()) {
            restoreSourcePaths.add(getRestoreBackupRootPath(backup));
        }
        return restoreSourcePaths;
    }

    private void loadBackupDetailsIfNeeded(Backup backup) {
        if (backup instanceof BackupVO && backup.getDetails() == null) {
            backupDao.loadDetails((BackupVO) backup);
        }
    }

    private Map<String, String> getParentCheckpointXmlChain(Backup latestBackup) {
        Map<String, String> checkpointXmlChain = new LinkedHashMap<>();
        Backup current = latestBackup;
        Set<String> visitedBackupUuids = new HashSet<>();
        while (current != null && StringUtils.isNotBlank(current.getUuid()) && visitedBackupUuids.add(current.getUuid())) {
            loadBackupDetailsIfNeeded(current);
            String checkpointPath = getBackupDetail(current, DETAIL_CHECKPOINT_PATH);
            String checkpointXml = getBackupDetail(current, DETAIL_CHECKPOINT_XML);
            if (StringUtils.isNotBlank(checkpointPath) && StringUtils.isNotBlank(checkpointXml)) {
                checkpointXmlChain.putIfAbsent(checkpointPath, checkpointXml);
            } else {
                LOG.debug("Skipping checkpoint XML chain entry for backup [{}] due to missing path/xml details", current.getUuid());
            }

            String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (StringUtils.isBlank(parentBackupUuid)) {
                break;
            }
            current = backupDao.findByUuid(parentBackupUuid);
        }
        return checkpointXmlChain;
    }

    private String getRestoreBackupRootPath(Backup backup) {
        final String backupPath = parseExternalId(backup.getExternalId()).first();
        if (BACKUP_ENGINE_RBD_DIFF.equals(getBackupDetail(backup, DETAIL_BACKUP_ENGINE))) {
            return java.nio.file.Path.of(backupPath).getParent().toString();
        }
        return backupPath;
    }

    private String getRestoreBackupFilePath(Backup backup, Backup.VolumeInfo volumeInfo) {
        final String backupPath = parseExternalId(backup.getExternalId()).first();
        final String filePath = volumeInfo.getPath();
        if (BACKUP_ENGINE_RBD_DIFF.equals(getBackupDetail(backup, DETAIL_BACKUP_ENGINE))) {
            return java.nio.file.Path.of(backupPath).getFileName().resolve(filePath).toString();
        }
        return java.nio.file.Path.of(backupPath, filePath).toString();
    }



    private Pair<Boolean, String> restoreStagedVolume(Backup backup, Backup.VolumeInfo selection, String hostIdentifier,
            String poolUuid, VirtualMachine targetVm) {
        if (targetVm == null) { throw new CloudRuntimeException("A target VM is required for volume restore"); }
        Backup.VolumeInfo source = backup.getBackedUpVolumes().stream().filter(v -> v.getUuid().equals(selection.getUuid()))
                .findFirst().orElseThrow(() -> new CloudRuntimeException("Selected volume is absent from the backup"));
        StoragePoolVO pool = primaryDataStoreDao.findByUuid(poolUuid);
        if (pool == null || pool.getDataCenterId() != targetVm.getDataCenterId()) {
            throw new CloudRuntimeException("Restore primary datastore is missing or belongs to another zone");
        }
        DiskOffering offering = diskOfferingDao.findByUuid(source.getDiskOfferingId());
        if (offering == null) { throw new CloudRuntimeException("The backed up volume's disk offering is missing"); }
        final VolumeVO sourceVolume = volumeDao.findByUuid(source.getUuid());
        VolumeVO restored = new VolumeVO(Volume.Type.DATADISK, null, backup.getZoneId(), backup.getDomainId(),
                backup.getAccountId(), 0, null, source.getSize(), null, null, null);
        restored.setUuid(UUID.randomUUID().toString());
        restored.setName(AblestackBackupFrameworkUtils.buildRestoredVolumeName(
                sourceVolume != null ? sourceVolume.getName() : null, source.getUuid()));
        restored.setProvisioningType(offering.getProvisioningType());
        restored.setUpdated(new Date());
        restored.setRemoved(null);
        restored.setDisplayVolume(true);
        restored.setPoolId(pool.getId());
        restored.setPoolType(pool.getPoolType());
        restored.setPath(restored.getUuid());
        restored.setState(Volume.State.Copying);
        restored.setSize(source.getSize());
        restored.setDiskOfferingId(offering.getId());
        restored.setDeviceId(AblestackBackupRestoreDeviceIds.nextAvailable(volumeDao.findByInstance(targetVm.getId()),
                hypervisorCapabilitiesDao.getMaxDataVolumesLimit(targetVm.getHypervisorType(), "default")));
        restored.setFormat(pool.getPoolType() == Storage.StoragePoolType.RBD ? Storage.ImageFormat.RAW : Storage.ImageFormat.QCOW2);
        Pair<Boolean, String> result = restoreStagedVolumes(targetVm, backup, hostIdentifier, Collections.singletonList(restored),
                Collections.singletonList(source.getUuid()), true, offering);
        if (Boolean.TRUE.equals(result.first())) {
            volumeDao.persist(restored);
            return new Pair<>(true, restored.getUuid());
        }
        return result;
    }

    private Pair<Boolean, String> restoreStagedVm(VirtualMachine vm, Backup backup, String hostIdentifier) {
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(getBackupDetail(backup, ThirdPartyBackupManifest.DETAIL_KEY));
        manifest.validate(true);
        List<VolumeVO> targets = volumeDao.findByInstance(vm.getId()).stream()
                .sorted(Comparator.comparingLong(VolumeVO::getDeviceId)).collect(Collectors.toList());
        List<ThirdPartyBackupManifest.Volume> sources = manifest.getVolumes().stream()
                .sorted(Comparator.comparingLong(volume -> volume.deviceId)).collect(Collectors.toList());
        if (targets.size() != sources.size()) { throw new CloudRuntimeException("VM volume count differs from the selected backup"); }
        for (int i = 0; i < targets.size(); i++) {
            if (targets.get(i).getDeviceId() != sources.get(i).deviceId || targets.get(i).getSize() < sources.get(i).provisionedBytes) {
                throw new CloudRuntimeException("VM volume device or capacity differs from the selected backup");
            }
        }
        return restoreStagedVolumes(vm, backup, hostIdentifier, targets, sources.stream().map(v -> v.uuid).collect(Collectors.toList()), false, null);
    }

    private Pair<Boolean, String> restoreStagedVolumes(VirtualMachine vm, Backup backup, String hostIdentifier, List<VolumeVO> targets,
            List<String> sourceUuids, boolean singleVolume, DiskOffering dataOffering) {
        Pair<List<PrimaryDataStoreTO>, List<String>> destinations = getVolumePoolsAndPaths(targets);
        final Host host;
        final ThirdPartyBackupRestore.Plan plan;
        // Queue registration must precede another request's load comparison, including across management servers.
        try (ThirdPartyBackupVolumeService.Lease lifecycle = thirdPartyBackupVolumeService.acquireLifecycle(backup.getVmId())) {
            preflightRestoreRetention(backup);
            long requiredBytes = singleVolume ? targets.get(0).getSize()
                    : ThirdPartyBackupManifest.fromJson(getBackupDetail(backup, ThirdPartyBackupManifest.DETAIL_KEY)).getRequiredStagingBytes();
            // Waiting for this VM's retention reconciliation must not hold the
            // placement lock used by restores of unrelated VMs/providers.
            try (ThirdPartyBackupVolumeService.Lease placement = thirdPartyBackupVolumeService.acquireRestorePlacement()) {
                host = thirdPartyBackupVolumeService.selectRestoreHost(vm, getName(),
                        targets.stream().map(VolumeVO::getPoolId).collect(Collectors.toList()), hostIdentifier, requiredBytes, candidate -> isRestoreClientReady(candidate, backup.getZoneId()));
                plan = thirdPartyBackupVolumeService.prepareRestore(backup, host, sourceUuids,
                        targets.stream().map(VolumeVO::getSize).collect(Collectors.toList()), vm.getInstanceName(), BackupDataOperationTimeout.value());
            }
        }
        AblestackCommvaultRestoreBackupCommand command = new AblestackCommvaultRestoreBackupCommand();
        command.setPrimaryStorageCapacityBufferPercent(plan.getPrimaryStorageCapacityBufferPercent());
        command.setVolumeRestorePlan(plan);
        command.setRestoreJobId(plan.jobId);
        command.setBackupPath(plan.destination);
        command.setVmName(vm.getInstanceName());
        command.setRestoreVolumePools(destinations.first());
        command.setRestoreVolumePaths(destinations.second());
        command.setOwnedRbdSnapshots(AblestackRestoreSnapshotOwnership.collect(vm, targets, destinations.second(), backupDao, backupOfferingDao));
        command.setRestoreVolumeProvisioningTypes(targets, destinations.second());
        command.setRestoreVolumeAllocation(backupVolumeAllocationService.configureRestore(backup, host,
                command.getRestoreJobId(), targets, destinations.second()));
        command.setBackupVolumesUUIDs(sourceUuids);
        command.setVmExists(singleVolume ? null : vm.getRemoved() == null);
        command.setVmState(vm.getState());
        command.setRestoreVolumeUUID(singleVolume ? sourceUuids.get(0) : null);
        command.setRestorePlan(createRestorePlan(singleVolume && AblestackBackupFrameworkUtils.requiresRunningVmAttach(vm.getState())));
        command.setCacheMode(dataOffering == null || dataOffering.getCacheMode() == null ? null : dataOffering.getCacheMode().toString());
        if (singleVolume) {
            AblestackRestoreVolumeAttachment.configure(command, vm, targets.get(0), destinations.first().get(0), dataOffering, vmInstanceDetailsDao);
        }
        command.setTimeout(BackupDataOperationTimeout.value());
        command.setWaitForCompletion(false);
        trackRestoreJob(backup, plan.jobId, host);
        thirdPartyBackupVolumeService.trackRestore(backup, host, volumeRestoreTransfer(backup, host));
        try {
            thirdPartyBackupVolumeService.markRestoreDispatch(backup, plan);
            BackupAnswer answer = sendAndWaitForRestore(host.getId(), command, plan.jobId);
            if (answer == null || !answer.getResult()) {
                updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "FAILED");
            }
            return new Pair<>(answer != null && answer.getResult(), answer == null ? "Restore Worker Host returned no response" : answer.getDetails());
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            throw new CloudRuntimeException("Unable to start or await volume restore on the Worker Host", e);
        }
    }

    private boolean isRestoreClientReady(Host host, long zoneId) {
        AblestackCommvaultClient client = getClient(zoneId);
        String clientId = client.getClientId(host.getName());
        // The source subclient and backup Job remain those in the manifest. Only a registered,
        // ready Linux File System Client can receive this operation's staging files.
        return StringUtils.isNotBlank(clientId) && "29".equals(client.getApplicationId(clientId)) && client.getClientProps(clientId);
    }

    private ThirdPartyBackupVolumeService.RestoreTransfer volumeRestoreTransfer(Backup backup, Host host) {
        return new ThirdPartyBackupVolumeService.RestoreTransfer() {
            @Override
            public ThirdPartyBackupRestore.Result restore(ThirdPartyBackupRestore.Request request, ThirdPartyBackupRestore.Result saved) {
                // Accepted or uncertain requests only poll/recover their saved operation.
                // Keep retention renewal in background reconciliation and before new submissions;
                // repeated catalog scans must not delay an existing Job's completion receipt.
                if (saved != null && (StringUtils.isNotBlank(saved.jobId) || saved.recoveryOnly)) {
                    return getClient(backup.getZoneId()).restoreVolumeArtifact(request, host.getName(), saved);
                }
                try { protectVolumeRetention(backup, true, true); }
                catch (RuntimeException error) {
                    if (restoreRetentionTemporarilyUnavailable(error)) {
                        throw new ThirdPartyBackupTransferBusyException("Commvault restore retention preflight is waiting: " + error.getMessage());
                    }
                    // No restore request has reached Commvault. Do not leave a false
                    // submission intent that can only search for a nonexistent Job.
                    throw new ThirdPartyBackupSubmissionException("Commvault restore retention preflight failed: " + error.getMessage(), error);
                }
                return getClient(backup.getZoneId()).restoreVolumeArtifact(request, host.getName(), saved);
            }

            @Override
            public ThirdPartyBackupRestore.Result link(ThirdPartyBackupRestore.Request request, ThirdPartyBackupRestore.Result saved, String jobId) {
                return getClient(backup.getZoneId()).linkVolumeRestore(request, host.getName(), saved, jobId);
            }
        };
    }

    void preflightRestoreRetention(Backup backup) {
        try { protectVolumeRetention(backup, true, true); }
        catch (RuntimeException error) {
            if (!restoreRetentionTemporarilyUnavailable(error)) { throw error; }
            // Every new Worker transfer checks retention again before it can submit any data IO.
            // Queue transient preflight outages instead of rejecting an otherwise valid request.
            LOG.info("Commvault restore retention will be checked by the Worker before transfer [{}]: {}", backup.getUuid(), error.getMessage());
        }
    }

    private boolean restoreRetentionTemporarilyUnavailable(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof CommvaultChainRetention.Busy || current instanceof AblestackCommvaultClient.CatalogUnavailable) { return true; }
        }
        return false;
    }

    @Override
    public void reconcileRestoreJob(Backup backup) {
        resumeStagedRestore(backup);
    }

    private void resumeStagedRestore(Backup backup) {
        loadBackupDetailsIfNeeded(backup);
        String json = getBackupDetail(backup, ThirdPartyBackupRestore.PLAN_KEY);
        if (StringUtils.isBlank(json)) { return; }
        if (!"COMPLETED".equals(backup.getDetail(ThirdPartyBackupRestore.CLEANUP_STATE_KEY))) {
            try { protectVolumeRetention(backup, true, true); }
            catch (RuntimeException error) {
                LOG.warn("Commvault active restore protection remains pending [{}]: {}", backup.getUuid(), error.getMessage());
            }
        }
        ThirdPartyBackupRestore.Plan plan = new Gson().fromJson(json, ThirdPartyBackupRestore.Plan.class);
        Host host = hostDao.findById(plan.hostId);
        if (host != null) { thirdPartyBackupVolumeService.trackRestore(backup, host, volumeRestoreTransfer(backup, host)); }
    }

    private void validateRestoreChainIntegrity(Backup backup) {
        if (backup == null) {
            return;
        }

        loadBackupDetailsIfNeeded(backup);
        if (ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
            if (backup.getStatus() == Backup.Status.Expired || CommvaultChainRetention.isExpired(backup)) {
                throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: the selected recovery point has expired");
            }
            ThirdPartyBackupManifest.fromJson(getBackupDetail(backup, ThirdPartyBackupManifest.DETAIL_KEY)).validate(true);
            return;
        }
        if (isLegacyBackup(backup)) {
            return;
        }
        final Set<String> visitedBackupUuids = new HashSet<>();
        Backup current = backup;
        while (current != null) {
            final String currentBackupUuid = current.getUuid();
            if (StringUtils.isNotBlank(currentBackupUuid) && !visitedBackupUuids.add(currentBackupUuid)) {
                throw new CloudRuntimeException(String.format("Unable to restore backup [%s] because the incremental backup chain contains a cycle at [%s].",
                        backup.getUuid(), currentBackupUuid));
            }

            final String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (StringUtils.isBlank(parentBackupUuid)) {
                return;
            }

            final Backup parentBackup = backupDao.findByUuid(parentBackupUuid);
            if (parentBackup == null) {
                throw new CloudRuntimeException(String.format("Unable to restore backup [%s] because parent backup [%s] is missing from the incremental chain.",
                        backup.getUuid(), parentBackupUuid));
            }

            loadBackupDetailsIfNeeded(parentBackup);
            current = parentBackup;
        }
    }

    private boolean isLegacyBackup(Backup backup) {
        return getBackupDetail(backup, DETAIL_BACKUP_ENGINE) == null;
    }

    private LinkedHashMap<String, List<String>> restoreBackupSourcesOnAdditionalHosts(AblestackCommvaultClient client, Backup backup, String executionHostName) {
        if (!BACKUP_ENGINE_RBD_DIFF.equals(getBackupDetail(backup, DETAIL_BACKUP_ENGINE))) {
            return new LinkedHashMap<>();
        }

        LinkedHashMap<String, List<String>> additionalHosts = new LinkedHashMap<>();
        for (Map.Entry<String, Backup> entry : getBackupChainStageHosts(backup).entrySet()) {
            String stageHost = entry.getKey();
            if (StringUtils.isBlank(stageHost) || Objects.equals(stageHost, executionHostName)) {
                continue;
            }
            List<String> restoreSourcePaths = getRestoreSourcePathsForStageHost(backup, stageHost);
            restoreBackupPathsOnStageHost(client, entry.getValue(), restoreSourcePaths);
            additionalHosts.put(stageHost, restoreSourcePaths);
        }
        return additionalHosts;
    }

    private void restoreBackupPathsOnStageHost(AblestackCommvaultClient client, Backup backup, List<String> restoreSourcePaths) {
        final Pair<String, String> externalIdParts = parseExternalId(backup.getExternalId());
        final String jobId = externalIdParts.second();
        String jobDetails = client.getJobDetails(jobId);
        if (jobDetails == null) {
            throw new CloudRuntimeException("Failed to get job details commvault api");
        }

        JSONObject jsonObject = new JSONObject(jobDetails);
        String endTime = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("detailInfo").get("endTime"));
        String subclientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("subclientId"));
        String displayName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("displayName"));
        String clientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientId"));
        String companyId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("company").get("companyId"));
        String companyName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("company").get("companyName"));
        String instanceName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceName"));
        String appName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("appName"));
        String applicationId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("applicationId"));
        String clientName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientName"));
        String backupsetId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetId"));
        String instanceId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceId"));
        String backupsetName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetName"));
        String commCellId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("commcell").get("commCellId"));
        String backupsetGUID = client.getVmBackupSetGuid(clientName, backupsetName);
        if (backupsetGUID == null) {
            throw new CloudRuntimeException("Failed to get vm backup set guid commvault api");
        }

        ensureStageHostHasCapacityForRestore(backup, clientName, restoreSourcePaths);
        String restoreJobId = client.restoreFullVM(subclientId, displayName, backupsetGUID, clientId, companyId, companyName, instanceName,
                appName, applicationId, clientName, backupsetId, instanceId, backupsetName, commCellId, endTime, restoreSourcePaths);
        if (restoreJobId == null) {
            throw new CloudRuntimeException("Failed to restore Full VM commvault api");
        }

        final AblestackCommvaultClient.JobStatusResult jobResult = client.getJobStatusResult(restoreJobId);
        if (!isCommvaultJobCompleted(jobResult)) {
            throw new CloudRuntimeException("Failed to restore Full VM commvault api. "
                    + formatCommvaultJobResult(restoreJobId, jobResult));
        }
    }

    private void cleanupBackupPathsOnAdditionalHosts(Map<String, List<String>> hostPaths) {
        if (hostPaths == null || hostPaths.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : hostPaths.entrySet()) {
            String hostName = entry.getKey();
            if (StringUtils.isBlank(hostName)) {
                continue;
            }
            HostVO host = hostDao.findByName(hostName);
            if (host == null) {
                continue;
            }
            try {
                cleanupBackupPathsOnHost(host, entry.getValue());
            } catch (Exception e) {
                LOG.warn("Failed to cleanup Commvault restore source paths {} on host [{}]", entry.getValue(), hostName, e);
            }
        }
    }

    private void cleanupBackupPathsOnHost(HostVO host, List<String> backupPaths) {
        if (host == null || CollectionUtils.isEmpty(backupPaths)) {
            return;
        }
        try {
            final Answer answer = agentManager.send(host.getId(), new AblestackCommvaultCleanupCommand(backupPaths, getBackupStageRootPath()));
            if (answer == null || !answer.getResult()) {
                LOG.warn("Failed to cleanup Commvault paths {} on host [{}]: {}", backupPaths, host.getName(),
                        answer != null ? answer.getDetails() : "no answer received");
            }
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            LOG.warn("Failed to cleanup Commvault paths {} on host [{}]", backupPaths, host.getName(), e);
        }
    }

    private void cleanupBackupStagingPathFromDetails(Backup backup) {
        if (backup == null || StringUtils.isBlank(backup.getExternalId())) {
            return;
        }
        loadBackupDetailsIfNeeded(backup);
        final String stageHostName = getBackupDetail(backup, DETAIL_STAGE_HOST);
        if (StringUtils.isBlank(stageHostName)) {
            LOG.warn("Skipping Commvault staging cleanup for backup [{}] because stage host detail is missing", backup.getUuid());
            return;
        }
        final String backupPath;
        try {
            backupPath = backup.getExternalId().contains(",") ? parseExternalId(backup.getExternalId()).first() : backup.getExternalId();
        } catch (CloudRuntimeException e) {
            LOG.warn("Skipping Commvault staging cleanup for backup [{}] due to invalid externalId [{}]",
                    backup.getUuid(), backup.getExternalId());
            return;
        }
        HostVO stageHost = hostDao.findByName(stageHostName);
        if (stageHost == null) {
            LOG.warn("Skipping Commvault staging cleanup for backup [{}] because stage host [{}] was not found",
                    backup.getUuid(), stageHostName);
            return;
        }
        cleanupBackupPathsOnHost(stageHost, Collections.singletonList(backupPath));
    }

    private boolean isSameHost(HostVO firstHost, HostVO secondHost) {
        return firstHost != null && secondHost != null && Objects.equals(firstHost.getId(), secondHost.getId());
    }

    private String getLegacyBackupFileName(Backup.VolumeInfo backupVolumeInfo) {
        String diskType = Volume.Type.ROOT.equals(backupVolumeInfo.getType()) ? "root" : "datadisk";
        return String.format("%s.%s.qcow2", diskType, backupVolumeInfo.getUuid());
    }

    // 백업에서 새 인스턴스 생성
    @Override
    public Pair<Boolean, String> restoreBackupToVM(VirtualMachine vm, Backup backup, String hostIp, String dataStoreUuid, boolean quickRestore) {
        return restoreVMBackup(vm, backup);
    }

    @Override
    public boolean supportsDetachedRestoreOrchestration() {
        return true;
    }

    @Override
    public Pair<Boolean, String> startRestoreBackupToVM(VirtualMachine vm, Backup backup, String hostIp,
            String dataStoreUuid, boolean quickRestore) {
        detachedRestoreStart.set(true);
        try {
            return restoreBackupToVM(vm, backup, hostIp, dataStoreUuid, quickRestore);
        } finally {
            detachedRestoreStart.remove();
        }
    }

    // 가상머신 백업 복원
    @Override
    public boolean restoreVMFromBackup(VirtualMachine vm, Backup backup, boolean quickRestore, Long hostId) {
        return restoreVMBackup(vm, backup).first();
    }

    @Override
    public boolean startRestoreVMFromBackup(VirtualMachine vm, Backup backup, boolean quickRestore, Long hostId) {
        detachedRestoreStart.set(true);
        try {
            return restoreVMFromBackup(vm, backup, quickRestore, hostId);
        } finally {
            detachedRestoreStart.remove();
        }
    }

    private Pair<Boolean, String> restoreVMBackup(VirtualMachine vm, Backup backup) {
        thirdPartyBackupStagingService.requireEnabled();
        validateCommvaultRestoreSnapshotCompatibility(vm);
        loadBackupDetailsIfNeeded(backup);
        if (ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
            return restoreStagedVm(vm, backup, null);
        }
        validateRestoreChainIntegrity(backup);
        try {
            String commvaultServer = getUrlDomain(CommvaultUrl.value());
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException(String.format("Failed to convert API to HOST : %s", e));
        }
        final AblestackCommvaultClient client = getClient(vm.getDataCenterId());
        final String externalId = backup.getExternalId();
        final Pair<String, String> externalIdParts = parseExternalId(externalId);
        final String path = externalIdParts.first();
        final String restoreSourcePath = getRestoreBackupRootPath(backup);
        final String jobId = externalIdParts.second();
        String jobDetails = client.getJobDetails(jobId);
        if (jobDetails == null) {
            throw new CloudRuntimeException("Failed to get job details commvault api");
        }
        JSONObject jsonObject = new JSONObject(jobDetails);
        String endTime = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("detailInfo").get("endTime"));
        String subclientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("subclientId"));
        String displayName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("displayName"));
        String clientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientId"));
        String companyId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("company").get("companyId"));
        String companyName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("company").get("companyName"));
        String instanceName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceName"));
        String appName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("appName"));
        String applicationId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("applicationId"));
        String clientName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientName"));
        String backupsetId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetId"));
        String instanceId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceId"));
        String backupsetName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetName"));
        String commCellId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("commcell").get("commCellId"));
        String backupsetGUID = client.getVmBackupSetGuid(clientName, backupsetName);
        if (backupsetGUID == null) {
            throw new CloudRuntimeException("Failed to get vm backup set guid commvault api");
        }
        // 복원된 호스트 정의
        final HostVO restoreHost = hostDao.findByName(clientName);
        final HostVO restoreHostVO = hostDao.findById(restoreHost.getId());
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_STATE_DETAIL, "RUNNING");
        updateBackupDetail(backup, AblestackBackupFrameworkUtils.RESTORE_JOB_STEP_DETAIL, "COMMVAULT_RESTORE");
        final LinkedHashMap<String, List<String>> additionalSourceHostPaths = restoreBackupSourcesOnAdditionalHosts(client, backup, clientName);
        final List<String> restoreSourcePaths = getRestoreSourcePathsForStageHost(backup, clientName);
        LOG.info(String.format("Restoring vm %s from backup %s on the Commvault Backup Provider", vm, backup));
        try {
            ensureStageHostHasCapacityForRestore(backup, clientName, restoreSourcePaths);
            String jobId2 = client.restoreFullVM(subclientId, displayName, backupsetGUID, clientId, companyId, companyName, instanceName, appName, applicationId, clientName, backupsetId, instanceId, backupsetName, commCellId, endTime, restoreSourcePaths);
            if (jobId2 != null) {
                final AblestackCommvaultClient.JobStatusResult jobResult = client.getJobStatusResult(jobId2);
                if (isCommvaultJobCompleted(jobResult)) {
                List<String> backedVolumesUUIDs = backup.getBackedUpVolumes().stream()
                        .sorted(Comparator.comparingLong(Backup.VolumeInfo::getDeviceId))
                        .map(Backup.VolumeInfo::getUuid)
                        .collect(Collectors.toList());

                List<VolumeVO> restoreVolumes = volumeDao.findByInstance(vm.getId()).stream()
                        .sorted(Comparator.comparingLong(VolumeVO::getDeviceId))
                        .collect(Collectors.toList());

                LOG.debug("Restoring vm {} from backup {} on the Commvault Backup Provider", vm, backup);
                final String restoreJobId = AblestackBackupFrameworkUtils.createRestoreAttemptJobId(getName(), backup.getUuid(),
                        vm.getInstanceName(), null);
                AblestackCommvaultRestoreBackupCommand restoreCommand = new AblestackCommvaultRestoreBackupCommand();
                restoreCommand.setPrimaryStorageCapacityBufferPercent(BackupManager.RestorePrimaryStorageCapacityBufferPercent.value());
                restoreCommand.setRestoreJobId(restoreJobId);
                LOG.info(restoreSourcePath);
                restoreCommand.setBackupPath(restoreSourcePath);
                restoreCommand.setVmName(vm.getName());
                restoreCommand.setBackupVolumesUUIDs(backedVolumesUUIDs);
                if (isLegacyBackup(backup)) {
                    restoreCommand.setBackupFiles(backup.getBackedUpVolumes().stream()
                            .sorted(Comparator.comparingLong(Backup.VolumeInfo::getDeviceId))
                            .map(this::getLegacyBackupFileName)
                            .collect(Collectors.toList()));
                } else {
                    restoreCommand.setBackupFiles(backup.getBackedUpVolumes().stream()
                            .sorted(Comparator.comparingLong(Backup.VolumeInfo::getDeviceId))
                            .map(volume -> getRestoreBackupFilePath(backup, volume))
                            .collect(Collectors.toList()));
                    restoreCommand.setBackupFileChains(getBackupFileChains(backup.getBackedUpVolumes(), backup));
                }
                restoreCommand.setVolumeChainStates(getVolumeChainStates(backup.getBackedUpVolumes(), backup));
                Pair<List<PrimaryDataStoreTO>, List<String>> volumePoolsAndPaths = getVolumePoolsAndPaths(restoreVolumes);
                restoreCommand.setRestoreVolumePools(volumePoolsAndPaths.first());
                restoreCommand.setRestoreVolumePaths(volumePoolsAndPaths.second());
                restoreCommand.setOwnedRbdSnapshots(AblestackRestoreSnapshotOwnership.collect(vm, restoreVolumes, volumePoolsAndPaths.second(), backupDao, backupOfferingDao));
                restoreCommand.setRestoreVolumeProvisioningTypes(restoreVolumes, volumePoolsAndPaths.second());
                restoreCommand.setRestoreVolumeAllocation(backupVolumeAllocationService.configureRestore(backup, restoreHost,
                        restoreCommand.getRestoreJobId(), restoreVolumes, volumePoolsAndPaths.second()));
                restoreCommand.setVmExists(vm.getRemoved() == null);
                restoreCommand.setVmState(vm.getState());
                restoreCommand.setRestorePlan(createRestorePlan(false));
                restoreCommand.setTimeout(BackupDataOperationTimeout.value());
                restoreCommand.setHostName(null);
                restoreCommand.setBackupSourceHosts(new ArrayList<>(additionalSourceHostPaths.keySet()));
                restoreCommand.setWaitForCompletion(false);
                trackRestoreJob(backup, restoreJobId, restoreHost);
                trackRestoreSourcePaths(backup, restoreHostVO, restoreSourcePaths, additionalSourceHostPaths, null, null);

                BackupAnswer answer;
                try {
                    LOG.info("{} phase=[RESTORE_COMMAND_SEND], restoreJobId=[{}], jobLog=[{}], vmId=[{}], vmName=[{}], "
                                    + "backupId=[{}], backupUuid=[{}], restoreHostId=[{}], restoreHostName=[{}], backupPath=[{}], "
                                    + "commvaultRestoreJobId=[{}]",
                            RESTORE_TRACE, restoreJobId, AblestackBackupFrameworkUtils.getAsyncRestoreJobLogPath(restoreJobId),
                            vm.getId(), vm.getInstanceName(), backup.getId(), backup.getUuid(), restoreHost.getId(), restoreHost.getName(),
                            restoreSourcePath, jobId2);
                    answer = sendAndWaitForRestore(restoreHost.getId(), restoreCommand, restoreJobId);
                } catch (AgentUnavailableException e) {
                    throw new CloudRuntimeException("Unable to contact backend control plane to initiate backup");
                } catch (OperationTimedoutException e) {
                    throw new CloudRuntimeException("Operation to restore backup timed out, please try again");
                }
                if (!answer.getResult()) {
                    cleanupBackupPathsOnHost(restoreHostVO, Collections.singletonList(restoreSourcePath));
                }
                LOG.info("{} phase=[RESTORE_COMMAND_DONE], restoreJobId=[{}], vmId=[{}], vmName=[{}], backupId=[{}], "
                                + "backupUuid=[{}], restoreHostId=[{}], restoreHostName=[{}], result=[{}], details=[{}]",
                        RESTORE_TRACE, restoreJobId, vm.getId(), vm.getInstanceName(), backup.getId(), backup.getUuid(),
                        restoreHost.getId(), restoreHost.getName(), answer != null && answer.getResult(), answer != null ? answer.getDetails() : null);
                return new Pair<>(answer.getResult(), answer.getDetails());
                } else {
                    throw new CloudRuntimeException("Failed to restore Full VM commvault api. "
                            + formatCommvaultJobResult(jobId2, jobResult));
                }
            } else {
                throw new CloudRuntimeException("Failed to restore Full VM commvault api");
            }
        } finally {
            if (!Boolean.TRUE.equals(detachedRestoreStart.get())) {
                cleanupBackupPathsOnHost(restoreHostVO, restoreSourcePaths);
                cleanupBackupPathsOnAdditionalHosts(additionalSourceHostPaths);
            }
        }
    }

    private Pair<List<PrimaryDataStoreTO>, List<String>> getVolumePoolsAndPaths(List<VolumeVO> volumes) {
        List<PrimaryDataStoreTO> volumePools = new ArrayList<>();
        List<String> volumePaths = new ArrayList<>();
        for (VolumeVO volume : volumes) {
            StoragePoolVO storagePool = primaryDataStoreDao.findById(volume.getPoolId());
            if (Objects.isNull(storagePool)) {
                throw new CloudRuntimeException("Unable to find storage pool associated to the volume");
            }

            DataStore dataStore = dataStoreMgr.getDataStore(storagePool.getId(), DataStoreRole.Primary);
            volumePools.add(dataStore != null ? (PrimaryDataStoreTO)dataStore.getTO() : null);

            String volumePathPrefix = getVolumePathPrefix(storagePool);
            volumePaths.add(AblestackBackupFrameworkUtils.resolveBackupVolumePath(volumePathPrefix, volume.getPath(), storagePool.getPoolType()));
        }
        return new Pair<>(volumePools, volumePaths);
    }

    private String getVolumePathPrefix(StoragePoolVO storagePool) {
        String volumePathPrefix;
        if (ScopeType.HOST.equals(storagePool.getScope()) ||
                Storage.StoragePoolType.SharedMountPoint.equals(storagePool.getPoolType()) ||
                Storage.StoragePoolType.RBD.equals(storagePool.getPoolType())) {
            volumePathPrefix = storagePool.getPath();
        } else {
            // Should be Storage.StoragePoolType.NetworkFilesystem
            volumePathPrefix = String.format("/mnt/%s", storagePool.getUuid());
        }
        return volumePathPrefix;
    }

    // 백업 볼륨 복원 및 연결
    @Override
    public Pair<Boolean, String> restoreBackedUpVolume(Backup backup, Backup.VolumeInfo backupVolumeInfo, String hostIp, String dataStoreUuid, Pair<String, VirtualMachine.State> vmNameAndState, VirtualMachine targetVm, boolean quickRestore) {
        thirdPartyBackupStagingService.requireEnabled();
        loadBackupDetailsIfNeeded(backup);
        if (ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
            return restoreStagedVolume(backup, backupVolumeInfo, hostIp, dataStoreUuid, targetVm);
        }
        validateRestoreChainIntegrity(backup);
        loadBackupDetailsIfNeeded(backup);
        try {
            String commvaultServer = getUrlDomain(CommvaultUrl.value());
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException(String.format("Failed to convert API to HOST : %s", e));
        }
        final String externalId = backup.getExternalId();
        final Long zoneId = backup.getZoneId();
        final AblestackCommvaultClient client = getClient(zoneId);
        final Pair<String, String> externalIdParts = parseExternalId(externalId);
        final String path = externalIdParts.first();
        final String restoreSourcePath = getRestoreBackupRootPath(backup);
        final String jobId = externalIdParts.second();
        String jobDetails = client.getJobDetails(jobId);
        if (jobDetails == null) {
            throw new CloudRuntimeException("Failed to get job details commvault api");
        }
        JSONObject jsonObject = new JSONObject(jobDetails);
        String endTime = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("detailInfo").get("endTime"));
        String subclientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("subclientId"));
        String displayName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("displayName"));
        String clientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientId"));
        String companyId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("company").get("companyId"));
        String companyName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("company").get("companyName"));
        String instanceName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceName"));
        String appName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("appName"));
        String applicationId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("applicationId"));
        String clientName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientName"));
        String backupsetId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetId"));
        String instanceId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceId"));
        String backupsetName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetName"));
        String commCellId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("commcell").get("commCellId"));
        String backupsetGUID = client.getVmBackupSetGuid(clientName, backupsetName);
        if (backupsetGUID == null) {
            throw new CloudRuntimeException("Failed to get vm backup set guid commvault api");
        }
        HostVO restoreHost = hostDao.findByName(clientName);
        if (restoreHost == null) {
            restoreHost = hostDao.findByIp(clientName);
        }
        final HostVO restoreHostVO = restoreHost != null ? hostDao.findById(restoreHost.getId()) : null;
        final List<String> restoreSourcePaths = getRestoreSourcePathsForStageHost(backup, clientName);
        final LinkedHashMap<String, List<String>> additionalSourceHostPaths = restoreBackupSourcesOnAdditionalHosts(client, backup, clientName);
        HostVO commandHostForCleanup = null;
        try {
            ensureStageHostHasCapacityForRestore(backup, clientName, restoreSourcePaths);
            String jobId2 = client.restoreFullVM(subclientId, displayName, backupsetGUID, clientId, companyId, companyName, instanceName, appName, applicationId, clientName, backupsetId, instanceId, backupsetName, commCellId, endTime, restoreSourcePaths);
            if (jobId2 != null) {
                final AblestackCommvaultClient.JobStatusResult jobResult = client.getJobStatusResult(jobId2);
                if (isCommvaultJobCompleted(jobResult)) {
                    final VolumeVO volume = volumeDao.findByUuid(backupVolumeInfo.getUuid());
                    final DiskOffering diskOffering = diskOfferingDao.findByUuid(backupVolumeInfo.getDiskOfferingId());
                    if (diskOffering == null) {
                        throw new CloudRuntimeException(String.format("Unable to find disk offering [%s] for backed up volume [%s]",
                                backupVolumeInfo.getDiskOfferingId(), backupVolumeInfo.getUuid()));
                    }
                    final Backup.VolumeInfo matchingVolume = getBackedUpVolumeInfo(backup.getBackedUpVolumes(), backupVolumeInfo.getUuid())
                            .orElseThrow(() -> new CloudRuntimeException(String.format(
                                    "Unable to find volume %s in the list of backed up volumes for backup %s, cannot proceed with restore",
                                    backupVolumeInfo.getUuid(), backup)));
                    String cacheMode = diskOffering.getCacheMode() == null ? null : diskOffering.getCacheMode().toString();
                    final VMInstanceVO vm = vmInstanceDao.findVMByInstanceName(vmNameAndState.first());
                    if (vm == null) { throw new CloudRuntimeException("Unable to find target VM for DATA restore"); }
                    StoragePoolVO pool = primaryDataStoreDao.findByUuid(dataStoreUuid);
                    if (pool == null) {
                        List<StoragePoolVO> pools = primaryDataStoreDao.findPoolByName(dataStoreUuid);
                        if (CollectionUtils.isNotEmpty(pools)) {
                            pool = pools.get(0);
                        }
                    }
                    if (pool == null) {
                        throw new CloudRuntimeException(String.format("Unable to find primary storage pool for restore target [%s]", dataStoreUuid));
                    }
                    HostVO vmHost = hostDao.findByIp(hostIp);
                    if (vmHost == null) {
                        vmHost = hostDao.findByName(hostIp);
                    }
                    if (vmHost == null) {
                        throw new CloudRuntimeException(String.format("Unable to find VM host [%s] for Commvault volume restore", hostIp));
                    }
                    commandHostForCleanup = vmHost;
                    // 복원된 호스트 정의
                    restoreHost = hostDao.findByName(clientName);
                    if (restoreHost == null) {
                        restoreHost = hostDao.findByIp(clientName);
                    }
                    if (restoreHost == null) {
                        throw new CloudRuntimeException(String.format("Unable to find restore host [%s] for Commvault volume restore", clientName));
                    }
                    LOG.info(String.format("Restoring volume %s from backup %s on the Commvault Backup Provider", backupVolumeInfo.getUuid(), backup));
                    LOG.debug("Restoring vm volume {} from backup {} on the Commvault Backup Provider", backupVolumeInfo, backup);
                    VolumeVO restoredVolume = new VolumeVO(Volume.Type.DATADISK, null, backup.getZoneId(),
                            backup.getDomainId(), backup.getAccountId(), 0, null,
                            backup.getSize(), null, null, null);
                    String volumeUUID = UUID.randomUUID().toString();
                    String volumeName = volume != null ? volume.getName() : backupVolumeInfo.getUuid();
                    restoredVolume.setName("RestoredVol-" + volumeName);
                    restoredVolume.setProvisioningType(diskOffering.getProvisioningType());
                    restoredVolume.setUpdated(new Date());
                    restoredVolume.setUuid(volumeUUID);
                    restoredVolume.setRemoved(null);
                    restoredVolume.setDisplayVolume(true);
                    restoredVolume.setPoolId(pool.getId());
                    restoredVolume.setPoolType(pool.getPoolType());
                    restoredVolume.setPath(restoredVolume.getUuid());
                    restoredVolume.setState(Volume.State.Copying);
                    restoredVolume.setSize(backupVolumeInfo.getSize());
                    restoredVolume.setDiskOfferingId(diskOffering.getId());
                    restoredVolume.setDeviceId(AblestackBackupRestoreDeviceIds.nextAvailable(volumeDao.findByInstance(vm.getId()),
                            hypervisorCapabilitiesDao.getMaxDataVolumesLimit(vm.getHypervisorType(), "default")));
                    if (pool.getPoolType() != Storage.StoragePoolType.RBD) {
                        restoredVolume.setFormat(Storage.ImageFormat.QCOW2);
                    } else {
                        restoredVolume.setFormat(Storage.ImageFormat.RAW);
                    }

                    final String restoreJobId = AblestackBackupFrameworkUtils.createRestoreAttemptJobId(getName(), backup.getUuid(),
                            vmNameAndState.first(), volumeUUID);
                    AblestackCommvaultRestoreBackupCommand restoreCommand = new AblestackCommvaultRestoreBackupCommand();
                    restoreCommand.setPrimaryStorageCapacityBufferPercent(BackupManager.RestorePrimaryStorageCapacityBufferPercent.value());
                    restoreCommand.setRestoreJobId(restoreJobId);
                    restoreCommand.setBackupPath(restoreSourcePath);
                    restoreCommand.setVmName(vmNameAndState.first());
                    restoreCommand.setBackupFiles(Collections.singletonList(isLegacyBackup(backup) ? getLegacyBackupFileName(matchingVolume) : getRestoreBackupFilePath(backup, matchingVolume)));
                    if (!isLegacyBackup(backup)) {
                        restoreCommand.setBackupFileChains(Collections.singletonList(getBackupFileChain(matchingVolume, backup)));
                    }
                    restoreCommand.setVolumeChainStates(getVolumeChainStates(Collections.singletonList(matchingVolume), backup));
                    restoreCommand.setRestoreVolumePaths(Collections.singletonList(String.format("%s/%s", getVolumePathPrefix(pool), volumeUUID)));
                    restoreCommand.setRestoreVolumeProvisioningTypes(Collections.singletonList(restoredVolume), restoreCommand.getRestoreVolumePaths());
                    restoreCommand.setRestoreVolumeAllocation(backupVolumeAllocationService.configureRestore(backup, vmHost,
                            restoreCommand.getRestoreJobId(), Collections.singletonList(restoredVolume), restoreCommand.getRestoreVolumePaths()));
                    DataStore dataStore = dataStoreMgr.getDataStore(pool.getId(), DataStoreRole.Primary);
                    if (dataStore == null) {
                        throw new CloudRuntimeException(String.format("Unable to get primary datastore TO for pool [%s] while restoring volume [%s]",
                                pool.getUuid(), backupVolumeInfo.getUuid()));
                    }
                    restoreCommand.setRestoreVolumePools(Collections.singletonList((PrimaryDataStoreTO) dataStore.getTO()));
                    restoreCommand.setDiskType(matchingVolume.getType().name().toLowerCase(Locale.ROOT));
                    restoreCommand.setVmExists(null);
                    restoreCommand.setVmState(vmNameAndState.second());
                    restoreCommand.setRestoreVolumeUUID(backupVolumeInfo.getUuid());
                    restoreCommand.setRestorePlan(createRestorePlan(AblestackBackupFrameworkUtils.requiresRunningVmAttach(vmNameAndState.second())));
                    AblestackRestoreVolumeAttachment.configure(restoreCommand, vm, restoredVolume,
                            (PrimaryDataStoreTO) dataStore.getTO(), diskOffering, vmInstanceDetailsDao);
                    restoreCommand.setTimeout(BackupDataOperationTimeout.value());
                    restoreCommand.setCacheMode(cacheMode);
                    restoreCommand.setHostName(restoreHost.getName());
                    restoreCommand.setBackupSourceHosts(new ArrayList<>(additionalSourceHostPaths.keySet()));
                    restoreCommand.setWaitForCompletion(false);
                    trackRestoreJob(backup, restoreJobId, vmHost);
                    trackRestoreSourcePaths(backup, restoreHostVO, restoreSourcePaths, additionalSourceHostPaths,
                            commandHostForCleanup, restoreSourcePath);

                    BackupAnswer answer;
                    try {
                        LOG.info("{} phase=[RESTORE_VOLUME_COMMAND_SEND], restoreJobId=[{}], jobLog=[{}], vmName=[{}], "
                                        + "backupId=[{}], backupUuid=[{}], backupVolumeUuid=[{}], restoredVolumeUuid=[{}], "
                                        + "commandHostId=[{}], commandHostName=[{}], restoreHostName=[{}], backupPath=[{}], "
                                        + "commvaultRestoreJobId=[{}]",
                                RESTORE_TRACE, restoreJobId, AblestackBackupFrameworkUtils.getAsyncRestoreJobLogPath(restoreJobId),
                                vmNameAndState.first(), backup.getId(), backup.getUuid(), backupVolumeInfo.getUuid(), volumeUUID,
                                vmHost.getId(), vmHost.getName(), restoreHost.getName(), restoreSourcePath, jobId2);
                        answer = sendAndWaitForRestore(vmHost.getId(), restoreCommand, restoreJobId);
                    } catch (AgentUnavailableException e) {
                        throw new CloudRuntimeException("Unable to contact backend control plane to initiate backup");
                    } catch (OperationTimedoutException e) {
                        throw new CloudRuntimeException("Operation to restore backed up volume timed out, please try again");
                    }

                    if (answer.getResult()) {
                        try {
                            volumeDao.persist(restoredVolume);
                        } catch (Exception e) {
                            throw new CloudRuntimeException("Unable to create restored volume due to: " + e);
                        }
                        LOG.info("Successfully restored volume {} from backup {} on the Commvault Backup Provider. Restored volume UUID: {}",
                                backupVolumeInfo.getUuid(), backup, restoredVolume.getUuid());
                        LOG.info("{} phase=[RESTORE_VOLUME_COMMAND_DONE], restoreJobId=[{}], vmName=[{}], backupId=[{}], "
                                        + "backupUuid=[{}], backupVolumeUuid=[{}], restoredVolumeUuid=[{}], commandHostId=[{}], "
                                        + "commandHostName=[{}], result=[{}], details=[{}]",
                                RESTORE_TRACE, restoreJobId, vmNameAndState.first(), backup.getId(), backup.getUuid(),
                                backupVolumeInfo.getUuid(), volumeUUID, vmHost.getId(), vmHost.getName(), true,
                                answer != null ? answer.getDetails() : null);
                        return new Pair<>(answer.getResult(), restoredVolume.getUuid());
                    } else {
                        cleanupBackupPathsOnHost(restoreHostVO, Collections.singletonList(restoreSourcePath));
                        LOG.warn("{} phase=[RESTORE_VOLUME_COMMAND_FAILED], restoreJobId=[{}], vmName=[{}], backupId=[{}], "
                                        + "backupUuid=[{}], backupVolumeUuid=[{}], restoredVolumeUuid=[{}], commandHostId=[{}], "
                                        + "commandHostName=[{}], result=[{}], details=[{}]",
                                RESTORE_TRACE, restoreJobId, vmNameAndState.first(), backup.getId(), backup.getUuid(),
                                backupVolumeInfo.getUuid(), volumeUUID, vmHost.getId(), vmHost.getName(), false,
                                answer != null ? answer.getDetails() : null);
                        return new Pair<>(false, StringUtils.defaultIfBlank(answer.getDetails(),
                                String.format("Restore agent returned failure for volume [%s] on host [%s]", backupVolumeInfo.getUuid(), restoreHost.getName())));
                    }
                } else {
                    String errorMessage = "Failed to restore backup for VM " + vmNameAndState.first() + ". "
                            + formatCommvaultJobResult(jobId2, jobResult);
                    LOG.error(errorMessage);
                    return new Pair<>(false, errorMessage);
                }
            } else {
                String errorMessage = "Failed to restore backup for VM " + vmNameAndState.first() + " to restore backup job commvault api";
                LOG.error(errorMessage);
                return new Pair<>(false, errorMessage);
            }
        } finally {
            if (!Boolean.TRUE.equals(detachedRestoreStart.get())) {
                cleanupBackupPathsOnHost(restoreHostVO, restoreSourcePaths);
                cleanupBackupPathsOnAdditionalHosts(additionalSourceHostPaths);
                if (commandHostForCleanup != null && !isSameHost(commandHostForCleanup, restoreHostVO)) {
                    cleanupBackupPathsOnHost(commandHostForCleanup, Collections.singletonList(restoreSourcePath));
                }
            }
        }
    }

    @Override
    public Pair<Boolean, String> startRestoreBackedUpVolume(Backup backup, Backup.VolumeInfo backupVolumeInfo,
            String hostIp, String dataStoreUuid, Pair<String, VirtualMachine.State> vmNameAndState,
            VirtualMachine targetVm, boolean quickRestore) {
        detachedRestoreStart.set(true);
        try {
            return restoreBackedUpVolume(backup, backupVolumeInfo, hostIp, dataStoreUuid, vmNameAndState,
                    targetVm, quickRestore);
        } finally {
            detachedRestoreStart.remove();
        }
    }

    private Optional<Backup.VolumeInfo> getBackedUpVolumeInfo(List<Backup.VolumeInfo> backedUpVolumes, String volumeUuid) {
        return backedUpVolumes.stream()
                .filter(v -> v.getUuid().equals(volumeUuid))
                .findFirst();
    }

    private void ensureStageHostHasCapacityForRestore(Backup backup, String clientName, List<String> restoreSourcePaths) {
        HostVO stageHost = hostDao.findByName(clientName);
        if (stageHost == null) {
            stageHost = hostDao.findByIp(clientName);
        }
        if (stageHost == null) {
            throw new CloudRuntimeException(String.format("Unable to find stage host [%s] for Commvault restore capacity check", clientName));
        }
        long requiredBytes = estimateRequiredStageBytesForRestore(backup, restoreSourcePaths);
        long bufferBytes = thirdPartyBackupStagingService.getCapacityBufferBytes(requiredBytes);
        long minimumAvailableBytes = Math.addExact(requiredBytes, bufferBytes);
        String stageRootPath = getBackupStageRootPath();
        long availableBytes = getAvailableBytesOnHostPath(stageHost, stageRootPath);
        for (String sourcePath : restoreSourcePaths) {
            getAvailableBytesOnHostPath(stageHost, sourcePath);
        }
        LOG.info("Checking Commvault restore stage capacity on host [{}]: required={} bytes, buffer={} bytes, minimumAvailable={} bytes, available={} bytes, sourcePaths={}",
                stageHost.getName(), requiredBytes, bufferBytes, minimumAvailableBytes, availableBytes, restoreSourcePaths);
        if (availableBytes < minimumAvailableBytes) {
            throw new CloudRuntimeException(String.format(
                    "Insufficient stage space on host [%s] for Commvault restore. Required at least [%d] bytes including buffer, but only [%d] bytes are available under [%s].",
                    stageHost.getName(), minimumAvailableBytes, availableBytes, stageRootPath));
        }
    }

    private void validateBackupStageCapacity(HostVO stageHost, String stageRootPath, List<VolumeVO> vmVolumes, String vmName, String backupType, String backupEngine, boolean queueOnShortage) {
        long requiredBytes = estimateRequiredStageBytesForBackup(vmVolumes);
        long bufferBytes = thirdPartyBackupStagingService.getCapacityBufferBytes(requiredBytes);
        long minimumAvailableBytes = Math.addExact(requiredBytes, bufferBytes);
        long availableBytes = thirdPartyBackupStagingService.prepareBackupStart(stageHost, stageRootPath);
        LOG.info("{} phase=[STAGE_SPACE_CHECK], vm=[{}], host=[{}], backupType=[{}], backupEngine=[{}], stageRoot=[{}], requiredBytes=[{}], bufferBytes=[{}], minimumAvailableBytes=[{}], availableBytes=[{}]",
                BACKUP_TRACE, vmName, stageHost != null ? stageHost.getName() : null, backupType, backupEngine, stageRootPath,
                requiredBytes, bufferBytes, minimumAvailableBytes, availableBytes);
        if (!queueOnShortage && availableBytes < minimumAvailableBytes) {
            throw new CloudRuntimeException(String.format(
                    "Insufficient stage space on host [%s] for Commvault backup. Required at least [%d] bytes including buffer, but only [%d] bytes are available under [%s].",
                    stageHost != null ? stageHost.getName() : null, minimumAvailableBytes, availableBytes, stageRootPath));
        }
    }

    private long estimateRequiredStageBytesForBackup(List<VolumeVO> vmVolumes) {
        if (CollectionUtils.isEmpty(vmVolumes)) {
            return 0L;
        }
        return vmVolumes.stream().mapToLong(VolumeVO::getSize).max().orElse(0L);
    }

    private long estimateRequiredStageBytesForRestore(Backup backup, List<String> restoreSourcePaths) {
        if (CollectionUtils.isEmpty(restoreSourcePaths)) {
            return Math.max(backup.getSize(), 0L);
        }
        long totalBytes = 0L;
        Backup current = backup;
        while (current != null) {
            loadBackupDetailsIfNeeded(current);
            String currentPath = parseExternalId(current.getExternalId()).first();
            if (restoreSourcePaths.contains(currentPath)) {
                totalBytes += Math.max(current.getSize(), 0L);
            }
            String parentBackupUuid = getBackupDetail(current, DETAIL_PARENT_BACKUP_UUID);
            if (StringUtils.isBlank(parentBackupUuid)) {
                break;
            }
            current = backupDao.findByUuid(parentBackupUuid);
        }
        return totalBytes > 0 ? totalBytes : Math.max(backup.getSize(), 0L);
    }

    private long getAvailableBytesOnHostPath(HostVO host, String path) {
        return thirdPartyBackupStagingService.getAvailableBytes(host, path);
    }

    private String readFileContentsOnHost(HostVO host, String path) {
        if (host == null || StringUtils.isBlank(path)) {
            return null;
        }
        try {
            final Answer answer = agentManager.send(host.getId(), new AblestackCommvaultReadFileCommand(path));
            if (answer == null || !answer.getResult()) {
                return null;
            }
            return answer.getDetails();
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            LOG.warn("Failed to read file [{}] on host [{}]", path, host.getName(), e);
            return null;
        } catch (Exception e) {
            LOG.warn("Failed to read file [{}] on host [{}]", path, host.getName(), e);
            return null;
        }
    }

    @Override
    public boolean handlesChainDeleteResourceAccounting() { return true; }

    @Override
    public boolean deleteBackup(Backup backup, boolean forced) {
        return deleteBackup(backup, forced, null);
    }

    @Override
    public boolean deleteBackup(Backup backup, boolean forced, String expectedPlan) {
        if (backup == null) { return true; }
        return backupDeletionService.delete(backup, forced, expectedPlan, point -> deleteOwnedBackup(point, false));
    }

    private boolean deleteOwnedBackup(Backup backup, boolean forced) {
        loadBackupDetailsIfNeeded(backup);
        if (ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
            return thirdPartyBackupVolumeService.deleteOwnedArtifacts(backup, (artifact, metadata, ticket, policyExpiration) ->
                    new ThirdPartyBackupVolumeService.DeleteResult(getClient(backup.getZoneId()).deleteVolumeArtifact(artifact,
                            ThirdPartyBackupManifest.fromJson(getBackupDetail(backup, ThirdPartyBackupManifest.DETAIL_KEY)).getVmName()), null));
        }
        final VirtualMachine vm = vmInstanceDao.findByIdIncludingRemoved(backup.getVmId());
        if (!forced && hasDependentBackups(backup)) {
            throw new CloudRuntimeException(String.format("Backup [%s] cannot be deleted because one or more incremental backups depend on it.", backup.getUuid()));
        }
        final Long zoneId = backup.getZoneId();
        final String externalId = backup.getExternalId();
        final Pair<String, String> externalIdParts = parseExternalId(externalId);
        final String path = externalIdParts.first();
        final String jobId = externalIdParts.second();
        final AblestackCommvaultClient client = getClient(zoneId);
        String jobDetails = client.getJobDetails(jobId);
        if (StringUtils.isBlank(jobDetails)) {
            return handleUnavailableCommvaultJobDetailsOnDelete(backup, forced, jobId, "empty response");
        }
        try {
            JSONObject jsonObject = new JSONObject(jobDetails);
            if (!jsonObject.has("job")) {
                return handleUnavailableCommvaultJobDetailsOnDelete(backup, forced, jobId, "missing job object");
            }
            String subclientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("subclientId"));
            String applicationId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("applicationId"));
            String instanceId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("instanceId"));
            String clientId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientId"));
            String clientName = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("clientName"));
            String backupsetId = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").getJSONObject("subclient").get("backupsetId"));
            boolean result = client.deleteBackup(subclientId, applicationId, instanceId, clientId, clientName, backupsetId, path);
            if (result) {
                cleanupBackupPathOnStageHost(clientName, path, forced, vm != null ? vm.getInstanceName() : null,
                        getBackupDetail(backup, DETAIL_CHECKPOINT_NAME), getUnreferencedQcow2CheckpointNamesAfterDelete(backup),
                        getBackupDetail(backup, DETAIL_RBD_DISK_PATHS));
            }
            return result;
        } catch (JSONException e) {
            return handleUnavailableCommvaultJobDetailsOnDelete(backup, forced, jobId, e.getMessage());
        }
    }

    private boolean handleUnavailableCommvaultJobDetailsOnDelete(Backup backup, boolean forced, String jobId, String reason) {
        String message = String.format("Commvault job details for backup [%s], job [%s] are unavailable: %s",
                backup.getUuid(), jobId, reason);
        if (!forced) {
            throw new CloudRuntimeException(message);
        }
        throw new CloudRuntimeException(message + "; remote deletion is unconfirmed and Mold records are retained");
    }

    public void syncBackupMetrics(Long zoneId) {
    }

    @Override
    public List<Backup.RestorePoint> listRestorePoints(VirtualMachine vm) {
        return null;
    }

    @Override
    public Backup createNewBackupEntryForRestorePoint(Backup.RestorePoint restorePoint, VirtualMachine vm) {
        return null;
    }

    @Override
    public boolean assignVMToBackupOffering(VirtualMachine vm, BackupOffering backupOffering) {
        if (hasDiskAndMemoryVmSnapshots(vm)) {
            logger.warn("VM [{}] has disk-and-memory VM snapshots; this provider does not support backup offerings on VMs with these snapshots.", vm);
            return false;
        }
        if (hasKvmFileBasedVmSnapshots(vm)) {
            logger.warn("Allowing Commvault backup offering assignment for VM [{}] with KVM file-based VM snapshots for snapshot coexistence testing.", vm);
        }
        // BackupSet creation only needs the target client, not provisioned disks or a backup worker.
        final Host host = getVMHypervisorHostForOfferingAssignment(vm);
        if (host == null) {
            // A VM created without starting has no host yet. takeVolumeBackup prepares its BackupSet later.
            LOG.debug("Deferring Commvault BackupSet preparation for VM [{}] until its backup host is available", vm.getInstanceName());
            return true;
        }
        final AblestackCommvaultClient client = getClient(vm.getDataCenterId());
        return prepareManagedBackupSet(client, host, vm, backupOffering);
    }

    private boolean prepareManagedBackupSet(AblestackCommvaultClient client, Host host, VirtualMachine vm, BackupOffering offering) {
        final String id = client.prepareVmBackupSet(host.getName(), vm.getInstanceName(), offering.getExternalId());
        if (StringUtils.isBlank(id)) { return false; }
        // VM이나 호스트의 DB 이력이 정리된 뒤에도 오퍼링 삭제 시 관리 대상 BackupSet을 찾을 수 있도록 기록한다.
        final AblestackCommvaultClient.VmBackupSet managed = new AblestackCommvaultClient.VmBackupSet(
                host.getName(), vm.getInstanceName(), id, offering.getExternalId());
        backupOfferingDetailsDao.addDetail(offering.getId(), MANAGED_BACKUP_SET_PREFIX + host.getId() + "." + vm.getId(),
                new Gson().toJson(managed), false);
        return true;
    }

    private void validateNoKvmFileBasedVmSnapshots(VirtualMachine vm) {
        if (hasDiskAndMemoryVmSnapshots(vm)) {
            logger.warn("VM [{}] has disk-and-memory VM snapshots; backup cannot be started.", vm);
            throw new CloudRuntimeException(String.format("Cannot take backup of VM [%s] as it has disk-and-memory VM snapshots.", vm.getUuid()));
        }
        if (hasKvmFileBasedVmSnapshots(vm)) {
            logger.warn("Allowing Commvault backup operation for VM [{}] with KVM file-based VM snapshots for snapshot coexistence testing.", vm);
        }
    }

    private void validateCommvaultRestoreSnapshotCompatibility(VirtualMachine vm) {
        final List<VMSnapshotVO> vmSnapshots = vmSnapshotDao.findByVm(vm.getId());
        if (CollectionUtils.isNotEmpty(vmSnapshots)) {
            throw new CloudRuntimeException(String.format(
                    "Unable to restore VM [%s] from Commvault backup while Instance snapshots exist. Remove Instance snapshots before restoring the backup.",
                    vm.getInstanceName()));
        }

        final List<VolumeVO> restoreVolumes = volumeDao.findByInstance(vm.getId());
        for (final VolumeVO volume : restoreVolumes) {
            final StoragePoolVO storagePool = primaryDataStoreDao.findById(volume.getPoolId());
            if (storagePool == null || !Storage.StoragePoolType.RBD.equals(storagePool.getPoolType())) {
                continue;
            }
            if (hasActiveVolumeSnapshot(volume)) {
                throw new CloudRuntimeException(String.format(
                        "Unable to restore VM [%s] from Commvault backup while RBD volume snapshots exist on volume [%s]. Remove RBD volume snapshots before restoring the backup.",
                        vm.getInstanceName(), volume.getUuid()));
            }
        }
    }

    private boolean hasActiveVolumeSnapshot(final VolumeVO volume) {
        return AblestackBackupSnapshotGuard.hasBlockingSnapshots(volume, snapshotDao, snapshotDetailsDao);
    }

    private boolean hasDiskAndMemoryVmSnapshots(VirtualMachine vm) {
        return CollectionUtils.isNotEmpty(vmSnapshotDao.findByVmAndByType(vm.getId(), VMSnapshot.Type.DiskAndMemory));
    }

    private boolean hasKvmFileBasedVmSnapshots(VirtualMachine vm) {
        for (VMSnapshotVO vmSnapshotVO : vmSnapshotDao.findByVmAndByType(vm.getId(), VMSnapshot.Type.Disk)) {
            List<VMSnapshotDetailsVO> vmSnapshotDetails = vmSnapshotDetailsDao.listDetails(vmSnapshotVO.getId());
            if (vmSnapshotDetails.stream().anyMatch(vmSnapshotDetailsVO -> VolumeApiServiceImpl.KVM_FILE_BASED_STORAGE_SNAPSHOT.equals(vmSnapshotDetailsVO.getName()))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean removeVMFromBackupOffering(VirtualMachine vm) {
        // VM의 오퍼링 연결과 예약만 해제하며, 보관 백업이 사용하는 BackupSet은 유지한다.
        return true;
    }

    @Override
    public boolean cleanupBackupOffering(BackupOffering offering) {
        if (!BackupProviderNameUtils.isCommvaultFamily(offering.getProvider())
                || !backupDao.listByOfferingId(offering.getId()).isEmpty()
                || !vmInstanceDao.listByZoneAndBackupOffering(offering.getZoneId(), offering.getId()).isEmpty()) {
            throw new CloudRuntimeException("Commvault backup offering still has backups or assigned VMs.");
        }
        final Map<String, AblestackCommvaultClient.VmBackupSet> managed = new LinkedHashMap<>();
        final Set<String> hostNames = new LinkedHashSet<>();
        for (BackupOfferingDetailsVO detail : backupOfferingDetailsDao.listDetails(offering.getId())) {
            if (!detail.getName().startsWith(MANAGED_BACKUP_SET_PREFIX)) { continue; }
            final AblestackCommvaultClient.VmBackupSet reference = new Gson().fromJson(detail.getValue(), AblestackCommvaultClient.VmBackupSet.class);
            if (reference == null || StringUtils.isAnyBlank(reference.hostName, reference.vmName, reference.backupSetId, reference.planId)
                    || !offering.getExternalId().equals(reference.planId)) {
                throw new CloudRuntimeException("Unable to confirm a managed Commvault BackupSet reference.");
            }
            managed.put(reference.hostName + ":" + reference.vmName, reference);
            hostNames.add(reference.hostName);
        }

        // 기존 작업은 삭제된 VM·호스트 이력도 조회하여 내부 이름과 Zone으로 소유 대상을 확인한다.
        final SearchCriteria<VMInstanceVO> vmSearch = vmInstanceDao.createSearchCriteria();
        vmSearch.addAnd("dataCenterId", SearchCriteria.Op.EQ, offering.getZoneId());
        vmSearch.addAnd("type", SearchCriteria.Op.EQ, VirtualMachine.Type.User);
        final Set<String> vmNames = vmInstanceDao.searchIncludingRemoved(vmSearch, null, null, false).stream()
                .filter(vm -> vm.getDataCenterId() == offering.getZoneId() && vm.getType() == VirtualMachine.Type.User
                        && vm.getHypervisorType() == Hypervisor.HypervisorType.KVM)
                .map(VirtualMachine::getInstanceName).collect(Collectors.toSet());
        final SearchCriteria<HostVO> hostSearch = hostDao.createSearchCriteria();
        hostSearch.addAnd("dataCenterId", SearchCriteria.Op.EQ, offering.getZoneId());
        hostSearch.addAnd("type", SearchCriteria.Op.EQ, Host.Type.Routing);
        hostDao.searchIncludingRemoved(hostSearch, null, null, false).stream()
                .filter(host -> host.getDataCenterId() == offering.getZoneId() && host.getType() == Host.Type.Routing
                        && host.getHypervisorType() == Hypervisor.HypervisorType.KVM)
                .map(Host::getName).forEach(hostNames::add);

        if (hostNames.isEmpty()) { return true; }
        final AblestackCommvaultClient client = getClient(offering.getZoneId());
        final List<AblestackCommvaultClient.VmBackupSet> targets = new ArrayList<>();
        // 모든 호스트의 조회가 끝난 뒤 삭제하여 조회 오류를 대상 없음으로 처리하지 않는다.
        for (String hostName : hostNames) {
            for (AblestackCommvaultClient.VmBackupSet candidate : client.listVmBackupSets(hostName)) {
                if ("defaultBackupSet".equalsIgnoreCase(candidate.vmName)) { continue; }
                final AblestackCommvaultClient.VmBackupSet reference = managed.get(hostName + ":" + candidate.vmName);
                if (reference == null && !vmNames.contains(candidate.vmName)) { continue; }
                if (StringUtils.isBlank(candidate.planId)) {
                    throw new CloudRuntimeException("Unable to confirm a managed Commvault BackupSet Plan; the backup offering is retained for retry.");
                }
                if (reference != null && (!reference.backupSetId.equals(candidate.backupSetId) || !reference.planId.equals(candidate.planId))) {
                    throw new CloudRuntimeException("A managed Commvault BackupSet ID or Plan has changed; verify the external configuration.");
                }
                if (offering.getExternalId().equals(candidate.planId)) { targets.add(candidate); }
            }
        }
        for (AblestackCommvaultClient.VmBackupSet target : targets) {
            if (!client.deleteVmBackupSet(target)) { return false; }
        }
        return true;
    }

    @Override
    public boolean willDeleteBackupsOnOfferingRemoval() {
        return false;
    }

    @Override
    public boolean supportsInstanceFromBackup() {
        return true;
    }

    @Override
    public boolean supportsMemoryVmSnapshot() {
        return false;
    }

    @Override
    public Pair<Long, Long> getBackupStorageStats(Long zoneId) {
        return new Pair<>(0L, 0L);
    }

    @Override
    public void syncBackupStorageStats(Long zoneId) {
    }

    @Override
    public List<BackupOffering> listBackupOfferings(Long zoneId) {
        return getClient(zoneId).listPlans();
    }

    @Override
    public boolean isValidProviderOffering(Long zoneId, String uuid) {
        List<BackupOffering> policies = listBackupOfferings(zoneId);
        if (CollectionUtils.isEmpty(policies)) {
            return false;
        }
        for (final BackupOffering policy : policies) {
            if (policy.getExternalId().equals(uuid)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Boolean crossZoneInstanceCreationEnabled(BackupOffering backupOffering) {
        return false;
    }

    @Override
    public ConfigKey<?>[] getConfigKeys() {
        return new ConfigKey[]{
                CommvaultUrl,
                CommvaultUsername,
                CommvaultPassword,
                CommvaultValidateSSLSecurity,
                CommvaultApiRequestTimeout
        };
    }

    @Override
    public String getName() {
        return "ablestack-commvault";
    }

    @Override
    public String getDescription() {
        return "Commvault Backup Plugin";
    }

    @Override
    public String getConfigComponentName() {
        return BackupService.class.getSimpleName();
    }

    @Override
    public void syncBackups(VirtualMachine vm) {
        try {
            getUrlDomain(CommvaultUrl.value());
        } catch (URISyntaxException e) {
            return;
        }
        final AblestackCommvaultClient client = getClient(vm.getDataCenterId());
        final ThirdPartyBackupVolumeService.ArtifactInventory volumeInventory = client.volumeArtifactInventory(vm.getInstanceName());
        List<Backup> candidates = backupDao.listByVmId(vm.getDataCenterId(), vm.getId()).stream()
                .filter(this::isBackupManagedByThisProvider).collect(Collectors.toList());
        candidates.forEach(this::loadBackupDetailsIfNeeded);
        for (final Backup backup : ThirdPartyBackupManifest.orderBackupsForCleanup(candidates)) {
            if (!isBackupManagedByThisProvider(backup)) {
                continue;
            }
            loadBackupDetailsIfNeeded(backup);
            if (backupDeletionService.resume(backup, point -> deleteOwnedBackup(point, false))) { continue; }
            resumeStagedRestore(backup);
            if (reconcileVolumeBackup(vm, backup)) {
                continue;
            }
            if (ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
                syncVolumeBackupRetention(backup, client, volumeInventory);
                continue;
            }
            if (reconcileIncompleteBackup(vm, backup)) {
                continue;
            }
            final String externalId = backup.getExternalId();
            final Pair<String, String> externalIdParts;
            try {
                externalIdParts = parseExternalId(externalId);
            } catch (CloudRuntimeException e) {
                LOG.warn("Skipping Commvault backup sync for backup [{}] due to invalid externalId [{}].", backup.getUuid(), externalId);
                continue;
            }
            final String path = externalIdParts.first();
            final String jobId = externalIdParts.second();
            if (reconcileBackingUpBackup(vm, backup, client)) {
                continue;
            }
            if (Backup.Status.Error.equals(backup.getStatus()) && reconcileErrorBackupWithCompletedJob(vm, backup, client, jobId)) {
                continue;
            }

            final List<AblestackCommvaultClient.JobRetentionInfo> retentionInfo = client.getJobRetentionInfo(jobId);
            if (retentionInfo.isEmpty()) {
                LOG.warn("Unable to get Commvault job retention information. jobId=[{}], backup=[{}].", jobId, backup.getUuid());
                continue;
            }
            final String storagePolicyId = retentionInfo.get(0).getStoragePolicyId();
            if (retentionInfo.stream().anyMatch(info -> !StringUtils.equals(storagePolicyId, info.getStoragePolicyId()))) {
                LOG.warn("Multiple Storage Policies found in Commvault job retention information. jobId=[{}], backup=[{}]. Skipping expiration cleanup.",
                        jobId, backup.getUuid());
                continue;
            }
            final String primaryStoragePolicyCopyId = resolvePrimaryStoragePolicyCopyId(
                    vm.getDataCenterId(), storagePolicyId, retentionInfo, client);
            if (StringUtils.isBlank(primaryStoragePolicyCopyId)) {
                LOG.warn("Unable to determine Primary Storage Policy Copy. storagePolicyId=[{}], jobId=[{}], backup=[{}]. Skipping retention expiration check.",
                        storagePolicyId, jobId, backup.getUuid());
                continue;
            }
            final String retainedUntil = retentionInfo.stream()
                    .filter(info -> StringUtils.equals(primaryStoragePolicyCopyId, info.getStoragePolicyCopyId()))
                    .findFirst()
                    .map(AblestackCommvaultClient.JobRetentionInfo::getRetainedUntil)
                    .orElse(null);
            if (NumberUtils.toLong(retainedUntil, 0L) <= 0L) {
                LOG.warn("Unable to determine retention expiration for Commvault job [{}], backup [{}]. Skipping expiration cleanup.",
                        jobId, backup.getUuid());
                continue;
            }
            if (!isRetentionExpired(retainedUntil)) {
                continue;
            }

            final String jobDetails = client.getJobDetails(jobId);
            if (StringUtils.isBlank(jobDetails)) {
                LOG.warn("Unable to get Commvault JobDetails for expired backup. jobId=[{}], backup=[{}].", jobId, backup.getUuid());
                continue;
            }
            try {
                final JSONObject jsonObject = new JSONObject(jobDetails);
                final JSONObject generalInfo = jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo");
                final JSONObject subclient = generalInfo.getJSONObject("subclient");
                final String subclientId =String.valueOf(subclient.get("subclientId"));
                final String applicationId =String.valueOf(subclient.get("applicationId"));
                final String instanceId = String.valueOf(subclient.get("instanceId"));
                final String clientId =String.valueOf(subclient.get("clientId"));
                final String clientName =String.valueOf(subclient.get("clientName"));
                final String backupsetId =String.valueOf(subclient.get("backupsetId"));
                final boolean result = client.deleteBackup(subclientId, applicationId, instanceId, clientId, clientName, backupsetId, path);
                if (!result) {
                    LOG.warn("Failed to delete expired Commvault backup. " + "jobId=[{}], backup=[{}], " + "storagePolicyId=[{}], copyId=[{}], " + "path=[{}].",
                            jobId, backup.getUuid(), storagePolicyId, primaryStoragePolicyCopyId, path);
                    continue;
                }
                cleanupBackupPathOnStageHost(clientName, path, false, vm.getInstanceName(),
                        getBackupDetail(backup, DETAIL_CHECKPOINT_NAME), getUnreferencedQcow2CheckpointNamesAfterDelete(backup),
                        getBackupDetail(backup,DETAIL_RBD_DISK_PATHS));
                removeBackupWithDetails(backup.getId());
                LOG.info("Removed expired Commvault backup. " + "jobId=[{}], backup=[{}], " + "storagePolicyId=[{}], copyId=[{}], "
                                + "retainedUntil=[{}], path=[{}].", jobId, backup.getUuid(), storagePolicyId, primaryStoragePolicyCopyId, retainedUntil, path);
            } catch (JSONException e) {
                LOG.warn("Failed to parse Commvault JobDetails while " + "synchronizing backup [{}], jobId=[{}]: {}",
                        backup.getUuid(), jobId, e.getMessage());
            }
        }
    }

    private void syncVolumeBackupRetention(Backup backup, AblestackCommvaultClient client,
            ThirdPartyBackupVolumeService.ArtifactInventory inventory) {
        try {
            if (CommvaultChainRetention.isExpired(backup)) {
                expireVolumeBackup(backup, client, inventory);
                return;
            }
        } catch (RuntimeException error) {
            LOG.warn("Commvault expiration receipt requires reconciliation [{}]: {}", backup.getUuid(), error.getMessage());
            return;
        }
        if (backup.getStatus() == Backup.Status.BackedUp || backup.getStatus() == Backup.Status.Restoring) {
            try {
                protectVolumeRetention(backup, false, true);
                if (CommvaultChainRetention.isExpired(backup)) { expireVolumeBackup(backup, client, inventory); return; }
                CommvaultChainRetention.State retention = new Gson().fromJson(
                        backup.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY), CommvaultChainRetention.State.class);
                if (backup.getStatus() == Backup.Status.BackedUp && retention != null && "COMPLETED".equals(retention.state)
                        && retention.ownedUntil > 0 && retention.ownedUntil <= System.currentTimeMillis() / 1000
                        && !CommvaultChainRetention.hasRestoreReaders(backup)) {
                    expireVolumeBackup(backup, client, inventory);
                    return;
                }
            }
            catch (RuntimeException error) {
                LOG.warn("Commvault chain retention remains pending [{}]: {}", backup.getUuid(), error.getMessage());
            }
        }
        // Missing files must still reach catalog reconciliation even when extension cannot succeed.
        try {
            final String vmName = ThirdPartyBackupManifest.fromJson(getBackupDetail(backup, ThirdPartyBackupManifest.DETAIL_KEY)).getVmName();
            thirdPartyBackupVolumeService.reconcileCatalog(backup, inventory, (artifact, metadata, ticket, policyExpiration) -> {
                if (policyExpiration) {
                    // Catalog-confirmed absence needs no additional erase request.
                    return new ThirdPartyBackupVolumeService.DeleteResult(!inventory.exists(artifact), null);
                }
                return new ThirdPartyBackupVolumeService.DeleteResult((artifact.completed && !inventory.exists(artifact))
                        || client.deleteVolumeArtifact(artifact, vmName), null);
            });
        } catch (RuntimeException e) {
            LOG.debug("Commvault volume backup [{}] catalog synchronization is pending: {}", backup.getUuid(), e.getMessage());
        }
    }

    private void expireVolumeBackup(Backup backup, AblestackCommvaultClient client,
            ThirdPartyBackupVolumeService.ArtifactInventory inventory) {
        boolean deleted = false;
        try (ThirdPartyBackupVolumeService.Lease lifecycle = thirdPartyBackupVolumeService.acquireLifecycle(backup.getVmId());
                CommvaultChainRetention.Guard retentionGuard = CommvaultChainRetention.acquire(backup.getVmId())) {
            BackupVO current = backupDao.findById(backup.getId());
            if (current == null) { return; }
            backupDao.loadDetails(current);
            if (CommvaultChainRetention.hasRestoreReaders(current) || current.getStatus() == Backup.Status.BackingUp) { return; }
            ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(current.getDetail(ThirdPartyBackupManifest.DETAIL_KEY));
            manifest.validate(true);
            if (!getName().equals(manifest.getProvider()) || !current.getUuid().equals(manifest.getBackupUuid())) {
                throw new CloudRuntimeException("Commvault expiration manifest belongs to another recovery point");
            }
            CommvaultChainRetention.State receipt = new Gson().fromJson(
                    current.getDetail(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY), CommvaultChainRetention.State.class);
            boolean alreadyExpired = CommvaultChainRetention.isExpired(current);
            if (!alreadyExpired) {
                if (receipt == null || receipt.version != 1 || !current.getUuid().equals(receipt.backupUuid)
                        || !"COMPLETED".equals(receipt.state) || receipt.leaseActive || receipt.ownedUntil <= 0
                        || receipt.ownedUntil > System.currentTimeMillis() / 1000
                        || receipt.checkedAt > System.currentTimeMillis() || System.currentTimeMillis() - receipt.checkedAt > 60000
                        || !DigestUtils.sha256Hex(manifest.toJson() + ":false:true").equals(receipt.checkedManifest)) { return; }
                for (Backup other : backupDao.listByVmId(null, current.getVmId())) {
                    backupDao.loadDetails((BackupVO) other);
                    if (other.getStatus() == Backup.Status.BackingUp || other.getStatus() == Backup.Status.Restoring
                            || CommvaultChainRetention.hasRestoreReaders(other)) { return; }
                }
            }
            String vmName = manifest.getVmName();
            long earliest = Long.MAX_VALUE;
            long latest = 0;
            // Re-read every owned Job before persisting expiration. A policy extension
            // or an unconfirmed query must not expire a point using an older snapshot.
            for (ThirdPartyBackupManifest.Artifact artifact : manifest.getOwnedArtifacts()) {
                if (!inventory.exists(artifact)) { continue; }
                long until = confirmedArtifactRetention(client, receipt, artifact, vmName).retainedUntil;
                earliest = Math.min(earliest, until);
                latest = Math.max(latest, until);
            }
            if (!alreadyExpired) {
                if (latest > 0 && earliest > System.currentTimeMillis() / 1000) { return; }
                receipt.expired = true;
                receipt.state = "EXPIRED";
                receipt.reason = "Commvault effective retention elapsed; catalog cleanup is pending";
                String expiration = new Gson().toJson(receipt);
                backupDetailsDao.addDetail(current.getId(), ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY, expiration, false);
                current.getDetails().put(ThirdPartyBackupManifest.RETENTION_PROTECTION_KEY, expiration);
            }
            if (current.getStatus() != Backup.Status.Expired) {
                BackupVO update = backupDao.createForUpdate(current.getId());
                update.setStatus(Backup.Status.Expired);
                backupDao.update(current.getId(), update);
                current.setStatus(Backup.Status.Expired);
            }
            if (latest > System.currentTimeMillis() / 1000) {
                throw new CloudRuntimeException("An owned Commvault Job is still retained; expiration cleanup is deferred");
            }
            // The common coordinator fences active readers and dependencies, persists progress,
            // and deletes only this point's owned paths. Data Aging remains Commvault's concern.
            deleted = thirdPartyBackupVolumeService.deleteOwnedArtifacts(current, (artifact, metadata, ticket, expiration) -> {
                if (!inventory.exists(artifact)) { return new ThirdPartyBackupVolumeService.DeleteResult(true, null); }
                if (confirmedArtifactRetention(client, receipt, artifact, vmName).retainedUntil > System.currentTimeMillis() / 1000) {
                    throw new CloudRuntimeException("Commvault retention changed before catalog deletion; cleanup is deferred");
                }
                return new ThirdPartyBackupVolumeService.DeleteResult(client.deleteVolumeArtifact(artifact, vmName), null);
            });
        } catch (RuntimeException error) {
            LOG.warn("Commvault expired backup cleanup remains pending [{}]: {}", backup.getUuid(), error.getMessage());
        }
        if (deleted) {
            try { thirdPartyBackupVolumeService.removeDeletedBackup(backup); }
            catch (RuntimeException error) {
                LOG.warn("Commvault expired backup record cleanup remains pending [{}]: {}", backup.getUuid(), error.getMessage());
            }
        }
    }

    private AblestackCommvaultClient.ArtifactRetention confirmedArtifactRetention(AblestackCommvaultClient client, CommvaultChainRetention.State receipt,
            ThirdPartyBackupManifest.Artifact artifact, String vmName) {
        AblestackCommvaultClient.ArtifactRetention actual = client.artifactRetention(artifact, vmName);
        CommvaultChainRetention.Copy copy = receipt == null || receipt.copies == null ? null : receipt.copies.get(artifact.externalId);
        if (copy == null || !Objects.equals(copy.jobId, actual.jobId) || !Objects.equals(copy.path, artifact.path)
                || !Objects.equals(copy.sourceHost, artifact.sourceHost) || !Objects.equals(copy.policyId, actual.storagePolicyId)
                || !Objects.equals(copy.copyId, actual.copyId) || !Objects.equals(copy.commcellId, actual.commcellId)
                || actual.retainedUntil <= 0) {
            throw new CloudRuntimeException("Commvault retention changed; expiration cleanup requires revalidation");
        }
        return actual;
    }

    String resolvePrimaryStoragePolicyCopyId(Long zoneId, String storagePolicyId,
            List<AblestackCommvaultClient.JobRetentionInfo> retentionInfo, AblestackCommvaultClient client) {
        final String cacheKey = zoneId + ":" + storagePolicyId;
        return primaryCopyIdsByStoragePolicy.compute(cacheKey, (key, cachedCopyId) -> {
            if (cachedCopyId != null && retentionInfo.stream()
                    .anyMatch(info -> StringUtils.equals(cachedCopyId, info.getStoragePolicyCopyId()))) {
                LOG.trace("Using cached Commvault Primary Storage Policy Copy. zoneId=[{}], storagePolicyId=[{}], copyId=[{}].",
                        zoneId, storagePolicyId, cachedCopyId);
                return cachedCopyId;
            }
            if (cachedCopyId != null) {
                LOG.trace("Invalidated Commvault Primary Storage Policy Copy missing from job. zoneId=[{}], storagePolicyId=[{}], copyId=[{}].",
                        zoneId, storagePolicyId, cachedCopyId);
            }
            for (AblestackCommvaultClient.JobRetentionInfo info : retentionInfo) {
                if (client.isPrimaryStoragePolicyCopy(storagePolicyId, info.getStoragePolicyCopyId())) {
                    LOG.trace("Cached Commvault Primary Storage Policy Copy. zoneId=[{}], storagePolicyId=[{}], copyId=[{}].",
                            zoneId, storagePolicyId, info.getStoragePolicyCopyId());
                    return info.getStoragePolicyCopyId();
                }
            }
            return null;
        });
    }

    @Override
    public boolean reconcileBackingUpBackup(VirtualMachine vm, Backup backup) {
        return reconcileBackingUpBackup(vm, backup, getClient(vm.getDataCenterId()));
    }

    private boolean reconcileBackingUpBackup(VirtualMachine vm, Backup backup, AblestackCommvaultClient client) {
        if (!isBackupManagedByThisProvider(backup)) {
            return false;
        }
        loadBackupDetailsIfNeeded(backup);
        if (reconcileIncompleteBackup(vm, backup)) {
            return true;
        }
        if (!Backup.Status.BackingUp.equals(backup.getStatus())) {
            return false;
        }
        final Pair<String, String> externalIdParts;
        try {
            externalIdParts = parseExternalId(backup.getExternalId());
        } catch (CloudRuntimeException e) {
            LOG.warn("Skipping Commvault BackingUp reconciliation for backup [{}] due to invalid externalId [{}]",
                    backup.getUuid(), backup.getExternalId());
            return false;
        }
        return reconcileInProgressBackupWithJob(vm, backup, client, externalIdParts.second());
    }

    private boolean reconcileIncompleteBackup(VirtualMachine vm, Backup backup) {
        if (reconcileVolumeBackup(vm, backup)) {
            return true;
        }
        if (!Backup.Status.BackingUp.equals(backup.getStatus())) {
            return false;
        }
        final String backupPath = backup.getExternalId();
        if (StringUtils.isBlank(backupPath)) {
            LOG.warn("Removing stale Commvault backup [{}] for VM [{}] stuck in BackingUp without backup path details",
                    backup.getUuid(), vm.getInstanceName());
            deferUnconfirmedStaleBackup(vm, backup);
            return true;
        }
        if (backupPath.contains(",")) {
            return false;
        }

        final String stageHostName = getBackupDetail(backup, DETAIL_STAGE_HOST);
        if (StringUtils.isBlank(stageHostName)) {
            LOG.warn("Removing stale Commvault backup [{}] for VM [{}] stuck in BackingUp without stage host details", backup.getUuid(), vm.getInstanceName());
            deferUnconfirmedStaleBackup(vm, backup);
            return true;
        }

        // Only persisted volume plans can submit new external jobs. Pre-volume staging
        // records without an external Job ID follow stale cleanup instead of resubmission.
        if (isWithinBackingUpSyncGracePeriod(backup)) {
            LOG.debug("Skipping Commvault stale-backup reconciliation for recent BackingUp backup [{}] on VM [{}]",
                    backup.getUuid(), vm.getInstanceName());
            return false;
        }

        if (deferUnconfirmedStaleBackup(vm, backup)) { return true; }
        LOG.warn("Removing stale Commvault backup [{}] for VM [{}] stuck in BackingUp before job details were saved. Stage host: [{}], path: [{}]",
                backup.getUuid(), vm.getInstanceName(), stageHostName, backupPath);
        try {
            cleanupBackupPathOnStageHost(stageHostName, backupPath, false, vm.getInstanceName(), getBackupDetail(backup, DETAIL_CHECKPOINT_NAME),
                    getUnreferencedQcow2CheckpointNamesAfterDelete(backup),
                    getBackupDetail(backup, DETAIL_RBD_DISK_PATHS));
            removeBackupWithDetails(backup.getId());
        } catch (RuntimeException e) {
            BackupVO backupVO = backupDao.findById(backup.getId());
            if (backupVO != null) {
                sealParentBackupChainIfIncremental(backupVO, "failed-stale-child");
                markBackupFailure(backupVO, "stale-cleanup", "Stale Commvault staging cleanup failed: " + e.getMessage());
                backupVO.setStatus(Backup.Status.Failed);
                backupDao.update(backupVO.getId(), backupVO);
            }
            LOG.warn("Marked stale Commvault backup [{}] for VM [{}] as Failed because staging cleanup could not be completed. "
                            + "The backup metadata is retained for later forced cleanup.",
                    backup.getUuid(), vm.getInstanceName(), e);
        }
        return true;
    }

    private boolean reconcileVolumeBackup(final VirtualMachine vm, final Backup backup) {
        loadBackupDetailsIfNeeded(backup);
        if (!ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
            return false;
        }
        if (!Backup.Status.BackingUp.equals(backup.getStatus()) && !(java.util.Set.of(Backup.Status.Failed, Backup.Status.Error, Backup.Status.Canceled).contains(backup.getStatus())
                && StringUtils.isBlank(getBackupDetail(backup, ThirdPartyBackupManifest.CATALOG_FAILURE_KEY))
                && StringUtils.isBlank(getBackupDetail(backup, ThirdPartyBackupManifest.DELETE_PROGRESS_KEY))
                && ThirdPartyBackupVolumeService.needsBackupCleanup(backup))) {
            return false;
        }
        final Host host = findBackupJobHost(backup, vm);
        if (host != null) {
            final ThirdPartyBackupVolumeService.Transfer transfer = volumeTransfer(vm, backup, host);
            thirdPartyBackupVolumeService.track(backup, host, transfer);
            thirdPartyBackupVolumeService.reconcile(backup, host, transfer);
        }
        return true;
    }

    @Override
    public BackupStagingInfoResponse reconcileStagingJob(Backup backup, String operation,
            String jobId, String action, Integer artifactIndex, String externalJobId) {
        loadBackupDetailsIfNeeded(backup);
        ThirdPartyBackupManifest manifest = ThirdPartyBackupManifest.fromJson(getBackupDetail(backup, ThirdPartyBackupManifest.DETAIL_KEY));
        VirtualMachine vm = vmInstanceDao.findByIdIncludingRemoved(backup.getVmId());
        Host host = thirdPartyBackupVolumeService.getWorkerHost(backup, operation);
        if (vm == null || (host == null && !"RECHECK".equals(action))) {
            throw new CloudRuntimeException("Staging VM or Worker Host is unavailable");
        }
        return thirdPartyBackupVolumeService.manage(backup, host, operation, jobId, action, artifactIndex, externalJobId,
                "BACKUP".equals(operation) ? volumeTransfer(vm, backup, host) : null,
                "RESTORE".equals(operation) ? volumeRestoreTransfer(backup, host) : null,
                getClient(backup.getZoneId()).volumeArtifactInventory(manifest.getVmName()));
    }

    private ThirdPartyBackupVolumeService.Transfer volumeTransfer(final VirtualMachine vm, final Backup backup, final Host host) {
        return new ThirdPartyBackupVolumeService.Transfer() {
            @Override
            public void beforeSourceStart(Backup current) { protectVolumeRetention(current, true, false); }

            @Override
            public void protectActiveBackup(Backup current) { protectVolumeRetention(current, true, false); }

            @Override
            public void committed(Backup current, ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
                protectVolumeRetention(current, true, false);
            }

            @Override
            public ThirdPartyBackupManifest.Artifact backup(final ThirdPartyBackupManifest.Artifact artifact, final boolean metadata) {
                final BackupOfferingVO offering = backupOfferingDao.findById(backup.getBackupOfferingId());
                if (offering == null) {
                    throw new CloudRuntimeException("Commvault backup offering is unavailable");
                }
                return getClient(vm.getDataCenterId()).backupVolumeArtifact(host.getName(), vm.getInstanceName(), offering.getExternalId(), artifact);
            }

            @Override
            public ThirdPartyBackupManifest.Artifact recover(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
                return getClient(backup.getZoneId()).recoverVolumeArtifact(vm.getInstanceName(), artifact);
            }

            @Override
            public ThirdPartyBackupManifest.Artifact link(ThirdPartyBackupManifest.Artifact artifact, boolean metadata, String jobId) {
                return getClient(backup.getZoneId()).linkVolumeArtifact(vm.getInstanceName(), artifact, jobId);
            }

            private void persistCheckpointMetadata(final Backup current) {
                if (ThirdPartyBackupManifest.fromJson(current.getDetail(ThirdPartyBackupManifest.DETAIL_KEY)).getOfflineGuard() == null
                        && BACKUP_ENGINE_QCOW2.equals(getBackupDetail(current, DETAIL_BACKUP_ENGINE))
                        && StringUtils.isBlank(getBackupDetail(current, DETAIL_CHECKPOINT_XML))) {
                    final String xml = readFileContentsOnHost((HostVO) host, getBackupDetail(current, DETAIL_CHECKPOINT_PATH));
                    if (StringUtils.isBlank(xml)) {
                        throw new CloudRuntimeException("Completed QCOW2 backup checkpoint metadata is missing");
                    }
                    backupDetailsDao.addDetail(current.getId(), DETAIL_CHECKPOINT_XML, xml, false);
                    current.getDetails().put(DETAIL_CHECKPOINT_XML, xml);
                }
            }

            @Override
            public boolean prepareStagingRelease(Backup current) {
                persistCheckpointMetadata(current);
                return true;
            }

            @Override
            public void completed(Backup current) {
                persistCheckpointMetadata(current);
                protectVolumeRetention(current, false, true);
            }

            @Override
            public void failed(final Backup current) {
                sealParentBackupChainIfIncremental(current, "failed-volume-child");
            }
        };
    }

    protected void protectVolumeRetention(Backup backup, boolean active, boolean complete) {
        if (active && CommvaultChainRetention.isExpired(backup)) {
            throw new CloudRuntimeException("COMMVAULT_RETENTION_EXPIRED: the selected recovery point has expired");
        }
        new CommvaultChainRetention(getClient(backup.getZoneId()), backupDao, backupDetailsDao).protectAvailable(backup, active, complete);
    }

    private void sealParentBackupChainIfIncremental(final Backup backup, final String reason) {
        if (backup == null || !BACKUP_TYPE_INCREMENTAL.equalsIgnoreCase(backup.getType())) {
            return;
        }
        loadBackupDetailsIfNeeded(backup);
        final String parentBackupUuid = getBackupDetail(backup, DETAIL_PARENT_BACKUP_UUID);
        if (StringUtils.isBlank(parentBackupUuid)) {
            return;
        }
        final Backup parentBackup = backupDao.findByUuid(parentBackupUuid);
        if (parentBackup == null) {
            return;
        }
        sealBackupChain(parentBackup, reason);
        LOG.warn("Sealed Commvault parent backup chain [{}] because incremental child backup [{}] failed. reason=[{}]",
                parentBackupUuid, backup.getUuid(), reason);
    }

    @Override
    public boolean retryFailedBackupAsFull(final VirtualMachine vm, final Backup backup, final String reason) {
        if (!(backup instanceof BackupVO)) { return false; }
        final BackupVO failedBackup = (BackupVO) backup;
        if (!AblestackBackupRecoveryHelper.canRetry(findBackupJobHost(backup, vm), vm)) { return false; }
        if (failedBackup == null || !BACKUP_TYPE_INCREMENTAL.equalsIgnoreCase(failedBackup.getType())) {
            return false;
        }
        try {
            final boolean quiesce = Boolean.parseBoolean(
                    getBackupDetail(failedBackup, AblestackBackupFrameworkUtils.BACKUP_QUIESCE_DETAIL));
            final Pair<Boolean, Backup> result = takeBackup(vm, quiesce, false, failedBackup.getBackupScheduleId());
            final Backup fullBackup = result.second();
            if (fullBackup == null) {
                LOG.error("Failed to create FULL fallback backup for VM [{}] after asynchronous INCREMENTAL failure [{}]",
                        vm.getInstanceName(), failedBackup.getUuid());
                return false;
            }
            copyFallbackBackupMetadata(failedBackup, fullBackup);
            recordIncrementalFallback(fullBackup, failedBackup, reason);
            LOG.warn("Started FULL fallback backup [{}] for VM [{}] after asynchronous INCREMENTAL failure [{}]",
                    fullBackup.getUuid(), vm.getInstanceName(), failedBackup.getUuid());
            return true;
        } catch (Exception e) {
            LOG.error("Failed to start FULL fallback for VM [{}] after asynchronous INCREMENTAL failure [{}]: {}",
                    vm.getInstanceName(), failedBackup.getUuid(), e.getMessage(), e);
        }
        return false;
    }

    private void copyFallbackBackupMetadata(final BackupVO failedBackup, final Backup fullBackup) {
        final BackupVO fullBackupVO = backupDao.findById(fullBackup.getId());
        if (fullBackupVO == null) {
            return;
        }
        fullBackupVO.setBackupScheduleId(failedBackup.getBackupScheduleId());
        fullBackupVO.setName(failedBackup.getName());
        fullBackupVO.setDescription(failedBackup.getDescription());
        backupDao.update(fullBackupVO.getId(), fullBackupVO);
        backupDao.loadDetails(fullBackupVO);
        if (!ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(fullBackupVO, ThirdPartyBackupManifest.MODE_KEY))
                && Boolean.parseBoolean(getBackupDetail(failedBackup, AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL))) {
            updateBackupDetail(fullBackupVO, AblestackBackupFrameworkUtils.RESOURCE_COUNT_PENDING_DETAIL, Boolean.TRUE.toString());
        }
    }

    private void cleanupBackupJobFiles(final Long hostId, final String backupJobId) {
        if (hostId == null) {
            LOG.debug("Skipping Commvault backup job cleanup because stage host id is missing [jobId: {}]", backupJobId);
            return;
        }
        try {
            final Answer answer = agentManager.send(hostId, new AblestackBackupJobCleanupCommand(backupJobId));
            if (answer == null || !answer.getResult()) {
                LOG.warn("Failed to cleanup Commvault backup job files [jobId: {}, hostId: {}]: {}",
                        backupJobId, hostId, answer != null ? answer.getDetails() : null);
            }
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            LOG.warn("Failed to send Commvault backup job cleanup command [jobId: {}, hostId: {}]", backupJobId, hostId, e);
        }
    }

    private Long getBackupJobHostId(final Backup backup) {
        if (backup == null) {
            return null;
        }
        return backup.getHostId();
    }

    private Host findBackupJobHost(final Backup backup, final VirtualMachine vm) {
        if (backup != null) {
            loadBackupDetailsIfNeeded(backup);
            if (ThirdPartyBackupManifest.VOLUME_MODE.equals(getBackupDetail(backup, ThirdPartyBackupManifest.MODE_KEY))) {
                return thirdPartyBackupVolumeService.getWorkerHost(backup, "BACKUP");
            }
        }
        final Long backupJobHostId = getBackupJobHostId(backup);
        if (backupJobHostId != null) {
            final HostVO host = hostDao.findById(backupJobHostId);
            if (host != null) {
                return host;
            }
        }
        try {
            return getVMHypervisorHostForBackup(vm);
        } catch (CloudRuntimeException e) {
            return null;
        }
    }

    @Override
    public boolean cancelBackup(final VirtualMachine vm, final Backup backup) {
        final Host host = findBackupJobHost(backup, vm);
        if (host == null) {
            LOG.warn("Failed to cancel Commvault backup [{}] for VM [{}]: backup job host was not found",
                    backup.getUuid(), vm.getInstanceName());
            return false;
        }
        try {
            final StopBackupAnswer answer = (StopBackupAnswer) agentManager.send(host.getId(),
                    new AblestackStopBackupCommand(vm.getInstanceName(), vm.getId(), backup.getId(), backup.getUuid()));
            return answer != null && answer.getResult();
        } catch (AgentUnavailableException | OperationTimedoutException e) {
            LOG.warn("Failed to cancel Commvault backup [{}] for VM [{}] on host [{}]",
                    backup.getUuid(), vm.getInstanceName(), host.getName(), e);
            return false;
        }
    }

    private boolean deferUnconfirmedStaleBackup(final VirtualMachine vm, final Backup backup) {
        if (AblestackBackupRecoveryHelper.isSourceStopped(agentManager::send, findBackupJobHost(backup, vm), backup, vm)) {
            return false;
        }
        final BackupVO current = backupDao.findById(backup.getId());
        if (current != null) {
            sealParentBackupChainIfIncremental(current, "unconfirmed-stale-child");
            markBackupFailure(current, "stale-cleanup", "Source job termination is unconfirmed; cleanup is pending");
            updateBackupDetail(current, AblestackBackupFrameworkUtils.BACKUP_CLEANUP_STATE_DETAIL, "WAITING");
            current.setStatus(Backup.Status.Error);
            backupDao.update(current.getId(), current);
        }
        return true;
    }

    @Override
    public boolean cleanupCanceledBackup(final VirtualMachine vm, final Backup backup) {
        if (!AblestackBackupRecoveryHelper.isSourceStopped(agentManager::send, findBackupJobHost(backup, vm), backup, vm)) {
            LOG.warn("Backup [{}] cleanup deferred until source termination and guest thaw are confirmed", backup.getUuid());
            return false;
        }
        sealParentBackupChainIfIncremental(backup, "canceled-or-failed-child");
        if (backup == null || StringUtils.isBlank(backup.getExternalId())) {
            return backup == null;
        }
        loadBackupDetailsIfNeeded(backup);
        final Host host = findBackupJobHost(backup, vm);
        final String stageHostName = StringUtils.defaultIfBlank(getBackupDetail(backup, DETAIL_STAGE_HOST),
                host != null ? host.getName() : null);
        if (StringUtils.isBlank(stageHostName)) {
            LOG.warn("Unable to resolve stage host while cleaning canceled Commvault backup [{}]", backup.getUuid());
            return false;
        }
        String backupPath = backup.getExternalId();
        if (backupPath.contains(",")) {
            try {
                backupPath = parseExternalId(backupPath).first();
            } catch (CloudRuntimeException e) {
                LOG.warn("Unable to resolve staging path while cleaning canceled Commvault backup [{}]: {}",
                        backup.getUuid(), e.getMessage());
                return false;
            }
        }
        try {
            cleanupBackupPathOnStageHost(stageHostName, backupPath, true, vm != null ? vm.getInstanceName() : null,
                    getBackupDetail(backup, DETAIL_CHECKPOINT_NAME), getUnreferencedQcow2CheckpointNamesAfterDelete(backup),
                    getBackupDetail(backup, DETAIL_RBD_DISK_PATHS));
            return true;
        } catch (CloudRuntimeException e) {
            LOG.warn("Failed to cleanup canceled Commvault backup [{}]: {}", backup.getUuid(), e.getMessage(), e);
            return false;
        }
    }

    private boolean isWithinBackingUpSyncGracePeriod(Backup backup) {
        if (backup == null || backup.getDate() == null) {
            return true;
        }
        return System.currentTimeMillis() - backup.getDate().getTime() < BACKING_UP_SYNC_GRACE_PERIOD_MS;
    }

    private void updateBackupAsCompleted(BackupVO backupVO, String externalId, String jobDetails, Map<String, String> backupDetails, String backedUpVolumes) {
        JSONObject jsonObject = new JSONObject(jobDetails);
        String endTime = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("detailInfo").get("endTime"));
        long timestamp = Long.parseLong(endTime) * 1000L;
        Date endDate = new Date(timestamp);
        SimpleDateFormat formatterDateTime = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
        String formattedString = formatterDateTime.format(endDate);
        String size = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("detailInfo").get("sizeOfApplication"));
        String type = String.valueOf(jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("generalInfo").get("backupType"));
        backupVO.setExternalId(externalId);
        backupVO.setType(type.toUpperCase());
        try {
            backupVO.setDate(formatterDateTime.parse(formattedString));
        } catch (ParseException e) {
            String msg = String.format("Unable to parse date [%s].", endTime);
            LOG.error(msg, e);
            throw new CloudRuntimeException(msg, e);
        }
        backupVO.setSize(Long.parseLong(size));
        backupVO.setStatus(Backup.Status.BackedUp);
        backupVO.setDetails(backupDetails);
        backupVO.setBackedUpVolumes(backedUpVolumes);
    }

    private boolean reconcileInProgressBackupWithJob(VirtualMachine vm, Backup backup, AblestackCommvaultClient client, String jobId) {
        String jobDetails = client.getJobDetails(jobId);
        if (jobDetails == null) {
            LOG.warn("Failed to get Commvault job details for in-progress backup [{}] and job [{}]", backup.getUuid(), jobId);
            return false;
        }

        JSONObject jsonObject = new JSONObject(jobDetails);
        String jobState = jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("progressInfo").optString("state");
        BackupVO backupVO = backupDao.findById(backup.getId());
        if (backupVO == null) {
            return true;
        }
        backupDao.loadDetails(backupVO);

        if ("Completed".equalsIgnoreCase(jobState)) {
            List<VolumeVO> vmVolumes = volumeDao.findByInstance(vm.getId());
            vmVolumes.sort(Comparator.comparing(Volume::getDeviceId));
            String backupEngine = getBackupDetail(backupVO, DETAIL_BACKUP_ENGINE, BACKUP_ENGINE_QCOW2);
            boolean incrementalBackup = BACKUP_TYPE_INCREMENTAL.equalsIgnoreCase(backupVO.getType());
            List<String> backupFiles = buildBackupFileNames(vmVolumes, backupEngine, incrementalBackup);
            updateBackupAsCompleted(backupVO, backupVO.getExternalId(), jobDetails, backupVO.getDetails(),
                    createVolumeInfoFromVolumes(vmVolumes, backupFiles));
            backupDao.update(backupVO.getId(), backupVO);
            cleanupBackupStagingPathFromDetails(backupVO);
            cleanupBackupJobFiles(getBackupJobHostId(backupVO), backupVO.getUuid());
            LOG.info("Recovered Commvault backup [{}] for VM [{}] from BackingUp to BackedUp using job [{}]",
                    backupVO.getUuid(), vm.getInstanceName(), jobId);
            return true;
        }

        if ("Failed".equalsIgnoreCase(jobState) || "Killed".equalsIgnoreCase(jobState)) {
            LOG.warn("Removing incomplete Commvault backup [{}] for VM [{}] due to terminal job [{}] state [{}]",
                    backupVO.getUuid(), vm.getInstanceName(), jobId, jobState);
            backupVO.setStatus(Backup.Status.Failed);
            cleanupBackupStagingPathFromDetails(backupVO);
            removeBackupWithDetails(backupVO.getId());
            return true;
        }

        LOG.debug("Keeping Commvault backup [{}] for VM [{}] in BackingUp because job [{}] is in state [{}]",
                backupVO.getUuid(), vm.getInstanceName(), jobId, jobState);
        return true;
    }

    private boolean reconcileErrorBackupWithCompletedJob(VirtualMachine vm, Backup backup, AblestackCommvaultClient client, String jobId) {
        if (!ERROR_REASON_METADATA_FINALIZE.equals(getBackupDetail(backup, DETAIL_ERROR_REASON))) {
            LOG.debug("Skipping Commvault Error backup [{}] sync because the error reason [{}] is not recoverable by metadata reconciliation",
                    backup.getUuid(), getBackupDetail(backup, DETAIL_ERROR_REASON));
            return false;
        }
        String jobDetails = client.getJobDetails(jobId);
        if (jobDetails == null) {
            LOG.warn("Failed to get Commvault job details for Error backup [{}] and job [{}]", backup.getUuid(), jobId);
            return false;
        }

        JSONObject jsonObject = new JSONObject(jobDetails);
        String jobState = jsonObject.getJSONObject("job").getJSONObject("jobDetail").getJSONObject("progressInfo").optString("state");
        if (!"Completed".equalsIgnoreCase(jobState)) {
            LOG.debug("Keeping Commvault backup [{}] for VM [{}] in Error because job [{}] is in state [{}]",
                    backup.getUuid(), vm.getInstanceName(), jobId, jobState);
            return false;
        }

        BackupVO backupVO = backupDao.findById(backup.getId());
        if (backupVO == null) {
            return true;
        }
        backupDao.loadDetails(backupVO);

        try {
            List<VolumeVO> vmVolumes = volumeDao.findByInstance(vm.getId());
            vmVolumes.sort(Comparator.comparing(Volume::getDeviceId));
            String backupEngine = getBackupDetail(backupVO, DETAIL_BACKUP_ENGINE, BACKUP_ENGINE_QCOW2);
            boolean incrementalBackup = BACKUP_TYPE_INCREMENTAL.equalsIgnoreCase(backupVO.getType());
            List<String> backupFiles = buildBackupFileNames(vmVolumes, backupEngine, incrementalBackup);
            if (backupVO.getDetails() != null) {
                backupVO.getDetails().remove(DETAIL_ERROR_REASON);
            }
            backupDetailsDao.removeDetail(backupVO.getId(), DETAIL_ERROR_REASON);
            updateBackupAsCompleted(backupVO, backupVO.getExternalId(), jobDetails, backupVO.getDetails(),
                    createVolumeInfoFromVolumes(vmVolumes, backupFiles));
            if (backupDao.update(backupVO.getId(), backupVO)) {
                cleanupBackupStagingPathFromDetails(backupVO);
                cleanupBackupJobFiles(getBackupJobHostId(backupVO), backupVO.getUuid());
                LOG.info("Recovered Commvault backup [{}] for VM [{}] from Error to BackedUp using completed job [{}]",
                        backupVO.getUuid(), vm.getInstanceName(), jobId);
                return true;
            }
            LOG.warn("Failed to update recovered Commvault Error backup [{}] for VM [{}] using job [{}]",
                    backupVO.getUuid(), vm.getInstanceName(), jobId);
            return false;
        } catch (RuntimeException e) {
            LOG.warn("Failed to recover Commvault Error backup [{}] for VM [{}] using job [{}]: {}",
                    backupVO.getUuid(), vm.getInstanceName(), jobId, e.getMessage(), e);
            return false;
        }
    }

    @Override
    public boolean checkBackupAgent(final Long zoneId) {
        final AblestackCommvaultClient client = getClient(zoneId);
        String csVersionInfo = client.getCvtVersion();
        boolean version = versionCheck(csVersionInfo);
        if (version) {
            List<HostVO> Hosts = hostDao.findByDataCenterId(zoneId);
            if (CollectionUtils.isEmpty(Hosts)) {
                LOG.warn("No hosts found in zone [{}] for Commvault backup agent readiness check.", zoneId);
                return false;
            }
            int targetHostCount = 0;
            for (final HostVO host : Hosts) {
                if (host.getStatus() == Status.Up && host.getHypervisorType() == Hypervisor.HypervisorType.KVM) {
                    targetHostCount++;
                    String checkHost = client.getClientId(host.getName());
                    if (checkHost == null) {
                        LOG.info("Commvault client is not registered for host [{}] using host name [{}].", host.getPrivateIpAddress(), host.getName());
                        return false;
                    } else {
                        boolean installJob = client.getInstallActiveJob(host.getPrivateIpAddress());
                        boolean checkInstall = client.getClientProps(checkHost);
                        if (installJob || !checkInstall) {
                            if (!checkInstall) {
                                LOG.error("The host is registered with the client, but the readiness status is not normal and you must manually check the client status. host=[{}], clientId=[{}]",
                                        host.getPrivateIpAddress(), checkHost);
                            }
                            return false;
                        }
                    }
                }
            }
            if (targetHostCount == 0) {
                LOG.warn("No Up KVM hosts found in zone [{}] for Commvault backup agent readiness check. The check will be retried.", zoneId);
                return false;
            }
            LOG.info("Commvault backup agent readiness check passed for zone [{}].", zoneId);
            return true;
        }
        LOG.warn("Commvault version check failed for zone [{}]. version=[{}]", zoneId, csVersionInfo);
        return false;
    }

    @Override
    public boolean installBackupAgent(final Long zoneId) {
        final AblestackCommvaultClient client = getClient(zoneId);
        List<HostVO> Hosts = hostDao.findByDataCenterId(zoneId);
        if (CollectionUtils.isEmpty(Hosts)) {
            LOG.warn("No hosts found in zone [{}] for Commvault backup agent automatic installation.", zoneId);
            return false;
        }
        int targetHostCount = 0;
        for (final HostVO host : Hosts) {
            if (host.getStatus() == Status.Up && host.getHypervisorType() == Hypervisor.HypervisorType.KVM) {
                targetHostCount++;
                String commCell = client.getCommcell();
                JSONObject jsonObject = new JSONObject(commCell);
                String commCellId = String.valueOf(jsonObject.get("commCellId"));
                String commServeHostName = String.valueOf(jsonObject.get("commCellName"));
                Ternary<String, String, String> credentials = getKVMHyperisorCredentials(host);
                // 설치가 진행중인 호스트가 있는지 확인
                if (!waitForInstallActiveJobToFinish(client, host)) {
                    publishBackupAgentInstallFailureEventIfNeeded(host);
                    return false;
                }
                String checkHost = client.getClientId(host.getName());
                // 호스트가 클라이언트에 등록되지 않은 경우
                if (checkHost == null) {
                    LOG.info("Commvault client is not registered for host [{}] using host name [{}]. Creating install task with client name [{}].",
                            host.getPrivateIpAddress(), host.getName(), host.getPrivateIpAddress());
                    String jobId = client.installAgent(host.getPrivateIpAddress(), commCellId, commServeHostName, credentials.first(), credentials.second());
                    if (jobId != null) {
                        LOG.info("Created Commvault backup agent install job [{}] for host [{}]. Waiting for completion.", jobId, host.getPrivateIpAddress());
                        final AblestackCommvaultClient.JobStatusResult jobResult =
                                client.getJobStatusResult(jobId, COMMVAULT_INSTALL_JOB_WAIT_TIMEOUT_MS);
                        final String jobStatus = jobResult.getStatus();
                        final String failureReason = jobResult.getFailureReason();
                        if (!isCommvaultJobCompleted(jobResult)) {
                            LOG.error("Installing agent on the Commvault Backup Provider failed. jobId=[{}], jobStatus=[{}], reason=[{}]",
                                    jobId, jobStatus, failureReason);
                            publishBackupAgentInstallFailureEventIfNeeded(host);
                            if (isPermanentCommvaultInstallFailure(failureReason)) {
                                throw new CloudRuntimeException(String.format("%s host=[%s], jobId=[%s], reason=[%s]",
                                        COMMVAULT_PERMANENT_INSTALL_FAILURE_MESSAGE, host.getPrivateIpAddress(), jobId, failureReason));
                            }
                            return false;
                        }
                        LOG.info("Completed Commvault backup agent install job [{}] for host [{}].", jobId, host.getPrivateIpAddress());
                        ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, EventVO.LEVEL_INFO,
                                EventTypes.EVENT_BACKUP_AGENT_INSTALL,
                                String.format("Completed installation of the Commvault backup agent on host: %s (job ID: %s)",
                                        host.getPrivateIpAddress(), jobId),
                                host.getId(), ApiCommandResourceType.Host.toString(), 0);
                    } else {
                        LOG.error("installing agent on the Commvault Backup Provider failed to create install job on host [{}]", host.getPrivateIpAddress());
                        publishBackupAgentInstallFailureEventIfNeeded(host);
                        return false;
                    }
                } else {
                    LOG.info("Commvault client [{}] already exists for host [{}]. Checking readiness.", checkHost, host.getPrivateIpAddress());
                    // 호스트가 클라이언트에는 등록되었지만 구성이 정상적으로 되지 않은 경우 준비 상태 체크
                    boolean checkInstall = client.getClientCheckReadiness(checkHost);
                    if (!checkInstall) {
                        String readinessDetails = client.getClientCheckReadinessDetails(checkHost);
                        LOG.error("The host is registered with the client, but the readiness status is not normal and you must manually check the client status. host=[{}], clientId=[{}], details=[{}]",
                                host.getPrivateIpAddress(), checkHost, readinessDetails);
                        return false;
                    }
                }
            }
        }
        if (targetHostCount == 0) {
            LOG.warn("No Up KVM hosts found in zone [{}] for Commvault backup agent automatic installation. The installation will be retried.", zoneId);
            return false;
        }
        return true;
    }

    private boolean waitForInstallActiveJobToFinish(AblestackCommvaultClient client, HostVO host) {
        final long deadline = System.currentTimeMillis() + COMMVAULT_INSTALL_JOB_WAIT_TIMEOUT_MS;
        boolean loggedWaiting = false;
        while (hasInstallActiveJob(client, host)) {
            if (!loggedWaiting) {
                LOG.info("Waiting for existing Commvault backup agent install job to finish before creating a new install job. host=[{}], timeoutMillis=[{}]",
                        host.getPrivateIpAddress(), COMMVAULT_INSTALL_JOB_WAIT_TIMEOUT_MS);
                loggedWaiting = true;
            }
            if (System.currentTimeMillis() >= deadline) {
                LOG.warn("Timed out waiting for existing Commvault client agent install job to finish. host=[{}], timeoutMillis=[{}]",
                        host.getPrivateIpAddress(), COMMVAULT_INSTALL_JOB_WAIT_TIMEOUT_MS);
                return false;
            }
            try {
                Thread.sleep(COMMVAULT_INSTALL_JOB_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.error("Interrupted while waiting for Commvault client agent install job to finish. host=[{}]",
                        host.getPrivateIpAddress(), e);
                return false;
            }
        }
        return true;
    }

    private boolean hasInstallActiveJob(AblestackCommvaultClient client, HostVO host) {
        return client.getInstallActiveJob(host.getName()) || client.getInstallActiveJob(host.getPrivateIpAddress());
    }

    private boolean isCommvaultJobCompleted(final AblestackCommvaultClient.JobStatusResult jobResult) {
        return jobResult != null && "Completed".equalsIgnoreCase(jobResult.getStatus());
    }

    private String formatCommvaultJobResult(final String jobId, final AblestackCommvaultClient.JobStatusResult jobResult) {
        if (jobResult == null) {
            return String.format("jobId=[%s], status=[unknown], reason=[unknown]", jobId);
        }

        final String status = StringUtils.defaultIfBlank(jobResult.getStatus(), "unknown");
        final String failureReason = StringUtils.defaultIfBlank(jobResult.getFailureReason(), "unknown");
        return String.format("jobId=[%s], status=[%s], reason=[%s]", jobId, status, failureReason);
    }

    private boolean isPermanentCommvaultInstallFailure(String failureReason) {
        if (StringUtils.isBlank(failureReason)) {
            return false;
        }
        String normalizedReason = failureReason.toLowerCase(Locale.ROOT);
        return normalizedReason.contains("software cache") &&
                (normalizedReason.contains("required media version") || normalizedReason.contains("missing"));
    }

    private void publishBackupAgentInstallFailureEventIfNeeded(HostVO host) {
        if (hasBackupAgentInstallFailureEvent(host.getId())) {
            return;
        }
        ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, Account.ACCOUNT_ID_SYSTEM, EventVO.LEVEL_ERROR, EventTypes.EVENT_BACKUP_AGENT_INSTALL,
                "Failed to install the Commvault backup agent on host: " + host.getPrivateIpAddress(), host.getId(), ApiCommandResourceType.Host.toString(), 0);
    }

    private boolean hasBackupAgentInstallFailureEvent(long hostId) {
        return eventDao.existsByTypeAndResourceAndLevel(EventTypes.EVENT_BACKUP_AGENT_INSTALL, hostId,
                ApiCommandResourceType.Host.toString(), EventVO.LEVEL_ERROR);
    }

    @Override
    public boolean importBackupPlan(final Long zoneId, final String retentionPeriod, final String externalId) {
        if (retentionPeriod != null) {
            throw new CloudRuntimeException("Configure Commvault Plan retention in the Commvault Web UI, not in Mold");
        }
        final AblestackCommvaultClient client = getClient(zoneId);
        // Reject unsupported copies before deleting schedules or assigning the Plan to Hosts.
        client.validatePlanBackupDestinations(externalId);
        // 선택한 백업 정책의 RPO 편집 Commvault API 호출
        String type = "deleteRpo";
        String taskId = client.getScheduleTaskId(type, externalId);
        if (taskId == null) {
            throw new CloudRuntimeException("Failed to get plan details schedule task id commvault api");
        }
        String subTaskId = client.getSubTaskId(taskId);
        if (subTaskId != null) {
            boolean result = client.deleteSchedulePolicy(taskId,subTaskId);
            if (!result) {
                throw new CloudRuntimeException("Failed to delete schedule policy commvault api");
            }
        }
        // Read the Plan identity for Host assignment; Plan retention remains operator-managed.
        type = "updateRpo";
        String planEntity = client.getScheduleTaskId(type, externalId);
        if (planEntity == null) {
            throw new CloudRuntimeException("Failed to get plan details commvault api");
        }
        JSONObject jsonObject = new JSONObject(planEntity);
        String planType = String.valueOf(jsonObject.get("planType"));
        String planName = String.valueOf(jsonObject.get("planName"));
        String planSubtype = String.valueOf(jsonObject.get("planSubtype"));
        String planId = String.valueOf(jsonObject.get("planId"));
        JSONObject entityInfo = jsonObject.getJSONObject("entityInfo");
        String companyId = String.valueOf(entityInfo.get("companyId"));
        // 호스트에 선택한 백업 정책 설정 Commvault API 호출
        String path = "/";
        List<HostVO> Hosts = hostDao.findByDataCenterId(zoneId);
        for (final HostVO host : Hosts) {
            String backupSetId = client.getDefaultBackupSetId(host.getName());
            if (backupSetId != null) {
                if (!client.setBackupSet(path, planType, planName, planSubtype, planId, companyId, backupSetId)) {
                    throw new CloudRuntimeException("Failed to setting backup plan for client commvault api");
                }
            }
        }
        return true;
    }

    @Override
    public boolean updateBackupPlan(final Long zoneId, final String retentionPeriod, final String externalId) {
        throw new CloudRuntimeException("Configure Commvault Plan retention in the Commvault Web UI, not in Mold");
    }

    private static String getUrlDomain(String url) throws URISyntaxException {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URI.MalformedURIException e) {
            throw new CloudRuntimeException("Failed to cast URI");
        }

        return uri.getHost();
    }

    private AblestackCommvaultClient getClient(final Long zoneId) {
        final ClientSettings settings = new ClientSettings(CommvaultUrl.valueIn(zoneId), CommvaultUsername.valueIn(zoneId),
                CommvaultPassword.valueIn(zoneId), Boolean.TRUE.equals(CommvaultValidateSSLSecurity.valueIn(zoneId)),
                CommvaultApiRequestTimeout.valueIn(zoneId));
        return getOrCreateClient(zoneId, settings);
    }

    AblestackCommvaultClient getOrCreateClient(final Long zoneId, final ClientSettings settings) {
        return clientsByZone.compute(zoneId, (key, cached) -> {
            if (cached != null && cached.settings.matches(settings)) {
                return cached;
            }
            final AblestackCommvaultClient client = createClient(settings);
            if (cached != null) {
                final String zoneCachePrefix = zoneId + ":";
                primaryCopyIdsByStoragePolicy.keySet().removeIf(cacheKey -> cacheKey.startsWith(zoneCachePrefix));
            }
            return new CachedClient(settings, client);
        }).client;
    }

    AblestackCommvaultClient createClient(final ClientSettings settings) {
        try {
            return new AblestackCommvaultClient(settings.url, settings.username, settings.password,
                    settings.validateCertificate, settings.timeout);
        } catch (URISyntaxException e) {
            throw new CloudRuntimeException("Failed to parse Commvault API URL: " + e.getMessage());
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            LOG.error("Failed to build Commvault API client due to: ", e);
        }
        throw new CloudRuntimeException("Failed to build Commvault API client");
    }

    static final class ClientSettings {
        private final String url;
        private final String username;
        private final String password;
        private final boolean validateCertificate;
        private final int timeout;

        ClientSettings(String url, String username, String password, boolean validateCertificate, int timeout) {
            this.url = url;
            this.username = username;
            this.password = password;
            this.validateCertificate = validateCertificate;
            this.timeout = timeout;
        }

        boolean matches(ClientSettings other) {
            return other != null && Objects.equals(url, other.url) && Objects.equals(username, other.username)
                    && Objects.equals(password, other.password) && validateCertificate == other.validateCertificate
                    && timeout == other.timeout;
        }
    }

    private static final class CachedClient {
        private final ClientSettings settings;
        private final AblestackCommvaultClient client;

        private CachedClient(ClientSettings settings, AblestackCommvaultClient client) {
            this.settings = settings;
            this.client = client;
        }
    }

    protected Ternary<String, String, String> getKVMHyperisorCredentials(HostVO host) {

        String username = null;
        String password = null;

        if (host != null && host.getHypervisorType() ==  Hypervisor.HypervisorType.KVM) {
            hostDao.loadDetails(host);
            password = host.getDetail("password");
            username = host.getDetail("username");
        }
        if ( password == null  || username == null) {
            throw new CloudRuntimeException("Cannot find login credentials for HYPERVISOR " + Objects.requireNonNull(host).getUuid());
        }

        return new Ternary<>(username, password, null);
    }

    private void cleanupBackupPathOnStageHost(String clientName, String path, boolean forced, String vmName, String checkpointName,
            String cleanupCheckpointNames, String diskPaths) {
        HostVO stageHost = hostDao.findByName(clientName);
        if (stageHost == null) {
            throw new CloudRuntimeException(String.format("Unable to find stage host [%s] for backup cleanup", clientName));
        }
        AblestackDeleteBackupCommand command = new AblestackDeleteBackupCommand(path, null, null, null, forced);
        final int deleteTimeout = BackupDataOperationTimeout.value();
        if (deleteTimeout > 0) {
            command.setTimeout(deleteTimeout);
        }
        command.setBackupProvider("ablestack-commvault");
        command.setVmName(vmName);
        command.setCheckpointName(checkpointName);
        command.setCleanupCheckpointNames(cleanupCheckpointNames);
        command.setDiskPaths(diskPaths);
        try {
            BackupAnswer answer = (BackupAnswer) agentManager.send(stageHost.getId(), command);
            if (answer == null || !answer.getResult()) {
                throw new CloudRuntimeException(String.format("Failed to delete Commvault backup path on host %s due to: %s",
                        stageHost.getName(), answer != null ? answer.getDetails() : "no answer received"));
            }
        } catch (AgentUnavailableException e) {
            throw new CloudRuntimeException("Unable to contact backend control plane to delete Commvault backup");
        } catch (OperationTimedoutException e) {
            throw new CloudRuntimeException("Operation to delete Commvault backup timed out, please try again");
        }
    }

    public static boolean isRetentionExpired(String retainedUntil) {
        if (retainedUntil == null || retainedUntil.trim().isEmpty() || "null".equals(retainedUntil)) {
            return false;
        }
        try {
            long timestamp = Long.parseLong(retainedUntil) * 1000L;
            Date retainedDate = new Date(timestamp);
            Date currentDate = new Date();
            return currentDate.after(retainedDate);
        } catch (Exception e) {
            LOG.info("parsing error: " + e.getMessage());
            return false;
        }
    }

    public static boolean versionCheck(String csVersionInfo) {
        // 버전 체크 기준 : 11 SP44.20
        if (StringUtils.isBlank(csVersionInfo)) {
            throw new CloudRuntimeException("Commvault version must not be null or empty.");
        }
        String version = csVersionInfo.trim();
        Matcher matcher = VERSION_PATTERN.matcher(version);
        if (!matcher.matches()) {
            throw new CloudRuntimeException("Unexpected Commvault version format: " + csVersionInfo);
        }
        int major = Integer.parseInt(matcher.group(1));
        int featureRelease = Integer.parseInt(matcher.group(2));
        int maintenance = Integer.parseInt(matcher.group(3));
        if (major < BASE_MAJOR || (major == BASE_MAJOR && featureRelease < BASE_FR) || (major == BASE_MAJOR && featureRelease == BASE_FR && maintenance < BASE_MT)) {
            throw new CloudRuntimeException(String.format("The Commvault version is too low. Supports versions %d SP%d.%d and higher. Current version: %s", BASE_MAJOR, BASE_FR, BASE_MT, csVersionInfo));
        }
        return true;
    }

    @Override
    public Pair<Boolean, String> restoreBackupToVM(Long backupId, String vmName) {
        // TODO Auto-generated method stub
        throw new UnsupportedOperationException("Unimplemented method 'restoreBackupToVM'");
    }
}
