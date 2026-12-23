package com.shinpstudio.shogireviewoverlay;

/**
 * One overlay service instance. Replacing its views never changes this selection.
 * Only the main looper writes it. A worker may compare its original permit by identity.
 */
public final class ReviewInputSession {
    public static final class Permit { private Permit() {} }

    private volatile Permit permit;
    private boolean closed;

    Permit permit() { return permit; }
    boolean isChecked() { return permit != null; }

    void setChecked(boolean checked) {
        if (closed || checked == isChecked()) return;
        permit = checked ? new Permit() : null;
    }

    void close() {
        closed = true;
        permit = null;
    }
}
