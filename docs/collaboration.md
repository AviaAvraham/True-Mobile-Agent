# Working on this repo together

Two people, one Android agent app. Keep code talk in GitHub, pings in chat.

## Channels

| What | Where |
| --- | --- |
| Bugs, features, questions that outlive a day | GitHub Issues |
| Code discussion, review, "why is this here" | PR review threads |
| Long design debates that will matter in a month | GitHub Discussions (or a pinned issue) |
| Quick pings, pairing, screen share | Discord (voice + screen share) |
| Not for: decisions, code, logs, error text | WhatsApp, SMS, voice notes |

Rule of thumb: if a message contains code, a log, an error, or a decision,
it goes to GitHub. Chat is only for "are you free to look at X".

## Setup (one time)

- Friend is a collaborator with **Write** access, not a fork. Both push
  branches to this repo; PRs are `owner:branch -> master`.
- `master` is protected: CI green + 1 approving review required.
- CI (`.github/workflows/ci.yml`) runs unit tests + lint, builds the APKs and
  runs the emulator instrumentation matrix (API 28 smoke, API 33/34 full suite,
  strict) on every PR and on `master`.

Commands (run once, from a checkout):

```
gh api -X PUT repos/AviaAvraham/True-Mobile-Agent/collaborators/<friend> -f permission=push
gh api -X PUT repos/AviaAvraham/True-Mobile-Agent/branches/master/protection \
  -H "Accept: application/vnd.github+json" \
  -F required_status_checks[strict]=true \
  -f 'required_status_checks[contexts][]=unit' \
  -f 'required_status_checks[contexts][]=build' \
  -f 'required_status_checks[contexts][]=ui-emulator (API 28)' \
  -f 'required_status_checks[contexts][]=ui-emulator (API 33)' \
  -f 'required_status_checks[contexts][]=ui-emulator (API 34)' \
  -F enforce_admins=false \
  -F required_pull_request_reviews[required_approving_review_count]=1 \
  -F required_pull_request_reviews[dismiss_stale_reviews]=true
```

## Day to day

1. Issue first. One issue per change, with the acceptance criteria in it.
   Small enough for one PR.
2. Branch from `master`: `feat/<thing>`, `fix/<thing>`, `chore/<thing>`.
3. PR uses the template. Link the issue (`Closes #12`). CI must be green.
4. Review within a day or two. Comment on lines, not in chat. Resolve a
   thread when the fix is pushed. Use "Request changes" only for real
   blockers; everything else is a comment or a follow-up issue.
5. Squash merge, delete the branch.

## Decisions

When something is a real choice (provider defaults, permission model, update
channel), write two lines in `docs/worklog.md` with the date and the issue
number. The worklog is the project's memory; chat history is not.

## Phone testing

Debug builds are enough for review. Build arm64, install, then re-run
`tools/grant-permissions.ps1 -Serial <serial>` (reinstalls drop the accessibility
binding). Test commands: `docs/testing.md` (JVM suite + instrumentation suite).
Record what you saw in the PR's "How verified" section: provider, model,
and the one behaviour you exercised.

## Releases

Tag `vX.Y.Z` on `master` when a change is worth sharing. Attach the APK to
the GitHub release; no store listing yet.
