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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.inject.Inject;

import com.cloud.kubernetes.cluster.dao.KubernetesClusterDao;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterDetailsDao;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterVmMapDao;
import com.cloud.network.dao.NetworkDao;
import com.cloud.vm.UserVmVO;
import com.cloud.vm.dao.NicDao;
import com.cloud.vm.dao.UserVmDao;
import org.apache.cloudstack.acl.apikeypair.ApiKeyPair;
import org.apache.cloudstack.context.CallContext;
import org.apache.cloudstack.framework.config.ConfigKey;
import org.apache.cloudstack.storage.dataservice.StorageAccessRuleVO;
import org.apache.cloudstack.storage.dataservice.StorageBlockTargetVO;
import org.apache.cloudstack.storage.dataservice.StorageFileShareVO;
import org.apache.cloudstack.storage.dataservice.StorageServiceInstanceVO;
import org.apache.cloudstack.storage.dataservice.dao.StorageAccessRuleDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageBlockTargetDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageFileShareDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageServiceInstanceDao;
import org.apache.cloudstack.storage.sharedfs.SharedFSCsiAccess;
import org.apache.cloudstack.storage.sharedfs.SharedFSVO;
import org.apache.cloudstack.storage.sharedfs.dao.SharedFSDao;

public class KubernetesSharedFSCsiAccess implements SharedFSCsiAccess {
    static final ConfigKey<String> ApprovedSharedFSSources = new ConfigKey<>("Advanced", String.class,
            "kubernetes.csi.sharedfs.approved.sources", "",
            "Approved existing SharedFS sources. Entries use cluster UUID/SharedFS UUID for new DATA, or cluster UUID/SharedFS UUID/DATA UUID for protocol-only activation.", true);
    @Inject private com.cloud.dc.dao.DataCenterDao zones;

    private static final Pattern DATA_NAME = Pattern.compile("^cks-pvc-data-([a-f0-9]{32})-[a-f0-9]{32}$");
    private static final Pattern NAME = Pattern.compile("^cks-pvc-([a-f0-9]{32})-([a-f0-9]{32})-(nfs|smb|iscsi|nvmeof)$");

    @Inject private KubernetesClusterDao clusters;
    @Inject private KubernetesClusterDetailsDao clusterDetails;
    @Inject private KubernetesClusterVmMapDao clusterNodes;
    @Inject private NetworkDao networks;
    @Inject private SharedFSDao sharedFS;
    @Inject private StorageServiceInstanceDao instances;
    @Inject private StorageFileShareDao shares;
    @Inject private StorageBlockTargetDao targets;
    @Inject private StorageAccessRuleDao rules;
    @Inject private UserVmDao vms;
    @Inject private NicDao nics;

    public void register() {
        com.cloud.api.ApiServer.registerSharedFSCsiAccess(this);
    }

    public void unregister() {
        com.cloud.api.ApiServer.unregisterSharedFSCsiAccess(this);
    }

