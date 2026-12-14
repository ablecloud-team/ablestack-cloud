#!/bin/bash

# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

set -euo pipefail

STATE_ROOT_DEFAULT="/var/lib/ablestack/netbackup"
LOG_FILE_DEFAULT="/var/log/cloudstack/agent/agent.log"
LIBVIRT_URI_DEFAULT="qemu:///system"
CONFIG_ROOT_DEFAULT="/etc/ablestack/netbackup"
SECRET_HELPER_DEFAULT="/usr/share/cloudstack-common/scripts/vm/hypervisor/kvm/netbackup-host-secret-helper.sh"
SECRET_SUBDIR_DEFAULT="secrets"
SECRET_KEY_FILE_DEFAULT="${SECRET_KEY_FILE:-${ABLESTACK_SECRET_KEY_FILE:-/root/.ssh/ablestack.key}}"
BACKUP_STAGING_ROOT_DEFAULT="/tmp/mold/netbackup"
NETBACKUP_STAGE_ROOT_CONFIG_NAME="backup.thirdparty.staging.root.path"
BACKUP_DATA_OPERATION_TIMEOUT_CONFIG_NAME="backup.data.operation.timeout"
NETBACKUP_HOOK_TIMEOUT_CONFIG_NAME="backup.plugin.netbackup.hook.timeout"

CONFIG_ROOT="${CONFIG_ROOT:-$CONFIG_ROOT_DEFAULT}"
STATE_ROOT="${STATE_ROOT:-$STATE_ROOT_DEFAULT}"
LOG_FILE="${LOG_FILE:-$LOG_FILE_DEFAULT}"
LIBVIRT_URI="${LIBVIRT_URI:-$LIBVIRT_URI_DEFAULT}"
SECRET_HELPER="${SECRET_HELPER:-$SECRET_HELPER_DEFAULT}"
SECRET_SUBDIR="${SECRET_SUBDIR:-$SECRET_SUBDIR_DEFAULT}"
SECRET_KEY_FILE="$SECRET_KEY_FILE_DEFAULT"
MOLD_SECRET_FILE="${MOLD_SECRET_FILE:-}"
BACKUP_STAGING_ROOT="${BACKUP_STAGING_ROOT:-$BACKUP_STAGING_ROOT_DEFAULT}"

MOLD_URL="${MOLD_URL:-}"
ADMIN_APIKEY="${ADMIN_APIKEY:-}"
ADMIN_SECRETKEY="${ADMIN_SECRETKEY:-}"
MOLD_CREATE_BACKUP_API_URL="${MOLD_CREATE_BACKUP_API_URL:-}"
MOLD_CREATE_BACKUP_API_METHOD="${MOLD_CREATE_BACKUP_API_METHOD:-POST}"
MOLD_LIST_VMS_API_URL="${MOLD_LIST_VMS_API_URL:-}"
MOLD_LIST_VMS_API_METHOD="${MOLD_LIST_VMS_API_METHOD:-GET}"
MOLD_LIST_NETBACKUP_CANDIDATES_API_URL="${MOLD_LIST_NETBACKUP_CANDIDATES_API_URL:-}"
MOLD_LIST_NETBACKUP_CANDIDATES_API_METHOD="${MOLD_LIST_NETBACKUP_CANDIDATES_API_METHOD:-GET}"
MOLD_QUERY_ASYNC_JOB_API_URL="${MOLD_QUERY_ASYNC_JOB_API_URL:-}"
MOLD_API_RESPONSE_FORMAT="${MOLD_API_RESPONSE_FORMAT:-json}"
# Temporary Host-to-Mold API transport until these calls move to Agent commands.
MOLD_API_SKIP_TLS_VERIFY="${MOLD_API_SKIP_TLS_VERIFY:-true}"
MOLD_ASYNC_JOB_POLL_INTERVAL="${MOLD_ASYNC_JOB_POLL_INTERVAL:-5}"
MOLD_ASYNC_JOB_TIMEOUT="${MOLD_ASYNC_JOB_TIMEOUT:-7200}"
NETBACKUP_STAGING_POLL_INTERVAL="${NETBACKUP_STAGING_POLL_INTERVAL:-${MOLD_ASYNC_JOB_POLL_INTERVAL}}"
NETBACKUP_STAGING_TIMEOUT="${NETBACKUP_STAGING_TIMEOUT:-43800}"
NETBACKUP_TRANSIENT_STATE_RETENTION_MINUTES="${NETBACKUP_TRANSIENT_STATE_RETENTION_MINUTES:-1440}"
NETBACKUP_RUNTIME_MAX_FILES="${NETBACKUP_RUNTIME_MAX_FILES:-14}"

verb="${verb:-0}"
POLICY_NAME="${POLICY_NAME:-}"
SCHEDULE_NAME="${SCHEDULE_NAME:-}"
CLIENT_NAME="${CLIENT_NAME:-}"
KVM_HOSTNAME="${KVM_HOSTNAME:-}"
KVM_HOST_ID="${KVM_HOST_ID:-}"
SESSION_TIMESTAMP="${SESSION_TIMESTAMP:-}"
JOB_STATUS="${JOB_STATUS:-}"
NETBACKUP_REQUIRE_JOB_SUCCESS="${NETBACKUP_REQUIRE_JOB_SUCCESS:-true}"
NETBACKUP_COMMIT_ON_CLIENT_STATUS_ZERO="${NETBACKUP_COMMIT_ON_CLIENT_STATUS_ZERO:-false}"
NETBACKUP_JOB_ID="${NETBACKUP_JOB_ID:-${NB_JOBID:-${JOB_ID:-}}}"
NETBACKUP_SUCCESS_CONFIRM_CMD="${NETBACKUP_SUCCESS_CONFIRM_CMD:-}"
MOLD_VM_CACHE_FILE=""
BACKUP_ID="${BACKUP_ID:-${BACKUPID:-}}"
BACKUP_TIME="${BACKUP_TIME:-${BACKUPTIME:-}}"
UNIX_BACKUP_TIME="${UNIX_BACKUP_TIME:-${UNIXBACKUPTIME:-}}"
RUNTIME_FILE=""
LAST_MOLD_JOB_ID=""
LAST_MOLD_FINAL_RESPONSE=""

if [[ "${NETBACKUP_JOB_ID}" == "0" ]]; then
  NETBACKUP_JOB_ID=""
fi

log() {
  local ts
  ts="$(date '+%Y-%m-%d %H-%M-%S>')"
  [[ "${verb}" -eq 1 ]] && builtin echo "$@"
  if [[ "${1:-}" == "-ne" || "${1:-}" == "-e" || "${1:-}" == "-n" ]]; then
    builtin echo -e "${ts}" "${@:2}" >> "${LOG_FILE}"
  else
    builtin echo "${ts}" "$@" >> "${LOG_FILE}"
  fi
}

fail() {
  builtin echo "$*" >&2
  log -ne "$*"
  exit 1
}

ensure_runtime_dirs() {
  mkdir -p "${STATE_ROOT}/contexts" \
           "${STATE_ROOT}/locks" \
           "${STATE_ROOT}/sessions" \
           "${STATE_ROOT}/runtime"
}

cleanup_stale_transient_state() {
  local retention_minutes="${NETBACKUP_TRANSIENT_STATE_RETENTION_MINUTES}"
  local cleaned=0
  local file=""

  [[ "${retention_minutes}" =~ ^[1-9][0-9]*$ ]] || return 0

  while IFS= read -r file; do
    [[ -n "${file}" ]] || continue
    rm -f "${file}"
    cleaned=$((cleaned + 1))
    log -ne "Removed stale NetBackup transient state file ${file}"
  done < <(find "${STATE_ROOT}/contexts" "${STATE_ROOT}/sessions" -type f -mmin "+${retention_minutes}" 2>/dev/null)

  if (( cleaned > 0 )); then
    log -ne "Cleaned stale NetBackup transient state files count=${cleaned} retentionMinutes=${retention_minutes}"
  fi
}

