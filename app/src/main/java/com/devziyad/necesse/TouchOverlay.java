package com.devziyad.necesse;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.InputType;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import java.util.ArrayList;
import java.util.List;

/**
 * On-screen controls. Fingers outside a control act as the mouse: tap or drag for the
 * left button, two fingers for the right button. Also the soft keyboard's target.
 */
final class TouchOverlay extends View {
    private static final int LEFT = 0, RIGHT = 1, MIDDLE = 2;
    private static final long SECOND_FINGER_MS = 70;

    private enum Kind { KEY, TOGGLE_KEY, RIGHT_MODE, KEYBOARD, HIDE, SCROLL_UP, SCROLL_DOWN }

    private static final class Control {
        final String label;
        final Kind kind;
        final int key;
        /* Centre, in dp from the right (x) and top or bottom (y) edge. */
        final float right, y;
        final boolean fromTop;
        final RectF bounds = new RectF();
        int pointer = -1;
        boolean latched;

        Control(String label, Kind kind, int key, float right, float y, boolean fromTop) {
            this.label = label;
            this.kind = kind;
            this.key = key;
            this.right = right;
            this.y = y;
            this.fromTop = fromTop;
        }
    }

    private final int renderWidth, renderHeight;
    private final Runnable toggleKeyboard;
    private final float density;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Control> controls = new ArrayList<>();

    private boolean hidden;
    /* A controller is in use: draw no controls until the screen is touched again. */
    private boolean controllerMode;
    private int mousePointer = -1, mouseButton = LEFT;
    private boolean mouseDown, rightMode;
    private float mouseX, mouseY;
    private int physicalButtons;

    private int stickPointer = -1;
    private float stickX, stickY, knobX, knobY;
    private final boolean[] stickKeys = new boolean[4];
    private final int[] stickCodes = {'W', 'D', 'S', 'A'};

    private Bitmap cursor;
    private int cursorSerial = -1, hotX, hotY;

    private final Runnable pressMouse = () -> {
        if (mousePointer >= 0 && !mouseDown) press(mouseButton);
    };

    private final Runnable watchCursor = new Runnable() {
        @Override
        public void run() {
            int serial = NativeBridge.cursorSerial();
            if (serial != cursorSerial) {
                cursorSerial = serial;
                loadCursor();
                invalidate();
            }
            postDelayed(this, 100);
        }
    };

    TouchOverlay(Context context, int renderWidth, int renderHeight, Runnable toggleKeyboard) {
        super(context);
        this.renderWidth = renderWidth;
        this.renderHeight = renderHeight;
        this.toggleKeyboard = toggleKeyboard;
        density = getResources().getDisplayMetrics().density;
        setFocusable(true);
        setFocusableInTouchMode(true);
        setDefaultFocusHighlightEnabled(false);

        controls.add(new Control("Esc", Kind.KEY, Keys.ESCAPE, 40, 34, true));
        controls.add(new Control("⌨", Kind.KEYBOARD, 0, 100, 34, true));
        controls.add(new Control("Hide", Kind.HIDE, 0, 160, 34, true));
        controls.add(new Control("Tab", Kind.KEY, Keys.TAB, 40, 92, true));
        controls.add(new Control("M", Kind.KEY, 'M', 100, 92, true));

        controls.add(new Control("RMB", Kind.RIGHT_MODE, 0, 44, 62, false));
        controls.add(new Control("E", Kind.KEY, 'E', 108, 48, false));
        controls.add(new Control("Space", Kind.KEY, Keys.SPACE, 172, 40, false));
        controls.add(new Control("Shift", Kind.TOGGLE_KEY, Keys.LEFT_SHIFT, 44, 126, false));
        controls.add(new Control("Ctrl", Kind.TOGGLE_KEY, Keys.LEFT_CONTROL, 108, 112, false));
        controls.add(new Control("Q", Kind.KEY, 'Q', 172, 104, false));
        controls.add(new Control("R", Kind.KEY, 'R', 44, 190, false));
        controls.add(new Control("F", Kind.KEY, 'F', 108, 176, false));
        controls.add(new Control("▲", Kind.SCROLL_UP, 0, 220, 34, true));
        controls.add(new Control("▼", Kind.SCROLL_DOWN, 0, 280, 34, true));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(watchCursor);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(watchCursor);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        float radius = 27 * density;
        for (Control control : controls) {
            float x = width - control.right * density;
            float y = control.fromTop ? control.y * density : height - control.y * density;
            control.bounds.set(x - radius, y - radius, x + radius, y + radius);
        }
        stickX = 110 * density;
        stickY = height - 100 * density;
        knobX = stickX;
        knobY = stickY;
    }

