package com.task;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Условие задачи
 * ==============
 *
 * Имеется метод, который отправляет запрос в веб-сервис (представлен
 * интерфейсом {@link WebClient}) и должен передать результат вызова в
 * callback consumer. В случае ошибки при вызове клиента нужно вернуть
 * значение по умолчанию. Если же превышен тайм-аут ожидания — нужно тоже
 * вернуть значение по умолчанию.
 *
 * Кандидат может расширять сигнатуру конструктора и использовать
 * вспомогательные классы. Главное — реализовать задачу с помощью
 * стандартной библиотеки Java.
 *
 * Иными словами, callback обязан получить ровно одно из:
 *   - строку, которую вернул {@link WebClient#sendRequest()};
 *   - {@code defaultValue}, если {@code sendRequest()} выбросил
 *     RuntimeException;
 *   - {@code defaultValue}, если запрос не завершился за {@code timeOut}.
 *
 * Решение: pipeline на CompletableFuture.
 *   - supplyAsync(client::sendRequest, executor) — запрос исполняется в
 *     пуле, main/вызывающий поток не блокируется;
 *   - completeOnTimeout(default, ...) — если к дедлайну запрос не
 *     завершился, future завершается дефолтом (таймер, а не ждущая
 *     нить — на время ожидания пул не занят);
 *   - exceptionally(default) — RuntimeException из sendRequest тоже
 *     становится дефолтом;
 *   - thenAcceptAsync(callback, executor) — callback получает ровно
 *     одно значение и вызывается вне потока, сделавшего запрос.
 *
 * Известные ограничения (стоит проговорить вслух):
 *   - тайм-аут не прерывает сам запрос: нить пула занята, пока
 *     sendRequest() не вернётся сам. Клиент, зависший навсегда,
 *     «утонет» пул. Честная версия держит сырой Future из
 *     executor.submit(...) и по дедлайну делает future.cancel(true),
 *     плюс AtomicBoolean, чтобы callback вызвался ровно один раз;
 *   - исключение внутри самого callback теряется молча (уходит в
 *     необслуженную последнюю стадию future);
 *   - если sendRequest() вернул null, callback получит null — в ТЗ
 *     такого кейса нет; при желании заменить exceptionally на
 *     handle((r, e) -> e != null || r == null ? default : r).
 */
public class AsyncWebClient {

    private final WebClient client;
    private final long timeOut;
    private final TimeUnit timeUnit;
    private final ExecutorService executor;

    public AsyncWebClient(WebClient webClient, long timeOut, TimeUnit timeUnit, ExecutorService executor) {
        this.client = webClient;
        this.timeOut = timeOut;
        this.timeUnit = timeUnit;
        this.executor = executor;
    }

    public void getResponseOrDefault(String defaultValue, Consumer<String> resultCallback) {
        CompletableFuture.supplyAsync(client::sendRequest, executor)
                .completeOnTimeout(defaultValue, timeOut, timeUnit)
                .exceptionally(throwable -> defaultValue)
                .thenAcceptAsync(resultCallback, executor);
    }

    public interface WebClient {
        String sendRequest() throws RuntimeException;
    }

    /** Демо: три кейса из ТЗ. */
    public static void main(String[] args) throws Exception {
        var executor = Executors.newCachedThreadPool(runnable -> {
            var thread = new Thread(runnable, "demo-pool");
            thread.setDaemon(true);
            return thread;
        });
        try {
            // 1. обычный ответ
            demo("success",   new AsyncWebClient(() -> "response", 1, TimeUnit.SECONDS, executor));

            // 2. клиент бросил исключение -> default
            demo("exception", new AsyncWebClient(() -> {
                throw new RuntimeException("boom");
            }, 1, TimeUnit.SECONDS, executor));

            // 3. запрос дольше тайм-аута -> default
            demo("timeout",   new AsyncWebClient(() -> {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "too late";
            }, 1, TimeUnit.SECONDS, executor));
        } finally {
            executor.shutdownNow();
        }
    }

    private static void demo(String name, AsyncWebClient client) throws Exception {
        var latch = new CountDownLatch(1);
        client.getResponseOrDefault("default", result -> {
            System.out.println(name + " -> " + result);
            latch.countDown();
        });
        latch.await(5, TimeUnit.SECONDS);
    }
}
