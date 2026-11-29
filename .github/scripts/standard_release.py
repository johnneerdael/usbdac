"""Build standard playback packs from a reviewed, exact offline input inventory.

The inventory is committed at native/release-closure.json; bytes are supplied
under USBDAC_RELEASE_INPUTS. It is deliberately absent until source and license
clearance is complete. No unlisted files are included in either archive.
"""
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile
import zipfile
import xml.etree.ElementTree as ET

from release_inventory import MAVEN, MAVEN_SUFFIXES

SPEC = Path('native/release-closure.json')
COMPONENTS = frozenset(('ffmpeg', 'wavpack', 'openmpt', 'sid', 'libresidfp',
                        'gme', 'fluidsynth', 'gcem', 'vgmstream', 'iec', 'musepack', 'usac', 'sf2'))
ABIS = ('arm64-v8a', 'armeabi-v7a', 'x86_64', 'x86')
ELF_MACHINES = {'arm64-v8a': ('ELF64', 'AArch64'), 'armeabi-v7a': ('ELF32', 'ARM'),
                'x86_64': ('ELF64', 'Advanced Micro Devices X86-64'), 'x86': ('ELF32', 'Intel 80386')}
SF2_SIZE = 215614036
SF2_SHA256 = 'ee51d2c4b1525e70f19a45909c4fd7a2e26d91d115fa89dbf5a6bc413d8b9bf3'
SF2_AUXILIARY = {
    'MuseScore_General_License.md': '5ad8d737e13c7f01f5b9674872a82a92b4ba253603e8ed14b9db12293550b4b9',
    'MuseScore_General_Readme.md': 'e4ee85d097cda49a7926ea73e59ea8b7bb90d6ad715f82d20c6bfddf5dcfeb4c',
    'MuseScore_General_Changelog.md': '19fbda185cbe1492d2525b13ba882ad20fcdbbfa739622bc9edcaa899c46cdb4',
    'MuseScore_General_Sample_Sources.csv': 'cbec757614fa47d2ba71a2f1276bf010918261d94987cfb678352e9755e9bdd4',
    'VERSION': '1f930dd1f133c1f97a94fe3acb8db34372cf4c01ffdb2b3ff4ca72f9494121e9',
    'inventory.json': '2e55149fbfe9ab4cd3493a380669efda90f28cd7b88d56badade76936451ae07',
}
SPECIALIST_INPUTS = {
    'inputs/fluidsynth-cd8b576.tar.gz': ('source', 'fluidsynth', 'source', '2a0ddb3563ae72830f0020923186e505260544031a285cc37699833eb9908813'),
    'inputs/gcem-012ae73.zip': ('source', 'gcem', 'source', '28159274c54e9640354852e172d10d88eb159f4e7f2fea42edbcd20105ed3526'),
    'inputs/MuseScore_General.sf2': ('inputs', 'sf2', 'asset', SF2_SHA256),
    'patches/0001-private-scoped-loader.patch': ('source', 'fluidsynth', 'patch', 'd287c8faf25c0280efd8c11b795c82ee76d10a3edcc79702f6a2ec5d04c0ef2d'),
    **{('inventory.json' if name == 'inventory.json' else f'notices/{name}'):
       ('inputs', 'sf2', 'evidence' if name == 'inventory.json' else 'notice', digest)
       for name, digest in SF2_AUXILIARY.items()},
}
USAC_GLUE = {
    'CMakeLists.txt': 'recipe',
    'source-files.json': 'recipe',
    'source-receipt.json': 'recipe',
    'framed-drc-receipt.json': 'recipe',
    'patches/framed-drc-v1.patch': 'patch',
    'exports.map': 'recipe',
    'include/usac_session.h': 'source',
    'src/usac_session.c': 'source',
    'src/usac_drc.c': 'source',
    'src/usac_drc.h': 'source',
    'src/usac_drc_frame.c': 'source',
    'src/usac_drc_frame.h': 'source',
    'src/usac_drc_slice.c': 'source',
    'src/usac_drc_slice.h': 'source',
    'src/usac_jni.c': 'source',
    'LICENSE': 'license',
    'NOTICE': 'notice',
}


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for data in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(data)
    return h.hexdigest()


def safe_path(value):
    if not isinstance(value, str):
        raise SystemExit('Invalid closure member path')
    path = PurePosixPath(value)
    if path.is_absolute() or not path.parts or any(p in ('', '.', '..') for p in path.parts) or str(path) != value:
        raise SystemExit(f'Unsafe closure path: {value!r}')
    return path


