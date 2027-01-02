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

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.nio.charset.StandardCharsets;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.cloudstack.api.Parameter;
import org.apache.cloudstack.api.command.user.storage.dataservice.BaseStorageServiceConfigurationCmd;
import org.apache.cloudstack.api.command.user.storage.dataservice.BaseStorageSmbServiceNameCmd;
import org.apache.cloudstack.storage.dataservice.dao.StorageAccessRuleDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageBlockTargetDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageFileShareDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageServiceConfigurationOperationDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageServiceInstanceDao;
import org.apache.cloudstack.storage.dataservice.dao.StorageServiceProtocolDao;
import com.cloud.utils.db.Transaction;
import com.cloud.utils.exception.CloudRuntimeException;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Short SQL reservation/commit; no transaction spans a guest RPC. */
final class StorageServiceConfigurationCoordinator {
    private static final Gson JSON = new Gson();
    private final StorageServiceInstanceDao instances;
    private final StorageServiceConfigurationOperationDao operations;
    private final StorageServiceProtocolDao protocols;
    private final StorageFileShareDao shares;
    private final StorageBlockTargetDao targets;
    private final StorageAccessRuleDao rules;
    private final StorageServiceGuestCommandDispatcher guest;
    private final StorageServiceConfigurationPreflight preflight;
    private final org.apache.cloudstack.storage.dataservice.dao.StorageServiceRuntimeUpgradeDao upgrades;

    StorageServiceConfigurationCoordinator(final StorageServiceInstanceDao instances,
            final StorageServiceConfigurationOperationDao operations, final StorageServiceProtocolDao protocols,
            final StorageFileShareDao shares, final StorageBlockTargetDao targets, final StorageAccessRuleDao rules,
            final StorageServiceGuestCommandDispatcher guest, final StorageServiceConfigurationPreflight preflight,
            final org.apache.cloudstack.storage.dataservice.dao.StorageServiceRuntimeUpgradeDao upgrades) {
        this.instances = instances; this.operations = operations; this.protocols = protocols; this.shares = shares;
        this.targets = targets; this.rules = rules; this.guest = guest; this.preflight = preflight; this.upgrades = upgrades;
    }

    private org.apache.cloudstack.storage.dataservice.dao.StorageDirectoryPolicyDao directoryPolicies;
    StorageServiceConfigurationCoordinator withDirectoryPolicies(
            org.apache.cloudstack.storage.dataservice.dao.StorageDirectoryPolicyDao dao) {
        directoryPolicies=dao; return this;
    }
    private org.apache.cloudstack.storage.dataservice.dao.StorageIdentityDomainDao adDomains;
    StorageServiceConfigurationCoordinator withAdDomains(org.apache.cloudstack.storage.dataservice.dao.StorageIdentityDomainDao dao) {
        adDomains = dao; return this;
    }

    private org.apache.cloudstack.storage.dataservice.dao.StorageSmbServiceNameDao smbNames;
    StorageServiceConfigurationCoordinator withSmbServiceNames(org.apache.cloudstack.storage.dataservice.dao.StorageSmbServiceNameDao dao){
        smbNames=dao;return this;
    }

    <T> T execute(final BaseStorageServiceConfigurationCmd cmd, final StorageServiceInstanceVO instance,
            final StorageServiceInstance.Protocol protocol, final Class<T> responseType, final Supplier<T> candidate,
            final Consumer<StorageServiceConfigurationPlan> context, final Runnable baselineBuilder, final String vmUuid) {
        return execute(cmd, instance, protocol, responseType, candidate, context, baselineBuilder, vmUuid, null);
    }

