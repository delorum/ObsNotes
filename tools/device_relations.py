#!/usr/bin/env python3
"""Opt-in relation navigation checks with an isolated vault and restored preferences."""
import argparse
import datetime as dt
import io
import shlex
import unittest
from PIL import Image

import device_day_navigation as d
import device_editor_exit as edit
import device_editor_parts as parts
from device_multiple_links import root as event_root


def daily_path(day):
    weekdays = ('пн', 'вт', 'ср', 'чт', 'пт', 'сб', 'вс')
    months = ('январь', 'февраль', 'март', 'апрель', 'май', 'июнь',
              'июль', 'август', 'сентябрь', 'октябрь', 'ноябрь', 'декабрь')
    week = day.isocalendar()
    return (f'Дневник/Хроника/{day.year}/{(day.month - 1) // 3 + 1}/'
            f'{day.month:02}-{months[day.month - 1]}/{week.year}-{week.week}-неделя/'
            f'{day}-{weekdays[day.weekday()]}.md')


def document(*blocks):
    return '## Заметки\n\n' + '\n\n'.join(blocks) + '\n'


def link(path, anchor, label):
    return f'[[{path.removesuffix(".md")}#^{anchor}|{label}]]\n'


class RelationsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        d.DayNavigationTest.setUpClass.__func__(cls)
        d.adb('shell', 'am', 'force-stop', 'ru.obsnotes')
        cls.paths = {offset: daily_path(cls.today + dt.timedelta(days=offset))
                     for offset in (-2, -1, 0, 1)}
        assert cls.relative == cls.paths[0]
        relation = link(cls.paths[-1], 'fixture-root', 'EventRoot')
        cls.documents = {
            -2: document(relation + event_root('PastChild', 'intermediate')),
            -1: document(event_root('EventRoot', 'fixture-root'), relation + 'LocalChild'),
            0: document(relation + link('', 'another', 'AnotherRoot') + 'TodayChild',
                        event_root('AnotherRoot', 'another')),
            1: document(relation + 'FutureChild',
                        link(cls.paths[-2], 'intermediate', 'PastChild') + 'NestedLeaf'),
        }
        for offset, text in cls.documents.items():
            path = cls.paths[offset]
            d.adb('shell', 'mkdir -p ' + shlex.quote(d.PHONE + '/' + path.rsplit('/', 1)[0]))
            edit.put(path, text)
        edit.put('Шаблоны/Шаблон дневниковой записи.md', document())
        d.adb('shell', 'am', 'start', '-n', 'ru.obsnotes/.MainActivity')
        d.wait_for(lambda: bool(d.nodes(d.tree(), text='TodayChild')))

    @classmethod
    def restore(cls):
        d.DayNavigationTest.restore.__func__(cls)

    def note(self, offset):
        return d.adb('exec-out', 'cat', d.PHONE + '/' + self.paths[offset]).decode()

    def editor(self, label, offset):
        d.wait_for(d.keyboard_shown)
        parts.hide_ime()
        self.assertEqual(label, edit.input_field().get('text'))
        self.assertEqual(self.paths[offset], d.pending_editor()['sourcePath'])

    def chain(self):
        d.tap(d.find(desc='Показать связи'))

    def rows(self):
        tree = d.tree()
        found = d.nodes(tree, desc='Список связей')
        if not found:
            return []
        return [n.get('text') for n in found[0].iter('node')
                if n.get('text') in {'EventRoot', 'LocalChild', 'PastChild',
                                     'TodayChild', 'AnotherRoot', 'FutureChild', 'NestedLeaf'}]

    def expect(self, *labels):
        d.wait_for(lambda: self.rows() == list(labels))

    def tap_block(self, label):
        d.tap(d.nodes(d.tree(), text=label)[0])

    def card_bounds(self, tree, label):
        card = next(n for n in tree.iter('node') if n.get('clickable') == 'true'
                    and n.get('class') == 'android.widget.LinearLayout' and d.nodes(n, text=label))
        return d.bounds(card)

    def expect_outline(self, label):
        tree = d.tree()
        self.assertFalse(any(n.get('text', '').startswith(('Выбранный блок', 'Корень · '))
                             for n in tree.iter('node')))
        left, top, right, bottom = self.card_bounds(tree, label)
        screenshot = Image.open(io.BytesIO(d.adb('exec-out', 'screencap', '-p'))).convert('RGB')
        line = screenshot.crop((left + 40, top, right - 40, min(top + 4, bottom)))
        white = sum(pixel == (255, 255, 255) for pixel in line.getdata())
        self.assertGreater(white, (right - left) // 2)

    def test_focus_expand_collapse_and_explicit_edit(self):
        self.tap_block('TodayChild')
        self.editor('TodayChild', 0)
        self.chain()
        self.expect('EventRoot', 'AnotherRoot', 'TodayChild')
        self.expect_outline('TodayChild')

        self.tap_block('AnotherRoot')
        self.expect('AnotherRoot', 'TodayChild')
        self.expect_outline('AnotherRoot')
        self.tap_block('TodayChild')
        self.expect('EventRoot', 'AnotherRoot', 'TodayChild')
        self.tap_block('EventRoot')
        self.expect('EventRoot', 'TodayChild', 'LocalChild', 'PastChild', 'FutureChild')
        d.tap(d.find(desc='Развернуть связи: PastChild'))
        d.wait_for(lambda: self.rows()[:5]
                   == ['EventRoot', 'TodayChild', 'LocalChild', 'PastChild', 'NestedLeaf'])
        tree = d.tree()
        horizontal_bounds = [self.card_bounds(tree, label)[::2]
                             for label in ('EventRoot', 'PastChild', 'NestedLeaf')]
        root, direct, nested = horizontal_bounds
        pencil = d.bounds(d.nodes(tree, desc='Редактировать блок: EventRoot')[0])
        self.assertEqual(root, direct)
        self.assertEqual(direct[1], nested[1])
        self.assertAlmostEqual((pencil[2] - pencil[0]) / 4, nested[0] - direct[0], delta=1)
        d.tap(d.find(desc='Свернуть связи: PastChild'))
        self.expect('EventRoot', 'TodayChild', 'LocalChild', 'PastChild', 'FutureChild')

        self.tap_block('PastChild')
        self.expect('EventRoot', 'PastChild', 'NestedLeaf')
        d.tap(d.find(desc='Редактировать блок: NestedLeaf'))
        self.editor('NestedLeaf', 1)
        edit.type_value('EditedLeaf')
        parts.hide_ime()
        d.tap(d.find(desc='Сохранить', down=False))
        d.wait_for(lambda: bool(d.nodes(d.tree(), text='EditedLeaf')))
        self.assertIn('EditedLeaf', self.note(1))
        self.assertEqual(self.documents[-1], self.note(-1))
        self.assertEqual(self.documents[-2], self.note(-2))
        self.assertEqual(self.documents[0], self.note(0))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--serial', required=True)
    parser.add_argument('--apk')
    args = parser.parse_args()
    d.ADB = ['/home/aborunov/Android/Sdk/platform-tools/adb', '-s', args.serial]
    d.APK = args.apk
    unittest.main(argv=['device_relations'], verbosity=2)
