#!/bin/sh
# Builds the fat jar if missing, then runs it. Under Git Bash/mintty uses winpty so Java gets a real console.
root=$(cd "$(dirname "$0")" && pwd)

# Pick a JDK >= 21 from ~/.jdks when JAVA_HOME is not usable.
if [ -z "$JAVA_HOME" ] || [ ! -x "$JAVA_HOME/bin/java" ] && [ ! -x "$JAVA_HOME/bin/java.exe" ]; then
    for d in $(ls -d "$HOME"/.jdks/*/ 2>/dev/null | sed 's#/$##' | sort -V -r); do
        v=$(basename "$d" | sed -E 's/^[^0-9]*//; s/^1\.//' | cut -d. -f1 | cut -d_ -f1 | cut -d- -f1)
        if [ "${v:-0}" -ge 21 ] 2>/dev/null && { [ -x "$d/bin/java" ] || [ -x "$d/bin/java.exe" ]; }; then
            JAVA_HOME=$d; export JAVA_HOME; PATH="$d/bin:$PATH"; export PATH
            break
        fi
    done
fi
jar="$root/target/torrentizer-1.0.jar"
if [ ! -f "$jar" ]; then
    (cd "$root" && mvn -q -DskipTests package) || exit $?
fi
java=java
if [ -n "$JAVA_HOME" ]; then
    [ -x "$JAVA_HOME/bin/java" ] && java="$JAVA_HOME/bin/java"
    [ -x "$JAVA_HOME/bin/java.exe" ] && java="$JAVA_HOME/bin/java.exe"
fi
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
        if command -v winpty >/dev/null 2>&1; then
            exec winpty "$java" -jar "$jar" "$@"
        fi
        echo "Warning: winpty not found; the tabbed layout needs a real console (use run.ps1 from PowerShell/cmd)." >&2
        ;;
esac
exec "$java" -jar "$jar" "$@"
