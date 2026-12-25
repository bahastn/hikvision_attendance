package com.attendance.service;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdPictureSearchParseTest {

    private static String item(String start, String uri, String descriptor) {
        return "<searchMatchItem><sourceID>{0}</sourceID><trackID>103</trackID>"
                + "<timeSpan><startTime>" + start + "</startTime><endTime>" + start + "</endTime></timeSpan>"
                + "<mediaSegmentDescriptor><contentType>picture</contentType><codecType>jpeg</codecType>"
                + "<playbackURI>" + uri + "</playbackURI></mediaSegmentDescriptor>"
                + "<metadataMatches><metadataDescriptor>" + descriptor + "</metadataDescriptor></metadataMatches>"
                + "</searchMatchItem>";
    }

    @Test
    void parsesItemsOfAnyNamespace() {
        String xml = "<?xml version=\"1.0\"?><CMSearchResult version=\"2.0\" xmlns=\"http://www.hikvision.com/ver20/XMLSchema\">"
                + "<searchID>{1}</searchID><responseStatus>true</responseStatus>"
                + "<responseStatusStrg>MORE</responseStatusStrg><numOfMatches>3</numOfMatches><matchList>"
                + item("2026-12-21T12:01:30Z", "rtsp://10.0.0.9/Streaming/tracks/103/?starttime=20261221T120130Z&amp;"
                        + "endtime=20261221T120130Z&amp;name=ch01_20261221150130_FACE_SNAP&amp;size=11512",
                        "recordType.meta.hikvision.com/faceSnap")
                + item("2026-12-21T12:01:30Z", "rtsp://10.0.0.9/Streaming/tracks/103/?starttime=20261221T120130Z&amp;"
                        + "endtime=20261221T120130Z&amp;name=ch01_20261221150130_BACKGROUND&amp;size=303256",
                        "recordType.meta.hikvision.com/faceSnap")
                + item("2022-10-25T11:26:30Z", "http://10.0.0.9/ISAPI/Streaming/tracks/103/?starttime=20221025T112630Z&amp;"
                        + "endtime=20221025T112630Z&amp;name=ch01_00000000000000034@20221025132630_AB9999AC&amp;size=195434",
                        "recordType.meta.hikvision.com/vehicleDetection")
                + "</matchList></CMSearchResult>";

        List<HikvisionIsapiClient.SdPicture> items = HikvisionIsapiClient.parseSdSearchResult(xml);

        assertEquals(3, items.size());
        HikvisionIsapiClient.SdPicture face = items.get(0);
        assertEquals("ch01_20261221150130_FACE_SNAP", face.name);
        assertEquals(11512, face.size);
        assertEquals("facesnap", face.descriptor);
        assertEquals(Boolean.TRUE, face.faceByName());
        assertEquals(LocalDateTime.of(2026, 12, 21, 15, 1, 30), face.nameTime);
        assertEquals(LocalDateTime.of(2026, 12, 21, 12, 1, 30), face.zTime);
        assertTrue(face.playbackUri.contains("&name=ch01_20261221150130_FACE_SNAP&size="));

        assertEquals(Boolean.FALSE, items.get(1).faceByName());

        HikvisionIsapiClient.SdPicture other = items.get(2);
        assertNull(other.faceByName());
        assertEquals(LocalDateTime.of(2022, 10, 25, 13, 26, 30), other.nameTime);
    }

    @Test
    void noMatchesGivesEmptyList() {
        String xml = "<CMSearchResult><searchID>{1}</searchID><responseStatus>false</responseStatus>"
                + "<responseStatusStrg>NO MATCHES</responseStatusStrg><numOfMatches>0</numOfMatches></CMSearchResult>";
        assertTrue(HikvisionIsapiClient.parseSdSearchResult(xml).isEmpty());
    }
}
