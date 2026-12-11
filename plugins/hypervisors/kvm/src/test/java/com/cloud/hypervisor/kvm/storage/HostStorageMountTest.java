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
package com.cloud.hypervisor.kvm.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.Test;

public class HostStorageMountTest {
    @Test
    public void exactMountIsRequired() {
        List<String> mounts = List.of("31 19 8:1 / / rw - xfs /dev/root rw",
                "72 31 0:45 / /mnt/iso rw - nfs4 10.10.31.10:/nfs/tools rw");
        assertTrue(HostStorageMount.find(mounts, Path.of("/mnt/iso")).orElseThrow().isNfs());
        assertFalse(HostStorageMount.find(mounts, Path.of("/mnt/iso/missing")).isPresent());
    }

    @Test
    public void reportsReadOnlyMountAndUnescapesMountPath() {
        List<String> mounts = List.of("72 31 253:5 / /mnt/glue\\040gfs ro - gfs2 /dev/dm-5 rw");
        HostStorageMount.Entry mount = HostStorageMount.find(mounts, Path.of("/mnt/glue gfs")).orElseThrow();
        assertEquals("gfs2", mount.type);
        assertEquals("/dev/dm-5", mount.source);
        assertFalse(mount.writable);
    }

    @Test
    public void sameSourceOnNewMountHasDifferentIdentity() {
        String fields = " 31 253:5 / /mnt/glue-gfs rw - gfs2 /dev/dm-5 rw";
        Path target = Path.of("/mnt/glue-gfs");
        assertFalse(HostStorageMount.find(List.of("72" + fields), target)
                .equals(HostStorageMount.find(List.of("73" + fields), target)));
    }

    @Test
    public void nfsSourceKeepsExportAndBracketsIpv6() {
        assertEquals("[fd00::1]:/nfs/tools", SecondaryNfsMount.nfsSource("fd00::1", "/nfs//tools/"));
    }
}
