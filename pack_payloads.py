import argparse
import hashlib
import json
import re
import shutil
import zipfile
from pathlib import Path, PurePosixPath


def digest(data):
    return hashlib.sha256(data).hexdigest()


def safe_name(name):
    path = PurePosixPath(name)
    if path.is_absolute() or any(part in ('', '.', '..') for part in name.split('/')) or not re.fullmatch(r'[A-Za-z0-9_./-]+', name):
        raise ValueError('Invalid component path')
    return name



def combine(args):
    for platform in ('canoe', 'hawi'):
        expected = getattr(args, platform + '_revision')
        if not re.fullmatch(r'[0-9a-f]{40}', expected):
            raise ValueError('A full source revision is required')
        target = args.assets / 'platforms' / platform
        with zipfile.ZipFile(getattr(args, platform)) as archive:
            if archive.testzip() is not None:
                raise ValueError('Payload is corrupt')
            if len(archive.namelist()) != len(set(archive.namelist())):
                raise ValueError('Duplicate ZIP members')
            manifest = json.loads(archive.read('manifest.json'))
            if manifest['schema'] != 1 or manifest['platform'] != platform or manifest['revision'] != expected:
                raise ValueError('Payload source revision mismatch')
            files = manifest['files']
            names = [safe_name(item['path']) for item in files]
            if 'bin/device_check.sh' not in names:
                raise ValueError('Missing device checks')
            if len(names) != len(set(names)) or set(archive.namelist()) != set(names) | {'manifest.json'}:
                raise ValueError('Unexpected or duplicate payload files')
            values = {}
            for item in files:
                data = archive.read(item['path'])
                if digest(data) != item['sha256']:
                    raise ValueError('Payload checksum mismatch')
                values[item['path']] = data
            backend = Path(__file__).resolve().parent / 'backend/app_backend.sh'
            values['app_backend.sh'] = backend.read_bytes()
            manifest['manager_revision'] = args.manager_revision
            manifest['files'].append({'path': 'app_backend.sh', 'sha256': digest(values['app_backend.sh'])})
            values['manifest.json'] = (json.dumps(manifest, sort_keys=True, indent=2) + '\n').encode()
        if target.exists():
            resolved = target.resolve()
            if not resolved.is_relative_to(args.assets.resolve() / 'platforms'):
                raise ValueError('Payload directory escaped generated assets')
            shutil.rmtree(resolved)
        for name, data in values.items():
            path = target / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    commands = parser.add_subparsers(dest='command', required=True)
    combine_parser = commands.add_parser('combine')
    for key in ('canoe', 'hawi', 'assets'):
        combine_parser.add_argument('--' + key, type=Path, required=True)
    for key in ('canoe-revision', 'hawi-revision'):
        combine_parser.add_argument('--' + key, required=True)
    combine_parser.add_argument('--manager-revision', required=True)
    args = parser.parse_args()
    if not re.fullmatch(r'[0-9a-f]{40}', args.manager_revision):
        parser.error('A full application revision is required')
    combine(args)
