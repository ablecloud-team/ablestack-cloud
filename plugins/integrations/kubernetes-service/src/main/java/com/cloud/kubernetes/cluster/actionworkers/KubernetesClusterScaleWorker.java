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

package com.cloud.kubernetes.cluster.actionworkers;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.TimeUnit;

import javax.inject.Inject;

import com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.storage.VMTemplateVO;
import org.apache.cloudstack.api.ApiCommandResourceType;
import org.apache.cloudstack.api.InternalIdentity;
import org.apache.cloudstack.context.CallContext;
import org.apache.commons.collections.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import com.cloud.dc.DataCenter;
import com.cloud.exception.InsufficientCapacityException;
import com.cloud.exception.ManagementServerException;
import com.cloud.exception.NetworkRuleConflictException;
import com.cloud.exception.ResourceUnavailableException;
import com.cloud.exception.VirtualMachineMigrationException;
import com.cloud.kubernetes.cluster.KubernetesCluster;
import com.cloud.kubernetes.cluster.KubernetesClusterManagerImpl;
import com.cloud.kubernetes.cluster.KubernetesClusterService;
import com.cloud.kubernetes.cluster.KubernetesClusterVO;
import com.cloud.kubernetes.cluster.KubernetesClusterVmMapVO;
import com.cloud.kubernetes.cluster.KubernetesNodeComputeOffering;
import com.cloud.kubernetes.cluster.utils.KubernetesClusterUtil;
import com.cloud.network.IpAddress;
import com.cloud.network.Network;
import com.cloud.network.dao.LoadBalancerDao;
import com.cloud.network.dao.LoadBalancerVMMapDao;
import com.cloud.network.dao.LoadBalancerVO;
import com.cloud.network.dao.LoadBalancerVMMapVO;
import com.cloud.network.rules.FirewallRule;
import com.cloud.offering.ServiceOffering;
import com.cloud.storage.LaunchPermissionVO;
import com.cloud.uservm.UserVm;
import com.cloud.utils.Pair;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.ssh.SshHelper;
import com.cloud.vm.UserVmVO;
import org.apache.logging.log4j.Level;

import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.CONTROL;
import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.DEFAULT;
import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.ETCD;
import static com.cloud.kubernetes.cluster.KubernetesServiceHelper.KubernetesClusterNodeType.WORKER;

public class KubernetesClusterScaleWorker extends KubernetesClusterResourceModifierActionWorker {

    private Map<String, ServiceOffering> serviceOfferingNodeTypeMap;
    private Long clusterSize;
    private List<Long> nodeIds;
    private KubernetesCluster.State originalState;
    private Network network;
    private Long minSize;
    private Long maxSize;
    private Boolean isAutoscalingEnabled;
    private long scaleTimeoutTime;

    @Inject
    protected LoadBalancerDao loadBalancerDao;
    @Inject
    protected LoadBalancerVMMapDao loadBalancerVMMapDao;

    protected KubernetesClusterScaleWorker(final KubernetesCluster kubernetesCluster, final KubernetesClusterManagerImpl clusterManager) {
        super(kubernetesCluster, clusterManager);
    }

    public KubernetesClusterScaleWorker(final KubernetesCluster kubernetesCluster,
                                        final Map<String, ServiceOffering> serviceOfferingNodeTypeMap,
                                        final Long clusterSize,
                                        final List<Long> nodeIds,
                                        final Boolean isAutoscalingEnabled,
                                        final Long minSize,
                                        final Long maxSize,
                                        final KubernetesClusterManagerImpl clusterManager) {
        super(kubernetesCluster, clusterManager);
        this.serviceOfferingNodeTypeMap = serviceOfferingNodeTypeMap;
        this.nodeIds = nodeIds;
        this.isAutoscalingEnabled = isAutoscalingEnabled;
        this.minSize = minSize;
        this.maxSize = maxSize;
        this.originalState = kubernetesCluster.getState();
        if (this.nodeIds != null) {
            this.clusterSize = kubernetesCluster.getNodeCount() - this.nodeIds.size();
        } else {
            this.clusterSize = clusterSize;
        }

    }

    protected void init() {
        super.init();
        this.network = networkDao.findById(kubernetesCluster.getNetworkId());
    }

    private void logTransitStateToFailedIfNeededAndThrow(final Level logLevel, final String message, final Exception e) throws CloudRuntimeException {
        KubernetesCluster cluster = kubernetesClusterDao.findById(kubernetesCluster.getId());
        if (cluster != null && (KubernetesCluster.State.Scaling.equals(cluster.getState()) || KubernetesCluster.State.Recovering.equals(cluster.getState()))) {
            logTransitStateAndThrow(logLevel, message, kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed, e);
        } else {
            logAndThrow(logLevel, message, e);
        }
    }

    private void logTransitStateToFailedIfNeededAndThrow(final Level logLevel, final String message) throws CloudRuntimeException {
        logTransitStateToFailedIfNeededAndThrow(logLevel, message, null);
    }

    private void scaleKubernetesClusterIsolatedNetworkRules(final List<Long> clusterVMIds) throws ManagementServerException {
        IpAddress publicIp = getNetworkSourceNatIp(network);
        if (publicIp == null) {
            throw new ManagementServerException(String.format("No source NAT IP addresses found for network : %s, Kubernetes cluster : %s", network.getName(), kubernetesCluster.getName()));
        }

        // Remove existing SSH firewall rules
        FirewallRule firewallRule = removeSshFirewallRule(publicIp, network.getId());
        int existingFirewallRuleSourcePortEnd;
        if (firewallRule == null) {
            logger.warn("SSH firewall rule not found for Kubernetes cluster: {}. It may have been manually deleted or modified.", kubernetesCluster.getName());
            existingFirewallRuleSourcePortEnd = CLUSTER_NODES_DEFAULT_START_SSH_PORT + clusterVMIds.size() - 1;
        } else {
            existingFirewallRuleSourcePortEnd = firewallRule.getSourcePortEnd();
        }

        try {
            removePortForwardingRules(publicIp, network, owner, CLUSTER_NODES_DEFAULT_START_SSH_PORT, existingFirewallRuleSourcePortEnd);
        } catch (ResourceUnavailableException e) {
            throw new ManagementServerException(String.format("Failed to remove SSH port forwarding rules for removed VMs for the Kubernetes cluster : %s", kubernetesCluster.getName()), e);
        }
        setupKubernetesClusterIsolatedNetworkRules(publicIp, network, clusterVMIds, false);
    }

