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

package org.apache.cloudstack.vm;

import java.lang.reflect.Type;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.cloudstack.api.response.ImportVMTaskResponse;
import org.apache.commons.lang3.StringUtils;

import com.cloud.serializer.GsonHelper;
import com.cloud.vm.ImportVMTaskVO;
import com.google.gson.reflect.TypeToken;

final class ImportTaskDisplay {
    private static final Type STATUS_PAYLOAD_TYPE = new TypeToken<Map<String, String>>() { }.getType();
    private static final Pattern PHYSICAL_PROGRESS = Pattern.compile(
            "(?i)([0-9]+(?:\\.[0-9]+)?)\\s*G\\s*/\\s*([0-9]+(?:\\.[0-9]+)?)\\s*G\\s*\\((\\d+)%\\)");

    private ImportTaskDisplay() {
    }

    static Integer progressPercent(ImportVMTaskResponse response) {
        Integer percent = response.getSyncPercent();
        if (percent == null && response.getSyncDoneBytes() != null && response.getSyncTotalBytes() != null && response.getSyncTotalBytes() > 0) {
            return (int) Math.max(0, Math.min(100, Math.round(response.getSyncDoneBytes() * 100.0 / response.getSyncTotalBytes())));
        }
        return percent == null ? null : Math.max(0, Math.min(100, percent));
    }

    static void applyStoredSyncProgress(ImportVMTaskResponse response, ImportVMTaskVO task) {
        if (response == null || task == null || StringUtils.isBlank(task.getStatusJson())) {
            applySyncPhysicalFallback(response, task != null ? task.getDescription() : null);
            return;
        }
        Map<String, String> payload;
        try {
            payload = GsonHelper.getGson().fromJson(task.getStatusJson(), STATUS_PAYLOAD_TYPE);
        } catch (RuntimeException e) {
            applySyncPhysicalFallback(response, task.getDescription());
            return;
        }
        if (payload == null) {
            return;
        }
        response.setDisplayStep(resolveN2KCutoverDisplayStep(task,
                StringUtils.defaultIfBlank(payload.get("displaystep"), response.getDisplayStep())));
        response.setTransferPhase(payload.get("transferphase"));
        response.setTransferAverageBytesPerSecond(parseLong(payload.get("transferaveragebytespersecond")));
        response.setTransferBytes(parseLong(payload.get("transferbytes")));
        response.setTransferBytesPerSecond(parseLong(payload.get("transferbytespersecond")));
        response.setTransferSampledMs(parseLong(payload.get("transfersampledms")));
        response.setSyncProgressLabel(payload.get("syncprogresslabel"));
        response.setSyncDoneBytes(parseLong(payload.get("syncdonebytes")));
        response.setSyncTotalBytes(parseLong(payload.get("synctotalbytes")));
        response.setSyncPercent(parseInteger(payload.get("syncpercent")));
        response.setSyncCumulativeDoneBytes(parseLong(payload.get("synccumulativedonebytes")));
        response.setSyncCumulativeKnownBytes(parseLong(payload.get("synccumulativeknownbytes")));
        response.setSyncCumulativePercent(parseInteger(payload.get("synccumulativepercent")));
        if (response.getSyncDoneBytes() == null || response.getSyncTotalBytes() == null || response.getSyncPercent() == null) {
            applySyncPhysicalFallback(response, StringUtils.defaultIfBlank(payload.get("syncphysical"), task.getDescription()));
        }
    }

    static void applySyncPhysicalFallback(ImportVMTaskResponse response, String syncPhysical) {
        if (response == null || StringUtils.isBlank(syncPhysical)) {
            return;
        }
        Matcher matcher = PHYSICAL_PROGRESS.matcher(syncPhysical);
        if (!matcher.find()) {
            return;
        }
        long doneBytes = gibToBytes(matcher.group(1));
        long totalBytes = gibToBytes(matcher.group(2));
        Integer percent = parseInteger(matcher.group(3));
        response.setSyncDoneBytes(doneBytes);
        response.setSyncTotalBytes(totalBytes);
        response.setSyncPercent(percent);
        response.setSyncCumulativeDoneBytes(doneBytes);
        response.setSyncCumulativeKnownBytes(totalBytes);
        response.setSyncCumulativePercent(percent);
    }

    private static long gibToBytes(String value) {
        try {
            return Math.round(Double.parseDouble(value) * 1024 * 1024 * 1024);
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    private static Long parseLong(String value) {
        try {
            return StringUtils.isBlank(value) ? null : Long.parseLong(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Integer parseInteger(String value) {
        Long parsed = parseLong(value);
        return parsed != null ? parsed.intValue() : null;
    }

    static String resolveDisplayStep(ImportVMTaskVO task) {
        if (task == null) {
            return "-";
        }
        if (task.getState() == ImportVmTask.TaskState.Completed || StringUtils.equals(task.getV2kStep(), ImportVmTask.V2KStep.Completed.name())) {
            return "Migration Completed";
        }
        return resolveN2KCutoverDisplayStep(task, normalizeDisplayStep(task.getMigrationStep(), task.getV2kStep()));
    }

    static String resolveN2KCutoverDisplayStep(ImportVMTaskVO task, String displayStep) {
        if (ImportVmTask.MigrationTool.AblestackN2K.getValue().equals(task.getMigrationTool())
                && ImportVmTask.MigrationPhase.Phase2.getValue().equals(task.getCurrentPhase())
                && task.getState() != ImportVmTask.TaskState.Completed
                && StringUtils.equalsAnyIgnoreCase(displayStep, "Migration Completed", "MIGRATION_COMPLETED")) {
            return task.getState() == ImportVmTask.TaskState.Failed ? "phase2_failed" : "Cutover in progress";
        }
        return displayStep;
    }

    static String normalizeDisplayStep(String primaryStep, String fallbackStep) {
        String step = StringUtils.defaultIfBlank(primaryStep, fallbackStep);
        String normalized = StringUtils.lowerCase(StringUtils.trimToEmpty(step));
        if (StringUtils.isBlank(normalized) || "-".equals(normalized) || "unknown".equals(normalized)) {
            return "-";
        }
        if (normalized.contains("completed") || normalized.contains("success") || normalized.equals("done")) {
            return "Migration Completed";
        }
        if (normalized.contains("final") && normalized.contains("sync")) {
            return "Final Sync";
        }
        if (normalized.contains("final") && (normalized.contains("snap") || normalized.contains("recovery-point"))) {
            return "Final Snap";
        }
        if (StringUtils.equalsAny(normalized, "shutdown_source", "winpe", "winpe_done")) {
            return normalized;
        }
        if (normalized.contains("shutdown")) {
            return "Guest Shutdown";
        }
        if (normalized.contains("incr") && normalized.contains("sync")) {
            return "Incr Sync";
        }
        if (normalized.contains("incr") && (normalized.contains("snap") || normalized.contains("recovery-point"))) {
            return "Incr Snap";
        }
        if (normalized.contains("base") && normalized.contains("sync")) {
            return "Base Sync";
        }
        if (normalized.contains("base") && (normalized.contains("snap") || normalized.contains("recovery-point"))) {
            return "Base Snap";
        }
        if (normalized.contains("initramfs") || normalized.contains("winpe") || normalized.contains("bootstrap")) {
            return "Initramfs/WinPE";
        }
        if (normalized.contains("init") || normalized.contains("preflight") || normalized.contains("inventory")
                || normalized.contains("prepare")) {
            return "Init";
        }
        if (normalized.contains("cutover") || normalized.contains("define-target") || normalized.contains("cleanup")) {
            return "Migration Completed";
        }
        return step;
    }

}
