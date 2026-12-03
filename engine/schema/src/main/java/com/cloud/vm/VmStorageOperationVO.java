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
package com.cloud.vm;

import java.util.Date;

import javax.persistence.Column;
import javax.persistence.Entity;
import javax.persistence.EnumType;
import javax.persistence.Enumerated;
import javax.persistence.GeneratedValue;
import javax.persistence.GenerationType;
import javax.persistence.Id;
import javax.persistence.Table;
import javax.persistence.Temporal;
import javax.persistence.TemporalType;

@Entity
@Table(name = "vm_storage_operation")
public class VmStorageOperationVO {
    public enum Kind {
        CLONE, HOST_MIGRATION, LIVE_STORAGE_MIGRATION, OFFLINE_STORAGE_MIGRATION, SAME_HOST_STORAGE_MIGRATION
    }

    public enum Phase {
        QUEUED, PREPARING, TRANSFERRING, SWITCHING, VERIFYING, RECOVERING,
        CANCEL_REQUESTED, CANCELLED, SUCCEEDED, PARTIAL, FAILED;

        public boolean isTerminal() {
            return this == CANCELLED || this == SUCCEEDED || this == PARTIAL || this == FAILED;
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private long id;

    @Column(name = "uuid")
    private String uuid;

    @Column(name = "vm_id")
    private Long vmId;

    @Column(name = "volume_uuid")
    private String volumeUuid;

    @Column(name = "account_id")
    private long accountId;

    @Column(name = "user_id")
    private long userId;

    @Column(name = "start_event_id")
    private long startEventId;

    @Column(name = "alert_id")
    private Long alertId;

    @Column(name = "source_host_id")
    private Long sourceHostId;

    @Column(name = "kind")
    @Enumerated(EnumType.STRING)
    private Kind kind;

    @Column(name = "phase")
    @Enumerated(EnumType.STRING)
    private Phase phase;

    @Column(name = "batch_uuid")
    private String batchUuid;

    @Column(name = "reason")
    private String reason;

    @Column(name = "progress_percent")
    private Integer progressPercent;

    @Temporal(TemporalType.TIMESTAMP)
    @Column(name = "updated")
    private Date updated;

    protected VmStorageOperationVO() {
    }

    public VmStorageOperationVO(String uuid, long vmId, long accountId, long userId, long startEventId, Kind kind, String batchUuid) {
        this(uuid, vmId, accountId, userId, startEventId, kind, batchUuid, null);
    }

    public VmStorageOperationVO(String uuid, Long vmId, long accountId, long userId, long startEventId,
            Kind kind, String batchUuid, String volumeUuid) {
        this.uuid = uuid;
        this.vmId = vmId;
        this.volumeUuid = volumeUuid;
        this.accountId = accountId;
        this.userId = userId;
        this.startEventId = startEventId;
        this.kind = kind;
        this.batchUuid = batchUuid;
        this.phase = Phase.QUEUED;
        this.updated = new Date();
    }

    public long getId() {
        return id;
    }

    public String getUuid() {
        return uuid;
    }

    public String getVolumeUuid() {
        return volumeUuid;
    }

    public Long getVmId() {
        return vmId;
    }

    public long getAccountId() {
        return accountId;
    }

    public long getUserId() {
        return userId;
    }

    public long getStartEventId() {
        return startEventId;
    }

    public Long getAlertId() {
        return alertId;
    }

    public void setAlertId(Long alertId) {
        this.alertId = alertId;
    }

    public Long getSourceHostId() {
        return sourceHostId;
    }

    public void setSourceHostId(Long sourceHostId) {
        this.sourceHostId = sourceHostId;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public Phase getPhase() {
        return phase;
    }

    public void setPhase(Phase phase) {
        this.phase = phase;
    }

    public String getBatchUuid() {
        return batchUuid;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public Integer getProgressPercent() {
        return progressPercent;
    }

    public void setProgressPercent(Integer progressPercent) {
        this.progressPercent = progressPercent;
    }

    public Date getUpdated() {
        return updated;
    }

    public void setUpdated(Date updated) {
        this.updated = updated;
    }
}
