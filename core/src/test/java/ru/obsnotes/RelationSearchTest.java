package ru.obsnotes;

import static org.junit.Assert.*;

import java.io.*;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;

public class RelationSearchTest {
  @Test
  public void leadingLinksWrittenForTaskLikeRootLabelsRemainRecognizable() {
    Markdown note = new Markdown(doc(Events.root("- [x] A task ^event-root")));
    String linked =
        Events.link("Addition", new Events.Root(TODAY, note.blocks.get(0), "event-root"));
    assertTrue(Events.hasRelations(TODAY, linked));
    assertEquals(TODAY, Events.parent(TODAY, linked).orElseThrow().path());
  }

  @Test
  public void rootPickerDoesNotTreatAnAnchorWithoutCalloutAsExistingRoot() {
    Markdown source = new Markdown(doc("Ordinary reference ^event-root"));
    var options = new DiaryIndex().roots(TODAY, source, -1);
    assertEquals("", options.get(0).id());
    EditorState state = new EditorState();
    state.sourcePath = TODAY;
    state.sourceSnapshot = source.text;
    state.text = "Addition";
    state.attach(options.get(0));
    assertFalse(state.rootReplacement.isEmpty());
    assertEquals("event-root", Events.rootId(state.rootReplacement));
  }

  private static final LocalDate DAY = LocalDate.of(2026, 11, 15);
  private static final String TODAY = DiaryLayout.path(DAY);
  private static final String PAST = DiaryLayout.path(DAY.minusDays(1));
  private static final String FUTURE = DiaryLayout.path(DAY.plusDays(1));
  private static final String OLDER = DiaryLayout.path(DAY.minusDays(3));
  private static final String LATER = DiaryLayout.path(DAY.plusDays(4));
  private static final String ROOT = Events.root("Root ^event-root");
  private static final Events.Parent TARGET = new Events.Parent(TODAY, "event-root");

  private static String doc(String body) {
    return "## Заметки\n\n" + body + "\n";
  }

  private static String link(String target, String id, String body) {
    return "[[" + target.replaceFirst("\\.md$", "") + "#^" + id + "|Root]]\n" + body;
  }

  private static String child(String body) {
    return link(TODAY, TARGET.id(), body);
  }

  private static final class Storage implements VaultStorage {
    final Map<String, String> files = new LinkedHashMap<>();
    final List<String> reads = new ArrayList<>();
    final List<String> listed = new ArrayList<>();
    int enumerations;
    Runnable onRead = () -> {};
    Runnable onEnumerate = () -> {};

    public String read(String path) throws IOException {
      reads.add(path);
      onRead.run();
      if (!files.containsKey(path)) throw new FileNotFoundException(path);
      return files.get(path);
    }

    public void write(String path, String text) {
      throw new AssertionError("Relation lookup must never write");
    }

    public List<String> dailyNotes() {
      enumerations++;
      onEnumerate.run();
      return listed.isEmpty() ? new ArrayList<>(files.keySet()) : listed;
    }
  }

  private static RelationTree.Seed seed(String text) {
    var block = new Markdown(text).blocks.get(0);
    return new RelationTree.Seed(TODAY, text, block.start(), block.text());
  }

  private static List<String> preview(List<RelationTree.Node> nodes) {
    return nodes.stream().map(n -> n.item().preview()).toList();
  }

  @Test
  public void readsEachFileOnceAndFindsAncestorsAndNestedBranchesInEitherFileOrder()
      throws IOException {
    var storage = new Storage();
    var entry = seed(doc(link(PAST, "event-root", link(FUTURE, "second", "Entry"))));
    storage.files.put(OLDER, doc(link(LATER, "intermediate", "Nested")));
    storage.files.put(
        LATER, doc(link(PAST, "event-root", Events.root("Intermediate ^intermediate"))));
    storage.files.put(FUTURE, doc(Events.root("Another ^second")));
    storage.files.put(PAST, doc(ROOT + "\n\n" + link("", "event-root", "Local")));
    var updates = new ArrayList<RelationTree.Update>();
    var graph = new RelationTree.Graph();
    storage.onEnumerate =
        () -> {
          assertEquals(List.of("Entry"), preview(updates.get(0).nodes()));
          assertEquals(List.of("Root", "Another"), preview(graph.parents(graph.node(entry.key()))));
        };
    RelationTree.run(
        storage,
        entry,
        DAY,
        () -> false,
        update -> {
          updates.add(update);
          update.nodes().forEach(graph::add);
        });
    var focus = graph.node(entry.key());
    assertEquals(List.of("Root", "Another"), preview(graph.parents(focus)));
    assertTrue(graph.children(focus).isEmpty());
    var parent = graph.parents(focus).get(0);
    assertEquals(List.of("Entry", "Local", "Intermediate"), preview(graph.children(parent)));
    var intermediate = graph.children(parent).get(2);
    assertEquals(List.of("Root"), preview(graph.parents(intermediate)));
    assertEquals(List.of("Nested"), preview(graph.children(intermediate)));
    assertEquals(1, storage.enumerations);
    assertEquals(List.of(PAST, FUTURE, OLDER, LATER), storage.reads);
    assertTrue(updates.get(updates.size() - 1).complete());
  }

