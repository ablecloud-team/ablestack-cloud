#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership. The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License. You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied. See the License for the
# specific language governing permissions and limitations
# under the License.

"""Configure Veeam on each KVM host. Reuse matching resources; back up changed files."""

import argparse
import base64
import configparser
from contextlib import contextmanager
from datetime import datetime, timezone
import fcntl
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import socket
import ssl
import stat
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.parse import quote_plus, urlencode, urlsplit, urlunsplit
from urllib.request import Request, urlopen
import uuid

from ablestack_backup_secret import decrypt_secret, write_secret
from veeam_runtime_config import fetch_runtime
from ablestack_backup_secret_key import SecretKeyError, ensure_key
from veeam_script_deploy import ScriptDeploymentError, configure_agent_hooks, deploy_hooks, deployment_directory, validate_deployment


PROVIDER = "ablestack-veeam"
VM_SCHEDULE_CONFIG_NAME = "backup.plugin.ablestack-veeam.vm.schedule.enabled"
SCRIPT_DIR = Path(__file__).resolve().parent
RUNTIME_DIR = SCRIPT_DIR / "veeam"
RUNTIME_FILES = (
    "mold-backup.lib.sh", "mold-backup.sh", "mold-backup-secret.sh", "mold-backup-secret.py",
    "install-ablestack-secret-key.sh", "diagnose-mold-veeam-offering.sh",
    "ablestack_veeam_pre_notify.sh", "ablestack_veeam_post_notify.sh",
    "ablestack_veeam_restore_notify.sh", "ablestack_veeam_restore_event.sh",
    "mold-veeam-restore-agent.sh",
)
COMMON_FILES = ("ablestack_backup_secret_key.py", "ablestack_backup_secret.py", "thirdparty_bootstrap.py", "thirdparty_staging.sh", "thirdparty_staging_directory.py", "thirdparty_staging_sync.py", "veeam_runtime_config.py",
                "veeam_script_deploy.py", "veeam-host-config.py")
UNIT_FILES = ("mold-veeam-restore-agent.service", "mold-veeam-restore-agent.timer")


class ConfigurationError(RuntimeError):
    pass


class AsyncJobFailed(ConfigurationError):
    pass


def info(message):
    print(message, file=sys.stderr)


def boolean(value):
    if value.lower() not in ("true", "false"):
        raise argparse.ArgumentTypeError("expected true or false")
    return value.lower() == "true"


def safe_name(value):
    return re.sub(r"[^A-Za-z0-9._-]", "_", value)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--install-only", action="store_true", help="RPM: prepare directories and systemd units without configuring Mold or enabling the timer")
    parser.add_argument("--refresh-runtime-settings", action="store_true", help="sync common payload paths and remove duplicated Veeam settings after verifying Mold; preserve Job/VM selection")
    parser.add_argument("--mold-url", help="Mold API URL; default: management host from agent.properties")
    parser.add_argument("--admin-apikey", "--api-key", dest="admin_apikey")
    parser.add_argument("--admin-secretkey", "--api-secret", dest="admin_secretkey")
    parser.add_argument("--job-name", default=socket.gethostname().split(".")[0], help="parent Job name; independent of the Mold host name")
    parser.add_argument("--veeam-host", help="VBR hostname or IP; SSH must be enabled on this server")
    parser.add_argument("--veeam-user", default="administrator")
    parser.add_argument("--veeam-password")
    parser.add_argument("--update-veeam-credentials", action="store_true", help="explicitly replace an existing encrypted Mold Veeam password")
    parser.add_argument("--veeam-ssh-user", help="default: --veeam-user")
    parser.add_argument("--veeam-ssh-key", default="", help="optional SSH private key for the restore watcher and hook deployment")
    parser.add_argument("--veeam-script-dir", help="copy Pre/Post wrappers to VBR over SSH; on Windows also configure the existing Agent Job; omit for manual setup")
    parser.add_argument("--kvm-hostname", default=socket.gethostname().split(".")[0], help="optional Mold host-name override")
    parser.add_argument("--kvm-ip", help="optional Mold host-IP override")
    parser.add_argument("--zone-id", help="optional verification of the discovered host Zone")
    parser.add_argument("--offering-name", default="VeeamBackup", help="name used only when a matching offering does not exist")
    parser.add_argument("--vm-schedule-backup", type=boolean, default=None,
                        help="Update Mold's global ABLESTACK Veeam VM schedule mode for all host jobs. "
                             "If omitted, use the current Mold value (initial default: false).")
    parser.add_argument("--vm-include", default=None)
    parser.add_argument("--vm-exclude", default=None)
    parser.add_argument("--incremental-backup", type=boolean, default=True,
                        help="Set only this Cluster's kvm.incremental.backup; preserve the Global default (default: true)")
    parser.add_argument("--backup-chain-size", type=int, help="optional positive kvm.backup.chain.size; Mold default is 8")
    parser.add_argument("--agent-payload-path", help="optional parent marker directory; default: common staging/ablestack-veeam/bootstrap/<host>/<job>")
    parser.add_argument("--script-timeout", type=int, default=1800)
    parser.add_argument("--secret-key-file", type=Path, default=Path(os.environ.get("ABLESTACK_SECRET_KEY_FILE", "/root/.ssh/ablestack.key")))
    args = parser.parse_args(argv)
    if args.backup_chain_size is not None and (args.backup_chain_size < 1 or not args.incremental_backup):
        parser.error("--backup-chain-size must be positive and requires --incremental-backup true")
    if args.vm_schedule_backup and (args.vm_include is not None or args.vm_exclude is not None):
        parser.error("--vm-include/--vm-exclude require --vm-schedule-backup false")
    if any(c in args.job_name for c in "\r\n\0"):
        parser.error("--job-name cannot contain control characters")
    if len(args.job_name.encode("utf-16-le")) // 2 > 50:
        parser.error("--job-name must not exceed 50 characters for a Veeam Linux Agent Job")
    if not args.job_name.strip() or safe_name(args.job_name) in (".", "..", "mold-backup"):
        parser.error("--job-name must identify a Job and cannot be a reserved configuration name")
    if args.script_timeout < 1:
        parser.error("--script-timeout must be positive")
    if not args.secret_key_file.is_absolute():
        parser.error("--secret-key-file must be absolute")
    if args.veeam_script_dir:
        if args.install_only:
            parser.error("--veeam-script-dir cannot be used with --install-only")
        try:
            deployment_directory(args.veeam_script_dir)
        except ScriptDeploymentError as exc:
            parser.error(str(exc))
    if args.agent_payload_path:
        payload = Path(args.agent_payload_path)
        if not payload.is_absolute() or payload == Path("/") or any(c in args.agent_payload_path for c in "\r\n"):
            parser.error("--agent-payload-path must be an absolute directory other than /")
    if args.install_only and args.refresh_runtime_settings:
        parser.error("--refresh-runtime-settings cannot be used with --install-only")
    if not args.install_only and not args.refresh_runtime_settings:
        for name in ("admin_apikey", "admin_secretkey", "veeam_host", "veeam_password"):
            if not getattr(args, name):
                parser.error("--" + name.replace("_", "-") + " is required")
        if any(c in args.veeam_host for c in "/@?#\r\n"):
            parser.error("--veeam-host must be a hostname or IP, without a URL or user name")
        args.veeam_ssh_user = args.veeam_ssh_user or args.veeam_user
    return args


