package app.fastnotes;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Phone-owned offers and receipts. Desktop decisions use the same local actions as the UI. */
final class AssistantSync {
  static final String OFFER = "assistant_offer";
  static final String DECISION = "assistant_decision";
  static final String RECEIPT = "assistant_receipt";

  static void create(SQLiteDatabase db) {
    db.execSQL("ALTER TABLE sync_peers ADD COLUMN assistant_supported INTEGER NOT NULL DEFAULT 0");
    db.execSQL(
        "CREATE TABLE assistant_offers(uid TEXT PRIMARY KEY, body TEXT NOT NULL,"
            + " ts INTEGER NOT NULL, seq INTEGER NOT NULL)");
    db.execSQL(
        "CREATE TABLE assistant_receipts(peer TEXT NOT NULL, uid TEXT NOT NULL, request INTEGER NOT"
            + " NULL, body TEXT NOT NULL, ts INTEGER NOT NULL, seq INTEGER NOT NULL, PRIMARY"
            + " KEY(peer,uid))");
    db.execSQL("CREATE INDEX assistant_offers_seq ON assistant_offers(seq)");
    db.execSQL("CREATE INDEX assistant_receipts_seq ON assistant_receipts(peer,seq)");
  }

  boolean enable(String peer) {
    db.beginTransaction();
    try {
      ContentValues feature = new ContentValues();
      feature.put("assistant_supported", 1);
      boolean first =
          db.update(
                  "sync_peers", feature, "device=? AND assistant_supported=0", new String[] {peer})
              != 0;
      if (first) {
        // An older desktop may have advanced its cursor past offers it did not understand.
        // Give them new sequence numbers without changing the versions decisions refer to.
        try (Cursor rows = db.rawQuery("SELECT uid FROM assistant_offers WHERE body<>''", null)) {
          while (rows.moveToNext()) {
            long[] stamp = sync.stampLocal();
            db.execSQL(
                "UPDATE assistant_offers SET seq=? WHERE uid=?",
                new Object[] {stamp[1], rows.getString(0)});
          }
        }
      }
      db.setTransactionSuccessful();
      return first;
    } finally {
      db.endTransaction();
    }
  }

  private final Store store;
  private final SQLiteDatabase db;
  private final SqliteSyncStore sync;

  AssistantSync(Store store, SqliteSyncStore sync) {
    this.store = store;
    this.db = store.getWritableDatabase();
    this.sync = sync;
  }

  void refresh() {
    db.beginTransaction();
    try {
      Map<String, String> current = new LinkedHashMap<>();
      ManagerStore manager = new ManagerStore(store);
      for (JSONObject p : manager.pending()) {
        JSONObject card = proposal(p);
        if (card != null) current.put("p-" + p.getLong("id"), card.toString());
      }
      for (AgentLog.Entry entry : todayAnswers()) {
        long id = entry.data.optLong("note");
        JSONObject source = source(id);
        if (source == null || !deckAllowed(manager, id)) continue;
        JSONObject card = new JSONObject().put("type", "clarify_answered")
            .put("reason", entry.data.optString("question"))
            .put("answer", entry.data.optString("answer")).put("answeredAt", entry.created)
            .put("sources", new JSONArray().put(source));
        current.put("a-" + entry.id, card.toString());
      }
      try (Cursor rows =
          db.rawQuery(
              "SELECT id,uid FROM notes WHERE suggestion>0 AND reminder=0 AND trashed=0 AND"
                  + " uid<>''",
              null)) {
        while (rows.moveToNext()) {
          JSONObject card = reminder(rows.getLong(0));
          if (card != null) current.put("r-" + rows.getString(1), card.toString());
        }
      }
      try (Cursor rows = db.rawQuery("SELECT uid,body FROM assistant_offers", null)) {
        while (rows.moveToNext()) {
          String uid = rows.getString(0), was = rows.getString(1);
          String body = current.get(uid);
          if (was.equals(body) || (body == null && was.isEmpty())) current.remove(uid);
          else if (body == null) current.put(uid, "");
        }
      }
      for (Map.Entry<String, String> entry : current.entrySet()) {
        long[] stamp = sync.stampLocal();
        db.execSQL(
            "INSERT OR REPLACE INTO assistant_offers(uid,body,ts,seq) VALUES(?,?,?,?)",
            new Object[] {entry.getKey(), entry.getValue(), stamp[0], stamp[1]});
      }
      db.setTransactionSuccessful();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    } finally {
      db.endTransaction();
    }
  }

