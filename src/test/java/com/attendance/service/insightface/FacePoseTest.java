package com.attendance.service.insightface;

import com.attendance.entity.EmployeeFaceSample.Pose;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Per-angle quality limits for uploaded face photos and AUTO pose classification. */
class FacePoseTest {

    private static InsightFaceSettings settings() {
        InsightFaceSettings s = new InsightFaceSettings();
        ReflectionTestUtils.setField(s, "sampleMinDetScore", 0.70);
        ReflectionTestUtils.setField(s, "sampleMinFaceSize", 112.0);
        ReflectionTestUtils.setField(s, "sampleMaxYaw", 35.0);
        ReflectionTestUtils.setField(s, "sampleMaxPitch", 30.0);
        ReflectionTestUtils.setField(s, "sampleMinBlur", 2.0);
        ReflectionTestUtils.setField(s, "sampleSideMaxYaw", 65.0);
        ReflectionTestUtils.setField(s, "sampleUpDownMaxPitch", 45.0);
        return s;
    }

    private static DetectedFace face(Double yaw, Double pitch) {
        return new DetectedFace(TestVectors.random(7, 16), 0.9, new float[]{0, 0, 200, 200}, 200.0, yaw, pitch, 6.0);
    }

    private static boolean ok(Pose pose, Double yaw, Double pitch) {
        return FaceQuality.assessEnrollment(List.of(face(yaw, pitch)), settings().samplePolicy(pose)).ok();
    }

    @Test
    void sidePhotosAllowLargerTurn() {
        assertFalse(ok(Pose.FRONT, 50.0, 0.0), "front photo turned 50° is rejected");
        assertFalse(ok(Pose.OTHER, -50.0, 0.0));
        assertTrue(ok(Pose.LEFT, 50.0, 0.0));
        assertTrue(ok(Pose.RIGHT, -60.0, 0.0));
        assertFalse(ok(Pose.RIGHT, 80.0, 0.0), "full profile is still rejected");
        assertFalse(ok(Pose.LEFT, 0.0, 40.0), "side slot does not relax the tilt");
    }

    @Test
    void upDownPhotosAllowLargerTilt() {
        assertFalse(ok(Pose.FRONT, 0.0, 40.0));
        assertTrue(ok(Pose.UP, 0.0, 40.0));
        assertTrue(ok(Pose.DOWN, 0.0, -40.0));
        assertFalse(ok(Pose.DOWN, 50.0, 0.0), "up/down slot does not relax the turn");
    }

    @Test
    void autoAllowsBothAndClassifies() {
        assertTrue(ok(Pose.AUTO, 55.0, 0.0));
        assertTrue(ok(Pose.AUTO, 0.0, -40.0));
        assertEquals(Pose.FRONT, FaceSampleService.classifyPose(face(10.0, -8.0)));
        assertEquals(Pose.FRONT, FaceSampleService.classifyPose(face(null, null)));
        assertEquals(Pose.OTHER, FaceSampleService.classifyPose(face(40.0, 0.0)));
    }

    @Test
    void parseIsLenient() {
        assertEquals(Pose.LEFT, Pose.parse(" left "));
        assertEquals(Pose.OTHER, Pose.parse(null));
        assertEquals(Pose.OTHER, Pose.parse("sideways"));
    }
}
