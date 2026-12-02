package space.lizercool.vpn;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

// Each instance is created in Java with its glyph and semantic color.
@SuppressLint("ViewConstructor")
final class VpnIcon extends View {
    enum Glyph { SHIELD, SERVERS, ROUTES, SETTINGS, POWER, CHECK, RETRY, ALERT, DOWNLOAD, CLOSE, SUN, MOON, GLOBE, AUTO, STAR, STAR_FILLED }

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private Glyph glyph;

    VpnIcon(Context context, Glyph glyph, int color) {
        super(context);
        this.glyph = glyph;
        line.setColor(color);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(1.65f);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setGlyph(Glyph value) {
        if (glyph == value) return;
        glyph = value;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float size = Math.min(getWidth(), getHeight());
        canvas.save();
        canvas.translate((getWidth() - size) / 2, (getHeight() - size) / 2);
        canvas.scale(size / 24, size / 24);
        switch (glyph) {
            case SHIELD -> {
                path.reset();
                path.moveTo(12, 3);
                path.lineTo(20, 6.5f);
                path.lineTo(20, 11);
                path.cubicTo(20, 16, 17, 19, 12, 21);
                path.cubicTo(7, 19, 4, 16, 4, 11);
                path.lineTo(4, 6.5f);
                path.close();
                canvas.drawPath(path, line);
                lines(canvas, 9, 12, 11, 14, 15, 10);
            }
            case SERVERS -> {
                canvas.drawRoundRect(3, 4, 21, 10, 2, 2, line);
                canvas.drawRoundRect(3, 14, 21, 20, 2, 2, line);
                lines(canvas, 7, 7, 8, 7);
                lines(canvas, 7, 17, 8, 17);
            }
            case ROUTES -> {
                canvas.drawCircle(5, 12, 2, line);
                canvas.drawCircle(19, 5, 2, line);
                canvas.drawCircle(19, 19, 2, line);
                lines(canvas, 7, 12, 12, 12, 12, 5, 17, 5);
                lines(canvas, 12, 12, 12, 19, 17, 19);
            }
            case SETTINGS -> {
                lines(canvas, 4, 6, 10, 6);
                lines(canvas, 14, 6, 20, 6);
                canvas.drawCircle(12, 6, 2, line);
                lines(canvas, 4, 12, 6, 12);
                lines(canvas, 10, 12, 20, 12);
                canvas.drawCircle(8, 12, 2, line);
                lines(canvas, 4, 18, 14, 18);
                lines(canvas, 18, 18, 20, 18);
                canvas.drawCircle(16, 18, 2, line);
            }
            case POWER -> {
                canvas.drawArc(4, 4, 20, 20, -48, 276, false, line);
                lines(canvas, 12, 3, 12, 11);
            }
            case CHECK -> lines(canvas, 5, 12, 10, 17, 19, 8);
            case RETRY -> {
                canvas.drawArc(4, 4, 20, 20, -59, 315, false, line);
                lines(canvas, 20, 3, 20, 9, 14, 9);
            }
            case ALERT -> {
                canvas.drawCircle(12, 12, 8.5f, line);
                lines(canvas, 12, 7.5f, 12, 12.5f);
                lines(canvas, 12, 16, 12, 16.1f);
            }
            case DOWNLOAD -> {
                lines(canvas, 12, 4, 12, 15);
                lines(canvas, 8, 11, 12, 15, 16, 11);
                lines(canvas, 4, 16, 4, 20, 20, 20, 20, 16);
            }
            case CLOSE -> {
                lines(canvas, 6, 6, 18, 18);
                lines(canvas, 18, 6, 6, 18);
            }
            case SUN -> {
                canvas.drawCircle(12, 12, 4, line);
                for (int i = 0; i < 8; i++) {
                    lines(canvas, 12, 2.5f, 12, 5);
                    canvas.rotate(45, 12, 12);
                }
            }
            case MOON -> {
                path.reset();
                path.moveTo(19, 15.5f);
                path.cubicTo(13, 17, 7, 11, 9, 4);
                path.cubicTo(2, 7, 2, 18, 11, 20);
                path.cubicTo(14, 20.5f, 17, 19, 19, 15.5f);
                canvas.drawPath(path, line);
            }
            case GLOBE -> {
                canvas.drawCircle(12, 12, 8.5f, line);
                canvas.drawOval(8, 3.5f, 16, 20.5f, line);
                lines(canvas, 3.5f, 12, 20.5f, 12);
            }
            case AUTO -> lines(canvas, 13, 3, 6, 13, 11, 13, 10, 21, 18, 10, 13, 10, 13, 3);
            case STAR, STAR_FILLED -> {
                path.reset();
                path.moveTo(12, 3);
                path.lineTo(14.8f, 8.7f);
                path.lineTo(21, 9.6f);
                path.lineTo(16.5f, 14);
                path.lineTo(17.6f, 20.3f);
                path.lineTo(12, 17.3f);
                path.lineTo(6.4f, 20.3f);
                path.lineTo(7.5f, 14);
                path.lineTo(3, 9.6f);
                path.lineTo(9.2f, 8.7f);
                path.close();
                if (glyph == Glyph.STAR_FILLED) line.setStyle(Paint.Style.FILL_AND_STROKE);
                canvas.drawPath(path, line);
                line.setStyle(Paint.Style.STROKE);
            }
        }
        canvas.restore();
    }

    private void lines(Canvas canvas, float... points) {
        path.reset();
        path.moveTo(points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
        canvas.drawPath(path, line);
    }
}