    private void scaleKubernetesClusterVpcTierRules(final List<Long> clusterVMIds) throws ManagementServerException {
        IpAddress publicIp = getVpcTierKubernetesPublicIp(network);
        if (publicIp == null) {
            throw new ManagementServerException(String.format("No public IP addresses found for VPC tier : %s, Kubernetes cluster : %s", network.getName(), kubernetesCluster.getName()));
        }
        try {
            removePortForwardingRules(publicIp, network, owner, CLUSTER_NODES_DEFAULT_START_SSH_PORT, CLUSTER_NODES_DEFAULT_START_SSH_PORT + clusterVMIds.size() - 1);
        } catch (ResourceUnavailableException e) {
            throw new ManagementServerException(String.format("Failed to remove SSH port forwarding rules for removed VMs for the Kubernetes cluster : %s", kubernetesCluster.getName()), e);
        }
        // Add port forwarding rule for SSH access on each node VM
        try {
           Map<Long, Integer> vmIdPortMap = getVmPortMap();
            provisionSshPortForwardingRules(publicIp, network, owner, clusterVMIds, vmIdPortMap);
        } catch (ResourceUnavailableException | NetworkRuleConflictException e) {
            throw new ManagementServerException(String.format("Failed to activate SSH port forwarding rules for the Kubernetes cluster : %s", kubernetesCluster.getName()), e);
        }
    }

    /**
     * Scale network rules for an existing Kubernetes cluster while scaling it
     * Open up firewall for SSH access from port NODES_DEFAULT_START_SSH_PORT to NODES_DEFAULT_START_SSH_PORT+n.
     * Also remove port forwarding rules for all virtual machines and re-create port-forwarding rule
     * to forward public IP traffic to all node VMs' private IP.
     * @param clusterVMIds
     * @throws ManagementServerException
     */
    protected void scaleKubernetesClusterNetworkRules(final List<Long> clusterVMIds) throws ManagementServerException {
        if (manager.isDirectAccess(network)) {
            if (logger.isDebugEnabled())
                logger.debug("Network: {} for Kubernetes cluster: {} is not an isolated network " +
                        "or ROUTED network, therefore, no need for network rules", network, kubernetesCluster);
            return;
        }
        if (network.getVpcId() != null) {
            scaleKubernetesClusterVpcTierRules(clusterVMIds);
            return;
        }
        scaleKubernetesClusterIsolatedNetworkRules(clusterVMIds);
    }

    protected KubernetesClusterVO updateKubernetesClusterEntryForNodeType(final Long newWorkerSize, final KubernetesClusterNodeType nodeType,
                                                                        final ServiceOffering newServiceOffering,
                                                                        final boolean updateNodeOffering, boolean updateClusterOffering) throws CloudRuntimeException {
        final ServiceOffering serviceOffering = newServiceOffering != null ? newServiceOffering
                : nodeType == DEFAULT ? serviceOfferingDao.findById(kubernetesCluster.getServiceOfferingId())
                : getExistingServiceOfferingForNodeType(nodeType, kubernetesCluster);
        final Long serviceOfferingId = newServiceOffering == null ? null : serviceOffering.getId();

        Pair<Long, Long> clusterCountAndCapacity = newWorkerSize != null && newServiceOffering == null && nodeType == WORKER
                ? calculateActualMappedCapacity(newWorkerSize + kubernetesCluster.getControlNodeCount() + kubernetesCluster.getEtcdNodeCount())
                : null;
        if (clusterCountAndCapacity == null) {
            clusterCountAndCapacity = calculateNewClusterCountAndCapacity(newWorkerSize, nodeType, serviceOffering);
        }
        long cores = clusterCountAndCapacity.first();
        long memory = clusterCountAndCapacity.second();

        KubernetesClusterVO kubernetesClusterVO = updateKubernetesClusterEntry(cores, memory, newWorkerSize, serviceOfferingId,
            kubernetesCluster.getAutoscalingEnabled(), kubernetesCluster.getMinSize(), kubernetesCluster.getMaxSize(), nodeType, updateNodeOffering, updateClusterOffering);
        if (kubernetesClusterVO == null) {
            logTransitStateAndThrow(Level.ERROR, String.format("Scaling Kubernetes cluster %s failed, unable to update Kubernetes cluster",
                    kubernetesCluster.getName()), kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed);
        }
        return kubernetesClusterVO;
    }

    protected Pair<Long, Long> calculateActualMappedCapacity(long expectedNodeCount) {
        List<KubernetesClusterVmMapVO> mappings = kubernetesClusterVmMapDao.listByClusterId(kubernetesCluster.getId());
        if (CollectionUtils.isEmpty(mappings) || mappings.size() != expectedNodeCount) {
            return null; // Created or pre-mutation state still requires the requested-size calculation.
        }
        long cores = 0;
        long memory = 0;
        for (KubernetesClusterVmMapVO mapping : mappings) {
            UserVmVO vm = userVmDao.findById(mapping.getVmId());
            ServiceOffering offering = getMappedVmOffering(vm);
            if (vm == null || vm.getRemoved() != null || offering == null) {
                throw new CloudRuntimeException("Cannot calculate Kubernetes capacity: mapped node or service offering is unavailable");
            }
            cores += offering.getCpu();
            memory += offering.getRamSize();
        }
        return new Pair<>(cores, memory);
    }

    private ServiceOffering getMappedVmOffering(UserVmVO vm) {
        if (vm == null) {
            return null;
        }
        ServiceOfferingVO offering = serviceOfferingDao.findById(vm.getServiceOfferingId());
        return offering != null && offering.isDynamic()
                ? serviceOfferingDao.findById(vm.getId(), offering.getId())
                : offering;
    }

