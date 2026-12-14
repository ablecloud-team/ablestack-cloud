// Licensed to the Apache Software Foundation (ASF) under one
// or more contributor license agreements. See the NOTICE file
// distributed with this work for additional information
// regarding copyright ownership. The ASF licenses this file
// to you under the Apache License, Version 2.0 (the
// "License"); you may not use this file except in compliance
// with the License. You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

package com.cloud.storage;

import java.util.List;

import com.cloud.exception.InvalidParameterValueException;
import com.cloud.storage.dao.VolumeDao;
import com.cloud.storage.dao.VolumeDetailsDao;
import com.cloud.utils.db.GlobalLock;

public final class SharedVolumeReferences {
    public static final String BACKING_IDENTITY = "volume.shared.reference.identity";

    private SharedVolumeReferences() {
    }

    @FunctionalInterface
    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }

    public static Lease lockIfExplicit(VolumeDao volumes, VolumeDetailsDao details, long volumeId) {
        VolumeVO volume = volumes.findById(volumeId);
        if (volume != null && (volume.getSharedReferenceSourceId() != null
                || (details != null && details.findDetail(volumeId, VolumeAllocationPolicy.VERSION) != null))) {
            return lock(volumes, volumeId);
        }
        return () -> { };
    }

    public static Lease lock(VolumeDao volumes, long volumeId) {
        VolumeVO volume = volumes.findById(volumeId);
        long canonicalId = volume == null || volume.getSharedReferenceSourceId() == null
                ? volumeId : volume.getSharedReferenceSourceId();
        GlobalLock lock = GlobalLock.getInternLock("shared-volume-reference-" + canonicalId);
        if (!lock.lock(20)) {
            lock.releaseRef();
            throw new InvalidParameterValueException("The shared backing volume is in use by another operation; retry");
        }
        return () -> {
            lock.unlock();
            lock.releaseRef();
        };
    }

    public static VolumeVO source(VolumeDao volumes, VolumeVO volume) {
        if (volume.getSharedReferenceSourceId() == null) {
            return volume;
        }
        VolumeVO source = volumes.findById(volume.getSharedReferenceSourceId());
        if (source == null || source.getSharedReferenceSourceId() != null) {
            throw new InvalidParameterValueException("The shared volume source is no longer available");
        }
        return source;
    }

    public static boolean hasReferences(VolumeDao volumes, long volumeId) {
        List<VolumeVO> references = volumes.listSharedReferences(volumeId);
        return references != null && !references.isEmpty();
    }

    public static void requireMutable(VolumeDao volumes, long volumeId) {
        VolumeVO volume = volumes.findById(volumeId);
        if ((volume != null && volume.getSharedReferenceSourceId() != null) || hasReferences(volumes, volumeId)) {
            throw new InvalidParameterValueException("Storage changes are blocked while a shared volume reference exists");
        }
    }

    public static void requireNoReferences(VolumeDao volumes, long sourceId) {
        if (hasReferences(volumes, sourceId)) {
            throw new InvalidParameterValueException("Delete the shared volume references before deleting the source volume");
        }
    }
}
