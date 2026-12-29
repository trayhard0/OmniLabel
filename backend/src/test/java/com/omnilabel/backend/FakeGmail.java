package com.omnilabel.backend;

import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.gmail.Gmail;
import com.google.gson.Gson;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * In-memory Gmail that answers at the HTTP layer, so tests exercise the real GmailClient,
 * including how it reports failures.
 */
class FakeGmail extends HttpTransport {

    /** Label name -> label ID. */
    final Map<String, String> labels = new ConcurrentHashMap<>();
    /** Message ID -> label IDs on that message. */
    final Map<String, Set<String>> messages = new ConcurrentHashMap<>();
    /** Messages whose individual fetch returns HTTP 400. */
    final Set<String> unreadable = ConcurrentHashMap.newKeySet();
    /** Every request fails, as when the computer is offline. */
    volatile boolean offline = false;
    /** Reads work but adding or removing labels fails. */
    volatile boolean rejectTagging = false;

    private static final Gson GSON = new Gson();
    private static final Pattern PATH = Pattern.compile("/users/me/(labels|messages)(?:/([^/?]+))?(/modify)?(?:\\?(.*))?$");

    Gmail client() {
        return new Gmail.Builder(this, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build();
    }

    void addMessage(String id, String... labelIds) {
        Set<String> set = ConcurrentHashMap.newKeySet();
        set.addAll(List.of(labelIds));
        messages.put(id, set);
    }

    boolean hasLabel(String messageId, String labelName) {
        String labelId = labels.get(labelName);
        return labelId != null && messages.get(messageId).contains(labelId);
    }

    @Override
    protected LowLevelHttpRequest buildRequest(String method, String url) {
        return new LowLevelHttpRequest() {
            @Override
            public void addHeader(String name, String value) {
            }

            @Override
            public LowLevelHttpResponse execute() throws IOException {
                if (offline) {
                    throw new IOException("network is unreachable");
                }
                String body = "";
                if (getStreamingContent() != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    getStreamingContent().writeTo(out);
                    byte[] raw = out.toByteArray();
                    if ("gzip".equalsIgnoreCase(getContentEncoding())) {
                        raw = new java.util.zip.GZIPInputStream(new ByteArrayInputStream(raw)).readAllBytes();
                    }
                    body = new String(raw, StandardCharsets.UTF_8);
                }
                return handle(method, url, body);
            }
        };
    }

    private LowLevelHttpResponse handle(String method, String url, String body) {
        Matcher m = PATH.matcher(url);
        if (!m.find()) {
            return error(501, "unhandled " + method + " " + url);
        }
        String resource = m.group(1);
        String id = m.group(2);
        String query = m.group(4) == null ? "" : URLDecoder.decode(m.group(4), StandardCharsets.UTF_8);

        if (resource.equals("labels")) {
            if (method.equals("GET") && id == null) {
                List<Map<String, String>> out = new ArrayList<>();
                labels.forEach((name, lid) -> out.add(Map.of("id", lid, "name", name, "type", "user")));
                return ok(Map.of("labels", out));
            }
            if (method.equals("POST")) {
                String name = (String) GSON.fromJson(body, Map.class).get("name");
                labels.put(name, "L-" + name);
                return ok(Map.of("id", "L-" + name, "name", name));
            }
            return error(501, "unhandled labels call");
        }

        if (method.equals("GET") && id == null) {
            Matcher byLabel = Pattern.compile("labelIds=([^&]+)").matcher(query);
            String wanted = byLabel.find() ? byLabel.group(1) : null;
            List<Map<String, String>> out = new ArrayList<>();
            messages.forEach((mid, set) -> {
                if (wanted == null || set.contains(wanted)) out.add(Map.of("id", mid));
            });
            return ok(Map.of("messages", out));
        }
        if (method.equals("GET")) {
            Set<String> set = messages.get(id);
            if (set == null) return error(404, "Not Found");
            if (unreadable.contains(id)) return error(400, "backend error");
            Map<String, Object> msg = new java.util.HashMap<>(Map.of(
                    "id", id, "snippet", "Body " + id, "internalDate", "1766836800000",
                    "payload", Map.of("headers", List.of(
                            Map.of("name", "Subject", "value", "Subject " + id),
                            Map.of("name", "From", "value", "sender@example.com")))));
            if (!set.isEmpty()) msg.put("labelIds", set); // Gmail omits the field when there are none
            return ok(msg);
        }
        if (method.equals("POST")) {
            if (rejectTagging) return error(500, "tagging unavailable");
            Map<?, ?> req = GSON.fromJson(body, Map.class);
            List<?> ids = id.equals("batchModify") ? (List<?>) req.get("ids") : List.of(id);
            for (Object mid : ids) {
                Set<String> set = messages.get(mid);
                if (set == null) continue;
                if (req.get("addLabelIds") != null) ((List<?>) req.get("addLabelIds")).forEach(l -> set.add((String) l));
                if (req.get("removeLabelIds") != null) ((List<?>) req.get("removeLabelIds")).forEach(set::remove);
            }
            return ok(Map.of());
        }
        return error(501, "unhandled " + method + " " + url);
    }

    private static LowLevelHttpResponse ok(Object body) {
        return response(200, GSON.toJson(body));
    }

    private static LowLevelHttpResponse error(int code, String message) {
        return response(code, GSON.toJson(Map.of("error", Map.of("code", code, "message", message))));
    }

    private static LowLevelHttpResponse response(int code, String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return new LowLevelHttpResponse() {
            @Override public InputStream getContent() { return new ByteArrayInputStream(bytes); }
            @Override public String getContentEncoding() { return null; }
            @Override public long getContentLength() { return bytes.length; }
            @Override public String getContentType() { return "application/json; charset=UTF-8"; }
            @Override public String getStatusLine() { return "HTTP/1.1 " + code; }
            @Override public int getStatusCode() { return code; }
            @Override public String getReasonPhrase() { return "status"; }
            @Override public int getHeaderCount() { return 0; }
            @Override public String getHeaderName(int index) { return null; }
            @Override public String getHeaderValue(int index) { return null; }
        };
    }
}