    protected Pair<Long, Long> calculateNewClusterCountAndCapacity(Long newWorkerSize, KubernetesClusterNodeType nodeType, ServiceOffering serviceOffering) {
        long cores;
        long memory;
        long totalClusterSize = newWorkerSize == null ? kubernetesCluster.getTotalNodeCount() : (newWorkerSize + kubernetesCluster.getControlNodeCount() + kubernetesCluster.getEtcdNodeCount());

        if (nodeType == DEFAULT) {
            cores = serviceOffering.getCpu() * totalClusterSize;
            memory = serviceOffering.getRamSize() * totalClusterSize;
        } else {
            long nodeCount = WORKER == nodeType && newWorkerSize != null ? newWorkerSize : getNodeCountForType(nodeType, kubernetesCluster);
            List<KubernetesClusterVmMapVO> mappedVms = kubernetesClusterVmMapDao.listByClusterId(kubernetesCluster.getId());
            if (CollectionUtils.isNotEmpty(mappedVms) && mappedVms.size() == kubernetesCluster.getTotalNodeCount()) {
                // VM offering changes are already persisted here. Rebuild from the other
                // actual roles instead of subtracting a newly changed offering from stale totals.
                cores = serviceOffering.getCpu().longValue() * nodeCount;
                memory = serviceOffering.getRamSize().longValue() * nodeCount;
                for (KubernetesClusterVmMapVO map : mappedVms) {
                    boolean targetRole = nodeType == CONTROL ? map.isControlNode()
                            : nodeType == ETCD ? map.isEtcdNode() : !map.isControlNode() && !map.isEtcdNode();
                    if (targetRole) {
                        continue;
                    }
                    UserVmVO vm = userVmDao.findById(map.getVmId());
                    ServiceOffering offering = getMappedVmOffering(vm);
                    if (vm == null || vm.getRemoved() != null || offering == null) {
                        throw new CloudRuntimeException("Cannot calculate Kubernetes capacity: existing node or service offering is unavailable");
                    }
                    cores += offering.getCpu();
                    memory += offering.getRamSize();
                }
                return new Pair<>(cores, memory);
            }
            nodeCount = getNodeCountForType(nodeType, kubernetesCluster);
            Long existingOfferingId = getExistingOfferingIdForNodeType(nodeType, kubernetesCluster);
            if (existingOfferingId == null) {
                existingOfferingId = serviceOffering.getId();
            }
            ServiceOffering previousOffering = KubernetesNodeComputeOffering.fromCluster(serviceOfferingDao,
                    kubernetesClusterDetailsDao, kubernetesCluster.getId(), nodeType.name(), serviceOfferingDao.findById(existingOfferingId));
            Pair<Long, Long> previousNodesCapacity = calculateNodesCapacity(previousOffering, nodeCount);
            if (WORKER == nodeType) {
                nodeCount = newWorkerSize == null ? kubernetesCluster.getNodeCount() : newWorkerSize;
            }
            Pair<Long, Long> newNodesCapacity = calculateNodesCapacity(serviceOffering, nodeCount);
            Pair<Long, Long> newClusterCapacity = calculateClusterNewCapacity(kubernetesCluster, previousNodesCapacity, newNodesCapacity);
            cores = newClusterCapacity.first();
            memory = newClusterCapacity.second();
        }
        return new Pair<>(cores, memory);
    }

    private long getNodeCountForType(KubernetesClusterNodeType nodeType, KubernetesCluster kubernetesCluster) {
        if (WORKER == nodeType) {
            return kubernetesCluster.getNodeCount();
        } else if (CONTROL == nodeType) {
            return kubernetesCluster.getControlNodeCount();
        } else if (ETCD == nodeType) {
            return kubernetesCluster.getEtcdNodeCount();
        }
        return kubernetesCluster.getTotalNodeCount();
    }

    protected Pair<Long, Long> calculateClusterNewCapacity(KubernetesCluster kubernetesCluster,
                                                           Pair<Long, Long> previousNodeTypeCapacity,
                                                           Pair<Long, Long> newNodeTypeCapacity) {
        long previousCores = kubernetesCluster.getCores();
        long previousMemory = kubernetesCluster.getMemory();
        long newCores = previousCores - previousNodeTypeCapacity.first() + newNodeTypeCapacity.first();
        long newMemory = previousMemory - previousNodeTypeCapacity.second() + newNodeTypeCapacity.second();
        return new Pair<>(newCores, newMemory);
    }

    protected Pair<Long, Long> calculateNodesCapacity(ServiceOffering offering, long nodeCount) {
        return new Pair<>(offering.getCpu() * nodeCount, offering.getRamSize() * nodeCount);
    }

    static String quoteNodeName(String hostName) {
        return "'" + hostName.replace("'", "'\"'\"'") + "'";
    }

    static String buildNodeDrainCommand(String hostName) {
        // SshHelper's output reads can block beyond its channel wait timeout. Bound the
        // remote process itself, while preserving normal eviction and PDB checks.
        return "sudo /usr/bin/timeout --signal=TERM --kill-after=5s 55s /opt/bin/kubectl drain " + quoteNodeName(hostName)
                + " --ignore-daemonsets --delete-emptydir-data --timeout=50s --request-timeout=10s 2>&1";
    }

    static String buildNodeDeleteCommand(String hostName) {
        return "sudo /usr/bin/timeout --kill-after=5s 25s /opt/bin/kubectl delete node " + quoteNodeName(hostName)
                + " --request-timeout=10s 2>&1";
    }

    static String buildNodeUncordonCommand(String hostName) {
        return "sudo /usr/bin/timeout --kill-after=5s 20s /opt/bin/kubectl uncordon " + quoteNodeName(hostName)
                + " --request-timeout=10s 2>&1";
    }

    protected Pair<Boolean, String> executeNodeRemovalCommand(String ipAddress, int port, File pkFile, String command,
                                                               int waitResultTimeout) throws Exception {
        return SshHelper.sshExecute(ipAddress, port, getControlNodeLoginUser(), pkFile, null, command,
                10000, 10000, waitResultTimeout);
    }

    protected boolean removeKubernetesClusterNode(final String ipAddress, final int port, final UserVm userVm, final int retries, final int waitDuration) {
        File pkFile = getManagementServerSshPublicKeyFile();
        int retryCounter = 0;
        String hostName = userVm.getHostName();
        if (StringUtils.isEmpty(hostName)) {
            logger.warn("Cannot remove VM: {} from Kubernetes cluster: {} without its node name", userVm, kubernetesCluster);
            return false;
        }
        hostName = hostName.toLowerCase();
        while (retryCounter < retries) {
            retryCounter++;
            try {
                Pair<Boolean, String> result = executeNodeRemovalCommand(ipAddress, port, pkFile, buildNodeDrainCommand(hostName), 60000);
                if (!result.first()) {
                    logger.warn("Draining node: {} on VM: {} in Kubernetes cluster: {} unsuccessful: {}", hostName, userVm, kubernetesCluster, result.second());
                } else {
                    result = executeNodeRemovalCommand(ipAddress, port, pkFile, buildNodeDeleteCommand(hostName), 30000);
                    if (result.first()) {
                        return true;
                    } else {
                        logger.warn("Deleting node: {} on VM: {} in Kubernetes cluster: {} unsuccessful", hostName, userVm, kubernetesCluster);
                    }
                }
                break;
            } catch (Exception e) {
                String msg = String.format("Failed to remove Kubernetes cluster: %s node: %s on VM: %s", kubernetesCluster, hostName, userVm);
                logger.warn(msg, e);
            }
            try {
                Thread.sleep(waitDuration);
            } catch (InterruptedException ie) {
                logger.error("Error while waiting for Kubernetes cluster: {} node: {} on VM: {} removal", kubernetesCluster, hostName, userVm, ie);
            }
            retryCounter++;
        }
        try {
            Pair<Boolean, String> result = executeNodeRemovalCommand(ipAddress, port, pkFile, buildNodeUncordonCommand(hostName), 30000);
            if (!result.first()) {
                logger.warn("Failed to uncordon node: {} after unsuccessful removal from Kubernetes cluster: {}: {}", hostName, kubernetesCluster, result.second());
            }
        } catch (Exception e) {
            logger.warn("Failed to uncordon node: {} after unsuccessful removal from Kubernetes cluster: {}", hostName, kubernetesCluster, e);
        }
        return false;
    }

