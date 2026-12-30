-- Licensed to the Apache Software Foundation (ASF) under one
-- or more contributor license agreements.  See the NOTICE file
-- distributed with this work for additional information
-- regarding copyright ownership.  The ASF licenses this file
-- to you under the Apache License, Version 2.0 (the
-- "License"); you may not use this file except in compliance
-- with the License.  You may obtain a copy of the License at
--
--   http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing,
-- software distributed under the License is distributed on an
-- "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
-- KIND, either express or implied.  See the License for the
-- specific language governing permissions and limitations
-- under the License.
CREATE TABLE IF NOT EXISTS cloud.volume_resize_operation (
  operation_id VARCHAR(36) NOT NULL PRIMARY KEY,
  volume_id BIGINT NOT NULL,
  active_volume_id BIGINT DEFAULT NULL,
  pool_id BIGINT NOT NULL,
  image_id VARCHAR(1024) NOT NULL,
  target_offering_id BIGINT NOT NULL,
  original_bytes BIGINT NOT NULL,
  target_bytes BIGINT NOT NULL,
  observed_bytes BIGINT DEFAULT NULL,
  allocation_format VARCHAR(16) NOT NULL,
  allocation_policy VARCHAR(16) NOT NULL,
  backend VARCHAR(16) NOT NULL,
  request_json TEXT NOT NULL,
  phase VARCHAR(24) NOT NULL,
  attempt BIGINT NOT NULL,
  revision BIGINT NOT NULL,
  evidence_json TEXT DEFAULT NULL,
  reason VARCHAR(128) DEFAULT NULL,
  updated TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_active_volume_resize (active_volume_id),
  KEY idx_volume_resize_history (volume_id, updated),
  KEY idx_volume_resize_phase (phase, updated)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
