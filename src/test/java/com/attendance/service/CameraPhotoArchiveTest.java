package com.attendance.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CameraPhotoArchiveTest {

    private static final String FC_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <FCSearchResult>
              <searchID>1</searchID>
              <responseStatusStrg>OK</responseStatusStrg>
              <numOfMatches>2</numOfMatches>
              <MatchList>
                <MatchElement>
                  <snapTime>2026-12-20T08:01:02+03:00</snapTime>
                  <snapPicURL>http://10.0.0.5/picture/snap1?a=1&amp;b=2</snapPicURL>
                  <similarity>0</similarity>
                </MatchElement>
                <MatchElement>
                  <snapTime>2026-12-20T08:05:00+03:00</snapTime>
                  <snapPicURL>http://10.0.0.5/picture/snap2</snapPicURL>
                  <facePicURL>http://10.0.0.5/picture/face2</facePicURL>
                  <PID>77</PID>
                  <name>Ali Hassan</name>
                  <certificateNumber>EMP-001</certificateNumber>
                  <similarity>92</similarity>
                </MatchElement>
              </MatchList>
            </FCSearchResult>
            """;

    @Test
    void parserKeepsUnmatchedElementsAsUnknownWhenAsked() {
        List<HikvisionIsapiClient.FaceComparison> all = HikvisionIsapiClient.parseFcSearchResult(FC_XML, true);
        assertThat(all).hasSize(2);

        HikvisionIsapiClient.FaceComparison unknown = all.get(0);
        assertThat(unknown.known).isFalse();
        assertThat(unknown.name).isNull();
        assertThat(unknown.certificateNumber).isNull();
        assertThat(unknown.snapPicUrl).isEqualTo("http://10.0.0.5/picture/snap1?a=1&b=2");

        HikvisionIsapiClient.FaceComparison known = all.get(1);
        assertThat(known.known).isTrue();
        assertThat(known.certificateNumber).isEqualTo("EMP-001");
        assertThat(known.pid).isEqualTo("77");
        assertThat(known.facePicUrl).isEqualTo("http://10.0.0.5/picture/face2");
        assertThat(known.similarity).isEqualTo(92.0);
    }

    @Test
    void attendanceParserStillDropsUnmatchedElements() {
        List<HikvisionIsapiClient.FaceComparison> matches = HikvisionIsapiClient.parseFcSearchResult(FC_XML, false);
        assertThat(matches).hasSize(1);
        assertThat(matches.get(0).known).isTrue();
        assertThat(matches.get(0).name).isEqualTo("Ali Hassan");
    }

    @Test
    void resolveRejectsTraversalAndAbsolutePaths() {
        Path base = Paths.get("target", "archive-test").toAbsolutePath().normalize();
        assertThat(CameraPhotoService.resolveUnder(base, "../secret.jpg")).isEmpty();
        assertThat(CameraPhotoService.resolveUnder(base, "2026-12-20/1/../../../etc/passwd")).isEmpty();
        assertThat(CameraPhotoService.resolveUnder(base, base.getRoot().resolve("etc/passwd").toString())).isEmpty();
        assertThat(CameraPhotoService.resolveUnder(base, "")).isEmpty();
        assertThat(CameraPhotoService.resolveUnder(base, null)).isEmpty();
        assertThat(CameraPhotoService.resolveUnder(base, "2026-12-20/1/a.jpg"))
                .hasValueSatisfying(p -> assertThat(p.startsWith(base)).isTrue());
    }

    @Test
    void fileNameComponentsAreSanitized() {
        assertThat(CameraPhotoService.sanitizeComponent("../../etc/passwd")).isEqualTo("etc-passwd");
        assertThat(CameraPhotoService.sanitizeComponent("a/b\\c:d")).isEqualTo("a-b-c-d");
        assertThat(CameraPhotoService.sanitizeComponent("..")).isEqualTo("x");
        assertThat(CameraPhotoService.sanitizeComponent(null)).isEqualTo("x");
        assertThat(CameraPhotoService.sanitizeComponent("عونی")).isEqualTo("x");

        String path = CameraPhotoService.relativePath(LocalDateTime.of(2026, 12, 20, 8, 1, 2), 3L, false,
                "../../evil", "ab/../cd", "_face");
        assertThat(path).isEqualTo("2026-12-20/3/080102_unknown_evil_ab-cd_face.jpg");
        assertThat(path).doesNotContain("..");
    }
}
