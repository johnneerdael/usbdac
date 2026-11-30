#!/usr/bin/env python3
import argparse,hashlib,json,pathlib,platform,subprocess
p=argparse.ArgumentParser();p.add_argument('--root',type=pathlib.Path,required=True);p.add_argument('--scratch',type=pathlib.Path,required=True);p.add_argument('--archive',type=pathlib.Path,required=True);p.add_argument('--source-receipt',type=pathlib.Path,required=True);p.add_argument('--exit',type=int,required=True);a=p.parse_args();s=a.scratch;r=a.root
def sha(path):
 if not path.is_file():return None
 h=hashlib.sha256()
 with path.open('rb') as f:
  while b:=f.read(1048576):h.update(b)
 return h.hexdigest()
files={'official_archive':a.archive,'source_receipt':a.source_receipt,'license':s/'source/LICENSE','static_library':s/'source/bin/libopenmpt.a','fixture_manifest':s/'corpus/manifest.json','host_executable':s/'host/openmpt_case','host_cache':s/'host/CMakeCache.txt','host_cases':s/'host/case-results/receipt.json','archive_objects':s/'archive-objects.txt','archive_undefined':s/'archive-undefined.txt','generator':r/'native/openmpt-host/tools/generate_corpus.py','independent_inspector':r/'native/openmpt-host/tests/verify_fixture.py','case_runner':r/'native/openmpt-host/tests/run_cases.py','adapter':r/'native/openmpt-host/src/openmpt_host.c','admission':r/'native/openmpt-host/src/tracker_inventory.c','build_recipe':r/'native/openmpt-host/CMakeLists.txt'}
exe=files['host_executable'];d={'scope':'isolated macOS plain MOD/XM/IT host proof only','exit':a.exit,'platform':platform.platform(),'commit':'dc4ddcf682763d55c33dcf6c874a3153dea7b304','signature':'release/tag authenticity not verified; source-preparation receipt describes unsigned commit and absent tested signature URLs','hashes':{k:sha(v) for k,v in files.items()},'linkage':subprocess.run(['otool','-L',str(exe)],capture_output=True,text=True).stdout if exe.is_file() else None,'limits':'no compressed variants, Android, device, generic timing or independent timbre claim'}
(s/'source-receipt.json').write_text(json.dumps(d,indent=2)+'\n')
