/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package com.cloud.kubernetes.cluster;

import com.cloud.api.query.dao.TemplateJoinDao;
import com.cloud.api.query.vo.TemplateJoinVO;
import com.cloud.cpu.CPU;
import com.cloud.dc.DataCenter;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.exception.PermissionDeniedException;
import com.cloud.kubernetes.cluster.actionworkers.KubernetesClusterActionWorker;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterAffinityGroupMapDao;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterDao;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterVmMapDao;
import com.cloud.kubernetes.version.KubernetesSupportedVersion;
import com.cloud.network.Network;
import com.cloud.network.dao.FirewallRulesDao;
import com.cloud.network.rules.FirewallRule;
import com.cloud.network.rules.FirewallRuleVO;
import com.cloud.network.vpc.NetworkACL;
import com.cloud.offering.ServiceOffering;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.storage.VMTemplateVO;
import com.cloud.storage.dao.VMTemplateDao;
import com.cloud.user.Account;
import com.cloud.user.AccountManager;
import com.cloud.user.User;
import com.cloud.utils.Pair;
import com.cloud.utils.net.NetUtils;
import com.cloud.vm.VMInstanceVO;
import com.cloud.vm.VirtualMachine;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.host.HostVO;
import com.cloud.host.dao.HostDao;
import org.apache.cloudstack.affinity.AffinityGroupVO;
import org.apache.cloudstack.affinity.dao.AffinityGroupDao;
import org.apache.cloudstack.api.BaseCmd;
import org.apache.cloudstack.api.command.user.kubernetes.cluster.AddVirtualMachinesToKubernetesClusterCmd;
import org.apache.cloudstack.api.command.user.kubernetes.cluster.RemoveVirtualMachinesFromKubernetesClusterCmd;
import org.apache.cloudstack.api.response.KubernetesClusterResponse;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.commons.collections.MapUtils;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.CONTROL;
import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.DEFAULT;
import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.ETCD;
import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.WORKER;

@RunWith(MockitoJUnitRunner.class)
public class KubernetesClusterManagerImplTest {

    @Mock
    com.cloud.kubernetes.cluster.dao.KubernetesClusterDetailsDao kubernetesClusterDetailsDao;

    @Mock
    FirewallRulesDao firewallRulesDao;

    @Mock
    VMTemplateDao templateDao;

    @Mock
    TemplateJoinDao templateJoinDao;

    @Mock
    KubernetesClusterDao kubernetesClusterDao;

    @Mock
    KubernetesClusterVmMapDao kubernetesClusterVmMapDao;

    @Mock
    VMInstanceDao vmInstanceDao;

    @Mock
    private AccountManager accountManager;

    @Mock
    private ServiceOfferingDao serviceOfferingDao;

    @Mock
    private KubernetesClusterAffinityGroupMapDao kubernetesClusterAffinityGroupMapDao;

    @Mock
    private AffinityGroupDao affinityGroupDao;

    @Mock
    private HostDao hostDao;