  @Test
  public void externalRootAndCycleAreFoundWithoutPublishingUnrelatedEvents() throws IOException {
    var storage = new Storage();
    String external = "События/Корень.md";
    var entry = seed(doc(link(external, "other", ROOT)));
    storage.files.put(external, doc(child(Events.root("Outside ^other"))));
    storage.files.put(
        PAST,
        doc(
            link("", TARGET.id(), "Different file")
                + "\n\n"
                + link(TODAY, TARGET.id() + "-suffix", "Wrong ID")
                + "\n\n"
                + link("", "other", child("Addition"))));
    var nodes = new ArrayList<RelationTree.Node>();
    RelationTree.run(storage, entry, DAY, () -> false, update -> nodes.addAll(update.nodes()));
    assertEquals(List.of(external, PAST), storage.reads);
    assertEquals(List.of("Root", "Outside", "Addition"), preview(nodes));
  }

  @Test
  public void cancellationDuringReadStopsAndMissingFileCountsOnce() throws IOException {
    var storage = new Storage();
    storage.files.put(PAST, doc(child("Past")));
    storage.files.put(FUTURE, doc(child("Future")));
    var entry = seed(doc(ROOT));
    AtomicBoolean cancelled = new AtomicBoolean();
    storage.onRead = () -> cancelled.set(true);
    var updates = new ArrayList<RelationTree.Update>();
    RelationTree.run(storage, entry, DAY, cancelled::get, updates::add);
    assertEquals(List.of(PAST), storage.reads);
    assertEquals(
        List.of(RelationTree.Phase.PARENTS, RelationTree.Phase.LISTING, RelationTree.Phase.READING),
        updates.stream().map(RelationTree.Update::phase).toList());

    var missing = seed(doc(link("External/Absent", "missing", "Orphan")));
    updates.clear();
    storage.onRead = () -> {};
    RelationTree.run(storage, missing, DAY, () -> false, updates::add);
    assertEquals(1, updates.get(updates.size() - 1).unreadable());
    assertTrue(updates.get(updates.size() - 1).complete());
  }

  @Test
  public void showsArchiveDiscoveryBeforeReadingAndPublishesTheFirstReadImmediately()
      throws IOException {
    var storage = new Storage();
    for (int i = 1; i <= 34; i++)
      storage.files.put(DiaryLayout.path(DAY.minusDays(i)), doc("Unrelated"));
    var updates = new ArrayList<RelationTree.Update>();
    storage.onEnumerate =
        () -> {
          var latest = updates.get(updates.size() - 1);
          assertEquals(RelationTree.Phase.LISTING, latest.phase());
          assertEquals(0, latest.checked());
        };
    storage.onRead =
        () -> {
          if (storage.reads.size() != 1) return;
          var latest = updates.get(updates.size() - 1);
          assertEquals(RelationTree.Phase.READING, latest.phase());
          assertEquals(34, latest.listed());
          assertEquals(0, latest.checked());
          assertTrue(
              updates.stream()
                  .anyMatch(
                      u ->
                          u.phase() == RelationTree.Phase.LISTING
                              && u.listed() == 32
                              && u.checked() == 0));
        };
    RelationTree.run(storage, seed(doc(ROOT)), DAY, () -> false, updates::add);
    var firstRead =
        updates.stream()
            .filter(u -> u.phase() == RelationTree.Phase.READING && u.checked() > 0)
            .findFirst()
            .orElseThrow();
    assertEquals(1, firstRead.checked());
    assertEquals(34, updates.get(updates.size() - 1).checked());
  }

  @Test
  public void opensCurrentBlockAfterOffsetsChangeAndRejectsAmbiguousOrRemovedChildren() {
    String child = child("Original");
    Markdown before = new Markdown(doc(child));
    var selected = new RelationSearch.Related(PAST, before.blocks.get(0));
    Markdown shifted = new Markdown(doc("Before\n\n" + child));
    assertEquals(
        shifted.blocks.get(1), RelationSearch.currentBlock(shifted, selected).orElseThrow());
    Markdown duplicates = new Markdown(doc("Before\n\n" + child + "\n\n" + child));
    assertTrue(RelationSearch.currentBlock(duplicates, selected).isEmpty());
    assertTrue(RelationSearch.currentBlock(new Markdown(doc("New text")), selected).isEmpty());
  }

  @Test
  public void opensUpdatedRootByItsUniqueAnchor() {
    var old = new RelationSearch.Related(TODAY, new Markdown(doc(ROOT)).blocks.get(0));
    var current = new Markdown(doc("Before\n\n" + ROOT.replace("Root ^", "Edited ^")));
    assertEquals(current.blocks.get(1), RelationSearch.currentBlock(current, old).orElseThrow());
  }
}
