"""Check publishable files and optionally create a new, history-free source export.

Only paths and finding types are reported; matched secret values are never printed.
Uses Python 3.10+ and the standard library. It never commits, pushes or deletes files.
"""

import argparse
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile


EXCLUDED_DIRS = {
    '.git', '.gradle', '.idea', '.vscode', '.codex', '.agents', '.claude',
    'node_modules', '.pnpm-store', 'build', 'dist', 'logs', 'backups',
    'test-results', 'playwright-report', '__pycache__',
}
EXCLUDED_SUFFIXES = {'.log', '.sqlite', '.sqlite3', '.db', '.dump', '.pem', '.key', '.p12', '.pfx', '.pyc'}
MAX_BYTES = 64 * 1024 * 1024
TOKEN = re.compile(rb'\b(?:sk-[A-Za-z0-9_-]{20,}|gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,}|AKIA[A-Z0-9]{16})\b')
ASSIGNMENT = re.compile(
    rb'''(?i)(?:api[-_]?key(?:[-_]?(?:ciphertext|nonce))?|token[-_]?secret|secret[-_]?key|password|access[-_]?token)["']?\s*[:=]\s*["']([A-Za-z0-9_./+=-]{20,})'''
)
ENV_ASSIGNMENT = re.compile(
    rb'(?m)^[ \t]*[A-Z0-9_]*(?:API_KEY|SECRET_KEY|TOKEN_SECRET|PASSWORD|ENCRYPTION_KEY)[ \t]*=[ \t]*([A-Za-z0-9_./+=-]{20,})[ \t]*$'
)
URL = re.compile(rb'''https?://[^\s"'<>]+''', re.I)
INTERNAL_HOST = re.compile(rb'llm[-_]gateway|intranet|\.internal(?=[:/]|$)', re.I)
PLACEHOLDER = re.compile(rb'test|dummy|example|placeholder|change[_-]?me|your[_-]|synthetic|fake', re.I)


def allowed(relative):
    """Exclude local data even when an old index accidentally tracks that path."""
    path = Path(relative)
    project_rule = path.parts[:2] == ('.claude', 'rules') and path.suffix == '.md'
    if path.as_posix() in {'SETUP_API_KEYS.md', 'CLAUDE.local.md', 'GEMINI.md', 'skills-lock.json',
                            'app/src/main/resources/application-dev.yml'}:
        return False
    blocked_directory = any(part in EXCLUDED_DIRS and not (project_rule and part == '.claude')
                            for part in path.parts[:-1])
    if not path.parts or path.parts[0] == 'docs' or blocked_directory:
        return False
    if path.name.startswith('.env') and not path.name.endswith('.example'):
        return False
    return path.suffix.lower() not in EXCLUDED_SUFFIXES and path.name != 'PUBLICATION-MANIFEST.json'


def candidates(root):
    root = root.resolve()
    result = subprocess.run(
        ['git', 'ls-files', '--cached', '--others', '--exclude-standard', '-z'],
        cwd=root, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
    )
    if result.returncode == 0:
        names = result.stdout.decode('utf-8').split('\0')
    else:
        names = []
        for parent, dirs, files in os.walk(root):
            relative_parent = Path(parent).relative_to(root)
            dirs[:] = [name for name in dirs
                       if (name not in EXCLUDED_DIRS or (Path(parent) == root and name == '.claude'))
                       and not (Path(parent) == root and name == 'docs')]
            if relative_parent == Path('.claude'):
                dirs[:] = [name for name in dirs if name == 'rules']
            names.extend((Path(parent) / name).relative_to(root).as_posix() for name in files)
    files = []
    for name in sorted(set(filter(None, names))):
        if not allowed(name):
            continue
        path = root / name
        if path.is_symlink() or not path.resolve().is_relative_to(root):
            raise ValueError('Refusing a symlink or path outside the source directory')
        if path.is_file():
            files.append(path)
    return files


def report_path(name, known=(), blocked=()):
    value = name.encode('utf-8')
    for secret in known:
        value = value.replace(secret, b'[REDACTED]')
    value = TOKEN.sub(b'[REDACTED]', value)
    for term in blocked:
        if term:
            value = re.sub(re.escape(term), b'[REDACTED]', value, flags=re.I)
    return value.decode('utf-8', 'replace')


