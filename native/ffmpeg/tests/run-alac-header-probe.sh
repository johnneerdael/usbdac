#!/bin/bash
set -euo pipefail

# Uses scratch only; FFmpeg and ffprobe on PATH generate and inspect real media.
root=$(cd "$(dirname "$0")/../../.." && pwd)
scratch=${1:?provide a fresh scratch directory outside the repository}
mkdir -p "$scratch"
scratch=$(cd "$scratch" && pwd)
case "$scratch/" in "$root/"*) echo 'scratch must be outside the repository' >&2; exit 2;; esac
mode=${2:-build}
if [ "$mode" != build ] && [ "$mode" != --retained ]; then echo 'invalid mode' >&2; exit 2; fi
if [ "$mode" = build ] && [ -n "$(ls -A "$scratch")" ]; then echo 'scratch directory must be empty' >&2; exit 2; fi
evidence=${3:-$scratch}
mkdir -p "$evidence"
set -x
if [ "$mode" = build ]; then
ffmpeg -version
ffprobe -version
sdk=$(xcrun --sdk macosx --show-sdk-path)
cc=$(xcrun --find clang)
ar=$(xcrun --find ar)
ranlib=$(xcrun --find ranlib)
archive="$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz"
printf '%s  %s\n' 1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433 "$archive" | shasum -a 256 -c -
gpg_home=$(mktemp -d /tmp/usbdac-alac-gpg.XXXXXX)
chmod 700 "$gpg_home"
trap 'rm -rf "$gpg_home"' EXIT
GNUPGHOME="$gpg_home" gpg --batch --import "$root/native/ffmpeg/vendor/ffmpeg-devel.asc"
GNUPGHOME="$gpg_home" gpg --batch --status-fd 1 --verify "$root/native/ffmpeg/vendor/ffmpeg-9.1.tar.xz.asc" "$archive" > "$scratch/signature-status.txt"
awk '$1=="[GNUPG:]" && $2=="VALIDSIG" && $3=="FCF986EA15E6E293A5644F10B4322F04D67658D8" {valid=1} END {exit !valid}' "$scratch/signature-status.txt"
tar -xf "$archive" -C "$scratch"
mkdir -p "$scratch/build"
cd "$scratch/build"
"$scratch/ffmpeg-9.1/configure" --cc="$cc" --ar="$ar" --ranlib="$ranlib" --host-cc="$cc" --extra-cflags="-isysroot $sdk" --extra-ldflags="-isysroot $sdk" --host-cflags="-isysroot $sdk" --host-ldflags="-isysroot $sdk" --disable-everything --disable-programs --disable-doc --disable-network --disable-autodetect --disable-x86asm --enable-avformat --enable-avcodec --enable-avutil --enable-demuxer=mov,caf
make -j "$(getconf _NPROCESSORS_ONLN)"
"$cc" -isysroot "$sdk" -std=c11 -D_XOPEN_SOURCE=700 -I. -I"$scratch/ffmpeg-9.1" "$root/native/ffmpeg/tests/alac_header_probe.c" libavformat/libavformat.a libavcodec/libavcodec.a libavutil/libavutil.a -lm -lz -liconv -framework CoreFoundation -framework Security -o "$scratch/alac-header-probe"

pcm="$root/android/usbdac-formats-essential/src/test/resources/expanded/ref24.pcm"
for kind in faststart tail; do
    if [ "$kind" = faststart ]; then
        ffmpeg -v error -y -stream_loop -1 -f s32le -ar 48000 -ac 2 -i "$pcm" -t 30 -c:a alac -sample_fmt s32p -bits_per_raw_sample 24 -movflags +faststart "$scratch/$kind.m4a"
    else
        ffmpeg -v error -y -stream_loop -1 -f s32le -ar 48000 -ac 2 -i "$pcm" -t 30 -c:a alac -sample_fmt s32p -bits_per_raw_sample 24 "$scratch/$kind.m4a"
    fi
done
ffmpeg -v error -y -stream_loop -1 -f s32le -ar 48000 -ac 2 -i "$pcm" -t 30 -c:a alac -sample_fmt s32p -bits_per_raw_sample 24 "$scratch/original.caf"

# Move the complete pakt chunk only; data and cookie remain byte-identical.
python3 - "$scratch" <<'PY'
import pathlib, struct, sys
p=pathlib.Path(sys.argv[1]); raw=(p/'original.caf').read_bytes()
assert raw[:4] == b'caff'
chunks=[]; pos=8
while pos < len(raw):
    tag=raw[pos:pos+4]; size=struct.unpack_from('>q',raw,pos+4)[0]
    assert size >= 0 and pos+12+size <= len(raw)
    chunks.append((tag,raw[pos:pos+12+size])); pos+=12+size
assert pos == len(raw) and sum(t==b'data' for t,_ in chunks)==1 and sum(t==b'pakt' for t,_ in chunks)==1
data=next(c for c in chunks if c[0]==b'data'); pakt=next(c for c in chunks if c[0]==b'pakt')
assert len(data[1])-16 > 1048576
others=[c for c in chunks if c[0] not in (b'data',b'pakt')]
for name,ordered in [('pakt-before',[*others,pakt,data]),('pakt-after',[*others,data,pakt])]:
    (p/(name+'.caf')).write_bytes(raw[:8]+b''.join(c for _,c in ordered))
