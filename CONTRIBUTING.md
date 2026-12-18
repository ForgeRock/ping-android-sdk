# Contributing to the Ping Orchestration SDK for Android

Thank you for considering contributing to the Ping Orchestration SDK for Android! We appreciate your time and effort.

This document outlines the guidelines for contributing to this project. Please read it before getting started.

## 1. Setting Up Your Development Environment

### Prerequisites

- A GitHub account with Git installed locally.
- The latest stable version of [Android Studio](https://developer.android.com/studio).
- Android API level 29 or higher.
- A PingOne and Ping AIC tenants or PingAM instance — see the [documentation](https://developer.pingidentity.com/orchsdks) for setup instructions.

### Fork and Clone the Repository

1. **Fork the repository** on GitHub.
2. **Clone your fork** locally:
    ```sh
    git clone https://github.com/YOUR_USERNAME/ping-android-sdk.git
    cd ping-android-sdk
    ```
3. **Open the project** in Android Studio. Gradle will resolve dependencies automatically.
4. **Verify the build** before making any changes:
    ```sh
    ./gradlew clean build
    ```

## 2. Project Structure

The SDK is organised into focused modules. For a full description of each module, see the [Modules](./README.md#modules) section in the README.

## 3. Building and Testing

Before submitting any changes, ensure the project builds and all tests pass.

### Run all unit tests

```sh
./gradlew --rerun-tasks testDebugUnitTestCoverage --stacktrace --no-daemon
```

### Run tests for a specific module

You can target individual modules to speed up your feedback loop. Replace `<module>` with the Gradle path shown in the project structure above (e.g. `:davinci`, `:foundation:oidc`, `:mfa:oath`).

```sh
./gradlew :<module>:testDebugUnitTestCoverage --stacktrace --no-daemon
```

Some common examples:

```sh
# Core orchestration and OIDC
./gradlew :foundation:orchestrate:testDebugUnitTestCoverage --no-daemon
./gradlew :foundation:oidc:testDebugUnitTestCoverage --no-daemon

# DaVinci and Journey
./gradlew :davinci:testDebugUnitTestCoverage --no-daemon
./gradlew :journey:testDebugUnitTestCoverage --no-daemon

# MFA
./gradlew :mfa:oath:testDebugUnitTestCoverage --no-daemon
./gradlew :mfa:push:testDebugUnitTestCoverage --no-daemon
./gradlew :mfa:binding:testDebugUnitTestCoverage --no-daemon

# Protect
./gradlew :protect:testDebugUnitTestCoverage --no-daemon
```

Ensure that all existing tests pass and that you add new tests for any new functionality you introduce.

### Review overall coverage in CI

Every successful **Diff Coverage** job on a pull request appends a **Code coverage** card to its GitHub Actions summary, ahead of the changed-line result. It shows overall line coverage and an expandable per-module table using the `testDebugUnitTest-test-coverage.xml` JaCoCo reports produced by **Build and test**. Overall coverage is weighted by executable lines, not an average of module percentages. Because the Diff Coverage workflow currently runs only for pull requests, branch-push runs do not display this card.

The card covers JVM unit and Robolectric tests only; emulator instrumented tests and BrowserStack tests are not included. Modules without executable coverage are shown as N/A rather than 0%. The coverage artifact records whether the optional `recognize` module was built, so a lack of private registry credentials is shown as an exclusion rather than affecting the totals.

When emulator integration tests are enabled and pass, a separate downstream **Combined coverage** job restores the unit `.exec` and emulator `.ec` data plus the exact Android class outputs. `combinedDebugTestCoverage` generates combined XML and HTML without rerunning tests. The job rejects class-ID mismatches, missing module reports, lower coverage than the unit-only baseline, and inconsistent executable-line totals for modules measured by unit tests before showing its summary. Fork PRs and runs with integration tests disabled keep only the unit-test card; BrowserStack tests remain excluded.

### Check the coverage of the lines you changed

Whole-project coverage barely moves when you add untested code, so we also check the coverage of **only the lines your change touches** ("diff coverage") with [diff-cover](https://github.com/Bachmann1234/diff_cover). The same check runs on every pull request, so run it before you push and fix what it reports.

```sh
# one-time setup (Python 3.9+)
pipx install diff-cover==10.6.0        # or: python3 -m pip install --user diff-cover==10.6.0

./diff-coverage.sh                     # unit tests of the modules you changed, then the check
./diff-coverage.sh --no-tests          # reuse the reports of your last test run
./diff-coverage.sh --base origin/master   # compare against another branch (default: develop)
```

It prints the file and line numbers that no unit test executed, with the code, and exits with 1 when the coverage of the changed lines is below the threshold (`fail_under` in `pyproject.toml`, currently 80%).

Good to know:

- It measures **unit-test** coverage (`testDebugUnitTestCoverage`). Lines that only instrumented tests exercise show up as uncovered.
- Changed code in a module that has no unit tests at all is reported as not covered.
- Classes excluded from the JaCoCo reports (`*Factory*`, `*Module*`, `*Component*`, ...) have no coverage data and are not counted.
- A new module that applies the `com.pingidentity.convention.jacoco` plugin must have its `src/main/kotlin` root added to `src_roots` in `pyproject.toml`. The script refuses to run until it is, because a missing root would otherwise make the check pass without checking anything.
- In CI the check is informational until the repository variable `DIFF_COVERAGE_ENFORCE` is set to `true`; see `.github/workflows/diff-coverage.yaml`.

## 4. Build API Reference Documentation

The project uses [Dokka](https://kotlinlang.org/docs/dokka-introduction.html) to generate API reference documentation. Run the following command from the root of the project:

```sh
./gradlew dokkaGenerate
```

The generated HTML output will be placed in `build/dokka/`.

## 5. Standards of Practice

This project follows the internal standards maintained by the Ping Identity SDK team. Please review and adhere to these guidelines before submitting any code:

- [Android Style Guide](https://github.com/ForgeRock/sdk-standards-of-practice/blob/main/code-style/android-styleguide.md)
- [Android Security Guidelines](https://github.com/ForgeRock/sdk-standards-of-practice/blob/main/security/security-guidelines-android.md)

In general, try to match the style of the existing code in the project.

## 6. Submitting a Pull Request

### 1. Create a new branch

Always branch off from `develop`. Avoid committing directly to `develop` or `main`.

```sh
git checkout -b feature/my-new-feature
```

### 2. Make and commit your changes

Write clean, readable code. Add tests for new functionality and update documentation where relevant.

Commits must be **signed**. See the [GitHub docs](https://docs.github.com/en/authentication/managing-commit-signature-verification/signing-commits) for setup instructions.

Use the following commit message format:

```
[TYPE] Short description of the changes
```

| Type | When to use |
|------|-------------|
| `feat` | A new feature |
| `fix` | A bug fix |
| `docs` | Documentation changes only |
| `refactor` | Code restructuring with no behaviour change |
| `test` | Adding or modifying tests |

Example:

```sh
git commit -S -m "feat: add TOTP token refresh support"
```

### 3. Push and open a Pull Request

```sh
git push origin feature/my-new-feature
```

Open a Pull Request targeting the `develop` branch of the original repository. Fill out the PR template, which includes:

- A clear description of **what** was changed and **why**.
- A link to the related JIRA ticket, if applicable.
- Any relevant context, screenshots, or notes about breaking changes.

Your PR will be reviewed by the project maintainers. Be prepared to address feedback and keep your branch up to date with `develop`.

## License

By contributing to the Ping Identity Android SDK, you agree that your contributions will be licensed under the [MIT License](LICENSE) that covers the project.

&copy; Copyright 2025-2026 Ping Identity Corporation. All Rights Reserved.
