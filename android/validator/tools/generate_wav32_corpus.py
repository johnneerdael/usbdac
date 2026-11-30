"""Generate analytical WAV32 v1 corpus. Python stdlib, no decoder involved; CC0-1.0."""
import hashlib
import json
import pathlib
import struct

out = pathlib.Path(__file__).resolve().parent.parent / 'src/main/assets/file-format-corpus'
pattern = [-2147483648, -1, 1, 2147483647, 16777217, 16777218, 0, -2]
cases = []
for channels in (1, 2):
    frames = 24000
    samples = [pattern[(i * channels + c) % len(pattern)] if i not in (0, frames - 1)
               else ((2147483647 if c == 0 else -2147483648) if i == 0
                     else (1 if c == 0 else -1))
               for i in range(frames) for c in range(channels)]
    pcm = struct.pack('<' + 'i' * len(samples), *samples)
    wav = (b'RIFF' + struct.pack('<I', 36 + len(pcm)) + b'WAVEfmt '
           + struct.pack('<IHHIIHH', 16, 1, channels, 48000, 48000 * channels * 4,
                         channels * 4, 32) + b'data' + struct.pack('<I', len(pcm)) + pcm)
    name = f'wav32-{channels}ch.wav'
    (out / name).write_bytes(wav)
    cases.append(dict(case_id=f'wav32-{channels}ch', profile_id='pcm_s32le_wav',
                      file=name, channels=channels, frames=frames, bytes=len(wav),
                      sha256=hashlib.sha256(wav).hexdigest(),
                      reference_sha256=hashlib.sha256(pcm).hexdigest()))
# A valid three-channel PCM file exercises the supplied sink's unsupported-format path.
channels = 3
frames = 480
pcm = struct.pack('<' + 'i' * (frames * channels),
                  *(pattern[(i * channels + c) % len(pattern)] for i in range(frames) for c in range(channels)))
wav = (b'RIFF' + struct.pack('<I', 36 + len(pcm)) + b'WAVEfmt '
       + struct.pack('<IHHIIHH', 16, 1, channels, 48000, 48000 * channels * 4,
                     channels * 4, 32) + b'data' + struct.pack('<I', len(pcm)) + pcm)
(out / 'wav32-3ch-unsupported.wav').write_bytes(wav)
negative = dict(case_id='wav32-3ch-unsupported', file='wav32-3ch-unsupported.wav',
                bytes=len(wav), sha256=hashlib.sha256(wav).hexdigest(),
                expectation='unsupported_format_no_output')
manifest = dict(schema_version=1, corpus_id='development_wav32_subset', version=1,
                generator='analytical-pattern-v1',
                generator_description='Signed 32-bit little-endian analytical pattern; first and last frames are boundary impulses; 48000 Hz.',
                pattern=pattern, cases=cases, negative_cases=[negative], license='CC0-1.0')
(out / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
