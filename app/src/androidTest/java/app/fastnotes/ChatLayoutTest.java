package app.fastnotes;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercises the actual chat screen using a local fixture; no model requests. */
final class ChatLayoutTest {
  private ChatLayoutTest() {}

  private static void verifyDockBlur(Instrumentation instrumentation, MainActivity screen) throws Exception {
    if (android.os.Build.VERSION.SDK_INT < 31 || !screen.getWindow().getDecorView().isHardwareAccelerated()) return;
    FutureTask<Rect> pattern = new FutureTask<>(() -> {
      View root = screen.getWindow().getDecorView();
      View notes = find(root, v -> "Заметки".equals(v.getContentDescription()) && v.isClickable());
      View add = find(root, v -> "Записать".equals(v.getContentDescription()) && v.isClickable());
      require(notes != null && add != null, "Notes and Create are available for the blur probe");
      View island = (View) notes.getParent().getParent();
      ViewGroup frame = (ViewGroup) island.getParent().getParent();
      View page = frame.getChildAt(0);
      Rect noteBounds = bounds(notes), islandBounds = bounds(island);
      int gap = bounds(add).left - noteBounds.right;
      require(gap >= 4, "Notes and Create need two interior probe pixels");
      int stripe = Math.min(6, gap - 3);
      int x = noteBounds.right + (gap - 1 - stripe) / 2;
      Rect area = new Rect(x, islandBounds.top - 10, x + stripe + 1, islandBounds.centerY() + 1);
      // Резкие полосы на странице должны исчезать только под стеклом.
      View stripes = new View(screen) {
        @Override protected void onDraw(Canvas canvas) {
          android.graphics.Paint paint = new android.graphics.Paint();
          for (int x = 0; x < getWidth(); x += 2 * stripe) {
            paint.setColor(0xFFFFFFFF);
            canvas.drawRect(x, 0, x + stripe, getHeight(), paint);
          }
        }
      };
      stripes.setBackgroundColor(0xFF000000);
      stripes.layout(0, 0, page.getWidth(), page.getHeight());
      ((ViewGroup) page).getOverlay().add(stripes);
      return area;
    });
    instrumentation.runOnMainSync(pattern);
    Rect area = pattern.get();
    instrumentation.waitForIdleSync();
    // Idle UI thread does not guarantee that the compositor has presented the new frame.
    long deadline = android.os.SystemClock.uptimeMillis() + 3000;
    do {
      Bitmap shot = Bitmap.createBitmap(area.width(), area.height(), Bitmap.Config.ARGB_8888);
      java.util.concurrent.CompletableFuture<Integer> copied = new java.util.concurrent.CompletableFuture<>();
      android.view.PixelCopy.request(screen.getWindow(), new Rect(area), shot, copied::complete,
          new android.os.Handler(android.os.Looper.getMainLooper()));
      int result = copied.get(3, java.util.concurrent.TimeUnit.SECONDS);
      try {
        if (result == android.view.PixelCopy.SUCCESS && contrast(shot, 0) > 160) {
          require(contrast(shot, shot.getHeight() - 1) < 10, "Backdrop stripes blur between dock keys");
          return;
        }
      } finally {
        shot.recycle();
      }
      android.os.SystemClock.sleep(50);
    } while (android.os.SystemClock.uptimeMillis() < deadline);
    throw new AssertionError("Stripe fixture is not visible above dock");
  }

  private static int contrast(Bitmap shot, int y) {
    return Math.abs(android.graphics.Color.green(shot.getPixel(0, y))
        - android.graphics.Color.green(shot.getPixel(shot.getWidth() - 1, y)));
  }

