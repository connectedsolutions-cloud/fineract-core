import copy
import unittest
from decimal import Decimal
from arissto_sync.loans import _net_terminal_interest_offset

class TerminalOffsetTests(unittest.TestCase):
    def setUp(self):
        self.rows = [
            {"number":1,"due_date":"2026-11-09","principal":"8.64","interest":"0.35","other":"0.00"},
            {"number":2,"due_date":"2026-11-10","principal":"8.70","interest":"0.29","other":"0.00"},
            {"number":3,"due_date":"2026-11-11","principal":"8.76","interest":"0.23","other":"0.00"},
            {"number":4,"due_date":"2026-11-12","principal":"8.82","interest":"0.17","other":"0.00"},
            {"number":5,"due_date":"2026-11-09","principal":"15.46","interest":"-0.32","other":"0.00"}]

    def test_nets_only_within_one_day_and_preserves_every_component(self):
        before=copy.deepcopy(self.rows)
        result,proof=_net_terminal_interest_offset(self.rows)
        self.assertEqual(self.rows,before)
        self.assertEqual(result[0]["principal"],"24.10")
        self.assertEqual(result[0]["interest"],"0.03")
        for field in ("principal","interest","other"):
            self.assertEqual(sum(Decimal(r[field]) for r in before),sum(Decimal(r[field]) for r in result))
        self.assertEqual(proof["source_installments"],[1,5])
        self.assertEqual(result[1:],before[1:-1])

    def test_ambiguous_negative_or_different_day_offsets_are_not_admitted(self):
        for changes in ({"due_date":"2026-11-08"},{"interest":"-0.36"},{"other":"1.00"},
                        {"principal":"-1.00"},{"interest":"0.00"}):
            rows=copy.deepcopy(self.rows);rows[-1].update(changes)
            with self.subTest(changes=changes):self.assertIsNone(_net_terminal_interest_offset(rows))
        rows=copy.deepcopy(self.rows);rows[1]["due_date"]=rows[0]["due_date"]
        self.assertIsNone(_net_terminal_interest_offset(rows))
