package com.n.ocarhost;

import android.graphics.Rect;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.List;

/**
 * Spatial focus engine for the self-drawn CarPlay UI.  It maps rotary / D-pad
 * LEFT/RIGHT/UP/DOWN to the nearest focusable control, ENTER/DPAD_CENTER to
 * select, and BACK to the owner callback.  It uses view bounds only and does
 * not allocate per frame; the child list is rebuilt only on input events.
 */
public final class FocusEngine {
    public interface BackHandler {
        boolean onBack();
    }

    private final ViewGroup root;
    private BackHandler backHandler;
    private View focused;

    public FocusEngine(ViewGroup root, BackHandler backHandler) {
        this.root = root;
        this.backHandler = backHandler;
    }

    private void collect(View v, List<View> out) {
        if (v == null || !v.isShown() || !v.isEnabled()) return;
        if (v != root && v.isClickable() && v.getWidth() > 0) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    public View focusFirst() {
        List<View> list = new ArrayList<>();
        collect(root, list);
        if (list.isEmpty()) return null;
        setFocused(list.get(0));
        return focused;
    }

    private void setFocused(View v) {
        if (focused != null && focused != v) focused.setSelected(false);
        focused = v;
        if (v != null) {
            v.setSelected(true);
            v.requestFocus();
        }
    }

    public boolean move(int dx, int dy) {
        List<View> list = new ArrayList<>();
        collect(root, list);
        if (list.isEmpty()) return false;
        if (focused == null || !list.contains(focused)) {
            setFocused(list.get(0));
            return true;
        }
        Rect cur = new Rect();
        focused.getGlobalVisibleRect(cur);
        int cx = cur.centerX(), cy = cur.centerY();
        View best = null;
        long bestScore = Long.MAX_VALUE;
        for (View v : list) {
            if (v == focused) continue;
            Rect r = new Rect();
            v.getGlobalVisibleRect(r);
            int vx = r.centerX(), vy = r.centerY();
            int ddx = vx - cx, ddy = vy - cy;
            if (dx > 0 && ddx <= 0) continue;
            if (dx < 0 && ddx >= 0) continue;
            if (dy > 0 && ddy <= 0) continue;
            if (dy < 0 && ddy >= 0) continue;
            long major = dx != 0 ? Math.abs(ddx) : Math.abs(ddy);
            long minor = dx != 0 ? Math.abs(ddy) : Math.abs(ddx);
            long score = major * 4 + minor;
            if (score < bestScore) {
                bestScore = score;
                best = v;
            }
        }
        if (best != null) {
            setFocused(best);
            return true;
        }
        return false;
    }

    public boolean select() {
        if (focused == null) return false;
        focused.performClick();
        return true;
    }

    public boolean handleKeyDown(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return move(-1, 0);
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return move(1, 0);
            case KeyEvent.KEYCODE_DPAD_UP:
                return move(0, -1);
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return move(0, 1);
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
                return select();
            case KeyEvent.KEYCODE_BACK:
                return backHandler != null && backHandler.onBack();
            default:
                return false;
        }
    }
}
