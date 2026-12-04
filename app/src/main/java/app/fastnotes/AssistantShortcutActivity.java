package app.fastnotes;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

/** Launches the assistant above the launcher without bringing the notes task forward. */
public final class AssistantShortcutActivity extends Activity {
  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    if (!SystemAssistantService.openFromShortcut(this)) {
      Toast.makeText(this, R.string.choose_system_assistant, Toast.LENGTH_LONG).show();
      openAssistantSettings(this);
    }
    finish();
  }

  static boolean openAssistantSettings(Context context) {
    for (String action : new String[] {Settings.ACTION_VOICE_INPUT_SETTINGS,
        Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS}) {
      try {
        context.startActivity(new Intent(action));
        return true;
      } catch (ActivityNotFoundException ignored) {
        // Some launchers ship with an OEM settings app that omits individual settings screens.
      }
    }
    return false;
  }
}