    @Spy
    @InjectMocks
    KubernetesClusterManagerImpl kubernetesClusterManager;

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateVpcTierAllocatedMissingAcl() {
        Network network = Mockito.mock(Network.class);
        Mockito.when(network.getNetworkACLId()).thenReturn(null);
        kubernetesClusterManager.validateVpcTier(network);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateVpcTierImplementedMissingAcl() {
        Network network = Mockito.mock(Network.class);
        Mockito.when(network.getNetworkACLId()).thenReturn(null);
        kubernetesClusterManager.validateVpcTier(network);
    }
    @Test(expected = InvalidParameterValueException.class)
    public void testValidateVpcTierAllocatedDefaultDeny() {
        Network network = Mockito.mock(Network.class);
        Mockito.when(network.getNetworkACLId()).thenReturn(NetworkACL.DEFAULT_DENY);
        kubernetesClusterManager.validateVpcTier(network);
    }
    @Test
    public void testValidateVpcTierAllocatedExplicitUserAcl() {
        Network network = Mockito.mock(Network.class);
        Mockito.when(network.getNetworkACLId()).thenReturn(42L);
        kubernetesClusterManager.validateVpcTier(network);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateVpcTierDefaultDenyRule() {
        Network network = Mockito.mock(Network.class);
        Mockito.when(network.getNetworkACLId()).thenReturn(NetworkACL.DEFAULT_DENY);
        kubernetesClusterManager.validateVpcTier(network);
    }

    @Test
    public void testValidateVpcTierValid() {
        Network network = Mockito.mock(Network.class);
        Mockito.when(network.getNetworkACLId()).thenReturn(NetworkACL.DEFAULT_ALLOW);
        kubernetesClusterManager.validateVpcTier(network);
    }

    @Test
    public void validateIsolatedNetworkIpRulesNoRules() {
        long ipId = 1L;
        FirewallRule.Purpose purpose = FirewallRule.Purpose.Firewall;
        Network network = Mockito.mock(Network.class);
        Mockito.when(firewallRulesDao.listByIpPurposeProtocolAndNotRevoked(ipId, purpose, NetUtils.TCP_PROTO)).thenReturn(new ArrayList<>());
        kubernetesClusterManager.validateIsolatedNetworkIpRules(ipId, FirewallRule.Purpose.Firewall, network, 3);
    }

    private FirewallRuleVO createRule(int startPort, int endPort) {
        FirewallRuleVO rule = new FirewallRuleVO(null, null, startPort, endPort, "tcp", 1L, 1, 1, FirewallRule.Purpose.Firewall, List.of("0.0.0.0/0"), null, null, null, FirewallRule.TrafficType.Ingress);
        return rule;
    }

    @Test
    public void validateIsolatedNetworkIpRulesNoConflictingRules() {
        long ipId = 1L;
        FirewallRule.Purpose purpose = FirewallRule.Purpose.Firewall;
        Network network = Mockito.mock(Network.class);
        Mockito.when(firewallRulesDao.listByIpPurposeProtocolAndNotRevoked(ipId, purpose, NetUtils.TCP_PROTO)).thenReturn(List.of(createRule(80, 80), createRule(443, 443)));
        kubernetesClusterManager.validateIsolatedNetworkIpRules(ipId, FirewallRule.Purpose.Firewall, network, 3);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void validateIsolatedNetworkIpRulesApiConflictingRules() {
        long ipId = 1L;
        FirewallRule.Purpose purpose = FirewallRule.Purpose.Firewall;
        Network network = Mockito.mock(Network.class);
        Mockito.when(firewallRulesDao.listByIpPurposeProtocolAndNotRevoked(ipId, purpose, NetUtils.TCP_PROTO)).thenReturn(List.of(createRule(6440, 6445), createRule(443, 443)));
        kubernetesClusterManager.validateIsolatedNetworkIpRules(ipId, FirewallRule.Purpose.Firewall, network, 3);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void validateIsolatedNetworkIpRulesSshConflictingRules() {
        long ipId = 1L;
        FirewallRule.Purpose purpose = FirewallRule.Purpose.Firewall;
        Network network = Mockito.mock(Network.class);
        Mockito.when(firewallRulesDao.listByIpPurposeProtocolAndNotRevoked(ipId, purpose, NetUtils.TCP_PROTO)).thenReturn(List.of(createRule(2200, KubernetesClusterActionWorker.CLUSTER_NODES_DEFAULT_START_SSH_PORT), createRule(443, 443)));
        kubernetesClusterManager.validateIsolatedNetworkIpRules(ipId, FirewallRule.Purpose.Firewall, network, 3);
    }

    @Test
    public void validateIsolatedNetworkIpRulesNearConflictingRules() {
        long ipId = 1L;
        FirewallRule.Purpose purpose = FirewallRule.Purpose.Firewall;
        Network network = Mockito.mock(Network.class);
        Mockito.when(firewallRulesDao.listByIpPurposeProtocolAndNotRevoked(ipId, purpose, NetUtils.TCP_PROTO)).thenReturn(List.of(createRule(2220, 2221), createRule(2225, 2227), createRule(6440, 6442), createRule(6444, 6446)));
        kubernetesClusterManager.validateIsolatedNetworkIpRules(ipId, FirewallRule.Purpose.Firewall, network, 3);
    }

    @Test
    public void testValidateKubernetesClusterScaleSizeNullNewSizeNoError() {
        kubernetesClusterManager.validateKubernetesClusterScaleSize(Mockito.mock(KubernetesClusterVO.class), null, 100, Mockito.mock(DataCenter.class));
    }

    @Test
    public void testValidateKubernetesClusterScaleSizeSameNewSizeNoError() {
        Long size = 2L;
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(size);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, size, 100, Mockito.mock(DataCenter.class));
    }

    @Test(expected = PermissionDeniedException.class)
    public void testValidateKubernetesClusterScaleSizeStoppedCluster() {
        Long size = 2L;
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(size);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Stopped);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 3L, 100, Mockito.mock(DataCenter.class));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateKubernetesClusterScaleSizeZeroNewSize() {
        Long size = 2L;
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Running);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(size);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 0L, 100, Mockito.mock(DataCenter.class));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateKubernetesClusterScaleSizeOverMaxSize() {
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Running);
        Mockito.when(clusterVO.getControlNodeCount()).thenReturn(1L);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 4L, 4, Mockito.mock(DataCenter.class));
    }

    @Test
    public void testValidateKubernetesClusterScaleSizeDownscaleNoError() {
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Running);
        Mockito.when(clusterVO.getControlNodeCount()).thenReturn(1L);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(4L);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 2L, 10, Mockito.mock(DataCenter.class));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateKubernetesClusterScaleSizeUpscaleDeletedTemplate() {
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Running);
        Mockito.when(clusterVO.getControlNodeCount()).thenReturn(1L);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(2L);
        Mockito.when(templateDao.findById(Mockito.anyLong())).thenReturn(null);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 4L, 10, Mockito.mock(DataCenter.class));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateKubernetesClusterScaleSizeUpscaleNotInZoneTemplate() {
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Running);
        Mockito.when(clusterVO.getControlNodeCount()).thenReturn(1L);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(2L);
        Mockito.when(templateDao.findById(Mockito.anyLong())).thenReturn(Mockito.mock(VMTemplateVO.class));
        Mockito.when(templateJoinDao.newTemplateView(Mockito.any(VMTemplateVO.class), Mockito.anyLong(), Mockito.anyBoolean())).thenReturn(null);
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 4L, 10, Mockito.mock(DataCenter.class));
    }

    @Test
    public void testValidateKubernetesClusterScaleSizeUpscaleNoError() {
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getState()).thenReturn(KubernetesCluster.State.Running);
        Mockito.when(clusterVO.getControlNodeCount()).thenReturn(1L);
        Mockito.when(clusterVO.getNodeCount()).thenReturn(2L);
        Mockito.when(templateDao.findById(Mockito.anyLong())).thenReturn(Mockito.mock(VMTemplateVO.class));
        Mockito.when(templateJoinDao.newTemplateView(Mockito.any(VMTemplateVO.class), Mockito.anyLong(), Mockito.anyBoolean())).thenReturn(List.of(Mockito.mock(TemplateJoinVO.class)));
        kubernetesClusterManager.validateKubernetesClusterScaleSize(clusterVO, 4L, 10, Mockito.mock(DataCenter.class));

    }

    @Test
    public void configurationRefreshChecksAccessBeforeReadingNode() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        org.apache.cloudstack.api.command.user.kubernetes.cluster.GetKubernetesClusterConfigCmd cmd =
                Mockito.mock(org.apache.cloudstack.api.command.user.kubernetes.cluster.GetKubernetesClusterConfigCmd.class);
        Mockito.when(cmd.getId()).thenReturn(1L);
        Mockito.lenient().when(cmd.isRefresh()).thenReturn(true);
        Mockito.when(kubernetesClusterDao.findById(1L)).thenReturn(cluster);
        Mockito.doThrow(new com.cloud.utils.exception.CloudRuntimeException("Access denied")).when(accountManager)
                .checkAccess(Mockito.any(Account.class), Mockito.any(), Mockito.anyBoolean(), Mockito.any());
        try { kubernetesClusterManager.getKubernetesClusterConfig(cmd); Assert.fail("Access must be denied"); }
        catch (com.cloud.utils.exception.CloudRuntimeException expected) { Assert.assertEquals("Access denied", expected.getMessage()); }
        Mockito.verify(kubernetesClusterManager, Mockito.never()).refreshKubernetesClusterConfig(Mockito.any());
    }

    @Before
    public void setUp() throws Exception {
        CallContext.register(Mockito.mock(User.class), Mockito.mock(Account.class));
        overrideDefaultConfigValue(KubernetesClusterService.KubernetesServiceEnabled, "_defaultValue", "true");
        Mockito.doNothing().when(accountManager).checkAccess(
                Mockito.any(Account.class), Mockito.any(), Mockito.anyBoolean(), Mockito.any());
    }

    @After
    public void tearDown() throws Exception {
        CallContext.unregister();
    }

    private void overrideDefaultConfigValue(final ConfigKey configKey, final String name, final Object o) throws IllegalAccessException, NoSuchFieldException {
        Field f = ConfigKey.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(configKey, o);
    }

    @Test
    public void addVmsToCluster() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        AddVirtualMachinesToKubernetesClusterCmd cmd = Mockito.mock(AddVirtualMachinesToKubernetesClusterCmd.class);
        List<Long> vmIds = Arrays.asList(1L, 2L, 3L);

        Mockito.when(cmd.getId()).thenReturn(1L);
        Mockito.when(cmd.getVmIds()).thenReturn(vmIds);
        Mockito.when(cmd.getActualCommandName()).thenReturn(BaseCmd.getCommandNameByClass(RemoveVirtualMachinesFromKubernetesClusterCmd.class));
        Mockito.when(cluster.getClusterType()).thenReturn(KubernetesCluster.ClusterType.ExternalManaged);
        Mockito.when(vmInstanceDao.findById(Mockito.anyLong())).thenReturn(vm);
        Mockito.when(kubernetesClusterDao.findById(Mockito.anyLong())).thenReturn(cluster);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmIdsIn(1L, vmIds)).thenReturn(Collections.emptyList());
        Assert.assertTrue(kubernetesClusterManager.addVmsToCluster(cmd));
    }

    @Test
    public void removeVmsFromCluster() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        RemoveVirtualMachinesFromKubernetesClusterCmd cmd = Mockito.mock(RemoveVirtualMachinesFromKubernetesClusterCmd.class);
        List<Long> vmIds = Arrays.asList(1L, 2L, 3L);

        Mockito.when(cmd.getId()).thenReturn(1L);
        Mockito.when(cmd.getVmIds()).thenReturn(vmIds);
        Mockito.when(cmd.getActualCommandName()).thenReturn(BaseCmd.getCommandNameByClass(RemoveVirtualMachinesFromKubernetesClusterCmd.class));
        Mockito.when(cluster.getClusterType()).thenReturn(KubernetesCluster.ClusterType.ExternalManaged);
        Mockito.when(kubernetesClusterDao.findById(Mockito.anyLong())).thenReturn(cluster);
        Assert.assertTrue(kubernetesClusterManager.removeVmsFromCluster(cmd).size() > 0);
    }

    @Test
    public void testValidateServiceOfferingNodeType() {
        Map<String, Long> map = new HashMap<>();
        map.put(WORKER.name(), 1L);
        map.put(CONTROL.name(), 1L);
        ServiceOfferingVO serviceOffering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(1L)).thenReturn(serviceOffering);
        Mockito.when(serviceOffering.isDynamic()).thenReturn(false);
        Mockito.when(serviceOffering.getCpu()).thenReturn(2);
        Mockito.when(serviceOffering.getRamSize()).thenReturn(2048);
        KubernetesSupportedVersion version = Mockito.mock(KubernetesSupportedVersion.class);
        Mockito.when(version.getMinimumCpu()).thenReturn(2);
        Mockito.when(version.getMinimumRamSize()).thenReturn(2048);
        Map<String, KubernetesNodeComputeOffering> resolved =
                kubernetesClusterManager.resolveServiceOfferingsForNodeTypes(map, 1L, null, version, Map.of());
        Assert.assertSame(serviceOffering, resolved.get(WORKER.name()).getOffering());
        Mockito.verify(kubernetesClusterManager, Mockito.times(2)).validateServiceOffering(serviceOffering, version);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateServiceOfferingNodeTypeInvalidOffering() {
        Map<String, Long> map = new HashMap<>();
        map.put(WORKER.name(), 1L);
        map.put(CONTROL.name(), 1L);
        ServiceOfferingVO serviceOffering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(1L)).thenReturn(serviceOffering);
        Mockito.when(serviceOffering.isDynamic()).thenReturn(true);
        kubernetesClusterManager.resolveServiceOfferingsForNodeTypes(map, 1L, null, null, Map.of());
    }

    @Test
    public void testClusterCapacity() {
        long workerCount = 2L;
        long controlCount = 2L;

        int workerOfferingCpus = 4;
        int workerOfferingMemory = 4096;
        int controlOfferingCpus = 2;
        int controlOfferingMemory = 2048;

        Map<String, Long> nodeCount = Map.of(WORKER.name(), workerCount, CONTROL.name(), controlCount);

        ServiceOfferingVO workerOffering = Mockito.mock(ServiceOfferingVO.class);
        ServiceOfferingVO controlOffering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(workerOffering.getCpu()).thenReturn(workerOfferingCpus);
        Mockito.when(workerOffering.getRamSize()).thenReturn(workerOfferingMemory);
        Mockito.when(controlOffering.getCpu()).thenReturn(controlOfferingCpus);
        Mockito.when(controlOffering.getRamSize()).thenReturn(controlOfferingMemory);

        Map<String, KubernetesNodeComputeOffering> offerings = Map.of(
                WORKER.name(), KubernetesNodeComputeOffering.resolve(WORKER.name(), workerOffering, null, null, null),
                CONTROL.name(), KubernetesNodeComputeOffering.resolve(CONTROL.name(), controlOffering, null, null, null));
        Pair<Long, Long> pair = kubernetesClusterManager.calculateClusterCapacity(offerings, nodeCount);
        Long expectedCpu = (workerOfferingCpus * workerCount) + (controlOfferingCpus * controlCount);
        Long expectedMemory = (workerOfferingMemory * workerCount) + (controlOfferingMemory * controlCount);
        Assert.assertEquals(expectedCpu, pair.first());
        Assert.assertEquals(expectedMemory, pair.second());
    }

    @Test
    public void testIsAnyNodeOfferingEmptyNullMap() {
        Assert.assertTrue(kubernetesClusterManager.isAnyNodeOfferingEmpty(null));
    }

    @Test
    public void testIsAnyNodeOfferingEmptyNullValue() {
        Map<String, Long> map = new HashMap<>();
        map.put(WORKER.name(), 1L);
        map.put(CONTROL.name(), null);
        map.put(ETCD.name(), 2L);
        Assert.assertTrue(kubernetesClusterManager.isAnyNodeOfferingEmpty(map));
    }

    @Test
    public void testIsAnyNodeOfferingEmpty() {
        Map<String, Long> map = new HashMap<>();
        map.put(WORKER.name(), 1L);
        map.put(CONTROL.name(), 2L);
        Assert.assertFalse(kubernetesClusterManager.isAnyNodeOfferingEmpty(map));
    }

    @Test
    public void scaleWithoutOfferingDoesNotSynthesizeDefaultOffering() {
        Assert.assertTrue(kubernetesClusterManager.createScaleNodeTypeToServiceOfferingMap(null, null, null).isEmpty());
        Assert.assertTrue(kubernetesClusterManager.createScaleNodeTypeToServiceOfferingMap(new HashMap<>(), null, null).isEmpty());
        Mockito.verifyNoInteractions(serviceOfferingDao);
    }

    @Test
    public void scaleWithExplicitDefaultOfferingRetainsGlobalChange() {
        ServiceOfferingVO offering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(6L)).thenReturn(offering);
        Map<String, ServiceOffering> mapping = kubernetesClusterManager.createScaleNodeTypeToServiceOfferingMap(null, 6L, null);
        Assert.assertEquals(Map.of(DEFAULT.name(), offering), mapping);
    }

    @Test
    public void scaleWithExplicitRoleOfferingDoesNotFillOtherRoles() {
        ServiceOfferingVO offering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(6L)).thenReturn(offering);
        Map<String, ServiceOffering> mapping = kubernetesClusterManager.createScaleNodeTypeToServiceOfferingMap(Map.of(WORKER.name(), 6L), null, null);
        Assert.assertEquals(Map.of(WORKER.name(), offering), mapping);
    }

    @Test
    public void testCreateNodeTypeToServiceOfferingMapNullMap() {
        KubernetesClusterVO clusterVO = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(clusterVO.getServiceOfferingId()).thenReturn(1L);
        ServiceOfferingVO offering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(1L)).thenReturn(offering);
        Map<String, ServiceOffering> mapping = kubernetesClusterManager.createNodeTypeToServiceOfferingMap(new HashMap<>(), null, clusterVO);
        Assert.assertFalse(MapUtils.isEmpty(mapping));
        Assert.assertTrue(mapping.containsKey(DEFAULT.name()));
        Assert.assertEquals(offering, mapping.get(DEFAULT.name()));
    }

    @Test
    public void testCreateNodeTypeToServiceOfferingMap() {
        Map<String, Long> idsMap = new HashMap<>();
        long workerOfferingId = 1L;
        long controlOfferingId = 2L;
        idsMap.put(WORKER.name(), workerOfferingId);
        idsMap.put(CONTROL.name(), controlOfferingId);

        ServiceOfferingVO workerOffering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(workerOfferingId)).thenReturn(workerOffering);
        ServiceOfferingVO controlOffering = Mockito.mock(ServiceOfferingVO.class);
        Mockito.when(serviceOfferingDao.findById(controlOfferingId)).thenReturn(controlOffering);

        Map<String, ServiceOffering> mapping = kubernetesClusterManager.createNodeTypeToServiceOfferingMap(idsMap, null, null);
        Assert.assertEquals(2, mapping.size());
        Assert.assertTrue(mapping.containsKey(WORKER.name()) && mapping.containsKey(CONTROL.name()));
        Assert.assertEquals(workerOffering, mapping.get(WORKER.name()));
        Assert.assertEquals(controlOffering, mapping.get(CONTROL.name()));
    }

    @Test
    public void testGetCksClusterPreferredArchDifferentArchsPreferCKSIsoArch() {
        String systemVMArch = "x86_64";
        VMTemplateVO cksIso = Mockito.mock(VMTemplateVO.class);
        Mockito.when(cksIso.getArch()).thenReturn(CPU.CPUArch.arm64);
        String cksClusterPreferredArch = kubernetesClusterManager.getCksClusterPreferredArch(systemVMArch, cksIso);
        Assert.assertEquals(CPU.CPUArch.arm64.getType(), cksClusterPreferredArch);
    }

    @Test
    public void testGetCksClusterPreferredArchSameArch() {
        String systemVMArch = "x86_64";
        VMTemplateVO cksIso = Mockito.mock(VMTemplateVO.class);
        Mockito.when(cksIso.getArch()).thenReturn(CPU.CPUArch.amd64);
        String cksClusterPreferredArch = kubernetesClusterManager.getCksClusterPreferredArch(systemVMArch, cksIso);
        Assert.assertEquals(CPU.CPUArch.amd64.getType(), cksClusterPreferredArch);
    }

    @Test
    public void testSetAffinityGroupResponseForNodeTypeControl() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        AffinityGroupVO ag1 = Mockito.mock(AffinityGroupVO.class);
        AffinityGroupVO ag2 = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(ag1.getUuid()).thenReturn("uuid-1");
        Mockito.when(ag1.getName()).thenReturn("affinity-group-1");
        Mockito.when(ag2.getUuid()).thenReturn("uuid-2");
        Mockito.when(ag2.getName()).thenReturn("affinity-group-2");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(clusterId, CONTROL.name()))
            .thenReturn(Arrays.asList(1L, 2L));
        Mockito.when(affinityGroupDao.findById(1L)).thenReturn(ag1);
        Mockito.when(affinityGroupDao.findById(2L)).thenReturn(ag2);

        kubernetesClusterManager.setAffinityGroupResponseForNodeType(response, clusterId, CONTROL.name());

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(clusterId, CONTROL.name());
        Mockito.verify(affinityGroupDao).findById(1L);
        Mockito.verify(affinityGroupDao).findById(2L);
    }

    @Test
    public void testSetAffinityGroupResponseForNodeTypeWorker() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        AffinityGroupVO ag = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(ag.getUuid()).thenReturn("worker-uuid");
        Mockito.when(ag.getName()).thenReturn("worker-affinity");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(clusterId, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(ag);

        kubernetesClusterManager.setAffinityGroupResponseForNodeType(response, clusterId, WORKER.name());

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(clusterId, WORKER.name());
        Mockito.verify(affinityGroupDao).findById(10L);
    }

    @Test
    public void testSetAffinityGroupResponseForNodeTypeEtcd() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        AffinityGroupVO ag = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(ag.getUuid()).thenReturn("etcd-uuid");
        Mockito.when(ag.getName()).thenReturn("etcd-affinity");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(clusterId, ETCD.name()))
            .thenReturn(Arrays.asList(20L));
        Mockito.when(affinityGroupDao.findById(20L)).thenReturn(ag);

        kubernetesClusterManager.setAffinityGroupResponseForNodeType(response, clusterId, ETCD.name());

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(clusterId, ETCD.name());
        Mockito.verify(affinityGroupDao).findById(20L);
    }

    @Test
    public void testSetAffinityGroupResponseForNodeTypeEmptyList() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(clusterId, CONTROL.name()))
            .thenReturn(Collections.emptyList());

        kubernetesClusterManager.setAffinityGroupResponseForNodeType(response, clusterId, CONTROL.name());

        Mockito.verify(affinityGroupDao, Mockito.never()).findById(Mockito.anyLong());
    }

    @Test
    public void testSetAffinityGroupResponseForNodeTypeNullList() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(clusterId, ETCD.name()))
            .thenReturn(null);

        kubernetesClusterManager.setAffinityGroupResponseForNodeType(response, clusterId, ETCD.name());

        Mockito.verify(affinityGroupDao, Mockito.never()).findById(Mockito.anyLong());
    }

    @Test
    public void testSetAffinityGroupResponseForNodeTypeNullAffinityGroup() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        AffinityGroupVO ag1 = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(ag1.getUuid()).thenReturn("uuid-1");
        Mockito.when(ag1.getName()).thenReturn("affinity-group-1");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(clusterId, CONTROL.name()))
            .thenReturn(Arrays.asList(1L, 2L));
        Mockito.when(affinityGroupDao.findById(1L)).thenReturn(ag1);
        Mockito.when(affinityGroupDao.findById(2L)).thenReturn(null);

        kubernetesClusterManager.setAffinityGroupResponseForNodeType(response, clusterId, CONTROL.name());

        Mockito.verify(affinityGroupDao).findById(1L);
        Mockito.verify(affinityGroupDao).findById(2L);
    }

    @Test
    public void testSetNodeTypeAffinityGroupResponse() {
        KubernetesClusterResponse response = new KubernetesClusterResponse();
        long clusterId = 1L;

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(Mockito.eq(clusterId), Mockito.anyString()))
            .thenReturn(Collections.emptyList());

        kubernetesClusterManager.setNodeTypeAffinityGroupResponse(response, clusterId);

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(clusterId, CONTROL.name());
        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(clusterId, WORKER.name());
        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(clusterId, ETCD.name());
    }

    @Test
    public void testValidateNodeAffinityGroupsNoAffinityGroups() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        List<Long> nodeIds = Arrays.asList(100L, 101L);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Collections.emptyList());

        kubernetesClusterManager.validateNodeAffinityGroups(nodeIds, cluster);

        Mockito.verify(kubernetesClusterVmMapDao, Mockito.never()).listByClusterIdAndVmType(Mockito.anyLong(), Mockito.any());
    }

    @Test
    public void testValidateNodeAffinityGroupsNullAffinityGroups() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        List<Long> nodeIds = Arrays.asList(100L, 101L);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(null);

        kubernetesClusterManager.validateNodeAffinityGroups(nodeIds, cluster);

        Mockito.verify(kubernetesClusterVmMapDao, Mockito.never()).listByClusterIdAndVmType(Mockito.anyLong(), Mockito.any());
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateNodeAffinityGroupsAntiAffinityNewNodeOnExistingHost() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;
        Long existingWorkerVmId = 200L;
        Long sharedHostId = 1000L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(affinityGroup.getType()).thenReturn("host anti-affinity");
        Mockito.when(affinityGroup.getName()).thenReturn("anti-affinity-group");

        VMInstanceVO newNode = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode.getHostId()).thenReturn(sharedHostId);
        Mockito.when(newNode.getInstanceName()).thenReturn("new-node-vm");

        VMInstanceVO existingWorkerVm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(existingWorkerVm.getHostId()).thenReturn(sharedHostId);

        KubernetesClusterVmMapVO workerVmMap = Mockito.mock(KubernetesClusterVmMapVO.class);
        Mockito.when(workerVmMap.getVmId()).thenReturn(existingWorkerVmId);

        HostVO host = Mockito.mock(HostVO.class);
        Mockito.when(host.getName()).thenReturn("host-1");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Arrays.asList(workerVmMap));
        Mockito.when(vmInstanceDao.findById(existingWorkerVmId)).thenReturn(existingWorkerVm);
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(newNode);
        Mockito.when(hostDao.findById(sharedHostId)).thenReturn(host);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);
    }

    @Test
    public void testValidateNodeAffinityGroupsAntiAffinityNewNodeOnDifferentHost() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.lenient().when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;
        Long existingWorkerVmId = 200L;
        Long existingHostId = 1000L;
        Long newNodeHostId = 1001L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(affinityGroup.getType()).thenReturn("host anti-affinity");
        Mockito.lenient().when(affinityGroup.getName()).thenReturn("anti-affinity-group");

        VMInstanceVO newNode = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode.getHostId()).thenReturn(newNodeHostId);

        VMInstanceVO existingWorkerVm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(existingWorkerVm.getHostId()).thenReturn(existingHostId);

        KubernetesClusterVmMapVO workerVmMap = Mockito.mock(KubernetesClusterVmMapVO.class);
        Mockito.when(workerVmMap.getVmId()).thenReturn(existingWorkerVmId);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Arrays.asList(workerVmMap));
        Mockito.when(vmInstanceDao.findById(existingWorkerVmId)).thenReturn(existingWorkerVm);
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(newNode);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name());
    }

    @Test
    public void testValidateNodeAffinityGroupsAffinityNewNodeOnSameHost() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.lenient().when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;
        Long existingWorkerVmId = 200L;
        Long sharedHostId = 1000L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(affinityGroup.getType()).thenReturn("host affinity");
        Mockito.lenient().when(affinityGroup.getName()).thenReturn("affinity-group");

        VMInstanceVO newNode = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode.getHostId()).thenReturn(sharedHostId);

        VMInstanceVO existingWorkerVm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(existingWorkerVm.getHostId()).thenReturn(sharedHostId);

        KubernetesClusterVmMapVO workerVmMap = Mockito.mock(KubernetesClusterVmMapVO.class);
        Mockito.when(workerVmMap.getVmId()).thenReturn(existingWorkerVmId);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Arrays.asList(workerVmMap));
        Mockito.when(vmInstanceDao.findById(existingWorkerVmId)).thenReturn(existingWorkerVm);
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(newNode);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name());
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateNodeAffinityGroupsAffinityNewNodeOnDifferentHost() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;
        Long existingWorkerVmId = 200L;
        Long existingHostId = 1000L;
        Long newNodeHostId = 1001L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.when(affinityGroup.getType()).thenReturn("host affinity");
        Mockito.when(affinityGroup.getName()).thenReturn("affinity-group");

        VMInstanceVO newNode = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode.getHostId()).thenReturn(newNodeHostId);
        Mockito.when(newNode.getInstanceName()).thenReturn("new-node-vm");

        VMInstanceVO existingWorkerVm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(existingWorkerVm.getHostId()).thenReturn(existingHostId);

        KubernetesClusterVmMapVO workerVmMap = Mockito.mock(KubernetesClusterVmMapVO.class);
        Mockito.when(workerVmMap.getVmId()).thenReturn(existingWorkerVmId);

        HostVO newHost = Mockito.mock(HostVO.class);
        Mockito.when(newHost.getName()).thenReturn("host-2");

        HostVO existingHost = Mockito.mock(HostVO.class);
        Mockito.when(existingHost.getName()).thenReturn("host-1");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Arrays.asList(workerVmMap));
        Mockito.when(vmInstanceDao.findById(existingWorkerVmId)).thenReturn(existingWorkerVm);
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(newNode);
        Mockito.when(hostDao.findById(newNodeHostId)).thenReturn(newHost);
        Mockito.when(hostDao.findById(existingHostId)).thenReturn(existingHost);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateNodeAffinityGroupsAntiAffinityMultipleNewNodesOnSameHost() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId1 = 100L;
        Long newNodeId2 = 101L;
        Long sharedHostId = 1000L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.lenient().when(affinityGroup.getType()).thenReturn("host anti-affinity");
        Mockito.when(affinityGroup.getName()).thenReturn("anti-affinity-group");

        VMInstanceVO newNode1 = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode1.getHostId()).thenReturn(sharedHostId);
        Mockito.lenient().when(newNode1.getInstanceName()).thenReturn("new-node-vm-1");

        VMInstanceVO newNode2 = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode2.getHostId()).thenReturn(sharedHostId);
        Mockito.when(newNode2.getInstanceName()).thenReturn("new-node-vm-2");

        HostVO host = Mockito.mock(HostVO.class);
        Mockito.when(host.getName()).thenReturn("host-1");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Collections.emptyList());
        Mockito.when(vmInstanceDao.findById(newNodeId1)).thenReturn(newNode1);
        Mockito.when(vmInstanceDao.findById(newNodeId2)).thenReturn(newNode2);
        Mockito.when(hostDao.findById(sharedHostId)).thenReturn(host);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId1, newNodeId2), cluster);
    }

    @Test
    public void testValidateNodeAffinityGroupsAntiAffinityMultipleNewNodesOnDifferentHosts() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.lenient().when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId1 = 100L;
        Long newNodeId2 = 101L;
        Long hostId1 = 1000L;
        Long hostId2 = 1001L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.lenient().when(affinityGroup.getType()).thenReturn("host anti-affinity");
        Mockito.lenient().when(affinityGroup.getName()).thenReturn("anti-affinity-group");

        VMInstanceVO newNode1 = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode1.getHostId()).thenReturn(hostId1);

        VMInstanceVO newNode2 = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode2.getHostId()).thenReturn(hostId2);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Collections.emptyList());
        Mockito.when(vmInstanceDao.findById(newNodeId1)).thenReturn(newNode1);
        Mockito.when(vmInstanceDao.findById(newNodeId2)).thenReturn(newNode2);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId1, newNodeId2), cluster);

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name());
    }

    @Test
    public void testValidateNodeAffinityGroupsNodeWithNullHost() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.lenient().when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.lenient().when(affinityGroup.getType()).thenReturn("host anti-affinity");
        Mockito.lenient().when(affinityGroup.getName()).thenReturn("anti-affinity-group");

        VMInstanceVO newNode = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode.getHostId()).thenReturn(null);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Collections.emptyList());
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(newNode);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);

        Mockito.verify(vmInstanceDao, Mockito.atLeastOnce()).findById(newNodeId);
    }

    @Test
    public void testValidateNodeAffinityGroupsNullNode() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.lenient().when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.lenient().when(affinityGroup.getType()).thenReturn("host anti-affinity");
        Mockito.lenient().when(affinityGroup.getName()).thenReturn("anti-affinity-group");

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Collections.emptyList());
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(null);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);

        Mockito.verify(vmInstanceDao, Mockito.atLeastOnce()).findById(newNodeId);
    }

    @Test
    public void testValidateNodeAffinityGroupsAffinityNoExistingWorkers() {
        KubernetesCluster cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(1L);
        Mockito.lenient().when(cluster.getName()).thenReturn("test-cluster");

        Long newNodeId = 100L;
        Long newNodeHostId = 1000L;

        AffinityGroupVO affinityGroup = Mockito.mock(AffinityGroupVO.class);
        Mockito.lenient().when(affinityGroup.getType()).thenReturn("host affinity");
        Mockito.lenient().when(affinityGroup.getName()).thenReturn("affinity-group");

        VMInstanceVO newNode = Mockito.mock(VMInstanceVO.class);
        Mockito.when(newNode.getHostId()).thenReturn(newNodeHostId);

        Mockito.when(kubernetesClusterAffinityGroupMapDao.listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name()))
            .thenReturn(Arrays.asList(10L));
        Mockito.when(affinityGroupDao.findById(10L)).thenReturn(affinityGroup);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmType(1L, WORKER))
            .thenReturn(Collections.emptyList());
        Mockito.when(vmInstanceDao.findById(newNodeId)).thenReturn(newNode);

        kubernetesClusterManager.validateNodeAffinityGroups(Arrays.asList(newNodeId), cluster);

        Mockito.verify(kubernetesClusterAffinityGroupMapDao).listAffinityGroupIdsByClusterIdAndNodeType(1L, WORKER.name());
    }

    @Test
    public void testValidateUpgradeTargetRejectsCurrentArtifactBeforeVersionComparison() {
        KubernetesSupportedVersion current = Mockito.mock(KubernetesSupportedVersion.class);
        KubernetesSupportedVersion target = Mockito.mock(KubernetesSupportedVersion.class);
        Mockito.when(current.getId()).thenReturn(41L);
        Mockito.when(target.getId()).thenReturn(41L);
        try {
            kubernetesClusterManager.validateKubernetesUpgradeTarget(current, target);
            Assert.fail("Selecting the current artifact must not start an upgrade");
        } catch (InvalidParameterValueException e) {
            Assert.assertTrue(e.getMessage().contains("already using"));
        }
        Mockito.verify(current, Mockito.never()).getSemanticVersion();
        Mockito.verify(target, Mockito.never()).getSemanticVersion();
    }

    @Test
    public void testValidateUpgradeTargetAllowsReplacementArtifactAtSameVersion() {
        kubernetesClusterManager.validateKubernetesUpgradeTarget(
                upgradeTargetVersion(41L, "1.34.2"), upgradeTargetVersion(42L, "1.34.2"));
    }

    @Test
    public void testValidateUpgradeTargetAllowsPatchUpgrade() {
        kubernetesClusterManager.validateKubernetesUpgradeTarget(
                upgradeTargetVersion(41L, "1.34.2"), upgradeTargetVersion(42L, "1.34.9"));
    }

    @Test
    public void testValidateUpgradeTargetAllowsNextMinorUpgrade() {
        kubernetesClusterManager.validateKubernetesUpgradeTarget(
                upgradeTargetVersion(41L, "1.34.12"), upgradeTargetVersion(42L, "1.35.9"));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateUpgradeTargetRejectsDowngrade() {
        kubernetesClusterManager.validateKubernetesUpgradeTarget(
                upgradeTargetVersion(41L, "1.34.9"), upgradeTargetVersion(42L, "1.34.2"));
    }

    @Test(expected = InvalidParameterValueException.class)
    public void testValidateUpgradeTargetRejectsSkippedMinor() {
        kubernetesClusterManager.validateKubernetesUpgradeTarget(
                upgradeTargetVersion(41L, "1.34.2"), upgradeTargetVersion(42L, "1.36.5"));
    }

    private KubernetesSupportedVersion upgradeTargetVersion(long id, String semanticVersion) {
        KubernetesSupportedVersion version = Mockito.mock(KubernetesSupportedVersion.class);
        Mockito.when(version.getId()).thenReturn(id);
        Mockito.when(version.getSemanticVersion()).thenReturn(semanticVersion);
        return version;
    }


    private void externalRemovalTarget(boolean external, boolean control, boolean etcd, boolean mapped) {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(cluster.getId()).thenReturn(901L);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Running);
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(vmInstanceDao.findById(81L)).thenReturn(vm);
        KubernetesClusterVmMapVO mapping = Mockito.mock(KubernetesClusterVmMapVO.class);
        Mockito.lenient().when(mapping.isExternalNode()).thenReturn(external);
        Mockito.lenient().when(mapping.isControlNode()).thenReturn(control);
        Mockito.lenient().when(mapping.isEtcdNode()).thenReturn(etcd);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterIdAndVmIdsIn(901L, List.of(81L)))
                .thenReturn(mapped ? List.of(mapping) : Collections.emptyList());
        kubernetesClusterManager.validateNodes(List.of(81L), null, null, cluster, true);
    }

    @Test public void externalWorkerRemovalAcceptsOnlyItsMappedWorker() { externalRemovalTarget(true, false, false, true); }
    @Test(expected = InvalidParameterValueException.class) public void externalRemovalRejectsUnmappedVm() { externalRemovalTarget(true, false, false, false); }
    @Test(expected = InvalidParameterValueException.class) public void externalRemovalRejectsManagedWorker() { externalRemovalTarget(false, false, false, true); }
    @Test(expected = InvalidParameterValueException.class) public void externalRemovalRejectsControlNode() { externalRemovalTarget(true, true, false, true); }
    @Test(expected = InvalidParameterValueException.class) public void externalRemovalRejectsEtcdNode() { externalRemovalTarget(true, false, true, true); }
    @Test(expected = InvalidParameterValueException.class) public void externalRemovalRejectsDuplicateIdsBeforeMutation() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Running);
        kubernetesClusterManager.validateNodes(List.of(81L, 81L), null, null, cluster, true);
    }
    @Test(expected = InvalidParameterValueException.class) public void externalNodeChangeRejectsActiveOperation() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Upgrading);
        kubernetesClusterManager.validateNodes(List.of(81L), null, null, cluster, true);
    }

    @Test(expected = InvalidParameterValueException.class) public void externalAdditionRejectsVmAlreadyMappedToAnotherCluster() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Running);
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        Mockito.when(vmInstanceDao.findById(81L)).thenReturn(vm);
        Mockito.when(kubernetesClusterVmMapDao.findByVmId(81L)).thenReturn(Mockito.mock(KubernetesClusterVmMapVO.class));
        kubernetesClusterManager.validateNodes(List.of(81L), 4L, "network", cluster, false);
    }

    @Test(expected = InvalidParameterValueException.class) public void externalAdditionRejectsFailedOrStoppedVmBeforeNetworkMutation() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Running);
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(vm.getState()).thenReturn(VirtualMachine.State.Error);
        Mockito.when(vmInstanceDao.findById(81L)).thenReturn(vm);
        try { kubernetesClusterManager.validateNodes(List.of(81L), 4L, "network", cluster, false); }
        finally { Mockito.verify(kubernetesClusterVmMapDao, Mockito.never()).findByVmId(81L); }
    }
    @Test
    public void partialScaleRecoveryRequiresSizeOnlyAndEveryMappedVmRunning() {
        KubernetesClusterVO cluster = Mockito.mock(KubernetesClusterVO.class);
        org.apache.cloudstack.api.command.user.kubernetes.cluster.ScaleKubernetesClusterCmd cmd =
                Mockito.mock(org.apache.cloudstack.api.command.user.kubernetes.cluster.ScaleKubernetesClusterCmd.class);
        Mockito.when(cluster.getId()).thenReturn(90L);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Alert);
        Mockito.when(cluster.getControlNodeCount()).thenReturn(1L);
        Mockito.when(cluster.getEtcdNodeCount()).thenReturn(0L);
        Mockito.when(cluster.getNodeCount()).thenReturn(3L);
        Mockito.when(cmd.getClusterSize()).thenReturn(2L);
        Mockito.when(cmd.getNodeIds()).thenReturn(null);
        Mockito.when(cmd.isAutoscalingEnabled()).thenReturn(null);
        Mockito.when(cmd.getServiceOfferingId()).thenReturn(null);
        Mockito.when(cmd.getMinSize()).thenReturn(null);
        Mockito.when(cmd.getMaxSize()).thenReturn(null);
        Mockito.when(kubernetesClusterVmMapDao.listByClusterId(90L)).thenReturn(List.of(
                new KubernetesClusterVmMapVO(90L, 100L, true), new KubernetesClusterVmMapVO(90L, 101L, false),
                new KubernetesClusterVmMapVO(90L, 102L, false)));
        VMInstanceVO vm = Mockito.mock(VMInstanceVO.class);
        Mockito.when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        Mockito.when(vmInstanceDao.findById(Mockito.anyLong())).thenReturn(vm);
        Assert.assertTrue(kubernetesClusterManager.isSafePartialScaleRecovery(cluster, cmd));
        Mockito.when(cmd.getClusterSize()).thenReturn(1L);
        Assert.assertFalse(kubernetesClusterManager.isSafePartialScaleRecovery(cluster, cmd));
        Mockito.when(cmd.getClusterSize()).thenReturn(2L);
        Mockito.when(vm.getState()).thenReturn(VirtualMachine.State.Stopped);
        Assert.assertFalse(kubernetesClusterManager.isSafePartialScaleRecovery(cluster, cmd));
        Mockito.lenient().when(vm.getState()).thenReturn(VirtualMachine.State.Running);
        Mockito.when(cmd.isAutoscalingEnabled()).thenReturn(true);
        Assert.assertFalse(kubernetesClusterManager.isSafePartialScaleRecovery(cluster, cmd));
        Mockito.lenient().when(cmd.isAutoscalingEnabled()).thenReturn(null);
        Mockito.when(cmd.getServiceOfferingId()).thenReturn(5L);
        Assert.assertFalse(kubernetesClusterManager.isSafePartialScaleRecovery(cluster, cmd));
        Mockito.lenient().when(cmd.getServiceOfferingId()).thenReturn(null);
        Mockito.when(cmd.getNodeIds()).thenReturn(List.of(101L));
        Assert.assertFalse(kubernetesClusterManager.isSafePartialScaleRecovery(cluster, cmd));
    }

}
