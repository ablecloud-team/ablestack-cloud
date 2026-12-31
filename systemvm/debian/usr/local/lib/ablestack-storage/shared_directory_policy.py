# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See NOTICE. Apache License, Version 2.0.
# http://www.apache.org/licenses/LICENSE-2.0
"""One POSIX owner per canonical managed directory. Never creates or formats DATA."""
import contextlib
import hashlib
import json
import os
from pathlib import Path
import pwd
import grp
import re
import stat
import subprocess
import time

VERSION = 1
SMB_PARENT_INHERITANCE_VERSION = 1
REGISTRY = Path("/etc/ablestack-storage/desired-state/directory-policy.json")
MANAGED = Path("/srv/ablestack-storage/volumes")
LIMIT = 1024 * 1024


class PolicyError(Exception):
    def __init__(self, code):
        super().__init__(code)
        self.code = code


def checked(args, **kwargs):
    result = subprocess.run(args, capture_output=True, timeout=kwargs.pop("timeout", 30), **kwargs)
    if result.returncode:
        raise PolicyError("DIRECTORY_RUNTIME_COMMAND_FAILED")
    return result.stdout


def prepare_smb_ad_resolution(payload, netbios_name, config=Path("/etc/samba/smb.conf")):
    """Prepare NSS before applying AD ACLs, without starting the default SMB listener."""
    inactive = ("Disabled", "Destroyed", "Error")
    principals = {(acl.get("principalType"), acl.get("principal"))
                  for row in payload.get("shares", []) if row.get("state") not in inactive
                  for acl in row.get("acls", []) if acl.get("state") not in inactive
                  and acl.get("principalType") in ("AD_USER", "AD_GROUP")}
    if not payload.get("enabled", True) or not principals:
        return
    identity = payload.get("identityDomain") or {}
    domain = str(identity.get("domainName") or "")
    if identity.get("joinState") != "JOINED" or not domain:
        raise PolicyError("SMB_AD_RESOLVER_CONFIG_MISMATCH")

    def command(args, code, timeout=10):
        try:
            result = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
        except (OSError, subprocess.SubprocessError):
            raise PolicyError(code)
        if result.returncode:
            raise PolicyError(code)
        return result.stdout.strip()

    try:
        info = config.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_mode & 0o022 or info.st_size > LIMIT:
            raise PolicyError("SMB_AD_RESOLVER_CONFIG_UNSAFE")
    except OSError:
        raise PolicyError("SMB_AD_RESOLVER_CONFIG_UNSAFE")
    expected = {"security": "ADS", "realm": domain, "netbios name": netbios_name}
    for parameter, value in expected.items():
        observed = command(["testparm", "-s", "--parameter-name=" + parameter, str(config)],
                           "SMB_AD_RESOLVER_CONFIG_MISMATCH")
        if observed.upper() != value.upper():
            raise PolicyError("SMB_AD_RESOLVER_CONFIG_MISMATCH")

    try:
        active = subprocess.run(["systemctl", "is-active", "--quiet", "winbind.service"],
                                capture_output=True, timeout=5).returncode == 0
    except (OSError, subprocess.SubprocessError):
        raise PolicyError("SMB_AD_RESOLVER_UNAVAILABLE")
    if not active:
        command(["systemctl", "start", "winbind.service"], "SMB_AD_RESOLVER_UNAVAILABLE", timeout=20)
    command(["wbinfo", "-t"], "SMB_AD_TRUST_UNAVAILABLE")
    deadline = time.monotonic() + 8
    pending = set(principals)
    while pending:
        for kind, name in list(pending):
            if not isinstance(name, str) or not name:
                raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
            try:
                result = subprocess.run(["getent", "--", "passwd" if kind == "AD_USER" else "group", name],
                                        capture_output=True, text=True, timeout=min(2, max(.1, deadline - time.monotonic())))
            except (OSError, subprocess.SubprocessError):
                continue
            if result.returncode == 0 and result.stdout.strip():
                pending.remove((kind, name))
        if pending:
            if time.monotonic() >= deadline:
                raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
            time.sleep(.2)


ACL_POLICY_VERSION = 1
ACL_FIELDS = ("aclPolicyVersion", "accessAcl", "defaultAcl", "managedEntries", "principalBindings", "ownedacl")


def acl_values(text):
    result = {"ACCESS": [], "DEFAULT": []}
    for line in text.splitlines():
        line = line.split("#", 1)[0].strip()
        if not line:
            continue
        parts = line.split(":")
        scope = "DEFAULT" if parts[0] == "default" else "ACCESS"
        if scope == "DEFAULT":
            parts = parts[1:]
        if len(parts) != 3 or parts[0] not in ("user", "group", "mask", "other"):
            raise PolicyError("DIRECTORY_ACL_INVALID")
        tag, identity, permissions = parts
        if not re.fullmatch(r"[r-][w-][x-]", permissions) or identity and not identity.isdecimal():
            raise PolicyError("DIRECTORY_ACL_INVALID")
        result[scope].append({"tag": tag, "id": identity, "permissions": permissions})
    return result


def acl_text(access, defaults):
    def line(entry, prefix=""):
        return prefix + entry["tag"] + ":" + entry["id"] + ":" + entry["permissions"]
    return "\n".join([line(e) for e in access] + [line(e, "default:") for e in defaults]) + "\n"


def acl_key(entry):
    return entry["tag"], entry["id"]


def acl_permissions(bits):
    return "".join(char if bits & bit else "-" for char, bit in zip("rwx", (4, 2, 1)))


def acl_principal(entry):
    kind, name = entry.get("principalType"), entry.get("principal")
    if kind not in ("UID", "GID", "LOCAL_USER", "LOCAL_GROUP", "AD_USER", "AD_GROUP"):
        raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
    if not isinstance(name, str) or not name or len(name) > 255 or any(ord(c) < 32 for c in name):
        raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
    group = kind in ("GID", "LOCAL_GROUP", "AD_GROUP")
    binding = {"principalType": kind, "principal": name}
    try:
        if kind in ("UID", "GID"):
            if not name.isdecimal():
                raise ValueError()
            identity = int(name)
        else:
            identity = grp.getgrnam(name).gr_gid if group else pwd.getpwnam(name).pw_uid
            if kind.startswith("LOCAL_"):
                database = Path("/etc/group" if group else "/etc/passwd").read_text()
                if not any(line.split(":", 1)[0] == name for line in database.splitlines()):
                    raise ValueError()
            else:
                checked(["wbinfo", "-t"], timeout=10)
                sid = checked(["wbinfo", "--name-to-sid", name], timeout=10).decode().split()[0]
                if not re.fullmatch(r"S-1-[0-9-]+", sid):
                    raise ValueError()
                resolved = int(checked(["wbinfo", "--sid-to-gid" if group else "--sid-to-uid", sid], timeout=10))
                if resolved != identity:
                    raise ValueError()
                binding["sid"] = sid
        if not 0 <= identity <= 4294967294:
            raise ValueError()
    except (KeyError, ValueError, IndexError, OSError):
        raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
    binding.update(tag="group" if group else "user", id=str(identity))
    return binding


def directory_acl_plan(value, observed, previous):
    """Prepare a nonrecursive exact ACL candidate without mutating approval input."""
    import copy
    policy = copy.deepcopy(value["policy"])
    current = acl_values(observed["acl"])
    patch = value.get("aclchanges")
    if value["action"] == "DELETE":
        return policy
    if value["action"] == "ADOPT":
        policy.update(aclPolicyVersion=ACL_POLICY_VERSION, accessAcl=current["ACCESS"],
                      defaultAcl=current["DEFAULT"], managedEntries=[], principalBindings=[])
        return policy
    if not patch and not previous.get("aclPolicyVersion"):
        return policy
    if patch is not None:
        if (not isinstance(patch, dict) or set(patch) - {"version", "entries", "accessMask", "defaultMask"}
                or type(patch.get("version")) is not int or patch["version"] != 1
                or len(json.dumps(patch, ensure_ascii=False, separators=(",", ":")).encode()) > 3072
                or not isinstance(patch.get("entries", []), list) or len(patch.get("entries", [])) > 16
                or (value.get("changes") or {}).get("recursivePermission")):
            raise PolicyError("DIRECTORY_ACL_INVALID")
    patch = patch or {}
    mode = int(policy["mode"], 8)
    access = {acl_key(e): dict(e) for e in current["ACCESS"]}
    defaults = {acl_key(e): dict(e) for e in current["DEFAULT"]}
    access[("user", "")]["permissions"] = acl_permissions((mode >> 6) & 7)
    access[("other", "")]["permissions"] = acl_permissions(mode & 7)
    access[("mask" if ("mask", "") in access else "group", "")]["permissions"] = acl_permissions((mode >> 3) & 7)
    owned = {(e["scope"], e["tag"], e["id"]) for e in previous.get("managedEntries", [])}
    bindings = []
    seen = set()
    for entry in patch.get("entries", []):
        if (not isinstance(entry, dict) or set(entry) - {"action", "scope", "principalType", "principal", "permissions"}
                or entry.get("action") not in ("UPSERT", "REMOVE") or entry.get("scope") not in ("ACCESS", "DEFAULT", "BOTH")):
            raise PolicyError("DIRECTORY_ACL_INVALID")
        binding = acl_principal(entry)
        permissions = entry.get("permissions")
        if entry["action"] == "UPSERT" and not isinstance(permissions, str):
            raise PolicyError("DIRECTORY_ACL_INVALID")
        if permissions is not None and not re.fullmatch(r"[r-][w-][x-]", permissions):
            raise PolicyError("DIRECTORY_ACL_INVALID")
        bindings.append(binding)
        scopes = ("ACCESS", "DEFAULT") if entry["scope"] == "BOTH" else (entry["scope"],)
        key = binding["tag"], binding["id"]
        smb_key = key[0][0] + ":" + key[1]
        for scope in scopes:
            identity = scope, key[0], key[1]
            if identity in seen:
                raise PolicyError("DIRECTORY_ACL_CONFLICT")
            seen.add(identity)
            if smb_key in previous.get("ownedacl", {}):
                if entry["action"] == "REMOVE" or previous["ownedacl"][smb_key] != permissions:
                    raise PolicyError("DIRECTORY_ACL_POLICY_CONFLICT")
                continue
            target = access if scope == "ACCESS" else defaults
            if entry["action"] == "REMOVE":
                if identity not in owned:
                    raise PolicyError("DIRECTORY_ACL_NOT_OWNED")
                target.pop(key, None)
                owned.remove(identity)
            else:
                if scope == "DEFAULT" and not target:
                    target.update({(tag, ""): {"tag": tag, "id": "", "permissions": acl_permissions(bits)}
                                   for tag, bits in (("user", (mode >> 6) & 7), ("group", (mode >> 3) & 7), ("other", mode & 7))})
                target[key] = {"tag": key[0], "id": key[1], "permissions": permissions}
                owned.add(identity)
                target.setdefault(("mask", ""), {"tag": "mask", "id": "", "permissions": acl_permissions((mode >> 3) & 7)})
    for scope, target in (("ACCESS", access), ("DEFAULT", defaults)):
        field = "accessMask" if scope == "ACCESS" else "defaultMask"
        if field in patch:
            mask = patch[field]
            if not isinstance(mask, str) or not re.fullmatch(r"[r-][w-][x-]", mask) or scope == "DEFAULT" and not target:
                raise PolicyError("DIRECTORY_ACL_INVALID")
            if scope == "ACCESS" and mask != acl_permissions((mode >> 3) & 7):
                raise PolicyError("DIRECTORY_ACL_MASK_CONFLICT")
            target[("mask", "")] = {"tag": "mask", "id": "", "permissions": mask}
    def ordered(items):
        return sorted(items.values(), key=lambda e: (("user", "group", "mask", "other").index(e["tag"]), e["id"] != "", int(e["id"] or 0)))
    policy.update(aclPolicyVersion=ACL_POLICY_VERSION, accessAcl=ordered(access), defaultAcl=ordered(defaults),
                  managedEntries=[{"scope": s, "tag": t, "id": i} for s, t, i in sorted(owned)],
                  principalBindings=bindings if value.get("aclchanges") is not None else previous.get("principalBindings", []))
    if "ownedacl" in previous:
        policy["ownedacl"] = dict(previous["ownedacl"])
    approved = value["policy"]
    if value.get("aclchanges") is not None and "principalBindings" in approved and approved["principalBindings"] != bindings:
        raise PolicyError("DIRECTORY_PRINCIPAL_CHANGED")
    return policy


def smb_acl_overlay(entries, before_owned, after_owned, managed, scope, mode):
    """Only verified SMB-owned named entries may change; keep explicit ownership."""
    items = {acl_key(e): dict(e) for e in entries}
    explicit = {(e["tag"], e["id"]) for e in managed if e["scope"] == scope}
    for key in before_owned.keys() - after_owned.keys():
        tag, identity = ("user" if key[0] == "u" else "group"), key[2:]
        if (tag, identity) not in explicit:
            items.pop((tag, identity), None)
    if after_owned and scope == "DEFAULT" and not items:
        for tag, bits in (("user", mode >> 6 & 7), ("group", mode >> 3 & 7), ("other", mode & 7)):
            items[(tag, "")] = {"tag":tag,"id":"","permissions":acl_permissions(bits)}
    for key, permissions in after_owned.items():
        tag, identity = ("user" if key[0] == "u" else "group"), key[2:]
        if (tag, identity) in explicit and items.get((tag, identity), {}).get("permissions") != permissions:
            raise PolicyError("DIRECTORY_ACL_POLICY_CONFLICT")
        items[(tag, identity)] = {"tag":tag,"id":identity,"permissions":permissions}
    if after_owned and ("mask", "") not in items:
        items[("mask","")] = {"tag":"mask","id":"","permissions":acl_permissions(mode >> 3 & 7)}
    return sorted(items.values(), key=lambda e:(("user","group","mask","other").index(e["tag"]),e["id"]!="",int(e["id"] or 0)))



def canonical_hash(path):
    return hashlib.sha256(path.encode("utf-8")).hexdigest()


def fields(value):
    if not isinstance(value, dict) or set(value) - {"ownerUid", "ownerGid", "mode", "recursivePermission"}:
        raise PolicyError("DIRECTORY_POLICY_INVALID")
    result = {}
    for key, item in value.items():
        if key == "mode":
            if not re.fullmatch(r"0?[0-7]{3,4}", str(item)):
                raise PolicyError("DIRECTORY_POLICY_INVALID")
            result[key] = format(int(str(item), 8), "04o")
        elif key == "recursivePermission":
            if not isinstance(item, bool):
                raise PolicyError("DIRECTORY_POLICY_INVALID")
            result[key] = item
        else:
            if isinstance(item, bool) or not isinstance(item, int) or not 0 <= item <= 4294967294:
                raise PolicyError("DIRECTORY_POLICY_INVALID")
            result[key] = item
    return result


