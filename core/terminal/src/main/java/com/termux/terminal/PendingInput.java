package com.termux.terminal;

import java.util.ArrayDeque;

/**
 * Locus: bytes on their way to the shell. Written from the main thread, which never waits here; one other thread
 * reads them and writes them to the pty. What the user types or pastes is always taken, however long the program
 * takes to read it. The emulator's own replies to a program are taken only while less than {@link #MAX_REPLY_BACKLOG}
 * bytes wait, since a program that doesn't read them can ask for any number.
 */
final class PendingInput {

    /** Bytes that may wait before replies are dropped. */
    static final int MAX_REPLY_BACKLOG = 64 * 1024;

    private final ArrayDeque<byte[]> mChunks = new ArrayDeque<>();
    /** Bytes of the first chunk already read. */
    private int mOffset;
    private long mWaiting;
    private boolean mOpen = true;

    synchronized void close() {
        mOpen = false;
        mChunks.clear();
        mWaiting = 0;
        notifyAll();
    }

    /** Adds the bytes and returns at once; false when they were dropped (closed, or a reply past the backlog). */
    synchronized boolean write(byte[] data, int offset, int count, boolean reply) {
        if (!mOpen || (reply && mWaiting + count > MAX_REPLY_BACKLOG)) return false;
        if (count <= 0) return true;
        byte[] chunk = new byte[count];
        System.arraycopy(data, offset, chunk, 0, count);
        mChunks.add(chunk);
        mWaiting += count;
        notifyAll();
        return true;
    }

    /** Waits for bytes and moves up to buffer.length of them into it; returns how many, or -1 once closed. */
    synchronized int read(byte[] buffer) {
        while (mChunks.isEmpty() && mOpen) {
            try {
                wait();
            } catch (InterruptedException e) {
                // Ignore, as ByteQueue does.
            }
        }
        if (!mOpen) return -1;
        int total = 0;
        while (total < buffer.length && !mChunks.isEmpty()) {
            byte[] first = mChunks.peek();
            int n = Math.min(buffer.length - total, first.length - mOffset);
            System.arraycopy(first, mOffset, buffer, total, n);
            total += n;
            mOffset += n;
            if (mOffset == first.length) {
                mChunks.remove();
                mOffset = 0;
            }
        }
        mWaiting -= total;
        return total;
    }
}
