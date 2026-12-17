mod enc;
mod img;
mod local;
mod net;
mod remote;
mod thumb;

use jni::objects::{JByteArray, JByteBuffer, JClass, JIntArray, JLongArray, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring};
use jni::JNIEnv;

#[cfg(target_os = "android")]
mod android_bmp {
    use std::ffi::c_void;

    #[repr(C)]
    pub struct AndroidBitmapInfo {
        pub width: u32,
        pub height: u32,
        pub stride: u32,
        pub format: i32,
        pub flags: u32,
    }

    pub const ANDROID_BITMAP_FORMAT_RGB_565: i32 = 4;

    #[link(name = "jnigraphics")]
    extern "C" {
        pub fn AndroidBitmap_getInfo(
            env: *mut c_void,
            jbitmap: *mut c_void,
            info: *mut AndroidBitmapInfo,
        ) -> i32;
        pub fn AndroidBitmap_lockPixels(
            env: *mut c_void,
            jbitmap: *mut c_void,
            addr_ptr: *mut *mut c_void,
        ) -> i32;
        pub fn AndroidBitmap_unlockPixels(env: *mut c_void, jbitmap: *mut c_void) -> i32;
    }
}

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
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_copyMoveWithMode<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, paths: JString<'a>, dst: JString<'a>, mv: jboolean, conflict_mode: jint,
) -> jboolean {
    let p = to_str(&mut env, paths);
    let d = to_str(&mut env, dst);
    local::copy_move_opts(&p, &d, mv != 0, conflict_mode) as jboolean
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

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_ultraPutHash<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, hash: jlong, data: JByteArray<'a>,
) -> jboolean {
    if let Ok(bytes) = env.convert_byte_array(&data) {
        thumb::ultra_put_hash(hash as u64, &bytes) as jboolean
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_ultraHasHash<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>, hash: jlong,
) -> jboolean {
    thumb::ultra_has_hash(hash as u64) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbCacheFlags<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>, hash: jlong,
) -> jint {
    thumb::thumb_cache_flags(hash as u64) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_microPutHash<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, hash: jlong, data: JByteArray<'a>,
) -> jboolean {
    if let Ok(bytes) = env.convert_byte_array(&data) {
        thumb::micro_put_hash(hash as u64, &bytes) as jboolean
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbFlush<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>,
) {
    thumb::thumb_flush();
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbSetWarmPaused<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>, paused: jboolean,
) {
    thumb::thumb_set_warm_paused(paused != 0);
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbWarmGeneration<'a>(
    _env: JNIEnv<'a>, _: JClass<'a>,
) -> jlong {
    thumb::thumb_warm_generation() as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbWarmExifBatch<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, items: JString<'a>,
) -> jint {
    let s = to_str(&mut env, items);
    thumb::thumb_warm_exif_batch(&s)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_thumbWarmExifBatchGen<'a>(
    mut env: JNIEnv<'a>, _: JClass<'a>, items: JString<'a>, expected_gen: jlong,
) -> jint {
    let s = to_str(&mut env, items);
    thumb::thumb_warm_exif_batch_gen(&s, expected_gen as u64)
}

fn fill_direct_buffer_impl<'a>(
    env: &JNIEnv<'a>,
    hashes: &JLongArray<'a>,
    max_count: usize,
    tile_dim: jint,
    direct_buf: &JByteBuffer<'a>,
    out_hit_mask: &JByteArray<'a>,
) -> jint {
    let n_h = env.get_array_length(hashes).unwrap_or(0).max(0) as usize;
    let n_m = env.get_array_length(out_hit_mask).unwrap_or(0).max(0) as usize;
    let n = max_count.min(n_h).min(n_m);
    if n == 0 || (tile_dim != 32 && tile_dim != 64) {
        return 0;
    }
    let Ok(ptr) = env.get_direct_buffer_address(direct_buf) else {
        return 0;
    };
    let Ok(cap) = env.get_direct_buffer_capacity(direct_buf) else {
        return 0;
    };
    if ptr.is_null() || cap == 0 {
        return 0;
    }
    let dst_slice = unsafe { std::slice::from_raw_parts_mut(ptr, cap) };

    if n <= 256 {
        let mut h_stack = [0i64; 256];
        if env.get_long_array_region(hashes, 0, &mut h_stack[..n]).is_err() {
            return 0;
        }
        let mut u_stack = [0u64; 256];
        for i in 0..n {
            u_stack[i] = h_stack[i] as u64;
        }
        let mut m_stack = [0u8; 256];
        let hits = thumb::fill_direct_buffer_bytes(
            tile_dim as usize,
            &u_stack[..n],
            dst_slice,
            &mut m_stack[..n],
        );
        let m_i8 = unsafe { std::slice::from_raw_parts(m_stack.as_ptr() as *const i8, n) };
        if env.set_byte_array_region(out_hit_mask, 0, m_i8).is_err() {
            return 0;
        }
        return hits;
    }

    let item_bytes = (tile_dim as usize) * (tile_dim as usize) * 2;
    let max_by_cap = cap / item_bytes;
    let effective_n = n.min(max_by_cap);
    if effective_n == 0 {
        return 0;
    }
    let mut h_buf = vec![0i64; effective_n];
    if env.get_long_array_region(hashes, 0, &mut h_buf).is_err() {
        return 0;
    }
    let u_hashes: Vec<u64> = h_buf.iter().map(|&v| v as u64).collect();
    let mut m_buf = vec![0u8; n];
    let hits = thumb::fill_direct_buffer_bytes(
        tile_dim as usize,
        &u_hashes,
        dst_slice,
        &mut m_buf[..effective_n],
    );
    let m_i8: Vec<i8> = m_buf.iter().map(|&b| b as i8).collect();
    if env.set_byte_array_region(out_hit_mask, 0, &m_i8).is_err() {
        return 0;
    }
    hits
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_fillDirectBufferFromMmap<'a>(
    env: JNIEnv<'a>,
    _: JClass<'a>,
    hashes: JLongArray<'a>,
    tile_dim: jint,
    direct_buf: JByteBuffer<'a>,
    out_hit_mask: JByteArray<'a>,
) -> jint {
    fill_direct_buffer_impl(&env, &hashes, usize::MAX, tile_dim, &direct_buf, &out_hit_mask)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_fillDirectBufferFromMmapCount<'a>(
    env: JNIEnv<'a>,
    _: JClass<'a>,
    hashes: JLongArray<'a>,
    count: jint,
    tile_dim: jint,
    direct_buf: JByteBuffer<'a>,
    out_hit_mask: JByteArray<'a>,
) -> jint {
    let limit = count.max(0) as usize;
    fill_direct_buffer_impl(&env, &hashes, limit, tile_dim, &direct_buf, &out_hit_mask)
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_fillAtlasFromMmap<'a>(
    env: JNIEnv<'a>,
    _: JClass<'a>,
    hashes: JLongArray<'a>,
    dst_slots: JIntArray<'a>,
    atlas_bitmap: JObject<'a>,
    tile_dim: jint,
    out_hit_mask: JByteArray<'a>,
) -> jint {
    #[cfg(target_os = "android")]
    {
        let n_h = env.get_array_length(&hashes).unwrap_or(0).max(0) as usize;
        let n_s = env.get_array_length(&dst_slots).unwrap_or(0).max(0) as usize;
        let n_m = env.get_array_length(&out_hit_mask).unwrap_or(0).max(0) as usize;
        let n = n_h.min(n_s).min(n_m);
        if n == 0 || (tile_dim != 32 && tile_dim != 64) {
            return 0;
        }
        let mut h_buf = vec![0i64; n];
        let mut s_buf = vec![0i32; n];
        if env.get_long_array_region(&hashes, 0, &mut h_buf).is_err()
            || env.get_int_array_region(&dst_slots, 0, &mut s_buf).is_err()
        {
            return 0;
        }
        let u_hashes: Vec<u64> = h_buf.iter().map(|&v| v as u64).collect();
        let mut m_buf = vec![0u8; n];

        let mut info = android_bmp::AndroidBitmapInfo {
            width: 0,
            height: 0,
            stride: 0,
            format: 0,
            flags: 0,
        };
        let raw_env = env.get_raw() as *mut std::ffi::c_void;
        let raw_bmp = atlas_bitmap.as_raw() as *mut std::ffi::c_void;
        let rc = unsafe { android_bmp::AndroidBitmap_getInfo(raw_env, raw_bmp, &mut info) };
        if rc != 0
            || info.format != android_bmp::ANDROID_BITMAP_FORMAT_RGB_565
            || info.width < tile_dim as u32
            || info.height < tile_dim as u32
        {
            return 0;
        }
        let mut pixels_ptr: *mut std::ffi::c_void = std::ptr::null_mut();
        if unsafe { android_bmp::AndroidBitmap_lockPixels(raw_env, raw_bmp, &mut pixels_ptr) } != 0
            || pixels_ptr.is_null()
        {
            return 0;
        }
        let total_bytes = (info.stride as usize) * (info.height as usize);
        let dst_pixels =
            unsafe { std::slice::from_raw_parts_mut(pixels_ptr as *mut u8, total_bytes) };
        let atlas_cols = (info.width as usize) / (tile_dim as usize);
        let hits = thumb::fill_atlas_bytes(
            tile_dim as usize,
            &u_hashes,
            &s_buf,
            dst_pixels,
            info.stride as usize,
            atlas_cols,
            &mut m_buf,
        );
        unsafe {
            android_bmp::AndroidBitmap_unlockPixels(raw_env, raw_bmp);
        }
        let m_i8: Vec<i8> = m_buf.iter().map(|&b| b as i8).collect();
        let _ = env.set_byte_array_region(&out_hit_mask, 0, &m_i8);
        hits
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (env, hashes, dst_slots, atlas_bitmap, tile_dim, out_hit_mask);
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_shinsuke_filemanager_FmCore_microGetIntoBitmap<'a>(
    env: JNIEnv<'a>,
    _: JClass<'a>,
    hash: jlong,
    dst_bitmap: JObject<'a>,
) -> jboolean {
    #[cfg(target_os = "android")]
    {
        let mut info = android_bmp::AndroidBitmapInfo {
            width: 0,
            height: 0,
            stride: 0,
            format: 0,
            flags: 0,
        };
        let raw_env = env.get_raw() as *mut std::ffi::c_void;
        let raw_bmp = dst_bitmap.as_raw() as *mut std::ffi::c_void;
        if unsafe { android_bmp::AndroidBitmap_getInfo(raw_env, raw_bmp, &mut info) } != 0
            || info.format != android_bmp::ANDROID_BITMAP_FORMAT_RGB_565
            || info.width != 64
            || info.height != 64
        {
            return 0;
        }
        let mut pixels_ptr: *mut std::ffi::c_void = std::ptr::null_mut();
        if unsafe { android_bmp::AndroidBitmap_lockPixels(raw_env, raw_bmp, &mut pixels_ptr) } != 0
            || pixels_ptr.is_null()
        {
            return 0;
        }
        let total_bytes = (info.stride as usize) * (info.height as usize);
        let dst_pixels =
            unsafe { std::slice::from_raw_parts_mut(pixels_ptr as *mut u8, total_bytes) };
        let ok = thumb::micro_get_into_slice(hash as u64, dst_pixels, info.stride as usize);
        unsafe {
            android_bmp::AndroidBitmap_unlockPixels(raw_env, raw_bmp);
        }
        ok as jboolean
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (env, hash, dst_bitmap);
        0
    }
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