  private List<AgentLog.Entry> todayAnswers() {
    long start = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    return AgentLog.recent(store, Integer.MAX_VALUE, Math.max(1, System.currentTimeMillis() - start + 1000))
        .stream().filter(entry -> entry.created >= start && AgentJournal.DONE.equals(entry.state)
            && AgentJournal.ANSWER.equals(entry.action)).collect(java.util.stream.Collectors.toList());
  }

  private JSONObject source(long id) throws JSONException {
    if (!store.aiAllowed(id)) return null;
    String uid = sync.noteUid(Long.toString(id));
    if (uid.isEmpty()) return null;
    return new JSONObject().put("uid", uid).put("title", store.note(id).title);
  }

  private JSONObject proposal(JSONObject p) throws JSONException {
    JSONArray sources = p.getJSONArray("sources"), cards = new JSONArray();
    if (sources.length() == 0) return null;
    ManagerStore manager = new ManagerStore(store);
    for (int i = 0; i < sources.length(); i++) {
      long id = sources.getJSONObject(i).getLong("id");
      JSONObject card = source(id);
      if (card == null || !deckAllowed(manager, id)) return null;
      cards.put(card);
    }
    long stack = p.optLong("stack");
    if (stack > 0) {
      JSONObject card = source(stack);
      if (card == null || !deckAllowed(manager, stack)) return null;
      cards.put(card);
    }
    JSONObject summary = p.optJSONObject("_summary");
    JSONObject draft = summary != null && summary.optBoolean("ready") ? summary : p;
    return new JSONObject()
        .put("type", p.getString("type"))
        .put("reason", p.optString("reason"))
        .put("planMode", p.optString("planMode"))
        .put("options", p.optJSONArray("options"))
        .put("title", draft.optString("title"))
        .put("text", draft.optString("body"))
        .put("sources", cards);
  }

  private boolean deckAllowed(ManagerStore manager, long id) {
    long top = manager.top(id);
    if (top == 0) top = id;
    if (!store.aiAllowed(top)) return false;
    for (long member : manager.members(top)) if (!store.aiAllowed(member)) return false;
    return true;
  }

  private long[] reminderDates(Note note, long now) {
    long[] offered =
        ReminderBatch.offeredTimes(
            note.body, note.suggestion, note.suggestionTimes, ZoneId.systemDefault(), now);
    return offered.length > 1 ? offered : new long[] {note.suggestion};
  }

  private JSONObject reminder(long id) throws JSONException {
    JSONObject source = source(id);
    if (source == null) return null;
    Note note = store.note(id);
    if (note.reminder > 0 || note.suggestion <= 0) return null;
    long now = System.currentTimeMillis();
    long[] dates = reminderDates(note, now);
    if (Arrays.stream(dates).noneMatch(at -> at > now)) return null;
    JSONArray times = new JSONArray();
    for (long at : dates) times.put(at);
    return new JSONObject()
        .put("type", "reminder")
        .put("reason", note.suggestionReason)
        .put("sources", new JSONArray().put(source))
        .put("dates", times)
        .put("lead", note.suggestionLead)
        .put("updated", note.updated);
  }

  /** One transaction per decision, including its receipt, so retries cannot apply twice. */
  boolean decide(String peer, SyncRecord record) {
    if (record.deleted
        || record.ts <= 0
        || !record.uid.matches("([pa]-[1-9][0-9]{0,18}|r-[a-f0-9]{32})")
        || record.body.length() > 32768) return false;
    String[] key = {peer, record.uid};
    long scheduled = 0;
    db.beginTransaction();
    try {
      try (Cursor row =
          db.rawQuery("SELECT request FROM assistant_receipts WHERE peer=? AND uid=?", key)) {
        if (row.moveToFirst() && row.getLong(0) >= record.ts) return false;
      }
      refresh();
      JSONObject decision = parse(record.body);
      String problem = "Предложение изменилось или уже закрыто";
      boolean applied = false;
      try (Cursor offer =
          db.rawQuery(
              "SELECT ts,body FROM assistant_offers WHERE uid=?", new String[] {record.uid})) {
        if (decision != null
            && offer.moveToFirst()
            && !offer.getString(1).isEmpty()
            && decision.optLong("version") == offer.getLong(0)) {
          JSONObject card = new JSONObject(offer.getString(1));
          if (record.uid.startsWith("r-")) {
            long id = sync.noteId(record.uid.substring(2));
            applied = applyReminder(id, card, decision);
            if (applied && "accept".equals(decision.optString("action"))) scheduled = id;
          } else if (record.uid.startsWith("a-")) {
            long entryId = Long.parseLong(record.uid.substring(2));
            applied = editAnswer(entryId, decision);
          } else {
            long id = Long.parseLong(record.uid.substring(2));
            applied = applyProposal(id, card, decision);
          }
          if (!applied) problem = "Проверьте введённые данные";
        }
      }
      if (applied) refresh();
      long[] stamp = sync.stampLocal();
      JSONObject receipt =
          new JSONObject().put("request", record.ts).put("error", applied ? "" : problem);
      db.execSQL(
          "INSERT OR REPLACE INTO assistant_receipts(peer,uid,request,body,ts,seq)"
              + " VALUES(?,?,?,?,?,?)",
          new Object[] {peer, record.uid, record.ts, receipt.toString(), stamp[0], stamp[1]});
      db.setTransactionSuccessful();
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    } finally {
      db.endTransaction();
    }
    if (scheduled > 0) store.scheduleSyncedSuggestion(scheduled);
    return true;
  }

