#!/usr/bin/env python3
"""Refresh only the marked download block in the root README, without network access."""
import argparse
import json
from pathlib import Path
import re

from render import script_data, size_text
from update_release import ROOT, release_data, render

START = '<!-- lume:release:start -->'
END = '<!-- lume:release:end -->'


def validated(data):
    """Rebuild the approved URLs rather than interpolating arbitrary input into Markdown."""
    expected = release_data(data['version'], data['minAndroid'], data['size'], data['sha256'])
    if data != expected:
        raise ValueError('Unexpected stable download fields or URLs')
    return expected


def from_site(site):
    current = validated(script_data(site, 'release.js', 'LUME_RELEASE'))
    if (site / 'release.js').read_text(encoding='utf-8') != render(current):
        raise ValueError('Unexpected release.js format')
    # The first archive row may be a newer beta. Only the chosen stable can be advertised.
    archive = script_data(site, 'versions.js', 'LUME_VERSIONS')
    rows = [r for r in archive if r['version'] == current['version']]
    if (len(rows) != 1 or rows[0]['beta'] is not False or rows[0]['dev'] is not False
            or rows[0]['tag'] != 'v' + current['version'] or rows[0]['url'] != current['release']
            or any(rows[0][key] != current[key] for key in ('apk', 'source', 'checksum', 'size', 'sha256'))):
        raise ValueError('Stable release and version archive disagree')
    return current


def block(data):
    stable = validated(data)
    return '\n'.join([
        START,
        '> [!TIP]',
        f'> **[Scarica Lume TV {stable["version"]} per Android]({stable["apk"]})**',
        '>',
        f'> Versione stabile · Android {stable["minAndroid"]} o successivo · APK da {size_text(stable["size"])}',
        '>',
        f'> [Note di rilascio]({stable["release"]}) · [Checksum SHA-256]({stable["checksum"]})'
        f' · [Sorgenti ZIP]({stable["source"]})',
        END,
    ])


def replace_block(original, data):
    text = original.decode('utf-8')
    start = re.search(r'^' + re.escape(START) + r'(\r?\n)', text, re.MULTILINE)
    end = re.search(r'^' + re.escape(END) + r'(?=\r?$)', text, re.MULTILINE)
    if (not start or not end or start.end() > end.start()
            or text.count(START) != 1 or text.count(END) != 1):
        raise ValueError('Expected exactly one ordered pair of standalone README release markers')
    replacement = block(data).replace('\n', start[1])
    return (text[:start.start()] + replacement + text[end.end():]).encode('utf-8')


def sync(path, data, check=False):
    if path.is_symlink() or not path.is_file():
        raise ValueError('README.md must be a regular file')
    before = path.read_bytes()
    after = replace_block(before, data)
    if after == before:
        return False
    if check:
        raise ValueError('The README download block is out of date')
    path.write_bytes(after)
    return True


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    source = cli.add_mutually_exclusive_group()
    source.add_argument('--site', type=Path, default=ROOT / 'website', help='Validated site directory')
    source.add_argument('--release-json', help='Validated stable release from the website build job')
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument('--print', dest='preview', action='store_true', help='Print the block without editing')
    mode.add_argument('--check', action='store_true', help='Check without editing')
    mode.add_argument('--metadata', action='store_true', help='Export validated stable metadata for CI')
    args = cli.parse_args()
    try:
        data = (from_site(args.site) if args.release_json is None
                else validated(json.loads(args.release_json)))
        if args.metadata:
            print(json.dumps(data, separators=(',', ':')))
        elif args.preview:
            print(block(data))
        else:
            changed = sync(ROOT / 'README.md', data, args.check)
            print('README.md aggiornato.' if changed else 'README.md già aggiornato.')
    except (OSError, ValueError, TypeError, KeyError, IndexError) as error:
        cli.exit(1, f'README synchronization stopped: {error}\n')


if __name__ == '__main__':
    main()
