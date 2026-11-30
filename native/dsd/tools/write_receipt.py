#!/usr/bin/env python3
import argparse,hashlib,json,pathlib,platform,subprocess
p=argparse.ArgumentParser();p.add_argument('--scratch',type=pathlib.Path,required=True);p.add_argument('--root',type=pathlib.Path,required=True);p.add_argument('--exit',type=int,default=0);a=p.parse_args()
def sha(path):return hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None
s=a.scratch;r=a.root; source=s/'ffmpeg-9.1';patched=s/'ffmpeg-9.1-patched'
paths={'archive':r/'native/ffmpeg/vendor/ffmpeg-9.1.tar.xz','signature':r/'native/ffmpeg/vendor/ffmpeg-9.1.tar.xz.asc','key':r/'native/ffmpeg/vendor/ffmpeg-devel.asc','patch':r/'native/dsd/patches/0001-dsf-ceil-valid-bytes-and-type5.patch','base_dsfdec':source/'libavformat/dsfdec.c','patched_dsfdec':patched/'libavformat/dsfdec.c','dsddec':source/'libavcodec/dsddec.c','samplefmt':source/'libavutil/samplefmt.h','corpus_manifest':s/'corpus/manifest.json'}
for mode in ('baseline','patched'):
    for name,rel in {'config_h':'config.h','config_mak':'ffbuild/config.mak','avformat':'libavformat/libavformat.a','avcodec':'libavcodec/libavcodec.a','avutil':'libavutil/libavutil.a'}.items():paths[f'{mode}_{name}']=s/(mode+'-ffmpeg')/rel
    paths[f'{mode}_exe']=s/(mode+'-host')/'dsf_case';paths[f'{mode}_cases']=s/(mode+'-host')/'case-results/receipt.json'
receipt={'scope':'standalone FFmpeg 9.1 DSF host only; no Android, DST, SACD, converter or physical output','revision':'74e4393595cf2b5857f0da925c4e0dd74ea306e5','expected_signer':'FCF986EA15E6E293A5644F10B4322F04D67658D8','checkpoint_exit':a.exit,'platform':platform.platform(),'hashes':{k:sha(v) for k,v in paths.items()},'signature_status':(s/'signature-status.txt').read_text() if (s/'signature-status.txt').exists() else None,'requested_config':'see build_checkpoint.sh; inspect config_h/config_mak for actual resolution','source_license':'FFmpeg LGPL-2.1-or-later original notices retained in signed source archive; enabled version3 configuration; host adapter GPL-3.0-only'}
for mode in ('baseline','patched'):
    exe=paths[f'{mode}_exe'];receipt[f'{mode}_linkage']=subprocess.run(['otool','-L',str(exe)],capture_output=True,text=True).stdout if exe.is_file() else None
(s/'source-receipt.json').write_text(json.dumps(receipt,indent=2)+'\n')
