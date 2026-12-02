import os
import subprocess
import sys
import tempfile
import unittest

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SCRIPT = os.path.join(ROOT, "expense_report.py")


def run(content=None, path=None):
    tmp = None
    if content is not None:
        fd, tmp = tempfile.mkstemp(suffix=".csv")
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as f:
            f.write(content)
        path = tmp
    try:
        return subprocess.run(
            [sys.executable, "-X", "utf8", SCRIPT, path],
            capture_output=True, encoding="utf-8",
        )
    finally:
        if tmp:
            os.remove(tmp)


class ReportTests(unittest.TestCase):
    def test_example(self):
        r = run(path=os.path.join(ROOT, "example.csv"))
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "Книги: 10.30\nТранспорт: 2.50\nИтого: 12.80\n")
        self.assertEqual(r.stderr, "")

    def test_grouping_and_order(self):
        r = run("category,amount\nб,1\nа,2\nб,3\nВ,1\n")
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "а: 2.00\nб: 4.00\nВ: 1.00\nИтого: 7.00\n")

    def test_huge_precision(self):
        n = "9" * 100
        r = run("category,amount\nx,%s.01\n" % n)
        self.assertEqual(r.stdout, "x: %s.01\nИтого: %s.01\n" % (n, n))

    def test_unclosed_quote(self):
        self.assertFails(run('category,amount\na,"1.00'))

    def test_precision(self):
        r = run("category,amount\nx,0.10\nx,0.20\ny,0.1\n")
        self.assertEqual(r.stdout, "x: 0.30\ny: 0.10\nИтого: 0.40\n")

    def test_integer_amount(self):
        r = run("category,amount\nx,5\n")
        self.assertEqual(r.stdout, "x: 5.00\nИтого: 5.00\n")

    def test_header_only(self):
        r = run("category,amount\n")
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "Итого: 0.00\n")

    def assertFails(self, r):
        self.assertNotEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertTrue(r.stderr.strip())

    def test_empty_category(self):
        self.assertFails(run("category,amount\n ,1.00\n"))

    def test_negative(self):
        r = run("category,amount\na,-1.00\n")
        self.assertFails(r)
        self.assertIn("отрицательная", r.stderr)

    def test_invalid_amounts(self):
        for bad in ["abc", "1.234", "1,5", "", "1e3", ".5", "1.", "+1"]:
            with self.subTest(bad=bad):
                self.assertFails(run(f'category,amount\na,"{bad}"\n'))

    def test_error_after_valid_row(self):
        self.assertFails(run("category,amount\na,1.00\nb,oops\n"))

    def test_bad_header(self):
        self.assertFails(run("name,sum\na,1\n"))

    def test_wrong_columns(self):
        self.assertFails(run("category,amount\na,1,2\n"))

    def test_missing_file(self):
        self.assertFails(run(path=os.path.join(ROOT, "no_such_file.csv")))


if __name__ == "__main__":
    unittest.main()
