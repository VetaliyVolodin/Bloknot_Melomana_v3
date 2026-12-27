package ru.meloman.pad;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.*;

public class LocalMelomanServer {

    private final Context context;
    private final int port;
    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final String[] BAD_WORDS = {
        "remix", "ремикс", "cover", "кавер", "karaoke",
        "караоке", "minus", "минус", "ringtone", "рингтон"
    };

    public LocalMelomanServer(Context context, int port) {
        this.context = context;
        this.port = port;
        trustAllCertificates();
    }

    private void trustAllCertificates() {
        try {
            TrustManager[] trustAllCerts = new TrustManager[]{
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                    public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAllCerts, new SecureRandom());
            HttpsURLConnection.setDefaultSSLSocketFactory(sc.getSocketFactory());
            HttpsURLConnection.setDefaultHostnameVerifier((hostname, session) -> true);
        } catch (Exception ignored) {}
    }

    public void startServer() {
        running = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
                while (running) {
                    Socket client = serverSocket.accept();
                    pool.execute(() -> handleClient(client));
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }).start();
    }

    public void stopServer() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {}
    }

    private void handleClient(Socket socket) {
        try (InputStream in = socket.getInputStream();
             OutputStream out = socket.getOutputStream()) {

            BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8)
            );
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;

            Map<String, String> reqHeaders = new HashMap<>();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    String k = line.substring(0, idx).trim().toLowerCase();
                    String v = line.substring(idx + 1).trim();
                    reqHeaders.put(k, v);
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String fullPath = parts[1];

            String path = fullPath;
            String queryStr = "";
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                queryStr = fullPath.substring(qIdx + 1);
            }
            Map<String, String> params = parseQuery(queryStr);

            if (path.equals("/api/ping")) {
                sendJson(out, "{\"ok\":true,\"version\":\"3.0-android\"}");
            } else if (path.equals("/api/search")) {
                handleSearch(out, params);
            } else if (path.equals("/api/stream")) {
                handleStream(out, params, reqHeaders);
            } else {
                serveAsset(out, path);
            }
        } catch (Exception ignored) {
        } finally {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private void serveAsset(OutputStream out, String path) throws IOException {
        if (path.equals("/") || path.isEmpty()) path = "/index.html";
        String assetName = path.startsWith("/") ? path.substring(1) : path;
        try (InputStream is = context.getAssets().open(assetName)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] data = new byte[8192];
            int n;
            while ((n = is.read(data)) != -1) buffer.write(data, 0, n);
            byte[] body = buffer.toByteArray();

            String mime = "text/html; charset=utf-8";
            if (assetName.endsWith(".js")) mime = "application/javascript; charset=utf-8";
            else if (assetName.endsWith(".css")) mime = "text/css; charset=utf-8";
            else if (assetName.endsWith(".json")) mime = "application/json; charset=utf-8";

            String headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: " + mime + "\r\n" +
                    "Content-Length: " + body.length + "\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        } catch (FileNotFoundException e) {
            String msg = "404 Not Found";
            String headers = "HTTP/1.1 404 Not Found\r\nContent-Length: " +
                    msg.length() + "\r\n\r\n" + msg;
            out.write(headers.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void handleSearch(OutputStream out, Map<String, String> params) throws Exception {
        String q = params.getOrDefault("q", "").trim();
        String mode = params.getOrDefault("mode", "exact").trim();

        JSONObject matchedSong = null;
        JSONArray candidates = new JSONArray();
        List<JSONObject> tracks = new ArrayList<>();

        if (!q.isEmpty()) {
            if ("lyrics".equals(mode)) {
                candidates = resolveSongByLyrics(q);
                if (candidates.length() > 0) {
                    matchedSong = candidates.getJSONObject(0);
                    String exactQ = matchedSong.getString("artist") + " " +
                                    matchedSong.getString("title");
                    tracks = searchMuzofond(exactQ);
                }
                if (tracks.isEmpty()) {
                    tracks = searchMuzofond(q);
                }
            } else {
                tracks = searchMuzofond(q);
            }
        }

        Set<String> seen = new HashSet<>();
        JSONArray uniqueTracks = new JSONArray();
        for (JSONObject t : tracks) {
            String key = (t.optString("artist") + "-" + t.optString("title")).toLowerCase();
            if (!seen.contains(key)) {
                seen.add(key);
                uniqueTracks.put(t);
                if (uniqueTracks.length() >= 15) break;
            }
        }

        JSONObject resp = new JSONObject();
        resp.put("tracks", uniqueTracks);
        resp.put("matchedSong", matchedSong != null ? matchedSong : JSONObject.NULL);
        resp.put("candidates", candidates);
        sendJson(out, resp.toString());
    }
       
    private JSONArray resolveSongByLyrics(String phrase) {
        List<JSONObject> list = new ArrayList<>();
        try {
            String qEnc = URLEncoder.encode(phrase, "UTF-8");
            String lrcUrl = "https://" + "lrclib.net/api/search?q=" + qEnc;
            String raw = fetchUrl(lrcUrl, 5000, "application/json");
            JSONArray items = new JSONArray(raw);
            String phraseLow = phrase.toLowerCase().trim();
            List<JSONObject> sorted = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                sorted.add(items.getJSONObject(i));
            }
            sorted.sort((a, b) -> Integer.compare(scoreLrc(a, phraseLow), scoreLrc(b, phraseLow)));
            for (int i = 0; i < Math.min(5, sorted.size()); i++) {
                JSONObject it = sorted.get(i);
                String artist = it.optString("artistName", "").trim();
                String title = it.optString("trackName", "").trim();
                if (!artist.isEmpty() && !title.isEmpty() && isCleanOriginal(title, artist)) {
                    JSONObject c = new JSONObject();
                    c.put("artist", artist);
                    c.put("title", title);
                    c.put("via", "LRCLIB");
                    list.add(c);
                }
            }
        } catch (Exception ignored) {}

        if (list.isEmpty()) {
            try {
                String qEnc = URLEncoder.encode(phrase, "UTF-8");
                String gUrl = "https://" + "https://genius.com" + qEnc;
                String rawG = fetchUrl(gUrl, 5000, "application/json");
                JSONObject dataG = new JSONObject(rawG);
                JSONArray sections = dataG.getJSONObject("response").getJSONArray("sections");
                for (int i = 0; i < sections.length(); i++) {
                    JSONObject sec = sections.getJSONObject(i);
                    String type = sec.optString("type");
                    if ("top_hit".equals(type) || "lyric".equals(type) || "song".equals(type)) {
                        JSONArray hits = sec.getJSONArray("hits");
                        for (int j = 0; j < hits.length(); j++) {
                            JSONObject res = hits.getJSONObject(j).getJSONObject("result");
                            String title = res.optString("title", "").trim();
                            String artist = res.getJSONObject("primary_artist").optString("name", "").trim();
                            if (!artist.isEmpty() && !title.isEmpty() && isCleanOriginal(title, artist)) {
                                JSONObject c = new JSONObject();
                                c.put("artist", artist);
                                c.put("title", title);
                                c.put("via", "Genius");
                                list.add(c);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        JSONArray unique = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (JSONObject c : list) {
            String key = (c.optString("artist") + "-" + c.optString("title")).toLowerCase();
            if (!seen.contains(key)) {
                seen.add(key);
                unique.put(c);
                if (unique.length() >= 5) break;
            }
        }
        return unique;
    }


    private int scoreLrc(JSONObject it, String phraseLow) {
        String lyrics = it.optString("plainLyrics", "").toLowerCase();
        String tName = it.optString("trackName", "").toLowerCase();
        if (lyrics.contains(phraseLow)) return 0;
        if (tName.contains(phraseLow)) return 1;
        return 2;
    }

    private List<JSONObject> searchMuzofond(String query) {
        List<JSONObject> results = new ArrayList<>();
        String[] domains = {"https://" + "muzofond.fm", "https://" + "ru.muzofond.fm"};
        try {
            String qEnc = URLEncoder.encode(query, "UTF-8").replace("+", "%20");
            Pattern itemPat = Pattern.compile("<li[^>]*class=\"[^\"]*item[^\"]*\"[^>]*>(.*?)</li>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
            Pattern urlPat = Pattern.compile("data-url=\"([^\"]+)\"");
            Pattern artistPat = Pattern.compile("class=\"[^\"]*artist[^\"]*\"[^>]*>(.*?)</", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
            Pattern trackPat = Pattern.compile("class=\"[^\"]*track[^\"]*\"[^>]*>(.*?)</", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
            Pattern durPat = Pattern.compile("class=\"[^\"]*duration[^\"]*\"[^>]*>(.*?)</", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
            Pattern altPat = Pattern.compile("title=\"([^\"]+)\"");

            for (String base : domains) {
                try {
                    String page = fetchUrl(base + "/search/" + qEnc, 5000, "text/html");
                    Matcher mItem = itemPat.matcher(page);
                    while (mItem.find()) {
                        String block = mItem.group(1);
                        Matcher mUrl = urlPat.matcher(block);
                        if (!mUrl.find()) continue;

                        String mp3Url = mUrl.group(1);
                        if (mp3Url.startsWith("//")) mp3Url = "https:" + mp3Url;
                        else if (mp3Url.startsWith("/")) mp3Url = base + mp3Url;

                        Matcher mArt = artistPat.matcher(block);
                        Matcher mTrk = trackPat.matcher(block);
                        Matcher mDur = durPat.matcher(block);

                        String artist = mArt.find() ? cleanText(mArt.group(1)) : "";
                        String title = mTrk.find() ? cleanText(mTrk.group(1)) : "";

                        if (artist.isEmpty() && title.isEmpty()) {
                            Matcher mAlt = altPat.matcher(block);
                            String raw = mAlt.find() ? cleanText(mAlt.group(1)) : query;
                            if (raw.contains(" - ")) {
                                String[] sp = raw.split(" - ", 2);
                                artist = sp[0];
                                title = sp[1];
                            } else {
                                artist = query;
                                title = raw;
                            }
                        }

                        String dur = mDur.find() ? cleanText(mDur.group(1)) : "Полная";
                        if (!isCleanOriginal(title, artist)) continue;

                        JSONObject obj = new JSONObject();
                        obj.put("title", title.isEmpty() ? query : title);
                        obj.put("artist", artist.isEmpty() ? query : artist);
                        obj.put("duration", dur);
                        obj.put("source", "Muzofond");
                        obj.put("streamUrl", "/api/stream?u=" + URLEncoder.encode(mp3Url, "UTF-8") +
                                "&ref=" + URLEncoder.encode(base + "/", "UTF-8"));
                        results.add(obj);
                    }
                    if (!results.isEmpty()) break;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return results;
    }

    private void handleStream(OutputStream out, Map<String, String> params, Map<String, String> reqHeaders) {
        String targetUrl = params.getOrDefault("u", "");
        String refUrl = params.getOrDefault("ref", "https://" + "muzofond.fm/");
        if (targetUrl.isEmpty()) return;

        HttpURLConnection conn = null;
        try {
            URL url = new URL(targetUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            conn.setRequestProperty("Referer", refUrl);
            conn.setRequestProperty("Accept", "*/*");
            if (reqHeaders.containsKey("range")) {
                conn.setRequestProperty("Range", reqHeaders.get("range"));
            }

            int code = conn.getResponseCode();
            String msg = conn.getResponseMessage();
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(code).append(" ").append(msg != null ? msg : "OK").append("\r\n");

            String[] passHeaders = {"Content-Type", "Content-Length", "Content-Range", "Accept-Ranges"};
            for (String h : passHeaders) {
                String val = conn.getHeaderField(h);
                if (val != null) sb.append(h).append(": ").append(val).append("\r\n");
            }
            if (conn.getHeaderField("Content-Type") == null) {
                sb.append("Content-Type: audio/mpeg\r\n");
            }
            sb.append("Access-Control-Allow-Origin: *\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));

            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String fetchUrl(String urlStr, int timeout, String accept) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(timeout);
        conn.setReadTimeout(timeout);
        conn.setRequestProperty("User-Agent", USER_AGENT);
        conn.setRequestProperty("Accept", accept);
        conn.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.8");
        try (InputStream is = conn.getInputStream();
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
                  int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toString("UTF-8");
        } finally {
            conn.disconnect();
        }
    }

    private boolean isCleanOriginal(String title, String artist) {
        String combo = (title + " " + artist).toLowerCase();
        for (String w : BAD_WORDS) {
            if (combo.contains(w)) return false;
        }
        return true;
    }

    private String cleanText(String s) {
        return s.replaceAll("<[^>]+>", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&#039;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private void sendJson(OutputStream out, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        String headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: " + body.length + "\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Cache-Control: no-store\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<>();
        if (query == null || query.isEmpty()) return map;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            try {
                if (idx > 0) {
                    map.put(URLDecoder.decode(pair.substring(0, idx), "UTF-8"),
                            URLDecoder.decode(pair.substring(idx + 1), "UTF-8"));
                }
            } catch (Exception ignored) {}
        }
        return map;
    }
}
