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

SERVER_PROPERTIES="${SERVER_PROPERTIES:-/etc/cloudstack/management/server.properties}"
CA_TRUST_ANCHOR="/etc/pki/ca-trust/source/anchors/mold-selfsigned.crt"
KEYSTORE_ALIAS="ABLECLOUD MOLD"

if [ ! -f "$SERVER_PROPERTIES" ]; then
    exit 0
fi

read_prop() {
    local key="$1"
    local default_val="$2"
    local val
    val=$(grep -E "^[[:space:]]*${key}[[:space:]]*=" "$SERVER_PROPERTIES" | tail -n 1 | cut -d'=' -f2- | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' || true)
    if [ -n "$val" ]; then
        printf '%s\n' "$val"
    else
        printf '%s\n' "$default_val"
    fi
}

HTTPS_ENABLE=$(read_prop "https.enable" "false" | tr '[:upper:]' '[:lower:]')
if [ "$HTTPS_ENABLE" != "true" ]; then
    exit 0
fi

KEYSTORE_PATH=$(read_prop "https.keystore" "/etc/cloudstack/management/cloud.jks")
KEYSTORE_PASS=$(read_prop "https.keystore.password" "")

if [ -s "$KEYSTORE_PATH" ]; then
    exit 0
fi

if [[ "$KEYSTORE_PASS" == ENC\(* ]]; then
    echo "WARNING: https.keystore.password is encrypted and keystore '$KEYSTORE_PATH' does not exist; skipping auto-generation." >&2
    exit 0
fi

generate_random_password() {
    local pass=""
    if command -v openssl >/dev/null 2>&1; then
        pass=$(openssl rand -hex 16 2>/dev/null || true)
    fi
    if [ -z "$pass" ] && command -v python3 >/dev/null 2>&1; then
        pass=$(python3 -c 'import secrets; print(secrets.token_hex(16))' 2>/dev/null || true)
    fi
    if [ -z "$pass" ] && [ -r /dev/urandom ]; then
        pass=$(od -An -tx1 -N16 /dev/urandom | tr -d ' \n' || true)
    fi
    if [ "${#pass}" -lt 16 ]; then
        echo "ERROR: Failed to generate random keystore password." >&2
        return 1
    fi
    printf '%s\n' "$pass"
}

GENERATED_PASS="false"
if [ -z "$KEYSTORE_PASS" ] || [ "$KEYSTORE_PASS" = "vmops.com" ]; then
    KEYSTORE_PASS=$(generate_random_password)
    GENERATED_PASS="true"
fi

KEYTOOL_BIN=""
if command -v keytool >/dev/null 2>&1; then
    KEYTOOL_BIN=$(command -v keytool)
elif [ -x "/usr/bin/keytool" ]; then
    KEYTOOL_BIN="/usr/bin/keytool"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/keytool" ]; then
    KEYTOOL_BIN="${JAVA_HOME}/bin/keytool"
fi

if [ -z "$KEYTOOL_BIN" ]; then
    echo "ERROR: keytool not found; cannot generate self-signed keystore at '$KEYSTORE_PATH'." >&2
    exit 1
fi

SHORT_HOST=$(hostname -s 2>/dev/null || hostname 2>/dev/null || echo "localhost")
FQDN_HOST=$(hostname -f 2>/dev/null || echo "$SHORT_HOST")
CN_RAW="${FQDN_HOST:-$SHORT_HOST}"
CN=$(printf '%s' "${CN_RAW:-localhost}" | tr -cd 'A-Za-z0-9._-')
CN="${CN:-localhost}"

SAN_LIST=("dns:localhost" "ip:127.0.0.1")
add_san() {
    local candidate="$1"
    [ -z "$candidate" ] && return 0
    local existing
    for existing in "${SAN_LIST[@]}"; do
        if [ "$existing" = "$candidate" ]; then
            return 0
        fi
    done
    SAN_LIST+=("$candidate")
}

if [[ "$SHORT_HOST" =~ ^[A-Za-z0-9._-]+$ ]]; then
    add_san "dns:${SHORT_HOST}"
fi
if [[ "$FQDN_HOST" =~ ^[A-Za-z0-9._-]+$ ]]; then
    add_san "dns:${FQDN_HOST}"
fi

if command -v ip >/dev/null 2>&1; then
    while IFS= read -r addr; do
        [ -z "$addr" ] && continue
        case "$addr" in
            127.*|169.254.*|::1|fe80:*|FE80:*)
                continue
                ;;
            *)
                add_san "ip:${addr}"
                ;;
        esac
    done < <(ip -o addr show scope global 2>/dev/null | awk '{print $4}' | cut -d/ -f1 || true)
fi

SAN_EXT=$(IFS=,; echo "${SAN_LIST[*]}")

KS_DIR=$(dirname "$KEYSTORE_PATH")
mkdir -p "$KS_DIR"
TMP_KS="${KEYSTORE_PATH}.tmp.$$"
TMP_PROPS=""
trap 'rm -f "$TMP_KS" "$TMP_PROPS"' EXIT

"$KEYTOOL_BIN" -genkeypair \
    -alias "$KEYSTORE_ALIAS" \
    -keyalg RSA \
    -keysize 2048 \
    -sigalg SHA256withRSA \
    -validity 3650 \
    -storetype PKCS12 \
    -dname "CN=${CN}, OU=ABLESTACK, O=ABLECLOUD, C=KR" \
    -ext "SAN=${SAN_EXT}" \
    -keystore "$TMP_KS" \
    -storepass "$KEYSTORE_PASS" \
    -keypass "$KEYSTORE_PASS" \
    -noprompt >/dev/null

if [ "$(id -u)" -eq 0 ] && id cloud >/dev/null 2>&1; then
    chown root:cloud "$TMP_KS"
fi
chmod 0640 "$TMP_KS"

if [ "$GENERATED_PASS" = "true" ]; then
    TMP_PROPS="${SERVER_PROPERTIES}.tmp.$$"
    NEW_KS_PASS="$KEYSTORE_PASS" awk '
    BEGIN { updated = 0 }
    /^[[:space:]]*https\.keystore\.password[[:space:]]*=/ {
        if (!updated) {
            print "https.keystore.password=" ENVIRON["NEW_KS_PASS"]
            updated = 1
        }
        next
    }
    { print }
    END {
        if (!updated) {
            print "https.keystore.password=" ENVIRON["NEW_KS_PASS"]
        }
    }
    ' "$SERVER_PROPERTIES" > "$TMP_PROPS"
    if [ "$(id -u)" -eq 0 ] && id cloud >/dev/null 2>&1; then
        chown root:cloud "$TMP_PROPS"
    fi
    chmod 0640 "$TMP_PROPS"
    mv -f "$TMP_PROPS" "$SERVER_PROPERTIES"
fi

mv -f "$TMP_KS" "$KEYSTORE_PATH"

if [ "$(id -u)" -eq 0 ] && [ -d "/etc/pki/ca-trust/source/anchors" ] && command -v update-ca-trust >/dev/null 2>&1; then
    if "$KEYTOOL_BIN" -exportcert -rfc -alias "$KEYSTORE_ALIAS" -keystore "$KEYSTORE_PATH" -storepass "$KEYSTORE_PASS" -file "$CA_TRUST_ANCHOR" >/dev/null 2>&1; then
        chmod 0644 "$CA_TRUST_ANCHOR"
        update-ca-trust extract || true
    fi
fi

echo "Generated self-signed HTTPS keystore at '$KEYSTORE_PATH' (CN=${CN}, SAN=${SAN_EXT})."
