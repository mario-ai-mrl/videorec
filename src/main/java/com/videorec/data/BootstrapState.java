package com.videorec.data;

import org.springframework.stereotype.Component;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Startup hand-off between {@code DataBootstrap} and request threads. Spring Boot starts the web
 * connector before {@code ApplicationRunner}s finish, so an early request (for example a liveness
 * probe) could otherwise read a half-loaded database. Anything that touches the read model awaits
 * this latch first; the bootstrap opens it in a {@code finally} block so a disabled or skipped
 * bootstrap never blocks requests.
 */
@Component
public class BootstrapState {

    private static final long WAIT_SECONDS = 300;

    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile Throwable failure;

    public void markReady() {
        ready.countDown();
    }

    public void markFailed(Throwable failure) {
        this.failure = failure;
    }

    /** Blocks the calling request thread until the initial dataset load has finished (or failed). */
    public void awaitReady() {
        try {
            if (!ready.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Dataset bootstrap did not finish within " + WAIT_SECONDS + "s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for dataset bootstrap", e);
        }
        Throwable failed = failure;
        if (failed != null) {
            throw new IllegalStateException("Dataset bootstrap failed; see the startup log for the cause", failed);
        }
    }
}