  static void manager(Instrumentation instrumentation) throws Exception {
    Context context = instrumentation.getTargetContext();
    require("app.fastnotes.chatuiverify".equals(context.getPackageName()), "Dedicated test variant only");
    MainActivity screen = (MainActivity) instrumentation.startActivitySync(new Intent(context, MainActivity.class)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("manager", true));
    try {
      instrumentation.waitForIdleSync();
      verifyDockBlur(instrumentation, screen);
      FutureTask<Void> checks = new FutureTask<>(() -> {
        View root = screen.getWindow().getDecorView();
        TextView title = text(root, "Помощник");
        TextView run = text(root, "Проверить заметки");
        require(title.getHeight() > 0 && run.getWidth() > 0 && run.isClickable(), "Dashboard has its title and check action");
        text(root, "История проверок");
        text(root, "Предложения");
        View notes = find(root, view -> "Заметки".equals(view.getContentDescription()) && view.isClickable());
        View add = find(root, view -> "Записать".equals(view.getContentDescription()) && view.isClickable());
        View chats = find(root, view -> "ИИ-чат".equals(view.getContentDescription()) && view.isClickable());
        View more = find(root, view -> "Ещё".equals(view.getContentDescription()) && view.isClickable());
        require(notes != null && add != null && chats != null && more != null, "Four dock controls are available");
        require(notes.getParent() == add.getParent() && add.getParent() == chats.getParent()
            && notes.getParent() != more.getParent(), "Three controls share the island, More is detached");
        View island = (View) notes.getParent().getParent();
        require(bounds(island).right < bounds(more).left, "Visible gap separates the island and More");
        Bitmap glass = Bitmap.createBitmap(island.getWidth(), island.getHeight(), Bitmap.Config.ARGB_8888);
        island.getBackground().draw(new Canvas(glass));
        int upper = glass.getPixel(glass.getWidth() / 2, glass.getHeight() / 4);
        int lower = glass.getPixel(glass.getWidth() / 2, glass.getHeight() * 3 / 4);
        glass.recycle();
        require((upper >>> 24) < 225 && (lower >>> 24) < 225 && upper != lower,
            "Island has a translucent face with a subtle light gradient");
        for (View key : new View[] {notes, add, chats, more}) {
          Bitmap face = Bitmap.createBitmap(key.getWidth(), key.getHeight(), Bitmap.Config.ARGB_8888);
          key.getBackground().draw(new Canvas(face));
          int x = face.getWidth() / 2;
          int top = face.getPixel(x, 0);
          int bottom = face.getPixel(x, face.getHeight() - 1);
          face.recycle();
          require(android.graphics.Color.green(top) > android.graphics.Color.green(bottom) + 10,
              "Upper glass rim catches the light: " + key.getContentDescription());
        }
        View shortcut = find(root, view -> "Открыть журнал помощника".equals(view.getContentDescription()));
        require(shortcut != null && shortcut.isClickable(), "Journal is moved to a dedicated top shortcut");
        require(shortcut.performClick(), "Journal opens");
        text(root, "Журнал помощника");
        require(find(root, view -> view instanceof TextView value && "Предложения".contentEquals(value.getText())) == null,
            "Journal is not part of the proposal list");
        screen.onBackPressed();
        text(root, "Предложения");
        java.lang.reflect.Method open = MainActivity.class.getDeclaredMethod("openSettings", String.class);
        open.setAccessible(true);
        open.invoke(screen, "settings.app");
        String[] effects = {"Размытие фона", "Адаптивная прозрачность", "Бумажное зерно",
            "Свет под пальцем", "Блики по краям", "Свечение кнопки «+»"};
        for (boolean enabled : new boolean[] {false, true}) {
          for (String label : effects) {
            android.widget.Switch control = (android.widget.Switch) text(root, label);
            if (!control.isEnabled()) continue;
            require(control.isChecked() != enabled, "Independent switch: " + label);
            control.performClick();
            require(control.isChecked() == enabled, "Toggle: " + label);
          }
          open.invoke(screen, "settings.app");
          for (String label : effects) {
            android.widget.Switch control = (android.widget.Switch) text(root, label);
            require(!control.isEnabled() || control.isChecked() == enabled, "Saved: " + label);
          }
        }
        return null;
      });
      instrumentation.runOnMainSync(checks);
      checks.get();
    } finally {
      instrumentation.runOnMainSync(screen::finish);
    }
  }

