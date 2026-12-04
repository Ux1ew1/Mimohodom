package app.fastnotes;

import java.util.*;

/**
 * Сквозная проверка: настоящий Java-клиент (SyncClient) против настоящего сервера на Rust
 * (desktop/core/examples/headless.rs). Запускает tests/sync-e2e.cjs. Хранилище здесь — память:
 * проверяются протокол, шифрование и цикл обмена; SQLite-хранилище Android проверяется отдельно.
 */
public final class SyncE2ETest {
  /** Память вместо SQLite: тот же контракт SyncStore, упрощённое слияние «больший ts побеждает». */
  static final class Memory implements SyncStore {
    static final class Entry {
      SyncRecord rec;
      long seq;
      String from = "";
    }

    final String device;
    long hlc = 1, seq;
    final Map<String, Entry> entries = new LinkedHashMap<>();
    final Map<String, Peer> peers = new LinkedHashMap<>();
    final Map<String, org.json.JSONObject> memory = new LinkedHashMap<>();
    org.json.JSONArray memoryToSend = new org.json.JSONArray();
    long memorySent, memoryGot;

    Memory(String device) {
      this.device = device;
    }

    @Override public String deviceId() { return device; }
    @Override public String deviceName() { return "Тестовый телефон"; }
    @Override public Peer peer(String d) { return peers.get(d); }
    @Override public List<Peer> peers() { return new ArrayList<>(peers.values()); }
    @Override public void savePeer(Peer p) { peers.put(p.device, p); }
    @Override public void deletePeer(String d) { peers.remove(d); }
    @Override public void setHosts(String d, List<String> hosts) { peers.get(d).hosts = new ArrayList<>(hosts); }
    @Override public long memoryGeneration() { return 0; }
    @Override public long[] memoryProgress(String peer) { return new long[] {memorySent, memoryGot}; }
    @Override public MemoryBatch collectMemory(long since) {
      return new MemoryBatch(memoryToSend, since + memoryToSend.length(), false);
    }
    @Override public boolean receiveMemory(String peer, long generation, long sent, long received,
        org.json.JSONArray records) {
      memorySent = sent;
      memoryGot = received;
      memoryToSend = new org.json.JSONArray();
      for (int i = 0; i < records.length(); i++) {
        org.json.JSONObject fact = records.optJSONObject(i);
        memory.put(fact.optString("uid"), fact);
      }
      return true;
    }

    @Override
    public void progress(String d, long sent, long got, long when) {
      Peer p = peers.get(d);
      if (sent >= 0) p.sentSeq = sent;
      if (got >= 0) p.gotSeq = got;
      if (when >= 0) p.lastSync = when;
    }

    private long stamp() {
      hlc = Math.max(hlc + 1, System.currentTimeMillis());
      return hlc;
    }

    void put(SyncRecord r) {
      Entry e = new Entry();
      r.ts = stamp();
      e.rec = r;
      e.seq = ++seq;
      entries.put(r.kind + ":" + r.uid, e);
    }

    String localChat(String title) {
      SyncRecord r = new SyncRecord();
      r.kind = "chat";
      r.uid = SyncCrypto.randomHex(16);
      r.title = title;
      r.created = System.currentTimeMillis();
      put(r);
      return r.uid;
    }

    String liveNoteUid(String title) {
      for (SyncRecord n : live(false)) if (n.title.equals(title)) return n.uid;
      throw new AssertionError("нет заметки " + title);
    }

    void localMessage(String chat, String role, String body, String sourceUid) throws org.json.JSONException {
      SyncRecord r = new SyncRecord();
      r.kind = "message";
      r.uid = SyncCrypto.randomHex(16);
      r.chat = chat;
      r.role = role;
      r.body = body;
      r.created = System.currentTimeMillis();
      if (!sourceUid.isEmpty()) r.sources.put(new org.json.JSONObject().put("uid", sourceUid).put("title", "Купить молоко и хлеб"));
      put(r);
    }

    /** Стопка из верхней заметки и одной исходной; прежняя стопка компьютера разбирается. */
    void localStack(String topTitle, String memberTitle) {
      for (SyncRecord s : live("stack")) put(SyncRecord.tomb("stack", s.uid, 0));
      SyncRecord r = new SyncRecord();
      r.kind = "stack";
      r.uid = liveNoteUid(topTitle);
      r.members.add(liveNoteUid(memberTitle));
      put(r);
    }

    String localNote(String title, String body, String... images) {
      SyncRecord r = new SyncRecord();
      r.uid = SyncCrypto.randomHex(16);
      r.title = title;
      r.body = body;
      r.created = r.updated = System.currentTimeMillis();
      r.images.addAll(Arrays.asList(images));
      put(r);
      return r.uid;
    }

