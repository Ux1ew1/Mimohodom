package app.fastnotes;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

final class AgentMemoryStorageTest {
  private static final String PREF = "Я предпочитаю краткие ответы";
  private static final String NEW_PREF = "Теперь я предпочитаю подробные ответы";
  private static final String PROJECT = "Проект Атлас ведём в Казани";

  static void run(Context context) throws Exception {
    String file = "agent-memory-test-" + java.util.UUID.randomUUID() + ".db";
    try {
      try (Store store = new Store(context, file)) {
        exercise(store);
        var db = store.getWritableDatabase();
        db.execSQL("DROP TABLE agent_memory");
        db.execSQL("DROP TABLE agent_memory_state");
        db.execSQL("DROP TABLE agent_memory_peers");
        db.setVersion(23);
      }
      try (Store upgraded = new Store(context, file)) {
        check(new AgentMemory(upgraded).generation() < 0, "upgraded memory disabled");
        check(upgraded.chatExists(2), "upgrade retains existing chats");
      }
    } finally {
      context.deleteDatabase(file);
    }
  }

  private static void exercise(Store store) throws Exception {
    AgentMemory memory = new AgentMemory(store);
    long chat = store.newChat("Первый");
    long note = store.save(0, "Атлас", PROJECT, 0);
    long id = store.message(chat, "user", PREF, new JSONArray());
    check(!memory.new Session(id, PREF).active(), "disabled by default");
    memory.enable(true);
    AgentMemory.Session first = memory.new Session(id, PREF);
    ChatRunner.agentReply(store, "test", PREF, new JSONArray(), 0, 1600, payload -> {
      check(payload.getJSONArray("messages").getJSONObject(0).getString("content")
          .contains("необязательном массиве memory"), "one request asks for facts");
      return response(new JSONArray().put(fact(PREF, 0, PREF, "preference"))
          .put(fact(PROJECT, note, PROJECT, "project"))
          .put(fact("Неподтверждённое правило", 0, "Чужая цитата", "rule")));
    }, first);
    first.save();
    check(memory.facts().size() == 2, "facts from message and note only");

    long secondChat = store.newChat("Второй");
    long next = store.message(secondChat, "user", NEW_PREF, new JSONArray());
    AgentMemory.Session correction = memory.new Session(next, NEW_PREF);
    JSONArray used = correction.prepare(NEW_PREF, new JSONArray());
    check(used.length() == 1 && used.getJSONObject(0).getString("text").equals(PREF),
        "general preference reaches a new chat and unrelated project is omitted");
    String replaced = used.getJSONObject(0).getString("id");
    correction.proposals(new JSONArray().put(fact(NEW_PREF, 0, NEW_PREF, "preference")
        .put("replace", replaced)));
    correction.save();
    check(memory.facts().stream().noneMatch(f -> f.text().equals(PREF)), "correction replaces");
    first.save();
    check(memory.facts().stream().noneMatch(f -> f.text().equals(PREF)), "old proposal cannot restore fact");

    long request = store.message(secondChat, "user", "Где проект Атлас?", new JSONArray());
    AgentMemory.Session session = memory.new Session(request, "Где проект Атлас?");
    check(session.prepare("Атлас", new JSONArray()).length() == 2, "relevant project is retrieved");
    JSONArray sources = new JSONArray();
    session.addProvenance(store, sources);
    check(sources.length() == 1 && sources.getJSONObject(0).getLong("id") == note,
        "note-memory provenance survives in the reply");

    FolderStore folders = new FolderStore(store);
    long privateFolder = folders.create("Закрытые", false);
    store.getWritableDatabase().execSQL("UPDATE notes SET folder=? WHERE id=?",
        new Object[] {privateFolder, note});
    folders.setIncognito(privateFolder, true);
    check(memory.facts().size() == 1, "incognito source hidden");
    check(!memory.collect(0).records().toString().contains(PROJECT), "incognito fact excluded from wire");
    folders.setIncognito(privateFolder, false);
    store.save(note, "Атлас", "Проект передан", 0);
    check(memory.facts().size() == 1, "changed source hidden");

    String back = "Снова хочу краткие ответы";
    long backId = store.message(secondChat, "user", back, new JSONArray());
    AgentMemory.Session secondCorrection = memory.new Session(backId, back);
    String current = secondCorrection.prepare(back, new JSONArray()).getJSONObject(0).getString("id");
    secondCorrection.proposals(new JSONArray().put(fact(PREF, 0, back, "preference")
        .put("replace", current)));
    secondCorrection.save();
    check(memory.facts().size() == 1 && memory.facts().get(0).text().equals(PREF),
        "a new explicit correction can restore an earlier value");

    JSONArray beforeClear = memory.collect(0).records();
    memory.clear();
    memory.apply(beforeClear);
    correction.save();
    check(memory.facts().isEmpty(), "clear survives replay and in-flight proposals");
    JSONArray erased = memory.collect(0).records();
    check(erased.length() >= 2 && !erased.toString().contains(NEW_PREF), "deletions carry no facts");
  }

  private static JSONObject fact(String text, long note, String quote, String category) throws Exception {
    return new JSONObject().put("text", text).put("note", note).put("quote", quote).put("category", category);
  }

  private static JSONObject response(JSONArray facts) throws Exception {
    return new JSONObject().put("choices", new JSONArray().put(new JSONObject()
        .put("finish_reason", "stop")
        .put("message", new JSONObject().put("content", new JSONObject()
            .put("say", "Понял.").put("actions", new JSONArray()).put("memory", facts).toString()))));
  }

  private static void check(boolean passed, String message) {
    if (!passed) throw new AssertionError(message);
  }
}