cleanup_runtime_history() {
  local max_files="${NETBACKUP_RUNTIME_MAX_FILES}"
  local cleaned=0
  local runtime_dir=""
  local file=""
  local -a runtime_files=()

  [[ "${max_files}" =~ ^[1-9][0-9]*$ ]] || return 0
  [[ -n "${POLICY_SAFE:-}" ]] || return 0

  runtime_dir="${STATE_ROOT}/runtime/${POLICY_SAFE}"
  [[ -d "${runtime_dir}" ]] || return 0
  mapfile -d '' -t runtime_files < <(find "${runtime_dir}" -maxdepth 1 -type f -name '*.json' -print0 2>/dev/null)
  (( ${#runtime_files[@]} > max_files )) || return 0

  while IFS= read -r file; do
    [[ -n "${file}" ]] || continue
    rm -f "${file}"
    cleaned=$((cleaned + 1))
    log -ne "Removed old NetBackup runtime file ${file}"
  done < <(ls -1t "${runtime_files[@]}" 2>/dev/null | awk -v keep="${max_files}" 'NR > keep')

  if (( cleaned > 0 )); then
    log -ne "Cleaned old NetBackup runtime files count=${cleaned} policy=${POLICY_NAME:-${POLICY_SAFE}} keep=${max_files}"
  fi
}

sanitize_name() {
  local value="$1"
  value="${value//[^A-Za-z0-9._+-]/_}"
  builtin echo "${value}"
}

generate_timestamp() {
  date '+%Y.%m.%d.%H.%M.%S.%3N'
}

write_state_file() {
  local path="$1"
  shift
  : > "${path}"
  while [[ $# -gt 1 ]]; do
    local key="$1"
    local value="$2"
    shift 2
    printf '%s=%q\n' "${key}" "${value}" >> "${path}"
  done
}

load_state_file() {
  local path="$1"
  [[ -f "${path}" ]] || return 1
  # shellcheck disable=SC1090
  source "${path}"
}

resolve_context() {
  local arg_policy="${1:-}"
  local arg_schedule="${2:-}"
  local arg_client="${3:-}"
  local arg_timestamp="${4:-}"

  if [[ -n "${arg_policy}" && -z "${POLICY_NAME}" ]]; then
    POLICY_NAME="${arg_policy}"
  fi
  if [[ -n "${arg_schedule}" && -z "${SCHEDULE_NAME}" ]]; then
    SCHEDULE_NAME="${arg_schedule}"
  fi
  if [[ -n "${arg_client}" && -z "${CLIENT_NAME}" ]]; then
    CLIENT_NAME="${arg_client}"
  fi
  if [[ -n "${arg_timestamp}" && -z "${SESSION_TIMESTAMP}" ]]; then
    SESSION_TIMESTAMP="${arg_timestamp}"
  fi

  POLICY_NAME="${POLICY_NAME:-${NB_ORA_POLICY:-manual}}"
  SCHEDULE_NAME="${SCHEDULE_NAME:-${NB_ORA_SCHEDULE:-manual}}"
  CLIENT_NAME="${CLIENT_NAME:-$(hostname -s)}"
  SESSION_TIMESTAMP="${SESSION_TIMESTAMP:-$(generate_timestamp)}"
  BACKUP_ID="${BACKUP_ID:-${UNIX_BACKUP_TIME:-${SESSION_TIMESTAMP}}}"

  POLICY_SAFE="$(sanitize_name "${POLICY_NAME}")"
  SCHEDULE_SAFE="$(sanitize_name "${SCHEDULE_NAME}")"
  CLIENT_SAFE="$(sanitize_name "${CLIENT_NAME}")"
  BACKUP_ID_SAFE="$(sanitize_name "${BACKUP_ID}")"
  CONTEXT_KEY="${POLICY_SAFE}__${SCHEDULE_SAFE}__${CLIENT_SAFE}"
  # The session filename adds 25 bytes to this key. Keep existing short keys,
  # but bound long names before opening locks, context markers or session files.
  if [[ ${#CONTEXT_KEY} -gt 230 ]]; then
    local legacy_context="${CONTEXT_KEY}"
    if [[ ${#legacy_context} -le 244 && -e "${STATE_ROOT}/contexts/${legacy_context}.inprogress" ]]; then
      fail "A legacy long-name NetBackup context remains pending; reconcile its owner before retrying."
    fi
    if [[ ${#legacy_context} -le 250 && -f "${STATE_ROOT}/locks/${legacy_context}.lock" ]]; then
      flock -n "${STATE_ROOT}/locks/${legacy_context}.lock" true || fail "A legacy long-name NetBackup Hook is still running."
    fi
    CONTEXT_KEY="ctx-$(python3 - "${POLICY_NAME}" "${SCHEDULE_NAME}" "${CLIENT_NAME}" <<'PY'
import hashlib
import json
import sys

print(hashlib.sha256(json.dumps(sys.argv[1:], separators=(',', ':')).encode()).hexdigest())
PY
)"
  fi
  LOCK_FILE="${STATE_ROOT}/locks/${CONTEXT_KEY}.lock"
  CONTEXT_FILE="${STATE_ROOT}/contexts/${CONTEXT_KEY}.env"
  RUNTIME_DIR="${STATE_ROOT}/runtime/${POLICY_SAFE}"
  RUNTIME_FILE="${RUNTIME_DIR}/${BACKUP_ID_SAFE}.json"
}

context_in_progress_file() {
  builtin echo "${STATE_ROOT}/contexts/${CONTEXT_KEY}.inprogress"
}

context_process_identity() {
  python3 - "$1" <<'PY'
from pathlib import Path
import sys

try:
    boot = Path('/proc/sys/kernel/random/boot_id').read_text().strip()
except OSError:
    sys.exit(2)
try:
    raw = Path('/proc').joinpath(sys.argv[1], 'stat').read_text()
    ticks = raw.rsplit(')', 1)[1].split()[19]
except FileNotFoundError:
    print('absent')
    sys.exit(0)
except (OSError, IndexError):
    sys.exit(2)
print(boot + ':' + ticks)
PY
}

archive_abandoned_pre_context() {
  local marker="$1" owner_pid owner_token old_backup current_token context_backup archive
  # The caller holds the context flock. A legacy marker without process identity requires manual verification.
  owner_pid="$( ( source "$marker"; printf '%s' "${CONTEXT_PRE_OWNER_PID:-}" ) )"
  owner_token="$( ( source "$marker"; printf '%s' "${CONTEXT_PRE_OWNER_TOKEN:-}" ) )"
  old_backup="$( ( source "$marker"; printf '%s' "${BACKUP_ID:-}" ) )"
  [[ "$owner_pid" =~ ^[1-9][0-9]*$ && "$owner_token" =~ ^[[:xdigit:]-]+:[0-9]+$ ]] || return 1
  [[ -n "$old_backup" ]] || return 1
  if [[ "$old_backup" == "$BACKUP_ID" ]]; then
    # A retry may retain its Backup ID. Only the supervisor can attest that this exact
    # PRE owner was fully terminated, rather than a completed PRE awaiting its POST.
    [[ "$owner_pid" == "${ABLESTACK_NETBACKUP_RETIRED_PRE_PID:-}" &&
       "$owner_token" == "${ABLESTACK_NETBACKUP_RETIRED_PRE_TOKEN:-}" ]] || return 1
  fi
  current_token="$(context_process_identity "$owner_pid")" || return 1
  [[ "$current_token" != "$owner_token" ]] || return 1
  if [[ -f "$CONTEXT_FILE" ]]; then
    context_backup="$( ( source "$CONTEXT_FILE"; printf '%s' "${BACKUP_ID:-}" ) )"
    [[ "$context_backup" == "$old_backup" ]] || return 1
  fi
  archive="$(mktemp -d "${STATE_ROOT}/contexts/recovered-${CONTEXT_KEY}.XXXXXXXX")" || return 1
  if [[ -f "$CONTEXT_FILE" ]]; then
    mv -- "$CONTEXT_FILE" "$archive/" || return 1
  fi
  mv -- "$marker" "$archive/" || return 1
  log -ne "Archived abandoned NetBackup PRE context backupId=${old_backup} archive=${archive}; staged payloads and Mold jobs are preserved"
}

mark_context_in_progress() {
  local marker owner_token
  marker="$(context_in_progress_file)"
  if [[ -e "${marker}" ]]; then
    if ! archive_abandoned_pre_context "$marker"; then
      fail "NetBackup staging context is already initialized for ${CONTEXT_KEY}. Disable multistreaming for this policy/schedule or archive stale state after verifying its owner: ${marker}"
    fi
  fi
  owner_token="$(context_process_identity "$$")" || owner_token="unknown"
  write_state_file "${marker}" \
    POLICY_NAME "${POLICY_NAME}" \
    SCHEDULE_NAME "${SCHEDULE_NAME}" \
    CLIENT_NAME "${CLIENT_NAME}" \
    SESSION_TIMESTAMP "${SESSION_TIMESTAMP}" \
    BACKUP_ID "${BACKUP_ID}" \
    CONTEXT_PRE_OWNER_PID "$$" \
    CONTEXT_PRE_OWNER_TOKEN "$owner_token"
}

clear_context_in_progress() {
  rm -f "$(context_in_progress_file)"
}

init_runtime_state() {
  mkdir -p "${RUNTIME_DIR}"
  python3 - "${RUNTIME_FILE}" "${BACKUP_ID}" "${POLICY_NAME}" "${SCHEDULE_NAME}" "${CLIENT_NAME}" \
    "${SESSION_TIMESTAMP}" "${BACKUP_STAGING_ROOT}" "${BACKUP_TIME}" "${UNIX_BACKUP_TIME}" <<'PY'
import json
import sys

path, backup_id, policy, schedule, client, session_ts, backup_root, backup_time, unix_backup_time = sys.argv[1:10]
payload = {
    "backupid": backup_id,
    "policy": policy,
    "schedule": schedule,
    "client": client,
    "session_timestamp": session_ts,
    "backup_time": backup_time,
    "unix_backup_time": unix_backup_time,
    "status": "INITIALIZING",
    "success_count": 0,
    "failed_count": 0,
    "backup_root": backup_root,
    "vm_results": [],
}
with open(path, "w", encoding="utf-8") as fh:
    json.dump(payload, fh, indent=2, sort_keys=True)
PY
}

append_runtime_vm_result() {
  local vm_name="$1"
  local status="$2"
  local vm_id="${3:-}"
  local job_id="${4:-}"
  local backup_path="${5:-}"
  local error_text="${6:-}"

  python3 - "${RUNTIME_FILE}" "${vm_name}" "${status}" "${vm_id}" "${job_id}" "${backup_path}" "${error_text}" <<'PY'
import json
import sys

path, vm_name, status, vm_id, job_id, backup_path, error_text = sys.argv[1:8]
with open(path, "r", encoding="utf-8") as fh:
    payload = json.load(fh)

item = {
    "vm": vm_name,
    "status": status,
}
if vm_id:
    item["vm_id"] = vm_id
if job_id:
    item["jobid"] = job_id
if backup_path:
    item["backup_path"] = backup_path
if error_text:
    item["error"] = error_text

payload.setdefault("vm_results", []).append(item)
if status == "SUCCESS":
    payload["success_count"] = int(payload.get("success_count", 0)) + 1
else:
    payload["failed_count"] = int(payload.get("failed_count", 0)) + 1

with open(path, "w", encoding="utf-8") as fh:
    json.dump(payload, fh, indent=2, sort_keys=True)
PY
}

update_runtime_status() {
  local status="$1"
  python3 - "${RUNTIME_FILE}" "${status}" <<'PY'
import json
import sys

path, status = sys.argv[1:3]
with open(path, "r", encoding="utf-8") as fh:
    payload = json.load(fh)
payload["status"] = status
with open(path, "w", encoding="utf-8") as fh:
    json.dump(payload, fh, indent=2, sort_keys=True)
PY
}

read_runtime_count() {
  local key="$1"
  python3 - "${RUNTIME_FILE}" "${key}" <<'PY'
import json
import sys

path, key = sys.argv[1:3]
with open(path, "r", encoding="utf-8") as fh:
    payload = json.load(fh)
print(int(payload.get(key, 0)), end="")
PY
}

list_runtime_success_paths() {
  python3 - "${RUNTIME_FILE}" <<'PY'
import json
import sys

path = sys.argv[1]
with open(path, "r", encoding="utf-8") as fh:
    payload = json.load(fh)
for item in payload.get("vm_results", []):
    if item.get("status") == "SUCCESS" and item.get("backup_path"):
        print(item["backup_path"])
PY
}

list_runtime_success_vm_refs() {
  python3 - "${RUNTIME_FILE}" <<'PY'
import json
import sys

path = sys.argv[1]
with open(path, "r", encoding="utf-8") as fh:
    payload = json.load(fh)
for item in payload.get("vm_results", []):
    if item.get("status") == "SUCCESS" and item.get("vm_id") and item.get("backup_path"):
        vm_id = item.get("vm_id", "")
        backup_path = item.get("backup_path", "")
        print(f"{vm_id}\t{backup_path}")
PY
}

runtime_has_successful_vm_results() {
  local success_count=0
  [[ -n "${RUNTIME_FILE}" && -f "${RUNTIME_FILE}" ]] || return 1
  success_count="$(read_runtime_count "success_count" 2>/dev/null || echo 0)"
  [[ "${success_count}" =~ ^[0-9]+$ ]] || success_count=0
  (( success_count > 0 ))
}

discover_vm_backup_path() {
  local vm_name="$1"
  local vm_root="${BACKUP_STAGING_ROOT}/${vm_name}"
  [[ -d "${vm_root}" ]] || return 1

  python3 - "${vm_root}" <<'PY'
import os
import sys

root = sys.argv[1]
candidates = []
for entry in os.scandir(root):
    candidates.append((entry.stat().st_mtime, entry.path))

if not candidates:
    sys.exit(1)

candidates.sort(key=lambda item: item[0], reverse=True)
print(candidates[0][1], end="")
PY
}

discover_completed_vm_backup_path() {
  local vm_name="$1"
  local min_epoch="${2:-0}"
  local expected_backup="${3:-}"
  local vm_root="${BACKUP_STAGING_ROOT}/${vm_name}"
  [[ -d "${vm_root}" ]] || return 1

  python3 - "${vm_root}" "${min_epoch}" "${expected_backup}" <<'PY'
import os
import sys

root = sys.argv[1]
expected = sys.argv[3]
try:
    min_epoch = int(sys.argv[2])
except Exception:
    min_epoch = 0

candidates = []
threshold = max(0, min_epoch - 5)
for entry in os.scandir(root):
    if not entry.is_dir(follow_symlinks=False):
        continue
    complete_marker = os.path.join(entry.path, ".staging.complete")
    # A volume pipeline releases the parent UI job before generating its first large image.
    bootstrap_marker = os.path.join(entry.path, ".volume-bootstrap")
    if expected:
        # A recent marker from a cancelled/retried point is not this request's receipt.
        if os.path.islink(bootstrap_marker) or not os.path.isfile(bootstrap_marker):
            continue
        try:
            with open(bootstrap_marker, encoding="utf-8") as source:
                if source.read(256).strip() != expected:
                    continue
        except OSError:
            continue
    if os.path.isfile(bootstrap_marker):
        complete_marker = bootstrap_marker
    inprogress_marker = os.path.join(entry.path, ".staging.inprogress")
    if not os.path.isfile(complete_marker):
        continue
    try:
        marker_mtime = os.stat(complete_marker).st_mtime
        dir_mtime = entry.stat().st_mtime
    except OSError:
        continue
    if not expected and marker_mtime < threshold and dir_mtime < threshold:
        continue
    if os.path.exists(inprogress_marker) and not os.path.isfile(bootstrap_marker):
        continue
    candidates.append((marker_mtime, dir_mtime, entry.path))

if not candidates:
    sys.exit(1)

candidates.sort(key=lambda item: (item[0], item[1]), reverse=True)
print(candidates[0][2], end="")
PY
}

check_mold_backup_preparation() {
  local backup_id="$1" response
  response="$(invoke_mold_api "${MOLD_LIST_VMS_API_METHOD}" "${MOLD_QUERY_ASYNC_JOB_API_URL}" \
    getBackupJobStatus id "$backup_id" limit 0)" || return 1
  python3 - "$backup_id" "$response" <<'PY'
import json
import sys

try:
    result = json.loads(sys.argv[2])["getbackupjobstatusresponse"]
    if isinstance(result, dict) and "id" not in result:
        nested = [value for value in result.values() if isinstance(value, dict) and "id" in value]
        if len(nested) == 1:
            result = nested[0]
    if not isinstance(result, dict):
        raise ValueError("Invalid backup preparation status response")
    if result.get("id") != sys.argv[1]:
        raise ValueError("Backup status does not identify this request")
    state = str(result.get("state", "")).strip().upper()
    status = str(result.get("status", "")).strip().upper()
    failed = {"FAILED", "ERROR", "CANCELED", "CANCELLED", "INTERRUPTED", "CANCEL_PENDING", "EXPIRED", "REMOVED", "EXPUNGED"}
    if state in failed or status in failed:
        print("Mold backup %s stopped before bootstrap preparation: state=%s, status=%s, details=%s" %
              (sys.argv[1], state, status, result.get("details", "unavailable")))
        sys.exit(2)
    if state not in {"STARTED", "RUNNING", "WAITING", "BACKINGUP", "COMPLETED", "BACKEDUP"}:
        raise ValueError("Backup preparation status is unconfirmed: " + state)
    print(state)
except (ValueError, KeyError, TypeError) as error:
    print(str(error))
    sys.exit(1)
PY
}

wait_for_vm_staging_complete() {
  local vm_name="$1"
  local stage_start_epoch="$2"
  local backup_id="${3:-}"
  local wait_start_epoch
  local last_log_epoch
  local backup_path=""
  local preparation_state="" preparation_rc=0

  [[ -n "$backup_id" ]] || fail "Mold backup UUID is required to confirm preparation; update the management API and Host scripts together"
  wait_start_epoch="$(date +%s)"
  last_log_epoch=0

  while true; do
    preparation_rc=0
    preparation_state="$(check_mold_backup_preparation "$backup_id" 2>&1)" || preparation_rc=$?
    if [[ "$preparation_rc" -eq 2 ]]; then
      fail "$preparation_state"
    fi
    if [[ "$preparation_rc" -eq 0 ]]; then
      backup_path="$(discover_completed_vm_backup_path "${vm_name}" "${stage_start_epoch}" "$backup_id" 2>/dev/null || true)"
      if [[ -n "${backup_path}" ]]; then
        printf '%s' "${backup_path}"
        return 0
      fi
      if [[ "$preparation_state" == COMPLETED || "$preparation_state" == BACKEDUP ]]; then
        fail "Mold backup $backup_id completed without its expected bootstrap marker; no other backup point was selected"
      fi
    fi

    local now_epoch
    now_epoch="$(date +%s)"
    if (( now_epoch - wait_start_epoch >= NETBACKUP_STAGING_TIMEOUT )); then
      fail "Timed out waiting for NetBackup staging complete marker for vm=${vm_name} under ${BACKUP_STAGING_ROOT}/${vm_name} after ${NETBACKUP_STAGING_TIMEOUT}s"
    fi

    if (( last_log_epoch == 0 || now_epoch - last_log_epoch >= 60 )); then
      log -ne "Waiting for NetBackup staging complete marker vm=${vm_name} root=${BACKUP_STAGING_ROOT}/${vm_name} elapsedSeconds=$((now_epoch - wait_start_epoch))"
      if [[ "$preparation_rc" -ne 0 ]]; then
        log -ne "Mold backup preparation is unconfirmed backupId=$backup_id: $preparation_state"
      fi
      last_log_epoch="${now_epoch}"
    fi

    sleep "${NETBACKUP_STAGING_POLL_INTERVAL}"
  done
}

policy_config_file_path() {
  builtin echo "${CONFIG_ROOT}/netbackup-host-${POLICY_SAFE}.conf"
}

resolve_config_file_path() {
  local policy_config_file

  policy_config_file="$(policy_config_file_path)"

  builtin echo "${policy_config_file}"
}

resolve_secret_file_path() {
  builtin echo "${MOLD_SECRET_FILE:-${CONFIG_ROOT}/${SECRET_SUBDIR}/secret.enc}"
}

load_admin_secretkey() {
  local secret_file
  secret_file="$(resolve_secret_file_path)"

  if [[ -n "${ADMIN_SECRETKEY}" ]]; then
    return 0
  fi
  if [[ ! -f "${secret_file}" ]]; then
    fail "ADMIN_SECRETKEY is not set and encrypted secret file was not found: ${secret_file}"
  fi
  if [[ ! -x "${SECRET_HELPER}" ]]; then
    fail "Secret helper not found or not executable: ${SECRET_HELPER}"
  fi

  ADMIN_SECRETKEY="$(SECRET_KEY_FILE="$SECRET_KEY_FILE" "${SECRET_HELPER}" decrypt "${secret_file}")" || fail "Failed to decrypt NetBackup secret file ${secret_file}"
  [[ -n "${ADMIN_SECRETKEY}" ]] || fail "Decrypted ADMIN_SECRETKEY is empty."
}

load_backup_staging_root_from_mold() {
  local response
  local configured_root

  response="$(invoke_mold_api "${MOLD_LIST_VMS_API_METHOD}" "${MOLD_LIST_VMS_API_URL}" \
    "listConfigurations" "name" "backup.thirdparty.staging.enable")" || fail "Failed to query common staging activation."
  [[ "$(extract_json_value_by_key "${response}" "value" || true)" == "true" ]] || \
    fail "Enable backup.thirdparty.staging.enable in Mold after preparing the common staging storage."

  response="$(invoke_mold_api \
    "${MOLD_LIST_VMS_API_METHOD}" \
    "${MOLD_LIST_VMS_API_URL}" \
    "listConfigurations" \
    "name" "${NETBACKUP_STAGE_ROOT_CONFIG_NAME}")" || \
    fail "Failed to query Mold global configuration ${NETBACKUP_STAGE_ROOT_CONFIG_NAME}"

  configured_root="$(extract_json_value_by_key "${response}" "value" || true)"
  if [[ "${configured_root}" != /* || "${configured_root}" == / ]]; then
    fail "Invalid ${NETBACKUP_STAGE_ROOT_CONFIG_NAME}=${configured_root}. It must be an absolute path."
  fi

  # Normalize lexically here: realpath can wait on a stale hard NFS mount before
  # the bounded validator runs. Symlink/mount checks belong inside that validator.
  configured_root="$(python3 -c 'import posixpath, sys; print("/" + posixpath.normpath(sys.argv[1]).lstrip("/"))' "${configured_root}")" || \
    fail "Unable to normalize the common staging root."
  [[ "${configured_root}" != / ]] || fail "The staging root must not be the local filesystem root."
  BACKUP_STAGING_ROOT="${configured_root%/}/ablestack-netbackup"
  log -ne "Loaded ${NETBACKUP_STAGE_ROOT_CONFIG_NAME}=${BACKUP_STAGING_ROOT}"
}

read_mold_staging_setting() {
  local response
  response="$(invoke_mold_api "${MOLD_LIST_VMS_API_METHOD}" "${MOLD_LIST_VMS_API_URL}" \
    "listConfigurations" "name" "backup.thirdparty.staging.$1")" || \
    fail "Failed to query common staging setting $1."
  extract_json_value_by_key "${response}" "value" || true
}

prepare_parent_policy_staging() {
  local expected_payload="${BACKUP_STAGING_ROOT}/bootstrap/${POLICY_SAFE}"
  [[ "${NETBACKUP_PARENT_PAYLOAD_PATH:-}" == "${expected_payload}" ]] || \
    fail "Parent policy Backup Selections differ from the active staging root; rerun host configuration before retrying."
  local storage_type mount_path nfs_source mount_options timeout_seconds local_mode=MOUNT
  storage_type="$(read_mold_staging_setting storage.type)" || return 1
  storage_type="$(python3 -c 'import sys; print(sys.argv[1].strip().upper())' "${storage_type}")" || return 1
  if [[ "$storage_type" == LOCAL ]]; then
    local_mode="$(read_mold_staging_setting local.mode)" || return 1
    local_mode="$(python3 -c 'import sys; print(sys.argv[1].strip().upper() or "MOUNT")' "$local_mode")" || return 1
  fi
  local mode_args=()
  case "$local_mode" in
    MOUNT) ;;
    DIRECTORY) mode_args=(DIRECTORY);;
    *) fail "Staging local.mode must be MOUNT or DIRECTORY."; return 1;;
  esac
  mount_path="$(read_mold_staging_setting mount.path)" || return 1
  nfs_source="$(read_mold_staging_setting nfs.source)" || return 1
  mount_options="$(read_mold_staging_setting mount.options)" || return 1
  timeout_seconds="$(read_mold_staging_setting mount.timeout)" || return 1
  [[ "${timeout_seconds}" =~ ^[1-9][0-9]*$ ]] || fail "Invalid staging mount timeout."
  # A parent policy must not spend the full data-operation timeout on missing storage.
  timeout_seconds="$(python3 -c 'import sys; print(min(15, int(sys.argv[1])))' "${timeout_seconds}")" || return 1
  local validator="${SCRIPT_DIR}/thirdparty_staging.sh"
  [[ -f "${validator}" ]] || fail "Staging validator is missing; update the NetBackup host scripts."
  command -v timeout >/dev/null 2>&1 || fail "timeout command not found"
  local details
  if ! details="$(timeout -k 5 "${timeout_seconds}" /bin/bash "${validator}" \
      "${storage_type}" "${BACKUP_STAGING_ROOT%/ablestack-netbackup}" "${mount_path}" \
      "${nfs_source}" "${mount_options}" "${expected_payload}" "${timeout_seconds}" 0 ${mode_args[@]+"${mode_args[@]}"} 2>&1)"; then
    log -ne "BACKUP_START_DEFERRED: Parent policy staging is unavailable; no Mold backup was requested. ${details}"
    return 1
  fi
  log -ne "Parent policy staging verified policy=${POLICY_NAME} path=${expected_payload}"
}

load_staging_timeout_from_data_operation_config() {
  local response
  local configured_timeout

  response="$(invoke_mold_api \
    "${MOLD_LIST_VMS_API_METHOD}" \
    "${MOLD_LIST_VMS_API_URL}" \
    "listConfigurations" \
    "name" "${BACKUP_DATA_OPERATION_TIMEOUT_CONFIG_NAME}")" || \
    fail "Failed to query Mold global configuration ${BACKUP_DATA_OPERATION_TIMEOUT_CONFIG_NAME}"

  configured_timeout="$(extract_json_value_by_key "${response}" "value" || true)"
  if [[ -z "${configured_timeout}" ]]; then
    log -ne "Mold global configuration ${BACKUP_DATA_OPERATION_TIMEOUT_CONFIG_NAME} is blank; using staging timeout ${NETBACKUP_STAGING_TIMEOUT}s"
    return 0
  fi
  if [[ ! "${configured_timeout}" =~ ^[1-9][0-9]*$ ]]; then
    fail "Invalid ${BACKUP_DATA_OPERATION_TIMEOUT_CONFIG_NAME}=${configured_timeout}. It must be a positive integer."
  fi

  NETBACKUP_STAGING_TIMEOUT="$((configured_timeout + 600))"
  log -ne "Loaded ${BACKUP_DATA_OPERATION_TIMEOUT_CONFIG_NAME}=${configured_timeout}; stagingTimeout=${NETBACKUP_STAGING_TIMEOUT}"
}

load_policy_connection_config() {
  local config_file
  config_file="$(resolve_config_file_path)"

  NETBACKUP_PARENT_PAYLOAD_PATH=""
  KVM_HOSTNAME=""
  KVM_HOST_ID=""
  NETBACKUP_POLICY_NAME=""
  MOLD_URL=""
  ADMIN_APIKEY=""
  ADMIN_SECRETKEY=""
  MOLD_SECRET_FILE=""
  SECRET_KEY_FILE="$SECRET_KEY_FILE_DEFAULT"

  if [[ -f "${config_file}" ]]; then
    # shellcheck disable=SC1090
    source "${config_file}"
    [[ -z "${NETBACKUP_POLICY_NAME}" || "${NETBACKUP_POLICY_NAME}" == "${POLICY_NAME}" ]] || fail "Configured NetBackup policy differs from requested policy."
    log -ne "Loaded NetBackup config: ${config_file}"
  else
    log -ne "No NetBackup config found for policy=${POLICY_NAME}"
  fi

  # Legacy policy files may still contain this flag; Mold owns NetBackup mode selection.
  unset VM_SCHEDULE_BACKUP
  MOLD_CREATE_BACKUP_API_URL="${MOLD_CREATE_BACKUP_API_URL:-${MOLD_URL}}"
  MOLD_LIST_VMS_API_URL="${MOLD_LIST_VMS_API_URL:-${MOLD_URL}}"
  MOLD_LIST_NETBACKUP_CANDIDATES_API_URL="${MOLD_LIST_NETBACKUP_CANDIDATES_API_URL:-${MOLD_LIST_VMS_API_URL}}"
  MOLD_QUERY_ASYNC_JOB_API_URL="${MOLD_QUERY_ASYNC_JOB_API_URL:-${MOLD_URL}}"

  [[ -n "${MOLD_CREATE_BACKUP_API_URL}" ]] || fail "MOLD_URL or MOLD_CREATE_BACKUP_API_URL must be configured."
  [[ -n "${MOLD_LIST_VMS_API_URL}" ]] || fail "MOLD_URL or MOLD_LIST_VMS_API_URL must be configured."
  [[ -n "${MOLD_LIST_NETBACKUP_CANDIDATES_API_URL}" ]] || fail "MOLD_URL or MOLD_LIST_NETBACKUP_CANDIDATES_API_URL must be configured."
  [[ -n "${MOLD_QUERY_ASYNC_JOB_API_URL}" ]] || fail "MOLD_URL or MOLD_QUERY_ASYNC_JOB_API_URL must be configured."
  [[ -n "${ADMIN_APIKEY}" ]] || fail "ADMIN_APIKEY must be configured."
  [[ "${MOLD_ASYNC_JOB_POLL_INTERVAL}" =~ ^[1-9][0-9]*$ ]] || fail "Invalid MOLD_ASYNC_JOB_POLL_INTERVAL=${MOLD_ASYNC_JOB_POLL_INTERVAL}. It must be a positive integer."
  [[ "${MOLD_ASYNC_JOB_TIMEOUT}" =~ ^[1-9][0-9]*$ ]] || fail "Invalid MOLD_ASYNC_JOB_TIMEOUT=${MOLD_ASYNC_JOB_TIMEOUT}. It must be a positive integer."
  [[ "${NETBACKUP_STAGING_POLL_INTERVAL}" =~ ^[1-9][0-9]*$ ]] || fail "Invalid NETBACKUP_STAGING_POLL_INTERVAL=${NETBACKUP_STAGING_POLL_INTERVAL}. It must be a positive integer."
  [[ "${NETBACKUP_STAGING_TIMEOUT}" =~ ^[1-9][0-9]*$ ]] || fail "Invalid NETBACKUP_STAGING_TIMEOUT=${NETBACKUP_STAGING_TIMEOUT}. It must be a positive integer."

  load_admin_secretkey
}

load_policy_schedule_config() {
  load_policy_connection_config
  load_backup_staging_root_from_mold
  load_staging_timeout_from_data_operation_config

  log -ne "VM selection uses explicitly assigned NetBackup backup offerings"
}

load_hook_timeout_from_mold() {
  local response
  response="$(invoke_mold_api "${MOLD_LIST_VMS_API_METHOD}" "${MOLD_LIST_VMS_API_URL}" \
    listConfigurations name "${NETBACKUP_HOOK_TIMEOUT_CONFIG_NAME}")" || \
    fail "Failed to query Mold Global configuration ${NETBACKUP_HOOK_TIMEOUT_CONFIG_NAME}; no Hook worker was started"
  NETBACKUP_HOOK_TIMEOUT="$(python3 - "$response" "${NETBACKUP_HOOK_TIMEOUT_CONFIG_NAME}" <<'PY'
import json
import sys

try:
    rows = json.loads(sys.argv[1])["listconfigurationsresponse"]["configuration"]
    matches = [row for row in rows if row.get("name") == sys.argv[2] and row.get("scope", "Global") == "Global"]
    if len(matches) != 1 or type(matches[0].get("value")) not in (str, int):
        raise ValueError("Missing or ambiguous Global value")
    seconds = int(matches[0]["value"])
    if not 1 <= seconds <= 2147483647:
        raise ValueError("Timeout outside positive Integer range")
    print(seconds)
except (ValueError, TypeError, KeyError, AttributeError):
    sys.exit(1)
PY
  )" || fail "Invalid ${NETBACKUP_HOOK_TIMEOUT_CONFIG_NAME}; use a positive whole number of seconds and update Management and Host scripts together"
  log -ne "Loaded ${NETBACKUP_HOOK_TIMEOUT_CONFIG_NAME}=${NETBACKUP_HOOK_TIMEOUT}"
}

list_mold_virtual_machine_names() {
  [[ -f "${MOLD_VM_CACHE_FILE}" ]] || fail "Mold VM cache file not found: ${MOLD_VM_CACHE_FILE}"

  python3 - "$MOLD_VM_CACHE_FILE" <<'PY'
import json
import sys

cache_path = sys.argv[1]

with open(cache_path, "r", encoding="utf-8") as fh:
    data = json.load(fh)

names = []
seen = set()

def walk(node):
    if isinstance(node, dict):
        name = node.get("instancename")
        if isinstance(name, str) and name and name not in seen:
            names.append(name)
            seen.add(name)
        for value in node.values():
            walk(value)
    elif isinstance(node, list):
        for item in node:
            walk(item)

walk(data)

for name in names:
    print(name)
PY
}

list_mold_candidate_vms() {
  python3 - "${MOLD_VM_CACHE_FILE}" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as stream:
    for candidate in json.load(stream)["candidate"]:
        print(candidate["instancename"])
PY
}

vm_exists_in_mold_cache() {
  local vm_name="$1"
  local vm_id=""

  vm_id="$(lookup_mold_vm_id "${vm_name}" 2>/dev/null || true)"
  [[ -n "${vm_id}" ]]
}

list_target_vms() {
  local vm_name
  while IFS= read -r vm_name; do
    [[ -z "${vm_name}" ]] && continue
    if vm_exists_in_mold_cache "${vm_name}"; then
      builtin echo "${vm_name}"
    else
      log -ne "Skipping VM ${vm_name}: not eligible in Mold backup candidate response"
    fi
  done < <(list_mold_candidate_vms)
}

acquire_lock() {
  exec 9>"${LOCK_FILE}"
  if ! flock -n 9; then
    fail "Another NetBackup staging operation is already running for context ${CONTEXT_KEY}"
  fi
}

supervise_netbackup_hook() {
  local phase="$1"
  shift
  [[ "${ABLESTACK_NETBACKUP_HOOK_WORKER:-}" != "$phase" ]] || return 0
  load_policy_connection_config
  load_hook_timeout_from_mold
  export STATE_ROOT POLICY_NAME SCHEDULE_NAME CLIENT_NAME SESSION_TIMESTAMP BACKUP_ID NETBACKUP_JOB_ID
  exec python3 "${SCRIPT_DIR}/netbackup_hook_runner.py" run --phase "$phase" --context "$CONTEXT_KEY" --timeout "$NETBACKUP_HOOK_TIMEOUT" -- "$@"
}

sanity_checks() {
  command -v virsh >/dev/null 2>&1 || fail "virsh command not found"
  command -v curl >/dev/null 2>&1 || fail "curl command not found"
  command -v python3 >/dev/null 2>&1 || fail "python3 command not found"
  command -v openssl >/dev/null 2>&1 || fail "openssl command not found"
}

netbackup_job_success_confirmed() {
  [[ "${JOB_STATUS}" == "0" ]] || return 1

  if [[ -n "${NETBACKUP_SUCCESS_CONFIRM_CMD}" ]]; then
    export POLICY_NAME SCHEDULE_NAME CLIENT_NAME SESSION_TIMESTAMP JOB_STATUS NETBACKUP_JOB_ID
    bash -c "${NETBACKUP_SUCCESS_CONFIRM_CMD}" >/dev/null 2>&1 && return 0
    return 1
  fi

  if [[ -n "${NETBACKUP_JOB_ID}" ]] && command -v bpdbjobs >/dev/null 2>&1; then
    local job_status
    job_status=$(bpdbjobs -most_columns -jobid "${NETBACKUP_JOB_ID}" 2>/dev/null | awk -F, 'NR==1 {print $4}')
    [[ "${job_status}" == "0" ]] && return 0
    return 1
  fi

  if runtime_has_successful_vm_results; then
    log -ne "NetBackup client status is 0 and runtime JSON contains successful VM backup results. Proceeding with metadata update and cleanup."
    return 0
  fi

  if [[ "${NETBACKUP_REQUIRE_JOB_SUCCESS}" == "true" ]]; then
    log -ne "NetBackup overall job success was not independently confirmed. Set NETBACKUP_SUCCESS_CONFIRM_CMD, set NETBACKUP_JOB_ID with bpdbjobs access, or set NETBACKUP_COMMIT_ON_CLIENT_STATUS_ZERO=true to allow client-status-only completion."
    return 1
  fi

  [[ "${NETBACKUP_COMMIT_ON_CLIENT_STATUS_ZERO}" == "true" ]]
}

initialize_runtime_cache() {
  MOLD_VM_CACHE_FILE="${STATE_ROOT}/sessions/${CONTEXT_KEY}.listVirtualMachines.json"
}

json_escape() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//$'\n'/\\n}"
  value="${value//$'\r'/\\r}"
  value="${value//$'\t'/\\t}"
  printf '%s' "${value}"
}

tsv_escape() {
  local value="$1"
  value="${value//$'\t'/ }"
  value="${value//$'\n'/ }"
  value="${value//$'\r'/ }"
  printf '%s' "${value}"
}

url_encode() {
  local value="$1"
  python3 - "$value" <<'PY'
import sys
from urllib.parse import quote_plus

print(quote_plus(sys.argv[1]), end="")
PY
}

build_mold_api_params() {
  local command_name="$1"
  shift

  local param_string="command=$(url_encode "${command_name}")"
  while [[ $# -gt 1 ]]; do
    local key="$1"
    local value="$2"
    shift 2
    param_string="${param_string}&${key}=$(url_encode "${value}")"
  done

  param_string="${param_string}&response=$(url_encode "${MOLD_API_RESPONSE_FORMAT}")"
  printf '%s' "${param_string}"
}

sign_mold_request() {
  local request="$1"
  local signature

  signature="$(printf '%s' "${request}" | openssl dgst -sha256 -hmac "${ADMIN_SECRETKEY}" -binary | openssl base64 -A)" || fail "Failed to sign Mold API request"
  url_encode "${signature}"
}

build_mold_signed_url() {
  local base_url="$1"
  local api_params="$2"

  python3 - "$base_url" "$api_params" "$ADMIN_APIKEY" "$ADMIN_SECRETKEY" <<'PY'
import base64
import hashlib
import hmac
import sys
from urllib.parse import parse_qsl, quote_plus

base_url = sys.argv[1]
api_params = sys.argv[2]
api_key = sys.argv[3]
secret_key = sys.argv[4]

params = [("apikey", api_key)] + parse_qsl(api_params, keep_blank_values=True)

def encode(value):
    # Match ApiServer.verifyRequest, including spaces and Java's '*'/'~' handling.
    return quote_plus(value, safe="*").replace("~", "%7E").replace("+", "%20")

sorted_url = "&".join(f"{key}={encode(value)}" for key, value in sorted(params)).lower()
signature = base64.b64encode(
    hmac.new(secret_key.encode(), sorted_url.encode(), hashlib.sha256).digest()
).decode()
encoded_signature = quote_plus(signature)
final_url = f"{base_url}?{api_params}&apiKey={quote_plus(api_key)}&signature={encoded_signature}"
print(final_url, end="")
PY
}

invoke_mold_api() {
  local method="$1"
  local url="$2"
  local command_name="$3"
  shift 3
  local api_params
  local signed_url
  local response=""

  api_params="$(build_mold_api_params "${command_name}" "$@")"
  signed_url="$(build_mold_signed_url "${url}" "${api_params}")" || fail "Failed to build signed Mold API URL for command=${command_name}"

  local curl_args=(
    --silent
    --show-error
    --fail
    --connect-timeout 15
    --max-time 300
    -X "${method}"
    -H "Accept: application/json"
    -H "Content-type: application/x-www-form-urlencoded"
  )

  if [[ "${signed_url}" == https://* ]]; then
    if [[ -n "${MOLD_API_CA_FILE:-}" ]]; then
      curl_args+=(--cacert "${MOLD_API_CA_FILE}")
    elif [[ "${MOLD_API_SKIP_TLS_VERIFY}" == "true" ]]; then
      curl_args+=(-k)
    fi
  fi

  response="$(curl "${curl_args[@]}" "${signed_url}")" || fail "Mold API call failed: method=${method} command=${command_name} url=${url}"
  printf '%s' "${response}"
}

extract_json_value_by_key() {
  local payload="$1"
  local key_name="$2"

  python3 - "$payload" "$key_name" <<'PY'
import json
import sys

payload = sys.argv[1]
target_key = sys.argv[2].lower()

try:
    data = json.loads(payload)
except Exception:
    sys.exit(1)

def walk(node):
    if isinstance(node, dict):
        for key, value in node.items():
            if str(key).lower() == target_key:
                if isinstance(value, (dict, list)):
                    print(json.dumps(value), end="")
                elif value is None:
                    print("", end="")
                else:
                    print(str(value), end="")
                return True
            if walk(value):
                return True
    elif isinstance(node, list):
        for item in node:
            if walk(item):
                return True
    return False

if not walk(data):
    sys.exit(1)
PY
}

wait_for_mold_async_job() {
  local operation_name="$1"
  local job_id="$2"
  local start_time
  start_time="$(date +%s)"

  while true; do
    local response
    response="$(invoke_mold_api "${MOLD_LIST_VMS_API_METHOD}" "${MOLD_QUERY_ASYNC_JOB_API_URL}" "queryAsyncJobResult" "jobid" "${job_id}")" || \
      fail "Failed to query async job status for ${operation_name} jobId=${job_id}"

    local job_status=""
    job_status="$(extract_json_value_by_key "${response}" "jobstatus" 2>/dev/null || true)"

    case "${job_status}" in
      1)
        LAST_MOLD_FINAL_RESPONSE="${response}"
        printf '%s' "${response}"
        return 0
        ;;
      2)
        local error_text=""
        error_text="$(extract_json_value_by_key "${response}" "errortext" 2>/dev/null || true)"
        [[ -n "${error_text}" ]] || error_text="$(extract_json_value_by_key "${response}" "jobresult" 2>/dev/null || true)"
        fail "Mold async job failed for ${operation_name} jobId=${job_id}: ${error_text:-unknown error}"
        ;;
      0|"")
        ;;
      *)
        log -ne "Unexpected Mold async job status for ${operation_name} jobId=${job_id}: ${job_status}"
        ;;
    esac

    if (( $(date +%s) - start_time >= MOLD_ASYNC_JOB_TIMEOUT )); then
      fail "Timed out waiting for Mold async job ${operation_name} jobId=${job_id} after ${MOLD_ASYNC_JOB_TIMEOUT}s"
    fi

    sleep "${MOLD_ASYNC_JOB_POLL_INTERVAL}"
  done
}

resolve_mold_host_identity() {
  local identity_helper="${BASH_SOURCE[0]%/*}/netbackup_host_identity.py"
  local addresses
  addresses="$(python3 "$identity_helper" client "$CLIENT_NAME")" || \
    fail "Cannot verify the local NetBackup Client identity; no backups were dispatched."
  local page=1 matches=0 resolved_id="" resolved_name="" response rows count host_id host_name
  while true; do
    response="$(invoke_mold_api "${MOLD_LIST_VMS_API_METHOD}" "${MOLD_LIST_VMS_API_URL}" \
      listHosts type Routing listall true pagesize 500 page "$page")" || fail "Cannot read current Mold Host inventory."
    response="$(printf '%s' "$response" | python3 "$identity_helper" inventory "$addresses")" || \
      fail "Cannot verify current Mold Host identity; no backups were dispatched."
    IFS=$'\t' read -r rows count host_id host_name <<< "$response"
    matches=$((matches + count))
    if (( count > 0 )); then resolved_id="$host_id"; resolved_name="$host_name"; fi
    (( matches <= 1 )) || fail "NetBackup Client matches multiple Mold KVM Hosts; check the Client DNS/IP and Host registrations."
    if (( rows < 500 )); then break; fi
    page=$((page + 1))
    (( page <= 10000 )) || fail "Mold Host inventory pagination did not terminate."
  done
  [[ "$matches" -eq 1 ]] || fail "The local NetBackup Client does not match a registered Mold KVM Host."
  if [[ "$KVM_HOST_ID" != "$resolved_id" || "$KVM_HOSTNAME" != "$resolved_name" ]]; then
    log -ne "Refreshed Mold Host identity host=${resolved_name} hostId=${resolved_id}"
  fi
  KVM_HOST_ID="$resolved_id"
  KVM_HOSTNAME="$resolved_name"
}

cache_mold_virtual_machines() {
  [[ -n "${MOLD_VM_CACHE_FILE}" ]] || fail "MOLD_VM_CACHE_FILE is not initialized."
  local response
  resolve_mold_host_identity
  local mold_host="$KVM_HOSTNAME"
  log -ne "Calling Mold listExternalBackupCandidates host=${mold_host} hostId=${KVM_HOST_ID} client=${CLIENT_NAME} policy=${POLICY_NAME}"
  local -a selection_args=("provider" "ablestack-netbackup" "hostid" "$KVM_HOST_ID" "policyid" "$POLICY_NAME")
  response="$(invoke_mold_api \
    "${MOLD_LIST_NETBACKUP_CANDIDATES_API_METHOD}" \
    "${MOLD_LIST_NETBACKUP_CANDIDATES_API_URL}" \
    "listExternalBackupCandidates" \
    "${selection_args[@]}")" || fail "Mold schedule lookup failed; configuration fallback is forbidden"
  printf '%s' "${response}" | python3 -c '
import json, sys
try:
    response = json.load(sys.stdin)["listexternalbackupcandidatesresponse"]["externalbackupcandidates"]
    mode = response["selectionmode"]
    candidates = response["candidate"]
    def require(condition):
        if not condition:
            raise ValueError("Invalid target selection response")
    require(mode in ("SCHEDULE", "CONFIG") and isinstance(candidates, list))
    seen = set()
    for candidate in candidates:
        require(isinstance(candidate, dict))
        for key in ("virtualmachineid", "instancename", "hostid"):
            require(isinstance(candidate.get(key), str) and candidate[key].strip())
        require(candidate["hostid"] == sys.argv[1])
        require(isinstance(candidate.get("backupofferingid"), str) and candidate["backupofferingid"].strip())
        require(candidate["virtualmachineid"] not in seen)
        seen.add(candidate["virtualmachineid"])
        if mode == "SCHEDULE":
            require(all(isinstance(candidate.get(key), str) and candidate[key].strip()
                        for key in ("scheduleid", "backupofferingid")))
        else:
            require(not candidate.get("scheduleid"))
    print(json.dumps(response))
except (ValueError, KeyError, TypeError, AssertionError):
    sys.exit("Invalid Mold schedule response; configuration fallback is forbidden")
' "$KVM_HOST_ID" > "${MOLD_VM_CACHE_FILE}" || fail "Mold schedule response validation failed; no backups were dispatched"
  log -ne "Mold target selection mode=$(lookup_mold_candidate_field "" selectionmode)"
}

lookup_mold_candidate_field() {
  python3 - "${MOLD_VM_CACHE_FILE}" "$1" "$2" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as stream:
    response = json.load(stream)
if not sys.argv[2]:
    print(response[sys.argv[3]], end="")
else:
    candidate = next(c for c in response["candidate"] if c["instancename"] == sys.argv[2])
    value = candidate.get(sys.argv[3])
    if value is None:
        value = ""
    print(str(value).lower() if isinstance(value, bool) else value, end="")
PY
}

lookup_mold_vm_id() {
  local vm_name="$1"
  [[ -f "${MOLD_VM_CACHE_FILE}" ]] || fail "Mold VM cache file not found: ${MOLD_VM_CACHE_FILE}"

  python3 - "$MOLD_VM_CACHE_FILE" "$vm_name" <<'PY'
import json
import sys

cache_path = sys.argv[1]
vm_name = sys.argv[2]

with open(cache_path, "r", encoding="utf-8") as fh:
    data = json.load(fh)

matches = []

def walk(node):
    if isinstance(node, dict):
        if str(node.get("instancename", "")) == vm_name and "id" in node:
            matches.append(str(node["id"]))
        elif str(node.get("instancename", "")) == vm_name and "virtualmachineid" in node:
            matches.append(str(node["virtualmachineid"]))
        for value in node.values():
            walk(value)
    elif isinstance(node, list):
        for item in node:
            walk(item)

walk(data)

if matches:
    print(matches[0], end="")
PY
}

lookup_mold_vm_schedule_id() {
  lookup_mold_candidate_field "$1" scheduleid
}

run_stage_vm_backup() {
  local vm_name="$1"
  local vm_id=""
  local schedule_id=""
  local job_id=""
  local backup_id=""
  local backup_path=""
  local stage_start_epoch=""
  local initial_response=""
  local final_response=""
  local error_text=""
  local -a api_args=()

  local parent_payload="${BACKUP_STAGING_ROOT}/bootstrap/${POLICY_SAFE}"
  if [[ "${NETBACKUP_PARENT_PAYLOAD_PATH:-}" != "$parent_payload" ]]; then
    printf 'FAILED\t%s\t%s\t\t%s\n' "$vm_id" "$job_id" "Rerun netbackup-host-config.py and update parent policy Backup Selections to $parent_payload"
    return 1
  fi

  vm_id="$(lookup_mold_vm_id "${vm_name}" 2>/dev/null || true)"
  if [[ -z "${vm_id}" ]]; then
    printf 'FAILED\t\t\t\t%s\n' "$(tsv_escape "Unable to resolve Mold VM id for instance name ${vm_name}")"
    return 1
  fi

  schedule_id="$(lookup_mold_vm_schedule_id "${vm_name}" 2>/dev/null || true)"

  api_args=(
    "virtualmachineid" "${vm_id}"
    "policyid" "${POLICY_NAME}"
    "selectionmode" "$(lookup_mold_candidate_field "" selectionmode)"
    "hostid" "$(lookup_mold_candidate_field "${vm_name}" hostid)"
  )
  local offering_id
  offering_id="$(lookup_mold_candidate_field "${vm_name}" backupofferingid)" || return 1
  [[ -z "${offering_id}" ]] || api_args+=("backupofferingid" "${offering_id}")
  if [[ -n "${schedule_id}" ]]; then
    api_args+=("scheduleid" "${schedule_id}")
  fi

  log -ne "Calling Mold createNetBackup API for vm=${vm_name} vmId=${vm_id} scheduleId=${schedule_id} url=${MOLD_CREATE_BACKUP_API_URL}"
  stage_start_epoch="$(date +%s)"
  # Keep the admission wait inside this PRE invocation. A delayed async worker
  # must not admit another backup after its caller's preparation budget expired.
  local preparation_deadline
  if ! preparation_deadline="$(python3 - "$MOLD_ASYNC_JOB_TIMEOUT" "${ABLESTACK_NETBACKUP_HOOK_DEADLINE_MS:-}" <<'PY'
import sys, time
try:
    timeout = int(sys.argv[1])
    if timeout <= 0:
        raise ValueError("Async response timeout must be positive")
    now = int(time.time() * 1000)
    deadline = now + timeout * 1000
    if sys.argv[2]:
        deadline = min(deadline, int(sys.argv[2]))
    if deadline <= now:
        raise ValueError("PRE Hook preparation deadline expired")
    print(deadline)
except ValueError as error:
    print(str(error), file=sys.stderr)
    sys.exit(1)
PY
  )"; then
    printf 'FAILED\t%s\t\t\t%s\n' "$vm_id" "Preparation deadline is unavailable or expired; no request was submitted"
    return 1
  fi
  api_args+=("preparationdeadline" "$preparation_deadline")
  if ! initial_response="$(invoke_mold_api \
    "${MOLD_CREATE_BACKUP_API_METHOD}" \
    "${MOLD_CREATE_BACKUP_API_URL}" \
    "createNetBackup" \
    "${api_args[@]}" 2>&1)"; then
    printf 'FAILED\t%s\t\t\t%s\n' "${vm_id}" "$(tsv_escape "${initial_response}")"
    return 1
  fi

  job_id="$(extract_json_value_by_key "${initial_response}" "jobid" 2>/dev/null || true)"
  if [[ -z "${job_id}" ]]; then
    printf 'FAILED\t%s\t\t\t%s\n' "${vm_id}" "$(tsv_escape "Mold createNetBackup API did not return jobid for vm=${vm_name}")"
    return 1
  fi

  log -ne "Waiting for Mold createNetBackup async job vm=${vm_name} jobId=${job_id}"
  if ! final_response="$(wait_for_mold_async_job "createNetBackup" "${job_id}" 2>&1)"; then
    error_text="${final_response}"
    printf 'FAILED\t%s\t%s\t\t%s\n' "${vm_id}" "${job_id}" "$(tsv_escape "${error_text}")"
    return 1
  fi

  backup_id="$(extract_json_value_by_key "$final_response" backupid 2>/dev/null || true)"
  if [[ -z "$backup_id" ]]; then
    printf 'FAILED\t%s\t%s\t\t%s\n' "${vm_id}" "${job_id}" \
      "$(tsv_escape "Mold createNetBackup did not return a backup UUID; preparation cannot be confirmed. Update the management API and Host scripts together; do not resubmit this request.")"
    return 1
  fi
  log -ne "Waiting for NetBackup staging completion vm=${vm_name} vmId=${vm_id} jobId=${job_id} backupId=${backup_id}"
  if ! backup_path="$(wait_for_vm_staging_complete "${vm_name}" "${stage_start_epoch}" "$backup_id" 2>&1)"; then
    error_text="${backup_path}"
    printf 'FAILED\t%s\t%s\t\t%s\n' "${vm_id}" "${job_id}" "$(tsv_escape "${error_text}")"
    return 1
  fi
  if [[ -z "${backup_path}" ]]; then
    printf 'FAILED\t%s\t%s\t\t%s\n' "${vm_id}" "${job_id}" "$(tsv_escape "No completed backup path found under ${BACKUP_STAGING_ROOT}/${vm_name} for vm=${vm_name}")"
    return 1
  fi

  if [[ -f "${backup_path}/.volume-bootstrap" ]]; then
    local -a ownership_args=()
    [[ -z "$backup_id" ]] || ownership_args=(--backup-uuid "$backup_id")
    python3 "${SCRIPT_DIR}/thirdparty_bootstrap.py" publish --payload-root "$parent_payload" \
      --source-marker "${backup_path}/.volume-bootstrap" ${ownership_args[@]+"${ownership_args[@]}"} >/dev/null || return 1
  fi

  printf 'SUCCESS\t%s\t%s\t%s\t\n' "${vm_id}" "${job_id}" "${backup_path}"
}
