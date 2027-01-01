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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.apache.cloudstack.command.SameHostStorageMigrationAnswer;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand.Action;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand.Disk;
import org.apache.cloudstack.command.SameHostStorageMigrationCommand.State;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.DomainBlockInfo;
import org.libvirt.DomainInfo;

import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;

public class LibvirtSameHostStorageMigrationWrapperTest {
    private static final String NAME = "i-2-1359-VM";
    private static final String UUID = "6d07eb0b-fc4c-4277-a8bf-9f0a915776e5";
    private static final long SIZE = 1073741824L;
    private static final Disk ROOT = new Disk("sda", "/local/root", "/gfs/root", SIZE);
    private static final Disk DATA = new Disk("sdb", "/local/data", "/gfs/data", SIZE);
    private final LibvirtComputingResource resource = mock(LibvirtComputingResource.class);
    private final Domain domain = mock(Domain.class);
    private final LibvirtSameHostStorageMigrationWrapper wrapper = new LibvirtSameHostStorageMigrationWrapper();
    @Rule
    public TemporaryFolder targets = new TemporaryFolder();

    @Before
    public void registerRuntime() throws Exception {
        var helper = mock(LibvirtUtilitiesHelper.class);
        var connection = mock(Connect.class);
        when(resource.getLibvirtUtilitiesHelper()).thenReturn(helper);
        when(helper.getConnectionByVmName(NAME)).thenReturn(connection);
        when(connection.domainLookupByName(NAME)).thenReturn(domain);
        when(domain.getUUIDString()).thenReturn(UUID);
        var information = new DomainInfo();
        information.state = DomainInfo.DomainState.VIR_DOMAIN_RUNNING;
        when(domain.getInfo()).thenReturn(information);
        var block = mock(DomainBlockInfo.class);
        when(block.getCapacity()).thenReturn(SIZE);
        when(domain.blockInfo("sda")).thenReturn(block);
        when(domain.blockInfo("sdb")).thenReturn(block);
    }

    @Test
    public void startsBlockCopyWithANativeParameter() throws Exception {
        String target = targets.newFile().getCanonicalPath();
        when(domain.getXMLDesc(0)).thenReturn(layout(ROOT.getSource(), DATA.getSource(), null));
        var start = new SameHostStorageMigrationCommand(Action.Start, NAME, UUID,
                List.of(new Disk("sda", ROOT.getSource(), target, SIZE)), "start-copy");
        assertTrue(wrapper.execute(start, resource).getResult());
        verify(domain).blockCopy(eq("sda"), argThat(xml -> xml.contains(target)),
                argThat(parameters -> parameters.length == 1 && "bandwidth".equals(parameters[0].field)),
                eq(Domain.BlockCopyFlags.REUSE_EXT | Domain.BlockCopyFlags.TRANSIENT_JOB));
    }

    @Test
    public void rawFileTargetUsesRawDriver() throws Exception {
        String target = targets.newFile().getCanonicalPath();
        when(domain.getXMLDesc(0)).thenReturn(layout(ROOT.getSource(), DATA.getSource(), null));
        var start = new SameHostStorageMigrationCommand(Action.Start, NAME, UUID,
                List.of(new Disk("sda", ROOT.getSource(), target, SIZE, null, null, false, true)), "raw-target");
        assertTrue(wrapper.execute(start, resource).getResult());
        verify(domain).blockCopy(eq("sda"), argThat(xml -> xml.contains(target) && xml.contains("type='raw'")),
                argThat(parameters -> parameters.length == 1 && "bandwidth".equals(parameters[0].field)),
                eq(Domain.BlockCopyFlags.REUSE_EXT | Domain.BlockCopyFlags.TRANSIENT_JOB));
    }

