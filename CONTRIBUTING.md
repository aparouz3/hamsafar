# Contributing

Conventional commits are used: `feat(M3): …`, `fix(M5): …`, `test(M5): …`, `docs(M6): …`.
Keep `main` green: every push builds and tests in GitHub Actions (domain + app JVM tests, Android
Lint, debug APK). Android code (`:app`) compiles only in CI — compile-check changes there through a
CI run, not a local build. Pure-JVM logic belongs in `:domain` so it can be tested without the SDK.

Do not commit secrets: no keystores, passwords, tokens, or `local.properties` (see `.gitignore`).
