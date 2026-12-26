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

-- Install once in the Mold cloud schema. Include only VMs created after deployment.
CREATE TABLE mold_clock_scope (
    singleton TINYINT PRIMARY KEY, first_id BIGINT UNSIGNED NOT NULL
);
INSERT INTO mold_clock_scope SELECT 1, COALESCE(MAX(id),0)+1 FROM vm_instance;
CREATE SQL SECURITY DEFINER VIEW mold_clock_inventory AS
SELECT v.id, v.uuid, v.state, h.uuid AS host, t.uuid AS template,
 CASE WHEN c.name='Windows' THEN 'windows-step' ELSE 'freebsd-step' END AS clock_mode
FROM vm_instance v JOIN guest_os g ON g.id=v.guest_os_id
JOIN guest_os_category c ON c.id=g.category_id
JOIN mold_clock_scope s ON s.singleton=1 AND v.id>=s.first_id
LEFT JOIN vm_template t ON v.vm_template_id=t.id
LEFT JOIN host h ON v.host_id=h.id
WHERE v.removed IS NULL AND v.type='User' AND v.hypervisor_type='KVM'
AND (c.name='Windows' OR (c.name='Other' AND g.display_name IN ('FreeBSD 15 (64-bit)','FreeBSD 14 (64-bit)'))) AND v.state NOT IN ('Destroyed','Expunging','Error');
DELIMITER //
CREATE PROCEDURE mold_clock_publish(IN vm_uuid VARCHAR(40), IN expected_host VARCHAR(40),
 IN expected_state VARCHAR(32), IN payload VARCHAR(4096))
SQL SECURITY DEFINER
BEGIN
    DECLARE target BIGINT UNSIGNED;
    SELECT id INTO target FROM mold_clock_inventory WHERE uuid=vm_uuid
        AND (host <=> expected_host) AND state=expected_state;
    IF target IS NOT NULL AND JSON_VALID(payload) AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.uuid'))=vm_uuid THEN
        IF EXISTS(SELECT 1 FROM vm_instance_details WHERE vm_id=target AND name='hostclock.status') THEN
            UPDATE vm_instance_details SET value=payload,display=1 WHERE vm_id=target AND name='hostclock.status';
        ELSE
            INSERT INTO vm_instance_details(vm_id,name,value,display) VALUES(target,'hostclock.status',payload,1);
        END IF;
    END IF;
END//
DELIMITER ;
