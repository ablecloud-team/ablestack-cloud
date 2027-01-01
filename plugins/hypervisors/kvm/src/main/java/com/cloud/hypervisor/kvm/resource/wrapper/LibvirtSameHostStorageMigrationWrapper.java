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

package com.cloud.hypervisor.kvm.resource.wrapper;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

import org.apache.cloudstack.command.SameHostStorageMigrationAnswer;
import org.apache.cloudstack.command.SameHostStorageMigrationAnswer.Observation;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand.Disk;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand.State;
import org.apache.cloudstack.utils.security.ParserUtils;
import org.libvirt.Domain;
import org.libvirt.DomainBlockJobInfo;
import org.libvirt.DomainInfo.DomainState;
import org.libvirt.LibvirtException;
import org.libvirt.TypedParameter;
import org.libvirt.TypedUlongParameter;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.RbdLiveDiskCommand;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;
import com.cloud.hypervisor.kvm.storage.RbdVolumeAllocation;
import com.cloud.resource.CommandWrapper;
import com.cloud.resource.ResourceWrapper;
import com.cloud.storage.Storage.StoragePoolType;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.util.concurrent.Striped;

@ResourceWrapper(handles = SameHostStorageMigrationCommand.class)
public class LibvirtSameHostStorageMigrationWrapper extends CommandWrapper<SameHostStorageMigrationCommand, Answer, LibvirtComputingResource> {
    private static final Striped<Lock> DOMAIN_LOCKS = Striped.lock(64);
    private static final Cache<String, Boolean> ABORTED = CacheBuilder.newBuilder().maximumSize(4096).expireAfterWrite(1, TimeUnit.HOURS).build();

    @Override
    public Answer execute(SameHostStorageMigrationCommand command, LibvirtComputingResource resource) {
        if (command.getAction() == SameHostStorageMigrationCommand.Action.Probe) {
            return new SameHostStorageMigrationAnswer(command, Map.of(), true);
        }
        if (command.getVmUuid() == null || command.getVmName() == null) {
            return new Answer(command, false, "SAME_HOST_DISK_PLAN_INVALID");
        }
        Lock lock = DOMAIN_LOCKS.get(command.getVmUuid());
        if (!lock.tryLock()) {
            return new Answer(command, false, "SAME_HOST_DISK_OPERATION_BUSY");
        }
        Domain domain = null;
        try {
            List<Disk> disks = command.getDisks();
            validateDisks(disks);
            domain = resource.getLibvirtUtilitiesHelper().getConnectionByVmName(command.getVmName()).domainLookupByName(command.getVmName());
            if (!command.getVmUuid().equals(domain.getUUIDString()) || domain.getInfo().state != DomainState.VIR_DOMAIN_RUNNING) {
                return new Answer(command, false, "SAME_HOST_VM_NOT_RUNNING");
            }

            Map<String, Observation> states = inspect(domain, disks);
            String operation = command.getOperationId();
            if (command.getAction() != SameHostStorageMigrationCommand.Action.Inspect && operation == null) {
                throw new IllegalArgumentException("SAME_HOST_DISK_PLAN_INVALID");
            }
            switch (command.getAction()) {
                case Start:
                    if (ABORTED.getIfPresent(operation) != null) {
                        throw new IllegalStateException("SAME_HOST_OPERATION_ALREADY_ABORTED");
                    }
                    for (Disk disk : disks) {
                        if (states.get(disk.getDevice()).getState() == State.SOURCE) {
                            String xml = mirrorTarget(resource, disk);
                            TypedParameter[] parameters = {new TypedUlongParameter("bandwidth", 0)};
                            domain.blockCopy(disk.getDevice(), xml, parameters,
                                    Domain.BlockCopyFlags.REUSE_EXT | Domain.BlockCopyFlags.TRANSIENT_JOB);
                        }
                    }
                    break;
                case Pivot:
                    if (ABORTED.getIfPresent(operation) != null) {
                        throw new IllegalStateException("SAME_HOST_OPERATION_ALREADY_ABORTED");
                    }
                    if (states.values().stream().anyMatch(state -> state.getState() != State.TARGET && state.getState() != State.READY)) {
                        throw new IllegalStateException("SAME_HOST_MIRROR_NOT_READY");
                    }
                    for (Disk disk : disks) {
                        if (states.get(disk.getDevice()).getState() == State.READY) {
                            updateKrbd(resource, disk, false, RbdLiveDiskCommand.Action.Verify);
                            updateKrbd(resource, disk, true, RbdLiveDiskCommand.Action.Verify);
                            domain.blockJobAbort(disk.getDevice(), Domain.BlockJobAbortFlags.PIVOT);
                            // The manager observes each switch before requesting the next one.
                            break;
                        }
                    }
                    break;
                case Abort:
                    if (states.values().stream().anyMatch(state -> state.getState() == State.TARGET)) {
                        throw new IllegalStateException("SAME_HOST_DISK_ALREADY_SWITCHED");
                    }
                    ABORTED.put(operation, true);
                    for (Disk disk : disks) {
                        if (states.get(disk.getDevice()).getState() != State.SOURCE) {
                            domain.blockJobAbort(disk.getDevice(), 0);
                        }
                    }
                    break;
                case ReleaseSources:
                    releaseKrbd(resource, disks, states, true);
                    break;
                case ReleaseTargets:
                    releaseKrbd(resource, disks, states, false);
                    break;
                default:
                    verifySwitchedKrbd(resource, disks, states);
                    return new SameHostStorageMigrationAnswer(command, states);
            }
            states = inspect(domain, disks);
            verifySwitchedKrbd(resource, disks, states);
            return new SameHostStorageMigrationAnswer(command, states);
        } catch (Exception e) {
            logger.warn("Unable to confirm same-host storage {} for {}", command.getAction(), command.getVmName(), e);
            return new Answer(command, false, "SAME_HOST_DISK_OPERATION_UNVERIFIED");
        } finally {
            if (domain != null) {
                try {
                    domain.free();
                } catch (LibvirtException e) {
                    logger.debug("Unable to release same-host migration domain reference", e);
                }
            }
            lock.unlock();
        }
    }

