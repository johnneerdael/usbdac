package dev.usbdac.player;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.TimestampAdjuster;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.hls.HlsExtractorFactory;
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.text.SubtitleParser;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Wrap the stock extractor; input call scopes are evidence, never load selection. */
@UnstableApi
final class ObservedHlsExtractorFactory implements HlsExtractorFactory {
  private HlsExtractorFactory delegate;
  private final HlsProducerScopes scopes;
  ObservedHlsExtractorFactory(HlsExtractorFactory delegate, HlsProducerScopes scopes) { this.delegate = delegate; this.scopes = scopes; }
  @Override public HlsExtractorFactory setSubtitleParserFactory(SubtitleParser.Factory factory) { delegate = delegate.setSubtitleParserFactory(factory); return this; }
  @Override public HlsExtractorFactory experimentalParseSubtitlesDuringExtraction(boolean enabled) { delegate = delegate.experimentalParseSubtitlesDuringExtraction(enabled); return this; }
  @Override public HlsExtractorFactory experimentalSetCodecsToParseWithinGopSampleDependencies(int codecs) { delegate = delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs); return this; }
  @Override public Format getOutputTextFormat(Format format) { return delegate.getOutputTextFormat(format); }
  @Override public HlsMediaChunkExtractor createExtractor(Uri uri, Format format, @Nullable List<Format> captions,
      TimestampAdjuster adjuster, Map<String, List<String>> headers, ExtractorInput input, PlayerId playerId) throws IOException {
    long generation = scopes.generation();
    View view = new View(input, scopes);
    HlsProducerScopes.Call call = scopes.enter(input, generation, 0);
    HlsMediaChunkExtractor child;
    try { child = delegate.createExtractor(uri, format, captions, adjuster, headers, view, playerId); }
    finally { scopes.leave(call); }
    try { scopes.creation(generation, uri, format, adjuster, input, headers, false); } catch (RuntimeException ignored) { /* optional evidence */ }
    return new Extractor(child, scopes, generation, input, view, adjuster, uri, format, headers, false);
  }
  private static final class Extractor implements HlsMediaChunkExtractor {
    private final HlsMediaChunkExtractor child;
    private final HlsProducerScopes scopes;
    private final long generation;
    private final TimestampAdjuster adjuster;
    private final Uri factoryUri; private final Format factoryFormat; private final Map<String, List<String>> factoryHeaders;
    private boolean creationPending;
    private final HashMap<Integer, TeeOutput> outputs = new HashMap<>();
    private long sequence;
    @Nullable private ExtractorInput original;
    @Nullable private View view;
    Extractor(HlsMediaChunkExtractor child, HlsProducerScopes scopes, long generation, @Nullable ExtractorInput original, @Nullable View view,
        TimestampAdjuster adjuster, Uri factoryUri, Format factoryFormat, Map<String, List<String>> factoryHeaders, boolean creationPending) {
      this.child=child; this.scopes=scopes; this.generation=generation; this.original=original; this.view=view; this.adjuster=adjuster;
      this.factoryUri=factoryUri; this.factoryFormat=factoryFormat; this.factoryHeaders=factoryHeaders; this.creationPending=creationPending;
    }
    @Override public void init(ExtractorOutput output) {
      for (TeeOutput tee : outputs.values()) tee.reset();
      child.init(new ExtractorOutput() {
        @Override public TrackOutput track(int id, int type) {
          TrackOutput target=output.track(id, type);
          if (type != C.TRACK_TYPE_AUDIO) return target;
          TeeOutput tee=outputs.get(id);
          if (tee == null) { tee=new TeeOutput(scopes, adjuster, id, target); outputs.put(id, tee); }
          else tee.target=target;
          return tee;
        }
        @Override public void endTracks() { output.endTracks(); }
        @Override public void seekMap(SeekMap map) { output.seekMap(map); }
      });
    }
    @Override public boolean read(ExtractorInput input) throws IOException {
      if (original != input || view == null) { original=input; view=new View(input, scopes); }
      if (creationPending) {
        try { scopes.creation(generation, factoryUri, factoryFormat, adjuster, input, factoryHeaders, true); }
        catch (RuntimeException ignored) { /* optional evidence */ }
        creationPending=false;
      }
      HlsProducerScopes.Call call = scopes.enter(input, generation, ++sequence);
      try { return child.read(view); } finally { scopes.leave(call); }
    }
    @Override public boolean isPackedAudioExtractor() { return child.isPackedAudioExtractor(); }
    @Override public boolean isReusable() { return child.isReusable(); }
    @Override public HlsMediaChunkExtractor recreate() {
      HlsMediaChunkExtractor next=child.recreate();
      try { scopes.markGenerationRetired(generation); } catch (RuntimeException ignored) { /* optional evidence */ }
      return new Extractor(next, scopes, scopes.generation(), null, null, adjuster, factoryUri, factoryFormat, factoryHeaders, true);
    }
    @Override public void onTruncatedSegmentParsed() {
      try { scopes.invalidateGeneration(generation); } catch (RuntimeException ignored) { /* optional evidence */ }
      child.onTruncatedSegmentParsed();
    }
  }
  private static final class TeeOutput implements TrackOutput {
    private final HlsProducerScopes scopes; private final TimestampAdjuster adjuster; private final int trackId;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private boolean enabled, unavailable; @Nullable private Format format; TrackOutput target;
    TeeOutput(HlsProducerScopes scopes, TimestampAdjuster adjuster, int trackId, TrackOutput target) {
      this.scopes=scopes; this.adjuster=adjuster; this.trackId=trackId; this.target=target;
    }
    void reset() { if (pending.size() != 0) unavailable=true; pending.reset(); }
    @Override public void durationUs(long value) { target.durationUs(value); }
    @Override public void format(Format value) {
      boolean next = "audio/eac3".equals(value.sampleMimeType) || "audio/eac3-joc".equals(value.sampleMimeType);
      if (enabled != next && pending.size() != 0) { unavailable=true; pending.reset(); }
      enabled=next; format=value; target.format(value);
    }
    private void copy(byte[] value, int offset, int count, int part) {
      if (!enabled || unavailable) return;
      if (part != SAMPLE_DATA_PART_MAIN || offset < 0 || count < 0 || count > value.length-offset || count > 221184-pending.size()) {
        unavailable=true; pending.reset(); return;
      }
      pending.write(value, offset, count);
    }
    @Override public int sampleData(DataReader input, int length, boolean allowEnd, int part) throws IOException {
      if (!enabled || unavailable) return target.sampleData(input, length, allowEnd, part);
      DataReader tee=(buffer, offset, requested) -> {
        int count=input.read(buffer, offset, requested);
        if (count > 0) try { copy(buffer, offset, count, part); } catch (RuntimeException error) { unavailable=true; }
        return count;
      };
      return target.sampleData(tee, length, allowEnd, part);
    }
    @Override public void sampleData(ParsableByteArray input, int length, int part) {
      if (enabled && !unavailable) try { copy(input.getData(), input.getPosition(), length, part); } catch (RuntimeException error) { unavailable=true; }
      target.sampleData(input, length, part);
    }
    @Override public void sampleMetadata(long timeUs, int flags, int size, int offset, @Nullable CryptoData crypto) {
      if (enabled && !unavailable && format != null) try {
        byte[] all=pending.toByteArray(); int end=all.length-offset, start=end-size;
        if (offset < 0 || size <= 0 || start != 0 || end < start) { unavailable=true; pending.reset(); }
        else {
          byte[] sample=Arrays.copyOfRange(all, start, end), trailing=Arrays.copyOfRange(all, end, all.length);
          pending.reset(); pending.write(trailing, 0, trailing.length);
          scopes.sample(trackId, flags, timeUs, adjuster.getTimestampOffsetUs(), crypto != null || (flags & C.BUFFER_FLAG_ENCRYPTED) != 0,
              adjuster.isInitialized(), format, sample);
        }
      } catch (RuntimeException error) { unavailable=true; pending.reset(); }
      target.sampleMetadata(timeUs, flags, size, offset, crypto);
    }
  }
  private static final class View implements ExtractorInput {
    private final ExtractorInput source; private final HlsProducerScopes scopes;
    View(ExtractorInput source, HlsProducerScopes scopes) { this.source=source; this.scopes=scopes; }
    private void capture(long position, byte[] target, int offset, int count) {
      try { scopes.inputRead(source, position, target, offset, count); } catch (RuntimeException ignored) { /* optional evidence */ }
    }
    @Override public int read(byte[] target, int offset, int length) throws IOException {
      long position=source.getPosition(); int count=source.read(target, offset, length);
      if (count > 0) capture(position, target, offset, count); return count;
    }
    @Override public boolean readFully(byte[] target, int offset, int length, boolean allowEnd) throws IOException {
      long position=source.getPosition(); boolean result=source.readFully(target, offset, length, allowEnd);
      if (result) capture(position, target, offset, length); return result;
    }
    @Override public void readFully(byte[] target, int offset, int length) throws IOException {
      long position=source.getPosition(); source.readFully(target, offset, length); capture(position, target, offset, length);
    }
    @Override public int peek(byte[] target, int offset, int length) throws IOException {
      long position=source.getPeekPosition(); int count=source.peek(target, offset, length);
      if (count > 0) capture(position, target, offset, count); return count;
    }
    @Override public boolean peekFully(byte[] target, int offset, int length, boolean allowEnd) throws IOException {
      long position=source.getPeekPosition(); boolean result=source.peekFully(target, offset, length, allowEnd);
      if (result) capture(position, target, offset, length); return result;
    }
    @Override public void peekFully(byte[] target, int offset, int length) throws IOException {
      long position=source.getPeekPosition(); source.peekFully(target, offset, length); capture(position, target, offset, length);
    }
    @Override public int skip(int length) throws IOException { return source.skip(length); }
    @Override public boolean skipFully(int length, boolean allowEnd) throws IOException { return source.skipFully(length, allowEnd); }
    @Override public void skipFully(int length) throws IOException { source.skipFully(length); }
    @Override public boolean advancePeekPosition(int length, boolean allowEnd) throws IOException { return source.advancePeekPosition(length, allowEnd); }
    @Override public void advancePeekPosition(int length) throws IOException { source.advancePeekPosition(length); }
    @Override public void resetPeekPosition() { source.resetPeekPosition(); }
    @Override public long getPeekPosition() { return source.getPeekPosition(); }
    @Override public long getPosition() { return source.getPosition(); }
    @Override public long getLength() { return source.getLength(); }
    @Override public <E extends Throwable> void setRetryPosition(long position, E error) throws E { source.setRetryPosition(position, error); }
  }
}
