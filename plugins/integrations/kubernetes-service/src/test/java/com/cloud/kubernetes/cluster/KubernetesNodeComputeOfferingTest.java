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
package com.cloud.kubernetes.cluster;

import java.util.Map;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterDetailsDao;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.vm.UserVmManager;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class KubernetesNodeComputeOfferingTest {
    @Test
    public void parsesIndependentRoleComputeValues() {
        Map<String, Map<?, ?>> parsed = KubernetesNodeComputeOffering.parse(Map.of(
                0, Map.of("node", "control", "cpunumber", "3", "cpuspeed", "1500", "memory", "4096"),
                1, Map.of("node", "worker", "cpunumber", "5", "cpuspeed", "1800", "memory", "6144")));
        assertEquals("3", parsed.get("CONTROL").get("cpunumber"));
        assertEquals("5", parsed.get("WORKER").get("cpunumber"));
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNodeComputeOffering.parse(Map.of(
                0, Map.of("node", "worker"), 1, Map.of("node", "WORKER"))));
        assertThrows(InvalidParameterValueException.class,
                () -> KubernetesNodeComputeOffering.parse(Map.of(0, Map.of("node", "default"))));
    }

    @Test
    public void validatesCustomParametersAndPersistsRoleAndOfferingIdentity() {
        ServiceOfferingVO base = mock(ServiceOfferingVO.class);
        when(base.isDynamic()).thenReturn(true);
        when(base.getCpu()).thenReturn(null);
        when(base.getRamSize()).thenReturn(null);
        when(base.getId()).thenReturn(51L);
        when(base.getSpeed()).thenReturn(2000);
        UserVmManager vmManager = mock(UserVmManager.class);
        ServiceOfferingDao offerings = mock(ServiceOfferingDao.class);
        ServiceOfferingVO concrete = mock(ServiceOfferingVO.class);
        when(concrete.getCpu()).thenReturn(5);
        when(concrete.getSpeed()).thenReturn(2000);
        when(concrete.getId()).thenReturn(51L);
        Map<String, String> expected = Map.of("cpuNumber", "5", "memory", "6144");
        when(offerings.getComputeOffering(base, expected)).thenReturn(concrete);
        KubernetesNodeComputeOffering configured = KubernetesNodeComputeOffering.resolve("WORKER", base,
                Map.of("cpunumber", "5", "cpuspeed", "2000", "memory", "6144"), vmManager, offerings);
        verify(vmManager).validateCustomParameters(base, expected);
        assertSame(concrete, configured.getOffering());

        KubernetesClusterDetailsDao details = mock(KubernetesClusterDetailsDao.class);
        configured.persist(details, 10L, "WORKER");
        verify(details).addDetail(eq(10L), eq("node.compute.worker.51"), anyString(), eq(false));
        when(details.findDetail(10L, "node.compute.worker.51")).thenReturn(
                new KubernetesClusterDetailsVO(10L, "node.compute.worker.51", "{\"cpuNumber\":\"5\",\"memory\":\"6144\"}", false));
        assertSame(concrete, KubernetesNodeComputeOffering.fromCluster(offerings, details, 10L, "WORKER", base));
        assertThrows(InvalidParameterValueException.class,
                () -> KubernetesNodeComputeOffering.fromCluster(offerings, details, 10L, "CONTROL", base));
    }

    @Test
    public void rejectsMissingValuesFixedOverridesAndInvalidRanges() {
        ServiceOfferingVO fixed = mock(ServiceOfferingVO.class);
        assertSame(fixed, KubernetesNodeComputeOffering.resolve("WORKER", fixed, null, null, null).getOffering());
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNodeComputeOffering.resolve(
                "WORKER", fixed, Map.of("cpunumber", "3"), null, null));

        ServiceOfferingVO base = mock(ServiceOfferingVO.class);
        when(base.isDynamic()).thenReturn(true);
        when(base.getCpu()).thenReturn(null);
        when(base.getRamSize()).thenReturn(null);
        when(base.getSpeed()).thenReturn(2000);
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNodeComputeOffering.resolve(
                "WORKER", base, Map.of("cpunumber", "3", "cpuspeed", "2100", "memory", "4096"), null, null));
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNodeComputeOffering.resolve(
                "WORKER", base, Map.of("cpunumber", "3"), null, null));
        UserVmManager vmManager = mock(UserVmManager.class);
        doThrow(new InvalidParameterValueException("memory out of range")).when(vmManager)
                .validateCustomParameters(base, Map.of("cpuNumber", "3", "memory", "999999"));
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNodeComputeOffering.resolve(
                "WORKER", base, Map.of("cpunumber", "3", "memory", "999999"), vmManager, mock(ServiceOfferingDao.class)));
    }
}
