package com.torrentizer.utp;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;

/**
 * One uTP connection (BEP 29): a reliable, ordered byte stream over UDP with selective acknowledgements and the
 * LEDBAT delay-based congestion control (target 100 ms of queueing delay, slow start until the first sign of delay
 * or loss). Packets are at most {@link #MAX_PAYLOAD} bytes of payload so a datagram fits the IPv6 minimum MTU.
 * All state is guarded by the connection's monitor; the streams block on it.
 */
public final class UtpConnection {
    static final int HEADER = 20;
    static final int ST_DATA = 0, ST_FIN = 1, ST_STATE = 2, ST_RESET = 3, ST_SYN = 4;
    public static final int MAX_PAYLOAD = 1200;
    private static final int RECV_CAP = 1 << 20, SEND_CAP = 1 << 19, MAX_INFLIGHT = 1500, MAX_OOO = 256;
    private static final long TARGET_DELAY_US = 100_000;
    private static final double MAX_GAIN_PER_RTT = 3000;
    private static final int MAX_SENDS = 7;
    private static final SecureRandom RANDOM = new SecureRandom();

    private enum State { SYN_SENT, CONNECTED, CLOSED }

    private static final class Out {
        final int seq, type;
        final byte[] payload;
        long sentAt;
        int sends;
        boolean acked, fastResent;

        Out(int seq, int type, byte[] payload) { this.seq = seq; this.type = type; this.payload = payload; }
    }

    private record In(int type, byte[] payload) {}

    /** A circular byte buffer. */
    private static final class Ring {
        private final byte[] a;
        private int head, size;

        Ring(int cap) { a = new byte[cap]; }

        int size() { return size; }
        int free() { return a.length - size; }

        void put(byte[] src, int off, int len) {
            int tail = (head + size) % a.length;
            int first = Math.min(len, a.length - tail);
            System.arraycopy(src, off, a, tail, first);
            if (len > first) System.arraycopy(src, off + first, a, 0, len - first);
            size += len;
        }

        int take(byte[] dst, int off, int len) {
            int n = Math.min(len, size);
            int first = Math.min(n, a.length - head);
            System.arraycopy(a, head, dst, off, first);
            if (n > first) System.arraycopy(a, 0, dst, off + first, n - first);
            head = (head + n) % a.length;
            size -= n;
            return n;
        }
    }

    private final UtpMux mux;
    private final InetSocketAddress remote;
    private final int recvId, sendId;
    private final long connectDeadline;

    private State state = State.SYN_SENT;
    private IOException failure;
    private int seqNr, ackNr;
    private final ArrayDeque<Out> inflight = new ArrayDeque<>();
    private long curWindow;
    private double maxWindow = 10.0 * MAX_PAYLOAD, ssthresh = Double.MAX_VALUE;
    private boolean slowStart = true;
    private long peerWnd = RECV_CAP;
    private final Ring sendRing = new Ring(SEND_CAP), recvRing = new Ring(RECV_CAP);
    private final HashMap<Integer, In> ooo = new HashMap<>();
    private int oooBytes;
    private int lastReplyMicro;
    private long rtt, rttVar, rto = 1000;
    private int lastAck = -1, dupAcks;
    private boolean closing, finSent, finReceived;
    private long lastLossAt, synSentAt, closeDeadline;
    // LEDBAT: base delay is the minimum over the current and previous minute, the current delay the minimum of the last 4 samples
    private int baseCur, basePrev;
    private boolean hasCur, hasPrev;
    private long baseRotateAt;
    private final int[] recent = new int[4];
    private int recentIdx;
    private long ourDelay;
    private volatile int readTimeoutMs;

    private final InputStream in = new InputStream() {
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException { return UtpConnection.this.read(b, off, len); }
    };
    private final OutputStream out = new OutputStream() {
        @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
        @Override public void write(byte[] b, int off, int len) throws IOException { UtpConnection.this.write(b, off, len); }
        @Override public void close() { UtpConnection.this.close(); }
    };

