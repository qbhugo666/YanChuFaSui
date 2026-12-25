"""The default level and the high level have different per-phrase baselines."""
import hashlib
import json
import unittest

from check_speech_regression import HERE, compare


class PerLevelTest(unittest.TestCase):
    def test_all_groups_have_an_independent_default_baseline(self):
        specs = json.loads((HERE / "speech_baseline.json").read_text(encoding="utf8"))
        self.assertTrue(specs)
        for group, spec in specs.items():
            with self.subTest(group=group):
                for baseline in (spec, spec["level5"]):
                    excluded = [(w, int(db)) for db, words in baseline["missed"].items() for w in words]
                    excluded.extend((w, db) for w, db, _ in baseline["wrong"])
                    self.assertEqual(len(excluded), len(set(excluded)))
                    self.assertTrue(all(db in spec["db"] for _, db in excluded))
                    self.assertLessEqual(len(excluded), spec["cases"])

    def test_unchanged_total_cannot_conceal_a_different_lost_command(self):
        rows = [("a", "left", -48, "", "-"), ("b", "right", -48, "", "right")]
        spec = dict(cases=2, spec=hashlib.sha256(b"a\tleft\t-48\nb\tright\t-48").hexdigest(),
                    missed={"-48": ["a"]}, wrong=[], level5=dict(missed={"-48": ["b"]}, wrong=[]))
        self.assertFalse(compare(spec, rows, 8)[1])
        self.assertEqual(compare(spec, rows, 5)[1], [("a", -48, "left", "left", "-")])
        with self.assertRaises(ValueError):
            compare(spec, rows[:1], 5)


if __name__ == "__main__":
    unittest.main()