    <T> T execute(final BaseStorageServiceConfigurationCmd cmd, final StorageServiceInstanceVO instance,
            final StorageServiceInstance.Protocol protocol, final Class<T> responseType, final Supplier<T> candidate,
            final Consumer<StorageServiceConfigurationPlan> context, final Runnable baselineBuilder, final String vmUuid,
            final java.util.function.Function<StorageServiceInstanceVO, JsonObject> restorePreparation) {
        final boolean restoring = restorePreparation != null;
        final String requestId = cmd.getConfigurationRequestId(), hash = requestHash(cmd);
        final boolean[] created = {false};
        final StorageServiceConfigurationOperationVO op = Transaction.execute((com.cloud.utils.db.TransactionCallback<StorageServiceConfigurationOperationVO>) status -> {
            StorageServiceInstanceVO locked = instances.lockRow(instance.getId(), true);
            StorageServiceConfigurationOperationVO existing = operations.findByRequest(instance.getId(), requestId);
            if (existing != null) {
                if (!hash.equals(existing.getRequestHash())) throw new CloudRuntimeException("requestid conflicts with the accepted public configuration");
                return existing;
            }
            if (adDomains != null) {
                StorageIdentityDomainVO domain = adDomains.findByInstanceId(instance.getId());
                JsonObject config = parsed(domain == null ? null : domain.getConfigJson());
                if (config.has("adJoin") && config.get("adJoin").isJsonObject()) {
                    JsonObject ad = config.getAsJsonObject("adJoin");
                    if (ad.has("state") && Arrays.asList("RUNNING", "RECOVERY_REQUIRED").contains(ad.get("state").getAsString()))
                        throw new CloudRuntimeException("AD_DOMAIN_RECOVERY_REQUIRED");
                }
            }
            if (StorageServiceConfigurationPreflight.runtimeWriting(upgrades.findActiveByInstanceId(instance.getId())))
                throw new CloudRuntimeException("RUNTIME_WRITER_ACTIVE");
            if (locked.getActiveLifecycleOperationUuid() != null) throw new CloudRuntimeException("SHAREDFS_DELETION_ACTIVE");
            if (locked.getActiveConfigurationOperationId() != null) {
                StorageServiceConfigurationOperationVO active = operations.findById(locked.getActiveConfigurationOperationId());
                throw new CloudRuntimeException("CONFIGURATION_WRITER_ACTIVE " + operationStatus(active, instance.getId()));
            }
            if (!Objects.equals(locked.getVmId(), instance.getVmId())) throw new CloudRuntimeException("CONFIGURATION_VM_CHANGED");
            if (restoring && (locked.getVmId() == null || cmd.getExpectedRevision() == null)) {
                throw new CloudRuntimeException("RESTORE_TARGET_VM_REQUIRED");
            }
            if (cmd.getExpectedRevision() != null && cmd.getExpectedRevision() != locked.getConfigurationRevision())
                throw new CloudRuntimeException("Configuration revision changed; update the form before submitting");
            StorageServiceConfigurationOperationVO value = new StorageServiceConfigurationOperationVO();
            value.setInstanceId(instance.getId()); value.setAccountId(instance.getAccountId()); value.setDomainId(instance.getDomainId());
            value.setRequestId(requestId); value.setRequestHash(hash); value.setProtocol(restoring ? "ALL" : protocol.name());
            value.setResourceType(restoring ? "StorageConfigRestore" : resourceType(cmd)); value.setAction(restoring ? "RESTORE" : action(cmd));
            value.setBaseRevision(locked.getConfigurationRevision()); value.setTargetRevision(locked.getConfigurationRevision() + 1);
            if (cmd.getJob() instanceof org.apache.cloudstack.api.InternalIdentity) value.setJobId(((org.apache.cloudstack.api.InternalIdentity)cmd.getJob()).getId());
            value.setState("PENDING"); value.setPhase("PREPARING");
            value = operations.persist(value); created[0] = true;
            locked.setActiveConfigurationOperationId(value.getId()); instances.update(locked.getId(), locked);
            return value;
        });
        if (!created[0]) return replay(op, responseType);
        StorageServiceConfigurationPlan plan = null;
        try {
            // A version gate precedes candidate preparation and any guest/configuration mutation.
            if (instance.getVmId() != null) {
                JsonObject capability = rpc(instance, "configuration capability show", new JsonObject());
                if (restoring && (!capability.has("configurationRestoreReceiptsVersion")
                        || capability.get("configurationRestoreReceiptsVersion").getAsInt() != 1))
                    throw new CloudRuntimeException("RESTORE_CAPABILITY_REQUIRED");
                if (!restoring && protocol == StorageServiceInstance.Protocol.NFS && (!capability.has("nfsPosixIntentVersion") || capability.get("nfsPosixIntentVersion").getAsInt() != 1))
                    throw new CloudRuntimeException("NFS_POSIX_CAPABILITY_REQUIRED");
                if (smbEndpointCommand(cmd) && (!capability.has("smbListenerProfilesVersion") || capability.get("smbListenerProfilesVersion").getAsInt() != 1))
                    throw new CloudRuntimeException("SMB_LISTENER_CAPABILITY_REQUIRED");
                if (!capability.has("configurationPreflightVersion") || capability.get("configurationPreflightVersion").getAsInt()!=1)
                    throw new CloudRuntimeException("PREFLIGHT_CAPABILITY_REQUIRED");
                if (!capability.has("configurationTransactionVersion") || capability.get("configurationTransactionVersion").getAsInt() != 1)
                    throw new CloudRuntimeException("SharedFS configuration transaction module v1 is required on the System VM");
                if(StorageSmbFileIdentity.fields(publicRequest(cmd)).size()>0 ||
                        protocol==StorageServiceInstance.Protocol.SMB && StorageFileSharePaths.all(instance.getId(),shares).stream()
                        .anyMatch(r->StorageSmbFileIdentity.fixed(StorageDirectoryPolicies.parsed(r.getConfigJson()))))
                    StorageSmbFileIdentity.requireCapability(capability);
                if(StorageSmbServiceNames.command(cmd) && (!capability.has("smbAdServiceNamesVersion") || capability.get("smbAdServiceNamesVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("SMB_NAME_CAPABILITY_REQUIRED");
                StorageNfsPosix.requireDeferredCapability(cmd, capability);
                StorageSmbCreationPolicy.requireCapability(cmd, capability);
                if(protocol==StorageServiceInstance.Protocol.SMB && directoryPolicies!=null
                        && directoryPolicies.listByInstanceId(instance.getId()).stream()
                            .anyMatch(p->parsed(p.getMetadataJson()).has("aclPolicyVersion"))
                        && (!capability.has("directoryAclReceiptsVersion") || capability.get("directoryAclReceiptsVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("DIRECTORY_ACL_RECEIPTS_CAPABILITY_REQUIRED");
                if(StorageSmbClientAccessPolicy.fields(publicRequest(cmd)).size()>0 || protocol==StorageServiceInstance.Protocol.SMB &&
                        StorageFileSharePaths.all(instance.getId(),shares).stream().anyMatch(r->StorageSmbClientAccessPolicy.restricted(StorageDirectoryPolicies.parsed(r.getConfigJson()))))
                    StorageSmbClientAccessPolicy.requireCapability(capability);
                if((protocol==StorageServiceInstance.Protocol.NFS || protocol==StorageServiceInstance.Protocol.SMB)
                        && (publicRequest(cmd).get("relativepath")!=null || StorageFileSharePaths.all(instance.getId(),shares).stream().anyMatch(r->StorageFileSharePaths.bound(StorageFileSharePaths.config(r.getConfigJson())))))
                    StorageFileSharePaths.requireCapability(capability);
                if (StorageDirectoryPolicies.command(cmd) && (!capability.has("sharedDirectoryPolicyVersion")
                        || capability.get("sharedDirectoryPolicyVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("DIRECTORY_POLICY_CAPABILITY_REQUIRED");
                if ((publicRequest(cmd).get("aclchanges") != null || cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.DeleteStorageDirectoryPolicyCmd)
                        && (!capability.has("sharedDirectoryPolicyAclVersion") || capability.get("sharedDirectoryPolicyAclVersion").getAsInt()!=1))
                    throw new CloudRuntimeException("DIRECTORY_ACL_CAPABILITY_REQUIRED");
                if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.UpdateStorageNfsIdentityMappingCmd
                        && (!capability.has("nfsIdentityMappingVersion") || capability.get("nfsIdentityMappingVersion").getAsInt() != 1))
                    throw new CloudRuntimeException("NFS_IDENTITY_CAPABILITY_REQUIRED");
                for (StorageServiceConfigurationOperationVO previous : operations.listByInstance(instance.getId())) {
                    if ("COMMITTED".equals(previous.getState()) && previous.getTargetRevision() == op.getBaseRevision()) {
                        // Recover a lost metadata ACK using the authoritative committed SQL revision.
                        rpc(instance, "configuration operation commit", identity(previous, instance));
                        break;
                    }
                }
            }
            JsonObject accepted = new JsonObject();
            accepted.add("publicRequest", JSON.toJsonTree(publicRequest(cmd)));
            op.setCandidateSnapshot(accepted.toString()); save(op);
            StorageServiceInstanceVO current = instances.findById(instance.getId());
            JsonObject restoreEnvelope = restoring ? restorePreparation.apply(current) : null;
            JsonObject report = restoring ? new JsonObject()
                    : preflight.observe(current, StorageServiceConfigurationPreflight.commandIntent(cmd), op.getId());
            if (!restoring) {
                StorageServiceConfigurationPreflight.requireReady(report, cmd.getImpactAck());
                op.setGuestObservationJson(report.toString());
                save(op);
            }
            plan = new StorageServiceConfigurationPlan(instance.getId(), protocols, shares, targets, rules,
                    snapshot -> { op.setCandidateSnapshot(snapshot); save(op); });
            plan.directoryPolicies(directoryPolicies);
            if(StorageSmbServiceNames.command(cmd))plan.smbServiceNames(smbNames);
            plan.directoryReport = report;
            plan.operationUuid = op.getUuid();
            plan.targetRevision = op.getTargetRevision();
            op.setResourceUuid(plan.resourceUuid(cmd.getClass().getSimpleName(), publicRequest(cmd)));
            op.setBeforeSnapshot(plan.snapshot()); op.setState("RUNNING"); op.setPhase("VALIDATING"); save(op);
            context.accept(plan);
            plan.baseline(true); baselineBuilder.run();
            JsonObject beforeCommands = commandJson(plan.commands);
            plan.reset(); plan.baseline(false);
            T response = candidate.get();
            JsonElement publicResult = JSON.toJsonTree(response, responseType);
            if (publicResult.isJsonObject() && publicResult.getAsJsonObject().has("id")) op.setResourceUuid(publicResult.getAsJsonObject().get("id").getAsString());
            plan.validateNaturalKeys();
            JsonObject snapshot = new JsonObject();
            snapshot.add("tables", JsonParser.parseString(plan.snapshot()));
            if(StorageSmbServiceNames.command(cmd))snapshot.add("smbServiceNameCommand",plan.commands.get(StorageSmbServiceNames.OPERATION));
            if(StorageSmbServiceNames.command(cmd) && report.has("namespreview"))snapshot.add("smbServiceNameBefore",report.get("namespreview"));
            snapshot.addProperty("onlineSmbOptions",StorageSmbCreationPolicy.optionsOnly(cmd));
            snapshot.addProperty("onlineSmbClientAccess",StorageSmbClientAccessPolicy.only(cmd));
            snapshot.add("response", JSON.toJsonTree(response, responseType));
            snapshot.add("publicRequest", JSON.toJsonTree(publicRequest(cmd)));
            snapshot.add("networkChanges", JSON.toJsonTree(plan.networkChanges));
            if (restoring) {
                JsonObject proof = new JsonObject();
                proof.add("digest", restoreEnvelope.get("restorePlanDigest"));
                proof.add("bootId", restoreEnvelope.get("restoreBootId"));
                proof.add("commands", JSON.toJsonTree(plan.commands.keySet()));
                if (restoreEnvelope.has("restoreDirectoryBindings")) {
                    JsonArray policyIds = new JsonArray();
                    java.util.stream.StreamSupport.stream(restoreEnvelope.getAsJsonArray("restoreDirectoryBindings").spliterator(), false)
                            .map(binding -> binding.getAsJsonObject().get("targetUuid").getAsString())
                            .sorted().forEach(policyIds::add);
                    if (!policyIds.isEmpty()) {
                        proof.add("directoryPolicies", policyIds);
                    }
                }
                snapshot.add("restoreProof", proof);
            }
            op.setCandidateSnapshot(JSON.toJson(snapshot)); StorageServiceConfigurationPlan.bounded(op.getCandidateSnapshot()); save(op);
            context.accept(null);
            if (instance.getVmId() == null) {
                commit(instance, op, plan); return response;
            }
            JsonObject payload = identity(op, instance);
            if (vmUuid != null) payload.addProperty("vmUuid", vmUuid);
            payload.add("before", beforeCommands); payload.add("candidate", commandJson(plan.commands));
            if (restoring) {
                if (plan.commands.isEmpty() || !beforeCommands.keySet().equals(plan.commands.keySet())) {
                    throw new CloudRuntimeException("RESTORE_COMMAND_SCOPE_INVALID");
                }
                restoreEnvelope.entrySet().forEach(entry -> payload.add(entry.getKey(), entry.getValue()));
                int bytes = payload.toString().getBytes(StandardCharsets.UTF_8).length;
                for (JsonElement admission : payload.getAsJsonObject("restoreAdmission").asMap().values()) {
                    admission.getAsJsonObject().addProperty("requestbytes", bytes);
                }
                payload.add("executionProfile", parsed("{\"observationseconds\":600,\"softdeadlineseconds\":300}"));
            } else {
                if (StorageSmbCreationPolicy.optionsOnly(cmd)) payload.addProperty("onlineSmbOptions", true);
                if (StorageSmbClientAccessPolicy.only(cmd)) payload.addProperty("onlineSmbClientAccess", true);
                if (!StorageDirectoryPolicies.command(cmd) && protocol == StorageServiceInstance.Protocol.NFS && payload.getAsJsonObject("candidate").has("nfs export apply")) {
                    JsonObject nfs = payload.getAsJsonObject("candidate").getAsJsonObject("nfs export apply");
                    nfs.addProperty("configurationOperationId", op.getUuid());
                    nfs.add("posixIntent", StorageNfsPosix.intent(cmd, op, report));
                }
                if (StorageNfsClientPolicy.online(report)) payload.addProperty("requireNfsClientPolicy",true);
                JsonObject admission = report.getAsJsonObject("intent").deepCopy();
                if (StorageSmbServiceNames.command(cmd) || StorageNfsClientPolicy.online(report) || StorageSmbClientAccessPolicy.only(cmd) || StorageSmbCreationPolicy.optionsOnly(cmd) || admission.has("pathtarget") || admission.has("fileidentitytarget") || admission.has("smblistenerchange")) admission.add("expectedFingerprint", report.get("fingerprint"));
                admission.addProperty("requestbytes", payload.toString().getBytes(StandardCharsets.UTF_8).length);
                payload.add("preflight", admission); payload.add("executionProfile", report.getAsJsonObject("profile"));
            }
            if(StorageSmbServiceNames.command(cmd)){
                BaseStorageSmbServiceNameCmd names=(BaseStorageSmbServiceNameCmd)cmd;
                JsonObject secret=new JsonObject(),auth=new JsonObject();
                auth.addProperty("username",names.getUsername());auth.addProperty("password",names.getPassword());
                secret.add("smbAd",auth);payload.add("secrets",secret);
            }
            op.setPhase("APPLYING"); save(op);
            StorageServiceGuestCommandResult result = guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                    "configuration operation apply", JSON.toJson(payload), 20,
                    new HashSet<>(Arrays.asList("password", "secrets", "chapSecret", "mutualChapSecret", "dhChapKey", "dhChapCtrlKey"))));
            JsonObject observation = dispatchObservation(op, instance, result);
            observation = observeUntilDecision(instance, op, observation,
                    restoring ? 600 : report.getAsJsonObject("profile").get("observationseconds").getAsInt());
            if (!matches(op, observation)) {
                op.setPhase("OBSERVING"); op.setState("RECOVERY_REQUIRED"); op.setGuestObservationJson("{\"code\":\"RESPONSE_UNCONFIRMED\"}"); save(op);
                throw new CloudRuntimeException("Configuration response is unconfirmed; observe operation " + op.getUuid() + " before recovery");
            }
            op.setGuestObservationJson(JSON.toJson(observation));
            if (observation.has("originalfailure")) op.setOriginalFailureJson(JSON.toJson(observation.get("originalfailure")));
            if (observation.has("rollback")) op.setRollbackResultJson(JSON.toJson(observation.get("rollback")));
            String state = observation.has("state") ? observation.get("state").getAsString() : "RECOVERY_REQUIRED";
            if ("VERIFIED".equals(state)) {
                requireRestoreVerification(parsed(op.getCandidateSnapshot()), observation);
                if (smbEndpointCommand(cmd)) {
                    commitSmbListeners(instance, op, plan);
                    return response;
                }
                commit(instance, op, plan);
                try { rpc(instance, "configuration operation commit", identity(op, instance)); }
                catch (RuntimeException e) { /* DB commit is authoritative; never roll back an acknowledged SQL revision. */ }
                if(StorageSmbServiceNames.command(cmd) || observation.has("pathbindings"))return JSON.fromJson(parsed(op.getCandidateSnapshot()).get("response"),responseType);
                return response;
            }
            if ("ROLLED_BACK".equals(state)) {
                plan.discardReservations(); finish(op, "ROLLED_BACK", true);
            } else { op.setState("RECOVERY_REQUIRED"); op.setPhase("OBSERVING"); save(op); }
            throw new CloudRuntimeException("Configuration " + op.getUuid() + " ended as " + op.getState() + "; inspect the preserved failure and rollback result");
        } catch (RuntimeException error) {
            if ("PENDING".equals(op.getState()) || "VALIDATING".equals(op.getPhase())) {
                if (op.getOriginalFailureJson() == null || op.getOriginalFailureJson().isBlank()) {
                if (error instanceof StorageServiceConfigurationValidationException) {
                    op.setOriginalFailureJson(((StorageServiceConfigurationValidationException)error).diagnostic().toString());
                } else if (error instanceof StorageServiceConfigurationPreflight.Rejected) {
                    JsonObject denied = ((StorageServiceConfigurationPreflight.Rejected)error).report;
                    op.setGuestObservationJson(denied.toString());
                    JsonObject failure = new JsonObject(); failure.addProperty("phase","PREFLIGHT");
                    failure.addProperty("code",denied.getAsJsonArray("checks").asList().stream().filter(JsonElement::isJsonObject).map(JsonElement::getAsJsonObject)
                        .filter(c -> c.has("blocking") && c.get("blocking").getAsBoolean()).map(c -> c.has("code") ? c.get("code").getAsString() : "RESOURCE_OBSERVATION_UNAVAILABLE")
                        .findFirst().orElse("RESOURCE_OBSERVATION_UNAVAILABLE"));
                    op.setOriginalFailureJson(failure.toString());
                } else if (error instanceof StorageDirectoryPolicies.ObservationFailure) {
                    op.setOriginalFailureJson(((StorageDirectoryPolicies.ObservationFailure) error).diagnostic().toString());
                } else op.setOriginalFailureJson("{\"code\":\"PREPARATION_REJECTED\",\"phase\":\"VALIDATING\",\"type\":\"" + error.getClass().getSimpleName() + "\"}");
                }
                op.setRollbackResultJson("{\"state\":\"NOT_NEEDED\"}");
                if (plan != null) plan.discardReservations(); finish(op, "ROLLED_BACK", true);
            } else if ("RUNNING".equals(op.getState())) {
                // An RPC/SQL exception can be ambiguous. Keep reservation; a read never starts compensation.
                op.setState("RECOVERY_REQUIRED"); op.setPhase("OBSERVING"); save(op);
            }
            throw error;
        } finally { context.accept(null); }
    }

    // A PENDING operation has not reached the durable transition to VALIDATING.
    // Only the explicit resume action can retire this reservation. A read never releases it.
    private org.apache.cloudstack.framework.jobs.dao.AsyncJobDao recoveryJobs;

    StorageServiceConfigurationCoordinator withRecoveryJobs(org.apache.cloudstack.framework.jobs.dao.AsyncJobDao jobs) {
        recoveryJobs = jobs;
        return this;
    }

    boolean dispatchSettled(StorageServiceConfigurationOperationVO op, Date checkpoint) {
        if (checkpoint == null || recoveryJobs == null || op.getJobId() == null) return false;
        org.apache.cloudstack.framework.jobs.impl.AsyncJobVO job = recoveryJobs.findByIdIncludingRemoved(op.getJobId());
        if (job != null) {
            return job.getStatus() == org.apache.cloudstack.framework.jobs.AsyncJob.Status.FAILED
                    || job.getStatus() == org.apache.cloudstack.framework.jobs.AsyncJob.Status.SUCCEEDED;
        }
        // A purged job alone is not evidence. Retain the legacy age fence for missing rows.
        return checkpoint.getTime() < java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime();
    }

    boolean unstartedReservation(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op, JsonObject observed) {
        return op != null && instance.getVmId() != null && instance.getId() == op.getInstanceId()
                && dispatchSettled(op, op.getCreated())
                && (("CREATE".equals(op.getAction()) && Arrays.asList("CreateStorageNfsExportCmd",
                        "CreateStorageNvmeOfSubsystemCmd", "CreateStorageNvmeOfNamespaceCmd").contains(op.getResourceType()))
                    || ("DELETE".equals(op.getAction()) && "DeleteStorageNvmeOfSubsystemCmd".equals(op.getResourceType())
                        && "NVME_OF".equals(op.getProtocol()) && op.getTargetRevision() == op.getBaseRevision() + 1
                        && !observed.has("pathbindings") && !observed.has("originalfailure")))
                && Objects.equals(instance.getActiveConfigurationOperationId(), op.getId())
                && instance.getConfigurationRevision() == op.getBaseRevision()
                && "PENDING".equals(op.getState()) && "PREPARING".equals(op.getPhase())
                && op.getBeforeSnapshot() == null && op.getCompleted() == null
                && (op.getCandidateSnapshot() == null || parsed(op.getCandidateSnapshot()).keySet().equals(java.util.Collections.singleton("publicRequest")))
                && matches(op, observed) && new com.google.gson.JsonPrimitive("NOT_FOUND").equals(observed.get("state"))
                && new com.google.gson.JsonPrimitive(false).equals(observed.get("workerActive")) && !observed.has("execution");
    }

    // NOT_FOUND alone is insufficient. A settled operation from an earlier
    // process requires a second observation and the prior durable guest receipt.
    private static boolean firstIscsiListener(StorageServiceConfigurationOperationVO op) {
        return op.getBaseRevision() == 0 && op.getTargetRevision() == 1
                && "EnableStorageServiceProtocolCmd".equals(op.getResourceType())
                && "ISCSI".equals(op.getProtocol()) && "CREATE".equals(op.getAction())
                && op.getResourceUuid() != null && !op.getResourceUuid().isBlank();
    }

    // No prior receipt exists at revision zero. A missing journal alone is
    // insufficient: require a fresh, empty guest and an unused default port.
    private void verifyEmptyIscsi(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op) {
        if (operations.listByInstance(instance.getId()).stream().anyMatch(row -> row.getId() != op.getId()
                && !"ROLLED_BACK".equals(row.getState()))) {
            throw new CloudRuntimeException("INITIAL_CONFIGURATION_HISTORY_CONFLICT");
        }
        StorageServiceGuestCommandResult result = guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                "inventory", "{}", 20, java.util.Collections.emptySet()));
        if (result == null || !result.isSuccess()) throw new CloudRuntimeException("INITIAL_INVENTORY_UNAVAILABLE");
        JsonObject inventory = parsed(result.getResultJson());
        JsonObject targets = inventory.getAsJsonObject("iscsiTargets");
        JsonObject runtime = inventory.getAsJsonObject("iscsiRuntime");
        JsonObject metadata = inventory.getAsJsonObject("runtimeObservability").getAsJsonObject("iscsiTargets");
        java.time.Instant now = java.time.Instant.now();
        java.time.Instant observed = java.time.Instant.parse(metadata.get("observedAt").getAsString());
        if (!new com.google.gson.JsonPrimitive(true).equals(metadata.get("available"))
                || metadata.get("bootId").getAsString().isBlank() || observed.isBefore(now.minusSeconds(30))
                || observed.isBefore(op.getUpdated().toInstant()) || observed.isAfter(now.plusSeconds(5))
                || targets == null || targets.size() != 0
                || !new com.google.gson.JsonPrimitive(false).equals(runtime.get("listening"))
                || !new com.google.gson.JsonPrimitive(false).equals(runtime.getAsJsonObject("portStatus").get("3260"))) {
            throw new CloudRuntimeException("INITIAL_ISCSI_RUNTIME_NOT_EMPTY_OR_STALE");
        }
    }

    private static boolean reservedIscsiTarget(StorageServiceConfigurationOperationVO op) {
        return "CreateStorageIscsiTargetCmd".equals(op.getResourceType()) && "CREATE".equals(op.getAction())
                && "ISCSI".equals(op.getProtocol()) && op.getBaseRevision() > 0
                && op.getResourceUuid() != null && !op.getResourceUuid().isBlank();
    }

    boolean missingDispatch(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op, JsonObject observed) {
        boolean supported = ("DeleteStorageIscsiAclCmd".equals(op.getResourceType()) && "DELETE".equals(op.getAction()))
                || ("CreateStorageSmbShareCmd".equals(op.getResourceType()) && "CREATE".equals(op.getAction()));
        return (supported || firstIscsiListener(op) || reservedIscsiTarget(op)) && instance.getVmId() != null && instance.getId() == op.getInstanceId()
                && Objects.equals(instance.getActiveConfigurationOperationId(), op.getId())
                && instance.getConfigurationRevision() == op.getBaseRevision() && (op.getBaseRevision() > 0 || firstIscsiListener(op))
                && op.getTargetRevision() == op.getBaseRevision() + 1 && op.getCompleted() == null
                && dispatchSettled(op, op.getUpdated())
                && "RECOVERY_REQUIRED".equals(op.getState()) && "OBSERVING".equals(op.getPhase())
                && op.getBeforeSnapshot() != null && op.getCandidateSnapshot() != null
                && parsed(op.getCandidateSnapshot()).has("tables")
                && matches(op, observed) && new com.google.gson.JsonPrimitive("NOT_FOUND").equals(observed.get("state"))
                && new com.google.gson.JsonPrimitive(false).equals(observed.get("workerActive"))
                && !observed.has("execution") && !observed.has("pathbindings") && !observed.has("originalfailure");
    }

    private JsonObject journalRead(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op, String verb) {
        StorageServiceGuestCommandResult read = guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                "configuration operation " + verb, JSON.toJson(identity(op, instance)), 20, java.util.Collections.emptySet()));
        if (read == null || !read.isSuccess()) throw new CloudRuntimeException("JOURNAL_OBSERVATION_UNAVAILABLE");
        return parsed(read.getResultJson());
    }

    private void retireMissingDispatch(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op) {
        if (firstIscsiListener(op)) {
            verifyEmptyIscsi(instance, op);
        } else {
            StorageServiceConfigurationOperationVO prior = operations.listByInstance(instance.getId()).stream()
                    .filter(row -> "COMMITTED".equals(row.getState()) && row.getTargetRevision() == op.getBaseRevision())
                    .findFirst().orElseThrow(() -> new CloudRuntimeException("PREVIOUS_COMMIT_UNAVAILABLE"));
            // For an already COMMITTED receipt guest resume returns the terminal
            // record under the instance lock. Never resubmit the uncertain candidate.
            for (String verb : Arrays.asList("show", "resume")) {
                JsonObject receipt = journalRead(instance, prior, verb);
                if (!matches(prior, receipt) || !new com.google.gson.JsonPrimitive("COMMITTED").equals(receipt.get("state"))
                        || !new com.google.gson.JsonPrimitive(instance.getUuid()).equals(receipt.get("instanceUuid"))
                        || !receipt.has("targetRevision") || receipt.get("targetRevision").getAsLong() != op.getBaseRevision())
                    throw new CloudRuntimeException("PREVIOUS_COMMIT_MISMATCH");
            }
        }
        JsonObject observed = journalRead(instance, op, "show");
        Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            StorageServiceInstanceVO locked = instances.lockRow(instance.getId(), true);
            StorageServiceConfigurationOperationVO pending = operations.lockRow(op.getId(), true);
            if (!Objects.equals(locked.getVmId(), instance.getVmId()) || !missingDispatch(locked, pending, observed))
                throw new CloudRuntimeException("DISPATCH_STATE_CHANGED");
            StorageServiceConfigurationPlan plan = new StorageServiceConfigurationPlan(locked.getId(), protocols, shares, targets, rules, text -> { });
            plan.directoryPolicies(directoryPolicies);
            plan.restore(pending.getCandidateSnapshot(), pending.getBeforeSnapshot());
            if (firstIscsiListener(pending)) {
                plan.discardInitialIscsiListener(pending.getResourceUuid(), pending.getBeforeSnapshot());
            } else if (reservedIscsiTarget(pending)) {
                plan.discardUnstartedIscsiTarget(pending.getResourceUuid());
            } else {
                plan.discardUnappliedReservations("CREATE".equals(pending.getAction()));
            }
            pending.setOriginalFailureJson("{\"code\":\"PREPARATION_INTERRUPTED\",\"phase\":\"OBSERVING\",\"started\":false}");
            pending.setRollbackResultJson("{\"state\":\"NOT_NEEDED\"}");
            pending.setGuestObservationJson(observed.toString());
            pending.setState("ROLLED_BACK");
            pending.setPhase("COMPLETED");
            pending.setCompleted(new Date());
            save(pending);
            locked.setActiveConfigurationOperationId(null);
            instances.update(locked.getId(), locked);
            return true;
        });
    }

