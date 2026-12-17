use jni::{
    objects::{JByteArray, JObject},
    sys::jbyteArray,
    JNIEnv,
};
use pco::{
    data_types::Number,
    standalone::{simple_compress, DecompressorItem, FileDecompressor},
    ChunkConfig,
};
use std::{
    panic::{catch_unwind, AssertUnwindSafe},
    ptr,
};

// One standalone pco file per plane. Never allocate from an untrusted file's count hint.
fn unpack<T: Number + Default>(input: &[u8], n: usize) -> Option<Vec<T>> {
    let (file, src) = FileDecompressor::new(input).ok()?;
    let DecompressorItem::Chunk(mut chunk) = file.chunk_decompressor::<T, _>(src).ok()? else {
        return None;
    };
    if chunk.n() != n {
        return None;
    }
    let mut values = vec![T::default(); n];
    let progress = chunk.read(&mut values).ok()?;
    if !progress.finished || progress.n_processed != n {
        return None;
    }
    match file.chunk_decompressor::<T, _>(chunk.into_src()).ok()? {
        DecompressorItem::EndOfData([]) => Some(values),
        _ => None,
    }
}

const MAX_PLANE: usize = 32_000 * 8;
const MAX_BODY: usize = 32_000 * (16 * 4 + 8);

fn transform(input: &[u8], width: i32, output_size: usize) -> Option<Vec<u8>> {
    if width == 0 {
        if output_size == 0 {
            return (input.len() <= MAX_BODY).then(|| zstd::bulk::compress(input, 19).ok())?;
        }
        if output_size > MAX_BODY
            || zstd::zstd_safe::find_frame_compressed_size(input).ok()? != input.len()
        {
            return None;
        }
        return zstd::bulk::decompress(input, output_size)
            .ok()
            .filter(|v| v.len() == output_size);
    }
    let size = if output_size == 0 {
        input.len()
    } else {
        output_size
    };
    if !matches!(width, 4 | 8)
        || size > MAX_PLANE
        || size % width as usize != 0
        || size / width as usize > 32_000
    {
        return None;
    }
    let config = ChunkConfig::default().with_compression_level(8);
    match (width, output_size) {
        (4, 0) => {
            let values: Vec<_> = input
                .chunks_exact(4)
                .map(|b| f32::from_le_bytes(b.try_into().unwrap()))
                .collect();
            simple_compress(&values, &config).ok()
        }
        (8, 0) => {
            let values: Vec<_> = input
                .chunks_exact(8)
                .map(|b| i64::from_le_bytes(b.try_into().unwrap()))
                .collect();
            simple_compress(&values, &config).ok()
        }
        (4, n) => Some(
            unpack::<f32>(input, n / 4)?
                .into_iter()
                .flat_map(f32::to_le_bytes)
                .collect(),
        ),
        (8, n) => Some(
            unpack::<i64>(input, n / 8)?
                .into_iter()
                .flat_map(i64::to_le_bytes)
                .collect(),
        ),
        _ => None,
    }
}

// Width 4/8 selects pco f32/i64, zero selects zstd. Zero output size selects compression.
// A panic must never unwind across JNI. Null reports malformed data to the Kotlin boundary.
#[no_mangle]
pub extern "system" fn Java_com_openlattice_chronicle_storage_SensorBurstCodec_transform(
    env: JNIEnv,
    _this: JObject,
    input: JByteArray,
    width: i32,
    output_size: i32,
) -> jbyteArray {
    catch_unwind(AssertUnwindSafe(|| {
        let len = env.get_array_length(&input).ok()? as usize;
        if !(1..=zstd::zstd_safe::compress_bound(MAX_BODY)).contains(&len) {
            return None;
        }
        let bytes = env.convert_byte_array(input).ok()?;
        let output = transform(&bytes, width, output_size.try_into().ok()?)?;
        Some(env.byte_array_from_slice(&output).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}

mod sensor_parquet;
