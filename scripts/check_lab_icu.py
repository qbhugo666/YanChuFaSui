"""Check the actual Kotlin reply patterns with Windows ICU, independent of the JDK."""

import ctypes as c
import json
import re
import unittest
from pathlib import Path


class LabIcuTest(unittest.TestCase):
    def test_android_reply_syntax(self):
        path = Path(__file__).resolve().parents[1] / "app/src/main/java/com/voicecontrol/app/LabVisual.kt"
        patterns = re.findall(r'val (?:shape|reversed)\b.*?Regex\("""(.*?)"""\)', path.read_text("utf-8"))
        self.assertEqual(len(patterns), 2, "Check both field orders in LabVisual.parse")

        icu = c.CDLL("icu.dll")
        integer, pointer = c.c_int32, c.c_void_p
        error = integer()
        status = c.byref(error)
        icu.uregex_open.argtypes = [c.c_wchar_p, integer, c.c_uint32, pointer, c.POINTER(integer)]
        icu.uregex_open.restype = pointer
        icu.uregex_close.argtypes = [pointer]
        icu.uregex_close.restype = None
        icu.uregex_setText.argtypes = [pointer, c.c_wchar_p, integer, c.POINTER(integer)]
        icu.uregex_setText.restype = None
        icu.uregex_matches.argtypes = [pointer, integer, c.POINTER(integer)]
        icu.uregex_matches.restype = c.c_int8

        handles = []
        for pattern in patterns:
            handle = icu.uregex_open(pattern, -1, 0, None, status)
            self.assertTrue(handle and error.value <= 0, f"ICU error {error.value}: {pattern}")
            self.addCleanup(icu.uregex_close, handle)
            handles.append(handle)

        def check(text, expected):
            buf = c.create_unicode_buffer(text)
            matches = 0
            for handle in handles:
                icu.uregex_setText(handle, buf, -1, status)
                matches += icu.uregex_matches(handle, 0, status)
                self.assertLessEqual(error.value, 0)
            self.assertEqual(matches, expected, text)

        for action in ("tap", "drag", "swipe", "wait", "done", "stop"):
            points = {"tap": [1, 2], "drag": [1, 2, 70, 80], "swipe": [1, 2, 70, 80]}.get(action, [])
            for value in (dict(action=action, points=points), dict(points=points, action=action)):
                check(json.dumps(value), 1)
                check(json.dumps(value, separators=(",", ":")), 1)
        valid = '{"action":"tap","points":[1,2]}'
        for bad in (valid[:-1], valid.replace("]", ""), valid + "x", valid.replace("tap", "send"),
                    valid.replace("1,", "-1,"), valid.replace("1,", '"1",'), valid.replace("{", '{"action":"tap",')):
            check(bad, 0)

    def test_phone_function_arguments(self):
        src = Path(__file__).resolve().parents[1] / "app/src/main/java/com/voicecontrol/app/LabTools.kt"
        code = src.read_text(encoding="utf-8")
        pattern = re.search(r'val shape = Regex\("""(.+)"""\)', code)[1]
        for name in ("ARG", "ID"):
            value = re.search(r'val ' + name + r' = """(.+)"""', code)[1]
            pattern = pattern.replace("$" + name, value)
        icu = c.CDLL("icu.dll")
        status = c.c_int32()
        icu.uregex_open.restype = c.c_void_p
        handle = c.c_void_p(icu.uregex_open(pattern, -1, 0, None, c.byref(status)))
        self.assertTrue(handle and status.value <= 0, (status.value, pattern))
        self.addCleanup(icu.uregex_close, handle)
        for value, ok in [('{"action":"go_back"}',1), ('{"action":"slider_down","arg":"6"}',1),
                          ('{"arg":"设置","action":"navigate"}',1), ('{"action":"go_back","action":"go_home"}',0),
                          ('{"action":"tap","arg":"12"',0), ('{"action":"show_labels"}x',0)]:
            buf = c.create_unicode_buffer(value)
            icu.uregex_setText(handle,buf,-1,c.byref(status))
            self.assertEqual(icu.uregex_matches(handle,0,c.byref(status)),ok,value)
            self.assertLessEqual(status.value,0)


if __name__ == "__main__":
    unittest.main()
