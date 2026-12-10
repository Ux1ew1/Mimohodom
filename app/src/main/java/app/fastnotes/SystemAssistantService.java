package app.fastnotes;

import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.service.voice.VoiceInteractionService;
import android.service.voice.VoiceInteractionSession;

/** Entry point Android binds when the user selects Мимоходом as the default assistant. */
public final class SystemAssistantService extends VoiceInteractionService {
  // Both the launcher activity and the service lifecycle run on the main thread.
  private static SystemAssistantService ready;
  private boolean destroyed;
  static final String FROM_LAUNCHER = "app.fastnotes.extra.FROM_LAUNCHER";

  static boolean openFromShortcut(Context context) {
    if (ready == null
        || !isActiveService(context, new ComponentName(context, SystemAssistantService.class)))
      return false;
    Bundle args = new Bundle();
    args.putBoolean(FROM_LAUNCHER, true);
    try {
      ready.showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST
          | VoiceInteractionSession.SHOW_WITH_SCREENSHOT);
      return true;
    } catch (IllegalStateException unavailable) {
      return false;
    }
  }

  @Override
  public void onReady() {
    super.onReady();
    if (destroyed) return;
    ready = this;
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

}
