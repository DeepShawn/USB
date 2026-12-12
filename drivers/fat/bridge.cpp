#include "ff.h"
#include "diskio.h"
#include <jni.h>
#include <array>
#include <cstdint>
#include <mutex>

namespace {
constexpr int maxTransfer = 1 << 20;
constexpr int maxPath = 2048;
std::mutex volumeMutex; // Upstream has one process-wide mount slot.
struct Request;
thread_local Request *current = nullptr;

void fail(JNIEnv *env, const char *message) {
    if (env->ExceptionCheck()) return;
    auto type = env->FindClass("java/io/IOException");
    if (type) env->ThrowNew(type, message);
}

struct Request {
    JNIEnv *env;
    jobject disk;
    jint bytes;
    jmethodID readBlocks = nullptr;
    int budget = 32768;
    FATFS fs{};
    std::array<TCHAR, maxPath + 1> path{};
    std::unique_lock<std::mutex> lock{volumeMutex, std::defer_lock};

    Request(JNIEnv *env, jobject disk, jint sectorSize) : env(env), disk(disk), bytes(sectorSize) {}
    Request(const Request &) = delete;

    bool mount(jstring value) {
        if (current || !disk || !value || bytes < 512 || bytes > 4096 || (bytes & (bytes - 1))) return false;
        const auto length = env->GetStringLength(value);
        if (length < 1 || length > maxPath) return false;
        env->GetStringRegion(value, 0, length, path.data());
        if (env->ExceptionCheck() || path[0] != '/') return false;
        auto type = env->GetObjectClass(disk);
        if (!type) return false;
        readBlocks = env->GetMethodID(type, "read", "(JI)[B");
        if (!readBlocks) return false;

        lock.lock();
        current = this;
        return f_mount(&fs, path.data(), 1) == FR_OK && fs.volbase == 0 &&
               (fs.fs_type == FS_FAT32 || fs.fs_type == FS_EXFAT);
    }

    ~Request() {
        if (current == this) {
            f_mount(nullptr, path.data(), 0);
            current = nullptr;
        }
    }
};
} // namespace

extern "C" DSTATUS disk_status(BYTE drive) {
    return drive == 0 && current ? STA_PROTECT : STA_NOINIT;
}

extern "C" DSTATUS disk_initialize(BYTE drive) { return disk_status(drive); }

extern "C" DRESULT disk_ioctl(BYTE drive, BYTE op, void *out) {
    if (drive || !current || !out || op != GET_SECTOR_SIZE) return RES_PARERR;
    *static_cast<WORD *>(out) = static_cast<WORD>(current->bytes);
    return RES_OK;
}

extern "C" DRESULT disk_read(BYTE drive, BYTE *dst, LBA_t sector, UINT count) {
    auto *r = current;
    if (drive || !r || !dst || !count || count > maxTransfer / static_cast<UINT>(r->bytes) ||
        sector > INT64_MAX || --r->budget < 0) return RES_ERROR;
    auto *env = r->env;
    if (env->ExceptionCheck()) return RES_ERROR;
    const auto length = static_cast<jsize>(count * r->bytes);
    auto data = static_cast<jbyteArray>(env->CallObjectMethod(
        r->disk, r->readBlocks, static_cast<jlong>(sector), static_cast<jint>(count)));
    if (env->ExceptionCheck() || !data) return RES_ERROR;
    const bool valid = env->GetArrayLength(data) == length;
    if (valid) env->GetByteArrayRegion(data, 0, length, reinterpret_cast<jbyte *>(dst));
    env->DeleteLocalRef(data);
    return valid && !env->ExceptionCheck() ? RES_OK : RES_ERROR;
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_deepshawn_usb_vfs_FatBridge_list(
        JNIEnv *env, jobject, jobject disk, jint bytes, jstring name, jobject sink) {
    Request request(env, disk, bytes);
    if (!sink || !request.mount(name)) return fail(env, "FatFs: cannot mount volume");
    auto type = env->GetObjectClass(sink);
    if (!type) return;
    auto add = env->GetMethodID(type, "add", "(Ljava/lang/String;ZJ)V");
    if (!add) return;
    DIR dir{};
    if (f_opendir(&dir, request.path.data()) != FR_OK) return fail(env, "FatFs: cannot open directory");
    FILINFO item{};
    while (!env->ExceptionCheck()) {
        if (f_readdir(&dir, &item) != FR_OK) {
            fail(env, "FatFs: directory read failed");
            break;
        }
        if (!item.fname[0]) break;
        int length = 0;
        while (length < FF_LFN_BUF && item.fname[length]) ++length;
        auto entry = env->NewString(item.fname, length);
        if (!entry) break;
        env->CallVoidMethod(sink, add, entry, static_cast<jboolean>((item.fattrib & AM_DIR) != 0),
                            static_cast<jlong>(item.fsize));
        env->DeleteLocalRef(entry);
    }
    f_closedir(&dir);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_deepshawn_usb_vfs_FatBridge_read(
        JNIEnv *env, jobject, jobject disk, jint bytes, jstring name, jlong size, jlong offset, jbyteArray dst) {
    Request request(env, disk, bytes);
    const auto length = dst ? env->GetArrayLength(dst) : 0;
    if (length <= 0 || length > maxTransfer || offset < 0 || offset > size || size - offset < length ||
        !request.mount(name)) return fail(env, "FatFs: invalid mount or range");
    FIL file{};
    if (f_open(&file, request.path.data(), FA_READ) != FR_OK) return fail(env, "FatFs: cannot open file");
    if (f_size(&file) != static_cast<FSIZE_t>(size) || f_lseek(&file, offset) != FR_OK ||
        f_tell(&file) != static_cast<FSIZE_t>(offset)) {
        fail(env, "FatFs: size changed or seek failed");
    } else {
        std::array<BYTE, 32768> buffer{};
        for (int pos = 0; pos < length && !env->ExceptionCheck();) {
            const auto wanted = static_cast<UINT>(std::min<int>(buffer.size(), length - pos));
            UINT actual = 0;
            if (f_read(&file, buffer.data(), wanted, &actual) != FR_OK || actual != wanted) {
                fail(env, "FatFs: incomplete read");
                break;
            }
            env->SetByteArrayRegion(dst, pos, actual, reinterpret_cast<const jbyte *>(buffer.data()));
            pos += actual;
        }
    }
    f_close(&file);
}
