package app.fastnotes;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
final class ChatBlocksTest {
  static void check(boolean ok, String label) { if (!ok) throw new AssertionError(label); }
  static JSONObject block(String kind, Object n, String title) {
    JSONObject b = new JSONObject().put("kind", kind).put("n", n);
    if (title != null) b.put("title", title);
    return b;
  }
  static JSONObject map(Object v, JSONObject... rows) {
    JSONArray a = new JSONArray();
    for (JSONObject row : rows) a.put(row);
    return new JSONObject().put("v", v).put("blocks", a);
  }
  public static void main(String[] args) {
    String say = "Итог 5 470 ₽.\r\n \r\nБез даты 3 000 ₽.\n\nПо записи [[note:42]].";
    var lead = block("lead", 1, null);
    var aside = block("aside", 1, "Без даты");
    var fold = block("fold", 1, "Как посчитано");
    var valid = map(1, lead, aside, fold);
    var parsed = ChatBlocks.parse(say, valid);
    check(parsed.size() == 3, "accepts a useful composition");
    check(parsed.get(2).text().equals("По записи [[note:42]]."), "preserves note marker");
    check(ChatBlocks.parse("Щётка и масло.\n\n- Щётка\n- Масло", map(1, lead, block("list", 1, null))).size() == 2, "accepts shopping list");
    check(ChatBlocks.parse(say, map(3, lead, aside, fold)).isEmpty(), "unknown version");
    check(ChatBlocks.parse(say, map(1.0, lead, aside, fold)).isEmpty(), "integer version only");
    check(ChatBlocks.parse(say, map(1, lead, aside)).isEmpty(), "no dropped tail");
    check(ChatBlocks.parse(say, map(1, lead, aside, block("fold", 2, "Расчёт"))).isEmpty(), "no overrun");
    check(ChatBlocks.parse(say, map(1, lead, aside, block("html", 1, null))).isEmpty(), "unknown block");
    check(ChatBlocks.parse(say, map(1, lead, aside, block("fold", "1", "Расчёт"))).isEmpty(), "no coercion");
    check(ChatBlocks.parse(say, map(1, lead, aside, block("fold", 1, "<a>"))).isEmpty(), "literal title only");
    check(ChatBlocks.parse(say, map(1, fold, aside, fold)).isEmpty(), "visible answer required");
    check(ChatBlocks.parse(say, map(1, lead, lead, fold)).isEmpty(), "lead once");
    check(ChatBlocks.parse(say, map(1, lead, aside, fold).put("style", "red")).isEmpty(), "reject extra fields");
    check(ChatBlocks.parse("```\nкод\n```", map(1, lead)).isEmpty(), "code stays in legacy renderer");
    check(ChatBlocks.GUIDE.contains("presentation") && ChatBlocks.GUIDE.contains("actions"), "prompt contract");
    JSONArray history = new JSONArray().put(new JSONObject().put("role", "user").put("content", "Сколько чаевых?"))
        .put(new JSONObject().put("role", "assistant").put("content", say).put("presentation", valid.toString()));
    check(ChatBlocks.sameKinds(parsed, ChatBlocks.previousShape(history, "  СКОЛЬКО   чаевых ? ")), "reuse adjacent normalized question");
    check(ChatBlocks.previousShape(history, "Сколько чаевых за 2025?").isEmpty(), "changed period is a different question");
    history.put(new JSONObject().put("role", "user").put("content", "Другая тема"));
    check(ChatBlocks.previousShape(history, "Сколько чаевых?").isEmpty(), "no reuse across intervening turns");
    check(ChatBlocks.parse(say, map(1, aside, block("text", 1, null), fold)).isEmpty(), "start with main content");
    String designed = "Сводка расходов.\n\n5 470 ₽\n\n1. Сверить записи\n2. Уточнить остаток\n\nДетали [[note:42]].";
    var metric = block("metric", 1, "Итого за ноябрь");
    var steps = block("steps", 1, "Что дальше");
    var section = block("section", 1, "Расшифровка");
    var design = map(2, lead, metric, steps, section).put("intent", "summary");
    check(ChatBlocks.parse(designed, design).size() == 4, "experiment accepts native metric, steps and section");
    check(ChatBlocks.parse(designed, map(1, lead, metric, steps, section)).isEmpty(), "v1 still rejects new kinds");
    check(ChatBlocks.parse(designed, map(2, lead, metric, steps, section)).size() == 4, "one-off design needs no intent");
    check(ChatBlocks.parse(designed, map(2, lead, metric, steps, section).put("intent", "private 42")).isEmpty(), "no arbitrary saved identifiers");
    check(ChatBlocks.parse(designed.replace("1. Сверить", "- Сверить"), design).isEmpty(), "steps require numbered rows");
    check(ChatBlocks.parse(designed.replace("5 470 ₽", "Ссылка [[note:42]]"), design).isEmpty(), "metrics cannot absorb a source link");
    JSONArray designs = new JSONArray().put(new JSONObject().put("role", "assistant").put("content", designed)
        .put("presentation", design.toString())).put(new JSONObject().put("role", "user").put("content", "Другая тема"))
        .put(new JSONObject().put("role", "assistant").put("content", "Другой ответ"));
    String hint = ChatBlocks.reusableHint(designs);
    check(hint.contains("summary: lead, metric, steps, section"), "reuses a saved design across intervening turns");
    check(!hint.contains("5 470") && !hint.contains("42") && !hint.contains("Расшифровка"), "sends only design tokens");
    designs.put(new JSONObject().put("role", "assistant").put("content", "Новая сводка.")
        .put("presentation", map(2, lead).put("intent", "summary").toString()));
    check(!ChatBlocks.reusableHint(designs).contains("metric"), "most recent valid design wins per intent");
    System.out.println("ChatBlocksTest OK");
  }
}
