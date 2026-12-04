package app.fastnotes;

import android.content.Intent;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

/** Android requires a recognition component in the assistant metadata, including for text UIs. */
public final class SystemAssistantRecognitionService extends RecognitionService {
  @Override
  protected void onStartListening(Intent intent, Callback callback) {
    try {
      callback.error(SpeechRecognizer.ERROR_CLIENT);
    } catch (android.os.RemoteException ignored) {
      // The client has disconnected.
    }
  }

  @Override
  protected void onStopListening(Callback callback) {}

  @Override
  protected void onCancel(Callback callback) {}
}
