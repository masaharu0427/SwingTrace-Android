#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
src=app/src/main/java/jp/golfswing/swingtrace
javac --release 17 -d "$out" "$src/Track.java" "$src/TrajectoryFit.java" "$src/ManualCurve.java" $(find tests/host -name '*.java')
java -cp "$out" jp.golfswing.swingtrace.Test
java -cp "$out" jp.golfswing.swingtrace.ImpactTest
java -cp "$out" jp.golfswing.swingtrace.ManualCurveTest
java -cp "$out" jp.golfswing.swingtrace.ManualOnlyTest
