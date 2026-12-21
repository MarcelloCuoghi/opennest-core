#!/bin/sh
# Configura il clone locale: hook git (Conventional Commits, no commit su master, repo guard).
set -e
cd "$(git rev-parse --show-toplevel)"
git config core.hooksPath tools/git-hooks
git config core.autocrlf false
echo "Hook git attivi (tools/git-hooks). Ricorda di impostare user.name e user.email."
