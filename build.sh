#!/usr/bin/env bash
# Build granite with nothing but a JDK (21+).
#   ./build.sh          compile and package granite.jar
#   ./build.sh test     ...and run the test suite
#   ./build.sh bench    ...and run the benchmark
set -euo pipefail
cd "$(dirname "$0")"
SEP=":"; [[ "${OS:-}" == "Windows_NT" ]] && SEP=";"

rm -rf out out-test && mkdir -p out out-test
javac -Xlint:all -Werror --release 21 -d out $(find src/main -name '*.java')
jar --create --file granite.jar --main-class granite.Main -C out .
echo "built granite.jar"

if [[ "${1:-}" == "test" || "${1:-}" == "bench" ]]; then
  javac -Xlint:all -Werror --release 21 -cp out -d out-test $(find src/test -name '*.java')
fi
if [[ "${1:-}" == "test" ]]; then
  java -cp "out${SEP}out-test" granite.GraniteTests
fi
if [[ "${1:-}" == "bench" ]]; then
  java -cp "out${SEP}out-test" granite.Bench "${2:-100000}"
fi
