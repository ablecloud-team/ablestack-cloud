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

package org.apache.cloudstack.storage.volume;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.inject.Inject;

import com.cloud.agent.AgentManager;
import com.cloud.agent.api.Answer;
import com.cloud.agent.api.CheckVolumeAnswer;
import com.cloud.agent.api.CheckVolumeCommand;
import com.cloud.agent.api.to.StorageFilerTO;
import com.cloud.dr.cluster.DrVolumeOperationGuard;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.exception.ResourceAllocationException;
import com.cloud.ftctl.FtctlLifecyclePolicy;
import com.cloud.host.HostVO;
import com.cloud.host.Status;
import com.cloud.host.dao.HostDao;
import com.cloud.hypervisor.Hypervisor.HypervisorType;
import com.cloud.offering.DiskOffering.DiskCacheMode;
import com.cloud.storage.DiskOfferingVO;
import com.cloud.storage.ScopeType;
import com.cloud.storage.SharedVolumeReferences;
import com.cloud.storage.Storage;
import com.cloud.storage.StoragePoolHostVO;
import com.cloud.storage.StoragePoolStatus;
import com.cloud.storage.Volume;
import com.cloud.storage.VolumeAllocationPolicy;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.DiskOfferingDao;
import com.cloud.storage.dao.SnapshotDao;
import com.cloud.storage.dao.StoragePoolHostDao;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.configuration.Resource.ResourceType;
import com.cloud.user.ResourceLimitService;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.vm.UserVmVO;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.storage.datastore.db.PrimaryDataStoreDao;
import org.apache.cloudstack.storage.datastore.db.StoragePoolVO;

public class SharedVolumeReferenceManager implements SharedVolumeReferenceService {
    @Inject private VolumeDao volumes;
    @Inject private VolumeDetailsDao details;
    @Inject private PrimaryDataStoreDao pools;
    @Inject private StoragePoolHostDao poolHosts;
    @Inject private DiskOfferingDao offerings;
    @Inject private SnapshotDao snapshots;
    @Inject private HostDao hosts;
    @Inject private AgentManager agents;
    @Inject private AccountManager accounts;
    @Inject private ResourceLimitService limits;
    @Inject private FtctlLifecyclePolicy ftctl;

    @Override
    public Volume create(long sourceId, String requestedName) {
        Account caller = CallContext.current().getCallingAccount();
        if (!accounts.isRootAdmin(caller.getId())) {
            throw new PermissionDeniedException("Only a root administrator can create a shared volume reference");
        }

        String name = requestedName == null ? "" : requestedName.strip();
        if (name.isEmpty() || name.length() > 255) {
            throw new InvalidParameterValueException("A reference volume name of up to 255 characters is required");
        }

        try (var lease = SharedVolumeReferences.lock(volumes, sourceId)) {
            return createUnderLock(caller, sourceId, name);
        }
    }

