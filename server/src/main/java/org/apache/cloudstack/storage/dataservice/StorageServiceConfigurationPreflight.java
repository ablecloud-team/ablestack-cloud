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
package org.apache.cloudstack.storage.dataservice;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.VolumeVO;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.apache.cloudstack.storage.dataservice.dao.StorageFileShareDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageServiceProtocolDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageBlockTargetDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageAccessRuleDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageServiceRuntimeUpgradeDao;

/** Read-only planning/admission; never invokes a configuration candidate or runtime-upgrade preflight. */
final class StorageServiceConfigurationPreflight {
    private static final Set<String> APIS = new HashSet<>();
    static {
        for (String kind : Arrays.asList("NfsExport","NfsAcl","SmbShare","SmbAcl","IscsiTarget","IscsiAcl","NvmeOfSubsystem","NvmeOfNamespace","NvmeOfHostAcl"))
            for (String action : Arrays.asList("create","update","delete")) APIS.add(action+"Storage"+kind);
        for(String v:Arrays.asList("create","update","delete"))APIS.add(v+"StorageSmbServiceName");
        APIS.add("updateStorageNfsIdentityMapping");
        APIS.add("createStorageDirectoryPolicy"); APIS.add("updateStorageDirectoryPolicy"); APIS.add("deleteStorageDirectoryPolicy");
        APIS.add("enableStorageServiceProtocol"); APIS.add("deleteStorageServiceProtocol");
    }
    private final StorageServiceProtocolDao protocols;
    private final StorageFileShareDao shares;
    private final StorageBlockTargetDao targets;
    private final StorageAccessRuleDao rules;
    private final VolumeDao volumes;
    org.apache.cloudstack.storage.sharedfs.dao.SharedFSDao sharedFilesystems;
    private final StorageServiceRuntimeUpgradeDao upgrades;
    private final StorageServiceGuestCommandDispatcher guest;
    private final Consumer<VolumeVO> volumeAccess;
    private final java.util.function.BiConsumer<StorageServiceInstanceVO, JsonObject> smbListenerValidation;
    StorageServiceConfigurationPreflight(StorageServiceProtocolDao p, StorageFileShareDao s, StorageBlockTargetDao t, StorageAccessRuleDao a,
            VolumeDao v, StorageServiceRuntimeUpgradeDao u, StorageServiceGuestCommandDispatcher g, Consumer<VolumeVO> access) {
        this(p, s, t, a, v, u, g, access, (instance, intent) -> { });
    }
    StorageServiceConfigurationPreflight(StorageServiceProtocolDao p, StorageFileShareDao s, StorageBlockTargetDao t, StorageAccessRuleDao a,
            VolumeDao v, StorageServiceRuntimeUpgradeDao u, StorageServiceGuestCommandDispatcher g, Consumer<VolumeVO> access,
            java.util.function.BiConsumer<StorageServiceInstanceVO, JsonObject> validate) {
        protocols=p; shares=s; targets=t; rules=a; volumes=v; upgrades=u; guest=g; volumeAccess=access; smbListenerValidation=validate;
    }
    interface DirectoryObserver { JsonObject observe(StorageServiceInstanceVO instance, JsonObject intent, Long owner); }
    DirectoryObserver directoryObserver;
    DirectoryObserver smbNameObserver;
    java.util.function.BiConsumer<StorageServiceInstanceVO,StorageFileShareVO> directoryRemovalGuard;
    interface SmbInheritanceObserver { JsonObject inspect(StorageServiceInstanceVO instance,StorageFileShareVO share,JsonObject intent); }
    SmbInheritanceObserver smbInheritanceObserver;
    java.util.function.BiConsumer<StorageServiceInstanceVO,JsonObject> pathPolicyValidator;
    static String api(String name) {
        if (name.endsWith("Cmd")) name=Character.toLowerCase(name.charAt(0))+name.substring(1,name.length()-3);
        if (!APIS.contains(name)) throw new InvalidParameterValueException("Unsupported configuration intent");
        return name;
    }
    static boolean runtimeWriting(StorageServiceRuntimeUpgradeVO value) {
        return value != null && (value.getState()==StorageServiceRuntimeUpgradeVO.State.OBSERVATION_PENDING ||
                value.getState()==StorageServiceRuntimeUpgradeVO.State.RUNNING &&
                Arrays.asList("ACTIVATING","VERIFYING","ROLLING_BACK").contains(value.getPhase()));
    }
    static JsonObject parseIntent(String raw) {
        if (raw == null || raw.getBytes(StandardCharsets.UTF_8).length>4096)
            throw new InvalidParameterValueException("Public preflight intent exceeds its bound");
        try {
            JsonObject value=JsonParser.parseString(raw).getAsJsonObject();
            Set<String> allowed=new HashSet<>(Arrays.asList("api","previousrequestid","resourceid","protocol","recursive","volumeid","volumemode","newvolume","endpointid","listenip","port","posixchanges","name","path","idmappingmode","expectedpolicyrevision","smbinheritance","smbcreation","smboptions","smbfullapply","relativepath","createdirectory","directorypolicyid","smbfileidentity","guestok","publicationrequired","shareid","smbclientaccess","exportid","nfsclientpolicy","smbprincipal","smbprincipaltype","aclchanges","fqdn","kind","id"));
            if (!allowed.containsAll(value.keySet())) throw new IllegalArgumentException();
            api(value.get("api").getAsString());
            if (value.has("previousrequestid") && (!value.get("previousrequestid").isJsonPrimitive()
                    || !java.util.UUID.fromString(value.get("previousrequestid").getAsString()).toString()
                            .equals(value.get("previousrequestid").getAsString()))) throw new IllegalArgumentException();
            if(StorageSmbServiceNames.api(value.get("api").getAsString())){
                if(!new HashSet<>(Arrays.asList("api","id","endpointid","fqdn","kind")).containsAll(value.keySet()))throw new IllegalArgumentException();
                if(value.has("fqdn"))value.addProperty("fqdn",StorageSmbServiceNames.canonicalFqdn(value.get("fqdn").getAsString()));
                for(String k:Arrays.asList("id","endpointid","kind"))if(value.has(k) && (!value.get(k).isJsonPrimitive() || value.get(k).getAsString().length()>40))throw new IllegalArgumentException();
                return value;
            }
            if(value.has("id") || value.has("fqdn") || value.has("kind"))throw new IllegalArgumentException();
            if (value.has("nfsclientpolicy")) {
                if (!StorageNfsClientPolicy.aclApi(api(value.get("api").getAsString()))) throw new IllegalArgumentException();
                value.add("nfsclientpolicy",StorageNfsClientPolicy.patch(value.getAsJsonObject("nfsclientpolicy")));
            }
            if(value.has("smbclientaccess")) {
                if(!StorageSmbParentInheritance.shareApi(value.get("api").getAsString()))throw new IllegalArgumentException();
                StorageSmbClientAccessPolicy.validatePatch(value.getAsJsonObject("smbclientaccess"));
            }
            if(value.has("smbfileidentity")) {
                if(!StorageSmbParentInheritance.shareApi(value.get("api").getAsString()))throw new IllegalArgumentException();
                StorageSmbFileIdentity.validatePatch(value.getAsJsonObject("smbfileidentity"));
            }
            for(String key:Arrays.asList("guestok","publicationrequired"))
                if(value.has(key) && (!StorageSmbParentInheritance.shareApi(value.get("api").getAsString()) || !value.get(key).isJsonPrimitive() || !value.getAsJsonPrimitive(key).isBoolean()))throw new IllegalArgumentException();
            if (value.has("smbprincipal") || value.has("smbprincipaltype")) {
                String operation = value.get("api").getAsString();
                if (!Arrays.asList("createStorageSmbShare", "createStorageSmbAcl", "updateStorageSmbAcl").contains(operation)
                        || !value.has("smbprincipal") || !value.get("smbprincipal").isJsonPrimitive()
                        || !value.getAsJsonPrimitive("smbprincipal").isString()
                        || value.get("smbprincipal").getAsString().length() > 255)
                    throw new IllegalArgumentException();
                if (value.has("smbprincipaltype") && (!value.get("smbprincipaltype").isJsonPrimitive()
                        || !Arrays.asList("LOCAL_USER", "LOCAL_GROUP", "AD_USER", "AD_GROUP").contains(
                                value.get("smbprincipaltype").getAsString().toUpperCase(Locale.ROOT))))
                    throw new IllegalArgumentException();
            }
            if(value.has("relativepath")) StorageFileSharePaths.normalize(value.get("relativepath").getAsString());
            if(value.has("createdirectory") && (!value.get("createdirectory").isJsonPrimitive() || !value.getAsJsonPrimitive("createdirectory").isBoolean()))throw new IllegalArgumentException();
            for (String k:Arrays.asList("api","resourceid","protocol","volumeid","volumemode","endpointid","listenip","shareid","exportid"))
                if (value.has(k) && !value.get(k).isJsonPrimitive()) throw new IllegalArgumentException();
            if (value.has("recursive") && (!value.get("recursive").isJsonPrimitive() || !value.getAsJsonPrimitive("recursive").isBoolean())) throw new IllegalArgumentException();
            if (value.has("newvolume")) {
                JsonObject n=value.getAsJsonObject("newvolume");
                if (!new HashSet<>(Arrays.asList("diskofferingid","storageid","size")).containsAll(n.keySet())) throw new IllegalArgumentException();
                for (JsonElement e:n.asMap().values()) if (!e.isJsonPrimitive()) throw new IllegalArgumentException();
            }
            if (value.has("aclchanges")) {
                if (!"updateStorageDirectoryPolicy".equals(value.get("api").getAsString())) throw new IllegalArgumentException();
                value.add("aclchanges", StorageDirectoryPolicies.aclChanges(value.get("aclchanges")));
            }
            if (value.has("posixchanges")) {
                JsonObject change = value.getAsJsonObject("posixchanges");
                if (!new HashSet<>(Arrays.asList("ownerUid","ownerGid","mode","recursivePermission")).containsAll(change.keySet()))
                    throw new IllegalArgumentException();
                for (String key : change.keySet()) {
                    if (!change.get(key).isJsonPrimitive()) throw new IllegalArgumentException();
                    if (key.equals("mode")) {
                        if (!change.get(key).getAsString().matches("^0?[0-7]{3,4}$")) throw new IllegalArgumentException();
                    } else if (key.equals("recursivePermission")) {
                        if (!change.getAsJsonPrimitive(key).isBoolean()) throw new IllegalArgumentException();
                    } else {
                        double n=change.get(key).getAsDouble();
                        if (n<0 || n>(value.get("api").getAsString().endsWith("StorageDirectoryPolicy")?4294967294L:65535) || n!=Math.floor(n)) throw new IllegalArgumentException();
                    }
                }
            }
            for (String key : Arrays.asList("name","path"))
                if (value.has(key) && (!value.get(key).isJsonPrimitive() || value.get(key).getAsString().length()>(value.get("api").getAsString().endsWith("StorageDirectoryPolicy")?4096:512)))
                    throw new IllegalArgumentException();
            if (value.has("port") && (!value.get("port").isJsonPrimitive() || value.get("port").getAsInt() < 1 || value.get("port").getAsInt() > 65535)) throw new IllegalArgumentException();
            if ("updateStorageNfsIdentityMapping".equals(value.get("api").getAsString()))
                StorageNfsIdentityMapping.valid(value.get("idmappingmode").getAsString());
            else if (value.has("idmappingmode")) throw new IllegalArgumentException();
            if (value.has("smbinheritance")) StorageSmbParentInheritance.validateIntent(value);
            if (value.has("smbfullapply") && (!StorageSmbParentInheritance.shareApi(value.get("api").getAsString()) || !value.get("smbfullapply").isJsonPrimitive() || !value.getAsJsonPrimitive("smbfullapply").isBoolean())) throw new IllegalArgumentException();
            if (value.has("smbcreation") || value.has("smboptions")) StorageSmbCreationPolicy.validateIntent(value);
            return value;
        } catch (RuntimeException error) {
            if(error instanceof InvalidParameterValueException && error.getMessage().startsWith(StorageSmbClientAccessPolicy.PREFIX))throw error;
            throw new InvalidParameterValueException("Invalid public configuration intent");
        }
    }
    static JsonObject commandIntent(org.apache.cloudstack.api.command.user.storage.dataservice.BaseStorageServiceConfigurationCmd cmd) {
        JsonObject value=new JsonObject(); value.addProperty("api",api(cmd.getClass().getSimpleName()));
        Map<String,Object> request=StorageServiceConfigurationCoordinator.publicRequest(cmd);
        if(StorageSmbServiceNames.command(cmd)){
            for(String k:Arrays.asList("id","endpointid","fqdn","kind"))if(request.get(k)!=null)value.add(k,new Gson().toJsonTree(request.get(k)));
            return parseIntent(value.toString());
        }
        for (String name:Arrays.asList("id","protocol","volumeid","recursivepermission"))
            if (request.get(name)!=null) value.add(name,new Gson().toJsonTree(request.get(name)));
        if (StorageServiceConfigurationCoordinator.smbEndpointCommand(cmd))
            for (String name:Arrays.asList("endpointid","listenip","port"))
                if (request.get(name)!=null) value.add(name,new Gson().toJsonTree(request.get(name)));
        if (StorageNfsPosix.exportCommand(cmd)) {
            value.add("posixchanges", StorageNfsPosix.fields(request));
            for (String key : Arrays.asList("name","path"))
                if (request.get(key)!=null) value.add(key,new Gson().toJsonTree(request.get(key)));
        }
        if (StorageDirectoryPolicies.command(cmd)) {
            if (request.get("aclchanges")!=null)
                value.add("aclchanges",StorageDirectoryPolicies.aclChanges(new JsonPrimitive(String.valueOf(request.get("aclchanges")))));
            value.add("posixchanges", StorageNfsPosix.fields(request));
            for (String key : Arrays.asList("path","expectedpolicyrevision"))
                if (request.get(key)!=null) value.add(key,new Gson().toJsonTree(request.get(key)));
        }
        if (StorageSmbParentInheritance.shareApi(value.get("api").getAsString())
                && (request.get("inheritowner")!=null || request.get("directorypolicyid")!=null)) {
            JsonObject inheritance=new JsonObject();
            if (request.get("inheritowner")!=null) inheritance.add("inheritOwner",new Gson().toJsonTree(request.get("inheritowner")));
            if (request.get("directorypolicyid")!=null) inheritance.addProperty("directoryPolicyId",String.valueOf(request.get("directorypolicyid")));
            value.add("smbinheritance",inheritance);
        }
        if (StorageSmbParentInheritance.shareApi(value.get("api").getAsString())) {
            JsonObject clientAccess=StorageSmbClientAccessPolicy.fields(request);
            if(clientAccess.size()>0)value.add("smbclientaccess",clientAccess);
            JsonObject fileIdentity=StorageSmbFileIdentity.fields(request);
            if(fileIdentity.size()>0)value.add("smbfileidentity",fileIdentity);
            if(request.get("guestok")!=null)value.add("guestok",new Gson().toJsonTree(request.get("guestok")));
            if(request.get("aclprincipal")!=null)value.addProperty("publicationrequired",true);
            JsonObject allOptions=StorageSmbCreationPolicy.options(request);
            if(allOptions.size()>0)value.add("smboptions",allOptions);

            JsonObject creation = StorageSmbCreationPolicy.fields(request);
            if (creation.size()>0) value.add("smbcreation",creation);
            if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.UpdateStorageSmbShareCmd) {
                JsonObject options = StorageSmbCreationPolicy.options(request);
                if (options.size()>0) value.add("smboptions",options);
                if (!StorageSmbClientAccessPolicy.only(cmd) && !StorageSmbCreationPolicy.optionsOnly(cmd)) value.addProperty("smbfullapply",true);
            }
        }
        for(String key:Arrays.asList("relativepath","createdirectory","directorypolicyid"))
            if(request.get(key)!=null && (value.get("api").getAsString().endsWith("StorageNfsExport") || value.get("api").getAsString().endsWith("StorageSmbShare")))
                value.add(key,new Gson().toJsonTree(request.get(key)));
        if (StorageNfsClientPolicy.aclApi(value.get("api").getAsString())) {
            value.add("nfsclientpolicy",StorageNfsClientPolicy.fields(request));
            if (request.get("exportid")!=null) value.add("exportid",new Gson().toJsonTree(request.get("exportid")));
        }
        String apiName = value.get("api").getAsString();
        if (StorageSmbParentInheritance.shareApi(apiName)) {
            for (String key : Arrays.asList("name", "path"))
                if (request.get(key) != null) value.add(key, new Gson().toJsonTree(request.get(key)));
            if (request.get("aclprincipal") != null) {
                value.addProperty("smbprincipal", String.valueOf(request.get("aclprincipal")));
                if (request.get("aclprincipaltype") != null)
                    value.addProperty("smbprincipaltype", String.valueOf(request.get("aclprincipaltype")));
            }
        }
        if (Arrays.asList("createStorageSmbAcl", "updateStorageSmbAcl").contains(apiName) && request.get("principal") != null) {
            value.addProperty("smbprincipal", String.valueOf(request.get("principal")));
            if (request.get("principaltype") != null)
                value.addProperty("smbprincipaltype", String.valueOf(request.get("principaltype")));
        }
        if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.CreateStorageSmbAclCmd)
            value.add("shareid", new Gson().toJsonTree(request.get("shareid")));
        if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.UpdateStorageNfsIdentityMappingCmd)
            value.addProperty("idmappingmode", StorageNfsIdentityMapping.valid(((org.apache.cloudstack.api.command.user.storage.dataservice.UpdateStorageNfsIdentityMappingCmd)cmd).getIdMappingMode()));
        return value;
    }
    private StorageFileShareVO share(JsonElement id) {
        if (id==null || id.isJsonNull()) return null;
        String v=id.getAsString(); return v.matches("[0-9]+")?shares.findById(Long.valueOf(v)):shares.findByUuid(v);
    }
    private StorageBlockTargetVO target(JsonElement id) {
        if (id==null || id.isJsonNull()) return null;
        String v=id.getAsString(); return v.matches("[0-9]+")?targets.findById(Long.valueOf(v)):targets.findByUuid(v);
    }
    private StorageAccessRuleVO rule(JsonElement id) {
        if (id==null || id.isJsonNull()) return null;
        String v=id.getAsString(); return v.matches("[0-9]+")?rules.findById(Long.valueOf(v)):rules.findByUuid(v);
    }
    private JsonObject smbParentTarget(String name, JsonObject intent, StorageFileShareVO share, VolumeVO volume, JsonElement ref, JsonObject pathQuery) {
        if (!Arrays.asList("createStorageSmbShare", "updateStorageSmbShare", "createStorageSmbAcl", "updateStorageSmbAcl").contains(name)) return null;
        JsonObject config = share == null ? new JsonObject() : StorageFileSharePaths.config(share.getConfigJson());
        JsonObject target = new JsonObject();
        target.addProperty("uuid", share == null ? "NEW" : share.getUuid());
        if (volume == null) {
            if (share == null && name.equals("createStorageSmbShare") && intent.has("newvolume")) {
                target.addProperty("deferred", true);
                return target;
            }
            return null;
        }
        String path = intent.has("path") ? intent.get("path").getAsString().trim() : "";
        if (path.isEmpty() && share != null) path = share.getPath();
        if (path.isEmpty() && intent.has("name")) path = "/export/" + intent.get("name").getAsString().trim();
        if (!path.matches("/export/[A-Za-z0-9._-]+")) return null;
        String root = "/srv/ablestack-storage/volumes/" + volume.getUuid();
        JsonObject guestConfig = new JsonObject();
        guestConfig.addProperty("volumeMountPath", root);
        guestConfig.addProperty("backingPath", root + path);
        if (share == null && name.equals("createStorageSmbShare") && !intent.has("relativepath")
                && intent.has("createdirectory") && intent.get("createdirectory").getAsBoolean()
                && intent.has("smbprincipal") && StorageFileSharePaths.csiSmbDataDirectory(volume,
                        path.substring("/export/".length()), intent.get("smbprincipal").getAsString())) {
            // CSI allocates separate DATA for this share. Verify its bound path
            // after the Storage Service candidate has prepared the filesystem.
            target.addProperty("deferred", true);
            return target;
        }
        if (pathQuery.has("pathtarget")) {
            JsonObject validated = pathQuery.getAsJsonObject("pathtarget").getAsJsonObject("config");
            for (String key : Arrays.asList("volumeMountPath", "backingPath", "pathBindingVersion",
                    "relativeSharePath", "pathIdentity", "filesystemUuid"))
                if (validated.has(key)) guestConfig.add(key, validated.get(key).deepCopy());
        } else if (share != null && Objects.equals(volume.getId(), share.getVolumeId()) && path.equals(share.getPath())) {
            for (String key : Arrays.asList("backingPath", "pathIdentity", "filesystemUuid"))
                if (config.has(key)) guestConfig.add(key, config.get(key).deepCopy());
        }
        if (intent.has("guestok")) guestConfig.add("guestOk", intent.get("guestok"));
        else if (config.has("guestOk")) guestConfig.add("guestOk", config.get("guestOk"));
        if (intent.has("smbfileidentity"))
            config = StorageFileSharePaths.config(StorageSmbFileIdentity.merge(config.toString(), intent.getAsJsonObject("smbfileidentity")));
        if (config.has("fileIdentity")) guestConfig.add("fileIdentity", config.get("fileIdentity"));
        target.add("config", guestConfig);
        JsonArray principals = new JsonArray();
        StorageAccessRuleVO replacement = name.equals("updateStorageSmbAcl") && intent.has("smbprincipal") ? rule(ref) : null;
        if (share != null) for (StorageAccessRuleVO acl : rules.listByResource(StorageServiceInstance.AccessResourceType.FILE_SHARE, share.getId())) {
            if ((replacement != null && Objects.equals(acl.getId(), replacement.getId()))
                    || Arrays.asList("Disabled", "Destroyed", "Error").contains(acl.getState().name())) continue;
            addSmbParentPrincipal(principals, acl.getPrincipalType().name(), acl.getPrincipal());
        }
        if (intent.has("smbprincipal")) {
            String type = replacement != null ? replacement.getPrincipalType().name() :
                    intent.has("smbprincipaltype") ? intent.get("smbprincipaltype").getAsString().toUpperCase(Locale.ROOT) : "LOCAL_USER";
            addSmbParentPrincipal(principals, type, intent.get("smbprincipal").getAsString().trim());
        }
        target.add("acls", principals);
        return target;
    }

    private static void addSmbParentPrincipal(JsonArray principals, String type, String name) {
        if (name == null || name.isEmpty() || !Arrays.asList("LOCAL_USER", "LOCAL_GROUP", "AD_USER", "AD_GROUP").contains(type)) return;
        JsonObject acl = new JsonObject();
        acl.addProperty("principalType", type);
        acl.addProperty("principal", name);
        principals.add(acl);
    }

    JsonObject observe(StorageServiceInstanceVO instance, JsonObject intent, Long owner) {
        String name=api(intent.get("api").getAsString());
        if(StorageSmbServiceNames.api(name)){
            if(smbNameObserver==null)throw new CloudRuntimeException("SMB_NAME_OBSERVATION_UNAVAILABLE");
            JsonObject report=smbNameObserver.observe(instance,intent,owner);
            if(runtimeWriting(upgrades.findActiveByInstanceId(instance.getId())))block(report,"RUNTIME_WRITER_ACTIVE");
            return report;
        }
        if (name.endsWith("StorageDirectoryPolicy")) {
            if (directoryObserver == null) throw new CloudRuntimeException("DIRECTORY_POLICY_UNAVAILABLE");
            try { return directoryObserver.observe(instance,intent,owner); }
            catch (CloudRuntimeException error) {
                JsonObject report=new JsonObject();String message=error.getMessage();
                String code=message!=null && (message.matches("DIRECTORY_[A-Z0-9_]+") || Arrays.asList("SMB_PARENT_IDENTITY_CONFLICT","SMB_FIXED_IDENTITY_PERMISSION_DENIED").contains(message))?message:"DIRECTORY_OBSERVATION_UNAVAILABLE";
                report.addProperty("status",code.contains("UNAVAILABLE")?"UNKNOWN":"BLOCKED");
                report.addProperty("revision",instance.getConfigurationRevision());
                report.addProperty("observedat",System.currentTimeMillis()/1000.0);
                report.addProperty("expiresat",System.currentTimeMillis()/1000.0+30);
                report.addProperty("fingerprint","");report.add("checks",new JsonArray());
                JsonObject check=new JsonObject();check.addProperty("code",code);check.addProperty("blocking",true);check.addProperty("severity","ERROR");
                report.getAsJsonArray("checks").add(check);return report;
            }
        }
        StorageServiceInstance.Protocol protocol=name.contains("Nfs")?StorageServiceInstance.Protocol.NFS:
                name.contains("Smb")?StorageServiceInstance.Protocol.SMB:name.contains("Iscsi")?StorageServiceInstance.Protocol.ISCSI:
                name.contains("NvmeOf")?StorageServiceInstance.Protocol.NVME_OF:
                StorageServiceInstance.Protocol.valueOf(intent.get("protocol").getAsString().toUpperCase(Locale.ROOT));
        final boolean smbEndpoint = protocol == StorageServiceInstance.Protocol.SMB && Arrays.asList("enableStorageServiceProtocol", "deleteStorageServiceProtocol").contains(name);
        List<StorageFileShareVO> fs=shares.listByInstanceIdAndProtocol(instance.getId(),protocol);
        List<StorageBlockTargetVO> bs=targets.listByInstanceIdAndProtocol(instance.getId(),protocol);
        JsonElement ref=intent.has("resourceid")?intent.get("resourceid"):intent.get("id");
        StorageFileShareVO selectedFile=null; StorageBlockTargetVO selectedBlock=null;
        StorageAccessRuleVO selectedAcl = null;
        if (ref!=null) {
            if (name.contains("Acl")) {
                StorageAccessRuleVO selected=rule(ref);
                selectedAcl = selected;
                if (selected==null) throw new InvalidParameterValueException("Configuration resource not found");
                JsonPrimitive parent=new JsonPrimitive(selected.getResourceId());
                if (selected.getResourceType()==StorageServiceInstance.AccessResourceType.FILE_SHARE) selectedFile=share(parent);
                else selectedBlock=target(parent);
            } else if (protocol==StorageServiceInstance.Protocol.NFS || protocol==StorageServiceInstance.Protocol.SMB) selectedFile=share(ref);
            else selectedBlock=target(ref);
            if (selectedFile==null && selectedBlock==null || selectedFile!=null && (selectedFile.getInstanceId()!=instance.getId() || selectedFile.getProtocol()!=protocol)
                    || selectedBlock!=null && (selectedBlock.getInstanceId()!=instance.getId() || selectedBlock.getProtocol()!=protocol))
                throw new InvalidParameterValueException("Configuration resource is outside this instance/protocol");
        }
        if(name.equals("createStorageNfsAcl") && intent.has("exportid")) {
            selectedFile=share(intent.get("exportid"));
            if(selectedFile==null || selectedFile.getInstanceId()!=instance.getId() || selectedFile.getProtocol()!=StorageServiceInstance.Protocol.NFS)
                throw new InvalidParameterValueException("NFS export is outside this instance");
        }
        if(name.equals("createStorageSmbAcl") && intent.has("shareid")) {
            selectedFile=share(intent.get("shareid"));
            if(selectedFile==null || selectedFile.getInstanceId()!=instance.getId() || selectedFile.getProtocol()!=StorageServiceInstance.Protocol.SMB)
                throw new InvalidParameterValueException("SMB share is outside this instance");
        }
        VolumeVO volume=null;
        if (intent.has("volumeid") && !intent.get("volumeid").isJsonNull() && !intent.get("volumeid").getAsString().isEmpty()) {
            String v=intent.get("volumeid").getAsString(); volume=v.matches("[0-9]+")?volumes.findById(Long.valueOf(v)):volumes.findByUuid(v);
            if (volume==null) throw new InvalidParameterValueException("Backing volume not found");
            volumeAccess.accept(volume);
            // A new CSI DATA volume has no disk placement until the Storage Service
            // create operation attaches it. Keep this exception scoped to that operation.
            boolean csiVolumeAwaitingAttach = Set.of("createStorageNfsExport", "createStorageSmbShare",
                    "createStorageIscsiTarget", "createStorageNvmeOfNamespace").contains(name)
                    && instance.getVmId() != null && volume.getInstanceId() == null
                    && volume.getAccountId() == instance.getAccountId()
                    && volume.getVolumeType() == com.cloud.storage.Volume.Type.DATADISK
                    && volume.getName().matches("^cks-pvc-data-[a-f0-9]{32}-[a-f0-9]{32}$")
                    && volume.getState() == com.cloud.storage.Volume.State.Allocated;
            if (volume.getDataCenterId()!=instance.getDataCenterId()
                    || (volume.getState() != com.cloud.storage.Volume.State.Ready && !csiVolumeAwaitingAttach)
                    || volume.getInstanceId()!=null && !Objects.equals(volume.getInstanceId(),instance.getVmId()))
                throw new InvalidParameterValueException("Backing volume is not ready for this instance");
        }
        VolumeVO pathVolume=volume;
        if(pathVolume==null && selectedFile!=null && selectedFile.getVolumeId()!=null)pathVolume=volumes.findById(selectedFile.getVolumeId());
        JsonObject pathQuery=StorageFileSharePaths.query(name,intent,selectedFile,pathVolume,StorageFileSharePaths.all(instance.getId(),shares));
        if(pathQuery.has("pathtarget")) {
            if(pathPolicyValidator!=null) {
                JsonObject validation=pathQuery.getAsJsonObject("pathtarget").deepCopy();validation.add("intent",intent);
                pathPolicyValidator.accept(instance,validation);
            }
        }
        boolean drain=name.startsWith("delete") || name.startsWith("update") &&
                (name.contains("Acl") || name.contains("Iscsi") || name.contains("NvmeOf"));
        Long original=selectedFile!=null?selectedFile.getVolumeId():selectedBlock!=null?selectedBlock.getVolumeId():null;
        boolean simpleSmbPath=name.equals("updateStorageSmbShare") && !intent.has("smbfullapply") && !intent.has("relativepath") && !intent.has("volumeid");
        if(pathQuery.has("pathtarget") && (name.endsWith("StorageNfsExport") || name.endsWith("StorageSmbShare")) && !simpleSmbPath)drain=true;
        if (smbEndpoint) drain=false;
        if (name.startsWith("update") && volume!=null && !Objects.equals(original,volume.getId())) drain=true;
        JsonObject query=new JsonObject(); query.addProperty("instanceUuid",instance.getUuid());
        query.addProperty("revision",instance.getConfigurationRevision()); query.addProperty("protocol",protocol.name());
        query.addProperty("action",name.startsWith("delete")?"DELETE":name.startsWith("update")?"UPDATE":"CREATE");
        query.addProperty("drainrequired",drain);
        // Reconstruct the scope from authorized rows. Never accept an initiator or target scope from the caller.
        if (selectedBlock != null && selectedBlock.getVolumeId() != null && selectedBlock.getTargetName() != null
                && ("deleteStorageIscsiTarget".equals(name) || "deleteStorageIscsiAcl".equals(name))) {
            VolumeVO data = volumes.findById(selectedBlock.getVolumeId());
            if (data != null && data.getUuid() != null) {
                JsonObject scope = new JsonObject();
                scope.addProperty("target", selectedBlock.getTargetName());
                scope.addProperty("uuid", selectedBlock.getUuid());
                scope.addProperty("lun", selectedBlock.getLunOrNamespace());
                scope.addProperty("volume", data.getUuid());
                // A dedicated CSI target uses the SharedFS UUID, not the device UUID.
                if (selectedAcl == null && sharedFilesystems != null && instance.getVmId() != null
                        && selectedBlock.getTargetName().startsWith("iqn.2026-01.com.ablecloud:csi.")
                        && Objects.equals(instance.getVmId(), data.getInstanceId())) {
                    org.apache.cloudstack.storage.sharedfs.SharedFSVO primaryFs = sharedFilesystems.findByVm(instance.getVmId());
                    if (primaryFs != null && Objects.equals(primaryFs.getVolumeId(), data.getId())
                            && selectedBlock.getTargetName().equals("iqn.2026-01.com.ablecloud:csi." + primaryFs.getUuid())) {
                        scope.addProperty("primarysharedfs", primaryFs.getUuid());
                    }
                }
                if (selectedAcl != null) scope.addProperty("initiator", selectedAcl.getPrincipal());
                query.add("iscsidrain", scope);
            }
        }
        if (smbEndpoint) {
            query.addProperty("smblistenerchange", true);
            JsonObject endpoint = new JsonObject();
            for (String key : Arrays.asList("endpointid", "listenip", "port"))
                if (intent.has(key)) endpoint.add(key, intent.get(key).deepCopy());
            query.add("smbendpoint", endpoint);
        }
        query.addProperty("recursive",intent.has("recursive")?intent.get("recursive").getAsBoolean():
                intent.has("recursivepermission") && intent.get("recursivepermission").getAsBoolean());
        List<String> refs=java.util.stream.Stream.concat(fs.stream().map(StorageFileShareVO::getUuid),bs.stream().map(StorageBlockTargetVO::getUuid)).sorted().collect(java.util.stream.Collectors.toList());
        JsonArray ids=new JsonArray(); refs.stream().limit(20).forEach(ids::add);
        Set<Integer> ports=new java.util.TreeSet<>();
        for (StorageServiceProtocolVO row:protocols.listByInstanceId(instance.getId())) {
            if (row.getProtocol()!=protocol) continue;
            if (row.getPort()!=null) ports.add(row.getPort());
            JsonObject config=StorageServiceConfigurationCoordinator.parsed(row.getConfigJson());
            if (config.has("listenerGroups")) for (JsonElement item:config.getAsJsonArray("listenerGroups"))
                if (item.isJsonObject() && item.getAsJsonObject().has("port")) ports.add(item.getAsJsonObject().get("port").getAsInt());
        }
        if (smbEndpoint) ports.add(intent.has("port") ? intent.get("port").getAsInt() : 445);
        JsonArray listenerPorts=new JsonArray();ports.forEach(listenerPorts::add);query.add("ports",listenerPorts);
        Set<Long> volumeRefs=new HashSet<>();
        fs.stream().map(StorageFileShareVO::getVolumeId).filter(Objects::nonNull).forEach(volumeRefs::add);
        bs.stream().map(StorageBlockTargetVO::getVolumeId).filter(Objects::nonNull).forEach(volumeRefs::add);
        if (volume!=null) volumeRefs.add(volume.getId());
        JsonArray volumeUuids=new JsonArray();
        for (Long volumeRef:volumeRefs) {
            VolumeVO backing=volumes.findById(volumeRef);
            if (backing!=null) volumeUuids.add(backing.getUuid());
        }
        if (protocol==StorageServiceInstance.Protocol.NFS && name.contains("NfsExport") && !name.startsWith("delete")) {
            JsonObject changes=intent.has("posixchanges")?intent.getAsJsonObject("posixchanges").deepCopy():new JsonObject();
            query.add("posixchanges",changes);
            JsonObject targetConfig=selectedFile==null?new JsonObject():StorageServiceConfigurationCoordinator.parsed(selectedFile.getConfigJson()).deepCopy();
            if (selectedFile==null && volume!=null) {
                String path=intent.has("path")?intent.get("path").getAsString():"/export/"+(intent.has("name")?intent.get("name").getAsString():"");
                if (path.matches("/export/[A-Za-z0-9_.-]+")) {
                    String mount="/srv/ablestack-storage/volumes/"+volume.getUuid();
                    targetConfig.addProperty("volumeMountPath",mount);
                    targetConfig.addProperty("backingPath",mount+path);
                }
            }
            JsonObject target=new JsonObject();target.addProperty("uuid",selectedFile==null?"NEW":selectedFile.getUuid());
            target.add("config",targetConfig);query.add("posixtarget",target);
        }
        if (StorageSmbParentInheritance.shareApi(name) && smbInheritanceObserver!=null) {
            JsonObject patch=smbInheritanceObserver.inspect(instance,selectedFile,intent);
            patch.entrySet().forEach(e->query.add(e.getKey(),e.getValue()));
        }
        if (StorageSmbParentInheritance.shareApi(name))
            StorageSmbCreationPolicy.query(selectedFile,intent).entrySet().forEach(e->query.add(e.getKey(),e.getValue()));
        if (query.has("smbcreationtarget")) query.addProperty("smboptionsonly", !intent.has("smbfullapply") && !intent.has("volumeid") && !intent.has("newvolume"));
        if(protocol==StorageServiceInstance.Protocol.SMB && (selectedFile!=null || name.equals("createStorageSmbShare"))) {
            boolean hasAcl=selectedFile!=null && !rules.listByResource(StorageServiceInstance.AccessResourceType.FILE_SHARE,selectedFile.getId()).isEmpty();
            List<StorageServiceProtocolVO> smbProtocols=protocols.listByInstanceIdAndProtocol(instance.getId(),StorageServiceInstance.Protocol.SMB);
            boolean smbEnabled=smbProtocols.isEmpty() || smbProtocols.stream().anyMatch(StorageServiceProtocolVO::isEnabled);
            JsonObject identityPath=pathQuery.deepCopy();
            if(query.has("inheritancetarget") && identityPath.has("pathtarget")) {
                JsonObject inherited=query.getAsJsonObject("inheritancetarget").getAsJsonObject("config");
                if(inherited.has("directoryPolicyUuid"))
                    identityPath.getAsJsonObject("pathtarget").getAsJsonObject("config").add("directoryPolicyUuid",inherited.get("directoryPolicyUuid"));
            }
            StorageSmbFileIdentity.query(selectedFile,intent,identityPath,hasAcl).entrySet().forEach(e->query.add(e.getKey(),e.getValue()));
            StorageSmbClientAccessPolicy.query(selectedFile,intent,hasAcl && smbEnabled).entrySet().forEach(e->query.add(e.getKey(),e.getValue()));
            if(!smbEnabled && query.has("fileidentitytarget")) {
                query.getAsJsonObject("fileidentitytarget").addProperty("publicationRequired",false);
                query.getAsJsonObject("fileidentitytarget").addProperty("verifyCurrent",false);
            }
        }
        for(Map.Entry<String,JsonElement> entry:pathQuery.entrySet()) query.add(entry.getKey(),entry.getValue());
        if(pathQuery.has("pathtarget") && query.has("posixtarget"))
            query.add("posixtarget",pathQuery.get("pathtarget"));
        if (protocol == StorageServiceInstance.Protocol.SMB) {
            JsonObject parentTarget = smbParentTarget(name, intent, selectedFile, pathVolume, ref, pathQuery);
            if (parentTarget != null) query.add("smbparenttarget", parentTarget);
        }
        JsonObject nfsClient=StorageNfsClientPolicy.query(name,intent,selectedFile,
                name.equals("createStorageNfsAcl") || !StorageNfsClientPolicy.aclApi(name)?null:rule(ref));
        if(nfsClient!=null)query.add("nfsclientpolicy",nfsClient);
        query.add("volumeuuids",volumeUuids);
        query.add("resourceids",ids); query.addProperty("resourcecount",refs.size());
        String identityDigest = "";
        if ("updateStorageNfsIdentityMapping".equals(name)) {
            List<StorageServiceProtocolVO> nfsRows = protocols.listByInstanceIdAndProtocol(instance.getId(), protocol);
            StorageNfsIdentityMapping.policy(nfsRows);
            if (nfsRows.stream().noneMatch(StorageServiceProtocolVO::isEnabled)) throw new InvalidParameterValueException("NFS_ENABLED_REQUIRED");
            JsonArray vector = new JsonArray();
            nfsRows.stream().sorted(java.util.Comparator.comparing(StorageServiceProtocolVO::getUuid)).forEach(row -> {
                JsonObject item = new JsonObject(); item.addProperty("id", row.getUuid());
                item.addProperty("enabled", row.isEnabled()); item.addProperty("ip", row.getListenIp()); item.addProperty("port", row.getPort());
                item.add("config", StorageNfsIdentityMapping.config(row.getConfigJson())); vector.add(item);
            });
            identityDigest = "\nNFS_IDENTITY:" + StorageNfsIdentityMapping.valid(intent.get("idmappingmode").getAsString()) + ":" + vector;
        }
        // Bind the acknowledgement to the actual endpoints and the requested change.
        // API clients and commandIntent need not insert JSON keys in the same order.
        if (smbEndpoint) {
            JsonArray listeners = new JsonArray();
            protocols.listByInstanceIdAndProtocol(instance.getId(), protocol).stream()
                    .sorted(java.util.Comparator.comparing(StorageServiceProtocolVO::getUuid)).forEach(row -> {
                JsonObject item = new JsonObject();
                item.addProperty("id", row.getUuid());
                item.addProperty("enabled", row.isEnabled());
                item.addProperty("listenip", row.getListenIp());
                item.addProperty("port", row.getPort());
                listeners.add(item);
            });
            identityDigest += "\nSMB_LISTENERS:" + listeners;
        }
        if(query.has("nfsclientpolicy"))identityDigest += "\nNFS_CLIENT_POLICY:"+query.get("nfsclientpolicy");
        if(query.has("smbclientaccess"))identityDigest += "\nSMB_CLIENT_ACCESS:"+query.get("smbclientaccess");
        query.addProperty("resourcesdigest",org.apache.commons.codec.digest.DigestUtils.sha256Hex(String.join("\n",refs) +
                (smbEndpoint ? "\nSMB_ENDPOINT:" + new Gson().toJson(new java.util.TreeMap<>(intent.asMap())) : "") + identityDigest + (query.has("smbcreation") ? "\nSMB_CREATION:"+query.get("smbcreation") : "") + (query.has("smbinheritance") ? "\\nSMB_INHERITANCE:"+query.get("smbinheritance") : "")));
        query.addProperty("ackrequired",(protocol==StorageServiceInstance.Protocol.NFS || protocol==StorageServiceInstance.Protocol.SMB) && (!refs.isEmpty() || query.has("posixchanges") && query.getAsJsonObject("posixchanges").size()>0));
        if (instance.getVmId()==null) throw new InvalidParameterValueException("SystemVM is unavailable");
        JsonObject report;
        try {
            if (owner==null) {
                StorageServiceGuestCommandResult caps=guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                    "configuration capability show","{}",20,Collections.emptySet()));
                JsonObject capability=StorageServiceConfigurationCoordinator.parsed(caps==null?null:caps.getResultJson());
                if (caps==null || !caps.isSuccess() || !capability.has("configurationPreflightVersion") || capability.get("configurationPreflightVersion").getAsInt()!=1)
                    throw new CloudRuntimeException("PREFLIGHT_CAPABILITY_REQUIRED");
                if (protocol==StorageServiceInstance.Protocol.NFS && (!capability.has("nfsPosixIntentVersion") || capability.get("nfsPosixIntentVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("NFS_POSIX_CAPABILITY_REQUIRED");
                if ("updateStorageNfsIdentityMapping".equals(name)
                        && (!capability.has("nfsIdentityMappingVersion") || capability.get("nfsIdentityMappingVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("NFS_IDENTITY_CAPABILITY_REQUIRED");
                if (smbEndpoint && (!capability.has("smbListenerProfilesVersion") || capability.get("smbListenerProfilesVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("SMB_LISTENER_CAPABILITY_REQUIRED");
                if(query.has("fileidentitytarget")) StorageSmbFileIdentity.requireCapability(capability);
                if(query.has("smbclientaccesstarget") || protocol==StorageServiceInstance.Protocol.SMB && fs.stream().anyMatch(row->StorageSmbClientAccessPolicy.restricted(StorageDirectoryPolicies.parsed(row.getConfigJson()))))StorageSmbClientAccessPolicy.requireCapability(capability);
                if(query.has("pathtarget")) StorageFileSharePaths.requireCapability(capability);
                if (query.has("smbparenttarget") && query.getAsJsonObject("smbparenttarget").has("config")
                        && StorageFileSharePaths.bound(query.getAsJsonObject("smbparenttarget").getAsJsonObject("config"))
                        && (!capability.has("smbRuntimeBindingTraversalVersion") || capability.get("smbRuntimeBindingTraversalVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("SMB_RUNTIME_BINDING_CAPABILITY_REQUIRED");
                if (query.has("smbcreation")) {
                    if (!capability.has("smbCreationPolicyVersion") || capability.get("smbCreationPolicyVersion").getAsInt()!=1)
                        throw new CloudRuntimeException("SMB_CREATION_POLICY_CAPABILITY_REQUIRED");
                    if (!capability.has("smbCreationPolicyProtectionVersion") || capability.get("smbCreationPolicyProtectionVersion").getAsInt()!=1)
                        throw new CloudRuntimeException("SMB_CREATION_POLICY_PROTECTION_REQUIRED");
                }
                if (query.has("smbinheritance") && query.getAsJsonObject("smbinheritance").get("inheritOwner").getAsBoolean()) {
                    if (!capability.has("smbParentInheritanceVersion") || capability.get("smbParentInheritanceVersion").getAsInt()!=1)
                        throw new CloudRuntimeException("SMB_PARENT_INHERITANCE_CAPABILITY_REQUIRED");
                    if (!capability.has("smbParentInheritanceProtectionVersion") || capability.get("smbParentInheritanceProtectionVersion").getAsInt()!=1)
                        throw new CloudRuntimeException("SMB_PARENT_INHERITANCE_PROTECTION_REQUIRED");
                }
            }
            StorageServiceGuestCommandResult wire=guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                "configuration preflight show",query.toString(),20,Collections.emptySet()));
            report=StorageServiceConfigurationCoordinator.parsed(wire==null?null:wire.getResultJson());
            if (wire==null || !wire.isSuccess() || !report.has("checks") || !report.has("status")) throw new CloudRuntimeException("PREFLIGHT_OBSERVATION_UNAVAILABLE");
            if (query.has("smbparenttarget") && "READY".equals(report.get("status").getAsString())
                    && report.getAsJsonArray("checks").asList().stream().noneMatch(check -> check.getAsJsonObject()
                            .get("code").getAsString().startsWith("SMB_PARENT_TRAVERSAL_")))
                throw new CloudRuntimeException("SMB_PARENT_TRAVERSAL_UNAVAILABLE");
            if (query.has("smbparenttarget") && "READY".equals(report.get("status").getAsString())
                    && query.getAsJsonObject("smbparenttarget").has("config")
                    && StorageFileSharePaths.bound(query.getAsJsonObject("smbparenttarget").getAsJsonObject("config"))
                    && report.getAsJsonArray("checks").asList().stream().noneMatch(check -> Arrays.asList(
                            "SMB_PARENT_TRAVERSAL_OK", "SMB_PARENT_TRAVERSAL_PENDING_ACL")
                            .contains(check.getAsJsonObject().get("code").getAsString())))
                throw new CloudRuntimeException("SMB_PARENT_TRAVERSAL_UNAVAILABLE");
        } catch (CloudRuntimeException error) {
            report=new JsonObject(); report.addProperty("status","UNKNOWN");report.addProperty("revision",instance.getConfigurationRevision());
            report.addProperty("observedat",System.currentTimeMillis()/1000.0);report.addProperty("expiresat",System.currentTimeMillis()/1000.0);
            report.addProperty("fingerprint","");report.add("checks",new JsonArray());
            JsonObject failed=new JsonObject();failed.addProperty("code",Arrays.asList("SMB_RUNTIME_BINDING_CAPABILITY_REQUIRED", "SMB_PARENT_TRAVERSAL_UNAVAILABLE", "PREFLIGHT_CAPABILITY_REQUIRED", "SMB_LISTENER_CAPABILITY_REQUIRED", "NFS_POSIX_CAPABILITY_REQUIRED", "SMB_PARENT_INHERITANCE_CAPABILITY_REQUIRED", "SMB_PARENT_INHERITANCE_PROTECTION_REQUIRED", "SMB_CREATION_POLICY_CAPABILITY_REQUIRED", "SMB_CREATION_POLICY_PROTECTION_REQUIRED").contains(error.getMessage()) ? error.getMessage() : "RESOURCE_OBSERVATION_UNAVAILABLE");
            failed.addProperty("blocking",true);failed.addProperty("severity","ERROR");report.getAsJsonArray("checks").add(failed);
        }
        if (instance.getActiveConfigurationOperationId()!=null && !Objects.equals(owner,instance.getActiveConfigurationOperationId()))
            block(report,"CONFIGURATION_WRITER_ACTIVE");
        if (runtimeWriting(upgrades.findActiveByInstanceId(instance.getId()))) block(report,"RUNTIME_WRITER_ACTIVE");
        if (smbEndpoint) {
            try { smbListenerValidation.accept(instance, intent); }
            catch (InvalidParameterValueException error) { block(report, error.getMessage()); }
        }
        if (protocol == StorageServiceInstance.Protocol.SMB && report.has("impact")) {
            JsonObject impact = report.getAsJsonObject("impact");
            impact.addProperty("existingsharecount", fs.size());
            if (smbEndpoint) {
                impact.add("requestedendpoint", query.get("smbendpoint").deepCopy());
                impact.addProperty("smbaction", "LISTENER_CHANGE");
            } else if ("createStorageSmbShare".equals(name)) {
                impact.addProperty("smbaction", "ADD_SHARE");
            }
        }
        report.add("intent", query);
        if(selectedFile!=null && directoryRemovalGuard!=null
                && Arrays.asList("deleteStorageNfsExport","deleteStorageSmbShare").contains(name)) {
            try { directoryRemovalGuard.accept(instance,selectedFile); }
            catch(InvalidParameterValueException protectedPath) { block(report,protectedPath.getMessage()); }
        }
        return report;
    }
    static void block(JsonObject report,String code) {
        report.addProperty("status","BLOCKED");JsonObject c=new JsonObject();c.addProperty("code",code);c.addProperty("blocking",true);
        c.addProperty("severity","ERROR");report.getAsJsonArray("checks").add(c);
    }
    static void requireReady(JsonObject report,String ack) {
        if (!"READY".equals(report.get("status").getAsString()) || report.getAsJsonArray("checks").asList().stream()
                .anyMatch(c -> c.isJsonObject() && c.getAsJsonObject().has("blocking") && c.getAsJsonObject().get("blocking").getAsBoolean())) throw new Rejected(report);
        if (report.has("impact") && report.getAsJsonObject("impact").get("ackrequired").getAsBoolean()
                && (!report.has("fingerprint") || !Objects.equals(ack,report.get("fingerprint").getAsString()))) {
            block(report,"IMPACT_ACK_REQUIRED");throw new Rejected(report);
        }
    }
    static final class Rejected extends CloudRuntimeException {
        final JsonObject report;
        Rejected(JsonObject value) {super("CONFIGURATION_PREFLIGHT_BLOCKED");report=value;}
    }
}
