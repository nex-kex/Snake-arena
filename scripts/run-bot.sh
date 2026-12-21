#!/usr/bin/env bash
set -e
cd "$(dirname "$0")/../bot"
exec swipl bot.pl -- "$@"
