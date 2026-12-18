#!/usr/bin/env python3
"""Writes vectors.json, the invitation codes that the Go and the Java tests both check.

This is a third implementation of the encoder, kept separate from the two under test, and
every expected result below is written by hand rather than computed by a decoder. Run it
after changing the format: python3 helper/internal/invite/testdata/vectors.py
"""
import base64
import hashlib
import hmac
import json
import pathlib

ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
DIGITS = 117


def base58(data):
    number = int.from_bytes(data, "big")
    out = ""
    for _ in range(DIGITS):
        number, digit = divmod(number, 58)
        out = ALPHABET[digit] + out
    assert number == 0
    return out


def seal(body):
    """A version 2 code for a body, whatever the body holds."""
    assert len(body) == 82
    return "2" + base58(body + hashlib.sha256(b"2" + body).digest()[:3])


def encode(node, disco, secret, region):
    return seal(node + disco + secret + region.to_bytes(2, "big"))


def preshared_key(secret):
    """HKDF-SHA256 with no salt, for an output of one hash block."""
    extracted = hmac.new(b"\x00" * 32, secret, hashlib.sha256).digest()
    return hmac.new(extracted, b"mclink invitation v2 pre-shared key\x01", hashlib.sha256).digest()


def legacy(payload):
    """A version 1 code around a payload, whatever the payload holds."""
    return "mcl1_" + base64.urlsafe_b64encode(payload.encode()).decode().rstrip("=")


def run(start):
    return bytes(range(start, start + 32))


NODE, DISCO, SECRET, REGION = run(0x01), run(0x41), run(0x81)[:16], 301
CODE = encode(NODE, DISCO, SECRET, REGION)
assert len(CODE) == 118

# A complete Tailcat v0.8.0 address for the same public keys, with the pre-shared key
# 81 82 ... a0 and the New York relay embedded.
TAILCAT = (
    "tcpGFwWCABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fIGFrWCBBQkNERUZHSElKS0xNTk9QUVJTVFVWV1hZ"
    "WltcXV5fYGFxWCCBgoOEhYaHiImKi4yNjo-QkZKTlJWWl5iZmpucnZ6foGFygaFhToGjYWhudGMzMDFhLmlwbi5kZX"
    "ZhNG4xOTkuMzguMTgxLjE2NmE2cDI2MDc6Zjc0MDpmOjoyNmI"
)
PAYLOAD = '{"version":1,"tailcat":"%s"}' % TAILCAT
LEGACY = legacy(PAYLOAD)
assert len(LEGACY) == 345

accept = []
reject = []


def fields(node, disco, secret, region):
    return dict(node=node.hex(), disco=disco.hex(), secret=secret.hex(), psk=preshared_key(secret).hex(), region=region)


def ok(name, text, canonical=CODE, **decoded):
    entry = {"name": name, "input": text, "version": 1 if canonical.startswith("mcl1_") else 2, "canonical": canonical}
    entry.update(decoded)
    if canonical == CODE:
        entry.update(fields(NODE, DISCO, SECRET, REGION))
    if canonical == LEGACY:
        entry.update(tailcat=TAILCAT)
    accept.append(entry)


def bad(name, text, reason):
    reject.append({"name": name, "input": text, "reason": reason})


def grouped(text, size, separator):
    return separator.join(text[i:i + size] for i in range(0, len(text), size))


ok("code as copied", CODE)
ok("spaces and a line break around it", "  \t" + CODE + " \r\n")
ok("line breaks in the middle", grouped(CODE, 40, "\n"))
ok("Windows line breaks and indentation in the middle", grouped(CODE, 32, "\r\n    "))
ok("dashes every five characters", grouped(CODE, 5, "-"))
ok("spaces every four characters", grouped(CODE, 4, " "))
ok("double quotes", '"' + CODE + '"')
ok("single quotes", "'" + CODE + "'")
ok("curly quotes", "\u201c" + CODE + "\u201d")
ok("backticks", "`" + CODE + "`")
ok("code block", "```\n" + CODE + "\n```")
ok("angle brackets", "<" + CODE + ">")
ok("parentheses and a full stop", "(" + CODE + ").")
ok("bold markers", "**" + CODE + "**")
ok("italic underscores", "_" + CODE + "_")
ok("spoiler bars", "||" + CODE + "||")
ok("quoted mail lines", "> " + grouped(CODE, 60, "\n> ") + "\n")
ok("list bullet", "- " + CODE)
ok("zero-width and no-break spaces", "\ufeff" + grouped(CODE, 30, "\u200b") + "\u00a0")
ok("en dash and soft hyphen separators", grouped(CODE, 20, "\u2013\u00ad"))

