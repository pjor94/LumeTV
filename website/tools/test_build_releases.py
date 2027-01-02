"""Offline regression tests for website assembly. No release or upload commands are run."""
import hashlib
import json
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import patch

import build_releases as build
import render
from update_versions import RELEASES


def publication(version, day, *, draft=False):
    tag = 'v' + version
    apk_name = f'LumeTV-{version}.apk'
    manifest = json.dumps({
        'schema': 1, 'applicationId': 'it.lumetv.app', 'versionName': version, 'minSdk': 24,
        'prerelease': '-' in version, 'apk': {'name': apk_name, 'size': 42, 'sha256': 'a' * 64}
    }).encode()
    assets = [
        {'id': index, 'name': name, 'state': 'uploaded',
         'browser_download_url': f'{RELEASES}/download/{tag}/{name}'}
        for index, name in enumerate([apk_name, f'LumeTV-{version}-source.zip', 'SHA256SUMS', 'update.json'], 1)
    ]
    assets[0].update(size=42, digest='sha256:' + 'a' * 64)
    assets[-1].update(size=len(manifest), digest='sha256:' + hashlib.sha256(manifest).hexdigest())
    return {
        'tag_name': tag, 'draft': draft, 'published_at': f'2030-01-{day:02d}T12:23:00Z',
        'prerelease': '-' in version, 'assets': assets, 'body': '**Nuovi filtri** per il catalogo.',
        'html_url': f'{RELEASES}/tag/{tag}'
    }, manifest


def payload(script):
    return json.loads(script.split(' = ', 1)[1].strip().removesuffix(';'))


