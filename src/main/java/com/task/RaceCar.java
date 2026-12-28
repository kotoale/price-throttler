package com.task;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * LeetCode 776 — Race Car.
 *
 * Машина стартует в позиции 0 со скоростью +1. Команды:
 *   A — сместиться на speed в направлении скорости, затем speed *= 2;
 *   R — направление меняется, скорость становится -1 (если была > 0)
 *       или +1 (если была < 0), позиция не меняется.
 *
 * Ответ — минимальное число команд, чтобы оказаться в target.
 * Ищется кратчайший путь в графе состояний (position, speed),
 * где каждое ребро стоит ровно одну команду — это ровно то, что
 * делает BFS по уровням.
 */
public class RaceCar {

    private static final class State {
        final int position;
        final int speed;

        State(int position, int speed) {
            this.position = position;
            this.speed = speed;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof State)) {
                return false;
            }
            State that = (State) o;
            return position == that.position && speed == that.speed;
        }

        @Override
        public int hashCode() {
            return 31 * position + speed;
        }
    }

    public static int raceCar(int target) {
        Deque<State> queue = new ArrayDeque<>();
        Set<State> visited = new HashSet<>();

        var start = new State(0, 1);
        queue.add(start);
        visited.add(start);
        int instructions = 0;
        while (!queue.isEmpty()) {
            int size = queue.size();
            for (int i = 0; i < size; i++) {
                State node = queue.poll();
                int position = node.position;
                int speed = node.speed;

                // дошли до цели — вернём счётчик команд
                if (position == target) {
                    return instructions;
                }

                // два варианта хода:
                // ускорение
                helper(queue, target, visited, speed * 2, position + speed);

                // разворот
                helper(queue, target, visited, speed > 0 ? -1 : 1, position);
            }

            // шаг в следующий уровень
            instructions++;
        }
        return -1;
    }

    private static void helper(Deque<State> queue, int target, Set<State> visited,
                               int speed, int position) {
        var node = new State(position, speed);

        // из позиции 0 разворот смысла не имеет — он лишь увеличивает
        // число команд, поэтому рассматриваем позиции >= 0

        // за target можно вылететь — развернёмся и вернёмся
        if (position >= 0 && position <= 2 * target && !visited.contains(node)) {
            visited.add(node);
            queue.add(node);
        }
    }

    public static void main(String[] args) {
        System.out.println("target  3    -> " + raceCar(3));    // 2, "AA"
        System.out.println("target  6    -> " + raceCar(6));    // 5, "AAARA"
        System.out.println("target  10000 -> " + raceCar(10_000));
    }
}
