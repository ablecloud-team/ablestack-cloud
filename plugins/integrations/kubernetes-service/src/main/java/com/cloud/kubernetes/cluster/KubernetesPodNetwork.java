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

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.utils.net.NetUtils;

final class KubernetesPodNetwork {
    static final String CIDR_DETAIL = "bootstrap.pod.cidr";

    private KubernetesPodNetwork() {
    }

    static String select(String requested, String guestCidr, String moldApi, List<String> managementCidrs) {
        List<String> reserved = new ArrayList<>(List.of("10.96.0.0/12"));
        managementCidrs.stream().filter(NetUtils::isValidIp4Cidr).forEach(reserved::add);
        if (guestCidr != null && NetUtils.isValidIp4Cidr(guestCidr)) {
            reserved.add(guestCidr);
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(URI.create(moldApi).getHost())) {
                String host = address.getHostAddress();
                if (NetUtils.isValidIp4(host)) {
                    reserved.add(host + "/32");
                }
            }
        } catch (IllegalArgumentException | UnknownHostException e) {
            throw new InvalidParameterValueException("Cannot resolve Mold API for Kubernetes Pod CIDR preflight");
        }
        if (requested != null && !requested.isBlank()) {
            if (!NetUtils.isValidIp4Cidr(requested)
                    || reserved.stream().anyMatch(cidr -> overlaps(cidr, requested))) {
                throw new InvalidParameterValueException("Pod CIDR is invalid or overlaps the guest, Service, or Mold API network");
            }
            return requested;
        }
        return List.of("10.244.0.0/16", "172.28.0.0/16", "100.96.0.0/16").stream()
                .filter(candidate -> reserved.stream().noneMatch(cidr -> overlaps(cidr, candidate)))
                .findFirst().orElseThrow(() -> new InvalidParameterValueException("Specify a non-overlapping Pod CIDR"));
    }

    private static boolean overlaps(String first, String second) {
        return NetUtils.isNetworkAWithinNetworkB(first, second) || NetUtils.isNetworkAWithinNetworkB(second, first);
    }
}