  static void run(Instrumentation instrumentation, boolean capture) throws Exception {
    Context context = instrumentation.getTargetContext();
    require("app.fastnotes.chatuiverify".equals(context.getPackageName()),
        "Run chat layout checks only in the dedicated .chatuiverify variant");
    SharedPreferences prefs = context.getSharedPreferences("settings", 0);
    Object local = prefs.getAll().get("localLlm");
    String draft = "Текст черновика";
    String prompt = "Купить мандарины";
    String answer = "Добавлю задачу «Купить мандарины» в папку «Покупки».";
    String model = "qwen/qwen4-max";
    String caption = "Подпись к фото";
    String replyWithSource = "Нашёл запись";
    String sourceTitle = "Проверочный источник";
    String longMessage = "Длинное сообщение ".repeat(12).trim();
    try (Store db = new Store(context)) {
      long id = db.newChat(prompt);
      long sourceId = capture ? 0 : db.save(0, sourceTitle, "Локальная заметка для проверки", 0);
      String modelKey = "chatModel." + id;
      String draftKey = "chatDraft." + id;
      MainActivity activity = null;
      try {
        db.message(id, "user", prompt, new JSONArray());
        db.message(id, "assistant", answer, new JSONArray());
        if (!capture) {
          db.message(id, "user", longMessage, new JSONArray());
          db.message(id, "user", ChatImages.attach(caption, java.util.List.of("layout-fixture.jpg")),
              new JSONArray());
          db.message(id, "assistant", replyWithSource, new JSONArray().put(new JSONObject()
              .put("id", sourceId).put("title", sourceTitle)));
        }
        db.message(id, "assistant", "Как продвигается?\n[[ask:Сделано|В процессе|Отложить|Не актуально]]",
            new JSONArray());
        prefs.edit().putBoolean("localLlm", false).putString(modelKey, model)
            .putString(draftKey, draft).commit();
        activity = (MainActivity) instrumentation.startActivitySync(
            new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("chat", id));
        instrumentation.waitForIdleSync();
        MainActivity screen = activity;
        FutureTask<Void> checks = new FutureTask<>(() -> {
          View root = screen.getWindow().getDecorView();
          TextView selector = text(root, model);
          View tracks = (View) selector.getParent();
          require(selector.isClickable() && selector.getCompoundDrawablesRelative()[2] != null
              && selector.getWidth() < tracks.getWidth() - tracks.getPaddingStart() - tracks.getPaddingEnd(),
              "Model selector is clickable and does not span the chat");
          TextView user = text(root, prompt, false);
          TextView assistant = text(root, answer);
          View userBubble = (View) user.getParent();
          View assistantBubble = (View) assistant.getParent();
          View userLabel = text(root, "Вы");
          View assistantLabel = text(root, "Помощник");
          require(bounds(userLabel).bottom <= bounds(userBubble).top
              && bounds(assistantLabel).bottom <= bounds(assistantBubble).top,
              "Speaker labels sit above the bubbles");
          require(bounds(userBubble).right > bounds(assistantBubble).right
              && bounds(userBubble).left > bounds(assistantBubble).left,
              "User bubble is on the right, assistant bubble is on the left");
          View input = find(root, view -> view instanceof EditText);
          View attach = find(root, view -> "Прикрепить изображение".contentEquals(
              view.getContentDescription() == null ? "" : view.getContentDescription()));
          View send = find(root, view -> "Отправить".contentEquals(
              view.getContentDescription() == null ? "" : view.getContentDescription()));
          require(input instanceof EditText edit && draft.contentEquals(edit.getText()),
              "Composer restores the existing draft");
          require(attach != null && send != null && attach.isClickable() && send.isClickable()
              && attach.getParent() == input.getParent() && send.getParent() == input.getParent()
              && ((View) input.getParent()).getBackground() != null && input.getBackground() == null,
              "Attachment, input and send share one composer surface");
          if (!capture) {
            TextView wrapped = text(root, longMessage);
            require(wrapped.getLineCount() > 1, "Long message wraps inside the chat");
            TextView captionView = text(root, caption);
            View bubble = (View) captionView.getParent();
            View strip = find(bubble, view -> view instanceof android.widget.HorizontalScrollView);
            require(strip != null && strip.getWidth() > 4 * captionView.getTextSize()
                && captionView.getLineCount() == 1, "Image and caption have a usable width");
            TextView source = text(root, sourceTitle);
            require(source.getWidth() >= source.getPaint().measureText(sourceTitle),
                "A short reply leaves enough room for its source row");
          }
          View list = null;
          int previousBottom = 0;
          for (String option : new String[] {"Сделано", "В процессе", "Отложить", "Не актуально"}) {
            TextView choice = text(root, option);
            require(choice.isClickable() && choice.getHeight() >= 48 * choice.getResources().getDisplayMetrics().density - 1
                && bounds(choice).top >= previousBottom, "Every quick reply is a full-size visible row: " + option);
            if (list == null) list = (View) choice.getParent();
            require(choice.getParent() == list, "Quick replies belong to one visual group");
            previousBottom = bounds(choice).bottom;
          }
          ((EditText) input).setText("");
          return null;
        });
        instrumentation.runOnMainSync(checks);
        checks.get();
        instrumentation.waitForIdleSync();
        if (!capture) verifyStages(instrumentation, screen);
        if (capture) {
          FutureTask<Bitmap> screenshot = new FutureTask<>(() -> {
            View root = screen.getWindow().getDecorView();
            Bitmap bitmap = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
            root.draw(new Canvas(bitmap));
            return bitmap;
          });
          instrumentation.runOnMainSync(screenshot);
          Bitmap bitmap = screenshot.get();
          try (FileOutputStream stream = new FileOutputStream(new File(context.getCacheDir(), "chat-layout.png"))) {
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream), "Save the chat screenshot");
          } finally {
            bitmap.recycle();
          }
        }
      } finally {
        if (activity != null) {
          MainActivity screen = activity;
          instrumentation.runOnMainSync(screen::finish);
          instrumentation.waitForIdleSync();
        }
        db.deleteChat(id);
        if (sourceId > 0) db.delete(sourceId);
        SharedPreferences.Editor restore = prefs.edit().remove(modelKey).remove(draftKey);
        if (local instanceof Boolean enabled) restore.putBoolean("localLlm", enabled);
        else restore.remove("localLlm");
        restore.commit();
      }
    }
    if (capture) {
      String theme = prefs.getString("theme", null);
      try {
        prefs.edit().putString("theme", "light").commit();
        verifyComposed(instrumentation, context, "chat-composed.png");
        prefs.edit().putString("theme", "dark").commit();
        verifyComposed(instrumentation, context, "chat-composed-dark.png");
      } finally {
        prefs.edit().putString("theme", theme).commit();
      }
    } else {
      verifyComposed(instrumentation, context, null);
      verifyComposedSources(instrumentation, context);
    }
  }

  private static void verifyComposed(Instrumentation instrumentation, Context context, String screenshot)
      throws Exception {
    String lead = "По датированным записям: ноябрь — 5 470 ₽.";
    String aside = "3 000 ₽ без даты не входят в месячный итог.";
    String foldTitle = "Как посчитано";
    String sourceTitle = "Чаевые за ноябрь";
    String calculation = "Расчёт по датам из заметки ";
    String plain = "Короткий ответ без оформления.";
    String invalid = "Повреждённая карта.\n\nЭтот текст остаётся целиком.";
    String citationOnly = "Текст после недоступной ссылки.";
    try (Store db = new Store(context)) {
      long chat = db.newChat("Сколько чаевых за ноябрь?");
      long source = db.save(0, sourceTitle, "Записи за ноябрь", 0);
      MainActivity screen = null;
      try {
        db.message(chat, "user", "Сколько чаевых за ноябрь?", new JSONArray());
        String details = calculation + "[[note:" + source + "]].";
        String complete = lead + "\n\n" + aside + "\n\n" + details;
        String presentation = """
            {"v":1,"blocks":[{"kind":"lead","n":1},{"kind":"aside","n":1,"title":"Без даты"},
            {"kind":"fold","n":1,"title":"Как посчитано"}]}
            """;
        db.message(chat, "assistant", complete, new JSONArray().put(new JSONObject()
            .put("id", source).put("title", sourceTitle)), null, presentation,
            "qwen/qwen4-max · 4394 токенов · 1.15107299 ₽");
        if (screenshot == null) {
          db.message(chat, "assistant", plain, new JSONArray());
          db.message(chat, "assistant", invalid, new JSONArray(), null,
              "{\"v\":1,\"blocks\":[{\"kind\":\"fold\",\"n\":2,\"title\":\"Не показывать\"}]}", "");
          db.message(chat, "assistant", "[[note:" + Long.MAX_VALUE + "]]\n\n" + citationOnly,
              new JSONArray(), null, """
              {"v":1,"blocks":[{"kind":"lead","n":1},{"kind":"fold","n":1,"title":"Скрытый текст"}]}
              """, "");
        }
        screen = openChat(instrumentation, context, chat);
        View root = screen.getWindow().getDecorView();
        onUi(instrumentation, () -> {
          TextView toggle = text(root, foldTitle);
          require(toggle.isClickable() && hasGeometry(toggle), "Fold is tappable while collapsed");
          require(hasGeometry(text(root, lead)) && hasGeometry(text(root, aside))
              && hasGeometry(text(root, "Без даты")), "Summary and caveat are visible without expanding");
          require(hasGeometry(text(root, sourceTitle)), "A single source row is open by default");
          require(!text(root, calculation + "«" + sourceTitle + "».").isShown(), "Calculation starts hidden");
          if (screenshot == null) {
            require(hasGeometry(text(root, plain)), "Short plain reply remains visible");
            require(hasGeometry(text(root, invalid)), "Invalid presentation preserves the full Markdown");
            require(find(root, v -> v instanceof TextView t && "Не показывать".contentEquals(t.getText())) == null,
                "Invalid presentation does not add a disclosure");
            View fallback = find(root, v -> v instanceof TextView t && t.getText().toString().trim().equals(citationOnly));
            require(fallback != null && hasGeometry(fallback),
                "A filtered citation cannot leave the only readable text behind a fold");
          }
          require(toggle.performClick(), "Tap the fold header");
          return null;
        });
        onUi(instrumentation, () -> {
          relayout(root);
          TextView detail = text(root, calculation + "«" + sourceTitle + "».");
          require(hasGeometry(detail) && bounds(detail).top >= bounds(text(root, foldTitle)).bottom,
              "Expanding the fold lays out its Markdown after the heading");
          require(detail.getText() instanceof android.text.Spanned spans
              && spans.getSpans(0, spans.length(), android.text.style.ClickableSpan.class).length == 1,
              "Expanded Markdown retains the source link");
          require(hasGeometry(text(root, lead)) && hasGeometry(text(root, sourceTitle)),
              "Lead and source row remain visible when expanded");
          require(text(root, foldTitle).performClick(), "Collapse the calculation again");
          return null;
        });
        onUi(instrumentation, () -> {
          relayout(root);
          require(!text(root, calculation + "«" + sourceTitle + "».").isShown()
              && hasGeometry(text(root, lead)) && hasGeometry(text(root, sourceTitle)),
              "Collapsing the fold hides only the calculation");
          return null;
        });
        if (screenshot != null) captureComposed(instrumentation, context, root, screenshot);
      } finally {
        closeChat(instrumentation, screen);
        db.deleteChat(chat);
        db.delete(source);
      }
    }
  }

  private static void verifyComposedSources(Instrumentation instrumentation, Context context)
      throws Exception {
    String sharedTitle = "Одинаковое название";
    String contextTitle = "Фоновый источник";
    String privateTitle = "Закрытый источник";
    String providerUsage = "qwen/qwen4-max · 4394 токенов · 1.15107299 ₽";
    String references = "Связанные записи";
    String sourcesLabel = "Источники (2)";
    String requestLabel = "Детали запроса";
    try (Store db = new Store(context)) {
      FolderStore folders = new FolderStore(db);
      long chat = db.newChat("Какие покупки запланированы?");
      long other = db.newChat("Без статистики");
      long first = db.save(0, sharedTitle, "Первая заметка", 0);
      long second = db.save(0, sharedTitle, "Вторая заметка", 0);
      long contextOnly = db.save(0, contextTitle, "Используется в качестве контекста", 0);
      long blocked = db.save(0, privateTitle, "Перенесена в инкогнито", 0);
      long folder = folders.create("Изолированное инкогнито", false);
      MainActivity screen = null;
      long oldUsageChat = ChatRunner.usageChat;
      String oldUsage = ChatRunner.usage;
      try {
        String list = "- Щётка\n- Масло\n- Салфетки";
        String answer = list + "\n\nЗаметки [[note:" + first + "]] и [[note:" + contextOnly + "]]."
            + "\n\nНедоступные записи [[note:" + blocked + "]][[note:" + Long.MAX_VALUE + "]]."
            + "\n\nПроверить размер щётки.";
        JSONArray sources = new JSONArray().put(new JSONObject().put("id", first).put("title", sharedTitle))
            .put(new JSONObject().put("id", second).put("title", sharedTitle))
            .put(new JSONObject().put("id", first).put("title", sharedTitle))
            .put(new JSONObject().put("id", contextOnly).put("title", contextTitle).put("contextOnly", true))
            .put(new JSONObject().put("id", blocked).put("title", privateTitle));
        db.message(chat, "assistant", answer, sources, null, """
            {"v":1,"blocks":[{"kind":"list","n":1},{"kind":"fold","n":2,"title":"Связанные записи"},
            {"kind":"fold","n":1,"title":"Что уточнить"}]}
            """, providerUsage);
        db.message(other, "assistant", "Ответ в другом чате.", new JSONArray());
        folders.move(blocked, folder);
        folders.setIncognito(folder, true);
        ChatRunner.usageChat = chat;
        ChatRunner.usage = providerUsage;
        screen = openChat(instrumentation, context, chat);
        View root = screen.getWindow().getDecorView();
        onUi(instrumentation, () -> {
          require(hasGeometry(text(root, "• Щётка\n• Масло\n• Салфетки")), "List uses the existing Markdown renderer");
          require(hasGeometry(text(root, sourcesLabel)), "Find the source disclosure");
          require(sourceRows(root, sharedTitle).size() == 2
              && sourceRows(root, sharedTitle).stream().noneMatch(View::isShown),
              "Two same-title sources start collapsed; duplicate IDs do not add rows");
          require(hasGeometry(text(root, requestLabel)) && !text(root, providerUsage).isShown()
              && findAll(root, v -> v instanceof TextView t && providerUsage.contentEquals(t.getText())).size() == 1,
              "Usage is hidden and the legacy footer is not duplicated");
          require(text(root, sourcesLabel).performClick(), "Expand source rows");
          require(text(root, references).performClick(), "Expand inline source links");
          require(text(root, requestLabel).performClick(), "Expand provider usage");
          return null;
        });
        onUi(instrumentation, () -> {
          relayout(root);
          var rows = sourceRows(root, sharedTitle);
          require(rows.size() == 2 && rows.stream().allMatch(row -> hasGeometry(row) && row.isClickable())
              && bounds(rows.get(0)).bottom <= bounds(rows.get(1)).top, "Two distinct source rows lay out vertically");
          require(sourceRows(root, contextTitle).isEmpty() && sourceRows(root, privateTitle).isEmpty(),
              "Context-only and blocked sources do not get rows");
          TextView links = text(root, "Заметки «" + sharedTitle + "» и «" + contextTitle
              + "».\n\nНедоступные записи .");
          require(hasGeometry(links) && links.getText() instanceof android.text.Spanned spans
              && spans.getSpans(0, spans.length(), android.text.style.ClickableSpan.class).length == 2,
              "Allowed context keeps its inline link; blocked and foreign IDs cannot become links");
          require(hasGeometry(text(root, providerUsage)), "Expanded provider usage has a layout");
          require(!text(root, "Проверить размер щётки.").isShown(), "Other folds stay closed independently");
          return null;
        });
        folders.move(first, folder);
        onUi(instrumentation, () -> {
          TextView links = text(root, "Заметки «" + sharedTitle + "» и «" + contextTitle
              + "».\n\nНедоступные записи .");
          android.text.Spanned spans = (android.text.Spanned) links.getText();
          int link = spans.toString().indexOf(sharedTitle);
          spans.getSpans(link, link + 1, android.text.style.ClickableSpan.class)[0].onClick(links);
          sourceRows(root, sharedTitle).get(0).performClick();
          require(hasGeometry(text(root, sourcesLabel)), "A source blocked after render cannot open from either link or row");
          return null;
        });
        closeChat(instrumentation, screen);
        screen = null;
        db.message(chat, "user", "А что дальше?", new JSONArray());
        screen = openChat(instrumentation, context, chat);
        View reopened = screen.getWindow().getDecorView();
        onUi(instrumentation, () -> {
          require(hasGeometry(text(reopened, requestLabel)) && !text(reopened, providerUsage).isShown(),
              "Stored provider usage survives reopening, collapsed by default");
          require(findAll(reopened, v -> v instanceof TextView row && providerUsage.contentEquals(row.getText())).size() == 1,
              "A later user turn cannot duplicate an earlier request's usage");
          require(text(reopened, requestLabel).performClick(), "Reopen stored provider usage");
          return null;
        });
        onUi(instrumentation, () -> {
          relayout(reopened);
          require(hasGeometry(text(reopened, providerUsage)), "Reopened chat shows the exact stored usage");
          return null;
        });
        closeChat(instrumentation, screen);
        screen = null;
        screen = openChat(instrumentation, context, other);
        View otherRoot = screen.getWindow().getDecorView();
        onUi(instrumentation, () -> {
          require(find(otherRoot, v -> v instanceof TextView t && requestLabel.contentEquals(t.getText())) == null,
              "A different chat has no request details");
          return null;
        });
      } finally {
        closeChat(instrumentation, screen);
        ChatRunner.usageChat = oldUsageChat;
        ChatRunner.usage = oldUsage;
        db.deleteChat(chat);
        db.deleteChat(other);
        for (long note : new long[] {first, second, contextOnly, blocked}) db.delete(note);
        folders.delete(folder);
      }
    }
  }

  private static java.util.List<View> sourceRows(View root, String title) {
    return findAll(root, v -> ("Открыть заметку: " + title).equals(v.getContentDescription()));
  }

  private static java.util.List<View> findAll(View root, java.util.function.Predicate<View> match) {
    java.util.List<View> found = new java.util.ArrayList<>();
    collect(root, match, found);
    return found;
  }

  private static void collect(View view, java.util.function.Predicate<View> match, java.util.List<View> found) {
    if (match.test(view)) found.add(view);
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) collect(group.getChildAt(i), match, found);
    }
  }

  private static MainActivity openChat(Instrumentation instrumentation, Context context, long chat) {
    MainActivity screen = (MainActivity) instrumentation.startActivitySync(
        new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("chat", chat));
    instrumentation.waitForIdleSync();
    return screen;
  }

  private static void closeChat(Instrumentation instrumentation, MainActivity screen) {
    if (screen != null) {
      instrumentation.runOnMainSync(screen::finish);
      instrumentation.waitForIdleSync();
    }
  }

  private static <T> T onUi(Instrumentation instrumentation, java.util.concurrent.Callable<T> action)
      throws Exception {
    instrumentation.waitForIdleSync();
    FutureTask<T> task = new FutureTask<>(action);
    instrumentation.runOnMainSync(task);
    return task.get();
  }

  private static boolean hasGeometry(View view) {
    return view.isShown() && view.getWidth() > 0 && view.getHeight() > 0;
  }

  private static void relayout(View root) {
    root.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
    root.layout(root.getLeft(), root.getTop(), root.getRight(), root.getBottom());
  }

  private static void captureComposed(Instrumentation instrumentation, Context context, View root, String fileName)
      throws Exception {
    Bitmap bitmap = onUi(instrumentation, () -> {
      Bitmap image = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
      root.draw(new Canvas(image));
      return image;
    });
    try (FileOutputStream stream = new FileOutputStream(new File(context.getCacheDir(), fileName))) {
      require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream), "Save the composed chat screenshot");
    } finally {
      bitmap.recycle();
    }
  }

  private static void verifyStages(Instrumentation instrumentation, MainActivity screen) throws Exception {
    var render = MainActivity.class.getDeclaredMethod("chatStages", LinearLayout.class, ChatRunner.Delivery.class);
    var stop = MainActivity.class.getDeclaredMethod("stopChatMotion");
    render.setAccessible(true);
    stop.setAccessible(true);
    ChatRunner.Delivery delivery = new ChatRunner.Delivery();
    var motion = MainActivity.class.getDeclaredField("chatMotion");
    motion.setAccessible(true);
    FutureTask<Void> timeline = new FutureTask<>(() -> {
      View panel = (View) render.invoke(screen, new LinearLayout(screen), delivery);
      require(text(panel, "Отправка").isSelected() && !text(panel, "Обработка").isSelected(),
          "The current step is marked while sending");
      text(panel, "Получение ответа");
      android.animation.ValueAnimator animation = (android.animation.ValueAnimator) motion.get(screen);
      delivery.processing = true;
      animation.setCurrentPlayTime(500);
      require(text(panel, "Обработка").isSelected() && !text(panel, "Отправка").isSelected(),
          "The active marker follows the processing state");
      return null;
    });
    try {
      // Allow the minimum send-state dwell before advancing this detached test animator.
      android.os.SystemClock.sleep(300);
      instrumentation.runOnMainSync(timeline);
      timeline.get();
      FutureTask<Void> received = new FutureTask<>(() -> {
        View completed = (View) render.invoke(screen, new LinearLayout(screen), null);
        require(text(completed, "Ответ получен").isSelected(), "Receipt highlights the last step");
        return null;
      });
      instrumentation.runOnMainSync(received);
      received.get();
    } finally {
      FutureTask<Object> cancel = new FutureTask<>(() -> stop.invoke(screen));
      instrumentation.runOnMainSync(cancel);
      cancel.get();
    }
  }

  private static TextView text(View root, String value) {
    return text(root, value, true);
  }

  private static TextView text(View root, String value, boolean includeTitle) {
    View found = find(root, view -> view instanceof TextView text && value.contentEquals(text.getText())
        && (includeTitle || view.isClickable()));
    require(found != null, "Missing chat text: " + value);
    return (TextView) found;
  }

  private static View find(View view, java.util.function.Predicate<View> match) {
    if (match.test(view)) return view;
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        View child = find(group.getChildAt(i), match);
        if (child != null) return child;
      }
    }
    return null;
  }

  private static Rect bounds(View view) {
    int[] at = new int[2];
    view.getLocationInWindow(at);
    return new Rect(at[0], at[1], at[0] + view.getWidth(), at[1] + view.getHeight());
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }
}
