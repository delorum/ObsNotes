package ru.obsnotes;

import java.util.*;

/** One row in the parent picker, with a precomputed full-text search label. */
public record LinkTarget(int part, Events.Root root, String label, String searchText) {
  public static List<LinkTarget> choices(
      EditorState owner,
      int active,
      String replacing,
      List<Events.Root> roots,
      DayContentRules rules) {
    List<LinkTarget> choices = new ArrayList<>();
    Set<Integer> openStarts = new HashSet<>();
    if (owner.parts != null) {
      var refs = owner.parts.references(active);
      String destination = owner.parts.parts.get(active).form().destinationPath;
      if (owner.batch != null)
        for (var original : owner.batch.originals)
          if (original.sourcePath.equals(destination)) openStarts.add(original.start);
      for (int i = 0; i < owner.parts.parts.size(); i++) {
        var form = owner.parts.parts.get(i).form();
        if (i == active || WorkDaily.selected(form) || form.kind != Markdown.Kind.SECTION) continue;
        if (refs.stream()
            .anyMatch(
                ref ->
                    ref.local() && ref.part().equals(form.partId) && !ref.key().equals(replacing)))
          continue;
        String text = form.editableText().strip().replace('\n', ' ');
        String preview = text.length() > 50 ? text.substring(0, 50) + "…" : text;
        String prefix = "К части " + (i + 1);
        choices.add(new LinkTarget(i, null, prefix + " · " + preview, prefix + "\n" + text));
      }
    }
    // DiaryIndex already puts roots before candidates, retaining file order in each group.
    for (var root : roots) {
      if (openStarts.contains(root.block().start())) continue;
      String text = root.visibleText(rules);
      String context = DiaryLayout.fileName(root.path()) + " / " + root.block().section().title();
      String prefix = root.id().isEmpty() ? "Создать корневой · " : "";
      choices.add(
          new LinkTarget(
              -1, root, prefix + context + " / " + Events.caption(text), context + "\n" + text));
    }
    return List.copyOf(choices);
  }
}
