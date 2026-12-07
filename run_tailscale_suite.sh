#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 1 ]]; then
  echo "Usage: sudo -E env HOME=\$HOME ./run_tailscale_suite.sh <receiver-tailscale-ip-or-host> [extra TailscaleExperimentRunner args...]"
  echo "Example (quick smoke test): sudo -E env HOME=\$HOME ./run_tailscale_suite.sh 100.85.48.117 --quick"
  echo "Example (full unattended):  sudo -E env HOME=\$HOME ./run_tailscale_suite.sh 100.85.48.117 --size-mb 16 --trials 3"
  exit 1
fi

HOST="$1"
shift

if [[ $EUID -ne 0 ]]; then
  echo "ERROR: Please run as root (e.g. sudo -E env HOME=\$HOME ./run_tailscale_suite.sh $HOST $*) so tc netem can control tailscale0."
  exit 1
fi

mkdir -p bin
javac -d bin $(find rdt/src -name "*.java")

java -cp bin test.TailscaleExperimentRunner --host "$HOST" "$@"
