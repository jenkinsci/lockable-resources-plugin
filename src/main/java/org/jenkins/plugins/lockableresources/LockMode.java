/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.Locale;

/**
 * Access mode in which a lockable resource is acquired.
 *
 * <ul>
 *   <li>{@link #WRITE} (default): Only one holder may hold the resource at a time (blocks both READ
 *       and WRITE locks).
 *   <li>{@link #READ}: Multiple holders may hold the resource concurrently (allows other READ
 *       locks, blocks WRITE locks).
 * </ul>
 */
public enum LockMode {
    WRITE("WRITE (exclusive \u2014 blocks both READ and WRITE locks)"),
    READ("READ (shared \u2014 allows other READ locks, blocks WRITE locks)");

    private final String displayName;

    LockMode(String displayName) {
        this.displayName = displayName;
    }

    /** Human-readable label shown in UI dropdowns. */
    @NonNull
    public String getDisplayName() {
        return displayName;
    }

    /**
     * Parses an access mode string case-insensitively, defaulting to {@link #WRITE} when null or
     * blank.
     *
     * @throws IllegalArgumentException if the value is non-blank and not a valid {@link LockMode}
     */
    @NonNull
    public static LockMode parse(@CheckForNull String value) {
        if (value == null || value.trim().isEmpty()) {
            return WRITE;
        }
        try {
            return LockMode.valueOf(value.trim().toUpperCase(Locale.ENGLISH));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(Messages.error_invalidAccess(value, "WRITE, READ"), e);
        }
    }

    /** Returns {@code mode} if non-null, or {@link #WRITE} as the backward-compatible default. */
    @NonNull
    public static LockMode defaultIfNull(@CheckForNull LockMode mode) {
        return mode != null ? mode : WRITE;
    }
}
