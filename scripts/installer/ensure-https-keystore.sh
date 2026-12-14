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
CA_TRUST_ANCHOR="${CA_TRUST_ANCHOR:-/etc/pki/ca-trust/source/anchors/mold-root-ca.crt}"
LEGACY_CA_TRUST_ANCHOR="${LEGACY_CA_TRUST_ANCHOR:-/etc/pki/ca-trust/source/anchors/mold-selfsigned.crt}"
KEYSTORE_ALIAS="ABLECLOUD MOLD"
ROOT_CA_CN="ABLECLOUD MOLD Root CA"
ROOT_CA_DAYS=18250
SERVER_CERT_DAYS=3650
LEGACY_SERVER_CERT_DAYS=800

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

KS_DIR=$(dirname "$KEYSTORE_PATH")
ROOT_CA_KEY="${KS_DIR}/mold-root-ca.key"
ROOT_CA_CRT="${KS_DIR}/mold-root-ca.crt"

set_cloud_perms() {
    local file_path="$1"
    local mode="$2"
    if [ "$(id -u)" -eq 0 ] && id cloud >/dev/null 2>&1; then
        chown root:cloud "$file_path"
    fi
    chmod "$mode" "$file_path"
}

sync_ca_trust_anchor() {
    if [ "$(id -u)" -ne 0 ]; then
        return 0
    fi
    local anchor_dir
    anchor_dir=$(dirname "$CA_TRUST_ANCHOR")
    if [ ! -d "$anchor_dir" ] || ! command -v update-ca-trust >/dev/null 2>&1; then
        return 0
    fi
    local changed="false"
    if [ -n "$LEGACY_CA_TRUST_ANCHOR" ] && [ -e "$LEGACY_CA_TRUST_ANCHOR" ]; then
        rm -f "$LEGACY_CA_TRUST_ANCHOR"
        changed="true"
    fi
    if [ -s "$ROOT_CA_CRT" ]; then
        if [ ! -f "$CA_TRUST_ANCHOR" ] || ! cmp -s "$ROOT_CA_CRT" "$CA_TRUST_ANCHOR"; then
            cp -f "$ROOT_CA_CRT" "$CA_TRUST_ANCHOR"
            chmod 0644 "$CA_TRUST_ANCHOR"
            changed="true"
        fi
    fi
    if [ "$changed" = "true" ]; then
        update-ca-trust extract || true
    fi
}

OPENSSL_BIN=""
if command -v openssl >/dev/null 2>&1; then
    OPENSSL_BIN=$(command -v openssl)
fi
if [ -z "$OPENSSL_BIN" ]; then
    if [ -s "$KEYSTORE_PATH" ] && [ -s "$ROOT_CA_KEY" ] && [ -s "$ROOT_CA_CRT" ]; then
        echo "WARNING: openssl not found; skipping HTTPS certificate renewal check." >&2
        sync_ca_trust_anchor
        exit 0
    fi
    echo "ERROR: openssl not found; cannot generate Mold Root CA and HTTPS keystore." >&2
    exit 1
fi

KEYTOOL_BIN=""
if command -v keytool >/dev/null 2>&1; then
    KEYTOOL_BIN=$(command -v keytool)
elif [ -x "/usr/bin/keytool" ]; then
    KEYTOOL_BIN="/usr/bin/keytool"
