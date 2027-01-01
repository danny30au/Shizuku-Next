#include <atomic>
#include <cstdlib>
#include <sys/system_properties.h>

namespace android {

    int GetApiLevel() {
        static std::atomic<int> apiLevel{-1};
        const int cached = apiLevel.load(std::memory_order_relaxed);
        if (cached >= 0) return cached;

        int value = 0;
        char buf[PROP_VALUE_MAX + 1];
        if (__system_property_get("ro.build.version.sdk", buf) > 0) {
            value = static_cast<int>(strtol(buf, nullptr, 10));
        }

        apiLevel.store(value, std::memory_order_relaxed);
        return value;
    }

    int GetPreviewApiLevel() {
        static std::atomic<int> previewApiLevel{-1};
        const int cached = previewApiLevel.load(std::memory_order_relaxed);
        if (cached >= 0) return cached;

        int value = 0;
        char buf[PROP_VALUE_MAX + 1];
        if (__system_property_get("ro.build.version.preview_sdk", buf) > 0) {
            value = static_cast<int>(strtol(buf, nullptr, 10));
        }

        previewApiLevel.store(value, std::memory_order_relaxed);
        return value;
    }
}