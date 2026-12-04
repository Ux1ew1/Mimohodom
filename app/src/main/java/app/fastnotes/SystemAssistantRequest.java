package app.fastnotes;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Stores overlay messages in the ordinary chat history before requesting an answer. */
final class SystemAssistantRequest {
  private static final String KIND = "system_assistant";

  static final String SCREEN_QUESTION = "Что нужно сделать с этим скриншотом?";
  static final String SCREEN_GUIDANCE =
      "Пользователь приложил снимок всего экрана. Если непонятно, что с ним сделать,"
          + " или вопрос подходит к нескольким видимым областям или объектам, задай один"
          + " конкретный уточняющий вопрос и дождись ответа. Назови различимые варианты"
          + " по подписи или расположению. До уточнения не выбирай объект по догадке"
          + " и не предлагай изменений на основе предполагаемого выбора."
          + " Сообщение «" + SCREEN_QUESTION + "» означает, что пользователь прислал"
          + " только снимок: спроси, что он хочет сделать.";

  private SystemAssistantRequest() {}

  record Turn(long chat, long message, String text, String image, boolean usesScreenshot) {}

  static Turn save(Context context, long chat, String text, Bitmap screenshot) throws Exception {
    String query = text.trim();
    if (query.isEmpty() && screenshot == null) throw new IllegalArgumentException("Empty request");
    String image = screenshot == null ? "" : ImageFiles.saveScreenshot(context, screenshot);
    boolean saved = false;
    try (Store store = new Store(context)) {
      String title = query.isEmpty() ? "Вопрос по скриншоту" : Note.autoTitle("", query);
      if (query.isEmpty()) query = SCREEN_QUESTION;
      JSONObject origin = new JSONObject().put("kind", KIND).put("screenshot", screenshot != null);
      String body = image.isEmpty() ? query : ChatImages.attach(query, Collections.singletonList(image));
      SQLiteDatabase db = store.getWritableDatabase();
      db.beginTransaction();
      long message;
      boolean usesScreenshot;
      try {
        if (chat == 0) chat = store.newChat(title);
        message = store.message(chat, "user", body, new JSONArray(), origin);
        usesScreenshot = hasScreenshot(store.messages(chat));
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      saved = true;
      return new Turn(chat, message, query, image, usesScreenshot);
    } finally {
      if (!saved && !image.isEmpty()) ImageFiles.release(context, image);
    }
  }

  static boolean isRequest(JSONObject message) {
    return metadata(message) != null;
  }

  static boolean hasScreenshot(JSONObject message) {
    JSONObject metadata = metadata(message);
    return metadata != null && metadata.optBoolean("screenshot");
  }

  static boolean hasScreenshot(JSONArray messages) {
    for (int i = 0; i < messages.length(); i++) {
      if (hasScreenshot(messages.optJSONObject(i))) return true;
    }
    return false;
  }

  private static JSONObject metadata(JSONObject message) {
    if (message == null || !"user".equals(message.optString("role"))) return null;
    String raw = message.optString("draft");
    if (raw.isEmpty()) return null;
    try {
      JSONObject draft = new JSONObject(raw);
      return KIND.equals(draft.optString("kind")) ? draft : null;
    } catch (JSONException e) {
      return null;
    }
  }

  record Start(ChatRunner.Delivery delivery, String message, boolean needsConsent) {}

  static Start start(Context context, Turn turn, ChatRunner.Completion completion) {
    SharedPreferences settings = context.getSharedPreferences("settings", 0);
    boolean local = LocalLlm.enabled(context);
    if (local && turn.usesScreenshot()) {
      return new Start(null, "Для работы со скриншотом выберите Polza.AI в настройках.", false);
    }
    if (local && !LocalLlm.ready(context)) {
      return new Start(null, "Сначала настройте локальную модель в «Мимоходом».", false);
    }
    String key;
    try {
      key = local ? "" : Secrets.read(context);
    } catch (Exception error) {
      return new Start(null, "Не удалось прочитать API-ключ. Проверьте настройки ИИ.", false);
    }
    String model = local ? LocalLlm.modelId(context) : ChatModels.active(settings, turn.chat());
    if (!local && (key.isEmpty() || model.isEmpty())) {
      return new Start(null, "Запрос сохранён. Укажите API-ключ и модель в настройках ИИ.", false);
    }
    if (!local && !settings.getBoolean("consent", false)) {
      return new Start(null, "Polza.AI получит вопрос, последние сообщения, приложенный снимок"
          + " и найденные фрагменты заметок. Запрос оплачивается с вашего баланса.", true);
    }
    String imageModel = settings.getString("imageModel", "").trim();
    ChatRunner.Delivery delivery = ChatRunner.sendSaved(
        context, turn, key, model, ManagerAnalysis.answerTokens(settings.getInt("maxTokens", 0)),
        imageModel.isEmpty() ? Vision.DEFAULT_MODEL : imageModel, completion);
    return delivery == null
        ? new Start(null, "Запрос сохранён. Дождитесь завершения другого ответа и повторите.", false)
        : new Start(delivery, "", false);
  }
}