elif [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/keytool" ]; then
    KEYTOOL_BIN="${JAVA_HOME}/bin/keytool"
fi

generate_random_password() {
    local pass=""
    pass=$("$OPENSSL_BIN" rand -hex 16 2>/dev/null || true)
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

ensure_root_ca() {
    if [ -s "$ROOT_CA_KEY" ] && [ -s "$ROOT_CA_CRT" ]; then
        return 0
    fi
    local tmp_ca_key="${TMP_DIR}/mold-root-ca.key"
    local tmp_ca_crt="${TMP_DIR}/mold-root-ca.crt"
    local ca_conf="${TMP_DIR}/mold-root-ca.cnf"

    cat > "$ca_conf" <<EOF
[req]
distinguished_name = dn
x509_extensions = v3_ca
prompt = no

[dn]
C = KR
O = ABLECLOUD
OU = ABLESTACK
CN = ${ROOT_CA_CN}

[v3_ca]
basicConstraints = critical, CA:true, pathlen:0
keyUsage = critical, digitalSignature, cRLSign, keyCertSign
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid:always,issuer
EOF

    "$OPENSSL_BIN" genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:4096 -out "$tmp_ca_key" >/dev/null 2>&1
    "$OPENSSL_BIN" req -new -x509 -sha256 -days "$ROOT_CA_DAYS" \
        -key "$tmp_ca_key" -config "$ca_conf" -extensions v3_ca -out "$tmp_ca_crt" >/dev/null 2>&1

    set_cloud_perms "$tmp_ca_key" 0640
    set_cloud_perms "$tmp_ca_crt" 0644
    mv -f "$tmp_ca_key" "$ROOT_CA_KEY"
    mv -f "$tmp_ca_crt" "$ROOT_CA_CRT"
    echo "Generated Mold Root CA at '$ROOT_CA_CRT'."
}

is_legacy_selfsigned_keystore() {
    if [ ! -s "$KEYSTORE_PATH" ] || [ -z "$KEYSTORE_PASS" ] || [[ "$KEYSTORE_PASS" == ENC\(* ]] || [ -z "$KEYTOOL_BIN" ]; then
        return 1
    fi
    local kt_out owner issuer
    kt_out=$("$KEYTOOL_BIN" -J-Duser.language=en -J-Duser.country=US -list -v -alias "$KEYSTORE_ALIAS" -keystore "$KEYSTORE_PATH" -storepass "$KEYSTORE_PASS" 2>/dev/null || true)
    if [ -z "$kt_out" ]; then
        return 1
    fi
    owner=$(printf '%s\n' "$kt_out" | grep -m1 '^Owner:' | sed 's/^Owner:[[:space:]]*//' || true)
    issuer=$(printf '%s\n' "$kt_out" | grep -m1 '^Issuer:' | sed 's/^Issuer:[[:space:]]*//' || true)
    if [ -z "$owner" ] || [ "$owner" != "$issuer" ]; then
        return 1
    fi
    case "$owner" in
        *"O=ABLECLOUD"*|*"O=\"ABLECLOUD\""*)
            ;;
        *)
            return 1
            ;;
    esac
    case "$owner" in
        *"OU=ABLESTACK"*|*"OU=\"ABLESTACK\""*)
            ;;
        *)
            return 1
            ;;
    esac
    case "$owner" in
        *"CN=${ROOT_CA_CN}"*)
            return 1
            ;;
    esac
    return 0
}

certificate_date_epoch() {
    LC_ALL=C date -u -d "$1" +%s 2>/dev/null || LC_ALL=C date -j -u -f '%b %e %T %Y %Z' "$1" +%s
}

