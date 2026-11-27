package com.u2m.kp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

public class TabletSitesSyncTest {

    @Test
    public void parsesHostsFromServerResponse() {
        List<String> hosts = TabletSitesSync.parseHosts(
                "{\"ok\":true,\"hosts\":[\"u2mkst.github.io\",\"u2math.co.kr\", \"naver.com\"],\"updatedAt\":123}");
        assertEquals(Arrays.asList("u2mkst.github.io", "u2math.co.kr", "naver.com"), hosts);
    }

    @Test
    public void emptyListIsEmptyNotNull() {
        List<String> hosts = TabletSitesSync.parseHosts("{\"hosts\":[]}");
        assertTrue(hosts != null && hosts.isEmpty());
    }

    @Test
    public void malformedOrMissingReturnsNullSoOldListIsKept() {
        assertNull(TabletSitesSync.parseHosts(null));
        assertNull(TabletSitesSync.parseHosts(""));
        assertNull(TabletSitesSync.parseHosts("<html>error</html>"));
        assertNull(TabletSitesSync.parseHosts("{\"error\":\"unavailable\"}"));
        assertNull(TabletSitesSync.parseHosts("{\"hosts\":\"naver.com\"}"));
    }

    @Test
    public void serverListIsAppliedThroughPolicyAndBadEntriesAreDropped() {
        SiteAccessPolicy policy = new SiteAccessPolicy();
        policy.setAllowedHosts(TabletSitesSync.parseHosts(
                "{\"hosts\":[\"u2math.co.kr\",\"co.kr\",\"javascript:alert(1)\",\"https://WWW.Naver.com/x\"]}"));
        assertTrue(policy.isAllowed("https://u2mkst.github.io/home/start.html")); // 우리 사이트는 항상
        assertTrue(policy.isAllowed("https://swgwanggyo.u2math.co.kr/Login"));
        assertTrue(policy.isAllowed("https://m.naver.com/"));
        assertFalse(policy.isAllowed("https://anything.co.kr/")); // 공용 도메인 항목은 버려짐
        assertFalse(policy.isAllowed("https://student.mathflat.com/")); // 서버 목록에서 빠진 기본 사이트는 막힘
    }

    @Test
    public void emptyServerListStillKeepsCoreSite() {
        SiteAccessPolicy policy = new SiteAccessPolicy();
        policy.setAllowedHosts(TabletSitesSync.parseHosts("{\"hosts\":[]}"));
        assertTrue(policy.isAllowed("https://u2mkst.github.io/home/login"));
        assertFalse(policy.isAllowed("https://u2math.co.kr/"));
    }
}
