use jni::{
    objects::{JByteArray, JObject, JValue},
    sys::jboolean,
    JNIEnv,
};
use parquet::{
    data_type::{ByteArray, ByteArrayType, FloatType, Int32Type},
    file::{
        properties::{EnabledStatistics, WriterProperties},
        writer::SerializedFileWriter,
    },
    schema::parser::parse_message_type,
};
use std::{
    error::Error,
    io::{Cursor, Read},
    panic::{catch_unwind, AssertUnwindSafe},
};

type Result<T> = std::result::Result<T, Box<dyn Error>>;

const SCHEMA: &str = "message AndroidSensor {
    REQUIRED BINARY study_id (UTF8);
    REQUIRED BINARY participant_id (UTF8);
    REQUIRED BINARY sample_id (UTF8);
    REQUIRED BINARY sensor_type (UTF8);
    REQUIRED BINARY sample_timestamp (UTF8);
    REQUIRED BINARY timezone (UTF8);
    REQUIRED BINARY random_device_id (UTF8);
    OPTIONAL FLOAT x;
    OPTIONAL FLOAT y;
    OPTIONAL FLOAT z;
    OPTIONAL FLOAT w;
    REQUIRED GROUP values (LIST) { REPEATED GROUP list { REQUIRED FLOAT element; } }
    OPTIONAL INT32 accuracy;
    REQUIRED BINARY uploaded_at (UTF8);
}";

fn word(input: &mut Cursor<&[u8]>) -> Result<u32> {
    let mut bits = [0; 4];
    input.read_exact(&mut bits)?;
    Ok(u32::from_be_bytes(bits))
}

// SensorParquet.nextBatch writes eight UTF-8 strings, accuracy, axis count and original IEEE words.
fn write_group(file: &mut SerializedFileWriter<Vec<u8>>, bytes: &[u8]) -> Result<()> {
    let mut input = Cursor::new(bytes);
    let mut text: [Vec<ByteArray>; 8] = Default::default();
    let mut axes: [Vec<f32>; 4] = Default::default();
    let mut present: [Vec<i16>; 4] = Default::default();
    let mut values = Vec::new();
    let mut repetitions = Vec::new();
    let mut accuracy = Vec::new();
    let mut has_accuracy = Vec::new();
    while input.position() < bytes.len() as u64 {
        for column in &mut text {
            let len = word(&mut input)? as usize;
            let start = input.position() as usize;
            let value = bytes
                .get(start..start + len)
                .ok_or("Invalid sensor label")?;
            column.push(ByteArray::from(value.to_vec()));
            input.set_position((start + len) as u64);
        }
        let status = word(&mut input)? as i32;
        has_accuracy.push(i16::from(status != -128));
        if status != -128 {
            accuracy.push(status);
        }
        let count = word(&mut input)? as usize;
        if !(1..=16).contains(&count) {
            return Err("Invalid sensor axis count".into());
        }
        for i in 0..count.max(4) {
            if i < 4 {
                present[i].push(i16::from(i < count));
            }
            if i < count {
                let value = f32::from_bits(word(&mut input)?);
                values.push(value);
                repetitions.push(i16::from(i > 0));
                if i < 4 {
                    axes[i].push(value);
                }
            }
        }
    }
    let mut group = file.next_row_group()?;
    for index in 0..14 {
        let mut column = group.next_column()?.ok_or("Missing sensor column")?;
        match index {
            0..=6 | 13 => {
                column
                    .typed::<ByteArrayType>()
                    .write_batch(&text[index.min(7)], None, None)?
            }
            7..=10 => column.typed::<FloatType>().write_batch(
                &axes[index - 7],
                Some(&present[index - 7]),
                None,
            )?,
            11 => column.typed::<FloatType>().write_batch(
                &values,
                Some(&vec![1; values.len()]),
                Some(&repetitions),
            )?,
            12 => column
                .typed::<Int32Type>()
                .write_batch(&accuracy, Some(&has_accuracy), None)?,
            _ => unreachable!(),
        };
        column.close()?;
    }
    group.close()?;
    Ok(())
}

fn stream(env: &mut JNIEnv, source: &JObject, output: &JObject) -> Result<()> {
    let properties = WriterProperties::builder()
        .set_dictionary_enabled(false)
        .set_statistics_enabled(EnabledStatistics::None)
        .build();
    let mut file = SerializedFileWriter::new(
        Vec::new(),
        parse_message_type(SCHEMA)?.into(),
        properties.into(),
    )?;
    loop {
        let data = env.call_method(source, "nextBatch", "()[B", &[])?.l()?;
        let done = data.is_null();
        if done {
            file.finish()?;
        } else {
            let array = JByteArray::from(data);
            let batch = env.convert_byte_array(&array)?;
            env.delete_local_ref(array)?;
            write_group(&mut file, &batch)?;
        }
        file.flush()?;
        let bytes = env.byte_array_from_slice(file.inner())?;
        env.call_method(output, "write", "([B)V", &[JValue::Object(&bytes)])?;
        env.delete_local_ref(bytes)?;
        // TrackedWrite keeps absolute offsets independently of the drained buffer.
        file.inner_mut().clear();
        if done {
            return Ok(());
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_openlattice_chronicle_storage_SensorBurstCodec_writeParquet(
    mut env: JNIEnv,
    _this: JObject,
    source: JObject,
    output: JObject,
) -> jboolean {
    // Leave pending Java exceptions intact, including aborted downloads.
    catch_unwind(AssertUnwindSafe(|| {
        stream(&mut env, &source, &output).is_ok()
    }))
    .unwrap_or(false) as jboolean
}
