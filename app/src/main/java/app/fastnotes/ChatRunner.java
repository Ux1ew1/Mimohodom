package app.fastnotes;

import android.content.Context;
import android.os.*;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.json.*;

/** A request survives Activity recreation; never retries a paid request automatically. */
public final class ChatRunner {
  public interface Listener {
    void changed();
  }

  interface Completion {
    void completed(Delivery delivery);
  }

  static final class Delivery {
    final long startedAt = SystemClock.uptimeMillis();
    volatile boolean processing;
    volatile boolean finished;
    long replyId;
    String failure = "";
  }

  private static final ExecutorService worker = Executors.newSingleThreadExecutor();
  private static WeakReference<Listener> listener = new WeakReference<>(null);
  public static volatile long running = 0, errorChat = 0, usageChat = 0;
  public static volatile String error = "", usage = "";
  public static final java.util.concurrent.atomic.AtomicLong createdNote =
      new java.util.concurrent.atomic.AtomicLong();

  public static void listen(Listener l) {
    listener = new WeakReference<>(l);
  }

  static void changed() {
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              Listener l = listener.get();
              if (l != null) l.changed();
            });
  }

  public static synchronized void send(
      Context context, long chat, String key, String model, String query, int maxTokens) {
    send(context, chat, key, model, query, maxTokens, "");
  }

  public static synchronized void send(
      Context context,
      long chat,
      String key,
      String model,
      String query,
      int maxTokens,
      String image) {
    send(context, chat, key, model, query, maxTokens, image, "");
  }

  /** Текст запроса, когда пользователь приложил картинки и ничего не написал. */
  public static final String NOTE_QUERY = "Создай краткую заметку по изображению";

  /**
   * {@code image} — картинки, приложенные к этому сообщению (имена через запятую). Они остаются в
   * чате: в каждый следующий запрос уходят последние картинки чата, так что присылать их заново
   * не нужно. {@code imageModel} — модель для запросов с картинками; пусто — обычная модель.
   */
  static synchronized Delivery send(
      Context context,
      long chat,
      String key,
      String model,
      String query,
      int maxTokens,
      String image,
      String imageModel) {
    return send(context, chat, key, model, query, maxTokens, image, imageModel, 0, null);
  }

  static Delivery sendSaved(Context context, SystemAssistantRequest.Turn turn, String key,
      String model, int maxTokens, String imageModel, Completion completion) {
    return send(context, turn.chat(), key, model, turn.text(), maxTokens, turn.image(), imageModel,
        turn.message(), completion);
  }

  private static synchronized Delivery send(Context context, long chat, String key, String model,
      String query, int maxTokens, String image, String imageModel, long savedMessage,
      Completion completion) {
    if (running != 0) return null;
    Delivery delivery = new Delivery();
    running = chat;
    error = "";
    errorChat = 0;
    usage = "";
    Context app = context.getApplicationContext();
    boolean local = LocalLlm.enabled(context);
    worker.execute(
        () -> {
          long replyId = 0;
          try (Store store = new Store(app, local)) {
            // Чат начат помощником (вопрос «как дела»): помнит факты из ответов.
            String origin = store.chatOrigin(chat);
            boolean checkin = ChatOrigin.AGENT.equals(origin);
            JSONArray history = store.messages(chat);
            boolean assistantScreenshot = SystemAssistantRequest.hasScreenshot(history);
            String stored = ChatImages.attach(query, ImageList.parse(image));
            String currentContent = stored;
            boolean fresh = !image.isEmpty();
            long messageId;
            if (savedMessage > 0) {
              JSONObject last = history.optJSONObject(history.length() - 1);
              if (!SystemAssistantRequest.isRequest(last) || last.optLong("id") != savedMessage)
                throw new java.io.IOException("Диалог изменился. Откройте его в истории чатов.");
              currentContent = last.getString("content");
              messageId = savedMessage;
              history.remove(history.length() - 1);
            } else if (history.length() > 0) {
              JSONObject last = history.getJSONObject(history.length() - 1);
              String lastBody = last.getString("content");
              // Повтор после ошибки: то же сообщение уже записано, второй раз не добавляем.
              if (last.getString("role").equals("user")
                  && (lastBody.equals(stored)
                      || (!fresh && ChatImages.split(lastBody).text.equals(query)))) {
                currentContent = lastBody;
                messageId = last.getLong("id");
                history.remove(history.length() - 1);
              } else messageId = store.message(chat, "user", stored, new JSONArray());
            } else messageId = store.message(chat, "user", stored, new JSONArray());
            var settings = app.getSharedPreferences("settings", 0);
            // Картинки теперь принадлежат чату (записаны в сообщении), черновик вложения не нужен.
            if (fresh && image.equals(settings.getString("chatImage." + chat, "")))
              settings.edit().remove("chatImage." + chat).apply();
            delivery.processing = true;
            changed();
            if (assistantScreenshot && local)
              throw new java.io.IOException("Для работы со скриншотом выберите Polza.AI в настройках.");
            long planNote = store.chatNote(chat);
            if (planNote > 0 && !store.aiAllowed(planNote))
              throw new java.io.IOException("Заметка недоступна для обсуждения с ИИ.");
            long reminderSource = settings.getLong("reminderSource", 0);
            if (query.startsWith(ReminderBatch.REQUEST) && reminderSource > 0
                && !store.aiAllowed(reminderSource))
              throw new java.io.IOException("Заметка недоступна для ИИ.");
            int historySize = history.length();
            history = store.aiHistory(history);
            boolean sameContext = historySize == history.length();
            if (ChatOrigin.PLAN.equals(origin) && planNote <= 0)
              throw new java.io.IOException("Заметка этого чата недоступна.");
            if (planNote > 0 && (local || ChatOrigin.PLAN.equals(origin))) {
              replyId = planReply(store, chat, planNote, model, query, history,
                  local ? PlanChat.MAX_TOKENS : maxTokens, payload -> store.complete(key, payload));
              return;
            }
            List<String> contents = new ArrayList<>();
            for (int i = 0; i < history.length(); i++)
              contents.add(history.getJSONObject(i).getString("content"));
            contents.add(currentContent);
            List<String> chatImages = ChatImages.all(contents);
            List<String> current = ChatImages.split(currentContent).images;
            boolean noteFlow =
                !assistantScreenshot && !current.isEmpty()
                    && (query.equals(NOTE_QUERY) || Polza.wantsNote(query));
            String visionModel = imageModel.trim().isEmpty() ? model : imageModel.trim();
            Polza.Answer answer;
            AgentMemory.Session memory = null;
            long created = 0;
            boolean batchRequest = !assistantScreenshot && !checkin && chatImages.isEmpty()
                && query.startsWith(ReminderBatch.REQUEST);
            ReminderBatch.Result schedule = batchRequest
                ? ReminderBatch.requestSchedule(query, java.time.ZoneId.systemDefault(), System.currentTimeMillis())
                : null;
            if (noteFlow) {
              Vision.Result result =
                  ImageFiles.analyze(app, key, visionModel, ImageList.join(current), query);
              store.getWritableDatabase().beginTransaction();
              try {
                if (!store.chatExists(chat)) throw new java.io.IOException("Чат удалён");
                long id = store.saveVision(result, ImageList.join(current));
                created = id;
                answer = new Polza.Answer();
                answer.text =
                    result.summary
                        + "\n\nСоздана заметка [[note:"
                        + id
                        + "]]"
                        + (result.reminder > 0 ? ". В ней доступно предложение напоминания." : ".");
                answer.sources =
                    new JSONArray().put(new JSONObject().put("id", id).put("title", result.title));
                replyId = store.message(chat, "assistant", answer.text, answer.sources);
                store.getWritableDatabase().setTransactionSuccessful();
              } finally {
                store.getWritableDatabase().endTransaction();
              }
              answer.usage = "Изображения проанализированы. Заметка сохранена.";
            } else if (batchRequest && !schedule.items.isEmpty()) {
              answer = new Polza.Answer();
              answer.text = "Проверьте даты напоминаний.";
              answer.reminders = ReminderBatch.toJson(schedule);
              answer.sources = new JSONArray();
              answer.usage = "Даты распознаны на устройстве";
            } else if (!assistantScreenshot && !batchRequest && !checkin
                && chatImages.isEmpty() && CommandAnalysis.wantsDuplicates(query)) {
              // Дубли ищем на устройстве: ни модель, ни облако, ни удаление записей.
              answer = duplicatesReply(store, query, System.currentTimeMillis());
            } else if (!assistantScreenshot && !batchRequest && !local && current.isEmpty()
                && (chatImages.isEmpty() || planNote > 0)) {
              if (chatImages.isEmpty()) memory = new AgentMemory(store).new Session(messageId, query);
              answer = agentReply(store, model, query, history, planNote, maxTokens, checkin,
                  payload -> store.complete(key, payload), memory, savedMessage == 0 && chatImages.isEmpty(),
                  sameContext, settings.getBoolean(ChatBlocks.EXPERIMENT, false));
            } else {
              // Диалог, начатый помощником: он продолжает расспрашивать по ситуации.
              String guidance = checkin ? CheckIn.followUp(local) : "";
              if (batchRequest) guidance = "Предложи напоминания по всем будущим датам из текста "
                  + "в блоке [[reminders]]. Каждую дату запиши отдельной строкой.";
              // Чат помнит картинки: последние из них идут в запрос, даже если их прислали давно.
              List<String> picked =
                  local
                      ? new ArrayList<>()
                      : ChatImages.select(
                          chatImages,
                          ImageFiles.sizes(app, chatImages),
                          ChatImages.MAX_IN_REQUEST,
                          ChatImages.MAX_REQUEST_BYTES);
              if (assistantScreenshot && picked.isEmpty())
                throw new java.io.IOException("Снимок недоступен. Откройте чат на устройстве со снимком.");
              JSONArray parts = new JSONArray();
              for (String name : picked) {
                parts.put(
                    new JSONObject()
                        .put("type", "text")
                        .put(
                            "text",
                            "Изображение №"
                                + (chatImages.indexOf(name) + 1)
                                + (current.contains(name)
                                    ? " (приложено к последнему сообщению):"
                                    : ":")));
                parts.put(Vision.imagePart(ImageFiles.base64(app, name)));
              }
              if (!picked.isEmpty())
                guidance =
                    (guidance.isEmpty() ? "" : guidance + "\n")
                        + ChatImages.guidance(picked.size(), chatImages.size());
              if (assistantScreenshot) guidance += "\n" + SystemAssistantRequest.SCREEN_GUIDANCE;
              java.util.Set<String> visible = new java.util.HashSet<>(picked);
              JSONArray clean = new JSONArray();
              for (int i = 0; i < history.length(); i++) {
                JSONObject h = history.getJSONObject(i);
                clean.put(
                    new JSONObject()
                        .put("role", h.getString("role"))
                        .put(
                            "content",
                            ChatImages.forModel(h.getString("content"), chatImages, visible)));
              }
              answer =
                  Polza.ask(
                      store,
                      key,
                      picked.isEmpty() ? model : visionModel,
                      query,
                      clean,
                      picked.isEmpty()
                          // Пачка напоминаний длиннее обычного ответа: блок не должен оборваться.
                          ? (ReminderBatch.wants(query)
                              ? ManagerAnalysis.atLeast(maxTokens, 3000)
                              : maxTokens)
                          : maxTokens <= 0 ? maxTokens : ChatImages.answerTokens(maxTokens),
                      guidance,
                      parts,
                      picked.isEmpty() ? "" : ChatImages.questionHint());
              if (!picked.isEmpty())
                answer.usage =
                    (answer.usage == null || answer.usage.isEmpty() ? "" : answer.usage + " · ")
                        + "ИИ видит картинок чата: "
                        + picked.size()
                        + " из "
                        + chatImages.size();
            }
            if (!noteFlow && store.chatExists(chat)) {
              if (!local && answer.draft != null && current.isEmpty()
                  && (chatImages.isEmpty() || planNote > 0))
                answer.draft.put("device", new SqliteSyncStore(store).deviceId());
              long memoNote = 0;
              boolean memoUpdated = false;
              String memoBody = "", memoTitle = "", memoRef = "";
              store.getWritableDatabase().beginTransaction();
              try {
                if (memory != null) memory.addProvenance(store, answer.sources);
                for (int i = 0; i < answer.metadataUpdates.length(); i++) {
                  JSONObject update = answer.metadataUpdates.getJSONObject(i);
                  store.applyMetadata(
                      update.getLong("id"),
                      update.getLong("revision"),
                      update.getJSONObject("metadata"));
                }
                if (answer.draft != null
                    && !assistantScreenshot
                    && !batchRequest
                    && (local || !chatImages.isEmpty() && planNote == 0)
                    && !CommandDraft.isDraft(answer.draft)
                    && Polza.wantsNote(query)) {
                  long id =
                      store.save(
                          0, answer.draft.getString("title"), answer.draft.getString("body"), 0);
                  store.applyMetadata(
                      id, store.note(id).updated, answer.draft.optJSONObject("metadata"));
                  created = id;
                  answer.sources.put(
                      new JSONObject().put("id", id).put("title", answer.draft.getString("title")));
                  answer.text += "\n\nЗаметка создана [[note:" + id + "]].";
                  answer.draft = null;
                } else if (checkin && answer.draft != null && local) {
                  // Диалог помощника: заметку записываем сами. Свою прежнюю запись из этого чата
                  // обновляем, пока пользователь её не правил; если правил, оставляем предложение.
                  var prefs = app.getSharedPreferences("settings", 0);
                  String ref = prefs.getString("checkInNote." + chat, "");
                  Note previous = null;
                  boolean edited = false;
                  int colon = ref.indexOf(':');
                  if (colon > 0) {
                    Note n = store.note(Long.parseLong(ref.substring(0, colon)));
                    if (n != null && n.updated == Long.parseLong(ref.substring(colon + 1)))
                      previous = n;
                    else edited = n != null;
                  }
                  if (!edited) {
                    memoTitle = answer.draft.getString("title");
                    memoBody = answer.draft.getString("body");
                    long id =
                        store.save(
                            previous == null ? 0 : previous.id,
                            memoTitle,
                            memoBody,
                            previous == null ? 0 : previous.reminder);
                    long revision = store.note(id).updated;
                    store.applyMetadata(id, revision, answer.draft.optJSONObject("metadata"));
                    memoNote = id;
                    memoUpdated = previous != null;
                    memoRef = id + ":" + revision;
                    answer.sources.put(new JSONObject().put("id", id).put("title", memoTitle));
                    answer.draft = null;
                  }
                }
                if (answer.reminders != null && query.contains(ReminderBatch.REQUEST)) {
                  // Запрос «напоминания по датам из заметки»: даты можно будет добавить в неё.
                  var sourcePrefs = app.getSharedPreferences("settings", 0);
                  long source = sourcePrefs.getLong("reminderSource", 0);
                  if (source > 0) {
                    answer.reminders.put("note", source);
                    sourcePrefs.edit().remove("reminderSource").apply();
                  }
                }
                replyId = store.message(
                    chat,
                    "assistant",
                    checkin ? ChatMemo.attach(answer.text, answer.facts) : answer.text,
                    answer.sources,
                    // Предложение создать напоминания по датам хранится там же, где черновик.
                    answer.reminders != null ? answer.reminders : answer.draft,
                    answer.presentation, answer.requestDetails);
                if (memory != null) memory.save();
                if (memoNote > 0) {
                  List<String> bodies = new ArrayList<>();
                  for (int i = 0; i < history.length(); i++)
                    bodies.add(history.getJSONObject(i).getString("content"));
                  bodies.add(ChatMemo.attach(answer.text, answer.facts));
                  List<String> facts = ChatMemo.all(bodies);
                  if (facts.isEmpty()) facts = ChatMemo.fromNote(memoBody);
                  store.message(
                      chat,
                      "assistant",
                      ChatMemo.recap(facts, memoNote, memoUpdated),
                      new JSONArray()
                          .put(new JSONObject().put("id", memoNote).put("title", memoTitle)),
                      null);
                  app.getSharedPreferences("settings", 0)
                      .edit()
                      .putString("checkInNote." + chat, memoRef)
                      .apply();
                  if (!memoUpdated) created = memoNote;
                }
                store.getWritableDatabase().setTransactionSuccessful();
              } finally {
                store.getWritableDatabase().endTransaction();
              }
            }
            if (created > 0) createdNote.set(created);
            usage = answer.usage;
            usageChat = chat;
          } catch (java.net.SocketTimeoutException e) {
            error =
                "Время ожидания истекло. Ответ не получен; запрос мог быть обработан и оплачен."
                    + " Повтор — только вручную.";
            errorChat = chat;
          } catch (Exception e) {
            error =
                e instanceof java.io.IOException
                    ? e.getMessage()
                    : "Не удалось получить ответ. Проверьте подключение и выберите модель с"
                        + " поддержкой изображений, если прикреплена картинка.";
            errorChat = chat;
          } finally {
            delivery.replyId = errorChat == chat ? 0 : replyId;
            delivery.failure = errorChat == chat && error != null ? error : "";
            delivery.finished = true;
            running = 0;
            changed();
            if (completion != null)
              new Handler(Looper.getMainLooper()).post(() -> completion.completed(delivery));
          }
        });
    return delivery;
  }

  interface AgentCompletion {
    JSONObject send(JSONObject payload) throws Exception;
  }

  private static final String REMINDER_TARGET_QUESTION =
      "О какой заметке напомнить? Напишите её точное название.";
  private static final java.util.regex.Pattern REMIND_REQUEST = java.util.regex.Pattern.compile(
      "(?iu)(?<![\\p{L}\\p{N}])(?:напомни(?:те)?|"
          + "(?:поставь(?:те)?|добавь(?:те)?|создай(?:те)?)\\s+напоминание)(?![\\p{L}\\p{N}])");
  private static final java.util.regex.Pattern BARE_REMINDER = java.util.regex.Pattern.compile(
      "(?iu)^напомни(?:те)?(?:\\s+мне)?(?:\\s+об этом)?"
          + "(?:\\s+(?:через (?:[0-9]+ )?(?:минут[уы]?|час(?:а|ов)?|день|дня|дней)|"
          + "(?:сегодня|завтра|послезавтра)(?: в [0-9:]+)?|в [0-9:]+))?[.!?]*$");

  private static boolean requestsReminder(String text) {
    String normalized = Retrieval.normalize(text);
    return !normalized.contains("не напомни") && REMIND_REQUEST.matcher(normalized).find();
  }

  private static String reminderRequest(String query, JSONArray history) {
    if (requestsReminder(query)) return query;
    String normalized = Retrieval.normalize(query).trim();
    if (normalized.startsWith("отмена") || normalized.startsWith("не надо")
        || normalized.contains("не напомни")) return "";
    JSONObject last = history.optJSONObject(history.length() - 1);
    if (last == null || !"assistant".equals(last.optString("role"))
        || !REMINDER_TARGET_QUESTION.equals(ChatMemo.split(last.optString("content")).text)) return "";
    for (int i = history.length() - 1; i >= Math.max(0, history.length() - 10); i--) {
      JSONObject turn = history.optJSONObject(i);
      if (turn == null) break;
      String text = ChatMemo.split(turn.optString("content")).text;
      if ("assistant".equals(turn.optString("role")) && !REMINDER_TARGET_QUESTION.equals(text)) break;
      if ("user".equals(turn.optString("role")) && requestsReminder(text)) return text;
    }
    return "";
  }

  private static Note reminderTarget(Store store, long linked, String query) {
    if (BARE_REMINDER.matcher(query.trim()).matches())
      return linked > 0 && store.aiAllowed(linked) ? store.note(linked) : null;
    String text = Retrieval.normalize(query).trim();
    boolean containsCommand = requestsReminder(query);
    Note match = null;
    for (Note note : store.aiNotes()) {
      String title = Retrieval.normalize(note.title).trim();
      if (title.isEmpty()) continue;
      boolean exact = text.equals(title) || text.equals("«" + title + "»")
          || text.equals("\"" + title + "\"");
      if (!exact && (!containsCommand || title.length() < 4 || !java.util.regex.Pattern.compile(
          "(?<![\\p{L}\\p{N}])" + java.util.regex.Pattern.quote(title)
              + "(?![\\p{L}\\p{N}])").matcher(text).find())) continue;
      if (match != null) return null;
      match = note;
    }
    return match;
  }

  private static Polza.Answer askReminderTarget() {
    Polza.Answer answer = new Polza.Answer();
    answer.text = REMINDER_TARGET_QUESTION;
    answer.sources = new JSONArray();
    return answer;
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, AgentCompletion completion) throws Exception {
    return agentReply(store, model, query, history, linked, maxTokens, completion, null);
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, AgentCompletion completion, AgentMemory.Session memory) throws Exception {
    return agentReply(store, model, query, history, linked, maxTokens, false, completion, memory);
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, boolean checkin, AgentCompletion completion) throws Exception {
    return agentReply(store, model, query, history, linked, maxTokens, checkin, completion, null);
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, boolean checkin, AgentCompletion completion,
      AgentMemory.Session memory) throws Exception {
    return agentReply(store, model, query, history, linked, maxTokens, checkin, completion, memory, true);
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, boolean checkin, AgentCompletion completion,
      AgentMemory.Session memory, boolean allowPresentation) throws Exception {
    return agentReply(store, model, query, history, linked, maxTokens, checkin, completion, memory,
        allowPresentation, true);
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, boolean checkin, AgentCompletion completion,
      AgentMemory.Session memory, boolean allowPresentation, boolean sameContext) throws Exception {
    return agentReply(store, model, query, history, linked, maxTokens, checkin, completion, memory,
        allowPresentation, sameContext, false);
  }

  static Polza.Answer agentReply(Store store, String model, String query, JSONArray history,
      long linked, int maxTokens, boolean checkin, AgentCompletion completion,
      AgentMemory.Session memory, boolean allowPresentation, boolean sameContext, boolean design) throws Exception {
    long now = System.currentTimeMillis();
    java.time.ZoneId zone = java.time.ZoneId.systemDefault();
    if (CommandAnalysis.wantsDuplicates(query)) return duplicatesReply(store, query, now);
    // Also guard direct calls and changes in source access since send() first checked history.
    int historySize = history.length();
    history = store.aiHistory(history);
    sameContext = sameContext && historySize == history.length();
    String reminder = checkin ? reminderRequest(query, history) : "";
    Note targetNote = reminder.isEmpty() ? null : reminderTarget(store, linked, query);
    if (!reminder.isEmpty() && targetNote == null) return askReminderTarget();
    StringBuilder topic = new StringBuilder();
    for (int i = Math.max(0, history.length() - 10); i < history.length(); i++) {
      JSONObject turn = history.getJSONObject(i);
      if ("user".equals(turn.optString("role")))
        topic.append(ChatImages.split(turn.optString("content")).text).append('\n');
    }
    topic.append(query);
    List<Long> requested = CollectionDraft.requestedSources(query);
    List<Note> candidates = targetNote == null ? store.candidates(topic.toString()) : List.of(targetNote);
    List<Note> ranked = targetNote == null ? Retrieval.select(candidates, topic.toString(), now, 24) : candidates;
    List<Note> selected = new ArrayList<>();
    java.util.Set<Long> picked = new java.util.HashSet<>();
    if (targetNote == null && requested.isEmpty() && linked > 0 && store.aiAllowed(linked)) {
      selected.add(store.note(linked));
      picked.add(linked);
    }
    if (targetNote == null && requested.isEmpty() && CommandAnalysis.clearsCompleted(query)) {
      // Выполненные дела не должны потеряться из-за текстового рейтинга или старого срока.
      for (Note note : store.aiNotes())
        if (selected.size() < 24 && (note.reminder > 0 || !note.reminderTimes.isEmpty())
            && PlanTree.parse(store.plan(note.id)).completed() && picked.add(note.id)) selected.add(note);
    }
    if (targetNote != null || requested.isEmpty()) {
      for (Note note : ranked) if (selected.size() < 24 && picked.add(note.id)) selected.add(note);
    } else {
      for (long id : requested) {
        if (!store.aiAllowed(id)) throw new java.io.IOException("Выбранная заметка недоступна для ИИ.");
        if (picked.add(id)) selected.add(store.note(id));
      }
    }
    ManagerStore groups = new ManagerStore(store);
    // Include the existing summary so the model can extend it using the original wording.
    for (Note note : new ArrayList<>(selected)) {
      long top = groups.top(note.id);
      if (targetNote == null && selected.size() < 24 && top > 0 && store.aiAllowed(top) && picked.add(top))
        selected.add(store.note(top));
    }
    List<CommandAnalysis.FolderInfo> folders = new ArrayList<>();
    for (FolderStore.Folder folder : new FolderStore(store).list())
      if (!store.isIncognitoFolder(folder.id))
        folders.add(new CommandAnalysis.FolderInfo(folder.id, folder.name));
    AgentAction.Scope scope = new AgentAction.Scope(now, zone);
    java.util.Set<Long> completed = new java.util.HashSet<>();
    for (Note note : selected) {
      scope.note(note.id, true);
      if (PlanTree.parse(store.plan(note.id)).completed()) {
        completed.add(note.id);
        scope.completed(note.id);
      }
    }
    JSONObject payload =
        CommandAnalysis.payload(model, query, selected, folders, now, zone, completed);
    JSONObject data = AgentChatPrompt.context(payload);
    data.put("linked_note", targetNote == null ? linked : targetNote.id);
    JSONArray rows = data.getJSONArray("notes");
    for (int i = 0; i < rows.length(); i++) {
      JSONObject row = rows.getJSONObject(i);
      long id = row.getLong("id"), top = groups.top(id);
      if (top > 0 && picked.contains(top)) row.put("deck", top);
      if (id == linked) {
        row.put("text", Retrieval.excerpt(store.note(id).body, query, 5000));
        row.put("plan", PlanTree.parse(store.plan(id)).forModel(zone));
        List<String> answers = groups.noteAnswers(id);
        if (!answers.isEmpty()) row.put("answers", new JSONArray(answers));
      }
    }
    if (targetNote == null && !requested.isEmpty()) data.put("selected_sources", new JSONArray(requested));
    if (memory != null && memory.active())
      data.put("agent_memory", memory.prepare(topic.toString(), rows));
    JSONArray turns = new JSONArray();
    for (int i = Math.max(0, history.length() - 10); i < history.length(); i++) {
      JSONObject turn = history.getJSONObject(i);
      String text = PlanChat.split(ChatMemo.split(ChatImages.split(turn.optString("content")).text).text).text;
      String role = turn.getString("role");
      if ("assistant".equals(role) && "null".equalsIgnoreCase(text.trim())) continue;
      turns.put(new JSONObject().put("role", role)
          .put("content", Retrieval.excerpt(text, "", 1800)));
    }
    String prompt = targetNote == null ? query : reminder
        + "\nЦелевая заметка явно определена, ID " + targetNote.id
        + ". Верни только действие remind для этой заметки и нужного времени.";
    boolean compose = allowPresentation && !checkin && reminder.isEmpty() && !PlanChat.START.equals(query);
    design = compose && design;
    JSONObject previousUser = history.optJSONObject(history.length() - 2);
    List<ChatBlocks.Block> previous = compose && !design && sameContext && previousUser != null
        && !SystemAssistantRequest.isRequest(previousUser)
        && ChatImages.split(previousUser.optString("content")).images.isEmpty()
        ? ChatBlocks.previousShape(history, query) : List.of();
    String guide = compose ? ChatBlocks.GUIDE : "";
    if (design) guide += "\n" + ChatBlocks.DESIGN_GUIDE + ChatBlocks.reusableHint(history);
    if (!previous.isEmpty()) {
      // Only kinds enter the hint: old titles, metrics and answer text are not part of it.
      List<String> kinds = new ArrayList<>();
      for (ChatBlocks.Block block : previous) kinds.add(block.kind());
      guide += "\nТот же вопрос в этом чате: используй тот же порядок видов блоков ["
          + String.join(", ", kinds) + "] и подбери n под новый say. Обнови факты по текущим данным. "
          + "Если этот порядок больше не подходит, например данных больше нет или нужно уточнение, "
          + "верни обычный say/question.";
    }
    AgentChatPrompt.payload(payload, prompt, turns, data, maxTokens, guide);
    JSONObject response = completion.send(payload);
    CommandAnalysis.Reply reply;
    String raw;
    try {
      raw = CommandAnalysis.chatResponseText(response);
    } catch (JSONException e) {
      throw new java.io.IOException("Модель не вернула текст ответа. Повторите запрос или выберите другую модель.", e);
    }
    boolean truncated = "length".equals(
        response.getJSONArray("choices").getJSONObject(0).optString("finish_reason"));
    try {
      reply = CommandAnalysis.parseChat(raw, scope);
    } catch (JSONException e) {
      throw new java.io.IOException(
          truncated
              ? "Ответ модели оборвался. Увеличьте длину ответа в настройках и повторите запрос."
              : "Модель вернула ответ в неверном формате. Повторите запрос или выберите другую модель.",
          e);
    }
    JSONObject structured = reply.structured;
    if (memory != null && !truncated) memory.proposals(structured.optJSONArray("memory"));
    if (checkin && targetNote == null
        && reply.actions.stream().anyMatch(action -> action.kind == AgentAction.Kind.REMIND))
      return askReminderTarget();
    if (targetNote != null) {
      if (!store.aiAllowed(targetNote.id))
        throw new java.io.IOException("Доступ к заметке изменился. Повторите запрос.");
      List<AgentAction> reminders = new ArrayList<>();
      for (AgentAction action : reply.actions)
        if (action.kind == AgentAction.Kind.REMIND && action.note == targetNote.id) reminders.add(action);
      Polza.Answer result = new Polza.Answer();
      result.sources = new JSONArray();
      result.usage = agentUsage(model, response);
      CommandDraft draft = CommandDraft.create(reminder, reminders, selected, folders, now, zone, reply.rejected);
      if (!truncated && !draft.actions.isEmpty()) {
        result.text = "Проверьте время напоминания и нажмите «Применить».";
        result.draft = draft.toJson();
      } else result.text = "Не удалось подготовить напоминание для заметки «" + targetNote.title
          + "». Уточните время.";
      return result;
    }
    Polza.Answer answer = new Polza.Answer();
    answer.sources = new JSONArray();
    java.util.Set<Long> provenance = new java.util.HashSet<>();
    for (Note note : selected) {
      if (!store.aiAllowed(note.id))
        throw new java.io.IOException("Доступ к источникам изменился. Повторите запрос.");
      answer.sources.put(new JSONObject().put("id", note.id).put("title", note.title)
          .put("contextOnly", !(reply.say.contains("[[note:" + note.id + "]]")
              || reply.question.contains("[[note:" + note.id + "]]"))));
      provenance.add(note.id);
    }
    for (int i = Math.max(0, history.length() - 10); i < history.length(); i++) {
      JSONArray sources = history.getJSONObject(i).optJSONArray("sources");
      for (int j = 0; sources != null && j < sources.length(); j++) {
        JSONObject source = sources.getJSONObject(j);
        long id = source.optLong("id");
        if (store.aiAllowed(id) && provenance.add(id))
          answer.sources.put(new JSONObject().put("id", id).put("title", source.optString("title"))
              .put("contextOnly", true));
      }
    }
    String say = reply.say, question = reply.question;
    answer.text =
        question.isEmpty()
            ? say
            : say.isEmpty() ? question : say + "\n\n" + question;
    CommandDraft draft =
        CommandDraft.create(query, reply.actions, selected, folders, now, zone, reply.rejected);
    JSONObject proposedCollection = structured.optJSONObject("collection");
    JSONObject proposedPlan = structured.optJSONObject("plan");
    if (truncated && (proposedCollection != null || proposedPlan != null))
      throw new java.io.IOException(
          "Ответ модели оборвался. Увеличьте длину ответа в настройках и повторите запрос.");
    PlanTree plan = proposedPlan == null ? null : PlanTree.fromModel(proposedPlan, zone);
    if (plan != null && plan.isEmpty())
      throw new java.io.IOException("Модель не вернула ни одного пункта плана. Повторите запрос.");
    if (question.isEmpty() && proposedCollection != null) {
      if (!requested.isEmpty()) proposedCollection.put("sources", new JSONArray(requested));
      JSONObject collection = CollectionDraft.create(store, proposedCollection, selected, plan,
          requested.isEmpty() && (candidates.size() > ranked.size() || selected.size() >= 24));
      if (collection.has("question")) answer.text = collection.getString("question");
      else answer.draft = collection.put("query", query);
    } else if (question.isEmpty() && (plan != null || structured.optJSONObject("edit") != null)) {
      long target = structured.optLong("note", linked);
      if (target <= 0 || !picked.contains(target) || !store.aiAllowed(target))
        throw new java.io.IOException("Укажите, в какой заметке сохранить изменения.");
      PlanChat.Reply parsed = PlanChat.parse(structured.toString(), zone, now);
      Note source = selected.stream().filter(note -> note.id == target).findFirst().orElseThrow();
      answer.draft = new JSONObject().put("note", target).put("revision", source.updated);
      if (plan != null) {
        plan.keepDone(PlanTree.parse(store.plan(target)));
        answer.draft.put("plan", plan.toJson());
      }
      if (target == linked && parsed.edit != null) answer.draft.put("edit", parsed.edit.toJson());
      if (!answer.draft.has("plan") && !answer.draft.has("edit")) answer.draft = null;
    } else if (question.isEmpty() && !draft.actions.isEmpty()) {
      answer.draft = draft.toJson();
      if (answer.text.isEmpty()) answer.text = "Проверьте предложенные изменения.";
    } else if (question.isEmpty() && reply.rejected > 0) {
      // Не показываем «Создаю»/«Перемещаю», если проверка не нашла действия для предпросмотра.
      answer.text = "Модель предложила только недопустимые действия (" + reply.rejected
          + "). Уточните команду или выберите другую модель.";
    }
    if (answer.text.isEmpty()) {
      if (answer.draft == null)
        throw new java.io.IOException("Модель не вернула текст ответа. Повторите запрос или выберите другую модель.");
      answer.text = "Проверьте предложенные изменения.";
    }
    if (truncated)
      answer.text += "\n\nОтвет сокращён по лимиту. Можно увеличить длину ответа в настройках.";
    answer.usage = agentUsage(model, response);
    if (compose) {
      answer.requestDetails = answer.usage;
      JSONObject map = structured.optJSONObject("presentation");
      if (!truncated && question.isEmpty() && answer.draft == null && reply.actions.isEmpty()
          && reply.rejected == 0 && !structured.has("collection") && !structured.has("plan")
          && !structured.has("edit") && (design || ChatBlocks.version(map) == 1)) {
        List<ChatBlocks.Block> blocks = ChatBlocks.parse(answer.text, map);
        if (!blocks.isEmpty() && (previous.isEmpty() || ChatBlocks.sameKinds(previous, blocks)))
          answer.presentation = map.toString();
      }
    }
    return answer;
  }

  private static String agentUsage(String model, JSONObject response) {
    StringBuilder used = new StringBuilder(model);
    JSONObject tokens = response.optJSONObject("usage");
    if (tokens != null && tokens.has("total_tokens"))
      used.append(" · ").append(tokens.optInt("total_tokens")).append(" токенов");
    if (tokens != null && tokens.has("cost_rub"))
      used.append(" · ").append(tokens.optString("cost_rub")).append(" ₽");
    return used.toString();
  }

  private static Polza.Answer duplicatesReply(Store store, String query, long now) throws JSONException {
    int days = CommandAnalysis.duplicateDays(query);
    DuplicateFinder.Report report = DuplicateFinder.find(store.aiNotes(), now, days);
    Polza.Answer answer = new Polza.Answer();
    answer.sources = new JSONArray();
    StringBuilder text = new StringBuilder();
    if (report.groups.isEmpty()) {
      text.append("За последние ").append(days).append(" дней дублей не найдено.");
    } else {
      text.append("За последние ").append(days).append(" дней найдено групп дублей: ")
          .append(report.groups.size()).append(". Ничего не удалено.");
      java.util.Set<Long> sources = new java.util.HashSet<>();
      int number = 0;
      for (List<Note> group : report.groups) {
        text.append("\n\nГруппа ").append(++number).append(':');
        for (Note note : group) {
          text.append("\n• ").append(note.title).append(" [[note:").append(note.id).append("]] ");
          if (sources.add(note.id))
            answer.sources.put(new JSONObject().put("id", note.id).put("title", note.title));
        }
      }
    }
    if (report.truncated) text.append("\n\nПроверены 300 самых новых заметок периода.");
    answer.text = text.toString();
    answer.usage = "Локальный поиск дублей · без изменений";
    return answer;
  }

  /**
   * Ответ в чате по заметке (docs/AGENT-PLANNER.md, 2.5): агент видит свежий текст заметки и её
   * план, задаёт вопрос с вариантами или присылает план. План не записывается сам — он ложится в
   * черновик сообщения, сохраняет его пользователь кнопкой.
   */
  static long planReply(
      Store store, long chat, long noteId, String model, String query, JSONArray history,
      int maxTokens, AgentCompletion completion)
      throws Exception {
    Note note = store.note(noteId);
    if (note == null) throw new java.io.IOException("Заметка этого чата удалена.");
    java.time.ZoneId zone = java.time.ZoneId.systemDefault();
    PlanTree current = PlanTree.parse(store.plan(noteId));
    JSONArray past = new JSONArray();
    for (int i = 0; i < history.length(); i++) {
      JSONObject h = history.getJSONObject(i);
      past.put(
          new JSONObject()
              .put("role", h.getString("role"))
              .put("content", ChatImages.split(h.getString("content")).text));
    }
    JSONObject payload =
        PlanChat.payload(
            model,
            note.title,
            note.body,
            current,
            new ManagerStore(store).noteAnswers(noteId),
            past,
            query,
            System.currentTimeMillis(),
            zone);
    JSONObject response =
        completion.send(ManagerAnalysis.limit(payload, maxTokens));
    JSONObject choice = response.getJSONArray("choices").getJSONObject(0);
    String text = choice.getJSONObject("message").optString("content", "");
    if (text.trim().isEmpty())
      throw new java.io.IOException("Модель вернула пустой ответ. Попробуйте ещё раз.");
    if ("length".equals(choice.optString("finish_reason")))
      throw new java.io.IOException(
          "Ответ модели оборвался. Попросите план короче или выберите другую модель.");
    PlanChat.Reply reply = PlanChat.parse(text, zone, System.currentTimeMillis());
    JSONObject draft = null;
    // План и правка заметки не применяются сами: они ложатся в черновик, применяет пользователь.
    if (reply.plan != null || reply.edit != null) {
      draft = new JSONObject().put("note", noteId).put("revision", note.updated);
      if (reply.plan != null) {
        reply.plan.keepDone(current);
        draft.put("plan", reply.plan.toJson());
      }
      if (reply.edit != null) draft.put("edit", reply.edit.toJson());
    }
    if (!store.chatExists(chat)) return 0;
    if (!store.aiAllowed(noteId))
      throw new java.io.IOException("Заметка недоступна для обсуждения с ИИ.");
    long replyId = store.message(chat, "assistant", PlanChat.store(reply), new JSONArray(), draft);
    StringBuilder used = new StringBuilder(store.localMode() ? "Локальная модель" : "Чат по заметке");
    JSONObject tokens = response.optJSONObject("usage");
    if (tokens != null && tokens.has("total_tokens"))
      used.append(" · ").append(tokens.optInt("total_tokens")).append(" токенов");
    if (tokens != null && tokens.has("cost_rub"))
      used.append(" · ").append(tokens.optString("cost_rub")).append(" ₽");
    usage = used.toString();
    usageChat = chat;
    return replyId;
  }
}
