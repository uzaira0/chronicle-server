"""Read the production writer's bytes independently. Use the Android replay PyArrow environment."""
import sys

import pyarrow as pa
import pyarrow.parquet as pq


parquet = pq.ParquetFile(pa.BufferReader(sys.stdin.buffer.read()))
data = parquet.read(use_threads=False)
assert data.column_names == [
    "study_id", "participant_id", "sample_id", "sensor_type", "sample_timestamp", "timezone",
    "random_device_id", "x", "y", "z", "w", "values", "accuracy", "uploaded_at",
]
assert all(data.schema.field(axis).type == pa.float32() for axis in "xyzw")
assert data.schema.field("values").type.value_type == pa.float32()
mode = sys.argv[1]
if mode == "special":
    # Inspect buffers before Python converts signaling NaNs to float64.
    first = [0x80000000, 0x7F800001, 0x7F800000, 0xFF800000, 0x38D1B717]
    light = [0x4B189680]  # 10,000,000 lux
    last = [0x80000000, 0x7FC00123, *first[2:]]
    assert [parquet.metadata.row_group(i).num_rows for i in range(parquet.num_row_groups)] == [8192, 1]
    repeats = 2731
    assert data.column("sample_id").to_pylist() == [
        "75f185e0-9225-3881-8d9b-3771a139bac2", "00000000-0000-4000-8000-000000000001",
        "984f00e1-afe7-3503-a57d-045e72e93f0b",
    ] * repeats
    assert data.column("accuracy").to_pylist() == [-1, 0, None] * repeats
    for i, axis in enumerate("xyzw"):
        column = data.column(axis).combine_chunks().view(pa.uint32())
        assert column.to_pylist() == [first[i], light[0] if i == 0 else None, last[i]] * repeats
    values = data.column("values").combine_chunks()
    assert values.value_lengths().to_pylist() == [5, 1, 5] * repeats
    assert values.values.view(pa.uint32()).to_pylist() == (first + light + last) * repeats
elif mode == "empty":
    assert len(data) == 0
else:
    assert mode in ("fixture", "filtered")
    values = [[1.25, -2.5, 3.75], [1.5, -2.25, 3.5], [0.125, -0.25, 0.375, 0.5, 0.625]]
    indices = [0, 1, 2] if mode == "fixture" else [1]
    assert data.column("values").to_pylist() == [values[i] for i in indices]
    assert data.column("sample_id").to_pylist() == [
        f"00000000-0000-4000-8000-0000000000{11+i}" for i in indices
    ]
    assert data.column("accuracy").to_pylist() == [[-1, 3, 2][i] for i in indices]
    assert data.column("w").to_pylist() == [[None, None, 0.5][i] for i in indices]
    assert set(data.column("participant_id").to_pylist()) == {"fixture"}
print(f"PyArrow verified {mode} ({len(data)} readings)")
