package com.task;

import java.util.Arrays;
import java.util.List;

public class NodeList {

    public static final class Node<T> {
        Node<T> next;
        T value;

        public Node(T value) {
            this.value = value;
        }

        @Override
        public String toString() {
            StringBuilder res = new StringBuilder(value.toString());

            var nextNode = next;

            while (nextNode != null) {
                res.append(" -> ").append(nextNode.value.toString());
                nextNode = nextNode.next;
            }
            return res.toString();
        }

        public static <T> Node<T> createFromList(List<T> elements) {
            Node<T> head = new Node<>(null);
            Node<T> last = head;
            for (T e : elements) {
                last.next = new Node<>(e);
                last = last.next;
            }
            return head.next;
        }

        public Node<T> reverse() {
            Node<T> prev = null;
            var current = this;

            while (current != null) {
                Node<T> nextNode = current.next;
                current.next = prev;
                prev = current;
                current = nextNode;
            }
            return prev;
        }

        public Node<T> reverseRecursive() {
            if (next == null) {
                return this;
            }
            Node<T> newHead = next.reverseRecursive();
            next.next = this;
            next = null; // обязательно, иначе будет цикл
            return newHead;
        }
    }

    public static void main(String[] args) {
        var nodeList1 = Node.createFromList(Arrays.asList(1, 4, 5, 2, 3));

        System.out.println(nodeList1);
        Node<Integer> reverse = nodeList1.reverse();
        System.out.println(reverse);
        System.out.println(reverse.reverseRecursive());
    }
}
