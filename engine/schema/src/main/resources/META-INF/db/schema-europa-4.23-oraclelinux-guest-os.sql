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

INSERT INTO cloud.guest_os (uuid, category_id, display_name, created)
SELECT UUID(), category.id, 'Oracle Linux 10', NOW()
FROM cloud.guest_os_category AS category
WHERE category.name = 'Oracle'
  AND category.removed IS NULL
  AND NOT EXISTS (
      SELECT 1
      FROM cloud.guest_os AS existing_os
      WHERE existing_os.display_name = 'Oracle Linux 10'
        AND existing_os.removed IS NULL
  )
ORDER BY category.id
LIMIT 1;

INSERT INTO cloud.guest_os_hypervisor (uuid, hypervisor_type, hypervisor_version, guest_os_name, guest_os_id, created)
SELECT UUID(), 'KVM', 'default', 'Oracle Linux 10', guest_os.id, NOW()
FROM cloud.guest_os AS guest_os
WHERE guest_os.id = (
      SELECT MIN(existing_os.id)
      FROM cloud.guest_os AS existing_os
      WHERE existing_os.display_name = 'Oracle Linux 10'
        AND existing_os.removed IS NULL
  )
  AND NOT EXISTS (
      SELECT 1
      FROM cloud.guest_os_hypervisor AS existing_mapping
      WHERE existing_mapping.guest_os_id = guest_os.id
        AND existing_mapping.hypervisor_type = 'KVM'
        AND existing_mapping.hypervisor_version = 'default'
        AND existing_mapping.removed IS NULL
  );

INSERT INTO cloud.guest_os (uuid, category_id, display_name, created)
SELECT UUID(), category.id, 'Oracle Linux 9', NOW()
FROM cloud.guest_os_category AS category
WHERE category.name = 'Oracle'
  AND category.removed IS NULL
  AND NOT EXISTS (
      SELECT 1
      FROM cloud.guest_os AS existing_os
      WHERE existing_os.display_name = 'Oracle Linux 9'
        AND existing_os.removed IS NULL
  )
ORDER BY category.id
LIMIT 1;

INSERT INTO cloud.guest_os_hypervisor (uuid, hypervisor_type, hypervisor_version, guest_os_name, guest_os_id, created)
SELECT UUID(), 'KVM', 'default', 'Oracle Linux 9', guest_os.id, NOW()
FROM cloud.guest_os AS guest_os
WHERE guest_os.id = (
      SELECT MIN(existing_os.id)
      FROM cloud.guest_os AS existing_os
      WHERE existing_os.display_name = 'Oracle Linux 9'
        AND existing_os.removed IS NULL
  )
  AND NOT EXISTS (
      SELECT 1
      FROM cloud.guest_os_hypervisor AS existing_mapping
      WHERE existing_mapping.guest_os_id = guest_os.id
        AND existing_mapping.hypervisor_type = 'KVM'
        AND existing_mapping.hypervisor_version = 'default'
        AND existing_mapping.removed IS NULL
  );

INSERT INTO cloud.guest_os (uuid, category_id, display_name, created)
SELECT UUID(), category.id, 'Oracle Linux 8', NOW()
FROM cloud.guest_os_category AS category
WHERE category.name = 'Oracle'
  AND category.removed IS NULL
  AND NOT EXISTS (
      SELECT 1
      FROM cloud.guest_os AS existing_os
      WHERE existing_os.display_name = 'Oracle Linux 8'
        AND existing_os.removed IS NULL
  )
ORDER BY category.id
LIMIT 1;

INSERT INTO cloud.guest_os_hypervisor (uuid, hypervisor_type, hypervisor_version, guest_os_name, guest_os_id, created)
SELECT UUID(), 'KVM', 'default', 'Oracle Linux 8', guest_os.id, NOW()
FROM cloud.guest_os AS guest_os
WHERE guest_os.id = (
      SELECT MIN(existing_os.id)
      FROM cloud.guest_os AS existing_os
      WHERE existing_os.display_name = 'Oracle Linux 8'
        AND existing_os.removed IS NULL
  )
  AND NOT EXISTS (
      SELECT 1
      FROM cloud.guest_os_hypervisor AS existing_mapping
      WHERE existing_mapping.guest_os_id = guest_os.id
        AND existing_mapping.hypervisor_type = 'KVM'
        AND existing_mapping.hypervisor_version = 'default'
        AND existing_mapping.removed IS NULL
  );
