#!/bin/bash
# `docker` for DogfoodReportTest, installed inside the database container: the report's only Docker call is
# `docker exec -i <container> COMMAND...`, which here runs COMMAND in place. Anything else fails.
set -euo pipefail
[[ "${1:-}" == exec && "${2:-}" == -i && "${3:-}" == "${CHRONICLE_POSTGRES_CONTAINER:?}" ]] || {
  echo "docker shim: expected 'exec -i $CHRONICLE_POSTGRES_CONTAINER COMMAND...', got: $*" >&2
  exit 2
}
shift 3
exec "$@"