    @Override
    public boolean authorized(ApiKeyPair key, String command, Map<String, Object[]> args) {
        Matcher keyName = CKS_KEY.matcher(key.getName());
        if (!keyName.matches()) {
            return false;
        }
        KubernetesClusterVO cluster = clusters.findByUuid(keyName.group(1));
        if (cluster == null || !cluster.isCsiEnabled() || cluster.getAccountId() != key.getAccountId()) {
            return false;
        }
        KubernetesClusterDetailsVO credential = clusterDetails.findDetail(cluster.getId(), KubernetesRuntimeKeyProfile.KEY_DETAIL);
        if (credential == null || !Long.toString(key.getId()).equals(credential.getValue())) {
            return false;
        }
        String project = arg(args, "projectid");
        if (!arg(args, "account").isEmpty() || !arg(args, "domainid").isEmpty()
                || (!project.isEmpty() && (CallContext.current().getProject() == null
                || CallContext.current().getProject().getProjectAccountId() != cluster.getAccountId()))) {
            return false;
        }

        String name = arg(args, "name");
        String id = arg(args, "id");
        if ("createVolume".equals(command)) {
            Matcher data = DATA_NAME.matcher(name);
            var zone = zones.findById(cluster.getZoneId());
            return data.matches() && data.group(1).equals(cluster.getUuid().replace("-", ""))
                    && zone != null && zone.getUuid().equals(arg(args, "zoneid"))
                    && arg(args,"snapshotid").isEmpty() && arg(args,"virtualmachineid").isEmpty();
        }
        if ("createSharedFileSystem".equals(command)) {
            if (cluster.getNetworkId() == null || !ownedName(cluster, name) || !arg(args, "volumeid").isEmpty()
                    || !arg(args, "initialfilebacking").equals("false")) {
                return false;
            }
            var network = networks.findById(cluster.getNetworkId());
            return network != null && network.getUuid().equals(arg(args, "networkid"))
                    && network.getDataCenterId() == cluster.getZoneId() && zones.findById(cluster.getZoneId()).getUuid().equals(arg(args,"zoneid"))
                    && requestId(name).equals(arg(args, "requestid"));
        }
        if ("listSharedFileSystems".equals(command)) {
            return id.isEmpty() ? scopedName(cluster, name) : allowedSource(cluster, sharedFS.findByUuid(id));
        }
        if ("listStorageServiceInstances".equals(command)) {
            return id.isEmpty() ? scopedName(cluster, name) : allowedSource(cluster, fsForInstance(instances.findByUuid(id)));
        }
        if ("getSharedFileSystemDeletionImpact".equals(command) || "destroySharedFileSystem".equals(command)) {
            SharedFSVO fs = sharedFS.findByUuid(id);
            // The core deletion coordinator validates the plan fingerprint and selected DATA ownership.
            if (!owned(cluster, fs)) return false;
            if ("getSharedFileSystemDeletionImpact".equals(command)) return true;
            var rootData = fs.getVolumeId() == null ? null : volumes.findById(fs.getVolumeId());
            return rootData != null && "DELETE_SELECTED".equals(arg(args,"volumepolicy"))
                    && rootData.getUuid().equals(arg(args,"deletevolumeids"));
        }

        if (!id.isEmpty() && !command.startsWith("list") && !command.startsWith("delete")
                && !"updateStorageSmbShare".equals(command)) {
            return false;
        }
        SharedFSVO fs = referencedFS(args, command);
        if (!allowedSource(cluster, fs)) {
            return false;
        }
        String protocol = command.contains("Nfs") ? "nfs" : command.contains("Smb") ? "smb" :
                command.contains("Iscsi") ? "iscsi" : command.contains("NvmeOf") ? "nvmeof" : "";
        if (!arg(args, "backingpath").isEmpty() || !arg(args, "relativepath").isEmpty()
                || !arg(args, "directorypolicyid").isEmpty() || !arg(args, "listenips").isEmpty()
                || (!"enableStorageServiceProtocol".equals(command) && !arg(args, "listenip").isEmpty())) {
            return false;
        }
        switch (command) {
            case "enableStorageServiceProtocol":
                return java.util.Set.of("nfs", "smb", "iscsi", "nvmeof").contains(arg(args,"protocol").toLowerCase(Locale.ROOT).replace("_", ""))
                        && validListenIP(cluster, fs, args)
                        && arg(args, "endpointid").isEmpty() && arg(args, "port").isEmpty()
                        && (arg(args, "protocolmode").isEmpty() || "V4_ONLY".equals(arg(args, "protocolmode")));
            case "prepareStorageServiceNvmeOfVm":
                return "KERNEL_NVMET".equals(arg(args, "engine")) && "tcp".equals(arg(args, "transport"))
                        && "true".equals(arg(args, "validateonly")) && arg(args, "runtimecapabilityprofileid").isEmpty();
            case "createStorageNfsExport":
                return safeShareName(fs, name, arg(args,"volumeid")) && "true".equals(arg(args,"deferapply"))
                        && "true".equals(arg(args,"rootsquash")) && backing(cluster, fs, protocol, args)
                        && allowedFileImport(cluster, fs, args);
            case "createStorageSmbShare":
                return safeShareName(fs, name, arg(args,"volumeid")) && "false".equals(arg(args, "guestok"))
                        && "LOCAL_USER".equals(arg(args, "aclprincipaltype"))
                        && allowedIPs(cluster, arg(args, "clientcidrs")) && backing(cluster, fs, protocol, args)
                        && arg(args, "aclprincipal").equals("csi-" + arg(args, "volumeid").replace("-", "").substring(0, 24))
                        && allowedFileImport(cluster, fs, args);
            case "updateStorageSmbShare":
                return allowsShare(cluster, fs, shares.findByUuid(id))
                        && allowedIPs(cluster, arg(args, "clientcidrs"))
                        && java.util.Set.of("id", "command", "apikey", "signature", "signatureversion", "expires", "response",
                                "projectid", "clientcidrs", "expectedrevision", "requestid", "impactack").containsAll(args.keySet());
            case "createStorageNfsAcl":
                return "IP_ADDRESS".equals(arg(args, "principaltype")) && "true".equals(arg(args, "rootsquash"))
                        && allowedIPs(cluster, arg(args, "principal")) && arg(args, "principals").isEmpty()
                        && allowsShare(cluster, fs, shares.findByUuid(arg(args, "exportid")));
            case "createStorageIscsiTarget":
                return safeTargetName(cluster, fs, "iqn", arg(args,"targetname")) && backing(cluster, fs, protocol, args);
            case "createStorageNvmeOfSubsystem":
                return safeTargetName(cluster, fs, "nqn", arg(args,"subsystemnqn"))
                        && "false".equals(arg(args,"allowanyhost")) && "tcp".equals(arg(args,"transport"));
            case "createStorageNvmeOfNamespace":
                var subsystem = targets.findByUuid(arg(args, "subsystemid"));
                String data = arg(args, "volumeid");
                return subsystem != null && safeTargetName(cluster, fs, "nqn", subsystem.getTargetName())
                        && (subsystem.getTargetName().endsWith(data)
                            || (subsystem.getTargetName().endsWith(fs.getUuid()) && isRootData(fs, data)))
                        && backing(cluster, fs, protocol, args);
            case "createStorageIscsiAcl":
                var target = targets.findByUuid(arg(args, "targetid"));
                var volume = target == null || target.getVolumeId() == null ? null : volumes.findById(target.getVolumeId());
                return target != null && volume != null && trustedData(cluster, fs, volume.getUuid())
                        && safeTargetName(cluster, fs, "iqn", target.getTargetName())
                        && allowedInitiator(cluster, command, args) && "true".equals(arg(args, "chapenabled"));
            case "createStorageNvmeOfHostAcl":
                var hostSubsystem = targets.findByUuid(arg(args, "subsystemid"));
                return hostSubsystem != null && safeTargetName(cluster, fs, "nqn", hostSubsystem.getTargetName())
                        && allowedInitiator(cluster, command, args) && "false".equals(arg(args, "dhchapenabled"))
                        && arg(args, "dhchapctrlenabled").isEmpty() && arg(args, "dhchapkey").isEmpty()
                        && arg(args, "dhchapctrlkey").isEmpty();
            case "detachStorageServiceBackingVolume":
                return reuseData(cluster, fs, arg(args,"volumeid"));
            default:
                return !command.startsWith("delete") || ownedEndpoint(cluster, fs, command, arg(args,"id"));
        }
    }