unknown=data[1][:4]+struct.pack('>q',-1)+data[1][12:]
(p/'data-minus-one.caf').write_bytes(raw[:8]+b''.join(c for _,c in others)+pakt[1]+unknown)
PY
fi

status=0
for file in "$scratch/faststart.m4a" "$scratch/tail.m4a" "$scratch/pakt-before.caf" "$scratch/pakt-after.caf" "$scratch/data-minus-one.caf"; do
    echo "=== $file ==="
    ffprobe -v error -select_streams a:0 -count_packets -show_entries stream=codec_name,sample_rate,channels,bits_per_raw_sample,nb_read_packets -of default=nw=1 "$file"
    packet_json="$evidence/$(basename "$file").packets.json"
    ffprobe -v error -select_streams a:0 -show_entries stream=codec_name,sample_rate,channels,bits_per_raw_sample:packet=pos,size -of json "$file" > "$packet_json"
    python3 - "$file" "$packet_json" "$scratch/pakt-before.caf" "$evidence/pakt-before.caf.packets.json" <<'PY'
import json, os, struct, sys
doc=json.load(open(sys.argv[2])); stream=doc['streams']; packets=doc.get('packets',[])
assert len(stream)==1 and stream[0]['codec_name']=='alac' and int(stream[0]['sample_rate'])==48000 and stream[0]['channels']==2
assert int(stream[0]['bits_per_raw_sample']) == 24
with open(sys.argv[1], 'rb') as f:
    caf=sys.argv[1].endswith('.caf'); pos=8 if caf else 0; length=os.fstat(f.fileno()).st_size; extents=[]; pakt=None; data_header=None
    while pos < length:
        f.seek(pos); h=f.read(12 if caf else 8); assert len(h)==(12 if caf else 8)
        tag=h[:4] if caf else h[4:8]; n=struct.unpack('>q' if caf else '>I',h[4:12] if caf else h[:4])[0]; hdr=len(h)
        if not caf and n==1: n=struct.unpack('>Q',f.read(8))[0]; hdr=16
        if n==(-1 if caf else 0): end=length
        else: end=pos+hdr+n if caf else pos+n
        assert end>=pos+hdr and end<=length
        if tag==(b'data' if caf else b'mdat'): extents.append((pos+hdr+(4 if caf else 0),end)); data_header=pos
        if caf and tag==b'pakt':
            assert pakt is None and n >= 24; f.seek(pos+hdr); pakt=f.read(n); assert len(pakt)==n
        pos=end
    assert pos==length and len(extents)==1
if sys.argv[1].endswith('/data-minus-one.caf'):
    assert pakt is not None and data_header is not None
    raw=open(sys.argv[1],'rb').read(); twin=open(sys.argv[3],'rb').read()
    assert len(raw)==len(twin) and raw[:data_header+4]==twin[:data_header+4] and raw[data_header+12:]==twin[data_header+12:]
    assert struct.unpack_from('>q',raw,data_header+4)[0]==-1
    assert struct.unpack_from('>q',twin,data_header+4)[0]==len(twin)-data_header-12
    count,valid,priming,remainder=struct.unpack_from('>qqII',pakt)
    assert 1<count<=262144 and valid>0
    sizes=[]; cursor=24
    for _ in range(count):
        size=0
        for byte_index in range(4):
            assert cursor<len(pakt); b=pakt[cursor]; cursor+=1
            size=(size<<7)|(b&127)
            if not b&128: break
        else: raise AssertionError('packet size varint exceeds four bytes')
        assert size>0; sizes.append(size)
    assert sum(sizes)==extents[0][1]-extents[0][0] and sum(sizes)>1048576
    twin_packets=json.load(open(sys.argv[4]))['packets']; assert len(twin_packets)==count
    offset=0
    for size,p in zip(sizes,twin_packets):
        assert int(p['size'])==size and int(p['pos'])-extents[0][0]==offset
        offset+=size
    print('independent_pakt_count=%d packet_bytes=%d valid_frames=%d priming=%d remainder=%d finite_twin_exact=1 packet_spans_match=1' % (count,offset,valid,priming,remainder))
    print('unknown_size_native_packet_delivery_and_index=not_proven')
    sys.exit(0)
assert len(packets)>1 and sum(int(p['size']) for p in packets)>1048576
end=0
for p in packets:
    start=int(p['pos']); size=int(p['size'])
    assert size>0 and start>=end and extents[0][0]<=start and start+size<=extents[0][1]; end=start+size
print('independent_packet_count=%d packet_bytes=%d' % (len(packets),sum(int(p['size']) for p in packets)))
PY
    case "$file" in *.caf) format=caf;; *) format=mov;; esac
    "$scratch/alac-header-probe" "$format" "$file" || status=1
done
exit "$status"
