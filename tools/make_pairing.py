#!/usr/bin/env python3
"""Generate UvcPilot MicroPython secret and Android pairing document.

Creates a new private directory (mode 0700) containing:
- ble_secret.py        (mode 0600, 32-byte KEY=bytes for MicroPython)
- uvcpilot-pairing.txt (mode 0600, ASCII 'UVCPILOT1:<64 lowercase hex>\\n')

Refuses to use or overwrite any existing path and never prints secret material.
"""

import argparse
import errno
import os
import re
import secrets
import stat
import sys

KEY_LEN = 32
SECRET_FILENAME = "ble_secret.py"
PAIRING_FILENAME = "uvcpilot-pairing.txt"
PAIRING_PREFIX = "UVCPILOT1:"
PAIRING_MAX_BYTES = 96

_HEX64_RE = re.compile(r"\A[a-f0-9]{64}\Z")
_PAIRING_LINE_RE = re.compile(r"\AUVCPILOT1:[a-f0-9]{64}(?:\r?\n)?\Z")


def generate_key() -> bytes:
    """Return 32 cryptographically random bytes, rejecting an all-zero key."""
    while True:
        key = secrets.token_bytes(KEY_LEN)
        if len(key) == KEY_LEN and any(key):
            return key


def build_ble_secret_bytes(key: bytes) -> bytes:
    """Build ASCII MicroPython-compatible ble_secret.py content defining KEY."""
    if not isinstance(key, bytes) or len(key) != KEY_LEN or not any(key):
        raise ValueError("Invalid key buffer")
    escaped = "".join(f"\\x{b:02x}" for b in key)
    content = f'# UvcPilot MicroPython BLE shared secret\nKEY = b"{escaped}"\n'
    return content.encode("ascii")


def build_pairing_txt_bytes(key: bytes) -> bytes:
    """Build ASCII uvcpilot-pairing.txt strictly matching Pairing.read/decode."""
    if not isinstance(key, bytes) or len(key) != KEY_LEN or not any(key):
        raise ValueError("Invalid key buffer")
    hex_key = key.hex()
    if not _HEX64_RE.match(hex_key) or not hex_key.strip("0"):
        raise ValueError("Generated key failed hex validation")
    line = f"{PAIRING_PREFIX}{hex_key}\n"
    if not _PAIRING_LINE_RE.match(line) or line[10:74] != hex_key:
        raise ValueError("Generated pairing line failed format check")
    raw = line.encode("ascii")
    if len(raw) >= PAIRING_MAX_BYTES:
        raise ValueError("Generated pairing document exceeds maximum size")
    return raw


def _strip_trailing_sep(path: str) -> str:
    """Strip non-root trailing path separators so lstat inspects the entry itself."""
    seps = "/" + (os.sep if os.sep != "/" else "") + (os.altsep or "")
    stripped = path.rstrip(seps)
    return stripped if stripped else path


def _write_exclusive_file(filename: str, payload: bytes, out_dir: str, dir_fd=None) -> None:
    """Atomically create a private 0600 file without overwriting existing files."""
    flags = (
        os.O_WRONLY
        | os.O_CREAT
        | os.O_EXCL
        | getattr(os, "O_NOFOLLOW", 0)
        | getattr(os, "O_CLOEXEC", 0)
    )
    if dir_fd is not None:
        fd = os.open(filename, flags, 0o600, dir_fd=dir_fd)
    else:
        fd = os.open(os.path.join(out_dir, filename), flags, 0o600)

    try:
        if hasattr(os, "fchmod"):
            os.fchmod(fd, 0o600)
        else:
            os.chmod(os.path.join(out_dir, filename), 0o600)

        view = memoryview(payload)
        total = 0
        while total < len(view):
            written = os.write(fd, view[total:])
            if written <= 0:
                raise OSError(errno.EIO, "Short write while saving pairing file")
            total += written
        os.fsync(fd)
    finally:
        os.close(fd)


