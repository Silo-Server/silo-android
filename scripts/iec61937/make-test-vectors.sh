#!/usr/bin/env bash
# Regenerates the IEC 61937 packer test vectors in
# android-shared/src/androidUnitTest/resources/iec61937/.
#
# Each <name>.spdif is what FFmpeg's IEC 61937 muxer makes of <name>'s stream:
#   ffmpeg -i <input> -c:a copy -f spdif <name>.spdif
# The packers must reproduce it byte for byte. The inputs are short sine tones
# encoded by FFmpeg itself, so no third-party media is involved.
#
# Usage: FFMPEG=/path/to/ffmpeg scripts/iec61937/make-test-vectors.sh
# Use an FFmpeg built from trunk at or after the commit named in the packers'
# file headers; older releases frame TrueHD timing discontinuities differently.
set -euo pipefail

ffmpeg="${FFMPEG:-ffmpeg}"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out="$(cd "${here}/../.." && pwd)/android-shared/src/androidUnitTest/resources/iec61937"
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT
cd "${work}"

q=(-hide_banner -loglevel error -y)
surround="pan=5.1|c0=c0|c1=c0|c2=c0|c3=c0|c4=c0|c5=c0"
tone() { echo "sine=frequency=440:sample_rate=$1:duration=$2"; }

# TrueHD: 48, 96 and 44.1 kHz, and a 48 kHz stream with 64 access units cut
# out and its input timing shifted, for the MAT padding paths at a timing
# discontinuity.
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 48000 0.25)" -af "${surround}" -c:a truehd -strict -2 truehd_48k.thd
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 96000 0.15)" -ac 2 -c:a truehd -strict -2 truehd_96k.thd
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 44100 0.15)" -ac 2 -c:a truehd -strict -2 truehd_44k1.thd
python3 -I "${here}/truehd_edit.py" truehd_48k.thd truehd_48k_cut.thd "0-128,192-256:+200,256-:+100"
for name in truehd_48k truehd_96k truehd_44k1 truehd_48k_cut; do
  "${ffmpeg}" "${q[@]}" -i "${name}.thd" -c:a copy -f spdif "${name}.spdif"
done

# DTS core (type I) at 48 and 44.1 kHz; a full-rate 44.1 kHz stream whose
# frames fill the repetition period exactly, so FFmpeg drops the preamble;
# and the 48 kHz stream as little-endian words, which must frame exactly as
# the big-endian one (no reference of its own).
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 48000 0.12)" -af "${surround}" -c:a dca -b:a 768k -strict -2 dts_48k.dts
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 44100 0.12)" -af "${surround}" -c:a dca -b:a 768k -strict -2 dts_44k1.dts
"${ffmpeg}" "${q[@]}" -f lavfi -i "$(tone 44100 0.06)" -af "${surround}" -c:a dca -strict -2 dts_44k1_full.dts
python3 -I "${here}/dts_edit.py" dts_48k.dts dts_48k_le.dts le
for name in dts_48k dts_44k1 dts_44k1_full; do
  "${ffmpeg}" "${q[@]}" -i "${name}.dts" -c:a copy -f spdif "${name}.spdif"
done

# DTS-HD (type IV): the cores with an extension substream after each frame,
# at FFmpeg's -dtshd_rate for each core rate, and a 48 kHz stream whose fourth
# frame overflows the burst so the core-only fallback starts.
python3 -I "${here}/dts_edit.py" dts_48k.dts dtshd_48k.dts exss 3000
python3 -I "${here}/dts_edit.py" dts_44k1.dts dtshd_44k1.dts exss 3000
python3 -I "${here}/dts_edit.py" dts_48k.dts dtshd_48k_overflow.dts exss 3000 3 32000
"${ffmpeg}" "${q[@]}" -i dtshd_48k.dts -c:a copy -f spdif -dtshd_rate 768000 dtshd_48k.spdif
"${ffmpeg}" "${q[@]}" -i dtshd_44k1.dts -c:a copy -f spdif -dtshd_rate 705600 dtshd_44k1.spdif
"${ffmpeg}" "${q[@]}" -i dtshd_48k_overflow.dts -c:a copy -f spdif -dtshd_rate 768000 dtshd_48k_overflow.spdif

mkdir -p "${out}"
for file in ./*.thd ./*.dts ./*.spdif; do
  [ -e "${file}" ] || continue
  gzip -9 -n -c "${file}" > "${out}/$(basename "${file}").gz"
done
echo "Wrote $(ls "${out}" | wc -l) files to ${out}"
