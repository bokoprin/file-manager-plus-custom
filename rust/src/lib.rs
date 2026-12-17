mod enc;
mod img;
mod local;
mod net;
mod remote;
mod thumb;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::JNIEnv;

fn to_str<'a>(env: &mut JNIEnv<'a>, s: JString<'a>) -> String {
    env.get_string(&s).map(|j| j.into()).unwrap_or_default()
}

fn ret_str(env: &mut JNIEnv, s: String) -> jstring {
    env.new_string(s).map(|j| j.into_raw()).unwrap_or(std::ptr::null_mut())
}

// ---- local ----

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_mkdir<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, p: JString<'a>,
) -> jboolean {
    let s = to_str(&mut env, p);
    local::mkdir(&s) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_extInit<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>,
) {
    let p = to_str(&mut env, path);
    local::ext_init(&p);
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_listDir<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>, hidden: jboolean,
) -> jstring {
    let p = to_str(&mut env, path);
    ret_str(&mut env, local::list_dir(&p, hidden != 0))
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_walkStat<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>,
) -> jstring {
    let p = to_str(&mut env, path);
    ret_str(&mut env, local::walk_stat(&p))
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_copyMove<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, paths: JString<'a>, dst: JString<'a>, mv: jboolean,
) -> jboolean {
    let p = to_str(&mut env, paths);
    let d = to_str(&mut env, dst);
    local::copy_move(&p, &d, mv != 0) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_rename<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, a: JString<'a>, b: JString<'a>,
) -> jboolean {
    let x = to_str(&mut env, a);
    let y = to_str(&mut env, b);
    local::rename(&x, &y) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_deletePaths<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, paths: JString<'a>,
) -> jboolean {
    let p = to_str(&mut env, paths);
    local::delete_paths(&p) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_zip<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, paths: JString<'a>, dest: JString<'a>,
) -> jboolean {
    let p = to_str(&mut env, paths);
    let d = to_str(&mut env, dest);
    local::zip(&p, &d) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_unzip<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, z: JString<'a>, dest: JString<'a>,
) -> jboolean {
    let p = to_str(&mut env, z);
    let d = to_str(&mut env, dest);
    local::unzip(&p, &d) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_trashMove<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, paths: JString<'a>,
) -> jboolean {
    let p = to_str(&mut env, paths);
    local::trash_move(&p) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_trashList<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>,
) -> jstring {
    ret_str(&mut env, local::trash_list())
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_trashRestore<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, name: JString<'a>,
) -> jboolean {
    let n = to_str(&mut env, name);
    local::trash_restore(&n) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_trashEmpty<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>,
) -> jboolean {
    local::trash_empty() as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_trashStats<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>,
) -> jstring {
    ret_str(&mut env, local::trash_stats())
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_search<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>, query: JString<'a>, limit: jint,
) -> jstring {
    let p = to_str(&mut env, path);
    let q = to_str(&mut env, query);
    ret_str(&mut env, local::search(&p, &q, limit.max(0) as usize))
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_scanMediaBuckets<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, root: JString<'a>, kind: jint, hidden: jboolean,
) -> jstring {
    let r = to_str(&mut env, root);
    ret_str(&mut env, local::scan_media_buckets(&r, kind, hidden != 0))
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_listMediaDir<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, dir: JString<'a>, kind: jint, hidden: jboolean,
) -> jstring {
    let d = to_str(&mut env, dir);
    ret_str(&mut env, local::list_media_dir(&d, kind, hidden != 0))
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_decodeImage<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>, max_dim: jint,
) -> jbyteArray {
    let p = to_str(&mut env, path);
    match img::decode_image(&p, max_dim.max(0) as u32) {
        Some(buf) => env
            .byte_array_from_slice(&buf)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_imageInfo<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>,
) -> jstring {
    let p = to_str(&mut env, path);
    ret_str(&mut env, img::image_info(&p))
}

// ---- thumb pack ----

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbInit<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, cache_dir: JString<'a>,
) {
    let d = to_str(&mut env, cache_dir);
    thumb::thumb_init(&d);
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbHas<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, key: JString<'a>,
) -> jboolean {
    let k = to_str(&mut env, key);
    thumb::thumb_has(&k) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbGet<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, key: JString<'a>,
) -> jbyteArray {
    let k = to_str(&mut env, key);
    match thumb::thumb_get(&k) {
        Some(buf) => env
            .byte_array_from_slice(&buf)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbPut<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, key: JString<'a>, data: JByteArray<'a>,
) {
    let k = to_str(&mut env, key);
    if let Ok(bytes) = env.convert_byte_array(&data) {
        thumb::thumb_put(&k, &bytes);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_extractExifThumb<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, path: JString<'a>,
) -> jbyteArray {
    let p = to_str(&mut env, path);
    match thumb::extract_exif_thumb(&p) {
        Some(buf) => env
            .byte_array_from_slice(&buf)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbWarmBatch<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, items: JString<'a>, max_dim: jint,
) -> jint {
    let s = to_str(&mut env, items);
    thumb::thumb_warm_batch(&s, max_dim.max(0) as u32)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbWarmCancel<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>,
) {
    thumb::thumb_warm_cancel();
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_microGet<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, key: JString<'a>,
) -> jbyteArray {
    let k = to_str(&mut env, key);
    match thumb::micro_get(&k) {
        Some(buf) => env
            .byte_array_from_slice(&buf)
            .map(|a| a.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        None => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_microPut<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, key: JString<'a>, data: JByteArray<'a>,
) {
    let k = to_str(&mut env, key);
    if let Ok(bytes) = env.convert_byte_array(&data) {
        thumb::micro_put(&k, &bytes);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbCacheBytes<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>,
) -> jlong {
    thumb::thumb_cache_bytes() as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbCacheClear<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>,
) -> jboolean {
    thumb::thumb_cache_clear() as jboolean
}

// ---- remote ----

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_remoteList<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, conn: JString<'a>, path: JString<'a>,
) -> jstring {
    let c = to_str(&mut env, conn);
    let p = to_str(&mut env, path);
    ret_str(&mut env, remote::list(&c, &p))
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_remoteDownload<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, conn: JString<'a>, rpath: JString<'a>, local: JString<'a>,
) -> jboolean {
    let c = to_str(&mut env, conn);
    let r = to_str(&mut env, rpath);
    let l = to_str(&mut env, local);
    remote::download(&c, &r, &l) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_remoteUpload<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, conn: JString<'a>, local: JString<'a>, rpath: JString<'a>,
) -> jboolean {
    let c = to_str(&mut env, conn);
    let l = to_str(&mut env, local);
    let r = to_str(&mut env, rpath);
    remote::upload(&c, &l, &r) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_remoteMkdir<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, conn: JString<'a>, path: JString<'a>,
) -> jboolean {
    let c = to_str(&mut env, conn);
    let p = to_str(&mut env, path);
    remote::mkdir(&c, &p) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_remoteDelete<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, conn: JString<'a>, path: JString<'a>, isdir: jboolean,
) -> jboolean {
    let c = to_str(&mut env, conn);
    let p = to_str(&mut env, path);
    remote::delete(&c, &p, isdir != 0) as jboolean
}

// ---- network ----

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_discover<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, timeout: jint,
) -> jstring {
    ret_str(&mut env, net::discover(timeout.max(0) as u64))
}