    UtpConnection(UtpMux mux, InetSocketAddress remote, int recvId, int sendId, long connectDeadline) {
        this.mux = mux;
        this.remote = remote;
        this.recvId = recvId;
        this.sendId = sendId;
        this.connectDeadline = connectDeadline;
        for (int i = 0; i < recent.length; i++) recent[i] = Integer.MAX_VALUE;
        this.baseRotateAt = System.currentTimeMillis() + 60_000;
    }

    /** The responder side of a SYN with the given connection id and sequence number. */
    static UtpConnection accepted(UtpMux mux, InetSocketAddress remote, int synId, int synSeq) {
        UtpConnection c = new UtpConnection(mux, remote, (synId + 1) & 0xffff, synId, Long.MAX_VALUE);
        c.ackNr = synSeq;
        c.seqNr = RANDOM.nextInt(0x10000);
        return c;
    }

    public InetSocketAddress remote() { return remote; }
    int recvId() { return recvId; }
    public InputStream in() { return in; }
    public OutputStream out() { return out; }

    /** Read timeout in ms, 0 = none: reads fail with SocketTimeoutException. */
    public void setReadTimeout(int ms) { readTimeoutMs = Math.max(0, ms); }

    // ---- lifecycle

    synchronized void startConnect() {
        long now = System.currentTimeMillis();
        seqNr = 1;
        Out syn = new Out(seqNr++, ST_SYN, new byte[0]);
        inflight.add(syn);
        synSentAt = now;
        transmit(syn, now);
    }

    synchronized void startAccepted() {
        state = State.CONNECTED;
        sendAck();
    }

    synchronized void awaitConnected() throws IOException {
        try {
            while (state == State.SYN_SENT) wait();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while connecting");
        }
        if (state == State.CLOSED) throw failure != null ? failure : new IOException("uTP connection closed");
    }

    /** Graceful close: queued data is sent first, then a FIN. Does not block. */
    public synchronized void close() {
        if (state == State.CLOSED || closing) return;
        if (state == State.SYN_SENT) { fail(new IOException("closed while connecting")); return; }
        closing = true;
        pump(System.currentTimeMillis());
    }

    /** Hard close: tells the peer with a RESET and forgets the connection. */
    public synchronized void abort() {
        if (state == State.CLOSED) return;
        if (state == State.CONNECTED) {
            byte[] b = packet(ST_RESET, sendId, seqNr, new byte[0], null);
            mux.send(remote, b, b.length);
        }
        fail(new IOException("connection aborted"));
    }

    private void fail(IOException e) {
        if (state == State.CLOSED) return;
        state = State.CLOSED;
        failure = e;
        inflight.clear();
        curWindow = 0;
        mux.remove(this);
        notifyAll();
    }

    private void finish() {
        if (state == State.CLOSED) return;
        state = State.CLOSED;
        mux.remove(this);
        notifyAll();
    }

    // ---- streams

    private synchronized int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        long deadline = readTimeoutMs > 0 ? System.currentTimeMillis() + readTimeoutMs : 0;
        try {
            while (recvRing.size() == 0) {
                if (finReceived) return -1;
                if (state == State.CLOSED) {
                    if (failure != null) throw new IOException(failure.getMessage(), failure);
                    return -1;
                }
                if (deadline == 0) wait();
                else {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) throw new SocketTimeoutException("uTP read timed out");
                    wait(left);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted");
        }
        int before = advertisedWindow();
        int n = recvRing.take(b, off, len);
        if (before < 2 * MAX_PAYLOAD && advertisedWindow() >= 2 * MAX_PAYLOAD && state == State.CONNECTED) sendAck();
        return n;
    }

