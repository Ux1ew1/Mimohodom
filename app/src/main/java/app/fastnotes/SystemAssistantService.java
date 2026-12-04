package app.fastnotes;

import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.voice.VoiceInteractionService;
import android.service.voice.VoiceInteractionSession;

/** Entry point Android binds when the user selects Мимоходом as the default assistant. */
public final class SystemAssistantService extends VoiceInteractionService {
  // Both the launcher activity and the service lifecycle run on the main thread.
  private static SystemAssistantService ready;
  private static long shortcutExpires;
  private boolean destroyed;

  static boolean openFromShortcut(Context context) {
    if (!isActiveService(context, new ComponentName(context, SystemAssistantService.class)))
      return false;
    new Handler(Looper.getMainLooper()).post(() -> {
      if (ready != null) {
        ready.showShortcutSession();
      } else {
        // The launcher can start our process before Android finishes binding the service.
        shortcutExpires = SystemClock.uptimeMillis() + 3000;
      }
    });
    return true;
  }

  @Override
  public void onReady() {
    super.onReady();
    if (destroyed) return;
    ready = this;
    boolean pending = shortcutExpires > SystemClock.uptimeMillis();
    shortcutExpires = 0;
    if (pending) showShortcutSession();
  }

  @Override
  public void onShutdown() {
    if (ready == this) ready = null;
    super.onShutdown();
  }

  @Override
  public void onDestroy() {
    destroyed = true;
    if (ready == this) ready = null;
    super.onDestroy();
  }

  private void showShortcutSession() {
    showSession(new Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST
        | VoiceInteractionSession.SHOW_WITH_SCREENSHOT);
  }
}