    private Volume createUnderLock(Account caller, long sourceId, String name) {
        return Transaction.execute((TransactionCallback<Volume>) status -> {
            VolumeVO source = volumes.lockRow(sourceId, true);
            if (source == null || source.getRemoved() != null) {
                throw new InvalidParameterValueException("The source volume no longer exists");
            }
            accounts.checkAccess(caller, null, true, source);
            Map<String, String> intent = validateSource(source);
            StoragePoolVO pool = pools.findById(source.getPoolId());
            List<HostVO> available = eligibleHosts(pool);
            if (available.size() < 2) {
                throw new InvalidParameterValueException("The shared storage pool must be available on two KVM hosts");
            }
            String identity = inspect(source, pool, available.get(0).getId());
            if (!identity.equals(inspect(source, pool, available.get(1).getId()))) {
                throw new InvalidParameterValueException("The KVM hosts report different backing images");
            }

            for (VolumeVO existing : volumes.listSharedReferences(sourceId)) {
                if (name.equals(existing.getName())) {
                    if (existing.getState() != Volume.State.Ready
                            || !identity.equals(referenceIdentity(existing.getId()))) {
                        throw new InvalidParameterValueException("A reference with the same name is being removed or has stale backing identity");
                    }
                    return existing;
                }
            }

            Account owner = accounts.getActiveAccountById(source.getAccountId());
            if (owner == null) {
                throw new InvalidParameterValueException("The source volume owner is no longer active");
            }
            try {
                limits.checkResourceLimit(owner, ResourceType.volume, source.isDisplay(), 1L);
            } catch (ResourceAllocationException e) {
                throw new InvalidParameterValueException(e.getMessage());
            }

            VolumeVO reference = new VolumeVO(Volume.Type.DATADISK, name, source.getDataCenterId(),
                    source.getDomainId(), source.getAccountId(), source.getDiskOfferingId(), source.getProvisioningType(),
                    source.getSize(), source.getMinIops(), source.getMaxIops(), null);
            reference.setPodId(source.getPodId());
            reference.setFolder(source.getFolder());
            reference.setPath(source.getPath());
            reference.setPoolId(source.getPoolId());
            reference.setPoolType(pool.getPoolType());
            reference.setFormat(Storage.ImageFormat.RAW);
            reference.setDisplayVolume(source.isDisplay());
            reference.setSharedReferenceSourceId(source.getId());
            reference.setState(Volume.State.Ready);

            String knownSource = referenceIdentity(sourceId);
            if (knownSource != null && !knownSource.equals(identity)) {
                throw new InvalidParameterValueException("The underlying shared volume image has changed");
            }
            VolumeVO saved = volumes.persist(reference);
            if (knownSource == null) {
                details.addDetail(sourceId, SharedVolumeReferences.BACKING_IDENTITY, identity, false);
            }
            details.addDetail(saved.getId(), SharedVolumeReferences.BACKING_IDENTITY, identity, false);
            intent.forEach((key, value) -> details.addDetail(saved.getId(), key, value, false));
            limits.incrementResourceCount(owner.getId(), ResourceType.volume, saved.isDisplay(), 1L);
            return saved;
        });
    }

    private Map<String, String> validateSource(VolumeVO source) {
        if (source.getSharedReferenceSourceId() != null || source.getVolumeType() != Volume.Type.DATADISK
                || source.getState() != Volume.State.Ready || source.getFormat() != Storage.ImageFormat.RAW
                || source.getPoolId() == null || source.getPath() == null || !source.getPath().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,254}")
                || source.getEncryptFormat() != null || source.getCompress() || source.getDedup()
                || (source.getChainInfo() != null && !source.getChainInfo().isBlank())) {
            throw new InvalidParameterValueException("Select an independent, ready shared RAW data volume");
        }

        DiskOfferingVO offering = offerings.findById(source.getDiskOfferingId());
        StoragePoolVO pool = pools.findById(source.getPoolId());
        if (offering == null || !offering.getShareable() || offering.isUseLocalStorage() || offering.getEncrypt()
                || offering.getCacheMode() != DiskCacheMode.NONE || pool == null || pool.isLocal()
                || pool.getScope() == ScopeType.HOST || pool.getStatus() != StoragePoolStatus.Up
                || pool.getDataCenterId() != source.getDataCenterId()) {
            throw new InvalidParameterValueException("The source requires shared storage with cache mode none");
        }

        if (ftctl.isProtectedVolume(source.getId(), source.getInstanceId()) || !snapshots.listByVolumeId(source.getId()).isEmpty()) {
            throw new InvalidParameterValueException("Protected volumes and volumes with snapshots cannot be shared by reference");
        }
        DrVolumeOperationGuard.check(source.getId(), source.getInstanceId(), DrVolumeOperationGuard.Operation.RESIZE);
        for (VolumeVO other : volumes.listByPoolIdAndPaths(pool.getId(), List.of(source.getPath()))) {
            if (other.getId() != source.getId() && !Objects.equals(other.getSharedReferenceSourceId(), source.getId())) {
                throw new InvalidParameterValueException("The image has an unmanaged legacy alias or an inconsistent reference");
            }
        }

