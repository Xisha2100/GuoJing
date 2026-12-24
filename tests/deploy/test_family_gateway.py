"""Local, disposable certificates only. No DNS, ECS, device or external API required."""

import json
import os
import subprocess
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
from deploy.install_clients import validate

from deploy import family_ca
from guojing.infrastructure.runtime import API_SOCKET, CLIENT_MAP
from guojing.operations.enrollment import enrolled_installations

DEPLOY = Path(__file__).resolve().parents[2] / "deploy"


def phone(
    installation: str,
    *,
    curve: ec.EllipticCurve | None = None,
    extra: bool = False,
    extension: bool = False,
) -> tuple[bytes, str]:
    key = ec.generate_private_key(curve or ec.SECP256R1())
    subject = [x509.NameAttribute(NameOID.COMMON_NAME, installation)]
    if extra:
        subject.append(x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Extra"))
    builder = x509.CertificateSigningRequestBuilder().subject_name(x509.Name(subject))
    if extension:
        builder = builder.add_extension(x509.BasicConstraints(ca=True, path_length=0), True)
    csr = builder.sign(key, hashes.SHA256()).public_bytes(serialization.Encoding.PEM)
    return csr, family_ca.fingerprint(key.public_key())


def test_offline_pair_renew_revoke_and_validate_both_consumers(tmp_path: Path) -> None:
    directory = tmp_path / "offline"
    password = os.urandom(24).hex().encode()
    family_ca.initialize(directory, password)
    key = directory / "client-ca.key"
    assert key.stat().st_mode & 0o777 == 0o600
    assert b"BEGIN ENCRYPTED PRIVATE KEY" in key.read_bytes()
    ca = x509.load_pem_x509_certificate((directory / "client-ca.pem").read_bytes())
    assert ca.extensions.get_extension_for_class(x509.BasicConstraints).value.path_length == 0
    ledger = directory / "ledger.json"
    mapping = directory / "clients.map"
    validate(mapping.read_bytes())
    first, second = str(uuid4()), str(uuid4())
    a, b = phone(first), phone(second)

    def issue(slot: str, identity: str, pairing: tuple[bytes, str], renew: bool = False) -> str:
        pem = family_ca.issue(
            directory,
            password,
            json.loads(ledger.read_bytes()),
            slot,
            pairing[0],
            identity,
            pairing[1],
            renew=renew,
        )
        assert pem.read_bytes().count(b"BEGIN CERTIFICATE") == 1
        cert = x509.load_pem_x509_certificate(pem.read_bytes())
        cert.verify_directly_issued_by(ca)
        assert cert.subject == x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, identity)])
        assert not cert.extensions.get_extension_for_class(x509.BasicConstraints).value.ca
        usage = cert.extensions.get_extension_for_class(x509.KeyUsage).value
        assert usage.digital_signature and not usage.key_cert_sign
        assert list(cert.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value) == [
            ExtendedKeyUsageOID.CLIENT_AUTH
        ]
        assert datetime.now(UTC) + timedelta(days=364) < cert.not_valid_after_utc
        assert cert.not_valid_after_utc <= datetime.now(UTC) + timedelta(days=365)
        number = f"{cert.serial_number:X}"
        validate(mapping.read_bytes())
        assert f"{number} {identity};" in mapping.read_text()
        return number

    old = issue("A", first, a)
    issue("B", second, b)
    assert enrolled_installations(mapping) == {UUID(first), UUID(second)}
    with pytest.raises(ValueError):
        issue("A", first, phone(first), renew=True)
    new = issue("A", first, a, renew=True)
    assert old not in mapping.read_text() and new in mapping.read_text()
    family_ca.revoke(directory, json.loads(ledger.read_bytes()), "A")
    assert enrolled_installations(mapping) == {UUID(second)}
    with pytest.raises(ValueError):
        issue("A", first, a)
    family_ca.revoke(directory, json.loads(ledger.read_bytes()), "B")
    assert mapping.read_bytes() == b""


def test_request_must_match_phone_key_signature_and_canonical_identity() -> None:
    installation = "12345678-1234-4234-8123-123456789abc"
    request, fingerprint = phone(installation)
    family_ca.verified_request(request, installation, fingerprint.upper())
    der = x509.load_pem_x509_csr(request).public_bytes(serialization.Encoding.DER)
    for buf, expected_id, expected_fp in (
        (request, str(uuid4()), fingerprint),
        (request, installation, "00" * 32),
        (request + request, installation, fingerprint),
        (der[:-1] + bytes([der[-1] ^ 1]), installation, fingerprint),
    ):
        with pytest.raises(ValueError):
            family_ca.verified_request(buf, expected_id, expected_fp)
    for buf, fp in (
        phone(installation, curve=ec.SECP384R1()),
        phone(installation, extra=True),
        phone(installation, extension=True),
    ):
        with pytest.raises(ValueError):
            family_ca.verified_request(buf, installation, fp)
    for identity in ("12345678-1234-1234-8123-123456789abc", installation.upper()):
        buf, fp = phone(identity)
        with pytest.raises(ValueError):
            family_ca.verified_request(buf, identity, fp)


def test_map_rejects_duplicate_or_untrusted_directives(tmp_path: Path) -> None:
    first, second, third = str(uuid4()), str(uuid4()), str(uuid4())
    line = f"{'1' * 40} {first};\n"
    for data in (
        "default value;\n",
        line + line,
        line + f"{'1' * 40} {second};\n",
        line + f"{'2' * 40} {first};\n",
        line + f"{'2' * 40} {second};\n{'3' * 40} {third};\n",
        f"{'1' * 40} 12345678-1234-1234-8123-123456789abc;\n",
    ):
        with pytest.raises(ValueError):
            validate(data.encode())
        target = tmp_path / "clients.map"
        target.write_text(data)
        with pytest.raises(ValueError):
            enrolled_installations(target)


def test_deployment_keeps_uds_and_mtls_boundaries() -> None:
    for script in DEPLOY.glob("*.sh"):
        subprocess.run(["bash", "-n", str(script)], check=True)
    nginx = (DEPLOY / "nginx.conf.template").read_text()
    for expected in (
        "ssl_verify_client on;",
        "ssl_session_cache off;",
        "ssl_session_tickets off;",
        "ssl_reject_handshake on;",
        f"server unix:{API_SOCKET};",
        f"include {CLIENT_MAP};",
        "proxy_set_header X-Guojing-Installation $guojing_installation;",
        'if ($guojing_installation = "") { return 403; }',
        "add_header X-Guojing-Error installation_denied always;",
        "proxy_request_buffering off;",
        "proxy_buffering off;",
        "proxy_max_temp_file_size 0;",
    ):
        assert expected in nginx
    assert "listen 80" not in nginx and nginx.count("proxy_pass ") == 1
    release = (DEPLOY / "release.sh").read_text()
    assert f"--unix-socket {API_SOCKET}" in release
    assert (
        "8000" not in release
        and "backup" not in release
        and "prune" not in release.split("trap fail_closed ERR")[1]
    )
    unit = (DEPLOY / "systemd" / "guojing.service").read_text()
    assert "guojing.operations.serve" in unit and "RuntimeDirectoryMode=0750" in unit
    assert "Group=guojing-proxy" in unit and "MemorySwapMax=0" in unit
    assert "--dns-rfc2136" in (DEPLOY / "install-ingress.sh").read_text()
