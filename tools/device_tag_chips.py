#!/usr/bin/env python3
"""Check independently editable tag chips on an isolated SAF fixture."""
import argparse
import unittest

import device_day_navigation as d
import device_editor_exit as edit
import device_editor_parts as parts
import device_section_usage as picker


def section(title, ids):
    return (f'## {title}\n\n```dataviewjs\n'
            f'await dv.view("Скрипты/Dataview/crossPeople", {{person: "{ids}"}});\n```\n\n')


TEMPLATE = ('## Заметки\n\n' + section('Погода', 'WeatherAlias') + section('Дом', 'HomeAlias')
            + section('Прочее', 'ExtraAlias') + section('Аня', 'Аня') + section('Лена', 'Лена'))
SOURCE = TEMPLATE.replace('## Заметки\n\n',
                          '## Заметки\n\nLegacy #crossOneLine/WeatherAliasHomeAlias\n\n'
                          'Routes #crossPeople/WeatherAliasHomeAlias\n\n'
                          'Fresh\n\nАня и Лена\n\n')


class TagChipsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        d.DayNavigationTest.setUpClass.__func__(cls)
        d.adb('shell', 'am', 'force-stop', 'ru.obsnotes')
        edit.put(cls.relative, SOURCE)
        edit.put('Шаблоны/Шаблон дневниковой записи.md', TEMPLATE)
        d.adb('shell', 'am', 'start', '-n', 'ru.obsnotes/.MainActivity')
        d.wait_for(lambda: bool(d.nodes(d.tree(), text='Legacy')))

    @classmethod
    def restore(cls):
        d.DayNavigationTest.restore.__func__(cls)

    def note(self):
        return d.adb('exec-out', 'cat', d.PHONE + '/' + self.relative).decode()

    def open(self, label):
        d.tap(d.find(text=label, down=False))
        d.wait_for(d.keyboard_shown)
        parts.hide_ime()

    def save(self):
        d.tap(d.find(desc='Сохранить', down=False))
        d.wait_for(lambda: bool(d.nodes(d.tree(), desc='Поиск разделов')))

    def has_chips(self, *labels):
        tree = d.tree()
        for label in labels:
            self.assertTrue(d.nodes(tree, desc='Удалить метку ' + label), label)

    def test_independent_route_line_and_people_chips(self):
        self.open('Legacy')
        self.has_chips('WeatherAlias', 'HomeAlias')
        d.tap(d.find(desc='Удалить метку HomeAlias'))
        self.has_chips('WeatherAlias')
        self.assertFalse(d.nodes(d.tree(), desc='Удалить метку HomeAlias'))
        self.save()
        self.assertIn('Legacy #crossOneLine/WeatherAlias\n', self.note())

        self.open('Routes')
        d.tap(d.find(desc='Удалить раздел: Дом'))
        self.assertTrue(d.nodes(d.tree(), desc='Удалить раздел: Погода'))
        self.save()
        self.assertIn('Routes #crossPeople/WeatherAlias\n', self.note())

        self.open('Fresh')
        d.tap(d.find(text='На строку'))
        for label in ('WeatherAlias', 'HomeAlias'):
            picker.picker_query(label)
            option = next(name for name in picker.labels() if name.startswith(label + ' · '))
            d.tap(d.find(desc='Выбрать: ' + option))
        d.tap(d.find(desc='Применить выбранное', down=False))
        d.wait_for(d.keyboard_shown)
        parts.hide_ime()
        self.has_chips('WeatherAlias', 'HomeAlias')
        d.tap(d.find(desc='WeatherAlias, строка 1'))
        picker.picker_query('ExtraAlias')
        d.tap(d.find(text='ExtraAlias · Прочее'))
        d.wait_for(d.keyboard_shown)
        parts.hide_ime()
        self.has_chips('ExtraAlias', 'HomeAlias')
        self.assertFalse(d.nodes(d.tree(), desc='Удалить метку WeatherAlias'))
        self.save()
        self.assertIn('Fresh #crossOneLine/ExtraAlias #crossOneLine/HomeAlias\n', self.note())

        self.open('Аня и Лена')
        d.tap(d.find(desc='Тег человека для блока или строки'))
        d.tap(d.find(text='Человек · текущая строка'))
        for name in ('Аня', 'Лена'):
            d.tap(d.find(desc='Выбрать: ' + name + ' · ' + name))
        d.tap(d.find(desc='Применить выбранное', down=False))
        d.wait_for(d.keyboard_shown)
        parts.hide_ime()
        self.has_chips('Аня', 'Лена')
        d.tap(d.find(desc='Удалить метку Лена'))
        self.has_chips('Аня')
        self.save()
        self.assertIn('#personOneLine/Аня и Лена\n', self.note())


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--serial', required=True)
    parser.add_argument('--apk')
    args = parser.parse_args()
    d.ADB = ['/home/aborunov/Android/Sdk/platform-tools/adb', '-s', args.serial]
    d.APK = args.apk
    unittest.main(argv=['device_tag_chips'], verbosity=2)
