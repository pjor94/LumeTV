#!/usr/bin/env python3
"""Stage public website files and optionally refresh both release indexes via read-only requests."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time

import update_release
import update_versions

SITE = Path(__file__).resolve().parents[1]
API = 'repos/pjor94/LumeTV/releases'


def github(path, *options):
    return subprocess.check_output(
        ['gh', 'api', '--hostname', 'github.com', '--method', 'GET', API + path, *options],
        timeout=60,
    )


def indexes(pages, latest_tag, manifest):
    """Validate a single snapshot. Never mix a new download with an old release history."""
    version, android, size, digest = update_release.published_apk(json.loads(manifest))
    if latest_tag != 'v' + version:
        raise ValueError('Latest GitHub release and update.json disagree')
    release = update_release.release_data(version, android, size, digest)
    archive_js = update_versions.render(pages, release)
    return {'release.js': update_release.render(release), 'versions.js': archive_js}


def github_indexes(expected_tag, published_since=''):
    pages = json.loads(github('?per_page=100', '--paginate', '--slurp'))
    rows = {r['tag_name']: r for page in pages for r in page if r['published_at'] and not r['draft']}
    # A tag push exposes the version in workflow_run.head_branch. A manually started
    # Release workflow can instead refer to main, so require a publication during it.
    expected = rows.get(expected_tag) if expected_tag else max(rows.values(), key=lambda r: r['published_at'])
    if not expected or (published_since and expected['published_at'] < published_since):
        raise ValueError('New publication is not yet available in the GitHub release list')
    latest_tag = json.loads(github('/latest'))['tag_name']
    latest = rows[latest_tag]
    if latest['prerelease']:
        raise ValueError('A prerelease cannot be the primary download')
    # A manual publication supplies the expected tag, while a Release run can
    # supply only the start time. An on-demand rebuild trusts the chosen latest.
    if ((expected_tag or published_since) and not expected['prerelease']
            and expected['published_at'] > latest['published_at']):
        raise ValueError('GitHub has not marked the new stable release as latest yet')
    # The release workflow attaches the manifest before publishing. Use its asset ID on
    # the fixed GitHub API endpoint, never a URL from a release body or event payload.
    asset = next((a for a in latest['assets'] if a['name'] == 'update.json' and a['state'] == 'uploaded'), None)
    if not asset or not 0 < asset['size'] <= 65536 or type(asset['id']) is not int:
        raise ValueError('Missing or invalid update.json asset')
    manifest = github(f"/assets/{asset['id']}", '--header', 'Accept: application/octet-stream')
    checksum = 'sha256:' + hashlib.sha256(manifest).hexdigest()
    if len(manifest) != asset['size'] or asset.get('digest') not in (None, checksum):
        raise ValueError('Manifest differs from the GitHub asset metadata')
    return indexes(pages, latest_tag, manifest)


def fetch(expected_tag, published_since=''):
    # Publication, asset availability and the releases/latest endpoint can lag one another.
    for delay in (0, 5, 15, 30):
        if delay:
            time.sleep(delay)
        try:
            return github_indexes(expected_tag, published_since)
        except (ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
            if delay == 30:
                raise
            print(f'Retrying release metadata: {error}', file=sys.stderr)


def stage(output, generated):
    output = output.resolve()
    if output == SITE or SITE in output.parents:
        raise ValueError('Choose an output outside website/')
    output.mkdir(parents=True, exist_ok=True)
    if any(output.iterdir()):
        raise ValueError('Choose a new or empty output directory')
    for item in SITE.iterdir():
        if item.is_file() and item.suffix in {'.js', '.css'} and not item.name.startswith('.'):
            if item.name not in generated:
                shutil.copyfile(item, output / item.name)
    shutil.copytree(SITE / 'assets', output / 'assets', ignore=shutil.ignore_patterns('.*'))
    for filename, content in generated.items():
        (output / filename).write_text(content, encoding='utf-8')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True, help='New or empty staging directory')
    parser.add_argument('--github', action='store_true', help='Fetch public release metadata using GitHub CLI')
    parser.add_argument('--expect-tag', default='', help='Require this publication to appear in the GitHub list')
    parser.add_argument('--published-since', default='', help='Require a publication since this GitHub UTC timestamp')
    args = parser.parse_args()
    if (args.expect_tag or args.published_since) and not args.github:
        parser.error('Publication checks require --github')
    try:
        stage(args.output, fetch(args.expect_tag, args.published_since) if args.github else {})
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
        parser.exit(1, f'Site build stopped: {error}\n')


if __name__ == '__main__':
    main()