    private void validateDisks(List<Disk> disks) {
        Set<String> devices = new HashSet<>();
        Set<String> paths = new HashSet<>();
        if (disks == null || disks.isEmpty() || disks.stream().anyMatch(disk ->
                disk == null || disk.getDevice() == null || !disk.getDevice().matches("[a-z][a-z0-9]*")
                        || !devices.add(disk.getDevice()) || disk.getCapacity() <= 0
                        || !validPath(disk.getSource()) || !validPath(disk.getTarget())
                        || disk.isSourceKrbd() && disk.getSourcePool().equals(disk.getTargetPool())
                        || !paths.add(disk.getSource()) || !paths.add(disk.getTarget()))) {
            throw new IllegalArgumentException("SAME_HOST_DISK_PLAN_INVALID");
        }
    }

    private boolean validPath(String path) {
        return path != null && path.matches("/[a-zA-Z0-9._/-]+")
                && path.equals(Path.of(path).normalize().toString());
    }

    private String mirrorTarget(LibvirtComputingResource resource, Disk disk) throws IOException {
        updateKrbd(resource, disk, false, RbdLiveDiskCommand.Action.Verify);
        if (disk.isTargetKrbd()) {
            updateKrbd(resource, disk, true, RbdLiveDiskCommand.Action.Map);
            return "<disk type='block' device='disk'><driver name='qemu' type='raw'/>"
                    + "<source dev='" + disk.getTarget() + "'/></disk>";
        }
        Path target = Path.of(disk.getTarget());
        if (!Files.isRegularFile(target) || !target.toRealPath().equals(target)) {
            throw new IllegalStateException("SAME_HOST_TARGET_FILE_UNVERIFIED");
        }
        return "<disk type='file' device='disk'><driver name='qemu' type='" + (disk.isTargetRaw() ? "raw" : "qcow2") + "'/>"
                + "<source file='" + disk.getTarget() + "'/></disk>";
    }

    private void updateKrbd(LibvirtComputingResource resource, Disk disk, boolean target, RbdLiveDiskCommand.Action action) throws IOException {
        String uuid = target ? disk.getTargetPool() : disk.getSourcePool();
        if (uuid == null) {
            return;
        }
        Path alias = Path.of(target ? disk.getTarget() : disk.getSource());
        KVMStoragePool pool = resource.getStoragePoolMgr().getStoragePoolByUuid(uuid);
        String image = alias.getFileName().toString();
        if (pool.getType() != StoragePoolType.RBD
                || !alias.equals(Path.of("/dev/rbd", pool.getSourceDir(), image))) {
            throw new IllegalStateException("SAME_HOST_KRBD_POOL_UNVERIFIED");
        }
        new RbdVolumeAllocation().updateKrbdMapping(pool, image, disk.getCapacity(), action);
    }

    private void releaseKrbd(LibvirtComputingResource resource, List<Disk> disks, Map<String, Observation> states, boolean switched)
            throws IOException {
        State expected = switched ? State.TARGET : State.SOURCE;
        if (states.values().stream().anyMatch(state -> state.getState() != expected)) {
            throw new IllegalStateException("SAME_HOST_WRITE_PATH_UNVERIFIED");
        }
        for (Disk disk : disks) {
            updateKrbd(resource, disk, switched, RbdLiveDiskCommand.Action.Verify);
            updateKrbd(resource, disk, !switched, RbdLiveDiskCommand.Action.Release);
        }
    }

