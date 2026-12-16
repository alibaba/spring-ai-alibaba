#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
exec node app-server/dist/main.js --demo "$@"