    protected boolean hasNativeServiceLoadBalancerBackends(long vmId, Set<String> rulePrefixes) {
        // Include revoke=true rows: they are removed only after applyLoadBalancerConfig succeeds.
        List<LoadBalancerVMMapVO> mappings = loadBalancerVMMapDao.listByInstanceId(vmId);
        if (mappings == null) {
            throw new CloudRuntimeException("Unable to read worker load balancer associations");
        }
        for (LoadBalancerVMMapVO mapping : mappings) {
            LoadBalancerVO rule = loadBalancerDao.findById(mapping.getLoadBalancerId());
            if (rule == null) {
                throw new CloudRuntimeException("Unable to determine ownership of worker load balancer association");
            }
            if (Objects.equals(rule.getNetworkId(), kubernetesCluster.getNetworkId())
                    && KubernetesNodeLoadBalancerDrain.ownsRule(rule.getName(), rulePrefixes)) {
                return true;
            }
        }
        return false;
    }

    protected long nodeLoadBalancerDrainTimeoutMillis() {
        // The native Service controller also has a 100-second node sync period.
        return 150000L;
    }

    protected boolean waitForNodeLoadBalancerExclusion(long vmId, Set<String> rulePrefixes) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(nodeLoadBalancerDrainTimeoutMillis());
        do {
            if (!hasNativeServiceLoadBalancerBackends(vmId, rulePrefixes)) {
                return true;
            }
            if (System.nanoTime() >= deadline) {
                break;
            }
            Thread.sleep(1000L);
        } while (System.nanoTime() < deadline);
        return false;
    }

    protected boolean removeKubernetesClusterWorkerNode(String ipAddress, int port, UserVm userVm, int retries, int waitDuration) {
        String nodeName = userVm.getHostName();
        if (StringUtils.isEmpty(nodeName)) {
            return false;
        }
        nodeName = nodeName.toLowerCase(java.util.Locale.ROOT);
        File pkFile = getManagementServerSshPublicKeyFile();
        KubernetesNodeLoadBalancerDrain.Snapshot snapshot = null;
        boolean labelAttempted = false;
        boolean removed = false;
        try {
            Pair<Boolean, String> node = executeNodeRemovalCommand(ipAddress, port, pkFile,
                    KubernetesNodeLoadBalancerDrain.nodeReadCommand(nodeName), 30000);
            Pair<Boolean, String> services = executeNodeRemovalCommand(ipAddress, port, pkFile,
                    KubernetesNodeLoadBalancerDrain.serviceReadCommand(), 30000);
            if (!node.first() || !services.first()) {
                logger.warn("Cannot establish native Service ownership before removing Kubernetes worker {}", nodeName);
                return false;
            }
            snapshot = KubernetesNodeLoadBalancerDrain.parseSnapshot(nodeName, node.second(), services.second());
            if (snapshot.serviceRulePrefixes.isEmpty()) {
                return removeKubernetesClusterNode(ipAddress, port, userVm, retries, waitDuration);
            }
            labelAttempted = true;
            Pair<Boolean, String> excluded = executeNodeRemovalCommand(ipAddress, port, pkFile,
                    KubernetesNodeLoadBalancerDrain.labelPatchCommand(nodeName, snapshot, true), 30000);
            if (!excluded.first() || !waitForNodeLoadBalancerExclusion(userVm.getId(), snapshot.serviceRulePrefixes)) {
                logger.warn("Native Service LB backend exclusion did not complete for worker {}; preserving Node and VM", nodeName);
                return false;
            }
            Pair<Boolean, String> currentNode = executeNodeRemovalCommand(ipAddress, port, pkFile,
                    KubernetesNodeLoadBalancerDrain.nodeReadCommand(nodeName), 30000);
            if (!currentNode.first() || !KubernetesNodeLoadBalancerDrain.stillOwnsExclusion(nodeName, snapshot, currentNode.second())) {
                logger.warn("Native node identity or LB exclusion owner changed for worker {}; refusing removal", nodeName);
                return false;
            }
            // Keep Node/CNI and VM running until the provider has applied backend removal.
            removed = removeKubernetesClusterNode(ipAddress, port, userVm, retries, waitDuration);
            return removed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("Interrupted while excluding Kubernetes worker {} from native Service load balancers", nodeName);
            return false;
        } catch (Exception e) {
            logger.warn("Failed to exclude Kubernetes worker {} from native Service load balancers; preserving Node and VM", nodeName, e);
            return false;
        } finally {
            if (!removed && labelAttempted && snapshot != null) {
                try {
                    Pair<Boolean, String> restored = executeNodeRemovalCommand(ipAddress, port, pkFile,
                            KubernetesNodeLoadBalancerDrain.labelPatchCommand(nodeName, snapshot, false), 30000);
                    if (!restored.first()) {
                        logger.warn("Could not restore LB exclusion label for Kubernetes worker {}; operator review required", nodeName);
                    }
                } catch (Exception e) {
                    logger.warn("Could not restore LB exclusion label for Kubernetes worker {}; operator review required", nodeName, e);
                }
            }
        }
    }

    private void validateKubernetesClusterScaleOfferingParameters() throws CloudRuntimeException {
        if (KubernetesCluster.State.Created.equals(originalState)) {
            return;
        }
        final long originalNodeCount = kubernetesCluster.getTotalNodeCount();
        List<KubernetesClusterVmMapVO> vmList = kubernetesClusterVmMapDao.listByClusterId(kubernetesCluster.getId());
        if (CollectionUtils.isEmpty(vmList) || vmList.size() < originalNodeCount) {
            logTransitStateToFailedIfNeededAndThrow(Level.WARN, String.format("Scaling Kubernetes cluster : %s failed, it is in unstable state as not enough existing VM instances found!", kubernetesCluster.getName()));
        }
    }

    private void validateKubernetesClusterScaleSizeParameters(KubernetesClusterNodeType nodeType) throws CloudRuntimeException {
        final long originalClusterSize = kubernetesCluster.getNodeCount();
        if (network == null) {
            logTransitStateToFailedIfNeededAndThrow(Level.WARN, String.format("Scaling failed for Kubernetes cluster : %s, cluster network not found", kubernetesCluster.getName()));
        }
        // Check capacity and transition state
        final long newVmRequiredCount = clusterSize - originalClusterSize;
        final ServiceOffering clusterServiceOffering = getExistingServiceOfferingForNodeType(nodeType, kubernetesCluster);
        if (clusterServiceOffering == null) {
            logTransitStateToFailedIfNeededAndThrow(Level.WARN, String.format("Scaling failed for Kubernetes cluster : %s, cluster service offering not found", kubernetesCluster.getName()));
        }
        if (newVmRequiredCount > 0) {
            final DataCenter zone = dataCenterDao.findById(kubernetesCluster.getZoneId());
            VMTemplateVO clusterTemplate = templateDao.findById(kubernetesCluster.getTemplateId());
            try {
                if (originalState.equals(KubernetesCluster.State.Running)) {
                    plan(newVmRequiredCount, zone, clusterServiceOffering, kubernetesCluster.getDomainId(), kubernetesCluster.getAccountId(), clusterTemplate.getHypervisorType(), clusterTemplate.getArch(), nodeType);
                } else {
                    plan(kubernetesCluster.getTotalNodeCount() + newVmRequiredCount, zone, clusterServiceOffering, kubernetesCluster.getDomainId(), kubernetesCluster.getAccountId(), clusterTemplate.getHypervisorType(), clusterTemplate.getArch(), nodeType);
                }
            } catch (InsufficientCapacityException e) {
                logTransitStateToFailedIfNeededAndThrow(Level.WARN, String.format("Scaling failed for Kubernetes cluster : %s in zone : %s, insufficient capacity: %s", kubernetesCluster.getName(), zone.getName(), e.getMessage()));
            }
        }
        List<KubernetesClusterVmMapVO> vmList = kubernetesClusterVmMapDao.listByClusterId(kubernetesCluster.getId());
        if (CollectionUtils.isEmpty(vmList) || vmList.size() < kubernetesCluster.getTotalNodeCount()) {
            logTransitStateToFailedIfNeededAndThrow(Level.ERROR, String.format("Scaling failed for Kubernetes cluster : %s, it is in unstable state as not enough existing VM instances found", kubernetesCluster.getName()));
        }
    }

    private void scaleKubernetesClusterOffering(KubernetesClusterNodeType nodeType, ServiceOffering serviceOffering,
                                                boolean updateNodeOffering, boolean updateClusterOffering) throws CloudRuntimeException {
        validateKubernetesClusterScaleOfferingParameters();
        List<KubernetesCluster.State> scalingStates = List.of(KubernetesCluster.State.Scaling, KubernetesCluster.State.ScalingStoppedCluster);
        if (!scalingStates.contains(kubernetesCluster.getState())) {
            stateTransitTo(kubernetesCluster.getId(), KubernetesCluster.Event.ScaleUpRequested);
        }
        if (KubernetesCluster.State.Created.equals(originalState)) {
            kubernetesCluster = updateKubernetesClusterEntryForNodeType(null, nodeType, serviceOffering, updateNodeOffering, updateClusterOffering);
            return;
        }
        final long size = getNodeCountForType(nodeType, kubernetesCluster);
        List<KubernetesClusterVmMapVO> vmList = kubernetesClusterVmMapDao.listByClusterIdAndVmType(kubernetesCluster.getId(), nodeType);
        final long tobeScaledVMCount =  Math.min(vmList.size(), size);
        for (long i = 0; i < tobeScaledVMCount; i++) {
            KubernetesClusterVmMapVO vmMapVO = vmList.get((int) i);
            UserVmVO userVM = userVmDao.findById(vmMapVO.getVmId());
            boolean result = false;
            try {
                result = userVmManager.upgradeVirtualMachine(userVM.getId(), serviceOffering.getId(), new HashMap<String, String>());
            } catch (RuntimeException | ResourceUnavailableException | ManagementServerException | VirtualMachineMigrationException e) {
                logTransitStateAndThrow(Level.ERROR, String.format("Scaling Kubernetes cluster : %s failed, unable to scale cluster VM : %s due to %s", kubernetesCluster.getName(), userVM.getDisplayName(), e.getMessage()), kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed, e);
            }
            if (!result) {
                logTransitStateAndThrow(Level.WARN, String.format("Scaling Kubernetes cluster : %s failed, unable to scale cluster VM : %s", kubernetesCluster.getName(), userVM.getDisplayName()),kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed);
            }
            if (System.currentTimeMillis() > scaleTimeoutTime) {
                logTransitStateAndThrow(Level.WARN, String.format("Scaling Kubernetes cluster : %s failed, scaling action timed out", kubernetesCluster.getName()),kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed);
            }
        }
        kubernetesCluster = updateKubernetesClusterEntryForNodeType(null, nodeType, serviceOffering, updateNodeOffering, updateClusterOffering);
    }

    private void removeNodesFromCluster(List<KubernetesClusterVmMapVO> vmMaps) throws CloudRuntimeException {
        for (KubernetesClusterVmMapVO vmMapVO : vmMaps) {
            UserVmVO userVM = userVmDao.findById(vmMapVO.getVmId());
            logger.info("Removing vm {} from cluster {}", userVM, kubernetesCluster);
            boolean removed = vmMapVO.isControlNode() || vmMapVO.isEtcdNode()
                    ? removeKubernetesClusterNode(publicIpAddress, sshPort, userVM, 3, 30000)
                    : removeKubernetesClusterWorkerNode(publicIpAddress, sshPort, userVM, 3, 30000);
            if (!removed) {
                logTransitStateAndThrow(Level.ERROR, String.format("Scaling failed for Kubernetes" +
                        " cluster %s, failed to remove Kubernetes node: %s running on VM : %s",
                        kubernetesCluster, userVM.getHostName(), userVM), kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed);
            }
            CallContext vmContext = CallContext.register(CallContext.current(),
                    ApiCommandResourceType.VirtualMachine);
            vmContext.setEventResourceId(userVM.getId());
            try {
                UserVm vm = userVmService.destroyVm(userVM.getId(), true);
                if (!userVmManager.expunge(userVM)) {
                    logTransitStateAndThrow(Level.ERROR, String.format("Scaling Kubernetes cluster %s failed, unable to expunge VM '%s'."
                            , kubernetesCluster, vm), kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed);
                }
            } catch (ResourceUnavailableException e) {
                logTransitStateAndThrow(Level.ERROR, String.format("Scaling Kubernetes cluster %s failed, unable to remove VM ID: %s",
                        kubernetesCluster, userVM), kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed, e);
            } finally {
                CallContext.unregister();
            }
            kubernetesClusterVmMapDao.expunge(vmMapVO.getId());
            kubernetesClusterDetailsDao.addDetail(kubernetesCluster.getId(), "operation.cleanup.network.pending", "scale", false);
            reconcileScaleMetadataFromMappings();
            if (System.currentTimeMillis() > scaleTimeoutTime) {
                logTransitStateAndThrow(Level.WARN, String.format("Scaling Kubernetes cluster %s failed, scaling action timed out",
                        kubernetesCluster), kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed);
            }
        }

        refreshScaleNetworkRules();
    }

    protected void reconcileScaleMetadataFromMappings() {
        List<KubernetesClusterVmMapVO> mappings = getKubernetesClusterVMMaps();
        long controls = mappings.stream().filter(KubernetesClusterVmMapVO::isControlNode).count();
        long etcd = mappings.stream().filter(KubernetesClusterVmMapVO::isEtcdNode).count();
        if (controls != kubernetesCluster.getControlNodeCount() || etcd != kubernetesCluster.getEtcdNodeCount()) {
            throw new CloudRuntimeException("Cannot reconcile scale metadata with missing control or etcd mappings");
        }
        long workers = mappings.stream().filter(m -> !m.isControlNode() && !m.isEtcdNode()).count();
        kubernetesCluster = updateKubernetesClusterEntryForNodeType(workers, WORKER, null, false, false);
    }

    protected void refreshScaleNetworkRules() {
        kubernetesClusterDetailsDao.addDetail(kubernetesCluster.getId(), "operation.cleanup.network.pending", "scale", false);
        try {
            List<Long> ids = getKubernetesClusterVMMaps().stream().filter(m -> !m.isEtcdNode())
                    .map(KubernetesClusterVmMapVO::getVmId).collect(Collectors.toList());
            scaleKubernetesClusterNetworkRules(ids);
            kubernetesClusterDetailsDao.removeDetail(kubernetesCluster.getId(), "operation.cleanup.network.pending");
        } catch (ManagementServerException failure) {
            logTransitStateAndThrow(Level.ERROR, "Kubernetes scale network cleanup is incomplete; actual node totals are preserved",
                    kubernetesCluster.getId(), KubernetesCluster.Event.OperationFailed, failure);
        }
    }

    private void scaleDownKubernetesClusterSize() throws CloudRuntimeException {
        if (!kubernetesCluster.getState().equals(KubernetesCluster.State.Scaling)) {
            stateTransitTo(kubernetesCluster.getId(), KubernetesCluster.Event.ScaleDownRequested);
        }
        List<KubernetesClusterVmMapVO> vmList;
        if (this.nodeIds != null) {
            vmList = getKubernetesClusterVMMapsForNodes(this.nodeIds).stream().filter(vm -> !vm.isExternalNode()).collect(Collectors.toList());
        } else {
            vmList = getWorkerNodesToRemove();
            if (vmList.isEmpty()) {
                logger.info("No nodes to remove from Kubernetes cluster: {}", kubernetesCluster);
                reconcileScaleMetadataFromMappings();
                refreshScaleNetworkRules();
                return;
            }
        }
        Collections.reverse(vmList);
        removeNodesFromCluster(vmList);
    }

    public List<KubernetesClusterVmMapVO> getWorkerNodesToRemove() {
        List<KubernetesClusterVmMapVO> workerVMsMap = getKubernetesClusterVMMaps().stream()
                .filter(vm -> !vm.isExternalNode() && !vm.isControlNode() && !vm.isEtcdNode())
                .collect(Collectors.toList());
        int totalWorkerNodes = workerVMsMap.size();
        int desiredWorkerNodes = clusterSize == null ? (int) kubernetesCluster.getNodeCount() : clusterSize.intValue();
        int toRemoveCount = Math.max(0, totalWorkerNodes - desiredWorkerNodes);
        if (toRemoveCount == 0) {
            return new ArrayList<>();
        }
        int startIndex = Math.max(0, totalWorkerNodes - toRemoveCount);
        return new ArrayList<>(workerVMsMap.subList(startIndex, totalWorkerNodes));
    }

    private void cleanupNewlyCreatedVms(Set<Long> originalVmIds) {
        List<KubernetesClusterVmMapVO> currentVmMaps = kubernetesClusterVmMapDao.listByClusterId(kubernetesCluster.getId());
        for (KubernetesClusterVmMapVO clusterVmMap : currentVmMaps) {
            if (originalVmIds.contains(clusterVmMap.getVmId())) {
                continue;
            }
            UserVmVO userVM = userVmDao.findById(clusterVmMap.getVmId());
            if (Objects.isNull(userVM)) {
                kubernetesClusterVmMapDao.expunge(clusterVmMap.getId());
                continue;
            }
            logger.warn("Cleaning up VM {} created during failed scale-up of Kubernetes cluster {}", userVM, kubernetesCluster);
            CallContext vmContext = CallContext.register(CallContext.current(), ApiCommandResourceType.VirtualMachine);
            vmContext.setEventResourceId(userVM.getId());
            try {
                userVmService.destroyVm(userVM.getId(), true);
                userVmManager.expunge(userVM);
            } catch (Exception e) {
                logger.warn("Failed to cleanup VM {} during scale-up rollback for Kubernetes cluster {}", userVM, kubernetesCluster, e);
            } finally {
                CallContext.unregister();
            }
            kubernetesClusterVmMapDao.expunge(clusterVmMap.getId());
        }
    }

    private void scaleUpKubernetesClusterSize(final long newVmCount) throws CloudRuntimeException {
        if (!kubernetesCluster.getState().equals(KubernetesCluster.State.Scaling)) {
            stateTransitTo(kubernetesCluster.getId(), KubernetesCluster.Event.ScaleUpRequested);
        }
        Set<Long> originalVmIds = kubernetesClusterVmMapDao.listByClusterId(kubernetesCluster.getId())
                .stream().map(KubernetesClusterVmMapVO::getVmId).collect(Collectors.toSet());
        List<UserVm> clusterVMs = new ArrayList<>();
        if (isDefaultTemplateUsed()) {
            LaunchPermissionVO launchPermission = new LaunchPermissionVO(clusterTemplate.getId(), owner.getId());
            launchPermissionDao.persist(launchPermission);
        }
        try {
            clusterVMs = provisionKubernetesClusterNodeVms((int)(newVmCount + kubernetesCluster.getNodeCount()), (int)kubernetesCluster.getNodeCount(), publicIpAddress, kubernetesCluster.getDomainId(), kubernetesCluster.getAccountId());
            updateLoginUserDetails(clusterVMs.stream().map(InternalIdentity::getId).collect(Collectors.toList()));
        } catch (CloudRuntimeException | ManagementServerException | ResourceUnavailableException | InsufficientCapacityException e) {
            cleanupNewlyCreatedVms(originalVmIds);
            logTransitStateToFailedIfNeededAndThrow(Level.ERROR, String.format("Scaling failed for Kubernetes cluster : %s, unable to provision node VM in the cluster", kubernetesCluster.getName()), e);
        }
        try {
            List<Long> externalNodeIds = getKubernetesClusterVMMaps().stream().filter(KubernetesClusterVmMapVO::isExternalNode).map(KubernetesClusterVmMapVO::getVmId).collect(Collectors.toList());
            List<Long> clusterVMIds = getKubernetesClusterVMMaps().stream().filter(vm -> !vm.isExternalNode() && !vm.isEtcdNode()).map(KubernetesClusterVmMapVO::getVmId).collect(Collectors.toList());
            clusterVMIds.addAll(externalNodeIds);
            scaleKubernetesClusterNetworkRules(clusterVMIds);
        } catch (ManagementServerException e) {
            cleanupNewlyCreatedVms(originalVmIds);
            logTransitStateToFailedIfNeededAndThrow(Level.ERROR, String.format("Scaling failed for Kubernetes cluster : %s, unable to update network rules", kubernetesCluster.getName()), e);
        }
        attachIsoKubernetesVMs(clusterVMs);
        KubernetesClusterVO kubernetesClusterVO = kubernetesClusterDao.findById(kubernetesCluster.getId());
        kubernetesClusterVO.setNodeCount(clusterSize);
        boolean readyNodesCountValid = KubernetesClusterUtil.validateKubernetesClusterReadyNodesCount(kubernetesClusterVO, publicIpAddress, sshPort,
                getControlNodeLoginUser(), sshKeyFile, scaleTimeoutTime, 15000);
        detachIsoKubernetesVMs(clusterVMs);
        deleteTemplateLaunchPermission();
        if (!readyNodesCountValid) { // Scaling failed
            cleanupNewlyCreatedVms(originalVmIds);
            logTransitStateToFailedIfNeededAndThrow(Level.ERROR, String.format("Scaling unsuccessful for Kubernetes cluster : %s as it does not have desired number of nodes in ready state", kubernetesCluster.getName()));
        }
    }

    private void scaleKubernetesClusterSize(KubernetesClusterNodeType nodeType) throws CloudRuntimeException {
        validateKubernetesClusterScaleSizeParameters(nodeType);
        final long originalClusterSize = kubernetesCluster.getNodeCount();
        final long newVmRequiredCount = clusterSize - originalClusterSize;
        if (KubernetesCluster.State.Created.equals(originalState)) {
            if (!kubernetesCluster.getState().equals(KubernetesCluster.State.Scaling)) {
                stateTransitTo(kubernetesCluster.getId(), newVmRequiredCount > 0 ? KubernetesCluster.Event.ScaleUpRequested : KubernetesCluster.Event.ScaleDownRequested);
            }
            kubernetesCluster = updateKubernetesClusterEntryForNodeType(null, nodeType, serviceOfferingNodeTypeMap.get(nodeType.name()), false, false);
            return;
        }
        Pair<String, Integer> publicIpSshPort = getKubernetesClusterServerIpSshPort(null);
        publicIpAddress = publicIpSshPort.first();
        sshPort = publicIpSshPort.second();
        if (StringUtils.isEmpty(publicIpAddress)) {
            logTransitStateToFailedIfNeededAndThrow(Level.ERROR, String.format("Scaling failed for Kubernetes cluster : %s, unable to retrieve associated public IP", kubernetesCluster.getName()));
        }
        if (newVmRequiredCount < 0) { // downscale
            scaleDownKubernetesClusterSize();
        } else { // upscale, same node count handled above
            scaleUpKubernetesClusterSize(newVmRequiredCount);
        }
        boolean updateNodeOffering = serviceOfferingNodeTypeMap.containsKey(nodeType.name());
        ServiceOffering nodeOffering = serviceOfferingNodeTypeMap.getOrDefault(nodeType.name(), null);
        kubernetesCluster = updateKubernetesClusterEntryForNodeType(clusterSize, nodeType, nodeOffering, updateNodeOffering, false);
    }

    private boolean isAutoscalingChanged() {
        if (this.isAutoscalingEnabled == null) {
            return false;
        }
        if (this.isAutoscalingEnabled != kubernetesCluster.getAutoscalingEnabled()) {
            return true;
        }
        if (minSize != null && (!minSize.equals(kubernetesCluster.getMinSize()))) {
            return true;
        }
        return maxSize != null && (!maxSize.equals(kubernetesCluster.getMaxSize()));
    }

    public boolean scaleCluster() throws CloudRuntimeException {
        init();
        if (logger.isInfoEnabled()) {
            logger.info("Scaling Kubernetes cluster {}", kubernetesCluster);
        }
        scaleTimeoutTime = System.currentTimeMillis() + KubernetesClusterService.KubernetesClusterScaleTimeout.value() * 1000;
        boolean partialRecovery = originalState == KubernetesCluster.State.Alert;
        if (partialRecovery) {
            if (!stateTransitTo(kubernetesCluster.getId(), KubernetesCluster.Event.RecoveryRequested)) {
                throw new CloudRuntimeException("Kubernetes partial scale recovery state changed; retry after inspection");
            }
            reconcileScaleMetadataFromMappings();
            refreshScaleNetworkRules();
        } else if (kubernetesClusterDetailsDao.findDetail(kubernetesCluster.getId(), "operation.cleanup.network.pending") != null) {
            reconcileScaleMetadataFromMappings();
            refreshScaleNetworkRules();
        }
        final long originalClusterSize = kubernetesCluster.getNodeCount();

        // DEFAULT node type means only the global service offering has been set for the Kubernetes cluster
        boolean scaleClusterDefaultOffering = serviceOfferingNodeTypeMap.containsKey(DEFAULT.name());
        if (scaleClusterDefaultOffering) {
            final ServiceOffering existingServiceOffering = serviceOfferingDao.findById(kubernetesCluster.getServiceOfferingId());
            final ServiceOffering existingControlOffering = serviceOfferingDao.findById(kubernetesCluster.getControlNodeServiceOfferingId());
            final ServiceOffering existingWorkerOffering = serviceOfferingDao.findById(kubernetesCluster.getWorkerNodeServiceOfferingId());
            if (existingServiceOffering == null && ObjectUtils.anyNull(existingControlOffering, existingWorkerOffering)) {
                logAndThrow(Level.ERROR, String.format("Scaling Kubernetes cluster : %s failed, service offering for the Kubernetes cluster not found!", kubernetesCluster.getName()));
            }
        }

        final boolean autoscalingChanged = isAutoscalingChanged();
        ServiceOffering defaultServiceOffering = serviceOfferingNodeTypeMap.getOrDefault(DEFAULT.name(), null);

        for (KubernetesClusterNodeType nodeType : Arrays.asList(CONTROL, ETCD, WORKER)) {
            boolean isWorkerNode = WORKER == nodeType;
            final long newVMRequired = (!isWorkerNode || clusterSize == null) ? 0 : clusterSize - originalClusterSize;
            if (!scaleClusterDefaultOffering && !serviceOfferingNodeTypeMap.containsKey(nodeType.name()) && newVMRequired == 0
                    && !(isWorkerNode && autoscalingChanged)) {
                continue;
            }

            ServiceOffering existingServiceOffering = getExistingServiceOfferingForNodeType(nodeType, kubernetesCluster);
            ServiceOffering scalingServiceOffering = serviceOfferingNodeTypeMap.getOrDefault(nodeType.name(), defaultServiceOffering);
            if (scalingServiceOffering != null && scalingServiceOffering.isDynamic()
                    && Objects.equals(scalingServiceOffering.getId(), existingServiceOffering.getId())) {
                scalingServiceOffering = null;
            }
            boolean isNodeOfferingScalingNeeded = isServiceOfferingScalingNeededForNodeType(existingServiceOffering, scalingServiceOffering);
            boolean updateNodeOffering = serviceOfferingNodeTypeMap.containsKey(nodeType.name()) || isNodeOfferingScalingNeeded;

            boolean updateClusterOffering = isWorkerNode && scaleClusterDefaultOffering;
            if (isWorkerNode && autoscalingChanged) {
                boolean autoScaled = autoscaleCluster(this.isAutoscalingEnabled, minSize, maxSize);
                if (autoScaled && isNodeOfferingScalingNeeded) {
                    scaleKubernetesClusterOffering(nodeType, scalingServiceOffering, updateNodeOffering, updateClusterOffering);
                }
                stateTransitTo(kubernetesCluster.getId(), autoScaled ? KubernetesCluster.Event.OperationSucceeded : KubernetesCluster.Event.OperationFailed);
                return autoScaled;
            }
            final boolean clusterSizeScalingNeeded = isWorkerNode && clusterSize != null && clusterSize != originalClusterSize;
            if (isNodeOfferingScalingNeeded && clusterSizeScalingNeeded) {
                if (newVMRequired > 0) {
                    scaleKubernetesClusterOffering(nodeType, scalingServiceOffering, updateNodeOffering, updateClusterOffering);
                    scaleKubernetesClusterSize(nodeType);
                } else {
                    scaleKubernetesClusterSize(nodeType);
                    scaleKubernetesClusterOffering(nodeType, scalingServiceOffering, updateNodeOffering, updateClusterOffering);
                }
            } else if (isNodeOfferingScalingNeeded) {
                scaleKubernetesClusterOffering(nodeType, scalingServiceOffering, updateNodeOffering, updateClusterOffering);
            } else if (clusterSizeScalingNeeded) {
                scaleKubernetesClusterSize(nodeType);
            }
        }

        if (partialRecovery) {
            Pair<String, Integer> endpoint = getKubernetesClusterServerIpSshPort(null);
            if (!KubernetesClusterUtil.validateKubernetesClusterReadyNodesCount(kubernetesCluster, endpoint.first(), endpoint.second(),
                    getControlNodeLoginUser(), sshKeyFile, scaleTimeoutTime, 15000)) {
                logTransitStateToFailedIfNeededAndThrow(Level.ERROR, "Partial scale recovery did not reach the actual native Ready node count");
            }
        }
        reconcileNvidiaAddon();
        stateTransitTo(kubernetesCluster.getId(), KubernetesCluster.Event.OperationSucceeded);
        return true;
    }

    private ServiceOffering getExistingServiceOfferingForNodeType(KubernetesClusterNodeType nodeType, KubernetesCluster kubernetesCluster) {
        Long existingOfferingId = getExistingOfferingIdForNodeType(nodeType, kubernetesCluster);
        if (existingOfferingId == null) {
            logAndThrow(Level.ERROR, String.format("The Kubernetes cluster %s does not have a service offering set for node type %s",
                    kubernetesCluster.getName(), nodeType.name()));
        }
        ServiceOfferingVO existingOffering = serviceOfferingDao.findById(existingOfferingId);
        if (existingOffering == null) {
            logAndThrow(Level.ERROR, String.format("Cannot find service offering with ID %s set on the Kubernetes cluster %s node type %s",
                    existingOfferingId, kubernetesCluster.getName(), nodeType.name()));
        }
        return KubernetesNodeComputeOffering.fromCluster(serviceOfferingDao, kubernetesClusterDetailsDao,
                kubernetesCluster.getId(), nodeType.name(), existingOffering);
    }

    protected void compareExistingToScalingServiceOfferingForNodeType(Long existingOfferingId, Long scalingOfferingId,
                                                                      KubernetesClusterNodeType nodeType) {
        if (existingOfferingId.equals(scalingOfferingId)) {
            String err = String.format("Cannot scale the nodes of type %s as the provided offering %s " +
                    "is the same as the existing offering", nodeType.name(), scalingOfferingId);
            logger.error(err);
            throw new CloudRuntimeException(err);
        }
    }

    protected boolean isServiceOfferingScalingNeededForNodeType(ServiceOffering existingServiceOffering,
                                                                ServiceOffering scalingServiceOffering) {
        return scalingServiceOffering != null && existingServiceOffering != null &&
                scalingServiceOffering.getId() != existingServiceOffering.getId();
    }

    protected Long getExistingOfferingIdForNodeType(KubernetesClusterNodeType nodeType, KubernetesCluster kubernetesCluster) {
        Long configured = nodeType == CONTROL ? kubernetesCluster.getControlNodeServiceOfferingId()
                : nodeType == ETCD ? kubernetesCluster.getEtcdNodeServiceOfferingId()
                : nodeType == WORKER ? kubernetesCluster.getWorkerNodeServiceOfferingId() : null;
        Long fallback = configured != null ? configured : kubernetesCluster.getServiceOfferingId();
        List<KubernetesClusterVmMapVO> clusterVms = kubernetesClusterVmMapDao.listByClusterIdAndVmType(kubernetesCluster.getId(), nodeType);
        if (CollectionUtils.isEmpty(clusterVms)) {
            return fallback;
        }
        UserVmVO clusterUserVm = userVmDao.findById(clusterVms.get(0).getVmId());
        return clusterUserVm == null ? fallback : clusterUserVm.getServiceOfferingId();
    }

}
