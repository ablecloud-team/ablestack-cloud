#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements. See the NOTICE file
# distributed with this work for additional information.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance
# with the License. You may obtain a copy at
# http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
"""Durable, per-instance configuration transaction boundary. Never formats DATA."""
import base64
import contextlib
import fcntl
import re
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import selectors
sys.path.insert(0, str(Path(__file__).resolve().parent))
import tempfile
import time
import uuid

VERSION = 1
ROOT = Path("/var/lib/ablestack-storage/configuration-operations")
OPERATIONS = {"smb service names apply", "directory policy apply", "nfs export apply", "smb share apply", "iscsi target apply",
              "nvmeof subsystem apply", "network endpoint apply"}
TERMINAL = {"COMMITTED", "ROLLED_BACK"}


class Rejected(Exception):
    """A safe public error code, not command output or a secret."""
    def __init__(self, code):
        super().__init__(code)
        self.code = code


def iscsi_acl_permission_plan(value):
    groups = {}
    for target in value.get("targets", []):
        iqn = target.get("targetName")
        if not iqn or target.get("state") in ("Disabled", "Destroyed", "Error"):
            continue
        group = groups.setdefault(iqn, {"luns": set(), "rules": {}})
        lun = int(target.get("lunOrNamespace") or "0")
        if lun < 0:
            raise Rejected("ISCSI_MAPPED_LUN_INVALID")
        group["luns"].add(lun)
        for acl in target.get("acls", []):
            principal = acl.get("principal")
            if not principal or acl.get("state") in ("Disabled", "Destroyed", "Error"):
                continue
            permission = acl.get("permission", "READ_WRITE")
            if permission not in ("READ_ONLY", "READ_WRITE"):
                raise Rejected("ISCSI_ACL_PERMISSION_UNSUPPORTED")
            rules = group["rules"].setdefault(principal, {})
            protected = permission == "READ_ONLY"
            if lun in rules and rules[lun] != protected:
                raise Rejected("ISCSI_ACL_PERMISSION_CONFLICT")
            rules[lun] = protected
    plan = {}
    for iqn, group in groups.items():
        plan[iqn] = {}
        for principal, rules in group["rules"].items():
            missing = group["luns"] - set(rules)
            # Preserve target-wide inheritance when unambiguous; never infer RW
            # for an unspecified LUN from mixed explicit RO/RW policies.
            if missing and len(set(rules.values())) != 1:
                raise Rejected("ISCSI_ACL_PERMISSION_AMBIGUOUS")
            inherited = next(iter(rules.values()))
            plan[iqn][principal] = {lun: rules.get(lun, inherited) for lun in group["luns"]}
    return plan


def iscsi_mapped_lun_permissions(value, apply=False, root=None):
    plan = iscsi_acl_permission_plan(value)
    if root is None:
        from rtslib_fb import RTSRoot
        root = RTSRoot()
    targets = {target.wwn: target for target in root.targets}
    proof = []
    for iqn, principals in plan.items():
        if not principals:
            continue
        if iqn not in targets:
            raise Rejected("ISCSI_TARGET_NOT_READY")
        tpg = next((p for p in targets[iqn].tpgs if p.tag == 1), None)
        if tpg is None:
            raise Rejected("ISCSI_LUN_NOT_READY")
        luns = {lun.lun: lun for lun in tpg.luns}
        acls = {acl.node_wwn: acl for acl in tpg.node_acls}
        for principal, expected in principals.items():
            if principal not in acls:
                raise Rejected("ISCSI_ACL_NOT_READY")
            acl = acls[principal]
            mapped = {lun.mapped_lun: lun for lun in acl.mapped_luns}
            for number, protected in expected.items():
                if number not in luns:
                    raise Rejected("ISCSI_LUN_NOT_READY")
                mapping = mapped.get(number)
                if mapping is not None and mapping.tpg_lun.lun != number:
                    raise Rejected("ISCSI_MAPPED_LUN_IDENTITY_CHANGED")
                if mapping is None:
                    if not apply:
                        raise Rejected("ISCSI_MAPPED_LUN_NOT_READY")
                    from rtslib_fb import MappedLUN
                    mapping = MappedLUN(acl, number, tpg_lun=luns[number], write_protect=protected)
                elif apply and mapping.write_protect != protected:
                    mapping.write_protect = protected
                if mapping.write_protect != protected:
                    raise Rejected("ISCSI_WRITE_PROTECT_MISMATCH")
                proof.append({"target": iqn, "principal": principal, "lun": number, "writeProtect": protected})
    return proof


class RestoreAdmissionRejected(Rejected):
    """Preserve structured, public causes from the existing preflight engine."""
    def __init__(self, protocol, observation):
        import re

        codes = []
        for check in observation.get("checks", []):
            code = check.get("code")
            if check.get("blocking") is True and isinstance(code, str) and re.fullmatch(r"[A-Z][A-Z0-9_]{1,127}", code):
                if code not in codes:
                    codes.append(code)
        if not codes:
            codes.append("RESOURCE_OBSERVATION_UNAVAILABLE" if observation.get("status") != "BLOCKED"
                         else "RESTORE_PROTOCOL_ADMISSION_BLOCKED")
        super().__init__(codes[0])
        self.diagnostic = {"code": self.code, "phase": "PREFLIGHT", "started": False,
                           "protocol": protocol, "blockingcodes": codes}


def atomic_json(path, value):
    path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
    os.chmod(path.parent, 0o700)
    fd, temporary = tempfile.mkstemp(prefix=".configuration-", dir=path.parent)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as stream:
            json.dump(value, stream, sort_keys=True)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, path)
        directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


