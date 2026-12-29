include!("../../../android-native/native-bridge/src/lib.rs");

use std::ffi::{c_char, CStr, CString};
#[cfg(unix)]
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
        "netease_account_if_saved" => {
            if netease_client().cookie_value("MUSIC_U").is_some_and(|value| !value.is_empty()) {
                dispatch("netease_account", arguments)
            } else {
                "null".to_owned()
            }
        }
        "netease_qr_start" | "netease_qr_check" | "netease_qr_finish" => {
            run_json(apple_qr_login(command, &arguments))
        }
        "audio_get_features"
            if arguments["trackId"].as_i64().is_none()
                && arguments["path"].as_str().is_some_and(|path| !path.is_empty()) =>
        {
            dispatch_audio_features(&arguments, None)
        }
        "studio_prepare_input" => apple_studio_prepare_input(&arguments),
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

struct PendingQrLogin {
    client: netease::NeteaseClient,
    confirmed: bool,
}

async fn apple_qr_login(command: &str, args: &Value) -> anyhow::Result<Value> {
    static PENDING: OnceLock<Mutex<HashMap<String, PendingQrLogin>>> = OnceLock::new();
    let pending = PENDING.get_or_init(|| Mutex::new(HashMap::new()));
    if command == "netease_qr_start" {
        let client = netease::NeteaseClient::new()?;
        let key = client.qr_unikey().await?;
        pending.lock().expect("lock QR logins").insert(
            key.clone(),
            PendingQrLogin { client, confirmed: false },
        );
        return Ok(json!({
            "key": key,
            "qrContent": format!("https://music.163.com/login?codekey={key}")
        }));
    }

    let key = args["key"].as_str().ok_or_else(|| anyhow::anyhow!("missing QR key"))?;
    // The Dart poller owns one request at a time. Don't hold the registry lock over HTTP.
    let login = pending.lock().expect("lock QR logins").remove(key);
    if command == "netease_qr_finish" {
        if args["commit"].as_bool() == Some(true) {
            let login = login.filter(|login| login.confirmed)
                .ok_or_else(|| anyhow::anyhow!("QR login not confirmed"))?;
            netease_client().accept_qr_login(login.client)?;
        }
        return Ok(Value::Null);
    }

    let mut login = login.ok_or_else(|| anyhow::anyhow!("inactive QR login"))?;
    let response = login.client.qr_check(key).await?;
    login.confirmed = response.code == 803;
    pending.lock().expect("lock QR logins").insert(key.to_owned(), login);
    Ok(json!({
        "code": response.code,
        "message": response.message,
        "nickname": response.nickname
    }))
}

fn apple_init(arguments: &Value) -> String {
    let Some(directory) = arguments.get("appDataDir").and_then(Value::as_str) else {
        return apple_error("invalid_arguments");
    };
    let directory = PathBuf::from(directory);
    if !directory.is_absolute() {
        return apple_error("invalid_arguments");
    }
    let mut builder = std::fs::DirBuilder::new();
    builder.recursive(true);
    #[cfg(unix)]
    builder.mode(0o700);
    if builder.create(&directory).is_err() {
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

fn apple_studio_prepare_input(arguments: &Value) -> String {
    let (Some(id), Some(track_id), Some(url), Some(output)) = (
        arguments["requestId"].as_str().filter(|id| !id.is_empty()),
        arguments["trackId"].as_i64(),
        arguments["url"].as_str().filter(|url| !url.trim().is_empty()),
        arguments["outputPath"].as_str().map(PathBuf::from),
    ) else {
        return apple_error("invalid_arguments");
    };
    if !output.is_absolute() || output.exists() {
        return apple_error("invalid_arguments");
    }
    let cancelled = audio_feature_cancellation(id);
    let control = audio::AnalysisControl::new(cancelled.clone(), Duration::from_secs(60));
    let result = std::panic::catch_unwind(|| {
        runtime().block_on(audio_store().download_audio_file(track_id, url, Some(output), &control))
    });
    finish_audio_feature(id);
    match result {
        Ok(Ok(_)) => json!({"ok": true, "path": arguments["outputPath"]}).to_string(),
        Ok(Err(_)) if cancelled.load(Ordering::Acquire) => apple_error("cancelled"),
        _ => apple_error("native_failure"),
    }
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