class DirectoryPolicies:
    def __init__(self, registry=REGISTRY, managed=MANAGED,
                 desired=Path("/etc/ablestack-storage/desired-state"),
                 configs=Path("/etc/ganesha/ablestack-storage"), refresh=None, protocol_check=None):
        self.registry, self.managed, self.desired, self.configs = map(Path, (registry, managed, desired, configs))
        self.refresh_hook = refresh
        self.protocol_check = protocol_check

    def read(self):
        if not self.registry.exists():
            return {}
        if self.registry.is_symlink() or self.registry.stat().st_size > LIMIT:
            raise PolicyError("DIRECTORY_REGISTRY_INVALID")
        value = json.loads(self.registry.read_text())
        if value.get("version") != VERSION or not isinstance(value.get("policies"), dict):
            raise PolicyError("DIRECTORY_REGISTRY_INVALID")
        return value["policies"]

    def write(self, policies):
        from configuration_transaction import atomic_json
        value = {"version": VERSION, "policies": policies}
        if len(json.dumps(value).encode()) > LIMIT:
            raise PolicyError("DIRECTORY_SNAPSHOT_LIMIT")
        atomic_json(self.registry, value)

    def observe(self, row):
        from configuration_transaction import nfs_posix_observe
        value = nfs_posix_observe(row, self.managed)
        if value["status"] == "OBSERVED":
            config = row["config"]
            mount = Path(config["volumeMountPath"]).resolve()
            backing = Path(config["backingPath"])
            try:
                relative = str(backing.relative_to(Path(config["volumeMountPath"])))
                with self.opened(Path(config["volumeMountPath"]), relative) as descriptor:
                    if not stat.S_ISDIR(os.fstat(descriptor).st_mode):
                        raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
            except (OSError, ValueError):
                raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
            path = backing.resolve()
            info = path.stat()
            fs=checked(["findmnt","-n","-o","UUID,FSTYPE","--mountpoint",str(mount)]).decode().split()
            if len(fs)!=2: raise PolicyError("DIRECTORY_OBSERVATION_UNAVAILABLE")
            value.update(canonicalpath=str(path.relative_to(mount)), path=str(path),
                         volumeuuid=mount.name, filesystemuuid=fs[0],filesystem=fs[1],
                         inode=info.st_ino, acl=checked(["getfacl", "-cpn", str(path)]).decode())
            native = acl_values(value["acl"])
            value.update(accessAcl=native["ACCESS"], defaultAcl=native["DEFAULT"])
        return value

    def inspect(self, rows, targets=None):
        groups = {}
        observed_rows = []
        rows = list(rows) + [{**t, "_policytarget": True} for t in (targets or [])]
        for row in rows:
            try:
                observed = self.observe(row)
            except (PolicyError, OSError) as error:
                observed = {"status": "UNAVAILABLE", "code": getattr(error, "code", "DIRECTORY_OBSERVATION_UNAVAILABLE")}
            if observed["status"] != "OBSERVED":
                key = "unavailable:" + str(row.get("uuid"))
            else:
                key = observed["volumeuuid"] + ":" + observed["canonicalpath"]
            if observed["status"] != "OBSERVED":
                config = row.get("config") or {}
                observed["path"] = config.get("backingPath") or row.get("path")
                if config.get("volumeMountPath"):
                    observed["volumeuuid"] = Path(config["volumeMountPath"]).name
            entry = groups.get(key)
            if entry is None:
                entry = groups[key] = {**observed, "references": []}
                if observed["status"] == "OBSERVED":
                    entry["units"] = self.units(observed["path"])
            elif observed["status"] == "OBSERVED":
                if any(observed.get(k) != entry.get(k) for k in ("filesystemuuid", "inode")):
                    raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
                # The fingerprint includes device, inode, owner/mode and the POSIX ACL.
                if observed.get("fingerprint") != entry.get("fingerprint") or observed.get("acl") != entry.get("acl"):
                    raise PolicyError("DIRECTORY_POLICY_STALE")
            if not row.get("_policytarget"):
                reference = {k: row.get(k) for k in ("uuid", "protocol", "name")}
                reference["relation"] = "EXACT_ALIAS"
                entry["references"].append(reference)
                if observed["status"] == "OBSERVED":
                    observed_rows.append((row, observed))
        for item in groups.values():
            if item.get("status") != "OBSERVED":
                continue
            selected = Path(item["path"])
            known = {r["uuid"] for r in item["references"]}
            for row, actual in observed_rows:
                if actual["volumeuuid"] != item["volumeuuid"] or row.get("uuid") in known:
                    continue
                other = Path(actual["path"])
                if selected.is_relative_to(other) or other.is_relative_to(selected):
                    item["references"].append({**{k: row.get(k) for k in ("uuid", "protocol", "name")},
                                               "relation": "ANCESTOR" if selected.is_relative_to(other) else "DESCENDANT"})

        from ganesha_posix_acl import capability, not_applicable
        capability_cache = {}
        for item in groups.values():
            if item.get("status") != "OBSERVED":
                continue
            units = item.get("units", [])
            if units or any(ref.get("protocol") == "NFS" for ref in item["references"]):
                key = tuple(sorted(unit.get("unit", "") for unit in units))
                if key not in capability_cache:
                    capability_cache[key] = capability(units)
                item["nfsposixacl"] = capability_cache[key]
            else:
                item["nfsposixacl"] = not_applicable()
        registry = self.read()
        for item in groups.values():
            matches = [p for p in registry.values() if p["volumeuuid"] == item.get("volumeuuid")
                       and p["canonicalpath"] == item.get("canonicalpath")]
            if matches:
                item["policy"] = matches[0]
        return list(groups.values())

    def policy_for(self, path):
        path = str(Path(path).resolve())
        matches = [p for p in self.read().values()
                   if str((self.managed / p["volumeuuid"] / p["canonicalpath"]).resolve()) == path]
        if not matches:
            return None
        p = matches[0]
        row = {"config": {"volumeMountPath": str(self.managed / p["volumeuuid"]), "backingPath": path,
                          "filesystemUuid": p["filesystemuuid"]}}
        observed = self.observe(row)
        if observed.get("inode") != p["inode"] or observed.get("filesystemuuid") != p["filesystemuuid"]:
            raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
        if p.get("aclPolicyVersion"):
            native = acl_values(observed["acl"])
            if native["ACCESS"] != p["accessAcl"] or native["DEFAULT"] != p["defaultAcl"]:
                raise PolicyError("DIRECTORY_ACL_DRIFT")
        if (observed["owneruid"], observed["ownergid"], observed["mode"]) != (p["owneruid"], p["ownergid"], p["mode"]):
            raise PolicyError("DIRECTORY_POLICY_DRIFT")
        return p

    @staticmethod
    def mount_info(path, exact=False):
        result=subprocess.run(["findmnt","-J","-M" if exact else "-T",str(path),
                               "-o","TARGET,FSROOT,UUID"],capture_output=True,text=True,timeout=5)
        if result.returncode:
            if exact: return None
            raise PolicyError("DIRECTORY_MOUNT_OBSERVATION_UNAVAILABLE")
        try:
            rows=json.loads(result.stdout)["filesystems"]
            if len(rows)!=1: raise ValueError()
            row=rows[0]
            if not row.get("uuid") or not Path(row["fsroot"]).is_absolute() or ".." in Path(row["fsroot"]).parts:
                raise ValueError()
            row["target"]=str(Path(row["target"]).resolve())
            if exact and Path(row["target"])!=Path(path).resolve(): raise ValueError()
            return row
        except (ValueError,KeyError,TypeError):
            raise PolicyError("DIRECTORY_MOUNT_OBSERVATION_UNAVAILABLE")

    def export_mapping(self, path, mounts, cache):
        """Map a VFS bind alias to a verified managed volume, never by string alone."""
        path=Path(path)
        if path.is_symlink() or not path.is_dir(): return None
        export=path.resolve()
        if export not in cache: cache[export]=self.mount_info(export)
        observed=cache[export]
        alias_stat=export.stat()
        for volume,info,volume_stat in mounts:
            if observed["uuid"]!=info["uuid"] or alias_stat.st_dev!=volume_stat.st_dev:
                continue
            try:
                fs_relative=Path(observed["fsroot"]).relative_to(Path(info["fsroot"]))
                suffix=export.relative_to(Path(observed["target"]))
            except ValueError:
                continue
            physical=(volume/fs_relative/suffix).resolve()
            if not physical.is_relative_to(volume): continue
            try: actual=physical.stat()
            except FileNotFoundError: continue
            if (actual.st_dev,actual.st_ino)!=(alias_stat.st_dev,alias_stat.st_ino):
                continue
            return {"exportpath":str(export),"physicalpath":str(physical),
                    "volumeuuid":volume.name,"filesystemuuid":info["uuid"],
                    "mounttarget":observed["target"],"fsroot":observed["fsroot"],
                    "volumemount":str(volume),"volumefsroot":info["fsroot"],
                    "device":actual.st_dev,"inode":actual.st_ino}
        return None

    def units(self, path):
        canonical=Path(path).resolve()
        files=sorted(self.configs.glob("*.conf"))
        if not files: return []
        root=self.managed.resolve()
        try: relative=canonical.relative_to(root)
        except ValueError: raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
        if not relative.parts: raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
        selected=root/relative.parts[0]
        mounts=[]
        if root.is_dir():
            for volume in sorted(root.iterdir()):
                if volume.is_symlink() or not volume.is_dir(): continue
                info=self.mount_info(volume,exact=True)
                if info: mounts.append((volume.resolve(),info,volume.stat()))
        if not any(volume==selected for volume,_,_ in mounts):
            raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
        result,cache=[],{}
        for file in files:
            if file.is_symlink() or not re.fullmatch(r"[A-Za-z0-9_.-]+",file.stem):
                raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
            text=file.read_text()
            raw_paths=re.findall(r'(?m)^\s*Path\s*=\s*("(?:[^"\\]|\\.)*")\s*;',text)
            mappings=[self.export_mapping(json.loads(raw),mounts,cache) for raw in raw_paths]
            mappings=[entry for entry in mappings if entry]
            if any(entry["volumemount"]==str(selected) and canonical.is_relative_to(Path(entry["physicalpath"]))
                   for entry in mappings):
                result.append({"unit":"ablestack-storage-ganesha@"+file.stem+".service",
                               "config":str(file),"sha256":canonical_hash(text),
                               "paths":[entry["physicalpath"] for entry in mappings],
                               "aliases":mappings,
                               "port":(re.findall(r"NFS_Port\s*=\s*(\d+)",text) or ["2049"])[0]})
        return result

    def unit_ready(self,item):
        if subprocess.run(["systemctl","is-active","--quiet",item["unit"]],capture_output=True,timeout=10).returncode:
            return False
        raw=checked(["systemctl","show","-p","MainPID","--value",item["unit"]],timeout=10).decode().strip()
        if not raw.isdecimal() or int(raw)<1: return False
        try: command=Path("/proc/"+raw+"/cmdline").read_bytes()
        except FileNotFoundError: return False
        if b"ganesha.nfsd" not in command or item["config"].encode() not in command:
            raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
        rows=checked(["ss","-H","-lntp"],timeout=10).decode().splitlines()
        return any(len(row.split())>3 and row.split()[3].endswith(":"+str(item["port"]))
                   and ("pid="+raw+",") in row for row in rows)

    @staticmethod
    def unchanged_nfs_configuration(item):
        path = Path(item["config"])
        try:
            return not path.is_symlink() and canonical_hash(path.read_text()) == item["sha256"]
        except OSError:
            return False

    def restart_units(self,units):
        from configuration_transaction import NfsIdentityMapping, Rejected, load
        desired_path = self.desired / "nfs-export-apply.json"
        if desired_path.is_symlink():
            raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
        try:
            desired = load(desired_path, {})
        except (OSError, ValueError):
            raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
        if not isinstance(desired, dict):
            raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
        identity = NfsIdentityMapping()
        for item in units:
            if not self.unchanged_nfs_configuration(item):
                raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
            checked(["systemctl","restart",item["unit"]],timeout=45)
            deadline=time.monotonic()+20
            while time.monotonic()<deadline:
                if self.unit_ready(item): break
                time.sleep(.2)
            else: raise PolicyError("DIRECTORY_NFS_NOT_READY")
            raw=checked(["systemctl","show","-p","MainPID","--value",item["unit"]],timeout=10).decode().strip()
            if not raw.isdecimal() or int(raw) < 1 or not self.unit_ready(item) or not self.unchanged_nfs_configuration(item):
                raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
            key = Path(item["config"]).stem
            receipt = identity.run / (key + ".pid")
            if receipt.is_symlink(): raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")
            receipt.write_text(raw)
            try:
                identity.publish(key, Path(item["config"]), int(raw), desired)
            except Rejected as error:
                raise PolicyError(error.code)
            current=checked(["systemctl","show","-p","MainPID","--value",item["unit"]],timeout=10).decode().strip()
            if current != raw or not self.unit_ready(item) or not self.unchanged_nfs_configuration(item):
                raise PolicyError("DIRECTORY_NFS_IDENTITY_CHANGED")

    def refresh(self, path):
        units = self.units(path)
        if self.refresh_hook:
            self.refresh_hook(units)
        else:
            self.restart_units(units)

    def requirements(self, rows, path):
        """Resolve existing SMB identities; no authentication/account mutation here."""
        result = {}
        for row in rows:
            config = row.get("config") or {}
            backing = config.get("backingPath") or row.get("path")
            if not backing or str(Path(backing).resolve()) != path or row.get("state") in ("Error", "Disabled", "Destroyed"):
                continue
            for acl in row.get("acls", []):
                if acl.get("state") in ("Error", "Disabled", "Destroyed"):
                    continue
                kind, name = acl.get("principalType"), acl.get("principal")
                try:
                    if kind in ("LOCAL_USER", "AD_USER"):
                        key = ("u", pwd.getpwnam(name).pw_uid)
                    elif kind in ("LOCAL_GROUP", "AD_GROUP"):
                        key = ("g", grp.getgrnam(name).gr_gid)
                    else:
                        raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
                except KeyError:
                    raise PolicyError("DIRECTORY_PRINCIPAL_UNAVAILABLE")
                bits = 5 if acl.get("permission") == "READ_ONLY" else 7
                result[key] = result.get(key, 0) | bits
        return result

    @staticmethod
    def compatible(required, uid, mode):
        for (kind, identity), bits in required.items():
            mask = (mode >> 3) & 7
            if bits & ~mask:
                raise PolicyError("DIRECTORY_ACL_MASK_CONFLICT")

    @contextlib.contextmanager
    def opened(self, mount, relative, expected_inode=None):
        descriptor = os.open(mount, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            root_device = os.fstat(descriptor).st_dev
            def mount_id(fd):
                try:
                    return next(line.split()[1] for line in Path("/proc/self/fdinfo/" + str(fd)).read_text().splitlines()
                                if line.startswith("mnt_id:"))
                except (OSError, StopIteration):
                    raise PolicyError("DIRECTORY_MOUNT_OBSERVATION_UNAVAILABLE")
            root_mount = mount_id(descriptor)
            for part in Path(relative).parts:
                if part in ("", ".", "..") or "/" in part:
                    raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
                child = os.open(part, os.O_RDONLY | os.O_NOFOLLOW, dir_fd=descriptor)
                os.close(descriptor)
                descriptor = child
                if os.fstat(descriptor).st_dev != root_device or mount_id(descriptor) != root_mount:
                    raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
            info = os.fstat(descriptor)
            if expected_inode is not None and info.st_ino != expected_inode:
                raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
            yield descriptor
        finally:
            os.close(descriptor)

    def prepare(self, value):
        policy = dict(value["policy"])
        self.smb_publication = []
        self.smb_readiness_report = None
        change = fields(value.get("changes") or {})
        row = {"config": {"volumeMountPath": str(self.managed / policy["volumeuuid"]),
                          "backingPath": str(self.managed / policy["volumeuuid"] / policy["canonicalpath"]),
                          "filesystemUuid": policy["filesystemuuid"]}}
        observed = self.observe(row)
        if observed["status"] != "OBSERVED" or observed.get("fingerprint") != value.get("expectedObservation"):
            raise PolicyError("DIRECTORY_POLICY_STALE")
        if observed["inode"] != policy["inode"]:
            raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
        previous = self.read()
        same = [p for p in previous.values() if p["volumeuuid"] == policy["volumeuuid"] and p["canonicalpath"] == policy["canonicalpath"]]
        if value["action"] == "ADOPT":
            if same:
                raise PolicyError("DIRECTORY_POLICY_CONFLICT")
            if change or (policy["owneruid"], policy["ownergid"], policy["mode"]) != (
                    observed["owneruid"], observed["ownergid"], observed["mode"]):
                raise PolicyError("DIRECTORY_POLICY_INVALID")
        elif value["action"] == "DELETE":
            existing = previous.get(policy["uuid"])
            if not existing or existing["revision"] != value.get("expectedPolicyRevision"):
                raise PolicyError("DIRECTORY_POLICY_STALE")
            if value.get("references") or change or value.get("aclchanges"):
                raise PolicyError("DIRECTORY_POLICY_IN_USE")
            if any(existing.get(k) != policy.get(k) for k in ("volumeuuid", "canonicalpath", "filesystemuuid", "inode")):
                raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
        elif value["action"] == "UPDATE":
            existing = previous.get(policy["uuid"])
            if not existing or existing["revision"] != value.get("expectedPolicyRevision") or policy["revision"] != existing["revision"] + 1:
                raise PolicyError("DIRECTORY_POLICY_STALE")
            if any(existing.get(k)!=policy.get(k) for k in ("volumeuuid","canonicalpath","filesystemuuid","inode")):
                raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
            if int(policy["mode"],8) & 0o2000 and not int(observed["mode"],8) & 0o2000:
                for row in value.get("smbShares",[]):
                    config=row.get("config") or {}
                    if row.get("state") in ("Disabled", "Destroyed", "Error"):
                        continue
                    if str(Path(config.get("backingPath") or row.get("path") or "/").resolve()) == observed["path"]:
                        inheritance_conflict(config,policy["mode"])
                        publication = smb_publication_state(row, self.desired / "smb-share-apply.json")
                        self.smb_publication.append({k: publication[k] for k in ("name", "uuid", "state", "listeners")})
                        for actual in publication["runtime"]:
                            inheritance_conflict(actual,policy["mode"])
            self.compatible(self.requirements(value.get("smbShares", []), observed["path"]),
                            policy["owneruid"], int(policy["mode"], 8))
        else:
            raise PolicyError("DIRECTORY_POLICY_INVALID")
        expected=(change.get("ownerUid",observed["owneruid"]), change.get("ownerGid",observed["ownergid"]),
                  change.get("mode",observed["mode"]))
        if (policy["owneruid"],policy["ownergid"],policy["mode"]) != expected:
            raise PolicyError("DIRECTORY_POLICY_INVALID")
        if any((r.get("config") or {}).get("fileIdentity", {}).get("mode") == "FIXED" for r in value.get("smbShares", [])):
            from smb_file_identity import validate_directory_change
            validate_directory_change(value)
        units = self.units(observed["path"])
        if value.get("units") != units:
            raise PolicyError("DIRECTORY_POLICY_STALE")
        if value["action"]=="UPDATE":
            self.verify_protocols(value)
        else:
            self.nfs_acl_report = self.nfs_acl_support(value)
        policy = directory_acl_plan(value, observed, previous.get(policy["uuid"], {}))
        return policy, observed, change

    def snapshot(self, value):
        original=value
        policy, observed, change = self.prepare(value)
        root = Path(observed["path"])
        paths = [root]
        if change.get("recursivePermission"):
            # Caller admission also requires a drained endpoint set.
            for parent, directories, files in os.walk(root, followlinks=False):
                for name in directories + files:
                    p = Path(parent) / name
                    if p.is_symlink() or p.stat().st_dev != root.stat().st_dev:
                        raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
                    paths.append(p)
                if len(paths) > 2048:
                    raise PolicyError("DIRECTORY_SNAPSHOT_LIMIT")
        entries, seen = [], set()
        mount = self.managed / policy["volumeuuid"]
        for path in sorted(paths,key=lambda p:str(p.relative_to(mount))):
            info = path.lstat()
            if (info.st_dev, info.st_ino) in seen:
                continue
            seen.add((info.st_dev, info.st_ino))
            relative = str(path.relative_to(mount))
            with self.opened(mount, relative, info.st_ino) as fd:
                acl = checked(["getfacl", "-cpn", "/proc/self/fd/" + str(fd)], pass_fds=(fd,)).decode()
                entries.append({"relative": relative, "inode": info.st_ino, "uid": info.st_uid, "gid": info.st_gid,
                                "mode": stat.S_IMODE(info.st_mode), "acl": acl})
            if len(json.dumps(entries).encode()) > LIMIT:
                raise PolicyError("DIRECTORY_SNAPSHOT_LIMIT")
        value = {"policy": policy, "entries": entries, "registry": self.read(),
                 "registryExisted": self.registry.exists(), "action": value["action"]}
        if len(json.dumps(value).encode()) > LIMIT:
            raise PolicyError("DIRECTORY_SNAPSHOT_LIMIT")
        value["smbpublication"] = self.smb_publication
        if self.smb_readiness_report is not None:
            value["smbreadiness"] = self.smb_readiness_report
        value["treefingerprint"]=canonical_hash(json.dumps(entries,sort_keys=True))
        if value.get("action")=="UPDATE" and value.get("policy") and value["entries"]:
            expected=original.get("expectedTreeFingerprint") if original else None
            if expected and expected!=value["treefingerprint"]:
                raise PolicyError("DIRECTORY_POLICY_STALE")
        if len(json.dumps(value).encode())>LIMIT:
            raise PolicyError("DIRECTORY_SNAPSHOT_LIMIT")
        return value

    @staticmethod
    def acl_impact(value,before):
        changes=value.get("changes",{})
        rows=[]
        if "mode" not in changes and not changes.get("recursivePermission"):
            return {"changes":[],"count":0,"truncated":False}
        target=int(value["policy"]["mode"],8)
        def perms(bits):
            return "".join(c if bits & n else "-" for c,n in zip("rwx",(4,2,1)))
        for entry in before["entries"]:
            old_mask=(entry["mode"]>>3)&7;new_mask=(target>>3)&7
            for line in entry["acl"].splitlines():
                raw=line.split("#",1)[0].strip().split(":")
                if len(raw)!=3 or raw[0] not in ("user","group") or not raw[1]:
                    continue
                bits=sum(n for c,n in zip(raw[2],(4,2,1)) if c!="-")
                if bits&old_mask != bits&new_mask:
                    rows.append({"path":entry["relative"],"principal":raw[0]+":"+raw[1],
                                 "before":perms(bits&old_mask),"after":perms(bits&new_mask)})
        return {"changes":rows[:40],"count":len(rows),"truncated":len(rows)>40}

    def apply(self, value, before, checkpoint=lambda count: None):
        policy, observed, change = self.prepare(value)
        if change.get("recursivePermission"):
            change={**change,"ownerUid":policy["owneruid"],"ownerGid":policy["ownergid"],"mode":policy["mode"]}
        mount = self.managed / policy["volumeuuid"]
        if value["action"] == "UPDATE":
            for index, entry in enumerate(before["entries"]):
                with self.opened(mount, entry["relative"], entry["inode"]) as fd:
                    current=os.fstat(fd)
                    acl=checked(["getfacl","-cpn","/proc/self/fd/"+str(fd)],pass_fds=(fd,)).decode()
                    if (current.st_uid,current.st_gid,stat.S_IMODE(current.st_mode),acl) != (entry["uid"],entry["gid"],entry["mode"],entry["acl"]):
                        raise PolicyError("DIRECTORY_POLICY_STALE")
                    target_uid=policy["owneruid"] if "ownerUid" in change else entry["uid"]
                    target_gid=policy["ownergid"] if "ownerGid" in change else entry["gid"]
                    target_mode=int(policy["mode"],8) if "mode" in change else entry["mode"]
                    if (target_uid,target_gid,target_mode)==(current.st_uid,current.st_gid,stat.S_IMODE(current.st_mode)) and not value.get("aclchanges"):
                        continue
                    checkpoint(index+1)  # durable intent precedes each owned mutation
                    if (target_uid,target_gid)!=(current.st_uid,current.st_gid):
                        os.fchown(fd,target_uid,target_gid)
                    os.fchmod(fd,target_mode)
                    if value.get("aclchanges"):
                        checked(["setfacl", "-k", "/proc/self/fd/" + str(fd)], pass_fds=(fd,))
                        checked(["setfacl", "-n", "--set-file=-", "/proc/self/fd/" + str(fd)],
                                input=acl_text(policy["accessAcl"], policy["defaultAcl"]).encode(), pass_fds=(fd,))
        policies = self.read()
        if value["action"] == "DELETE":
            policies.pop(policy["uuid"], None)
            self.write(policies)
            self.verify(value, before)
            return
        policies[policy["uuid"]] = {**policies.get(policy["uuid"],{}),**policy}
        self.write(policies)
        if value["action"] == "UPDATE":
            self.refresh(observed["path"])
        self.verify(value,before)

    def nfs_acl_support(self, value):
        from ganesha_posix_acl import capability, not_applicable
        units = value.get("units", [])
        relevant = bool(units) or any(ref.get("protocol") == "NFS" for ref in value.get("references", []))
        report = capability(units) if relevant else not_applicable()
        policy = value.get("policy", {})
        acl = policy.get("defaultAcl") or any(entry.get("id") for entry in policy.get("accessAcl", []))
        required = relevant and value.get("action") == "UPDATE" and (value.get("aclchanges") is not None or acl)
        if required and not report.get("supported"):
            raise PolicyError(report["code"])
        if value.get("expectedNfsAclFingerprint") and value["expectedNfsAclFingerprint"] != report.get("fingerprint"):
            raise PolicyError("DIRECTORY_POLICY_STALE")
        return report

    def require_nfs_export_acl(self, exports):
        """A future NFS listener must not expose a policy through an unverified VFS."""
        from ganesha_posix_acl import capability
        for policy in self.read().values():
            if not policy.get("aclPolicyVersion") or not (policy.get("defaultAcl") or any(e.get("id") for e in policy.get("accessAcl", []))):
                continue
            path = self.managed / policy["volumeuuid"] / policy["canonicalpath"]
            for export in exports:
                config = export.get("config") or {}
                backing = config.get("backingPath")
                if export.get("state") in ("Disabled", "Destroyed", "Error") or not backing:
                    continue
                if path.is_relative_to(Path(backing)):
                    report = capability()
                    if not report.get("supported"):
                        raise PolicyError(report["code"])
                    break

    @staticmethod
    def smb_readiness_identity(report):
        # Gson omits optional object nulls. Preserve every actual identity value.
        if not isinstance(report, dict) or report.get("mode") != "MANAGED":
            return report
        return {**report, "listeners": [
            {key: value for key, value in row.items()
             if key not in ("coveredBy", "pid") or value is not None}
            for row in report.get("listeners", [])]}

    def smb_readiness(self, expected=None, instance=None):
        from configuration_transaction import SmbListenerProfiles, Rejected
        reader = SmbListenerProfiles()
        try:
            desired = json.loads((self.desired / "smb-share-apply.json").read_text())
            if instance is not None and desired.get("instanceUuid") != instance:
                raise PolicyError("SMB_LEGACY_IDENTITY_UNCONFIRMED")
            if reader.manifest.is_symlink():
                raise PolicyError("SMB_PROFILE_IDENTITY_CHANGED")
            if reader.manifest.exists() or reader.namespace or reader.normalized(desired):
                listeners = reader.show().get("listeners", [])
                if not listeners or any(row.get("state") not in ("READY", "COVERED") for row in listeners):
                    raise PolicyError("DIRECTORY_SMB_NOT_READY")
                report = {"status":"READY", "mode":"MANAGED", "instanceUuid":desired.get("instanceUuid"),
                          "listeners":sorted(listeners, key=lambda row: str(row.get("id")))}
            else:
                proof = reader.implicit_legacy(desired, instance)
                if not proof:
                    raise PolicyError("DIRECTORY_SMB_NOT_READY")
                reader.verify_implicit_legacy(proof)
                report = {"status":"READY", "mode":"IMPLICIT_LEGACY", "proof":proof}
        except Rejected as error:
            raise PolicyError(error.code) from error
        report = self.smb_readiness_identity(report)
        if expected is not None and self.smb_readiness_identity(expected) != report:
            raise PolicyError("DIRECTORY_SMB_IDENTITY_CHANGED")
        return report

    def verify_protocols(self,value):
        self.nfs_acl_report = self.nfs_acl_support(value)
        if self.protocol_check:
            self.protocol_check(value)
            return
        for unit in value.get("units",[]):
            if not self.unit_ready(unit): raise PolicyError("DIRECTORY_NFS_NOT_READY")
        policy=value["policy"]
        path=str(self.managed/policy["volumeuuid"]/policy["canonicalpath"])
        try: nfs=json.loads((self.desired/"nfs-export-apply.json").read_text())
        except FileNotFoundError: nfs={}
        nfs_expected=nfs.get("enabled",True) and any(
            str(Path((r.get("config") or {}).get("backingPath") or r.get("path") or "/").resolve())==path
            and r.get("state") not in ("Error","Disabled","Destroyed") and r.get("acls")
            for r in nfs.get("exports",[]))
        if nfs_expected and not value.get("units"):
            raise PolicyError("DIRECTORY_NFS_NOT_READY")
        policy=value["policy"]
        path=str(self.managed/policy["volumeuuid"]/policy["canonicalpath"])
        smb=any(str(Path((r.get("config") or {}).get("backingPath") or r.get("path") or "/").resolve())==path
                and r.get("state") not in ("Error","Disabled","Destroyed") for r in value.get("smbShares",[]))
        try: smb_desired=json.loads((self.desired/"smb-share-apply.json").read_text())
        except FileNotFoundError: smb_desired={}
        self.smb_readiness_report = {"status":"READY", "mode":"NOT_APPLICABLE"}
        if smb and smb_desired.get("enabled",True):
            self.smb_readiness_report = self.smb_readiness(
                value.get("expectedSmbReadiness"), value.get("instanceUuid"))
        elif value.get("expectedSmbReadiness") not in (None, self.smb_readiness_report):
            raise PolicyError("DIRECTORY_SMB_IDENTITY_CHANGED")

    def verify(self, value, before=None):
        self.verify_protocols(value)
        policy = value["policy"]
        saved = self.read().get(policy["uuid"])
        if value["action"] == "DELETE":
            if saved is not None:
                raise PolicyError("DIRECTORY_POLICY_VERIFY_FAILED")
            if before is not None:
                for entry in before["entries"]:
                    with self.opened(self.managed / policy["volumeuuid"], entry["relative"], entry["inode"]) as fd:
                        actual = checked(["getfacl", "-cpn", "/proc/self/fd/" + str(fd)], pass_fds=(fd,)).decode()
                        if actual != entry["acl"]:
                            raise PolicyError("DIRECTORY_POLICY_VERIFY_FAILED")
            return
        if saved and saved.get("aclPolicyVersion"):
            native = acl_values(checked(["getfacl", "-cpn", str(self.managed / policy["volumeuuid"] / policy["canonicalpath"])]).decode())
            if native["ACCESS"] != saved["accessAcl"] or native["DEFAULT"] != saved["defaultAcl"]:
                raise PolicyError("DIRECTORY_ACL_VERIFY_FAILED")
        if not saved or any(saved.get(k)!=v for k,v in policy.items()):
            raise PolicyError("DIRECTORY_POLICY_VERIFY_FAILED")
        observed = self.observe({"config": {"volumeMountPath": str(self.managed / policy["volumeuuid"]),
                                 "backingPath": str(self.managed / policy["volumeuuid"] / policy["canonicalpath"]),
                                 "filesystemUuid": policy["filesystemuuid"]}})
        if (observed.get("inode"), observed.get("owneruid"), observed.get("ownergid"), observed.get("mode")) != (
                policy["inode"], policy["owneruid"], policy["ownergid"], policy["mode"]):
            raise PolicyError("DIRECTORY_POLICY_VERIFY_FAILED")
        if before is not None:
            change=value.get("changes",{})
            if change.get("recursivePermission"):
                change={**change,"ownerUid":policy["owneruid"],"ownerGid":policy["ownergid"],"mode":policy["mode"]}
            for item in before["entries"]:
                with self.opened(self.managed/policy["volumeuuid"],item["relative"],item["inode"]) as fd:
                    info=os.fstat(fd)
                    expected=(policy["owneruid"] if "ownerUid" in change else item["uid"],
                              policy["ownergid"] if "ownerGid" in change else item["gid"],
                              int(policy["mode"],8) if "mode" in change else item["mode"])
                    if (info.st_uid,info.st_gid,stat.S_IMODE(info.st_mode))!=expected:
                        raise PolicyError("DIRECTORY_POLICY_VERIFY_FAILED")

            if (value.get("changes") or {}).get("recursivePermission"):
                actual=set()
                root=self.managed/policy["volumeuuid"]/policy["canonicalpath"]
                for parent,dirs,files in os.walk(root,followlinks=False):
                    for item in [Path(parent)]+[Path(parent)/n for n in dirs+files]:
                        if item.is_symlink(): raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
                        actual.add(item.stat().st_ino)
                if actual!={entry["inode"] for entry in before["entries"]}:
                    raise PolicyError("DIRECTORY_TREE_CHANGED")

    def restore(self, before, changed_count=0):
        policy = before["policy"]
        mount = self.managed / policy["volumeuuid"]
        for entry in reversed(before["entries"][:changed_count]):
            with self.opened(mount, entry["relative"], entry["inode"]) as fd:
                os.fchown(fd, entry["uid"], entry["gid"])
                checked(["setfacl", "-k", "/proc/self/fd/" + str(fd)],pass_fds=(fd,))
                checked(["setfacl", "--set-file=-", "/proc/self/fd/" + str(fd)],
                        input=entry["acl"].encode(), pass_fds=(fd,))
                os.fchmod(fd, entry["mode"])
        if before.get("registryExisted",True):
            self.write(before["registry"])
        else:
            with contextlib.suppress(FileNotFoundError):
                self.registry.unlink()
        if changed_count:
            self.refresh(str(mount / policy["canonicalpath"]))
        self.verify_restored(before)

    def verify_restored(self, before):
        if before.get("smbreadiness", {}).get("mode") in ("IMPLICIT_LEGACY", "MANAGED"):
            expected = before["smbreadiness"]
            instance = expected.get("instanceUuid") or expected.get("proof", {}).get("instanceUuid")
            self.smb_readiness(expected, instance)
        if self.read() != before["registry"]:
            raise PolicyError("DIRECTORY_POLICY_RESTORE_FAILED")
        mount = self.managed / before["policy"]["volumeuuid"]
        for entry in before["entries"]:
            with self.opened(mount, entry["relative"], entry["inode"]) as fd:
                info = os.fstat(fd)
                acl = checked(["getfacl", "-cpn", "/proc/self/fd/" + str(fd)], pass_fds=(fd,)).decode()
                if (info.st_uid, info.st_gid, stat.S_IMODE(info.st_mode), acl) != (
                        entry["uid"], entry["gid"], entry["mode"], entry["acl"]):
                    raise PolicyError("DIRECTORY_POLICY_RESTORE_FAILED")



    def protected(self, path, smb=None):
        policy=self.policy_for(path)
        if policy: return policy
        try:
            nfs=json.loads((self.desired/"nfs-export-apply.json").read_text())
        except FileNotFoundError:
            return None
        def paths(rows):
            return {str(Path((r.get("config") or {}).get("backingPath") or r.get("path")).resolve())
                    for r in rows if (r.get("config") or {}).get("backingPath") or r.get("path")}
        if str(Path(path).resolve()) not in paths(nfs.get("exports",[])):
            return None
        if smb is None:
            try: smb=json.loads((self.desired/"smb-share-apply.json").read_text())
            except FileNotFoundError: smb={}
        return {"legacy":True} if str(Path(path).resolve()) in paths(smb.get("shares",[])) else None

    def refresh_many(self, paths):
        if self.refresh_hook:
            units={u["unit"]:u for path in paths for u in self.units(path)}
            self.refresh_hook(list(units.values()))
            return
        units={u["unit"]:u for path in paths for u in self.units(path)}
        self.restart_units(list(units.values()))

    def smb_acl_receipts(self, snapshot, before_rows, after_rows):
        import base64
        raw = snapshot.get("files", {}).get(str(self.registry))
        previous = json.loads(base64.b64decode(raw["content"]))["policies"] if raw else {}
        current = self.read()
        result = []
        for uuid, prior in previous.items():
            if not prior.get("aclPolicyVersion"):
                continue
            path = str(self.managed / prior["volumeuuid"] / prior["canonicalpath"])
            relevant = lambda rows:any(str(Path((r.get("config") or {}).get("backingPath") or r.get("path") or "").resolve()) == path for r in rows)
            if not relevant(before_rows + after_rows):
                continue
            saved = current.get(uuid)
            if not saved:
                raise PolicyError("DIRECTORY_ACL_RECEIPT_MISSING")
            keys = ("uuid","volumeuuid","canonicalpath","filesystemuuid","inode","revision","owneruid","ownergid","mode",
                    "aclPolicyVersion","managedEntries","principalBindings")
            if any(saved.get(k) != prior.get(k) for k in keys):
                raise PolicyError("DIRECTORY_ACL_IDENTITY_CHANGED")
            owned = lambda rows:{k+":"+str(i):acl_permissions(v) for (k,i),v in self.requirements(rows,path).items()}
            old, desired = prior.get("ownedacl", {}), saved.get("ownedacl", {})
            if old != owned(before_rows) or desired != owned(after_rows):
                raise PolicyError("DIRECTORY_ACL_OWNERSHIP_CHANGED")
            mount = self.managed / prior["volumeuuid"]
            fs = checked(["findmnt","-n","-o","UUID","--mountpoint",str(mount)]).decode().strip()
            if fs != prior["filesystemuuid"]:
                raise PolicyError("DIRECTORY_IDENTITY_CHANGED")
            with self.opened(mount, prior["canonicalpath"], prior["inode"]) as fd:
                info=os.fstat(fd)
                if (info.st_uid, info.st_gid, stat.S_IMODE(info.st_mode)) != (prior["owneruid"],prior["ownergid"],int(prior["mode"],8)):
                    raise PolicyError("DIRECTORY_POLICY_DRIFT")
                actual = acl_values(checked(["getfacl","-cpn","/proc/self/fd/"+str(fd)],pass_fds=(fd,)).decode())
            baseline = snapshot.get("metadata", {}).get(path)
            if not baseline or acl_values(baseline["acl"]) != {"ACCESS":prior["accessAcl"],"DEFAULT":prior["defaultAcl"]}:
                raise PolicyError("DIRECTORY_ACL_DRIFT")
            for scope, field in (("ACCESS","accessAcl"),("DEFAULT","defaultAcl")):
                expected=smb_acl_overlay(prior[field],old,desired,prior.get("managedEntries",[]),scope,int(prior["mode"],8))
                if expected != actual[scope] or actual[scope] != saved[field]:
                    raise PolicyError("DIRECTORY_ACL_VERIFY_FAILED")
            result.append({"before":prior,"after":saved})
        return result

    def apply_acl_batch(self, rows, paths):
        plans=[]
        # A last-share deletion still owns the ACL it must remove. Unchanged
        # policies remain no-ops; never leave an orphaned SMB-owned permission.
        paths=set(paths)
        paths.update(str(self.managed/p["volumeuuid"]/p["canonicalpath"])
                     for p in self.read().values() if p.get("ownedacl"))
        for path in sorted(paths):
            policy=self.policy_for(path)
            if not policy: continue
            required=self.requirements(rows,path)
            self.compatible(required,policy["owneruid"],int(policy["mode"],8))
            acl=checked(["getfacl","-cpn",path]).decode()
            current,defaults={},{}
            for line in acl.splitlines():
                if line.startswith(("user:","group:","default:user:","default:group:")):
                    raw=line.split("\t",1)[0].split("#",1)[0].strip()
                    parts=raw.split(":")
                    if len(parts)==3 and parts[1]:current[parts[0][0]+":"+parts[1]]=parts[2]
                    if len(parts)==4 and parts[2]:defaults[parts[1][0]+":"+parts[2]]=parts[3]
            old=policy.get("ownedacl",{})
            if policy.get("aclPolicyVersion"):
                managed = {(e["scope"], e["tag"], e["id"]) for e in policy.get("managedEntries", [])}
                for (kind, identity), bits in required.items():
                    tag = "user" if kind == "u" else "group"
                    for scope, entries in (("ACCESS", policy["accessAcl"]), ("DEFAULT", policy["defaultAcl"])):
                        if (scope, tag, str(identity)) in managed:
                            actual = next(e["permissions"] for e in entries if e["tag"] == tag and e["id"] == str(identity))
                            if actual != acl_permissions(bits):
                                raise PolicyError("DIRECTORY_ACL_POLICY_CONFLICT")
            for key,bits in old.items():
                if key not in current or current[key]!=bits or defaults.get(key)!=bits:
                    raise PolicyError("DIRECTORY_ACL_DRIFT")
            mask=(int(policy["mode"],8)>>3)&7
            default_mask=next((line.split(":")[-1] for line in acl.splitlines() if line.startswith("default:mask:")),None)
            def bits(text): return sum(v for c,v in zip(text,(4,2,1)) if c!="-")
            if default_mask is not None and any(n & ~bits(default_mask) for n in required.values()):
                raise PolicyError("DIRECTORY_ACL_MASK_CONFLICT")
            plans.append((path,policy,required,old,default_mask,mask))
        updated=self.read()
        changed=[]
        for path,policy,required,old,default_mask,mask in plans:
            mount=self.managed/policy["volumeuuid"]
            with self.opened(mount,policy["canonicalpath"],policy["inode"]) as fd:
                target="/proc/self/fd/"+str(fd)
                desired={kind+":"+str(identity):("r" if n&4 else "-")+("w" if n&2 else "-")+("x" if n&1 else "-") for (kind,identity),n in required.items()}
                if old==desired:
                    continue  # render/boot with the same ACL does not mutate POSIX
                explicit={(e["scope"], e["tag"][0]+":"+e["id"]) for e in policy.get("managedEntries", [])}
                for key in old.keys()-desired.keys():
                    if ("ACCESS", key) not in explicit:
                        checked(["setfacl","-n","-x",key,target],pass_fds=(fd,))
                    if ("DEFAULT", key) not in explicit:
                        checked(["setfacl","-n","-d","-x",key,target],pass_fds=(fd,))
                for key,value in desired.items():
                    checked(["setfacl","-n","-m",key+":"+value,target],pass_fds=(fd,))
                    opts=key+":"+value
                    if default_mask is None:
                        perms=("r" if mask&4 else "-")+("w" if mask&2 else "-")+("x" if mask&1 else "-")
                        opts+=",m::"+perms
                    checked(["setfacl","-n","-d","-m",opts,target],pass_fds=(fd,))
                if stat.S_IMODE(os.fstat(fd).st_mode)!=int(policy["mode"],8):
                    raise PolicyError("DIRECTORY_POLICY_DRIFT")
            updated[policy["uuid"]]={**updated[policy["uuid"]],"ownedacl":desired}
            if policy.get("aclPolicyVersion"):
                native = acl_values(checked(["getfacl", "-cpn", path]).decode())
                updated[policy["uuid"]].update(accessAcl=native["ACCESS"], defaultAcl=native["DEFAULT"])
            if old!=desired: changed.append(path)
        if changed: self.write(updated)
        self.refresh_many(changed)
        return len(plans)

def policy_for(path):
    return DirectoryPolicies().policy_for(path)


def main():
    import sys
    if len(sys.argv)!=3 or sys.argv[1] not in ("inspect","preview"):
        raise PolicyError("DIRECTORY_COMMAND_INVALID")
    source=Path(sys.argv[2])
    if source.stat().st_size>256*1024:
        raise PolicyError("PAYLOAD_LIMIT")
    value=json.loads(source.read_text())
    engine=DirectoryPolicies()
    if sys.argv[1]=="inspect":
        result={"directories":engine.inspect(value.get("shares",[]),value.get("targets",[])),"sharedDirectoryPolicyVersion":VERSION,"sharedDirectoryPolicyAclVersion":ACL_POLICY_VERSION}
    else:
        before=engine.snapshot(value)
        after=engine.prepare(value)[0]
        result={"success":True,"entrycount":len(before["entries"]),"snapshotbytes":len(json.dumps(before).encode()),
                "units":value.get("units",[]),"references":value.get("references",[]),
                "treefingerprint":before["treefingerprint"],"aclimpact":engine.acl_impact(value,before),
                "smbpublication":before.get("smbpublication",[]),"nfsposixacl":engine.nfs_acl_report,
                "before":{"owneruid":before["entries"][0]["uid"],"ownergid":before["entries"][0]["gid"],
                          "mode":format(before["entries"][0]["mode"],"04o")},"after":after}
        if before.get("smbreadiness") is not None:
            result["smbreadiness"] = before["smbreadiness"]
    print(json.dumps(result))


def inheritance_enabled(config):
    value = config.get("inheritOwner", False)
    if not isinstance(value, bool):
        raise PolicyError("SMB_INHERIT_OWNER_INVALID")
    return value


def inheritance_conflict(config, mode):
    if (inheritance_enabled(config) or int(mode, 8) & 0o2000) and any(
            str(config.get(key) or "").strip() for key in ("forceUser", "forceGroup")):
        raise PolicyError("SMB_PARENT_IDENTITY_CONFLICT")


def inheritance_protection_version(updater=None, minimum=5):
    """Inspect the trusted baseline, not executable candidate code."""
    import ast
    # The updater belongs to the protected SystemVM baseline, outside signed releases.
    path = Path(updater) if updater else Path("/usr/local/lib/ablestack-storage/runtime_updater.py")
    try:
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o022 or info.st_size > LIMIT:
            return 0
        tree = ast.parse(path.read_text())
        value = next(ast.literal_eval(n.value) for n in tree.body if isinstance(n, ast.Assign)
                     and any(isinstance(t, ast.Name) and t.id == "UPDATER_VERSION" for t in n.targets))
        return 1 if isinstance(value, int) and value >= minimum else 0
    except (OSError, ValueError, SyntaxError, StopIteration):
        return 0


def smb_owned_sources(sources=None):
    """Keep process/configuration identity checks before any publication decision."""
    if sources is None:
        from configuration_transaction import SmbListenerProfiles
        profiles = SmbListenerProfiles()
        if profiles.manifest.exists():
            state = json.loads(profiles.manifest.read_text())
            sources = []
            for row in state.get("profiles", {}).values():
                if row.get("kind") == "covered":
                    continue
                pid = profiles.pid(row)
                if not pid:
                    raise PolicyError("SMB_INHERITANCE_OBSERVATION_UNAVAILABLE")
                sources.append((profiles.base if row.get("kind") == "legacy" else profiles.root / (row["key"] + ".conf"), pid))
        else:
            q = subprocess.run(["systemctl", "show", "smbd.service", "-p", "MainPID", "--value"],
                               capture_output=True, text=True, timeout=10)
            pid = int(q.stdout.strip() or 0)
            sources = [(profiles.base, pid)] if pid else []
    result = []
    for source, pid in sources:
        source = Path(source)
        if source.is_symlink() or not source.is_file() or pid <= 1:
            raise PolicyError("SMB_INHERITANCE_OBSERVATION_UNAVAILABLE")
        try:
            if Path("/proc/%d/exe" % pid).resolve() != Path("/usr/sbin/smbd").resolve():
                raise ValueError()
            args = Path("/proc/%d/cmdline" % pid).read_bytes().split(b"\0")
            if source != Path("/etc/samba/smb.conf") and str(source).encode() not in args and (
                    "--configfile=" + str(source)).encode() not in args:
                raise ValueError()
        except (OSError, ValueError):
            raise PolicyError("SMB_INHERITANCE_OBSERVATION_UNAVAILABLE")
        result.append((source, pid))
    if not result:
        raise PolicyError("SMB_INHERITANCE_OBSERVATION_UNAVAILABLE")
    return result


def smb_sections(source):
    parsed = checked(["testparm", "-s", str(source)])
    if len(parsed) > LIMIT:
        raise PolicyError("SMB_PUBLICATION_OBSERVATION_UNAVAILABLE")
    return {line.strip()[1:-1].casefold() for line in parsed.decode().splitlines()
            if line.strip().startswith("[") and line.strip().endswith("]")}


def smb_parameter_settings(source, pid, name=None):
    values = {}
    for parameter, key in (("inherit owner", "inheritowner"), ("force user", "forceUser"), ("force group", "forceGroup")):
        args = ["testparm", "-s"]
        if name is not None:
            args.append("--section-name=" + name)
        args += ["--parameter-name=" + parameter, str(source)]
        values[key] = checked(args).decode().strip()[:256]
    values.update(pid=pid, config=str(source))
    return values


def smb_runtime_settings(name, sources=None):
    """Published shares must have their section on every owned listener."""
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", str(name)):
        raise PolicyError("SMB_INHERITANCE_NAME_INVALID")
    sources = smb_owned_sources(sources)
    if any(str(name).casefold() not in smb_sections(source) for source, _ in sources):
        raise PolicyError("SMB_PUBLISHED_SECTION_MISSING")
    return [smb_parameter_settings(source, pid, name) for source, pid in sources]


def smb_waiting_for_acl(row):
    config = row.get("config") or {}
    return (row.get("state") not in ("Disabled", "Destroyed", "Error")
            and config.get("pathBindingVersion") == 1
            and config.get("guestOk", False) is False
            and not any(a.get("state") not in ("Disabled", "Destroyed", "Error") for a in row.get("acls", [])))


def smb_publication_state(row, desired_path=Path("/etc/ablestack-storage/desired-state/smb-share-apply.json"), sources=None):
    """Only a proven pre-ACL new-mode share may lack a runtime section."""
    name = row.get("name")
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", str(name)):
        raise PolicyError("SMB_INHERITANCE_NAME_INVALID")
    sources = smb_owned_sources(sources)
    present = [str(name).casefold() in smb_sections(source) for source, _ in sources]
    if smb_waiting_for_acl(row):
        try:
            raw, _ = SmbCreationPolicies.read_file(Path(desired_path))
            desired = json.loads(raw)
            matches = [r for r in desired.get("shares", []) if r.get("uuid") == row.get("uuid")]
        except (OSError, ValueError, TypeError):
            raise PolicyError("SMB_PUBLICATION_OBSERVATION_UNAVAILABLE")
        if desired.get("enabled", True) is not True or len(matches) != 1 or not smb_waiting_for_acl(matches[0]):
            raise PolicyError("SMB_PUBLICATION_OBSERVATION_UNAVAILABLE")
        saved = matches[0]
        wanted, actual = row.get("config") or {}, saved.get("config") or {}
        identity = ("pathBindingVersion", "volumeMountPath", "backingPath", "relativeSharePath", "pathIdentity")
        if saved.get("name") != name or any(key not in wanted or wanted[key] != actual.get(key) for key in identity):
            raise PolicyError("SMB_PUBLICATION_OBSERVATION_UNAVAILABLE")
        if any(present):
            raise PolicyError("SMB_PUBLICATION_STATE_MISMATCH")
        # Defaults can still force ownership when this share is later published.
        values = [smb_parameter_settings(source, pid) for source, pid in sources]
        return {"name": name, "uuid": row["uuid"], "state": "UNPUBLISHED_WAITING_ACL",
                "listeners": len(sources), "runtime": values}
    if not all(present):
        raise PolicyError("SMB_PUBLISHED_SECTION_MISSING")
    return {"name": name, "uuid": row.get("uuid"), "state": "PUBLISHED", "listeners": len(sources),
            "runtime": [smb_parameter_settings(source, pid, name) for source, pid in sources]}


def inheritance_preview(target, policy, requested, sources=None):
    engine = DirectoryPolicies()
    observed = engine.observe(target)
    if observed.get("status") != "OBSERVED":
        raise PolicyError("SMB_PARENT_OBSERVATION_UNAVAILABLE")
    stored = engine.policy_for(observed["path"])
    if not stored or stored["uuid"] != policy.get("uuid"):
        raise PolicyError("DIRECTORY_POLICY_REQUIRED")
    if any(observed.get(k) != policy.get(k) for k in ("owneruid", "ownergid", "mode", "inode", "filesystemuuid")):
        raise PolicyError("DIRECTORY_POLICY_STALE")
    config = dict(target.get("config") or {})
    enabled = requested["inheritOwner"]
    config["inheritOwner"] = enabled
    inheritance_conflict(config, observed["mode"])
    if enabled and inheritance_protection_version() != 1:
        raise PolicyError("SMB_PARENT_INHERITANCE_PROTECTION_REQUIRED")
    actual = [] if target.get("uuid") == "NEW" else smb_runtime_settings(target["name"], sources)
    for entry in actual:
        inheritance_conflict({**entry, "inheritOwner": enabled}, observed["mode"])
    parent = {k: observed[k] for k in ("owneruid", "ownergid", "mode", "inode", "filesystemuuid", "volumeuuid", "canonicalpath", "fingerprint")}
    return {"inheritowner": enabled, "parent": parent,
            "futureowner": "PARENT" if enabled else "CREATOR",
            "futuregroup": "PARENT" if int(observed["mode"], 8) & 0o2000 else "CREATOR",
            "setgid": bool(int(observed["mode"], 8) & 0o2000),
            "createmask": smb_creation_modes(config)["createMask"], "directorymask": smb_creation_modes(config)["directoryMask"], "existingobjectschange": False, "runtime": actual}


def validate_inheritance_share(row, payload=None):
    config = row.get("config") or {}
    if not inheritance_enabled(config):
        return
    if inheritance_protection_version() != 1:
        raise PolicyError("SMB_PARENT_INHERITANCE_PROTECTION_REQUIRED")
    path = config.get("backingPath") or row.get("path")
    policy = DirectoryPolicies().policy_for(path)
    if not policy or config.get("directoryPolicyUuid") != policy["uuid"]:
        raise PolicyError("DIRECTORY_POLICY_REQUIRED")
    inheritance_conflict(config, policy["mode"])


def verify_smb_inheritance(payload, sources=None):
    for row in payload.get("shares", []):
        config = row.get("config") or {}
        if "inheritOwner" not in config or row.get("state") in ("Disabled", "Destroyed", "Error"):
            continue
        validate_inheritance_share(row, payload)
        expected = inheritance_enabled(config)
        values = smb_runtime_settings(row["name"], sources)
        if not values or any((v["inheritowner"].lower() in ("yes", "windows and unix")) != expected for v in values):
            raise PolicyError("SMB_INHERITANCE_VERIFY_FAILED")


def inheritance_observations(payload):
    result = []
    for row in payload.get("shares", []):
        config = row.get("config") or {}
        if "inheritOwner" not in config or row.get("state") in ("Disabled", "Destroyed", "Error"):
            continue
        value = {"uuid": row.get("uuid")}
        try:
            value["inheritowner"] = inheritance_enabled(config)
            path = config.get("backingPath") or row.get("path")
            observed = DirectoryPolicies().observe(row)
            value["parent"] = {k: observed.get(k) for k in ("owneruid", "ownergid", "mode", "inode", "status")}
            value["runtime"] = smb_runtime_settings(row["name"])
            value["status"] = "APPLIED" if value["runtime"] and all(
                (v["inheritowner"].lower() in ("yes", "windows and unix")) == value["inheritowner"] for v in value["runtime"]) else "UNKNOWN"
        except (PolicyError, OSError, ValueError) as error:
            value.update(status="UNKNOWN", code=getattr(error, "code", "SMB_PARENT_OBSERVATION_UNAVAILABLE"))
        result.append(value)
    return result


SMB_CREATION_POLICY_VERSION = 1
SMB_MODE_DEFAULTS = {"createMask": "0660", "directoryMask": "0770",
                     "forceCreateMode": "0000", "forceDirectoryMode": "0000"}
SMB_OPTION_DEFAULTS = {"readOnly": False, "browseable": True, "inheritOwner": False}
SMB_OPTION_NAMES = {"createMask": "create mask", "directoryMask": "directory mask",
                    "forceCreateMode": "force create mode", "forceDirectoryMode": "force directory mode",
                    "readOnly": "read only", "browseable": "browseable", "inheritOwner": "inherit owner"}


def smb_creation_modes(config):
    result = {}
    for key, default in SMB_MODE_DEFAULTS.items():
        value = config.get(key, default)
        if not isinstance(value, str) or not re.fullmatch(r"0?[0-7]{3}", value):
            raise PolicyError("SMB_CREATION_MODE_INVALID")
        result[key] = format(int(value, 8), "04o")
    for force, mask in (("forceCreateMode", "createMask"), ("forceDirectoryMode", "directoryMask")):
        if int(result[force], 8) & ~int(result[mask], 8):
            raise PolicyError("SMB_FORCE_MODE_OUTSIDE_MASK")
    return result


def smb_creation_custom(config):
    return smb_creation_modes(config) != SMB_MODE_DEFAULTS


def smb_creation_protected():
    return inheritance_protection_version(minimum=7) == 1


def smb_share_options(config):
    result = smb_creation_modes(config)
    for key, default in SMB_OPTION_DEFAULTS.items():
        value = config.get(key, default)
        if not isinstance(value, bool):
            raise PolicyError("SMB_SHARE_OPTION_INVALID")
        result[key] = value
    return result


def smb_acl_policy_without_observation(row):
    """The credential-supplied indicator is UI metadata, never an ACL grant."""
    for acl in row.get("acls", []):
        (acl.get("config") or {}).pop("passwordSupplied", None)


def smb_options_difference(before, candidate):
    """A strict semantic diff, independent of a caller's options-only assertion."""
    import copy
    def canonical(value):
        value = copy.deepcopy(value)
        for key in ("listenerOnly", "configurationOperationId", "releaseAddresses", "listenerBefore", "listenerOriginalNetwork"):
            value.pop(key, None)
        for listener in value.get("listeners", []):
            if listener.get("state") in ("Ready", "Updating", "Creating", "Allocated"):
                listener["state"] = "Ready"
        # These two fields are observations/job display data, never service policy.
        identity = value.get("identityDomain") or {}
        identity.pop("healthState", None)
        (identity.get("config") or {}).pop("adJoin", None)
        rows = value.get("shares", [])
        if not isinstance(rows, list):
            raise PolicyError("INVALID_SMB_OPTIONS_INTENT")
        keyed = {}
        for row in rows:
            key = row.get("uuid")
            if not key or key in keyed:
                raise PolicyError("INVALID_SMB_OPTIONS_INTENT")
            if row.get("state") in ("Ready", "Updating"):
                row["state"] = "Ready"
            smb_acl_policy_without_observation(row)
            keyed[key] = row
        value["shares"] = keyed
        return value
    left, right = canonical(before), canonical(candidate)
    changed = []
    if set(left["shares"]) != set(right["shares"]):
        raise PolicyError("INVALID_SMB_OPTIONS_INTENT")
    for key in left["shares"]:
        a, b = left["shares"][key], right["shares"][key]
        old, new = smb_share_options(a.get("config") or {}), smb_share_options(b.get("config") or {})
        for row in (a, b):
            row.setdefault("config", {})
            for field in SMB_OPTION_NAMES:
                row["config"].pop(field, None)
        if old != new:
            if a.get("state") != "Ready" or b.get("state") != "Ready":
                raise PolicyError("INVALID_SMB_OPTIONS_INTENT")
            changed.append({"uuid": key, "name": a.get("name"), "before": old, "after": new,
                            "row": before["shares"][next(i for i, x in enumerate(before["shares"]) if x["uuid"] == key)]})
    if left != right or len(changed) > 1:
        raise PolicyError("INVALID_SMB_OPTIONS_INTENT")
    return changed[0] if changed else None


class SmbCreationPolicies:
    """Only owned config bytes and targeted reloads. Never mutates accounts or DATA."""
    def __init__(self, base=Path("/etc/samba/smb.conf"),
                 desired=Path("/etc/ablestack-storage/desired-state/smb-share-apply.json"), profiles=None):
        self.base, self.desired, self.private_profiles = Path(base), Path(desired), profiles

    @staticmethod
    def read_file(path):
        try:
            descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
        except OSError:
            raise PolicyError("SMB_OPTIONS_FILE_UNSAFE")
        try:
            info = os.fstat(descriptor)
            if not stat.S_ISREG(info.st_mode) or info.st_uid != 0 or info.st_nlink != 1 or info.st_mode & 0o022 or info.st_size > LIMIT:
                raise PolicyError("SMB_OPTIONS_FILE_UNSAFE")
            data = os.read(descriptor, LIMIT + 1)
            if len(data) > LIMIT:
                raise PolicyError("SMB_OPTIONS_FILE_UNSAFE")
            return data, {"uid": info.st_uid, "gid": info.st_gid, "mode": stat.S_IMODE(info.st_mode)}
        finally:
            os.close(descriptor)

    def profiles(self):
        if self.private_profiles is not None:
            sources = self.private_profiles
        else:
            from configuration_transaction import SmbListenerProfiles
            engine = SmbListenerProfiles()
            if engine.manifest.exists():
                manifest = json.loads(self.read_file(engine.manifest)[0])
                if manifest.get("pending"):
                    raise PolicyError("SMB_OPTIONS_TOPOLOGY_PENDING")
                sources = []
                for row in manifest.get("profiles", {}).values():
                    if row.get("kind") == "covered":
                        continue
                    if not engine.ready(row, manifest["profiles"]):
                        raise PolicyError("SMB_OPTIONS_LISTENER_UNAVAILABLE")
                    sources.append((engine.base if row.get("kind") == "legacy" else engine.root / (row["key"] + ".conf"), engine.pid(row)))
            else:
                value = checked(["systemctl", "show", "smbd.service", "-p", "MainPID", "--value"])
                sources = [(self.base, int(value.strip() or 0))]
        result = []
        for config, pid in sources:
            config, pid = Path(config), int(pid or 0)
            raw, _ = self.read_file(config)
            if pid <= 1 or Path("/proc/%d/exe" % pid).resolve() != Path("/usr/sbin/smbd").resolve():
                raise PolicyError("SMB_OPTIONS_PROCESS_CHANGED")
            args = Path("/proc/%d/cmdline" % pid).read_bytes().split(b"\0")
            if config != Path("/etc/samba/smb.conf") and str(config).encode() not in args and ("--configfile=" + str(config)).encode() not in args:
                raise PolicyError("SMB_OPTIONS_PROCESS_CHANGED")
            start = Path("/proc/%d/stat" % pid).read_text().rsplit(")", 1)[1].split()[19]
            ports = checked(["testparm", "-s", "--parameter-name=smb ports", str(config)]).decode().strip()
            result.append({"ports": ports, "config": str(config), "pid": pid, "starttime": start,
                           "overlayhash": hashlib.sha256(raw).hexdigest() if config != self.base else None})
        if not result:
            raise PolicyError("SMB_OPTIONS_LISTENER_UNAVAILABLE")
        return sorted(result, key=lambda v: v["config"])

    def settings(self, name, profiles=None):
        if not re.fullmatch(r"[A-Za-z0-9_.-]{1,80}", str(name)):
            raise PolicyError("SMB_CREATION_NAME_INVALID")
        values = []
        for profile in profiles or self.profiles():
            options = {}
            for key, parameter in list(SMB_OPTION_NAMES.items()) + [("inheritPermissions", "inherit permissions"), ("forceUser", "force user"), ("forceGroup", "force group")]:
                raw = checked(["testparm", "-s", "--section-name=" + name, "--parameter-name=" + parameter,
                               profile["config"]]).decode().strip()
                options[key] = (raw.lower() in ("yes", "true", "windows and unix")) if key in SMB_OPTION_DEFAULTS or key == "inheritPermissions" else raw if key in ("forceUser", "forceGroup") else format(int(raw, 8), "04o")
            values.append({**profile, **options})
        return values

    def preview(self, row, changes):
        current = smb_share_options(row.get("config") or {})
        wanted = dict(current)
        wanted.update(changes)
        wanted = smb_share_options(wanted)
        if (set(changes) & set(SMB_MODE_DEFAULTS) or smb_creation_custom(wanted)) and not smb_creation_protected():
            raise PolicyError("SMB_CREATION_POLICY_PROTECTION_REQUIRED")
        base, _ = self.read_file(self.base)
        if re.search(r"(?im)^[ \t]*(include|copy)[ \t]*=", base.decode()):
            raise PolicyError("SMB_OPTIONS_SECTION_AMBIGUOUS")
        observed = self.settings(row["name"])
        for entry in observed:
            if any(entry[k] != current[k] for k in SMB_OPTION_NAMES):
                raise PolicyError("SMB_CREATION_POLICY_DRIFT")
            if entry["inheritPermissions"]:
                raise PolicyError("SMB_CREATION_POLICY_INHERIT_CONFLICT")
        parent = DirectoryPolicies().observe(row)
        if parent.get("status") != "OBSERVED":
            raise PolicyError("DIRECTORY_OBSERVATION_UNAVAILABLE")
        for entry in observed:
            inheritance_conflict({**entry, "inheritOwner": wanted["inheritOwner"]}, parent["mode"])
        target = {**row, "config": {**(row.get("config") or {}), **wanted}}
        validate_inheritance_share(target)
        return {"before": current, "after": wanted, "runtime": observed, "configurationhash":hashlib.sha256(base).hexdigest(),
                "parent": {k: parent.get(k) for k in ("owneruid", "ownergid", "mode", "inode", "filesystemuuid", "volumeuuid", "fingerprint")},
                "existingobjectschange": False, "applymode": "ONLINE_RELOAD",
                "executablebits": bool(int(wanted["createMask"], 8) & 0o111)}

    def snapshot(self, payload):
        import base64
        before = payload.get("before", {}).get("smb share apply")
        candidate = payload.get("candidate", {}).get("smb share apply")
        if set(payload.get("candidate", {})) != {"smb share apply"} or not isinstance(before, dict):
            raise PolicyError("INVALID_SMB_OPTIONS_INTENT")
        change = smb_options_difference(before, candidate)
        if change is None:
            import base64
            raw, metadata = self.read_file(self.base)
            return {"kind":"SMB_OPTIONS_NOOP", "base":{"content":base64.b64encode(raw).decode(), **metadata}, "profiles":self.profiles()}
        saved, desired_meta = self.read_file(self.desired)
        # Reuse the strict diff canonicalization to allow only job observation drift.
        old_saved = json.loads(saved)
        matched = json.loads(json.dumps(old_saved))
        wanted = json.loads(json.dumps(before))
        # Compare whole structures after removing the same observational fields and normalizing states/options.
        def normalized(value):
            value = json.loads(json.dumps(value))
            for key in ("listenerOnly", "configurationOperationId", "releaseAddresses", "listenerBefore", "listenerOriginalNetwork"):
                value.pop(key, None)
            for listener in value.get("listeners", []):
                if listener.get("state") in ("Ready", "Updating", "Creating", "Allocated"):
                    listener["state"] = "Ready"
            identity = value.get("identityDomain") or {}
            identity.pop("healthState", None)
            (identity.get("config") or {}).pop("adJoin", None)
            for row in value.get("shares", []):
                if row.get("state") in ("Ready", "Updating"):
                    row["state"] = "Ready"
                row.setdefault("config", {}).update(smb_share_options(row.get("config") or {}))
                smb_acl_policy_without_observation(row)
            value["shares"] = sorted(value.get("shares", []), key=lambda r: r["uuid"])
            return value
        if normalized(matched) != normalized(wanted):
            raise PolicyError("SMB_OPTIONS_BASELINE_CHANGED")
        preview = self.preview(change["row"], change["after"])
        raw, metadata = self.read_file(self.base)
        text = raw.decode()
        headers = list(re.finditer(r"(?m)^\s*\[([^]\r\n]+)\]\s*$", text))
        selected = [(i, h) for i, h in enumerate(headers) if h.group(1) == change["name"]]
        if len(selected) != 1:
            raise PolicyError("SMB_OPTIONS_SECTION_AMBIGUOUS")
        i, header = selected[0]
        start, end = header.end(), headers[i + 1].start() if i + 1 < len(headers) else len(text)
        section = text[start:end]
        if re.search(r"(?im)^\s*(include|copy)\s*=", section):
            raise PolicyError("SMB_OPTIONS_SECTION_AMBIGUOUS")
        changes = {key: value for key, value in change["after"].items() if change["before"][key] != value}
        for key, value in changes.items():
            parameter = SMB_OPTION_NAMES[key]
            pattern = r"(?im)^[ \t]*" + re.escape(parameter) + r"[ \t]*=.*$"
            matches = list(re.finditer(pattern, section))
            if len(matches) > 1:
                raise PolicyError("SMB_OPTIONS_SECTION_AMBIGUOUS")
            line = "   " + parameter + " = " + ("yes" if value is True else "no" if value is False else value)
            section = re.sub(pattern, lambda _: line, section) if matches else section.rstrip() + "\n" + line + "\n"
        candidate_text = text[:start] + section + text[end:]
        return {"kind": "SMB_OPTIONS", "target": change["name"], "before": change["before"], "after": change["after"],
                "base": {"content": base64.b64encode(raw).decode(), **metadata},
                "desired": {"content": base64.b64encode(saved).decode(), **desired_meta},
                "candidate": candidate_text, "candidateDesired": json.dumps(candidate, sort_keys=True, indent=2) + "\n",
                "profiles": self.profiles(), "preview": preview}

    @staticmethod
    def write_file(path, data, metadata):
        import tempfile
        descriptor, temp = tempfile.mkstemp(prefix=".smb-options-", dir=str(path.parent))
        try:
            os.fchmod(descriptor, metadata["mode"])
            os.fchown(descriptor, metadata["uid"], metadata["gid"])
            with os.fdopen(descriptor, "wb") as stream:
                stream.write(data); stream.flush(); os.fsync(stream.fileno())
            os.replace(temp, path)
            descriptor = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
            try: os.fsync(descriptor)
            finally: os.close(descriptor)
        finally:
            if os.path.exists(temp):
                os.unlink(temp)

    def require_profiles(self, snapshot):
        if self.profiles() != snapshot["profiles"]:
            raise PolicyError("SMB_OPTIONS_PROCESS_CHANGED")

    def reload(self, snapshot):
        self.require_profiles(snapshot)
        for profile in snapshot["profiles"]:
            getattr(self, "progress", lambda value: None)({"phase":"RELOADING", "ports":profile["ports"], "pid":profile["pid"], "config":profile["config"]})
            try:
                checked(["smbcontrol", "-s", profile["config"], "-t", "10", str(profile["pid"]), "reload-config"], timeout=15)
                checked(["smbcontrol", "-s", profile["config"], "-t", "10", str(profile["pid"]), "ping"], timeout=15)
            except (PolicyError, OSError, subprocess.SubprocessError):
                raise PolicyError("SMB_OPTIONS_RELOAD_FAILED")
            getattr(self, "progress", lambda value: None)({"phase":"RELOADED", "ports":profile["ports"], "pid":profile["pid"]})
        self.require_profiles(snapshot)

    def apply(self, snapshot, candidate):
        if snapshot["kind"] == "SMB_OPTIONS_NOOP":
            self.verify(snapshot)
            return
        import tempfile, base64
        self.require_profiles(snapshot)
        raw, _ = self.read_file(self.base)
        if raw not in (base64.b64decode(snapshot["base"]["content"]), snapshot["candidate"].encode()):
            raise PolicyError("SMB_OPTIONS_BASELINE_CHANGED")
        descriptor, name = tempfile.mkstemp(prefix=".smb-options-check-", dir=str(self.base.parent))
        try:
            with os.fdopen(descriptor, "w") as stream:
                stream.write(snapshot["candidate"])
            checked(["testparm", "-s", name])
        finally:
            os.unlink(name)
        self.write_file(self.base, snapshot["candidate"].encode(), snapshot["base"])
        self.reload(snapshot)
        self.write_file(self.desired, (json.dumps(candidate, sort_keys=True, indent=2) + "\n").encode(), snapshot["desired"])
        self.verify(snapshot)

    def verify(self, snapshot, restored=False):
        import base64
        self.require_profiles(snapshot)
        if snapshot["kind"] == "SMB_OPTIONS_NOOP":
            if self.read_file(self.base)[0] != base64.b64decode(snapshot["base"]["content"]):
                raise PolicyError("SMB_OPTIONS_CONFIG_MISMATCH")
            return True
        expected = snapshot["before" if restored else "after"]
        raw, _ = self.read_file(self.base)
        target = base64.b64decode(snapshot["base"]["content"]) if restored else snapshot["candidate"].encode()
        if raw != target:
            raise PolicyError("SMB_OPTIONS_CONFIG_MISMATCH")
        desired, _ = self.read_file(self.desired)
        wanted = base64.b64decode(snapshot["desired"]["content"]) if restored else snapshot["candidateDesired"].encode()
        if desired != wanted:
            raise PolicyError("SMB_OPTIONS_DESIRED_MISMATCH")
        for row in self.settings(snapshot["target"], snapshot["profiles"]):
            if any(row[key] != expected[key] for key in SMB_OPTION_NAMES):
                raise PolicyError("SMB_OPTIONS_VERIFY_FAILED")
        return True

    def restore(self, snapshot):
        if snapshot["kind"] == "SMB_OPTIONS_NOOP":
            self.verify(snapshot)
            return
        import base64
        self.require_profiles(snapshot)
        self.write_file(self.base, base64.b64decode(snapshot["base"]["content"]), snapshot["base"])
        self.write_file(self.desired, base64.b64decode(snapshot["desired"]["content"]), snapshot["desired"])
        self.reload(snapshot)
        self.verify(snapshot, restored=True)


# New-mode paths only. The registry contains owned runtime mounts, never service policy.
NESTED_FILE_SHARE_PATH_VERSION = 1

def relative_file_share_path(value):
    if not isinstance(value, str) or not value or len(value) > 255 or value.startswith("/") or "\\" in value:
        raise PolicyError("DIRECTORY_RELATIVE_PATH_INVALID")
    parts = value.split("/")
    if any(p in ("", ".", "..") or len(p.encode("utf-8")) > 255
           or any(ord(c) < 32 or ord(c) == 127 for c in p) for p in parts):
        raise PolicyError("DIRECTORY_RELATIVE_PATH_INVALID")
    return "/".join(parts)

def nested_path_protected():
    return inheritance_protection_version(minimum=8) == 1

class FileSharePathBindings:
    def __init__(self, managed=Path("/srv/ablestack-storage/volumes"),
                 root=Path("/run/ablestack-storage/file-shares"), journal=None, restoring=None):
        self.managed, self.root = Path(managed), Path(root)
        self.registry = self.root / "bindings.json"
        self.journal = Path(journal or os.environ["ABLESTACK_STORAGE_PATH_JOURNAL"]) if journal or os.environ.get("ABLESTACK_STORAGE_PATH_JOURNAL") else None
        self.restoring = os.environ.get("ABLESTACK_STORAGE_PATH_RESTORE") == "1" if restoring is None else restoring

    @staticmethod
    def bound(row):
        return (row.get("config") or {}).get("pathBindingVersion") == 1

    @staticmethod
    def rows(commands):
        return [r for op, value in commands.items() if op in ("nfs export apply", "smb share apply")
                for r in value.get("exports", value.get("shares", []))
                if FileSharePathBindings.bound(r) and r.get("state") not in ("Disabled", "Destroyed", "Error")]

    @classmethod
    def legacy_smb_row(cls, row):
        config = row.get("config") or {}
        if cls.bound(row) or row.get("state") in ("Disabled", "Destroyed", "Error"):
            return None
        root = config.get("volumeMountPath")
        path = config.get("backingPath") or row.get("path")
        if not root or not path or path == root:
            return None
        if not path.startswith(root + "/"):
            raise PolicyError("DIRECTORY_POLICY_PATH_MISMATCH")
        return {**row, "config": {**config, "backingPath": path, "relativeSharePath": path[len(root) + 1:]}}

    @classmethod
    def legacy_creation_rows(cls, commands):
        result = []
        for operation, group in (("nfs export apply", "exports"), ("smb share apply", "shares")):
            value = commands.get(operation, {})
            if not value.get("enabled", True):
                continue
            for share in value.get(group, []):
                row = cls.legacy_smb_row(share)
                if row and row["config"].get("createDirectory", True) and not Path(row["config"]["backingPath"]).is_dir():
                    result.append(row)
        return result

    @classmethod
    def committed_smb_acl_matches(cls, row, previous):
        """Keep an existing ACL only for the same identity-verified share."""
        if (not previous or previous.get("uuid") != row["uuid"] or not cls.bound(previous)
                or previous.get("state") in ("Disabled", "Destroyed", "Error")):
            return False
        old, new = previous["config"], row["config"]
        keys = ("volumeMountPath", "relativeSharePath", "backingPath", "pathIdentity",
                "guestOk", "crossProtocol", "directoryMode", "fileIdentity")
        if not new.get("pathIdentity") or any(old.get(key) != new.get(key) for key in keys):
            return False

        def active_acls(share):
            return {(a.get("principalType"), a.get("principal"), a.get("permission"))
                    for a in share.get("acls", [])
                    if a.get("principal") and a.get("state") not in ("Disabled", "Destroyed", "Error")}

        return active_acls(previous) == active_acls(row)

    def smb_parent_traversal(self, share, defer_mount=False, defer_binding=False):
        if share.get("state") in ("Disabled", "Destroyed", "Error"):
            return {"code": "SMB_PARENT_TRAVERSAL_NOT_APPLICABLE"}
        row = share if self.bound(share) else self.legacy_smb_row(share)
        if not row:
            return {"code": "SMB_PARENT_TRAVERSAL_NOT_APPLICABLE"}
        root = Path(row["config"]["volumeMountPath"])
        if defer_mount:
            mount = subprocess.run(["findmnt", "-n", "-M", str(root)], capture_output=True, timeout=4)
            if mount.returncode == 1 and not mount.stdout and not mount.stderr:
                return {"code": "SMB_PARENT_TRAVERSAL_DEFERRED"}
            if mount.returncode:
                raise PolicyError("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
        observed = self.inspect(row)
        with self.smb_parent_fds(row, observed) as descriptors:
            return self.smb_parent_check(row, observed, descriptors, defer_binding)

    @contextlib.contextmanager
    def smb_parent_fds(self, row, observed):
        """Pin verified DATA parents, excluding the private host path above its mount."""
        if not self.bound(row):
            yield {}
            return
        descriptors = {}
        root, relative, fd, fs_uuid = self.volume(row)
        try:
            info = os.fstat(fd)
            mount = self.mnt_id(fd)
            if (fs_uuid != observed["filesystemuuid"] or info.st_ino != observed["rootinode"]
                    or mount != observed["mountid"]):
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            for parent in observed["parents"]:
                if parent["path"] in observed["missing"]:
                    continue
                # Parents are the ordered, no-follow walk previously observed by inspect().
                path = str(root / parent["path"])
                if parent["path"]:
                    name = Path(parent["path"]).name
                    child = os.open(name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                    fd = child
                descriptors[path] = fd
                actual = os.fstat(fd)
                if actual.st_dev != info.st_dev or self.mnt_id(fd) != mount:
                    raise PolicyError("DIRECTORY_MOUNT_BOUNDARY")
                if actual.st_ino != parent["inode"]:
                    raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            yield descriptors
        finally:
            for descriptor in set(descriptors.values()) | {fd}:
                os.close(descriptor)

    def smb_parent_check(self, row, observed, descriptors, defer_binding):
        root = Path(row["config"]["volumeMountPath"])
        parents = [str(root / parent["path"]) for parent in observed["parents"]
                   if parent["path"] not in observed["missing"]]
        config = row["config"]
        binding_parents = []
        binding_missing = False
        if self.bound(row):
            record = self.registered()["records"].get(row.get("uuid"))
            if record:
                expected = config.get("pathIdentity") or record["pathIdentity"]
                if (record.get("resourceuuid") != row.get("uuid") or record.get("volumeuuid") != root.name
                        or record.get("relativepath") != config["relativeSharePath"] or record.get("pathIdentity") != expected
                        or record.get("anchor") != str(self.anchor(row["uuid"], expected))):
                    raise PolicyError("DIRECTORY_BINDING_IDENTITY_CHANGED")
                checked_row = json.loads(json.dumps(row))
                checked_row["config"]["pathIdentity"] = expected
                if self.observe(checked_row).get("status") != "VERIFIED":
                    raise PolicyError("SMB_RUNTIME_BINDING_UNAVAILABLE")
                binding_parents = [str(self.root.parent), str(self.root)]
            elif defer_binding or row.get("uuid") == "NEW":
                if self.root.exists():
                    binding_parents = [str(self.root.parent), str(self.root)]
            else:
                binding_missing = True
        parents += binding_parents
        principals = {(acl["principalType"], acl["principal"]) for acl in row.get("acls", [])
                      if acl.get("principal") and acl.get("state") not in ("Disabled", "Destroyed", "Error")}
        if config.get("guestOk"):
            principals.add(("GUEST", "nobody"))
        if not principals:
            return {"code": "SMB_PARENT_TRAVERSAL_PENDING_ACL"}
        fixed = config.get("fileIdentity") or {}
        deadline = time.monotonic() + 6
        for kind, name in sorted(principals):
            def run(args, **kwargs):
                return subprocess.run(args, capture_output=True, text=True, **kwargs,
                                      timeout=max(0.01, deadline - time.monotonic()))
            if fixed.get("mode") == "FIXED":
                uid, gid = fixed["uid"], fixed["gid"]
                groups = []
            elif kind in ("LOCAL_GROUP", "AD_GROUP"):
                result = run(["getent", "--", "group", name])
                if result.returncode:
                    raise PolicyError("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
                uid, gid = 4294967294, int(result.stdout.split(":")[2])
                groups = []
            else:
                result = run(["getent", "--", "passwd", name])
                if result.returncode == 2 and kind == "LOCAL_USER":
                    # A not-yet-provisioned local user has a new private group.
                    uid = gid = 4294967294
                    groups = []
                else:
                    if result.returncode:
                        raise PolicyError("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
                    _, _, uid, gid, *_ = result.stdout.split(":")
                    result = run(["id", "-G", "--", name])
                    if result.returncode:
                        raise PolicyError("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
                    groups = result.stdout.split()
            script = (
                "import json,os,sys; os.setgroups(list(map(int,sys.argv[3].split(','))) if sys.argv[3] else []);"
                "os.setgid(int(sys.argv[2])); os.setuid(int(sys.argv[1]));"
                "checks=json.loads(sys.argv[4]);"
                "print(next((p for p in checks if not os.access('.' if checks[p] is not None else p,"
                "os.X_OK,dir_fd=checks[p])),''))"
            )
            checks = {path: descriptors.get(path) for path in parents}
            result = run(["python3", "-c", script, str(uid), str(gid), ",".join(groups), json.dumps(checks)],
                         pass_fds=tuple(descriptors.values()))
            if result.returncode:
                raise PolicyError("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
            denied = result.stdout.rstrip("\n")
            if denied:
                if denied not in parents:
                    raise PolicyError("SMB_PARENT_TRAVERSAL_UNAVAILABLE")
                return {"code": "SMB_RUNTIME_BINDING_TRAVERSAL_DENIED" if denied in binding_parents else "SMB_PARENT_TRAVERSAL_DENIED", "path": denied}
        if binding_missing:
            raise PolicyError("SMB_RUNTIME_BINDING_UNAVAILABLE")
        return {"code": "SMB_PARENT_TRAVERSAL_OK"}

    @staticmethod
    def mnt_id(fd):
        return int(next(line.split(":", 1)[1] for line in Path("/proc/self/fdinfo/" + str(fd)).read_text().splitlines()
                        if line.startswith("mnt_id:")))

    @staticmethod
    def read(path, fallback=None):
        try:
            raw, _ = SmbCreationPolicies.read_file(Path(path))
            return json.loads(raw)
        except FileNotFoundError:
            return fallback
        except PolicyError:
            if not Path(path).exists() and not Path(path).is_symlink(): return fallback
            raise

    def prepare_runtime_root(self):
        # Only this service-owned control path is initialized. DATA and its ACLs are never changed.
        if self.root.resolve() != self.root.absolute():
            raise PolicyError("DIRECTORY_BINDING_UNSAFE")
        parent_created = not self.root.parent.exists()
        self.root.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        # Network / monitor startup can create the common volatile parent
        # first with umask 077. Never change a caller-supplied parent.
        managed = self.root == Path("/run/ablestack-storage/file-shares")
        paths = [self.root.parent] if parent_created or managed else []
        self.root.mkdir(exist_ok=True, mode=0o700)
        paths.append(self.root)
        for path in paths:
            fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                info = os.fstat(fd)
                if info.st_uid != 0 or info.st_mode & 0o022 or path.lstat().st_ino != info.st_ino:
                    raise PolicyError("DIRECTORY_BINDING_UNSAFE")
                if managed:
                    # Reject overmounts (including same-filesystem bind mounts).
                    run_fd = os.open("/run", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
                    try:
                        if (self.mnt_id(fd) != self.mnt_id(run_fd) or info.st_gid != 0
                                or not os.path.samestat(info, path.lstat())):
                            raise PolicyError("DIRECTORY_BINDING_UNSAFE")
                    finally:
                        os.close(run_fd)
                    if path == self.root.parent and not parent_created:
                        mode = stat.S_IMODE(info.st_mode)
                        if mode & 0o111 == 0o111:
                            continue
                        if mode != 0o700:
                            raise PolicyError("SMB_RUNTIME_BINDING_TRAVERSAL_DENIED")
                # An operator ACL on a control directory must never be expanded implicitly.
                import errno
                for attribute in ("system.posix_acl_access", "system.posix_acl_default"):
                    try:
                        os.getxattr(fd, attribute)
                    except OSError as error:
                        if error.errno not in (errno.ENODATA, errno.ENOTSUP):
                            raise
                    else:
                        raise PolicyError("DIRECTORY_BINDING_UNSAFE")
                os.fchmod(fd, stat.S_IMODE(info.st_mode) | 0o111)
                os.fsync(fd)
                if path.lstat().st_ino != info.st_ino:
                    raise PolicyError("DIRECTORY_BINDING_UNSAFE")
            finally:
                os.close(fd)

    def write(self, path, value):
        from configuration_transaction import atomic_json
        path = Path(path)
        if path != self.registry:
            atomic_json(path, value)
            return
        import tempfile
        self.prepare_runtime_root()
        fd, temp = tempfile.mkstemp(prefix=".bindings-", dir=self.root)
        try:
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "w") as stream:
                json.dump(value, stream, sort_keys=True); stream.flush(); os.fsync(stream.fileno())
            os.replace(temp, path)
        finally:
            if os.path.exists(temp): os.unlink(temp)

    def registered(self):
        return self.read(self.registry, {"version": 1, "records": {}})

    def volume(self, row):
        import uuid
        c = row.get("config") or {}
        relative = relative_file_share_path(c.get("relativeSharePath"))
        root = Path(c.get("volumeMountPath") or "")
        if root.parent != self.managed or str(uuid.UUID(root.name)) != root.name.lower():
            raise PolicyError("DIRECTORY_VOLUME_PATH_INVALID")
        if c.get("backingPath") != str(root / relative):
            raise PolicyError("DIRECTORY_POLICY_PATH_MISMATCH")
        fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            info = json.loads(checked(["findmnt", "-J", "-M", str(root), "-o", "TARGET,UUID,FSTYPE,FSROOT"]).decode())["filesystems"]
            if len(info) != 1 or not info[0].get("uuid") or info[0].get("fstype") not in ("xfs", "ext4") or info[0].get("fsroot") != "/":
                raise PolicyError("DIRECTORY_VOLUME_NOT_MOUNTED")
            if not self.bound(row) and c.get("filesystemUuid") and c["filesystemUuid"] != info[0]["uuid"]:
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            identity = c.get("pathIdentity") or {}
            if identity and (identity.get("filesystemUuid") != info[0]["uuid"]
                             or identity.get("volumeRootInode") != os.fstat(fd).st_ino):
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            return root, relative, fd, info[0]["uuid"]
        except BaseException:
            os.close(fd); raise

    def inspect(self, row):
        root, relative, fd, fsuuid = self.volume(row)
        try:
            device, mid = os.fstat(fd).st_dev, self.mnt_id(fd)
            root_inode = os.fstat(fd).st_ino
            missing, parents = [], []
            walked = []
            for part in relative.split("/"):
                parents.append({"path": "/".join(walked), "inode": os.fstat(fd).st_ino})
                walked.append(part)
                if missing:
                    missing.append("/".join(walked)); continue
                try: child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                except FileNotFoundError:
                    missing.append("/".join(walked)); continue
                except OSError:
                    raise PolicyError("DIRECTORY_PATH_SYMLINK")
                os.close(fd); fd = child
                if os.fstat(fd).st_dev != device or self.mnt_id(fd) != mid:
                    raise PolicyError("DIRECTORY_MOUNT_BOUNDARY")
            result = {"relativepath": relative, "physicalpath": str(root / relative), "volumemountpath": str(root),
                      "volumeuuid": root.name, "filesystemuuid": fsuuid, "rootinode": root_inode,
                      "mountid": mid, "exists": not missing, "missing": missing, "parents": parents}
            if not missing:
                st = os.fstat(fd)
                identity = (row.get("config") or {}).get("pathIdentity") or {}
                if identity and identity.get("inode") != st.st_ino:
                    raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                result.update(inode=st.st_ino, owneruid=st.st_uid, ownergid=st.st_gid,
                              mode=format(stat.S_IMODE(st.st_mode), "04o"),
                              acl=checked(["getfacl", "-cpn", "/proc/self/fd/" + str(fd)], pass_fds=(fd,)).decode())
            return result
        finally: os.close(fd)

    def journal_value(self):
        return self.read(self.journal, {}) if self.journal else {}

    def begin(self, payload):
        commands = payload["candidate"]
        legacy = self.legacy_creation_rows(commands)
        plans = {r["uuid"]: self.inspect(r) for r in self.rows(commands) + legacy}
        self.write(self.journal, {"version": 1, "instanceUuid": payload["instanceUuid"], "operationid": payload["operationid"],
                                 "plans": plans, "created": [], "intents": [], "bindings": {},
                                 "legacyPaths": [r["config"]["backingPath"] for r in legacy],
                                 "before": self.registered()})

    def anchor(self, resource, identity):
        import uuid
        canonical = str(uuid.UUID(resource))
        token = hashlib.sha256(json.dumps(identity, sort_keys=True).encode()).hexdigest()[:24]
        return self.root / (canonical + "-" + token)

    def create_legacy_file(self, row, protocol):
        legacy = self.legacy_smb_row(row)
        if not legacy or not self.journal or self.restoring:
            raise PolicyError("DIRECTORY_CREATION_REQUIRES_TRANSACTION")
        return self.ensure(legacy, protocol, legacy=True)

    def create_legacy_smb(self, row):
        self.create_legacy_file(row, "SMB")

    def create_legacy_nfs(self, row):
        return self.create_legacy_file(row, "NFS")

    def ensure(self, row, protocol, legacy=False):
        c = row["config"]
        root, relative, fd, fsuuid = self.volume(row)
        journal = self.journal_value()
        plan = journal.get("plans", {}).get(row["uuid"]) if not self.restoring else None
        root_inode = os.fstat(fd).st_ino
        device, mid = os.fstat(fd).st_dev, self.mnt_id(fd)
        created_target = False
        try:
            expected = c.get("pathIdentity") or {}
            if not plan and (legacy or not expected):
                raise PolicyError("DIRECTORY_CREATION_REQUIRES_TRANSACTION")
            if legacy and (plan["filesystemuuid"] != fsuuid or plan["rootinode"] != root_inode or plan["mountid"] != mid):
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            walked = []
            for part in relative.split("/"):
                walked.append(part); name = "/".join(walked)
                owned = next((v for v in journal.get("created", []) if v["volume"] == str(root) and v["relative"] == name), None)
                absent = plan and name in plan["missing"]
                intermediate = name != relative
                parent_relative = "/".join(walked[:-1])
                planned_parent = next((v for v in (plan or {}).get("parents", []) if v["path"] == parent_relative), None)
                parent_owned = next((v for v in journal.get("created", []) if v["volume"] == str(root) and v["relative"] == parent_relative), None)
                if planned_parent and not parent_owned and parent_relative not in plan.get("missing", []) and planned_parent["inode"] != os.fstat(fd).st_ino:
                    raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                try:
                    child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                    if absent and not owned:
                        os.close(child)
                        raise PolicyError("DIRECTORY_CREATION_UNCONFIRMED")
                except FileNotFoundError:
                    if not absent or self.restoring or not c.get("createDirectory", legacy):
                        raise PolicyError("DIRECTORY_CREATION_REQUIRED")
                    if legacy and intermediate:
                        parent = os.fstat(fd)
                        if parent.st_uid != 0 or parent.st_mode & 0o022:
                            raise PolicyError("SMB_PARENT_CREATION_UNSAFE")
                    journal["intents"].append({"volume": str(root), "relative": name, "parentinode": os.fstat(fd).st_ino})
                    self.write(self.journal, journal)
                    try: os.mkdir(part, 0o700 if intermediate else 0o755, dir_fd=fd)
                    except FileExistsError: raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                    child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                    info = os.fstat(child)
                    if (info.st_dev != device or self.mnt_id(child) != mid or info.st_uid != 0
                                   or os.stat(part, dir_fd=fd, follow_symlinks=False).st_ino != info.st_ino):
                        os.close(child)
                        raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                    owned = {"volume": str(root), "relative": name, "inode": info.st_ino, "filesystemUuid": fsuuid, "volumeRootInode": root_inode}
                    journal["created"].append(owned); self.write(self.journal, journal)
                    if intermediate:
                        # Explicit search bits on this operation-owned inode. Payload umask stays private.
                        os.fchmod(child, stat.S_IMODE(info.st_mode) | 0o111)
                        os.fsync(child)
                except OSError: raise PolicyError("DIRECTORY_PATH_SYMLINK")
                os.close(fd); fd = child
                if os.fstat(fd).st_dev != device or self.mnt_id(fd) != mid:
                    raise PolicyError("DIRECTORY_MOUNT_BOUNDARY")
                if owned and owned["inode"] != os.fstat(fd).st_ino:
                    raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                created_target = bool(owned and name == relative and not self.restoring)
            st = os.fstat(fd)
            if expected and expected.get("inode") != st.st_ino:
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            if plan and plan["exists"] and plan["inode"] != st.st_ino:
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            if legacy:
                observed = self.inspect(row)
                if not observed["exists"] or observed["inode"] != st.st_ino or observed["mountid"] != mid:
                    raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                return {"created": created_target}
            identity = {"filesystemUuid": fsuuid, "volumeRootInode": root_inode, "inode": st.st_ino}
            target = self.anchor(row["uuid"], identity)
            self.prepare_runtime_root()
            if target.is_symlink(): raise PolicyError("DIRECTORY_BINDING_UNSAFE")
            target.mkdir(exist_ok=True)
            self.pin(fd, target, device, st.st_ino)
            c["pathIdentity"] = identity
            entry = {"resourceuuid": row["uuid"], "volumeuuid": root.name, "relativepath": relative,
                     "pathIdentity": identity, "anchor": str(target), "protocol": protocol}
            registered = self.registered()
            registered["records"][row["uuid"]] = entry
            self.write(self.registry, registered)
            if plan and not self.restoring:
                journal = self.journal_value()
                journal["bindings"][row["uuid"]] = {k: v for k, v in entry.items() if k not in ("anchor", "protocol")}
                self.write(self.journal, journal)
            return {**entry, "created": created_target}
        finally: os.close(fd)

    def pin(self, fd, target, device, inode):
        mounted = subprocess.run(["findmnt", "-n", "-M", str(target)], capture_output=True).returncode == 0
        if mounted:
            actual = target.stat()
            if actual.st_dev != device or actual.st_ino != inode:
                raise PolicyError("DIRECTORY_BINDING_IDENTITY_CHANGED")
        else:
            if list(target.iterdir()): raise PolicyError("DIRECTORY_BINDING_UNSAFE")
            checked(["mount", "--bind", "/proc/self/fd/" + str(fd), str(target)], pass_fds=(fd,))

    def enrich_desired(self, payload):
        for row in payload.get("exports", payload.get("shares", [])):
            if not self.bound(row) or row.get("state") in ("Disabled", "Destroyed", "Error"): continue
            entry = self.registered()["records"].get(row["uuid"])
            c = row["config"]
            if not entry or entry["relativepath"] != c["relativeSharePath"] or str(self.managed / entry["volumeuuid"]) != c["volumeMountPath"]:
                raise PolicyError("DIRECTORY_BINDING_RECEIPT_MISSING")
            c["pathIdentity"] = entry["pathIdentity"]

    def prepare(self, rows, protocol):
        result = {}
        for row in rows:
            if self.bound(row) and row.get("state") not in ("Disabled", "Destroyed", "Error"):
                result[row["uuid"]] = self.ensure(row, protocol)
        return result

    def observe(self, row):
        if not self.bound(row): return {"status": "LEGACY"}
        try:
            preview = self.inspect(row)
            identity = (row.get("config") or {}).get("pathIdentity")
            if not preview["exists"] or not identity:
                raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
            target = self.anchor(row["uuid"], identity)
            if target.is_symlink() or subprocess.run(["findmnt", "-n", "-M", str(target)], capture_output=True).returncode:
                raise PolicyError("DIRECTORY_BINDING_UNAVAILABLE")
            if target.stat().st_ino != identity["inode"] or target.stat().st_dev != Path(preview["physicalpath"]).stat().st_dev:
                raise PolicyError("DIRECTORY_BINDING_IDENTITY_CHANGED")
            return {"status": "VERIFIED", "relativepath": preview["relativepath"], "inode": preview["inode"]}
        except (PolicyError, OSError, ValueError) as error:
            return {"status": "UNAVAILABLE", "reason": getattr(error, "code", "DIRECTORY_OBSERVATION_UNAVAILABLE")}

    def existing_bindings(self, commands):
        """Read-only existing binding proof; never creates or repins paths."""
        registered = self.registered()
        bindings = {}
        for row in self.rows(commands):
            config = row["config"]
            entry = registered["records"].get(row["uuid"])
            identity = config.get("pathIdentity")
            if (not entry or not identity or entry.get("resourceuuid") != row["uuid"]
                    or entry.get("volumeuuid") != Path(config["volumeMountPath"]).name
                    or entry.get("relativepath") != relative_file_share_path(config["relativeSharePath"])
                    or entry.get("pathIdentity") != identity
                    or entry.get("anchor") != str(self.anchor(row["uuid"], identity))
                    or entry.get("protocol") != "NFS"):
                raise PolicyError("DIRECTORY_BINDING_RECEIPT_MISMATCH")
            observed = self.observe(row)
            if observed["status"] != "VERIFIED":
                raise PolicyError(observed["reason"])
            bindings[row["uuid"]] = {key: entry[key] for key in
                ("resourceuuid", "volumeuuid", "relativepath", "pathIdentity")}
        return bindings

    def retain_existing(self, payload, commands):
        bindings = self.existing_bindings(commands)
        receipt = {"version": 1, "operationid": payload["operationid"],
                   "instanceUuid": payload["instanceUuid"], "existingOnly": True, "bindings": bindings}
        previous = self.journal_value()
        if previous and previous != receipt:
            raise PolicyError("DIRECTORY_BINDING_RECEIPT_MISMATCH")
        if not previous:
            self.write(self.journal, receipt)
        return receipt

    def verify(self, commands):
        journal = self.journal_value()
        for row in self.rows(commands):
            copy = json.loads(json.dumps(row))
            receipt = journal.get("bindings", {}).get(row["uuid"])
            if receipt and not self.restoring: copy["config"]["pathIdentity"] = receipt["pathIdentity"]
            status = self.observe(copy)
            if status["status"] != "VERIFIED": raise PolicyError(status["reason"])

    def remove_anchor(self, entry):
        target = Path(entry["anchor"])
        if target != self.anchor(entry["resourceuuid"], entry["pathIdentity"]) or target.is_symlink():
            raise PolicyError("DIRECTORY_BINDING_UNSAFE")
        if target.exists():
            if subprocess.run(["findmnt", "-n", "-M", str(target)], capture_output=True).returncode == 0:
                if target.stat().st_ino != entry["pathIdentity"]["inode"]:
                    raise PolicyError("DIRECTORY_BINDING_IDENTITY_CHANGED")
                checked(["umount", str(target)])
            target.rmdir()

    def rollback(self):
        journal = self.journal_value()
        before = journal.get("before", {"version": 1, "records": {}})
        current = self.registered()
        old_anchors = {v["anchor"] for v in before["records"].values()}
        # Source identity checks precede any restoration of physical metadata.
        for entry in before["records"].values():
            row = {"uuid": entry["resourceuuid"], "config": {"pathBindingVersion": 1,
                   "volumeMountPath": str(self.managed / entry["volumeuuid"]), "relativeSharePath": entry["relativepath"],
                   "backingPath": str(self.managed / entry["volumeuuid"] / entry["relativepath"]), "pathIdentity": entry["pathIdentity"]}}
            self.inspect(row)
        for entry in current["records"].values():
            if entry["anchor"] not in old_anchors: self.remove_anchor(entry)
        if self.registry.exists() or before["records"]: self.write(self.registry, before)
        retained = []
        known = {(x["volume"], x["relative"]) for x in journal.get("created", [])}
        for intent in journal.get("intents", []):
            if (intent["volume"], intent["relative"]) not in known and (Path(intent["volume"]) / intent["relative"]).exists():
                raise PolicyError("DIRECTORY_CREATION_UNCONFIRMED")
        for entry in reversed(journal.get("created", [])):
            relative = relative_file_share_path(entry["relative"])
            root = Path(entry["volume"])
            if root.parent != self.managed: raise PolicyError("DIRECTORY_BINDING_UNSAFE")
            probe = {"config": {"relativeSharePath": relative, "volumeMountPath": str(root),
                                "backingPath": str(root / relative), "pathIdentity": {"filesystemUuid": entry["filesystemUuid"],
                                "volumeRootInode": entry["volumeRootInode"], "inode": entry["inode"]}}}
            _, _, observed_fd, _ = self.volume(probe)
            os.close(observed_fd)
            target = root / relative
            if not target.exists(): continue
            fd = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                mid, device = self.mnt_id(fd), os.fstat(fd).st_dev
                for part in relative.split("/")[:-1]:
                    child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                    os.close(fd); fd = child
                    if self.mnt_id(fd) != mid or os.fstat(fd).st_dev != device: raise PolicyError("DIRECTORY_MOUNT_BOUNDARY")
                leaf = relative.split("/")[-1]
                info = os.stat(leaf, dir_fd=fd, follow_symlinks=False)
                if not stat.S_ISDIR(info.st_mode) or info.st_ino != entry["inode"]:
                    raise PolicyError("DIRECTORY_PATH_IDENTITY_CHANGED")
                try: os.rmdir(leaf, dir_fd=fd)
                except OSError as error:
                    import errno
                    if error.errno not in (errno.ENOTEMPTY, errno.EEXIST): raise
                    retained.append(str(target))
            finally: os.close(fd)
        journal["retained"] = retained; self.write(self.journal, journal)
        return retained

    def finalize(self, commands):
        current = self.registered()
        for op, value in commands.items():
            if op not in ("nfs export apply", "smb share apply"): continue
            protocol = "NFS" if op.startswith("nfs") else "SMB"
            alive = {r["uuid"] for r in value.get("exports", value.get("shares", []))
                     if self.bound(r) and r.get("state") not in ("Disabled", "Destroyed", "Error")}
            for key, entry in list(current["records"].items()):
                if entry["protocol"] == protocol and key not in alive:
                    self.remove_anchor(entry); del current["records"][key]
        active = {v["anchor"] for v in current["records"].values()}
        for entry in self.journal_value().get("before", {}).get("records", {}).values():
            if entry["anchor"] not in active: self.remove_anchor(entry)
        if self.registry.exists() or current["records"]: self.write(self.registry, current)


if __name__=="__main__":
    import sys
    try: main()
    except (PolicyError,OSError,ValueError,KeyError,subprocess.SubprocessError) as error:
        print(json.dumps({"code":getattr(error,"code","DIRECTORY_OBSERVATION_UNAVAILABLE")}))
        sys.exit(1)