smallest = encode(b"\x00" * 31 + b"\x01", b"\x00" * 31 + b"\x01", b"\x00" * 15 + b"\x01", 1)
largest = encode(b"\xff" * 32, b"\xff" * 32, b"\xff" * 16, 0xffff)
assert smallest.startswith("21111")
ok("smallest keys, secret and region", smallest, smallest)
ok("largest keys, secret and region", largest, largest)

# The start of a code is all that is ever drawn on screen. It must be the same for every
# secret and region a host with these keys could have, or it would say something about them.
for name, secret, region in [
    ("same keys with the smallest secret and region", b"\x00" * 15 + b"\x01", 1),
    ("same keys with the largest secret and region", b"\xff" * 16, 0xffff),
]:
    other = encode(NODE, DISCO, secret, region)
    assert other[:88] == CODE[:88] and other[-25:] != CODE[-25:]
    ok(name, other, other, **fields(NODE, DISCO, secret, region))

ok("version 1 code as copied", LEGACY, LEGACY)
ok("version 1 code with spaces around it", "\n  " + LEGACY + "  \n", LEGACY)
ok("version 1 code with line breaks in the middle", grouped(LEGACY, 76, "\n"), LEGACY)
ok("version 1 code in backticks", "`" + LEGACY + "`", LEGACY)
ok("version 1 code in angle brackets and quotes", '<"' + LEGACY + '">', LEGACY)
ok("version 1 code with padding characters added", LEGACY + "==", LEGACY)

bad("nothing", "", "empty")
bad("only whitespace", " \t\r\n ", "empty")
bad("only punctuation", "`` -- \"\" <>", "empty")

bad("last character missing", CODE[:-1], "too_short")
bad("first half only", CODE[:59], "too_short")
bad("version mark alone", "2", "too_short")
bad("one character repeated at the end", CODE + CODE[-1], "too_long")
bad("pasted twice", CODE + " " + CODE, "too_long")

swapped = "j" if CODE[60] != "j" else "k"
bad("one character changed", CODE[:60] + swapped + CODE[61:], "bad_checksum")
assert CODE[100] != CODE[101]
bad("two neighbours swapped", CODE[:100] + CODE[101] + CODE[100] + CODE[102:], "bad_checksum")
bad("letter case lost", "2" + CODE[1:].upper().replace("I", "J").replace("O", "P"), "bad_checksum")
bad("number too large for the body", "2" + "z" * 117, "bad_checksum")

bad("digit zero", CODE[:50] + "0" + CODE[51:], "invalid_character")
bad("capital O", CODE[:50] + "O" + CODE[51:], "invalid_character")
bad("capital I", CODE[:50] + "I" + CODE[51:], "invalid_character")
bad("small l", CODE[:50] + "l" + CODE[51:], "invalid_character")
bad("accented letter", CODE[:50] + "\u00e9" + CODE[51:], "invalid_character")
bad("emoji", CODE + "\U0001F600", "invalid_character")
bad("a sentence that starts with the version mark", "2 old friends", "invalid_character")

# Only text with the shape of an invitation is reported as one from another release: a digit
# as its version mark, nothing but characters of the alphabet, and at least 45 of them.
# Anything else that does not start with this version's mark is not an invitation at all.
assert CODE[1] in "13456789"
bad("version mark missing", CODE[1:], "unknown_version")
bad("a later version", "3" + CODE[1:], "unknown_version")
bad("a later version of another length", "9" + CODE[1:80], "unknown_version")
bad("the shortest text that can be another version", "3" + CODE[1:45], "unknown_version")
bad("one character too short to be another version", "3" + CODE[1:44], "malformed")
bad("another version mark with a character outside the alphabet", "3" + CODE[1:50] + "0" + CODE[51:], "malformed")
bad("the shape of another version with a letter as its mark", "A" + CODE[1:], "malformed")
bad("a short number", "12345", "malformed")
bad("a word", "Meerkat", "malformed")
bad("a numeric address", "192.168.1.5:25565", "malformed")
bad("a sentence", "hello world", "malformed")
bad("a server name", "play.example.com", "malformed")
bad("text in another script", "\u62db\u5f85\u72b6", "malformed")
bad("version 1 code that lost its underscore", LEGACY.replace("_", ""), "malformed")

