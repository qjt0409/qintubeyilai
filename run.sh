#!/bin/sh
set -e
cd "$(dirname "$0")"
[ -d out ] || ./build.sh
exec java -cp out com.qjt0409.sabrgateway.Main
