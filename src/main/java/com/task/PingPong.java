package com.task;

import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public class PingPong {

    private final int statesCount;
    private final Lock lock = new ReentrantLock();
    private final List<Condition> conditions;
    private int lastPrinted;

    public PingPong(int statesCount) {
        this.statesCount = statesCount;
        conditions = IntStream.range(0, statesCount).mapToObj(i -> lock.newCondition()).collect(Collectors.toList());
    }

    private int getNextValue() {
        return (lastPrinted % statesCount) + 1;
    }

    public void print(int value) {
        if (value < 1 || value > statesCount) {
            throw new IllegalArgumentException("value out of range: " + value);
        }
        lock.lock();
        try {
            while (getNextValue() != value) {
                conditions.get(value - 1).await();
            }
            System.out.println(Thread.currentThread().getName() + " PING " + value);
            lastPrinted = value;
            conditions.get(getNextValue() - 1).signalAll();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    public static void main(String[] args) throws InterruptedException {
        var pingPong = new PingPong(4);

        // Кол-во «слотов» у каждого состояния должно совпадать:
        // каждый цикл 1->2->3->4 отдаёт ровно по одному слоту на состояние.
        Thread[] threads = {
                spawn(pingPong, 1, 1, "thread1"),
                spawn(pingPong, 1, 1, "thread2"),
                spawn(pingPong, 2, 3, "thread3"),
                spawn(pingPong, 1, 1, "thread4"),
                spawn(pingPong, 4, 3, "thread5"),
                spawn(pingPong, 3, 3, "thread6"),
        };

        for (Thread thread : threads) {
            thread.join();
        }
    }

    private static Thread spawn(PingPong pingPong, int value, int rounds, String name) {
        var thread = new Thread(() -> {
            for (int i = 0; i < rounds; i++) {
                pingPong.print(value);
            }
        }, name);
        thread.start();
        return thread;
    }


}
