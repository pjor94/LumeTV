import unittest

from package_source import new_source


class PackageSourceTest(unittest.TestCase):
    def test_local_preparation_includes_the_rakuten_player_fixture(self):
        self.assertTrue(new_source('test-fixtures/rakuten-player.html'))

    def test_fixture_exception_does_not_include_other_html_files(self):
        for name in ('test-fixtures/other.html', 'test-fixtures/rakuten-player-copy.html',
                     'test-fixtures/private/rakuten-player.html', 'app/rakuten-player.html',
                     'analysis/rakuten-player.html', 'rakuten-player.html'):
            with self.subTest(name=name):
                self.assertFalse(new_source(name))
