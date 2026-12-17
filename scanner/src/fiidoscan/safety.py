"""Write-safety policy.

The scanner never writes to firmware-update (DFU/OTA), pairing/security or
other closed areas, whatever the protocol file says. Reads of open
characteristics and subscriptions to notifications are always allowed.
"""

from __future__ import annotations

import os

from .protocol import Protocol, norm_uuid

# Services that are never written to (firmware update / bootloader / vendor
# OTA). Writing here can brick a controller or put it into bootloader mode.
DENY_SERVICES = {
    norm_uuid("fe59"),  # Nordic Secure DFU
    "00001530-1212-efde-1523-785feabcd123",  # Nordic legacy DFU
    "00010203-0405-0607-0809-0a0b0c0d1912",  # Telink OTA
    norm_uuid("fef5"),  # Dialog SUOTA
    "f000ffc0-0451-4000-b000-000000000000",  # TI OAD
    "0000ae00-0000-1000-8000-00805f9b34fb",  # common Chinese module OTA (JieLi/Bluetrum)
}
# Bike-specific OTA services found by research go into the protocol file's
# safety.forbidden_services list.

DENY_CHARACTERISTICS = {
    "8ec90001-f315-4f60-9fb8-838830daea50",  # Nordic DFU control point
    "8ec90002-f315-4f60-9fb8-838830daea50",  # Nordic DFU packet
    "8ec90003-f315-4f60-9fb8-838830daea50",  # Buttonless DFU
    "8ec90004-f315-4f60-9fb8-838830daea50",
}

# Standard GATT services we never write (read is fine).
READ_ONLY_SERVICES = {
    norm_uuid("1800"),  # Generic Access
    norm_uuid("1801"),  # Generic Attribute
    norm_uuid("180a"),  # Device Information
    norm_uuid("180f"),  # Battery
}


class Blocked(PermissionError):
    pass


def check_write(service_uuid: str, char_uuid: str, proto: Protocol | None) -> None:
    s, c = norm_uuid(service_uuid), norm_uuid(char_uuid)
    deny_s = DENY_SERVICES | (proto.forbidden_services if proto else set())
    deny_c = DENY_CHARACTERISTICS | (proto.forbidden_characteristics if proto else set())
    if s in deny_s:
        raise Blocked(f"service {s} is a firmware-update/closed service; writes are not allowed")
    if c in deny_c:
        raise Blocked(f"characteristic {c} is closed; writes are not allowed")
    if s in READ_ONLY_SERVICES:
        raise Blocked(f"service {s} is a standard read-only service")


def is_closed(service_uuid: str, char_uuid: str, proto: Protocol | None) -> bool:
    """True for firmware-update and other closed services or characteristics."""
    deny_s = DENY_SERVICES | (proto.forbidden_services if proto else set())
    deny_c = DENY_CHARACTERISTICS | (proto.forbidden_characteristics if proto else set())
    return norm_uuid(service_uuid) in deny_s or norm_uuid(char_uuid) in deny_c


def check_subscribe(service_uuid: str, char_uuid: str, proto: Protocol | None) -> None:
    """Enabling notifications writes the CCCD; refuse it on closed services."""
    if is_closed(service_uuid, char_uuid, proto):
        raise Blocked(f"characteristic {norm_uuid(char_uuid)} is in a closed service; subscribing is not allowed")


def is_documented_channel(char_uuid: str, proto: Protocol | None) -> bool:
    if not proto:
        return False
    c = norm_uuid(char_uuid)
    return any(ch.write == c for ch in proto.channels.values())


ALLOW_RESTRICTED = False  # set by --allow-restricted (needs OPENFIIDO_RESTRICTED=1)

#: The restricted (not road-legal) commands are left out unless this is set in the environment.
RESTRICTED_ENV = "OPENFIIDO_RESTRICTED"


def restricted_built() -> bool:
    """True when the environment opts in to restricted commands (see README.md)."""
    return os.environ.get(RESTRICTED_ENV) == "1"


def set_allow_restricted(want: bool) -> None:
    """--allow-restricted. Refused unless OPENFIIDO_RESTRICTED=1 is set."""
    global ALLOW_RESTRICTED
    if want and not restricted_built():
        raise Blocked(f"--allow-restricted needs {RESTRICTED_ENV}=1 in the environment; see README.md first")
    ALLOW_RESTRICTED = bool(want)


#: Registers a raw frame never writes: companion MAC, code string, Bike Guard, 0x52.
RAW_CLOSED = set(range(0x09, 0x0F)) | set(range(0xD4, 0xDA)) | {0x2B, 0x52}
#: Registers that hold the speed limit and its flags; raw writes need --allow-restricted.
RAW_RESTRICTED = {0x27, 0x2C, 0x3C}
_WRITE_TYPES = (0xAA, 0xFF)


def check_raw_frame(data: bytes) -> None:
    """A raw write from the shell: refuses any Fiido write frame in [data] that touches a
    closed register, or a speed-limit register without --allow-restricted."""
    i = 0
    while i + 5 <= len(data):
        if data[i] == 0x46 and data[i + 1] == 0x64 and data[i + 2] in _WRITE_TYPES:
            n, addr = data[i + 3], data[i + 4]
            regs = set(range(addr, addr + max(n, 1)))
            if regs & RAW_CLOSED:
                raise Blocked(f"raw write to 0x{addr:02X} (+{n}) touches a closed register")
            if regs & RAW_RESTRICTED and not ALLOW_RESTRICTED:
                raise Blocked(f"raw write to 0x{addr:02X} touches the speed-limit registers (0x27, 0x2C, 0x3C); "
                              "use the documented commands, or --allow-restricted in a restricted setup")
            i += 5
        else:
            i += 1


def check_command(name: str, proto: Protocol) -> None:
    """Commands tagged closed/dangerous in the protocol file are refused."""
    c = proto.commands[name]
    if c.get("restricted") and not ALLOW_RESTRICTED:
        raise Blocked(f"'{name}' is restricted ({c['restricted']}): it can take the bike outside EU pedelec rules. "
                      f"It needs {RESTRICTED_ENV}=1 and --allow-restricted; see README.md first")
    if c.get("closed"):
        raise Blocked(f"'{name}' is part of a closed/protected area of the protocol")
    if c.get("kind") in ("ota", "firmware", "pairing", "factory_reset"):
        raise Blocked(f"'{name}' is a {c['kind']} command; the scanner does not send these")