    @Test
    public void rawFileRequiresExplicitFormatAndAllocationProbe() throws Exception {
        var probe = SameHostStorageMigrationCommand.probeAllocation();
        assertEquals(SameHostStorageMigrationCommand.ALLOCATION_CAPABILITY, wrapper.execute(probe, resource).getDetails());
        assertEquals(SameHostStorageMigrationCommand.FORMAT_CONVERSION_CAPABILITY,
                wrapper.execute(SameHostStorageMigrationCommand.probeConversion(), resource).getDetails());
        when(domain.getXMLDesc(0)).thenReturn(layout(ROOT.getSource(), DATA.getSource(), null).replace("type='qcow2'", "type='raw'"));
        var raw = new Disk("sda", ROOT.getSource(), ROOT.getTarget(), SIZE, null, null, true, false);
        assertTrue(wrapper.execute(new SameHostStorageMigrationCommand(Action.Inspect, NAME, UUID, List.of(raw)), resource).getResult());
        assertFalse(wrapper.execute(new SameHostStorageMigrationCommand(Action.Inspect, NAME, UUID, List.of(ROOT)), resource).getResult());
    }

    @Test
    public void resumesOnlyTheUnswitchedDiskAfterALostResponse() throws Exception {
        when(domain.getXMLDesc(0)).thenReturn(layout(ROOT.getTarget(), DATA.getSource(), "yes"), layout(ROOT.getTarget(), DATA.getTarget(), null));
        var reply = (SameHostStorageMigrationAnswer)wrapper.execute(command(Action.Pivot), resource);
        assertEquals(State.TARGET, reply.getDisks().get("sda").getState());
        assertEquals(State.TARGET, reply.getDisks().get("sdb").getState());
        verify(domain, never()).blockJobAbort("sda", Domain.BlockJobAbortFlags.PIVOT);
        verify(domain).blockJobAbort("sdb", Domain.BlockJobAbortFlags.PIVOT);
    }

    @Test
    public void refusesToPivotIfAnyDiskIsStillCopying() throws Exception {
        when(domain.getXMLDesc(0)).thenReturn(layout(ROOT.getTarget(), DATA.getSource(), "no"));
        assertFalse(wrapper.execute(command(Action.Pivot), resource).getResult());
        verify(domain, never()).blockJobAbort("sdb", Domain.BlockJobAbortFlags.PIVOT);
    }

    @Test
    public void aPartialSwitchCannotBeAborted() throws Exception {
        when(domain.getXMLDesc(0)).thenReturn(layout(ROOT.getTarget(), DATA.getSource(), "yes"));
        assertFalse(wrapper.execute(command(Action.Abort), resource).getResult());
        verify(domain, never()).blockJobAbort("sdb", 0);
    }

    @Test
    public void observesTheRawKrbdMirrorByItsBlockDevice() throws Exception {
        String original = "/dev/rbd/old/volume";
        String destination = "/dev/rbd/new/volume";
        var disk = new Disk("sda", original, destination, SIZE, "source-pool", "target-pool");
        String mirror = "<mirror job='copy' ready='yes'><source dev='" + destination + "'/></mirror>";
        when(domain.getXMLDesc(0)).thenReturn(blockLayout(original, mirror));
        var command = new SameHostStorageMigrationCommand(Action.Inspect, NAME, UUID, List.of(disk));
        var answer = (SameHostStorageMigrationAnswer)wrapper.execute(command, resource);
        assertEquals(State.READY, answer.getDisks().get("sda").getState());
    }

    @Test
    public void prohibitsReleasingAnAttachedKrbdSource() throws Exception {
        String original = "/dev/rbd/old/volume";
        var disk = new Disk("sda", original, "/dev/rbd/new/volume", SIZE, "source-pool", "target-pool");
        when(domain.getXMLDesc(0)).thenReturn(blockLayout(original, ""));
        var command = new SameHostStorageMigrationCommand(Action.ReleaseSources, NAME, UUID, List.of(disk), "test-release");
        assertFalse(wrapper.execute(command, resource).getResult());
        verify(resource, never()).getStoragePoolMgr();
    }

