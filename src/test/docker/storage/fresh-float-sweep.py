"""Run from chronicle-server with the compiled test classpath, JNI library and PyArrow.

  export SWEEP_CLASSPATH=... SWEEP_LIBRARY=...  # test runtime classpath and libchronicle_sensor
  cap python -I src/test/docker/storage/fresh-float-sweep.py --smoke
  cap python -I src/test/docker/storage/fresh-float-sweep.py --shards 0 8  # half-open
  cap python -I src/test/docker/storage/fresh-float-sweep.py --all

Only missing shards for this exact source/build run. Each batch of up to eight uses a disposable encrypted
PG19, a streamed custom dump into another DB, and one temporary Parquet window at a time.
"""
import argparse
from array import array
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time

import pyarrow as pa
import pyarrow.parquet as pq

HERE = Path(__file__).resolve()
RUNNER = HERE.with_name("run-fresh.sh")
IMAGE = "schema-bench-pg19:19.0.1-3"
BATCH_SIZE = 8
SHARDS = 1024
WORDS = 2**32 // SHARDS
EDGES = (0, 0x80000000, 1, 0x80000001, 0x007FFFFF, 0x00800000, 0x7F7FFFFF, 0xFF7FFFFF,
         0x7F800000, 0xFF800000, 0x7F800001, 0xFF800001, 0x7FC00000, 0xFFC12345, 0xFFFFFFFF, 0x3F800000)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def digest(file):
    with file.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def fingerprint(files):
    result = hashlib.sha256()
    for file in files:
        result.update(f"{file}\0{digest(file)}\n".encode())
    return result.hexdigest()


def manifest():
    sources = output("git", "ls-files", "--cached", "--others", "--exclude-standard", "--",
                     "src/main", "sensor-codec", "src/test/docker/storage", "build.gradle",
                     "src/test/kotlin/com/openlattice/chronicle/services/download/FreshFloatSweep.kt")
    cp = [Path(p) for p in os.environ["SWEEP_CLASSPATH"].split(os.pathsep)]
    require(all(p.is_absolute() and "*" not in str(p) for p in cp), "Use absolute classpath entries without wildcards")
    binaries = [file for path in cp for file in (sorted(path.rglob("*")) if path.is_dir() else [path])
                if file.is_file()]
    return dict(revision=output("git", "rev-parse", "HEAD"),
                source=fingerprint(sorted(map(Path, sources.splitlines())) + [Path("../docker/init-db-roles.sql")]),
                build=fingerprint(binaries), library=digest(Path(os.environ["SWEEP_LIBRARY"])),
                java=output("java", "--version"), python=sys.version, pyarrow=pa.__version__,
                image=output("docker", "image", "inspect", "--format={{.Id}}", IMAGE))


def save(file, data):
    with tempfile.NamedTemporaryFile("w", dir=file.parent, delete=False) as stream:
        json.dump(data, stream, sort_keys=True)
        stream.write("\n")
    os.replace(stream.name, file)


def proof(shard):
    return Path(os.environ["SWEEP_PROOFS"]) / f"{shard:04d}.json"


def identity(shard):
    return dict(binding=os.environ["SWEEP_BINDING"], shard=shard,
                words=16384 * 16 if shard == -1 else WORDS, first=None if shard == -1 else shard * WORDS)


def checksum(data):
    return hashlib.sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def complete(shard):
    if not proof(shard).exists():
        return False
    record = json.loads(proof(shard).read_text())
    stored = record.pop("checksum")
    require(stored == checksum(record) and identity(shard).items() <= record.items() and record["verified"] is True
            and record["one_bit_rejected"] is True and len(bytes.fromhex(record["parquet_sha256"])) == 32, "Invalid shard proof")
    return True


def compare(column, expected, name):
    # Inspect the unconverted float32 buffer. Python float conversion quiets signaling NaNs.
    require(column.type == pa.float32() and not column.null_count, f"Invalid {name} type or nulls")
    start = column.offset * 4
    raw = memoryview(column.buffers()[1]).cast("B")[start:start + len(column) * 4]
    require(raw == memoryview(expected).cast("B"), f"Bit mismatch in {name}")


