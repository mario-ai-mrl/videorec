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
 *
 * <p><b>中文学习说明：</b>Spring Boot 的启动顺序是“先开 Web 端口、再跑 ApplicationRunner”。如果
 * 没有这个门闩，早到的 `/health` 或 `/recommend` 可能在 `DataBootstrap` 还在灌数据时读 H2，看到
 * 半套目录或等到数秒的慢查询。做法：请求侧 `InMemoryStore.ensureLoaded()` 先 `awaitReady()`；
 * 导入侧在 `finally` 里 `markReady()`。用 `CountDownLatch(1)` 而不是 `synchronized` 是因为需要
 * “多个请求线程同时等一个事件、且等待有超时”。`failure` 是 volatile：写入发生在 countDown 之前，
 * 读线程被唤醒后能看到。失败时仍要 markReady（否则会白等 300 秒），然后 awaitReady 看到 failure
 * 就抛错。300 秒是兜底上限，不是预期等待时间；中断时恢复 interrupt flag 并抛异常。</p>
 */
@Component
public class BootstrapState {

    private static final long WAIT_SECONDS = 300;

    // 一次性门闩：0→1 后永久放行（不能重置）。volatile 保证失败原因在跨线程可见。
    private final CountDownLatch ready = new CountDownLatch(1);
    private volatile Throwable failure;

    public void markReady() {
        // 幂等：countDown 多调只有第一次从 1 变 0 生效。
        ready.countDown();
    }

    public void markFailed(Throwable failure) {
        this.failure = failure;
    }

    /** Blocks the calling request thread until the initial dataset load has finished (or failed). */
    public void awaitReady() {
        // 带超时的 await：防止 bootstrap 因死锁/极慢而让请求线程无限挂住；超时抛 IllegalStateException。
        try {
            if (!ready.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Dataset bootstrap did not finish within " + WAIT_SECONDS + "s");
            }
        } catch (InterruptedException e) {
            // 不吞中断：恢复标志后抛出，让上层（Tomcat 线程池）知道此线程被中断。
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for dataset bootstrap", e);
        }
        Throwable failed = failure;
        if (failed != null) {
            // 把原始失败作为 cause 链上去，日志里能追根因；message 保持固定，避免泄露细节给 API 调用方。
            throw new IllegalStateException("Dataset bootstrap failed; see the startup log for the cause", failed);
        }
    }
}
