package com.devziyad.necesse;

import android.view.KeyEvent;

/** GLFW key codes and the Android mapping onto them. */
final class Keys {
    static final int UNKNOWN = -1;
    static final int SPACE = 32, ESCAPE = 256, ENTER = 257, TAB = 258, BACKSPACE = 259, DELETE = 261;
    static final int RIGHT = 262, LEFT = 263, DOWN = 264, UP = 265;
    static final int LEFT_SHIFT = 340, LEFT_CONTROL = 341, LEFT_ALT = 342;

    static int letter(char c) { return Character.toUpperCase(c); }

    static int fromAndroid(int code) {
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) return 'A' + code - KeyEvent.KEYCODE_A;
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) return '0' + code - KeyEvent.KEYCODE_0;
        if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) return 290 + code - KeyEvent.KEYCODE_F1;
        if (code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9)
            return 320 + code - KeyEvent.KEYCODE_NUMPAD_0;
        switch (code) {
            case KeyEvent.KEYCODE_SPACE: return SPACE;
            case KeyEvent.KEYCODE_APOSTROPHE: return 39;
            case KeyEvent.KEYCODE_COMMA: return 44;
            case KeyEvent.KEYCODE_MINUS: return 45;
            case KeyEvent.KEYCODE_PERIOD: return 46;
            case KeyEvent.KEYCODE_SLASH: return 47;
            case KeyEvent.KEYCODE_SEMICOLON: return 59;
            case KeyEvent.KEYCODE_EQUALS: return 61;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 91;
            case KeyEvent.KEYCODE_BACKSLASH: return 92;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 93;
            case KeyEvent.KEYCODE_GRAVE: return 96;
            case KeyEvent.KEYCODE_ESCAPE: return ESCAPE;
            case KeyEvent.KEYCODE_ENTER: return ENTER;
            case KeyEvent.KEYCODE_TAB: return TAB;
            case KeyEvent.KEYCODE_DEL: return BACKSPACE;
            case KeyEvent.KEYCODE_INSERT: return 260;
            case KeyEvent.KEYCODE_FORWARD_DEL: return DELETE;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return RIGHT;
            case KeyEvent.KEYCODE_DPAD_LEFT: return LEFT;
            case KeyEvent.KEYCODE_DPAD_DOWN: return DOWN;
            case KeyEvent.KEYCODE_DPAD_UP: return UP;
            case KeyEvent.KEYCODE_PAGE_UP: return 266;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 267;
            case KeyEvent.KEYCODE_MOVE_HOME: return 268;
            case KeyEvent.KEYCODE_MOVE_END: return 269;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 280;
            case KeyEvent.KEYCODE_NUMPAD_DOT: return 330;
            case KeyEvent.KEYCODE_NUMPAD_DIVIDE: return 331;
            case KeyEvent.KEYCODE_NUMPAD_MULTIPLY: return 332;
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: return 333;
            case KeyEvent.KEYCODE_NUMPAD_ADD: return 334;
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 335;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return LEFT_SHIFT;
            case KeyEvent.KEYCODE_CTRL_LEFT: return LEFT_CONTROL;
            case KeyEvent.KEYCODE_ALT_LEFT: return LEFT_ALT;
            case KeyEvent.KEYCODE_META_LEFT: return 343;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 344;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 345;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 346;
            case KeyEvent.KEYCODE_META_RIGHT: return 347;
            default: return UNKNOWN;
        }
    }

    static int modifiers(int meta) {
        int mods = 0;
        if ((meta & KeyEvent.META_SHIFT_ON) != 0) mods |= 1;
        if ((meta & KeyEvent.META_CTRL_ON) != 0) mods |= 2;
        if ((meta & KeyEvent.META_ALT_ON) != 0) mods |= 4;
        if ((meta & KeyEvent.META_META_ON) != 0) mods |= 8;
        return mods;
    }
}
