include!("../../../android-native/native-bridge/src/lib.rs");

use std::ffi::{c_char, CStr, CString};
use std::os::unix::fs::DirBuilderExt;

// Both arguments are caller-owned, NUL-terminated UTF-8 strings. The caller
// must release the returned string with pipo_apple_bridge_free.
#[no_mangle]
pub unsafe extern "C" fn pipo_apple_bridge_invoke(
    command: *const c_char,
    arguments: *const c_char,
) -> *mut c_char {
    let result = std::panic::catch_unwind(|| {
        if command.is_null() || arguments.is_null() {
            return apple_error("invalid_arguments");
        }
        let Ok(command) = unsafe { CStr::from_ptr(command) }.to_str() else {
            return apple_error("invalid_arguments");
        };
        let argument_bytes = unsafe { CStr::from_ptr(arguments) }.to_bytes();
        let Ok(arguments) = serde_json::from_slice(argument_bytes) else {
            return apple_error("invalid_arguments");
        };
        apple_dispatch(command, arguments)
    })
    .unwrap_or_else(|_| apple_error("native_failure"));

    CString::new(result).map_or(std::ptr::null_mut(), CString::into_raw)
}

#[no_mangle]
pub unsafe extern "C" fn pipo_apple_bridge_free(response: *mut c_char) {
    if !response.is_null() {
        drop(unsafe { CString::from_raw(response) });
    }
}

fn apple_dispatch(command: &str, arguments: Value) -> String {
    if command == "bridge_init" {
        return apple_init(&arguments);
    }
    if APP_DATA_DIR.get().is_none() {
        return apple_error("not_initialized");
    }
    match command {
        "studio_transform" => apple_studio_transform(&arguments),
        "studio_cancel" => {
            let Some(id) = studio_request_id(&arguments) else {
                return apple_error("invalid_arguments");
            };
            cancel_audio_feature(id);
            "null".to_owned()
        }
        _ => dispatch(command, arguments),
    }
}

fn apple_init(arguments: &Value) -> String {
    let Some(directory) = arguments.get("appDataDir").and_then(Value::as_str) else {
        return apple_error("invalid_arguments");
    };
    let directory = PathBuf::from(directory);
    if !directory.is_absolute() {
        return apple_error("invalid_arguments");
    }
    if std::fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(&directory)
        .is_err()
    {
        return apple_error("data_directory_unavailable");
    }
    let Ok(directory) = directory.canonicalize() else {
        return apple_error("data_directory_unavailable");
    };
    if APP_DATA_DIR.get_or_init(|| directory.clone()) != &directory {
        return apple_error("already_initialized");
    }
    "null".to_owned()
}

fn studio_request_id(arguments: &Value) -> Option<&str> {
    arguments["request_id"].as_str().filter(|id| {
        !id.is_empty()
            && id
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || b"-_".contains(&byte))
    })
}

fn apple_studio_transform(arguments: &Value) -> String {
    let Some(id) = studio_request_id(arguments) else {
        return apple_error("invalid_arguments");
    };
    let cancelled = audio_feature_cancellation(id);
    let result = std::panic::catch_unwind(|| studio_transform::transform(arguments, &cancelled));
    finish_audio_feature(id);
    match result {
        Ok(Ok(value)) => value.to_string(),
        Ok(Err(_)) if cancelled.load(Ordering::Acquire) => apple_error("cancelled"),
        Ok(Err(_)) => apple_error("studio_transform_failed"),
        Err(_) => apple_error("native_failure"),
    }
}

fn apple_error(code: &str) -> String {
    json!({"_pipoAppleError": code}).to_string()
}
