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

import java.lang.reflect.Type;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.kubernetes.cluster.dao.KubernetesClusterDetailsDao;
import com.cloud.service.ServiceOfferingVO;
import com.cloud.service.dao.ServiceOfferingDao;
import com.cloud.event.UsageEventVO.DynamicParameters;
import com.cloud.vm.UserVmManager;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

public final class KubernetesNodeComputeOffering {
    public static final String PARAMETER = "nodecomputespecs";
    private static final String DETAIL_PREFIX = "node.compute.";
    private static final Set<String> ROLES = Set.of("CONTROL", "WORKER", "ETCD");
    private static final Set<String> FIELDS = Set.of("node", "cpunumber", "cpuspeed", "memory");
    private static final Type PARAMETER_MAP = new TypeToken<Map<String, String>>() { }.getType();
    private static final Gson GSON = new Gson();

    private final ServiceOfferingVO offering;
    private final Map<String, String> parameters;

    private KubernetesNodeComputeOffering(ServiceOfferingVO offering, Map<String, String> parameters) {
        this.offering = offering;
        this.parameters = Map.copyOf(parameters);
    }

    public ServiceOfferingVO getOffering() {
        return offering;
    }

    public static Map<String, Map<?, ?>> parse(Map<?, ?> entries) {
        Map<String, Map<?, ?>> roles = new HashMap<>();
        if (entries == null) {
            return roles;
        }
        for (Object value : entries.values()) {
            if (!(value instanceof Map)) {
                throw new InvalidParameterValueException("Each nodecomputespecs entry requires a node role");
            }
            Map<?, ?> entry = (Map<?, ?>) value;
            Object node = entry.get("node");
            String role = node == null ? "" : node.toString().toUpperCase(Locale.ROOT);
            if (!ROLES.contains(role) || !FIELDS.containsAll(entry.keySet())) {
                throw new InvalidParameterValueException("Invalid nodecomputespecs entry. Use control, worker or etcd with cpunumber, cpuspeed and memory");
            }
            if (roles.putIfAbsent(role, entry) != null) {
                throw new InvalidParameterValueException("Duplicate nodecomputespecs entry for " + role);
            }
        }
        return roles;
    }

    public static KubernetesNodeComputeOffering resolve(String role, ServiceOfferingVO base, Map<?, ?> input,
                                                         UserVmManager vmManager, ServiceOfferingDao offerings) {
        if (!base.isDynamic()) {
            if (input != null) {
                throw new InvalidParameterValueException("Node compute values can only be specified for a custom offering (" + role + ")");
            }
            return new KubernetesNodeComputeOffering(base, Map.of());
        }
        if (input == null) {
            throw new InvalidParameterValueException("Specify nodecomputespecs for the custom offering used by " + role);
        }
        Map<String, String> parameters = new HashMap<>();
        collect(parameters, input, "cpunumber", DynamicParameters.cpuNumber, base.getCpu(), role);
        collect(parameters, input, "cpuspeed", DynamicParameters.cpuSpeed, base.getSpeed(), role);
        collect(parameters, input, "memory", DynamicParameters.memory, base.getRamSize(), role);
        vmManager.validateCustomParameters(base, parameters);
        ServiceOfferingVO effective = offerings.getComputeOffering(base, parameters);
        if ((long) effective.getCpu() * effective.getSpeed() > Integer.MAX_VALUE) {
            throw new InvalidParameterValueException("CPU count and speed exceed supported host capacity for " + role);
        }
        return new KubernetesNodeComputeOffering(effective, parameters);
    }

    private static void collect(Map<String, String> parameters, Map<?, ?> input, String field,
                                DynamicParameters parameter, Integer predefined, String role) {
        Object raw = input.get(field);
        if (raw == null && predefined != null) {
            return;
        }
        final int value;
        try {
            value = Integer.parseInt(raw == null ? "" : raw.toString());
        } catch (NumberFormatException e) {
            throw new InvalidParameterValueException("Specify a positive integer for " + role + " " + field);
        }
        if (value <= 0) {
            throw new InvalidParameterValueException("Specify a positive integer for " + role + " " + field);
        }
        if (predefined == null) {
            parameters.put(parameter.name(), Integer.toString(value));
        } else if (predefined != value) {
            throw new InvalidParameterValueException(role + " " + field + " is fixed by the offering");
        }
    }

    public void persist(KubernetesClusterDetailsDao detailsDao, long clusterId, String role) {
        if (!parameters.isEmpty()) {
            detailsDao.addDetail(clusterId, detailKey(role, offering.getId()), GSON.toJson(parameters), false);
        }
    }

    public static Map<String, String> parameters(KubernetesClusterDetailsDao detailsDao, long clusterId,
                                                  String role, ServiceOfferingVO base) {
        if (!base.isDynamic()) {
            return new HashMap<>();
        }
        KubernetesClusterDetailsVO saved = detailsDao.findDetail(clusterId, detailKey(role, base.getId()));
        if (saved == null) {
            throw new InvalidParameterValueException("No saved compute values for the custom offering used by " + role);
        }
        return GSON.fromJson(saved.getValue(), PARAMETER_MAP);
    }

    public static ServiceOfferingVO fromCluster(ServiceOfferingDao offerings, KubernetesClusterDetailsDao detailsDao,
                                                long clusterId, String role, ServiceOfferingVO base) {
        if (base == null || !base.isDynamic()) {
            return base;
        }
        return offerings.getComputeOffering(base, parameters(detailsDao, clusterId, role, base));
    }

    private static String detailKey(String role, long offeringId) {
        return DETAIL_PREFIX + role.toLowerCase(Locale.ROOT) + "." + offeringId;
    }
}
