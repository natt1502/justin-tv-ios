use std::ffi::{c_char, CStr, CString};
use std::path::PathBuf;

use serde_json::json;

use crate::runtime::{dispatch_json, err_json, init_runtime, ok_json, RUNTIME};

fn into_c_string(s: String) -> *mut c_char {
    let sanitized = if s.contains('\0') {
        s.replace('\0', "")
    } else {
        s
    };
    CString::new(sanitized)
        .unwrap_or_else(|_| {
            CString::new(r#"{"ok":false,"error":{"code":"FATAL","message":"cstring error"}}"#)
                .expect("static valid cstring")
        })
        .into_raw()
}

/// Initializes the shared `justin_core` runtime for iOS/C callers.
///
/// # Safety
/// `data_dir` must be a valid NUL-terminated UTF-8 C string pointer (or null).
/// The returned pointer must be freed with `jt_free_string`.
#[no_mangle]
pub unsafe extern "C" fn jt_init(data_dir: *const c_char, is_low_gpu: bool) -> *mut c_char {
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let dir_str = if data_dir.is_null() {
            String::new()
        } else {
            CStr::from_ptr(data_dir)
                .to_str()
                .unwrap_or_default()
                .to_string()
        };
        if dir_str.is_empty() {
            return err_json("BAD_REQUEST", "data_dir rỗng");
        }
        match init_runtime(PathBuf::from(dir_str), is_low_gpu) {
            Ok(_) => ok_json(json!({ "initialized": true, "lowGpu": is_low_gpu })),
            Err(e) => err_json("INIT_FAILED", &e),
        }
    }))
    .unwrap_or_else(|_| err_json("PANIC", "jt_init panicked"));
    into_c_string(res)
}

/// Executes a JSON RPC command against the initialized `justin_core` runtime.
///
/// # Safety
/// `request_json` must be a valid NUL-terminated UTF-8 C string pointer (or null).
/// The returned pointer must be freed with `jt_free_string`.
#[no_mangle]
pub unsafe extern "C" fn jt_call(request_json: *const c_char) -> *mut c_char {
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(core) = RUNTIME.get() else {
            return err_json("NOT_INITIALIZED", "JustinCore chưa được khởi tạo");
        };
        let req_str = if request_json.is_null() {
            ""
        } else {
            match CStr::from_ptr(request_json).to_str() {
                Ok(s) => s,
                Err(_) => return err_json("BAD_REQUEST", "UTF-8 không hợp lệ"),
            }
        };
        dispatch_json(core, req_str)
    }))
    .unwrap_or_else(|_| err_json("PANIC", "jt_call panicked"));
    into_c_string(res)
}

/// Frees a C string previously returned by `jt_init` or `jt_call`.
///
/// # Safety
/// `ptr` must be null or a pointer returned by `jt_init`/`jt_call` that has not yet been freed.
#[no_mangle]
pub unsafe extern "C" fn jt_free_string(ptr: *mut c_char) {
    if !ptr.is_null() {
        let _ = CString::from_raw(ptr);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    unsafe fn take_string(ptr: *mut c_char) -> String {
        assert!(!ptr.is_null());
        let s = CStr::from_ptr(ptr).to_str().expect("utf8").to_string();
        jt_free_string(ptr);
        s
    }

    #[test]
    fn test_ffi_init_call_and_free() {
        let tmp = std::env::temp_dir().join("justin_core_test_rt");
        let dir_c = CString::new(tmp.to_string_lossy().as_ref()).expect("dir cstring");
        let init_res = unsafe { take_string(jt_init(dir_c.as_ptr(), true)) };
        assert!(init_res.contains(r#""ok":true"#), "init failed: {init_res}");

        let status_req = CString::new(r#"{"cmd":"auth_status","payload":{}}"#).unwrap();
        let status_res = unsafe { take_string(jt_call(status_req.as_ptr())) };
        assert!(
            status_res.contains(r#""ok":true"#),
            "status failed: {status_res}"
        );

        let cached_req = CString::new(r#"{"cmd":"home_cached","payload":{}}"#).unwrap();
        let cached_res = unsafe { take_string(jt_call(cached_req.as_ptr())) };
        assert!(
            cached_res.contains(r#""ok":true"#),
            "cached failed: {cached_res}"
        );

        let bad_req = CString::new("{invalid-json").unwrap();
        let bad_res = unsafe { take_string(jt_call(bad_req.as_ptr())) };
        assert!(
            bad_res.contains("BAD_REQUEST"),
            "bad json unexpected: {bad_res}"
        );

        unsafe {
            jt_free_string(std::ptr::null_mut());
        }
    }
}
