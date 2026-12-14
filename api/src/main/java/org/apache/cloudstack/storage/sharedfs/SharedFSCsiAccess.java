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
package org.apache.cloudstack.storage.sharedfs;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.cloudstack.acl.apikeypair.ApiKeyPair;

/** Object-level authorization for SharedFS operations made by a CKS runtime credential. */
public interface SharedFSCsiAccess {
    String RESERVED_PREFIX = "cks-pvc-";
    Pattern CKS_KEY = Pattern.compile("^mold-cks-([a-f0-9-]{36})-csi-v1$");
    Set<String> COMMANDS = Set.of(
            "listSharedFileSystems", "createSharedFileSystem", "destroySharedFileSystem", "getSharedFileSystemDeletionImpact",
            "listStorageServiceInstances", "listStorageServiceProtocols", "enableStorageServiceProtocol",
            "preflightStorageServiceConfiguration", "detachStorageServiceBackingVolume",
            "listStorageNfsExports", "createStorageNfsExport", "deleteStorageNfsExport",
            "listStorageNfsAcls", "createStorageNfsAcl", "deleteStorageNfsAcl",
            "listStorageSmbShares", "createStorageSmbShare", "deleteStorageSmbShare", "updateStorageSmbShare",
            "listStorageIscsiTargets", "createStorageIscsiTarget", "deleteStorageIscsiTarget",
            "listStorageIscsiAcls", "createStorageIscsiAcl", "deleteStorageIscsiAcl",
            "prepareStorageServiceNvmeOfVm", "listStorageNvmeOfSubsystems", "createStorageNvmeOfSubsystem",
            "deleteStorageNvmeOfSubsystem", "listStorageNvmeOfNamespaces", "createStorageNvmeOfNamespace",
            "deleteStorageNvmeOfNamespace", "listStorageNvmeOfHostAcls", "createStorageNvmeOfHostAcl", "deleteStorageNvmeOfHostAcl");

    boolean authorized(ApiKeyPair key, String command, Map<String, Object[]> parameters);

    static String value(Map<String, Object[]> parameters, String name) {
        Object[] values = parameters.get(name);
        return values == null || values.length != 1 || values[0] == null ? "" : values[0].toString();
    }

    static boolean claimsReservedName(String command, Map<String, Object[]> parameters) {
        return ("createSharedFileSystem".equals(command) || "updateSharedFileSystem".equals(command)
                || "createVolume".equals(command) || "updateVolume".equals(command))
                && value(parameters, "name").toLowerCase(java.util.Locale.ROOT).startsWith(RESERVED_PREFIX);
    }
}