def checked_source(base, member):
    relative = safe_path(member['path'])
    path = base.joinpath(*relative.parts)
    if any(p.is_symlink() for p in (path, *path.parents) if p != base.parent):
        raise SystemExit(f'Symlink in closure input: {relative}')
    if not path.is_file() or path.stat().st_size != member['size'] or sha(path) != member['sha256']:
        raise SystemExit(f'Missing or changed closure input: {relative}')
    return path


def load_spec():
    source_sha = os.environ.get('SOURCE_SHA', 'HEAD')
    try:
        raw = subprocess.check_output(['git', 'show', f'{source_sha}:{SPEC}'], stderr=subprocess.PIPE)
    except subprocess.CalledProcessError:
        raise SystemExit('Standard release requires reviewed native/release-closure.json in the selected source')
    spec = json.loads(raw)
    if spec.get('schema') != 1 or set(spec) != {'schema', 'members', 'external_maven', 'qualification', 'gate_evidence', 'native_libraries', 'resolved_variants'}:
        raise SystemExit('Unsupported standard closure inventory')
    members = spec['members']
    if not isinstance(members, list) or not members:
        raise SystemExit('Empty standard closure inventory')
    names = set()
    roles = set()
    for item in members:
        if set(item) != {'pack', 'path', 'sha256', 'size', 'component', 'role'}:
            raise SystemExit('Invalid closure member fields')
        safe_path(item['path'])
        if item['pack'] not in ('source', 'inputs') or item['component'] not in (COMPONENTS | {'external'}) or item['role'] not in ('source', 'recipe', 'patch', 'license', 'notice', 'binary', 'asset', 'evidence'):
            raise SystemExit('Unrecognized closure member classification')
        key = (item['pack'], item['path'])
        if key in names or not isinstance(item['size'], int) or isinstance(item['size'], bool) or item['size'] <= 0 or not re.fullmatch('[0-9a-f]{64}', item['sha256']):
            raise SystemExit('Duplicate or invalid closure member')
        names.add(key)
        if item['pack'] == 'source':
            roles.add((item['component'], item['role']))
    for component in COMPONENTS - {'sf2'}:
        if not {(component, 'source'), (component, 'license')} <= roles:
            raise SystemExit(f'Missing corresponding source or license: {component}')
    musepack = [m for m in members if m['component'] == 'musepack' and m['pack'] == 'source']
    if not any(m['role'] == 'source' and m['sha256'] == 'a4b1742f997f83e1056142d556a8c20845ba764b70365ff9ccf2e3f81c427b2b' for m in musepack):
        raise SystemExit('Musepack r475 upstream archive is missing or changed')
    if not any(m['role'] == 'patch' for m in musepack) or not any(m['role'] == 'recipe' for m in musepack):
        raise SystemExit('Musepack patch and build recipe are required')
    usac = [m for m in members if m['component'] == 'usac' and m['pack'] == 'source']
    # The build uses the verified upstream archive, but the distributed source
    # pack contains only the decoder/common inputs, not upstream test media or
    # unrelated encoder tools. This selected-source manifest fixes every byte.
    try:
        usac_files = json.loads(checked_git_file('native/usac/source-files.json'))
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise SystemExit('Invalid libxaac decoder source manifest')
    if not isinstance(usac_files, dict) or not usac_files:
        raise SystemExit('Empty libxaac decoder source manifest')
    archive = checked_git_file('native/usac/vendor/libxaac-2fbadd57.tar.gz')
    if hashlib.sha256(archive).hexdigest() != '9154b93812a11ea9352c609077fc0c276914dd1fbaf0173f0d859529763f8844':
        raise SystemExit('Pinned libxaac build archive identity mismatch')
    upstream = {}
    root = 'libxaac-2fbadd57bca46693b7a077bcf1513131106d960c/'
    with tarfile.open(fileobj=io.BytesIO(archive), mode='r:gz') as source_archive:
        for item in source_archive:
            if item.isfile() and item.name.startswith((root + 'decoder/', root + 'common/')):
                relative = item.name.removeprefix(root)
                if relative in upstream:
                    raise SystemExit('Duplicate libxaac decoder source in archive')
                stream = source_archive.extractfile(item)
                if stream is None:
                    raise SystemExit('Unreadable libxaac decoder source')
                upstream[relative] = hashlib.sha256(stream.read()).hexdigest()
    if upstream != usac_files:
        raise SystemExit('libxaac source manifest differs from pinned build archive')
    try:
        framed = json.loads(checked_git_file('native/usac/framed-drc-receipt.json'))
        framed_patch = checked_git_file('native/usac/patches/framed-drc-v1.patch')
        framed_files = framed['files']
        framed_shim = framed['shim']
    except (UnicodeDecodeError, json.JSONDecodeError, KeyError, TypeError):
        raise SystemExit('Invalid libxaac framed DRC receipt')
    if (framed.get('version') != 1 or framed.get('upstream_commit') != '2fbadd57bca46693b7a077bcf1513131106d960c' or
        framed.get('patch') != 'patches/framed-drc-v1.patch' or
        framed.get('compile_definitions') != ['USBDAC_DRC_FRAMED_INPUT', 'LOUDNESS_LEVELING_SUPPORT'] or
        framed.get('patch_sha256') != hashlib.sha256(framed_patch).hexdigest() or
        not isinstance(framed_files, dict) or not framed_files or not isinstance(framed_shim, dict) or
        set(framed_shim) != {'src/usac_drc_frame.c', 'src/usac_drc_frame.h', 'src/usac_drc_slice.c', 'src/usac_drc_slice.h'}):
        raise SystemExit('libxaac framed DRC identity mismatch')
    for path, hashes in framed_files.items():
        if (path not in usac_files or not isinstance(hashes, dict) or set(hashes) != {'before', 'after'} or
            hashes['before'] != usac_files[path] or not re.fullmatch('[0-9a-f]{64}', hashes['after'])):
            raise SystemExit(f'Invalid libxaac patch file receipt: {path}')
    try:
        changed = [line[6:] for line in framed_patch.decode('utf-8').splitlines() if line.startswith('+++ b/')]
    except UnicodeDecodeError:
        raise SystemExit('Invalid libxaac patch encoding')
    if len(changed) != len(set(changed)) or set(changed) != set(framed_files):
        raise SystemExit('libxaac patch member list differs from receipt')
    for path, digest in framed_shim.items():
        if digest != hashlib.sha256(checked_git_file(f'native/usac/{path}')).hexdigest():
            raise SystemExit(f'Invalid libxaac shim receipt: {path}')
    source_members = {m['path'].removeprefix('usac/'): m['sha256'] for m in usac
                      if m['role'] == 'source' and m['path'].startswith(('usac/common/', 'usac/decoder/'))}
    if source_members != usac_files or any(not isinstance(path, str) or not path.startswith(('decoder/', 'common/')) or
           not isinstance(digest, str) or not re.fullmatch('[0-9a-f]{64}', digest) or
           source_members.get(path) != digest for path, digest in usac_files.items()):
        raise SystemExit('Pinned libxaac decoder/common source inputs are incomplete')
    # Require the precise selected-commit bridge and rebuild recipe, including
    # the checked source manifest. The curated tree and these files form a
    # self-contained CMake source root when the source ZIP is extracted.
    for relative, role in USAC_GLUE.items():
        path = f'usac/{relative}'
        matches = [m for m in usac if m['path'] == path and m['role'] == role]
        expected = hashlib.sha256(checked_git_file(f'native/usac/{relative}')).hexdigest()
        if len(matches) != 1 or matches[0]['sha256'] != expected:
            raise SystemExit(f'Missing or changed libxaac bridge source: {path}')
    sf2 = [m for m in members if m['component'] == 'sf2' and m['role'] == 'asset']
    if len(sf2) != 1 or sf2[0]['pack'] != 'inputs' or PurePosixPath(sf2[0]['path']).name != 'MuseScore_General.sf2' or sf2[0]['size'] != SF2_SIZE or sf2[0]['sha256'] != SF2_SHA256:
        raise SystemExit('Default SoundFont identity mismatch')
    for name, expected_hash in SF2_AUXILIARY.items():
        matches = [m for m in members if m['component'] == 'sf2' and PurePosixPath(m['path']).name == name]
        if len(matches) != 1 or matches[0]['sha256'] != expected_hash:
            raise SystemExit(f'SoundFont notice or preset inventory mismatch: {name}')
    if not isinstance(spec['external_maven'], list) or not spec['external_maven'] or not isinstance(spec['qualification'], dict) or set(spec['qualification']) != COMPONENTS:
        raise SystemExit('External dependency or component qualification inventory is incomplete')
    for entry in spec['external_maven']:
        if set(entry) != {'coordinate', 'artifact', 'path', 'sha256', 'kind'} or not re.fullmatch(r'[^: /]+:[^: /]+:[^: /]+', entry['coordinate']) or not re.fullmatch('[0-9a-f]{64}', entry['sha256']):
            raise SystemExit('Invalid external Maven verification identity')
        if entry['kind'] not in ('metadata', 'artifact'):
            raise SystemExit('Invalid external Maven object kind')
        if PurePosixPath(entry['artifact']).name != entry['artifact']:
            raise SystemExit('Invalid Maven artifact filename')
        group, name, version = entry['coordinate'].split(':')
        expected_path = '/'.join(('maven', group.replace('.', '/'), name, version, entry['artifact']))
        if entry['path'] != expected_path or not entry['artifact'].startswith(f'{name}-{version}'):
            raise SystemExit('External Maven path or filename does not match coordinate')
        matches = [m for m in members if m['pack'] == 'inputs' and m['component'] == 'external' and m['role'] == 'binary' and m['path'] == entry['path'] and m['sha256'] == entry['sha256']]
        if len(matches) != 1:
            raise SystemExit('External Maven object is not an exact input member')
    if len({(e['coordinate'], e['artifact']) for e in spec['external_maven']}) != len(spec['external_maven']):
        raise SystemExit('Duplicate external Maven artifact')
    for coordinate in {e['coordinate'] for e in spec['external_maven']}:
        objects = [e for e in spec['external_maven'] if e['coordinate'] == coordinate]
        name, version = coordinate.split(':')[1:]
        if not any(e['kind'] == 'metadata' and e['artifact'] == f'{name}-{version}.pom' for e in objects):
            raise SystemExit(f'Missing Maven POM metadata: {coordinate}')
    if not isinstance(spec['resolved_variants'], list) or not spec['resolved_variants']:
        raise SystemExit('Resolved variant artifact inventory is missing')
    libraries = spec['native_libraries']
    if not isinstance(libraries, list) or not libraries:
        raise SystemExit('Native library inventory is missing')
    identities = set()
    for item in libraries:
        if set(item) != {'owner', 'soname', 'sha256', 'needed', 'build_flags', 'min_sdk', 'page_alignment'}:
            raise SystemExit('Invalid native library inventory fields')
        if item['owner'] not in MAVEN or not re.fullmatch(r'lib[A-Za-z0-9_.+-]+\.so', item['soname']):
            raise SystemExit('Invalid native library owner or SONAME')
        identity = (item['owner'], item['soname'])
        if identity in identities:
            raise SystemExit('Duplicate native library owner and SONAME')
        identities.add(identity)
        if set(item['sha256']) != set(ABIS) or set(item['needed']) != set(ABIS) or any(not re.fullmatch('[0-9a-f]{64}', h) for h in item['sha256'].values()):
            raise SystemExit('Native library must declare all four ABI hashes and dependencies')
        if not isinstance(item['build_flags'], list) or not item['build_flags'] or any(not isinstance(x, str) or not x for x in item['build_flags']) or item['min_sdk'] != 26:
            raise SystemExit('Invalid native build flags or minimum SDK')
        alignments = item['page_alignment']
        if not isinstance(alignments, dict) or set(alignments) != set(ABIS):
            raise SystemExit('Native page requirements must cover all four ABIs')
        for abi, alignment in alignments.items():
            minimum = 16384 if abi in ('arm64-v8a', 'x86_64') else 4096
            if isinstance(alignment, bool) or not isinstance(alignment, int) or alignment < minimum or alignment & (alignment - 1):
                raise SystemExit(f'Invalid {abi} page alignment requirement')
        if any(not isinstance(deps, list) or len(deps) != len(set(deps)) or any(not re.fullmatch(r'lib[A-Za-z0-9_.+-]+\.so', dep) for dep in deps) for deps in item['needed'].values()):
            raise SystemExit('Invalid native ELF dependency inventory')
    if not any(item['owner'] == 'usbdac-formats-essential' and item['soname'] == 'libusbdac_musepack.so' for item in libraries):
        raise SystemExit('Musepack four-ABI native library is missing')
    if not any(item['owner'] == 'usbdac-formats-essential' and item['soname'] == 'libusbdac_usac.so' for item in libraries):
        raise SystemExit('libxaac four-ABI native library is missing')
    for component, record in spec['qualification'].items():
        if not isinstance(record, dict) or record.get('status') != 'qualified' or not isinstance(record.get('evidence'), list) or not record['evidence']:
            raise SystemExit(f'Unqualified component: {component}')
        evidence = {m['path'] for m in members if m['component'] == component and m['role'] == 'evidence'}
        if not set(record['evidence']) <= evidence:
            raise SystemExit(f'Unlisted qualification evidence: {component}')
    required_gates = {'native_abi_soname_flags', 'native_elf_dependencies_alignment',
                      'apk_resources_jni_registrations', 'apk_16k_zip_alignment', 'external_maven_verification',
                      'maven_rust_parity', 'source_license_clearance'}
    gates = spec['gate_evidence']
    if not isinstance(gates, dict) or set(gates) != required_gates:
        raise SystemExit('Required standard qualification evidence is incomplete')
    all_evidence = {m['path'] for m in members if m['role'] == 'evidence'}
    for gate, paths in gates.items():
        if not isinstance(paths, list) or not paths or not set(paths) <= all_evidence:
            raise SystemExit(f'Missing or undeclared gate evidence: {gate}')
    return spec


