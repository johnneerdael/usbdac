package dev.usbdac.player;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.source.chunk.BundledChunkExtractor;
import androidx.media3.exoplayer.source.chunk.ChunkExtractor;
import androidx.media3.extractor.ChunkIndex;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Wraps the actual pinned extractor; no extractor implementation is replaced. */
@UnstableApi
final class ObservedDashChunkExtractorFactory implements ChunkExtractor.Factory {
  private final BundledChunkExtractor.Factory delegate = new BundledChunkExtractor.Factory();
  private final AdaptiveEac3ObservationStore.ChunkSourceOwner owner;
  ObservedDashChunkExtractorFactory(AdaptiveEac3ObservationStore.ChunkSourceOwner owner) { this.owner = owner; }
  @Override public ChunkExtractor.Factory setSubtitleParserFactory(SubtitleParser.Factory value) { delegate.setSubtitleParserFactory(value); return this; }
  @Override public ChunkExtractor.Factory experimentalParseSubtitlesDuringExtraction(boolean value) { delegate.experimentalParseSubtitlesDuringExtraction(value); return this; }
  @Override public ChunkExtractor.Factory experimentalSetCodecsToParseWithinGopSampleDependencies(int value) { delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(value); return this; }
  @Override public Format getOutputTextFormat(Format value) { return delegate.getOutputTextFormat(value); }
  @Override public @Nullable ChunkExtractor createProgressiveMediaExtractor(int type, Format format, boolean emsg,
      List<Format> captions, @Nullable TrackOutput emsgOutput, PlayerId playerId) {
    ChunkExtractor value = delegate.createProgressiveMediaExtractor(type, format, emsg, captions, emsgOutput, playerId);
    if (value == null) return null;
    boolean candidate = type == C.TRACK_TYPE_AUDIO &&
        ("audio/eac3".equals(format.sampleMimeType) || "audio/eac3-joc".equals(format.sampleMimeType) ||
         (format.codecs != null && (format.codecs.equals("ec-3") || format.codecs.startsWith("ec-3."))));
    return candidate ? new Extractor(value, owner) : value;
  }
  private static final class Extractor implements ChunkExtractor {
    private final ChunkExtractor child; private final AdaptiveEac3ObservationStore.ChunkSourceOwner owner;
    private final Map<Integer, TeeOutput> outputs = new HashMap<>();
    Extractor(ChunkExtractor child, AdaptiveEac3ObservationStore.ChunkSourceOwner owner) { this.child = child; this.owner = owner; }
    @Override public @Nullable ChunkIndex getChunkIndex() { return child.getChunkIndex(); }
    @Override public @Nullable Format[] getSampleFormats() { return child.getSampleFormats(); }
    @Override public void init(@Nullable TrackOutputProvider provider, long startUs, long endUs) {
      for (TeeOutput output : outputs.values()) output.resetForInit();
      if (provider == null) { child.init(null, startUs, endUs); return; }
      child.init((id, type) -> {
        TrackOutput target = provider.track(id, type);
        if (type != C.TRACK_TYPE_AUDIO) return target;
        TeeOutput existing = outputs.get(id);
        if (existing == null) { existing = new TeeOutput(this, owner, id, target); outputs.put(id, existing); }
        else existing.target = target;
        return existing;
      }, startUs, endUs);
    }
    @Override public boolean read(ExtractorInput input) throws IOException {
      boolean entered;
      try { entered = owner.enterExtractor(this, new AdaptiveEac3ObservationStore.ExtractorInputMarker(input)); }
      catch (RuntimeException error) { owner.invalidate(); entered = false; }
      try { return child.read(input); }
      finally { if (entered) ObservedDashChunkSourceFactory.safe(owner, () -> owner.leaveExtractor(this)); }
    }
    @Override public void release() { for (TeeOutput output : outputs.values()) output.resetForRelease(); outputs.clear(); child.release(); }
  }
  private static final class TeeOutput implements TrackOutput {
    final Object extractor; final AdaptiveEac3ObservationStore.ChunkSourceOwner owner; final int trackId;
    TrackOutput target; private final ByteArrayOutputStream pending = new ByteArrayOutputStream(); private boolean unavailable; private boolean enabled;
    TeeOutput(Object extractor, AdaptiveEac3ObservationStore.ChunkSourceOwner owner, int trackId, TrackOutput target) {
      this.extractor = extractor; this.owner = owner; this.trackId = trackId; this.target = target;
    }
    @Override public void durationUs(long value) { target.durationUs(value); }
    @Override public void format(Format value) {
      boolean next = "audio/eac3".equals(value.sampleMimeType) || "audio/eac3-joc".equals(value.sampleMimeType);
      if (enabled != next && pending.size() != 0) { unavailable = true; pending.reset(); }
      enabled = next;
      target.format(value);
    }
    void resetForInit() { if (pending.size() != 0) { unavailable = true; owner.invalidate(); } pending.reset(); }
    void resetForRelease() { if (pending.size() != 0) owner.invalidate(); pending.reset(); unavailable = true; enabled = false; }
    private void copy(byte[] value, int offset, int count, int part) {
      if (unavailable || !enabled) return;
      if (part != SAMPLE_DATA_PART_MAIN || offset < 0 || count < 0 || count > value.length - offset || count > AdaptiveEac3ObservationStore.MAX_INIT - pending.size()) { unavailable = true; pending.reset(); return; }
      pending.write(value, offset, count);
    }
    @Override public int sampleData(DataReader input, int length, boolean allowEnd, int part) throws IOException {
      if (!enabled || unavailable) return target.sampleData(input, length, allowEnd, part);
      DataReader tee = (buffer, offset, requested) -> {
        int count = input.read(buffer, offset, requested);
        if (count > 0) try { copy(buffer, offset, count, part); } catch (RuntimeException error) { unavailable = true; }
        return count;
      };
      return target.sampleData(tee, length, allowEnd, part);
    }
    @Override public void sampleData(ParsableByteArray input, int length, int part) {
      if (enabled && !unavailable) try { copy(input.getData(), input.getPosition(), length, part); } catch (RuntimeException error) { unavailable = true; }
      target.sampleData(input, length, part);
    }
    @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData crypto) {
      if (enabled && !unavailable) try {
        byte[] all = pending.toByteArray(); int end = all.length - offset; int start = end - size;
        if (offset < 0 || size <= 0 || start != 0 || end < start) { unavailable = true; pending.reset(); }
        else {
          byte[] sample = Arrays.copyOfRange(all, start, end);
          byte[] trailing = Arrays.copyOfRange(all, end, all.length);
          pending.reset(); pending.write(trailing, 0, trailing.length);
          ObservedDashChunkSourceFactory.safe(owner, () -> owner.sample(extractor, trackId, timeUs, flags, sample, crypto != null || (flags & C.BUFFER_FLAG_ENCRYPTED) != 0));
        }
      } catch (RuntimeException error) { unavailable = true; pending.reset(); }
      target.sampleMetadata(timeUs, flags, size, offset, crypto);
    }
  }
}
