"""Classify the net change from an observed production commit to one candidate."""
import argparse
import json
import re
import subprocess
import sys
import time


LEVELS = ('fast', 'standard', 'strict')
STRICT = re.compile(
    r'(^|/)(db|migration[s]?|deploy|infra|\.github|security|auth|identity|payment[s]?|'
    r'billing|credit[s]?|ledger|membership[s]?)(/|$)|'
    r'(oauth|logto|auth(?:entication|orization|controller|filter|configuration|service)|stripe|paypal|wechat.*(?:pay|checkout)|creditledger|rate.?limit|'
    r'flyway|redis|nginx|systemd)|'
    r'(^|/)(?:dockerfile[^/]*|compose[^/]*\.ya?ml|application[^/]*\.(?:ya?ml|properties)|'
    r'pom\.xml|package-lock\.json|package\.json|[^/]*(?:release|rollback)[^/]*\.(?:py|sh|ps1))$'
)
FRONTENDS = ('Qingfeng_AI_Music_VUE/', 'Qingfeng_AI_Music_ADMIN/')
UI = re.compile(r'\.(?:vue|css|scss|sass|less|svg|png|webp|jpe?g|avif|woff2?)$')
UI_LOGIC = re.compile(r'<script\b|\b(?:fetch|axios|localStorage|sessionStorage)\b|\bv-html\b', re.I)


def git(repo, *args):
    return subprocess.check_output(['git', '-C', str(repo), *args])


def classify_path(path, patch):
    name = path.lower()
    if name.endswith('.sql') or STRICT.search(name):
        return 'strict'
    if path.startswith(FRONTENDS) and '/src/shared/i18n/' in path:
        return 'fast' if not UI_LOGIC.search(patch) else 'standard'
    if path.startswith(FRONTENDS) and UI.search(name):
        # Vue files with script blocks can change runtime behavior. Only pure
        # markup and style files qualify by extension.
        return 'standard' if name.endswith('.vue') and UI_LOGIC.search(patch) else 'fast'
    if name.endswith(('.md', '.txt')) and not path.startswith('scripts/'):
        return 'fast'
    return 'standard'


def profile(repo, live, candidate):
    start = time.monotonic()
    for commit in (live, candidate):
        if not re.fullmatch(r'[0-9a-f]{40}', commit):
            raise ValueError('Use full production and candidate commit hashes')
    subprocess.run(['git', '-C', str(repo), 'merge-base', '--is-ancestor', live, candidate], check=True)
    paths = sorted(p for p in git(repo, 'diff', '--name-only', '--no-renames', '-z', live, candidate)
                   .decode().split('\0') if p)
    changes = {}
    for path in paths:
        patch = ''
        if path.startswith(FRONTENDS) and (path.lower().endswith('.vue') or '/src/shared/i18n/' in path):
            # Examine both sides, including deleted files and script blocks
            # outside the changed lines.
            for commit in (live, candidate):
                result = subprocess.run(['git', '-C', str(repo), 'show', commit + ':' + path],
                                        capture_output=True, text=True, encoding='utf-8')
                if result.returncode == 0:
                    patch += result.stdout
        changes[path] = classify_path(path, patch)
    affected = sorted({path.split('/')[0] for path in paths if path.startswith('Qingfeng_AI_Music')})
    if any(not path.startswith('Qingfeng_AI_Music') and changes[path] != 'fast' for path in paths):
        affected = ['Qingfeng_AI_Music', *(prefix.rstrip('/') for prefix in FRONTENDS)]
    return {
        'productionCommit': live,
        'candidateCommit': candidate,
        'mode': max(changes.values(), key=LEVELS.index, default='fast'),
        'changedPaths': changes,
        'affectedProjects': affected,
        'databaseChanges': [path for path in paths if path.lower().endswith('.sql') or '/db/' in path.lower()],
        'analysisSeconds': round(time.monotonic() - start, 3),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', default='.')
    parser.add_argument('--live', required=True)
    parser.add_argument('--candidate', required=True)
    parser.add_argument('--mode', choices=LEVELS)
    args = parser.parse_args()
    result = profile(args.repo, args.live, args.candidate)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.mode is not None and LEVELS.index(args.mode) < LEVELS.index(result['mode']):
        parser.exit(2, 'Requested mode is below the required release risk level\n')


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    main()
