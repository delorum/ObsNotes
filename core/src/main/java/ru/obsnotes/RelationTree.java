package ru.obsnotes;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;
import java.util.function.*;
import java.util.regex.Pattern;

/** Session graph. Each file is read once, and only the starting block's component is published. */
public final class RelationTree {
  private RelationTree() {}

  public record Key(String path, int offset) {}

  public record Node(
      RelationSearch.Related item, Events.Parent anchor, List<Events.Parent> parents) {
    public Key key() {
      return new Key(item.path(), item.block().start());
    }

    static Node of(String path, Markdown.Block block) {
      String root = Events.rootId(block.text());
      return new Node(
          new RelationSearch.Related(path, block, ""),
          root.isEmpty() ? null : new Events.Parent(path, root),
          Events.parents(path, block.text()).stream().distinct().toList());
    }
  }

  public record Seed(String path, String snapshot, int offset, String original) {
    public Key key() {
      return new Key(path, offset);
    }
  }

  public enum Phase {
    PARENTS,
    LISTING,
    READING,
    COMPLETE
  }

  public record Update(List<Node> nodes, int checked, int unreadable, Phase phase, int listed) {
    public boolean complete() {
      return phase == Phase.COMPLETE;
    }
  }

  public static final class Graph {
    private final Map<Key, Node> nodes = new LinkedHashMap<>();
    private final Map<Events.Parent, Node> roots = new HashMap<>();
    private final Map<Events.Parent, List<Node>> children = new HashMap<>();

    public void add(Node node) {
      if (nodes.putIfAbsent(node.key(), node) != null) return;
      if (node.anchor() != null) roots.putIfAbsent(node.anchor(), node);
      for (var ref : node.parents())
        children.computeIfAbsent(ref, ignored -> new ArrayList<>()).add(node);
    }

    public Node node(Key key) {
      return nodes.get(key);
    }

    public List<Node> parents(Node node) {
      return node.parents().stream()
          .map(roots::get)
          .filter(Objects::nonNull)
          .filter(parent -> !parent.key().equals(node.key()))
          .toList();
    }

    public List<Node> children(Node node) {
      if (node.anchor() == null) return List.of();
      return children.getOrDefault(node.anchor(), List.of());
    }
  }

  private static final Pattern ROOT_SCRIPT =
      Pattern.compile("outlinkinfo", Pattern.CASE_INSENSITIVE);

  public static void run(
      VaultStorage storage,
      Seed seed,
      LocalDate day,
      BooleanSupplier cancelled,
      Consumer<Update> updates)
      throws IOException {
    if (cancelled.getAsBoolean()) return;
    var scanner = new Scan(storage, cancelled, updates);
    var document = new Markdown(seed.snapshot());
    var block =
        document.blocks.stream()
            .filter(b -> b.start() == seed.offset() && b.text().equals(seed.original()))
            .findFirst()
            .orElseThrow(() -> new IOException("Сначала сохраните блок"));
    Node focus = Node.of(seed.path(), block);
    scanner.visited.add(seed.path());
    scanner.index.add(focus);
    scanner.include(focus);
    scanner.index(seed.path(), document);
    scanner.publish(Phase.PARENTS, 0);
    scanner.readParents();
    if (!scanner.pending.isEmpty()) scanner.publish(Phase.PARENTS, 0);
    if (cancelled.getAsBoolean()) return;

    String pivot =
        focus.anchor() != null || focus.parents().isEmpty()
            ? seed.path()
            : focus.parents().get(0).path();
    scanner.publish(Phase.LISTING, 0);
    var archive =
        RelationSearch.nearbyDays(
            storage, pivot, day, cancelled, count -> scanner.publish(Phase.LISTING, count));
    if (!archive.isEmpty()) scanner.publish(Phase.READING, archive.size());
    int initialChecked = scanner.checked;
    boolean firstResult = true;
    for (var entry : archive) {
      if (cancelled.getAsBoolean()) return;
      int before = scanner.checked;
      scanner.read(entry.path());
      scanner.readParents();
      if (scanner.checked != before
          && (before == initialChecked
              || scanner.checked / 16 != before / 16
              || firstResult && !scanner.pending.isEmpty())) {
        if (!scanner.pending.isEmpty()) firstResult = false;
        scanner.publish(Phase.READING, archive.size());
      }
    }
    scanner.publish(Phase.COMPLETE, archive.size());
  }

  private static final class Scan {
    final VaultStorage storage;
    final BooleanSupplier cancelled;
    final Consumer<Update> updates;
    final Graph index = new Graph();
    final Set<Key> visible = new HashSet<>();
    final Set<Events.Parent> wanted = new HashSet<>();
    final Set<String> visited = new HashSet<>();
    final Queue<String> parentFiles = new ArrayDeque<>();
    final List<Node> pending = new ArrayList<>();
    int checked, unreadable;

    Scan(VaultStorage storage, BooleanSupplier cancelled, Consumer<Update> updates) {
      this.storage = storage;
      this.cancelled = cancelled;
      this.updates = updates;
    }

    void include(Node first) {
      Deque<Node> queue = new ArrayDeque<>();
      queue.add(first);
      while (!queue.isEmpty() && !cancelled.getAsBoolean()) {
        Node node = queue.removeFirst();
        if (!visible.add(node.key())) continue;
        var item = node.item();
        pending.add(
            new Node(
                new RelationSearch.Related(item.path(), item.block()),
                node.anchor(),
                node.parents()));
        for (var ref : node.parents()) {
          if (wanted.add(ref)) {
            var parent = index.roots.get(ref);
            if (parent != null) queue.add(parent);
            else if (!visited.contains(ref.path())) parentFiles.add(ref.path());
          }
        }
        queue.addAll(index.children(node));
      }
    }

    void index(String path, Markdown file) {
      for (var block : file.blocks) {
        if (cancelled.getAsBoolean()) return;
        String text = block.text();
        if (!text.contains("#^") && !ROOT_SCRIPT.matcher(text).find()) continue;
        var node = Node.of(path, block);
        if (node.anchor() == null && node.parents().isEmpty()) continue;
        index.add(node);
        if ((node.anchor() != null && wanted.contains(node.anchor()))
            || node.parents().stream()
                .map(index.roots::get)
                .anyMatch(parent -> parent != null && visible.contains(parent.key())))
          include(node);
      }
    }

    void read(String path) {
      if (cancelled.getAsBoolean() || !visited.add(path)) return;
      checked++;
      try {
        String raw = storage.read(path);
        if (!cancelled.getAsBoolean() && (raw.contains("#^") || ROOT_SCRIPT.matcher(raw).find()))
          index(path, new Markdown(raw));
      } catch (IOException unavailable) {
        unreadable++;
      }
    }

    void readParents() {
      while (!parentFiles.isEmpty() && !cancelled.getAsBoolean()) read(parentFiles.remove());
    }

    void publish(Phase phase, int listed) {
      if (cancelled.getAsBoolean()) return;
      updates.accept(new Update(List.copyOf(pending), checked, unreadable, phase, listed));
      pending.clear();
    }
  }
}
