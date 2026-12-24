"""Offline two-slot client CA. Only transfer public PEM files and clients.map."""

import argparse
import fcntl
import getpass
import hashlib
import json
import os
import re
import sys
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import TypedDict
from uuid import UUID

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID, SignatureAlgorithmOID

PEM = serialization.Encoding.PEM
SLOTS = ("A", "B")


class Entry(TypedDict):
    slot: str
    installation: str
    fingerprint: str
    serial: str
    expires: str
    active: bool


def write_new(path: Path, data: bytes) -> None:
    fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "wb") as out:
        out.write(data)
        out.flush()
        os.fsync(fd)


def serial() -> int:
    # Keep OpenSSL's serial and the Nginx map representation unambiguous (40 hex digits).
    while (number := x509.random_serial_number()) < 1 << 156:
        pass
    return number


def key_usage(*, ca: bool) -> x509.KeyUsage:
    return x509.KeyUsage(
        digital_signature=not ca,
        content_commitment=False,
        key_encipherment=False,
        data_encipherment=False,
        key_agreement=False,
        key_cert_sign=ca,
        crl_sign=ca,
        encipher_only=False,
        decipher_only=False,
    )


def initialize(directory: Path, password: bytes) -> None:
    if len(password) < 16:
        raise ValueError("Use a long passphrase (at least 16 bytes)")
    directory.mkdir(mode=0o700)
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "GuoJing Family Client CA")])
    now = datetime.now(UTC)
    ca = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(serial())
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(key_usage(ca=True), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .sign(key, hashes.SHA256())
    )
    write_new(
        directory / "client-ca.key",
        key.private_bytes(
            PEM, serialization.PrivateFormat.PKCS8, serialization.BestAvailableEncryption(password)
        ),
    )
    write_new(directory / "client-ca.pem", ca.public_bytes(PEM))
    write_new(directory / "ledger.json", b"[]\n")
    write_new(directory / "clients.map", b"")


def verified_request(
    request: bytes,
    installation: str,
    expected: str,
) -> ec.EllipticCurvePublicKey:
    if str(UUID(installation)) != installation or UUID(installation).version != 4:
        raise ValueError("Expected a canonical lowercase installation UUID")
    if len(request) > 4096:
        raise ValueError("Invalid CSR length")
    if request.startswith(b"-----BEGIN"):
        csr = x509.load_pem_x509_csr(request)
        if csr.public_bytes(PEM).strip() != request.replace(b"\r\n", b"\n").strip():
            raise ValueError("Expected one canonical CSR")
    else:
        csr = x509.load_der_x509_csr(request)
        if csr.public_bytes(serialization.Encoding.DER) != request:
            raise ValueError("Expected one DER CSR")
    public_key = csr.public_key()
    if (
        not isinstance(public_key, ec.EllipticCurvePublicKey)
        or not isinstance(public_key.curve, ec.SECP256R1)
        or csr.signature_algorithm_oid != SignatureAlgorithmOID.ECDSA_WITH_SHA256
        or not csr.is_signature_valid
        or csr.subject != x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, installation)])
        or csr.extensions
        or any(attr.oid.dotted_string != "1.2.840.113549.1.9.14" for attr in csr.attributes)
    ):
        raise ValueError("Invalid CSR identity, signature, key or extensions")
    expected = re.sub(r"[:\s]", "", expected).lower()
    if fingerprint(public_key) != expected:
        raise ValueError("Phone public key fingerprint mismatch")
    return public_key


def fingerprint(public_key: ec.EllipticCurvePublicKey) -> str:
    spki = public_key.public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return hashlib.sha256(spki).hexdigest()


def save(directory: Path, entries: list[Entry]) -> None:
    active = [row for row in entries if row["active"]]
    if (
        len({row["installation"] for row in active}) != len(active)
        or len({row["slot"] for row in active}) != len(active)
        or any(row["slot"] not in SLOTS for row in active)
        or len({row["serial"] for row in entries}) != len(entries)
    ):
        raise ValueError("Invalid offline ledger")
    mapping = "".join(f"{row['serial']} {row['installation']};\n" for row in active)
    for filename, data in (
        ("ledger.json", json.dumps(entries, indent=2) + "\n"),
        ("clients.map", mapping),
    ):
        target = directory / filename
        temporary = directory / (filename + ".new")
        write_new(temporary, data.encode("ascii"))
        temporary.replace(target)