class IscsiBackstoreIdentityStore:
    """Runtime identity, bound to managed DATA; never a historical /dev path."""
    def __init__(self, path=Path("/var/lib/ablestack-storage/iscsi-identities/identities.json"),
                 saved=Path("/etc/rtslib-fb-target/saveconfig.json")):
        self.path, self.saved = Path(path), Path(saved)

    @staticmethod
    def read_checked(path, missing):
        import stat
        try:
            info = path.lstat()
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                    or info.st_mode & 0o022 or info.st_size > 8 * 1024**2):
                raise Rejected("ISCSI_BACKSTORE_IDENTITY_STORE_INVALID")
            return json.loads(path.read_text())
        except FileNotFoundError:
            return missing
        except (OSError, ValueError) as error:
            raise Rejected("ISCSI_BACKSTORE_IDENTITY_STORE_INVALID") from error

    @staticmethod
    def binding(target):
        try:
            resource = str(uuid.UUID(str(target["uuid"])))
            volume = str(uuid.UUID(str(target["volumeUuid"])))
            size = target["volumeSizeBytes"]
            if type(size) is not int or size <= 0:
                raise ValueError()
            return resource, volume, size
        except (KeyError, ValueError, TypeError) as error:
            raise Rejected("ISCSI_BACKSTORE_IDENTITY_BINDING_INVALID") from error

    @staticmethod
    def wwn(value):
        if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:-]{0,254}", value):
            raise Rejected("ISCSI_BACKSTORE_WWN_INVALID")
        return value

    def load(self):
        value = self.read_checked(self.path, {"version": 1, "entries": {}})
        if not isinstance(value, dict) or value.get("version") != 1 or not isinstance(value.get("entries"), dict):
            raise Rejected("ISCSI_BACKSTORE_IDENTITY_STORE_INVALID")
        seen = set()
        for resource, entry in value["entries"].items():
            if not isinstance(entry, dict) or set(entry) != {"volumeUuid", "bytes", "wwn"}:
                raise Rejected("ISCSI_BACKSTORE_IDENTITY_STORE_INVALID")
            normalized = self.binding({"uuid": resource, "volumeUuid": entry["volumeUuid"], "volumeSizeBytes": entry["bytes"]})
            if normalized[:2] != (resource, entry["volumeUuid"]):
                raise Rejected("ISCSI_BACKSTORE_IDENTITY_STORE_INVALID")
            identity = self.wwn(entry["wwn"])
            if identity in seen:
                raise Rejected("ISCSI_BACKSTORE_IDENTITY_COLLISION")
            seen.add(identity)
        return value

    def legacy_wwn(self, target, previous):
        resource, volume, size = self.binding(target)
        old = [p for p in previous.get("targets", []) if p.get("uuid") == resource]
        if len(old) != 1 or self.binding(old[0]) != (resource, volume, size):
            return None
        saved = self.read_checked(self.saved, {})
        if (not isinstance(saved, dict) or not isinstance(saved.get("storage_objects", []), list)
                or not isinstance(saved.get("targets", []), list)):
            raise Rejected("ISCSI_BACKSTORE_IDENTITY_STORE_INVALID")
        name = "ablestack-" + resource
        objects = [s for s in saved.get("storage_objects", []) if s.get("plugin") == "block" and s.get("name") == name]
        linked = any(t.get("wwn") == target["targetName"] and
                     any(int(l.get("index", -1)) == int(target.get("lunOrNamespace") or 0) and
                         l.get("storage_object") == "/backstores/block/" + name
                         for p in t.get("tpgs", []) for l in p.get("luns", []))
                     for t in saved.get("targets", []))
        if len(objects) == 1 and linked:
            return self.wwn(objects[0].get("wwn"))
        return None

    @staticmethod
    def device(target, devices):
        from volume_identity import resolve_volume_device, flatten_devices, device_for_path
        _, volume, size = IscsiBackstoreIdentityStore.binding(target)
        try:
            actual = resolve_volume_device(devices, volume_uuid=volume, expected_size=size,
                                           allow_blank_size_fallback=False)
            row = device_for_path(flatten_devices(devices), actual["devicePath"])
            if not row or int(row.get("size") or 0) != size:
                raise Rejected("ISCSI_BACKSTORE_DATA_SIZE_MISMATCH")
            return actual["devicePath"]
        except Rejected:
            raise
        except (RuntimeError, ValueError, TypeError) as error:
            raise Rejected("ISCSI_BACKSTORE_DATA_IDENTITY_MISMATCH") from error

    def prepare(self, targets, devices, native, previous, validate, allow_rebind=False):
        self.path.parent.mkdir(parents=True, mode=0o700, exist_ok=True)
        lockfd = os.open(str(self.path) + ".lock", os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
        with os.fdopen(lockfd, "a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            state = self.load()
            entries, planned, changed = state["entries"], {}, False
            previous_ids = {p.get("uuid") for p in previous.get("targets", [])}
            for target in targets:
                if not target.get("targetName") or target.get("state") in ("Disabled", "Destroyed", "Error"):
                    continue
                resource, volume, size = self.binding(target)
                path = self.device(target, devices)
                validate(path)  # Existing mount/ROOT/swap protections run BEFORE any rebuild.
                record = entries.get(resource)
                existing = native.get("ablestack-" + resource)
                if record and (record["volumeUuid"] != volume or size < record["bytes"]):
                    raise Rejected("ISCSI_BACKSTORE_IDENTITY_BINDING_CHANGED")
                if existing and os.path.realpath(existing["devicePath"]) != os.path.realpath(path) and not allow_rebind:
                    raise Rejected("ISCSI_BACKSTORE_DATA_IDENTITY_MISMATCH")
                if record:
                    wanted = record["wwn"]
                elif existing and os.path.realpath(existing["devicePath"]) == os.path.realpath(path):
                    wanted = self.wwn(existing["wwn"])
                else:
                    wanted = self.legacy_wwn(target, previous) if resource in previous_ids else None
                    if wanted is None:
                        if existing or resource in previous_ids:
                            raise Rejected("ISCSI_BACKSTORE_IDENTITY_UNCONFIRMED")
                        wanted = str(uuid.uuid4())
                if existing and self.wwn(existing["wwn"]) != wanted:
                    raise Rejected("ISCSI_BACKSTORE_ACTIVE_WWN_MISMATCH")
                if any(k != resource and e["wwn"] == wanted for k, e in entries.items()):
                    raise Rejected("ISCSI_BACKSTORE_IDENTITY_COLLISION")
                updated = {"volumeUuid": volume, "bytes": size, "wwn": wanted}
                changed |= record != updated
                entries[resource] = updated
                planned[resource] = {"devicePath": path, "wwn": wanted}
            if changed:
                atomic_json(self.path, state)  # Persist identity before deleting or publishing a LUN.
            return planned

    def verify(self, target, native, devices):
        resource, volume, size = self.binding(target)
        record = self.load()["entries"].get(resource)
        if (not record or record["volumeUuid"] != volume or record["bytes"] != size
                or self.device(target, devices) != os.path.realpath(native["devicePath"])
                or self.wwn(native["wwn"]) != record["wwn"]):
            raise Rejected("ISCSI_BACKSTORE_IDENTITY_VERIFY_FAILED")


def remove_drained_csi_target(payload, candidate):
    """Remove only the approved LIO mapping before the legacy reconciler saves config."""
    intent = payload.get("preflight") or {}
    scope = intent.get("iscsidrain") or {}
    iqn = scope.get("target", "")
    if (not iqn.startswith("iqn.2026-01.com.ablecloud:csi.") or scope.get("initiator")
            or intent.get("action") != "DELETE" or intent.get("protocol") != "ISCSI"):
        return
    before = payload["before"]["iscsi target apply"]["targets"]
    rows = [t for t in before if t.get("targetName") == iqn]
    if (not intent.get("drainrequired") or len(rows) != 1
            or iqn != "iqn.2026-01.com.ablecloud:csi." + token(scope.get("primarysharedfs", scope["volume"]))
            or rows[0].get("volumeUuid") != scope["volume"] or rows[0].get("uuid") != scope["uuid"]
            or int(rows[0].get("lunOrNamespace") or 0) != 0 or int(scope.get("lun") or 0) != 0
            or any(t.get("targetName") == iqn or t.get("volumeUuid") == scope["volume"]
                   or t.get("uuid") == scope["uuid"] for t in candidate["targets"])):
        raise Rejected("ISCSI_DRAIN_SCOPE_CHANGED")

    from rtslib_fb import RTSRoot
    root = RTSRoot()
    matches = [t for t in root.targets if t.wwn == iqn]
    stores = [o for o in root.storage_objects if o.name == "ablestack-" + token(scope["uuid"])]
    if not matches and not stores:
        return
    if len(matches) != 1 or len(stores) != 1 or stores[0].plugin != "block":
        raise Rejected("ISCSI_BACKSTORE_IDENTITY_VERIFY_FAILED")
    target, store = matches[0], stores[0]
    groups = list(target.tpgs)
    if len(groups) != 1 or list(groups[0].node_acls):
        raise Rejected("ISCSI_ACL_SET_MISMATCH")
    luns = list(groups[0].luns)
    if (len(luns) != 1 or luns[0].lun != 0 or luns[0].storage_object.path != store.path
            or [item.path for item in store.attached_luns] != [luns[0].path]):
        raise Rejected("ISCSI_LUN_SET_MISMATCH")
    devices = json.loads(checked(["lsblk", "-b", "-J", "-o", "NAME,PATH,TYPE,SIZE,SERIAL,FSTYPE,UUID,MOUNTPOINT"]))["blockdevices"]
    IscsiBackstoreIdentityStore().verify(rows[0], {"wwn": store.wwn, "devicePath": store.udev_path}, devices)
    for session in root.sessions:
        acl = session.get("parent_nodeacl")
        if acl is None or not acl.node_wwn or acl.parent_tpg.parent_target.wwn == iqn:
            raise Rejected("ISCSI_DRAIN_SCOPE_CHANGED")
    target.delete()
    if list(store.attached_luns):
        raise Rejected("ISCSI_LUN_SET_MISMATCH")
    store.delete()


def load(path, default=None):
    try:
        with path.open(encoding="utf-8") as stream:
            return json.load(stream)
    except FileNotFoundError:
        return default


def token(value):
    try:
        return str(uuid.UUID(str(value)))
    except (ValueError, TypeError, AttributeError):
        raise Rejected("INVALID_IDENTITY")


def redact(item):
    if isinstance(item, dict):
        return {key: redact(v) for key, v in item.items()
                if not any(part in key.lower() for part in ("secret", "password", "chapkey", "chapctrlkey"))}
    if isinstance(item, list):
        return [redact(v) for v in item]
    return item


def public_hash(value):
    return hashlib.sha256(json.dumps(redact(value), sort_keys=True,
                                    separators=(",", ":")).encode()).hexdigest()



def smb_share_membership_change(payload):
    """Only a share-set change with identical surviving shares can reload live."""
    operation = "smb share apply"
    before, candidate = payload.get("before", {}), payload.get("candidate", {})
    if set(before) != {operation} or set(candidate) != {operation}:
        return False
    old, new = before[operation], candidate[operation]
    if not old.get("enabled", True) or not new.get("enabled", True):
        return False
    if redact({k: v for k, v in old.items() if k != "shares"}) != redact(
            {k: v for k, v in new.items() if k != "shares"}):
        return False
    old_shares = {row["uuid"]: row for row in old.get("shares", [])}
    new_shares = {row["uuid"]: row for row in new.get("shares", [])}
    retained = old_shares.keys() & new_shares.keys()
    return (bool(retained) and old_shares.keys() != new_shares.keys()
            and all(redact(old_shares[key]) == redact(new_shares[key])
                    and not any(acl.get("password") for acl in new_shares[key].get("acls", []))
                    for key in retained))


class NfsIdentityMapping:
    """Process-bound, volatile evidence. A configuration read never starts a service."""
    VERSION = 1
    MODE = "nfs4IdentityMappingMode"
    REVISION = "nfs4IdentityPolicyRevision"
    def __init__(self, config=Path("/etc/ganesha/ablestack-storage"),
                 run=Path("/run/ablestack-storage/ganesha"),
                 desired=Path("/etc/ablestack-storage/desired-state/nfs-export-apply.json")):
        self.config, self.run, self.desired = Path(config), Path(run), Path(desired)

    @staticmethod
    def policy(value):
        mode = value.get(NfsIdentityMapping.MODE, "NAME_DOMAIN")
        revision = value.get(NfsIdentityMapping.REVISION, 0)
        if mode not in ("NAME_DOMAIN", "NUMERIC") or type(revision) is not int or revision < 0:
            raise Rejected("NFS_IDENTITY_POLICY_INVALID")
        return mode, revision

    @staticmethod
    def lines(value):
        mode, _ = NfsIdentityMapping.policy(value)
        return ["    Allow_Numeric_Owners = true;",
                "    Only_Numeric_Owners = %s;" % ("true" if mode == "NUMERIC" else "false")]

    @staticmethod
    def semantics(text):
        import re
        clean = re.sub(r"(?m)#.*$", "", text)
        block = re.search(r"\bNFSV4\s*\{([^{}]*)\}", clean, re.I)
        body = block.group(1) if block else ""
        def setting(key, default):
            values = re.findall(r"\b" + key + r'\s*=\s*([^;]+);', body, re.I)
            if len(values) > 1:
                raise Rejected("NFS_IDENTITY_CONFIG_AMBIGUOUS")
            return values[0].strip().strip('"') if values else default
        allow, only = setting("Allow_Numeric_Owners", "true").lower(), setting("Only_Numeric_Owners", "false").lower()
        if allow not in ("true", "false") or only not in ("true", "false"):
            raise Rejected("NFS_IDENTITY_CONFIG_INVALID")
        domain = setting("DomainName", "")
        source = "NFSV4.DomainName" if domain else "nfsidmap"
        idmap = setting("IdmapConf", "")
        if not domain and idmap:
            import configparser
            parser = configparser.ConfigParser()
            parser.read(idmap)
            domain = parser.get("General", "Domain", fallback="").strip()
            source = "IdmapConf"
        if not domain:
            try:
                result = subprocess.run(["nfsidmap", "-d"], capture_output=True, text=True, timeout=3, check=False)
                domain = result.stdout.strip() if result.returncode == 0 else ""
            except (OSError, subprocess.TimeoutExpired):
                domain = ""
        # No domain is provisioned or silently invented on read.
        security = sorted({flavor.strip().lower() for line in re.findall(r"\bSecType\s*=\s*([^;]+);", clean, re.I)
                           for flavor in line.split(",")})
        return {"allow": allow == "true", "only": only == "true", "domain": domain, "source": source, "security": security}

    @staticmethod
    def process(pid):
        proc = Path("/proc") / str(int(pid))
        exe = (proc / "exe").resolve(strict=True)
        if exe.name != "ganesha.nfsd":
            raise Rejected("NFS_IDENTITY_PROCESS_INVALID")
        stat = (proc / "stat").read_text().rsplit(")", 1)[1].split()
        return {"pid": int(pid), "boot": Path("/proc/sys/kernel/random/boot_id").read_text().strip(), "start": stat[19]}

    def publish(self, key, path, pid, value):
        mode, revision = self.policy(value)
        semantic = self.semantics(Path(path).read_text())
        if not semantic["allow"] or semantic["only"] != (mode == "NUMERIC"):
            raise Rejected("NFS_IDENTITY_RENDER_MISMATCH")
        if mode == "NUMERIC" and semantic["security"] != ["sys"]:
            raise Rejected("NFS_NUMERIC_AUTH_SYS_REQUIRED")
        receipt = {"mode": mode, "revision": revision, "process": self.process(pid),
                   "signature": public_hash(semantic), "semantic": semantic, "observedat": str(time.time())}
        atomic_json(self.run / (key + ".identity.json"), receipt)

    def complete(self, keys, value):
        mode, revision = self.policy(value)
        atomic_json(self.run / "identity-endpoints.json", {"keys": sorted(keys), "mode": mode, "revision": revision})

    def observe(self, desired=None):
        desired = load(self.desired, {}) if desired is None else desired
        mode, revision = self.policy(desired)
        rows = []
        try:
            manifest = load(self.run / "identity-endpoints.json", {})
            keys = set(manifest.get("keys", [])) | {p.stem for p in self.config.glob("*.conf")}
        except (ValueError, OSError, TypeError):
            return {"observationstatus": "UNKNOWN", "endpoints": [], "observeddomain": "", "observedat": str(time.time())}
        for key in sorted(keys):
            import re
            path = self.config / (key + ".conf")
            if not path.is_file():
                rows.append({"endpoint": key, "state": "DRIFT", "configuredmode": mode, "configuredrevision": revision})
                continue
            body = path.read_text()
            port = re.search(r"\bNFS_Port\s*=\s*(\d+)\s*;", body, re.I)
            row = {"port": int(port.group(1)) if port else 2049, "endpoint": path.stem,
                   "configuredmode": mode, "configuredrevision": revision}
            try:
                receipt = load(self.run / (path.stem + ".identity.json"))
                pid = int((self.run / (path.stem + ".pid")).read_text().strip())
                process = self.process(pid)
                semantic = self.semantics(body)
                if receipt is None:
                    row["state"] = "LEGACY_UNCONFIRMED"
                elif receipt.get("process") != process:
                    row["state"] = "UNKNOWN"
                elif (receipt.get("mode"), receipt.get("revision")) != (mode, revision) or receipt.get("signature") != public_hash(semantic):
                    row["state"] = "DRIFT"
                elif not semantic["allow"] or semantic["only"] != (mode == "NUMERIC"):
                    row["state"] = "DRIFT"
                else:
                    row.update(state="APPLIED", effectivemode=mode, observedrevision=revision,
                               observeddomain=semantic["domain"], observedat=receipt["observedat"])
            except (OSError, ValueError, Rejected):
                row["state"] = "UNKNOWN"
            rows.append(row)
        states = {row["state"] for row in rows}
        status = ("NOT_RUNNING" if not rows else "APPLIED" if states == {"APPLIED"} else
                  "DRIFT" if "DRIFT" in states else "UNKNOWN" if "UNKNOWN" in states else "LEGACY_UNCONFIRMED")
        result = {"observationstatus": status, "endpoints": rows, "observedat": str(time.time()),
                  "observeddomain": self.semantics("")["domain"]}
        if status == "APPLIED":
            domains = {row.get("observeddomain", "") for row in rows}
            result["observeddomain"] = next(iter(domains)) if len(domains) == 1 else ""
            result.update(effectivemode=mode, policyrevision=revision)
        return result

    def inspect(self):
        # Optional NFS observation must not disable unrelated transaction capabilities.
        try:
            return self.observe()
        except (OSError, ValueError, TypeError, KeyError, Rejected):
            return {"observationstatus": "UNKNOWN", "endpoints": [], "observeddomain": "",
                    "observedat": str(time.time()), "code": "NFS_IDENTITY_OBSERVATION_UNAVAILABLE"}

    def verify(self, desired):
        observation = self.observe(desired)
        if observation["observationstatus"] not in ("APPLIED", "NOT_RUNNING"):
            raise Rejected("NFS_IDENTITY_RUNTIME_MISMATCH")
        return observation


def kernel_link_target(path, raw_target):
    """Interpret a kernel readlink value relative to its link, independent of cwd."""
    raw = Path(raw_target)
    return Path(os.path.normpath(str(raw if raw.is_absolute() else path.parent / raw)))


def validated_kernel_links(trees, base=Path("/sys/kernel/config/nvmet")):
    """Validate the complete owned before-image before any kernel mutation."""
    links = {}
    for name, tree in trees.items():
        root = Path(name)
        if root.parent not in (base / "hosts", base / "subsystems", base / "ports"):
            raise Rejected("KERNEL_ROOT_OUTSIDE_SCOPE")
        if tree is None:
            continue
        for relative, raw_target in tree["links"].items():
            parts = Path(relative).parts
            if len(parts) != 2 or not parts[1].startswith("nqn."):
                raise Rejected("KERNEL_LINK_OUTSIDE_SCOPE")
            if root.parent == base / "subsystems" and parts[0] == "allowed_hosts":
                expected = base / "hosts" / parts[1]
            elif root.parent == base / "ports" and parts[0] == "subsystems":
                expected = base / "subsystems" / parts[1]
            else:
                raise Rejected("KERNEL_LINK_OUTSIDE_SCOPE")
            path = root / relative
            target = kernel_link_target(path, raw_target)
            if target != expected or str(target) not in trees or trees[str(target)] is None:
                raise Rejected("KERNEL_LINK_TARGET_OUTSIDE_SCOPE")
            if target.is_symlink():
                raise Rejected("KERNEL_LINK_TARGET_IDENTITY_CHANGED")
            if path.is_symlink():
                if kernel_link_target(path, os.readlink(path)) != target:
                    raise Rejected("KERNEL_LINK_IDENTITY_CHANGED")
            elif path.exists():
                raise Rejected("KERNEL_LINK_COLLISION")
            links[(name, relative)] = target
    return links


def retain_runner_failure_detail(value, private):
    """Expose only the first safe structured child code, never process output."""
    failure = value.get("originalfailure") or {}
    if not isinstance(failure, dict) or failure.get("detail"):
        return
    original = load(Path(private) / "original-runner-result.json", {})
    detail = original.get("result") or {}
    if not isinstance(detail, dict):
        return
    code = detail.get("code", "")
    if not isinstance(code, str):
        return
    if code in ("NFS_EXPORT_VISIBILITY_FAILED", "NFS_LOCAL_ADDRESS_OBSERVATION_UNAVAILABLE") or code.startswith("NFS_CLIENT_"):
        failure["detail"] = {k: detail[k] for k in ("code", "failures", "port", "stage") if k in detail}
    elif failure.get("code") == "PROTOCOL_APPLY_FAILED" and code.startswith("SMB_") and re.fullmatch(r"SMB_[A-Z0-9_]{1,120}", code):
        failure["detail"] = {"code": code, "stage": "SMB_LISTENER"}
    elif (failure.get("code") == "PROTOCOL_APPLY_FAILED"
          and original.get("operation") == "iscsi target apply"
          and re.fullmatch(r"ISCSI_[A-Z0-9_]{1,120}", code)):
        failure["detail"] = {"code": code, "stage": "ISCSI_APPLY"}


class Transaction:
    def __init__(self, root=ROOT, adapter_factory=None):
        self.root = Path(root)
        self.adapter_factory = adapter_factory or RuntimeAdapter

    def paths(self, payload):
        instance = token(payload.get("instanceUuid"))
        operation = token(payload.get("operationid"))
        directory = self.root / instance
        return directory, directory / operation, directory / operation / "status.json"

    @staticmethod
    def bindings_status(value, private):
        receipt = load(private / "pathbindings.json", {})
        if receipt:
            value["pathbindings"] = {k: receipt[k] for k in ("operationid", "instanceUuid")}
            value["pathbindings"]["bindings"] = list(receipt.get("bindings", {}).values())
            if receipt.get("retained"): value["pathbindings"]["retained"] = receipt["retained"]
        names=load(private/"smb-ad-names-receipt.json",{})
        rollback=load(private/"smb-ad-names-rollback-receipt.json",{})
        if names and value.get("state") in ("VERIFIED","COMMITTED"):
            value["smbServiceNameReceipt"]=names
        if rollback and value.get("state")=="ROLLED_BACK":
            value["smbServiceNameRollback"]=rollback
        receipt = load(private / "directory-acl-receipts.json", {})
        if receipt and value.get("state") in ("VERIFIED", "COMMITTED"):
            value["directoryAclReceipts"] = receipt
        else:
            value.pop("directoryAclReceipts", None)
        policy = load(private / "nfs-client-policy.json", {})
        if policy:
            value["nfsClientPolicy"] = {k: policy[k] for k in ("operationid", "phase", "endpoints") if k in policy}
        return value

    def show(self, payload):
        # No flock, service command, device signature query or mutation on this path.
        _, _, status = self.paths(payload)
        value = load(status, {"operationid": token(payload.get("operationid")), "state": "NOT_FOUND"})
        if (value.get("restorePlanDigest") and value.get("state") not in TERMINAL
                and value.get("bootId") != RuntimeAdapter.restore_boot()):
            value.update(state="RECOVERY_REQUIRED", phase="OBSERVING", observationCode="RESTORE_RECEIPT_BOOT_CHANGED")
        if value.get("state") not in TERMINAL:
            # Process identity observation only; never acquires a write lock or applies configuration.
            value["workerActive"] = self.adapter_factory(status.parent).is_running()
            progress = load(status.parent / "runner-progress.json", {})
            if progress:
                value["execution"] = progress
                value["execution"]["overdue"] = time.time() > progress.get("softDeadlineAt", float("inf"))
            value["cancellationSupported"] = False
        if value.get("state") != "NOT_FOUND":
            progress = load(status.parent / "smb-options-progress.json")
            if progress: value["smbOptions"] = progress
        retain_runner_failure_detail(value, status.parent)
        return self.bindings_status(value, status.parent)

    def execute(self, action, payload):
        directory, private, status_path = self.paths(payload)
        directory.mkdir(parents=True, mode=0o700, exist_ok=True)
        os.chmod(directory, 0o700)
        with (directory / "lock").open("a") as lock:
            os.chmod(directory / "lock", 0o600)
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            current = load(status_path)
            if current:
                retain_runner_failure_detail(current, private)
                if (current.get("restorePlanDigest") and current.get("state") not in TERMINAL
                        and current.get("bootId") != RuntimeAdapter.restore_boot()):
                    current.update(state="RECOVERY_REQUIRED", phase="OBSERVING", observationCode="RESTORE_RECEIPT_BOOT_CHANGED")
                    atomic_json(status_path, current)
                    if action == "commit":
                        raise Rejected("RESTORE_RECEIPT_BOOT_CHANGED")
                    return current
            revision = load(directory / "revision.json", {"revision": 0})
            if action == "commit":
                if not current or current.get("state") not in ("VERIFIED", "COMMITTED"):
                    raise Rejected("COMMIT_REQUIRES_VERIFIED_OPERATION")
                if current["targetRevision"] != int(payload["targetRevision"]):
                    raise Rejected("REVISION_CONFLICT")
                if current.get("restorePlanDigest") and current["state"] == "VERIFIED":
                    adapter = self.adapter_factory(private)
                    saved = load(adapter.payload_path, {})
                    current["restoreVerification"] = adapter.verify_restore_receipts(saved["candidate"])
                if current.get("smbListenerOnly"):
                    self.adapter_factory(private).finalize_smb_listeners(payload)
                if (private / "pathbindings.json").exists(): self.adapter_factory(private).finalize_paths()
                atomic_json(directory / "revision.json", {"revision": current["targetRevision"],
                            "operationid": current["operationid"]})
                current.update(state="COMMITTED", phase="COMPLETED")
                self.bindings_status(current, private)
                atomic_json(status_path, current)
                return current
            if action == "resume":
                if not current:
                    raise Rejected("UNKNOWN_OPERATION")
                # Observe only known private material. Never replay a candidate with lost credentials.
                if current.get("state") in TERMINAL or current.get("state") == "VERIFIED":
                    if current.get("state") == "VERIFIED":
                        adapter = self.adapter_factory(private)
                        saved = load(adapter.payload_path, {})
                        if adapter.nfs_client_policy_only(saved):
                            # Explicit recovery revalidates the existing result, never reapplies it.
                            adapter.verify(saved["candidate"])
                        self.bindings_status(current, private)
                        atomic_json(status_path, current)
                    return self.bindings_status(current, private)
                adapter = self.adapter_factory(private)
                if current.get("smbServiceNames"):
                    adapter.smb_name_credentials=(payload.get("secrets") or {}).get("smbAd")
                if adapter.is_running():
                    current.update(state="RECOVERY_REQUIRED", phase="OBSERVING")
                    atomic_json(status_path, current)
                    return current
                if current.get("originalfailure"):
                    # A confirmed failure/rollback intent cannot become a candidate commit
                    # merely because the last successful child result is still on disk.
                    return self.rollback(current, status_path, adapter)
                outcome = adapter.observe_completed()
                if outcome == "VERIFIED":
                    if current.get("restorePlanDigest"):
                        current["restoreVerification"] = adapter.verify_restore_receipts(load(adapter.payload_path)["candidate"])
                    current.update(state="VERIFIED", phase="COMMITTING")
                    self.bindings_status(current, private)
                    atomic_json(status_path, current)
                    return current
                if outcome != "FAILED":
                    current.update(state="RECOVERY_REQUIRED", phase="OBSERVING")
                    atomic_json(status_path, current)
                    return current
                current.setdefault("originalfailure", {"code": "PROTOCOL_APPLY_FAILED", "phase": current["phase"]})
                retain_runner_failure_detail(current, private)
                atomic_json(status_path, current)
                return self.rollback(current, status_path, adapter)
            if action != "apply":
                raise Rejected("UNSUPPORTED_ACTION")
            if current:
                if (current.get("requestHash") != public_hash(payload.get("candidate"))
                        or current.get("restorePlanDigest") != payload.get("restorePlanDigest")):
                    raise Rejected("REQUEST_CONFLICT")
                return self.bindings_status(current, private)  # one logical key never starts a second apply
            if revision["revision"] != int(payload["baseRevision"]):
                raise Rejected("REVISION_CONFLICT")
            for item in directory.glob("*/status.json"):
                other = load(item)
                if other and other.get("state") not in TERMINAL:
                    raise Rejected("RECOVERY_REQUIRED")
            if int(payload["targetRevision"]) != int(payload["baseRevision"]) + 1:
                raise Rejected("REVISION_CONFLICT")
            if any(key not in OPERATIONS for key in (payload.get("candidate") or {})):
                raise Rejected("UNSUPPORTED_OPERATION")
            current = {"operationid": token(payload["operationid"]),
                       "instanceUuid": token(payload["instanceUuid"]),
                       "baseRevision": int(payload["baseRevision"]),
                       "targetRevision": int(payload["targetRevision"]),
                       "requestHash": public_hash(payload["candidate"]),
                       "state": "RUNNING", "phase": "VALIDATING",
                       "rollback": {"state": "NOT_NEEDED"}, "updated": time.time()}
            if "restorePlanDigest" in payload:
                digest = payload["restorePlanDigest"]
                if (not isinstance(digest, str) or len(digest) != 64
                        or any(char not in "0123456789abcdef" for char in digest)
                        or not payload["candidate"] or not set(payload["candidate"]).issubset({
                            "nfs export apply", "smb share apply", "iscsi target apply", "nvmeof subsystem apply"})
                        or set(payload["before"]) != set(payload["candidate"])
                        or any(payload.get(key) for key in ("onlineSmbOptions", "onlineSmbClientAccess", "requireNfsClientPolicy"))
                        or payload["candidate"].get("smb share apply", {}).get("listenerOnly")):
                    raise Rejected("RESTORE_PLAN_CONTRACT")
                current["restorePlanDigest"] = digest
                current["bootId"] = RuntimeAdapter.restore_boot()
                if token(payload.get("restoreBootId")) != current["bootId"]:
                    raise Rejected("RESTORE_PLAN_BOOT_CHANGED")
            if payload.get("candidate", {}).get("smb share apply", {}).get("listenerOnly"):
                current["smbListenerOnly"] = True
            if set(payload.get("candidate", {}))=={"smb service names apply"}:
                current["smbServiceNames"]=True
            atomic_json(status_path, current)
            adapter = self.adapter_factory(private)
            try:
                adapter.preflight(payload)
                adapter.snapshot(payload)
                current.update(phase="APPLYING")
                atomic_json(status_path, current)
                adapter.apply(payload["candidate"])
                current.update(phase="VERIFYING")
                atomic_json(status_path, current)
                adapter.verify(payload["candidate"])
                if current.get("restorePlanDigest"):
                    current["restoreVerification"] = adapter.verify_restore_receipts(payload["candidate"])
                current.update(state="VERIFIED", phase="COMMITTING")
                self.bindings_status(current, private)
                atomic_json(status_path, current)
                return current
            except BaseException as error:
                progress = load(private / "smb-options-progress.json")
                if progress: current["smbOptions"] = progress
                if getattr(error, "code", None) == "NFS_CLIENT_RELOAD_UNCONFIRMED":
                    current.setdefault("originalfailure", {"code": error.code, "phase": current["phase"], "detail": error.detail})
                    current.update(state="RECOVERY_REQUIRED", phase="OBSERVING", rollback={"state": "UNKNOWN"})
                    atomic_json(status_path, current)
                    return current
                if getattr(error, "code", None) in ("APPLY_STILL_RUNNING", "RESULT_OBSERVATION_UNAVAILABLE"):
                    current.update(state="RECOVERY_REQUIRED", phase="OBSERVING", rollback={"state": "UNKNOWN"},
                                   observationCode=getattr(error, "code", "OBSERVATION_UNAVAILABLE"))
                    atomic_json(status_path, current)
                    return current
                # First failure is durable BEFORE compensation. Never expose raw subprocess output.
                failure = error.diagnostic if isinstance(error, RestoreAdmissionRejected) else {
                    "code": getattr(error, "code", "CONFIGURATION_APPLY_FAILED"),
                    "phase": current["phase"], "type": type(error).__name__}
                current.setdefault("originalfailure", failure)
                detail = getattr(error, "detail", None)
                if (str(getattr(error, "code", "")).startswith("NFS_CLIENT_") and isinstance(detail, dict)
                        and detail.get("code") == error.code and detail.get("stage") == "NFS_CLIENT_POLICY"):
                    safe = {"code": error.code, "stage": "NFS_CLIENT_POLICY"}
                    port = detail.get("port")
                    if isinstance(port, int) and not isinstance(port, bool) and 1 <= port <= 65535:
                        safe["port"] = port
                    current["originalfailure"]["detail"] = safe
                retain_runner_failure_detail(current, private)
                if current["phase"] == "VALIDATING":
                    current.update(state="ROLLED_BACK", phase="COMPLETED", rollback={"state": "NOT_NEEDED"})
                    atomic_json(status_path, current)
                    return current
                atomic_json(status_path, current)
                return self.rollback(current, status_path, adapter)

    def rollback(self, current, status_path, adapter):
        current.update(phase="ROLLING_BACK", rollback={"state": "RUNNING"})
        atomic_json(status_path, current)
        try:
            adapter.restore()
            current.update(phase="VERIFYING_ROLLBACK")
            atomic_json(status_path, current)
            adapter.verify_restored()
            current.update(state="ROLLED_BACK", phase="COMPLETED", rollback={"state": "SUCCEEDED"})
            self.bindings_status(current,status_path.parent)
        except BaseException as error:
            current.update(state="RECOVERY_REQUIRED", phase="OBSERVING",
                           rollback={"state": "FAILED", "code": getattr(error, "code", "ROLLBACK_FAILED"),
                                     "type": type(error).__name__})
        atomic_json(status_path, current)
        return current


def checked(args, **kwargs):
    result = subprocess.run(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            timeout=kwargs.pop("timeout", 30), **kwargs)
    if result.returncode:
        raise Rejected("RUNTIME_COMMAND_FAILED")
    return result.stdout


class SmbListenerProfiles:
    """SMB binding overlays. Shared auth/locking; individually owned process groups."""
    VERSION = 1

    def __init__(self, root=Path("/etc/ablestack-storage/smb-listeners"),
                 base=Path("/etc/samba/smb.conf"), namespace=None):
        self.root, self.base, self.namespace = Path(root), Path(base), namespace
        self.manifest = self.root.parent / (self.root.name + ".json")
        self.desired = self.root.parent / "desired-state/smb-share-apply.json"

    @contextlib.contextmanager
    def locked(self):
        if self.root.is_symlink() or self.manifest.is_symlink():
            raise Rejected("SMB_PROFILE_IDENTITY_CHANGED")
        self.root.mkdir(mode=0o700, parents=True, exist_ok=True)
        os.chmod(self.root, 0o700)
        with (self.root / ".lock").open("a") as stream:
            os.chmod(self.root / ".lock", 0o600)
            fcntl.flock(stream, fcntl.LOCK_EX)
            yield

    @staticmethod
    def normalized(value):
        import ipaddress
        rows, seen, identities = [], set(), set()
        for item in value.get("listeners", []):
            if item.get("state") in ("Disabled", "Destroyed", "Error"):
                continue
            identity = token(item.get("id"))
            try:
                ip = ipaddress.IPv4Address(str(item.get("listenIp") or "0.0.0.0"))
                port = int(item.get("port") or 445)
                if ip.is_multicast or ip.is_loopback or not 1 <= port <= 65535:
                    raise ValueError()
            except (ValueError, TypeError):
                raise Rejected("INVALID_SMB_ENDPOINT")
            pair = (str(ip), port)
            if pair in seen or identity in identities:
                raise Rejected("DUPLICATE_SMB_ENDPOINT")
            seen.add(pair); identities.add(identity)
            rows.append({"id": identity, "listenIp": str(ip), "port": port})
        return sorted(rows, key=lambda row: (row["listenIp"], row["port"], row["id"]))

    @staticmethod
    def key(row):
        return token(row["id"]) + "-" + public_hash([row["listenIp"], row["port"]])[:12]

    @staticmethod
    def sockets(pid=None, namespace_pid=None):
        import socket
        owned = None
        if pid:
            try:
                owned = {os.readlink(p) for p in Path("/proc/%s/fd" % pid).iterdir()}
            except OSError:
                return set()
        result = set()
        for line in Path("/proc/%s/net/tcp" % (pid or namespace_pid)).read_text().splitlines()[1:] if pid or namespace_pid else Path("/proc/net/tcp").read_text().splitlines()[1:]:
            fields = line.split()
            if fields[3] != "0A" or owned is not None and "socket:[" + fields[9] + "]" not in owned:
                continue
            raw, port = fields[1].split(":")
            result.add((socket.inet_ntoa(bytes.fromhex(raw)[::-1]), int(port, 16)))
        return result

    def ctl(self, *args):
        return checked(["systemctl"] + list(args)).decode().strip()

    def validated_unit(self, row):
        self.normalized({"listeners": [row]})
        expected = "smbd.service" if row.get("kind") == "legacy" else "ablestack-smb-" + self.key(row) + ".service"
        if row.get("unit") != expected or row.get("key") != (row["id"] + "-legacy" if row.get("kind") == "legacy" else self.key(row)):
            raise Rejected("SMB_PROFILE_IDENTITY_CHANGED")
        return expected

    def raw_pid(self, row):
        self.validated_unit(row)
        result = subprocess.run(["systemctl", "show", row["unit"], "-p", "MainPID", "-p", "LoadState"],
                                capture_output=True, text=True, timeout=10, env={**os.environ, "LC_ALL": "C"})
        values = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
        if values.get("LoadState") == "not-found" or result.returncode and "could not be found" in result.stderr:
            return 0
        if result.returncode:
            raise Rejected("SMB_UNIT_OBSERVATION_UNAVAILABLE")
        return int(values.get("MainPID") or 0)

    def pid(self, row):
        try:
            pid = self.raw_pid(row)
            if pid <= 1 or Path("/proc/%d/exe" % pid).resolve() != Path("/usr/sbin/smbd").resolve():
                return None
            args = Path("/proc/%d/cmdline" % pid).read_bytes().split(b"\0")
            if row.get("kind") != "legacy":
                config = self.root / (row["key"] + ".conf")
                if row["unit"] != "ablestack-smb-" + row["key"] + ".service":
                    return None
                if str(config).encode() not in args and ("--configfile=" + str(config)).encode() not in args:
                    return None
                if config.is_symlink() or hashlib.sha256(config.read_bytes()).hexdigest() != row.get("configHash"):
                    return None
                if os.getpgid(pid) != pid:
                    return None
                # systemd already creates the isolated process group.  Keep its
                # cgroup ownership proof when Samba skips its own setsid().
                group = self.ctl("show", row["unit"], "-p", "ControlGroup", "--value")
                memberships = {line.split(":", 2)[2] for line in
                               Path("/proc/%d/cgroup" % pid).read_text().splitlines()}
                if not group or group not in memberships:
                    return None
            return pid
        except (OSError, ValueError, Rejected):
            return None

    def ready(self, row, profiles):
        if row.get("kind") == "covered":
            owner = profiles.get(row.get("coveredBy"))
            return bool(owner and owner.get("kind") != "covered" and self.ready(owner, profiles))
        pid = self.pid(row)
        return bool(pid and (row["listenIp"], row["port"]) in self.sockets(pid))

    def record(self, row):
        key = self.key(row)
        return {**row, "key": key, "kind": "profile", "unit": "ablestack-smb-" + key + ".service"}

    def configuration(self, row):
        key = row["key"]
        if key != self.key(row):
            raise Rejected("INVALID_SMB_PROFILE_KEY")
        pid_dir = self.root / key
        pid_dir.mkdir(mode=0o700, exist_ok=True)
        binding = (" interfaces = " + row["listenIp"] + "\n bind interfaces only = yes\n"
                   if row["listenIp"] != "0.0.0.0" else " bind interfaces only = no\n interfaces =\n")
        text = ("[global]\n include = " + str(self.base) + "\n[global]\n"
                " smb ports = " + str(row["port"]) + "\n" + binding +
                " pid directory = " + str(pid_dir) + "\n")
        path = self.root / (key + ".conf")
        if path.is_symlink():
            raise Rejected("SMB_PROFILE_IDENTITY_CHANGED")
        if not path.exists() or path.read_text() != text:
            fd, temporary = tempfile.mkstemp(prefix=".smb-", dir=self.root)
            try:
                os.fchmod(fd, 0o600)
                with os.fdopen(fd, "w") as stream:
                    stream.write(text); stream.flush(); os.fsync(stream.fileno())
                checked(["testparm", "-s", temporary])
                os.replace(temporary, path)
            finally:
                if os.path.exists(temporary):
                    os.unlink(temporary)
        row["configHash"] = hashlib.sha256(path.read_bytes()).hexdigest()
        return path

    def start(self, row, profiles):
        if self.ready(row, profiles):
            return
        if row.get("kind") == "covered":
            if not self.ready(row, profiles):
                raise Rejected("SMB_COVERING_LISTENER_UNAVAILABLE")
            return
        if row.get("kind") == "legacy":
            if self.namespace:
                raise Rejected("SMB_LEGACY_OUTSIDE_SCOPE")
            checked(["systemctl", "start", "smbd"])
        else:
            pair = (row["listenIp"], row["port"])
            if any(port == pair[1] and (ip == pair[0] or ip == "0.0.0.0" or pair[0] == "0.0.0.0")
                   for ip, port in self.sockets(namespace_pid=int(self.namespace.parent.parent.name) if self.namespace else None)):
                raise Rejected("SMB_ENDPOINT_IN_USE")
            config = self.configuration(row)
            args = ["systemd-run", "--quiet", "--collect", "--unit=" + row["unit"],
                    "--property=Type=simple", "--property=Restart=no",
                    "--property=KillMode=control-group"]
            if self.namespace:
                args.append("--property=NetworkNamespacePath=" + str(self.namespace))
            args += ["/usr/sbin/smbd", "-F", "--no-process-group", "--configfile=" + str(config)]
            checked(args)
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            if self.ready(row, profiles):
                return
            time.sleep(.1)
        # Stop only the unit whose executable/config proves ownership.
        if self.pid(row):
            self.stop(row)
        raise Rejected("SMB_ENDPOINT_NOT_OWNED_OR_READY")

    def stop(self, row):
        if row.get("kind") == "covered":
            return
        raw_pid = self.raw_pid(row)
        if raw_pid and not self.pid(row):
            raise Rejected("SMB_PROFILE_OWNERSHIP_CHANGED")
        if raw_pid:
            if row.get("implicitLegacy"):
                self.verify_implicit_legacy(row["implicitLegacy"])
            self.ctl("stop", row["unit"])
        if row.get("kind") == "legacy":
            self.ctl("disable", "smbd")
        elif row["key"] != self.key(row):
            raise Rejected("INVALID_SMB_PROFILE_KEY")
        else:
            path = self.root / (row["key"] + ".conf")
            if path.exists():
                if path.is_symlink() or hashlib.sha256(path.read_bytes()).hexdigest() != row.get("configHash"):
                    raise Rejected("SMB_PROFILE_OWNERSHIP_CHANGED")
                path.unlink()
            with contextlib.suppress(FileNotFoundError):
                (self.root / row["key"]).rmdir()

    @staticmethod
    def legacy_sockets(pid):
        """Owned IPv4 and IPv6 LISTEN sockets; legacy rollback restores both."""
        import socket
        owned = {os.readlink(p) for p in Path("/proc/%s/fd" % pid).iterdir()}
        result = set()
        for family, name in ((socket.AF_INET, "tcp"), (socket.AF_INET6, "tcp6")):
            path = Path("/proc/%s/net/%s" % (pid, name))
            if not path.exists() and family == socket.AF_INET6:
                continue
            for line in path.read_text().splitlines()[1:]:
                fields = line.split()
                if fields[3] != "0A" or "socket:[" + fields[9] + "]" not in owned:
                    continue
                raw, port = fields[1].split(":")
                data = bytes.fromhex(raw)
                data = data[::-1] if family == socket.AF_INET else b"".join(data[n:n+4][::-1] for n in range(0, 16, 4))
                result.add((socket.inet_ntop(family, data), int(port, 16)))
        return sorted([list(item) for item in result])

    def legacy_process(self):
        values = dict(line.split("=", 1) for line in self.ctl(
            "show", "smbd", "-p", "MainPID", "-p", "ControlGroup", "-p", "UnitFileState").splitlines() if "=" in line)
        pid = int(values.get("MainPID") or 0)
        if not pid:
            return None
        proc = Path("/proc/%s" % pid)
        if (proc / "exe").resolve() != Path("/usr/sbin/smbd").resolve():
            raise Rejected("SMB_LEGACY_PROCESS_UNCONFIRMED")
        args = (proc / "cmdline").read_bytes().split(b"\0")
        config = Path("/etc/samba/smb.conf")
        for index, arg in enumerate(args):
            if arg in (b"-s", b"--configfile") and index + 1 < len(args):
                config = Path(os.fsdecode(args[index + 1]))
            elif arg.startswith(b"--configfile="):
                config = Path(os.fsdecode(arg.split(b"=", 1)[1]))
        groups = {line.split(":", 2)[2] for line in (proc / "cgroup").read_text().splitlines()}
        if config.resolve() != self.base.resolve() or not values.get("ControlGroup") or values["ControlGroup"] not in groups:
            raise Rejected("SMB_LEGACY_CONFIGURATION_UNCONFIRMED")
        start = (proc / "stat").read_text().rsplit(")", 1)[1].split()[19]
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        return {"pid": pid, "start": start, "boot": boot, "unitState": values.get("UnitFileState", "")}

    @staticmethod
    def legacy_file(path):
        import stat
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022 or info.st_size > 4 * 1024 * 1024:
            raise Rejected("SMB_LEGACY_CONFIGURATION_UNCONFIRMED")
        return {"sha256": hashlib.sha256(path.read_bytes()).hexdigest(), "uid": info.st_uid,
                "gid": info.st_gid, "mode": info.st_mode & 0o777}

    def implicit_legacy(self, before, instance=None):
        """Read-only proof of the existing implicit default; never fabricates endpoint rows."""
        if self.namespace or self.manifest.exists() or self.normalized(before):
            return None
        process = self.legacy_process()
        if process is None:
            return None
        persisted = load(self.desired, {})
        identity = token(instance or before.get("instanceUuid"))
        if (not before.get("enabled", True) or not persisted.get("enabled", True) or
                persisted.get("instanceUuid") != identity or before.get("instanceUuid") != identity or
                self.normalized(persisted)):
            raise Rejected("SMB_LEGACY_IDENTITY_UNCONFIRMED")
        base, desired = self.legacy_file(self.base), self.legacy_file(self.desired)
        ports = checked(["testparm", "-s", "--parameter-name=smb ports", str(self.base)]).decode().split()
        interfaces = checked(["testparm", "-s", "--parameter-name=interfaces", str(self.base)]).decode().strip()
        bind = checked(["testparm", "-s", "--parameter-name=bind interfaces only", str(self.base)]).decode().strip().lower()
        if len(ports) != 1 or not ports[0].isdigit() or interfaces or bind not in ("no", "false"):
            raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")
        port = int(ports[0])
        sockets = self.legacy_sockets(process["pid"])
        allowed = {("0.0.0.0", port), ("::", port)}
        if ("0.0.0.0", port) not in map(tuple, sockets) or not set(map(tuple, sockets)).issubset(allowed):
            raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")
        return {"version": 1, "instanceUuid": identity, "mode": "IMPLICIT_LEGACY", "port": port,
                "process": process, "base": base, "desired": desired, "sockets": sockets}

    def verify_implicit_legacy(self, proof, allow_restart=False):
        process = self.legacy_process()
        expected = proof["process"]
        if (process is None or process["boot"] != expected["boot"] or
                not allow_restart and any(process[k] != expected[k] for k in ("pid", "start"))):
            raise Rejected("SMB_LEGACY_PROCESS_CHANGED")
        if process.get("unitState") != expected.get("unitState"):
            raise Rejected("SMB_LEGACY_UNIT_STATE_CHANGED")
        if self.legacy_file(self.base) != proof["base"] or self.legacy_file(self.desired) != proof["desired"]:
            raise Rejected("SMB_LEGACY_BEFORE_IMAGE_CHANGED")
        if self.legacy_sockets(process["pid"]) != proof["sockets"]:
            raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")
        return process

    def implicit_connections(self, proof):
        ports = {int(item[1]) for item in proof["sockets"]}
        count = 0
        for name in ("tcp", "tcp6"):
            path = Path("/proc/%s/net/%s" % (proof["process"]["pid"], name))
            if path.exists():
                count += sum(1 for line in path.read_text().splitlines()[1:]
                             if line.split()[3] == "01" and int(line.split()[1].split(":")[1], 16) in ports)
        return count

    def restore_implicit_legacy(self, proof):
        if self.legacy_file(self.base) != proof["base"] or self.legacy_file(self.desired) != proof["desired"]:
            raise Rejected("SMB_LEGACY_BEFORE_IMAGE_CHANGED")
        if self.legacy_process() is None:
            self.ctl("start", "smbd")
        if proof["process"].get("unitState") == "enabled":
            self.ctl("enable", "smbd")
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            if self.legacy_process() is not None:
                try:
                    self.verify_implicit_legacy(proof, allow_restart=True)
                    return
                except Rejected as error:
                    if error.code != "SMB_LEGACY_BINDING_UNCONFIRMED":
                        raise
            time.sleep(.1)
        raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")

    def bootstrap(self, value, before):
        state = load(self.manifest)
        if state:
            if state.get("instanceUuid") != token(value.get("instanceUuid")):
                raise Rejected("SMB_INSTANCE_IDENTITY_CHANGED")
            return state
        profiles = {}
        previous = self.normalized(before)
        legacy_pid = 0 if self.namespace else int(self.ctl("show", "smbd", "-p", "MainPID", "--value") or 0)
        if legacy_pid:
            desired = load(self.desired, {})
            implicit = self.implicit_legacy(before, value.get("instanceUuid")) if not previous else None
            if implicit:
                identity = str(uuid.uuid5(uuid.UUID(value["instanceUuid"]), "implicit-smbd"))
                row = {"id": identity, "listenIp": "0.0.0.0", "port": implicit["port"],
                       "key": identity + "-legacy", "kind": "legacy", "unit": "smbd.service",
                       "implicitLegacy": implicit}
                return {"schemaVersion": self.VERSION, "instanceUuid": value["instanceUuid"],
                        "profiles": {row["key"]: row}, "implicitManifestAbsent": True}
            if len(previous) != 1 or desired.get("instanceUuid") != value.get("instanceUuid"):
                raise Rejected("SMB_LEGACY_IDENTITY_UNCONFIRMED")
            row = {**previous[0], "key": previous[0]["id"] + "-legacy", "kind": "legacy", "unit": "smbd.service"}
            observed = {(ip, port) for ip, port in self.sockets(legacy_pid) if not ip.startswith("127.")}
            if observed != {(row["listenIp"], row["port"])} or not self.pid(row):
                raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")
            profiles[row["key"]] = row
        elif not self.namespace and self.base == Path("/etc/samba/smb.conf") and not load(self.desired):
            if value.get("shares") or (value.get("identityDomain") or {}).get("domainName"):
                raise Rejected("SMB_BASE_CONFIGURATION_UNCONFIRMED")
            self.base.write_text("[global]\n security = user\n workgroup = WORKGROUP\n"
                                 " passdb backend = tdbsam\n load printers = no\n"
                                 " printing = bsd\n disable spoolss = yes\n")
            os.chmod(self.base, 0o644)
        for old in previous:
            if not any(row["id"] == old["id"] for row in profiles.values()):
                row = self.record(old); profiles[row["key"]] = row
                self.configuration(row); self.start(row, profiles)
        return {"schemaVersion": self.VERSION, "instanceUuid": token(value["instanceUuid"]), "profiles": profiles}

    def remember_added_aliases(self, state, desired, original):
        old = {address.get("local") for row in original for address in row.get("addr_info", [])}
        current = json.loads(checked(["ip", "-j", "addr", "show"]))
        network = load(self.root.parent / "network-endpoints.json", {}).get("endpoints", [])
        wanted = {row["listenIp"] for row in desired}
        owned = state.setdefault("ownedAliases", {})
        for link in current:
            for address in link.get("addr_info", []):
                ip = address.get("local")
                if ip not in wanted or ip in old or not address.get("secondary"):
                    continue
                entry = next((e for e in network if e.get("listenIp") == ip), None)
                if not entry or str(entry.get("macAddress", "")).lower() != str(link.get("address", "")).lower():
                    continue
                if int(entry.get("prefixlen", -1)) != int(address["prefixlen"]):
                    continue
                owned[ip] = {"listenIp": ip, "interface": link["ifname"], "macAddress": link["address"].lower(),
                             "prefixlen": address["prefixlen"]}

    def release_owned_aliases(self, state, value):
        requested = value.get("releaseAddresses", [])
        if not requested:
            return
        owned = state.setdefault("ownedAliases", {})
        desired = self.normalized(value)
        path = self.root.parent / "network-endpoints.json"
        for ip in requested:
            alias = owned.get(ip)
            # A server-side reference check is required too. The guest additionally
            # rejects arbitrary/manual/primary addresses and active SMB bindings.
            if not alias or any(row["listenIp"] in (ip, "0.0.0.0") for row in desired):
                raise Rejected("SMB_ALIAS_RELEASE_NOT_OWNED")
            network = load(path, {})
            entries = network.get("endpoints", [])
            entry = next((e for e in entries if e.get("listenIp") == ip), None)
            if entry and (str(entry.get("macAddress", "")).lower() != alias["macAddress"] or
                          int(entry.get("prefixlen", -1)) != alias["prefixlen"]):
                raise Rejected("SMB_ALIAS_IDENTITY_CHANGED")
            current = json.loads(checked(["ip", "-j", "addr", "show"]))
            link = next((row for row in current if row.get("ifname") == alias["interface"] and
                         str(row.get("address", "")).lower() == alias["macAddress"]), None)
            if link is None:
                raise Rejected("SMB_ALIAS_IDENTITY_CHANGED")
            address = next((a for a in link.get("addr_info", []) if a.get("local") == ip), None)
            if address:
                if not entry or not address.get("secondary") or address.get("prefixlen") != alias["prefixlen"]:
                    raise Rejected("SMB_ALIAS_RELEASE_NOT_SECONDARY")
                checked(["ip", "addr", "del", ip + "/" + str(alias["prefixlen"]), "dev", alias["interface"]])
            if entry:
                network["endpoints"] = [e for e in entries if e.get("listenIp") != ip]
                atomic_json(path, network)
            owned.pop(ip)
            atomic_json(self.manifest, state)

    def stage(self, value, before, operation, original_network=None):
        operation = token(operation)
        desired = self.normalized(value)
        with self.locked():
            state = self.bootstrap(value, before)
            if not desired and value.get("enabled", True):
                legacy = next((p.get("implicitLegacy") for p in state["profiles"].values() if p.get("implicitLegacy")), None)
                if legacy:
                    self.verify_implicit_legacy(legacy)
                    return {"success": True, "runtimeReady": True, "listeners": 0, "legacyUnchanged": True}
            pending = state.get("pending")
            if pending and (pending["operationid"] != operation or pending["hash"] != public_hash(value)):
                raise Rejected("SMB_LISTENER_OPERATION_PENDING")
            if not pending:
                pending = {"operationid": operation, "hash": public_hash(value),
                           "before": json.loads(json.dumps(state["profiles"])), "value": redact(value)}
                state["pending"] = pending
            profiles = state["profiles"]
            pending.setdefault("implicitManifestAbsent", state.get("implicitManifestAbsent", False))
            for old in profiles.values():
                proof = old.get("implicitLegacy")
                if proof:
                    captured = value.get("listenerImplicitBefore")
                    if not captured or any(captured.get(k) != v for k, v in proof.items()):
                        raise Rejected("SMB_LEGACY_BEFORE_IMAGE_CHANGED")
                    if self.legacy_process() is not None:
                        self.verify_implicit_legacy(proof)
                        if self.implicit_connections(proof):
                            raise Rejected("SMB_LEGACY_DRAIN_REQUIRED")
                        if old["key"] not in pending.setdefault("stoppedImplicit", []):
                            pending["stoppedImplicit"].append(old["key"])
                        atomic_json(self.manifest, state)
                        self.stop(old)
            pending.setdefault("beforeOwnedAliases", json.loads(json.dumps(state.get("ownedAliases", {}))))
            if original_network is not None:
                self.remember_added_aliases(state, desired, original_network)
            wanted = []
            wildcards = {row["port"]: row for row in desired if row["listenIp"] == "0.0.0.0"}
            for item in desired:
                existing = next((row for row in profiles.values()
                                 if row["id"] == item["id"] and row["listenIp"] == item["listenIp"] and row["port"] == item["port"]), None)
                row = existing or self.record(item)
                owner = wildcards.get(item["port"])
                if owner and item["listenIp"] != "0.0.0.0":
                    cover = next((p for p in profiles.values() if p["id"] == owner["id"] and p["listenIp"] == "0.0.0.0"), None)
                    if not cover:
                        raise Rejected("SMB_WILDCARD_TRANSITION_REQUIRES_REVIEW")
                    row = {**row, "kind": "covered", "coveredBy": cover["key"]}
                elif item["listenIp"] == "0.0.0.0" and not existing:
                    if any(p["port"] == item["port"] and p["listenIp"] != "0.0.0.0" for p in profiles.values()):
                        raise Rejected("SMB_WILDCARD_TRANSITION_REQUIRES_REVIEW")
                if row.get("kind") == "profile":
                    self.configuration(row)
                profiles[row["key"]] = row; wanted.append(row["key"])
                pending["wanted"] = wanted
                atomic_json(self.manifest, state)
                self.start(row, profiles)
                atomic_json(self.manifest, state)
            pending["wanted"] = wanted
            atomic_json(self.manifest, state)
            self.verify(value, state)
            return {"success": True, "runtimeReady": True, "listeners": len(wanted)}

    def verify_legacy_restored(self, value, snapshot):
        # A failed first migration may never have created a profile manifest.
        # Prove the original configuration and actual legacy listener read-only.
        import base64
        rows = self.normalized(value)
        proof = snapshot.get("smbLegacy")
        if proof:
            self.verify_implicit_legacy(proof, allow_restart=proof.get("stopAllowed") is True)
            return
        if not rows and snapshot.get("smbLegacyBoot"):
            for path in (self.base, self.desired):
                image = snapshot["files"].get(str(path))
                if not image:
                    raise Rejected("SMB_LEGACY_BEFORE_IMAGE_UNAVAILABLE")
                expected = {"sha256": hashlib.sha256(base64.b64decode(image["content"])).hexdigest(),
                            "uid": image["uid"], "gid": image["gid"], "mode": image["mode"]}
                if self.legacy_file(path) != expected:
                    raise Rejected("SMB_LEGACY_BEFORE_IMAGE_CHANGED")
            proof = self.implicit_legacy(value)
            if proof:
                process = proof["process"]
                proc = Path("/proc/%s/stat" % process["pid"]).read_text().rsplit(")", 1)[1].split()
                btime = int(next(line.split()[1] for line in Path("/proc/stat").read_text().splitlines() if line.startswith("btime ")))
                birth = btime + int(proc[19]) / os.sysconf("SC_CLK_TCK")
                epoch = snapshot.get("smbListeners", {}).get("observedEpoch", 0)
                if process["boot"] != snapshot["smbLegacyBoot"] or not epoch or birth > epoch:
                    raise Rejected("SMB_LEGACY_PROCESS_CHANGED")
                self.verify_implicit_legacy(proof)
                return
        if str(self.manifest) in snapshot["files"]:
            raise Rejected("SMB_PROFILE_BEFORE_IMAGE_MISSING")
        for path in (self.base, self.desired):
            image = snapshot["files"].get(str(path))
            if rows and not image:
                raise Rejected("SMB_LEGACY_BEFORE_IMAGE_UNAVAILABLE")
            if image:
                info = path.stat()
                if (path.is_symlink() or path.read_bytes() != base64.b64decode(image["content"]) or
                        (info.st_uid, info.st_gid, info.st_mode & 0o777) !=
                        (image["uid"], image["gid"], image["mode"])):
                    raise Rejected("SMB_LEGACY_BEFORE_IMAGE_CHANGED")
        if not rows:
            if int(self.ctl("show", "smbd", "-p", "MainPID", "--value") or 0):
                raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")
            return
        persisted = load(self.desired, {})
        if len(rows) != 1 or persisted.get("instanceUuid") != value.get("instanceUuid") or self.normalized(persisted) != rows:
            raise Rejected("SMB_LEGACY_IDENTITY_UNCONFIRMED")
        row = {**rows[0], "key": rows[0]["id"] + "-legacy", "kind": "legacy", "unit": "smbd.service"}
        pid = self.pid(row)
        if not pid or {(ip, port) for ip, port in self.sockets(pid) if not ip.startswith("127.")} != {(row["listenIp"], row["port"])}:
            raise Rejected("SMB_LEGACY_BINDING_UNCONFIRMED")
        args = Path("/proc/%s/cmdline" % pid).read_bytes().split(b"\0")
        config = None
        for index, arg in enumerate(args):
            if arg in (b"-s", b"--configfile") and index + 1 < len(args):
                config = os.fsdecode(args[index + 1])
            elif arg.startswith(b"--configfile="):
                config = os.fsdecode(arg.split(b"=", 1)[1])
        if (Path(config).resolve() if config else Path("/etc/samba/smb.conf")) != self.base.resolve():
            raise Rejected("SMB_LEGACY_CONFIGURATION_UNCONFIRMED")
        for observed in snapshot.get("smbListeners", {}).get("listeners", []):
            if observed.get("id") == row["id"] and observed.get("pid") and observed["pid"] != pid:
                raise Rejected("SMB_LEGACY_PROCESS_CHANGED")

    def verify(self, value, state=None):
        state = state or load(self.manifest, {})
        profiles = state.get("profiles", {})
        for desired in self.normalized(value):
            row = next((p for p in profiles.values() if p["id"] == desired["id"] and
                        p["listenIp"] == desired["listenIp"] and p["port"] == desired["port"]), None)
            if not row or not self.ready(row, profiles):
                raise Rejected("SMB_LISTENER_NOT_READY")

    def commit(self, operation):
        with self.locked():
            state = load(self.manifest, {})
            pending = state.get("pending")
            if not pending:
                return
            if pending["operationid"] != token(operation):
                raise Rejected("SMB_LISTENER_OPERATION_IDENTITY_CHANGED")
            wanted = set(pending.get("wanted", []))
            for key, row in list(state["profiles"].items()):
                if key not in wanted:
                    if any(p.get("coveredBy") == key for k, p in state["profiles"].items() if k in wanted):
                        raise Rejected("SMB_WILDCARD_STILL_REFERENCED")
                    self.stop(row); state["profiles"].pop(key)
                    atomic_json(self.manifest, state)
            self.verify(pending["value"], state)
            self.release_owned_aliases(state, pending["value"])
            value = pending["value"]
            atomic_json(self.desired, {k: v for k, v in value.items()
                                       if k not in ("configurationOperationId", "releaseAddresses", "listenerImplicitBefore", "listenerOnly")})
            state.pop("pending")
            atomic_json(self.manifest, state)

    def rollback(self, operation, restore_before=None):
        with self.locked():
            state = load(self.manifest, {})
            pending = state.get("pending")
            if not pending:
                return
            if pending["operationid"] != token(operation):
                raise Rejected("SMB_LISTENER_OPERATION_IDENTITY_CHANGED")
            previous = pending["before"]
            for key, row in state["profiles"].items():
                if key not in previous:
                    self.stop(row)
            state["profiles"] = previous
            atomic_json(self.manifest, state)
            if restore_before is not None:
                restore_before()
            for key in pending.get("stoppedImplicit", []):
                self.restore_implicit_legacy(previous[key]["implicitLegacy"])
            state["ownedAliases"] = pending.get("beforeOwnedAliases", state.get("ownedAliases", {}))
            state.pop("pending")
            if pending.get("implicitManifestAbsent"):
                self.manifest.unlink()
            else:
                atomic_json(self.manifest, state)

    def boot(self, value):
        state = load(self.manifest, {})
        if state.get("pending"):
            with self.locked():
                for row in sorted(state["profiles"].values(), key=lambda row: row.get("kind") == "covered"):
                    self.start(row, state["profiles"])
                atomic_json(self.manifest, state)
            return
        operation = str(uuid.UUID(int=0))
        self.stage(value, value, operation)
        self.commit(operation)

    def stop_all(self):
        with self.locked():
            state = load(self.manifest, {})
            for row in state.get("profiles", {}).values():
                self.stop(row)

    def refresh(self, value, share_membership_only=False):
        with self.locked():
            old = load(self.manifest, {})
            if old.get("pending"):
                for row in sorted(old["profiles"].values(), key=lambda row: row.get("kind") == "covered"):
                    self.start(row, old["profiles"])
                return
            if share_membership_only and self.reload_running_profiles(value, old):
                return
            for row in old.get("profiles", {}).values():
                self.stop(row)
            state = {"schemaVersion": 1, "instanceUuid": token(value["instanceUuid"]), "profiles": {},
                     "ownedAliases": old.get("ownedAliases", {})}
            atomic_json(self.manifest, state)
            for item in self.normalized(value):
                row = self.record(item)
                wildcard = next((r for r in state["profiles"].values() if r["listenIp"] == "0.0.0.0" and r["port"] == row["port"]), None)
                if wildcard and row["listenIp"] != "0.0.0.0":
                    row.update(kind="covered", coveredBy=wildcard["key"])
                self.configuration(row) if row["kind"] != "covered" else None
                state["profiles"][row["key"]] = row
                atomic_json(self.manifest, state)
                self.start(row, state["profiles"])
                atomic_json(self.manifest, state)
            self.verify(value, state)

    def reload_running_profiles(self, value, state):
        profiles = state.get("profiles", {})
        owned = [row for row in profiles.values() if row.get("kind") != "covered"]
        if not any(self.raw_pid(row) for row in owned):
            return False  # A stopped service still needs to be started.
        desired = {(r["id"], r["listenIp"], r["port"]) for r in self.normalized(value)}
        observed = {(r["id"], r["listenIp"], r["port"]) for r in profiles.values()}
        if (state.get("instanceUuid") != token(value.get("instanceUuid")) or desired != observed
                or not all(self.ready(row, profiles) for row in profiles.values())):
            raise Rejected("SMB_RELOAD_LISTENER_IDENTITY_CHANGED")
        saved = {row["key"]: self.pid(row) for row in owned}
        if not all(saved.values()):
            raise Rejected("SMB_RELOAD_LISTENER_IDENTITY_CHANGED")
        for row in owned:
            config = self.base if row.get("kind") == "legacy" else self.configuration(row)
            checked(["testparm", "-s", str(config)])
            control = ["smbcontrol", "-s", str(config), "-t", "10", str(saved[row["key"]])]
            checked([*control, "reload-config"], timeout=15)
            checked([*control, "ping"], timeout=15)
        if any(self.pid(row) != saved[row["key"]] for row in owned):
            raise Rejected("SMB_RELOAD_LISTENER_IDENTITY_CHANGED")
        self.verify(value, state)
        return True

    def show(self):
        state = load(self.manifest, {})
        profiles = state.get("profiles", {})
        if not state and not self.namespace:
            desired = load(self.desired, {})
            rows = self.normalized(desired)
            if len(rows) == 1:
                row = {**rows[0], "key": rows[0]["id"] + "-legacy", "kind": "legacy", "unit": "smbd.service"}
                profiles[row["key"]] = row
        result = []
        for row in profiles.values():
            ready = self.ready(row, profiles)
            result.append({"id": row["id"], "listenIp": row["listenIp"], "port": row["port"],
                           "state": ("COVERED" if row.get("kind") == "covered" else "READY") if ready else "UNKNOWN",
                           "coveredBy": profiles.get(row.get("coveredBy"), {}).get("id"), "pid": self.pid(row) if row.get("kind") != "covered" else None})
        return {"version": self.VERSION, "configured": bool(state or result), "listeners": result,
                "ownedAliases": list(state.get("ownedAliases", {}).values()), "pending": bool(state.get("pending")),
                "observedEpoch": time.time()}


# NFS POSIX application is an operation intent, never a side effect of rendering.
NFS_POSIX_VERSION = 1
NFS_POSIX_KEYS = ("ownerUid", "ownerGid", "mode", "recursivePermission")


def nfs_posix_observe(export, managed_root=Path("/srv/ablestack-storage/volumes")):
    import stat
    config = export.get("config") or {}
    result = {"resourceuuid": export.get("uuid"), "status": "UNAVAILABLE", "observedat": time.time()}
    try:
        mount = Path(config["volumeMountPath"])
        backing = Path(config["backingPath"])
        root = Path(managed_root).resolve()
        # Neither a root filesystem path nor an arbitrary caller-provided path.
        if mount.parent.resolve() != root or mount.is_symlink() or not mount.is_dir():
            return result
        if backing == mount or backing.is_relative_to(mount):
            if backing.is_symlink() or not backing.resolve().is_relative_to(mount.resolve()):
                return result
        else:
            return result
        fs = subprocess.run(["findmnt", "-n", "-o", "UUID", "--mountpoint", str(mount)],
                            capture_output=True, text=True, timeout=5)
        if fs.returncode or not fs.stdout.strip():
            return result
        filesystem = fs.stdout.strip()
        if config.get("filesystemUuid") and filesystem != config["filesystemUuid"]:
            return result
        identity = {"path": str(backing.resolve()), "volume": mount.name, "filesystem": filesystem}
        if not backing.exists():
            result["status"] = "PATH_MISSING"
        else:
            info = backing.lstat()
            if not stat.S_ISDIR(info.st_mode):
                return result
            acl = subprocess.run(["getfacl", "-cpn", str(backing)], capture_output=True, timeout=5)
            if acl.returncode:
                return result
            result.update(status="OBSERVED", owneruid=info.st_uid, ownergid=info.st_gid,
                          mode=format(stat.S_IMODE(info.st_mode), "04o"))
            identity.update(uid=info.st_uid, gid=info.st_gid, mode=result["mode"],
                            device=info.st_dev, inode=info.st_ino, acl=hashlib.sha256(acl.stdout).hexdigest())
        result["fingerprint"] = public_hash(identity)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError):
        pass
    return result


def nfs_posix_observations(desired):
    return [nfs_posix_observe(row) for row in (desired or {}).get("exports", [])]


def nfs_posix_apply_config(export, payload, directory_created=False):
    """Return only the permitted chown/chmod intent; normal render/boot preserves roots."""
    config = export.get("config") or {}
    from shared_directory_policy import DirectoryPolicies
    if config.get("backingPath") and DirectoryPolicies().protected(config["backingPath"]):
        return {}
    intent = payload.get("posixIntent") or {}
    selected = intent.get("targetUuid") == export.get("uuid")
    fields = (intent.get("fields") or {}) if selected else {}
    initialization = directory_created
    receipt = config.get("lastInspection") or {}
    initialization = initialization or (
        selected and intent.get("create") is True and receipt.get("directoryCreated") is True
        and receipt.get("configurationOperationId")
        and receipt.get("configurationOperationId") == payload.get("configurationOperationId"))
    if config.get("posixPolicy") == "PRESERVE_EXISTING_INITIAL" and not fields:
        return {}
    if initialization:
        # A genuinely new managed directory keeps the established initial behavior.
        result = {k: config[k] for k in NFS_POSIX_KEYS if config.get(k) not in (None, "")}
        mapped = not config.get("readOnly", False) and (config.get("allSquash", False) or config.get("rootSquash", True))
        result.setdefault("ownerUid", config.get("anonUid", 65534) if mapped else 0)
        result.setdefault("ownerGid", config.get("anonGid", 65534) if mapped else 0)
        result.setdefault("mode", "0775" if mapped else "0755")
        result["recursivePermission"] = False
        if not fields:
            return result
    if not fields:
        return {}
    if any(k not in NFS_POSIX_KEYS for k in fields):
        raise Rejected("INVALID_NFS_POSIX_INTENT")
    if not initialization:
        observed = nfs_posix_observe(export)
        if observed["status"] != "OBSERVED":
            raise Rejected("POSIX_OBSERVATION_UNAVAILABLE")
        if not intent.get("expectedObservation") or observed.get("fingerprint") != intent["expectedObservation"]:
            raise Rejected("POSIX_OBSERVATION_CHANGED")
    # Recursive execution is never inherited from the stored export config.
    return {**(result if initialization else {}),
            **({k: config[k] for k in NFS_POSIX_KEYS if k in config} if fields.get("recursivePermission") is True else {}),
            **{k: v for k, v in fields.items() if v is not None},
            "recursivePermission": fields.get("recursivePermission") is True}


class RuntimeAdapter:
    """Existing storagectl render/apply engines with bounded private before-images."""
    def __init__(self, private):
        self.private = Path(private)
        self.snapshot_path = self.private / "before.json"
        self.payload_path = self.private / "request.json"
        self.child_path = self.private / "runner.json"

    @staticmethod
    def names_only(payload):
        return set((payload or {}).get("candidate",{}))=={"smb service names apply"}

    def names_engine(self):
        from smb_service_names import ServiceNames
        return ServiceNames(self.private,credentials=getattr(self,"smb_name_credentials",None))

    def preflight(self, payload):
        if "smb service names apply" in payload.get("candidate",{}) and not self.names_only(payload):
            raise Rejected("SMB_NAME_COMMAND_SCOPE_INVALID")
        if self.names_only(payload):
            if payload.get("vmUuid") and Path("/sys/class/dmi/id/product_uuid").read_text().strip().lower()!=token(payload["vmUuid"]):
                raise Rejected("VM_IDENTITY_MISMATCH")
            self.smb_name_credentials=(payload.get("secrets") or {}).get("smbAd")
            self.names_engine().prepare(payload)
            self.payload=payload
            atomic_json(self.payload_path,redact(payload))
            return
        if payload.get("restorePlanDigest"):
            restore_volumes = payload.get("restoreVolumes")
            if not isinstance(restore_volumes, dict) or restore_volumes.get("requireMatch") is not True:
                raise Rejected("RESTORE_VOLUME_CONTRACT")
            volume_observation = observe_restore_volumes(restore_volumes)
            if volume_observation["bootId"] != payload["restoreBootId"]:
                raise Rejected("RESTORE_PLAN_BOOT_CHANGED")
            verify_restore_path_proofs(payload, volume_observation)
            verify_restore_directory_bindings(payload, volume_observation, applied=False)
            admission = payload.get("restoreAdmission")
            required = {"nfs export apply": "NFS", "smb share apply": "SMB",
                        "iscsi target apply": "ISCSI", "nvmeof subsystem apply": "NVME_OF"}
            expected = {required[op] for op in payload["candidate"]}
            if not isinstance(admission, dict) or set(admission) != expected or payload.get("preflight"):
                raise Rejected("RESTORE_ADMISSION_CONTRACT")
            if "NFS" in expected:
                require_nfs_restore_binding(payload.get("nfsBinding"), "beforeListeners")
            from configuration_preflight import inspect
            for protocol, query in admission.items():
                if (not isinstance(query, dict) or query.get("instanceUuid") != payload["instanceUuid"]
                        or query.get("revision") != payload["baseRevision"] or query.get("protocol") != protocol
                        or query.get("drainrequired") is not True):
                    raise Rejected("RESTORE_ADMISSION_CONTRACT")
                observation = inspect(query)
                if observation.get("status") != "READY" or any(check.get("blocking") for check in observation.get("checks", [])):
                    raise RestoreAdmissionRejected(protocol, observation)
                impact = observation.get("impact", {})
                connections = impact.get("connections")
                if type(connections) is int and connections > 0:
                    raise RestoreAdmissionRejected(protocol, {"status": "BLOCKED",
                        "checks": [{"code": "DRAIN_REQUIRED", "blocking": True}]})
                if type(connections) is not int or connections != 0 or impact.get("drainrequired") is not True:
                    raise RestoreAdmissionRejected(protocol, {"status": "UNKNOWN"})
        if payload.get("requireNfsClientPolicy") and not payload.get("preflight"):
            raise Rejected("NFS_CLIENT_INVALID_INTENT")
        if payload.get("onlineSmbOptions") is True and payload.get("onlineSmbClientAccess") is True:
            raise Rejected("SMB_CLIENT_ACCESS_INVALID_INTENT")
        if (payload.get("onlineSmbOptions") is True or payload.get("onlineSmbClientAccess") is True) and not self.smb_options_only(payload):
            raise Rejected("INVALID_SMB_OPTIONS_INTENT")
        if payload.get("vmUuid"):
            observed = Path("/sys/class/dmi/id/product_uuid").read_text().strip().lower()
            if observed != token(payload["vmUuid"]):
                raise Rejected("VM_IDENTITY_MISMATCH")
        for operation, value in payload["candidate"].items():
            if operation == "smb share apply":
                from smb_client_access import validate_payload
                current = load(Path("/etc/ablestack-storage/desired-state/smb-share-apply.json"), {}) if value.get("listenerOnly") else {}
                validate_payload({**value, "shares":value.get("shares", current.get("shares", []))})
            if operation not in OPERATIONS or not isinstance(value, dict):
                raise Rejected("UNSUPPORTED_OPERATION")
            if value.get("instanceUuid") not in (None, payload["instanceUuid"]):
                raise Rejected("INSTANCE_IDENTITY_MISMATCH")
            if value.get("posixOnly") and not self.nfs_posix_only(payload):
                raise Rejected("INVALID_DEFERRED_POSIX_INTENT")
            if operation == "iscsi target apply":
                iscsi_acl_permission_plan(value)
            if operation.startswith("nvmeof"):
                for sub in value.get("subsystems", []):
                    for host in sub.get("hosts", []):
                        for key, attribute in (("dhChapKey", "dhchap_key"), ("dhChapCtrlKey", "dhchap_ctrl_key")):
                            if (host.get("secrets") or {}).get(key):
                                path = Path("/sys/kernel/config/nvmet/hosts") / host["principal"] / attribute
                                if path.exists() and not path.read_text().strip():
                                    raise Rejected("AUTH_BEFORE_IMAGE_UNAVAILABLE")
        if payload.get("preflight"):
            from configuration_preflight import inspect
            scope = payload["preflight"].get("iscsidrain")
            if scope:
                before = payload["before"]["iscsi target apply"]["targets"]
                matches = [t for t in before if t.get("uuid") == scope["uuid"] and t.get("targetName") == scope["target"]
                           and t.get("volumeUuid") == scope["volume"]
                           and str(t.get("lunOrNamespace") or "0") == str(scope.get("lun") or "0")]
                if len(matches) != 1 or (scope.get("initiator") and not any(
                        rule.get("principal") == scope["initiator"] for rule in matches[0].get("acls", []))):
                    raise Rejected("ISCSI_DRAIN_SCOPE_CHANGED")
            report = inspect(payload["preflight"])
            if report.get("impact", {}).get("method") == "NFS_CLIENT_RELOAD":
                payload["requireNfsClientPolicy"] = True
            if payload.get("requireNfsClientPolicy") and report["status"] == "READY":
                from nfs_client_policy_runtime import require_client_intent
                require_client_intent(payload, self.nfs_client_policy_engine())
            if (payload.get("requireNfsClientPolicy") or self.smb_options_only(payload) or payload["preflight"].get("pathtarget") or payload["preflight"].get("fileidentitytarget")) and report.get("fingerprint") != payload["preflight"].get("expectedFingerprint"):
                raise Rejected("NFS_CLIENT_PREFLIGHT_CHANGED" if payload.get("requireNfsClientPolicy") else "DIRECTORY_PATH_OBSERVATION_CHANGED" if payload["preflight"].get("pathtarget") else "SMB_OPTIONS_STALE_OBSERVATION")
            if report["status"] != "READY":
                blocked = next((c["code"] for c in report["checks"] if c["blocking"]), "RESOURCE_OBSERVATION_UNAVAILABLE")
                raise Rejected(blocked)
        if self.smb_options_only(payload):
            self.smb_options_engine(payload).snapshot(payload)
        if self.directory_only(payload):
            from shared_directory_policy import DirectoryPolicies
            DirectoryPolicies().prepare(payload["candidate"]["directory policy apply"])
        if self.nfs_posix_only(payload):
            self.posix_only_plan(payload["candidate"]["nfs export apply"])
        if not self.smb_options_only(payload):
            from shared_directory_policy import FileSharePathBindings, PolicyError
            engine = self.path_bindings()
            smb = payload["candidate"].get("smb share apply", {})
            prior = {row["uuid"] for row in payload.get("before", {}).get("smb share apply", {}).get("shares", [])}
            if smb.get("enabled", True) and not smb.get("listenerOnly"):
                for row in smb.get("shares", []):
                    if row.get("state") in ("Disabled", "Destroyed", "Error"):
                        continue
                    check = engine.smb_parent_traversal(row, defer_binding=row["uuid"] not in prior)
                    if check["code"] in ("SMB_PARENT_TRAVERSAL_DENIED", "SMB_RUNTIME_BINDING_TRAVERSAL_DENIED"):
                        raise Rejected(check["code"])
            for row in engine.rows(payload["candidate"]):
                preview = engine.inspect(row)
                if not preview["exists"] and not row["config"].get("createDirectory"):
                    raise PolicyError("DIRECTORY_CREATION_REQUIRED")
        self.payload = payload
        atomic_json(self.payload_path, redact(payload))


    def path_bindings(self, restoring=False):
        from shared_directory_policy import FileSharePathBindings
        return FileSharePathBindings(journal=self.private / "pathbindings.json", restoring=restoring)

    def finalize_paths(self):
        payload = load(self.payload_path, {})
        if (self.private / "pathbindings.json").exists():
            if load(self.private / "pathbindings.json").get("existingOnly"):
                snapshot = self.nfs_client_policy_snapshot()
                self.path_bindings().retain_existing(payload, {"nfs export apply": snapshot["value"]})
            else:
                self.path_bindings().finalize(payload.get("candidate", {}))

    @staticmethod
    def smb_options_only(payload):

        return ((payload or {}).get("onlineSmbOptions") is True or (payload or {}).get("onlineSmbClientAccess") is True) and set((payload or {}).get("candidate", {})) == {"smb share apply"}

    def smb_options_engine(self, payload=None):
        from shared_directory_policy import SmbCreationPolicies
        if (payload if payload is not None else load(self.payload_path, {})).get("onlineSmbClientAccess") is True:
            from smb_client_access import SmbClientAccessPolicies
            engine = SmbClientAccessPolicies()
        else:
            engine = SmbCreationPolicies()
        engine.progress = lambda value: atomic_json(self.private / "smb-options-progress.json", value)
        return engine

    def smb_options_snapshot(self):
        return load(self.snapshot_path)["smbOptions"]

    @staticmethod
    def nfs_client_policy_only(payload):
        from nfs_client_policy_runtime import policy_only
        # Runtime-upgrade/boot metadata snapshots keep the complete existing snapshot contract.
        return (type(payload.get("baseRevision")) is int and type(payload.get("targetRevision")) is int
                and policy_only(payload))

    def nfs_client_policy_engine(self):
        from nfs_client_policy_runtime import ClientPolicies
        return ClientPolicies(self.private)

    def nfs_client_policy_snapshot(self):
        return load(self.snapshot_path)["nfsClientPolicy"]

    @staticmethod
    def nfs_posix_only(payload):
        commands = (payload or {}).get("candidate", {})
        return set(commands) == {"nfs export apply"} and commands["nfs export apply"].get("posixOnly") is True

    @staticmethod
    def posix_only_row(value):
        rows, intent = value.get("exports", []), value.get("posixIntent") or {}
        if len(rows) != 1 or intent.get("version") != 1 or intent.get("create") is not True:
            raise Rejected("INVALID_DEFERRED_POSIX_INTENT")
        row = rows[0]
        if intent.get("targetUuid") != row.get("uuid") or (intent.get("fields") or {}).get("recursivePermission") is True:
            raise Rejected("INVALID_DEFERRED_POSIX_INTENT")
        from shared_directory_policy import FileSharePathBindings
        if not FileSharePathBindings.bound(row) and nfs_posix_observe(row)["status"] != "OBSERVED":
            receipt = (row.get("config") or {}).get("lastInspection") or {}
            if (receipt.get("directoryManagedByApply") is not True or not row["config"].get("createDirectory")
                    or not value.get("configurationOperationId")
                    or receipt.get("configurationOperationId") != value["configurationOperationId"]):
                raise Rejected("POSIX_OBSERVATION_UNAVAILABLE")
        return row

    def posix_only_plan(self, value):
        row = self.posix_only_row(value)
        path = Path(row["config"]["backingPath"])
        from shared_directory_policy import FileSharePathBindings
        if FileSharePathBindings.bound(row):
            preview = self.path_bindings().inspect(row)
            if not preview["exists"]: return
            receipt = self.path_bindings().journal_value()
            created = any(v["relative"] == row["config"]["relativeSharePath"] and v["volume"] == row["config"]["volumeMountPath"] for v in receipt.get("created", []))
            allowed = nfs_posix_apply_config(row, value, created) if created else {}
        else:
            if not path.exists():
                return
            legacy = self.path_bindings().legacy_smb_row(row)
            created = legacy and any(v["relative"] == legacy["config"]["relativeSharePath"]
                and v["volume"] == legacy["config"]["volumeMountPath"] and v["inode"] == path.stat().st_ino
                for v in self.path_bindings().journal_value().get("created", []))
            allowed = nfs_posix_apply_config(row, value, bool(created))
        info = path.stat()
        expected = {"path": str(path), "device": info.st_dev, "inode": info.st_ino,
                    "uid": int(allowed.get("ownerUid", info.st_uid)),
                    "gid": int(allowed.get("ownerGid", info.st_gid)),
                    "mode": int(str(allowed["mode"]), 8) if "mode" in allowed else info.st_mode & 0o7777}
        atomic_json(self.private / "posix-expected.json", expected)

    def posix_only_fd(self, value):
        row = self.posix_only_row(value)
        expected = load(self.private / "posix-expected.json")
        path = row["config"]["backingPath"]
        if not expected or expected["path"] != path:
            raise Rejected("DIRECTORY_IDENTITY_CHANGED")
        from shared_directory_policy import FileSharePathBindings
        if FileSharePathBindings.bound(row):
            binding = self.path_bindings().ensure(row, "NFS")
            path = binding["anchor"]
        else:
            legacy = self.path_bindings().legacy_smb_row(row)
            if legacy and (row["config"].get("lastInspection") or {}).get("directoryManagedByApply") is True:
                self.path_bindings().inspect(legacy)
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        info = os.fstat(fd)
        if (info.st_dev, info.st_ino) != (expected["device"], expected["inode"]):
            os.close(fd)
            raise Rejected("DIRECTORY_IDENTITY_CHANGED")
        return fd, expected

    def apply_posix_only(self, value):
        row = self.posix_only_row(value)
        from shared_directory_policy import FileSharePathBindings
        if FileSharePathBindings.bound(row):
            binding = self.path_bindings().ensure(row, "NFS")
            self.posix_only_plan(value)
            allowed = nfs_posix_apply_config(row, value, binding["created"]) if binding["created"] else {}
        else:
            path = Path(row["config"]["backingPath"])
            created = False
            if not path.exists():
                created = self.path_bindings().create_legacy_nfs(row)["created"]
            self.posix_only_plan(value)
            allowed = nfs_posix_apply_config(row, value, created)
        fd, expected = self.posix_only_fd(value)
        try:
            if "ownerUid" in allowed or "ownerGid" in allowed:
                os.fchown(fd, int(allowed.get("ownerUid", -1)), int(allowed.get("ownerGid", -1)))
            if "mode" in allowed:
                os.fchmod(fd, int(str(allowed["mode"]), 8))
            os.fsync(fd)
        finally:
            os.close(fd)

    def verify_posix_only(self, value):
        fd, expected = self.posix_only_fd(value)
        try:
            info = os.fstat(fd)
            if (info.st_uid, info.st_gid, info.st_mode & 0o7777) != (expected["uid"], expected["gid"], expected["mode"]):
                raise Rejected("NFS_POSIX_VERIFICATION_FAILED")
        finally:
            os.close(fd)

    def restore_posix_only(self, payload, snapshot):
        value = payload["candidate"]["nfs export apply"]
        fd, expected = self.posix_only_fd(value)
        try:
            before = snapshot["metadata"].get(expected["path"])
            if before is None:
                raise Rejected("BEFORE_IMAGE_UNAVAILABLE")
            os.fchown(fd, before["uid"], before["gid"])
            os.fchmod(fd, before["mode"])
            checked(["setfacl", "--restore=-"], input=before["acl"].encode())
        finally:
            os.close(fd)

    @staticmethod
    def listener_only(payload):
        value = payload.get("candidate", {}).get("smb share apply", {})
        return value.get("listenerOnly") is True

    def finalize_smb_listeners(self, payload):
        saved = load(self.payload_path, {})
        if self.listener_only(saved):
            SmbListenerProfiles().commit(payload["operationid"])

    def file_paths(self, payload):
        if self.nfs_posix_only(payload):
            return set()
        paths = {Path("/etc/ablestack-storage/network-endpoints.json")}
        if payload.get("restoreDirectoryBindings"):
            from shared_directory_policy import REGISTRY
            paths.add(REGISTRY)
        for operation in payload["candidate"]:
            if operation.startswith("nfs"):
                paths.update(Path("/etc/ganesha/ablestack-storage").glob("*.conf"))
                paths.update(Path("/etc/exports.d").glob("*ablestack*"))
                paths.update(Path("/etc/ablestack-storage").glob("nfs*.json"))
                paths.add(Path("/etc/ablestack-storage/nfs-local-probes.json"))
                paths.add(Path("/etc/ablestack-storage/desired-state/nfs-export-apply.json"))
                paths.add(Path("/etc/fstab"))
            if operation.startswith("smb"):
                paths.add(Path("/etc/ablestack-storage/desired-state/directory-policy.json"))
                paths.update(Path("/etc/ablestack-storage").glob("smb*.json"))
                paths.update(Path("/etc/ablestack-storage/smb-listeners").glob("*.conf"))
                paths.add(Path("/etc/samba/smb.conf"))
                paths.add(Path("/etc/ablestack-storage/desired-state/smb-share-apply.json"))
            if operation.startswith("iscsi"):
                paths.add(Path("/etc/ablestack-storage/iscsi-targets.json"))
                paths.add(Path("/etc/ablestack-storage/secrets/iscsi-acl-secrets.json"))
                paths.add(Path("/etc/rtslib-fb-target/saveconfig.json"))
            if operation.startswith("nvmeof"):
                paths.add(Path("/etc/ablestack-storage/nvmeof-subsystems.json"))
        return paths

    def directories(self, payload):
        if self.nfs_posix_only(payload):
            row = self.posix_only_row(payload["candidate"]["nfs export apply"])
            return {row["config"]["backingPath"]}, set(), set()
        paths = set()
        users, groups = set(), set()
        for commands in (payload.get("before", {}), payload["candidate"]):
            for value in commands.values():
                for row in value.get("exports", []) + value.get("shares", []):
                    for key in ("path", "mountPath", "backingPath"):
                        value_path = row.get(key) or (row.get("config") or {}).get(key)
                        if value_path and str(value_path).startswith(("/export/", "/srv/ablestack-storage/volumes/")):
                            paths.add(str(Path(value_path).resolve()))
                    for acl in row.get("acls", []):
                        if acl.get("principalType") == "LOCAL_USER":
                            users.add(acl["principal"])
                        if acl.get("principalType") == "LOCAL_GROUP":
                            groups.add(acl["principal"])
        return paths, users, groups

    @staticmethod
    def directory_only(payload):
        return set((payload or {}).get("candidate",{})) == {"directory policy apply"}

    def snapshot(self, payload):
        if self.names_only(payload):
            atomic_json(self.snapshot_path,{"smbServiceNames":True})
            return
        if self.nfs_client_policy_only(payload):
            snapshot = self.nfs_client_policy_engine().snapshot(payload)
            self.path_bindings().retain_existing(payload, {"nfs export apply": snapshot["value"]})
            atomic_json(self.snapshot_path, {"nfsClientPolicy": snapshot})
            return
        if self.smb_options_only(payload):
            atomic_json(self.snapshot_path, {"smbOptions": self.smb_options_engine(payload).snapshot(payload)})
            return
        if self.directory_only(payload):
            from shared_directory_policy import DirectoryPolicies
            before=DirectoryPolicies().snapshot(payload["candidate"]["directory policy apply"])
            atomic_json(self.snapshot_path,{"directory":before,"metadata":{},"files":{}})
            return
        import base64
        import grp
        import pwd
        paths, users, groups = (set(), set(), set()) if self.listener_only(payload) else self.directories(payload)
        snapshot = {"files": {}, "metadata": {}, "users": {}, "groups": {}, "network": []}
        if "smb share apply" in payload["candidate"]:
            from smb_file_identity import FixedIdentities, REGISTRY
            if REGISTRY.exists() or any((r.get("config") or {}).get("fileIdentity") for r in payload["candidate"]["smb share apply"].get("shares", [])):
                snapshot["fixedIdentities"] = FixedIdentities().read()

        for path in self.file_paths(payload):
            if path.is_file() and not path.is_symlink():
                stat = path.stat()
                if stat.st_size > 4 * 1024 * 1024:
                    raise Rejected("BEFORE_IMAGE_LIMIT")
                snapshot["files"][str(path)] = {"content": base64.b64encode(path.read_bytes()).decode(),
                    "mode": stat.st_mode & 0o777, "uid": stat.st_uid, "gid": stat.st_gid}
        from shared_directory_policy import FileSharePathBindings
        nested = {}
        for commands in (payload.get("before", {}), payload["candidate"]):
            for row in FileSharePathBindings.rows(commands):
                observed = self.path_bindings().inspect(row)
                if observed["exists"]:
                    nested[observed["physicalpath"]] = {"volumeuuid": observed["volumeuuid"],
                        "canonicalpath": observed["relativepath"], "filesystemuuid": observed["filesystemuuid"],
                        "inode": observed["inode"]}
        if payload.get("restoreDirectoryBindings"):
            from shared_directory_policy import MANAGED
            for binding in payload["restoreDirectoryBindings"]:
                proof = binding["proof"]
                relative = proof["relativePath"] or "."
                path = str(MANAGED / proof["volumeUuid"] / relative)
                if path not in paths:
                    raise Rejected("RESTORE_DIRECTORY_POLICY_CHANGED")
                nested[path] = {"volumeuuid": proof["volumeUuid"], "canonicalpath": relative,
                                "filesystemuuid": proof["filesystemUuid"], "inode": proof["inode"]}
        snapshot["directoryIdentities"] = nested
        for path in paths:
            item = Path(path)
            if item.is_dir():
                stat = item.stat()
                snapshot["metadata"][path] = {"uid": stat.st_uid, "gid": stat.st_gid,
                    "mode": stat.st_mode & 0o7777,
                    "acl": checked(["getfacl", "-pn", path]).decode()}
            else:
                snapshot["metadata"][path] = None
        if "smb share apply" in payload.get("candidate",{}):
            from shared_directory_policy import DirectoryPolicies
            engine=DirectoryPolicies()
            for path in paths:
                policy=engine.policy_for(path)
                if policy:
                    snapshot["directoryIdentities"][path]={k:policy[k] for k in ("volumeuuid","canonicalpath","filesystemuuid","inode")}
        for user in users:
            try:
                entry = pwd.getpwnam(user)
                dump = subprocess.run(["pdbedit", "-Lw", "-u", user], capture_output=True, timeout=20)
                snapshot["users"][user] = {"uid": entry.pw_uid,
                    "groups": [g.gr_name for g in grp.getgrall() if user in g.gr_mem],
                    "samba": dump.stdout.decode() if dump.returncode == 0 else None}
            except KeyError:
                snapshot["users"][user] = None
        for group in groups | users:
            try:
                entry = grp.getgrnam(group)
                snapshot["groups"][group] = {"gid": entry.gr_gid, "members": entry.gr_mem}
            except KeyError:
                snapshot["groups"][group] = None
        if self.listener_only(payload):
            listener = SmbListenerProfiles()
            snapshot["smbListeners"] = listener.show()
            legacy = listener.implicit_legacy(payload.get("before", {}).get("smb share apply", {}))
            admission = payload.get("preflight", {})
            if admission.get("smblistenerchange") and admission.get("expectedFingerprint"):
                from configuration_preflight import fingerprint
                observed = dict(admission)
                if legacy:
                    observed["smblegacyfingerprint"] = public_hash(legacy)
                    observed["drainrequired"] = True
                if fingerprint(observed) != admission["expectedFingerprint"]:
                    raise Rejected("PREFLIGHT_IMPACT_CHANGED")
            if legacy:
                legacy["operationid"] = token(payload["operationid"])
                legacy["stopAllowed"] = True
                snapshot["smbLegacy"] = legacy
        snapshot["network"] = json.loads(checked(["ip", "-j", "-4", "addr", "show"]))
        snapshot["mounts"] = json.loads(checked(["findmnt", "-J", "-o", "TARGET,SOURCE,FSTYPE,OPTIONS"]))
        # The kernel snapshot contains attributes/links, never ordinary file copies into configfs.
        snapshot["kernel"] = self.kernel_snapshot(payload)
        ports = Path("/sys/kernel/config/nvmet/ports")
        snapshot["nvmePortIds"] = [v.name for v in ports.iterdir()] if ports.is_dir() else []
        snapshot["lio"] = self.lio_snapshot(payload)
        if len(json.dumps(snapshot).encode()) > 8 * 1024 * 1024:
            raise Rejected("BEFORE_IMAGE_LIMIT")
        atomic_json(self.snapshot_path, snapshot)
        file_commands = any(k in payload["candidate"] for k in ("nfs export apply", "smb share apply"))
        if file_commands and (FileSharePathBindings.rows(payload["candidate"])
                              or FileSharePathBindings.rows(payload.get("before", {}))
                              or FileSharePathBindings.legacy_creation_rows(payload["candidate"])):
            self.path_bindings().begin(payload)

    def lio_snapshot(self, payload):
        if "iscsi target apply" not in payload["candidate"]:
            return None
        from rtslib_fb import RTSRoot
        dump = RTSRoot().dump()
        names = {t.get("targetName") for commands in (payload.get("before", {}), payload["candidate"])
                 for t in commands.get("iscsi target apply", {}).get("targets", [])}
        owned = [t for t in dump.get("targets", []) if t.get("wwn") in names]
        stores = {f"ablestack-{t['uuid']}" for commands in (payload.get("before", {}), payload["candidate"])
                  for t in commands.get("iscsi target apply", {}).get("targets", [])}
        return {"targets": owned, "storage_objects": [v for v in dump.get("storage_objects", []) if v.get("name") in stores]}

    def kernel_snapshot(self, payload):
        trees = {}
        commands = list(payload.get("before", {}).items()) + list(payload["candidate"].items())
        roots = set()
        for operation, value in commands:
            if operation.startswith("nvmeof"):
                for sub in value.get("subsystems", []):
                    name = sub.get("targetName", "")
                    if "/" in name or not name.startswith("nqn."):
                        raise Rejected("INVALID_TARGET_IDENTITY")
                    roots.add(Path("/sys/kernel/config/nvmet/subsystems") / name)
                    for host in sub.get("hosts", []):
                        name = host.get("principal", "")
                        if "/" in name or not name.startswith("nqn."):
                            raise Rejected("INVALID_HOST_IDENTITY")
                        roots.add(Path("/sys/kernel/config/nvmet/hosts") / name)
        owned_names = {root.name for root in roots if root.parent.name == "subsystems"}
        endpoint_keys = set()
        for operation, value in commands:
            if operation.startswith("nvmeof"):
                for listener in value.get("listeners") or [{"listenIp": value.get("listenIp") or "0.0.0.0", "port": value.get("port") or 4420}]:
                    endpoint_keys.add((str(listener.get("listenIp") or "0.0.0.0"), str(listener.get("port") or 4420)))
        port_root = Path("/sys/kernel/config/nvmet/ports")
        if port_root.is_dir():
            for port in port_root.iterdir():
                key = ((port / "addr_traddr").read_text().strip(), (port / "addr_trsvcid").read_text().strip())
                names = {link.name for link in (port / "subsystems").iterdir()} if (port / "subsystems").is_dir() else set()
                if key in endpoint_keys or names & owned_names:
                    roots.add(port)
        for root in roots:
            if not root.exists():
                trees[str(root)] = None
                continue
            tree = {"directories": [""], "attributes": {}, "links": {}}
            for directory, dirs, files in os.walk(root, followlinks=False):
                for name in list(dirs):
                    path = Path(directory) / name
                    relative = str(path.relative_to(root))
                    if path.is_symlink():
                        tree["links"][relative] = os.readlink(path); dirs.remove(name)
                    else:
                        tree["directories"].append(relative)
                for name in files:
                    if name.startswith(("attr_", "addr_")) or name in ("device_path", "device_uuid", "device_nguid", "device_eui64", "ana_grpid", "buffered_io", "enable", "dhchap_key", "dhchap_ctrl_key"):
                        path = Path(directory) / name
                        tree["attributes"][str(path.relative_to(root))] = path.read_text().strip()
            trees[str(root)] = tree
        return trees

    def run(self, operation, value):
        # Secrets live in an anonymous RAM descriptor, never a durable payload file.
        descriptor = os.memfd_create("storage-configuration", 0)
        os.write(descriptor, json.dumps(value).encode())
        os.lseek(descriptor, 0, os.SEEK_SET)
        with contextlib.suppress(FileNotFoundError):
            (self.private / "runner-result.json").unlink()
        process = subprocess.Popen([sys.executable, __file__, "--run", str(self.private), operation, str(descriptor)],
                                   pass_fds=(descriptor,), start_new_session=True,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        os.close(descriptor)
        atomic_json(self.child_path, {"pid": process.pid, "boot": Path("/proc/sys/kernel/random/boot_id").read_text().strip(),
                                    "start": Path("/proc/%s/stat" % process.pid).read_text().split()[21]})
        # Soft deadline is observation metadata, never permission to kill/replay a writer.
        while process.poll() is None:
            time.sleep(.25)
        result = load(self.private / "runner-result.json")
        if not result or result.get("observationUnknown"):
            raise Rejected("RESULT_OBSERVATION_UNAVAILABLE")
        if result["returncode"] != 0:
            # Rollback uses the same runner path. Keep the first structured,
            # already-redacted failure immutable before compensation can replace it.
            original = self.private / "original-runner-result.json"
            if not original.exists(): atomic_json(original, result)
            raise Rejected("PROTOCOL_APPLY_FAILED")
        return result

    def is_running(self):
        child = load(self.child_path)
        def alive(record):
            if not record:
                return False
            path = Path("/proc/%s/stat" % record["pid"])
            try:
                return (record["boot"] == Path("/proc/sys/kernel/random/boot_id").read_text().strip()
                        and path.read_text().split()[21] == record["start"])
            except (OSError, IndexError):
                return False
        progress = load(self.private / "runner-progress.json", {})
        return alive(child) or alive(progress.get("child"))

    def observe_completed(self):
        saved = load(self.payload_path, {})
        if self.names_only(saved):
            try:
                self.verify(saved["candidate"])
                return "VERIFIED"
            except Exception:
                return "FAILED"
        if saved.get("restorePlanDigest"):
            try:
                self.verify(saved["candidate"])
                return "VERIFIED"
            except Rejected as error:
                # A reboot loses the original runtime observation. Keep the operation reserved.
                return "UNKNOWN" if error.code == "RESTORE_RECEIPT_BOOT_CHANGED" else "FAILED"
        if self.nfs_client_policy_only(saved):
            try:
                self.verify(saved["candidate"])
                return "VERIFIED"
            except Exception:
                return "UNKNOWN"
        if self.smb_options_only(saved):
            if load(self.private / "candidate-completed.json") != {"requestHash": public_hash(saved["candidate"])}:
                return "FAILED"
            try:
                self.verify(saved["candidate"])
                return "VERIFIED"
            except Exception:
                return "FAILED"
        payload = load(self.payload_path)
        result = load(self.private / "runner-result.json")
        if self.directory_only(payload):
            if load(self.private/"candidate-completed.json") != {"requestHash":public_hash(payload["candidate"])}:
                return "FAILED"
            try:
                self.verify(payload["candidate"])
                return "VERIFIED"
            except Exception:
                return "FAILED"
        if not self.nfs_posix_only(payload) and (not result or result.get("observationUnknown")):
            return "UNKNOWN"
        if self.nfs_posix_only(payload):
            try:
                self.verify(payload["candidate"])
                return "VERIFIED"
            except Rejected:
                return "FAILED"
        # A durable completion marker is published only after every candidate engine ran.
        if load(self.private / "candidate-completed.json") == {"requestHash": public_hash(payload["candidate"])}:
            try:
                self.verify(payload["candidate"])
                return "VERIFIED"
            except Rejected:
                return "FAILED"
        if result["returncode"] != 0:
            return "FAILED"
        operations = list(payload["candidate"])
        if operations and result.get("operation") == operations[-1]:
            try:
                self.verify(payload["candidate"])
                return "VERIFIED"
            except Rejected:
                return "FAILED"
        # The last child finished, but the interrupted parent did not start the remaining steps.
        return "FAILED" if result.get("operation") in operations else "UNKNOWN"

    @staticmethod
    def restore_boot():
        return Path("/proc/sys/kernel/random/boot_id").read_text().strip()

    def record_restore_receipt(self, phase, plan, operation, value, result):
        output = result.get("result")
        if (result.get("returncode") != 0 or result.get("operation") != operation
                or result.get("observationUnknown") or not isinstance(output, dict)
                or not output or any(output.get(key) is False for key in ("success", "runtimeReady", "listening"))):
            raise Rejected("RESTORE_PROTOCOL_RECEIPT_FAILED")
        path = self.private / (phase + "-receipts.json")
        receipts = load(path, {})
        receipts[operation] = {"plan": plan, "bootId": self.restore_boot(),
                               "requestHash": public_hash(value), "resultHash": public_hash(output)}
        atomic_json(path, receipts)

    def verify_restore_receipts(self, commands, phase="restore-candidate"):
        plan = load(self.payload_path, {}).get("restorePlanDigest")
        receipts = load(self.private / (phase + "-receipts.json"), {})
        boot = self.restore_boot()
        if not plan or not commands or set(receipts) != set(commands):
            raise Rejected("RESTORE_RECEIPTS_INCOMPLETE")
        for operation, value in commands.items():
            receipt = receipts[operation]
            if receipt.get("bootId") != boot:
                raise Rejected("RESTORE_RECEIPT_BOOT_CHANGED")
            if (receipt.get("plan") != plan or receipt.get("requestHash") != public_hash(value)
                    or not isinstance(receipt.get("resultHash"), str) or len(receipt["resultHash"]) != 64):
                raise Rejected("RESTORE_RECEIPT_MISMATCH")
        verification = {"bootId": boot, "planDigest": plan, "receipts": receipts}
        saved = load(self.payload_path, {})
        directory_bindings = saved.get("restoreDirectoryBindings")
        if phase == "restore-candidate" and (saved.get("restorePathProofs") or directory_bindings):
            observation = observe_restore_volumes(saved["restoreVolumes"])
            verify_restore_path_proofs(saved, observation)
            if directory_bindings:
                verification["directoryPolicies"] = verify_restore_directory_bindings(saved, observation, applied=True)
        elif phase == "restore-before" and directory_bindings:
            verify_restore_directory_bindings(saved, observe_restore_volumes(saved["restoreVolumes"]), applied=False)
        if "nfs export apply" in commands:
            expected = load(self.payload_path, {}).get("nfsBinding")
            stage = "listeners" if phase == "restore-candidate" else "beforeListeners"
            verification["nfsBinding"] = require_nfs_restore_binding(expected, stage)
        return verification

    def record_nfs_restore_receipt(self, commands, restored=False):
        payload = load(self.payload_path, {})
        plan = payload.get("restorePlanDigest")
        if not plan:
            return
        expected = payload["before" if restored else "candidate"]
        if set(commands) != {"nfs export apply"} or public_hash(commands) != public_hash(expected):
            raise Rejected("RESTORE_RECEIPT_MISMATCH")
        snapshot = self.nfs_client_policy_snapshot()
        # Called only after the process-bound engine verifies the applied/restored state.
        # Derive the result from that verified snapshot, never from a completion marker.
        result = {"success": True, "applyMethod": "RELOAD",
                  "directoryHash": public_hash(snapshot["directories"]),
                  "endpoints": [{"port": row["port"], "process": row["process"],
                     "configHash": row["before"]["hash"] if restored else
                         hashlib.sha256(row["after"].encode()).hexdigest()}
                    for row in snapshot["rows"]]}
        phase = "restore-before" if restored else "restore-candidate"
        self.record_restore_receipt(phase, plan, "nfs export apply",
                                    commands["nfs export apply"],
                                    {"returncode": 0, "operation": "nfs export apply", "result": result})
        return self.verify_restore_receipts(commands, phase)

    def apply(self, commands, restoring=False):
        if self.names_only({"candidate":commands}):
            receipt=self.names_engine().apply(commands["smb service names apply"])
            atomic_json(self.private/"smb-ad-names-receipt.json",receipt)
            atomic_json(self.private/"candidate-completed.json",{"requestHash":public_hash(commands)})
            return
        if self.nfs_client_policy_only(load(self.payload_path, {})):
            try:
                self.nfs_client_policy_engine().apply(self.nfs_client_policy_snapshot())
            except Exception as error:
                original = self.private / "original-runner-result.json"
                if not original.exists():
                    atomic_json(original, {"returncode": 1, "operation": "nfs export apply",
                        "result": getattr(error, "detail", {"code": "NFS_CLIENT_POLICY_FAILED"})})
                raise
            atomic_json(self.private / "candidate-completed.json", {"requestHash": public_hash(commands)})
            return
        if self.smb_options_only(load(self.payload_path, {})):
            self.smb_options_engine().apply(self.smb_options_snapshot(), commands["smb share apply"])
            atomic_json(self.private / "candidate-completed.json", {"requestHash": public_hash(commands)})
            return
        if self.directory_only({"candidate":commands}):
            from shared_directory_policy import DirectoryPolicies
            before=load(self.snapshot_path)["directory"]
            DirectoryPolicies().apply(commands["directory policy apply"],before,
                lambda count:atomic_json(self.private/"directory-progress.json",{"count":count}))
            atomic_json(self.private/"candidate-completed.json",{"requestHash":public_hash(commands)})
            return
        if self.nfs_posix_only({"candidate": commands}):
            self.apply_posix_only(commands["nfs export apply"])
            atomic_json(self.private / "candidate-completed.json", {"requestHash": public_hash(commands)})
            return
        payload = load(self.payload_path)
        restore_plan = payload.get("restorePlanDigest")
        phase = "restore-before" if restoring else "restore-candidate"
        if restore_plan:
            atomic_json(self.private / (phase + "-receipts.json"), {})
            if not restoring and payload.get("restoreDirectoryBindings"):
                adopt_restore_directories(payload)
        for operation, value in commands.items():
            if operation == "smb share apply" and value.get("listenerOnly"):
                value = dict(value)
                saved = load(self.payload_path)
                value["configurationOperationId"] = saved["operationid"]
                value["listenerBefore"] = saved.get("before", {}).get(operation, {})
                value["listenerOriginalNetwork"] = load(self.snapshot_path, {}).get("network", [])
                captured = load(self.snapshot_path, {}).get("smbLegacy")
                if captured:
                    value["listenerImplicitBefore"] = captured
            execution = value
            if restoring and restore_plan and operation == "iscsi target apply":
                # Snapshot-derived LIO execution hints must not mutate the approved before command.
                execution = json.loads(json.dumps(value))
                self.restore_lio_credentials(load(self.snapshot_path), {"before": {operation: execution}})
            if (not restoring and not restore_plan and operation == "iscsi target apply"
                    and commands == payload["candidate"]):
                remove_drained_csi_target(payload, value)
            result = self.run(operation, execution)
            if restore_plan:
                self.record_restore_receipt(phase, restore_plan, operation, value, result)
        if not restoring and (public_hash(commands) == public_hash(payload["candidate"]) if restore_plan
                              else commands == payload["candidate"]):
            atomic_json(self.private / "candidate-completed.json", {"requestHash": public_hash(commands)})

    def verify(self, commands, restoring=False):
        if self.names_only({"candidate":commands}):
            atomic_json(self.private/"smb-ad-names-receipt.json",self.names_engine().verify(commands["smb service names apply"]))
            return
        if self.nfs_client_policy_only(load(self.payload_path, {})):
            snapshot = self.nfs_client_policy_snapshot()
            self.nfs_client_policy_engine().verify(snapshot)
            self.path_bindings().retain_existing(load(self.payload_path), {"nfs export apply": snapshot["value"]})
            self.record_nfs_restore_receipt(commands)
            return
        if self.smb_options_only(load(self.payload_path, {})):
            self.smb_options_engine().verify(self.smb_options_snapshot())
            from smb_file_identity import FixedIdentities
            FixedIdentities().verify(commands["smb share apply"])
            from smb_client_access import verify_payload
            verify_payload(commands["smb share apply"])
            return
        if self.directory_only({"candidate":commands}):
            from shared_directory_policy import DirectoryPolicies
            DirectoryPolicies().verify(commands["directory policy apply"],load(self.snapshot_path)["directory"])
            return
        if self.nfs_posix_only({"candidate": commands}):
            self.path_bindings().verify(commands)
            self.verify_posix_only(commands["nfs export apply"])
            return
        if not commands:
            return
        self.path_bindings(restoring=(self.private / "path-restore.json").exists()).verify(commands)
        smb = commands.get("smb share apply", {})
        if smb.get("listenerOnly"):
            SmbListenerProfiles().verify(smb)
            from smb_file_identity import FixedIdentities
            FixedIdentities().verify(smb)
            return
        if load(self.payload_path, {}).get("restorePlanDigest"):
            self.verify_restore_receipts(commands, "restore-before" if restoring else "restore-candidate")
        else:
            result = load(self.private / "runner-result.json")
            if not result or result["returncode"] != 0:
                raise Rejected("RUNTIME_VERIFICATION_FAILED")
            output = result.get("result", {})
            if output.get("success") is False or output.get("runtimeReady") is False or output.get("listening") is False:
                raise Rejected("RUNTIME_VERIFICATION_FAILED")
        if "smb share apply" in commands:
            from smb_file_identity import FixedIdentities
            FixedIdentities().verify(commands["smb share apply"])
            from smb_client_access import verify_payload
            verify_payload(commands["smb share apply"])
        for operation, value in commands.items():
            if not value.get("enabled", True):
                continue
            if operation == "nfs export apply" and NfsIdentityMapping.MODE in value:
                NfsIdentityMapping().verify(value)
            if operation.startswith("smb") and SmbListenerProfiles().manifest.exists():
                SmbListenerProfiles().verify(value)
                if any("inheritOwner" in (row.get("config") or {}) for row in value.get("shares",[])):
                    from shared_directory_policy import verify_smb_inheritance
                    verify_smb_inheritance(value)
                continue
            if operation.startswith("smb") and value.get("shares"):
                checked(["smbcontrol", "smbd", "ping"])
                rows = checked(["ss", "-H", "-lnt"]).decode().splitlines()
                listeners = value.get("listeners") or [{"port": value.get("port") or 445}]
                for item in listeners:
                    if not any(len(row.split()) > 3 and row.split()[3].endswith(":" + str(item.get("port") or 445)) for row in rows):
                        raise Rejected("SMB_LISTENER_NOT_READY")
            if operation.startswith("smb") and any("inheritOwner" in (row.get("config") or {}) for row in value.get("shares",[])):
                from shared_directory_policy import verify_smb_inheritance
                verify_smb_inheritance(value)
            if operation.startswith("iscsi"):
                from rtslib_fb import RTSRoot
                actual = {target.wwn: target for target in RTSRoot().targets}
                scope = (load(self.payload_path, {}).get("preflight") or {}).get("iscsidrain")
                if scope:
                    # LIO ACLs belong to the IQN, even for targets sharing several LUNs.
                    iqn = scope["target"]
                    inactive = ("Disabled", "Destroyed", "Error")
                    group = [row for row in value.get("targets", []) if row.get("targetName") == iqn
                             and row.get("state") not in inactive]
                    if not group and iqn in actual:
                        raise Rejected("ISCSI_TARGET_STILL_PRESENT")
                    if group and iqn in actual:
                        expected = {rule["principal"] for row in group for rule in row.get("acls", [])
                                    if rule.get("state") not in inactive}
                        groups = list(actual[iqn].tpgs)
                        if len(groups) != 1 or expected != {acl.node_wwn for acl in groups[0].node_acls}:
                            raise Rejected("ISCSI_ACL_SET_MISMATCH")
                        if {int(row.get("lunOrNamespace") or 0) for row in group} != {lun.lun for lun in groups[0].luns}:
                            raise Rejected("ISCSI_LUN_SET_MISMATCH")
                for target in value.get("targets", []):
                    iqn = target.get("targetName")
                    if not iqn or target.get("state") in ("Disabled", "Destroyed", "Error"):
                        continue
                    if iqn not in actual:
                        raise Rejected("ISCSI_TARGET_NOT_READY")
                    tpgs = list(actual[iqn].tpgs)
                    if not tpgs or int(target.get("lunOrNamespace") or "0") not in {lun.lun for lun in tpgs[0].luns}:
                        raise Rejected("ISCSI_LUN_NOT_READY")
                    expected = {acl["principal"] for acl in target.get("acls", []) if acl.get("state") not in ("Disabled", "Destroyed", "Error")}
                    if not expected.issubset({acl.node_wwn for acl in tpgs[0].node_acls}):
                        raise Rejected("ISCSI_ACL_NOT_READY")
                iscsi_mapped_lun_permissions(value)
                store = IscsiBackstoreIdentityStore()
                devices = json.loads(checked(["lsblk", "-b", "-J", "-o", "NAME,PATH,TYPE,SIZE,SERIAL,FSTYPE,UUID,MOUNTPOINT"]))["blockdevices"]
                objects = {o.name: o for o in RTSRoot().storage_objects}
                for target in value.get("targets", []):
                    if target.get("targetName") and target.get("state") not in ("Disabled", "Destroyed", "Error"):
                        native = objects.get("ablestack-" + target["uuid"])
                        if native is None:
                            raise Rejected("ISCSI_BACKSTORE_IDENTITY_VERIFY_FAILED")
                        store.verify(target, {"wwn": native.wwn, "devicePath": native.udev_path}, devices)
            if operation.startswith("nvmeof"):
                for sub in value.get("subsystems", []):
                    if sub.get("state") in ("Disabled", "Destroyed", "Error"):
                        continue
                    root = Path("/sys/kernel/config/nvmet/subsystems") / sub["targetName"]
                    if not root.is_dir():
                        raise Rejected("NVME_SUBSYSTEM_NOT_READY")
                    allow_any = bool((sub.get("config") or {}).get("allowAnyHost"))
                    if (root / "attr_allow_any_host").read_text().strip() != ("1" if allow_any else "0"):
                        raise Rejected("NVME_HOST_POLICY_NOT_READY")
                    expected_hosts = set() if allow_any else {host["principal"] for host in sub.get("hosts", [])
                        if host.get("state", "Ready") not in ("Disabled", "Destroyed", "Error")}
                    host_links = list((root / "allowed_hosts").iterdir())
                    if {path.name for path in host_links} != expected_hosts:
                        raise Rejected("NVME_HOST_ACL_NOT_READY")
                    for path in host_links:
                        expected = Path("/sys/kernel/config/nvmet/hosts") / path.name
                        if not path.is_symlink() or kernel_link_target(path, os.readlink(path)) != expected:
                            raise Rejected("NVME_HOST_LINK_IDENTITY_CHANGED")
                    for namespace in sub.get("namespaces", []):
                        if namespace.get("state") in ("Disabled", "Destroyed", "Error"):
                            continue
                        path = root / "namespaces" / str(namespace.get("lunOrNamespace") or "1") / "enable"
                        if not path.is_file() or path.read_text().strip() != "1":
                            raise Rejected("NVME_NAMESPACE_NOT_READY")

        if "smb share apply" in commands and not restoring:
            from shared_directory_policy import DirectoryPolicies
            payload = load(self.payload_path)
            receipt = {k: payload[k] for k in ("operationid", "instanceUuid", "baseRevision", "targetRevision")}
            receipt["version"] = 1
            receipt["entries"] = DirectoryPolicies().smb_acl_receipts(load(self.snapshot_path),
                payload.get("before", {}).get("smb share apply", {}).get("shares", []),
                commands["smb share apply"].get("shares", []))
            atomic_json(self.private / "directory-acl-receipts.json", receipt)

    def restore_files(self, snapshot, preserve=()):
        import base64
        payload = load(self.payload_path)
        current = self.file_paths(payload)
        for path in current:
            if str(path) in preserve:
                continue
            if str(path) not in snapshot["files"] and path.is_file() and not path.is_symlink():
                path.unlink()
        for name, value in snapshot["files"].items():
            if name in preserve:
                continue
            path = Path(name); path.parent.mkdir(parents=True, exist_ok=True)
            fd, temporary = tempfile.mkstemp(prefix=".configuration-", dir=path.parent)
            try:
                with os.fdopen(fd, "wb") as stream:
                    stream.write(base64.b64decode(value["content"])); stream.flush(); os.fsync(stream.fileno())
                os.chmod(temporary, value["mode"]); os.chown(temporary, value["uid"], value["gid"])
                os.replace(temporary, path)
            finally:
                if os.path.exists(temporary):
                    os.unlink(temporary)

    def restore(self):
        if self.names_only(load(self.payload_path,{})):
            atomic_json(self.private/"smb-ad-names-rollback-receipt.json",self.names_engine().restore())
            return
        if self.nfs_client_policy_only(load(self.payload_path, {})):
            self.nfs_client_policy_engine().restore(self.nfs_client_policy_snapshot())
            return
        if self.smb_options_only(load(self.payload_path, {})):
            self.smb_options_engine().restore(self.smb_options_snapshot())
            return
        if self.is_running():
            raise Rejected("APPLY_STILL_RUNNING")
        snapshot = load(self.snapshot_path)
        payload = load(self.payload_path)
        if not snapshot or not payload:
            raise Rejected("BEFORE_IMAGE_UNAVAILABLE")
        if self.directory_only(payload):
            from shared_directory_policy import DirectoryPolicies
            DirectoryPolicies().restore(snapshot["directory"],load(self.private/"directory-progress.json",{}).get("count",0))
            return
        if self.nfs_posix_only(payload):
            if (self.private / "pathbindings.json").exists():
                atomic_json(self.private / "path-restore.json", {"restoring": True})
                self.path_bindings(restoring=True).rollback()
                if not any(v for v in snapshot["metadata"].values()): return
            self.restore_posix_only(payload, snapshot)
            return
        if self.listener_only(payload):
            listener = SmbListenerProfiles()
            listener.rollback(payload["operationid"],
                              lambda: self.restore_files(snapshot, (str(listener.manifest),)))
            self.restore_files(snapshot)
            self.restore_network(snapshot, payload)
            return
        if ("smb share apply" in payload.get("candidate", {}) and SmbListenerProfiles().manifest.exists()
                and not smb_share_membership_change(payload)):
            SmbListenerProfiles().stop_all()
        if (self.private / "pathbindings.json").exists():
            atomic_json(self.private / "path-restore.json", {"restoring": True})
            self.path_bindings(restoring=True).rollback()
        self.restore_files(snapshot)
        self.restore_accounts(snapshot)
        self.capture_new_ports_for_restore(snapshot, payload)
        self.restore_kernel(snapshot["kernel"])
        if not payload.get("restorePlanDigest"):
            self.restore_lio_credentials(snapshot, payload)
        if payload.get("restorePlanDigest"):
            self.apply(payload["before"], restoring=True)
        else:
            self.apply(payload["before"])
        self.cleanup_new_backstores(snapshot, payload)
        self.restore_alias_mounts(snapshot, payload)
        self.restore_network(snapshot, payload)
        self.restore_files(snapshot)
        journaled_roots = [Path(path) for path in self.path_bindings().journal_value().get("legacyPaths", [])]
        journaled_roots.extend(Path(row["config"]["backingPath"]) for row in self.path_bindings().rows(payload["candidate"]))
        for name, value in snapshot["metadata"].items():
            if value is None:
                if any(Path(name) == root or Path(name).is_relative_to(root) for root in journaled_roots):
                    continue  # owned inode-checked journal performs empty-only cleanup
                with contextlib.suppress(FileNotFoundError, OSError):
                    Path(name).rmdir()  # only empty operation-created directories
                continue
            if not Path(name).is_dir():
                raise Rejected("DIRECTORY_IDENTITY_CHANGED")
            identity=snapshot.get("directoryIdentities",{}).get(name)
            if identity:
                from shared_directory_policy import DirectoryPolicies
                engine=DirectoryPolicies()
                mount=engine.managed/identity["volumeuuid"]
                observed=engine.observe({"config":{"volumeMountPath":str(mount),"backingPath":str(mount/identity["canonicalpath"]),
                                                  "filesystemUuid":identity["filesystemuuid"]}})
                if observed.get("inode")!=identity["inode"]:
                    raise Rejected("DIRECTORY_IDENTITY_CHANGED")
                with engine.opened(mount,identity["canonicalpath"],identity["inode"]) as fd:
                    target="/proc/self/fd/"+str(fd)
                    os.fchown(fd,value["uid"],value["gid"])
                    checked(["setfacl","-k",target],pass_fds=(fd,))
                    text="\n".join(line for line in value["acl"].splitlines() if not line.startswith("#"))
                    checked(["setfacl","--set-file=-",target],input=text.encode(),pass_fds=(fd,))
                    os.fchmod(fd,value["mode"])
            else:
                os.chown(name, value["uid"], value["gid"]); os.chmod(name, value["mode"])
                checked(["setfacl", "--restore=-"], input=value["acl"].encode())
        if "smb share apply" in payload.get("candidate",{}):
            from shared_directory_policy import DirectoryPolicies
            engine=DirectoryPolicies()
            engine.refresh_many([p for p in snapshot["metadata"] if engine.policy_for(p)])


    def cleanup_new_backstores(self, snapshot, payload):
        if snapshot.get("lio") is None:
            return
        from rtslib_fb import RTSRoot
        original = {item["name"] for item in snapshot["lio"]["storage_objects"]}
        for target in payload["candidate"].get("iscsi target apply", {}).get("targets", []):
            name = "ablestack-" + token(target["uuid"])
            if name in original:
                continue
            storage = next((item for item in RTSRoot().storage_objects
                            if item.plugin == "block" and item.name == name), None)
            if storage is None:
                continue
            if list(storage.attached_luns):
                raise Rejected("BACKSTORE_STILL_REFERENCED")
            storage.delete()

    def restore_alias_mounts(self, snapshot, payload):
        def flatten(items):
            for item in items:
                yield item
                yield from flatten(item.get("children") or [])
        before = {row["target"] for row in flatten(snapshot["mounts"].get("filesystems", []))}
        desired = {row.get("path") for value in payload["candidate"].values() for row in value.get("exports", [])}
        current = json.loads(checked(["findmnt", "-J", "-o", "TARGET,SOURCE,FSTYPE,OPTIONS"]))
        for row in flatten(current.get("filesystems", [])):
            target = row["target"]
            if target not in before and target in desired and target.startswith("/export/"):
                checked(["umount", "--", target])

    def restore_network(self, snapshot, payload):
        original = {(row["ifname"], item["local"], item["prefixlen"]) for row in snapshot["network"]
                    for item in row.get("addr_info", []) if item.get("family") == "inet"}
        primary = {(row["ifname"], next((item["local"] for item in row.get("addr_info", [])
                   if item.get("family") == "inet"), None)) for row in snapshot["network"]}
        candidates, previous = set(), set()
        for commands, addresses in ((payload["candidate"], candidates), (payload["before"], previous)):
            for value in commands.values():
                if value.get("listenIp"):
                    addresses.add(value["listenIp"])
                addresses.update(v.get("listenIp") for v in value.get("listeners", []))
        current = json.loads(checked(["ip", "-j", "-4", "addr", "show"]))
        current_primary = {(row["ifname"], next((item["local"] for item in row.get("addr_info", [])
                           if item.get("family") == "inet"), None)) for row in current}
        if primary != current_primary:
            # In particular, do not force a previous address over a new DHCP lease.
            raise Rejected("PRIMARY_NETWORK_CHANGED")
        present = {(row["ifname"], item["local"], item["prefixlen"]) for row in current
                   for item in row.get("addr_info", []) if item.get("family") == "inet"}
        for row in current:
            for item in row.get("addr_info", []):
                key = (row["ifname"], item["local"], item["prefixlen"])
                if item["local"] in candidates and key not in original and (row["ifname"], item["local"]) not in primary:
                    checked(["ip", "addr", "del", f"{item['local']}/{item['prefixlen']}", "dev", row["ifname"]])
        for interface, address, prefix in original - present:
            if address in previous and (interface, address) not in primary:
                checked(["ip", "addr", "add", f"{address}/{prefix}", "dev", interface])

    def restore_lio_credentials(self, snapshot, payload):
        if snapshot.get("lio") is None:
            return
        stores = {row["name"]: row for row in snapshot["lio"]["storage_objects"]}
        native = {}
        for target in snapshot["lio"]["targets"]:
            for tpg in target.get("tpgs", []):
                for acl in tpg.get("node_acls", []):
                    native[(target["wwn"], acl["node_wwn"])] = acl
        for target in payload["before"].get("iscsi target apply", {}).get("targets", []):
            old_store = stores.get("ablestack-" + str(target.get("uuid")))
            if old_store:
                target["configurationRestoreBackstore"] = old_store
            for acl in target.get("acls", []):
                old = native.get((target.get("targetName"), acl.get("principal")), {})
                secrets = acl.setdefault("secrets", {})
                if old.get("chap_password"):
                    secrets["chapSecret"] = old["chap_password"]
                if old.get("chap_mutual_password"):
                    secrets["mutualChapSecret"] = old["chap_mutual_password"]

    def restore_accounts(self, snapshot):
        import pwd
        for user, value in snapshot["users"].items():
            if value is None:
                try:
                    entry = pwd.getpwnam(user)
                except KeyError:
                    continue
                if entry.pw_shell != "/usr/sbin/nologin":
                    raise Rejected("ACCOUNT_IDENTITY_CHANGED")
                subprocess.run(["smbpasswd", "-x", user], capture_output=True, timeout=20)
                checked(["userdel", user])
            else:
                if pwd.getpwnam(user).pw_uid != value["uid"]:
                    raise Rejected("ACCOUNT_IDENTITY_CHANGED")
                checked(["usermod", "-G", ",".join(value["groups"]), user])
                if value["samba"]:
                    source = self.private / "account-before.smbpasswd"
                    source.write_text(value["samba"]); os.chmod(source, 0o600)
                    try:
                        checked(["pdbedit", "-i", "smbpasswd:" + str(source)])
                    finally:
                        source.unlink()
        import grp
        for group, value in snapshot["groups"].items():
            try:
                current = grp.getgrnam(group)
            except KeyError:
                if value is not None:
                    raise Rejected("GROUP_IDENTITY_CHANGED")
                continue
            if value is None:
                if current.gr_mem or any(entry.pw_gid == current.gr_gid for entry in pwd.getpwall()):
                    raise Rejected("GROUP_STILL_REFERENCED")
                checked(["groupdel", group])
            elif current.gr_gid != value["gid"]:
                raise Rejected("GROUP_IDENTITY_CHANGED")
            elif sorted(current.gr_mem) != sorted(value["members"]):
                checked(["gpasswd", "-M", ",".join(value["members"]), group])
        # Never write /etc/passwd, /etc/group, /etc/shadow or the global Samba TDB.

    def capture_new_ports_for_restore(self, snapshot, payload):
        if "nvmeof subsystem apply" not in payload["candidate"]:
            return
        owned = {sub["targetName"] for commands in (payload["candidate"], payload["before"])
                 for sub in commands.get("nvmeof subsystem apply", {}).get("subsystems", [])}
        root = Path("/sys/kernel/config/nvmet/ports")
        if root.is_dir():
            for port in root.iterdir():
                if port.name in snapshot.get("nvmePortIds", []):
                    continue
                names = {link.name for link in (port / "subsystems").iterdir()} if (port / "subsystems").is_dir() else set()
                if names & owned:
                    if names - owned:
                        raise Rejected("KERNEL_PORT_OWNERSHIP_CHANGED")
                    snapshot["kernel"][str(port)] = None

    def restore_kernel(self, trees):
        links = validated_kernel_links(trees)
        # Detach added links across all affected roots before removing a new host/subsystem.
        for name, tree in trees.items():
            root = Path(name)
            if not root.exists():
                continue
            expected = tree["links"] if tree else {}
            for directory, dirs, files in os.walk(root, followlinks=False):
                for item in files + list(dirs):
                    path = Path(directory) / item
                    if path.is_symlink():
                        relative = str(path.relative_to(root))
                        if relative not in expected:
                            path.unlink()
                        if item in dirs:
                            dirs.remove(item)
        rank = lambda name: 0 if "/hosts/" in name else 1 if "/subsystems/" in name else 2
        for name in sorted(trees, key=rank):
            tree = trees[name]; root = Path(name)
            if tree is None:
                continue
            root.mkdir(exist_ok=True)
            desired_dirs = set(tree["directories"])
            for directory, dirs, files in os.walk(root, topdown=False, followlinks=False):
                relative = str(Path(directory).relative_to(root))
                if relative != "." and relative not in desired_dirs and not Path(directory).is_symlink():
                    self.remove_kernel_directory(Path(directory))
            for relative in sorted(tree["directories"], key=lambda x: x.count("/")):
                (root / relative).mkdir(exist_ok=True)
            for relative, value in sorted(tree["attributes"].items(), key=lambda item: item[0].endswith("/enable") or item[0] == "enable"):
                path = root / relative
                if not path.exists():
                    raise Rejected("KERNEL_ATTRIBUTE_UNAVAILABLE")
                if path.read_text().strip() != value:
                    enable = path.parent / "enable"
                    if path.name.startswith("device_") and enable.exists() and enable.read_text().strip() == "1":
                        enable.write_text("0")
                    path.write_text(value)
        for name in sorted(trees, key=rank):
            tree = trees[name]; root = Path(name)
            if tree is None:
                if root.exists():
                    self.remove_kernel_directory(root)
                continue
            for relative in tree["links"]:
                path = root / relative
                target = links[(name, relative)]
                if not target.is_dir() or target.is_symlink() or Path(os.path.realpath(target)) != target:
                    raise Rejected("KERNEL_LINK_TARGET_UNAVAILABLE")
                if path.is_symlink():
                    if kernel_link_target(path, os.readlink(path)) != target:
                        raise Rejected("KERNEL_LINK_IDENTITY_CHANGED")
                    continue
                if path.exists():
                    raise Rejected("KERNEL_LINK_COLLISION")
                # configfs resolves the supplied target at syscall time, relative to cwd.
                path.symlink_to(str(target))

    def remove_kernel_directory(self, root):
        for directory, dirs, files in os.walk(root, topdown=False, followlinks=False):
            for item in files + dirs:
                path = Path(directory) / item
                if path.is_symlink():
                    path.unlink()
                elif path.name == "enable" and path.is_file():
                    path.write_text("0")
            Path(directory).rmdir()

    def verify_restored(self):
        if self.names_only(load(self.payload_path,{})):
            atomic_json(self.private/"smb-ad-names-rollback-receipt.json",self.names_engine().verify_restored())
            return
        if self.nfs_client_policy_only(load(self.payload_path, {})):
            self.nfs_client_policy_engine().verify(self.nfs_client_policy_snapshot(), restored=True)
            self.record_nfs_restore_receipt(load(self.payload_path)["before"], restored=True)
            return
        if self.smb_options_only(load(self.payload_path, {})):
            self.smb_options_engine().verify(self.smb_options_snapshot(), restored=True)
            return
        payload = load(self.payload_path)
        snapshot = load(self.snapshot_path)
        if self.nfs_posix_only(payload) and (self.private / "pathbindings.json").exists() and not any(v for v in snapshot["metadata"].values()):
            return
        if self.directory_only(payload):
            from shared_directory_policy import DirectoryPolicies
            DirectoryPolicies().verify_restored(snapshot["directory"])
            return
        profiles = SmbListenerProfiles() if self.listener_only(payload) else None
        if profiles is not None and not profiles.manifest.exists():
            if "smbLegacy" not in snapshot:
                snapshot = {**snapshot, "smbLegacyBoot": load(self.child_path, {}).get("boot")}
            profiles.verify_legacy_restored(payload["before"].get("smb share apply", {}), snapshot)
        elif payload.get("restorePlanDigest"):
            self.verify(payload["before"], restoring=True)
        else:
            self.verify(payload["before"])
        if payload.get("restoreDirectoryBindings"):
            from shared_directory_policy import REGISTRY
            import base64
            prior = snapshot["files"].get(str(REGISTRY))
            if ((prior is None and (REGISTRY.exists() or REGISTRY.is_symlink()))
                    or (prior is not None and (REGISTRY.is_symlink() or not REGISTRY.is_file()
                                              or REGISTRY.read_bytes() != base64.b64decode(prior["content"])))):
                raise Rejected("RESTORE_DIRECTORY_REGISTRY_ROLLBACK_MISMATCH")
        for name, value in snapshot["metadata"].items():
            if value:
                stat = Path(name).stat()
                if (stat.st_uid, stat.st_gid, stat.st_mode & 0o7777) != (value["uid"], value["gid"], value["mode"]):
                    raise Rejected("METADATA_RESTORE_MISMATCH")


AD_DOMAIN_ROOT = Path("/var/lib/ablestack-storage/ad-domain-operations")
AD_DOMAIN_TERMINAL = {"COMMITTED", "ROLLED_BACK", "MEMBERSHIP_FAILED"}


def ad_domain_status(instance, root=AD_DOMAIN_ROOT):
    path = Path(root) / token(instance) / "status.json"
    if not path.exists():
        return {}
    info = path.lstat()
    if path.is_symlink() or info.st_uid != os.geteuid() or info.st_mode & 0o077 or info.st_size > 16384:
        raise Rejected("AD_DOMAIN_STATUS_UNSAFE")
    try:
        value = load(path)
    except (OSError, ValueError) as error:
        raise Rejected("AD_DOMAIN_STATUS_UNSAFE") from error
    if not isinstance(value, dict) or value.get("state") not in AD_DOMAIN_TERMINAL | {"RUNNING", "RECOVERY_REQUIRED"}:
        raise Rejected("AD_DOMAIN_STATUS_UNSAFE")
    token(value.get("operationid"))
    return {key: value[key] for key in ("operationid", "jobid", "phase", "state", "membership", "serviceApply",
            "rollback", "failureCode", "updatedAt") if key in value}


class AdClientConfiguration:
    """Bounded before-images, including absence, inside the AD operation's lease."""
    def __init__(self, paths, optional=(Path("/etc/krb5.conf"),)):
        self.paths = tuple(map(Path, paths))
        self.optional = set(map(Path, optional))

    @staticmethod
    def directory(path):
        try:
            descriptor = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        except OSError as error:
            raise Rejected("AD_CLIENT_CONFIGURATION_UNSAFE") from error
        info = os.fstat(descriptor)
        if info.st_uid != os.geteuid() or info.st_mode & 0o022:
            os.close(descriptor)
            raise Rejected("AD_CLIENT_CONFIGURATION_UNSAFE")
        return descriptor

    @staticmethod
    def validate(descriptor):
        import stat
        info = os.fstat(descriptor)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                or info.st_mode & 0o7022 or info.st_nlink != 1 or info.st_size > 1048576):
            raise Rejected("AD_CLIENT_CONFIGURATION_UNSAFE")
        return info

    @staticmethod
    def identity(parent, path, info):
        current = os.stat(path.name, dir_fd=parent, follow_symlinks=False)
        if (current.st_dev, current.st_ino) != (info.st_dev, info.st_ino):
            raise Rejected("AD_CLIENT_CONFIGURATION_CHANGED")

    def snapshot(self, destination):
        images = {}
        for path in self.paths:
            parent = self.directory(path)
            try:
                try:
                    descriptor = os.open(path.name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=parent)
                except FileNotFoundError:
                    if path not in self.optional:
                        raise Rejected("AD_CLIENT_CONFIGURATION_UNSAFE")
                    images[str(path)] = {"exists": False}
                    continue
                except OSError as error:
                    raise Rejected("AD_CLIENT_CONFIGURATION_UNSAFE") from error
                with os.fdopen(descriptor, "rb") as stream:
                    info = self.validate(stream.fileno())
                    content = stream.read(1048577)
                    self.identity(parent, path, info)
                    if len(content) > 1048576:
                        raise Rejected("AD_CLIENT_CONFIGURATION_UNSAFE")
                    images[str(path)] = {"exists": True, "content": base64.b64encode(content).decode(),
                                         "mode": info.st_mode & 0o777, "uid": info.st_uid, "gid": info.st_gid}
            finally:
                os.close(parent)
        atomic_json(destination, images)

    def restore(self, source):
        images = load(source)
        if not isinstance(images, dict) or set(images) != set(map(str, self.paths)):
            raise Rejected("AD_CLIENT_SNAPSHOT_INVALID")
        for path in self.paths:
            image = images[str(path)]
            if not isinstance(image, dict) or type(image.get("exists")) is not bool:
                raise Rejected("AD_CLIENT_SNAPSHOT_INVALID")
            parent = self.directory(path)
            try:
                if not image["exists"]:
                    if path not in self.optional:
                        raise Rejected("AD_CLIENT_SNAPSHOT_INVALID")
                    try:
                        descriptor = os.open(path.name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=parent)
                    except FileNotFoundError:
                        continue
                    with os.fdopen(descriptor, "rb") as stream:
                        info = self.validate(stream.fileno())
                        self.identity(parent, path, info)
                        os.unlink(path.name, dir_fd=parent)
                else:
                    content = base64.b64decode(image["content"], validate=True)
                    if (len(content) > 1048576 or type(image.get("mode")) is not int
                            or image["mode"] & ~0o755 or image.get("uid") != os.geteuid()
                            or type(image.get("gid")) is not int):
                        raise Rejected("AD_CLIENT_SNAPSHOT_INVALID")
                    flags = os.O_RDWR | os.O_NONBLOCK | os.O_NOFOLLOW
                    try:
                        descriptor = os.open(path.name, flags, dir_fd=parent)
                    except FileNotFoundError:
                        descriptor = os.open(path.name, flags | os.O_CREAT | os.O_EXCL, 0o600, dir_fd=parent)
                    with os.fdopen(descriptor, "r+b") as stream:
                        info = self.validate(stream.fileno())
                        self.identity(parent, path, info)
                        if stream.read() != content:
                            stream.seek(0); stream.write(content); stream.truncate()
                        os.fchown(stream.fileno(), image["uid"], image["gid"])
                        os.fchmod(stream.fileno(), image["mode"])
                        stream.flush(); os.fsync(stream.fileno())
                os.fsync(parent)
            finally:
                os.close(parent)


class AdDomainJoin:
    """One guest lease; membership credentials never enter the durable snapshot."""
    def __init__(self, root=AD_DOMAIN_ROOT, adapter_factory=None, configuration_root=ROOT,
                 desired=Path("/etc/ablestack-storage/desired-state/smb-share-apply.json"),
                 client_paths=(Path("/etc/resolv.conf"), Path("/etc/krb5.conf")),
                 optional_client_paths=(Path("/etc/krb5.conf"),)):
        self.root = Path(root)
        self.configuration_root, self.desired = Path(configuration_root), Path(desired)
        self.client_files = AdClientConfiguration(client_paths, optional_client_paths)
        self.adapter_factory = adapter_factory or RuntimeAdapter

    def member(self, value):
        descriptor = os.memfd_create("storage-ad-membership", 0)
        try:
            os.write(descriptor, json.dumps(value).encode())
            os.lseek(descriptor, 0, os.SEEK_SET)
            result = subprocess.run(["/usr/local/bin/ablestack-storagectl", "smb", "domain", "join",
                "/proc/self/fd/" + str(descriptor)], pass_fds=(descriptor,), capture_output=True,
                env={**os.environ, "ABLESTACK_STORAGE_AD_MEMBERSHIP_ONLY": "1"})
            if result.returncode:
                phase = load(Path("/etc/ablestack-storage/smb-domain-error.json"), {}).get("phase", "")
                if phase in {"validate", "testparm", "kinit", "join", "testjoin", "wbinfo"}:
                    raise Rejected("AD_MEMBERSHIP_" + phase.upper() + "_FAILED")
                raise Rejected("AD_MEMBERSHIP_FAILED")
            try:
                return json.loads(result.stdout)
            except (ValueError, TypeError):
                return {}
        finally:
            os.close(descriptor)

    def run(self, value):
        from shared_directory_policy import inheritance_protection_version
        if inheritance_protection_version(minimum=6) != 1:
            raise Rejected("AD_DOMAIN_BASELINE_REQUIRED")
        instance = token(value.get("instanceUuid"))
        operation = token(value.get("operationid"))
        candidate = value.get("smbDesiredState")
        if not isinstance(candidate, dict) or candidate.get("instanceUuid") != instance:
            raise Rejected("INSTANCE_IDENTITY_MISMATCH")
        lock_dir = self.configuration_root / instance
        lock_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        with (lock_dir / "lock").open("a") as stream:
            fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
            previous = ad_domain_status(instance, self.root)
            if previous and previous.get("state") not in AD_DOMAIN_TERMINAL:
                raise Rejected("AD_DOMAIN_RECOVERY_REQUIRED")
            profiles = SmbListenerProfiles()
            if profiles.manifest.exists():
                topology = load(profiles.manifest)
                if topology.get("instanceUuid") != instance or topology.get("pending"):
                    raise Rejected("SMB_PROFILE_RECOVERY_REQUIRED")
                for row in topology.get("profiles", {}).values():
                    if not profiles.ready(row, topology["profiles"]):
                        overlap = any(port == row["port"] and (ip == row["listenIp"] or ip == "0.0.0.0" or row["listenIp"] == "0.0.0.0")
                                      for ip, port in profiles.sockets())
                        raise Rejected("SMB_ENDPOINT_IN_USE" if overlap else "SMB_PROFILE_RECOVERY_REQUIRED")
            directory = self.root / instance
            private = directory / operation
            if private.exists():
                raise Rejected("AD_DOMAIN_DUPLICATE_ATTEMPT")
            private.mkdir(parents=True, mode=0o700)
            status_path = directory / "status.json"
            status = {"operationid": operation, "phase": "JOINING", "state": "RUNNING",
                      "membership": "JOINING", "serviceApply": "WAITING", "rollback": "NOT_NEEDED"}
            if value.get("jobid"): status["jobid"] = token(value["jobid"])
            def record(**patch):
                status.update(patch)
                status["updatedAt"] = time.time()
                atomic_json(status_path, status)
            before = load(self.desired, value.get("smbBeforeState"))
            if not isinstance(before, dict) or before.get("instanceUuid") != instance:
                raise Rejected("AD_SMB_BEFORE_IMAGE_UNAVAILABLE")
            from configuration_preflight import inspect
            report = inspect({"instanceUuid": instance, "protocol": "SMB", "revision": 0,
                              "ports": [v["port"] for v in candidate.get("listeners", [])],
                              "drainrequired": True, "resourcecount": len(candidate.get("shares", []))})
            if report["status"] != "READY":
                raise Rejected(next((v["code"] for v in report["checks"] if v["blocking"]), "AD_ADMISSION_UNAVAILABLE"))
            client_snapshot = private / "client-before.json"
            self.client_files.snapshot(client_snapshot)
            record()
            joined = False
            adapter = self.adapter_factory(private)
            try:
                member = self.member(value)
                joined = True
                record(phase="APPLYING_SMB", membership="JOINED", serviceApply="APPLYING", reusedMembership=bool(member and member.get("alreadyJoined")))
                payload = {"instanceUuid": instance, "operationid": operation,
                           "before": {"smb share apply": before},
                           "candidate": {"smb share apply": candidate}}
                adapter.preflight(payload)
                adapter.snapshot(payload)
                adapter.apply(payload["candidate"])
                adapter.verify(payload["candidate"])
                checked(["net", "ads", "testjoin"])
                checked(["wbinfo", "-t"])
                record(phase="COMPLETED", state="COMMITTED", serviceApply="VERIFIED")
                return dict(status, success=True)
            except Exception as error:
                code = getattr(error, "code", "AD_SMB_APPLY_FAILED")
                if joined:
                    result = load(private / "runner-result.json", {}).get("result", {})
                    detail = result.get("code", "") if isinstance(result, dict) else ""
                    if isinstance(detail, str) and re.fullmatch(r"[A-Z][A-Z0-9_]{0,79}", detail):
                        code = detail
                    record(phase="ROLLING_BACK_SMB", serviceApply="FAILED", failureCode=code)
                    try:
                        if adapter.snapshot_path.exists():
                            adapter.restore()
                            adapter.verify_restored()
                            rollback = "SUCCEEDED"
                        else:
                            rollback = "NOT_NEEDED"
                        record(phase="COMPLETED", state="ROLLED_BACK", rollback=rollback)
                    except Exception:
                        record(phase="RECOVERY_REQUIRED", state="RECOVERY_REQUIRED", rollback="FAILED")
                else:
                    if code in {"AD_MEMBERSHIP_JOIN_FAILED", "AD_MEMBERSHIP_TESTJOIN_FAILED", "AD_MEMBERSHIP_WBINFO_FAILED"}:
                        record(phase="RECOVERY_REQUIRED", state="RECOVERY_REQUIRED", membership="UNKNOWN",
                               serviceApply="NOT_APPLIED", failureCode=code)
                    else:
                        try:
                            self.client_files.restore(client_snapshot)
                            record(phase="COMPLETED", state="MEMBERSHIP_FAILED", membership="FAILED",
                                   serviceApply="NOT_APPLIED", rollback="SUCCEEDED", failureCode=code)
                        except Exception:
                            record(phase="RECOVERY_REQUIRED", state="RECOVERY_REQUIRED", membership="FAILED",
                                   serviceApply="NOT_APPLIED", rollback="FAILED", failureCode=code)
                return dict(status, success=False)


def run_child(private, operation, descriptor):
    private = Path(private)
    if operation not in OPERATIONS:
        raise Rejected("UNSUPPORTED_OPERATION")
    descriptor = int(descriptor)
    argv = ["/usr/local/bin/ablestack-storagectl"] + operation.split() + [f"/proc/self/fd/{descriptor}"]
    try:
        payload = load(private / "request.json", {})
        share_membership = operation == "smb share apply" and smb_share_membership_change(payload)
        if share_membership and not (private / "path-restore.json").exists():
            # The durable request is redacted; check the current command in memory
            # so a password change on a surviving share cannot take this path.
            command = json.loads(os.pread(descriptor, os.fstat(descriptor).st_size, 0))
            share_membership = smb_share_membership_change({**payload, "candidate": {operation: command}})
        process = subprocess.Popen(argv, pass_fds=(descriptor,), stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   env={**os.environ, "ABLESTACK_STORAGE_CONFIGURATION_TRANSACTION": "1",
                                        "ABLESTACK_STORAGE_PATH_JOURNAL": str(private / "pathbindings.json"),
                                        "ABLESTACK_STORAGE_PATH_RESTORE": "1" if (private / "path-restore.json").exists() else "0",
                                        "ABLESTACK_STORAGE_SMB_SHARE_RELOAD": "1" if share_membership else "0"})
        budget = min(1800, max(300, int((payload.get("executionProfile") or {}).get("softdeadlineseconds", 300))))
        began = time.time()
        child_identity = {"pid": process.pid, "boot": Path("/proc/sys/kernel/random/boot_id").read_text().strip(),
                          "start": Path("/proc/%s/stat" % process.pid).read_text().split()[21]}
        selector = selectors.DefaultSelector()
        selector.register(process.stdout, selectors.EVENT_READ, "stdout")
        selector.register(process.stderr, selectors.EVENT_READ, "stderr")
        tails = {"stdout": b"", "stderr": b""}
        totals = {"stdout": 0, "stderr": 0}
        limits = {"stdout": 8 * 1024 * 1024, "stderr": 64 * 1024}
        heartbeat = 0
        while selector.get_map():
            if time.monotonic() >= heartbeat:
                atomic_json(private / "runner-progress.json",
                            {"child": child_identity, "heartbeatAt": time.time(), "startedAt": began,
                             "softDeadlineAt": began + budget, "operation": operation,
                             "cancellationSupported": False})
                heartbeat = time.monotonic() + 5
            for key, _ in selector.select(.25):
                chunk = os.read(key.fileobj.fileno(), 65536)
                if not chunk:
                    selector.unregister(key.fileobj)
                    key.fileobj.close()
                    continue
                name = key.data
                totals[name] += len(chunk)
                tails[name] = (tails[name] + chunk)[-limits[name]:]
        process.wait()
        selector.close()
        parsed = {}
        for line in reversed(tails["stdout"].decode(errors="replace").splitlines()):
            try:
                value = json.loads(line)
                if isinstance(value, dict):
                    parsed = value
                    break
            except ValueError:
                pass
        atomic_json(private / "runner-result.json",
                    {"returncode": process.returncode, "result": redact(parsed), "operation": operation,
                     "outputTruncated": totals["stdout"] > limits["stdout"] or totals["stderr"] > limits["stderr"],
                     "observationUnknown": process.returncode == 0 and not parsed})

    except BaseException as error:
        atomic_json(private / "runner-result.json", {"returncode": -1, "type": type(error).__name__})
        raise


def observe_restore_volumes(request, devices=None, mounts=None):
    """Observe by platform serial and independently check the actual filesystem and mount."""
    from volume_identity import flatten_devices, flatten_mounts, root_disk_names
    rows = request.get("volumes")
    if not isinstance(rows, list) or len(rows) > 128:
        raise Rejected("RESTORE_VOLUME_CONTRACT")
    if devices is None:
        devices = json.loads(checked(["lsblk", "-J", "-b", "-o",
            "NAME,PATH,TYPE,SIZE,FSTYPE,UUID,SERIAL,MOUNTPOINT"])).get("blockdevices", [])
    if mounts is None:
        mounts = json.loads(checked(["findmnt", "-J", "-o",
            "TARGET,SOURCE,FSTYPE,UUID,FSROOT"])).get("filesystems", [])
    devices = flatten_devices(devices)
    mounts = flatten_mounts(mounts)
    root = root_disk_names(devices)
    boot = RuntimeAdapter.restore_boot()
    result = []
    seen = set()
    strict = request.get("requireMatch") is True
    for row in rows:
        volume = token(row.get("uuid"))
        size = row.get("bytes")
        purpose = row.get("purpose")
        if (volume in seen or type(size) is not int or size <= 0 or purpose not in ("FILE", "BLOCK")):
            raise Rejected("RESTORE_VOLUME_CONTRACT")
        seen.add(volume)
        stable = volume.replace("-", "")
        disks = [d for d in devices if d.get("type") == "disk" and d.get("path")
                 and d.get("name") not in root and str(d.get("serial") or "").lower().replace("-", "")
                 in (stable, stable[:20])]
        observed = {"uuid": volume, "state": "UNAVAILABLE"}
        result.append(observed)
        if len(disks) != 1 or int(disks[0].get("size") or 0) != size:
            if strict:
                raise Rejected("RESTORE_DATA_SERIAL_OR_SIZE_CHANGED")
            continue
        disk = disks[0]
        family = [dev for dev in devices if (dev.get("_parentDisk") or dev) is disk]
        actual_mounts = [mount for mount in mounts if mount.get("target") == "/srv/ablestack-storage/volumes/" + volume]
        if purpose == "BLOCK":
            if len(family) != 1 or disk.get("fstype") or disk.get("uuid") or disk.get("mountpoint") or actual_mounts:
                if strict:
                    raise Rejected("RESTORE_RAW_DEVICE_IN_USE")
                continue
            observed.update(state="OBSERVED", serial=disk["serial"], device=disk["path"], bytes=size)
        else:
            match = actual_mounts[0] if len(actual_mounts) == 1 else {}
            source = match.get("source")
            candidates = [dev for dev in family if dev.get("path") and source
                          and os.path.realpath(dev["path"]) == os.path.realpath(source)]
            device = candidates[0] if len(candidates) == 1 else {}
            fs_uuid = device.get("uuid")
            fs_type = device.get("fstype")
            if (not fs_uuid or not fs_type or match.get("uuid") != fs_uuid or match.get("fstype") != fs_type
                    or match.get("fsroot") != "/" or (strict and (row.get("filesystemUuid") != fs_uuid
                    or row.get("filesystem") != fs_type))):
                if strict:
                    raise Rejected("RESTORE_FILESYSTEM_IDENTITY_CHANGED")
                continue
            observed.update(state="OBSERVED", serial=disk["serial"], device=device["path"], bytes=size,
                            filesystemUuid=fs_uuid, filesystem=fs_type, fsRoot="/", mountSource=source)
    response = {"bootId": boot, "volumes": result, "observedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    if "paths" in request:
        if not strict:
            raise Rejected("RESTORE_FILE_PATH_CONTRACT")
        response["paths"] = observe_restore_paths(request["paths"], result)
    if "directories" in request:
        if not strict:
            raise Rejected("RESTORE_DIRECTORY_CONTRACT")
        response["directories"] = observe_restore_directories(request["directories"], result)
    if "smbParents" in request:
        if not strict:
            raise Rejected("RESTORE_SMB_PARENT_CONTRACT")
        response["smbParents"] = observe_restore_smb_parents(request["smbParents"], response.get("paths", []))
    if RuntimeAdapter.restore_boot() != boot:
        raise Rejected("RESTORE_VOLUME_BOOT_CHANGED")
    return response


def observe_restore_paths(paths, volumes, engine=None, include_permissions=False):
    from shared_directory_policy import FileSharePathBindings, PolicyError, relative_file_share_path

    if not isinstance(paths, list) or len(paths) > 256:
        raise Rejected("RESTORE_FILE_PATH_CONTRACT")
    engine = engine or FileSharePathBindings()
    filesystems = {row["uuid"]: row for row in volumes if row.get("state") == "OBSERVED" and row.get("fsRoot") == "/"}
    seen, proofs, verified_mounts = set(), [], {}
    for row in paths:
        if not isinstance(row, dict) or set(row) != {"resourceUuid", "volumeUuid", "relativePath", "protocol", "protected", "name"}:
            raise Rejected("RESTORE_FILE_PATH_CONTRACT")
        resource, volume = token(row["resourceUuid"]), token(row["volumeUuid"])
        relative = row["relativePath"]
        filesystem = filesystems.get(volume)
        if (resource in seen or not filesystem or row["protocol"] not in ("NFS", "SMB")
                or type(row["protected"]) is not bool or not isinstance(relative, str)
                or not isinstance(row["name"], str) or not row["name"] or len(row["name"]) > 255
                or row["protected"] and not relative):
            raise Rejected("RESTORE_FILE_PATH_CONTRACT")
        seen.add(resource)
        root = engine.managed / volume
        try:
            if volume not in verified_mounts:
                require_restore_mount(root, filesystem)
                verified_mounts[volume] = (root, filesystem)
            if relative:
                relative_file_share_path(relative)
                preview = engine.inspect({"uuid": resource, "config": {
                    "volumeMountPath": str(root), "backingPath": str(root / relative),
                    "relativeSharePath": relative, "filesystemUuid": filesystem["filesystemUuid"]}})
                if not preview["exists"] or preview["filesystemuuid"] != filesystem["filesystemUuid"]:
                    raise Rejected("RESTORE_FILE_PATH_IDENTITY_CHANGED")
                inode, root_inode, mount_id = preview["inode"], preview["rootinode"], preview["mountid"]
                if include_permissions:
                    owner, group, mode = preview["owneruid"], preview["ownergid"], preview["mode"]
            else:
                # The existing protected subdirectory engine excludes the volume root.
                fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
                try:
                    info = os.fstat(fd)
                    inode = root_inode = info.st_ino
                    mount_id = engine.mnt_id(fd)
                    owner, group, mode = info.st_uid, info.st_gid, format(info.st_mode & 0o7777, "04o")
                finally:
                    os.close(fd)
        except (PolicyError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
            raise Rejected(getattr(error, "code", "RESTORE_FILE_PATH_OBSERVATION_UNAVAILABLE")) from error
        proof = {**row, "filesystemUuid": filesystem["filesystemUuid"], "rootInode": root_inode,
                 "inode": inode, "mountId": mount_id, "mountSource": filesystem["mountSource"]}
        if include_permissions:
            proof.update(ownerUid=owner, ownerGid=group, mode=mode)
        proofs.append(proof)
    for root, filesystem in verified_mounts.values():
        require_restore_mount(root, filesystem)
    return proofs



def observe_restore_smb_parents(requests, paths, engine=None):
    from shared_directory_policy import FileSharePathBindings, PolicyError
    if not isinstance(requests, list) or len(requests) > 256:
        raise Rejected("RESTORE_SMB_PARENT_CONTRACT")
    engine = engine or FileSharePathBindings()
    proofs = {row["resourceUuid"]: row for row in paths if row.get("protocol") == "SMB"}
    result, seen = [], set()
    for request in requests:
        if not isinstance(request, dict) or set(request) != {
                "resourceUuid", "volumeUuid", "relativePath", "protected", "guestOk", "principals", "fileIdentity"}:
            raise Rejected("RESTORE_SMB_PARENT_CONTRACT")
        key = token(request["resourceUuid"])
        proof = proofs.get(key)
        principals = request["principals"]
        if (key in seen or not proof or any(request[k] != proof[k] for k in
                ("resourceUuid", "volumeUuid", "relativePath", "protected"))
                or type(request["guestOk"]) is not bool or not isinstance(principals, list)
                or len(principals) > 256 or not isinstance(request["fileIdentity"], dict)):
            raise Rejected("RESTORE_SMB_PARENT_CONTRACT")
        seen.add(key)
        for principal in principals:
            if (not isinstance(principal, dict) or set(principal) != {"principalType", "principal"}
                    or principal["principalType"] not in ("LOCAL_USER", "LOCAL_GROUP", "AD_USER", "AD_GROUP")
                    or not isinstance(principal["principal"], str) or not principal["principal"]
                    or len(principal["principal"]) > 255 or "\x00" in principal["principal"]):
                raise Rejected("RESTORE_SMB_PARENT_CONTRACT")
        root = engine.managed / request["volumeUuid"]
        config = {"volumeMountPath": str(root), "relativeSharePath": request["relativePath"],
                  "backingPath": str(root / request["relativePath"]), "filesystemUuid": proof["filesystemUuid"],
                  "guestOk": request["guestOk"], "fileIdentity": request["fileIdentity"], "createDirectory": False}
        if request["protected"]:
            config.update(pathBindingVersion=1, pathIdentity={"filesystemUuid": proof["filesystemUuid"],
                "volumeRootInode": proof["rootInode"], "inode": proof["inode"]})
        row = {"uuid": key, "state": "Ready", "path": config["backingPath"], "config": config, "acls": principals}
        try:
            check = engine.smb_parent_traversal(row, defer_binding=True)
        except (PolicyError, OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
            raise Rejected(getattr(error, "code", "SMB_PARENT_TRAVERSAL_UNAVAILABLE")) from error
        code = check["code"]
        if code in ("SMB_PARENT_TRAVERSAL_DENIED", "SMB_RUNTIME_BINDING_TRAVERSAL_DENIED"):
            raise Rejected(code)
        accounts_pending = False
        for principal in principals:
            if principal["principalType"] == "LOCAL_USER":
                account = subprocess.run(["getent", "--", "passwd", principal["principal"]],
                                         capture_output=True, timeout=3)
                if account.returncode == 2:
                    accounts_pending = True
                elif account.returncode:
                    raise Rejected("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
        result.append({"resourceUuid": key, "code": code, "filesystemUuid": proof["filesystemUuid"],
                       "rootInode": proof["rootInode"], "inode": proof["inode"], "mountId": proof["mountId"],
                       "bindingPending": request["protected"] and key not in engine.registered()["records"],
                       "accountPending": accounts_pending})
    if seen != set(proofs):
        raise Rejected("RESTORE_SMB_PARENT_CONTRACT")
    return result


def observe_restore_directories(requests, volumes):
    from shared_directory_policy import DirectoryPolicies, PolicyError

    if not isinstance(requests, list) or len(requests) > 128:
        raise Rejected("RESTORE_DIRECTORY_CONTRACT")
    probes = []
    for row in requests:
        if not isinstance(row, dict) or set(row) != {"resourceUuid", "volumeUuid", "relativePath"}:
            raise Rejected("RESTORE_DIRECTORY_CONTRACT")
        probes.append({**row, "name": row["resourceUuid"], "protocol": "NFS", "protected": False})
    if not probes:
        return []
    proofs = observe_restore_paths(probes, volumes, include_permissions=True)
    engine = DirectoryPolicies()
    try:
        registry = engine.read()
        seen = set()
        for proof in proofs:
            for key in ("protocol", "name", "protected"):
                proof.pop(key)
            canonical = proof["relativePath"] or "."
            key = (proof["volumeUuid"], canonical)
            if key in seen:
                raise Rejected("RESTORE_DIRECTORY_CONTRACT")
            seen.add(key)
            matching = [(policy_id, row) for policy_id, row in registry.items()
                        if row["volumeuuid"] == key[0] and row["canonicalpath"] == key[1]]
            if len(matching) > 1:
                raise Rejected("RESTORE_DIRECTORY_POLICY_CHANGED")
            if matching:
                policy_id, record = matching[0]
                if (record["uuid"] != policy_id or (record["filesystemuuid"], record["inode"], record["owneruid"],
                        record["ownergid"], record["mode"]) != (proof["filesystemUuid"], proof["inode"],
                        proof["ownerUid"], proof["ownerGid"], proof["mode"])):
                    raise Rejected("RESTORE_DIRECTORY_POLICY_CHANGED")
                proof.update(registryUuid=token(policy_id), registryRevision=record["revision"])
    except (PolicyError, OSError, ValueError, KeyError, TypeError) as error:
        raise Rejected(getattr(error, "code", "RESTORE_DIRECTORY_OBSERVATION_UNAVAILABLE")) from error
    return proofs


def verify_restore_directory_bindings(payload, observation, applied):
    bindings = payload.get("restoreDirectoryBindings", [])
    measured = observation.get("directories", [])
    if not isinstance(bindings, list) or not isinstance(measured, list) or len(bindings) != len(measured):
        raise Rejected("RESTORE_DIRECTORY_CONTRACT")
    from shared_directory_policy import MANAGED

    policy_ids = set()
    adopted = {}
    for binding, actual in zip(bindings, measured):
        if not isinstance(binding, dict) or set(binding) != {"targetUuid", "adopt", "proof"} or type(binding["adopt"]) is not bool:
            raise Rejected("RESTORE_DIRECTORY_CONTRACT")
        target = token(binding["targetUuid"])
        expected = dict(binding["proof"])
        if target in policy_ids:
            raise Rejected("RESTORE_DIRECTORY_CONTRACT")
        policy_ids.add(target)
        if binding["adopt"]:
            if "registryUuid" in expected or "registryRevision" in expected:
                raise Rejected("RESTORE_DIRECTORY_CONTRACT")
            adopted[target] = binding["proof"]
            if applied:
                expected.update(registryUuid=target, registryRevision=1)
        elif expected.get("registryUuid") != target:
            raise Rejected("RESTORE_DIRECTORY_CONTRACT")
        if actual != expected:
            raise Rejected("RESTORE_DIRECTORY_POLICY_CHANGED")
    if adopted:
        used = set()
        commands = payload.get("candidate", {})
        for operation, group in (("nfs export apply", "exports"), ("smb share apply", "shares")):
            for row in commands.get(operation, {}).get(group, []):
                config = row.get("config", {})
                target = config.get("directoryPolicyUuid")
                if target not in adopted:
                    continue
                proof = adopted[target]
                root = str(MANAGED / proof["volumeUuid"])
                backing = str(Path(root) / proof["relativePath"])
                if (config.get("volumeMountPath") != root or config.get("backingPath") != backing
                        or config.get("filesystemUuid") != proof["filesystemUuid"] or config.get("createDirectory") is not False):
                    raise Rejected("RESTORE_DIRECTORY_POLICY_CHANGED")
                used.add(target)
        if used != set(adopted):
            raise Rejected("RESTORE_DIRECTORY_CONTRACT")
    return sorted(policy_ids)


def adopt_restore_directories(payload, engine=None, observe=None):
    from shared_directory_policy import DirectoryPolicies, PolicyError

    engine = engine or DirectoryPolicies()
    observe = observe or observe_restore_volumes
    observation = observe(payload["restoreVolumes"])
    verify_restore_directory_bindings(payload, observation, applied=False)
    for binding in payload["restoreDirectoryBindings"]:
        if not binding["adopt"]:
            continue
        proof = binding["proof"]
        root = engine.managed / proof["volumeUuid"]
        relative = proof["relativePath"] or "."
        path = root / relative
        try:
            current = engine.observe({"config": {"volumeMountPath": str(root), "backingPath": str(path),
                                                 "filesystemUuid": proof["filesystemUuid"]}})
            if current.get("status") != "OBSERVED" or (
                    current.get("canonicalpath"), current.get("filesystemuuid"), current.get("inode"),
                    current.get("owneruid"), current.get("ownergid"), current.get("mode")) != (
                    relative, proof["filesystemUuid"], proof["inode"], proof["ownerUid"], proof["ownerGid"], proof["mode"]):
                raise Rejected("RESTORE_DIRECTORY_POLICY_CHANGED")
            value = {"action": "ADOPT", "changes": {}, "expectedObservation": current["fingerprint"],
                     "units": engine.units(current["path"]),
                     "smbShares": payload.get("before", {}).get("smb share apply", {}).get("shares", []),
                     "policy": {"uuid": binding["targetUuid"], "volumeuuid": proof["volumeUuid"], "canonicalpath": relative,
                                "filesystemuuid": proof["filesystemUuid"], "inode": proof["inode"],
                                "owneruid": proof["ownerUid"], "ownergid": proof["ownerGid"], "mode": proof["mode"],
                                "revision": 1, "operationuuid": payload["operationid"]}}
            # ADOPT writes registry metadata only. The outer transaction owns its before-image and rollback.
            engine.apply(value, engine.snapshot(value))
        except (PolicyError, OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
            raise Rejected(getattr(error, "code", "RESTORE_DIRECTORY_ADOPTION_FAILED")) from error
    return verify_restore_directory_bindings(payload, observe(payload["restoreVolumes"]), applied=True)


def require_restore_mount(root, filesystem):
    mounts = json.loads(checked(["findmnt", "-J", "-M", str(root), "-o", "TARGET,SOURCE,UUID,FSROOT"],
                                timeout=5))["filesystems"]
    if len(mounts) != 1 or mounts[0]["target"] != str(root) or mounts[0]["fsroot"] != "/" or (
            mounts[0]["uuid"], mounts[0]["source"]) != (filesystem["filesystemUuid"], filesystem["mountSource"]):
        raise Rejected("RESTORE_FILE_PATH_IDENTITY_CHANGED")


def verify_restore_path_proofs(payload, observation):
    if observation.get("paths", []) != payload.get("restorePathProofs", []):
        raise Rejected("RESTORE_FILE_PATH_IDENTITY_CHANGED")
    for proof in observation.get("paths", []):
        operation, group = ("nfs export apply", "exports") if proof["protocol"] == "NFS" else ("smb share apply", "shares")
        root = "/srv/ablestack-storage/volumes/" + proof["volumeUuid"]
        backing = root + ("/" + proof["relativePath"] if proof["relativePath"] else "")
        configs = [row.get("config", {}) for row in payload["candidate"].get(operation, {}).get(group, [])
                   if row.get("name") == proof["name"] and row.get("state") not in ("Disabled", "Destroyed", "Error")]
        if not any(config.get("volumeMountPath") == root and config.get("backingPath") == backing
                   and config.get("createDirectory") is False
                   and (config.get("pathBindingVersion") == 1) == proof["protected"]
                   and (not proof["protected"] or config.get("pathIdentity") == {
                       "filesystemUuid": proof["filesystemUuid"], "inode": proof["inode"],
                       "volumeRootInode": proof["rootInode"]}) for config in configs):
            raise Rejected("RESTORE_FILE_PATH_CANDIDATE_MISMATCH")


def nfs_rpc_tcp_registrations():
    registrations = {}
    for line in checked(["rpcinfo", "-p", "127.0.0.1"], timeout=5).decode().splitlines():
        fields = line.split()
        if len(fields) < 4:
            continue
        program, version, transport, port = fields[:4]
        if transport == "tcp" and program.isdecimal() and version.isdecimal() and port.isdecimal() and 1 <= int(port) <= 65535:
            registrations.setdefault(int(port), set()).add((int(program), int(version)))
    return registrations


def observe_nfs_binding(watched_ports=()):
    """Observe managed Ganesha sockets and interfaces without changing the guest."""
    import ipaddress
    import re

    if (len(watched_ports) > 128
            or any(type(port) is not int or not 1 <= port <= 65535 for port in watched_ports)):
        raise Rejected("NFS_BINDING_PORT_INVALID")
    watched = {2049, *watched_ports}
    boot = RuntimeAdapter.restore_boot()
    config_dir = Path("/etc/ganesha/ablestack-storage")
    pid_dir = Path("/run/ablestack-storage/ganesha")
    by_port = {}
    processes = {}
    dual_pids = set()
    for config in sorted(config_dir.glob("*.conf")):
        if len(processes) >= 128 or config.is_symlink() or config.stat().st_size > 4 * 1024 * 1024:
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
        content = config.read_text()
        core = re.search(r"(?ms)^NFS_Core_Param\s*\{(.*?)^\}", content)
        if not core:
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
        port_field = re.search(r"(?m)^\s*NFS_Port\s*=\s*(\d+)\s*;", core[1])
        bind_field = re.search(r'(?m)^\s*Bind_addr\s*=\s*"?([^";\s]+)"?\s*;', core[1])
        versions = re.search(r"(?m)^\s*Protocols\s*=\s*([34, ]+)\s*;", core[1])
        if not port_field or not bind_field or not versions:
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
        port = int(port_field[1])
        address = ipaddress.ip_address(bind_field[1])
        protocol_versions = {version.strip() for version in versions[1].split(",")}
        if protocol_versions not in ({"4"}, {"3", "4"}) or not 1 <= port <= 65535:
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
        pid_file = pid_dir / (config.stem + ".pid")
        if pid_file.is_symlink():
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
        pid = int(pid_file.read_text().strip())
        proc = Path("/proc") / str(pid)
        argv = (proc / "cmdline").read_bytes().decode().rstrip("\0").split("\0")
        if (Path(os.readlink(proc / "exe")).name != "ganesha.nfsd"
                or "-f" not in argv or argv[argv.index("-f") + 1] != str(config) or pid in processes):
            raise Rejected("NFS_BINDING_PROCESS_UNCONFIRMED")
        start = (proc / "stat").read_text().rsplit(")", 1)[1].split()[19]
        processes[pid] = (port, address, start)
        entry = by_port.setdefault(port, {"port": port, "protocolMode": "V4_ONLY", "sockets": []})
        if protocol_versions == {"3", "4"}:
            entry["protocolMode"] = "V3V4_DUAL"
            dual_pids.add(pid)

    rpc_tcp = nfs_rpc_tcp_registrations() if dual_pids else {}
    aux_programs = {100005, 100021, 100011}  # mountd, nlockmgr, rquotad
    registered_aux = {port for port, registrations in rpc_tcp.items()
                      if any(program in aux_programs for program, _ in registrations)}
    if registered_aux.intersection(watched | by_port.keys()):
        raise Rejected("NFS_BINDING_UNEXPECTED_SOCKET")
    auxiliary = set()
    seen = set()
    for family in (4, 6):
        lines = checked(["ss", "-H", "-ltnpe", "-" + str(family)], timeout=5).decode().splitlines()
        for line in lines:
            fields = line.split(maxsplit=5)
            if len(fields) < 5 or fields[0] != "LISTEN":
                continue
            local, _, port_text = fields[3].rpartition(":")
            if not port_text.isdecimal():
                continue
            port = int(port_text)
            owners = set(int(pid) for pid in re.findall(r"\bpid=(\d+)", line))
            if port not in by_port:
                registrations = rpc_tcp.get(port, set())
                if (port not in watched and len(owners) == 1 and owners.issubset(dual_pids)
                        and registrations and {program for program, _ in registrations}.issubset(aux_programs)):
                    auxiliary.add((next(iter(owners)), port))
                    continue
                if (port in watched or port in registered_aux or owners.intersection(processes)
                        or re.search(r"\b(?:ganesha\.nfsd|nfsd)\b", line)):
                    raise Rejected("NFS_BINDING_UNEXPECTED_SOCKET")
                continue
            if len(owners) != 1 or not owners.issubset(processes):
                raise Rejected("NFS_BINDING_PROCESS_UNCONFIRMED")
            pid = next(iter(owners))
            expected_port, expected_address, _ = processes[pid]
            address = ipaddress.ip_address(
                ("0.0.0.0" if family == 4 else "::") if local == "*" else local.strip("[]"))
            if (expected_port != port or address.version != family
                    or address.is_unspecified != expected_address.is_unspecified
                    or not address.is_unspecified and address != expected_address):
                raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
            families = ["IPv" + str(family)]
            if family == 6 and address.is_unspecified:
                v6only = re.search(r"\bv6only:([01])\b", line)
                if not v6only:
                    raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
                if v6only[1] == "0":
                    families.insert(0, "IPv4")
            by_port[port]["sockets"].append({"address": str(address), "families": families})
            seen.add(pid)
    if seen != set(processes):
        raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
    for pid, (_, _, start) in processes.items():
        if (Path("/proc") / str(pid) / "stat").read_text().rsplit(")", 1)[1].split()[19] != start:
            raise Rejected("NFS_BINDING_PROCESS_UNCONFIRMED")

    links = json.loads(checked(["ip", "-j", "address", "show", "scope", "global"], timeout=5))
    interfaces = []
    for link in links:
        for value in link.get("addr_info", []):
            address = ipaddress.ip_address(value["local"])
            interfaces.append({"address": str(address), "interface": link["ifname"], "mac": link["address"],
                               "prefix": value["prefixlen"]})
    listeners = []
    for row in by_port.values():
        sockets = row.pop("sockets")
        wildcard = [ipaddress.ip_address(item["address"]).is_unspecified for item in sockets]
        if not all(wildcard) and any(wildcard):
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE")
        row["mode"] = "SERVICE_WIDE" if all(wildcard) else "DEDICATED"
        row["families"] = sorted({family for socket in sockets for family in socket["families"]})
        row["bindAddresses"] = sorted({socket["address"] for socket in sockets})
        row["addresses"] = sorted({nic["address"] for nic in interfaces
                                   if "IPv" + str(ipaddress.ip_address(nic["address"]).version) in row["families"]
                                   and (row["mode"] == "SERVICE_WIDE" or nic["address"] in row["bindAddresses"])})
        listeners.append(row)
    for pid in dual_pids:
        port = processes[pid][0]
        if (100003, 3) not in rpc_tcp.get(port, set()) or not any(
                owner == pid and (100005, 3) in rpc_tcp[aux_port] for owner, aux_port in auxiliary):
            raise Rejected("NFS_RPC_BINDING_UNCONFIRMED")
    if {port for _, port in auxiliary} != registered_aux:
        raise Rejected("NFS_RPC_BINDING_UNCONFIRMED")
    if dual_pids and nfs_rpc_tcp_registrations() != rpc_tcp:
        raise Rejected("NFS_RPC_BINDING_UNCONFIRMED")
    if RuntimeAdapter.restore_boot() != boot:
        raise Rejected("RESTORE_PLAN_BOOT_CHANGED")
    return {"bootId": boot, "observedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "interfaces": sorted(interfaces, key=lambda nic: (nic["interface"], nic["address"])),
            "listeners": sorted(listeners, key=lambda row: row["port"])}


def require_nfs_restore_binding(expected, stage):
    if not isinstance(expected, dict):
        raise Rejected("NFS_RESTORE_NETWORK_CHANGED")
    try:
        watched = {row["port"] for key in ("beforeListeners", "listeners") for row in expected.get(key, [])}
        watched.update(expected.get("watchPorts", []))
        actual = observe_nfs_binding(watched)
    except (OSError, ValueError, TypeError, KeyError, IndexError, subprocess.SubprocessError) as error:
        raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE") from error
    if actual["bootId"] != expected.get("bootId") or actual["interfaces"] != expected.get("interfaces"):
        raise Rejected("NFS_RESTORE_NETWORK_CHANGED")
    planned = expected.get("listeners")
    if not isinstance(planned, list) or not planned or any(row.get("mode") != "SERVICE_WIDE" for row in planned):
        raise Rejected("NFS_DEDICATED_RESTORE_UNSUPPORTED")
    if actual["listeners"] != expected.get(stage):
        raise Rejected("NFS_RESTORE_BINDING_MISMATCH")
    return actual


def main(argv):
    if argv == ["smb-listeners", "show"]:
        print(json.dumps(SmbListenerProfiles().show()))
        return 0
    if len(argv) == 3 and argv[0] == "smb-listeners" and argv[1] in ("apply", "full"):
        source = Path(argv[2])
        if source.stat().st_size > 4 * 1024 * 1024:
            raise Rejected("PAYLOAD_LIMIT")
        value = load(source)
        profiles = SmbListenerProfiles()
        if argv[1] == "full":
            profiles.refresh(value, share_membership_only=os.environ.get("ABLESTACK_STORAGE_SMB_SHARE_RELOAD") == "1")
        elif os.environ.get("ABLESTACK_STORAGE_CONFIGURATION_TRANSACTION") == "1":
            before = value.pop("listenerBefore", {})
            operation = value.pop("configurationOperationId", None)
            original = value.pop("listenerOriginalNetwork", None)
            profiles.stage(value, before, operation, original)
        else:
            profiles.boot(value)
        print(json.dumps({"success": True, "runtimeReady": True}))
        return 0
    if len(argv) == 3 and argv[:2] == ["ad-domain", "show"]:
        request = load(Path(argv[2]))
        print(json.dumps(ad_domain_status(request.get("instanceUuid"))))
        return 0
    if len(argv) == 3 and argv[:2] == ["ad-domain", "join"]:
        try:
            result = AdDomainJoin().run(load(Path(argv[2])))
        except (Rejected, BlockingIOError) as error:
            result = {"success": False, "membership": "UNCHANGED", "serviceApply": "NOT_APPLIED",
                      "phase": "VALIDATING", "state": "REJECTED", "rollback": "NOT_NEEDED",
                      "failureCode": getattr(error, "code", "CONFIGURATION_BUSY")}
        print(json.dumps(result))
        if not result["success"]:
            print(result.get("failureCode", "AD_SMB_APPLY_FAILED"), file=sys.stderr)
        return 0 if result["success"] else 1
    if len(argv)==3 and argv[0]=="smb-names" and argv[1] in ("preview","observe"):
        try:
            from smb_service_names import ServiceNames
            source=Path(argv[2])
            if source.stat().st_size>262144:raise Rejected("PAYLOAD_LIMIT")
            engine=ServiceNames("/run/ablestack-storage/smb-names-readonly")
            request=load(source)
            print(json.dumps(engine.preview(request) if argv[1]=="preview" else engine.observe(request)))
            return 0
        except Exception as error:
            code=getattr(error,"code","SMB_NAME_OBSERVATION_UNAVAILABLE")
            print(json.dumps({"code":code if str(code).startswith("SMB_NAME_") else "SMB_NAME_OBSERVATION_UNAVAILABLE"}))
            return 1
    if argv[:2] == ["capability", "show"]:
        try:
            from shared_directory_policy import SMB_PARENT_INHERITANCE_VERSION, inheritance_protection_version
            inheritance_version=SMB_PARENT_INHERITANCE_VERSION
            inheritance_protection=inheritance_protection_version()
            ad_domain_protection=inheritance_protection_version(minimum=6)
        except ImportError:
            inheritance_version=inheritance_protection=ad_domain_protection=0
        except TypeError:
            ad_domain_protection=0
        from ganesha_posix_acl import capability as nfs_acl_capability
        nfs_acl=nfs_acl_capability()
        from smb_client_access import protected as client_access_protected
        print(json.dumps({"smbAdServiceNamesVersion": 1 if __import__("ctypes.util",fromlist=["find_library"]).find_library("ldap-2.5") and __import__("ctypes.util",fromlist=["find_library"]).find_library("keyutils") else 0, "configurationTransactionVersion": VERSION, "configurationRestoreReceiptsVersion": 1, "configurationPreflightVersion": 1, "smbClientAccessPolicyVersion": 1, "smbClientAccessPolicyProtectionVersion": int(client_access_protected()), "smbClientAccessAddressFamilies": ["IPv4"],
                          "nfsClientPolicyVersion": 1, "nfsClientPolicyPreflightVersion": 1, "bootRecoveryVersion": 1, "bootRecoveryProtectionVersion": __import__("boot_reconcile").protection_version(), "configurationObservationVersion": 1, "smbListenerProfilesVersion": SmbListenerProfiles.VERSION, "nfsPosixIntentVersion": NFS_POSIX_VERSION, "nfsDeferredPosixVersion": 1, "nfsDeferredDirectoryVersion": 1, "smbRuntimeBindingTraversalVersion": 1,
                          "nestedFileSharePathVersion": 1, "nestedFileSharePathProtectionVersion": int(__import__("shared_directory_policy").nested_path_protected()), "smbFileIdentityVersion": 1, "smbFileIdentityProtectionVersion": int(__import__("smb_file_identity").protected()), "smbCreationPolicyVersion": 1, "smbCreationPolicyProtectionVersion": int(__import__("shared_directory_policy").smb_creation_protected()), "sharedDirectoryPolicyVersion": 1, "sharedDirectoryPolicyAclVersion": 1, "directoryAclReceiptsVersion": 1, "nfsPosixAclEnforcementVersion": int(nfs_acl.get("supported", False)), "nfsPosixAcl": nfs_acl, "adDomainTransactionVersion": ad_domain_protection, "smbParentInheritanceVersion": inheritance_version, "smbParentInheritanceProtectionVersion": inheritance_protection, "nfsIdentityMappingVersion": 1, "nfsidentitymapping": NfsIdentityMapping().inspect()}))
        return 0
    if argv[:2] == ["nfs-binding", "show"] and len(argv) in (2, 3):
        try:
            ports = []
            if len(argv) == 3:
                source = Path(argv[2])
                if source.stat().st_size > 65536:
                    raise Rejected("PAYLOAD_LIMIT")
                ports = load(source, {}).get("ports", [])
                if not isinstance(ports, list):
                    raise Rejected("NFS_BINDING_PORT_INVALID")
            print(json.dumps(observe_nfs_binding(ports)))
        except (OSError, ValueError, TypeError, KeyError, IndexError, subprocess.SubprocessError) as error:
            raise Rejected("NFS_BINDING_OBSERVATION_UNAVAILABLE") from error
        return 0
    if len(argv) == 3 and argv[:2] == ["restore-volumes", "show"]:
        source = Path(argv[2])
        if source.stat().st_size > 65536:
            raise Rejected("PAYLOAD_LIMIT")
        print(json.dumps(observe_restore_volumes(load(source))))
        return 0
    if len(argv) == 3 and argv[:2] == ["preflight", "show"]:
        from configuration_preflight import inspect
        source = Path(argv[2])
        if source.stat().st_size > 256 * 1024:
            raise Rejected("PAYLOAD_LIMIT")
        print(json.dumps(inspect(load(source))))
        return 0
    if len(argv) != 3 or argv[0] != "operation":
        raise Rejected("INVALID_COMMAND")
    source = Path(argv[2])
    if source.stat().st_size > 4 * 1024 * 1024:
        raise Rejected("PAYLOAD_LIMIT")
    payload = load(source)
    transaction = Transaction()
    result = transaction.show(payload) if argv[1] == "show" else transaction.execute(argv[1], payload)
    print(json.dumps(result, sort_keys=True))
    return 0 if argv[1] == "show" or result.get("state") in ("VERIFIED", "COMMITTED", "ROLLED_BACK") else 1


if __name__ == "__main__":
    try:
        if len(sys.argv) == 5 and sys.argv[1] == "--run":
            run_child(sys.argv[2], sys.argv[3], sys.argv[4])
        else:
            sys.exit(main(sys.argv[1:]))
    except (Rejected, BlockingIOError) as error:
        print(json.dumps({"code": getattr(error, "code", "CONFIGURATION_BUSY")}))
        sys.exit(1)
