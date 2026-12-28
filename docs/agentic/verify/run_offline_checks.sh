#!/bin/bash
# Moved: tools/offline/run.sh compiles the whole mod and runs every suite.
exec "$(cd "$(dirname "$0")/../../.." && pwd)/tools/offline/run.sh"
