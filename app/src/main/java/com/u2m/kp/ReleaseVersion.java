package com.u2m.kp;

final class ReleaseVersion {
    private ReleaseVersion() {}

    static boolean isNewer(String published, String installed) {
        String[] next = published.split("[.]");
        String[] current = installed.split("[.]");
        for (int i = 0; i < Math.max(next.length, current.length); i++) {
            int a = i < next.length ? Integer.parseInt(next[i]) : 0;
            int b = i < current.length ? Integer.parseInt(current[i]) : 0;
            if (a != b) return a > b;
        }
        return false;
    }
}
