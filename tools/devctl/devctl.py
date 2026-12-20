#!/usr/bin/env python3
"""ADB-only BitChord devDebug control. stdout is exactly one JSON object."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys


def parser():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--package', default=os.environ.get('DEVCTL_PACKAGE', 'com.dev.bitchord'))
    p.add_argument('--timeout', type=float, default=100, help='adb command timeout in seconds')
    sub = p.add_subparsers(dest='action', required=True)
    s = sub.add_parser('configure'); s.add_argument('--automix', choices=('on', 'off')); s.add_argument('--energy', help='auto or an integer 0..100')
    s.add_argument('--engine-automix', choices=('on', 'off'), help='debug-only continuous native engine; off keeps ExoPlayer')
    s.add_argument('--speed', type=float, help='playback speed 0.25..3 (AppSettings.playbackSpeed)')
    s.add_argument('--skip-silence', choices=('on', 'off'), help='AppSettings.skipSilence')
    s = sub.add_parser('shuffle'); s.add_argument('state', choices=('on', 'off'))
    s = sub.add_parser('queue-remove'); s.add_argument('index', type=int, help='absolute queue index (see status.queue)')
    s = sub.add_parser('queue-stream'); s.add_argument('media_id', help='YouTube video id')
    s.add_argument('--title'); s.add_argument('--artist')
    s.add_argument('--mode', choices=('next', 'end', 'replace'), help='default next; replace starts a new queue (then use play)')
    s = sub.add_parser('engine'); s.add_argument('query', choices=('status', 'events', 'capture', 'fail-writer', 'qa-capture-start', 'qa-capture-stop'))
    s = sub.add_parser('search'); s.add_argument('query', nargs='?', default=''); s.add_argument('--limit', type=int, default=50)
    s = sub.add_parser('pair'); s.add_argument('out_id'); s.add_argument('in_id')
    s = sub.add_parser('next'); s.add_argument('media_id')
    for action in ('play', 'pause', 'status', 'plan', 'scores', 'candidates', 'reset-taste'):
        sub.add_parser(action)
    for action in ('seek', 'seek-before'):
        s = sub.add_parser(action); s.add_argument('seconds', type=float)
        if action == 'seek-before': s.add_argument('--plan-id', required=True)
    s = sub.add_parser('log'); s.add_argument('--limit', type=int, default=100)
    s = sub.add_parser('override'); s.add_argument('--plan-id', required=True)
    g = s.add_mutually_exclusive_group(required=True)
    g.add_argument('--rank', type=int, choices=(1, 2, 3)); g.add_argument('--recipe'); g.add_argument('--technique')
    for action in ('export', 'capture'):
        s = sub.add_parser(action); s.add_argument('--output', type=Path)
    return p


def adb_args():
    # adb inherits ADB_SERVER_SOCKET (including the PC relay); don't start or replace a server.
    result = [os.environ.get('ADB', 'adb')]
    if os.environ.get('ANDROID_SERIAL'):
        result += ['-s', os.environ['ANDROID_SERIAL']]
    return result


def run_adb(args, command, binary=False):
    result = subprocess.run(adb_args() + command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=args.timeout)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors='replace').strip() or result.stdout.decode(errors='replace').strip())
    return result.stdout if binary else result.stdout.decode()


def rpc(args):
    if not re.fullmatch(r'[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+', args.package):
        raise ValueError('Invalid Android package name')
    if not 0 < args.timeout <= 600:
        raise ValueError('--timeout must be >0 and <=600')
    keys = {'out_id': 'outId', 'in_id': 'inId', 'media_id': 'mediaId', 'plan_id': 'planId'}
    request = {keys.get(k, k): v for k, v in vars(args).items()
               if k not in ('package', 'timeout', 'output') and v is not None}
    if args.action == 'shuffle':
        request['shuffle'] = request.pop('state') == 'on'
    if args.action == 'configure':
        if args.skip_silence is not None:
            request.pop('skip_silence')
            request['skipSilence'] = args.skip_silence == 'on'
        if args.automix is not None:
            request['automix'] = args.automix == 'on'
        if args.engine_automix is not None:
            request.pop('engine_automix')
            request['engineAutomix'] = args.engine_automix == 'on'
        if args.energy is not None:
            request.pop('energy')
            if args.energy == 'auto': request['energyAuto'] = True
            else: request['energy'] = int(args.energy)
    payload = base64.urlsafe_b64encode(json.dumps(request, allow_nan=False).encode()).decode().rstrip('=')
    uri = f'content://{args.package}.devctl/v1?request={payload}'
    raw = run_adb(args, ['shell', 'content', 'query', '--uri', shlex.quote(uri)])
    match = re.search(r'^Row: 0 json=(.*)$', raw.strip(), re.MULTILINE)
    if not match:
        raise RuntimeError(f'No DEVCTL JSON reply (install devDebug, not release): {raw.strip()}')
    reply = json.loads(match.group(1))
    output = getattr(args, 'output', None)
    if reply.get('ok') and output is not None:
        data = reply['result']
        remote = data['path']
        # The provider never grants file access to another app. Use adb's debuggable run-as.
        if not re.fullmatch(r'/data/(?:user/\d+|data)/' + re.escape(args.package) + r'/files/devctl-exports/[A-Za-z0-9_.-]+', remote):
            raise RuntimeError('Unexpected export path')
        content = run_adb(args, ['exec-out', 'run-as', args.package, 'cat', remote], binary=True)
        if len(content) != data['bytes'] or hashlib.sha256(content).hexdigest() != data['sha256']:
            raise RuntimeError('Export size or SHA-256 mismatch')
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(content)
        data['hostPath'] = str(output.resolve())
    return reply


def main():
    args = parser().parse_args()
    try:
        reply = rpc(args)
    except (OSError, ValueError, KeyError, RuntimeError, subprocess.TimeoutExpired) as error:
        reply = {'ok': False, 'error': type(error).__name__, 'message': str(error)}
    print(json.dumps(reply, ensure_ascii=False, allow_nan=False))
    return 0 if reply.get('ok') else 1


if __name__ == '__main__':
    sys.exit(main())
