package app.fastnotes;

import android.animation.ValueAnimator;
import android.icu.text.BreakIterator;
import android.view.animation.LinearInterpolator;
import java.util.function.Consumer;

/** Reveals a reply at character boundaries, including combined letters and emoji. */
final class ReplyTyping {
  private ReplyTyping() {}

  static ValueAnimator create(CharSequence text, Consumer<CharSequence> show) {
    BreakIterator breaks = BreakIterator.getCharacterInstance();
    breaks.setText(text.toString());
    int length = text.length();
    int duration = (int) Math.max(320, Math.min(2200, length * 12L));
    int frames = Math.max(1, duration / 34);
    ValueAnimator typing = ValueAnimator.ofInt(0, frames);
    typing.setDuration(duration);
    typing.setInterpolator(new LinearInterpolator());
    typing.addUpdateListener(animator -> {
      int frame = (int) animator.getAnimatedValue();
      int target = Math.max(1, (int) ((long) length * frame / frames));
      int end = target >= length ? length : breaks.following(target - 1);
      show.accept(text.subSequence(0, end));
    });
    return typing;
  }
}
