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

import java.util.Arrays;
import java.util.Collections;
import com.cloud.kubernetes.cluster.KubernetesCluster;
import com.cloud.kubernetes.cluster.KubernetesClusterDetailsVO;
import com.cloud.kubernetes.cluster.KubernetesClusterVO;
import com.cloud.kubernetes.cluster.KubernetesClusterManagerImpl;
import com.cloud.kubernetes.cluster.KubernetesClusterVmMapVO;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterDao;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterDetailsDao;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterVmMapDao;
import com.cloud.utils.db.SearchBuilder;
import com.cloud.utils.db.SearchCriteria;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.vm.dao.VMInstanceDao;
import com.cloud.vm.VMInstanceVO;
import org.apache.cloudstack.framework.jobs.AsyncJob;
import org.apache.cloudstack.framework.jobs.dao.AsyncJobDao;
import org.apache.cloudstack.framework.jobs.impl.AsyncJobVO;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class KubernetesCreatedFailureCleanupTest {
    private KubernetesCluster cluster;
    private KubernetesClusterManagerImpl manager;
    private KubernetesClusterDestroyWorker worker;
    private KubernetesClusterVmMapDao maps;
    private KubernetesClusterDetailsDao details;
    private AsyncJobVO failed;
    @Before public void setup() {
        cluster = Mockito.mock(KubernetesCluster.class);
        Mockito.when(cluster.getId()).thenReturn(3L);
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Created);
        Mockito.when(cluster.getName()).thenReturn("test-cluster");
        Mockito.when(cluster.getNetworkId()).thenReturn(7L);
        Mockito.when(cluster.getEtcdNodeCount()).thenReturn(0L);
        manager = Mockito.mock(KubernetesClusterManagerImpl.class);
        worker = Mockito.spy(new KubernetesClusterDestroyWorker(cluster, manager));
        maps = Mockito.mock(KubernetesClusterVmMapDao.class);
        details = Mockito.mock(KubernetesClusterDetailsDao.class);
        worker.kubernetesClusterVmMapDao = maps;
        worker.kubernetesClusterDetailsDao = details;
        worker.kubernetesClusterDao = Mockito.mock(KubernetesClusterDao.class);
        worker.vmInstanceDao = Mockito.mock(VMInstanceDao.class);
        worker.asyncJobDao = Mockito.mock(AsyncJobDao.class);
        SearchBuilder<AsyncJobVO> builder = Mockito.mock(SearchBuilder.class);
        Mockito.when(builder.entity()).thenReturn(Mockito.mock(AsyncJobVO.class));
        Mockito.when(builder.create()).thenReturn(Mockito.mock(SearchCriteria.class));
        Mockito.when(worker.asyncJobDao.createSearchBuilder()).thenReturn(builder);
        failed = Mockito.mock(AsyncJobVO.class);
        Mockito.when(failed.getId()).thenReturn(5L);
        Mockito.when(failed.getUuid()).thenReturn("failed-create-job");
        Mockito.when(failed.getStatus()).thenReturn(AsyncJob.Status.FAILED);
        Mockito.when(worker.asyncJobDao.searchIncludingRemoved(Mockito.any(), Mockito.isNull(), Mockito.isNull(), Mockito.eq(false))).thenReturn(Collections.singletonList(failed));
        Mockito.doReturn(true).when(worker).stateTransitTo(Mockito.eq(3L), Mockito.any());
    }
    @Test public void softRemovedFailedCreationWithNoNodesReconcilesUsingRealJobReceipt() {
        KubernetesClusterVO reconciled = Mockito.mock(KubernetesClusterVO.class);
        Mockito.when(reconciled.getState()).thenReturn(KubernetesCluster.State.Error);
        Mockito.when(worker.kubernetesClusterDao.findById(3L)).thenReturn(reconciled);
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(worker.asyncJobDao).searchIncludingRemoved(Mockito.any(), Mockito.isNull(), Mockito.isNull(), Mockito.eq(false));
        Mockito.verify(details).addDetail(3L, "lifecycle.creation.failed.job", "failed-create-job", false);
        Mockito.verify(details).addDetail(3L, "lifecycle.provisioning.phase", "Preflight", false);
        Mockito.verify(worker).stateTransitTo(3L, KubernetesCluster.Event.StartRequested);
        Mockito.verify(worker).stateTransitTo(3L, KubernetesCluster.Event.CreateFailed);
    }
    private void rejectsWithoutCleanupMarker() {
        try { worker.reconcileFailedCreationBeforeDelete(); fail("unverified creation must be preserved"); }
        catch (CloudRuntimeException expected) {
            Mockito.verify(details, Mockito.never()).addDetail(Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean());
            Mockito.verify(worker, Mockito.never()).stateTransitTo(Mockito.anyLong(), Mockito.any());
        }
    }
    @Test public void activeCreationEvenWithOlderFailureIsPreserved() {
        AsyncJobVO pending = Mockito.mock(AsyncJobVO.class);
        Mockito.when(pending.getId()).thenReturn(4L);
        Mockito.when(pending.getStatus()).thenReturn(AsyncJob.Status.IN_PROGRESS);
        Mockito.when(worker.asyncJobDao.searchIncludingRemoved(Mockito.any(), Mockito.isNull(), Mockito.isNull(), Mockito.eq(false))).thenReturn(Arrays.asList(failed, pending));
        rejectsWithoutCleanupMarker();
    }
    @Test public void noCreationEvidenceIsPreserved() {
        Mockito.when(worker.asyncJobDao.searchIncludingRemoved(Mockito.any(), Mockito.isNull(), Mockito.isNull(), Mockito.eq(false))).thenReturn(Collections.emptyList());
        rejectsWithoutCleanupMarker();
    }
    @Test public void successfulCreationIsNotReclassifiedAsFailed() {
        Mockito.when(failed.getStatus()).thenReturn(AsyncJob.Status.SUCCEEDED); rejectsWithoutCleanupMarker();
    }
    @Test public void provisionedNodesAreNeverReclassifiedAsPreflight() {
        Mockito.when(maps.listByClusterId(3L)).thenReturn(Collections.singletonList(Mockito.mock(KubernetesClusterVmMapVO.class)));
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verifyNoInteractions(worker.asyncJobDao);
        Mockito.verifyNoInteractions(details);
    }
    private String serializedFailure(String message) {
        org.apache.cloudstack.api.response.ExceptionResponse response = new org.apache.cloudstack.api.response.ExceptionResponse();
        response.setErrorText(message);
        return org.apache.cloudstack.framework.jobs.impl.JobSerializerHelper.toSerializedString(response);
    }
    @Test public void legacyFirstControlFailureWithoutAnyNodesCanBeCleaned() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Error);
        Mockito.when(failed.getResult()).thenReturn(serializedFailure("Provisioning the control VM failed in the Kubernetes cluster : test-cluster"));
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(worker, Mockito.never()).stateTransitTo(Mockito.anyLong(), Mockito.any());
        Mockito.verify(details).addDetail(3L, "lifecycle.creation.failed.job", "failed-create-job", false);
    }
    @Test public void legacyNoPublicIpCreationFailureWithNoNodesCanBeCleaned() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Error);
        Mockito.when(failed.getResult()).thenReturn(serializedFailure("Failed to start Kubernetes cluster : test-cluster as no public IP found for the cluster"));
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details).addDetail(3L, "lifecycle.creation.failed.job", "failed-create-job", false);
    }
    @Test public void noPublicIpFailureWithUntrackedVmCannotSkipCsiCleanup() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Error);
        Mockito.when(failed.getResult()).thenReturn(serializedFailure("Failed to start Kubernetes cluster : test-cluster as no public IP found for the cluster"));
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L), Mockito.any()))
                .thenReturn(Collections.singletonList(Mockito.mock(VMInstanceVO.class)));
        rejectsWithoutCleanupMarker();
    }
    @Test public void laterFailureIsNotTreatedAsUnprovisioned() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Error);
        Mockito.when(failed.getResult()).thenReturn(serializedFailure("CSI deployment failed"));
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details, Mockito.never()).addDetail(Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean());
    }
    @Test public void untrackedExistingNodeVmBlocksUnprovisionedCleanup() {
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L), Mockito.any()))
                .thenReturn(Collections.singletonList(Mockito.mock(VMInstanceVO.class)));
        rejectsWithoutCleanupMarker();
    }
    @Test public void realCredentialPreparationFailureUsesNormalCreationFailureStates() {
        KubernetesClusterStartWorker start = Mockito.spy(new KubernetesClusterStartWorker(cluster, manager));
        start.kubernetesClusterVmMapDao = maps; start.kubernetesClusterDetailsDao = details;
        Mockito.doReturn(true).when(start).stateTransitTo(Mockito.eq(3L), Mockito.any());
        start.recordCreationCredentialFailure();
        Mockito.verify(details).addDetail(3L, "lifecycle.provisioning.phase", "Preflight", false);
        Mockito.verify(start).stateTransitTo(3L, KubernetesCluster.Event.StartRequested);
        Mockito.verify(start).stateTransitTo(3L, KubernetesCluster.Event.CreateFailed);
        Mockito.verify(maps, Mockito.never()).removeByClusterId(Mockito.anyLong());
    }
    private java.util.List<KubernetesClusterVmMapVO> uninstalledNodes() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Error);
        Mockito.when(cluster.getAccountId()).thenReturn(22L);
        Mockito.when(cluster.getClusterType()).thenReturn(KubernetesCluster.ClusterType.CloudManaged);
        Mockito.when(details.findDetail(3L, "lifecycle.provisioning.phase"))
                .thenReturn(new com.cloud.kubernetes.cluster.KubernetesClusterDetailsVO(3L,"lifecycle.provisioning.phase","Nodes",false));
        Mockito.when(failed.getResult()).thenReturn(serializedFailure("Provisioning node VM failed in the Kubernetes cluster : test-cluster"));
        worker.userVmDao=Mockito.mock(com.cloud.vm.dao.UserVmDao.class);
        worker.kubernetesSupportedVersionDao=Mockito.mock(com.cloud.kubernetes.version.dao.KubernetesSupportedVersionDao.class);
        com.cloud.kubernetes.version.KubernetesSupportedVersionVO version=Mockito.mock(com.cloud.kubernetes.version.KubernetesSupportedVersionVO.class);
        Mockito.when(version.getSemanticVersion()).thenReturn("1.34.12");
        Mockito.when(worker.kubernetesSupportedVersionDao.findById(Mockito.anyLong())).thenReturn(version);
        java.util.List<KubernetesClusterVmMapVO> nodes=new java.util.ArrayList<>();
        java.util.List<VMInstanceVO> vms=new java.util.ArrayList<>();
        for(long id:new long[]{11L,12L}){
            KubernetesClusterVmMapVO node=Mockito.mock(KubernetesClusterVmMapVO.class);
            Mockito.when(node.getVmId()).thenReturn(id);Mockito.when(node.getNodeVersion()).thenReturn("1.34.12");
            nodes.add(node);
            com.cloud.vm.UserVmVO vm=Mockito.mock(com.cloud.vm.UserVmVO.class);
            Mockito.when(vm.getId()).thenReturn(id);Mockito.when(vm.getAccountId()).thenReturn(22L);
            Mockito.when(vm.getIsoId()).thenReturn(null);
            Mockito.when(worker.userVmDao.findById(id)).thenReturn(vm);vms.add(vm);
        }
        Mockito.when(maps.listByClusterId(3L)).thenReturn(nodes);
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L),Mockito.any())).thenReturn(vms);
        return nodes;
    }
    @Test public void failedNodeProvisioningWithUnattachedIsoUsesVerifiedReceipt() {
        uninstalledNodes();assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details).addDetail(3L,"lifecycle.creation.failed.job","failed-create-job",false);
        Mockito.verify(details).addDetail(3L,"lifecycle.provisioning.phase","NodeProvisioningFailed",false);
        Mockito.verify(worker,Mockito.never()).stateTransitTo(Mockito.anyLong(),Mockito.any());
    }
    @Test
    public void retiredVmOnRetainedNetworkDoesNotBlockVerifiedFailureCleanup() {
        java.util.List<KubernetesClusterVmMapVO> nodes = uninstalledNodes();
        VMInstanceVO retired = Mockito.mock(VMInstanceVO.class);
        Mockito.when(retired.getId()).thenReturn(30L);
        Mockito.when(retired.getState()).thenReturn(com.cloud.vm.VirtualMachine.State.Destroyed);
        Mockito.when(details.findDetail(3L, "networkCleanup"))
                .thenReturn(new KubernetesClusterDetailsVO(3L, "networkCleanup", "false", true));
        java.util.List<VMInstanceVO> networkVms = java.util.List.of(
                worker.userVmDao.findById(11L), worker.userVmDao.findById(12L), retired);
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L), Mockito.any())).thenReturn(networkVms);
        assertTrue(worker.reconcileUninstalledNodeProvisioningFailure(nodes));

        Mockito.when(retired.getState()).thenReturn(com.cloud.vm.VirtualMachine.State.Running);
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(nodes));

        Mockito.when(retired.getState()).thenReturn(com.cloud.vm.VirtualMachine.State.Destroyed);
        Mockito.when(details.findDetail(3L, "networkCleanup"))
                .thenReturn(new KubernetesClusterDetailsVO(3L, "networkCleanup", "true", true));
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(nodes));
    }

    @Test public void bootstrapReceiptRejectsPartialNodeShortcut() {
        uninstalledNodes();
        Mockito.when(details.findDetail(3L,"lifecycle.bootstrap.started")).thenReturn(new com.cloud.kubernetes.cluster.KubernetesClusterDetailsVO(3L,"lifecycle.bootstrap.started","v1",false));
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verifyNoInteractions(worker.asyncJobDao);
    }
    @Test public void attachedIsoRejectsPartialNodeShortcut() {
        uninstalledNodes();Mockito.when(worker.userVmDao.findById(11L).getIsoId()).thenReturn(90L);
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details,Mockito.never()).addDetail(Mockito.anyLong(),Mockito.anyString(),Mockito.anyString(),Mockito.anyBoolean());
    }
    @Test public void foreignNetworkVmRejectsPartialNodeShortcut() {
        uninstalledNodes();VMInstanceVO extra=Mockito.mock(VMInstanceVO.class);Mockito.when(extra.getId()).thenReturn(99L);
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L),Mockito.any())).thenReturn(java.util.Arrays.asList(extra));
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
    }
    @Test public void differentOwnerOrVersionRejectsPartialNodeShortcut() {
        java.util.List<KubernetesClusterVmMapVO> nodes=uninstalledNodes();
        Mockito.when(nodes.get(0).getNodeVersion()).thenReturn("1.35.9");
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.when(nodes.get(0).getNodeVersion()).thenReturn("1.34.12");
        Mockito.when(worker.userVmDao.findById(11L).getAccountId()).thenReturn(23L);
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
    }
    @Test public void activeOrSuccessfulCreationRejectsPartialNodeShortcut() {
        uninstalledNodes();Mockito.when(failed.getStatus()).thenReturn(AsyncJob.Status.IN_PROGRESS);
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.when(failed.getStatus()).thenReturn(AsyncJob.Status.SUCCEEDED);
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
    }
    @Test public void legacyStartingFailedCreateWithNodesChangesOnlyStateAndKeepsFullCleanup() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Starting);
        Mockito.when(maps.listByClusterId(3L)).thenReturn(Collections.singletonList(Mockito.mock(KubernetesClusterVmMapVO.class)));
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(worker).stateTransitTo(3L, KubernetesCluster.Event.CreateFailed);
        Mockito.verifyNoInteractions(worker.vmInstanceDao);
        Mockito.verify(details, Mockito.never()).addDetail(Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean());
    }
    @Test public void activeStartingCreateCannotBeReconciledForDeletion() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Starting);
        Mockito.when(maps.listByClusterId(3L)).thenReturn(Collections.singletonList(Mockito.mock(KubernetesClusterVmMapVO.class)));
        Mockito.when(failed.getStatus()).thenReturn(AsyncJob.Status.IN_PROGRESS);
        rejectsWithoutCleanupMarker();
    }
    private void legacyAlertPreflight() {
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Alert);
        Mockito.when(cluster.getClusterType()).thenReturn(KubernetesCluster.ClusterType.CloudManaged);
        KubernetesClusterDetailsVO phase = Mockito.mock(KubernetesClusterDetailsVO.class);
        Mockito.when(phase.getValue()).thenReturn("Preflight");
        Mockito.when(details.findDetail(3L, "lifecycle.provisioning.phase")).thenReturn(phase);
    }
    @Test public void scannerAlertWithNoNodesAndFailedPreflightCanBeCleaned() {
        legacyAlertPreflight();
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details).addDetail(3L, "lifecycle.creation.failed.job", "failed-create-job", false);
        Mockito.verify(worker, Mockito.never()).stateTransitTo(Mockito.anyLong(), Mockito.any());
    }
    @Test public void preflightWithInitializedApiCannotSkipNativeCleanup() {
        legacyAlertPreflight();Mockito.when(cluster.getEndpoint()).thenReturn("https://192.0.2.1:6443/");
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details, Mockito.never()).addDetail(Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean());
    }
    @Test public void preflightWithBootstrapMarkerCannotSkipNativeCleanup() {
        legacyAlertPreflight();Mockito.when(details.findDetail(3L, "lifecycle.bootstrap.started")).thenReturn(Mockito.mock(KubernetesClusterDetailsVO.class));
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details, Mockito.never()).addDetail(Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean());
    }

    @Test public void preflightWithProviderOwnershipCannotSkipNativeCleanup() {
        legacyAlertPreflight();Mockito.doReturn(true).when(worker).ownershipCleanupEnabled();
        assertFalse(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details, Mockito.never()).addDetail(Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean());
    }
    @Test public void alertPreflightWithUntrackedNetworkVmIsPreserved() {
        legacyAlertPreflight();
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L), Mockito.any()))
                .thenReturn(Collections.singletonList(Mockito.mock(VMInstanceVO.class)));
        rejectsWithoutCleanupMarker();
    }


    @Test public void legacyUnexpectedRuntimeFailureRecoversWithoutParsingErrorText() {
        uninstalledNodes(); Mockito.when(failed.getResult()).thenReturn(serializedFailure("StringIndexOutOfBoundsException"));
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
        Mockito.verify(details).addDetail(3L, "lifecycle.creation.failed.job", "failed-create-job", false);
    }
    @Test public void legacyAsyncStartFailureWithNoSerializedResultStillUsesActualFailedJob() {
        uninstalledNodes(); Mockito.when(failed.getResult()).thenReturn(null);
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
    }
    @Test public void failureBeforeFirstNodeMappingRecoversOnlyWhenNetworkHasNoVms() {
        uninstalledNodes(); Mockito.when(maps.listByClusterId(3L)).thenReturn(Collections.emptyList());
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L), Mockito.any())).thenReturn(Collections.emptyList());
        assertTrue(worker.reconcileFailedCreationBeforeDelete());
    }
    @Test public void unmappedVmBeforeFirstNodeMappingIsPreserved() {
        uninstalledNodes(); Mockito.when(maps.listByClusterId(3L)).thenReturn(Collections.emptyList());
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(Collections.emptyList()));
    }
    @Test public void endpointOrProviderOwnershipCannotUseNodeFailureShortcut() {
        java.util.List<KubernetesClusterVmMapVO> nodes = uninstalledNodes();
        Mockito.when(cluster.getEndpoint()).thenReturn("https://192.0.2.1:6443/");
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(nodes));
        Mockito.when(cluster.getEndpoint()).thenReturn(null); Mockito.doReturn(true).when(worker).ownershipCleanupEnabled();
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(nodes));
    }
    @Test public void duplicateOrExternalNodeMappingIsPreserved() {
        java.util.List<KubernetesClusterVmMapVO> nodes = uninstalledNodes();
        Mockito.when(nodes.get(1).getVmId()).thenReturn(11L);
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(nodes));
        Mockito.when(nodes.get(1).getVmId()).thenReturn(12L); Mockito.when(nodes.get(1).isExternalNode()).thenReturn(true);
        assertFalse(worker.reconcileUninstalledNodeProvisioningFailure(nodes));
    }
    private void nodeFailureReceipt(String uuid) {
        Mockito.when(details.findDetail(3L, "lifecycle.provisioning.phase"))
                .thenReturn(new KubernetesClusterDetailsVO(3L, "lifecycle.provisioning.phase", "NodeProvisioningFailed", false));
        Mockito.when(details.findDetail(3L, "lifecycle.creation.failed.job"))
                .thenReturn(uuid == null ? null : new KubernetesClusterDetailsVO(3L, "lifecycle.creation.failed.job", uuid, false));
    }
    @Test public void matchingReceiptAndActualFailedJobSkipOnlyUnreachableKubernetesCleanup() {
        uninstalledNodes(); nodeFailureReceipt("failed-create-job");
        assertTrue(worker.isUnprovisionedFailure()); worker.prepareNodeRemoval();
        Mockito.verify(worker, Mockito.never()).requireCleanupNetworkAccess();
        Mockito.verify(worker, Mockito.never()).prepareCsiCleanupBeforeNodeRemoval();
        Mockito.verify(worker, Mockito.never()).prepareServiceCleanupBeforeNodeRemoval();
    }
    @Test public void missingOrMismatchedNodeFailureReceiptIsPreserved() {
        uninstalledNodes(); nodeFailureReceipt(null); assertFalse(worker.isUnprovisionedFailure());
        nodeFailureReceipt("unrelated-job"); assertFalse(worker.isUnprovisionedFailure());
    }
    @Test public void newerSuccessOrConcurrentCreationInvalidatesOldFailureReceipt() {
        uninstalledNodes(); nodeFailureReceipt("failed-create-job");
        AsyncJobVO other = Mockito.mock(AsyncJobVO.class); Mockito.when(other.getId()).thenReturn(6L);
        Mockito.when(other.getStatus()).thenReturn(AsyncJob.Status.SUCCEEDED);
        Mockito.when(worker.asyncJobDao.searchIncludingRemoved(Mockito.any(), Mockito.isNull(), Mockito.isNull(), Mockito.eq(false))).thenReturn(Arrays.asList(failed, other));
        assertFalse(worker.isUnprovisionedFailure());
        Mockito.when(other.getId()).thenReturn(4L); Mockito.when(other.getStatus()).thenReturn(AsyncJob.Status.IN_PROGRESS);
        assertFalse(worker.isUnprovisionedFailure());
    }
    @Test public void scannerAlertAndRemovalRetryRetainVerifiedNodeFailure() {
        uninstalledNodes(); nodeFailureReceipt("failed-create-job");
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Alert); assertTrue(worker.isUnprovisionedFailure());
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Destroying); assertTrue(worker.isUnprovisionedFailure());
        Mockito.when(cluster.getState()).thenReturn(KubernetesCluster.State.Running); assertFalse(worker.isUnprovisionedFailure());
    }
    @Test public void removedNativeNodeOnRetryDoesNotRequireLiveNetworkMembership() {
        uninstalledNodes(); nodeFailureReceipt("failed-create-job");
        Mockito.when(worker.userVmDao.findById(11L).isRemoved()).thenReturn(true);
        VMInstanceVO remaining = worker.userVmDao.findById(12L);
        Mockito.when(worker.vmInstanceDao.listNonRemovedVmsByTypeAndNetwork(Mockito.eq(7L), Mockito.any()))
                .thenReturn(Collections.singletonList(remaining));
        assertTrue(worker.isUnprovisionedFailure());
    }

    @Test public void ownedNativeReceiptsValidateBeforeStopAndCleanupWithoutKubernetesApi() throws Exception {
        uninstalledNodes(); nodeFailureReceipt("failed-create-job");
        Mockito.when(details.listDetailsKeyPairs(3L)).thenReturn(Collections.singletonMap("cleanup.native.FirewallRule.uuid", "verified-by-parser"));
        Mockito.doReturn(Mockito.mock(com.cloud.network.dao.NetworkVO.class)).when(worker).requireCleanupNetworkAccess();
        Mockito.doReturn(Collections.emptyList()).when(worker).recordOwnedNetworkResources(true);
        Mockito.doNothing().when(worker).stopNodesForOfflineOwnedCleanup();
        Mockito.doNothing().when(worker).cleanupNativeAclResources();
        Mockito.doNothing().when(worker).cleanupOwnedNetworkResources(true);
        worker.prepareNodeRemoval();
        org.mockito.InOrder order = Mockito.inOrder(worker);
        order.verify(worker).recordOwnedNetworkResources(true);
        order.verify(worker).stopNodesForOfflineOwnedCleanup();
        order.verify(worker).cleanupNativeAclResources(); order.verify(worker).cleanupOwnedNetworkResources(true);
        Mockito.verify(worker, Mockito.never()).prepareServiceCleanupBeforeNodeRemoval();
        Mockito.verify(worker, Mockito.never()).prepareCsiCleanupBeforeNodeRemoval();
    }
    @Test public void invalidOwnedReceiptPreservesNodesAndDoesNotMarkRemovalPrepared() {
        uninstalledNodes(); nodeFailureReceipt("failed-create-job");
        Mockito.when(details.listDetailsKeyPairs(3L)).thenReturn(Collections.singletonMap("cleanup.native.FirewallRule.uuid", "bad-receipt"));
        Mockito.doReturn(Mockito.mock(com.cloud.network.dao.NetworkVO.class)).when(worker).requireCleanupNetworkAccess();
        Mockito.doThrow(new CloudRuntimeException("identity changed")).when(worker).recordOwnedNetworkResources(true);
        try { worker.prepareNodeRemoval(); fail("invalid receipt must block cleanup"); }
        catch (CloudRuntimeException expected) {
            Mockito.verify(worker, Mockito.never()).stopNodesForOfflineOwnedCleanup();
            Mockito.verify(details, Mockito.never()).addDetail(3L, "cleanup.nodes.prepared", "v1", false);
        }
    }

    private void expiredCreation(String receipt) {
        uninstalledNodes();
        Mockito.when(details.findDetail(3L, "lifecycle.provisioning.phase"))
                .thenReturn(new com.cloud.kubernetes.cluster.KubernetesClusterDetailsVO(3L, "lifecycle.provisioning.phase", "NodeProvisioningFailed", false));
        Mockito.when(details.findDetail(3L, "lifecycle.creation.failed.job"))
                .thenReturn(new com.cloud.kubernetes.cluster.KubernetesClusterDetailsVO(3L, "lifecycle.creation.failed.job", receipt, false));
        Mockito.when(worker.asyncJobDao.searchIncludingRemoved(Mockito.any(), Mockito.isNull(), Mockito.isNull(), Mockito.eq(false)))
                .thenReturn(Collections.emptyList());
        for (long id : new long[]{11L, 12L}) {
            Mockito.when(worker.userVmDao.findById(id).getState()).thenReturn(com.cloud.vm.VirtualMachine.State.Stopped);
        }
    }

    @Test public void expiredJobRequiresDurableFailureAndStoppedOwnedNodes() {
        expiredCreation("36b79860-63c7-451c-b91f-5c2254d4ce48");
        assertTrue(worker.isUnprovisionedFailure());
        Mockito.when(worker.userVmDao.findById(11L).getState()).thenReturn(com.cloud.vm.VirtualMachine.State.Running);
        assertFalse(worker.isUnprovisionedFailure());
    }

    @Test public void expiredJobCannotOverrideInvalidReceiptOrBootstrap() {
        expiredCreation("invalid");
        assertFalse(worker.isUnprovisionedFailure());
        expiredCreation("36b79860-63c7-451c-b91f-5c2254d4ce48");
        Mockito.when(cluster.getEndpoint()).thenReturn("https://api.example");
        assertFalse(worker.isUnprovisionedFailure());
    }
}
