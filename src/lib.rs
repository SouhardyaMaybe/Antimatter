use jni::{
    objects::{JClass, JString},
    sys::jstring,
    JNIEnv,
};

/// Returns a greeting from the Rust core via JNI.
#[no_mangle]
pub extern "C" fn Java_me_shadow_antimatter_uniffi_AntimatterFFI_nativeHello(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    let result: JString = env.new_string("Hello from Antimatter").unwrap();
    result.into_raw()
}
