#!/usr/bin/env bash
set -e
cd "$(dirname "$0")/../client"
npm install --no-audit --no-fund
exec npm run dev -- "$@"
