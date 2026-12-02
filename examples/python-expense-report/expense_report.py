"""Консольная утилита «Отчёт по расходам»: суммирует расходы по категориям из CSV."""
import csv
import re
import sys
from decimal import Decimal, localcontext, MAX_PREC, MAX_EMAX, MIN_EMIN

AMOUNT_RE = re.compile(r"\d+(\.\d{1,2})?")
NEGATIVE_RE = re.compile(r"-\s*\d+(\.\d+)?")


class ReportError(Exception):
    pass


def parse_amount(text, line_no):
    text = text.strip()
    if NEGATIVE_RE.fullmatch(text):
        raise ReportError(f"строка {line_no}: отрицательная сумма {text!r}")
    if not AMOUNT_RE.fullmatch(text):
        raise ReportError(f"строка {line_no}: некорректная сумма {text!r}")
    return Decimal(text)


def _sort_key(name):
    """Алфавитный порядок без учёта регистра; «ё» идёт после «е»."""
    return name.casefold().replace("ё", "е\U0010ffff"), name


def build_report(path):
    """Возвращает (список (категория, сумма) по алфавиту, общий итог)."""
    try:
        with open(path, encoding="utf-8-sig", newline="") as f:
            reader = csv.reader(f, strict=True)
            header = next(reader, None)
            if header is None or [h.strip() for h in header] != ["category", "amount"]:
                raise ReportError("ожидался заголовок 'category,amount'")
            totals = {}
            for row in reader:
                line_no = reader.line_num
                if not row:
                    continue
                if len(row) != 2:
                    raise ReportError(f"строка {line_no}: ожидалось 2 столбца, получено {len(row)}")
                category = row[0].strip()
                if not category:
                    raise ReportError(f"строка {line_no}: пустая категория")
                amount = parse_amount(row[1], line_no)
                with localcontext() as ctx:
                    ctx.prec = MAX_PREC
                    ctx.Emax = MAX_EMAX
                    ctx.Emin = MIN_EMIN
                    totals[category] = totals.get(category, Decimal(0)) + amount
    except (OSError, UnicodeDecodeError, csv.Error) as e:
        raise ReportError(f"не удалось прочитать файл {path!r}: {e}")
    with localcontext() as ctx:
        ctx.prec = MAX_PREC
        ctx.Emax = MAX_EMAX
        ctx.Emin = MIN_EMIN
        grand = sum(totals.values(), Decimal(0))
    return sorted(totals.items(), key=lambda kv: _sort_key(kv[0])), grand


def format_report(items, grand):
    lines = [f"{c}: {a:.2f}" for c, a in items]
    lines.append(f"Итого: {grand:.2f}")
    return "\n".join(lines) + "\n"


def main(argv=None):
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        print("Использование: python expense_report.py <файл.csv>", file=sys.stderr)
        return 2
    try:
        items, grand = build_report(argv[0])
    except ReportError as e:
        print(f"Ошибка: {e}", file=sys.stderr)
        return 1
    out = format_report(items, grand)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    sys.stdout.write(out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
