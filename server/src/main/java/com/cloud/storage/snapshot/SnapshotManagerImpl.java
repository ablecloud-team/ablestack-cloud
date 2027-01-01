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
package com.cloud.storage.snapshot;


import com.cloud.storage.StoragePoolStatus;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.inject.Inject;
import javax.naming.ConfigurationException;

import com.cloud.host.dao.HostDao;
import com.cloud.storage.Upload;
import com.cloud.storage.dao.SnapshotDetailsDao;
import org.apache.cloudstack.acl.SecurityChecker;
import com.cloud.api.ApiDBUtils;
import org.apache.cloudstack.annotation.AnnotationService;
import org.apache.cloudstack.annotation.dao.AnnotationDao;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.api.ApiConstants;
import org.apache.cloudstack.api.command.user.snapshot.CopySnapshotCmd;
import org.apache.cloudstack.api.command.user.snapshot.CreateSnapshotPolicyCmd;
import org.apache.cloudstack.api.command.user.snapshot.DeleteSnapshotPoliciesCmd;
import org.apache.cloudstack.api.command.user.snapshot.ExtractSnapshotCmd;
import org.apache.cloudstack.api.command.user.snapshot.ListSnapshotPoliciesCmd;
import org.apache.cloudstack.api.command.user.snapshot.ListSnapshotsCmd;
import org.apache.cloudstack.api.command.user.snapshot.UpdateSnapshotPolicyCmd;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.engine.subsystem.api.storage.CreateCmdResult;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreCapabilities;
import org.apache.cloudstack.engine.subsystem.api.storage.DataStoreManager;
import org.apache.cloudstack.engine.subsystem.api.storage.EndPoint;
import org.apache.cloudstack.engine.subsystem.api.storage.EndPointSelector;
import org.apache.cloudstack.engine.subsystem.api.storage.ObjectInDataStoreStateMachine;
import org.apache.cloudstack.engine.subsystem.api.storage.PrimaryDataStore;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotDataFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotResult;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotService;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotStrategy;
import org.apache.cloudstack.engine.subsystem.api.storage.SnapshotStrategy.SnapshotOperation;
import org.apache.cloudstack.engine.subsystem.api.storage.StorageStrategyFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeDataFactory;
import org.apache.cloudstack.engine.subsystem.api.storage.VolumeInfo;
import org.apache.cloudstack.engine.subsystem.api.storage.ZoneScope;
import org.apache.cloudstack.framework.async.AsyncCallFuture;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.Configurable;
import org.apache.cloudstack.framework.config.dao.ConfigurationDao;
import org.apache.cloudstack.framework.jobs.AsyncJob;
import org.apache.cloudstack.framework.jobs.dao.AsyncJobDao;
import org.apache.cloudstack.managed.context.ManagedContextRunnable;
import org.apache.cloudstack.reservation.dao.ReservationDao;
import org.apache.cloudstack.resourcedetail.SnapshotPolicyDetailVO;
import org.apache.cloudstack.resourcedetail.dao.SnapshotPolicyDetailsDao;
import org.apache.cloudstack.snapshot.SnapshotHelper;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.SnapshotDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.SnapshotDataStoreVO;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;
import org.apache.cloudstack.storage.image.datastore.ImageStoreEntity;
import org.apache.cloudstack.utils.reflectiontostringbuilderutils.ReflectionToStringBuilderUtils;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.collections.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.builder.ReflectionToStringBuilder;
import org.apache.commons.lang3.builder.ToStringStyle;
import org.springframework.stereotype.Component;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;
import com.cloud.agent.api.DeleteSnapshotsDirCommand;
import com.cloud.alert.AlertManager;
import com.cloud.api.commands.ListRecurringSnapshotScheduleCmd;
import com.cloud.api.query.MutualExclusiveIdsManagerBase;
import com.cloud.configuration.Config;
import com.cloud.configuration.Resource.ResourceType;
import com.cloud.dc.ClusterVO;
import com.cloud.dc.DataCenter;
import com.cloud.dc.DataCenterVO;
import com.cloud.dc.dao.ClusterDao;
import com.cloud.dc.dao.DataCenterDao;
import com.cloud.domain.dao.DomainDao;
import com.cloud.event.ActionEvent;
import com.cloud.event.ActionEventUtils;
import com.cloud.event.EventTypes;
import com.cloud.event.EventVO;
import com.cloud.event.UsageEventUtils;
import com.cloud.dr.cluster.DrVolumeOperationGuard;
import com.cloud.ftctl.FtctlLifecyclePolicy;
import com.cloud.dr.cluster.DrVolumeOperationGuard.Operation;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.exception.ResourceUnavailableException;
import com.cloud.exception.StorageUnavailableException;
import com.cloud.host.HostVO;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.org.Grouping;
import com.cloud.projects.Project.ListProjectResourcesCriteria;
import com.cloud.resource.ResourceManager;
import com.cloud.resourcelimit.CheckedReservation;
import com.cloud.server.ResourceTag.ResourceObjectType;
import com.cloud.server.TaggedResourceService;
import com.cloud.storage.CreateSnapshotPayload;
import com.cloud.storage.DataStoreRole;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.ScopeType;
import com.cloud.storage.Snapshot;
import com.cloud.storage.Snapshot.Type;
import com.cloud.storage.SnapshotPolicyVO;
import com.cloud.storage.SnapshotScheduleVO;
import com.cloud.storage.SnapshotVO;
import com.cloud.storage.Storage;
import com.cloud.storage.Storage.ImageFormat;
import com.cloud.storage.Storage.StoragePoolType;
import com.cloud.storage.StorageManager;
import com.cloud.storage.StoragePool;
import com.cloud.storage.VMTemplateStorageResourceAssoc;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.SnapshotDao;
import com.cloud.storage.dao.SnapshotPolicyDao;
import com.cloud.storage.dao.SnapshotScheduleDao;
import com.cloud.storage.dao.SnapshotZoneDao;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.template.TemplateConstants;
import com.cloud.tags.ResourceTagVO;
import com.cloud.tags.dao.ResourceTagDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.AccountVO;
import com.cloud.user.DomainManager;
import com.cloud.user.ResourceLimitService;
import com.cloud.user.User;
import com.cloud.user.dao.AccountDao;
import com.cloud.utils.DateUtil;
import com.cloud.utils.DateUtil.IntervalType;
import com.cloud.utils.NumbersUtil;
import com.cloud.utils.Pair;
import com.cloud.storage.clvm.ClvmPoolManager;
import com.cloud.utils.Ternary;
import com.cloud.utils.concurrency.NamedThreadFactory;
import com.cloud.utils.db.DB;
import com.cloud.utils.db.Filter;
import com.cloud.utils.db.GlobalLock;
import com.cloud.utils.db.JoinBuilder;
import com.cloud.utils.db.SearchBuilder;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.UserVmManager;
import com.cloud.vm.UserVmVO;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.VirtualMachine.State;
import com.cloud.vm.dao.UserVmDao;
import com.cloud.vm.snapshot.VMSnapshot;
import com.cloud.vm.snapshot.VMSnapshotDetailsVO;
import com.cloud.vm.snapshot.VMSnapshotVO;
import com.cloud.vm.snapshot.dao.VMSnapshotDao;
import com.cloud.vm.snapshot.dao.VMSnapshotDetailsDao;

@Component
public class SnapshotManagerImpl extends MutualExclusiveIdsManagerBase implements SnapshotManager, SnapshotApiService, Configurable {
    @Inject
    private FtctlLifecyclePolicy ftctlLifecyclePolicy;
    @Inject private com.cloud.storage.dao.VolumeDetailsDao allocationDetailsDao;


    private static final String KVM_STORAGE_SNAPSHOT_DETAIL = "kvmStorageSnapshot";
    private static final String KVM_FILE_BASED_STORAGE_SNAPSHOT_DETAIL = "kvmFileBasedStorageSnapshot";
    @Inject
    VMTemplateDao _templateDao;
    @Inject
    UserVmDao _vmDao;
    @Inject
    VolumeDao _volsDao;
    @Inject
    AccountDao _accountDao;
    @Inject
    SnapshotDao _snapshotDao;
    @Inject
    SnapshotDataStoreDao _snapshotStoreDao;
    @Inject
    PrimaryDataStoreDao _storagePoolDao;
    @Inject
    SnapshotPolicyDao _snapshotPolicyDao;
    @Inject
    SnapshotPolicyDetailsDao snapshotPolicyDetailsDao;
    @Inject
    SnapshotScheduleDao _snapshotScheduleDao;
    @Inject
    AsyncJobDao snapshotAsyncJobDao;
    @Inject
    DomainDao _domainDao;
    @Inject
    DiskOfferingDao diskOfferingDao;
    @Inject
    StorageManager _storageMgr;
    @Inject
    SnapshotScheduler _snapSchedMgr;
    @Inject
    AccountManager _accountMgr;
    @Inject
    AlertManager _alertMgr;
    @Inject
    ClusterDao _clusterDao;
    @Inject
    HostDao hostDao;
    @Inject
    ResourceLimitService _resourceLimitMgr;
    @Inject
    ReservationDao reservationDao;
    @Inject
    DomainManager _domainMgr;
    @Inject
    ResourceTagDao _resourceTagDao;
    @Inject
    ConfigurationDao _configDao;
    @Inject
    VMSnapshotDao _vmSnapshotDao;
    @Inject
    DataStoreManager dataStoreMgr;
    @Inject
    SnapshotService snapshotSrv;
    @Inject
    VolumeDataFactory volFactory;
    @Inject
    SnapshotDataFactory snapshotFactory;
    @Inject
    EndPointSelector _epSelector;
    @Inject
    ResourceManager _resourceMgr;
    @Inject
    StorageStrategyFactory _storageStrategyFactory;
    @Inject
    public TaggedResourceService taggedResourceService;
    @Inject
    private AnnotationDao annotationDao;
    @Inject
    private org.apache.cloudstack.backup.AblestackBackupOperationGuard ablestackBackupOperationGuard;

    @Inject
    protected SnapshotHelper snapshotHelper;
    @Inject
    DataCenterDao dataCenterDao;
    @Inject
    SnapshotZoneDao snapshotZoneDao;
    @Inject
    VMSnapshotDetailsDao vmSnapshotDetailsDao;
    @Inject
    SnapshotDataFactory snapshotDataFactory;
    @Inject
    SnapshotDetailsDao snapshotDetailsDao;
    @Inject
    com.cloud.vm.dao.VMInstanceDetailsDao pciTopologyDetailsDao;
    @Inject private com.cloud.vm.VmCreationSourceService creationSourceService;

    private int _totalRetries;
    private int _pauseInterval;
    private int snapshotBackupRetries, snapshotBackupRetryInterval;

    private ScheduledExecutorService backupSnapshotExecutor;

    protected DataStore getSnapshotZoneImageStore(long snapshotId, long zoneId) {
        List<SnapshotDataStoreVO> snapshotImageStoreList = _snapshotStoreDao.listReadyBySnapshot(snapshotId, DataStoreRole.Image);
        for (SnapshotDataStoreVO ref : snapshotImageStoreList) {
            Long entryZoneId = dataStoreMgr.getStoreZoneId(ref.getDataStoreId(), ref.getRole());
            if (entryZoneId != null && entryZoneId.equals(zoneId)) {
                return dataStoreMgr.getDataStore(ref.getDataStoreId(), ref.getRole());
            }
        }
        return null;
    }

    protected boolean isBackupSnapshotToSecondaryForZone(long zoneId) {
        if (Boolean.FALSE.equals(SnapshotInfo.BackupSnapshotAfterTakingSnapshot.value())) {
            return false;
        }
        DataCenterVO zone = dataCenterDao.findById(zoneId);
        return !DataCenter.Type.Edge.equals(zone.getType());
    }

    private ResourceType getStoreResourceType(long dataCenterId, Snapshot.LocationType locationType) {
        ResourceType storeResourceType = ResourceType.secondary_storage;
        if (!isBackupSnapshotToSecondaryForZone(dataCenterId) ||
                Snapshot.LocationType.PRIMARY.equals(locationType)) {
            storeResourceType = ResourceType.primary_storage;
        }
        return storeResourceType;
    }

    @Override
    public String getConfigComponentName() {
        return SnapshotManager.class.getSimpleName();
    }

    @Override
    public ConfigKey<?>[] getConfigKeys() {
        return new ConfigKey<?>[] {BackupRetryAttempts, BackupRetryInterval, SnapshotHourlyMax, SnapshotDailyMax, SnapshotMonthlyMax, SnapshotWeeklyMax, usageSnapshotSelection,
                SnapshotInfo.BackupSnapshotAfterTakingSnapshot, VmStorageSnapshotKvm, kvmIncrementalSnapshot, snapshotDeltaMax, snapshotShowChainSize, UseStorageReplication, KVMSnapshotEnabled};
    }

    @Override
    public Answer sendToPool(Volume vol, Command cmd) {
        StoragePool pool = (StoragePool)dataStoreMgr.getPrimaryDataStore(vol.getPoolId());
        long[] hostIdsToTryFirst = null;

        Long vmHostId = getHostIdForSnapshotOperation(vol);

        if (vmHostId != null) {
            hostIdsToTryFirst = new long[] {vmHostId};
        }

        List<Long> hostIdsToAvoid = new ArrayList<Long>();
        for (int retry = _totalRetries; retry >= 0; retry--) {
            try {
                Pair<Long, Answer> result = _storageMgr.sendToPool(pool, hostIdsToTryFirst, hostIdsToAvoid, cmd);
                if (result.second().getResult()) {
                    return result.second();
                }
                if (logger.isDebugEnabled()) {
                    logger.debug("The result for " + cmd.getClass().getName() + " is " + result.second().getDetails() + " through " + result.first());
                }
                hostIdsToAvoid.add(result.first());
            } catch (StorageUnavailableException e1) {
                logger.warn("Storage unavailable ", e1);
                return null;
            }

            try {
                Thread.sleep(_pauseInterval * 1000);
            } catch (InterruptedException e) {
                logger.debug("[ignored] interrupted while retry cmd.");
            }

            logger.debug("Retrying...");
        }

        logger.warn("After " + _totalRetries + " retries, the command " + cmd.getClass().getName() + " did not succeed.");

        return null;
    }

    @Override
    public Long getHostIdForSnapshotOperation(Volume vol) {
        VMInstanceVO vm = _vmDao.findById(vol.getInstanceId());
        if (vm != null) {
            if (vm.getHostId() != null) {
                return vm.getHostId();
            } else if (vm.getLastHostId() != null) {
                return vm.getLastHostId();
            }
        }
        return null;
    }

    private void validateAllocationRevert(Long snapshotId) {
        SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
        if (snapshot != null) {
            Map<String, String> details = allocationDetailsDao.listDetailsKeyPairs(snapshot.getVolumeId());
            if (com.cloud.storage.VolumeAllocationLifecycle.intent(details).isEmpty()) { return; }
            VolumeVO source = _volsDao.findById(snapshot.getVolumeId());
            if (source == null || source.getFormat() == null || source.getPassphraseId() != null || source.getKmsKeyId() != null
                    || snapshot.getHypervisorType() != HypervisorType.KVM || snapshot.getSize() <= 0) {
                throw new InvalidParameterValueException("ALLOCATION_REVERT_INVALID: an unencrypted KVM volume and a valid snapshot are required");
            }
            com.cloud.storage.VolumeAllocationLifecycle.requireMetadataOnly(details, source.getSize(), source.getSize(), source.getFormat().toString());
        }
    }

