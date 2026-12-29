package com.task;

import java.time.Duration;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Условие задачи
 * ==============
 *
 * Load Balancer с итеративным приращением требований.
 *
 * <p>Сущности: Provider (поставщик значения) и LoadBalancer (LB) —
 * LB распределяет входящие запросы по зарегистрированным провайдерам
 * и возвращает значение от одного из них. Ядро интерфейса —
 * {@code int get()}.
 *
 * <ol>
 *   <li>Регистрация провайдеров: максимум 10, адрес каждого — уникальный;</li>
 *   <li>random: каждый {@code get()} на LB вызывает {@code get()} провайдера,
 *       выбранного случайным образом;</li>
 *   <li>round robin: провайдеры выбираются последовательно;</li>
 *   <li>ручное исключение / перевключение провайдера; повторное включение
 *       включённого и выключение выключенного эффекта не имеют;</li>
 *   <li>heartbeat: каждые X секунд LB вызывает {@code check()} на каждом
 *       зарегистрированном провайдере и исключает мёртвых из балансировки;</li>
 *   <li>улучшенный heartbeat: исключённый по недоступности провайдер
 *       включается обратно только после 2 последовательных успешных
 *       {@code check()} (любая сбойная проверка обнуляет серию);</li>
 *   <li>каждый провайдер держит до Y параллельных запросов: когда активных
 *       запросов набралось Y × (число живых провайдеров), LB новые запросы
 *       не принимает.</li>
 * </ol>
 *
 * Решение
 * =======
 *
 * <ul>
 *   <li>Состояние провайдера — два независимых флага:
 *       {@code manualEnabled} (ручное переключатель) и {@code healthy}
 *       (здоровье по heartbeat). Провайдер участвует в балансировке,
 *       только когда оба true. Это гарантирует, что heartbeat не «включает»
 *       провайдера, которого кто-то вручную выключил.</li>
 *   <li>Всё состояние под одним локом (synchronized); вызов
 *       {@code provider.get()} — <b>вне</b> лока, медленный провайдер не
 *       блокирует остальные маршрутизации. Проверка лимита Y × живых и
 *       инкремент активного слота атомарны (один критический участок).</li>
 *   <li>Heartbeat: снапшот состояний под локом → {@code check()} <b>без</b>
 *       лока (медленная проверка не держит лок) → применение результатов
 *       под локом. Сбой в {@code check()} (исключение) считается неудачей.</li>
 *   <li>Выбор: random — {@code ThreadLocalRandom}; round robin — курсор по
 *       стабильному списку (LinkedHashMap, порядок регистрации),
 *       {@code floorMod} корректен даже при переполнении счётчика.</li>
 * </ul>
 *
 * <p>Известные нюансы (показать на интервью):
 * <ul>
 *   <li>лимит Y × живых — суммарный, по формуле из ТЗ; при неравномерной
 *       разбивке (особенно random) один провайдер теоретически может
 *       получить больше Y одновременных — жёсткий пер-провайдерный потолок
 *       добавляется в выбор (не выбирать занятых до Y);
 *   <li>heartbeat — scheduleAtFixedRate: если предыдущая проверка не
 *       завершилась, следующая не запускается, а не «догоняет» пачкой;
 *   <li>исключение из {@code provider.get()} пробрасывается вызывающему,
 *       активный слот освобождается в finally (LB не ретраит — в ТЗ
 *       ретраев нет).</li>
 * </ul>
 */
public class LoadBalancer {

    public enum Strategy { RANDOM, ROUND_ROBIN }

    /** Максимум провайдеров по условию задачи. */
    public static final int DEFAULT_MAX_PROVIDERS = 10;

    /** Сколько последовательных успешных check() нужно для возврата в ротацию. */
    static final int RECOVERY_PASSES = 2;

    public interface Provider {
        /** Уникальный адрес провайдера, например "10.0.0.1:8080". */
        String address();

        /** Сам запрос. Может быть медленным — LB вызывает его вне своего лока. */
        int get();

        /** Heartbeat: true — жив. Бросить исключение — тоже считается сбоем. */
        boolean check();
    }

    private final Map<String, ProviderState> providers = new LinkedHashMap<>();
    private final Strategy strategy;
    private final int maxProviders;
    private final int maxParallelPerProvider;
    private final ScheduledExecutorService heartbeatExecutor;
    private final boolean ownsHeartbeatExecutor;
    private int roundRobinCursor;
    private ScheduledFuture<?> heartbeatTask;

