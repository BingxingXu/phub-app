#!/bin/bash
# Compatibility entry point for existing build jobs.
exec bash "$(dirname "$0")/tables.sh" "$@"
