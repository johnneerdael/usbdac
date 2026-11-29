package dev.usbdac.player;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.LoadingInfo;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.dash.BaseUrlExclusionList;
import androidx.media3.exoplayer.dash.DashChunkSource;
import androidx.media3.exoplayer.dash.DefaultDashChunkSource;
import androidx.media3.exoplayer.dash.PlayerEmsgHandler.PlayerTrackEmsgHandler;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.Representation;
import androidx.media3.exoplayer.source.chunk.BundledChunkExtractor;
import androidx.media3.exoplayer.source.chunk.Chunk;
import androidx.media3.exoplayer.source.chunk.ChunkExtractor;
import androidx.media3.exoplayer.source.chunk.ChunkHolder;
import androidx.media3.exoplayer.source.chunk.InitializationChunk;
import androidx.media3.exoplayer.source.chunk.MediaChunk;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.CmcdConfiguration;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoaderErrorThrower;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.SubtitleParser;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Delegates DASH selection and extraction unchanged, observing only actual returned chunks. */
@UnstableApi
final class ObservedDashChunkSourceFactory implements DashChunkSource.Factory {
  private final DataSource.Factory upstream;
  private final AdaptiveEac3ObservationStore store;
  private SubtitleParser.Factory subtitles;
  @Nullable private Boolean parseSubtitles;
  @Nullable private Integer codecs;
  ObservedDashChunkSourceFactory(DataSource.Factory upstream, AdaptiveEac3ObservationStore store) {
    this.upstream = upstream; this.store = store;
  }
  @Override public DashChunkSource.Factory setSubtitleParserFactory(SubtitleParser.Factory value) { subtitles = value; return this; }
  @Override public DashChunkSource.Factory experimentalParseSubtitlesDuringExtraction(boolean value) { parseSubtitles = value; return this; }
  @Override public DashChunkSource.Factory experimentalSetCodecsToParseWithinGopSampleDependencies(int value) { codecs = value; return this; }
  @Override public Format getOutputTextFormat(Format sourceFormat) {
    BundledChunkExtractor.Factory factory = new BundledChunkExtractor.Factory();
    if (subtitles != null) factory.setSubtitleParserFactory(subtitles);
    if (parseSubtitles != null) factory.experimentalParseSubtitlesDuringExtraction(parseSubtitles);
    return factory.getOutputTextFormat(sourceFormat);
  }
  @Override public DashChunkSource createDashChunkSource(LoaderErrorThrower errorThrower, DashManifest manifest,
      BaseUrlExclusionList excluded, int periodIndex, int[] adaptationIndices, ExoTrackSelection selection,
      int trackType, long elapsedRealtimeOffsetMs, boolean emsg, List<Format> captions,
      @Nullable PlayerTrackEmsgHandler emsgHandler, @Nullable TransferListener transfer, PlayerId playerId,
      @Nullable CmcdConfiguration cmcd) {
    AdaptiveEac3ObservationStore.ChunkSourceOwner owner = store.newChunkSource(manifest, periodIndex, adaptationIndices, selection);
    ObservedDashChunkExtractorFactory extractors = new ObservedDashChunkExtractorFactory(owner);
    if (subtitles != null) extractors.setSubtitleParserFactory(subtitles);
    if (parseSubtitles != null) extractors.experimentalParseSubtitlesDuringExtraction(parseSubtitles);
    if (codecs != null) extractors.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs);
    DataSource.Factory observed = () -> new ObservedDataSource(upstream.createDataSource(), owner);
    DashChunkSource delegate = new DefaultDashChunkSource.Factory(extractors, observed, 1).createDashChunkSource(
        errorThrower, manifest, excluded, periodIndex, adaptationIndices, selection, trackType,
        elapsedRealtimeOffsetMs, emsg, captions, emsgHandler, transfer, playerId, cmcd);
    return new DashChunkSource() {
      @Override public long getAdjustedSeekPositionUs(long positionUs, SeekParameters params) { return delegate.getAdjustedSeekPositionUs(positionUs, params); }
      @Override public void maybeThrowError() throws IOException { delegate.maybeThrowError(); }
      @Override public int getPreferredQueueSize(long positionUs, List<? extends MediaChunk> queue) { return delegate.getPreferredQueueSize(positionUs, queue); }
      @Override public boolean shouldCancelLoad(long positionUs, Chunk chunk, List<? extends MediaChunk> queue) { return delegate.shouldCancelLoad(positionUs, chunk, queue); }
      @Override public void getNextChunk(LoadingInfo info, long positionUs, List<? extends MediaChunk> queue, ChunkHolder out) {
        delegate.getNextChunk(info, positionUs, queue, out);
        if (out.chunk != null) safe(owner, () -> owner.selectedChunk(out.chunk));
      }
      @Override public void onChunkLoadCompleted(Chunk chunk) { safe(owner, () -> owner.completed(chunk)); delegate.onChunkLoadCompleted(chunk); }
      @Override public boolean onChunkLoadError(Chunk chunk, boolean cancelable, LoadErrorHandlingPolicy.LoadErrorInfo info, LoadErrorHandlingPolicy policy) {
        boolean abandon = delegate.onChunkLoadError(chunk, cancelable, info, policy);
        safe(owner, () -> owner.failed(chunk, abandon)); return abandon;
      }
      @Override public void updateManifest(DashManifest next, int nextPeriod) { safe(owner, () -> owner.updateManifest(next, nextPeriod)); delegate.updateManifest(next, nextPeriod); }
      @Override public void updateTrackSelection(ExoTrackSelection next) { safe(owner, () -> owner.updateSelection(next)); delegate.updateTrackSelection(next); }
      @Override public void release() { try { delegate.release(); } finally { safe(owner, owner::release); } }
    };
  }
  static void safe(AdaptiveEac3ObservationStore.ChunkSourceOwner owner, Runnable observation) {
    try { observation.run(); } catch (RuntimeException error) { owner.invalidate(); }
  }

  /** One wrapper per chunk-source DataSource, preserving all stock reads and listener behavior. */
  private static final class ObservedDataSource implements DataSource {
    private final DataSource child; private final AdaptiveEac3ObservationStore.ChunkSourceOwner owner;
    ObservedDataSource(DataSource child, AdaptiveEac3ObservationStore.ChunkSourceOwner owner) { this.child = child; this.owner = owner; }
    @Override public void addTransferListener(TransferListener listener) { child.addTransferListener(listener); }
    @Override public long open(DataSpec spec) throws IOException {
      long length = child.open(spec); safe(owner, () -> owner.open(this, spec, child.getUri(), child.getResponseHeaders(), length)); return length;
    }
    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
      int count = child.read(bytes, offset, length); if (count > 0) safe(owner, () -> owner.read(this, bytes, offset, count)); return count;
    }
    @Override public @Nullable Uri getUri() { return child.getUri(); }
    @Override public Map<String, List<String>> getResponseHeaders() { return child.getResponseHeaders(); }
    @Override public void close() throws IOException { try { child.close(); } finally { safe(owner, () -> owner.close(this)); } }
  }
}
