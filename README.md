# BATON

**English** | [Русский](README.ru.md)

BATON (MVP v0.1) takes a specification written in Russian, shows a plan, waits for the owner's approval, and then drives the task to a verified prototype, or stops and states the reason. Codex CLI plans and reviews; Claude Code implements and fixes. It works only through existing subscriptions; API keys are not used.

## Requirements

- Windows, Java 25.
- Codex CLI and Claude Code CLI, signed in through subscriptions (ChatGPT and claude.ai). Paid continuation after a subscription is exhausted must be turned off.
- The environment must not contain `OPENAI_API_KEY`, `CODEX_API_KEY`, `ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN`: if any is set, BATON stops before the first CLI call.

## Build

```powershell
.\mvnw.cmd verify
```

Run it in PowerShell from the project root; `JAVA_HOME` must point to JDK 25.

The build produces `target\baton-0.1.0-SNAPSHOT.jar`. Tests run against stub CLIs and do not spend any subscription.

## Role settings

Models and reasoning levels of the roles are set in `%USERPROFILE%\.baton\settings.json` or in the file named by the `BATON_SETTINGS` variable. Example: [docs/baton-settings.example.json](docs/baton-settings.example.json).

Optional variables: `BATON_CODEX` and `BATON_CLAUDE` are paths to the CLIs; `BATON_CALL_TIMEOUT_MINUTES` is the timeout of one call (default 30).

## Run

```powershell
java -cp "target\baton-0.1.0-SNAPSHOT.jar" baton.Main "C:\work\spec.md" "C:\work\my-prototype"
```

Replace `C:\work\spec.md` with the path to your specification file and `C:\work\my-prototype` with the path to a new or empty prototype folder. Keep paths containing spaces in quotes.

- The specification is a UTF-8 text file. The prototype folder must be new or empty and located outside any Git repository.
- BATON shows the plan and the commands of the mandatory checks and asks for approval. The prompt is in Russian («Утвердить план? (да/нет)»); answer `да` to approve.
- Cancel with **Ctrl+C**: BATON stops the process tree of the current call. If the stop is not confirmed, it keeps the lock file `%USERPROFILE%\.baton\run.lock`, prints its path, and refuses to start a new run until you delete the file manually.
- Only one run at a time.

## How to write a specification

A specification is a Markdown file in UTF-8, about one page, written in Russian. Describe the program's behavior: what it does, what data it takes, what it outputs on concrete "input → output" examples, and which errors and edge cases must be handled. Name the stack if needed. Samples: [Java and Maven](examples/java-delivery-date-spec.md), [Python](examples/python-expense-report-spec.md).

## What tasks it suits

A small self-contained application whose result can be verified by a command, for example tests or output comparison: a loan calculator, a report from CSV, log analysis, an IBAN validator, a converter.

Not suitable: tasks judged only by eye (page appearance, games), tasks involving keys, servers or deployment, and changes to an existing project.

## How to use the result

A prototype with tests can be embedded into another project as a separate component. To simplify integration, state in the specification the language, class, method, package and, if it matters for your project, a requirement of no external dependencies.

## Results and evidence

The prototype is created in the given folder. Next to it, in a folder named after the prototype folder with the suffix `.baton` (subfolder `run-` plus the start time; for the example above, `C:\work\my-prototype.baton\run-...`), the run evidence is saved:

| File | Contents |
| --- | --- |
| `plan.txt` | the approved plan and check commands |
| `checks.txt` | result of every command in every cycle (code, stdout, stderr) |
| `reviews\review-cycle-NN.txt` | verdict and all findings of review cycle NN, SHA-256 of the specification, fingerprint of the reviewed prototype |
| `review.txt` | final review |
| `fingerprint.txt` | SHA-256 fingerprint of the verified prototype tree |
| `report.txt` | run summary |
| `cli-NN-<stage>-<role>.stdout.txt`, `.stderr.txt`, `cli-failures.txt` | full CLI output of a failed call (only on failure) |

A run ends with `PASS` only after the mandatory checks pass and the review is positive. At most two fixes per run.

## Limitations and accepted risks

- **Executor permissions.** Claude Code runs in `bypassPermissions` mode; otherwise writes to hidden folders such as `.mvn` are rejected. Configured denials: direct `git` commands (`Bash` and `PowerShell`, including arguments before the subcommand) and writes by the `Edit` and `Write` tools to any `.git` folder (root, nested, or by absolute path). The `.git` write denial was checked with one live call.
- **Writes outside the prototype folder.** The executor can write anywhere the Windows user can; there is no sandbox limited to the prototype folder. The risk is accepted.
- **Git denial bypass through a script.** The denials apply to commands and editing tools, not to code the executor runs itself (a script that calls Git). The risk is accepted.
- **Review history.** Only the presence of each cycle's `reviews\review-cycle-NN.txt` file is checked, not its contents: emptying or replacing the file by an external process is not detected.
- **Output completeness on an unconfirmed stop.** If a child of a CLI process keeps a stream open, the saved output snapshot may be incomplete and carry no mark saying so; the run lock stays in place.
- **Excluded `target`.** The root `target` folder is excluded from the copy and the fingerprint; if it is a Windows junction, this is not detected.
- **Absolute tool path.** The environment check accepts an absolute path to an executable, including a Microsoft Store alias; a link to a missing `.exe` may pass the preliminary check, and Python is not probed when given by absolute path.
- **Java version.** The plan does not compare the Java version with the specification; JDK 25 must be first in `PATH`.

## Examples

Two prototypes created by BATON in live runs (Java + Maven and Python), their evidence, and terminal recordings are in [examples](examples/README.md).

## License

[MIT](LICENSE)
