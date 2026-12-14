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
import org.junit.Test;

import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SharedVolumeReferencesTest {
    private final VolumeDao volumes = mock(VolumeDao.class);

    @Test
    public void blocksSourceRemovalUntilTheLastReferenceIsGone() {
        when(volumes.listSharedReferences(1L)).thenReturn(List.of(mock(VolumeVO.class)), List.of());
        assertThrows(InvalidParameterValueException.class, () -> SharedVolumeReferences.requireNoReferences(volumes, 1L));
        SharedVolumeReferences.requireNoReferences(volumes, 1L);
    }

    @Test
    public void disallowsReferenceMutationAndResolvesTheOriginal() {
        VolumeVO reference = mock(VolumeVO.class);
        VolumeVO source = mock(VolumeVO.class);
        when(source.getSharedReferenceSourceId()).thenReturn(null);
        when(reference.getSharedReferenceSourceId()).thenReturn(1L);
        when(volumes.findById(1L)).thenReturn(source);
        when(volumes.findById(2L)).thenReturn(reference);
        assertSame(source, SharedVolumeReferences.source(volumes, reference));
        assertThrows(InvalidParameterValueException.class, () -> SharedVolumeReferences.requireMutable(volumes, 2L));
    }

    @Test
    public void rejectsReferenceWithMissingOrNonCanonicalSource() {
        VolumeVO reference = mock(VolumeVO.class);
        VolumeVO invalid = mock(VolumeVO.class);
        when(reference.getSharedReferenceSourceId()).thenReturn(1L);
        when(invalid.getSharedReferenceSourceId()).thenReturn(5L);
        when(volumes.findById(1L)).thenReturn(null, invalid);
        assertThrows(InvalidParameterValueException.class, () -> SharedVolumeReferences.source(volumes, reference));
        assertThrows(InvalidParameterValueException.class, () -> SharedVolumeReferences.source(volumes, reference));
    }
}
