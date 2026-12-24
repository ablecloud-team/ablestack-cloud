# SPDX-License-Identifier: Apache-2.0
import unittest
from unittest.mock import patch
import mold_host_clock as clock


class ClockPolicy(unittest.TestCase):
    def test_no_writes_for_inactive_modes(self):
        for mode in ('observe', 'off', '', None):
            for drift in (-2000, 2000):
                self.assertNotEqual(clock.decision(mode, drift, 1), 'correct')

    def test_guards(self):
        for drift, delay, result in ((2000, 11, 'high-rtt'), (-10, 2, 'in-sync'),
                                     (-3001, .5, 'unsafe-step'), (100, 1, 'in-sync'),
                                     (-2000, 1, 'correct'), (2000, .8, 'correct')):
            self.assertEqual(clock.decision('windows-step', drift, delay), result)

    @patch('mold_host_clock.subprocess.check_output')
    def test_bad_reference(self, tracking):
        for leap, age, drift in [('Not synchronised', 10, 0), ('Normal', 5000, 0), ('Normal', 1, .1)]:
            tracking.return_value = f'0,host,2,{clock.time.time()-age},{drift},0,{leap}'
            self.assertFalse(clock.healthy())