def assemble(assets, version):
    spec = load_spec()
    prepare_inputs()
    verify_resolved_variants(Path('android/build/release-resolution.json'), spec)
    base = Path(os.environ['USBDAC_RELEASE_INPUTS']).resolve(strict=True)
    for pack in ('source', 'inputs'):
        members = sorted((m for m in spec['members'] if m['pack'] == pack), key=lambda m: m['path'])
        with zipfile.ZipFile(assets / f'usbdac-{version}-playback-{pack}.zip', 'w', allowZip64=True) as archive:
            for item in members:
                path = checked_source(base, item)
                archive.write(path, item['path'], compress_type=zipfile.ZIP_STORED)
    shutil.copyfile('android/build/release-resolution.json', assets / f'usbdac-{version}-resolution.json')
    manifest = {'schema': 1, 'version': version, 'spec': spec,
                'packs': {pack: {'sha256': sha(assets / f'usbdac-{version}-playback-{pack}.zip'),
                                 'size': (assets / f'usbdac-{version}-playback-{pack}.zip').stat().st_size}
                          for pack in ('source', 'inputs')}}
    if any(entry['size'] >= 2 * 1024**3 for entry in manifest['packs'].values()):
        raise SystemExit('Playback pack exceeds GitHub release asset size limit')
    output = assets / f'usbdac-{version}-playback-manifest.json'
    output.write_text(json.dumps(manifest, sort_keys=True, indent=2) + '\n')
    return manifest