    private String arg(Map<String, Object[]> args, String key) {
        return SharedFSCsiAccess.value(args, key);
    }

    private boolean validListenIP(KubernetesClusterVO cluster, SharedFSVO fs, Map<String, Object[]> args) {
        String ip = arg(args, "listenip");
        if (!"SMB".equalsIgnoreCase(arg(args, "protocol"))) {
            return ip.isEmpty();
        }
        return !ip.isEmpty() && fs.getVmId() != null && nics.listByVmId(fs.getVmId()).stream()
                .anyMatch(nic -> Objects.equals(cluster.getNetworkId(), nic.getNetworkId()) && ip.equals(nic.getIPv4Address()));
    }

    private boolean isRootData(SharedFSVO fs, String dataID) {
        var volume = fs.getVolumeId() == null ? null : volumes.findById(fs.getVolumeId());
        return volume != null && volume.getUuid().equals(dataID);
    }

    private boolean safeShareName(SharedFSVO fs, String name, String dataID) {
        return (isRootData(fs, dataID) && "pvc".equals(name))
                || (!dataID.isEmpty() && ("pvc-" + dataID.replace("-", "")).equals(name));
    }

    private boolean allowsShare(KubernetesClusterVO cluster, SharedFSVO fs, StorageFileShareVO share) {
        var volume = share == null || share.getVolumeId() == null ? null : volumes.findById(share.getVolumeId());
        return volume != null && safeShareName(fs, share.getName(), volume.getUuid())
                && trustedData(cluster, fs, volume.getUuid());
    }

