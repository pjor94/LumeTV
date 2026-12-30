"""Offline tests for the one generated block in README.md, in temporary directories only."""
from contextlib import redirect_stdout, redirect_stderr
from io import StringIO
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import build_releases
import check_site
import render
import sync_readme as readme
from test_build_releases import publication
import update_release


class ReadmeTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.file = self.root / 'README.md'
        self.base = f'Logo\n\n{readme.START}\nVecchia versione\n{readme.END}\n\nManuali\n'.encode()
        self.file.write_bytes(self.base)
        self.stable = update_release.release_data('1.2.3', '6.0', 4428388, 'a' * 64)

    def test_cta_links_and_italian_size(self):
        text = readme.block(self.stable)
        self.assertIn('> [!TIP]\n> **[Scarica Lume TV 1.2.3 per Android]', text)
        self.assertIn('Versione stabile · Android 6.0 o successivo · APK da 4,43 MB', text)
        for key in ('apk', 'release', 'checksum', 'source'):
            self.assertEqual(text.count('(' + self.stable[key] + ')'), 1)

    def test_newer_beta_cannot_replace_stable(self):
        stable, manifest = publication('1.2.3', 1)
        beta, _ = publication('1.3.0-beta.1', 2)
        data = build_releases.indexes([[beta, stable]], 'v1.2.3', manifest)
        for name, value in data.items():
            (self.root / name).write_text(value, encoding='utf-8')
        text = readme.block(readme.from_site(self.root))
        self.assertIn('Lume TV 1.2.3', text)
        self.assertNotIn('beta', text)
        self.assertIn('Android 7.0', text)

    def test_release_cycle_keeps_the_readme_site_and_history_in_sync(self):
        # Use the actual editorial text and markers, but never write to the checkout.
        original = (readme.ROOT / 'README.md').read_bytes()
        self.file.write_bytes(original)
        first, manifest = publication('8.0.0', 1)
        beta, _ = publication('8.1.0-beta.1', 2)
        stable, replacement = publication('8.1.0', 3)
        events = [
            ([first], first, manifest, True),
            ([beta, first], first, manifest, False),
            ([stable, beta, first], stable, replacement, True),
        ]
        for i, (history, current, data, changed) in enumerate(events):
            folder = self.root / str(i)
            build_releases.stage(folder, build_releases.indexes([history], current['tag_name'], data))
            render.render(folder, render.DEFAULT_BASE)
            with redirect_stdout(StringIO()):
                check_site.check(folder)
            release = readme.from_site(folder)
            self.assertEqual(readme.sync(self.file, release), changed)
            self.assertEqual(self.file.read_bytes(), readme.replace_block(original, release))
            self.assertIn(current['assets'][0]['browser_download_url'], self.file.read_text(encoding='utf-8'))
            archive = (folder / 'versioni.html').read_text(encoding='utf-8')
            for entry in history:
                self.assertEqual(f'id="{entry["tag_name"]}"' in archive, entry != current)

    def test_mismatched_staging_is_rejected(self):
        stable, manifest = publication('1.2.3', 1)
        data = build_releases.indexes([[stable]], 'v1.2.3', manifest)
        (self.root / 'release.js').write_text(data['release.js'], encoding='utf-8')
        for old, new in [('"beta": false', '"beta": true'), ('v1.2.3', 'v2.0.0'),
                         ('"size": 42', '"size": 500'), ('github.com', 'example.org')]:
            with self.subTest(old):
                (self.root / 'versions.js').write_text(data['versions.js'].replace(old, new), encoding='utf-8')
                with self.assertRaises(ValueError):
                    readme.from_site(self.root)

    def test_preserves_every_byte_outside_markers(self):
        before = '\ufeffLumé  \r\n\n'.encode()
        for ending in (b'', b'\n', '\r\nAltre istruzioni è…\n'.encode()):
            for newline in (b'\n', b'\r\n'):
                with self.subTest(ending=ending, newline=newline):
                    source = before + readme.START.encode() + newline + readme.END.encode() + ending
                    result = readme.replace_block(source, self.stable)
                    block = readme.block(self.stable).encode().replace(b'\n', newline)
                    self.assertEqual(result, before + block + ending)
                    self.assertEqual(readme.replace_block(result, self.stable), result)

    def test_check_read_only_and_idempotent_update(self):
        with self.assertRaisesRegex(ValueError, 'out of date'):
            readme.sync(self.file, self.stable, check=True)
        self.assertEqual(self.file.read_bytes(), self.base)
        self.assertTrue(readme.sync(self.file, self.stable))
        with patch.object(Path, 'write_bytes', side_effect=AssertionError('unexpected write')):
            self.assertFalse(readme.sync(self.file, self.stable, check=True))
            self.assertFalse(readme.sync(self.file, self.stable))

    def test_stops_on_missing_ambiguous_or_inline_markers(self):
        a, b = readme.START, readme.END
        for doc in ('', a, b, f'{a}\n{a}\n{b}', f'{a}\n{b}\n{b}', f'{b}\n{a}\n',
                    f'Testo {a}\n{b}', f'{a}\n{b} altro', f'{a} {b}'):
            with self.subTest(doc):
                self.file.write_bytes(doc.encode())
                with self.assertRaisesRegex(ValueError, 'markers'):
                    readme.sync(self.file, self.stable)
                self.assertEqual(self.file.read_bytes(), doc.encode())

    def test_refuses_symlink(self):
        link = self.root / 'linked.md'
        link.symlink_to(self.file)
        with self.assertRaisesRegex(ValueError, 'regular'):
            readme.sync(link, self.stable)
        self.assertEqual(self.file.read_bytes(), self.base)

    def test_invalid_or_injected_metadata_cannot_change_readme(self):
        for key, value in [('version', '2.0.0-beta.1'), ('version', '2.0.0\nINJECT=true'),
                           ('minAndroid', '9](https://example.org)'), ('size', False), ('size', -1),
                           ('sha256', 'not-a-digest'), ('apk', 'javascript:alert(1)'),
                           ('source', 'https://example.org/'), ('release', 'https://github.com/other'),
                           ('checksum', 'line\n> malicious'), ('extra', 'arbitrary')]:
            with self.subTest(key), self.assertRaises(ValueError):
                readme.sync(self.file, {**self.stable, key: value})
        self.assertEqual(self.file.read_bytes(), self.base)

    def test_ci_metadata_round_trip_and_missing_input(self):
        stable, manifest = publication('1.2.3', 1)
        data = build_releases.indexes([[stable]], 'v1.2.3', manifest)
        for name, value in data.items():
            (self.root / name).write_text(value, encoding='utf-8')
        capture = StringIO()
        with patch.object(readme, 'ROOT', self.root), redirect_stdout(capture):
            with patch('sys.argv', ['sync_readme', '--site', str(self.root), '--metadata']):
                readme.main()
            payload = capture.getvalue().strip()
            self.assertEqual(len(payload.splitlines()), 1)
            self.assertEqual(json.loads(payload)['version'], '1.2.3')
            self.assertEqual(self.file.read_bytes(), self.base)
            with patch('sys.argv', ['sync_readme', '--release-json', '']), redirect_stderr(StringIO()):
                with self.assertRaises(SystemExit):
                    readme.main()
            self.assertEqual(self.file.read_bytes(), self.base)
            with patch('sys.argv', ['sync_readme', '--release-json', payload]):
                readme.main()
            with patch('sys.argv', ['sync_readme', '--site', str(self.root), '--check']):
                readme.main()
            self.assertIn('Lume TV 1.2.3', self.file.read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
