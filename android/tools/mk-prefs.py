#!/usr/bin/env python3
"""Write a valid androidx.datastore preferences protobuf containing one string entry.

Layout (PreferencesProto.PreferenceMap):
    repeated PreferenceMap.Entry preference = 1;
    message Entry { string key = 1; Value value = 2; }
    message Value { oneof { string string = 5; ... } }

The earlier hand-made file was just b"\\nCOGNIX" and the app threw
CorruptionException: Unable to parse preferences proto. This builds the real shape.
"""

import sys


def varint(n: int) -> bytes:
    out = bytearray()
    while True:
        b = n & 0x7F
        n >>= 7
        if n:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def tag(field: int, wire: int) -> bytes:
    return varint((field << 3) | wire)


def length_delimited(field: int, payload: bytes) -> bytes:
    return tag(field, 2) + varint(len(payload)) + payload


def string_value(s: str) -> bytes:
    # Value { string string = 5 }
    return length_delimited(5, s.encode())


def entry(key: str, value: str) -> bytes:
    # Entry { string key = 1; Value value = 2; }
    return length_delimited(1, key.encode()) + length_delimited(2, string_value(value))


def preference_map(pairs) -> bytes:
    out = b""
    for k, v in pairs:
        out += length_delimited(1, entry(k, v))
    return out


if __name__ == "__main__":
    if len(sys.argv) != 4:
        print("usage: mk-prefs.py KEY VALUE OUTFILE", file=sys.stderr)
        sys.exit(2)
    data = preference_map([(sys.argv[1], sys.argv[2])])
    open(sys.argv[3], "wb").write(data)
    print(f"wrote {len(data)} bytes for {sys.argv[1]}={sys.argv[2]}")
