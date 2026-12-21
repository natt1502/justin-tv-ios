use std::path::PathBuf;

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jstring, JNI_TRUE};
use jni::JNIEnv;
use serde_json::json;

use crate::runtime::{dispatch_json, err_json, init_runtime, ok_json, RUNTIME};

fn to_jstring(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_vn_justindo_tv_core_JustinCore_nativeInit<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    data_dir: JString<'local>,
    is_low_gpu: jboolean,
) -> jstring {
    let dir_str: String = match env.get_string(&data_dir) {
        Ok(s) => s.into(),
        Err(_) => {
            let _ = env.exception_clear();
            String::new()
        }
    };
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let low = is_low_gpu == JNI_TRUE;
        match init_runtime(PathBuf::from(dir_str), low) {
            Ok(_) => ok_json(json!({ "initialized": true, "lowGpu": low })),
            Err(e) => err_json("INIT_FAILED", &e),
        }
    }))
    .unwrap_or_else(|_| err_json("PANIC", "nativeInit panicked"));
    to_jstring(&mut env, res)
}

#[no_mangle]
pub extern "system" fn Java_vn_justindo_tv_core_JustinCore_nativeCall<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    request_json: JString<'local>,
) -> jstring {
    let req_str: String = match env.get_string(&request_json) {
        Ok(s) => s.into(),
        Err(_) => {
            let _ = env.exception_clear();
            String::new()
        }
    };
    let res = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let Some(core) = RUNTIME.get() else {
            return err_json("NOT_INITIALIZED", "JustinCore chưa được khởi tạo");
        };
        dispatch_json(core, &req_str)
    }))
    .unwrap_or_else(|_| err_json("PANIC", "nativeCall panicked"));
    to_jstring(&mut env, res)
}
