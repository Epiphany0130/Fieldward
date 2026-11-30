package com.fieldward.mentor;

import com.fieldward.mentor.MentorTurnMapper.Status;
import com.fieldward.mentor.MentorTurnMapper.StoredTurn;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** One acknowledged frame at a time; no database transaction spans a readiness wait. */
@Component
class MentorAsyncStream {
    private long timeoutMs = MentorTurns.STREAM_TIMEOUT_MS;
    private final MentorTurns turns;
    private final MentorModel model;
    private final MentorStream legacy;
    private final MentorGenerationBarrier barrier;
    private final JsonMapper json;
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor();

    MentorAsyncStream(MentorTurns turns, MentorModel model, MentorStream legacy, MentorGenerationBarrier barrier, JsonMapper json) {
        this.turns = turns; this.model = model; this.legacy = legacy;
        this.barrier = barrier; this.json = json;
    }

    void open(HttpServletRequest request, HttpServletResponse response, MentorTurns.StreamClaim claim) throws IOException {
        var turn = claim.turn();
        long epoch = claim.epoch();
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        response.setBufferSize(1);
        AsyncContext async = request.startAsync();
        async.setTimeout(timeoutMs);
        var connection = new Connection(async, response.getOutputStream(), turn, epoch, claim.accountId());
        async.addListener(connection);
        connection.output.setWriteListener(connection);
        connection.start();
    }

    private final class Connection implements WriteListener, AsyncListener {
        final AsyncContext async;
        final ServletOutputStream output;
        final StoredTurn turn;
        final long epoch;
        final long accountId;
        final MentorModel.StreamCancellation cancellation = new MentorModel.StreamCancellation();
        final java.util.concurrent.atomic.AtomicReference<CommitState> commitState = new java.util.concurrent.atomic.AtomicReference<>(CommitState.OPEN);
        Frame pending;
        boolean closed;
        boolean draining;
        boolean completing;
        Future<?> worker;
        ScheduledFuture<?> heartbeat;

