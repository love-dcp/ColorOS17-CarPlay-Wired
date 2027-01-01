package com.n.ocarhost;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

/**
 * Self-drawn CarPlay-style keyboard.  It never invokes the system IME and is
 * driven by touch or D-pad/rotary focus (LEFT/RIGHT/UP/DOWN/ENTER).  Paint,
 * RectF and key tables are reused; onDraw does not allocate.
 */
public class CarPlayKeyboardView extends View {
    public interface KeyListener {
        void onKey(String key);
        void onText(String text);
    }

    private static final String[] ROWS = new String[]{
            "1234567890", "QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM"};
    private static final String[] BOTTOM = new String[]{"DEL", "SPACE", "OK"};

    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint keyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF keyRect = new RectF();
    private final StringBuilder text = new StringBuilder();
    private int row = 0;
    private int col = 0;
    private KeyListener listener;

    public CarPlayKeyboardView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
        textPaint.setTypeface(LiquidButton.TypefaceHelper.medium());
        textPaint.setTextAlign(Paint.Align.CENTER);
        keyPaint.setStyle(Paint.Style.FILL);
        keyPaint.setColor(0x22FFFFFF);
    }

    public void setKeyListener(KeyListener l) {
        listener = l;
    }

    public String getText() {
        return text.toString();
    }

    public void clearText() {
        text.setLength(0);
        if (listener != null) listener.onText(getText());
        invalidate();
    }

    private void keyAt(int r, int c) {
        if (r < 0 || r >= ROWS.length) return;
        if (c < 0 || c >= ROWS[r].length()) return;
        String s = ROWS[r].substring(c, c + 1);
        text.append(s);
        if (listener != null) {
            listener.onKey(s);
            listener.onText(getText());
        }
        invalidate();
    }

    private void bottomKey(int idx) {
        if (idx == 0) {
            if (text.length() > 0) text.deleteCharAt(text.length() - 1);
        } else if (idx == 1) {
            text.append(' ');
        } else if (idx == 2) {
            if (listener != null) listener.onKey("OK");
        }
        if (listener != null) listener.onText(getText());
        invalidate();
    }

    /** D-pad / rotary key handling for the custom keyboard. */
    public boolean handleKey(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (row < ROWS.length) col = Math.max(0, col - 1);
            else col = Math.max(0, col - 1);
            invalidate();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (row < ROWS.length) col = Math.min(ROWS[row].length() - 1, col + 1);
            else col = Math.min(BOTTOM.length - 1, col + 1);
            invalidate();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (row < ROWS.length - 1) row++;
            else if (row == ROWS.length - 1) row = ROWS.length; // bottom bar
            else row = ROWS.length - 1;
            clampCol();
            invalidate();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            if (row == ROWS.length) {
                row = ROWS.length - 1;
                clampCol();
            } else if (row > 0) {
                row--;
                clampCol();
            }
            invalidate();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER) {
            if (row < ROWS.length) keyAt(row, col);
            else bottomKey(col);
            return true;
        }
        return false;
    }

    private void clampCol() {
        if (row < ROWS.length) {
            col = Math.min(col, ROWS[row].length() - 1);
        } else {
            col = Math.min(col, BOTTOM.length - 1);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() != MotionEvent.ACTION_DOWN) return true;
        int w = getWidth(), h = getHeight();
        int topH = h / 6;
        int rowY = topH + (int) ((e.getY() - topH) / Math.max(1f, (h - topH) / 5f));
        if (rowY < 0) rowY = 0;
        if (rowY >= 5) rowY = 4;
        if (rowY < 4) {
            int n = ROWS[rowY].length();
            int c = (int) (e.getX() / Math.max(1f, w / (float) n));
            c = Math.max(0, Math.min(n - 1, c));
            row = rowY;
            col = c;
            keyAt(rowY, c);
        } else {
            int idx = (int) (e.getX() / Math.max(1f, w / 3f));
            idx = Math.max(0, Math.min(2, idx));
            row = 4;
            col = idx;
            bottomKey(idx);
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        bg.setColor(0xE6060A14);
        canvas.drawRect(0, 0, w, h, bg);
        int topH = h / 6;
        textPaint.setTextSize(Math.max(18f, h * 0.09f));
        textPaint.setColor(0xF2FFFFFF);
        canvas.drawText(text.toString(), w * 0.5f, topH * 0.68f, textPaint);

        float rowH = (h - topH) / 5f;
        for (int r = 0; r < 5; r++) {
            float y = topH + r * rowH;
            if (r < 4) {
                int n = ROWS[r].length();
                float kw = w / (float) n;
                for (int c = 0; c < n; c++) {
                    keyRect.set(c * kw + 2, y + 2, (c + 1) * kw - 2, y + rowH - 2);
                    boolean focus = (r == row && c == col);
                    keyPaint.setColor(focus ? 0x667AD7FF : 0x22FFFFFF);
                    canvas.drawRoundRect(keyRect, 8, 8, keyPaint);
                    canvas.drawText(ROWS[r].substring(c, c + 1),
                            keyRect.centerX(), keyRect.centerY() + h * 0.025f, textPaint);
                }
            } else {
                float kw = w / 3f;
                for (int c = 0; c < 3; c++) {
                    keyRect.set(c * kw + 2, y + 2, (c + 1) * kw - 2, y + rowH - 2);
                    boolean focus = (row == 4 && c == col);
                    keyPaint.setColor(focus ? 0x667AD7FF : 0x22FFFFFF);
                    canvas.drawRoundRect(keyRect, 8, 8, keyPaint);
                    canvas.drawText(BOTTOM[c], keyRect.centerX(),
                            keyRect.centerY() + h * 0.025f, textPaint);
                }
            }
        }
    }
}
