#!/usr/bin/env python3
"""Opt-in UI regressions on an unlocked phone; writes only an isolated SAF test vault.

Run: python3 tools/device_day_navigation.py --serial SERIAL
Requires an existing persisted SAF grant for Documents/ObsNotes-EditorCheck.
The original app preferences (including pending editor state) are restored on exit.
No production note is opened by this test.
"""
import argparse
import datetime as dt
import json
import re
import shlex
import subprocess
import tempfile
import time
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

FIXTURE = 'ObsNotes-EditorCheck'
PHONE = '/sdcard/Documents/' + FIXTURE
URI = 'content://com.android.externalstorage.documents/tree/primary%3ADocuments%2F' + FIXTURE
ADB = []
APK = None


def adb(*args, data=None):
    return subprocess.check_output(ADB + list(args), input=data, timeout=45)


def preferences():
    return adb('exec-out', 'run-as', 'ru.obsnotes', 'cat', 'shared_prefs/obsnotes.xml')


def write_preferences(data):
    adb('shell', 'run-as ru.obsnotes sh -c ' + shlex.quote('cat > shared_prefs/obsnotes.xml'), data=data)


def assert_unlocked():
    state = adb('shell', 'dumpsys', 'window', 'policy').decode()
    if not re.search(r'\bshowing=false\b', state):
        raise AssertionError('Phone is locked; UI input refused')


def tree(allow_missing=False):
    assert_unlocked()
    adb('shell', 'uiautomator', 'dump', '/data/local/tmp/obsnotes-navigation.xml')
    root = ET.fromstring(adb('exec-out', 'cat', '/data/local/tmp/obsnotes-navigation.xml'))
    if not allow_missing and not any(n.get('package') == 'ru.obsnotes' for n in root.iter('node')):
        raise AssertionError('ObsNotes is not visible; UI input refused')
    return root


def bounds(node):
    return tuple(map(int, re.findall(r'\d+', node.get('bounds', ''))))


def nodes(root, text=None, desc=None):
    return [n for n in root.iter('node') if (text is None or n.get('text') == text)
            and (desc is None or n.get('content-desc') == desc)]


def tap(node):
    assert_unlocked()
    x1, y1, x2, y2 = bounds(node)
    adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))