def verify_packs(assets, version):
    manifest = json.loads((assets / f'usbdac-{version}-playback-manifest.json').read_text())
    if manifest.get('schema') != 1 or manifest.get('version') != version or manifest.get('spec') != load_spec():
        raise SystemExit('Playback closure manifest mismatch')
    verify_resolved_variants(assets / f'usbdac-{version}-resolution.json', manifest['spec'])
    for pack in ('source', 'inputs'):
        path = assets / f'usbdac-{version}-playback-{pack}.zip'
        if manifest['packs'][pack] != {'sha256': sha(path), 'size': path.stat().st_size}:
            raise SystemExit(f'Playback {pack} pack mismatch')
        expected = {m['path']: m for m in manifest['spec']['members'] if m['pack'] == pack}
        with zipfile.ZipFile(path) as archive:
            infos = archive.infolist()
            if len(infos) != len(expected) or {i.filename for i in infos} != set(expected):
                raise SystemExit(f'Playback {pack} pack membership mismatch')
            for info in infos:
                h = hashlib.sha256()
                with archive.open(info) as source:
                    for chunk in iter(lambda: source.read(1024 * 1024), b''):
                        h.update(chunk)
                if info.file_size != expected[info.filename]['size'] or h.hexdigest() != expected[info.filename]['sha256']:
                    raise SystemExit(f'Playback pack member mismatch: {info.filename}')
    return manifest


