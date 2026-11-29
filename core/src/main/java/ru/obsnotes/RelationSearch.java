package ru.obsnotes;

import java.io.*;
import java.time.*;
import java.util.*;
import java.util.function.*;

/** Shared file ordering and block identity for the relation browser. */
public final class RelationSearch {
  private RelationSearch() {}

  public record Related(String path, Markdown.Block block, String preview) {
    public Related(String path, Markdown.Block block) {
      this(path, block, visible(block.text()));
    }

    public String location() {
      return DiaryLayout.fileName(path) + " / " + block.section().title();
    }

    private static String visible(String text) {
      if (!Events.rootId(text).isEmpty()) text = text.substring(0, Events.rootCalloutStart(text));
      return CrossReferences.clean(text);
    }
  }

  record DatedPath(String path, LocalDate date, long distance) {}

  static List<DatedPath> nearbyDays(
      VaultStorage storage,
      String rootPath,
      LocalDate sourceDay,
      BooleanSupplier cancelled,
      IntConsumer listed)
      throws IOException {
    LocalDate rootDay = date(rootPath);
    long origin = (rootDay == null ? sourceDay : rootDay).toEpochDay();
    List<DatedPath> days = new ArrayList<>();
    Set<String> seen = new HashSet<>(Set.of(rootPath));
    storage.visitDailyNotes(
        cancelled,
        path -> {
          if (cancelled.getAsBoolean() || !seen.add(path)) return;
          LocalDate day = date(path);
          if (day != null) {
            days.add(new DatedPath(path, day, Math.abs(day.toEpochDay() - origin)));
            if (days.size() % 32 == 0) listed.accept(days.size());
          }
        });
    if (!cancelled.getAsBoolean())
      days.sort(
          Comparator.comparingLong(DatedPath::distance)
              .thenComparing(DatedPath::date)
              .thenComparing(DatedPath::path));
    return days;
  }

  static LocalDate date(String path) {
    int start = path.lastIndexOf('/') + 1;
    if (path.length() < start + 10) return null;
    try {
      return LocalDate.parse(path.substring(start, start + 10));
    } catch (DateTimeException invalid) {
      return null;
    }
  }

  /**
   * Locate the same block again after rereading its file, including edits before its old offset.
   */
  public static Optional<Markdown.Block> currentBlock(Markdown doc, Related selected) {
    Markdown.Block previous = selected.block();
    var equal =
        doc.blocks.stream()
            .filter(
                block ->
                    block.section().heading().equals(previous.section().heading())
                        && block.text().equals(previous.text()))
            .toList();
    var atOriginalPosition =
        equal.stream().filter(block -> block.start() == previous.start()).findFirst();
    if (atOriginalPosition.isPresent()) return atOriginalPosition;
    if (equal.size() == 1) return Optional.of(equal.get(0));
    String id = Events.rootId(previous.text());
    if (id.isEmpty()) return Optional.empty();
    var anchors =
        doc.blocks.stream().filter(block -> id.equals(Events.rootId(block.text()))).toList();
    return anchors.size() == 1 ? Optional.of(anchors.get(0)) : Optional.empty();
  }
}
