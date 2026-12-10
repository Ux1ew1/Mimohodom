package app.fastnotes;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

/** The assistant's decorative orb, microphone level and monochrome glyphs. */
@SuppressLint("ViewConstructor") // Built in code with a chosen mode and palette.
final class AssistantArt extends View {
  private static final float TAU = (float) (2 * Math.PI);
  private static final Shader HALO = new RadialGradient(0, 0, 78,
      new int[] {0xb6489c74, 0x7d80bf99, 0x2a9fceac, 0x009fceac},
      new float[] {0f, .52f, .78f, 1f}, Shader.TileMode.CLAMP);
  private static final Shader ORB_SURFACE = new LinearGradient(-30, -38, 29, 42,
      new int[] {0xffb0ebbb, 0xff548e72, 0xff1a5143, 0xff81cda0}, null, Shader.TileMode.CLAMP);
  private static final Shader ORB_CORE = new RadialGradient(-6, 12, 42,
      new int[] {0xbd144637, 0x8c1f5946, 0x858ee9a7, 0x249feeae}, null, Shader.TileMode.CLAMP);
  private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path contour = new Path();
  private final boolean waveform;
  private final int tint;
  private ValueAnimator animation;
  private float phase;
  private float level;

  AssistantArt(Context context, boolean waveform, int tint) {
    super(context);
    this.waveform = waveform;
    this.tint = tint;
    setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    paint.setStrokeCap(Paint.Cap.ROUND);
  }

  void active(boolean listen) {
    if (animation != null) {
      animation.cancel();
      animation = null;
    }
    phase = 0;
    level = 0;
    if (listen) {
      animation = ValueAnimator.ofFloat(0, TAU);
      animation.setDuration(2200);
      animation.setInterpolator(new android.view.animation.LinearInterpolator());
      animation.setRepeatCount(ValueAnimator.INFINITE);
      animation.addUpdateListener(value -> {
        phase = (float) value.getAnimatedValue();
        invalidate();
      });
      animation.start();
    }
    invalidate();
  }

  void level(float rms) {
    level = Math.max(0, Math.min(1, (rms + 2) / 12));
    invalidate();
  }

  @Override protected void onDetachedFromWindow() {
    active(false);
    super.onDetachedFromWindow();
  }

  @Override protected void onDraw(Canvas canvas) {
    if (waveform) {
      drawWave(canvas);
      return;
    }
    float scale = Math.min(getWidth(), getHeight()) / 156f;
    canvas.save();
    canvas.translate(getWidth() / 2f, getHeight() / 2f);
    canvas.scale(scale, scale);
    paint.setStyle(Paint.Style.FILL);
    paint.setShader(HALO);
    canvas.drawCircle(0, 0, 78, paint);
    paint.setShader(null);
    paint.setStyle(Paint.Style.STROKE);
    paint.setStrokeWidth(.8f);
    for (int i = 0; i < 7; i++) {
      trace(40 + i * 2.4f, 5, phase + i * .12f, 7);
      paint.setColor((72 - i * 6) << 24 | 0xeffff0);
      canvas.drawPath(contour, paint);
    }
    paint.setStyle(Paint.Style.FILL);
    trace(39, 5, phase - .4f, 5);
    paint.setShader(ORB_SURFACE);
    canvas.drawPath(contour, paint);
    trace(29, 6, phase + 1.4f, 4);
    paint.setShader(ORB_CORE);
    canvas.drawPath(contour, paint);
    paint.setShader(null);
    for (int i = 0; i < 10; i++) {
      double angle = i * 2.39996 + phase * .1;
      float radius = 19 + (i * 13 % 47);
      float x = radius * (float) Math.cos(angle);
      float y = radius * (float) Math.sin(angle);
      paint.setColor(0x33bfffcf);
      canvas.drawCircle(x, y, 3.2f, paint);
      paint.setColor(0xa6e9ffef);
      canvas.drawCircle(x, y, 1.1f, paint);
    }
    canvas.restore();
  }

  private void trace(float radius, float wobble, float phase, int lobes) {
    contour.rewind();
    for (int i = 0; i <= 96; i++) {
      float angle = i * TAU / 96;
      double distance = radius + wobble * Math.sin(lobes * angle + phase)
          + 1.4 * Math.cos(3 * angle - phase);
      float x = (float) (distance * Math.cos(angle));
      float y = (float) (distance * Math.sin(angle));
      if (i == 0) contour.moveTo(x, y);
      else contour.lineTo(x, y);
    }
    contour.close();
  }

