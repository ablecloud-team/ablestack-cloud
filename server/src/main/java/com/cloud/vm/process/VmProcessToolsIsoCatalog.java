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
package com.cloud.vm.process;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Selects a registered Tools ISO by UUID and its Cloud ISO metadata. */
public final class VmProcessToolsIsoCatalog {
    private VmProcessToolsIsoCatalog() { }

    static final List<String> FAMILIES = List.of("rocky", "ubuntu", "debian", "windows", "almalinux", "oraclelinux", "centosstream", "fedora", "freebsd");
    private static final Pattern REGISTERED_OS = Pattern.compile(
            "^(FreeBSD(?= (?:14|15) \\(64-bit\\)$)|Fedora Linux(?= (?:44|45)$)|CentOS Stream(?= (?:9|10)$)|Oracle Linux|AlmaLinux|Rocky Linux|Red Hat Enterprise Linux(?: Server)?|Ubuntu|Debian(?: GNU/Linux)?|Windows(?: Server)?)\\s+(8|9|10|11|12|13|14|15|44|45|2019|2022|2025|22\\.04|24\\.04|26\\.04)(?=\\D|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CLOUD_ISO_NAME = Pattern.compile(
            "^ABLESTACK-Tools-Process-(freebsd|fedora|centosstream|oraclelinux|almalinux|rocky|ubuntu|debian|windows)-[0-9a-f]{7,40}$");
    private static final Pattern ARTIFACT_ISO_NAME = Pattern.compile(
            "^ABLESTACK-Tools-(freebsd|fedora|centosstream|oraclelinux|almalinux|rocky|ubuntu|debian|windows)-process-[0-9]+-[0-9a-f]{7,40}(?:\\.iso)?$");

    public static final class IsoMetadata {
        public final String name;
        public final String arch;
        public final String checksum;
        public final boolean iso;
        public final boolean active;
        public final boolean bootable;
        public final boolean inZone;
        final String status;

        public IsoMetadata(String name, String arch, String checksum, boolean iso, boolean active, boolean bootable, boolean inZone) {
            this(name, arch, checksum, iso, active, bootable, inZone, "MATCHED");
        }

        IsoMetadata(String name, String arch, String checksum, boolean iso, boolean active, boolean bootable, boolean inZone, String status) {
            this.name = name;
            this.arch = arch;
            this.checksum = checksum;
            this.iso = iso;
            this.active = active;
            this.bootable = bootable;
            this.inZone = inZone;
            this.status = status;
        }
    }

