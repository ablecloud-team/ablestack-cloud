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

package org.apache.cloudstack.backup.ablestackveeam;

import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.apache.cloudstack.backup.Backup;
import org.apache.cloudstack.backup.ThirdPartyBackupManifest;
import org.json.JSONArray;
import org.json.JSONObject;
import org.apache.commons.lang3.StringUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.cloud.utils.Pair;
import com.cloud.utils.exception.CloudRuntimeException;
import com.cloud.utils.ssh.SshHelper;

/**
 * Standalone SSH/PowerShell client for the Veeam server that performs the operations
 * which have no Veeam REST API equivalent - notably exporting restore point disks to a
 * staging directory for NAS seed creation/restore.
 *
 * <p>Unlike {@link org.apache.cloudstack.backup.veeam.VeeamClient} (and its subclass
 * {@link AblestackVeeamClient}), this client does NOT authenticate against the Veeam
 * Enterprise Manager REST API (port 9398). It only opens an SSH session (port 22) and
 * runs PowerShell. That decouples disk export from Enterprise Manager so deployments
 * using the VBR REST API (port 9419) for queries do not need EM/9398 at all.</p>
 *
 * <p>PowerShell is delivered via {@code -EncodedCommand} (Base64 of UTF-16LE) so the
 * Windows SSH default shell (cmd.exe) cannot mangle PowerShell metacharacters such as
 * {@code |}, {@code { }} and {@code >}.</p>
 */
public class AblestackVeeamSshClient {

    protected Logger logger = LogManager.getLogger(getClass());

    private static final int SSH_PORT = 22;
    private static final int CONNECT_TIMEOUT_MS = 120000;
    private static final int KEX_TIMEOUT_MS = 120000;
    private static final int WAIT_TIMEOUT_MS = 3600000;

    private final String host;
    private final String username;
    private final String password;

    public AblestackVeeamSshClient(final String host, final String username, final String password) {
        this(host, username, password, false);
    }

    public AblestackVeeamSshClient(final String host, final String username, final String password, final boolean legacy) {
        if (StringUtils.isBlank(host)) {
            throw new CloudRuntimeException("Veeam SSH host is required for disk export");
        }
        if (legacy) {
            throw new CloudRuntimeException("Veeam 13 requires the PowerShell 7 module; legacy PSSnapin is not supported");
        }
        this.host = host;
        this.username = username;
        this.password = password;
    }

    /**
     * Live Veeam job names including Agent (computer) backup jobs.
     * Uses SSH/PowerShell only — does not require Enterprise Manager (9398).
     */
    public List<String> listBackupJobNames() {
        final List<String> cmds = Arrays.asList(
                "$names = @()",
                "Get-VBRJob -ErrorAction SilentlyContinue | ForEach-Object { if ($_.Name) { $names += $_.Name } }",
                "Get-VBRComputerBackupJob -ErrorAction SilentlyContinue | ForEach-Object { if ($_.Name) { $names += $_.Name } }",
                "if (-not $names -or $names.Count -eq 0) { Write-Output 'NO_JOBS'; Exit 0 }",
                "$names | Sort-Object -Unique | ForEach-Object { Write-Output $_ }"
        );
        final Pair<Boolean, String> response = executePowerShellCommands(cmds);
        if (response == null || !response.first()) {
            throw new CloudRuntimeException("Failed to list Veeam backup jobs over SSH");
        }
        final String payload = StringUtils.trimToEmpty(response.second());
        if (StringUtils.isBlank(payload) || payload.startsWith("NO_JOBS")) {
            return new ArrayList<>();
        }
        return Arrays.stream(payload.split("\\r?\\n"))
                .map(String::trim)
                .filter(StringUtils::isNotBlank)
                .filter(line -> !"NO_JOBS".equalsIgnoreCase(line))
                .distinct()
                .collect(Collectors.toList());
    }

