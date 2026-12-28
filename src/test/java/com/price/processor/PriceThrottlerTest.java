package com.price.processor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class PriceThrottlerTest {

    private PriceThrottler throttler;

    @BeforeEach
    void setUp() {
        throttler = new PriceThrottler();
    }

    @AfterEach
    void tearDown() {
        throttler.shutdown();
    }

    // ---------- helpers ----------

    /** Ждёт условие с таймаутом, возвращает true если условие выполнилось. */
    private static boolean await(Supplier<Boolean> condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.get()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.get();
    }

    /** Собирает все доставленные цены по парам. */
    private static class Recorder implements PriceProcessor {
        final Map<String, List<Double>> deliveries = new ConcurrentHashMap<>();

        @Override
        public void onPrice(String ccyPair, double rate) {
            deliveries.computeIfAbsent(ccyPair, k -> Collections.synchronizedList(new ArrayList<>()))
                    .add(rate);
        }

        @Override
        public void subscribe(PriceProcessor priceProcessor) {
        }

        @Override
        public void unsubscribe(PriceProcessor priceProcessor) {
        }

        int count(String pair) {
            List<Double> list = deliveries.get(pair);
            return list == null ? 0 : list.size();
        }

        Double last(String pair) {
            List<Double> list = deliveries.get(pair);
            return (list == null || list.isEmpty()) ? null : list.get(list.size() - 1);
        }

        /** Доставленные значения по паре должны идти по возрастанию (без «откатов» назад). */
        boolean isMonotonic(String pair) {
            List<Double> list = deliveries.get(pair);
            if (list == null) return true;
            double prev = Double.NEGATIVE_INFINITY;
            synchronized (list) {
                for (double v : list) {
                    if (v < prev) return false;
                    prev = v;
                }
            }
            return true;
        }
    }

    // ---------- тесты ----------

    @Test
    void deliversSingleRarePrice() throws Exception {
        Recorder fast = new Recorder();
        throttler.subscribe(fast);

        // EURRUB "тикает раз в день" — этот единственный тик должен дойти.
        throttler.onPrice("EURRUB", 92.15);

        assertTrue(await(() -> fast.last("EURRUB") != null, 5000),
                "Редкая цена EURRUB не была доставлена");
        assertEquals(92.15, fast.last("EURRUB"));
        assertEquals(1, fast.count("EURRUB"));
    }

    @Test
    void onlyLastPriceIsDeliveredForFastTickingPair() throws Exception {
        Recorder fast = new Recorder();
        throttler.subscribe(fast);

        final int N = 5000;
        for (int i = 1; i <= N; i++) {
            throttler.onPrice("EURUSD", i);
        }

        assertTrue(await(() -> {
            Double last = fast.last("EURUSD");
            return last != null && last == N;
        }, 5000), "Последняя цена быстрой пары не была доставлена");

        // Промежуточные цены могли быть пропущены — это допустимо,
        // но «откатов» к более старым значениям быть не должно.
        assertTrue(fast.isMonotonic("EURUSD"), "Доставлены цены не в хронологическом порядке");
        assertTrue(fast.count("EURUSD") >= 1 && fast.count("EURUSD") <= N);
    }

    @Test
    void coalescesUpdatesWhileSubscriberIsBusy() throws Exception {
        // Подписчик "печатает на бумаге": каждая доставка занимает 40 мс.
        Recorder slow = new Recorder() {
            @Override
            public void onPrice(String ccyPair, double rate) {
                super.onPrice(ccyPair, rate);
                try {
                    Thread.sleep(40);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        throttler.subscribe(slow);

        // Дать подписчику "раскачаться": первая доставка уже в работе.
        throttler.onPrice("EURUSD", 1.0);
        assertTrue(await(() -> slow.count("EURUSD") == 1, 5000), "Первая цена не доставлена");

        // Пока подписчик занят, обрушиваем на него поток обновлений.
        final int N = 100;
        for (int i = 2; i <= N; i++) {
            throttler.onPrice("EURUSD", i);
        }

        // Должно дойти именно последнее значение.
        assertTrue(await(() -> {
            Double last = slow.last("EURUSD");
            return last != null && last == N;
        }, 10000), "После занятости подписчика не доставлена последняя цена");

        // Промежуточные цены пропущены: доставлений сильно меньше, чем тиков.
        assertTrue(slow.count("EURUSD") < N,
                "Ожидалось слияние обновлений, доставлено " + slow.count("EURUSD") + " из " + N);
        assertTrue(slow.isMonotonic("EURUSD"));
    }

    @Test
    void rarePriceNotLostWhileSubscriberIsBlockedOnAnotherPair() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstCall = new AtomicBoolean(false);

        Recorder slow = new Recorder() {
            @Override
            public void onPrice(String ccyPair, double rate) {
                if (firstCall.compareAndSet(false, true)) {
                    blocked.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.onPrice(ccyPair, rate);
            }
        };
        throttler.subscribe(slow);

        // Подписчик занял свой единственный поток, обрабатывая первую цену EURUSD.
        throttler.onPrice("EURUSD", 1.0);
        assertTrue(blocked.await(5, TimeUnit.SECONDS), "Подписчик не перешёл в блокирующую доставку");

        // Пока он "печатает", EURUSD обновляется, а редкая EURRUB тикает всего один раз.
        throttler.onPrice("EURUSD", 2.0);
        throttler.onPrice("EURUSD", 3.0);
        throttler.onPrice("EURRUB", 99.5);

        release.countDown();

        assertTrue(await(() -> slow.last("EURRUB") != null, 5000),
                "Редкий тик EURRUB, пришедший пока подписчик был занят, потерян");
        assertEquals(99.5, slow.last("EURRUB"));

        assertTrue(await(() -> {
            Double last = slow.last("EURUSD");
            return last != null && last == 3.0;
        }, 5000), "Последняя цена EURUSD не доставлена после освобождения подписчика");
    }

    @Test
    void slowSubscriberDoesNotBlockFastSubscribers() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean blocked = new AtomicBoolean(false);

        // Медленный подписчик навсегда (до release) зависает на первой цене.
        PriceProcessor slow = new PriceProcessor() {
            @Override
            public void onPrice(String ccyPair, double rate) {
                if (blocked.compareAndSet(false, true)) {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void subscribe(PriceProcessor priceProcessor) {
            }

            @Override
            public void unsubscribe(PriceProcessor priceProcessor) {
            }
        };
        Recorder fast = new Recorder();
        throttler.subscribe(slow);
        throttler.subscribe(fast);

        throttler.onPrice("EURUSD", 1.0);
        assertTrue(entered.await(5, TimeUnit.SECONDS), "Медленный подписчик не начал первую доставку");

        // Медленный подписчик заблокирован. Быстрый должен получить всё без задержек.
        final int N = 20;
        for (int i = 2; i <= N; i++) {
            throttler.onPrice("EURUSD", i);
        }

        long start = System.currentTimeMillis();
        assertTrue(await(() -> {
            Double last = fast.last("EURUSD");
            return last != null && last == N;
        }, 1000), "Быстрый подписчик задержан медленным");
        long elapsed = System.currentTimeMillis() - start;
        assertTrue(elapsed < 500,
                "Быстрый подписчик доставлен слишком медленно: " + elapsed + " мс");

        release.countDown();
    }

    @Test
    void unsubscribeStopsDelivery() throws Exception {
        Recorder rec = new Recorder();
        throttler.subscribe(rec);

        throttler.onPrice("EURUSD", 1.0);
        assertTrue(await(() -> rec.count("EURUSD") == 1, 5000), "Цена до отписки не доставлена");

        throttler.unsubscribe(rec);

        throttler.onPrice("EURUSD", 2.0);
        throttler.onPrice("EURUSD", 3.0);
        Thread.sleep(300);

        assertEquals(1, rec.count("EURUSD"), "После отписки подписчик продолжает получать цены");
    }

    @Test
    void resubscribeAfterUnsubscribeWorks() throws Exception {
        Recorder rec = new Recorder();
        throttler.subscribe(rec);
        throttler.onPrice("EURUSD", 1.0);
        assertTrue(await(() -> rec.count("EURUSD") == 1, 5000));
        throttler.unsubscribe(rec);
        Thread.sleep(100);

        // Повторная подписка — новые цены снова приходят.
        throttler.subscribe(rec);
        throttler.onPrice("EURRUB", 95.0);

        assertTrue(await(() -> rec.last("EURRUB") != null, 5000),
                "После повторной подписки цены не доставляются");
        assertEquals(95.0, rec.last("EURRUB"));
    }

    @Test
    void multipleSubscribersEachGetLastPrice() throws Exception {
        Recorder fast = new Recorder();
        Recorder medium = new Recorder() {
            @Override
            public void onPrice(String ccyPair, double rate) {
                super.onPrice(ccyPair, rate);
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        throttler.subscribe(fast);
        throttler.subscribe(medium);

        final int N = 50;
        for (int i = 1; i <= N; i++) {
            throttler.onPrice("USDJPY", i);
        }

        assertTrue(await(() -> {
            Double f = fast.last("USDJPY");
            Double m = medium.last("USDJPY");
            return f != null && f == N && m != null && m == N;
        }, 10000), "Не все подписчики получили последнюю цену");

        assertTrue(fast.isMonotonic("USDJPY"));
        assertTrue(medium.isMonotonic("USDJPY"));
        // Медленный подписчик получил меньше доставлений, чем быстрая пара успела тикнуть.
        assertTrue(medium.count("USDJPY") <= N);
    }

    @Test
    void subscribeEnforcesSubscriberLimit() {
        Recorder first = new Recorder();
        throttler.subscribe(first);
        for (int i = 1; i < PriceThrottler.MAX_SUBSCRIBERS; i++) {
            throttler.subscribe(new Recorder());
        }

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> throttler.subscribe(new Recorder()));
        assertTrue(e.getMessage().contains("200"), "Неожиданное сообщение об ошибке: " + e.getMessage());

        // Повторная подписка уже зарегистрированного слушателя допустима даже на лимите.
        assertDoesNotThrow(() -> throttler.subscribe(first));
    }

    @Test
    void concurrentProducersDoNotLoseLastPricePerPair() throws Exception {
        Recorder rec = new Recorder();
        throttler.subscribe(rec);

        String[] pairs = {"EURUSD", "EURRUB", "USDJPY", "GBPAUD"};
        final int N = 2500;
        Thread[] threads = new Thread[pairs.length];
        for (int p = 0; p < pairs.length; p++) {
            final String pair = pairs[p];
            threads[p] = new Thread(() -> {
                for (int i = 1; i <= N; i++) {
                    throttler.onPrice(pair, i);
                }
            });
        }
        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join(30000);

        for (String pair : pairs) {
            assertTrue(await(() -> {
                Double last = rec.last(pair);
                return last != null && last == N;
            }, 10000), "Потеряна последняя цена для " + pair + ": got " + rec.last(pair));
            assertTrue(rec.isMonotonic(pair), "Нарушен порядок цен для " + pair);
        }
    }
}
