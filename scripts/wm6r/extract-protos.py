#!/usr/bin/env python3
"""Writes the game's own protobuf definitions as .proto files (W5: the server's message classes are generated from
them). The game is built with C++ protobuf, which compiles each .proto's serialized FileDescriptorProto into the
binary; this finds those descriptors in the user's wmn6r.exe and prints them back as .proto source. They come from
the dump, so they stay out of the repository (build/wm6r-proto by default).

  scripts/wm6r/extract-protos.py <wmn6r.exe> <output dir>

No protobuf library is needed: the descriptor schema (google/protobuf/descriptor.proto) is small and stable, and the
parts used here are decoded by hand.
"""
import os
import re
import sys

FILES = ["wm.proto", "game.proto", "message.proto", "service.proto", "system.proto"]

# Field numbers of descriptor.proto's messages: name -> (number, kind); kind is a message name for nested messages,
# "str", "int" or "bytes".
SCHEMA = {
    "File": {1: ("name", "str"), 2: ("package", "str"), 3: ("dependency", "str"), 4: ("message_type", "Message"),
             5: ("enum_type", "Enum"), 6: ("service", "Service"), 7: ("extension", "Field"), 8: ("options", "bytes"),
             9: ("source_code_info", "bytes"), 10: ("public_dependency", "int"), 11: ("weak_dependency", "int"),
             12: ("syntax", "str")},
    "Message": {1: ("name", "str"), 2: ("field", "Field"), 3: ("nested_type", "Message"), 4: ("enum_type", "Enum"),
                5: ("extension_range", "bytes"), 6: ("extension", "Field"), 7: ("options", "bytes"),
                8: ("oneof_decl", "Oneof"), 9: ("reserved_range", "bytes"), 10: ("reserved_name", "str")},
    "Field": {1: ("name", "str"), 2: ("extendee", "str"), 3: ("number", "int"), 4: ("label", "int"), 5: ("type", "int"),
              6: ("type_name", "str"), 7: ("default_value", "str"), 8: ("options", "FieldOptions"),
              9: ("oneof_index", "int"), 10: ("json_name", "str"), 17: ("proto3_optional", "int")},
    "FieldOptions": {1: ("ctype", "int"), 2: ("packed", "int"), 3: ("deprecated", "int"), 5: ("lazy", "int"),
                     6: ("jstype", "int"), 10: ("weak", "int")},
    "Oneof": {1: ("name", "str"), 2: ("options", "bytes")},
    "Enum": {1: ("name", "str"), 2: ("value", "EnumValue"), 3: ("options", "bytes")},
    "EnumValue": {1: ("name", "str"), 2: ("number", "int"), 3: ("options", "bytes")},
    "Service": {1: ("name", "str"), 2: ("method", "Method"), 3: ("options", "bytes")},
    "Method": {1: ("name", "str"), 2: ("input_type", "str"), 3: ("output_type", "str"), 4: ("options", "bytes")},
}
LABELS = {1: "optional", 2: "required", 3: "repeated"}
TYPES = {1: "double", 2: "float", 3: "int64", 4: "uint64", 5: "int32", 6: "fixed64", 7: "fixed32", 8: "bool",
         9: "string", 12: "bytes", 13: "uint32", 15: "sfixed32", 16: "sfixed64", 17: "sint32", 18: "sint64"}
TYPE_MESSAGE, TYPE_ENUM, TYPE_GROUP = 11, 14, 10


def varint(data, pos):
    value = shift = 0
    while True:
        b = data[pos]
        pos += 1
        value |= (b & 0x7F) << shift
        if b < 0x80:
            return value, pos
        shift += 7
        if shift > 63:
            raise ValueError("varint too long")


def parse(data, pos, end, kind, top=False):
    """Decodes one message of [kind] in data[pos:end] -> (dict of lists, end). At the top level the length is not
    known: decoding stops at the first tag that is not a field of FileDescriptorProto."""
    schema = SCHEMA[kind]
    out = {}
    while pos < end:
        start = pos
        try:
            tag, pos = varint(data, pos)
        except (ValueError, IndexError):
            if top:
                return out, start
            raise
        number, wire = tag >> 3, tag & 7
        if number not in schema or wire not in (0, 2):
            if top:
                return out, start
            raise ValueError(f"{kind}: unexpected field {number} wire {wire} at {start:#x}")
        name, value_kind = schema[number]
        if wire == 0:
            value, pos = varint(data, pos)
        else:
            length, pos = varint(data, pos)
            if pos + length > end:
                if top:
                    return out, start
                raise ValueError(f"{kind}.{name}: length past the end at {start:#x}")
            raw = data[pos:pos + length]
            if value_kind == "str":
                value = raw.decode("utf-8")
            elif value_kind == "bytes":
                value = raw
            elif value_kind == "int":  # packed
                value, p = [], 0
                while p < len(raw):
                    v, p = varint(raw, p)
                    value.append(v)
            else:
                value, _ = parse(data, pos, pos + length, value_kind)
            pos += length
        out.setdefault(name, []).append(value)
    return out, pos


