package com.task;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutionException;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Условие задачи
 * ==============
 *
 * 6.3 Неблокирующий Retry с интервалом и лимитом на количество неудачных попыток.
 * Два варианта: с синхронной операцией и асинхронной.
 *
 * Реализовать:
 *   - runSyncWithRetries(Callable&lt;T&gt; syncCall, int retryAttempts,
 *       long retryIntervalMs, Predicate&lt;Throwable&gt; isTransientError)
 *   - runAsyncWithRetries(Supplier&lt;CompletableFuture&lt;T&gt;&gt; asyncCall,
 *       int retryAttempts, long retryIntervalMs, Predicate&lt;Throwable&gt; isTransientError)
 *
 * retryAttempts — макс. число ПОВТОРНЫХ попыток (неотрицательное):
 * retryAttempts = 2 означает не более 3 попыток всего.
 * retryIntervalMs — пауза МЕЖДУ попытками, нитки во время паузы не блокируются.
 * isTransientError — предикат: повторять попытку только для «временных» ошибок;
 * в отсутствие предиката все ошибки считаются фатальными (повторов нет).
 * Методы не блокируются и сразу возвращают CompletableFuture; диспетчер
 * (исполнитель) задаётся через конструктор — сигнатура разрешена к расширению.
 *
 * Решение
 * =======
 *
 * Один общий цикл повторов, общий для обоих вариантов:
 *   - «одна попытка» — фабрика, возвращающая CompletableFuture;
 *     синхронная операция — частный случай: Callable исполняется на worker,
 *     а её результат кладётся в future;
 *   - первая попытка стартует сразу, каждая следующая — через
 *     scheduler.schedule(..., retryIntervalMs): ожидание занимает ноль ниток;
 *   - на неудаче future «пересобирается» в handle: либо возвращается
 *     future следующей попытки (CompletableFuture распрямляет его, т.е.
 *     конечный future достанет результат/ошибку финальной попытки),
 *     либо стадия завершается ошибкой (рекурсия заканчивается).
 * Глубина рекурсии ограничена retryAttempts, все нити только исполняют
 * сам вызов или планировщик будит следующую попытку — блокировок нет.
 *
 * Ограничения (показать на интервью):
 *   - отмена возвращённого future останавливает ожидание результата, но
 *     запущенную попытку не прерывает (как и в любом CF);
 *   - если worker/scheduler закрываются во время повторов, следующая
 *     попытка завершается RejectedExecutionException.
 */
public class NonBlockingRetry {

    private final ExecutorService worker;
    private final ScheduledExecutorService scheduler;