def read_vm_selection_filters(path):
    values = {}
    if not path.is_file():
        return values
    for line in path.read_text().splitlines():
        key, separator, value = line.strip().partition("=")
        if separator and key in {"VM_INCLUDE", "VM_EXCLUDE", "VM_SCHEDULE_BACKUP"}:
            parsed = shlex.split(value, comments=True)
            if len(parsed) > 1:
                raise ConfigurationError(f"Invalid {key} in {path}")
            values[key] = parsed[0] if parsed else ""
    if (values.get("VM_SCHEDULE_BACKUP", "").lower() == "true"
            and values.get("VM_INCLUDE") == "*" and values.get("VM_EXCLUDE") == "*"):
        values["VM_EXCLUDE"] = ""
        info("Removed legacy schedule-mode exclude-all sentinel from saved host filters")
    return values


def select_vms(args, api, conf, interactive=None):
    interactive = sys.stdin.isatty() if interactive is None else interactive
    if args.vm_schedule_backup is None:
        current = api.configuration(VM_SCHEDULE_CONFIG_NAME).lower()
        if current not in {"true", "false"}:
            raise ConfigurationError(f"Invalid Mold setting {VM_SCHEDULE_CONFIG_NAME}: expected true or false")
        try:
            args.vm_schedule_backup = boolean(input(f"Use Mold per-VM backup schedules for ALL ABLESTACK Veeam host jobs? [true/false, current: {current}]: ").strip() or current) if interactive else boolean(current)
        except argparse.ArgumentTypeError:
            raise ConfigurationError("VM schedule selection must be true or false") from None
    previous = read_vm_selection_filters(conf)
    default_include = previous.get("VM_INCLUDE") or "*"
    default_exclude = previous.get("VM_EXCLUDE", "")
    if args.vm_schedule_backup:
        if args.vm_include is not None or args.vm_exclude is not None:
            raise ConfigurationError("--vm-include/--vm-exclude require --vm-schedule-backup false")
        args.vm_include, args.vm_exclude = default_include, default_exclude
    else:
        if args.vm_include is None:
            args.vm_include = (input(f"VM_INCLUDE [default: {default_include}]: ").strip() or default_include) if interactive else default_include
        if args.vm_exclude is None:
            args.vm_exclude = (input(f"VM_EXCLUDE [default: {default_exclude or 'none'}]: ").strip() or default_exclude) if interactive else default_exclude


def normalize_mold_url(value):
    if "://" not in value:
        value = "https://" + value + ":18443"
    parts = urlsplit(value)
    if parts.scheme not in ("http", "https") or not parts.hostname or parts.username or parts.query or parts.fragment:
        raise ConfigurationError("--mold-url must be an HTTP(S) Mold API address")
    return urlunsplit((parts.scheme, parts.netloc, "/client/api", "", ""))


def discover_mold_url(properties=Path("/etc/cloudstack/agent/agent.properties")):
    try:
        lines = properties.read_text().splitlines()
    except OSError:
        raise ConfigurationError("Cannot read agent.properties; provide --mold-url") from None
    for line in lines:
        if re.match(r"^\s*host\s*=", line):
            return normalize_mold_url(line.split("=", 1)[1].split(",", 1)[0].strip())
    raise ConfigurationError("Management host missing from agent.properties; provide --mold-url")