    private boolean safeTargetName(KubernetesClusterVO cluster, SharedFSVO fs, String type, String target) {
        String prefix = type + ".2026-01.com.ablecloud:csi.";
        return target.startsWith(prefix) && ((prefix + fs.getUuid()).equals(target) && owned(cluster, fs)
                || trustedData(cluster, fs, target.substring(prefix.length())));
    }

    private boolean backing(KubernetesClusterVO cluster, SharedFSVO fs, String protocol, Map<String, Object[]> args) {
        String id = arg(args, "volumeid");
        if (!trustedData(cluster, fs, id)) return false;
        var data = volumes.findByUuid(id);
        var instance = instances.findByVmId(fs.getVmId());
        if (instance == null) return false;
        for (var p : org.apache.cloudstack.storage.dataservice.StorageServiceInstance.Protocol.values()) {
            String name = p.name().toLowerCase(Locale.ROOT).replace("_", "");
            if (protocol.equals(name)) continue;
            if (shares.findByInstanceIdVolumeIdAndProtocol(instance.getId(), data.getId(), p) != null
                    || targets.listByInstanceIdAndProtocol(instance.getId(), p).stream()
                        .anyMatch(target -> Objects.equals(target.getVolumeId(), data.getId()))) {
                return false;
            }
        }
        return true;
    }

    private boolean allowedFileImport(KubernetesClusterVO cluster, SharedFSVO fs, Map<String, Object[]> args) {
        String data = arg(args, "volumeid");
        String mode = arg(args, "importmode");
        if ("MOUNT_EXISTING".equals(mode)) {
            return !args.containsKey("owneruid") && !args.containsKey("ownergid") && !args.containsKey("mode")
                    && !args.containsKey("createdirectory");
        }
        return "FORMAT_EMPTY".equals(mode) && ((owned(cluster, fs) && isRootData(fs, data)) || reuseData(cluster, fs, data));
    }

    private boolean trustedData(KubernetesClusterVO cluster, SharedFSVO fs, String id) {
        if (id.isEmpty()) return false;
        var volume = volumes.findByUuid(id);
        return volume != null && volume.getAccountId() == cluster.getAccountId()
                && volume.getVolumeType() == com.cloud.storage.Volume.Type.DATADISK
                && (volume.getInstanceId() == null || volume.getInstanceId().equals(fs.getVmId()))
                && ((owned(cluster, fs) && Objects.equals(volume.getId(), fs.getVolumeId()))
                        || reuseData(cluster, fs, id)
                        || (Objects.equals(volume.getInstanceId(), fs.getVmId()) && approved(cluster, fs, id)));
    }

    private boolean reuseData(KubernetesClusterVO cluster, SharedFSVO fs, String id) {
        var volume = volumes.findByUuid(id);
        if (volume == null || volume.getAccountId() != cluster.getAccountId()
                || volume.getVolumeType() != com.cloud.storage.Volume.Type.DATADISK
                || (volume.getInstanceId() != null && !volume.getInstanceId().equals(fs.getVmId()))) return false;
        Matcher match = DATA_NAME.matcher(volume.getName());
        return match.matches() && match.group(1).equals(cluster.getUuid().replace("-", ""));
    }

