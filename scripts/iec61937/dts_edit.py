"""Edits a raw DTS core stream for the IEC 61937 packer test vectors.

Usage:
  dts_edit.py in.dts out.dts exss SIZE [INDEX OVERSIZE]
      Appends a DTS-HD extension substream of SIZE bytes after every core
      frame (OVERSIZE bytes after frame INDEX): a valid substream header and a
      zero body, which is all the IEC 61937 muxer looks at.
  dts_edit.py in.dts out.dts le
      Rewrites the stream as 16-bit little-endian words.
"""
import sys

src, dst, mode = sys.argv[1], sys.argv[2], sys.argv[3]
data = open(src, 'rb').read()
frames = []
i = 0
while i < len(data):
    assert data[i:i + 4] == b'\x7f\xfe\x80\x01', 'no core sync at %d' % i
    fsize = ((int.from_bytes(data[i + 5:i + 8], 'big') >> 4) & 0x3fff) + 1
    frames.append(data[i:i + fsize])
    i += fsize


def substream(size):
    # SYNCEXTSSH, UserDefinedBits(8), nExtSSIndex(2), bHeaderSizeType(1) = 1,
    # nuExtSSHeaderSize - 1 (12), nuExtSSFsize - 1 (20), zero-padded to 8 bytes.
    fields = ((0, 8), (0, 2), (1, 1), (16 - 1, 12), (size - 1, 20))
    bits, width = 0, 0
    for value, w in fields:
        bits, width = (bits << w) | value, width + w
    header = b'\x64\x58\x20\x25' + (bits << (64 - width)).to_bytes(8, 'big')
    return header + bytes(size - len(header))


out = bytearray()
if mode == 'le':
    for frame in frames:
        b = bytearray(frame)
        if len(b) % 2:
            b.append(0)
        for k in range(0, len(b), 2):
            b[k], b[k + 1] = b[k + 1], b[k]
        out += b
elif mode == 'exss':
    size = int(sys.argv[4])
    over_index = int(sys.argv[5]) if len(sys.argv) > 5 else -1
    over_size = int(sys.argv[6]) if len(sys.argv) > 6 else 0
    for n, frame in enumerate(frames):
        out += frame + substream(over_size if n == over_index else size)
else:
    sys.exit('unknown mode ' + mode)
open(dst, 'wb').write(out)
print(len(frames), 'frames')