def one(d, key, default=None):
    return d.get(key, [default])[0]


def field_line(f, syntax, in_oneof=False):
    label = LABELS[one(f, "label", 1)]
    t = one(f, "type")
    type_name = one(f, "type_name") if t in (TYPE_MESSAGE, TYPE_ENUM, TYPE_GROUP) else TYPES[t]
    options = []
    if one(f, "default_value") is not None:
        default = one(f, "default_value")
        options.append(f'default = {default!r}'.replace("'", '"') if t in (9, 12) else f"default = {default}")
    fo = one(f, "options", {})
    if fo and one(fo, "packed") is not None:
        options.append(f"packed = {'true' if one(fo, 'packed') else 'false'}")
    if fo and one(fo, "deprecated"):
        options.append("deprecated = true")
    plain = in_oneof or (syntax == "proto3" and label == "optional" and not one(f, "proto3_optional"))
    prefix = "" if plain else label + " "
    suffix = f" [{', '.join(options)}]" if options else ""
    return f"{prefix}{type_name} {one(f, 'name')} = {one(f, 'number')}{suffix};"


def write_enum(e, indent, lines):
    lines.append(f"{indent}enum {one(e, 'name')} {{")
    for v in e.get("value", []):
        lines.append(f"{indent}  {one(v, 'name')} = {one(v, 'number', 0)};")
    lines.append(f"{indent}}}")


def write_message(m, indent, lines, syntax):
    lines.append(f"{indent}message {one(m, 'name')} {{")
    for e in m.get("enum_type", []):
        write_enum(e, indent + "  ", lines)
    for n in m.get("nested_type", []):
        write_message(n, indent + "  ", lines, syntax)
    oneofs = [one(o, "name") for o in m.get("oneof_decl", [])]
    fields = m.get("field", [])
    done = set()
    for f in fields:
        index = one(f, "oneof_index")
        if index is None or one(f, "proto3_optional"):
            lines.append(f"{indent}  {field_line(f, syntax)}")
        elif index not in done:
            done.add(index)
            lines.append(f"{indent}  oneof {oneofs[index]} {{")
            for g in fields:
                if one(g, "oneof_index") == index:
                    lines.append(f"{indent}    {field_line(g, syntax, in_oneof=True)}")
            lines.append(f"{indent}  }}")
    lines.append(f"{indent}}}")


def to_proto(fd):
    syntax = one(fd, "syntax") or "proto2"
    lines = [f"// {one(fd, 'name')}: extracted from wmn6r.exe by scripts/wm6r/extract-protos.py", "",
             f'syntax = "{syntax}";', ""]
    if one(fd, "package"):
        lines += [f"package {one(fd, 'package')};", ""]
    for dep in fd.get("dependency", []):
        lines.append(f'import "{dep}";')
    if fd.get("dependency"):
        lines.append("")
    # Java code for the server (W5): one class per message, a Java package per proto package (wm.protobuf ->
    # dev.wm6rport.proto.wm, sys.protobuf -> ...sys, game -> ...game). The full runtime (not lite): the server fills
    # the required fields it does not set from the descriptors.
    package = one(fd, "package") or "wm"
    lines += ['option java_multiple_files = true;', f'option java_package = "dev.wm6rport.proto.{package.split(".")[0]}";',
              ""]
    for e in fd.get("enum_type", []):
        write_enum(e, "", lines)
        lines.append("")
    for m in fd.get("message_type", []):
        write_message(m, "", lines, syntax)
        lines.append("")
    for s in fd.get("service", []):
        lines.append(f"service {one(s, 'name')} {{")
        for rpc in s.get("method", []):
            lines.append(f"  rpc {one(rpc, 'name')}({one(rpc, 'input_type')}) returns ({one(rpc, 'output_type')});")
        lines.append("}")
        lines.append("")
    return "\n".join(lines)


def main(exe, out_dir):
    data = open(exe, "rb").read()
    os.makedirs(out_dir, exist_ok=True)
    for name in FILES:
        found = None
        for m in re.finditer(re.escape(bytes([0x0A, len(name)]) + name.encode()), data):
            fd, end = parse(data, m.start(), len(data), "File", top=True)
            if one(fd, "name") == name and (fd.get("message_type") or fd.get("enum_type")):
                found = fd
                break
        if found is None:
            sys.exit(f"{name}: descriptor not found in {exe}")
        path = os.path.join(out_dir, name)
        with open(path, "w") as f:
            f.write(to_proto(found))
        print(f"{path}: {len(found.get('message_type', []))} messages, {len(found.get('enum_type', []))} enums, "
              f"descriptor {end - m.start()} bytes at file offset {m.start():#x}")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(*sys.argv[1:])