        Connection(AsyncContext async, ServletOutputStream output, StoredTurn turn, long epoch, long accountId) {
            this.async = async; this.output = output; this.turn = turn; this.epoch = epoch; this.accountId = accountId;
        }
        synchronized void start() {
            if (closed) return;
            worker = workers.submit(this::generate);
            if (turn.status() != Status.COMPLETED) heartbeat = clock.scheduleWithFixedDelay(this::heartbeat, 3, 3, TimeUnit.SECONDS);
        }
        void heartbeat() {
            synchronized (this) {
                if (closed || completing || pending != null) return;
                pending = new Frame(":keepalive\n\n".getBytes(StandardCharsets.UTF_8), Status.STREAMING);
                scheduleDrain();
            }
        }
        void send(String event, Object data, Status status) throws Exception {
            sendBytes(("event:" + event + "\ndata:" + json.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8), status);
        }
        synchronized void sendBytes(byte[] bytes, Status status) throws Exception {
            while (pending != null && !closed) wait();
            if (closed) throw new IOException("Stream closed");
            var frame = new Frame(bytes, status);
            pending = frame;
            scheduleDrain();
            while (!frame.done && !closed) wait();
            if (!frame.done || frame.failed) throw new IOException("Stream closed or stale");
        }
        synchronized void quiesce() throws InterruptedException, IOException {
            completing = true;
            while (pending != null && !closed) wait();
            if (closed) throw new IOException("Stream closed");
        }
        @Override public synchronized void onWritePossible() { scheduleDrain(); }
        private synchronized void scheduleDrain() {
            if (closed || draining || pending == null) return;
            draining = true;
            workers.execute(this::drain);
        }
        private void drain() {
            Frame frame;
            synchronized (this) { frame = pending; }
            boolean wrote = false;
            boolean current = true;
            Exception failure = null;
            try {
                if (frame != null && output.isReady()) {
                    var wroteInsideGuard = new java.util.concurrent.atomic.AtomicBoolean();
                    current = barrier.withCurrentAttempt(turn.conversationId(), turn.id(), turn.attempt(), epoch, frame.status, () -> {
                        synchronized (this) { if (closed) return; }
                        if (output.isReady()) {
                            int length = Math.min(8192, frame.bytes.length - frame.offset);
                            output.write(frame.bytes, frame.offset, length);
                            output.flush();
                            frame.offset += length;
                            wroteInsideGuard.set(true);
                        }
                    });
                    wrote = wroteInsideGuard.get();
                }
            } catch (Exception error) { failure = error; }
            synchronized (this) {
                draining = false;
                if (closed) return;
                if (failure != null || !current) { fail(false); return; }
                if (wrote && frame.offset == frame.bytes.length) {
                    frame.done = true;
                    pending = null;
                    notifyAll();
                } else if (output.isReady()) {
                    scheduleDrain();
                }
            }
        }
        void generate() {
            try {
                Status initial = turn.status() == Status.COMPLETED ? Status.COMPLETED : Status.STREAMING;
                send("turn", turns.view(turn), initial);
                if (initial == Status.COMPLETED) { send("done", turns.view(turn), Status.COMPLETED); finish(); return; }
                quiesce();
                var application = guarded(() -> turns.completeApplicationMessage(turn));
                if (application != null) { send("done", turns.view(application), Status.COMPLETED); finish(); return; }
                synchronized (this) { completing = false; }
                if (turns.mayDescribeApplication(turn)) {
                    var interpretation = legacy.interpretApplication(turn, usageContext("mentor_application_interpretation"));
                    quiesce();
                    var persisted = guarded(() -> turns.completeApplicationInterpretation(turn, interpretation.title(), interpretation.status()));
                    send("done", turns.view(persisted), Status.COMPLETED); finish(); return;
                }
                var context = turns.context(turn);
                var reply = new StringBuilder();
                model.stream(context.messages(), text -> {
                    if (reply.length() + text.length() > 12_000 || text.indexOf(0) >= 0) throw new IOException("Mentor response exceeded limits");
                    reply.append(text);
                    try { send("delta", new MentorStream.Delta(text), Status.STREAMING); }
                    catch (Exception error) { throw new IOException(error); }
                }, cancellation, usageContext("mentor_chat"));
                String answer = turns.verifyCitations(reply.toString(), context.sources());
                if (answer.isEmpty()) throw new IOException("Mentor response was empty");
                quiesce();
                var persisted = guarded(() -> turns.complete(turn, answer, context.sources()));
                if (persisted == null) throw new IOException("Mentor generation lease expired");
                send("done", turns.view(persisted), Status.COMPLETED);
                finish();
            } catch (Exception error) {
                try {
                    quiesce();
                    turns.interrupt(turn);
                    send("interrupted", turns.interruptedView(turn), Status.INTERRUPTED);
                } catch (Exception ignored) { synchronized (this) { if (!closed) fail(true); } return; }
                finish();
            }
        }
        MentorModel.UsageContext usageContext(String operation) {
            return turns.usageContext(turn, operation, accountId);
        }
        <T> T guarded(Action<T> action) throws Exception {
            var result = new java.util.concurrent.atomic.AtomicReference<T>();
            if (!barrier.withCurrentAttempt(turn.conversationId(), turn.id(), turn.attempt(), epoch, Status.STREAMING,
                    () -> {
                        if (commitState.get() != CommitState.OPEN) throw new IOException("Stream closed");
                        T value = action.run();
                        result.set(value);
                        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                                new org.springframework.transaction.support.TransactionSynchronization() {
                                    @Override public void beforeCommit(boolean readOnly) {
                                        if (value == null) {
                                            if (commitState.get() != CommitState.OPEN) throw new IllegalStateException("Stream closed");
                                        } else if (!commitState.compareAndSet(CommitState.OPEN, CommitState.COMMITTING)) {
                                            throw new IllegalStateException("Stream closed");
                                        }
                                    }
                                });
                    })) throw new IOException("Stale generation");
            return result.get();
        }
        synchronized void finish() {
            if (closed) return;
            closed = true;
            if (heartbeat != null) heartbeat.cancel(false);
            notifyAll();
            try { async.complete(); } catch (IllegalStateException ignored) { }
        }
        synchronized void fail(boolean completeNow) {
            if (closed) return;
            commitState.compareAndSet(CommitState.OPEN, CommitState.CANCELLED);
            closed = true;
            if (heartbeat != null) heartbeat.cancel(false);
            if (worker != null) worker.cancel(true);
            workers.execute(cancellation::cancel);
            notifyAll();
            workers.execute(() -> {
                try { turns.interrupt(turn); }
                finally { if (!completeNow) completeAsync(); }
            });
            if (completeNow) completeAsync();
        }
        void completeAsync() { try { async.complete(); } catch (IllegalStateException ignored) { } }
        @Override public void onError(Throwable error) { fail(true); }
        @Override public void onComplete(AsyncEvent event) { fail(true); }
        @Override public void onTimeout(AsyncEvent event) { fail(true); }
        @Override public void onError(AsyncEvent event) { fail(true); }
        @Override public void onStartAsync(AsyncEvent event) { }
    }
    private enum CommitState { OPEN, CANCELLED, COMMITTING }
    private static final class Frame {
        final byte[] bytes; final Status status; int offset; boolean done; boolean failed;
        Frame(byte[] bytes, Status status) { this.bytes = bytes; this.status = status; }
    }
    @FunctionalInterface private interface Action<T> { T run() throws Exception; }
    @PreDestroy void destroy() { clock.shutdownNow(); workers.shutdownNow(); }
}
