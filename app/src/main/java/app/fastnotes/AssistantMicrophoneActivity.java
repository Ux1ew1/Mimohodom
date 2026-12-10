package app.fastnotes;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.ResultReceiver;

/** Provides Android's permission dialog to the voice session, which is not an Activity. */
public final class AssistantMicrophoneActivity extends Activity {
  static final String RESULT = "app.fastnotes.extra.MICROPHONE_RESULT";

  @Override protected void onCreate(Bundle state) {
    super.onCreate(state);
    if (state == null)
      requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, 1);
  }

  @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
    super.onRequestPermissionsResult(request, permissions, grants);
    if (request != 1) return;
    @SuppressWarnings("deprecation")
    ResultReceiver receiver = getIntent().getParcelableExtra(RESULT);
    finish();
    if (receiver != null) {
      receiver.send(grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED ? 1 : 0, null);
    }
  }
}
