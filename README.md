# BATON

**English** | [Русский](README.ru.md)

BATON (MVP v0.1) takes a specification written in Russian, shows a plan, waits for the owner's approval, and then drives the task to a verified prototype, or stops and states the reason. Codex CLI plans and reviews; Claude Code implements and fixes. It works only through existing subscriptions; API keys are not used.

## Requirements

- Windows, Java 25.
- Codex CLI and Claude Code CLI, signed in through subscriptions (ChatGPT and claude.ai). Paid continuation after a subscription is exhausted must be turned off.
- The environment must not contain `OPENAI_API_KEY`, `CODEX_API_KEY`, `ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN`: if any is set, BATON stops before the first CLI call.

MVP v0.1 supports Windows. Running on macOS, Linux, or in Linux containers is outside the scope of this release.

## Build

Open PowerShell in the folder that contains `mvnw.cmd` and check that the commands below are available. The first command should report Java 25. Set `JAVA_HOME` to your JDK 25 folder before building.

```powershell
java -version
codex --version
claude --version
.\mvnw.cmd verify
```

After `BUILD SUCCESS`, the program is in `target\baton-0.1.0-SNAPSHOT.jar`. Building and testing do not use your subscription quota.

## Role settings

Copy the [sample settings](docs/baton-settings.example.json) to `%USERPROFILE%\.baton\settings.json`. Run these commands from the project root. They preserve your existing file if you already have one.

```powershell
$settingsDir = Join-Path $env:USERPROFILE '.baton'
$settings = Join-Path $settingsDir 'settings.json'
New-Item -ItemType Directory -Force -Path $settingsDir | Out-Null
if (-not (Test-Path -LiteralPath $settings)) {
    Copy-Item -LiteralPath '.\docs\baton-settings.example.json' -Destination $settings
}
```

Enter a model available through your subscriptions and a reasoning level for each role. The architect plans, the executor writes code, and the reviewer checks the result. If you keep your settings elsewhere, set `BATON_SETTINGS` to the file path.

Optional variables: `BATON_CODEX` and `BATON_CLAUDE` are paths to the CLIs; `BATON_CALL_TIMEOUT_MINUTES` is the timeout of one call (default 30).

## First run

For a first run, use the bundled [delivery date calculator specification](examples/java-delivery-date-spec.md). After building, run this command from the project root.

```powershell
java -cp "target\baton-0.1.0-SNAPSHOT.jar" baton.Main ".\examples\java-delivery-date-spec.md" "$env:USERPROFILE\baton-first-prototype"
```

The last two arguments are the specification file and the folder for the result. Replace the specification path for your own task. Choose a new or empty destination outside any Git repository for each run. Keep the quotes around the paths.

1. Check the proposed plan and test commands. At «Утвердить план? (да/нет)», enter `да` (yes) to start. If the plan needs changes, enter `нет` (no) and update your specification before starting a new run.
2. Wait for the result. `PASS` means the commands in the plan passed and the reviewer approved the result. Open the README in the prototype folder and follow its instructions to run the prototype. If BATON stops, read the reason in the terminal.

Press **Ctrl+C** to cancel. If BATON leaves the lock file `%USERPROFILE%\.baton\run.lock`, first make sure the processes from that run have stopped. Then remove the lock to start again. BATON allows one run at a time.

## How to write a specification

A specification is a Markdown file in UTF-8, about one page, written in Russian. Describe the program's behavior: what it does, what data it takes, what it outputs on concrete "input → output" examples, and which errors and edge cases must be handled. Name the stack if needed. Samples: [Java and Maven](examples/java-delivery-date-spec.md), [Python](examples/python-expense-report-spec.md).

## What tasks it suits

A small self-contained application whose result can be verified by a command, for example tests or output comparison: a loan calculator, a report from CSV, log analysis, an IBAN validator, a converter.

Not suitable: tasks judged only by eye (page appearance, games), tasks involving keys, servers or deployment, and changes to an existing project.

## How to use the result

A prototype with tests can be embedded into another project as a separate component. To simplify integration, state in the specification the language, class, method, package and, if it matters for your project, a requirement of no external dependencies.

## Results and evidence

BATON creates the prototype in the destination folder. Its logs are next to it in a folder with the `.baton` suffix. For the example above, look in `%USERPROFILE%\baton-first-prototype.baton\run-...`. Start with `report.txt` for the outcome and `checks.txt` for the commands that actually ran.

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