bad("no relay region", seal(NODE + DISCO + SECRET + b"\x00\x00"), "malformed")
bad("empty node key", seal(b"\x00" * 32 + DISCO + SECRET + b"\x01\x2d"), "malformed")
bad("empty discovery key", seal(NODE + b"\x00" * 32 + SECRET + b"\x01\x2d"), "malformed")
bad("empty secret", seal(NODE + DISCO + b"\x00" * 16 + b"\x01\x2d"), "malformed")

bad("version 1 prefix alone", "mcl1_", "malformed")
bad("version 1 with one stray base64 character", LEGACY + "A", "malformed")
bad("version 1 with text that is not base64 JSON", "mcl1_example", "malformed")
bad("version 1 holding plain text", legacy(TAILCAT), "malformed")
bad("version 1 holding a JSON string", legacy(json.dumps(TAILCAT)), "malformed")
bad("version 1 holding a JSON array", legacy('[{"version":1,"tailcat":"%s"}]' % TAILCAT), "malformed")
bad("version 1 holding an empty object", legacy("{}"), "malformed")
bad("version 1 with trailing data", legacy(PAYLOAD + "{}"), "malformed")
bad("version 1 with a trailing comma", legacy(PAYLOAD[:-1] + ",}"), "malformed")
bad("version 1 after a byte order mark", legacy("\ufeff" + PAYLOAD), "malformed")

# A version 1 payload is read by a small strict reader, the same in Go and in Java, rather
# than by each language's JSON library. These are the inputs on which the libraries differ
# from each other or from what Meerkat ever wrote.
TC = '"tailcat":"%s"' % TAILCAT
ok("version 1 code with the members in the other order", legacy('{%s,"version":1}' % TC), LEGACY)
ok("version 1 code with whitespace in its JSON", legacy(' {\n\t"version" : 1 ,\r\n\t"tailcat" : "%s"\n}\n' % TAILCAT), LEGACY)
bad("version 1 without a version", legacy("{%s}" % TC), "malformed")
bad("version 1 without an address", legacy('{"version":1}'), "malformed")
bad("version 1 with an unknown field", legacy('{"version":1,%s,"secret":"x"}' % TC), "malformed")
bad("version 1 with upper-case names", legacy('{"VERSION":1,"TAILCAT":"%s"}' % TAILCAT), "malformed")
bad("version 1 with a capitalised name", legacy('{"Version":1,%s}' % TC), "malformed")
bad("version 1 with the version twice", legacy('{"version":1,"version":1,%s}' % TC), "malformed")
bad("version 1 with a wrong version before the right one", legacy('{"version":"x","version":1,%s}' % TC), "malformed")
bad("version 1 with a later version after the right one", legacy('{"version":1,%s,"version":2}' % TC), "malformed")
bad("version 1 with the address twice", legacy('{"version":1,%s,%s}' % (TC, TC)), "malformed")
bad("version 1 with an escaped name", legacy('{"versio\\u006e":1,%s}' % TC), "malformed")
bad("version 1 with the version as a string", legacy('{"version":"1",%s}' % TC), "malformed")
bad("version 1 with the version as a fraction", legacy('{"version":1.0,%s}' % TC), "malformed")
bad("version 1 with the version as an exponent", legacy('{"version":1e0,%s}' % TC), "malformed")
bad("version 1 with a negative version", legacy('{"version":-1,%s}' % TC), "malformed")
bad("version 1 with a leading zero in the version", legacy('{"version":01,%s}' % TC), "malformed")
bad("version 1 with the version as true", legacy('{"version":true,%s}' % TC), "malformed")
bad("version 1 with the version as null", legacy('{"version":null,%s}' % TC), "malformed")
bad("version 1 with the address as a number", legacy('{"version":1,"tailcat":1}'), "malformed")
bad("version 1 with the address as null", legacy('{"version":1,"tailcat":null}'), "malformed")
bad("version 1 with an escape in the address", legacy('{"version":1,"tailcat":"%s"}' % TAILCAT.replace("tc", "t\\u0063", 1)), "malformed")
bad("version 1 with a space in the address", legacy('{"version":1,"tailcat":"%s"}' % (TAILCAT[:40] + " " + TAILCAT[40:])), "malformed")
# What every version of the container shares is judged before the version: both members,
# a version of at least 1, and an address that starts as every Tailcat address does. Only
# then is another version reported as that. The outline of the address is judged after the
# version, since a later version might spell the rest of it differently.
bad("version 1 container with a later version", legacy('{"version":2,%s}' % TC), "unknown_version")
bad("version 1 container with a very large version", legacy('{"version":%s,%s}' % ("9" * 40, TC), ), "unknown_version")
bad("version 1 container with a later version and a short address", legacy('{"version":2,"tailcat":"tc_x"}'), "unknown_version")
bad("version 1 container with version zero", legacy('{"version":0,%s}' % TC), "malformed")
bad("version 1 container with a later version and another kind of address", legacy('{"version":2,"tailcat":"x"}'), "malformed")
bad("version 1 container with a later version and no address", legacy('{"version":2}'), "malformed")
bad("version 1 container with a later version and an empty address", legacy('{"version":2,"tailcat":""}'), "malformed")

