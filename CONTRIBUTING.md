# Contributing to Nearby Nest

Thanks for helping. Bug reports, ideas and pull requests are all welcome.

## Before you start

- For anything larger than a small fix, open an issue first so we can agree on the approach.
- Both apps implement the same protocol, described in [docs/PROTOCOL.md](docs/PROTOCOL.md). A change to how devices talk to each other must update the spec, **both** implementations and the shared test vectors in `docs/test-vectors/`, in the same pull request.

## Project layout

| Path | What it is |
| --- | --- |
| `android/core` | Protocol, pairing and transfer engine in plain Kotlin (no Android APIs) |
| `android/app` | The Android app (Jetpack Compose) |
| `android/cli` | Command-line peer used by the interop tests |
| `windows/src/NearbyNest.Core` | The same protocol in C# |
| `windows/src/NearbyNest.App` | The Windows app (WPF) |
| `windows/src/NearbyNest.Cli` | Command-line peer used by the interop tests |
| `tools/interop` | Script that makes the Kotlin and C# cores talk to each other |

## Running the tests

```bash
# Kotlin core (no Android SDK needed)
cd android && ./gradlew -PcoreOnly :core:test

# .NET core
dotnet test windows/tests/NearbyNest.Core.Tests

# Kotlin <-> .NET over real TLS, both directions, with resume (Linux or macOS, needs .NET 8 and JDK 17+)
tools/interop/run.sh
```

CI runs all three on every pull request.

## Pull requests

- Keep each pull request to one change, with a short imperative title such as "Add folder picker on Android".
- Add or update tests for protocol, chunking, resume and path handling changes.
- Never commit signing keys, keystores, passwords or other secrets. Release signing uses GitHub Actions secrets only.
- Match the surrounding code style. Kotlin follows the official style; C# follows the .NET defaults.

## Reporting security issues

Please do not open a public issue for a security problem. Use GitHub's private vulnerability reporting on this repository instead.

## License

By contributing you agree that your contributions are licensed under the [MIT License](LICENSE).