class MoldApi:
    def __init__(self, args):
        self.url = normalize_mold_url(args.mold_url) if args.mold_url else discover_mold_url()
        self.key = args.admin_apikey
        self.secret = args.admin_secretkey
        self.ca_file = getattr(args, "mold_api_ca_file", None) or os.environ.get("MOLD_API_CA_FILE")

    def call(self, command, **params):
        data = {"command": command, "response": "json", "apikey": self.key, **params}
        encoded = "&".join(f"{key}={quote_plus(str(value), safe='*').replace('~', '%7E').replace('+', '%20')}"
                           for key, value in sorted(data.items()))
        canonical = encoded.lower()
        data["signature"] = base64.b64encode(hmac.new(self.secret.encode(), canonical.encode(), hashlib.sha256).digest()).decode()
        request = Request(self.url, data=urlencode(data, safe="*").encode(), headers={"Accept": "application/json"})
        request_options = {"timeout": 120}
        try:
            if urlsplit(self.url).scheme == "https":
                ca_file = self.ca_file
                if ca_file or os.environ.get("MOLD_API_SKIP_TLS_VERIFY", "true").lower() != "true":
                    context = ssl.create_default_context()
                    if ca_file:
                        context.load_verify_locations(cafile=ca_file)
                else:
                    context = ssl._create_unverified_context()
                request_options["context"] = context
            with urlopen(request, **request_options) as response:
                result = json.load(response)
        except HTTPError as exc:
            detail = ""
            if command in ("listHosts", "listBackupOfferings", "listConfigurations"):
                try:
                    error = json.load(exc).get("errorresponse", {})
                    if isinstance(error, dict) and isinstance(error.get("errortext"), str):
                        detail = error["errortext"]
                except (OSError, ValueError, AttributeError):
                    pass
                for secret in (self.key, self.secret):
                    if secret:
                        detail = detail.replace(secret, "[redacted]")
                detail = detail.replace("\r", " ").replace("\n", " ")[:500]
            suffix = f": {detail}" if detail else ""
            raise ConfigurationError(f"Mold API {command} returned HTTP {exc.code}{suffix}") from None
        except (URLError, OSError, ValueError):
            raise ConfigurationError(f"Mold API {command} failed or returned invalid JSON") from None
        body = result.get(command.lower() + "response") if isinstance(result, dict) else None
        if not isinstance(body, dict) or body.get("errorcode") or "errorresponse" in result:
            raise ConfigurationError(f"Mold API {command} returned an error response")
        return body

    def rows(self, command, entity, **params):
        page = 1
        received = 0
        seen_pages = set()
        while True:
            # BaseListCmd requires page and pagesize together. One fits any positive
            # default.page.size limit; continue through every page to keep the full inventory.
            body = self.call(command, listall="true", page=page, pagesize=1, **params)
            rows = body.get(entity, [])
            if isinstance(rows, dict):
                rows = [rows]
            if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
                raise ConfigurationError(f"Mold API {command} returned invalid {entity}")
            if not rows:
                return
            fingerprint = json.dumps(rows, sort_keys=True)
            if fingerprint in seen_pages:
                raise ConfigurationError(f"Mold API {command} repeated a page; cannot confirm the complete {entity} list")
            seen_pages.add(fingerprint)
            yield from rows
            received += len(rows)
            count = body.get("count")
            if isinstance(count, int) and not isinstance(count, bool) and count >= 0 and received >= count:
                return
            page += 1

    def configuration(self, name, **scope):
        for row in self.rows("listConfigurations", "configuration", name=name, **scope):
            if row.get("name") == name:
                return "" if row.get("value") is None else str(row["value"])
        raise ConfigurationError(f"Mold setting {name} is unavailable; apply the matching management-server version first")

    def ensure_configuration(self, name, value, **scope):
        if self.configuration(name, **scope) == value:
            info(f"SKIP setting {name} ({scope or 'global'})")
            return False
        self.call("updateConfiguration", name=name, value=value, **scope)
        info(f"UPDATED setting {name} ({scope or 'global'})")
        return True

    def wait(self, job_id):
        deadline = time.monotonic() + 300
        while time.monotonic() < deadline:
            result = self.call("queryAsyncJobResult", jobid=job_id)
            status = result.get("jobstatus")
            if status == 1:
                return
            if status != 0:
                raise AsyncJobFailed("Mold offering import failed; inspect the async job in Mold")
            time.sleep(5)
        raise ConfigurationError("Mold offering import timed out; rerun to check whether the offering was created")


def host_context(api, args):
    # Never fall back to the first host in a search result.
    matches = [host for host in api.rows("listHosts", "host", type="Routing")
               if (args.kvm_ip and host.get("ipaddress") == args.kvm_ip)
               or (not args.kvm_ip and str(host.get("name", "")).lower() == args.kvm_hostname.lower())]
    if len(matches) != 1 or not matches[0].get("zoneid") or not matches[0].get("clusterid"):
        raise ConfigurationError("Cannot uniquely match this KVM host in Mold; provide --kvm-hostname or --kvm-ip")
    host = matches[0]
    if args.zone_id and args.zone_id != host["zoneid"]:
        raise ConfigurationError("--zone-id differs from the matched KVM host Zone")
    return host


