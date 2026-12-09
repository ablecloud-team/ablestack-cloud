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
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.cloud.utils.concurrency.NamedThreadFactory;

import com.cloud.agent.api.storage.CheckGfs2MountsCommand.Mount;

final class Gfs2MountHealth {
    private static final ThreadPoolExecutor CHECKS = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
                Thread thread = new NamedThreadFactory("Gfs2MountCheck").newThread(runnable);
                thread.setDaemon(true);
                return thread;
            });
    private static final ConcurrentMap<Mount, FutureTask<String>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final Path DEVICES_BY_UUID = Path.of("/dev/disk/by-uuid");

    private Gfs2MountHealth() {
    }

    static String check(Mount expected) {
        FutureTask<String> task = new FutureTask<>(() -> checkMount(expected)) {
            @Override
            protected void done() {
                IN_FLIGHT.remove(expected, this);
            }
        };
        FutureTask<String> active = IN_FLIGHT.putIfAbsent(expected, task);
        if (active == null) {
            try {
                CHECKS.execute(task);
                active = task;
            } catch (RejectedExecutionException e) {
                IN_FLIGHT.remove(expected, task);
                return "GFS2 mount verification is busy";
            }
        }
        try {
            return active.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return "GFS2 mount verification timed out";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "GFS2 mount verification was interrupted";
        } catch (ExecutionException e) {
            return "GFS2 mount verification failed";
        }
    }

    private static String checkMount(Mount expected) {
        try {
            Path target = Path.of(expected.getPath()).toAbsolutePath().normalize();
            String uuid = UUID.fromString(expected.getFilesystemUuid()).toString();
            Optional<HostStorageMount.Entry> mounted = HostStorageMount.find(target);
            if (mounted.isEmpty()) {
                return "GFS2 is not mounted at " + target;
            }
            HostStorageMount.Entry entry = mounted.get();
            if (!"gfs2".equals(entry.type) || !entry.writable) {
                return "Expected a read-write GFS2 mount at " + target;
            }
            Path device = Path.of(entry.source);
            if (!device.isAbsolute() || !Files.isSameFile(device, DEVICES_BY_UUID.resolve(uuid))) {
                return "Unexpected GFS2 filesystem UUID at " + target;
            }
            if (!target.equals(target.toRealPath()) || !Files.isDirectory(target)) {
                return "Unable to access the GFS2 storage directory at " + target;
            }
            // Opening and reading directory metadata detects I/O failures on a mounted but unavailable filesystem.
            try (var contents = Files.newDirectoryStream(target)) {
                contents.iterator().hasNext();
            }
            if (!HostStorageMount.find(target).equals(mounted)) {
                return "GFS2 mount changed during verification at " + target;
            }
            return null;
        } catch (IOException | IllegalArgumentException | java.nio.file.DirectoryIteratorException e) {
            return "Unable to verify the GFS2 device or mount at " + expected.getPath();
        }
    }
}
