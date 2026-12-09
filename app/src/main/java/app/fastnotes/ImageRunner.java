package app.fastnotes;

import android.content.Context;
import android.os.*;
import java.lang.ref.WeakReference;

public final class ImageRunner {
  public interface Listener {
    void imageFinished();
  }

  private static WeakReference<Listener> listener = new WeakReference<>(null);
  public static volatile boolean running;
  public static volatile long source, note;
  public static volatile String error = "";
  /** Результат «описать и дописать»: заголовок, описание и картинка, к которой оно относится. */
  public static volatile String describeTitle = "", describeText = "", describeImage = "";

  public static void listen(Listener value) {
    listener = new WeakReference<>(value);
  }

  /** Описывает картинку, ничего не сохраняя: текст возвращается через {@code describeText}. */
  public static synchronized boolean describe(
      Context c, long origin, String key, String model, String image) {
    if (running) return false;
    running = true;
    source = origin;
    note = 0;
    error = "";
    describeTitle = "";
    describeText = "";
    describeImage = "";
    Context app = c.getApplicationContext();
    new Thread(
            () -> {
              try {
                Vision.Result result =
                    ImageFiles.analyze(
                        app,
                        key,
                        model,
                        image,
                        "Кратко опиши изображение для заметки и перепиши видимый текст, если он"
                            + " есть. Не придумывай дату и время.");
                describeTitle = result.title;
                describeImage = image;
                describeText = result.summary;
              } catch (java.io.IOException e) {
                error = e.getMessage();
              } catch (Exception e) {
                error =
                    "Не удалось описать изображение. Проверьте интернет, баланс и поддержку"
                        + " изображений выбранной моделью. Запрос мог быть оплачен; повтор —"
                        + " вручную.";
              } finally {
                running = false;
                new Handler(Looper.getMainLooper())
                    .post(
                        () -> {
                          Listener l = listener.get();
                          if (l != null) l.imageFinished();
                        });
              }
            },
            "image-describe")
        .start();
    return true;
  }

  public static synchronized boolean start(
      Context c, long origin, String key, String model, String image) {
    if (running) return false;
    running = true;
    source = origin;
    note = 0;
    error = "";
    Context app = c.getApplicationContext();
    new Thread(
            () -> {
              try (Store db = new Store(app)) {
                Vision.Result result =
                    ImageFiles.analyze(
                        app,
                        key,
                        model,
                        image,
                        "Создай краткую заметку и предложи напоминание, только если на картинке"
                            + " есть дата и время события.");
                long saved;
                db.getWritableDatabase().beginTransaction();
                try {
                  saved = db.saveVision(result, image);
                  db.getWritableDatabase().setTransactionSuccessful();
                } finally {
                  db.getWritableDatabase().endTransaction();
                }
                note = saved;
              } catch (java.io.IOException e) {
                error = e.getMessage();
              } catch (android.database.sqlite.SQLiteException e) {
                android.util.Log.e("ImageRunner", "Could not save note from image", e);
                error = "Не удалось сохранить заметку по изображению.";
              } catch (Exception e) {
                error = "Не удалось обработать ответ модели. Запрос мог быть оплачен.";
              } finally {
                running = false;
                new Handler(Looper.getMainLooper())
                    .post(
                        () -> {
                          Listener l = listener.get();
                          if (l != null) l.imageFinished();
                        });
              }
            },
            "image-note")
        .start();
    return true;
  }
}