  private boolean editAnswer(long entryId, JSONObject decision) {
    String answer = decision.optString("text").trim();
    if (!"edit_answer".equals(decision.optString("action")) || answer.isEmpty() || answer.length() > 300)
      return false;
    for (AgentLog.Entry entry : todayAnswers()) {
      if (entry.id == entryId && store.aiAllowed(entry.data.optLong("note"))) {
        if (answer.equals(entry.data.optString("answer"))) return true;
        return new ManagerStore(store).replaceAnswer(entry, answer);
      }
    }
    return false;
  }

  private static JSONObject parse(String raw) {
    try {
      return new JSONObject(raw);
    } catch (JSONException e) {
      return null;
    }
  }

  private boolean applyProposal(long id, JSONObject card, JSONObject decision) {
    ManagerStore manager = new ManagerStore(store);
    String action = decision.optString("action"), type = card.optString("type");
    if ("dismiss".equals(action)) {
      manager.state(id, "dismissed");
      return true;
    }
    if ("clarify".equals(type) && "answer".equals(action)) {
      String answer = decision.optString("text").trim();
      return !answer.isEmpty() && answer.length() <= 300 && manager.answerClarify(id, answer);
    }
    if ("plan".equals(type) && "plan".equals(action)) {
      PlanTree plan = new PlanTree();
      for (String line : decision.optString("text").split("\\R"))
        plan.add(null, PlanTree.STEP, line);
      if (plan.isEmpty()) return false;
      String uid = card.optJSONArray("sources").optJSONObject(0).optString("uid");
      store.savePlan(sync.noteId(uid), plan.toJson());
      manager.state(id, "accepted");
      return true;
    }
    if (!"accept".equals(action)
        || !java.util.Set.of("task", "group", "merge", "link", "extend").contains(type))
      return false;
    String body = decision.optString("text").trim();
    if (body.isEmpty()) return false;
    try {
      manager.accept(id, decision.optString("title"), body);
      return true;
    } catch (Exception e) {
      throw new IllegalStateException("Не удалось применить предложение", e);
    }
  }

  private boolean applyReminder(long id, JSONObject card, JSONObject decision)
      throws JSONException {
    String action = decision.optString("action");
    if ("dismiss".equals(action)) {
      store.dismissSuggestion(id);
      store.attentionAdjust(id, -1);
      return true;
    }
    if (!"accept".equals(action)) return false;
    long now = System.currentTimeMillis();
    JSONArray dates = card.getJSONArray("dates");
    long[] times = new long[dates.length()];
    int count = 0;
    for (int i = 0; i < dates.length(); i++) {
      long at = dates.getLong(i);
      if (at > now) times[count++] = at;
    }
    if (count == 0) return false;
    ContentValues values = new ContentValues();
    values.put("reminder", times[0]);
    values.put("repeat_mode", count > 1 ? ReminderPolicy.REPEAT_LIST : 0);
    values.put("lead_minutes", card.optInt("lead", -1));
    values.put(
        "reminder_times", count > 1 ? ReminderPolicy.encodeTimes(Arrays.copyOf(times, count)) : "");
    db.update("notes", values, "id=?", new String[] {Long.toString(id)});
    store.dismissSuggestion(id);
    store.attentionReward(id, 2);
    return true;
  }
}
