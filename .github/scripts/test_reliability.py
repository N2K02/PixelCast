import unittest
import struct
from unittest.mock import patch
from reliability import assert_quit
from reliability import parse_pss, parse_start, validate_layout, service_records


class ReliabilityTests(unittest.TestCase):
    def test_startup_measures_report_missing(self):
        self.assertEqual(parse_start("TotalTime: 123\nWaitTime: 150\n"), {"TotalTime": 123, "WaitTime": 150})
        self.assertEqual(parse_start("Warning"), {"TotalTime": None, "WaitTime": None})
        self.assertEqual(parse_pss("TOTAL PSS: 12,345"), 12345)
        self.assertEqual(parse_pss(" TOTAL 999 3 4"), 999)
        self.assertIsNone(parse_pss("not running"))

    def test_layout_requires_visible_app_labels(self):
        png = b"\x89PNG\r\n\x1a\n" + b"\x00" * 8 + struct.pack(">II", 100, 200)
        xml = '<hierarchy><node package="app" text="Home" bounds="[0,0][100,40]"/></hierarchy>'
        self.assertEqual(validate_layout(xml, png, "app", ["Home"]), (100, 200))
        with self.assertRaises(AssertionError):
            validate_layout(xml, png, "other", ["Home"])
        with self.assertRaises(AssertionError):
            validate_layout(xml.replace("100,40", "101,40"), png, "app", ["Home"])

    def test_title_aligned_once_excludes_bottom_navigation(self):
        png = b"\x89PNG\r\n\x1a\n" + b"\x00" * 8 + struct.pack(">II", 100, 200)
        xml = ('<hierarchy><node package="app" text="Home" bounds="[0,0][40,20]"/>'
               '<node package="app" text="Radio" bounds="[60,0][100,20]"/>'
               '<node package="app" text="Home" bounds="[0,170][40,190]"/></hierarchy>')
        validate_layout(xml, png, "app", ["Home"], ("Home", "Radio"))
        with self.assertRaises(AssertionError):
            validate_layout(xml.replace("[60,0][100,20]", "[0,30][40,50]"), png, "app", ["Home"], ("Home", "Radio"))

    def test_services_do_not_match_os_managed_listener_or_intent(self):
        value = "ServiceRecord{1 app/.PlaybackService}\nServiceRecord{2 app/.Listener}\nintent={cmp=app/.Other}"
        self.assertEqual(service_records(lambda _: value, "app", ("PlaybackService", "Other")),
                         ["ServiceRecord{1 app/.PlaybackService}"])

    def test_quit_rejects_late_restart(self):
        checks = 0
        def shell(command, **kwargs):
            nonlocal checks
            if "dumpsys window" in command:
                return ""
            checks += 1
            return "" if checks == 1 else "ServiceRecord{1 app/.PlaybackService}"
        with patch("reliability.time.sleep"):
            with self.assertRaisesRegex(AssertionError, "did not stay stopped"):
                assert_quit(shell, "app", ("PlaybackService",))
