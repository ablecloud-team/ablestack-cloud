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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.cloudstack.api.command.user.backup.ListExternalBackupCandidatesCmd;
import org.apache.cloudstack.api.command.user.backup.CreateAblestackVeeamBackupCmd;
import org.apache.cloudstack.api.command.user.backup.CreateNetBackupCmd;
import org.apache.cloudstack.api.command.user.backup.CreateBackupScheduleCmd;
import org.apache.cloudstack.api.response.ExternalBackupCandidatesResponse;
import org.apache.cloudstack.api.response.CreateNetBackupResponse;
import org.apache.cloudstack.backup.dao.BackupDao;
import org.apache.cloudstack.backup.dao.BackupOfferingDao;
import org.apache.cloudstack.backup.dao.BackupScheduleDao;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.framework.config.impl.ConfigDepotImpl;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.MockedStatic;
import org.mockito.MockedConstruction;
import org.springframework.test.util.ReflectionTestUtils;

import com.cloud.event.UsageEventUtils;
import com.cloud.event.ActionEventUtils;
import com.cloud.api.response.ApiResponseSerializer;
import com.cloud.host.HostVO;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.resourcelimit.CheckedReservation;
import com.cloud.utils.DateUtil;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.db.TransactionCallback;
import com.cloud.utils.db.TransactionLegacy;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.Pair;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.User;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.dao.VMInstanceDao;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

@RunWith(Parameterized.class)
public class ExternalBackupScheduleTest {
    @Parameterized.Parameters(name = "{0}")
    public static Collection<Object[]> providers() {
        return Arrays.asList(new Object[][] {{"ablestack-netbackup"}, {"ablestack-veeam"}});
    }

    private final String provider;
    private BackupManagerImpl manager;
    private BackupScheduleDao schedules;
    private BackupOfferingDao offerings;
    private VMInstanceDao vms;
    private BackupDao backups;
    private ThirdPartyBackupVolumeService placement;
    private BackupOfferingVO offering;
    private VMInstanceVO vm;
    private HostVO host;
    private List<BackupScheduleVO> scheduleRows;
    private List<VMInstanceVO> hostVms;
    private ListExternalBackupCandidatesCmd cmd;
    private ConfigDepotImpl depot;
    private ConfigDepotImpl previousDepot;

    public ExternalBackupScheduleTest(final String provider) {
        this.provider = provider;
    }

