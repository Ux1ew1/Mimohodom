package app.fastnotes;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

final class AssistantSpeech {
  private AssistantSpeech() {}

  static SpeechRecognizer onDevice(Context context) {
    if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context))
      return SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
    return null;
  }

  static SpeechRecognizer system(Context context) {
    String setting = Settings.Secure.getString(context.getContentResolver(), "voice_recognition_service");
    ComponentName configured = setting == null ? null : ComponentName.unflattenFromString(setting);
    var services = context.getPackageManager()
        .queryIntentServices(new Intent(RecognitionService.SERVICE_INTERFACE), 0);
    ComponentName systemProvider = null;
    for (var entry : services) {
      if (entry.serviceInfo.packageName.equals(context.getPackageName())
          || entry.serviceInfo.name.equals(SystemAssistantRecognitionService.class.getName())
          || !entry.serviceInfo.exported) continue;
      ComponentName component = new ComponentName(entry.serviceInfo.packageName, entry.serviceInfo.name);
      if (component.equals(configured)) return SpeechRecognizer.createSpeechRecognizer(context, component);
      if (systemProvider == null && (entry.serviceInfo.applicationInfo.flags
          & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) systemProvider = component;
    }
    // Let Android choose the recognizer when the configured one is available via its system binder.
    if (configured != null && !configured.getClassName().equals(SystemAssistantRecognitionService.class.getName())
        && SpeechRecognizer.isRecognitionAvailable(context)) {
      return SpeechRecognizer.createSpeechRecognizer(context);
    }
    return systemProvider == null ? null : SpeechRecognizer.createSpeechRecognizer(context, systemProvider);
  }

  static String errorMessage(int error) {
    return switch (error) {
      case SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
          "Речь не распознана. Попробуйте ещё раз.";
      case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Проверьте доступ к микрофону";
      case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
          "Распознавание русской речи недоступно";
      default -> "Голосовой ввод недоступен. Можно открыть клавиатуру.";
    };
  }

  abstract static class Listener implements RecognitionListener {
    @Override public void onReadyForSpeech(Bundle params) {}
    @Override public void onBeginningOfSpeech() {}
    @Override public void onRmsChanged(float rms) {}
    @Override public void onBufferReceived(byte[] buffer) {}
    @Override public void onEndOfSpeech() {}
    @Override public void onPartialResults(Bundle partial) {}
    @Override public void onEvent(int type, Bundle params) {}
  }
}
