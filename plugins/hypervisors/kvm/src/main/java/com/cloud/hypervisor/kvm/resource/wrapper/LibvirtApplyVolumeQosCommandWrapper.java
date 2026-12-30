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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.libvirt.Domain;
import org.libvirt.DomainInfo;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.storage.ApplyVolumeQosCommand;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.hypervisor.kvm.resource.LibvirtDomainXMLParser;
import com.cloud.hypervisor.kvm.storage.KVMStoragePool;
import com.cloud.resource.CommandWrapper;
import com.cloud.resource.ResourceWrapper;
import com.cloud.storage.Storage.StoragePoolType;

@ResourceWrapper(handles = ApplyVolumeQosCommand.class)
public final class LibvirtApplyVolumeQosCommandWrapper extends CommandWrapper<ApplyVolumeQosCommand, Answer, LibvirtComputingResource> {
    @Override
    public Answer execute(ApplyVolumeQosCommand cmd, LibvirtComputingResource resource) {
        Domain domain = null;
        try {
            var pool = resource.getStoragePoolMgr().getStoragePoolByUuid(cmd.poolUuid);
            domain = resource.getLibvirtUtilitiesHelper().getConnectionByVmName(cmd.vmName).domainLookupByName(cmd.vmName);
            apply(cmd, pool, domain);
            return new Answer(cmd, true, "LIVE");
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new Answer(cmd, false, "VOLUME_QOS_UNVERIFIED");
        } finally {
            if (domain != null) {
                try {
                    domain.free();
                } catch (org.libvirt.LibvirtException ignored) {
                    // Already disconnected.
                }
            }
        }
    }

    static void apply(ApplyVolumeQosCommand cmd, KVMStoragePool pool, Domain domain) throws Exception {
        if (!cmd.poolUuid.equals(pool.getUuid()) || !cmd.path.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,254}")
                || !cmd.vmName.equals(domain.getName()) || domain.getInfo().state != DomainInfo.DomainState.VIR_DOMAIN_RUNNING) {
            throw new IOException("Binding changed");
        }
        Path source = pool.getType() == StoragePoolType.RBD ? Path.of("/dev/rbd", pool.getSourceDir(), cmd.path)
                : Path.of(pool.getLocalPath(), cmd.path);
        var parser = new LibvirtDomainXMLParser();
        if (!parser.parseDomainXML(domain.getXMLDesc(0))) {
            throw new IOException("Invalid domain XML");
        }
        String label = null;
        for (var disk : parser.getDisks()) {
            String name = disk.getDiskPath();
            if (name != null && name.startsWith("/") && Files.isSameFile(source, Path.of(name))) {
                if (label != null) {
                    throw new IOException("Ambiguous disk");
                }
                label = disk.getDiskLabel();
            }
        }
        if (label == null || !label.matches("[a-z]+")) {
            throw new IOException("Missing disk");
        }
        var job = domain.getBlockJobInfo(label, 0);
        if (job != null && (job.type != 0 || job.end != 0 || job.cur != 0)) {
            throw new IOException("Busy disk");
        }
        var query = List.of("virsh", "-c", "qemu:///system", "blkdeviotune", domain.getUUIDString(), label, "--live");
        var set = new ArrayList<>(query);
        var rates = Map.of("read_bytes_sec", cmd.readBytes, "write_bytes_sec", cmd.writeBytes,
                "read_iops_sec", cmd.readIops, "write_iops_sec", cmd.writeIops);
        rates.forEach((key, value) -> {
            set.add("--" + key.replace('_', '-'));
            set.add(Long.toString(value));
        });
        run(set);
        String current = run(query);
        for (var rate : rates.entrySet()) {
            if (!Pattern.compile("(?m)^\\s*" + rate.getKey() + "\\s*:\\s*" + rate.getValue() + "\\s*$").matcher(current).find()) {
                throw new IOException("Unverified rate");
            }
        }
    }

    private static String run(List<String> args) throws Exception {
        Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Failed to apply or read disk throttle");
            }
            return new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