    @Before
    public void setup() {
        previousDepot = (ConfigDepotImpl) ReflectionTestUtils.getField(BackupManager.NetBackupVmScheduleEnabled, "s_depot");
        depot = mock(ConfigDepotImpl.class);
        ConfigKey.init(depot);
        when(depot.getConfigStringValue(eq(BackupManager.NetBackupVmScheduleEnabled.key()), eq(ConfigKey.Scope.Global), isNull())).thenReturn("true");
        when(depot.getConfigStringValue(eq(BackupManager.NetBackupHookTimeout.key()), eq(ConfigKey.Scope.Global), isNull())).thenReturn("86400");
        when(depot.getConfigStringValue(eq(BackupManager.AblestackVeeamVmScheduleEnabled.key()), eq(ConfigKey.Scope.Global), isNull())).thenReturn("true");
        manager = spy(new BackupManagerImpl());
        ReflectionTestUtils.setField(manager, "netBackupScheduleModeGuard", mock(NetBackupScheduleModeGuard.class));
        schedules = mock(BackupScheduleDao.class);
        offerings = mock(BackupOfferingDao.class);
        vms = mock(VMInstanceDao.class);
        backups = mock(BackupDao.class);
        ReflectionTestUtils.setField(manager, "backupScheduleDao", schedules);
        ReflectionTestUtils.setField(manager, "backupOfferingDao", offerings);
        ReflectionTestUtils.setField(manager, "vmInstanceDao", vms);
        ReflectionTestUtils.setField(manager, "backupDao", backups);
        placement = mock(ThirdPartyBackupVolumeService.class);
        ReflectionTestUtils.setField(manager, "thirdPartyBackupVolumeService", placement);
        doNothing().when(manager).validateBackupForZone(anyLong());
        host = mock(HostVO.class);
        when(host.getId()).thenReturn(14L);
        when(host.getUuid()).thenReturn("host-uuid");
        when(host.getName()).thenReturn("host-test");
        when(host.getDataCenterId()).thenReturn(1L);
        final com.cloud.host.dao.HostDao hosts = mock(com.cloud.host.dao.HostDao.class);
        when(hosts.findByName("host-test")).thenReturn(host);
        when(hosts.findById(14L)).thenReturn(host);
        ReflectionTestUtils.setField(manager, "hostDao", hosts);
        cmd = mock(ListExternalBackupCandidatesCmd.class);
        when(cmd.getProvider()).thenReturn(provider);
        when(cmd.getVmScheduleBackup()).thenReturn(null);
        when(cmd.getHostId()).thenReturn(null);
        when(cmd.getHostName()).thenReturn("host-test");
        when(cmd.getPolicyId()).thenReturn("parent-policy");
        when(cmd.getVmInclude()).thenReturn("*");
        when(cmd.getVmExclude()).thenReturn("");
        offering = mock(BackupOfferingVO.class);
        when(offering.getId()).thenReturn(2L);
        when(offering.getUuid()).thenReturn("offering-uuid");
        when(offering.getProvider()).thenReturn(provider);
        when(offering.getExternalId()).thenReturn(provider.endsWith("netbackup") ? "netbackup" : "veeam");
        when(offerings.findById(2L)).thenReturn(offering);
        vm = mock(VMInstanceVO.class);
        when(vm.getId()).thenReturn(1L);
        when(vm.getUuid()).thenReturn("vm-uuid");
        when(vm.getInstanceName()).thenReturn("i-2-1-VM");
        when(vm.getType()).thenReturn(VirtualMachine.Type.User);
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getHostId()).thenReturn(14L);
        when(vm.getLastHostId()).thenReturn(null);
        when(vm.getDataCenterId()).thenReturn(1L);
        when(vm.getBackupOfferingId()).thenReturn(2L);
        when(vms.findById(1L)).thenReturn(vm);
        scheduleRows = new ArrayList<>();
        hostVms = new ArrayList<>(List.of(vm));
        when(schedules.listAll()).thenReturn(scheduleRows);
        when(vms.listByHostId(14L)).thenReturn(hostVms);
    }

    @After
    public void restoreConfigDepot() {
        ConfigKey.init(previousDepot);
    }

    private String scheduleKey() {
        return provider.endsWith("netbackup") ? BackupManager.NetBackupVmScheduleEnabled.key()
                : BackupManager.AblestackVeeamVmScheduleEnabled.key();
    }

    private void selectMode(final boolean enabled) {
        when(cmd.getVmScheduleBackup()).thenReturn(enabled);
        when(depot.getConfigStringValue(eq(scheduleKey()), eq(ConfigKey.Scope.Global), isNull()))
                .thenReturn(Boolean.toString(enabled));
    }

    private BackupScheduleVO schedule(final long id, final long timestamp) {
        final BackupScheduleVO schedule = new BackupScheduleVO();
        ReflectionTestUtils.setField(schedule, "id", id);
        ReflectionTestUtils.setField(schedule, "vmId", 1L);
        schedule.setScheduleType((short) DateUtil.IntervalType.DAILY.ordinal());
        schedule.setSchedule("00:01");
        schedule.setTimezone("UTC");
        schedule.setScheduledTimestamp(new Date(timestamp));
        scheduleRows.add(schedule);
        return schedule;
    }

    private BackupScheduleVO validate(final String mode, final Long expectedOffering, final Long scheduleId) {
        return ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", mode, 14L, expectedOffering, scheduleId, null);
    }

    @Test
    public void configCandidatesRequireAnOfferingForNetBackup() {
        selectMode(false);
        when(vm.getBackupOfferingId()).thenReturn(null);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("CONFIG", response.getSelectionMode());
        assertEquals(provider.endsWith("netbackup") ? 0 : 1, response.getCandidates().size());
    }

    @Test
    public void explicitScheduleModeWithoutSchedulesNeverFallsBackToHostTargets() {
        selectMode(true);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(0, response.getCandidates().size());
    }

    @Test
    public void explicitHostModeUsesHostTargetsEvenWhenMoldSchedulesExist() {
        schedule(5L, 1L);
        selectMode(false);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("CONFIG", response.getSelectionMode());
        assertEquals(1, response.getCandidates().size());
        verify(schedules, never()).listAll();
    }

    @Test
    public void explicitScheduleModeStillPropagatesScheduleLookupFailure() {
        selectMode(true);
        when(schedules.listAll()).thenThrow(new CloudRuntimeException("schedule lookup unavailable"));
        assertThrows(CloudRuntimeException.class, () -> manager.listExternalBackupCandidates(cmd));
    }

    @Test
    public void explicitHostExecutionDoesNotConsumeAMoldSchedule() {
        selectMode(false);
        schedule(5L, 1L);
        final Object result = ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", "CONFIG", 14L, 2L, null, false);
        assertEquals(null, result);
        verify(schedules, never()).listAll();
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
    }

    @Test
    public void executionCannotFallbackFromExplicitScheduleMode() {
        selectMode(true);
        assertThrows(CloudRuntimeException.class, () -> ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", "CONFIG", 14L, 2L, null, true));
    }

    @Test
    public void executionCannotUseSchedulesWhenExplicitlyDisabled() {
        selectMode(false);
        schedule(5L, 1L);
        assertThrows(CloudRuntimeException.class, () -> ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", "SCHEDULE", 14L, 2L, 5L, false));
    }

    @Test
    public void globalModeIgnoresALegacyHostFlagThatDisablesGlobalScheduleMode() {
        selectMode(true);
        when(cmd.getVmScheduleBackup()).thenReturn(false);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(0, response.getCandidates().size());
    }

    @Test
    public void globalModeIgnoresALegacyHostFlagThatEnablesGlobalScheduleMode() {
        selectMode(false);
        when(cmd.getVmScheduleBackup()).thenReturn(true);
        schedule(5L, 1L);
        assertEquals("CONFIG", manager.listExternalBackupCandidates(cmd).getSelectionMode());
        verify(schedules, never()).listAll();
    }

    @Test
    public void rechecksTheGlobalModeBetweenLookupAndExecution() {
        selectMode(true);
        schedule(5L, 1L);
        assertEquals("SCHEDULE", manager.listExternalBackupCandidates(cmd).getSelectionMode());
        when(depot.getConfigStringValue(eq(scheduleKey()), eq(ConfigKey.Scope.Global), isNull())).thenReturn("false");
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
    }

    @Test
    public void stopsAConfigRequestIfGlobalSchedulesAreEnabledAfterLookup() {
        selectMode(false);
        assertEquals("CONFIG", manager.listExternalBackupCandidates(cmd).getSelectionMode());
        when(depot.getConfigStringValue(eq(scheduleKey()), eq(ConfigKey.Scope.Global), isNull())).thenReturn("true");
        assertThrows(CloudRuntimeException.class, () -> validate("CONFIG", 2L, null));
    }

    @Test
    public void globalHostModeDoesNotConsumeSchedulesAddedAfterLookup() {
        selectMode(false);
        assertEquals("CONFIG", manager.listExternalBackupCandidates(cmd).getSelectionMode());
        schedule(5L, 1L);
        assertEquals(null, ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", "CONFIG", 14L, 2L, null, false));
        verify(schedules, never()).listAll();
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
    }

    @Test
    public void executionUsesTheGlobalModeEvenIfALegacyRequestFlagDisagrees() {
        schedule(5L, 1L);
        selectMode(true);
        assertNotNull(ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", "SCHEDULE", 14L, 2L, 5L, false));
        selectMode(false);
        assertEquals(null, ReflectionTestUtils.invokeMethod(manager, "validateExternalBackupExecution", vm, provider,
                "parent-policy", "CONFIG", 14L, 2L, null, true));
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
    }

    @Test
    public void providerGlobalModesAreIndependent() {
        selectMode(true);
        final String otherKey = provider.endsWith("netbackup") ? BackupManager.AblestackVeeamVmScheduleEnabled.key()
                : BackupManager.NetBackupVmScheduleEnabled.key();
        when(depot.getConfigStringValue(eq(otherKey), eq(ConfigKey.Scope.Global), isNull())).thenReturn("false");
        assertEquals("SCHEDULE", manager.listExternalBackupCandidates(cmd).getSelectionMode());
    }

    @Test
    public void defaultGlobalModeUsesProviderDefaultAndIgnoresALegacyHostFlag() {
        when(depot.getConfigStringValue(eq(scheduleKey()), eq(ConfigKey.Scope.Global), isNull())).thenReturn(null);
        when(cmd.getVmScheduleBackup()).thenReturn(true);
        schedule(5L, 1L);
        assertEquals(provider.endsWith("netbackup") ? "SCHEDULE" : "CONFIG", manager.listExternalBackupCandidates(cmd).getSelectionMode());
        if (provider.endsWith("veeam")) { verify(schedules, never()).listAll(); }
    }

    @Test
    public void apiSerializationPreservesModeAndEmptyCandidateList() {
        final ExternalBackupCandidatesResponse response = new ExternalBackupCandidatesResponse(true, List.of());
        response.setResponseName("listexternalbackupcandidatesresponse");
        response.setObjectName("externalbackupcandidates");
        final String json = ApiResponseSerializer.toJSONSerializedString(response, new StringBuilder());
        final JsonObject body = JsonParser.parseString(json).getAsJsonObject()
                .getAsJsonObject("listexternalbackupcandidatesresponse").getAsJsonObject("externalbackupcandidates");
        assertEquals("SCHEDULE", body.get("selectionmode").getAsString());
        assertEquals(0, body.getAsJsonArray("candidate").size());
    }

    @Test
    public void netBackupAcceptanceSerializesTheBackupUuidAlongsideSuccess() {
        final CreateNetBackupResponse response = new CreateNetBackupResponse();
        response.setResponseName("createnetbackupresponse");
        response.setBackupId("07d03010-a77d-4e72-82c7-1c6c02d767db");
        final String json = ApiResponseSerializer.toJSONSerializedString(response, new StringBuilder());
        final JsonObject body = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("createnetbackupresponse");
        assertEquals(true, body.get("success").getAsBoolean());
        assertEquals(response.getBackupId(), body.get("backupid").getAsString());
    }

    @Test
    public void futureSchedulePreventsConfigurationFallback() {
        schedule(5L, System.currentTimeMillis() + 3600000);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(0, response.getCandidates().size());
    }

    @Test
    public void dueStoppedVmIsSelectedOnItsLastHostWithoutConsumingSchedule() {
        schedule(5L, 1L);
        selectMode(true);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(14L);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(1, response.getCandidates().size());
        assertEquals("host-uuid", ReflectionTestUtils.getField(response.getCandidates().get(0), "hostId"));
        assertNotNull(validate("SCHEDULE", 2L, 5L));
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
    }

    @Test
    public void stoppedVmWithoutCurrentHostIsIncludedInExplicitHostMode() {
        selectMode(false);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(14L);
        when(vm.getBackupOfferingId()).thenReturn(null);
        hostVms.clear();
        when(vms.listByLastHostIdAndStates(14L, VirtualMachine.State.Stopped)).thenReturn(List.of(vm));
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("CONFIG", response.getSelectionMode());
        assertEquals(provider.endsWith("netbackup") ? 0 : 1, response.getCandidates().size());
        verify(schedules, never()).listAll();
    }

    @Test
    public void stoppedVmWithAFutureScheduleDoesNotEnableHostFallback() {
        schedule(5L, System.currentTimeMillis() + 3600000);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(14L);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(0, response.getCandidates().size());
    }

    @Test
    public void hostModeDoesNotDuplicateAStoppedVmReturnedByBothQueries() {
        selectMode(false);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getLastHostId()).thenReturn(14L);
        when(vms.listByLastHostIdAndStates(14L, VirtualMachine.State.Stopped)).thenReturn(List.of(vm));
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void stoppedVmBelongsOnlyToItsLastHostEvenWithAStaleCurrentHost() {
        schedule(5L, 1L);
        selectMode(true);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(15L);
        when(vm.getLastHostId()).thenReturn(14L);
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        when(host.getId()).thenReturn(15L);
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void stoppedVmWithoutHostHistoryCannotBeClaimedByAHostPolicy() {
        schedule(5L, 1L);
        selectMode(true);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(null);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(0, response.getCandidates().size());
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
    }

    @Test
    public void hostlessVmIsDiscoveredFromZoneInventoryInHostMode() {
        selectMode(false);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        hostVms.clear();
        when(vms.listByZoneIdAndType(1L, VirtualMachine.Type.User)).thenReturn(List.of(vm));
        when(placement.resolveHostPolicyBackupHost(eq(vm), eq(provider), eq("parent-policy"), any(), any())).thenReturn(host);
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        verify(schedules, never()).listAll();
    }

    @Test
    public void dueHostlessVmUsesItsRecordedPlacementInScheduleMode() {
        schedule(5L, 1L);
        selectMode(true);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(placement.resolveHostPolicyBackupHost(eq(vm), eq(provider), eq("parent-policy"), any(), any())).thenReturn(host);
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        assertNotNull(validate("SCHEDULE", 2L, 5L));
    }

    @Test
    public void anotherHostsPlacementCannotBeDispatchedByThisHook() {
        selectMode(false);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        hostVms.clear();
        when(vms.listByZoneIdAndType(1L, VirtualMachine.Type.User)).thenReturn(List.of(vm));
        HostVO other = mock(HostVO.class);
        when(other.getId()).thenReturn(15L);
        when(placement.resolveHostPolicyBackupHost(eq(vm), eq(provider), eq("parent-policy"), any(), any())).thenReturn(other);
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        assertThrows(CloudRuntimeException.class, () -> validate("CONFIG", 2L, null));
    }

    @Test
    public void deferredPlacementDoesNotCreateOrDispatchAHostTarget() {
        selectMode(false);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        hostVms.clear();
        when(vms.listByZoneIdAndType(1L, VirtualMachine.Type.User)).thenReturn(List.of(vm));
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void excludedHostlessVmCannotBeClaimedBeforeTheHookAppliesItsFilter() {
        org.junit.Assume.assumeTrue(provider.endsWith("veeam"));
        selectMode(false);
        when(cmd.getVmExclude()).thenReturn("i-2-*-VM");
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        hostVms.clear();
        when(vms.listByZoneIdAndType(1L, VirtualMachine.Type.User)).thenReturn(List.of(vm));
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        verify(placement, never()).resolveHostPolicyBackupHost(any(), any(), any(), any(), any());
    }

    @Test
    public void scheduleModeIgnoresTheConfigurationExcludeAllSentinelBeforePlacement() {
        schedule(5L, 1L);
        selectMode(true);
        when(cmd.getVmInclude()).thenReturn("other-vm");
        when(cmd.getVmExclude()).thenReturn("*");
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(placement.resolveHostPolicyBackupHost(eq(vm), eq(provider), eq("parent-policy"), any(), any())).thenReturn(host);
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void includePatternsPreserveEachProvidersHostFilterSemantics() {
        selectMode(false);
        when(cmd.getVmInclude()).thenReturn("i-2-*-VM");
        assertEquals(provider.endsWith("netbackup") ? 1 : 0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        when(cmd.getVmInclude()).thenReturn("another-vm,*");
        assertEquals(provider.endsWith("netbackup") ? 1 : 0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void netbackupUsesExplicitOfferingAssignmentInsteadOfHostFilters() {
        org.junit.Assume.assumeTrue(provider.endsWith("netbackup"));
        selectMode(false);
        when(cmd.getVmInclude()).thenReturn("unrelated-vm");
        when(cmd.getVmExclude()).thenReturn("*");
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        when(vm.getBackupOfferingId()).thenReturn(null);
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        assertThrows(CloudRuntimeException.class, () -> validate("CONFIG", null, null));
        verify(vm, never()).setBackupOfferingId(anyLong());
    }

    @Test
    public void olderConfigurationHooksCannotClaimHostlessVmsWithoutFilterContext() {
        org.junit.Assume.assumeTrue(provider.endsWith("veeam"));
        selectMode(false);
        when(cmd.getVmInclude()).thenReturn(null);
        when(cmd.getVmExclude()).thenReturn(null);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        hostVms.clear();
        when(vms.listByZoneIdAndType(1L, VirtualMachine.Type.User)).thenReturn(List.of(vm));
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        verify(placement, never()).resolveHostPolicyBackupHost(any(), any(), any(), any(), any());
    }

    @Test
    public void transitioningAndDestroyedVmsAreNeverSelectedOrExecuted() {
        schedule(5L, 1L);
        when(vm.getLastHostId()).thenReturn(14L);
        for (final VirtualMachine.State state : List.of(VirtualMachine.State.Starting, VirtualMachine.State.Stopping,
                VirtualMachine.State.Migrating, VirtualMachine.State.Shutdown, VirtualMachine.State.Destroyed)) {
            when(vm.getState()).thenReturn(state);
            for (boolean scheduled : new boolean[] {true, false}) {
                selectMode(scheduled);
                assertEquals(state.name(), 0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
            }
            assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
        }
    }

    @Test
    public void stoppedVmHostAndStateAreRecheckedBeforeExecution() {
        schedule(5L, 1L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(14L);
        assertNotNull(validate("SCHEDULE", 2L, 5L));
        when(vm.getLastHostId()).thenReturn(15L);
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
        when(vm.getLastHostId()).thenReturn(14L);
        when(vm.getState()).thenReturn(VirtualMachine.State.Starting);
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
        when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        when(vm.getHostId()).thenReturn(15L);
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
    }

    @Test
    public void dueSchedulesSelectVmOnceAndAreNotConsumedByLookup() {
        schedule(5L, 1L);
        schedule(6L, 2L);
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(1, response.getCandidates().size());
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
    }

    @Test
    public void otherSolutionOfferingIsExcluded() {
        selectMode(false);
        when(offering.getProvider()).thenReturn("ablestack-commvault");
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void customOfferingMustMatchParentPolicy() {
        selectMode(false);
        when(offering.getExternalId()).thenReturn("other-policy");
        assertEquals(0, manager.listExternalBackupCandidates(cmd).getCandidates().size());
        when(offering.getExternalId()).thenReturn("parent-policy");
        assertEquals(1, manager.listExternalBackupCandidates(cmd).getCandidates().size());
    }

    @Test
    public void globalScheduleModeStaysEnabledForHostsWithoutMatchingSchedules() {
        schedule(5L, 1L);
        when(vm.getHostId()).thenReturn(15L);
        assertEquals("SCHEDULE", manager.listExternalBackupCandidates(cmd).getSelectionMode());
    }

    @Test
    public void activeBackupIsExcludedWithoutConfigurationFallback() {
        schedule(5L, 1L);
        final BackupVO active = mock(BackupVO.class);
        when(active.getStatus()).thenReturn(Backup.Status.BackingUp);
        when(backups.listByVmIdAndOffering(1L, 1L, 2L)).thenReturn(List.of(active));
        final ExternalBackupCandidatesResponse response = manager.listExternalBackupCandidates(cmd);
        assertEquals("SCHEDULE", response.getSelectionMode());
        assertEquals(0, response.getCandidates().size());
    }

    @Test
    public void scheduleQueryFailurePropagatesWithoutConfigurationFallback() {
        when(schedules.listAll()).thenThrow(new CloudRuntimeException("database unavailable"));
        assertThrows(CloudRuntimeException.class, () -> manager.listExternalBackupCandidates(cmd));
    }

    @Test
    public void scheduledExecutionRequiresSameOfferingAndDueSchedule() {
        schedule(5L, 1L);
        assertNotNull(validate("SCHEDULE", 2L, 5L));
        when(vm.getBackupOfferingId()).thenReturn(null);
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
    }

    @Test
    public void consumedOrDeletedScheduleCannotBeExecuted() {
        final BackupScheduleVO schedule = schedule(5L, System.currentTimeMillis() + 3600000);
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
        schedule.setScheduledTimestamp(new Date(1L));
        scheduleRows.clear();
        assertThrows(CloudRuntimeException.class, () -> validate("SCHEDULE", 2L, 5L));
    }

    @Test
    public void configExecutionStopsWhenGlobalScheduleModeIsEnabled() {
        schedule(5L, System.currentTimeMillis() + 3600000);
        assertThrows(CloudRuntimeException.class, () -> validate("CONFIG", 2L, null));
    }

    @Test
    public void movedVmCannotBeExecuted() {
        selectMode(false);
        when(vm.getHostId()).thenReturn(15L);
        assertThrows(CloudRuntimeException.class, () -> validate("CONFIG", 2L, null));
    }

    @Test
    public void existingOfferingIsRetainedWithoutReassignment() {
        assertSame(offering, ReflectionTestUtils.invokeMethod(manager, "resolveExternalBackupOffering", vm, provider, true));
        verify(offerings, never()).findByExternalId(any(), anyLong());
        verify(vm, never()).setBackupOfferingId(anyLong());
    }

    @Test
    public void scheduledModeNeverAutoAssigns() {
        when(vm.getBackupOfferingId()).thenReturn(null);
        assertThrows(CloudRuntimeException.class,
                () -> ReflectionTestUtils.invokeMethod(manager, "resolveExternalBackupOffering", vm, provider, false));
        verify(vm, never()).setBackupOfferingId(anyLong());
    }

    @Test
    public void configModeAssignsDefaultOfferingOnlyToAnUnassignedVm() {
        if (provider.endsWith("netbackup")) {
            when(vm.getBackupOfferingId()).thenReturn(null);
            assertThrows(CloudRuntimeException.class, () -> ReflectionTestUtils.invokeMethod(manager, "resolveExternalBackupOffering", vm, provider, true));
            verify(offerings, never()).findByExternalId(any(), anyLong());
            return;
        }
        when(vm.getBackupOfferingId()).thenReturn(null);
        when(offerings.findByExternalId(offering.getExternalId(), 1L)).thenReturn(offering);
        final BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.assignVMToBackupOffering(vm, offering)).thenReturn(true);
        final Map<String, BackupProvider> providers = new HashMap<>();
        providers.put(provider, backupProvider);
        ReflectionTestUtils.setField(manager, "backupProvidersMap", providers);
        ReflectionTestUtils.setField(manager, "volumeDao", mock(VolumeDao.class));
        when(vms.update(1L, vm)).thenReturn(true);
        try (MockedStatic<Transaction> transaction = mockStatic(Transaction.class);
                MockedStatic<UsageEventUtils> usage = mockStatic(UsageEventUtils.class)) {
            transaction.when(() -> Transaction.execute(eq(TransactionLegacy.CLOUD_DB), any(TransactionCallback.class)))
                    .thenAnswer(invocation -> ((TransactionCallback<?>) invocation.getArgument(1)).doInTransaction(null));
            assertSame(offering, ReflectionTestUtils.invokeMethod(manager, "resolveExternalBackupOffering", vm, provider, true));
            verify(vm).setBackupOfferingId(2L);
            verify(backupProvider).assignVMToBackupOffering(vm, offering);
        }
    }

    @Test
    public void schedulesAcceptAndPersistQuiesceEnabledAndDisabled() {
        ReflectionTestUtils.setField(manager, "backupVolumeGuard", mock(BackupVolumeGuard.class));
        ReflectionTestUtils.setField(manager, "backupSnapshotGuard", mock(BackupSnapshotGuard.class));
        ReflectionTestUtils.setField(manager, "accountManager", mock(AccountManager.class));
        ReflectionTestUtils.setField(manager, "ablestackBackupOperationGuard", mock(AblestackBackupOperationGuard.class));
        when(schedules.persist(any(BackupScheduleVO.class))).thenAnswer(call -> call.getArgument(0));
        final BackupProvider scheduledProvider = mock(BackupProvider.class);
        doReturn(scheduledProvider).when(manager).getBackupProvider(provider);
        CallContext.register(mock(User.class), mock(Account.class));
        try {
            for (boolean quiesce : new boolean[] {true, false}) {
                final CreateBackupScheduleCmd request = mock(CreateBackupScheduleCmd.class);
                when(request.getVmId()).thenReturn(1L);
                when(request.getIntervalType()).thenReturn(DateUtil.IntervalType.DAILY);
                when(request.getSchedule()).thenReturn("00:01");
                when(request.getTimezone()).thenReturn("UTC");
                when(request.getMaxBackups()).thenReturn(provider.endsWith("veeam") ? 2 : null);
                when(request.getVeeamFullRetentionDays()).thenReturn(null);
                when(request.getVeeamIncrementalRetentionDays()).thenReturn(null);
                if (provider.endsWith("veeam")) {
                    doReturn(2).when(manager).validateAndGetDefaultBackupRetentionIfRequired(eq(2), eq(offering), eq(vm));
                }
                when(request.getQuiesceVM()).thenReturn(quiesce);
                final BackupSchedule saved = manager.configureBackupSchedule(request);
                assertNotNull(saved);
                assertEquals(Boolean.valueOf(quiesce), saved.getQuiesceVM());
                assertEquals(provider.endsWith("veeam") ? 2 : 0, saved.getMaxBackups());
                assertEquals(null, saved.getVeeamFullRetentionDays());
                assertEquals(null, saved.getVeeamIncrementalRetentionDays());
            }
            if (provider.endsWith("veeam")) {
                verify(scheduledProvider, times(2)).ensureVmScheduleParentJob(host, offering, 1);
            }
        } finally {
            CallContext.unregister();
        }
    }

    @Test
    public void veeamScheduleFailureDoesNotPersistTheMoldSchedule() {
        if (!provider.endsWith("veeam")) {
            return;
        }
        ReflectionTestUtils.setField(manager, "backupVolumeGuard", mock(BackupVolumeGuard.class));
        ReflectionTestUtils.setField(manager, "backupSnapshotGuard", mock(BackupSnapshotGuard.class));
        ReflectionTestUtils.setField(manager, "accountManager", mock(AccountManager.class));
        ReflectionTestUtils.setField(manager, "ablestackBackupOperationGuard", mock(AblestackBackupOperationGuard.class));
        final BackupProvider scheduledProvider = mock(BackupProvider.class);
        doReturn(scheduledProvider).when(manager).getBackupProvider(provider);
        doThrow(new CloudRuntimeException("Veeam Job unavailable"))
                .when(scheduledProvider).ensureVmScheduleParentJob(host, offering, 19);
        final CreateBackupScheduleCmd request = mock(CreateBackupScheduleCmd.class);
        when(request.getVmId()).thenReturn(1L);
        when(request.getIntervalType()).thenReturn(DateUtil.IntervalType.HOURLY);
        when(request.getSchedule()).thenReturn("18");
        when(request.getTimezone()).thenReturn("UTC");
        when(request.getMaxBackups()).thenReturn(2);
        when(request.getVeeamFullRetentionDays()).thenReturn(null);
        when(request.getVeeamIncrementalRetentionDays()).thenReturn(null);
        doReturn(2).when(manager).validateAndGetDefaultBackupRetentionIfRequired(eq(2), eq(offering), eq(vm));
        CallContext.register(mock(User.class), mock(Account.class));
        try {
            assertEquals("Veeam Job unavailable", assertThrows(CloudRuntimeException.class,
                    () -> manager.configureBackupSchedule(request)).getMessage());
            verify(schedules, never()).persist(any(BackupScheduleVO.class));
        } finally {
            CallContext.unregister();
        }
    }

    @Test
    public void veeamParentMinuteIgnoresAnotherOfferingOnTheSameHost() {
        if (!provider.endsWith("veeam")) {
            return;
        }
        ReflectionTestUtils.setField(manager, "backupVolumeGuard", mock(BackupVolumeGuard.class));
        ReflectionTestUtils.setField(manager, "backupSnapshotGuard", mock(BackupSnapshotGuard.class));
        ReflectionTestUtils.setField(manager, "accountManager", mock(AccountManager.class));
        ReflectionTestUtils.setField(manager, "ablestackBackupOperationGuard", mock(AblestackBackupOperationGuard.class));
        when(offering.getExternalId()).thenReturn("custom-job");
        final BackupOfferingVO defaultOffering = mock(BackupOfferingVO.class);
        when(defaultOffering.getProvider()).thenReturn(provider);
        when(defaultOffering.getExternalId()).thenReturn("veeam");
        when(offerings.findById(3L)).thenReturn(defaultOffering);
        final VMInstanceVO otherVm = mock(VMInstanceVO.class);
        when(otherVm.getType()).thenReturn(VirtualMachine.Type.User);
        when(otherVm.getState()).thenReturn(VirtualMachine.State.Running);
        when(otherVm.getHostId()).thenReturn(14L);
        when(otherVm.getBackupOfferingId()).thenReturn(3L);
        when(vms.findById(2L)).thenReturn(otherVm);
        final BackupScheduleVO otherSchedule = new BackupScheduleVO();
        ReflectionTestUtils.setField(otherSchedule, "vmId", 2L);
        otherSchedule.setScheduleType((short) DateUtil.IntervalType.HOURLY.ordinal());
        otherSchedule.setSchedule("59");
        scheduleRows.add(otherSchedule);
        when(schedules.persist(any(BackupScheduleVO.class))).thenAnswer(call -> call.getArgument(0));
        final BackupProvider scheduledProvider = mock(BackupProvider.class);
        doReturn(scheduledProvider).when(manager).getBackupProvider(provider);
        final CreateBackupScheduleCmd request = mock(CreateBackupScheduleCmd.class);
        when(request.getVmId()).thenReturn(1L);
        when(request.getIntervalType()).thenReturn(DateUtil.IntervalType.HOURLY);
        when(request.getSchedule()).thenReturn("18");
        when(request.getTimezone()).thenReturn("UTC");
        when(request.getMaxBackups()).thenReturn(2);
        when(request.getVeeamFullRetentionDays()).thenReturn(null);
        when(request.getVeeamIncrementalRetentionDays()).thenReturn(null);
        doReturn(2).when(manager).validateAndGetDefaultBackupRetentionIfRequired(eq(2), eq(offering), eq(vm));
        CallContext.register(mock(User.class), mock(Account.class));
        try {
            assertNotNull(manager.configureBackupSchedule(request));
            verify(scheduledProvider).ensureVmScheduleParentJob(host, offering, 19);
        } finally {
            CallContext.unregister();
        }
    }

    @Test
    public void veeamChainRetentionNeverUsesTheGenericWholeChainDeletion() throws Exception {
        if (!provider.endsWith("veeam")) {
            return;
        }
        final BackupScheduleVO schedule = schedule(5L, 1L);
        schedule.setMaxBackups(2);
        when(schedules.findById(5L)).thenReturn(schedule);

        manager.deleteOldestBackupFromScheduleIfRequired(1L, 5L);

        verify(backups, never()).listBySchedule(5L);
    }

    private BackupProvider executeScheduledBackup(final boolean accepted) throws Exception {
        return executeScheduledBackup(accepted, null, null);
    }

    private BackupProvider executeScheduledBackup(final boolean accepted, final Boolean scheduleQuiesce, final Boolean requestQuiesce) throws Exception {
        final BackupScheduleVO schedule = schedule(5L, 1L);
        schedule.setQuiesceVM(scheduleQuiesce);
        when(schedules.findById(5L)).thenReturn(schedule);
        final BackupProvider backupProvider = mock(BackupProvider.class);
        when(backupProvider.getName()).thenReturn(provider);
        final BackupVO acceptedBackup = new BackupVO();
        ReflectionTestUtils.setField(acceptedBackup, "id", 40L);
        acceptedBackup.setStatus(Backup.Status.BackingUp);
        acceptedBackup.setDetails(new HashMap<>());
        acceptedBackup.getDetails().put(ThirdPartyBackupManifest.MODE_KEY, ThirdPartyBackupManifest.VOLUME_MODE);
        when(backups.findById(40L)).thenReturn(acceptedBackup);
        when(backupProvider.takeNetBackup(eq(vm), eq("parent-policy"), eq(5L), any(), anyLong())).thenReturn(new Pair<>(accepted, acceptedBackup));
        when(backupProvider.takeBackup(eq(vm), any(), eq(5L), eq("parent-policy"))).thenReturn(new Pair<>(accepted, null));
        final Map<String, BackupProvider> providers = new HashMap<>();
        providers.put(provider, backupProvider);
        ReflectionTestUtils.setField(manager, "backupProvidersMap", providers);
        ReflectionTestUtils.setField(manager, "volumeDao", mock(VolumeDao.class));
        ReflectionTestUtils.setField(manager, "backupVolumeGuard", mock(BackupVolumeGuard.class));
        ReflectionTestUtils.setField(manager, "backupSnapshotGuard", mock(BackupSnapshotGuard.class));
        ReflectionTestUtils.setField(manager, "ablestackBackupOperationGuard", mock(AblestackBackupOperationGuard.class));
        final AccountManager accounts = mock(AccountManager.class);
        ReflectionTestUtils.setField(manager, "accountManager", accounts);
        final Account owner = mock(Account.class);
        when(accounts.getAccount(anyLong())).thenReturn(owner);
        doNothing().when(manager).checkNoActiveFastCloneFlattenForBackup(1L);
        doNothing().when(manager).deleteOldestBackupFromScheduleIfRequired(1L, 5L);
        CallContext.register(mock(User.class), owner);
        try (MockedConstruction<CheckedReservation> reservations = mockConstruction(CheckedReservation.class);
                MockedStatic<ActionEventUtils> events = mockStatic(ActionEventUtils.class);
                MockedStatic<Transaction> transactions = mockStatic(Transaction.class)) {
            transactions.when(() -> Transaction.execute(any(TransactionCallback.class)))
                    .thenAnswer(invocation -> ((TransactionCallback<?>) invocation.getArgument(0)).doInTransaction(null));
            if (provider.endsWith("netbackup")) {
                final CreateNetBackupCmd request = spy(new CreateNetBackupCmd());
                ReflectionTestUtils.setField(request, "vmId", 1L);
                ReflectionTestUtils.setField(request, "scheduleId", 5L);
                ReflectionTestUtils.setField(request, "hostId", 14L);
                ReflectionTestUtils.setField(request, "backupOfferingId", 2L);
                ReflectionTestUtils.setField(request, "selectionMode", "SCHEDULE");
                ReflectionTestUtils.setField(request, "vmScheduleBackup", true);
                ReflectionTestUtils.setField(request, "policyId", "parent-policy");
                ReflectionTestUtils.setField(request, "quiesceVM", requestQuiesce);
                manager.createNetBackup(request);
                verify(request).setCreatedBackupId(acceptedBackup.getUuid());
            } else {
                final CreateAblestackVeeamBackupCmd request = new CreateAblestackVeeamBackupCmd();
                ReflectionTestUtils.setField(request, "vmId", 1L);
                ReflectionTestUtils.setField(request, "scheduleId", 5L);
                ReflectionTestUtils.setField(request, "hostId", 14L);
                ReflectionTestUtils.setField(request, "backupOfferingId", 2L);
                ReflectionTestUtils.setField(request, "selectionMode", "SCHEDULE");
                ReflectionTestUtils.setField(request, "vmScheduleBackup", true);
                ReflectionTestUtils.setField(request, "veeamJobName", "parent-policy");
                ReflectionTestUtils.setField(request, "quiesceVM", requestQuiesce);
                manager.createAblestackVeeamBackup(request, null);
            }
            return backupProvider;
        } finally {
            CallContext.unregister();
        }
    }

    @Test
    public void scheduledQuiesceTakesPrecedenceOverADisabledRequest() throws Exception {
        final BackupProvider backupProvider = executeScheduledBackup(true, true, false);
        if (provider.endsWith("netbackup")) {
            verify(backupProvider).takeNetBackup(eq(vm), eq("parent-policy"), eq(5L), eq(true), anyLong());
        } else {
            verify(backupProvider).takeBackup(vm, true, 5L, "parent-policy");
        }
    }

    @Test
    public void scheduleCanDisableQuiesceEvenWhenTheRequestEnablesIt() throws Exception {
        final BackupProvider backupProvider = executeScheduledBackup(true, false, true);
        if (provider.endsWith("netbackup")) {
            verify(backupProvider).takeNetBackup(eq(vm), eq("parent-policy"), eq(5L), eq(false), anyLong());
        } else {
            verify(backupProvider).takeBackup(vm, false, 5L, "parent-policy");
        }
    }

    @Test
    public void acceptedBackupAdvancesTheSchedule() throws Exception {
        executeScheduledBackup(true);
        verify(schedules).update(eq(5L), any(BackupScheduleVO.class));
        assertEquals(true, scheduleRows.get(0).getScheduledTimestamp().after(new Date()));
    }

    @Test
    public void acceptedStoppedVmBackupAdvancesTheSchedule() throws Exception {
        when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        when(vm.getHostId()).thenReturn(null);
        when(vm.getLastHostId()).thenReturn(14L);
        executeScheduledBackup(true);
        verify(schedules).update(eq(5L), any(BackupScheduleVO.class));
        assertEquals(true, scheduleRows.get(0).getScheduledTimestamp().after(new Date()));
    }

    @Test
    public void rejectedBackupLeavesTheScheduleDue() {
        assertThrows(CloudRuntimeException.class, () -> executeScheduledBackup(false));
        verify(schedules, never()).update(anyLong(), any(BackupScheduleVO.class));
        assertEquals(new Date(1L), scheduleRows.get(0).getScheduledTimestamp());
    }
}
