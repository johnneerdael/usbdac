package dev.usbdac.player;

import android.net.Uri;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.Representation;
import androidx.media3.exoplayer.source.chunk.Chunk;
import androidx.media3.exoplayer.source.chunk.InitializationChunk;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Bounded passive receipts for actual selected DASH loads; absence never affects stock playback. */
@UnstableApi
final class AdaptiveEac3ObservationStore {
  static final int MAX_INIT = 2 * 1024 * 1024;
  interface Listener { void onInitialization(Initialization evidence); @Nullable FragmentPlan planFragment(FragmentHeader evidence); }
  static final class Initialization {
    final long epoch; final Object chunkOwner; final Representation representation; final Object periodIdentity;
    final DataSpec request; final Uri effectiveUri; final byte[] bytes; final Object extractor;
    Initialization(long epoch, Object owner, Representation representation, Object periodIdentity, DataSpec request,
        Uri effectiveUri, byte[] bytes, Object extractor) {
      this.epoch = epoch; this.chunkOwner = owner; this.representation = representation; this.periodIdentity = periodIdentity;
      this.request = request; this.effectiveUri = effectiveUri; this.bytes = bytes.clone(); this.extractor = extractor;
    }
  }
  static final class Sample {
    final long epoch; final Object chunkOwner; final Object chunk; final Object extractor; final int trackId;
    final long timeUs; final int flags; final int size; final byte[] hash;
    Sample(long epoch, Object owner, Object chunk, Object extractor, int trackId, long timeUs, int flags, byte[] bytes) {
      this.epoch = epoch; this.chunkOwner = owner; this.chunk = chunk; this.extractor = extractor; this.trackId = trackId;
      this.timeUs = timeUs; this.flags = flags; this.size = bytes.length; this.hash = sha256(bytes);
    }
  }
  static final class ExpectedSample {
    final int ordinal; final long offset; final int size; final long pts; final long duration; final int timeScale; final long flags;
    ExpectedSample(int ordinal, long offset, int size, long pts, long duration, int timeScale, long flags) {
      this.ordinal = ordinal; this.offset = offset; this.size = size; this.pts = pts; this.duration = duration; this.timeScale = timeScale; this.flags = flags;
    }
  }
  static final class VerifiedSample {
    final long epoch; final Object chunkOwner; final Object chunk; final Object extractor; final Object representation; final Object periodIdentity;
    final Object configuration; final long trackId; final ExpectedSample expected; final byte[] hash;
    VerifiedSample(long epoch, Object chunkOwner, Object chunk, Object extractor, Object representation, Object periodIdentity,
        Object configuration, long trackId, ExpectedSample expected, byte[] hash) {
      this.epoch = epoch; this.chunkOwner = chunkOwner; this.chunk = chunk; this.extractor = extractor; this.representation = representation; this.periodIdentity = periodIdentity;
      this.configuration = configuration; this.trackId = trackId; this.expected = expected; this.hash = hash;
    }
  }
  static final class CorrelatedSample { final VerifiedSample source; final long extractorTimeUs; final int extractorFlags;
    CorrelatedSample(VerifiedSample source, long timeUs, int flags) { this.source = source; this.extractorTimeUs = timeUs; this.extractorFlags = flags; } }
  static final class FragmentPlan {
    final long trackId; final Object configuration; final List<ExpectedSample> samples;
    FragmentPlan(long trackId, Object configuration, List<ExpectedSample> samples) { this.trackId = trackId; this.configuration = configuration; this.samples = samples; }
  }
  static final class FragmentHeader {
    final long epoch; final Object chunkOwner; final Representation representation; final Object periodIdentity;
    final Object extractor; final long absoluteOffset; final byte[] bytes;
    FragmentHeader(long epoch, Object owner, Representation representation, Object periodIdentity, Object extractor, long offset, byte[] bytes) {
      this.epoch = epoch; this.chunkOwner = owner; this.representation = representation; this.periodIdentity = periodIdentity;
      this.extractor = extractor; this.absoluteOffset = offset; this.bytes = bytes.clone();
    }
  }
  private final LongSupplier epoch;
  @Nullable private Listener listener;
  private final ArrayList<Sample> samples = new ArrayList<>();
  private final ArrayList<VerifiedSample> verified = new ArrayList<>();
  private final ArrayList<CorrelatedSample> correlated = new ArrayList<>();
  private int sampleBytes;
  private long sampleEpoch = Long.MIN_VALUE;
  private int initializationBytes;
  private boolean parsingInitialization;
  private static final java.util.concurrent.ThreadPoolExecutor PARSER = new java.util.concurrent.ThreadPoolExecutor(2, 2, 0,
      java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.ArrayBlockingQueue<>(32),
      runnable -> { Thread thread = new Thread(runnable, "usbdac-eac3-init-proof"); thread.setDaemon(true); return thread; });
  synchronized boolean reserveInitialization() { if (initializationBytes != 0) return false; initializationBytes = MAX_INIT; return true; }
  synchronized void releaseInitialization() { if (initializationBytes == MAX_INIT) initializationBytes = 0; }
  AdaptiveEac3ObservationStore(LongSupplier epoch) { this.epoch = epoch; }
  synchronized void setListener(Listener listener) { this.listener = listener; }
  synchronized void publish(Initialization init) {
    if (listener == null || init.epoch != epoch.getAsLong() || parsingInitialization) return;
    parsingInitialization = true;
    try { PARSER.execute(() -> {
      try { Listener target; synchronized (this) { target = init.epoch == epoch.getAsLong() ? listener : null; }
        if (target != null) target.onInitialization(init);
      } catch (RuntimeException ignored) { /* Optional evidence cannot change stock playback. */ }
      finally { synchronized (this) { parsingInitialization = false; notifyAll(); } }
    }); } catch (java.util.concurrent.RejectedExecutionException ignored) { parsingInitialization = false; }
  }
  synchronized boolean observedSample(Sample sample) {
    if (sample.epoch != epoch.getAsLong()) return false;
    if (sampleEpoch != sample.epoch) { samples.clear(); verified.clear(); correlated.clear(); sampleBytes = 0; sampleEpoch = sample.epoch; }
    if (correlated.size() >= 16_384 || 32 > MAX_INIT - sampleBytes) return false;
    VerifiedSample match = null;
    for (VerifiedSample item : verified) if (item.chunk == sample.chunk && item.extractor == sample.extractor && item.trackId == sample.trackId) { match = item; break; }
    if (match == null || match.epoch != sample.epoch || match.expected.size != sample.size || !Arrays.equals(match.hash, sample.hash)) return false;
    long expectedUs;
    try { expectedUs = java.math.BigInteger.valueOf(match.expected.pts).multiply(java.math.BigInteger.valueOf(1_000_000)).divide(java.math.BigInteger.valueOf(match.expected.timeScale)).longValueExact(); }
    catch (ArithmeticException error) { return false; }
    boolean nonSync = (match.expected.flags & 0x10000L) != 0;
    if (expectedUs != sample.timeUs || nonSync == ((sample.flags & C.BUFFER_FLAG_KEY_FRAME) != 0)) return false;
    verified.remove(match); correlated.add(new CorrelatedSample(match, sample.timeUs, sample.flags)); sampleBytes += 32;
    return true;
  }
  /** Consume only the next observation for this exact selected source. The caller must
   * retain the returned immutable receipt while replay holds the corresponding AU. */
  @Nullable synchronized CorrelatedSample consumeSelectedSample(long sourceEpoch, Object chunkOwner,
      Object representation, Object periodIdentity, long sampleTimeUs, int flags, byte[] payload, boolean consume) {
    if (sourceEpoch != epoch.getAsLong() || sourceEpoch != sampleEpoch || payload == null) return null;
    for (int i = 0; i < correlated.size(); i++) {
      CorrelatedSample item = correlated.get(i);
      VerifiedSample source = item.source;
      if (source.chunkOwner != chunkOwner || source.representation != representation ||
          source.periodIdentity != periodIdentity) continue;
      // Never search past a mismatch: doing so could silently skip a selected AU.
      long mappedTimeUs;
      try { mappedTimeUs = Math.subtractExact(item.extractorTimeUs,
          ((Representation) representation).presentationTimeOffsetUs); }
      catch (ArithmeticException | ClassCastException failure) { return null; }
      if (mappedTimeUs != sampleTimeUs || ((item.extractorFlags ^ flags) & C.BUFFER_FLAG_KEY_FRAME) != 0 ||
          source.expected.size != payload.length || !Arrays.equals(source.hash, sha256(payload))) return null;
      if (consume) { correlated.remove(i); sampleBytes -= 32; }
      return item;
    }
    return null;
  }
  synchronized void verifiedSample(VerifiedSample sample) {
    if (sample.epoch != epoch.getAsLong()) return;
    if (sampleEpoch != sample.epoch) { samples.clear(); verified.clear(); correlated.clear(); sampleBytes = 0; sampleEpoch = sample.epoch; }
    if (verified.size() < 8192) verified.add(sample);
  }
  private static byte[] sha256(byte[] bytes) {
    try { return java.security.MessageDigest.getInstance("SHA-256").digest(bytes); }
    catch (java.security.NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
  }
  @Nullable FragmentPlan planFragment(FragmentHeader fragment) {
    Listener target;
    synchronized (this) {
      // The parser runs off the playback thread. A media-loader arriving immediately
      // after its init may briefly await that exact outstanding job, without a fetch.
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250);
      while (parsingInitialization && fragment.epoch == epoch.getAsLong()) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) break;
        try { java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, remaining); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return null; }
      }
      target = fragment.epoch == epoch.getAsLong() && !parsingInitialization ? listener : null;
    }
    if (target == null) return null;
    try { return target.planFragment(fragment); } catch (RuntimeException ignored) { return null; }
  }
  ChunkSourceOwner newChunkSource(DashManifest manifest, int period, int[] adaptations, ExoTrackSelection selection) {
    return new ChunkSourceOwner(this, manifest, period, adaptations.clone(), selection);
  }

  static final class ChunkSourceOwner {
    private final AdaptiveEac3ObservationStore store;
    private DashManifest manifest; private int period; private final int[] adaptations; private ExoTrackSelection selection;
    private final IdentityHashMap<Chunk, Load> loads = new IdentityHashMap<>();
    @Nullable private Load current; @Nullable private Load activeLoad; @Nullable private Object activeSource; @Nullable private Object activeExtractor;
    private int allocatedInitializationBytes;
    private boolean unavailable;
    ChunkSourceOwner(AdaptiveEac3ObservationStore store, DashManifest manifest, int period, int[] adaptations, ExoTrackSelection selection) {
      this.store = store; this.manifest = manifest; this.period = period; this.adaptations = adaptations; this.selection = selection;
    }
    synchronized void updateManifest(DashManifest value, int index) { manifest = value; period = index; }
    synchronized void updateSelection(ExoTrackSelection value) { selection = value; }
    synchronized void selectedChunk(Chunk chunk) {
      if (unavailable || loads.size() >= 8 || chunk.trackFormat == null || period < 0 || period >= manifest.getPeriodCount()) return;
      Load existing = loads.get(chunk); if (existing != null) { current = existing; return; }
      boolean selected = false;
      for (int i = 0; i < selection.length(); i++) if (selection.getFormat(i) == chunk.trackFormat) selected = true;
      if (!selected || !"audio/mp4".equals(chunk.trackFormat.containerMimeType)) return;
      Representation match = null;
      for (int index : adaptations) {
        if (index < 0 || index >= manifest.getPeriod(period).adaptationSets.size()) return;
        for (Representation representation : manifest.getPeriod(period).adaptationSets.get(index).representations) {
          if (representation.format == chunk.trackFormat) { if (match != null) return; match = representation; }
        }
      }
      if (match == null) return;
      Object periodIdentity = manifest.getPeriod(period);
      Load load = new Load(this, chunk, match, periodIdentity, store.epoch.getAsLong(), chunk instanceof InitializationChunk);
      loads.put(chunk, load); current = load;
    }
    synchronized void open(Object source, DataSpec spec, @Nullable Uri effective, Map<String, List<String>> headers, long length) {
      if (unavailable || activeSource != null || effective == null) { unavailable = true; return; }
      Load match = null;
      for (Load candidate : loads.values()) if (candidate.matches(spec)) { if (match != null) { unavailable = true; return; } match = candidate; }
      if (match == null || !validRange(spec, headers, length)) { unavailable = true; return; }
      if (match.effective != null && !match.effective.equals(effective)) { unavailable = true; return; }
      String validator = strongEtag(headers);
      if (match.openCount > 0 && (validator == null || !validator.equals(match.validator))) { unavailable = true; return; }
      match.effective = effective; match.validator = validator; match.openCount++; match.offset = spec.position;
      activeSource = source; activeLoad = match; match.extractorInput = null;
    }
    synchronized void read(Object source, byte[] data, int offset, int count) {
      Load load = activeLoad;
      if (unavailable || load == null || activeSource != source || count <= 0) return;
      if (offset < 0 || count > data.length - offset || load.offset < load.request.position) { unavailable = true; return; }
      if (load.initialization) {
        if (load.data == null) { if (allocatedInitializationBytes != 0 || !store.reserveInitialization()) { unavailable = true; return; } load.allocate(); allocatedInitializationBytes = MAX_INIT; }
        if (!load.copy(load.offset, data, offset, count)) { unavailable = true; return; }
      } else if (!load.observeMedia(data, offset, count, this, store)) { load.mediaUnavailable = true; }
      try { load.offset = Math.addExact(load.offset, count); } catch (ArithmeticException error) { unavailable = true; }
    }
    synchronized boolean enterExtractor(Object extractor, ExtractorInputMarker marker) {
      if (unavailable || activeLoad == null || activeSource == null || activeExtractor != null) return false;
      if (activeLoad.extractorInput != null && activeLoad.extractorInput != marker.input) { unavailable = true; return false; }
      activeLoad.extractorInput = marker.input;
      activeExtractor = extractor; activeLoad.extractor = extractor; return true;
    }
    synchronized void leaveExtractor(Object extractor) { if (activeExtractor == extractor) activeExtractor = null; else unavailable = true; }
    synchronized void sample(Object extractor, int trackId, long timeUs, int flags, byte[] bytes, boolean protectedSample) {
      if (unavailable || activeLoad == null || activeLoad.initialization || activeLoad.mediaUnavailable || activeExtractor != extractor) return;
      if (protectedSample) { activeLoad.mediaUnavailable = true; unavailable = true; return; }
      if (!store.observedSample(new Sample(activeLoad.epoch, this, activeLoad.chunk, extractor, trackId, timeUs, flags, bytes)))
        { activeLoad.mediaUnavailable = true; unavailable = true; }
    }
    synchronized void completed(Chunk chunk) {
      Load load = loads.remove(chunk);
      if (load != null && load.initialization && !unavailable && load.extractor != null && load.effective != null && load.complete())
        store.publish(new Initialization(load.epoch, this, load.representation, load.periodIdentity, load.request, load.effective, load.bytes(), load.extractor));
      if (load != null && load.data != null) { allocatedInitializationBytes -= MAX_INIT; store.releaseInitialization(); }
      if (load != null) load.releaseMedia(store);
      if (current == load) current = null;
    }
    synchronized void failed(Chunk chunk, boolean abandoned) {
      if (!abandoned) return; // A real retry must re-open the same load/range and revalidate identity.
      Load load = loads.remove(chunk); if (load != null && load.data != null) { allocatedInitializationBytes -= MAX_INIT; store.releaseInitialization(); }
      if (load != null) load.releaseMedia(store);
      if (current == load) current = null;
    }
    synchronized void close(Object source) { if (activeSource == source) { activeSource = null; activeLoad = null; } else unavailable = true; }
    synchronized void release() { unavailable = true; for (Load load : loads.values()) load.releaseMedia(store); loads.clear(); current = null; activeLoad = null; activeSource = null; activeExtractor = null; if (allocatedInitializationBytes != 0) store.releaseInitialization(); allocatedInitializationBytes = 0; }
    synchronized void invalidate() { unavailable = true; }
    synchronized boolean isLive() { return !unavailable; }
    private static @Nullable String strongEtag(Map<String, List<String>> headers) {
      String result = null;
      for (Map.Entry<String, List<String>> entry : headers.entrySet()) if (entry.getKey() != null && entry.getKey().equalsIgnoreCase("ETag"))
        for (String value : entry.getValue()) { if (result != null || value == null || value.regionMatches(true, 0, "W/", 0, 2) || value.length() < 2 || value.length() > 1024 || value.charAt(0) != '"' || value.charAt(value.length() - 1) != '"') return null; result = value; }
      return result;
    }
    private static boolean validRange(DataSpec spec, Map<String, List<String>> headers, long length) {
      if (length <= 0 || spec.position < 0) return false;
      String range = null;
      for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
        if (entry.getKey() == null) continue;
        if (entry.getKey().equalsIgnoreCase("Content-Encoding"))
          for (String value : entry.getValue()) if (!"identity".equalsIgnoreCase(value)) return false;
        if (entry.getKey().equalsIgnoreCase("Content-Range")) for (String value : entry.getValue()) { if (range != null) return false; range = value; }
      }
      if (range == null) return spec.position == 0 && (spec.length == C.LENGTH_UNSET || spec.length == length);
      java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$").matcher(range);
      if (!matcher.matches()) return false;
      try {
        long start = Long.parseLong(matcher.group(1)), end = Long.parseLong(matcher.group(2)), total = Long.parseLong(matcher.group(3));
        return start == spec.position && end >= start && end < total && end - start + 1 == length &&
            (spec.length == C.LENGTH_UNSET ? end == total - 1 : spec.length == length);
      } catch (NumberFormatException error) { return false; }
    }
  }
  /** Marker is bound to the exact ExtractorInput at read entry. */
  static final class ExtractorInputMarker { final Object input; ExtractorInputMarker(Object input) { this.input = input; } }
  private static final class Load {
    final ChunkSourceOwner chunkOwner; final Chunk chunk; final Representation representation; final Object periodIdentity; final long epoch; final boolean initialization; final DataSpec request;
    @Nullable byte[] data; @Nullable BitSet present;
    int used; long offset; int openCount; @Nullable Uri effective; @Nullable String validator; @Nullable Object extractor; @Nullable Object extractorInput;
    boolean mediaUnavailable; long mediaPosition = -1; long boxRemaining; long boxStart; int headerUsed; int headerSize = 8; final byte[] header = new byte[16]; @Nullable java.io.ByteArrayOutputStream moof;
    @Nullable FragmentPlan plan; boolean mdat; int sampleCursor; int sampleCopied; @Nullable java.security.MessageDigest digest;
    Load(ChunkSourceOwner owner, Chunk chunk, Representation representation, Object periodIdentity, long epoch, boolean initialization) {
      this.chunkOwner = owner; this.chunk = chunk; this.representation = representation; this.periodIdentity = periodIdentity; this.epoch = epoch; this.initialization = initialization; this.request = chunk.dataSpec;
    }
    void allocate() { data = new byte[MAX_INIT]; present = new BitSet(MAX_INIT); }
    boolean matches(DataSpec value) {
      if (!request.uri.equals(value.uri) || request.httpMethod != value.httpMethod || !Arrays.equals(request.httpBody, value.httpBody) ||
          !request.httpRequestHeaders.equals(value.httpRequestHeaders) || request.flags != value.flags || request.uriPositionOffset != value.uriPositionOffset || !java.util.Objects.equals(request.key, value.key) || value.position < request.position) return false;
      return request.length == C.LENGTH_UNSET || (value.position - request.position <= request.length &&
          value.length != C.LENGTH_UNSET && value.length <= request.length - (value.position - request.position));
    }
    boolean copy(long absolute, byte[] bytes, int start, int count) {
      long relative = absolute - request.position;
      if (data == null || present == null || relative < 0 || relative > MAX_INIT || count > MAX_INIT - relative) return false;
      int at = (int) relative;
      for (int i = 0; i < count; i++) { if (present.get(at + i) && data[at + i] != bytes[start + i]) return false; data[at + i] = bytes[start + i]; present.set(at + i); }
      used = Math.max(used, at + count); return true;
    }
    boolean complete() { return present != null && used > 0 && present.nextClearBit(0) >= used && (request.length == C.LENGTH_UNSET || used == request.length); }
    byte[] bytes() { return Arrays.copyOf(java.util.Objects.requireNonNull(data), used); }
    boolean observeMedia(byte[] bytes, int from, int count, ChunkSourceOwner owner, AdaptiveEac3ObservationStore store) {
      if (mediaUnavailable || extractor == null) return false;
      if (mediaPosition < 0) mediaPosition = offset;
      if (mediaPosition != offset) return false;
      int at = from, end = from + count;
      while (at < end) {
        if (boxRemaining > 0) {
          int n = (int) Math.min(boxRemaining, end - at);
          if (moof != null) moof.write(bytes, at, n);
          if (mdat && !hashMedia(bytes, at, n, mediaPosition, store)) return false;
          at += n; mediaPosition += n; boxRemaining -= n;
          if (boxRemaining == 0 && mdat && plan != null && sampleCursor != plan.samples.size()) return false;
          if (boxRemaining == 0 && moof != null) {
            if (!installPlan(store.planFragment(new FragmentHeader(epoch, owner, representation, periodIdentity, extractor, boxStart, moof.toByteArray())))) return false;
            moof = null; store.releaseInitialization();
          }
          continue;
        }
        if (headerUsed == 0) boxStart = mediaPosition;
        int n = Math.min(headerSize - headerUsed, end - at);
        System.arraycopy(bytes, at, header, headerUsed, n); headerUsed += n; at += n; mediaPosition += n;
        if (headerUsed != headerSize) continue;
        long size = uint32(header, 0);
        if (size == 1 && headerSize == 8) { headerSize = 16; continue; }
        if (size == 1) { if (uint32(header, 8) != 0) return false; size = uint32(header, 12); }
        if (size < headerSize || size == 0) return false;
        boolean isMoof = header[4] == 'm' && header[5] == 'o' && header[6] == 'o' && header[7] == 'f';
        mdat = header[4] == 'm' && header[5] == 'd' && header[6] == 'a' && header[7] == 't';
        if (mdat && plan != null) {
          long payloadStart = mediaPosition;
          long boxEnd; try { boxEnd = Math.addExact(boxStart, size); } catch (ArithmeticException error) { return false; }
          long previous = payloadStart;
          for (ExpectedSample sample : plan.samples) {
            long sampleEnd; try { sampleEnd = Math.addExact(sample.offset, sample.size); } catch (ArithmeticException error) { return false; }
            if (sample.offset < previous || sample.offset < payloadStart || sampleEnd > boxEnd) return false;
            previous = sampleEnd;
          }
        }
        if (isMoof) {
          if (size > MAX_INIT || !store.reserveInitialization()) return false;
          moof = new java.io.ByteArrayOutputStream((int) size); moof.write(header, 0, headerSize);
        }
        boxRemaining = size - headerSize; headerUsed = 0; headerSize = 8;
        if (boxRemaining == 0 && moof != null) {
          if (!installPlan(store.planFragment(new FragmentHeader(epoch, owner, representation, periodIdentity, extractor, boxStart, moof.toByteArray())))) return false;
          moof = null; store.releaseInitialization();
        }
      }
      return true;
    }
    boolean installPlan(@Nullable FragmentPlan next) {
      if (plan != null && sampleCursor != plan.samples.size()) return false;
      plan = next; sampleCursor = 0; sampleCopied = 0; digest = null; return true;
    }
    boolean hashMedia(byte[] data, int from, int length, long position, AdaptiveEac3ObservationStore store) {
      if (plan == null) return true;
      int at = from, end = from + length; long cursor = position;
      while (at < end && sampleCursor < plan.samples.size()) {
        ExpectedSample sample = plan.samples.get(sampleCursor);
        long expected = sample.offset + sampleCopied;
        if (cursor < expected) { int skip = (int) Math.min((long)(end - at), expected - cursor); at += skip; cursor += skip; continue; }
        if (cursor != expected) return false;
        if (digest == null) try { digest = java.security.MessageDigest.getInstance("SHA-256"); } catch (java.security.NoSuchAlgorithmException error) { return false; }
        int n = Math.min(end - at, sample.size - sampleCopied);
        digest.update(data, at, n); at += n; cursor += n; sampleCopied += n;
        if (sampleCopied == sample.size) {
          store.verifiedSample(new VerifiedSample(epoch, ownerIdentity(), chunk, java.util.Objects.requireNonNull(extractor), representation, periodIdentity, plan.configuration, plan.trackId, sample, digest.digest()));
          digest = null; sampleCopied = 0; sampleCursor++;
        }
      }
      return true;
    }
    private Object ownerIdentity() { return chunkOwner; }
    void releaseMedia(AdaptiveEac3ObservationStore store) { if (moof != null) { moof = null; store.releaseInitialization(); } }
    private static long uint32(byte[] b, int p) {
      return ((long)(b[p] & 255) << 24) | ((long)(b[p + 1] & 255) << 16) | ((long)(b[p + 2] & 255) << 8) | (b[p + 3] & 255L);
    }
  }
}
