package com.u2m.kp;

import java.net.URI;
import java.util.Locale;

final class StudyHistory {
    private StudyHistory() {}

    static boolean isEntry(String url) {
        if (url == null) return true;
        try {
            URI page = URI.create(url);
            String host = page.getHost();
            if (host == null) return true;
            host = host.toLowerCase(Locale.ROOT);
            boolean mathflat = host.endsWith(".mathflat.com") || host.endsWith(".mathflat.co.kr");
            boolean u2m = host.endsWith(".u2math.co.kr");
            boolean academy = host.equals("u2mkst.github.io");
            if (!mathflat && !u2m && !academy) return false;
            String path = page.getPath();
            String fragment = page.getFragment();
            if (fragment != null && fragment.startsWith("/")) {
                path = fragment.split("[?]", 2)[0];
            }
            if (mathflat && (path.isEmpty() || path.equals("/"))) return true;
            for (String segment : path.toLowerCase(Locale.ROOT).split("/")) {
                if (segment.equals("login") || segment.equals("login.html") ||
                        segment.equals("signin") || segment.equals("sign-in") ||
                        segment.equals("logout") || segment.equals("auth")) return true;
            }
            return false;
        } catch (IllegalArgumentException invalidUrl) {
            return true;
        }
    }
}