# The join screen cannot parse a Tailcat address, but both sides check its outline.
bad("version 1 with an empty address", legacy('{"version":1,"tailcat":""}'), "malformed")
bad("version 1 with the address prefix alone", legacy('{"version":1,"tailcat":"tc"}'), "malformed")
bad("version 1 with something that is not a Tailcat address", legacy('{"version":1,"tailcat":"example"}'), "malformed")
bad("version 1 with an address too short for a key", legacy('{"version":1,"tailcat":"%s"}' % TAILCAT[:50]), "malformed")
assert len(TAILCAT[2:-2]) % 4 == 1
bad("version 1 with an address cut inside a byte", legacy('{"version":1,"tailcat":"%s"}' % TAILCAT[:-2]), "malformed")
bad("version 1 with an address that is not a CBOR map", legacy('{"version":1,"tailcat":"tc%s"}' % ("A" + TAILCAT[3:])), "malformed")
bad("version 1 with an address lacking its prefix", legacy('{"version":1,"tailcat":"%s"}' % TAILCAT[2:]), "malformed")

# Unpadded base64 has one spelling for every payload. A final character with stray low bits
# decodes to the same bytes in a lenient decoder.
assert len(LEGACY[5:]) % 4 == 0
spare = legacy(PAYLOAD + " ")
assert len(spare[5:]) % 4 == 2 and spare[-1] == "A"
ok("version 1 code with one byte in its last base64 group", spare, LEGACY)
bad("version 1 with stray bits in its last base64 character", spare[:-1] + "B", "malformed")

# Text is measured before anything else is done with it, in UTF-16 code units, which is how
# the join screen's field counts.
LIMIT = 8192
ok("as long as the field allows", CODE + " " * (LIMIT - len(CODE)))
bad("one character longer than the field allows", CODE + " " * (LIMIT - len(CODE) + 1), "too_long")
padded = legacy(PAYLOAD + " " * 3000)
assert len(LEGACY) < len(padded) < LIMIT
ok("version 1 code padded with JSON whitespace", padded, LEGACY)
padded = legacy(PAYLOAD + " " * 6000)
assert len(padded) > LIMIT
bad("version 1 code padded with JSON whitespace past the limit", padded, "too_long")
# Characters of three bytes each: more bytes than the limit, fewer code units.
bad("long text partly in another script", "\u62db" * 200 + "x" * (LIMIT - 400), "malformed")
# A character outside the basic plane is four bytes and two code units.
bad("exactly the limit with characters outside the basic plane", "\U0001F600" * 100 + "x" * (LIMIT - 200), "malformed")
bad("one over the limit with characters outside the basic plane", "\U0001F600" * 100 + "x" * (LIMIT - 199), "too_long")

# Every character a decoder drops before it reads a code, as inclusive ranges. Dashes and
# underscores are in here although they are kept while reading a version 1 code.
ignorable = [
    [0x00, 0x2f], [0x3a, 0x40], [0x5b, 0x60], [0x7b, 0xa0],
    [0xab, 0xab], [0xad, 0xad], [0xb4, 0xb4], [0xbb, 0xbb],
    [0x2000, 0x206f], [0x3000, 0x303f], [0xfeff, 0xfeff],
]

names = [entry["name"] for entry in accept + reject]
assert len(names) == len(set(names)), "vector names must be unique"

out = pathlib.Path(__file__).with_name("vectors.json")
out.write_text(json.dumps({"accept": accept, "reject": reject, "ignorable": ignorable}, indent=2, ensure_ascii=True) + "\n")
print(f"{out}: {len(accept)} accepted, {len(reject)} rejected, sample code has {len(CODE)} characters")
