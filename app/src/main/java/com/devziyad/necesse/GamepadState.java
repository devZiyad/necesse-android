package com.devziyad.necesse;

import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

/** Translates an Android controller into GLFW's gamepad layout. */
final class GamepadState {
    private final float[] axes = {0, 0, 0, 0, -1, -1};
    private final byte[] buttons = new byte[15];
    private int hat;

    boolean key(KeyEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) return false;
        int button;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_BUTTON_A: button = 0; break;
            case KeyEvent.KEYCODE_BUTTON_B: button = 1; break;
            case KeyEvent.KEYCODE_BUTTON_X: button = 2; break;
            case KeyEvent.KEYCODE_BUTTON_Y: button = 3; break;
            case KeyEvent.KEYCODE_BUTTON_L1: button = 4; break;
            case KeyEvent.KEYCODE_BUTTON_R1: button = 5; break;
            case KeyEvent.KEYCODE_BUTTON_SELECT: button = 6; break;
            case KeyEvent.KEYCODE_BUTTON_START: button = 7; break;
            case KeyEvent.KEYCODE_BUTTON_MODE: button = 8; break;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: button = 9; break;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: button = 10; break;
            case KeyEvent.KEYCODE_DPAD_UP: button = 11; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: button = 12; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: button = 13; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: button = 14; break;
            case KeyEvent.KEYCODE_BUTTON_L2:
            case KeyEvent.KEYCODE_BUTTON_R2:
                return true; // reported as trigger axes
            default: return false;
        }
        buttons[button] = (byte) (event.getAction() == KeyEvent.ACTION_DOWN ? 1 : 0);
        send();
        return true;
    }

    boolean motion(MotionEvent event) {
        if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
                || event.getAction() != MotionEvent.ACTION_MOVE) return false;
        axes[0] = dead(event.getAxisValue(MotionEvent.AXIS_X));
        axes[1] = dead(event.getAxisValue(MotionEvent.AXIS_Y));
        axes[2] = dead(event.getAxisValue(MotionEvent.AXIS_Z));
        axes[3] = dead(event.getAxisValue(MotionEvent.AXIS_RZ));
        axes[4] = 2 * Math.max(event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_BRAKE)) - 1;
        axes[5] = 2 * Math.max(event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
                event.getAxisValue(MotionEvent.AXIS_GAS)) - 1;
        float x = event.getAxisValue(MotionEvent.AXIS_HAT_X), y = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
        hat = (y < -0.5f ? 1 : 0) | (x > 0.5f ? 2 : 0) | (y > 0.5f ? 4 : 0) | (x < -0.5f ? 8 : 0);
        for (int i = 0; i < 4; i++) buttons[11 + i] = (byte) ((hat >> i) & 1);
        send();
        return true;
    }

    /** Whether a button, stick or trigger is being used, as opposed to a resting pad's noise. */
    boolean active() {
        for (byte button : buttons) if (button != 0) return true;
        for (int i = 0; i < 4; i++) if (Math.abs(axes[i]) > 0.3f) return true;
        return axes[4] > -0.5f || axes[5] > -0.5f;
    }

    private static float dead(float value) { return Math.abs(value) < 0.08f ? 0 : value; }

    private void send() { NativeBridge.gamepadState(axes, buttons, hat); }
}
