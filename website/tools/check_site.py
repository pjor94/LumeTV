#!/usr/bin/env python3
"""Check the staged, script-free HTML before allowing the Pages artifact to be uploaded."""
import json
import re
import sys
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urlsplit
from xml.etree import ElementTree as ET

from render import FEATURE, PAGES, script_data


def require(condition, message):
    if not condition:
        raise ValueError(message)


class Document(HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.path = path
        self.ids = set()
        self.references = []
        self.tags = []
        self.meta = {}
        self.canonical = ''
        self.title = ''
        self.capture = ''
        self.graph = []
        self.feed(path.read_text(encoding='utf-8'))
        self.close()

    def handle_starttag(self, name, attrs):
        self.tags.append(name)
        data = dict(attrs)
        if 'id' in data:
            require(data['id'] not in self.ids, f"{self.path}: duplicate {data['id']}")
            self.ids.add(data['id'])
        if name == 'title':
            self.capture = 'title'
        elif name == 'meta':
            self.meta[data.get('name') or data.get('property')] = data.get('content')
        elif name == 'link' and data.get('rel') == 'canonical':
            self.canonical = data['href']
        elif name == 'img':
            require('alt' in data, f'{self.path}: missing image alt')
        elif name == 'script' and data.get('type') == 'application/ld+json':
            self.capture = 'json'
        for key in ('href','src','data-image'):
            if key in data:
                self.references.append(data[key])

    def handle_endtag(self, name):
        if name in ('title','script'):
            self.capture = ''

    def handle_data(self, text):
        if self.capture == 'title':
            self.title += text
        elif self.capture == 'json':
            self.graph = json.loads(text)['@graph']


def check(site):
    pages = {f.name:Document(f) for f in site.glob('*.html')}
    base = pages['index.html'].canonical
    require(base.startswith('https://') and base.endswith('/'), 'Invalid home canonical')
    urls = {node.text for node in ET.parse(site/'sitemap.xml').findall('.//{*}loc')}
    summary = (site/'llms.txt').read_text(encoding='utf-8')
    require(f'Sitemap: {base}sitemap.xml' in (site/'robots.txt').read_text(encoding='utf-8'), 'Missing sitemap directive')
    expected_names = {slug + '.html' for slug in (*PAGES, *FEATURE)}
    require(pages.keys() == expected_names and len(urls) == len(pages), 'Missing or unexpected pages')
    search = script_data(site, 'guide-search.js', 'LUME_CHAPTERS')
    for link, topic, title, words in search:
        target = urlsplit(link)
        require(topic and title and words and target.path in pages and target.fragment in pages[target.path].ids,
                f'Broken guide result: {link}')
    for slug in FEATURE:
        name = slug + '.html'
        require(name in pages['index.html'].references, f'Missing homepage link: {name}')
        for key in pages[name].ids:
            if key.startswith('faq-'):
                require(any(row[0] == name + '#' + key for row in search), f'Unindexed FAQ: {name}#{key}')
    for name, doc in pages.items():
        expected = base if name == 'index.html' else base + name
        require(doc.canonical == doc.meta['og:url'] == expected and expected in urls and expected in summary, name)
        require(doc.title and doc.meta['description'] and doc.tags.count('h1') == 1, name)
        require(any(node.get('url') == expected and node.get('name') == doc.title for node in doc.graph), name)
        require(doc.meta['og:image'].startswith(base) and (site/doc.meta['og:image'][len(base):]).is_file(), name)
        for link in doc.references:
            target = urlsplit(link)
            if target.scheme == 'https' and target.hostname:
                continue
            path = target.path or name
            require(not target.scheme and not target.netloc and '..' not in path and
                    not path.startswith('/') and (site/path).is_file(), f'{name}: bad path {link}')
            if target.fragment:
                require(target.fragment in pages[path].ids, f'{name}: bad anchor {link}')
    for values in ([d.title for d in pages.values()], [d.meta['description'] for d in pages.values()]):
        require(len(set(values)) == len(pages), 'Duplicate page metadata')
    release = script_data(site, 'release.js', 'LUME_RELEASE')
    versions = script_data(site, 'versions.js', 'LUME_VERSIONS')
    archive = pages['versioni.html']
    home = pages['index.html']
    require({'shareLume', 'shareStatus', 'shareAddress'} <= home.ids, 'Missing sharing controls')
    require(home.references.count(release['apk']) >= 3 and release['apk'] in archive.references, 'Stable links')
    app = next(n for n in home.graph if n['@type'] == 'SoftwareApplication')
    require(app['downloadUrl'] == release['apk'] and app['softwareVersion'] == release['version'], 'App metadata')
    require(app.get('inLanguage') == 'it', 'App language')
    for item in versions:
        require((item['tag'] in archive.ids) == (item['version'] != release['version']), 'Archive membership')
        if item.get('apk'):
            require(archive.references.count(item['apk']) == 1, item['tag'])
    for filename in re.findall(r"'([a-z0-9-]+\.(?:png|webp))'", (site/'gallery.js').read_text(encoding='utf-8')):
        require((site/'assets'/filename).is_file(), filename)
    print(f'{len(pages)} static pages, {len(versions)-1} past releases, metadata and local links OK')


if __name__ == '__main__':
    check(Path(sys.argv[1]))
