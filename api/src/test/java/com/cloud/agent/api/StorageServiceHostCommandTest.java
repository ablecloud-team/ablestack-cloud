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
// specific language govening permissions and limitations
// under the License.

package com.cloud.agent.api;

import org.junit.Assert;
import org.junit.Test;

public class StorageServiceHostCommandTest {
    @Test
    public void onlyKnownObservationsCanRunOutsideHostQueue() {
        for (String operation : new String[]{"inventory", "sessions", "configuration capability show", "configuration preflight show",
                "configuration operation show"}) {
            StorageServiceHostCommand cmd = new StorageServiceHostCommand("test", operation, "{}", 20);
            Assert.assertFalse(operation, cmd.executeInSequence());
            Assert.assertEquals(20, cmd.getWait());
        }
    }

    @Test
    public void changesAndUnknownCommandsRemainOrdered() {
        for (String operation : new String[]{null, "", "inventory update", "configuration apply", "configuration preflight show extra",
                "volume attach prepare-smb", "sessions ", "configuration operation recover"}) {
            Assert.assertTrue(operation, new StorageServiceHostCommand("test", operation, "{}", 20).executeInSequence());
        }
    }
}
