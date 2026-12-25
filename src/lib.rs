use jni::{
    objects::{JClass, JString},
    JNIEnv,
};
use jni::sys::jstring;

/// Returns a greeting from the Rust core via JNI.
#[no_mangle]
pub extern "C" fn Java_me_shadow_antimatter_MainActivity_helloFromRust(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let result: JString = env.new_string("Hello from Antimatter").unwrap();
    result.into_raw()
}
