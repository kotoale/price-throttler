package com.task;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoadBalancerTest {

    private LoadBalancer lb;

    @BeforeEach
    void setUp() {
        // round robin + Y = 2 — детерминированная стратегия для большинства тестов
        lb = new LoadBalancer(LoadBalancer.Strategy.ROUND_ROBIN, 2);
    }

    @AfterEach
    void tearDown() {
        if (lb != null) {
            lb.close();
        }
    }

    /** Тестовый провайдер: get() возвращает свой id, check() — volatile-флаг. */
    private static final class FakeProvider implements LoadBalancer.Provider {
        final int id;
        final String address;
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean alive = true;
        /** Если задан — get() выбросит его и сбросит флаг. */
        volatile RuntimeException failNext;
        /** Сигнализирует, что get() начал выполняться. */
        volatile CountDownLatch onGet;
        /** Ждёт, пока его не отпустят — «медленный» get(). */
        volatile CountDownLatch releaseGet;

        FakeProvider(int id) {
            this.id = id;
            this.address = "host-" + id + ":80";
        }

        @Override
        public String address() {
            return address;
        }

        @Override
        public int get() {
            calls.incrementAndGet();
            if (onGet != null) {
                onGet.countDown();
            }
            if (releaseGet != null) {
                try {
                    releaseGet.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            RuntimeException failure = failNext;
            if (failure != null) {
                failNext = null;
                throw failure;
            }
            return id;
        }

        @Override
        public boolean check() {
            return alive;
        }
    }

    // ---------- регистрация ----------

    @Test
    void registerEnforcesUniqueAddressAndLimit() {
        for (int i = 0; i < 10; i++) {
            lb.register(new FakeProvider(i));
        }
        assertThrows(IllegalStateException.class,
                () -> lb.register(new FakeProvider(10)),
                "11-й провайдер должен быть отклонён");
        assertThrows(IllegalArgumentException.class,
                () -> lb.register(new FakeProvider(0)),
                "Дубликат адреса должен быть отклонён");
    }

    @Test
    void getThrowsWhenNoProvidersRegistered() {
        assertThrows(IllegalStateException.class, lb::get);
    }

    // ---------- стратегии ----------

    @Test
    void randomStrategyHitsEveryProvider() {
        lb = new LoadBalancer(LoadBalancer.Strategy.RANDOM, 2);
        var p0 = new FakeProvider(0);
        var p1 = new FakeProvider(1);
        var p2 = new FakeProvider(2);
        lb.register(p0);
        lb.register(p1);
        lb.register(p2);

        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 300; i++) {
            seen.add(lb.get());
        }
        assertEquals(Set.of(0, 1, 2), seen, "За 300 запросов все провайдеры должны быть вызваны");
    }

    @Test
    void roundRobinGoesInRegistrationOrder() {
        lb.register(new FakeProvider(0));
        lb.register(new FakeProvider(1));
        lb.register(new FakeProvider(2));

        List<Integer> got = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            got.add(lb.get());
        }
        assertEquals(List.of(0, 1, 2, 0, 1, 2, 0, 1, 2), got);
    }

    // ---------- ручное включение / выключение ----------

    @Test
    void manualDisableAndEnableAreIdempotent() {
        var p0 = new FakeProvider(0);
        var p1 = new FakeProvider(1);
        lb.register(p0);
        lb.register(p1);

        assertTrue(lb.disable(p1), "Первое выключение меняет состояние");
        assertFalse(lb.disable(p1), "Повторное выключение эффекта не имеет");
        assertEquals(0, lb.get(), "Маршрутизация только на p0");
        assertEquals(0, lb.get());

        assertTrue(lb.enable(p1), "Первое включение меняет состояние");
        assertFalse(lb.enable(p1), "Повторное включение эффекта не имеет");
        assertTrue(lb.get() != lb.get(), "Оба провайдера снова в ротации");

        assertFalse(lb.disable(new FakeProvider(99)), "Неизвестный провайдер не выключается");
    }

    // ---------- heartbeat ----------

    @Test
    void heartbeatExcludesDeadProvider() {
        lb.register(new FakeProvider(0));
        var p1 = new FakeProvider(1);
        lb.register(p1);

        p1.alive = false;
        lb.heartbeatTick();

        assertEquals(0, lb.get());
        assertEquals(0, lb.get(), "Мёртвый провайдер исключён из балансировки");
    }

    @Test
    void heartbeatRecoversOnlyAfterTwoConsecutivePasses() {
        lb.register(new FakeProvider(0));
        var p1 = new FakeProvider(1);
        lb.register(p1);

        p1.alive = false;
        lb.heartbeatTick();
        assertEquals(0, lb.get(), "Мёртвый провайдер исключён");

        p1.alive = true;
        lb.heartbeatTick();
        assertEquals(0, lb.get(), "Одна успешная проверка ещё не возвращает в ротацию");

        p1.alive = false;
        lb.heartbeatTick();
        p1.alive = true;
        lb.heartbeatTick();
        assertEquals(0, lb.get(), "Прерванная серия успешных проверок считается заново");

        lb.heartbeatTick();
        assertTrue(lb.get() != lb.get(), "После 2 последовательных успешных check() провайдер вернулся");
    }

    @Test
    void heartbeatCannotOverrideManualDisable() {
        lb.register(new FakeProvider(0));
        var p1 = new FakeProvider(1);
        lb.register(p1);

        p1.alive = false;
        assertTrue(lb.disable(p1));
        p1.alive = true;
        lb.heartbeatTick();
        lb.heartbeatTick();
        assertEquals(0, lb.get(), "Heartbeat не «включает» выключенного вручную провайдера");

        assertTrue(lb.enable(p1));
        assertTrue(lb.get() != lb.get(), "После ручного включения провайдер снова в ротации");
    }

    @Test
    void scheduledHeartbeatExcludesDeadProviderInRealTime() throws Exception {
        ScheduledExecutorService scheduler = new ScheduledThreadPoolExecutor(1);
        try {
            lb.close(); // LB из setUp больше не нужен
            lb = new LoadBalancer(LoadBalancer.Strategy.ROUND_ROBIN,
                    LoadBalancer.DEFAULT_MAX_PROVIDERS, 2, scheduler);
            lb.register(new FakeProvider(0));
            var p1 = new FakeProvider(1);
            lb.register(p1);
            lb.startHeartbeat(Duration.ofMillis(100));

            p1.alive = false;
            long deadline = System.currentTimeMillis() + 5000;
            boolean excluded = false;
            while (System.currentTimeMillis() < deadline) {
                // пока p1 жив — round robin чередует; оба 0 — значит, p1 исключён
                if (lb.get() == 0 && lb.get() == 0) {
                    excluded = true;
                    break;
                }
                Thread.sleep(20);
            }
            assertTrue(excluded, "Запланированный heartbeat не исключил мёртвого провайдера");
        } finally {
            scheduler.shutdownNow();
        }
    }

    // ---------- ёмкость ----------

    @Test
    void getRejectsWhenTotalCapacityExhausted() throws Exception {
        // Y = 2, живых провайдеров 2 -> предел 4 активных запроса
        var p0 = new FakeProvider(0);
        var p1 = new FakeProvider(1);
        lb.register(p0);
        lb.register(p1);

        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        p0.onGet = entered;
        p0.releaseGet = release;
        p1.onGet = entered;
        p1.releaseGet = release;

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Integer>> inFlight = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                inFlight.add(pool.submit(lb::get));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "Все 4 запроса должны войти в провайдеры");

            assertThrows(IllegalStateException.class, lb::get,
                    "Пятый запрос при полном лимите должен быть отклонён");

            release.countDown();
            for (Future<Integer> future : inFlight) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        int value = lb.get();
        assertTrue(value == 0 || value == 1, "После завершения висящих запросов LB принимает новые");
    }

    // ---------- исключения из get() ----------

    @Test
    void providerGetExceptionPropagatesAndFreesTheSlot() {
        var p0 = new FakeProvider(0);
        var p1 = new FakeProvider(1);
        lb.register(p0);
        lb.register(p1);
        p0.failNext = new RuntimeException("provider boom");

        assertThrows(RuntimeException.class, lb::get, "Исключение провайдера пробрасывается вызывающему");
        assertEquals(1, lb.get(), "Активный слот освобождён: следующий запрос прошёл");
    }
}
