# Contributing to DropLane

Thanks for your interest in DropLane. Bug reports, ideas and pull requests are welcome.

## Before you start

- Search the existing issues first, so we do not duplicate work.
- For a bug, open an issue with your Windows version, Android version, DropLane version, what you did, what happened, and what you expected. A screenshot helps a lot.
- For a bigger feature, open an issue first and describe the idea, so we can agree on the approach before you write code.

## Project layout

- `src/` - the Windows PC app, written in Rust with a WebView2 frontend in `src/frontend/`.
- `android/` - the Android app, written in Java.
- `assets/` - icons and shared assets.

## Building

See [BUILDING.md](BUILDING.md) for step by step build instructions for the PC app and the Android app.

## Pull requests

- Keep each pull request focused on one fix or one feature.
- Describe what changed and how you tested it. If you could not test on a real Windows PC or a real phone, say so plainly.
- Do not commit signing keys, keystores, passwords, personal config files, or build output. The `.gitignore` already covers the common cases, please keep it that way.
- Match the existing code style in the file you are editing.

## Licence

DropLane is licensed under the PolyForm Noncommercial License 1.0.0. By contributing, you agree that your contribution is provided under the same licence.