    private void verifySwitchedKrbd(LibvirtComputingResource resource, List<Disk> disks, Map<String, Observation> states)
            throws IOException {
        if (states.values().stream().allMatch(state -> state.getState() == State.TARGET)) {
            for (Disk disk : disks) {
                updateKrbd(resource, disk, true, RbdLiveDiskCommand.Action.Verify);
            }
        }
    }

    private Map<String, Observation> inspect(Domain domain, List<Disk> disks) throws Exception {
        var builder = ParserUtils.getSaferDocumentBuilderFactory().newDocumentBuilder();
        Element runtime = builder.parse(new InputSource(new StringReader(domain.getXMLDesc(0)))).getDocumentElement();
        Map<String, Observation> result = new HashMap<>();
        for (Disk disk : disks) {
            Element attached = findDisk(runtime, disk.getDevice());
            if (domain.blockInfo(disk.getDevice()).getCapacity() != disk.getCapacity()) {
                throw new IllegalStateException("SAME_HOST_DISK_FORMAT_UNVERIFIED");
            }
            Element mirror = directChild(attached, "mirror");
            if (mirror == null && matchesDiskPath(disk.getTarget(), attached, disk.isTargetKrbd())) {
                verifyDiskFormat(attached, disk.isTargetKrbd(), disk.isTargetRaw());
                if (domain.isPersistent() == 1) {
                    Element inactive = builder.parse(new InputSource(new StringReader(domain.getXMLDesc(Domain.XMLFlags.INACTIVE)))).getDocumentElement();
                    Element persistent = findDisk(inactive, disk.getDevice());
                    if (!matchesDiskPath(disk.getTarget(), persistent, disk.isTargetKrbd())) {
                        throw new IllegalStateException("SAME_HOST_PERSISTENT_DISK_UNVERIFIED");
                    }
                    verifyDiskFormat(persistent, disk.isTargetKrbd(), disk.isTargetRaw());
                }
                result.put(disk.getDevice(), new Observation(State.TARGET, 0, 0));
            } else if (matchesDiskPath(disk.getSource(), attached, disk.isSourceKrbd())) {
                verifyDiskFormat(attached, disk.isSourceKrbd(), disk.isSourceRaw());
                if (mirror == null) {
                    result.put(disk.getDevice(), new Observation(State.SOURCE, 0, 0));
                } else {
                    if (!"copy".equals(mirror.getAttribute("job")) || !matchesDiskPath(disk.getTarget(), mirror, disk.isTargetKrbd())) {
                        throw new IllegalStateException("SAME_HOST_UNEXPECTED_BLOCK_JOB");
                    }
                    DomainBlockJobInfo info = domain.getBlockJobInfo(disk.getDevice(), 0);
                    State state = "yes".equals(mirror.getAttribute("ready")) ? State.READY : State.COPYING;
                    result.put(disk.getDevice(), new Observation(state, info == null ? 0 : info.cur, info == null ? 0 : info.end));
                }
            } else {
                throw new IllegalStateException("SAME_HOST_WRITE_PATH_UNVERIFIED");
            }
        }
        return result;
    }

    private Element findDisk(Element domain, String device) {
        Element devices = directChild(domain, "devices");
        for (Node node = devices.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element) {
                Element disk = (Element) node;
                Element target = directChild(disk, "target");
                if ("disk".equals(disk.getTagName()) && "disk".equals(disk.getAttribute("device"))
                        && target != null && device.equals(target.getAttribute("dev"))) {
                    return disk;
                }
            }
        }
        throw new IllegalStateException("SAME_HOST_DISK_NOT_FOUND");
    }

    private void verifyDiskFormat(Element disk, boolean krbd, boolean raw) {
        Element driver = directChild(disk, "driver");
        Element backing = directChild(disk, "backingStore");
        if (!(krbd ? "block" : "file").equals(disk.getAttribute("type"))
                || driver == null || !(raw ? "raw" : "qcow2").equals(driver.getAttribute("type"))
                || backing != null && (backing.hasAttribute("type") || directChild(backing, "source") != null)) {
            throw new IllegalStateException("SAME_HOST_DISK_FORMAT_UNVERIFIED");
        }
    }

    private boolean matchesDiskPath(String expected, Element disk, boolean krbd) throws IOException {
        Element source = directChild(disk, "source");
        String actual = (source == null ? disk : source).getAttribute(krbd ? "dev" : "file");
        return expected.equals(actual) || krbd && actual.matches("/dev/rbd[0-9]+")
                && Files.exists(Path.of(expected)) && Files.isSameFile(Path.of(expected), Path.of(actual));
    }

    private Element directChild(Element parent, String tag) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element && tag.equals(((Element) node).getTagName())) {
                return (Element) node;
            }
        }
        return null;
    }
}
