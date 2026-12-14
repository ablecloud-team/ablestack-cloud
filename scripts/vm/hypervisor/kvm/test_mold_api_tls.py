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

"""Exercise temporary Host-to-Mold API TLS behavior against real HTTPS endpoints."""

import contextlib
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import io
import ipaddress
import json
import os
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from urllib.error import URLError
from urllib.parse import parse_qs, urlsplit
from urllib.request import urlopen

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

import netbackup_host_setup as netbackup


DIRECTORY = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("veeam_api_tls_config", DIRECTORY / "veeam-host-config.py")
veeam = importlib.util.module_from_spec(spec)
spec.loader.exec_module(veeam)


class MoldHandler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def api(self):
        params = parse_qs(urlsplit(self.path).query)
        if self.command == "POST":
            params.update(parse_qs(self.rfile.read(int(self.headers.get("Content-Length", "0"))).decode()))
        command = params.get("command", [""])[0]
        body = ({command.lower() + "response": {"success": True}} if command
                else {"errorresponse": {"errorcode": 401}})
        data = json.dumps(body).encode()
        self.send_response(200 if command else 401)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_POST = api


class MoldApiTlsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        cls.root = Path(temporary.name)
        cls.urls = {}
        cls.certificates = {}
        for kind in ("valid", "expired", "wrong-address"):
            key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
            name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "mold.example")])
            now = datetime.now(timezone.utc)
            names = ([x509.IPAddress(ipaddress.ip_address("127.0.0.1"))] if kind != "wrong-address"
                     else [x509.DNSName("other.example")])
            certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                           .public_key(key.public_key()).serial_number(x509.random_serial_number())
                           .not_valid_before(now - timedelta(days=2))
                           .not_valid_after(now + timedelta(days=1) if kind != "expired" else now - timedelta(days=1))
                           .add_extension(x509.SubjectAlternativeName(names), critical=False).sign(key, hashes.SHA256()))
            cert, private_key = cls.root / (kind + ".crt"), cls.root / (kind + ".key")
            cert.write_bytes(certificate.public_bytes(serialization.Encoding.PEM))
            cls.certificates[kind] = cert
            private_key.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                                     serialization.NoEncryption()))
            server = ThreadingHTTPServer(("127.0.0.1", 0), MoldHandler)
            cls.addClassCleanup(server.server_close)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, private_key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            worker = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.05}, daemon=True)
            worker.start()
            cls.addClassCleanup(worker.join, 5)
            cls.addClassCleanup(server.shutdown)
            cls.urls[kind] = f"https://127.0.0.1:{server.server_port}/client/api"

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name)
        self.bundle = self.work / "system-bundle.crt"
        original_roots = "".join(ssl.DER_cert_to_PEM_cert(cert) for cert in ssl.create_default_context().get_ca_certs(binary_form=True))
        self.bundle.write_text(original_roots)
        self.addCleanup(patch.stopall)
        patch.dict(os.environ, SSL_CERT_FILE=str(self.bundle), CURL_CA_BUNDLE=str(self.bundle),
                   NO_PROXY="127.0.0.1", no_proxy="127.0.0.1").start()

    def test_preconfiguration_accepts_template_certificates_without_registering_system_trust(self):
        for kind in ("valid", "expired", "wrong-address"):
            url = self.urls[kind]
            with self.subTest(kind=kind), patch.object(subprocess, "run") as run, \
                    contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(URLError):
                    urlopen(url, timeout=5)
                response = netbackup.invoke_mold_api("GET", "listHosts", {}, url, "synthetic-key", "synthetic-secret")
                self.assertTrue(response["listhostsresponse"]["success"])
                api = veeam.MoldApi(SimpleNamespace(mold_url=url, admin_apikey="synthetic-key", admin_secretkey="synthetic-secret"))
                self.assertTrue(api.call("listHosts")["success"])
                run.assert_not_called()
                # The exception is local to these API clients, not Python's global HTTPS behavior.
                with self.assertRaises(URLError):
                    urlopen(url, timeout=5)

    def test_explicit_mold_ca_enables_verification_for_backup_clients(self):
        url = self.urls["valid"]
        with patch.dict(os.environ, MOLD_API_CA_FILE=str(self.certificates["valid"])):
            data = netbackup.invoke_mold_api("GET", "listHosts", {}, url, "key", "secret")
            self.assertTrue(data["listhostsresponse"]["success"])
            api = veeam.MoldApi(SimpleNamespace(mold_url=url, admin_apikey="key", admin_secretkey="secret"))
            self.assertTrue(api.call("listHosts")["success"])
            wrong = veeam.MoldApi(SimpleNamespace(mold_url=self.urls["wrong-address"], admin_apikey="key",
                                                  admin_secretkey="secret",
                                                  mold_api_ca_file=str(self.certificates["wrong-address"])))
            with self.assertRaises(veeam.ConfigurationError):
                wrong.call("listHosts")

    def test_preconfiguration_http_keeps_its_existing_transport(self):
        url = "http://mold.example:18080/client/api"
        payload = b'{"listhostsresponse":{"success":true}}'
        with patch.object(subprocess, "run") as run, contextlib.redirect_stderr(io.StringIO()):
            with patch.object(netbackup, "urlopen", return_value=io.BytesIO(payload)) as request:
                self.assertTrue(netbackup.invoke_mold_api("GET", "listHosts", {}, url, "key", "secret")["listhostsresponse"]["success"])
                self.assertNotIn("context", request.call_args.kwargs)
            with patch.object(veeam, "urlopen", return_value=io.BytesIO(payload)) as request:
                api = veeam.MoldApi(SimpleNamespace(mold_url=url, admin_apikey="key", admin_secretkey="secret"))
                self.assertTrue(api.call("listHosts")["success"])
                self.assertNotIn("context", request.call_args.kwargs)
            run.assert_not_called()

    def test_backup_and_restore_shell_calls_use_the_same_temporary_tls_behavior(self):
        notify = self.work / "notify-functions.sh"
        source = (DIRECTORY / "netbackup-host-restore-notify").read_text()
        notify.write_text(source.rsplit('\nmain "$@"', 1)[0])
        scripts = {
            "backup": 'source "$TEST_COMMON"\ninvoke_mold_api GET "$MOLD_URL" listHosts',
            "restore": 'source "$TEST_NOTIFY"\ninvoke_mold_api POST listHosts hostid host-test',
            "restore-form": 'source "$TEST_NOTIFY"\ninvoke_mold_api POST listHosts proof "$TEST_PROOF"',
            "veeam": 'source "$TEST_VEEAM"\nmold_backup_log() { :; }\nmold_backup_cloudstack_api_call listHosts',
        }
        for kind in ("expired", "wrong-address"):
            url = self.urls[kind]
            for caller, script in scripts.items():
                env = dict(os.environ, ADMIN_APIKEY="synthetic-key", ADMIN_SECRETKEY="synthetic-secret",
                           MOLD_URL=url, MOLD_RESTORE_API_URL=url, MOLD_API_URL=url,
                           MOLD_API_KEY="synthetic-key", MOLD_API_SECRET="synthetic-secret",
                           TEST_COMMON=str(DIRECTORY / "netbackup-host-common.sh"), TEST_NOTIFY=str(notify),
                           TEST_VEEAM=str(DIRECTORY / "veeam/mold-backup.lib.sh"), TEST_PROOF="x" * 5000,
                           LOG_FILE=str(self.work / "notify.log"))
                env.pop("MOLD_API_SKIP_TLS_VERIFY", None)
                with self.subTest(kind=kind, caller=caller):
                    result = subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20)
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertTrue(json.loads(result.stdout)["listhostsresponse"]["success"])
                    env["MOLD_API_SKIP_TLS_VERIFY"] = "false"
                    result = subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20)
                    self.assertNotEqual(0, result.returncode)


if __name__ == "__main__":
    unittest.main()
