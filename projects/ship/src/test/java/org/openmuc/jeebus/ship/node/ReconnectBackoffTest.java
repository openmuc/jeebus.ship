/********************************************************************************
 * Copyright (c) 2026 Fraunhofer ISE
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * https://www.eclipse.org/legal/epl-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0
 ********************************************************************************/

package org.openmuc.jeebus.ship.node;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Random;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;

public class ReconnectBackoffTest {

    private static final Duration INITIAL = Duration.ofSeconds(1);
    private static final Duration MAX = Duration.ofMinutes(1);
    private static final double FACTOR = 2.0;
    private static final double JITTER = 0.2;
    /**
     * Tolerance for the jitter bounds, so that double rounding and the
     * truncation to long cannot produce off-by-one failures.
     */
    private static final long TOLERANCE = 1;

    @Test
    public void attemptZeroIsWithinJitterBounds() {
        Duration delay = ReconnectBackoff.delay(
            0, INITIAL, MAX, FACTOR, JITTER, new Random(42)
        );

        assertThat(delay, is(greaterThanOrEqualTo(lowerBound(INITIAL))));
        assertThat(delay, is(lessThanOrEqualTo(upperBound(INITIAL))));
    }

    @Test
    public void delayGrowsExponentiallyWithoutJitter() {
        Duration attempt0 = ReconnectBackoff.delay(
            0, INITIAL, MAX, FACTOR, 0.0, new Random(1)
        );
        Duration attempt1 = ReconnectBackoff.delay(
            1, INITIAL, MAX, FACTOR, 0.0, new Random(1)
        );
        Duration attempt2 = ReconnectBackoff.delay(
            2, INITIAL, MAX, FACTOR, 0.0, new Random(1)
        );

        assertThat(attempt0, is(INITIAL));
        assertThat(attempt1, is(INITIAL.multipliedBy(2)));
        assertThat(attempt2, is(INITIAL.multipliedBy(4)));
        assertThat(attempt1, is(greaterThan(attempt0)));
        assertThat(attempt2, is(greaterThan(attempt1)));
    }

    @Test
    public void hugeAttemptIsCappedAtMaxDelay() {
        Duration delay = ReconnectBackoff.delay(
            1000, INITIAL, MAX, FACTOR, JITTER, new Random(7)
        );

        assertThat(delay, is(MAX));
    }

    @Test
    public void jitterStaysWithinTwentyPercent() {
        Random random = new Random(1234);

        for (int attempt = 0; attempt < 5; attempt++) {
            Duration base = INITIAL.multipliedBy((long) Math.pow(FACTOR, attempt));
            for (int i = 0; i < 100; i++) {
                Duration delay = ReconnectBackoff.delay(
                    attempt, INITIAL, MAX, FACTOR, JITTER, random
                );

                assertThat(delay, is(greaterThanOrEqualTo(lowerBound(base))));
                assertThat(delay, is(lessThanOrEqualTo(upperBound(base))));
            }
        }
    }

    @Test
    public void zero_initial_delay_returns_zero() {
        Duration delay = ReconnectBackoff.delay(
            3, Duration.ZERO, MAX, FACTOR, JITTER, new Random(9)
        );

        assertThat(delay, is(Duration.ZERO));
    }

    @Test
    public void negativeAttemptBehavesLikeAttemptZero() {
        Duration negative = ReconnectBackoff.delay(
            -5, INITIAL, MAX, FACTOR, JITTER, new Random(99)
        );
        Duration zero = ReconnectBackoff.delay(
            0, INITIAL, MAX, FACTOR, JITTER, new Random(99)
        );

        assertThat(negative, is(zero));
    }

    @Test
    public void delayIsNeverNegativeAndNeverAboveMax() {
        Random random = new Random(2024);

        for (int attempt = 0; attempt < 40; attempt++) {
            Duration delay = ReconnectBackoff.delay(
                attempt, INITIAL, MAX, FACTOR, JITTER, random
            );

            assertThat(delay, is(greaterThanOrEqualTo(Duration.ZERO)));
            assertThat(delay, is(lessThanOrEqualTo(MAX)));
        }
    }

    private static Duration lowerBound(Duration base) {
        return scaled(base, 1 - JITTER).minusMillis(TOLERANCE);
    }

    private static Duration upperBound(Duration base) {
        return scaled(base, 1 + JITTER).plusMillis(TOLERANCE);
    }

    private static Duration scaled(Duration base, double factor) {
        return Duration.ofMillis((long) (base.toMillis() * factor));
    }
}
