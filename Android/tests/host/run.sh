#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
src=app/src/main/java/jp/golfswing/swingtrace
javac --release 17 -d "$out" "$src/Track.java" "$src/TrajectoryFit.java" "$src/SwingWindow.java" $(find tests/host -name '*.java')
java -cp "$out" jp.golfswing.swingtrace.Test
java -cp "$out" jp.golfswing.swingtrace.ImpactTest
java -cp "$out" jp.golfswing.swingtrace.SwingWindowTest
java -cp "$out" jp.golfswing.swingtrace.TurnTest
java -cp "$out" jp.golfswing.swingtrace.Genki1Test
java -cp "$out" jp.golfswing.swingtrace.AndroidDataTest
java -cp "$out" jp.golfswing.swingtrace.Android2503Test
java -cp "$out" jp.golfswing.swingtrace.ShaftOffsetTest
