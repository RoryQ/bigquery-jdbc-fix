#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"

find_java_bin() {
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    printf '%s\n' "$JAVA_HOME/bin"
    return 0
  fi

  if command -v javac >/dev/null 2>&1 && javac -version >/dev/null 2>&1; then
    dirname "$(command -v javac)"
    return 0
  fi

  if [ -x /usr/libexec/java_home ]; then
    local mac_java_home
    mac_java_home="$(/usr/libexec/java_home -v 17+ 2>/dev/null || /usr/libexec/java_home 2>/dev/null || true)"
    if [ -n "$mac_java_home" ] && [ -x "$mac_java_home/bin/javac" ]; then
      printf '%s\n' "$mac_java_home/bin"
      return 0
    fi
  fi

  local candidate
  for candidate in \
    "$HOME"/Applications/*.app/Contents/jbr/Contents/Home/bin \
    "$HOME"/Applications/"JetBrains Toolbox"/*.app/Contents/jbr/Contents/Home/bin \
    /Applications/*.app/Contents/jbr/Contents/Home/bin \
    "$HOME"/Library/"Application Support"/JetBrains/Toolbox/apps/*/*/ch-*/*.app/Contents/jbr/Contents/Home/bin \
    "$HOME"/.local/share/JetBrains/Toolbox/apps/*/*/jbr/bin; do
    if [ -x "$candidate/javac" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done

  return 1
}

if ! JAVA_BIN="$(find_java_bin)"; then
  echo "Error: javac not found. Install a JDK 17+ or set JAVA_HOME." >&2
  exit 1
fi

rm -rf "$DIR/build" "$DIR/dist"
mkdir -p "$DIR/build/classes" "$DIR/build/test-classes" "$DIR/dist"

"$JAVA_BIN/javac" --release 17 -d "$DIR/build/classes" \
  "$DIR"/src/main/java/com/bigqueryfix/googlebigquery/*.java

python3 - "$DIR" <<'EOF'
import os, sys, zipfile
root = sys.argv[1]
jar_path = os.path.join(root, "dist", "bigquery-struct-null-fix.jar")
with zipfile.ZipFile(jar_path, "w", compression=zipfile.ZIP_DEFLATED) as z:
    z.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nImplementation-Title: BigQuery Struct Null Alignment Fix JDBC Wrapper\r\nImplementation-Version: 1.0.0\r\n\r\n")
    for base in (os.path.join(root, "src", "main", "resources"), os.path.join(root, "build", "classes")):
        for dp, _, fns in os.walk(base):
            for fn in sorted(fns):
                full = os.path.join(dp, fn)
                z.write(full, os.path.relpath(full, base).replace(os.sep, "/"))
EOF

if [ -f "$DIR/simba/GoogleBigQueryJDBC42.jar" ]; then
  "$JAVA_BIN/javac" --release 17 \
    -cp "$DIR/dist/bigquery-struct-null-fix.jar:$DIR/simba/*" \
    -d "$DIR/build/test-classes" \
    "$DIR"/src/test/java/com/bigqueryfix/googlebigquery/*.java

  "$JAVA_BIN/java" \
    -cp "$DIR/build/test-classes:$DIR/dist/bigquery-struct-null-fix.jar:$DIR/simba/*" \
    com.bigqueryfix.googlebigquery.StructNullFixTest
else
  echo "Skipping tests (Simba JDBC JARs not found in $DIR/simba)."
  echo "To run tests, unzip Simba BigQuery JDBC 1.7.0 into $DIR/simba/."
fi

echo "Built: $DIR/dist/bigquery-struct-null-fix.jar"
