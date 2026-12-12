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

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.gpu.GpuCardVO;
import com.cloud.gpu.VgpuProfileVO;
import com.cloud.gpu.dao.GpuCardDao;
import com.cloud.gpu.dao.VgpuProfileDao;
import com.cloud.offering.ServiceOffering;
import com.cloud.template.VirtualMachineTemplate;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class KubernetesNvidiaAddonTest {
    @Test
    public void defaultsOnlyForQualifiedWorkerAndAllowsExternalOwnership() {
        assertEquals("auto", KubernetesNvidiaAddon.resolveMode(null, true));
        assertEquals("off", KubernetesNvidiaAddon.resolveMode(null, false));
        assertEquals("external", KubernetesNvidiaAddon.resolveMode("external", true));
        assertEquals("off", KubernetesNvidiaAddon.resolveMode("off", true));
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNvidiaAddon.resolveMode("auto", false));
        assertThrows(InvalidParameterValueException.class, () -> KubernetesNvidiaAddon.resolveMode("unknown", true));
    }

    @Test
    public void imageChecksumRequiresAnEligibleCksTemplate() {
        VirtualMachineTemplate template = mock(VirtualMachineTemplate.class);
        when(template.getChecksum()).thenReturn("{SHA-256}89003CB16C535EF242F4543B736160E867589A81C90E4222DB6AFA3B2A70862A");
        assertFalse(KubernetesNvidiaAddon.supportsTemplate(template));
        when(template.isForCks()).thenReturn(true);
        assertTrue(KubernetesNvidiaAddon.supportsTemplate(template));
        when(template.getChecksum()).thenReturn("unknown");
        assertFalse(KubernetesNvidiaAddon.supportsTemplate(template));
    }

    @Test
    public void requiresNvidiaPhysicalPassthroughOffering() {
        ServiceOffering offering = mock(ServiceOffering.class);
        VgpuProfileDao profiles = mock(VgpuProfileDao.class);
        GpuCardDao cards = mock(GpuCardDao.class);
        VgpuProfileVO profile = mock(VgpuProfileVO.class);
        GpuCardVO card = mock(GpuCardVO.class);
        when(offering.getGpuCount()).thenReturn(2);
        when(offering.getVgpuProfileId()).thenReturn(1L);
        when(profiles.findById(1L)).thenReturn(profile);
        when(profile.getCardId()).thenReturn(2L);
        when(profile.getName()).thenReturn("passthrough");
        when(cards.findById(2L)).thenReturn(card);
        when(card.getVendorId()).thenReturn("0x10DE");
        assertEquals(2, KubernetesNvidiaAddon.passthroughGpuCount(offering, profiles, cards));
        when(card.getVendorId()).thenReturn("1002");
        assertEquals(0, KubernetesNvidiaAddon.passthroughGpuCount(offering, profiles, cards));
        when(card.getVendorId()).thenReturn("10de");
        when(profile.getName()).thenReturn("GRID A100-10C");
        assertEquals(0, KubernetesNvidiaAddon.passthroughGpuCount(offering, profiles, cards));
    }
}
