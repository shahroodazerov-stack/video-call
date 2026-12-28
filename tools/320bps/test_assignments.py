"""Regression: the combined APK still has every fixed and holdout assignment."""
import unittest
from assignments import assignments
from link import CONTRACT


class FullAssignmentTest(unittest.TestCase):
    def test_all_assignments(self):
        plan = assignments('full')
        self.assertEqual(len(plan), 11)
        for role in (0, 1):
            warm = [row for row in plan if 'kind' not in row and row['role'] == role]
            self.assertEqual([row['rotation'] for row in warm], list(range(role * 4, role * 4 + 4)))
            self.assertEqual([row['seed'] for row in warm], [*CONTRACT['fixed_seeds'], 0])
        self.assertEqual([row['role'] for row in plan if row.get('kind') == 'cold'], [0, 1])
        self.assertEqual([row['role'] for row in plan if row.get('kind') == 'backlog'], [0])

    def test_stall_diagnostic(self):
        full = assignments('full')
        self.assertEqual(assignments('stall-diagnostic'), [full[2], full[4]])
        self.assertEqual(assignments('progress-diagnostic'), [full[1], full[4], full[-1]])
