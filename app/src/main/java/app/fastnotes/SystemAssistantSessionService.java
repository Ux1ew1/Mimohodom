package app.fastnotes;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;
import android.view.View;

public final class SystemAssistantSessionService extends VoiceInteractionSessionService {
  @Override
  public VoiceInteractionSession onNewSession(Bundle args) {
    return new VoiceInteractionSession(this) {
      private AssistantPanel panel;
      private int microphoneRequest;

      @Override public View onCreateContentView() {
        panel = new AssistantPanel(getContext(), new AssistantPanel.Host() {
          @Override public void close() {
            hide();
          }

          @Override public void requestMicrophone() {
            int request = ++microphoneRequest;
            var result = new ResultReceiver(new Handler(Looper.getMainLooper())) {
              @Override protected void onReceiveResult(int granted, Bundle data) {
                if (request != microphoneRequest) return;
                setUiEnabled(true);
                panel.microphonePermission(granted == 1);
              }
            };
            try {
              startAssistantActivity(new Intent(getContext(), AssistantMicrophoneActivity.class)
                  .putExtra(AssistantMicrophoneActivity.RESULT, result));
              // The voice window otherwise covers Android's permission dialog.
              setUiEnabled(false);
            } catch (RuntimeException unavailable) {
              panel.microphonePermission(false);
            }
          }
        });
        return panel.createView(getWindow().getWindow(), false);
      }

      @Override public void onPrepareShow(Bundle args, int flags) {
        super.onPrepareShow(args, flags);
        microphoneRequest++;
        setUiEnabled(true);
      }

      @Override public void onShow(Bundle args, int flags) {
        super.onShow(args, flags);
        String origin = "Системный вызов";
        if (args != null && args.getBoolean(SystemAssistantService.FROM_LAUNCHER))
          origin = "Вызван с рабочего стола";
        else if ((flags & SHOW_SOURCE_PUSH_TO_TALK) != 0)
          origin = "Вызван аппаратной кнопкой";
        panel.show(origin, (flags & SHOW_WITH_SCREENSHOT) != 0);
        if ((flags & SHOW_SOURCE_PUSH_TO_TALK) != 0) panel.listenAfterButton();
      }

      @Override public void onHandleScreenshot(Bitmap screenshot) {
        if (panel != null) panel.receiveScreenshot(screenshot);
      }

      @Override public void onTaskFinished(Intent intent, int taskId) {
        if (intent != null && intent.getComponent() != null
            && AssistantMicrophoneActivity.class.getName().equals(intent.getComponent().getClassName())) return;
        super.onTaskFinished(intent, taskId);
      }

      @Override public void onHide() {
        microphoneRequest++;
        if (panel != null) panel.hide();
        super.onHide();
      }

      @Override public void onDestroy() {
        microphoneRequest++;
        if (panel != null) panel.hide();
        super.onDestroy();
      }
    };
  }
}
