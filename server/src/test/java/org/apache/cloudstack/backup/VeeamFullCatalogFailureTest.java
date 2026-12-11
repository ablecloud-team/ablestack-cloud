// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.
package org.apache.cloudstack.backup;

import java.util.List;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VeeamFullCatalogFailureTest {
    private ThirdPartyBackupManifest incremental(String provider) {
        ThirdPartyBackupManifest manifest = new ThirdPartyBackupManifest();
        manifest.setProvider(provider);
        manifest.setBackupUuid("child");
        manifest.setBackupType("INCREMENTAL");
        ThirdPartyBackupManifest.Artifact full = new ThirdPartyBackupManifest.Artifact();
        full.backupUuid = "full";
        full.path = "full-volume";
        ThirdPartyBackupManifest.Artifact child = new ThirdPartyBackupManifest.Artifact();
        child.backupUuid = "child";
        child.path = "child-volume";
        ThirdPartyBackupManifest.Volume volume = new ThirdPartyBackupManifest.Volume();
        volume.chain = List.of(full, child);
        manifest.setVolumes(List.of(volume));
        return manifest;
    }

    @Test
    public void confirmedMissingVeeamFullIdentifiesDependentIncremental() {
        assertTrue(ThirdPartyBackupVolumeServiceImpl.veeamFullMissing(
                incremental("ablestack-veeam"), Set.of("full-volume")));
    }

    @Test
    public void missingChildOrOtherProviderDoesNotImplyVeeamFullAbsence() {
        assertFalse(ThirdPartyBackupVolumeServiceImpl.veeamFullMissing(
                incremental("ablestack-veeam"), Set.of("child-volume")));
        assertFalse(ThirdPartyBackupVolumeServiceImpl.veeamFullMissing(
                incremental("ablestack-netbackup"), Set.of("full-volume")));
    }

    @Test
    public void fullBackupItselfIsNotAChild() {
        ThirdPartyBackupManifest full = incremental("ablestack-veeam");
        full.setBackupType("FULL");
        assertFalse(ThirdPartyBackupVolumeServiceImpl.veeamFullMissing(full, Set.of("full-volume")));
    }
}