is_expired_mold_keystore() {
    if [ -L "$KEYSTORE_PATH" ] || [ -z "$KEYSTORE_PASS" ] || [[ "$KEYSTORE_PASS" == ENC\(* ]] || [ -z "$KEYTOOL_BIN" ]; then
        return 1
    fi

    # Only replace a single-entry keystore with the profile emitted by this script.
    local listing cert subject san dates start end
    listing=$(KS_PASS="$KEYSTORE_PASS" "$KEYTOOL_BIN" -J-Duser.language=en -J-Duser.country=US \
        -list -keystore "$KEYSTORE_PATH" -storepass:env KS_PASS 2>/dev/null) || return 1
    grep -Fxq 'Keystore type: PKCS12' <<< "$listing" || return 1
    grep -Fxq 'Your keystore contains 1 entry' <<< "$listing" || return 1
    grep -Eiq "^${KEYSTORE_ALIAS}, .*PrivateKeyEntry," <<< "$listing" || return 1
    cert=$(KS_PASS="$KEYSTORE_PASS" "$KEYTOOL_BIN" -exportcert -rfc -alias "$KEYSTORE_ALIAS" \
        -keystore "$KEYSTORE_PATH" -storepass:env KS_PASS 2>/dev/null) || return 1

    dates=$("$OPENSSL_BIN" x509 -noout -dates <<< "$cert") || return 1
    end=$(certificate_date_epoch "$(sed -n 's/^notAfter=//p' <<< "$dates")") || return 1
    (( end <= $(date +%s) )) || return 1
    "$OPENSSL_BIN" verify -no_check_time -purpose sslserver -trusted "$ROOT_CA_CRT" >/dev/null 2>&1 <<< "$cert" || return 1
    subject=$("$OPENSSL_BIN" x509 -noout -subject -nameopt RFC2253 <<< "$cert") || return 1
    [[ "$subject" =~ ^subject=[[:space:]]*CN=[A-Za-z0-9._-]+,OU=ABLESTACK,O=ABLECLOUD,C=KR$ ]] || return 1
    san=$("$OPENSSL_BIN" x509 -noout -ext subjectAltName <<< "$cert") || return 1
    grep -Eq '(^|[[:space:]])DNS:localhost, IP Address:127\.0\.0\.1(,|$)' <<< "$san" || return 1
    start=$(certificate_date_epoch "$(sed -n 's/^notBefore=//p' <<< "$dates")") || return 1
    (( end - start == SERVER_CERT_DAYS * 86400 || end - start == LEGACY_SERVER_CERT_DAYS * 86400 ))
}

issue_server_keystore() {
    local short_host fqdn_host cn_raw cn
    short_host=$(hostname -s 2>/dev/null || hostname 2>/dev/null || echo "localhost")
    fqdn_host=$(hostname -f 2>/dev/null || echo "$short_host")
    cn_raw="${fqdn_host:-$short_host}"
    cn=$(printf '%s' "${cn_raw:-localhost}" | tr -cd 'A-Za-z0-9._-')
    cn="${cn:-localhost}"

    local san_list=("DNS:localhost" "IP:127.0.0.1")
    add_san() {
        local candidate="$1"
        [ -z "$candidate" ] && return 0
        local existing
        for existing in "${san_list[@]}"; do
            if [ "$existing" = "$candidate" ]; then
                return 0
            fi
        done
        san_list+=("$candidate")
    }

    if [[ "$short_host" =~ ^[A-Za-z0-9._-]+$ ]]; then
        add_san "DNS:${short_host}"
    fi
    if [[ "$fqdn_host" =~ ^[A-Za-z0-9._-]+$ ]]; then
        add_san "DNS:${fqdn_host}"
    fi

    if command -v ip >/dev/null 2>&1; then
        while IFS= read -r addr; do
            [ -z "$addr" ] && continue
            case "$addr" in
                127.*|169.254.*|::1|fe80:*|FE80:*)
                    continue
                    ;;
                *)
                    add_san "IP:${addr}"
                    ;;
            esac
        done < <(ip -o addr show scope global 2>/dev/null | awk '{print $4}' | cut -d/ -f1 || true)
    fi

    local san_ext
    san_ext=$(IFS=,; echo "${san_list[*]}")

    local srv_conf="${TMP_DIR}/mold-server.cnf"
    local srv_key="${TMP_DIR}/mold-server.key"
    local srv_csr="${TMP_DIR}/mold-server.csr"
    local srv_crt="${TMP_DIR}/mold-server.crt"
    local tmp_ks="${TMP_DIR}/cloud.jks"

    cat > "$srv_conf" <<EOF
[req]
distinguished_name = dn
req_extensions = v3_req
prompt = no

[dn]
C = KR
O = ABLECLOUD
OU = ABLESTACK
CN = ${cn}

[v3_req]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth
subjectKeyIdentifier = hash
subjectAltName = ${san_ext}

