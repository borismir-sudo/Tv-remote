package com.boris.tvremote;

import java.util.ArrayList;
import java.util.List;

/**
 * USB/Bluetooth HID key codes and character → key mapping for the computer's two keyboard layouts:
 * US English and Russian (ЙЦУКЕН, as in Windows). No Android dependencies (unit-testable).
 */
public final class HidKeys {
    private HidKeys() { }

    public static final int MOD_CTRL = 0x01, MOD_SHIFT = 0x02, MOD_ALT = 0x04, MOD_WIN = 0x08;

    public static final int ENTER = 0x28, ESC = 0x29, BACKSPACE = 0x2A, TAB = 0x2B, SPACE = 0x2C,
            HOME = 0x4A, PAGE_UP = 0x4B, DELETE = 0x4C, END = 0x4D, PAGE_DOWN = 0x4E,
            RIGHT = 0x4F, LEFT = 0x50, DOWN = 0x51, UP = 0x52, F5 = 0x3E, F11 = 0x44;

    // Consumer-control (media) usages
    public static final int CC_PLAY_PAUSE = 0xCD, CC_NEXT = 0xB5, CC_PREV = 0xB6,
            CC_MUTE = 0xE2, CC_VOL_UP = 0xE9, CC_VOL_DOWN = 0xEA;

    /** Marker in {@link #plan}: switch the computer's keyboard layout (Win+Space). */
    public static final int[] SWITCH_LAYOUT = {-1, -1};

    // Russian letters in the order of the US keys they sit on.
    private static final String RU_LOWER = "йцукенгшщзхъфывапролджэячсмитьбюё";
    private static final String US_KEYS = "qwertyuiop[]asdfghjkl;'zxcvbnm,.`";
    private static final String US_SHIFT_DIGITS = "!@#$%^&*()";
    private static final String RU_SHIFT_DIGITS = "!\"№;%:?*()";

    private static int[] k(int mods, int code) { return new int[]{mods, code}; }

    /** {modifiers, keycode} that types c when the computer uses the given layout, or null. */
    public static int[] map(char c, boolean ru) { return ru ? ru(c) : us(c); }

    /** Can c be typed in at least one of the two layouts? */
    public static boolean typeable(char c) { return us(c) != null || ru(c) != null; }

    static int[] us(char c) {
        if (c >= 'a' && c <= 'z') return k(0, 0x04 + (c - 'a'));
        if (c >= 'A' && c <= 'Z') return k(MOD_SHIFT, 0x04 + (c - 'A'));
        if (c >= '1' && c <= '9') return k(0, 0x1E + (c - '1'));
        if (c == '0') return k(0, 0x27);
        int i = US_SHIFT_DIGITS.indexOf(c);
        if (i >= 0) return k(MOD_SHIFT, 0x1E + i);
        switch (c) {
            case ' ': return k(0, SPACE);
            case '\n': return k(0, ENTER);
            case '\t': return k(0, TAB);
            case '-': return k(0, 0x2D);
            case '_': return k(MOD_SHIFT, 0x2D);
            case '=': return k(0, 0x2E);
            case '+': return k(MOD_SHIFT, 0x2E);
            case '[': return k(0, 0x2F);
            case '{': return k(MOD_SHIFT, 0x2F);
            case ']': return k(0, 0x30);
            case '}': return k(MOD_SHIFT, 0x30);
            case '\\': return k(0, 0x31);
            case '|': return k(MOD_SHIFT, 0x31);
            case ';': return k(0, 0x33);
            case ':': return k(MOD_SHIFT, 0x33);
            case '\'': return k(0, 0x34);
            case '"': return k(MOD_SHIFT, 0x34);
            case '`': return k(0, 0x35);
            case '~': return k(MOD_SHIFT, 0x35);
            case ',': return k(0, 0x36);
            case '<': return k(MOD_SHIFT, 0x36);
            case '.': return k(0, 0x37);
            case '>': return k(MOD_SHIFT, 0x37);
            case '/': return k(0, 0x38);
            case '?': return k(MOD_SHIFT, 0x38);
            default: return null;
        }
    }

    static int[] ru(char c) {
        char lower = Character.toLowerCase(c);
        int li = RU_LOWER.indexOf(lower);
        if (li >= 0) {
            int[] base = us(US_KEYS.charAt(li));
            return k(c != lower ? MOD_SHIFT : 0, base[1]);
        }
        if (c >= '1' && c <= '9') return k(0, 0x1E + (c - '1'));
        if (c == '0') return k(0, 0x27);
        int i = RU_SHIFT_DIGITS.indexOf(c);
        if (i >= 0) return k(MOD_SHIFT, 0x1E + i);
        switch (c) {
            case ' ': return k(0, SPACE);
            case '\n': return k(0, ENTER);
            case '\t': return k(0, TAB);
            case '-': return k(0, 0x2D);
            case '_': return k(MOD_SHIFT, 0x2D);
            case '=': return k(0, 0x2E);
            case '+': return k(MOD_SHIFT, 0x2E);
            case '\\': return k(0, 0x31);
            case '/': return k(MOD_SHIFT, 0x31);
            case '.': return k(0, 0x38);
            case ',': return k(MOD_SHIFT, 0x38);
            default: return null;
        }
    }

    /**
     * Key taps that type s, starting with the computer in layout ru[0]. Inserts {@link #SWITCH_LAYOUT}
     * when the next character exists only in the other layout; ru[0] is updated to the final layout.
     * Characters no layout can type (emoji…) are skipped.
     */
    public static List<int[]> plan(String s, boolean[] ru) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int[] key = map(c, ru[0]);
            if (key == null) {
                int[] other = map(c, !ru[0]);
                if (other == null) continue;
                out.add(SWITCH_LAYOUT);
                ru[0] = !ru[0];
                key = other;
            }
            out.add(key);
        }
        return out;
    }

    /** What to send so the computer's text goes from what was typed before to now: backspaces, then new text. */
    public static final class Diff {
        public final int backspaces;
        public final String add;
        Diff(int backspaces, String add) { this.backspaces = backspaces; this.add = add; }
    }

    public static Diff diff(String before, String now) {
        int common = 0, max = Math.min(before.length(), now.length());
        while (common < max && before.charAt(common) == now.charAt(common)) common++;
        int back = 0;
        for (int i = common; i < before.length(); i++) if (typeable(before.charAt(i))) back++;
        return new Diff(back, now.substring(common));
    }
}