    public void ensureHourlyParentJobSchedule(final String name, final int minute) {
        if (StringUtils.isBlank(name) || minute < 1 || minute > 59) {
            throw new CloudRuntimeException("A Veeam parent Job name and hourly minute are required");
        }
        final List<String> commands = Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$name=" + ps(name),
                "$jobs=@(Get-VBRComputerBackupJob -ErrorAction Stop | Where-Object { $_.Name -ceq $name })",
                "if ($jobs.Count -ne 1) { throw 'Exactly one Veeam parent Job must match the configured name' }",
                "$job=$jobs[0]",
                "$current=$job.ScheduleOptions",
                "$currentValid=$job.ScheduleEnabled -eq $true -and $null -ne $current -and " +
                        "[string]$current.Type -eq 'Periodically' -and " +
                        "[string]$current.PeriodicallyOptions.PeriodicallyKind -eq 'Hours' -and " +
                        "[int]$current.PeriodicallyOptions.FullPeriod -eq 1 -and " +
                        "[int]$current.PeriodicallyOptions.HourlyOffset -ge " + minute + " -and " +
                        "[int]$current.PeriodicallyOptions.HourlyOffset -le 59",
                "if (-not $currentValid) {",
                "$busy=@(Get-VBRComputerBackupJobSession -ErrorAction Stop | Where-Object { [string]$_.JobId -eq [string]$job.Id -and [string]$_.State -ne 'Stopped' })",
                "if ($busy.Count -ne 0) { throw 'Veeam parent Job is active; retry schedule configuration after it finishes' }",
                "$period=New-VBRPeriodicallyOptions -FullPeriod 1 -PeriodicallyKind Hours -HourlyOffset " + minute,
                "$schedule=if ($null -eq $job.ScheduleOptions) { New-VBRServerScheduleOptions -Type Periodically -PeriodicallyOptions $period } else { Set-VBRServerScheduleOptions -Options $job.ScheduleOptions -Type Periodically -PeriodicallyOptions $period }",
                "if ($null -eq $schedule) { throw 'Veeam parent Job schedule options were not returned' }",
                "Set-VBRComputerBackupJob -Job $job -ScheduleOptions $schedule -EnableSchedule | Out-Null",
                "}",
                "$verified=@(Get-VBRComputerBackupJob -ErrorAction Stop | Where-Object { [string]$_.Id -eq [string]$job.Id -and $_.Name -ceq $name })",
                "if ($verified.Count -ne 1 -or $verified[0].ScheduleEnabled -ne $true) { throw 'Veeam parent Job schedule enable is unconfirmed' }",
                "$actual=$verified[0].ScheduleOptions",
                "if ($null -eq $actual -or [string]$actual.Type -ne 'Periodically' -or " +
                        "[string]$actual.PeriodicallyOptions.PeriodicallyKind -ne 'Hours' -or " +
                        "[int]$actual.PeriodicallyOptions.FullPeriod -ne 1 -or " +
                        "[int]$actual.PeriodicallyOptions.HourlyOffset -lt " + minute + " -or " +
                        "[int]$actual.PeriodicallyOptions.HourlyOffset -gt 59" +
                        ") { throw 'Veeam parent Job must run after the Mold VM schedule' }",
                "Write-Output 'SCHEDULE_ENABLED'");
        final Pair<Boolean, String> response = executePowerShellCommands(commands);
        if (response == null || !response.first() || !StringUtils.contains(response.second(), "SCHEDULE_ENABLED")) {
            throw new CloudRuntimeException("Unable to confirm the Veeam parent Job hourly schedule for " + name);
        }
    }

    /**
     * List restore points for a VM display/object name via SSH/PowerShell.
     */
    public List<Backup.RestorePoint> listRestorePointsForVmDisplayName(final String vmDisplayName) {
        final String escapedName = vmDisplayName.replace("'", "''");
        final List<String> cmds = Arrays.asList(
                "$jobMap = @{}",
                "Get-VBRJob -ErrorAction SilentlyContinue | ForEach-Object { $jobMap[$_.Id.ToString()] = $_.Name; if ($_.Id.Guid) { $jobMap[$_.Id.Guid] = $_.Name } }",
                "Get-VBRComputerBackupJob -ErrorAction SilentlyContinue | ForEach-Object { $jobMap[$_.Id.ToString()] = $_.Name; if ($_.Id.Guid) { $jobMap[$_.Id.Guid] = $_.Name } }",
                // Host Agent jobs register under computer/job name, not guest i-*-VM names.
                String.format("$needle = '%s'; $points = Get-VBRRestorePoint | Where-Object {", escapedName),
                "  $jn = [string]$_.JobName; $nm = [string]$_.Name; $vn = [string]$_.VmName;",
                "  ($vn -eq $needle) -or ($nm -like ('*'+$needle+'*')) -or ($jn -eq $needle) -or ($jn -like ('*'+$needle+'*'))",
                "}",
                "if (-not $points) { Write-Output 'NO_RESTORE_POINTS'; Exit 0 }",
                "$points | Sort-Object CreationTime -Descending | ForEach-Object {",
                "  Write-Output $_.Id.Guid",
                "  Write-Output $_.CreationTime.ToString('yyyy-MM-ddTHH:mm:ss')",
                "  Write-Output $_.Type",
                "  $jn = [string]$_.JobName",
                "  if ([string]::IsNullOrWhiteSpace($jn) -and $_.JobId) {",
                "    $key = [string]$_.JobId",
                "    if ($jobMap.ContainsKey($key)) { $jn = $jobMap[$key] }",
                "  }",
                "  if ([string]::IsNullOrWhiteSpace($jn)) { $jn = '' }",
                "  Write-Output $jn",
                "  Write-Output '-----'",
                "}"
        );
        final Pair<Boolean, String> response = executePowerShellCommands(cmds);
        if (response == null || !response.first()) {
            throw new CloudRuntimeException(String.format("Failed to list Veeam restore points for [%s] over SSH", vmDisplayName));
        }
        final String payload = StringUtils.trimToEmpty(response.second());
        if (StringUtils.isBlank(payload) || payload.startsWith("NO_RESTORE_POINTS")) {
            return new ArrayList<>();
        }
        final List<Backup.RestorePoint> restorePoints = new ArrayList<>();
        for (final String block : payload.split("-----\r\n")) {
            final String[] parts = block.trim().split("\r\n");
            if (parts.length < 3) {
                continue;
            }
            try {
                final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
                final Date created = fmt.parse(parts[1].trim());
                final Backup.RestorePoint restorePoint = new Backup.RestorePoint(parts[0].trim(), created, parts[2].trim(), null, null);
                if (parts.length >= 4) {
                    restorePoint.setJobName(StringUtils.trimToNull(parts[3]));
                }
                restorePoints.add(restorePoint);
            } catch (ParseException e) {
                logger.warn("Skipping unparseable Veeam restore point block: {}", block);
            }
        }
        return restorePoints;
    }

    /**
     * NetBackup-style existence check: true if this restore-point GUID is still in Veeam.
     * Checks Get-VBRRestorePoint and Get-VBRObjectRestorePoint (Agent OibId).
     */
    public boolean restorePointExists(final String restorePointId) {
        if (StringUtils.isBlank(restorePointId)) {
            return false;
        }
        final String escapedId = restorePointId.replace("'", "''").trim().replace("{", "").replace("}", "");
        final List<String> cmds = Arrays.asList(
                "$want = '" + escapedId + "'.ToLower()",
                "function Rp-Match($rp) {",
                "  if ($null -eq $rp) { return $false }",
                "  $id = $rp.Id; if ($id -is [guid]) { $id = $id.Guid }",
                "  return ([string]$id).Trim('{}').ToLower() -eq $want",
                "}",
                "$hit = $false",
                "foreach ($b in @(Get-VBRBackup -ErrorAction SilentlyContinue)) {",
                "  foreach ($cand in @($b | Get-VBRRestorePoint -ErrorAction SilentlyContinue)) {",
                "    if (Rp-Match $cand) { $hit = $true; break }",
                "  }",
                "  if ($hit) { break }",
                "}",
                "if (-not $hit) {",
                "  $hit = [bool](Get-VBRRestorePoint -ErrorAction SilentlyContinue | Where-Object { Rp-Match $_ } | Select-Object -First 1)",
                "}",
                "if (-not $hit) {",
                "  $hit = [bool](Get-VBRObjectRestorePoint -ErrorAction SilentlyContinue | Where-Object { Rp-Match $_ } | Select-Object -First 1)",
                "}",
                "if ($hit) { Write-Output 'EXISTS' } else { Write-Output 'MISSING' }"
        );
        final Pair<Boolean, String> response = executePowerShellCommands(cmds);
        if (response == null || !response.first()) {
            // Probe failure must not delete (NetBackup would also keep on API error).
            throw new CloudRuntimeException(String.format(
                    "Failed to probe Veeam restore point [%s] over SSH", restorePointId));
        }
        final String payload = StringUtils.trimToEmpty(response.second());
        return payload.contains("EXISTS");
    }

    /** Change only SelectedFilesOptions after proving that the current selection is a generated parent marker. */
    public boolean synchronizeStagingPath(String name, String host, String previous, String target, String action) {
        if (!java.util.Set.of("CHECK", "APPLY", "VERIFY").contains(action)) { throw new CloudRuntimeException("Invalid staging synchronization action"); }
        String suffix = "/ablestack-veeam/bootstrap/" + host.replaceAll("[^A-Za-z0-9._-]", "_") + "/" + name.replaceAll("[^A-Za-z0-9._-]", "_");
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$name=" + ps(name) + "; $target=" + ps(target) + "; $previous=" + ps(previous) + "; $suffix=" + ps(suffix) + "; $action=" + ps(action),
                "$jobs=@(Get-VBRComputerBackupJob -ErrorAction Stop | Where-Object { $_.Name -ceq $name })",
                "if ($jobs.Count -ne 1) { throw 'Staging synchronization requires one exact parent Job' }",
                "$job=$jobs[0]; $options=$job.SelectedFilesOptions",
                "if ([string]$job.BackupType -cne 'SelectedFiles' -or -not $options -or -not $options.BackupSelectedFiles -or $options.BackupOS -or $options.BackupPersonalFiles) { throw 'Parent Job is not scoped to selected marker files' }",
                "$selected=@($options.SelectedFiles)",
                "if ($selected.Count -ne 1) { throw 'Parent Job has custom SelectedFiles; automatic replacement was refused' }",
                "$current=[string]$selected[0]",
                "if ($current -ceq $target) { Write-Output 'ABLESTACK_JSON:{\"changed\":false}'; return }",
                "if ($action -eq 'VERIFY') { throw 'Veeam parent path verification failed' }",
                "if (-not $current.EndsWith($suffix,[StringComparison]::Ordinal)) { throw 'Veeam parent selection is not a generated staging path' }",
                "$busy=@(Get-VBRComputerBackupJobSession -ErrorAction Stop | Where-Object { [string]$_.JobId -eq [string]$job.Id -and [string]$_.State -ne 'Stopped' })",
                "if ($busy.Count -ne 0) { throw 'Veeam parent Job is active; retry after its scripts finish' }",
                "if ($action -eq 'CHECK') { Write-Output 'ABLESTACK_JSON:{\"changed\":true}'; return }",
                "$parameters=@{OSPlatform='Linux';BackupSelectedFiles=$true;SelectedFiles=@($target)}",
                "if (@($options.IncludeMask).Count -gt 0) { $parameters.IncludeMask=@($options.IncludeMask) }",
                "if (@($options.ExcludeMask).Count -gt 0) { $parameters.ExcludeMask=@($options.ExcludeMask) }",
                "$files=New-VBRSelectedFilesBackupOptions @parameters",
                "function Snapshot-Options($value) { $state=[ordered]@{}; foreach ($prop in @($value.PSObject.Properties | Sort-Object Name)) { if ($prop.Name -ceq 'SelectedFiles') { continue }; if ($prop.Name -in @('IncludeMask','ExcludeMask')) { $state[$prop.Name]=if ($null -eq $prop.Value) { @() } else { @($prop.Value) } } else { $state[$prop.Name]=$prop.Value } }; return ($state | ConvertTo-Json -Compress -Depth 20) }",
                "$before=Snapshot-Options $options",
                "$after=Snapshot-Options $files",
                "if ($before -cne $after) { throw 'Custom SelectedFiles options cannot be preserved automatically' }",
                "$latest=@(Get-VBRComputerBackupJob -ErrorAction Stop | Where-Object { [string]$_.Id -eq [string]$job.Id -and $_.Name -ceq $name })",
                "if ($latest.Count -ne 1 -or @($latest[0].SelectedFilesOptions.SelectedFiles).Count -ne 1 -or [string]$latest[0].SelectedFilesOptions.SelectedFiles[0] -cne $current) { throw 'Veeam parent selection changed concurrently; retry' }",
                "Set-VBRComputerBackupJob -Job $latest[0] -SelectedFilesOptions $files | Out-Null",
                "$verified=@(Get-VBRComputerBackupJob -ErrorAction Stop | Where-Object { [string]$_.Id -eq [string]$job.Id -and $_.Name -ceq $name })",
                "if ($verified.Count -ne 1 -or @($verified[0].SelectedFilesOptions.SelectedFiles).Count -ne 1 -or [string]$verified[0].SelectedFilesOptions.SelectedFiles[0] -cne $target) { throw 'Veeam parent path update is unconfirmed; retry activation to reread it' }",
                "Write-Output 'ABLESTACK_JSON:{\"changed\":true}'"));
        return result.getBoolean("changed");
    }

    public boolean volumeSourceReady(String templateName) {
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "Get-Command Copy-VBRComputerBackupJob -ErrorAction Stop | Out-Null",
                "Get-Command Remove-VBRComputerBackupJob -ErrorAction Stop | Out-Null",
                "if (-not (Get-Command Set-VBRComputerBackupJob -ErrorAction Stop).Parameters.ContainsKey('UseSnapshotlessFileLevelBackup')) { throw 'Linux staging requires snapshot-less file-level backup support' }",
                "$jobs=@(Get-VBRComputerBackupJob -Name " + ps(templateName) + ")",
                "if ($jobs.Count -ne 1) { throw 'Volume staging requires one existing Linux Agent template job' }",
                "$sessions=" + volumeJobSessions("$jobs[0]"),
                "$busy=@($sessions | Where-Object { [string]$_.State -ne 'Stopped' })",
                "Write-Output ('ABLESTACK_JSON:' + (@{ready=($busy.Count -eq 0)} | ConvertTo-Json -Compress))"));
        return result.getBoolean("ready");
    }

    public boolean volumeSourceReady(String templateName, String sourceHost) {
        return volumeResult(VeeamHostJobTransfer.readyCommands(templateName, sourceHost)).getBoolean("ready");
    }

    /** Called before submission intent is saved; this method does not contact Veeam. */
    public void prepareVolumeArtifact(String templateName, ThirdPartyBackupManifest.Artifact artifact) {
        VeeamHostJobTransfer.prepare(artifact, templateName);
    }

    /** New artifacts reuse a fixed Host Job. Legacy artifacts retain their original child Job protocol. */
    public ThirdPartyBackupManifest.Artifact backupVolumeArtifact(String templateName, String sourceIp,
            ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        return backupVolumeArtifact(templateName, sourceIp, artifact, metadata, true);
    }

    public ThirdPartyBackupManifest.Artifact recoverVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        return backupVolumeArtifact(null, null, artifact, metadata, false);
    }

    public ThirdPartyBackupManifest.Artifact linkVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, boolean metadata, String jobId) {
        try { java.util.UUID.fromString(jobId); }
        catch (IllegalArgumentException e) { throw new CloudRuntimeException("Veeam requires an external session UUID", e); }
        artifact.jobId = jobId;
        return recoverVolumeArtifact(artifact, metadata);
    }

    private ThirdPartyBackupManifest.Artifact backupVolumeArtifact(String templateName, String sourceIp,
            ThirdPartyBackupManifest.Artifact artifact, boolean metadata, boolean submit) {
        if (VeeamHostJobTransfer.PROTOCOL.equals(artifact.transferProtocol)) {
            return VeeamHostJobTransfer.result(volumeResult(VeeamHostJobTransfer.commands(
                    submit ? "SUBMIT" : "RECOVER", templateName, sourceIp, artifact, metadata, false)), artifact);
        }
        if (artifact.transferProtocol != null) { throw new CloudRuntimeException("Unsupported Veeam artifact transfer protocol"); }
        String name = volumeJobName(artifact, metadata);
        List<String> commands = new ArrayList<>();
        commands.add("$ErrorActionPreference='Stop'");
        commands.add("$name=" + ps(name));
        commands.add("$names=" + volumeJobNames(artifact, metadata));
        commands.add("$submissionAttempted=" + (submit && StringUtils.isBlank(artifact.jobId) ? "$false" : "$true"));
        commands.add("try {");
        commands.add("$jobs=@(Get-VBRComputerBackupJob -ErrorAction Stop | Where-Object { $names -ccontains $_.Name })");
        commands.add("if ($jobs.Count -gt 1) { throw 'Artifact job name is ambiguous' }");
        commands.add("$job=$jobs | Select-Object -First 1");
        commands.add("if ($job) { $name=[string]$job.Name }");
        if (!submit && StringUtils.isBlank(artifact.jobId)) {
            commands.add("$sessions=@(); if ($job) { $sessions=" + volumeJobSessions("$job") + " }");
            commands.add("if ($sessions.Count -eq 0) { Write-Output 'ABLESTACK_JSON:{\"jobId\":null}'; return }");
            commands.add("if ($sessions.Count -ne 1) { throw 'Artifact recovery session is ambiguous' }");
            commands.add("$session=$sessions[0]");
        } else if (StringUtils.isBlank(artifact.jobId)) {
            commands.add("if ($job) { $submissionAttempted=$true }");
            commands.add("if (-not $job) {");
            commands.add("  $template=Get-VBRComputerBackupJob -Name " + ps(templateName));
            commands.add("  if (@($template).Count -ne 1) { throw 'Linux Agent template job is ambiguous or missing' }");
            commands.add("  $computer=" + discoveredComputers("(@($_.IPAddress)+@($_.IpAddresses)) -contains " + ps(sourceIp)));
            commands.add("  if ($computer.Count -ne 1) { throw ('Source Host must resolve to one discovered Linux Agent computer; unique ObjectID count: ' + $computer.Count) }");
            // Linux Agent scope accepts directories; include exactly this payload file within its directory.
            final java.nio.file.Path artifactPath = java.nio.file.Path.of(artifact.path);
            commands.add("  $files=New-VBRSelectedFilesBackupOptions -OSPlatform Linux -BackupSelectedFiles -SelectedFiles @(" +
                    ps(metadata ? artifact.path : artifactPath.getParent().toString()) + ")" +
                    (metadata ? "" : " -IncludeMask @(" + ps(artifactPath.getFileName().toString()) + ")"));
            commands.add("  $scripts=New-VBRJobScriptOptions");
            // A cloned template may carry a schedule until configuration succeeds; preserve uncertainty after cloning.
            commands.add("  $submissionAttempted=$true");
            commands.add("  Copy-VBRComputerBackupJob -Job $template -Name $name -Description " + ps("Mold logical backup " + artifact.backupUuid) + " | Out-Null");
            commands.add("  $job=Get-VBRComputerBackupJob -Name $name");
            commands.add("  Set-VBRComputerBackupJob -Job $job -BackupObject $computer -BackupType SelectedFiles -SelectedFilesOptions $files -ScriptOptions $scripts -EnableSchedule:$false -UseSnapshotlessFileLevelBackup | Out-Null");
            commands.add("  $job=Get-VBRComputerBackupJob -Name $name");
            commands.add("  if (@($job).Count -ne 1) { throw 'Updated artifact Job configuration is unconfirmed' }");
            commands.add("}");
            commands.add("$sessions=" + volumeJobSessions("$job"));
            commands.add("if ($sessions.Count -eq 0) { $submissionAttempted=$true; $sessions=@(Start-VBRComputerBackupJob -Job $job -FullBackup -RunAsync) }");
            commands.add("if ($sessions.Count -ne 1) { throw 'Child job must have exactly one session; automatic resubmission is unsafe' }");
            commands.add("$session=$sessions[0]");
        } else {
            commands.add("if (-not $job) { throw 'External artifact backup job is missing' }");
            commands.add("$id=" + ps(artifact.jobId));
            commands.add("$sessions=" + volumeJobSessions("$job"));
            commands.add("$sessions=@($sessions | Where-Object { [string]$_.Id -eq $id })");
            commands.add("if ($sessions.Count -ne 1) { throw 'External session does not match the exact artifact backup job' }");
            commands.add("$session=$sessions[0]");
        }
        commands.add("$out=@{jobId=[string]$session.Id;completed=$false}");
        commands.add("if ([string]$session.State -eq 'Stopped') {");
        commands.add("  $out.terminal=$true");
        commands.add("  if ([string]$session.Result -ne 'Success') { $out.failure='Child backup failed: '+[string]$session.Result }");
        commands.add("  else {");
        commands.add("  $backup=Get-VBRBackup -Name $name");
        commands.add("  $points=@(Get-VBRRestorePoint -Backup $backup)");
        commands.add("  if ($points.Count -eq 1) { $out.completed=$true; $out.externalId=[string]$points[0].Id; $out.backupTime=$points[0].CreationTime.ToUniversalTime().ToString('o') }");
        commands.add("  elseif ($points.Count -gt 1) { throw 'Child restore point is ambiguous' }");
        commands.add("  }");
        commands.add("}");
        commands.add("Write-Output ('ABLESTACK_JSON:' + ($out | ConvertTo-Json -Compress))");
        commands.add("} catch { if (!$submissionAttempted) { Write-Output ('ABLESTACK_JSON:' + (@{notSubmitted=$true;failure=$_.Exception.Message} | ConvertTo-Json -Compress)); return }; throw }");
        JSONObject result = volumeResult(commands);
        if (result.optBoolean("notSubmitted", false)) {
            throw new org.apache.cloudstack.backup.ThirdPartyBackupSubmissionException(result.optString("failure", "Veeam backup was not submitted"));
        }
        if (result.isNull("jobId")) { return null; }
        artifact.jobId = result.getString("jobId");
        artifact.completed = result.getBoolean("completed");
        artifact.externalId = result.optString("externalId", null);
        artifact.backupTime = result.optString("backupTime", null);
        artifact.externalTerminal = result.optBoolean("terminal", false);
        artifact.externalFailure = result.optString("failure", null);
        return artifact;
    }

    private static String volumeJobSessions(String job) {
        // A named lookup throws when a Job has never run. Enumeration preserves an
        // empty result while real query failures still stop submission and cleanup.
        return "@(Get-VBRComputerBackupJobSession -ErrorAction Stop | Where-Object { [string]$_.JobId -eq [string]" + job + ".Id })";
    }

    private static String volumeJobName(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        // Veeam Linux Agent job names allow at most 50 characters. Hash the full
        // identity instead of truncating UUIDs, paths or the distinguishing suffix.
        String identity = artifact.backupUuid + "|" + (metadata ? "metadata" : "volume|" + artifact.path);
        return "ABLESTACK-" + (metadata ? "M-" : "V-") + java.util.UUID.nameUUIDFromBytes(
                identity.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    private static String legacyVolumeJobName(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        return "ABLESTACK-" + artifact.backupUuid + "-" + (metadata ? "metadata" :
                java.util.UUID.nameUUIDFromBytes(artifact.path.getBytes(StandardCharsets.UTF_8)).toString());
    }

    private static String volumeJobNames(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        // Legacy names are lookup-only; never create another job during recovery.
        return "@(" + ps(volumeJobName(artifact, metadata)) + "," + ps(legacyVolumeJobName(artifact, metadata)) + ")";
    }

    /** A successful, exact child catalog query is required before reporting absence. */
    public boolean volumeArtifactExists(ThirdPartyBackupManifest.Artifact artifact) {
        requireKnownVolumeProtocol(artifact);
        if (VeeamHostJobTransfer.PROTOCOL.equals(artifact.transferProtocol)) {
            return volumeResult(VeeamHostJobTransfer.commands("EXISTS", null, null, artifact, false, false)).getBoolean("exists");
        }
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$names=" + volumeJobNames(artifact, false) + "+" + volumeJobNames(artifact, true),
                "$backups=@(Get-VBRBackup -Name $names | Where-Object { $names -contains $_.Name })",
                "$points=@($backups | Get-VBRRestorePoint)",
                "$id=" + ps(artifact.externalId.replace("{", "").replace("}", "").toLowerCase(Locale.ROOT)),
                "$exists=[bool]($points | Where-Object { ([string]$_.Id).Trim('{}').ToLower() -eq $id } | Select-Object -First 1)",
                "if (-not $exists) { $exists=[bool](Get-VBRBackup | Get-VBRRestorePoint | Where-Object { ([string]$_.Id).Trim('{}').ToLower() -eq $id } | Select-Object -First 1) }",
                "Write-Output ('ABLESTACK_JSON:' + (@{exists=$exists} | ConvertTo-Json -Compress))"));
        return result.getBoolean("exists");
    }

    /** Remove only a completed temporary Job, preserving the exact independently deletable backup. Called after the DB commit. */
    public void retireVolumeArtifactJob(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        if (artifact == null || !artifact.completed || artifact.submissionPending || StringUtils.isNotBlank(artifact.externalFailure)
                || StringUtils.isBlank(artifact.path)) {
            throw new CloudRuntimeException("Veeam job retirement requires a committed successful artifact");
        }
        requireKnownVolumeProtocol(artifact);
        if (VeeamHostJobTransfer.PROTOCOL.equals(artifact.transferProtocol)) {
            JSONObject result = volumeResult(VeeamHostJobTransfer.commands("COMMIT", null, null, artifact, metadata, false));
            if (!result.optBoolean("retired", false) || !artifact.externalId.equalsIgnoreCase(result.optString("externalId"))) {
                throw new CloudRuntimeException("Veeam did not confirm Detach with the exact backup and fixed Host Job preserved");
            }
            return;
        }
        final String pointId;
        try {
            java.util.UUID.fromString(artifact.backupUuid);
            java.util.UUID.fromString(artifact.jobId);
            pointId = java.util.UUID.fromString(artifact.externalId).toString();
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new CloudRuntimeException("Veeam job retirement requires exact backup, session and restore-point UUIDs", e);
        }
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$names=" + volumeJobNames(artifact, metadata),
                "$point=" + ps(pointId),
                "function Read-OwnedBackup {",
                "  $backups=@(Get-VBRBackup -Name $names | Where-Object { $names -ccontains $_.Name })",
                "  if ($backups.Count -ne 1) { throw 'Temporary Job must retain one independently owned backup' }",
                "  $points=@(Get-VBRRestorePoint -Backup $backups[0])",
                "  if ($points.Count -ne 1 -or ([string]$points[0].Id).Trim('{}').ToLowerInvariant() -ne $point) { throw 'Temporary Job restore point differs from the committed artifact' }",
                "  return $backups[0]",
                "}",
                "$before=Read-OwnedBackup",
                "$jobs=@(Get-VBRComputerBackupJob | Where-Object { $names -ccontains $_.Name })",
                "if ($jobs.Count -gt 1) { throw 'Temporary Job name is ambiguous' }",
                "if ($jobs.Count -eq 1) {",
                "  $job=$jobs[0]",
                "  if ([string]$job.Description -cne " + ps("Mold logical backup " + artifact.backupUuid) + ") { throw 'Temporary Job ownership differs from the committed artifact' }",
                "  if ([string]::IsNullOrWhiteSpace([string]$before.JobId) -or ([string]$before.JobId).Trim('{}') -ne ([string]$job.Id).Trim('{}')) { throw 'Retained backup belongs to another Job' }",
                "  $sessions=" + volumeJobSessions("$job"),
                "  if ($sessions.Count -ne 1 -or ([string]$sessions[0].Id).Trim('{}') -ne " + ps(java.util.UUID.fromString(artifact.jobId).toString())
                        + " -or [string]$sessions[0].State -ne 'Stopped' -or [string]$sessions[0].Result -ne 'Success') { throw 'Temporary Job must have exactly the committed successful session and no active work' }",
                "  Remove-VBRComputerBackupJob -Job $job -Confirm:$false | Out-Null",
                "}",
                "if (@(Get-VBRComputerBackupJob | Where-Object { $names -ccontains $_.Name }).Count -ne 0) { throw 'Temporary Job removal has not completed' }",
                "$after=Read-OwnedBackup",
                "if ([string]$before.Id -ne [string]$after.Id) { throw 'Retained backup identity changed during Job cleanup' }",
                "Write-Output ('ABLESTACK_JSON:' + (@{retired=$true;externalId=$point} | ConvertTo-Json -Compress))"));
        if (!result.optBoolean("retired", false) || !pointId.equalsIgnoreCase(result.optString("externalId"))) {
            throw new CloudRuntimeException("Veeam did not confirm Job removal with its exact backup preserved");
        }
    }

    /** Child jobs have one independent Full restore point; never erase a template or a multi-point backup. */
    public boolean deleteVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        return deleteVolumeArtifact(artifact, metadata, false);
    }

    public boolean deleteVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, boolean metadata, boolean policyExpiration) {
        requireKnownVolumeProtocol(artifact);
        if (VeeamHostJobTransfer.PROTOCOL.equals(artifact.transferProtocol)) {
            return volumeResult(VeeamHostJobTransfer.commands("DELETE", null, null, artifact, metadata, policyExpiration)).getBoolean("deleted");
        }
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$names=" + volumeJobNames(artifact, metadata),
                "$jobs=@(Get-VBRComputerBackupJob | Where-Object { $names -ccontains $_.Name })",
                "if ($jobs.Count -gt 1) { throw 'Artifact job name is ambiguous' }",
                "if ($jobs.Count -eq 1) {",
                "  $sessions=" + volumeJobSessions("$jobs[0]"),
                "  $busy=@($sessions | Where-Object { [string]$_.State -ne 'Stopped' })",
                "  if ($busy.Count -ne 0) { throw 'Artifact job is still active' }",
                "}",
                "$backups=@(Get-VBRBackup -Name $names | Where-Object { $names -ccontains $_.Name })",
                "if ($backups.Count -gt 1) { throw 'Artifact backup name is ambiguous' }",
                "if ($backups.Count -eq 0 -and " + (StringUtils.isNotBlank(artifact.externalId) ? "$true" : "$false") + ") {",
                "  $saved=Get-VBRBackup | Get-VBRRestorePoint | Where-Object { ([string]$_.Id).Trim('{}').ToLower() -eq "
                        + ps(StringUtils.defaultString(artifact.externalId).replace("{", "").replace("}", "").toLowerCase(Locale.ROOT)) + " } | Select-Object -First 1",
                "  if ($saved) { throw 'Artifact backup was renamed or moved; reconcile it before deletion' }",
                "}",
                "foreach ($backup in $backups) {",
                "  $points=@(Get-VBRRestorePoint -Backup $backup)",
                "  if ($points.Count -ne 0 -and " + (policyExpiration ? "$true" : "$false")
                        + ") { throw 'Artifact is still retained by Veeam; expiration cleanup must not erase it' }",
                "  if ($points.Count -gt 1) { throw 'Refusing to erase a backup with more than one artifact restore point' }",
                "  if ($points.Count -eq 1 -and " + (StringUtils.isNotBlank(artifact.externalId) ? "$true" : "$false")
                        + " -and ([string]$points[0].Id).Trim('{}').ToLower() -ne "
                        + ps(StringUtils.defaultString(artifact.externalId).replace("{", "").replace("}", "").toLowerCase(Locale.ROOT))
                        + ") { throw 'Artifact restore point differs from the saved catalog reference' }",
                "  Remove-VBRBackup -Backup $backup -FromDisk -Confirm:$false | Out-Null",
                "}",
                "if (@(Get-VBRBackup -Name $names | Where-Object { $names -ccontains $_.Name }).Count -ne 0) { throw 'Artifact backup deletion has not completed' }",
                "if ($jobs.Count -eq 1) { Remove-VBRComputerBackupJob -Job $jobs[0] -Confirm:$false | Out-Null }",
                "Write-Output ('ABLESTACK_JSON:' + (@{deleted=$true} | ConvertTo-Json -Compress))"));
        return result.getBoolean("deleted");
    }

    /** Release only a proven terminal attempt; uncertain submissions retain ownership and block reuse. */
    public void abortVolumeArtifact(ThirdPartyBackupManifest.Artifact artifact, boolean metadata) {
        requireKnownVolumeProtocol(artifact);
        if (!VeeamHostJobTransfer.PROTOCOL.equals(artifact.transferProtocol)) { return; }
        if (!volumeResult(VeeamHostJobTransfer.commands("ABORT", null, null, artifact, metadata, false)).getBoolean("released")) {
            throw new CloudRuntimeException("Veeam failed artifact still owns its fixed Host Job");
        }
    }

    private void requireKnownVolumeProtocol(ThirdPartyBackupManifest.Artifact artifact) {
        if (artifact.transferProtocol != null && !VeeamHostJobTransfer.PROTOCOL.equals(artifact.transferProtocol)) {
            throw new CloudRuntimeException("Unsupported Veeam artifact transfer protocol");
        }
    }

    private JSONObject volumeResult(List<String> commands) {
        Pair<Boolean, String> response = executePowerShellCommands(commands);
        if (response == null || !response.first()) {
            throw new CloudRuntimeException("Veeam volume operation failed: " + (response == null ? "no response" : response.second()));
        }
        return Arrays.stream(response.second().split("\\r?\\n")).map(String::trim).filter(line -> line.startsWith("ABLESTACK_JSON:"))
                .map(line -> new JSONObject(line.substring("ABLESTACK_JSON:".length()))).findFirst()
                .orElseThrow(() -> new CloudRuntimeException("Veeam volume operation did not return a job reference"));
    }

    /** Agent file restore requires the FLR object to remain in the same PowerShell session. */
    static String volumeRestoreTaskCommands() {
        return String.join("\n",
                "function Restore-TaskResult($task) {",
                "  $value=[string]$task.Status; if (!$value) { $value=[string]$task.Info.Status }",
                "  if (!$value) { $value=[string]$task.Result }; if (!$value) { $value=[string]$task.Info.Result }; return $value",
                "}",
                "function Find-RestoreTask($taskId,$parentId) {",
                "  if ($parentId) {",
                "    $parents=@(Get-VBRRestoreSession -Id ([guid]$parentId) -ErrorAction Stop)",
                "    if ($parents.Count -ne 1) { throw 'Exact restore parent is missing or ambiguous' }",
                "    $tasks=@($parents[0].GetTaskSessions() | Where-Object { ([string]$_.Id).Trim('{}') -eq $taskId })",
                "    if ($tasks.Count -ne 1 -or ([string]$tasks[0].JobSessId).Trim('{}') -ne ([string]$parents[0].Id).Trim('{}')) { throw 'Exact file restore task or parent ownership is unconfirmed' }",
                "    return $tasks[0]",
                "  }",
                "  try { $legacy=@(Get-VBRRestoreSession -Id ([guid]$taskId) -ErrorAction Stop) } catch { $legacy=@() }",
                "  if ($legacy.Count -eq 1) { return $legacy[0] }",
                "  $matches=@(); foreach ($parent in @(Get-VBRRestoreSession -ErrorAction Stop)) {",
                "    if (-not $parent.PSObject.Methods['GetTaskSessions']) { continue }",
                "    foreach ($task in @($parent.GetTaskSessions())) {",
                "      if (([string]$task.Id).Trim('{}') -eq $taskId -and ([string]$task.JobSessId).Trim('{}') -eq ([string]$parent.Id).Trim('{}')) { $matches += $task }",
                "    }",
                "  }",
                "  if ($matches.Count -ne 1) { throw 'Exact file restore task is missing or ambiguous' }; return $matches[0]",
                "}");
    }

    public org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result restoreVolumeArtifact(
            org.apache.cloudstack.backup.ThirdPartyBackupRestore.Request request, String destinationHost, String destinationIp,
            boolean recoverOnly) {
        if (!request.jobId.matches("[A-Za-z0-9_.-]+") || request.sequence < 0) {
            throw new CloudRuntimeException("Invalid Veeam volume restore identity");
        }
        String name = java.nio.file.Path.of(request.artifact.path).getFileName().toString();
        String destination = java.nio.file.Path.of(request.destination).getParent().toString();
        String key = request.jobId + "-" + request.sequence;
        boolean retrySourceRead = !request.metadata && name.endsWith(".qcow2");
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                volumeRestoreTaskCommands(),
                "$root=Join-Path $env:ProgramData 'ABLESTACK/Mold/volume-restore'",
                "[System.IO.Directory]::CreateDirectory($root) | Out-Null",
                "$receipt=Join-Path $root " + ps(key + ".json"),
                "function Restore-Failure($session,$result) { $messages=@('Veeam artifact restore ended with '+$result); "
                        + "$reason=[string]$session.Info.Reason; "
                        + "try { "
                        + "$records=@($session.Logger.GetLog().UpdatedRecords | Select-Object -Last 20 "
                        + "| ForEach-Object { (([string]$_.Title)+' '+([string]$_.Description)).Trim() } | Where-Object { $_ }); "
                        + "$messages += @($records | Where-Object { $_ -match '(?i)POSIX: Failed to read data' }); "
                        + "if ($reason) { $messages += $reason }; $messages += $records } "
                        + "catch { if ($reason) { $messages += $reason } }; "
                        + "$text=($messages | Select-Object -Unique) -join '; '; if ($text.Length -gt 2048) { $text=$text.Substring(0,2048) }; return $text }",
                "function Get-ExactArtifactItem($flr) {",
                "  $queriedItems=@(Get-VBRLinuxGuestItem -LinuxFlrObject $flr -Path " + ps(request.artifact.path) + ")",
                "  $items=@($queriedItems | Where-Object { [string]$_.Name -ceq " + ps(name)
                        + " -and [string]$_.Path -ceq " + ps(request.artifact.path) + " })",
                "  if ($items.Count -ne 1) { $names=(@($queriedItems | Select-Object -First 10 | ForEach-Object { [string]$_.Name }) -join ','); "
                        + "$paths=(@($queriedItems | Select-Object -First 10 | ForEach-Object { [string]$_.Path }) -join ','); "
                        + "if ($names.Length -gt 512) { $names=$names.Substring(0,512) }; if ($paths.Length -gt 512) { $paths=$paths.Substring(0,512) }; "
                        + "throw ('Exact artifact file or metadata directory is missing or ambiguous; expected=' + " + ps(request.artifact.path)
                        + " + '; restorePoint=' + " + ps(request.artifact.externalId)
                        + " + '; matches=' + $items.Count + '; returnedItems=' + $queriedItems.Count + '; names=['+$names+']; paths=['+$paths+']') }",
                "  return $items[0]",
                "}",
                "$restoreJob=" + ps(request.jobId),
                "$binding=" + ps(new com.google.gson.Gson().toJson(request) + "|" + destinationHost + "|" + destinationIp),
                "$retrySourceRead=" + (retrySourceRead ? "$true" : "$false"),
                // PowerShell converts $null to an empty string; File.Replace needs a genuine null backup path.
                "function Save-Receipt($value) { $value.requestId=$restoreJob; $tmp=$receipt+'.tmp'; $bytes=[Text.Encoding]::UTF8.GetBytes(($value | ConvertTo-Json -Compress)); "
                        + "$file=[IO.File]::Open($tmp,[IO.FileMode]::Create,[IO.FileAccess]::Write,[IO.FileShare]::None); "
                        + "try { $file.Write($bytes,0,$bytes.Length); $file.Flush($true) } finally { $file.Dispose() }; "
                        + "if ([IO.File]::Exists($receipt)) { [IO.File]::Replace($tmp,$receipt,[System.Management.Automation.Language.NullString]::Value) } else { [IO.File]::Move($tmp,$receipt) } }",
                "if (Test-Path -LiteralPath $receipt) { $old=Get-Content -LiteralPath $receipt -Raw -Encoding UTF8 | ConvertFrom-Json; "
                        + "if ($old.binding -cne $binding) { throw 'Veeam restore receipt belongs to another request' }; "
                        // Recover only a proven pre-submission failure left behind by the old File.Replace call.
                        + "if (!$old.terminal -and !$old.jobId -and (Test-Path -LiteralPath ($receipt+'.tmp'))) { "
                        + "$pending=Get-Content -LiteralPath ($receipt+'.tmp') -Raw -Encoding UTF8 | ConvertFrom-Json; "
                        + "if ($pending.binding -ceq $binding -and $pending.requestId -ceq $restoreJob -and $pending.jobId -ceq " + ps("flr:" + key)
                        + " -and $pending.terminal -eq $true -and $pending.completed -eq $false "
                        + "-and ![string]::IsNullOrWhiteSpace([string]$pending.failure)) { Save-Receipt $pending; $old=$pending } }; "
                        + "if (!$old.terminal -and $old.jobId) { "
                        + "$existingTask=Find-RestoreTask ([string]$old.jobId) ([string]$old.parentSessionId); "
                        + "$result=Restore-TaskResult $existingTask; "
                        + "if ($result -in @('Success','Failed','Warning','Canceled','Cancelled')) { "
                        + "$old.terminal=$true; $old.completed=($result -eq 'Success'); $old | Add-Member -NotePropertyName result -NotePropertyValue $result -Force; "
                        + "if (!$old.completed) { $old.failure=Restore-Failure $existingTask $result }; Save-Receipt $old } }; "
                        + "Write-Output ('ABLESTACK_JSON:' + ($old | ConvertTo-Json -Compress)); return }",
                "if (" + (recoverOnly ? "$true" : "$false") + ") { Write-Output 'ABLESTACK_JSON:{\"jobId\":null}'; return }",
                // CreateNew prevents a second PowerShell session from submitting the same restore.
                "$intent=[IO.File]::Open($receipt,[IO.FileMode]::CreateNew,[IO.FileAccess]::Write,[IO.FileShare]::None)",
                "try { $bytes=[Text.Encoding]::UTF8.GetBytes((@{binding=$binding;requestId=$restoreJob;jobId=$null;completed=$false;terminal=$false;failure=$null} | ConvertTo-Json -Compress)); "
                        + "$intent.Write($bytes,0,$bytes.Length); $intent.Flush($true) } finally { $intent.Dispose() }",
                "$flr=$null; $submitted=$false; $terminal=$false; $task=$null; $taskParent=''; $failure=$null; $success=$false; $result=$null; $callbackIds=@()",
                "try {",
                "  Get-Command Start-VBRLinuxGuestItemRestore -ErrorAction Stop | Out-Null",
                "  $points=@(Get-VBRBackup | Get-VBRRestorePoint | Where-Object { ([string]$_.Id).Trim('{}') -eq " + ps(request.artifact.externalId) + " })",
                "  if ($points.Count -ne 1) { throw 'Exact artifact restore point is missing or ambiguous' }",
                "  $targets=" + discoveredComputers("$_.Name -eq " + ps(destinationHost) + " -or $_.Name -eq " + ps(destinationIp)
                        + " -or (@($_.IPAddress)+@($_.IpAddresses)) -contains " + ps(destinationIp)),
                "  if ($targets.Count -ne 1) { throw ('Restore Worker Host must identify one Veeam Agent computer; unique ObjectID count: ' + $targets.Count) }",
                "  try {",
                // Veeam resolves the backup's original Agent Host; the copy target remains the selected restore Worker.
                "    $maxAttempts=if ($retrySourceRead) { 2 } else { 1 }",
                "    for ($attempt=1; $attempt -le $maxAttempts; $attempt++) {",
                "      $flr=Start-VBRLinuxFileRestore -RestorePoint $points[0] -MountToOriginalHost",
                "      try {",
                "        $callbackIds=@(@($callbackIds)+@($flr.Id,$flr.SessionId,$flr.Session.Id,$flr.RestoreSession.Id) | Where-Object { $_ } | ForEach-Object { $parsed=[guid]::Empty; if ([guid]::TryParse([string]$_,[ref]$parsed)) { $parsed.ToString() } } | Select-Object -Unique)",
                // -Path returns the requested item itself; VBRFLRItem exposes its Linux path as Path.
                "        $items=@(Get-ExactArtifactItem $flr)",
                // Record callback ownership before copying: the Host watcher can
                // observe a completed copy while this SSH call is still running.
                "        Save-Receipt @{binding=$binding;jobId=$null;callbackJobIds=@($callbackIds);completed=$false;terminal=$false;failure=$null}",
                "        $submitted=$true",
                "        $task=Start-VBRLinuxGuestItemRestore -LinuxFlrObject $flr -Item $items -TargetAgentMachine $targets[0] -TargetDirectory "
                        + ps(destination) + " -Overwrite",
                "        if ($null -eq $task) { throw 'Veeam file restore returned no task session' }",
                "        $taskParent=[string]$task.JobSessId; if ($taskParent) { $callbackIds=@(@($callbackIds)+@($taskParent) | Select-Object -Unique) }",
                "        Save-Receipt @{binding=$binding;jobId=[string]$task.Id;parentSessionId=$taskParent;callbackJobIds=@($callbackIds);completed=$false;terminal=$false;failure=$null}",
                "        $result=Restore-TaskResult $task",
                "        $terminal=$result -in @('Success','Failed','Warning','Canceled','Cancelled')",
                "        if (!$terminal) { throw ('Veeam artifact restore did not confirm a terminal result: '+$result) }",
                "        $success=$result -eq 'Success'; if (!$success) { $failure=Restore-Failure $task $result }",
                "      } finally { if ($null -ne $flr) { Stop-VBRLinuxFileRestore -LinuxFlrObject $flr | Out-Null; $flr=$null } }",
                "      if ($success -or !$retrySourceRead -or $attempt -eq $maxAttempts -or $failure -notmatch '(?i)POSIX: Failed to read data') { break }",
                "      $task=$null; $taskParent=''; $result=$null; $failure=$null; $success=$false; $terminal=$false; $submitted=$false",
                "      Save-Receipt @{binding=$binding;jobId=$null;callbackJobIds=@($callbackIds);completed=$false;terminal=$false;failure=$null}",
                "    }",
                "  } finally { if ($null -ne $flr) { Stop-VBRLinuxFileRestore -LinuxFlrObject $flr | Out-Null } }",
                "} catch { $failure=$_.Exception.Message; if (!$submitted) { $terminal=$true } }",
                "$jobId=if ($null -ne $task) { [string]$task.Id } elseif ($terminal) { " + ps("flr:" + key) + " } else { $null }",
                "$out=@{binding=$binding;jobId=$jobId;parentSessionId=$taskParent;result=$result;callbackJobIds=@($callbackIds);completed=($success -and $terminal);terminal=$terminal;failure=$failure}",
                "Save-Receipt $out",
                "Write-Output ('ABLESTACK_JSON:' + ($out | ConvertTo-Json -Compress))"));
        return parseVolumeRestoreResult(result);
    }

    static org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result parseVolumeRestoreResult(JSONObject result) {
        if (result.isNull("jobId")) { return null; }
        org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result restored = new org.apache.cloudstack.backup.ThirdPartyBackupRestore.Result(
                result.getString("jobId"), result.getBoolean("completed") && result.getBoolean("terminal"));
        restored.externalTerminal = result.getBoolean("terminal");
        String state = result.optString("result", "").trim().toLowerCase(Locale.ROOT);
        if (StringUtils.isNotBlank(state)) {
            restored.externalTerminal = restored.externalTerminal && java.util.Set.of("success", "warning", "failed", "canceled", "cancelled").contains(state);
            restored.completed = restored.completed && restored.externalTerminal && "success".equals(state);
        }
        if (result.optJSONArray("callbackJobIds") != null) {
            for (Object value : result.getJSONArray("callbackJobIds")) {
                restored.callbackJobIds.add(java.util.UUID.fromString(String.valueOf(value)).toString());
            }
        }
        restored.failure = restored.externalTerminal && !result.isNull("failure") ? result.getString("failure") : null;
        if (StringUtils.isNotBlank(restored.failure)) { restored.completed = false; }
        if (restored.externalTerminal && !restored.completed && StringUtils.isBlank(restored.failure)) {
            restored.failure = "Veeam artifact restore did not succeed: " + (StringUtils.isBlank(state) ? "unconfirmed result" : state);
        }
        return restored;
    }

    public void cleanupVolumeRestoreReceipts(String jobId) {
        if (!jobId.matches("[A-Za-z0-9_.-]+")) { throw new CloudRuntimeException("Invalid Veeam restore cleanup ID"); }
        volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$root=Join-Path $env:ProgramData 'ABLESTACK/Mold/volume-restore'",
                "$files=@(); if (Test-Path -LiteralPath $root) { $files=@(Get-ChildItem -LiteralPath $root -Filter " + ps(jobId + "-*.json") + " -File) }",
                "foreach ($file in $files) { $receipt=Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8 | ConvertFrom-Json; "
                        + "if ($receipt.requestId -cne " + ps(jobId) + " -or !$receipt.terminal) { throw 'Veeam restore receipt is active or its owner is unconfirmed' } }",
                "foreach ($file in $files) { Remove-Item -LiteralPath $file.FullName -Force }",
                "Write-Output 'ABLESTACK_JSON:{\"deleted\":true}'"));
    }

    /** Protection groups may return the same computer more than once; retain the original Veeam object. */
    static String discoveredComputers(String condition) {
        return "@(& { $seen=@{}; Get-VBRDiscoveredComputer -ErrorAction Stop | Where-Object { " + condition
                + " } | ForEach-Object { $objectId=[guid]::Empty; "
                + "if (![guid]::TryParse([string]$_.ObjectID,[ref]$objectId) -or $objectId -eq [guid]::Empty) { "
                + "throw 'Discovered Veeam Agent computer has a missing or invalid ObjectID' }; "
                + "$key=$objectId.ToString('D'); if (!$seen.ContainsKey($key)) { $seen[$key]=$true; $_ } } })";
    }

    public RestoreWorkerInventory listRestoreWorkers() {
        JSONObject result = volumeResult(Arrays.asList(
                "$ErrorActionPreference='Stop'",
                "$workers=" + discoveredComputers("$true"),
                "$entries=@($workers | ForEach-Object { [pscustomobject]@{objectId=([guid]$_.ObjectID).ToString('D'); "
                        + "name=[string]$_.Name; ips=@(@($_.IPAddress)+@($_.IpAddresses) | Where-Object { $_ } "
                        + "| ForEach-Object { [string]$_ } | Select-Object -Unique)} })",
                "Write-Output ('ABLESTACK_JSON:' + (@{workers=@($entries)} | ConvertTo-Json -Compress -Depth 5))"));
        return new RestoreWorkerInventory(result);
    }

    public static class RestoreWorkerInventory {
        private final JSONArray workers;

        RestoreWorkerInventory(JSONObject result) {
            workers = result.getJSONArray("workers");
        }

        public boolean containsUnique(String hostName, String hostIp) {
            int matches = 0;
            for (int i = 0; i < workers.length(); i++) {
                JSONObject worker = workers.getJSONObject(i);
                String name = worker.optString("name");
                boolean matched = StringUtils.isNotBlank(hostName) && name.equalsIgnoreCase(hostName)
                        || StringUtils.isNotBlank(hostIp) && name.equalsIgnoreCase(hostIp);
                JSONArray ips = worker.getJSONArray("ips");
                for (int j = 0; !matched && j < ips.length(); j++) {
                    matched = StringUtils.isNotBlank(hostIp) && hostIp.equalsIgnoreCase(ips.getString(j));
                }
                if (matched && ++matches > 1) { return false; }
            }
            return matches == 1;
        }
    }

    private static String ps(String value) {
        if (value == null || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new CloudRuntimeException("Invalid Veeam volume operation argument");
        }
        return "'" + value.replace("'", "''") + "'";
    }

    protected Pair<Boolean, String> executePowerShellCommands(final List<String> cmds) {
        try {
            final Pair<Boolean, String> response = VeeamPowerShell.execute(cmds,
                    command -> SshHelper.sshExecute(host, SSH_PORT, username, null, password,
                            command, CONNECT_TIMEOUT_MS, KEX_TIMEOUT_MS, WAIT_TIMEOUT_MS));
            if (response == null || !response.first()) {
                logger.error(String.format("Veeam SSH PowerShell command failed: [%s]",
                        response != null ? response.second() : "no output returned"));
            }
            return response;
        } catch (Exception e) {
            throw new CloudRuntimeException("Error while executing Veeam SSH PowerShell command: " + e.getMessage(), e);
        }
    }

}
