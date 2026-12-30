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
package com.cloud.hypervisor.kvm.resource.wrapper;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.List;
import org.libvirt.Domain;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Use the active BlockBackend, never open a live QCOW2 image with an external writer. */
final class LiveFileResize {
    private static final Gson JSON = new Gson();
    private final Domain domain;
    private final String path;
    final String device;
    final long size;

    private static JsonElement monitor(Domain domain, String command, Map<String, ?> args) throws Exception {
        String request = JSON.toJson(Map.of("execute", command, "arguments", args));
        JsonObject result = new JsonParser().parse(domain.qemuMonitorCommand(request, 0)).getAsJsonObject();
        if (!result.has("return") || result.has("error")) {
            throw new IOException("QEMU block operation rejected");
        }
        return result.get("return");
    }

    LiveFileResize(Domain domain, String path, String format) throws Exception {
        this.domain = domain;
        this.path = path;
        var disk = find(monitor(domain, "query-block", Map.of()), path, format);
        device = disk.get("qdev").getAsString();
        size = disk.getAsJsonObject("inserted").getAsJsonObject("image").get("virtual-size").getAsLong();
    }

    static JsonObject find(JsonElement inventory, String path, String format) throws IOException {
        JsonObject match = null;
        for (var entry : inventory.getAsJsonArray()) {
            var disk = entry.getAsJsonObject();
            if (!disk.has("inserted")) {
                continue;
            }
            var inserted = disk.getAsJsonObject("inserted");
            var image = inserted.getAsJsonObject("image");
            if (image == null || !path.equals(image.get("filename").getAsString())) {
                continue;
            }
            String actual = image.get("format").getAsString();
            boolean rawFile = "raw".equals(format) && "file".equals(actual);
            if (match != null || !disk.has("qdev") || !disk.get("qdev").getAsString().matches("[a-zA-Z0-9_./-]{1,256}")
                    || (!rawFile && !format.equals(actual)) || inserted.get("ro").getAsBoolean()
                    || image.has("backing-image") || image.has("backing-filename") || image.has("snapshots")
                    || image.has("encrypted") && image.get("encrypted").getAsBoolean()
                    || inserted.has("backing_file_depth") && inserted.get("backing_file_depth").getAsInt() != 0) {
                throw new IOException("Unsafe live block graph");
            }
            match = disk;
        }
        if (match == null) {
            throw new IOException("Missing active file backend");
        }
        return match;
    }

    private JsonObject fileNode() throws Exception {
        JsonObject result = null;
        for (var item : monitor(domain, "query-named-block-nodes", Map.of()).getAsJsonArray()) {
            var node = item.getAsJsonObject();
            if ("file".equals(node.get("drv").getAsString()) && path.equals(node.get("file").getAsString())) {
                if (result != null || node.get("ro").getAsBoolean()) {
                    throw new IOException("Ambiguous file node");
                }
                result = node;
            }
        }
        if (result == null) {
            throw new IOException("Missing file node");
        }
        return result;
    }

    private void io(String command) throws Exception {
        String line = "qemu-io -d " + device + " \"" + command + "\"";
        String reply = monitor(domain, "human-monitor-command", Map.of("command-line", line)).getAsString();
        if (!reply.isBlank()) {
            throw new IOException("QEMU rejected live allocation");
        }
    }

    private void reopen(JsonObject original, boolean direct, String aio) throws Exception {
        var options = new JsonObject();
        options.addProperty("driver", "file");
        options.addProperty("node-name", original.get("node-name").getAsString());
        options.addProperty("filename", path);
        options.addProperty("auto-read-only", true);
        options.addProperty("discard", "unmap");
        if (!aio.isEmpty()) {
            options.addProperty("aio", aio);
        }
        var cache = original.getAsJsonObject("cache").deepCopy();
        cache.remove("writeback");
        cache.addProperty("direct", direct);
        options.add("cache", cache);
        monitor(domain, "blockdev-reopen", Map.of("options", List.of(options)));
    }

    private String ioMode(String label) throws Exception {
        var builder = org.apache.cloudstack.utils.security.ParserUtils.getSaferDocumentBuilderFactory().newDocumentBuilder();
        var xml = builder.parse(new org.xml.sax.InputSource(new java.io.StringReader(domain.getXMLDesc(0))));
        var disks = xml.getElementsByTagName("disk");
        for (int index = 0; index < disks.getLength(); index++) {
            var disk = (org.w3c.dom.Element) disks.item(index);
            var target = (org.w3c.dom.Element) disk.getElementsByTagName("target").item(0);
            if (target != null && label.equals(target.getAttribute("dev"))) {
                var driver = (org.w3c.dom.Element) disk.getElementsByTagName("driver").item(0);
                String mode = driver.getAttribute("io");
                return mode;
            }
        }
        throw new IOException("Unknown disk I/O mode");
    }

    void grow(String policy, long target, String label) throws Exception {
        if (!Set.of("metadata", "falloc", "full").contains(policy) || target <= size || target % 1024 != 0) {
            throw new IOException("Invalid live growth");
        }
        String command = "truncate -m " + policy + " " + target;
        if (!"full".equals(policy)) {
            io(command);
            return;
        }
        var original = fileNode();
        if (!original.getAsJsonObject("cache").get("direct").getAsBoolean()) {
            io(command);
            return;
        }
        String aio = ioMode(label);
        // QEMU's full preallocation uses buffered zero writes. Keep the existing
        // guest backend and restore its file node even on a failed truncate.
        try {
            reopen(original, false, aio);
            io(command);
            io("flush");
        } finally {
            reopen(original, true, aio);
            var restored = fileNode();
            if (!original.get("node-name").equals(restored.get("node-name"))
                    || !original.get("cache").equals(restored.get("cache"))) {
                throw new IOException("Live file cache restoration unverified");
            }
        }
    }
}