def staging_root(api):
    if api.configuration("backup.thirdparty.staging.enable").lower() != "true":
        raise ConfigurationError("Configure and enable common third-party staging in Mold first")
    root = Path(api.configuration("backup.thirdparty.staging.root.path"))
    storage_type = api.configuration("backup.thirdparty.staging.storage.type").upper()
    mode = (api.configuration("backup.thirdparty.staging.local.mode") or "MOUNT").upper() if storage_type == "LOCAL" else "MOUNT"
    if mode not in ("MOUNT", "DIRECTORY"):
        raise ConfigurationError("Common staging local.mode must be MOUNT or DIRECTORY")
    if mode == "DIRECTORY":
        from thirdparty_staging_directory import prepare_directory
        try:
            prepare_directory(root, root / PROVIDER)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            raise ConfigurationError("Unable to validate LOCAL directory staging: " + str(error)) from error
        return root / PROVIDER
    mount = Path(api.configuration("backup.thirdparty.staging.mount.path"))
    if not root.is_absolute() or not mount.is_absolute() or mount == Path("/"):
        raise ConfigurationError("Common staging root and mount must be absolute paths on a separate filesystem")
    root, mount = root.resolve(), mount.resolve()
    if root != mount and mount not in root.parents:
        raise ConfigurationError("Common staging root must be inside the configured mount")
    if not os.path.ismount(mount):
        raise ConfigurationError("Common staging filesystem is not mounted on this host")
    return root / PROVIDER


def configure_mold(api, host, args):
    restart = False
    for scope in ({}, {"zoneid": host["zoneid"]}):
        restart |= api.ensure_configuration("backup.framework.enabled", "true", **scope)
        current = api.configuration("backup.framework.provider.plugin", **scope)
        plugins = [item.strip() for item in current.split(",") if item.strip()]
        if PROVIDER not in [item.lower() for item in plugins]:
            api.ensure_configuration("backup.framework.provider.plugin", ",".join(plugins + [PROVIDER]), **scope)
    api.ensure_configuration(VM_SCHEDULE_CONFIG_NAME, str(args.vm_schedule_backup).lower())
    desired_incremental = str(args.incremental_backup).lower()
    current_incremental = api.configuration("kvm.incremental.backup", clusterid=host["clusterid"])
    # The lookup can return an inherited value. Pin this Cluster's choice even
    # when it matches, without modifying the Global default or another Cluster.
    api.call("updateConfiguration", name="kvm.incremental.backup", value=desired_incremental, clusterid=host["clusterid"])
    info(f"SET setting kvm.incremental.backup (clusterid={host['clusterid']})")
    restart |= current_incremental != desired_incremental
    if args.backup_chain_size is not None:
        api.ensure_configuration("kvm.backup.chain.size", str(args.backup_chain_size))
    credentials_changed = False
    for name, value in (("url", f"https://{args.veeam_host}:9398/api/"),
                        ("username", args.veeam_user), ("password", args.veeam_password)):
        setting = "backup.plugin.ablestack-veeam." + name
        if name == "password":
            # Secure configuration values are returned encrypted by Mold. They cannot be
            # compared with plaintext. Preserve an existing password unless explicitly rotated
            # or the server/user changed in this run.
            current = api.configuration(setting, zoneid=host["zoneid"])
            if current and not credentials_changed and not args.update_veeam_credentials:
                info("SKIP existing encrypted Veeam password")
                continue
            api.call("updateConfiguration", name=setting, value=value, zoneid=host["zoneid"])
            info("UPDATED Veeam password")
        else:
            credentials_changed |= api.ensure_configuration(setting, value, zoneid=host["zoneid"])
    return restart


def ensure_offering(api, host, args, pending=None, files=None):
    def find():
        return next((row for row in api.rows("listBackupOfferings", "backupoffering")
                     if str(row.get("provider", "")).lower() == PROVIDER and row.get("zoneid") == host["zoneid"]
                     and row.get("externalid") == "veeam"), None)
    existing = find()
    if existing:
        info("SKIP existing Veeam backup offering")
        if pending is not None:
            pending.unlink(missing_ok=True)
        return existing
    if pending is not None and pending.exists():
        result = json.loads(pending.read_text())
        if result.get("zoneid") != host["zoneid"] or not result.get("jobid"):
            raise ConfigurationError("Pending offering import belongs to another Zone or is invalid")
    else:
        result = api.call("importBackupOffering", name=args.offering_name,
                          description="ABLESTACK Veeam backup offering", provider=PROVIDER,
                          externalid="veeam", allowuserdrivenbackups="false", zoneid=host["zoneid"])
        if not result.get("jobid"):
            raise ConfigurationError("Offering import did not return an async job ID")
        if pending is not None:
            files.write(pending, json.dumps({"zoneid": host["zoneid"], "jobid": result["jobid"]}) + "\n")
    try:
        api.wait(result["jobid"])
    except AsyncJobFailed:
        # A confirmed failure can be retried. Keep the ID on timeout/connection errors.
        if pending is not None:
            pending.unlink(missing_ok=True)
        raise
    created = find()
    if not created:
        raise ConfigurationError("Offering import completed but no matching Veeam offering was found")
    if pending is not None:
        pending.unlink(missing_ok=True)
    return created


