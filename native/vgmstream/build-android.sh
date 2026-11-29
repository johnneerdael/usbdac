#!/bin/sh
# Private qualification only. Arguments: ABI NDK verified-archive prepared-source output.
set -eu
export PYTHONDONTWRITEBYTECODE=1
abi=$1
ndk=$2
archive=$3
source_stage=$4
output=$5
case "$abi" in arm64-v8a|armeabi-v7a|x86_64|x86) ;; *) echo "unsupported ABI" >&2; exit 2;; esac
root=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
cmake_bin=${CMAKE:-cmake}
mkdir -p "$output"
promote_install() {
python3 - "$output" "$2" "$abi" "$1" <<'PY'
import ctypes, errno, fcntl, hashlib, json, os, pathlib, shutil, stat, sys, tempfile, uuid

root = pathlib.Path(sys.argv[1]).resolve(strict=True)
action = sys.argv[4]
if action not in ('recover', 'promote'):
    raise RuntimeError('invalid promotion action')
stage = None
if action == 'promote':
    stage_path = pathlib.Path(sys.argv[2])
    if stage_path.is_symlink():
        raise RuntimeError('staged install must not be a symlink')
    stage = stage_path.resolve(strict=True)
abi = sys.argv[3]
install = root / 'install'
journal = root / '.vgm-promotion.json'
lock_path = root / '.vgm-promotion.lock'
commit = '5bc6ae578876b1e75bec581c8eb264b2cc8a9c66'
archive = '104b73e6c3bf1b815461e9a9047caccd6a71af5650178eab1e3281b0ee456bc2'

def exists(path):
    return os.path.lexists(path)

def rename_noreplace(source, destination):
    """Move a directory only if no entry appeared at its destination."""
    libc = ctypes.CDLL(None, use_errno=True)
    src, dst = os.fsencode(source), os.fsencode(destination)
    if sys.platform == 'darwin':
        operation = libc.renamex_np
        operation.argtypes = [ctypes.c_char_p, ctypes.c_char_p, ctypes.c_uint]
        result = operation(src, dst, 0x00000004)  # RENAME_EXCL
    elif sys.platform.startswith('linux'):
        operation = libc.renameat2
        operation.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
        result = operation(-100, src, -100, dst, 1)  # AT_FDCWD, RENAME_NOREPLACE
    else:
        raise RuntimeError('exclusive directory promotion is unsupported on this host')
    if result != 0:
        code = ctypes.get_errno()
        raise OSError(code, os.strerror(code), str(destination))

def managed(path):
    """Accept only an intact install with this producer's private receipt."""
    try:
        if path.is_symlink() or not path.is_dir():
            return False
        receipt = path / 'private-receipt.json'
        if receipt.is_symlink() or not receipt.is_file():
            return False
        data = json.loads(receipt.read_text(encoding='utf-8'))
        if (data.get('distributionAllowed') is not False or data.get('commit') != commit or
            data.get('archiveSha256') != archive or data.get('abi') != abi or
            not isinstance(data.get('files'), dict)):
            return False
        expected = data['files']
        if any(not isinstance(name, str) or not name or '\\' in name or
               pathlib.PurePosixPath(name).is_absolute() or
               any(part in ('.', '..') for part in name.split('/')) or
               not isinstance(digest, str) or len(digest) != 64 or
               any(ch not in '0123456789abcdef' for ch in digest)
               for name, digest in expected.items()):
            return False
        actual = {}
        actual_dirs = set()
        for directory, dirs, files in os.walk(path, followlinks=False):
            for name in dirs + files:
                item = pathlib.Path(directory) / name
                mode = item.lstat().st_mode
                if not (stat.S_ISREG(mode) or stat.S_ISDIR(mode)):
                    return False
                if stat.S_ISDIR(mode):
                    actual_dirs.add(item.relative_to(path).as_posix())
                if stat.S_ISREG(mode):
                    relative = item.relative_to(path).as_posix()
                    if relative != 'private-receipt.json':
                        actual[relative] = hashlib.sha256(item.read_bytes()).hexdigest()
        expected_dirs = set()
        for relative in list(expected) + ['private-receipt.json']:
            parent = pathlib.PurePosixPath(relative).parent
            while parent != pathlib.PurePosixPath('.'):
                expected_dirs.add(parent.as_posix())
                parent = parent.parent
        return bool(expected) and actual == expected and actual_dirs == expected_dirs
    except (OSError, ValueError, TypeError):
        return False

def read_journal():
    if journal.is_symlink() or not journal.is_file():
        raise RuntimeError('invalid promotion journal; preserve it for review')
    data = json.loads(journal.read_text(encoding='utf-8'))
    name, token = data.get('backup'), data.get('token')
    if (data.get('abi') != abi or not isinstance(name, str) or
        not name.startswith('.vgm-backup-') or '/' in name or name in ('.', '..') or
        not isinstance(token, str) or len(token) != 32 or
        not isinstance(data.get('hadOld'), bool)):
        raise RuntimeError('unrecognized promotion journal; preserve it for review')
    backup = root / name
    if backup.is_symlink() or not backup.is_dir():
        raise RuntimeError('promotion backup missing or unsafe; preserve journal')
    owner = backup / 'OWNER'
    if owner.is_symlink() or not owner.is_file() or owner.read_text(encoding='ascii') != token:
        raise RuntimeError('promotion backup ownership mismatch; preserve journal')
    if {p.name for p in backup.iterdir()} - {'OWNER', 'old'}:
        raise RuntimeError('unexpected backup contents; preserve journal')
    return data, backup

def recover():
    if not exists(journal):
        return
    data, backup = read_journal()
    old = backup / 'old'
    remove_old = False
    if exists(old):
        if not managed(old):
            raise RuntimeError('backup is not an intact managed install')
        if not exists(install):
            rename_noreplace(old, install)
        else:
            if not managed(install):
                raise RuntimeError('install and backup both exist; install is unrecognized')
            remove_old = True
    elif data['hadOld'] and not exists(install):
        raise RuntimeError('neither managed install nor recorded backup exists')
    if exists(install) and not managed(install):
        raise RuntimeError('unrecognized install; preserve journal')
    # The install is now valid. Drop the journal first so interruption while
    # deleting an empty owned backup cannot strand the next invocation.
    journal.unlink()
    if remove_old:
        shutil.rmtree(old)
    (backup / 'OWNER').unlink()
    backup.rmdir()

if stage is not None and (stage.parent != root or not stage.name.startswith('.install.') or not managed(stage)):
    raise RuntimeError('staged install is not a verified owned candidate')
flags = os.O_CREAT | os.O_RDWR | getattr(os, 'O_NOFOLLOW', 0)
fd = os.open(lock_path, flags, 0o600)
try:
    if not stat.S_ISREG(os.fstat(fd).st_mode):
        raise RuntimeError('promotion lock is not a regular file')
    fcntl.flock(fd, fcntl.LOCK_EX)
    recover()
    if action == 'recover':
        sys.exit(0)
    # AGP creates the declared output directory before the producer runs.
    # rmdir succeeds only for the exact empty directory; a symlink, concurrent
    # entry or any other unexpected change fails rather than being deleted.
    if exists(install):
        if install.is_symlink() or not install.is_dir():
            raise RuntimeError('existing install is not a regular directory')
        try:
            os.rmdir(install)
        except OSError as error:
            if error.errno not in (errno.ENOTEMPTY, errno.EEXIST):
                raise
    had_old = exists(install)
    if had_old and not managed(install):
        raise RuntimeError('existing install is not an intact managed install; refusing replacement')
    prior_identity = None
    if had_old:
        previous = install.lstat()
        prior_identity = (previous.st_dev, previous.st_ino)
    backup = pathlib.Path(tempfile.mkdtemp(prefix='.vgm-backup-', dir=root))
    token = uuid.uuid4().hex
    (backup / 'OWNER').write_text(token, encoding='ascii')
    # Link a complete temporary record into place without replacing another file.
    tmp = root / ('.vgm-journal-' + token)
    with tmp.open('x', encoding='utf-8') as stream:
        json.dump({'abi': abi, 'backup': backup.name, 'token': token, 'hadOld': had_old}, stream)
        stream.flush()
        os.fsync(stream.fileno())
    os.link(tmp, journal)
    tmp.unlink()
    try:
        if had_old:
            rename_noreplace(install, backup / 'old')
            moved = (backup / 'old').lstat()
            if (moved.st_dev, moved.st_ino) != prior_identity or not managed(backup / 'old'):
                rename_noreplace(backup / 'old', install)
                raise RuntimeError('install changed during promotion; restored without replacement')
        rename_noreplace(stage, install)
        recover()
    except BaseException:
        # A later invocation can also recover if interruption prevents this.
        recover()
        raise
finally:
    if stage is not None and exists(stage) and not stage.is_symlink() and managed(stage):
        shutil.rmtree(stage)
    os.close(fd)
PY
}
promote_install recover ""
case "$("$cmake_bin" --version | sed -n '1p')" in 'cmake version 3.22.1'*) ;; *) echo 'CMake 3.22.1 required' >&2; exit 2;; esac
test -x "${NINJA:?SDK ninja required}"
test -f "$ndk/build/cmake/android.toolchain.cmake"
grep -q '^Pkg.Revision = 28.2.13676358$' "$ndk/source.properties"
python3 "$root/verify_source.py" "$archive" "$source_stage"
build="$output/build"
"$cmake_bin" -S "$root" -B "$build" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF \
  -DVGM_PRIVATE_ARCHIVE="$archive" -DVGM_PRIVATE_SOURCE="$source_stage" \
  -DCMAKE_EXPORT_COMPILE_COMMANDS=ON