def private_tracked_paths(root, known=(), blocked=()):
    result = subprocess.run(['git', 'ls-files', '-z'], cwd=root,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    if result.returncode:
        return []
    findings = []
    for name in filter(None, result.stdout.decode('utf-8').split('\0')):
        path = Path(name)
        secret_file = path.name.startswith('.env') and not path.name.endswith('.example')
        runtime_directory = any(part in {'.gradle', '.codex', '.agents', 'node_modules', 'build', 'dist'}
                                for part in path.parts[:-1])
        local_tool_config = '.claude' in path.parts and path.parts[:2] != ('.claude', 'rules')
        if secret_file or runtime_directory or local_tool_config or path.suffix.lower() in EXCLUDED_SUFFIXES:
            findings.append({'path': report_path(path.as_posix(), known, blocked), 'types': ['tracked-local-data']})
    return findings


def known_secrets(root):
    values = set()
    extra = os.environ.get('PUBLICATION_KNOWN_SECRET', '')
    if len(extra) >= 16:
        values.add(extra.encode())
    env_file = root / '.env'
    if env_file.is_file():
        for line in env_file.read_text(encoding='utf-8-sig').splitlines():
            name, separator, value = line.partition('=')
            if separator and re.search(r'API_KEY|ENCRYPTION_KEY|TOKEN_SECRET|PASSWORD|SECRET_KEY', name, re.I):
                value = value.strip().strip('"\'').encode()
                if len(value) >= 16 and not PLACEHOLDER.search(value) and not value.startswith(b'${'):
                    values.add(value)
    return values


def inspect_bytes(data, known=(), blocked=()):
    findings = set()
    if any(value and value in data for value in known):
        findings.add('known-local-secret')
    if any(term and term.lower() in data.lower() for term in blocked):
        findings.add('blocked-reference')
    if any(not PLACEHOLDER.search(match.group()) for match in TOKEN.finditer(data)):
        findings.add('credential-token')
    if any(not PLACEHOLDER.search(match.group(1)) for match in ASSIGNMENT.finditer(data)):
        findings.add('credential-assignment')
    if any(not PLACEHOLDER.search(match.group(1)) for match in ENV_ASSIGNMENT.finditer(data)):
        findings.add('credential-assignment')
    if re.search(rb'-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----', data):
        findings.add('private-key')
    for match in URL.finditer(data):
        address = match.group()
        authority = address.split(b'/', 3)[2]
        if b'@' in authority:
            findings.add('url-credentials')
        if INTERNAL_HOST.search(authority) and not authority.endswith(b'.example.invalid'):
            findings.add('internal-endpoint')
    return findings


def inspect_file(path, known=(), blocked=()):
    if path.stat().st_size > MAX_BYTES:
        return {'oversized-file-requires-review'}
    data = path.read_bytes()
    findings = inspect_bytes(data, known, blocked)
    if data.startswith(b'\x1f\x8b'):
        with gzip.GzipFile(fileobj=io.BytesIO(data)) as archive:
            unpacked = archive.read(MAX_BYTES + 1)
        if len(unpacked) > MAX_BYTES:
            findings.add('oversized-archive-requires-review')
        else:
            findings.update(inspect_bytes(unpacked, known, blocked))
    elif data.startswith(b'PK\x03\x04'):
        with zipfile.ZipFile(io.BytesIO(data)) as archive:
            if sum(item.file_size for item in archive.infolist()) > MAX_BYTES:
                findings.add('oversized-archive-requires-review')
            else:
                for item in archive.infolist():
                    findings.update(inspect_bytes(archive.read(item), known, blocked))
    return findings


def check(root, files, known=(), blocked=()):
    findings = []
    for path in files:
        kinds = inspect_file(path, known, blocked)
        relative = path.relative_to(root).as_posix()
        kinds.update(inspect_bytes(relative.encode('utf-8'), known, blocked))
        if kinds:
            findings.append({'path': report_path(relative, known, blocked), 'types': sorted(kinds)})
    return findings


def export_source(root, target, files):
    root = root.resolve()
    target = target.resolve()
    if target.exists() or target == root or target.is_relative_to(root) or root.is_relative_to(target):
        raise ValueError('Export target must be a new directory outside the source project')
    target.mkdir(parents=True)
    manifest = {}
    for path in files:
        name = path.relative_to(root).as_posix()
        destination = target / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, destination)
        manifest[name] = hashlib.sha256(destination.read_bytes()).hexdigest()
    (target / 'PUBLICATION-MANIFEST.json').write_text(
        json.dumps({'files': manifest, 'fileCount': len(manifest), 'gitHistoryIncluded': False}, ensure_ascii=False, indent=2) + '\n',
        encoding='utf-8',
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument('--output', type=Path, help='Create a NEW source-only directory; never include local Git history')
    parser.add_argument('--blocked-term', action='append', default=[], help='Additional private name or domain to reject; matched values are not printed')
    args = parser.parse_args()
    root = args.root.resolve()
    try:
        files = candidates(root)
        if not files:
            raise ValueError('No publishable source files found')
        known = known_secrets(root)
        blocked = [value.encode() for value in args.blocked_term]
        findings = private_tracked_paths(root, known, blocked) + check(root, files, known, blocked)
        report = {'status': 'FAIL' if findings else 'PASS', 'filesChecked': len(files), 'findings': findings}
        if not findings and args.output:
            export_source(root, args.output, files)
            findings = check(args.output.resolve(), [args.output.resolve() / path.relative_to(root) for path in files], known, blocked)
            if findings:
                report.update(status='FAIL', findings=findings)
            else:
                report['exported'] = True
        print(json.dumps(report, ensure_ascii=True, indent=2))
        return 1 if findings else 0
    except (OSError, ValueError, zipfile.BadZipFile, EOFError, RuntimeError) as error:
        # Never print arbitrary parser input, environment values or exception messages.
        print(json.dumps({'status': 'FAIL', 'errorType': type(error).__name__}))
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
