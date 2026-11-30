# Private Android qualification

This candidate is not approved for distribution. The compiled upstream core is
broad and has not passed the source, notice, security and redistribution gates.
No publication or default Player registration is provided by this module.

The private grouped checkpoint needs the verified raw archive and the accepted
prepared source stage through `usbdac.vgmstreamArchive` and
`usbdac.vgmstreamSource`; the four ABI tasks use separate build directories.
Run the module's debug unit, release AAR and debug Android-test assembly
together, then inspect each ABI's actual archive, ELF, link map, export set,
NEEDED list and 16 KiB alignment. A one-ABI override is diagnostic only.

The separate private `VgmstreamR8GoalConsumer` stage must consume the actual
release AAR with normal minification and no test-only keep references. Inspect
the mapping and DEX to confirm the registered `VgmstreamNativeInput` methods and
`VgmstreamNativeIo` callbacks remain with their JNI descriptors; inspect final
APK ABI payloads, ZIP storage and 16 KiB zip alignment. During an explicitly
assigned software runtime, exercise a real source/session entry in that shrunk
consumer. This stage uses the existing private clean-consumer convention and
must not add a shared runner or public sample. Assembly/inspection alone does
not establish shrunk runtime success.

The debug child-lease test bridge is absent from the release compilation.
Its independent sibling lease proves ownership, not a format requiring a
companion. HCA provenance/positive, external codec closure, complete format
matrix, actual required companions, Android/USB playback and source/relink
admission remain separate gates.

The module-local configured backend is a private opt-in source change. It
structurally inspects standalone BRSTM, BCSTM, BFSTM, FSB1/2 and clear ADX
encoding 2/3 before deferred activation, and uses the shared normalized PCM
route. Stereo requires an explicit association-scoped trusted FL/FR order;
mono is reported without inventing a speaker identity. WEM RIFF/RIFX remains
with the stock reader when that reader accepts it. Wider PCM kinds, genuine
companion decoding, Android AudioTrack presentation and USB physical output
are not established by the backend source. Re-run the isolated Android
session controls because its late-prepare retirement path has changed, then
run the configured software composition gates only after the shared layout
batch is frozen. Software USB negotiation/handoff is separate from physical
DAC qualification, which is outside this task.