    private boolean approved(KubernetesClusterVO cluster, SharedFSVO fs, String data) {
        String name = cluster.getUuid() + "/" + fs.getUuid();
        String wanted = data == null ? name : name + "/" + data;
        return Arrays.stream(ApprovedSharedFSSources.value().split(",")).map(String::trim)
                .anyMatch(entry -> entry.equals(wanted) || (data == null && entry.startsWith(name + "/")));
    }

    private boolean allowedSource(KubernetesClusterVO cluster, SharedFSVO fs) {
        if (owned(cluster, fs)) return true;
        if (fs == null || fs.getAccountId() != cluster.getAccountId() || fs.getVmId() == null
                || !Objects.equals(fs.getDataCenterId(), cluster.getZoneId())
                || !approved(cluster, fs, null)) return false;
        return nics.listByVmId(fs.getVmId()).stream().anyMatch(nic -> Objects.equals(cluster.getNetworkId(), nic.getNetworkId()));
    }

    private boolean scopedName(KubernetesClusterVO cluster, String name) {
        if (ownedName(cluster, name)) return true;
        if (name.isEmpty()) return false;
        return sharedFS.listAll().stream().anyMatch(fs -> name.equals(fs.getName()) && allowedSource(cluster, fs));
    }

    private boolean ownedEndpoint(KubernetesClusterVO cluster, SharedFSVO fs, String command, String id) {
        if (id.isEmpty()) return false;
        StorageFileShareVO share = shares.findByUuid(id);
        StorageBlockTargetVO target = targets.findByUuid(id);
        if (command.endsWith("Acl")) {
            StorageAccessRuleVO rule = rules.findByUuid(id);
            if (rule == null || rule.getPrincipal() == null) return false;
            if (command.contains("Nfs")) {
                if (!allowedIPs(cluster, rule.getPrincipal())) return false;
            } else if (!clusterInitiator(cluster, command.contains("Iscsi"), rule.getPrincipal())) {
                return false;
            }
            if (rule.getResourceType() == org.apache.cloudstack.storage.dataservice.StorageServiceInstance.AccessResourceType.FILE_SHARE) {
                share = shares.findById(rule.getResourceId());
            } else {
                target = targets.findById(rule.getResourceId());
            }
        }
        Long data = share != null ? share.getVolumeId() : target == null ? null : target.getVolumeId();
        if (data == null && target != null) {
            String name = target.getTargetName();
            return name.equals("nqn.2026-01.com.ablecloud:csi." + fs.getUuid()) && owned(cluster, fs)
                    || (name.startsWith("nqn.2026-01.com.ablecloud:csi.")
                    && reuseData(cluster, fs, name.substring("nqn.2026-01.com.ablecloud:csi.".length())));
        }
        if (data == null) return false;
        var volume = volumes.findById(data);
        if (volume == null) return false;
        if (target != null) {
            String prefix = command.contains("Iscsi") ? "iqn" : "nqn";
            String suffix = owned(cluster, fs) && Objects.equals(data, fs.getVolumeId()) ? fs.getUuid() : volume.getUuid();
            if (!(prefix + ".2026-01.com.ablecloud:csi." + suffix).equals(target.getTargetName())) return false;
        }
        if (share != null && !safeShareName(fs, share.getName(), volume.getUuid())) return false;
        return (owned(cluster, fs) && Objects.equals(data, fs.getVolumeId())) || reuseData(cluster, fs, volume.getUuid());
    }

    @Inject private com.cloud.storage.dao.VolumeDao volumes;

    private boolean ownedName(KubernetesClusterVO cluster, String name) {
        Matcher match = NAME.matcher(name);
        return match.matches() && match.group(1).equals(cluster.getUuid().replace("-", ""));
    }

    private boolean owned(KubernetesClusterVO cluster, SharedFSVO fs) {
        return fs != null && fs.getAccountId() == cluster.getAccountId() && Objects.equals(fs.getDataCenterId(), cluster.getZoneId())
                && ownedName(cluster, fs.getName()) && requestId(fs.getName()).equals(fs.getCreationRequestId());
    }

