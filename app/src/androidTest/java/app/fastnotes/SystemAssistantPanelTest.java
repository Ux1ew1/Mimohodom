package app.fastnotes;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.animation.ValueAnimator;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import org.json.JSONArray;

/** Run with Мимоходом selected as the default assistant on a disposable Android 14 emulator. */
final class SystemAssistantPanelTest {
  private SystemAssistantPanelTest() {}

  static void run(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    SharedPreferences settings = context.getSharedPreferences("settings", 0);
    boolean wasLocal = settings.getBoolean("localLlm", false);
    String engine = settings.getString("localEngine", "gguf");
    // Both requests use ChatRunner's local duplicate finder and never reach a model.
    settings.edit().putBoolean("localLlm", true).putString("localEngine", "aicore").commit();
    UiAutomation ui = instrumentation.getUiAutomation();
    AccessibilityServiceInfo info = ui.getServiceInfo();
    info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
    ui.setServiceInfo(info);
    String first = "Найди дубли за неделю · " + SystemClock.uptimeMillis();
    String title = Note.autoTitle("", first);
    try (Store store = new Store(context)) {
      try {
        shell(ui, "am start -W -a android.settings.SETTINGS");
        shell(ui, "input keyevent 219");
        find(ui, "Напишите вопрос");
        find(ui, "Микрофон");
        var initial = ui.getRootInActiveWindow();
        require(findNode(initial, "Системный вызов") == null
            && findNode(initial, "Напомнить завтра в 09:00") == null,
            "The panel opens directly in text chat");
        send(ui, first);
        String revealed = find(ui, "За ").getText().toString();
        find(ui, "За последние 7 дней");
        send(ui, "Покажи дубликаты за год");
        find(ui, "За последние 365 дней");
        require(ui.getRootInActiveWindow().getPackageName().toString().equals(context.getPackageName()),
            "The assistant panel receives both replies");
        require(find(ui, "Закрыть").performAction(AccessibilityNodeInfo.ACTION_CLICK),
            "Close the assistant panel");
        boolean restored = false;
        for (int i = 0; i < 50 && !restored; i++) {
          AccessibilityNodeInfo root = ui.getRootInActiveWindow();
          restored = root != null && "com.android.settings".contentEquals(root.getPackageName());
          if (!restored) SystemClock.sleep(100);
        }
        require(restored, "Closing returns to Android Settings");
        long matching = 0;
        for (String[] row : store.chats()) {
          if (!title.equals(row[1])) continue;
          matching++;
          JSONArray history = store.messages(Long.parseLong(row[0]));
          require(history.length() == 4 && "assistant".equals(history.getJSONObject(3).getString("role")),
              "History contains both turns and answers");
          if (ValueAnimator.areAnimatorsEnabled()) {
            String answer = history.getJSONObject(1).getString("content");
            require(answer.startsWith(revealed) && revealed.length() < answer.length(),
                "An incomplete reply was visible before the finished text");
          }
        }
        require(matching == 1, "Both turns appear under one chat");
      } finally {
        for (String[] row : store.chats()) {
          if (title.equals(row[1])) store.deleteChat(Long.parseLong(row[0]));
        }
      }
    } finally {
      settings.edit().putBoolean("localLlm", wasLocal).putString("localEngine", engine).commit();
    }
  }

  private static void send(UiAutomation ui, String text) {
    AccessibilityNodeInfo input = find(ui, "Напишите вопрос");
    Bundle value = new Bundle();
    value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
    require(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value), "Type into the panel");
    require(find(ui, "Отправить").performAction(AccessibilityNodeInfo.ACTION_CLICK), "Send in panel");
  }

  private static AccessibilityNodeInfo find(UiAutomation ui, String text) {
    for (int i = 0; i < 60; i++) {
      for (var window : ui.getWindows()) {
        AccessibilityNodeInfo match = findNode(window.getRoot(), text);
        if (match != null) return match;
      }
      SystemClock.sleep(30);
    }
    throw new AssertionError("Missing in panel: " + text);
  }

  private static AccessibilityNodeInfo findNode(AccessibilityNodeInfo node, String text) {
    if (node == null || !node.isVisibleToUser()) return null;
    if (contains(node.getText(), text) || contains(node.getContentDescription(), text)
        || contains(node.getHintText(), text)) return node;
    for (int i = 0; i < node.getChildCount(); i++) {
      AccessibilityNodeInfo child = findNode(node.getChild(i), text);
      if (child != null) return child;
    }
    return null;
  }

  private static boolean contains(CharSequence value, String text) {
    return value != null && value.toString().contains(text);
  }

  private static void shell(UiAutomation ui, String command) throws Exception {
    try (var output = new ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command))) {
      byte[] buffer = new byte[512];
      while (output.read(buffer) != -1) {}
    }
  }

  private static void require(boolean condition, String detail) {
    if (!condition) throw new AssertionError(detail);
  }
}