class FileInstaller:
    """A changed file is copied aside before atomic replacement; reruns skip identical bytes."""
    def __init__(self):
        self.changed = set()

    def backup(self, path, backup_key=None):
        if path.is_symlink() or (path.exists() and not path.is_file()):
            raise ConfigurationError(f"Refusing to replace a non-regular file: {path}")
        if path.exists():
            stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
            backup = path.with_name(path.name + f".bak.{stamp}.{uuid.uuid4().hex[:8]}")
            original = path.read_bytes()
            if backup_key and has_veeam_password(original):
                secret_directory = path.parent / "secrets"
                secret_directory.mkdir(mode=0o700, exist_ok=True)
                backup = secret_directory / (backup.name + ".enc")
                write_secret(backup, original, backup_key)
            else:
                shutil.copy2(path, backup)
            info(f"BACKUP {backup}")

    def write(self, path, content, mode=0o600, backup_key=None):
        content = content.encode() if isinstance(content, str) else content
        if path.is_symlink():
            raise ConfigurationError(f"Refusing to replace symlink: {path}")
        if path.is_file() and path.read_bytes() == content and stat.S_IMODE(path.stat().st_mode) == mode:
            return False
        path.parent.mkdir(parents=True, exist_ok=True)
        self.backup(path, backup_key)
        fd, temporary = tempfile.mkstemp(prefix="." + path.name + ".", dir=path.parent)
        try:
            with os.fdopen(fd, "wb") as stream:
                os.fchmod(stream.fileno(), mode)
                stream.write(content)
                stream.flush()
                os.fsync(stream.fileno())
            os.replace(temporary, path)
            directory_fd = os.open(str(path.parent), os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(directory_fd)
            finally:
                os.close(directory_fd)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)
        self.changed.add(path)
        return True

    def secret(self, path, plaintext, key):
        if path.is_symlink():
            raise ConfigurationError(f"Refusing to replace symlink: {path}")
        if path.exists() and decrypt_secret(path, key_file=key, legacy_provider="veeam") == plaintext.encode():
            if stat.S_IMODE(path.stat().st_mode) != 0o600:
                path.chmod(0o600)
            return
        self.backup(path)
        write_secret(path, plaintext.encode(), key_file=key)
        self.changed.add(path)


def paths():
    return {
        "etc": Path(os.environ.get("ABLESTACK_VEEAM_ETC_DIR", "/etc/ablestack/veeam")),
        "state": Path(os.environ.get("ABLESTACK_VEEAM_STATE_DIR", "/var/lib/ablestack/veeam")),
        "units": Path(os.environ.get("SYSTEMD_UNIT_DIR", "/etc/systemd/system")),
        "ini": Path(os.environ.get("VEEAM_INI_PATH", "/etc/veeam/veeam.ini")),
        "logs": Path(os.environ.get("MOLD_LOG_DIR", "/var/log/mold")),
    }


@contextmanager
def configuration_lock(etc):
    etc.mkdir(parents=True, exist_ok=True)
    with (etc / ".configure.lock").open("a") as stream:
        try:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ConfigurationError("Another Veeam host configuration is running") from None
        yield


def systemd_quote(value):
    return '"' + str(value).replace("\\", "\\\\").replace('"', '\\"').replace("%", "%%") + '"'


def install_runtime(files, locations, args):
    """Use package-owned executables in place; only units and mutable directories are installed."""
    etc = locations["etc"]
    for name in (*RUNTIME_FILES, *UNIT_FILES):
        source = RUNTIME_DIR / name
        if not source.is_file():
            raise ConfigurationError(f"Runtime file missing: {source}")
    for name in COMMON_FILES:
        if not (SCRIPT_DIR / name).is_file():
            raise ConfigurationError(f"Common helper missing: {name}")
    ensure_key(args.secret_key_file, secret_directories=(etc / "secrets",))
    for name in UNIT_FILES:
        unit = (RUNTIME_DIR / name).read_text()
        if name.endswith(".service"):
            unit = unit.replace("Environment=ABLESTACK_VEEAM_ETC_DIR=/etc/ablestack/veeam",
                                "Environment=" + systemd_quote("ABLESTACK_VEEAM_ETC_DIR=" + str(etc)))
            unit = unit.replace("Environment=ABLESTACK_VEEAM_STATE_DIR=/var/lib/ablestack/veeam",
                                "Environment=" + systemd_quote("ABLESTACK_VEEAM_STATE_DIR=" + str(locations["state"])))
            unit = unit.replace("EnvironmentFile=-/etc/ablestack/veeam/mold-backup.env",
                                "EnvironmentFile=-" + systemd_quote(etc / "mold-backup.env"))
            unit = unit.replace("ExecStart=/usr/bin/bash /usr/share/cloudstack-common/scripts/vm/hypervisor/kvm/veeam/mold-veeam-restore-agent.sh",
                                "ExecStart=/usr/bin/bash " + systemd_quote(RUNTIME_DIR / "mold-veeam-restore-agent.sh"))
        files.write(locations["units"] / name, unit, 0o644)
    for directory in ("hooks", "secrets"):
        (etc / directory).mkdir(mode=0o700, parents=True, exist_ok=True)
    (etc / "secrets").chmod(0o700)
    locations["state"].mkdir(mode=0o700, parents=True, exist_ok=True)
    for directory in ("state", "events", "registry"):
        (locations["state"] / directory).mkdir(mode=0o700, exist_ok=True)


def render_config(values):
    return "# Generated by veeam-host-config.py; runtime backup mode follows Mold.\n" + "".join(
        name + "=" + shlex.quote(str(value)) + "\n" for name, value in values.items())