    @Override
    public Snapshot revertSnapshot(Long snapshotId) {
        validateAllocationRevert(snapshotId);
        SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
        if (snapshot == null) {
            throw new InvalidParameterValueException("No such snapshot");
        }

        if (Type.GROUP.name().equals(snapshot.getTypeDescription())) {
            throw new InvalidParameterValueException(String.format("The snapshot [%s] is part of a [%s] snapshots and cannot be reverted separately", snapshot, snapshot.getTypeDescription()));
        }
        Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, snapshot);
        try (var ft = ftctlLifecyclePolicy.enterVolumeOperation(snapshot.getVolumeId(), null, "restore a snapshot on");
             var drGuard = DrVolumeOperationGuard.enter(snapshot.getVolumeId(), null, Operation.REVERT)) {
            return revertSnapshotUnderDrGuard(snapshotId, snapshot, caller);
        }
    }

    private Snapshot revertSnapshotUnderDrGuard(Long snapshotId, SnapshotVO snapshot, Account caller) {
        VolumeVO volume = _volsDao.findById(snapshot.getVolumeId());
        if (volume != null) { _accountMgr.checkAccess(caller, null, true, volume); }
        UserVmVO vm = volume == null || volume.getInstanceId() == null ? null : _vmDao.findById(volume.getInstanceId());
        if (vm != null) { _accountMgr.checkAccess(caller, null, true, vm); }
        String reason = SnapshotOperationContext.revertReason(volume, vm,
                vm != null && !_vmSnapshotDao.findByVm(volume.getInstanceId()).isEmpty(), false);
        if (!reason.isEmpty()) { throw new InvalidParameterValueException(reason + ": Snapshot source is not available for revert"); }
        validateNoBackupActivityOrHistoryForVolumeSnapshot(volume.getId(), "revert");

        DataStoreRole dataStoreRole = snapshotHelper.getDataStoreRole(snapshot);

        SnapshotInfo snapshotInfo = snapshotFactory.getSnapshotWithRoleAndZone(snapshotId, dataStoreRole, volume.getDataCenterId());

        if (snapshotInfo == null) {
            throw new CloudRuntimeException(String.format("snapshot %s [%s] does not exists in data store", snapshot.getName(), snapshot.getUuid()));
        }

        SnapshotStrategy snapshotStrategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, SnapshotOperation.REVERT);

        if (snapshotStrategy == null) {
            logger.error("Unable to find snapshot strategy to handle snapshot {}", snapshot);
            String errorMsg = String.format("Revert snapshot command failed for snapshot %s, because this command is supported only for KVM hypervisor", snapshot);
            throw new CloudRuntimeException(errorMsg);
        }

        Map<String, String> pciProfile = vm != null && volume.getVolumeType() == Volume.Type.ROOT
                && snapshot.getHypervisorType() == HypervisorType.KVM
                ? com.cloud.vm.PciTopologyDetails.sourceProfile(snapshotDetailsDao.listDetailsKeyPairs(snapshotId),
                        com.cloud.vm.VmCreationSourceService.PREFIX) : Map.of();

        boolean result = snapshotStrategy.revertSnapshot(snapshotInfo);
        if (result) {
            com.cloud.vm.PciTopologyDetails.inheritSourceProfile(vm, pciProfile, pciTopologyDetailsDao);
            updateVolumeSizeAndPrimaryStorageCount(volume, snapshot);
            endSnapshotChainForVolume(snapshot.getVolumeId(), snapshot.getHypervisorType());
            return snapshotInfo;
        }
        return null;
    }

    public void updateVolumeSizeAndPrimaryStorageCount(VolumeVO volume, SnapshotVO snapshot) {
        Long differenceBetweenVolumeAndSnapshotSize = new Long(volume.getSize() - snapshot.getSize());
        if (differenceBetweenVolumeAndSnapshotSize != 0) {
            if (differenceBetweenVolumeAndSnapshotSize > 0) {
                _resourceLimitMgr.decrementResourceCount(snapshot.getAccountId(), ResourceType.primary_storage, differenceBetweenVolumeAndSnapshotSize);
            } else if (differenceBetweenVolumeAndSnapshotSize < 0) {
                _resourceLimitMgr.incrementResourceCount(snapshot.getAccountId(), ResourceType.primary_storage, differenceBetweenVolumeAndSnapshotSize * -1L);
            }
            volume.setSize(snapshot.getSize());
            _volsDao.update(volume.getId(), volume);
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_VOLUME_RESIZE, volume.getAccountId(), volume.getDataCenterId(), volume.getId(), volume.getName(),
                    volume.getDiskOfferingId(), volume.getTemplateId(), volume.getSize(), Volume.class.getName(), volume.getUuid());
        }
    }

    /**
     * Marks the snapshot chain as finished if the volume is on KVM.
     * */
    @Override
    public void endSnapshotChainForVolume(long volumeId, HypervisorType hypervisorType) {
        if (!HypervisorType.KVM.equals(hypervisorType)) {
            return;
        }

        List<SnapshotDataStoreVO> snapshots;
        SnapshotDataStoreVO snapshotOnPrimary = _snapshotStoreDao.findLatestSnapshotForVolume(volumeId, DataStoreRole.Primary);

        if (snapshotOnPrimary != null) {
            snapshots = _snapshotStoreDao.listBySnapshotId(snapshotOnPrimary.getSnapshotId());
        } else {
            SnapshotDataStoreVO snapshotOnSecondary = _snapshotStoreDao.findLatestSnapshotForVolume(volumeId, DataStoreRole.Image);
            snapshots = snapshotOnSecondary != null ? _snapshotStoreDao.listBySnapshotId(snapshotOnSecondary.getSnapshotId()) : null;
        }

        if (CollectionUtils.isEmpty(snapshots)) {
            return;
        }

        for (SnapshotDataStoreVO snapshotDataStoreVO : snapshots) {
            snapshotDataStoreVO.setEndOfChain(true);
            _snapshotStoreDao.update(snapshotDataStoreVO.getId(), snapshotDataStoreVO);
        }
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_POLICY_UPDATE, eventDescription = "updating snapshot policy", async = true)
    public SnapshotPolicy updateSnapshotPolicy(UpdateSnapshotPolicyCmd cmd) {
        return Transaction.execute((TransactionCallback<SnapshotPolicy>) status -> {
            SnapshotPolicyVO policy = _snapshotPolicyDao.lockRow(cmd.getId(), true);
            if (policy == null) {
                throw new InvalidParameterValueException("Snapshot policy does not exist");
            }
            VolumeInfo volume = volFactory.getVolume(policy.getVolumeId());
            if (volume == null) {
                throw new InvalidParameterValueException("No such volume exist");
            }
            _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, volume);
            boolean previousDisplay = policy.isDisplay();
            if (cmd.getDisplay() != null) {
                if (Boolean.TRUE.equals(cmd.getDisplay())) {
                    DrVolumeOperationGuard.check(policy.getVolumeId(), null, Operation.SNAPSHOT_POLICY);
                }
                policy.setDisplay(cmd.getDisplay());
            }
            if (cmd.getCustomId() != null) {
                policy.setUuid(cmd.getCustomId());
            }
            if (!_snapshotPolicyDao.update(policy.getId(), policy)) {
                throw new CloudRuntimeException("Unable to update snapshot policy");
            }
            _snapSchedMgr.scheduleOrCancelNextSnapshotJobOnDisplayChange(policy, previousDisplay);
            return policy;
        });
    }

    @Override
    @DB
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_CREATE, eventDescription = "creating snapshot", async = true)
    public Snapshot createSnapshot(Long volumeId, Long policyId, Long snapshotId, Account snapshotOwner) {
        VolumeInfo volume = volFactory.getVolume(volumeId);
        if (volume == null) {
            throw new InvalidParameterValueException("No such volume exist");
        }

        if (volume.getState() != Volume.State.Ready) {
            throw new InvalidParameterValueException("Volume is not in ready state");
        }

        // does the caller have the authority to act on this volume
        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, volume);
        try (var drGuard = DrVolumeOperationGuard.enter(volumeId, null, Operation.SNAPSHOT)) {
            return createSnapshotUnderDrGuard(volumeId, policyId, snapshotId, snapshotOwner, volume);
        }
    }

    private Snapshot createSnapshotUnderDrGuard(Long volumeId, Long policyId, Long snapshotId, Account snapshotOwner, VolumeInfo volume) {

        SnapshotInfo snapshot = snapshotFactory.getSnapshotOnPrimaryStore(snapshotId);
        if (snapshot == null) {
            logger.debug("Failed to create snapshot");
            throw new CloudRuntimeException("Failed to create snapshot");
        }
        try {
            postCreateSnapshot(volumeId, snapshot.getId(), policyId, hostDao.findClusterIdByVolumeInfo(volume));
            //Check if the snapshot was removed while backingUp. If yes, do not log snapshot create usage event
            SnapshotVO freshSnapshot = _snapshotDao.findById(snapshot.getId());
            if (freshSnapshot != null) {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_SNAPSHOT_CREATE, snapshot.getAccountId(), snapshot.getDataCenterId(), snapshotId, snapshot.getName(), null, null,
                        volume.getSize(), snapshot.getClass().getName(), snapshot.getUuid());
            }
            _resourceLimitMgr.incrementResourceCount(snapshotOwner.getId(), ResourceType.snapshot);

        } catch (Exception e) {
            logger.debug("Failed to create snapshot", e);
            throw new CloudRuntimeException("Failed to create snapshot", e);
        }

        return snapshot;
    }

    @Override
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_EXTRACT, eventDescription = "extracting snapshot", async = true)
    public SnapshotExtractResult extractSnapshot(ExtractSnapshotCmd cmd) {
        Account caller = CallContext.current().getCallingAccount();
        Long snapshotId = cmd.getId();
        Long zoneId = cmd.getZoneId();

        if (!_accountMgr.isRootAdmin(caller.getId()) && ApiDBUtils.isExtractionDisabled()) {
            logger.error("Extraction is disabled through [{}].", Config.DisableExtraction);
            throw new PermissionDeniedException("Extraction could not be completed.");
        }

        SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
        if (snapshot == null || snapshot.getRemoved() != null) {
            logger.error("Unable to find active snapshot [{}] with id {}.", snapshot, snapshotId);
            throw new InvalidParameterValueException("Unable to find active snapshot.");
        }

        if (zoneId != null && dataCenterDao.findById(zoneId) == null) {
            logger.error("Invalid zone id [{}].", zoneId);
            throw new IllegalArgumentException("Please specify a valid zone.");
        }

        _accountMgr.checkAccess(caller, null, true, snapshot);

        if (snapshot.getState() != Snapshot.State.BackedUp) {
            throw new InvalidParameterValueException("Only a BackedUp snapshot can be downloaded");
        }

        List<DataStore> imageStores = dataStoreMgr.getImageStoresByScope(new ZoneScope(zoneId));

        if (CollectionUtils.isEmpty(imageStores)) {
            logger.error("Could not find any zone storages.");
            throw new InvalidParameterValueException("Extraction could not be completed");
        }

        SnapshotDataStoreVO snapshotDataStoreReference = null;
        ImageStoreEntity chosenStore = null;

        for (DataStore store : imageStores) {
            snapshotDataStoreReference = _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, store.getId(), snapshotId);
            if (snapshotDataStoreReference == null || snapshotDataStoreReference.getState() != ObjectInDataStoreStateMachine.State.Ready) {
                logger.trace("Snapshot [{}] not in store [{}].", snapshot, store);
                continue;
            }
            chosenStore = (ImageStoreEntity) store;
            logger.debug("Snapshot [{}] found in store [{}].", snapshot, chosenStore);
            break;
        }

        if (ObjectUtils.anyNull(chosenStore, snapshotDataStoreReference)) {
            String errorMessage = String.format("Snapshot [%s] not found in any secondary storage. The snapshot may be on primary storage, where it cannot be downloaded.", snapshot.getUuid());
            logger.error(errorMessage);
            throw new InvalidParameterValueException(errorMessage);
        }

        snapshotSrv.syncVolumeSnapshotsToRegionStore(snapshot.getVolumeId(), chosenStore);

        SnapshotInfo snapshotObject = snapshotFactory.getSnapshot(snapshotId, chosenStore);

        // Revoke the previous bearer URL instead of returning an unverified, expired or stale link.
        // A failed revocation aborts the request; its DB reference remains available for retry.
        if (snapshotDataStoreReference.getExtractUrl() != null) {
            chosenStore.deleteExtractUrl(snapshotObject.getPath(), snapshotDataStoreReference.getExtractUrl(), Upload.Type.SNAPSHOT);
            snapshotDataStoreReference.setExtractUrl(null);
            snapshotDataStoreReference.setExtractUrlCreated(null);
            _snapshotStoreDao.update(snapshotDataStoreReference.getId(), snapshotDataStoreReference);
        }

        if (snapshotDataStoreReference.getKvmCheckpointPath() != null) {
            snapshotSrv.convertSnapshot(snapshotObject);
        }

        com.cloud.storage.Storage.ImageFormat format;
        Long size = snapshot.getSize();
        Long fileSize = null;
        if (snapshot.getHypervisorType() == HypervisorType.KVM) {
            com.cloud.agent.api.storage.CreateEntityDownloadURLAnswer metadata = inspectSnapshotDownload(chosenStore, snapshotObject);
            format = metadata.getFormat();
            size = metadata.getVirtualSize();
            fileSize = metadata.getFileSize();
        } else {
            // Other hypervisors retain their existing extraction contract.
            format = snapshotObject.getBaseVolume().getFormat();
        }
        String extractUrl = chosenStore.createEntityExtractUrl(snapshotObject.getPath(), format, snapshotObject);
        if (org.apache.commons.lang3.StringUtils.isBlank(extractUrl)) {
            throw new CloudRuntimeException("Secondary storage did not return a download URL");
        }
        snapshotDataStoreReference.setExtractUrl(extractUrl);
        snapshotDataStoreReference.setExtractUrlCreated(DateUtil.now());
        if (!_snapshotStoreDao.update(snapshotDataStoreReference.getId(), snapshotDataStoreReference)) {
            chosenStore.deleteExtractUrl(snapshotObject.getPath(), extractUrl, Upload.Type.SNAPSHOT);
            throw new CloudRuntimeException("Unable to persist snapshot download URL; export was revoked");
        }

        return new SnapshotExtractResult(extractUrl, format, size, fileSize);
    }

    protected com.cloud.agent.api.storage.CreateEntityDownloadURLAnswer inspectSnapshotDownload(ImageStoreEntity store, SnapshotInfo snapshot) {
        com.cloud.agent.api.storage.CreateEntityDownloadURLCommand probe = new com.cloud.agent.api.storage.CreateEntityDownloadURLCommand(
                store.getMountPoint(), snapshot.getPath(), null, null, snapshot.getTO());
        probe.setInspectOnly(true);
        EndPoint endpoint = _epSelector.select(store);
        com.cloud.agent.api.Answer answer = endpoint == null ? null : endpoint.sendMessage(probe);
        if (!(answer instanceof com.cloud.agent.api.storage.CreateEntityDownloadURLAnswer) || !answer.getResult()) {
            throw new CloudRuntimeException("Unable to inspect snapshot backup: " + (answer == null ? "secondary storage unavailable" : answer.getDetails()));
        }
        com.cloud.agent.api.storage.CreateEntityDownloadURLAnswer metadata = (com.cloud.agent.api.storage.CreateEntityDownloadURLAnswer)answer;
        if ((metadata.getFormat() != com.cloud.storage.Storage.ImageFormat.RAW && metadata.getFormat() != com.cloud.storage.Storage.ImageFormat.QCOW2)
                || metadata.getVirtualSize() == null || metadata.getVirtualSize() <= 0 || metadata.getFileSize() == null || metadata.getFileSize() <= 0
                || !metadata.getVirtualSize().equals(snapshot.getSize())) {
            throw new CloudRuntimeException("Secondary storage did not return verified snapshot image metadata; update the secondary storage agent");
        }
        return metadata;
    }

    protected SnapshotVO validateSnapshotArchive(Long snapshotId) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        if (snapshot.getRemoved() != null) {
            throw new InvalidParameterValueException("Unable to archive a removed snapshot");
        }
        return snapshot;
    }

    protected org.apache.cloudstack.api.response.SnapshotArchiveResponse archivePlan(SnapshotVO snapshot, List<SnapshotInfo> copies) {
        List<SnapshotInfo> primary = copies.stream().filter(info -> info.getDataStore().getRole() == DataStoreRole.Primary)
                .collect(java.util.stream.Collectors.toList());
        List<SnapshotInfo> secondary = copies.stream().filter(info -> info.getDataStore().getRole() == DataStoreRole.Image)
                .collect(java.util.stream.Collectors.toList());
        String reason;
        String message;
        boolean eligible = false;
        if (!forcedSnapshotPending(snapshot.getId()).isEmpty()) {
            reason = "FORCED_CLEANUP_PENDING";
            message = "Inspect or retry pending forced cleanup before archiving";
        } else if (snapshot.getState() != Snapshot.State.BackedUp && snapshot.getState() != Snapshot.State.CreatedOnPrimary) {
            reason = "SNAPSHOT_NOT_STABLE";
            message = "Archive requires a stable BackedUp or CreatedOnPrimary snapshot";
        } else if (primary.size() > 1 || secondary.size() > 1 || copies.size() != primary.size() + secondary.size()) {
            reason = "AMBIGUOUS_REFERENCES";
            message = "Multiple or unsupported copy references require inspection before archiving";
        } else if (!secondary.isEmpty() && secondary.get(0).getStatus() != ObjectInDataStoreStateMachine.State.Ready
                && secondary.get(0).getStatus() != ObjectInDataStoreStateMachine.State.Allocated) {
            reason = "SECONDARY_NOT_STABLE";
            message = "Secondary copy is not Ready or an Allocated retry destination";
        } else if (primary.isEmpty()) {
            eligible = secondary.size() == 1 && secondary.get(0).getStatus() == ObjectInDataStoreStateMachine.State.Ready;
            reason = eligible ? "ALREADY_ARCHIVED" : "NO_VALID_COPY";
            message = eligible ? "Verify the existing secondary copy and return without creating or deleting any copy"
                    : "No usable primary or Ready secondary copy exists";
        } else if (primary.get(0).getStatus() != ObjectInDataStoreStateMachine.State.Ready
                && !(primary.get(0).getStatus() == ObjectInDataStoreStateMachine.State.Destroying && secondary.size() == 1
                    && secondary.get(0).getStatus() == ObjectInDataStoreStateMachine.State.Ready)) {
            reason = "PRIMARY_NOT_STABLE";
            message = "Primary must be Ready, or Destroying with an existing Ready secondary copy";
        } else if (primary.get(0).getChild() != null
                || !allocationDetailsDao.findDetails("SNAPSHOT_ID", String.valueOf(snapshot.getId()), null).isEmpty()) {
            reason = "PRIMARY_IN_USE";
            message = "A dependent snapshot or volume still requires the primary copy";
        } else if (!secondary.isEmpty() && secondary.get(0).getStatus() == ObjectInDataStoreStateMachine.State.Ready) {
            eligible = true;
            reason = primary.get(0).getStatus() == ObjectInDataStoreStateMachine.State.Destroying ? "RETRY_PRIMARY_CLEANUP" : "REUSE_SECONDARY";
            message = "Verify the existing secondary copy before removing the primary; no backup is allocated";
        } else {
            StoragePoolVO pool = _storagePoolDao.findById(primary.get(0).getDataStore().getId());
            eligible = pool != null && (pool.isManaged() || pool.getPoolType() == StoragePoolType.RBD);
            reason = eligible ? (secondary.isEmpty() ? "BACKUP_REQUIRED" : "RETRY_BACKUP") : "UNSUPPORTED_PRIMARY";
            message = eligible ? "Copy from managed or RBD primary, verify the backup, then remove primary"
                    : "Primary-only archive is supported for managed storage or RBD; this primary is unsupported";
        }
        return new org.apache.cloudstack.api.response.SnapshotArchiveResponse(snapshot.getUuid(), snapshot.getName(), snapshot.getState().name(),
                eligible, reason, message, primary.size(), secondary.size(), snapshotDeletionScopeHash(snapshot, null,
                        _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshot.getId())));
    }

    @Override
    public org.apache.cloudstack.api.response.SnapshotArchiveResponse previewSnapshotArchive(Long snapshotId) {
        SnapshotVO snapshot = validateSnapshotArchive(snapshotId);
        return archivePlan(snapshot, snapshotFactory.getSnapshots(snapshotId, null));
    }

    @Override
    public Snapshot archiveSnapshot(Long snapshotId) {
        return archiveSnapshot(snapshotId, null);
    }

    @Override
    @DB
    public Snapshot archiveSnapshot(Long snapshotId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        try (var ft = ftctlLifecyclePolicy.enterVolumeOperation(snapshot.getVolumeId(), null, "archive a snapshot of")) {
            return archiveSnapshotWithFtGuard(snapshotId, expectedScopeHash);
        }
    }

    private Snapshot archiveSnapshotWithFtGuard(Long snapshotId, String expectedScopeHash) {
        validateSnapshotArchive(snapshotId);
        // Share the deletion lock: archiving must never race deletion of the verified backup.
        GlobalLock lock = GlobalLock.getInternLock("snapshot-delete-" + snapshotId);
        try {
            if (!lock.lock(30)) {
                throw new CloudRuntimeException("Snapshot archive or deletion is already running; inspect the existing job");
            }
            try {
                return archiveSnapshotWithLock(snapshotId, expectedScopeHash);
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    protected Snapshot archiveSnapshotWithLock(Long snapshotId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotArchive(snapshotId);
        List<SnapshotInfo> copies = snapshotFactory.getSnapshots(snapshotId, null);
        org.apache.cloudstack.api.response.SnapshotArchiveResponse plan = archivePlan(snapshot, copies);
        if (expectedScopeHash != null && !expectedScopeHash.equals(snapshotDeletionScopeHash(snapshot, null,
                _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshotId)))) {
            throw new InvalidParameterValueException("Snapshot archive scope changed; run the diagnosis again");
        }
        if (!plan.isEligible()) {
            throw new InvalidParameterValueException(plan.getReason() + ": " + plan.getMessage());
        }
        validateNoBackupActivityOrHistoryForVolumeSnapshot(snapshot.getVolumeId(), "archive");
        SnapshotInfo primary = copies.stream().filter(info -> info.getDataStore().getRole() == DataStoreRole.Primary).findFirst().orElse(null);
        SnapshotInfo secondary = copies.stream().filter(info -> info.getDataStore().getRole() == DataStoreRole.Image
                && info.getStatus() == ObjectInDataStoreStateMachine.State.Ready).findFirst().orElse(null);
        boolean attemptedChange = false;
        try {
            if (secondary == null) {
                attemptedChange = true;
                try {
                    snapshotSrv.backupSnapshotForArchive(primary);
                } catch (Exception error) {
                    throw new CloudRuntimeException("ARCHIVE_BACKUP_FAILED: primary retained; inspect the incomplete backup and retry archive", error);
                }
                List<SnapshotInfo> backups = snapshotFactory.getSnapshots(snapshotId, null).stream()
                        .filter(info -> info.getDataStore().getRole() == DataStoreRole.Image).collect(java.util.stream.Collectors.toList());
                if (backups.size() != 1 || backups.get(0).getStatus() != ObjectInDataStoreStateMachine.State.Ready) {
                    throw new CloudRuntimeException("ARCHIVE_BACKUP_INCOMPLETE: primary preserved; inspect the backup and retry");
                }
                secondary = backups.get(0);
            }
            if (!snapshotSrv.verifySnapshotBackup(secondary)) {
                throw new CloudRuntimeException("SECONDARY_VERIFICATION_FAILED: primary preserved; exact Ready backup file could not be verified");
            }
            if (primary != null) {
                attemptedChange = true;
                boolean removed;
                try {
                    removed = snapshotSrv.deleteSnapshot(primary);
                } catch (Exception error) {
                    throw new CloudRuntimeException("ARCHIVE_PRIMARY_CLEANUP_FAILED: verified secondary retained; retry archive to finish primary cleanup", error);
                }
                if (!removed || snapshotFactory.getSnapshots(snapshotId, null).stream()
                        .anyMatch(info -> info.getDataStore().getRole() == DataStoreRole.Primary)) {
                    throw new CloudRuntimeException("ARCHIVE_PRIMARY_CLEANUP_FAILED: verified secondary retained; retry archive to finish primary cleanup");
                }
            }
            SnapshotVO archived = _snapshotDao.findById(snapshotId);
            if (archived.getLocationType() != Snapshot.LocationType.SECONDARY) {
                archived.setLocationType(Snapshot.LocationType.SECONDARY);
                _snapshotDao.update(snapshotId, archived);
            }
            return archived;
        } finally {
            if (attemptedChange) {
                recalculateSnapshotOwnerResourceCount(snapshot);
            }
        }
    }

    @Override
    @DB
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_CREATE, eventDescription = "creating snapshot from VM snapshot", async = true)
    public Snapshot backupSnapshotFromVmSnapshot(Long snapshotId, Long vmId, Long volumeId, Long vmSnapshotId) {
        try (var ft = ftctlLifecyclePolicy.enterVolumeOperation(volumeId, vmId, "convert a VM snapshot of")) {
            return createVolumeSnapshotFromVmSnapshot(snapshotId, vmId, volumeId, vmSnapshotId);
        }
    }

    private Snapshot createVolumeSnapshotFromVmSnapshot(Long snapshotId, Long vmId, Long volumeId, Long vmSnapshotId) {
        VMInstanceVO vm = _vmDao.findById(vmId);
        if (vm == null) {
            throw new InvalidParameterValueException("Creating snapshot failed due to vm:" + vmId + " doesn't exist");
        }
        if (!HypervisorType.KVM.equals(vm.getHypervisorType())) {
            throw new InvalidParameterValueException("Unsupported hypervisor type " + vm.getHypervisorType() + ". This supports KVM only");
        }

        if (Boolean.FALSE.equals(SnapshotInfo.BackupSnapshotAfterTakingSnapshot.value())) {
            throw new InvalidParameterValueException("Backing up of snapshot has been disabled. The setting to always back up primary storage snapshots to secondary storage is Disable.");
        }

        VMSnapshotVO vmSnapshot = _vmSnapshotDao.findById(vmSnapshotId);
        if (vmSnapshot == null) {
            throw new InvalidParameterValueException("Creating snapshot failed due to vmSnapshot:" + vmSnapshotId + " doesn't exist");
        }
        // check vmsnapshot permissions
        Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, vmSnapshot);
        DrVolumeOperationGuard.check(volumeId, vmId, Operation.VM_SNAPSHOT_EXPORT);

        SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
        if (snapshot == null) {
            throw new InvalidParameterValueException("Creating snapshot failed due to snapshot:" + snapshotId + " doesn't exist");
        }

        VolumeInfo volume = volFactory.getVolume(volumeId);
        if (volume == null) {
            throw new InvalidParameterValueException("Creating snapshot failed due to volume:" + volumeId + " doesn't exist");
        }

        if (volume.getState() != Volume.State.Ready) {
            throw new InvalidParameterValueException("Volume: " + volume + " is not in " + Volume.State.Ready + " state but " + volume.getState() + ". Cannot take snapshot.");
        }

        DataStore store = volume.getDataStore();
        SnapshotDataStoreVO parentSnapshotDataStoreVO = _snapshotStoreDao.findParent(store.getRole(), store.getId(), volumeId);
        if (parentSnapshotDataStoreVO != null) {
            //Double check the snapshot is removed or not
            SnapshotVO parentSnap = _snapshotDao.findById(parentSnapshotDataStoreVO.getSnapshotId());
            if (parentSnap != null && parentSnapshotDataStoreVO.getInstallPath() != null && parentSnapshotDataStoreVO.getInstallPath().equals(vmSnapshot.getName())) {
                throw new InvalidParameterValueException("Creating Snapshot failed due to Snapshot : " + parentSnap.getUuid() + " is created from the same Instance Snapshot");
            }
        }
        SnapshotInfo snapshotInfo = this.snapshotFactory.getSnapshot(snapshotId, store);
        snapshotInfo = (SnapshotInfo)store.create(snapshotInfo);
        SnapshotDataStoreVO snapshotOnPrimaryStore = this._snapshotStoreDao.findByStoreSnapshot(store.getRole(), store.getId(), snapshot.getId());

        StoragePoolVO storagePool = _storagePoolDao.findById(store.getId());
        updateSnapshotInfo(volumeId, vmSnapshotId, vmSnapshot, snapshot, snapshotOnPrimaryStore, storagePool);

        snapshot.setState(Snapshot.State.CreatedOnPrimary);
        _snapshotDao.update(snapshot.getId(), snapshot);
        snapshotInfo = this.snapshotFactory.getSnapshot(snapshotId, store);

        long snapshotOwnerId = vm.getAccountId();

        try {
            SnapshotStrategy snapshotStrategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, SnapshotOperation.BACKUP);
            if (snapshotStrategy == null) {
                throw new CloudRuntimeException(String.format("Unable to find Snapshot strategy to handle Snapshot [%s]", snapshot));
            }
            snapshotInfo = snapshotStrategy.backupSnapshot(snapshotInfo);
        } catch (Exception e) {
            logger.debug("Failed to backup Snapshot from Instance Snapshot", e);
            _resourceLimitMgr.decrementResourceCount(snapshotOwnerId, ResourceType.snapshot);
            _resourceLimitMgr.decrementResourceCount(snapshotOwnerId, ResourceType.secondary_storage, new Long(volume.getSize()));
            throw new CloudRuntimeException("Failed to backup Snapshot from Instance Snapshot", e);
        } finally {
            if (snapshotOnPrimaryStore != null) {
                _snapshotStoreDao.remove(snapshotOnPrimaryStore.getId());
            }
        }
        return snapshotInfo;
    }

    private void updateSnapshotInfo(Long volumeId, Long vmSnapshotId, VMSnapshotVO vmSnapshot, SnapshotVO snapshot,
            SnapshotDataStoreVO snapshotOnPrimaryStore, StoragePoolVO storagePool) {
        if (isFileBasedKvmPrimaryPool(storagePool.getPoolType()) && vmSnapshot.getType() == VMSnapshot.Type.Disk) {
            List<VMSnapshotDetailsVO> vmSnapshotDetails = getVmSnapshotVolumeDetails(vmSnapshotId);
            for (VMSnapshotDetailsVO vmSnapshotDetailsVO : vmSnapshotDetails) {
                SnapshotInfo sInfo = snapshotDataFactory.getSnapshot(Long.parseLong(vmSnapshotDetailsVO.getValue()), storagePool.getId(), DataStoreRole.Primary);
                if (sInfo.getVolumeId() == volumeId) {
                    snapshotOnPrimaryStore.setState(ObjectInDataStoreStateMachine.State.Ready);
                    snapshotOnPrimaryStore.setInstallPath(sInfo.getPath());
                    _snapshotStoreDao.update(snapshotOnPrimaryStore.getId(), snapshotOnPrimaryStore);
                    snapshot.setTypeDescription(Type.FROM_GROUP.name());
                    snapshot.setSnapshotType((short)Type.FROM_GROUP.ordinal());
                }
            }
        } else {
            snapshotOnPrimaryStore.setState(ObjectInDataStoreStateMachine.State.Ready);
            snapshotOnPrimaryStore.setInstallPath(vmSnapshot.getName());
            _snapshotStoreDao.update(snapshotOnPrimaryStore.getId(), snapshotOnPrimaryStore);
        }
    }

    private boolean isFileBasedKvmPrimaryPool(StoragePoolType poolType) {
        return poolType == StoragePoolType.NetworkFilesystem
                || poolType == StoragePoolType.Filesystem
                || poolType == StoragePoolType.SharedMountPoint;
    }

    private List<VMSnapshotDetailsVO> getVmSnapshotVolumeDetails(Long vmSnapshotId) {
        List<VMSnapshotDetailsVO> details = new ArrayList<>();
        Set<String> uniqueSnapshotIds = new LinkedHashSet<>();
        for (String detailName : List.of(KVM_STORAGE_SNAPSHOT_DETAIL, KVM_FILE_BASED_STORAGE_SNAPSHOT_DETAIL)) {
            List<VMSnapshotDetailsVO> found = vmSnapshotDetailsDao.findDetails(vmSnapshotId, detailName);
            if (CollectionUtils.isEmpty(found)) {
                continue;
            }
            for (VMSnapshotDetailsVO detail : found) {
                if (detail == null || !uniqueSnapshotIds.add(detail.getValue())) {
                    continue;
                }
                details.add(detail);
            }
        }
        return details;
    }

    @Override
    public SnapshotVO getParentSnapshot(VolumeInfo volume) {
        long preId = _snapshotDao.getLastSnapshot(volume.getId(), DataStoreRole.Primary);

        SnapshotVO preSnapshotVO = null;
        if (preId != 0 && !(volume.getLastPoolId() != null && !volume.getLastPoolId().equals(volume.getPoolId()))) {
            preSnapshotVO = _snapshotDao.findByIdIncludingRemoved(preId);
        }

        return preSnapshotVO;
    }

    private Long getSnapshotUserId() {
        Long userId = CallContext.current().getCallingUserId();
        if (userId == null) {
            return User.UID_SYSTEM;
        }
        return userId;
    }

    private void postCreateSnapshot(Long volumeId, Long snapshotId, Long policyId, Long clusterId) {
        Long userId = getSnapshotUserId();
        SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
        if (policyId != Snapshot.MANUAL_POLICY_ID) {
            SnapshotScheduleVO snapshotSchedule = _snapshotScheduleDao.getCurrentSchedule(volumeId, policyId, true);
            if (snapshotSchedule != null) {
                snapshotSchedule.setSnapshotId(snapshotId);
                _snapshotScheduleDao.update(snapshotSchedule.getId(), snapshotSchedule);
            }
        }

        if (snapshot == null) {
            return;
        }

        if (snapshot.isRecursive()) {
            postCreateRecurringSnapshotForPolicy(userId, volumeId, snapshotId, policyId);
        }

        if (HypervisorType.KVM.equals(snapshot.getHypervisorType())) {
            if (kvmIncrementalSnapshot.valueIn(clusterId)){
                endCurrentChainIfNeeded(snapshotId, snapshot.getDataCenterId());
            } else {
                endLastChainIfNeeded(clusterId, volumeId);
            }
        }
    }

    /**
     * Will mark this snapshot as the end of the chain if it has reached the value of snapshot.delta.max.
     * */
    private void endCurrentChainIfNeeded(Long snapshotId, Long zoneId) {
        SnapshotDataStoreVO snapshotDataStoreVo = _snapshotStoreDao.findOneBySnapshotId(snapshotId, zoneId);
        int chainSize = 1;
        while (snapshotDataStoreVo.getParentSnapshotId() > 0) {
            snapshotDataStoreVo = _snapshotStoreDao.findOneBySnapshotId(snapshotDataStoreVo.getParentSnapshotId(), zoneId);
            chainSize++;
        }
        if (chainSize >= snapshotDeltaMax.value()) {
            List<SnapshotDataStoreVO> currentSnapStoreRefs = _snapshotStoreDao.listBySnapshotId(snapshotId);
            for (SnapshotDataStoreVO currentSnapStoreRef : currentSnapStoreRefs) {
                currentSnapStoreRef.setEndOfChain(true);
                _snapshotStoreDao.update(currentSnapStoreRef.getId(), currentSnapStoreRef);
            }
        }
    }

    /**
     * This method ends the last snapshot chain if the current snapshot being taken is not incremental anymore.
     * This is needed when a user has a chain of snapshots with kvm.incremental.snapshot = true, then sets the configuration as false and takes a new snapshot.
     * Ending the last snapshot chain prevents future inconsistencies if the user sets kvm.incremental.snapshot = true again.
     * <br></br>
     * <b>This method should only be called when kvm.incremental.snapshot = false and for volumes in KVM</b>
     * */
    protected void endLastChainIfNeeded(long clusterId, long volumeId) {
        if (kvmIncrementalSnapshot.valueIn(clusterId)) {
            return;
        }

        List<SnapshotDataStoreVO> volumeSnapshots = _snapshotStoreDao.listReadyByVolumeId(volumeId);
        volumeSnapshots.sort(Comparator.comparing(SnapshotDataStoreVO::getCreated));
        Collections.reverse(volumeSnapshots);

        SnapshotDataStoreVO snapshotDataStoreVO;
        for (int i = 1; i < volumeSnapshots.size(); i++) {
            snapshotDataStoreVO = volumeSnapshots.get(i);
            if (snapshotDataStoreVO.getKvmCheckpointPath() != null) {
                if (!snapshotDataStoreVO.isEndOfChain()) {
                    logger.debug("Found snapshot reference [{}] that used to belong to a now dead snapshot chain. Will mark it as end of chain.", snapshotDataStoreVO);
                    snapshotDataStoreVO.setEndOfChain(true);
                    _snapshotStoreDao.update(snapshotDataStoreVO.getId(), snapshotDataStoreVO);
                }
                return;
            }
        }
    }

    private void postCreateRecurringSnapshotForPolicy(long userId, long volumeId, long snapshotId, long policyId) {
        // Use count query
        SnapshotVO spstVO = _snapshotDao.findById(snapshotId);
        Type type = spstVO.getRecurringType();
        int maxSnaps = type.getMax();

        List<SnapshotVO> snaps = listSnapsforVolumeTypeNotDestroyed(volumeId, type);
        SnapshotPolicyVO policy = _snapshotPolicyDao.findById(policyId);
        if (policy != null && policy.getMaxSnaps() < maxSnaps) {
            maxSnaps = policy.getMaxSnaps();
        }
        while (snaps.size() > maxSnaps && snaps.size() > 1) {
            SnapshotVO oldestSnapshot = snaps.get(0);
            long oldSnapId = oldestSnapshot.getId();
            if (policy != null) {
                logger.debug("Max snaps: {} exceeded for snapshot policy {}. Deleting oldest snapshot: {}", policy.getMaxSnaps(), policy, oldestSnapshot);
            }
            if (deleteSnapshot(oldSnapId, null)) {
                //log Snapshot delete event
                ActionEventUtils.onCompletedActionEvent(User.UID_SYSTEM, oldestSnapshot.getAccountId(), EventVO.LEVEL_INFO, EventTypes.EVENT_SNAPSHOT_DELETE,
                        String.format("Successfully deleted oldest snapshot: %s", oldestSnapshot), oldSnapId, ApiCommandResourceType.Snapshot.toString(), 0);
            }
            snaps.remove(oldestSnapshot);
        }
    }

    protected Pair<List<SnapshotDataStoreVO>, List<Long>> getStoreRefsAndZonesForSnapshotDelete(long snapshotId, Long zoneId) {
        List<SnapshotDataStoreVO> snapshotStoreRefs = new ArrayList<>();
        List<SnapshotDataStoreVO> allSnapshotStoreRefs = _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshotId);
        List<Long> zoneIds = new ArrayList<>();
        if (zoneId != null) {
            DataCenterVO zone = dataCenterDao.findById(zoneId);
            if (zone == null) {
                throw new InvalidParameterValueException("Unable to find a zone with the specified id");
            }
            for (SnapshotDataStoreVO snapshotStore : allSnapshotStoreRefs) {
                Long entryZoneId = dataStoreMgr.getStoreZoneId(snapshotStore.getDataStoreId(), snapshotStore.getRole());
                if (zoneId.equals(entryZoneId)) {
                    snapshotStoreRefs.add(snapshotStore);
                }
            }
            zoneIds.add(zoneId);
        } else {
            snapshotStoreRefs = allSnapshotStoreRefs;
            for (SnapshotDataStoreVO snapshotStore : snapshotStoreRefs) {
                Long entryZoneId = dataStoreMgr.getStoreZoneId(snapshotStore.getDataStoreId(), snapshotStore.getRole());
                if (!zoneIds.contains(entryZoneId)) {
                    zoneIds.add(entryZoneId);
                }
            }
        }
        return new Pair<>(snapshotStoreRefs, zoneIds);
    }

    protected SnapshotVO validateSnapshotDeletion(long snapshotId) {
        SnapshotVO snapshot = _snapshotDao.findById(snapshotId);
        if (snapshot == null) {
            throw new InvalidParameterValueException("Unable to find snapshot " + snapshotId);
        }
        _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, snapshot);
        if (Type.GROUP.name().equals(snapshot.getTypeDescription())) {
            throw new InvalidParameterValueException("Group snapshots cannot be deleted separately");
        }
        return snapshot;
    }

    protected String snapshotDeletionScopeHash(SnapshotVO snapshot, Long zoneId, List<SnapshotDataStoreVO> refs) {
        StringBuilder revision = new StringBuilder(snapshot.getUuid()).append(':').append(snapshot.getState()).append(':').append(zoneId);
        refs.stream().sorted(java.util.Comparator.comparingLong(SnapshotDataStoreVO::getId)).forEach(ref ->
                revision.append('|').append(ref.getId()).append(':').append(ref.getDataStoreId()).append(':')
                        .append(ref.getRole()).append(':').append(ref.getState()).append(':').append(ref.getInstallPath()));
        return org.apache.commons.codec.digest.DigestUtils.sha256Hex(revision.toString());
    }

    @Override
    public org.apache.cloudstack.api.response.SnapshotDeletionResponse previewSnapshotDeletion(long snapshotId, Long zoneId) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        List<SnapshotDataStoreVO> refs = getStoreRefsAndZonesForSnapshotDelete(snapshotId, zoneId).first();
        org.apache.cloudstack.api.response.SnapshotDeletionResponse response = new org.apache.cloudstack.api.response.SnapshotDeletionResponse(
                snapshot.getUuid(), snapshot.getName(), snapshot.getState().name(), zoneId == null ? null : dataCenterDao.findById(zoneId).getUuid());
        response.setScopeHash(snapshotDeletionScopeHash(snapshot, zoneId, refs));
        for (SnapshotDataStoreVO ref : refs) {
            org.apache.cloudstack.engine.subsystem.api.storage.DataStore store = dataStoreMgr.getDataStore(ref.getDataStoreId(), ref.getRole());
            if (store == null) {
                throw new InvalidParameterValueException("Unable to resolve store for snapshot reference " + ref.getId());
            }
            Long storeZone = dataStoreMgr.getStoreZoneId(ref.getDataStoreId(), ref.getRole());
            response.addReference(ref.getId(), store.getUuid(), store.getName(), ref.getRole().name(), ref.getState().name(),
                    storeZone == null ? null : dataCenterDao.findById(storeZone).getUuid());
        }
        return response;
    }

    private static final String FORCE_DELETE_PENDING = "snapshot.force-delete.pending.";
    private static final String FORCE_DELETE_UNMAPPED = "snapshot.force-delete.unmapped";

    protected void validateForcedSnapshotDeletion(SnapshotVO snapshot) {
        if (!_accountMgr.isRootAdmin(CallContext.current().getCallingAccount().getId())) {
            throw new com.cloud.exception.PermissionDeniedException("Forced snapshot cleanup requires a root administrator");
        }
        if (List.of(Snapshot.State.Creating, Snapshot.State.BackingUp, Snapshot.State.Copying).contains(snapshot.getState())) {
            throw new InvalidParameterValueException("Cannot force cleanup while a snapshot operation is active");
        }
        if (!allocationDetailsDao.findDetails("SNAPSHOT_ID", String.valueOf(snapshot.getId()), null).isEmpty()) {
            throw new InvalidParameterValueException("Cannot force cleanup of a snapshot required by a volume");
        }
        com.cloud.utils.db.SearchCriteria<SnapshotDataStoreVO> children = _snapshotStoreDao.createSearchCriteria();
        children.addAnd("parentSnapshotId", com.cloud.utils.db.SearchCriteria.Op.EQ, snapshot.getId());
        children.addAnd("state", com.cloud.utils.db.SearchCriteria.Op.NIN, ObjectInDataStoreStateMachine.State.Destroyed,
                ObjectInDataStoreStateMachine.State.Destroying, ObjectInDataStoreStateMachine.State.Failed);
        if (!_snapshotStoreDao.search(children, null).isEmpty()) {
            throw new InvalidParameterValueException("Cannot force cleanup of a snapshot with dependent child copies");
        }
    }

    protected java.util.Map<String, String> forcedSnapshotPending(long snapshotId) {
        java.util.Map<String, String> all = snapshotDetailsDao.listDetailsKeyPairs(snapshotId);
        java.util.Map<String, String> pending = new java.util.TreeMap<>();
        if (all != null) {
            all.forEach((key, value) -> { if (key.startsWith(FORCE_DELETE_PENDING)) { pending.put(key, value); } });
        }
        return pending;
    }

    protected List<SnapshotDataStoreVO> forcedSnapshotScope(long snapshotId, Long zoneId) {
        if (zoneId != null && dataCenterDao.findById(zoneId) == null) {
            throw new InvalidParameterValueException("Unable to find the specified zone");
        }
        java.util.Map<String, String> pending = forcedSnapshotPending(snapshotId);
        List<SnapshotDataStoreVO> refs = new ArrayList<>();
        for (SnapshotDataStoreVO ref : _snapshotStoreDao.listBySnapshotId(snapshotId)) {
            // Explicit administrator diagnosis must also inspect historic terminal references.
            // Older agents could report success for a misresolved absolute path while
            // leaving its file behind, without creating a pending-cleanup marker.
            if (ref.getState() == ObjectInDataStoreStateMachine.State.Destroyed
                    && (ref.getInstallPath() == null || ref.getInstallPath().isBlank())
                    && !pending.containsKey(FORCE_DELETE_PENDING + ref.getId())) {
                continue;
            }
            if (zoneId != null) {
                Long storeZone = null;
                try { storeZone = dataStoreMgr.getStoreZoneId(ref.getDataStoreId(), ref.getRole()); } catch (Exception ignored) { }
                if (storeZone == null) {
                    throw new InvalidParameterValueException("UNKNOWN_REFERENCE_ZONE: diagnose all zones before forcing metadata cleanup");
                }
                if (!zoneId.equals(storeZone)) { continue; }
            }
            refs.add(ref);
        }
        return refs;
    }

    protected java.util.Map<Long, com.google.gson.JsonObject> orphanedForcedSnapshotTargets(SnapshotVO snapshot, Long zoneId) {
        java.util.Set<Long> known = _snapshotStoreDao.listBySnapshotId(snapshot.getId()).stream()
                .map(SnapshotDataStoreVO::getId).collect(java.util.stream.Collectors.toSet());
        java.util.Map<Long, com.google.gson.JsonObject> targets = new java.util.TreeMap<>();
        for (java.util.Map.Entry<String, String> entry : forcedSnapshotPending(snapshot.getId()).entrySet()) {
            if (entry.getKey().equals(FORCE_DELETE_UNMAPPED)) { continue; }
            try {
                long id = Long.parseLong(entry.getKey().substring(FORCE_DELETE_PENDING.length()));
                if (known.contains(id)) { continue; }
                com.google.gson.JsonObject target = new com.google.gson.Gson().fromJson(entry.getValue(), com.google.gson.JsonObject.class);
                if (target.get("referenceid").getAsLong() != id || !snapshot.getUuid().equals(target.get("snapshotuuid").getAsString())
                        || snapshot.getVolumeId() != target.get("volumeid").getAsLong()) { continue; }
                DataStoreRole role = DataStoreRole.valueOf(target.get("role").getAsString());
                if (zoneId != null) {
                    Long storeZone = dataStoreMgr.getStoreZoneId(target.get("storeid").getAsLong(), role);
                    if (storeZone == null) { throw new InvalidParameterValueException("UNKNOWN_REFERENCE_ZONE: diagnose all zones before forcing metadata cleanup"); }
                    if (!zoneId.equals(storeZone)) { continue; }
                }
                targets.put(id, target);
            } catch (InvalidParameterValueException unresolvedZone) { throw unresolvedZone;
            } catch (Exception incompleteAudit) { logger.warn("Cannot resolve forced snapshot cleanup audit {}", entry.getKey()); }
        }
        return targets;
    }

    protected DataStore forcedSnapshotNfsStore(long storeId, DataStoreRole role, String path) {
        if (role != DataStoreRole.Image || path == null || path.isBlank() || path.endsWith("/") || path.split("/").length < 4) { return null; }
        try {
            DataStore store = dataStoreMgr.getDataStore(storeId, role);
            return store != null && store.getTO() instanceof com.cloud.agent.api.to.NfsTO ? store : null;
        } catch (Exception unavailable) { return null; }
    }

    protected boolean deleteForcedSnapshotNfsTarget(long snapshotId, DataStore store, String path, String checkpoint) {
        if (store == null) { return false; }
        org.apache.cloudstack.storage.to.SnapshotObjectTO target = new org.apache.cloudstack.storage.to.SnapshotObjectTO();
        target.setId(snapshotId); target.setDataStore(store.getTO()); target.setPath(path); target.setCheckpointPath(checkpoint);
        org.apache.cloudstack.storage.command.DeleteCommand command = new org.apache.cloudstack.storage.command.DeleteCommand(target);
        EndPoint endpoint = _epSelector.select(store);
        Answer answer = endpoint == null ? null : endpoint.sendMessage(command);
        return answer != null && answer.getResult();
    }

    protected String forcedSnapshotScopeHash(SnapshotVO snapshot, Long zoneId, List<SnapshotDataStoreVO> refs) {
        java.util.Map<Long, String> stores = new java.util.TreeMap<>();
        for (SnapshotDataStoreVO ref : refs) {
            stores.put(ref.getId(), forcedSnapshotStoreIdentity(ref.getDataStoreId(), ref.getRole()));
        }
        orphanedForcedSnapshotTargets(snapshot, zoneId).forEach((id, target) -> stores.put(id,
                forcedSnapshotStoreIdentity(target.get("storeid").getAsLong(), DataStoreRole.valueOf(target.get("role").getAsString()))));
        return org.apache.commons.codec.digest.DigestUtils.sha256Hex("force:" + snapshotDeletionScopeHash(snapshot, zoneId, refs)
                + ":" + forcedSnapshotPending(snapshot.getId()).toString() + ":" + stores.toString());
    }

    protected String forcedSnapshotStoreIdentity(long id, DataStoreRole role) {
        try {
            DataStore store = dataStoreMgr.getDataStore(id, role);
            return store == null ? "Unresolved" : store.getUuid() + ":" + store.getTO().getUrl();
        } catch (Exception unavailable) { return "Unresolved"; }
    }

    protected SnapshotInfo forcedSnapshotInfo(long snapshotId, SnapshotDataStoreVO ref) {
        if (ref.getInstallPath() == null || ref.getInstallPath().isBlank()) { return null; }
        // An Allocated Image reference can point at the shared volume directory.
        // Never send that directory to a physical snapshot-delete operation.
        if (ref.getRole() == DataStoreRole.Image && (ref.getInstallPath().endsWith("/") || ref.getInstallPath().split("/").length < 4)) { return null; }
        try { return snapshotFactory.getSnapshotForStoreRef(snapshotId, ref.getId()); } catch (Exception unavailable) { return null; }
    }

    protected java.util.Map<Long, SnapshotInfo> forcedSnapshotTargets(long snapshotId, List<SnapshotDataStoreVO> refs) {
        java.util.Map<Long, SnapshotInfo> targets = new java.util.HashMap<>();
        for (SnapshotDataStoreVO ref : refs) {
            SnapshotInfo info = forcedSnapshotInfo(snapshotId, ref);
            if (info != null) {
                try {
                    if (info.getChild() != null) {
                        throw new InvalidParameterValueException("Cannot force cleanup of a snapshot with a dependent child copy");
                    }
                } catch (InvalidParameterValueException dependency) { throw dependency;
                } catch (Exception missingMetadata) { info = null; }
            }
            targets.put(ref.getId(), info);
        }
        return targets;
    }

    @Override
    public org.apache.cloudstack.api.response.SnapshotDeletionResponse previewSnapshotDeletion(long snapshotId, Long zoneId, boolean force) {
        if (!force) { return previewSnapshotDeletion(snapshotId, zoneId); }
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        validateForcedSnapshotDeletion(snapshot);
        DrVolumeOperationGuard.check(snapshot.getVolumeId(), null, Operation.SNAPSHOT_FORCE_DELETE);
        List<SnapshotDataStoreVO> refs = forcedSnapshotScope(snapshotId, zoneId);
        java.util.Map<Long, SnapshotInfo> targets = forcedSnapshotTargets(snapshotId, refs);
        org.apache.cloudstack.api.response.SnapshotDeletionResponse response = new org.apache.cloudstack.api.response.SnapshotDeletionResponse(
                snapshot.getUuid(), snapshot.getName(), snapshot.getState().name(), zoneId == null ? null : dataCenterDao.findById(zoneId).getUuid());
        response.setScopeHash(forcedSnapshotScopeHash(snapshot, zoneId, refs));
        response.setForce(true, forcedSnapshotPending(snapshotId).size());
        for (SnapshotDataStoreVO ref : refs) {
            SnapshotInfo info = targets.get(ref.getId());
            DataStore store = info == null ? forcedSnapshotNfsStore(ref.getDataStoreId(), ref.getRole(), ref.getInstallPath()) : info.getDataStore();
            boolean identifiable = info != null || store != null;
            response.addReference(ref.getId(), store == null ? null : store.getUuid(), store == null ? "Unresolved store" : store.getName(),
                    ref.getRole() == null ? "Unknown" : ref.getRole().name(), ref.getState() == null ? "Unknown" : ref.getState().name(), null);
            response.addCleanupResult(ref.getId(), ref.getRole() == null ? "Unknown" : ref.getRole().name(),
                    !identifiable ? "DB_ONLY" : "PHYSICAL_THEN_DB", !identifiable ? "MISSING_TARGET_METADATA" : "ATTEMPT_PHYSICAL_CLEANUP");
        }
        java.util.Map<Long, com.google.gson.JsonObject> orphaned = orphanedForcedSnapshotTargets(snapshot, zoneId);
        for (java.util.Map.Entry<Long, com.google.gson.JsonObject> entry : orphaned.entrySet()) {
            com.google.gson.JsonObject target = entry.getValue();
            DataStoreRole role = DataStoreRole.valueOf(target.get("role").getAsString());
            DataStore store = forcedSnapshotNfsStore(target.get("storeid").getAsLong(), role,
                    target.has("path") && !target.get("path").isJsonNull() ? target.get("path").getAsString() : null);
            response.addReference(entry.getKey(), store == null ? null : store.getUuid(), store == null ? "Unresolved store" : store.getName(), role.name(), "Missing", null);
            response.addCleanupResult(entry.getKey(), role.name(), store == null ? "DB_ONLY" : "PHYSICAL_THEN_DB",
                    store == null ? "MISSING_TARGET_METADATA" : "RETRY_RETAINED_PHYSICAL_TARGET");
        }
        if (refs.isEmpty() && orphaned.isEmpty() && (snapshot.getState() != Snapshot.State.Destroyed || snapshotDetailsDao.findDetail(snapshotId, FORCE_DELETE_UNMAPPED) != null)) {
            response.addCleanupResult(0, "Unknown", "DB_ONLY", "NO_IDENTIFIABLE_STORE_REFERENCE");
        }
        return response;
    }

    protected void retainForcedSnapshotTarget(SnapshotVO snapshot, SnapshotDataStoreVO ref, String reason) {
        java.util.Map<String, Object> target = new java.util.LinkedHashMap<>();
        target.put("referenceid", ref.getId()); target.put("snapshotuuid", snapshot.getUuid());
        target.put("storeid", ref.getDataStoreId()); target.put("role", ref.getRole());
        target.put("path", ref.getInstallPath()); target.put("volumeid", ref.getVolumeId()); target.put("reason", reason);
        target.put("checkpoint", ref.getKvmCheckpointPath());
        snapshotDetailsDao.addDetail(snapshot.getId(), FORCE_DELETE_PENDING + ref.getId(), new com.google.gson.Gson().toJson(target), false);
    }

    @Override
    @DB
    public org.apache.cloudstack.api.response.SnapshotDeletionResponse forceDeleteSnapshot(long snapshotId, Long zoneId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        try (var ft = ftctlLifecyclePolicy.enterVolumeOperation(snapshot.getVolumeId(), null, "force-delete a snapshot of")) {
            return forceDeleteSnapshotWithFtGuard(snapshotId, zoneId, expectedScopeHash);
        }
    }

    private org.apache.cloudstack.api.response.SnapshotDeletionResponse forceDeleteSnapshotWithFtGuard(long snapshotId, Long zoneId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        validateForcedSnapshotDeletion(snapshot);
        DrVolumeOperationGuard.check(snapshot.getVolumeId(), null, Operation.SNAPSHOT_FORCE_DELETE);
        if (expectedScopeHash == null || expectedScopeHash.isBlank()) {
            throw new InvalidParameterValueException("Forced cleanup requires a fresh force=true dryrun scopehash");
        }
        GlobalLock lock = GlobalLock.getInternLock("snapshot-delete-" + snapshotId);
        try {
            if (!lock.lock(30)) { throw new CloudRuntimeException("Snapshot operation is already running"); }
            try { return forceDeleteSnapshotWithLock(snapshotId, zoneId, expectedScopeHash); }
            finally { lock.unlock(); }
        } finally { lock.releaseRef(); }
    }

    protected org.apache.cloudstack.api.response.SnapshotDeletionResponse forceDeleteSnapshotWithLock(long snapshotId, Long zoneId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        try (var guard = DrVolumeOperationGuard.enter(snapshot.getVolumeId(), null, Operation.SNAPSHOT_FORCE_DELETE)) {
            return forceDeleteSnapshotUnderDrGuard(snapshotId, zoneId, expectedScopeHash, snapshot);
        }
    }

    private org.apache.cloudstack.api.response.SnapshotDeletionResponse forceDeleteSnapshotUnderDrGuard(
            long snapshotId, Long zoneId, String expectedScopeHash, SnapshotVO snapshot) {
        validateForcedSnapshotDeletion(snapshot);
        List<SnapshotDataStoreVO> refs = forcedSnapshotScope(snapshotId, zoneId);
        if (!java.util.Objects.equals(expectedScopeHash, forcedSnapshotScopeHash(snapshot, zoneId, refs))) {
            throw new InvalidParameterValueException("Forced deletion scope changed; run force=true diagnosis again");
        }
        validateNoBackupActivityOrHistoryForVolumeSnapshot(snapshot.getVolumeId(), "force delete");
        java.util.Map<Long, SnapshotInfo> targets = forcedSnapshotTargets(snapshotId, refs);
        java.util.Map<Long, com.google.gson.JsonObject> orphaned = orphanedForcedSnapshotTargets(snapshot, zoneId);
        Snapshot.State original = snapshot.getState();
        boolean visibleCopy = refs.stream().anyMatch(SnapshotDataStoreVO::isDisplay);
        org.apache.cloudstack.api.response.SnapshotDeletionResponse response = new org.apache.cloudstack.api.response.SnapshotDeletionResponse(
                snapshot.getUuid(), snapshot.getName(), snapshot.getState().name(), zoneId == null ? null : dataCenterDao.findById(zoneId).getUuid());
        boolean physicalComplete = true;
        if (refs.isEmpty() && orphaned.isEmpty() && zoneId == null && (original != Snapshot.State.Destroyed || snapshotDetailsDao.findDetail(snapshotId, FORCE_DELETE_UNMAPPED) != null)) {
            physicalComplete = false;
            snapshotDetailsDao.addDetail(snapshotId, FORCE_DELETE_UNMAPPED, "No store reference mapping; physical absence could not be proven during explicit forced database cleanup", false);
            response.addCleanupResult(0, "Unknown", "DB_ONLY", "NO_IDENTIFIABLE_STORE_REFERENCE");
        }
        try {
            for (SnapshotDataStoreVO ref : refs) {
                SnapshotInfo info = targets.get(ref.getId());
                boolean deleted = false;
                String reason = "MISSING_TARGET_METADATA";
                DataStore nfs = ref.getState() == ObjectInDataStoreStateMachine.State.Destroyed || info == null
                        ? forcedSnapshotNfsStore(ref.getDataStoreId(), ref.getRole(), ref.getInstallPath()) : null;
                if (info != null || nfs != null) {
                    // Retain the target before I/O; a crash must not erase its retry address.
                    retainForcedSnapshotTarget(snapshot, ref, "PHYSICAL_DELETE_IN_PROGRESS");
                    try {
                        deleted = nfs == null ? snapshotSrv.deleteSnapshot(info)
                                : deleteForcedSnapshotNfsTarget(snapshotId, nfs, ref.getInstallPath(), ref.getKvmCheckpointPath());
                    }
                    catch (Exception failed) { logger.warn("Forced snapshot cleanup could not delete reference {}", ref.getId(), failed); }
                    reason = deleted ? "IDENTIFIED_TARGET_DELETED_OR_ABSENT" : "PHYSICAL_DELETE_FAILED";
                }
                if (deleted) {
                    snapshotDetailsDao.removeDetail(snapshotId, FORCE_DELETE_PENDING + ref.getId());
                } else {
                    physicalComplete = false;
                    retainForcedSnapshotTarget(snapshot, ref, reason);
                }
                // A historic tombstone may already have exactly these values.
                // GenericDao reports no update for an unchanged row; it is not
                // a failed physical recovery or a reason to replay accounting.
                if (ref.isDisplay() || ref.getState() != ObjectInDataStoreStateMachine.State.Destroyed) {
                    ref.setDisplay(false);
                    ref.setState(ObjectInDataStoreStateMachine.State.Destroyed);
                    if (!_snapshotStoreDao.update(ref.getId(), ref)) {
                        throw new CloudRuntimeException("Forced cleanup could not persist reference termination");
                    }
                }
                response.addCleanupResult(ref.getId(), ref.getRole() == null ? "Unknown" : ref.getRole().name(),
                        deleted ? "PHYSICAL_DELETED" : "DB_ONLY", reason);
            }
            for (java.util.Map.Entry<Long, com.google.gson.JsonObject> entry : orphaned.entrySet()) {
                com.google.gson.JsonObject target = entry.getValue();
                DataStoreRole role = DataStoreRole.valueOf(target.get("role").getAsString());
                String path = target.has("path") && !target.get("path").isJsonNull() ? target.get("path").getAsString() : null;
                String checkpoint = target.has("checkpoint") && !target.get("checkpoint").isJsonNull() ? target.get("checkpoint").getAsString() : null;
                boolean deleted = false;
                try {
                    deleted = deleteForcedSnapshotNfsTarget(snapshotId, forcedSnapshotNfsStore(target.get("storeid").getAsLong(), role, path), path, checkpoint);
                } catch (Exception failed) { logger.warn("Could not retry retained snapshot cleanup target {}", entry.getKey(), failed); }
                if (deleted) { snapshotDetailsDao.removeDetail(snapshotId, FORCE_DELETE_PENDING + entry.getKey()); }
                else { physicalComplete = false; }
                response.addCleanupResult(entry.getKey(), role.name(), deleted ? "PHYSICAL_DELETED" : "DB_ONLY",
                        deleted ? "RETAINED_TARGET_DELETED_OR_ABSENT" : "UNVERIFIED_RETAINED_TARGET");
            }
            if (zoneId != null) { snapshotZoneDao.removeSnapshotFromZone(snapshotId, zoneId); }
            List<SnapshotDataStoreVO> remaining = _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshotId);
            if (remaining.isEmpty()) {
                if (snapshot.getState() != Snapshot.State.Destroyed) {
                    snapshot.setState(Snapshot.State.Destroyed);
                    if (!_snapshotDao.update(snapshotId, snapshot)) { throw new CloudRuntimeException("Forced cleanup could not persist snapshot termination"); }
                }
                response.setState(Snapshot.State.Destroyed.name());
                snapshotZoneDao.removeSnapshotFromZones(snapshotId);
                annotationDao.removeByEntityType(AnnotationService.EntityType.SNAPSHOT.name(), snapshot.getUuid());
            }
            if ((visibleCopy || (refs.isEmpty() && zoneId == null))
                    && (original == Snapshot.State.BackedUp || original == Snapshot.State.Destroying)) {
                java.util.Set<Long> zones = new java.util.HashSet<>();
                for (SnapshotDataStoreVO ref : refs) {
                    try { Long id = dataStoreMgr.getStoreZoneId(ref.getDataStoreId(), ref.getRole()); if (id != null) { zones.add(id); } }
                    catch (Exception ignored) { }
                }
                if (zones.isEmpty()) { zones.add(zoneId == null ? snapshot.getDataCenterId() : zoneId); }
                for (Long id : zones) {
                    UsageEventUtils.publishUsageEvent(EventTypes.EVENT_SNAPSHOT_DELETE, snapshot.getAccountId(), id, snapshotId,
                            snapshot.getName(), null, null, 0L, snapshot.getClass().getName(), snapshot.getUuid());
                }
            }
            int pending = forcedSnapshotPending(snapshotId).size();
            if (physicalComplete && pending == 0) {
                cleanupTerminatedSnapshotTags(snapshotId);
            }
            response.setExecutionResult(physicalComplete && pending == 0, pending);
            return response;
        } finally {
            recalculateSnapshotOwnerResourceCount(snapshot);
        }
    }

    protected void recalculateSnapshotOwnerResourceCount(SnapshotVO snapshot) {
        AccountVO owner = _accountDao.findByIdIncludingRemoved(snapshot.getAccountId());
        // Teardown hides the owner before deleting its remaining snapshots. The
        // account cleanup owns final counter removal; public recount rejects it.
        if (owner == null || owner.getState() == Account.State.REMOVED) { return; }
        _resourceLimitMgr.recalculateResourceCount(snapshot.getAccountId(), snapshot.getDomainId(), ResourceType.snapshot.getOrdinal());
        _resourceLimitMgr.recalculateResourceCount(snapshot.getAccountId(), snapshot.getDomainId(), ResourceType.secondary_storage.getOrdinal());
    }

    protected boolean snapshotDeletionReferenceSettled(SnapshotDataStoreVO ref) {
        return ref == null || ref.getState() == ObjectInDataStoreStateMachine.State.Destroyed
                || ref.getState() == ObjectInDataStoreStateMachine.State.Hidden;
    }

    /** Called under the snapshot deletion lock, only after successful storage work. */
    protected void cleanupTerminatedSnapshotTags(long snapshotId) {
        SnapshotVO current = _snapshotDao.findByIdIncludingRemoved(snapshotId);
        if (current == null || (current.getRemoved() == null && current.getState() != Snapshot.State.Destroyed)) {
            return;
        }
        // A zone-local success or forced database tombstone does not terminate
        // the resource while any live or unverified physical target remains.
        for (SnapshotDataStoreVO ref : _snapshotStoreDao.listBySnapshotId(snapshotId)) {
            if (ref == null || !snapshotDeletionReferenceSettled(ref)) { return; }
        }
        if (!forcedSnapshotPending(snapshotId).isEmpty() || snapshotDetailsDao.findDetail(snapshotId, FORCE_DELETE_UNMAPPED) != null) { return; }
        _resourceTagDao.removeByIdAndType(snapshotId, ResourceObjectType.Snapshot);
        if (!_resourceTagDao.listBy(snapshotId, ResourceObjectType.Snapshot).isEmpty()) {
            throw new CloudRuntimeException("Snapshot tag cleanup did not complete; retry deletion of this snapshot");
        }
    }

    @Override
    @DB
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_DELETE, eventDescription = "deleting snapshot", async = true)
    public boolean deleteSnapshot(long snapshotId, Long zoneId) {
        return deleteSnapshot(snapshotId, zoneId, null);
    }

    @Override
    @DB
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_DELETE, eventDescription = "deleting snapshot", async = true)
    public boolean deleteSnapshot(long snapshotId, Long zoneId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        try (var ft = ftctlLifecyclePolicy.enterVolumeOperation(snapshot.getVolumeId(), null, "delete a snapshot of")) {
            return deleteSnapshotWithFtGuard(snapshotId, zoneId, expectedScopeHash);
        }
    }

    private boolean deleteSnapshotWithFtGuard(long snapshotId, Long zoneId, String expectedScopeHash) {
        validateSnapshotDeletion(snapshotId);
        GlobalLock lock = GlobalLock.getInternLock("snapshot-delete-" + snapshotId);
        try {
            if (!lock.lock(30)) {
                throw new CloudRuntimeException("Snapshot deletion is already running; inspect the existing job before retrying");
            }
            try {
                return deleteSnapshotWithLock(snapshotId, zoneId, expectedScopeHash);
            } finally {
                lock.unlock();
            }
        } finally {
            lock.releaseRef();
        }
    }

    protected boolean deleteSnapshotWithLock(long snapshotId, Long zoneId, String expectedScopeHash) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        Pair<List<SnapshotDataStoreVO>, List<Long>> scope = getStoreRefsAndZonesForSnapshotDelete(snapshotId, zoneId);
        try (var guard = DrVolumeOperationGuard.enterUserSnapshot(snapshot.getVolumeId(), Operation.SNAPSHOT_DELETE,
                primarySnapshotName(snapshot, scope.first()))) {
            return deleteSnapshotUnderDrGuard(snapshotId, zoneId, expectedScopeHash, snapshot, scope);
        }
    }

    private String primarySnapshotName(SnapshotVO snapshot, List<SnapshotDataStoreVO> refs) {
        List<SnapshotDataStoreVO> primary = refs.stream().filter(ref -> ref.getRole() == DataStoreRole.Primary
                && !snapshotDeletionReferenceSettled(ref)).collect(java.util.stream.Collectors.toList());
        if (primary.isEmpty()) {
            return "";
        }
        VolumeVO volume = _volsDao.findById(snapshot.getVolumeId());
        if (primary.size() != 1 || volume == null || !Objects.equals(volume.getPoolId(), primary.get(0).getDataStoreId())) {
            return null;
        }
        String path = primary.get(0).getInstallPath();
        if (path == null || path.isBlank()) {
            return null;
        }
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private boolean deleteSnapshotUnderDrGuard(long snapshotId, Long zoneId, String expectedScopeHash, SnapshotVO snapshot,
            Pair<List<SnapshotDataStoreVO>, List<Long>> scope) {
        Snapshot.State originalState = snapshot.getState();
        List<SnapshotDataStoreVO> refs = scope.first();
        if (expectedScopeHash != null && !expectedScopeHash.equals(snapshotDeletionScopeHash(snapshot, zoneId, refs))) {
            throw new InvalidParameterValueException("Snapshot deletion scope changed; run the diagnosis again");
        }
        for (SnapshotDataStoreVO ref : refs) {
            if (snapshotDeletionReferenceSettled(ref)) { continue; }
            String path = ref.getInstallPath();
            boolean volumeDirectory = ref.getRole() == DataStoreRole.Image && path != null
                    && path.equals("snapshots/" + snapshot.getAccountId() + "/" + snapshot.getVolumeId());
            if (path == null || path.isBlank() || volumeDirectory) {
                throw new InvalidParameterValueException("INCOMPLETE_STORE_REFERENCE: run administrator force=true deletion diagnosis to inspect database-only cleanup");
            }
        }
        validateNoBackupActivityOrHistoryForVolumeSnapshot(snapshot.getVolumeId(), "delete");
        if (originalState == Snapshot.State.Destroyed && refs.stream().allMatch(this::snapshotDeletionReferenceSettled)) {
            cleanupTerminatedSnapshotTags(snapshotId);
            return true;
        }
        SnapshotStrategy strategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, zoneId, SnapshotOperation.DELETE);
        if (strategy == null) {
            throw new CloudRuntimeException("Unable to find a deletion strategy for snapshot " + snapshot.getUuid());
        }
        boolean visibleCopy = refs.stream().anyMatch(SnapshotDataStoreVO::isDisplay);
        boolean result;
        try {
            for (SnapshotDataStoreVO ref : refs) {
                if (ref.getRole() == DataStoreRole.Image && ref.getExtractUrl() != null) {
                    ImageStoreEntity store = (ImageStoreEntity)dataStoreMgr.getDataStore(ref.getDataStoreId(), DataStoreRole.Image);
                    store.deleteExtractUrl(ref.getInstallPath(), ref.getExtractUrl(), Upload.Type.SNAPSHOT);
                    ref.setExtractUrl(null);
                    ref.setExtractUrlCreated(null);
                    _snapshotStoreDao.update(ref.getId(), ref);
                }
            }
            result = strategy.deleteSnapshot(snapshotId, zoneId);
        } finally {
            // Creation, old failed deletions and retries may have used different
            // logical/physical size bases. Reconcile only these two owner counters
            // from surviving records instead of subtracting an inferred amount.
            recalculateSnapshotOwnerResourceCount(snapshot);
        }
        boolean settled = getStoreRefsAndZonesForSnapshotDelete(snapshotId, zoneId).first().stream()
                .allMatch(this::snapshotDeletionReferenceSettled);
        if (!settled) {
            logger.warn("Snapshot {} deletion left unsettled references in zone {}", snapshot.getUuid(), zoneId);
            return false;
        }
        SnapshotVO after = _snapshotDao.findById(snapshotId);
        if (result && (after == null || after.getState() == Snapshot.State.Destroyed)) {
            cleanupTerminatedSnapshotTags(snapshotId);
            annotationDao.removeByEntityType(AnnotationService.EntityType.SNAPSHOT.name(), snapshot.getUuid());
        }
        // Historic invisible leftovers already reported logical deletion. A retry
        // of a newly failed visible copy still publishes its eventual completion.
        if (result && visibleCopy && (originalState == Snapshot.State.BackedUp || originalState == Snapshot.State.Destroying)) {
            for (Long deletedZone : scope.second()) {
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_SNAPSHOT_DELETE, snapshot.getAccountId(), deletedZone, snapshotId,
                        snapshot.getName(), null, null, 0L, snapshot.getClass().getName(), snapshot.getUuid());
            }
        }
        return result;
    }

    @Override
    public Pair<List<? extends Snapshot>, Integer> listSnapshots(ListSnapshotsCmd cmd) {
        Long volumeId = cmd.getVolumeId();
        String name = cmd.getSnapshotName();
        Long id = cmd.getId();
        String keyword = cmd.getKeyword();
        String snapshotTypeStr = cmd.getSnapshotType();
        String intervalTypeStr = cmd.getIntervalType();
        Map<String, String> tags = cmd.getTags();
        Long zoneId = cmd.getZoneId();
        Account caller = CallContext.current().getCallingAccount();
        List<Long> permittedAccounts = new ArrayList<Long>();

        // Verify parameters
        if (volumeId != null) {
            VolumeVO volume = _volsDao.findById(volumeId);
            if (volume != null) {
                _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, volume);
            }
        }

        List<Long> ids = getIdsListFromCmd(cmd.getId(), cmd.getIds());

        Ternary<Long, Boolean, ListProjectResourcesCriteria> domainIdRecursiveListProject = new Ternary<Long, Boolean, ListProjectResourcesCriteria>(cmd.getDomainId(),
                cmd.isRecursive(), null);
        _accountMgr.buildACLSearchParameters(caller, id, cmd.getAccountName(), cmd.getProjectId(), permittedAccounts, domainIdRecursiveListProject, cmd.listAll(), false);
        Long domainId = domainIdRecursiveListProject.first();
        Boolean isRecursive = domainIdRecursiveListProject.second();
        ListProjectResourcesCriteria listProjectResourcesCriteria = domainIdRecursiveListProject.third();

        Filter searchFilter = new Filter(SnapshotVO.class, "created", false, cmd.getStartIndex(), cmd.getPageSizeVal());
        SearchBuilder<SnapshotVO> sb = _snapshotDao.createSearchBuilder();
        _accountMgr.buildACLSearchBuilder(sb, domainId, isRecursive, permittedAccounts, listProjectResourcesCriteria);

        sb.and("statusNEQ", sb.entity().getState(), SearchCriteria.Op.NEQ); //exclude those Destroyed snapshot, not showing on UI
        sb.and("volumeId", sb.entity().getVolumeId(), SearchCriteria.Op.IN);
        sb.and("name", sb.entity().getName(), SearchCriteria.Op.EQ);
        sb.and("id", sb.entity().getId(), SearchCriteria.Op.EQ);
        sb.and("idIN", sb.entity().getId(), SearchCriteria.Op.IN);
        sb.and("snapshotTypeEQ", sb.entity().getSnapshotType(), SearchCriteria.Op.IN);
        sb.and("snapshotTypeNEQ", sb.entity().getSnapshotType(), SearchCriteria.Op.NIN);
        sb.and("dataCenterId", sb.entity().getDataCenterId(), SearchCriteria.Op.EQ);
        sb.and("snapshotTypeInternal", sb.entity().getSnapshotType(), SearchCriteria.Op.NEQ);
        if (tags != null && !tags.isEmpty()) {
            SearchBuilder<ResourceTagVO> tagSearch = _resourceTagDao.createSearchBuilder();
            for (int count = 0; count < tags.size(); count++) {
                tagSearch.or().op("key" + String.valueOf(count), tagSearch.entity().getKey(), SearchCriteria.Op.EQ);
                tagSearch.and("value" + String.valueOf(count), tagSearch.entity().getValue(), SearchCriteria.Op.EQ);
                tagSearch.cp();
            }
            tagSearch.and("resourceType", tagSearch.entity().getResourceType(), SearchCriteria.Op.EQ);
            sb.groupBy(sb.entity().getId());
            sb.join("tagSearch", tagSearch, sb.entity().getId(), tagSearch.entity().getResourceId(), JoinBuilder.JoinType.INNER);
        }

        SearchCriteria<SnapshotVO> sc = sb.create();
        _accountMgr.buildACLSearchCriteria(sc, domainId, isRecursive, permittedAccounts, listProjectResourcesCriteria);

        sc.setParameters("statusNEQ", Snapshot.State.Destroyed);

        if (volumeId != null) {
            sc.setParameters("volumeId", SnapshotVolumeFilter.forVolume(_volsDao, volumeId));
        }

        if (tags != null && !tags.isEmpty()) {
            int count = 0;
            sc.setJoinParameters("tagSearch", "resourceType", ResourceObjectType.Snapshot.toString());
            for (String key : tags.keySet()) {
                sc.setJoinParameters("tagSearch", "key" + String.valueOf(count), key);
                sc.setJoinParameters("tagSearch", "value" + String.valueOf(count), tags.get(key));
                count++;
            }
        }

        if (zoneId != null) {
            sc.setParameters("dataCenterId", zoneId);
        }

        setIdsListToSearchCriteria(sc, ids);

        if (name != null) {
            sc.setParameters("name", name);
        }

        if (id != null) {
            sc.setParameters("id", id);
        }

        if (keyword != null) {
            SearchCriteria<SnapshotVO> ssc = _snapshotDao.createSearchCriteria();
            ssc.addOr("name", SearchCriteria.Op.LIKE, "%" + keyword + "%");
            ssc.addOr("uuid", SearchCriteria.Op.LIKE, "%" + keyword + "%");
            sc.addAnd("name", SearchCriteria.Op.SC, ssc);
        }

        if (snapshotTypeStr != null) {
            Type snapshotType = SnapshotVO.getSnapshotType(snapshotTypeStr);
            if (snapshotType == null) {
                throw new InvalidParameterValueException("Unsupported snapshot type " + snapshotTypeStr);
            }
            if (snapshotType == Type.RECURRING) {
                sc.setParameters("snapshotTypeEQ", Type.HOURLY.ordinal(), Type.DAILY.ordinal(), Type.WEEKLY.ordinal(), Type.MONTHLY.ordinal());
            } else {
                sc.setParameters("snapshotTypeEQ", snapshotType.ordinal());
            }
        } else if (intervalTypeStr != null && volumeId != null) {
            Type type = SnapshotVO.getSnapshotType(intervalTypeStr);
            if (type == null) {
                throw new InvalidParameterValueException("Unsupported snapshot interval type " + intervalTypeStr);
            }
            sc.setParameters("snapshotTypeEQ", type.ordinal());
        } else {
            // Show only MANUAL and RECURRING snapshot types
            sc.setParameters("snapshotTypeNEQ", Snapshot.Type.TEMPLATE.ordinal(), Snapshot.Type.GROUP.ordinal());
        }
        sc.setParameters("snapshotTypeInternal", Type.INTERNAL.ordinal());
        Pair<List<SnapshotVO>, Integer> result = _snapshotDao.searchAndCount(sc, searchFilter);
        return new Pair<List<? extends Snapshot>, Integer>(result.first(), result.second());
    }

    @Override
    public boolean deleteSnapshotDirsForAccount(Account account) {
        boolean success = true;
        try {
            for (VolumeVO volume : _volsDao.findIncludingRemovedByAccount(account.getId())) {
                List<SnapshotVO> snapshots = _snapshotDao.listByVolumeIdIncludingRemoved(volume.getId());
                if (snapshots.isEmpty()) { continue; }
                boolean settled = true;
                // Capture stores before deletion removes zone mappings. Copies can
                // reside outside the source volume's zone.
                java.util.Map<Long, DataStore> stores = new java.util.LinkedHashMap<>();
                for (DataStore store : dataStoreMgr.getImageStoresByScope(new ZoneScope(volume.getDataCenterId()))) {
                    stores.put(store.getId(), store);
                }
                for (SnapshotVO snapshot : snapshots) {
                    for (SnapshotDataStoreVO ref : _snapshotStoreDao.listBySnapshotId(snapshot.getId())) {
                        if (ref.getRole() != DataStoreRole.Image) { continue; }
                        DataStore store = dataStoreMgr.getDataStore(ref.getDataStoreId(), DataStoreRole.Image);
                        if (store == null) {
                            if (ref.getState() != ObjectInDataStoreStateMachine.State.Destroyed) { settled = false; }
                        } else { stores.put(store.getId(), store); }
                    }
                    try {
                        // Share the lock, physical completion checks, accounting and
                        // once-only usage publication with individual deletion.
                        if (snapshot.getRemoved() == null && !deleteSnapshot(snapshot.getId(), null)) { settled = false; }
                    } catch (Exception failed) {
                        logger.warn("Account cleanup could not delete snapshot {}", snapshot.getUuid(), failed);
                        settled = false;
                    }
                }
                // A parent hidden for a dependent child is not safe for a directory
                // sweep. Recheck after all children have had a deletion attempt.
                for (SnapshotVO snapshot : snapshots) {
                    if (_snapshotStoreDao.listBySnapshotId(snapshot.getId()).stream().anyMatch(ref ->
                            ref.getState() != ObjectInDataStoreStateMachine.State.Destroyed)
                            || !forcedSnapshotPending(snapshot.getId()).isEmpty()) { settled = false; }
                }
                if (!settled) { success = false; continue; }
                for (DataStore store : stores.values()) {
                    String directory = TemplateConstants.DEFAULT_SNAPSHOT_ROOT_DIR + "/" + account.getId() + "/" + volume.getId();
                    DeleteSnapshotsDirCommand command = new DeleteSnapshotsDirCommand(store.getTO(), directory);
                    try {
                        EndPoint endpoint = _epSelector.select(store);
                        Answer answer = endpoint == null ? null : endpoint.sendMessage(command);
                        if (answer == null || !answer.getResult()) {
                            logger.warn("Account snapshot directory cleanup failed for volume {} on store {}", volume.getId(), store.getId());
                            success = false;
                        }
                    } catch (Exception failed) {
                        logger.warn("Account snapshot directory cleanup failed for volume {}", volume.getId(), failed);
                        success = false;
                    }
                }
            }
            return success;
        } finally {
            // Removed accounts are hidden before this callback. Account cleanup
            // reconciles and removes their remaining counters after every resource
            // has settled; the public recount API cannot resolve a removed account.
            // Live-account retries still recount instead of decrementing twice.
            if (account.getState() != Account.State.REMOVED) {
                _resourceLimitMgr.recalculateResourceCount(account.getId(), account.getDomainId(), ResourceType.snapshot.getOrdinal());
                _resourceLimitMgr.recalculateResourceCount(account.getId(), account.getDomainId(), ResourceType.secondary_storage.getOrdinal());
            }
        }
    }

    protected void validatePolicyZones(List<Long> zoneIds, List<Long> poolIds, VolumeVO volume, Account caller) {
        boolean hasPools = CollectionUtils.isNotEmpty(poolIds);
        boolean hasZones = CollectionUtils.isNotEmpty(zoneIds);
        if (!hasZones && !hasPools) {
            return;
        }
        if (Boolean.FALSE.equals(SnapshotInfo.BackupSnapshotAfterTakingSnapshot.value()) && hasZones && !hasPools) {
            throw new InvalidParameterValueException("Backing up of snapshot has been disabled. Snapshot can not be taken for multiple zones");
        }
        final DataCenterVO zone = dataCenterDao.findById(volume.getDataCenterId());
        if (DataCenter.Type.Edge.equals(zone.getType())) {
            throw new InvalidParameterValueException("Backing up of snapshot is not supported by the zone of the volume. Snapshots can not be taken for multiple zones");
        }
        boolean isRootAdminCaller = _accountMgr.isRootAdmin(caller.getId());

        if (hasZones) {
            for (Long zoneId : zoneIds) {
                getCheckedDestinationZoneForSnapshotCopy(zoneId, isRootAdminCaller);
            }
        }
        if (hasPools) {
            snapshotHelper.checkIfThereAreMoreThanOnePoolInTheZone(poolIds);
            for (Long poolId : poolIds) {
                getCheckedDestinationStorageForSnapshotCopy(poolId, isRootAdminCaller);
            }
        }
    }

    private void validateNoBackupActivityOrHistoryForVolumeSnapshot(Long volumeId, String operation) {
        VolumeVO volume = _volsDao.findById(volumeId);
        if (volume != null && volume.getInstanceId() != null) {
            ablestackBackupOperationGuard.checkSnapshotOperation(volume, operation);
        }
    }


    @Override
    @DB
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_POLICY_CREATE, eventDescription = "creating snapshot policy")
    public SnapshotPolicyVO createPolicy(CreateSnapshotPolicyCmd cmd, Account policyOwner) {
        Long volumeId = cmd.getVolumeId();
        boolean display = cmd.isDisplay();
        VolumeVO volume = _volsDao.findById(cmd.getVolumeId());
        if (volume == null) {
            throw new InvalidParameterValueException("Failed to create snapshot policy, unable to find a volume with id " + volumeId);
        }

        // For now, volumes with encryption don't support snapshot schedules, because they will fail when VM is running
        DiskOfferingVO diskOffering = diskOfferingDao.findByIdIncludingRemoved(volume.getDiskOfferingId());
        if (diskOffering == null) {
            throw new InvalidParameterValueException(String.format("Failed to find disk offering for the volume [%s]", volume.getUuid()));
        } else if(diskOffering.getEncrypt()) {
            throw new UnsupportedOperationException(String.format("Encrypted volumes don't support snapshot schedules, cannot create snapshot policy for the volume [%s]", volume.getUuid()));
        }

        final Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, volume);

        // Volume-state validation is performed under the upsert lock once we know whether
        // this is an existing policy edit. Editing does not allocate a snapshot.

        if (volume.getTemplateId() != null) {
            VMTemplateVO template = _templateDao.findById(volume.getTemplateId());
            Long instanceId = volume.getInstanceId();
            UserVmVO userVmVO = null;
            if (instanceId != null) {
                userVmVO = _vmDao.findById(instanceId);
            }
            if (template != null && template.getTemplateType() == Storage.TemplateType.SYSTEM && (userVmVO == null || !UserVmManager.CKS_NODE.equals(userVmVO.getUserVmType()) || !UserVmManager.SHAREDFSVM.equals(userVmVO.getUserVmType()))) {
                throw new InvalidParameterValueException(String.format("Volume: %s is for System VM , Creating snapshot against System VM volumes is not supported", volume));
            }
        }

        StoragePoolVO storagePoolVO = _storagePoolDao.findById(volume.getPoolId());
        if (storagePoolVO.getPoolType() == Storage.StoragePoolType.CLVM) {
            throw new InvalidParameterValueException("Snapshot not supported for pool type: " + storagePoolVO.getPoolType());
        }

        AccountVO owner = _accountDao.findById(volume.getAccountId());
        Long instanceId = volume.getInstanceId();
        String intervalType = cmd.getIntervalType();
        if (instanceId != null) {
            // It is not detached, but attached to a VM
            if (_vmDao.findById(instanceId) == null) {
                // It is not a UserVM but a SystemVM or DomR
                throw new InvalidParameterValueException(String.format("Failed to create snapshot policy [%s] for volume %s; Snapshots of volumes attached to System or router VM are not allowed.", intervalType, volume));
            }
        }

        IntervalType intvType = DateUtil.IntervalType.getIntervalType(intervalType);
        if (intvType == null) {
            throw new InvalidParameterValueException("intervaltype must be HOURLY, DAILY, WEEKLY or MONTHLY.");
        }
        Type type = getSnapshotType(intvType);
        SnapshotPolicyInputValidator.validateSchedule(intvType, cmd.getSchedule());
        SnapshotPolicyInputValidator.validateRetention(cmd.getMaxSnaps(), type.getMax(), intvType);
        String cmdTimezone = cmd.getTimezone();

        String timezoneId = SnapshotPolicyInputValidator.validateTimezone(cmdTimezone);
        if (!timezoneId.equals(cmdTimezone)) {
            logger.warn("Using timezone [{}] for running the snapshot policy [{}] for volume {}, as an equivalent of [{}].", timezoneId, intervalType, volume, cmdTimezone);
        }

        String schedule = cmd.getSchedule();

        try {
            DateUtil.getNextRunTime(intvType, schedule, timezoneId, null);
        } catch (Exception e) {
            throw new InvalidParameterValueException("Unable to calculate the next snapshot time. Check the schedule and timezone.");
        }

        int maxSnaps = cmd.getMaxSnaps();

        // Verify that max doesn't exceed domain and account snapshot limits in case display is on
        if (display) {
            long accountLimit = _resourceLimitMgr.findCorrectResourceLimitForAccount(owner, ResourceType.snapshot, null);
            long domainLimit = _resourceLimitMgr.findCorrectResourceLimitForDomain(_domainMgr.getDomain(owner.getDomainId()), ResourceType.snapshot, null);
            if (!_accountMgr.isRootAdmin(owner.getId()) && ((accountLimit != -1 && maxSnaps > accountLimit) || (domainLimit != -1 && maxSnaps > domainLimit))) {
                String ownerLabel = owner.getType() == Account.Type.PROJECT ? "project" : "account";
                throw new InvalidParameterValueException("maxsnaps exceeds the " + ownerLabel + " or domain snapshot limit ("
                        + ownerLabel + ": " + (accountLimit == -1 ? "unlimited" : accountLimit) + ", domain: "
                        + (domainLimit == -1 ? "unlimited" : domainLimit) + "). Choose a lower retention count.");
            }
        }

        if (cmd.isClearZoneIds() && (cmd.getId() == null || CollectionUtils.isNotEmpty(cmd.getZoneIds()))) {
            throw new InvalidParameterValueException("clearzoneids requires an existing policy id and cannot be combined with zoneids.");
        }
        final List<Long> zoneIds = cmd.isClearZoneIds() ? Collections.emptyList() : cmd.getZoneIds();
        VolumeInfo volumeInfo = volFactory.getVolume(volumeId);
        final List<Long> poolIds = snapshotHelper.addStoragePoolsForCopyToPrimary(volumeInfo, zoneIds, cmd.getStoragePoolIds(), cmd.useStorageReplication());

        validatePolicyZones(zoneIds, poolIds, volume, caller);

        Map<String, String> tags = cmd.getTags();
        boolean active = true;

        return persistSnapshotPolicy(volume, schedule, timezoneId, intvType, maxSnaps, display, active, tags, zoneIds, poolIds, cmd.getId(),
                !_accountMgr.isRootAdmin(caller.getId()));
    }

    protected SnapshotPolicyVO persistSnapshotPolicy(VolumeVO volume, String schedule, String timezone, IntervalType intervalType, int maxSnaps, boolean display, boolean active, Map<String, String> tags, List<Long> zoneIds, List<Long> poolIds) {
        return persistSnapshotPolicy(volume, schedule, timezone, intervalType, maxSnaps, display, active, tags, zoneIds, poolIds, null);
    }

    protected SnapshotPolicyVO persistSnapshotPolicy(VolumeVO volume, String schedule, String timezone, IntervalType intervalType, int maxSnaps, boolean display, boolean active, Map<String, String> tags, List<Long> zoneIds, List<Long> poolIds, Long expectedPolicyId) {
        return persistSnapshotPolicy(volume, schedule, timezone, intervalType, maxSnaps, display, active, tags, zoneIds, poolIds, expectedPolicyId, false);
    }

    protected SnapshotPolicyVO persistSnapshotPolicy(VolumeVO volume, String schedule, String timezone, IntervalType intervalType, int maxSnaps, boolean display, boolean active, Map<String, String> tags, List<Long> zoneIds, List<Long> poolIds, Long expectedPolicyId, boolean preserveExistingDisplay) {
        return persistSnapshotPolicy(volume, schedule, timezone, intervalType, maxSnaps, display, active, tags, zoneIds, poolIds,
                expectedPolicyId, preserveExistingDisplay, false);
    }

    private SnapshotPolicyVO persistSnapshotPolicy(VolumeVO volume, String schedule, String timezone, IntervalType intervalType, int maxSnaps, boolean display, boolean active, Map<String, String> tags, List<Long> zoneIds, List<Long> poolIds, Long expectedPolicyId, boolean preserveExistingDisplay, boolean migrationCopy) {
        long volumeId = volume.getId();

        GlobalLock createSnapshotPolicyLock = GlobalLock.getInternLock("createSnapshotPolicy_" + volumeId);
        try {
            if (!createSnapshotPolicyLock.lock(5)) {
                throw new CloudRuntimeException(String.format("Unable to acquire lock for creating snapshot policy [%s] for %s.", intervalType, volume));
            }
            try {
                return Transaction.execute((TransactionCallback<SnapshotPolicyVO>) status -> {
                    SnapshotPolicyVO policy = _snapshotPolicyDao.findOneByVolumeInterval(volumeId, intervalType);
                    if (policy != null) {
                        policy = _snapshotPolicyDao.lockRow(policy.getId(), true);
                    }
                    validateExpectedPolicy(policy, expectedPolicyId);
                    if (!migrationCopy) {
                        DrVolumeOperationGuard.check(volumeId, null, Operation.SNAPSHOT_POLICY);
                    }
                    // Non-root API callers cannot set fordisplay. Its create default must
                    // not resume an administrator-paused policy when they edit it.
                    boolean effectiveDisplay = policy != null && preserveExistingDisplay ? policy.isDisplay() : display;
                    validatePolicyVolumeState(_volsDao.findById(volumeId), policy != null, effectiveDisplay, migrationCopy);
                    if (policy == null) {
                        policy = createSnapshotPolicy(volumeId, schedule, timezone, intervalType, maxSnaps, effectiveDisplay, zoneIds, poolIds);
                        // The constructor defaults to active; honour an explicitly inactive create/copy.
                        if (!active) {
                            updateSnapshotPolicy(policy, schedule, timezone, intervalType, maxSnaps, false, effectiveDisplay, zoneIds, poolIds);
                        }
                    } else {
                        updateSnapshotPolicy(policy, schedule, timezone, intervalType, maxSnaps, active, effectiveDisplay, zoneIds, poolIds);
                    }
                    createTagsForSnapshotPolicy(tags, policy);
                    CallContext.current().putContextParameter(SnapshotPolicy.class, policy.getUuid());
                    return policy;
                });
            } finally {
                createSnapshotPolicyLock.unlock();
            }
        } finally {
            createSnapshotPolicyLock.releaseRef();
        }
    }

    protected void validatePolicyVolumeState(VolumeVO volume, boolean existingPolicy, boolean display) {
        validatePolicyVolumeState(volume, existingPolicy, display, false);
    }

    protected void validatePolicyVolumeState(VolumeVO volume, boolean existingPolicy, boolean display, boolean migrationCopy) {
        if (volume == null) {
            throw new InvalidParameterValueException("Snapshot policy volume does not exist");
        }
        if (display && volume.getState() != Volume.State.Ready
                && !(existingPolicy && volume.getState() == Volume.State.Snapshotting)
                && !(migrationCopy && volume.getState() == Volume.State.Creating)) {
            throw new InvalidParameterValueException(String.format("Volume: %s is not in %s state but %s. Cannot create snapshot policy.",
                    volume, Volume.State.Ready, volume.getState()));
        }
    }

    protected void validateExpectedPolicy(SnapshotPolicyVO policy, Long expectedPolicyId) {
        if (expectedPolicyId != null && (policy == null || policy.getId() != expectedPolicyId.longValue())) {
            throw new InvalidParameterValueException("The snapshot policy was removed or changed. Reload the policy before editing.");
        }
    }

    protected SnapshotPolicyVO createSnapshotPolicy(long volumeId, String schedule, String timezone, IntervalType intervalType, int maxSnaps, boolean display, List<Long> zoneIds, List<Long> poolIds) {
        VolumeVO volume = _volsDao.findById(volumeId);
        SnapshotPolicyVO policy = new SnapshotPolicyVO(volumeId, schedule, timezone, intervalType, maxSnaps, volume.getAccountId(), volume.getDomainId(), display);
        policy = _snapshotPolicyDao.persist(policy);
        if (CollectionUtils.isNotEmpty(zoneIds)) {
            List<SnapshotPolicyDetailVO> details = new ArrayList<>();
            for (Long zoneId : zoneIds) {
                details.add(new SnapshotPolicyDetailVO(policy.getId(), ApiConstants.ZONE_ID, String.valueOf(zoneId)));
            }
            snapshotPolicyDetailsDao.saveDetails(details);
        }
        if (CollectionUtils.isNotEmpty(poolIds)) {
            List<SnapshotPolicyDetailVO> details = new ArrayList<>();
            for (Long poolId : poolIds) {
                details.add(new SnapshotPolicyDetailVO(policy.getId(), ApiConstants.STORAGE_ID, String.valueOf(poolId)));
            }
            snapshotPolicyDetailsDao.saveDetails(details);
        }
        _snapSchedMgr.scheduleNextSnapshotJob(policy);
        logger.debug(String.format("Created snapshot policy %s.", new ReflectionToStringBuilder(policy, ToStringStyle.JSON_STYLE).setExcludeFieldNames("id", "uuid", "active")));
        return policy;
    }

    protected void updateSnapshotPolicy(SnapshotPolicyVO policy, String schedule, String timezone, IntervalType intervalType, int maxSnaps, boolean active, boolean display, List<Long> zoneIds, List<Long> poolIds) {
        String previousPolicy = new ReflectionToStringBuilder(policy, ToStringStyle.JSON_STYLE).setExcludeFieldNames("id", "uuid").toString();
        boolean scheduleChanged = !Objects.equals(policy.getSchedule(), schedule) || !Objects.equals(policy.getTimezone(), timezone)
                || policy.getInterval() != (short) intervalType.ordinal() || policy.isActive() != active || policy.isDisplay() != display;
        policy.setSchedule(schedule);
        policy.setTimezone(timezone);
        policy.setInterval((short) intervalType.ordinal());
        policy.setMaxSnaps(maxSnaps);
        policy.setActive(active);
        policy.setDisplay(display);
        if (!_snapshotPolicyDao.update(policy.getId(), policy)) {
            throw new CloudRuntimeException("Unable to update snapshot policy");
        }
        if (zoneIds != null) {
            snapshotPolicyDetailsDao.removeDetail(policy.getId(), ApiConstants.ZONE_ID);
            for (Long zoneId : zoneIds) {
                snapshotPolicyDetailsDao.persist(new SnapshotPolicyDetailVO(policy.getId(), ApiConstants.ZONE_ID, String.valueOf(zoneId)));
            }
        }
        if (CollectionUtils.isNotEmpty(poolIds)) {
            List<SnapshotPolicyDetailVO> details = snapshotPolicyDetailsDao.listDetails(policy.getId());
            details = details.stream().filter(d -> !ApiConstants.STORAGE_ID.equals(d.getName())).collect(Collectors.toList());
            for (Long poolId : poolIds) {
                details.add(new SnapshotPolicyDetailVO(policy.getId(), ApiConstants.STORAGE_ID, String.valueOf(poolId)));
            }
            snapshotPolicyDetailsDao.saveDetails(details);
        }
        if (scheduleChanged) {
            _snapSchedMgr.scheduleNextSnapshotJob(policy);
        }
        taggedResourceService.deleteTags(Collections.singletonList(policy.getUuid()), ResourceObjectType.SnapshotPolicy, null);
        logger.debug(String.format("Updated snapshot policy %s to %s.", previousPolicy, new ReflectionToStringBuilder(policy, ToStringStyle.JSON_STYLE)
          .setExcludeFieldNames("id", "uuid")));
    }

    protected void createTagsForSnapshotPolicy(Map<String, String> tags, SnapshotPolicyVO policy) {
        if (MapUtils.isNotEmpty(tags)) {
            taggedResourceService.createTags(Collections.singletonList(policy.getUuid()), ResourceObjectType.SnapshotPolicy, tags, null);
        }
    }

    @Override
    public void copySnapshotPoliciesBetweenVolumes(VolumeVO srcVolume, VolumeVO destVolume){
        IntervalType[] intervalTypes = IntervalType.values();
        List<SnapshotPolicyVO> policies = listPoliciesforVolume(srcVolume.getId());

        logger.debug("Copying snapshot policies {} from volume {} to volume {}.", ReflectionToStringBuilderUtils.reflectOnlySelectedFields(policies,
                "id", "uuid"), srcVolume, destVolume);

        for (SnapshotPolicyVO policy : policies) {
            List<SnapshotPolicyDetailVO> details = snapshotPolicyDetailsDao.findDetails(policy.getId(), ApiConstants.ZONE_ID);
            List<Long> zoneIds = details.stream().map(d -> Long.valueOf(d.getValue())).collect(Collectors.toList());
            List<SnapshotPolicyDetailVO> poolDetails = snapshotPolicyDetailsDao.findDetails(policy.getId(), ApiConstants.STORAGE_ID);
            List<Long> poolIds = poolDetails.stream().map(d -> Long.valueOf(d.getValue())).collect(Collectors.toList());
            persistSnapshotPolicy(destVolume, policy.getSchedule(), policy.getTimezone(), intervalTypes[policy.getInterval()], policy.getMaxSnaps(),
                    policy.isDisplay(), policy.isActive(), taggedResourceService.getTagsFromResource(ResourceObjectType.SnapshotPolicy, policy.getId()),
                    zoneIds, poolIds, null, false, true);
        }
    }

    protected boolean deletePolicy(Long policyId) {
        return Transaction.execute((TransactionCallback<Boolean>) status -> {
            SnapshotPolicyVO policy = _snapshotPolicyDao.lockRow(policyId, true);
            if (policy == null) {
                return true;
            }
            SnapshotScheduleVO schedule = _snapshotScheduleDao.findOneByVolumePolicy(policy.getVolumeId(), policyId);
            if (schedule != null) {
                schedule = _snapshotScheduleDao.lockRow(schedule.getId(), true);
            }
            // The FK cascades policy deletion to its schedule. Reject deletion until an accepted job
            // finishes rather than silently losing its job/snapshot reference.
            if (SnapshotScheduleJobGuard.inProgress(schedule, snapshotAsyncJobDao)) {
                throw new InvalidParameterValueException("Snapshot policy has a snapshot job in progress. Retry deletion after the job finishes.");
            }
            if (!_snapSchedMgr.removeSchedule(policy.getVolumeId(), policyId)) {
                throw new CloudRuntimeException("Unable to remove snapshot schedule");
            }
            taggedResourceService.deleteTags(Collections.singletonList(policy.getUuid()), ResourceObjectType.SnapshotPolicy, null);
            if (!_snapshotPolicyDao.remove(policyId)) {
                throw new CloudRuntimeException("Unable to remove snapshot policy");
            }
            return true;
        });
    }

    @Override
    public Pair<List<? extends SnapshotPolicy>, Integer> listSnapshotPolicies(ListSnapshotPoliciesCmd cmd) {
        Filter searchFilter = SnapshotPolicyListOrdering.filter(cmd.getSortKey(), cmd.getSortOrder(), cmd.getStartIndex(), cmd.getPageSizeVal());
        Long volumeId = cmd.getVolumeId();
        Long id = cmd.getId();
        Account caller = CallContext.current().getCallingAccount();
        List<Long> permittedAccounts = new ArrayList<>();
        String keyword = cmd.getKeyword();

        // Verify parameters
        if (cmd.isIgnoreProject() && cmd.getProjectId() != null) {
            throw new InvalidParameterValueException("ignoreproject and projectid cannot be specified together");
        }
        if (cmd.getProjectId() != null && (cmd.getDomainId() != null || cmd.getAccountName() != null)) {
            throw new InvalidParameterValueException("Project scope cannot be combined with account or domain filters");
        }
        if (cmd.getDisplay() != null && caller.getType() != Account.Type.ADMIN) {
            throw new PermissionDeniedException("Only root administrators may filter snapshot policies by fordisplay");
        }
        if (volumeId != null) {
            VolumeVO volume = _volsDao.findById(volumeId);
            if (volume != null) {
                _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, volume);
            }
        }

        Ternary<Long, Boolean, ListProjectResourcesCriteria> domainIdRecursiveListProject =
                new Ternary<>(cmd.getDomainId(), cmd.isRecursive(), null);
        _accountMgr.buildACLSearchParameters(caller, id, cmd.getAccountName(), cmd.getProjectId(), permittedAccounts, domainIdRecursiveListProject, cmd.listAll(), false);
        if (cmd.isIgnoreProject()) {
            domainIdRecursiveListProject.third(ListProjectResourcesCriteria.SkipProjectResources);
        }
        if (Long.valueOf(-1).equals(cmd.getProjectId()) && caller.getType() == Account.Type.DOMAIN_ADMIN) {
            // Domain admins can access these project accounts without being individual members.
            // The legacy helper's member-account union would otherwise hide domain resources.
            permittedAccounts.clear();
            domainIdRecursiveListProject.first(caller.getDomainId());
            domainIdRecursiveListProject.second(true);
            domainIdRecursiveListProject.third(ListProjectResourcesCriteria.ListAllIncludingProjectResources);
        }
        Long domainId = domainIdRecursiveListProject.first();
        Boolean isRecursive = domainIdRecursiveListProject.second();
        ListProjectResourcesCriteria listProjectResourcesCriteria = domainIdRecursiveListProject.third();

        SearchBuilder<SnapshotPolicyVO> policySearch = _snapshotPolicyDao.createSearchBuilder();
        _accountMgr.buildACLSearchBuilder(policySearch, domainId, isRecursive, permittedAccounts, listProjectResourcesCriteria);

        policySearch.and("id", policySearch.entity().getId(), SearchCriteria.Op.EQ);
        policySearch.and("volumeId", policySearch.entity().getVolumeId(), SearchCriteria.Op.EQ);
        policySearch.and("display", policySearch.entity().isDisplay(), SearchCriteria.Op.EQ);

        SearchBuilder<VolumeVO> volumeSearch = _volsDao.createSearchBuilder();
        volumeSearch.and("name", volumeSearch.entity().getName(), SearchCriteria.Op.LIKE);
        policySearch.join("volumeJoin", volumeSearch, policySearch.entity().getVolumeId(), volumeSearch.entity().getId(), JoinBuilder.JoinType.INNER);

        SearchCriteria<SnapshotPolicyVO> sc = policySearch.create();
        _accountMgr.buildACLSearchCriteria(sc, domainId, isRecursive, permittedAccounts, listProjectResourcesCriteria);

        if (volumeId != null) {
            sc.setParameters("volumeId", volumeId);
        }
        if (id != null) {
            sc.setParameters("id", id);
        }
        if (cmd.getDisplay() != null) {
            sc.setParameters("display", cmd.getDisplay());
        }
        if (keyword != null) {
            sc.setJoinParameters("volumeJoin", "name", "%" + keyword + "%");
        }

        Pair<List<SnapshotPolicyVO>, Integer> result = _snapshotPolicyDao.searchAndCount(sc, searchFilter);
        return new Pair<>(result.first(), result.second());
    }

    private List<SnapshotPolicyVO> listPoliciesforVolume(long volumeId) {
        return _snapshotPolicyDao.listByVolumeId(volumeId);
    }

    private List<SnapshotVO> listSnapsforVolume(long volumeId) {
        return _snapshotDao.listByVolumeId(volumeId);
    }

    private List<SnapshotVO> listSnapsforVolumeTypeNotDestroyed(long volumeId, Type type) {
        return _snapshotDao.listByVolumeIdTypeNotDestroyed(volumeId, type);
    }

    @Override
    public void deletePoliciesForVolume(Long volumeId) {
        List<SnapshotPolicyVO> policyInstances = listPoliciesforVolume(volumeId);
        for (SnapshotPolicyVO policyInstance : policyInstances) {
            deletePolicy(policyInstance.getId());
        }
        // We also want to delete the manual snapshots scheduled for this volume
        // We can only delete the schedules in the future, not the ones which are already executing.
        SnapshotScheduleVO snapshotSchedule = _snapshotScheduleDao.getCurrentSchedule(volumeId, Snapshot.MANUAL_POLICY_ID, false);
        if (snapshotSchedule != null) {
            _snapshotScheduleDao.expunge(snapshotSchedule.getId());
        }
    }

    @Override
    public java.util.Map<String, Object> getSnapshotPolicyContext(long policyId) {
        SnapshotPolicyVO policy = _snapshotPolicyDao.findById(policyId);
        if (policy == null) { throw new InvalidParameterValueException("Snapshot policy is unavailable"); }
        Account caller = CallContext.current().getCallingAccount();
        _accountMgr.checkAccess(caller, null, true, policy);
        VolumeVO volume = _volsDao.findById(policy.getVolumeId());
        if (volume == null || volume.getAccountId() != policy.getAccountId() || volume.getDomainId() != policy.getDomainId()) {
            throw new InvalidParameterValueException("Snapshot policy source owner is unavailable");
        }
        _accountMgr.checkAccess(caller, null, true, volume);
        SnapshotScheduleVO schedule = _snapshotScheduleDao.findOneByVolumePolicy(volume.getId(), policyId);
        SearchBuilder<org.apache.cloudstack.framework.jobs.impl.AsyncJobVO> sb = snapshotAsyncJobDao.createSearchBuilder();
        sb.and("owner", sb.entity().getAccountId(), SearchCriteria.Op.EQ);
        sb.and("command", sb.entity().getCmd(), SearchCriteria.Op.EQ);
        sb.and("resource", sb.entity().getInstanceType(), SearchCriteria.Op.EQ);
        SearchBuilder<SnapshotVO> snapshotSearch = _snapshotDao.createSearchBuilder();
        snapshotSearch.and("volume", snapshotSearch.entity().getVolumeId(), SearchCriteria.Op.EQ);
        sb.join("policyVolume", snapshotSearch, sb.entity().getInstanceId(), snapshotSearch.entity().getId(), JoinBuilder.JoinType.INNER);
        sb.done();
        SearchCriteria<org.apache.cloudstack.framework.jobs.impl.AsyncJobVO> sc = sb.create();
        sc.setParameters("owner", policy.getAccountId());
        sc.setParameters("command", org.apache.cloudstack.api.command.user.snapshot.CreateSnapshotCmd.class.getName());
        sc.setParameters("resource", "Snapshot");
        sc.setJoinParameters("policyVolume", "volume", volume.getId());
        // Completed jobs receive a removed timestamp immediately, before their retained rows expire.
        List<org.apache.cloudstack.framework.jobs.impl.AsyncJobVO> jobs = snapshotAsyncJobDao.searchIncludingRemoved(sc,
            new Filter(org.apache.cloudstack.framework.jobs.impl.AsyncJobVO.class, "id", false, 0L, 50L), null, false);
        SearchBuilder<org.apache.cloudstack.framework.jobs.impl.AsyncJobVO> planned = snapshotAsyncJobDao.createSearchBuilder();
        planned.and("owner", planned.entity().getAccountId(), SearchCriteria.Op.EQ);
        planned.and("command", planned.entity().getCmd(), SearchCriteria.Op.EQ);
        planned.and("resource", planned.entity().getInstanceType(), SearchCriteria.Op.EQ);
        planned.and("volume", planned.entity().getInstanceId(), SearchCriteria.Op.EQ);
        planned.done();
        SearchCriteria<org.apache.cloudstack.framework.jobs.impl.AsyncJobVO> plannedCriteria = planned.create();
        plannedCriteria.setParameters("owner", policy.getAccountId());
        plannedCriteria.setParameters("command", FtctlLifecyclePolicy.PLANNED_SNAPSHOT_COMMAND);
        plannedCriteria.setParameters("resource", "Volume");
        plannedCriteria.setParameters("volume", volume.getId());
        jobs = new ArrayList<>(jobs);
        jobs.addAll(snapshotAsyncJobDao.searchIncludingRemoved(plannedCriteria,
                new Filter(org.apache.cloudstack.framework.jobs.impl.AsyncJobVO.class, "id", false, 0L, 50L), null, false));
        org.apache.cloudstack.framework.jobs.impl.AsyncJobVO current = schedule != null && schedule.getAsyncJobId() != null
            ? snapshotAsyncJobDao.findByIdIncludingRemoved(schedule.getAsyncJobId()) : null;
        return SnapshotPolicyContext.read(policy, volume, schedule, current, jobs, _snapshotDao,
            com.cloud.utils.NumbersUtil.parseInt(_configDao.getValue("snapshot.poll.interval"), 300), new Date());
    }

    @Override
    public List<SnapshotScheduleVO> findRecurringSnapshotSchedule(ListRecurringSnapshotScheduleCmd cmd) {
        Long volumeId = cmd.getVolumeId();
        Long policyId = cmd.getSnapshotPolicyId();
        Account account = CallContext.current().getCallingAccount();

        // Verify parameters
        VolumeVO volume = _volsDao.findById(volumeId);
        if (volume == null) {
            throw new InvalidParameterValueException("Failed to list snapshot schedule, unable to find a volume with id " + volumeId);
        }

        if (account != null) {
            long volAcctId = volume.getAccountId();
            if (_accountMgr.isAdmin(account.getId())) {
                Account userAccount = _accountDao.findById(Long.valueOf(volAcctId));
                if (!_domainDao.isChildDomain(account.getDomainId(), userAccount.getDomainId())) {
                    throw new PermissionDeniedException("Unable to list snapshot schedule for volume " + volumeId + ", permission denied.");
                }
            } else if (account.getId() != volAcctId) {
                throw new PermissionDeniedException("Unable to list snapshot schedule, account " + account.getAccountName() + " does not own volume id " + volAcctId);
            }
        }

        // List only future schedules, not past ones.
        List<SnapshotScheduleVO> snapshotSchedules = new ArrayList<SnapshotScheduleVO>();
        if (policyId == null) {
            List<SnapshotPolicyVO> policyInstances = listPoliciesforVolume(volumeId);
            for (SnapshotPolicyVO policyInstance : policyInstances) {
                SnapshotScheduleVO snapshotSchedule = _snapshotScheduleDao.getCurrentSchedule(volumeId, policyInstance.getId(), false);
                snapshotSchedules.add(snapshotSchedule);
            }
        } else {
            snapshotSchedules.add(_snapshotScheduleDao.getCurrentSchedule(volumeId, policyId, false));
        }
        return snapshotSchedules;
    }

    protected SnapshotPolicyVO resolveSnapshotPolicy(Long policyId, VolumeInfo volume) {
        if (policyId == null || policyId == Snapshot.MANUAL_POLICY_ID || policyId == Snapshot.INTERNAL_POLICY_ID) {
            return null;
        }
        SnapshotPolicyVO policy = policyId > 0 ? _snapshotPolicyDao.findById(policyId) : null;
        if (policy == null || policy.getVolumeId() != volume.getId()
                || policy.getAccountId() != volume.getAccountId() || policy.getDomainId() != volume.getDomainId()) {
            throw new InvalidParameterValueException("Snapshot policy is unavailable for the source volume");
        }
        if (getSnapshotType(DateUtil.getIntervalType(policy.getInterval())) == null) {
            throw new InvalidParameterValueException("Unsupported snapshot policy interval");
        }
        return policy;
    }

    protected Type getSnapshotType(Long policyId, SnapshotPolicyVO policy) {
        if (policy != null) {
            return getSnapshotType(DateUtil.getIntervalType(policy.getInterval()));
        }
        return policyId != null && policyId == Snapshot.INTERNAL_POLICY_ID ? Type.INTERNAL : Type.MANUAL;
    }

    protected void recordSnapshotCreationSource(SnapshotVO snapshot, Type type, SnapshotPolicyVO policy) {
        snapshotDetailsDao.addDetail(snapshot.getId(), "snapshot.creation.intent", policy == null ? type.name() : "POLICY", false);
        if (policy != null) {
            // Keep policy provenance after policy/schedule/job expiration. These are not user-editable tags.
            snapshotDetailsDao.addDetail(snapshot.getId(), "snapshot.policy.id", String.valueOf(policy.getId()), false);
            snapshotDetailsDao.addDetail(snapshot.getId(), "snapshot.policy.uuid", policy.getUuid(), false);
            snapshotDetailsDao.addDetail(snapshot.getId(), "snapshot.policy.interval", type.name(), false);
        }
    }

    private Type getSnapshotType(IntervalType intvType) {
        if (IntervalType.HOURLY.equals(intvType)) {
            return Type.HOURLY;
        } else if (IntervalType.DAILY.equals(intvType)) {
            return Type.DAILY;
        } else if (IntervalType.WEEKLY.equals(intvType)) {
            return Type.WEEKLY;
        } else if (IntervalType.MONTHLY.equals(intvType)) {
            return Type.MONTHLY;
        }
        return null;
    }

    private boolean hostSupportsSnapsthotForVolume(HostVO host, VolumeInfo volume, boolean isFromVmSnapshot) {
        if (host.getHypervisorType() != HypervisorType.KVM) {
            return true;
        }

        //Turn off snapshot by default for KVM if the volume attached to vm that is not in the Stopped/Destroyed state,
        //unless it is set in the global flag
        Long vmId = volume.getInstanceId();
        if (vmId != null) {
            VMInstanceVO vm = _vmDao.findById(vmId);
            if (vm.getState() != VirtualMachine.State.Stopped && vm.getState() != VirtualMachine.State.Destroyed) {
                boolean snapshotEnabled = KVMSnapshotEnabled.value();
                if (!snapshotEnabled && !isFromVmSnapshot) {
                    logger.debug("Snapshot is not supported on host " + host + " for the volume " + volume + " attached to the vm " + vm);
                    return false;
                }
            }
        }

        // Determine host capabilities
        String caps = host.getCapabilities();

        if (caps != null) {
            String[] tokens = caps.split(",");
            for (String token : tokens) {
                if (token.contains("snapshot")) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean supportedByHypervisor(VolumeInfo volume, boolean isFromVmSnapshot) {
        HypervisorType hypervisorType;
        StoragePoolVO storagePool = _storagePoolDao.findById(volume.getDataStore().getId());
        ScopeType scope = storagePool.getScope();
        if (scope.equals(ScopeType.ZONE)) {
            hypervisorType = storagePool.getHypervisor();
        } else {
            hypervisorType = volume.getHypervisorType();
        }

        if (hypervisorType.equals(HypervisorType.Ovm)) {
            throw new InvalidParameterValueException("Ovm won't support taking snapshot");
        }

        if (hypervisorType.equals(HypervisorType.KVM)) {
            List<HostVO> hosts = null;
            if (scope.equals(ScopeType.CLUSTER)) {
                ClusterVO cluster = _clusterDao.findById(storagePool.getClusterId());
                hosts = _resourceMgr.listAllHostsInCluster(cluster.getId());
            } else if (scope.equals(ScopeType.ZONE)) {
                hosts = _resourceMgr.listAllUpAndEnabledHostsInOneZoneByHypervisor(hypervisorType, volume.getDataCenterId());
            }
            if (hosts != null && !hosts.isEmpty()) {
                HostVO host = hosts.get(0);
                if (!hostSupportsSnapsthotForVolume(host, volume, isFromVmSnapshot)) {
                    throw new CloudRuntimeException(
                            "KVM Snapshot is not supported for Running VMs. It is disabled by default due to a possible volume corruption in certain cases. To enable it set global settings kvm.snapshot.enabled to True. See the documentation for more details.");
                }
            }
        }

        // if volume is attached to a vm in destroyed or expunging state; disallow
        if (volume.getInstanceId() != null) {
            UserVmVO userVm = _vmDao.findById(volume.getInstanceId());
            if (userVm != null) {
                if (userVm.getState().equals(State.Destroyed) || userVm.getState().equals(State.Expunging)) {
                    throw new CloudRuntimeException(String.format("Creating snapshot failed due to volume: %s is associated with vm: %s is in %s state", volume, userVm, userVm.getState().toString()));
                }

                if (userVm.getHypervisorType() == HypervisorType.VMware || userVm.getHypervisorType() == HypervisorType.KVM) {
                    List<SnapshotVO> activeSnapshots = _snapshotDao.listByInstanceId(volume.getInstanceId(), Snapshot.State.Creating, Snapshot.State.CreatedOnPrimary,
                            Snapshot.State.BackingUp);
                    if (activeSnapshots.size() > 0) {
                        throw new InvalidParameterValueException("There is other active snapshot tasks on the instance to which the volume is attached, please try again later");
                    }
                }

                List<VMSnapshotVO> activeVMSnapshots = _vmSnapshotDao.listByInstanceId(userVm.getId(), VMSnapshot.State.Creating, VMSnapshot.State.Reverting,
                        VMSnapshot.State.Expunging);
                if (activeVMSnapshots.size() > 0) {
                    throw new CloudRuntimeException("There is other active Instance Snapshot tasks on the Instance to which the volume is attached, please try again later");
                }
            }
        }

        return true;
    }

    @Override
    @DB
    public SnapshotInfo takeSnapshot(VolumeInfo volume) throws ResourceAllocationException {
        try (var ft = ftctlLifecyclePolicy.enterVolumeOperation(volume.getId(), null, "take a snapshot of")) {
            return takeVolumeSnapshot(volume);
        }
    }

    private SnapshotInfo takeVolumeSnapshot(VolumeInfo volume) throws ResourceAllocationException {
        CreateSnapshotPayload payload = (CreateSnapshotPayload)volume.getpayload();

        Long snapshotId = payload.getSnapshotId();
        Account snapshotOwner = payload.getAccount();

        boolean backup = payload.getBackup();
        SnapshotInfo snapshot = snapshotFactory.getSnapshot(snapshotId, volume.getDataStore());
        StoragePool storagePool = _storagePoolDao.findById(volume.getPoolId());

        Long clusterId = hostDao.findClusterIdByVolumeInfo(volume);

        boolean isKvmAndFileBasedStorage = isHypervisorKvmAndFileBasedStorage(volume, storagePool);
        boolean backupSnapToSecondary = isBackupSnapshotToSecondaryForZone(volume.getDataCenterId());

        StoragePoolType poolType = volume.getStoragePoolType();

        if (isKvmAndFileBasedStorage && backupSnapToSecondary) {
            DataStore imageStore = snapshotSrv.findSnapshotImageStore(snapshot);
            if (imageStore == null) {
                throw new CloudRuntimeException(String.format("Could not find any secondary storage to allocate snapshot [%s].", snapshot));
            }
            snapshot.setImageStore(imageStore);
        }

        updateSnapshotPayload(volume.getPoolId(), payload, isKvmAndFileBasedStorage, poolType, clusterId);

        snapshot.addPayload(payload);
        boolean admitted = false;
        try (var drGuard = DrVolumeOperationGuard.enterUserSnapshot(volume.getId(), Operation.SNAPSHOT, null)) {
            admitted = true;
            SnapshotStrategy snapshotStrategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, SnapshotOperation.TAKE);

            if (snapshotStrategy == null) {
                _snapshotDao.remove(snapshotId);
                logger.debug("No strategy found for creation of snapshot [{}], removing its record from the database.", snapshot);
                throw new UnsupportedOperationException(String.format("Unable to find a snapshot strategy to create snapshot [%s] of volume [%s]. Please check the logs.",
                        snapshot.getSnapshotVO(), volume.getUuid()));
            }

            SnapshotInfo snapshotOnPrimary = snapshotStrategy.takeSnapshot(snapshot);
            // 백업을 위한 API인 경우 2차 스토리지에 백업하지 않도록 추가
            if (!backup) {
                if (backupSnapToSecondary) {
                    if (!isKvmAndFileBasedStorage) {
                        backupSnapshotToSecondary(payload.getAsyncBackup(), snapshotStrategy, snapshotOnPrimary, payload.getZoneIds(), payload.getStoragePoolIds());
                        if (!payload.getAsyncBackup() && ClvmPoolManager.isClvmPoolType(storagePool.getPoolType())) {
                            _snapshotStoreDao.removeBySnapshotStore(snapshotId, snapshotOnPrimary.getDataStore().getId(), snapshotOnPrimary.getDataStore().getRole());
                        }
                    } else {
                        postSnapshotDirectlyToSecondary(snapshot, snapshotOnPrimary, snapshotId);
                    }
                } else {
                    logger.debug("Skipping backup of snapshot [{}] to secondary due to configuration [{}].", snapshotOnPrimary.getUuid(), SnapshotInfo.BackupSnapshotAfterTakingSnapshot.key());

                    if (CollectionUtils.isNotEmpty(payload.getStoragePoolIds()) && payload.getAsyncBackup()) {
                        snapshotStrategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, SnapshotOperation.COPY);
                        if (snapshotStrategy != null) {
                            backupSnapshotExecutor.schedule(new BackupSnapshotTask(snapshotOnPrimary, snapshotBackupRetries - 1, snapshotStrategy, payload.getZoneIds(), payload.getStoragePoolIds()), 0, TimeUnit.SECONDS);
                        }
                    }
                    snapshotOnPrimary.markBackedUp();
                }
            } else {
                logger.debug("Skipping backup of snapshot [{}] to secondary due to configuration [{}].", snapshotOnPrimary.getUuid(), SnapshotInfo.BackupSnapshotAfterTakingSnapshot.key());

                if (CollectionUtils.isNotEmpty(payload.getStoragePoolIds()) && payload.getAsyncBackup()) {
                    snapshotStrategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, SnapshotOperation.COPY);
                    if (snapshotStrategy != null) {
                        backupSnapshotExecutor.schedule(new BackupSnapshotTask(snapshotOnPrimary, snapshotBackupRetries - 1, snapshotStrategy, payload.getZoneIds(), payload.getStoragePoolIds()), 0, TimeUnit.SECONDS);
                    }
                }
                snapshotOnPrimary.markBackedUp();
            }

            try {
                postCreateSnapshot(volume.getId(), snapshotId, payload.getSnapshotPolicyId(), clusterId);
                snapshotZoneDao.addSnapshotToZone(snapshotId, snapshot.getDataCenterId());

                DataStoreRole dataStoreRole;
                if (payload.getAsyncBackup() && backupSnapToSecondary && !isKvmAndFileBasedStorage) {
                    dataStoreRole = DataStoreRole.Primary;
                } else {
                    dataStoreRole = backupSnapToSecondary ? snapshotHelper.getDataStoreRole(snapshot) : DataStoreRole.Primary;
                }

                List<SnapshotDataStoreVO> snapshotStoreRefs = _snapshotStoreDao.listReadyBySnapshot(snapshotId, dataStoreRole);
                if (CollectionUtils.isEmpty(snapshotStoreRefs)) {
                    throw new CloudRuntimeException(String.format("Could not find snapshot %s on [%s]", snapshot.getSnapshotVO(), snapshot.getLocationType()));
                }
                SnapshotDataStoreVO snapshotStoreRef = snapshotStoreRefs.get(0);
                SnapshotVO snapInstance = _snapshotDao.findById(snapshot.getId());
                if (snapInstance == null || snapInstance.getSnapshotType() != Type.INTERNAL.ordinal()) {
                    UsageEventUtils.publishUsageEvent(EventTypes.EVENT_SNAPSHOT_CREATE, snapshot.getAccountId(), snapshot.getDataCenterId(), snapshotId, snapshot.getName(), null, null,
                            snapshotStoreRef.getPhysicalSize(), volume.getSize(), snapshot.getClass().getName(), snapshot.getUuid());
                }

                ResourceType storeResourceType = dataStoreRole == DataStoreRole.Image ? ResourceType.secondary_storage : ResourceType.primary_storage;
                // Correct the resource count of snapshot in case of delta snapshots.
                _resourceLimitMgr.decrementResourceCount(snapshotOwner.getId(), storeResourceType, new Long(volume.getSize() - snapshotStoreRef.getPhysicalSize()));

                if (!payload.getAsyncBackup()) {
                    if (backupSnapToSecondary) {
                        copyNewSnapshotToZones(snapshotId, snapshot.getDataCenterId(), payload.getZoneIds());
                    }
                    if (CollectionUtils.isNotEmpty(payload.getStoragePoolIds())) {
                        copyNewSnapshotToZonesOnPrimary(payload, snapshot);
                    }

                }
            } catch (Exception e) {
                logger.debug("post process snapshot failed", e);
            }
        } catch (CloudRuntimeException | UnsupportedOperationException cre) {
            if (!admitted) {
                discardRejectedSnapshotAllocation(snapshotId);
            }
            if (logger.isDebugEnabled()) {
                logger.debug("Failed to create snapshot - " + cre.getLocalizedMessage());
            }
            ResourceType storeResourceType = getStoreResourceType(volume.getDataCenterId(), payload.getLocationType());
            _resourceLimitMgr.decrementResourceCount(snapshotOwner.getId(), ResourceType.snapshot);
            _resourceLimitMgr.decrementResourceCount(snapshotOwner.getId(), storeResourceType, new Long(volume.getSize()));
            throw cre;
        } catch (Exception e) {
            if (!admitted) {
                discardRejectedSnapshotAllocation(snapshotId);
            }
            if (logger.isDebugEnabled()) {
                logger.debug("Failed to create snapshot", e);
            }
            ResourceType storeResourceType = getStoreResourceType(volume.getDataCenterId(), payload.getLocationType());
            _resourceLimitMgr.decrementResourceCount(snapshotOwner.getId(), ResourceType.snapshot);
            _resourceLimitMgr.decrementResourceCount(snapshotOwner.getId(), storeResourceType, new Long(volume.getSize()));
            throw new CloudRuntimeException("Failed to create snapshot", e);
        }
        return snapshot;
    }

    private void discardRejectedSnapshotAllocation(long snapshotId) {
        SnapshotVO allocated = _snapshotDao.findById(snapshotId);
        if (allocated != null && allocated.getState() == Snapshot.State.Allocated
                && _snapshotStoreDao.listBySnapshotId(snapshotId).isEmpty()) {
            _snapshotDao.remove(snapshotId);
        }
    }

    private void postSnapshotDirectlyToSecondary(SnapshotInfo snapshot, SnapshotInfo snapshotOnPrimary, Long snapshotId) {
        logger.debug("{} was directly copied to secondary storage because the hypervisor is KVM, the primary storage is file-based and the [{}] configuration" +
                " is set to true.", snapshot.getSnapshotVO().toString(), SnapshotInfo.BackupSnapshotAfterTakingSnapshot);

        SnapshotDataStoreVO snapshotStore = _snapshotStoreDao.findBySnapshotIdAndDataStoreRoleAndState(snapshotId, DataStoreRole.Image, ObjectInDataStoreStateMachine.State.Allocated);

        snapshotStore.setInstallPath(snapshotOnPrimary.getPath());
        snapshotStore.setState(ObjectInDataStoreStateMachine.State.Ready);

        _snapshotStoreDao.update(snapshotStore.getId(), snapshotStore);

        snapshotOnPrimary.markBackedUp();
        _snapshotStoreDao.removeBySnapshotStore(snapshotId, snapshotOnPrimary.getDataStore().getId(), snapshotOnPrimary.getDataStore().getRole());
        snapshotDetailsDao.removeDetail(snapshotOnPrimary.getId(), AsyncJob.Constants.MS_ID);
    }

    @Override
    public boolean isHypervisorKvmAndFileBasedStorage(VolumeInfo volumeInfo, StoragePool storagePool) {
        Set<StoragePoolType> fileBasedStores = Set.of(Storage.StoragePoolType.SharedMountPoint, Storage.StoragePoolType.NetworkFilesystem, Storage.StoragePoolType.Filesystem);
        return volumeInfo.getHypervisorType() == HypervisorType.KVM && fileBasedStores.contains(storagePool.getPoolType());
    }

    private void copyNewSnapshotToZonesOnPrimary(CreateSnapshotPayload payload, SnapshotInfo snapshot) {
        SnapshotStrategy snapshotStrategy;
        snapshotStrategy = _storageStrategyFactory.getSnapshotStrategy(snapshot, SnapshotOperation.COPY);
        if (snapshotStrategy != null) {
            for (Long storagePoolId : payload.getStoragePoolIds()) {
                copySnapshotOnPool(snapshot, snapshotStrategy, storagePoolId);
            }
        } else {
            logger.info("Unable to find snapshot strategy to handle the copy of a snapshot with id " + snapshot.getUuid());
        }
    }

    private boolean copySnapshotOnPool(SnapshotInfo snapshot, SnapshotStrategy snapshotStrategy, Long storagePoolId) {
        DataStore store = dataStoreMgr.getDataStore(storagePoolId, DataStoreRole.Primary);
        SnapshotInfo snapshotOnStore =  (SnapshotInfo) store.create(snapshot);

        try {
            AsyncCallFuture<SnapshotResult> future = snapshotSrv.copySnapshot(snapshot, snapshotOnStore, snapshotStrategy);
            SnapshotResult result = future.get();
            if (result.isFailed()) {
                logger.debug(String.format("Copy snapshot ID: %d failed for primary storage %s: %s", snapshot.getSnapshotId(), storagePoolId, result.getResult()));
                return false;
            }
            snapshotZoneDao.addSnapshotToZone(snapshot.getId(), snapshotOnStore.getDataCenterId());
            _resourceLimitMgr.incrementResourceCount(CallContext.current().getCallingUserId(), ResourceType.primary_storage, snapshot.getSize());
            if (CallContext.current().getCallingUserId() != Account.ACCOUNT_ID_SYSTEM) {
                SnapshotVO snapshotVO = _snapshotDao.findByIdIncludingRemoved(snapshot.getSnapshotId());
                UsageEventUtils.publishUsageEvent(EventTypes.EVENT_SNAPSHOT_COPY, CallContext.current().getCallingAccountId(), snapshotOnStore.getDataCenterId(), snapshotVO.getId(), null, null, null, snapshotVO.getSize(),
                        snapshotVO.getSize(), snapshotVO.getClass().getName(), snapshotVO.getUuid());
            }
        } catch (InterruptedException | ExecutionException e) {
            throw new RuntimeException("Could not copy the snapshot to another pool", e);
        }
        return true;
    }

    protected void backupSnapshotToSecondary(boolean asyncBackup, SnapshotStrategy snapshotStrategy, SnapshotInfo snapshotOnPrimary, List<Long> zoneIds, List<Long> poolIds) {
        if (asyncBackup) {
            backupSnapshotExecutor.schedule(new BackupSnapshotTask(snapshotOnPrimary, snapshotBackupRetries - 1, snapshotStrategy, zoneIds, poolIds), 0, TimeUnit.SECONDS);
        } else {
            SnapshotInfo backedUpSnapshot = snapshotStrategy.backupSnapshot(snapshotOnPrimary);
            if (backedUpSnapshot != null) {
                snapshotStrategy.postSnapshotCreation(snapshotOnPrimary);
            }
        }
    }

    protected class BackupSnapshotTask extends ManagedContextRunnable {
        SnapshotInfo snapshotOnPrimary;
        int attempts;
        SnapshotStrategy snapshotStrategy;

        List<Long> zoneIds;
        List<Long> poolIds;

        public BackupSnapshotTask(SnapshotInfo snapshot, int maxRetries, SnapshotStrategy strategy, List<Long> zoneIds, List<Long> poolIds) {
            snapshotOnPrimary = snapshot;
            attempts = maxRetries;
            snapshotStrategy = strategy;
            this.zoneIds = zoneIds;
            this.poolIds = poolIds;
        }

        @Override
        protected void runInContext() {
            try {
                logger.debug("Value of attempts is " + (snapshotBackupRetries - attempts));
                if (Boolean.TRUE.equals(SnapshotInfo.BackupSnapshotAfterTakingSnapshot.value()) && CollectionUtils.isEmpty(poolIds)) {
                    SnapshotInfo backupedSnapshot = snapshotStrategy.backupSnapshot(snapshotOnPrimary);

                    if (backupedSnapshot != null) {
                        snapshotStrategy.postSnapshotCreation(snapshotOnPrimary);
                        removeClvmPrimarySnapshotStoreRefIfNeeded(snapshotOnPrimary);
                        copyNewSnapshotToZones(snapshotOnPrimary.getId(), snapshotOnPrimary.getDataCenterId(), zoneIds);
                    }
                }

                if (CollectionUtils.isNotEmpty(poolIds)) {
                    for (Long poolId: poolIds) {
                        copySnapshotOnPool(snapshotOnPrimary, snapshotStrategy, poolId);
                    }
                }
            } catch (final Exception e) {
                if (attempts >= 0) {
                    logger.debug("Backing up of snapshot failed, for snapshot {}, left with {} more attempts", snapshotOnPrimary, attempts);
                    backupSnapshotExecutor.schedule(new BackupSnapshotTask(snapshotOnPrimary, --attempts, snapshotStrategy, zoneIds, poolIds), snapshotBackupRetryInterval, TimeUnit.SECONDS);
                } else {
                    logger.debug("Done with {} attempts in  backing up of snapshot {}", snapshotBackupRetries, snapshotOnPrimary.getSnapshotVO());
                    snapshotSrv.cleanupOnSnapshotBackupFailure(snapshotOnPrimary);
                }
            }
        }

        private void decriseBackupSnapshotAttempts() {
            if (attempts >= 0) {
                logger.debug("Backing up of snapshot failed, for snapshot {}, left with {} more attempts", snapshotOnPrimary, attempts);
                backupSnapshotExecutor.schedule(new BackupSnapshotTask(snapshotOnPrimary, --attempts, snapshotStrategy, zoneIds, poolIds), snapshotBackupRetryInterval, TimeUnit.SECONDS);
            } else {
                logger.debug("Done with {} attempts in  backing up of snapshot {}", snapshotBackupRetries, snapshotOnPrimary.getSnapshotVO());
                snapshotSrv.cleanupOnSnapshotBackupFailure(snapshotOnPrimary);
            }
        }
    }

    void removeClvmPrimarySnapshotStoreRefIfNeeded(SnapshotInfo snapshotOnPrimary) {
        DataStore dataStore = snapshotOnPrimary.getDataStore();
        StoragePoolVO pool = _storagePoolDao.findById(dataStore.getId());
        if (pool != null && ClvmPoolManager.isClvmPoolType(pool.getPoolType())) {
            _snapshotStoreDao.removeBySnapshotStore(snapshotOnPrimary.getId(), dataStore.getId(), dataStore.getRole());
        }
    }

    private void updateSnapshotPayload(long storagePoolId, CreateSnapshotPayload payload, boolean isKvmAndFileBasedStorage, StoragePoolType poolType, Long clusterId) {
        StoragePoolVO storagePoolVO = _storagePoolDao.findById(storagePoolId);

        if (storagePoolVO.isManaged()) {
            Snapshot.LocationType locationType = payload.getLocationType();

            if (locationType == null) {
                payload.setLocationType(Snapshot.LocationType.PRIMARY);
            }
        } else {
            payload.setLocationType(null);
        }

        if (isKvmAndFileBasedStorage && kvmIncrementalSnapshot.valueIn(clusterId)) {
            payload.setKvmIncrementalSnapshot(true);
        }
    }

    @Override
    public boolean configure(String name, Map<String, Object> params) throws ConfigurationException {

        String value = _configDao.getValue(Config.BackupSnapshotWait.toString());

        Type.HOURLY.setMax(SnapshotHourlyMax.value());
        Type.DAILY.setMax(SnapshotDailyMax.value());
        Type.WEEKLY.setMax(SnapshotWeeklyMax.value());
        Type.MONTHLY.setMax(SnapshotMonthlyMax.value());
        _totalRetries = NumbersUtil.parseInt(_configDao.getValue("total.retries"), 4);
        _pauseInterval = 2 * NumbersUtil.parseInt(_configDao.getValue("ping.interval"), 60);

        snapshotBackupRetries = BackupRetryAttempts.value();
        snapshotBackupRetryInterval = BackupRetryInterval.value();
        backupSnapshotExecutor = Executors.newScheduledThreadPool(10, new NamedThreadFactory("BackupSnapshotTask"));
        logger.info("Snapshot Manager is configured.");

        return true;
    }

    @Override
    public boolean start() {
        //destroy snapshots in destroying state
        List<SnapshotVO> snapshots = _snapshotDao.listAllByStatus(Snapshot.State.Destroying);
        for (SnapshotVO snapshotVO : snapshots) {
            try {
                if (!deleteSnapshot(snapshotVO.getId(), null)) {
                    logger.debug("Failed to delete snapshot in destroying state: {}", snapshotVO);
                }
            } catch (Exception e) {
                logger.debug("Failed to delete snapshot in destroying state: {}", snapshotVO);
            }
        }
        cleanupOrphanSnapshotPolicies();

        return true;
    }

    private void cleanupOrphanSnapshotPolicies() {
        List<SnapshotPolicyVO> policies = _snapshotPolicyDao.listActivePolicies();
        if (CollectionUtils.isEmpty(policies)) {
            return;
        }
        for (SnapshotPolicyVO policy : policies) {
            VolumeVO volume = _volsDao.findByIdIncludingRemoved(policy.getVolumeId());
            if (volume == null || volume.getState() == Volume.State.Expunged) {
                logger.info("Removing orphan snapshot policy {} for non-existent volume {}", policy.getId(), policy.getVolumeId());
                deletePolicy(policy.getId());
            }
        }
    }

    @Override
    public boolean stop() {
        backupSnapshotExecutor.shutdown();
        return true;
    }

    @Override
    public boolean deleteSnapshotPolicies(DeleteSnapshotPoliciesCmd cmd) {
        Long policyId = cmd.getId();
        List<Long> policyIds = cmd.getIds();

        if ((policyId == null) && (policyIds == null)) {
            throw new InvalidParameterValueException("No policy id (or list of ids) specified.");
        }

        if (policyIds == null) {
            policyIds = new ArrayList<Long>();
            policyIds.add(policyId);
        } else if (policyIds.size() <= 0) {
            // Not even sure how this is even possible
            throw new InvalidParameterValueException("There are no policy ids");
        }

        if (policyIds.contains(Snapshot.MANUAL_POLICY_ID)) {
            throw new InvalidParameterValueException("Invalid Policy id given: " + Snapshot.MANUAL_POLICY_ID);
        }

        for (Long policy : policyIds) {
            SnapshotPolicyVO snapshotPolicyVO = _snapshotPolicyDao.findById(policy);
            if (snapshotPolicyVO == null) {
                throw new InvalidParameterValueException("Policy id given: " + policy + " does not exist");
            }
            VolumeVO volume = _volsDao.findByIdIncludingRemoved(snapshotPolicyVO.getVolumeId());
            if (volume == null) {
                throw new InvalidParameterValueException("Policy id given: " + policy + " does not belong to a valid volume");
            }

            _accountMgr.checkAccess(CallContext.current().getCallingAccount(), null, true, volume);
        }

        for (Long pId : policyIds) {
            if (!deletePolicy(pId)) {
                logger.warn("Failed to delete snapshot policy with Id: " + policyId);
                return false;
            }
        }

        return true;
    }

    @Override
    public boolean canOperateOnVolume(Volume volume) {
        List<SnapshotVO> snapshots = _snapshotDao.listByStatus(volume.getId(), Snapshot.State.Creating, Snapshot.State.CreatedOnPrimary, Snapshot.State.BackingUp);
        if (snapshots.size() > 0) {
            return false;
        }
        return true;
    }

    @Override
    public boolean backedUpSnapshotsExistsForVolume(Volume volume) {
        List<SnapshotVO> snapshots = _snapshotDao.listByStatus(volume.getId(), Snapshot.State.BackedUp);
        if (snapshots.size() > 0) {
            return true;
        }
        return false;
    }

    @Override
    public void cleanupSnapshotsByVolume(Long volumeId) {
        List<SnapshotInfo> infos = snapshotFactory.getSnapshotsForVolumeAndStoreRole(volumeId, DataStoreRole.Primary);
        for (SnapshotInfo info : infos) {
            try {
                if (info != null) {
                    snapshotSrv.deleteSnapshot(info);
                }
            } catch (CloudRuntimeException e) {
                String msg = String.format("Cleanup of Snapshot %s in primary storage is failed. Ignoring", info);
                logger.warn(msg);
            }
        }
    }

    @Override
    public Snapshot allocSnapshot(Long volumeId, Long policyId, String snapshotName, Snapshot.LocationType locationType) throws ResourceAllocationException {
        return allocSnapshot(volumeId, policyId, snapshotName, locationType, false, null);
    }

    @Override
    public Snapshot allocSnapshot(Long volumeId, Long policyId, String snapshotName, Snapshot.LocationType locationType, Boolean isFromVmSnapshot, List<Long> zoneIds) throws ResourceAllocationException {
        Account caller = CallContext.current().getCallingAccount();
        VolumeInfo volume = volFactory.getVolume(volumeId);
        if (volume == null) { throw new InvalidParameterValueException("SOURCE_VOLUME_UNAVAILABLE: Unable to find snapshot source volume"); }
        // Check ownership before exposing source constraints or allocating anything.
        _accountMgr.checkAccess(caller, null, true, volume);
        ftctlLifecyclePolicy.checkVolumeOperation(volumeId, null, "take a snapshot of");
        DrVolumeOperationGuard.check(volumeId, null,
                Boolean.TRUE.equals(isFromVmSnapshot) ? Operation.VM_SNAPSHOT_EXPORT : Operation.SNAPSHOT);
        validateNoBackupActivityOrHistoryForVolumeSnapshot(volumeId, "create snapshot");
        supportedByHypervisor(volume, isFromVmSnapshot);
        SnapshotPolicyVO policy = resolveSnapshotPolicy(policyId, volume);
        Type snapshotType = getSnapshotType(policyId, policy);
        Account owner = _accountMgr.getAccount(volume.getAccountId());

        ResourceType storeResourceType = getStoreResourceType(volume.getDataCenterId(), locationType);
        // Determine the name for this snapshot
        // Snapshot Name: VMInstancename + volumeName + timeString
        String timeString = DateUtil.getDateDisplayString(DateUtil.GMT_TIMEZONE, new Date(), DateUtil.YYYYMMDD_FORMAT);

        VMInstanceVO vmInstance = _vmDao.findById(volume.getInstanceId());
        String vmDisplayName = "detached";
        if (vmInstance != null) {
            vmDisplayName = vmInstance.getHostName();
        }
        if (snapshotName == null)
            snapshotName = vmDisplayName + "_" + volume.getName() + "_" + timeString;

        HypervisorType hypervisorType = HypervisorType.None;
        StoragePoolVO storagePool = _storagePoolDao.findById(volume.getDataStore().getId());
        if (storagePool.getScope() == ScopeType.ZONE) {
            hypervisorType = storagePool.getHypervisor();

            // at the time being, managed storage only supports XenServer, ESX(i), and KVM (i.e. not Hyper-V), so the VHD file type can be mapped to XenServer
            if (storagePool.isManaged() && HypervisorType.Any.equals(hypervisorType)) {
                if (ImageFormat.VHD.equals(volume.getFormat())) {
                    hypervisorType = HypervisorType.XenServer;
                } else if (ImageFormat.OVA.equals(volume.getFormat())) {
                    hypervisorType = HypervisorType.VMware;
                } else if (ImageFormat.QCOW2.equals(volume.getFormat())) {
                    hypervisorType = HypervisorType.KVM;
                }
            }
        } else {
            hypervisorType = volume.getHypervisorType();
        }

        try (CheckedReservation volumeSnapshotReservation = new CheckedReservation(owner, ResourceType.snapshot, 1L, reservationDao, _resourceLimitMgr);
             CheckedReservation storageReservation = new CheckedReservation(owner, storeResourceType, volume.getSize(), reservationDao, _resourceLimitMgr)) {
            SnapshotVO snapshotVO = new SnapshotVO(volume.getDataCenterId(), volume.getAccountId(), volume.getDomainId(), volume.getId(), volume.getDiskOfferingId(), snapshotName,
                    (short)snapshotType.ordinal(), snapshotType.name(), volume.getSize(), volume.getMinIops(), volume.getMaxIops(), hypervisorType, locationType);

            SnapshotVO snapshot = _snapshotDao.persist(snapshotVO);
            if (snapshot == null) {
                throw new CloudRuntimeException(String.format("Failed to create snapshot for volume: %s", volume));
            }
            recordSnapshotCreationSource(snapshot, snapshotType, policy);
            creationSourceService.captureSnapshot(snapshot, volume);
            CallContext.current().putContextParameter(Snapshot.class, snapshot.getUuid());
            _resourceLimitMgr.incrementResourceCount(volume.getAccountId(), ResourceType.snapshot);
            _resourceLimitMgr.incrementResourceCount(volume.getAccountId(), storeResourceType, volume.getSize());
            return snapshot;
        } catch (ResourceAllocationException e) {
            if (snapshotType != Type.MANUAL) {
                String msg = String.format("Snapshot resource limit exceeded for account id : %s. Failed to create recurring snapshots", owner.getId());
                logger.warn(msg);
                _alertMgr.sendAlert(AlertManager.AlertType.ALERT_TYPE_UPDATE_RESOURCE_COUNT, 0L, 0L, msg, msg + ". Please, use updateResourceLimit to increase the limit");
            }
            throw e;
        }
    }

    @Override
    public void markVolumeSnapshotsAsDestroyed(Volume volume) {
        List<SnapshotVO> snapshots = _snapshotDao.listByVolumeId(volume.getId());
        for (SnapshotVO snapshot: snapshots) {
            List<SnapshotDataStoreVO> snapshotDataStoreVOs = _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshot.getId());
            if (CollectionUtils.isEmpty(snapshotDataStoreVOs)) {
                snapshot.setState(Snapshot.State.Destroyed);
                _snapshotDao.update(snapshot.getId(), snapshot);
            }
        }
    }

    private boolean checkAndProcessSnapshotAlreadyExistInStore(long snapshotId, DataStore dstSecStore) {
        SnapshotDataStoreVO dstSnapshotStore = _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, dstSecStore.getId(), snapshotId);
        if (dstSnapshotStore == null) {
            return false;
        }
        if (dstSnapshotStore.getState() == ObjectInDataStoreStateMachine.State.Ready) {
            if (!dstSnapshotStore.isDisplay()) {
                logger.debug("Snapshot ID: {} is in ready state on image store: {}, marking it displayable for view", snapshotId, dstSecStore);
                dstSnapshotStore.setDisplay(true);
                _snapshotStoreDao.update(dstSnapshotStore.getId(), dstSnapshotStore);
            }
            return true; // already downloaded on this image store
        }

        if (ObjectInDataStoreStateMachine.State.Hidden.equals(dstSnapshotStore.getState())) {
            logger.debug("Snapshot [{}] was hidden in secondary storage [{}]. Since the user asked to copy it back. We will put it as ready.", dstSnapshotStore, dstSecStore);
            dstSnapshotStore.setState(ObjectInDataStoreStateMachine.State.Ready);
            dstSnapshotStore.setDisplay(true);
            _snapshotStoreDao.update(dstSnapshotStore.getId(), dstSnapshotStore);
            return true;
        }

        if ((dstSnapshotStore.getDownloadState() != null && List.of(VMTemplateStorageResourceAssoc.Status.ABANDONED,
                VMTemplateStorageResourceAssoc.Status.DOWNLOAD_ERROR,
                VMTemplateStorageResourceAssoc.Status.NOT_DOWNLOADED,
                VMTemplateStorageResourceAssoc.Status.UNKNOWN).contains(dstSnapshotStore.getDownloadState())) ||
                !List.of(ObjectInDataStoreStateMachine.State.Creating,
                        ObjectInDataStoreStateMachine.State.Copying).contains(dstSnapshotStore.getState())) {
            _snapshotStoreDao.removeBySnapshotStore(snapshotId, dstSecStore.getId(), DataStoreRole.Image);
        }
        return false;
    }

    protected void completeSecondarySnapshotCopy(SnapshotDataStoreVO source, DataStore destination, Account account, long zoneId, boolean verify) {
        // No successful Zone/usage bookkeeping may precede the physical image verification.
        long secondaryBytes = source.getSize();
        if (verify) {
            verifySnapshotCopy(_snapshotDao.findByIdIncludingRemoved(source.getSnapshotId()), destination);
            secondaryBytes = _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, destination.getId(), source.getSnapshotId()).getPhysicalSize();
            if (secondaryBytes <= 0) { throw new CloudRuntimeException("Verified snapshot physical size is unavailable"); }
        }
        recordSnapshotCopy(account, source, zoneId, secondaryBytes);
    }

    protected void recordSnapshotCopy(Account account, SnapshotDataStoreVO source, long destinationZoneId, long secondaryBytes) {
        boolean counted = snapshotZoneDao.findByZoneSnapshot(destinationZoneId, source.getSnapshotId()) != null;
        snapshotZoneDao.addSnapshotToZone(source.getSnapshotId(), destinationZoneId);
        // A verification retry replaces the same Zone copy; it must not charge it twice.
        if (counted) { return; }
        _resourceLimitMgr.incrementResourceCount(account.getId(), ResourceType.secondary_storage, secondaryBytes);
        if (account.getId() != Account.ACCOUNT_ID_SYSTEM) {
            SnapshotVO snapshot = _snapshotDao.findByIdIncludingRemoved(source.getSnapshotId());
            UsageEventUtils.publishUsageEvent(EventTypes.EVENT_SNAPSHOT_COPY, account.getId(), destinationZoneId, snapshot.getId(), null, null, null,
                    secondaryBytes, snapshot.getSize(), snapshot.getClass().getName(), snapshot.getUuid());
        }
    }

    @DB
    private boolean copySnapshotToZone(SnapshotDataStoreVO snapshotDataStoreVO, DataStore srcSecStore,
                                       DataCenterVO dstZone, DataStore dstSecStore, Account account, boolean kvmIncrementalSnapshot, boolean shouldCheckResourceLimits, boolean verifySecondaryCopy)
            throws ResourceAllocationException {
        final long snapshotId = snapshotDataStoreVO.getSnapshotId();
        final long dstZoneId = dstZone.getId();
        if (checkAndProcessSnapshotAlreadyExistInStore(snapshotId, dstSecStore)) {
            if (verifySecondaryCopy) { verifySnapshotCopy(_snapshotDao.findByIdIncludingRemoved(snapshotId), dstSecStore); }
            return true;
        }
        // Resource limit checks are not performed here at the moment, but they were added in case this method is used
        // in the future to copy a standalone snapshot
        long requiredSecondaryStorageSpace = shouldCheckResourceLimits ? snapshotDataStoreVO.getSize() : 0L;
        try (CheckedReservation secondaryStorageReservation = new CheckedReservation(account, ResourceType.secondary_storage, requiredSecondaryStorageSpace, reservationDao, _resourceLimitMgr)) {
            // snapshotId may refer to ID of a removed parent snapshot
            SnapshotInfo snapshotOnSecondary = snapshotFactory.getSnapshot(snapshotId, srcSecStore);
            if (kvmIncrementalSnapshot) {
                snapshotOnSecondary = snapshotHelper.convertSnapshotIfNeeded(snapshotOnSecondary);
            }
            String copyUrl = null;
            try {
                AsyncCallFuture<CreateCmdResult> future = snapshotSrv.queryCopySnapshot(snapshotOnSecondary);
                CreateCmdResult result = future.get();
                if (!result.isFailed()) {
                    copyUrl = result.getPath();
                }
            } catch (InterruptedException | ExecutionException | ResourceUnavailableException ex) {
                logger.error("Failed to prepare URL for copy for snapshot ID: {} on store: {}", snapshotId, srcSecStore, ex);
            }
            if (StringUtils.isEmpty(copyUrl)) {
                logger.error("Unable to prepare URL for copy for snapshot ID: {} on store: {}", snapshotId, srcSecStore);
                return false;
            }
            logger.debug(String.format("Copying snapshot ID: %d to destination zones using download URL: %s", snapshotId, copyUrl));
            try {
                AsyncCallFuture<SnapshotResult> future = snapshotSrv.copySnapshot(snapshotOnSecondary, copyUrl, dstSecStore);
                SnapshotResult result = future.get();
                if (result.isFailed()) {
                    logger.debug("Copy snapshot ID: {} failed for image store {}: {}", snapshotId, dstSecStore, result.getResult());
                    return false;
                }
                completeSecondarySnapshotCopy(snapshotDataStoreVO, dstSecStore, account, dstZoneId, verifySecondaryCopy);
                if (kvmIncrementalSnapshot) {
                    ((ImageStoreEntity) srcSecStore).deleteExtractUrl(snapshotOnSecondary.getPath(), copyUrl, Upload.Type.SNAPSHOT);
                }

                return true;
            } catch (InterruptedException | ExecutionException | ResourceUnavailableException ex) {
                logger.debug("Failed to copy snapshot ID: {} to image store: {}", snapshotId, dstSecStore);
            }
            return false;
        }
    }

    @DB
    private boolean copySnapshotChainToZone(SnapshotVO snapshotVO, DataStore srcSecStore, DataCenterVO destZone, Account account)
            throws StorageUnavailableException, ResourceAllocationException {
        return copySnapshotChainToZone(snapshotVO, srcSecStore, destZone, account, null);
    }

    private boolean copySnapshotChainToZone(SnapshotVO snapshotVO, DataStore srcSecStore, DataCenterVO destZone, Account account, DataStore plannedStore)
            throws StorageUnavailableException, ResourceAllocationException {
        final long snapshotId = snapshotVO.getId();
        final long destZoneId = destZone.getId();
        SnapshotDataStoreVO currentSnap = _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, srcSecStore.getId(), snapshotId);;
        List<SnapshotDataStoreVO> snapshotChain = new ArrayList<>();
        long size = 0L;
        DataStore dstSecStore = null;
        boolean kvmIncrementalSnapshot = currentSnap.getKvmCheckpointPath() != null;
        do {
            dstSecStore = getSnapshotZoneImageStore(currentSnap.getSnapshotId(), destZone.getId());
            if (dstSecStore != null) {
                logger.debug("Snapshot {} is already present in secondary storage: {}" +
                        " in zone {} in ready state, don't need to copy any further", snapshotVO, dstSecStore, destZone);
                if (snapshotId == currentSnap.getSnapshotId()) {
                    checkAndProcessSnapshotAlreadyExistInStore(snapshotId, dstSecStore);
                }
                break;
            }
            snapshotChain.add(currentSnap);
            size += currentSnap.getSize();
            currentSnap = currentSnap.getParentSnapshotId() == 0 || kvmIncrementalSnapshot ?
                    null :
                    _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, srcSecStore.getId(), currentSnap.getParentSnapshotId());
        } while (currentSnap != null);
        if (CollectionUtils.isEmpty(snapshotChain)) {
            return true;
        }
        if (dstSecStore == null && plannedStore != null) { dstSecStore = plannedStore; }
        if (dstSecStore == null) {
            // find all eligible image stores for the destination zone
            List<DataStore> dstSecStores = dataStoreMgr.getImageStoresByScopeExcludingReadOnly(new ZoneScope(destZoneId));
            if (CollectionUtils.isEmpty(dstSecStores)) {
                throw new StorageUnavailableException("Destination zone is not ready, no image store associated", DataCenter.class, destZoneId);
            }
            dstSecStore = dataStoreMgr.getImageStoreWithFreeCapacity(dstSecStores);
            if (dstSecStore == null) {
                throw new StorageUnavailableException("Destination zone is not ready, no image store with free capacity", DataCenter.class, destZoneId);
            }
        }
        try  (CheckedReservation secondaryStorageReservation = new CheckedReservation(account, ResourceType.secondary_storage, size, reservationDao, _resourceLimitMgr)) {
            logger.debug("Copying snapshot chain for snapshot ID: {} on secondary store: {} of zone ID: {}", snapshotVO, dstSecStore, destZone);
            Collections.reverse(snapshotChain);
            for (SnapshotDataStoreVO snapshotDataStoreVO : snapshotChain) {
                if (!copySnapshotToZone(snapshotDataStoreVO, srcSecStore, destZone, dstSecStore, account, kvmIncrementalSnapshot, false, plannedStore != null)) {
                    logger.error("Failed to copy snapshot: {} to zone: {} due to failure to copy snapshot ID: {} from snapshot chain",
                            snapshotVO, destZone, snapshotDataStoreVO.getSnapshotId());
                    return false;
                }
            }
            return true;
        } catch (ResourceAllocationException e) {
            logger.error(String.format("Unable to allocate secondary storage resources for snapshot chain for %s with size: %d", snapshotVO, size), e);
            return false;
        }
    }
    @DB
    private List<String> copySnapshotToZones(SnapshotVO snapshotVO, DataStore srcSecStore, List<DataCenterVO> dstZones) throws StorageUnavailableException, ResourceAllocationException {
        AccountVO account = _accountDao.findById(snapshotVO.getAccountId());
        List<String> failedZones = new ArrayList<>();
        for (DataCenterVO destZone : dstZones) {
            if (!copySnapshotChainToZone(snapshotVO, srcSecStore, destZone, account)) {
                failedZones.add(destZone.getName());
            }
        }
        return failedZones;
    }

    protected Pair<SnapshotVO, Long> getCheckedSnapshotForCopy(final SnapshotVO snapshot, final List<Long> destZoneIds, Long sourceZoneId, boolean useStorageReplication) {
        // Verify snapshot is BackedUp and is on secondary store
        if (!Snapshot.State.BackedUp.equals(snapshot.getState()) && !useStorageReplication) {
            throw new InvalidParameterValueException("Snapshot is not backed up");
        }
        if (snapshot.getLocationType() != null && !Snapshot.LocationType.SECONDARY.equals(snapshot.getLocationType()) && !useStorageReplication) {
            throw new InvalidParameterValueException("Snapshot is not backed up");
        }
        Volume volume = _volsDao.findById(snapshot.getVolumeId());
        if (sourceZoneId == null) {
            sourceZoneId = volume.getDataCenterId();
        }
        if (CollectionUtils.isEmpty(destZoneIds)) {
                throw new InvalidParameterValueException("Please specify valid destination zone(s).");
        } else if (destZoneIds.contains(sourceZoneId)) {
            throw new InvalidParameterValueException("Please specify different source and destination zones.");
        }
        DataCenterVO sourceZone = dataCenterDao.findById(sourceZoneId);
        if (sourceZone == null) {
            throw new InvalidParameterValueException("Please specify a valid source zone.");
        }
        return new Pair<>(snapshot, sourceZoneId);
    }

    protected DataCenterVO getCheckedDestinationZoneForSnapshotCopy(long zoneId, boolean isRootAdmin) {
        DataCenterVO dstZone = dataCenterDao.findById(zoneId);
        if (dstZone == null) {
            throw new InvalidParameterValueException("Please specify a valid destination zone.");
        }
        if (Grouping.AllocationState.Disabled.equals(dstZone.getAllocationState()) && !isRootAdmin) {
            throw new PermissionDeniedException("Cannot perform this operation, Zone is currently disabled: " + dstZone.getName());
        }
        if (DataCenter.Type.Edge.equals(dstZone.getType())) {
            logger.error(String.format("Edge zone %s specified for snapshot copy", dstZone));
            throw new InvalidParameterValueException(String.format("Snapshot copy is not supported by zone %s", dstZone.getName()));
        }
        return dstZone;
    }

    protected StoragePoolVO getCheckedDestinationStorageForSnapshotCopy(long poolId, boolean isRootAdmin) {
        StoragePoolVO destPool = _storagePoolDao.findById(poolId);
        if (destPool == null) {
            throw new InvalidParameterValueException("Please specify a valid destination pool.");
        }
        if (!StoragePoolStatus.Up.equals(destPool.getStatus()) && !isRootAdmin) {
            throw new PermissionDeniedException("Cannot perform this operation, the storage pool is not in Up state or the user is not the Root Admin " + destPool.getName());
        }
        DataCenterVO destZone = dataCenterDao.findById(destPool.getDataCenterId());
        if (DataCenter.Type.Edge.equals(destZone.getType())) {
            logger.error(String.format("Edge zone %s specified for snapshot copy", destZone));
            throw new InvalidParameterValueException(String.format("Snapshot copy is not supported by zone %s", destZone.getName()));
        }
        return destPool;
    }

    private boolean snapshotCopyZoneVisible(Account caller, DataCenterVO zone) {
        if (_accountMgr.isRootAdmin(caller.getId()) || zone.getDomainId() == null) {
            return true;
        }
        return _domainDao.isChildDomain(zone.getDomainId(), caller.getDomainId())
                || (_accountMgr.isDomainAdmin(caller.getId()) && _domainDao.isChildDomain(caller.getDomainId(), zone.getDomainId()));
    }

    private boolean snapshotNfsCopyStore(DataStore store) {
        return store != null && store.getTO() instanceof com.cloud.agent.api.to.NfsTO
                && ((com.cloud.agent.api.to.NfsTO)store.getTO()).getUrl().toLowerCase(java.util.Locale.ROOT).startsWith("nfs://");
    }

    private EndPoint snapshotCopyEndpoint(DataStore store) {
        if (store == null) { return null; }
        List<EndPoint> endpoints = _epSelector.findAllEndpointsForScope(store);
        if (endpoints == null) { return null; }
        return endpoints.stream().filter(endpoint -> {
            com.cloud.host.HostVO host = hostDao.findById(endpoint.getId());
            return host != null && host.getStatus() == com.cloud.host.Status.Up;
        }).min(java.util.Comparator.comparingLong(EndPoint::getId)).orElse(null);
    }

    private String snapshotCopySourceReason(SnapshotVO snapshot, DataStore source) {
        if (snapshot.getState() != Snapshot.State.BackedUp) { return "SNAPSHOT_NOT_READY"; }
        if (snapshot.getHypervisorType() != HypervisorType.KVM) { return "UNSUPPORTED_HYPERVISOR"; }
        if (!forcedSnapshotPending(snapshot.getId()).isEmpty()) { return "FORCED_CLEANUP_PENDING"; }
        if (source == null) { return "NO_READY_SECONDARY"; }
        if (!snapshotNfsCopyStore(source)) { return "UNSUPPORTED_IMAGE_STORE"; }
        if (StringUtils.isBlank(((ImageStoreEntity)source).getMountPoint())) { return "SOURCE_STORE_NOT_READY"; }
        return snapshotCopyEndpoint(source) == null ? "SOURCE_SECONDARY_UNAVAILABLE" : "";
    }

    protected SnapshotCopyDestination snapshotCopyDestination(SnapshotVO snapshot, DataStore source, DataCenterVO zone) {
        if (zone.getType() == DataCenter.Type.Edge) { return new SnapshotCopyDestination(zone, null, null, "EDGE_ZONE"); }
        if (zone.getAllocationState() != Grouping.AllocationState.Enabled) { return new SnapshotCopyDestination(zone, null, null, "ZONE_DISABLED"); }
        DataStore ready = getSnapshotZoneImageStore(snapshot.getId(), zone.getId());
        if (ready != null) {
            EndPoint endpoint = snapshotCopyEndpoint(ready);
            return new SnapshotCopyDestination(zone, ready, endpoint, !snapshotNfsCopyStore(ready) ? "UNSUPPORTED_IMAGE_STORE"
                    : StringUtils.isBlank(((ImageStoreEntity)ready).getMountPoint()) ? "DESTINATION_STORE_NOT_READY"
                    : endpoint == null ? "DESTINATION_SECONDARY_UNAVAILABLE" : "ALREADY_PRESENT");
        }
        List<DataStore> stores = dataStoreMgr.getImageStoresByScope(new ZoneScope(zone.getId()));
        if (CollectionUtils.isEmpty(stores)) { return new SnapshotCopyDestination(zone, null, null, "NO_IMAGE_STORE"); }
        List<SnapshotDataStoreVO> references = _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshot.getId());
        DataStore retryStore = null;
        for (SnapshotDataStoreVO ref : references) {
            if (ref.getRole() != DataStoreRole.Image || !Long.valueOf(zone.getId()).equals(dataStoreMgr.getStoreZoneId(ref.getDataStoreId(), ref.getRole()))) { continue; }
            if (ref.getState() == ObjectInDataStoreStateMachine.State.Creating || ref.getState() == ObjectInDataStoreStateMachine.State.Copying) {
                return new SnapshotCopyDestination(zone, null, null, "COPY_IN_PROGRESS");
            }
            if (ref.getState() == ObjectInDataStoreStateMachine.State.Hidden || ref.getState() == ObjectInDataStoreStateMachine.State.Destroying) {
                return new SnapshotCopyDestination(zone, null, null, "TARGET_NOT_STABLE");
            }
            DataStore candidate = dataStoreMgr.getDataStore(ref.getDataStoreId(), ref.getRole());
            if (retryStore != null && candidate != null && candidate.getId() != retryStore.getId()) {
                return new SnapshotCopyDestination(zone, null, null, "AMBIGUOUS_TARGET_REFERENCES");
            }
            retryStore = candidate;
        }
        boolean retry = retryStore != null;
        SnapshotDataStoreVO ancestor = source == null ? null : _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, source.getId(), snapshot.getId());
        java.util.Set<Long> seen = new java.util.HashSet<>();
        while (ancestor != null && ancestor.getParentSnapshotId() != 0 && seen.add(ancestor.getSnapshotId())) {
            DataStore parentStore = getSnapshotZoneImageStore(ancestor.getParentSnapshotId(), zone.getId());
            if (parentStore != null) {
                if (retryStore != null && retryStore.getId() != parentStore.getId()) {
                    return new SnapshotCopyDestination(zone, null, null, "CHAIN_STORE_MISMATCH");
                }
                retryStore = parentStore;
                break;
            }
            ancestor = _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, source.getId(), ancestor.getParentSnapshotId());
        }
        if (retryStore != null) { stores = new ArrayList<>(List.of(retryStore)); }
        List<DataStore> nfs = stores.stream().filter(this::snapshotNfsCopyStore).collect(java.util.stream.Collectors.toList());
        if (nfs.isEmpty()) { return new SnapshotCopyDestination(zone, null, null, "UNSUPPORTED_IMAGE_STORE"); }
        java.util.Set<Long> writableIds = dataStoreMgr.getImageStoresByScopeExcludingReadOnly(new ZoneScope(zone.getId())).stream()
                .map(DataStore::getId).collect(java.util.stream.Collectors.toSet());
        List<DataStore> writable = nfs.stream().filter(store -> writableIds.contains(store.getId()))
                .sorted(java.util.Comparator.comparing(DataStore::getUuid)).collect(java.util.stream.Collectors.toList());
        if (writable.isEmpty()) { return new SnapshotCopyDestination(zone, null, null, "READ_ONLY_IMAGE_STORE"); }
        DataStore selected = null;
        for (DataStore candidate : writable) {
            if (dataStoreMgr.getImageStoreWithFreeCapacity(new ArrayList<>(List.of(candidate))) != null) { selected = candidate; break; }
        }
        if (selected == null) { return new SnapshotCopyDestination(zone, null, null, "NO_CAPACITY"); }
        if (StringUtils.isBlank(((ImageStoreEntity)selected).getMountPoint())) { return new SnapshotCopyDestination(zone, selected, null, "DESTINATION_STORE_NOT_READY"); }
        EndPoint endpoint = snapshotCopyEndpoint(selected);
        return new SnapshotCopyDestination(zone, selected, endpoint, endpoint == null ? "DESTINATION_SECONDARY_UNAVAILABLE" : retry ? "RETRY" : "");
    }

    @Override
    public org.apache.cloudstack.api.response.SnapshotCopyTargetsResponse previewSnapshotCopy(long snapshotId, Long sourceZoneId) {
        SnapshotVO snapshot = validateSnapshotDeletion(snapshotId);
        long sourceId = sourceZoneId == null ? snapshot.getDataCenterId() : sourceZoneId;
        DataCenterVO sourceZone = dataCenterDao.findById(sourceId);
        if (sourceZone == null) { throw new InvalidParameterValueException("Source Zone is unavailable"); }
        Account caller = CallContext.current().getCallingAccount();
        if (!snapshotCopyZoneVisible(caller, sourceZone)) { throw new PermissionDeniedException("Source Zone is unavailable to this account"); }
        DataStore source = getSnapshotZoneImageStore(snapshotId, sourceId);
        String reason = snapshotCopySourceReason(snapshot, source);
        boolean details = _accountMgr.isRootAdmin(caller.getId());
        List<Map<String, Object>> targets = new ArrayList<>();
        StringBuilder revision = new StringBuilder(snapshotDeletionScopeHash(snapshot, null,
                _snapshotStoreDao.findBySnapshotIdWithNonDestroyedState(snapshotId)));
        revision.append(":").append(caller.getId()).append(":").append(sourceId).append(":").append(SnapshotCopyDestination.storeRevision(source)).append(":").append(reason);
        List<DataCenterVO> zones = new ArrayList<>(dataCenterDao.listAllZones());
        zones.sort(java.util.Comparator.comparing(DataCenterVO::getUuid));
        for (DataCenterVO zone : zones) {
            if (zone.getId() == sourceId || !snapshotCopyZoneVisible(caller, zone)) { continue; }
            SnapshotCopyDestination destination = snapshotCopyDestination(snapshot, source, zone);
            targets.add(destination.describe(details));
            revision.append("|").append(destination.fingerprint());
        }
        return new org.apache.cloudstack.api.response.SnapshotCopyTargetsResponse(snapshot.getUuid(), sourceZone.getUuid(), sourceZone.getName(),
                details && source != null ? source.getUuid() : null, details && source != null ? source.getName() : null,
                reason.isEmpty(), reason, org.apache.commons.codec.digest.DigestUtils.sha256Hex(revision.toString()), targets);
    }

    /** Keep provider-specific primary replication available to API clients; Mold exposes Secondary copy only. */
    @Override
    @ActionEvent(eventType = EventTypes.EVENT_SNAPSHOT_COPY, eventDescription = "copying snapshot", create = false)
    public Snapshot copySnapshot(CopySnapshotCmd cmd) throws StorageUnavailableException, ResourceAllocationException {
        SnapshotVO snapshot = validateSnapshotDeletion(cmd.getId());
        if (cmd.useStorageReplication() || CollectionUtils.isNotEmpty(cmd.getStoragePoolIds()) || snapshot.getHypervisorType() != HypervisorType.KVM) {
            return copySnapshotLegacy(cmd);
        }
        GlobalLock lock = GlobalLock.getInternLock("snapshot-delete-" + snapshot.getId());
        try {
            if (!lock.lock(30)) { throw new CloudRuntimeException("Snapshot copy, archive or deletion is already running; inspect the existing job"); }
            try { return copySecondarySnapshotWithLock(cmd); } finally { lock.unlock(); }
        } finally { lock.releaseRef(); }
    }

    protected Snapshot copySecondarySnapshotWithLock(CopySnapshotCmd cmd) throws ResourceAllocationException, StorageUnavailableException {
        SnapshotVO snapshot = validateSnapshotDeletion(cmd.getId());
        long sourceId = cmd.getSourceZoneId() == null ? snapshot.getDataCenterId() : cmd.getSourceZoneId();
        org.apache.cloudstack.api.response.SnapshotCopyTargetsResponse preview = previewSnapshotCopy(snapshot.getId(), sourceId);
        if (cmd.getExpectedScopeHash() != null && !cmd.getExpectedScopeHash().equals(preview.getScopeHash())) {
            throw new InvalidParameterValueException("Snapshot copy source or destinations changed; refresh the target list");
        }
        if (!preview.isEligible()) { throw new InvalidParameterValueException(preview.getReason()); }
        List<Long> ids = new ArrayList<>(new java.util.LinkedHashSet<>(cmd.getDestinationZoneIds()));
        if (ids.isEmpty() || ids.contains(sourceId)) { throw new InvalidParameterValueException("Select destination Zones different from the source"); }
        Account caller = CallContext.current().getCallingAccount();
        DataStore source = getSnapshotZoneImageStore(snapshot.getId(), sourceId);
        List<SnapshotCopyDestination> destinations = new ArrayList<>();
        for (Long id : ids) {
            DataCenterVO zone = dataCenterDao.findById(id);
            if (zone == null || !snapshotCopyZoneVisible(caller, zone)) { throw new PermissionDeniedException("Destination Zone is unavailable to this account"); }
            SnapshotCopyDestination destination = snapshotCopyDestination(snapshot, source, zone);
            if (!destination.eligible() && !destination.present()) { throw new InvalidParameterValueException(zone.getName() + ": " + destination.reason); }
            destinations.add(destination);
        }
        SnapshotInfo sourceSnapshot = snapshotFactory.getSnapshot(snapshot.getId(), source);
        inspectSnapshotDownload((ImageStoreEntity)source, sourceSnapshot);
        AccountVO owner = _accountDao.findById(snapshot.getAccountId());
        List<String> complete = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (SnapshotCopyDestination planned : destinations) {
            try {
                SnapshotCopyDestination current = snapshotCopyDestination(snapshot, source, planned.zone);
                if (!planned.fingerprint().equals(current.fingerprint())) { throw new InvalidParameterValueException("DESTINATION_CHANGED"); }
                if (planned.present()) {
                    verifySnapshotCopy(snapshot, planned.store);
                } else if (!transferSnapshotToDestination(snapshot, source, planned, owner)) {
                    throw new CloudRuntimeException("TRANSFER_FAILED");
                }
                complete.add(planned.zone.getName());
            } catch (Exception error) {
                logger.warn("Snapshot {} copy to Zone {} failed: {}", snapshot.getUuid(), planned.zone.getUuid(), error.getMessage());
                failed.add(planned.zone.getName() + (error instanceof InvalidParameterValueException ? " (DESTINATION_CHANGED)" : " (TRANSFER_OR_VERIFICATION_FAILED)"));
            }
        }
        if (!failed.isEmpty()) {
            throw new CloudRuntimeException("Snapshot copy failed. Completed destinations: " + String.join(", ", complete)
                    + ". Failed destinations: " + String.join(", ", failed) + ". Refresh destinations and retry failed Zones; completed copies are retained.");
        }
        return snapshot;
    }

    protected boolean transferSnapshotToDestination(SnapshotVO snapshot, DataStore source, SnapshotCopyDestination destination, AccountVO owner)
            throws StorageUnavailableException, ResourceAllocationException {
        if (!copySnapshotChainToZone(snapshot, source, destination.zone, owner, destination.store)) { return false; }
        return true;
    }

    /** Persist only physically verified sizes; a failed verification remains retryable. */
    protected void verifySnapshotCopy(SnapshotVO snapshot, DataStore store) {
        SnapshotDataStoreVO reference = _snapshotStoreDao.findByStoreSnapshot(DataStoreRole.Image, store.getId(), snapshot.getId());
        if (reference == null) { throw new CloudRuntimeException("Copied snapshot reference is unavailable"); }
        try {
            com.cloud.agent.api.storage.CreateEntityDownloadURLAnswer metadata = inspectSnapshotDownload((ImageStoreEntity)store,
                    snapshotFactory.getSnapshot(snapshot.getId(), store));
            reference.setSize(metadata.getVirtualSize());
            reference.setPhysicalSize(metadata.getFileSize());
            reference.setErrorString("");
            if (!_snapshotStoreDao.update(reference.getId(), reference)) { throw new CloudRuntimeException("Unable to persist verified snapshot size"); }
        } catch (RuntimeException error) {
            reference.setState(ObjectInDataStoreStateMachine.State.Failed);
            reference.setDownloadState(VMTemplateStorageResourceAssoc.Status.DOWNLOAD_ERROR);
            reference.setErrorString("Snapshot image verification failed; retry copying this Zone");
            _snapshotStoreDao.update(reference.getId(), reference);
            throw error;
        }
    }

    private Snapshot copySnapshotLegacy(CopySnapshotCmd cmd) throws StorageUnavailableException, ResourceAllocationException {
        final Long snapshotId = cmd.getId();
        Long sourceZoneId = cmd.getSourceZoneId();
        List<Long> destZoneIds = cmd.getDestinationZoneIds();
        List<Long> storagePoolIds = cmd.getStoragePoolIds();
        Boolean useStorageReplication = cmd.useStorageReplication();
        Account caller = CallContext.current().getCallingAccount();
        SnapshotVO snapshotVO = _snapshotDao.findById(snapshotId);
        if (snapshotVO == null) {
            throw new InvalidParameterValueException("Unable to find snapshot with id");
        }

        Pair<SnapshotVO, Long> snapshotZonePair = getCheckedSnapshotForCopy(snapshotVO, destZoneIds, sourceZoneId, useStorageReplication);
        SnapshotVO snapshot = snapshotZonePair.first();
        sourceZoneId = snapshotZonePair.second();
        VolumeInfo volume = volFactory.getVolume(snapshot.getVolumeId());
        storagePoolIds = snapshotHelper.addStoragePoolsForCopyToPrimary(volume, destZoneIds, storagePoolIds, useStorageReplication);
        boolean canCopyBetweenStoragePools = CollectionUtils.isNotEmpty(storagePoolIds) && canCopyOnPrimary(storagePoolIds, snapshotVO);
        Map<Long, DataCenterVO> dataCenterVOs = new HashMap<>();
        boolean isRootAdminCaller = _accountMgr.isRootAdmin(caller.getId());
        for (Long destZoneId: destZoneIds) {
            DataCenterVO dstZone = getCheckedDestinationZoneForSnapshotCopy(destZoneId, isRootAdminCaller);
            dataCenterVOs.put(destZoneId, dstZone);
        }
        _accountMgr.checkAccess(caller, SecurityChecker.AccessType.OperateEntry, true, snapshot);
        DataStore srcSecStore = getSnapshotZoneImageStore(snapshotId, sourceZoneId);
        if (srcSecStore == null && !canCopyBetweenStoragePools) {
            throw new InvalidParameterValueException(String.format("There is no snapshot ID: %s ready on image store", snapshot.getUuid()));
        }
        if (canCopyBetweenStoragePools) {
            snapshotHelper.checkIfThereAreMoreThanOnePoolInTheZone(storagePoolIds);
            copySnapshotToPrimaryDifferentZone(storagePoolIds, snapshot);
        }
        List<String> failedZones = copySnapshotToZones(snapshot, srcSecStore, new ArrayList<>(dataCenterVOs.values()));
        if (destZoneIds.size() > failedZones.size() || canCopyBetweenStoragePools){
            if (!failedZones.isEmpty()) {
                logger.error(String.format("There were failures when copying snapshot to zones: %s",
                        StringUtils.joinWith(", ", failedZones.toArray())));
            }
            return snapshot;
        } else {
            throw new CloudRuntimeException("Failed to copy snapshot");
        }
    }

    private boolean canCopyOnPrimary(List<Long> poolIds, Snapshot snapshot) {
        List<Long> poolsToBeRemoved = new ArrayList<>();
        for (Long poolId : poolIds) {
            PrimaryDataStore dataStore = (PrimaryDataStore) dataStoreMgr.getDataStore(poolId, DataStoreRole.Primary);
            if (isDataStoreNull(dataStore == null, poolsToBeRemoved, poolId)) continue;

            SnapshotInfo snapshotInfo = snapshotFactory.getSnapshot(snapshot.getId(), poolId, DataStoreRole.Primary);
            if (isSnapshotExistsOnPool(snapshot, dataStore, snapshotInfo)) continue;

            VolumeVO volume = _volsDao.findById(snapshot.getVolumeId());
            if (isDataStoreNull(volume == null, poolsToBeRemoved, poolId)) continue;
            doesStorageSupportCopySnapshot(poolsToBeRemoved, poolId, dataStore, volume);
        }
        poolIds.removeAll(poolsToBeRemoved);
        if (CollectionUtils.isEmpty(poolIds)) {
            return false;
        }
        return true;
    }

    private void doesStorageSupportCopySnapshot(List<Long> poolsToBeRemoved, Long poolId, PrimaryDataStore dataStore, VolumeVO volume) {
        if (dataStore.getDriver() != null
                && MapUtils.isNotEmpty(dataStore.getDriver().getCapabilities())
                && !dataStore.getDriver().getCapabilities().containsKey(DataStoreCapabilities.CAN_COPY_SNAPSHOT_BETWEEN_ZONES_AND_SAME_POOL_TYPE.toString())
                && dataStore.getPoolType() != volume.getPoolType()) {
            poolsToBeRemoved.add(poolId);
            logger.debug(String.format("The %s  does not support copy to %s between zones", dataStore.getPoolType(), volume.getPoolType()));
        }
    }

    private boolean isSnapshotExistsOnPool(Snapshot snapshot, PrimaryDataStore dataStore, SnapshotInfo snapshotInfo) {
        if (snapshotInfo != null) {
            logger.debug(String.format("Snapshot [%s] already exist on pool [%s]", snapshot.getUuid(), dataStore.getName()));
            return true;
        }
        return false;
    }

    private static boolean isDataStoreNull(boolean object, List<Long> poolsToBeRemoved, Long poolId) {
        if (object) {
            poolsToBeRemoved.add(poolId);
            return true;
        }
        return false;
    }

    private void copySnapshotToPrimaryDifferentZone(List<Long> poolIds, SnapshotVO snapshot) {
        VolumeInfo volume = volFactory.getVolume(snapshot.getVolumeId());
        if (volume == null) {
            throw new CloudRuntimeException("Failed to find volume with id: " + snapshot.getVolumeId());
        }
        CreateSnapshotPayload payload = setPayload(poolIds, volume, snapshot);
        SnapshotInfo snapshotInfo = snapshotFactory.getSnapshotOnPrimaryStore(snapshot.getId());
        copyNewSnapshotToZonesOnPrimary(payload, snapshotInfo);
    }

    private CreateSnapshotPayload setPayload(List<Long> poolIds, VolumeInfo vol, SnapshotVO snapshotCreate) {
        CreateSnapshotPayload payload = new CreateSnapshotPayload();
        payload.setSnapshotId(snapshotCreate.getId());
        payload.setSnapshotPolicyId(SnapshotVO.MANUAL_POLICY_ID);
        payload.setLocationType(snapshotCreate.getLocationType());
        payload.setAccount(_accountMgr.getAccount(vol.getAccountId()));
        payload.setAsyncBackup(false);
        payload.setQuiescevm(false);
        payload.setStoragePoolIds(poolIds);
        return payload;
    }

    protected void copyNewSnapshotToZones(long snapshotId, long zoneId, List<Long> destZoneIds) {
        if (CollectionUtils.isEmpty(destZoneIds)) {
            return;
        }
        List<String> failedZones = new ArrayList<>();
        SnapshotVO snapshotVO = _snapshotDao.findById(snapshotId);
        long startEventId = ActionEventUtils.onStartedActionEvent(CallContext.current().getCallingUserId(),
                CallContext.current().getCallingAccountId(), EventTypes.EVENT_SNAPSHOT_COPY,
                String.format("Copying snapshot ID: %s", snapshotVO.getUuid()), snapshotId,
                ApiCommandResourceType.Snapshot.toString(), true, 0);
        DataStore dataStore = getSnapshotZoneImageStore(snapshotId, zoneId);
        String completedEventLevel = EventVO.LEVEL_ERROR;
        String completedEventMsg = String.format("Copying snapshot ID: %s failed", snapshotVO.getUuid());
        if (dataStore == null) {
            logger.error("Unable to find an image store for zone: {} where snapshot {} is in Ready state", dataCenterDao.findById(zoneId), snapshotVO);
            ActionEventUtils.onCompletedActionEvent(CallContext.current().getCallingUserId(),
                    CallContext.current().getCallingAccountId(), completedEventLevel, EventTypes.EVENT_SNAPSHOT_COPY,
                    completedEventMsg, snapshotId, ApiCommandResourceType.Snapshot.toString(), startEventId);
            return;
        }
        List<DataCenterVO> dataCenterVOs = new ArrayList<>();
        for (Long destZoneId: destZoneIds) {
            DataCenterVO dstZone = dataCenterDao.findById(destZoneId);
            dataCenterVOs.add(dstZone);
        }
        try {
            failedZones = copySnapshotToZones(snapshotVO, dataStore, dataCenterVOs);
            if (CollectionUtils.isNotEmpty(failedZones)) {
                logger.error(String.format("There were failures while copying snapshot %s to zones: %s",
                        snapshotVO, StringUtils.joinWith(", ", failedZones.toArray())));
            }
        } catch (ResourceAllocationException | StorageUnavailableException | CloudRuntimeException e) {
            logger.error(String.format("Error while copying snapshot %s to zones: %s", snapshotVO, StringUtils.joinWith(",", destZoneIds.toArray())));
        }
        if (failedZones.size() < destZoneIds.size()) {
            final List<String> failedZonesFinal = failedZones;
            String zoneNames = StringUtils.joinWith(", ", dataCenterVOs.stream().filter(x -> !failedZonesFinal.contains(x.getUuid())).map(DataCenterVO::getName).collect(Collectors.toList()));
            completedEventLevel = EventVO.LEVEL_INFO;
            completedEventMsg = String.format("Completed copying snapshot ID: %s to zone(s): %s", snapshotVO.getUuid(), zoneNames);
        }
        ActionEventUtils.onCompletedActionEvent(CallContext.current().getCallingUserId(),
                CallContext.current().getCallingAccountId(), completedEventLevel, EventTypes.EVENT_SNAPSHOT_COPY,
                completedEventMsg, snapshotId, ApiCommandResourceType.Snapshot.toString(), startEventId);
    }
}
