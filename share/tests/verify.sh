#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/android/util"
echo 'package android.util; public class Log {public static void i(String t,String m){} public static void e(String t,String m,Throwable x){x.printStackTrace();}}' > "$tmp/android/util/Log.java"
javac --release 8 -encoding UTF-8 -d "$tmp" "$tmp/android/util/Log.java" src/com/fox/eagle3/{Packs,Catalog,RoadNet}.java tests/Verify.java
java -Xmx512m -cp "$tmp" com.fox.eagle3.Verify "$1"
