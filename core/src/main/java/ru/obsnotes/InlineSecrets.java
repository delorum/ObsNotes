package ru.obsnotes;

import static ru.obsnotes.SecretText.PLACEHOLDER;

import java.util.*;

/** Selection offsets and open ranges are in visible UTF-16 text, never in ciphertext. */
public final class InlineSecrets {
  private InlineSecrets() {}

  public record Open(int start, int end, String original) {
    public boolean contains(int at) {
      return at >= start && at <= end;
    }

    Open shift(int by) {
      return new Open(start + by, end + by, original);
    }

    Open clip(int left, int right) {
      return new Open(Math.max(start, left) - left, Math.min(end, right) - left, original);
    }
  }

  record Result(String body, List<Open> opened, int caret, boolean decrypted) {}

  private record Change(
      int start, int end, int from, int to, String replacement, String original) {}

  static List<Open> remap(
      List<Open> ranges, int offset, int prefix, int oldEnd, int newEnd, int left, int right) {
    if (ranges.isEmpty()) return List.of();
    var out = new ArrayList<Open>();
    for (Open r : ranges) {
      int a = offset + r.start, b = offset + r.end;
      if (oldEnd < a || oldEnd == a && prefix < a) {
        a += newEnd - oldEnd;
        b += newEnd - oldEnd;
      } else if (prefix < b || prefix == b && prefix == oldEnd) {
        // An edit spanning multiple open fragments must not give them overlapping text.
        a = Math.min(a, prefix);
        b = Math.max(newEnd, b + newEnd - oldEnd);
      }
      if (Math.max(left, a) < Math.min(right, b)) {
        Open mapped = new Open(a, b, r.original).clip(left, right);
        if (!out.isEmpty() && out.get(out.size() - 1).end > mapped.start) {
          Open previous = out.remove(out.size() - 1);
          mapped = new Open(previous.start, Math.max(previous.end, mapped.end), "");
        }
        out.add(mapped);
      }
    }
    return List.copyOf(out);
  }

  // A whole secret may have included trailing invisible routing tags. Reuse its
  // exact bytes only when they still belong to this range and the password matches.
  private static Change seal(String body, Open range, int from, int to, char[] password) {
    if (!range.original.isEmpty()) {
      try {
        String previous = SecretText.decrypt(range.original, password);
        int limit = from + previous.length();
        if (limit >= to
            && body.startsWith(previous, from)
            && TaggedText.parse(previous.substring(to - from)).clean.isEmpty())
          return new Change(range.start, range.end, from, limit, range.original, "");
      } catch (IllegalArgumentException changedPassword) {
        // A newly configured password must also work for already opened fragments.
      }
    }
    String raw = "`secret " + InlineCrypto.encrypt(body.substring(from, to), password) + "`";
    return new Change(range.start, range.end, from, to, raw, "");
  }

  private static int source(
      String display, List<SecretText.Secret> secrets, int at, boolean start) {
    int raw = TaggedText.sourceOffset(display, at, start);
    for (var s : secrets) {
      if (raw <= s.start()) break;
      if (raw < s.start() + PLACEHOLDER.length()) throw invalid();
      raw += s.raw().length() - PLACEHOLDER.length();
    }
    return raw;
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Выделите обычный текст или один зашифрованный фрагмент");
  }

  static Result toggle(String body, List<Open> opened, int start, int end, char[] password) {
    String display = SecretText.display(body), clean = TaggedText.parse(display).clean;
    var secrets = SecretText.scan(body);
    boolean selection = start != end;
    if (start < 0 || end > clean.length() || end < start) throw invalid();
    List<Change> changes = new ArrayList<>();
    Open active = opened.stream().filter(r -> r.contains(start)).findFirst().orElse(null);
    int pos = 0;
    for (var s : secrets) {
      int at = clean.indexOf(PLACEHOLDER, pos);
      if (at < 0) throw invalid();
      pos = at + PLACEHOLDER.length();
      if (selection && start < pos && end > at && (start != at || end != pos)) throw invalid();
      if (selection && (at != start || pos != end)) continue;
      var candidate = new Change(at, pos, s.start(), s.end(), "", s.raw());
      if (start >= at && start <= pos) {
        changes.clear();
        changes.add(candidate);
        break;
      }
      if (active == null) changes.add(candidate);
    }
    boolean decrypt = !changes.isEmpty();
    if (!decrypt) {
      List<Open> targets;
      if (selection) {
        var exact = new Open(start, end, "");
        for (var r : opened)
          if (start < r.end && end > r.start) {
            if (start != r.start || end != r.end)
              throw new IllegalArgumentException("Выделите открытый фрагмент целиком");
            exact = r;
          }
        targets = List.of(exact);
      } else if (active != null) targets = List.of(active);
      else if (!opened.isEmpty()) targets = opened;
      else targets = List.of(new Open(0, clean.length(), ""));
      for (var r : targets) {
        boolean whole = !selection && opened.isEmpty();
        int from = whole ? 0 : source(display, secrets, r.start, true);
        int to = whole ? body.length() : source(display, secrets, r.end, false);
        if (to < from || r.original.isEmpty() && body.substring(from, to).isBlank())
          throw new IllegalArgumentException("Сначала введите текст");
        String clear = body.substring(from, to);
        if (SecretText.has(clear)) throw invalid();
        changes.add(seal(body, r, from, to, password));
      }
    }
    return apply(body, opened, password, secrets.size(), changes, decrypt);
  }

  private static Result apply(
      String body,
      List<Open> opened,
      char[] password,
      int count,
      List<Change> changes,
      boolean decrypt) {
    var next = new StringBuilder(body);
    var ranges = new ArrayList<>(opened);
    int caret = 0;
    for (int i = changes.size() - 1; i >= 0; i--) {
      var ch = changes.get(i);
      String replacement = decrypt ? SecretText.decrypt(ch.original, password) : ch.replacement;
      if (decrypt && (SecretText.has(replacement) || replacement.contains(PLACEHOLDER)))
        throw invalid();
      next.replace(ch.from, ch.to, replacement);
      caret =
          ch.start
              + (decrypt ? TaggedText.parse(replacement).clean.length() : PLACEHOLDER.length());
      ranges.removeIf(r -> r.start == ch.start && r.end == ch.end);
      int delta = caret - ch.end;
      ranges.replaceAll(r -> r.start >= ch.end ? r.shift(delta) : r);
      if (decrypt) ranges.add(new Open(ch.start, caret, ch.original));
    }
    if (SecretText.scan(next.toString()).size() != count + (decrypt ? -1 : 1) * changes.size())
      throw new IllegalArgumentException("Разделите фрагменты пробелом и проверьте разметку");
    ranges.sort(Comparator.comparingInt(Open::start));
    return new Result(next.toString(), List.copyOf(ranges), caret, decrypt);
  }
}