CENTRAL_VEEAM_SETTINGS = {"VEEAM_URL", "VEEAM_USERNAME", "VEEAM_PASSWORD", "VEEAM_SSH_HOST", "VEEAM_SSH_PASSWORD",
                          "VEEAM_API_PASSWORD", "VEEAM_HOST_BACKUP_PATH", "STAGING_PATH", "VEEAM_PROVIDER_NAME", "ZONE_ID"}
RUNTIME_DEFAULTS = {"VM_AUTO_EXCLUDE": "true", "BACKUP_MODE": "host", "RESTORE_WATCH_SKIP_EXISTING_ON_START": "true",
                    "RESTORE_AUTO_STOP": "true", "LOG_FILE": "/var/log/mold/veeam-hook.log", "LOG_TAG": "mold-veeam-hook",
                    "ABLESTACK_VEEAM_STATE_DIR": "/var/lib/ablestack/veeam", "BACKUP_OFFERING_NAME": "VeeamBackup",
                    "VEEAM_SSH_KEY": "", "MOLD_API_SECRET": "", "MOLD_SECRET_KEY_FILE": "/root/.ssh/ablestack.key",
                    "VEEAM_AGENT_PAYLOAD_MODE": "COMMON"}


def has_veeam_password(content):
    return re.search(rb"(?m)^\s*(?:export\s+)?(?:VEEAM_PASSWORD|VEEAM_SSH_PASSWORD|VEEAM_API_PASSWORD)\s*=", content) is not None


def assignment(line):
    return re.match(r"\s*(?:export\s+)?([A-Z][A-Z0-9_]*)\s*=(.*)$", line)


def protect_config_backups(path, key):
    for backup in path.parent.glob(path.name + ".bak.*"):
        if backup.name.endswith(".enc"):
            continue
        if backup.is_symlink() or not backup.is_file():
            raise ConfigurationError("Refusing a non-regular configuration backup")
        original = backup.read_bytes()
        if has_veeam_password(original):
            secret_directory = path.parent / "secrets"
            secret_directory.mkdir(mode=0o700, exist_ok=True)
            encrypted = secret_directory / (backup.name + ".enc")
            if encrypted.exists():
                if decrypt_secret(encrypted, key, "veeam") != original:
                    raise ConfigurationError("An encrypted configuration backup has different contents")
            else:
                write_secret(encrypted, original, key)
            backup.unlink()
            info(f"PROTECTED {backup.name}")


def refresh_runtime_settings(files, locations):
    configs = sorted(locations["etc"].glob("*.conf"))
    updated = 0
    for path in configs:
        if path.is_symlink() or not path.is_file():
            raise ConfigurationError("Refusing a non-regular Job configuration")
        content = path.read_text()
        values = {}
        for line in content.splitlines():
            match = assignment(line)
            if match:
                name, raw = match.groups()
                parsed = shlex.split(raw, comments=True)
                if len(parsed) > 1:
                    raise ConfigurationError("Job configuration must contain literal shell assignments")
                values[name] = parsed[0] if parsed else ""
        if not values.get("VEEAM_JOB_NAME"):
            continue
        key = Path(values.get("MOLD_SECRET_KEY_FILE") or "/root/.ssh/ablestack.key")
        secret = values.get("MOLD_API_SECRET") or decrypt_secret(values["MOLD_API_SECRET_ENC_FILE"], key, "veeam").decode()
        api = MoldApi(argparse.Namespace(mold_url=values["MOLD_API_URL"], admin_apikey=values["MOLD_API_KEY"],
                                          admin_secretkey=secret, mold_api_ca_file=values.get("MOLD_API_CA_FILE")))
        hostname = values.get("KVM_HOSTNAME") or socket.gethostname().split(".")[0]
        fetch_runtime(api, hostname)
        current = api.configuration(VM_SCHEDULE_CONFIG_NAME).lower()
        if current not in {"true", "false"}:
            raise ConfigurationError(f"Invalid Mold setting {VM_SCHEDULE_CONFIG_NAME}: expected true or false")
        payload = None
        if values.get("VEEAM_AGENT_PAYLOAD_MODE", "COMMON") == "COMMON":
            payload = staging_root(api) / "bootstrap" / safe_name(hostname) / safe_name(values["VEEAM_JOB_NAME"])
            payload.mkdir(parents=True, exist_ok=True)
        filters = read_vm_selection_filters(path)
        removed = CENTRAL_VEEAM_SETTINGS | {"VEEAM_CONNECTION_SOURCE", "VEEAM_BACKUP_INTERVAL_TYPE", "VM_SCHEDULE_BACKUP", "VM_INCLUDE", "VM_EXCLUDE"}
        if values.get("VEEAM_SSH_USER") and values.get("VEEAM_SSH_USER") == values.get("VEEAM_USERNAME"):
            removed |= {"VEEAM_SSH_USER"}
        removed |= {name for name, value in RUNTIME_DEFAULTS.items() if values.get(name) == value}
        lines = [line for line in content.splitlines() if not assignment(line) or assignment(line)[1] not in removed]
        payload_changed = payload is not None and values.get("VEEAM_AGENT_PAYLOAD_PATH") != str(payload)
        if payload_changed:
            lines = [line for line in lines if not assignment(line) or assignment(line)[1] != "VEEAM_AGENT_PAYLOAD_PATH"]
            lines.append("VEEAM_AGENT_PAYLOAD_PATH=" + shlex.quote(str(payload)))
        lines.append(render_config({"VM_INCLUDE": filters.get("VM_INCLUDE", "*"), "VM_EXCLUDE": filters.get("VM_EXCLUDE", "")}).rstrip())
        # Host dispatch uses the schedule ID returned by Mold, independent of Veeam schedule names.
        lines.append("VEEAM_BACKUP_INTERVAL_TYPE=EXTERNAL")
        protect_config_backups(path, key)
        updated += files.write(path, "\n".join(lines) + "\n", backup_key=key)
        if payload_changed:
            info(f"UPDATE Veeam parent Job SelectedFiles to {payload} before the next backup.")
    if not configs:
        raise ConfigurationError("No existing Veeam Job configuration was found")
    info(f"DONE: verified Mold runtime connections and common payload paths; updated {updated} Job configuration(s). Job and VM selection settings were retained.")