def checked_git_file(path):
    source = os.environ.get('SOURCE_SHA', 'HEAD')
    try:
        return subprocess.check_output(['git', 'show', f'{source}:{path}'], stderr=subprocess.PIPE)
    except subprocess.CalledProcessError:
        raise SystemExit(f'Missing committed release verification input: {path}')


def verify_external_maven(spec):
    # The selected commit, not a mutable local verification file, defines the
    # exact external artifacts Gradle is allowed to consume.
    try:
        verification = ET.fromstring(checked_git_file('android/gradle/verification-metadata.xml'))
    except ET.ParseError:
        raise SystemExit('Invalid Gradle dependency verification metadata')
    verified = set()
    for component in verification.findall('.//{*}component'):
        coordinate = ':'.join(component.get(k, '') for k in ('group', 'name', 'version'))
        for artifact in component.findall('{*}artifact'):
            for checksum in artifact.findall('{*}sha256'):
                verified.add((coordinate, artifact.get('name'), checksum.get('value')))
    declared = {(x['coordinate'], x['artifact'], x['sha256']) for x in spec['external_maven']}
    if not declared <= verified:
        raise SystemExit('External Maven artifacts lack committed Gradle verification identities')
    # A committed, resolved release runtime lock is required to establish the
    # transitive module set; do not infer completeness from a hand-picked list.
    lines = checked_git_file('android/gradle/release-runtime.lockfile').decode().splitlines()
    locked = set()
    for line in lines:
        line = line.strip()
        if not line or line.startswith('#') or line.startswith('empty='):
            continue
        coordinate, separator, configurations = line.partition('=')
        if not separator or not configurations or not re.fullmatch(r'[^: /]+:[^: /]+:[^: /]+', coordinate):
            raise SystemExit('Malformed release runtime dependency lock')
        if not coordinate.startswith('dev.usbdac:'):
            locked.add(coordinate)
    if locked != {entry['coordinate'] for entry in spec['external_maven']}:
        raise SystemExit('External Maven inventory does not match the locked runtime closure')


