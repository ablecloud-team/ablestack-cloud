//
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
//

package com.cloud.agent.api.storage;

import java.util.Map;
import java.util.Objects;

import com.cloud.agent.api.Answer;
import com.cloud.agent.api.Command;

public class CheckGfs2MountsCommand extends Command {
    public static final String FILESYSTEM_UUID_DETAIL = "gfs2.filesystem.uuid";

    public static final class Mount {
        private final String path;
        private final String filesystemUuid;

        public Mount(String path, String filesystemUuid) {
            this.path = path;
            this.filesystemUuid = filesystemUuid;
        }

        public String getPath() {
            return path;
        }

        public String getFilesystemUuid() {
            return filesystemUuid;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof Mount)) {
                return false;
            }
            Mount mount = (Mount) other;
            return Objects.equals(path, mount.path) && Objects.equals(filesystemUuid, mount.filesystemUuid);
        }

        @Override
        public int hashCode() {
            return Objects.hash(path, filesystemUuid);
        }
    }

    private final Map<String, Mount> mounts;

    public CheckGfs2MountsCommand(Map<String, Mount> mounts) {
        this.mounts = mounts;
    }

    public Map<String, Mount> getMounts() {
        return mounts;
    }

    @Override
    public boolean executeInSequence() {
        return false;
    }

    public static class Result extends Answer {
        private final Map<String, String> failures;

        public Result(CheckGfs2MountsCommand command, Map<String, String> failures) {
            super(command);
            this.failures = failures;
        }

        public Map<String, String> getFailures() {
            return failures;
        }
    }
}
