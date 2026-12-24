#include <sys/system_properties.h>
#include <atomic>
#include <cstdlib>
#include <cstring>
#include <climits>
#include <fcntl.h>
#include <unistd.h>

namespace android {

    int GetApiLevel() {
        static std::atomic<int> apiLevel{-1};
        int cached = apiLevel.load(std::memory_order_relaxed);
        if (cached >= 0) return cached;

        int value = 0;
        char buf[PROP_VALUE_MAX + 1];
        if (__system_property_get("ro.build.version.sdk", buf) > 0)
            value = atoi(buf);

        apiLevel.store(value, std::memory_order_relaxed);
        return value;
    }

    int GetPreviewApiLevel() {
        static std::atomic<int> previewApiLevel{-1};
        int cached = previewApiLevel.load(std::memory_order_relaxed);
        if (cached >= 0) return cached;

        int value = 0;
        char buf[PROP_VALUE_MAX + 1];
        if (__system_property_get("ro.build.version.preview_sdk", buf) > 0)
            value = atoi(buf);

        previewApiLevel.store(value, std::memory_order_relaxed);
        return value;
    }
}