def _prepare_release_inputs():
    spec = load_spec()
    verify_external_maven(spec)
    for path in ('android/settings.gradle.kts', 'android/build.gradle.kts', 'android/gradle/verification-metadata.xml'):
        local = Path(path)
        if local.is_symlink() or not local.is_file() or local.read_bytes() != checked_git_file(path):
            raise SystemExit(f'Release build configuration differs from selected source: {path}')
    try:
        base = Path(os.environ['USBDAC_RELEASE_INPUTS']).resolve(strict=True)
    except KeyError:
        raise SystemExit('USBDAC_RELEASE_INPUTS is required for standard release')
    for member in spec['members']:
        checked_source(base, member)
    repo = base / 'maven'
    expected = {e['path'].removeprefix('maven/') for e in spec['external_maven']}
    if not repo.is_dir() or any(p.is_symlink() for p in repo.rglob('*')):
        raise SystemExit('Offline Maven repository is missing or contains a symlink')
    found = {str(p.relative_to(repo)) for p in repo.rglob('*') if p.is_file()}
    if found != expected:
        raise SystemExit('Offline Maven repository has missing or unexpected objects')
    return spec, base, repo


def prepare_inputs():
    return _prepare_release_inputs()[2]


def prepare_specialist_stage(destination, spec, base):
    """Materialize the exact verified release members expected by Gradle."""
    destination = Path(destination)
    if not destination.is_absolute() or destination.exists() or destination.is_symlink():
        raise SystemExit('Specialist destination must be a new absolute path')
    destination.parent.mkdir(parents=True, exist_ok=True)
    stage = Path(tempfile.mkdtemp(prefix='.usbdac-specialist-', dir=destination.parent))
    try:
        for relative, (pack, component, role, digest) in SPECIALIST_INPUTS.items():
            inventory_path = f'specialist/{relative}'
            matches = [member for member in spec['members']
                       if member['pack'] == pack and member['path'] == inventory_path
                       and member['component'] == component and member['role'] == role
                       and member['sha256'] == digest]
            if len(matches) != 1:
                raise SystemExit(f'Missing exact specialist input: {inventory_path}')
            # _prepare_release_inputs has already verified this path. Hash the
            # staged copy to catch a concurrent change during the copy.
            source = base.joinpath(*safe_path(matches[0]['path']).parts)
            target = stage / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            if sha(target) != digest or target.stat().st_size != matches[0]['size']:
                raise SystemExit(f'Copied specialist input differs: {inventory_path}')
        os.rename(stage, destination)
    finally:
        if stage.exists():
            shutil.rmtree(stage)
    return destination


def prepare_standard_build(destination):
    spec, base, repo = _prepare_release_inputs()
    prepare_specialist_stage(destination, spec, base)
    return repo