def issue(
    directory: Path,
    password: bytes,
    entries: list[Entry],
    slot: str,
    request: bytes,
    installation: str,
    expected: str,
    *,
    renew: bool,
) -> Path:
    public_key = verified_request(request, installation, expected)
    digest = fingerprint(public_key)
    previous = next((e for e in entries if e["active"] and e["slot"] == slot), None)
    if previous:
        if not renew or (previous["installation"], previous["fingerprint"]) != (
            installation,
            digest,
        ):
            raise ValueError("Renew only the same phone and key, otherwise revoke first")
    elif renew or any(
        e["installation"] == installation or e["fingerprint"] == digest for e in entries
    ):
        raise ValueError("Reused installation or key, or no active certificate to renew")
    key = serialization.load_pem_private_key((directory / "client-ca.key").read_bytes(), password)
    ca = x509.load_pem_x509_certificate((directory / "client-ca.pem").read_bytes())
    if (
        not isinstance(key, ec.EllipticCurvePrivateKey)
        or key.public_key() != ca.public_key()
        or ca.extensions.get_extension_for_class(x509.BasicConstraints).value
        != x509.BasicConstraints(ca=True, path_length=0)
    ):
        raise ValueError("Mismatched signing CA")
    ca.verify_directly_issued_by(ca)
    now = datetime.now(UTC)
    expires = now + timedelta(days=365)
    if not ca.not_valid_before_utc <= now < expires <= ca.not_valid_after_utc:
        raise ValueError("CA validity does not cover the requested certificate")
    leaf = (
        x509.CertificateBuilder()
        .subject_name(x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, installation)]))
        .issuer_name(ca.subject)
        .public_key(public_key)
        .serial_number(serial())
        .not_valid_before(max(ca.not_valid_before_utc, now - timedelta(minutes=5)))
        .not_valid_after(expires)
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(key_usage(ca=False), critical=True)
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.CLIENT_AUTH]), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(public_key), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(key.public_key()), critical=False
        )
        .sign(key, hashes.SHA256())
    )
    number = f"{leaf.serial_number:040X}"
    output = directory / f"{slot}-{number}.pem"
    write_new(output, leaf.public_bytes(PEM))
    if previous:
        previous["active"] = False
    entries.append(
        Entry(
            slot=slot,
            installation=installation,
            fingerprint=digest,
            serial=number,
            expires=expires.isoformat(),
            active=True,
        )
    )
    save(directory, entries)
    return output


def revoke(directory: Path, entries: list[Entry], slot: str) -> None:
    for entry in entries:
        if entry["active"] and entry["slot"] == slot:
            entry["active"] = False
            save(directory, entries)
            return
    raise ValueError("Slot is not active")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--state", required=True, type=Path)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("init")
    sign = commands.add_parser("issue")
    sign.add_argument("--csr", required=True, type=Path)
    sign.add_argument("--installation", required=True)
    sign.add_argument("--fingerprint", required=True)
    sign.add_argument("--slot", required=True, choices=SLOTS)
    sign.add_argument("--renew", action="store_true")
    commands.add_parser("revoke").add_argument("--slot", required=True, choices=SLOTS)
    args = parser.parse_args()
    directory: Path = args.state
    if not sys.stdin.isatty():
        parser.error("Run interactively on the offline signing computer")
    if args.command == "init":
        password = getpass.getpass("New CA passphrase: ")
        if password != getpass.getpass("Repeat passphrase: "):
            parser.error("Passphrases do not match")
        initialize(directory, password.encode())
        return
    if directory.is_symlink() or directory.stat().st_mode & 0o077:
        parser.error("Use a private state directory (0700)")
    with (directory / ".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        entries = json.loads((directory / "ledger.json").read_bytes())
        if args.command == "issue":
            with args.csr.open("rb") as stream:
                request = stream.read(4097)
            output = issue(
                directory,
                getpass.getpass("CA passphrase: ").encode(),
                entries,
                args.slot,
                request,
                args.installation,
                args.fingerprint,
                renew=args.renew,
            )
            print("Phone certificate:", output)
        else:
            revoke(directory, entries, args.slot)
        print("Install the updated clients.map separately. Check both active slots.")


if __name__ == "__main__":
    main()
