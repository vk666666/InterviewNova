import importlib.util
import json
from pathlib import Path
import secrets
import tempfile
import unittest
import zipfile
from unittest.mock import patch
from subprocess import CompletedProcess

spec = importlib.util.spec_from_file_location('publication', Path(__file__).with_name('prepare_publication.py'))
publication = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publication)


class PublicationChecksTest(unittest.TestCase):
    def test_export_preserves_license_and_excludes_local_data(self):
        with tempfile.TemporaryDirectory() as temporary:
            parent = Path(temporary)
            root = parent / 'project'
            root.mkdir()
            for name in ['LICENSE', 'README.md', '.env.example', '.env', 'docs/local.log',
                         'app/build/runtime.txt', 'frontend/node_modules/local.txt',
                         '.claude/rules/backend.md', '.claude/settings.local.json']:
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text('placeholder', encoding='utf-8')
            files = publication.candidates(root)
            target = parent / 'export'
            publication.export_source(root, target, files)
            self.assertEqual(set(json.loads((target / 'PUBLICATION-MANIFEST.json').read_text())['files']),
                             {'LICENSE', 'README.md', '.env.example', '.claude/rules/backend.md'})
            self.assertFalse((target / '.env').exists())
            self.assertFalse((target / '.git').exists())
            self.assertFalse(publication.allowed('.claude/rules/node_modules/local.md'))

    def test_reports_types_without_exposing_secret_values(self):
        secret = secrets.token_urlsafe(32).encode()
        data = b'api_key="' + secret + b'"\nhttps://service.' + b'intranet.test/v1'
        findings = publication.inspect_bytes(data, {secret})
        self.assertIn('known-local-secret', findings)
        self.assertIn('internal-endpoint', findings)
        self.assertNotIn(secret.decode(), json.dumps(sorted(findings)))

    def test_export_refuses_existing_and_nested_targets(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            for target in [root, root / 'nested']:
                with self.assertRaises(ValueError):
                    publication.export_source(root, target, [])

    def test_tracked_environment_file_cannot_be_silently_ignored(self):
        result = CompletedProcess([], 0, stdout=b'.env\x00.env.example\x00src/main.java\x00')
        with patch.object(publication.subprocess, 'run', return_value=result):
            findings = publication.private_tracked_paths(Path.cwd())
        self.assertEqual(findings, [{'path': '.env', 'types': ['tracked-local-data']}])

    def test_blank_key_does_not_consume_the_next_configuration_line(self):
        data = b'PROVIDER_API_KEY=\nPROVIDER_MODEL=a-long-public-model-identifier\n'
        self.assertEqual(publication.inspect_bytes(data), set())

    def test_archive_payload_is_checked_for_known_secrets(self):
        secret = secrets.token_urlsafe(32).encode()
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / 'fixture.zip'
            with zipfile.ZipFile(path, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr('configuration.txt', secret)
            self.assertIn('known-local-secret', publication.inspect_file(path, {secret}))

    def test_secret_in_filename_is_found_without_echoing_it(self):
        secret = secrets.token_urlsafe(32)
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            path = root / (secret + '.txt')
            path.write_text('placeholder', encoding='utf-8')
            findings = publication.check(root, [path], {secret.encode()})
            self.assertEqual(findings[0]['types'], ['known-local-secret'])
            self.assertNotIn(secret, json.dumps(findings))


if __name__ == '__main__':
    unittest.main()
