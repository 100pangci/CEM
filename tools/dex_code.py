#!/usr/bin/env python3
"""Bounded Dalvik bytecode reader for structural anchor evidence.

Reads method bodies from DEX payloads and exposes an ordered element stream: string
constants, field references, and method invocations. Used by ``anchor_audit.py`` as the
independent offline counterpart of the Kotlin ``DexClassGraph`` method-body view.

The reader never executes code, never resolves classes, and never trusts member indices
beyond the tables it parsed itself. Every read is bounds-checked; a malformed or oversized
body yields ``None`` instead of partial evidence. Element streams are capped so a hostile
APK cannot make the audit allocate without bound.

Only DEX metadata is exposed: class/member names, string constants, and instruction kinds.
No user data is involved.
"""

from __future__ import annotations

import struct
from typing import Any, Iterable

MAX_BODY_UNITS = 65_536
MAX_ELEMENTS = 8_192
MAX_BODY_BYTES = 4 * 1024 * 1024
MAX_STRING_LEN = 4_096

_ACC_STATIC = 0x0008
_ACC_ABSTRACT = 0x0400
_ACC_NATIVE = 0x0100

# Dalvik instruction widths in 16-bit code units. Unused opcodes are 0 so the reader can
# refuse a body instead of silently misaligning.
_WIDTH = [0] * 256
_WIDTH[0x00] = 1  # nop
_WIDTH[0x01] = 1  # move
_WIDTH[0x02] = 2  # move/from16
_WIDTH[0x03] = 3  # move/16
_WIDTH[0x04] = 1  # move-wide
_WIDTH[0x05] = 2  # move-wide/from16
_WIDTH[0x06] = 3  # move-wide/16
_WIDTH[0x07] = 1  # move-object
_WIDTH[0x08] = 2  # move-object/from16
_WIDTH[0x09] = 3  # move-object/16
_WIDTH[0x0A] = 1  # move-result
_WIDTH[0x0B] = 1  # move-result-wide
_WIDTH[0x0C] = 1  # move-result-object
_WIDTH[0x0D] = 1  # move-exception
_WIDTH[0x0E] = 1  # return-void
_WIDTH[0x0F] = 1  # return
_WIDTH[0x10] = 1  # return-wide
_WIDTH[0x11] = 1  # return-object
_WIDTH[0x12] = 1  # const/4
_WIDTH[0x13] = 2  # const/16
_WIDTH[0x14] = 3  # const
_WIDTH[0x15] = 2  # const/high16
_WIDTH[0x16] = 2  # const-wide/16
_WIDTH[0x17] = 3  # const-wide/32
_WIDTH[0x18] = 5  # const-wide
_WIDTH[0x19] = 2  # const-wide/high16
_WIDTH[0x1A] = 2  # const-string
_WIDTH[0x1B] = 3  # const-string/jumbo
_WIDTH[0x1C] = 2  # const-class
_WIDTH[0x1D] = 1  # monitor-enter
_WIDTH[0x1E] = 1  # monitor-exit
_WIDTH[0x1F] = 2  # check-cast
_WIDTH[0x20] = 2  # instance-of
_WIDTH[0x21] = 1  # array-length
_WIDTH[0x22] = 2  # new-instance
_WIDTH[0x23] = 2  # new-array
_WIDTH[0x24] = 3  # filled-new-array
_WIDTH[0x25] = 3  # filled-new-array/range
_WIDTH[0x26] = 3  # fill-array-data
_WIDTH[0x27] = 1  # throw
_WIDTH[0x28] = 1  # goto
_WIDTH[0x29] = 2  # goto/16
_WIDTH[0x2A] = 3  # goto/32
_WIDTH[0x2B] = 3  # packed-switch
_WIDTH[0x2C] = 3  # sparse-switch
for _op in range(0x2D, 0x32):
    _WIDTH[_op] = 2  # cmp*
for _op in range(0x32, 0x3E):
    _WIDTH[_op] = 2  # if-*
for _op in range(0x44, 0x52):
    _WIDTH[_op] = 2  # aget/aput
for _op in range(0x52, 0x6E):
    _WIDTH[_op] = 2  # iget/iput/sget/sput
for _op in range(0x6E, 0x73):
    _WIDTH[_op] = 3  # invoke-*
for _op in range(0x74, 0x79):
    _WIDTH[_op] = 3  # invoke-*/range
for _op in range(0x7B, 0x90):
    _WIDTH[_op] = 1  # unop
for _op in range(0x90, 0xB0):
    _WIDTH[_op] = 2  # binop