        Map<String, String> saved = details.listDetailsKeyPairs(source.getId());
        Map<String, String> intent = VolumeAllocationPolicy.validateStored(saved);
        Map<String, String> allocation = VolumeAllocationPolicy.describe(saved, null, "raw");
        boolean supported = (pool.getPoolType() == Storage.StoragePoolType.SharedMountPoint
                && "falloc".equals(intent.get(VolumeAllocationPolicy.POLICY)))
                || (pool.getPoolType() == Storage.StoragePoolType.RBD && "off".equals(intent.get(VolumeAllocationPolicy.POLICY)));
        if (!supported || !"verified".equals(allocation.get("evidence"))) {
            throw new InvalidParameterValueException("A verified GFS2 falloc RAW or Glue off RAW allocation is required");
        }
        return intent;
    }

    private List<HostVO> eligibleHosts(StoragePoolVO pool) {
        List<HostVO> available = new ArrayList<>();
        for (StoragePoolHostVO link : poolHosts.listByPoolId(pool.getId())) {
            HostVO host = hosts.findById(link.getHostId());
            if (host != null && host.getStatus() == Status.Up && host.getHypervisorType() == HypervisorType.KVM) {
                available.add(host);
            }
        }
        return available;
    }

    private String inspect(VolumeVO source, StoragePoolVO pool, long hostId) {
        CheckVolumeCommand command = new CheckVolumeCommand();
        command.setStorageFilerTO(new StorageFilerTO(pool));
        command.setSrcFile(source.getPath());
        command.setSharedReferenceProbe(true);
        Answer answer = agents.easySend(hostId, command);
        if (!(answer instanceof CheckVolumeAnswer) || !answer.getResult()) {
            throw new InvalidParameterValueException("Unable to verify the source backing image on a KVM host");
        }
        CheckVolumeAnswer evidence = (CheckVolumeAnswer) answer;
        if (evidence.getSize() != source.getSize() || !source.getPath().equals(evidence.getSourcePath())
                || evidence.getVolumeDetails() == null) {
            throw new InvalidParameterValueException("The inspected image does not match the source path and virtual size");
        }
        Map<VolumeOnStorageTO.Detail, String> observed = evidence.getVolumeDetails();
        String identity = observed.get(pool.getPoolType() == Storage.StoragePoolType.RBD
                ? VolumeOnStorageTO.Detail.RBD_SOURCE_KEY : VolumeOnStorageTO.Detail.SHARED_REFERENCE_KEY);
        if (identity == null || !Storage.ImageFormat.RAW.toString().equalsIgnoreCase(observed.get(VolumeOnStorageTO.Detail.FILE_FORMAT))
                || observed.containsKey(VolumeOnStorageTO.Detail.BACKING_FILE)
                || Boolean.parseBoolean(observed.get(VolumeOnStorageTO.Detail.IS_ENCRYPTED))) {
            throw new InvalidParameterValueException("No canonical identity for an independent RAW image was reported by the host");
        }
        return identity;
    }

    private String referenceIdentity(long volumeId) {
        var row = details.findDetail(volumeId, SharedVolumeReferences.BACKING_IDENTITY);
        return row == null ? null : row.getValue();
    }

    public void validateAttach(VolumeVO volume, UserVmVO vm) {
        if (volume.getSharedReferenceSourceId() == null && !SharedVolumeReferences.hasReferences(volumes, volume.getId())) {
            return;
        }
        VolumeVO source = SharedVolumeReferences.source(volumes, volume);
        validateSource(source);
        if (vm.getHypervisorType() != HypervisorType.KVM || vm.getDataCenterId() != source.getDataCenterId()
                || vm.getAccountId() != source.getAccountId() || !Objects.equals(volume.getPoolId(), source.getPoolId())
                || !Objects.equals(volume.getPath(), source.getPath())) {
            throw new InvalidParameterValueException("The target VM and reference must use the source account, zone and shared storage");
        }

        List<VolumeVO> peers = new ArrayList<>(volumes.listSharedReferences(source.getId()));
        peers.add(source);
        String identity = referenceIdentity(source.getId());
        if (volume.getSharedReferenceSourceId() != null && !Objects.equals(identity, referenceIdentity(volume.getId()))) {
            throw new InvalidParameterValueException("The reference identity differs from the source");
        }
        for (VolumeVO peer : peers) {
            if (peer.getId() != volume.getId() && Objects.equals(peer.getInstanceId(), vm.getId())) {
                throw new InvalidParameterValueException("The same shared volume image is already attached to the target VM");
            }
        }

        StoragePoolVO pool = pools.findById(source.getPoolId());
        Long host = vm.getHostId();
        if (host == null) {
            host = vm.getLastHostId();
        }
        if (host == null || poolHosts.findByPoolHost(pool.getId(), host) == null
                || identity == null || !identity.equals(inspect(source, pool, host))) {
            throw new InvalidParameterValueException("The target host cannot be verified against the shared backing image");
        }
    }
}
