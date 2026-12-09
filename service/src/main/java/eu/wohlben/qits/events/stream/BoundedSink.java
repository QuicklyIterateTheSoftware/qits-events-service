package eu.wohlben.qits.events.stream;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * The backlog bookkeeping both transports share (qits-3599, qits-3652): how many UTF-8 bytes and
 * how many frames a reader owes, the per-reader bound, and the one-way switch that ends it.
 *
 * <p>A frame is counted when the fan-out hands it over and uncounted when the transport says it
 * has left this process's queues ({@link #released}). The count also feeds the transport's total in
 * {@link EventStreamSubscriptions}, which is what the global budget and the gauges read. A frame
 * that would take this reader past {@link #maxPending} while another frame is still owed is not
 * written: the reader is shed instead. A single frame larger than the bound still goes out to an
 * idle reader, because that is a write in progress, not a backlog.
 *
 * <p>A shed reader keeps counting what it still owes until the transport lets go of it, so the
 * gauge reports memory that is really held, including a closing connection's.
 */
abstract class BoundedSink implements EventStreamSink {

  private static final Logger LOG = Logger.getLogger(BoundedSink.class);

  private final long maxPending;

  /** This transport's total across every reader, owned by {@link EventStreamSubscriptions}. */
  private final AtomicLong transportPending;

  private final AtomicLong pending = new AtomicLong();

  private final AtomicInteger frames = new AtomicInteger();

  private final AtomicBoolean shed = new AtomicBoolean();

  /** When a frame last left, or when this reader was last handed work while owing nothing. */
  private volatile long lastProgress = System.nanoTime();

  BoundedSink(long maxPending, AtomicLong transportPending) {
    this.maxPending = maxPending;
    this.transportPending = transportPending;
  }

  @Override
  public final boolean isOpen() {
    return !shed.get() && transportOpen();
  }

  @Override
  public final long pendingBytes() {
    return pending.get();
  }

  @Override
  public final long backlogBytes() {
    return frames.get() > 1 ? pending.get() : 0;
  }

  @Override
  public final long lastProgressNanos() {
    return lastProgress;
  }

  @Override
  public final void send(String eventId, String frame, long bytes) {
    if (shed.get()) {
      return;
    }
    long owed = pending.addAndGet(bytes);
    int queued = frames.incrementAndGet();
    if (queued == 1) {
      lastProgress = System.nanoTime();
    }
    transportPending.addAndGet(bytes);
    if (owed > maxPending && queued > 1) {
      released(bytes);
      shed("owes " + owed + " bytes of frames, past its " + maxPending + " bound");
      return;
    }
    write(eventId, frame, bytes);
  }

  @Override
  public final void shed(String why) {
    if (!shed.compareAndSet(false, true)) {
      return;
    }
    LOG.warnf(
        "Stream %s connection %s %s: ending it so it reconnects and catches up",
        transport(), id(), why);
    try {
      abort();
    } catch (RuntimeException failed) {
      LOG.debugf("Could not end stream connection %s: %s", id(), failed.getMessage());
    }
  }

  /** One frame of {@code bytes} has left this process, written, failed or dropped. */
  final void released(long bytes) {
    lastProgress = System.nanoTime();
    pending.addAndGet(-bytes);
    frames.decrementAndGet();
    transportPending.addAndGet(-bytes);
  }

  /** Everything still owed is gone at once, because the transport dropped its queue. */
  final void releasedAll() {
    long left = pending.getAndSet(0);
    frames.set(0);
    transportPending.addAndGet(-left);
  }

  /** Whether the connection itself is still up, before this class's own switch. */
  abstract boolean transportOpen();

  /** Hand the frame to the transport, which calls {@link #released} once it has left. */
  abstract void write(String eventId, String frame, long bytes);

  /** End the connection the way this transport ends one. Called once. */
  abstract void abort();
}
