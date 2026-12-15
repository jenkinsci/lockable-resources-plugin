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
 * Mode in which a lockable resource is acquired.
 *
 * <ul>
 *   <li>{@link #EXCLUSIVE} (default): Only one holder may hold the resource at a time (write lock).
 *   <li>{@link #SHARED}: Multiple holders may hold the resource concurrently (read lock), while
 *       excluding any {@link #EXCLUSIVE} holder.
 * </ul>
 */
public enum LockMode {
    EXCLUSIVE,
    SHARED;

    /**
     * Parses a lock mode string case-insensitively, defaulting to {@link #EXCLUSIVE} when null or
     * blank.
     *
     * @throws IllegalArgumentException if the value is non-blank and not a valid {@link LockMode}
     */
    @NonNull
    public static LockMode parse(@CheckForNull String value) {
        if (value == null || value.trim().isEmpty()) {
            return EXCLUSIVE;
        }
        try {
            return LockMode.valueOf(value.trim().toUpperCase(Locale.ENGLISH));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(Messages.error_invalidLockMode(value, "EXCLUSIVE, SHARED"), e);
        }
    }

    /** Returns {@code mode} if non-null, or {@link #EXCLUSIVE} as the backward-compatible default. */
    @NonNull
    public static LockMode defaultIfNull(@CheckForNull LockMode mode) {
        return mode != null ? mode : EXCLUSIVE;
    }
}
