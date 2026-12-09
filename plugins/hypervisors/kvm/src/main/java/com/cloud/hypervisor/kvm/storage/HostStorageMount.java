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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class HostStorageMount {
    private static final Path MOUNT_INFO = Path.of("/proc/self/mountinfo");
    private static final Pattern ESCAPED_FIELD = Pattern.compile("\\\\([0-7]{3})");

    private HostStorageMount() {
    }

    static final class Entry {
        final String type;
        final String source;
        final boolean writable;
        private final String mountId;

        Entry(String type, String source, boolean writable, String mountId) {
            this.type = type;
            this.source = source;
            this.writable = writable;
            this.mountId = mountId;
        }

        boolean isNfs() {
            return "nfs".equals(type) || "nfs4".equals(type);
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Entry)) {
                return false;
            }
            Entry entry = (Entry) other;
            return mountId.equals(entry.mountId) && type.equals(entry.type) && source.equals(entry.source)
                    && writable == entry.writable;
        }

        @Override
        public int hashCode() {
            return Objects.hash(mountId, type, source, writable);
        }
    }

    static Optional<Entry> find(Path target) throws IOException {
        return find(Files.readAllLines(MOUNT_INFO), target);
    }

    static Optional<Entry> find(List<String> mountInfo, Path target) {
        String mountPoint = target.toAbsolutePath().normalize().toString();
        Entry entry = null;
        for (String line : mountInfo) {
            String[] fields = line.split(" ");
            int separator = Arrays.asList(fields).indexOf("-");
            if (separator > 5 && fields.length > separator + 3 && mountPoint.equals(unescape(fields[4]))) {
                boolean writable = Arrays.asList(fields[5].split(",")).contains("rw")
                        && Arrays.asList(fields[separator + 3].split(",")).contains("rw");
                entry = new Entry(fields[separator + 1], unescape(fields[separator + 2]), writable, fields[0]);
            }
        }
        return Optional.ofNullable(entry);
    }

    private static String unescape(String field) {
        return ESCAPED_FIELD.matcher(field).replaceAll(match ->
                Matcher.quoteReplacement(Character.toString(Integer.parseInt(match.group(1), 8))));
    }
}
