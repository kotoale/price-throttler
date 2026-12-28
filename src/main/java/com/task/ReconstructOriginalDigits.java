package com.task;

public class ReconstructOriginalDigits {
    //    zero
    //    one
    //    two
    //    three
    //    four
    //    five
    //    six
    //    seven
    //    eight
    //    nine

    public static String originalDigits(String s) {
        // строим таблицу частот букв
        int[] letterCount = new int[26];
        for (int i = 0; i < s.length(); i++) {
            letterCount[s.charAt(i) - 'a']++;
        }

        // строим таблицу частот цифр
        int[] out = new int[10];
        // буква "z" встречается только в "zero"
        out[0] = count(letterCount, 'z');
        // буква "w" встречается только в "two"
        out[2] = count(letterCount, 'w');
        // буква "u" встречается только в "four"
        out[4] = count(letterCount, 'u');
        // буква "x" встречается только в "six"
        out[6] = count(letterCount, 'x');
        // буква "g" встречается только в "eight"
        out[8] = count(letterCount, 'g');

        // буква "h" встречается только в "three" и "eight"
        out[3] = count(letterCount, 'h') - out[8];
        // буква "f" встречается только в "five" и "four"
        out[5] = count(letterCount, 'f') - out[4];
        // буква "s" встречается только в "seven" и "six"
        out[7] = count(letterCount, 's') - out[6];

        // буква "i" встречается в "nine", "five", "six" и "eight"
        out[9] = count(letterCount, 'i') - out[5] - out[6] - out[8];
        // буква "n" встречается в "one", "nine" (дважды) и "seven"
        out[1] = count(letterCount, 'n') - out[7] - 2 * out[9];

        // собираем результирующую строку
        StringBuilder output = new StringBuilder();
        for (int i = 0; i <= 9; i++) {
            for (int j = 0; j < out[i]; j++) {
                output.append(i);
            }
        }
        return output.toString();
    }

    private static int count(int[] letterCount, char c) {
        return letterCount[c - 'a'];
    }

    public static void main(String[] args) {
        System.out.println(originalDigits("owoztneoer"));        // 012
        System.out.println(originalDigits("owoztneoerthree"));   // 0123
        System.out.println(originalDigits("fviefuro"));          // 45
        System.out.println(originalDigits("fivefive"));          // 55
        System.out.println(originalDigits("threesevennine"));    // 379
        System.out.println(originalDigits(""));                  // пусто
    }
}
