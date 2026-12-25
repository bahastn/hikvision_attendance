package com.attendance.service;

import com.attendance.dto.FaceEvent;
import com.attendance.entity.CameraConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Hikvision ISAPI client (no native SDK).
 *
 * - HTTP/1.1 + Digest auth (MD5 / MD5-sess / SHA-256 / SHA-256-sess) with Basic fallback
 * - Real-time events through /ISAPI/Event/notification/alertStream (multipart stream)
 * - Optional polling of /ISAPI/AccessControl/AcsEvent (access-control terminals only)
 */
@Component
@Slf4j
public class HikvisionIsapiClient {

    static {
        // Cameras use self-signed certificates. Only matters for protocol=https. LAN use only.
        System.setProperty("jdk.internal.httpclient.disableHostnameVerification", "true");
    }

    /** Receives each detected event, plus the JPEG bytes when the camera sent one (may be null). */
    public interface AlertHandler {
        void onEvent(FaceEvent event, byte[] picture);
    }

    private static final DateTimeFormatter ISO_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter ISO_OFFSET_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private static final Pattern DIGEST_PARAM = Pattern.compile("(\\w+)=(\"([^\"]*)\"|[^,\\s]*)");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_PART_BYTES = 20 * 1024 * 1024;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient httpClient = newClient(false);
    private final HttpClient httpsClient = newClient(true);

    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "isapi-watchdog");
        t.setDaemon(true);
        return t;
    });

    /** Last event time per camera (used by the polling method). */
    private final Map<Long, LocalDateTime> lastEventTimeByCamera = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /** Connectivity + credentials test using the stored camera config. */
    public boolean testIsapiConnection(CameraConfig camera) {
        try {
            HttpResponse<String> response = send(camera, "GET",
                    buildUrl(camera, "/ISAPI/System/deviceInfo"), (byte[]) null, null,
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return true;
            }
            String body = response.body() == null ? "empty"
                    : response.body().substring(0, Math.min(200, response.body().length()));
            log.warn("ISAPI test for {}:{} returned HTTP {}. Body: {}",
                    camera.getIpAddress(), camera.getPort(), response.statusCode(), body);
            return false;
        } catch (Exception e) {
            log.warn("ISAPI test failed for {}:{} -> {}: {}", camera.getIpAddress(), camera.getPort(),
                    e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }

    /** Test with explicit credentials, nothing is stored. */
    public boolean testConnectionWithCredentials(String ip, Integer port, String protocol,
                                                 String username, String password) {
        CameraConfig temp = CameraConfig.builder()
                .ipAddress(ip)
                .port(port != null ? port : 80)
                .protocol(protocol != null ? protocol : "http")
                .username(username)
                .password(password)
                .build();
        return testIsapiConnection(temp);
    }

    public boolean isReachable(CameraConfig camera) {
        return testIsapiConnection(camera);
    }

    /**
     * The camera's current clock as epoch millis (GET /ISAPI/System/time, {@code <localTime>}),
     * or empty when it cannot be read. Used to measure how far the camera clock is from the
     * server clock, because match times (snapTime) come from the camera.
     */
    public Optional<Long> getDeviceTime(CameraConfig camera) {
        try {
            HttpResponse<String> response = send(camera, "GET", buildUrl(camera, "/ISAPI/System/time"),
                    (String) null, null, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || response.body() == null) {
                log.debug("System/time on {} returned HTTP {}", camera.getIpAddress(), response.statusCode());
                return Optional.empty();
            }
            String local = findRegex(response.body(), "<localTime>\\s*([^<]+?)\\s*</localTime>");
            return Optional.ofNullable(parseTime(local));
        } catch (Exception e) {
            log.debug("Could not read the clock of {}: {}", camera.getIpAddress(), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Camera similarity as a percentage. Some firmware reports 0..1 (e.g. 0.92) instead of 0..100;
     * a real match is never below 1%, so values up to 1.0 are scaled to percent.
     */
    static Double normalizeSimilarity(Double value) {
        if (value == null || value.isNaN()) {
            return null;
        }
        return value <= 1.0 ? value * 100.0 : value;
    }

    /** Download a JPEG. urlPath may be a path ("/ISAPI/...") or a full URL returned by the camera. */
    public Optional<byte[]> downloadPicture(CameraConfig camera, String urlPath) {
        try {
            String url = urlPath.startsWith("http") ? urlPath : buildUrl(camera, urlPath);
            HttpResponse<byte[]> response = send(camera, "GET", url, (byte[]) null, null,
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 200 && response.body() != null && response.body().length > 0) {
                return Optional.of(response.body());
            }
            log.warn("Picture download {} returned HTTP {}", url, response.statusCode());
        } catch (Exception e) {
            log.warn("Failed to download picture {} from {}: {}", urlPath, camera.getIpAddress(), e.getMessage());
        }
        return Optional.empty();
    }

    /** Take a snapshot of a channel (101 = camera 1 main stream). */
    public Optional<byte[]> snapshot(CameraConfig camera, int channel) {
        return downloadPicture(camera, "/ISAPI/Streaming/channels/" + channel + "/picture");
    }

    // ------------------------------------------------------------------
    // Face library (FDLib) management
    // ------------------------------------------------------------------

    /** Result of an FDLib call. pid is set when the camera assigned a person ID. */
    public static final class FaceLibResult {
        public final boolean success;
        public final String pid;
        public final String message;

        FaceLibResult(boolean success, String pid, String message) {
            this.success = success;
            this.pid = pid;
            this.message = message;
        }
    }

    /**
     * Add a person with a face photo to a face library.
     * POST /ISAPI/Intelligent/FDLib/{lib}/picture as multipart/form-data:
     * field "FaceAppendData" (XML) + field "importImage" (JPEG).
     * The camera answers with a {@code <PID>} element identifying the new person.
     */
    public FaceLibResult addFaceToLibrary(CameraConfig camera, String libId, String name,
                                          String certificateNumber, byte[] jpeg) {
        String url = buildUrl(camera, "/ISAPI/Intelligent/FDLib/" + libId + "/picture");
        String xml = faceAppendXml(name, certificateNumber, null);
        return sendFaceMultipart(camera, "POST", url, xml, jpeg);
    }

    /**
     * Replace a person's data (and photo when jpeg != null).
     * PUT /ISAPI/Intelligent/FDLib/{lib}/picture/{pid}. With a photo the request is
     * multipart like the add; without a photo it is a plain XML body.
     */
    public FaceLibResult updateFaceInLibrary(CameraConfig camera, String libId, String pid, String name,
                                             String certificateNumber, byte[] jpeg) {
        String url = buildUrl(camera, "/ISAPI/Intelligent/FDLib/" + libId + "/picture/" + pid);
        String xml = faceAppendXml(name, certificateNumber, null);
        if (jpeg == null) {
            try {
                HttpResponse<String> response = send(camera, "PUT", url, xml, "application/xml",
                        HttpResponse.BodyHandlers.ofString());
                return parseFaceLibResponse(response.statusCode(), response.body());
            } catch (Exception e) {
                return new FaceLibResult(false, pid, e.getMessage());
            }
        }
        return sendFaceMultipart(camera, "PUT", url, xml, jpeg);
    }

    /** Remove a person from a face library. DELETE /ISAPI/Intelligent/FDLib/{lib}/picture/{pid}. */
    public FaceLibResult deleteFaceFromLibrary(CameraConfig camera, String libId, String pid) {
        String url = buildUrl(camera, "/ISAPI/Intelligent/FDLib/" + libId + "/picture/" + pid);
        try {
            HttpResponse<String> response = send(camera, "DELETE", url, (byte[]) null, null,
                    HttpResponse.BodyHandlers.ofString());
            return parseFaceLibResponse(response.statusCode(), response.body());
        } catch (Exception e) {
            return new FaceLibResult(false, pid, e.getMessage());
        }
    }

    /**
     * Download a person's face photo from a face library.
     * GET /ISAPI/Intelligent/FDLib/{lib}/picture/{pid} returns the stored JPEG.
     */
    public Optional<byte[]> downloadFacePicture(CameraConfig camera, String libId, String pid) {
        return downloadFacePicture(camera, libId, pid, null);
    }

    /**
     * Download a person's face photo, returning only real image bytes (JPEG/PNG), never XML.
     *
     * <p>Firmware differs: some cameras answer {@code GET /ISAPI/Intelligent/FDLib/{lib}/picture/{pid}}
     * with the JPEG, some with a multipart body (FaceAppendData XML + the picture), and some (e.g.
     * LC353 IP cameras) with only the person's FaceAppendData XML. So the picture URL reported by
     * FDSearch ({@code picURL}) is tried first, then that endpoint (extracting the image from a
     * multipart answer, or following a picture URL inside an XML answer).
     *
     * @param picUrl the person's picture URL from FDSearch, or null
     */
    public Optional<byte[]> downloadFacePicture(CameraConfig camera, String libId, String pid, String picUrl) {
        if (picUrl != null && !picUrl.isBlank()) {
            Optional<byte[]> image = downloadPicture(camera, picUrl.trim()).map(HikvisionIsapiClient::extractImage);
            if (image.isPresent()) {
                return image;
            }
        }
        String url = buildUrl(camera, "/ISAPI/Intelligent/FDLib/" + libId + "/picture/" + pid);
        try {
            HttpResponse<byte[]> response = send(camera, "GET", url, (byte[]) null, null,
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 200 && response.body() != null && response.body().length > 0) {
                byte[] image = extractImage(response.body());
                if (image != null) {
                    return Optional.of(image);
                }
                // Not an image: an XML answer may still point at the picture.
                String text = new String(response.body(), StandardCharsets.UTF_8);
                String inner = unescapeXml(findRegex(text,
                        "<(?:picURL|faceURL|pictureURL|facePicURL)>\\s*([^<]+?)\\s*</"));
                if (inner != null && !inner.isBlank() && !inner.trim().equals(picUrl)) {
                    Optional<byte[]> followed = downloadPicture(camera, inner.trim()).map(HikvisionIsapiClient::extractImage);
                    if (followed.isPresent()) {
                        return followed;
                    }
                }
                log.warn("Face picture for PID {} on {} is not an image (got {} bytes starting with '{}'); "
                                + "the camera did not provide the photo", pid, camera.getIpAddress(),
                        response.body().length, preview(response.body()));
                return Optional.empty();
            }
            log.debug("Face picture download for PID {} on {} returned HTTP {}",
                    pid, camera.getIpAddress(), response.statusCode());
        } catch (Exception e) {
            log.debug("Failed to download face picture PID {} from {}: {}",
                    pid, camera.getIpAddress(), e.getMessage());
        }
        return Optional.empty();
    }

    /** True when the bytes start like a JPEG or PNG file. */
    public static boolean isImage(byte[] data) {
        if (data == null || data.length < 8) {
            return false;
        }
        boolean jpeg = (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8;
        boolean png = (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G';
        return jpeg || png;
    }

    /**
     * The image inside a camera answer: the body itself when it is a JPEG/PNG, otherwise the JPEG
     * embedded in a multipart body (from the first FFD8FF marker to the last FFD9), or null.
     */
    public static byte[] extractImage(byte[] body) {
        if (body == null || body.length < 4) {
            return null;
        }
        if (isImage(body)) {
            return body;
        }
        int start = -1;
        for (int i = 0; i + 2 < body.length; i++) {
            if ((body[i] & 0xFF) == 0xFF && (body[i + 1] & 0xFF) == 0xD8 && (body[i + 2] & 0xFF) == 0xFF) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return null;
        }
        int end = body.length;
        for (int i = body.length - 2; i > start; i--) {
            if ((body[i] & 0xFF) == 0xFF && (body[i + 1] & 0xFF) == 0xD9) {
                end = i + 2;
                break;
            }
        }
        return end - start > 100 ? java.util.Arrays.copyOfRange(body, start, end) : null;
    }

    private static String preview(byte[] body) {
        String text = new String(body, 0, Math.min(body.length, 40), StandardCharsets.UTF_8);
        return text.replaceAll("[\\r\\n\\t]+", " ").replaceAll("[^\\x20-\\x7E]", "?");
    }

    // ------------------------------------------------------------------
    // Face library search (FDSearch)
    // ------------------------------------------------------------------

    /** A person stored in a face library. The pid is camera-local; certificateNumber holds the employee ID. */
    public static final class FaceLibPerson {
        public final String pid;
        public final String name;
        public final String certificateNumber;
        /** The person's picture URL reported by FDSearch (picURL), or null. */
        public final String picUrl;

        FaceLibPerson(String pid, String name, String certificateNumber) {
            this(pid, name, certificateNumber, null);
        }

        FaceLibPerson(String pid, String name, String certificateNumber, String picUrl) {
            this.pid = pid;
            this.name = name;
            this.certificateNumber = certificateNumber;
            this.picUrl = picUrl;
        }
    }

    /**
     * Every person stored in a face library (up to {@code maxResults}), or an empty list when the
     * search fails. See {@link #fetchFaceLibrary} to tell "empty library" from "camera unreachable".
     */
    public List<FaceLibPerson> searchFaceLibrary(CameraConfig camera, String libId, int maxResults) {
        return fetchFaceLibrary(camera, libId, maxResults).orElse(Collections.emptyList());
    }

    /**
     * Every person stored in a face library: POST /ISAPI/Intelligent/FDLib/FDSearch, paged.
     *
     * <p>Cameras return only a limited page per request (often 30-100 people) however large
     * {@code maxResults} is, and say {@code MORE} when there are more. This pages until the camera
     * reports the end, so large libraries are read completely. Positions start at 0 (ISAPI); if the
     * camera rejects position 0 the older 1-based request is used. People without a
     * certificateNumber are included (certificateNumber null) so they can be listed and linked.
     *
     * @return the people, or empty when the camera could not be searched at all
     */
    public Optional<List<FaceLibPerson>> fetchFaceLibrary(CameraConfig camera, String libId, int maxResults) {
        Map<String, FaceLibPerson> byPid = new LinkedHashMap<>();
        String searchId = UUID.randomUUID().toString();
        int pageSize = 50;
        int position = 0;
        boolean firstPage = true;
        for (int page = 0; page < 10_000 && byPid.size() < maxResults; page++) {
            String xml = fetchFaceLibraryPage(camera, libId, searchId, position, Math.min(pageSize, maxResults - byPid.size()));
            if (xml == null && firstPage) {
                // Some older firmware only accepts a 1-based start position.
                position = 1;
                xml = fetchFaceLibraryPage(camera, libId, searchId, position, Math.min(pageSize, maxResults));
            }
            if (xml == null) {
                if (firstPage) {
                    return Optional.empty(); // camera could not be searched
                }
                log.warn("FDSearch on {} stopped after {} people (page at position {} failed)",
                        camera.getIpAddress(), byPid.size(), position);
                break;
            }
            firstPage = false;
            int before = byPid.size();
            for (FaceLibPerson p : parseFdSearch(xml)) {
                FaceLibPerson existing = byPid.get(p.pid);
                if (existing == null || (existing.certificateNumber == null && p.certificateNumber != null)) {
                    byPid.put(p.pid, p);
                }
            }
            String status = findRegex(xml, "<responseStatusStrg>\\s*([^<]+?)\\s*</responseStatusStrg>");
            Integer num = parseInt(findRegex(xml, "<numOfMatches>\\s*([0-9]+)\\s*</numOfMatches>"));
            boolean more = status != null && status.trim().equalsIgnoreCase("MORE");
            int raw = num != null ? num : byPid.size() - before;
            if (!more || raw <= 0 || byPid.size() == before) {
                break; // end of library, or the camera ignores the position (stall guard)
            }
            position += raw;
        }
        List<FaceLibPerson> out = new ArrayList<>(byPid.values());
        return Optional.of(out.size() > maxResults ? new ArrayList<>(out.subList(0, maxResults)) : out);
    }

    /** One FDSearch page as XML, or null on a transport/HTTP error. */
    private String fetchFaceLibraryPage(CameraConfig camera, String libId, String searchId, int position, int pageSize) {
        String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<FDSearchDescription>"
                + "<FDID>" + escapeXml(libId) + "</FDID>"
                + "<startTime>1970-01-01</startTime>"
                + "<endTime>2035-12-31</endTime>"
                + "<searchID>" + escapeXml(searchId) + "</searchID>"
                + "<maxResults>" + Math.max(1, pageSize) + "</maxResults>"
                + "<searchResultPosition>" + position + "</searchResultPosition>"
                + "</FDSearchDescription>";
        try {
            HttpResponse<String> response = send(camera, "POST",
                    buildUrl(camera, "/ISAPI/Intelligent/FDLib/FDSearch"),
                    body, "application/xml", HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || response.body() == null) {
                log.warn("FDSearch on {} (position {}) returned HTTP {}", camera.getIpAddress(), position,
                        response.statusCode());
                return null;
            }
            return response.body();
        } catch (Exception e) {
            log.warn("FDSearch failed on {}: {}", camera.getIpAddress(), e.getMessage());
            return null;
        }
    }

    /** Find a person by certificate number (the employee ID sent at enrollment). */
    public Optional<FaceLibPerson> findFaceByCertificateNumber(CameraConfig camera, String libId,
                                                               String certificateNumber) {
        if (certificateNumber == null || certificateNumber.isBlank()) {
            return Optional.empty();
        }
        String wanted = certificateNumber.trim();
        return searchFaceLibrary(camera, libId, 10_000).stream()
                .filter(p -> wanted.equals(p.certificateNumber))
                .findFirst();
    }

    /**
     * FDSearch answers with one PID + name + certificateNumber block per person, possibly followed
     * by per-person modeling status blocks that repeat PID and name. Each PID becomes one person;
     * its name is the first name after the PID and its certificateNumber the first non-blank one
     * (null when the person has none).
     */
    private List<FaceLibPerson> parseFdSearch(String xml) {
        Map<String, String[]> byPid = new LinkedHashMap<>(); // pid -> {name, certificateNumber, picUrl}
        Matcher m = Pattern.compile("<(PID|name|certificateNumber|picURL|faceURL|pictureURL|facePicURL)>\\s*([^<]*?)\\s*</\\1>").matcher(xml);
        String pid = null;
        boolean nameSeen = false;
        while (m.find()) {
            String tag = m.group(1);
            String value = m.group(2);
            switch (tag) {
                case "PID" -> {
                    pid = value.isBlank() ? null : value;
                    nameSeen = false;
                    if (pid != null) {
                        byPid.putIfAbsent(pid, new String[]{null, null, null});
                    }
                }
                case "name" -> {
                    if (pid != null && !nameSeen) {
                        nameSeen = true;
                        String[] p = byPid.get(pid);
                        if (p[0] == null && !value.isBlank()) {
                            p[0] = value;
                        }
                    }
                }
                case "certificateNumber" -> {
                    if (pid != null && !value.isBlank()) {
                        String[] p = byPid.get(pid);
                        if (p[1] == null) {
                            p[1] = value;
                        }
                    }
                }
                case "picURL", "faceURL", "pictureURL", "facePicURL" -> {
                    if (pid != null && !value.isBlank()) {
                        String[] p = byPid.get(pid);
                        if (p[2] == null) {
                            p[2] = unescapeXml(value);
                        }
                    }
                }
                default -> { }
            }
        }
        List<FaceLibPerson> out = new ArrayList<>();
        byPid.forEach((k, v) -> out.add(new FaceLibPerson(k, v[0], v[1], v[2])));
        return out;
    }

    // ------------------------------------------------------------------
    // Face comparison results (FCSearch) — the camera's own match history
    // ------------------------------------------------------------------

    /** One face-comparison match recorded by the camera. */
    public static final class FaceComparison {
        public final String snapTime;
        public final long snapTimeMillis;
        public final String name;
        public final String certificateNumber;
        public final String pid;
        public final Double similarity;
        public final String facePicUrl;
        public final String snapPicUrl;
        /** True when the camera matched the face to a library person (name or ID number present). */
        public final boolean known;

        FaceComparison(String snapTime, long snapTimeMillis, String name, String certificateNumber,
                       String pid, Double similarity, String facePicUrl, String snapPicUrl) {
            this(snapTime, snapTimeMillis, name, certificateNumber, pid, similarity, facePicUrl, snapPicUrl, true);
        }

        FaceComparison(String snapTime, long snapTimeMillis, String name, String certificateNumber,
                       String pid, Double similarity, String facePicUrl, String snapPicUrl, boolean known) {
            this.known = known;
            this.snapTime = snapTime;
            this.snapTimeMillis = snapTimeMillis;
            this.name = name;
            this.certificateNumber = certificateNumber;
            this.pid = pid;
            this.similarity = similarity;
            this.facePicUrl = facePicUrl;
            this.snapPicUrl = snapPicUrl;
        }
    }

    /** One page of an FCSearch, plus the paging metadata needed to fetch the next page. */
    private static final class FaceComparisonPage {
        final List<FaceComparison> matches;   // library matches parsed from this page (may be fewer than rawCount)
        final int rawCount;                    // number of result elements the camera reported (numOfMatches)
        final boolean moreResults;             // responseStatusStrg == MORE

        FaceComparisonPage(List<FaceComparison> matches, int rawCount, boolean moreResults) {
            this.matches = matches;
            this.rawCount = rawCount;
            this.moreResults = moreResults;
        }
    }

    /**
     * Face-comparison matches recorded on the camera. POST /ISAPI/Intelligent/FDLib/FCSearch —
     * the same endpoint the camera's "Face Picture Comparison Result" page queries. This is the
     * reliable way to fetch matches on firmware that does not push faceMatch events on the
     * alertStream. One FaceComparison per captured face (the first library match in the element).
     *
     * <p>Pages through the ENTIRE result set so no match is missed: it advances
     * {@code searchResultPosition} by the camera-reported {@code numOfMatches} and keeps going
     * while {@code responseStatusStrg} is {@code MORE} (ISAPI's search paging contract), up to
     * {@code maxResults} matches in total. Passing a large {@code maxResults} therefore returns
     * every match in the window, not just the first page.
     */
    public List<FaceComparison> searchFaceComparisons(CameraConfig camera, LocalDateTime start,
                                                      LocalDateTime end, int maxResults) {
        // Lenient: on a failed page, keep what was fetched so far (the poller retries next tick).
        return searchFcPaged(camera, start, end, maxResults, false, null).faces;
    }

    /**
     * Result of {@link #searchCapturedFaces}: the faces fetched, and whether every page was
     * fetched ({@code complete == false} with {@code error} set when a page failed: HTTP error,
     * 401, timeout, ...; {@code faces} then holds the pages fetched before the failure).
     */
    public static final class CapturedFaces {
        public final List<FaceComparison> faces;
        public final boolean complete;
        public final String error;

        CapturedFaces(List<FaceComparison> faces, boolean complete, String error) {
            this.faces = faces;
            this.complete = complete;
            this.error = error;
        }
    }

    /**
     * Every face the camera captured in the window (camera time), INCLUDING faces that matched no
     * library person ({@code known == false}, name / ID number null). Used by the Camera Photos
     * archive. Same paging as {@link #searchFaceComparisons}.
     *
     * @param eventType optional {@code <eventType>} sent in the FCSearch request (e.g. "unlimit"),
     *                  for firmware that only returns library matches unless asked; null/blank = not sent
     */
    public CapturedFaces searchCapturedFaces(CameraConfig camera, LocalDateTime start,
                                             LocalDateTime end, int maxResults, String eventType) {
        return searchFcPaged(camera, start, end, maxResults, true, eventType);
    }

    private CapturedFaces searchFcPaged(CameraConfig camera, LocalDateTime start, LocalDateTime end,
                                        int maxResults, boolean includeUnmatched, String eventType) {
        List<FaceComparison> all = new ArrayList<>();
        int pageSize = Math.min(Math.max(maxResults, 1), 100);
        long searchId = Math.abs(RANDOM.nextLong());
        int position = 0;
        String error = null;
        boolean morePending = false;
        // Hard page cap as a runaway guard (pageSize * 10000 elements max).
        for (int page = 0; page < 10_000 && all.size() < maxResults; page++) {
            morePending = false;
            FaceComparisonPage result;
            try {
                result = fetchFaceComparisonPage(camera, start, end, pageSize, position, searchId,
                        includeUnmatched, eventType);
            } catch (Exception e) {
                error = "FCSearch failed at position " + position + ": " + e.getMessage();
                log.warn("FCSearch on {}: {}", camera.getIpAddress(), error);
                break;
            }
            all.addAll(result.matches);
            // Advance by the raw element count (NOT matches.size(), which drops no-library-match
            // elements) so the next page starts where the camera left off.
            if (result.rawCount <= 0) {
                break; // stall guard: MORE with nothing returned would loop forever
            }
            position += result.rawCount;
            if (!result.moreResults) {
                break;
            }
            morePending = true;
        }
        if (error == null && morePending) {
            // Stopped by the result / page limit while the camera still had more to return.
            error = "result limit reached (" + all.size() + " read); the camera has more in this time range";
        }
        if (all.size() > maxResults) {
            all = new ArrayList<>(all.subList(0, maxResults));
        }
        return new CapturedFaces(all, error == null, error);
    }

    /** Fetch one FCSearch page starting at {@code searchResultPosition}. Throws on any error. */
    private FaceComparisonPage fetchFaceComparisonPage(CameraConfig camera, LocalDateTime start,
                                                       LocalDateTime end, int maxResults,
                                                       int searchResultPosition, long searchId,
                                                       boolean includeUnmatched, String eventType)
            throws Exception {
        // ISAPI time-range searches expect an ISO-8601 time WITH the timezone offset
        // (e.g. 2026-11-25T13:06:29+03:00). Sending a bare local time makes many firmwares
        // return an empty result set. This matches searchAcsEvents() above.
        ZoneId zone = ZoneId.systemDefault();
        String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<FCSearchDescription>"
                + "<searchID>" + searchId + "</searchID>"
                + "<maxResults>" + maxResults + "</maxResults>"
                + "<searchResultPosition>" + searchResultPosition + "</searchResultPosition>"
                + "<startTime>" + start.atZone(zone).format(ISO_OFFSET_FMT) + "</startTime>"
                + "<endTime>" + end.atZone(zone).format(ISO_OFFSET_FMT) + "</endTime>"
                + (eventType != null && !eventType.isBlank()
                        ? "<eventType>" + escapeXml(eventType.trim()) + "</eventType>" : "")
                + "</FCSearchDescription>";
        HttpResponse<String> response = send(camera, "POST",
                buildUrl(camera, "/ISAPI/Intelligent/FDLib/FCSearch"),
                body, "application/xml", HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 || response.body() == null) {
            // Include the camera's own explanation (statusString / subStatusCode) and the window
            // that was asked for: "HTTP 400" alone does not say what the camera disliked.
            String reason = response.body() == null ? "" : response.body().replaceAll("<[^>]+>", " ")
                    .replaceAll("\\s+", " ").trim();
            if (reason.length() > 200) {
                reason = reason.substring(0, 200);
            }
            throw new java.io.IOException("HTTP " + response.statusCode()
                    + (reason.isEmpty() ? "" : " (" + reason + ")")
                    + " for " + start.atZone(zone).format(ISO_OFFSET_FMT)
                    + " .. " + end.atZone(zone).format(ISO_OFFSET_FMT));
        }
        String xml = response.body();
        List<FaceComparison> matches = parseFcSearchResult(xml, includeUnmatched);
        String status = findRegex(xml, "<responseStatusStrg>\\s*([^<]+?)\\s*</responseStatusStrg>");
        boolean more = status != null && status.trim().equalsIgnoreCase("MORE");
        Integer num = parseInt(findRegex(xml, "<numOfMatches>\\s*([0-9]+)\\s*</numOfMatches>"));
        int rawCount = num != null ? num : countOccurrences(xml, "<MatchElement>");
        return new FaceComparisonPage(matches, rawCount, more);
    }

    // ------------------------------------------------------------------
    // Pictures stored on the camera's memory card (ContentMgmt/search, track x03)
    // ------------------------------------------------------------------

    /** One picture file on the camera's memory card (what the camera's "Playback > Picture" page lists). */
    public static final class SdPicture {
        /** File name on the card (e.g. {@code ch01_..._FACE_SNAP}); unique per camera. Never null. */
        public final String name;
        /** The address the camera gave for the file ({@code http://} or {@code rtsp://}). */
        public final String playbackUri;
        /** Size in bytes as reported by the camera; 0 when not reported. */
        public final long size;
        /** Last part of the camera's type label for the picture (lower case), or "". */
        public final String descriptor;
        /** Time written inside the file name (camera wall clock), or null. */
        final LocalDateTime nameTime;
        /** The item's start time exactly as the digits read (no time zone applied), or null. */
        final LocalDateTime zTime;
        /** When the picture was taken, camera wall clock. Set by the search. */
        public LocalDateTime captureTime;

        SdPicture(String name, String playbackUri, long size, String descriptor,
                  LocalDateTime nameTime, LocalDateTime zTime) {
            this.name = name;
            this.playbackUri = playbackUri;
            this.size = size;
            this.descriptor = descriptor;
            this.nameTime = nameTime;
            this.zTime = zTime;
        }

        /** True / false when the file name says what the picture is, null when it does not. */
        public Boolean faceByName() {
            String n = name.toUpperCase(Locale.ROOT);
            if (n.contains("BACKGROUND")) {
                return false;
            }
            return n.contains("FACE") ? Boolean.TRUE : null;
        }
    }

    /** Result of {@link #searchSdPictures}: {@code complete == false} when part of the range could not be read. */
    public static final class SdPictureSearch {
        public final List<SdPicture> pictures;
        public final boolean complete;
        public final String error;

        SdPictureSearch(List<SdPicture> pictures, boolean complete, String error) {
            this.pictures = pictures;
            this.complete = complete;
            this.error = error;
        }
    }

    private static final class SdPage {
        final List<SdPicture> items = new ArrayList<>();
        boolean more;
    }

    private static final String[] SD_DESCRIPTORS = {
            "//recordType.meta.std-cgi.com/allPic",   // every picture type (what most clients send)
            null,                                      // no type filter at all
            "//recordType.meta.std-cgi.com",           // documented "all types" form
            "/recordType.meta.std-cgi.com/allPic",
    };
    private static final int SD_PAGE_SIZE = 50;
    private static final int SD_MAX_PAGES = 400;
    /** A window returning this many pictures may have been cut off by the camera: it is split. */
    private static final int SD_SUSPECT_CAP = 3500;
    private static final DateTimeFormatter SD_Z_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");
    private static final DateTimeFormatter SD_NAME_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final Pattern SD_NAME_TIME = Pattern.compile("(?<!\\d)(20\\d{12})(?!\\d)");

    /** Request form (index into SD_DESCRIPTORS) that returned pictures, per camera. */
    private final Map<Long, Integer> sdVariantByCamera = new ConcurrentHashMap<>();
    /** Whether the camera's "Z" times are really its wall clock (true) or UTC (false), per camera. */
    private final Map<Long, Boolean> sdZIsLocalByCamera = new ConcurrentHashMap<>();
    /** Download method that worked last, per camera. */
    private final Map<Long, String> sdDownloadMethodByCamera = new ConcurrentHashMap<>();

    /**
     * Every picture file the camera stored on its memory card between {@code from} and {@code to}
     * (camera wall clock), face snapshots and background pictures alike. POST
     * /ISAPI/ContentMgmt/search on the picture track of channel 1 — the search behind the camera's
     * own "Playback > Picture" page.
     *
     * <p>Firmware differs in details, so this is defensive: several request forms are tried until
     * one returns pictures (then remembered); the window is sent wide enough for both readings of
     * the "Z" times (UTC or camera clock) and each picture's real time is taken from its file name
     * when it has one; paging continues while the camera says MORE, and a window that looks cut
     * off (very many results, or a camera that ignores the paging offset) is split in halves.
     *
     * @param cameraNow the camera's current wall-clock time (to tell UTC from camera-clock times)
     */
    public SdPictureSearch searchSdPictures(CameraConfig camera, LocalDateTime from, LocalDateTime to,
                                            LocalDateTime cameraNow) {
        long offsetSeconds = ZoneId.systemDefault().getRules()
                .getOffset(to.atZone(ZoneId.systemDefault()).toInstant()).getTotalSeconds();
        LocalDateTime fromUtc = from.minusSeconds(offsetSeconds);
        LocalDateTime toUtc = to.minusSeconds(offsetSeconds);
        LocalDateTime zFrom = fromUtc.isBefore(from) ? fromUtc : from;
        LocalDateTime zTo = toUtc.isAfter(to) ? toUtc : to;

        Map<String, SdPicture> found = new java.util.LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        searchSdWindow(camera, zFrom, zTo, found, problems);

        // Which reading of the "Z" times applies? File names carry the camera's own clock.
        Boolean zIsLocal = sdZIsLocalByCamera.get(camera.getId());
        for (SdPicture p : found.values()) {
            if (p.nameTime != null && p.zTime != null) {
                long diff = Math.abs(Duration.between(p.zTime, p.nameTime).getSeconds());
                boolean local = diff < Math.max(Math.abs(offsetSeconds) / 2, 1);
                if (zIsLocal == null || zIsLocal != local) {
                    log.info("Memory-card search on {}: picture times are {}", camera.getIpAddress(),
                            local ? "camera clock" : "UTC");
                }
                zIsLocal = local;
                sdZIsLocalByCamera.put(camera.getId(), local);
                break;
            }
        }
        if (zIsLocal == null && offsetSeconds > 0 && cameraNow != null) {
            // No file-name time to compare with: a picture "from the future" when read as UTC means
            // the camera wrote its own clock.
            for (SdPicture p : found.values()) {
                if (p.zTime != null && p.zTime.plusSeconds(offsetSeconds).isAfter(cameraNow.plusMinutes(10))) {
                    zIsLocal = true;
                    sdZIsLocalByCamera.put(camera.getId(), true);
                    log.info("Memory-card search on {}: picture times are camera clock", camera.getIpAddress());
                    break;
                }
            }
        }
        boolean zLocal = Boolean.TRUE.equals(zIsLocal);
        List<SdPicture> out = new ArrayList<>();
        for (SdPicture p : found.values()) {
            p.captureTime = p.nameTime != null ? p.nameTime
                    : p.zTime == null ? null : zLocal ? p.zTime : p.zTime.plusSeconds(offsetSeconds);
            if (p.captureTime != null && !p.captureTime.isBefore(from) && !p.captureTime.isAfter(to)) {
                out.add(p);
            }
        }
        String error = problems.isEmpty() ? null : String.join("; ", problems);
        return new SdPictureSearch(out, error == null, error);
    }

    /** Read one window completely into {@code out} (keyed by file name), splitting it when it looks cut off. */
    private void searchSdWindow(CameraConfig camera, LocalDateTime zFrom, LocalDateTime zTo,
                                Map<String, SdPicture> out, List<String> problems) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        // A failed request only loses this window: the other windows of a split are still read.
        try {
            searchSdWindowPages(camera, zFrom, zTo, out, problems);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            problems.add("interrupted");
        } catch (Exception e) {
            if (problems.size() < 5) {
                problems.add(String.valueOf(e.getMessage()));
            }
        }
    }

    private void searchSdWindowPages(CameraConfig camera, LocalDateTime zFrom, LocalDateTime zTo,
                                     Map<String, SdPicture> out, List<String> problems) throws Exception {
        String searchId = java.util.UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
        Integer known = sdVariantByCamera.get(camera.getId());
        int variant = known != null ? known : 0;
        boolean altSpelling = false;
        boolean retryingSpelling = false;
        boolean cutOff = false;
        int position = 0;
        int count = 0;
        java.util.Set<String> seenHere = new HashSet<>();
        for (int page = 0; page < SD_MAX_PAGES; page++) {
            SdPage result;
            if (page == 0 && known == null) {
                // First contact: find a request form this firmware answers with pictures.
                result = null;
                Exception last = null;
                for (int v = 0; v < SD_DESCRIPTORS.length; v++) {
                    try {
                        SdPage attempt = fetchSdPage(camera, zFrom, zTo, searchId, 0, v, false);
                        if (result == null) {
                            result = attempt;
                            variant = v;
                        }
                        if (!attempt.items.isEmpty()) {
                            result = attempt;
                            variant = v;
                            sdVariantByCamera.put(camera.getId(), v);
                            log.info("Memory-card picture search on {} works with request form {} ({})",
                                    camera.getIpAddress(), v, SD_DESCRIPTORS[v] != null ? SD_DESCRIPTORS[v] : "no filter");
                            break;
                        }
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        last = e;
                        log.debug("Memory-card search form {} failed on {}: {}", v, camera.getIpAddress(), e.getMessage());
                    }
                }
                if (result == null) {
                    throw last != null ? last : new IOException("memory-card search failed");
                }
            } else if (retryingSpelling) {
                // Second try of a repeated page, with the other spelling of the offset element. Any
                // answer that brings nothing new means the offset cannot be used: split the window.
                retryingSpelling = false;
                try {
                    result = fetchSdPage(camera, zFrom, zTo, searchId, position, variant, true);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    result = new SdPage();
                }
                boolean anyNew = false;
                for (SdPicture p : result.items) {
                    anyNew |= !seenHere.contains(p.name);
                }
                if (!anyNew) {
                    cutOff = true;
                    break;
                }
            } else {
                result = fetchSdPage(camera, zFrom, zTo, searchId, position, variant, altSpelling);
            }
            int fresh = 0;
            for (SdPicture p : result.items) {
                if (seenHere.add(p.name)) {
                    fresh++;
                }
                out.putIfAbsent(p.name, p);
            }
            count += fresh;
            if (result.items.isEmpty() || !result.more) {
                break;
            }
            if (fresh == 0) {
                // The camera repeated a page: it ignored the offset. Try the other spelling once.
                if (!altSpelling) {
                    altSpelling = true;
                    retryingSpelling = true;
                    continue;
                }
                cutOff = true;
                break;
            }
            position += result.items.size();
            if (page == SD_MAX_PAGES - 1) {
                cutOff = true;
            }
        }
        if (cutOff || count >= SD_SUSPECT_CAP || (count >= 1000 && count % 1000 == 0)) {
            long seconds = Duration.between(zFrom, zTo).getSeconds();
            if (seconds > 60) {
                LocalDateTime mid = zFrom.plusSeconds(seconds / 2);
                searchSdWindow(camera, zFrom, mid, out, problems);
                searchSdWindow(camera, mid, zTo, out, problems);
            } else if (cutOff) {
                problems.add("the camera did not return every picture around " + zFrom);
            }
        }
    }

    /** One page of a memory-card picture search. Throws when the camera refuses the request. */
    private SdPage fetchSdPage(CameraConfig camera, LocalDateTime zFrom, LocalDateTime zTo, String searchId,
                               int position, int variant, boolean altSpelling) throws Exception {
        String descriptor = SD_DESCRIPTORS[variant];
        String body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<CMSearchDescription>"
                + "<searchID>" + searchId + "</searchID>"
                + "<trackIDList><trackID>103</trackID></trackIDList>"
                + "<timeSpanList><timeSpan>"
                + "<startTime>" + zFrom.format(SD_Z_FMT) + "</startTime>"
                + "<endTime>" + zTo.format(SD_Z_FMT) + "</endTime>"
                + "</timeSpan></timeSpanList>"
                + (descriptor != null ? "<contentTypeList><contentType>metadata</contentType></contentTypeList>" : "")
                + "<maxResults>" + SD_PAGE_SIZE + "</maxResults>"
                // "Postion" is the spelling of the camera's own schema; a few firmwares want it spelled right.
                + (altSpelling ? "<searchResultPosition>" + position + "</searchResultPosition>"
                        : "<searchResultPostion>" + position + "</searchResultPostion>")
                + (descriptor != null ? "<metadataList><metadataDescriptor>" + descriptor
                        + "</metadataDescriptor></metadataList>" : "")
                + "</CMSearchDescription>";
        HttpResponse<String> response = send(camera, "POST", buildUrl(camera, "/ISAPI/ContentMgmt/search"),
                body, "application/xml", HttpResponse.BodyHandlers.ofString());
        String xml = response.body();
        if (response.statusCode() != 200 || xml == null || !xml.contains("CMSearchResult")) {
            String reason = xml == null ? "" : xml.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
            if (reason.length() > 200) {
                reason = reason.substring(0, 200);
            }
            throw new IOException("memory-card picture search: HTTP " + response.statusCode()
                    + (reason.isEmpty() ? "" : " (" + reason + ")"));
        }
        SdPage page = new SdPage();
        page.items.addAll(parseSdSearchResult(xml));
        String status = findRegex(xml, "<responseStatusStrg>\\s*([^<]+?)\\s*</responseStatusStrg>");
        page.more = status != null && status.trim().equalsIgnoreCase("MORE");
        return page;
    }

    /** Parse the {@code searchMatchItem}s of a CMSearchResult (any XML namespace). */
    static List<SdPicture> parseSdSearchResult(String xml) {
        List<SdPicture> out = new ArrayList<>();
        if (xml == null) {
            return out;
        }
        String[] chunks = xml.split("<searchMatchItem[^>]*>");
        for (int i = 1; i < chunks.length; i++) {
            String chunk = chunks[i];
            String uri = unescapeXml(findRegex(chunk, "<playbackURI>\\s*([^<]+?)\\s*</playbackURI>"));
            if (uri == null || uri.isBlank()) {
                continue;
            }
            String name = null;
            long size = 0;
            String startParam = null;
            int q = uri.indexOf('?');
            if (q >= 0) {
                for (String pair : uri.substring(q + 1).split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq <= 0) {
                        continue;
                    }
                    String key = pair.substring(0, eq).toLowerCase(Locale.ROOT);
                    String value = pair.substring(eq + 1);
                    switch (key) {
                        case "name" -> name = value;
                        case "starttime" -> startParam = value;
                        case "size" -> {
                            try {
                                size = Long.parseLong(value.trim());
                            } catch (NumberFormatException ignored) { }
                        }
                        default -> { }
                    }
                }
            }
            String start = findRegex(chunk, "<startTime>\\s*([^<]+?)\\s*</startTime>");
            LocalDateTime zTime = parseSdTime(start != null ? start : startParam);
            LocalDateTime nameTime = null;
            if (name != null) {
                Matcher m = SD_NAME_TIME.matcher(name);
                if (m.find()) {
                    try {
                        nameTime = LocalDateTime.parse(m.group(1), SD_NAME_FMT);
                    } catch (Exception ignored) { }
                }
            }
            if (name == null || name.isBlank()) {
                name = (startParam != null ? startParam : String.valueOf(start)) + "_" + size;
            }
            String descriptor = findRegex(chunk, "<metadataDescriptor>\\s*([^<]+?)\\s*</metadataDescriptor>");
            descriptor = descriptor == null ? ""
                    : descriptor.substring(descriptor.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            out.add(new SdPicture(name, uri, size, descriptor, nameTime, zTime));
        }
        return out;
    }

    /** "2022-10-25T11:26:30Z" or "20221025T112630Z" as the digits read (no zone conversion). */
    private static LocalDateTime parseSdTime(String value) {
        if (value == null) {
            return null;
        }
        String digits = value.replaceAll("[^0-9]", "");
        if (digits.length() < 14) {
            return null;
        }
        try {
            return LocalDateTime.parse(digits.substring(0, 14), SD_NAME_FMT);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Download one memory-card picture. Firmware differs in how it hands files out, so several ways
     * are tried (the one that worked last goes first): fetching the address the camera gave, and
     * the download service with that address in the request body (GET, then POST).
     */
    public Optional<byte[]> downloadSdPicture(CameraConfig camera, SdPicture picture) {
        List<String> methods = new ArrayList<>(List.of("DIRECT", "DOWNLOAD_GET", "DOWNLOAD_POST"));
        String preferred = sdDownloadMethodByCamera.get(camera.getId());
        if (preferred != null && methods.remove(preferred)) {
            methods.add(0, preferred);
        }
        String lastProblem = null;
        for (String method : methods) {
            try {
                HttpResponse<byte[]> response;
                if (method.equals("DIRECT")) {
                    String uri = picture.playbackUri;
                    int scheme = uri.indexOf("://");
                    int slash = scheme < 0 ? -1 : uri.indexOf('/', scheme + 3);
                    if (slash < 0) {
                        continue;
                    }
                    String rest = uri.substring(slash).replace(" ", "%20");
                    if (!uri.regionMatches(true, 0, "http", 0, 4) && !rest.startsWith("/ISAPI/")) {
                        rest = "/ISAPI" + rest; // rtsp://host/Streaming/tracks/... -> the HTTP form of the same file
                    }
                    response = send(camera, "GET", buildUrl(camera, rest), (byte[]) null, null,
                            HttpResponse.BodyHandlers.ofByteArray());
                } else {
                    String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><downloadRequest><playbackURI>"
                            + escapeXml(picture.playbackUri) + "</playbackURI></downloadRequest>";
                    response = send(camera, method.equals("DOWNLOAD_GET") ? "GET" : "POST",
                            buildUrl(camera, "/ISAPI/ContentMgmt/download"),
                            body.getBytes(StandardCharsets.UTF_8), "application/xml",
                            HttpResponse.BodyHandlers.ofByteArray());
                }
                byte[] image = response.statusCode() == 200 ? extractImage(response.body()) : null;
                if (isImage(image)) {
                    if (!method.equals(preferred)) {
                        sdDownloadMethodByCamera.put(camera.getId(), method);
                        log.info("Memory-card pictures of {} are downloaded with method {}",
                                camera.getIpAddress(), method);
                    }
                    return Optional.of(image);
                }
                lastProblem = method + ": HTTP " + response.statusCode()
                        + (response.body() != null && response.body().length > 0 ? " (" + preview(response.body()) + ")" : "");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (Exception e) {
                lastProblem = method + ": " + e.getMessage();
            }
        }
        log.warn("Memory-card picture {} of {} could not be downloaded: {}", picture.name,
                camera.getIpAddress(), lastProblem);
        return Optional.empty();
    }

    private static int countOccurrences(String text, String token) {
        int count = 0, idx = 0;
        while ((idx = text.indexOf(token, idx)) != -1) {
            count++;
            idx += token.length();
        }
        return count;
    }

    private Integer parseInt(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Parse FCSearch {@code <MatchElement>}s. With {@code includeUnmatched} false only library
     * matches are returned (attendance pipeline); with true, faces that matched nobody are kept
     * too, as {@code known == false} with name / ID number / PID null.
     */
    static List<FaceComparison> parseFcSearchResult(String xml, boolean includeUnmatched) {
        List<FaceComparison> out = new ArrayList<>();
        if (xml == null) return out;
        // One chunk per captured face. The person's fields appear before the
        // PersonInfoExtendList block, so the first occurrence in a chunk is the person.
        for (String chunk : xml.split("<MatchElement>")) {
            if (!chunk.contains("</MatchElement>")) continue;
            String name = findRegex(chunk, "<name>\\s*([^<]+?)\\s*</name>");
            String cert = findRegex(chunk, "<certificateNumber>\\s*([^<]*?)\\s*</certificateNumber>");
            String pid = findRegex(chunk, "<PID>\\s*([^<\\s]+)\\s*</PID>");
            Double similarity = normalizeSimilarity(
                    parseDouble(findRegex(chunk, "<similarity>\\s*([^<]+?)\\s*</similarity>")));
            String snapTime = findRegex(chunk, "<snapTime>\\s*([^<]+?)\\s*</snapTime>");
            if (snapTime == null) continue; // no time
            boolean known = name != null || cert != null;
            if (!known && !includeUnmatched) continue; // no library match
            Long millis = parseTime(snapTime);
            if (millis == null) continue;
            String facePic = unescapeXml(findRegex(chunk, "<facePicURL>\\s*([^<]+?)\\s*</facePicURL>"));
            String snapPic = unescapeXml(findRegex(chunk, "<snapPicURL>\\s*([^<]+?)\\s*</snapPicURL>"));
            if (!known) {
                // A PID of a face that matched nobody is not a library person; drop it.
                out.add(new FaceComparison(snapTime, millis, null, null, null, similarity, null, snapPic, false));
            } else {
                out.add(new FaceComparison(snapTime, millis, name, cert, pid, similarity, facePic, snapPic, true));
            }
        }
        return out;
    }

    private static String unescapeXml(String s) {
        if (s == null) return null;
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'");
    }

    private FaceLibResult sendFaceMultipart(CameraConfig camera, String method, String url,
                                            String faceAppendXml, byte[] jpeg) {
        try {
            String boundary = "----hik" + Long.toHexString(RANDOM.nextLong()).replace('-', 'a');
            byte[] body = buildMultipart(boundary, faceAppendXml, jpeg);
            HttpResponse<String> response = send(camera, method, url, body,
                    "multipart/form-data; boundary=" + boundary, HttpResponse.BodyHandlers.ofString());
            return parseFaceLibResponse(response.statusCode(), response.body());
        } catch (Exception e) {
            return new FaceLibResult(false, null, e.getMessage());
        }
    }

    private String faceAppendXml(String name, String certificateNumber, String sex) {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>");
        sb.append("<FaceAppendData>");
        sb.append("<name>").append(escapeXml(name)).append("</name>");
        sb.append("<bornTime>2000-01-01</bornTime>");
        if (sex != null && !sex.isBlank()) {
            sb.append("<sex>").append(escapeXml(sex)).append("</sex>");
        }
        if (certificateNumber != null && !certificateNumber.isBlank()) {
            sb.append("<certificateNumber>").append(escapeXml(certificateNumber)).append("</certificateNumber>");
        }
        sb.append("</FaceAppendData>");
        return sb.toString();
    }

    /** Multipart body shaped exactly like the curl form: FaceAppendData field, then importImage file. */
    private byte[] buildMultipart(String boundary, String faceAppendXml, byte[] jpeg) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length + 1024);
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"FaceAppendData\"\r\n\r\n"
                + faceAppendXml + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"importImage\"; filename=\"face.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(jpeg);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private FaceLibResult parseFaceLibResponse(int status, String body) {
        String text = body == null ? "" : body;
        String pid = findRegex(text, "<PID>\\s*([^<\\s]+)\\s*</PID>");
        String statusString = findRegex(text, "<statusString>\\s*([^<]+?)\\s*</statusString>");
        String subStatus = findRegex(text, "<subStatusCode>\\s*([^<]+?)\\s*</subStatusCode>");
        boolean ok = status == 200
                && (statusString == null || statusString.equalsIgnoreCase("OK"))
                && (subStatus == null || subStatus.equalsIgnoreCase("ok"));
        String message = ok ? "OK"
                : "HTTP " + status + (statusString != null ? " " + statusString : "")
                + (subStatus != null ? " (" + subStatus + ")" : "")
                + (text.isBlank() ? "" : " — " + text.substring(0, Math.min(200, text.length())));
        if (pid != null) {
            return new FaceLibResult(ok, pid, message);
        }
        return new FaceLibResult(ok, null, message);
    }

    private static String findRegex(String text, String regex) {
        Matcher m = Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    /**
     * RECOMMENDED: blocking, auto-reconnecting real-time listener.
     * Run it in its own thread, and set {@code running} to false to stop it.
     */
    public void streamEvents(CameraConfig camera, AlertHandler handler, java.util.concurrent.atomic.AtomicBoolean running) {
        long backoffMs = 2000;
        while (running.get()) {
            try {
                log.info("Opening alertStream on {}:{}", camera.getIpAddress(), camera.getPort());
                readAlertStream(camera, handler, null, running::get);
                backoffMs = 2000; // clean end, reconnect quickly
            } catch (Exception e) {
                log.warn("alertStream on {} ended: {}", camera.getIpAddress(), e.getMessage());
                backoffMs = Math.min(backoffMs * 2, 60_000);
            }
            if (!running.get()) break;
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Drop-in polling method (same signature as before). Tries the access-control search first, then
     * listens on the alert stream for a few seconds. Events between polls can be missed on cameras,
     * so prefer {@link #streamEvents} for real use.
     */
    public List<FaceEvent> fetchNewFaceEvents(CameraConfig camera, int initialLookbackMinutes) {
        LocalDateTime start = lastEventTimeByCamera.computeIfAbsent(
                camera.getId(), id -> LocalDateTime.now().minusMinutes(initialLookbackMinutes));

        List<FaceEvent> events = new ArrayList<>(searchAcsEvents(camera, start));

        if (events.isEmpty()) {
            try {
                readAlertStream(camera, (ev, pic) -> events.add(ev), Duration.ofSeconds(4), () -> true);
            } catch (Exception e) {
                log.debug("Short alertStream read failed for {}: {}", camera.getIpAddress(), e.getMessage());
            }
        }

        events.stream()
                .map(FaceEvent::getEventTimeMillis)
                .filter(Objects::nonNull)
                .max(Long::compare)
                .ifPresent(max -> lastEventTimeByCamera.put(camera.getId(),
                        LocalDateTime.ofInstant(Instant.ofEpochMilli(max), ZoneId.systemDefault()).plusSeconds(1)));
        return events;
    }

    // ------------------------------------------------------------------
    // Alert stream (multipart)
    // ------------------------------------------------------------------

    /**
     * Opens ONE alertStream connection and blocks until it closes, {@code maxDuration} passes
     * (null = unlimited), {@code keepRunning} returns false, or nothing is received for 60 seconds.
     */
    public void readAlertStream(CameraConfig camera, AlertHandler handler, Duration maxDuration,
                                BooleanSupplier keepRunning) throws Exception {
        HttpResponse<InputStream> response = send(camera, "GET",
                buildUrl(camera, "/ISAPI/Event/notification/alertStream"), (byte[]) null, null,
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            closeQuietly(response.body());
            throw new IOException("alertStream returned HTTP " + response.statusCode());
        }

        InputStream raw = response.body();
        String boundary = extractBoundary(response.headers().firstValue("Content-Type").orElse(""));

        long deadline = maxDuration == null ? Long.MAX_VALUE : System.nanoTime() + maxDuration.toNanos();
        AtomicLong lastData = new AtomicLong(System.nanoTime());
        ScheduledFuture<?> guard = watchdog.scheduleAtFixedRate(() -> {
            long now = System.nanoTime();
            boolean stale = now - lastData.get() > TimeUnit.SECONDS.toNanos(60);
            if (now > deadline || !keepRunning.getAsBoolean() || stale) {
                closeQuietly(raw); // unblocks the read below
            }
        }, 1, 1, TimeUnit.SECONDS);

        FaceEvent pending = null;
        try (InputStream in = new BufferedInputStream(raw, 65536)) {
            MultipartReader reader = new MultipartReader(in, boundary);
            Part part;
            while ((part = reader.next()) != null) {
                lastData.set(System.nanoTime());
                String type = part.contentType.toLowerCase(Locale.ROOT);

                if (type.contains("xml") || type.contains("json")) {
                    if (pending != null) {          // previous event had no picture
                        deliver(handler, pending, null);
                        pending = null;
                    }
                    String text = new String(part.body, StandardCharsets.UTF_8);
                    log.debug("alertStream payload: {}", text);
                    pending = parseAlert(text);
                } else if (type.startsWith("image/") && pending != null) {
                    deliver(handler, pending, part.body);
                    pending = null;
                }
            }
        } catch (IOException e) {
            // closed by the watchdog or dropped by the camera: normal end of a stream
            log.debug("alertStream closed: {}", e.getMessage());
        } finally {
            guard.cancel(false);
            if (pending != null) {
                deliver(handler, pending, null);
            }
        }
    }

    private void deliver(AlertHandler handler, FaceEvent event, byte[] picture) {
        try {
            handler.onEvent(event, picture);
        } catch (Exception e) {
            log.error("Event handler failed: {}", e.getMessage(), e);
        }
    }

    private static String extractBoundary(String contentType) {
        Matcher m = Pattern.compile("boundary=\"?([^\";\\s]+)\"?", Pattern.CASE_INSENSITIVE).matcher(contentType);
        return m.find() ? m.group(1) : "boundary";
    }

    private static final class Part {
        String contentType = "";
        byte[] body = new byte[0];
    }

    /** Minimal multipart/mixed reader. Uses Content-Length of each part (Hikvision sends it). */
    private static final class MultipartReader {
        private final InputStream in;
        private final String marker;
        private byte[] carried;

        MultipartReader(InputStream in, String boundary) {
            this.in = in;
            this.marker = boundary.startsWith("--") ? boundary : "--" + boundary;
        }

        Part next() throws IOException {
            // 1) find boundary line
            while (true) {
                byte[] line = carried != null ? carried : readRawLine();
                carried = null;
                if (line == null) return null;
                String s = new String(line, StandardCharsets.ISO_8859_1).trim();
                if (s.startsWith(marker)) {
                    if (s.equals(marker + "--")) return null;
                    break;
                }
            }
            // 2) headers
            Part part = new Part();
            int length = -1;
            boolean any = false;
            while (true) {
                byte[] raw = readRawLine();
                if (raw == null) return null;
                String h = new String(raw, StandardCharsets.ISO_8859_1).trim();
                if (h.isEmpty()) {
                    if (any) break;
                    continue;
                }
                any = true;
                int c = h.indexOf(':');
                if (c > 0) {
                    String k = h.substring(0, c).trim().toLowerCase(Locale.ROOT);
                    String v = h.substring(c + 1).trim();
                    if (k.equals("content-type")) part.contentType = v;
                    else if (k.equals("content-length")) {
                        try { length = Integer.parseInt(v); } catch (NumberFormatException ignored) { }
                    }
                }
            }
            // 3) body
            if (length >= 0) {
                if (length > MAX_PART_BYTES) throw new IOException("Part too large: " + length);
                byte[] body = in.readNBytes(length);
                if (body.length < length) return null;
                part.body = body;
            } else {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                while (true) {
                    byte[] line = readRawLine();
                    if (line == null) break;
                    if (new String(line, StandardCharsets.ISO_8859_1).trim().startsWith(marker)) {
                        carried = line;
                        break;
                    }
                    out.write(line);
                    out.write('\n');
                    if (out.size() > MAX_PART_BYTES) throw new IOException("Part too large");
                }
                part.body = out.toByteArray();
            }
            return part;
        }

        /** Reads up to (and excluding) '\n'. Returns null on EOF. */
        private byte[] readRawLine() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(128);
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') return out.toByteArray();
                out.write(b);
                if (out.size() > MAX_PART_BYTES) throw new IOException("Line too long");
            }
            return out.size() == 0 ? null : out.toByteArray();
        }
    }

    // ------------------------------------------------------------------
    // Alert parsing (XML or JSON)
    // ------------------------------------------------------------------

    /** Returns a FaceEvent for face / access events, or null for heartbeats and unrelated events. */
    private FaceEvent parseAlert(String text) {
        try {
            text = text.trim();
            Function<String, String> finder;
            if (text.startsWith("{")) {
                JsonNode root = json.readTree(text);
                finder = key -> findJson(root, key);
            } else {
                Element root = parseXml(text);
                finder = key -> textOf(root, key);
            }

            String eventType = firstOf(finder, "eventType");
            if (eventType == null) return null;
            String type = eventType.toLowerCase(Locale.ROOT);
            if (type.contains("heartbeat") || type.contains("videoloss")) return null;

            // The person's identifier: cameras report it as employeeNoString (access events),
            // certificateNumber / customHumanID (face match against an FDLib person) or PID.
            String employeeNo = firstOf(finder, "employeeNoString", "employeeNo", "employeeId",
                    "customHumanID", "certificateNumber", "cardNo", "PID", "pid");
            boolean relevant = employeeNo != null || type.contains("face") || type.contains("accesscontroller");
            if (!relevant) return null;

            if (type.contains("facematch") && employeeNo == null) {
                // A match event whose person field we did not recognise: log it so the
                // real field name can be added to the list above.
                log.info("faceMatch event without a known person field: {}",
                        text.length() > 1000 ? text.substring(0, 1000) : text);
            }

            Long time = parseTime(firstOf(finder, "dateTime", "time", "captureTime"));
            return FaceEvent.builder()
                    .employeeNo(employeeNo)
                    .personName(firstOf(finder, "name", "personName", "humanName"))
                    .similarity(normalizeSimilarity(parseDouble(firstOf(finder, "similarity", "similarityScore"))))
                    .eventTimeMillis(time != null ? time : System.currentTimeMillis())
                    .pictureUrl(firstOf(finder, "pictureURL", "picUrl", "snapPicURL", "faceURL", "captureURL"))
                    .backgroundPictureUrl(firstOf(finder, "bkgUrl", "bkgURL", "backgroundURL", "bgPicURL", "sceneURL"))
                    .deviceId(firstOf(finder, "deviceID", "macAddress"))
                    .build();
        } catch (Exception e) {
            log.debug("Failed to parse alert: {}", e.getMessage());
            return null;
        }
    }

    private String firstOf(Function<String, String> finder, String... keys) {
        for (String k : keys) {
            String v = finder.apply(k);
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private String findJson(JsonNode node, String key) {
        if (node == null) return null;
        if (node.isObject()) {
            JsonNode v = node.get(key);
            if (v != null && v.isValueNode() && !v.asText().isBlank()) return v.asText().trim();
            for (JsonNode child : node) {
                String r = findJson(child, key);
                if (r != null) return r;
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                String r = findJson(child, key);
                if (r != null) return r;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // AcsEvent polling (access-control terminals)
    // ------------------------------------------------------------------

    private List<FaceEvent> searchAcsEvents(CameraConfig camera, LocalDateTime startTime) {
        try {
            ZoneId zone = ZoneId.systemDefault();
            Map<String, Object> cond = new LinkedHashMap<>();
            cond.put("searchID", UUID.randomUUID().toString());
            cond.put("searchResultPosition", 0);
            cond.put("maxResults", 50);
            cond.put("major", 0);
            cond.put("minor", 0);
            cond.put("startTime", startTime.atZone(zone).format(ISO_OFFSET_FMT));
            cond.put("endTime", OffsetDateTime.now().format(ISO_OFFSET_FMT));
            String body = json.writeValueAsString(Map.of("AcsEventCond", cond));

            HttpResponse<String> response = send(camera, "POST",
                    buildUrl(camera, "/ISAPI/AccessControl/AcsEvent?format=json"),
                    body, "application/json", HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || response.body() == null) {
                log.debug("AcsEvent search on {} returned HTTP {}", camera.getIpAddress(), response.statusCode());
                return Collections.emptyList();
            }

            List<FaceEvent> events = new ArrayList<>();
            JsonNode list = json.readTree(response.body()).path("AcsEvent").path("InfoList");
            for (JsonNode n : list) {
                String emp = n.path("employeeNoString").asText(null);
                String pic = n.path("pictureURL").asText(null);
                if ((emp == null || emp.isBlank()) && (pic == null || pic.isBlank())) continue;
                events.add(FaceEvent.builder()
                        .employeeNo(emp)
                        .personName(n.path("name").asText(null))
                        .eventTimeMillis(parseTime(n.path("time").asText(null)))
                        .pictureUrl(pic)
                        .deviceId(String.valueOf(camera.getId()))
                        .build());
            }
            return events;
        } catch (Exception e) {
            log.debug("AcsEvent search failed for {}: {}", camera.getIpAddress(), e.getMessage());
            return Collections.emptyList();
        }
    }

    // ------------------------------------------------------------------
    // HTTP + Digest authentication
    // ------------------------------------------------------------------

    private <T> HttpResponse<T> send(CameraConfig camera, String method, String url, String body,
                                     String contentType, HttpResponse.BodyHandler<T> handler) throws Exception {
        return send(camera, method, url,
                body != null ? body.getBytes(StandardCharsets.UTF_8) : null, contentType, handler);
    }

    private <T> HttpResponse<T> send(CameraConfig camera, String method, String url, byte[] body,
                                     String contentType, HttpResponse.BodyHandler<T> handler) throws Exception {
        HttpClient client = url.startsWith("https") ? httpsClient : httpClient;

        HttpResponse<T> response = client.send(buildRequest(url, method, body, contentType, null), handler);
        if (response.statusCode() != 401) {
            return response;
        }

        List<String> challenges = response.headers().allValues("WWW-Authenticate");
        closeQuietly(response.body());

        String username = camera.getUsername() != null && !camera.getUsername().isBlank()
                ? camera.getUsername() : "admin";
        String password = camera.getPassword() != null ? camera.getPassword() : "";

        String digest = pickDigestChallenge(challenges);
        String authorization;
        if (digest != null) {
            authorization = buildDigestAuthorization(digest, username, password, method, url);
        } else if (challenges.stream().anyMatch(h -> h.toLowerCase(Locale.ROOT).startsWith("basic"))) {
            authorization = "Basic " + Base64.getEncoder()
                    .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        } else {
            log.warn("401 from {} without a usable WWW-Authenticate header: {}", url, challenges);
            return response;
        }
        return client.send(buildRequest(url, method, body, contentType, authorization), handler);
    }

    private HttpRequest buildRequest(String url, String method, byte[] body, String contentType, String auth) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "*/*");
        if (auth != null) b.header("Authorization", auth);
        if (body != null) {
            b.header("Content-Type", contentType != null ? contentType : "application/xml");
            b.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return b.build();
    }

    /** Newer firmware sends one header per algorithm. Prefer plain MD5 for maximum compatibility. */
    private String pickDigestChallenge(List<String> headers) {
        List<String> digests = headers.stream()
                .filter(h -> h.regionMatches(true, 0, "Digest ", 0, 7))
                .collect(Collectors.toList());
        for (String h : digests) {
            if ("MD5".equalsIgnoreCase(parseDigestHeader(h).getOrDefault("algorithm", "MD5"))) return h;
        }
        return digests.isEmpty() ? null : digests.get(0);
    }

    private String buildDigestAuthorization(String challenge, String username, String password,
                                            String method, String url) throws Exception {
        Map<String, String> p = parseDigestHeader(challenge);
        String realm = p.getOrDefault("realm", "");
        String nonce = p.getOrDefault("nonce", "");
        String opaque = p.get("opaque");
        String algorithm = p.getOrDefault("algorithm", "MD5");

        String qop = null;
        if (p.get("qop") != null) {
            for (String q : p.get("qop").split(",")) {
                if (q.trim().equalsIgnoreCase("auth")) qop = "auth";
            }
        }

        URI uri = URI.create(url);
        String digestUri = uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");

        byte[] rnd = new byte[8];
        RANDOM.nextBytes(rnd);
        String cnonce = toHex(rnd);
        String nc = "00000001";

        String ha1 = hash(algorithm, username + ":" + realm + ":" + password);
        if (algorithm.toLowerCase(Locale.ROOT).endsWith("-sess")) {
            ha1 = hash(algorithm, ha1 + ":" + nonce + ":" + cnonce);
        }
        String ha2 = hash(algorithm, method + ":" + digestUri);
        String response = qop != null
                ? hash(algorithm, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + qop + ":" + ha2)
                : hash(algorithm, ha1 + ":" + nonce + ":" + ha2);

        StringBuilder sb = new StringBuilder("Digest ");
        sb.append("username=\"").append(username).append("\", ");
        sb.append("realm=\"").append(realm).append("\", ");
        sb.append("nonce=\"").append(nonce).append("\", ");
        sb.append("uri=\"").append(digestUri).append("\", ");
        sb.append("algorithm=").append(algorithm).append(", ");
        sb.append("response=\"").append(response).append("\"");
        if (opaque != null) sb.append(", opaque=\"").append(opaque).append("\"");
        if (qop != null) {
            sb.append(", qop=").append(qop)
                    .append(", nc=").append(nc)
                    .append(", cnonce=\"").append(cnonce).append("\"");
        }
        return sb.toString();
    }

    private Map<String, String> parseDigestHeader(String header) {
        Map<String, String> map = new HashMap<>();
        Matcher m = DIGEST_PARAM.matcher(header.substring(header.indexOf(' ') + 1));
        while (m.find()) {
            map.put(m.group(1).toLowerCase(Locale.ROOT), m.group(3) != null ? m.group(3) : m.group(2));
        }
        return map;
    }

    private String hash(String algorithm, String input) throws Exception {
        String jca = algorithm.toUpperCase(Locale.ROOT).startsWith("SHA-256") ? "SHA-256" : "MD5";
        return toHex(MessageDigest.getInstance(jca).digest(input.getBytes(StandardCharsets.UTF_8)));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static HttpClient newClient(boolean trustAll) {
        HttpClient.Builder b = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)   // cameras often choke on the h2c upgrade
                .connectTimeout(Duration.ofSeconds(5));
        if (trustAll) {
            try {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] c, String a) { }
                    public void checkServerTrusted(X509Certificate[] c, String a) { }
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }}, new SecureRandom());
                b.sslContext(ctx);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return b.build();
    }

    private String buildUrl(CameraConfig camera, String path) {
        String protocol = camera.getProtocol() != null ? camera.getProtocol() : "http";
        int port = camera.getPort() != null ? camera.getPort() : ("https".equalsIgnoreCase(protocol) ? 443 : 80);
        return protocol + "://" + camera.getIpAddress() + ":" + port + path;
    }

    private Element parseXml(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        Document doc = f.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        return doc.getDocumentElement();
    }

    private String textOf(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() > 0 && list.item(0).getTextContent() != null) {
            String t = list.item(0).getTextContent().trim();
            return t.isEmpty() ? null : t;
        }
        return null;
    }

    private static Double parseDouble(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Handles "2026-09-29T10:00:00", "2026-09-29T10:00:00+03:00" and "...Z". */
    private static Long parseTime(String value) {
        if (value == null || value.isBlank()) return null;
        String v = value.trim();
        try {
            return OffsetDateTime.parse(v).toInstant().toEpochMilli();
        } catch (Exception ignored) { }
        try {
            return LocalDateTime.parse(v.substring(0, 19), ISO_FMT)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception e) {
            return null;
        }
    }

    private static void closeQuietly(Object o) {
        if (o instanceof InputStream) {
            try {
                ((InputStream) o).close();
            } catch (IOException ignored) { }
        }
    }
}