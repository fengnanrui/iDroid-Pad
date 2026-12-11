// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;
import android.graphics.Canvas;
import android.graphics.Paint;

/** A tablet outline and a gradually appearing screen for this distribution. */
final class BootAnimation {
    static final float INTRO = 1.2f, WIDTH = 180, TOP = -62, BOTTOM = 62;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    void draw(Canvas c, float cx, float cy, float unit, float t) {
        int saved = c.save();
        c.translate(cx, cy); c.scale(unit, unit);
        paint.setColor(0xff9be8db);
        c.drawRoundRect(-90, -62, 90, 62, 14, 14, paint);
        paint.setColor(0xff123e47);
        c.drawRoundRect(-81, -53, 81, 53, 7, 7, paint);
        paint.setColor(0xff9be8db);
        c.drawRoundRect(-55, 27, -55 + 110 * Math.min(Math.max(t / INTRO, 0), 1), 32, 2, 2, paint);
        c.restoreToCount(saved);
    }
}
