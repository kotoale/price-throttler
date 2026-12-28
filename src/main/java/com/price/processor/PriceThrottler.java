package com.price.processor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * PriceThrottler решает проблему «медленных потребителей».
 *
 * <p>Как это устроено:
 * <ul>
 *   <li>У каждого подписчика есть свой <b>однопоточный</b>
 *       {@link ExecutorService}. Медленный onPrice (30 минут «печати») блокирует
 *       только очередь этого подписчика и не влияет на остальных
 *       (требование 9), колбэки в одного подписчика всегда сериализованы.</li>
 *   <li>Для каждой валютной пары у подписчика один «слот» —
 *       {@link AtomicReference}, где <b>не-null значение = доставка уже
 *       запланирована или в работе</b>. Новый тик просто перезаписывает
 *       значение (CAS getAndSet), отдельная задача не создаётся, поэтому
 *       доставляется только последняя цена (требование 5). Это lock-free:
 *       ни мониторов, ни отдельного набора inFlight не нужно.</li>
 *   <li>Задача при выполнении читает значение, передаёт его подписчику и
 *       сбрасывает слот через CAS. Если CAS провалился (в процессе доставки
 *       пришла новая цена) — задача отправляет себя в очередь ещё раз.
 *       Поэтому редко тикающие пары (EURRUB раз в день) не теряются, а
 *       частые (EURUSD 100 раз/с) сливаются (требования 5–8). Заранее ничего
 *       о частоте пар и скорости подписчиков знать не нужно.</li>
 * </ul>
 *
 * <p>Класс потокобезопасен: onPrice может вызываться из разных потоков.
 */
public class PriceThrottler implements PriceProcessor {

    /** Ограничение из условия задачи: до 200 подписчиков. */
    public static final int MAX_SUBSCRIBERS = 200;

    private final Map<PriceProcessor, SubscriberState> subscribers = new ConcurrentHashMap<>();

    @Override
    public void onPrice(String ccyPair, double rate) {
        for (SubscriberState state : subscribers.values()) {
            state.offer(ccyPair, rate);
        }
    }

    @Override
    public void subscribe(PriceProcessor priceProcessor) {
        subscribers.compute(priceProcessor, (listener, old) -> {
            if (old == null && subscribers.size() >= MAX_SUBSCRIBERS) {
                throw new IllegalStateException(
                        "Can't subscribe one more processor. The processors limit is reached: " + MAX_SUBSCRIBERS);
            }
            // Повторная подписка того же слушателя создаёт чистое состояние,
            // старое глушится.
            if (old != null) {
                old.cancel();
            }
            return new SubscriberState(listener);
        });
    }

    @Override
    public void unsubscribe(PriceProcessor priceProcessor) {
        SubscriberState removed = subscribers.remove(priceProcessor);
        if (removed != null) {
            removed.cancel();
        }
    }

    /**
     * Закрыть все воркеры (полезно для тестов и аккуратного завершения приложения).
     */
    public void shutdown() {
        subscribers.values().forEach(SubscriberState::cancel);
    }

    /**
     * Состояние доставки для одного подписчика: собственный однопоточный
     * воркер + по одной «слоту» (AtomicReference) на валютную пару.
     */
    private static final class SubscriberState {

        private final PriceProcessor listener;
        private final ExecutorService executor;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        /** ccyPair -> слот: не-null значение = последняя ждущая цена, доставка запланирована. */
        private final Map<String, AtomicReference<Double>> slots = new ConcurrentHashMap<>();

        SubscriberState(PriceProcessor listener) {
            this.listener = listener;
            this.executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "price-subscriber");
                t.setDaemon(true);
                return t;
            });
        }

        /**
         * Принять цену: перезаписать слот пары и, если доставка ещё не
         * запланирована (слот был пуст), поставить задачу в очередь подписчика.
         */
        void offer(String ccyPair, double rate) {
            if (cancelled.get()) {
                return;
            }
            AtomicReference<Double> slot = slots.computeIfAbsent(ccyPair, k -> new AtomicReference<>());
            if (slot.getAndSet(rate) == null) {
                submitDrain(ccyPair, slot);
            }
        }

        private void submitDrain(String ccyPair, AtomicReference<Double> slot) {
            try {
                executor.execute(() -> drain(ccyPair, slot));
            } catch (RejectedExecutionException e) {
                // Подписчика отписали прямо сейчас — состояние уже мёртвое,
                // доставлять некуда.
            }
        }

        /**
         * Доставить последнее ожидаемое значение по паре подписчику и
         * «закрыть» слот. Если в процессе доставки пришла новая цена (CAS
         * сброса провалился) — отправить себя в очередь ещё раз.
         */
        private void drain(String ccyPair, AtomicReference<Double> slot) {
            Double value = slot.get();
            if (value == null || cancelled.get()) {
                return;
            }
            listener.onPrice(ccyPair, value);
            if (!slot.compareAndSet(value, null) && !cancelled.get()) {
                submitDrain(ccyPair, slot);
            }
        }

        void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                executor.shutdownNow();
            }
        }
    }
}