def create_pairing_directory(output_dir: str) -> None:
    """Create a new 0700 directory and write both pairing artifacts atomically."""
    if not output_dir or not output_dir.strip():
        raise ValueError("Output directory path must not be empty")

    target_entry = _strip_trailing_sep(output_dir)
    if os.path.lexists(target_entry):
        raise FileExistsError(errno.EEXIST, "Output path already exists", output_dir)

    key = generate_key()
    secret_payload = build_ble_secret_bytes(key)
    pairing_payload = build_pairing_txt_bytes(key)
    # Drop direct reference to raw key once serialized buffers are built.
    del key

    created_dir = False
    created_files = []
    dir_fd = None
    use_dir_fd = (os.open in os.supports_dir_fd) and (os.unlink in os.supports_dir_fd)

    old_umask = os.umask(0o077)
    try:
        os.mkdir(target_entry, 0o700)
        created_dir = True

        st = os.lstat(target_entry)
        if not stat.S_ISDIR(st.st_mode) or stat.S_ISLNK(st.st_mode):
            raise OSError(errno.EINVAL, "Created output path is not a regular directory")
        os.chmod(target_entry, 0o700)

        if use_dir_fd:
            dir_flags = (
                os.O_RDONLY
                | getattr(os, "O_DIRECTORY", 0)
                | getattr(os, "O_NOFOLLOW", 0)
                | getattr(os, "O_CLOEXEC", 0)
            )
            dir_fd = os.open(target_entry, dir_flags)

        for fname, data in (
            (SECRET_FILENAME, secret_payload),
            (PAIRING_FILENAME, pairing_payload),
        ):
            _write_exclusive_file(fname, data, target_entry, dir_fd=dir_fd)
            created_files.append(fname)

        if dir_fd is not None:
            try:
                os.fsync(dir_fd)
            except OSError as exc:
                ignored = {
                    errno.EINVAL,
                    errno.EBADF,
                    getattr(errno, "ENOTSUP", errno.EINVAL),
                    getattr(errno, "EOPNOTSUPP", errno.EINVAL),
                }
                if exc.errno not in ignored:
                    raise
    except BaseException:
        if created_dir:
            for fname in reversed(created_files):
                try:
                    if dir_fd is not None:
                        os.unlink(fname, dir_fd=dir_fd)
                    else:
                        os.unlink(os.path.join(target_entry, fname))
                except OSError:
                    pass
        if dir_fd is not None:
            try:
                os.close(dir_fd)
            except OSError:
                pass
            dir_fd = None
        if created_dir:
            try:
                os.rmdir(target_entry)
            except OSError:
                pass
        raise
    finally:
        if dir_fd is not None:
            try:
                os.close(dir_fd)
            except OSError:
                pass
        os.umask(old_umask)


def parse_args(argv=None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="make_pairing.py",
        description=(
            "Create a new private output directory containing ble_secret.py "
            "and uvcpilot-pairing.txt."
        ),
    )
    parser.add_argument(
        "output_dir",
        help="Path to a new private output directory (must not already exist)",
    )
    return parser.parse_args(argv)


def main(argv=None) -> int:
    args = parse_args(argv)
    try:
        create_pairing_directory(args.output_dir)
    except FileExistsError:
        sys.stderr.write(
            f"Error: output path already exists and will not be overwritten: {args.output_dir}\n"
        )
        return 1
    except FileNotFoundError:
        sys.stderr.write(
            f"Error: parent directory does not exist for: {args.output_dir}\n"
        )
        return 1
    except PermissionError:
        sys.stderr.write(
            f"Error: permission denied creating output directory: {args.output_dir}\n"
        )
        return 1
    except (OSError, ValueError) as exc:
        reason = exc.strerror if isinstance(exc, OSError) and exc.strerror else str(exc)
        sys.stderr.write(f"Error: failed to create pairing files ({reason})\n")
        return 1

    sys.stdout.write(f"Created private pairing directory: {args.output_dir}\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
