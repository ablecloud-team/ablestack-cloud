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
import org.apache.cloudstack.utils.security.DigestHelper;

import java.util.Locale;
import java.util.Set;

public final class KubernetesNvidiaAddon {
    public static final String MODE = "nvidia.addon.mode";
    public static final String STATUS = "nvidia.addon.status";
    public static final String REASON = "nvidia.addon.reason";
    public static final String AUTO = "auto";
    public static final String EXTERNAL = "external";
    public static final String OFF = "off";

    // The verified v0.1.0 Air Gap NVIDIA QCOW2 builds. A new digest requires
    // qualification of the guest runtime and embedded plugin image together.
    private static final Set<String> AIR_GAP_IMAGE_CHECKSUMS = Set.of(
            "89003cb16c535ef242f4543b736160e867589a81c90e4222db6afa3b2a70862a",
            "99b54ecf6a1023a2d539d1b9c3a5fb6fac24dcf0cff6e416cebddea602b61cd6");

    private KubernetesNvidiaAddon() {
    }

    public static boolean supportsTemplate(VirtualMachineTemplate template) {
        if (template == null || !template.isForCks() || template.getChecksum() == null) {
            return false;
        }
        String checksum = DigestHelper.getHashValueFromChecksumValue(template.getChecksum()).toLowerCase(Locale.ROOT);
        return AIR_GAP_IMAGE_CHECKSUMS.contains(checksum);
    }

    public static boolean isNvidia(GpuCardVO card) {
        if (card == null || card.getVendorId() == null) {
            return false;
        }
        return "10de".equalsIgnoreCase(card.getVendorId().replaceFirst("(?i)^0x", ""));
    }

    public static int passthroughGpuCount(ServiceOffering offering, VgpuProfileDao profiles, GpuCardDao cards) {
        if (offering == null || offering.getGpuCount() == null || offering.getGpuCount() <= 0 || offering.getVgpuProfileId() == null) {
            return 0;
        }
        VgpuProfileVO profile = profiles.findById(offering.getVgpuProfileId());
        if (profile == null || profile.getCardId() == null || !"passthrough".equalsIgnoreCase(profile.getName())) {
            return 0;
        }
        return isNvidia(cards.findById(profile.getCardId())) ? offering.getGpuCount() : 0;
    }

    public static String resolveMode(String requested, boolean supportedWorker) {
        if (requested == null) {
            return supportedWorker ? AUTO : OFF;
        }
        if (OFF.equals(requested) || EXTERNAL.equals(requested)) {
            return requested;
        }
        if (AUTO.equals(requested) && supportedWorker) {
            return AUTO;
        }
        if (AUTO.equals(requested)) {
            throw new InvalidParameterValueException("NVIDIA add-on auto mode requires a qualified Air Gap NVIDIA worker template and an NVIDIA PCI passthrough offering");
        }
        throw new InvalidParameterValueException("nvidiaaddonmode must be auto, external or off");
    }
}
