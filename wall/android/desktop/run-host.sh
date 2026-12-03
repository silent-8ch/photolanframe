#!/bin/sh
# Starts the Photo Wall host on this Mac (Ctrl-C stops it). Extra arguments are passed on,
# e.g.  ./run-host.sh --data /some/other/dir
set -e
cd "$(dirname "$0")"
export JAVA_HOME="${PHOTOWALL_JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
(cd .. && ./gradlew -q :desktop:installDist)
# run from desktop/ so the default state directory is desktop/host-data
exec ./build/install/photowall-host/bin/photowall-host "$@"
