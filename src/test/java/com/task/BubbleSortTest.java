package com.task;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

public class BubbleSortTest {

    @Test
    public void sortEmptyArray() {
        int[] a = {};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{}, a);
    }

    @Test
    public void sortSingleElement() {
        int[] a = {42};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{42}, a);
    }

    @Test
    public void sortTwoElementsAlreadySorted() {
        int[] a = {1, 2};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{1, 2}, a);
    }

    @Test
    public void sortTwoElementsReversed() {
        int[] a = {2, 1};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{1, 2}, a);
    }

    @Test
    public void sortAlreadySortedArray() {
        int[] a = {1, 2, 3, 4, 5};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{1, 2, 3, 4, 5}, a);
    }

    @Test
    public void sortReversedArray() {
        int[] a = {5, 4, 3, 2, 1};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{1, 2, 3, 4, 5}, a);
    }

    @Test
    public void sortArrayWithDuplicates() {
        int[] a = {3, -1, 3, 0, -1, 2};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{-1, -1, 0, 2, 3, 3}, a);
    }

    @Test
    public void sortAllEqualElements() {
        int[] a = {7, 7, 7, 7};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{7, 7, 7, 7}, a);
    }

    @Test
    public void sortArrayWithNegativeNumbers() {
        int[] a = {-5, 10, -1, 0, 100, -99};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{-99, -5, -1, 0, 10, 100}, a);
    }

    @Test
    public void sortArrayWithIntegerBoundaries() {
        int[] a = {Integer.MAX_VALUE, 0, Integer.MIN_VALUE};

        BubbleSort.sort(a);

        assertArrayEquals(new int[]{Integer.MIN_VALUE, 0, Integer.MAX_VALUE}, a);
    }

    @Test
    public void sortsRandomArrays() {
        ThreadLocalRandom random = ThreadLocalRandom.current();

        for (int iter = 0; iter < 100; iter++) {
            int size = random.nextInt(0, 100);
            int[] a = new int[size];
            for (int i = 0; i < size; i++) {
                a[i] = random.nextInt(-1000, 1000);
            }

            int[] expected = a.clone();
            Arrays.sort(expected);

            BubbleSort.sort(a);

            assertArrayEquals(expected, a, "Iteration " + iter);
        }
    }
}
