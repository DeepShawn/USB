#include "paint.hpp"
#include <jni.h>

// Render a bounded decorative background only. Text and actions remain in Compose.
extern "C" JNIEXPORT jintArray JNICALL
Java_io_github_deepshawn_usb_ui_GlassHeader_render(
        JNIEnv* env, jobject, jint width, jint height, jint base, jint accent, jint secondary) {
    if (width < 64 || height < 32 || width > 1024 || height > 384) return nullptr;
    try {
        liquidui::Paint paint;
        paint.begin(width, height, 1, liquidui::rgb(base));
        const auto bounds = paint.bounds();
        paint.gradient(bounds, 0, 115, {
            {liquidui::rgb(base), 0},
            {liquidui::rgb(accent), .58f},
            {liquidui::rgb(secondary), 1},
        });
        paint.glass(bounds.inset(6, 6), 24, liquidui::rgb(base, .66f));
        const auto count = width * height;
        auto result = env->NewIntArray(count);
        if (result) env->SetIntArrayRegion(result, 0, count, reinterpret_cast<const jint*>(paint.pixels()));
        return result;
    } catch (...) {
        return nullptr;
    }
}
