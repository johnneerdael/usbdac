package dev.usbdac.player;

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.common.Format;
import androidx.media3.common.util.TimestampAdjuster;
import android.net.Uri;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Synchronous invocation evidence only; records cannot authorize a selected load alone. */
@UnstableApi
final class HlsProducerScopes {
  static final int MAX_BYTES = 8 * 1024 * 1024;
  static final class Call {
    final long token, generation, sequence, sourceEpoch;
    final ExtractorInput original;
    volatile long readPositionAfter = -1;
    Call(long token, long generation, long sequence, long sourceEpoch, ExtractorInput original) {
      this.token = token; this.generation = generation; this.sequence = sequence; this.sourceEpoch = sourceEpoch; this.original = original;
    }
  }
  static final class Span {
    final Call call; final long owner, session, position; final byte[] bytes; final boolean input;
    Span(Call call, long owner, long session, long position, byte[] bytes, boolean input) {
      this.call = call; this.owner = owner; this.session = session; this.position = position; this.bytes = bytes; this.input = input;
    }
  }
  static final class Creation {
    final long sourceEpoch, generation; final Uri uri; final Format format; final TimestampAdjuster adjuster;
    @Nullable ExtractorInput input; final Map<String, List<String>> responseHeaders; final int headerBytes; final boolean recreated;
    Creation(long sourceEpoch, long generation, Uri uri, Format format, TimestampAdjuster adjuster,
        ExtractorInput input, Map<String, List<String>> responseHeaders, int headerBytes, boolean recreated) {
      this.sourceEpoch=sourceEpoch; this.generation=generation; this.uri=uri; this.format=format;
      this.adjuster=adjuster; this.input=input; this.responseHeaders=responseHeaders; this.headerBytes=headerBytes; this.recreated=recreated;
    }
  }
  static final class InputEdge {
    final ExtractorInput input; final long sourceEpoch, generation, taskId, owner, session, through;
    final List<long[]> attempts;
    InputEdge(ExtractorInput input, long sourceEpoch, long generation, long taskId, long owner, long session, long through, List<long[]> attempts) {
      this.input=input; this.sourceEpoch=sourceEpoch; this.generation=generation; this.taskId=taskId;
      this.owner=owner; this.session=session; this.through=through; this.attempts=attempts;
    }
  }
  private final java.util.IdentityHashMap<ExtractorInput, InputEdge> edges = new java.util.IdentityHashMap<>();
  synchronized @Nullable InputEdge edge(Call call) {
    InputEdge value=edges.get(call.original);
    return value != null && value.sourceEpoch == call.sourceEpoch && value.generation == call.generation ? value : null;
  }
  synchronized boolean hasEdge(long epoch, long generation, long owner, long session) {
    return edges.values().stream().anyMatch(edge -> edge.sourceEpoch == epoch && edge.generation == generation &&
        edge.attempts.stream().anyMatch(attempt -> attempt[0] == owner && attempt[1] == session));
  }
  synchronized boolean sealInput(Call call, long task, long owner, long session, long through) {
    if (through < 0 || call.readPositionAfter < through ||
        samples.stream().anyMatch(sample -> sample.call.original == call.original)) return false;
    InputEdge old=edges.get(call.original);
    if (old == null && edges.size() >= 1024) return false;
    if (old != null && (old.sourceEpoch != call.sourceEpoch || old.generation != call.generation ||
        old.taskId != task || through < old.through)) return false;
    ArrayList<long[]> attempts=new ArrayList<>();
    if (old != null) attempts.addAll(old.attempts);
    if (attempts.stream().noneMatch(attempt -> attempt[0] == owner && attempt[1] == session)) attempts.add(new long[] { owner, session });
    if (attempts.size() > 128) return false;
    edges.put(call.original, new InputEdge(call.original, call.sourceEpoch, call.generation, task, owner, session, through, attempts));
    java.util.ArrayList<Span> suffixes=new java.util.ArrayList<>();
    java.util.Iterator<Span> it=spans.iterator();
    while (it.hasNext()) {
      Span span=it.next();
      if (span.call.original != call.original) continue;
      long end;
      try { end=Math.addExact(span.position, span.bytes.length); } catch (ArithmeticException error) { continue; }
      if (end <= through) { bytes -= span.bytes.length; it.remove(); }
      else if (span.position < through) {
        int cut=(int)(through-span.position);
        byte[] suffix=java.util.Arrays.copyOfRange(span.bytes, cut, span.bytes.length);
        suffixes.add(new Span(span.call, span.owner, span.session, through, suffix, span.input));
        bytes -= cut; it.remove();
      }
    }
    spans.addAll(suffixes);
    return true;
  }
  private final ArrayList<Creation> creations = new ArrayList<>();
  private final java.util.HashSet<Long> invalidGenerations = new java.util.HashSet<>();
  synchronized void invalidateGeneration(long generation) { invalidGenerations.add(generation); }
  synchronized boolean generationValid(long generation) { return !invalidGenerations.contains(generation); }
  private final java.util.HashSet<Long> retiredGenerations = new java.util.HashSet<>();
  private int creationMetadataBytes;
  synchronized void markGenerationRetired(long generation) { retiredGenerations.add(generation); }
  synchronized void detachCreationInput(long generation) {
    for (Creation creation : creations) if (creation.generation == generation) creation.input = null;
  }
  synchronized void pruneGenerationIfIdle(long generation) {
    if (!retiredGenerations.contains(generation) || samples.stream().anyMatch(sample -> sample.call.generation == generation) ||
        spans.stream().anyMatch(span -> span.call.generation == generation) ||
        edges.values().stream().anyMatch(edge -> edge.generation == generation)) return;
    java.util.Iterator<Creation> it=creations.iterator();
    while (it.hasNext()) { Creation c=it.next(); if (c.generation == generation) { creationMetadataBytes -= c.headerBytes; it.remove(); } }
    trackOrdinals.keySet().removeIf(key -> key.contains(":" + generation + ":"));
    invalidGenerations.remove(generation); retiredGenerations.remove(generation);
  }
  private final LongSupplier epoch;
  HlsProducerScopes(LongSupplier epoch) { this.epoch=epoch; }
  synchronized void creation(long generation, Uri uri, Format format, TimestampAdjuster adjuster,
      ExtractorInput input, Map<String, List<String>> headers, boolean recreated) {
    if (unavailable) return;
    if (creations.size() >= 512) { unavailable=true; spans.clear(); samples.clear(); creations.clear(); bytes=0; return; }
    java.util.HashMap<String, List<String>> copy=new java.util.HashMap<>();
    long headerBytes=0;
    for (Map.Entry<String, List<String>> e : headers.entrySet()) {
      if (e.getKey() != null) headerBytes += e.getKey().length();
      if (e.getValue() == null) { unavailable=true; return; }
      for (String value : e.getValue()) { if (value == null) { unavailable=true; return; } headerBytes += value.length(); }
      if (headerBytes > 65536) { unavailable=true; return; }
      copy.put(e.getKey(), new ArrayList<>(e.getValue()));
    }
    if (headerBytes > 2L * 1024 * 1024 - creationMetadataBytes) { unavailable=true; return; }
    creations.add(new Creation(epoch.getAsLong(), generation, uri, format, adjuster, input, copy, (int)headerBytes, recreated));
    creationMetadataBytes += (int)headerBytes;
  }
  synchronized List<Creation> creationSnapshot() { return unavailable ? java.util.Collections.emptyList() : new ArrayList<>(creations); }
  static final class Sample {
    final long ordinal, trackOrdinal; final Call call; final int trackId, flags; final long timeUs, adjusterOffsetUs;
    final boolean encrypted, adjusterInitialized; final Format format; final byte[] bytes;
    Sample(long ordinal, long trackOrdinal, Call call, int trackId, int flags, long timeUs, long adjusterOffsetUs, boolean encrypted,
        boolean adjusterInitialized, Format format, byte[] bytes) {
      this.ordinal=ordinal; this.trackOrdinal=trackOrdinal; this.call=call; this.trackId=trackId; this.flags=flags; this.timeUs=timeUs; this.adjusterOffsetUs=adjusterOffsetUs;
      this.encrypted=encrypted; this.adjusterInitialized=adjusterInitialized; this.format=format; this.bytes=bytes;
    }
  }
  private final ArrayList<Sample> samples = new ArrayList<>();
  private final java.util.HashMap<String, Long> trackOrdinals = new java.util.HashMap<>();
  private final AtomicLong ids = new AtomicLong();
  private final ThreadLocal<ArrayDeque<Call>> stack = ThreadLocal.withInitial(ArrayDeque::new);
  private final ArrayList<Span> spans = new ArrayList<>();
  private int bytes;
  private boolean unavailable;
  long generation() { return ids.incrementAndGet(); }
  Call enter(ExtractorInput input, long generation, long sequence) {
    Call call = new Call(ids.incrementAndGet(), generation, sequence, epoch.getAsLong(), input);
    stack.get().push(call); return call;
  }
  void leave(Call call) {
    try { call.readPositionAfter = call.original.getPosition(); } catch (RuntimeException ignored) { call.readPositionAfter = -1; }
    ArrayDeque<Call> calls = stack.get();
    if (calls.isEmpty() || calls.pop() != call) { synchronized (this) { unavailable = true; spans.clear(); samples.clear(); creations.clear(); bytes = 0; } calls.clear(); }
    if (calls.isEmpty()) stack.remove();
  }
  @Nullable private Call current() {
    ArrayDeque<Call> calls = stack.get(); Call result = calls.peek();
    if (result == null) stack.remove();
    return result;
  }
  void inputRead(ExtractorInput input, long position, byte[] value, int offset, int length) {
    Call call = current();
    if (call == null || call.original != input) return;
    record(call, 0, 0, position, value, offset, length, true);
  }
  void producerRead(long owner, long session, long position, byte[] value, int offset, int length) {
    Call call = current();
    if (call != null) record(call, owner, session, position, value, offset, length, false);
  }
  private synchronized void record(Call call, long owner, long session, long position, byte[] value,
      int offset, int length, boolean input) {
    if (unavailable || length <= 0) return;
    if (position < 0 || offset < 0 || length > value.length - offset || length > MAX_BYTES - bytes || spans.size() >= 32768) {
      unavailable = true; spans.clear(); samples.clear(); creations.clear(); bytes = 0; return;
    }
    byte[] copy = new byte[length]; System.arraycopy(value, offset, copy, 0, length);
    spans.add(new Span(call, owner, session, position, copy, input)); bytes += length;
  }
  synchronized void sample(int trackId, int flags, long timeUs, long adjusterOffsetUs, boolean encrypted,
      boolean initialized, Format format, byte[] value) {
    Call call = current();
    if (unavailable || call == null) return;
    if (value.length > MAX_BYTES - bytes || samples.size() >= 8192) {
      unavailable = true; spans.clear(); samples.clear(); creations.clear(); bytes = 0; return;
    }
    String key = call.sourceEpoch + ":" + call.generation + ":" + trackId;
    long ordinal = trackOrdinals.getOrDefault(key, 0L);
    if (ordinal == Long.MAX_VALUE || (!trackOrdinals.containsKey(key) && trackOrdinals.size() >= 8192)) {
      unavailable=true; return;
    }
    trackOrdinals.put(key, ordinal + 1);
    samples.add(new Sample(ids.incrementAndGet(), ordinal, call, trackId, flags, timeUs, adjusterOffsetUs, encrypted, initialized, format, value.clone()));
    bytes += value.length;
  }
  synchronized void consumeSample(Sample sample) {
    if (samples.remove(sample)) bytes -= sample.bytes.length;
  }
  synchronized List<ExtractorInput> inputsForAttempts(long epoch, long generation, long[][] attempts) {
    java.util.Set<ExtractorInput> result=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    for (Span span : spans) if (!span.input && span.call.sourceEpoch == epoch && span.call.generation == generation)
      for (long[] attempt : attempts) if (attempt.length == 2 && span.owner == attempt[0] && span.session == attempt[1]) result.add(span.call.original);
    for (InputEdge edge : edges.values()) if (edge.sourceEpoch == epoch && edge.generation == generation)
      for (long[] owned : edge.attempts) for (long[] attempt : attempts)
        if (attempt.length == 2 && owned[0] == attempt[0] && owned[1] == attempt[1]) result.add(edge.input);
    return new ArrayList<>(result);
  }
  synchronized boolean hasPendingSamples(ExtractorInput input) {
    return samples.stream().anyMatch(sample -> sample.call.original == input);
  }
  synchronized void discardInputIfIdle(ExtractorInput input) {
    if (samples.stream().anyMatch(sample -> sample.call.original == input)) return;
    edges.remove(input);
    java.util.Iterator<Span> it=spans.iterator();
    while (it.hasNext()) { Span span=it.next(); if (span.call.original == input) { bytes -= span.bytes.length; it.remove(); } }
  }
  synchronized List<Sample> sampleSnapshot() { return unavailable ? java.util.Collections.emptyList() : new ArrayList<>(samples); }
  synchronized List<Span> snapshot() { return unavailable ? java.util.Collections.emptyList() : new ArrayList<>(spans); }
  synchronized void clear() { spans.clear(); samples.clear(); creations.clear(); edges.clear(); invalidGenerations.clear(); retiredGenerations.clear(); trackOrdinals.clear();
    creationMetadataBytes = 0; bytes = 0; unavailable = false; }
}