"$cmake_bin" --build "$build" --target vgmstream_host libvgmstream --parallel 4
stage=$(mktemp -d "$output/.install.XXXXXXXX")
trap 'rm -rf "$stage"' EXIT HUP INT TERM
mkdir -p "$stage/lib" "$stage/include"
cp "$build/libvgmstream_host.a" "$stage/lib/"
cp "$build/upstream/src/libvgmstream.a" "$stage/lib/"
cp "$root/session.h" "$root/host_io.h" "$source_stage/src/libvgmstream.h" "$source_stage/src/libvgmstream_streamfile.h" "$stage/include/"
cp "$source_stage/prepared-manifest.json" "$stage/source-manifest.json"
cp "$build/compile_commands.json" "$stage/compile-commands.json"
cp "$build/CMakeCache.txt" "$stage/cmake-cache.txt"
python3 - "$stage" "$abi" "$ndk" "$root" <<'PY'
import hashlib,json,pathlib,sys
root,abi,ndk,source=pathlib.Path(sys.argv[1]),sys.argv[2],sys.argv[3],pathlib.Path(sys.argv[4])
files={p.relative_to(root).as_posix():hashlib.sha256(p.read_bytes()).hexdigest()
       for p in sorted(root.rglob('*')) if p.is_file()}
inputs={name:hashlib.sha256((source/name).read_bytes()).hexdigest() for name in
        ['CMakeLists.txt','build-android.sh','prepare_source.py','verify_source.py','inventory.py',
         'session.c','session.h','host_io.c','host_io.h']}
(root/'private-receipt.json').write_text(json.dumps({
 'distributionAllowed':False,'commit':'5bc6ae578876b1e75bec581c8eb264b2cc8a9c66',
 'archiveSha256':'104b73e6c3bf1b815461e9a9047caccd6a71af5650178eab1e3281b0ee456bc2',
 'abi':abi,'platform':26,'ndk':ndk,'build':'Release static PIC core only',
 'profiles':['brstm-pcm16','fsb1-2-pcm16','bcstm-pcm16le','bfstm-pcm16le','bfstm-pcm16be',
             'wem-riff-pcm16','wem-rifx-pcm16','adx-fixed2','adx-standard3'],
 'inputs':inputs,'files':files},indent=2)+'\n')
PY
trap - EXIT HUP INT TERM
promote_install promote "$stage"