    void localEdit(String title, String body) {
      for (Entry e : new ArrayList<>(entries.values()))
        if (!e.rec.deleted && e.rec.isNote() && e.rec.title.equals(title)) {
          SyncRecord copy = SyncRecord.fromJson(e.rec.toJson());
          copy.body = body;
          copy.updated = System.currentTimeMillis();
          put(copy);
        }
    }

    void localDelete(String title) {
      for (Entry e : new ArrayList<>(entries.values()))
        if (!e.rec.deleted && e.rec.isNote() && e.rec.title.equals(title))
          put(SyncRecord.tomb("note", e.rec.uid, 0));
    }

    @Override
    public Batch collect(long since, String exclude, int limit, boolean allFolders) {
      long snapshot = seq;
      List<Entry> notes = new ArrayList<>(), folders = new ArrayList<>();
      for (Entry e : entries.values()) {
        boolean inRange = e.seq > since && e.seq <= snapshot && !e.from.equals(exclude);
        if (e.rec.isFolder()) {
          if (allFolders || inRange) folders.add(e);
        } else if (inRange) notes.add(e);
      }
      notes.sort(Comparator.comparingLong(x -> x.seq));
      Batch b = new Batch();
      b.more = notes.size() > limit;
      if (b.more) notes = notes.subList(0, limit);
      b.next = b.more ? notes.get(notes.size() - 1).seq : snapshot;
      for (Entry e : folders) b.records.add(e.rec);
      for (Entry e : notes) b.records.add(e.rec);
      return b;
    }

    @Override
    public Stats apply(String peerDevice, long sentSeq, List<SyncRecord> records) {
      Stats s = new Stats();
      for (SyncRecord r : records) {
        Entry old = entries.get(r.kind + ":" + r.uid);
        if (old != null && r.ts <= old.rec.ts) {
          s.ignored++;
          continue;
        }
        hlc = Math.max(hlc, r.ts);
        Entry e = new Entry();
        e.rec = r;
        e.seq = ++seq;
        e.from = peerDevice;
        entries.put(r.kind + ":" + r.uid, e);
        if ("assistant_decision".equals(r.kind)) {
          org.json.JSONObject decision = new org.json.JSONObject(r.body);
          Entry offer = entries.get("assistant_offer:" + r.uid);
          if (offer == null || offer.rec.ts != decision.getLong("version")
              || !"dismiss".equals(decision.getString("action")))
            throw new AssertionError("Unexpected decision from desktop");
          put(SyncRecord.tomb("assistant_offer", r.uid, 0));
          SyncRecord receipt = new SyncRecord();
          receipt.kind = "assistant_receipt";
          receipt.uid = r.uid;
          receipt.body = new org.json.JSONObject().put("request", r.ts).put("error", "").toString();
          put(receipt);
        }
        s.applied++;
      }
      return s;
    }

    List<SyncRecord> live(boolean folders) {
      List<SyncRecord> out = new ArrayList<>();
      for (Entry e : entries.values())
        if (!e.rec.deleted && (folders ? e.rec.isFolder() : e.rec.isNote())) out.add(e.rec);
      return out;
    }

    List<SyncRecord> live(String kind) {
      List<SyncRecord> out = new ArrayList<>();
      for (Entry e : entries.values()) if (!e.rec.deleted && e.rec.kind.equals(kind)) out.add(e.rec);
      return out;
    }
  }

  static final class MemFiles implements SyncClient.Files {
    final Map<String, byte[]> files = new TreeMap<>();
    final Set<String> referenced = new LinkedHashSet<>();

    @Override public List<String> missing() {
      List<String> out = new ArrayList<>();
      for (String n : referenced) if (!files.containsKey(n)) out.add(n);
      return out;
    }
    @Override public byte[] read(String name) { return files.get(name); }
    @Override public void write(String name, byte[] bytes) { files.put(name, bytes); }
  }

  private static void check(boolean ok, String name) {
    if (!ok) throw new AssertionError(name);
    System.out.println("  ok: " + name);
  }

  private static String sha(String value) throws Exception {
    return SyncCrypto.hex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  private static void refresh(Memory phone, MemFiles files) {
    files.referenced.clear();
    for (SyncRecord r : phone.live(false)) files.referenced.addAll(r.images);
    for (SyncRecord r : phone.live("message")) {
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\[\\[img:([^\\]]*)\\]\\]").matcher(r.body);
      while (m.find()) files.referenced.addAll(Arrays.asList(m.group(1).split(",")));
    }
  }

