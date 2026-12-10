package app.fastnotes;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

final class AssistantIcon extends Drawable {
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final String icon;
  private final int size;
  private final Path path = new Path();

  AssistantIcon(String icon, int color, int size) {
    this.icon = icon;
    this.size = size;
    paint.setColor(color);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(1.7f);
    paint.setStrokeCap(Paint.Cap.ROUND);
    paint.setStrokeJoin(Paint.Join.ROUND);
    if ("send".equals(icon)) {
      path.moveTo(3, 4);
      path.lineTo(21, 12);
      path.lineTo(3, 20);
      path.lineTo(6, 12);
      path.close();
    } else if ("image".equals(icon)) {
      path.moveTo(4, 18);
      path.lineTo(9, 13);
      path.lineTo(12, 16);
      path.lineTo(16, 11);
      path.lineTo(20, 16);
    }
  }

  @Override public void draw(Canvas canvas) {
    canvas.save();
    canvas.translate(getBounds().left, getBounds().top);
    canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
    switch (icon) {
      case "mic" -> {
        canvas.drawRoundRect(9, 3, 15, 14, 3, 3, paint);
        canvas.drawArc(6, 5, 18, 18, 0, 180, false, paint);
        canvas.drawLine(12, 18, 12, 22, paint);
      }
      case "send" -> {
        canvas.drawPath(path, paint);
        canvas.drawLine(6, 12, 21, 12, paint);
      }
      case "image" -> {
        canvas.drawRoundRect(3, 4, 21, 20, 2, 2, paint);
        canvas.drawCircle(8, 9, 1.3f, paint);
        canvas.drawPath(path, paint);
      }
      case "close" -> {
        canvas.drawLine(7, 7, 17, 17, paint);
        canvas.drawLine(17, 7, 7, 17, paint);
      }
    }
    canvas.restore();
  }

  @Override public int getIntrinsicWidth() { return size; }
  @Override public int getIntrinsicHeight() { return size; }
  @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
  @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
  @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
