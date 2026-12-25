package qingzhou.registry.monitor;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.Assert;
import org.testng.annotations.Test;
import qingzhou.logger.Logger;
import qingzhou.monitor.api.Metric;

public class SnapshotPollerTest {

    // 回归：单线程池下 A 首轮阻塞占住唯一线程，B 排队；单轮预算到期两者都超时。
    // 若超时即 cancel，排队中的 B 会被跳过执行，其 finally 不再清理 inFlight，B 从此永久不再采集。
    // 正确行为是超时不 cancel：A 自行返回让出线程后，B 应随即被采集。
    @Test(timeOut = 60_000)
    public void queuedTargetTimedOut_notPermanentlySkipped() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger countA = new AtomicInteger();
        AtomicInteger countB = new AtomicInteger();
        SnapshotPoller<String> poller = new SnapshotPoller<String>() {
            @Override
            protected List<String> targets() {
                return Arrays.asList("A", "B");
            }

            @Override
            protected Set<Metric> collect(String target) {
                if ("A".equals(target)) {
                    if (countA.incrementAndGet() == 1) {
                        try {
                            release.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                } else {
                    countB.incrementAndGet();
                }
                return Collections.emptySet();
            }

            @Override
            protected String ageMetricName() {
                return "age";
            }

            @Override
            protected String errorsMetricName() {
                return "errors";
            }
        };
        poller.start(1, "poller-test", loggerStub());
        try {
            // 单轮预算 10s：A 占住唯一线程并阻塞，B 排队；须待预算到期后再放行 A，才构成“排队中超时”场景
            Thread.sleep(11_000);
            release.countDown();
            long limit = System.currentTimeMillis() + 20_000;
            while (countB.get() == 0 && System.currentTimeMillis() < limit) Thread.sleep(100);
            Assert.assertTrue(countB.get() >= 1, "排队目标在预算到期后被永久跳过（inFlight 泄漏）");
        } finally {
            release.countDown();
            poller.stop();
        }
    }

    private static Logger loggerStub() {
        return (Logger) Proxy.newProxyInstance(SnapshotPollerTest.class.getClassLoader(),
                new Class<?>[]{Logger.class}, (proxy, method, args) -> {
                    if (method.getReturnType() == boolean.class) return false;
                    return null;
                });
    }
}