    @Test
    public void probesMixedFormatsWithoutChangingLegacyCapability() {
        assertEquals(SameHostStorageMigrationCommand.KRBD_CAPABILITY,
                wrapper.execute(new SameHostStorageMigrationCommand(Action.Probe, null, null, List.of()), resource).getDetails());
        assertEquals(SameHostStorageMigrationCommand.FORMAT_CONVERSION_CAPABILITY,
                wrapper.execute(SameHostStorageMigrationCommand.probeConversion(), resource).getDetails());
    }

    @Test
    public void observesQcow2ToKrbdMirrorOnTheVolumeDevice() throws Exception {
        String path = "/dev/rbd/target/root";
        String mirror = "<mirror job='copy' ready='yes'><source dev='" + path + "'/></mirror>";
        String qcow2 = "<domain><devices>" + disk("sda", ROOT.getSource(), mirror) + "</devices></domain>";
        when(domain.getXMLDesc(0)).thenReturn(qcow2);
        var disk = new Disk("sda", ROOT.getSource(), path, SIZE, null, "rbd-target");
        var command = new SameHostStorageMigrationCommand(Action.Inspect, NAME, UUID, List.of(disk));
        var result = (SameHostStorageMigrationAnswer)wrapper.execute(command, resource);
        assertEquals(State.READY, result.getDisks().get("sda").getState());
    }

    @Test
    public void observesKrbdToQcow2MirrorOnTheVolumeDevice() throws Exception {
        String path = "/dev/rbd/source/root";
        String mirror = "<mirror job='copy' ready='yes'><source file='" + ROOT.getTarget() + "'/></mirror>";
        when(domain.getXMLDesc(0)).thenReturn(blockLayout(path, mirror));
        var disk = new Disk("sda", path, ROOT.getTarget(), SIZE, "rbd-source", null);
        var command = new SameHostStorageMigrationCommand(Action.Inspect, NAME, UUID, List.of(disk));
        var result = (SameHostStorageMigrationAnswer)wrapper.execute(command, resource);
        assertEquals(State.READY, result.getDisks().get("sda").getState());
    }

    @Test
    public void rejectsAConvertedPersistentDiskWithStaleFormat() throws Exception {
        String source = "/dev/rbd/source/root";
        String target = "<domain><devices>" + disk("sda", ROOT.getTarget(), "") + "</devices></domain>";
        when(domain.getXMLDesc(0)).thenReturn(target);
        when(domain.isPersistent()).thenReturn(1);
        when(domain.getXMLDesc(Domain.XMLFlags.INACTIVE)).thenReturn(target.replace("type='qcow2'", "type='raw'"));
        var disk = new Disk("sda", source, ROOT.getTarget(), SIZE, "rbd-source", null);
        assertFalse(wrapper.execute(new SameHostStorageMigrationCommand(Action.Inspect, NAME, UUID, List.of(disk)), resource).getResult());
    }

    private String blockLayout(String path, String mirror) {
        return "<domain><devices><disk type='block' device='disk'><driver type='raw'/><source dev='" + path
                + "'/><target dev='sda'/>" + mirror + "</disk></devices></domain>";
    }

    private SameHostStorageMigrationCommand command(Action action) {
        return new SameHostStorageMigrationCommand(action, NAME, UUID, List.of(ROOT, DATA), "same-host-unit");
    }

    private String layout(String root, String data, String readiness) {
        String mirror = readiness == null ? "" : "<mirror job='copy' ready='" + readiness + "'><source file='/gfs/data'/></mirror>";
        return "<domain><devices>" + disk("sda", root, "") + disk("sdb", data, mirror) + "</devices></domain>";
    }

    private String disk(String device, String path, String mirror) {
        return "<disk type='file' device='disk'><driver type='qcow2'/><source file='" + path + "'/><target dev='" + device + "'/>"
                + mirror + "</disk>";
    }
}
