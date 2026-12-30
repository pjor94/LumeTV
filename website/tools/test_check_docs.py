"""Offline tests for local links and packaged notices in the documentation."""
from pathlib import Path
import tempfile
import unittest

import check_docs


class DocumentationTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        for path in check_docs.DOCUMENTS:
            self.write(path, 'Avvisi\n')
        self.write('docs/Guida.md', '# Guida\n\n## Novità dell’app\n\n## Guida\n<a id="legacy"></a>\n')

    def write(self, name, text):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')

    def test_headings_explicit_anchor_markdown_images_and_picture(self):
        self.write('docs/test logo.png', 'image')
        self.write('README.md', '''# Lume TV
[Guida](docs/Guida.md#novit%C3%A0-dellapp)
[Altra voce](docs/Guida.md#guida-1)
<a href='docs/Guida.md#legacy'>Archivio</a>
[Inizio](#lume-tv)
![Logo](<docs/test logo.png> "Esempio")
<picture><source srcset="docs/test%20logo.png 1x, docs/test%20logo.png 2x">
<img src="docs/test%20logo.png"></picture>
[licenza]: /THIRD_PARTY_NOTICES.md
''')
        self.write('website/tools/README.md', '[App](../../README.md#lume-tv)')
        self.assertEqual(check_docs.check(self.root), (len(check_docs.DOCUMENTS) + 1, 10))

    def test_reports_all_broken_paths_and_fragments_with_source_line_numbers(self):
        self.write('README.md', '''# Lume
[Guida](docs/Guida.md#scomparsa)
<img src="no.png">
![Logo](logo.png)
<source srcset="risorsa.png 2x">
[Pagina](docs/altro.md)
''')
        with self.assertRaises(ValueError) as caught:
            check_docs.check(self.root)
        for line, detail in enumerate(['#scomparsa', 'no.png', 'logo.png', 'risorsa.png', 'altro.md'], 2):
            self.assertIn(f'README.md:{line} ', str(caught.exception))
            self.assertIn(detail, str(caught.exception))

    def test_ignores_examples_external_urls_and_unrelated_paths(self):
        self.write('README.md', '''[Sito](https://example.org)
<img src="//example.org/a.png">
`[esempio](manca.md)`
<!-- <a href="missing.md"> -->
~~~markdown
![esempio](missing.png)
~~~
```html
<img src="missing.png">
```
''')
        for name in ['.git/notes.md', 'analysis/draft.md', 'app/build/README.md']:
            self.write(name, '[Esempio](missing.md)')
        self.assertEqual(check_docs.check(self.root)[1], 0)

    def test_packaged_notices_checked_separately_and_byte_for_byte(self):
        for name in (check_docs.NOTICES, check_docs.COPY):
            self.write(name, '[Dati](docs/Guida.md)\n')
        with self.assertRaisesRegex(ValueError, 'app/src/main/assets/THIRD_PARTY_NOTICES.md:1'):
            check_docs.check(self.root)
        self.write(check_docs.COPY, 'Avvisi diversi\n')
        with self.assertRaisesRegex(ValueError, 'copia diversa'):
            check_docs.check(self.root)

    def test_paths_must_stay_inside_project(self):
        self.write('docs/Guida.md', '[Fuori](../../)\n[Git](../.git/HEAD)')
        self.write('.git/HEAD', 'example')
        with self.assertRaises(ValueError) as caught:
            check_docs.check(self.root)
        self.assertIn('docs/Guida.md:1', str(caught.exception))
        self.assertIn('docs/Guida.md:2', str(caught.exception))


if __name__ == '__main__':
    unittest.main()
