package ru.obsnotes.ui;

import android.graphics.Typeface;
import android.text.*;
import android.text.style.*;
import android.widget.EditText;
import ru.obsnotes.SecretText;

/** Locked payloads never enter the visible/accessibility text or the clipboard. */
final class SecretInput {
  private SecretInput() {}

  static boolean marker(CharSequence text, int at) {
    int start =
        TextUtils.lastIndexOf(text, '⟦', Math.max(0, at - SecretText.PLACEHOLDER.length()), at);
    return start >= 0
        && at <= start + SecretText.PLACEHOLDER.length()
        && start + SecretText.PLACEHOLDER.length() <= text.length()
        && TextUtils.regionMatches(
            text, start, SecretText.PLACEHOLDER, 0, SecretText.PLACEHOLDER.length());
  }

  static boolean decrypts(String text, ru.obsnotes.EditorParts.Part part, int start, int end) {
    if (start < 0 || end > text.length()) return false;
    if (start != end)
      return end - start == SecretText.PLACEHOLDER.length()
          && text.startsWith(SecretText.PLACEHOLDER, start);
    if (marker(text, start)) return true;
    for (var r : part.form().openSecrets) if (r.contains(start - part.start())) return false;
    int at = text.indexOf(SecretText.PLACEHOLDER, part.start());
    return at >= 0 && at < part.end();
  }

  private static final class OpenSpan extends UnderlineSpan {}

  static void underline(Editable text, ru.obsnotes.EditorParts parts) {
    for (var span : text.getSpans(0, text.length(), OpenSpan.class)) text.removeSpan(span);
    if (!parts.error.isEmpty()) return;
    for (var part : parts.parts)
      for (var r : part.form().openSecrets) {
        int a = part.start() + r.start(), b = part.start() + r.end();
        if (a >= 0 && a < b && b <= text.length())
          text.setSpan(new OpenSpan(), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      }
  }

  static void protect(EditText input) {
    input.setSaveEnabled(false);
    input.setFilters(
        new InputFilter[] {
          (source, start, end, dest, dstart, dend) -> {
            String before = dest.toString();
            int at = 0;
            while ((at = before.indexOf(SecretText.PLACEHOLDER, at)) >= 0) {
              int limit = at + SecretText.PLACEHOLDER.length();
              boolean overlap =
                  dstart < limit && dend > at || dstart == dend && dstart > at && dstart < limit;
              if (overlap && !(dstart <= at && dend >= limit))
                return dest.subSequence(dstart, dend);
              at = limit;
            }
            return null;
          }
        });
  }

  static void decorate(Editable text) {
    for (var span : text.getSpans(0, text.length(), StyleSpan.class)) text.removeSpan(span);
    String value = text.toString();
    int at = 0;
    while ((at = value.indexOf(SecretText.PLACEHOLDER, at)) >= 0) {
      int end = at + SecretText.PLACEHOLDER.length();
      text.setSpan(new ForegroundColorSpan(Ui.MUTED), at, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      text.setSpan(new StyleSpan(Typeface.ITALIC), at, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      at = end;
    }
  }
}