    public NonBlockingRetry(ExecutorService worker, ScheduledExecutorService scheduler) {
        this.worker = Objects.requireNonNull(worker, "worker");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    /** Без предиката все ошибки фатальны — повторов не будет. */
    public <T> CompletableFuture<T> runSyncWithRetries(Callable<T> syncCall, int retryAttempts, long retryIntervalMs) {
        return runSyncWithRetries(syncCall, retryAttempts, retryIntervalMs, error -> false);
    }

    /** Без предиката все ошибки фатальны — повторов не будет. */
    public <T> CompletableFuture<T> runAsyncWithRetries(Supplier<CompletableFuture<T>> asyncCall,
                                                        int retryAttempts, long retryIntervalMs) {
        return runAsyncWithRetries(asyncCall, retryAttempts, retryIntervalMs, error -> false);
    }

    public <T> CompletableFuture<T> runSyncWithRetries(Callable<T> syncCall, int retryAttempts,
                                                       long retryIntervalMs, Predicate<Throwable> isTransientError) {
        validate(retryAttempts, retryIntervalMs);
        Objects.requireNonNull(syncCall, "syncCall");
        // синхронная операция = асинхронная, у которой future рождаем сами, на worker
        return withRetries(() -> runOnWorker(syncCall), retryAttempts, retryIntervalMs, isTransientError);
    }

    public <T> CompletableFuture<T> runAsyncWithRetries(Supplier<CompletableFuture<T>> asyncCall,
                                                        int retryAttempts, long retryIntervalMs,
                                                        Predicate<Throwable> isTransientError) {
        validate(retryAttempts, retryIntervalMs);
        Objects.requireNonNull(asyncCall, "asyncCall");
        return withRetries(asyncCall, retryAttempts, retryIntervalMs, isTransientError);
    }

    /** Одна попытка синхронного вызова: исполняется на worker, результат — в future. */
    private <T> CompletableFuture<T> runOnWorker(Callable<T> call) {
        CompletableFuture<T> attempt = new CompletableFuture<>();
        try {
            worker.execute(() -> {
                try {
                    attempt.complete(call.call());
                } catch (Throwable t) {
                    attempt.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException rejected) {
            attempt.completeExceptionally(rejected);
        }
        return attempt;
    }

    private void validate(int retryAttempts, long retryIntervalMs) {
        if (retryAttempts < 0) {
            throw new IllegalArgumentException("retryAttempts must be >= 0, got " + retryAttempts);
        }
        if (retryIntervalMs < 0) {
            throw new IllegalArgumentException("retryIntervalMs must be >= 0, got " + retryIntervalMs);
        }
    }

    /**
     * Цикл повторов. attemptFactory — «одна попытка»; первая — сразу
     * (delayed == false), остальные — через retryIntervalMs на scheduler.
     */
    private <T> CompletableFuture<T> withRetries(Supplier<CompletableFuture<T>> attemptFactory,
                                                 int retriesLeft, long retryIntervalMs,
                                                 Predicate<Throwable> isTransientError) {
        Predicate<Throwable> transientCheck = isTransientError != null ? isTransientError : error -> false;
        return withRetries(attemptFactory, retriesLeft, retryIntervalMs, transientCheck, false);
    }

    private <T> CompletableFuture<T> withRetries(Supplier<CompletableFuture<T>> attemptFactory,
                                                 int retriesLeft, long retryIntervalMs,
                                                 Predicate<Throwable> transientCheck, boolean delayed) {
        CompletableFuture<T> attempt = new CompletableFuture<>();
        Runnable start = () -> {
            try {
                attemptFactory.get().whenComplete((value, failure) -> {
                    if (failure == null) {
                        attempt.complete(value);
                    } else {
                        attempt.completeExceptionally(failure);
                    }
                });
            } catch (Throwable t) {
                attempt.completeExceptionally(t);
            }
        };
        if (delayed) {
            try {
                scheduler.schedule(start, retryIntervalMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException rejected) {
                attempt.completeExceptionally(rejected);
            }
        } else {
            // не блокируем: фабрика синхронного варианта только подаёт задачу
            // на worker, асинхронный — возвращает future сразу
            start.run();
        }

        if (retriesLeft == 0) {
            return attempt;
        }
        // handle возвращает CompletableFuture<T> во всех ветках, thenCompose
        // «распаковывает» один уровень вложенности
        return attempt
                .<CompletableFuture<T>>handle((value, failure) -> {
                    if (failure == null) {
                        return CompletableFuture.completedFuture(value);
                    }
                    Throwable cause = rootCause(failure);
                    if (transientCheck.test(cause)) {
                        return withRetries(attemptFactory, retriesLeft - 1, retryIntervalMs, transientCheck, true);
                    }
                    CompletableFuture<T> failed = new CompletableFuture<>();
                    failed.completeExceptionally(cause);
                    return failed;
                })
                .thenCompose(f -> f);
    }

    /** Слои CompletionException отслаиваем, чтобы предикат видел исходную ошибку операции. */
    private static Throwable rootCause(Throwable t) {
        Throwable cause = t;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    /** Демо: по одному кейсу на каждое правило. */
    public static void main(String[] args) throws Exception {
        ExecutorService worker = Executors.newCachedThreadPool(daemon("worker"));
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(daemon("scheduler"));
        NonBlockingRetry retry = new NonBlockingRetry(worker, scheduler);
        try {
            // 1) временная ошибка два раза, третья попытка успешна
            AtomicInteger syncCalls = new AtomicInteger();
            CompletableFuture<String> ok = retry.runSyncWithRetries(() -> {
                int n = syncCalls.incrementAndGet();
                if (n <= 2) {
                    throw new RuntimeException("transient #" + n);
                }
                return "success after " + n + " attempts";
            }, 3, 200, error -> String.valueOf(error.getMessage()).startsWith("transient"));
            System.out.println("1) " + ok.get(5, TimeUnit.SECONDS));

            // 2) всегда временная ошибка, retryAttempts = 2 -> всего 3 попытки
            AtomicInteger always = new AtomicInteger();
            try {
                retry.runSyncWithRetries(() -> {
                    throw new RuntimeException("transient #" + always.incrementAndGet());
                }, 2, 100, error -> String.valueOf(error.getMessage()).startsWith("transient"))
                        .get(5, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                System.out.println("2) " + e.getCause().getMessage() + " (после " + always.get() + " попыток)");
            }

            // 3) фатальная ошибка -> без повторов
            AtomicInteger fatal = new AtomicInteger();
            try {
                retry.runSyncWithRetries(() -> {
                    throw new IllegalStateException("fatal #" + fatal.incrementAndGet());
                }, 3, 100, error -> false).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                System.out.println("3) " + e.getCause().getMessage() + " (попыток: " + fatal.get() + ")");
            }

            // 4) асинхронный вариант: future первого вызова завершается временной ошибкой
            AtomicInteger asyncCalls = new AtomicInteger();
            CompletableFuture<String> async = retry.runAsyncWithRetries(() -> {
                int n = asyncCalls.incrementAndGet();
                CompletableFuture<String> cf = new CompletableFuture<>();
                if (n == 1) {
                    cf.completeExceptionally(new RuntimeException("transient async #" + n));
                } else {
                    cf.complete("async ok after " + n + " attempts");
                }
                return cf;
            }, 2, 150, error -> String.valueOf(error.getMessage()).contains("transient"));
            System.out.println("4) " + async.get(5, TimeUnit.SECONDS));

            // 5) без предиката -> все ошибки фатальны
            AtomicInteger noPred = new AtomicInteger();
            try {
                retry.runSyncWithRetries(() -> {
                    throw new RuntimeException("boom #" + noPred.incrementAndGet());
                }, 5, 50).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                System.out.println("5) " + e.getCause().getMessage() + " (попыток: " + noPred.get() + ")");
            }

            // 6) интервал соблюдается: 2 повтора x 300 мс -> не меньше 600 мс
            long start = System.nanoTime();
            try {
                retry.runSyncWithRetries(() -> {
                    throw new RuntimeException("transient");
                }, 2, 300, error -> true).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException ignored) {
                // ожидаемо
            }
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            System.out.println("6) прошло " + elapsedMs + " мс (ожидаем >= 600)");
        } finally {
            worker.shutdownNow();
            scheduler.shutdownNow();
        }
    }

    private static ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }
}
