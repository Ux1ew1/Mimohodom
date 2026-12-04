package app.fastnotes;

import android.content.Context;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

final class AssistantSyncStorageTest {
  static void run(Context context) throws Exception {
    String name = "assistant-sync-" + System.nanoTime() + ".db";
    try (Store store = new Store(context, name)) {
      SqliteSyncStore sync = new SqliteSyncStore(store);
      SyncStore.Peer pc = new SyncStore.Peer();
      pc.device = "desktop";
      sync.savePeer(pc);
      long now = System.currentTimeMillis();
      long note = store.save(0, "Test", "Test reminder", 0);
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE notes SET suggestion=?,suggestion_times=?,suggestion_lead=15 WHERE id=?",
              new Object[] {
                now + 3600000,
                new JSONArray().put(now + 3600000).put(now + 7200000).toString(),
                note
              });
      SyncStore.Batch first = sync.collect(0, pc.device, 100, true);
      SyncRecord offer = record(first, AssistantSync.OFFER);
      require(
          new JSONObject(offer.body).getJSONArray("dates").length() == 2, "Both dates exported");
      require(sync.enableAssistant(pc.device), "Enables offer replay for upgraded desktop");
      SyncRecord replay =
          record(sync.collect(first.next, pc.device, 100, false), AssistantSync.OFFER);
      require(replay.ts == offer.ts, "Replay keeps the offer version");
      require(!sync.enableAssistant(pc.device), "Capability only revises cursors once");

      SyncRecord decision = decision(offer, "accept");
      require(
          sync.apply(pc.device, first.next, List.of(decision)).applied == 1, "Decision received");
      Note reminder = store.note(note);
      require(
          reminder.reminder == now + 3600000
              && reminder.repeat == ReminderPolicy.REPEAT_LIST
              && reminder.lead == 15
              && reminder.suggestion == 0,
          "Series, lead and closed suggestion");
      Reminders.cancel(context, note);
      require(
          sync.apply(pc.device, first.next, List.of(decision)).applied == 0, "Duplicate ignored");
      SyncStore.Batch response = sync.collect(first.next, pc.device, 100, false);
      require(record(response, AssistantSync.OFFER).deleted, "Closed offer exported");
      require(
          new JSONObject(record(response, AssistantSync.RECEIPT).body).getString("error").isEmpty(),
          "Receipt confirms success");
      require(
          sync.collect(first.next, "another desktop", 100, false).records.stream()
              .noneMatch(r -> AssistantSync.RECEIPT.equals(r.kind)),
          "Receipt stays with requesting desktop");

      long source = store.save(0, "Source", "Text", 0);
      JSONObject proposal =
          new JSONObject()
              .put("type", "task")
              .put("identity", "task|" + source)
              .put("title", "Draft")
              .put("body", "Draft text")
              .put(
                  "sources",
                  new JSONArray()
                      .put(
                          new JSONObject()
                              .put("id", source)
                              .put("revision", ManagerAnalysis.fingerprint(store.note(source)))));
      new ManagerStore(store).finish(0, List.of(store.note(source)), List.of(proposal));
      SyncStore.Batch beforeEdit = sync.collect(response.next, pc.device, 100, false);
      SyncRecord pending = record(beforeEdit, AssistantSync.OFFER);
      store.save(source, "New title", "Changed text", 0);
      SyncRecord stale = decision(pending, "accept");
      sync.apply(pc.device, beforeEdit.next, List.of(stale));
      SyncStore.Batch rejected = sync.collect(beforeEdit.next, pc.device, 100, false);
      require(
          !new JSONObject(record(rejected, AssistantSync.RECEIPT).body)
              .getString("error")
              .isEmpty(),
          "Changed source rejects the decision");
      require(store.notes().size() == 2, "Rejection creates no result note");
      JSONObject fresh =
          new JSONObject(proposal.toString()).put("identity", "task|fresh|" + source);
      fresh
          .getJSONArray("sources")
          .getJSONObject(0)
          .put("revision", ManagerAnalysis.fingerprint(store.note(source)));
      new ManagerStore(store).finish(0, List.of(store.note(source)), List.of(fresh));
      SyncRecord accepted =
          record(sync.collect(rejected.next, pc.device, 100, false), AssistantSync.OFFER);
      sync.apply(pc.device, rejected.next, List.of(decision(accepted, "accept")));
      require(
          store.notes().stream().anyMatch(n -> n.title.equals("Decision")),
          "Desktop draft creates a note through ManagerStore");

      FolderStore folders = new FolderStore(store);
      long hidden = folders.create("Private", false);
      folders.setIncognito(hidden, true);
      folders.move(source, hidden);
      store
          .getWritableDatabase()
          .execSQL(
              "UPDATE notes SET suggestion=? WHERE id=?", new Object[] {now + 3600000, source});
      require(
          sync.collect(0, pc.device, 100, true).records.stream()
              .noneMatch(r -> AssistantSync.OFFER.equals(r.kind) && !r.deleted),
          "Private folder offers stay on the phone");

      long questionNote = store.save(0, "Question", "Original text", 0);
      JSONObject clarification = new JSONObject().put("type", "clarify")
          .put("identity", "clarify|" + questionNote).put("reason", "When?")
          .put("options", new JSONArray().put("Morning").put("Evening"))
          .put("sources", new JSONArray().put(new JSONObject().put("id", questionNote)
              .put("revision", ManagerAnalysis.fingerprint(store.note(questionNote)))));
      new ManagerStore(store).finish(0, List.of(store.note(questionNote)), List.of(clarification));
      SyncRecord question = liveOffer(sync.collect(0, pc.device, 100, true), "p-");
      sync.apply(pc.device, 0, List.of(decision(question, "answer", "Morning")));
      SyncRecord answered = liveOffer(sync.collect(0, pc.device, 100, true), "a-");
      require(new JSONObject(answered.body).getString("answer").equals("Morning"),
          "Accepted answer available to desktop");
      require(sync.apply(pc.device, 0, List.of(decision(answered, "edit_answer", "Evening"))).applied == 1,
          "Edited answer received");
      SyncRecord changed = liveOffer(sync.collect(0, pc.device, 100, true), "a-");
      require(!changed.uid.equals(answered.uid)
          && new JSONObject(changed.body).getString("answer").equals("Evening"),
          "Replacement closes the old answer and publishes the corrected answer");
      require(store.note(questionNote).body.equals("Original text"), "Note body remains intact");
      String uid = sync.noteUid(Long.toString(questionNote));
      long beforeImportance = sync.collect(0, pc.device, 100, true).next;
      store.saveImportance(questionNote, true, 180);
      require(store.setImportantDone(questionNote, true), "Important task completed");
      SyncRecord task = sync.collect(beforeImportance, pc.device, 100, false).records.stream()
          .filter(r -> r.isNote() && uid.equals(r.uid)).findFirst().orElseThrow();
      require(Boolean.TRUE.equals(task.important) && Boolean.TRUE.equals(task.importantDone)
          && Integer.valueOf(180).equals(task.urgentLead), "Importance-only edits enter sync");
      SyncRecord legacy = SyncRecord.fromJson(task.toJson());
      legacy.ts++;
      legacy.important = null;
      legacy.importantDone = null;
      legacy.urgentLead = null;
      sync.apply(pc.device, Long.MAX_VALUE, List.of(legacy));
      Note preserved = store.note(questionNote);
      require(preserved.important && preserved.importantDone && preserved.urgentLead == 180,
          "Legacy record preserves task fields");
    } finally {
      context.deleteDatabase(name);
    }
  }

  private static SyncRecord record(SyncStore.Batch batch, String kind) {
    return batch.records.stream().filter(r -> kind.equals(r.kind)).findFirst().orElseThrow();
  }

  private static SyncRecord liveOffer(SyncStore.Batch batch, String prefix) {
    return batch.records.stream().filter(r -> AssistantSync.OFFER.equals(r.kind)
        && !r.deleted && r.uid.startsWith(prefix)).findFirst().orElseThrow();
  }

  private static SyncRecord decision(SyncRecord offer, String action) throws Exception {
    return decision(offer, action, "Text");
  }

  private static SyncRecord decision(SyncRecord offer, String action, String text) throws Exception {
    SyncRecord record = new SyncRecord();
    record.kind = AssistantSync.DECISION;
    record.uid = offer.uid;
    record.ts = offer.ts + 1;
    record.body =
        new JSONObject()
            .put("version", offer.ts)
            .put("action", action)
            .put("title", "Decision")
            .put("text", text)
            .toString();
    return record;
  }

  private static void require(boolean passed, String label) {
    if (!passed) throw new AssertionError(label);
  }
}