  private void drawWave(Canvas canvas) {
    float spacing = getWidth() / 35f;
    float center = getHeight() / 2f;
    paint.setStrokeWidth(spacing * .43f);
    for (int i = 1; i < 35; i++) {
      float envelope = (float) Math.abs(Math.sin(i * .15));
      float pulse = (float) Math.abs(Math.sin(i * .67 + phase));
      float height = getHeight() * (.035f + envelope * pulse * (.13f + level * .25f));
      paint.setColor((int) (75 + pulse * 112 + level * 38) << 24 | tint & 0x00ffffff);
      canvas.drawLine(i * spacing, center - height, i * spacing, center + height, paint);
    }
  }

  static final class Icon extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final String icon;
    private final int size;

    Icon(String icon, int color, int size) {
      this.icon = icon;
      this.size = size;
      paint.setColor(color);
      paint.setStyle(Paint.Style.STROKE);
      paint.setStrokeWidth(1.7f);
      paint.setStrokeCap(Paint.Cap.ROUND);
      paint.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override public void draw(Canvas canvas) {
      canvas.save();
      canvas.translate(getBounds().left, getBounds().top);
      canvas.scale(getBounds().width() / 24f, getBounds().height() / 24f);
      switch (icon) {
        case "bolt" -> lines(canvas, 14, 2, 5, 14, 11, 14, 10, 22, 19, 10, 13, 10, 14, 2);
        case "mic" -> {
          canvas.drawRoundRect(9, 3, 15, 14, 3, 3, paint);
          canvas.drawArc(6, 5, 18, 18, 0, 180, false, paint);
          canvas.drawLine(12, 18, 12, 22, paint);
        }
        case "keyboard" -> {
          canvas.drawRoundRect(2, 5, 22, 19, 2, 2, paint);
          for (int x = 6; x <= 18; x += 4) {
            canvas.drawPoint(x, 9, paint);
            canvas.drawPoint(x, 12, paint);
          }
          canvas.drawLine(8, 15, 16, 15, paint);
        }
        case "note" -> {
          canvas.drawRoundRect(4, 3, 20, 21, 2, 2, paint);
          canvas.drawLine(8, 12, 16, 12, paint);
          canvas.drawLine(12, 8, 12, 16, paint);
        }
        case "clock" -> {
          canvas.drawCircle(12, 13, 8, paint);
          lines(canvas, 12, 8, 12, 13, 16, 15);
          canvas.drawLine(3, 5, 6, 2, paint);
          canvas.drawLine(18, 2, 21, 5, paint);
        }
        case "settings" -> {
          canvas.drawCircle(12, 12, 3.1f, paint);
          Path gear = new Path();
          for (int i = 0; i < 32; i++) {
            double angle = i * Math.PI / 16;
            float radius = i % 4 < 2 ? 10 : 7.6f;
            float x = 12 + radius * (float) Math.cos(angle);
            float y = 12 + radius * (float) Math.sin(angle);
            if (i == 0) gear.moveTo(x, y);
            else gear.lineTo(x, y);
          }
          gear.close();
          canvas.drawPath(gear, paint);
        }
        case "send" -> {
          lines(canvas, 3, 4, 21, 12, 3, 20, 6, 12, 3, 4);
          canvas.drawLine(6, 12, 21, 12, paint);
        }
        case "image" -> {
          canvas.drawRoundRect(3, 4, 21, 20, 2, 2, paint);
          canvas.drawCircle(8, 9, 1.3f, paint);
          lines(canvas, 4, 18, 9, 13, 12, 16, 16, 11, 20, 16);
        }
        case "close" -> {
          canvas.drawLine(7, 7, 17, 17, paint);
          canvas.drawLine(17, 7, 7, 17, paint);
        }
      }
      canvas.restore();
    }

    private void lines(Canvas canvas, float... points) {
      Path path = new Path();
      path.moveTo(points[0], points[1]);
      for (int i = 2; i < points.length; i += 2) path.lineTo(points[i], points[i + 1]);
      canvas.drawPath(path, paint);
    }

    @Override public int getIntrinsicWidth() { return size; }
    @Override public int getIntrinsicHeight() { return size; }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
  }
}