    private void loadCursor() {
        int[] data = NativeBridge.cursorImage();
        cursor = null;
        if (data == null) return;
        int width = data[0], height = data[1];
        hotX = data[2];
        hotY = data[3];
        cursor = Bitmap.createBitmap(data, 4, width, width, height, Bitmap.Config.ARGB_8888);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        drawCursor(canvas);
        if (controllerMode) return;
        float radius = 27 * density;
        for (Control control : controls) {
            if (hidden && control.kind != Kind.HIDE) continue;
            boolean active = control.pointer >= 0 || control.latched;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(active ? 0x90ffffff : hidden ? 0x20000000 : 0x50000000);
            canvas.drawCircle(control.bounds.centerX(), control.bounds.centerY(), radius, paint);
            paint.setColor(active ? 0xff000000 : hidden ? 0x50ffffff : 0xd0ffffff);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize((control.label.length() > 2 ? 13 : 18) * density);
            canvas.drawText(control.label, control.bounds.centerX(),
                    control.bounds.centerY() - (paint.ascent() + paint.descent()) / 2, paint);
        }
        if (hidden) return;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x40000000);
        canvas.drawCircle(stickX, stickY, 66 * density, paint);
        paint.setColor(0x80ffffff);
        canvas.drawCircle(knobX, knobY, 28 * density, paint);
    }

    /* The game draws its own pointer only through the system cursor, so draw it here. */
    private void drawCursor(Canvas canvas) {
        if (cursor == null || NativeBridge.cursorMode() != 0x00034001 /* GLFW_CURSOR_NORMAL */) return;
        float scale = (float) getWidth() / renderWidth;
        float left = mouseX - hotX * scale, top = mouseY - hotY * scale;
        canvas.drawBitmap(cursor, null,
                new RectF(left, top, left + cursor.getWidth() * scale, top + cursor.getHeight() * scale), null);
    }

    private void moveCursor(float x, float y) {
        mouseX = x;
        mouseY = y;
        NativeBridge.sendCursorPos(x * renderWidth / getWidth(), y * renderHeight / getHeight());
    }

    private void press(int button) {
        mouseButton = button;
        mouseDown = true;
        NativeBridge.sendMouseButton(button, NativeBridge.PRESS, currentMods());
    }

    private void releaseMouse() {
        removeCallbacks(pressMouse);
        if (mouseDown) NativeBridge.sendMouseButton(mouseButton, NativeBridge.RELEASE, currentMods());
        mouseDown = false;
        mousePointer = -1;
    }

    private int currentMods() {
        int mods = 0;
        for (Control control : controls) {
            if (!control.latched) continue;
            if (control.key == Keys.LEFT_SHIFT) mods |= 1;
            if (control.key == Keys.LEFT_CONTROL) mods |= 2;
        }
        return mods;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return physicalMouse(event);
        int action = event.getActionMasked();
        int index = event.getActionIndex();
        int id = event.getPointerId(index);
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                down(id, event.getX(index), event.getY(index));
                break;
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int pointer = event.getPointerId(i);
                    if (pointer == stickPointer) moveStick(event.getX(i), event.getY(i));
                    else if (pointer == mousePointer) moveCursor(event.getX(i), event.getY(i));
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                up(id);
                break;
            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                break;
            default:
                break;
        }
        invalidate();
        return true;
    }

    void setControllerMode(boolean on) {
        if (controllerMode == on) return;
        if (on) releaseAll();
        controllerMode = on;
        invalidate();
    }

    private boolean onControl(float x, float y) {
        if (Math.hypot(x - stickX, y - stickY) < 100 * density) return !hidden;
        for (Control control : controls)
            if ((!hidden || control.kind == Kind.HIDE) && control.bounds.contains(x, y)) return true;
        return false;
    }

    private void down(int id, float x, float y) {
        if (controllerMode) {
            setControllerMode(false);
            // A touch on a control the player could not see only brings the controls back.
            if (onControl(x, y)) return;
        }
        for (Control control : controls) {
            if (hidden && control.kind != Kind.HIDE) continue;
            if (control.pointer < 0 && control.bounds.contains(x, y)) {
                control.pointer = id;
                activate(control);
                return;
            }
        }
        if (!hidden && stickPointer < 0 && Math.hypot(x - stickX, y - stickY) < 100 * density) {
            stickPointer = id;
            moveStick(x, y);
            return;
        }
        if (mousePointer < 0) {
            mousePointer = id;
            mouseButton = rightMode ? RIGHT : LEFT;
            moveCursor(x, y);
            postDelayed(pressMouse, SECOND_FINGER_MS);
        } else if (!mouseDown) {
            // A second finger before the left press went out means right click.
            removeCallbacks(pressMouse);
            press(RIGHT);
        }
    }

    private void up(int id) {
        for (Control control : controls) {
            if (control.pointer != id) continue;
            control.pointer = -1;
            if (control.kind == Kind.KEY) NativeBridge.sendKey(control.key, NativeBridge.RELEASE, currentMods());
            return;
        }
        if (id == stickPointer) {
            releaseStick();
        } else if (id == mousePointer) {
            if (!mouseDown) press(mouseButton); // a tap shorter than the delay
            releaseMouse();
        }
    }

    private void activate(Control control) {
        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        switch (control.kind) {
            case KEY:
                NativeBridge.sendKey(control.key, NativeBridge.PRESS, currentMods());
                break;
            case TOGGLE_KEY:
                control.latched = !control.latched;
                NativeBridge.sendKey(control.key,
                        control.latched ? NativeBridge.PRESS : NativeBridge.RELEASE, currentMods());
                break;
            case RIGHT_MODE:
                rightMode = !rightMode;
                control.latched = rightMode;
                break;
            case KEYBOARD:
                toggleKeyboard.run();
                break;
            case HIDE:
                releaseAll();
                hidden = !hidden;
                break;
            case SCROLL_UP:
                NativeBridge.sendScroll(0, 1);
                break;
            case SCROLL_DOWN:
                NativeBridge.sendScroll(0, -1);
                break;
        }
    }

    private void moveStick(float x, float y) {
        float dx = x - stickX, dy = y - stickY;
        float reach = 52 * density;
        float length = (float) Math.hypot(dx, dy);
        float scale = length > reach ? reach / length : 1;
        knobX = stickX + dx * scale;
        knobY = stickY + dy * scale;
        boolean engaged = length > 16 * density;
        // Eight-way: a direction is held when it is within 67.5 degrees of the thumb.
        float limit = length * 0.38f;
        setStickKey(0, engaged && -dy > limit);
        setStickKey(1, engaged && dx > limit);
        setStickKey(2, engaged && dy > limit);
        setStickKey(3, engaged && -dx > limit);
    }

    private void setStickKey(int index, boolean down) {
        if (stickKeys[index] == down) return;
        stickKeys[index] = down;
        NativeBridge.sendKey(stickCodes[index], down ? NativeBridge.PRESS : NativeBridge.RELEASE, currentMods());
    }

    private void releaseStick() {
        stickPointer = -1;
        for (int i = 0; i < 4; i++) setStickKey(i, false);
        knobX = stickX;
        knobY = stickY;
    }

    /** Lifts every held key and button, e.g. when the app loses focus. */
    void releaseAll() {
        for (Control control : controls) {
            if (control.kind == Kind.KEY && control.pointer >= 0
                    || control.kind == Kind.TOGGLE_KEY && control.latched)
                NativeBridge.sendKey(control.key, NativeBridge.RELEASE, 0);
            if (control.kind == Kind.TOGGLE_KEY) control.latched = false;
            control.pointer = -1;
        }
        releaseStick();
        releaseMouse();
        invalidate();
    }

    private boolean physicalMouse(MotionEvent event) {
        moveCursor(event.getX(), event.getY());
        int buttons = event.getButtonState();
        int[] masks = {MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_SECONDARY, MotionEvent.BUTTON_TERTIARY};
        int[] codes = {LEFT, RIGHT, MIDDLE};
        for (int i = 0; i < masks.length; i++) {
            boolean now = (buttons & masks[i]) != 0, before = (physicalButtons & masks[i]) != 0;
            if (now != before)
                NativeBridge.sendMouseButton(codes[i], now ? NativeBridge.PRESS : NativeBridge.RELEASE,
                        Keys.modifiers(event.getMetaState()));
        }
        physicalButtons = buttons;
        invalidate();
        return true;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return false;
        if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            NativeBridge.sendScroll(event.getAxisValue(MotionEvent.AXIS_HSCROLL),
                    event.getAxisValue(MotionEvent.AXIS_VSCROLL));
            return true;
        }
        return physicalMouse(event);
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo info) {
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_DONE;
        return new BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                text.codePoints().forEach(c -> {
                    if (c == '\n') tapKey(Keys.ENTER);
                    else NativeBridge.sendChar(c, 0);
                });
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int before, int after) {
                for (int i = 0; i < Math.min(before, 64); i++) tapKey(Keys.BACKSPACE);
                for (int i = 0; i < Math.min(after, 64); i++) tapKey(Keys.DELETE);
                return true;
            }

            @Override
            public boolean performEditorAction(int action) {
                tapKey(Keys.ENTER);
                return true;
            }
        };
    }

    private static void tapKey(int key) {
        NativeBridge.sendKey(key, NativeBridge.PRESS, 0);
        NativeBridge.sendKey(key, NativeBridge.RELEASE, 0);
    }
}
