"""Edits a raw TrueHD stream for the IEC 61937 packer test vectors.

Usage: truehd_edit.py in.thd out.thd RANGES
  RANGES: comma-separated access-unit index ranges to keep, each optionally
  shifting input_timing, e.g. "0-128,192-256:+200,256-:+100". The check nibble
  is adjusted so each access unit header keeps its parity.
"""
import sys

data = open(sys.argv[1], 'rb').read()
aus = []; i = 0
while i < len(data):
    n = (int.from_bytes(data[i:i+2], 'big') & 0xfff) * 2
    aus.append(bytearray(data[i:i+n])); i += n
out = bytearray()
for r in sys.argv[3].split(','):
    span, _, shift = r.partition(':')
    a, b = span.split('-')
    for au in aus[int(a): int(b) if b else len(aus)]:
        au = bytearray(au)
        if shift:
            nib = lambda v: ((v >> 12) ^ (v >> 8) ^ (v >> 4) ^ v) & 0xF
            old_t = int.from_bytes(au[2:4], 'big')
            t = (old_t + int(shift)) & 0xffff
            au[2:4] = t.to_bytes(2, 'big')
            # keep the header parity: flip the check nibble by the timing change
            au[0] ^= (nib(old_t) ^ nib(t)) << 4
        out += au
open(sys.argv[2], 'wb').write(out)
print(len(aus), 'access units')