for _op in range(0xB0, 0xD0):
    _WIDTH[_op] = 1  # binop/2addr
for _op in range(0xD0, 0xE3):
    _WIDTH[_op] = 2  # binop/lit16, binop/lit8
_WIDTH[0xFA] = 4  # invoke-polymorphic
_WIDTH[0xFB] = 4  # invoke-polymorphic/range
_WIDTH[0xFC] = 3  # invoke-custom
_WIDTH[0xFD] = 3  # invoke-custom/range
_WIDTH[0xFE] = 2  # const-method-handle
_WIDTH[0xFF] = 2  # const-method-type

# Opcode ranges that reference tables.
_STRING = 0x1A
_STRING_JUMBO = 0x1B
# iget* = 0x52-0x58, iput* = 0x59-0x5F, sget* = 0x60-0x66, sput* = 0x67-0x6D.
_FIELD_READ = tuple(range(0x52, 0x59)) + tuple(range(0x60, 0x67))
_FIELD_WRITE = tuple(range(0x59, 0x60)) + tuple(range(0x67, 0x6E))
_INVOKE = tuple(range(0x6E, 0x73)) + tuple(range(0x74, 0x79))


class DexCodeError(Exception):
    pass


def _uleb(data: bytes, offset: int, end: int) -> tuple[int, int]:
    value = 0
    shift = 0
    for _ in range(5):
        if offset >= end:
            raise DexCodeError("uleb128 past end")
        byte = data[offset]
        offset += 1
        value |= (byte & 0x7F) << shift
        if byte & 0x80 == 0:
            return value, offset
        shift += 7
    raise DexCodeError("uleb128 too long")


def _seb(data: bytes, offset: int) -> int:
    byte = data[offset]
    value = byte & 0x7F
    shift = 7
    while byte & 0x80:
        offset += 1
        byte = data[offset]
        value |= (byte & 0x7F) << shift
        shift += 7
    if byte & 0x40:
        value -= 1 << shift
    return value


def _u16(data: bytes, offset: int, end: int) -> int:
    if offset < 0 or offset + 2 > end:
        raise DexCodeError("u16 out of bounds")
    return struct.unpack_from("<H", data, offset)[0]


def _u32(data: bytes, offset: int, end: int) -> int:
    if offset < 0 or offset + 4 > end:
        raise DexCodeError("u32 out of bounds")
    return struct.unpack_from("<I", data, offset)[0]


def _mutf8(data: bytes, offset: int, end: int) -> str:
    if offset <= 0 or offset >= end:
        raise DexCodeError("string offset out of bounds")
    _, cursor = _uleb(data, offset, end)
    start = cursor
    while cursor < end and data[cursor] != 0:
        cursor += 1
    if cursor >= end:
        raise DexCodeError("unterminated string")
    raw = data[start:cursor]
    if len(raw) > MAX_STRING_LEN:
        raise DexCodeError("string too long")
    # DEX strings are MUTF-8; surrogate pairs encoded as CESU-8 and NUL as C0 80.
    try:
        return raw.decode("utf-8", "replace")
    except UnicodeDecodeError:
        return raw.decode("latin-1")


def _dotted(descriptor: str) -> str:
    if len(descriptor) >= 2 and descriptor[0] == "L" and descriptor[-1] == ";":
        return descriptor[1:-1].replace("/", ".")
    return descriptor


class MethodBody:
    """Ordered evidence stream for one method body."""

    __slots__ = ("elements",)

    def __init__(self, elements: list[tuple]):
        self.elements = elements

    @property
    def strings(self) -> list[str]:
        return [element[1] for element in self.elements if element[0] == "str"]

    @property
    def fields(self) -> list[tuple[str, str, str, bool]]:
        return [(element[1], element[2], element[3], element[4]) for element in self.elements if element[0] == "field"]

    @property
    def calls(self) -> list[tuple[str, str]]:
        return [(element[1], element[2]) for element in self.elements if element[0] == "call"]

    def static_assignments(self, owner: str, static_fields: set[str], window: int = 32) -> dict[str, str]:
        """Map static field -> nearest preceding const-string in this body (bounded window)."""
        result: dict[str, str] = {}
        last_value: str | None = None
        last_index = -1 << 30
        for index, element in enumerate(self.elements):
            if element[0] == "str":
                last_value = element[1]
                last_index = index
            elif element[0] == "field" and element[4]:
                _, field_owner, name, _type, _write = element
                if field_owner == owner and name in static_fields and last_value is not None:
                    if index - last_index <= window:
                        result[name] = last_value
        return result


