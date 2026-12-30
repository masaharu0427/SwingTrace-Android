#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
src=app/src/main/java/jp/golfswing/swingtrace
javac --release 17 -d "$out" "$src/Track.java" "$src/SwingWindow.java" \
    "$src/SwingPath.java" "$src/SwingCurve.java" "$src/SwingMotion.java" "$src/SwingZoom.java" "$src/SwingLine.java" $(find tests/host -name '*.java')
java -cp "$out" jp.golfswing.swingtrace.Test
java -cp "$out" jp.golfswing.swingtrace.ImpactTest
java -cp "$out" jp.golfswing.swingtrace.SwingWindowTest
java -cp "$out" jp.golfswing.swingtrace.TurnTest
java -cp "$out" jp.golfswing.swingtrace.AndroidDataTest
java -cp "$out" jp.golfswing.swingtrace.ShaftOffsetTest
java -cp "$out" jp.golfswing.swingtrace.LoneTipTest
java -cp "$out" jp.golfswing.swingtrace.BackswingTest
java -cp "$out" jp.golfswing.swingtrace.DashTest
java -cp "$out" jp.golfswing.swingtrace.DivotTest
java -cp "$out" jp.golfswing.swingtrace.JumpAsideTest
java -cp "$out" jp.golfswing.swingtrace.SceneryTest
java -cp "$out" jp.golfswing.swingtrace.WebParityTest
java -cp "$out" jp.golfswing.swingtrace.SwingLineTest
