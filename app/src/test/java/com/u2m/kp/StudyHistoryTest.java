package com.u2m.kp;

import org.junit.Test;
import static org.junit.Assert.*;

public class StudyHistoryTest {
    @Test public void skipLoginAndRedirects() {
        assertTrue(StudyHistory.isEntry("https://campus.u2math.co.kr/Login/Index?returnUrl=/Mypage/MyMenu"));
        assertTrue(StudyHistory.isEntry("https://campus.u2math.co.kr/Login/Go?info=example"));
        assertTrue(StudyHistory.isEntry("https://student.mathflat.com/"));
        assertTrue(StudyHistory.isEntry("https://student.mathflat.com/#/login?next=/student"));
        assertTrue(StudyHistory.isEntry("https://student.mathflat.com/sign-in"));
        assertTrue(StudyHistory.isEntry("https://u2mkst.github.io/home/login.html#guest-u2m"));
    }

    @Test public void preserveStudyNavigation() {
        assertFalse(StudyHistory.isEntry("https://campus.u2math.co.kr/Mypage/MyMenu"));
        assertFalse(StudyHistory.isEntry("https://campus.u2math.co.kr/Study/List?next=/Login/Index"));
        assertFalse(StudyHistory.isEntry("https://student.mathflat.com/student/worksheet/42"));
        assertFalse(StudyHistory.isEntry("https://student.mathflat.com/#/student/home"));
    }
}