  public static void main(String[] args) throws Exception {
    SyncPairing.Code code = SyncPairing.parse(args[0]);
    Memory phone = new Memory(SyncCrypto.randomHex(16));
    MemFiles files = new MemFiles();
    SyncStore.Peer peer = new SyncStore.Peer();
    peer.device = code.device;
    peer.name = code.name;
    peer.secret = code.secret;
    peer.hosts = code.hosts;
    phone.savePeer(peer);
    SyncClient client = new SyncClient(phone, files, "android").timeouts(2000, 20000);

    // Первый обмен: телефон получает заметки, папку и картинку компьютера.
    SyncClient.Report r1 = client.sync(code.device);
    String pcFact = sha("итог по отчёту");
    check(phone.memory.containsKey(pcFact)
        && phone.memory.get(pcFact).getString("text").equals("итог по отчёту"), "факт памяти с компьютера");
    refresh(phone, files);
    for (int i = 0; i < 1; i++) {
      // картинки скачиваются после слияния: второй проход, как в приложении (missing() вычисляется заново)
      client = new SyncClient(phone, files, "android").timeouts(2000, 20000);
    }
    check(r1.received == 3, "получено заметок: " + r1.received);
    check(phone.live(true).size() == 1 && phone.live(true).get(0).name.equals("Работа"), "папка «Работа»");
    SyncRecord pcFolder = phone.live(true).get(0);
    check(Boolean.TRUE.equals(pcFolder.incognito), "инкогнито папки с компьютера");
    check(phone.live(false).size() == 3, "три заметки на телефоне");
    // Чат, сообщения, ссылки на заметки и стопка пришли с компьютера.
    SyncRecord fixtureReport = null, fixtureTop = null;
    for (SyncRecord n : phone.live(false)) {
      if (n.title.equals("Отчёт")) fixtureReport = n;
      if (n.title.equals("Итог")) fixtureTop = n;
    }
    check(phone.live("chat").size() == 1 && phone.live("chat").get(0).title.equals("Про отчёт"), "чат «Про отчёт»");
    check("note".equals(phone.live("chat").get(0).origin)
        && fixtureReport.uid.equals(phone.live("chat").get(0).noteUid), "происхождение чата по заметке");
    List<SyncRecord> pcMessages = phone.live("message");
    check(pcMessages.size() == 2, "два сообщения чата: " + pcMessages.size());
    SyncRecord answer = null;
    for (SyncRecord m : pcMessages) if (m.role.equals("assistant")) answer = m;
    check(answer != null && answer.body.contains("[[note:" + fixtureReport.uid + "]]"), "ссылка на заметку передана как uid");
    check(answer.sources.length() == 1 && answer.sources.getJSONObject(0).getString("uid").equals(fixtureReport.uid), "источник передан как uid");
    check(phone.live("stack").size() == 1 && phone.live("stack").get(0).uid.equals(fixtureTop.uid)
        && phone.live("stack").get(0).members.equals(Arrays.asList(fixtureReport.uid)), "стопка «Итог»");
    SyncRecord report = null;
    for (SyncRecord n : phone.live(false)) if (n.title.equals("Отчёт")) report = n;
    check(report != null && report.reminder == 1_900_000_000_000L && report.repeat == 5 && report.lead == 15, "поля напоминания");
    check(report != null && "[1900000000000,1900003600000]".equals(report.reminderTimes), "список дат с компьютера");
    check(report != null && report.plan != null && report.plan.contains("Сверить отчёт"), "план с компьютера");
    check(report != null && !report.folder.isEmpty(), "заметка в папке");
    check("- [x] **квартальный отчёт**".equals(report.body)
        && report.images.equals(Arrays.asList("chat-img.jpg", "img-one.jpg")), "чекбокс и порядок фото с компьютера");
    check(Boolean.TRUE.equals(report.important) && Boolean.FALSE.equals(report.importantDone)
        && Integer.valueOf(180).equals(report.urgentLead), "важность и интервал предупреждения с компьютера");
    SyncClient.Report r1b = client.sync(code.device);
    check(files.files.containsKey("img-one.jpg") && files.files.get("img-one.jpg").length == 9, "картинка скачана: " + r1b.imagesDown);
    check(files.files.containsKey("chat-img.jpg") && files.files.get("chat-img.jpg").length == 6, "картинка из чата скачана");
    check((files.files.get("img-one.jpg")[0] & 0xff) == 0xFF && (files.files.get("img-one.jpg")[1] & 0xff) == 0xD8, "байты картинки совпали");
    SyncRecord offer = new SyncRecord();
    offer.kind = "assistant_offer";
    offer.uid = "p-1";
    offer.body = new org.json.JSONObject().put("type", "clarify").put("sources",
        new org.json.JSONArray().put(new org.json.JSONObject().put("uid", fixtureTop.uid)
            .put("title", fixtureTop.title))).toString();
    phone.put(offer);
    client.sync(code.device);
    System.out.println("PHASE1");
    System.out.flush();
    new Scanner(System.in).nextLine(); // ждём, пока компьютер добавит заметку

    // Локальные изменения телефона: новая заметка с картинкой, правка, удаление.
    files.files.put("phone-img.jpg", new byte[] {(byte) 0xFF, (byte) 0xD8, 9, 9, (byte) 0xFF, (byte) 0xD9});
    String phoneNote = phone.localNote("С телефона", "Записал на ходу", "phone-img.jpg");
    SyncRecord source = phone.entries.get("note:" + phoneNote).rec;
    source.plan = "{\"v\":1,\"nodes\":[{\"id\":\"a\",\"k\":\"step\",\"t\":\"Билеты\"}]}";
    source.repeat = 5;
    source.reminder = 1_900_000_000_000L;
    source.reminderTimes = "[1900000000000,1900003600000]";
    source.important = true;
    source.importantDone = true;
    source.urgentLead = 720;
    phone.memoryToSend.put(new org.json.JSONObject().put("uid", sha("записал на ходу"))
        .put("category", "rule").put("kind", "note").put("source", phoneNote)
        .put("version", sha(source.updated + "\n" + source.title + "\n" + source.body))
        .put("text", source.body).put("stamp", 10).put("deleted", false));
    phone.localEdit("Покупки", "не нужен");
    phone.localEdit("Купить молоко и хлеб", "- [X] ***Купить молоко, хлеб и сыр***");
    phone.entries.get("note:" + phone.liveNoteUid("Купить молоко и хлеб")).rec.images
        .addAll(Arrays.asList("img-one.jpg", "chat-img.jpg"));
    // Чат телефона со ссылкой на заметку, картинкой и стопкой; стопка компьютера разбирается.
    files.files.put("phone-chat.jpg", new byte[] {(byte) 0xFF, (byte) 0xD8, 5, (byte) 0xFF, (byte) 0xD9});
    String chatUid = phone.localChat("С телефона");
    String linked = phone.liveNoteUid("Купить молоко и хлеб");
    phone.localMessage(chatUid, "user", "где молоко?", "");
    phone.localMessage(chatUid, "assistant", "Вот [[note:" + linked + "]]\n[[img:phone-chat.jpg]]", linked);
    phone.localStack("С телефона", "Купить молоко и хлеб");
    phone.localDelete("Отчёт");
    pcFolder.incognito = false;
    phone.put(pcFolder);
    SyncClient.Report r2 = client.sync(code.device);
    check(phone.live("assistant_decision").size() == 1, "решение компьютера получено");
    check(phone.peer(code.device).sentSeq >= phone.entries.get("assistant_receipt:p-1").seq,
        "подтверждение отправлено в том же обмене");
    refresh(phone, files);
    check(r2.received == 1, "получена добавленная на компьютере заметка: " + r2.received);
    check(r2.sent == 3 || r2.sent >= 3, "отправлено изменений: " + r2.sent);
    String pcNoteUid = phone.liveNoteUid("Новая с ПК");
    check(!pcNoteUid.isEmpty(), "заметка с компьютера пришла");
    SyncRecord pcNote = phone.entries.get("note:" + pcNoteUid).rec;
    check(pcNote.trashed != null && pcNote.trashed > 0, "дата корзины с компьютера");
    long trashedAt = pcNote.trashed;
    System.out.println("PHASE2 sent=" + r2.sent + " received=" + r2.received);
    phone.memoryToSend.put(new org.json.JSONObject().put("uid", pcFact).put("stamp", 11)
        .put("category", "").put("kind", "").put("source", "").put("version", "")
        .put("text", "").put("deleted", true));
    // Повторный обмен без изменений ничего не передаёт.
    SyncClient.Report r3 = client.sync(code.device);
    check(phone.memory.get(pcFact).optBoolean("deleted"), "отметка удаления памяти подтверждена");
    check(r3.sent == 0 && r3.received == 0, "повтор без изменений: sent=" + r3.sent + " received=" + r3.received);
    check(Long.valueOf(trashedAt).equals(phone.entries.get("note:" + pcNoteUid).rec.trashed),
        "дата корзины сохранена при повторном обмене");
    pcNote.trashed = 0L;
    phone.put(pcNote);
    check(client.sync(code.device).sent == 1, "восстановление отправлено компьютеру");
    // Сопряжение с неверным секретом отвергается.
    Memory stranger = new Memory(SyncCrypto.randomHex(16));
    SyncStore.Peer bad = new SyncStore.Peer();
    bad.device = code.device;
    bad.name = "x";
    bad.secret = new byte[16];
    bad.hosts = code.hosts;
    stranger.savePeer(bad);
    boolean rejected = false;
    try {
      new SyncClient(stranger, new MemFiles(), "android").timeouts(2000, 5000).sync(code.device);
    } catch (SyncClient.SyncException e) {
      rejected = true;
    }
    check(rejected, "чужой секрет отвергнут");
    System.out.println("E2E OK");
  }
}
