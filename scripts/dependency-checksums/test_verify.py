"""Metadata integrity tests; repository bytes are controlled, validation is real."""
import hashlib
from contextlib import redirect_stderr
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from urllib.error import HTTPError, URLError

from verify import Download, Repository, VerificationError, verify_metadata
import verify

NS = 'https://schema.gradle.org/dependency-verification'
OLD = ('org.example', 'library', '1.0', 'library-1.0.jar')
NEW = ('org.example', 'library', '2.0', 'library-2.0.jar')

def digest(body):
    return hashlib.sha256(body).hexdigest()

def metadata(entries, configuration=None):
    config = configuration or '<verify-metadata>true</verify-metadata><verify-signatures>false</verify-signatures>'
    groups = {}
    for key, value in entries:
        groups.setdefault(key[:3], []).append((key[3], value))
    components = ''.join(
        f'<component group="{g}" name="{n}" version="{v}">' + ''.join(
            f'<artifact name="{a}"><sha256 value="{h}" origin="fixture" /></artifact>' for a, h in artifacts
        ) + '</component>' for (g, n, v), artifacts in groups.items())
    return (f'<?xml version="1.0" encoding="UTF-8"?>\n<verification-metadata xmlns="{NS}">'
            f'<configuration>{config}</configuration><components>{components}</components></verification-metadata>\n').encode()

class FakeRepository:
    def __init__(self, artifacts=None, platforms=None):
        self.artifacts = artifacts or {}
        self.platforms = platforms or []
        self.requests = []

    def fetch(self, *key, expected=None):
        self.requests.append(key)
        if key not in self.artifacts:
            raise VerificationError('artifact unavailable')
        return Download(self.artifacts[key], 'https://repo.maven.apache.org/maven2/fixture')

    def protoc_artifacts(self, version):
        return self.platforms

