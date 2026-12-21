#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JAVA_BIN="$JAVA_HOME/bin"
elif command -v javac >/dev/null 2>&1 && javac -version >/dev/null 2>&1; then
  JAVA_BIN="$(dirname "$(command -v javac)")"
elif [ -x "/Users/roryq/Applications/GoLand.app/Contents/jbr/Contents/Home/bin/javac" ]; then
  JAVA_BIN="/Users/roryq/Applications/GoLand.app/Contents/jbr/Contents/Home/bin"
else
  echo "Error: javac not found. Set JAVA_HOME to a JDK 17+ installation." >&2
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