    public LoadBalancer(Strategy strategy, int maxParallelPerProvider) {
        this(strategy, DEFAULT_MAX_PROVIDERS, maxParallelPerProvider,
                Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "lb-heartbeat");
                    thread.setDaemon(true);
                    return thread;
                }), true);
    }

    /** Для тестов: свой планировщик, LB его не закрывает. */
    public LoadBalancer(Strategy strategy, int maxProviders, int maxParallelPerProvider,
                        ScheduledExecutorService heartbeatExecutor) {
        this(strategy, maxProviders, maxParallelPerProvider, heartbeatExecutor, false);
    }

    private LoadBalancer(Strategy strategy, int maxProviders, int maxParallelPerProvider,
                         ScheduledExecutorService heartbeatExecutor, boolean ownsHeartbeatExecutor) {
        this.strategy = Objects.requireNonNull(strategy, "strategy");
        if (maxProviders <= 0) {
            throw new IllegalArgumentException("maxProviders must be > 0, got " + maxProviders);
        }
        if (maxParallelPerProvider <= 0) {
            throw new IllegalArgumentException("maxParallelPerProvider must be > 0, got " + maxParallelPerProvider);
        }
        this.maxProviders = maxProviders;
        this.maxParallelPerProvider = maxParallelPerProvider;
        this.heartbeatExecutor = Objects.requireNonNull(heartbeatExecutor, "heartbeatExecutor");
        this.ownsHeartbeatExecutor = ownsHeartbeatExecutor;
    }

    // ---------- регистрация ----------

    public synchronized void register(Provider provider) {
        Objects.requireNonNull(provider, "provider");
        String address = Objects.requireNonNull(provider.address(), "address");
        if (providers.containsKey(address)) {
            throw new IllegalArgumentException("Provider with address " + address + " is already registered");
        }
        if (providers.size() >= maxProviders) {
            throw new IllegalStateException("Provider limit is reached: " + maxProviders);
        }
        providers.put(address, new ProviderState(provider));
    }

    // ---------- ручное включение / выключение ----------

    /**
     * @return true, если состояние реально поменялось; false, если провайдер
     *         неизвестен или уже выключен (повтор не имеет эффекта).
     */
    public synchronized boolean disable(Provider provider) {
        ProviderState state = stateOf(provider);
        if (state == null || !state.manualEnabled) {
            return false;
        }
        state.manualEnabled = false;
        return true;
    }

    /**
     * @return true, если состояние реально поменялось; false, если провайдер
     *         неизвестен или уже включён. Health по heartbeat это не отменяет:
     *         мёртвый провайдер после enable() снова включится только через
     *         два успешных check().
     */
    public synchronized boolean enable(Provider provider) {
        ProviderState state = stateOf(provider);
        if (state == null || state.manualEnabled) {
            return false;
        }
        state.manualEnabled = true;
        return true;
    }

    // ---------- маршрутизация ----------

    public int get() {
        ProviderState chosen;
        synchronized (this) {
            List<ProviderState> available = new ArrayList<>();
            for (ProviderState state : providers.values()) {
                if (state.manualEnabled && state.healthy) {
                    available.add(state);
                }
            }
            if (available.isEmpty()) {
                throw new IllegalStateException("No available providers");
            }
            int totalActive = 0;
            for (ProviderState state : providers.values()) {
                totalActive += state.active;
            }
            int capacity = maxParallelPerProvider * available.size();
            if (totalActive >= capacity) {
                throw new IllegalStateException("Capacity exhausted: " + totalActive + " of " + capacity + " slots are busy");
            }
            ProviderState picked;
            if (strategy == Strategy.ROUND_ROBIN) {
                picked = available.get(Math.floorMod(roundRobinCursor++, available.size()));
            } else {
                picked = available.get(ThreadLocalRandom.current().nextInt(available.size()));
            }
            picked.active++;
            chosen = picked;
        }
        try {
            return chosen.provider.get();
        } finally {
            synchronized (this) {
                chosen.active--;
            }
        }
    }

    // ---------- heartbeat ----------

    public synchronized void startHeartbeat(Duration interval) {
        Objects.requireNonNull(interval, "interval");
        if (interval.isZero() || interval.isNegative()) {
            throw new IllegalArgumentException("interval must be positive");
        }
        if (heartbeatTask != null) {
            throw new IllegalStateException("Heartbeat is already running");
        }
        long intervalMs = interval.toMillis();
        heartbeatTask = heartbeatExecutor.scheduleAtFixedRate(
                this::heartbeatTick, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    public synchronized void stopHeartbeat() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
            heartbeatTask = null;
        }
    }

    /**
     * Один проход heartbeat: check() на каждом зарегистрированном
     * провайдере (включая выключенных вручную) и применение результатов.
     * Публичный, чтобы тесты могли «тикануть» без реального времени.
     */
    public void heartbeatTick() {
        List<ProviderState> snapshot;
        synchronized (this) {
            snapshot = new ArrayList<>(providers.values());
        }
        Map<ProviderState, Boolean> outcomes = new IdentityHashMap<>();
        for (ProviderState state : snapshot) {
            boolean ok;
            try {
                ok = state.provider.check();
            } catch (RuntimeException e) {
                ok = false; // сбой самого check() тоже считается мёртвым
            }
            outcomes.put(state, ok);
        }
        synchronized (this) {
            for (ProviderState state : snapshot) {
                if (!providers.containsValue(state)) {
                    continue; // провайдер исчез (нет unregister — страховка)
                }
                if (outcomes.getOrDefault(state, false)) {
                    if (!state.healthy) {
                        state.consecutivePasses++;
                        if (state.consecutivePasses >= RECOVERY_PASSES) {
                            state.healthy = true;
                            state.consecutivePasses = 0;
                        }
                    }
                } else {
                    state.consecutivePasses = 0;
                    state.healthy = false;
                }
            }
        }
    }

    /** Остановить heartbeat и закрыть свой планировщик (терминальный). */
    public synchronized void close() {
        stopHeartbeat();
        if (ownsHeartbeatExecutor) {
            heartbeatExecutor.shutdownNow();
        }
    }

    // ---------- internals ----------

    private ProviderState stateOf(Provider provider) {
        Objects.requireNonNull(provider, "provider");
        return providers.get(provider.address());
    }

    /** Состояние одного провайдера. Все поля читаются/пишутся под локом LB. */
    private static final class ProviderState {
        final Provider provider;
        final String address;
        int active = 0;            // активные get(), под локом
        boolean manualEnabled = true;
        boolean healthy = true;
        int consecutivePasses = 0; // серия успешных check(), важна при healthy == false

        ProviderState(Provider provider) {
            this.provider = provider;
            this.address = provider.address();
        }
    }

    // ---------- демо ----------

    public static void main(String[] args) {
        var lb = new LoadBalancer(Strategy.ROUND_ROBIN, 2);
        try {
            var p1 = new PrintProvider(1);
            var p2 = new PrintProvider(2);
            var p3 = new PrintProvider(3);
            lb.register(p1);
            lb.register(p2);
            lb.register(p3);

            System.out.println("round robin, 6 запросов: ");
            for (int i = 0; i < 6; i++) {
                System.out.print(lb.get() + " ");
            }
            System.out.println();

            System.out.println("disable(p2)=" + lb.disable(p2) + ", повторный disable(p2)=" + lb.disable(p2));
            System.out.println("4 запроса (p2 вне ротации): ");
            for (int i = 0; i < 4; i++) {
                System.out.print(lb.get() + " ");
            }
            System.out.println();

            p3.alive = false;
            lb.heartbeatTick();
            System.out.println("p3 мёртв, после tick — 4 запроса: ");
            for (int i = 0; i < 4; i++) {
                System.out.print(lb.get() + " ");
            }
            System.out.println();

            p3.alive = true;
            lb.heartbeatTick();
            System.out.println("1-я успешная проверка (p3 ещё вне ротации), 2-я:");
            lb.heartbeatTick();
            System.out.println("p3 вернулся, 6 запросов: ");
            for (int i = 0; i < 6; i++) {
                System.out.print(lb.get() + " ");
            }
            System.out.println();
        } finally {
            lb.close();
        }
    }

    private static final class PrintProvider implements Provider {
        final int id;
        volatile boolean alive = true;

        PrintProvider(int id) {
            this.id = id;
        }

        @Override
        public String address() {
            return "demo-" + id + ":8080";
        }

        @Override
        public int get() {
            return id;
        }

        @Override
        public boolean check() {
            return alive;
        }
    }
}
