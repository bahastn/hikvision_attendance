package com.attendance.service;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Camera face-library photos: keep real images, unwrap multipart answers, never store XML as a .jpg. */
class FacePictureExtractTest {

    private static byte[] fakeJpeg() {
        byte[] jpeg = new byte[300];
        jpeg[0] = (byte) 0xFF;
        jpeg[1] = (byte) 0xD8;
        jpeg[2] = (byte) 0xFF;
        jpeg[3] = (byte) 0xE0;
        for (int i = 4; i < 298; i++) {
            jpeg[i] = (byte) (i % 200);
        }
        jpeg[298] = (byte) 0xFF;
        jpeg[299] = (byte) 0xD9;
        return jpeg;
    }

    @Test
    void plainJpegIsKept() {
        byte[] jpeg = fakeJpeg();
        assertSame(jpeg, HikvisionIsapiClient.extractImage(jpeg));
        assertTrue(HikvisionIsapiClient.isImage(jpeg));
    }

    @Test
    void xmlPersonRecordIsRejected() {
        byte[] xml = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n<FaceAppendData version=\"2.0\">"
                + "<name>Azad</name><certificateNumber>19</certificateNumber></FaceAppendData>")
                .getBytes(StandardCharsets.UTF_8);
        assertFalse(HikvisionIsapiClient.isImage(xml));
        assertNull(HikvisionIsapiClient.extractImage(xml));
        assertNull(HikvisionIsapiClient.extractImage(null));
    }

    @Test
    void jpegInsideMultipartIsExtracted() throws Exception {
        byte[] jpeg = fakeJpeg();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("--boundary\r\nContent-Disposition: form-data; name=\"FaceAppendData\"\r\n\r\n"
                + "<FaceAppendData><name>x</name></FaceAppendData>\r\n--boundary\r\n"
                + "Content-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(jpeg);
        out.write("\r\n--boundary--\r\n".getBytes(StandardCharsets.UTF_8));
        assertArrayEquals(jpeg, HikvisionIsapiClient.extractImage(out.toByteArray()));
    }
}
