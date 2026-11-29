"""Exercise the lifecycle probe only on two loopback fixtures, via one ADB reverse.

Run after installing/enabling v0.3. Restart Chrome with --restart (interrupts its UI).
The harness leaves the fixture tabs open and does not read their DOM or other tabs.
"""
from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
import subprocess
from threading import Condition, Thread
from time import monotonic, sleep

DEVICE_PORT = 43765
CHROME = 'com.android.chrome'
PREFIX = '/cem-phase0/'
EVENT = re.compile(r'phase=0;event=tab_lifecycle;kind=(fixture_document|navigation_finished|tab_shown);fixture=([ab]);stage=(initial|reload);tab=(\d+);contents=(\d+)$')


def main() -> None:
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('serial')
    cli.add_argument('--restart', action='store_true')
    cli.add_argument('--switch', action='store_true', help='try the standard previous-tab keyboard shortcut')
    args = cli.parse_args()
    if not re.fullmatch(r'[\w.:\[\]-]+', args.serial):
        cli.error('invalid device selector')
    counts = {'a': 0, 'b': 0}
    requests = Condition()

    def adb(*parts: str) -> str:
        return subprocess.check_output(['adb', '-s', args.serial, *parts], text=True, encoding='utf-8', errors='replace', timeout=30)

    def pid() -> str:
        try:
            value = adb('shell', 'pidof', CHROME).strip()
        except subprocess.CalledProcessError as exc:
            if exc.returncode == 1:
                return ''
            raise
        if not value.isdecimal():
            raise RuntimeError('Expected a unique Chrome browser PID')
        return value

    class Fixture(BaseHTTPRequestHandler):
        def log_message(self, *_args: object) -> None:
            pass

        def do_GET(self) -> None:
            fixture = self.path.removeprefix(PREFIX)
            if not self.path.startswith(PREFIX) or fixture not in counts:
                self.send_error(404)
                return
            with requests:
                counts[fixture] += 1
                first = counts[fixture] == 1
                requests.notify_all()
            name = 'B1' if fixture == 'b' else ('A1' if first else 'A2')
            reload_once = '<script>setTimeout(() => location.reload(), 2800)</script>' if name == 'A1' else ''
            body = f'<!doctype html><meta charset=utf-8><title>CEM Phase 0 {name} [2c8a]</title><h1>Local CEM fixture {name}</h1>{reload_once}'.encode()
            self.send_response(200)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.send_header('Cache-Control', 'no-store')
            self.end_headers()
            self.wfile.write(body)

    def open_fixture(fixture: str) -> None:
        url = f'http://127.0.0.1:{DEVICE_PORT}{PREFIX}{fixture}'
        result = adb('shell', 'am', 'start', '-W', '-a', 'android.intent.action.VIEW', '-d', url,
                     '--ez', 'create_new_tab', 'true', '-p', CHROME)
        if 'Status: ok' not in result:
            raise RuntimeError(f'Could not launch fixture {fixture}')

    def wait_requests(fixture: str, minimum: int) -> None:
        with requests:
            if not requests.wait_for(lambda: counts[fixture] >= minimum, timeout=16):
                raise RuntimeError(f'Fixture {fixture} received {counts[fixture]}/{minimum} expected HTTP requests; check that the device is awake and unlocked')

    def probe_log(browser_pid: str) -> tuple[list[dict], bool]:
        output = adb('logcat', '-d', f'--pid={browser_pid}', '-v', 'brief', '-s', 'LSPosedFramework:I', 'CEMProbe:I')
        events = []
        for line in output.splitlines():
            match = EVENT.search(line)
            if match:
                kind, fixture, stage, tab, contents = match.groups()
                events.append(dict(kind=kind, fixture=fixture, stage=stage, tab=int(tab), contents=int(contents)))
        return events, 'probe=lifecycle_v3' in output and 'event=lifecycle_probe;result=armed' in output

    def wait_log(browser_pid: str, predicate, timeout: float = 5) -> list[dict]:
        deadline = monotonic() + timeout
        while True:
            events, armed = probe_log(browser_pid)
            if not armed:
                raise RuntimeError('The v0.3 lifecycle probe did not arm on the current process')
            if predicate(events) or monotonic() >= deadline:
                return events
            sleep(0.25)  # Harness only, nothing polls inside Chrome.

    policy = adb('shell', 'dumpsys', 'window', 'policy')
    if re.search(r'(?m)^\s*inputRestricted=true\s*$', policy):
        raise SystemExit('Unlock the device before running the Chrome lifecycle fixture')

    with ThreadingHTTPServer(('127.0.0.1', 0), Fixture) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        mapped = False
        try:
            adb('reverse', '--no-rebind', f'tcp:{DEVICE_PORT}', f'tcp:{server.server_port}')
            mapped = True
            old = pid()
            if args.restart:
                adb('shell', 'am', 'force-stop', CHROME)
            open_fixture('a')
            wait_requests('a', 2)
            browser_pid = pid()
            if not browser_pid or (args.restart and old == browser_pid):
                raise RuntimeError('Expected a new Chrome process')
            wait_log(browser_pid, lambda ev: any(e['fixture'] == 'a' and e['stage'] == 'reload' for e in ev))
            open_fixture('b')
            wait_requests('b', 1)
            events = wait_log(browser_pid, lambda ev: any(e['fixture'] == 'b' and e['kind'] == 'fixture_document' for e in ev))
            first_b = next((i for i, e in enumerate(events) if e['fixture'] == 'b' and e['kind'] == 'fixture_document'), None)
            if args.switch and first_b is not None:
                adb('shell', 'input', 'keycombination', '-t', '100', 'KEYCODE_CTRL_LEFT', 'KEYCODE_SHIFT_LEFT', 'KEYCODE_TAB')
                events = wait_log(browser_pid, lambda ev: any(e['fixture'] == 'a' and e['kind'] == 'tab_shown' for e in ev[first_b + 1:]), timeout=4)
            if browser_pid != pid():
                raise RuntimeError('Chrome process changed during the test')

            def docs(fixture: str, stage: str) -> set[tuple[int, int]]:
                return {(e['tab'], e['contents']) for e in events if (e['kind'], e['fixture'], e['stage']) == ('fixture_document', fixture, stage)}

            first, reloaded, second = docs('a', 'initial'), docs('a', 'reload'), docs('b', 'initial')
            same_instance = first & reloaded
            known_a = {tab for tab, _ in same_instance}
            known_b = {tab for tab, _ in second}
            returned_to_a = first_b is not None and any(e['kind'] == 'tab_shown' and e['fixture'] == 'a' and e['tab'] in known_a for e in events[first_b + 1:])
            nav_a = sum(e['kind'] == 'navigation_finished' and (e['tab'], e['contents']) in same_instance for e in events)
            print(json.dumps({
                'requests': counts,
                'reload_reused_tab_and_contents': bool(same_instance),
                'distinct_tab_instances': bool(known_a and known_b and known_a.isdisjoint(known_b)),
                'switched_back_to_a': bool(returned_to_a) if args.switch else None,
                'primary_frame_navigation_finished_for_a': nav_a,
                'events': events,
            }, indent=2))
            if not (same_instance and known_b and known_a.isdisjoint(known_b) and nav_a):
                raise RuntimeError('Core fixture lifecycle observations did not pass')
        finally:
            try:
                if mapped:
                    adb('reverse', '--remove', f'tcp:{DEVICE_PORT}')
            finally:
                server.shutdown()
                thread.join()


if __name__ == '__main__':
    main()