[v3_server]
basicConstraints = critical, CA:false
keyUsage = critical, digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth
subjectKeyIdentifier = hash
authorityKeyIdentifier = keyid,issuer
subjectAltName = ${san_ext}
EOF

    "$OPENSSL_BIN" genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$srv_key" >/dev/null 2>&1
    "$OPENSSL_BIN" req -new -key "$srv_key" -config "$srv_conf" -out "$srv_csr" >/dev/null 2>&1
    "$OPENSSL_BIN" x509 -req -sha256 -days "$SERVER_CERT_DAYS" \
        -in "$srv_csr" \
        -CA "$ROOT_CA_CRT" -CAkey "$ROOT_CA_KEY" -CAserial "${TMP_DIR}/ca.srl" -CAcreateserial \
        -extfile "$srv_conf" -extensions v3_server \
        -out "$srv_crt" >/dev/null 2>&1
    "$OPENSSL_BIN" verify -purpose sslserver -trusted "$ROOT_CA_CRT" "$srv_crt" >/dev/null

    KS_PASS="$KEYSTORE_PASS" "$OPENSSL_BIN" pkcs12 -export \
        -inkey "$srv_key" \
        -in "$srv_crt" \
        -certfile "$ROOT_CA_CRT" \
        -name "$KEYSTORE_ALIAS" \
        -out "$tmp_ks" \
        -passout env:KS_PASS >/dev/null 2>&1

    if [ -n "$KEYTOOL_BIN" ] && ! "$KEYTOOL_BIN" -list -keystore "$tmp_ks" -storepass "$KEYSTORE_PASS" >/dev/null 2>&1; then
        KS_PASS="$KEYSTORE_PASS" "$OPENSSL_BIN" pkcs12 -export \
            -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 \
            -inkey "$srv_key" \
            -in "$srv_crt" \
            -certfile "$ROOT_CA_CRT" \
            -name "$KEYSTORE_ALIAS" \
            -out "$tmp_ks" \
            -passout env:KS_PASS >/dev/null 2>&1
        "$KEYTOOL_BIN" -list -keystore "$tmp_ks" -storepass "$KEYSTORE_PASS" >/dev/null 2>&1
    fi

    set_cloud_perms "$tmp_ks" 0640
    mv -f "$tmp_ks" "$KEYSTORE_PATH"
    echo "Issued Mold Root CA-signed HTTPS keystore at '$KEYSTORE_PATH' (CN=${cn}, SAN=${san_ext})."
}

update_keystore_password_in_props() {
    local tmp_props="${TMP_DIR}/server.properties.tmp"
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
    ' "$SERVER_PROPERTIES" > "$tmp_props"
    set_cloud_perms "$tmp_props" 0640
    mv -f "$tmp_props" "$SERVER_PROPERTIES"
}

RENEW_MOLD="false"
if [ -s "$KEYSTORE_PATH" ] && [ -s "$ROOT_CA_KEY" ] && [ -s "$ROOT_CA_CRT" ]; then
    if ! is_expired_mold_keystore; then
        sync_ca_trust_anchor
        exit 0
    fi
    RENEW_MOLD="true"
fi

mkdir -p "$KS_DIR"
TMP_DIR=$(mktemp -d "${KS_DIR}/.mold-https-tmp.XXXXXX")
chmod 0700 "$TMP_DIR"
trap 'rm -rf "$TMP_DIR"' EXIT

if [ "$RENEW_MOLD" = "true" ]; then
    echo "Renewing expired Mold HTTPS certificate at '$KEYSTORE_PATH' using the existing Root CA."
    issue_server_keystore
    sync_ca_trust_anchor
    exit 0
fi

if [ ! -s "$KEYSTORE_PATH" ]; then
    ensure_root_ca
    if [[ "$KEYSTORE_PASS" == ENC\(* ]]; then
        echo "WARNING: https.keystore.password is encrypted and keystore '$KEYSTORE_PATH' does not exist; skipping keystore generation." >&2
        sync_ca_trust_anchor
        exit 0
    fi
    GENERATED_PASS="false"
    if [ -z "$KEYSTORE_PASS" ] || [ "$KEYSTORE_PASS" = "vmops.com" ]; then
        KEYSTORE_PASS=$(generate_random_password)
        GENERATED_PASS="true"
    fi
    issue_server_keystore
    if [ "$GENERATED_PASS" = "true" ]; then
        update_keystore_password_in_props
    fi
    sync_ca_trust_anchor
    exit 0
fi

# Keystore exists, but Root CA key/cert is missing:
# upgrade legacy auto-generated self-signed keystore in-place (keeping password),
# while preserving custom/commercial or encrypted keystores untouched.
UPGRADE_LEGACY="false"
if [ ! -s "$ROOT_CA_CRT" ] || [ ! -s "$ROOT_CA_KEY" ]; then
    if is_legacy_selfsigned_keystore; then
        UPGRADE_LEGACY="true"
    fi
fi

ensure_root_ca
if [ "$UPGRADE_LEGACY" = "true" ]; then
    issue_server_keystore
fi
sync_ca_trust_anchor