def verify(shard):
    require(sys.byteorder == "little" and array("I").itemsize == 4, "Requires little-endian uint32")
    file = Path(os.environ["SWEEP_WORK"]) / "readings.parquet"
    info = identity(shard)
    count = 0
    with pq.ParquetFile(file) as parquet:
        for batch in parquet.iter_batches(batch_size=8192, columns=["values", "x", "y", "z", "w"], use_threads=False):
            values = batch.column("values")
            require(pa.types.is_list(values.type) and not values.null_count, "Invalid values list")
            require(values.value_lengths().to_pylist() == [16] * len(batch), "Invalid axis count")
            size = len(batch) * 16
            if shard == -1:
                expected = array("I", (EDGES[(i // 16 + i) % 16] for i in range(count, count + size)))
            else:
                first = info["first"] + count
                expected = array("I", range(first, first + size))
            actual = values.flatten()
            compare(actual, expected, f"values at {count}")
            if count == 0:
                # Change one payload bit in the independent oracle. The smoke case targets a signaling NaN.
                changed = expected[:]
                changed[10] ^= 1
                try:
                    compare(actual, changed, "negative control")
                except ValueError as error:
                    require(str(error) == "Bit mismatch in negative control", "Unexpected comparison failure")
                else:
                    raise ValueError("A one-bit mutation escaped detection")
            for axis, name in enumerate("xyzw"):
                compare(batch.column(name), expected[axis::16], name)
            count += size
    require(count == info["words"], "Wrong number of words")
    record = dict(info, verified=True, one_bit_rejected=True, parquet_sha256=digest(file), parquet_bytes=file.stat().st_size)
    save(proof(shard), dict(record, checksum=checksum(record)))
    print(f"Verified shard {shard}, {count:,} words, {file.stat().st_size:,} Parquet bytes, one-bit mutation rejected", flush=True)


def exercise(shards):
    container = os.environ["STORAGE_FRESH_CONTAINER"]
    require(output("docker", "inspect", "--format={{.Image}}", container) == os.environ["SWEEP_IMAGE"],
            "Unexpected PG19 image")
    cp = os.environ["SWEEP_CLASSPATH"]
    agent, = [p for p in cp.split(os.pathsep) if Path(p).name.startswith("mockito-core-")]
    java = ["java", "-Xmx1100m", "-XX:ActiveProcessorCount=2", "--enable-native-access=ALL-UNNAMED",
            f"-javaagent:{agent}", "-Dchronicle.sensor.library=" + os.environ["SWEEP_LIBRARY"],
            "-cp", cp, "com.openlattice.chronicle.services.download.FreshFloatSweep"]
    require(1 <= len(shards) <= BATCH_SIZE, "Unexpected batch size")
    before = time.monotonic()
    subprocess.run([*java, "write", *shards], check=True)
    written = time.monotonic()
    # Create an empty target with its own TDE provider. Restore schema, roles' grants, partitions and rows.
    subprocess.run(["docker", "exec", "-i", container, "bash", "-euo", "pipefail"], check=True, text=True, input="""
export PGUSER=fresh_owner
createdb float_restored
psql -Xq -v ON_ERROR_STOP=1 -d float_restored <<'SQL'
CREATE EXTENSION pg_tde;
SELECT pg_tde_add_database_key_provider_file('fixture','/var/lib/postgresql/tde-keyring/restore.per');
SELECT pg_tde_create_key_using_database_key_provider('restored_key','fixture');
SELECT pg_tde_set_key_using_database_key_provider('restored_key','fixture');
ALTER DATABASE float_restored SET default_table_access_method = tde_heap;
SQL
pg_dump -Fc -d chronicle_fresh | pg_restore -1 --exit-on-error -d float_restored
psql -Xq -v ON_ERROR_STOP=1 -d float_restored <<'SQL'
DO $$ BEGIN
    IF NOT (SELECT coalesce(bool_and(pg_tde_is_encrypted(tableoid)),false) FROM android_sensor_bursts)
       OR NOT EXISTS (SELECT FROM chronicle_storage_history WHERE baseline='pg19-1') THEN
        RAISE EXCEPTION 'Missing encrypted PG19 burst data';
    END IF;
END $$;
SELECT pg_database_size('chronicle_fresh') AS source_bytes, pg_database_size('float_restored') AS restored_bytes,
       sum(octet_length(payload)) AS compressed_bytes, sum(reading_count) AS readings
FROM android_sensor_bursts;
SQL
du -sk "$PGDATA"
""")
    restored = time.monotonic()
    subprocess.run([*java, "export", *shards], check=True)
    print(f"Write {written - before:.3f}s, dump/restore {restored - written:.3f}s, "
          f"export and verification {time.monotonic() - restored:.3f}s", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--smoke", action="store_true")
    mode.add_argument("--shards", type=int, nargs=2, metavar=("START", "STOP"))
    mode.add_argument("--all", action="store_true")
    args = parser.parse_args()
    start, stop = args.shards or (0, SHARDS)
    require(0 <= start < stop <= SHARDS, "Expected a nonempty shard interval within [0, 1024)")
    selected = [-1] if args.smoke else range(start, stop)
    build = manifest()
    binding = checksum(build)
    directory = Path(".work/float-sweep/proofs").resolve() / binding
    directory.mkdir(parents=True, exist_ok=True)
    save(directory / "manifest.json", build)
    os.environ.update(SWEEP_PROOFS=str(directory), SWEEP_BINDING=binding, SWEEP_PYTHON=sys.executable,
                      SWEEP_IMAGE=build["image"])
    pending = [s for s in selected if not complete(s)]
    print(f"Binding {binding}, requested {len(selected)}, pending {len(pending)}", flush=True)
    for offset in range(0, len(pending), BATCH_SIZE):
        batch = pending[offset:offset + BATCH_SIZE]
        with tempfile.TemporaryDirectory(dir=directory) as work:
            before = time.monotonic()
            subprocess.run(["bash", RUNNER, sys.executable, "-I", HERE, "exercise", *map(str, batch)],
                           env=dict(os.environ, SWEEP_WORK=work, SWEEP_PROOFS=work), check=True)
            # Publish a batch only if the same source and binaries remained available throughout it.
            require(manifest() == build, "Sweep source or runtime changed during the batch")
            for shard in batch:
                os.replace(Path(work) / proof(shard).name, proof(shard))
            elapsed = time.monotonic() - before
            words = sum(identity(s)["words"] for s in batch)
            print(f"Fresh batch {elapsed:.3f}s, {words / elapsed:,.0f} words/s including bootstrap and restore", flush=True)
    require(all(complete(s) for s in selected), "Missing requested proof")
    done = sum(complete(s) for s in range(SHARDS))
    print(f"Exhaustive coverage {done}/{SHARDS} shards, {done * WORDS:,}/4,294,967,296 words")


if __name__ == "__main__":
    if sys.argv[1:2] == ["verify"]:
        verify(int(sys.argv[2]))
    elif sys.argv[1:2] == ["exercise"]:
        exercise(sys.argv[2:])
    else:
        main()