class VerificationTest(unittest.TestCase):
    def setUp(self):
        self.head = metadata([(OLD, digest(b'old'))])

    def verify(self, candidate, repo=None, base=None, head=None):
        return verify_metadata(head or self.head, base or self.head, candidate, repo or FakeRepository())

    def test_pr191_adds_all_five_artifacts_and_is_idempotent(self):
        coordinates = [
            ('org.apache.commons', 'commons-lang3', '3.21.0', 'commons-lang3-3.21.0.jar'),
            ('org.apache.commons', 'commons-lang3', '3.21.0', 'commons-lang3-3.21.0.pom'),
            ('org.apache.commons', 'commons-parent', '105', 'commons-parent-105.pom'),
            ('org.junit', 'junit-bom', '5.14.4', 'junit-bom-5.14.4.module'),
            ('org.junit', 'junit-bom', '5.14.4', 'junit-bom-5.14.4.pom'),
        ]
        artifacts = {key: key[-1].encode() for key in coordinates}
        candidate = metadata([(OLD, digest(b'old'))] + [(k, digest(v)) for k, v in artifacts.items()])
        result = self.verify(candidate, FakeRepository(artifacts))
        self.assertTrue(result.changed)
        self.assertEqual(len(result.additions), 5)
        self.assertIn(b'Verified against Maven Central', result.xml)
        again = self.verify(result.xml, head=result.xml, base=result.xml)
        self.assertFalse(again.changed)
        self.assertEqual(again.xml, result.xml)

    def test_unchanged_is_byte_identical_without_downloads(self):
        result = self.verify(self.head)
        self.assertFalse(result.changed)
        self.assertEqual(result.xml, self.head)

    def test_local_cli_verifies_caller_selected_files_and_writes_report(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            paths = {name: root / (name + '.xml') for name in ('head', 'base', 'candidate', 'output', 'report')}
            paths['head'].write_bytes(self.head)
            paths['base'].write_bytes(self.head)
            paths['candidate'].write_bytes(metadata([(OLD, digest(b'old')), (NEW, digest(b'new'))]))
            argv = ['verify.py']
            for name, path in paths.items():
                argv.extend(['--' + name, str(path)])
            with patch('sys.argv', argv), patch('verify.Repository', return_value=FakeRepository({NEW: b'new'})):
                verify.main()
            report = json.loads(paths['report'].read_text())
            self.assertTrue(report['changed'])
            self.assertEqual(report['additions'][0]['sha256'], digest(b'new'))
            self.assertIn(digest(b'new').encode(), paths['output'].read_bytes())
            paths['candidate'].write_bytes(b'invalid')
            paths['output'].unlink()
            stderr = io.StringIO()
            with patch('sys.argv', argv), redirect_stderr(stderr):
                with self.assertRaises(SystemExit) as error:
                    verify.main()
            self.assertEqual(error.exception.code, 1)
            self.assertIn('Malformed verification XML', stderr.getvalue())
            self.assertFalse(paths['output'].exists())

    def test_base_additions_are_preserved_without_downloads(self):
        base = metadata([(OLD, digest(b'old')), (NEW, digest(b'new'))])
        result = self.verify(base, base=base)
        self.assertTrue(result.changed)
        self.assertIn(digest(b'new').encode(), result.xml)

    def test_addition_to_existing_component_preserves_old_artifact(self):
        pom = OLD[:3] + ('library-1.0.pom',)
        candidate = metadata([(OLD, digest(b'old')), (pom, digest(b'pom'))])
        result = self.verify(candidate, FakeRepository({pom: b'pom'}))
        self.assertIn(digest(b'old').encode(), result.xml)
        self.assertIn(digest(b'pom').encode(), result.xml)
        self.assertEqual(result.xml.count(b'<component '), 1)

    def test_rejects_removal_changed_hash_and_conflicting_base(self):
        for candidate in (metadata([]), metadata([(OLD, digest(b'changed'))])):
            with self.subTest(candidate=candidate), self.assertRaises(VerificationError):
                self.verify(candidate)
        conflicting_base = metadata([(OLD, digest(b'conflict'))])
        with self.assertRaises(VerificationError):
            self.verify(self.head, base=conflicting_base)

    def test_rejects_alternative_hashes_and_duplicate_artifacts(self):
        extra_hash = self.head.replace(b'</artifact>', b'<sha256 value="' + digest(b'other').encode() + b'" /></artifact>')
        artifact = self.head.split(b'<artifact', 1)[1].split(b'</artifact>', 1)[0]
        duplicate = self.head.replace(b'</component>', b'<artifact' + artifact + b'</artifact></component>')
        for candidate in (extra_hash, duplicate, self.head.replace(b'</components>', self.head.split(b'<components>')[1].split(b'</components>')[0] + b'</components>')):
            with self.subTest(candidate=candidate), self.assertRaises(VerificationError):
                self.verify(candidate)

    def test_rejects_changed_policy_or_unexpected_elements(self):
        for before, after in [(b'<verify-metadata>true', b'<verify-metadata>false'),
                              (b'</configuration>', b'<trusted-artifacts /></configuration>'),
                              (b'</artifact>', b'<ignored-keys /></artifact>')]:
            candidate = self.head.replace(before, after)
            with self.subTest(after=after), self.assertRaises(VerificationError):
                self.verify(candidate)

    def test_rejects_unsafe_xml_and_paths(self):
        candidates = [b'<bad', b'<!DOCTYPE x []>' + self.head, b'x' * (5 * 1024 * 1024 + 1)]
        for group, name, version, artifact in [('org.example', 'library', '../2', 'library-2.jar'),
                                              ('../evil', 'library', '2', 'library-2.jar'),
                                              ('org.example', 'library', '2', '../../key'),
                                              ('org.example', 'library', '2', 'library-2%2fkey.jar')]:
            candidates.append(metadata([((group, name, version, artifact), digest(b'new'))]))
        for candidate in candidates:
            with self.subTest(prefix=candidate[:50]), self.assertRaises(VerificationError):
                self.verify(candidate)

    def test_rejects_incorrect_repository_bytes(self):
        candidate = metadata([(OLD, digest(b'old')), (NEW, digest(b'new'))])
        repository = FakeRepository({NEW: b'changed'})
        with self.assertRaisesRegex(VerificationError, 'mismatch'):
            self.verify(candidate, repository)

    def test_pr212_plugin_marker_is_verified_against_the_portal_copy_gradle_resolved(self):
        marker = ('com.diffplug.spotless', 'com.diffplug.spotless.gradle.plugin', '8.10.4',
                  'com.diffplug.spotless.gradle.plugin-8.10.4.pom')
        path = verify.coordinate(marker)
        served = {verify.CENTRAL + path: b'central marker', verify.PORTAL + path: b'portal marker'}
        repo = Repository()
        candidate = metadata([(OLD, digest(b'old')), (marker, digest(b'portal marker'))])
        with patch.object(repo, '_read', side_effect=served.__getitem__):
            result = self.verify(candidate, repo)
            self.assertEqual(result.additions[0]['source_url'], verify.PORTAL + path)
            self.assertIn(b'Verified against Gradle Plugin Portal', result.xml)
            neither = metadata([(OLD, digest(b'old')), (marker, digest(b'other marker'))])
            with self.assertRaisesRegex(VerificationError, 'mismatch'):
                self.verify(neither, repo)

    def test_pom_marker_completes_gradle_module_omitted_by_generation(self):
        pom = ('org.junit', 'junit-bom', '5.14.4', 'junit-bom-5.14.4.pom')
        module = pom[:3] + ('junit-bom-5.14.4.module',)
        pom_bytes = b'<project><!-- do_not_remove: published-with-gradle-metadata --></project>'
        candidate = metadata([(OLD, digest(b'old')), (pom, digest(pom_bytes))])
        result = self.verify(candidate, FakeRepository({pom: pom_bytes, module: b'module bytes'}))
        self.assertIn(b'junit-bom-5.14.4.module', result.xml)
        self.assertIn(digest(b'module bytes').encode(), result.xml)
        self.assertEqual(len(result.additions), 2)
        missing_module = FakeRepository({pom: pom_bytes})
        with self.assertRaises(VerificationError):
            self.verify(candidate, missing_module)

    def test_protoc_completes_all_published_platforms(self):
        group = ('com.google.protobuf', 'protoc', '4.99.0')
        names = ['protoc-4.99.0-linux-x86_64.exe', 'protoc-4.99.0-osx-aarch_64.exe', 'protoc-4.99.0-windows-x86_64.exe']
        artifacts = {group + (name,): name.encode() for name in names}
        candidate = metadata([(OLD, digest(b'old')), (group + (names[0],), digest(names[0].encode()))])
        result = self.verify(candidate, FakeRepository(artifacts, names))
        self.assertEqual(len(result.additions), 3)
        for name in names:
            self.assertIn(name.encode(), result.xml)
        missing_platforms = FakeRepository({group + (names[0],): names[0].encode()}, names)
        with self.assertRaises(VerificationError):
            self.verify(candidate, missing_platforms)

class RepositoryTest(unittest.TestCase):
    def test_download_reads_bytes_and_rejects_oversized_responses(self):
        repo = Repository()
        response = io.BytesIO(b'downloaded')
        response.url = 'https://repo.maven.apache.org/maven2/example'
        with patch.object(repo.opener, 'open', return_value=response):
            self.assertEqual(repo._read(response.url), b'downloaded')
        response = io.BytesIO(b'oversized')
        response.url = 'https://repo.maven.apache.org/maven2/example'
        with patch.object(repo.opener, 'open', return_value=response):
            with self.assertRaisesRegex(VerificationError, 'size limit'):
                repo._read(response.url, limit=3)

    def test_transient_http_failure_retries_before_success(self):
        repo = Repository()
        unavailable = HTTPError('https://repo.maven.apache.org', 503, 'unavailable', {}, None)
        self.addCleanup(unavailable.close)
        response = io.BytesIO(b'retry succeeded')
        response.url = 'https://repo.maven.apache.org/maven2/example'
        with patch.object(repo.opener, 'open', side_effect=[unavailable, response]) as request, patch('verify.time.sleep'):
            self.assertEqual(repo._read(response.url), b'retry succeeded')
            self.assertEqual(request.call_count, 2)

    def test_central_first_and_only_404_falls_back(self):
        repo = Repository()
        with patch.object(repo, '_read', return_value=b'bytes') as read:
            self.assertEqual(repo.fetch(*NEW).body, b'bytes')
            self.assertEqual(read.call_args.args[0], 'https://repo.maven.apache.org/maven2/org/example/library/2.0/library-2.0.jar')
        missing = HTTPError('https://repo.maven.apache.org', 404, 'missing', {}, None)
        self.addCleanup(missing.close)
        with patch.object(repo, '_read', side_effect=[missing, b'plugin']):
            self.assertIn('plugins.gradle.org', repo.fetch(*NEW).source_url)
        denied = HTTPError('https://repo.maven.apache.org', 403, 'denied', {}, None)
        self.addCleanup(denied.close)
        with patch.object(repo, '_read', side_effect=denied) as read:
            with self.assertRaises(VerificationError):
                repo.fetch(*NEW)
            self.assertEqual(read.call_count, 1)

    def test_central_bytes_other_than_expected_fall_back_to_the_portal(self):
        repo = Repository()
        with patch.object(repo, '_read', side_effect=[b'central', b'portal']):
            download = repo.fetch(*NEW, expected=digest(b'portal'))
            self.assertEqual(download.body, b'portal')
            self.assertIn('plugins.gradle.org', download.source_url)
        with patch.object(repo, '_read', return_value=b'central') as read:
            self.assertEqual(repo.fetch(*NEW, expected=digest(b'central')).body, b'central')
            self.assertEqual(read.call_count, 1)
        missing = HTTPError('https://plugins.gradle.org', 404, 'missing', {}, None)
        self.addCleanup(missing.close)
        with patch.object(repo, '_read', side_effect=[b'central', missing]):
            # The caller reports Central's bytes as the mismatch.
            self.assertEqual(repo.fetch(*NEW, expected=digest(b'portal')).body, b'central')
        denied = HTTPError('https://plugins.gradle.org', 403, 'denied', {}, None)
        self.addCleanup(denied.close)
        portal = digest(b'portal')
        with patch.object(repo, '_read', side_effect=[b'central', denied]):
            with self.assertRaisesRegex(VerificationError, 'HTTP 403'):
                repo.fetch(*NEW, expected=portal)

    def test_download_retries_are_bounded(self):
        repo = Repository()
        with patch.object(repo.opener, 'open', side_effect=URLError('offline')) as request, patch('verify.time.sleep'):
            with self.assertRaises(VerificationError):
                repo.fetch(*NEW)
            self.assertEqual(request.call_count, 3)

    def test_redirect_rejects_other_hosts_and_http(self):
        from verify import RepositoryRedirects
        redirects = RepositoryRedirects()
        for url in ['http://repo.maven.apache.org/a', 'https://example.org/a', 'https://repo.maven.apache.org:444/a']:
            with self.subTest(url=url), self.assertRaises(VerificationError):
                redirects.redirect_request(None, None, 302, '', {}, url)

    def test_protoc_listing_ignores_published_intoto_and_spdx_sidecars(self):
        repo = Repository()
        prefix = 'protoc-4.37.0-'
        binaries = [prefix + platform + '.exe' for platform in (
            'linux-x86_64', 'osx-aarch_64', 'osx-universal_binary', 'windows-x86_64',
        )]
        spdx = prefix + 'osx-aarch_64-kokoro-sbom.spdx.json.exe'
        attestation = prefix + 'a0d2faf8-d517-4e73-94bb-5e37902628c1.intoto.jsonl.exe'

        def html(names):
            return ''.join(f'<a href="{name}">artifact</a>' for name in names).encode()

        with patch.object(repo, '_read', return_value=html([spdx, attestation, *binaries])):
            self.assertEqual(repo.protoc_artifacts('4.37.0'), sorted(binaries))

        cases = [
            [attestation],  # Metadata alone cannot satisfy platform coverage.
            [*binaries, prefix + 'osx-x86_64-kokoro-sbom.spdx.json.exe'],
            [*binaries, prefix + 'osx-aarch_64-unknown.spdx.json.exe'],
            [*binaries, prefix + 'arbitrary.intoto.jsonl.exe'],
            [*binaries, '../' + attestation],
            [*binaries, attestation.replace('4.37.0', '4.37.1')],
        ]
        for names in cases:
            with self.subTest(names=names), patch.object(repo, '_read', return_value=html(names)):
                with self.assertRaises(VerificationError):
                    repo.protoc_artifacts('4.37.0')

    def test_protoc_listing_filters_sidecars_and_rejects_invalid_entries(self):
        repo = Repository()
        with patch.object(repo, '_read', return_value=b'<a href="../">Parent</a><a href="protoc-4.99.0-linux-x86_64.exe">exe</a><a href="protoc-4.99.0-linux-x86_64.exe.sha256">hash</a>'):
            self.assertEqual(repo.protoc_artifacts('4.99.0'), ['protoc-4.99.0-linux-x86_64.exe'])
        for listing in [b'<a href="../protoc-4.99.0-linux-x86_64.exe">bad</a>', b'<a href="protoc-4.99.0-linux%2fx86.exe">bad</a>', b'']:
            with self.subTest(listing=listing), patch.object(repo, '_read', return_value=listing), self.assertRaises(VerificationError):
                repo.protoc_artifacts('4.99.0')

if __name__ == '__main__':
    unittest.main()
