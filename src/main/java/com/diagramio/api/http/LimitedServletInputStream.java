package com.diagramio.api.http;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.IOException;
import java.util.Objects;

/** Counts raw body bytes, allowing at most one byte of over-read to detect the limit. */
public final class LimitedServletInputStream extends ServletInputStream {
    private final ServletInputStream delegate;
    private final long limit;
    private long count;
    private boolean exceeded;

    public LimitedServletInputStream(ServletInputStream delegate, long limit) {
        if (limit <= 0) throw new IllegalArgumentException("Body limit must be positive");
        this.delegate = Objects.requireNonNull(delegate);
        this.limit = limit;
    }

    private void check() throws BodyLimitExceededException {
        if (exceeded) throw new BodyLimitExceededException();
    }

    private void record(int read) throws BodyLimitExceededException {
        if (read <= 0) return;
        if (read > limit - count) {
            exceeded = true;
            throw new BodyLimitExceededException();
        }
        count += read;
    }

    @Override
    public int read() throws IOException {
        check();
        int value = delegate.read();
        if (value != -1) record(1);
        return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        check();
        if (length == 0) return 0;
        long remaining = limit - count;
        int allowed = remaining >= length ? length : (int) remaining + 1;
        int read = delegate.read(bytes, offset, allowed);
        record(read);
        return read;
    }

    @Override
    public long skip(long length) throws IOException {
        check();
        if (length <= 0) return 0;
        byte[] buffer = new byte[(int) Math.min(8192, length)];
        long skipped = 0;
        while (skipped < length) {
            int read = read(buffer, 0, (int) Math.min(buffer.length, length - skipped));
            if (read < 0) break;
            skipped += read;
        }
        return skipped;
    }

    @Override public int available() throws IOException { return delegate.available(); }
    @Override public boolean isFinished() { return delegate.isFinished(); }
    @Override public boolean isReady() { return delegate.isReady(); }
    @Override public void setReadListener(ReadListener listener) { delegate.setReadListener(listener); }
    @Override public void close() throws IOException { delegate.close(); }
}