class ReleaseBuildTests(unittest.TestCase):
    def setUp(self):
        self.stable, self.manifest = publication('8.0.0', 2)
        self.beta, _ = publication('8.1.0-beta.1', 3)
        self.pages = [[self.beta, self.stable], [publication('7.9.9', 1)[0], publication('9.0.0', 4, draft=True)[0]]]

    def snapshot(self):
        files = build.indexes(self.pages, 'v8.0.0', self.manifest)
        return payload(files['release.js']), payload(files['versions.js'])

    def test_paginated_history_beta_after_stable_and_draft(self):
        latest, versions = self.snapshot()
        self.assertEqual('8.0.0', latest['version'])
        self.assertEqual('7.0', latest['minAndroid'])
        self.assertEqual(['8.1.0-beta.1', '8.0.0', '7.9.9'], [r['version'] for r in versions])
        self.assertTrue(versions[0]['beta'])
        self.assertEqual('Nuovi filtri per il catalogo.', versions[0]['notes'])

    def test_next_stable_replaces_download_and_moves_previous_into_archive(self):
        newer, manifest = publication('8.1.0', 5)
        self.pages[0].insert(0, newer)
        files = build.indexes(self.pages, 'v8.1.0', manifest)
        latest = payload(files['release.js'])
        self.assertEqual('8.1.0', latest['version'])
        self.assertEqual(newer['assets'][0]['browser_download_url'], latest['apk'])
        previous = [r['version'] for r in payload(files['versions.js']) if r['version'] != latest['version']]
        self.assertEqual(['8.1.0-beta.1', '8.0.0', '7.9.9'], previous)

    def test_missing_digests_are_not_invented(self):
        del self.stable['assets'][0]['digest']
        self.beta['assets'][0]['digest'] = None
        latest, versions = self.snapshot()
        self.assertIsNone(versions[0]['sha256'])
        self.assertEqual(latest['sha256'], versions[1]['sha256'])

    def test_reject_inconsistent_release(self):
        for key, value in [('digest', 'sha256:' + 'b' * 64), ('size', 41), ('state', 'open'),
                           ('browser_download_url', 'https://example.org/other.apk')]:
            with self.subTest(key), patch.dict(self.stable['assets'][0], {key: value}):
                with self.assertRaises(ValueError):
                    self.snapshot()
        with self.assertRaises(ValueError):
            build.indexes(self.pages, 'v8.1.0-beta.1', self.manifest)
        with self.assertRaises(ValueError):
            build.indexes(self.pages, 'v8.0.0', self.manifest.replace(b'it.lumetv.app', b'other'))

    def test_github_reads_public_assets_only_and_retries_missing_tag(self):
        responses = [
            json.dumps([[self.stable]]).encode(), json.dumps(self.pages).encode(),
            json.dumps(self.stable).encode(), self.manifest,
        ]
        with patch.object(build.subprocess, 'check_output', side_effect=responses) as read, \
                patch.object(build.time, 'sleep') as sleep, patch.object(build.sys, 'stderr'):
            current = build.fetch('v8.1.0-beta.1')
        self.assertEqual('8.0.0', payload(current['release.js'])['version'])
        sleep.assert_called_once()
        for call in read.call_args_list:
            self.assertEqual(['gh', 'api', '--hostname', 'github.com', '--method', 'GET'], call.args[0][:6])
        self.assertIn('--paginate', read.call_args_list[0].args[0])

    def test_refuse_mismatched_asset_content(self):
        responses = [json.dumps(self.pages).encode(), json.dumps(self.stable).encode(), self.manifest + b' ']
        with patch.object(build, 'github', side_effect=responses), self.assertRaises(ValueError):
            build.github_indexes('v8.0.0')

    def test_wait_for_release_run_even_if_dispatch_ref_is_main(self):
        started = '2030-01-03T11:00:00Z'
        with patch.object(build, 'github', return_value=json.dumps([[self.stable]]).encode()):
            with self.assertRaises(ValueError):
                build.github_indexes('', started)
        responses = [json.dumps(self.pages).encode(), json.dumps(self.stable).encode(), self.manifest]
        with patch.object(build, 'github', side_effect=responses):
            payloads = build.github_indexes('', started)
        self.assertEqual('8.0.0', payload(payloads['release.js'])['version'])

    def test_retry_while_latest_endpoint_is_stale(self):
        old = self.pages[1][0]
        responses = [json.dumps(self.pages).encode(), json.dumps(old).encode()]
        with patch.object(build, 'github', side_effect=responses):
            with self.assertRaisesRegex(ValueError, 'latest'):
                build.github_indexes('v8.0.0', '2030-01-02T11:00:00Z')

    def test_manual_publication_waits_for_latest_without_run_timestamp(self):
        pages = json.dumps(self.pages).encode()
        old = json.dumps(self.pages[1][0]).encode()
        responses = [pages, old, pages, json.dumps(self.stable).encode(), self.manifest]
        with patch.object(build, 'github', side_effect=responses), \
                patch.object(build.time, 'sleep') as sleep, patch.object(build.sys, 'stderr'):
            files = build.fetch('v8.0.0')
        sleep.assert_called_once_with(5)
        self.assertEqual('8.0.0', payload(files['release.js'])['version'])

    def test_manual_publication_rejects_persistently_stale_latest(self):
        responses = [json.dumps(self.pages).encode(), json.dumps(self.pages[1][0]).encode()] * 4
        with patch.object(build, 'github', side_effect=responses), \
                patch.object(build.time, 'sleep'), patch.object(build.sys, 'stderr'):
            with self.assertRaisesRegex(ValueError, 'latest'):
                build.fetch('v8.0.0')

    def test_on_demand_rebuild_respects_explicit_older_latest(self):
        older, manifest = publication('7.9.9', 1)
        responses = [json.dumps(self.pages).encode(), json.dumps(older).encode(), manifest]
        with patch.object(build, 'github', side_effect=responses), patch.object(build.time, 'sleep') as sleep:
            files = build.fetch('')
        sleep.assert_not_called()
        self.assertEqual('7.9.9', payload(files['release.js'])['version'])
        self.assertIn('8.0.0', [entry['version'] for entry in payload(files['versions.js'])])

    def test_vod_preview_links_only_to_a_published_beta_in_the_archive(self):
        beta, _ = publication('0.18.0-beta.12', 3)
        stable, manifest = publication('0.17.0', 2)
        link = 'href="versioni.html#v0.18.0-beta.12"'
        for draft in (False, True):
            with self.subTest(draft=draft), tempfile.TemporaryDirectory() as folder:
                out = Path(folder)
                beta['draft'] = draft
                build.stage(out, build.indexes([[beta, stable]], 'v0.17.0', manifest))
                render.render(out, 'https://example.org/tv/')
                home = (out / 'index.html').read_text(encoding='utf-8')
                vod = (out / 'video-on-demand.html').read_text(encoding='utf-8')
                archive = (out / 'versioni.html').read_text(encoding='utf-8')
                self.assertEqual(not draft, link in home)
                self.assertEqual(not draft, link in vod)
                self.assertEqual(not draft, 'id="v0.18.0-beta.12"' in archive)
                self.assertIn(stable['assets'][0]['browser_download_url'], home)
                self.assertNotIn(beta['assets'][0]['browser_download_url'], home)
                self.assertIn('id="catalogo-unificato"', vod)
                self.assertIn('JustWatch TV Free', (out / 'guide-search.js').read_text(encoding='utf-8'))

    def test_rendered_download_archive_and_search_metadata(self):
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder)
            build.stage(out, build.indexes(self.pages, 'v8.0.0', self.manifest))
            render.render(out, 'https://example.org/tv/')
            home = (out / 'index.html').read_text(encoding='utf-8')
            archive = (out / 'versioni.html').read_text(encoding='utf-8')
            stable_url = self.stable['assets'][0]['browser_download_url']
            beta_url = self.beta['assets'][0]['browser_download_url']
            self.assertIn(f'href="{stable_url}"', home)
            self.assertNotIn(beta_url, home)
            self.assertIn(f'href="{stable_url}"', archive)
            self.assertIn(f'href="{beta_url}"', archive)
            self.assertIn('id="v7.9.9"', archive)
            self.assertNotIn('id="v8.0.0"', archive)
            self.assertNotIn('v9.0.0', archive)
            graph = json.loads(re.search(r'<script type="application/ld\+json">(.*?)</script>', home, re.S)[1])
            app = next(item for item in graph['@graph'] if item['@type'] == 'SoftwareApplication')
            self.assertEqual('8.0.0', app['softwareVersion'])
            self.assertEqual(stable_url, app['downloadUrl'])
            self.assertIn('v8.0.0', (out / 'llms.txt').read_text(encoding='utf-8'))
            self.assertIn('https://example.org/tv/versioni.html', (out / 'sitemap.xml').read_text(encoding='utf-8'))

    def test_stage_isolated_output_with_saved_offline_data(self):
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder)
            build.stage(out, {})
            for document in ('release.js', 'versions.js', 'assets/logo-light.svg'):
                self.assertEqual((build.SITE / document).read_bytes(), (out / document).read_bytes())
            self.assertFalse((out / 'index.html').exists())
            self.assertFalse((out / 'tools').exists())
            with self.assertRaises(ValueError):
                build.stage(out, {})
            with self.assertRaises(ValueError):
                build.stage(build.SITE, {})


if __name__ == '__main__':
    unittest.main()
