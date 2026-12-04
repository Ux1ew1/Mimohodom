package app.fastnotes;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Looper;
import android.os.SystemClock;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

final class SystemAssistantStorageTest {
  private SystemAssistantStorageTest() {}

  static void run(Context context) throws Exception {
    long textChat = 0, imageChat = 0, liveChat = 0;
    String image = "";
    Bitmap bitmap = Bitmap.createBitmap(1200, 2400, Bitmap.Config.ARGB_8888);
    try (Store store = new Store(context)) {
      try {
        SystemAssistantRequest.save(context, 0, "  ", null);
        throw new AssertionError("Empty request accepted");
      } catch (IllegalArgumentException expected) {
        // The panel also keeps Send disabled for this state.
      }

      textChat = SystemAssistantRequest.save(context, 0, "  Где мой список?  ", null).chat();
      JSONArray textHistory = store.messages(textChat);
      JSONObject textMessage = textHistory.getJSONObject(0);
      require(textHistory.length() == 1 && SystemAssistantRequest.isRequest(textMessage)
          && !SystemAssistantRequest.hasScreenshot(textMessage)
          && "Где мой список?".equals(textMessage.getString("content"))
          && ChatOrigin.USER.equals(store.chatOrigin(textChat)), "Saved in normal chat history");

      String clarification = "Имеете в виду первый список или второй?";
      store.message(textChat, "assistant", clarification, new JSONArray());
      SystemAssistantRequest.Turn followUp =
          SystemAssistantRequest.save(context, textChat, "Второй", null);
      textHistory = store.messages(textChat);
      require(followUp.chat() == textChat && textHistory.length() == 3
          && clarification.equals(textHistory.getJSONObject(1).getString("content"))
          && "Второй".equals(textHistory.getJSONObject(2).getString("content"))
          && followUp.message() == textHistory.getJSONObject(2).getLong("id"),
          "Overlay follow-up uses the same chat and preserves the clarification");

      SystemAssistantRequest.Turn screenshot =
          SystemAssistantRequest.save(context, textChat, "", bitmap);
      imageChat = SystemAssistantRequest.save(context, 0, "", bitmap).chat();
      JSONArray imageHistory = store.messages(imageChat);
      JSONObject message = imageHistory.getJSONObject(0);
      ChatImages.Split saved = ChatImages.split(message.getString("content"));
      require(imageHistory.length() == 1 && SystemAssistantRequest.hasScreenshot(message)
          && saved.images.size() == 1
          && SystemAssistantRequest.SCREEN_QUESTION.equals(saved.text), "Screenshot-only message");
      image = saved.images.get(0);
      BitmapFactory.Options size = new BitmapFactory.Options();
      size.inJustDecodeBounds = true;
      BitmapFactory.decodeFile(ImageFiles.file(context, image).getPath(), size);
      require(size.outWidth == 1024 && size.outHeight == 2048, "Screenshot retains aspect ratio");

      require(screenshot.usesScreenshot() && screenshot.chat() == textChat
          && SystemAssistantRequest.save(context, textChat, "Первый заказ", null).usesScreenshot(),
          "Follow-up retains screenshot context even when the first message was text");
      require(ImageFiles.file(context, image).delete(), "Remove fixture to test unavailable image");
      ChatRunner.Delivery retry = ChatRunner.sendSaved(context, new SystemAssistantRequest.Turn(
          imageChat, message.getLong("id"), saved.text, image, true), "", Vision.DEFAULT_MODEL, 0,
          Vision.DEFAULT_MODEL, null);
      require(retry != null, "Retry accepted");
      long until = SystemClock.uptimeMillis() + 5000;
      while (ChatRunner.running != 0 && SystemClock.uptimeMillis() < until) SystemClock.sleep(20);
      require(ChatRunner.running == 0 && !retry.failure.isEmpty(), "Offline failure reported");
      require(store.messages(imageChat).length() == 1, "Retry did not duplicate the saved message");

      SystemAssistantRequest.Turn first =
          SystemAssistantRequest.save(context, 0, "Найди дубли за неделю", null);
      liveChat = first.chat();
      checkLocalAnswer(context, first);
      SystemAssistantRequest.Turn second =
          SystemAssistantRequest.save(context, liveChat, "Покажи дубликаты за год", null);
      checkLocalAnswer(context, second);
      JSONArray live = store.messages(liveChat);
      require(live.length() == 4 && live.getJSONObject(1).getString("content").contains("7 дней")
          && live.getJSONObject(3).getString("content").contains("365 дней"),
          "Two delivered answers are stored in the same chat");
    } finally {
      bitmap.recycle();
      try (Store store = new Store(context)) {
        JSONArray textHistory = store.messages(textChat);
        if (textChat != 0) store.deleteChat(textChat);
        if (imageChat != 0) store.deleteChat(imageChat);
        if (liveChat != 0) store.deleteChat(liveChat);
        for (int i = 0; i < textHistory.length(); i++) {
          for (String name : ChatImages.split(textHistory.getJSONObject(i).getString("content")).images)
            ImageFiles.release(context, name);
        }
      }
      if (!image.isEmpty()) ImageFiles.release(context, image);
    }
  }

  private static void checkLocalAnswer(Context context, SystemAssistantRequest.Turn turn)
      throws InterruptedException {
    CountDownLatch completed = new CountDownLatch(1);
    AtomicBoolean callback = new AtomicBoolean();
    ChatRunner.Delivery delivery = ChatRunner.sendSaved(context, turn, "", Vision.DEFAULT_MODEL, 0,
        Vision.DEFAULT_MODEL, result -> {
          callback.set(result.replyId > 0 && result.failure.isEmpty()
              && Looper.myLooper() == Looper.getMainLooper());
          completed.countDown();
        });
    require(delivery != null && completed.await(5, TimeUnit.SECONDS) && callback.get(),
        "Local answer reaches the overlay callback on the main thread");
  }

  private static void require(boolean condition, String detail) {
    if (!condition) throw new AssertionError(detail);
  }
}
