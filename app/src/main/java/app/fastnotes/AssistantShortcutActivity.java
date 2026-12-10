package app.fastnotes;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;

/** Launches the assistant above the launcher without bringing the notes task forward. */
public final class AssistantShortcutActivity extends Activity {
  private static final int MICROPHONE = 1;
  private AssistantPanel panel;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    if (SystemAssistantService.openFromShortcut(this)) {
      finish();
      return;
    }
    panel = new AssistantPanel(this, new AssistantPanel.Host() {
      @Override public void close() { finish(); }
      @Override public void requestMicrophone() {
        requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, MICROPHONE);
      }
    });
    setContentView(panel.createView(getWindow(), true));
    panel.show("Вызван с рабочего стола", false);
  }

  @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
    super.onRequestPermissionsResult(requestCode, permissions, grants);
    if (requestCode == MICROPHONE) {
      panel.microphonePermission(grants.length > 0
          && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }
  }

  @Override protected void onStop() {
    super.onStop();
    if (panel != null) panel.suspendSpeech();
  }

  @Override protected void onDestroy() {
    if (panel != null) panel.hide();
    super.onDestroy();
  }

  static boolean openAssistantSettings(Context context) {
    for (String action : new String[] {Settings.ACTION_VOICE_INPUT_SETTINGS,
        Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS}) {
      try {
        Intent settings = new Intent(action);
        if (!(context instanceof Activity)) settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(settings);
        return true;
      } catch (ActivityNotFoundException ignored) {
        // Some launchers ship with an OEM settings app that omits individual settings screens.
      }
    }
    return false;
  }
}
