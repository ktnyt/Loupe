#!/bin/sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT HUP INT TERM
javac -d "$work" "$root/app/src/main/java/jp/nano/rawgallery/camera/CameraImportOperationGate.java" "$root/tests/CameraImportOperationGateTest.java"
java -cp "$work" jp.nano.rawgallery.camera.CameraImportOperationGateTest
