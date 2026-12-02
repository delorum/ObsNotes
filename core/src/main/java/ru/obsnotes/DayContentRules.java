package ru.obsnotes;

import java.io.*;
import java.util.*;
import java.util.regex.*;

/** Display filtering is separate from source blocks, offsets and save/delete operations. */
public final class DayContentRules {
  public static final String PATH = "Скрипты/Modules/Дневник/diaryCleanUtils.js";
  public static final DayContentRules EMPTY = new DayContentRules(List.of(), List.of());
  private final Set<String> excluded;
  private final List<String> contains;

  public DayContentRules(Collection<String> excluded, Collection<String> contains) {
    this.excluded = Set.copyOf(excluded);
    this.contains = List.copyOf(contains);
  }

  public Set<String> excludedLines() {
    return excluded;
  }

  public List<String> excludedContains() {
    return contains;
  }

  public static DayContentRules parse(String script) {
    return new DayContentRules(
        JsStringLists.read(script, "excludeLines"), JsStringLists.read(script, "excludeContains"));
  }

  public static DayContentRules load(VaultStorage storage) throws IOException {
    try {
      return parse(storage.read(PATH));
    } catch (FileNotFoundException missing) {
      return EMPTY;
    } catch (IllegalArgumentException invalid) {
      throw new IOException(invalid.getMessage(), invalid);
    }
  }

  public boolean excluded(String line) {
    String raw = line.strip(), clean = CrossReferences.clean(raw);
    return excluded.contains(raw)
        || excluded.contains(clean)
        || contains.stream().anyMatch(part -> raw.contains(part) || clean.contains(part));
  }

  /** Cleanup exclusions do not hide actionable daily checkboxes. */
  public boolean hidden(String line) {
    return excluded(line) && !DiaryTasks.isSupported(line);
  }

  public static boolean emptyDiaryTask(String line) {
    String clean = CrossReferences.clean(line).strip();
    if (!DiaryTasks.isSupported(clean)) return false;
    if (clean.startsWith("- [ ]")) return true;
    String normalized = clean.replace("#task/diary", "#task/dairy").replace("- [X]", "- [x]");
    return normalized.startsWith("- [x] #task/dairy/car Не ездил на машине")
        || normalized.startsWith("- [x] #task/dairy/diet не соблюдал диету");
  }

  public static boolean emptyDataviewValue(String value) {
    String text = value.strip();
    return text.isEmpty() || text.startsWith("Заполни");
  }

  public static boolean emptyDataviewKey(String line) {
    String clean = CrossReferences.clean(line).strip();
    var field = Markdown.FIELD.matcher(clean);
    if (!field.matches() || !emptyDataviewValue(field.group(2))) return false;
    // Template prompts are empty even for keys whose truly blank lines have JS exceptions.
    if (!field.group(2).isBlank()) return true;
    String key = field.group(1);
    return !Set.of("ФотоПогоды", "ShortDescr", "ShortDescrWeek").contains(key);
  }

  public boolean countable(String line) {
    String clean = CrossReferences.clean(line).strip();
    return !clean.isBlank() && !excluded(line) && !emptyDiaryTask(line) && !emptyDataviewKey(line);
  }

  public record View(List<MarkdownLines.Line> lines, String raw, String text, boolean counted) {}

  public record Item(Markdown.Block original, boolean projection, View view, String path) {
    public Item(Markdown.Block original, boolean projection, View view) {
      this(original, projection, view, "");
    }
  }

  private static final String RELATION_CALLOUT = "> [!info]- Дополнения к событию";
  private static final java.util.regex.Pattern RELATION_VIEW =
      java.util.regex.Pattern.compile(
          "скрипты/dataview/outlinkinfo",
          java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);

  private static int generatedRelationEnd(List<MarkdownLines.Line> lines, int start) {
    if (start + 2 >= lines.size()
        || !lines.get(start + 1).text().stripTrailing().equals("> ```dataviewjs")) return -1;
    boolean generated = false;
    for (int i = start + 2; i < lines.size(); i++) {
      String line = lines.get(i).text();
      if (!line.startsWith(">") || line.startsWith("> [!")) return -1;
      if (line.stripTrailing().equals("> ```")) return generated ? i : -1;
      if (RELATION_VIEW.matcher(line).find()) generated = true;
    }
    return -1;
  }

  public View view(String source) {
    List<MarkdownLines.Line> visible = new ArrayList<>();
    boolean counted = false, workCallout = false;
    var lines = MarkdownLines.scan(source);
    for (int i = 0; i < lines.size(); i++) {
      var line = lines.get(i);
      if (!line.literal() && line.text().stripTrailing().equals(RELATION_CALLOUT)) {
        int end = generatedRelationEnd(lines, i);
        if (end >= 0) {
          workCallout = false;
          i = end;
          continue;
        }
      }
      if (!line.literal() && line.text().matches("^> \\[!info]- Работа за \\d{4}-\\d{2}-\\d{2}.*$"))
        workCallout = true;
      else if (workCallout && !line.literal() && line.text().matches("^> \\[![^]]+].*$"))
        workCallout = false;
      if (workCallout) {
        if (line.text().stripLeading().startsWith(">") || line.text().isBlank()) continue;
        workCallout = false;
      }
      if (!line.literal() && hidden(line.text())) continue;
      visible.add(line);
      boolean rootLink = line.start() == 0 && line.text().matches("^\\[\\[[^\\n]*#\\^[^\\n]*]]$");
      if (!rootLink && (line.literal() && !line.text().isBlank() || countable(line.text())))
        counted = true;
    }
    String raw = String.join("\n", visible.stream().map(MarkdownLines.Line::text).toList()).strip();
    return new View(List.copyOf(visible), raw, CrossReferences.clean(raw), counted);
  }
}