def write_job(files, locations, args, host, stage, offering):
    etc = locations["etc"]
    safe_job = safe_name(args.job_name)
    payload = args.agent_payload_path or str(Path(stage) / "bootstrap" / safe_name(host["name"]) / safe_job)
    secret = etc / "secrets" / (safe_job + ".enc")
    files.secret(secret, args.admin_secretkey, args.secret_key_file)
    values = {
        "MOLD_API_URL": args.mold_url, "MOLD_API_KEY": args.admin_apikey,
        "MOLD_API_SECRET_ENC_FILE": secret,
        "VEEAM_JOB_NAME": args.job_name, "KVM_HOSTNAME": host["name"],
        "VM_INCLUDE": args.vm_include, "VM_EXCLUDE": args.vm_exclude,
        "VEEAM_AGENT_PAYLOAD_PATH": payload,
        "RESTORE_WATCH_TRIGGER_MOLD": "true", "VEEAM_RESTORE_WATCH_WINDOW_MIN": "10",
    }
    if ca_file := os.environ.get("MOLD_API_CA_FILE"):
        values["MOLD_API_CA_FILE"] = ca_file
    if args.agent_payload_path:
        values["VEEAM_AGENT_PAYLOAD_MODE"] = "EXPLICIT"
    optional = {"MOLD_SECRET_KEY_FILE": args.secret_key_file, "ABLESTACK_VEEAM_STATE_DIR": locations["state"],
                "BACKUP_OFFERING_NAME": offering["name"], "VEEAM_SSH_KEY": args.veeam_ssh_key,
                "LOG_FILE": locations["logs"] / "veeam-hook.log"}
    values.update({name: value for name, value in optional.items() if str(value) != RUNTIME_DEFAULTS[name]})
    values["VEEAM_BACKUP_INTERVAL_TYPE"] = "EXTERNAL"
    if args.veeam_ssh_user != args.veeam_user:
        values["VEEAM_SSH_USER"] = args.veeam_ssh_user
    conf = etc / (safe_job + ".conf")
    protect_config_backups(conf, args.secret_key_file)
    files.write(conf, render_config(values), backup_key=args.secret_key_file)
    # The watcher reads per-Job confs; no forced single Job or duplicated credentials in env.
    files.write(etc / "mold-backup.env", "# Per-Job configuration: /etc/ablestack/veeam/<JOB>.conf\n", backup_key=args.secret_key_file)
    for hook in ("pre", "post"):
        target = etc / "hooks" / (hook + "-notify." + safe_job)
        script = ("#!/usr/bin/bash\nset -euo pipefail\nexport "
                  + "ABLESTACK_VEEAM_ETC_DIR=" + shlex.quote(str(etc)) + "\nexport "
                  + "ABLESTACK_VEEAM_STATE_DIR=" + shlex.quote(str(locations["state"]))
                  + "\nexec bash " + shlex.quote(str(RUNTIME_DIR / ("ablestack_veeam_" + hook + "_notify.sh")))
                  + ' "$(hostname -s)" ' + shlex.quote(args.job_name) + ' default ""\n')
        files.write(target, script, 0o755)
        # VBR uploads this file to the Linux Agent; execution occurs locally on KVM.
        files.write(etc / (safe_job + "-" + hook + "-notify.sh"), "#!/usr/bin/bash\nexec bash " + shlex.quote(str(target)) + '\n', 0o755)
    Path(payload).mkdir(parents=True, exist_ok=True)
    locations["logs"].mkdir(parents=True, exist_ok=True)
    return payload


def set_agent_timeout(files, ini, timeout, pending=None):
    config = configparser.ConfigParser(interpolation=None, strict=False)
    config.optionxform = str
    config.read(ini)
    if config.has_section("scripts") and config.get("scripts", "timeoutPrePost", fallback="") == str(timeout):
        return False
    # Preserve comments and unrelated Agent settings verbatim.
    original = ini.read_text()
    section = re.search(r"(?m)^\[scripts\][^\n]*\n(?:(?!\[).*(?:\n|$))*", original)
    if section:
        block = section.group()
        if re.search(r"(?m)^\s*timeoutPrePost\s*=", block):
            block = re.sub(r"(?m)^\s*timeoutPrePost\s*=.*$", "timeoutPrePost = " + str(timeout), block)
        else:
            block += "\ntimeoutPrePost = " + str(timeout) + "\n"
        updated = original[:section.start()] + block + original[section.end():]
    else:
        updated = original.rstrip() + "\n\n[scripts]\ntimeoutPrePost = " + str(timeout) + "\n"
    if pending is not None:
        files.write(pending, "Restart Veeam Agent after timeout configuration changes.\n")
    return files.write(ini, updated, stat.S_IMODE(ini.stat().st_mode))