    static String requestId(String name) {
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private SharedFSVO fsForInstance(StorageServiceInstanceVO instance) {
        return instance == null || instance.getVmId() == null ? null : sharedFS.findByVm(instance.getVmId());
    }

    private SharedFSVO referencedFS(Map<String, Object[]> args, String command) {
        String id = arg(args, "id");
        if (command.startsWith("delete") || command.equals("updateStorageSmbShare") || !id.isEmpty()) {
            if (id.isEmpty()) return null;
            if (command.contains("Acl")) {
                StorageAccessRuleVO rule = rules.findByUuid(id);
                if (rule == null) return null;
                if (rule.getResourceType() == org.apache.cloudstack.storage.dataservice.StorageServiceInstance.AccessResourceType.FILE_SHARE) {
                    StorageFileShareVO share = shares.findById(rule.getResourceId());
                    return share == null ? null : fsForInstance(instances.findById(share.getInstanceId()));
                }
                StorageBlockTargetVO target = targets.findById(rule.getResourceId());
                return target == null ? null : fsForInstance(instances.findById(target.getInstanceId()));
            }
            if (command.contains("NfsExport") || command.contains("SmbShare")) {
                StorageFileShareVO share = shares.findByUuid(id);
                return share == null ? null : fsForInstance(instances.findById(share.getInstanceId()));
            }
            StorageBlockTargetVO target = targets.findByUuid(id);
            return target == null ? null : fsForInstance(instances.findById(target.getInstanceId()));
        }
        String export = arg(args,"exportid");
        if (!export.isEmpty() && command.contains("NfsAcl")) {
            StorageFileShareVO share = shares.findByUuid(export);
            return share == null ? null : fsForInstance(instances.findById(share.getInstanceId()));
        }
        String idOfTarget = command.contains("IscsiAcl") ? arg(args,"targetid") :
                command.contains("NvmeOf") ? arg(args,"subsystemid") : "";
        if (!idOfTarget.isEmpty()) {
            StorageBlockTargetVO target = targets.findByUuid(idOfTarget);
            return target == null ? null : fsForInstance(instances.findById(target.getInstanceId()));
        }
        if (command.startsWith("create") && command.endsWith("Acl")) return null;
        return fsForInstance(instances.findByUuid(arg(args,"instanceid")));
    }

    private boolean allowedIPs(KubernetesClusterVO cluster, String values) {
        if (values.isEmpty()) return false;
        if (values.startsWith("[")) {
            try {
                values = com.google.gson.JsonParser.parseString(values).getAsJsonArray().asList().stream()
                        .map(com.google.gson.JsonElement::getAsString).collect(java.util.stream.Collectors.joining(","));
            } catch (IllegalStateException | com.google.gson.JsonParseException e) {
                return false;
            }
        }
        return !values.isEmpty() && Arrays.stream(values.split(",")).allMatch(value -> {
            String ip = value.trim().replaceFirst("/32$", "");
            return clusterNodes.listByClusterId(cluster.getId()).stream()
                    .flatMap(node -> nics.listByVmId(node.getVmId()).stream())
                    .anyMatch(nic -> Objects.equals(cluster.getNetworkId(), nic.getNetworkId()) && ip.equals(nic.getIPv4Address()));
        });
    }

    private boolean allowedInitiator(KubernetesClusterVO cluster, String command, Map<String, Object[]> args) {
        boolean iscsi = command.contains("Iscsi");
        return clusterInitiator(cluster, iscsi, arg(args, iscsi ? "initiatoriqn" : "hostnqn"));
    }

    private boolean clusterInitiator(KubernetesClusterVO cluster, boolean iscsi, String principal) {
        String prefix = iscsi ? "iqn.2026-01.com.ablecloud:cks." : "nqn.2014-08.org.nvmexpress:uuid:";
        return clusterNodes.listByClusterId(cluster.getId()).stream()
                .map(node -> vms.findById(node.getVmId())).filter(Objects::nonNull).map(UserVmVO::getUuid)
                .anyMatch(uuid -> principal.equals(prefix + uuid));
    }

}
