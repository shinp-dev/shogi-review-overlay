package com.shinpstudio.shogireviewoverlay;

/**
 * Keeps an acquired Image and its ImageReader alive during a worker copy.
 * Each owner closes its own handle. The last handle releases the child before its parent.
 */
public final class CaptureLease<T extends AutoCloseable> implements AutoCloseable {
    private static final class Resource<T extends AutoCloseable> {
        final T value;
        final CaptureLease<?> parent;
        int owners = 1;

        Resource(T value, CaptureLease<?> parent) {
            this.value = value;
            this.parent = parent;
        }
    }

    private final Resource<T> resource;
    private boolean closed;

    private CaptureLease(Resource<T> resource) { this.resource = resource; }

    static <T extends AutoCloseable> CaptureLease<T> own(T value) {
        return new CaptureLease<>(new Resource<>(value, null));
    }

    <C extends AutoCloseable> CaptureLease<C> child(C value) {
        return new CaptureLease<>(new Resource<>(value, retain()));
    }

    boolean owns(T value) {
        synchronized (resource) { return !closed && resource.value == value; }
    }

    T get() {
        synchronized (resource) {
            if (closed) throw new IllegalStateException("Capture handle already closed");
            return resource.value;
        }
    }

    CaptureLease<T> retain() {
        synchronized (resource) {
            if (closed) throw new IllegalStateException("Cannot retain a released capture");
            resource.owners++;
            return new CaptureLease<>(resource);
        }
    }

    @Override public void close() {
        synchronized (resource) {
            if (closed) return;
            closed = true;
            if (--resource.owners != 0) return;
        }
        try {
            resource.value.close();
        } catch (Exception e) {
            throw new IllegalStateException("Capture release failed", e);
        } finally {
            if (resource.parent != null) resource.parent.close();
        }
    }
}
