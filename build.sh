#!/bin/sh
# Usage: build.sh <Paper server folder>. Compiles against its own jars with javac (JDK 25), no build tool needed.
set -e
cd "$(dirname "$0")"
JB="${JAVA_HOME:-/c/Program Files/Eclipse Adoptium/jdk-25.0.5.10002-hotspot}/bin"
rm -rf build; mkdir -p build/classes
CP=$(ls "$1"/versions/26.4.1/*.jar; find "$1/libraries" -name '*.jar')
CP=$(for f in $CP; do cygpath -w "$f"; done | tr '\n' ';')
"$JB/javac" --release 25 -proc:none -encoding UTF-8 -cp "$CP" -d build/classes src/main/java/kr/yuniq/slidehop/*.java
cp src/main/resources/* build/classes/
"$JB/jar" --create --file build/SlideHop-0.1.6.jar -C build/classes .