def verify_resolved_variants(root, spec):
    report = root
    if not report.is_file() or report.is_symlink():
        raise SystemExit('Gradle did not attest standard release resolution')
    resolved = json.loads(report.read_text())
    if not isinstance(resolved, list) or resolved != spec['resolved_variants']:
        raise SystemExit('Resolved Gradle variants differ from reviewed release inventory')
    declared = {(e['coordinate'], e['artifact'], e['sha256']) for e in spec['external_maven'] if e['kind'] == 'artifact'}
    observed = set()
    for item in resolved:
        if set(item) != {'project', 'configuration', 'coordinate', 'artifact', 'sha256', 'attributes'} or not isinstance(item['attributes'], dict):
            raise SystemExit('Malformed resolved Gradle variant evidence')
        identity = (item['coordinate'], item['artifact'], item['sha256'])
        if identity not in declared:
            raise SystemExit('Resolved external artifact is not in the verified pack')
        observed.add(identity)
    if observed != declared:
        raise SystemExit('Artifact inventory includes unselected or missing runtime bytes')


def verify_elf_geometry(headers, page, file_size, identity):
    """Require ABI-page-compatible LOAD mapping and a contained RELRO region."""
    segments = {'LOAD': [], 'GNU_RELRO': []}
    for line in headers.splitlines():
        fields = line.split()
        if not fields or fields[0] not in segments:
            continue
        if len(fields) < 8:
            raise SystemExit(f'Malformed ELF program header: {identity}')
        try:
            offset, address, _physical, file_bytes, mem_bytes = (int(v, 0) for v in fields[1:6])
            alignment = int(fields[-1], 0)
        except ValueError:
            raise SystemExit(f'Malformed ELF program header numbers: {identity}')
        flags = ''.join(fields[6:-1])
        if file_bytes > mem_bytes or offset + file_bytes > file_size:
            raise SystemExit(f'Invalid ELF program header extent: {identity}')
        segments[fields[0]].append((offset, address, file_bytes, mem_bytes, flags, alignment))
    loads, relros = segments['LOAD'], segments['GNU_RELRO']
    if not loads or len(relros) != 1:
        raise SystemExit(f'Missing LOAD or unique GNU_RELRO segment: {identity}')
    for offset, address, _filesz, _memsz, _flags, alignment in loads:
        if (alignment < page or alignment & (alignment - 1)
                or (address - offset) % alignment or (address - offset) % page):
            raise SystemExit(f'ELF LOAD alignment or offset congruence mismatch: {identity}')
    offset, address, filesz, memsz, _flags, _alignment = relros[0]
    if not memsz or (address + memsz) % page or (address - offset) % page:
        raise SystemExit(f'Invalid GNU_RELRO page geometry: {identity}')
    # The RELRO must describe the same file-to-memory mapping as a writable
    # LOAD and be wholly inside that segment, including any zero-filled tail.
    if not any('W' in flags and address >= load_address
               and address + memsz <= load_address + load_memsz
               and offset >= load_offset and offset + filesz <= load_offset + load_filesz
               and address - load_address == offset - load_offset
               for load_offset, load_address, load_filesz, load_memsz, flags, _align in loads):
        raise SystemExit(f'GNU_RELRO is outside its writable LOAD mapping: {identity}')