class DexCode:
    """Bounded view of one DEX payload's method bodies."""

    def __init__(self, data: bytes):
        if len(data) < 0x70 or data[:4] != b"dex\n" or data[7] != 0:
            raise DexCodeError("bad dex header")
        self.data = data
        self.end = min(len(data), _u32(data, 32, len(data)) or len(data))
        if self.end < 0x70:
            self.end = len(data)
        end = self.end
        string_ids_size = _u32(data, 56, end)
        string_ids_off = _u32(data, 60, end)
        type_ids_size = _u32(data, 64, end)
        type_ids_off = _u32(data, 68, end)
        proto_ids_size = _u32(data, 72, end)
        proto_ids_off = _u32(data, 76, end)
        field_ids_size = _u32(data, 80, end)
        field_ids_off = _u32(data, 84, end)
        method_ids_size = _u32(data, 88, end)
        method_ids_off = _u32(data, 92, end)
        class_defs_size = _u32(data, 96, end)
        class_defs_off = _u32(data, 100, end)
        for count, offset, item in (
            (string_ids_size, string_ids_off, 4), (type_ids_size, type_ids_off, 4),
            (proto_ids_size, proto_ids_off, 12), (field_ids_size, field_ids_off, 8),
            (method_ids_size, method_ids_off, 8), (class_defs_size, class_defs_off, 32),
        ):
            if count < 0 or offset < 0 or offset + count * item > end:
                raise DexCodeError("table out of bounds")

        self.strings: list[str] = []
        for index in range(string_ids_size):
            self.strings.append(_mutf8(data, _u32(data, string_ids_off + index * 4, end), end))
        self.types = [self.strings[_u32(data, type_ids_off + index * 4, end)] for index in range(type_ids_size)]

        self.protos: list[tuple[str, list[str]]] = []
        for index in range(proto_ids_size):
            base = proto_ids_off + index * 12
            return_desc = self.types[_u32(data, base + 4, end)]
            self.protos.append((return_desc, self._type_list(data, _u32(data, base + 8, end), end)))

        self.field_ids: list[tuple[str, str, str]] = []
        for index in range(field_ids_size):
            base = field_ids_off + index * 8
            owner = self.types[_u16(data, base, end)]
            field_type = self.types[_u16(data, base + 2, end)]
            self.field_ids.append((_dotted(owner), field_type, self.strings[_u32(data, base + 4, end)]))

        self.method_ids: list[tuple[str, int, str]] = []
        for index in range(method_ids_size):
            base = method_ids_off + index * 8
            owner = self.types[_u16(data, base, end)]
            proto_index = _u16(data, base + 2, end)
            self.method_ids.append((_dotted(owner), proto_index, self.strings[_u32(data, base + 4, end)]))

        # class dotted name -> (class_data_off, static field names, methods:
        #   [(name, params, ret, flags, code_off)])
        self.classes: dict[str, dict[str, Any]] = {}
        for index in range(class_defs_size):
            base = class_defs_off + index * 32
            class_desc = self.types[_u32(data, base, end)]
            name = _dotted(class_desc)
            class_data_off = _u32(data, base + 24, end)
            entry: dict[str, Any] = {"data": class_data_off, "static": set(), "methods": []}
            if class_data_off:
                self._read_class_data(entry, class_data_off, end)
            self.classes[name] = entry

    def _type_list(self, data: bytes, offset: int, end: int) -> list[str]:
        if offset == 0:
            return []
        size = _u32(data, offset, end)
        if size < 0 or size > 65_535 or offset + 4 + size * 2 > end:
            raise DexCodeError("type list out of bounds")
        return [self.types[_u16(data, offset + 4 + index * 2, end)] for index in range(size)]

    def _read_class_data(self, entry: dict[str, Any], offset: int, end: int) -> None:
        data = self.data
        cursor = offset
        static_fields, cursor = _uleb(data, cursor, end)
        instance_fields, cursor = _uleb(data, cursor, end)
        direct_methods, cursor = _uleb(data, cursor, end)
        virtual_methods, cursor = _uleb(data, cursor, end)
        if static_fields + instance_fields + direct_methods + virtual_methods > 200_000:
            raise DexCodeError("member count out of bounds")
        field_index = 0
        for count, is_static in ((static_fields, True), (instance_fields, False)):
            field_index = 0
            for _ in range(count):
                diff, cursor = _uleb(data, cursor, end)
                _flags, cursor = _uleb(data, cursor, end)
                field_index += diff
                if field_index >= len(self.field_ids):
                    raise DexCodeError("field index out of bounds")
                if is_static:
                    entry["static"].add(self.field_ids[field_index][2])
        method_index = 0
        for count in (direct_methods, virtual_methods):
            method_index = 0
            for _ in range(count):
                diff, cursor = _uleb(data, cursor, end)
                flags, cursor = _uleb(data, cursor, end)
                code_off, cursor = _uleb(data, cursor, end)
                method_index += diff
                if method_index >= len(self.method_ids):
                    raise DexCodeError("method index out of bounds")
                owner, proto_index, name = self.method_ids[method_index]
                ret, params = self.protos[proto_index] if proto_index < len(self.protos) else ("?", [])
                entry["methods"].append((name, params, ret, flags, code_off))

    def static_field_names(self, class_name: str) -> set[str]:
        entry = self.classes.get(class_name)
        return set(entry["static"]) if entry else set()

    def static_constants(self, class_name: str) -> dict[str, str]:
        """Static field -> nearest preceding const-string in ``<clinit>``."""
        entry = self.classes.get(class_name)
        if not entry or not entry["static"]:
            return {}
        body = self.body(class_name, "<clinit>")
        if body is None:
            return {}
        return body.static_assignments(class_name, entry["static"])

    def body(self, class_name: str, method_name: str) -> MethodBody | None:
        """Body of the first method with [method_name]; ``<clinit>`` has no overloads."""
        entry = self.classes.get(class_name)
        if not entry:
            return None
        for name, params, ret, flags, code_off in entry["methods"]:
            if name != method_name:
                continue
            if flags & (_ACC_ABSTRACT | _ACC_NATIVE):
                return None
            if not code_off:
                return None
            return self._parse_body(code_off)
        return None

    def _parse_body(self, code_off: int) -> MethodBody | None:
        data = self.data
        end = self.end
        try:
            if code_off < 0 or code_off + 16 > end:
                return None
            unit_count = _u32(data, code_off + 12, end)
            if unit_count > MAX_BODY_UNITS or unit_count * 2 + code_off + 16 > end:
                return None
            if unit_count * 2 > MAX_BODY_BYTES:
                return None
            base = code_off + 16
            elements: list[tuple] = []
            cursor = 0
            while cursor < unit_count:
                if len(elements) >= MAX_ELEMENTS:
                    return None
                offset = base + cursor * 2
                unit = _u16(data, offset, end)
                op = unit & 0xFF
                if unit == 0x0100:  # packed-switch payload
                    size = _u16(data, offset + 2, end)
                    cursor += 4 + size * 2
                    continue
                if unit == 0x0200:  # sparse-switch payload
                    size = _u16(data, offset + 2, end)
                    cursor += 2 + size * 4
                    continue
                if unit == 0x0300:  # fill-array-data payload
                    element_width = _u16(data, offset + 2, end)
                    size = _u32(data, offset + 4, end)
                    if element_width == 0 or size > MAX_BODY_UNITS:
                        return None
                    cursor += 4 + (size * element_width + 1) // 2
                    continue
                width = _WIDTH[op]
                if width == 0:
                    return None  # unused opcode: refuse rather than misalign
                if cursor + width > unit_count:
                    return None
                if op == _STRING:
                    elements.append(("str", self.strings[_u16(data, offset + 2, end)]))
                elif op == _STRING_JUMBO:
                    elements.append(("str", self.strings[_u32(data, offset + 2, end)]))
                elif op in _FIELD_READ or op in _FIELD_WRITE:
                    field_index = _u16(data, offset + 2, end)
                    if field_index >= len(self.field_ids):
                        return None
                    owner, field_type, name = self.field_ids[field_index]
                    elements.append(("field", owner, name, field_type, op in _FIELD_WRITE))
                elif op in _INVOKE:
                    method_index = _u16(data, offset + 2, end)
                    if method_index >= len(self.method_ids):
                        return None
                    owner, proto_index, name = self.method_ids[method_index]
                    ret, params = self.protos[proto_index] if proto_index < len(self.protos) else ("?", [])
                    elements.append(("call", owner, name, tuple(params), ret))
                cursor += width
            if cursor != unit_count:
                return None
            return MethodBody(elements)
        except (DexCodeError, struct.error):
            return None


def build_index(dexes: Iterable[tuple[str, bytes]]) -> dict[str, DexCode]:
    """Parse each ``(label, dex_bytes)``; label identifies the source archive."""
    index: dict[str, DexCode] = {}
    for label, data in dexes:
        try:
            index[label] = DexCode(data)
        except DexCodeError:
            continue
    return index