    private void retireUnstarted(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op) {
        StorageServiceGuestCommandResult read = guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(),
                "configuration operation show", JSON.toJson(identity(op, instance)), 20, java.util.Collections.emptySet()));
        if (read == null || !read.isSuccess()) throw new CloudRuntimeException("OBSERVATION_UNAVAILABLE");
        JsonObject observed = parsed(read.getResultJson());
        Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            StorageServiceInstanceVO locked = instances.lockRow(instance.getId(), true);
            StorageServiceConfigurationOperationVO pending = operations.lockRow(op.getId(), true);
            if (!Objects.equals(locked.getVmId(), instance.getVmId()) || !unstartedReservation(locked, pending, observed))
                throw new CloudRuntimeException("PREPARATION_STATE_CHANGED");
            pending.setOriginalFailureJson("{\"code\":\"PREPARATION_INTERRUPTED\",\"phase\":\"PREPARING\",\"started\":false}");
            pending.setRollbackResultJson("{\"state\":\"NOT_NEEDED\"}");
            pending.setGuestObservationJson(observed.toString());
            pending.setState("ROLLED_BACK");
            pending.setPhase("COMPLETED");
            pending.setCompleted(new Date());
            save(pending);
            locked.setActiveConfigurationOperationId(null);
            instances.update(locked.getId(), locked);
            return true;
        });
    }

    void resume(final StorageServiceInstanceVO instance, final StorageServiceConfigurationOperationVO op,
            final Consumer<StorageServiceConfigurationPlan> recoverDatabaseActions) {
        resume(instance,op,recoverDatabaseActions,null,null);
    }
    void resume(final StorageServiceInstanceVO instance, final StorageServiceConfigurationOperationVO op,
            final Consumer<StorageServiceConfigurationPlan> recoverDatabaseActions,String username,String password) {
        if ("COMMITTED".equals(op.getState()) || "ROLLED_BACK".equals(op.getState())) return;
        StorageServiceInstanceVO current = instances.findById(instance.getId());
        if (!Objects.equals(current.getActiveConfigurationOperationId(), op.getId()))
            throw new CloudRuntimeException("Configuration reservation does not belong to this operation");
        if ("PENDING".equals(op.getState()) && instance.getVmId() != null) {
            retireUnstarted(instance, op);
            return;
        }
        if (instance.getVmId() == null || op.getBeforeSnapshot() == null || op.getCandidateSnapshot() == null)
            throw new CloudRuntimeException("Configuration recovery requires the original System VM and durable candidate");
        if (smbEndpointOperation(op) && current.getConfigurationRevision() == op.getTargetRevision()) {
            finalizeSmbListeners(instance, op);
            return;
        }
        JsonObject observation = rpc(instance, "configuration operation show", identity(op, instance));
        if (!matches(op, observation)) throw new CloudRuntimeException("Guest configuration identity is unconfirmed");
        if (missingDispatch(instance, op, observation)) {
            retireMissingDispatch(instance, op);
            return;
        }
        String state = observation.has("state") ? observation.get("state").getAsString() : "UNKNOWN";
        if (!Arrays.asList("VERIFIED", "COMMITTED", "ROLLED_BACK").contains(state)
                || "VERIFIED".equals(state) && observation.has("nfsClientPolicy"))
            // Explicit NFS policy recovery revalidates existing bindings; it never reapplies the candidate.
            {
                JsonObject payload=identity(op,instance);
                if(StorageSmbServiceNames.TYPE.equals(op.getResourceType()) && username!=null && password!=null){
                    JsonObject secrets=new JsonObject(),auth=new JsonObject();auth.addProperty("username",username);auth.addProperty("password",password);
                    secrets.add("smbAd",auth);payload.add("secrets",secrets);
                }
                observation = rpc(instance,"configuration operation resume",payload);
            }
        if (!matches(op, observation)) throw new CloudRuntimeException("Guest configuration identity is unconfirmed");
        op.setGuestObservationJson(JSON.toJson(observation));
        if (observation.has("originalfailure")) op.setOriginalFailureJson(JSON.toJson(observation.get("originalfailure")));
        if (observation.has("rollback")) op.setRollbackResultJson(JSON.toJson(observation.get("rollback")));
        state = observation.has("state") ? observation.get("state").getAsString() : "UNKNOWN";
        StorageServiceConfigurationPlan plan = new StorageServiceConfigurationPlan(instance.getId(), protocols, shares, targets, rules, text -> { });
        plan.directoryPolicies(directoryPolicies);
        if(StorageSmbServiceNames.TYPE.equals(op.getResourceType()))plan.smbServiceNames(smbNames);
        plan.restore(op.getCandidateSnapshot(), op.getBeforeSnapshot());
        JsonObject saved = parsed(op.getCandidateSnapshot());
        if (saved.has("networkChanges")) for (JsonElement item : saved.getAsJsonArray("networkChanges")) plan.networkChanges.add(item.getAsJsonObject());
        if ("VERIFIED".equals(state) || "COMMITTED".equals(state)) {
            op.setGuestObservationJson(JSON.toJson(observation));
            requireRestoreVerification(parsed(op.getCandidateSnapshot()), observation);
            recoverDatabaseActions.accept(plan);
            if (smbEndpointOperation(op)) {
                commitSmbListeners(instance, op, plan);
                return;
            }
            commit(instance, op, plan);
            try { rpc(instance, "configuration operation commit", identity(op, instance)); } catch (RuntimeException ignored) { }
        } else if ("ROLLED_BACK".equals(state)) {
            plan.discardReservations(); finish(op, "ROLLED_BACK", true);
        } else { op.setState("RECOVERY_REQUIRED"); op.setPhase("OBSERVING"); save(op); }
    }

    /** Persisted task identity is bounded by the existing VARCHAR(32) contract. */
    static String resourceType(final BaseStorageServiceConfigurationCmd cmd) {
        if(StorageSmbServiceNames.command(cmd))return StorageSmbServiceNames.TYPE;
        if (StorageDirectoryPolicies.command(cmd)) return "DirectoryPosixPolicy";
        if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.UpdateStorageNfsIdentityMappingCmd)
            return "NfsIdentityMapping";
        return cmd.getClass().getSimpleName();
    }

    static boolean smbEndpointCommand(final BaseStorageServiceConfigurationCmd cmd) {
        if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.EnableStorageServiceProtocolCmd)
            return "SMB".equalsIgnoreCase(((org.apache.cloudstack.api.command.user.storage.dataservice.EnableStorageServiceProtocolCmd)cmd).getProtocol());
        if (cmd instanceof org.apache.cloudstack.api.command.user.storage.dataservice.DeleteStorageServiceProtocolCmd)
            return "SMB".equalsIgnoreCase(((org.apache.cloudstack.api.command.user.storage.dataservice.DeleteStorageServiceProtocolCmd)cmd).getProtocol());
        return false;
    }

    static boolean smbEndpointOperation(final StorageServiceConfigurationOperationVO op) {
        return "SMB".equals(op.getProtocol()) && Arrays.asList("EnableStorageServiceProtocolCmd", "DeleteStorageServiceProtocolCmd").contains(op.getResourceType());
    }

    private void commitSmbListeners(final StorageServiceInstanceVO instance, final StorageServiceConfigurationOperationVO op,
            final StorageServiceConfigurationPlan plan) {
        op.setState("RUNNING"); op.setPhase("SMB_FINALIZING"); save(op);
        Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            StorageServiceInstanceVO locked = instances.lockRow(instance.getId(), true);
            if (!Objects.equals(locked.getActiveConfigurationOperationId(), op.getId()))
                throw new CloudRuntimeException("SMB listener reservation changed before commit");
            if (locked.getConfigurationRevision() == op.getTargetRevision()) return true;
            if (locked.getConfigurationRevision() != op.getBaseRevision())
                throw new CloudRuntimeException("SMB listener revision changed before commit");
            plan.commit();
            locked.setConfigurationRevision(op.getTargetRevision());
            // Keep the reservation until the guest confirms final listener cleanup.
            instances.update(locked.getId(), locked);
            return true;
        });
        finalizeSmbListeners(instance, op);
    }

    private void finalizeSmbListeners(final StorageServiceInstanceVO instance, final StorageServiceConfigurationOperationVO op) {
        try {
            JsonObject observed = rpc(instance, "configuration operation commit", identity(op, instance));
            if (!matches(op, observed) || !observed.has("state") || !"COMMITTED".equals(observed.get("state").getAsString()))
                throw new CloudRuntimeException("SMB listener finalization is unconfirmed");
            op.setGuestObservationJson(JSON.toJson(observed));
            finish(op, "COMMITTED", true);
        } catch (RuntimeException error) {
            op.setState("RECOVERY_REQUIRED"); op.setPhase("SMB_FINALIZING");
            op.setOriginalFailureJson("{\"code\":\"SMB_FINALIZATION_UNCONFIRMED\",\"phase\":\"SMB_FINALIZING\"}");
            save(op);
            throw new CloudRuntimeException("SMB listener finalization is pending; resume operation " + op.getUuid());
        }
    }

    private void commit(final StorageServiceInstanceVO instance, final StorageServiceConfigurationOperationVO op,
            final StorageServiceConfigurationPlan plan) {
        op.setPhase("COMMITTING"); save(op);
        try {
        Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            StorageServiceInstanceVO locked = instances.lockRow(instance.getId(), true);
            if (locked.getConfigurationRevision() == op.getTargetRevision()
                    && "COMMITTED".equals(operations.findById(op.getId()).getState())) return true;
            if (!Objects.equals(locked.getActiveConfigurationOperationId(), op.getId()) || locked.getConfigurationRevision() != op.getBaseRevision())
                throw new CloudRuntimeException("Configuration reservation/revision changed before commit");
            if (!StorageSmbServiceNames.namesOnly(plan, op)) {
                StorageFileSharePaths.applyBindings(plan,op,parsed(op.getGuestObservationJson()));
                StorageDirectoryAclReceipts.apply(plan,op,parsed(op.getGuestObservationJson()));
            }
            StorageSmbServiceNames.applyVerified(plan,instance,op,parsed(op.getGuestObservationJson()));
            plan.commit();
            locked.setConfigurationRevision(op.getTargetRevision()); locked.setActiveConfigurationOperationId(null);
            instances.update(locked.getId(), locked);
            op.setState("COMMITTED"); op.setPhase("COMPLETED"); op.setCompleted(new Date()); save(op);
            return true;
        });
        } catch (RuntimeException error) {
            // SQL was not confirmed. Keep its reservation and preserve the first safe reason.
            if (op.getOriginalFailureJson()==null || op.getOriginalFailureJson().isBlank()) {
                JsonObject failure=new JsonObject();
                String code=error.getMessage();
                failure.addProperty("code",code!=null && code.matches("(DIRECTORY|CONFIGURATION|SMB)_[A-Z0-9_]{1,96}")
                    ?code:"CONFIGURATION_COMMIT_UNCONFIRMED");
                failure.addProperty("phase","COMMITTING");
                op.setOriginalFailureJson(failure.toString());
            }
            op.setState("RECOVERY_REQUIRED");op.setPhase("COMMITTING");save(op);
            throw error;
        }
    }
    private void finish(final StorageServiceConfigurationOperationVO op, final String state, final boolean release) {
        Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
            StorageServiceInstanceVO locked = instances.lockRow(op.getInstanceId(), true);
            if (!Objects.equals(locked.getActiveConfigurationOperationId(), op.getId())) return false;
            if("ROLLED_BACK".equals(state))StorageSmbServiceNames.commitRollback(smbNames,locked,op);
            if (release && Objects.equals(locked.getActiveConfigurationOperationId(), op.getId())) {
                locked.setActiveConfigurationOperationId(null); instances.update(locked.getId(), locked);
            }
            op.setState(state); op.setPhase("COMPLETED"); op.setCompleted(new Date()); save(op); return true;
        });
    }
    private void save(final StorageServiceConfigurationOperationVO value) {
        if ("PENDING".equals(value.getState()) || "VALIDATING".equals(value.getPhase())) {
            Transaction.execute((com.cloud.utils.db.TransactionCallback<Boolean>) status -> {
                StorageServiceInstanceVO locked = instances.lockRow(value.getInstanceId(), true);
                if (!Objects.equals(locked.getActiveConfigurationOperationId(), value.getId()))
                    throw new CloudRuntimeException("CONFIGURATION_RESERVATION_CHANGED");
                persistOperation(value);
                return true;
            });
            return;
        }
        persistOperation(value);
    }

    private void persistOperation(final StorageServiceConfigurationOperationVO value) {
        StorageServiceConfigurationOperationVO update = operations.createForUpdate(value.getId());
        update.setResourceUuid(value.getResourceUuid());
        update.setState(value.getState()); update.setPhase(value.getPhase()); update.setUpdated(new Date());
        update.setBeforeSnapshot(value.getBeforeSnapshot()); update.setCandidateSnapshot(value.getCandidateSnapshot());
        // Do not overwrite a failure recorded by an earlier phase/recovery attempt.
        StorageServiceConfigurationOperationVO current = operations.findById(value.getId());
        if (current.getOriginalFailureJson() == null) update.setOriginalFailureJson(value.getOriginalFailureJson());
        update.setRollbackResultJson(value.getRollbackResultJson()); update.setGuestObservationJson(value.getGuestObservationJson());
        update.setCompleted(value.getCompleted()); operations.update(value.getId(), update);
    }
    // Only publish the operation identity and bounded status codes, never a request or guest payload.
    static JsonObject operationStatus(StorageServiceConfigurationOperationVO op, long instanceId) {
        JsonObject status = new JsonObject();
        status.addProperty("nextaction", "INSPECT");
        if (op == null || op.getInstanceId() != instanceId) {
            return status;
        }
        status.addProperty("operationid", op.getUuid());
        status.addProperty("state", op.getState());
        status.addProperty("phase", op.getPhase());
        status.addProperty("baserevision", op.getBaseRevision());
        JsonElement rollback = parsed(op.getRollbackResultJson()).get("state");
        if ("PENDING".equals(op.getState()) || "RUNNING".equals(op.getState())) {
            status.addProperty("nextaction", "POLL");
        } else if ("COMMITTED".equals(op.getState())) {
            status.addProperty("nextaction", "READ_RESULT");
        } else if ("ROLLED_BACK".equals(op.getState()) && op.getCompleted() != null
                && rollback != null && rollback.isJsonPrimitive() && "NOT_NEEDED".equals(rollback.getAsString())) {
            // Re-evaluate with a new request ID only after correcting the precondition.
            status.addProperty("nextaction", "RECHECK");
        }
        JsonElement code = parsed(op.getOriginalFailureJson()).get("code");
        if (code != null && code.isJsonPrimitive() && code.getAsString().matches("[A-Z][A-Z0-9_]{0,95}")) {
            status.addProperty("failurecode", code.getAsString());
            if ("PREPARATION_INTERRUPTED".equals(code.getAsString()) && "CreateStorageSmbShareCmd".equals(op.getResourceType())
                    && "RECHECK".equals(status.get("nextaction").getAsString()) && parsed(op.getCandidateSnapshot()).has("tables")) {
                status.addProperty("mountedresumeversion", 1);
            }
        }
        return status;
    }

    private <T> T replay(final StorageServiceConfigurationOperationVO op, final Class<T> type) {
        if (!"COMMITTED".equals(op.getState())) {
            throw new CloudRuntimeException("Existing configuration operation " + operationStatus(op, op.getInstanceId())
                    + "; no duplicate apply was sent");
        }
        return JSON.fromJson(parsed(op.getCandidateSnapshot()).get("response"), type);
    }
    private static String action(final BaseStorageServiceConfigurationCmd cmd) {
        String n = cmd.getClass().getSimpleName(); return n.startsWith("Delete") ? "DELETE" : n.startsWith("Update") ? "UPDATE" : "CREATE";
    }
    static String requestHash(final BaseStorageServiceConfigurationCmd cmd) {
        SortedMap<String, Object> fields = publicRequest(cmd);
        fields.remove("impactack");
        return DigestUtils.sha256Hex(JSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
    }
    static SortedMap<String, Object> publicRequest(final BaseStorageServiceConfigurationCmd cmd) {
        SortedMap<String, Object> fields = new TreeMap<>();
        fields.put("api", cmd.getClass().getSimpleName());
        for (Class<?> c = cmd.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                Parameter p = f.getAnnotation(Parameter.class);
                if (p == null || p.name().equals("requestid") || StorageSmbServiceNames.command(cmd) && p.name().equals("username") || p.name().toLowerCase(Locale.ROOT).matches(".*(password|secret|chapkey|chapctrlkey).*")) continue;
                try { f.setAccessible(true); fields.put(p.name(), f.get(cmd)); }
                catch (IllegalAccessException e) { throw new CloudRuntimeException("Cannot canonicalize configuration request", e); }
            }
        }
        return fields;
    }
    private static JsonObject commandJson(final Map<String, JsonObject> commands) {
        JsonObject value = new JsonObject(); commands.forEach(value::add); return value;
    }
    static JsonObject parsed(final String value) {
        try { JsonElement e = JsonParser.parseString(value); return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject(); }
        catch (RuntimeException e) { return new JsonObject(); }
    }
    static JsonObject identity(final StorageServiceConfigurationOperationVO op, final StorageServiceInstanceVO instance) {
        JsonObject p = new JsonObject(); p.addProperty("operationid", op.getUuid()); p.addProperty("instanceUuid", instance.getUuid());
        p.addProperty("baseRevision", op.getBaseRevision()); p.addProperty("targetRevision", op.getTargetRevision()); return p;
    }
    static JsonObject dispatchObservation(StorageServiceConfigurationOperationVO op, StorageServiceInstanceVO instance,
            StorageServiceGuestCommandResult result) {
        JsonObject observed = parsed(result.getResultJson());
        String code = null;
        if (!result.isSuccess() && observed.has("dispatch") && observed.get("dispatch").isJsonObject()) {
            JsonObject dispatch = observed.getAsJsonObject("dispatch");
            if (dispatch.has("state") && "NOT_STARTED".equals(dispatch.get("state").getAsString()) && dispatch.has("code")) {
                String candidate = dispatch.get("code").getAsString();
                if (Arrays.asList("QGA_STDIN_TRANSFER_FAILED", "QGA_EXEC_REJECTED", "QGA_EXEC_ARGUMENT_TOO_LARGE",
                        "QGA_VM_UNAVAILABLE", "QGA_VM_NOT_RUNNING").contains(candidate)) code = candidate;
            }
        }
        // Rolling deployment compatibility: an explicit execve failure is definite; a timeout/lost reply is not.
        if (!result.isSuccess() && code == null && result.getDetails() != null
                && result.getDetails().startsWith("Failed to execute Storage Service QGA command:")
                && result.getDetails().contains("Failed to execute child process")) {
            code = result.getDetails().contains("Argument list too long") ? "QGA_EXEC_ARGUMENT_TOO_LARGE" : "QGA_EXEC_REJECTED";
        }
        if (code == null) return observed;
        JsonObject failure = new JsonObject(); failure.addProperty("code", code);
        failure.addProperty("phase", "DISPATCH"); failure.addProperty("started", false);
        JsonObject rollback = new JsonObject(); rollback.addProperty("state", "NOT_NEEDED");
        JsonObject rejected = identity(op, instance);
        rejected.addProperty("state", "ROLLED_BACK"); rejected.addProperty("workerActive", false);
        rejected.add("originalfailure", failure); rejected.add("rollback", rollback);
        return rejected;
    }

    private JsonObject observeUntilDecision(StorageServiceInstanceVO instance, StorageServiceConfigurationOperationVO op,
            JsonObject first, int seconds) {
        JsonObject value = first;
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(Math.min(2100, Math.max(60,seconds)));
        int unavailable = 0;
        while (System.nanoTime() < end) {
            if (matches(op,value)) {
                String state = value.has("state") ? value.get("state").getAsString() : "UNKNOWN";
                if (Arrays.asList("VERIFIED","COMMITTED","ROLLED_BACK").contains(state) ||
                    "RECOVERY_REQUIRED".equals(state) && (!value.has("workerActive") || !value.get("workerActive").getAsBoolean())) return value;
            }
            try { Thread.sleep(2000); value = rpc(instance,"configuration operation show",identity(op,instance)); unavailable=0; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            catch (RuntimeException e) { if (++unavailable >= 3) break; }
        }
        return value;
    }
    static void requireRestoreVerification(JsonObject candidate, JsonObject observation) {
        if (!candidate.has("restoreProof")) {
            return;
        }
        JsonObject expected = candidate.getAsJsonObject("restoreProof");
        JsonObject verified = observation.has("restoreVerification") && observation.get("restoreVerification").isJsonObject()
                ? observation.getAsJsonObject("restoreVerification") : new JsonObject();
        Set<String> commands = new HashSet<>();
        expected.getAsJsonArray("commands").forEach(command -> commands.add(command.getAsString()));
        if (commands.isEmpty() || !Objects.equals(expected.get("digest"), verified.get("planDigest"))
                || !Objects.equals(expected.get("bootId"), verified.get("bootId"))
                || expected.has("directoryPolicies") && !Objects.equals(expected.get("directoryPolicies"), verified.get("directoryPolicies"))
                || !verified.has("receipts") || !verified.get("receipts").isJsonObject()
                || !commands.equals(verified.getAsJsonObject("receipts").keySet())) {
            throw new CloudRuntimeException("RESTORE_VERIFICATION_UNCONFIRMED");
        }
    }

    private static boolean matches(final StorageServiceConfigurationOperationVO op, final JsonObject observation) {
        return observation.has("operationid") && op.getUuid().equals(observation.get("operationid").getAsString());
    }
    private JsonObject rpc(final StorageServiceInstanceVO instance, final String operation, final JsonObject payload) {
        StorageServiceGuestCommandResult r = guest.dispatch(new StorageServiceGuestCommand(instance.getVmId(), operation,
                JSON.toJson(payload), 20, new HashSet<>(Arrays.asList("secrets","password","username"))));
        JsonObject value = parsed(r.getResultJson());
        if (!r.isSuccess() && !value.has("operationid")) throw new CloudRuntimeException("Unable to observe SharedFS configuration transaction capability/outcome");
        return value;
    }
}