def systemctl(*arguments, check=True):
    result = subprocess.run(["systemctl", *arguments], stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if check and result.returncode:
        raise ConfigurationError("systemctl " + " ".join(arguments) + " failed; inspect the service with journalctl")
    return result.returncode == 0


def activate(files, locations, agent_changed):
    # Reload again on retry even if a previous run installed the units before failing.
    systemctl("daemon-reload")
    pending = locations["etc"] / ".agent-restart-required"
    if agent_changed or pending.exists():
        systemctl("restart", "veeamservice.service")
        pending.unlink(missing_ok=True)
    timer = "mold-veeam-restore-agent.timer"
    if not systemctl("is-enabled", timer, check=False):
        systemctl("enable", timer)
    if not systemctl("is-active", timer, check=False):
        systemctl("start", timer)


def require_root():
    if os.geteuid() != 0:
        raise ConfigurationError("Run this script as root on the KVM host")


def require_cryptography():
    try:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM  # noqa: F401
    except ImportError:
        raise ConfigurationError("Install python3-cryptography before configuring the Host") from None


def main(argv=None):
    args = parse_args(argv)
    locations = paths()
    files = FileInstaller()
    phase = "preflight"
    try:
        require_root()
        if args.refresh_runtime_settings:
            require_cryptography()
            with configuration_lock(locations["etc"]):
                refresh_runtime_settings(files, locations)
            return 0
        if not args.install_only:
            require_cryptography()
            if not locations["ini"].is_file():
                raise ConfigurationError("Install Veeam Linux Agent first: /etc/veeam/veeam.ini is missing")
            if not shutil.which("systemctl"):
                raise ConfigurationError("systemctl is required on the KVM host")
            validate_deployment(args)
        with configuration_lock(locations["etc"]):
            if args.install_only:
                phase = "install runtime"
                install_runtime(files, locations, args)
                if shutil.which("systemctl"):
                    systemctl("daemon-reload")
                info(f"Runtime verified at {RUNTIME_DIR}; directories and systemd units prepared. Configure each host with {SCRIPT_DIR / 'veeam-host-config.py'}; timer activation requires completed configuration.")
                return 0
            api = MoldApi(args)
            args.mold_url = api.url
            host = host_context(api, args)
            stage = staging_root(api)
            # Reject collisions before changing remote settings or local credentials.
            conf = locations["etc"] / (safe_name(args.job_name) + ".conf")
            if conf.exists():
                existing = re.search(r"(?m)^VEEAM_JOB_NAME=(.*)$", conf.read_text())
                if not existing or shlex.split(existing[1]) != [args.job_name]:
                    raise ConfigurationError("Existing Job configuration uses the same filename for another Job")
            select_vms(args, api, conf)
            phase = "configure Mold settings"
            if configure_mold(api, host, args):
                raise ConfigurationError("Mold non-dynamic settings changed. Restart the management server, then rerun this command; applied settings are retained")
            phase = "ensure backup offering"
            offering = ensure_offering(api, host, args, locations["etc"] / ".offering-import.json", files)
            phase = "install runtime"
            install_runtime(files, locations, args)
            phase = "write Job configuration and Hooks"
            payload = write_job(files, locations, args, host, stage, offering)
            phase = "configure Veeam Linux Agent"
            agent_changed = set_agent_timeout(files, locations["ini"], args.script_timeout, locations["etc"] / ".agent-restart-required")
            deployed = []
            if args.veeam_script_dir:
                phase = "deploy Veeam Pre/Post scripts"
                deployed = deploy_hooks(args, locations["etc"], host)
                phase = "configure Veeam Agent Pre/Post scripts"
                agent_hooks_configured = configure_agent_hooks(args, host, deployed)
            phase = "activate restore watcher"
            activate(files, locations, agent_changed)
            info("DONE: Veeam host configuration completed. Matching settings and files were reused.")
            info(f"VM schedules: {VM_SCHEDULE_CONFIG_NAME}={str(args.vm_schedule_backup).lower()} (global, all ABLESTACK Veeam host jobs)")
            if deployed:
                for hook, result in zip(("Pre-job", "Post-job"), deployed):
                    action = "copied and verified" if result["changed"] else "unchanged and verified"
                    info(f"Veeam {hook}: {result['path']} ({action}).")
                if agent_hooks_configured:
                    info("Veeam Agent Pre/Post job scripts enabled and verified under Guest Processing > Scripts.")
                else:
                    info("Select both scripts under Guest Processing > Scripts on the Linux Veeam server.")
                info("Keep this directory and use the same --veeam-script-dir on reruns.")
            else:
                info(f"Veeam UI: copy {locations['etc']}/{safe_name(args.job_name)}-pre-notify.sh and -post-notify.sh to VBR and select them under Guest Processing > Scripts; --veeam-script-dir enables automatic copy.")
            info(f"Parent Job SelectedFiles: {payload}. Configure the Job and its host schedule in Veeam UI.")
            return 0
    except (ConfigurationError, SecretKeyError, ScriptDeploymentError, OSError, ValueError, configparser.Error) as exc:
        info(f"FAILED at {phase}: {exc}")
        info("Completed settings/offerings are retained. Changed local files have .bak copies; correct the failure and rerun the same command.")
        return 1


if __name__ == "__main__":
    sys.exit(main())
