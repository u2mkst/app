package com.u2m.kp;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 선생님이 마스터 화면에서 정한 "열 수 있는 사이트" 목록을 서버에서 받아 SiteAccessPolicy에 적용한다.
 *
 * - 받아 온 목록은 기기에 저장해 두고, 앱을 켤 때 먼저 그걸 적용한다(인터넷이 없어도 마지막 목록 유지).
 * - 저장된 목록도 없으면 SiteAccessPolicy의 내장 기본 목록을 그대로 쓴다.
 * - 서버가 실패하거나 이상한 응답을 줘도 기존 목록을 건드리지 않는다.
 */
final class TabletSitesSync {

    static final String URL =
            "https://kst-backend-yhwings21-4601s-projects.vercel.app/api/weather?data=tablet-sites";

    private static final String PREFS = "kp_tablet_sites";
    private static final String KEY_HOSTS = "hosts";
    private static final int MAX_BODY_CHARS = 64 * 1024;

    private static final Pattern HOSTS_ARRAY = Pattern.compile("\"hosts\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern JSON_STRING = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");

    private TabletSitesSync() {}

    /**
     * 서버 응답 JSON에서 hosts 배열의 문자열들을 꺼낸다. 형식이 맞지 않으면 null
     * (호출하는 쪽은 null이면 기존 목록을 그대로 둔다). 각 항목의 유효성은 SiteAccessPolicy가 다시 검사한다.
     */
    static List<String> parseHosts(String json) {
        if (json == null) return null;
        Matcher array = HOSTS_ARRAY.matcher(json);
        if (!array.find()) return null;
        List<String> out = new ArrayList<>();
        Matcher item = JSON_STRING.matcher(array.group(1));
        while (item.find()) out.add(item.group(1));
        return out;
    }

    /** 앱을 켤 때: 마지막으로 받아 둔 목록을 적용한다(없으면 아무것도 하지 않는다 = 내장 기본 목록). */
    static void loadCached(Context context, SiteAccessPolicy policy) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String saved = prefs.getString(KEY_HOSTS, null);
            if (saved == null || saved.trim().isEmpty()) return;
            policy.setAllowedHosts(Arrays.asList(saved.split("\n")));
        } catch (Exception ignored) {
            // 저장된 값을 못 읽으면 기본 목록을 그대로 쓴다.
        }
    }

    /** 서버에서 최신 목록을 받아 적용하고 저장한다. 백그라운드 스레드에서 돌고, 실패하면 조용히 끝난다. */
    static void refreshAsync(Context context, SiteAccessPolicy policy) {
        final Context appContext = context.getApplicationContext();
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(URL).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                conn.setRequestProperty("Accept", "application/json");
                if (conn.getResponseCode() != 200) return;

                String body = readLimited(conn.getInputStream());
                List<String> hosts = parseHosts(body);
                if (hosts == null) return;

                policy.setAllowedHosts(hosts);
                StringBuilder saved = new StringBuilder();
                for (String h : policy.getAllowedHosts()) {
                    if (saved.length() > 0) saved.append('\n');
                    saved.append(h);
                }
                appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putString(KEY_HOSTS, saved.toString()).apply();
            } catch (Exception ignored) {
                // 인터넷이 없거나 서버가 응답하지 않으면 지금 목록을 그대로 쓴다.
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "kp-sites-sync").start();
    }

    private static String readLimited(InputStream in) throws java.io.IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[2048];
            int n;
            while ((n = reader.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > MAX_BODY_CHARS) throw new java.io.IOException("response too large");
            }
        }
        return sb.toString();
    }
}
