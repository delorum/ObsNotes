package ru.obsnotes;

import static org.junit.Assert.*;

import java.time.*;
import org.junit.Test;

public class FieldBlockTest {
  private static EditorState state(String body) {
    var m = new Markdown("## Заметки\n\n" + body + "\n");
    var b = m.blocks.get(0);
    EditorState s = new EditorState();
    s.fresh = false;
    s.sourcePath = s.destinationPath = "day.md";
    s.sourceSnapshot = s.destinationSnapshot = m.text;
    s.original = s.text = b.text();
    s.start = b.start();
    s.end = b.end();
    s.initializeRoutes(m);
    return s;
  }

  @Test
  public void existingFieldsExposeOnlyValuesAndPreserveKeysIncludingEmptyValues() {
    var s = state("Погода:: снег\nShortDescr:: события");
    assertEquals(2, s.fieldCount());
    assertEquals("Погода", s.fieldName(0));
    assertEquals("снег\nсобытия", s.editableText());
    s.editField(0, "");
    s.editField(1, "новое");
    assertEquals("Погода::\nShortDescr:: новое", s.savedText());
    var m = new Markdown(s.sourceSnapshot);
    assertTrue(
        VaultRepository.plan(s, m, m, m, LocalDate.now(), LocalDateTime.now())
            .get(0)
            .after()
            .contains("Погода::\nShortDescr:: новое"));
  }

  @Test
  public void editingValueKeepsHiddenTagsAndRootAnchor() {
    var s = state(Events.root("Погода:: снег #crossOneLine/Утро"));
    String id = Events.id(s.text);
    assertEquals("снег", s.fieldValue(0));
    s.editField(0, "ветер");
    assertEquals("ветер", s.editableText());
    assertTrue(s.savedText().contains("Погода:: ветер #crossOneLine/Утро ^" + id));
    assertTrue(s.savedText().contains("outLinkInfo"));
  }

  @Test
  public void pastedLineBreaksStayInValueAndCannotCreateAnotherField() {
    var s = state("Погода:: ясно");
    s.editField(0, "новое\r\nКлюч:: значение");
    assertEquals(1, s.fieldCount());
    assertEquals("новое; Ключ:: значение", s.fieldValue(0));
    assertTrue(s.savedText().startsWith("Погода:: новое; Ключ:: значение"));
  }

  @Test
  public void ordinaryNotesAndNewFieldLikeTextRemainOrdinaryEditor() {
    assertEquals(0, state("Погода:: снег\nобычный текст").fieldCount());
    var s = new EditorState();
    s.edit("Поле:: значение");
    assertEquals("Поле:: значение", s.editableText());
    assertEquals(0, s.fieldCount());
  }

  @Test
  public void indentationSurvivesAndAnEditedFieldUsesOneSpace() {
    var f = FieldBlock.parse("  Key::\tvalue\nOther::old");
    assertEquals("  Key:: other\nOther::old", f.edit(0, "\t  other"));
  }

  @Test
  public void transferringTextToAFieldUsesOneSpaceBeforeTheFirstValue() {
    var doc = new Markdown("## Поля\n\nMetric::\n");
    var target =
        doc.targets(doc).stream()
            .filter(t -> t.kind() == Markdown.Kind.FIELD)
            .findFirst()
            .orElseThrow();
    assertEquals(
        "## Поля\n\nMetric:: новое\n",
        doc.insert(target, "\t новое", LocalDate.of(2026, 12, 5), doc).text);
  }

  @Test
  public void whitespaceOnlyValuesAreWrittenWithoutATrailingSpace() {
    var fields = FieldBlock.parse("  Key:: old");
    assertEquals("  Key::", fields.edit(0, " \t "));
    var source = new Markdown("## Поля\n\nKey:: old\n");
    var result = InlineFields.write(source, java.util.Map.of("Key", " \t "), "## Поля", source);
    assertEquals("## Поля\n\nKey::\n", result.text);
  }

  @Test
  public void specializedFieldWritesNormalizeTheSeparatorAndKeepAnExistingAnchor() {
    String heading = "## Погода";
    var source = new Markdown(heading + "\n\nПогода::\t^event-1\n");
    assertEquals("", InlineFields.value(source, "Погода"));
    var updated =
        InlineFields.write(source, java.util.Map.of("Погода", "   ясно"), heading, source);
    assertEquals(heading + "\n\nПогода:: ясно ^event-1\n", updated.text);
    var empty = InlineFields.write(updated, java.util.Map.of("Погода", ""), heading, source);
    assertEquals(heading + "\n\nПогода:: ^event-1\n", empty.text);
  }
}
