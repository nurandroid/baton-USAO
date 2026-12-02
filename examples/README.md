# Примеры: два прототипа, созданных БАТОН

Оба прототипа получены живыми прогонами на Windows через обычную точку входа (`baton.Main <файл-ТЗ> <новая-папка>`), без ручной передачи материалов между агентами. Оба прогона завершились `PASS` на одной версии БАТОН.

| Прототип | Прогон (доказательства) | Исправлений | Отпечаток прототипа (SHA-256) |
| --- | --- | --- | --- |
| [`java-delivery-date`](java-delivery-date) — «Дата доставки», Java 25 + Maven | [`java-delivery-date-run`](java-delivery-date-run) | 2 из 2 | `2702a0845531c53086a0c389a87fe3627fdad1b88a17be8509e6b4d3d85f7a8e` |
| [`python-expense-report`](python-expense-report) — «Отчёт по расходам», Python | [`python-expense-report-run`](python-expense-report-run) | 1 из 2 | `ba1242d42887cf66c59332011aaa1e4440330bb019face233a817e7cb8624ab6` |

Отпечаток — SHA-256 дерева файлов прототипа без каталогов сборки (`target`, `__pycache__`, `.pytest_cache`). Папки прототипов в этом каталоге совпадают с проверенными версиями.

Запуск каждого — в его `README.md`. Кратко:

```powershell
cd examples\java-delivery-date
.\mvnw.cmd verify
java -jar target\delivery-date.jar 2026-12-04 2
```

```powershell
cd examples\python-expense-report
python expense_report.py example.csv
```

## Что лежит в папках `*-run`

`plan.txt` — утверждённый план и команды проверок; `checks.txt` — результат каждой команды в каждом цикле; `reviews/review-cycle-NN.txt` — вердикт и все замечания каждого ревью с номером цикла, SHA-256 ТЗ и отпечатком проверенной версии; `review.txt` — итоговое ревью; `report.txt` — итог; `console.txt` и `terminal-recording.txt` — запись терминала прогона (одно и то же содержимое). Исходные ТЗ: [`java-delivery-date-spec.md`](java-delivery-date-spec.md), [`python-expense-report-spec.md`](python-expense-report-spec.md).

Из записей удалено имя пользователя Windows (`C:\Users\<user>`). Единственный символ NUL в тексте замечания ревьюера заменён на `\u0000`: ревьюер сам выдал его в ответе вместо `\`.
