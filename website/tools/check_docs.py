#!/usr/bin/env python3
"""Verify local Markdown and HTML links in the project documentation, entirely offline."""
from html import unescape
from html.parser import HTMLParser
from pathlib import Path
import re
import sys
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[2]
NOTICES = Path('THIRD_PARTY_NOTICES.md')
COPY = Path('app/src/main/assets') / NOTICES
DOCUMENTS = (
    Path('README.md'), Path('CHANGELOG.md'), Path('CONTRIBUTING.md'), NOTICES, COPY,
    Path('website/tools/README.md'), Path('third_party/README.md'),
    Path('test-fixtures/updates/README.md'),
)

# Inline links, images and reference definitions. Angle brackets allow spaces in paths.
LINK = re.compile(r'(?:\]\(\s*|^ {0,3}\[[^\]\n]+\]:\s*)(?:<([^>]+)>|((?:[^()\s]|\([^()\n]*\))+))', re.M)
HEADING = re.compile(r'^ {0,3}#{1,6}[ \t]+(.+?)[ \t]*#*[ \t]*$', re.M)
FENCE = re.compile(r'^ {0,3}(`{3,}|~{3,})(.*)$')


def prose(text):
    """Keep source line numbers while removing code samples and HTML comments."""
    fence = ''
    lines = []
    for line in text.splitlines():
        match = FENCE.match(line)
        if match and not fence:
            fence = match[1]
        elif match and match[1].startswith(fence) and not match[2].strip():
            fence = ''
        elif not fence:
            lines.append(line)
            continue
        lines.append('')
    return re.sub(r'<!--.*?-->', lambda m: '\n' * m[0].count('\n'), '\n'.join(lines), flags=re.S)


class Document(HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.anchors = set()
        self.links = []
        text = prose(path.read_text(encoding='utf-8'))
        for heading in HEADING.finditer(text):
            title = re.sub(r'<[^>]+>', '', heading[1])
            title = re.sub(r'\[([^]]+)\]\([^)]+\)', r'\1', title)
            slug = re.sub(r'[^\w -]', '', unescape(title).lower()).replace(' ', '-')
            name, number = slug, 0
            while name in self.anchors:
                number += 1
                name = f'{slug}-{number}'
            self.anchors.add(name)
        text = re.sub(r'(`+)(.+?)\1', '', text)
        for link in LINK.finditer(text):
            self.links.append((text.count('\n', 0, link.start()) + 1, unescape(link[1] or link[2])))
        self.feed(text)
        self.close()

    def handle_starttag(self, tag, attrs):
        line = self.getpos()[0]
        for attr, value in attrs:
            if not value:
                continue
            if attr == 'id' or (tag == 'a' and attr == 'name'):
                self.anchors.add(value)
            elif attr in ('src', 'href'):
                self.links.append((line, value))
            elif attr == 'srcset' and not value.startswith('data:'):
                self.links.extend((line, src.split()[0]) for src in value.split(',') if src.strip())


def check(root=ROOT):
    root = root.resolve()
    errors = []
    docs = {}
    count = 0
    names = [*DOCUMENTS, *(p.relative_to(root) for p in sorted((root / 'docs').glob('*.md')))]
    for name in names:
        path = root / name
        if not path.is_file() or not path.resolve().is_relative_to(root):
            errors.append(f'{name} — documento mancante o esterno al progetto')
            continue
        docs[path] = Document(path)
    if root / NOTICES in docs and root / COPY in docs:
        if (root / NOTICES).read_bytes() != (root / COPY).read_bytes():
            errors.append(f'{COPY} — copia diversa da {NOTICES}')
    for source, doc in docs.items():
        for line, url in doc.links:
            link = urlsplit(url)
            if link.netloc or link.scheme:
                continue
            count += 1
            location = f'{source.relative_to(root)}:{line} — {url}'
            path = unquote(link.path)
            base = root if path.startswith('/') else source.parent
            target = (base / path.lstrip('/')).resolve() if path else source
            if not target.is_relative_to(root) or '.git' in target.relative_to(root).parts or not target.exists():
                errors.append(location + ' — destinazione locale mancante o non valida')
            elif target.suffix.lower() == '.md' and link.fragment:
                if target not in docs or unquote(link.fragment) not in docs[target].anchors:
                    errors.append(location + ' — sezione Markdown non trovata')
    if errors:
        raise ValueError('\n'.join(errors))
    return len(docs), count


if __name__ == '__main__':
    try:
        documents, links = check()
    except (OSError, ValueError) as error:
        sys.exit(str(error))
    print(f'{documents} documenti, {links} riferimenti locali e copia degli avvisi verificati.')
