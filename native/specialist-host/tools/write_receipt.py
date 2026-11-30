#!/usr/bin/env python3
import argparse,hashlib,json,pathlib,platform,subprocess
p=argparse.ArgumentParser();p.add_argument('--root',type=pathlib.Path,required=True);p.add_argument('--scratch',type=pathlib.Path,required=True);p.add_argument('--exit',type=int,required=True);p.add_argument('--stage',type=pathlib.Path,required=True);p.add_argument('--font',type=pathlib.Path,required=True);p.add_argument('--notices',type=pathlib.Path,required=True);a=p.parse_args();r=a.root;s=a.scratch;stage=a.stage;asset=a.font
def sha(p):return hashlib.sha256(p.read_bytes()).hexdigest() if p.is_file() else None
files={'fluidsynth_archive':stage/'fluidsynth-cd8b576.tar.gz','gcem_archive':stage/'gcem-012ae73.zip','asset':asset,'patch':r/'native/specialist-host/patches/0001-private-scoped-loader.patch','inventory':s/'inventory.json','midi_manifest':s/'midi/manifest.json'}
for notice in ('MuseScore_General_License.md','MuseScore_General_Readme.md','MuseScore_General_Sample_Sources.csv','MuseScore_General_Changelog.md','VERSION'):files['notice_'+notice]=a.notices/notice
for mode in ('stock','private'):
 for name,path in {'cache':s/mode/'CMakeCache.txt','config':s/mode/'config.h','exe':s/mode/'specialist_case','cases':s/mode/'host-evidence/receipt.json'}.items():files[mode+'_'+name]=path
 for rel in ('src/synth/fluid_synth.c','src/sfloader/fluid_samplecache.c','src/config.cmake','CMakeLists.txt'):files[mode+'_'+rel]=s/(mode+'-src')/rel
info={'scope':'isolated FluidSynth SF2 software-only host proof; no Android, SF3, other engine or DAC claim','exit':a.exit,'platform':platform.platform(),'fluid_commit':'cd8b576ae6d33b805378356e5b33ec9f9c5b2e1b','gcem_commit':'012ae73c6d0a2cb09ffe86475f5c6fba3926e200','source_signature_status':'GitHub generated source archives; no signature authenticity verified','asset_status':'publisher SF2 unchanged; content hash verified, no signature verified','hashes':{k:sha(v) for k,v in files.items()}}
for mode in ('stock','private'):
 exe=files[mode+'_exe'];info[mode+'_linkage']=subprocess.run(['otool','-L',str(exe)],capture_output=True,text=True).stdout if exe.is_file() else None
(s/'source-receipt.json').write_text(json.dumps(info,indent=2)+'\n')