    private synchronized void write(byte[] b, int off, int len) throws IOException {
        try {
            while (len > 0) {
                if (state == State.CLOSED || closing) {
                    throw failure != null ? new IOException(failure.getMessage(), failure) : new IOException("uTP connection closed");
                }
                int n = Math.min(len, sendRing.free());
                if (n == 0) { wait(); continue; }
                sendRing.put(b, off, n);
                off += n;
                len -= n;
                pump(System.currentTimeMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted");
        }
    }

    // ---- sending

    private static int micros() { return (int) (System.nanoTime() / 1000); }

    private static int diff16(int a, int b) { return (short) (a - b); }

    private int advertisedWindow() { return Math.max(0, recvRing.free() - oooBytes); }

    private byte[] packet(int type, int id, int seq, byte[] payload, byte[] sack) {
        int ext = sack == null ? 0 : 2 + sack.length;
        byte[] b = new byte[HEADER + ext + payload.length];
        b[0] = (byte) ((type << 4) | 1);
        b[1] = (byte) (sack == null ? 0 : 1);
        b[2] = (byte) (id >>> 8); b[3] = (byte) id;
        put32(b, 4, micros());
        put32(b, 8, lastReplyMicro);
        put32(b, 12, advertisedWindow());
        b[16] = (byte) (seq >>> 8); b[17] = (byte) seq;
        b[18] = (byte) (ackNr >>> 8); b[19] = (byte) ackNr;
        if (sack != null) {
            b[HEADER] = 0;
            b[HEADER + 1] = (byte) sack.length;
            System.arraycopy(sack, 0, b, HEADER + 2, sack.length);
        }
        System.arraycopy(payload, 0, b, HEADER + ext, payload.length);
        return b;
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24); b[off + 1] = (byte) (v >>> 16); b[off + 2] = (byte) (v >>> 8); b[off + 3] = (byte) v;
    }

    private static int get32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private void transmit(Out o, long now) {
        byte[] b = packet(o.type, o.type == ST_SYN ? recvId : sendId, o.seq, o.payload, null);
        o.sentAt = now;
        o.sends++;
        mux.send(remote, b, b.length);
    }

    /** A STATE packet: acknowledges everything up to ackNr, and the out-of-order packets we hold (SACK). */
    private void sendAck() {
        byte[] b = packet(ST_STATE, sendId, seqNr, new byte[0], sackMask());
        mux.send(remote, b, b.length);
    }

    private byte[] sackMask() {
        if (ooo.isEmpty()) return null;
        int maxIdx = -1;
        for (int seq : ooo.keySet()) {
            int idx = diff16(seq, ackNr) - 2;
            if (idx >= 0 && idx < 256) maxIdx = Math.max(maxIdx, idx);
        }
        if (maxIdx < 0) return null;
        int len = Math.min(32, ((maxIdx / 8 + 4) / 4) * 4);
        byte[] mask = new byte[len];
        for (int seq : ooo.keySet()) {
            int idx = diff16(seq, ackNr) - 2;
            if (idx >= 0 && idx < len * 8) mask[idx / 8] |= (byte) (1 << (idx % 8));
        }
        return mask;
    }

    private boolean canSend(int n) {
        return curWindow == 0 || curWindow + n <= Math.min(maxWindow, peerWnd);
    }

    /** Moves queued bytes into packets while the congestion and the peer's receive window allow. */
    private void pump(long now) {
        if (state != State.CONNECTED) return;
        boolean freed = false;
        while (inflight.size() < MAX_INFLIGHT) {
            if (sendRing.size() > 0) {
                int n = Math.min(MAX_PAYLOAD, sendRing.size());
                if (!canSend(n)) break;
                byte[] p = new byte[n];
                sendRing.take(p, 0, n);
                Out o = new Out(seqNr, ST_DATA, p);
                seqNr = (seqNr + 1) & 0xffff;
                inflight.add(o);
                curWindow += n;
                transmit(o, now);
                freed = true;
            } else if (closing && !finSent) {
                Out o = new Out(seqNr, ST_FIN, new byte[0]);
                seqNr = (seqNr + 1) & 0xffff;
                finSent = true;
                closeDeadline = now + 5000;
                inflight.add(o);
                transmit(o, now);
                break;
            } else break;
        }
        if (freed) notifyAll();
    }

    // ---- receiving

    synchronized void onPacket(byte[] b, int len, long now) {
        if (state == State.CLOSED) return;
        int type = (b[0] >> 4) & 0xf;
        int ts = get32(b, 4), tsDiff = get32(b, 8);
        long wnd = get32(b, 12) & 0xffffffffL;
        int seq = ((b[16] & 0xff) << 8) | (b[17] & 0xff), ack = ((b[18] & 0xff) << 8) | (b[19] & 0xff);
        int off = HEADER, ext = b[1] & 0xff;
        byte[] sack = null;
        while (ext != 0) {
            if (off + 2 > len) return;
            int next = b[off] & 0xff, l = b[off + 1] & 0xff;
            if (off + 2 + l > len) return;
            if (ext == 1) sack = Arrays.copyOfRange(b, off + 2, off + 2 + l);
            ext = next;
            off += 2 + l;
        }
        if (type == ST_RESET) { fail(new IOException("connection reset by peer")); return; }
        lastReplyMicro = micros() - ts;
        peerWnd = wnd;
        if (state == State.SYN_SENT) {
            if (type != ST_STATE) return;
            ackNr = (seq - 1) & 0xffff;
            state = State.CONNECTED;
            notifyAll();
        }
        if (tsDiff != 0) delaySample(tsDiff, now);
        processAck(ack, sack, type, now);
        if (type == ST_DATA || type == ST_FIN) onData(type, seq, Arrays.copyOfRange(b, off, len));
        else if (type == ST_SYN) sendAck();   // our STATE answering the SYN was lost
        pump(now);
        checkDone(now);
    }

    private void delaySample(int sample, long now) {
        if (now >= baseRotateAt) {
            basePrev = baseCur;
            hasPrev = hasCur;
            hasCur = false;
            baseRotateAt = now + 60_000;
        }
        if (!hasCur || (sample - baseCur) < 0) { baseCur = sample; hasCur = true; }
        int base = baseCur;
        if (hasPrev && (basePrev - base) < 0) base = basePrev;
        recent[recentIdx++ & 3] = sample - base;
        int min = Integer.MAX_VALUE;
        for (int r : recent) min = Math.min(min, r);
        ourDelay = Math.max(0, min);
    }

    private void rttSample(long ms) {
        if (rtt == 0) { rtt = ms; rttVar = ms / 2; }
        else {
            rttVar += (Math.abs(rtt - ms) - rttVar) / 4;
            rtt += (ms - rtt) / 8;
        }
    }

    private void processAck(int ack, byte[] sack, int type, long now) {
        if (diff16(ack, (seqNr - 1) & 0xffff) > 0) return;   // acknowledges something we never sent
        long windowBefore = curWindow, ackedBytes = 0;
        boolean progress = false;
        while (!inflight.isEmpty() && diff16(ack, inflight.peekFirst().seq) >= 0) {
            Out o = inflight.pollFirst();
            progress = true;
            if (!o.acked) { curWindow -= o.payload.length; ackedBytes += o.payload.length; }
            if (o.sends == 1) rttSample(Math.max(1, now - o.sentAt));
        }
        if (sack != null) {
            for (Out o : inflight) {
                int idx = diff16(o.seq, ack) - 2;
                if (!o.acked && idx >= 0 && idx < sack.length * 8 && (sack[idx / 8] >> (idx % 8) & 1) != 0) {
                    o.acked = true;
                    curWindow -= o.payload.length;
                    ackedBytes += o.payload.length;
                }
            }
        }
        // loss: three packets acknowledged beyond an unacknowledged one (SACK), or three duplicate acks
        List<Out> lost = new ArrayList<>();
        int after = 0;
        for (Iterator<Out> it = inflight.descendingIterator(); it.hasNext(); ) {
            Out o = it.next();
            if (o.acked) after++;
            else if (after >= 3 && !o.fastResent) lost.add(o);
        }
        if (!progress && ackedBytes == 0 && type == ST_STATE && ack == lastAck && !inflight.isEmpty()) {
            if (++dupAcks == 3 && !inflight.peekFirst().fastResent && !lost.contains(inflight.peekFirst())) lost.add(inflight.peekFirst());
        } else if (progress) dupAcks = 0;
        lastAck = ack;
        for (Out o : lost) { o.fastResent = true; transmit(o, now); }
        if (!lost.isEmpty() && now - lastLossAt > Math.max(rtt, 100)) {
            maxWindow = Math.max(2.0 * MAX_PAYLOAD, maxWindow / 2);
            slowStart = false;
            lastLossAt = now;
        }
        if (ackedBytes > 0) {
            boolean usingWindow = windowBefore + 3L * MAX_PAYLOAD >= maxWindow;
            if (slowStart) {
                if (usingWindow) maxWindow += ackedBytes;
                if (maxWindow >= ssthresh || ourDelay > TARGET_DELAY_US * 0.9) slowStart = false;
            } else {
                double offTarget = (TARGET_DELAY_US - ourDelay) / (double) TARGET_DELAY_US;
                double gain = MAX_GAIN_PER_RTT * ackedBytes / Math.max(windowBefore, MAX_PAYLOAD) * offTarget;
                if (gain < 0 || usingWindow) maxWindow += gain;
            }
            maxWindow = Math.max(2.0 * MAX_PAYLOAD, Math.min(maxWindow, 8 << 20));
            if (rtt > 0) rto = Math.max(500, Math.min(30_000, rtt + 4 * rttVar));
            notifyAll();
        }
    }

    private void onData(int type, int seq, byte[] payload) {
        int d = diff16(seq, ackNr);
        if (d <= 0) { sendAck(); return; }
        if (d == 1) {
            if (!accept(type, payload)) return;   // no room: dropped, the sender retransmits
            ackNr = seq;
            for (;;) {
                int next = (ackNr + 1) & 0xffff;
                In held = ooo.get(next);
                if (held == null || !accept(held.type, held.payload)) break;
                ooo.remove(next);
                oooBytes -= held.payload.length;
                ackNr = next;
            }
            sendAck();
            notifyAll();
        } else if (d <= MAX_OOO) {
            if (!ooo.containsKey(seq) && payload.length <= recvRing.free() - oooBytes) {
                ooo.put(seq, new In(type, payload));
                oooBytes += payload.length;
            }
            sendAck();
        }
    }

    private boolean accept(int type, byte[] p) {
        if (type == ST_FIN) { finReceived = true; return true; }
        if (p.length > recvRing.free()) return false;
        recvRing.put(p, 0, p.length);
        return true;
    }

    // ---- timer

    synchronized void tick(long now) {
        if (state == State.CLOSED) return;
        if (state == State.SYN_SENT) {
            if (now > connectDeadline) fail(new SocketTimeoutException("uTP connect timed out"));
            else if (now - synSentAt >= 500) {
                synSentAt = now;
                Out syn = inflight.peekFirst();
                if (syn != null) transmit(syn, now);
            }
            return;
        }
        Out first = inflight.peekFirst();
        if (first != null && now - first.sentAt >= rto) {
            if (first.sends >= MAX_SENDS) { fail(new SocketTimeoutException("uTP peer stopped answering")); return; }
            long old = rto;
            int budget = 16;
            for (Out o : inflight) {
                if (budget == 0) break;
                if (!o.acked && now - o.sentAt >= old) { o.fastResent = false; transmit(o, now); budget--; }
            }
            rto = Math.min(old * 2, 30_000);
            ssthresh = Math.max(maxWindow / 2, 2.0 * MAX_PAYLOAD);
            maxWindow = 2.0 * MAX_PAYLOAD;
            slowStart = true;
            lastLossAt = now;
        }
        pump(now);
        checkDone(now);
    }

    private void checkDone(long now) {
        if (state == State.CONNECTED && finSent && inflight.isEmpty() && (finReceived || now > closeDeadline)) finish();
    }
}