def scroll(down=True):
    root = tree()
    view = next(n for n in root.iter('node') if n.get('class') in ('android.widget.ScrollView', 'androidx.core.widget.NestedScrollView'))
    x1, y1, x2, y2 = bounds(view)
    middle, step = (y1 + y2) // 2, (y2 - y1) // 6
    start, end = (middle + step, middle - step) if down else (middle - step, middle + step)
    adb('shell', 'input', 'swipe', str((x1 + x2) // 2), str(start),
        str((x1 + x2) // 2), str(end), '800')


def find(text=None, desc=None, down=True):
    for _ in range(14):
        root = tree()
        found = nodes(root, text, desc)
        if found:
            return found[0]
        scroll(down)
    raise AssertionError('Control not found: ' + str(text or desc))


def query(value):
    field = find(desc='Поиск разделов', down=False)
    tap(field)
    adb('shell', 'input', 'keycombination', '113', '29')
    adb('shell', 'input', 'keyevent', '67')
    if value:
        adb('shell', 'input', 'text', value)
    adb('shell', 'input', 'keyevent', '4')  # IME only


def wait_for(predicate):
    for _ in range(12):
        if predicate():
            return
        time.sleep(.2)
    raise AssertionError('Expected state did not arrive')


def pending_editor():
    for node in ET.fromstring(preferences()):
        if node.get('name', '').startswith(('editor-', 'draft-')) and FIXTURE in (node.text or ''):
            return json.loads(node.text)
    raise AssertionError('No editor state for the isolated fixture')


def keyboard_shown():
    state = adb('shell', 'dumpsys', 'input_method').decode()
    return bool(re.search(r'\bmInputShown=true\b', state))


def daily_path(day):
    names = ['пн', 'вт', 'ср', 'чт', 'пт', 'сб', 'вс']
    months = ['', 'январь', 'февраль', 'март', 'апрель', 'май', 'июнь', 'июль',
              'август', 'сентябрь', 'октябрь', 'ноябрь', 'декабрь']
    return (f'Дневник/Хроника/{day.year}/{(day.month - 1)//3 + 1}/'
            f'{day.month:02}-{months[day.month]}/{day.isocalendar().year}-{day.isocalendar().week}-неделя/'
            f'{day.isoformat()}-{names[day.weekday()]}.md')


class DayNavigationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        adb('shell', 'input', 'keyevent', '224')  # Wake the display; a locked device still aborts.
        assert_unlocked()
        adb('shell', 'cmd', 'statusbar', 'collapse')
        # A previous fixture must never be silently overwritten or removed.
        exists = adb('shell', 'sh', '-c', shlex.quote('test -e ' + PHONE + ' && echo exists || true'))
        if b'exists' in exists:
            raise AssertionError('Test folder already exists; refusing to replace it')
        adb('shell', 'am', 'force-stop', 'ru.obsnotes')
        cls.original = preferences()
        backup = tempfile.NamedTemporaryFile(prefix='obsnotes-pre-navigation-', suffix='.xml', delete=False)
        backup.write(cls.original)
        backup.close()
        cls.addClassCleanup(cls.restore)
        settings = ET.fromstring(cls.original)
        for node in list(settings):
            if node.get('name') == 'vault' or (node.get('name', '').startswith(('draft-', 'editor-'))
                                               and FIXTURE in (node.text or '')):
                settings.remove(node)
        ET.SubElement(settings, 'string', name='vault').text = URI
        write_preferences(ET.tostring(settings, encoding='utf-8', xml_declaration=True))
        if APK:
            adb('install', '-r', APK)
        cls.today = dt.date.fromisoformat(adb('shell', 'date', '+%F').decode().strip())
        cls.relative = daily_path(cls.today)
        template = '## Заметки\n\nMoveMe\n\nTestMarker\n\n## Чеклист\n\n'
        template += ''.join(f'## Spacer{i:02}\n\n' for i in range(24))
        template += ('## Погода\n```dataviewjs\n'
                     'await dv.view("Скрипты/Dataview/crossPeople", {person: "WeatherAlias"});\n```\n'
                     'Погода:: test\nTemperature:: +10\nТемпература:: +10\n\n'
                     '## Короткая часть\n### Машина\n\n### Спорт и диета\n'
                     '```dataviewjs\nawait dv.view("Скрипты/Dataview/crossPeople", {person: "SportAlias"});\n```\n'
                     '- [ ] #task/diary/diet TestFact\n\n')
        cls.source = template
        with tempfile.TemporaryDirectory(prefix='obsnotes-navigation-fixture-') as temp:
            local = Path(temp) / FIXTURE
            note = local / cls.relative
            note.parent.mkdir(parents=True)
            note.write_text(template)
            path = local / 'Шаблоны/Шаблон дневниковой записи.md'
            path.parent.mkdir(parents=True)
            path.write_text(template)
            rules = local / 'Скрипты/Настройки/Сжатие дневника.md'
            rules.parent.mkdir(parents=True)
            rules.write_text('## Пустые маркеры\n- TestMarker\n')
            adb('push', str(local), '/sdcard/Documents/')
        adb('shell', 'am', 'start', '-n', 'ru.obsnotes/.MainActivity')
        wait_for(lambda: bool(nodes(tree(allow_missing=True), desc='Поиск разделов')))

    @classmethod
    def restore(cls):
        adb('shell', 'am', 'force-stop', 'ru.obsnotes')
        write_preferences(cls.original)
        if preferences() != cls.original:
            raise AssertionError('Original preferences failed byte-for-byte restoration')
        adb('shell', 'rm', '-rf', PHONE)

    def test_00_refresh_reopens_and_rereads_today_with_one_toolbar_button(self):
        yesterday = self.today - dt.timedelta(days=1)
        past = PHONE + '/' + daily_path(yesterday)
        today = PHONE + '/' + self.relative
        adb('shell', 'mkdir -p ' + shlex.quote(past.rsplit('/', 1)[0]))
        adb('shell', 'cat > ' + shlex.quote(past), data='## Заметки\n\nPreviousDay\n'.encode())
        refresh = 'Обновить сегодняшний день'
        root = tree()
        self.assertEqual(1, len(nodes(root, desc=refresh)))
        self.assertFalse(nodes(root, desc='Сегодня'))
        tap(find(desc='Предыдущий день'))
        wait_for(lambda: bool(nodes(tree(), text='PreviousDay')))
        try:
            changed = self.source.replace('MoveMe', 'RefreshedToday')
            adb('shell', 'cat > ' + shlex.quote(today), data=changed.encode())
            tap(find(desc=refresh))
            wait_for(lambda: bool(nodes(tree(), text='RefreshedToday')))
            self.assertFalse(nodes(tree(), text='PreviousDay'))
        finally:
            adb('shell', 'cat > ' + shlex.quote(today), data=self.source.encode())
            tap(find(desc=refresh))
            wait_for(lambda: bool(nodes(tree(), text='MoveMe')))

    def test_01_editor_forward_buttons_disabled_today_without_tomorrow(self):
        tap(find(desc='Новая заметка', down=False))
        wait_for(keyboard_shown)
        adb('shell', 'input', 'keyevent', '4')
        root = tree()
        for label in ('На день вперёд', 'На два дня вперёд'):
            arrow = nodes(root, desc=label)[0]
            self.assertEqual('false', arrow.get('enabled'))
            tap(arrow)
        root = tree()
        self.assertFalse(nodes(root, text='Заметка не найдена'))
        for label in ('На день назад', 'На два дня назад', 'Дата выбранного блока'):
            self.assertEqual('true', nodes(root, desc=label)[0].get('enabled'))
        tap(find(desc='Назад', down=False))
        wait_for(lambda: bool(nodes(tree(), desc='Поиск разделов')))

    def test_02_editor_returns_to_scrolled_section_on_save_and_back(self):
        heading = 'Развернуть раздел Spacer12'
        find(desc=heading)
        scroll()
        tap(find(desc=heading, down=False))
        before = tree()
        y = bounds(nodes(before, desc=heading)[0])[1]
        collapsed = not nodes(before, desc='Поиск разделов')

        def assert_position():
            wait_for(lambda: bool(nodes(tree(), desc=heading)))
            root = tree()
            self.assertLessEqual(abs(bounds(nodes(root, desc=heading)[0])[1] - y), 3)
            self.assertEqual(collapsed, not nodes(root, desc='Поиск разделов'))

        tap(nodes(before, desc='Новая заметка: Spacer12')[0])
        wait_for(keyboard_shown)
        adb('shell', 'input', 'text', 'MiddleEntry')
        tap(find(desc='Сохранить', down=False))
        assert_position()
        tap(find(text='MiddleEntry'))
        wait_for(keyboard_shown)
        tap(find(desc='Назад', down=False))
        assert_position()
        tap(find(text='MiddleEntry'))
        wait_for(keyboard_shown)
        adb('shell', 'input', 'text', 'Edited')
        adb('shell', 'input', 'keyevent', '4')
        wait_for(lambda: not keyboard_shown())
        adb('shell', 'input', 'keyevent', '4')
        assert_position()
        self.assertTrue(nodes(tree(), text='MiddleEntryEdited'))
        tap(find(desc=heading))
        # Saving removes the empty marker above Spacer12. Restore it for the later cleanup test.
        path = PHONE + '/' + self.relative
        self.assertNotIn('TestMarker', adb('exec-out', 'cat', path).decode())
        adb('shell', 'cat > ' + shlex.quote(path), data=self.source.encode())
        tap(find(desc='Обновить сегодняшний день'))
        wait_for(lambda: bool(nodes(tree(), text='MoveMe')))

    def test_0_date_and_search_follow_scroll_and_swipe_overwrites_the_query(self):
        controls = ('Предыдущий день', 'Следующий день', 'Поиск разделов')
        before = tree()
        title = bounds(nodes(before, text='ObsNotes')[0])
        visible = {label: bounds(nodes(before, desc=label)[0]) for label in controls}
        scroll()
        wait_for(lambda: not nodes(tree(), desc='Поиск разделов'))
        self.assertEqual(title, bounds(nodes(tree(), text='ObsNotes')[0]))
        scroll(down=False)
        wait_for(lambda: bool(nodes(tree(), desc='Поиск разделов')))
        after = tree()
        self.assertEqual(visible, {label: bounds(nodes(after, desc=label)[0]) for label in controls})

        query('temperature')
        header = next(n for n in tree().iter('node')
                      if n.get('text', '').startswith('Погода · '))
        x1, y1, x2, y2 = bounds(header)
        y = (y1 + y2) // 2
        adb('shell', 'input', 'swipe', str(x1 + 20), str(y), str(x2 - 20), str(y), '350')
        wait_for(lambda: nodes(tree(), desc='Поиск разделов')[0].get('text') == 'Погода')
        self.assertFalse(keyboard_shown())
        query('')

    def test_1_field_key_finds_containing_weather_section(self):
        query('temperature')
        root = tree()
        self.assertEqual(1, len(nodes(root, desc='Развернуть раздел Погода')))
        self.assertFalse(nodes(root, desc='Развернуть раздел Короткая часть'))
        query('')

    def test_2_checklist_navigates_to_nested_section_and_reveals_it(self):
        tap(find(desc='Развернуть раздел Чеклист', down=False))
        tap(find(text='Спорт и диета'))
        wait_for(lambda: bool(nodes(tree(), text='TestFact')))
        root = tree()
        target = nodes(root, desc='Развернуть раздел Спорт и диета')[0]
        viewport = next(n for n in root.iter('node') if n.get('class') in ('android.widget.ScrollView', 'androidx.core.widget.NestedScrollView'))
        self.assertGreaterEqual(bounds(target)[1], bounds(viewport)[1])
        self.assertLess(bounds(target)[3], bounds(viewport)[3])

    def test_3_task_toggle_keeps_viewport_and_uses_note_date(self):
        before = bounds(find(text='TestFact'))
        tap(find(text='TestFact'))
        path = PHONE + '/' + self.relative
        wait_for(lambda: ('✅ ' + self.today.isoformat()) in adb('exec-out', 'cat', path).decode())
        visible = nodes(tree(), text='TestFact')
        self.assertTrue(visible, 'Task was scrolled out of view')
        after = bounds(visible[0])
        self.assertLessEqual(abs(before[1] - after[1]), 3, 'Task update scrolled the screen')
        tap(find(text='TestFact'))
        wait_for(lambda: '✅' not in adb('exec-out', 'cat', path).decode())
        visible = nodes(tree(), text='TestFact')
        self.assertTrue(visible, 'Task was scrolled out of view')
        self.assertLessEqual(abs(before[1] - bounds(visible[0])[1]), 3)

    def test_4_external_task_update_keeps_viewport(self):
        before = bounds(find(text='TestFact'))
        path = PHONE + '/' + self.relative
        current = adb('exec-out', 'cat', path).decode()
        changed = current.replace('- [ ] #task/diary/diet TestFact',
                                  '- [x] #task/diary/diet TestFact ✅ ' + self.today.isoformat())
        self.assertNotEqual(current, changed)
        adb('shell', 'sh -c ' + shlex.quote('cat > ' + shlex.quote(path)), data=changed.encode())
        wait_for(lambda: bool(nodes(tree(), desc='Снять отметку: TestFact')))
        visible = nodes(tree(), text='TestFact')
        self.assertTrue(visible, 'External update scrolled the task out of view')
        self.assertLessEqual(abs(before[1] - bounds(visible[0])[1]), 3)

    def test_5_moving_a_note_reads_shared_rules_and_compacts_the_actual_file(self):
        tap(find(desc='Обновить сегодняшний день'))
        tap(find(text='MoveMe', down=False))
        wait_for(keyboard_shown)
        adb('shell', 'input', 'keyevent', '4')  # Hide the editor IME before routing controls.
        tap(find(text='Разделы'))
        field = next(n for n in tree().iter('node') if n.get('class') == 'android.widget.EditText')
        self.assertEqual('true', field.get('focused'))
        adb('shell', 'input', 'text', 'WeatherAlias')
        tap(find(text='Погода\nWeatherAlias'))
        tap(find(desc='Назад'))
        path = PHONE + '/' + self.relative
        wait_for(lambda: 'TestMarker' not in adb('exec-out', 'cat', path).decode())
        result = adb('exec-out', 'cat', path).decode()
        self.assertEqual(1, result.count('MoveMe'))
        self.assertGreater(result.index('MoveMe'), result.index('## Погода'))
        self.assertNotIn('\n\n\n', result)
        self.assertEqual('## Пустые маркеры\n- TestMarker\n',
                         adb('exec-out', 'cat', PHONE + '/Скрипты/Настройки/Сжатие дневника.md').decode())

    def assert_input_ready(self, expected):
        fields = [n for n in tree().iter('node') if n.get('class') == 'android.widget.EditText']
        self.assertEqual(1, len(fields))
        self.assertEqual('true', fields[0].get('focused'))
        if expected:
            self.assertEqual(expected, fields[0].get('text'))
        else:
            self.assertEqual('', pending_editor()['text'])
            self.assertIn(fields[0].get('text'), ('', fields[0].get('hint')))
        wait_for(keyboard_shown)

    def test_6_new_notes_entry_focuses_text_and_shows_keyboard_without_an_extra_tap(self):
        tap(find(desc='Обновить сегодняшний день'))
        tap(find(desc='Новая заметка', down=False))
        self.assert_input_ready('')
        self.assertEqual('## Заметки', pending_editor()['heading'])
        assert_unlocked()
        adb('shell', 'input', 'text', 'NewDefault')
        tap(find(desc='Назад'))
        path = PHONE + '/' + self.relative
        wait_for(lambda: 'NewDefault' in adb('exec-out', 'cat', path).decode())

    def test_7_add_buttons_preset_top_level_and_nested_sections_from_search(self):
        for search, title, heading, payload in [
            ('temperature', 'Погода', '## Погода', 'DirectWeather'),
            ('SportAlias', 'Спорт и диета', '### Спорт и диета', 'DirectNested'),
        ]:
            with self.subTest(heading=heading):
                tap(find(desc='Обновить сегодняшний день'))
                query(search)
                tap(find(desc='Новая заметка: ' + title))
                self.assert_input_ready('')
                form = pending_editor()
                self.assertEqual(heading, form['heading'])
                self.assertEqual(heading, form['routes'][0]['heading'])
                self.assertEqual(1, len(form['routes']))
                assert_unlocked()
                adb('shell', 'input', 'text', payload)
                tap(find(desc='Назад'))
                path = PHONE + '/' + self.relative
                wait_for(lambda: payload in adb('exec-out', 'cat', path).decode())
                result = adb('exec-out', 'cat', path).decode()
                self.assertEqual(1, result.count(payload))
                self.assertGreater(result.index(payload), result.index(heading))
                self.assertNotIn('#crossPeople/', result)

    def test_8_existing_block_focuses_at_its_end_and_typing_preserves_the_rest_of_the_file(self):
        path = PHONE + '/' + self.relative
        before = adb('exec-out', 'cat', path).decode()
        tap(find(text='DirectNested'))
        self.assert_input_ready('DirectNested')
        assert_unlocked()
        adb('shell', 'input', 'text', 'Suffix')
        tap(find(desc='Назад'))
        wait_for(lambda: 'DirectNestedSuffix' in adb('exec-out', 'cat', path).decode())
        self.assertEqual(before.replace('DirectNested', 'DirectNestedSuffix'),
                         adb('exec-out', 'cat', path).decode())


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--adb', default=str(Path.home() / 'Android/Sdk/platform-tools/adb'))
    parser.add_argument('--apk', help='Install this APK while the isolated vault is selected')
    args = parser.parse_args()
    ADB = [args.adb, '-s', args.serial]
    APK = args.apk
    unittest.main(argv=['device_day_navigation.py'], verbosity=2, failfast=True)
