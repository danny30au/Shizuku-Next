package rikka.shizuku.server;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.List;

public class ShizukuConfig {

    public static final int LATEST_VERSION = 2;

    public int version = LATEST_VERSION;

    public List<PackageEntry> packages = new ArrayList<>();

    public static class PackageEntry extends ConfigPackageEntry {

        public final int uid;

        public volatile int flags;

        public volatile List<String> packages;

        public PackageEntry(int uid, int flags) {
            this.uid = uid;
            this.flags = flags;
            this.packages = new ArrayList<>();
        }

        @Override
        public boolean isAllowed() {
            return (flags & ConfigManager.FLAG_ALLOWED) != 0;
        }

        @Override
        public boolean isDenied() {
            return (flags & ConfigManager.FLAG_DENIED) != 0;
        }
    }

    public ShizukuConfig() {
    }

    public ShizukuConfig(@NonNull List<PackageEntry> packages) {
        this.version = LATEST_VERSION;
        this.packages = packages;
    }
}