    private static String canonicalUuid(String value) {
        if (!UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException("Noncanonical UUID");
        return value;
    }

    private static String major(String version) {
        return version.split("\\.", 2)[0];
    }

    private static String familyFor(String id) {
        if ("fedora".equals(id) || "freebsd".equals(id)) return id;
        if ("centos".equals(id)) return "centosstream";
        if ("ol".equals(id)) return "oraclelinux";
        if ("almalinux".equals(id) || "rocky".equals(id)) return id;
        if ("ubuntu".equals(id)) return "ubuntu";
        if ("debian".equals(id)) return "debian";
        if ("mswindows".equals(id)) return "windows";
        return null;
    }

    private static boolean supported(String id, String product, String version) {
        if (id == null || product == null || version == null) return false;
        if ("freebsd".equals(id)) return "none".equals(product) && Set.of("14", "15", "14.5", "15.2").contains(version);
        if ("fedora".equals(id)) return "none".equals(product) && Set.of("44", "45").contains(version);
        if ("centos".equals(id)) return "none".equals(product) && Set.of("9", "10").contains(version);
        if ("almalinux".equals(id) || "rocky".equals(id) || "ol".equals(id))
            return "none".equals(product) && version.matches("(8|9|10)(\\.[0-9]+)*");
        if ("debian".equals(id))
            return "none".equals(product) && version.matches("(12|13)(\\.[0-9]+)*");
        if ("ubuntu".equals(id))
            return "none".equals(product) && Set.of("22.04", "24.04", "26.04").contains(version);
        if ("mswindows".equals(id))
            return "client".equals(product) && "11".equals(version)
                    || "server".equals(product) && Set.of("2019", "2022", "2025").contains(version);
        return false;
    }

    private static String registeredId(String label) {
        return label.startsWith("freebsd") ? "freebsd"
                : label.startsWith("fedora linux") ? "fedora"
                : label.startsWith("centos stream") ? "centos"
                : label.startsWith("oracle linux") ? "ol"
                : label.startsWith("almalinux") ? "almalinux"
                : label.startsWith("rocky") ? "rocky"
                : label.startsWith("red hat") ? "rhel"
                : label.startsWith("ubuntu") ? "ubuntu"
                : label.startsWith("debian") ? "debian" : "mswindows";
    }

    private static boolean registeredMatches(String name, String id, String product, String version) {
        if (name == null) return false;
        Matcher matcher = REGISTERED_OS.matcher(name);
        if (!matcher.find()) return false;
        String label = matcher.group(1).toLowerCase(Locale.ROOT);
        String registeredId = registeredId(label);
        String registeredProduct = "mswindows".equals(registeredId)
                ? label.contains("server") ? "server" : "client" : "none";
        String registeredVersion = matcher.group(2);
        return registeredId.equals(id) && registeredProduct.equals(product)
                && (Set.of("rocky", "almalinux", "ol", "rhel", "debian", "freebsd").contains(id)
                        ? registeredVersion.equals(major(version)) : registeredVersion.equals(version));
    }

    static String isoFamily(String name) {
        if (name == null) return null;
        Matcher cloud = CLOUD_ISO_NAME.matcher(name);
        if (cloud.matches()) return cloud.group(1);
        Matcher artifact = ARTIFACT_ISO_NAME.matcher(name);
        return artifact.matches() ? artifact.group(1) : null;
    }

    /** Installation hint only: never changes the observed capability or grants process actions. */
    public static Map<String, String> resolveForInstallation(String raw, String zoneId, Map<?, ?> os,
            String registeredOsName, String templateArch, String readiness, Function<String, IsoMetadata> isoLookup) {
        return resolveForInstallation(raw, zoneId, os, registeredOsName, templateArch, readiness, isoLookup, family -> null);
    }

    static Map<String, String> resolveForInstallation(String raw, String zoneId, Map<?, ?> os,
            String registeredOsName, String templateArch, String readiness, Function<String, IsoMetadata> isoLookup,
            Function<String, VmProcessToolsIsoRegistry.Release> managed) {
        Map<String, String> observed = resolve(raw, zoneId, os, registeredOsName, isoLookup, managed);
        if (!"OS_UNKNOWN".equals(observed.get("status")) || !"QGA_UNREACHABLE".equals(readiness)
                || registeredOsName == null || !"x86_64".equals(templateArch)) return observed;
        Matcher registered = REGISTERED_OS.matcher(registeredOsName);
        if (!registered.find()) return observed;
        String label = registered.group(1).toLowerCase(Locale.ROOT);
        String id = registeredId(label);
        // Registration stores the major version. Use only the tested installation
        // hint here. Live capability still requires an exact observed point release.
        String version = registered.group(2);
        if ("freebsd".equals(id)) version = "15".equals(version) ? "15.2" : "14.5";
        Map<String, String> declared = Map.of("id", id, "version", version, "arch", templateArch,
                "family", "mswindows".equals(id) ? "windows" : "freebsd".equals(id) ? "freebsd" : "linux",
                "productType", "mswindows".equals(id) ? label.contains("server") ? "server" : "client" : "none");
        Map<String, String> selected = new HashMap<>(resolve(raw, zoneId, declared, registeredOsName, isoLookup, managed));
        if ("MATCHED".equals(selected.get("status"))) {
            selected.put("selectionSource", "REGISTERED_OS");
            selected.put("registeredOsName", registeredOsName);
        }
        return Map.copyOf(selected);
    }

    public static Map<String, String> resolve(String raw, String zoneId, Map<?, ?> os, String registeredOsName,
            Function<String, IsoMetadata> isoLookup) {
        return resolve(raw, zoneId, os, registeredOsName, isoLookup, family -> null);
    }

    private static Map<String, String> resolve(String raw, String zoneId, Map<?, ?> os, String registeredOsName,
            Function<String, IsoMetadata> isoLookup, Function<String, VmProcessToolsIsoRegistry.Release> managed) {
        if (zoneId == null || os == null) return Map.of("status", "OS_UNKNOWN");
        String id = os.get("id") instanceof String ? ((String) os.get("id")).toLowerCase(Locale.ROOT) : null;
        String version = os.get("version") instanceof String ? (String) os.get("version") : null;
        String arch = os.get("arch") instanceof String ? (String) os.get("arch") : null;
        String product = "mswindows".equals(id) && os.get("productType") instanceof String
                ? (String) os.get("productType") : "mswindows".equals(id) ? null : "none";
        String expectedFamily = "mswindows".equals(id) ? "windows" : "freebsd".equals(id) ? "freebsd" : "linux";
        if (id == null || version == null || "unknown".equals(version) || arch == null
                || !expectedFamily.equals(os.get("family")) || product == null)
            return Map.of("status", "OS_UNKNOWN");
        if (!"x86_64".equals(arch) || !supported(id, product, version))
            return Map.of("status", "UNSUPPORTED_OS");
        if (!registeredMatches(registeredOsName, id, product, version))
            return Map.of("status", "OS_MISMATCH");
        String family = familyFor(id);
        VmProcessToolsIsoRegistry.Release release;
        try {
            release = managed.apply(family);
        } catch (IllegalArgumentException ex) {
            return status("INVALID_CONFIG", zoneId, family);
        }
        if (release != null) {
            if (!release.supports(version)) return status("UNSUPPORTED_OS", zoneId, family);
            return selection(zoneId, family, release.isoId(), isoLookup.apply(release.isoId()), release.revision());
        }
        return legacySelection(raw, zoneId, family, isoLookup);
    }

    static Map<String, String> legacySelection(String raw, String zoneId, String family, Function<String, IsoMetadata> isoLookup) {
        List<String> ids;
        try {
            ids = legacyIds(raw, false);
        } catch (IllegalArgumentException | IllegalStateException | com.google.gson.JsonParseException ex) {
            return status("INVALID_CONFIG", zoneId, family);
        }
        if (ids.isEmpty()) return status("NOT_CONFIGURED", zoneId, family);
        Map<String, String> match = null;
        Map<String, String> failure = status("NO_MATCH", zoneId, family);
        for (String isoId : ids) {
            IsoMetadata iso = isoLookup.apply(isoId);
            if (iso == null || !family.equals(isoFamily(iso.name))) continue;
            Map<String, String> candidate = selection(zoneId, family, isoId, iso, "legacy:" + isoId);
            if ("MATCHED".equals(candidate.get("status"))) {
                if (match != null) return status("AMBIGUOUS", zoneId, family);
                match = candidate;
            } else if (!"OUT_OF_ZONE".equals(candidate.get("status")) || "NO_MATCH".equals(failure.get("status"))) {
                failure = candidate;
            }
        }
        return match == null ? failure : match;
    }

    static List<String> legacyIds(String raw, boolean includeDuplicates) {
        if (raw == null || raw.isBlank()) return List.of();
        if (raw.length() > 65536) throw new IllegalArgumentException("Catalog too large");
        JsonArray ids = JsonParser.parseString(raw).getAsJsonArray();
        if (ids.size() > 128) throw new IllegalArgumentException("Too many catalog entries");
        boolean records = !ids.isEmpty() && ids.get(0).isJsonObject();
        Set<String> seen = new LinkedHashSet<>();
        List<String> entries = new ArrayList<>();
        for (JsonElement element : ids) {
            JsonElement id = element;
            if (records) {
                JsonObject record = element.getAsJsonObject();
                id = record.get("isoId");
            }
            if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()) {
                throw new IllegalArgumentException("Catalog entries must include an ISO UUID");
            }
            String uuid = canonicalUuid(id.getAsString());
            if (seen.add(uuid) || includeDuplicates) entries.add(uuid);
        }
        return entries;
    }

    static Map<String, String> selection(String zoneId, String family, String isoId, IsoMetadata iso, String revision) {
        if (iso == null || !iso.active) return status("DELETED", zoneId, family);
        if (!iso.iso || iso.bootable || !"x86_64".equals(iso.arch)) return status("INVALID_MEDIA", zoneId, family);
        if (!iso.inZone) return status("OUT_OF_ZONE", zoneId, family);
        if (!"MATCHED".equals(iso.status)) return status(iso.status, zoneId, family);
        Map<String, String> selected = new HashMap<>(Map.of(
                "status", "MATCHED", "isoId", isoId, "name", iso.name, "zoneId", zoneId,
                "arch", iso.arch, "isoFamily", family, "revision", revision));
        if (iso.checksum != null && !iso.checksum.isBlank()) selected.put("checksum", iso.checksum);
        return selected;
    }

    static Map<String, String> status(String status, String zoneId, String family) {
        return Map.of("status", status, "zoneId", zoneId, "isoFamily", family);
    }
}
