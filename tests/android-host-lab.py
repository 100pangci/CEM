"""Exercise fixed Java evaluations on an unlocked, dedicated Chrome test device.

Requires the opt-in APK and its token file. Cold-starts Chrome and leaves the
fixture tab open; never changes Chrome settings or reads other tabs.
"""
from __future__ import annotations

import argparse
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import subprocess
from threading import Condition, Thread
from time import monotonic, sleep

PORT = 43766
CHROME = 'com.android.chrome'
HOSTS = {'main': '127.0.0.1', 'same': '127.0.0.1', 'cross': 'localhost', 'next': 'localhost'}
TITLES = {'main': 'CEM 0.5 Main', 'next': 'CEM 0.5 Next'}
EVAL = re.compile(r'phase=0\.5;event=java_eval;fixture=(main|same|cross|next);step=([12]);result=(passed|unexpected|timeout)$')
FRAME = re.compile(r'phase=0\.5;event=java_frame;fixture=(same|cross);different_renderer=(true|false)$')
HOST = re.compile(r'phase=0\.5;event=host_event;kind=([A-Za-z]+)$')
EXPECTED = {(stage, route) for stage in (1, 2) for route in ('main', 'same', 'cross')} | {(3, 'next')}


def main() -> int:
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('serial')
    cli.add_argument('--token-file', type=Path, required=True)
    args = cli.parse_args()
    if not re.fullmatch(r'[\w.:[\]-]+', args.serial):
        cli.error('invalid device selector')
    token = args.token_file.read_text(encoding='ascii').strip()
    if not re.fullmatch(r'[0-9a-f]{32}', token):
        cli.error('invalid fixture token')
    prefix = f'/cem-phase05/{token}/'
    condition = Condition()
    requests = Counter()
    reports: dict[tuple[int, str], tuple[bool, bool]] = {}
    released: set[int] = set()
    stopped = False

    def adb(*parts: str) -> str:
        return subprocess.check_output(['adb', '-s', args.serial, *parts], text=True,
                                       encoding='utf-8', errors='replace', timeout=30)

    def url(route: str) -> str:
        return f'http://{HOSTS[route]}:{PORT}{prefix}{route}'

    class Fixture(BaseHTTPRequestHandler):
        def log_message(self, *_args: object) -> None:
            pass

        def send(self, content: str, content_type: str = 'text/plain') -> None:
            body = content.encode()
            self.send_response(200)
            self.send_header('Content-Type', f'{content_type}; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.send_header('Cache-Control', 'no-store')
            self.send_header('Referrer-Policy', 'no-referrer')
            self.end_headers()
            self.wfile.write(body)

        def right_host(self, route: str) -> bool:
            return self.headers.get('Host') == f'{HOSTS[route]}:{PORT}'

        def do_GET(self) -> None:
            route = self.path.removeprefix(prefix)
            if not self.path.startswith(prefix) or route not in HOSTS or not self.right_host(route):
                self.send_error(404)
                return
            with condition:
                requests[route] += 1
                stage = 3 if route == 'next' else requests['main']
            if (stage, route) not in EXPECTED:
                self.send_error(409)
                return
            route_json = json.dumps(f'{prefix}result/{stage}/{route}')
            next_url = json.dumps(url('next'))
            title = json.dumps(TITLES.get(route))
            frames = (f'<iframe src="{url("same")}"></iframe><iframe src="{url("cross")}"></iframe>'
                      if route == 'main' else '')
            self.send(f'''<!doctype html><meta charset=utf-8><title>CEM local fixture</title>
<script>
// First synchronous MAIN script. No later injected script can change this snapshot.
const firstClean = typeof globalThis.__cemAndroidLabState === 'undefined';
globalThis.__cemMainSentinel = true;
const root = document.documentElement;
root.setAttribute('data-cem-fixture', 'ready');
const observer = new MutationObserver(async () => {{
  if (root.getAttribute('data-cem-java-done') !== 'yes') return;
  observer.disconnect();
  const hidden = typeof globalThis.__cemAndroidLabState === 'undefined';
  const response = await fetch({route_json}, {{method: 'POST', body: `${{+firstClean}}${{+hidden}}`}});
  const action = await response.text();
  if (action === 'reload') location.reload();
  if (action === 'next') location.href = {next_url};
}});
observer.observe(root, {{attributes: true, attributeFilter: ['data-cem-java-done']}});
const title = {title};
if (title) addEventListener('load', () => {{ document.title = title; }}, {{once: true}});
</script><h1>CEM local fixture</h1>{frames}''', 'text/html')

        def do_POST(self) -> None:
            match = re.fullmatch(re.escape(prefix) + r'result/([123])/(main|same|cross|next)', self.path)
            if not match or not self.right_host(match[2]) or self.headers.get('Content-Length') != '2':
                self.send_error(404)
                return
            stage, route = int(match[1]), match[2]
            self.connection.settimeout(3)
            payload = self.rfile.read(2)
            if (stage, route) not in EXPECTED or payload not in (b'00', b'01', b'10', b'11'):
                self.send_error(400)
                return
            with condition:
                if (stage, route) in reports:
                    self.send_error(409)
                    return
                reports[stage, route] = (payload[:1] == b'1', payload[1:] == b'1')
                condition.notify_all()
                go = route == 'main' and condition.wait_for(lambda: stopped or stage in released, timeout=24)
                proceed = go and not stopped
            self.send(('reload' if stage == 1 else 'next') if proceed else 'done')

    def read_log(pid: str) -> dict:
        output = adb('logcat', '-d', f'--pid={pid}', '-v', 'brief', '-s', 'LSPosedFramework:I', 'CEMProbe:I')
        return {
            'armed': 'phase=0.5;event=host_lab;result=armed' in output,
            'regular_profile_and_main_frame': 'phase=0.5;event=host_lab;result=regular_profile_and_main_frame' in output,
            'setup_or_observation_failed': any(marker in output for marker in (
                'stage=host_lab_setup;reason=', 'event=host_lab;result=removed;reason=setup_failed',
                'event=host_lab;result=removed;reason=observation_failed', 'event=host_lab;result=removed;reason=execution_failed',
                'event=java_eval;result=callback_failed',)),
            'evaluations': [list(match.groups()) for line in output.splitlines() if (match := EVAL.search(line))],
            'frames': [list(match.groups()) for line in output.splitlines() if (match := FRAME.search(line))],
            'host_events': dict(Counter(match[1] for line in output.splitlines() if (match := HOST.search(line)))),
        }

    policy = adb('shell', 'dumpsys', 'window', 'policy')
    if not re.search(r'(?m)^\s*inputRestricted=false\s*$', policy) or 'screenState=SCREEN_STATE_ON' not in policy:
        cli.error('unlock the test device and keep its screen awake')

    result: dict = {'passed': False}
    with ThreadingHTTPServer(('127.0.0.1', 0), Fixture) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        mapped = False
        pid = ''
        try:
            adb('reverse', '--no-rebind', f'tcp:{PORT}', f'tcp:{server.server_port}')
            mapped = True
            adb('shell', 'am', 'force-stop', CHROME)
            open_result = adb('shell', 'am', 'start', '-W', '-a', 'android.intent.action.VIEW', '-d', url('main'),
                              '--ez', 'create_new_tab', 'true', '-p', CHROME)
            if 'Status: ok' not in open_result:
                raise RuntimeError('fixture launch failed')
            pid = adb('shell', 'pidof', CHROME).strip()
            if not pid.isdecimal():
                raise RuntimeError('no unique Chrome browser process')
            for stage in (1, 2, 3):
                needed = {(n, route) for n, route in EXPECTED if n <= stage}
                with condition:
                    if not condition.wait_for(lambda: needed <= reports.keys(), timeout=13):
                        raise RuntimeError(f'missing independent page observations at stage {stage}')
                    if any(reports[doc] != (True, True) for doc in needed):
                        raise RuntimeError(f'MAIN world assertion failed at stage {stage}')
                counts = Counter((route, str(step), 'passed') for _, route in needed for step in (1, 2))
                deadline = monotonic() + 5
                while True:
                    logs = read_log(pid)
                    if counts <= Counter(tuple(ev) for ev in logs['evaluations']):
                        break
                    if monotonic() >= deadline:
                        raise RuntimeError(f'missing native callback assertions at stage {stage}')
                    sleep(0.2)  # Tool side only; used to collect asynchronous callback results, not to alter injection timing.
                with condition:
                    released.add(stage)
                    condition.notify_all()
            if adb('shell', 'pidof', CHROME).strip() != pid:
                raise RuntimeError('browser process changed')
            logs = read_log(pid)
            if not logs['armed'] or not logs['regular_profile_and_main_frame'] or logs['setup_or_observation_failed']:
                raise RuntimeError('host adapter did not pass setup and observation')
            result['passed'] = True
        except RuntimeError as error:
            result['failure'] = str(error)
        finally:
            with condition:
                stopped = True
                condition.notify_all()
                result['fixture_requests'] = dict(requests)
                result['page_checks'] = [dict(stage=n, frame=route, first_script_global_absent=first,
                                              isolated_global_hidden_after_execution=hidden)
                                         for (n, route), (first, hidden) in sorted(reports.items())]
            try:
                if pid.isdecimal():
                    result.update(read_log(pid))
            finally:
                try:
                    if mapped:
                        adb('reverse', '--remove', f'tcp:{PORT}')
                finally:
                    server.shutdown()
                    worker.join()
    print(json.dumps(result, indent=2))
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
