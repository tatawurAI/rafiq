# docs

| Path | What it holds |
|---|---|
| [setup.md](setup.md) | How to reach the bridge from your phone over HTTPS with `tailscale serve`, and pair the app. |
| [architecture.md](architecture.md) | The design of Rafiq: layers, event model, bridge, app. States which parts are built today. |
| [manual/](manual/) | Checks you run by hand on a real phone, where no automated test can reach. `terminal-split-frames.sh` checks that Terminal draws an emoji or a colour change that arrives split across two frames. [fold-checklist.md](manual/fold-checklist.md) is the list a maintainer runs on a Galaxy Z Flip before each release, for the closed, open and half-open fold states and the moves between them. [phone-checklist.md](manual/phone-checklist.md) is the one-time acceptance run for everything else merged since the last phone test: push, pairing, Chat for tmux sessions, files and changes, sign-in and live previews. |
| [adr/](adr/) | One short record per architecture decision, with its reasons. Start at the [index](adr/README.md). |

Other documents live at the repository root: [README](../README.md) for what Rafiq is and how to run it, [CONTRIBUTING](../CONTRIBUTING.md) for the build and pull request flow, [STYLE](../STYLE.md) for code conventions, and [SECURITY](../SECURITY.md) for reporting vulnerabilities.

Plans, open questions and task tracking belong in GitHub issues and the [milestones](https://github.com/tatawurAI/rafiq/milestones), not in this folder.
