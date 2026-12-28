package com.task;

/**
 * LeetCode 1567 — Maximum Length of Subarray With Positive Product.
 *
 * DP по «хвостам»: fpos[i] / fneg[i] — длина самого длинного подмассива,
 * заканчивающегося в nums[i-1], с положительным / отрицательным произведением.
 */
public class MaxPositiveProductSubarray {

    public static int getMaxLen(int[] nums) {
        int len = nums.length;
        int max = 0;
        int[] fneg = new int[len + 1]; // длина длиннейшего хвоста с отрицательным произведением
        int[] fpos = new int[len + 1]; // длина длиннейшего хвоста с положительным произведением

        for (int i = 1; i <= len; i++) {
            if (nums[i - 1] > 0) {
                // положительное: оба хвоста достраиваются,
                // отрицательный — только если уже существовал (одно положительное число минус не даст)
                fpos[i] = fpos[i - 1] + 1;
                fneg[i] = fneg[i - 1] > 0 ? fneg[i - 1] + 1 : 0;
            } else if (nums[i - 1] < 0) {
                // отрицательное: знаки переливаются.
                // +1 к fpos[i-1] работает и как «достроить», и как «начать новый хвост»
                // (fpos[i-1] == 0 => fneg[i] == 1 — подмассив из одного текущего элемента)
                fpos[i] = fneg[i - 1] > 0 ? fneg[i - 1] + 1 : 0;
                fneg[i] = fpos[i - 1] + 1;
            } else {
                // нуль — стена: подмассивы не могут его содержать, оба хвоста сбрасываются
                fpos[i] = 0;
                fneg[i] = 0;
            }
            max = Math.max(fpos[i], max);
        }
        return max;
    }

    public static void main(String[] args) {
        System.out.println(getMaxLen(new int[]{1, -2, 3, 4}));  // 2
        System.out.println(getMaxLen(new int[]{0, -1, 2, 3}));  // 2
        System.out.println(getMaxLen(new int[]{-1, -2, -3}));   // 2
        System.out.println(getMaxLen(new int[]{0}));             // 0
        System.out.println(getMaxLen(new int[]{5, 6, 7}));       // 3
    }
}
