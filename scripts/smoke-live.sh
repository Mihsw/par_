#!/bin/sh
# Opt-in read-only test of a real account. Never creates or modifies a Plane resource.
set -eu
: "${PLANE_WORKSPACE:?Set PLANE_WORKSPACE}"
: "${PLANE_PROJECT:?Set PLANE_PROJECT to the project ID}"
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
"$root/plane" --json --non-interactive login
"$root/plane" --json --non-interactive l projects per_page=5
"$root/plane" --json --non-interactive list work-items per_page=5
