#!/usr/bin/env python3
"""Exercise the acceptance origin on loopback; Python requests are not Chrome evidence."""

import http.client
from pathlib import Path
import runpy
import threading
import unittest

probe = runpy.run_path(str(Path(__file__).with_name("dnr-http-acceptance.py")))


class DnrAcceptanceOriginTest(unittest.TestCase):
    def setUp(self):
        self.run_state = probe["Run"]()
        self.server = probe["make_server"](self.run_state)
        self.server_thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.01})
        self.server_thread.start()
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server_thread.join, 5)
        self.addCleanup(self.server.shutdown)

    def request(self, phase, event="page", method="GET"):
        return self.http(method, self.run_state.path(phase, event))

    def http(self, method, path):
        client = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=3)
        try:
            client.request(method, path)
            response = client.getresponse()
            self.assertEqual("no-store", response.getheader("Cache-Control"))
            return response.status, response.read()
        finally:
            client.close()

    def round(self, phase, *, candidate=True, control=True):
        status, page = self.request(phase)
        self.assertEqual(200, status)
        self.assertIn(b"const expectedBlock = true;" if phase == "enabled" else b"const expectedBlock = false;", page)
        for event in ("candidate", "control", "done"):
            self.assertIn(self.run_state.path(phase, event).encode(), page)
        if candidate:
            self.assertEqual(204, self.request(phase, "candidate")[0])
        if control:
            self.assertEqual(204, self.request(phase, "control")[0])
        self.assertEqual(204, self.request(phase, "done", "POST")[0])

    def test_requires_real_positive_controls_and_records_late_candidate(self):
        self.round("baseline")
        self.round("enabled", candidate=False)
        self.round("disabled")
        report = self.run_state.report()
        self.assertEqual("expected-arrivals", report["verdict"])
        self.assertEqual({"page": 1, "candidate": 0, "control": 1, "done": 1}, report["arrivals"]["enabled"])
        self.assertEqual(204, self.request("enabled", "candidate")[0])
        self.assertEqual("mismatch", self.run_state.report()["verdict"])

    def test_missing_control_cannot_pass_even_if_candidate_is_absent(self):
        self.round("baseline")
        self.round("enabled", candidate=False, control=False)
        self.round("disabled")
        self.assertEqual("incomplete", self.run_state.report()["verdict"])

    def test_requires_disabled_candidate_to_reach_origin(self):
        self.round("baseline")
        self.round("enabled", candidate=False)
        self.round("disabled", candidate=False)
        self.assertEqual("mismatch", self.run_state.report()["verdict"])

    def test_rejects_out_of_order_wrong_token_and_wrong_method(self):
        self.assertEqual(409, self.request("enabled")[0])
        self.assertEqual(409, self.request("baseline", "done", "POST")[0])
        self.assertEqual(404, self.http("GET", "/cem-dnr/page/baseline/wrong-token")[0])
        self.assertEqual(405, self.request("baseline", "done")[0])
        self.assertEqual("incomplete", self.run_state.report()["verdict"])


if __name__ == "__main__":
    unittest.main()
