//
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
//

package com.cloud.hypervisor.kvm.resource.wrapper;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.CheckVolumeAnswer;
import com.cloud.agent.api.CheckVolumeCommand;
import com.cloud.agent.api.GetVolumesOnStorageAnswer;
import com.cloud.agent.api.GetVolumesOnStorageCommand;
import com.cloud.hypervisor.kvm.resource.LibvirtComputingResource;
import com.cloud.resource.CommandWrapper;
import com.cloud.resource.ResourceWrapper;
import com.cloud.storage.Storage.StoragePoolType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.cloudstack.storage.volume.VolumeOnStorageTO;
import org.apache.commons.lang3.StringUtils;

@ResourceWrapper(handles = CheckVolumeCommand.class)
public final class LibvirtCheckVolumeCommandWrapper extends CommandWrapper<CheckVolumeCommand, Answer, LibvirtComputingResource> {
    @Override
    public Answer execute(CheckVolumeCommand command, LibvirtComputingResource resource) {
        StoragePoolType poolType = command.getStorageFilerTO().getType();
        if (StringUtils.isBlank(command.getSrcFile())
                || !LibvirtGetVolumesOnStorageCommandWrapper.STORAGE_POOL_TYPES_SUPPORTED_BY_QEMU_IMG.contains(poolType)) {
            return new Answer(command, false, "A QCOW2, RAW or Ceph RBD image in the selected pool is required");
        }

        Answer answer = new LibvirtGetVolumesOnStorageCommandWrapper().execute(
                new GetVolumesOnStorageCommand(command.getStorageFilerTO(), command.getSrcFile(), null), resource);
        if (!(answer instanceof GetVolumesOnStorageAnswer) || !answer.getResult()) {
            return new Answer(command, false, answer.getDetails());
        }

        GetVolumesOnStorageAnswer inspection = (GetVolumesOnStorageAnswer) answer;
        if (inspection.getVolumes().size() != 1) {
            return new Answer(command, false, "Source image not found in the selected pool");
        }
        VolumeOnStorageTO volume = inspection.getVolumes().get(0);
        if (StoragePoolType.RBD.equals(poolType)
                && StringUtils.isBlank(volume.getDetails().get(VolumeOnStorageTO.Detail.RBD_SOURCE_KEY))) {
            return new Answer(command, false, "Unable to verify the Ceph RBD source identity");
        }
        if (command.isSharedReferenceProbe() && StoragePoolType.SharedMountPoint.equals(poolType)) {
            try {
                Path file = Path.of(volume.getFullPath()).toRealPath();
                String uuid = gfs2FilesystemUuid(file);
                Object inode = Files.getAttribute(file, "unix:ino");
                volume.addDetail(VolumeOnStorageTO.Detail.SHARED_REFERENCE_KEY, "gfs2:" + uuid + ":" + inode);
            } catch (IOException | IllegalArgumentException error) {
                return new Answer(command, false, "Could not identify the GFS2 shared backing file");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return new Answer(command, false, "GFS2 shared backing file inspection was interrupted");
            }
        }
        return new CheckVolumeAnswer(command, volume.getPath(), volume.getVirtualSize(), volume.getDetails());
    }

    private String gfs2FilesystemUuid(Path file) throws IOException, InterruptedException {
        Process find = new ProcessBuilder("findmnt", "--noheadings", "--output", "FSTYPE,UUID",
                "--target", file.toString()).redirectErrorStream(true).start();
        try {
            if (!find.waitFor(5, TimeUnit.SECONDS) || find.exitValue() != 0) {
                throw new IOException("Unable to inspect the mounted filesystem");
            }
            String[] values = new String(find.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip().split("\\s+");
            if (values.length != 2 || !"gfs2".equals(values[0])) {
                throw new IOException("The backing image is outside a GFS2 filesystem");
            }
            return UUID.fromString(values[1]).toString();
        } finally {
            find.destroyForcibly();
        }
    }
}