def verify_native(root, version, spec):
    tool = shutil.which('llvm-readelf') or shutil.which('readelf')
    if not tool:
        raise SystemExit('ELF inspection requires llvm-readelf or readelf')
    expected = {(item['owner'], abi, item['soname']): item
                for item in spec['native_libraries'] for abi in ABIS}
    seen = set()
    installed = set()
    with tempfile.TemporaryDirectory(prefix='usbdac-elf-') as tmp:
        for owner in MAVEN:
            aar_path = root / 'maven' / 'dev' / 'usbdac' / owner / version / f'{owner}-{version}.aar'
            with zipfile.ZipFile(aar_path) as aar:
                for info in aar.infolist():
                    if not info.filename.startswith('jni/') or info.is_dir():
                        continue
                    parts = PurePosixPath(info.filename).parts
                    if len(parts) != 3 or parts[1] not in ABIS or not parts[2].endswith('.so'):
                        raise SystemExit(f'Unexpected native AAR entry: {owner}/{info.filename}')
                    key = (owner, parts[1], parts[2])
                    installed_key = (parts[1], parts[2])
                    if key not in expected or key in seen or installed_key in installed:
                        raise SystemExit(f'Unexpected or colliding native library: {key}')
                    seen.add(key)
                    installed.add(installed_key)
                    item = expected[key]
                    binary = Path(tmp) / 'library.so'
                    with aar.open(info) as source, binary.open('wb') as target:
                        shutil.copyfileobj(source, target)
                    if sha(binary) != item['sha256'][parts[1]]:
                        raise SystemExit(f'Native library hash mismatch: {key}')
                    header = subprocess.check_output([tool, '-hW', str(binary)], text=True)
                    cls, machine = ELF_MACHINES[parts[1]]
                    if not re.search(r'^\s*Class:\s*' + re.escape(cls) + r'\s*$', header, re.M) or not re.search(r'^\s*Machine:\s*' + re.escape(machine) + r'\s*$', header, re.M):
                        raise SystemExit(f'Native ELF ABI mismatch: {key}')
                    dynamic = subprocess.check_output([tool, '-dW', str(binary)], text=True)
                    sonames = re.findall(r'\(SONAME\).*?\[(.*?)\]', dynamic)
                    needed = re.findall(r'\(NEEDED\).*?\[(.*?)\]', dynamic)
                    if sonames != [item['soname']] or sorted(needed) != sorted(item['needed'][parts[1]]):
                        raise SystemExit(f'Native ELF SONAME or dependencies mismatch: {key}')
                    headers = subprocess.check_output([tool, '-lW', str(binary)], text=True)
                    verify_elf_geometry(headers, item['page_alignment'][parts[1]], binary.stat().st_size, key)
    if seen != set(expected):
        raise SystemExit('Native AAR inventory is incomplete')


def runtime_lock(root, version, manifest):
    verify_external_maven(manifest['spec'])
    verify_native(root, version, manifest['spec'])
    soundfont = root / 'maven' / 'dev' / 'usbdac' / 'usbdac-soundfont-musescore' / version / f'usbdac-soundfont-musescore-{version}.aar'
    with zipfile.ZipFile(soundfont) as aar:
        matches = [item for item in aar.infolist() if item.filename == 'assets/usbdac/soundfonts/MuseScore_General.sf2']
        if len(matches) != 1 or matches[0].file_size != SF2_SIZE:
            raise SystemExit('SoundFont AAR resource is missing or duplicated')
        h = hashlib.sha256()
        with aar.open(matches[0]) as resource:
            for chunk in iter(lambda: resource.read(1024 * 1024), b''):
                h.update(chunk)
        if h.hexdigest() != SF2_SHA256:
            raise SystemExit('SoundFont AAR resource identity mismatch')
    artifacts = []
    for name in MAVEN:
        for suffix in MAVEN_SUFFIXES:
            path = root / 'maven' / 'dev' / 'usbdac' / name / version / f'{name}-{version}{suffix}'
            artifacts.append({'path': str(path.relative_to(root)), 'sha256': sha(path), 'size': path.stat().st_size})
    return {'status': 'STAGED_INTERNAL', 'schema': {'major': 1, 'minor': 0},
            'coordinate': 'dev.usbdac:usbdac-player-android-runtime', 'version': version,
            'repository': 'https://maven.pkg.github.com/johnneerdael/android-usbdac',
            'artifacts': artifacts, 'external_maven': manifest['spec']['external_maven'],
            'playback_manifest_sha256': sha(root / 'assets' / f'usbdac-{version}-playback-manifest.json')}


def package_player(lock):
    # Package from a private clean source snapshot, never mutate the checkout.
    with tempfile.TemporaryDirectory(prefix='usbdac-player-package-') as tmp:
        snapshot = Path(tmp) / 'source'
        snapshot.mkdir()
        source_sha = os.environ.get('SOURCE_SHA', 'HEAD')
        if subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() != subprocess.check_output(['git', 'rev-parse', source_sha], text=True).strip():
            raise SystemExit('Packaging checkout does not match selected source')
        archive = Path(tmp) / 'source.tar'
        with archive.open('wb') as output:
            subprocess.run(['git', 'archive', '--format=tar', 'HEAD'], stdout=output, check=True)
        with tarfile.open(archive) as source:
            source.extractall(snapshot, filter='data')
        (snapshot / 'crates/usbdac-player/android-runtime-lock.json').write_text(json.dumps(lock, sort_keys=True, indent=2) + '\n')
        subprocess.run(['cargo', 'package', '--locked', '-p', 'usbdac-player', '--no-verify'], cwd=snapshot, check=True)
        target = Path('target/package')
        target.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(snapshot / 'target/package' / f"usbdac-player-{lock['version']}.crate", target / f"usbdac-player-{lock['version']}.crate")
