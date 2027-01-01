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

"""Check the Europa VM deployment classes in a staged management JAR.

Usage: python3 verify_vm_deploy.py qualified.jar staged.jar
The reference must be a trusted build of the intended version. This check
compares exact class bytes, including generated classes, before installation.
"""
import argparse
import hashlib
import sys
import zipfile

FAMILIES = (
    "org/apache/cloudstack/api/command/user/vm/BaseDeployVMCmd",
    "com/cloud/vm/ConsoleBootstrap",
    "com/cloud/vm/UserVmManagerImpl",
    "com/cloud/network/NetworkModelImpl",
    "com/cloud/network/router/CommandSetupHelper",
    "org/apache/cloudstack/storage/configdrive/ConfigDriveBuilder",
)


def inventory(path):
    result = {}
    with zipfile.ZipFile(path) as jar:
        for item in jar.infolist():
            name = item.filename
            if not name.endswith(".class") or name[:-6].split("$", 1)[0] not in FAMILIES:
                continue
            if name in result:
                raise ValueError(f"{path}: duplicate {name}")
            data = jar.read(item)
            if not data.startswith(b"\xca\xfe\xba\xbe"):
                raise ValueError(f"{path}: invalid class {name}")
            result[name] = hashlib.sha256(data).hexdigest()
    missing = sorted(f + ".class" for f in FAMILIES if f + ".class" not in result)
    if missing:
        raise ValueError(f"{path}: missing {', '.join(missing)}")
    return result


def verify(reference, staged):
    expected, actual = inventory(reference), inventory(staged)
    changed = sorted(k for k in expected.keys() | actual.keys() if expected.get(k) != actual.get(k))
    if changed:
        raise ValueError("VM deployment class mismatch: " + ", ".join(changed))
    return len(actual)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reference")
    parser.add_argument("staged")
    args = parser.parse_args()
    try:
        print(f"Verified {verify(args.reference, args.staged)} VM deployment classes")
    except (ValueError, OSError, zipfile.BadZipFile) as error:
        sys.exit(str(error))
